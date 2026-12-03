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
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.SubagentTranscript;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A streaming agent sends its answer a token or two per event, and every emitted line ends a
 * line, so flushing each event's text gave the process log, headless output and the subagent
 * transcript one token per line. Response text now streams a line at a time.
 */
@TemporaryUserHome
class SubprocessAgentRunnerStreamingTest {

    @TempDir
    Path tempDir;

    private final List<String> output = new ArrayList<>();
    private final StringBuilder fullText = new StringBuilder();
    private final StringBuilder pending = new StringBuilder();
    private final AtomicBoolean spinnerStopped = new AtomicBoolean(true);
    private final TerminalRenderer renderer = new TerminalRenderer(false);
    private final TerminalRenderer.SpinnerHandle spinner = renderer.noOpSpinner();

    private SubprocessAgentRunner runner() {
        SubprocessAgentRunner runner = new SubprocessAgentRunner("claude", tempDir.toString(), true, true,
                "", 8123, null, renderer, new AsciiRenderer(renderer, 100));
        runner.setOutputConsumer(output::add);
        return runner;
    }

    private void stream(SubprocessAgentRunner runner, String... chunks) {
        for (String chunk : chunks) {
            runner.processEvent(new PassthroughStreamParser.TextChunk(chunk), fullText, new ArrayList<>(),
                    null, null, spinner, spinnerStopped, pending);
        }
    }

    private List<String> lines() {
        return output.stream().map(String::strip).toList();
    }

    @Test
    void tokenChunksStreamAsWholeLines() {
        SubprocessAgentRunner runner = runner();
        try {
            stream(runner, "Hel", "lo wor");
            assertFalse(runner.hasStreamedResponse());
            stream(runner, "ld\n");
            assertEquals(List.of("Hello world"), lines());
            assertTrue(runner.hasStreamedResponse());

            // A lone newline is the blank line between paragraphs, not nothing.
            stream(runner, "\n");
            assertEquals(List.of("Hello world", ""), lines());

            // An unfinished line waits for its newline, a tool call, or the turn end.
            stream(runner, "Second par", "agraph");
            assertEquals(List.of("Hello world", ""), lines());
            runner.flushPendingText(pending, spinner, spinnerStopped);
            assertEquals(List.of("Hello world", "", "Second paragraph"), lines());
            assertEquals("Hello world\n\nSecond paragraph", fullText.toString());
        } finally {
            runner.cleanup();
        }
    }

    /**
     * A vendor CLI child's process view renders its typed transcript through the main
     * chat projection; without one it fell back to the plain log ("▸ Grep …" lines).
     */
    @Test
    void parsedEventsFeedTheTypedChildTranscript() {
        SubprocessAgentRunner runner = runner();
        SubagentTranscript transcript = new SubagentTranscript();
        AtomicBoolean changed = new AtomicBoolean();
        runner.setTranscript(transcript, () -> changed.set(true));
        ChatSessionMetrics metrics = new ChatSessionMetrics("transcript-test");
        ChatHistory history = new ChatHistory("transcript-test");
        try {
            for (PassthroughStreamParser.PassthroughEvent event : List.of(
                    new PassthroughStreamParser.ThinkingChunk("weighing options"),
                    new PassthroughStreamParser.TextChunk("Looking at **the** code.\n"),
                    new PassthroughStreamParser.ToolUse("Read", "{\"file_path\":\"a.java\"}"),
                    new PassthroughStreamParser.ToolUse("Grep", "{\"pattern\":\"x\"}"),
                    // Results pair with the open call of the same name, not the newest one.
                    new PassthroughStreamParser.ToolComplete("Read", "class A {}", 0, false),
                    new PassthroughStreamParser.ToolComplete("Grep", "no matches", 1, true))) {
                runner.processEvent(event, fullText, new ArrayList<>(), metrics, history,
                        spinner, spinnerStopped, pending);
            }
            assertTrue(changed.get());
            String text = transcript.plainText();
            assertTrue(text.contains("weighing options"), text);
            assertTrue(text.contains("Looking at **the** code."), text);
            assertTrue(text.contains("[tool Read] {\"file_path\":\"a.java\"}\nclass A {}"), text);
            assertTrue(text.contains("[tool Grep failed] {\"pattern\":\"x\"}\nno matches"), text);
            assertEquals(4, transcript.blocks(renderer).size());
        } finally {
            history.close();
            runner.cleanup();
        }
    }

    @Test
    void aRunOnLineStillStreamsOnceItIsLong() {
        SubprocessAgentRunner runner = runner();
        try {
            stream(runner, "a".repeat(SubprocessAgentRunner.MAX_PENDING_PARTIAL_LINE - 1));
            assertEquals(List.of(), output);
            stream(runner, "b");
            assertFalse(output.isEmpty());
            assertEquals(0, pending.length());
        } finally {
            runner.cleanup();
        }
    }
}
