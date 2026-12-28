/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.EditBatchTool;
import ai.kompile.cli.main.chat.tools.EditPatchTool;
import ai.kompile.cli.main.chat.tools.EditTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FailedEditMandateTest {

    private final ObjectMapper mapper = JsonUtils.standardMapper();

    @BeforeEach
    void disableBuildEnforcer() {
        BuildEnforcerPolicy.testOverride = false;
    }

    @AfterEach
    void restoreBuildEnforcer() {
        BuildEnforcerPolicy.testOverride = null;
    }

    @Test
    void failedEditBlocksUnrelatedOpsUntilAppliedCleanly(@TempDir Path wd) throws Exception {
        Path fileA = wd.resolve("src/A.java");
        Path fileB = wd.resolve("src/B.java");
        Files.createDirectories(fileA.getParent());
        Files.writeString(fileA, "class A { int x = 1; }\n");
        Files.writeString(fileB, "class B { int y = 2; }\n");

        FailedEditMandate.Tracker tracker = new FailedEditMandate.Tracker();

        // Failed edit on A.java
        tracker.observeToolResult("edit",
                Map.of("file_path", "src/A.java", "old_string", "missing", "new_string", "fixed"),
                ToolResult.error("old_string not found in file"), wd);

        assertTrue(tracker.hasPendingFailures());
        assertEquals(1, tracker.pendingCount());

        // Unrelated operations are blocked
        EnforcerToolCallDecision bashBlock = tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd);
        assertNotNull(bashBlock);
        assertFalse(bashBlock.isAllowed());
        assertTrue(bashBlock.getCorrectionPrompt().contains("src/A.java"));
        assertTrue(bashBlock.getCorrectionPrompt().contains("STOP"));

        assertNotNull(tracker.evaluate("grep", "{\"pattern\":\"foo\"}", wd));
        assertNotNull(tracker.evaluate("build", "{\"command\":\"mvn test\"}", wd));
        assertNotNull(tracker.evaluate("edit", "{\"file_path\":\"src/B.java\",\"old_string\":\"2\",\"new_string\":\"3\"}", wd));
        assertNotNull(tracker.evaluate("read", "{\"file_path\":\"src/B.java\"}", wd));

        // Recovery operations on A.java, plus edit_coordinator / judge_control, are allowed
        assertNull(tracker.evaluate("read", "{\"file_path\":\"src/A.java\"}", wd));
        assertNull(tracker.evaluate("read_batch", "{\"files\":[\"src/A.java\"]}", wd));
        assertNull(tracker.evaluate("edit", "{\"file_path\":\"src/A.java\",\"old_string\":\"1\",\"new_string\":\"2\"}", wd));
        assertNull(tracker.evaluate("edit_coordinator", "{\"action\":\"query_edits\"}", wd));
        assertNull(tracker.evaluate("judge_control", "{\"action\":\"status\"}", wd));

        // Mixing A.java with unrelated B.java in read_batch or edit_batch is still blocked
        assertNotNull(tracker.evaluate("read_batch", "{\"files\":[\"src/A.java\",\"src/B.java\"]}", wd));
        assertNotNull(tracker.evaluate("edit_batch",
                "{\"edits\":[{\"file_path\":\"src/A.java\",\"old_string\":\"1\",\"new_string\":\"2\"},"
                        + "{\"file_path\":\"src/B.java\",\"old_string\":\"2\",\"new_string\":\"3\"}]}", wd));

        // Second failed attempt on A.java increments failureCount and stays blocked
        tracker.observeToolResult("edit",
                Map.of("file_path", "src/A.java", "old_string", "still missing", "new_string", "fixed"),
                ToolResult.error("still not found"), wd);
        assertEquals(2, tracker.pendingFailures().get(0).failureCount());
        assertNotNull(tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd));

        // Successful edit on A.java clears the block
        tracker.observeToolResult("edit",
                Map.of("file_path", "src/A.java", "old_string", "1", "new_string", "2"),
                ToolResult.success("Applied edit"), wd);
        assertFalse(tracker.hasPendingFailures());
        assertNull(tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd));
        assertNull(tracker.evaluate("edit", "{\"file_path\":\"src/B.java\",\"old_string\":\"2\",\"new_string\":\"3\"}", wd));
    }

    @Test
    void enforcesForEachSequentialFailedEdit(@TempDir Path wd) throws Exception {
        Path fileA = wd.resolve("A.java");
        Path fileB = wd.resolve("B.java");
        Files.writeString(fileA, "a\n");
        Files.writeString(fileB, "b\n");

        FailedEditMandate.Tracker tracker = new FailedEditMandate.Tracker();

        // First failed edit
        tracker.observeToolResult("edit", Map.of("file_path", "A.java"), ToolResult.error("no match"), wd);
        assertNotNull(tracker.evaluate("bash", "{\"command\":\"echo 1\"}", wd));
        tracker.observeToolResult("edit", Map.of("file_path", "A.java"), ToolResult.success("Applied edit"), wd);
        assertNull(tracker.evaluate("bash", "{\"command\":\"echo 1\"}", wd));

        // Second failed edit must ALSO block until fixed
        tracker.observeToolResult("edit", Map.of("file_path", "B.java"), ToolResult.error("ambiguous match"), wd);
        EnforcerToolCallDecision blocked = tracker.evaluate("bash", "{\"command\":\"echo 2\"}", wd);
        assertNotNull(blocked);
        assertTrue(blocked.getCorrectionPrompt().contains("B.java"));

        // Write fallback on B.java resolves it cleanly
        tracker.observeToolResult("write", Map.of("file_path", "B.java"), ToolResult.success("Wrote B.java"), wd);
        assertFalse(tracker.hasPendingFailures());
        assertNull(tracker.evaluate("bash", "{\"command\":\"echo 2\"}", wd));
    }

    @Test
    void editBatchPartialFailureTracksEveryFailedFileIndividually(@TempDir Path wd) throws Exception {
        Path fileA = wd.resolve("A.java");
        Path fileB = wd.resolve("B.java");
        Path fileC = wd.resolve("C.java");
        Path fileD = wd.resolve("D.java");
        Files.writeString(fileA, "alpha\n");
        Files.writeString(fileB, "beta\n");
        Files.writeString(fileC, "gamma\n");
        Files.writeString(fileD, "delta\n");

        ToolContext ctx = new ToolContext("test-session", null, null, wd, null);
        ctx.setAutoApproveAll(true);
        ctx.recordFileRead(fileA);
        ctx.recordFileRead(fileB);
        ctx.recordFileRead(fileC);

        ObjectNode params = mapper.createObjectNode();
        ArrayNode edits = params.putArray("edits");
        edits.addObject().put("file_path", "A.java").put("old_string", "alpha").put("new_string", "ALPHA");
        edits.addObject().put("file_path", "B.java").put("old_string", "NOPE").put("new_string", "BETA");
        edits.addObject().put("file_path", "C.java").put("old_string", "NOPE").put("new_string", "GAMMA");

        ToolResult result = new EditBatchTool().execute(params, ctx);
        // Partial success returns isError=false, but 2 files failed!
        assertFalse(result.isError());
        assertEquals(2, result.getMetadata().get("filesFailed"));

        FailedEditMandate.Tracker tracker = new FailedEditMandate.Tracker();
        tracker.observeToolResult("edit_batch", params, result, wd);

        assertEquals(2, tracker.pendingCount());
        // Unrelated operations and file D are blocked
        assertNotNull(tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd));
        assertNotNull(tracker.evaluate("edit", "{\"file_path\":\"D.java\"}", wd));
        // Both B and C may be read or retried
        assertNull(tracker.evaluate("read_batch", "{\"files\":[\"B.java\",\"C.java\"]}", wd));
        assertNull(tracker.evaluate("edit", "{\"file_path\":\"B.java\"}", wd));
        assertNull(tracker.evaluate("edit", "{\"file_path\":\"C.java\"}", wd));

        // Fixing B.java alone does NOT unblock C.java
        tracker.observeToolResult("edit", Map.of("file_path", "B.java"), ToolResult.success("Applied edit"), wd);
        assertEquals(1, tracker.pendingCount());
        EnforcerToolCallDecision stillBlocked = tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd);
        assertNotNull(stillBlocked);
        assertTrue(stillBlocked.getCorrectionPrompt().contains("C.java"));
        assertFalse(stillBlocked.getCorrectionPrompt().contains("B.java"));

        // Fixing C.java unblocks everything
        tracker.observeToolResult("edit", Map.of("file_path", "C.java"), ToolResult.success("Applied edit"), wd);
        assertFalse(tracker.hasPendingFailures());
        assertNull(tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd));
    }

    @Test
    void editPatchPartialFailureTracksFailedFile(@TempDir Path wd) throws Exception {
        Path fileA = wd.resolve("A.txt");
        Path fileB = wd.resolve("B.txt");
        Files.writeString(fileA, "line1\nline2\n");
        Files.writeString(fileB, "hello\nworld\n");

        ToolContext ctx = new ToolContext("test-session", null, null, wd, null);
        ctx.setAutoApproveAll(true);
        ctx.recordFileRead(fileA);
        ctx.recordFileRead(fileB);

        ObjectNode params = mapper.createObjectNode();
        ArrayNode patches = params.putArray("patches");
        patches.addObject().put("file_path", "A.txt").put("patch", "@@\n-line1\n+LINE1\n line2\n");
        patches.addObject().put("file_path", "B.txt").put("patch", "@@\n-NONEXISTENT\n+HELLO\n");

        ToolResult result = new EditPatchTool().execute(params, ctx);
        assertFalse(result.isError());

        FailedEditMandate.Tracker tracker = new FailedEditMandate.Tracker();
        tracker.observeToolResult("edit_patch", params, result, wd);

        assertEquals(1, tracker.pendingCount());
        assertEquals("B.txt", tracker.pendingFailures().get(0).displayPath());
        assertNotNull(tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd));
        assertNull(tracker.evaluate("edit", "{\"file_path\":\"B.txt\"}", wd));
    }

    @Test
    void patchFailureExtractsUnifiedDiffAndApplyPatchTargets(@TempDir Path wd) throws Exception {
        Path fileA = wd.resolve("src/Foo.java");
        Files.createDirectories(fileA.getParent());
        Files.writeString(fileA, "class Foo {}\n");

        FailedEditMandate.Tracker tracker = new FailedEditMandate.Tracker();
        String diff = "--- a/src/Foo.java\n+++ b/src/Foo.java\n@@ -1 +1 @@\n-bad\n+good\n";
        tracker.observeToolResult("patch", Map.of("patch", diff),
                ToolResult.error("Patch failed — hunk rejected"), wd);

        assertEquals(1, tracker.pendingCount());
        assertEquals("src/Foo.java", tracker.pendingFailures().get(0).displayPath());
        assertNotNull(tracker.evaluate("grep", "{\"pattern\":\"Foo\"}", wd));
        assertNull(tracker.evaluate("edit", "{\"file_path\":\"src/Foo.java\"}", wd));

        // Succeeding with apply_patch format clears it
        String applyPatch = "*** Begin Patch\n*** Update File: src/Foo.java\n@@\n-class Foo {}\n+class Foo { int x; }\n*** End Patch\n";
        tracker.observeToolResult("patch", Map.of("patch", applyPatch),
                ToolResult.success("Patched src/Foo.java"), wd);
        assertFalse(tracker.hasPendingFailures());
    }

    @Test
    void missingFileFailureDoesNotDeadlock(@TempDir Path wd) throws Exception {
        Path realFile = wd.resolve("src/RealName.java");
        Files.createDirectories(realFile.getParent());
        Files.writeString(realFile, "class RealName {}\n");

        FailedEditMandate.Tracker tracker = new FailedEditMandate.Tracker();
        tracker.observeToolResult("edit",
                Map.of("file_path", "src/TypoName.java", "old_string", "a", "new_string", "b"),
                ToolResult.error("File not found: src/TypoName.java"), wd);

        assertTrue(tracker.hasPendingFailures());
        assertFalse(tracker.pendingFailures().get(0).targetExists());

        // Unrelated shell/build still blocked
        assertNotNull(tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd));
        // Discovery and editing the real file are allowed so agent can recover from typo
        assertNull(tracker.evaluate("glob", "{\"pattern\":\"*.java\"}", wd));
        assertNull(tracker.evaluate("read", "{\"file_path\":\"src/RealName.java\"}", wd));
        assertNull(tracker.evaluate("edit", "{\"file_path\":\"src/RealName.java\"}", wd));

        // Applying edit to real file clears the missing-file pending entry
        tracker.observeToolResult("edit", Map.of("file_path", "src/RealName.java"),
                ToolResult.success("Applied edit"), wd);
        assertFalse(tracker.hasPendingFailures());
        assertNull(tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd));
    }

    @Test
    void policyAndPermissionRefusalsDoNotLockSession(@TempDir Path wd) throws Exception {
        Path fileA = wd.resolve("A.java");
        Files.writeString(fileA, "a\n");

        FailedEditMandate.Tracker tracker = new FailedEditMandate.Tracker();
        tracker.observeToolResult("edit", Map.of("file_path", "A.java"),
                ToolResult.error("Direct file mutation of managed memory is blocked: " + fileA), wd);
        tracker.observeToolResult("edit", Map.of("file_path", "A.java"),
                ToolResult.error("Permission denied: edit - " + fileA), wd);
        tracker.observeToolResult("edit", Map.of("file_path", "A.java"),
                ToolResult.error("BLOCKED by enforcer: shell mandate"), wd);

        assertFalse(tracker.hasPendingFailures());
    }

    @Test
    void configOptOutDisablesBlocking(@TempDir Path wd) throws Exception {
        Path fileA = wd.resolve("A.java");
        Files.writeString(fileA, "a\n");

        EnforcerConfig config = new EnforcerConfig();
        config.setBlockOnFailedEdit(false);
        config.save(wd);

        FailedEditMandate.Tracker tracker = new FailedEditMandate.Tracker();
        tracker.observeToolResult("edit", Map.of("file_path", "A.java"),
                ToolResult.error("old_string not found"), wd);

        assertNull(tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd));
    }

    @Test
    void enforcerToolCallGuardBlocksEvenWithoutJudgePolicy(@TempDir Path wd) throws Exception {
        Path fileA = wd.resolve("A.java");
        Files.writeString(fileA, "hello\n");

        FailedEditMandate.Tracker tracker = new FailedEditMandate.Tracker();
        tracker.observeToolResult("edit", Map.of("file_path", "A.java"),
                ToolResult.error("old_string not found"), wd);

        JudgeControl control = JudgeControl.load("failed-edit-test-" + System.nanoTime());
        control.setEnabled(false); // Even with judge disabled, deterministic mandate still blocks!

        EnforcerToolCallDecision blocked = EnforcerToolCallGuard.evaluateSession(
                null, null, tracker, wd, "bash", Map.of("command", "mvn test"), control, mapper);
        assertFalse(blocked.isAllowed());
        assertTrue(blocked.getCorrectionPrompt().contains("A.java"));

        // Retry on A.java is allowed
        EnforcerToolCallDecision retryAllowed = EnforcerToolCallGuard.evaluateSession(
                null, null, tracker, wd, "edit", Map.of("file_path", "A.java"), control, mapper);
        assertTrue(retryAllowed.isAllowed());

        // Succeed -> bash is allowed again
        tracker.observeToolResult("edit", Map.of("file_path", "A.java"),
                ToolResult.success("Applied edit"), wd);
        EnforcerToolCallDecision afterFix = EnforcerToolCallGuard.evaluateSession(
                null, null, tracker, wd, "bash", Map.of("command", "mvn test"), control, mapper);
        assertTrue(afterFix.isAllowed());
    }

    @Test
    void claudePreToolAndStopHooksBlockUntilFailedEditSucceeds(@TempDir Path wd) throws Exception {
        Path fileA = wd.resolve("src/App.java");
        Files.createDirectories(fileA.getParent());
        Files.writeString(fileA, "class App {}\n");

        // Disable memory mandate in this project so hooks test failed-edit mandate in isolation
        EnforcerConfig config = new EnforcerConfig();
        config.setMemoryBeforeResponse(false);
        config.setBlockOnFailedEdit(true);
        config.save(wd);

        Path transcript = wd.resolve("transcript.jsonl");
        String failedTurn = ""
                + "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":\"fix App.java\"}}\n"
                + "{\"type\":\"assistant\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"tu_1\",\"name\":\"mcp__kompile__edit\",\"input\":{\"file_path\":\"src/App.java\",\"old_string\":\"bad\",\"new_string\":\"good\"}}]}}\n"
                + "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"tu_1\",\"is_error\":true,\"content\":\"old_string not found in file\"}]}}\n";
        Files.writeString(transcript, failedTurn, StandardCharsets.UTF_8);

        // PreToolUse blocks unrelated tool (Grep)
        ObjectNode preGrep = mapper.createObjectNode()
                .put("tool_name", "mcp__kompile__grep")
                .put("cwd", wd.toString())
                .put("transcript_path", transcript.toString());
        preGrep.putObject("tool_input").put("pattern", "App");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = ShellMandateHook.run(
                new ByteArrayInputStream(preGrep.toString().getBytes(StandardCharsets.UTF_8)),
                new PrintStream(err, true, StandardCharsets.UTF_8), null, null);
        assertEquals(2, rc);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("FAILED EDIT MANDATE"));

        // PreToolUse allows Read and Edit on src/App.java
        ObjectNode preRead = mapper.createObjectNode()
                .put("tool_name", "mcp__kompile__read")
                .put("cwd", wd.toString())
                .put("transcript_path", transcript.toString());
        preRead.putObject("tool_input").put("file_path", "src/App.java");
        assertEquals(0, ShellMandateHook.run(
                new ByteArrayInputStream(preRead.toString().getBytes(StandardCharsets.UTF_8)),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), null, null));

        // Stop hook holds turn open (even for a subagent at depth=1!)
        ObjectNode stopEvent = mapper.createObjectNode()
                .put("session_id", "sess-failed-edit")
                .put("cwd", wd.toString())
                .put("transcript_path", transcript.toString())
                .put("stop_hook_active", false);
        ByteArrayOutputStream stopErr = new ByteArrayOutputStream();
        int stopRc = MemoryResponseHook.run(
                new ByteArrayInputStream(stopEvent.toString().getBytes(StandardCharsets.UTF_8)),
                new PrintStream(stopErr, true, StandardCharsets.UTF_8),
                "1", wd.resolve("hook-state"));
        assertEquals(2, stopRc);
        assertTrue(stopErr.toString(StandardCharsets.UTF_8).contains("src/App.java"));

        // Append successful edit on src/App.java to transcript
        String fixTurn = ""
                + "{\"type\":\"assistant\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"tu_2\",\"name\":\"mcp__kompile__edit\",\"input\":{\"file_path\":\"src/App.java\",\"old_string\":\"class App {}\",\"new_string\":\"class App { int x; }\"}}]}}\n"
                + "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"tu_2\",\"is_error\":false,\"content\":\"Applied edit\"}]}}\n";
        Files.writeString(transcript, failedTurn + fixTurn, StandardCharsets.UTF_8);

        // Now PreToolUse allows Grep and Stop hook lets the turn end
        assertEquals(0, ShellMandateHook.run(
                new ByteArrayInputStream(preGrep.toString().getBytes(StandardCharsets.UTF_8)),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), null, null));
        assertEquals(0, MemoryResponseHook.run(
                new ByteArrayInputStream(stopEvent.toString().getBytes(StandardCharsets.UTF_8)),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                "1", wd.resolve("hook-state")));
    }

    @Test
    void realEditToolFailureIntegratesEndToEnd(@TempDir Path wd) throws Exception {
        Path fileA = wd.resolve("Demo.java");
        Files.writeString(fileA, "class Demo { int v = 1; }\n");

        ToolContext ctx = new ToolContext("test-session", null, null, wd, null);
        ctx.setAutoApproveAll(true);
        ctx.recordFileRead(fileA);

        EditTool editTool = new EditTool();
        FailedEditMandate.Tracker tracker = new FailedEditMandate.Tracker();

        // Failing edit
        ObjectNode badArgs = mapper.createObjectNode()
                .put("file_path", "Demo.java")
                .put("old_string", "int v = 999;")
                .put("new_string", "int v = 2;");
        ToolResult badRes = editTool.execute(badArgs, ctx);
        assertTrue(badRes.isError());
        tracker.observeToolResult("edit", badArgs, badRes, wd);
        assertNotNull(tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd));

        // Fixing edit
        ObjectNode goodArgs = mapper.createObjectNode()
                .put("file_path", "Demo.java")
                .put("old_string", "int v = 1;")
                .put("new_string", "int v = 2;");
        assertNull(tracker.evaluate("edit", goodArgs.toString(), wd));
        ToolResult goodRes = editTool.execute(goodArgs, ctx);
        assertFalse(goodRes.isError());
        tracker.observeToolResult("edit", goodArgs, goodRes, wd);
        assertNull(tracker.evaluate("bash", "{\"command\":\"mvn test\"}", wd));
    }
}
