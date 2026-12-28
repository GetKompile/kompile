/* Copyright 2025 Kompile Inc. Licensed under the Apache License, Version 2.0. */
package ai.kompile.cli.main.project;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class NativeChatModelsTest {
    @TempDir Path root;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void previewDoesNotAuthenticateMigrateOrSendRequestsAndSwitchDoesNotInheritModel() throws Exception {
        Path settings = configure("custom", "http://127.0.0.1:1/v1");
        String before = Files.readString(settings);
        Map<String, Object> preview = NativeChatModels.probe(root, "custom", "selected", "text", false, Duration.ofSeconds(1));
        assertEquals("UNKNOWN", preview.get("readiness"));
        assertEquals("NOT_CHECKED", preview.get("authentication"));
        assertEquals("selected", preview.get("model"));
        assertFalse(mapper.writeValueAsString(preview).contains("fixture-secret"));
        assertFalse(mapper.writeValueAsString(preview).contains("127.0.0.1"));
        assertEquals(before, Files.readString(settings));
        assertEquals("OPENAI_RESPONSES", NativeChatModels.resolve(root, "codex", "explicit-codex-model").preview().get("protocol"));
        assertEquals("ANTHROPIC_MESSAGES", NativeChatModels.resolve(root, "claude", "explicit-claude-model").preview().get("protocol"));
        assertEquals(before, Files.readString(settings));
    }

    @Test
    void thinkingOverrideIsRequestScopedAndOmissionInherits() throws Exception {
        Path settings = configure("custom", "http://127.0.0.1:1/v1");
        var config = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(settings.toFile());
        config.put("thinking", "medium");
        mapper.writeValue(settings.toFile(), config);
        String before = Files.readString(settings);
        assertEquals("xhigh", NativeChatModels.resolve(root, "custom", "selected", "xhigh").thinking());
        assertEquals("medium", NativeChatModels.resolve(root, "custom", "selected").thinking());
        assertEquals("xhigh", NativeChatModels.probe(root, "custom", "selected", "xhigh",
                "text", false, Duration.ofSeconds(1)).get("thinking"));
        assertEquals(before, Files.readString(settings));
    }

    @Test
    void catalogDoesNotRequireAConfiguredModelOrConstrainManualSelection() throws Exception {
        List<String> paths = new CopyOnWriteArrayList<>();
        HttpServer server = server(exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            assertEquals("Bearer fixture-secret", exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] body = "{\"data\":[{\"id\":\"small-text\"},{\"id\":\"large-vision\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        try {
            Path settings = configure("custom", url(server));
            var config = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(settings.toFile());
            config.remove("model");
            mapper.writeValue(settings.toFile(), config);
            String before = Files.readString(settings);
            JsonNode catalog = mapper.valueToTree(NativeChatModels.listModels(root, "chat:custom"));
            assertEquals("custom", catalog.path("provider").asText());
            assertEquals("SUCCESS", catalog.path("catalogStatus").asText());
            assertEquals(List.of("small-text", "large-vision"),
                    catalog.path("models").findValuesAsText("id"));
            assertFalse(catalog.has("configuredModel"));
            assertTrue(catalog.path("manualModelSelectionAllowed").asBoolean());
            assertEquals("UNKNOWN", catalog.path("readiness").asText());
            for (JsonNode model : catalog.path("models")) assertEquals("UNKNOWN", model.path("modelSupport").asText());
            assertFalse(catalog.toString().contains("fixture-secret"));
            assertFalse(catalog.toString().contains("127.0.0.1"));
            assertEquals("private-unlisted-model", NativeChatModels.resolve(root, "custom", "private-unlisted-model").model());
            assertEquals(List.of("/v1/models"), paths, "Selecting an exact id must not rerun discovery or infer");
            assertEquals(before, Files.readString(settings), "Discovery must not switch the user's selected model");
        } finally { server.stop(0); }
    }

    @Test
    void catalogEmptyAndAuthenticationFailureAreDistinctAndNeverEchoRemoteErrors() throws Exception {
        for (int status : List.of(200, 401)) {
            HttpServer server = server(exchange -> {
                byte[] body = (status == 200 ? "{\"data\":[]}"
                        : "{\"error\":\"fixture-secret private response\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
            });
            try {
                configure("custom", url(server));
                Map<String, Object> catalog = NativeChatModels.listModels(root, null);
                assertEquals(status == 200 ? "SUCCESS_EMPTY" : "AUTH_REQUIRED", catalog.get("catalogStatus"));
                assertEquals(List.of(), catalog.get("models"));
                assertEquals("configured-model", catalog.get("configuredModel"));
                assertEquals(true, catalog.get("manualModelSelectionAllowed"));
                assertEquals("UNKNOWN", catalog.get("readiness"));
                assertFalse(catalog.toString().contains("fixture-secret"));
                assertFalse(catalog.toString().contains("private response"));
            } finally { server.stop(0); }
        }
    }

    @Test
    void capabilitiesAreOperationAndWireSpecificNotBlanketModelClaims() throws Exception {
        configure("custom", "http://127.0.0.1:1/v1");
        NativeChatModels.Selection custom = NativeChatModels.resolve(root, null, null);
        Map<String, Object> customProvider = NativeChatModels.providers().stream()
                .filter(entry -> "custom".equals(entry.get("provider"))).findFirst().orElseThrow();
        assertEquals("AVAILABLE", customProvider.get("nativeChatAdapter"));
        assertEquals("NOT_PROBED", customProvider.get("modelCapabilities"));
        for (String unsupported : List.of("embedding", "tensor", "learning", "tools", "json_schema", "made-up")) {
            assertThrows(IOException.class, () -> custom.requireSupported(unsupported));
            assertThrows(IOException.class, () -> NativeChatModels.probe(root, null, null, unsupported, true, Duration.ofSeconds(1)));
        }
        assertDoesNotThrow(() -> custom.requireSupported("image"));
        assertThrows(IOException.class, () -> NativeChatModels.resolve(root, "claude", "model").requireSupported("json_schema"));
        assertDoesNotThrow(() -> NativeChatModels.resolve(root, "codex", "model").requireSupported("json_schema"));
        // Claude Code CLI native route (oauth) supports --json-schema natively.
        Files.writeString(Files.createDirectories(root.resolve(".kompile")).resolve("chat-config.json"),
                "{\"provider\":\"anthropic\",\"authenticationMethod\":\"oauth\",\"model\":\"opus\"}");
        NativeChatModels.Selection claudeCli = NativeChatModels.resolve(root, "anthropic", "opus");
        assertEquals("CLAUDE_CLI", claudeCli.protocol());
        assertDoesNotThrow(() -> claudeCli.requireSupported("json_schema"));
        configure("custom", "http://127.0.0.1:1/v1");
        assertThrows(IOException.class, () -> NativeChatModels.resolve(root, "not-a-provider", "model"));
        assertThrows(IOException.class, () -> NativeChatModels.resolve(root, "opencode", "model"));
    }

    @Test
    void syntheticTextProbeRequiresOptInAndExactContract() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer server = server(exchange -> {
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            requests.add(request);
            String prompt = request.path("messages").get(1).path("content").asText();
            String marker = prompt.substring(prompt.indexOf("probe-"));
            respond(exchange, chatResponse(marker));
        });
        try {
            configure("custom", url(server));
            NativeChatModels.probe(root, null, null, "text", false, Duration.ofSeconds(2));
            assertTrue(requests.isEmpty());
            Map<String, Object> result = NativeChatModels.probe(root, null, "probe-model", "text", true, Duration.ofSeconds(2));
            assertEquals("PASSED", result.get("probeStatus"));
            assertEquals("PROBED", result.get("readiness"));
            JsonNode capabilities = mapper.valueToTree(result.get("capabilities"));
            assertEquals("PROBED", capabilities.path("text").path("modelSupport").asText());
            assertEquals("UNKNOWN", capabilities.path("image").path("modelSupport").asText());
            assertEquals("NOT_APPLICABLE", capabilities.path("embedding").path("modelSupport").asText());
            assertEquals("probe-model", requests.get(0).path("model").asText());
            assertFalse(requests.get(0).has("tools"));
        } finally { server.stop(0); }
    }

    @Test
    void graphProbeRequiresTheExtractedRelationNotJustAcceptedJson() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer server = server(exchange -> {
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            requests.add(request);
            String prompt = request.path("messages").get(1).path("content").asText();
            String organization = prompt.substring(prompt.indexOf("probe-"), prompt.indexOf(". Return"));
            var graph = mapper.createObjectNode();
            graph.putArray("entities").addObject().put("name", "Ada").put("type", "PERSON");
            graph.withArray("entities").addObject().put("name", organization).put("type", "ORGANIZATION");
            var relations = graph.putArray("relations");
            if (requests.size() == 1) relations.addObject().put("source", "Ada")
                    .put("target", organization).put("type", "WORKS_AT");
            respond(exchange, chatResponse(graph.toString()));
        });
        try {
            configure("custom", url(server));
            Map<String, Object> passed = NativeChatModels.probe(root, null, null,
                    "graph_extraction", true, Duration.ofSeconds(2));
            assertEquals("PASSED", passed.get("probeStatus"));
            assertEquals("REQUEST_ACCEPTED", passed.get("authentication"));
            JsonNode capabilities = mapper.valueToTree(passed.get("capabilities"));
            assertEquals("PROBED", capabilities.path("graph_extraction").path("modelSupport").asText());
            assertEquals("UNKNOWN", capabilities.path("image").path("modelSupport").asText(),
                    "A graph smoke test must not qualify another operation");
            Map<String, Object> missingRelation = NativeChatModels.probe(root, null, null,
                    "graph_extraction", true, Duration.ofSeconds(2));
            assertEquals("INCONCLUSIVE", missingRelation.get("probeStatus"));
            assertEquals("UNKNOWN", missingRelation.get("readiness"));
            assertEquals(2, requests.size());
            for (JsonNode request : requests) {
                assertFalse(request.has("tools"));
                assertFalse(request.has("response_format"), "Graph extraction uses the text contract");
            }
        } finally { server.stop(0); }
    }

    @Test
    void exactModelsHaveIndependentTextAndVisionProbeEvidence() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer server = server(exchange -> {
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            requests.add(request);
            JsonNode content = request.path("messages").get(1).path("content");
            String output;
            if (content.isTextual()) {
                output = content.asText().substring(content.asText().indexOf("probe-"));
            } else {
                String observed = observedColors(content);
                assertFalse(content.toString().contains(observed), "The answer must exist only in pixels");
                output = request.path("model").asText().equals("vision-candidate") ? observed : "RED";
            }
            respond(exchange, chatResponse(output));
        });
        try {
            configure("custom", url(server));
            for (String model : List.of("vision-candidate", "text-candidate")) {
                Map<String, Object> text = NativeChatModels.probe(root, "custom", model, "text", true, Duration.ofSeconds(2));
                assertEquals("PASSED", text.get("probeStatus"));
                assertEquals(model, requests.get(requests.size() - 1).path("model").asText());
                JsonNode textCapabilities = mapper.valueToTree(text.get("capabilities"));
                assertEquals("PROBED", textCapabilities.path("text").path("modelSupport").asText());
                assertEquals("UNKNOWN", textCapabilities.path("image").path("modelSupport").asText());
                for (String operation : List.of("image", "pdf")) {
                    Map<String, Object> probe = NativeChatModels.probe(root, "custom", model,
                            operation, true, Duration.ofSeconds(2));
                    boolean vision = model.equals("vision-candidate");
                    assertEquals(vision ? "PASSED" : "INCONCLUSIVE", probe.get("probeStatus"));
                    assertEquals(operation, probe.get("operation"));
                    assertEquals(model, probe.get("model"));
                    assertEquals(model, requests.get(requests.size() - 1).path("model").asText());
                    JsonNode capabilities = mapper.valueToTree(probe.get("capabilities"));
                    assertEquals(vision ? "PROBED" : "UNKNOWN", capabilities.path(operation).path("modelSupport").asText());
                    assertEquals("UNKNOWN", capabilities.path("text").path("modelSupport").asText());
                    assertEquals("UNKNOWN", capabilities.path(operation.equals("image") ? "pdf" : "image").path("modelSupport").asText());
                }
            }
            assertEquals(6, requests.size());
        } finally { server.stop(0); }
    }

    private String observedColors(JsonNode content) throws IOException {
        String dataUrl = content.get(0).path("image_url").path("url").asText();
        assertTrue(dataUrl.startsWith("data:image/png;base64,"));
        var image = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(dataUrl.substring(dataUrl.indexOf(',') + 1))));
        try {
            assertEquals(432, image.getWidth());
            assertEquals(96, image.getHeight());
            Map<Integer, String> palette = Map.of(0xFF0000, "RED", 0x00FF00, "GREEN", 0x0000FF, "BLUE",
                    0xFFFF00, "YELLOW", 0x000000, "BLACK", 0xFFFFFF, "WHITE");
            // The probe paints its raster by hand (no AWT): gray everywhere except six 64x80 tiles.
            for (int[] gray : new int[][]{{0, 0}, {431, 95}, {36, 7}, {36, 88}, {3, 48}, {68, 48}}) {
                assertEquals(0x808080, image.getRGB(gray[0], gray[1]) & 0xFFFFFF);
            }
            List<String> colors = new ArrayList<>();
            for (int tile = 0; tile < 6; tile++) {
                int center = image.getRGB(tile * 72 + 36, 48) & 0xFFFFFF;
                String color = palette.get(center);
                assertNotNull(color);
                assertEquals(center, image.getRGB(tile * 72 + 4, 8) & 0xFFFFFF);
                assertEquals(center, image.getRGB(tile * 72 + 67, 87) & 0xFFFFFF);
                colors.add(color);
            }
            return String.join(",", colors);
        } finally { image.flush(); }
    }

    @Test
    void strictSchemaProbesUseNativeWireFieldsAndRejectNonconformingJson() throws Exception {
        for (String provider : List.of("openai", "openai-codex")) {
            List<JsonNode> requests = new CopyOnWriteArrayList<>();
            AtomicReference<String> output = new AtomicReference<>("{\"ok\":true}");
            HttpServer server = server(exchange -> {
                requests.add(mapper.readTree(exchange.getRequestBody()));
                respond(exchange, provider.equals("openai") ? chatResponse(output.get())
                        : "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":"
                        + mapper.writeValueAsString(output.get()) + "}\n\nevent: response.completed\ndata: "
                        + "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n");
            });
            try {
                configure(provider, url(server));
                assertEquals("PASSED", NativeChatModels.probe(root, null, null,
                        "json_schema", true, Duration.ofSeconds(2)).get("probeStatus"));
                JsonNode format = provider.equals("openai") ? requests.get(0).path("response_format")
                        : requests.get(0).path("text").path("format");
                assertEquals("json_schema", format.path("type").asText());
                JsonNode contract = provider.equals("openai") ? format.path("json_schema") : format;
                assertTrue(contract.path("strict").asBoolean());
                assertEquals("boolean", contract.path("schema").path("properties").path("ok").path("type").asText());
                output.set("{\"ok\":\"true\"}");
                Map<String, Object> wrongType = NativeChatModels.probe(root, null, null,
                        "json_schema", true, Duration.ofSeconds(2));
                assertEquals("INCONCLUSIVE", wrongType.get("probeStatus"));
                assertEquals("UNKNOWN", wrongType.get("readiness"));
                assertEquals(2, requests.size());
            } finally { server.stop(0); }
        }
    }

    @Test
    void codexAndClaudeUseNativeWireFormatsWithoutCliFallback() throws Exception {
        for (String provider : List.of("openai-codex", "anthropic")) {
            List<String> paths = new CopyOnWriteArrayList<>();
            List<JsonNode> requests = new CopyOnWriteArrayList<>();
            HttpServer server = server(exchange -> {
                paths.add(exchange.getRequestURI().getPath());
                requests.add(mapper.readTree(exchange.getRequestBody()));
                String body = provider.equals("openai-codex")
                        ? "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"native-ok\"}\n\nevent: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
                        : "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"native-ok\"}}\n\nevent: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
                respond(exchange, body);
            });
            try {
                configure(provider, provider.equals("anthropic")
                        ? "http://127.0.0.1:" + server.getAddress().getPort() : url(server));
                assertEquals("native-ok", NativeChatModels.complete(root,
                        provider.equals("anthropic") ? "claude" : "codex", "exact-model", "hello", "system", Duration.ofSeconds(3)));
                assertEquals(provider.equals("anthropic") ? "/v1/messages" : "/v1/codex/responses", paths.get(0));
                assertEquals("exact-model", requests.get(0).path("model").asText());
                assertFalse(requests.get(0).has("tools"));
            } finally { server.stop(0); }
        }
    }

    @Test
    void wholeRequestDeadlineAndOutputBoundAreEnforced() throws Exception {
        HttpServer slow = server(exchange -> {
            exchange.getRequestBody().readAllBytes();
            try { Thread.sleep(500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            respond(exchange, chatResponse("late"));
        });
        try {
            configure("custom", url(slow));
            assertThrows(TimeoutException.class, () -> NativeChatModels.complete(root, null, null,
                    "input", "system", Duration.ofMillis(50)));
        } finally { slow.stop(0); }
        HttpServer verbose = server(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, chatResponse("x".repeat(2000)));
        });
        try {
            configure("custom", url(verbose));
            Exception failure = assertThrows(Exception.class, () -> NativeChatModels.call(root,
                    NativeChatModels.resolve(root, null, null), "input", "system", List.of(), null, Duration.ofSeconds(2), 100));
            assertTrue(failure.getMessage().contains("maxResponseChars"), failure.toString());
        } finally { verbose.stop(0); }
    }

    @Test
    void streamedChunksAreForwardedAndLimitsAndObserversStaySafe() throws Exception {
        List<String> chunks = new CopyOnWriteArrayList<>();
        HttpServer server = server(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"hel\"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"lo world\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n");
        });
        try {
            configure("custom", url(server));
            String result = NativeChatModels.call(root, NativeChatModels.resolve(root, null, null),
                    "input", "system", List.of(), null, Duration.ofSeconds(5), 1000, chunks::add);
            assertEquals("hello world", result, "The final answer must stay complete");
            assertEquals(List.of("hel", "lo world"), chunks, "Each answer chunk must reach the consumer in order");
        } finally { server.stop(0); }

        HttpServer throwingObserver = server(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"abc\"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"def\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n");
        });
        try {
            configure("custom", url(throwingObserver));
            String result = NativeChatModels.call(root, NativeChatModels.resolve(root, null, null),
                    "input", "system", List.of(), null, Duration.ofSeconds(5), 1000,
                    chunk -> { throw new IllegalStateException("observer boom"); });
            assertEquals("abcdef", result, "A throwing observer must not corrupt the captured text");
        } finally { throwingObserver.stop(0); }

        HttpServer verbose = server(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, chatResponse("x".repeat(2000)));
        });
        try {
            configure("custom", url(verbose));
            List<String> oversized = new CopyOnWriteArrayList<>();
            Exception failure = assertThrows(Exception.class, () -> NativeChatModels.call(root,
                    NativeChatModels.resolve(root, null, null), "input", "system", List.of(), null,
                    Duration.ofSeconds(2), 100, oversized::add));
            assertTrue(failure.getMessage().contains("maxResponseChars"), failure.toString());
            assertTrue(oversized.size() < 2000, "Over-limit content must not stream to the consumer");
        } finally { verbose.stop(0); }
    }

    @Test
    void providerFailureCannotReturnPartialTextOrEchoSecrets() throws Exception {
        HttpServer server = server(exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] error = "{\"error\":{\"message\":\"fixture-secret and private source\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, error.length);
            try (var out = exchange.getResponseBody()) { out.write(error); }
        });
        try {
            configure("custom", url(server));
            Exception failure = assertThrows(Exception.class, () -> NativeChatModels.complete(root, null, null,
                    "private source", "system", Duration.ofSeconds(2)));
            assertTrue(failure.getMessage().contains("HTTP=400"));
            assertFalse(failure.getMessage().contains("fixture-secret"));
            assertFalse(failure.getMessage().contains("private source"));
            Map<String, Object> probe = NativeChatModels.probe(root, null, null, "image", true, Duration.ofSeconds(2));
            assertEquals("FAILED", probe.get("probeStatus"));
            assertEquals("REQUEST_FAILED", probe.get("failureKind"));
            assertEquals("UNKNOWN", probe.get("readiness"));
            assertEquals("NOT_ESTABLISHED", probe.get("authentication"));
            JsonNode capabilities = mapper.valueToTree(probe.get("capabilities"));
            assertEquals("UNKNOWN", capabilities.path("image").path("modelSupport").asText());
            assertFalse(probe.toString().contains("fixture-secret"));
            assertFalse(probe.toString().contains("private source"));
        } finally { server.stop(0); }
    }

    @Test
    void nativeFailureIncludesSafeProviderSchemaDetailsWithoutEchoingCredentials() throws Exception {
        HttpServer server = server(exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = ("{\"error\":{\"message\":\"Invalid schema: minItems is not permitted\","
                    + "\"type\":\"invalid_request_error\",\"code\":\"invalid_json_schema\","
                    + "\"param\":\"text.format.schema\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        try {
            configure("custom", url(server));
            Exception failure = assertThrows(Exception.class, () -> NativeChatModels.complete(
                    root, null, null, "schema prepass", "system", Duration.ofSeconds(2)));
            assertTrue(failure.getMessage().contains("Invalid schema: minItems is not permitted"),
                    failure.getMessage());
            assertTrue(failure.getMessage().contains("invalid_json_schema"), failure.getMessage());
            assertFalse(failure.getMessage().contains("fixture-secret"));
            assertFalse(failure.getMessage().contains("schema prepass"));
        } finally { server.stop(0); }
    }

    @Test
    void strictSchemaParseFailureCarriesParserReasonOutcomeSignalsAndResponsePrefix() throws Exception {
        AtomicReference<String> output = new AtomicReference<>("Sorry, I could not produce JSON for this.");
        HttpServer server = server(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, chatResponse(output.get()));
        });
        try {
            configure("openai", url(server));
            Exception failure = assertThrows(Exception.class, () -> NativeChatModels.call(root,
                    NativeChatModels.resolve(root, null, null),
                    "Return an object with ok set to true.", "system",
                    List.of(), mapper.readTree(
                            "{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}}}"),
                    Duration.ofSeconds(2), 4096));
            String message = failure.getMessage();
            assertTrue(message.contains("invalid JSON for strict schema output"), message);
            assertTrue(message.contains("parser="), "parser reason must be retained: " + message);
            assertTrue(message.contains("responsePrefix="), "bounded response prefix must be retained: " + message);
            assertTrue(message.contains("Sorry, I could not produce JSON"), message);
            assertFalse(message.contains("truncated="), "clean stop must not claim truncation: " + message);
            assertFalse(message.contains("fixture-secret"));
        } finally { server.stop(0); }
    }

    @Test
    void strictJsonSchemaRejectsMarkdownFencesTrailingTextTruncationIncompleteAndMissingTerminalEvent() throws Exception {
        JsonNode schema = mapper.readTree(
                "{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}},\"required\":[\"ok\"],\"additionalProperties\":false}");

        // 1. Markdown fences and surrounding prose must be rejected — never silently repaired.
        AtomicReference<String> ssePayload = new AtomicReference<>(
                chatResponse("Sure! Here is the JSON:\n```json\n{\"ok\": true}\n```"));
        HttpServer chatServer = server(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, ssePayload.get());
        });
        HttpServer responsesServer = server(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, ssePayload.get());
        });
        try {
            configure("openai", url(chatServer));
            NativeChatModels.Selection openAi = NativeChatModels.resolve(root, "openai", "gpt-5.4");

            Exception fenced = assertThrows(IOException.class, () -> NativeChatModels.call(
                    root, openAi, "return json", "system", List.of(), schema, Duration.ofSeconds(5), 4096));
            assertTrue(fenced.getMessage().contains("invalid JSON for strict schema output"), fenced.getMessage());

            // 2. Trailing tokens after valid JSON object must be rejected (FAIL_ON_TRAILING_TOKENS).
            ssePayload.set(chatResponse("{\"ok\": true} trailing prose"));
            Exception trailing = assertThrows(IOException.class, () -> NativeChatModels.call(
                    root, openAi, "return json", "system", List.of(), schema, Duration.ofSeconds(5), 4096));
            assertTrue(trailing.getMessage().contains("invalid JSON for strict schema output"), trailing.getMessage());

            // 3. finish_reason: "length" truncation must be rejected even if text parses as JSON.
            ssePayload.set("data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"length\"}]}\n\ndata: [DONE]\n\n");
            Exception lengthCut = assertThrows(IOException.class, () -> NativeChatModels.call(
                    root, openAi, "return json", "system", List.of(), schema, Duration.ofSeconds(5), 4096));
            assertTrue(lengthCut.getMessage().contains("TRUNCATED")
                    || lengthCut.getMessage().contains("truncated=finish_reason:length"), lengthCut.getMessage());

            // 4. OpenAI Responses API: response.incomplete and EOF without response.completed must be rejected.
            ai.kompile.cli.main.auth.CredentialStore.create().put(
                    ai.kompile.cli.main.chat.config.ChatConfig.OPENAI_SUBSCRIPTION_ROUTE,
                    ai.kompile.cli.common.auth.ManagedCredential.oauth(
                            "codex-access", "codex-refresh",
                            System.currentTimeMillis() + 3_600_000L,
                            Map.of("accountId", "account-strict")));
            Path configPath = Files.createDirectories(root.resolve(".kompile")).resolve("chat-config.json");
            mapper.writeValue(configPath.toFile(), Map.of(
                    "provider", "openai-codex",
                    "model", "gpt-5.4",
                    "baseUrl", "http://127.0.0.1:" + responsesServer.getAddress().getPort()));
            NativeChatModels.Selection codex = NativeChatModels.resolve(root, "openai-codex", "gpt-5.4");

            ssePayload.set("data: {\"type\":\"response.output_text.delta\",\"output_index\":0,\"delta\":\"{\\\"ok\\\":true}\"}\n\n"
                    + "data: {\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\","
                    + "\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}\n\n");
            Exception incomplete = assertThrows(IOException.class, () -> NativeChatModels.call(
                    root, codex, "return json", "system", List.of(), schema, Duration.ofSeconds(5), 4096));
            assertTrue(incomplete.getMessage().contains("TRUNCATED")
                    || incomplete.getMessage().contains("truncated=finish_reason:length"), incomplete.getMessage());

            ssePayload.set("data: {\"type\":\"response.output_text.delta\",\"output_index\":0,\"delta\":\"{\\\"ok\\\":true}\"}\n\n");
            Exception eofWithoutCompleted = assertThrows(IOException.class, () -> NativeChatModels.call(
                    root, codex, "return json", "system", List.of(), schema, Duration.ofSeconds(5), 4096));
            assertTrue(eofWithoutCompleted.getMessage().contains("noTerminalStreamEvent=true"),
                    eofWithoutCompleted.getMessage());
        } finally {
            chatServer.stop(0);
            responsesServer.stop(0);
        }
    }

    @Test
    void streamOneShotJsonPropagatesPerformanceRequestTokenUsageAndNamedCredentialWithPromptCache() throws Exception {
        List<String> authHeaders = new CopyOnWriteArrayList<>();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = server(exchange -> {
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            bodies.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange,
                    "data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}],"
                            + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":25,\"total_tokens\":145,"
                            + "\"prompt_tokens_details\":{\"cached_tokens\":80},"
                            + "\"completion_tokens_details\":{\"reasoning_tokens\":10}}}\n\n"
                            + "data: [DONE]\n\n");
        });
        try {
            configure("openai", url(server));
            ai.kompile.cli.main.auth.CredentialStore store = ai.kompile.cli.main.auth.CredentialStore.create();
            store.putApiKey("openai", "reader-named", "sk-named-key-999", false);

            NativeChatModels.Selection selected = NativeChatModels.resolve(
                    root, "openai", "gpt-5.4", null, "long", "reader-named");
            JsonNode schema = mapper.readTree(
                    "{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}},\"required\":[\"ok\"],\"additionalProperties\":false}");

            PipelineTokenUsage usage = new PipelineTokenUsage();
            NativePipelinePerformanceV1 perf = new NativePipelinePerformanceV1();
            AtomicReference<NativePipelinePerformanceV1.RequestTracker> trackerRef = new AtomicReference<>();

            String answer = NativeChatModels.call(
                    root, selected, "check", "system", List.of(), schema,
                    Duration.ofSeconds(5), 4096, null, "reader:novel-77",
                    (streamResult, tracker) -> {
                        usage.record(streamResult);
                        perf.record(tracker);
                        trackerRef.set(tracker);
                    });

            assertEquals("{\"ok\":true}", answer);
            assertEquals(1, authHeaders.size());
            assertEquals("Bearer sk-named-key-999", authHeaders.get(0),
                    "request-scoped credentialName must select the named host credential");
            assertTrue(bodies.get(0).path("prompt_cache_key").asText().contains("reader:novel-77"));
            assertEquals("24h", bodies.get(0).path("prompt_cache_retention").asText());

            NativePipelinePerformanceV1.RequestTracker tracker = trackerRef.get();
            assertNotNull(tracker);
            assertTrue(tracker.wireRequestBuilt(), "streamOneShotJson must propagate pipelinePerformanceRequest");
            assertTrue(tracker.responseFormatSent());
            assertTrue(tracker.promptCacheKeySent());
            assertEquals("24h", tracker.promptCacheRetentionSent());
            assertEquals(120L, usage.totalInputTokens());
            assertEquals(80L, usage.cacheReadTokens());
            assertEquals(25L, usage.outputTokens());
            assertEquals(10L, usage.reasoningTokens());
            assertFalse(usage.usageTruncated());
            assertEquals(1, perf.toMap().get("schemaVersion"));
            assertEquals(1, perf.toMap().get("callCount"));

            assertThrows(IOException.class, () -> NativeChatModels.resolve(
                    root, "openai", "gpt-5.4", null, "long", "does-not-exist"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void zaiSchemaWithImageAttachmentIsAcceptedForMultimodalStructuredOutput() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer server = server(exchange -> {
            JsonNode captured = mapper.readTree(exchange.getRequestBody());
            requests.add(captured);
            respond(exchange, chatResponse("{\"ocr\":\"ok\"}"));
        });
        try {
            configure("zai", url(server));
            String result = NativeChatModels.call(root,
                    NativeChatModels.resolve(root, null, null),
                    "extract the table", "ocr assistant",
                    List.of(new AttachmentInput(
                            "page.png", "image/png", true, "aWNvbi1ieXRlcw==", null)),
                    mapper.readTree("{\"type\":\"object\",\"properties\":{\"ocr\":{\"type\":\"string\"}}}"),
                    Duration.ofSeconds(2), 4096);
            assertEquals("{\"ocr\":\"ok\"}", result);
            JsonNode request = requests.get(0);
            assertFalse(request.has("response_format"), request.toString());
            assertTrue(request.path("messages").path(0).path("content").asText()
                    .contains("single JSON object"), request.toString());
            assertEquals("image_url", request.path("messages").path(1).path("content")
                    .path(0).path("type").asText());
        } finally { server.stop(0); }
    }

    @Test
    void documentBindingWinsOverDefaultAndCredentialsCannotBeInline() throws Exception {
        configure("custom", "http://127.0.0.1:1/v1");
        var pipeline = new LocalCrawlCapabilities.ResolvedPipeline("inline", "CHAT_MODEL", "text", "no-op", 0, 0,
                Map.of("modelBindings", Map.of("default", "bound"), "modelDefinitions", Map.of("bound",
                        Map.of("source", "chat", "provider", "claude", "modelId", "bound-model"))),
                Map.of("type", "CHAT_MODEL", "provider", "custom", "modelId", "default-model",
                        "modelBindings", Map.of("default", "stale-default")));
        Map<String, Object> preview = ChatModelPipelineRunner.previewSelection(root, pipeline);
        assertEquals("anthropic", preview.get("provider"));
        assertEquals("bound-model", preview.get("model"));
        assertThrows(IOException.class, () -> NativeChatModels.rejectInlineCredentials(Map.of("provider", Map.of("apiKey", "secret"))));
        assertDoesNotThrow(() -> NativeChatModels.rejectInlineCredentials(Map.of("jsonSchema", Map.of("properties", Map.of("token", Map.of("type", "string"))))));
    }

    @Test
    void shorthandModelReferencesUseTheirProviderAndUnsupportedDocumentContractsFailClosed() throws Exception {
        configure("custom", "http://127.0.0.1:1/v1");
        for (String shorthand : List.of("modelId", "modelSetId", "vlmModel")) {
            var pipeline = new LocalCrawlCapabilities.ResolvedPipeline("inline", "CHAT_MODEL", "text", "no-op", 0, 0,
                    Map.of(shorthand, "ref", "modelDefinitions", Map.of("ref",
                            Map.of("source", "chat", "provider", "claude", "modelId", "actual-model"))),
                    Map.of("type", "CHAT_MODEL"));
            assertEquals("anthropic", ChatModelPipelineRunner.previewSelection(root, pipeline).get("provider"));
            assertEquals("actual-model", ChatModelPipelineRunner.previewSelection(root, pipeline).get("model"));
        }
        for (String field : List.of("tools", "pipelineDefinition", "modelRuntime", "requiredToolChoice")) {
            var pipeline = new LocalCrawlCapabilities.ResolvedPipeline("inline", "CHAT_MODEL", "text", "no-op", 0, 0,
                    Map.of(), Map.of("type", "CHAT_MODEL", field, Map.of()));
            assertThrows(IOException.class, () -> ChatModelPipelineRunner.extractText(root, "hello", pipeline, null));
        }
    }

    @Test
    void reusesSavedChatProfileAndInfersStoredOAuthRoutesWithoutNetwork() throws Exception {
        // Active config is anthropic, but a saved custom profile exists in ~/.kompile/chat-profiles.json.
        configure("anthropic", "https://api.anthropic.com");
        ai.kompile.cli.main.chat.config.ChatConfig customCfg =
                new ai.kompile.cli.main.chat.config.ChatConfig("custom", null, "profile-model", "http://127.0.0.1:9999/v1");
        customCfg.setChatMode("standard");
        ai.kompile.cli.main.chat.config.ChatProfiles.save(
                root, ai.kompile.cli.main.chat.config.ChatProfiles.capture("local-vllm", customCfg), true);

        NativeChatModels.Selection custom = NativeChatModels.resolve(root, "custom", null);
        assertEquals("custom", custom.provider());
        assertEquals("profile-model", custom.model());

        // Stored Kompile OAuth credentials in ~/.kompile/auth.json are inferred automatically
        // when switching to openai or gemini without an API key.
        ai.kompile.cli.main.auth.CredentialStore store = ai.kompile.cli.main.auth.CredentialStore.create();
        long futureExpiry = System.currentTimeMillis() + 3_600_000L;
        store.putOAuth(ai.kompile.cli.main.chat.config.ChatConfig.OPENAI_SUBSCRIPTION_ROUTE,
                "access-codex", "refresh-codex", futureExpiry);
        store.putOAuth(ai.kompile.cli.main.auth.oauth.GeminiCodeAssistOAuthFlow.PROVIDER_ID,
                "access-google", "refresh-google", futureExpiry);

        if (System.getenv("OPENAI_API_KEY") == null || System.getenv("OPENAI_API_KEY").isBlank()) {
            NativeChatModels.Selection openAiOAuth = NativeChatModels.resolve(root, "openai", "gpt-5.4");
            assertEquals("OPENAI_RESPONSES", openAiOAuth.preview().get("protocol"));
        }
        if ((System.getenv("GEMINI_API_KEY") == null || System.getenv("GEMINI_API_KEY").isBlank())
                && (System.getenv("GOOGLE_API_KEY") == null || System.getenv("GOOGLE_API_KEY").isBlank())) {
            NativeChatModels.Selection geminiOAuth = NativeChatModels.resolve(root, "gemini", "gemini-2.5-pro");
            assertEquals("CODE_ASSIST", geminiOAuth.preview().get("protocol"));
            assertDoesNotThrow(() -> geminiOAuth.requireSupported("image"));
            assertDoesNotThrow(() -> geminiOAuth.requireSupported("pdf"));
        }
        // Explicit gemini-code-assist always resolves to CODE_ASSIST and supports image/pdf.
        NativeChatModels.Selection codeAssist = NativeChatModels.resolve(
                root, ai.kompile.cli.main.chat.config.ChatConfig.GEMINI_CODE_ASSIST, "gemini-2.5-pro");
        assertEquals("CODE_ASSIST", codeAssist.preview().get("protocol"));
        assertDoesNotThrow(() -> codeAssist.requireSupported("image"));
        assertDoesNotThrow(() -> codeAssist.requireSupported("pdf"));
    }

    @Test
    void promptCacheKeyPropagatesAcrossStreamChatAndStreamOneShotJsonForOpenAiAndCodex() throws Exception {
        List<JsonNode> openAiRequests = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer openAiServer = server(exchange -> {
            openAiRequests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, chatResponse("{\"ok\":true}"));
        });
        List<JsonNode> codexRequests = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer codexServer = server(exchange -> {
            codexRequests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange,
                    "data: {\"type\":\"response.output_text.delta\",\"output_index\":0,\"delta\":\"{\\\"ok\\\":true}\"}\n\n"
                            + "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\","
                            + "\"usage\":{\"input_tokens\":100,\"output_tokens\":10,"
                            + "\"input_tokens_details\":{\"cached_tokens\":80}}}}\n\n");
        });
        try {
            JsonNode schema = mapper.readTree(
                    "{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}},\"required\":[\"ok\"],\"additionalProperties\":false}");

            // 1. OpenAI (Chat Completions): streamChat + streamOneShotJson + omitted/blank backwards compatibility
            configure("openai", url(openAiServer));
            NativeChatModels.Selection openAiLong = NativeChatModels.resolve(root, "openai", "gpt-5.4", null, "long");
            NativeChatModels.Selection openAiShort = NativeChatModels.resolve(root, "openai", "gpt-5.4", null, "short");

            NativeChatModels.call(root, openAiLong, "chapter 1", "system", List.of(), null,
                    Duration.ofSeconds(5), 4096, null, "reader:pipe1:novel-42");
            NativeChatModels.call(root, openAiShort, "chapter 2", "system", List.of(), schema,
                    Duration.ofSeconds(5), 4096, null, "reader:pipe1:novel-42");
            NativeChatModels.call(root, openAiLong, "no key", "system", List.of(), null,
                    Duration.ofSeconds(5), 4096, null, null);
            NativeChatModels.call(root, openAiLong, "blank key", "system", List.of(), schema,
                    Duration.ofSeconds(5), 4096, null, "   ");

            assertEquals(4, openAiRequests.size());
            assertEquals("reader:pipe1:novel-42", openAiRequests.get(0).path("prompt_cache_key").asText());
            assertEquals("24h", openAiRequests.get(0).path("prompt_cache_retention").asText());
            String oneShotOpenAiKey = openAiRequests.get(1).path("prompt_cache_key").asText();
            assertFalse(oneShotOpenAiKey.isBlank());
            assertTrue(oneShotOpenAiKey.length() <= NativeChatModels.PROMPT_CACHE_KEY_MAX_CHARS);
            assertTrue(oneShotOpenAiKey.contains("reader:pipe1:novel-42"));
            assertEquals("in_memory", openAiRequests.get(1).path("prompt_cache_retention").asText());
            assertFalse(openAiRequests.get(2).has("prompt_cache_key"), "omitted key must omit prompt_cache_key");
            assertFalse(openAiRequests.get(3).has("prompt_cache_key"), "blank key must omit prompt_cache_key");

            // 2. Keys > 64 chars (and 57-64 char keys on streamOneShotJson) hash deterministically without collisions
            String longPrefix = "reader:" + "a".repeat(55) + ":novel-";
            NativeChatModels.call(root, openAiLong, "ch1", "system", List.of(), null,
                    Duration.ofSeconds(5), 4096, null, longPrefix + "1");
            NativeChatModels.call(root, openAiLong, "ch2", "system", List.of(), null,
                    Duration.ofSeconds(5), 4096, null, longPrefix + "1");
            NativeChatModels.call(root, openAiLong, "ch3", "system", List.of(), null,
                    Duration.ofSeconds(5), 4096, null, longPrefix + "2");
            String chatHash1a = openAiRequests.get(4).path("prompt_cache_key").asText();
            String chatHash1b = openAiRequests.get(5).path("prompt_cache_key").asText();
            String chatHash2 = openAiRequests.get(6).path("prompt_cache_key").asText();
            assertEquals(NativeChatModels.PROMPT_CACHE_KEY_MAX_CHARS, chatHash1a.length());
            assertEquals(chatHash1a, chatHash1b, "identical long keys must hash deterministically");
            assertNotEquals(chatHash1a, chatHash2, "distinct long keys sharing a prefix must not collide");

            String mediumPrefix = "reader:" + "b".repeat(49) + ":n"; // 58 chars (>56 pre-prefix budget, <=64)
            NativeChatModels.call(root, openAiLong, "j1", "system", List.of(), schema,
                    Duration.ofSeconds(5), 4096, null, mediumPrefix + "1");
            NativeChatModels.call(root, openAiLong, "j2", "system", List.of(), schema,
                    Duration.ofSeconds(5), 4096, null, mediumPrefix + "1");
            NativeChatModels.call(root, openAiLong, "j3", "system", List.of(), schema,
                    Duration.ofSeconds(5), 4096, null, mediumPrefix + "2");
            String jsonHash1a = openAiRequests.get(7).path("prompt_cache_key").asText();
            String jsonHash1b = openAiRequests.get(8).path("prompt_cache_key").asText();
            String jsonHash2 = openAiRequests.get(9).path("prompt_cache_key").asText();
            assertTrue(jsonHash1a.length() <= NativeChatModels.PROMPT_CACHE_KEY_MAX_CHARS);
            assertEquals(jsonHash1a, jsonHash1b);
            assertNotEquals(jsonHash1a, jsonHash2, "streamOneShotJson keys >56 chars must not collide under utility: prefix");

            // 3. OpenAI-Codex (Responses API): prompt_cache_key sent on both streamChat & streamOneShotJson,
            //    and prompt_cache_retention / prompt_cache_options are NEVER emitted.
            ai.kompile.cli.main.auth.CredentialStore.create().put(
                    ai.kompile.cli.main.chat.config.ChatConfig.OPENAI_SUBSCRIPTION_ROUTE,
                    ai.kompile.cli.common.auth.ManagedCredential.oauth(
                            "codex-access", "codex-refresh",
                            System.currentTimeMillis() + 3_600_000L,
                            Map.of("accountId", "account-123")));
            Path configPath = Files.createDirectories(root.resolve(".kompile")).resolve("chat-config.json");
            mapper.writeValue(configPath.toFile(), Map.of(
                    "provider", "openai-codex",
                    "model", "gpt-5.4",
                    "baseUrl", "http://127.0.0.1:" + codexServer.getAddress().getPort()));
            NativeChatModels.Selection codex = NativeChatModels.resolve(root, "openai-codex", "gpt-5.4", null, "long");

            NativeChatModels.call(root, codex, "codex chat", "system", List.of(), null,
                    Duration.ofSeconds(5), 4096, null, "reader:codex:novel-9");
            NativeChatModels.call(root, codex, "codex json", "system", List.of(), schema,
                    Duration.ofSeconds(5), 4096, null, "reader:codex:novel-9");
            NativeChatModels.call(root, codex, "codex no key", "system", List.of(), schema,
                    Duration.ofSeconds(5), 4096, null, null);

            assertEquals(3, codexRequests.size());
            assertEquals("reader:codex:novel-9", codexRequests.get(0).path("prompt_cache_key").asText());
            assertFalse(codexRequests.get(0).has("prompt_cache_retention"));
            assertFalse(codexRequests.get(0).has("prompt_cache_options"));
            String codexJsonKey = codexRequests.get(1).path("prompt_cache_key").asText();
            assertFalse(codexJsonKey.isBlank());
            assertTrue(codexJsonKey.length() <= NativeChatModels.PROMPT_CACHE_KEY_MAX_CHARS);
            assertTrue(codexJsonKey.contains("reader:codex:novel-9"));
            assertFalse(codexRequests.get(1).has("prompt_cache_retention"));
            assertFalse(codexRequests.get(1).has("prompt_cache_options"));
            assertFalse(codexRequests.get(2).has("prompt_cache_key"));
        } finally {
            openAiServer.stop(0);
            codexServer.stop(0);
        }
    }

    @Test
    void promptCacheKeyPropagatesToProviderSessionHeadersAndRespectsRetentionNone() throws Exception {
        List<String> openRouterHeaders = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<JsonNode> openRouterRequests = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer server = server(exchange -> {
            openRouterHeaders.add(exchange.getRequestHeaders().getFirst("x-session-id"));
            openRouterRequests.add(mapper.readTree(exchange.getRequestBody()));
            respond(exchange, chatResponse("ok"));
        });
        try {
            configure("openrouter", url(server));
            NativeChatModels.Selection active = NativeChatModels.resolve(root, "openrouter", "openai/gpt-5.4", null, "short");
            NativeChatModels.Selection disabled = NativeChatModels.resolve(root, "openrouter", "openai/gpt-5.4", null, "none");

            NativeChatModels.call(root, active, "hello", "system", List.of(), null,
                    Duration.ofSeconds(5), 4096, null, "reader:or:novel-7");
            NativeChatModels.call(root, disabled, "hello", "system", List.of(), null,
                    Duration.ofSeconds(5), 4096, null, "reader:or:novel-7");

            assertEquals(2, openRouterRequests.size());
            assertEquals("reader:or:novel-7", openRouterHeaders.get(0));
            assertNull(openRouterHeaders.get(1), "promptCacheRetention=none must suppress session affinity headers");
            assertThrows(IllegalArgumentException.class,
                    () -> NativeChatModels.resolve(root, "openrouter", "openai/gpt-5.4", null, "invalid"));
        } finally {
            server.stop(0);
        }
    }

    private Path configure(String provider, String baseUrl) throws Exception {
        Path path = Files.createDirectories(root.resolve(".kompile")).resolve("chat-config.json");
        // Deliberately legacy/in-memory auth: the resolver must not migrate this into the user's store.
        mapper.writeValue(path.toFile(), Map.of("provider", provider, "model", "configured-model",
                "baseUrl", baseUrl, "apiKey", "fixture-secret"));
        return path;
    }

    private HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private String url(HttpServer server) { return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"; }
    private String chatResponse(String text) throws IOException {
        return "data: {\"choices\":[{\"delta\":{\"content\":" + mapper.writeValueAsString(text)
                + "},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
    }
    private void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }
}
