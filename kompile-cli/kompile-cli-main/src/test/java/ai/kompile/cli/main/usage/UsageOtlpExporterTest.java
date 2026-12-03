/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class UsageOtlpExporterTest {

    private HttpServer collector;
    private final BlockingQueue<String> received = new LinkedBlockingQueue<>();

    @BeforeEach
    void startCollector() throws IOException {
        collector = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        collector.createContext("/v1/logs", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("{}".getBytes(StandardCharsets.UTF_8));
            }
        });
        collector.start();
    }

    @AfterEach
    void stopCollector() {
        collector.stop(0);
    }

    private String endpoint() {
        return "http://127.0.0.1:" + collector.getAddress().getPort() + "/v1/logs";
    }

    @Test
    void kompileEntryIsExportedAsGenAiRecordWithCostAndOtelEntryIsSkipped() throws Exception {
        try (UsageOtlpExporter exporter = new UsageOtlpExporter(endpoint(), false, 16)) {
            // A receiver-recorded entry is not sent back out unless includeReceived is set.
            assertFalse(exporter.offer(entry("otel:claude-code", "claude-code-s1", 10, 0)));
            assertTrue(exporter.offer(entry("kompile", "chat-1", 1200, 300)));

            JsonNode record = firstRecord(poll());
            assertEquals("kompile", value(record, "kompile.source"));
            assertEquals("chat-1", value(record, "kompile.session.id"));
            assertEquals("chat-1", value(record, "gen_ai.conversation.id"));
            assertEquals("anthropic", value(record, "gen_ai.provider.name"));
            assertEquals("claude-sonnet-5-5", value(record, "gen_ai.request.model"));
            // gen_ai.usage.input_tokens includes the cache tokens; the journal's input does not.
            assertEquals("1200", value(record, "gen_ai.usage.input_tokens"));
            assertEquals("300", value(record, "gen_ai.usage.output_tokens"));
            assertEquals("0", value(record, "gen_ai.usage.cache_read.input_tokens"));
            assertNotNull(value(record, "kompile.cost.usd"), "priced entries carry their cost");
        }
    }

    @Test
    void receivedEntriesAreExportedWhenIncludeReceivedIsSet() throws Exception {
        try (UsageOtlpExporter exporter = new UsageOtlpExporter(endpoint(), true, 16)) {
            assertTrue(exporter.offer(entry("otel:claude-code", "claude-code-s2", 40, 0)));

            JsonNode record = firstRecord(poll());
            assertEquals("otel:claude-code", value(record, "kompile.source"));
            assertEquals("claude-code-s2", value(record, "kompile.session.id"));
        }
    }

    @Test
    void offerNeverBlocksOrThrowsWithoutAnEndpoint() {
        // Under the temporary home there is no usage-telemetry.json, so no exporter is configured.
        UsageOtlpExporter.offerShared(entry("kompile", "chat-x", 1, 1));
    }

    @Test
    void nonHttpEndpointIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new UsageOtlpExporter("ftp://127.0.0.1/v1/logs", false, 4));
    }

    private static TokenUsageJournal.Entry entry(String source, String session, long input, long output) {
        TokenUsageJournal.Detail detail = new TokenUsageJournal.Detail(0, 0, source, "req-" + session, null,
                null, 950L, null, null);
        TokenUsageJournal.Entry raw = new TokenUsageJournal.Entry(Instant.parse("2026-11-21T10:00:00Z"), session,
                null, "claude-code", "anthropic", "claude-sonnet-5-5", input, output, 0, 0, null, 0, detail);
        // Price it the same way the journal does on append, so the cost attribute path is exercised.
        return TokenUsageJournal.priced(raw, ModelPriceCatalog.shared());
    }

    private String poll() throws InterruptedException {
        String body = received.poll(5, TimeUnit.SECONDS);
        assertNotNull(body, "the collector received no export within 5 seconds");
        return body;
    }

    private static JsonNode firstRecord(String body) throws IOException {
        return JsonUtils.standardMapper().readTree(body).path("resourceLogs").get(0)
                .path("scopeLogs").get(0).path("logRecords").get(0);
    }

    private static Optional<JsonNode> attribute(JsonNode record, String key) {
        for (JsonNode attribute : record.path("attributes")) {
            if (key.equals(attribute.path("key").asText())) return Optional.of(attribute.path("value"));
        }
        return Optional.empty();
    }

    private static String value(JsonNode record, String key) {
        return attribute(record, key).map(v -> {
            if (v.has("stringValue")) return v.get("stringValue").asText();
            if (v.has("intValue")) return v.get("intValue").asText();
            return v.path("doubleValue").asText();
        }).orElse(null);
    }
}
