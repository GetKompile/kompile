package ai.kompile.cli.main.chat.tui;

import ai.kompile.cli.main.chat.BackgroundTaskManager;
import ai.kompile.cli.main.chat.ChatCompleter;
import ai.kompile.cli.main.chat.ChatUiSession;
import ai.kompile.cli.main.chat.ForegroundRequestProgress;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.utils.AnsiConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StatusBarTest {

    @AfterEach
    void clearActivity() {
        // Close any progress window leaked by a failing assertion above:
        // the legacy session is JVM-wide static state shared by every test here.
        ChatUiSession.current().progress().finishAll();
        ChatCompleter.setActivity(null);
    }

    @Test
    void largeMenusStayProportionalAndKeepSelectionVisible() {
        try (BackgroundProcessManager processes = new BackgroundProcessManager("status-menu-budget")) {
            StatusBar bar = new StatusBar(new BackgroundTaskManager(), processes, null, new TerminalRenderer(true));
            List<StatusBar.MenuItem> items = IntStream.range(0, 100)
                    .mapToObj(i -> new StatusBar.MenuItem("id-" + i, "PROCESS-" + i, "running", i == 99)).toList();
            bar.setMenuItems(items, "menu instructions");
            for (int height : List.of(16, 24, 40, 80)) {
                VirtualTerminal screen = new VirtualTerminal(height, 80);
                screen.feed("\033[1;1HTOP HEADER");
                screen.feed(bar.render(height, 80));
                assertTrue(screen.getRow(0).contains("TOP HEADER"), screen::screenDump);
                assertTrue(screen.screenDump().contains("PROCESS-99"), screen::screenDump);
                assertTrue(screen.screenDump().contains("more"), screen::screenDump);
                int firstFooterRow = height - StatusBar.STATUS_HEIGHT - height / 6;
                for (int row = 1; row < firstFooterRow; row++) assertTrue(screen.getRow(row).isBlank(), screen::screenDump);
            }
            VirtualTerminal singleRow = new VirtualTerminal(16, 80);
            singleRow.feed(bar.render(16, 80, 1));
            assertTrue(singleRow.getRow(15).contains("PROCESS-99"), singleRow::screenDump);
            assertFalse(singleRow.screenDump().contains("menu instructions"), singleRow::screenDump);
            VirtualTerminal zeroRows = new VirtualTerminal(16, 80);
            zeroRows.feed(bar.render(16, 80, 0));
            assertFalse(zeroRows.screenDump().contains("PROCESS-"), zeroRows::screenDump);
        }
    }

    @Test
    void leavesLastTerminalColumnUnusedToPreventAutoWrap() {
        BackgroundTaskManager tasks = new BackgroundTaskManager();
        BackgroundProcessManager processes = new BackgroundProcessManager("status-bar-width-test");
        try {
            StatusBar bar = new StatusBar(
                    tasks, processes, null, new TerminalRenderer(true));
            ChatCompleter.setActivity("Working: an intentionally very long crawl operation");

            String rendered = bar.buildStatusContent(20);
            String plain = AnsiConstants.stripAnsi(rendered);
            assertEquals(19, plain.length(), plain);
            assertEquals(19, StatusBar.safeDrawWidth(20));
            assertFalse(rendered.contains("\n"));
            assertFalse(rendered.contains("\r"));
        } finally {
            processes.close();
        }
    }

    @Test
    void rendersThinkingAndWorkingActivity() {
        BackgroundTaskManager tasks = new BackgroundTaskManager();
        BackgroundProcessManager processes = new BackgroundProcessManager("status-bar-test");
        try {
            StatusBar bar = new StatusBar(
                    tasks, processes, null, new TerminalRenderer(true));

            ChatCompleter.setActivity("Thinking");
            String thinking = AnsiConstants.stripAnsi(bar.buildStatusContent());
            assertTrue(thinking.contains("Thinking"), thinking);

            ChatCompleter.setActivity("Working: Read");
            String working = AnsiConstants.stripAnsi(bar.buildStatusContent());
            assertTrue(working.contains("Working: Read"), working);
        } finally {
            processes.close();
        }
    }

    @Test
    void showsBackgroundHintOnlyForBlockingSubagentPhase() {
        BackgroundTaskManager tasks = new BackgroundTaskManager();
        AtomicBoolean blockingSubagentInvocation = new AtomicBoolean(false);
        tasks.setBackgroundableCheck(blockingSubagentInvocation::get);
        BackgroundProcessManager processes = new BackgroundProcessManager("status-background-hint-test");
        try {
            StatusBar bar = new StatusBar(
                    tasks, processes, null, new TerminalRenderer(true));
            tasks.startTask("LLM response");
            ChatCompleter.setActivity("Thinking");

            String thinking = AnsiConstants.stripAnsi(bar.buildStatusContent(120));
            assertFalse(thinking.contains("Ctrl+B"), thinking);
            assertFalse(tasks.isCurrentTaskBackgroundable());
            assertTrue(tasks.requestBackground() == null,
                    "the manager must reject Ctrl+B during model thinking");

            blockingSubagentInvocation.set(true);
            ChatCompleter.setActivity("Working: Delegate task");
            String running = AnsiConstants.stripAnsi(bar.buildStatusContent(120));
            assertTrue(running.contains("(Ctrl+B backgrounds active subagent)"), running);
            assertEquals(running.indexOf("Ctrl+B"), running.lastIndexOf("Ctrl+B"));

            assertTrue(tasks.requestBackground() != null);
            String backgrounded = AnsiConstants.stripAnsi(bar.buildStatusContent(120));
            assertFalse(backgrounded.contains("Ctrl+B"), backgrounded);

            tasks.completeCurrentTask();
            assertFalse(tasks.isCurrentTaskBackgroundable());
        } finally {
            processes.close();
        }
    }

    @Test
    void rendersInterruptedActivityAsTerminalWithoutSpinner() {
        BackgroundProcessManager processes = new BackgroundProcessManager("status-bar-interrupted-test");
        try {
            StatusBar bar = new StatusBar(
                    new BackgroundTaskManager(), processes, null, new TerminalRenderer(true));
            ChatCompleter.markInterrupted();

            String rendered = AnsiConstants.stripAnsi(bar.buildStatusContent());
            assertTrue(rendered.contains("Interrupted by user"), rendered);
            assertTrue(ChatCompleter.isActivityTerminal());
        } finally {
            processes.close();
        }
    }

    @Test
    void retainsCompletedSubagentsForProcessManagement() {
        BackgroundTaskManager tasks = new BackgroundTaskManager();
        BackgroundProcessManager processes = new BackgroundProcessManager("status-bar-subagent-test");
        try {
            StatusBar bar = new StatusBar(
                    tasks, processes, null, new TerminalRenderer(true));

            bar.registerSubagent("agent-1", "explore", "Inspect the activity pane");
            bar.updateSubagentStatus("agent-1", "completed");
            bar.unregisterSubagent("agent-1");

            assertTrue(bar.getActiveSubagents().isEmpty());
            assertEquals(1, bar.getRecentSubagents().size());
            assertEquals("completed", bar.getRecentSubagents().get(0).getStatus());
            assertTrue(AnsiConstants.stripAnsi(bar.renderProcessPanel())
                    .contains("Recent Subagents"));
        } finally {
            processes.close();
        }
    }

    @Test
    void showsSubagentNameTaskAndThinkingStateTogether() {
        BackgroundProcessManager processes = new BackgroundProcessManager("status-bar-subagent-details-test");
        try {
            StatusBar bar = new StatusBar(
                    new BackgroundTaskManager(), processes, null, new TerminalRenderer(true));
            bar.registerSubagent("agent-details", "codex", "Inspect cancellation");
            bar.updateSubagentStatus("agent-details", "thinking");

            String rendered = AnsiConstants.stripAnsi(bar.buildStatusContent());
            assertTrue(rendered.contains("codex"), rendered);
            assertTrue(rendered.contains("Inspect cancellation"), rendered);
            assertTrue(rendered.contains("thinking"), rendered);
        } finally {
            processes.close();
        }
    }

    @Test
    void retainsRawStreamingTranscriptAndReactivatesSameConversation() {
        BackgroundProcessManager processes = new BackgroundProcessManager("status-bar-stream-test");
        try {
            StatusBar bar = new StatusBar(
                    new BackgroundTaskManager(), processes, null, new TerminalRenderer(true));
            bar.registerSubagent("agent-live", "explore", "Inspect runtime");
            bar.appendSubagentActivity("agent-live", "responding", "Assistant › ");
            bar.appendSubagentOutput("agent-live", "first ");
            bar.appendSubagentOutput("agent-live", "response");
            bar.unregisterSubagent("agent-live");

            assertEquals("Assistant › first response",
                    bar.getRecentSubagents().get(0).getTranscript());

            StatusBar.SubagentEntry resumed = bar.registerSubagent(
                    "agent-live", "explore", "Interactive follow-up");
            assertEquals(1, bar.getActiveSubagents().size());
            assertTrue(bar.getRecentSubagents().isEmpty());
            assertEquals("Assistant › first response", resumed.getTranscript());
            assertEquals("starting follow-up", resumed.getStatus());
        } finally {
            processes.close();
        }
    }

    @Test
    void legacySessionRendersProgressTailForActiveRequest() {
        BackgroundProcessManager processes = new BackgroundProcessManager("status-bar-legacy-progress-test");
        try {
            StatusBar bar = new StatusBar(
                    new BackgroundTaskManager(), processes, null, new TerminalRenderer(true));
            ChatUiSession legacy = ChatUiSession.current();
            ForegroundRequestProgress progress = legacy.progress();
            progress.setWordSupplier(() -> "Kompiling");

            progress.begin();
            progress.recordTextDelta("x".repeat(240)); // 60 est tokens
            ChatCompleter.setActivity("Thinking");

            // The working word replaces the bare "Thinking" label while active.
            String rendered = AnsiConstants.stripAnsi(bar.buildStatusContent(200));
            assertTrue(rendered.contains("Kompiling"), rendered);
            assertTrue(rendered.contains("~60"), rendered);
            assertTrue(rendered.contains("tokens"), rendered);
        } finally {
            ChatUiSession.current().progress().finishAll();
            ChatCompleter.setActivity(null);
            processes.close();
        }
    }

    @Test
    void subagentRowsShowTokensAndModelTimeFromTelemetry() {
        assertEquals("", StatusBar.subagentUsage(Map.of()));
        assertEquals("", StatusBar.subagentUsage(null));

        String usage = StatusBar.subagentUsage(Map.of(
                "input_tokens", "12340",
                "output_tokens", "800",
                "cache_read_tokens", "2000",
                "cache_creation_tokens", "500",
                "active_ms", "64000",
                "budget_pct", "45"));
        assertEquals(" · in 12.3K · out 800 · cache 2.5K · model time 1m 4s · budget 45%", usage);

        // Time alone (no usage reported yet) and malformed counts never break the row.
        assertEquals(" · model time 8s", StatusBar.subagentUsage(Map.of("active_ms", "8000")));
        assertEquals(" · in 5 · out 0", StatusBar.subagentUsage(Map.of(
                "input_tokens", "5", "output_tokens", "n/a", "active_ms", "-3")));
    }

    @Test
    void sharedProcessesFromOtherChatsDoNotSpinIdleStatusBarAtFiveFps() {
        BackgroundProcessManager processes = new BackgroundProcessManager("status-bar-shared-idle-test");
        try {
            StatusBar bar = new StatusBar(
                    new BackgroundTaskManager(), processes, null, new TerminalRenderer(true));
            assertFalse(bar.hasActiveItems());

            processes.upsertShared(
                    "shared-other-proc-1", "mvn test", "Other chat build",
                    12345L, java.time.Instant.now(),
                    BackgroundProcessManager.ProcessState.RUNNING, null, null, null, Map.of());
            assertFalse(bar.hasActiveItems(),
                    "another chat's mirrored shared process must not spin this idle chat's 200ms redraw timer");
        } finally {
            processes.close();
        }
    }
}
