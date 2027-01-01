/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.staging.web;

import ai.kompile.cli.common.routing.ServiceEndpointsConfigManager;
import ai.kompile.staging.execution.ChatTemplateService;
import ai.kompile.staging.execution.LlmExecutionService;
import ai.kompile.staging.web.dto.openai.OpenAiChatCompletionRequest;
import ai.kompile.staging.web.dto.openai.OpenAiMessage;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiCompatControllerTest {

    private final OpenAiCompatController controller = new OpenAiCompatController(
            null, new ChatTemplateService(), null);

    @Test
    void formatsManagedServingPromptWithAssistantGenerationMarker() {
        String prompt = controller.formatMessagesForServing(List.of(
                OpenAiMessage.builder().role("system").content("Be concise").build(),
                OpenAiMessage.builder().role("user").content("Reply with one word: connected").build()));

        assertEquals("<|im_start|>system\nBe concise<|im_end|>\n"
                + "<|im_start|>user\nReply with one word: connected<|im_end|>\n"
                + "<|im_start|>assistant\n", prompt);
    }

    @Test
    void rejectsManagedServingPromptWithoutTextMessages() {
        assertThrows(IllegalArgumentException.class,
                () -> controller.formatMessagesForServing(List.of(
                        OpenAiMessage.builder().role("user").content(" ").build())));
    }

    @Test
    void mapsOpenAiThinkingFieldsToTemplateArguments() {
        OpenAiCompatController.ServingStatus status = new OpenAiCompatController.ServingStatus(
                true, "qwen3-8b", 32768, false,
                List.of("enabled", "disabled"), Map.of(), "enabled", "enable_thinking", "reasoning_effort");

        OpenAiChatCompletionRequest toggleReq = OpenAiChatCompletionRequest.builder()
                .enableThinking(false)
                .build();
        assertEquals(Map.of("enable_thinking", false),
                OpenAiCompatController.resolveTemplateArguments(toggleReq, status));

        OpenAiChatCompletionRequest effortReq = OpenAiChatCompletionRequest.builder()
                .reasoningEffort("high")
                .build();
        assertEquals(Map.of("enable_thinking", true, "reasoning_effort", "high"),
                OpenAiCompatController.resolveTemplateArguments(effortReq, status));

        OpenAiChatCompletionRequest kwargsReq = OpenAiChatCompletionRequest.builder()
                .chatTemplateKwargs(Map.of("enable_thinking", true))
                .build();
        assertEquals(Map.of("enable_thinking", true),
                OpenAiCompatController.resolveTemplateArguments(kwargsReq, status));
    }

    @Test
    void mapsUppercaseMaxTokensAndToolCallsFinishReasons() {
        assertEquals("length", OpenAiCompatController.mapFinishReason("MAX_TOKENS"));
        assertEquals("length", OpenAiCompatController.mapFinishReason("length"));
        assertEquals("tool_calls", OpenAiCompatController.mapFinishReason("tool_calls"));
        assertEquals("stop", OpenAiCompatController.mapFinishReason("EOS"));
        assertEquals("stop", OpenAiCompatController.mapFinishReason("completed"));
    }

    @Test
    void convertsOpenAiToolsAndToolChoiceForServing() {
        List<Map<String, Object>> tools = List.of(Map.of(
                "type", "function",
                "function", Map.of(
                        "name", "read_file",
                        "description", "Read a file",
                        "parameters", Map.of("type", "object"))));
        List<Map<String, Object>> converted = OpenAiCompatController.convertOpenAiToolsForServing(tools);
        assertEquals(1, converted.size());
        assertEquals("read_file", converted.get(0).get("name"));
        assertEquals("Read a file", converted.get(0).get("description"));
        assertEquals("AUTO", OpenAiCompatController.resolveServingToolChoice(null, true));
        assertEquals("NONE", OpenAiCompatController.resolveServingToolChoice("none", true));
        assertEquals("REQUIRED", OpenAiCompatController.resolveServingToolChoice("required", true));
        assertEquals("NONE", OpenAiCompatController.resolveServingToolChoice("auto", false));
    }

    @Test
    void buildServingChatPayloadForwardsSamplingOverridesAndStops() {
        OpenAiCompatController.ServingStatus status = new OpenAiCompatController.ServingStatus(
                true, "qwen3-8b", 32768, false,
                List.of(), Map.of(), "", "enable_thinking", "reasoning_effort");
        OpenAiChatCompletionRequest req = OpenAiChatCompletionRequest.builder()
                .messages(List.of(OpenAiMessage.builder().role("user").content("hi").build()))
                .maxTokens(512)
                .temperature(0.35)
                .topP(0.9)
                .stop(List.of("STOP"))
                .build();

        Map<String, Object> payload = controller.buildServingChatPayload(req, status);
        assertEquals(512, payload.get("maxTokens"));
        assertEquals(0.35, payload.get("temperature"));
        assertEquals(0.9, payload.get("topP"));
        assertEquals(true, payload.get("doSample"));
        assertEquals(List.of("STOP"), payload.get("stop"));
    }

    @Test
    void thinkStreamRouterSplitsReasoningAndContentAcrossPartialTagBoundaries() {
        List<String> events = new ArrayList<>();
        OpenAiCompatController.OpenAiThinkStreamRouter router =
                new OpenAiCompatController.OpenAiThinkStreamRouter((field, text) -> events.add(field + ":" + text));
        router.accept("<thi");
        router.accept("nk>step 1");
        router.accept("</th");
        router.accept("ink>final answer");
        router.flush();

        StringBuilder reasoning = new StringBuilder();
        StringBuilder content = new StringBuilder();
        for (String ev : events) {
            if (ev.startsWith("reasoning_content:")) reasoning.append(ev.substring("reasoning_content:".length()));
            if (ev.startsWith("content:")) content.append(ev.substring("content:".length()));
        }
        assertEquals("step 1", reasoning.toString());
        assertEquals("final answer", content.toString());
    }

    @Test
    void proxiesLiveSseStreamFromServingSubprocessAndFallsBackOn404(@TempDir Path projectDir) throws Exception {
        AtomicReference<String> streamRequestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/status", exchange -> {
            byte[] resp = "{\"loaded\":true,\"modelId\":\"qwen3-8b\",\"maxContextLength\":32768}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/api/llm/chat/stream", exchange -> {
            streamRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String sse = "event: delta\ndata: {\"text\":\"<think>hmm</think>Hi \"}\n\n"
                    + "event: delta\ndata: {\"text\":\"there\"}\n\n"
                    + "event: done\ndata: {\"content\":\"Hi there\",\"reasoningContent\":\"hmm\","
                    + "\"finishReason\":\"completed\",\"promptTokens\":10,\"completionTokens\":4,\"totalTokens\":14}\n\n";
            byte[] resp = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            Path configDir = projectDir.resolve("config");
            Files.createDirectories(configDir);
            Files.writeString(configDir.resolve("service-endpoints.json"),
                    "{\"servingUrl\":\"http://127.0.0.1:" + server.getAddress().getPort() + "\"}");
            LlmExecutionService emptyLocal = new LlmExecutionService();
            try {
                OpenAiCompatController proxyController = new OpenAiCompatController(
                        emptyLocal,
                        new ChatTemplateService(),
                        ServiceEndpointsConfigManager.forProjectDirectory(projectDir));

                OpenAiChatCompletionRequest req = OpenAiChatCompletionRequest.builder()
                        .stream(true)
                        .messages(List.of(OpenAiMessage.builder().role("user").content("hello").build()))
                        .maxTokens(64)
                        .temperature(0.4)
                        .build();
                MockHttpServletResponse httpResponse = new MockHttpServletResponse();
                proxyController.chatCompletions(req, httpResponse);

                assertEquals(200, httpResponse.getStatus());
                String body = httpResponse.getContentAsString();
                assertTrue(body.contains("\"reasoning_content\":\"hmm\""), body);
                assertTrue(body.contains("\"content\":\"Hi \""), body);
                assertTrue(body.contains("\"content\":\"there\""), body);
                assertTrue(body.contains("\"completion_tokens\":4"), body);
                assertTrue(body.contains("data: [DONE]"), body);
                assertTrue(streamRequestBody.get().contains("\"temperature\":0.4"), streamRequestBody.get());
            } finally {
                emptyLocal.shutdown();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void propagatesUpstreamSseErrorEventBeforeCommitWithoutFakeStopCompletion(@TempDir Path projectDir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/status", exchange -> {
            byte[] resp = "{\"loaded\":true,\"modelId\":\"gemma4-31b\",\"maxContextLength\":8192}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/api/llm/chat/stream", exchange -> {
            String sse = "event: error\ndata: {\"error\":\"Prompt + maxNewTokens (8573) exceeds maxContextLength (8192)\"}\n\n";
            byte[] resp = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            Path configDir = projectDir.resolve("config");
            Files.createDirectories(configDir);
            Files.writeString(configDir.resolve("service-endpoints.json"),
                    "{\"servingUrl\":\"http://127.0.0.1:" + server.getAddress().getPort() + "\"}");
            LlmExecutionService emptyLocal = new LlmExecutionService();
            try {
                OpenAiCompatController proxyController = new OpenAiCompatController(
                        emptyLocal,
                        new ChatTemplateService(),
                        ServiceEndpointsConfigManager.forProjectDirectory(projectDir));

                OpenAiChatCompletionRequest req = OpenAiChatCompletionRequest.builder()
                        .stream(true)
                        .messages(List.of(OpenAiMessage.builder().role("user").content("hello").build()))
                        .maxTokens(8192)
                        .build();
                MockHttpServletResponse httpResponse = new MockHttpServletResponse();
                proxyController.chatCompletions(req, httpResponse);

                assertEquals(500, httpResponse.getStatus());
                String body = httpResponse.getContentAsString();
                assertTrue(body.contains("exceeds maxContextLength"), body);
                assertFalse(body.contains("\"finish_reason\":\"stop\""), body);
                assertFalse(body.contains("data: [DONE]"), body);
            } finally {
                emptyLocal.shutdown();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emitsSseErrorFrameWhenUpstreamErrorsMidStreamWithoutFakeStopChunk(@TempDir Path projectDir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/status", exchange -> {
            byte[] resp = "{\"loaded\":true,\"modelId\":\"muse-30b\",\"maxContextLength\":8192}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/api/llm/chat/stream", exchange -> {
            String sse = "event: delta\ndata: {\"text\":\"Partial \"}\n\n"
                    + "event: error\ndata: {\"error\":\"CUDA error 700\"}\n\n";
            byte[] resp = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            Path configDir = projectDir.resolve("config");
            Files.createDirectories(configDir);
            Files.writeString(configDir.resolve("service-endpoints.json"),
                    "{\"servingUrl\":\"http://127.0.0.1:" + server.getAddress().getPort() + "\"}");
            LlmExecutionService emptyLocal = new LlmExecutionService();
            try {
                OpenAiCompatController proxyController = new OpenAiCompatController(
                        emptyLocal,
                        new ChatTemplateService(),
                        ServiceEndpointsConfigManager.forProjectDirectory(projectDir));

                OpenAiChatCompletionRequest req = OpenAiChatCompletionRequest.builder()
                        .stream(true)
                        .messages(List.of(OpenAiMessage.builder().role("user").content("hello").build()))
                        .maxTokens(64)
                        .build();
                MockHttpServletResponse httpResponse = new MockHttpServletResponse();
                proxyController.chatCompletions(req, httpResponse);

                String body = httpResponse.getContentAsString();
                assertTrue(body.contains("\"content\":\"Partial \""), body);
                assertTrue(body.contains("CUDA error 700"), body);
                assertFalse(body.contains("\"finish_reason\":\"stop\""), body);
                assertFalse(body.contains("data: [DONE]"), body);
            } finally {
                emptyLocal.shutdown();
            }
        } finally {
            server.stop(0);
        }
    }
}
