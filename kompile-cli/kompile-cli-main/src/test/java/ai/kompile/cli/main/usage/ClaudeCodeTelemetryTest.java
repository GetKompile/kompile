/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaudeCodeTelemetryTest {

    private static final int PORT = 14318;
    private static final String ENDPOINT = "http://127.0.0.1:14318/v1/logs";

    @TempDir
    Path dir;

    private Path settings() {
        return dir.resolve("claude").resolve("settings.json");
    }

    private Path state() {
        return dir.resolve("kompile").resolve("telemetry-settings-state.json");
    }

    private JsonNode read(Path file) throws Exception {
        return JsonUtils.standardMapper().readTree(Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void enableMergesKeysIntoEnvAndPreservesEverythingElse() throws Exception {
        Files.createDirectories(settings().getParent());
        String original = "{\"model\":\"opus\",\"env\":{\"FOO\":\"bar\"}}";
        Files.writeString(settings(), original, StandardCharsets.UTF_8);

        ClaudeCodeTelemetry.Outcome outcome = ClaudeCodeTelemetry.enable(settings(), state(), PORT, false);

        assertTrue(outcome.ok(), String.join("\n", outcome.lines()));
        JsonNode root = read(settings());
        assertEquals("opus", root.get("model").asText());
        JsonNode env = root.get("env");
        assertEquals("bar", env.get("FOO").asText());
        assertEquals("1", env.get("CLAUDE_CODE_ENABLE_TELEMETRY").asText());
        assertEquals("otlp", env.get("OTEL_LOGS_EXPORTER").asText());
        assertEquals("http/json", env.get("OTEL_EXPORTER_OTLP_LOGS_PROTOCOL").asText());
        assertEquals(ENDPOINT, env.get("OTEL_EXPORTER_OTLP_LOGS_ENDPOINT").asText());
        assertEquals("none", env.get("OTEL_METRICS_EXPORTER").asText());
        assertEquals(original, Files.readString(settings().resolveSibling("settings.json.kompile-bak")),
                "the one-time backup keeps the original file");
        assertTrue(outcome.lines().stream().anyMatch(l -> l.contains("Only new Claude Code sessions")));
        assertTrue(outcome.lines().stream().anyMatch(l -> l.contains("MCP server or `kompile chat` must be running")));
    }

    @Test
    void enableIsIdempotentAndDoesNotRewriteTheFile() throws Exception {
        ClaudeCodeTelemetry.enable(settings(), state(), PORT, false);
        String afterFirst = Files.readString(settings());

        ClaudeCodeTelemetry.Outcome again = ClaudeCodeTelemetry.enable(settings(), state(), PORT, false);

        assertTrue(again.ok());
        assertEquals(afterFirst, Files.readString(settings()));
        assertTrue(again.lines().get(0).contains("already points at Kompile"));
    }

    @Test
    void conflictingValueIsRefusedUntilForced() throws Exception {
        Files.createDirectories(settings().getParent());
        Files.writeString(settings(), "{\"env\":{\"OTEL_EXPORTER_OTLP_LOGS_PROTOCOL\":\"grpc\"}}");

        ClaudeCodeTelemetry.Outcome refused = ClaudeCodeTelemetry.enable(settings(), state(), PORT, false);

        assertFalse(refused.ok());
        assertTrue(refused.lines().stream().anyMatch(l -> l.contains("OTEL_EXPORTER_OTLP_LOGS_PROTOCOL")),
                String.join("\n", refused.lines()));
        assertTrue(refused.lines().stream().anyMatch(l -> l.contains("--force")));
        assertEquals("grpc", read(settings()).get("env").get("OTEL_EXPORTER_OTLP_LOGS_PROTOCOL").asText(),
                "a refused enable writes nothing");

        ClaudeCodeTelemetry.Outcome forced = ClaudeCodeTelemetry.enable(settings(), state(), PORT, true);

        assertTrue(forced.ok());
        assertEquals("http/json", read(settings()).get("env").get("OTEL_EXPORTER_OTLP_LOGS_PROTOCOL").asText());
    }

    @Test
    void existingMetricsExporterIsLeftAlone() throws Exception {
        Files.createDirectories(settings().getParent());
        Files.writeString(settings(), "{\"env\":{\"OTEL_METRICS_EXPORTER\":\"otlp\"}}");

        ClaudeCodeTelemetry.enable(settings(), state(), PORT, false);

        assertEquals("otlp", read(settings()).get("env").get("OTEL_METRICS_EXPORTER").asText());
    }

    @Test
    void disableRemovesOnlyTheKeysKompileWroteAndKeepsChangedOnes() throws Exception {
        Files.createDirectories(settings().getParent());
        Files.writeString(settings(), "{\"model\":\"opus\",\"env\":{\"FOO\":\"bar\"}}");
        ClaudeCodeTelemetry.enable(settings(), state(), PORT, false);
        // The user repoints the endpoint after enable: Kompile must not remove a value it did not last write.
        JsonNode root = read(settings());
        ((ObjectNode) root.get("env"))
                .put("OTEL_EXPORTER_OTLP_LOGS_ENDPOINT", "http://collector.example:4318/v1/logs");
        Files.writeString(settings(), root.toPrettyString());

        ClaudeCodeTelemetry.Outcome outcome = ClaudeCodeTelemetry.disable(settings(), state());

        assertTrue(outcome.ok());
        JsonNode after = read(settings());
        assertEquals("opus", after.get("model").asText());
        JsonNode env = after.get("env");
        assertEquals("bar", env.get("FOO").asText());
        assertEquals("http://collector.example:4318/v1/logs", env.get("OTEL_EXPORTER_OTLP_LOGS_ENDPOINT").asText());
        assertNull(env.get("CLAUDE_CODE_ENABLE_TELEMETRY"));
        assertNull(env.get("OTEL_LOGS_EXPORTER"));
        assertNull(env.get("OTEL_EXPORTER_OTLP_LOGS_PROTOCOL"));
        assertNull(env.get("OTEL_METRICS_EXPORTER"));
        assertTrue(outcome.lines().stream().anyMatch(l -> l.contains("OTEL_EXPORTER_OTLP_LOGS_ENDPOINT")));
    }

    @Test
    void enableThenDisableRoundTripsToTheOriginalShapeWhenNoFileExisted() throws Exception {
        ClaudeCodeTelemetry.enable(settings(), state(), PORT, false);
        ClaudeCodeTelemetry.Outcome outcome = ClaudeCodeTelemetry.disable(settings(), state());

        assertTrue(outcome.ok());
        assertTrue(read(settings()).isObject());
        assertNull(read(settings()).get("env"), "an env object that only held Kompile's keys is removed");
        assertEquals(0, read(state()).size(), "state drops the entry once it is disabled");
    }

    @Test
    void disableLeavesPreexistingEqualValuesAlone() throws Exception {
        Files.createDirectories(settings().getParent());
        // The user already had telemetry on before Kompile existed: Kompile did not write it, so it must not remove it.
        Files.writeString(settings(), "{\"env\":{\"CLAUDE_CODE_ENABLE_TELEMETRY\":\"1\"}}");
        ClaudeCodeTelemetry.enable(settings(), state(), PORT, false);

        ClaudeCodeTelemetry.disable(settings(), state());

        assertEquals("1", read(settings()).get("env").get("CLAUDE_CODE_ENABLE_TELEMETRY").asText());
    }

    @Test
    void malformedSettingsAreNeverRewritten() throws Exception {
        Files.createDirectories(settings().getParent());
        String broken = "{\"env\": {not json";
        Files.writeString(settings(), broken);

        ClaudeCodeTelemetry.Outcome outcome = ClaudeCodeTelemetry.enable(settings(), state(), PORT, true);

        assertFalse(outcome.ok());
        assertEquals(broken, Files.readString(settings()));
        assertFalse(Files.exists(settings().resolveSibling("settings.json.kompile-bak")));
    }

    @Test
    void statusReportsSettingsReceiverAndNoSnapshot() throws Exception {
        ClaudeCodeTelemetry.enable(settings(), state(), PORT, false);
        UsageTelemetryConfig config = new UsageTelemetryConfig(true, "127.0.0.1", PORT, null, false);

        List<String> lines = ClaudeCodeTelemetry.status(settings(), config, dir.resolve("none.json"), false);

        assertTrue(lines.stream().anyMatch(l -> l.contains("Claude Code telemetry: enabled")), String.join("\n", lines));
        assertTrue(lines.stream().anyMatch(l -> l.contains("Receiver config: enabled at 127.0.0.1:14318")));
        assertTrue(lines.stream().anyMatch(l -> l.contains("no snapshot yet")));
    }
}
