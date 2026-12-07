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

package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.config.ChatConfig;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tui.KompileTui;
import org.jline.terminal.Size;
import org.jline.terminal.impl.LineDisciplineTerminal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionLifecycleManagerTest {

    @TempDir
    Path tempDir;

    private String originalUserHome;

    @BeforeEach
    void useIsolatedHome() {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
    }

    @AfterEach
    void restoreUserHome() {
        if (originalUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalUserHome);
        }
    }

    @Test
    void restoresTranscriptThroughCallerProvidedOutputSink() throws Exception {
        String sessionId = "resume-render-test";
        ChatHistory history = new ChatHistory(sessionId);
        history.open("(local)", "coder", false);
        String longUserBody = "the prior user question " + "x".repeat(240)
                + " FULL_STANDARD_USER_TAIL";
        history.logUserMessage(longUserBody);
        history.logAssistantMessage("the prior **assistant answer** with `code`", 0, 0);
        for (int index = 2; index < 12; index++) {
            String roleContent = "complete restored turn " + index;
            if (index % 2 == 0) {
                history.logUserMessage(roleContent);
            } else {
                history.logAssistantMessage(roleContent, 0, 0);
            }
        }
        history.close();

        TerminalRenderer renderer = new TerminalRenderer(false);
        SessionLifecycleManager manager = new SessionLifecycleManager(
                null,
                sessionId,
                false,
                history,
                null,
                renderer,
                new AsciiRenderer(renderer),
                null,
                null,
                null);

        List<String> renderedLines = new ArrayList<>();
        manager.restoreSession(renderedLines::add);

        String rendered = String.join("\n", renderedLines);
        assertTrue(rendered.contains("the prior user question"));
        assertTrue(rendered.contains("FULL_STANDARD_USER_TAIL"),
                "standard resume must preserve the complete turn body");
        assertTrue(rendered.contains("the prior assistant answer"));
        assertTrue(rendered.contains("complete restored turn 2"));
        assertTrue(rendered.contains("complete restored turn 11"));
        assertTrue(rendered.contains("You:"));
        assertTrue(rendered.contains("Assistant:"));
        assertTrue(renderedLines.stream().anyMatch(line -> line.matches("You: \\[\\d{2}:\\d{2}:\\d{2}\\]")),
                "restored user turns must display their timestamp");
        assertTrue(renderedLines.stream().anyMatch(line -> line.matches("Assistant: \\[\\d{2}:\\d{2}:\\d{2}\\]")),
                "restored assistant turns must display their timestamp");
        assertTrue(!rendered.contains("> the prior user question"));
        assertTrue(!rendered.contains("< the prior **assistant answer** with `code`"));
        assertTrue(!rendered.contains("earlier turns"));
        assertTrue(rendered.contains("end of previous conversation (12 turns)"));
    }

    @Test
    void restoreSessionIntoTuiShowsLoadingThenCommitsCompleteTranscriptInSingleFrame() throws Exception {
        String sessionId = "resume-tui-batch-test";
        ChatHistory history = new ChatHistory(sessionId);
        history.open("(local)", "coder", false);
        for (int index = 0; index < 20; index++) {
            if (index % 2 == 0) {
                history.logUserMessage("user turn " + index);
            } else {
                history.logAssistantMessage("assistant **reply** " + index, 0, 0);
            }
        }
        history.close();

        ByteArrayOutputStream terminalOutput = new ByteArrayOutputStream();
        List<List<String>> renderedSnapshots = new ArrayList<>();
        TerminalRenderer renderer = new TerminalRenderer(true);
        try (LineDisciplineTerminal terminal = new LineDisciplineTerminal(
                "resume-tui-batch", "xterm", terminalOutput, StandardCharsets.UTF_8);
             BackgroundProcessManager processes = new BackgroundProcessManager("resume-tui-batch")) {
            terminal.setSize(new Size(120, 32));
            KompileTui tui = new KompileTui(new BackgroundTaskManager(), processes,
                    new MessageQueue("resume-tui-batch-" + java.util.UUID.randomUUID()), renderer) {
                @Override
                public void showTransientTranscriptStatus(String key, String text) {
                    super.showTransientTranscriptStatus(key, text);
                    renderedSnapshots.add(getVisibleContentLines());
                }

                @Override
                public void replaceMainTranscriptBlockWithLines(String key, List<String> lines) {
                    super.replaceMainTranscriptBlockWithLines(key, lines);
                    renderedSnapshots.add(getVisibleContentLines());
                }

                @Override
                public void printInScrollRegion(String text) {
                    throw new AssertionError("TUI resume must batch transcript updates instead of per-line printInScrollRegion");
                }
            };
            try {
                tui.start(terminal);
                tui.getStatusBar().stop();
                terminalOutput.reset();

                SessionLifecycleManager manager = new SessionLifecycleManager(
                        null, sessionId, false, history, null, renderer,
                        new AsciiRenderer(renderer, 120), null, null, null);
                manager.restoreSession(tui);

                assertEquals(2, renderedSnapshots.size(),
                        "expected exactly two TUI updates: Loading... followed by the complete transcript");
                String loadingFrame = AsciiRenderer.stripAnsi(String.join("\n", renderedSnapshots.get(0)));
                assertTrue(loadingFrame.contains("Loading..."), loadingFrame);
                assertFalse(loadingFrame.contains("user turn 0"), loadingFrame);

                String finalFrame = AsciiRenderer.stripAnsi(String.join("\n", renderedSnapshots.get(1)));
                assertFalse(finalFrame.contains("Loading..."), finalFrame);
                assertTrue(finalFrame.contains("assistant reply 19"), finalFrame);
                assertTrue(finalFrame.contains("end of previous conversation (20 turns)"), finalFrame);

                String rawStream = AsciiRenderer.stripAnsi(terminalOutput.toString(StandardCharsets.UTF_8));
                int loadingOffset = rawStream.indexOf("Loading...");
                int finalTurnOffset = rawStream.indexOf("assistant reply 19");
                assertTrue(loadingOffset >= 0, "Loading... must be painted to the terminal");
                assertTrue(finalTurnOffset > loadingOffset,
                        "complete transcript must be painted after Loading...");
                assertFalse(rawStream.contains("user turn 0"),
                        "earlier off-screen turns must not be streamed through the terminal viewport");
            } finally {
                tui.stop();
            }
        }
    }

    @Test
    void restoreSessionIntoTuiClearsLoadingWhenTranscriptHasNoTurns() throws Exception {
        String sessionId = "resume-tui-empty-test";
        ChatHistory history = new ChatHistory(sessionId);
        Path transcriptFile = history.getTranscriptFile();
        Files.createDirectories(transcriptFile.getParent());
        Files.writeString(transcriptFile, "──── Conversation: " + sessionId + " ────\n\n");

        ByteArrayOutputStream terminalOutput = new ByteArrayOutputStream();
        TerminalRenderer renderer = new TerminalRenderer(true);
        try (LineDisciplineTerminal terminal = new LineDisciplineTerminal(
                "resume-tui-empty", "xterm", terminalOutput, StandardCharsets.UTF_8);
             BackgroundProcessManager processes = new BackgroundProcessManager("resume-tui-empty")) {
            terminal.setSize(new Size(120, 32));
            KompileTui tui = new KompileTui(new BackgroundTaskManager(), processes,
                    new MessageQueue("resume-tui-empty-" + java.util.UUID.randomUUID()), renderer);
            try {
                tui.start(terminal);
                tui.getStatusBar().stop();

                SessionLifecycleManager manager = new SessionLifecycleManager(
                        null, sessionId, false, history, null, renderer,
                        new AsciiRenderer(renderer, 120), null, null, null);
                manager.restoreSession(tui);

                String visible = AsciiRenderer.stripAnsi(String.join("\n", tui.getVisibleContentLines()));
                assertFalse(visible.contains("Loading..."), visible);
            } finally {
                tui.stop();
            }
        }
    }

    @Test
    void restoredConversationSchedulesRestartAwarenessForOnlyTheFirstOutboundTurn()
            throws Exception {
        String sessionId = "resume-reminder-test";
        ChatHistory history = new ChatHistory(sessionId);
        history.open("(local)", "kompile", false, tempDir);
        history.logUserMessage("unfinished work");
        history.logAssistantMessage("work in progress", 0, 0);
        history.close();

        ChatConfig config = new ChatConfig(
                "custom", null, "resume-reminder-test", "http://unused.invalid");
        ChatRepl repl = new ChatRepl(
                null, null, sessionId, false, "kompile", false, config, tempDir);
        try {
            TerminalRenderer renderer = new TerminalRenderer(false);
            SessionLifecycleManager manager = new SessionLifecycleManager(
                    repl, sessionId, false, history, new ChatSessionMetrics(sessionId),
                    renderer, new AsciiRenderer(renderer), null, null, null);

            manager.restoreSession(ignored -> { });

            ReminderManager reminders = repl.getReminderManager();
            assertTrue(reminders.previewUserTurn("Continue").contains(
                    "[system] " + ReminderManager.SESSION_RESUMED_REMINDER));
            assertTrue(reminders.decorateUserTurn("Continue").contains(
                    "[system] " + ReminderManager.SESSION_RESUMED_REMINDER));
            assertEquals("Then continue", reminders.decorateUserTurn("Then continue"));
        } finally {
            field(repl, "processManager", BackgroundProcessManager.class).close();
            DirectLlmClient client = field(repl, "directClient", DirectLlmClient.class);
            if (client != null) client.close();
            ChatCompleter.setActivity(null);
        }
    }

    @Test
    void liveStatsDoNotExitRegistryAndFinalSummaryUsesRecordedProject() throws Exception {
        String sessionId = "live-stats-session";
        Path project = tempDir.resolve("explicit project").toAbsolutePath().normalize();
        Files.createDirectories(project);
        ChatHistory history = new ChatHistory(sessionId);
        history.open("(local)", "kompile", false, project);
        ChatConfig config = new ChatConfig(
                "custom", null, "stats-test", "http://unused.invalid");
        ChatRepl repl = new ChatRepl(
                null, null, sessionId, false, "kompile", false, config, project);
        try {
            TerminalRenderer renderer = new TerminalRenderer(false);
            SessionLifecycleManager manager = new SessionLifecycleManager(
                    repl, sessionId, true, history, new ChatSessionMetrics(sessionId),
                    renderer, new AsciiRenderer(renderer), null, null, null);
            manager.registerSession();

            SessionEntry registered = SessionRegistry.load().get(sessionId).orElseThrow();
            assertEquals(project.toString(), registered.getProjectDirectory());
            assertEquals("running", registered.getStatus());

            manager.printSessionSummary();
            assertEquals("running", SessionRegistry.load().get(sessionId)
                    .orElseThrow().getStatus(), "/stats must not make a live chat resumable");

            manager.printSessionSummary(false);
            assertEquals("exited", SessionRegistry.load().get(sessionId)
                    .orElseThrow().getStatus());
        } finally {
            history.close();
            field(repl, "processManager", BackgroundProcessManager.class).close();
            DirectLlmClient client = field(repl, "directClient", DirectLlmClient.class);
            if (client != null) client.close();
            ChatCompleter.setActivity(null);
        }
    }

    @Test
    void localModeSummaryNamesTheChatsAgentInsteadOfNull() throws Exception {
        String sessionId = "local-agent-summary-test";
        Path project = tempDir.resolve("agent-summary-project").toAbsolutePath().normalize();
        Files.createDirectories(project);
        ChatHistory history = new ChatHistory(sessionId);
        history.open("(local)", "kompile", false, project);
        ChatConfig config = new ChatConfig(
                "custom", null, "agent-summary-test", "http://unused.invalid");
        ChatRepl repl = new ChatRepl(
                null, null, sessionId, false, "kompile", false, config, project);
        try {
            // Simulates /role, the role wizard, or the role_manager tool activating a role:
            // the chat's local agent name changes. The summary must follow it — not the
            // separate server-mode "agentName" field, which never moves off its unrelated
            // startup value here (see R2). Before the fix, printSessionSummary always read
            // getAgentName(), so it would keep showing that stale value after this switch.
            String staleServerField = repl.getAgentName();
            repl.setLocalAgentName("marker-role");
            assertEquals(staleServerField, repl.getAgentName(),
                    "setLocalAgentName must not touch the separate server-mode field");

            TerminalRenderer renderer = new TerminalRenderer(false);
            SessionLifecycleManager manager = new SessionLifecycleManager(
                    repl, sessionId, true, history, new ChatSessionMetrics(sessionId),
                    renderer, new AsciiRenderer(renderer), null, null, null);

            String summary = printed(manager::printSessionSummary);

            assertTrue(summary.contains("Agent:     marker-role (local)"), summary);
            assertFalse(summary.contains("Agent:     null"), summary);
            assertFalse(summary.contains("Agent:     " + staleServerField + "\n"), summary);
        } finally {
            history.close();
            field(repl, "processManager", BackgroundProcessManager.class).close();
            DirectLlmClient client = field(repl, "directClient", DirectLlmClient.class);
            if (client != null) client.close();
            ChatCompleter.setActivity(null);
        }
    }

    /** What {@code action} printed to {@code System.out} while it ran. */
    private static String printed(Runnable action) {
        PrintStream original = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setOut(original);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private static <T> T field(Object target, String name, Class<T> type) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(target));
    }
}
