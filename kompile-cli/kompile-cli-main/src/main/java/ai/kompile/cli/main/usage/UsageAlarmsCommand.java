/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.usage.UsageRegressionDetector.Alarm;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Snapshot;
import picocli.CommandLine;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * {@code kompile usage alarms} and {@code /usage alarms} / {@code /cost alarms}: compares the
 * current rolling window (default 7d) against the prior window to flag week-over-week quota
 * burn-rate regressions, short-vs-long window divergence, prompt cache hit-rate drops, and
 * per-request or weekly token/cost surges.
 */
@CommandLine.Command(
        name = "alarms",
        description = "Detect week-over-week quota burn-rate, cache-hit, and token-usage regressions per provider",
        mixinStandardHelpOptions = true
)
public class UsageAlarmsCommand implements Callable<Integer> {

    @CommandLine.Option(names = "--days", defaultValue = "7",
            description = "Length of each comparison window in days (default: 7, comparing last 7d vs prior 7d)")
    private int days;

    @CommandLine.Option(names = "--provider",
            description = "Filter alarms to one provider family (e.g. claude, openai, gemini, opencode, zai)")
    private String provider;

    @CommandLine.Option(names = "--refresh",
            description = "Recompute from journals now instead of using the 30-minute cache")
    private boolean refresh;

    @CommandLine.Option(names = "--json", description = "Output as JSON")
    private boolean json;

    @Override
    public Integer call() {
        System.out.print(run(UsageCostCommand.defaultConversations(), QuotaReadingJournal.defaultPath(),
                UsageRegressionCache.defaultPath(), Instant.now(), ZoneId.systemDefault()));
        return 0;
    }

    String run(Path conversations, Path quotaReadings, Path cacheFile, Instant now, ZoneId zone) {
        int clampedDays = Math.max(1, Math.min(90, days <= 0 ? 7 : days));
        Duration window = Duration.ofDays(clampedDays);
        Snapshot snapshot;
        if (!refresh && clampedDays == 7) {
            Optional<Snapshot> cached = UsageRegressionCache.read(cacheFile);
            if (cached.isPresent() && !UsageRegressionCache.isStale(cached.get(), now)) {
                snapshot = cached.get();
            } else {
                snapshot = UsageRegressionCache.computeAndCache(conversations, quotaReadings, cacheFile, now, window);
            }
        } else if (clampedDays == 7) {
            snapshot = UsageRegressionCache.computeAndCache(conversations, quotaReadings, cacheFile, now, window);
        } else {
            snapshot = UsageRegressionDetector.evaluateFromDisk(conversations, quotaReadings, now, window);
        }
        return UsageRegressionDetector.formatReport(snapshot, provider, zone, json);
    }

    /** Chat entry point for {@code /usage alarms [provider] [--refresh] [--json]} and {@code /cost alarms}. */
    public static String chatReport(String arguments) {
        return chatReport(arguments, UsageCostCommand.defaultConversations(), QuotaReadingJournal.defaultPath(),
                UsageRegressionCache.defaultPath(), Instant.now(), ZoneId.systemDefault());
    }

    static String chatReport(String arguments, Path conversations, Path quotaReadings, Path cacheFile,
                             Instant now, ZoneId zone) {
        UsageAlarmsCommand cmd = new UsageAlarmsCommand();
        cmd.days = 7;
        String raw = arguments == null ? "" : arguments.strip();
        if (!raw.isEmpty()) {
            String[] tokens = raw.split("\\s+");
            for (int i = 0; i < tokens.length; i++) {
                String tok = tokens[i];
                String lower = tok.toLowerCase(Locale.ROOT);
                if ("--refresh".equals(lower) || "refresh".equals(lower)) {
                    cmd.refresh = true;
                } else if ("--json".equals(lower) || "json".equals(lower)) {
                    cmd.json = true;
                } else if ("--provider".equals(lower) && i + 1 < tokens.length) {
                    cmd.provider = tokens[++i];
                } else if (lower.startsWith("--provider=")) {
                    cmd.provider = tok.substring("--provider=".length());
                } else if ("--days".equals(lower) && i + 1 < tokens.length) {
                    cmd.days = parsePositiveDays(tokens[++i], 7);
                } else if (lower.startsWith("--days=")) {
                    cmd.days = parsePositiveDays(tok.substring("--days=".length()), 7);
                } else if (!tok.startsWith("-")) {
                    cmd.provider = tok;
                }
            }
        }
        return cmd.run(conversations, quotaReadings, cacheFile, now, zone);
    }

    /**
     * Concise active alarm lines for a provider/account, read from the disk cache without blocking.
     * Triggers an async refresh when the cache is stale. Empty when no alarms apply.
     */
    public static String cachedWarningLinesForProvider(String provider, String account) {
        Optional<Snapshot> cached = UsageRegressionCache.readCached();
        UsageRegressionCache.refreshAsyncIfStale(null);
        if (cached.isEmpty() || !cached.get().hasAlarms()) return "";
        return formatMatchingLines(cached.get().alarms(), provider, account);
    }

    /** Formats matching alarms as {@code ! [SEVERITY] ...} lines; empty when none match. */
    static String formatMatchingLines(List<Alarm> alarms, String provider, String account) {
        if (alarms == null || alarms.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (Alarm alarm : alarms) {
            boolean accountMatch = account != null && !account.isBlank() && account.equals(alarm.account());
            boolean providerMatch = UsageRegressionDetector.matchesProvider(alarm, provider);
            if (accountMatch || providerMatch) {
                if (out.length() > 0) out.append('\n');
                out.append(UsageRegressionDetector.formatWarningLine(alarm));
            }
        }
        return out.toString();
    }

    private static int parsePositiveDays(String raw, int fallback) {
        try {
            int parsed = Integer.parseInt(raw.strip());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
