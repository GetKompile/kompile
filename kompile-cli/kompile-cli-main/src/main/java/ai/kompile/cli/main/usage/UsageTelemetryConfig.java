/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@code ~/.kompile/config/usage-telemetry.json}: whether this Kompile runs the local OpenTelemetry
 * usage receiver, where it listens, and whether recorded requests are also exported to an OTLP
 * endpoint. A missing or unreadable file means the defaults; config must never stop startup.
 *
 * <pre>
 * {"receiver": {"enabled": true, "host": "127.0.0.1", "port": 14318, "includeHeadless": false},
 *  "export":   {"endpoint": null, "includeReceived": false}}
 * </pre>
 */
public record UsageTelemetryConfig(boolean receiverEnabled, String receiverHost, int receiverPort,
                                   String exportEndpoint, boolean exportIncludeReceived,
                                   boolean receiverIncludeHeadless) {

    public UsageTelemetryConfig(boolean receiverEnabled, String receiverHost, int receiverPort,
                                String exportEndpoint, boolean exportIncludeReceived) {
        this(receiverEnabled, receiverHost, receiverPort, exportEndpoint, exportIncludeReceived, false);
    }

    public static final String USER_FILE = "usage-telemetry.json";
    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 14318;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    public static UsageTelemetryConfig defaults() {
        return new UsageTelemetryConfig(true, DEFAULT_HOST, DEFAULT_PORT, null, false);
    }

    public static Path file() {
        return KompileHome.configDirectory().toPath().resolve(USER_FILE);
    }

    public static UsageTelemetryConfig load() {
        return load(file());
    }

    public static UsageTelemetryConfig load(Path file) {
        UsageTelemetryConfig defaults = defaults();
        try {
            if (file == null || !Files.isRegularFile(file)) return defaults;
            JsonNode root = MAPPER.readTree(Files.readString(file));
            if (root == null || !root.isObject()) return defaults;
            JsonNode receiver = root.path("receiver");
            JsonNode export = root.path("export");
            JsonNode enabled = receiver.get("enabled");
            JsonNode port = receiver.get("port");
            JsonNode includeReceived = export.get("includeReceived");
            JsonNode includeHeadless = receiver.get("includeHeadless");
            int resolvedPort = port != null && port.canConvertToInt() ? port.asInt() : DEFAULT_PORT;
            if (resolvedPort < 0 || resolvedPort > 65535) resolvedPort = DEFAULT_PORT;
            String host = text(receiver, "host");
            String endpoint = text(export, "endpoint");
            return new UsageTelemetryConfig(
                    enabled == null || !enabled.isBoolean() || enabled.asBoolean(),
                    host.isEmpty() ? DEFAULT_HOST : host,
                    resolvedPort,
                    endpoint.isEmpty() ? null : endpoint,
                    includeReceived != null && includeReceived.isBoolean() && includeReceived.asBoolean(),
                    includeHeadless != null && includeHeadless.isBoolean() && includeHeadless.asBoolean());
        } catch (Exception malformed) {
            return defaults;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText().strip() : "";
    }
}
