package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.metrics.ModelUsageScope;
import ai.kompile.cli.common.metrics.ToolCallUsage;
import ai.kompile.cli.common.metrics.ToolCallUsageJournal;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatCompleter;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The in-chat tool loop accounts each call the way the MCP stdio server does: model usage a
 * tool makes on its worker thread (a native subagent's requests) is charged to that call in the
 * shared usage journal, under the same id as the call's catalog row.
 */
@TemporaryUserHome
class AgenticChatLoopToolUsageAccountingTest {
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir Path directory;

    @AfterEach
    void resetUi() {
        ChatCompleter.setContentOutput(null);
    }

    @Test
    void modelUsageInsideAToolIsChargedToThatCall() throws Exception {
        AtomicReference<String> workerThread = new AtomicReference<>();
        ToolRegistry tools = new ToolRegistry(MAPPER);
        tools.register(new CliTool() {
            public String id() { return "probe"; }
            public String description() { return "reports model usage the way a subagent does"; }
            public JsonNode parameterSchema() { return MAPPER.createObjectNode().put("type", "object"); }
            public String permissionKey() { return "read"; }
            public ToolResult execute(JsonNode args, ToolContext context) {
                workerThread.set(Thread.currentThread().getName());
                ModelUsageScope.capture("openai", "inner-model", 55, 5, 0, 0);
                return ToolResult.success("probed");
            }
        });
        PermissionService permissions = new PermissionService();
        permissions.allowAll();
        ChatCompleter.setContentOutput(ignored -> { });
        try (var client = new DirectLlmClient(new ChatConfig("custom", null, "usage-test", "http://unused.invalid"), MAPPER) {
            private int calls;

            @Override
            public StreamResult streamChat(String user, String system, ArrayNode toolSchemas,
                                           List<ToolCallResultInput> results, String model,
                                           List<AttachmentInput> attachments) {
                StreamResult result = new StreamResult();
                if (++calls == 1) {
                    ToolCallOutput call = new ToolCallOutput();
                    call.id = "call-probe";
                    call.name = "probe";
                    call.arguments = MAPPER.createObjectNode();
                    result.toolCalls.add(call);
                } else {
                    result.text = "done";
                }
                return result;
            }
        }) {
            AgenticChatLoop loop = new AgenticChatLoop(null, MAPPER, tools, permissions,
                    new AgentRegistry(), directory, client, null);
            loop.chat("probe it", "usage-session", "coder", "default", false);
        }

        assertTrue(workerThread.get() != null && workerThread.get().startsWith("chat-tool-"),
                "the tool ran on the loop's worker thread: " + workerThread.get());
        Path toolCalls = KompileHome.homeDirectory().toPath().resolve("conversations").resolve("tool-calls");
        List<ToolCallUsage> journaled = new ArrayList<>();
        for (String line : Files.readAllLines(ToolCallUsageJournal.defaultJournalFile(toolCalls))) {
            JsonNode node = MAPPER.readTree(line);
            if (node instanceof ObjectNode record
                    && ToolCallUsageJournal.RECORD_TYPE.equals(record.path("recordType").asText())) {
                journaled.add(ToolCallUsage.fromJsonNode(record));
            }
        }
        List<ToolCallUsage> probes = journaled.stream().filter(u -> "probe".equals(u.requestedToolName())).toList();
        assertEquals(1, probes.size(), journaled.toString());
        ToolCallUsage usage = probes.get(0);
        assertEquals(ToolCallUsage.ExecutionOutcome.EXECUTED, usage.outcome());
        assertEquals(1, usage.modelExecutions().size());
        assertEquals(55L, usage.modelExecutions().get(0).inputTokens());
        assertEquals(5L, usage.modelExecutions().get(0).outputTokens());
        // The catalog row carries the same id, so the call's detail view joins its tokens.
        String catalog = Files.readString(toolCalls.resolve(usage.sessionId() + ".jsonl"));
        assertTrue(catalog.contains("\"id\":\"" + usage.invocationId() + "\""), catalog);
    }
}
