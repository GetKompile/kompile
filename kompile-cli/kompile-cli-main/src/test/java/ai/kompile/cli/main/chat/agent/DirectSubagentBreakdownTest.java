package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.testing.SubagentTestLogins;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ProgressTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A worker on an HTTP route against a fake OpenAI-compatible provider: its saved breakdown
 * carries the tool definitions Kompile sent, its tool results, and — when the provider
 * refuses the request — the failure as the reason the run stopped.
 */
@TemporaryUserHome
class DirectSubagentBreakdownTest {
    @BeforeEach void subagentLogin() throws Exception { SubagentTestLogins.install("custom"); }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path directory;

    private static final String PROGRESS_CALL = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
            + "\"id\":\"call-1\",\"type\":\"function\",\"function\":{\"name\":\"progress\","
            + "\"arguments\":\"{\\\"action\\\":\\\"post\\\",\\\"summary\\\":\\\"done\\\"}\"}}]},"
            + "\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n";
    private static final String DONE = "data: {\"choices\":[{\"delta\":{\"content\":\"finished\"},"
            + "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";

    /** Runs one worker; {@code status} 200 answers with a progress post then text, anything else refuses. */
    private String run(int status, List<String> requests) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int index = requests.size();
            requests.add(body);
            byte[] reply = (status == 200 ? (index == 0 ? PROGRESS_CALL : DONE)
                    : "{\"error\":{\"message\":\"Insufficient Balance\",\"type\":\"insufficient_balance_error\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", status == 200 ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(status, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        List<String> ids = new CopyOnWriteArrayList<>();
        try {
            ChatConfig config = new ChatConfig("custom", "test", "model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            config.setAutoCompactEnabled(false);
            config.setCompactionReserveTokens(100);
            ToolRegistry tools = new ToolRegistry(MAPPER);
            tools.register(new ProgressTool());
            PermissionService permissions = new PermissionService();
            DirectSubagentRunner runner = new DirectSubagentRunner(config, MAPPER, tools,
                    permissions, new TerminalRenderer(false));
            runner.setLifecycleListener(new SubagentRunner.LifecycleListener() {
                @Override public void onSubagentStart(String id, String type, String description) { ids.add(id); }
                @Override public void onSubagentEnd(String id) { }
            });
            AgentConfig agent = AgentConfig.builder("worker").isSubagent(true).preloadTools(List.of("read")).build();
            ToolContext parent = new ToolContext("breakdown-parent", AgentConfig.builder("parent").build(),
                    permissions, directory, tools);
            parent.setOutputConsumer(ignored -> {});
            try {
                runner.runSubagent(agent, "Do the task", parent);
            } catch (Exception refused) {
                // A refused request ends the run; the breakdown below must say why.
            }
        } finally {
            server.stop(0);
        }
        assertTrue(!ids.isEmpty(), "the worker started");
        SubagentBreakdown saved = SubagentBreakdown.load(ids.get(0));
        assertNotNull(saved, "every worker run leaves a breakdown");
        return saved.render();
    }

    @Test
    @Timeout(30)
    void aCompletedRunRecordsTheToolDefinitionsItSentAndItsToolResults() throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        String breakdown = run(200, requests);

        assertTrue(breakdown.contains("Preloaded tools: read, progress"), breakdown);
        assertTrue(breakdown.contains("tool definitions"), breakdown);
        assertTrue(breakdown.contains("task message"), breakdown);
        assertTrue(breakdown.contains("Tool results by tool:\n  progress"), breakdown);
        assertTrue(requests.get(0).contains("\"progress\""), "the preloaded report tool is offered: " + requests.get(0));
    }

    @Test
    @Timeout(30)
    void aRefusedRequestIsTheRecordedReasonTheRunStopped() throws Exception {
        String breakdown = run(402, new CopyOnWriteArrayList<>());

        assertTrue(breakdown.contains("tool definitions"), "what was sent is saved even when the request fails: " + breakdown);
        assertTrue(breakdown.contains("\nStopped: failed: "), breakdown);
        assertTrue(breakdown.contains("402") || breakdown.contains("Insufficient Balance"), breakdown);
    }
}
