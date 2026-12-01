package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatRepl;
import ai.kompile.cli.main.chat.ScheduledLoopManager;
import ai.kompile.cli.main.chat.activity.ActivityStorage;
import ai.kompile.cli.main.chat.activity.ConversationActivityService;
import ai.kompile.cli.main.chat.agent.AgenticChatLoop;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Web input answers the terminal's session reports, agent listings and broadcasts from the same owners. */
@TemporaryUserHome
class WebSessionReportsTest {
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private final String session = "web-session-" + UUID.randomUUID();
    @TempDir Path project;

    @Test
    void diffsReadThisSessionsJournalAndValidateTheCount() {
        assertEquals("No recent diffs found in this session.", completed("/diffs").text());
        WebCommandResolver.Resolution bad = resolve("/diffs 0");
        assertEquals(WebCommandResolver.Status.INVALID, bad.status());
        assertTrue(bad.text().startsWith("Usage: /diffs"), bad.text());
    }

    @Test
    void conversationsAndTranscriptReadTheSavedChat() throws Exception {
        assertEquals("Transcript is empty.", completed("/transcript").text());
        ChatHistory history = new ChatHistory(session);
        history.open("(local)", "coder", false, project);
        history.logUserMessage("Explain the parser module");
        history.logAgentResponse("coder", "It tokenizes then folds.", 5);
        history.close();

        for (String command : new String[]{"/conversations", "/sessions"}) {
            String listing = completed(command).text();
            assertTrue(listing.contains("Saved Conversations"), listing);
            assertTrue(listing.contains("● " + session), "this chat is marked: " + listing);
            assertFalse(listing.contains("\u001B["), "web text carries no terminal escapes: " + listing);
        }
        for (String command : new String[]{"/transcript", "/history"}) {
            String transcript = completed(command).text();
            assertTrue(transcript.contains("Explain the parser module") && transcript.contains("It tokenizes then folds."),
                    transcript);
        }
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/sessions all").status());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/transcript 5").status());
    }

    @Test
    void longTranscriptsShowTheirNewestPart() throws Exception {
        ChatHistory history = new ChatHistory(session);
        history.open("(local)", "coder", false, project);
        history.logUserMessage("first " + "x".repeat(WebSessionReports.MAX_TRANSCRIPT_CHARS));
        history.logUserMessage("LAST-MESSAGE");
        history.close();
        String text = completed("/transcript").text();
        assertTrue(text.startsWith("Showing the last 64 KiB"), text.substring(0, 80));
        assertTrue(text.contains("LAST-MESSAGE"), "the newest part is kept");
        assertFalse(text.contains("first x"), "the oldest part is cut");
        assertTrue(text.length() < WebSessionReports.MAX_TRANSCRIPT_CHARS + 400);
    }

    @Test
    void recallNeedsAQuery() {
        WebCommandResolver.Resolution usage = resolve("/recall");
        assertEquals(WebCommandResolver.Status.INVALID, usage.status());
        assertTrue(usage.text().startsWith("Usage: /recall <query>"), usage.text());
        assertEquals(WebCommandResolver.Status.COMPLETED, resolve("/recall parser").status());
    }

    @Test
    void toolsAndAgentsListWhatARunWouldHave() {
        for (String command : new String[]{"/tools", "/local-tools"}) {
            String tools = completed(command).text();
            assertTrue(tools.contains("Local CLI Tools (") && tools.contains("— agent: "), tools);
            assertTrue(tools.contains("todowrite"), tools);
            assertFalse(tools.contains("\u001B["), tools);
        }
        for (String command : new String[]{"/agents", "/local-agents"}) {
            String agents = completed(command).text();
            assertTrue(agents.contains("Local Agents") && agents.contains("primary") && agents.contains("subagent"), agents);
            assertTrue(agents.contains("●"), "the chat's agent is marked: " + agents);
        }
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/tools read").status());
    }

    @Test
    void rolesListsTheRosterAndRoleSwitches() {
        // The same roster and menu as bare /role.
        WebCommandResolver.Resolution roles = resolve("/roles");
        assertEquals(WebCommandResolver.Status.INTERACTION_REQUIRED, roles.status(), roles.text());
        assertEquals("/roles", roles.command());
        assertEquals("role", roles.data().path("menu").asText());
        assertTrue(roles.text().contains("/role <name>"), roles.text());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/roles create").status());
    }

    @Test
    void statusReportsTheChatAndContextWaitsForALiveRun() {
        new ChatSessionStateStore().updatePlanMode(session, project, true);
        String status = completed("/status").text();
        for (String expected : new String[]{"Session", session, "Local agent", "Planning mode", "on", "Local tools",
                "Working dir", "Memory:"}) {
            assertTrue(status.contains(expected), expected + " in " + status);
        }
        WebCommandResolver.Resolution context = resolve("/status context");
        assertEquals(WebCommandResolver.Status.LIVE_SESSION_REQUIRED, context.status());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/status everything").status());
    }

    @Test
    void askAndAgentChatSendTheMessageToTheAgent() {
        for (String command : new String[]{"/ask", "/agent-chat"}) {
            WebCommandResolver.Resolution asked = resolve(command + " summarize the diff");
            assertEquals(WebCommandResolver.Status.MODEL_INPUT, asked.status(), command);
            assertEquals("summarize the diff", asked.modelPrompt());
            assertEquals(WebCommandResolver.Status.INVALID, resolve(command).status());
        }
    }

    @Test
    void broadcastsReachNoOneWhenNoOtherAgentIsActive() {
        assertTrue(completed("/message-broadcast rebase onto main").text()
                .startsWith("No other active agents to receive the broadcast."));
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/message-broadcast").status());
    }

    @Test
    void broadcastsReachOtherAgentsButNeverTheRelayOrTheSender() {
        String peerId = "peer-" + UUID.randomUUID();
        CoordinationStateManager peer = new CoordinationStateManager(project, peerId, MAPPER);
        try {
            peer.registerAgent("peer task", null, "peer", 0, ProcessHandle.current().pid());
            String sent = completed("/message-broadcast rebase onto main").text();
            assertEquals("Broadcast queued for 1 agent (" + peerId + ")\n  rebase onto main", sent);
        } finally {
            peer.shutdown();
        }
    }

    @Test
    void broadcastLoopsPersistWhereTheTerminalSchedulesThem() {
        assertTrue(completed("/loop-broadcast").text().startsWith("No broadcast loops."));
        String added = completed("/loop-broadcast add 5m sync your branches").text();
        Matcher id = Pattern.compile("\\[([^\\]]+)]").matcher(added);
        assertTrue(id.find(), added);
        assertTrue(Files.exists(ScheduledLoopManager.stateFileForBroadcasts(session)));
        assertTrue(completed("/loop-broadcast list").text().contains("sync your branches"));
        String ran = completed("/loop-broadcast run " + id.group(1)).text();
        assertTrue(ran.startsWith("Broadcast loop started: ") && ran.contains("No other active agents"), ran);
        assertTrue(completed("/loop-broadcast pause " + id.group(1)).text().contains("paused"));
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/loop-broadcast pause nope").status());
        assertTrue(completed("/loop-broadcast 10m shorthand form").text().startsWith("Scheduled broadcast loop"));
        assertEquals("Cleared 2 broadcast loops.", completed("/loop-broadcast clear").text());
        assertEquals(WebCommandResolver.Status.INVALID, resolve("/loop-broadcast add 5m").status());
    }

    @Test
    void timelineNextPagesThroughOlderEventsWithTheSavedCursor() {
        ChatRepl.TimelineLifecycle run = new ChatRepl.TimelineLifecycle(
                new ConversationActivityService(new ActivityStorage(), List.of()), session, project, false);
        for (int i = 0; i < 6; i++) run.toolStarted("call-" + i, "tool" + i);
        run.close();
        WebCommandResolver.Resolution first = completed("/timeline limit:3");
        String recent = first.text();
        assertTrue(recent.contains("/timeline next"), recent);
        assertEquals("timeline", first.data().path("menu").asText());
        assertTrue(first.data().path("older").asBoolean(), first.data().toString());
        // Page back until the oldest event; each page's data.older agrees with its footer.
        StringBuilder seen = new StringBuilder(recent);
        WebCommandResolver.Resolution page = completed("/timeline next");
        assertNotEquals(recent, page.text());
        int pages = 1;
        while (!page.text().startsWith("No older journal page")) {
            seen.append(page.text());
            assertEquals(page.text().contains("/timeline next"), page.data().path("older").asBoolean(), page.text());
            assertTrue(++pages < 10, "paging never reached the oldest event");
            page = completed("/timeline next");
        }
        assertFalse(page.data().path("older").asBoolean());
        assertTrue(seen.toString().contains("tool=tool0"), seen.toString());
        // A fresh page restarts the cursor; following keeps a view open, which the Tasks panel's Follow streams.
        assertTrue(completed("/timeline limit:3").text().contains("/timeline next"));
        assertTrue(resolve("/timeline follow").text().contains("Follow in the Tasks panel"));
    }

    @Test
    void catalogAnswersTheseOnWebAndDuringARun() {
        for (String name : new String[]{"diffs", "sessions", "conversations", "history", "transcript", "recall", "tools",
                "local-tools", "agents", "local-agents", "roles", "status", "ask", "agent-chat", "message-broadcast",
                "loop-broadcast"}) {
            assertEquals(ChatCommandCatalog.WebSupport.SUPPORTED, ChatCommandCatalog.webSupport(name), name);
            assertTrue(ChatCommandCatalog.answersDuringRun(name), name);
        }
        for (String waits : new String[]{"plan", "model", "role", "clear", "dashboard-processes"}) {
            assertFalse(ChatCommandCatalog.answersDuringRun(waits), waits);
        }
    }

    @Test
    @Timeout(10)
    void aLiveRunAnswersStatusContextAndReportsImmediately() throws Exception {
        String frames = "{\"version\":1,\"requestId\":\"ctx\",\"action\":\"command\",\"text\":\"/status context\"}\n"
                + "{\"version\":1,\"requestId\":\"diffs\",\"action\":\"command\",\"text\":\"/diffs\"}\n"
                + "{\"version\":1,\"requestId\":\"model\",\"action\":\"command\",\"text\":\"/model other\"}\n"
                + "{\"version\":1,\"requestId\":\"dash\",\"action\":\"command\",\"text\":\"/dashboard-processes\"}\n";
        AgenticChatLoop loop = mock(AgenticChatLoop.class);
        when(loop.contextInventory()).thenReturn(Map.of("History entries", "4"));
        Map<String, JsonNode> replies = new ConcurrentHashMap<>();
        CountDownLatch answered = new CountDownLatch(4);
        try (var processes = new BackgroundProcessManager(session, project);
             var controls = new WebHarnessControls(new ByteArrayInputStream(frames.getBytes(StandardCharsets.UTF_8)))) {
            controls.setCommandResolver(raw -> WebCommandResolver.resolve(
                    new WebChatInput(WebChatInput.VERSION, raw, "", session), project));
            controls.run(loop, processes, session, "original prompt", 6000, new AtomicBoolean(), prompt -> {
                assertTrue(answered.await(5, TimeUnit.SECONDS), "every command is answered while the turn runs");
                return "model answer";
            }, (action, id) -> ToolResult.error("Unexpected process action"), event -> {
                if (event.type() != HeadlessRunEvent.Type.CONTROL) return;
                String request = event.data().path("requestId").asText();
                if (!request.isEmpty() && replies.putIfAbsent(request, event.data()) == null) answered.countDown();
            });
        }
        JsonNode context = replies.get("ctx");
        assertTrue(context.path("ok").asBoolean(), context.toString());
        assertTrue(context.path("message").asText().contains("Context inventory")
                && context.path("message").asText().contains("History entries"), context.toString());
        JsonNode diffs = replies.get("diffs");
        assertFalse(diffs.path("deferred").asBoolean(), diffs.toString());
        assertEquals("No recent diffs found in this session.", diffs.path("message").asText());
        assertTrue(replies.get("model").path("deferred").asBoolean(), "changing the route still waits for the run");
        // The run's own processes panel answers the dashboard topic; its process control decides what it shows.
        JsonNode dashboard = replies.get("dash");
        assertFalse(dashboard.path("deferred").asBoolean(), dashboard.toString());
        assertEquals("Unexpected process action", dashboard.path("message").asText());
    }

    private WebCommandResolver.Resolution completed(String input) {
        WebCommandResolver.Resolution result = resolve(input);
        assertEquals(WebCommandResolver.Status.COMPLETED, result.status(), result.toString());
        assertNull(result.modelPrompt());
        return result;
    }

    private WebCommandResolver.Resolution resolve(String rawInput) {
        String json = MAPPER.createObjectNode().put("version", 1).put("sessionId", session)
                .put("rawInput", rawInput).toString();
        return WebCommandResolver.resolve(WebChatInput.parse(json), project);
    }
}
