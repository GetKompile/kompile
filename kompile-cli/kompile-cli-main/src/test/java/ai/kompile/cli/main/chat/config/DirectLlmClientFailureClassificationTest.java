package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static ai.kompile.cli.main.chat.config.FailureKind.*;

@TemporaryUserHome
class DirectLlmClientFailureClassificationTest {
    private static final ProviderConnectivityPolicy POLICY = new ProviderConnectivityPolicy(
            Duration.ofSeconds(1), Duration.ofSeconds(3), Duration.ofMillis(200),
            Duration.ofSeconds(1), 3, Duration.ofMillis(1), Duration.ofMillis(5));

    @Test
    void temporaryCredentialFailureDoesNotAskForLoginOrLeakCause() {
        ChatConfig config = new ChatConfig("openai", null, "test", "http://localhost:1") {
            @Override public OAuthProviderFlow.RequestAuth resolveRequestAuth() {
                throw new AuthenticationException("openai", new HttpTimeoutException("secret-token"));
            }
        };
        try (var client = new DirectLlmClient(config, new ObjectMapper(), POLICY)) {
            client.setOutputConsumer(ignored -> {});
            var result = client.streamChat("hello", "system", null, null);
            assertEquals(TEMPORARY, result.failureKind);
            assertFalse(result.text.contains("auth login"));
            assertFalse(result.text.contains("secret-token"));
        }
    }

    @Test
    void interruptedCredentialAccessIsNotRenderedAsAuthenticationRejectionOrRetried() {
        AtomicInteger attempts = new AtomicInteger();
        ChatConfig config = new ChatConfig("openai-codex", null, "test", "http://localhost:1") {
            @Override public OAuthProviderFlow.RequestAuth resolveRequestAuth() {
                attempts.incrementAndGet();
                throw new AuthenticationException("openai-codex",
                        new java.io.IOException("secret-token", new InterruptedException("secret-token")));
            }
        };
        try (var client = new DirectLlmClient(config, new ObjectMapper(), POLICY)) {
            client.setOutputConsumer(ignored -> {});
            var result = client.streamChat("hello", "system", null, null);
            assertEquals(CREDENTIAL_UNAVAILABLE, result.failureKind);
            assertEquals(1, attempts.get());
            assertTrue(result.failed);
            assertTrue(result.text.contains("interrupted"));
            assertFalse(result.text.contains("auth login"));
            assertFalse(result.text.contains("refresh"));
            assertFalse(result.text.contains("secret-token"));
        }
    }

    @Test
    void refreshTimeoutAfter401RemainsTemporary() throws Exception {
        try (var fixture = new Fixture("openai", 401, "{}", true)) {
            var result = fixture.run();
            assertEquals(TEMPORARY, result.failureKind);
            assertEquals(1, fixture.refreshes.get());
            assertEquals(1, fixture.requests.get());
            assertFalse(result.text.contains("auth login"));
            assertFalse(result.text.contains("secret-token"));
        }
    }

    @Test
    void permissionAndPolicy401sDoNotRefreshAndNeverReflectSecrets() throws Exception {
        for (String code : new String[]{"ip_not_authorized", "permission_error", "content_policy_violation"}) {
            try (var fixture = new Fixture("openai", 401,
                    "{\"error\":{\"code\":\"" + code + "\",\"message\":\"secret-token\"}}", false)) {
                var result = fixture.run();
                assertEquals(code.equals("content_policy_violation") ? REFUSAL : PERMISSION_DENIED, result.failureKind);
                assertEquals(0, fixture.refreshes.get());
                assertEquals(1, fixture.requests.get());
                assertFalse(result.text.contains("secret-token"));
                assertFalse(result.text.contains("auth login"));
            }
        }
    }

    @Test
    void quota429DoesNotEnterConnectivityRetries() throws Exception {
        try (var fixture = new Fixture("openai", 429, "{\"error\":{\"type\":\"insufficient_quota\"}}", false)) {
            assertEquals(QUOTA_EXHAUSTED, fixture.run().failureKind);
            assertEquals(1, fixture.requests.get());
            assertEquals(0, fixture.refreshes.get());
        }
    }

    @Test
    void httpFailuresRetainDiagnosticsAfterRetries() throws Exception {
        for (String provider : new String[]{"openai", "openai-codex", "anthropic"}) {
            try (var fixture = new Fixture(provider, 500,
                    "{\"error\":{\"message\":\"Server failed\",\"code\":\"internal_error\","
                            + "\"type\":\"server_error\",\"param\":\"input\"}}", false,
                    Map.of("X-Request-ID", "req-synthetic", "Set-Cookie", "private-cookie"))) {
                var result = fixture.run();
                assertTrue(result.failed);
                assertEquals(PROVIDER_ERROR, result.failureKind);
                assertEquals(500, result.failureStatusCode);
                assertEquals(result.text, result.failureMessage);
                assertTrue(result.text.contains("API error 500: Server failed"), result.text);
                assertTrue(result.text.contains("code=internal_error"));
                assertTrue(result.text.contains("type=server_error"));
                assertTrue(result.text.contains("param=input"));
                assertTrue(result.text.contains("request_id=req-synthetic"));
                assertFalse(result.text.contains("private-cookie"));
                assertEquals(POLICY.maxAttempts(), fixture.requests.get());
                assertEquals(0, fixture.refreshes.get());
            }
        }
    }

    @Test
    void zaiUsageLimitStopsAfterOneRequestAndExplainsQuota() throws Exception {
        for (String code : new String[]{"1113", "1308", "1309", "1310", "1314",
                "1316", "1317", "1318", "1319", "1320", "1321"}) {
            try (var fixture = new Fixture("zai", 429,
                    "{\"error\":{\"code\":\"" + code + "\"}}", false)) {
                var result = fixture.run();
                assertEquals(QUOTA_EXHAUSTED, result.failureKind, code);
                assertTrue(result.text.contains("usage limit exhausted"));
                assertEquals(1, fixture.requests.get());
                assertEquals(0, fixture.refreshes.get());
            }
        }
    }

    @Test
    void resettingQuotasRetainAllowlistedTimingThroughHttpAndSse() throws Exception {
        for (String provider : new String[]{"zai", "openai-codex"}) {
            String fields = provider.equals("zai") ? "\"code\":\"1308\"" : "\"type\":\"usage_limit_reached\"";
            String error = "{" + fields + ",\"message\":\"Usage limit reached; resets at 2026-10-02T18:30:00Z\","
                    + "\"resets_at\":1790965800,\"resets_in_seconds\":7200,\"private\":\"secret-token\"}";
            for (int status : new int[]{429, 200}) {
                String body = status == 429 ? "{\"error\":" + error + "}"
                        : event(provider.equals("zai") ? "{\"error\":" + error + "}"
                        : "{\"type\":\"response.failed\",\"response\":{\"error\":" + error + "}}");
                try (var fixture = new Fixture(provider, status, body, false,
                        Map.of("Retry-After", "7200", "Set-Cookie", "private-cookie"))) {
                    var result = fixture.run();
                    assertEquals(QUOTA_EXHAUSTED, result.failureKind, provider + "/" + status);
                    assertTrue(result.failureMessage.contains("resets_at=1790965800"), result.failureMessage);
                    assertTrue(result.failureMessage.contains("resets_in_seconds=7200"));
                    assertFalse(result.failureMessage.contains("secret-token"));
                    assertFalse(result.failureMessage.contains("private-cookie"));
                    if (status == 429) assertTrue(result.failureMessage.contains("retry_after=7200"));
                    assertEquals(1, fixture.requests.get());
                }
            }
        }
    }

    @Test
    void anthropicQuotaHeadersSurviveConnectivityFailure() throws Exception {
        try (var fixture = new Fixture("anthropic", 429,
                "{\"error\":{\"type\":\"rate_limit_error\",\"message\":\"Rate limit reached\"}}", false,
                Map.of("Retry-After", "Fri, 2 Oct 2026 18:00:00 GMT",
                        "anthropic-ratelimit-unified-5h-status", "rejected",
                        "anthropic-ratelimit-unified-5h-reset", "1790964000"))) {
            var result = fixture.run();
            assertTrue(result.failed);
            assertTrue(result.failureMessage.contains("reset_at=1790964000"), result.failureMessage);
            assertFalse(result.failureMessage.contains("GMT"));
        }
    }

    @Test
    void zaiEmptyInformationIsValidationNotQuota() throws Exception {
        try (var fixture = new Fixture("zai", 400,
                "{\"error\":{\"code\":\"1214\",\"message\":\"Information can not be empty\"}}", false)) {
            var result = fixture.run();
            assertEquals(PROVIDER_ERROR, result.failureKind);
            assertEquals(400, result.failureStatusCode);
            assertTrue(result.text.contains("Information can not be empty"));
            assertEquals(1, fixture.requests.get());
        }
        assertEquals(NONE, ProviderResponseFailure.classify("zai", 429,
                "{\"error\":{\"code\":\"1302\"}}"));
        assertEquals(NONE, ProviderResponseFailure.classify("openai", 429,
                "{\"error\":{\"code\":\"1310\"}}"));
    }

    @Test
    void zaiBare1210IsAlwaysAParameterDefectNeverAnInventedOverflow() throws Exception {
        String bare = "{\"error\":{\"code\":\"1210\","
                + "\"message\":\"Invalid API parameter, please check the documentation.\","
                + "\"request_id\":\"req-1210\"}}";
        // First turn of the session: no size history at all.
        try (var fixture = new Fixture("zai", 400, bare, false)) {
            var result = fixture.run();
            assertEquals(PROVIDER_ERROR, result.failureKind, result.text);
            assertTrue(result.text.contains("Invalid API parameter"), result.text);
            assertEquals(1, fixture.requests.get());
        }
        // The retired heuristics reclassified a bare 1210 as an overflow once a
        // large request had been accepted, or when the estimate reached the window
        // it was measured against — i.e. on the normal growth path. Z.AI's live
        // over-length rejection is code 1261 with its own wording, so no size
        // signal may invent an overflow and compact away a real parameter defect.
        String ok = event("{\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}")
                + event("[DONE]");
        try (var fixture = new Fixture("zai", 200, ok, false)) {
            fixture.client.setContextWindowTokens(8);
            fixture.client.addToHistory("user", "z".repeat(40_000));
            assertTrue(fixture.run().text.contains("ok"));
            fixture.respond(400, bare);
            var result = fixture.run();
            assertEquals(PROVIDER_ERROR, result.failureKind, result.text);
            assertTrue(result.text.contains("Invalid API parameter"), result.text);
            assertFalse(result.canRetryAfterContextOverflow(), result.text);
            assertEquals(0, fixture.client.learnedContextWindowTokens(),
                    "a parameter defect teaches nothing about the enforced limit");
        }
    }

    @Test
    void zaiOverLengthRejectionIsLearnedAndSurvivesACompactionRebuild() throws Exception {
        String bare = "{\"error\":{\"code\":\"1210\","
                + "\"message\":\"Invalid API parameter, please check the documentation.\","
                + "\"request_id\":\"req-1210-learned\"}}";
        // Z.AI's real over-length rejection, verified live 2026-11-24 against the
        // coding endpoint (a ~1.5M-token prompt): code 1261, "Prompt exceeds max
        // length". The generic 1210 is a PARAMETER rejection instead.
        String overLength = "{\"error\":{\"code\":\"1261\","
                + "\"message\":\"Prompt exceeds max length\"}}";
        String ok = event("{\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}")
                + event("[DONE]");
        try (var fixture = new Fixture("zai", 200, ok, false)) {
            fixture.client.setContextWindowTokens(1_000_000);
            fixture.client.addToHistory("user", "z".repeat(40_000));
            assertTrue(fixture.run().text.contains("ok"));
            assertEquals(0, fixture.client.learnedContextWindowTokens(),
                    "an accepted request teaches nothing about the enforced limit");

            fixture.client.addToHistory("user", "q".repeat(40_000));
            fixture.respond(400, overLength);
            var rejected = fixture.run();
            assertEquals(CONTEXT_OVERFLOW, rejected.failureKind, rejected.text);
            assertTrue(rejected.canRetryAfterContextOverflow(), rejected.text);
            long learned = fixture.client.learnedContextWindowTokens();
            assertEquals(fixture.client.lastRequestEstimateTokens(), learned);
            assertTrue(learned > 5_000, "the rejected request must be large: " + learned);

            // A compaction rebuild keeps the learned bound: the limit is a
            // property of the endpoint, not of the history.
            fixture.client.clearHistoryForProviderSwitch();
            assertEquals(learned, fixture.client.learnedContextWindowTokens());

            // A bare 1210 is a parameter defect: it must surface verbatim, never
            // as an invented overflow that would compact the session and hide the
            // real cause, and it must not shrink the learned bound.
            fixture.respond(400, bare);
            var small = fixture.run();
            assertEquals(PROVIDER_ERROR, small.failureKind, small.text);
            assertTrue(small.text.contains("Invalid API parameter"), small.text);
            assertEquals(learned, fixture.client.learnedContextWindowTokens(),
                    "a parameter defect must not shrink the learned bound");

            fixture.client.clearHistory();
            assertEquals(0, fixture.client.learnedContextWindowTokens(),
                    "a new session re-learns the limit");
        }
    }

    @Test
    void rejectedProviderExchangeIsDumpedForPostMortem() throws Exception {
        String bare = "{\"error\":{\"code\":\"1210\","
                + "\"message\":\"Invalid API parameter, please check the documentation.\","
                + "\"request_id\":\"req-dump-1210\"}}";
        try (var fixture = new Fixture("zai", 400, bare, false)) {
            fixture.client.setContextWindowTokens(1_000_000);
            assertEquals(PROVIDER_ERROR, fixture.run().failureKind);
        }
        java.nio.file.Path dir = ai.kompile.cli.common.KompileHome.homeDirectory().toPath()
                .resolve("logs").resolve("llm-failures");
        try (var dumps = java.nio.file.Files.list(dir)) {
            var mine = dumps.filter(java.nio.file.Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith("-zai-400.json"))
                    .filter(path -> {
                        try {
                            return java.nio.file.Files.readString(path, StandardCharsets.UTF_8)
                                    .contains("req-dump-1210");
                        } catch (java.io.IOException e) {
                            return false;
                        }
                    })
                    .toList();
            assertEquals(1, mine.size(), mine.toString());
            String dump = java.nio.file.Files.readString(mine.get(0), StandardCharsets.UTF_8);
            // The wire body is what makes an unnamed provider code diagnosable.
            assertTrue(dump.contains("\"messages\""), dump);
            assertTrue(dump.contains("\"statusCode\" : 400"), dump);
            assertTrue(dump.contains("\"provider\" : \"zai\""), dump);
            assertTrue(dump.contains("Invalid API parameter"), dump);
            assertFalse(dump.contains("Bearer "), "credentials must never reach the dump");
        }
    }

    @Test
    void diagnosticMetadataIsOptionalBoundedAndAllowlisted() {
        var empty = java.net.http.HttpHeaders.of(Map.of(), (name, value) -> true);
        assertEquals("", ProviderResponseFailure.diagnostics("{\"error\":{\"message\":\"ordinary\"}}", empty));
        assertEquals(" (request_id=body-id)", ProviderResponseFailure.diagnostics("{\"request_id\":\"body-id\"}", empty));
        var headers = java.net.http.HttpHeaders.of(Map.of("request-id", java.util.List.of("header-id")), (name, value) -> true);
        assertEquals(" (request_id=header-id)", ProviderResponseFailure.diagnostics("not JSON", headers));
        assertEquals(" (request_id=header-id)", ProviderResponseFailure.diagnostics("{\"request_id\":\"body-id\"}", headers));
        String body = "{\"error\":{\"code\":\"\\u001b[31m\\n" + "x".repeat(500)
                + "\",\"private\":\"secret-token\"}}";
        String diagnostic = ProviderResponseFailure.diagnostics(body, empty);
        assertTrue(diagnostic.length() < 200);
        assertFalse(diagnostic.contains("\u001b"));
        assertFalse(diagnostic.contains("\n"));
        assertFalse(diagnostic.contains("secret-token"));
        String schemaBody = "{\"error\":{\"message\":\"Invalid schema: minItems is not permitted\","
                + "\"code\":\"invalid_json_schema\",\"type\":\"invalid_request_error\","
                + "\"param\":\"text.format.schema\"}}";
        String schemaDiagnostic = ProviderResponseFailure.diagnostics(schemaBody, empty);
        assertTrue(schemaDiagnostic.contains("message=Invalid schema: minItems is not permitted"),
                schemaDiagnostic);
        assertFalse(schemaDiagnostic.contains("secret"));
    }

    @Test
    void anthropicRefusalDiscardsPreviouslyAccumulatedTools() throws Exception {
        String sse = event("{\"type\":\"content_block_start\",\"content_block\":{\"type\":\"tool_use\",\"id\":\"t\",\"name\":\"bash\"}}")
                + event("{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}}")
                + event("{\"type\":\"content_block_stop\"}")
                + event("{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Partial answer\"}}")
                + event("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"refusal\"},\"usage\":{\"output_tokens\":3}}")
                + event("{\"type\":\"message_stop\"}");
        assertTerminal("anthropic", sse, REFUSAL);
    }

    @Test
    void openAiChatRefusalAndContentFilterAreNotEmptySuccesses() throws Exception {
        assertTerminal("openai", event("{\"choices\":[{\"delta\":{\"refusal\":\"I cannot answer\"},\"finish_reason\":\"stop\"}]}") + event("[DONE]"), REFUSAL);
        assertTerminal("openai", event("{\"choices\":[{\"delta\":{},\"finish_reason\":\"content_filter\"}]}") + event("[DONE]"), REFUSAL);
    }

    @Test
    void responsesRefusalAndIncompleteAreDistinct() throws Exception {
        assertTerminal("openai-codex", event("{\"type\":\"response.refusal.delta\",\"delta\":\"I cannot answer\"}")
                + event("{\"type\":\"response.completed\",\"response\":{}}"), REFUSAL);
        assertTerminal("openai-codex", event("{\"type\":\"response.completed\",\"response\":{\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"refusal\",\"refusal\":\"No\"}]}]}}"), REFUSAL);
        assertTerminal("openai-codex", event("{\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"content_filter\"}}}"), REFUSAL);
        assertTerminal("openai-codex", event("{\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}"), TRUNCATED);
    }

    @Test
    void ordinaryRefusalWordsDoNotTriggerPolicyClassification() throws Exception {
        try (var fixture = new Fixture("openai", 200,
                event("{\"choices\":[{\"delta\":{\"content\":\"Explain the word refusal\"},\"finish_reason\":\"stop\"}]}") + event("[DONE]"), false)) {
            assertFalse(fixture.run().failed);
        }
    }

    @Test
    void acceptedToolResultsSurviveRefusalForTheNextTurn() throws Exception {
        for (String provider : new String[]{"openai", "anthropic", "openai-codex"}) {
            String refusal = switch (provider) {
                case "anthropic" -> event("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"refusal\"}}")
                        + event("{\"type\":\"message_stop\"}");
                case "openai-codex" -> event("{\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"content_filter\"}}}");
                default -> event("{\"choices\":[{\"delta\":{},\"finish_reason\":\"content_filter\"}]}") + event("[DONE]");
            };
            try (var fixture = new Fixture(provider, 200, refusal, false)) {
                fixture.client.addToHistory("user", "run the tool");
                fixture.client.addReplayedToolCall("example", "call_1", "{}");
                var result = fixture.client.streamChat(null, "system", null,
                        java.util.List.of(new ToolCallResultInput("call_1", "example", "synthetic-tool-result", false)));
                assertEquals(REFUSAL, result.failureKind);
                fixture.run();
                assertEquals(2, fixture.requestBodies.size());
                assertTrue(fixture.requestBodies.get(1).contains("synthetic-tool-result"), provider);
            }
        }
    }

    @Test
    void cancelled401NeverRefreshes() throws Exception {
        try (var fixture = new Fixture("openai", 401, "{}", false)) {
            // Becomes true once the server has received the request.
            fixture.client.setCancellationCheck(() -> fixture.requests.get() > 0);
            var result = fixture.run();
            assertTrue(result.cancelled);
            assertEquals(0, fixture.refreshes.get());
        }
    }

    @Test
    void quotaClockTimezoneSurvivesHttpDiagnosticSanitization() throws Exception {
        try (var fixture = new Fixture("zai", 429,
                "{\"error\":{\"code\":\"1308\",\"message\":\"Usage limit reached, resets 5pm (America/New_York)\"}}", false)) {
            var result = fixture.run();
            assertEquals(QUOTA_EXHAUSTED, result.failureKind);
            assertTrue(result.failureMessage.contains("_America/New_York_"), result.failureMessage);
            Class<?> watchdog = Class.forName("ai.kompile.cli.main.chat.UsageLimitAutoContinue");
            var classify = watchdog.getDeclaredMethod("classify", String.class, String.class, java.time.Clock.class);
            classify.setAccessible(true);
            Object verdict = classify.invoke(null, "zai", result.failureMessage,
                    java.time.Clock.fixed(java.time.Instant.parse("2026-10-02T16:00:00Z"), java.time.ZoneId.of("UTC")));
            var horizon = verdict.getClass().getDeclaredMethod("horizon");
            horizon.setAccessible(true);
            assertEquals(Duration.ofHours(5), horizon.invoke(verdict), "reset is 17:00 New York, not 17:00 UTC");
            assertEquals(1, fixture.requests.get());
        }
    }

    @Test
    void diagnosticReaderIsByteAndTimeBounded() {
        String body = "x".repeat(9000);
        assertEquals("", ProviderResponseFailure.authenticationBody(new java.io.ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))));
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        var blocked = new java.io.InputStream() {
            @Override public int read() throws java.io.IOException {
                try { new java.util.concurrent.CountDownLatch(1).await(); }
                catch (InterruptedException e) { throw new java.io.IOException(e); }
                return -1;
            }
            @Override public void close() { closed.set(true); }
        };
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertEquals("", ProviderResponseFailure.authenticationBody(blocked)));
        assertTrue(closed.get());
    }

    private static void assertTerminal(String provider, String sse, FailureKind kind) throws Exception {
        try (var fixture = new Fixture(provider, 200, sse, false)) {
            var result = fixture.run();
            assertTrue(result.failed);
            assertEquals(kind, result.failureKind, result.text);
            assertTrue(result.toolCalls.isEmpty());
            assertFalse(result.text.contains("auth login"));
            assertEquals(kind == TRUNCATED ? POLICY.maxAttempts() : 1, fixture.requests.get());
            assertEquals(0, fixture.refreshes.get());
        }
    }

    private static String event(String json) { return "data: " + json + "\n\n"; }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final DirectLlmClient client;
        final AtomicInteger requests = new AtomicInteger();
        final AtomicInteger refreshes = new AtomicInteger();
        final java.util.List<String> requestBodies = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile int status;
        volatile String body;
        Fixture(String provider, int status, String body, boolean refreshFails) throws Exception {
            this(provider, status, body, refreshFails, Map.of());
        }
        Fixture(String provider, int status, String body, boolean refreshFails, Map<String, String> headers) throws Exception {
            this.status = status;
            this.body = body;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                requests.incrementAndGet();
                requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] bytes = this.body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", this.status == 200 ? "text/event-stream" : "application/json");
                headers.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
                exchange.sendResponseHeaders(this.status, bytes.length);
                try (var output = exchange.getResponseBody()) { output.write(bytes); }
            });
            server.start();
            ChatConfig config = new ChatConfig(provider, null, "test-model", "http://127.0.0.1:" + server.getAddress().getPort()) {
                @Override public OAuthProviderFlow.RequestAuth resolveRequestAuth() {
                    return OAuthProviderFlow.RequestAuth.oauth("synthetic", null, Map.of());
                }
                @Override public OAuthProviderFlow.RequestAuth refreshRequestAuthAfterUnauthorized(OAuthProviderFlow.RequestAuth rejected) {
                    refreshes.incrementAndGet();
                    if (refreshFails) throw new AuthenticationException(provider, new HttpTimeoutException("secret-token"));
                    return null;
                }
            };
            client = new DirectLlmClient(config, new ObjectMapper(), POLICY);
            client.setOutputConsumer(ignored -> {});
        }
        /** Swap the scripted response for the next request on the same session. */
        void respond(int status, String body) {
            this.status = status;
            this.body = body;
        }
        DirectLlmClient.StreamResult run() { return client.streamChat("hello", "system", null, null); }
        @Override public void close() { client.close(); server.stop(0); }
    }
}
