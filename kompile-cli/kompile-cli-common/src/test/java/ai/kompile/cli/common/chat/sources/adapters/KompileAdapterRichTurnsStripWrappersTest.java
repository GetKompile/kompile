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
}
