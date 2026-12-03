package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.cli.main.chat.SubagentRunsReport;
import ai.kompile.cli.main.chat.ToolUsageAccounting;
import ai.kompile.cli.common.metrics.ToolCallUsage;
import ai.kompile.cli.common.metrics.ToolUsageRecorder;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.testing.SubagentTestLogins;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.mcp.stdio.TaskLineage;
import ai.kompile.cli.mcp.stdio.TaskRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every subagent lane journals its settled usage into the project token journal, under its
 * own session and stamped with the launching chat and its model-turn time, so the token
 * dashboards count subagents and show each one's tokens and runtime.
 */
@TemporaryUserHome
class SubagentUsageJournalTest {

    @TempDir
    Path directory;

    private static List<TokenUsageJournal.Entry> journaled(Path project) {
        return TokenUsageJournal.read(KompileHome.homeDirectory().toPath().resolve("conversations"),
                project.toString(), Instant.now().minus(Duration.ofMinutes(5)), Instant.now().plusSeconds(5)).entries();
    }

    @Test
    void eachEntryCarriesTheParentAndTheModelTimeSinceTheLastWithoutRecountingAResume() {
        AtomicLong active = new AtomicLong(90_000); // a resume restored 90 s of earlier model time
        SubagentUsageJournal journal = new SubagentUsageJournal(directory.resolve("conversations"), "subagent-a",
                "chat-parent", directory, "coder", "openai", "model-a", active::get, 90_000);
        active.addAndGet(4_000);
        journal.record(100, 20, 300, 5);
        journal.record(0, 0, 0, 0); // nothing settled: nothing journaled
        active.addAndGet(6_000);
        journal.route(null, "model-b");
        journal.record(10, 2, 0, 0);

        List<TokenUsageJournal.Entry> entries = TokenUsageJournal.read(directory.resolve("conversations"),
                directory.toString(), Instant.now().minusSeconds(60), Instant.now().plusSeconds(5)).entries();
        assertEquals(2, entries.size());
        TokenUsageJournal.Entry first = entries.get(0);
        assertTrue(first.subagent());
        assertEquals("subagent-a", first.sessionId());
        assertEquals("chat-parent", first.parentSessionId());
        assertEquals(4_000, first.activeMs(), "the restored 90 s were journaled by the earlier run");
        assertEquals(425, first.total());
        assertEquals("model-a", first.model());
        assertEquals(6_000, entries.get(1).activeMs());
        assertEquals("model-b", entries.get(1).model(), "a failover's model labels its own requests");
    }

    @Test
    void aChildWithoutAParentSessionIsAttributedToItself() {
        SubagentUsageJournal journal = new SubagentUsageJournal(directory.resolve("conversations"), "subagent-b",
                null, directory, "coder", null, null, () -> 0, 0);
        journal.record(1, 1, 0, 0);
        TokenUsageJournal.Entry entry = TokenUsageJournal.read(directory.resolve("conversations"),
                directory.toString(), Instant.now().minusSeconds(60), Instant.now().plusSeconds(5)).entries().get(0);
        assertEquals("subagent-b", entry.parentSessionId());
        assertTrue(entry.subagent(), "still counted as a subagent run, never as a chat");
    }

    /** Native lane, end to end: a real child run against a fake provider is journaled under its parent. */
    @Test
    @Timeout(15)
    void aNativeSubagentsUsageIsJournaledUnderItsParentChat() throws Exception {
        SubagentTestLogins.install("custom");
        // The project's own .kompile roots its task registry; without one the lookup walks up
        // to any ancestor's (a shared /tmp/.kompile) and sees other runs' records.
        Files.createDirectories(directory.resolve(".kompile"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write((
                    "data: {\"choices\":[{\"delta\":{\"content\":\"done\"},\"finish_reason\":null}]}\n\n"
                            + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":7}}\n\n"
                            + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        try {
            ObjectMapper mapper = new ObjectMapper();
            ChatConfig config = new ChatConfig("custom", "test", "child-model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            config.setPromptCacheRetention("none");
            config.setAutoCompactEnabled(false);
            PermissionService permissions = new PermissionService();
            ToolRegistry tools = new ToolRegistry(mapper);
            DirectSubagentRunner runner = new DirectSubagentRunner(config, mapper, tools, permissions,
                    new TerminalRenderer(false));
            ToolContext parent = new ToolContext("journal-parent", AgentConfig.builder("parent").build(),
                    permissions, directory, tools);
            parent.setOutputConsumer(ignored -> { });
            // The parent's tool call (the in-chat task tool) is open while the child runs: the
            // child's provider usage is charged to that call, exactly once.
            List<ToolCallUsage> charged = new ArrayList<>();
            ToolUsageAccounting accounting = new ToolUsageAccounting(new ToolUsageRecorder() {
                @Override public void record(ToolCallUsage usage) { charged.add(usage); }
                @Override public ObjectNode toJsonNode(ObjectMapper ignored) { return null; }
            });
            ToolUsageAccounting.Invocation call = accounting.begin("journal-parent", "task", "parent",
                    "local-chat", null, "call-1");
            call.open();
            String output;
            try {
                output = runner.runSubagent(AgentConfig.builder("architect").isSubagent(true).build(), "Audit", parent);
            } finally {
                call.close();
            }
            assertTrue(output.contains("done"));
            call.finish(ToolResult.success(output), null, ToolCallUsage.ExecutionOutcome.EXECUTED);
            runner.close();
            assertEquals(1, charged.size());
            assertEquals(100L, charged.get(0).modelExecutions().stream()
                    .mapToLong(event -> event.inputTokens() == null ? 0 : event.inputTokens()).sum());
            assertEquals(7L, charged.get(0).modelExecutions().stream()
                    .mapToLong(event -> event.outputTokens() == null ? 0 : event.outputTokens()).sum());

            List<TokenUsageJournal.Entry> entries = journaled(directory);
            assertEquals(1, entries.size(), entries.toString());
            TokenUsageJournal.Entry entry = entries.get(0);
            assertEquals("journal-parent", entry.parentSessionId());
            assertFalse(entry.sessionId().equals("journal-parent"), "the child journals under its own session");
            assertEquals(107, entry.total());
            assertEquals("architect", entry.agent());
            assertEquals("child-model", entry.model());

            // Its task record names the launching chat and keeps the run's final usage, so
            // the chat's /dashboard-tasks lists it with its tokens and times.
            TaskRecord record = TaskLineage.registry(directory).listAll().stream()
                    .filter(task -> entry.sessionId().equals(task.getTaskId())).findFirst().orElseThrow();
            assertEquals("journal-parent", record.getParentSessionId());
            assertEquals(TaskRecord.Status.COMPLETED, record.getStatus());
            assertTrue(record.getUsageSnapshot() != null && record.getUsageSnapshot().contains("\"input_tokens\":\"100\""),
                    String.valueOf(record.getUsageSnapshot()));
            String runs = SubagentRunsReport.render(TaskLineage.registry(directory).listAll(), "journal-parent", Instant.now());
            assertTrue(runs.contains("Subagent runs · 1 run · 107 tokens"), runs);
        } finally {
            server.stop(0);
        }
    }

    /** Vendor CLI lane: each settled usage report is journaled once, with the runner's model time. */
    @Test
    void aVendorCliSubagentsUsageReportsAreJournaledOnce() {
        TerminalRenderer renderer = new TerminalRenderer(false);
        SubprocessAgentRunner runner = new SubprocessAgentRunner("claude", directory.toString(), true, true,
                "", 8123, null, renderer, new AsciiRenderer(renderer, 100));
        try {
            runner.setOutputConsumer(line -> { });
            runner.setBudget(new SubagentBudget(0, 0, SubagentBudget.Components.BILLED_EQUIVALENT));
            runner.setUsageJournal(new SubagentUsageJournal(directory.resolve("conversations"), "subagent-cli",
                    "chat-parent", directory, "claude", "claude", null, runner::activeMillis, 0));
            runner.processEvent(new PassthroughStreamParser.TokenUsage(50, 5, 1_000, 0), new StringBuilder(),
                    new ArrayList<>(), null, null, renderer.noOpSpinner(), new AtomicBoolean(true), new StringBuilder());
            runner.processEvent(new PassthroughStreamParser.TurnComplete(0, 0.0, 1, 20, 2, 0, 10), new StringBuilder(),
                    new ArrayList<>(), null, null, renderer.noOpSpinner(), new AtomicBoolean(true), new StringBuilder());
            runner.processEvent(new PassthroughStreamParser.TurnComplete(0, 0.0, 1), new StringBuilder(),
                    new ArrayList<>(), null, null, renderer.noOpSpinner(), new AtomicBoolean(true), new StringBuilder());

            List<TokenUsageJournal.Entry> entries = TokenUsageJournal.read(directory.resolve("conversations"),
                    directory.toString(), Instant.now().minusSeconds(60), Instant.now().plusSeconds(5)).entries();
            assertEquals(2, entries.size(), "a turn end without usage journals nothing");
            assertEquals(1_055, entries.get(0).total());
            assertEquals(32, entries.get(1).total());
            assertTrue(entries.stream().allMatch(e -> "chat-parent".equals(e.parentSessionId())));
        } finally {
            runner.cleanup();
        }
    }

    /** Server lane: only counted usage is journaled — a summary repeating usage reports is not. */
    @Test
    void aServerSubagentJournalsOnlyCountedUsage() {
        ServerSubagentRunner runner = new ServerSubagentRunner("http://127.0.0.1:1", new ToolRegistry(new ObjectMapper()),
                new PermissionService(), new ObjectMapper(), new TerminalRenderer(false));
        SubagentBudget budget = new SubagentBudget(0, 0, SubagentBudget.Components.RAW);
        SubagentUsageJournal journal = new SubagentUsageJournal(directory.resolve("conversations"), "server-run",
                "chat-parent", directory, "worker", "kompile", null, budget::activeMillis, 0);
        boolean seen = runner.recordStatsUsage(budget, journal,
                "{\"isError\":false,\"tokenMetrics\":{\"inputTokens\":100,\"outputTokens\":10,\"model\":\"served-model\"}}",
                false);
        runner.recordStatsUsage(budget, journal, "{\"durationMs\":2500,\"costUsd\":0.01,\"numTurns\":1,\"isError\":false,"
                + "\"tokenMetrics\":{\"inputTokens\":100,\"outputTokens\":10,\"totalGenerationMs\":2500}}", seen);

        List<TokenUsageJournal.Entry> entries = TokenUsageJournal.read(directory.resolve("conversations"),
                directory.toString(), Instant.now().minusSeconds(60), Instant.now().plusSeconds(5)).entries();
        assertEquals(1, entries.size());
        assertEquals(110, entries.get(0).total());
        assertEquals("served-model", entries.get(0).model());
        assertEquals("chat-parent", entries.get(0).parentSessionId());
    }
}
