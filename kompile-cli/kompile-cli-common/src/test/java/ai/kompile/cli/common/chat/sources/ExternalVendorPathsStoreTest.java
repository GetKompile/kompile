/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.common.chat.sources;

import ai.kompile.cli.common.chat.sources.adapters.AiderAdapter;
import ai.kompile.cli.common.chat.sources.adapters.ClaudeCodeAdapter;
import ai.kompile.cli.common.chat.sources.adapters.CodexAdapter;
import ai.kompile.cli.common.chat.sources.adapters.ContinueAdapter;
import ai.kompile.cli.common.chat.sources.adapters.GeminiAdapter;
import ai.kompile.cli.common.chat.sources.adapters.PiAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExternalVendorPathsStoreTest {

    @Test
    void persistsCanonicalizesAndClearsPerVendorPaths(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("config").resolve("vendor-paths.json");
        ExternalVendorPathsStore store = new ExternalVendorPathsStore(file);

        assertTrue(store.loadAll().isEmpty());

        store.save("claude-cli", "  \"/custom/claude-home\"  ", "/custom/bin/claude");
        store.save("codex", "/custom/codex", null);

        ExternalVendorPathsStore reloaded = new ExternalVendorPathsStore(file);
        var claude = reloaded.get("claude").orElseThrow();
        assertEquals("/custom/claude-home", claude.dataDir());
        assertEquals("/custom/bin/claude", claude.binaryPath());

        // Partial update preserves untouched field
        reloaded.save("claude-code", null, "/opt/claude/bin");
        assertEquals("/custom/claude-home", reloaded.get("claude-code").orElseThrow().dataDir());
        assertEquals("/opt/claude/bin", reloaded.get("claude-code").orElseThrow().binaryPath());

        // Clearing one field removes only that field
        reloaded.save("claude-code", "", null);
        assertEquals(null, reloaded.get("claude-code").orElseThrow().dataDir());
        assertEquals("/opt/claude/bin", reloaded.get("claude-code").orElseThrow().binaryPath());

        // Clearing vendor removes entry completely
        reloaded.clear("claude");
        assertTrue(reloaded.get("claude-code").isEmpty());
        assertTrue(reloaded.get("codex").isPresent());
    }

    @Test
    void normalizesWindowsExtendedPrefixesCaseSlashesAndFileUris() {
        assertEquals("C:\\Users\\Alice\\repo",
                ChatAdapterSupport.stripWindowsExtendedPrefix("\\\\?\\C:\\Users\\Alice\\repo"));
        assertEquals("\\\\server\\share\\repo",
                ChatAdapterSupport.stripWindowsExtendedPrefix("\\\\?\\UNC\\server\\share\\repo"));

        assertEquals("c:/users/alice/repo",
                ChatAdapterSupport.normalizePathForCompare("\\\\?\\C:\\Users\\Alice\\repo\\"));
        assertEquals("c:/users/alice/repo",
                ChatAdapterSupport.normalizePathForCompare("c:/Users/ALICE/repo"));

        Path parsedSpaceUri = ChatAdapterSupport.fileUriToPath("file:///C:/Users/Alice/My Docs");
        assertNotNull(parsedSpaceUri);
        assertFalse(parsedSpaceUri.toString().startsWith("/C:"),
                "Windows file URI fallback must not retain a leading slash before drive letter: " + parsedSpaceUri);
    }

    @Test
    void adaptersHonorPersistedCustomVendorDataDirs(@TempDir Path tempDir) throws Exception {
        Path pathsFile = tempDir.resolve("vendor-paths.json");
        ExternalVendorPathsStore store = new ExternalVendorPathsStore(pathsFile);

        // 1. Claude Code custom dir
        Path claudeRoot = tempDir.resolve("custom-claude");
        Path claudeProj = Files.createDirectories(claudeRoot.resolve("projects").resolve("-tmp-demo"));
        Files.writeString(claudeProj.resolve("sess-1.jsonl"),
                "{\"type\":\"user\",\"cwd\":\"/tmp/demo\",\"message\":{\"role\":\"user\",\"content\":\"hello claude\"}}\n");

        // 2. Codex custom dir
        Path codexRoot = tempDir.resolve("custom-codex");
        Files.createDirectories(codexRoot);
        Files.writeString(codexRoot.resolve("history.jsonl"),
                "{\"session_id\":\"codex-1\",\"ts\":1700000000,\"text\":\"hello codex\"}\n");

        // 3. Gemini custom dir
        Path geminiRoot = tempDir.resolve("custom-gemini");
        Path geminiBucket = Files.createDirectories(geminiRoot.resolve("tmp").resolve("abc123").resolve("chats"));
        Files.writeString(geminiBucket.resolve("session-1.json"),
                "{\"sessionId\":\"gem-1\",\"workingDirectory\":\"/tmp/demo\",\"messages\":[{\"role\":\"user\",\"content\":\"hi gemini\"}]}");

        // 4. Pi custom dir
        Path piRoot = tempDir.resolve("custom-pi");
        Path piProj = Files.createDirectories(piRoot.resolve("agent").resolve("sessions").resolve("--tmp-demo--"));
        Files.writeString(piProj.resolve("2026-01-01_pi-1.jsonl"),
                "{\"type\":\"session\",\"version\":3,\"id\":\"pi-1\",\"cwd\":\"/tmp/demo\"}\n"
                        + "{\"type\":\"user\",\"content\":\"hi pi\"}\n");

        // 5. Continue custom dir
        Path continueRoot = tempDir.resolve("custom-continue");
        Path continueSessions = Files.createDirectories(continueRoot.resolve("sessions"));
        Files.writeString(continueSessions.resolve("cont-1.json"),
                "{\"sessionId\":\"cont-1\",\"title\":\"Hi Continue\",\"history\":[{\"message\":{\"role\":\"user\",\"content\":\"hi\"}}]}");

        // 6. Aider custom dir
        Path aiderRoot = Files.createDirectories(tempDir.resolve("custom-aider"));
        Files.writeString(aiderRoot.resolve(".aider.chat.history.md"),
                "# aider chat started at 2026-01-01 10:00:00\n\n#### hello aider\n\nhi there\n");

        store.save("claude-code", claudeRoot.toString(), null);
        store.save("codex", codexRoot.toString(), null);
        store.save("gemini", geminiRoot.toString(), null);
        store.save("pi", piRoot.toString(), null);
        store.save("continue", continueRoot.toString(), null);
        store.save("aider", aiderRoot.toString(), null);

        String previous = System.getProperty(ExternalVendorPathsStore.PATH_PROPERTY);
        try {
            System.setProperty(ExternalVendorPathsStore.PATH_PROPERTY, pathsFile.toString());

            SourceInfo claudeInfo = new ClaudeCodeAdapter().discover();
            assertTrue(claudeInfo.available(), claudeInfo.toString());
            assertEquals(1, claudeInfo.sessionCount());

            SourceInfo codexInfo = new CodexAdapter().discover();
            assertTrue(codexInfo.available(), codexInfo.toString());
            assertTrue(codexInfo.sessionCount() >= 1);

            SourceInfo geminiInfo = new GeminiAdapter().discover();
            assertTrue(geminiInfo.available(), geminiInfo.toString());
            assertEquals(1, geminiInfo.sessionCount());

            SourceInfo piInfo = new PiAdapter().discover();
            assertTrue(piInfo.available(), piInfo.toString());
            assertEquals(1, piInfo.sessionCount());

            SourceInfo continueInfo = new ContinueAdapter().discover();
            assertTrue(continueInfo.available(), continueInfo.toString());
            assertEquals(1, continueInfo.sessionCount());

            SourceInfo aiderInfo = new AiderAdapter().discover();
            assertTrue(aiderInfo.available(), aiderInfo.toString());
            assertEquals(1, aiderInfo.sessionCount());

            List<ChatSessionSummary> geminiFiltered = new GeminiAdapter().list(Path.of("/tmp/demo"));
            assertEquals(1, geminiFiltered.size());
        } finally {
            if (previous == null) {
                System.clearProperty(ExternalVendorPathsStore.PATH_PROPERTY);
            } else {
                System.setProperty(ExternalVendorPathsStore.PATH_PROPERTY, previous);
            }
        }
    }
}
