package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.agent.AgentRunController;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.crawl.CrawlRunStore;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Web input answers /resources, /config, /provider, /tool and /crawl through the terminal's owners. */
@TemporaryUserHome
class WebSessionCommandsTest {
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private final String session = "web-session-" + UUID.randomUUID();
    @TempDir Path project;
    @TempDir Path crawlRuns;
    private ChatConfig config;

    @BeforeEach
    void route() {
        config = new ChatConfig("openai", "sk-secret-value-123", "gpt-test", null);
        config.setChatMode("standard");
        System.setProperty("kompile.crawl.runRoot", crawlRuns.toString());
    }

    @AfterEach
    void clearRunRoot() {
        System.clearProperty("kompile.crawl.runRoot");
    }

    @Test
    void everyTerminalCommandNowHasAWebAnswer() {
        for (ChatCommandCatalog.Entry entry : ChatCommandCatalog.entries()) {
            assertFalse(entry.webSupport() == ChatCommandCatalog.WebSupport.NOT_YET_SUPPORTED, entry.name());
        }
        for (String name : new String[]{"config", "provider", "crawl"}) assertTrue(ChatCommandCatalog.answersDuringRun(name), name);
        // A direct tool call and a policy change would race the running turn.
        assertFalse(ChatCommandCatalog.answersDuringRun("tool"));
        assertFalse(ChatCommandCatalog.answersDuringRun("resources"));
    }

    @Test
    void resourcesReadAndAddRulesButNameTheOneLineFormForTheWizard() {
        WebCommandResolver.Resolution shown = resolve("/resources");
        assertEquals(WebCommandResolver.Status.COMPLETED, shown.status(), shown.text());
        WebCommandResolver.Resolution wizard = resolve("/resources add");
        assertEquals(WebCommandResolver.Status.INVALID, wizard.status());
        assertTrue(wizard.text().contains("/resources rule <id> low|high"), wizard.text());
        WebCommandResolver.Resolution added = resolve("/resources rule scoped-test low mvn -Dtest=Small");
        assertEquals(WebCommandResolver.Status.COMPLETED, added.status(), added.text());
        assertTrue(resolve("/resources rules").text().contains("scoped-test-process"));
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/resources rule broken").status());
    }

    @Test
    void configShowsTheRouteWithoutAnyPartOfTheKeyAndOpensSessionConfiguration() {
        WebCommandResolver.Resolution shown = resolve("/config");
        assertEquals(WebCommandResolver.Status.COMPLETED, shown.status(), shown.text());
        assertTrue(shown.text().contains("gpt-test") && shown.text().contains("API key"), shown.text());
        assertFalse(shown.text().contains("sk-s"), "no part of the key leaves the machine");
        assertEquals("session-config", shown.data().path("menu").asText());
        WebCommandResolver.Resolution provider = resolve("/provider");
        assertEquals(WebCommandResolver.Status.COMPLETED, provider.status());
        assertEquals("route", provider.data().path("section").asText());
        assertTrue(provider.text().contains("Chat route"), provider.text());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/config set x").status());
    }

    @Test
    void toolCallsRunAsTheAgentWithItsApprovalsAndRefuseWhatWouldAsk() throws Exception {
        Files.writeString(project.resolve("note.txt"), "hello from the workspace");
        WebCommandResolver.Resolution read = resolve("/tool read {\"file_path\":\"" + project.resolve("note.txt") + "\"}");
        assertEquals(WebCommandResolver.Status.COMPLETED, read.status(), read.text());
        assertTrue(read.text().contains("hello from the workspace"), read.text());
        assertEquals(WebCommandResolver.Status.COMPLETED, resolve("/local-tool glob {\"pattern\":\"*.txt\"}").status());

        // Standard chat allows bash by default, as a run does. Once this chat's approvals ask for destructive
        // commands, a direct call cannot be answered, so it is refused, while read-only commands still pass.
        WebCommandResolver.Resolution saved = resolve("/permissions save {\"overrides\":{\"bash.destructive\":\"ask\"},\"confirmed\":true}");
        assertEquals(WebCommandResolver.Status.COMPLETED, saved.status(), saved.text());
        assertEquals(WebCommandResolver.Status.COMPLETED, resolve("/tool bash {\"command\":\"echo hi\"}").status());
        WebCommandResolver.Resolution asks = resolve("/tool bash {\"command\":\"rm -f " + project.resolve("note.txt") + "\"}");
        assertEquals(WebCommandResolver.Status.INVALID, asks.status(), asks.text());
        assertTrue(asks.text().contains("Permissions"), asks.text());
        assertTrue(Files.exists(project.resolve("note.txt")), "a refused call changes nothing");
        WebCommandResolver.Resolution background = resolve("/tool bash {\"command\":\"sleep 1\",\"background\":true}");
        assertTrue(background.text().contains("background launch"), background.text());
        // Indexing defaults to a background job, which would outlive this request too.
        WebCommandResolver.Resolution index = resolve("/tool local_code_index {\"action\":\"index\"}");
        assertEquals(WebCommandResolver.Status.INVALID, index.status(), index.text());
        assertTrue(index.text().contains("\"background\": false"), index.text());
        assertTrue(resolve("/tool nope {}").text().startsWith("Unknown local tool: nope"));
        assertTrue(resolve("/tool read not-json").text().startsWith("Arguments must be a JSON object"));
        assertTrue(resolve("/tool").text().startsWith("Usage: /tool"));
    }

    @Test
    void crawlListsRunsAndSendsControlsTheRunApplies() throws Exception {
        assertTrue(resolve("/crawl").text().startsWith("No crawl runs."));
        AgentRunController controller = new AgentRunController(AgentRunController.Mode.SUPERVISED);
        CrawlRunStore store = new CrawlRunStore("run-1", MAPPER);
        store.open(controller, "(test)", "crawl-worker");
        try {
            String listed = resolve("/crawl").text();
            assertTrue(listed.contains("run-1") && listed.contains("RUNNING"), listed);
            WebCommandResolver.Resolution paused = resolve("/crawl pause");
            assertEquals(WebCommandResolver.Status.COMPLETED, paused.status(), paused.text());
            assertTrue(paused.text().startsWith("Crawl run run-1: paused (state=PAUSED"), paused.text());
            assertEquals(AgentRunController.State.PAUSED, controller.state());
            assertTrue(resolve("/crawl approve run-1").text().contains("approved"));
            assertTrue(controller.snapshot().approvalPending());
            assertTrue(resolve("/crawl events run-1").text().contains("\"paused\""));
            assertTrue(resolve("/crawl status run-1").text().contains("PAUSED"));

            store.event("session_closed", controller.state().name());
            WebCommandResolver.Resolution ended = resolve("/crawl resume run-1");
            assertEquals(WebCommandResolver.Status.INVALID, ended.status());
            assertTrue(ended.text().contains("has ended"), ended.text());
            assertTrue(resolve("/crawl stop").text().startsWith("No crawl run is active."));
            assertEquals(AgentRunController.State.PAUSED, controller.state());
        } finally {
            store.close();
        }
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/crawl events nope").status());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/crawl dance").status());
    }

    @Test
    void controlsRequestedBeforeARunOpensAreNotReplayedIntoIt() throws Exception {
        CrawlRunStore earlier = new CrawlRunStore("run-2", MAPPER);
        earlier.open(new AgentRunController(AgentRunController.Mode.AUTO), "(test)", "crawl-worker");
        earlier.close();
        assertTrue(earlier.requestControl("stop", "web"));
        AgentRunController controller = new AgentRunController(AgentRunController.Mode.AUTO);
        CrawlRunStore resumed = new CrawlRunStore("run-2", MAPPER);
        resumed.open(controller, "(test)", "crawl-worker");
        try {
            Thread.sleep(1_500); // Three control polls.
            assertEquals(AgentRunController.State.RUNNING, controller.state());
        } finally {
            resumed.close();
        }
    }

    @Test
    void aRunWhoseProcessDiedUnclosedTakesNoControls() throws Exception {
        Path run = Files.createDirectories(crawlRuns.resolve("run-dead"));
        // run_started names an owner that is not running; no closing event was ever written.
        Files.writeString(run.resolve("events.jsonl"), MAPPER.createObjectNode().put("timestamp", "2026-01-01T00:00:00Z")
                .put("type", "run_started").put("baseUrl", "(test)").put("agent", "crawl-worker")
                .put("pid", String.valueOf(Integer.MAX_VALUE - 1)).put("processStart", "2020-01-01T00:00:00Z") + "\n");
        WebCommandResolver.Resolution stop = resolve("/crawl stop run-dead");
        assertEquals(WebCommandResolver.Status.INVALID, stop.status(), stop.text());
        assertTrue(stop.text().contains("no longer running"), stop.text());
        assertFalse(Files.exists(run.resolve("control.jsonl")), "nothing is queued for a run that will never read it");
        assertTrue(resolve("/crawl stop").text().startsWith("No crawl run is active."));
        assertTrue(resolve("/crawl status run-dead").text().contains("no longer running"));
    }

    @Test
    void toolsNameTheConfiguredMcpServersBetweenRuns() {
        String listed = resolve("/tools").text();
        assertTrue(listed.contains("No MCP servers are configured for this workspace."), listed);
        assertTrue(listed.contains("/tool <name> [json]"), listed);
    }

    private WebCommandResolver.Resolution resolve(String rawInput) {
        String json = MAPPER.createObjectNode().put("version", 1).put("sessionId", session)
                .put("rawInput", rawInput).toString();
        return WebCommandResolver.resolve(WebChatInput.parse(json), project, new ChatSessionStateStore(), config);
    }
}
