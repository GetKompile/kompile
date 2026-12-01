package ai.kompile.cli.main.chat.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Anthropic wire repair for orphaned {@code tool_use} blocks: a turn that dies
 * between the model emitting a call and the call being executed (cancellation,
 * provider error, truncation replay) leaves history Anthropic permanently
 * rejects with {@code messages.N: `tool_use` ids were found without
 * `tool_result` blocks immediately after}. The sanitizer must answer every
 * unanswered call with a synthesized errored {@code tool_result} in the next
 * message instead of dropping history, placed ahead of any text (Anthropic
 * rejects a user message whose text precedes its tool results). A live turn,
 * whose results the agentic loop supplies, is never touched.
 */
class DirectLlmClientToolPairingTest {

    private static final String ORPHAN_ID = "toolu_01XJzr9zj4kvrh5LDhpUc6z6";

    @Test
    void anthropicWireAnswersOrphanedToolUseWithSynthesizedToolResult() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = capturingServer(requestBody);
        try {
            ObjectMapper mapper = new ObjectMapper();
            DirectLlmClient client = anthropicClient(server, mapper);

            // A turn that died after the model emitted the calls: the orphaned
            // tool_use has no tool_result in the next message, while its healthy
            // sibling is correctly paired — proving the sanitizer repairs the
            // orphan without touching the healthy pair.
            client.addReplayedToolCalls(List.of(
                    new ReplayedToolCallInput("read", ORPHAN_ID, "{\"path\":\"/etc/hosts\"}"),
                    new ReplayedToolCallInput("grep", "toolu_healthy1", "{\"pattern\":\"x\"}")),
                    null);
            client.addReplayedToolResult("grep", "toolu_healthy1", "1 match");

            client.streamChat("continue", "system", null, null);

            JsonNode wire = mapper.readTree(requestBody.get());
            JsonNode followWire = wire.path("messages").path(1).path("content");
            boolean orphanAnswered = false;
            int resultCount = 0;
            for (JsonNode block : followWire) {
                if ("tool_result".equals(block.path("type").asText())) {
                    resultCount++;
                    if (ORPHAN_ID.equals(block.path("tool_use_id").asText())) {
                        orphanAnswered = true;
                        assertTrue(block.path("is_error").asBoolean(false),
                                "the synthesized result must be flagged as an error");
                        assertFalse(block.path("content").asText("").isBlank(),
                                "the synthesized result must explain why it is empty");
                    } else {
                        assertEquals("1 match", block.path("content").asText(),
                                "the healthy pair must keep its original tool_result untouched");
                        assertFalse(block.path("is_error").asBoolean(false));
                    }
                }
            }
            assertTrue(orphanAnswered,
                    "the orphaned tool_use must gain a synthesized tool_result in the next message");
            assertEquals(2, resultCount,
                    "the healthy pair must keep its original tool_result untouched");
            assertEquals("toolu_healthy1", followWire.path(0).path("tool_use_id").asText(),
                    "a real result keeps its position; the synthesized one follows it");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anthropicWireAnswersOrphanInFinalAssistantMessageAheadOfTheUserText() throws Exception {
        // The stored history ends on a tool_use that never ran (the turn died) and
        // the user sends a new message with no tool results. Sent as-is, Anthropic
        // rejects the request; the synthesized result must lead the user's turn and
        // the user's own text must follow it unchanged.
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = capturingServer(requestBody);
        try {
            ObjectMapper mapper = new ObjectMapper();
            DirectLlmClient client = anthropicClient(server, mapper);
            client.addReplayedToolCall("read", "toolu_tail1", "{}");

            client.streamChat("continue", "system", null, null);

            JsonNode messages = mapper.readTree(requestBody.get()).path("messages");
            assertEquals(2, messages.size(),
                    "the user turn must be appended after the stored tail, never merged or dropped");
            assertEquals("user", messages.path(1).path("role").asText());
            JsonNode userContent = messages.path(1).path("content");
            assertEquals(2, userContent.size(), "one synthesized result plus the user's text");

            JsonNode first = userContent.path(0);
            assertEquals("tool_result", first.path("type").asText(),
                    "tool results must precede any text in the answering user message");
            assertEquals("toolu_tail1", first.path("tool_use_id").asText());
            assertTrue(first.path("is_error").asBoolean(false),
                    "the synthesized result must be flagged as an error");

            JsonNode second = userContent.path(1);
            assertEquals("text", second.path("type").asText());
            assertEquals("continue", second.path("text").asText(),
                    "the user's own text must be preserved verbatim after the result");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anthropicWireLeavesALiveToolTurnUntouched() throws Exception {
        // The live turn: the loop supplies the executed result in the same send.
        // Nothing may be synthesized — the real result is the only answer.
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = capturingServer(requestBody);
        try {
            ObjectMapper mapper = new ObjectMapper();
            DirectLlmClient client = anthropicClient(server, mapper);
            client.addReplayedToolCall("read", "toolu_live1", "{}");

            client.streamChat(null, "system", null,
                    List.of(new ToolCallResultInput("toolu_live1", "read", "file body", false)));

            JsonNode messages = mapper.readTree(requestBody.get()).path("messages");
            assertEquals(2, messages.size());
            JsonNode resultContent = messages.path(1).path("content");
            assertEquals(1, resultContent.size(),
                    "the live result must be the only block — nothing synthesized");
            JsonNode result = resultContent.path(0);
            assertEquals("tool_result", result.path("type").asText());
            assertEquals("toolu_live1", result.path("tool_use_id").asText());
            assertEquals("file body", result.path("content").asText());
            assertFalse(result.path("is_error").asBoolean(false));
        } finally {
            server.stop(0);
        }
    }

    private DirectLlmClient anthropicClient(HttpServer server, ObjectMapper mapper) {
        ChatConfig config = new ChatConfig(
                "anthropic", "sk-test", "claude-sonnet-4.6", baseUrl(server));
        DirectLlmClient client = new DirectLlmClient(config, mapper);
        client.setOutputConsumer(ignored -> { });
        return client;
    }

    private HttpServer capturingServer(AtomicReference<String> requestBody) throws IOException {
        return server("/v1/messages", exchange -> {
            requestBody.set(new String(
                    exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 400, "{\"error\":{\"message\":\"test\"}}");
        });
    }

    private HttpServer server(String path, HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            try {
                handler.handle(exchange);
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private String baseUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void respond(HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
