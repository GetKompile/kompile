/*
 *   Copyright 2025 Kompile Inc.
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryResponseMandateTest {

    private static final String PROMPT =
            "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":\"fix the build\"}}";
    private static final String MEMORY_CALL = "{\"type\":\"assistant\",\"message\":{\"role\":\"assistant\","
            + "\"content\":[{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"mcp__kompile__memory\","
            + "\"input\":{\"action\":\"recall\",\"query\":\"build\"}}]}}";
    private static final String MEMORY_RESULT = "{\"type\":\"user\",\"message\":{\"role\":\"user\","
            + "\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"t1\",\"content\":\"ok\"}]}}";
    private static final String FAILED_RECALL = MEMORY_RESULT.replace("\"content\":\"ok\"",
            "\"content\":\"recall failed\",\"is_error\":true");
    private static final String NO_MATCH_RECALL = MEMORY_RESULT.replace("\"content\":\"ok\"",
            "\"content\":\"No memory matches for query='build' type=''\",\"is_error\":false");
    private static final String ANSWER = "{\"type\":\"assistant\",\"message\":{\"role\":\"assistant\","
            + "\"content\":[{\"type\":\"text\",\"text\":\"done\"}]}}";
    private static final String READ_CALL = "{\"type\":\"assistant\",\"message\":{\"role\":\"assistant\","
            + "\"content\":[{\"type\":\"tool_use\",\"id\":\"t2\",\"name\":\"Read\",\"input\":{}}]}}";

    @TempDir
    Path dir;

    @Test
    void memoryToolIsRecognisedUnderEveryVendorNaming() {
        assertTrue(MemoryResponseMandate.isMemoryTool("memory"));
        assertTrue(MemoryResponseMandate.isMemoryTool("mcp__kompile__memory"));
        assertTrue(MemoryResponseMandate.isMemoryTool("kompile_memory"));
        assertTrue(MemoryResponseMandate.isMemoryTool("mcp_kompile_memory"));
        assertTrue(MemoryResponseMandate.isMemoryTool(" Memory "));
        assertFalse(MemoryResponseMandate.isMemoryTool("semantic_memory"));
        assertFalse(MemoryResponseMandate.isMemoryTool("mcp__kompile__semantic_memory"));
        assertFalse(MemoryResponseMandate.isMemoryTool("kompile_semantic_memory"));
        assertFalse(MemoryResponseMandate.isMemoryTool("memory_bank"));
        assertFalse(MemoryResponseMandate.isMemoryTool(null));
    }

    @Test
    void recallClassifierRequiresKompileMemoryAndExplicitRecallWithTextQuery() {
        String recall = "{\"action\":\"recall\",\"query\":\" build \"}";
        String search = "{\"action\":\"search\",\"query\":\" build \"}";
        for (String tool : List.of("memory", "mcp__kompile__memory", "kompile_memory", "mcp_kompile_memory")) {
            assertTrue(MemoryResponseMandate.isRecall(tool, recall), tool);
            assertTrue(MemoryResponseMandate.isRecall(tool, search), tool + " search");
        }
        for (String tool : List.of("mcp__other__memory", "mcp__other__kompile_memory", "semantic_memory")) {
            assertFalse(MemoryResponseMandate.isRecall(tool, recall), tool);
        }
        assertFalse(MemoryResponseMandate.isRecall(null, recall));
        assertFalse(MemoryResponseMandate.isRecall("memory", null));
        for (String args : List.of("", "{", "[]", recall + " {}", "{\"query\":\"build\"}",
                "{\"action\":\"save\",\"query\":\"build\"}", "{\"action\":[\"recall\"],\"query\":\"build\"}",
                "{\"action\":\"save\",\"action\":\"recall\",\"query\":\"build\"}",
                "{\"action\":\"recall\",\"memoryType\":\"project\"}", "{\"action\":\"recall\",\"query\":\" \\t\"}",
                "{\"action\":\"search\",\"query\":\"   \"}",
                "{\"action\":\"recall\",\"query\":7}", "{\"action\":\"recall\",\"query\":null}")) {
            assertFalse(MemoryResponseMandate.isRecall("memory", args), args);
        }
    }

    @Test
    void directModePromptsOmitToolSearchWhenMemoryIsAlreadyLoaded() {
        String directive = MemoryResponseMandate.withTurnDirective("fix tests", true);
        assertTrue(directive.contains("already active"), directive);
        assertFalse(directive.contains("ToolSearch"), directive);

        String refusal = MemoryResponseMandate.toolGateRefusal("read", true);
        assertTrue(refusal.contains("already active"), refusal);
        assertFalse(refusal.contains("ToolSearch"), refusal);

        String correction = MemoryResponseMandate.correctionPrompt(1, 2, true);
        assertTrue(correction.contains("already active"), correction);
        assertFalse(correction.contains("ToolSearch"), correction);
    }

    @Test
    void memoryCallsSumsEveryNaming() {
        assertEquals(3, MemoryResponseMandate.memoryCalls(Map.of(
                "memory", new AtomicInteger(1), "kompile_memory", new AtomicInteger(2),
                "semantic_memory", new AtomicInteger(5), "read", new AtomicInteger(9))));
        assertEquals(0, MemoryResponseMandate.memoryCalls(null));
    }

    @Test
    void mandateIsOnWithoutConfigAndOffWhenTheProjectOptsOut() throws Exception {
        MemoryResponseMandate.Settings defaults = MemoryResponseMandate.Settings.load(dir);
        assertTrue(defaults.enabled(), "no config file must mean ON (opt-out mandate)");
        assertEquals(MemoryResponseMandate.DEFAULT_MAX_CORRECTIONS, defaults.maxCorrections());

        EnforcerConfig config = new EnforcerConfig();
        assertTrue(config.isMemoryBeforeResponse(), "a fresh config ships the mandate ON");
        config.setMemoryBeforeResponse(false);
        config.setMemoryBeforeResponseMaxCorrections(99);
        config.save(dir);

        MemoryResponseMandate.Settings saved = MemoryResponseMandate.Settings.load(dir);
        assertFalse(saved.enabled());
        assertEquals(MemoryResponseMandate.HARD_MAX_CORRECTIONS, saved.maxCorrections());
        assertFalse(config.isEnforcementEnabled(),
                "opting out must not turn an otherwise empty config into an enforced judge policy");
    }

    @Test
    void transcriptCountsOnlyPairedSuccessfulRecallsAfterTheLastUserPrompt() throws Exception {
        assertTrue(MemoryResponseMandate.transcriptHasMemoryCallThisTurn(
                transcript(PROMPT, MEMORY_CALL, MEMORY_RESULT, ANSWER)),
                "a tool_result echo is not a new prompt, and may omit is_error on success");
        assertTrue(MemoryResponseMandate.transcriptHasMemoryCallThisTurn(
                transcript(PROMPT, MEMORY_CALL, NO_MATCH_RECALL, ANSWER)), "successful no-match counts");
        assertFalse(MemoryResponseMandate.transcriptHasMemoryCallThisTurn(
                transcript(PROMPT, READ_CALL, ANSWER)));
        assertFalse(MemoryResponseMandate.transcriptHasMemoryCallThisTurn(
                transcript(PROMPT, MEMORY_CALL, MEMORY_RESULT, ANSWER, PROMPT, ANSWER)),
                "the previous turn's completed recall does not cover the next response");
        assertFalse(MemoryResponseMandate.transcriptHasMemoryCallThisTurn(
                transcript(PROMPT, MEMORY_CALL, PROMPT, MEMORY_RESULT, ANSWER)),
                "a result cannot complete a recall that started on a previous turn");
    }

    @Test
    void transcriptRejectsIncompleteMismatchedFailedAndSidechainRecalls() throws Exception {
        String sidechainCall = "{\"isSidechain\":true," + MEMORY_CALL.substring(1);
        String sidechainResult = "{\"isSidechain\":true," + MEMORY_RESULT.substring(1);
        for (List<String> entries : List.of(
                List.of(MEMORY_CALL), List.of(MEMORY_RESULT), List.of(MEMORY_RESULT, MEMORY_CALL),
                List.of(MEMORY_CALL, MEMORY_RESULT.replace("t1", "t2")), List.of(MEMORY_CALL, FAILED_RECALL),
                List.of(sidechainCall, MEMORY_RESULT), List.of(MEMORY_CALL, sidechainResult))) {
            assertFalse(MemoryResponseMandate.transcriptHasMemoryCallThisTurn(
                    transcript(PROMPT, String.join("\n", entries), ANSWER)), entries.toString());
        }
        assertTrue(MemoryResponseMandate.transcriptHasMemoryCallThisTurn(transcript(
                PROMPT, MEMORY_CALL, FAILED_RECALL, MEMORY_CALL.replace("t1", "t2"),
                NO_MATCH_RECALL.replace("t1", "t2"), ANSWER)), "a successful retry with a new ID counts");
    }

    @Test
    void transcriptRejectsSuccessfulResultsForInvalidOrNonRecallCalls() throws Exception {
        for (String call : List.of(MEMORY_CALL.replace("\"action\":\"recall\",", ""),
                MEMORY_CALL.replace("\"recall\"", "\"save\""), MEMORY_CALL.replace("\"build\"", "\" \""),
                MEMORY_CALL.replace("\"build\"", "42"), MEMORY_CALL.replace("__kompile__", "__other__"),
                MEMORY_CALL.replace("\"id\":\"t1\",", ""))) {
            assertFalse(MemoryResponseMandate.transcriptHasMemoryCallThisTurn(
                    transcript(PROMPT, call, MEMORY_RESULT, ANSWER)), call);
        }
    }

    @Test
    void stopHookHoldsTheTurnUntilRecallSucceeds() throws Exception {
        Path transcript = transcript(PROMPT, MEMORY_CALL, FAILED_RECALL, ANSWER);
        Path state = dir.resolve("state");

        Hook first = runHook(transcript, false, null, state);
        assertEquals(2, first.exit, "a failed recall does not satisfy Stop");
        assertTrue(first.stderr.contains(MemoryResponseMandate.MARKER));
        assertTrue(first.stderr.contains("correction 1/2"));
        assertTrue(first.stderr.contains("without a successful `memory` recall"));

        Hook second = runHook(transcript, true, null, state);
        assertEquals(2, second.exit);
        assertTrue(second.stderr.contains("correction 2/2"));

        Hook exhausted = runHook(transcript, true, null, state);
        assertEquals(0, exhausted.exit, "corrections are bounded; the agent is never trapped");
        assertTrue(exhausted.stderr.contains("answered without a successful `memory` recall"));

        Hook satisfied = runHook(transcript(PROMPT, MEMORY_CALL, NO_MATCH_RECALL, ANSWER), false, null, state);
        assertEquals(0, satisfied.exit);
        assertTrue(satisfied.stderr.isBlank());
    }

    @Test
    void stopHookHonoursOptOutAndExemptsSubagents() throws Exception {
        Path transcript = transcript(PROMPT, ANSWER);
        Path state = dir.resolve("state");
        assertEquals(0, runHook(transcript, false, "1", state).exit, "subagents answer their parent");

        EnforcerConfig config = new EnforcerConfig();
        config.setMemoryBeforeResponse(false);
        config.save(dir);
        assertEquals(0, runHook(transcript, false, null, state).exit);
    }

    @Test
    void stopHookFailsOpenOnAnUnreadableEvent() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = MemoryResponseHook.run(new ByteArrayInputStream("not json".getBytes(StandardCharsets.UTF_8)),
                new PrintStream(err, true, StandardCharsets.UTF_8), null, dir.resolve("state"));
        assertEquals(0, exit);
    }

    @Test
    void stopHookFailsOpenOnAMissingTranscript() {
        Hook result = runHook(dir.resolve("missing.jsonl"), false, null, dir.resolve("state"));
        assertEquals(0, result.exit);
        assertTrue(result.stderr.isBlank());
    }

    @Test
    void turnDirectiveJoinsTheMemoryEnvelopeAfterRemindersAndIsAddedOnce() {
        String bare = MemoryResponseMandate.withTurnDirective("fix the build");
        assertTrue(bare.startsWith("<memory_context>\n" + MemoryResponseMandate.TURN_DIRECTIVE_HEADER), bare);
        assertTrue(bare.endsWith("</memory_context>\n\nfix the build"), bare);
        assertEquals(bare, MemoryResponseMandate.withTurnDirective(bare), "idempotent");

        String withMemory = "<kompile_reminders>\n1. [project] r\n</kompile_reminders>\n\n"
                + "<memory_context>\n[Persistent memory]\n- fact\n</memory_context>\n\nfix the build";
        String decorated = MemoryResponseMandate.withTurnDirective(withMemory);
        assertTrue(decorated.startsWith("<kompile_reminders>"), "reminders stay first: " + decorated);
        assertTrue(decorated.contains("[Persistent memory]\n- fact\n"
                + MemoryResponseMandate.TURN_DIRECTIVE_HEADER), decorated);
        assertEquals(1, decorated.split("<memory_context>", -1).length - 1, "one envelope: " + decorated);
        assertTrue(decorated.endsWith("</memory_context>\n\nfix the build"), decorated);
    }

    @Test
    void toolGateFileBlocksNonExemptToolsAndClearsOnSuccessfulRecall() throws Exception {
        Path gateFile = dir.resolve("agy-gate.json");
        assertFalse(MemoryResponseMandate.isToolGateClosed(gateFile));
        assertEquals(null, MemoryResponseMandate.evaluateToolGateFile(gateFile.toString(), "read", "{}"));

        MemoryResponseMandate.writeToolGate(gateFile, true);
        assertTrue(MemoryResponseMandate.isToolGateClosed(gateFile));

        String refusal = MemoryResponseMandate.evaluateToolGateFile(gateFile.toString(), "read", "{\"file_path\":\"a.txt\"}");
        assertTrue(refusal != null && refusal.contains(MemoryResponseMandate.MARKER), String.valueOf(refusal));
        assertEquals(null, MemoryResponseMandate.evaluateToolGateFile(gateFile.toString(), "memory", "{\"action\":\"recall\",\"query\":\"x\"}"));
        assertEquals(null, MemoryResponseMandate.evaluateToolGateFile(gateFile.toString(), "mcp_kompile_memory", "{\"action\":\"recall\",\"query\":\"x\"}"));
        assertEquals(null, MemoryResponseMandate.evaluateToolGateFile(gateFile.toString(), "activate_tools", "{}"));
        assertEquals(null, MemoryResponseMandate.evaluateToolGateFile(gateFile.toString(), "edit_coordinator", "{\"action\":\"read_messages\"}"));

        // Saving memory or a failed recall does not open the gate.
        MemoryResponseMandate.clearToolGateFileOnRecall(gateFile.toString(), "memory", "{\"action\":\"save\",\"name\":\"x\"}", true);
        assertTrue(MemoryResponseMandate.isToolGateClosed(gateFile));
        MemoryResponseMandate.clearToolGateFileOnRecall(gateFile.toString(), "memory", "{\"action\":\"recall\",\"query\":\"x\"}", false);
        assertTrue(MemoryResponseMandate.isToolGateClosed(gateFile));

        // Successful recall immediately opens the gate file.
        MemoryResponseMandate.clearToolGateFileOnRecall(gateFile.toString(), "memory", "{\"action\":\"recall\",\"query\":\"x\"}", true);
        assertFalse(MemoryResponseMandate.isToolGateClosed(gateFile));
        assertEquals(null, MemoryResponseMandate.evaluateToolGateFile(gateFile.toString(), "read", "{\"file_path\":\"a.txt\"}"));
    }

    private record Hook(int exit, String stderr) { }

    private Hook runHook(Path transcript, boolean stopHookActive, String depth, Path state) {
        String event = "{\"session_id\":\"s-1\",\"hook_event_name\":\"Stop\",\"cwd\":"
                + quote(dir.toString()) + ",\"transcript_path\":" + quote(transcript.toString())
                + ",\"stop_hook_active\":" + stopHookActive + "}";
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = MemoryResponseHook.run(new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(err, true, StandardCharsets.UTF_8), depth, state);
        return new Hook(exit, err.toString(StandardCharsets.UTF_8));
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private Path transcript(String... lines) throws Exception {
        Path file = Files.createTempFile(dir, "transcript", ".jsonl");
        Files.write(file, List.of(lines), StandardCharsets.UTF_8);
        return file;
    }
}
