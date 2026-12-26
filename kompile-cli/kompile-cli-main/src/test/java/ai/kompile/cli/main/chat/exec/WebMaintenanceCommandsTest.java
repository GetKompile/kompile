package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.GcTool;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Web input answers the terminal's session-maintenance commands from their durable owners, and
 * names the web counterpart of commands bound to the terminal or a running terminal conversation.
 */
@TemporaryUserHome
class WebMaintenanceCommandsTest {
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final WebCommandResolver.RunPermissions BLOCKED =
            new WebCommandResolver.RunPermissions(null, null, false, true);
    private final String session = "web-session-" + UUID.randomUUID();
    @TempDir Path project;
    private ChatConfig config;

    @BeforeEach
    void route() {
        config = new ChatConfig("openai", "sk-secret-value-123", "gpt-test", null);
        config.setChatMode("standard");
    }

    @Test
    void theCatalogSupportsMaintenanceAndSendsTerminalCommandsToTheirWebCounterparts() {
        for (String name : new String[]{"title", "memory", "auto-compact", "gc", "mcp", "agent", "local-agent",
                "mode", "enforce", "enforcer"}) {
            assertEquals(ChatCommandCatalog.WebSupport.SUPPORTED, ChatCommandCatalog.webSupport(name), name);
        }
        for (String name : new String[]{"restart", "reset", "reset-all", "passthrough", "resume", "resume-all",
                "forward", "image", "file", "attach", "attachments"}) {
            assertEquals(ChatCommandCatalog.WebSupport.TERMINAL_REQUIRED, ChatCommandCatalog.webSupport(name), name);
            WebCommandResolver.Resolution answer = resolve("/" + name);
            assertEquals(WebCommandResolver.Status.TERMINAL_REQUIRED, answer.status(), name);
            assertFalse(answer.text().contains("not yet supported"), answer.text());
        }
        assertTrue(resolve("/restart").text().contains("/clear"));
        assertTrue(resolve("/passthrough").text().contains("agent menu"));
        assertTrue(resolve("/image").text().contains("attach button"));
        assertTrue(resolve("/resume").text().contains("/sessions"));
        for (String name : new String[]{"auto-dequeue", "direction", "deflection", "rag"}) {
            WebCommandResolver.Resolution answer = resolve("/" + name);
            assertEquals(WebCommandResolver.Status.LIVE_SESSION_REQUIRED, answer.status(), name);
            assertFalse(answer.text().contains("durable live-session runtime"), answer.text());
        }
        assertEquals(ChatCommandCatalog.WebSupport.SUPPORTED, ChatCommandCatalog.webSupport("compact"));
        WebCommandResolver.Resolution compactRes = resolve("/compact preserve tests");
        assertEquals(WebCommandResolver.Status.COMPLETED, compactRes.status());
        assertEquals("compact", compactRes.data().path("action").asText());
        assertEquals("preserve tests", compactRes.data().path("focus").asText());
        assertTrue(ChatCommandCatalog.answersInPassthrough("title"));
    }

    @Test
    void titleShowsAndRenamesThisChatInItsTranscript() {
        WebCommandResolver.Resolution none = resolve("/title");
        assertEquals(WebCommandResolver.Status.COMPLETED, none.status(), none.text());
        assertTrue(none.text().contains("none yet"), none.text());
        assertNull(HeadlessAgentRunner.renamedTitle(none));

        WebCommandResolver.Resolution renamed = resolve("/title Release checklist");
        assertEquals(WebCommandResolver.Status.COMPLETED, renamed.status(), renamed.text());
        String saved = renamed.data().path("title").asText();
        assertTrue(saved.contains("Release checklist"), saved);
        // The runner turns it into the title event the page names the chat by.
        assertEquals(saved, HeadlessAgentRunner.renamedTitle(renamed));
        ChatHistory history = new ChatHistory(session);
        try {
            assertEquals(saved, history.readTitleOverride());
        } finally {
            history.close();
        }
        WebCommandResolver.Resolution read = resolve("/title");
        assertEquals("Session title: " + saved, read.text());
        // Reading the title renames nothing.
        assertFalse(read.data().path("renamed").asBoolean(false));
        assertNull(HeadlessAgentRunner.renamedTitle(read));
        assertNull(HeadlessAgentRunner.renamedTitle(resolve("/memory")));
    }

    @Test
    void memoryReadsShowsSearchesAndCompactsButLeavesTheTogglesToTheTerminal() throws Exception {
        Path memoryDir = MemoryTool.memoryDirectory("project", project);
        Files.createDirectories(memoryDir);
        Files.writeString(memoryDir.resolve("MEMORY.md"), "# Project Memory\n- Always pass the zebra-flag to builds\n");
        assertEquals(WebCommandResolver.Status.COMPLETED, resolve("/memory").status());
        WebCommandResolver.Resolution shown = resolve("/memory show");
        assertTrue(shown.text().contains("zebra-flag"), shown.text());
        assertEquals(WebCommandResolver.Status.COMPLETED, resolve("/memory search zebra").status());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/memory search").status());
        WebCommandResolver.Resolution plan = resolve("/memory compact");
        assertEquals(WebCommandResolver.Status.COMPLETED, plan.status(), plan.text());

        WebCommandResolver.Resolution toggle = resolve("/memory persistent off");
        assertEquals(WebCommandResolver.Status.INVALID, toggle.status());
        assertTrue(toggle.text().contains("terminal"), toggle.text());
        WebCommandResolver.Resolution blocked = resolve("/memory compact apply", BLOCKED);
        assertEquals(WebCommandResolver.Status.INVALID, blocked.status());
        assertTrue(blocked.text().contains("management permission"), blocked.text());
        assertTrue(resolve("/memory nonsense").text().startsWith("Usage: /memory"));
    }

    @Test
    void autoCompactShowsAndSavesTheSettingsLaterRunsUse() throws Exception {
        WebCommandResolver.Resolution shown = resolve("/auto-compact");
        assertEquals(WebCommandResolver.Status.COMPLETED, shown.status(), shown.text());
        assertTrue(shown.text().contains("Auto-compaction"), shown.text());

        // Only the route exists (as from the environment): there is no saved file to change, so nothing is written.
        WebCommandResolver.Resolution envOnly = resolve("/auto-compact threshold 80%");
        assertEquals(WebCommandResolver.Status.INVALID, envOnly.status(), envOnly.text());
        assertTrue(envOnly.text().contains("environment"), envOnly.text());
        assertFalse(Files.exists(ChatConfig.globalConfigPath()), "no route is persisted into the global config");

        ChatConfig savedFile = new ChatConfig("openai", null, "gpt-saved", null);
        savedFile.setChatMode("standard");
        savedFile.saveProject(project);
        WebCommandResolver.Resolution set = resolve("/auto-compact threshold 80%");
        assertEquals(WebCommandResolver.Status.COMPLETED, set.status(), set.text());
        assertTrue(set.text().contains("80%"), set.text());
        ChatConfig reloaded = ChatConfig.loadProject(project);
        assertEquals(0.80d, reloaded.getAutoCompactThreshold(), 1e-9);
        assertEquals("gpt-saved", reloaded.getModel(), "the chat's route (gpt-test) never overwrites the saved model");
        assertEquals(WebCommandResolver.Status.COMPLETED, resolve("/auto-compact output auto").status());
        assertEquals(0, ChatConfig.loadProject(project).getMaxOutputTokens());

        WebCommandResolver.Resolution outOfRange = resolve("/auto-compact threshold 20%");
        assertEquals(WebCommandResolver.Status.INVALID, outOfRange.status());
        assertTrue(outOfRange.text().contains("between 50% and 95%"), outOfRange.text());
        assertEquals(0.80d, ChatConfig.loadProject(project).getAutoCompactThreshold(), 1e-9);
        assertTrue(resolve("/auto-compact sideways").text().startsWith("Usage: /auto-compact"));
        WebCommandResolver.Resolution blocked = resolve("/auto-compact off", BLOCKED);
        assertEquals(WebCommandResolver.Status.INVALID, blocked.status());
        assertTrue(blocked.text().contains("management permission"), blocked.text());
    }

    @Test
    void gcReportsAndDryRunsOpenlyButApplyingNeedsManagement() {
        WebCommandResolver.Resolution help = resolve("/gc help");
        assertEquals(WebCommandResolver.Status.COMPLETED, help.status());
        assertEquals(GcTool.COMMAND_HELP, help.text());
        WebCommandResolver.Resolution report = resolve("/gc");
        assertEquals(WebCommandResolver.Status.COMPLETED, report.status(), report.text());
        WebCommandResolver.Resolution dryRun = resolve("/gc run");
        assertEquals(WebCommandResolver.Status.COMPLETED, dryRun.status(), dryRun.text());
        assertTrue(dryRun.text().startsWith("Dry run"), dryRun.text());

        WebCommandResolver.Resolution blocked = resolve("/gc run --yes", BLOCKED);
        assertEquals(WebCommandResolver.Status.INVALID, blocked.status());
        assertTrue(blocked.text().contains("management permission"), blocked.text());
        assertEquals(WebCommandResolver.Status.COMPLETED, resolve("/gc run", BLOCKED).status());
        assertEquals("Usage: /gc pin <session-id>", resolve("/gc pin").text());
        assertTrue(resolve("/gc sideways").text().startsWith("Unknown /gc subcommand"));

        // A chat whose route is unknown (no config at all) may not change shared state.
        WebCommandResolver.Resolution unknownRoute = WebCommandResolver.resolveInternal(WebChatInput.parse(json("/gc run --yes")),
                () -> WebCommandResolver.loadSkills(project), new ChatSessionStateStore(), project, () -> null, null,
                new WebCommandResolver.RunPermissions(null, null, false));
        assertEquals(WebCommandResolver.Status.INVALID, unknownRoute.status(), unknownRoute.text());
        assertTrue(unknownRoute.text().contains("management permission"), unknownRoute.text());
    }

    @Test
    void theGcGrammarIsTheTerminals() {
        GcTool.Command purge = GcTool.parseCommand("purge chats journals --grace 3 --yes");
        assertEquals("purge", purge.params().path("action").asText());
        assertEquals(1, purge.params().path("targets").size(), "chats go through run, never purge");
        assertEquals(3, purge.params().path("grace_days").asLong());
        assertTrue(purge.changes());
        assertFalse(purge.dryRunNotice());
        GcTool.Command chats = GcTool.parseCommand("chats --older-than=30");
        assertEquals(30, chats.params().path("older_than_days").asLong());
        assertTrue(chats.dryRunNotice());
        assertFalse(chats.changes());
        assertTrue(GcTool.parseCommand("unpin s-1").changes());
        assertFalse(GcTool.parseCommand("").changes());
        // Dropping chats, the only target, must not widen an irreversible purge to every store.
        GcTool.Command purgeChats = GcTool.parseCommand("purge chats --yes");
        assertFalse(purgeChats.runs());
        assertTrue(purgeChats.message().contains("/gc chats"), purgeChats.message());
        assertTrue(GcTool.parseCommand("memory APPLY").params().path("apply").asBoolean());
        assertTrue(GcTool.parseCommand("memory APPLY").changes());
        assertFalse(GcTool.parseCommand("memory").params().path("apply").asBoolean(true));
    }

    @Test
    void mcpAgentModeAndEnforcerAnswerFromTheirDurableOwners() {
        WebCommandResolver.Resolution servers = resolve("/mcp");
        assertEquals(WebCommandResolver.Status.COMPLETED, servers.status());
        assertTrue(servers.text().contains("No MCP servers are configured"), servers.text());
        assertEquals(WebCommandResolver.Status.LIVE_SESSION_REQUIRED, resolve("/mcp reconnect github").status());

        WebCommandResolver.Resolution agent = resolve("/agent");
        assertEquals(WebCommandResolver.Status.COMPLETED, agent.status(), agent.text());
        assertTrue(agent.text().startsWith("Agent: ") && !agent.text().startsWith("Agent: unknown"), agent.text());
        WebCommandResolver.Resolution switched = resolve("/local-agent coder");
        assertEquals(WebCommandResolver.Status.INVALID, switched.status());
        assertTrue(switched.text().contains("agent menu"), switched.text());

        WebCommandResolver.Resolution plan = resolve("/mode plan");
        assertEquals(WebCommandResolver.Status.COMPLETED, plan.status(), plan.text());
        assertTrue(plan.data().path("planMode").asBoolean());
        assertEquals("Planning mode: on", resolve("/plan").text(), "the same durable plan mode as /plan");
        assertFalse(resolve("/mode standard").data().path("planMode").asBoolean(true));
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/mode passthrough").status());
        assertTrue(resolve("/mode sideways").text().startsWith("Usage: /mode"));

        WebCommandResolver.Resolution judge = resolve("/judge");
        for (String alias : new String[]{"/enforce", "/enforcer"}) {
            WebCommandResolver.Resolution aliased = resolve(alias);
            assertEquals(judge.status(), aliased.status(), alias);
            assertEquals(alias, aliased.command());
        }
    }

    private WebCommandResolver.Resolution resolve(String rawInput) {
        return WebCommandResolver.resolve(WebChatInput.parse(json(rawInput)), project, new ChatSessionStateStore(), config);
    }

    private WebCommandResolver.Resolution resolve(String rawInput, WebCommandResolver.RunPermissions permissions) {
        return WebCommandResolver.resolveInternal(WebChatInput.parse(json(rawInput)), () -> WebCommandResolver.loadSkills(project),
                new ChatSessionStateStore(), project, () -> config, null, permissions);
    }

    private String json(String rawInput) {
        return MAPPER.createObjectNode().put("version", 1).put("sessionId", session).put("rawInput", rawInput).toString();
    }
}
