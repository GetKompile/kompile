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
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The native subagent exit gate against a fake OpenAI-compatible provider: a child that
 * finishes without a progress report is reminded and continued (bounded), a child that
 * posts is released, and its report lands in the orchestrator's log tagged with its run id.
 */
@TemporaryUserHome
class DirectSubagentReportGateTest {
    @BeforeEach void subagentLogin() throws Exception { SubagentTestLogins.install("custom"); }


    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path directory;

    private static String text(String content) {
        return "data: {\"choices\":[{\"delta\":{\"content\":\"" + content + "\"},"
                + "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
    }

    private static String progressCall(String summary) {
        return "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"id\":\"call-1\",\"type\":\"function\",\"function\":{\"name\":\"progress\","
                + "\"arguments\":\"{\\\"action\\\":\\\"post\\\",\\\"summary\\\":\\\"" + summary + "\\\"}\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n";
    }

    /** Runs one child against a provider scripted by (request index, request body) → SSE. */
    private Run run(BiFunction<Integer, String, String> script) throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int index = requests.size();
            requests.add(body);
            byte[] events = script.apply(index, body).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(events);
            exchange.close();
        });
        server.start();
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
            AgentConfig agent = AgentConfig.builder("worker").isSubagent(true).build();
            ToolContext parent = new ToolContext("report-gate-parent", AgentConfig.builder("parent").build(),
                    permissions, directory, tools);
            parent.setOutputConsumer(ignored -> {});
            List<String> ids = new CopyOnWriteArrayList<>();
            runner.setLifecycleListener(new SubagentRunner.LifecycleListener() {
                @Override public void onSubagentStart(String id, String type, String description) { ids.add(id); }
                @Override public void onSubagentEnd(String id) { }
            });
            String result = runner.runSubagent(agent, "Do the task", parent);
            return new Run(result, requests, ids.get(0), ProgressTool.reportSessionFor(parent));
        } finally {
            server.stop(0);
        }
    }

    private record Run(String result, List<String> requests, String childId, String reportSession) { }

    @Test
    @Timeout(30)
    void childThatPostsOnReminderIsReleasedAndTaggedAsSubagent() throws Exception {
        Run run = run((index, body) -> switch (index) {
            case 0 -> text("answer-done");
            case 1 -> progressCall("the report");
            default -> text("posted");
        });

        assertEquals(3, run.requests().size(), "answer, reminder turn, post-tool close");
        assertTrue(run.requests().get(1).contains("[Exit gate]"), run.requests().get(1));
        assertTrue(run.result().contains("answer-done"), "the original answer is kept: " + run.result());
        // The class shares one temporary home: select this run's reports.
        List<ProgressTool.Report> reports = ProgressTool.latestSubagent(run.reportSession(), 50).stream()
                .filter(report -> run.childId().equals(report.runId())).toList();
        assertEquals(1, reports.size());
        assertEquals("the report", reports.get(0).summary());
        assertEquals(run.childId(), reports.get(0).runId());
        assertTrue(ProgressTool.hasRunReport(run.reportSession(), run.childId()));
    }

    @Test
    @Timeout(30)
    void childThatPostsBeforeFinishingIsNotReminded() throws Exception {
        Run run = run((index, body) -> index == 0 ? progressCall("early report") : text("done"));

        assertEquals(2, run.requests().size());
        assertFalse(run.requests().get(1).contains("[Exit gate]"));
        assertTrue(ProgressTool.hasRunReport(run.reportSession(), run.childId()));
    }

    @Test
    @Timeout(30)
    void childThatNeverPostsIsRemindedBoundedTimesThenReleased() throws Exception {
        Run run = run((index, body) -> text("answer-" + index));

        assertEquals(1 + SubagentReportGate.MAX_REMINDERS, run.requests().size());
        assertTrue(run.result().contains("answer-0"), run.result());
        assertFalse(ProgressTool.hasRunReport(run.reportSession(), run.childId()));
    }
}
