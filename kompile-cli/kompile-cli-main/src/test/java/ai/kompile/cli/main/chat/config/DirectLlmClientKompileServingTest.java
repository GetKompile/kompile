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
            assertEquals("MODEL",
                    structured.path("toolCallFormat").asText());
            assertEquals(8192, request.path("maxTokens").asInt());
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
    void streamsSseDeltasLiveWithoutDoublePrintingAndSuppressesRawToolCalls() throws Exception {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat/stream", exchange -> {
            try {
                String sse = "event: delta\ndata: {\"text\":\"<thi\"}\n\n"
                        + "event: delta\ndata: {\"text\":\"nk>plan</think>Answer \"}\n\n"
                        + "event: delta\ndata: {\"text\":\"42\"}\n\n"
                        + "event: done\ndata: {\"rawText\":\"<think>plan</think>Answer 42\","
                        + "\"content\":\"Answer 42\",\"reasoningContent\":\"plan\","
                        + "\"toolCalls\":[],\"parseErrors\":[],"
                        + "\"finishReason\":\"completed\",\"promptTokens\":20,\"completionTokens\":7,\"totalTokens\":27}\n\n";
                byte[] resp = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            DirectLlmClient client = new DirectLlmClient(preparedConfig(server), mapper);
            StringBuilder thinking = new StringBuilder();
            StringBuilder content = new StringBuilder();
            client.setThinkingConsumer(thinking::append);
            client.setOutputConsumer(content::append);

            DirectLlmClient.StreamResult result = client.streamChat("question", null, null, null);
            assertEquals("Answer 42", result.text);
            assertEquals("plan", thinking.toString(), "thinking must stream once without duplication");
            assertEquals("Answer 42", content.toString(), "content must stream once without duplication");
            assertEquals(20L, result.inputTokens);
            assertEquals(7L, result.outputTokens);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fallsBackToBlockingChatWhenStreamEndpointReturns404() throws Exception {
        AtomicInteger streamHits = new AtomicInteger();
        AtomicInteger chatHits = new AtomicInteger();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat/stream", exchange -> {
            streamHits.incrementAndGet();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.createContext("/api/llm/chat", exchange -> {
            chatHits.incrementAndGet();
            byte[] resp = "{\"rawText\":\"fallback ok\",\"content\":\"fallback ok\",\"toolCalls\":[],\"finishReason\":\"completed\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            DirectLlmClient client = new DirectLlmClient(preparedConfig(server), mapper);
            StringBuilder out = new StringBuilder();
            client.setOutputConsumer(out::append);

            DirectLlmClient.StreamResult result = client.streamChat("hi", null, null, null);
            assertEquals("fallback ok", result.text);
            assertEquals("fallback ok", out.toString());
            assertEquals(1, streamHits.get());
            assertEquals(1, chatHits.get());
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

    @Test
    void streamsMuseGlimmerRecipientBlocksCleanlyAcrossArbitraryTokenSplits() {
        String raw = " to=self<|message|>Need recall first alone.<|eom|>"
                + "<|start|>assistant to=commentary<|message|>Memory recall first, then I'll survey dis<|eom|>"
                + "<|start|>assistant to=memory<|message|><atem:function_calls>\n"
                + "<atem:invoke name=\"memory\"><atem:parameter name=\"action\">recall</atem:parameter></atem:invoke>\n"
                + "</atem:function_calls><|eom|>"
                + "<|start|>assistant to=user<|message|>Final answer.<|eot|>";

        // Feed one character at a time to stress every partial prefix holdback.
        StringBuilder thinking = new StringBuilder();
        StringBuilder content = new StringBuilder();
        DirectLlmClient.LocalIncrementalStreamSink sink =
                new DirectLlmClient.LocalIncrementalStreamSink(thinking::append, content::append, () -> false);
        for (int i = 0; i < raw.length(); i++) {
            sink.accept(raw.substring(i, i + 1));
        }
        sink.flushTail();

        assertEquals("Need recall first alone.", thinking.toString());
        assertEquals("Memory recall first, then I'll survey dis\n\nFinal answer.", content.toString());
        assertFalse(content.toString().contains("<|message|>"));
        assertFalse(content.toString().contains("<|eom|>"));
        assertFalse(content.toString().contains("<|start|>"));
        assertFalse(content.toString().contains("<atem:function_calls>"));
    }

    @Test
    void doesNotSwallowPlainProseStartingWithToInStreamSink() {
        String plain = "today is sunny and to=123 is an equation.";
        StringBuilder thinking = new StringBuilder();
        StringBuilder content = new StringBuilder();
        DirectLlmClient.LocalIncrementalStreamSink sink =
                new DirectLlmClient.LocalIncrementalStreamSink(thinking::append, content::append, () -> false);
        for (int i = 0; i < plain.length(); i++) {
            sink.accept(plain.substring(i, i + 1));
        }
        sink.flushTail();

        assertEquals("", thinking.toString());
        assertEquals(plain, content.toString());
    }

    @Test
    void streamsMuseGlimmerAssistantLeadingHeaderAndBareEqualsLeadingHeaderIntoThinking() {
        String rawAssistant = "assistant to=self<|message|>Thinking live without start token.<|eom|>"
                + "assistant to=user<|message|>Visible answer.<|eot|>";
        StringBuilder thinking1 = new StringBuilder();
        StringBuilder content1 = new StringBuilder();
        DirectLlmClient.LocalIncrementalStreamSink sink1 =
                new DirectLlmClient.LocalIncrementalStreamSink(thinking1::append, content1::append, () -> false);
        for (int i = 0; i < rawAssistant.length(); i++) {
            sink1.accept(rawAssistant.substring(i, i + 1));
        }
        sink1.flushTail();
        assertEquals("Thinking live without start token.", thinking1.toString());
        assertEquals("Visible answer.", content1.toString());

        String rawBareEq = "=self<|message|>Prompt ended after assistant to.<|eom|>"
                + "<|start|>assistant to=user<|message|>Done.<|eot|>";
        StringBuilder thinking2 = new StringBuilder();
        StringBuilder content2 = new StringBuilder();
        DirectLlmClient.LocalIncrementalStreamSink sink2 =
                new DirectLlmClient.LocalIncrementalStreamSink(thinking2::append, content2::append, () -> false);
        for (int i = 0; i < rawBareEq.length(); i++) {
            sink2.accept(rawBareEq.substring(i, i + 1));
        }
        sink2.flushTail();
        assertEquals("Prompt ended after assistant to.", thinking2.toString());
        assertEquals("Done.", content2.toString());

        // Plain English starting with "assistant " must not be swallowed.
        String plainAssistant = "assistant tools are ready to help.";
        StringBuilder thinking3 = new StringBuilder();
        StringBuilder content3 = new StringBuilder();
        DirectLlmClient.LocalIncrementalStreamSink sink3 =
                new DirectLlmClient.LocalIncrementalStreamSink(thinking3::append, content3::append, () -> false);
        for (int i = 0; i < plainAssistant.length(); i++) {
            sink3.accept(plainAssistant.substring(i, i + 1));
        }
        sink3.flushTail();
        assertEquals("", thinking3.toString());
        assertEquals(plainAssistant, content3.toString());
    }

    @Test
    void replaysMuseAssistantHistoryCleanlyAndIncludesToolNameAndCallId() throws Exception {
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            try {
                requests.add(mapper.readTree(exchange.getRequestBody()));
                String responseJson = requests.size() == 1
                        ? "{\"rawText\":\"to=self<|message|>Plan<|eom|><|start|>assistant to=commentary<|message|>Reading.<|eom|><|start|>assistant to=read<|message|><atem:function_calls><atem:invoke name=\\\"read\\\"><atem:parameter name=\\\"path\\\">README.md</atem:parameter></atem:invoke></atem:function_calls><|eot|>\","
                          + "\"content\":\"Reading.\",\"reasoningContent\":\"Plan\","
                          + "\"toolCalls\":[{\"id\":\"call_0\",\"name\":\"read\",\"arguments\":{\"path\":\"README.md\"}}],"
                          + "\"parseErrors\":[],\"finishReason\":\"completed\"}"
                        : "{\"rawText\":\"to=user<|message|>Done.<|eot|>\",\"content\":\"Done.\",\"reasoningContent\":\"\",\"toolCalls\":[],\"parseErrors\":[],\"finishReason\":\"completed\"}";
                byte[] resp = responseJson.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            DirectLlmClient client = new DirectLlmClient(preparedConfig(server), mapper);
            client.setOutputConsumer(ignored -> { });
            client.setThinkingConsumer(ignored -> { });

            DirectLlmClient.StreamResult first = client.streamChat("Open README", null, null, null);
            assertEquals("Reading.", first.text);
            assertEquals(1, first.toolCalls.size());

            ToolCallResultInput toolRes = new ToolCallResultInput("call_0", "read", "file contents", false);

            DirectLlmClient.StreamResult second = client.streamChat(null, null, null, List.of(toolRes));
            assertEquals("Done.", second.text);
            assertEquals(2, requests.size());

            JsonNode msgs = requests.get(1).path("request").path("messages");
            JsonNode assistantMsg = msgs.get(1);
            assertEquals("assistant", assistantMsg.path("role").asText());
            assertEquals("Reading.", assistantMsg.path("content").asText());
            assertEquals("Plan", assistantMsg.path("reasoningContent").asText());
            assertEquals("read", assistantMsg.path("toolCalls").get(0).path("name").asText());

            JsonNode toolMsg = msgs.get(2);
            assertEquals("tool", toolMsg.path("role").asText());
            assertEquals("call_0", toolMsg.path("toolCallId").asText());
            assertEquals("read", toolMsg.path("name").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stripsGemma4ChannelThoughtAndToolCallMarkersDuringIncrementalStreaming() {
        // 1. Empty Gemma-4 thought channel followed by answer prose (the exact stray-tag bug)
        String emptyThought = "<|channel>thought\n<channel|>Test received — harness and memory recall are working.";
        StringBuilder thinking1 = new StringBuilder();
        StringBuilder content1 = new StringBuilder();
        DirectLlmClient.LocalIncrementalStreamSink sink1 =
                new DirectLlmClient.LocalIncrementalStreamSink(thinking1::append, content1::append, () -> false);
        for (int i = 0; i < emptyThought.length(); i++) {
            sink1.accept(emptyThought.substring(i, i + 1));
        }
        sink1.flushTail();
        assertEquals("", thinking1.toString());
        assertFalse(sink1.emittedThinking());
        assertEquals("Test received — harness and memory recall are working.", content1.toString());

        // 2. Non-empty Gemma-4 thought channel routed to thinkingOut, answer to contentOut
        String withThought = "<|channel>thought\nChecking status first.\n<channel|>All systems nominal.";
        StringBuilder thinking2 = new StringBuilder();
        StringBuilder content2 = new StringBuilder();
        DirectLlmClient.LocalIncrementalStreamSink sink2 =
                new DirectLlmClient.LocalIncrementalStreamSink(thinking2::append, content2::append, () -> false);
        for (int i = 0; i < withThought.length(); i++) {
            sink2.accept(withThought.substring(i, i + 1));
        }
        sink2.flushTail();
        assertEquals("Checking status first.\n", thinking2.toString());
        assertEquals("All systems nominal.", content2.toString());

        // 3. Gemma-4 native <|tool_call> block suppressed from visible content
        String toolTurn = "<|channel>thought\nNeed memory.<channel|><|tool_call>call:memory{action:<|\"|>recall<|\"|>}<tool_call|>";
        StringBuilder thinking3 = new StringBuilder();
        StringBuilder content3 = new StringBuilder();
        DirectLlmClient.LocalIncrementalStreamSink sink3 =
                new DirectLlmClient.LocalIncrementalStreamSink(thinking3::append, content3::append, () -> false);
        for (int i = 0; i < toolTurn.length(); i++) {
            sink3.accept(toolTurn.substring(i, i + 1));
        }
        sink3.flushTail();
        assertEquals("Need memory.", thinking3.toString());
        assertEquals("", content3.toString());

        // 4. Text-echoed "[Tool call ...]" mid-line (e.g. from older compacted transcripts)
        // must be suppressed live across arbitrary chunk boundaries so it never leaks to the user.
        String echoedTool = "<|channel>thought\nNeed memory.<channel|>"
                + "Recalling relevant context before confirming."
                + "[Tool call memory call_0] {\"action\":\"recall\",\"query\":\"disk space cleanup plan approval\",\"top_k\":5}";
        StringBuilder thinking4 = new StringBuilder();
        StringBuilder content4 = new StringBuilder();
        DirectLlmClient.LocalIncrementalStreamSink sink4 =
                new DirectLlmClient.LocalIncrementalStreamSink(thinking4::append, content4::append, () -> false);
        for (int i = 0; i < echoedTool.length(); i++) {
            sink4.accept(echoedTool.substring(i, i + 1));
        }
        sink4.flushTail();
        assertEquals("Need memory.", thinking4.toString());
        assertEquals("Recalling relevant context before confirming.", content4.toString());
        assertFalse(content4.toString().contains("[Tool call"));
    }

    @Test
    void streamsThoughtTagBlocksCleanlyAcrossSingleCharacterChunks() {
        String raw = "<thought>Step 1: analyze prompt.\nStep 2: verify.</thought>Short final answer.";
        StringBuilder thinking = new StringBuilder();
        StringBuilder content = new StringBuilder();
        DirectLlmClient.LocalIncrementalStreamSink sink =
                new DirectLlmClient.LocalIncrementalStreamSink(thinking::append, content::append, () -> false);
        for (int i = 0; i < raw.length(); i++) {
            sink.accept(raw.substring(i, i + 1));
        }
        sink.flushTail();
        assertEquals("Step 1: analyze prompt.\nStep 2: verify.", thinking.toString());
        assertEquals("Short final answer.", content.toString());
        assertTrue(sink.emittedThinking());
        assertTrue(sink.emittedContent());
    }

    @Test
    void classifiesHttp200ContextLengthExceededAsContextOverflow() throws Exception {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                byte[] resp = """
                        {"rawText":"","content":"","reasoningContent":"","toolCalls":[],
                         "parseErrors":["context_length_exceeded: input prompt (5200 tokens) exceeds local model active context length (4096 tokens)."],
                         "finishReason":"error: context_length_exceeded: input prompt (5200 tokens) exceeds local model active context length (4096 tokens).",
                         "errorKind":"CONTEXT_LENGTH_EXCEEDED","promptTokens":5200,"maxContextLength":4096}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            DirectLlmClient client = new DirectLlmClient(preparedConfig(server), mapper);
            client.setOutputConsumer(ignored -> { });
            DirectLlmClient.StreamResult res = client.streamChat("huge message", null, null, null);
            assertTrue(res.failed);
            assertEquals(FailureKind.CONTEXT_OVERFLOW, res.failureKind);
            assertTrue(res.isContextOverflow());
            assertTrue(res.canRetryAfterContextOverflow());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void autoContinuesOnLengthCutoffAndMergesMultiTurnOutputsIntoOne() throws Exception {
        List<JsonNode> requests = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            try {
                requests.add(mapper.readTree(exchange.getRequestBody()));
                int call = calls.incrementAndGet();
                String json = switch (call) {
                    case 1 -> """
                            {"rawText":"Part one of the long answer",
                             "content":"Part one of the long answer",
                             "reasoningContent":"","toolCalls":[],"parseErrors":[],
                             "finishReason":"length","promptTokens":120,"completionTokens":64}
                            """;
                    case 2 -> """
                            {"rawText":"long answer continues seamlessly here.",
                             "content":"long answer continues seamlessly here.",
                             "reasoningContent":"","toolCalls":[],"parseErrors":[],
                             "finishReason":"completed","promptTokens":190,"completionTokens":40}
                            """;
                    default -> """
                            {"rawText":"Follow up ok.",
                             "content":"Follow up ok.",
                             "reasoningContent":"","toolCalls":[],"parseErrors":[],
                             "finishReason":"completed","promptTokens":240,"completionTokens":10}
                            """;
                };
                byte[] resp = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            DirectLlmClient client = new DirectLlmClient(preparedConfig(server), mapper);
            client.setContextWindowTokens(4096);
            StringBuilder streamed = new StringBuilder();
            client.setOutputConsumer(streamed::append);

            DirectLlmClient.StreamResult res = client.streamChat("Write a long answer", null, null, null);
            assertFalse(res.failed);
            assertFalse(res.hasMoreOutput());
            assertEquals("Part one of the long answer continues seamlessly here.", res.text);
            assertEquals("Part one of the long answer continues seamlessly here.", streamed.toString());
            assertEquals(104, res.outputTokens);
            assertEquals(190, res.contextInputTokens());
            assertEquals(2, requests.size());

            // Next user turn should see ONE merged assistant message in history.
            DirectLlmClient.StreamResult next = client.streamChat("Thanks", null, null, null);
            assertFalse(next.failed);
            assertEquals(3, requests.size());
            JsonNode thirdMsgs = requests.get(2).path("request").path("messages");
            assertEquals(1, countRole(requests.get(2), "assistant"));
            assertEquals("Part one of the long answer continues seamlessly here.",
                    thirdMsgs.get(1).path("content").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void setsHasMoreOutputWhenLocalLengthContinuationsAreExhausted() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                int n = calls.incrementAndGet();
                String json = "{\"rawText\":\" chunk" + n + "\",\"content\":\" chunk" + n
                        + "\",\"reasoningContent\":\"\",\"toolCalls\":[],\"parseErrors\":[],"
                        + "\"finishReason\":\"length\",\"promptTokens\":100,\"completionTokens\":32}";
                byte[] resp = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            DirectLlmClient client = new DirectLlmClient(preparedConfig(server), mapper);
            client.setContextWindowTokens(8192);
            client.setOutputConsumer(ignored -> { });
            DirectLlmClient.StreamResult res = client.streamChat("Keep writing", null, null, null);
            assertFalse(res.failed, "exhausted continuations should preserve partial merged output");
            assertTrue(res.hasMoreOutput());
            assertEquals(5, calls.get());
            assertEquals(" chunk1 chunk2 chunk3 chunk4 chunk5", res.text);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mergeContinuationSegmentStripsDoneAndDeduplicatesOverlap() {
        assertEquals("", DirectLlmClient.mergeContinuationSegment("Already complete.", "DONE"));
        assertEquals("", DirectLlmClient.mergeContinuationSegment("Already complete.", "  done. "));
        assertEquals(" world!", DirectLlmClient.mergeContinuationSegment("Hello brave", "brave world!"));
        assertEquals(" continues cleanly.",
                DirectLlmClient.mergeContinuationSegment("The first half ends here", "ends here continues cleanly."));
        assertEquals("First paragraph.\n\nSecond paragraph.",
                DirectLlmClient.mergeMultiTurnOutputs("First paragraph.", "Second paragraph."));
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
