/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class ManagedHarnessSessionsTest {

    @Test
    void recordedSessionIsManagedAndOthersAreNot() throws Exception {
        ManagedHarnessSessions.record(ManagedHarnessSessions.CLAUDE_CODE, "launched-1");

        assertTrue(ManagedHarnessSessions.isManaged("claude-code", "launched-1"));
        assertFalse(ManagedHarnessSessions.isManaged("claude-code", "someone-else"));
        assertFalse(ManagedHarnessSessions.isManaged("codex", "launched-1"), "the harness is part of the key");
        String lines = Files.readString(ManagedHarnessSessions.file(), StandardCharsets.UTF_8);
        assertTrue(lines.contains("\"sessionId\":\"launched-1\""), lines);
        assertTrue(lines.contains("\"harness\":\"claude-code\""), lines);
    }

    @Test
    void recordingTwiceWritesOneLine() throws Exception {
        ManagedHarnessSessions.record("claude-code", "twice-1");
        ManagedHarnessSessions.record("claude-code", "twice-1");

        long matches = Files.readAllLines(ManagedHarnessSessions.file(), StandardCharsets.UTF_8).stream()
                .filter(line -> line.contains("twice-1")).count();
        assertTrue(matches == 1, "idempotent: " + matches);
    }

    @Test
    void markedChildCarriesTheManagedAttribute() {
        ProcessBuilder builder = new ProcessBuilder("claude");
        builder.environment().remove("OTEL_RESOURCE_ATTRIBUTES");

        ManagedHarnessSessions.markTelemetry(builder);

        assertEquals("kompile.managed=true", builder.environment().get("OTEL_RESOURCE_ATTRIBUTES"));
    }

    @Test
    void markAppendsToExistingAttributesAndIsIdempotent() {
        ProcessBuilder builder = new ProcessBuilder("claude");
        builder.environment().put("OTEL_RESOURCE_ATTRIBUTES", "service.version=1.2");

        ManagedHarnessSessions.markTelemetry(builder);
        ManagedHarnessSessions.markTelemetry(builder);

        assertEquals("service.version=1.2,kompile.managed=true", builder.environment().get("OTEL_RESOURCE_ATTRIBUTES"));
    }

    @Test
    void blankInputsAreIgnoredWithoutThrowing() {
        ManagedHarnessSessions.record(null, "x");
        ManagedHarnessSessions.record("claude-code", " ");
        assertFalse(ManagedHarnessSessions.isManaged(null, "x"));
        assertFalse(ManagedHarnessSessions.isManaged("claude-code", null));
    }
}
