package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A live web run journals its activity, so /timeline sent between runs reads what it did. */
@TemporaryUserHome
class HeadlessWebTimelineTest {
    @Test
    @Timeout(30)
    void webRunJournalsItsTurnsForTheWebTimeline(@TempDir Path project) throws Exception {
        // The fake model never calls memory.
        EnforcerConfig memoryOptOut = new EnforcerConfig();
        memoryOptOut.setMemoryBeforeResponse(false);
        memoryOptOut.save(project);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                byte[] body = ("data: {\"choices\":[{\"delta\":{\"content\":\"main answer\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally { exchange.close(); }
        });
        server.start();
        try {
            String id = UUID.randomUUID().toString();
            ChatConfig config = new ChatConfig("custom", null, "configured-model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            List<HeadlessRunEvent> events = new CopyOnWriteArrayList<>();
            String prompt = "Summarize the parser module";
            HeadlessAgentRunner.Options options = new HeadlessAgentRunner.Options(
                    // Live web controls run only in the browser's mode: web-json input, JSON event output.
                    prompt, id, false, null, null, HeadlessAgentRunner.OutputMode.JSON,
                    project, 0, null, null, null, events::add, config, null,
                    false, false, null, false)
                    .withWebInput(new WebChatInput(WebChatInput.VERSION, prompt, "", id));
            try (var controls = new WebHarnessControls(new ByteArrayInputStream(new byte[0]))) {
                assertEquals(0, new HeadlessAgentRunner(controls).run(options).exitCode(), events.toString());
            }

            WebCommandResolver.Resolution page = WebCommandResolver.resolve(
                    new WebChatInput(WebChatInput.VERSION, "/timeline", "", id), project,
                    new ChatSessionStateStore(), config);
            assertEquals(WebCommandResolver.Status.COMPLETED, page.status(), page.text());
            for (String expected : new String[]{"run.started", "turn.started", "turn.finished", "run.closed"}) {
                assertTrue(page.text().contains(expected), expected + " in " + page.text());
            }
        } finally { server.stop(0); }
    }
}
