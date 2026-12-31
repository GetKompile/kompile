/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnresolvedAddressException;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Provider-owned connectivity limits for Kompile Chat.
 *
 * <p>Connection establishment, request lifetime, streaming silence and retry cadence are
 * deliberately separate. An HTTP request timeout does not protect an SSE body after
 * {@code BodyHandlers.ofInputStream()} has returned, so callers must also apply
 * {@link #streamIdleTimeout()} while consuming the body.</p>
 */
public record ProviderConnectivityPolicy(
        Duration connectTimeout,
        Duration requestTimeout,
        Duration streamIdleTimeout,
        Duration subprocessIdleTimeout,
        int maxAttempts,
        Duration initialBackoff,
        Duration maxBackoff) {

    public ProviderConnectivityPolicy {
        requirePositive(connectTimeout, "connectTimeout");
        requirePositive(requestTimeout, "requestTimeout");
        requirePositive(streamIdleTimeout, "streamIdleTimeout");
        requirePositive(subprocessIdleTimeout, "subprocessIdleTimeout");
        requirePositive(initialBackoff, "initialBackoff");
        requirePositive(maxBackoff, "maxBackoff");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
        if (maxBackoff.compareTo(initialBackoff) < 0) {
            throw new IllegalArgumentException("maxBackoff must not be shorter than initialBackoff");
        }
    }

    /** Resolve the defaults for one configured provider or native provider adapter. */
    public static ProviderConnectivityPolicy forProvider(String providerId) {
        String provider = providerId == null ? "" : providerId.trim().toLowerCase(Locale.ROOT);
        if (provider.startsWith("peer:")) {
            // Peer-hosted remote/subscription providers may wait on upstream cloud inference over mTLS.
            return remote(20, 180, 3, 1_000);
        }
        return switch (provider) {
            // ChatGPT's Responses path has a reliable event stream and benefits from one
            // extra recovery attempt for transient edge/proxy resets.
            case "openai-codex" -> remote(20, 90, 5, 1_000);
            case "openai", "github-copilot", "xai" -> remote(20, 120, 4, 1_000);
            case "anthropic", "gemini", "deepseek", "openrouter", "radius" ->
                    remote(20, 180, 4, 1_000);
            // Z.AI's coding endpoint sees transient 1302/1305 concurrency/overload bursts
            // and edge drops alongside long GLM thinking streams. Give it a 6-attempt
            // exponential backoff window (1s..16s = 31s total) and 180s idle tolerance.
            case "zai" -> new ProviderConnectivityPolicy(
                    Duration.ofSeconds(20), Duration.ofMinutes(10), Duration.ofSeconds(180),
                    Duration.ofMinutes(10), 6, Duration.ofSeconds(1), Duration.ofSeconds(16));
            case "groq" -> remote(10, 60, 4, 500);

            // Local inference may spend minutes in model load or prefill before producing
            // a token. Keep its TCP failure detection tight without treating compute as a
            // dead connection.
            case "kompile-local", "kompile-peer" -> local(3, 30, 10, 3);
            // Native-session vendors now retry every turn failure (DirectLlmClient's
            // unified loop), so they ride the same four-attempt budget as the remote
            // HTTP vendors instead of giving up after three.
            case "opencode" -> nativeProcess(2, 10, 4);
            // The claude -p transport is also a per-turn native process; the same
            // local-process budget applies (CLI boot counts toward connect).
            case "claude" -> nativeProcess(2, 10, 4);

            // The Kompile app is a local or LAN service with a persistent MCP/SSE lane.
            case "kompile" -> new ProviderConnectivityPolicy(
                    Duration.ofSeconds(10), Duration.ofMinutes(10), Duration.ofMinutes(2),
                    Duration.ofMinutes(10), 4, Duration.ofMillis(500), Duration.ofSeconds(5));
            default -> new ProviderConnectivityPolicy(
                    Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofMinutes(3),
                    Duration.ofMinutes(10), 3, Duration.ofSeconds(1), Duration.ofSeconds(8));
        };
    }

    /**
     * Return the same transport limits with a different replay budget. Utility callers such as
     * real-time judges have their own outer deadline and must not nest a multi-attempt provider
     * retry loop inside it.
     */
    public ProviderConnectivityPolicy withMaxAttempts(int attempts) {
        if (attempts == maxAttempts) {
            return this;
        }
        return new ProviderConnectivityPolicy(
                connectTimeout, requestTimeout, streamIdleTimeout, subprocessIdleTimeout,
                attempts, initialBackoff, maxBackoff);
    }

    private static ProviderConnectivityPolicy remote(
            long connectSeconds, long idleSeconds, int attempts, long backoffMillis) {
        return new ProviderConnectivityPolicy(
                Duration.ofSeconds(connectSeconds), Duration.ofMinutes(10),
                Duration.ofSeconds(idleSeconds), Duration.ofMinutes(10), attempts,
                Duration.ofMillis(backoffMillis), Duration.ofSeconds(10));
    }

    private static ProviderConnectivityPolicy local(
            long connectSeconds, long requestMinutes, long idleMinutes, int attempts) {
        return new ProviderConnectivityPolicy(
                Duration.ofSeconds(connectSeconds), Duration.ofMinutes(requestMinutes),
                Duration.ofMinutes(idleMinutes), Duration.ofMinutes(10), attempts,
                Duration.ofMillis(250), Duration.ofSeconds(2));
    }

    private static ProviderConnectivityPolicy nativeProcess(
            long connectSeconds, long idleMinutes, int attempts) {
        return new ProviderConnectivityPolicy(
                Duration.ofSeconds(connectSeconds), Duration.ofMinutes(30),
                Duration.ofMinutes(idleMinutes), Duration.ofMinutes(idleMinutes), attempts,
                Duration.ofMillis(500), Duration.ofSeconds(4));
    }

    /** HTTP responses that are safe candidates for a bounded replay. */
    public boolean isRetryableStatus(int statusCode) {
        return statusCode == 408 || statusCode == 409 || statusCode == 425
                || statusCode == 429 || statusCode == 500 || statusCode == 502
                || statusCode == 503 || statusCode == 504
                // Codex's upstream proxy reports exhausted request-retry buffering
                // as 507. Replay with the existing budget, not model compaction.
                || statusCode == 507
                // Cloudflare / edge-proxy origin connection and timeout errors
                // (520-526, 530) are transient gateway failures, not bad requests.
                || (statusCode >= 520 && statusCode <= 526) || statusCode == 530
                // 529 is Anthropic's overloaded_error: the provider (or its edge) is
                // temporarily at capacity, not permanently broken.
                || statusCode == 529;
    }

    /**
     * Classify transport failures and provider overload/rate-limit signals without
     * retrying authentication or TLS configuration errors.
     */
    public boolean isRetryableFailure(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof InterruptedException) {
                return false;
            }
            if (current instanceof SSLHandshakeException) {
                return isTransientTlsHandshakeDrop(current);
            }
            if (current instanceof SSLException) {
                return !isPermanentTlsError(current);
            }
            if (current instanceof IdleTimeoutInputStream.StreamIdleTimeoutException
                    || current instanceof HttpConnectTimeoutException
                    || current instanceof HttpTimeoutException
                    || current instanceof SocketTimeoutException
                    || current instanceof ConnectException
                    || current instanceof UnknownHostException
                    || current instanceof UnresolvedAddressException
                    || current instanceof EOFException
                    || current instanceof ClosedChannelException) {
                return true;
            }
            if (current instanceof SocketException) {
                return true;
            }
            if (current instanceof IOException) {
                String message = normalizedMessage(current);
                if (message.equals("closed") || message.contains("connection")
                        || message.contains("stream closed")
                        || message.contains("stream ended") || message.contains("stream reset")
                        || message.contains("goaway")
                        || message.contains("rst_stream") || message.contains("refused_stream")
                        || message.contains("enhance_your_calm")
                        || message.contains("too many concurrent streams")
                        || message.contains("max concurrent streams")
                        || message.contains("premature eof") || message.contains("eof reached")
                        || message.contains("early eof") || message.contains("unexpected eof")
                        || message.contains("unexpected end") || message.contains("no bytes")
                        || message.contains("broken pipe") || message.contains("reset by peer")
                        || message.contains("network is unreachable")
                        || message.contains("no route to host")
                        || message.contains("socket closed") || message.contains("channel closed")
                        || message.contains("read timed out") || message.contains("timed out")
                        || message.contains("error writing to server")
                        || message.contains("received fatal alert")
                        || message.contains("inbound closed")) {
                    return true;
                }
            }
            String message = normalizedMessage(current);
            if (message.contains("connection timed out") || message.contains("connect timeout")
                    || message.contains("turn timed out") || message.contains("provider timed out")
                    || message.contains("connection reset") || message.contains("connection refused")
                    // Relayed transport drops ("Connection Error: Connection Closed") arrive
                    // as IllegalStateException-style envelopes from native transports and
                    // the Kompile server's SSE error events, not IOExceptions; the same
                    // words there mean the same transient drop and must consume the
                    // retry budget instead of ending the conversation.
                    || message.contains("connection closed") || message.contains("connection error")
                    || message.contains("upstream connect error") || message.contains("disconnect/reset")
                    // Z.AI signals mid-stream transport drops via finish_reason=network_error
                    // and business code 1234 ("Network error, please try again later").
                    || message.contains("network_error") || message.contains("network error")
                    // The same Codex proxy failure may arrive in an SSE envelope
                    // or a native CLI exception without an HTTP status.
                    || (message.contains("exceed")
                    && (message.contains("request retry buffer")
                    || message.contains("request retry context buffer")))
                    // In-band provider failure text: mid-stream "Overloaded" events and
                    // rate-limit envelopes delivered inside a 200 SSE stream.
                    || message.contains("overloaded")
                    || message.contains("rate limit") || message.contains("rate_limit")
                    || message.contains("too many requests") || message.contains("high concurrency")
                    || message.contains("try again later")
                    || message.contains("temporarily unavailable")
                    || message.contains("service unavailable")
                    || message.contains("bad gateway") || message.contains("gateway timeout")
                    || message.contains("server busy") || message.contains("system busy")
                    || containsZaiTransientCode(message)
                    // OpenRouter wraps a routed upstream failure as
                    // {"error":{"message":"Provider returned error","code":429,...}}
                    // inside a 200 stream: the wrap text carries no rate-limit words
                    // and OpenRouter itself did not reject the request, so the wrap
                    // is a transient-upstream signal worth the bounded retry budget.
                    // When the wrapped failure was a request-shape problem, the
                    // retries fail fast and the terminal message names the upstream
                    // provider and its raw error instead of the bare wrap.
                    || message.contains("provider returned error")
                    // OpenAI-compatible servers signal transient server-side failures
                    // with these typed envelopes ("type":"server_error" is their 5xx
                    // equivalent), so classify on the type token, not the human
                    // message.
                    || message.contains("\"server_error\"")
                    || message.contains("\"api_error\"")
                    || message.contains("\"internal_error\"")
                    // An envelope that only says "Unknown error" is the provider
                    // admitting a server-side failure it cannot describe; it is
                    // never a request-shape problem worth dying on immediately.
                    || message.contains("unknown error")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Certificate and trust-configuration failures will never heal on retry; transient
     * socket drops during TLS handshake (peer reset / EOF / read timeout) will.
     */
    private static boolean isTransientTlsHandshakeDrop(Throwable handshakeFailure) {
        if (isPermanentTlsError(handshakeFailure)) {
            return false;
        }
        String message = normalizedMessage(handshakeFailure);
        if (message.contains("remote host terminated")
                || message.contains("connection reset")
                || message.contains("broken pipe")
                || message.contains("unexpected eof")
                || message.contains("read timed out")
                || message.contains("timed out")) {
            return true;
        }
        for (Throwable cause = handshakeFailure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof EOFException
                    || cause instanceof SocketException
                    || cause instanceof SocketTimeoutException
                    || cause instanceof ClosedChannelException) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPermanentTlsError(Throwable tlsFailure) {
        for (Throwable current = tlsFailure; current != null; current = current.getCause()) {
            if (current instanceof CertificateException
                    || current instanceof CertPathBuilderException
                    || current instanceof CertPathValidatorException) {
                return true;
            }
            String message = normalizedMessage(current);
            if (message.contains("pkix")
                    || message.contains("certification path")
                    || message.contains("certificate")
                    || message.contains("bad_certificate")
                    || message.contains("unknown_ca")
                    || message.contains("unsupported_protocol")
                    || message.contains("protocol_version")
                    || message.contains("no cipher suites")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Z.AI transient business error codes (docs.z.ai/api-reference/api-code):
     * 1200/1230 (internal API call error), 1234 (network error), 1302 (request rate limit),
     * 1303 (high concurrency), 1305 (service temporarily overloaded). Quota codes
     * (1113, 1308-1310, 1314, 1316-1321) are deliberately excluded and classified terminal.
     */
    private static boolean containsZaiTransientCode(String normalizedMessage) {
        for (String code : new String[]{"1200", "1230", "1234", "1302", "1303", "1305"}) {
            if (normalizedMessage.contains("\"code\":\"" + code + "\"")
                    || normalizedMessage.contains("\"code\": \"" + code + "\"")
                    || normalizedMessage.contains("\"code\":" + code)
                    || normalizedMessage.contains("\"code\": " + code)) {
                return true;
            }
        }
        return false;
    }

    /** Exponential backoff, honoring a provider Retry-After response when present. */
    public Duration retryDelay(int failedAttempt, HttpHeaders headers) {
        Optional<Duration> retryAfter = retryAfter(headers, Instant.now());
        if (retryAfter.isPresent()) {
            return min(maxBackoff, retryAfter.get());
        }
        int exponent = Math.max(0, Math.min(30, failedAttempt - 1));
        long multiplier = 1L << exponent;
        long initialMillis = initialBackoff.toMillis();
        long delayMillis;
        try {
            delayMillis = Math.multiplyExact(initialMillis, multiplier);
        } catch (ArithmeticException ignored) {
            delayMillis = Long.MAX_VALUE;
        }
        return min(maxBackoff, Duration.ofMillis(delayMillis));
    }

    static Optional<Duration> retryAfter(HttpHeaders headers, Instant now) {
        if (headers == null) return Optional.empty();
        Optional<String> value = headers.firstValue("Retry-After");
        if (value.isEmpty() || value.get().isBlank()) return Optional.empty();
        String raw = value.get().trim();
        try {
            long seconds = Long.parseLong(raw);
            return Optional.of(Duration.ofSeconds(Math.max(0L, seconds)));
        } catch (NumberFormatException ignored) {
            try {
                Instant retryAt = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant();
                return Optional.of(Duration.between(now, retryAt).isNegative()
                        ? Duration.ZERO : Duration.between(now, retryAt));
            } catch (DateTimeParseException ignoredDate) {
                return Optional.empty();
            }
        }
    }

    private static Duration min(Duration left, Duration right) {
        return left.compareTo(right) <= 0 ? left : right;
    }

    private static String normalizedMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null ? "" : message.toLowerCase(Locale.ROOT);
    }

    private static void requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }
}
