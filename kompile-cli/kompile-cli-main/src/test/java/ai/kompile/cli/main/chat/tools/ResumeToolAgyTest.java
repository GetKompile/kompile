package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.adapters.AgyAdapter;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ResumeToolAgyTest {

    @TempDir
    Path tempDir;

    @Test
    void resumeToolListsAndViewsAgyConversationsFromAdapter() throws Exception {
        Path agyRoot = Files.createDirectories(tempDir.resolve("agy"));
        Path workspace = Files.createDirectories(tempDir.resolve("repo")).toAbsolutePath().normalize();
        String agyId = "91cf3d4b-a67c-4d7e-867b-4991b977610d";

        Path db = agyRoot.resolve("conversation_summaries.db");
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
            st.execute("INSERT INTO conversation_summaries VALUES ('" + agyId
                    + "', 'Agy Resume Probe', 'preview', 4, '2026-12-01 08:39:28+00:00', '[\""
                    + workspace.toUri() + "\"]', '', 0)");
        }
        Path logs = Files.createDirectories(agyRoot.resolve("brain/" + agyId + "/.system_generated/logs"));
        Files.writeString(logs.resolve("transcript.jsonl"), String.join("\n",
                "{\"step_index\":0,\"type\":\"USER_INPUT\",\"created_at\":\"2026-12-01T08:21:30Z\",\"content\":\"<USER_REQUEST>Check resume tool</USER_REQUEST>\"}",
                "{\"step_index\":1,\"type\":\"PLANNER_RESPONSE\",\"created_at\":\"2026-12-01T08:21:35Z\",\"content\":\"Resume wired for agy.\"}"
        ) + "\n");

        ChatSourceRegistry previous = ChatSourceRegistry.getInstance();
        try {
            ChatSourceRegistry.setInstance(ChatSourceRegistry.of(List.of(new AgyAdapter() {
                @Override
                protected Path rootDir() {
                    return agyRoot;
                }
            })));

            ResumeTool tool = new ResumeTool(true);
            ObjectMapper mapper = new ObjectMapper();
            ToolContext ctx = new ToolContext("test-session", null, null, workspace, null);

            ObjectNode listReq = mapper.createObjectNode();
            listReq.put("action", "search");
            listReq.put("agent", "agy");
            ToolResult listRes = tool.execute(listReq, ctx);
            assertFalse(listRes.isError(), listRes.getOutput());
            assertTrue(listRes.getOutput().contains(agyId), listRes.getOutput());
            assertTrue(listRes.getOutput().contains("Agy Resume Probe"), listRes.getOutput());

            ObjectNode viewReq = mapper.createObjectNode();
            viewReq.put("action", "view");
            viewReq.put("session_id", agyId);
            ToolResult viewRes = tool.execute(viewReq, ctx);
            assertFalse(viewRes.isError(), viewRes.getOutput());
            assertTrue(viewRes.getOutput().contains("Check resume tool"), viewRes.getOutput());
            assertTrue(viewRes.getOutput().contains("Resume wired for agy."), viewRes.getOutput());
        } finally {
            ChatSourceRegistry.setInstance(previous);
        }
    }

    @Test
    void agyAgentNormalizationAndDirectClientSessionRestore() {
        assertEquals("agy", NativeResumeCoordinator.normalizeAgent("antigravity"));
        assertEquals("agy", NativeResumeCoordinator.normalizeAgent("agy"));
        assertTrue(ResumeTool.isProviderBackedSyntheticWrapper("emulated-1234", "agy"));
        assertFalse(ResumeTool.isStandardKompileChatSession("nonexistent-session", "kompile", "agy", null));

        ChatConfig config = new ChatConfig();
        config.setProvider("gemini");
        config.setAuthenticationMethod("native");
        DirectLlmClient client = new DirectLlmClient(config, new ObjectMapper());
        assertNull(client.agyNativeSession());
        client.resumeAgyNativeSession("agy-session-abc123");
        assertEquals("agy-session-abc123", client.agyNativeSession());
    }
}
