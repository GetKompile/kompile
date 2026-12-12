/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.exec.ChatSessionStateStore;
import ai.kompile.cli.main.chat.exec.HeadlessAgentRunner;
import ai.kompile.cli.main.chat.exec.HeadlessRunEvent;
import ai.kompile.cli.main.chat.exec.WebChatInput;
import ai.kompile.cli.main.chat.exec.WebCommandResolver;
import ai.kompile.cli.main.chat.exec.WebModelCatalog;
import ai.kompile.cli.main.models.LocalModelManagerService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LocalRunnerMetadataProberTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void enrichesOllamaThinkingAndContextViaShowEndpoint() throws Exception {
        JsonNode tags = MAPPER.readTree("""
                {"models":[{"name":"qwen3:8b"}]}
                """);
        JsonNode show = MAPPER.readTree("""
                {
                  "capabilities": ["completion", "tools", "thinking"],
                  "model_info": { "qwen3.context_length": 40960 }
                }
                """);
        LocalRunnerMetadataProber.HttpFetcher fetcher = (method, uri, body) -> {
            if ("/api/tags".equals(uri.getPath())) return Optional.of(tags);
            if ("/api/show".equals(uri.getPath())) return Optional.of(show);
            return Optional.empty();
        };

        ModelDiscovery.Result initial = ModelDiscovery.Result.success(
                List.of(new LiveModelDiscovery.Model("qwen3:8b", List.of())),
                List.of("http://127.0.0.1:11434/v1/models"));

        ModelDiscovery.Result enriched = LocalRunnerMetadataProber.enrichIfLocal(
                "custom", "http://127.0.0.1:11434/v1", initial, fetcher);

        assertEquals(1, enriched.models().size());
        LiveModelDiscovery.Model model = enriched.models().get(0);
        assertEquals(40960, model.contextWindow());
        assertEquals(List.of("enabled", "disabled"), model.variants());
        assertEquals("local:ollama-show", model.capabilitySource());

        // Verify SetupWizard.thinkingOptions works for "custom" (no static ChatProvider)
        List<SetupWizard.ThinkingOption> options = SetupWizard.thinkingOptions(
                "custom", "qwen3:8b", null, null, enriched);
        assertEquals(3, options.size());
        assertEquals(List.of("", "enabled", "disabled"),
                options.stream().map(SetupWizard.ThinkingOption::value).toList());
    }

    @Test
    void enrichesLlamaCppPropsTemplateAndContext() throws Exception {
        JsonNode props = MAPPER.readTree("""
                {
                  "default_generation_settings": { "n_ctx": 32768 },
                  "chat_template": "{% if enable_thinking is defined and enable_thinking is false %}no{% endif %}"
                }
                """);
        LocalRunnerMetadataProber.HttpFetcher fetcher = (method, uri, body) ->
                "/props".equals(uri.getPath()) ? Optional.of(props) : Optional.empty();

        ModelDiscovery.Result initial = ModelDiscovery.Result.success(
                List.of(new LiveModelDiscovery.Model("qwen3-8b.gguf", List.of())),
                List.of("http://127.0.0.1:8088/v1/models"));

        ModelDiscovery.Result enriched = LocalRunnerMetadataProber.enrichIfLocal(
                "custom", "http://127.0.0.1:8088/v1", initial, fetcher);

        LiveModelDiscovery.Model model = enriched.models().get(0);
        assertEquals(32768, model.contextWindow());
        assertEquals(List.of("enabled", "disabled"), model.variants());
        assertEquals("enabled", model.defaultVariant());
        assertEquals("local:llamacpp-props", model.capabilitySource());
    }

    @Test
    void enrichesKompileStatusMetadataOnLoopback() throws Exception {
        JsonNode status = MAPPER.readTree("""
                {
                  "loaded": true,
                  "modelId": "Qwen3-8B",
                  "maxContextLength": 32768,
                  "supportsImageInput": false,
                  "thinkingVariants": ["enabled", "disabled"],
                  "thinkingLabels": {"enabled": "Thinking on", "disabled": "Thinking off"},
                  "defaultThinking": "enabled"
                }
                """);
        LocalRunnerMetadataProber.HttpFetcher fetcher = (method, uri, body) ->
                "/api/llm/status".equals(uri.getPath()) ? Optional.of(status) : Optional.empty();

        ModelDiscovery.Result initial = ModelDiscovery.Result.failure(
                ModelDiscovery.Status.UNAVAILABLE, "not openAI", List.of());

        ModelDiscovery.Result enriched = LocalRunnerMetadataProber.enrichIfLocal(
                "custom", "http://127.0.0.1:8090/v1", initial, fetcher);

        assertTrue(enriched.isUsable());
        assertEquals(1, enriched.models().size());
        LiveModelDiscovery.Model model = enriched.models().get(0);
        assertEquals("Qwen3-8B", model.id());
        assertEquals(32768, model.contextWindow());
        assertEquals(List.of("enabled", "disabled"), model.variants());
        assertEquals("enabled", model.defaultVariant());
    }

    @Test
    void neverProbesRemoteNonLoopbackEndpoints() {
        List<String> called = new ArrayList<>();
        LocalRunnerMetadataProber.HttpFetcher fetcher = (method, uri, body) -> {
            called.add(uri.toString());
            return Optional.empty();
        };
        ModelDiscovery.Result initial = ModelDiscovery.Result.success(
                List.of(new LiveModelDiscovery.Model("gpt-5", List.of())),
                List.of("https://api.openai.com/v1/models"));

        ModelDiscovery.Result out = LocalRunnerMetadataProber.enrichIfLocal(
                "openai", "https://api.openai.com/v1", initial, fetcher);

        assertSame(initial, out);
        assertTrue(called.isEmpty());
    }

    @Test
    void kompileLocalClientStreamsReasoningContentToThinkingSink(@TempDir Path dir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/llm/chat", exchange -> {
            byte[] resp = """
                    {
                      "content": "Final answer.",
                      "reasoningContent": "Step 1: verify local reasoning.",
                      "rawText": "<think>Step 1: verify local reasoning.</think>Final answer.",
                      "toolCalls": [],
                      "parseErrors": [],
                      "finishReason": "completed"
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            ChatConfig config = new ChatConfig(
                    "kompile-local", null, "test-local-model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            List<String> thinkingChunks = new ArrayList<>();
            List<String> textChunks = new ArrayList<>();
            DirectLlmClient client = new DirectLlmClient(config, MAPPER, dir) {
                @Override
                protected void printThinkingChunk(String chunk) {
                    thinkingChunks.add(chunk);
                }

                @Override
                protected void printStreamingChunk(String chunk) {
                    textChunks.add(chunk);
                }
            };
            DirectLlmClient.StreamResult result = client.streamChat(
                    "Hi", "System", MAPPER.createArrayNode(), null);

            assertFalse(result.failed);
            assertEquals("Final answer.", result.text);
            assertEquals(List.of("Step 1: verify local reasoning."), thinkingChunks);
            assertEquals(List.of("Final answer."), textChunks);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void localOpenAiCompatibleEndpointSendsChatTemplateKwargsForThinkingToggle(@TempDir Path dir) throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] sse = ("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"hmm\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, sse.length);
            exchange.getResponseBody().write(sse);
            exchange.close();
        });
        server.start();
        try {
            ChatConfig config = new ChatConfig(
                    "custom", null, "qwen3:8b",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            config.setAuthenticationMethod("none");
            config.setThinking("enabled");
            List<String> thinkingChunks = new ArrayList<>();
            DirectLlmClient client = new DirectLlmClient(config, MAPPER, dir) {
                @Override
                protected void printThinkingChunk(String chunk) {
                    thinkingChunks.add(chunk);
                }

                @Override
                protected void printStreamingChunk(String chunk) {
                }
            };
            DirectLlmClient.StreamResult result = client.streamChat(
                    "Hi", "System", MAPPER.createArrayNode(), null);

            assertFalse(result.failed);
            JsonNode req = MAPPER.readTree(capturedBody.get());
            assertTrue(req.path("chat_template_kwargs").path("enable_thinking").asBoolean(false));
            assertTrue(req.path("reasoning_effort").isMissingNode());
            assertEquals(List.of("hmm"), thinkingChunks);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchStagingModelIdsReadsSnakeCaseModelIdField() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/staging/models", exchange -> {
            byte[] resp = """
                    [{"model_id":"qwen3-8b-staged","status":"COMPLETED"},{"id":"fallback-id"}]
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            List<String> ids = LocalModelManagerService.fetchStagingModelIds(
                    "http://127.0.0.1:" + server.getAddress().getPort());
            assertEquals(List.of("qwen3-8b-staged", "fallback-id"), ids);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void webModelCatalogIncludesKompileLocalWhenActiveAndSurfacesDiscoveredContext() {
        ChatConfig cfg = new ChatConfig("kompile-local", null, "Qwen3-8B", null);
        List<WebModelCatalog.VendorEntry> vendors = WebModelCatalog.vendors(cfg);
        assertTrue(vendors.stream().anyMatch(v -> "kompile-local".equals(v.vendor())
                && "kompile-local".equals(v.currentProvider())),
                "Active kompile-local vendor must be listed and marked current: " + vendors);

        ModelDiscovery.Result fakeDiscovery = ModelDiscovery.Result.success(
                List.of(new LiveModelDiscovery.Model(
                        "Qwen3-8B", List.of("enabled", "disabled"),
                        Map.of("enabled", "Thinking on", "disabled", "Thinking off"),
                        "enabled", false, "local:chat_template", 40960, 0)),
                List.of("local:kompile-local"));
        WebModelCatalog.useDiscovery(ignored -> fakeDiscovery);
        try {
            WebModelCatalog.Listing listing = WebModelCatalog.listing(cfg);
            assertEquals(1, listing.entries().size());
            assertEquals(40960, listing.entries().get(0).contextLimit());
        } finally {
            WebModelCatalog.useDiscovery(null);
        }
    }

    @Test
    void liveModelDiscoveryParsesOpenAiStagingThinkingVariantsAndCapabilitiesArray() {
        String body = """
                {
                  "data": [
                    {
                      "id": "qwen3-staged",
                      "context_length": 32768,
                      "thinking_variants": ["enabled", "disabled"],
                      "thinking_labels": {"enabled": "Thinking on", "disabled": "Thinking off"},
                      "default_thinking": "enabled"
                    },
                    {
                      "id": "ollama-thinker",
                      "max_context_length": 65536,
                      "capabilities": ["completion", "thinking"]
                    }
                  ]
                }
                """;
        List<LiveModelDiscovery.Model> models = LiveModelDiscovery.parseHttpModels(body, "custom", "STANDARD", List.of());
        assertEquals(2, models.size());
        assertEquals(32768, models.get(0).contextWindow());
        assertEquals(List.of("enabled", "disabled"), models.get(0).variants());
        assertEquals("enabled", models.get(0).defaultVariant());
        assertEquals(65536, models.get(1).contextWindow());
        assertEquals(List.of("enabled", "disabled"), models.get(1).variants());
    }

    @Test
    void webHarnessExecutesKompileLocalWithThinkingDeltasAndMenuParity(@TempDir Path dir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/llm/status", exchange -> {
            byte[] resp = """
                    {
                      "loaded": true,
                      "modelId": "Qwen3-Local",
                      "maxContextLength": 32768,
                      "supportsImageInput": false,
                      "thinkingVariants": ["enabled", "disabled"],
                      "thinkingLabels": {"enabled": "Thinking on", "disabled": "Thinking off"},
                      "defaultThinking": "enabled"
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/api/llm/chat", exchange -> {
            byte[] resp = """
                    {
                      "content": "Local web reply.",
                      "reasoningContent": "Local web thought.",
                      "rawText": "<think>Local web thought.</think>Local web reply.",
                      "toolCalls": [],
                      "parseErrors": [],
                      "finishReason": "completed"
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            ChatConfig config = new ChatConfig("kompile-local", null, "Qwen3-Local", baseUrl);
            config.setChatMode("standard");
            config.setThinking("enabled");

            ModelDiscovery.Result fakeDiscovery = ModelDiscovery.Result.success(
                    List.of(new LiveModelDiscovery.Model(
                            "Qwen3-Local",
                            List.of("enabled", "disabled"),
                            Map.of("enabled", "Thinking on", "disabled", "Thinking off"),
                            "enabled", false, "local:chat_template", 32768, 0)),
                    List.of("local:kompile-local"));
            WebModelCatalog.useDiscovery(ignored -> fakeDiscovery);
            try {
                // 1. Web /model menu lists kompile-local as current vendor and surfaces context window
                ChatSessionStateStore store = new ChatSessionStateStore(dir.resolve("state"));
                WebChatInput modelInput = new WebChatInput(WebChatInput.VERSION, "/model", "", "web-local-1");
                WebCommandResolver.Resolution modelRes = WebCommandResolver.resolve(
                        modelInput, dir, store, config, null);
                assertNotNull(modelRes.data());
                boolean hasCurrentLocalVendor = false;
                for (JsonNode v : modelRes.data().path("vendors")) {
                    if ("kompile-local".equals(v.path("vendor").asText()) && v.path("current").asBoolean(false)) {
                        hasCurrentLocalVendor = true;
                    }
                }
                assertTrue(hasCurrentLocalVendor, "Web /model must mark kompile-local as current vendor");
                assertEquals(32768, modelRes.data().path("models").get(0).path("contextLimit").asInt());

                // 2. Web /thinking menu exposes the local model's thinking levels
                WebChatInput thinkInput = new WebChatInput(WebChatInput.VERSION, "/thinking", "", "web-local-1");
                WebCommandResolver.Resolution thinkRes = WebCommandResolver.resolve(
                        thinkInput, dir, store, config, null);
                assertTrue(thinkRes.data().path("supported").asBoolean(false));
                assertEquals(3, thinkRes.data().path("thinkingOptions").size());
            } finally {
                WebModelCatalog.useDiscovery(null);
            }

            // 3. HeadlessAgentRunner streams BOTH thinking and text events for kompile-local
            List<HeadlessRunEvent> events = new ArrayList<>();
            HeadlessAgentRunner.Options opts = new HeadlessAgentRunner.Options(
                    "Say hi", "web-local-run", false, null, null,
                    HeadlessAgentRunner.OutputMode.JSON, dir, 30_000L, null, null,
                    null, events::add, config, null, false, false, null, true,
                    List.of(), null, new ChatSessionStateStore(dir.resolve("state2")));
            HeadlessAgentRunner.Result runResult = new HeadlessAgentRunner().run(opts);
            assertEquals(0, runResult.exitCode());
            assertTrue(events.stream().anyMatch(e -> e.type() == HeadlessRunEvent.Type.THINKING_DELTA
                            && "Local web thought.".equals(e.text())),
                    "Web harness must emit thinking delta event for kompile-local: " + events);
            assertTrue(events.stream().anyMatch(e -> e.type() == HeadlessRunEvent.Type.ASSISTANT_DELTA
                            && "Local web reply.".equals(e.text())),
                    "Web harness must emit assistant text delta event for kompile-local: " + events);
        } finally {
            server.stop(0);
        }
    }
}
