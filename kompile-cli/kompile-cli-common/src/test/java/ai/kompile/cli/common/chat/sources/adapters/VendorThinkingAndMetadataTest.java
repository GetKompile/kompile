/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.common.chat.sources.adapters;

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.SessionMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class VendorThinkingAndMetadataTest {

    @TempDir
    Path tempDir;

    @Test
    void claudeCodeAdapterExtractsSignedThinkingRedactedThinkingAndModelMetadata() throws Exception {
        Path projectDir = Files.createDirectories(tempDir.resolve("projects/-tmp-proj"));
        Path sessionFile = projectDir.resolve("claude-s1.jsonl");
        String jsonl = String.join("\n",
                "{\"type\":\"api-request\",\"sessionId\":\"claude-s1\",\"params\":{\"model\":\"claude-opus-4-6\",\"output_config\":{\"effort\":\"high\"},\"thinking\":{\"type\":\"adaptive\"}}}",
                "{\"type\":\"user\",\"sessionId\":\"claude-s1\",\"cwd\":\"/tmp/proj\",\"gitBranch\":\"feat/web\",\"message\":{\"role\":\"user\",\"content\":\"Debug crash\"}}",
                "{\"type\":\"assistant\",\"sessionId\":\"claude-s1\",\"message\":{\"role\":\"assistant\",\"model\":\"claude-opus-4-6\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"SIG_ABC\"},{\"type\":\"text\",\"text\":\"Investigating now.\"}],\"usage\":{\"output_tokens_details\":{\"thinking_tokens\":142}}}}",
                "{\"type\":\"user\",\"sessionId\":\"claude-s1\",\"message\":{\"role\":\"user\",\"content\":\"Second question\"}}",
                "{\"type\":\"assistant\",\"sessionId\":\"claude-s1\",\"message\":{\"role\":\"assistant\",\"model\":\"claude-opus-4-6\",\"content\":[{\"type\":\"redacted_thinking\",\"data\":\"opaque\"},{\"type\":\"text\",\"text\":\"Done.\"}]}}"
        ) + "\n";
        Files.writeString(sessionFile, jsonl);

        ClaudeCodeAdapter adapter = new ClaudeCodeAdapter() {
            @Override protected Path rootDir() { return tempDir.resolve("projects"); }
        };

        List<RichTurn> turns = adapter.readRichTurns("claude-s1");
        assertEquals(4, turns.size());
        assertNotNull(turns.get(1).thinking());
        assertTrue(turns.get(1).thinking().contains("142 tokens"), turns.get(1).thinking());
        assertNotNull(turns.get(3).thinking());
        assertTrue(turns.get(3).thinking().contains("Redacted thinking"), turns.get(3).thinking());

        Optional<SessionMetadata> meta = adapter.readMetadata("claude-s1");
        assertTrue(meta.isPresent());
        assertEquals("claude-opus-4-6", meta.get().model());
        assertEquals("anthropic", meta.get().provider());
        assertEquals("high", meta.get().thinkingLevel());
        assertEquals("feat/web", meta.get().gitBranch());

        List<ChatSessionSummary> listed = adapter.list();
        assertEquals(1, listed.size());
        assertEquals("claude-opus-4-6", listed.get(0).model());
        assertEquals("anthropic", listed.get(0).provider());
        assertEquals("high", listed.get(0).thinkingLevel());
    }

    @Test
    void codexAdapterExtractsItemCompletedAndEncryptedReasoningAndMetadata() throws Exception {
        Path rollout = tempDir.resolve("rollout-2026-12-08T10-00-00-01a20d12-e7b3-7b93-a21c-5c854079e220.jsonl");
        String jsonl = String.join("\n",
                "{\"type\":\"session_meta\",\"payload\":{\"id\":\"01a20d12-e7b3-7b93-a21c-5c854079e220\",\"cwd\":\"/tmp/repo\",\"source\":\"cli\",\"model_provider\":\"openai\"}}",
                "{\"type\":\"turn_context\",\"payload\":{\"model\":\"gpt-5.4\",\"effort\":\"high\"}}",
                "{\"type\":\"response_item\",\"payload\":{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"Check tests\"}]}}",
                "{\"type\":\"event_msg\",\"payload\":{\"type\":\"item_completed\",\"item\":{\"type\":\"reasoning\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"Inspecting test failures first.\"}]}}}",
                "{\"type\":\"response_item\",\"payload\":{\"type\":\"reasoning\",\"summary\":[],\"encrypted_content\":\"gAAAA_encrypted\"}}",
                "{\"type\":\"response_item\",\"payload\":{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"All tests pass.\"}]}}",
                "{\"type\":\"event_msg\",\"payload\":{\"type\":\"thread_settings_applied\",\"thread_settings\":{\"model\":\"gpt-5.5\",\"model_provider_id\":\"openai\",\"reasoning_effort\":\"xhigh\"}}}"
        ) + "\n";
        Files.writeString(rollout, jsonl);

        List<RichTurn> turns = CodexAdapter.parseRichRollout(rollout, false);
        assertEquals(2, turns.size());
        assertNotNull(turns.get(1).thinking());
        assertTrue(turns.get(1).thinking().contains("Inspecting test failures first."), turns.get(1).thinking());
        assertTrue(turns.get(1).thinking().contains("encrypted"), turns.get(1).thinking());

        CodexAdapter adapter = new CodexAdapter() {
            @Override protected Path sessionsDir() { return tempDir; }
            @Override protected Path historyFile() { return tempDir.resolve("history.jsonl"); }
            @Override protected List<Path> stateDatabases() { return List.of(); }
        };
        Optional<SessionMetadata> meta = adapter.readMetadata("01a20d12-e7b3-7b93-a21c-5c854079e220");
        assertTrue(meta.isPresent());
        assertEquals("gpt-5.5", meta.get().model());
        assertEquals("openai", meta.get().provider());
        assertEquals("xhigh", meta.get().thinkingLevel());
    }

    @Test
    void geminiAdapterExtractsThoughtsToolCallsAndModelMetadata() throws Exception {
        Path chatDir = Files.createDirectories(tempDir.resolve("proj/chats"));
        Path sessionFile = chatDir.resolve("session-1.json");
        Files.writeString(sessionFile, """
                {
                  "sessionId": "gem-1",
                  "workingDirectory": "/tmp/web",
                  "messages": [
                    {
                      "id": "m1",
                      "timestamp": "2026-12-08T01:00:00Z",
                      "type": "user",
                      "content": [{"text": "Audit landing page"}]
                    },
                    {
                      "id": "m2",
                      "timestamp": "2026-12-08T01:00:02Z",
                      "type": "gemini",
                      "model": "gemini-3-flash-preview",
                      "content": "",
                      "thoughts": [{"subject": "Plan", "description": "Read index.html first."}],
                      "toolCalls": [{"id": "tc1", "name": "read_file", "displayName": "ReadFile", "args": {"path": "index.html"}, "status": "success", "resultDisplay": "<html>"}]
                    },
                    {
                      "id": "m3",
                      "timestamp": "2026-12-08T01:00:05Z",
                      "type": "gemini",
                      "model": "gemini-3-flash-preview",
                      "content": "Landing page looks clean.",
                      "thoughts": []
                    }
                  ]
                }
                """);

        GeminiAdapter adapter = new GeminiAdapter() {
            @Override protected Path rootDir() { return tempDir; }
        };

        List<ChatSessionSummary> list = adapter.list();
        assertEquals(1, list.size());
        assertEquals("gemini-3-flash-preview", list.get(0).model());
        assertEquals("google", list.get(0).provider());

        Optional<SessionMetadata> meta = adapter.readMetadata("gem-1");
        assertTrue(meta.isPresent());
        assertEquals("gemini-3-flash-preview", meta.get().model());
        assertEquals("google", meta.get().provider());

        List<RichTurn> turns = adapter.readRichTurns("gem-1");
        assertEquals(2, turns.size());
        assertNotNull(turns.get(1).thinking());
        assertTrue(turns.get(1).thinking().contains("Read index.html first."), turns.get(1).thinking());
        assertEquals(1, turns.get(1).toolUses().size());
        assertEquals("ReadFile", turns.get(1).toolUses().get(0).toolName());
        assertEquals("completed", turns.get(1).toolUses().get(0).status());
        assertEquals("Landing page looks clean.", turns.get(1).content());
    }

    @Test
    void piAdapterExtractsThinkingToolCallsAndModelMetadata() throws Exception {
        Path file = tempDir.resolve("2026-12-08_pi-sess-1.jsonl");
        String jsonl = String.join("\n",
                "{\"type\":\"session\",\"version\":3,\"id\":\"pi-sess-1\",\"cwd\":\"/tmp/pi\"}",
                "{\"type\":\"model_change\",\"provider\":\"anthropic\",\"modelId\":\"claude-sonnet-4-6\"}",
                "{\"type\":\"thinking_level_change\",\"thinkingLevel\":\"medium\"}",
                "{\"type\":\"message\",\"timestamp\":\"2026-12-08T02:00:00Z\",\"message\":{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"Run tests\"}]}}",
                "{\"type\":\"message\",\"timestamp\":\"2026-12-08T02:00:02Z\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"Check maven command.\"},{\"type\":\"toolCall\",\"id\":\"c1\",\"name\":\"bash\",\"arguments\":{\"cmd\":\"mvn test\"}}]}}",
                "{\"type\":\"message\",\"timestamp\":\"2026-12-08T02:00:04Z\",\"message\":{\"role\":\"toolResult\",\"toolCallId\":\"c1\",\"content\":[{\"type\":\"text\",\"text\":\"BUILD SUCCESS\"}]}}",
                "{\"type\":\"message\",\"timestamp\":\"2026-12-08T02:00:05Z\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"Tests passed.\"}]}}"
        ) + "\n";
        Files.writeString(file, jsonl);

        List<RichTurn> turns = PiAdapter.parseRichJsonl(file, false);
        assertEquals(2, turns.size());
        assertEquals("Check maven command.", turns.get(1).thinking());
        assertEquals(1, turns.get(1).toolUses().size());
        assertEquals("completed", turns.get(1).toolUses().get(0).status());
        assertEquals("Tests passed.", turns.get(1).content());

        SessionMetadata meta = PiAdapter.parseMetadata(file);
        assertEquals("claude-sonnet-4-6", meta.model());
        assertEquals("anthropic", meta.provider());
        assertEquals("medium", meta.thinkingLevel());
    }

    @Test
    void openCodeAdapterExtractsModelProviderVariantAndReasoningFromSqlite() throws Exception {
        Path db = tempDir.resolve("opencode.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE session (id TEXT PRIMARY KEY, title TEXT, directory TEXT, time_updated INTEGER)");
            st.execute("CREATE TABLE message (id TEXT PRIMARY KEY, session_id TEXT, data TEXT, time_created INTEGER)");
            st.execute("CREATE TABLE part (id TEXT PRIMARY KEY, message_id TEXT, data TEXT, time_created INTEGER)");
            st.execute("INSERT INTO session VALUES ('oc-1', 'Refactor build', '/tmp/oc', 1765160000000)");
            st.execute("INSERT INTO message VALUES ('m1', 'oc-1', '{\"role\":\"user\",\"model\":{\"providerID\":\"zai\",\"modelID\":\"glm-5\"}}', 1000)");
            st.execute("INSERT INTO part VALUES ('p1', 'm1', '{\"type\":\"text\",\"text\":\"Fix pom\"}', 1001)");
            st.execute("INSERT INTO message VALUES ('m2', 'oc-1', '{\"role\":\"assistant\",\"providerID\":\"zai\",\"modelID\":\"glm-5\",\"variant\":\"high\"}', 2000)");
            st.execute("INSERT INTO part VALUES ('p2', 'm2', '{\"type\":\"thinking\",\"thinking\":\"Inspecting parent pom.\"}', 2001)");
            st.execute("INSERT INTO part VALUES ('p3', 'm2', '{\"type\":\"text\",\"text\":\"Fixed pom.\"}', 2002)");
        }

        OpenCodeAdapter adapter = new OpenCodeAdapter() {
            @Override protected Path dbPath() { return db; }
        };

        List<ChatSessionSummary> list = adapter.list();
        assertEquals(1, list.size());
        assertEquals("glm-5", list.get(0).model());
        assertEquals("zai", list.get(0).provider());
        assertEquals("high", list.get(0).thinkingLevel());

        Optional<SessionMetadata> meta = adapter.readMetadata("oc-1");
        assertTrue(meta.isPresent());
        assertEquals("glm-5", meta.get().model());
        assertEquals("zai", meta.get().provider());
        assertEquals("high", meta.get().thinkingLevel());

        List<RichTurn> turns = adapter.readRichTurns("oc-1");
        assertEquals(2, turns.size());
        assertEquals("Inspecting parent pom.", turns.get(1).thinking());
        assertEquals("Fixed pom.", turns.get(1).content());
    }
}
