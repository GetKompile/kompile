/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.common.chat.sources.adapters;

import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class KompileAdapterRichTurnsStripWrappersTest {

    @TempDir
    Path conversationsDir;

    @Test
    void readRichTurnsStripsInjectedWrappersFromPersistedUserTurns() throws Exception {
        String sessionId = "3333cccc-2222-3333-4444-555566667777";
        StringWriter buf = new StringWriter();
        try (PrintWriter out = new PrintWriter(buf)) {
            out.println("────────────────────────────────────────");
            out.println("Started: 2026-12-16T15:00:00Z");
            out.println("Agent: coder");
            out.println("CWD: /repo");
            out.println();
            KompileTranscriptFormat.writeTurn(out, "user",
                    "<kompile_reminders>\n"
                            + "1. [project] Plan before making changes.\n"
                            + "</kompile_reminders>\n\n"
                            + "<memory_context>\n"
                            + "[Previous conversations]\n"
                            + "[old-session]\n"
                            + "> old prompt\n"
                            + "</memory_context>\n\n"
                            + "test");
            KompileTranscriptFormat.writeTurn(out, "assistant", "Hello! Ready to help.");
        }
        Files.writeString(conversationsDir.resolve(sessionId + ".txt"), buf.toString(), StandardCharsets.UTF_8);

        KompileAdapter adapter = new KompileAdapter(conversationsDir);
        List<RichTurn> turns = adapter.readRichTurns(sessionId);

        assertEquals(2, turns.size());
        assertEquals("user", turns.get(0).role());
        assertEquals("test", turns.get(0).content());
        assertFalse(turns.get(0).content().contains("<memory_context>"));
        assertFalse(turns.get(0).content().contains("<kompile_reminders>"));
        assertEquals("assistant", turns.get(1).role());
        assertEquals("Hello! Ready to help.", turns.get(1).content());
    }

    @Test
    void readRichTurnsPreservesPersistedThinkingAcrossAllTurns() throws Exception {
        String sessionId = "4444dddd-2222-3333-4444-555566667777";
        StringWriter buf = new StringWriter();
        try (PrintWriter out = new PrintWriter(buf)) {
            out.println("────────────────────────────────────────");
            out.println("Started: 2026-12-20T10:00:00Z");
            out.println("Agent: coder");
            out.println("CWD: /repo");
            out.println();
            KompileTranscriptFormat.writeTurn(out, "user", "First prompt");
            out.println("[agent:coder]");
            KompileTranscriptFormat.writeTurn(out, "assistant", "First answer",
                    "First reasoning step", java.time.Instant.parse("2026-12-20T10:00:10Z"));
            KompileTranscriptFormat.writeTurn(out, "user", "Second prompt");
            out.println("[agent:coder]");
            KompileTranscriptFormat.writeTurn(out, "assistant", "Second answer",
                    "Second reasoning step", java.time.Instant.parse("2026-12-20T10:00:20Z"));
        }
        Files.writeString(conversationsDir.resolve(sessionId + ".txt"), buf.toString(), StandardCharsets.UTF_8);

        KompileAdapter adapter = new KompileAdapter(conversationsDir);
        List<RichTurn> turns = adapter.readRichTurns(sessionId);

        assertEquals(4, turns.size());
        assertEquals("First reasoning step", turns.get(1).thinking());
        assertEquals("First answer", turns.get(1).content());
        assertEquals("Second reasoning step", turns.get(3).thinking());
        assertEquals("Second answer", turns.get(3).content());
    }

    @Test
    void readRichTurnsHydratesPersistedToolCallsAndInvocationDetailsOntoMatchingTurns() throws Exception {
        String sessionId = "5555eeee-2222-3333-4444-555566667777";
        StringWriter buf = new StringWriter();
        try (PrintWriter out = new PrintWriter(buf)) {
            out.println("────────────────────────────────────────");
            out.println("Started: 2026-12-20T10:00:00Z");
            out.println("Agent: coder");
            out.println("CWD: /repo");
            out.println();
            KompileTranscriptFormat.writeTurn(out, "user", "Edit pom.xml", null,
                    java.time.Instant.parse("2026-12-20T10:00:01Z"));
            KompileTranscriptFormat.writeTurn(out, "assistant", "Updated pom.xml", null,
                    java.time.Instant.parse("2026-12-20T10:00:10Z"));
            KompileTranscriptFormat.writeTurn(out, "user", "Run build", null,
                    java.time.Instant.parse("2026-12-20T10:00:15Z"));
            KompileTranscriptFormat.writeTurn(out, "assistant", "Build green", null,
                    java.time.Instant.parse("2026-12-20T10:00:30Z"));
        }
        Files.writeString(conversationsDir.resolve(sessionId + ".txt"), buf.toString(), StandardCharsets.UTF_8);

        Path toolCallsDir = Files.createDirectories(conversationsDir.resolve("tool-calls"));
        Files.writeString(toolCallsDir.resolve(sessionId + ".jsonl"), """
                {"id":"inv-edit-1","invocationId":"inv-edit-1","sessionId":"%s","toolName":"edit","toolInput":{"file_path":"pom.xml","old_string":"1.0","new_string":"2.0"},"timestamp":"2026-12-20T10:00:05Z","isError":false}
                {"id":"inv-bash-2","invocationId":"inv-bash-2","sessionId":"%s","toolName":"bash","toolInput":{"command":"mvn test"},"timestamp":"2026-12-20T10:00:22Z","isError":false}
                """.formatted(sessionId, sessionId), StandardCharsets.UTF_8);

        ai.kompile.cli.common.metrics.ToolInvocationDetails details =
                new ai.kompile.cli.common.metrics.ToolInvocationDetails(toolCallsDir);
        details.recordComplete(
                new ai.kompile.cli.common.metrics.ToolInvocationContext(
                        "inv-edit-1", sessionId,
                        ai.kompile.cli.common.metrics.ToolInvocationContext.PROVENANCE_TRANSCRIPT_RESOLVED,
                        null, null, null, null, "edit", "edit", "kompile", "mcp",
                        java.time.Instant.parse("2026-12-20T10:00:05Z").toEpochMilli()),
                "{\"file_path\":\"pom.xml\",\"old_string\":\"<version>1.0</version>\",\"new_string\":\"<version>2.0</version>\"}",
                "Applied edit to pom.xml (+1/-1 lines)",
                null,
                null);

        KompileAdapter adapter = new KompileAdapter(conversationsDir);
        List<RichTurn> turns = adapter.readRichTurns(sessionId);

        assertEquals(4, turns.size());
        assertEquals(1, turns.get(1).toolUses().size());
        assertEquals("edit", turns.get(1).toolUses().get(0).toolName());
        assertEquals("Applied edit to pom.xml (+1/-1 lines)", turns.get(1).toolUses().get(0).detail().preview());
        assertEquals(true, turns.get(1).toolUses().get(0).input().contains("<version>2.0</version>"));

        assertEquals(1, turns.get(3).toolUses().size());
        assertEquals("bash", turns.get(3).toolUses().get(0).toolName());
        assertEquals(true, turns.get(3).toolUses().get(0).input().contains("mvn test"));
    }
}
