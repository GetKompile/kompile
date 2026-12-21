package ai.kompile.app.subprocess;

import ai.kompile.app.llm.pipeline.LoadRequest;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.core.llm.StructuredChatLanguageModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServingSubprocessHttpServerTest {

    private final ObjectMapper objectMapper = JsonUtils.newStandardMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private ServingSubprocessHttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void exposesTheFiveControllerContracts() throws Exception {
        RecordingApi api = new RecordingApi();
        start(api, 1024, 4096);

        HttpResponse<String> load = request(
                "POST",
                "/api/llm/load",
                "{\"modelId\":\"trace-model\",\"stagingUrl\":\"http://staging\",\"options\":{\"maxTokens\":64}}");
        assertEquals(202, load.statusCode());
        assertEquals("trace-model", objectMapper.readTree(load.body()).get("modelId").asText());
        assertNotNull(api.loadedRequest);
        assertEquals("http://staging", api.loadedRequest.getStagingUrl());
        assertEquals(64, api.loadedRequest.getOptions().get("maxTokens"));

        HttpResponse<String> status = request("GET", "/api/llm/status", null);
        assertEquals(200, status.statusCode());
        assertEquals("direct", objectMapper.readTree(status.body()).get("mode").asText());
        assertEquals("preserved", status.headers().firstValue("X-Serving-Test").orElseThrow());

        HttpResponse<String> generate = request(
                "POST",
                "/api/llm/generate",
                "{\"prompt\":\"hello native serving\",\"maxTokens\":16}");
        assertEquals(200, generate.statusCode());
        assertEquals("hello native serving", objectMapper.readTree(generate.body()).get("prompt").asText());
        assertEquals(16, api.generateRequest.get("maxTokens"));

        HttpResponse<String> chat = request(
                "POST",
                "/api/llm/chat",
                "{\"request\":{\"messages\":[{\"role\":\"user\",\"content\":\"extract\"}],"
                        + "\"tools\":[],\"addGenerationPrompt\":true,"
                        + "\"toolDefinitionFormat\":\"FLAT\",\"toolCallFormat\":\"NATIVE\"},"
                        + "\"maxTokens\":32}");
        assertEquals(200, chat.statusCode());
        assertEquals(32, api.chatRequest.get("maxTokens"));

        HttpResponse<String> unload = request("POST", "/api/llm/unload", "");
        assertEquals(200, unload.statusCode());
        assertEquals(true, objectMapper.readTree(unload.body()).get("unloaded").asBoolean());

        HttpResponse<String> health = request("GET", "/health", null);
        assertEquals(200, health.statusCode());
        assertEquals("ok", objectMapper.readTree(health.body()).get("status").asText());
    }

    @Test
    void enforcesExactPathsMethodsAndNoWildcardCors() throws Exception {
        start(new RecordingApi(), 1024, 4096);

        HttpResponse<String> wrongMethod = request("GET", "/api/llm/load", null);
        assertEquals(405, wrongMethod.statusCode());
        assertEquals("POST, OPTIONS", wrongMethod.headers().firstValue("Allow").orElseThrow());

        HttpResponse<String> wrongHealthMethod = request("POST", "/health", "{}");
        assertEquals(405, wrongHealthMethod.statusCode());
        assertEquals("GET, OPTIONS", wrongHealthMethod.headers().firstValue("Allow").orElseThrow());

        HttpResponse<String> nestedHealthPath = request("GET", "/health/extra", null);
        assertEquals(404, nestedHealthPath.statusCode());

        HttpResponse<String> nestedPath = request("POST", "/api/llm/load/extra", "{}");
        assertEquals(404, nestedPath.statusCode());

        HttpResponse<String> options = request("OPTIONS", "/api/llm/generate", null);
        assertEquals(204, options.statusCode());
        assertEquals(true, options.headers().firstValue("Access-Control-Allow-Origin").isEmpty());

        HttpResponse<String> nestedOptions = request("OPTIONS", "/api/llm/generate/extra", null);
        assertEquals(404, nestedOptions.statusCode());
    }

    @Test
    void rejectsMalformedAndOversizedRequests() throws Exception {
        start(new RecordingApi(), 32, 4096);

        HttpResponse<String> malformed = request("POST", "/api/llm/generate", "{");
        assertEquals(400, malformed.statusCode());
        assertEquals("invalid JSON request", objectMapper.readTree(malformed.body()).get("error").asText());

        String oversizedBody = "{\"prompt\":\"" + "x".repeat(100) + "\"}";
        HttpResponse<String> oversized = request("POST", "/api/llm/generate", oversizedBody);
        assertEquals(413, oversized.statusCode());
        assertEquals("request exceeds byte limit",
                objectMapper.readTree(oversized.body()).get("error").asText());
    }

    @Test
    void admitsAChatRequestCarryingTheFullImageAllowanceByDefault() throws Exception {
        RecordingApi api = new RecordingApi();
        start(api, ServingSubprocessHttpServer.DEFAULT_MAX_REQUEST_BYTES, 4096);

        // Every image the contract allows, each at the per-image limit, beside a long turn.
        String image = "A".repeat(Math.toIntExact(
                (StructuredChatLanguageModel.MAX_INLINE_IMAGE_BYTES + 2L) / 3L * 4L));
        StringBuilder body = new StringBuilder("{\"request\":{\"messages\":[{\"role\":\"user\",")
                .append("\"content\":\"").append("x".repeat(2 * 1024 * 1024)).append("\",\"images\":[");
        for (int i = 0; i < StructuredChatLanguageModel.MAX_INLINE_IMAGES_PER_REQUEST; i++) {
            body.append(i == 0 ? "" : ",")
                    .append("{\"mimeType\":\"image/png\",\"base64Data\":\"").append(image).append("\"}");
        }
        body.append("]}]},\"maxTokens\":512}");

        HttpResponse<String> chat = request("POST", "/api/llm/chat", body.toString());
        assertEquals(200, chat.statusCode());
        assertEquals(512, api.chatRequest.get("maxTokens"));
        JsonNode images = objectMapper.<JsonNode>valueToTree(api.chatRequest)
                .at("/request/messages/0/images");
        assertEquals(StructuredChatLanguageModel.MAX_INLINE_IMAGES_PER_REQUEST, images.size());
    }

    @Test
    void refusesABodyDeclaredBeyondTheDefaultLimitWithoutReadingIt() throws Exception {
        start(new RecordingApi(), ServingSubprocessHttpServer.DEFAULT_MAX_REQUEST_BYTES, 4096);

        // The declared length alone is refused, so the body never has to be sent.
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("POST /api/llm/chat HTTP/1.1\r\n"
                    + "Host: 127.0.0.1\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + (ServingSubprocessHttpServer.DEFAULT_MAX_REQUEST_BYTES + 1)
                    + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String statusLine = new BufferedReader(new InputStreamReader(
                    socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertTrue(statusLine != null && statusLine.startsWith("HTTP/1.1 413"), statusLine);
        }
    }

    @Test
    void rejectsMissingOrUnsupportedJsonContentTypes() throws Exception {
        start(new RecordingApi(), 1024, 4096);

        HttpResponse<String> missing = request(
                "POST", "/api/llm/generate", "{}", null);
        assertEquals(415, missing.statusCode());

        HttpResponse<String> text = request(
                "POST", "/api/llm/load", "{}", "text/plain");
        assertEquals(415, text.statusCode());

        HttpResponse<String> vendorJson = request(
                "POST", "/api/llm/generate", "{\"prompt\":\"ok\"}", "application/problem+json");
        assertEquals(200, vendorJson.statusCode());
    }

    @Test
    void capsSerializedResponses() throws Exception {
        start(new RecordingApi(), 1024, 8);

        HttpResponse<String> response = request("GET", "/api/llm/status", null);
        assertEquals(507, response.statusCode());
        assertEquals("", response.body());
        assertEquals(true, response.headers().firstValue("Content-Type").isEmpty());
    }

    @Test
    void abortsSerializationAsSoonAsTheResponseLimitIsCrossed() throws Exception {
        AtomicInteger valuesSerialized = new AtomicInteger();
        RecordingApi api = new RecordingApi() {
            @Override
            public ResponseEntity<Map<String, Object>> status() {
                return ResponseEntity.ok(Map.of(
                        "values", new CountingIterable(valuesSerialized, 1_000_000)));
            }
        };
        start(api, 1024, 128);

        HttpResponse<String> response = request("GET", "/api/llm/status", null);
        assertEquals(507, response.statusCode());
        assertEquals("response exceeds byte limit",
                objectMapper.readTree(response.body()).get("error").asText());
        // Jackson has a fixed internal generator buffer, so it may pull several
        // hundred values before the capped output stream sees a flush. It must
        // still stop far short of walking the million-item source.
        assertEquals(true, valuesSerialized.get() < 10_000);
    }

    @Test
    void streamsSseDeltasAndSupportsCancelEndpoint() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        RecordingApi api = new RecordingApi() {
            @Override
            public ResponseEntity<Map<String, Object>> chatStream(
                    Map<String, Object> request, Consumer<String> deltaConsumer) {
                deltaConsumer.accept("Hel");
                deltaConsumer.accept("lo!");
                return ResponseEntity.ok(Map.of(
                        "rawText", "Hello!",
                        "content", "Hello!",
                        "finishReason", "completed",
                        "promptTokens", 12,
                        "completionTokens", 2,
                        "totalTokens", 14));
            }

            @Override
            public ResponseEntity<Map<String, Object>> cancel() {
                cancelled.set(true);
                return ResponseEntity.ok(Map.of("cancelled", true));
            }
        };
        start(api, 1024 * 1024, 65536);

        HttpResponse<String> streamResp = request(
                "POST",
                "/api/llm/chat/stream",
                "{\"request\":{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]},\"maxTokens\":16}");
        assertEquals(200, streamResp.statusCode());
        assertTrue(streamResp.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
        String body = streamResp.body();
        assertTrue(body.contains("event: delta\ndata: {\"text\":\"Hel\"}"), body);
        assertTrue(body.contains("event: delta\ndata: {\"text\":\"lo!\"}"), body);
        assertTrue(body.contains("event: done\ndata: "), body);
        assertTrue(body.contains("\"completionTokens\":2"), body);

        HttpResponse<String> cancelResp = request("POST", "/api/llm/cancel", "");
        assertEquals(200, cancelResp.statusCode());
        assertTrue(cancelled.get());
        assertEquals(true, objectMapper.readTree(cancelResp.body()).path("cancelled").asBoolean());
    }

    @Test
    void metricsEndpointReturnsPrometheusTextFormat() throws Exception {
        RecordingApi api = new RecordingApi() {
            @Override
            public String metrics() {
                return "# TYPE kompile_llm_kv_pool_utilization gauge\n"
                        + "kompile_llm_kv_pool_utilization{model=\"m1\"} 0.2500\n";
            }
        };
        start(api, 1024L * 1024L, 1024L * 1024L);

        HttpResponse<String> resp = request("GET", "/metrics", null, null);
        assertEquals(200, resp.statusCode());
        assertTrue(resp.headers().firstValue("Content-Type").orElse("").contains("text/plain"));
        assertTrue(resp.body().contains("kompile_llm_kv_pool_utilization{model=\"m1\"} 0.2500"), resp.body());
    }

    @Test
    void controlEndpointsStayResponsiveWhenInferencePoolIsSaturatedAndOverflowReturns429() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        RecordingApi api = new RecordingApi() {
            @Override
            public ResponseEntity<Map<String, Object>> generate(Map<String, Object> request) {
                entered.countDown();
                try {
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ResponseEntity.ok(Map.of("ok", true));
            }
        };
        server = ServingSubprocessHttpServer.start(
                "127.0.0.1", 0, objectMapper, api, 1024 * 1024, 65536, 1, 1);

        java.util.concurrent.ExecutorService callers = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            var first = callers.submit(() -> request("POST", "/api/llm/generate", "{\"prompt\":\"one\"}"));
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "first inference request should occupy the single inference worker");

            // Fill the single queue slot and overflow it using async futures so the test thread never blocks.
            var second = callers.submit(() -> request("POST", "/api/llm/generate", "{\"prompt\":\"two\"}"));
            var third = callers.submit(() -> request("POST", "/api/llm/generate", "{\"prompt\":\"three\"}"));

            // One of second/third takes the 1 queue slot and the other must immediately receive HTTP 429.
            HttpResponse<String> overflow = null;
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline && overflow == null) {
                if (second.isDone()) {
                    overflow = second.get();
                } else if (third.isDone()) {
                    overflow = third.get();
                } else {
                    Thread.sleep(20);
                }
            }
            assertNotNull(overflow, "overflowing inference queue must return HTTP 429 immediately");
            assertEquals(429, overflow.statusCode());
            assertTrue(objectMapper.readTree(overflow.body()).path("error").asText().contains("queue full"));

            // Control-plane probes (/health and /api/llm/status) must stay responsive while inference is saturated!
            HttpResponse<String> health = request("GET", "/health", null, null);
            assertEquals(200, health.statusCode());
            assertEquals("ok", objectMapper.readTree(health.body()).path("status").asText());

            HttpResponse<String> status = request("GET", "/api/llm/status", null, null);
            assertEquals(200, status.statusCode());
            assertEquals("direct", objectMapper.readTree(status.body()).path("mode").asText());

            release.countDown();
            assertEquals(200, first.get(5, java.util.concurrent.TimeUnit.SECONDS).statusCode());
            int s2 = second.get(5, java.util.concurrent.TimeUnit.SECONDS).statusCode();
            int s3 = third.get(5, java.util.concurrent.TimeUnit.SECONDS).statusCode();
            assertTrue((s2 == 200 && s3 == 429) || (s2 == 429 && s3 == 200),
                    "expected one queued 200 and one rejected 429, got " + s2 + " and " + s3);
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    private void start(
            ServingSubprocessHttpServer.Api api,
            long maxRequestBytes,
            long maxResponseBytes) throws Exception {
        server = ServingSubprocessHttpServer.start(
                "127.0.0.1",
                0,
                objectMapper,
                api,
                maxRequestBytes,
                maxResponseBytes,
                2,
                4);
    }

    private HttpResponse<String> request(String method, String path, String body) throws Exception {
        return request(method, path, body, "application/json");
    }

    private HttpResponse<String> request(
            String method,
            String path,
            String body,
            String contentType) throws Exception {
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, publisher);
        if (contentType != null) {
            requestBuilder.header("Content-Type", contentType);
        }
        return httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static class RecordingApi implements ServingSubprocessHttpServer.Api {
        private LoadRequest loadedRequest;
        private Map<String, Object> generateRequest;
        private Map<String, Object> chatRequest;

        @Override
        public ResponseEntity<Map<String, Object>> load(LoadRequest request) {
            loadedRequest = request;
            return ResponseEntity.status(202).body(Map.of(
                    "loaded", true,
                    "modelId", request.getModelId(),
                    "options", request.getOptions()));
        }

        @Override
        public ResponseEntity<Map<String, Object>> status() {
            return ResponseEntity.ok()
                    .header("X-Serving-Test", "preserved")
                    .body(Map.of("mode", "direct", "loaded", false));
        }

        @Override
        public ResponseEntity<Map<String, Object>> generate(Map<String, Object> request) {
            generateRequest = request;
            return ResponseEntity.ok(Map.of("prompt", request.get("prompt")));
        }

        @Override
        public ResponseEntity<Map<String, Object>> chat(Map<String, Object> request) {
            chatRequest = request;
            return ResponseEntity.ok(Map.of("finishReason", "completed"));
        }

        @Override
        public ResponseEntity<Map<String, Object>> unload() {
            return ResponseEntity.ok(Map.of("unloaded", true));
        }
    }

    @Test
    void runtimeAdaptersCrudOverHttp() throws Exception {
        Map<String, Map<String, Object>> registered = new ConcurrentHashMap<>();
        start(new RecordingApi() {
            @Override
            public ResponseEntity<Map<String, Object>> listAdapters() {
                return ResponseEntity.ok(Map.of(
                        "success", true,
                        "count", registered.size(),
                        "adapters", new ArrayList<>(registered.values())));
            }

            @Override
            public ResponseEntity<Map<String, Object>> loadAdapter(Map<String, Object> request) {
                String id = String.valueOf(request.get("adapterId"));
                Map<String, Object> row = Map.of("adapterId", id, "path", String.valueOf(request.get("path")), "rank", 4);
                registered.put(id, row);
                return ResponseEntity.ok(Map.of("success", true, "adapter", row));
            }

            @Override
            public ResponseEntity<Map<String, Object>> deleteAdapter(String adapterId) {
                boolean removed = registered.remove(adapterId) != null;
                return ResponseEntity.ok(Map.of("success", true, "adapterId", adapterId, "removed", removed));
            }
        }, 4096, 4096);

        HttpResponse<String> initial = request("GET", "/api/llm/adapters", null, null);
        assertEquals(200, initial.statusCode());
        assertTrue(initial.body().contains("\"count\":0"), initial.body());

        HttpResponse<String> loaded = request(
                "POST", "/api/llm/adapters",
                "{\"adapterId\":\"tenant-a\",\"path\":\"/tmp/lora-a\"}",
                "application/json");
        assertEquals(200, loaded.statusCode());
        assertTrue(loaded.body().contains("\"adapterId\":\"tenant-a\""), loaded.body());

        HttpResponse<String> listed = request("GET", "/api/llm/adapters", null, null);
        assertEquals(200, listed.statusCode());
        assertTrue(listed.body().contains("\"count\":1"), listed.body());

        HttpResponse<String> deleted = request("DELETE", "/api/llm/adapters/tenant-a", null, null);
        assertEquals(200, deleted.statusCode());
        assertTrue(deleted.body().contains("\"removed\":true"), deleted.body());
    }

    private static final class CountingIterable implements Iterable<String> {
        private final AtomicInteger serialized;
        private final int size;

        private CountingIterable(AtomicInteger serialized, int size) {
            this.serialized = serialized;
            this.size = size;
        }

        @Override
        public Iterator<String> iterator() {
            return new Iterator<>() {
                private int index;

                @Override
                public boolean hasNext() {
                    return index < size;
                }

                @Override
                public String next() {
                    index++;
                    serialized.incrementAndGet();
                    return "bounded-response-value";
                }
            };
        }
    }
}
