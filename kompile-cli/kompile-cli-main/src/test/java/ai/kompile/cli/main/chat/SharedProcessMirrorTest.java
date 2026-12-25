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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.ProcessCoordEntry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that processes published to shared coordination state by OTHER
 * sessions (the MCP process tool runs in its own JVM) appear in the local
 * activity panel's process manager with live output tails — and that local
 * session publishes are never mirrored twice.
 */
class SharedProcessMirrorTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path workDir;

    private CoordinationStateManager coordination;
    private BackgroundProcessManager processes;
    private SharedProcessMirror mirror;
    private Path ownerLog;
    private Path systemRoot;
    private final CopyOnWriteArrayList<String> changes = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        // The high-memory lane and named locks live under the system root, which is
        // user-wide by default: isolate it so the lane summary only sees this test.
        systemRoot = workDir.resolve("system-activity");
        coordination = new CoordinationStateManager(workDir, "local-chat", MAPPER, systemRoot);
        processes = new BackgroundProcessManager("local-chat", workDir);
        processes.addChangeListener(() -> changes.add("change"));
        mirror = new SharedProcessMirror(processes, coordination, "local-chat");
        ownerLog = workDir.resolve("owner-build.log");
    }

    private final java.util.Map<String, CoordinationStateManager> owners =
            new java.util.HashMap<>();

    @AfterEach
    void tearDown() {
        mirror.close();
        processes.close();
        owners.values().forEach(CoordinationStateManager::shutdown);
        owners.clear();
        coordination.shutdown();
    }

    @Test
    void childTelemetryRefreshesWithoutLogGrowthAndCannotOverrideOwnership() throws Exception {
        var owner = childOwner("mcp-telemetry", "local-chat");
        publish("mcp-telemetry", "proc-child", "kompile", "Child task", "RUNNING", 0);
        writeLog("unchanged output\n");
        mirror.pollOnce();
        int before = changes.size();
        owner.updateProcessState("proc-child", "RUNNING", null, null, java.util.Map.of(
                "model", "child-model", "vendor", "child-vendor", "input_tokens", "100",
                "output_tokens", "7", "stream_output_tokens", "3",
                "parentSessionId", "forged-parent", "ownerSessionId", "forged-owner"));
        mirror.pollOnce();
        var entry = sharedMirror("proc-child");
        assertEquals("child-model", entry.getMetadata().get("model"));
        assertEquals("child-vendor", entry.getMetadata().get("vendor"));
        assertEquals("3", entry.getMetadata().get("stream_output_tokens"));
        assertEquals("local-chat", entry.getMetadata().get("parentSessionId"));
        assertEquals("mcp-telemetry", entry.getMetadata().get("ownerSessionId"));
        assertTrue(changes.size() > before, "metadata-only updates must repaint an open viewer");
        owner.updateProcessState("proc-child", "COMPLETED", Instant.now(), 0);
        mirror.pollOnce();
        assertFalse(entry.isRunning());
        assertEquals("7", entry.getMetadata().get("output_tokens"), "terminal updates retain telemetry");
    }

    @Test
    void laneSummaryReportsRunningBuildsOnceAndClearsWhenTheyEnd() {
        var summaries = new CopyOnWriteArrayList<String>();
        mirror.setLaneSummaryListener(summaries::add);
        publish("mcp-stdio-9", "proc-build", "mvn -pl :kompile-cli-main package", "Maven package", "RUNNING", 0);

        mirror.pollOnce();

        assertEquals(1, summaries.size(), "a running build must reach the top-bar listener");
        String summary = summaries.get(0);
        assertTrue(summary.startsWith("build "), summary);
        assertTrue(summary.contains("codex(mvn -pl :kompile-cli-main p"), summary);
        // A pass that sees the same state must not fire again.
        mirror.pollOnce();
        assertEquals(1, summaries.size());

        owners.get("mcp-stdio-9").updateProcessState("proc-build", "COMPLETED", Instant.now(), 0);
        mirror.pollOnce();
        assertEquals(2, summaries.size(), "the summary must clear once the build ends");
        assertEquals("", summaries.get(1));
    }

    @Test
    void foreignLaunchAppearsWithLiveTailAndRefreshesOnGrowth() throws Exception {
        publish("mcp-stdio-1", "proc-001", "mvn -o test", "Maven test run", "RUNNING", 0);
        writeLog("building module 1\n");

        mirror.pollOnce();

        assertTrue(mirror.pollFailure().isEmpty(),
                "mirror poll must succeed: " + mirror.pollFailure());
        BackgroundProcessManager.ProcessEntry entry = sharedMirror("proc-001");
        assertNotNull(entry, "foreign process must be mirrored locally");
        assertTrue(entry.isRunning());
        assertEquals("mcp-stdio-1", entry.getMetadata().get("ownerSessionId"));
        assertEquals("coordination", entry.getMetadata().get("source"));
        assertTrue(entry.getMetadata().get("ownerAgent").contains("codex"),
                "owner agent should be surfaced: " + entry.getMetadata());
        assertEquals("building module 1", lastOutputLine(entry),
                "mirror must expose the owner's log content");

        int changesAfterFirst = changes.size();
        assertTrue(changesAfterFirst > 0, "first appearance must fire a change");

        writeLog("building module 1\nbuilding module 2\n");
        mirror.pollOnce();

        assertEquals("building module 2", lastOutputLine(entry),
                "live tail must follow output growth");
        assertTrue(changes.size() > changesAfterFirst,
                "output growth must fire a change so an open view repaints");
    }

    @Test
    void onlyThisChatsMcpProcessesBecomeAutomaticTranscriptCards() throws Exception {
        childOwner("mcp-mine", "local-chat");
        childOwner("mcp-claude", "other-chat");
        // Process ids collide across MCP sessions; parent identity, not id or provider,
        // determines whose output may be placed in the transcript.
        publish("mcp-mine", "proc-001", "build", "This chat's build", "RUNNING", 0);
        publish("mcp-claude", "proc-001", "claude", "Other chat's Claude task", "RUNNING", 0);
        publish("unregistered", "proc-002", "build", "Unknown parent", "RUNNING", 0);
        writeLog("live process output\n");
        mirror.pollOnce();

        assertEquals(3, mirror.mirroredIds().size(), "global process inspection is unchanged");
        var mine = processes.get("shared-mcp-mine-proc-001");
        assertNotNull(mine);
        assertEquals("local-chat", mine.getMetadata().get("parentSessionId"));
        var tasks = new BackgroundTaskManager();
        var bar = new ai.kompile.cli.main.chat.tui.StatusBar(tasks, processes, null,
                new ai.kompile.cli.main.chat.render.TerminalRenderer(true));
        var panel = new StandardChatActivityPanel(tasks, processes, bar, () -> 6);
        panel.refresh();
        assertEquals(List.of("process:shared-mcp-mine-proc-001"), panel.resultDisplayBlocks().stream()
                .map(ai.kompile.cli.main.chat.render.ChatDisplayBlock::key).toList());
        assertTrue(panel.resultDisplayBlocks().toString().contains("live process output"));
    }

    @Test
    void ownSessionPublishesAreNeverMirrored() {
        publish("local-chat", "proc-777", "local echo", "My own launch", "RUNNING", 0);

        mirror.pollOnce();

        assertTrue(processes.listAll().stream()
                        .filter(entry -> entry.getKind() == BackgroundProcessManager.ProcessKind.SHARED)
                        .noneMatch(entry -> "proc-777".equals(entry.getMetadata().get("sharedProcessId"))),
                "own-session processes must not be double-rendered as mirrors");
    }

    @Test
    void ownerTerminalStateWinsAndVanishedEntriesArePruned() throws Exception {
        publish("mcp-stdio-2", "proc-002", "long job", "Long job", "RUNNING", 0);
        writeLog("working\n");
        mirror.pollOnce();
        BackgroundProcessManager.ProcessEntry entry = sharedMirror("proc-002");
        assertNotNull(entry);
        assertTrue(entry.isRunning());

        // Kill must refuse: the owner did not launch it for this chat (no parent link).
        assertFalse(processes.kill(entry.getId()), "mirror kill must be refused");
        assertTrue(entry.isRunning());

        // A real terminal owner publication wins over the local RUNNING mirror.
        publish("mcp-stdio-2", "proc-002", "long job", "Long job", "COMPLETED", 0);
        mirror.pollOnce();
        assertEquals(BackgroundProcessManager.ProcessState.COMPLETED, entry.getState());

        // Coordination eviction removes the mirror (without touching the owner log).
        Files.deleteIfExists(processFile("mcp-stdio-2", "proc-002"));
        mirror.pollOnce();
        assertTrue(processes.listAll().stream()
                        .filter(candidate -> candidate.getKind() == BackgroundProcessManager.ProcessKind.SHARED)
                        .noneMatch(candidate -> candidate.getId().equals(entry.getId())),
                "vanished coordination entries must prune their mirrors");
        assertTrue(Files.exists(ownerLog), "pruning must never delete the owner's log");
    }

    @Test
    void missingOutputFileAndGarbagePathAreTolerated() {
        publish("mcp-stdio-3", "proc-003", "no log", "No log yet", "RUNNING", 0);
        publish("mcp-stdio-3", "proc-004", "garbage", "Bad output path", "RUNNING", 0);

        mirror.pollOnce();

        BackgroundProcessManager.ProcessEntry noLog = sharedMirror("proc-003");
        assertNotNull(noLog);
        assertTrue(noLog.isRunning(), "entry without a log is still trackable");
        BackgroundProcessManager.ProcessEntry garbage = sharedMirror("proc-004");
        assertNotNull(garbage, "unreadable output path must not abort mirroring");
    }

    @Test
    void pollAfterCloseIsANoOp() {
        mirror.pollOnce();
        mirror.close();
        mirror.pollOnce(); // after close: no-op, no exception
        assertTrue(true, "reached");
    }

    @Test
    void aMonitoredProcessLaunchedForThisChatWakesItOnceWhenItEnds() {
        List<String> woken = new CopyOnWriteArrayList<>();
        mirror.setMonitorListener((entry, monitor) ->
                woken.add(monitor.processId() + "|" + monitor.message() + "|" + entry.getState()));
        CoordinationStateManager owner = childOwner("mcp-stdio-9", "local-chat");
        publish("mcp-stdio-9", "proc-001", "mvn -o test", "Maven test run", "RUNNING", 0);
        owner.updateProcessMonitor("proc-001", true, "check the report");

        mirror.pollOnce();
        assertTrue(woken.isEmpty(), "a running process wakes nobody: " + woken);

        owner.updateProcessState("proc-001", "COMPLETED", Instant.now(), 0);
        mirror.pollOnce();
        mirror.pollOnce();

        // The owner's id is the one the agent's process tool knows.
        assertEquals(List.of("proc-001|check the report|COMPLETED"), woken);
    }

    @Test
    void aProcessThatEndedWhileTheChatWasDownWakesTheNextChatOnTheSession() {
        Path store = workDir.resolve(".kompile/coordination/awaited/local-chat.json");
        CoordinationStateManager owner = childOwner("mcp-stdio-9", "local-chat");
        publish("mcp-stdio-9", "proc-001", "mvn -o test", "Maven test run", "RUNNING", 0);
        owner.updateProcessMonitor("proc-001", true, "check the report");
        mirror.keepAwaitedWakes();
        mirror.pollOnce();
        assertTrue(Files.isRegularFile(store), "what the chat is waiting on is on record");

        // The chat goes down, and the build finishes before the next chat is up.
        mirror.close();
        owner.updateProcessState("proc-001", "COMPLETED", Instant.now(), 0);

        List<String> woken = new CopyOnWriteArrayList<>();
        SharedProcessMirror next = new SharedProcessMirror(processes, coordination, "local-chat");
        try {
            next.keepAwaitedWakes();
            next.setMonitorListener((entry, monitor) ->
                    woken.add(monitor.processId() + "|" + monitor.message() + "|" + entry.getState()));
            next.pollOnce();
            next.pollOnce();

            assertEquals(List.of("proc-001|check the report|COMPLETED"), woken);
            assertFalse(Files.exists(store), "a delivered wake is no longer awaited");
        } finally {
            next.close();
        }
    }

    @Test
    void anAwaitedProcessWhoseOwnerIsGoneStillWakesTheChat() {
        List<String> woken = new CopyOnWriteArrayList<>();
        mirror.keepAwaitedWakes();
        mirror.setMonitorListener((entry, monitor) -> woken.add(monitor.processId() + "|"
                + monitor.message() + "|" + entry.getState() + "|" + entry.getExitCode()));
        CoordinationStateManager owner = childOwner("mcp-stdio-9", "local-chat");
        publish("mcp-stdio-9", "proc-001", "mvn -o test", "Maven test run", "RUNNING", 0);
        owner.updateProcessMonitor("proc-001", true, "check the report");
        mirror.pollOnce();

        // The tool host that launched it dies; its coordination entries go with it.
        owners.remove("mcp-stdio-9").shutdown();
        mirror.pollOnce();
        mirror.pollOnce();
        assertTrue(woken.isEmpty(), "a record missing for a moment is not yet a lost process: " + woken);

        mirror.pollOnce();
        assertEquals(List.of("proc-001|check the report|KILLED|null"), woken,
                "the agent is told, with no exit code invented");
        mirror.pollOnce();
        assertEquals(1, woken.size(), "once");
        assertFalse(Files.exists(workDir.resolve(".kompile/coordination/awaited/local-chat.json")));
    }

    @Test
    void aWakeTheChatRefusesStaysAwaitedAndIsOfferedAgain() {
        Path store = workDir.resolve(".kompile/coordination/awaited/local-chat.json");
        AtomicBoolean accepting = new AtomicBoolean(false);
        List<String> woken = new CopyOnWriteArrayList<>();
        mirror.keepAwaitedWakes();
        mirror.setMonitorListener((entry, monitor) -> {
            if (!accepting.get()) throw new IllegalStateException("the chat is stopping");
            woken.add(monitor.processId());
        });
        CoordinationStateManager owner = childOwner("mcp-stdio-9", "local-chat");
        publish("mcp-stdio-9", "proc-001", "mvn -o test", "Maven test run", "RUNNING", 0);
        owner.updateProcessMonitor("proc-001", true, null);
        mirror.pollOnce();

        owner.updateProcessState("proc-001", "COMPLETED", Instant.now(), 0);
        mirror.pollOnce();
        assertTrue(woken.isEmpty());
        assertTrue(Files.isRegularFile(store), "a refused wake is still owed, to this chat or the next");

        accepting.set(true);
        mirror.pollOnce();
        assertEquals(List.of("proc-001"), woken);
        mirror.pollOnce();
        assertEquals(1, woken.size(), "once taken it is not offered again");
        assertFalse(Files.exists(store));
    }

    @Test
    void onlyTheParentChatWakesAndOnlyForAMonitoredProcessThatEndsWhileItWatches() {
        List<String> woken = new CopyOnWriteArrayList<>();
        mirror.setMonitorListener((entry, monitor) -> woken.add(monitor.processId()));
        CoordinationStateManager mine = childOwner("mcp-mine", "local-chat");
        CoordinationStateManager other = childOwner("mcp-other", "other-chat");
        publish("mcp-mine", "proc-old", "old", "Ended before the chat started", "COMPLETED", 0);
        mine.updateProcessMonitor("proc-old", true, null);
        publish("mcp-other", "proc-other", "other", "Another chat's build", "RUNNING", 0);
        other.updateProcessMonitor("proc-other", true, null);
        publish("mcp-mine", "proc-quiet", "quiet", "Never monitored", "RUNNING", 0);
        publish("mcp-mine", "proc-cancelled", "cancelled", "Monitor cancelled", "RUNNING", 0);
        mine.updateProcessMonitor("proc-cancelled", true, null);

        mirror.pollOnce();
        mine.updateProcessMonitor("proc-cancelled", false, null);
        other.updateProcessState("proc-other", "COMPLETED", Instant.now(), 0);
        mine.updateProcessState("proc-quiet", "FAILED", Instant.now(), 1);
        mine.updateProcessState("proc-cancelled", "COMPLETED", Instant.now(), 0);
        mirror.pollOnce();
        assertTrue(woken.isEmpty(), "woken: " + woken);

        // First seen after the chat started, already over, monitor flag landing last.
        publish("mcp-mine", "proc-fast", "true", "Fast exit", "COMPLETED", 0);
        mirror.pollOnce();
        mine.updateProcessMonitor("proc-fast", true, null);
        mirror.pollOnce();
        assertEquals(List.of("proc-fast"), woken);
    }

    @Test
    void owesAWakeWhileAMonitoredProcessLaunchedForThisChatRunsUntilTheWakeGoesOut() {
        List<Boolean> owedAtDelivery = new CopyOnWriteArrayList<>();
        mirror.setMonitorListener((entry, monitor) -> owedAtDelivery.add(mirror.owesWake()));
        CoordinationStateManager mine = childOwner("mcp-mine", "local-chat");
        CoordinationStateManager other = childOwner("mcp-other", "other-chat");
        publish("mcp-other", "proc-other", "other", "Another chat's build", "RUNNING", 0);
        other.updateProcessMonitor("proc-other", true, null);
        publish("mcp-mine", "proc-quiet", "quiet", "Never monitored", "RUNNING", 0);
        mirror.pollOnce();
        assertFalse(mirror.owesWake(), "another chat's process and an unmonitored one owe this chat nothing");

        publish("mcp-mine", "proc-build", "mvn -o verify", "Verify", "RUNNING", 0);
        mine.updateProcessMonitor("proc-build", true, "check the report");
        mirror.pollOnce();
        assertTrue(mirror.owesWake());

        mine.updateProcessState("proc-build", "COMPLETED", Instant.now(), 0);
        mirror.pollOnce();
        // Delivered while still owed: a host always sees either the debt or the wake-up.
        assertEquals(List.of(true), owedAtDelivery);
        assertFalse(mirror.owesWake());

        publish("mcp-mine", "proc-next", "mvn -o test", "Next", "RUNNING", 0);
        mine.updateProcessMonitor("proc-next", true, null);
        mirror.pollOnce();
        assertTrue(mirror.owesWake());
        mirror.close();
        assertFalse(mirror.owesWake(), "a closed mirror wakes nobody");
    }

    @Test
    void aRequestedPassWaitsForThePassUnderWayAndReadsTheStateAsItStandsThen() throws Exception {
        CountDownLatch delivering = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        mirror.setMonitorListener((entry, monitor) -> {
            delivering.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        CoordinationStateManager mine = childOwner("mcp-mine", "local-chat");
        publish("mcp-mine", "proc-first", "true", "First", "RUNNING", 0);
        mine.updateProcessMonitor("proc-first", true, null);
        mirror.pollOnce();
        mine.updateProcessState("proc-first", "COMPLETED", Instant.now(), 0);
        CompletableFuture<Void> underWay = CompletableFuture.runAsync(mirror::pollOnce);
        assertTrue(delivering.await(5, TimeUnit.SECONDS));

        // Launched after the pass under way read coordination state.
        publish("mcp-mine", "proc-second", "mvn -o verify", "Second", "RUNNING", 0);
        mine.updateProcessMonitor("proc-second", true, null);
        Thread requested = new Thread(mirror::pollOnce, "requested-pass");
        requested.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (requested.getState() != Thread.State.BLOCKED && requested.isAlive() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(Thread.State.BLOCKED, requested.getState(), "it returned without reading");

        release.countDown();
        underWay.get(5, TimeUnit.SECONDS);
        requested.join(5_000);
        assertTrue(mirror.owesWake(), "the requested pass read the process launched after the first began");
    }

    @Test
    void listsTheJobsRunningOnThisChatsBehalfMonitoredOrNot() {
        CoordinationStateManager mine = childOwner("mcp-mine", "local-chat");
        childOwner("mcp-other", "other-chat");
        publish("mcp-mine", "proc-build", "mvn -o verify", "Verify", "RUNNING", 0);
        mine.updateProcessMonitor("proc-build", true, null);
        publish("mcp-mine", "proc-quiet", "sleep 600", "", "RUNNING", 0);
        publish("mcp-mine", "proc-done", "true", "Finished", "COMPLETED", 0);
        publish("mcp-other", "proc-other", "other", "Another chat's build", "RUNNING", 0);
        publish("mcp-loose", "proc-loose", "loose", "No parent session", "RUNNING", 0);

        mirror.pollOnce();
        // An empty description falls back to the command.
        assertEquals(List.of("proc-build|Verify", "proc-quiet|sleep 600"), sessionJobs());

        mine.updateProcessState("proc-build", "COMPLETED", Instant.now(), 0);
        mirror.pollOnce();
        assertEquals(List.of("proc-quiet|sleep 600"), sessionJobs());

        mirror.close();
        assertTrue(mirror.runningForSession().isEmpty(), "a closed mirror reports none");
    }

    @Test
    void aPassWithoutACoordinationSnapshotSaysSo() {
        CoordinationStateManager unavailable = new CoordinationStateManager(workDir, "blind-chat", MAPPER) {
            @Override
            public List<ProcessCoordEntry> snapshotProcesses() {
                return null;
            }
        };
        SharedProcessMirror blind = new SharedProcessMirror(processes, unavailable, "blind-chat");
        try {
            blind.pollOnce();

            // A host reading the jobs must learn they could not be read, not see none.
            assertEquals("coordination snapshot unavailable", blind.pollFailure());
            assertTrue(blind.runningForSession().isEmpty());
        } finally {
            blind.close();
            unavailable.shutdown();
        }
    }

    @Test
    void anExplicitMonitorOnAnotherSessionsProcessWakesThisChatWhenItEnds() {
        List<String> woken = new CopyOnWriteArrayList<>();
        mirror.setMonitorListener((entry, monitor) ->
                woken.add(monitor.processId() + "|" + monitor.message() + "|" + entry.getState()));
        childOwner("mcp-stdio-10", "other-chat");
        publish("mcp-stdio-10", "proc-777", "mvn -o verify", "Another session's build", "RUNNING", 0);

        mirror.pollOnce();
        var mirrored = sharedMirror("proc-777");
        assertNotNull(mirrored);
        // The agent monitors the mirrored row like a local process.
        assertNotNull(processes.monitor(mirrored.getId(), "check the report"));
        assertTrue(woken.isEmpty(), "running process wakes nobody: " + woken);

        owners.get("mcp-stdio-10").updateProcessState("proc-777", "COMPLETED", Instant.now(), 0);
        mirror.pollOnce();
        mirror.pollOnce();

        // The wake carries the owner's id, which the agent's process tool knows.
        assertEquals(List.of("proc-777|check the report|COMPLETED"), woken);
        assertNull(processes.getMonitor(mirrored.getId()), "one-shot monitor must be consumed");
    }

    @Test
    void aMonitorCanBeAttachedBeforeTheFirstMirrorPassProjectsTheRow() {
        List<String> woken = new CopyOnWriteArrayList<>();
        mirror.setMonitorListener((entry, monitor) ->
                woken.add(monitor.processId() + "|" + entry.getState()));
        childOwner("mcp-stdio-11", "other-chat");
        publish("mcp-stdio-11", "proc-888", "mvn -o test", "Slow build", "RUNNING", 0);

        // The coordination id is projected under the same key the next pass uses.
        var projected = SharedProcessMirror.projectShared(processes,
                coordination.queryProcesses().stream()
                        .filter(entry -> "proc-888".equals(entry.getProcessId()))
                        .findFirst().orElseThrow());
        assertNotNull(projected);
        assertTrue(projected.isRunning());
        assertNotNull(processes.monitor(projected.getId(), "wake me"));

        mirror.pollOnce();
        assertTrue(mirror.owesWake(), "the pass must keep the projected row and its monitor");

        owners.get("mcp-stdio-11").updateProcessState("proc-888", "COMPLETED", Instant.now(), 0);
        mirror.pollOnce();
        assertEquals(List.of("proc-888|COMPLETED"), woken);
        assertFalse(mirror.owesWake());
    }

    @Test
    void aHeldMonitorStillWakesWhenTheOwnerSessionVanishes() {
        List<String> woken = new CopyOnWriteArrayList<>();
        mirror.setMonitorListener((entry, monitor) ->
                woken.add(monitor.processId() + "|" + entry.getState()));
        childOwner("mcp-doomed", "other-chat");
        publish("mcp-doomed", "proc-doomed", "mvn -o verify", "Doomed build", "RUNNING", 0);
        mirror.pollOnce();
        var mirrored = sharedMirror("proc-doomed");
        assertNotNull(mirrored);
        assertNotNull(processes.monitor(mirrored.getId(), "still watching"));

        // The owner session dies and its coordination entry is evicted.
        try {
            Files.deleteIfExists(processFile("mcp-doomed", "proc-doomed"));
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
        mirror.pollOnce();

        assertEquals(List.of("proc-doomed|KILLED"), woken);
        assertNull(processes.get(mirrored.getId()), "the lost mirror is pruned");
        assertNull(processes.getMonitor(mirrored.getId()), "the monitor is consumed");
    }

    @Test
    void anExplicitMonitorSuppressesTheOwnerPublicationWakeForTheSameExit() {
        List<String> woken = new CopyOnWriteArrayList<>();
        mirror.setMonitorListener((entry, monitor) ->
                woken.add(monitor.processId() + "|" + monitor.message()));
        var owner = childOwner("mcp-stdio-12", "local-chat");
        publish("mcp-stdio-12", "proc-999", "build", "Build for this chat", "RUNNING", 0);
        owner.updateProcessMonitor("proc-999", true, "owner message");
        mirror.pollOnce();
        var mirrored = sharedMirror("proc-999");
        assertNotNull(processes.monitor(mirrored.getId(), "agent message"));

        owner.updateProcessState("proc-999", "COMPLETED", Instant.now(), 0);
        mirror.pollOnce();
        assertEquals(List.of("proc-999|agent message"), woken);
    }

    private List<String> sessionJobs() {
        return mirror.runningForSession().stream()
                .map(job -> job.processId() + "|" + job.label())
                .sorted()
                .toList();
    }

    @Test
    void deleteOnWorkTheChatsMcpServerRunsAsksTheOwnerToStopIt() throws Exception {
        var owner = childOwner("mcp-own", "local-chat");
        List<String> stoppedIds = new CopyOnWriteArrayList<>();
        owner.setProcessCancelHandler(id -> stoppedIds.add(id));
        publish("mcp-own", "proc-sub", "claude", "Subagent: review", "RUNNING", 0);
        publish("mcp-foreign", "proc-other", "mvn test", "Another chat's build", "RUNNING", 0);
        writeLog("working\n");
        mirror.pollOnce();

        var own = sharedMirror("proc-sub");
        var foreign = sharedMirror("proc-other");
        assertNotNull(own);
        assertNotNull(foreign);
        assertTrue(own.isKillable(), "work this chat's MCP server runs must be Delete-targetable");
        assertFalse(foreign.isKillable(), "another chat's work stays inspect-only");
        assertFalse(processes.kill(foreign.getId()));

        assertTrue(processes.kill(own.getId()), "Delete must reach the owning MCP server");
        assertTrue(own.isRunning(), "the mirror follows the owner's published state, not a local guess");
        assertTrue(awaitCondition(() -> stoppedIds.contains("proc-sub")),
                "the owner never drained the stop request");
        assertEquals(List.of("proc-sub"), stoppedIds);

        owner.updateProcessState("proc-sub", "KILLED", Instant.now(), -1);
        mirror.pollOnce();
        assertFalse(own.isRunning());
        assertFalse(own.isKillable());
    }

    @Test
    void pollCoalescesMultipleSharedProcessUpdatesIntoOneChangeNotification() {
        java.util.concurrent.atomic.AtomicInteger notifications = new java.util.concurrent.atomic.AtomicInteger();
        processes.addChangeListener(notifications::incrementAndGet);
        publish("mcp-batch", "proc-1", "cmd1", "Build 1", "RUNNING", 0);
        publish("mcp-batch", "proc-2", "cmd2", "Build 2", "RUNNING", 0);
        publish("mcp-batch", "proc-3", "cmd3", "Build 3", "RUNNING", 0);

        mirror.pollOnce();
        assertEquals(1, notifications.get(),
                "a single poll adding three shared processes must fire changeListeners once");

        // Second poll with no changes must fire zero notifications.
        mirror.pollOnce();
        assertEquals(1, notifications.get(),
                "unchanged poll pass must not trigger redundant redraw notifications");
    }

    @Test
    void ownerHonorsStopRequestsOnlyFromItsParentChat() throws Exception {
        var owner = childOwner("mcp-guarded", "local-chat");
        List<String> stoppedIds = new CopyOnWriteArrayList<>();
        owner.setProcessCancelHandler(id -> stoppedIds.add(id));

        assertTrue(coordination.requestProcessCancel("mcp-guarded", "proc-a", "intruder-chat"));
        assertTrue(coordination.requestProcessCancel("mcp-guarded", "proc-b", "local-chat"));

        assertTrue(awaitCondition(() -> stoppedIds.contains("proc-b")),
                "the parent chat's request was never honored");
        Path inbox = workDir.resolve(".kompile/coordination/cancel-requests/mcp-guarded");
        assertTrue(awaitCondition(() -> !Files.exists(inbox.resolve("proc-a.json"))),
                "a refused request must still be consumed");
        assertEquals(List.of("proc-b"), stoppedIds);
    }

    private static boolean awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(25);
        }
        return condition.getAsBoolean();
    }

    private BackgroundProcessManager.ProcessEntry sharedMirror(String sharedProcessId) {
        return processes.listAll().stream()
                .filter(entry -> entry.getKind() == BackgroundProcessManager.ProcessKind.SHARED)
                .filter(entry -> sharedProcessId.equals(entry.getMetadata().get("sharedProcessId")))
                .findFirst()
                .orElse(null);
    }

    private String lastOutputLine(BackgroundProcessManager.ProcessEntry entry) {
        String output = processes.readOutput(entry.getId(), 1);
        if (output == null || output.isBlank()) return "";
        return output.substring(output.lastIndexOf('\n') + 1).strip();
    }

    private void publish(String ownerSession, String processId, String command,
                         String description, String state, int exitCode) {
        // The owner coordinator must STAY ALIVE: shutdown() deletes every
        // sessionId-*.proc.json entry, which mirrors real sessions (they publish
        // and then keep running).
        CoordinationStateManager owner = owners.computeIfAbsent(ownerSession,
                session -> new CoordinationStateManager(workDir, session, MAPPER, systemRoot));
        owner.publishProcess(processId, command, description,
                0L, state, outputFileFor(processId).toString(), "codex");
        if (!"RUNNING".equals(state)) {
            owner.updateProcessState(processId, state, Instant.now(), exitCode);
        }
    }

    /** An owner registered as a child of {@code parentSession}, as a chat's MCP server is. */
    private CoordinationStateManager childOwner(String ownerSession, String parentSession) {
        CoordinationStateManager owner = owners.computeIfAbsent(ownerSession,
                session -> new CoordinationStateManager(workDir, session, MAPPER, systemRoot));
        owner.registerAgent("MCP stdio tool session", parentSession, "claude", 1, 0L, null, null);
        return owner;
    }

    private Path outputFileFor(String processId) {
        // Deterministic per-process paths: proc-004 gets a nonexistent path on
        // purpose (constructible as a Path, but never a regular file).
        return "proc-004".equals(processId)
                ? workDir.resolve("missing-dir/never-created.log").toAbsolutePath()
                : ownerLog;
    }

    private void writeLog(String content) throws Exception {
        Files.write(ownerLog, content.getBytes(StandardCharsets.UTF_8));
    }

    private Path processFile(String ownerSession, String processId) {
        return workDir.resolve(".kompile/coordination/processes")
                .resolve(ownerSession + "-" + processId + ".proc.json");
    }
}
