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

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationMessage;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessNotifyToolTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path tempDir;

    private CoordinationStateManager coordinator;
    private BackgroundProcessManager processes;
    private ProcessNotificationHub hub;
    private ProcessNotifyTool tool;
    private ToolContext context;

    @BeforeEach
    void setUp() {
        coordinator = new CoordinationStateManager(tempDir, "notify-owner", OM, tempDir.resolve("system-coordination"));
        coordinator.registerAgent("process notify test", null, "codex", 0,
                ProcessHandle.current().pid(), "tool-transcript", null);
        processes = new BackgroundProcessManager("notify-owner", tempDir);
        hub = new ProcessNotificationHub(processes, coordinator);
        tool = new ProcessNotifyTool(hub);
        context = new ToolContext("agent-a", null, null, tempDir, null);
    }

    @AfterEach
    void tearDown() {
        hub.close();
        processes.close();
        coordinator.shutdown();
    }

    private ObjectNode params(String action) {
        return OM.createObjectNode().put("action", action);
    }

    @Test
    void subscribeDeliversOneNotificationOnExitAndConsumesSubscription() throws Exception {
        CountDownLatch delivered = new CountDownLatch(1);
        AtomicReference<ProcessNotificationHub.ProcessNotification> notice = new AtomicReference<>();
        hub.setNotifier(notification -> {
            notice.set(notification);
            delivered.countDown();
        });

        // The process runs until the test lets it go. A fixed "sleep 2" lost the race whenever the
        // launch's own bookkeeping stalled on a slow disk, and the subscribe then found it finished.
        Path gate = tempDir.resolve("build-may-finish");
        BackgroundProcessManager.ProcessEntry entry = processes.launch(
                "until [ -e '" + gate + "' ]; do sleep 0.05; done", "notify build",
                Path.of(System.getProperty("user.dir")));
        ToolResult subscribed = tool.execute(params("subscribe")
                .put("process_id", entry.getId()).put("message", "check the build log"), context);

        assertFalse(subscribed.isError(), subscribed.getOutput());
        assertTrue(subscribed.getOutput().contains("Subscribed to process"), subscribed.getOutput());
        assertTrue(subscribed.getOutput().contains("check the build log"), subscribed.getOutput());
        assertEquals(1, hub.list("agent-a").size());

        java.nio.file.Files.createFile(gate);
        assertTrue(delivered.await(10, TimeUnit.SECONDS), "notification should arrive on exit");
        assertEquals(entry.getId(), notice.get().processId());
        assertEquals("COMPLETED", notice.get().state());
        assertEquals(Integer.valueOf(0), notice.get().exitCode());
        assertEquals("check the build log", notice.get().message());
        assertTrue(hub.isEmpty(), "subscription is consumed by its delivery");
    }

    @Test
    void subscribeToAlreadyTerminalProcessReportsStateWithoutSubscribing() throws Exception {
        BackgroundProcessManager.ProcessEntry entry = processes.launch("true", "finished build",
                Path.of(System.getProperty("user.dir")));
        long deadline = System.currentTimeMillis() + 5_000;
        while (entry.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(entry.isRunning(), "process should have exited");

        CountDownLatch delivered = new CountDownLatch(1);
        hub.setNotifier(notification -> delivered.countDown());

        ToolResult result = tool.execute(params("subscribe").put("process_id", entry.getId()), context);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("already"), result.getOutput());
        assertTrue(result.getOutput().contains("COMPLETED"), result.getOutput());
        assertTrue(hub.isEmpty(), "a terminal process is reported, not subscribed");
        assertFalse(delivered.await(200, TimeUnit.MILLISECONDS), "no late notification");
    }

    @Test
    void subscribeToUnknownProcessFails() throws Exception {
        ToolResult result = tool.execute(params("subscribe").put("process_id", "proc-999"), context);

        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("No local or shared pool process matches"),
                result.getOutput());
    }

    @Test
    void unsubscribeCancelsSubscriptionAndDisarmsItsMonitor() throws Exception {
        BackgroundProcessManager.ProcessEntry entry = processes.launch("sleep 10", "long build",
                Path.of(System.getProperty("user.dir")));
        tool.execute(params("subscribe").put("process_id", entry.getId()).put("message", "wake me"), context);
        assertEquals("wake me", processes.getMonitor(entry.getId()).message());

        ToolResult cancelled = tool.execute(params("unsubscribe").put("process_id", entry.getId()), context);
        assertFalse(cancelled.isError(), cancelled.getOutput());
        assertTrue(hub.isEmpty());
        assertNull(processes.getMonitor(entry.getId()), "the hub-armed monitor is disarmed");

        CountDownLatch delivered = new CountDownLatch(1);
        hub.setNotifier(notification -> delivered.countDown());
        assertTrue(processes.kill(entry.getId()));
        assertFalse(delivered.await(500, TimeUnit.MILLISECONDS), "no notification after unsubscribe");
    }

    @Test
    void unsubscribeWithoutSubscriptionFails() throws Exception {
        ToolResult result = tool.execute(params("unsubscribe").put("process_id", "proc-001"), context);

        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("No active subscription"), result.getOutput());
    }

    @Test
    void listShowsOnlyTheCallerSubscriptions() throws Exception {
        BackgroundProcessManager.ProcessEntry entry = processes.launch("sleep 10", "watched build",
                Path.of(System.getProperty("user.dir")));
        tool.execute(params("subscribe").put("process_id", entry.getId()).put("message", "mine"), context);

        ToolResult other = tool.execute(params("subscribe").put("process_id", entry.getId()),
                new ToolContext("agent-b", null, null, tempDir, null));
        assertFalse(other.isError(), other.getOutput());
        assertEquals(2, hub.list("agent-a").size() + hub.list("agent-b").size());
        assertEquals(1, hub.list("agent-a").size());
        ToolResult listed = tool.execute(params("list"), context);
        assertFalse(listed.isError(), listed.getOutput());
        assertTrue(listed.getOutput().contains("mine"), listed.getOutput());

        processes.kill(entry.getId());
    }

    @Test
    void resubscribeReplacesInsteadOfDuplicating() throws Exception {
        BackgroundProcessManager.ProcessEntry entry = processes.launch("sleep 10", "watched build",
                Path.of(System.getProperty("user.dir")));
        tool.execute(params("subscribe").put("process_id", entry.getId()).put("message", "first"), context);
        ToolResult again = tool.execute(params("subscribe").put("process_id", entry.getId())
                .put("message", "second"), context);

        assertFalse(again.isError(), again.getOutput());
        assertEquals(1, hub.list("agent-a").size());
        assertEquals("second", processes.getMonitor(entry.getId()).message());
        processes.kill(entry.getId());
    }

    @Test
    void processToolNotifyActionsDelegateToHub() throws Exception {
        ProcessManagementTool processTool = new ProcessManagementTool(processes, coordinator, hub);
        BackgroundProcessManager.ProcessEntry entry = processes.launch("sleep 10", "watched build",
                Path.of(System.getProperty("user.dir")));

        ToolResult subscribed = processTool.execute(params("notify")
                .put("process_id", entry.getId()).put("message", "via process tool"), context);
        assertFalse(subscribed.isError(), subscribed.getOutput());
        assertEquals(1, hub.list("agent-a").size());

        ToolResult listed = processTool.execute(params("notifications"), context);
        assertFalse(listed.isError(), listed.getOutput());
        assertTrue(listed.getOutput().contains(entry.getId()), listed.getOutput());
        assertTrue(listed.getOutput().contains("via process tool"), listed.getOutput());

        ToolResult cancelled = processTool.execute(params("unnotify").put("process_id", entry.getId()), context);
        assertFalse(cancelled.isError(), cancelled.getOutput());
        assertTrue(hub.isEmpty());

        ProcessManagementTool withoutHub = new ProcessManagementTool(processes, coordinator);
        ToolResult refused = withoutHub.execute(params("notify").put("process_id", entry.getId()), context);
        assertTrue(refused.isError());
        assertTrue(refused.getOutput().contains("not available"), refused.getOutput());
        processes.kill(entry.getId());
    }

    @Test
    void anotherSessionsProcessWakesTheSubscribersChat() throws Exception {
        // The subscriber is a tool host. Its model is reached only through the chat it serves:
        // the MCP log push below is never shown to a model.
        Path systemRoot = tempDir.resolve("system-coordination");
        CoordinationStateManager chat = new CoordinationStateManager(tempDir, "notify-chat", OM, systemRoot);
        CoordinationStateManager host = new CoordinationStateManager(tempDir, "mcp-stdio-notify", OM, systemRoot);
        BackgroundProcessManager hostProcesses = new BackgroundProcessManager("mcp-stdio-notify", tempDir);
        ProcessNotificationHub hostHub = new ProcessNotificationHub(hostProcesses, host);
        try {
            long pid = ProcessHandle.current().pid();
            chat.registerAgent("chat", null, "claude", 0, pid);
            chat.advertiseWakeBridge(true);
            host.registerAgent("tool host", "notify-chat", "claude", 0, pid, "notify-chat", null);
            hostHub.setNotifier(notification -> { });
            // Another session (notify-owner) publishes a build, and later its exit.
            coordinator.publishProcess("owner-build", "mvn install", "owner build", pid, "RUNNING",
                    null, "owner-session", null, "command", java.time.Instant.now(), null, null);

            ToolResult subscribed = new ProcessNotifyTool(hostHub).execute(params("subscribe")
                    .put("process_id", coordinator.getSessionId() + "/owner-build")
                    .put("message", "rebase onto the new jar"), context);
            assertFalse(subscribed.isError(), subscribed.getOutput());
            assertTrue(subscribed.getOutput().contains("A notification arrives when it ends"),
                    subscribed.getOutput());
            assertTrue(chat.readMessages(20).isEmpty());

            coordinator.updateProcessState("owner-build", "COMPLETED", java.time.Instant.now(), 0);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (chat.readMessages(20).isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            List<CoordinationMessage> mail = chat.readMessages(20);
            assertEquals(1, mail.size(), "the subscriber's chat must receive exactly one wake");
            assertEquals("wake.process", mail.get(0).getKind());
            String wake = mail.get(0).getMessage();
            assertTrue(wake.startsWith("[System process completion]"), wake);
            assertTrue(wake.contains("owner-build"), wake);
            assertTrue(wake.contains("completed"), wake);
            assertTrue(wake.contains("rebase onto the new jar"), wake);
            assertTrue(hostHub.isEmpty(), "the subscription is consumed by its delivery");
        } finally {
            hostHub.close();
            hostProcesses.close();
            host.shutdown();
            chat.shutdown();
        }
    }

    @Test
    void aRestartedHostTakesUpItsAgentsSharedSubscriptions() throws Exception {
        Path systemRoot = tempDir.resolve("system-coordination");
        CoordinationStateManager chat = new CoordinationStateManager(tempDir, "restart-chat", OM, systemRoot);
        CoordinationStateManager first = new CoordinationStateManager(tempDir, "mcp-stdio-first", OM, systemRoot);
        CoordinationStateManager second = new CoordinationStateManager(tempDir, "mcp-stdio-second", OM, systemRoot);
        BackgroundProcessManager firstProcesses = new BackgroundProcessManager("mcp-stdio-first", tempDir);
        BackgroundProcessManager secondProcesses = new BackgroundProcessManager("mcp-stdio-second", tempDir);
        ProcessNotificationHub firstHub = new ProcessNotificationHub(firstProcesses, first);
        ProcessNotificationHub secondHub = new ProcessNotificationHub(secondProcesses, second);
        try {
            long pid = ProcessHandle.current().pid();
            chat.registerAgent("chat", null, "claude", 0, pid);
            chat.advertiseWakeBridge(true);
            first.registerAgent("tool host", "restart-chat", "claude", 0, pid, "restart-chat", null);
            firstHub.persistSharedFor("restart-chat");
            for (String build : List.of("owner-build", "owner-tests")) {
                coordinator.publishProcess(build, "mvn install", build, pid, "RUNNING",
                        null, "owner-session", null, "command", java.time.Instant.now(), null, null);
                assertFalse(new ProcessNotifyTool(firstHub).execute(params("subscribe")
                        .put("process_id", coordinator.getSessionId() + "/" + build)
                        .put("message", "after " + build), context).isError());
            }

            // The host goes down with both subscriptions open, and one build ends before its
            // replacement is up.
            firstHub.close();
            firstProcesses.close();
            first.shutdown();
            coordinator.updateProcessState("owner-tests", "COMPLETED", java.time.Instant.now(), 0);
            assertTrue(chat.readMessages(20).isEmpty());

            second.registerAgent("tool host", "restart-chat", "claude", 0, pid, "restart-chat", null);
            secondHub.persistSharedFor("restart-chat");

            List<CoordinationMessage> missed = chat.readMessages(20);
            assertEquals(1, missed.size(), "the build that ended during the restart is delivered on take-up");
            assertTrue(missed.get(0).getMessage().contains("owner-tests"), missed.get(0).getMessage());
            assertTrue(missed.get(0).getMessage().contains("after owner-tests"), missed.get(0).getMessage());
            chat.acknowledgeAllMessages();
            assertEquals(1, secondHub.list("agent-a").size(), "the build still running is watched again");

            coordinator.updateProcessState("owner-build", "COMPLETED", java.time.Instant.now(), 0);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (chat.readMessages(20).isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            List<CoordinationMessage> mail = chat.readMessages(20);
            assertEquals(1, mail.size());
            assertTrue(mail.get(0).getMessage().contains("after owner-build"), mail.get(0).getMessage());
            assertTrue(secondHub.isEmpty());
        } finally {
            firstHub.close();
            secondHub.close();
            firstProcesses.close();
            secondProcesses.close();
            first.shutdown();
            second.shutdown();
            chat.shutdown();
        }
    }

    @Test
    void aWakeTheChatCannotTakeYetIsOwedUntilItCan() throws Exception {
        Path systemRoot = tempDir.resolve("system-coordination");
        CoordinationStateManager host = new CoordinationStateManager(tempDir, "mcp-stdio-owed", OM, systemRoot);
        CoordinationStateManager chat = new CoordinationStateManager(tempDir, "owed-chat", OM, systemRoot);
        BackgroundProcessManager hostProcesses = new BackgroundProcessManager("mcp-stdio-owed", tempDir);
        ProcessNotificationHub hostHub = new ProcessNotificationHub(hostProcesses, host);
        Path store = tempDir.resolve(".kompile/coordination/wakes/owed-chat/mcp-stdio-owed.json");
        try {
            long pid = ProcessHandle.current().pid();
            // The host serves owed-chat, but that chat is down: it has no agent entry and no bridge.
            host.registerAgent("tool host", "owed-chat", "claude", 0, pid, "owed-chat", null);
            hostHub.persistSharedFor("owed-chat");
            coordinator.publishProcess("owner-build", "mvn install", "owner build", pid, "RUNNING",
                    null, "owner-session", null, "command", java.time.Instant.now(), null, null);
            assertFalse(new ProcessNotifyTool(hostHub).execute(params("subscribe")
                    .put("process_id", coordinator.getSessionId() + "/owner-build")
                    .put("message", "then rebase"), context).isError());

            coordinator.updateProcessState("owner-build", "COMPLETED", java.time.Instant.now(), 0);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (owedWakes(store) == 0 && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertEquals(1, owedWakes(store),
                    "a wake nobody could take is kept, for this host and for the next one");
            assertTrue(java.nio.file.Files.readString(store).contains("then rebase"));
            assertTrue(hostHub.isEmpty(), "the exit consumes the subscription");
            assertTrue(chat.readMessages(20).isEmpty());

            // The chat comes back; the next watcher pass hands the wake over, once.
            chat.registerAgent("chat", null, "claude", 0, pid);
            chat.advertiseWakeBridge(true);
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (owedWakes(store) > 0 && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertEquals(0, owedWakes(store), "a delivered wake is no longer owed");
            // Two more watcher passes: a wake that was handed over is not sent again.
            Thread.sleep(2500);
            List<CoordinationMessage> mail = chat.readMessages(20);
            assertEquals(1, mail.size(), "the owed wake is delivered exactly once");
            assertEquals("wake.process", mail.get(0).getKind());
            assertTrue(mail.get(0).getMessage().contains("then rebase"), mail.get(0).getMessage());
        } finally {
            hostHub.close();
            hostProcesses.close();
            host.shutdown();
            chat.shutdown();
        }
    }

    @Test
    void aHostWithNoChatOwesNothingWhenItsWakeCannotBeSent() throws Exception {
        // The default fixture's host has no parent chat: its only channel is the MCP log push,
        // which runs after the hub has decided whether the wake is owed.
        CountDownLatch pushed = new CountDownLatch(1);
        hub.setNotifier(notification -> pushed.countDown());
        hub.persistSharedFor("standalone-agent");
        coordinator.publishProcess("owner-build", "mvn install", "owner build",
                ProcessHandle.current().pid(), "RUNNING",
                null, "owner-session", null, "command", java.time.Instant.now(), null, null);
        assertFalse(tool.execute(params("subscribe")
                .put("process_id", coordinator.getSessionId() + "/owner-build")
                .put("message", "nobody to wake"), context).isError());

        coordinator.updateProcessState("owner-build", "COMPLETED", java.time.Instant.now(), 0);
        assertTrue(pushed.await(20, TimeUnit.SECONDS), "the exit is still reported on the host's own channel");
        assertTrue(hub.isEmpty());
        assertFalse(java.nio.file.Files.exists(tempDir.resolve(".kompile/coordination/wakes")),
                "a host with no chat does not hoard wakes it can never send");
    }

    /** How many wakes the host's outbox still holds for its chat; its store goes when there are none. */
    private static int owedWakes(Path store) throws Exception {
        return java.nio.file.Files.isRegularFile(store)
                ? OM.readTree(store.toFile()).path("owed").size() : 0;
    }

    @Test
    void aStoreAnotherLiveHostOwnsIsNotAdopted() throws Exception {
        long otherLivePid = ProcessHandle.current().parent().orElseThrow().pid();
        Path store = tempDir.resolve(".kompile/coordination/notify/busy-chat.json");
        java.nio.file.Files.createDirectories(store.getParent());
        String owned = OM.createObjectNode().put("ownerPid", otherLivePid).set("subscriptions",
                OM.createArrayNode().add(OM.createObjectNode().put("ownerSession", "notify-owner")
                        .put("processId", "owner-build").put("subscriber", "agent-a").put("message", ""))).toString();
        java.nio.file.Files.writeString(store, owned);
        coordinator.publishProcess("owner-build", "mvn test", "owner build", 123L, "RUNNING",
                null, "owner-session", null, "command", java.time.Instant.now(), null, null);

        hub.persistSharedFor("busy-chat");

        assertTrue(hub.isEmpty(), "subscriptions a live host still serves stay with it");
        assertEquals(owned, java.nio.file.Files.readString(store));
    }

    @Test
    void subagentsSharingASessionKeepTheirOwnSubscriptions() throws Exception {
        BackgroundProcessManager.ProcessEntry entry = processes.launch("sleep 10", "shared build",
                Path.of(System.getProperty("user.dir")));
        for (String agent : List.of("builder", "reviewer")) {
            assertFalse(tool.execute(params("subscribe").put("process_id", entry.getId())
                    .put("agent_name", agent).put("message", agent + " next step"), context).isError());
        }
        assertEquals("builder next step", hub.list("agent-a#builder").get(0).message());
        assertEquals("reviewer next step", hub.list("agent-a#reviewer").get(0).message());
        assertTrue(hub.list("agent-a").isEmpty());

        assertFalse(tool.execute(params("unsubscribe").put("process_id", entry.getId())
                .put("agent_name", "builder"), context).isError());
        assertTrue(hub.list("agent-a#builder").isEmpty());
        assertEquals(1, hub.list("agent-a#reviewer").size(), "a sibling's cancel leaves this subscription");

        // A native subagent's own identity wins over whatever name it passes.
        ToolContext child = new ToolContext("agent-a", null, null, tempDir, null);
        child.setCoordinationAgent("child-7");
        assertEquals("agent-a#child-7",
                ProcessNotifyTool.subscriber(params("list").put("agent_name", "builder"), child));
        processes.kill(entry.getId());
    }

    @Test
    void aHostWithNoChatSaysItCannotWakeItsAgent() throws Exception {
        hub.setNotifier(notification -> { });
        BackgroundProcessManager.ProcessEntry entry = processes.launch("sleep 10", "standalone build",
                Path.of(System.getProperty("user.dir")));

        ToolResult subscribed = tool.execute(params("subscribe").put("process_id", entry.getId()), context);

        assertFalse(subscribed.isError(), subscribed.getOutput());
        assertFalse(hub.reachesAgent());
        assertTrue(subscribed.getOutput().contains("check process action=status"), subscribed.getOutput());
        assertFalse(subscribed.getOutput().contains("A notification arrives"), subscribed.getOutput());
        processes.kill(entry.getId());
    }

    @Test
    void sharedSubscriptionMetadataIsCarriedOnTheRegistration() throws Exception {
        coordinator.publishProcess("owner-build", "mvn test", "owner build", 123L, "RUNNING",
                null, "owner-session", null, "command", java.time.Instant.now(), null, null);
        String requestedId = coordinator.getSessionId() + "/owner-build";

        ToolResult subscribed = tool.execute(params("subscribe")
                .put("process_id", requestedId).put("message", "tell me"), context);

        assertFalse(subscribed.isError(), subscribed.getOutput());
        assertTrue(subscribed.getOutput().contains("shared"), subscribed.getOutput());
        List<ProcessNotificationHub.Subscription> mine = hub.list("agent-a");
        assertEquals(1, mine.size());
        assertTrue(mine.get(0).shared());
        assertEquals(coordinator.getSessionId(), mine.get(0).ownerSession());
        assertEquals("owner-build", mine.get(0).sharedProcessId());
        hub.unsubscribe("agent-a", null, mine.get(0).processId());
        processes.pruneShared(java.util.Set.of());
    }
}
