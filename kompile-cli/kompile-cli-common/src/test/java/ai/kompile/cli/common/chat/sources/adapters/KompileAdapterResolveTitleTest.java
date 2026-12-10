/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.chat.sources.adapters;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KompileAdapterResolveTitleTest {

    @TempDir
    Path conversationsDir;

    @Test
    void resolveTitlePrefersTitleOverrideThenHeaderAndFallsBackToSessionId() throws Exception {
        String idHeader = "1111aaaa-2222-3333-4444-555566667777";
        Files.writeString(conversationsDir.resolve(idHeader + ".txt"),
                "=== Kompile Conversation ===\n"
                        + "Started: 2026-12-08T10:00:00Z\n"
                        + "Agent: claude\n"
                        + "Working Directory: /repo\n\n"
                        + "> Optimize diff index loading\n\n"
                        + "Done.\n",
                StandardCharsets.UTF_8);

        String idOverride = "2222bbbb-2222-3333-4444-555566667777";
        Files.writeString(conversationsDir.resolve(idOverride + ".txt"),
                "=== Kompile Conversation ===\n> First prompt\n",
                StandardCharsets.UTF_8);
        Files.writeString(conversationsDir.resolve(idOverride + ".txt.title"),
                "Custom Renamed Title\n",
                StandardCharsets.UTF_8);

        KompileAdapter adapter = new KompileAdapter(conversationsDir);
        assertEquals("Optimize diff index loading", adapter.resolveTitle(idHeader));
        assertEquals("Custom Renamed Title", adapter.resolveTitle(idOverride));
        assertEquals("missing-id", adapter.resolveTitle("missing-id"));
    }
}
