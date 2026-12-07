package ai.kompile.cli.common.chat.sources.adapters;

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatTurn;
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

class AgyAdapterTest {

    @TempDir
    Path tempDir;

    private AgyAdapter adapter() {
        return new AgyAdapter() {
            @Override
            protected Path rootDir() {
                return tempDir;
            }
        };
    }

    @Test
    void listsSummariesFromSqliteSkipsNestedChildrenAndPicksPrimaryWorkspace() throws Exception {
        Path db = tempDir.resolve("conversation_summaries.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE conversation_summaries (
                        conversation_id text PRIMARY KEY,
                        title text NOT NULL DEFAULT "",
                        preview text NOT NULL DEFAULT "",
                        step_count integer NOT NULL DEFAULT 0,
                        last_modified_time datetime NOT NULL,
                        workspace_uris text NOT NULL,
                        parent_conversation_id text NOT NULL DEFAULT "",
                        nesting_depth integer NOT NULL DEFAULT 0
                    )
                    """);
            st.execute("""
                    INSERT INTO conversation_summaries VALUES (
                        'conv-main-1234',
                        'Investigate Resume Tool',
                        'fallback preview',
                        18,
                        '2026-12-01 08:39:28.989703592+00:00',
                        '["file:///home/user/.kompile/guards/agy-native-tools","file:///home/user/repo"]',
                        '',
                        0
                    )
                    """);
            st.execute("""
                    INSERT INTO conversation_summaries VALUES (
                        'conv-child-5678',
                        'Nested Subagent',
                        'nested',
                        4,
                        '2026-12-01 08:40:00+00:00',
                        '["file:///home/user/repo"]',
                        'conv-main-1234',
                        1
                    )
                    """);
        }

        AgyAdapter adapter = adapter();
        assertTrue(adapter.discover().available());
        List<ChatSessionSummary> list = adapter.list();
        assertEquals(1, list.size());
        ChatSessionSummary summary = list.get(0);
        assertEquals("conv-main-1234", summary.sessionId());
        assertEquals("agy", summary.source());
        assertEquals("Investigate Resume Tool", summary.title());
        assertEquals(18, summary.messageCount());
        assertEquals(Path.of("/home/user/repo").toAbsolutePath().normalize().toString(), summary.workingDirectory());
        assertTrue(summary.lastModifiedMillis() > 0L);

        Optional<Path> resolved = adapter.resolveWorkingDirectory("conv-main");
        assertTrue(resolved.isPresent());
        assertEquals(Path.of("/home/user/repo").toAbsolutePath().normalize(), resolved.get());
    }

    @Test
    void readsTurnsFromBrainTranscriptJsonlAndUnwrapsUserRequest() throws Exception {
        Path logs = Files.createDirectories(tempDir.resolve("brain/91cf3d4b-aaaa/.system_generated/logs"));
        Files.writeString(logs.resolve("transcript.jsonl"), String.join("\n",
                "{\"step_index\":0,\"type\":\"USER_INPUT\",\"created_at\":\"2026-12-01T08:21:30Z\","
                        + "\"content\":\"<USER_REQUEST>\\n<memory_context>\\nold\\n</memory_context>\\n\\n"
                        + "Investigate resume\\n\\n<kompile_reminders>\\nrules\\n</kompile_reminders>\\n</USER_REQUEST>\"}",
                "{\"step_index\":1,\"type\":\"PLANNER_RESPONSE\",\"created_at\":\"2026-12-01T08:21:35Z\",\"content\":\"\"}",
                "{\"step_index\":2,\"type\":\"GENERIC\",\"created_at\":\"2026-12-01T08:21:37Z\",\"content\":\"tool output\"}",
                "{\"step_index\":3,\"type\":\"PLANNER_RESPONSE\",\"created_at\":\"2026-12-01T08:22:00Z\",\"content\":\"Found three causes.\"}"
        ) + "\n");

        AgyAdapter adapter = adapter();
        List<ChatSessionSummary> listed = adapter.list();
        assertEquals(1, listed.size());
        assertEquals("91cf3d4b-aaaa", listed.get(0).sessionId());
        assertEquals("Investigate resume", listed.get(0).title());

        List<ChatTurn> turns = adapter.readTurns("91cf3d4b");
        assertEquals(2, turns.size());
        assertEquals("user", turns.get(0).role());
        assertEquals("Investigate resume", turns.get(0).content());
        assertNotNull(turns.get(0).timestamp());
        assertEquals("assistant", turns.get(1).role());
        assertEquals("Found three causes.", turns.get(1).content());
    }

    @Test
    void discoversAndMergesCliAndAntigravityDesktopStoresIncludingPbConversations() throws Exception {
        // Parent directory containing both antigravity-cli and antigravity (Desktop) stores
        Path cliLogs = Files.createDirectories(
                tempDir.resolve("antigravity-cli/brain/cli-session-1111/.system_generated/logs"));
        Files.writeString(cliLogs.resolve("transcript.jsonl"),
                "{\"step_index\":0,\"type\":\"USER_INPUT\",\"created_at\":\"2026-12-01T10:00:00Z\",\"content\":\"CLI prompt\"}\n");

        Path desktopConv = Files.createDirectories(tempDir.resolve("antigravity/conversations"));
        Files.writeString(desktopConv.resolve("7aa3120c-22f5-4242-ba94-4c453b0115b0.pb"), "pb-bytes");
        Path desktopLogs = Files.createDirectories(
                tempDir.resolve("antigravity/brain/desk-session-2222/.system_generated/logs"));
        Files.writeString(desktopLogs.resolve("transcript.jsonl"),
                "{\"step_index\":0,\"type\":\"USER_INPUT\",\"created_at\":\"2026-12-02T11:00:00Z\",\"content\":\"Desktop prompt\"}\n"
                        + "{\"step_index\":1,\"type\":\"PLANNER_RESPONSE\",\"created_at\":\"2026-12-02T11:00:05Z\",\"content\":\"Desktop answer\"}\n");

        AgyAdapter adapter = adapter();
        assertTrue(adapter.discover().available());
        List<ChatSessionSummary> listed = adapter.list();
        assertEquals(3, listed.size(), "Expected CLI + Desktop transcript + Desktop .pb conversations: " + listed);
        assertTrue(listed.stream().anyMatch(s -> "cli-session-1111".equals(s.sessionId())));
        assertTrue(listed.stream().anyMatch(s -> "desk-session-2222".equals(s.sessionId())));
        assertTrue(listed.stream().anyMatch(s -> "7aa3120c-22f5-4242-ba94-4c453b0115b0".equals(s.sessionId())
                && s.title().startsWith("(antigravity desktop)")));

        List<ChatTurn> desktopTurns = adapter.readTurns("desk-session-2222");
        assertEquals(2, desktopTurns.size());
        assertEquals("Desktop prompt", desktopTurns.get(0).content());
        assertEquals("Desktop answer", desktopTurns.get(1).content());
    }
}
