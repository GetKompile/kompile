package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The harness stops for a managed child: the no-output backstop (a child producing no text
 * at all is stopped after the stall grace), the budget / active-runtime stop state the exit
 * gate consults so a stopped child is never restarted, and the active-runtime accounting.
 */
@TemporaryUserHome
class SubprocessAgentRunnerNoOutputStallTest {

    @Test
    void silentChildPastTheGraceIsHung() {
        // An epoch from 1970 is always past the 10-minute grace measured from now.
        assertTrue(SubprocessAgentRunner.noOutputStallDue(1_000L, 0));
    }

    @Test
    void silentChildInsideTheGraceIsNotHung() {
        assertFalse(SubprocessAgentRunner.noOutputStallDue(
                System.currentTimeMillis() - 60_000L, 0));
    }

    @Test
    void textProducedDisarmsTheBackstop() {
        assertFalse(SubprocessAgentRunner.noOutputStallDue(1_000L, 5));
    }

    /**
     * A run the budget stopped reports itself as harness-stopped (so the exit gate never
     * restarts it) and its marker states whether a report actually exists.
     */
    @Test
    void aBudgetStopMarksTheRunStoppedAndTheMarkerCarriesTheReportState(@TempDir Path tempDir) {
        TerminalRenderer renderer = new TerminalRenderer(false);
        SubprocessAgentRunner runner = new SubprocessAgentRunner("claude", tempDir.toString(), true, true,
                "", 8123, null, renderer, new AsciiRenderer(renderer, 100));
        try {
            runner.setOutputConsumer(line -> { });
            assertFalse(runner.wasHarnessStopped());
            assertNull(runner.getBudgetNotice(true));

            runner.setBudget(new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT));
            // One settled turn far past the budget: the parse-thread enforcement trips.
            runner.processEvent(new PassthroughStreamParser.TurnComplete(0, 0.0, 1, 150_000, 1_000, 0, 0),
                    new StringBuilder(), new ArrayList<>(), null, null, renderer.noOpSpinner(),
                    new AtomicBoolean(true), new StringBuilder());

            assertTrue(runner.wasHarnessStopped());
            assertTrue(runner.getBudgetNotice(true).contains(SubagentBudget.RESULT_BUDGET_EXHAUSTED));
            assertTrue(runner.getBudgetNotice(false).contains(SubagentBudget.RESULT_BUDGET_EXCEEDED_NO_REPORT));
        } finally {
            runner.cleanup();
        }
    }

    /** The active-runtime limit stops the child at a turn boundary with a TIME_LIMIT marker. */
    @Test
    void anActiveRuntimeLimitStopsTheRunAtTheTurnBoundary(@TempDir Path tempDir) {
        TerminalRenderer renderer = new TerminalRenderer(false);
        SubprocessAgentRunner runner = new SubprocessAgentRunner("claude", tempDir.toString(), true, true,
                "", 8123, null, renderer, new AsciiRenderer(renderer, 100));
        try {
            runner.setOutputConsumer(line -> { });
            SubagentBudget budget = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                    .withActiveTimeLimitMinutes(1);
            budget.recordActiveTime(61_000L); // the model already generated past the limit
            runner.setBudget(budget);
            assertFalse(runner.wasHarnessStopped(), "limits act only at a turn boundary");
            runner.processEvent(new PassthroughStreamParser.TurnComplete(0, 0.0, 1),
                    new StringBuilder(), new ArrayList<>(), null, null, renderer.noOpSpinner(),
                    new AtomicBoolean(true), new StringBuilder());
            assertTrue(runner.wasHarnessStopped());
            assertTrue(runner.getBudgetNotice(true).contains(SubagentBudget.RESULT_TIME_LIMIT + ":"));
            assertTrue(runner.getBudgetNotice(false).contains(SubagentBudget.RESULT_TIME_LIMIT_NO_REPORT));
        } finally {
            runner.cleanup();
        }
    }

    /**
     * Active runtime counts only model-turn time: the gap while a tool runs (ToolUse until
     * ToolComplete) is free; the gap before the model's next output counts.
     */
    @Test
    void toolExecutionTimeIsNotActiveRuntime(@TempDir Path tempDir) throws InterruptedException {
        TerminalRenderer renderer = new TerminalRenderer(false);
        SubprocessAgentRunner runner = new SubprocessAgentRunner("claude", tempDir.toString(), true, true,
                "", 8123, null, renderer, new AsciiRenderer(renderer, 100));
        ChatSessionMetrics metrics = new ChatSessionMetrics("active-time-test");
        ChatHistory history = new ChatHistory("active-time-test");
        try {
            runner.setOutputConsumer(line -> { });
            SubagentBudget budget = new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                    .withActiveTimeLimitMinutes(60);
            runner.setBudget(budget);
            StringBuilder fullText = new StringBuilder();
            StringBuilder pending = new StringBuilder();
            AtomicBoolean spinnerStopped = new AtomicBoolean(true);
            runner.processEvent(new PassthroughStreamParser.TextChunk("reading the file\n"), fullText,
                    new ArrayList<>(), metrics, history, renderer.noOpSpinner(), spinnerStopped, pending);
            runner.processEvent(new PassthroughStreamParser.ToolUse("Read", "{}"), fullText,
                    new ArrayList<>(), metrics, history, renderer.noOpSpinner(), spinnerStopped, pending);
            Thread.sleep(300); // the tool runs
            runner.processEvent(new PassthroughStreamParser.ToolComplete("Read", "ok", 0), fullText,
                    new ArrayList<>(), metrics, history, renderer.noOpSpinner(), spinnerStopped, pending);
            long afterTool = budget.activeMillis();
            assertTrue(afterTool < 300, "tool time was charged: " + afterTool + " ms");
            Thread.sleep(150); // the model generates its next response
            runner.processEvent(new PassthroughStreamParser.TextChunk("done\n"), fullText,
                    new ArrayList<>(), metrics, history, renderer.noOpSpinner(), spinnerStopped, pending);
            assertTrue(budget.activeMillis() - afterTool >= 150,
                    "generation time was not charged: " + (budget.activeMillis() - afterTool) + " ms");
        } finally {
            runner.cleanup();
        }
    }
}
