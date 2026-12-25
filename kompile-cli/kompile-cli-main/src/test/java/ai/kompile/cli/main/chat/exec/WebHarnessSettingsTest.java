package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.SessionModelLadder;
import ai.kompile.cli.main.chat.config.SubagentConfig;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import ai.kompile.cli.main.chat.config.SubagentRoutes;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static ai.kompile.cli.main.chat.exec.WebCommandResolver.Status.*;
import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class WebHarnessSettingsTest {
    @TempDir Path project;
    @org.junit.jupiter.api.BeforeEach void resetSettings() throws Exception {
        // TemporaryUserHome is class-scoped; individual cases must not share saved policy.
        Files.deleteIfExists(SubagentConfig.path());
        Files.deleteIfExists(SessionModelLadder.sessionPath(SESSION));
        Files.deleteIfExists(ai.kompile.cli.main.chat.enforcer.CommandEnforcerConfig.buildPath());
        Files.deleteIfExists(ai.kompile.cli.main.chat.enforcer.CommandEnforcerConfig.processPath());
        ai.kompile.cli.main.chat.enforcer.BuildEnforcerPolicy.resetCache();
        ai.kompile.cli.main.chat.enforcer.ProcessEnforcerPolicy.resetCache();
    }

    private static final String SESSION = "web-harness-settings";
    private static final String ROUTE = """
            {"provider":"anthropic","model":"fallback-model","credentialName":"saved-account",
             "authenticationMethod":"native","thinking":"high"}
            """;

    private WebCommandResolver.Resolution resolve(String command) {
        return WebCommandResolver.resolve(new WebChatInput(WebChatInput.VERSION, command, "", SESSION), project);
    }

    @Test void subagentMenuIsAvailableWithoutTerminalOrModel() throws Exception {
        assertEquals(ChatCommandCatalog.WebSupport.SUPPORTED, ChatCommandCatalog.webSupport("subagent-config"));
        var result = resolve("/subagent-config");
        assertEquals(INTERACTION_REQUIRED, result.status());
        assertNull(result.modelPrompt());
        assertEquals(-1, result.data().path("maxConcurrent").asInt());
        assertFalse(Files.exists(SubagentConfig.path()), "Opening the menu must not save defaults");
    }

    @Test void browserEditsTheSamePolicyThatCliAndChildrenRead() throws Exception {
        assertEquals(COMPLETED, resolve("/subagent-config max 2").status());
        assertEquals(COMPLETED, resolve("/subagent-config ban vendor/blocked-*").status());
        assertEquals(2, SubagentConfig.load().maxConcurrent());
        assertEquals(List.of("vendor/blocked-*"), SubagentConfig.load().bannedModels());
        var saved = resolve("/subagent-config save {\"maxConcurrent\":0,\"bannedModels\":[\"other-*\"],"
                + "\"failoverEnabled\":false,\"failoverRungs\":[" + ROUTE + "]}");
        assertEquals(COMPLETED, saved.status(), saved.text());
        var policy = SubagentConfig.load();
        assertEquals(0, policy.maxConcurrent());
        assertFalse(policy.failoverEnabled());
        assertEquals("saved-account", policy.failoverRungs().get(0).credentialName());
        assertEquals("high", policy.failoverRungs().get(0).thinking());
    }

    @Test void invalidPolicyIsAtomicAndDoesNotEchoSecrets() throws Exception {
        resolve("/subagent-config max 3");
        String original = Files.readString(SubagentConfig.path());
        for (String json : List.of(
                "{\"maxConcurrent\":-2,\"bannedModels\":[],\"failoverEnabled\":true,\"failoverRungs\":[]}",
                "{\"maxConcurrent\":1,\"bannedModels\":[false],\"failoverEnabled\":true,\"failoverRungs\":[]}",
                "{\"maxConcurrent\":1,\"bannedModels\":[],\"failoverEnabled\":true,\"failoverRungs\":[{\"model\":\"m\",\"apiKey\":\"secret-test-key\"}]}",
                "{\"maxConcurrent\":1,\"bannedModels\":[],\"failoverEnabled\":true,\"failoverRungs\":[]} {}")) {
            var result = resolve("/subagent-config save " + json);
            assertEquals(INVALID, result.status(), json);
            assertFalse(result.text().contains("secret-test-key"));
            assertEquals(original, Files.readString(SubagentConfig.path()));
        }
    }

    @Test void leadAndChildFailoverAreIndependentAndSurviveReload() throws Exception {
        assertEquals(COMPLETED, resolve("/model failover save {\"enabled\":true,\"rungs\":[" + ROUTE + "]}").status());
        var lead = SessionModelLadder.load(SESSION, project);
        assertEquals("fallback-model", lead.rungs().get(0).model());
        assertEquals("native", lead.rungs().get(0).authenticationMethod());
        assertTrue(SubagentConfig.load().failoverRungs().isEmpty());
        assertEquals(COMPLETED, resolve("/subagent-config failover save {\"enabled\":false,\"rungs\":[{\"model\":\"child-only\"}]}").status());
        assertFalse(SubagentConfig.load().failoverEnabled());
        assertEquals("child-only", SubagentConfig.load().failoverRungs().get(0).model());
        assertEquals("fallback-model", SessionModelLadder.load(SESSION, project).rungs().get(0).model());
        assertEquals(INTERACTION_REQUIRED, resolve("/model ladder").status());
        assertEquals(COMPLETED, resolve("/model ladder off").status());
        assertFalse(SessionModelLadder.load(SESSION, project).enabled());
        assertEquals(COMPLETED, resolve("/model failover clear").status());
        assertTrue(SessionModelLadder.load(SESSION, project).isEmpty());
    }

    @Test void routesCanBeReorderedRemovedAndInvalidChangesLeaveStoreAlone() throws Exception {
        resolve("/model failover save {\"enabled\":true,\"rungs\":[{\"model\":\"first\"},{\"model\":\"second\"}]}");
        assertEquals(COMPLETED, resolve("/model failover order 1 2").status());
        assertEquals("second", SessionModelLadder.load(SESSION, project).rungs().get(0).model());
        assertEquals(COMPLETED, resolve("/model failover remove 2").status());
        String saved = Files.readString(SessionModelLadder.sessionPath(SESSION));
        for (String argument : List.of("remove 0", "order 1 9", "on unexpected",
                "save {\"enabled\":true,\"rungs\":[{\"model\":\"duplicate\"},{\"model\":\"duplicate\"}]}",
                "save {\"enabled\":true,\"rungs\":[{\"model\":\"m\",\"credentialName\":false}]}")) {
            assertEquals(INVALID, resolve("/model failover " + argument).status());
            assertEquals(saved, Files.readString(SessionModelLadder.sessionPath(SESSION)));
        }
    }

    @Test void settingsSnapshotIncludesPersistedPolicyAndBothLaddersWithoutASecret() {
        resolve("/subagent-config max 4");
        resolve("/model failover save {\"enabled\":true,\"rungs\":[" + ROUTE + "]}");
        WebModelCatalog.useDiscovery(config -> ai.kompile.cli.main.chat.config.ModelDiscovery.Result.success(List.of(), List.of()));
        try {
            var config = new ai.kompile.cli.main.chat.config.ChatConfig("openai", "not-for-the-browser", "primary", null);
            var snapshot = WebCommandResolver.resolve(new WebChatInput(WebChatInput.VERSION, "", "", SESSION, true),
                    project, new ChatSessionStateStore(), config);
            assertEquals(INTERACTION_REQUIRED, snapshot.status());
            assertEquals(4, snapshot.data().path("subagents").path("maxConcurrent").asInt());
            assertTrue(snapshot.data().path("subagents").path("failover").path("rungs").isEmpty());
            assertEquals("saved-account", snapshot.data().path("failover").path("rungs").get(0).path("credentialName").asText());
            assertFalse(snapshot.data().toString().contains("not-for-the-browser"));
        } finally {
            WebModelCatalog.useDiscovery(null);
        }
    }

    private static final String POLICY = "\"maxConcurrent\":2,\"bannedModels\":[],\"failoverEnabled\":false,\"failoverRungs\":[]";
    private static final String HARNESS = "{\"defaultTokenBudget\":5000000,\"defaultContextCeilingTok\":120000,"
            + "\"defaultWallClockMinutes\":0,\"workerAutoResume\":false,\"workerResumeGraceSeconds\":45}";

    @Test void menuShowsTheHarnessLimitsAndRoutesDispatchApplies() throws Exception {
        var menu = resolve("/subagent-config").data();
        assertEquals(SubagentHarnessConfig.DEFAULT_TOKEN_BUDGET, menu.path("harness").path("defaultTokenBudget").asLong());
        assertEquals(SubagentHarnessConfig.DEFAULT_WALL_CLOCK_MINUTES, menu.path("harness").path("defaultWallClockMinutes").asLong());
        assertTrue(menu.path("harness").path("workerAutoResume").asBoolean());
        assertTrue(menu.path("routes").path("default").isNull());
        assertTrue(menu.path("routes").path("roles").isEmpty());

        var saved = resolve("/subagent-config save {" + POLICY + ",\"harness\":" + HARNESS + ",\"routes\":{"
                + "\"default\":{\"provider\":\"openai\",\"authenticationMethod\":\"oauth\",\"credentialName\":\"team-login\"},"
                + "\"roles\":{\"Reviewer\":{\"provider\":\"anthropic\",\"model\":\"claude-review\",\"authenticationMethod\":\"api-key\","
                + "\"credentialName\":\"review-key\"}}}}");
        assertEquals(COMPLETED, saved.status(), saved.text());
        SubagentHarnessConfig harness = SubagentHarnessConfig.load();
        assertEquals(5_000_000L, harness.defaultTokenBudget());
        assertEquals(120_000L, harness.defaultContextCeilingTok());
        assertEquals(0L, harness.defaultWallClockMinutes());
        assertFalse(harness.workerAutoResume());
        assertEquals(45, harness.workerResumeGraceSeconds());
        SubagentRoutes routes = SubagentRoutes.load();
        assertEquals("team-login", routes.routeFor("anything").credentialName());
        assertEquals("review-key", routes.routeFor("reviewer").credentialName());
        assertEquals(2, SubagentConfig.load().maxConcurrent(), "one save keeps every part of the shared file");
        // The menu reads back what dispatch now applies.
        var reread = resolve("/subagent-config").data();
        assertEquals(45, reread.path("harness").path("workerResumeGraceSeconds").asInt());
        assertEquals("team-login", reread.path("routes").path("default").path("credentialName").asText());
        assertEquals("claude-review", reread.path("routes").path("roles").path("reviewer").path("model").asText());

        // A save without harness/routes leaves them alone.
        assertEquals(COMPLETED, resolve("/subagent-config save {" + POLICY + "}").status());
        assertEquals(45, SubagentHarnessConfig.load().workerResumeGraceSeconds());
        assertEquals("review-key", SubagentRoutes.load().routeFor("reviewer").credentialName());
    }

    @Test void invalidHarnessOrRouteChangesNothing() throws Exception {
        assertEquals(COMPLETED, resolve("/subagent-config save {" + POLICY + ",\"harness\":" + HARNESS + "}").status());
        String original = Files.readString(SubagentConfig.path());
        for (String part : List.of(
                ",\"harness\":{\"defaultTokenBudget\":-1,\"defaultContextCeilingTok\":1,\"defaultWallClockMinutes\":1,\"workerAutoResume\":true,\"workerResumeGraceSeconds\":1}",
                ",\"harness\":{\"defaultTokenBudget\":1}",
                ",\"harness\":{\"defaultTokenBudget\":1.5,\"defaultContextCeilingTok\":1,\"defaultWallClockMinutes\":1,\"workerAutoResume\":true,\"workerResumeGraceSeconds\":1}",
                ",\"routes\":{\"default\":{\"provider\":\"no-such-vendor\"}}",
                ",\"routes\":{\"default\":{\"provider\":\"openai\",\"apiKey\":\"secret-test-key\"}}",
                ",\"routes\":{\"default\":{\"provider\":\"openai\",\"authenticationMethod\":\"password\"}}",
                ",\"routes\":{\"default\":{}}",
                ",\"routes\":{\"roles\":{\"bad role!\":{\"provider\":\"openai\"}}}",
                ",\"routes\":{\"roles\":{\"coder\":null}}")) {
            var result = resolve("/subagent-config save {\"maxConcurrent\":7,\"bannedModels\":[],\"failoverEnabled\":false,\"failoverRungs\":[]"
                    + part + "}");
            assertEquals(INVALID, result.status(), part);
            assertFalse(result.text().contains("secret-test-key"));
            assertEquals(original, Files.readString(SubagentConfig.path()), part);
        }
    }

    @Test void writesRequireSessionButReadingDoesNotCreateOne() {
        assertEquals(INTERACTION_REQUIRED, WebHarnessSettings.ladder("", null, project, false).status());
        assertEquals(INVALID, WebHarnessSettings.ladder("off", null, project, false).status());
    }

    @Test void buildAndProcessEnforcersSupportMenuBanAndAtomicJsonSave() throws Exception {
        // Bare /process-enforcer and /build-enforcer load menus
        var procMenu = resolve("/process-enforcer");
        assertEquals(INTERACTION_REQUIRED, procMenu.status());
        assertEquals("process-enforcer", procMenu.data().path("menu").asText());
        assertTrue(procMenu.data().path("enabled").asBoolean());

        var buildMenu = resolve("/build-enforcer");
        assertEquals(INTERACTION_REQUIRED, buildMenu.status());
        assertEquals("build-enforcer", buildMenu.data().path("menu").asText());
        assertTrue(buildMenu.data().path("builtInBuildTools").isArray());
        assertTrue(buildMenu.data().path("builtInBuildTools").size() > 0);

        // Save valid regex bans via JSON
        var savedProc = resolve("/process-enforcer save {\"enabled\":true,\"bannedPatterns\":[\"pkill\\\\s+-9\",\"rm\\\\s+-rf\"]}");
        assertEquals(COMPLETED, savedProc.status(), savedProc.text());
        assertEquals(2, savedProc.data().path("bannedPatterns").size());

        var savedBuild = resolve("/build-enforcer save {\"enabled\":false,\"bannedPatterns\":[\"mvn.*deploy\"]}");
        assertEquals(COMPLETED, savedBuild.status(), savedBuild.text());
        assertFalse(savedBuild.data().path("enabled").asBoolean());
        assertEquals("mvn.*deploy", savedBuild.data().path("bannedPatterns").get(0).asText());

        // Invalid regex is rejected without clobbering saved config
        var badRegex = resolve("/process-enforcer save {\"enabled\":true,\"bannedPatterns\":[\"[unclosed\"]}");
        assertEquals(INVALID, badRegex.status());
        assertTrue(badRegex.text().contains("Invalid regex pattern"), badRegex.text());
        assertEquals(2, ai.kompile.cli.main.chat.enforcer.CommandEnforcerConfig.loadProcess().bannedPatterns().size());

        // Inline ban/unban/clear-bans commands work over web input
        var banned = resolve("/build-enforcer ban gradle.*publish");
        assertEquals(COMPLETED, banned.status());
        assertEquals(2, banned.data().path("bannedPatterns").size());
        var unbanned = resolve("/build-enforcer unban mvn.*deploy");
        assertEquals(COMPLETED, unbanned.status());
        assertEquals(1, unbanned.data().path("bannedPatterns").size());
    }
}
