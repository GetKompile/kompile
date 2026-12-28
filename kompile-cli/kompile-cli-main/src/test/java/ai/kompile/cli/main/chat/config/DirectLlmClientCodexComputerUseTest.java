/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.chat.tools.ComputerTool;
import ai.kompile.cli.main.chat.tools.McpToolAnnotations;
import ai.kompile.cli.main.chat.tools.McpToolResultSerializer;
import ai.kompile.cli.main.chat.tools.PhoneTool;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DirectLlmClientCodexComputerUseTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FAKE_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

    private static AttachmentInput fakeScreenshot(String path) {
        return new AttachmentInput(path, "image/png", true, FAKE_PNG_B64, null);
    }

    @Test
    void computerAndPhoneToolsCarryDestructiveMcpAnnotationsAndSerializeMcpImages() {
        ComputerTool computer = new ComputerTool();
        PhoneTool phone = new PhoneTool();
        assertEquals(McpToolAnnotations.DESTRUCTIVE, computer.mcpAnnotations());
        assertEquals(McpToolAnnotations.DESTRUCTIVE, phone.mcpAnnotations());

        ToolResult shot = new ToolResult(
                "screenshot",
                "Captured 1280x800",
                Map.of(),
                false,
                List.of(new ToolResult.ImageContent("image/png", FAKE_PNG_B64, "screen.png", 1280, 800)));
        ObjectNode mcp = McpToolResultSerializer.toMcpCallResult(MAPPER, shot);
        JsonNode content = mcp.path("content");
        assertEquals(2, content.size());
        assertEquals("text", content.get(0).path("type").asText());
        assertEquals("image", content.get(1).path("type").asText());
        assertEquals("image/png", content.get(1).path("mimeType").asText());
        assertEquals(FAKE_PNG_B64, content.get(1).path("data").asText());
    }

    @Test
    void responsesAndChatImageBlocksIncludeHighOrOriginalDetail() {
        assertEquals("original", DirectLlmClient.responsesImageDetail("gpt-5.4", false));
        assertEquals("high", DirectLlmClient.responsesImageDetail("gpt-5.3-codex", true));
        assertEquals("high", DirectLlmClient.responsesImageDetail("gpt-5.4", true));
        assertEquals("high", DirectLlmClient.responsesImageDetail("gpt-4o", false));

        ChatConfig openaiCfg = new ChatConfig();
        openaiCfg.setProvider("openai");
        openaiCfg.setModel("gpt-5.4");
        DirectLlmClient responsesClient = new DirectLlmClient(openaiCfg, MAPPER);
        DirectLlmClient.ResponsesHistoryLinks links =
                new DirectLlmClient.ResponsesHistoryLinks(Set.of("call_1"), Set.of());
        List<ObjectNode> items = responsesClient.prepareResponsesToolResultItems(
                List.of(new ToolCallResultInput("call_1", "computer", "shot", false, List.of(fakeScreenshot("s.png")))),
                links);
        assertEquals("original", items.get(0).path("output").get(0).path("detail").asText());

        ChatConfig chatCfg = new ChatConfig();
        chatCfg.setProvider("gemini");
        chatCfg.setModel("gemini-2.5-pro");
        DirectLlmClient chatClient = new DirectLlmClient(chatCfg, MAPPER);
        ArrayNode messages = chatClient.buildOpenAiMessages(
                "Click submit", "sys", null, List.of(fakeScreenshot("u.png")));
        assertEquals("high", messages.get(1).path("content").get(0).path("image_url").path("detail").asText());
    }

    @Test
    void codexResponsesMultimodalFunctionOutputFallsBackToUserCarrierOnHttp400() throws Exception {
        AtomicInteger requests = new AtomicInteger(0);
        List<String> bodies = new CopyOnWriteArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/responses", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            int n = requests.incrementAndGet();

            if (n == 1) {
                // First turn: model asks to call computer screenshot
                String sse = "data: {\"type\":\"response.output_item.done\",\"output_index\":0,"
                        + "\"item\":{\"type\":\"function_call\",\"id\":\"fc_1\",\"call_id\":\"call_shot\",\"name\":\"computer\",\"arguments\":\"{\\\"action\\\":\\\"screenshot\\\"}\"}}\n\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{\"output\":[],\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}}\n\n";
                byte[] out = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, out.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
                return;
            }
            if (n == 2) {
                // Simulate backend rejecting array-shaped function_call_output with HTTP 400
                byte[] err = "{\"error\":{\"message\":\"function_call_output.output must be a string\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, err.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
                return;
            }
            // Retry (n == 3): expect string output + follow-up user carrier with input_image
            String sse = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"I see the screen.\"}\n\n"
                    + "data: {\"type\":\"response.completed\",\"response\":{\"output\":[],\"usage\":{\"input_tokens\":20,\"output_tokens\":8}}}\n\n";
            byte[] out = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        server.start();

        try {
            ChatConfig cfg = new ChatConfig();
            cfg.setProvider("openai");
            cfg.setModel("gpt-5.3-codex");
            cfg.setApiKey("sk-test-codex-fallback");
            cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());

            DirectLlmClient client = new DirectLlmClient(cfg, MAPPER);
            ArrayNode tools = MAPPER.createArrayNode();
            tools.addObject().put("name", "computer").put("description", "Desktop computer")
                    .putObject("inputSchema").put("type", "object");

            DirectLlmClient.StreamResult first = client.streamChat("Take screenshot", "sys", tools, null, null, List.of());
            assertFalse(first.failed, first.failureMessage);
            assertEquals(1, first.toolCalls.size());
            assertEquals("call_shot", first.toolCalls.get(0).id);

            ToolCallResultInput shotRes = new ToolCallResultInput(
                    "call_shot", "computer", "Captured 1280x800", false, List.of(fakeScreenshot("s1.png")));
            DirectLlmClient.StreamResult second = client.streamChat(null, "sys", tools, List.of(shotRes), null, List.of());
            assertFalse(second.failed, second.failureMessage);
            assertEquals("I see the screen.", second.text);
            assertEquals(3, bodies.size(), "Expected initial + 400 + automatic fallback retry");

            // Request #2 sent array-shaped function_call_output; Request #3 fell back to string + user carrier
            JsonNode req2 = MAPPER.readTree(bodies.get(1));
            JsonNode req3 = MAPPER.readTree(bodies.get(2));
            boolean req2HadArrayOutput = false;
            for (JsonNode item : req2.path("input")) {
                if ("function_call_output".equals(item.path("type").asText()) && item.path("output").isArray()) {
                    req2HadArrayOutput = true;
                }
            }
            assertTrue(req2HadArrayOutput, "First attempt should send multimodal function_call_output array");

            boolean req3HadStringOutput = false;
            boolean req3HadCarrier = false;
            for (JsonNode item : req3.path("input")) {
                if ("function_call_output".equals(item.path("type").asText()) && item.path("output").isTextual()) {
                    req3HadStringOutput = true;
                }
                if ("user".equals(item.path("role").asText())
                        && item.path("content").isArray()
                        && item.path("content").size() >= 2
                        && "input_image".equals(item.path("content").get(1).path("type").asText())) {
                    req3HadCarrier = true;
                }
            }
            assertTrue(req3HadStringOutput, "Fallback retry must send string function_call_output");
            assertTrue(req3HadCarrier, "Fallback retry must carry screenshot in follow-up user input_image block");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void nativeOpenAiComputerCallRoundTripAndSafetyCheckAcknowledgement() throws Exception {
        AtomicInteger requests = new AtomicInteger(0);
        List<String> bodies = new CopyOnWriteArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/responses", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            int n = requests.incrementAndGet();

            String sse;
            if (n == 1) {
                // Emit native computer_call with batched GPT-5.4 actions + pending_safety_checks
                sse = "data: {\"type\":\"response.output_item.done\",\"output_index\":0,"
                        + "\"item\":{\"type\":\"computer_call\",\"id\":\"cu_1\",\"call_id\":\"call_cu_1\","
                        + "\"actions\":[{\"type\":\"click\",\"x\":420,\"y\":310,\"button\":\"left\"},"
                        + "{\"type\":\"type\",\"text\":\"hello\"}],"
                        + "\"pending_safety_checks\":[{\"id\":\"chk_1\",\"code\":\"malicious_instructions\",\"message\":\"verify\"}]}}\n\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{\"output\":[],\"usage\":{\"input_tokens\":15,\"output_tokens\":6}}}\n\n";
            } else {
                sse = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"Clicked and typed.\"}\n\n"
                        + "data: {\"type\":\"response.completed\",\"response\":{\"output\":[],\"usage\":{\"input_tokens\":25,\"output_tokens\":5}}}\n\n";
            }
            byte[] out = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        server.start();

        String prevProp = System.getProperty("kompile.openai.nativeComputerTool");
        try {
            System.setProperty("kompile.openai.nativeComputerTool", "true");
            ChatConfig cfg = new ChatConfig();
            cfg.setProvider("openai");
            cfg.setModel("gpt-5.4");
            cfg.setApiKey("sk-test-native-cua");
            cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());

            DirectLlmClient client = new DirectLlmClient(cfg, MAPPER);
            ArrayNode tools = MAPPER.createArrayNode();
            tools.addObject().put("name", "computer").put("description", "Desktop computer")
                    .putObject("inputSchema").put("type", "object");

            // Also verify legacy computer-use-preview tool conversion
            ArrayNode previewTools = client.convertToolDefsToResponses(tools, false, "computer-use-preview");
            assertEquals("computer_use_preview", previewTools.get(0).path("type").asText());
            assertEquals("linux", previewTools.get(0).path("environment").asText());

            DirectLlmClient.StreamResult first = client.streamChat("Open app and type hello", "sys", tools, null, null, List.of());
            assertFalse(first.failed, first.failureMessage);
            assertEquals(1, first.toolCalls.size());
            ToolCallOutput call = first.toolCalls.get(0);
            assertEquals("call_cu_1", call.id);
            assertEquals("computer", call.name);
            assertEquals("batch", call.arguments.path("action").asText());
            assertEquals(2, call.arguments.path("actions").size());
            assertEquals("click", call.arguments.path("actions").get(0).path("action").asText());
            assertEquals(420, call.arguments.path("actions").get(0).path("x").asInt());
            assertEquals("type", call.arguments.path("actions").get(1).path("action").asText());
            assertEquals("hello", call.arguments.path("actions").get(1).path("text").asText());

            // Verify request #1 declared native {"type":"computer"} tool
            JsonNode req1 = MAPPER.readTree(bodies.get(0));
            assertEquals("computer", req1.path("tools").get(0).path("type").asText());

            // Send screenshot back -> must emit computer_call_output with computer_screenshot + acknowledged_safety_checks
            ToolCallResultInput res = new ToolCallResultInput(
                    "call_cu_1", "computer", "Batch ok", false, List.of(fakeScreenshot("after.png")));
            DirectLlmClient.StreamResult second = client.streamChat(null, "sys", tools, List.of(res), null, List.of());
            assertFalse(second.failed, second.failureMessage);
            assertEquals("Clicked and typed.", second.text);

            JsonNode req2 = MAPPER.readTree(bodies.get(1));
            JsonNode computerOut = null;
            for (JsonNode item : req2.path("input")) {
                if ("computer_call_output".equals(item.path("type").asText())) {
                    computerOut = item;
                }
            }
            assertNotNull(computerOut, "Expected computer_call_output in " + req2);
            assertEquals("call_cu_1", computerOut.path("call_id").asText());
            assertEquals("computer_screenshot", computerOut.path("output").path("type").asText());
            assertTrue(computerOut.path("output").path("image_url").asText().startsWith("data:image/png;base64,"));
            assertEquals(1, computerOut.path("acknowledged_safety_checks").size());
            assertEquals("chk_1", computerOut.path("acknowledged_safety_checks").get(0).path("id").asText());

            // Verify pruneToolImages trims older computer_call_output screenshots cleanly
            ArrayNode hist = MAPPER.createArrayNode();
            for (int i = 0; i < 3; i++) {
                ObjectNode cco = hist.addObject();
                cco.put("type", "computer_call_output").put("call_id", "c" + i);
                cco.putObject("output").put("type", "computer_screenshot").put("image_url", "data:image/png;base64," + FAKE_PNG_B64);
            }
            ArrayNode pruned = DirectLlmClient.pruneToolImages(hist, 1);
            assertEquals("input_text", pruned.get(0).path("output").path("type").asText());
            assertEquals("input_text", pruned.get(1).path("output").path("type").asText());
            assertEquals("computer_screenshot", pruned.get(2).path("output").path("type").asText());
        } finally {
            if (prevProp == null) System.clearProperty("kompile.openai.nativeComputerTool");
            else System.setProperty("kompile.openai.nativeComputerTool", prevProp);
            server.stop(0);
        }
    }

    @Test
    void geminiCodeAssistMergesFunctionResponseAndInlineDataScreenshotInOneUserTurn() {
        ChatConfig cfg = new ChatConfig();
        cfg.setProvider("gemini");
        cfg.setModel("gemini-2.5-pro");
        DirectLlmClient client = new DirectLlmClient(cfg, MAPPER);

        ToolCallResultInput shotRes = new ToolCallResultInput(
                "call_g1", "computer", "Captured 1280x800", false, List.of(fakeScreenshot("gem.png")));
        ArrayNode openAiMsgs = client.buildOpenAiMessages(null, "sys", List.of(shotRes), List.of());
        // Insert the preceding assistant tool_call turn just like a real multi-turn conversation
        ObjectNode assistantTurn = MAPPER.createObjectNode().put("role", "assistant");
        ObjectNode tc = assistantTurn.putArray("tool_calls").addObject();
        tc.put("id", "call_g1").put("type", "function");
        tc.putObject("function").put("name", "computer").put("arguments", "{\"action\":\"screenshot\"}");
        ArrayNode fullMsgs = MAPPER.createArrayNode();
        fullMsgs.add(openAiMsgs.get(0)); // system
        fullMsgs.add(assistantTurn);
        for (int i = 1; i < openAiMsgs.size(); i++) {
            fullMsgs.add(openAiMsgs.get(i));
        }

        CodeAssistClient codeAssist = new CodeAssistClient(MAPPER, null);
        StringBuilder sysBuf = new StringBuilder();
        ArrayNode geminiContents = codeAssist.contents(fullMsgs, Map.of(), sysBuf);

        assertEquals("sys", sysBuf.toString());
        assertEquals(2, geminiContents.size(), "Expected model(functionCall) + merged user(functionResponse + inlineData)");
        JsonNode userTurn = geminiContents.get(1);
        assertEquals("user", userTurn.path("role").asText());
        JsonNode parts = userTurn.path("parts");
        assertTrue(parts.size() >= 3, "Expected functionResponse + carrier text + inlineData parts, got: " + parts);
        assertEquals("computer", parts.get(0).path("functionResponse").path("name").asText());
        boolean hasInlinePng = false;
        for (JsonNode part : parts) {
            if ("image/png".equals(part.path("inlineData").path("mimeType").asText())
                    && FAKE_PNG_B64.equals(part.path("inlineData").path("data").asText())) {
                hasInlinePng = true;
            }
        }
        assertTrue(hasInlinePng, "Expected Gemini inlineData PNG screenshot in parts: " + parts);
    }
}
