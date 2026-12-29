/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.kourier;

import ai.kompile.cli.common.kourier.KourierModels.ScheduleItem;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleStatus;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleType;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JDK parser and occurrence projector for Kourier one-shot timestamps, interval strings
 * ({@code 30s}, {@code 5m}, {@code 2h}, {@code 1d}), and standard 5-field cron expressions
 * ({@code minute hour dom month dow}).
 */
public final class KourierCronSupport {

    private static final Pattern INTERVAL_PATTERN =
            Pattern.compile("^(\\d+)\\s*(s|sec|secs|m|min|mins|h|hr|hrs|d|day|days)$", Pattern.CASE_INSENSITIVE);

    private static final long MIN_INTERVAL_MS = 10_000L;
    private static final int MAX_CRON_SEARCH_MINUTES = 366 * 24 * 60;

    private KourierCronSupport() { }

    public static Optional<Long> parseIntervalMs(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        Matcher m = INTERVAL_PATTERN.matcher(raw.trim());
        if (!m.matches()) {
            return Optional.empty();
        }
        long amount;
        try {
            amount = Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        if (amount <= 0) {
            return Optional.empty();
        }
        String unit = m.group(2).toLowerCase(Locale.ROOT);
        long multiplier;
        if (unit.startsWith("s")) {
            multiplier = 1_000L;
        } else if (unit.startsWith("m")) {
            multiplier = 60_000L;
        } else if (unit.startsWith("h")) {
            multiplier = 3_600_000L;
        } else {
            multiplier = 86_400_000L;
        }
        try {
            long ms = Math.multiplyExact(amount, multiplier);
            return Optional.of(Math.max(ms, MIN_INTERVAL_MS));
        } catch (ArithmeticException e) {
            return Optional.empty();
        }
    }

    public static Optional<CronExpression> parseCron(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String[] parts = raw.trim().split("\\s+");
        if (parts.length != 5) {
            return Optional.empty();
        }
        try {
            BitSet minutes = parseField(parts[0], 0, 59, false);
            BitSet hours = parseField(parts[1], 0, 23, false);
            BitSet daysOfMonth = parseField(parts[2], 1, 31, false);
            BitSet months = parseField(parts[3], 1, 12, false);
            BitSet daysOfWeek = parseField(parts[4], 0, 7, true);
            boolean domWildcard = "*".equals(parts[2].trim());
            boolean dowWildcard = "*".equals(parts[4].trim());
            return Optional.of(new CronExpression(minutes, hours, daysOfMonth, months, daysOfWeek,
                    domWildcard, dowWildcard));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public static ZoneId resolveZone(String timezone) {
        if (timezone == null || timezone.isBlank()) {
            return ZoneId.systemDefault();
        }
        try {
            return ZoneId.of(timezone.trim());
        } catch (Exception ignored) {
            return ZoneId.systemDefault();
        }
    }

    public static Instant parseInstantOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    public static Optional<String> validate(ScheduleType type, String dueAt, String schedule) {
        if (type == null) {
            return Optional.of("scheduleType is required (ONCE, INTERVAL, or CRON).");
        }
        return switch (type) {
            case ONCE -> parseInstantOrNull(dueAt) == null
                    ? Optional.of("ONCE schedule requires a valid ISO-8601 dueAt timestamp.")
                    : Optional.empty();
            case INTERVAL -> parseIntervalMs(schedule).isEmpty()
                    ? Optional.of("INTERVAL schedule must look like '30s', '5m', '2h', or '1d'.")
                    : Optional.empty();
            case CRON -> parseCron(schedule).isEmpty()
                    ? Optional.of("CRON schedule must be a valid 5-field expression (min hour dom month dow).")
                    : Optional.empty();
        };
    }

    public static Optional<Instant> nextFireAfter(ScheduleItem item, Instant after) {
        if (item == null || item.status() != ScheduleStatus.ACTIVE) {
            return Optional.empty();
        }
        Instant ref = after != null ? after : Instant.now();
        return switch (item.scheduleType()) {
            case ONCE -> {
                Instant due = parseInstantOrNull(item.dueAt());
                if (due == null || item.fireCount() > 0) yield Optional.empty();
                yield Optional.of(due);
            }
            case INTERVAL -> {
                Optional<Long> intervalOpt = parseIntervalMs(item.schedule());
                if (intervalOpt.isEmpty()) yield Optional.empty();
                long intervalMs = intervalOpt.get();
                Instant anchor = parseInstantOrNull(item.lastFiredAt());
                if (anchor == null) {
                    anchor = parseInstantOrNull(item.createdAt());
                }
                if (anchor == null) {
                    yield Optional.of(ref.plusMillis(intervalMs));
                }
                Instant next = anchor.plusMillis(intervalMs);
                if (!next.isAfter(ref)) {
                    long elapsed = Math.max(0L, ref.toEpochMilli() - anchor.toEpochMilli());
                    long steps = (elapsed / intervalMs) + 1L;
                    next = anchor.plusMillis(Math.multiplyExact(steps, intervalMs));
                }
                yield Optional.of(next);
            }
            case CRON -> {
                Optional<CronExpression> cronOpt = parseCron(item.schedule());
                if (cronOpt.isEmpty()) yield Optional.empty();
                yield cronOpt.get().nextAfter(ref, resolveZone(item.timezone()));
            }
        };
    }

    public static List<Instant> projectOccurrences(ScheduleItem item, Instant from, Instant to, int maxCount) {
        return projectOccurrences(item, from, to, maxCount, 0);
    }

    /**
     * Projects occurrences in {@code [from, to]} with an optional {@code maxPerDay} cap so
     * high-frequency loops (e.g. every 30m) populate Week/Month/Year calendars cleanly without
     * exhausting {@code maxCount} on day 1.
     */
    public static List<Instant> projectOccurrences(
            ScheduleItem item, Instant from, Instant to, int maxCount, int maxPerDay) {
        if (item == null || from == null || to == null || to.isBefore(from) || maxCount <= 0) {
            return List.of();
        }
        if (item.status() == ScheduleStatus.PAUSED || item.status() == ScheduleStatus.FAILED) {
            return List.of();
        }
        ZoneId zone = resolveZone(item.timezone());
        Instant createdAt = parseInstantOrNull(item.createdAt());
        Instant effectiveFrom = (createdAt != null && createdAt.isAfter(from)) ? createdAt : from;
        if (effectiveFrom.isAfter(to)) {
            return List.of();
        }
        List<Instant> out = new ArrayList<>();
        switch (item.scheduleType()) {
            case ONCE -> {
                Instant due = parseInstantOrNull(item.dueAt());
                if (due != null && !due.isBefore(from) && !due.isAfter(to)) {
                    out.add(due);
                }
            }
            case INTERVAL -> {
                Optional<Long> intervalOpt = parseIntervalMs(item.schedule());
                if (intervalOpt.isEmpty()) return List.of();
                long intervalMs = intervalOpt.get();
                Instant anchor = parseInstantOrNull(item.lastFiredAt());
                if (anchor == null) anchor = createdAt;
                if (anchor == null) anchor = effectiveFrom;
                Instant cursor = anchor.plusMillis(intervalMs);
                if (cursor.isBefore(effectiveFrom)) {
                    long diff = effectiveFrom.toEpochMilli() - anchor.toEpochMilli();
                    long steps = (diff + intervalMs - 1L) / intervalMs;
                    cursor = anchor.plusMillis(Math.multiplyExact(Math.max(1L, steps), intervalMs));
                } else if (cursor.isAfter(effectiveFrom) && anchor.isAfter(effectiveFrom)) {
                    // Step back from anchor to the earliest slot >= effectiveFrom (createdAt)
                    long diffBack = anchor.toEpochMilli() - effectiveFrom.toEpochMilli();
                    long stepsBack = diffBack / intervalMs;
                    cursor = anchor.minusMillis(Math.multiplyExact(stepsBack, intervalMs));
                    if (cursor.isBefore(effectiveFrom)) {
                        cursor = cursor.plusMillis(intervalMs);
                    }
                }
                long currentEpochDay = Long.MIN_VALUE;
                int dayCount = 0;
                while (!cursor.isAfter(to) && out.size() < maxCount) {
                    if (maxPerDay > 0) {
                        long day = cursor.atZone(zone).toLocalDate().toEpochDay();
                        if (day != currentEpochDay) {
                            currentEpochDay = day;
                            dayCount = 0;
                        }
                        if (dayCount >= maxPerDay) {
                            Instant nextDayStart = cursor.atZone(zone).toLocalDate().plusDays(1)
                                    .atStartOfDay(zone).toInstant();
                            long diff = nextDayStart.toEpochMilli() - anchor.toEpochMilli();
                            long steps = Math.max(1L, (diff + intervalMs - 1L) / intervalMs);
                            cursor = anchor.plusMillis(Math.multiplyExact(steps, intervalMs));
                            continue;
                        }
                        dayCount++;
                    }
                    out.add(cursor);
                    cursor = cursor.plusMillis(intervalMs);
                }
            }
            case CRON -> {
                Optional<CronExpression> cronOpt = parseCron(item.schedule());
                if (cronOpt.isEmpty()) return List.of();
                Instant cursor = effectiveFrom.minusSeconds(1);
                long currentEpochDay = Long.MIN_VALUE;
                int dayCount = 0;
                while (out.size() < maxCount) {
                    Optional<Instant> next = cronOpt.get().nextAfter(cursor, zone);
                    if (next.isEmpty() || next.get().isAfter(to)) {
                        break;
                    }
                    Instant inst = next.get();
                    if (maxPerDay > 0) {
                        long day = inst.atZone(zone).toLocalDate().toEpochDay();
                        if (day != currentEpochDay) {
                            currentEpochDay = day;
                            dayCount = 0;
                        }
                        if (dayCount >= maxPerDay) {
                            Instant nextDayStart = inst.atZone(zone).toLocalDate().plusDays(1)
                                    .atStartOfDay(zone).toInstant();
                            cursor = nextDayStart.minusSeconds(1);
                            continue;
                        }
                        dayCount++;
                    }
                    out.add(inst);
                    cursor = inst;
                }
            }
        }
        return out;
    }

    private static BitSet parseField(String field, int min, int max, boolean isDow) {
        BitSet bits = new BitSet(max + 1);
        for (String rawPart : field.trim().split(",")) {
            String part = rawPart.trim();
            if (part.isEmpty()) {
                throw new IllegalArgumentException("Empty cron segment");
            }
            int step = 1;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                step = Integer.parseInt(part.substring(slash + 1).trim());
                if (step <= 0) {
                    throw new IllegalArgumentException("Cron step must be > 0");
                }
                part = part.substring(0, slash).trim();
            }
            int start;
            int end;
            if ("*".equals(part)) {
                start = min;
                end = isDow ? 6 : max;
            } else if (part.contains("-")) {
                String[] range = part.split("-", 2);
                start = Integer.parseInt(range[0].trim());
                end = Integer.parseInt(range[1].trim());
            } else {
                start = Integer.parseInt(part);
                end = slash >= 0 ? (isDow ? 6 : max) : start;
            }
            if (start < min || end > max || start > end) {
                throw new IllegalArgumentException("Cron value out of bounds: " + rawPart);
            }
            for (int v = start; v <= end; v += step) {
                int normalized = (isDow && v == 7) ? 0 : v;
                bits.set(normalized);
            }
        }
        if (bits.isEmpty()) {
            throw new IllegalArgumentException("Cron field matched no values: " + field);
        }
        return bits;
    }

    public record CronExpression(
            BitSet minutes,
            BitSet hours,
            BitSet daysOfMonth,
            BitSet months,
            BitSet daysOfWeek,
            boolean domWildcard,
            boolean dowWildcard
    ) {
        public boolean matches(ZonedDateTime dt) {
            if (!months.get(dt.getMonthValue())) return false;
            if (!hours.get(dt.getHour())) return false;
            if (!minutes.get(dt.getMinute())) return false;
            int dom = dt.getDayOfMonth();
            int dow = dt.getDayOfWeek().getValue() % 7;
            boolean domMatch = daysOfMonth.get(dom);
            boolean dowMatch = daysOfWeek.get(dow);
            if (domWildcard && dowWildcard) return true;
            if (domWildcard) return dowMatch;
            if (dowWildcard) return domMatch;
            return domMatch || dowMatch;
        }

        public Optional<Instant> nextAfter(Instant after, ZoneId zone) {
            ZonedDateTime dt = after.atZone(zone).truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
            for (int i = 0; i < MAX_CRON_SEARCH_MINUTES; i++) {
                if (!months.get(dt.getMonthValue())) {
                    dt = dt.plusMonths(1).withDayOfMonth(1).withHour(0).withMinute(0);
                    continue;
                }
                int dom = dt.getDayOfMonth();
                int dow = dt.getDayOfWeek().getValue() % 7;
                boolean dayOk = (domWildcard && dowWildcard)
                        || (domWildcard && daysOfWeek.get(dow))
                        || (dowWildcard && daysOfMonth.get(dom))
                        || (!domWildcard && !dowWildcard && (daysOfMonth.get(dom) || daysOfWeek.get(dow)));
                if (!dayOk) {
                    dt = dt.plusDays(1).withHour(0).withMinute(0);
                    continue;
                }
                if (!hours.get(dt.getHour())) {
                    dt = dt.plusHours(1).withMinute(0);
                    continue;
                }
                if (minutes.get(dt.getMinute())) {
                    return Optional.of(dt.toInstant());
                }
                dt = dt.plusMinutes(1);
            }
            return Optional.empty();
        }
    }
}
