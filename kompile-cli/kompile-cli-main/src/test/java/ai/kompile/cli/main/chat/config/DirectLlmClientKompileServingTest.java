package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class DirectLlmClientKompileServingTest {

    private final ObjectMapper mapper = JsonUtils.standardMapper();

    @Test
    void usesCanonicalServingChatEndpointAndParsesToolCalls()
            throws Exception {
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            try {
                captured.set(mapper.readTree(exchange.getRequestBody()));
                byte[] response = """
                        {"rawText":"<tool_call>read</tool_call>",
                         "content":"Checking the file.",
                         "toolCalls":[{"id":"call_1","name":"read",
                           "arguments":{"path":"README.md"}}],
                         "parseErrors":[],"finishReason":"completed","totalTimeMs":3}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add(
                        "Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();

        try {
            ChatConfig config = preparedConfig(server);
            DirectLlmClient client = new DirectLlmClient(config, mapper);
            StringBuilder streamed = new StringBuilder();
            client.setOutputConsumer(streamed::append);

            ArrayNode toolDefs = mapper.createArrayNode();
            ObjectNode tool = toolDefs.addObject();
            tool.put("name", "read");
            tool.put("description", "Read a file");
            tool.putObject("inputSchema")
                    .put("type", "object")
                    .putObject("properties")
                    .putObject("path")
                    .put("type", "string");

            DirectLlmClient.StreamResult result =
                    client.streamChat(
                            "Open README", "You are helpful", toolDefs, null);

            assertEquals("Checking the file.", result.text);
            assertEquals("Checking the file.", streamed.toString());
            assertEquals(1, result.toolCalls.size());
            assertEquals("read", result.toolCalls.get(0).name);
            assertEquals("README.md",
                    result.toolCalls.get(0).arguments.path("path").asText());

            JsonNode request = captured.get();
            JsonNode structured = request.path("request");
            assertEquals("system",
                    structured.path("messages").path(0).path("role").asText());
            assertEquals("Open README",
                    structured.path("messages").path(1).path("content").asText());
            assertEquals("read",
                    structured.path("tools").path(0).path("name").asText());
            assertEquals("object", structured.path("tools").path(0)
                    .path("parameters").path("type").asText());
            assertEquals("AUTO", structured.path("toolChoice").asText());
            assertEquals("STANDARD",
                    structured.path("toolDefinitionFormat").asText());
            assertEquals("NATIVE",
                    structured.path("toolCallFormat").asText());
            assertEquals(1024, request.path("maxTokens").asInt());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void recordsPromptAndCompletionTokenUsageFromServingChatResponse() throws Exception {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            try {
                byte[] response = """
                        {"rawText":"hi","content":"hi","toolCalls":[],"parseErrors":[],
                         "finishReason":"completed","totalTimeMs":12,
                         "promptTokens":120,"completionTokens":35,"totalTokens":155}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            DirectLlmClient client = new DirectLlmClient(preparedConfig(server), mapper);
            client.setOutputConsumer(ignored -> { });
            DirectLlmClient.StreamResult result = client.streamChat("hello", null, null, null);
            assertEquals("hi", result.text);
            assertEquals(120L, result.inputTokens);
            assertEquals(35L, result.outputTokens);
            assertEquals(120L, result.lastRequestInputTokens);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsTheChosenThinkingLevelAsTheModelsOwnTemplateArguments(@TempDir Path modelDir)
            throws Exception {
        Files.writeString(modelDir.resolve("chat_template.jinja"),
                "{%- if enable_thinking is defined and enable_thinking is false %}<think></think>{%- endif %}");
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            try {
                requests.add(mapper.readTree(exchange.getRequestBody()));
                byte[] response = "{\"rawText\":\"ok\",\"content\":\"ok\",\"toolCalls\":[],\"parseErrors\":[]}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();

        try {
            ChatConfig config = new ChatConfig("kompile-local", null,
                    modelDir.toAbsolutePath().toString(),
                    "http://127.0.0.1:" + server.getAddress().getPort());
            config.setThinking("disabled");
            new DirectLlmClient(config, mapper).streamChat("hello", null, null, null);
            config.setThinking(null);
            new DirectLlmClient(config, mapper).streamChat("hello", null, null, null);

            assertEquals(2, requests.size());
            JsonNode chosen = requests.get(0).path("request").path("templateArguments");
            assertTrue(chosen.path("enable_thinking").isBoolean());
            assertFalse(chosen.path("enable_thinking").asBoolean());
            assertTrue(requests.get(1).path("request").path("templateArguments").isMissingNode(),
                    "the model's own default sends no template arguments");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void surfacesServingHttpErrors() throws Exception {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            try {
                byte[] response = "{\"error\":\"synthetic serving failure\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();

        try {
            DirectLlmClient client =
                    new DirectLlmClient(preparedConfig(server), mapper);
            StringBuilder output = new StringBuilder();
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", null, null, null);

            assertTrue(result.text.contains("Kompile serving HTTP 503"));
            assertTrue(result.text.contains("synthetic serving failure"));
            assertEquals(result.text, output.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesToolResultWithoutDuplicatingItInHistory() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            try {
                requests.add(mapper.readTree(exchange.getRequestBody()));
                if (calls.getAndIncrement() == 0) {
                    byte[] body = "{\"error\":\"retry\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(503, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    byte[] body = "{\"content\":\"ok\",\"toolCalls\":[],"
                            .concat("\"finishReason\":\"completed\"}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();

        try {
            ProviderConnectivityPolicy policy = new ProviderConnectivityPolicy(
                    Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(1),
                    Duration.ofSeconds(1), 2, Duration.ofMillis(1), Duration.ofMillis(2));
            DirectLlmClient client = new DirectLlmClient(
                    preparedConfig(server), mapper, policy);
            client.setOutputConsumer(ignored -> { });
            List<ToolCallResultInput> toolResults = List.of(
                    new ToolCallResultInput(
                            "call_1", "read", "contents", false));

            DirectLlmClient.StreamResult result =
                    client.streamChat(null, null, null, toolResults);

            assertEquals("ok", result.text);
            assertEquals(2, requests.size());
            assertEquals(1, countRole(requests.get(0), "tool"));
            assertEquals(1, countRole(requests.get(1), "tool"),
                    "the retry must stage the pending result once, not replay + resubmit it");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void servingWireNeverRaisesAConfiguredSmallOutputCeiling() throws Exception {
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            try {
                captured.set(mapper.readTree(exchange.getRequestBody()));
                byte[] body = "{\"content\":\"ok\",\"toolCalls\":[],\"finishReason\":\"completed\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            for (int ceiling : new int[]{1, 128, 256, 512, 1_024}) {
                try (DirectLlmClient client = new DirectLlmClient(preparedConfig(server), mapper)) {
                    client.setContextWindowTokens(8_192);
                    client.setWireMaxOutputTokens(ceiling);
                    client.setOutputConsumer(ignored -> { });
                    assertEquals("ok", client.streamChat("describe the image", "system", null, null).text);
                    assertEquals(ceiling, captured.get().path("maxTokens").asInt());
                }
                assertEquals(ceiling, DirectLlmClient.wireMaxTokens(ceiling, 8_192, 8_192));
                assertEquals(ceiling, DirectLlmClient.wireMaxTokens(ceiling, 0, 100));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void estimateInputTokensSupportsKompileLocalRoute() {
        ChatConfig cfg = new ChatConfig(
                "kompile-local", null, "lfm2.5-1.2b-instruct", "http://127.0.0.1:41397");
        DirectLlmClient client = new DirectLlmClient(cfg, mapper);
        com.fasterxml.jackson.databind.node.ArrayNode toolDefs = mapper.createArrayNode();
        com.fasterxml.jackson.databind.node.ObjectNode tool = toolDefs.addObject();
        tool.put("name", "read");
        tool.put("description", "Read a file from disk");
        tool.putObject("inputSchema").put("type", "object");

        TokenCountResult estimate = client.estimateInputTokens(
                "hello world ".repeat(40),
                "You are a helpful coding assistant. ".repeat(20),
                toolDefs,
                null,
                null,
                List.of());

        assertTrue(estimate.supported(), "kompile-local must support input token estimation for Tier 1 pruning/compaction");
        assertTrue(estimate.inputTokens() > 200L, "expected non-trivial token estimate, got " + estimate.inputTokens());
    }

    private int countRole(JsonNode request, String role) {
        int count = 0;
        for (JsonNode message : request.path("request").path("messages")) {
            if (role.equals(message.path("role").asText())) count++;
        }
        return count;
    }

    private ChatConfig preparedConfig(HttpServer server) {
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        return new ChatConfig(
                "kompile-local", null, "Qwen2.5-0.5B-Instruct", baseUrl);
    }
}
