package ai.kompile.cli.common.chat.sources.adapters;

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Base64;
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

    @Test
    void decodesAntigravityDesktopStateVscdbTitlesWorkspacesAndBrainArtifactFallback() throws Exception {
        Path desktopConv = Files.createDirectories(tempDir.resolve("antigravity/conversations"));
        String uuid1 = "7aa3120c-22f5-4242-ba94-4c453b0115b0";
        String uuid2 = "f224804b-6e80-4044-b914-8d93009f3e05";
        String uuid3 = "591e45ee-f8e0-4940-9145-e652fc188c49";
        Files.writeString(desktopConv.resolve(uuid1 + ".pb"), "pb1");
        Files.writeString(desktopConv.resolve(uuid2 + ".pb"), "pb2");
        Files.writeString(desktopConv.resolve(uuid3 + ".pb"), "pb3");

        // uuid3 has no state.vscdb entry, only a brain artifact heading
        Path brain3 = Files.createDirectories(tempDir.resolve("antigravity/brain").resolve(uuid3));
        Files.writeString(brain3.resolve("task.md"), "# Fix Native GPU Sync\n- [x] done\n");

        // Build jetskiStateSync.agentManagerInitState protobuf for uuid1 (field 1) and uuid2 (field 16)
        byte[] wsMsg = concat(pbString(1, "file:///home/user/dl4j"));
        byte[] tsMsg = concat(pbVarint(1, 1775729449L));
        byte[] metaMsg = concat(
                pbString(1, "Refactoring DSP Slot Execution"),
                pbVarint(2, 65),
                pbBytes(3, tsMsg),
                pbBytes(9, wsMsg));
        byte[] entry1 = concat(pbString(1, uuid1), pbBytes(2, metaMsg));
        byte[] container1 = pbBytes(1, entry1);

        byte[] artMeta = pbString(2, "Actionable leak report enhancement. More details follow.");
        byte[] art16 = concat(
                pbString(1, "file:///home/user/.gemini/antigravity/brain/" + uuid2 + "/implementation_plan.md"),
                pbBytes(2, artMeta));
        byte[] blob = concat(pbBytes(1, container1), pbBytes(16, art16));

        Path stateDb = tempDir.resolve("state.vscdb");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + stateDb);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE ItemTable (key TEXT UNIQUE ON CONFLICT REPLACE, value BLOB)");
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO ItemTable(key, value) VALUES (?, ?)")) {
                ps.setString(1, "jetskiStateSync.agentManagerInitState");
                ps.setString(2, Base64.getEncoder().encodeToString(blob));
                ps.executeUpdate();
            }
        }

        AgyAdapter adapter = new AgyAdapter() {
            @Override
            protected Path rootDir() {
                return tempDir;
            }

            @Override
            protected Optional<Path> desktopStateDb() {
                return Optional.of(stateDb);
            }
        };

        assertEquals("Antigravity", adapter.displayName());
        List<ChatSessionSummary> listed = adapter.list();
        assertEquals(3, listed.size());

        ChatSessionSummary s1 = listed.stream().filter(s -> uuid1.equals(s.sessionId())).findFirst().orElseThrow();
        assertEquals("Refactoring DSP Slot Execution", s1.title());
        assertEquals(65, s1.messageCount());
        assertEquals(Path.of("/home/user/dl4j").toAbsolutePath().normalize().toString(), s1.workingDirectory());
        assertEquals(Optional.of(Path.of("/home/user/dl4j").toAbsolutePath().normalize()),
                adapter.resolveWorkingDirectory(uuid1));

        ChatSessionSummary s2 = listed.stream().filter(s -> uuid2.equals(s.sessionId())).findFirst().orElseThrow();
        assertEquals("Actionable leak report enhancement", s2.title());

        ChatSessionSummary s3 = listed.stream().filter(s -> uuid3.equals(s.sessionId())).findFirst().orElseThrow();
        assertEquals("Fix Native GPU Sync", s3.title());
    }

    @Test
    void filtersInternalJudgeAndProbeRowsAndKeepsRealAndLegacyChats() throws Exception {
        Path db = tempDir.resolve("conversation_summaries.db");
        Path convDir = Files.createDirectories(tempDir.resolve("conversations"));
        Files.writeString(convDir.resolve("probe-zero.db"), "probe-data");
        Files.writeString(convDir.resolve("unindexed-chat.db"), "chat-data");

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
                        nesting_depth integer NOT NULL DEFAULT 0,
                        last_user_input_step_index integer NOT NULL DEFAULT -1
                    )
                    """);
            // 1. Real recent interactive chat (last_user_input_step_index >= 0, even with step_count = 2)
            st.execute("""
                    INSERT INTO conversation_summaries VALUES (
                        'real-interactive-1', 'Fix Resume Listing', 'User prompt', 2,
                        '2026-12-24 10:00:00+00:00', '["file:///home/user/repo"]', '', 0, 0
                    )
                    """);
            // 2. Legacy multi-step real chat (last_user_input_step_index = -1, step_count > 4)
            st.execute("""
                    INSERT INTO conversation_summaries VALUES (
                        'legacy-real-2', 'Older Real Chat', 'preview', 25,
                        '2026-12-20 10:00:00+00:00', '["file:///home/user/repo"]', '', 0, -1
                    )
                    """);
            // 3. Automated 2-step judge/utility row (last_user_input_step_index = -1, step_count = 2)
            st.execute("""
                    INSERT INTO conversation_summaries VALUES (
                        'judge-noise-3', 'Some Judge Title', 'Some preview', 2,
                        '2026-12-25 04:00:00+00:00', '["file:///home/user/repo"]', '', 0, -1
                    )
                    """);
            // 4. Enforcer prompt prefix noise
            st.execute("""
                    INSERT INTO conversation_summaries VALUES (
                        'enforcer-noise-4', '[ENFORCER RULES] Check bash', 'preview', 10,
                        '2026-12-25 04:01:00+00:00', '["file:///home/user/repo"]', '', 0, 0
                    )
                    """);
            // 5. Internal agy-probe 0-step row with 0001-01-01 timestamp (must not be resurrected by conversations/probe-zero.db)
            st.execute("""
                    INSERT INTO conversation_summaries VALUES (
                        'probe-zero', '', '', 0,
                        '0001-01-01 00:00:00+00:00', '["file:///home/user/.kompile/run/agy-probe"]', '', 0, -1
                    )
                    """);
            // 6. Internal agy-utility workspace row
            st.execute("""
                    INSERT INTO conversation_summaries VALUES (
                        'utility-ws-6', 'Utility Call', 'preview', 6,
                        '2026-12-25 04:02:00+00:00', '["file:///home/user/.kompile/run/agy-utility"]', '', 0, 0
                    )
                    """);
            // 7. Real chat with broken 0001-01-01 timestamp falls back to file mtime
            Files.writeString(convDir.resolve("zero-ts-real.db"), "real-data");
            st.execute("""
                    INSERT INTO conversation_summaries VALUES (
                        'zero-ts-real', 'Recovered Timestamp Chat', 'preview', 8,
                        '0001-01-01 00:00:00+00:00', '["file:///home/user/repo"]', '', 0, 2
                    )
                    """);
        }

        AgyAdapter adapter = adapter();
        List<ChatSessionSummary> repoOnly = adapter.list(Path.of("/home/user/repo"));
        List<String> repoIds = repoOnly.stream().map(ChatSessionSummary::sessionId).toList();
        assertTrue(repoIds.contains("real-interactive-1"));
        assertTrue(repoIds.contains("legacy-real-2"));
        assertTrue(repoIds.contains("zero-ts-real"));
        assertFalse(repoIds.contains("judge-noise-3"));
        assertFalse(repoIds.contains("enforcer-noise-4"));
        assertFalse(repoIds.contains("probe-zero"));
        assertFalse(repoIds.contains("utility-ws-6"));

        ChatSessionSummary recovered = repoOnly.stream()
                .filter(s -> "zero-ts-real".equals(s.sessionId()))
                .findFirst().orElseThrow();
        assertTrue(recovered.lastModifiedMillis() > 0L,
                "0001-01-01 timestamp must fall back to conversation file mtime");

        // Unscoped list also discovers unindexed .db conversation files while still excluding probe-zero.
        List<String> allIds = adapter.list().stream().map(ChatSessionSummary::sessionId).toList();
        assertTrue(allIds.contains("unindexed-chat"));
        assertFalse(allIds.contains("probe-zero"));
        assertFalse(allIds.contains("utility-ws-6"));
    }

    private static byte[] pbVarint(int field, long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, ((long) field << 3));
        writeVarint(out, value);
        return out.toByteArray();
    }

    private static byte[] pbString(int field, String text) {
        return pbBytes(field, text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] pbBytes(int field, byte[] bytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, ((long) field << 3) | 2L);
        writeVarint(out, bytes.length);
        out.writeBytes(bytes);
        return out.toByteArray();
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0L) {
            out.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    @Test
    void readRichTurnsExtractsThinkingAndToolStepsFromTranscript() throws Exception {
        String id = "rich-agy-conv-1";
        Path logs = Files.createDirectories(tempDir.resolve("brain").resolve(id).resolve(".system_generated").resolve("logs"));
        Files.writeString(logs.resolve("transcript.jsonl"), """
                {"type":"USER_INPUT","content":"Fix the bug","created_at":"2026-08-01T10:00:00Z"}
                {"type":"THINKING","thought":"Let me inspect the failing test","created_at":"2026-08-01T10:00:01Z"}
                {"type":"TOOL_CALL","call_id":"tc-1","tool_name":"read_file","arguments":{"path":"App.java"},"created_at":"2026-08-01T10:00:02Z"}
                {"type":"TOOL_RESULT","call_id":"tc-1","output":"class App {}","is_error":false,"created_at":"2026-08-01T10:00:03Z"}
                {"type":"PLANNER_RESPONSE","content":"Fixed the issue.","created_at":"2026-08-01T10:00:04Z"}
                """, StandardCharsets.UTF_8);

        List<RichTurn> turns = adapter().readRichTurns(id);
        assertEquals(2, turns.size());
        assertEquals("user", turns.get(0).role());
        assertEquals("Fix the bug", turns.get(0).content());

        RichTurn assistant = turns.get(1);
        assertEquals("assistant", assistant.role());
        assertEquals("Fixed the issue.", assistant.content());
        assertEquals("Let me inspect the failing test", assistant.thinking());
        assertEquals(1, assistant.toolUses().size());
        assertEquals("read_file", assistant.toolUses().get(0).toolName());
        assertEquals("Read File", assistant.toolUses().get(0).detail().displayName());
        assertEquals("completed", assistant.toolUses().get(0).status());
        assertEquals(Boolean.TRUE, assistant.toolUses().get(0).ok());
        assertEquals("class App {}", assistant.toolUses().get(0).detail().preview());
    }

    @Test
    void readRichTurnsExtractsArgsFromPlannerResponseToolCallsAndPreservesLongEdits() throws Exception {
        String id = "rich-agy-conv-args";
        Path logs = Files.createDirectories(tempDir.resolve("brain").resolve(id).resolve(".system_generated").resolve("logs"));
        String longReplacement = "line1\n" + "x".repeat(500) + "\nfinal_marker_line";
        String escapedReplacement = longReplacement.replace("\n", "\\n");
        Files.writeString(logs.resolve("transcript_full.jsonl"), """
                {"type":"USER_INPUT","content":"Edit App.java","created_at":"2026-08-01T10:00:00Z"}
                {"type":"PLANNER_RESPONSE","content":"Updating file","tool_calls":[{"id":"c-edit-1","name":"edit_file","args":{"Path":"src/App.java","Target":"old","Replacement":"%s"}}],"created_at":"2026-08-01T10:00:01Z"}
                {"type":"TOOL_RESULT","call_id":"c-edit-1","output":{"status":"ok","diff":"-old\\n+%s"},"is_error":false,"created_at":"2026-08-01T10:00:02Z"}
                """.formatted(escapedReplacement, escapedReplacement), StandardCharsets.UTF_8);

        List<RichTurn> turns = adapter().readRichTurns(id);
        assertEquals(2, turns.size());
        RichTurn assistant = turns.get(1);
        assertEquals(1, assistant.toolUses().size());
        var edit = assistant.toolUses().get(0);
        assertEquals("edit_file", edit.toolName());
        assertTrue(edit.input().contains("src/App.java"), "args field must populate tool input: " + edit.input());
        assertTrue(edit.input().contains("final_marker_line"), "full >400 char edit payload must not be truncated early");
        assertEquals("completed", edit.status());
        assertTrue(edit.detail().preview().contains("final_marker_line"), "structured object output must be preserved");
    }

    @Test
    void resolveAppDataDirDistinguishesCliAndDesktopRoots() throws Exception {
        Path cliRoot = Files.createDirectories(tempDir.resolve("antigravity-cli"));
        Path desktopRoot = Files.createDirectories(tempDir.resolve("antigravity"));
        Files.createDirectories(cliRoot.resolve("brain").resolve("cli-session-1"));
        Files.createDirectories(desktopRoot.resolve("conversations"));
        Files.write(desktopRoot.resolve("conversations").resolve("desktop-session-1.pb"), new byte[]{1, 2, 3});

        AgyAdapter merged = new AgyAdapter() {
            @Override
            protected Path rootDir() {
                return tempDir;
            }
        };

        assertEquals(Optional.of("antigravity-cli"), merged.resolveAppDataDir("cli-session-1"));
        assertEquals(Optional.of("antigravity"), merged.resolveAppDataDir("desktop-session-1"));
        assertEquals(Optional.empty(), merged.resolveAppDataDir("nonexistent-session"));
    }

    @Test
    void desktopDbConversationWithZeroStepsInCatalogIsStillDiscoveredAndSupportsTranscriptFull() throws Exception {
        Path desktopRoot = Files.createDirectories(tempDir.resolve("antigravity"));
        Path workspace = Files.createDirectories(tempDir.resolve("repo-desktop")).toAbsolutePath().normalize();
        String dbSessionId = "d109cc89-8669-44ca-aa1d-22512764aecb";

        Path db = desktopRoot.resolve("conversation_summaries.db");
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
                        nesting_depth integer NOT NULL DEFAULT 0,
                        last_user_input_step_index integer NOT NULL DEFAULT -1
                    )
                    """);
            st.execute("INSERT INTO conversation_summaries VALUES ('" + dbSessionId
                    + "', '', '', 0, '0001-01-01 00:00:00+00:00', '[\"" + workspace.toUri() + "\"]', '', 0, -1)");
        }
        Path convDir = Files.createDirectories(desktopRoot.resolve("conversations"));
        Files.write(convDir.resolve(dbSessionId + ".db"), new byte[]{1, 2, 3, 4});
        Path logs = Files.createDirectories(
                desktopRoot.resolve("brain").resolve(dbSessionId).resolve(".system_generated").resolve("logs"));
        Files.writeString(logs.resolve("transcript_full.jsonl"),
                "{\"type\":\"USER_INPUT\",\"content\":\"Desktop full transcript prompt\",\"created_at\":\"2026-12-31T10:09:00Z\"}\n"
                        + "{\"type\":\"PLANNER_RESPONSE\",\"content\":\"Desktop reply\",\"created_at\":\"2026-12-31T10:09:05Z\"}\n",
                StandardCharsets.UTF_8);

        AgyAdapter desktopAdapter = new AgyAdapter() {
            @Override
            protected Path rootDir() {
                return desktopRoot;
            }
        };

        assertTrue(desktopAdapter.isWorkingDirectoryScopeAuthoritative());
        assertEquals(Optional.of("antigravity"), desktopAdapter.resolveAppDataDir(dbSessionId));
        List<ChatSessionSummary> matched = desktopAdapter.list(workspace);
        assertEquals(1, matched.size(), "Materialized Desktop .db conversation must not be dropped when step_count=0");
        assertEquals(dbSessionId, matched.get(0).sessionId());
        assertEquals("Desktop full transcript prompt", matched.get(0).title());
        assertTrue(matched.get(0).lastModifiedMillis() > 0L, "Fallback mtime from .db file must be used");

        List<ChatTurn> turns = desktopAdapter.readTurns(dbSessionId);
        assertEquals(2, turns.size());
        assertEquals("Desktop full transcript prompt", turns.get(0).content());
        assertEquals("Desktop reply", turns.get(1).content());
    }

    @Test
    void prefersNewerTranscriptFullAndDetectsActiveInFlightTurn() throws Exception {
        String sessionId = "live-agy-session-01";
        Path logs = Files.createDirectories(
                tempDir.resolve("brain").resolve(sessionId).resolve(".system_generated").resolve("logs"));
        Path older = logs.resolve("transcript.jsonl");
        Files.writeString(older,
                "{\"type\":\"USER_INPUT\",\"content\":\"Old prompt\",\"created_at\":\"2027-01-01T00:00:00Z\"}\n",
                StandardCharsets.UTF_8);
        Files.setLastModifiedTime(older, FileTime.fromMillis(System.currentTimeMillis() - 60_000L));

        Path full = logs.resolve("transcript_full.jsonl");
        Files.writeString(full,
                "{\"type\":\"USER_INPUT\",\"content\":\"Investigate live tailing\",\"created_at\":\"2027-01-01T00:01:00Z\"}\n"
                        + "{\"type\":\"PLANNER_RESPONSE\",\"status\":\"DONE\",\"tool_calls\":[{\"id\":\"c1\",\"name\":\"grep\"}],\"created_at\":\"2027-01-01T00:01:02Z\"}\n",
                StandardCharsets.UTF_8);

        AgyAdapter adapter = adapter();
        var liveBefore = adapter.sessionLiveState(sessionId).orElseThrow();
        assertTrue(liveBefore.active(), "Unanswered tool call in recent transcript_full.jsonl must mark session active");
        assertEquals("Antigravity working", liveBefore.activeReason());

        List<RichTurn> turnsBefore = adapter.readRichTurns(sessionId);
        assertEquals(2, turnsBefore.size());
        assertEquals("Investigate live tailing", turnsBefore.get(0).content());
        assertTrue(turnsBefore.get(1).streaming());

        // Complete the tool call and emit the final response.
        Files.writeString(full,
                "{\"type\":\"USER_INPUT\",\"content\":\"Investigate live tailing\",\"created_at\":\"2027-01-01T00:01:00Z\"}\n"
                        + "{\"type\":\"PLANNER_RESPONSE\",\"status\":\"DONE\",\"tool_calls\":[{\"id\":\"c1\",\"name\":\"grep\"}],\"created_at\":\"2027-01-01T00:01:02Z\"}\n"
                        + "{\"type\":\"TOOL_RESULT\",\"call_id\":\"c1\",\"output\":\"ok\",\"created_at\":\"2027-01-01T00:01:03Z\"}\n"
                        + "{\"type\":\"PLANNER_RESPONSE\",\"status\":\"DONE\",\"content\":\"All fixed!\",\"created_at\":\"2027-01-01T00:01:05Z\"}\n",
                StandardCharsets.UTF_8);

        var liveAfter = adapter.sessionLiveState(sessionId).orElseThrow();
        assertFalse(liveAfter.active(), "Completed final PLANNER_RESPONSE without open tool calls must clear active");
        List<RichTurn> turnsAfter = adapter.readRichTurns(sessionId);
        assertEquals(2, turnsAfter.size());
        assertEquals("All fixed!", turnsAfter.get(1).content());
        assertFalse(turnsAfter.get(1).streaming());
    }
}
