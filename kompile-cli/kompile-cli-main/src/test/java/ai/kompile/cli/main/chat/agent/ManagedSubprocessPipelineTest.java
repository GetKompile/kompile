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
 *  limitations under the License.
 */

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The managed subprocess pipeline — PTY wrapping, stream-json parsing, rendering, history,
 * metrics, monitors, resume and cancellation — driven by a scripted {@code claude} that prints
 * Claude Code's stream-json and exits. Runs everywhere: no agent CLI, account or network.
 * Compatibility with the real vendor CLIs stays in the opt-in {@code LiveAgentSubprocessTest}.
 */
@TemporaryUserHome
@DisabledOnOs(OS.WINDOWS)
class ManagedSubprocessPipelineTest {

    /** Stream-json helpers every scripted turn can call. */
    private static final String PRELUDE = """
            #!/usr/bin/env bash
            DIR='@DIR@'
            printf '%s\\n' "$*" >> "$DIR/argv.log"
            emit() { printf '%s\\n' "$1"; }
            say_init() { emit '{"type":"system","subtype":"init","session_id":"fake-session"}'; }
            say_text() {
              emit '{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"'"$1"'"}}}'
            }
            say_tool() {
              emit '{"type":"assistant","message":{"content":[{"type":"tool_use","id":"tool-1","name":"'"$1"'","input":{"command":"'"$2"'"}}]}}'
            }
            say_tool_result() {
              emit '{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"tool-1","content":"'"$1"'"}]}}'
            }
            say_result() {
              emit '{"type":"result","subtype":"success","is_error":false,"num_turns":1,"duration_ms":5,"result":"","usage":{"input_tokens":12,"output_tokens":7}}'
            }
            hold() {
              trap 'kill $BG 2>/dev/null; exit 130' INT TERM HUP
              sleep 20 & BG=$!
              wait $BG
            }
            """;

    @TempDir
    Path tempDir;

    private final TerminalRenderer renderer = new TerminalRenderer(false) {
        @Override
        public SpinnerHandle startGeneratingSpinner(String chainInfo) {
            return noOpSpinner();
        }
    };
    private final List<String> output = Collections.synchronizedList(new ArrayList<>());
    private final ChatSessionMetrics metrics = new ChatSessionMetrics("pipeline-test");

    private Path agent(String turn) throws Exception {
        Path script = tempDir.resolve("claude");
        Files.writeString(script, PRELUDE.replace("@DIR@", tempDir.toString()) + turn, StandardCharsets.UTF_8);
        assertTrue(script.toFile().setExecutable(true));
        return script;
    }

    private SubprocessAgentRunner runner(Path script, Consumer<String> consumer) {
        SubprocessAgentRunner runner = new SubprocessAgentRunner("claude", tempDir.toString(), true, false,
                "", 0, null, renderer, new AsciiRenderer(renderer, 200)) {
            @Override
            protected String resolveManagedBinary() {
                return script.toString();
            }
        };
        runner.setOutputConsumer(consumer);
        return runner;
    }

    private String run(SubprocessAgentRunner runner, String prompt) {
        return runner.runMessage(prompt, new ChatHistory("pipeline-" + System.nanoTime()), metrics);
    }

    private String rendered() {
        return String.join("\n", output);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aTurnStreamsToTheConsumerAndReturnsTheResponse() throws Exception {
        SubprocessAgentRunner runner = runner(agent("""
                say_init
                say_text 'Three languages:\\n'
                say_text '1. Java\\n2. Go\\n'
                say_text '3. Rust'
                say_result
                """), output::add);
        try {
            assertFalse(runner.hasActiveProcess());
            assertFalse(runner.isFirstMessageSent());
            assertNull(runner.getCurrentToolName());

            String response = run(runner, "list three languages");

            assertEquals("Three languages:\n1. Java\n2. Go\n3. Rust", response);
            assertTrue(output.stream().anyMatch(line -> line.contains("Three languages:")), rendered());
            assertTrue(output.stream().anyMatch(line -> line.contains("Rust")), rendered());
            assertTrue(runner.hasStreamedResponse());
            assertTrue(runner.isFirstMessageSent());
            assertFalse(runner.hasActiveProcess());
            assertEquals("claude", runner.getAgent());
            assertEquals("fake-session", runner.getNativeSessionId());
        } finally {
            runner.cleanup();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void theTurnIsRecordedInHistoryAndMetrics() throws Exception {
        SubprocessAgentRunner runner = runner(agent("""
                say_init
                say_text 'Done'
                say_result
                """), output::add);
        ChatHistory history = new ChatHistory("pipeline-history");
        history.open("test", "claude", false);
        try {
            runner.runMessage("record this turn", history, metrics);
        } finally {
            runner.cleanup();
            history.close();
        }

        String transcript = Files.readString(history.getTranscriptFile());
        assertTrue(transcript.contains("record this turn"), transcript);
        assertTrue(transcript.contains("Done"), transcript);
        assertEquals(1, metrics.getUserTurns());
        assertEquals(1, metrics.getAssistantTurns());
        assertEquals(12, metrics.getInputTokens());
        assertEquals(7, metrics.getOutputTokens());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void theMonitorAndActivityListenerFollowTheTurn() throws Exception {
        SubprocessAgentRunner runner = runner(agent("""
                say_init
                say_text 'MONI'
                say_text 'TORED'
                say_result
                """), output::add);
        List<String> chunks = Collections.synchronizedList(new ArrayList<>());
        List<String> activities = Collections.synchronizedList(new ArrayList<>());
        runner.setRealtimeMonitor(new SubprocessAgentRunner.RealtimeMonitor() {
            @Override
            public SubprocessAgentRunner.MonitorDecision onTextChunk(String chunk, String fullText) {
                chunks.add(chunk);
                return SubprocessAgentRunner.MonitorDecision.continueRun();
            }
        });
        runner.setActivityListener(activities::add);
        try {
            assertEquals("MONITORED", run(runner, "watch me"));
        } finally {
            runner.cleanup();
        }

        assertEquals(List.of("MONI", "TORED"), chunks);
        assertTrue(activities.stream().anyMatch(activity -> activity.startsWith("claude")), activities.toString());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void toolCallsRenderAndAreCounted() throws Exception {
        SubprocessAgentRunner runner = runner(agent("""
                say_init
                say_tool Bash 'ls'
                say_tool_result 'pom.xml'
                say_text 'Found pom.xml'
                say_result
                """), output::add);
        try {
            assertEquals("Found pom.xml", run(runner, "list the files"));
        } finally {
            runner.cleanup();
        }

        assertEquals(1, metrics.getToolCallCounts().get("Bash").get());
        assertTrue(output.stream().anyMatch(line -> line.contains("Bash")), rendered());
        assertTrue(output.stream().anyMatch(line -> line.contains("[Bash")), rendered());
        assertNull(runner.getCurrentToolName());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void extraEnvironmentReachesTheAgent() throws Exception {
        SubprocessAgentRunner runner = runner(agent("""
                say_text "env=${KOMPILE_TEST_VAR}"
                say_result
                """), output::add);
        runner.setExtraEnvironment(Map.of("KOMPILE_TEST_VAR", "test_value_123"));
        try {
            assertEquals("env=test_value_123", run(runner, "print the variable"));
        } finally {
            runner.cleanup();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aSecondTurnResumesTheSession() throws Exception {
        SubprocessAgentRunner runner = runner(agent("""
                say_init
                say_text 'turn'
                say_result
                """), output::add);
        try {
            assertEquals("turn", run(runner, "first"));
            assertEquals("turn", run(runner, "second"));
        } finally {
            runner.cleanup();
        }

        List<String> launches = Files.readAllLines(tempDir.resolve("argv.log"));
        assertEquals(2, launches.size(), launches.toString());
        assertFalse(launches.get(0).contains("--resume"), launches.get(0));
        assertTrue(launches.get(1).contains("--resume fake-session"), launches.get(1));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void cancelStopsALongTurn() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        SubprocessAgentRunner runner = runner(agent("""
                say_init
                say_text 'Started\\n'
                hold
                say_text 'never'
                """), line -> {
            output.add(line);
            if (line.contains("Started")) started.countDown();
        });
        try {
            CompletableFuture<String> turn = CompletableFuture.supplyAsync(() -> run(runner, "write an essay"));
            assertTrue(started.await(10, TimeUnit.SECONDS), rendered());
            runner.cancel();

            String response = turn.get(10, TimeUnit.SECONDS);
            assertTrue(response.contains("Started"), response);
            assertFalse(rendered().contains("never"), rendered());
            assertFalse(runner.hasActiveProcess());
        } finally {
            runner.cleanup();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void cancelDuringAToolStopsTheTurn() throws Exception {
        CountDownLatch toolStarted = new CountDownLatch(1);
        SubprocessAgentRunner runner = runner(agent("""
                say_init
                say_tool Bash 'sleep 20'
                hold
                say_text 'never'
                """), line -> {
            output.add(line);
            if (line.contains("Bash")) toolStarted.countDown();
        });
        try {
            CompletableFuture<String> turn = CompletableFuture.supplyAsync(() -> run(runner, "read every file"));
            assertTrue(toolStarted.await(10, TimeUnit.SECONDS), rendered());
            runner.cancel();

            turn.get(10, TimeUnit.SECONDS);
            assertFalse(rendered().contains("never"), rendered());
            assertEquals(1, metrics.getToolCallCounts().get("Bash").get());
        } finally {
            runner.cleanup();
        }
    }
}
