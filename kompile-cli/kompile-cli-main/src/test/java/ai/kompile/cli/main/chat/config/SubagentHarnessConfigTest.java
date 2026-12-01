package ai.kompile.cli.main.chat.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The harness-level subagent policy: token/context/active-runtime/session limits + worker auto-resume. */
class SubagentHarnessConfigTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void defaultsEnforceAThirtyMinuteWallClockLimit() {
        SubagentHarnessConfig config = SubagentHarnessConfig.defaults();
        assertEquals(SubagentHarnessConfig.DEFAULT_TOKEN_BUDGET, config.defaultTokenBudget());
        assertEquals(SubagentHarnessConfig.DEFAULT_CONTEXT_CEILING_TOK, config.defaultContextCeilingTok());
        assertEquals(30L, config.defaultWallClockMinutes());
        assertTrue(config.workerAutoResume());
        assertEquals(SubagentHarnessConfig.DEFAULT_WORKER_RESUME_GRACE_SECONDS,
                config.workerResumeGraceSeconds());
        assertEquals(100_000_000L, config.defaultSessionTokenBudget());
    }

    @Test
    void sessionTotalParsesSavesAndAZeroDisablesIt() throws Exception {
        Path path = tempDir.resolve("subagent-config.json");
        ObjectNode root = JSON.createObjectNode();
        root.put("defaultSessionTokenBudget", 250_000_000L);
        Files.writeString(path, JSON.writeValueAsString(root));
        assertEquals(250_000_000L, SubagentHarnessConfig.load(path).defaultSessionTokenBudget());

        SubagentHarnessConfig.load(path).withSessionTokenBudget(0).save(path);
        assertEquals(0L, SubagentHarnessConfig.load(path).defaultSessionTokenBudget(), "0 = the user disabled it");
        assertEquals(SubagentHarnessConfig.DEFAULT_TOKEN_BUDGET, SubagentHarnessConfig.load(path).defaultTokenBudget());

        root.put("defaultSessionTokenBudget", -1L);
        Files.writeString(path, JSON.writeValueAsString(root));
        assertEquals(SubagentHarnessConfig.DEFAULT_SESSION_TOKEN_BUDGET,
                SubagentHarnessConfig.load(path).defaultSessionTokenBudget(), "invalid falls back, never unlimited");
    }

    @Test
    void missingFileFallsBackToDefaults() {
        assertEquals(SubagentHarnessConfig.defaults(),
                SubagentHarnessConfig.load(tempDir.resolve("absent.json")));
    }

    @Test
    void unreadableFileFallsBackToDefaults() throws Exception {
        Path broken = tempDir.resolve("broken.json");
        Files.writeString(broken, "{not json");
        assertEquals(SubagentHarnessConfig.defaults(), SubagentHarnessConfig.load(broken));
    }

    @Test
    void parsesTheWallClockLimitAndWorkerKeys() throws Exception {
        Path path = tempDir.resolve("subagent-config.json");
        ObjectNode root = JSON.createObjectNode();
        root.put("defaultTokenBudget", 5_000_000L);
        root.put("defaultContextCeilingTok", 100_000L);
        root.put("defaultWallClockMinutes", 45L);
        root.put("workerAutoResume", false);
        root.put("workerResumeGraceSeconds", 90);
        Files.writeString(path, JSON.writeValueAsString(root));

        SubagentHarnessConfig config = SubagentHarnessConfig.load(path);
        assertEquals(5_000_000L, config.defaultTokenBudget());
        assertEquals(100_000L, config.defaultContextCeilingTok());
        assertEquals(45L, config.defaultWallClockMinutes());
        assertFalse(config.workerAutoResume());
        assertEquals(90, config.workerResumeGraceSeconds());
    }

    @Test
    void wallClockMinutesNegativeFallsBackToTheDefault() throws Exception {
        Path path = tempDir.resolve("subagent-config.json");
        ObjectNode root = JSON.createObjectNode();
        root.put("defaultWallClockMinutes", -5L);
        Files.writeString(path, JSON.writeValueAsString(root));
        assertEquals(SubagentHarnessConfig.DEFAULT_WALL_CLOCK_MINUTES,
                SubagentHarnessConfig.load(path).defaultWallClockMinutes());
    }

    @Test
    void unknownKeysAreToleratedSoSettingsRewritesKeepWorking() throws Exception {
        Path path = tempDir.resolve("subagent-config.json");
        ObjectNode root = JSON.createObjectNode();
        root.put("defaultWallClockMinutes", 10L);
        root.put("someFutureSetting", "ignored");
        Files.writeString(path, JSON.writeValueAsString(root));
        assertEquals(10L, SubagentHarnessConfig.load(path).defaultWallClockMinutes());
        assertEquals(SubagentHarnessConfig.DEFAULT_TOKEN_BUDGET,
                SubagentHarnessConfig.load(path).defaultTokenBudget());
    }

    @Test
    void costBudgetDefaultsOffParsesSavesAndZeroDisablesIt() throws Exception {
        assertEquals(0.0, SubagentHarnessConfig.defaults().defaultCostBudgetUsd(), "off by default");
        Path path = tempDir.resolve("subagent-config.json");
        ObjectNode root = JSON.createObjectNode();
        root.put("defaultCostBudgetUsd", 0.5);
        Files.writeString(path, JSON.writeValueAsString(root));
        assertEquals(0.5, SubagentHarnessConfig.load(path).defaultCostBudgetUsd());

        SubagentHarnessConfig.load(path).withCostBudgetUsd(0.25).save(path);
        assertEquals(0.25, SubagentHarnessConfig.load(path).defaultCostBudgetUsd());
        assertEquals(SubagentHarnessConfig.DEFAULT_TOKEN_BUDGET, SubagentHarnessConfig.load(path).defaultTokenBudget(),
                "a cost write keeps the token keys");

        SubagentHarnessConfig.load(path).withCostBudgetUsd(0).save(path);
        assertEquals(0.0, SubagentHarnessConfig.load(path).defaultCostBudgetUsd(), "0 = the user disabled it");
    }

    @Test
    void invalidOrMissingCostBudgetFallsBackToOff() throws Exception {
        Path path = tempDir.resolve("subagent-config.json");
        ObjectNode root = JSON.createObjectNode();
        root.put("defaultCostBudgetUsd", -1.0);
        Files.writeString(path, JSON.writeValueAsString(root));
        assertEquals(SubagentHarnessConfig.DEFAULT_COST_BUDGET_USD, SubagentHarnessConfig.load(path).defaultCostBudgetUsd(),
                "negative falls back, never a negative ceiling");

        root.put("defaultCostBudgetUsd", "lots");
        Files.writeString(path, JSON.writeValueAsString(root));
        assertEquals(SubagentHarnessConfig.DEFAULT_COST_BUDGET_USD, SubagentHarnessConfig.load(path).defaultCostBudgetUsd(),
                "a non-number falls back");

        root.remove("defaultCostBudgetUsd");
        root.put("defaultTokenBudget", 5_000_000L);
        Files.writeString(path, JSON.writeValueAsString(root));
        assertEquals(0.0, SubagentHarnessConfig.load(path).defaultCostBudgetUsd(),
                "a file from before the cost key loads with the cost limit off");
        assertEquals(5_000_000L, SubagentHarnessConfig.load(path).defaultTokenBudget());
    }
}
