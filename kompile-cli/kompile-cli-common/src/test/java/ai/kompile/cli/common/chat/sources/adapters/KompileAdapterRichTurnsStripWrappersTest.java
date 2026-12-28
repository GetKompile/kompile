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
}
