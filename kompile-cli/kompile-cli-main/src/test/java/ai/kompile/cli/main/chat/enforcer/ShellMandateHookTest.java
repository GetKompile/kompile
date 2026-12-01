package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationMessage;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.*;

class ShellMandateHookTest {
    private final ObjectMapper mapper = new ObjectMapper();

    /** This suite tests hook mechanics; the build enforcer layer is covered separately. */
    @BeforeEach
    void disableBuildEnforcer() {
        BuildEnforcerPolicy.testOverride = false;
    }

    @AfterEach
    void restoreBuildEnforcer() {
        BuildEnforcerPolicy.testOverride = null;
    }

    @ParameterizedTest
    @ValueSource(strings = {"cd project && sed -n 1p input.txt", "cat input.txt", "printf MATCH | cat",
            "cd project && grep MATCH input.txt", "cd project; rg MATCH", "(cd project && cat)"})
    void nativeBashIsDeniedBeforeExecution(String command) throws Exception {
        var event = mapper.createObjectNode().put("tool_name", "Bash");
        event.putObject("tool_input").put("command", command);
        var error = new ByteArrayOutputStream();
        assertEquals(2, run(event.toString(), error));
        assertTrue(error.toString(StandardCharsets.UTF_8).contains("kompile"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "until test -f ready; do :; done",
            "until ! kill -0 $pid 2>/dev/null; do :; done",
            "until false; do sleep 1; done",
            "bash -c 'until false; do :; done'"
    })
    void nativeUntilLoopsAreDeniedWithMonitorGuidance(String command) throws Exception {
        var event = mapper.createObjectNode().put("tool_name", "Bash");
        event.putObject("tool_input").put("command", command);
        var error = new ByteArrayOutputStream();
        assertEquals(2, run(event.toString(), error));
        String message = error.toString(StandardCharsets.UTF_8);
        assertTrue(message.contains("until"), message);
        assertTrue(message.contains("action=monitor"), message);
    }

    @ParameterizedTest
    @CsvSource({"Write,file_path", "Edit,file_path", "MultiEdit,file_path",
            "NotebookEdit,notebook_path", "mcp__kompile__write,file_path", "mcp__kompile__edit,path"})
    void nativeMemoryMutationsAreDeniedWithMemoryToolGuidance(String tool, String field) {
        var event = mapper.createObjectNode().put("tool_name", tool);
        event.putObject("tool_input").put(field,
                "/home/user/.claude/projects/-repo/memory/feedback.md").put("content", "Remember this");
        var error = new ByteArrayOutputStream();
        assertEquals(2, run(event.toString(), error));
        String message = error.toString(StandardCharsets.UTF_8);
        assertTrue(message.contains("memory"), message);
        assertTrue(message.contains("mcp__kompile__memory"), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {".claude/memory/MEMORY.md", ".claude/projects/-repo/memory/feedback.md",
            "~/.claude/projects/-repo/memory/MEMORY.md", ".claude/MEMORY.md",
            ".claude/projects/-repo/MEMORY.md", ".claude/projects/-repo/./memory/subdir/../note.md",
            ".kompile/memory/feedback.md"})
    void claudeMemoryLocationsAreProtected(String target) {
        var event = mapper.createObjectNode().put("tool_name", "Write");
        event.putObject("tool_input").put("file_path", target).put("content", "Remember this");
        assertEquals(2, run(event.toString(), new ByteArrayOutputStream()));
    }

    @Test
    void hookUsesEventCwdAndResolvesSymlinkAliases(@TempDir Path cwd) throws Exception {
        Path memory = Files.createDirectories(cwd.resolve(".claude/projects/-repo/memory"));
        Files.createSymbolicLink(cwd.resolve("notes"), memory);
        Path existing = memory.resolve("feedback.md");
        Files.writeString(existing, "original");
        for (String target : new String[]{"notes/feedback.md", "notes/new.md"}) {
            var event = mapper.createObjectNode().put("tool_name", "Edit").put("cwd", cwd.toString());
            event.putObject("tool_input").put("file_path", target).put("new_string", "overwrite");
            assertEquals(2, run(event.toString(), new ByteArrayOutputStream()));
        }
        assertEquals("original", Files.readString(existing));
        assertFalse(Files.exists(memory.resolve("new.md")));
    }

    @ParameterizedTest
    @ValueSource(strings = {".claude/settings.json", ".claude/CLAUDE.md", ".claude/skills/review/SKILL.md",
            "src/memory/MEMORY.md", "docs/MEMORY.md", ".claude/projects/-repo/memory-backup.md"})
    void ordinaryFilesAndClaudeConfigurationRemainAllowed(String target) {
        var event = mapper.createObjectNode().put("tool_name", "Write");
        event.putObject("tool_input").put("file_path", target)
                .put("content", "Documentation mentioning .claude/projects/-repo/memory/MEMORY.md");
        assertEquals(0, run(event.toString(), new ByteArrayOutputStream()));
    }

    @Test
    void memoryToolAndReadOnlyMemoryAccessRemainAllowed() {
        for (String tool : new String[]{"Read", "mcp__kompile__read", "mcp__kompile__memory"}) {
            var event = mapper.createObjectNode().put("tool_name", tool);
            event.putObject("tool_input").put("file_path", ".claude/projects/-repo/memory/MEMORY.md")
                    .put("action", "save").put("content", "Remember this");
            assertEquals(0, run(event.toString(), new ByteArrayOutputStream()));
        }
    }

    @Test
    void compliantBuildAndDedicatedToolsRemainAllowed() throws Exception {
        assertEquals(0, run("{\"tool_name\":\"Bash\",\"tool_input\":{\"command\":\"mvn test\"}}", new ByteArrayOutputStream()));
        assertEquals(0, run("{\"tool_name\":\"mcp__kompile__grep\",\"tool_input\":{\"pattern\":\"MATCH\"}}", new ByteArrayOutputStream()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"list", "output", "status", "stream", "kill", "monitor", "unmonitor", "monitors"})
    void processActionsThatRunNoCommandRemainAllowed(String action) {
        var event = mapper.createObjectNode().put("tool_name", "mcp__kompile__process");
        event.putObject("tool_input").put("action", action).put("process_id", "proc-1");
        assertEquals(0, run(event.toString(), new ByteArrayOutputStream()));
    }

    @Test
    void processLaunchIsStillCheckedAndFailsClosedWithoutACommand() {
        var denied = mapper.createObjectNode().put("tool_name", "mcp__kompile__process");
        denied.putObject("tool_input").put("action", "launch").put("command", "cat input.txt");
        var error = new ByteArrayOutputStream();
        assertEquals(2, run(denied.toString(), error));
        assertTrue(error.toString(StandardCharsets.UTF_8).contains("kompile"));

        var build = mapper.createObjectNode().put("tool_name", "mcp__kompile__process");
        build.putObject("tool_input").put("action", "launch").put("command", "mvn test");
        assertEquals(0, run(build.toString(), new ByteArrayOutputStream()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"tool_name\":\"Bash\",\"tool_input\":{\"action\":\"output\"}}",
            "{\"tool_name\":\"mcp__kompile__process\",\"tool_input\":{\"action\":\"launch\"}}",
            "{\"tool_name\":\"mcp__kompile__process\",\"tool_input\":{\"process_id\":\"proc-1\"}}",
            "{\"tool_name\":\"mcp__kompile__process\",\"tool_input\":{\"action\":\" \"}}",
            "{\"tool_name\":\"mcp__kompile__process\",\"tool_input\":[]}"})
    void commandlessShellCallsStillFailClosed(String event) {
        assertEquals(2, run(event, new ByteArrayOutputStream()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid", "null", "{}", "{\"tool_name\":\"Bash\",\"tool_input\":{}}",
            "{\"tool_name\":\"Write\",\"tool_input\":[]}"})
    void unreadableHookEventsFailClosed(String event) {
        assertEquals(2, run(event, new ByteArrayOutputStream()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SendMessage", "sendmessage", "SENDMESSAGE"})
    void nativeSendMessageIsDeniedWithEditCoordinatorRouting(String tool) {
        var event = mapper.createObjectNode().put("tool_name", tool);
        event.putObject("tool_input").put("recipient", "6429604c").put("message", "status?");
        var error = new ByteArrayOutputStream();
        assertEquals(2, run(event.toString(), error));
        String message = error.toString(StandardCharsets.UTF_8);
        assertTrue(message.contains("edit_coordinator"), message);
        assertTrue(message.contains("send_message"), message);
        assertTrue(message.contains("target_session_id"), message);
    }

    @Test
    void editCoordinatorMessageBusRemainsAllowed() {
        var event = mapper.createObjectNode().put("tool_name", "mcp__kompile__edit_coordinator");
        event.putObject("tool_input").put("action", "send_message")
                .put("target_session_id", "6429604c").put("message", "status?");
        assertEquals(0, run(event.toString(), new ByteArrayOutputStream()));
    }

    @Test
    void nativeToolIsDeniedWhileTheChatOwesAReply(@TempDir Path project) throws Exception {
        Files.writeString(project.resolve("kompile.project.json"), "{}");
        CoordinationStateManager chat = new CoordinationStateManager(project, "hook-chat",
                JsonUtils.standardMapper(), project.resolve("system-coordination"));
        CoordinationStateManager peer = new CoordinationStateManager(project, "hook-peer",
                JsonUtils.standardMapper(), project.resolve("system-coordination"));
        try {
            CoordinationMessage asked = peer.sendTrackedMessageAs("hook-peer", "hook-chat", "request",
                    "Which test class are you running?", null, true);
            assertTrue(chat.acknowledgeMessage(asked.getMessageId()));

            var read = mapper.createObjectNode().put("tool_name", "Read").put("cwd", project.toString());
            read.putObject("tool_input").put("file_path", project.resolve("kompile.project.json").toString());
            var error = new ByteArrayOutputStream();
            assertEquals(2, run(read.toString(), error, "hook-chat"),
                    "native tools never reach the tool host, so the hook enforces the reply");
            String message = error.toString(StandardCharsets.UTF_8);
            assertTrue(message.contains("reply_to=" + asked.getMessageId()), message);
            assertEquals(0, run(read.toString(), new ByteArrayOutputStream(), "another-chat"),
                    "only the chat that owes the reply is held");

            var reply = mapper.createObjectNode().put("tool_name", "mcp__kompile__edit_coordinator")
                    .put("cwd", project.toString());
            reply.putObject("tool_input").put("action", "send_message")
                    .put("target_session_id", "hook-peer").put("reply_to", asked.getMessageId())
                    .put("message", "MessageDeliveryTrackerTest");
            assertEquals(0, run(reply.toString(), new ByteArrayOutputStream(), "hook-chat"),
                    "the reply itself stays allowed");

            chat.sendMessage("hook-peer", "response", "MessageDeliveryTrackerTest", asked.getMessageId());
            assertEquals(0, run(read.toString(), new ByteArrayOutputStream(), "hook-chat"));
        } finally {
            chat.shutdown();
            peer.shutdown();
        }
    }

    @Test
    void everyToolButMemoryIsRefusedUntilTheTurnCallsMemory(@TempDir Path project) throws Exception {
        Path transcript = project.resolve("session.jsonl");
        Files.writeString(transcript,
                "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":\"Continue\"}}\n");
        var read = mapper.createObjectNode().put("tool_name", "Read").put("cwd", project.toString())
                .put("transcript_path", transcript.toString());
        read.putObject("tool_input").put("file_path", "notes.md");
        var error = new ByteArrayOutputStream();
        assertEquals(2, run(read.toString(), error), "a native tool before the turn's memory call");
        assertTrue(error.toString(StandardCharsets.UTF_8).contains(MemoryResponseMandate.MARKER), error.toString());

        var mcpBash = read.deepCopy().put("tool_name", "mcp__kompile__bash");
        mcpBash.putObject("tool_input").put("command", "git status");
        assertEquals(2, run(mcpBash.toString(), new ByteArrayOutputStream()), "Kompile's MCP tools too");

        for (String allowed : new String[] {"mcp__kompile__memory", "ToolSearch", "mcp__kompile__activate_tools"}) {
            var loader = read.deepCopy().put("tool_name", allowed);
            loader.putObject("tool_input").put("action", "recall").put("query", "select:mcp__kompile__memory");
            assertEquals(0, run(loader.toString(), new ByteArrayOutputStream()), allowed + " reaches memory");
        }

        Files.writeString(transcript, "{\"type\":\"assistant\",\"message\":{\"role\":\"assistant\",\"content\":["
                + "{\"type\":\"tool_use\",\"id\":\"m\",\"name\":\"mcp__kompile__memory\","
                + "\"input\":{\"action\":\"recall\",\"query\":\"notes\"}}]}}\n",
                StandardOpenOption.APPEND);
        assertEquals(2, run(read.toString(), new ByteArrayOutputStream()), "a start is not a recall result");
        Files.writeString(transcript, "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":["
                + "{\"type\":\"tool_result\",\"tool_use_id\":\"m\",\"is_error\":false,"
                + "\"content\":\"No memory matches\"}]}}\n", StandardOpenOption.APPEND);
        assertEquals(0, run(read.toString(), new ByteArrayOutputStream()), "after successful recall");

        Files.writeString(transcript,
                "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":\"Next request\"}}\n",
                StandardOpenOption.APPEND);
        assertEquals(2, run(read.toString(), new ByteArrayOutputStream()), "a new prompt needs its own call");

        assertEquals(0, ShellMandateHook.run(new ByteArrayInputStream(read.toString().getBytes(StandardCharsets.UTF_8)),
                new PrintStream(new ByteArrayOutputStream()), null, "1"), "Kompile subagents are exempt");
        EnforcerConfig optOut = new EnforcerConfig();
        optOut.setMemoryBeforeResponse(false);
        optOut.save(project);
        assertEquals(0, run(read.toString(), new ByteArrayOutputStream()), "the project opted out");
    }

    private int run(String event, ByteArrayOutputStream error) {
        // No chat session: the owed-reply gate reads the environment in production only.
        return run(event, error, null);
    }

    private int run(String event, ByteArrayOutputStream error, String chatSessionId) {
        return ShellMandateHook.run(new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(error), chatSessionId);
    }
}
