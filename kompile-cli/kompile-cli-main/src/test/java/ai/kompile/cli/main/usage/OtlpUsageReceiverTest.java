/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class OtlpUsageReceiverTest {

    /** 2023-11-14: inside every window the tests read. */
    private static final String T = "1700000000000000000";
    private static final String SESSION = "9f2c1e4a-7b3d-4e8f-a1c2-d3e4f5a6b7c8";

    @TempDir
    Path conversations;

    @TempDir
    Path claudeProjects;

    @TempDir
    Path statusDir;

    private OtlpUsageReceiver receiver;

    @AfterEach
    void stopReceiver() {
        if (receiver != null) receiver.stop();
    }

    private OtlpUsageReceiver newReceiver() {
        return new OtlpUsageReceiver("127.0.0.1", 0, conversations, claudeProjects,
                statusDir.resolve("receiver-status.json"), OtlpUsageMappings.shipped());
    }

    @Test
    void claudeApiRequestBecomesPricedJournalEntry() throws Exception {
        OtlpUsageReceiver r = newReceiver();
        r.ingest(false, json(logs(str("service.name", "claude-code"), apiRequest(SESSION, "req_1"))));

        List<TokenUsageJournal.Entry> entries = journal();
        assertEquals(1, entries.size());
        TokenUsageJournal.Entry e = entries.get(0);
        assertEquals("claude-code-" + SESSION, e.sessionId());
        assertEquals("claude-code", e.agent());
        assertEquals("anthropic", e.provider());
        assertEquals("claude-sonnet-5-5", e.model());
        assertEquals(1200, e.input(), "Claude Code's input already excludes cache, so it is kept as reported");
        assertEquals(300, e.output());
        assertEquals(5000, e.cacheRead());
        assertEquals(800, e.cacheWrite());
        assertEquals("otel:claude-code", e.detail().source());
        assertEquals("req_1", e.detail().requestId());
        assertEquals("repl_main_thread", e.detail().querySource());
        assertEquals(4200L, (long) e.detail().durationMs());
        assertEquals(0.0123, e.detail().vendorCostUsd().doubleValue(), 1e-12);
        assertNull(e.projectDirectory(), "no transcript on disk, so no project");
        // 1200 input at $2/M, 300 output at $10/M, 5000 reads at $0.10/M, 800 writes at the 1h default $4/M.
        assertNotNull(e.costUsd());
        assertEquals(0.0091, e.costUsd().doubleValue(), 1e-9);
        assertTrue(Files.isRegularFile(statusDir.resolve("receiver-status.json")), "status snapshot written");
        assertEquals(1, r.counts().appended());
    }

    @Test
    void eventNameAttributeVariantIsMapped() throws Exception {
        OtlpUsageReceiver r = newReceiver();
        String rec = "{\"timeUnixNano\":\"" + T + "\",\"attributes\":["
                + str("event.name", "claude_code.api_request") + "," + str("session.id", SESSION) + ","
                + num("input_tokens", 10) + "," + num("output_tokens", 2) + "," + str("request_id", "req_evt") + "]}";
        r.ingest(false, json(logs(str("service.name", "claude-code"), rec)));

        List<TokenUsageJournal.Entry> entries = journal();
        assertEquals(1, entries.size());
        assertEquals("req_evt", entries.get(0).detail().requestId());
        assertEquals(10, entries.get(0).input());
    }

    @Test
    void kompileManagedResourceIsSkipped() throws Exception {
        OtlpUsageReceiver r = newReceiver();
        r.ingest(false, json(logs(str("service.name", "claude-code") + "," + str("kompile.managed", "true"),
                apiRequest(SESSION, "req_managed"))));

        assertTrue(journal().isEmpty(), "Kompile journals its own launched sessions");
        assertEquals(1, r.counts().managedSkipped());
        assertEquals(0, r.counts().appended());
    }

    @Test
    void duplicateRequestIdIsDroppedEvenAfterRestart() throws Exception {
        OtlpUsageReceiver first = newReceiver();
        String batch = logs(str("service.name", "claude-code"), apiRequest(SESSION, "req_dup"));
        first.ingest(false, json(batch));
        first.ingest(false, json(batch));
        assertEquals(1, journal().size());
        assertEquals(1, first.counts().duplicates());

        // A restarted receiver learns the journal's request ids on first sight of the session.
        OtlpUsageReceiver restarted = newReceiver();
        restarted.ingest(false, json(batch));
        assertEquals(1, journal().size());
        assertEquals(1, restarted.counts().duplicates());
    }

    @Test
    void genAiSpanSubtractsCacheFromInputAndLeavesUnpricedRouteCostless() throws Exception {
        OtlpUsageReceiver r = newReceiver();
        String span = "{\"startTimeUnixNano\":\"" + T + "\",\"attributes\":["
                + str("gen_ai.conversation.id", "conv-9") + ","
                + str("gen_ai.provider.name", "acme") + ","
                + str("gen_ai.response.id", "resp-1") + ","
                + num("gen_ai.usage.input_tokens", 1000) + ","
                + num("gen_ai.usage.output_tokens", 50) + ","
                + num("gen_ai.usage.cache_read.input_tokens", 600) + ","
                + num("gen_ai.usage.cache_creation.input_tokens", 100) + "]}";
        r.ingest(true, json(traces(str("service.name", "my-agent"), span)));

        List<TokenUsageJournal.Entry> entries = journal();
        assertEquals(1, entries.size());
        TokenUsageJournal.Entry e = entries.get(0);
        assertEquals("otel-conv-9", e.sessionId());
        assertEquals("otel:my-agent", e.detail().source());
        assertEquals("my-agent", e.agent());
        assertEquals("acme", e.provider());
        assertEquals(300, e.input(), "GenAI input includes cache reads and writes; the journal stores it without");
        assertEquals(600, e.cacheRead());
        assertEquals(100, e.cacheWrite());
        assertEquals(50, e.output());
        assertEquals("resp-1", e.detail().requestId());
        assertNull(e.costUsd(), "an unpriced route has no cost, never $0");
    }

    @Test
    void projectDirectoryComesFromTheClaudeTranscript() throws Exception {
        Path transcriptDir = Files.createDirectories(claudeProjects.resolve("-work-app"));
        Files.writeString(transcriptDir.resolve(SESSION + ".jsonl"),
                "{\"type\":\"summary\"}\n{\"cwd\":\"/work/app\",\"sessionId\":\"" + SESSION + "\"}\n",
                StandardCharsets.UTF_8);
        OtlpUsageReceiver r = newReceiver();
        r.ingest(false, json(logs(str("service.name", "claude-code"), apiRequest(SESSION, "req_cwd"))));

        assertEquals("/work/app", journal().get(0).projectDirectory());
    }

    /**
     * Observed 2026-11-22: four workers launched by a Kompile MCP server built before the managed
     * marker exported unmarked telemetry, and their 140 requests were journaled a second time.
     * A headless run is Kompile's own worker unless configured otherwise.
     */
    @Test
    void headlessSessionsAreSkippedUnlessIncluded() throws Exception {
        Path transcriptDir = Files.createDirectories(claudeProjects.resolve("-work-app"));
        Files.writeString(transcriptDir.resolve(SESSION + ".jsonl"),
                "{\"type\":\"session-owner\"}\n{\"cwd\":\"/work/app\",\"entrypoint\":\"sdk-cli\",\"sessionId\":\""
                        + SESSION + "\"}\n", StandardCharsets.UTF_8);
        OtlpUsageReceiver r = newReceiver();
        r.ingest(false, json(logs(str("service.name", "claude-code"), apiRequest(SESSION, "req_headless"))));
        assertTrue(journal().isEmpty());
        assertEquals(1, r.counts().managedSkipped());

        OtlpUsageReceiver included = newReceiver().includeHeadless(true);
        included.ingest(false, json(logs(str("service.name", "claude-code"), apiRequest(SESSION, "req_headless"))));
        assertEquals(1, journal().size());
        assertEquals(1, included.counts().appended());
    }

    @Test
    void kompileEntrypointSessionsAreSkippedUnlessIncluded() throws Exception {
        String kompileSession = "22222222-3333-4444-5555-666666666666";
        Path transcriptDir = Files.createDirectories(claudeProjects.resolve("-work-app"));
        Files.writeString(transcriptDir.resolve(kompileSession + ".jsonl"),
                "{\"type\":\"session-owner\"}\n{\"cwd\":\"/work/app\",\"entrypoint\":\"kompile\",\"sessionId\":\""
                        + kompileSession + "\"}\n", StandardCharsets.UTF_8);
        OtlpUsageReceiver r = newReceiver();
        r.ingest(false, json(logs(str("service.name", "claude-code"), apiRequest(kompileSession, "req_kompile"))));
        assertTrue(journal().isEmpty());
        assertEquals(1, r.counts().managedSkipped());

        OtlpUsageReceiver included = newReceiver().includeHeadless(true);
        included.ingest(false, json(logs(str("service.name", "claude-code"), apiRequest(kompileSession, "req_kompile"))));
        assertEquals(1, journal().size());
        assertEquals(1, included.counts().appended());
    }

    @Test
    void theHeadlessOptionIsReadFromTheReceiverConfig() throws Exception {
        Path file = Files.createDirectories(claudeProjects.resolve("cfg")).resolve("usage-telemetry.json");
        Files.writeString(file, "{\"receiver\":{\"includeHeadless\":true}}", StandardCharsets.UTF_8);
        assertTrue(UsageTelemetryConfig.load(file).receiverIncludeHeadless());
        assertFalse(UsageTelemetryConfig.defaults().receiverIncludeHeadless());
    }

    @Test
    void sessionIdThatIsNotAFileNameIsRefused() throws Exception {
        OtlpUsageReceiver r = newReceiver();
        r.ingest(false, json(logs(str("service.name", "claude-code"), apiRequest("../../escape", "req_bad"))));

        assertEquals(0, r.counts().appended());
        assertEquals(1, r.counts().unmapped());
        assertTrue(journal().isEmpty());
        assertFalse(Files.exists(conversations.resolve("..").resolve("escape.token-usage.jsonl")));
    }

    @Test
    void httpEndToEndRecordsAndAnswersOtlpJsonWith200() throws Exception {
        receiver = newReceiver();
        receiver.start();
        String body = logs(str("service.name", "claude-code"), apiRequest(SESSION, "req_http"));

        HttpResponse<String> response = post(receiver.port(), "/v1/logs", "application/json", body.getBytes(StandardCharsets.UTF_8));

        assertEquals(200, response.statusCode());
        assertEquals("{}", response.body());
        assertEquals(1, journal().size());
        assertEquals("req_http", journal().get(0).detail().requestId());
    }

    @Test
    void protobufIsRefusedWith415AndTheProtocolHint() throws Exception {
        receiver = newReceiver();
        receiver.start();

        HttpResponse<String> response = post(receiver.port(), "/v1/logs", "application/x-protobuf",
                new byte[]{0x0a, 0x12, 0x00, (byte) 0xff});

        assertEquals(415, response.statusCode());
        assertTrue(response.body().contains("OTEL_EXPORTER_OTLP_LOGS_PROTOCOL=http/json"), response.body());
        assertTrue(journal().isEmpty());
    }

    @Test
    void getIsRefusedWith405() throws Exception {
        receiver = newReceiver();
        receiver.start();
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + receiver.port() + "/v1/logs")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(405, response.statusCode());
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private List<TokenUsageJournal.Entry> journal() {
        return TokenUsageJournal.read(conversations, null, Instant.EPOCH,
                Instant.parse("2100-01-01T00:00:00Z")).entries();
    }

    private static HttpResponse<String> post(int port, String path, String contentType, byte[] body) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Content-Type", contentType)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String apiRequest(String sessionId, String requestId) {
        return logRecord("claude_code.api_request",
                str("session.id", sessionId), str("model", "claude-sonnet-5-5"),
                num("input_tokens", 1200), num("output_tokens", 300),
                num("cache_read_tokens", 5000), num("cache_creation_tokens", 800),
                usd("cost_usd", 0.0123), str("request_id", requestId),
                num("duration_ms", 4200), str("query_source", "repl_main_thread"));
    }

    private static String str(String key, String value) {
        return "{\"key\":\"" + key + "\",\"value\":{\"stringValue\":\"" + value + "\"}}";
    }

    private static String num(String key, long value) {
        return "{\"key\":\"" + key + "\",\"value\":{\"intValue\":\"" + value + "\"}}";
    }

    private static String usd(String key, double value) {
        return "{\"key\":\"" + key + "\",\"value\":{\"doubleValue\":" + value + "}}";
    }

    private static String logRecord(String body, String... attributes) {
        String bodyField = body == null ? "" : "\"body\":{\"stringValue\":\"" + body + "\"},";
        return "{\"timeUnixNano\":\"" + T + "\"," + bodyField + "\"attributes\":["
                + String.join(",", attributes) + "]}";
    }

    private static String logs(String resourceAttributes, String... records) {
        return "{\"resourceLogs\":[{\"resource\":{\"attributes\":[" + resourceAttributes + "]},"
                + "\"scopeLogs\":[{\"logRecords\":[" + String.join(",", records) + "]}]}]}";
    }

    private static String traces(String resourceAttributes, String... spans) {
        return "{\"resourceSpans\":[{\"resource\":{\"attributes\":[" + resourceAttributes + "]},"
                + "\"scopeSpans\":[{\"spans\":[" + String.join(",", spans) + "]}]}]}";
    }

    private static JsonNode json(String text) throws Exception {
        return JsonUtils.standardMapper().readTree(text);
    }
}
