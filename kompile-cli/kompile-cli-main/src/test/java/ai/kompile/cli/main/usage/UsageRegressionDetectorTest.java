/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.cli.main.chat.exec.ChatHarnessCapabilities;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Alarm;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Kind;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Severity;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Snapshot;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UsageRegressionDetectorTest {

    private static final String ACCOUNT = "claude:00000000000000aa";
    private static final String FIVE_HOUR = "5-hour window";
    private static final String SEVEN_DAY = "7-day window";
    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");

    @TempDir
    Path tempDir;

    @Test
    void detectsQuotaBurnRegressionAndCrossWindowDivergence() {
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();

        // Baseline week (days -11..-10): 5-hour drains 1.0%/$, 7-day drains 0.5%/$.
        Instant baseStart = NOW.minus(Duration.ofDays(11));
        addQuotaSeries(baseStart, 1.0, 0.5, readings, entries);

        // Current week (days -3..-2): 5-hour drains 1.8%/$ (+80%, #97074 signature!), 7-day stays 0.5%/$.
        Instant curStart = NOW.minus(Duration.ofDays(3));
        addQuotaSeries(curStart, 1.8, 0.5, readings, entries);

        Snapshot snapshot = UsageRegressionDetector.analyze(NOW, Duration.ofDays(7), readings, entries);

        Alarm burnAlarm = snapshot.alarms().stream()
                .filter(a -> a.kind() == Kind.QUOTA_BURN_REGRESSION && FIVE_HOUR.equals(a.window()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("expected QUOTA_BURN_REGRESSION on 5-hour window: " + snapshot.alarms()));
        assertEquals(Severity.CRITICAL, burnAlarm.severity());
        assertEquals("claude", burnAlarm.provider());
        assertTrue(burnAlarm.ratio() >= 1.75, "ratio=" + burnAlarm.ratio());

        Alarm divergence = snapshot.alarms().stream()
                .filter(a -> a.kind() == Kind.CROSS_WINDOW_DIVERGENCE)
                .findFirst()
                .orElseThrow(() -> new AssertionError("expected CROSS_WINDOW_DIVERGENCE: " + snapshot.alarms()));
        assertEquals(Severity.CRITICAL, divergence.severity());
        assertTrue(divergence.ratio() >= 1.75, "divergence=" + divergence.ratio());

        // 7-day window stayed constant at 0.5%/$ so it must NOT trigger a burn regression.
        assertFalse(snapshot.alarms().stream()
                .anyMatch(a -> a.kind() == Kind.QUOTA_BURN_REGRESSION && SEVEN_DAY.equals(a.window())));
    }

    @Test
    void staysQuietWhenQuotaRatesAreStableWeekOverWeek() {
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();

        addQuotaSeries(NOW.minus(Duration.ofDays(11)), 1.0, 0.5, readings, entries);
        addQuotaSeries(NOW.minus(Duration.ofDays(3)), 1.05, 0.5, readings, entries);

        Snapshot snapshot = UsageRegressionDetector.analyze(NOW, Duration.ofDays(7), readings, entries);
        assertTrue(snapshot.alarms().stream().noneMatch(a -> a.kind() == Kind.QUOTA_BURN_REGRESSION
                || a.kind() == Kind.CROSS_WINDOW_DIVERGENCE), snapshot.alarms().toString());
    }

    @Test
    void detectsCacheHitDropAndPerRequestCostSpike() {
        List<Entry> entries = new ArrayList<>();
        // Baseline: 15 requests, 85% cache read hit rate, $0.10/req.
        for (int i = 0; i < 15; i++) {
            entries.add(tokenEntry(NOW.minus(Duration.ofDays(10)).plusSeconds(i * 60L),
                    "anthropic", "claude-opus-5-5", 10_000, 2_000, 85_000, 5_000, 0.10));
        }
        // Current: 15 requests, 50% cache read hit rate (-35pp!), $0.20/req (2.0x!).
        for (int i = 0; i < 15; i++) {
            entries.add(tokenEntry(NOW.minus(Duration.ofDays(2)).plusSeconds(i * 60L),
                    "anthropic", "claude-opus-5-5", 40_000, 2_000, 50_000, 10_000, 0.20));
        }

        Snapshot snapshot = UsageRegressionDetector.analyze(NOW, Duration.ofDays(7), List.of(), entries);

        Alarm cacheAlarm = snapshot.alarms().stream()
                .filter(a -> a.kind() == Kind.CACHE_HIT_DROP)
                .findFirst()
                .orElseThrow(() -> new AssertionError("expected CACHE_HIT_DROP: " + snapshot.alarms()));
        assertEquals(Severity.CRITICAL, cacheAlarm.severity());
        assertEquals("claude", cacheAlarm.provider());

        Alarm spikeAlarm = snapshot.alarms().stream()
                .filter(a -> a.kind() == Kind.PER_REQUEST_SPIKE)
                .findFirst()
                .orElseThrow(() -> new AssertionError("expected PER_REQUEST_SPIKE: " + snapshot.alarms()));
        assertEquals(Severity.WARNING, spikeAlarm.severity());
        assertEquals(2.0, spikeAlarm.ratio(), 0.01);
    }

    @Test
    void ignoresLowVolumeNoiseBelowSampleFloors() {
        List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            entries.add(tokenEntry(NOW.minus(Duration.ofDays(10)).plusSeconds(i * 60L),
                    "anthropic", "claude-opus-5-5", 500, 100, 5_000, 500, 0.01));
            entries.add(tokenEntry(NOW.minus(Duration.ofDays(2)).plusSeconds(i * 60L),
                    "anthropic", "claude-opus-5-5", 5_000, 100, 500, 500, 0.05));
        }
        Snapshot snapshot = UsageRegressionDetector.analyze(NOW, Duration.ofDays(7), List.of(), entries);
        assertTrue(snapshot.alarms().isEmpty(), snapshot.alarms().toString());
    }

    @Test
    void detectsWeeklyVolumeSurgeAboveFloor() {
        List<Entry> entries = new ArrayList<>();
        // Baseline: 12 requests @ $0.25 = $3.00.
        for (int i = 0; i < 12; i++) {
            entries.add(tokenEntry(NOW.minus(Duration.ofDays(10)).plusSeconds(i * 60L),
                    "openai", "gpt-5.4", 10_000, 2_000, 0, 0, 0.25));
        }
        // Current: 40 requests @ $0.25 = $10.00 (3.33x WoW, >= $5 floor).
        for (int i = 0; i < 40; i++) {
            entries.add(tokenEntry(NOW.minus(Duration.ofDays(2)).plusSeconds(i * 60L),
                    "openai", "gpt-5.4", 10_000, 2_000, 0, 0, 0.25));
        }
        Snapshot snapshot = UsageRegressionDetector.analyze(NOW, Duration.ofDays(7), List.of(), entries);
        Alarm surge = snapshot.alarms().stream()
                .filter(a -> a.kind() == Kind.WEEKLY_VOLUME_SURGE)
                .findFirst()
                .orElseThrow(() -> new AssertionError("expected WEEKLY_VOLUME_SURGE: " + snapshot.alarms()));
        assertEquals(Severity.WARNING, surge.severity());
        assertEquals("openai", surge.provider());
        assertTrue(surge.ratio() > 3.0);
    }

    @Test
    void cacheRoundTripsAtomicallyAndToleratesMalformedFiles() throws Exception {
        Path cache = tempDir.resolve("usage-alarms.json");
        Alarm sample = new Alarm(
                "QUOTA_BURN_REGRESSION|claude:aa|claude-opus-5-5|5-hour window|2026-W50",
                Severity.WARNING, Kind.QUOTA_BURN_REGRESSION, "claude", ACCOUNT, "claude (aa)",
                "claude-opus-5-5", FIVE_HOUR, 1.0, 1.6, 1.6, "%/$",
                "claude (aa) 5-hour window: quota drain +60% WoW", "Prior vs current");
        Snapshot original = new Snapshot(NOW, Duration.ofDays(7), List.of(sample));

        UsageRegressionCache.write(cache, original);
        Optional<Snapshot> loaded = UsageRegressionCache.read(cache);
        assertTrue(loaded.isPresent());
        assertEquals(1, loaded.get().alarms().size());
        assertEquals(sample, loaded.get().alarms().get(0));
        assertFalse(UsageRegressionCache.isStale(loaded.get(), NOW.plus(Duration.ofMinutes(10))));
        assertTrue(UsageRegressionCache.isStale(loaded.get(), NOW.plus(Duration.ofMinutes(31))));

        // Capabilities JSON serializes usageAlarms cleanly for the web harness.
        ChatHarnessCapabilities.Report cap = new ChatHarnessCapabilities.Report(
                "kompile-cli-main", true, "ready", "anthropic", "claude-opus-5-5", "local",
                200_000, 8_192, 180_000, 0.85, true, false, false, true, List.of(), List.of(sample));
        JsonNode json = JsonUtils.standardMapper().readTree(ChatHarnessCapabilities.toJson(cap));
        assertEquals(1, json.path("usageAlarms").size());
        assertEquals(sample.id(), json.path("usageAlarms").get(0).path("id").asText());
        assertEquals("WARNING", json.path("usageAlarms").get(0).path("severity").asText());

        // Malformed cache file returns empty rather than throwing.
        Files.writeString(cache, "{broken json", StandardCharsets.UTF_8);
        assertTrue(UsageRegressionCache.read(cache).isEmpty());
    }

    @Test
    void formatsWarningLinesAndProviderMatchingAliases() {
        Alarm sample = new Alarm("id-1", Severity.WARNING, Kind.CACHE_HIT_DROP, "claude", ACCOUNT, "claude",
                "claude-opus-5-5", "7-day", 85.0, 55.0, 0.65, "%", "claude cache hit dropped", "detail");
        assertTrue(UsageRegressionDetector.matchesProvider(sample, "anthropic"));
        assertTrue(UsageRegressionDetector.matchesProvider(sample, "claude-cli"));
        assertTrue(UsageRegressionDetector.matchesProvider(sample, "claude-code"));
        assertFalse(UsageRegressionDetector.matchesProvider(sample, "openai"));

        String line = UsageRegressionDetector.formatWarningLine(sample);
        assertTrue(line.startsWith("! [WARNING] "), line);

        String report = UsageRegressionDetector.formatReport(
                new Snapshot(NOW, Duration.ofDays(7), List.of(sample)), "anthropic", ZoneOffset.UTC, false);
        assertTrue(report.contains("! [WARNING] claude cache hit dropped"), report);
        assertNotNull(UsageAlarmsCommand.chatReport("claude", tempDir.resolve("empty-conv"),
                tempDir.resolve("missing-quota.jsonl"), tempDir.resolve("missing-cache.json"),
                NOW, ZoneOffset.UTC));
    }

    private static void addQuotaSeries(Instant start, double fiveHourPerUsd, double sevenDayPerUsd,
                                       List<QuotaReading> readings, List<Entry> entries) {
        Instant reset5h = start.plus(Duration.ofHours(5));
        Instant reset7d = start.plus(Duration.ofDays(7));
        double used5h = 2.0;
        double used7d = 1.0;
        readings.add(new QuotaReading(start, "claude", "route-1", ACCOUNT, "max", "claude-opus-5-5",
                List.of(new QuotaReading.Window(FIVE_HOUR, used5h, reset5h),
                        new QuotaReading.Window(SEVEN_DAY, used7d, reset7d))));
        double[] spend = {2.0, 3.0, 2.5, 4.0, 3.5, 2.0, 3.0};
        for (int i = 0; i < spend.length; i++) {
            Instant from = start.plus(Duration.ofMinutes(20L * i));
            entries.add(tokenEntry(from.plus(Duration.ofMinutes(5)), "anthropic", "claude-opus-5-5",
                    Math.round(spend[i] * 50_000), 10_000, 0, 0, spend[i]));
            used5h += spend[i] * fiveHourPerUsd;
            used7d += spend[i] * sevenDayPerUsd;
            readings.add(new QuotaReading(from.plus(Duration.ofMinutes(20)), "claude", "route-1", ACCOUNT, "max",
                    "claude-opus-5-5",
                    List.of(new QuotaReading.Window(FIVE_HOUR, used5h, reset5h),
                            new QuotaReading.Window(SEVEN_DAY, used7d, reset7d))));
        }
    }

    private static Entry tokenEntry(Instant at, String provider, String model,
                                    long input, long output, long cacheRead, long cacheWrite, double usd) {
        ModelPriceCatalog.Cost cost = new ModelPriceCatalog.Cost(usd, usd, 0, 0, 0, "test", "test", false, false);
        return new Entry(at, "sess-1", "/work/alpha", "coder", provider, model, input, output, cacheRead, cacheWrite,
                null, 0, new Detail(0, 0, "kompile", null, null, null, null, null, cost).withAccount(ACCOUNT));
    }
}
