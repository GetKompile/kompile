package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class DirectLlmClientConnectivityTest {

    private static final ProviderConnectivityPolicy FAST_POLICY =
            new ProviderConnectivityPolicy(
                    Duration.ofSeconds(1), Duration.ofSeconds(3), Duration.ofMillis(100),
                    Duration.ofSeconds(1), 3, Duration.ofMillis(5), Duration.ofMillis(20));

    @Test
    void authenticationAndConnectionDiagnosticsUseHeaderNotModelOutput() throws Exception {
        AtomicInteger status = new AtomicInteger(401);
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, status.get(), "{\"error\":{\"message\":\"Unavailable\"}}");
        });
        try (fixture; DirectLlmClient client = client(fixture);
             var ui = new ai.kompile.cli.main.chat.ChatUiSession();
             var binding = ui.bind()) {
            List<String> alerts = new ArrayList<>();
            StringBuilder output = new StringBuilder();
            ai.kompile.cli.main.chat.ChatCompleter.setAlertOutput(alerts::add);
            client.setOutputConsumer(output::append);
            var unauthorized = client.streamChat("hello", "system", null, null);
            assertTrue(unauthorized.failed);
            assertTrue(alerts.stream().anyMatch(text -> text.contains("authentication")));
            assertEquals("", output.toString());
            alerts.clear();
            status.set(503);
            var unavailable = client.streamChat("hello again", "system", null, null);
            assertTrue(unavailable.failed);
            assertTrue(alerts.stream().anyMatch(text -> text.contains("connection lost")));
            assertTrue(alerts.size() > 1, "retry and terminal failure must both use the header");
            assertEquals("", output.toString());
        }
    }

    @Test
    void nonRetryableProviderExceptionIsMarkedFailed() {
        ChatConfig config = new ChatConfig(
                "custom", null, "test-model", "http://[");
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), FAST_POLICY);
        client.setOutputConsumer(ignored -> { });

        DirectLlmClient.StreamResult result =
                client.streamChat("hello", "system", null, null);

        assertTrue(result.failed);
        assertTrue(result.text.startsWith("[Error:"));
    }

    @Test
    void apiKeyUnauthorizedWithClosedBodyEndsOnlyThatTurnAndLeavesClientReusable()
            throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (calls.incrementAndGet() == 1) {
                // The status is authoritative even if the provider/proxy closes its
                // diagnostic body early — this formerly surfaced only "Error: closed".
                exchange.sendResponseHeaders(401, 64);
                exchange.close();
            } else {
                respondSse(exchange, completion("next-turn-recovered"));
            }
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            StringBuilder output = new StringBuilder();
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult rejected =
                    client.streamChat("first", "system", null, null);
            DirectLlmClient.StreamResult next =
                    client.streamChat("second", "system", null, null);

            assertTrue(rejected.failed);
            assertEquals(FailureKind.AUTHENTICATION, rejected.failureKind);
            assertEquals(401, rejected.failureStatusCode);
            assertTrue(rejected.failureMessage.contains("Unauthorized"));
            assertTrue(rejected.failureMessage.contains("kompile auth login openai"));
            assertEquals("next-turn-recovered", next.text);
            assertFalse(next.failed);
            assertEquals(2, calls.get(),
                    "an API-key 401 must not be replayed, but a later user turn must still run");
        }
    }

    @Test
    void refreshesRejectedResponsesOauthOnceAndReplaysWithoutLeakingThe401()
            throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger refreshes = new AtomicInteger();
        AtomicReference<ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth> auth =
                new AtomicReference<>(ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth.oauth(
                        "old-token", null, java.util.Map.of()));
        TestServer fixture = startServer("/codex/responses", exchange -> {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            if ("Bearer old-token".equals(authorization)) {
                respond(exchange, 401,
                        "{\"error\":{\"message\":\"Unauthorized\"}}");
            } else {
                respondSse(exchange, responsesCompletion("after-oauth-refresh"));
            }
        });
        ChatConfig config = new ChatConfig(
                "openai-codex", null, "test-model", fixture.baseUrl()) {
            @Override
            public ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth resolveRequestAuth() {
                return auth.get();
            }

            @Override
            public ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth
                    refreshRequestAuthAfterUnauthorized(
                    ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth rejectedAuth) {
                refreshes.incrementAndGet();
                var refreshed = ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth.oauth(
                        "new-token", null, java.util.Map.of());
                auth.set(refreshed);
                return refreshed;
            }
        };
        try (fixture; DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), FAST_POLICY)) {
            StringBuilder output = new StringBuilder();
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals("after-oauth-refresh", result.text);
            assertFalse(result.failed);
            assertEquals(2, calls.get());
            assertEquals(1, refreshes.get());
            assertEquals("after-oauth-refresh", output.toString(),
                    "a recovered OAuth 401 must not appear as assistant output");
        }
    }

    @Test
    void classifiesHttpContextOverflowWithoutRenderingBeforeRecovery() throws Exception {
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 400,
                    "{\"error\":{\"type\":\"invalid_request_error\","
                            + "\"code\":\"context_length_exceeded\","
                            + "\"message\":\"Maximum context length exceeded\"}}");
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            StringBuilder output = new StringBuilder();
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertTrue(result.isContextOverflow());
            assertTrue(result.canRetryAfterContextOverflow());
            assertEquals(400, result.failureStatusCode);
            assertTrue(output.isEmpty(),
                    "a replay-safe overflow must stay hidden until recovery decides");
        }
    }

    @Test
    void classifiesOpenAiSseErrorEnvelopeAsContextOverflow() throws Exception {
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respondSse(exchange,
                    "data: {\"error\":{\"code\":\"context_length_exceeded\","
                            + "\"message\":\"Context window exceeded\"}}\n\n");
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            StringBuilder output = new StringBuilder();
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertTrue(result.isContextOverflow());
            assertTrue(result.canRetryAfterContextOverflow());
            assertTrue(output.isEmpty());
        }
    }

    @Test
    void contextOverflowAfterVisibleOutputIsNeverReplaySafe() throws Exception {
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respondSse(exchange,
                    "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"
                            + "data: {\"error\":{\"code\":\"context_length_exceeded\","
                            + "\"message\":\"Context window exceeded\"}}\n\n");
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            StringBuilder output = new StringBuilder();
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertTrue(result.isContextOverflow());
            assertFalse(result.isReplaySafe());
            assertFalse(result.canRetryAfterContextOverflow());
            assertTrue(result.responseStarted);
            assertTrue(output.toString().contains("partial"));
            assertTrue(output.toString().contains("Context window exceeded"));
        }
    }

    @Test
    void tokenRateLimitIsNotMisclassifiedAsContextOverflow() {
        assertFalse(DirectLlmClient.isContextOverflowFailure(
                429, "Too many input tokens per minute for this organization"));
        assertTrue(DirectLlmClient.isContextOverflowFailure(
                400, "Range of input length should be [1, 32768]"));
    }

    @Test
    void promptExceedsMaxLengthIsClassifiedAsContextOverflow() {
        assertTrue(DirectLlmClient.isContextOverflowFailure(
                400, "Prompt exceeds max length of 131072 tokens"));
    }

    @Test
    void kompileServingPromptLengthRefusalsAreClassifiedAsContextOverflow() {
        // The local serving child answers 200 with DL4J's message in finishReason.
        assertTrue(DirectLlmClient.isContextOverflowFailure(0,
                "error: Prompt length 9123 exhausts the model context window 8192"));
        assertTrue(DirectLlmClient.isContextOverflowFailure(0,
                "error: Prompt length 9123 exceeds fixed KV/context capacity 8192"));
        assertTrue(DirectLlmClient.isContextOverflowFailure(0,
                "error: Prompt length 5000 exceeds maxPrefillLength=4096; fixed-buffer prefill "
                        + "cannot truncate input."));
        assertFalse(DirectLlmClient.isContextOverflowFailure(0,
                "error: Prompt length 812 tokens; generation failed: CUDA error 700"));
    }

    @Test
    void inputExceedsContextWindowPhrasingIsClassifiedAsContextOverflow() {
        // Observed across OpenAI-compatible backends: the overflow signal and
        // the context-window mention arrive in reverse word order from the
        // legacy literal, which formerly fell through to PROVIDER_ERROR and
        // halted the session instead of triggering auto-compaction.
        assertTrue(DirectLlmClient.isContextOverflowFailure(400,
                "Your input exceeds the context window of this model. "
                        + "Please adjust your input and try again."));
        assertTrue(DirectLlmClient.isContextOverflowFailure(400,
                "Request failed: input exceeds context window"));
        assertTrue(DirectLlmClient.isContextOverflowFailure(400,
                "This model's maximum context window is 128000 tokens"));
        assertTrue(DirectLlmClient.isContextOverflowFailure(400,
                "Your input exceeds the context length of this model"));
        // A benign context-window mention without an overflow signal must not
        // be misclassified.
        assertFalse(DirectLlmClient.isContextOverflowFailure(400,
                "Model context window is 200000 tokens"));
    }

    @Test
    void providerToolActivityMakesOverflowNonReplayable() {
        DirectLlmClient.StreamResult result = new DirectLlmClient.StreamResult();
        result.failed = true;
        result.failureKind = FailureKind.CONTEXT_OVERFLOW;
        result.providerSideEffectsObserved = true;

        assertFalse(result.isReplaySafe());
        assertFalse(result.canRetryAfterContextOverflow());
    }

    @Test
    void anthropicMidAnswerConnectionCloseResumesWithBoundedContinuation()
            throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer("/v1/messages", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int call = calls.incrementAndGet();
            if (call == 1) {
                // The connection closes after visible text with no terminal event.
                respondSse(exchange,
                        "data: {\"type\":\"message_start\",\"message\":{\"usage\":"
                                + "{\"input_tokens\":3}}}\n\n"
                                + "data: {\"type\":\"content_block_start\","
                                + "\"content_block\":{\"type\":\"text\"}}\n\n"
                                + "data: {\"type\":\"content_block_delta\",\"delta\":"
                                + "{\"type\":\"text_delta\",\"text\":\"partial\"}}\n\n");
            } else {
                respondSse(exchange,
                        "data: {\"type\":\"content_block_start\","
                                + "\"content_block\":{\"type\":\"text\"}}\n\n"
                                + "data: {\"type\":\"content_block_delta\",\"delta\":"
                                + "{\"type\":\"text_delta\",\"text\":\" finished\"}}\n\n"
                                + "data: {\"type\":\"message_stop\"}\n\n");
            }
        });
        try (fixture; DirectLlmClient client = new DirectLlmClient(
                new ChatConfig("anthropic", "key", "claude-test", fixture.baseUrl()),
                new ObjectMapper(), FAST_POLICY)) {
            StringBuilder output = new StringBuilder();
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertFalse(result.failed,
                    "a recovered mid-answer close must not fail the turn");
            assertEquals("partial finished", result.text);
            assertEquals(2, calls.get(), "the resume must consume one continuation pass");
            assertTrue(output.toString().contains("partial"));
            assertTrue(output.toString().contains("finished"));
        }
    }

    @Test
    void anthropicMidAnswerCloseWhereTheResumeAlsoDropsKeepsThePartialAnswer()
            throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer("/v1/messages", exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            respondSse(exchange,
                    "data: {\"type\":\"content_block_start\","
                            + "\"content_block\":{\"type\":\"text\"}}\n\n"
                            + "data: {\"type\":\"content_block_delta\",\"delta\":"
                            + "{\"type\":\"text_delta\",\"text\":\"kept\"}}\n\n");
        });
        try (fixture; DirectLlmClient client = new DirectLlmClient(
                new ChatConfig("anthropic", "key", "claude-test", fixture.baseUrl()),
                new ObjectMapper(), FAST_POLICY)) {
            client.setOutputConsumer(ignored -> { });

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertTrue(result.failed);
            assertTrue(result.text.startsWith("kept"),
                    "the partial answer must survive even when every resume drops");
            assertEquals(FailureKind.PROVIDER_ERROR, result.failureKind);
            assertTrue(result.failureMessage.contains("kept the partial response"));
            assertEquals(1 + 3, calls.get(), "1 initial + ANTHROPIC_MID_STREAM_RESUME_ATTEMPTS");
        }
    }

    @Test
    void retriesTransientStatusesWithoutCommittingFailedAttempts() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (calls.incrementAndGet() < 3) {
                respond(exchange, 503, "{\"error\":{\"message\":\"temporarily unavailable\"}}");
            } else {
                respondSse(exchange, completion("recovered"));
            }
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            StringBuilder output = new StringBuilder();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(3, calls.get());
            assertEquals("recovered", result.text);
            assertEquals("recovered", output.toString());
            assertFalse(result.failed);
            assertEquals(2, events.size());
            assertEquals(2, events.get(0).attempt());
            assertEquals(3, events.get(1).attempt());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retriesCodexUpstreamRetryBufferFailuresWithoutDuplicatingTheRequest(boolean inBand)
            throws Exception {
        List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
        TestServer fixture = startServer("/codex/responses", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (requests.size() < FAST_POLICY.maxAttempts()) {
                respondCodexRetryBufferFailure(exchange, inBand);
            } else {
                respondSse(exchange, responsesCompletion("recovered"));
            }
        });
        try (fixture; DirectLlmClient client = codexClient(fixture)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            StringBuilder output = new StringBuilder();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(FAST_POLICY.maxAttempts(), requests.size());
            assertTrue(requests.stream().allMatch(requests.get(0)::equals),
                    "rejected attempts must not commit or duplicate history");
            assertEquals("recovered", result.text);
            assertEquals("recovered", output.toString(),
                    "recovered errors must not leak into model output");
            assertFalse(result.failed);
            assertEquals(FAST_POLICY.maxAttempts() - 1, events.size());
            assertEquals(2, events.get(0).attempt());
            assertEquals(3, events.get(1).attempt());
            assertTrue(events.get(0).reason().contains("request retry"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void codexRetryBufferRetriesStopAtTheConfiguredBudget(boolean inBand) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer("/codex/responses", exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            respondCodexRetryBufferFailure(exchange, inBand);
        });
        try (fixture; DirectLlmClient client = codexClient(fixture)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(ignored -> { });

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(FAST_POLICY.maxAttempts(), calls.get());
            assertEquals(FAST_POLICY.maxAttempts() - 1, events.size());
            assertTrue(result.failed);
            assertFalse(result.isContextOverflow());
            assertFalse(result.canRetryAfterContextOverflow());
            assertTrue(result.text.contains("request retry"));
            assertTrue(result.text.contains("buffer limit"));
            if (!inBand) assertEquals(507, result.failureStatusCode);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void codexRetryBufferFailureAfterTextOrToolOutputIsNeverReplayed(boolean toolOutput)
            throws Exception {
        AtomicInteger calls = new AtomicInteger();
        String started = toolOutput
                ? "data: {\"type\":\"response.output_item.added\",\"output_index\":0,"
                    + "\"item\":{\"type\":\"function_call\",\"id\":\"fc_test\",\"call_id\":\"call_test\","
                    + "\"name\":\"read\",\"arguments\":\"{}\"}}\n\n"
                : "data: {\"type\":\"response.output_text.delta\",\"output_index\":0,"
                    + "\"delta\":\"partial\"}\n\n";
        TestServer fixture = startServer("/codex/responses", exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            respondSse(exchange, started + codexRetryBufferError());
        });
        try (fixture; DirectLlmClient client = codexClient(fixture)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(ignored -> { });

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(1, calls.get());
            assertTrue(events.isEmpty());
            assertTrue(result.failed);
            assertFalse(result.isReplaySafe());
            assertTrue(result.text.contains("Response was not replayed"));
            if (toolOutput) assertEquals(1, result.toolCalls.size());
            else assertTrue(result.text.startsWith("partial"));
        }
    }

    @Test
    void retriesCleanPrematureEofBeforeAnyOutput() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (calls.incrementAndGet() == 1) {
                respondSse(exchange,
                        "data: {\"choices\":[{\"delta\":{}}]}\n\n");
            } else {
                respondSse(exchange, completion("after-eof-retry"));
            }
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            client.setOutputConsumer(ignored -> { });

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(2, calls.get());
            assertEquals("after-eof-retry", result.text);
            assertFalse(result.failed);
        }
    }

    @Test
    void reconnectsWhenHeadersArriveButTheFirstStreamNeverProducesData() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (calls.incrementAndGet() == 1) {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().flush();
                // Hold well past the 100 ms idle timeout so the client's watchdog
                // reliably fires first. A 300 ms hold flaked under full-suite load:
                // the watchdog thread could be starved past the close, turning the
                // abort into a clean EOF with no reconnect.
                sleep(5_000);
                exchange.close();
            } else {
                respondSse(exchange, completion("after-idle-retry"));
            }
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(ignored -> { });

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(2, calls.get());
            assertEquals("after-idle-retry", result.text);
            assertEquals(1, events.size());
            assertTrue(events.get(0).reason().contains("idle"));
        }
    }

    @Test
    void doesNotReplayAfterVisibleAssistantOutput() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            // Hold past the idle timeout (see reconnects... test) so the client
            // always observes a stall rather than racing the server's close.
            sleep(5_000);
            exchange.close();
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            StringBuilder output = new StringBuilder();
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(1, calls.get());
            assertTrue(result.failed);
            assertTrue(result.text.startsWith("partial"));
            assertTrue(result.text.contains("not replayed"));
            assertTrue(output.toString().contains("partial"));
        }
    }

    @Test
    void retriesAnthropicOverloadedStatus529UntilRecovery() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (calls.incrementAndGet() < 3) {
                respond(exchange, 529, "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\","
                        + "\"message\":\"Overloaded\"}}");
            } else {
                respondSse(exchange, completion("after-overload-retry"));
            }
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            StringBuilder output = new StringBuilder();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(3, calls.get());
            assertEquals("after-overload-retry", result.text);
            assertFalse(result.failed);
            assertEquals(2, events.size());
            assertTrue(events.get(0).reason().contains("529"));
        }
    }

    @Test
    void retriesInBandOverloadedErrorEnvelopeWithoutRenderingTheFailedAttempt() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (calls.incrementAndGet() == 1) {
                // A 200-status stream that dies with an overload envelope: the same
                // wire shape Anthropic (and OpenAI-compatible proxies) use mid-stream.
                respondSse(exchange,
                        "data: {\"error\":{\"type\":\"overloaded_error\","
                                + "\"message\":\"Overloaded\"}}\n\n");
            } else {
                respondSse(exchange, completion("after-envelope-retry"));
            }
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            StringBuilder output = new StringBuilder();
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(2, calls.get());
            assertEquals("after-envelope-retry", result.text);
            assertFalse(result.failed);
            assertEquals("after-envelope-retry", output.toString(),
                    "a replay-safe overloaded turn must not leak the failure into rendered output");
        }
    }

    @Test
    void retriesInBandUnknownServerErrorEnvelopeUntilRecovery() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (calls.incrementAndGet() == 1) {
                // The exact shape this fix targets: a 200 SSE stream that dies with
                // OpenAI's opaque server_error envelope ("Unknown error" with no
                // usable human signal).
                respondSse(exchange,
                        "data: {\"error\":{\"message\":\"Unknown error\","
                                + "\"type\":\"server_error\",\"param\":null,\"code\":null}}\n\n");
            } else {
                respondSse(exchange, completion("after-unknown-error-retry"));
            }
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            StringBuilder output = new StringBuilder();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(2, calls.get(),
                    "the unknown server_error envelope must be counted as a retryable attempt");
            assertEquals("after-unknown-error-retry", result.text);
            assertFalse(result.failed);
            assertEquals(1, events.size(),
                    "the failed attempt should emit one reconnect event");
            assertTrue(events.get(0).reason().contains("Unknown error"));
            assertEquals("after-unknown-error-retry", output.toString(),
                    "the failed attempt must not leak into rendered output");
        }
    }

    @Test
    void retriesOpenRouterUpstreamErrorEnvelopeUntilRecovery() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (calls.incrementAndGet() == 1) {
                // The exact OpenRouter shape behind "provider returned error": a 200
                // stream dying with an upstream-failure wrap. Neither the wrap text
                // nor the upstream raw text carries a rate-limit keyword — the wrap
                // classification is what earns the retry.
                respondSse(exchange,
                        "data: {\"error\":{\"message\":\"Provider returned error\","
                                + "\"code\":429,\"metadata\":{\"provider_name\":\"Google\","
                                + "\"raw\":\"too many concurrent requests for your tier\"}}}\n\n");
            } else {
                respondSse(exchange, completion("after-upstream-retry"));
            }
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            StringBuilder output = new StringBuilder();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(2, calls.get(),
                    "the upstream wrap must be counted as a retryable attempt");
            assertEquals("after-upstream-retry", result.text);
            assertFalse(result.failed);
            assertEquals(1, events.size(),
                    "the failed attempt should emit one reconnect event");
            assertTrue(events.get(0).reason().contains("Provider returned error"));
            assertTrue(events.get(0).reason().contains("upstream=Google"),
                    "the reconnect reason must name the routed upstream provider");
            assertTrue(events.get(0).reason().contains("code=429"));
            assertEquals("after-upstream-retry", output.toString(),
                    "the failed attempt must not leak into rendered output");
        }
    }

    @Test
    void exhaustedOpenRouterUpstreamRetriesCarryUpstreamDetailNotTheBareWrap()
            throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            respondSse(exchange,
                    "data: {\"error\":{\"message\":\"Provider returned error\","
                            + "\"code\":429,\"metadata\":{\"provider_name\":\"Google\","
                            + "\"raw\":\"too many concurrent requests for your tier\"}}}\n\n");
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            StringBuilder output = new StringBuilder();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(output::append);

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(FAST_POLICY.maxAttempts(), calls.get());
            assertTrue(result.failed);
            assertTrue(result.text.contains("Provider returned error"));
            assertTrue(result.text.contains("upstream=Google"),
                    "the terminal message must name the routed upstream provider");
            assertTrue(result.text.contains("code=429"));
            assertTrue(result.text.contains("raw=too many concurrent"),
                    "the terminal message must carry the upstream's real error text");
            assertFalse(result.text.contains("{\"error\""),
                    "the terminal message must not dump the raw envelope");
            assertEquals(FAST_POLICY.maxAttempts() - 1, events.size());
        }
    }

    @Test
    void inBandInvalidRequestEnvelopeStaysTerminalWithoutRetries() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            // An invalid-request envelope is a request-shape problem: retrying
            // identical bytes cannot fix it, so the first failure must be final.
            respondSse(exchange,
                    "data: {\"error\":{\"message\":\"Unrecognized request argument\","
                            + "\"type\":\"invalid_request_error\",\"param\":\"tools\"}}\n\n");
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(ignored -> { });

            DirectLlmClient.StreamResult result =
                    client.streamChat("hello", "system", null, null);

            assertEquals(1, calls.get(),
                    "invalid-request envelopes must not consume the retry budget");
            assertTrue(result.failed);
            assertTrue(events.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "anthropic", "openai-codex"})
    void truncatedToolTurnReconnectsWithoutDuplicateHistoryOrIncompleteCalls(String provider)
            throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> requests = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        TestServer fixture = startServer("/", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respondSse(exchange, requests.size() == 1
                    ? truncatedResponse(provider) : protocolCompletion(provider, "recovered"));
        });
        try (fixture; DirectLlmClient client = protocolClient(provider, fixture, FAST_POLICY)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            StringBuilder output = new StringBuilder();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(output::append);
            client.addToHistory("user", "run a tool");
            client.addReplayedToolCall("lookup", "prior-call", "{}");

            var result = client.streamChat(null, "system", null, List.of(
                    new ToolCallResultInput(
                            "prior-call", "lookup", "submitted-result", false)));

            assertFalse(result.failed, result.text);
            assertEquals("recovered", result.text);
            assertTrue(result.toolCalls.isEmpty(), "cutoff tools must never reach the agent loop");
            assertEquals(2, requests.size());
            String input = "openai-codex".equals(provider) ? "input" : "messages";
            assertEquals(requests.get(0).path(input), requests.get(1).path(input),
                    "retry must replay the input without duplicate tool results or partial output");
            assertEquals(1, events.size());
            assertEquals(2, events.get(0).attempt());
            assertTrue(events.get(0).reason().contains("truncated"));
            assertFalse(output.toString().contains("No incomplete tool calls were executed"),
                    "a recovered cutoff must not render the terminal failure");

            client.streamChat("next turn", "system", null, null);
            String nextInput = requests.get(2).path(input).toString();
            assertEquals(1, nextInput.split("submitted-result", -1).length - 1);
            assertFalse(nextInput.contains("cutoff-call"));
            assertFalse(nextInput.contains("partial answer"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "anthropic", "openai-codex"})
    void repeatedTruncationIsBoundedAndLeavesChatReusable(String provider) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respondSse(exchange, calls.incrementAndGet() <= FAST_POLICY.maxAttempts()
                    ? truncatedResponse(provider) : protocolCompletion(provider, "next turn works"));
        });
        try (fixture; DirectLlmClient client = protocolClient(provider, fixture, FAST_POLICY)) {
            StringBuilder output = new StringBuilder();
            List<ConnectivityEvent> events = new ArrayList<>();
            client.setOutputConsumer(output::append);
            client.setConnectivityEventConsumer(events::add);
            var result = client.streamChat("hello", "system", null, null);

            assertTrue(result.failed);
            assertEquals(FailureKind.TRUNCATED, result.failureKind);
            assertTrue(result.toolCalls.isEmpty());
            assertEquals(FAST_POLICY.maxAttempts(), calls.get());
            assertEquals(FAST_POLICY.maxAttempts() - 1, events.size());
            assertEquals(1, output.toString().split("No incomplete tool calls were executed", -1).length - 1,
                    "only exhaustion should print the terminal diagnostic");
            assertTrue(result.text.contains("partial answer"));
            assertTrue(result.text.contains("No incomplete tool calls were executed"));

            var next = client.streamChat("another request", "system", null, null);
            assertFalse(next.failed);
            assertEquals("next turn works", next.text);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "anthropic", "openai-codex"})
    void truncationBackoffRemainsCancellable(String provider) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            respondSse(exchange, truncatedResponse(provider));
        });
        try (fixture; DirectLlmClient client = protocolClient(provider, fixture, FAST_POLICY)) {
            var cancel = new java.util.concurrent.atomic.AtomicBoolean();
            client.setCancelSignal(cancel);
            client.setOutputConsumer(ignored -> { });
            client.setConnectivityEventConsumer(event -> cancel.set(true));

            var result = client.streamChat("hello", "system", null, null);

            assertTrue(result.cancelled);
            assertTrue(result.toolCalls.isEmpty());
            assertEquals(1, calls.get(), "cancellation must prevent the reconnect request");
            assertFalse(result.text.contains("No incomplete tool calls were executed"));
        }
    }

    @Test
    void truncationAndConnectivityFailuresShareOneBudgetAndAccountForBilledUsage() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            int attempt = calls.incrementAndGet();
            if (attempt == 1) {
                respondSse(exchange, "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}\n\n"
                        + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\n"
                        + "data: [DONE]\n\n");
            } else if (attempt == 2) {
                respond(exchange, 503, "unavailable");
            } else {
                respondSse(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":3}}\n\n"
                        + "data: [DONE]\n\n");
            }
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            client.setOutputConsumer(ignored -> { });
            var result = client.streamChat("hello", "system", null, null);

            assertFalse(result.failed);
            assertEquals("done", result.text);
            assertEquals(FAST_POLICY.maxAttempts(), calls.get());
            assertEquals(30, result.inputTokens);
            assertEquals(5, result.outputTokens);
            assertEquals(20, result.contextInputTokens(), "billed retries are not added to live context");
        }
    }

    @ParameterizedTest
    @CsvSource({"openai,cancel", "anthropic,cancel", "openai-codex,cancel",
            "openai,401", "anthropic,401", "openai-codex,401",
            "openai,503", "anthropic,503", "openai-codex,503"})
    void interruptedRecoveryRetainsAcceptedToolResults(String provider, String failure) throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> requests = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        var failRecovery = new java.util.concurrent.atomic.AtomicBoolean(true);
        var cancel = new java.util.concurrent.atomic.AtomicBoolean();
        TestServer fixture = startServer("/", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            if (requests.size() == 1) respondSse(exchange, truncatedResponse(provider));
            else if (failRecovery.get()) respond(exchange, Integer.parseInt(failure), "{}");
            else respondSse(exchange, protocolCompletion(provider, "next turn works"));
        });
        try (fixture; DirectLlmClient client = protocolClient(provider, fixture, FAST_POLICY)) {
            client.setOutputConsumer(ignored -> { });
            client.setCancelSignal(cancel);
            client.setConnectivityEventConsumer(event -> {
                if ("cancel".equals(failure)) cancel.set(true);
            });
            client.addToHistory("user", "run a tool");
            client.addReplayedToolCall("lookup", "prior-call", "{}");
            var result = client.streamChat(null, "system", null, List.of(
                    new ToolCallResultInput(
                            "prior-call", "lookup", "accepted-tool-result", false)));
            assertTrue(result.failed || result.cancelled);
            assertTrue(result.toolCalls.isEmpty());
            assertEquals(switch (failure) {
                case "cancel" -> 1;
                case "401" -> 2;
                default -> FAST_POLICY.maxAttempts();
            }, requests.size());

            failRecovery.set(false);
            cancel.set(false);
            assertFalse(client.streamChat("next", "system", null, null).failed);
            String input = "openai-codex".equals(provider) ? "input" : "messages";
            String nextInput = requests.get(requests.size() - 1).path(input).toString();
            assertEquals(1, nextInput.split("accepted-tool-result", -1).length - 1,
                    "a failed retry must not lose the already-executed tool output");
            assertFalse(nextInput.contains("cutoff-call"));
        }
    }

    @Test
    void cancelledTruncatedRetryDoesNotReplaceAcceptedHistory() throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> requests = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        var cancel = new java.util.concurrent.atomic.AtomicBoolean();
        TestServer fixture = startServer(exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respondSse(exchange, switch (requests.size()) {
                case 1 -> truncatedResponse("openai");
                case 2 -> truncatedResponse("openai").replace("partial answer", "cancel-this-retry");
                default -> completion("next turn works");
            });
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            client.setCancelSignal(cancel);
            client.setOutputConsumer(chunk -> {
                if (chunk.contains("cancel-this-retry")) cancel.set(true);
            });
            client.addToHistory("user", "run a tool");
            client.addReplayedToolCall("lookup", "prior-call", "{}");
            var result = client.streamChat(null, "system", null, List.of(
                    new ToolCallResultInput(
                            "prior-call", "lookup", "accepted-tool-result", false)));

            assertTrue(result.cancelled);
            assertEquals(FailureKind.TRUNCATED, result.failureKind,
                    "the cancelled retry must already have recorded its length cutoff");
            assertEquals(2, requests.size());
            assertTrue(result.toolCalls.isEmpty());
            cancel.set(false);
            assertFalse(client.streamChat("next", "system", null, null).failed);
            assertEquals(1, requests.get(2).path("messages").toString()
                    .split("accepted-tool-result", -1).length - 1,
                    "a cancelled second cutoff must not overwrite the first accepted history");
        }
    }

    @Test
    void recoveredToolCallCanCompleteTheOngoingChat() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<String> requests = new ArrayList<>();
        TestServer fixture = startServer(exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            switch (calls.incrementAndGet()) {
                case 1 -> respondSse(exchange, truncatedResponse("openai"));
                case 2 -> respondSse(exchange,
                        "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"complete-call\","
                                + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"key\\\":\\\"value\\\"}\"}}]},"
                                + "\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n");
                default -> respondSse(exchange, completion("finished the task"));
            }
        });
        try (fixture; DirectLlmClient client = client(fixture)) {
            client.setOutputConsumer(ignored -> { });
            var toolTurn = client.streamChat("look it up", "system", null, null);
            assertFalse(toolTurn.failed);
            assertEquals(1, toolTurn.toolCalls.size());
            var call = toolTurn.toolCalls.get(0);
            assertEquals("complete-call", call.id);
            assertEquals("value", call.arguments.path("key").asText());

            var answer = client.streamChat(null, "system", null, List.of(
                    new ToolCallResultInput(call.id, call.name, "found", false)));
            assertFalse(answer.failed);
            assertEquals("finished the task", answer.text);
            assertEquals(3, calls.get());
            assertTrue(requests.get(2).contains("complete-call"));
            assertFalse(requests.get(2).contains("cutoff-call"));
        }
    }

    @Test
    void singleAttemptPolicyDoesNotReconnectOnTruncation() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            respondSse(exchange, truncatedResponse("openai"));
        });
        try (fixture; DirectLlmClient client = protocolClient(
                "openai", fixture, FAST_POLICY.withMaxAttempts(1))) {
            client.setOutputConsumer(ignored -> { });
            var result = client.streamChat("hello", "system", null, null);
            assertEquals(FailureKind.TRUNCATED, result.failureKind);
            assertEquals(1, calls.get());
        }
    }

    @Test
    void anthropicLengthCutoffContinuesFromThePartialAnswerOnTheSameProvider() throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> requests = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        TestServer fixture = startServer("/", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            if (requests.size() == 1) {
                // Pure-text answer cut by the output length limit — no tool_use
                // block was in flight, so replaying would truncate identically.
                respondSse(exchange, "data: {\"type\":\"content_block_delta\","
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"partial answer\"}}\n\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"}}\n\n");
            } else {
                respondSse(exchange, protocolCompletion("anthropic", " and the rest"));
            }
        });
        try (fixture; DirectLlmClient client = protocolClient("anthropic", fixture, FAST_POLICY)) {
            StringBuilder output = new StringBuilder();
            List<ConnectivityEvent> events = new ArrayList<>();
            client.setOutputConsumer(output::append);
            client.setConnectivityEventConsumer(events::add);
            var result = client.streamChat("hello", "system", null, null);

            assertFalse(result.failed, "a text-only length cutoff must continue, not fail");
            assertEquals("partial answer and the rest", result.text);
            assertEquals(2, requests.size(), "the continuation rides one extra request");
            String continuationInput = requests.get(1).path("messages").toString();
            assertTrue(continuationInput.contains("partial answer"),
                    "the partial answer must precede the nudge as an assistant turn");
            assertTrue(continuationInput.contains("output length limit"),
                    "the continuation must ask the model to continue from where it stopped");
            assertEquals(1, events.size(), "one connectivity notice for the continuation");
            assertTrue(events.get(0).reason().contains("output length limit"));
            assertTrue(output.toString().contains("partial answer and the rest"));
        }
    }

    @Test
    void anthropicLengthCutoffAfterCompleteToolCallsHandsThemToTheTurnLoop() throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> requests = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        TestServer fixture = startServer("/", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            respondSse(exchange,
                    "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\","
                            + "\"text\":\"working on it\"}}\n\n"
                    + "data: {\"type\":\"content_block_start\",\"content_block\":{\"type\":\"tool_use\","
                            + "\"id\":\"cut-call\",\"name\":\"lookup\"}}\n\n"
                    + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"input_json_delta\","
                            + "\"partial_json\":\"{\\\"q\\\":\\\"x\\\"}\"}}\n\n"
                    + "data: {\"type\":\"content_block_stop\"}\n\n"
                    + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"}}\n\n");
        });
        try (fixture; DirectLlmClient client = protocolClient("anthropic", fixture, FAST_POLICY)) {
            StringBuilder output = new StringBuilder();
            client.setOutputConsumer(output::append);
            var result = client.streamChat("hello", "system", null, null);

            assertFalse(result.failed, "a cut after complete tool_use blocks must not fail the turn");
            assertFalse(result.isTruncatedDetected());
            assertEquals(1, result.toolCalls.size(),
                    "the turn continues by executing the completed calls — that IS the retry");
            assertEquals("lookup", result.toolCalls.get(0).name);
            assertEquals("cut-call", result.toolCalls.get(0).id);
            assertEquals(1, requests.size(),
                    "executing the calls continues the turn; no from-scratch replay or continuation");
            assertTrue(output.toString().contains("working on it"));
            assertFalse(output.toString().contains("No incomplete tool calls were executed"));
        }
    }

    @Test
    void anthropicLengthCutoffMidToolArgumentsStillReplaysFromScratch() throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> requests = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        TestServer fixture = startServer("/", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            if (requests.size() == 1) {
                respondSse(exchange,
                        "data: {\"type\":\"content_block_start\",\"content_block\":{\"type\":\"tool_use\","
                                + "\"id\":\"done-call\",\"name\":\"lookup\"}}\n\n"
                        + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"input_json_delta\","
                                + "\"partial_json\":\"{}\"}}\n\n"
                        + "data: {\"type\":\"content_block_stop\"}\n\n"
                        + "data: {\"type\":\"content_block_start\",\"content_block\":{\"type\":\"tool_use\","
                                + "\"id\":\"cut-call\",\"name\":\"lookup\"}}\n\n"
                        + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"input_json_delta\","
                                + "\"partial_json\":\"{\"}}\n\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"}}\n\n");
            } else {
                respondSse(exchange, protocolCompletion("anthropic", "recovered"));
            }
        });
        try (fixture; DirectLlmClient client = protocolClient("anthropic", fixture, FAST_POLICY)) {
            client.setOutputConsumer(ignored -> { });
            var result = client.streamChat("hello", "system", null, null);

            assertFalse(result.failed, result.text);
            assertEquals("recovered", result.text);
            assertTrue(result.toolCalls.isEmpty(),
                    "the discarded attempt's calls must never reach the agent loop");
            assertEquals(2, requests.size(), "an incomplete tool_use cut replays from scratch");
        }
    }

    @Test
    void zaiRetriesRateLimitEdgeErrorTransientBodyAndNetworkErrorFinishWithBackoff() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TestServer fixture = startServer("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            switch (calls.incrementAndGet()) {
                case 1 -> respond(exchange, 429,
                        "{\"error\":{\"code\":\"1302\",\"message\":\"Rate limit reached for requests\"}}");
                case 2 -> respond(exchange, 522, "Origin connection timed out");
                case 3 -> respond(exchange, 400,
                        "{\"error\":{\"code\":\"1234\",\"message\":\"Network error, please try again later\"}}");
                case 4 -> respondSse(exchange,
                        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"network_error\"}]}\n\n");
                default -> respondSse(exchange, completion("zai-recovered"));
            }
        });
        ProviderConnectivityPolicy zaiFastPolicy = new ProviderConnectivityPolicy(
                Duration.ofSeconds(1), Duration.ofSeconds(3), Duration.ofMillis(120),
                Duration.ofSeconds(1), 6, Duration.ofMillis(1), Duration.ofMillis(16));
        try (fixture; DirectLlmClient client = protocolClient("zai", fixture, zaiFastPolicy)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            StringBuilder output = new StringBuilder();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(output::append);

            var result = client.streamChat("hello", "system", null, null);

            assertFalse(result.failed, result.text);
            assertEquals("zai-recovered", result.text);
            assertEquals("zai-recovered", output.toString());
            assertEquals(5, calls.get());
            assertEquals(4, events.size());
            assertEquals(Duration.ofMillis(1), events.get(0).delay());
            assertEquals(Duration.ofMillis(2), events.get(1).delay());
            assertEquals(Duration.ofMillis(4), events.get(2).delay());
            assertEquals(Duration.ofMillis(8), events.get(3).delay());
        }
    }

    @Test
    void zaiMidAnswerIdleTimeoutWithToolsResumesWithBackoffAndPartialAssistantContext() throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> requests = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        com.fasterxml.jackson.databind.node.ArrayNode tools = mapper.createArrayNode();
        tools.addObject().put("name", "read_file").put("description", "read")
                .putObject("inputSchema").put("type", "object");
        TestServer fixture = startServer("/chat/completions", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            if (requests.size() == 1) {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"partial zai\"}}]}\n\n"
                                .getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                sleep(5_000);
                exchange.close();
            } else {
                respondSse(exchange, completion(" finished"));
            }
        });
        ProviderConnectivityPolicy zaiFastPolicy = new ProviderConnectivityPolicy(
                Duration.ofSeconds(1), Duration.ofSeconds(3), Duration.ofMillis(100),
                Duration.ofSeconds(1), 4, Duration.ofMillis(2), Duration.ofMillis(16));
        try (fixture; DirectLlmClient client = protocolClient("zai", fixture, zaiFastPolicy)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            StringBuilder output = new StringBuilder();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(output::append);

            var result = client.streamChat("hello", "system", tools, null);

            assertFalse(result.failed, result.text);
            assertEquals("partial zai finished", result.text);
            assertEquals(2, requests.size());
            assertEquals(1, events.size());
            assertTrue(events.get(0).delay().toMillis() >= 2);
            String resumed = requests.get(1).path("messages").toString();
            assertTrue(resumed.contains("\"role\":\"assistant\",\"content\":\"partial zai\""),
                    "continuation must include the partial assistant output before the continue prompt: " + resumed);
            assertTrue(resumed.contains("Continue exactly where you stopped"), resumed);
        }
    }

    @Test
    void zaiSilentDropWithToolsAndTransientContinuation429RetriesWithBackoffWithoutDuplicatingNudge()
            throws Exception {
        List<com.fasterxml.jackson.databind.JsonNode> requests = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        com.fasterxml.jackson.databind.node.ArrayNode tools = mapper.createArrayNode();
        tools.addObject().put("name", "read_file").put("description", "read")
                .putObject("inputSchema").put("type", "object");
        TestServer fixture = startServer("/chat/completions", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            switch (requests.size()) {
                case 1 -> respondSse(exchange,
                        "data: {\"choices\":[{\"delta\":{\"content\":\"first half\"}}]}\n\n");
                case 2 -> respond(exchange, 429,
                        "{\"error\":{\"code\":\"1302\",\"message\":\"Rate limit reached for requests\"}}");
                default -> respondSse(exchange, completion(" second half"));
            }
        });
        ProviderConnectivityPolicy zaiFastPolicy = new ProviderConnectivityPolicy(
                Duration.ofSeconds(1), Duration.ofSeconds(3), Duration.ofMillis(150),
                Duration.ofSeconds(1), 5, Duration.ofMillis(1), Duration.ofMillis(16));
        try (fixture; DirectLlmClient client = protocolClient("zai", fixture, zaiFastPolicy)) {
            List<ConnectivityEvent> events = new ArrayList<>();
            client.setConnectivityEventConsumer(events::add);
            client.setOutputConsumer(ignored -> { });

            var result = client.streamChat("hello", "system", tools, null);

            assertFalse(result.failed, result.text);
            assertEquals("first half second half", result.text);
            assertEquals(3, requests.size());
            assertEquals(2, events.size());
            assertEquals(Duration.ofMillis(1), events.get(0).delay());
            assertEquals(Duration.ofMillis(2), events.get(1).delay());
            assertEquals(requests.get(1).path("messages"), requests.get(2).path("messages"),
                    "retrying a failed continuation must not duplicate the continuation prompt");
        }
    }

    @Test
    void switchingProviderOnExistingClientUpdatesConnectivityPolicyForZai() {
        ChatConfig liveConfig = new ChatConfig("kompile-local", "", "local-model", "http://127.0.0.1:1");
        try (DirectLlmClient client = new DirectLlmClient(liveConfig, new ObjectMapper())) {
            assertEquals(ProviderConnectivityPolicy.forProvider("kompile-local"),
                    client.getConnectivityPolicy());
            ChatConfig zaiConfig = new ChatConfig("zai", "key", "glm-5.4", ZaiChatProvider.SUBSCRIPTION_BASE_URL);
            liveConfig.applyLlmSettingsFrom(zaiConfig);
            assertEquals(ProviderConnectivityPolicy.forProvider("zai"),
                    client.getConnectivityPolicy());
            assertEquals(6, client.getConnectivityPolicy().maxAttempts());
        }
    }

    private static DirectLlmClient protocolClient(String provider, TestServer server,
                                                  ProviderConnectivityPolicy policy) {
        return new DirectLlmClient(new ChatConfig(
                provider, "test-key", "test-model", server.baseUrl()), new ObjectMapper(), policy);
    }

    private static String truncatedResponse(String provider) {
        return switch (provider) {
            case "anthropic" -> "data: {\"type\":\"content_block_start\",\"content_block\":{\"type\":\"tool_use\","
                    + "\"id\":\"cutoff-call\",\"name\":\"lookup\"}}\n\n"
                    + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\"}}\n\n"
                    + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"partial answer\"}}\n\n"
                    + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"}}\n\n";
            case "openai-codex" -> "data: {\"type\":\"response.output_item.added\",\"output_index\":0,"
                    + "\"item\":{\"type\":\"function_call\",\"id\":\"fc_cutoff\",\"call_id\":\"cutoff-call\","
                    + "\"name\":\"lookup\",\"arguments\":\"{\"}}\n\n"
                    + "data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial answer\"}\n\n"
                    + "data: {\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}\n\n";
            default -> "data: {\"choices\":[{\"delta\":{\"content\":\"partial answer\",\"tool_calls\":[{\"index\":0,"
                    + "\"id\":\"cutoff-call\",\"function\":{\"name\":\"lookup\",\"arguments\":\"{\"}}]},\"finish_reason\":\"length\"}]}\n\n"
                    + "data: [DONE]\n\n";
        };
    }

    private static String protocolCompletion(String provider, String text) {
        return switch (provider) {
            case "anthropic" -> "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\""
                    + text + "\"}}\n\n"
                    + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}\n\n"
                    + "data: {\"type\":\"message_stop\"}\n\n";
            case "openai-codex" -> responsesCompletion(text);
            default -> completion(text);
        };
    }

    private static DirectLlmClient client(TestServer server) {
        ChatConfig config = new ChatConfig(
                "openai", "test-key", "test-model", server.baseUrl());
        return new DirectLlmClient(config, new ObjectMapper(), FAST_POLICY);
    }

    private static DirectLlmClient codexClient(TestServer server) {
        ChatConfig config = new ChatConfig(
                "openai-codex", "test-key", "test-model", server.baseUrl());
        return new DirectLlmClient(config, new ObjectMapper(), FAST_POLICY);
    }

    private static void respondCodexRetryBufferFailure(HttpExchange exchange, boolean inBand)
            throws Exception {
        if (inBand) respondSse(exchange, codexRetryBufferError());
        else respond(exchange, 507, "exceeded request retry buffer limit upstream");
    }

    private static String codexRetryBufferError() {
        return "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":507,"
                + "\"message\":\"exceeded request retry context buffer limit upstream\"}}}\n\n";
    }

    private static String completion(String text) {
        return "data: {\"choices\":[{\"delta\":{\"content\":\"" + text
                + "\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
    }

    private static String responsesCompletion(String text) {
        return "data: {\"type\":\"response.output_text.delta\",\"output_index\":0,"
                + "\"delta\":\"" + text + "\"}\n\n"
                + "data: {\"type\":\"response.completed\",\"response\":{"
                + "\"status\":\"completed\",\"usage\":{\"input_tokens\":1,"
                + "\"output_tokens\":1}}}\n\n";
    }

    private static TestServer startServer(ExchangeHandler handler) throws Exception {
        return startServer("/chat/completions", handler);
    }

    private static TestServer startServer(String path, ExchangeHandler handler) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext(path, exchange -> {
            try {
                handler.handle(exchange);
            } catch (Exception failure) {
                exchange.close();
            }
        });
        server.start();
        return new TestServer(server, executor);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void respondSse(HttpExchange exchange, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @FunctionalInterface
    private interface ExchangeHandler {
        void handle(HttpExchange exchange) throws Exception;
    }

    private record TestServer(HttpServer server, ExecutorService executor) implements AutoCloseable {
        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
