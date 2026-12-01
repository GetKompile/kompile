package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.testing.SubagentTestLogins;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.EditCoordinatorTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.coordination.AgentEntry;
import ai.kompile.cli.main.coordination.CoordinationMessage;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An in-process subagent answers its OWN coordination mailbox, never its parent's: while it
 * runs it is on the bus under its own id, mail addressed to that id stops its next tool call
 * until it drains it, and the parent's pending mail neither stops it nor is drained by it.
 */
@TemporaryUserHome
class DirectSubagentRunnerMailboxTest {
    @BeforeEach void subagentLogin() throws Exception { SubagentTestLogins.install("custom"); }


    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static String toolCall(String id, String name, String arguments) {
        return "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"" + id + "\","
                + "\"type\":\"function\",\"function\":{\"name\":\"" + name + "\","
                + "\"arguments\":" + MAPPER.valueToTree(arguments) + "}}]},"
                + "\"finish_reason\":\"tool_calls\"}]}";
    }

    private static String textChunk(String content) {
        return "{\"choices\":[{\"delta\":{\"content\":\"" + content + "\"},"
                + "\"finish_reason\":\"stop\"}]}";
    }

    private static void respondSse(HttpExchange exchange, String chunk) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        exchange.getResponseBody().write(("data: " + chunk + "\n\ndata: [DONE]\n\n")
                .getBytes(StandardCharsets.UTF_8));
        exchange.close();
    }

    /** The last wire message: its role and content. */
    private static JsonNode lastMessage(String requestBody) {
        try {
            JsonNode messages = MAPPER.readTree(requestBody).path("messages");
            return messages.isArray() && !messages.isEmpty()
                    ? messages.get(messages.size() - 1) : MAPPER.createObjectNode();
        } catch (IOException e) {
            return MAPPER.createObjectNode();
        }
    }

    private static final class ProbeTool implements CliTool {
        final AtomicInteger calls = new AtomicInteger();

        @Override public String id() { return "mailbox_probe"; }
        @Override public String description() { return "Probe tool"; }
        @Override public String permissionKey() { return "read"; }

        @Override
        public JsonNode parameterSchema() {
            ObjectNode schema = MAPPER.createObjectNode();
            schema.put("type", "object");
            schema.putObject("properties");
            return schema;
        }

        @Override
        public ToolResult execute(JsonNode params, ToolContext context) {
            return ToolResult.success("probe-ran-" + calls.incrementAndGet());
        }
    }

    @Test
    @Timeout(60)
    void subagentStopsForItsOwnMailDrainsItAndLeavesTheParentsMailAlone(@TempDir Path workspace)
            throws Exception {
        CoordinationStateManager host = new CoordinationStateManager(workspace, "mailbox-host", MAPPER);
        CoordinationStateManager peer = new CoordinationStateManager(workspace, "mailbox-peer", MAPPER);
        List<String> toolResults = new CopyOnWriteArrayList<>();
        AtomicInteger toolTurns = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            JsonNode last = lastMessage(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8));
            if (!"tool".equals(last.path("role").asText())) {
                respondSse(exchange, toolCall("call-1", "mailbox_probe", "{}"));
                return;
            }
            toolResults.add(last.path("content").asText());
            switch (toolTurns.incrementAndGet()) {
                case 1 -> respondSse(exchange, toolCall("call-2", "edit_coordinator",
                        "{\"action\":\"ack_all\"}"));
                case 2 -> respondSse(exchange, toolCall("call-3", "mailbox_probe", "{}"));
                default -> respondSse(exchange, textChunk("child-done"));
            }
        });
        server.start();
        try {
            PermissionService permissions = new PermissionService();
            permissions.allowAll();
            ToolRegistry tools = new ToolRegistry(MAPPER);
            ProbeTool probe = new ProbeTool();
            tools.register(probe);
            tools.register(new EditCoordinatorTool(host));
            ChatConfig config = new ChatConfig("custom", "test", "child-model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            config.setContextWindowTokens(100_000);
            config.setMaxOutputTokens(256);
            config.setAutoCompactEnabled(false);
            config.setPromptCacheRetention("none");
            DirectSubagentRunner runner = new DirectSubagentRunner(config, MAPPER, tools, permissions,
                    new TerminalRenderer(false));
            ToolContext parent = new ToolContext("mailbox-host",
                    AgentConfig.builder("parent").build(), permissions, workspace, tools);

            CoordinationMessage forParent = peer.sendMessage("mailbox-host", "request", "for the parent", null);
            AtomicReference<String> childId = new AtomicReference<>();
            AtomicBoolean listedWhileRunning = new AtomicBoolean();
            runner.setLifecycleListener(new SubagentRunner.LifecycleListener() {
                @Override public void onSubagentStart(String id, String type, String description) {
                    childId.set(id);
                    listedWhileRunning.set(peer.queryAgents().stream()
                            .map(AgentEntry::getSessionId).anyMatch(id::equals));
                    try {
                        peer.sendMessage(peer.resolveAgentSessionId(id), "request", "stop and rebase", null);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
                @Override public void onSubagentEnd(String id) { }
            });

            String answer = runner.runSubagent(AgentConfig.builder("explore").isSubagent(true)
                    .systemPrompt("Child system prompt").build(), "Run the probe", parent);

            assertTrue(answer.contains("child-done"), answer);
            assertNotNull(childId.get());
            assertTrue(listedWhileRunning.get(), "a running subagent must be addressable on the bus");
            assertEquals(3, toolResults.size(), () -> "tool results: " + toolResults);
            assertTrue(toolResults.get(0).contains("Not executed"), toolResults.get(0));
            assertTrue(toolResults.get(0).contains("read_messages"), toolResults.get(0));
            assertTrue(toolResults.get(1).contains("Acknowledged 1"), toolResults.get(1));
            assertTrue(toolResults.get(2).contains("probe-ran-1"), toolResults.get(2));
            assertEquals(1, probe.calls.get(), "the refused call must not have run");
            assertTrue(host.readMessages(childId.get(), 20).isEmpty());
            assertEquals(List.of(forParent.getMessageId()),
                    host.readMessages(20).stream().map(CoordinationMessage::getMessageId).toList(),
                    "the subagent must neither be stopped by nor drain its parent's mail");
            assertFalse(peer.queryAgents().stream().map(AgentEntry::getSessionId)
                    .anyMatch(childId.get()::equals), "an ended run leaves the bus");
        } finally {
            server.stop(0);
            host.shutdown();
            peer.shutdown();
        }
    }
}
