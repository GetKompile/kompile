package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatRepl;
import ai.kompile.cli.main.chat.activity.ActivityStorage;
import ai.kompile.cli.main.chat.activity.ConversationActivityService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** timelineFollow streams this chat's journal as it changes, as /timeline follow does in the terminal. */
@TemporaryUserHome
class WebTimelineFollowTest {
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private final String session = "web-session-" + UUID.randomUUID();
    @TempDir Path project;

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void followPrintsAPageWhenTheJournalChangesThenEnds() throws Exception {
        ChatRepl.TimelineLifecycle first = new ChatRepl.TimelineLifecycle(
                new ConversationActivityService(new ActivityStorage(), List.of()), session, project, false);
        first.toolStarted("call-a", "alpha");
        first.close();

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        AtomicInteger exit = new AtomicInteger(-1);
        Thread follow = new Thread(() -> exit.set(WebTimelineFollow.run(follow(), project,
                new WebCommandResolver.RunPermissions(null, null, false), out, 9_000)));
        follow.start();
        waitFor(() -> lines(bytes).size() >= 1);
        String firstPage = lines(bytes).get(0).path("text").asText();
        assertTrue(firstPage.contains("tool=alpha"), firstPage);
        assertFalse(firstPage.contains("Following this view"), "the terminal's follow hint is not a browser page");

        ChatRepl.TimelineLifecycle second = new ChatRepl.TimelineLifecycle(
                new ConversationActivityService(new ActivityStorage(), List.of()), session, project, false);
        second.toolStarted("call-b", "beta");
        second.close();
        waitFor(() -> lines(bytes).stream().anyMatch(line -> line.path("text").asText().contains("tool=beta")));

        follow.join(20_000);
        assertEquals(0, exit.get());
        List<JsonNode> all = lines(bytes);
        JsonNode last = all.get(all.size() - 1);
        assertEquals("timeline_end", last.path("type").asText());
        assertTrue(last.path("reason").asText().contains("follow again"), last.toString());
        assertTrue(all.stream().filter(line -> line.path("type").asText().equals("timeline")).count() >= 2, all.toString());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aQuietFollowWritesHeartbeatsAndEndsAfterItsViewCloses() throws Exception {
        ChatRepl.TimelineLifecycle first = new ChatRepl.TimelineLifecycle(
                new ConversationActivityService(new ActivityStorage(), List.of()), session, project, false);
        first.toolStarted("call-a", "alpha");
        first.close();

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        assertEquals(0, WebTimelineFollow.run(follow(), project,
                new WebCommandResolver.RunPermissions(null, null, false), out, 1_500, 200));
        List<JsonNode> all = lines(bytes);
        assertTrue(all.stream().anyMatch(line -> line.path("type").asText().equals("timeline_heartbeat")), all.toString());
        assertEquals("timeline_end", all.get(all.size() - 1).path("type").asText(), "nothing follows the end line");
    }

    @Test
    void followNeedsASessionAndNothingElse() {
        assertTrue(follow().timelineFollow());
        assertThrows(IllegalArgumentException.class, () -> WebChatInput.parse(
                "{\"version\":1,\"timelineFollow\":true}"));
        assertThrows(IllegalArgumentException.class, () -> WebChatInput.parse(
                "{\"version\":1,\"sessionId\":\"s\",\"timelineFollow\":true,\"rawInput\":\"/timeline\"}"));
        for (String extra : new String[]{"\"supplementalContext\":\"x\"", "\"modelVendor\":\"openai\"",
                "\"insightsTopic\":\"crawl\"", "\"insightsQuestion\":\"why\""}) {
            assertThrows(IllegalArgumentException.class, () -> WebChatInput.parse(
                    "{\"version\":1,\"sessionId\":\"s\",\"timelineFollow\":true," + extra + "}"), extra);
        }
        assertThrows(IllegalArgumentException.class, () -> WebChatInput.parse(
                "{\"version\":1,\"sessionId\":\"s\",\"timelineFollow\":\"yes\"}"));
        assertFalse(WebChatInput.parse("{\"version\":1,\"rawInput\":\"hi\"}").timelineFollow());
    }

    private WebChatInput follow() {
        return WebChatInput.parse(MAPPER.createObjectNode().put("version", 1).put("sessionId", session)
                .put("timelineFollow", true).toString());
    }

    private static List<JsonNode> lines(ByteArrayOutputStream bytes) {
        List<JsonNode> parsed = new ArrayList<>();
        String text;
        synchronized (bytes) { text = bytes.toString(StandardCharsets.UTF_8); }
        for (String line : text.split("\n")) {
            if (line.isBlank()) continue;
            try { parsed.add(MAPPER.readTree(line)); } catch (Exception partial) { break; }
        }
        return parsed;
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("timed out waiting for a timeline page");
            Thread.sleep(100);
        }
    }
}
