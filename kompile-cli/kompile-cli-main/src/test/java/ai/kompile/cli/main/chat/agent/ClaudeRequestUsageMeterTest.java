package ai.kompile.cli.main.chat.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaudeRequestUsageMeterTest {

    private static String aggregate(String id, String parent, long input, long output, long read, long creation) {
        return "{\"type\":\"assistant\",\"parent_tool_use_id\":" + (parent == null ? "null" : "\"" + parent + "\"")
                + ",\"message\":{\"id\":\"" + id + "\",\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"x\"}],"
                + "\"usage\":{\"input_tokens\":" + input + ",\"output_tokens\":" + output
                + ",\"cache_read_input_tokens\":" + read + ",\"cache_creation_input_tokens\":" + creation + "}}}";
    }

    @Test
    void repeatedPerBlockAggregatesChargeTheRequestOnce() {
        ClaudeRequestUsageMeter meter = new ClaudeRequestUsageMeter();
        var first = meter.onLine(aggregate("msg-1", null, 3, 1, 20_000, 30_000));
        assertEquals(new ClaudeRequestUsageMeter.Charge(3, 1, 20_000, 30_000, 50_003), first);

        var repeat = meter.onLine(aggregate("msg-1", null, 3, 1, 20_000, 30_000));
        assertTrue(repeat.isEmpty(), "a repeated aggregate must not be charged again: " + repeat);

        var grown = meter.onLine(aggregate("msg-1", null, 3, 250, 20_000, 30_000));
        assertEquals(249, grown.output());
        assertEquals(0, grown.cacheRead() + grown.cacheCreation() + grown.input());
    }

    @Test
    void resultChargesOnlyWhatTheMainLoopAggregatesMissed() {
        ClaudeRequestUsageMeter meter = new ClaudeRequestUsageMeter();
        meter.onLine(aggregate("msg-1", null, 2, 1, 0, 40_000));
        meter.onLine(aggregate("msg-2", null, 1, 1, 40_000, 5_000));
        // A subagent's request costs the same, but result.usage leaves it out.
        var child = meter.onLine(aggregate("msg-sub", "toolu_1", 4, 1, 1_000, 2_000));
        assertEquals(-1, child.contextTokens());
        assertEquals(2_000, child.cacheCreation());

        var remainder = meter.onResult(3, 900, 40_000, 45_000);
        assertEquals(new ClaudeRequestUsageMeter.Charge(0, 898, 0, 0, -1), remainder);

        // The next turn's result is measured against that turn's aggregates only.
        meter.onLine(aggregate("msg-3", null, 1, 1, 45_000, 1_000));
        assertEquals(new ClaudeRequestUsageMeter.Charge(0, 99, 0, 0, -1), meter.onResult(1, 100, 45_000, 1_000));
    }

    @Test
    void resultWithoutAggregatesChargesEverything() {
        ClaudeRequestUsageMeter meter = new ClaudeRequestUsageMeter();
        assertEquals(new ClaudeRequestUsageMeter.Charge(16, 6_600, 724_000, 114_000, -1),
                meter.onResult(16, 6_600, 724_000, 114_000));
    }

    @Test
    void linesThatAreNotRequestUsageChargeNothing() {
        ClaudeRequestUsageMeter meter = new ClaudeRequestUsageMeter();
        assertSame(ClaudeRequestUsageMeter.Charge.NONE, meter.onLine(null));
        assertSame(ClaudeRequestUsageMeter.Charge.NONE, meter.onLine("not json \"usage\" {{"));
        assertSame(ClaudeRequestUsageMeter.Charge.NONE, meter.onLine("{\"type\":\"system\",\"session_id\":\"s\"}"));
        assertSame(ClaudeRequestUsageMeter.Charge.NONE,
                meter.onLine("{\"type\":\"result\",\"usage\":{\"input_tokens\":5,\"output_tokens\":5}}"));
        assertSame(ClaudeRequestUsageMeter.Charge.NONE,
                meter.onLine("{\"type\":\"assistant\",\"message\":{\"usage\":{\"input_tokens\":5}}}"));
    }

    /**
     * The reported run: 60k budget, ~114k cache writes and ~724k cache reads over a handful of
     * requests, no edits. Charged per request, the limit trips on the request stream — long
     * before the closing result that used to be the only charge.
     */
    @Test
    void sixtyKBudgetTripsOnTheRequestStreamBeforeAnyResult() {
        SubagentBudget budget = new SubagentBudget(60_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        ClaudeRequestUsageMeter meter = new ClaudeRequestUsageMeter();
        SubagentBudget.State state = SubagentBudget.State.NORMAL;
        int requests = 0;
        long[][] stream = {
                {3, 1, 0, 45_000},       // system prompt + tool schemas written to cache
                {2, 1, 45_000, 8_000},
                {2, 1, 53_000, 12_000},
                {2, 1, 65_000, 15_000},
                {2, 1, 80_000, 10_000}};
        for (long[] request : stream) {
            String line = aggregate("msg-" + requests, null, request[0], request[1], request[2], request[3]);
            for (int block = 0; block < 2; block++) { // two per-block aggregates per request
                var charge = meter.onLine(line);
                if (!charge.isEmpty()) {
                    budget.recordUsage(charge.input(), charge.output(), charge.cacheRead(), charge.cacheCreation());
                }
            }
            requests++;
            state = budget.enforce(false);
            if (state.ordinal() >= SubagentBudget.State.CHECKPOINT.ordinal()) break;
        }
        assertTrue(state.ordinal() >= SubagentBudget.State.CHECKPOINT.ordinal(), "state=" + state);
        assertEquals(3, requests, "the limit must trip at the request that crosses it");
        assertEquals(SubagentBudget.Limit.TOKENS, budget.tripped());
        assertTrue(budget.billedTokens() < 60_000 * 1.3,
                "overshoot is bounded by one request, not the whole run: " + budget.billedTokens());
    }
}
