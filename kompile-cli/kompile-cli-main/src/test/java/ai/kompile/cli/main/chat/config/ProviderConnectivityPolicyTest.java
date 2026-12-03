package ai.kompile.cli.main.chat.config;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpHeaders;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnresolvedAddressException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderConnectivityPolicyTest {

    @Test
    void providerPoliciesKeepRemoteAndLocalFailureBudgetsDistinct() {
        ProviderConnectivityPolicy codex =
                ProviderConnectivityPolicy.forProvider("openai-codex");
        ProviderConnectivityPolicy groq =
                ProviderConnectivityPolicy.forProvider("groq");
        ProviderConnectivityPolicy local =
                ProviderConnectivityPolicy.forProvider("kompile-local");

        assertEquals(5, codex.maxAttempts());
        assertEquals(4, groq.maxAttempts());
        assertTrue(groq.streamIdleTimeout().compareTo(codex.streamIdleTimeout()) < 0);
        assertTrue(local.streamIdleTimeout().compareTo(codex.streamIdleTimeout()) > 0,
                "local model load/prefill silence must not be treated like a remote edge stall");
        assertTrue(local.connectTimeout().compareTo(codex.connectTimeout()) < 0,
                "local TCP failures should be detected quickly");
    }

    @Test
    void boundedUtilityPolicyKeepsProviderTimeoutsButUsesOneAttempt() {
        ProviderConnectivityPolicy provider =
                ProviderConnectivityPolicy.forProvider("openai-codex");
        ProviderConnectivityPolicy judge = provider.withMaxAttempts(1);

        assertEquals(5, provider.maxAttempts(), "the main chat retry policy must stay unchanged");
        assertEquals(1, judge.maxAttempts());
        assertEquals(provider.connectTimeout(), judge.connectTimeout());
        assertEquals(provider.requestTimeout(), judge.requestTimeout());
        assertEquals(provider.streamIdleTimeout(), judge.streamIdleTimeout());
    }

    @Test
    void retriesOnlyTransientHttpAndTransportFailures() {
        ProviderConnectivityPolicy policy = ProviderConnectivityPolicy.forProvider("openai");

        assertTrue(policy.isRetryableStatus(408));
        assertTrue(policy.isRetryableStatus(429));
        assertTrue(policy.isRetryableStatus(503));
        assertTrue(policy.isRetryableStatus(529),
                "Anthropic overloaded_error must be treated as transient");
        assertFalse(policy.isRetryableStatus(400));
        assertFalse(policy.isRetryableStatus(401));
        assertTrue(policy.isRetryableFailure(new ConnectException("connection refused")));
        assertTrue(policy.isRetryableFailure(new IOException(
                "upstream connect error or disconnect/reset before headers")));
        assertTrue(policy.isRetryableFailure(new IOException("closed")),
                "java.net.http can report an abruptly closed response as bare 'closed'");
        assertFalse(policy.isRetryableFailure(new IllegalArgumentException("closed")),
                "only transport IO failures with this terse message are replay candidates");
        assertTrue(policy.isRetryableFailure(new IOException("Overloaded")));
        assertTrue(policy.isRetryableFailure(new IOException("rate_limit_error: rate limit exceeded")));
        assertFalse(policy.isRetryableFailure(new IllegalArgumentException("bad request")));
    }

    @Test
    void relayedConnectionClosedAndErrorEnvelopesConsumeTheRetryBudget() {
        ProviderConnectivityPolicy policy = ProviderConnectivityPolicy.forProvider("openai");

        // Native transports and the Kompile server's SSE error events relay provider
        // drops as IllegalStateException-style envelopes, not IOExceptions. The
        // capitalized provider phrasing must still classify as a transient drop.
        for (String message : List.of(
                "Connection Error: Connection Closed",
                "connection closed before a terminal event",
                "turn failed: connection error while streaming")) {
            assertTrue(policy.isRetryableFailure(new IllegalStateException(message)), message);
            assertTrue(policy.isRetryableFailure(new IOException(message)), message);
        }
        // Non-transport IllegalStateExceptions stay terminal: the policy classifies
        // messages, not exception shapes.
        assertFalse(policy.isRetryableFailure(new IllegalStateException("bad request shape")));
        assertFalse(policy.isRetryableFailure(new IllegalStateException("cancelled")));
    }

    @Test
    void openAiServerSideErrorEnvelopesCountForRetries() {
        ProviderConnectivityPolicy policy = ProviderConnectivityPolicy.forProvider("openai");

        // The in-band envelope the CLI classifies: message plus the serialized
        // error node, so the typed token is visible even when the human text is
        // opaque ("Unknown error").
        String serverErrorEnvelope = "Unknown error "
                + "{\"message\":\"Unknown error\",\"type\":\"server_error\","
                + "\"param\":null,\"code\":null}";
        assertTrue(policy.isRetryableFailure(new IOException(serverErrorEnvelope)),
                "an in-band server_error envelope is the provider's 5xx equivalent "
                        + "and must consume the retry budget");
        assertTrue(policy.isRetryableFailure(new IOException(
                "api_error {\"type\":\"api_error\"}")));
        assertTrue(policy.isRetryableFailure(new IOException(
                "internal_error {\"type\":\"internal_error\"}")));
        assertTrue(policy.isRetryableFailure(new IOException("Unknown error")),
                "an opaque unknown error is never a request-shape problem");

        // OpenRouter's upstream-failure wrap: a 200-stream envelope whose wrap
        // text has no rate-limit words and whose upstream raw text deliberately
        // carries none either — only the wrap itself is the transient signal.
        String openRouterWrap = "Provider returned error "
                + "{\"message\":\"Provider returned error\",\"code\":429,"
                + "\"metadata\":{\"provider_name\":\"Google\","
                + "\"raw\":\"too many concurrent requests for your tier\"}}";
        assertTrue(policy.isRetryableFailure(new IOException(openRouterWrap)),
                "OpenRouter's Provider-returned-error wrap must consume the retry budget");

        // Authentication and request-shape failures must stay terminal.
        assertFalse(policy.isRetryableFailure(new IOException(
                "{\"message\":\"Incorrect API key\",\"type\":\"invalid_request_error\"}")));
        assertFalse(policy.isRetryableFailure(new IOException(
                "billing_hard_limit_reached {\"type\":\"insufficient_quota\"}")));
    }

    @Test
    void codexUpstreamRetryBufferFailuresAreTransientNotModelContextOverflow() {
        ProviderConnectivityPolicy policy = ProviderConnectivityPolicy.forProvider("openai-codex");

        assertTrue(policy.isRetryableStatus(507));
        for (String message : List.of(
                "exceeded request retry buffer limit upstream",
                "507 Insufficient Storage: exceeded request retry context buffer limit upstream",
                "EXCEEDED REQUEST RETRY BUFFER LIMIT")) {
            assertTrue(policy.isRetryableFailure(new IOException(message)), message);
            assertTrue(policy.isRetryableFailure(new IllegalStateException(
                    "Codex request failed", new IOException(message))), message);
            assertFalse(DirectLlmClient.isContextOverflowFailure(507, message),
                    "an upstream retry buffer is not the model's context window");
        }
        assertFalse(policy.isRetryableStatus(413));
        assertFalse(policy.isRetryableFailure(new IOException("Maximum context length exceeded")));
        assertFalse(policy.isRetryableFailure(new IOException("Insufficient Storage")),
                "without a status code or retry-buffer signal, storage failures stay terminal");
    }

    @Test
    void retryAfterSecondsAndDatesAreHonoredAndCapped() {
        ProviderConnectivityPolicy policy = new ProviderConnectivityPolicy(
                Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(2),
                Duration.ofSeconds(2), 3, Duration.ofMillis(10), Duration.ofSeconds(2));
        HttpHeaders seconds = HttpHeaders.of(
                Map.of("Retry-After", List.of("1")), (name, value) -> true);
        assertEquals(Duration.ofSeconds(1), policy.retryDelay(1, seconds));

        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        String date = ZonedDateTime.ofInstant(now.plusSeconds(5), ZoneOffset.UTC)
                .format(DateTimeFormatter.RFC_1123_DATE_TIME);
        HttpHeaders dated = HttpHeaders.of(
                Map.of("Retry-After", List.of(date)), (name, value) -> true);
        assertEquals(Duration.ofSeconds(5),
                ProviderConnectivityPolicy.retryAfter(dated, now).orElseThrow());
        HttpHeaders longDelay = HttpHeaders.of(
                Map.of("Retry-After", List.of("5")), (name, value) -> true);
        assertEquals(Duration.ofSeconds(2), policy.retryDelay(1, longDelay),
                "provider Retry-After must remain bounded by the CLI retry budget");
    }

    @Test
    void zaiGetsDedicatedRetryBudgetAndExponentialBackoffWindow() {
        ProviderConnectivityPolicy zai = ProviderConnectivityPolicy.forProvider("zai");

        assertEquals(6, zai.maxAttempts());
        assertEquals(Duration.ofSeconds(20), zai.connectTimeout());
        assertEquals(Duration.ofSeconds(180), zai.streamIdleTimeout());
        assertEquals(Duration.ofSeconds(1), zai.retryDelay(1, null));
        assertEquals(Duration.ofSeconds(2), zai.retryDelay(2, null));
        assertEquals(Duration.ofSeconds(4), zai.retryDelay(3, null));
        assertEquals(Duration.ofSeconds(8), zai.retryDelay(4, null));
        assertEquals(Duration.ofSeconds(16), zai.retryDelay(5, null));
        assertEquals(Duration.ofSeconds(16), zai.retryDelay(6, null));
    }

    @Test
    void retriesTransportDropsEdgeStatusesAndZaiTransientCodesWithoutRetryingPermanentErrors() {
        ProviderConnectivityPolicy zai = ProviderConnectivityPolicy.forProvider("zai");

        for (int status : new int[]{520, 521, 522, 523, 524, 525, 526, 530}) {
            assertTrue(zai.isRetryableStatus(status), "edge status " + status + " must retry");
        }
        assertTrue(zai.isRetryableFailure(new SocketTimeoutException("Read timed out")));
        assertTrue(zai.isRetryableFailure(new ClosedChannelException()));
        assertTrue(zai.isRetryableFailure(new UnresolvedAddressException()));
        assertTrue(zai.isRetryableFailure(new SSLException("Read timed out")));
        assertTrue(zai.isRetryableFailure(new SSLHandshakeException("Remote host terminated the handshake")));
        SSLHandshakeException eofHandshake = new SSLHandshakeException("handshake aborted");
        eofHandshake.initCause(new EOFException("peer reset"));
        assertTrue(zai.isRetryableFailure(eofHandshake));

        assertFalse(zai.isRetryableFailure(new SSLHandshakeException("PKIX path building failed")));
        SSLHandshakeException certHandshake = new SSLHandshakeException("bad cert");
        certHandshake.initCause(new CertificateException("untrusted"));
        assertFalse(zai.isRetryableFailure(certHandshake));
        assertFalse(zai.isRetryableFailure(new InterruptedException("cancelled")));

        for (String ioMsg : List.of(
                "EOF reached while reading",
                "early EOF",
                "RST_STREAM received",
                "REFUSED_STREAM",
                "too many concurrent streams",
                "Broken pipe",
                "Network is unreachable",
                "Socket closed",
                "Read timed out")) {
            assertTrue(zai.isRetryableFailure(new IOException(ioMsg)), ioMsg);
        }

        for (String zaiEnvelope : List.of(
                "{\"error\":{\"code\":\"1302\",\"message\":\"Rate limit reached for requests\"}}",
                "{\"error\":{\"code\":\"1303\",\"message\":\"High concurrency usage\"}}",
                "{\"error\":{\"code\":\"1305\",\"message\":\"Service busy\"}}",
                "{\"error\":{\"code\":\"1234\",\"message\":\"Network error, please try again later\"}}",
                "{\"error\":{\"code\":\"1200\",\"message\":\"API Call Error\"}}",
                "{\"error\":{\"code\":\"1230\",\"message\":\"API call process error\"}}",
                "{\"type\":\"network_error\",\"message\":\"Provider stream terminated with network_error\"}")) {
            assertTrue(zai.isRetryableFailure(new IOException(zaiEnvelope)), zaiEnvelope);
        }

        assertFalse(zai.isRetryableFailure(new IOException(
                "{\"error\":{\"code\":\"1210\",\"message\":\"Invalid API parameter, please check the documentation.\"}}")));
        assertFalse(zai.isRetryableFailure(new IOException(
                "{\"error\":{\"code\":\"1113\",\"message\":\"Insufficient balance or no resource package.\"}}")));
        assertFalse(zai.isRetryableFailure(new IOException(
                "{\"error\":{\"code\":\"1308\",\"message\":\"Usage limit reached for 5 hour.\"}}")));
    }
}
