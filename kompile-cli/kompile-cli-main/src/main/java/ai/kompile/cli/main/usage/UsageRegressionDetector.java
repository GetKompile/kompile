/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Pure week-over-week detector for provider quota burn-rate regressions and token/cache efficiency
 * drops, built directly on Kompile's existing {@link QuotaRates} fits and
 * {@code TokenUsageJournal} entries.
 *
 * <p>Compares the current rolling window {@code [now - window, now)} against the immediately
 * preceding baseline window {@code [now - 2*window, now - window)} (default 7 days each) and emits
 * structured {@link Alarm}s across five classes:</p>
 * <ul>
 *   <li>{@link Kind#QUOTA_BURN_REGRESSION}: faster quota % drain per API-equivalent $ (or M tokens)
 *       on the same account, window and model ({@code >= 1.35x} at {@code >= 2σ}).</li>
 *   <li>{@link Kind#CROSS_WINDOW_DIVERGENCE}: short window (e.g. 5h) draining faster relative to a
 *       long window (e.g. 7d) than in the prior week — the exact signature of a client/entrypoint
 *       short-window multiplier.</li>
 *   <li>{@link Kind#CACHE_HIT_DROP}: prompt cache hit rate collapsing by {@code >= 20pp} on a
 *       previously well-cached model.</li>
 *   <li>{@link Kind#PER_REQUEST_SPIKE}: mean cost/tokens per request jumping {@code >= 1.5x}.</li>
 *   <li>{@link Kind#WEEKLY_VOLUME_SURGE}: overall weekly spend or token volume jumping {@code >= 2.0x}
 *       above a minimum floor.</li>
 * </ul>
 */
public final class UsageRegressionDetector {

    public static final Duration DEFAULT_WINDOW = Duration.ofDays(7);

    static final double QUOTA_WARN_RATIO = 1.35;
    static final double QUOTA_CRITICAL_RATIO = 1.75;
    static final double QUOTA_WARN_Z = 2.0;
    static final double QUOTA_CRITICAL_Z = 2.5;

    static final double CROSS_WINDOW_WARN_RATIO = 1.35;
    static final double CROSS_WINDOW_CRITICAL_RATIO = 1.75;

    static final int MIN_MODEL_REQUESTS = 10;
    static final long MIN_MODEL_TOKENS = 100_000L;
    static final double MIN_BASELINE_CACHE_RATE = 0.40;
    static final double CACHE_DROP_WARN_PP = 20.0;
    static final double CACHE_DROP_CRITICAL_PP = 35.0;

    static final double PER_REQUEST_WARN_RATIO = 1.50;
    static final double PER_REQUEST_CRITICAL_RATIO = 2.25;

    static final long MIN_VOLUME_CURRENT_TOKENS = 1_000_000L;
    static final long MIN_VOLUME_BASELINE_TOKENS = 250_000L;
    static final double MIN_VOLUME_CURRENT_USD = 5.0;
    static final double MIN_VOLUME_BASELINE_USD = 2.0;
    static final double VOLUME_SURGE_INFO_RATIO = 2.0;
    static final double VOLUME_SURGE_WARN_RATIO = 3.0;

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

    private UsageRegressionDetector() {
    }

    public enum Severity {
        CRITICAL, WARNING, INFO
    }

    public enum Kind {
        QUOTA_BURN_REGRESSION,
        CROSS_WINDOW_DIVERGENCE,
        CACHE_HIT_DROP,
        PER_REQUEST_SPIKE,
        WEEKLY_VOLUME_SURGE
    }

    public record Alarm(
            String id,
            Severity severity,
            Kind kind,
            String provider,
            String account,
            String accountLabel,
            String model,
            String window,
            double baselineValue,
            double currentValue,
            double ratio,
            String unit,
            String summary,
            String detail) {
    }

    public record Snapshot(
            Instant computedAt,
            Duration window,
            List<Alarm> alarms) {
        public Snapshot {
            alarms = alarms == null ? List.of() : List.copyOf(alarms);
            window = window == null || window.isZero() || window.isNegative() ? DEFAULT_WINDOW : window;
        }

        public boolean hasAlarms() {
            return !alarms.isEmpty();
        }
    }

    /** Convenience entrypoint that reads Kompile's journals from disk and runs {@link #analyze}. */
    public static Snapshot evaluateFromDisk(Path conversations, Path quotaReadings, Instant now, Duration window) {
        Duration span = window == null || window.isZero() || window.isNegative() ? DEFAULT_WINDOW : window;
        Instant end = now.plusSeconds(1);
        Instant baselineStart = now.minus(span.multipliedBy(2));
        List<QuotaReading> readings = QuotaReadingJournal.read(quotaReadings, baselineStart, end);
        List<Entry> entries = UsageCostCommand.journal(conversations, null, baselineStart, end).entries();
        entries = ClaudeAccountBackfill.apply(entries, conversations);
        ModelAliases aliases = ModelAliases.learn(ModelPriceCatalog.shared(), entries);
        entries = aliases.apply(entries);
        return analyze(now, span, readings, entries);
    }

    /** Pure analysis over supplied quota readings and token-usage entries. */
    public static Snapshot analyze(Instant now, Duration window, List<QuotaReading> readings, List<Entry> entries) {
        Duration span = window == null || window.isZero() || window.isNegative() ? DEFAULT_WINDOW : window;
        Instant split = now.minus(span);
        Instant baselineStart = split.minus(span);
        String weekTag = isoWeekTag(now);

        List<QuotaReading> baseReadings = new ArrayList<>();
        List<QuotaReading> curReadings = new ArrayList<>();
        if (readings != null) {
            for (QuotaReading reading : readings) {
                if (reading == null || reading.at() == null) continue;
                if (!reading.at().isBefore(split) && !reading.at().isAfter(now)) {
                    curReadings.add(reading);
                } else if (!reading.at().isBefore(baselineStart) && reading.at().isBefore(split)) {
                    baseReadings.add(reading);
                }
            }
        }

        List<Entry> baseEntries = new ArrayList<>();
        List<Entry> curEntries = new ArrayList<>();
        if (entries != null) {
            for (Entry entry : entries) {
                if (entry == null || entry.at() == null) continue;
                if (!entry.at().isBefore(split) && !entry.at().isAfter(now)) {
                    curEntries.add(entry);
                } else if (!entry.at().isBefore(baselineStart) && entry.at().isBefore(split)) {
                    baseEntries.add(entry);
                }
            }
        }

        List<Alarm> alarms = new ArrayList<>();
        detectQuotaRegressions(baseReadings, baseEntries, baselineStart, curReadings, curEntries, split, weekTag, alarms);
        detectTokenRegressions(baseEntries, curEntries, weekTag, alarms);

        alarms.sort(Comparator
                .comparingInt((Alarm a) -> a.severity().ordinal())
                .thenComparingInt(a -> a.kind().ordinal())
                .thenComparingDouble(a -> -a.ratio())
                .thenComparing(Alarm::id));

        return new Snapshot(now, span, alarms);
    }

    private static void detectQuotaRegressions(List<QuotaReading> baseReadings, List<Entry> baseEntries,
                                               Instant baselineStart,
                                               List<QuotaReading> curReadings, List<Entry> curEntries,
                                               Instant split, String weekTag, List<Alarm> alarms) {
        if (baseReadings.isEmpty() || curReadings.isEmpty()) return;
        List<QuotaRates.Fit> baseFits = QuotaRates.fit(baseReadings, baseEntries, baselineStart);
        List<QuotaRates.Fit> curFits = QuotaRates.fit(curReadings, curEntries, split);

        Map<AccountWindowKey, QuotaRates.Fit> baseByKey = new LinkedHashMap<>();
        Map<String, List<QuotaRates.Fit>> baseByAccount = new LinkedHashMap<>();
        for (QuotaRates.Fit fit : baseFits) {
            if (!fit.enough()) continue;
            baseByKey.put(new AccountWindowKey(fit.account(), fit.window()), fit);
            baseByAccount.computeIfAbsent(fit.account(), k -> new ArrayList<>()).add(fit);
        }

        Map<String, List<QuotaRates.Fit>> curByAccount = new LinkedHashMap<>();
        for (QuotaRates.Fit fit : curFits) {
            if (!fit.enough()) continue;
            curByAccount.computeIfAbsent(fit.account(), k -> new ArrayList<>()).add(fit);
            QuotaRates.Fit baseFit = baseByKey.get(new AccountWindowKey(fit.account(), fit.window()));
            if (baseFit == null) continue;

            for (QuotaRates.Rate curRate : fit.rates().values()) {
                if (!isDirectMeasuredRate(curRate)) continue;
                QuotaRates.Rate baseRate = baseFit.rates().get(curRate.model());
                if (!isDirectMeasuredRate(baseRate)) continue;
                if (curRate.priced() != baseRate.priced()) continue;

                double ratio = curRate.percentPerUnit() / baseRate.percentPerUnit();
                if (ratio < QUOTA_WARN_RATIO) continue;

                double z = zScore(curRate.percentPerUnit(), curRate.stdError(),
                        baseRate.percentPerUnit(), baseRate.stdError());
                Severity severity;
                if (ratio >= QUOTA_CRITICAL_RATIO && (!Double.isFinite(z) || z >= QUOTA_CRITICAL_Z)) {
                    severity = Severity.CRITICAL;
                } else if (!Double.isFinite(z) || z >= QUOTA_WARN_Z) {
                    severity = Severity.WARNING;
                } else {
                    continue;
                }

                String provider = normalizedProvider(fit.vendor());
                String label = UsageAccounts.label(fit.account());
                String unit = curRate.priced() ? "%/$" : "%/Mtok";
                long pctIncrease = Math.round((ratio - 1.0) * 100.0);
                String beforeStr = formatTokensPerPercent(baseRate);
                String afterStr = formatTokensPerPercent(curRate);
                String zSuffix = Double.isFinite(z) ? String.format(Locale.ROOT, ", z=%.1f", z) : "";
                String summary = String.format(Locale.ROOT,
                        "%s %s: quota drain +%d%% WoW on %s (%s -> %s%s)",
                        label, fit.window(), pctIncrease, curRate.model(), beforeStr, afterStr, zSuffix);
                String detail = String.format(Locale.ROOT,
                        "Prior 7d rate %.3f %s (%d steps) vs current 7d %.3f %s (%d steps) — run /cost quota",
                        baseRate.percentPerUnit(), unit, baseRate.movingIntervals(),
                        curRate.percentPerUnit(), unit, curRate.movingIntervals());
                alarms.add(new Alarm(
                        alarmId(Kind.QUOTA_BURN_REGRESSION, fit.account(), curRate.model(), fit.window(), weekTag),
                        severity, Kind.QUOTA_BURN_REGRESSION, provider, fit.account(), label,
                        curRate.model(), fit.window(), baseRate.percentPerUnit(), curRate.percentPerUnit(),
                        ratio, unit, summary, detail));
            }
        }

        // Cross-window divergence: short window (<= 24h) vs long window (>= 7d) on the same account & model.
        for (Map.Entry<String, List<QuotaRates.Fit>> entry : curByAccount.entrySet()) {
            String account = entry.getKey();
            List<QuotaRates.Fit> curList = entry.getValue();
            List<QuotaRates.Fit> baseList = baseByAccount.get(account);
            if (baseList == null || curList.size() < 2 || baseList.size() < 2) continue;

            for (QuotaRates.Fit curShort : curList) {
                Duration shortLen = QuotaRates.length(curShort.window());
                if (shortLen == null || shortLen.toHours() > 24) continue;
                QuotaRates.Fit baseShort = baseByKey.get(new AccountWindowKey(account, curShort.window()));
                if (baseShort == null) continue;

                for (QuotaRates.Fit curLong : curList) {
                    Duration longLen = QuotaRates.length(curLong.window());
                    if (longLen == null || longLen.toDays() < 7) continue;
                    QuotaRates.Fit baseLong = baseByKey.get(new AccountWindowKey(account, curLong.window()));
                    if (baseLong == null) continue;

                    for (QuotaRates.Rate cs : curShort.rates().values()) {
                        if (!isDirectMeasuredRate(cs)) continue;
                        QuotaRates.Rate bs = baseShort.rates().get(cs.model());
                        QuotaRates.Rate cl = curLong.rates().get(cs.model());
                        QuotaRates.Rate bl = baseLong.rates().get(cs.model());
                        if (!isDirectMeasuredRate(bs) || !isDirectMeasuredRate(cl) || !isDirectMeasuredRate(bl)) continue;

                        double baseRatio = bs.percentPerUnit() / bl.percentPerUnit();
                        double curRatio = cs.percentPerUnit() / cl.percentPerUnit();
                        if (baseRatio <= 0 || curRatio <= 0) continue;
                        double divergence = curRatio / baseRatio;
                        if (divergence < CROSS_WINDOW_WARN_RATIO) continue;

                        Severity severity = divergence >= CROSS_WINDOW_CRITICAL_RATIO
                                ? Severity.CRITICAL : Severity.WARNING;
                        String provider = normalizedProvider(curShort.vendor());
                        String label = UsageAccounts.label(account);
                        String windowPair = curShort.window() + " vs " + curLong.window();
                        String summary = String.format(Locale.ROOT,
                                "%s: %s draining %.2fx faster relative to %s WoW on %s (possible client/entrypoint weighting)",
                                label, curShort.window(), divergence, curLong.window(), cs.model());
                        String detail = String.format(Locale.ROOT,
                                "Short/long burn ratio moved %.2fx -> %.2fx WoW — check client entrypoint & /cost quota",
                                baseRatio, curRatio);
                        alarms.add(new Alarm(
                                alarmId(Kind.CROSS_WINDOW_DIVERGENCE, account, cs.model(), windowPair, weekTag),
                                severity, Kind.CROSS_WINDOW_DIVERGENCE, provider, account, label,
                                cs.model(), windowPair, baseRatio, curRatio, divergence, "x", summary, detail));
                    }
                }
            }
        }
    }

    private static void detectTokenRegressions(List<Entry> baseEntries, List<Entry> curEntries,
                                               String weekTag, List<Alarm> alarms) {
        if (baseEntries.isEmpty() || curEntries.isEmpty()) return;

        Map<ProviderModelKey, Aggregate> baseByModel = new LinkedHashMap<>();
        Map<ProviderModelKey, Aggregate> curByModel = new LinkedHashMap<>();
        Map<ProviderAccountKey, Aggregate> baseByProvider = new LinkedHashMap<>();
        Map<ProviderAccountKey, Aggregate> curByProvider = new LinkedHashMap<>();

        accumulate(baseEntries, baseByModel, baseByProvider);
        accumulate(curEntries, curByModel, curByProvider);

        for (Map.Entry<ProviderModelKey, Aggregate> item : curByModel.entrySet()) {
            ProviderModelKey key = item.getKey();
            Aggregate cur = item.getValue();
            Aggregate base = baseByModel.get(key);
            if (base == null) continue;
            if (base.requests < MIN_MODEL_REQUESTS || cur.requests < MIN_MODEL_REQUESTS) continue;
            if (base.totalTokens < MIN_MODEL_TOKENS || cur.totalTokens < MIN_MODEL_TOKENS) continue;

            // 1. Prompt cache hit-rate collapse.
            double baseCacheDenom = base.input + base.cacheRead + base.cacheWrite;
            double curCacheDenom = cur.input + cur.cacheRead + cur.cacheWrite;
            if (baseCacheDenom > 0 && curCacheDenom > 0) {
                double baseHit = base.cacheRead / baseCacheDenom;
                double curHit = cur.cacheRead / curCacheDenom;
                double dropPp = (baseHit - curHit) * 100.0;
                if (baseHit >= MIN_BASELINE_CACHE_RATE && dropPp >= CACHE_DROP_WARN_PP) {
                    Severity severity = dropPp >= CACHE_DROP_CRITICAL_PP ? Severity.CRITICAL : Severity.WARNING;
                    String summary = String.format(Locale.ROOT,
                            "%s / %s: prompt cache hit rate dropped %.0fpp WoW (%.0f%% -> %.0f%%)",
                            key.provider(), key.model(), dropPp, baseHit * 100.0, curHit * 100.0);
                    String detail = String.format(Locale.ROOT,
                            "Prior 7d %d reqs (%.0f%% cached) vs current 7d %d reqs (%.0f%% cached) — check prompt prefix/cache stability",
                            base.requests, baseHit * 100.0, cur.requests, curHit * 100.0);
                    alarms.add(new Alarm(
                            alarmId(Kind.CACHE_HIT_DROP, key.provider(), key.model(), "cache-hit", weekTag),
                            severity, Kind.CACHE_HIT_DROP, key.provider(), null, key.provider(),
                            key.model(), "7-day", baseHit * 100.0, curHit * 100.0,
                            baseHit > 0 ? curHit / baseHit : 0.0, "%", summary, detail));
                }
            }

            // 2. Per-request cost / token spike.
            boolean bothPriced = base.pricedRequests >= MIN_MODEL_REQUESTS
                    && cur.pricedRequests >= MIN_MODEL_REQUESTS
                    && base.totalUsd > 0 && cur.totalUsd > 0;
            double basePerReq = bothPriced ? (base.totalUsd / base.pricedRequests)
                    : (base.totalTokens / (double) base.requests);
            double curPerReq = bothPriced ? (cur.totalUsd / cur.pricedRequests)
                    : (cur.totalTokens / (double) cur.requests);
            if (basePerReq > 0) {
                double ratio = curPerReq / basePerReq;
                if (ratio >= PER_REQUEST_WARN_RATIO) {
                    Severity severity = ratio >= PER_REQUEST_CRITICAL_RATIO ? Severity.CRITICAL : Severity.WARNING;
                    String unit = bothPriced ? "USD/req" : "tokens/req";
                    String beforeFmt = bothPriced ? String.format(Locale.ROOT, "$%.4f", basePerReq)
                            : compactNumber(basePerReq) + " tok";
                    String afterFmt = bothPriced ? String.format(Locale.ROOT, "$%.4f", curPerReq)
                            : compactNumber(curPerReq) + " tok";
                    String summary = String.format(Locale.ROOT,
                            "%s / %s: avg %s/request rose %.2fx WoW (%s -> %s)",
                            key.provider(), key.model(), bothPriced ? "cost" : "tokens", ratio, beforeFmt, afterFmt);
                    String detail = String.format(Locale.ROOT,
                            "Prior 7d %d reqs vs current 7d %d reqs — inspect /cost 7d --by model",
                            base.requests, cur.requests);
                    alarms.add(new Alarm(
                            alarmId(Kind.PER_REQUEST_SPIKE, key.provider(), key.model(), "per-request", weekTag),
                            severity, Kind.PER_REQUEST_SPIKE, key.provider(), null, key.provider(),
                            key.model(), "7-day", basePerReq, curPerReq, ratio, unit, summary, detail));
                }
            }
        }

        // 3. Overall weekly provider volume surge.
        for (Map.Entry<ProviderAccountKey, Aggregate> item : curByProvider.entrySet()) {
            ProviderAccountKey key = item.getKey();
            Aggregate cur = item.getValue();
            Aggregate base = baseByProvider.get(key);
            if (base == null || base.requests < MIN_MODEL_REQUESTS) continue;

            boolean useUsd = base.totalUsd >= MIN_VOLUME_BASELINE_USD && cur.totalUsd >= MIN_VOLUME_CURRENT_USD;
            boolean useTokens = !useUsd && base.totalTokens >= MIN_VOLUME_BASELINE_TOKENS
                    && cur.totalTokens >= MIN_VOLUME_CURRENT_TOKENS;
            if (!useUsd && !useTokens) continue;

            double baseVal = useUsd ? base.totalUsd : base.totalTokens;
            double curVal = useUsd ? cur.totalUsd : cur.totalTokens;
            double ratio = curVal / baseVal;
            if (ratio < VOLUME_SURGE_INFO_RATIO) continue;

            Severity severity = ratio >= VOLUME_SURGE_WARN_RATIO ? Severity.WARNING : Severity.INFO;
            String label = key.account() != null ? UsageAccounts.label(key.account()) : key.provider();
            String unit = useUsd ? "USD/7d" : "tokens/7d";
            String beforeFmt = useUsd ? String.format(Locale.ROOT, "$%.2f", baseVal) : compactNumber(baseVal) + " tok";
            String afterFmt = useUsd ? String.format(Locale.ROOT, "$%.2f", curVal) : compactNumber(curVal) + " tok";
            String summary = String.format(Locale.ROOT,
                    "%s: 7-day %s jumped %.1fx WoW (%s -> %s)",
                    label, useUsd ? "API-equiv spend" : "token volume", ratio, beforeFmt, afterFmt);
            String detail = String.format(Locale.ROOT,
                    "Prior 7d %d reqs vs current 7d %d reqs — run /cost 7d --by vendor",
                    base.requests, cur.requests);
            alarms.add(new Alarm(
                    alarmId(Kind.WEEKLY_VOLUME_SURGE, key.account() != null ? key.account() : key.provider(),
                            "*", "7-day", weekTag),
                    severity, Kind.WEEKLY_VOLUME_SURGE, key.provider(), key.account(), label,
                    null, "7-day", baseVal, curVal, ratio, unit, summary, detail));
        }
    }

    private static void accumulate(List<Entry> entries, Map<ProviderModelKey, Aggregate> byModel,
                                   Map<ProviderAccountKey, Aggregate> byProvider) {
        for (Entry entry : entries) {
            String provider = normalizedProvider(entry.provider());
            if (provider.isEmpty()) continue;
            String model = entry.model() == null || entry.model().isBlank() ? null : entry.model().strip();
            String account = QuotaRates.account(entry);
            Double usd = entry.costUsd();

            byProvider.computeIfAbsent(new ProviderAccountKey(provider, account), k -> new Aggregate())
                    .add(entry, usd);
            if (model != null) {
                byModel.computeIfAbsent(new ProviderModelKey(provider, model), k -> new Aggregate())
                        .add(entry, usd);
            }
        }
    }

    private static boolean isDirectMeasuredRate(QuotaRates.Rate rate) {
        return rate != null
                && rate.measured()
                && rate.sharedWith() == null
                && rate.movingIntervals() >= QuotaRates.MIN_MOVING
                && rate.percentPerUnit() > 0;
    }

    private static double zScore(double cur, double curSe, double base, double baseSe) {
        if (!Double.isFinite(curSe) || !Double.isFinite(baseSe)) return Double.NaN;
        double combined = Math.hypot(curSe, baseSe);
        if (combined == 0.0) {
            return cur > base ? Double.POSITIVE_INFINITY : 0.0;
        }
        return (cur - base) / combined;
    }

    /** True when {@code alarm} belongs to the same provider family as {@code activeProvider}. */
    public static boolean matchesProvider(Alarm alarm, String activeProvider) {
        if (alarm == null || activeProvider == null || activeProvider.isBlank()) return false;
        String wanted = normalizedProvider(activeProvider);
        String actual = normalizedProvider(alarm.provider());
        return !wanted.isEmpty() && wanted.equals(actual);
    }

    /** Canonical provider family name so {@code claude-cli}, {@code claude}, and {@code anthropic} align. */
    public static String normalizedProvider(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String lower = raw.strip().toLowerCase(Locale.ROOT);
        if (lower.equals("claude") || lower.equals("claude-cli") || lower.equals("claude-code")
                || lower.equals("anthropic")) {
            return "claude";
        }
        if (lower.equals("codex") || lower.equals("codex-cli") || lower.equals("chatgpt")
                || lower.equals("openai")) {
            return "openai";
        }
        if (lower.equals("agy") || lower.equals("antigravity") || lower.equals("gemini")
                || lower.equals("google")) {
            return "gemini";
        }
        if (lower.equals("opencode") || lower.equals("opencode-go")) {
            return "opencode";
        }
        if (lower.equals("zai") || lower.equals("z.ai")) {
            return "zai";
        }
        return lower;
    }

    /** Single warning line prefixed with {@code ! } so {@code CostReportComponent} renders it as a warning card. */
    public static String formatWarningLine(Alarm alarm) {
        if (alarm == null) return "";
        return "! [" + alarm.severity().name() + "] " + alarm.summary();
    }

    /** Full human-readable or JSON report for {@code kompile usage alarms} and {@code /usage alarms}. */
    public static String formatReport(Snapshot snapshot, String providerFilter, ZoneId zone, boolean json) {
        List<Alarm> filtered = filterAlarms(snapshot, providerFilter);
        if (json) {
            try {
                return MAPPER.writerWithDefaultPrettyPrinter()
                        .writeValueAsString(toJson(new Snapshot(snapshot.computedAt(), snapshot.window(), filtered)));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Could not serialize usage alarms", e);
            }
        }
        ZoneId displayZone = zone == null ? ZoneId.systemDefault() : zone;
        long days = Math.max(1, snapshot.window().toDays());
        StringBuilder out = new StringBuilder();
        out.append("Usage regression alarms (current ").append(days).append("d vs prior ").append(days)
                .append("d, as of ").append(MINUTE.format(snapshot.computedAt().atZone(displayZone))).append(")\n");
        if (providerFilter != null && !providerFilter.isBlank()) {
            out.append("Filter: provider=").append(providerFilter.strip()).append('\n');
        }
        if (filtered.isEmpty()) {
            out.append("No week-over-week quota or token regressions detected.\n");
            return out.toString();
        }
        out.append('\n');
        for (Alarm alarm : filtered) {
            out.append(formatWarningLine(alarm)).append('\n');
            if (alarm.detail() != null && !alarm.detail().isBlank()) {
                out.append("  ").append(alarm.detail()).append('\n');
            }
        }
        return out.toString();
    }

    /** Filters {@code snapshot.alarms()} by optional provider family name. */
    public static List<Alarm> filterAlarms(Snapshot snapshot, String providerFilter) {
        if (snapshot == null || snapshot.alarms().isEmpty()) return List.of();
        if (providerFilter == null || providerFilter.isBlank()) return snapshot.alarms();
        return snapshot.alarms().stream()
                .filter(alarm -> matchesProvider(alarm, providerFilter))
                .toList();
    }

    public static ObjectNode toJson(Snapshot snapshot) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("computedAt", snapshot.computedAt().toString());
        root.put("windowDays", Math.max(1, snapshot.window().toDays()));
        ArrayNode arr = root.putArray("alarms");
        for (Alarm alarm : snapshot.alarms()) {
            arr.add(alarmToJson(alarm));
        }
        return root;
    }

    public static ObjectNode alarmToJson(Alarm alarm) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", alarm.id());
        node.put("severity", alarm.severity().name());
        node.put("kind", alarm.kind().name());
        node.put("provider", alarm.provider());
        if (alarm.account() != null) node.put("account", alarm.account());
        if (alarm.accountLabel() != null) node.put("accountLabel", alarm.accountLabel());
        if (alarm.model() != null) node.put("model", alarm.model());
        if (alarm.window() != null) node.put("window", alarm.window());
        node.put("baselineValue", alarm.baselineValue());
        node.put("currentValue", alarm.currentValue());
        node.put("ratio", alarm.ratio());
        node.put("unit", alarm.unit());
        node.put("summary", alarm.summary());
        node.put("detail", alarm.detail());
        return node;
    }

    public static Snapshot fromJson(JsonNode root) {
        if (root == null || !root.isObject()) return null;
        String computedText = root.path("computedAt").asText("");
        if (computedText.isBlank()) return null;
        Instant computedAt;
        try {
            computedAt = Instant.parse(computedText);
        } catch (RuntimeException invalid) {
            return null;
        }
        long windowDays = root.path("windowDays").asLong(7);
        Duration window = Duration.ofDays(Math.max(1, windowDays));
        List<Alarm> alarms = new ArrayList<>();
        JsonNode arr = root.path("alarms");
        if (arr.isArray()) {
            for (JsonNode item : arr) {
                Alarm alarm = alarmFromJson(item);
                if (alarm != null) alarms.add(alarm);
            }
        }
        return new Snapshot(computedAt, window, alarms);
    }

    private static Alarm alarmFromJson(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        try {
            String id = node.path("id").asText("");
            String summary = node.path("summary").asText("");
            if (id.isBlank() || summary.isBlank()) return null;
            Severity severity = Severity.valueOf(node.path("severity").asText("WARNING"));
            Kind kind = Kind.valueOf(node.path("kind").asText("WEEKLY_VOLUME_SURGE"));
            return new Alarm(
                    id,
                    severity,
                    kind,
                    node.path("provider").asText(""),
                    textOrNull(node.get("account")),
                    textOrNull(node.get("accountLabel")),
                    textOrNull(node.get("model")),
                    textOrNull(node.get("window")),
                    node.path("baselineValue").asDouble(0.0),
                    node.path("currentValue").asDouble(0.0),
                    node.path("ratio").asDouble(0.0),
                    node.path("unit").asText(""),
                    summary,
                    node.path("detail").asText(""));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull()) return null;
        String value = node.asText("");
        return value.isBlank() ? null : value;
    }

    private static String alarmId(Kind kind, String scope, String model, String window, String weekTag) {
        return kind.name() + "|" + Objects.toString(scope, "") + "|"
                + Objects.toString(model, "") + "|" + Objects.toString(window, "") + "|" + weekTag;
    }

    private static String isoWeekTag(Instant now) {
        var date = now.atOffset(ZoneOffset.UTC).toLocalDate();
        WeekFields iso = WeekFields.ISO;
        return String.format(Locale.ROOT, "%d-W%02d",
                date.get(iso.weekBasedYear()), date.get(iso.weekOfWeekBasedYear()));
    }

    private static String formatTokensPerPercent(QuotaRates.Rate rate) {
        double tokens = rate.priced() ? rate.tokensPerPercent() : rate.unitsPerPercent() * 1_000_000.0;
        if (Double.isFinite(tokens) && tokens > 0) {
            return "1% ≈ " + compactNumber(tokens) + " tok";
        }
        return String.format(Locale.ROOT, "%.3f %s", rate.percentPerUnit(), rate.priced() ? "%/$" : "%/Mtok");
    }

    private static String compactNumber(double value) {
        if (!Double.isFinite(value)) return "?";
        double abs = Math.abs(value);
        if (abs >= 1_000_000_000.0) return String.format(Locale.ROOT, "%.1fB", value / 1_000_000_000.0);
        if (abs >= 1_000_000.0) return String.format(Locale.ROOT, "%.2fM", value / 1_000_000.0);
        if (abs >= 1_000.0) return String.format(Locale.ROOT, "%.0fk", value / 1_000.0);
        return String.format(Locale.ROOT, "%.0f", value);
    }

    private record AccountWindowKey(String account, String window) {
    }

    private record ProviderModelKey(String provider, String model) {
    }

    private record ProviderAccountKey(String provider, String account) {
    }

    private static final class Aggregate {
        int requests;
        int pricedRequests;
        long input;
        long output;
        long cacheRead;
        long cacheWrite;
        long totalTokens;
        double totalUsd;

        void add(Entry entry, Double usd) {
            requests++;
            input += entry.input();
            output += entry.output();
            cacheRead += entry.cacheRead();
            cacheWrite += entry.cacheWrite();
            totalTokens += entry.total();
            if (usd != null && Double.isFinite(usd) && usd >= 0) {
                pricedRequests++;
                totalUsd += usd;
            }
        }
    }
}
