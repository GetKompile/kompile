package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.SubagentConfigCommands;
import ai.kompile.cli.main.chat.config.SubagentConfig;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The per-session subagent total (persisted so a restart cannot reset it, refused at
 * admission once spent), the user-only budget refresh, and the warm-cache system prompt
 * sidecar a resume reuses verbatim.
 */
@TemporaryUserHome
class SubagentSessionTotalTest {

    @BeforeEach
    @AfterEach
    void forgetInMemoryTallies() {
        SubagentSessionTally.resetForTests();
    }

    private static SubagentHarnessConfig harnessWithSessionTotal(long total) {
        return SubagentHarnessConfig.defaults().withSessionTokenBudget(total);
    }

    @Test
    void aSessionTotalSurvivesARestartButAnUnkeyedTotalStaysInMemory() {
        SubagentSessionTally tally = SubagentSessionTally.forSession("chat-123", 1_000_000);
        tally.add(250_000);
        Path file = SubagentSessionTally.fileFor("chat-123");
        assertTrue(file.startsWith(KompileHome.homeDirectory().toPath()), file.toString());
        assertTrue(Files.isRegularFile(file), "the total is persisted with the session");

        SubagentSessionTally.resetForTests(); // a restarted chat JVM
        SubagentSessionTally reloaded = SubagentSessionTally.forSession("chat-123", 1_000_000);
        assertEquals(250_000.0, reloaded.billed(), 0.001);
        assertSame(reloaded, SubagentSessionTally.forSession(" chat-123 ", 2_000_000), "keys are normalized");
        assertEquals(2_000_000L, reloaded.limit(), "a raised limit applies to the next admission");

        SubagentSessionTally unkeyed = SubagentSessionTally.forSession(null, 1_000_000);
        unkeyed.add(10);
        assertEquals("", unkeyed.sessionKey());
        SubagentSessionTally.resetForTests();
        assertEquals(0.0, SubagentSessionTally.forSession("", 1_000_000).billed(), 0.001,
                "an empty key never becomes a durable, process-spanning total");

        assertNull(SubagentSessionTally.forSession("chat-123", 0), "0 = the user disabled the session total");
    }

    @Test
    void anExhaustedSessionTotalRefusesNewSubagentsAndRaisingItReadmits() {
        SubagentConfig unlimited = SubagentConfig.defaults();
        try (SubagentAdmission.Lease lease = SubagentAdmission.acquire(unlimited,
                harnessWithSessionTotal(100_000), "custom", "model", "chat-total")) {
            assertNotNull(lease.sessionTally());
            lease.sessionTally().add(100_000);
        }
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> SubagentAdmission.acquire(unlimited, harnessWithSessionTotal(100_000),
                        "custom", "model", "chat-total"));
        assertTrue(refused.getMessage().contains("Session subagent budget reached"), refused.getMessage());
        assertTrue(refused.getMessage().contains("session-budget"), refused.getMessage());
        assertEquals(0, SubagentAdmission.activeCount(), "a refusal consumes no capacity");

        // Another session is unaffected; raising (or disabling) the total admits again.
        try (SubagentAdmission.Lease other = SubagentAdmission.acquire(unlimited,
                harnessWithSessionTotal(100_000), "custom", "model", "chat-other")) {
            assertEquals(0.0, other.sessionTally().billed(), 0.001);
        }
        try (SubagentAdmission.Lease raised = SubagentAdmission.acquire(unlimited,
                harnessWithSessionTotal(200_000), "custom", "model", "chat-total")) {
            assertEquals(100_000.0, raised.sessionTally().billed(), 0.001, "raising never resets the spend");
        }
        try (SubagentAdmission.Lease disabled = SubagentAdmission.acquire(unlimited,
                harnessWithSessionTotal(0), "custom", "model", "chat-total")) {
            assertNull(disabled.sessionTally());
        }
    }

    @Test
    void onlyTheUserRefreshGrantsAFreshBudget() throws Exception {
        Path conversations = KompileHome.homeDirectory().toPath().resolve("conversations");
        Path ledger = SubagentLedger.fileFor(conversations, "subagent-refresh1");
        SubagentBudget spent = new SubagentBudget(100_000, 0, SubagentBudget.Components.BILLED_EQUIVALENT)
                .withActiveTimeLimitMinutes(10);
        spent.recordUsage(120_000, 0, 0, 0);
        spent.recordActiveTime(11 * 60_000L);
        DirectSubagentRunner.saveBudgetUsage(JsonUtils.standardMapper(), ledger, spent);
        assertNotNull(DirectSubagentRunner.loadBudgetUsage(JsonUtils.standardMapper(), ledger));

        Path policy = KompileHome.homeDirectory().toPath().resolve("config/subagent-config.json");
        String granted = SubagentConfigCommands.command(policy, "refresh subagent-refresh1");
        assertTrue(granted.contains("fresh token budget and runtime"), granted);
        assertNull(DirectSubagentRunner.loadBudgetUsage(JsonUtils.standardMapper(), ledger),
                "the next resume starts from zero tokens and zero active time");
        String again = SubagentConfigCommands.command(policy, "refresh subagent-refresh1");
        assertTrue(again.contains("no recorded usage"), again);

        for (String bad : List.of("../../etc/passwd", "chat-123", " ")) {
            assertThrows(IllegalArgumentException.class, () -> DirectSubagentRunner.grantFreshBudget(bad), bad);
        }
    }

    @Test
    void theLaunchSystemPromptIsKeptVerbatimForAWarmCacheResume() throws Exception {
        Path conversations = KompileHome.homeDirectory().toPath().resolve("conversations");
        Path ledger = SubagentLedger.fileFor(conversations, "subagent-warm1");
        assertNull(DirectSubagentRunner.loadSystemPrompt(ledger), "nothing saved yet: the resume rebuilds");

        String prompt = "You are a worker.\nMemory brief: xé\n";
        DirectSubagentRunner.saveSystemPrompt(ledger, prompt);
        assertEquals(ledger.resolveSibling(ledger.getFileName() + ".system.txt"),
                DirectSubagentRunner.systemPromptFile(ledger));
        assertEquals(prompt, DirectSubagentRunner.loadSystemPrompt(ledger), "byte-identical prefix");
        try (Stream<Path> siblings = Files.list(ledger.getParent())) {
            assertFalse(siblings.anyMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                    "no temp file left behind");
        }
    }
}
