package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.DirectSubagentSupervision;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Subagent delegation to a vendor the normal chat already drives (same CLI, same login)
 * runs on that vendor's chat route through the native harness, not the passthrough runner.
 */
class NormalAgentRouteDispatchTest {

    @Test
    void sameLoginVendorsRunNatively() {
        for (String agent : new String[]{"kompile", "general", "claude", "opencode", "agy"}) {
            assertTrue(DirectSubagentRunnerStdio.runsNatively(agent), agent);
        }
        for (String agent : new String[]{"codex", "gemini", "qwen", "pi"}) {
            assertFalse(DirectSubagentRunnerStdio.runsNatively(agent), agent);
        }
    }

    @Test
    void aClaudeDispatchCarriesItsRouteSelectionAndBudgetOntoTheNativeAgent() {
        AgentConfig dispatched = AgentConfig.builder("claude")
                .isSubagent(true)
                .modelOverride("sonnet")
                .thinkingOverride("low")
                .tokenBudget(5_000_000L)
                .contextCeilingTok(120_000L)
                .budgetComponents("RAW")
                .build();

        AgentConfig normal = DirectSubagentRunnerStdio.asNormalAgent(dispatched, "reviewer", null);

        assertNotNull(normal);
        assertEquals("anthropic", normal.getProviderOverride());
        assertEquals("native", normal.getAuthenticationMethodOverride());
        assertEquals("sonnet", normal.getModelOverride());
        assertEquals("low", normal.getThinkingOverride());
        assertEquals("reviewer", normal.getRoleName());
        // The E1 dispatch fields survive the move onto the native harness.
        assertEquals(5_000_000L, normal.getTokenBudget());
        assertEquals(120_000L, normal.getContextCeilingTok());
        assertEquals("RAW", normal.getBudgetComponents());
    }

    @Test
    void vendorsWithoutASameLoginRouteStayManagedCliChildren() {
        assertNull(DirectSubagentRunnerStdio.asNormalAgent(AgentConfig.builder("codex").build(), null, null));
        assertNull(DirectSubagentRunnerStdio.asNormalAgent(AgentConfig.builder("gemini").build(), null, null));
        assertNull(DirectSubagentRunnerStdio.asNormalAgent(AgentConfig.builder("qwen").build(), null, null));
    }

    @Test
    void onlyCrashesAreAutoResumedNotVerdictsThatWouldFailAndBillAgain() {
        assertTrue(DirectSubagentRunnerStdio.resumable(new IllegalStateException("stream dropped")));
        assertTrue(DirectSubagentRunnerStdio.resumable(
                new IllegalStateException("wrapped", new java.io.IOException("connection reset"))));
        assertFalse(DirectSubagentRunnerStdio.resumable(new IllegalStateException("dispatch failed",
                new DirectSubagentSupervision.SupervisionFailure("Child completion rejected"))));
        assertFalse(DirectSubagentRunnerStdio.resumable(
                new IllegalArgumentException("Model is not allowed for general: x")));
    }
}
