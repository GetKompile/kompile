/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.incidents.IncidentStore;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class ChatMemoryLocalPromptHygieneTest {

    @TempDir
    Path project;

    @Test
    void searchTranscriptsIgnoresInjectedMemoryAndReminderWrappers() throws Exception {
        ChatHistory history = new ChatHistory("wrapper-only-session");
        history.open("local", "coder", false);
        history.logUserMessage("<kompile_reminders>\n"
                + "1. [project] Always check test failures.\n"
                + "</kompile_reminders>\n\n"
                + "<memory_context>\n"
                + "[Persistent memory]\n"
                + "- test-only-keyword-in-wrapper\n"
                + "</memory_context>\n\n"
                + "hello");
        history.logAgentResponse("coder", "Hi there!", 10);
        history.close();

        ChatMemory memory = new ChatMemory(null, "current-session", true, project);
        assertNull(memory.searchTranscripts("test-only-keyword-in-wrapper"),
                "keywords inside injected <memory_context> wrappers must not match");
        assertNull(memory.searchTranscripts("failures"),
                "keywords inside injected <kompile_reminders> wrappers must not match");
    }

    @Test
    void searchTranscriptsDeduplicatesBySessionAndStripsWrappersFromSnippets() throws Exception {
        ChatHistory history = new ChatHistory("noisy-prior-session");
        history.open("local", "coder", false);
        for (int i = 1; i <= 3; i++) {
            history.logUserMessage("<kompile_reminders>\n"
                    + "1. [project] Reminder boilerplate line.\n"
                    + "</kompile_reminders>\n\n"
                    + "<memory_context>\n"
                    + "[Persistent memory]\n"
                    + "old injected context\n"
                    + "</memory_context>\n\n"
                    + "vulkan shader pass " + i);
            history.logAgentResponse("coder", "Fixed vulkan shader pass " + i, 10);
        }
        history.close();

        ChatMemory memory = new ChatMemory(null, "current-session", true, project);
        String snippets = memory.searchTranscripts("vulkan shader");

        assertNotNull(snippets);
        assertFalse(snippets.contains("<kompile_reminders>"), snippets);
        assertFalse(snippets.contains("<memory_context>"), snippets);
        assertEquals(1, countOccurrences(snippets, "[noisy-prior-session]"),
                "at most one snippet should be emitted per prior session:\n" + snippets);
        assertTrue(snippets.contains("vulkan shader pass"), snippets);
    }

    @Test
    void buildMemoryContextRespectsLocalModelBudget() throws Exception {
        ObjectNode incident = JsonUtils.standardMapper().createObjectNode()
                .put("title", "GPU memory pressure")
                .put("symptom", "Slow prefill")
                .put("invariant", "x".repeat(3_000));
        new IncidentStore(project).mutate("add", null, 0, incident, null, "seed");
        Path dir = project.resolve(".kompile/memory");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("MEMORY.md"), "m".repeat(10_000));

        ChatMemory memory = new ChatMemory(null, "current-session", true, project);
        String localContext = memory.buildMemoryContext("GPU memory pressure",
                ChatMemory.LOCAL_MODEL_MEMORY_CONTEXT_CHARS);

        assertNotNull(localContext);
        assertTrue(localContext.length() <= ChatMemory.LOCAL_MODEL_MEMORY_CONTEXT_CHARS + "\n... (truncated)".length(),
                "local memory context must stay within tight budget, got " + localContext.length());
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
