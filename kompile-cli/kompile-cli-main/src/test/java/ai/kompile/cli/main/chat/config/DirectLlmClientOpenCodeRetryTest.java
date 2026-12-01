package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for the Kompile Chat ↔ OpenCode provider interaction.
 *
 * <p>Under load, a pre-turn transport failure (server boot, session creation or
 * turn spawn) used to be marked as a provider-side side effect unconditionally, so
 * the connectivity loop refused to replay it and surfaced
 * "Response was not replayed because the provider had already streamed output"
 * even though nothing had streamed. A pre-turn failure touches no provider state,
 * so it must stay retryable AND replay-safe.</p>
 */
@TemporaryUserHome
class DirectLlmClientOpenCodeRetryTest {

    @Test
    void preTurnOpenCodeFailureIsRetryableAndReplaySafe() throws Exception {
        ChatConfig config = new ChatConfig("opencode", null, "opencode-go/model", null);
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), fastPolicy());
        client.setOutputConsumer(ignored -> { });

        DirectLlmClient.StreamResult result = new DirectLlmClient.StreamResult();
        var failure = new OpenCodeServeClient.TurnNotStartedException(
                "OpenCode session creation timed out: request timed out");
        invokeRecordStreamFailure(client, result, failure);

        assertTrue(result.failed, "the turn attempt must be marked failed");
        assertTrue(readRetryable(result),
                "a pre-turn failure must be retryable by the connectivity loop");
        assertTrue(result.isReplaySafe(),
                "a pre-turn failure must be replayable: the provider never saw the prompt");
        assertTrue(readFinalMessage(result).contains("timed out"),
                "the diagnostic must carry the timeout detail");
    }

    @Test
    void genericMidTurnOpenCodeFailureIsNotReplaySafe() throws Exception {
        ChatConfig config = new ChatConfig("opencode", null, "opencode-go/model", null);
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), fastPolicy());
        client.setOutputConsumer(ignored -> { });

        // Mirrors streamOpenCode's mid-turn catch: the turn ran, so the native
        // session may hold partial state and the result must not be replayed.
        DirectLlmClient.StreamResult result = new DirectLlmClient.StreamResult();
        result.providerSideEffectsObserved = true;
        invokeRecordStreamFailure(client, result,
                new IllegalStateException("OpenCode turn failed (exit 1): boom"));

        assertTrue(result.failed);
        assertFalse(readRetryable(result),
                "a mid-turn crash is not a replayable connectivity failure: the native "
                        + "session may hold state, so the retry loop resumes it with a "
                        + "continuation prompt instead of re-sending the turn");
        assertFalse(result.isReplaySafe(),
                "a turn that ran must not be replayed: provider-side history may exist");
    }

    @Test
    void toolFreeBlankTurnIsRetryableAndReplaySafe() throws Exception {
        ChatConfig config = new ChatConfig("opencode", null, "opencode-go/model", null);
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), fastPolicy());
        client.setOutputConsumer(ignored -> { });

        // The observed failure shape: finish=stop with reasoning/step bookkeeping
        // parts only (OAuth vendors riding the agy native route emit these), no
        // tool ever ran, and the answer is missing entirely.
        DirectLlmClient.StreamResult result = new DirectLlmClient.StreamResult();
        invokeRecordStreamFailure(client, result,
                new OpenCodeServeClient.BlankTurnException(
                        "OpenCode returned no assistant text(finish=stop, "
                                + "parts=step-start×1, reasoning×1, step-finish×1, "
                                + "tokens in=596 out=122 reasoning=163)",
                        false));

        assertTrue(result.failed, "the turn attempt must be marked failed");
        assertTrue(readRetryable(result),
                "a tool-free blank turn must be retryable by the connectivity loop");
        assertTrue(result.isReplaySafe(),
                "a tool-free blank turn must be replayable: nothing was answered and nothing ran");
        assertTrue(readFinalMessage(result).contains("returned no assistant text"),
                "the diagnostic keeps the blank-turn shape detail");
    }

    @Test
    void blankTurnThatRanToolsStaysTerminal() throws Exception {
        ChatConfig config = new ChatConfig("opencode", null, "opencode-go/model", null);
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), fastPolicy());
        client.setOutputConsumer(ignored -> { });

        // The turn's REST snapshot shows tool parts even though the SSE lane died:
        // replaying would run those tools again, so the turn is not replayable and
        // the retry loop resumes the session with a continuation prompt instead.
        DirectLlmClient.StreamResult result = new DirectLlmClient.StreamResult();
        invokeRecordStreamFailure(client, result,
                new OpenCodeServeClient.BlankTurnException(
                        "OpenCode returned no assistant text(finish=tool-calls, parts=tool×1)",
                        true));

        assertTrue(result.failed);
        assertFalse(readRetryable(result),
                "a blank turn that ran tools is not replayable: a replay would repeat them");
        assertFalse(result.isReplaySafe(),
                "tool parts in the turn's snapshot must keep the mid-turn semantics");

        DirectLlmClient.StreamResult sseObserved = new DirectLlmClient.StreamResult();
        sseObserved.providerSideEffectsObserved = true;
        invokeRecordStreamFailure(client, sseObserved,
                new OpenCodeServeClient.BlankTurnException(
                        "OpenCode returned no assistant text(finish=tool-calls, parts=tool×1)",
                        false));

        assertFalse(readRetryable(sseObserved),
                "SSE-observed tool activity keeps the blank turn non-replayable");
        assertFalse(sseObserved.isReplaySafe(),
                "provider-side effects must make the blank turn non-replayable");
    }

    @Test
    void insufficientFundsOnSummitModelIsQuotaExhaustedWithRouteGuidance() throws Exception {
        ChatConfig config = new ChatConfig("opencode", null, "opencode/glm-5.2", null);
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), fastPolicy());
        client.setOutputConsumer(ignored -> { });

        DirectLlmClient.StreamResult result = new DirectLlmClient.StreamResult();
        result.providerSideEffectsObserved = true;
        invokeRecordOpenCodeBillingFailure(client, result,
                new IllegalStateException(
                        "OpenCode turn failed: Upstream request failed: Insufficient account funds"),
                "opencode/glm-5.2");

        assertTrue(result.failed);
        assertEquals(FailureKind.QUOTA_EXHAUSTED, result.failureKind,
                "billing must not read as a provider or credential failure");
        assertFalse(readRetryable(result),
                "a blocked wallet is not a connectivity problem: retries cannot help");
        assertTrue(result.text.contains("Insufficient account funds"),
                "the actual failure stays visible");
        assertTrue(result.text.toLowerCase().contains("opencode-go/"),
                "the guidance points at the Go provider the subscription pays for");
        assertTrue(result.text.contains("Console credit balance"), result.text);
    }

    @Test
    void insufficientFundsOnGoModelExplainsTheAllowance() throws Exception {
        ChatConfig config = new ChatConfig("opencode", null, "opencode-go/glm-5.3-flash", null);
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), fastPolicy());
        client.setOutputConsumer(ignored -> { });

        DirectLlmClient.StreamResult result = new DirectLlmClient.StreamResult();
        result.providerSideEffectsObserved = true;
        invokeRecordOpenCodeBillingFailure(client, result,
                new IllegalStateException(
                        "OpenCode turn failed: Upstream request failed: Insufficient account funds"),
                "opencode-go/glm-5.3-flash");

        assertTrue(result.failed);
        assertEquals(FailureKind.QUOTA_EXHAUSTED, result.failureKind);
        assertTrue(result.text.contains("Go allowance"), result.text);
        assertTrue(result.text.contains("Extra Usage"), result.text);
    }

    @Test
    void cancellingTheChatTurnAbortsTheOpenCodeTurn() throws Exception {
        ChatConfig config = new ChatConfig("opencode", null, "opencode-go/model", null);
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), fastPolicy());
        client.setOutputConsumer(ignored -> { });
        AtomicBoolean cancelled = new AtomicBoolean();
        client.setCancelSignal(cancelled);
        ExecutorService turnThread = Executors.newSingleThreadExecutor();
        try (HangingOpenCodeServer server = new HangingOpenCodeServer("session-chat")) {
            var transport = DirectLlmClient.class.getDeclaredField("openCodeServeClient");
            transport.setAccessible(true);
            transport.set(client, server.client(new ObjectMapper()));
            var streamOpenCode = DirectLlmClient.class.getDeclaredMethod("streamOpenCode",
                    String.class, String.class, ArrayNode.class, List.class, String.class,
                    List.class, String.class);
            streamOpenCode.setAccessible(true);
            Future<Object> turn = turnThread.submit(() -> streamOpenCode.invoke(
                    client, "run a long tool", null, null, List.of(), "opencode-go/model",
                    List.of(), null));
            assertTrue(server.turnStarted.await(10, TimeUnit.SECONDS),
                    "the turn never reached the server");

            cancelled.set(true);

            DirectLlmClient.StreamResult result =
                    (DirectLlmClient.StreamResult) turn.get(10, TimeUnit.SECONDS);
            assertEquals(1, server.abortCalls.get(),
                    "cancelling the chat turn must abort the OpenCode turn and its tools");
            assertTrue(result.cancelled, "the turn must end as cancelled");
            assertFalse(result.failed, "a cancelled turn is not a failure");
            assertFalse(readRetryable(result), "a cancelled turn must not be retried");
        } finally {
            turnThread.shutdownNow();
            client.close();
        }
    }

    /**
     * The unified retry loop: a mid-turn failure with provider-side effects is not
     * replayable, so the loop resumes the same native session with a continuation
     * prompt (the manual-"continue" move) instead of terminating the turn.
     */
    @Test
    void midTurnFailureRetriesAsContinuationIntoTheSameSession() throws Exception {
        ChatConfig config = new ChatConfig("opencode", null, "opencode-go/model", null);
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), fastPolicy());
        client.setOutputConsumer(ignored -> { });
        List<ConnectivityEvent> events = new ArrayList<>();
        client.setConnectivityEventConsumer(events::add);
        try (FlakyTurnOpenCodeServer server = new FlakyTurnOpenCodeServer(
                "session-flaky", 1, "upstream exploded")) {
            Object transport = server.client(new ObjectMapper());
            var field = DirectLlmClient.class.getDeclaredField("openCodeServeClient");
            field.setAccessible(true);
            field.set(client, transport);

            DirectLlmClient.StreamResult result = client.streamChat("hello", "system", null, null);

            assertFalse(result.failed, "the continuation attempt must recover the turn");
            assertEquals("Recovered answer.", result.text, "the recovered answer surfaces");
            assertEquals(2, server.messagePosts.get(),
                    "the failed turn retries once: original prompt, then the continuation");
            List<String> bodies = server.bodies();
            assertTrue(bodies.get(0).contains("hello"),
                    "the first attempt sends the user's prompt");
            assertTrue(bodies.get(1).contains("cut off by a connection drop"),
                    "the retry resumes the session with a continuation prompt, got: "
                            + bodies.get(1));
            assertFalse(bodies.get(1).contains("hello"),
                    "the continuation must not re-send the original prompt");
            assertEquals(transport, field.get(client),
                    "a continuation keeps the same native transport and session");
            assertFalse(events.isEmpty(), "the retry notice reaches the connectivity consumer");
            assertTrue(events.get(0).reason().contains("continuation"),
                    "the notice names the continuation strategy, got: " + events.get(0).reason());
        } finally {
            client.close();
        }
    }

    @Test
    void midTurnFailureExhaustsTheBudgetAndSurfacesTheProviderError() throws Exception {
        ChatConfig config = new ChatConfig("opencode", null, "opencode-go/model", null);
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), fastPolicy());
        client.setOutputConsumer(ignored -> { });
        try (FlakyTurnOpenCodeServer server = new FlakyTurnOpenCodeServer(
                "session-exhaust", 99, "upstream exploded")) {
            var field = DirectLlmClient.class.getDeclaredField("openCodeServeClient");
            field.setAccessible(true);
            field.set(client, server.client(new ObjectMapper()));

            DirectLlmClient.StreamResult result = client.streamChat("hello", "system", null, null);

            assertTrue(result.failed, "an always-failing turn must surface its failure");
            assertEquals(FailureKind.PROVIDER_ERROR, result.failureKind);
            assertTrue(result.failureMessage.contains("upstream exploded"),
                    "the provider error stays visible: " + result.failureMessage);
            assertEquals(fastPolicy().maxAttempts(), server.messagePosts.get(),
                    "every failure consumes one attempt of the budget");
        } finally {
            client.close();
        }
    }

    @Test
    void billingFailureIsNotRetriedInPlace() throws Exception {
        ChatConfig config = new ChatConfig("opencode", null, "opencode-go/model", null);
        DirectLlmClient client = new DirectLlmClient(
                config, new ObjectMapper(), fastPolicy());
        client.setOutputConsumer(ignored -> { });
        try (FlakyTurnOpenCodeServer server = new FlakyTurnOpenCodeServer(
                "session-billing", 99, "Upstream request failed: Insufficient account funds")) {
            var field = DirectLlmClient.class.getDeclaredField("openCodeServeClient");
            field.setAccessible(true);
            field.set(client, server.client(new ObjectMapper()));

            DirectLlmClient.StreamResult result = client.streamChat("hello", "system", null, null);

            assertTrue(result.failed);
            assertEquals(FailureKind.QUOTA_EXHAUSTED, result.failureKind,
                    "billing keeps its dedicated failover-lane classification");
            assertEquals(1, server.messagePosts.get(),
                    "the billing failure goes to the failover ladder, not the retry loop");
        } finally {
            client.close();
        }
    }

    private static ProviderConnectivityPolicy fastPolicy() {
        return new ProviderConnectivityPolicy(
                java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(3),
                java.time.Duration.ofMillis(100), java.time.Duration.ofSeconds(1),
                3, java.time.Duration.ofMillis(5), java.time.Duration.ofMillis(20));
    }

    private static void invokeRecordStreamFailure(
            DirectLlmClient client, DirectLlmClient.StreamResult result,
            Exception failure) throws Exception {
        var method = DirectLlmClient.class.getDeclaredMethod(
                "recordStreamFailure", DirectLlmClient.StreamResult.class,
                Exception.class, String.class);
        method.setAccessible(true);
        method.invoke(client, result, failure, "[Error: ");
    }

    private static void invokeRecordOpenCodeBillingFailure(
            DirectLlmClient client, DirectLlmClient.StreamResult result,
            Exception failure, String model) throws Exception {
        var method = DirectLlmClient.class.getDeclaredMethod(
                "recordOpenCodeBillingFailure", DirectLlmClient.StreamResult.class,
                Exception.class, String.class);
        method.setAccessible(true);
        method.invoke(client, result, failure, model);
    }

    private static boolean readRetryable(DirectLlmClient.StreamResult result)
            throws Exception {
        var field = DirectLlmClient.StreamResult.class
                .getDeclaredField("retryableConnectivityFailure");
        field.setAccessible(true);
        return field.getBoolean(result);
    }

    private static String readFinalMessage(DirectLlmClient.StreamResult result)
            throws Exception {
        var field = DirectLlmClient.StreamResult.class
                .getDeclaredField("connectivityFinalMessage");
        field.setAccessible(true);
        Object value = field.get(result);
        return value == null ? "" : value.toString();
    }
}
