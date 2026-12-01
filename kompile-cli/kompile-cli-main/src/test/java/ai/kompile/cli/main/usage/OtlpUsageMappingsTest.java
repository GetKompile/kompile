/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OtlpUsageMappingsTest {

    @TempDir
    Path dir;

    @Test
    void templatesTakeTheFirstNonBlankAlternativeAndNullWhenNothingResolves() {
        Map<String, String> attributes = Map.of("gen_ai.conversation.id", "c1", "service.name", "agent");

        assertEquals("otel-c1", OtlpUsageMappings.resolve("otel-{session.id|gen_ai.conversation.id}", attributes));
        assertEquals("otel:agent", OtlpUsageMappings.resolve("otel:{service.name}", attributes));
        assertEquals("literal", OtlpUsageMappings.resolve("literal", attributes));
        assertNull(OtlpUsageMappings.resolve("otel:{missing}", attributes), "an unresolved placeholder drops the value");
        assertNull(OtlpUsageMappings.resolve(null, attributes));
        assertNull(OtlpUsageMappings.resolve("{blank}", Map.of("blank", "  ")));
    }

    @Test
    void shippedMappingsMatchClaudeCodeApiRequestsBeforeTheGenericOne() {
        OtlpUsageMappings shipped = OtlpUsageMappings.shipped();

        assertEquals(2, shipped.mappings().size());
        OtlpUsageMappings.Mapping claude = shipped.match("claude_code.api_request", Map.of("session.id", "s"));
        assertEquals("claude-code-api-request", claude.name());
        assertEquals("otel:claude-code", claude.field("source"));
        assertTrue(claude.claudeSessionProject());

        OtlpUsageMappings.Mapping generic = shipped.match(null, Map.of("gen_ai.usage.input_tokens", "5"));
        assertEquals("genai-semantic-conventions", generic.name());
        assertTrue(generic.inputIncludesCache());

        assertNull(shipped.match("some.other.event", Map.of()), "an unrelated record is not a usage request");
    }

    @Test
    void eventNameMatchesEitherTheBodyOrTheEventNameAttribute() {
        OtlpUsageMappings shipped = OtlpUsageMappings.shipped();

        assertEquals("claude-code-api-request",
                shipped.match(null, Map.of("event.name", "claude_code.api_request")).name());
    }

    @Test
    void userMappingsAreTriedBeforeTheShippedOnes() throws Exception {
        Path user = dir.resolve("otel-usage-mappings.json");
        Files.writeString(user, """
                {"schemaVersion": 1, "mappings": [
                  {"name": "custom", "eventName": "vendor.usage",
                   "fields": {"sessionId": "v-{session.id}", "source": "otel:vendor", "input": "{in}"}}
                ]}
                """, StandardCharsets.UTF_8);

        OtlpUsageMappings loaded = OtlpUsageMappings.load(user);

        assertEquals("custom", loaded.mappings().get(0).name());
        assertEquals("claude-code-api-request", loaded.mappings().get(1).name());
        assertEquals(3, loaded.mappings().size());
    }

    @Test
    void aUserFileWithTheWrongSchemaOrMalformedJsonIsIgnored() throws Exception {
        Path wrongSchema = dir.resolve("wrong.json");
        Files.writeString(wrongSchema, "{\"schemaVersion\": 2, \"mappings\": [{\"name\": \"x\"}]}");
        assertEquals(2, OtlpUsageMappings.load(wrongSchema).mappings().size());

        Path broken = dir.resolve("broken.json");
        Files.writeString(broken, "{ not json");
        assertEquals(2, OtlpUsageMappings.load(broken).mappings().size());
        assertEquals(2, OtlpUsageMappings.load(dir.resolve("absent.json")).mappings().size());
    }

    @Test
    void usageTelemetryConfigDefaultsAndOverrides() throws Exception {
        assertEquals(UsageTelemetryConfig.defaults(), UsageTelemetryConfig.load(dir.resolve("absent.json")));
        assertEquals(14318, UsageTelemetryConfig.defaults().receiverPort());

        Path file = dir.resolve("usage-telemetry.json");
        Files.writeString(file, """
                {"receiver": {"enabled": false, "host": "127.0.0.1", "port": 15555},
                 "export": {"endpoint": "https://collector.example/v1/logs", "includeReceived": true}}
                """);
        UsageTelemetryConfig config = UsageTelemetryConfig.load(file);

        assertFalse(config.receiverEnabled());
        assertEquals(15555, config.receiverPort());
        assertEquals("https://collector.example/v1/logs", config.exportEndpoint());
        assertTrue(config.exportIncludeReceived());

        Files.writeString(file, "{\"receiver\": {\"port\": 99999}, \"export\": {\"endpoint\": null}}");
        UsageTelemetryConfig clamped = UsageTelemetryConfig.load(file);
        assertEquals(14318, clamped.receiverPort(), "an out-of-range port falls back to the default");
        assertNull(clamped.exportEndpoint());
    }
}
