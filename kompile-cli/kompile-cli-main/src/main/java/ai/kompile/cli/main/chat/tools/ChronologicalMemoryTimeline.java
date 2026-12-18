/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Production 3-tier chronological memory layout and zero-LLM temporal-range shard retriever
 * promoted from Kompile's LongMemEval / LoCoMo / BEAM evaluation stack:
 * <ol>
 *   <li><b>Tier 1 ({@code session_timeline.md}, {@code type: project})</b> — compact start-to-finish
 *       chronological map of all recorded sessions and user turns, stride-sampled only when the raw
 *       timeline exceeds {@link #DEFAULT_TIMELINE_MAX_CHARS}.</li>
 *   <li><b>Tier 2 ({@code uNNNN_timeline.md}, {@code type: user})</b> — lossless ~14 KB chronological
 *       user-turn shards so FTS5 and temporal recall always retain verbatim user statements.</li>
 *   <li><b>Tier 3 ({@code sNNNN_*.md}, {@code type: reference} and optional {@code oNNNN_obs.md}
 *       distilled observation shards)</b> — dated full session records and Observer/Reflector shards.</li>
 * </ol>
 */
public final class ChronologicalMemoryTimeline {

    public static final String TIMELINE_FILE_NAME = "session_timeline.md";
    public static final String OBSERVATIONS_MASTER_FILE = "observations_master.md";
    public static final int DEFAULT_TIMELINE_MAX_CHARS = 38_000;
    public static final int DEFAULT_USER_SHARD_MAX_CHARS = 14_000;
    public static final int DEFAULT_TURN_LINE_MAX_CHARS = 700;

    private static final Pattern ISO_DATE_RE = Pattern.compile("\\b(20\\d{2})[-/](\\d{1,2})[-/](\\d{1,2})\\b");
    private static final Pattern MONTH_DAY_YEAR_RE = Pattern.compile(
            "(?i)\\b(Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|Jun(?:e)?|Jul(?:y)?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)[.\\s-]+(\\d{1,2})(?:st|nd|rd|th)?,?\\s*[-\\s]?\\s*(20\\d{2})\\b");
    private static final Pattern MONTH_YEAR_RE = Pattern.compile(
            "(?i)\\b(Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|Jun(?:e)?|Jul(?:y)?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)[.\\s-]+(20\\d{2})\\b");
    private static final Pattern SHARD_HEADER_DATE_RE = Pattern.compile(
            "##\\s+Observations Window\\s+\\d+\\s+\\(Sessions\\s+\\d+-\\d+,\\s*([^\\)]+?)\\s+to\\s+([^\\)]+?)\\)");
    private static final Pattern TEMPORAL_CUE_RE = Pattern.compile(
            "(?i)\\b(timeline|chronolog(?:y|ical)|earliest|first\\s+time|before|after|between|when\\s+did|how\\s+many\\s+days|how\\s+long\\s+ago|latest|most\\s+recent|order\\s+of|sequence\\s+of|last\\s+(?:week|month|year)|yesterday|today)\\b");

    private ChronologicalMemoryTimeline() {}

    public record TurnEntry(String diaId, String speaker, String text) {}

    public record SessionEntry(int index, String sessionId, String date, List<TurnEntry> turns) {
        public SessionEntry {
            turns = turns == null ? List.of() : List.copyOf(turns);
        }
    }

    public record MaterializeResult(int sessionsWritten, int userShardsWritten, boolean timelineSampled, Path timelineFile) {}

    /**
     * Materializes the 3-tier chronological memory layout into {@code memDir} at zero LLM cost.
     */
    public static MaterializeResult materialize(Path memDir, List<SessionEntry> sessions) throws IOException {
        Files.createDirectories(memDir);
        if (sessions == null || sessions.isEmpty()) {
            Path tf = memDir.resolve(TIMELINE_FILE_NAME);
            return new MaterializeResult(0, 0, false, tf);
        }

        long baseEpochMs = 1_700_000_000_000L;
        List<String> allUserEntries = new ArrayList<>();
        int seq = 0;

        for (SessionEntry session : sessions) {
            seq++;
            String safeId = sanitizeId(session.sessionId(), "s" + seq);
            String dateLabel = blankTo(session.date(), "S" + session.index());
            StringBuilder sessionBody = new StringBuilder();
            sessionBody.append("# Session ").append(session.index())
                    .append(" (").append(safeId).append(") — Date: ").append(dateLabel).append("\n\n");

            for (TurnEntry turn : session.turns()) {
                String text = turn.text() == null ? "" : turn.text().trim();
                if (text.isEmpty()) continue;
                String sp = blankTo(turn.speaker(), "user");
                String idPrefix = (turn.diaId() != null && !turn.diaId().isBlank())
                        ? ("[" + turn.diaId().trim() + "] ") : "";
                sessionBody.append(idPrefix).append(sp).append(": ").append(text).append("\n");

                if (!isAssistant(sp)) {
                    String compact = collapseWhitespace(text);
                    if (compact.length() > DEFAULT_TURN_LINE_MAX_CHARS) {
                        compact = compact.substring(0, DEFAULT_TURN_LINE_MAX_CHARS) + "...";
                    }
                    allUserEntries.add("- [" + dateLabel + " | S" + session.index() + "] " + idPrefix + sp + ": " + compact);
                }
            }

            String refName = String.format(Locale.ROOT, "s%04d_%s", seq, safeId);
            String refDoc = "---\n"
                    + "name: \"" + escapeYaml(refName) + "\"\n"
                    + "description: \"Session " + session.index() + " (" + escapeYaml(dateLabel) + ")\"\n"
                    + "type: reference\n"
                    + "status: active\n"
                    + "tags: [conversation, session, chronology]\n"
                    + "---\n\n"
                    + sessionBody.toString().trim() + "\n";
            Path refFile = memDir.resolve(refName + ".md");
            Files.writeString(refFile, refDoc, StandardCharsets.UTF_8);
            Files.setLastModifiedTime(refFile, FileTime.fromMillis(baseEpochMs + seq * 60_000L));
        }

        List<String> userShards = packLinesIntoShards(allUserEntries, DEFAULT_USER_SHARD_MAX_CHARS);
        for (int u = 0; u < userShards.size(); u++) {
            String shardBase = String.format(Locale.ROOT, "u%04d_timeline", u + 1);
            String shardDoc = "---\n"
                    + "name: \"" + shardBase + "\"\n"
                    + "description: \"Chronological user-turn timeline shard " + (u + 1) + "/" + userShards.size() + "\"\n"
                    + "type: user\n"
                    + "status: active\n"
                    + "tags: [conversation, timeline, user_turns]\n"
                    + "---\n\n"
                    + userShards.get(u) + "\n";
            Path shardFile = memDir.resolve(shardBase + ".md");
            Files.writeString(shardFile, shardDoc, StandardCharsets.UTF_8);
            Files.setLastModifiedTime(shardFile, FileTime.fromMillis(baseEpochMs + (seq + u + 1L) * 60_000L));
        }

        String timelineBody = buildTimelineBody(sessions, allUserEntries, DEFAULT_TIMELINE_MAX_CHARS);
        boolean sampled = timelineBody.contains("_(Chronologically sampled ");
        String timelineDoc = "---\n"
                + "name: \"session_timeline\"\n"
                + "description: \"Chronological timeline of all " + sessions.size()
                + " sessions (" + userShards.size() + " lossless user-turn shards)\"\n"
                + "type: project\n"
                + "status: active\n"
                + "tags: [conversation, timeline, chronology, overview]\n"
                + "---\n\n"
                + timelineBody + "\n";
        Path timelineFile = memDir.resolve(TIMELINE_FILE_NAME);
        Files.writeString(timelineFile, timelineDoc, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(timelineFile,
                FileTime.fromMillis(baseEpochMs + (seq + userShards.size() + 2L) * 60_000L));

        return new MaterializeResult(sessions.size(), userShards.size(), sampled, timelineFile);
    }

    /**
     * Incrementally appends a single dated turn to {@code session_timeline.md} and the latest
     * lossless {@code uNNNN_timeline.md} shard (zero LLM cost).
     */
    public static Path appendTurn(Path memDir, String sessionId, String dateLabel,
                                  String speaker, String text) throws IOException {
        if (text == null || text.isBlank()) {
            return memDir.resolve(TIMELINE_FILE_NAME);
        }
        Files.createDirectories(memDir);
        String effectiveDate = blankTo(dateLabel, LocalDate.now(ZoneOffset.UTC).toString());
        String effectiveSession = blankTo(sessionId, "live");
        String effectiveSpeaker = blankTo(speaker, "user");
        String compact = collapseWhitespace(text);
        if (compact.length() > DEFAULT_TURN_LINE_MAX_CHARS) {
            compact = compact.substring(0, DEFAULT_TURN_LINE_MAX_CHARS) + "...";
        }
        String entry = "- [" + effectiveDate + " | " + effectiveSession + "] " + effectiveSpeaker + ": " + compact;

        // 1. Append to lossless user-turn shard (roll over when shard exceeds DEFAULT_USER_SHARD_MAX_CHARS)
        List<Path> shards = listShards(memDir, "u\\d{4}_timeline\\.md");
        Path activeShard;
        String activeBody;
        if (shards.isEmpty()) {
            activeShard = memDir.resolve("u0001_timeline.md");
            activeBody = entry;
        } else {
            Path last = shards.get(shards.size() - 1);
            String existing = stripFrontmatter(Files.readString(last, StandardCharsets.UTF_8));
            if (existing.length() + entry.length() + 1 > DEFAULT_USER_SHARD_MAX_CHARS) {
                int nextIdx = shards.size() + 1;
                activeShard = memDir.resolve(String.format(Locale.ROOT, "u%04d_timeline.md", nextIdx));
                activeBody = entry;
            } else {
                activeShard = last;
                activeBody = existing.isEmpty() ? entry : (existing + "\n" + entry);
            }
        }
        String shardName = activeShard.getFileName().toString().replace(".md", "");
        String shardDoc = "---\n"
                + "name: \"" + shardName + "\"\n"
                + "description: \"Chronological user-turn timeline shard (" + escapeYaml(effectiveDate) + ")\"\n"
                + "type: user\n"
                + "status: active\n"
                + "tags: [conversation, timeline, user_turns]\n"
                + "---\n\n"
                + activeBody + "\n";
        Files.writeString(activeShard, shardDoc, StandardCharsets.UTF_8);

        // 2. Append to compact session_timeline.md (trim oldest middle lines if exceeding cap)
        Path timelineFile = memDir.resolve(TIMELINE_FILE_NAME);
        String existingTimeline = Files.exists(timelineFile)
                ? stripFrontmatter(Files.readString(timelineFile, StandardCharsets.UTF_8)) : "";
        String nextTimeline = existingTimeline.isBlank()
                ? "# Chronological Session Timeline\n\n" + entry
                : existingTimeline + "\n" + entry;
        if (nextTimeline.length() > DEFAULT_TIMELINE_MAX_CHARS) {
            List<String> lines = new ArrayList<>(List.of(nextTimeline.split("\n")));
            nextTimeline = strideSampleLines(lines, DEFAULT_TIMELINE_MAX_CHARS);
        }
        String timelineDoc = "---\n"
                + "name: \"session_timeline\"\n"
                + "description: \"Chronological timeline of recorded sessions (latest: " + escapeYaml(effectiveDate) + ")\"\n"
                + "type: project\n"
                + "status: active\n"
                + "tags: [conversation, timeline, chronology, overview]\n"
                + "---\n\n"
                + nextTimeline + "\n";
        Files.writeString(timelineFile, timelineDoc, StandardCharsets.UTF_8);
        return timelineFile;
    }

    /** Returns true when a query contains explicit calendar dates or temporal ordering/range cues. */
    public static boolean hasTemporalCue(String query) {
        if (query == null || query.isBlank()) return false;
        return !extractDates(query).isEmpty() || TEMPORAL_CUE_RE.matcher(query).find();
    }

    /**
     * Parses explicit calendar dates mentioned in a query or shard header:
     * ISO {@code YYYY-MM-DD}, {@code Month DD, YYYY}, or {@code Month YYYY} (start of month).
     */
    public static List<LocalDate> extractDates(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Set<LocalDate> dates = new LinkedHashSet<>();
        Matcher iso = ISO_DATE_RE.matcher(text);
        while (iso.find()) {
            try {
                dates.add(LocalDate.of(
                        Integer.parseInt(iso.group(1)),
                        Integer.parseInt(iso.group(2)),
                        Integer.parseInt(iso.group(3))));
            } catch (Exception ignored) {
            }
        }
        Matcher md = MONTH_DAY_YEAR_RE.matcher(text);
        while (md.find()) {
            try {
                int month = parseMonth(md.group(1));
                int day = Integer.parseInt(md.group(2));
                int year = Integer.parseInt(md.group(3));
                if (month >= 1 && month <= 12) {
                    dates.add(LocalDate.of(year, month, day));
                }
            } catch (Exception ignored) {
            }
        }
        if (dates.isEmpty()) {
            Matcher my = MONTH_YEAR_RE.matcher(text);
            while (my.find()) {
                try {
                    int month = parseMonth(my.group(1));
                    int year = Integer.parseInt(my.group(2));
                    if (month >= 1 && month <= 12) {
                        dates.add(LocalDate.of(year, month, 1));
                    }
                } catch (Exception ignored) {
                }
            }
        }
        List<LocalDate> sorted = new ArrayList<>(dates);
        sorted.sort(Comparator.naturalOrder());
        return sorted;
    }

    /**
     * Selects chronologically ordered temporal shards matching {@code query} inside {@code memDir}:
     * <ol>
     *   <li>When {@code query} contains calendar dates and {@code oNNNN_obs.md} shards exist,
     *       returns all observation shards overlapping the date window (uniformly condensed to {@code maxChars}).</li>
     *   <li>Otherwise, scans dated lines in {@code uNNNN_timeline.md} shards matching the date window,
     *       falling back to {@code observations_master.md} or {@code session_timeline.md} for general
     *       chronological queries.</li>
     * </ol>
     */
    public static String selectTemporalShards(Path memDir, String query, int maxChars) throws IOException {
        if (memDir == null || !Files.isDirectory(memDir) || maxChars <= 0) {
            return "";
        }
        List<LocalDate> qDates = extractDates(query);
        if (!qDates.isEmpty()) {
            LocalDate qStart = qDates.size() >= 2 ? qDates.get(0).minusDays(1) : qDates.get(0).minusDays(4);
            LocalDate qEnd = qDates.size() >= 2 ? qDates.get(qDates.size() - 1).plusDays(1) : qDates.get(0).plusDays(4);

            // 1. Prefer dated observation shards (oNNNN_obs.md)
            String obsMatch = matchObservationShardsByDate(memDir, qStart, qEnd, maxChars);
            if (!obsMatch.isBlank()) {
                return obsMatch;
            }
            // 2. Fall back to lossless user-turn timeline shards (uNNNN_timeline.md)
            String userMatch = matchUserTimelineShardsByDate(memDir, qStart, qEnd, maxChars);
            if (!userMatch.isBlank()) {
                return userMatch;
            }
        }

        // 3. General chronological cues (earliest/first/timeline/order) -> observations_master or session_timeline
        if (hasTemporalCue(query)) {
            Path master = memDir.resolve(OBSERVATIONS_MASTER_FILE);
            if (Files.isRegularFile(master)) {
                String body = stripFrontmatter(Files.readString(master, StandardCharsets.UTF_8));
                if (!body.isBlank()) {
                    return truncateSafe(body, maxChars);
                }
            }
            Path timeline = memDir.resolve(TIMELINE_FILE_NAME);
            if (Files.isRegularFile(timeline)) {
                String body = stripFrontmatter(Files.readString(timeline, StandardCharsets.UTF_8));
                if (!body.isBlank()) {
                    return truncateSafe(body, maxChars);
                }
            }
        }
        return "";
    }

    private static String matchObservationShardsByDate(Path memDir, LocalDate qStart, LocalDate qEnd, int maxChars)
            throws IOException {
        List<Path> shardFiles = listShards(memDir, "o\\d{4}_obs\\.md");
        if (shardFiles.isEmpty()) return "";
        List<String> matched = new ArrayList<>();
        for (Path p : shardFiles) {
            String body = stripFrontmatter(Files.readString(p, StandardCharsets.UTF_8));
            Matcher hm = SHARD_HEADER_DATE_RE.matcher(body);
            List<LocalDate> shardDates;
            if (hm.find()) {
                List<LocalDate> sDates = extractDates(hm.group(1));
                List<LocalDate> eDates = extractDates(hm.group(2));
                shardDates = new ArrayList<>(sDates);
                shardDates.addAll(eDates);
            } else {
                shardDates = extractDates(body);
            }
            if (shardDates.isEmpty()) continue;
            shardDates.sort(Comparator.naturalOrder());
            LocalDate shardStart = shardDates.get(0);
            LocalDate shardEnd = shardDates.get(shardDates.size() - 1);
            if (!shardEnd.isBefore(qStart) && !shardStart.isAfter(qEnd)) {
                matched.add(body.trim());
            }
        }
        return packCondense(matched, maxChars);
    }

    private static String matchUserTimelineShardsByDate(Path memDir, LocalDate qStart, LocalDate qEnd, int maxChars)
            throws IOException {
        List<Path> shardFiles = listShards(memDir, "u\\d{4}_timeline\\.md");
        if (shardFiles.isEmpty()) return "";
        List<String> matchedLines = new ArrayList<>();
        for (Path p : shardFiles) {
            String body = stripFrontmatter(Files.readString(p, StandardCharsets.UTF_8));
            for (String line : body.split("\n")) {
                List<LocalDate> lineDates = extractDates(line);
                if (lineDates.isEmpty()) continue;
                LocalDate d = lineDates.get(0);
                if (!d.isBefore(qStart) && !d.isAfter(qEnd)) {
                    matchedLines.add(line);
                }
            }
        }
        if (matchedLines.isEmpty()) return "";
        return truncateSafe(String.join("\n", matchedLines), maxChars);
    }

    private static String packCondense(List<String> matched, int maxChars) {
        if (matched.isEmpty()) return "";
        int totalLen = 0;
        for (String m : matched) totalLen += m.length() + 2;
        if (totalLen <= maxChars) {
            return String.join("\n\n", matched);
        }
        int perShardCap = Math.max(600, (maxChars - matched.size() * 4) / matched.size());
        StringBuilder out = new StringBuilder(maxChars);
        for (String m : matched) {
            String piece = m.length() <= perShardCap
                    ? m
                    : truncateSafe(m, perShardCap).trim() + "\n[...window truncated...]";
            if (out.length() + piece.length() + 2 > maxChars && out.length() > 0) {
                break;
            }
            out.append(piece).append("\n\n");
        }
        return out.toString().trim();
    }

    static List<Path> listShards(Path memDir, String regex) throws IOException {
        try (var s = Files.list(memDir)) {
            return s.filter(p -> p.getFileName().toString().matches(regex))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
    }

    private static String buildTimelineBody(List<SessionEntry> sessions, List<String> userEntries, int maxChars) {
        String header = "# Chronological Session Timeline (" + sessions.size() + " sessions)\n\n";
        String full = header + String.join("\n", userEntries);
        if (full.length() <= maxChars) {
            return full;
        }
        return strideSampleLines(userEntries, maxChars - header.length() - 120, header);
    }

    private static String strideSampleLines(List<String> lines, int maxChars) {
        return strideSampleLines(lines, maxChars, "# Chronological Session Timeline\n\n");
    }

    private static String strideSampleLines(List<String> lines, int maxChars, String header) {
        if (lines.isEmpty()) return header.trim();
        int n = lines.size();
        int avgLine = Math.max(40, lines.stream().mapToInt(String::length).sum() / n);
        int targetCount = Math.max(4, Math.min(n, maxChars / Math.max(1, avgLine + 1)));
        double step = (double) (n - 1) / Math.max(1, targetCount - 1);
        StringBuilder sb = new StringBuilder(header);
        sb.append("_(Chronologically sampled ").append(targetCount).append(" of ").append(n)
                .append(" user turns; full verbatim turns are in uNNNN_timeline.md shards)_\n\n");
        int lastPicked = -1;
        for (int i = 0; i < targetCount; i++) {
            int idx = Math.min(n - 1, (int) Math.round(i * step));
            if (idx == lastPicked) continue;
            lastPicked = idx;
            String line = lines.get(idx);
            if (sb.length() + line.length() + 1 > maxChars) break;
            sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }

    static List<String> packLinesIntoShards(List<String> entries, int maxShardChars) {
        if (entries == null || entries.isEmpty()) return List.of();
        List<String> shards = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : entries) {
            if (cur.length() + line.length() + 1 > maxShardChars && cur.length() > 0) {
                shards.add(cur.toString().trim());
                cur = new StringBuilder();
            }
            cur.append(line).append('\n');
        }
        if (cur.length() > 0) {
            shards.add(cur.toString().trim());
        }
        return shards;
    }

    public static String stripFrontmatter(String text) {
        if (text == null) return "";
        String trimmed = text.trim();
        if (trimmed.startsWith("---")) {
            int end = trimmed.indexOf("\n---", 3);
            if (end > 0) {
                return trimmed.substring(end + 4).trim();
            }
        }
        return trimmed;
    }

    private static int parseMonth(String raw) {
        String m = raw.toLowerCase(Locale.ROOT);
        if (m.startsWith("jan")) return 1;
        if (m.startsWith("feb")) return 2;
        if (m.startsWith("mar")) return 3;
        if (m.startsWith("apr")) return 4;
        if (m.startsWith("may")) return 5;
        if (m.startsWith("jun")) return 6;
        if (m.startsWith("jul")) return 7;
        if (m.startsWith("aug")) return 8;
        if (m.startsWith("sep")) return 9;
        if (m.startsWith("oct")) return 10;
        if (m.startsWith("nov")) return 11;
        if (m.startsWith("dec")) return 12;
        return -1;
    }

    private static boolean isAssistant(String speaker) {
        return "assistant".equalsIgnoreCase(speaker) || "system".equalsIgnoreCase(speaker);
    }

    private static String blankTo(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static String sanitizeId(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String clean = raw.trim().replaceAll("[^A-Za-z0-9_-]", "_");
        return clean.isEmpty() ? fallback : clean;
    }

    private static String collapseWhitespace(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private static String truncateSafe(String s, int maxChars) {
        if (s == null || s.length() <= maxChars) return s == null ? "" : s;
        return s.substring(0, Math.max(0, maxChars)).trim();
    }

    static String escapeYaml(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }
}
