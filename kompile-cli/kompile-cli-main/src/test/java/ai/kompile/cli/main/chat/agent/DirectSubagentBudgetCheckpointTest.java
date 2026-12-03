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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Budget end-of-run behaviour against a fake OpenAI-compatible provider: a child whose usage
 * jumps past the hard-stop margin in one request is told it hit its limit and gets a
 * report-only turn before any stop, and a route whose measured startup overhead reaches the
 * budget is refused before launch.
 */
@TemporaryUserHome
class DirectSubagentBudgetCheckpointTest {
    @BeforeEach void subagentLogin() throws Exception { SubagentTestLogins.install("custom"); }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path directory;

    /** One response that costs {@code promptTokens}: far past a 1k budget in a single request. */
    private static String expensiveText(String content, long promptTokens) {
        return "data: {\"choices\":[{\"delta\":{\"content\":\"" + content + "\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":" + promptTokens + ",\"completion_tokens\":10}}\n\n"
                + "data: [DONE]\n\n";
    }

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

    private record Fixture(HttpServer server, List<String> requests, DirectSubagentRunner runner, ToolContext parent) { }

    private Fixture fixture(String model, BiFunction<Integer, String, String> script) throws Exception {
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
        ChatConfig config = new ChatConfig("custom", "test", model,
                "http://127.0.0.1:" + server.getAddress().getPort());
        config.setAutoCompactEnabled(false);
        config.setCompactionReserveTokens(100);
        ToolRegistry tools = new ToolRegistry(MAPPER);
        tools.register(new ProgressTool());
        PermissionService permissions = new PermissionService();
        DirectSubagentRunner runner = new DirectSubagentRunner(config, MAPPER, tools,
                permissions, new TerminalRenderer(false));
        ToolContext parent = new ToolContext("budget-checkpoint-parent-" + model,
                AgentConfig.builder("parent").build(), permissions, directory, tools);
        parent.setOutputConsumer(ignored -> {});
        return new Fixture(server, requests, runner, parent);
    }

    private static AgentConfig worker(long tokenBudget) {
        return AgentConfig.builder("worker").isSubagent(true).tokenBudget(tokenBudget).build();
    }

    @Test
    @Timeout(30)
    void childPastTheMarginGetsItsReportTurnBeforeAnyStop() throws Exception {
        Fixture f = fixture("report-turn-model", (index, body) -> index == 0
                ? expensiveText("answer-done", 5_000) : progressCall("report at the limit"));
        try {
            String result = f.runner().runSubagent(worker(1_000), "Do the task", f.parent());

            assertEquals(2, f.requests().size(), "the answer, then one report-only turn");
            String reportTurn = f.requests().get(1);
            assertTrue(reportTurn.contains("BUDGET:"), "the child is told it hit its limit: " + reportTurn);
            assertTrue(result.contains("answer-done"), result);
            assertTrue(result.contains(SubagentBudget.RESULT_BUDGET_EXHAUSTED), result);
            assertFalse(result.contains(SubagentBudget.RESULT_BUDGET_EXCEEDED_NO_REPORT),
                    "a child that reported on its report turn is not stopped as unreported: " + result);
        } finally {
            f.server().stop(0);
        }
    }

    @Test
    @Timeout(30)
    void routeWhoseStartupOverheadReachesTheBudgetIsRefusedBeforeLaunch() throws Exception {
        Fixture f = fixture("floor-model", (index, body) -> switch (index) {
            case 0 -> expensiveText("measured", 5_000);
            case 1 -> progressCall("report");
            default -> text("done");
        });
        try {
            // The first run on the route measures its startup overhead (5k prompt tokens).
            f.runner().runSubagent(worker(1_000), "Do the task", f.parent());
            int sent = f.requests().size();

            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> f.runner().runSubagent(worker(1_000), "Do it again", f.parent()));
            assertTrue(refused.getMessage().contains("Refused before launch"), refused.getMessage());
            assertTrue(refused.getMessage().contains("custom/floor-model"), refused.getMessage());
            assertEquals(sent, f.requests().size(), "a refused run sends nothing");

            // A budget above the floor is admitted on the same route.
            f.runner().runSubagent(worker(50_000), "Do it with room", f.parent());
            assertTrue(f.requests().size() > sent);
        } finally {
            f.server().stop(0);
        }
    }
}
