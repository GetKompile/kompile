package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class PlanAllowancesTest {
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    /** Go's public model list, trimmed to one model (the 2026-11-24 values). */
    private static final String GO_CATALOG = "{\"data\":[{\"id\":\"qwen4-max\",\"cost\":{\"text\":{"
            + "\"input\":{\"price\":1.5,\"cache\":{\"read\":0.075,\"write\":{\"5m\":1.875,\"1h\":3}}},"
            + "\"output\":{\"price\":4.5}}},\"go\":{\"monthly_usage\":{\"go\":15,\"go-plus\":60,\"go-teams\":20}}}]}";
    private static final String ZAI_WEEK = "Coding plan credit quota (1 week)";
    private static final String GO_WEEK = "OpenCode Go weekly limit";

    private static Entry entry(Instant at, String provider, String model, String account,
                               long input, long output, long cacheRead) {
        return new Entry(at, "chat-1", "/work/alpha", null, provider, model, input, output, cacheRead, 0, null, 0,
                new Detail(0, 0, "kompile", null, null, null, null, null, null).withAccount(account));
    }

    private static PlanAllowances allowances(String user) throws Exception {
        JsonNode catalog = MAPPER.readTree(GO_CATALOG);
        return new PlanAllowances(PlanAllowances.merged(PlanAllowances.shipped(), MAPPER.readTree(user)), () -> catalog);
    }

    @Test
    void aZaiRequestIsItsPublishedCreditsOverThePlansWindowAndHalfOffPeak() throws Exception {
        PlanAllowances allowances = allowances("{}");
        String key = UsageAccounts.apiKey("zai", "zai-plan");
        // Monday 15:00 UTC+8: peak. (10,000 × 6.9 + 100,000 × 1.7 + 1,000 × 24) / 10,000 = 26.3 credits.
        Entry peak = entry(Instant.parse("2026-11-23T07:00:00Z"), "zai", "glm-5.3", key, 10_000, 1_000, 100_000);
        assertEquals(100 * 26.3 / 60_000, allowances.percent(key, "pro", ZAI_WEEK, peak), 1e-9);
        assertEquals(100 * 26.3 / 12_000, allowances.percent(key, "pro", "Coding plan credit quota (5 hours)", peak), 1e-9);
        assertEquals(100 * 26.3 / 10_000, allowances.percent(key, "lite", ZAI_WEEK, peak), 1e-9);
        // Saturday: off-peak, half the credits.
        Entry offPeak = entry(Instant.parse("2026-11-21T07:00:00Z"), "zai", "glm-5.3", key, 10_000, 1_000, 100_000);
        assertEquals(100 * 13.15 / 60_000, allowances.percent(key, "pro", ZAI_WEEK, offPeak), 1e-9);

        assertTrue(Double.isNaN(allowances.percent(key, null, ZAI_WEEK, peak)), "no plan: not priced, never zero");
        assertTrue(Double.isNaN(allowances.percent(key, "pro", ZAI_WEEK,
                entry(peak.at(), "zai", "glm-9", key, 1, 1, 1))), "a model the table does not know");
    }

    @Test
    void anOpenCodeGoRequestIsItsDollarsAtGoPricesOverTheModelsMonthlyLimitOnThePlan() throws Exception {
        PlanAllowances allowances = allowances("{\"plans\":{\"opencode-go\":\"go-plus\"}}");
        String key = UsageAccounts.apiKey("opencode-go", "ocg");
        // 1M input × $1.50 + 10M cache reads × $0.075 = $2.25 of a $60 monthly limit on Go Plus.
        Entry request = entry(Instant.parse("2026-11-24T01:00:00Z"), "opencode", "opencode-go/qwen4-max", key,
                1_000_000, 0, 10_000_000);
        assertEquals(3.75, allowances.percent(key, null, "OpenCode Go monthly allowance", request), 1e-9);
        assertEquals(7.5, allowances.percent(key, null, GO_WEEK, request), 1e-9, "the weekly limit is 50% of monthly");
        assertEquals(18.75, allowances.percent(key, null, "OpenCode Go 5-hour limit", request), 1e-9, "5-hour: 20%");

        PlanAllowances onGo = allowances("{\"plans\":{\"" + key + "\":\"go\"}}");
        assertEquals(15.0, onGo.percent(key, null, "OpenCode Go monthly allowance", request), 1e-9,
                "a plan named for this key wins over the vendor's");
        assertTrue(Double.isNaN(allowances("{}").percent(key, null, GO_WEEK, request)),
                "Go's readings name no plan: without one set, nothing is priced");
    }

    @Test
    void zaisSlidingFiveHoursIsTheLastFiveHoursAndTheBusiestFiveBefore() throws Exception {
        PlanAllowances allowances = allowances("{}");
        String key = UsageAccounts.apiKey("zai", "zai-plan");
        // Z.AI's rolling 5 hours names no reset: it began at most 5 hours before the reading.
        QuotaReading reading = new QuotaReading(Instant.parse("2026-11-24T03:26:00Z"), "zai", "route:z", key, "pro",
                List.of(new QuotaReading.Window("Coding plan credit quota (5 hours)", 0, null)));
        List<Entry> entries = List.of(
                entry(Instant.parse("2026-11-20T05:30:00Z"), "zai", "glm-5.3", key, 10_000, 1_000, 100_000),
                entry(Instant.parse("2026-11-24T02:00:00Z"), "zai", "glm-5.3", key, 10_000, 1_000, 100_000));

        String text = UsageQuotaReport.conversationBreakdown(entries, List.of(reading), List.of(), ZoneOffset.UTC,
                ClaudeAccountBackfill.Tally.NONE, null, null, List.of(), null, allowances);

        // Tuesday 10:00 UTC+8 is off-peak: 13.15 credits = 0.11% of 12,000; Friday 13:30 UTC+8 too.
        // The current window is the 5 hours to the reading; the earlier one the busiest 5 hours before it.
        assertTrue(text.contains("Coding plan credit quota (5 hours) 0.11% (formula) · busiest Coding plan credit quota"
                + " (5 hours) 0.11% (formula, 2026-11-20 00:30)"), text);
        assertTrue(text.contains("by formula: busiest 0.11% (2026-11-20 00:30 → 2026-11-20 05:30) · now 0.11%"
                + " (2026-11-23 22:26 → 2026-11-24 03:26)"), text);
        assertTrue(!text.contains("earlier Coding"), "no sum across windows: " + text);
    }

    @Test
    void goFiveHoursOpenAtTheFirstRequestAndEachIsItsOwnPercent() throws Exception {
        PlanAllowances allowances = allowances("{\"plans\":{\"opencode-go\":\"go-plus\"}}");
        String key = UsageAccounts.apiKey("opencode-go", "ocg");
        String fiveHours = "OpenCode Go 5-hour limit";
        QuotaReading reading = new QuotaReading(Instant.parse("2026-11-24T03:26:00Z"), "opencode-go", "route:go", key, null,
                List.of(new QuotaReading.Window(fiveHours, 0, null)));
        // 6M input = $9 = 75% of Go Plus's $12 five hours; 1M input + 10M cache reads = $2.25 = 18.75%.
        List<Entry> entries = List.of(
                entry(Instant.parse("2026-11-23T10:00:00Z"), "opencode", "opencode-go/qwen4-max", key, 6_000_000, 0, 0),
                entry(Instant.parse("2026-11-23T12:00:00Z"), "opencode", "opencode-go/qwen4-max", key, 6_000_000, 0, 0),
                entry(Instant.parse("2026-11-23T16:00:00Z"), "opencode", "opencode-go/qwen4-max", key, 1_000_000, 0, 10_000_000),
                entry(Instant.parse("2026-11-24T01:00:00Z"), "opencode", "opencode-go/qwen4-max", key, 1_000_000, 0, 10_000_000),
                entry(Instant.parse("2026-11-24T02:00:00Z"), "opencode", "opencode-go/qwen4-max", key, 1_000_000, 0, 10_000_000));

        List<UsageQuotaReport.Usage> windows = UsageQuotaReport.formulaWindows(allowances, key, null,
                reading.windows().get(0), reading.at(), entries);
        assertEquals(3, windows.size(), windows.toString());
        assertEquals(Instant.parse("2026-11-23T15:00:00Z"), windows.get(0).end(), "a window lasts 5 hours from its first request");
        assertEquals(150.0, windows.get(0).percent(), 1e-9);
        assertEquals(Instant.parse("2026-11-23T16:00:00Z"), windows.get(1).start(), "the next opens at the next request");
        assertEquals(18.75, windows.get(1).percent(), 1e-9);
        assertTrue(windows.get(2).current());
        assertEquals(37.5, windows.get(2).percent(), 1e-9);

        String text = UsageQuotaReport.conversationBreakdown(entries, List.of(reading), List.of(), ZoneOffset.UTC,
                ClaudeAccountBackfill.Tally.NONE, null, null, List.of(), null, allowances);
        assertTrue(text.contains("by formula: 3 windows with use, 1 past the limit"), text);
        assertTrue(text.contains("2026-11-23 10:00 → 2026-11-23 15:00    150.00%  past the limit"), text);
        assertTrue(text.contains("2026-11-24 01:00 → 2026-11-24 06:00     37.50%  (now)"), text);
        assertTrue(text.contains("OpenCode Go 5-hour limit 37.50% (formula) · busiest OpenCode Go 5-hour limit 150.00%"
                + " (formula, 2026-11-23 10:00, past the limit)"), text);
    }

    @Test
    void theVendorsOwnChargeIsTheShareAndTheFormulaOnlyFillsInForRequestsWithout() throws Exception {
        // The user file says Go; each charge names the plan that paid, which wins.
        PlanAllowances allowances = allowances("{\"plans\":{\"opencode-go\":\"go\"}}");
        String key = UsageAccounts.apiKey("opencode-go", "ocg");
        String fiveHours = "OpenCode Go 5-hour limit";
        Entry charged = charged(entry(Instant.parse("2026-11-24T01:00:00Z"), "opencode", "opencode-go/qwen4-max", key,
                1_000_000, 0, 10_000_000), "go-plus", 0.6);
        // $0.60 of Go Plus's $60 qwen4-max monthly limit = 1% of monthly = 5% of the 5 hours (20%).
        assertEquals(5.0, allowances.percent(key, null, fiveHours, charged), 1e-9);
        assertTrue(allowances.charged(key, fiveHours, charged));
        Entry fromBalance = charged(charged, "balance", null);
        assertEquals(0.0, allowances.percent(key, null, fiveHours, fromBalance), 1e-9, "the balance paid: no plan counted it");
        assertTrue(allowances.charged(key, fiveHours, fromBalance));
        Entry namedOnly = charged(charged, "go-plus", null);
        assertEquals(18.75, allowances.percent(key, null, fiveHours, namedOnly), 1e-9,
                "no allowance: the formula, on the plan the vendor named (Go Plus), not the user file's Go");
        assertFalse(allowances.charged(key, fiveHours, namedOnly));

        QuotaReading reading = new QuotaReading(Instant.parse("2026-11-24T03:26:00Z"), "opencode-go", "route:go", key, null,
                List.of(new QuotaReading.Window(fiveHours, 0, null)));
        Entry later = entry(Instant.parse("2026-11-24T02:00:00Z"), "opencode", "opencode-go/qwen4-max", key, 1_000_000, 0, 10_000_000);
        String mixed = UsageQuotaReport.conversationBreakdown(List.of(charged, later), List.of(reading), List.of(), ZoneOffset.UTC,
                ClaudeAccountBackfill.Tally.NONE, null, null, List.of(), null, allowances);
        assertTrue(mixed.contains("by charge + formula: 1 window with use · 1 request priced by the published formula"), mixed);
        assertTrue(mixed.contains("(charged + formula)"), mixed);
        String exact = UsageQuotaReport.conversationBreakdown(List.of(charged), List.of(reading), List.of(), ZoneOffset.UTC,
                ClaudeAccountBackfill.Tally.NONE, null, null, List.of(), null, allowances);
        assertTrue(exact.contains("by charge: 1 window with use\n"), exact);
        assertTrue(exact.contains("OpenCode Go 5-hour limit 5.00% (charged)"), exact);
    }

    private static Entry charged(Entry entry, String billingSource, Double allowanceUsd) {
        return entry.withDetail(entry.detail().withPlanCharge(TokenUsageJournal.PlanCharge.of(billingSource, allowanceUsd)));
    }

    @Test
    void anUpgradePricesEachRequestOnItsOwnPlanAndStartsTheWindowsAgain() throws Exception {
        PlanAllowances allowances = allowances("{\"plans\":{\"opencode-go\":[{\"plan\":\"go\"},"
                + "{\"plan\":\"go-plus\",\"from\":\"2026-11-23T12:00:00Z\"}]}}");
        String key = UsageAccounts.apiKey("opencode-go", "ocg");
        assertEquals("go", allowances.planAt(key, null, Instant.parse("2026-11-23T11:59:00Z")));
        assertEquals("go-plus", allowances.planAt(key, null, Instant.parse("2026-11-23T12:00:00Z")));
        assertEquals(List.of(Instant.parse("2026-11-23T12:00:00Z")), allowances.changes(key));

        String fiveHours = "OpenCode Go 5-hour limit";
        QuotaReading reading = new QuotaReading(Instant.parse("2026-11-23T13:00:00Z"), "opencode-go", "route:go", key, null,
                List.of(new QuotaReading.Window(fiveHours, 0, null)));
        // $9 each: 300% of Go's $3 five hours before the upgrade, 75% of Go Plus's $12 after it.
        List<Entry> entries = List.of(
                entry(Instant.parse("2026-11-23T10:00:00Z"), "opencode", "opencode-go/qwen4-max", key, 6_000_000, 0, 0),
                entry(Instant.parse("2026-11-23T12:30:00Z"), "opencode", "opencode-go/qwen4-max", key, 6_000_000, 0, 0));

        String text = UsageQuotaReport.conversationBreakdown(entries, List.of(reading), List.of(), ZoneOffset.UTC,
                ClaudeAccountBackfill.Tally.NONE, null, null, List.of(), null, allowances);
        assertTrue(text.contains("by formula: 2 windows with use, 1 past the limit"), text);
        assertTrue(text.contains("2026-11-23 10:00 → 2026-11-23 12:00    300.00% of go  past the limit"),
                "the old plan's window ends at the upgrade: " + text);
        assertTrue(text.contains("2026-11-23 12:30 → 2026-11-23 17:30     75.00% of go-plus  (now)"),
                "the new plan's opens at its first request: " + text);
    }

    @Test
    void windowLabelsNameTheirPeriodInEveryVendorsWording() {
        assertEquals("PT5H", QuotaRates.period("5-hour window"));
        assertEquals("P7D", QuotaRates.period("7-day window"));
        assertEquals("PT5H", QuotaRates.period("Coding plan credit quota (5 hours)"));
        assertEquals("P7D", QuotaRates.period(ZAI_WEEK));
        assertEquals("P7D", QuotaRates.period(GO_WEEK));
        assertEquals("P1M", QuotaRates.period("OpenCode Go monthly allowance"));
        assertEquals(Instant.parse("2026-11-19T20:24:00Z"),
                QuotaRates.began("OpenCode Go monthly allowance", Instant.parse("2026-12-19T20:24:20Z")),
                "a month back from the reset, by the calendar");
        assertEquals(Instant.parse("2026-11-23T00:00:00Z"), QuotaRates.began(GO_WEEK, Instant.parse("2026-11-30T00:00:00Z")));
    }

    @Test
    void theBreakdownShowsEachModelsFormulaShareAndFlagsAPeriodPastItsLimit() throws Exception {
        PlanAllowances allowances = allowances("{\"plans\":{\"opencode-go\":\"go-plus\"}}");
        String key = UsageAccounts.apiKey("opencode-go", "ocg");
        QuotaReading reading = new QuotaReading(Instant.parse("2026-11-24T03:26:00Z"), "opencode-go", "route:go", key, null,
                List.of(new QuotaReading.Window(GO_WEEK, 8, Instant.parse("2026-11-30T00:00:00Z"))));
        List<Entry> entries = List.of(
                entry(Instant.parse("2026-11-24T01:00:00Z"), "opencode", "opencode-go/qwen4-max", key, 1_000_000, 0, 10_000_000),
                // Last week: 2B cache reads = $150, 500% of the $30 weekly allowance.
                entry(Instant.parse("2026-11-20T01:00:00Z"), "opencode", "opencode-go/qwen4-max", key, 0, 0, 2_000_000_000L));

        String text = UsageQuotaReport.conversationBreakdown(entries, List.of(reading), List.of(), ZoneOffset.UTC,
                ClaudeAccountBackfill.Tally.NONE, null, null, List.of(), null, allowances);

        assertTrue(text.contains("(subscription)"), text);
        assertTrue(text.contains("OpenCode Go weekly limit 7.50% (formula)"), text);
        assertTrue(text.contains("previous OpenCode Go weekly limit 500.00% (formula, past the limit)"), text);
        assertTrue(!text.contains("$"), text);
        assertTrue(!UsageQuotaReport.conversationBreakdown(entries, List.of(reading), List.of(), ZoneOffset.UTC,
                ClaudeAccountBackfill.Tally.NONE, null, null, List.of(), null, PlanAllowances.NONE).contains("formula"),
                "no formula data: no formula shares");
    }
}
