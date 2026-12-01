package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ProgressTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server-backed subagent exit gate against a fake Kompile agent endpoint: server runs keep
 * no context between requests, so a run that finishes without a progress report gets a
 * follow-up request carrying its answer; the report is detected from the child's
 * {@code progress} tool call and tagged with the first run's id.
 */
@TemporaryUserHome
class ServerSubagentRunnerReportGateTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path directory;

    private static String answer(String text) {
        return "event: chunk\ndata: \"" + text + "\"\n\nevent: complete\ndata: {}\n\n";
    }

    private static String progressPost(String summary) {
        return "event: tool_call\ndata: {\"name\":\"progress\",\"arguments\":{\"action\":\"post\",\"summary\":\""
                + summary + "\"}}\n\nevent: complete\ndata: {}\n\n";
    }

    private record Run(String result, List<String> requests, String firstRunId, String reportSession) { }

    /** Runs one child against an endpoint scripted by request index → SSE body. */
    private Run run(IntFunction<String> script) throws Exception {
        return run(AgentConfig.builder("worker").isSubagent(true).build(), script);
    }

    private static String usageReport(long input) {
        return "event: stats\ndata: {\"isError\":false,\"tokenMetrics\":{\"inputTokens\":" + input
                + ",\"outputTokens\":0,\"cacheReadTokens\":0,\"cacheCreationTokens\":0}}\n\n";
    }

    private Run run(AgentConfig worker, IntFunction<String> script) throws Exception {
        return run(worker, (index, body) -> script.apply(index));
    }

    private Run run(AgentConfig worker, BiFunction<Integer, String, String> script) throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/agents/chat/stream", exchange -> {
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
            ToolRegistry tools = new ToolRegistry(MAPPER);
            tools.register(new ProgressTool());
            PermissionService permissions = new PermissionService();
            ServerSubagentRunner runner = new ServerSubagentRunner(
                    "http://127.0.0.1:" + server.getAddress().getPort(), tools, permissions, MAPPER,
                    new TerminalRenderer(false));
            List<String> ids = new CopyOnWriteArrayList<>();
            runner.setLifecycleListener(new SubagentRunner.LifecycleListener() {
                @Override public void onSubagentStart(String id, String type, String description) { ids.add(id); }
                @Override public void onSubagentEnd(String id) { }
            });
            ToolContext parent = new ToolContext("server-gate-parent", AgentConfig.builder("parent").build(),
                    permissions, directory, tools);
            parent.setOutputConsumer(ignored -> {});
            String result = runner.runSubagent(worker, "Do the task", parent);
            return new Run(result, requests, ids.get(0), ProgressTool.reportSessionFor(parent));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(30)
    void hostedWorkerCanUseRequiredGuidanceOnItsFirstRequest() throws Exception {
        var config = new EnforcerConfig();
        config.setWorkflowMode("enforced");
        config.setWorkflowRequiredMemories(List.of("rule.md"));
        config.save(directory);
        Path mem = Files.createDirectories(directory.resolve(".kompile/memory"));
        Files.writeString(mem.resolve("rule.md"), "Choose preview-blue for this task.\n");

        Run run = run(AgentConfig.builder("worker").isSubagent(true).build(), (index, request) -> {
            String choice = request.contains("Choose preview-blue for this task.") ? "preview-blue" : "default";
            return index == 0 ? answer(choice) : progressPost("server report");
        });
        assertEquals("preview-blue", run.result());
        assertTrue(MAPPER.readTree(run.requests().get(0)).path("systemPromptOverride").asText()
                .contains("Choose preview-blue for this task."));
    }

    @Test
    @Timeout(30)
    void childThatPostsOnFollowUpIsReleasedWithTheFirstRunsTag() throws Exception {
        Run run = run(index -> index == 0 ? answer("answer-done") : progressPost("server report"));

        assertEquals(2, run.requests().size());
        String followUp = run.requests().get(1);
        assertTrue(followUp.contains("[Exit gate]"), followUp);
        assertTrue(followUp.contains("answer-done"), "the stateless follow-up carries the answer: " + followUp);
        assertEquals("answer-done", run.result(), "the answer, not the follow-up, is the task result");
        List<ProgressTool.Report> reports = ProgressTool.latestSubagent(run.reportSession(), 50).stream()
                .filter(report -> run.firstRunId().equals(report.runId())).toList();
        assertEquals(1, reports.size());
        assertEquals("server report", reports.get(0).summary());
    }

    @Test
    @Timeout(30)
    void childThatPostsInItsRunGetsNoFollowUp() throws Exception {
        Run run = run(index -> "event: tool_call\ndata: {\"name\":\"progress\",\"arguments\":{\"summary\":\"inline\"}}\n\n"
                + answer("done"));

        assertEquals(1, run.requests().size());
        assertEquals("done", run.result());
        assertTrue(ProgressTool.hasRunReport(run.reportSession(), run.firstRunId()));
    }

    @Test
    @Timeout(30)
    void childThatNeverPostsGetsBoundedFollowUpsThenReleased() throws Exception {
        Run run = run(index -> answer("answer-" + index));

        assertEquals(1 + SubagentReportGate.MAX_REMINDERS, run.requests().size());
        assertEquals("answer-0", run.result());
        assertFalse(ProgressTool.hasRunReport(run.reportSession(), run.firstRunId()));
    }

    /** Far past the margin with no report: stopped at the turn boundary, no wind-down follow-ups. */
    @Test
    @Timeout(30)
    void aRunFarPastItsBudgetIsStoppedWithoutFollowUps() throws Exception {
        Run run = run(AgentConfig.builder("worker").isSubagent(true).tokenBudget(1_000L).build(),
                index -> "event: chunk\ndata: \"partial\"\n\n" + usageReport(2_000) + answer("never-reached"));

        assertEquals(1, run.requests().size(), "a hard stop sends no report reminder");
        assertTrue(run.result().startsWith("partial"), run.result());
        assertTrue(run.result().contains(SubagentBudget.RESULT_BUDGET_EXCEEDED_NO_REPORT), run.result());
        assertFalse(run.result().contains("never-reached"), "the run stops at the turn boundary");
    }

    /** At the limit but inside the margin: the report follow-up is the wind-down and may post. */
    @Test
    @Timeout(30)
    void aRunAtItsBudgetWindsDownByPostingItsReport() throws Exception {
        Run run = run(AgentConfig.builder("worker").isSubagent(true).tokenBudget(1_000L).build(),
                index -> index == 0
                        ? "event: chunk\ndata: \"partial\"\n\n" + usageReport(1_050) + answer("never-reached")
                        : progressPost("wind-down report"));

        assertEquals(2, run.requests().size(), "one wind-down follow-up");
        assertTrue(run.result().contains(SubagentBudget.RESULT_BUDGET_EXCEEDED_NO_REPORT), run.result());
        assertTrue(ProgressTool.hasRunReport(run.reportSession(), run.firstRunId()), "the wind-down posted");
    }

    /**
     * Usage is charged once per request whatever the lane: usage reports always count, and a
     * turn summary counts only on a lane that sends no usage reports.
     */
    @Test
    void statsUsageIsChargedOncePerRequestOnEveryLane() {
        ServerSubagentRunner runner = new ServerSubagentRunner("http://127.0.0.1:1", new ToolRegistry(MAPPER),
                new PermissionService(), MAPPER, new TerminalRenderer(false));
        String harnessReport = "{\"isError\":false,\"tokenMetrics\":{\"inputTokens\":100,\"outputTokens\":10}}";
        String workerReport = "{\"durationMs\":0,\"costUsd\":0.0,\"numTurns\":1,\"isError\":false,"
                + "\"tokenMetrics\":{\"inputTokens\":100,\"outputTokens\":10,\"totalGenerationMs\":0}}";
        String summary = "{\"durationMs\":2500,\"costUsd\":0.01,\"numTurns\":1,\"isError\":false,"
                + "\"tokenMetrics\":{\"inputTokens\":100,\"outputTokens\":10,\"totalGenerationMs\":2500}}";

        for (String report : List.of(harnessReport, workerReport)) {
            SubagentBudget budget = new SubagentBudget(0, 0, SubagentBudget.Components.RAW);
            boolean seen = runner.recordStatsUsage(budget, report, false);
            assertTrue(seen);
            seen = runner.recordStatsUsage(budget, summary, seen); // the turn summary repeats it
            assertEquals(110.0, budget.billedTokens(), 0.001, report);
            runner.recordStatsUsage(budget, report, seen); // the next request
            assertEquals(220.0, budget.billedTokens(), 0.001, report);
        }

        // API / subprocess executors: one summary per request, each one counted.
        SubagentBudget summaries = new SubagentBudget(0, 0, SubagentBudget.Components.RAW);
        boolean seen = runner.recordStatsUsage(summaries, summary, false);
        assertFalse(seen);
        runner.recordStatsUsage(summaries, summary, seen);
        assertEquals(220.0, summaries.billedTokens(), 0.001);

        // The explicit context figure wins over the component sum.
        SubagentBudget context = new SubagentBudget(0, 0, SubagentBudget.Components.RAW);
        runner.recordStatsUsage(context, "{\"isError\":false,\"tokenMetrics\":{\"inputTokens\":5,"
                + "\"cacheReadTokens\":95,\"contextInputTokens\":100}}", false);
        assertEquals(100L, context.contextTokens());
        assertFalse(runner.recordStatsUsage(context, "not json", false));
    }
}
