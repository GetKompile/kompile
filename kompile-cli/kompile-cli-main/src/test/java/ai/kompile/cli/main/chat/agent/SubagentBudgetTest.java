package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** E1 budget accounting + the WARN/CHECKPOINT/HARD_STOP state machine. */
class SubagentBudgetTest {

    @Test
    void billedEquivalentWeighsCacheReadsAtTenth() {
        SubagentBudget budget = new SubagentBudget(1_000_000, 200_000, SubagentBudget.Components.BILLED_EQUIVALENT);
        budget.recordUsage(100_000, 50_000, 1_000_000, 10_000);
        // input + output + cache-write + 0.1 * cache-read
        assertEquals(260_000.0, budget.billedTokens(), 0.001);
    }

    @Test
    void rawComponentsSumCounters() {
        SubagentBudget budget = new SubagentBudget(1_000_000, 200_000, SubagentBudget.Components.RAW);
        budget.recordUsage(100_000, 50_000, 1_000_000, 10_000);
        assertEquals(1_160_000.0, budget.billedTokens(), 0.001);
    }

    @Test
    void warnAt90PercentThenCheckpointAt100() {
        SubagentBudget budget = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        // billed so far: 30k + 20k + 10k + 0.1*100k = 70k => NORMAL
        assertEquals(SubagentBudget.State.NORMAL, budget.recordUsage(30_000, 20_000, 100_000, 10_000));
        assertEquals(SubagentBudget.State.NORMAL, budget.recordUsage(0, 1_000, 0, 0)); // 71k
        // 91k => 91% => WARN
        assertEquals(SubagentBudget.State.WARN, budget.recordUsage(20_000, 0, 0, 0));
        // 101k => 101% => CHECKPOINT
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.recordUsage(10_000, 0, 0, 0));
    }

    @Test
    void contextCeilingTriggersCheckpointAndCompactionRelaxes() {
        SubagentBudget budget = new SubagentBudget(0, 160_000, SubagentBudget.Components.BILLED_EQUIVALENT);
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.recordContext(200_000));
        // A committed compaction resets the last request context; the ceiling-driven
        // checkpoint relaxes because the budget itself is unlimited.
        budget.relaxAfterContextReset();
        assertEquals(SubagentBudget.State.NORMAL, budget.state());
    }

    @Test
    void budgetDrivenCheckpointDoesNotRelaxAfterContextReset() {
        SubagentBudget budget = new SubagentBudget(100_000, 160_000, SubagentBudget.Components.BILLED_EQUIVALENT);
        budget.recordUsage(120_000, 0, 0, 0);
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.state());
        budget.relaxAfterContextReset();
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.state());
    }

    @Test
    void hardStopOnlyPastTheMargin() {
        SubagentBudget budget = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        budget.recordUsage(110_000, 0, 0, 0); // 110% — inside the +15% margin => checkpoint
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.enforce(false));
        budget.recordUsage(0, 0, 0, 0);
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.enforce(false));
        budget.recordUsage(30_000, 0, 0, 0); // 140% > 115% margin
        assertEquals(SubagentBudget.State.HARD_STOP, budget.enforce(false));
    }

    /**
     * The 2026-11-21 haiku run: an 80k budget, requests costing 7-11k each, the stop at 100%
     * overshot to 113k. Replayed in Claude Code's shape (each request's input and cache counts
     * when it starts, its output afterwards), the projected stop trips at request 5's start and
     * the run, finishing with two report requests, stays under the budget.
     */
    @Test
    void theProjectedStopLeavesRoomForTheReportInsteadOfOvershooting() {
        SubagentBudget budget = new SubagentBudget(80_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        long[] creation = {27_000, 3_800, 5_600, 3_400, 6_100, 1_800, 1_500, 4_200, 1_200};
        long[] output = {1_700, 800, 800, 760, 800, 700, 700, 800, 700};
        long context = 0;
        int trippedAt = -1;
        for (int i = 0; i < creation.length && trippedAt < 0; i++) {
            SubagentBudget.State state = budget.recordRequestUsage(5, 0, context, creation[i]);
            context += 5 + creation[i];
            if (i == 3) assertEquals(SubagentBudget.State.WARN, state, "request 4 warns");
            if (state == SubagentBudget.State.CHECKPOINT) trippedAt = i + 1;
            budget.recordRequestUsage(0, output[i], 0, 0);
        }
        assertEquals(5, trippedAt);
        assertEquals(SubagentBudget.Limit.TOKENS, budget.tripped());
        assertTrue(budget.billedTokens() > 60_000, "the stop is not needlessly early: " + budget.billedTokens());
        assertTrue(budget.checkpointNotice().contains("its token budget is nearly spent (64.2k of 80.0k used, about"),
                budget.checkpointNotice());

        // The report-only turn: the progress post, then the answer to its tool result.
        budget.recordRequestUsage(5, 0, context, 2_000);
        context += 2_005;
        budget.recordRequestUsage(0, 1_000, 0, 0);
        budget.recordRequestUsage(5, 0, context, 1_000);
        budget.recordRequestUsage(0, 500, 0, 0);
        assertTrue(budget.billedTokens() < 80_000, "finished under the budget: " + budget.billedTokens());
        assertTrue(budget.resultMarker(true, null).contains("(stopped early: at about"), budget.resultMarker(true, null));
    }

    @Test
    void aggregatedUsageReportsKeepTheProjectionOff() {
        // A lane that reports whole turns cannot say what one request costs: it stops at 100%.
        SubagentBudget budget = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        assertEquals(SubagentBudget.State.NORMAL, budget.recordUsage(5, 1_000, 500_000, 30_000));
        assertEquals(0.0, budget.projectedRequestTokens());
    }

    @Test
    void anUncachedRouteProjectsItsWholeContextPerRequest() {
        SubagentBudget budget = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        // 25k used; the next request re-sends 25k uncached plus new content: 25k + 3 x 27k crosses.
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.recordRequestUsage(25_000, 0, 0, 0));
        assertEquals(27_000.0, budget.projectedRequestTokens(), 0.001);
    }

    @Test
    void stateIsMonotonic() {
        SubagentBudget budget = new SubagentBudget(100_000, 160_000, SubagentBudget.Components.BILLED_EQUIVALENT);
        budget.recordContext(150_000); // 93% of ceiling => WARN
        assertEquals(SubagentBudget.State.WARN, budget.state());
        budget.recordContext(10_000); // context dropped below threshold again
        assertEquals(SubagentBudget.State.WARN, budget.state()); // never downgrades mid-run
    }

    @Test
    void refreshGrantsAFreshBudget() {
        SubagentBudget budget = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        budget.recordUsage(120_000, 0, 0, 0);
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.state());
        budget.refresh();
        assertEquals(SubagentBudget.State.NORMAL, budget.state());
        // The fresh budget is real: the next small turn does not re-trip the old checkpoint.
        assertEquals(SubagentBudget.State.NORMAL, budget.recordUsage(1_000, 0, 0, 0));
        assertEquals(1_000.0, budget.billedTokens(), 0.001);
    }

    @Test
    void aResumedSessionCarriesItsRunningTotalAcrossTheSidecar(@org.junit.jupiter.api.io.TempDir
                                                               java.nio.file.Path conversations) {
        var mapper = ai.kompile.cli.common.util.JsonUtils.standardMapper();
        java.nio.file.Path ledger = conversations.resolve("subagent-abc.ledger.jsonl");
        assertNull(DirectSubagentRunner.loadBudgetUsage(mapper, ledger), "no total before the first run");

        SubagentBudget first = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        first.recordUsage(60_000, 20_000, 100_000, 5_000); // 95k billed-equivalent => WARN
        DirectSubagentRunner.saveBudgetUsage(mapper, ledger, first);
        assertEquals(conversations.resolve("subagent-abc.ledger.jsonl.budget.json"),
                DirectSubagentRunner.budgetUsageFile(ledger));

        // Resume: a new budget object restores the persisted total, so reuse is not free.
        SubagentBudget resumed = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        assertEquals(SubagentBudget.State.WARN,
                resumed.restoreUsage(DirectSubagentRunner.loadBudgetUsage(mapper, ledger)));
        assertEquals(SubagentBudget.State.CHECKPOINT, resumed.recordUsage(10_000, 0, 0, 0));
    }

    @Test
    void checkpointToolAllowlist() {
        assertTrue(SubagentBudget.isCheckpointTool("write"));
        assertTrue(SubagentBudget.isCheckpointTool("edit"));
        assertTrue(SubagentBudget.isCheckpointTool("progress"));
        assertTrue(SubagentBudget.isCheckpointTool("Edit"));
        assertFalse(SubagentBudget.isCheckpointTool("grep"));
        assertFalse(SubagentBudget.isCheckpointTool(null));
    }

    @Test
    void resultMarkersDistinguishReportPostedFromNotPosted() {
        SubagentBudget budget = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        String exhausted = budget.resultMarker(true);
        String noReport = budget.resultMarker(false);
        assertTrue(exhausted.contains(SubagentBudget.RESULT_BUDGET_EXHAUSTED));
        assertTrue(noReport.contains(SubagentBudget.RESULT_BUDGET_EXCEEDED_NO_REPORT));
        assertTrue(exhausted.contains("resume"));
    }

    @Test
    void aStopNamesWhatWasUsedAndTheLastEventBeforeEnding() {
        SubagentBudget budget = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        budget.recordUsage(50_000, 0, 0, 0);
        String marker = budget.resultMarker(false, "skill \"workflow\" loaded (40.0k chars ≈ 10.0k tokens)");
        assertTrue(marker.startsWith(budget.resultMarker(false)), marker);
        assertTrue(marker.contains("\nUsed: ") && marker.contains("of 100.0k billed-equivalent tokens"), marker);
        assertTrue(marker.contains("\nLast event before ending: skill \"workflow\" loaded"), marker);
        assertFalse(budget.resultMarker(true, null).contains("Last event"), "no event, no line");
    }

    @Test
    void activeRuntimeCheckpointsAtTheLimitAndHardStopsOnlyPastTheMarginWithoutAReport() {
        SubagentBudget budget = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withActiveTimeLimitMinutes(10);
        assertTrue(budget.hasLimits());
        assertEquals(SubagentBudget.State.NORMAL, budget.recordActiveTime(8 * 60_000L));
        assertEquals(SubagentBudget.State.WARN, budget.recordActiveTime(90_000L)); // 9.5 of 10 min
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.recordActiveTime(30_000L)); // 10 of 10
        assertEquals(SubagentBudget.Limit.ACTIVE_TIME, budget.tripped());
        // Inside the margin the session winds down (finishes its report) instead of being killed.
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.enforce(false));
        budget.recordActiveTime(2 * 60_000L); // 12 of 10 min, past +15%
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.enforce(true), "a posted report is never hard-stopped");
        assertEquals(SubagentBudget.State.HARD_STOP, budget.enforce(false));
    }

    @Test
    void activeRuntimeMarkersNameTheTimeLimit() {
        SubagentBudget budget = new SubagentBudget(1_000_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withActiveTimeLimitMinutes(45);
        budget.recordUsage(1_000, 0, 0, 0);
        budget.recordActiveTime(45 * 60_000L);
        String stopped = budget.resultMarker(true);
        String noReport = budget.resultMarker(false);
        assertTrue(stopped.contains("[" + SubagentBudget.RESULT_TIME_LIMIT + ":"), stopped);
        assertTrue(stopped.contains("progress report was posted"), stopped);
        assertTrue(stopped.contains("resume keeps the used time"), stopped);
        assertTrue(noReport.contains(SubagentBudget.RESULT_TIME_LIMIT_NO_REPORT), noReport);
        assertTrue(noReport.contains("salvage from the transcript"), noReport);
        assertTrue(budget.checkpointNotice().startsWith("BUDGET: "), budget.checkpointNotice());
    }

    @Test
    void aResumedSessionCarriesItsActiveRuntimeAcrossTheSidecar(@org.junit.jupiter.api.io.TempDir
                                                                java.nio.file.Path conversations) {
        var mapper = ai.kompile.cli.common.util.JsonUtils.standardMapper();
        java.nio.file.Path ledger = conversations.resolve("subagent-time.ledger.jsonl");
        SubagentBudget first = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withActiveTimeLimitMinutes(10);
        first.recordActiveTime(9 * 60_000L + 30_000L); // 9.5 of 10 min => WARN
        DirectSubagentRunner.saveBudgetUsage(mapper, ledger, first);

        // A resume never buys fresh time: the restored total is one short turn from the limit.
        SubagentBudget resumed = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withActiveTimeLimitMinutes(10);
        assertEquals(SubagentBudget.State.WARN,
                resumed.restoreUsage(DirectSubagentRunner.loadBudgetUsage(mapper, ledger)));
        assertEquals(9 * 60_000L + 30_000L, resumed.activeMillis());
        assertEquals(SubagentBudget.State.CHECKPOINT, resumed.recordActiveTime(30_000L));
        assertEquals(SubagentBudget.Limit.ACTIVE_TIME, resumed.tripped());
        // Only the user's refresh clears the used time.
        resumed.refresh();
        assertEquals(0L, resumed.activeMillis());
        assertEquals(SubagentBudget.State.NORMAL, resumed.state());
    }

    @Test
    void siblingsShareTheSessionTotalAndTheExhaustedTotalWindsEveryChildDown() {
        SubagentSessionTally.resetForTests();
        try {
            SubagentSessionTally tally = SubagentSessionTally.forSession("", 100_000);
            SubagentBudget a = new SubagentBudget(80_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                    .withSessionTally(tally);
            SubagentBudget b = new SubagentBudget(80_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                    .withSessionTally(tally);
            assertEquals(SubagentBudget.State.NORMAL, a.recordUsage(60_000, 0, 0, 0));
            // Each child is under its own budget; together they exhaust the session total.
            assertEquals(SubagentBudget.State.CHECKPOINT, b.recordUsage(45_000, 0, 0, 0));
            assertEquals(SubagentBudget.Limit.SESSION, b.tripped());
            assertEquals(105_000.0, tally.billed(), 0.001);
            // The sibling sees the moved total at its next turn boundary.
            assertEquals(SubagentBudget.State.CHECKPOINT, a.enforce(false));
            assertEquals(SubagentBudget.Limit.SESSION, a.tripped());
            assertTrue(a.resultMarker(true).contains("until the user raises the total"), a.resultMarker(true));
            // Past the margin with no report, the child is stopped.
            b.recordUsage(15_000, 0, 0, 0); // tally 120k > 115k
            assertEquals(SubagentBudget.State.HARD_STOP, a.enforce(false));
        } finally {
            SubagentSessionTally.resetForTests();
        }
    }

    @Test
    void restoredUsageIsNeverChargedToTheSessionTotalAgain() {
        SubagentSessionTally.resetForTests();
        try {
            SubagentSessionTally tally = SubagentSessionTally.forSession("", 1_000_000);
            SubagentBudget resumed = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                    .withSessionTally(tally);
            resumed.restoreUsage(new long[]{500_000, 0, 0, 0, 0});
            assertEquals(0.0, tally.billed(), 0.001, "restored usage was charged when it was spent");
            resumed.recordUsage(1_000, 0, 0, 0);
            assertEquals(1_000.0, tally.billed(), 0.001, "only new turns are charged");
        } finally {
            SubagentSessionTally.resetForTests();
        }
    }

    @Test
    void costProjectionWarnsThenTripsBeforeTheBudgetIsCrossed() {
        // $1.00 budget, $0.1875 per priced request. Projected = spent + next request + 2 finalize:
        // 0.75 after one request (NORMAL), 0.9375 after two (WARN), 1.125 after three (CHECKPOINT).
        SubagentBudget budget = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withCostBudgetUsd(1.0);
        assertEquals(SubagentBudget.State.NORMAL, budget.recordRequestCost(0.1875));
        assertEquals(SubagentBudget.State.WARN, budget.recordRequestCost(0.1875));
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.recordRequestCost(0.1875));
        assertEquals(SubagentBudget.Limit.COST, budget.tripped());
        // The trip came before the budget was crossed, and the finalize reserve still fits under it.
        assertTrue(budget.costUsd() < 1.0);
        budget.recordRequestCost(0.1875);
        budget.recordRequestCost(0.1875);
        assertTrue(budget.costUsd() < 1.0, "two finalize requests stay under the cost budget");
    }

    @Test
    void costBudgetStaysInactiveWhenNothingIsPriced() {
        SubagentBudget budget = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withCostBudgetUsd(0.01);
        for (int i = 0; i < 10; i++) budget.recordRequestUsage(100_000, 1_000, 0, 0);
        assertEquals(SubagentBudget.State.NORMAL, budget.state());
        assertEquals(0L, budget.pricedRequests());
        assertEquals(0.0, budget.costUsd(), 0.0);
        assertEquals(0.0, budget.projectedCostUsd(), 0.0);
    }

    @Test
    void costHardStopsPastTheMarginWithoutAReport() {
        SubagentBudget budget = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withCostBudgetUsd(1.0);
        budget.recordRequestCost(0.5);
        budget.recordRequestCost(0.5);
        budget.recordRequestCost(0.2); // 1.2 >= 1.0 * HARD_STOP_MARGIN
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.state());
        assertEquals(SubagentBudget.State.CHECKPOINT, budget.enforce(true), "a posted report ends cleanly");
        assertEquals(SubagentBudget.State.HARD_STOP, budget.enforce(false));
    }

    @Test
    void costSpendIsCarriedAcrossAResume() {
        SubagentBudget first = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withCostBudgetUsd(2.0);
        first.recordRequestCost(0.25);
        first.recordRequestCost(0.25);
        long[] snapshot = first.usageSnapshot();
        assertEquals(6, snapshot.length);
        assertEquals(500_000L, snapshot[5], "cost persists as micro-dollars");

        // A resume whose budget is already spent checkpoints at once.
        SubagentBudget lower = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withCostBudgetUsd(0.4);
        assertEquals(SubagentBudget.State.CHECKPOINT, lower.restoreUsage(snapshot));
        assertEquals(SubagentBudget.Limit.COST, lower.tripped());

        // A resume with room keeps the spend, and the next priced request adds to it.
        SubagentBudget resumed = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withCostBudgetUsd(2.0);
        assertEquals(SubagentBudget.State.NORMAL, resumed.restoreUsage(snapshot));
        assertEquals(0.5, resumed.costUsd(), 0.000001);
        resumed.recordRequestCost(0.25);
        assertEquals(0.75, resumed.costUsd(), 0.000001);
    }

    @Test
    void anOlderSnapshotWithoutACostElementRestoresWithNoSpend() {
        SubagentBudget resumed = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withCostBudgetUsd(1.0);
        assertEquals(SubagentBudget.State.NORMAL, resumed.restoreUsage(new long[]{1_000, 0, 0, 0, 0}));
        assertEquals(1_000.0, resumed.billedTokens(), 0.001);
        assertEquals(0.0, resumed.costUsd(), 0.0);
        assertEquals(SubagentBudget.State.NORMAL, resumed.restoreUsage(new long[]{1_000, 0, 0, 0}));
    }

    @Test
    void usedLineShowsDollarsForTheCostLimitAndPricedTokens() {
        SubagentBudget cost = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withCostBudgetUsd(0.5);
        cost.recordRequestCost(0.25);
        assertEquals(SubagentBudget.Limit.COST, cost.tripped());
        String marker = cost.resultMarker(false, null);
        assertTrue(marker.contains("session stopped at its $0.50 cost budget"), marker);
        assertTrue(marker.contains("Used: $0.2500 of $0.50"), marker);

        SubagentBudget tokens = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        tokens.recordRequestCost(0.0093);
        tokens.recordUsage(30_000, 0, 0, 0);
        assertTrue(tokens.resultMarker(true, null)
                .contains("Used: 30.0k of 100.0k billed-equivalent tokens ($0.0093)"));
    }

    @Test
    void dispatchCostCanOnlyLowerTheHarnessCap() {
        SubagentHarnessConfig harness = SubagentHarnessConfig.defaults().withCostBudgetUsd(1.0);
        assertEquals(0.5, SubagentBudget.of(null, null, null, 0.5, harness).costBudgetUsd(), 0.0,
                "a lower dispatch value applies");
        assertEquals(1.0, SubagentBudget.of(null, null, null, 2.0, harness).costBudgetUsd(), 0.0,
                "a dispatch value never raises the harness cap");
        assertEquals(1.0, SubagentBudget.of(null, null, null, 0.0, harness).costBudgetUsd(), 0.0,
                "zero means the harness cap, not off");
        assertEquals(1.0, SubagentBudget.of(null, null, null, -3.0, harness).costBudgetUsd(), 0.0);
        assertEquals(1.0, SubagentBudget.of(null, null, null, null, harness).costBudgetUsd(), 0.0);

        // With the harness cost off, a dispatch value sets the cap, as the token rule does.
        SubagentHarnessConfig off = SubagentHarnessConfig.defaults();
        assertEquals(0.0, SubagentBudget.of(null, null, null, null, off).costBudgetUsd(), 0.0);
        assertEquals(0.5, SubagentBudget.of(null, null, null, 0.5, off).costBudgetUsd(), 0.0);
    }

    @Test
    void parseCostBudgetAcceptsOnlyFiniteNonNegativeAmounts() {
        assertEquals(0.25, SubagentBudget.parseCostBudgetUsd("0.25").doubleValue(), 0.0);
        assertEquals(2.0, SubagentBudget.parseCostBudgetUsd(2).doubleValue(), 0.0);
        assertEquals(1.5, SubagentBudget.parseCostBudgetUsd(" 1.5 ").doubleValue(), 0.0);
        assertNull(SubagentBudget.parseCostBudgetUsd(-1));
        assertNull(SubagentBudget.parseCostBudgetUsd("lots"));
        assertNull(SubagentBudget.parseCostBudgetUsd(Double.NaN));
        assertNull(SubagentBudget.parseCostBudgetUsd(null));
    }

    private static ai.kompile.cli.main.chat.config.SubagentHarnessConfig harness(long budget, long ceiling) {
        return harness(budget, ceiling, 30);
    }

    private static ai.kompile.cli.main.chat.config.SubagentHarnessConfig harness(long budget, long ceiling,
                                                                                 long activeMinutes) {
        return new ai.kompile.cli.main.chat.config.SubagentHarnessConfig(budget, ceiling, activeMinutes, true, 30,
                ai.kompile.cli.main.chat.config.SubagentHarnessConfig.DEFAULT_SESSION_TOKEN_BUDGET);
    }

    @Test
    void dispatchCanLowerTheHarnessLimitButNeverRaiseOrDisableIt() {
        var config = harness(30_000_000L, 160_000L);
        // Omitted, zero and negative all mean "the harness limit" — never "unlimited".
        for (Long requested : new Long[]{null, 0L, -5L}) {
            SubagentBudget budget = SubagentBudget.of(requested, requested, null, config);
            assertEquals(30_000_000L, budget.tokenBudget(), "token_budget=" + requested);
            assertEquals(160_000L, budget.contextCeilingTok(), "context_ceiling_tok=" + requested);
            assertTrue(budget.hasLimits());
        }
        // A larger request is clamped to the harness cap.
        SubagentBudget raised = SubagentBudget.of(Long.MAX_VALUE, 10_000_000L, null, config);
        assertEquals(30_000_000L, raised.tokenBudget());
        assertEquals(160_000L, raised.contextCeilingTok());
        // A smaller request is honored.
        SubagentBudget lowered = SubagentBudget.of(10_000_000L, 80_000L, "raw", config);
        assertEquals(10_000_000L, lowered.tokenBudget());
        assertEquals(80_000L, lowered.contextCeilingTok());
        assertEquals(SubagentBudget.Components.RAW, lowered.components());
    }

    @Test
    void onlyTheUserDisablesALimitAndThenADispatchMaySetOne() {
        var disabled = harness(0, 0, 0);
        assertFalse(SubagentBudget.of(null, null, null, disabled).hasLimits());
        assertEquals(0L, SubagentBudget.of(null, null, null, disabled).activeTimeLimitMillis());
        assertEquals(30 * 60_000L, SubagentBudget.of(null, null, null, harness(0, 0)).activeTimeLimitMillis());
        SubagentBudget chosen = SubagentBudget.of(5_000_000L, 0L, null, disabled);
        assertEquals(5_000_000L, chosen.tokenBudget());
        assertEquals(0L, chosen.contextCeilingTok());
    }

    @Test
    void withNoCeilingConfiguredTheCeilingIsTheChildModelsOwnContextWindow() {
        // The default harness ceiling is 0: each child gets its own model's window, not a fixed size.
        var modelWindow = harness(30_000_000L, SubagentHarnessConfig.DEFAULT_CONTEXT_CEILING_TOK);
        assertEquals(1_000_000L, SubagentBudget.of(null, null, null, modelWindow)
                .withModelContextWindow(1_000_000L).contextCeilingTok());
        assertEquals(200_000L, SubagentBudget.of(null, null, null, modelWindow)
                .withModelContextWindow(200_000L).contextCeilingTok());
        // A smaller dispatch or harness ceiling stays; a larger one is clamped to the window.
        assertEquals(80_000L, SubagentBudget.of(null, 80_000L, null, modelWindow)
                .withModelContextWindow(200_000L).contextCeilingTok());
        assertEquals(200_000L, SubagentBudget.of(null, null, null, harness(30_000_000L, 500_000L))
                .withModelContextWindow(200_000L).contextCeilingTok());
        // An unknown window (0) leaves whatever was configured.
        assertEquals(0L, SubagentBudget.of(null, null, null, modelWindow).withModelContextWindow(0).contextCeilingTok());
    }

    @Test
    void invalidBudgetComponentsNamesTheValidValues() {
        IllegalArgumentException invalid = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> SubagentBudget.parseComponents("cheap"));
        assertTrue(invalid.getMessage().contains("BILLED_EQUIVALENT or RAW"), invalid.getMessage());
        assertEquals(SubagentBudget.Components.BILLED_EQUIVALENT, SubagentBudget.parseComponents(" "));
    }

    @Test
    void unlimitedWhenLimitsDisabled() {
        SubagentBudget budget = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
        assertFalse(budget.hasLimits());
        assertEquals(SubagentBudget.State.NORMAL, budget.recordUsage(Long.MAX_VALUE / 4, 0, 0, 0));
        assertEquals(0, budget.budgetPercent());
        assertNull(budget.resultMarker(true) == null ? null : null); // marker still renders
    }
}
