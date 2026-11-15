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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.coordination.CoordinationMessage;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentBroadcastTest {

    @TempDir
    Path tempDir;

    private final List<CoordinationStateManager> managers = new ArrayList<>();

    @Test
    void broadcastReachesPeerMailboxAndBridgeQueuesItAsUserMessage() throws Exception {
        Path home = tempDir.resolve("home");
        Files.createDirectories(home);
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            CoordinationStateManager sender = manager(tempDir, "broadcast-sender");
            CoordinationStateManager peer = manager(tempDir, "broadcast-peer");
            peer.registerAgent("peer task", null, "peer", 0, 12L);

            AgentBroadcastManager senderBus = new AgentBroadcastManager(sender, "broadcast-sender");
            try {
                List<CoordinationMessage> delivered = senderBus.broadcast("check the build");
                assertEquals(1, delivered.size());
                assertEquals("broadcast-peer", delivered.get(0).getTargetSessionId());
                assertEquals(AgentBroadcastManager.MESSAGE_KIND, delivered.get(0).getKind());

                // A broadcast never targets the sending session itself.
                assertTrue(sender.readMessages(20).isEmpty());

                // The peer's bridge absorbs the broadcast into its queue display and acks it.
                List<String> notices = new ArrayList<>();
                List<Integer> idleWakes = new ArrayList<>();
                MessageQueue peerQueue = new MessageQueue("broadcast-peer");
                AgentBroadcastManager peerBus = new AgentBroadcastManager(peer, "broadcast-peer");
                try {
                    peerBus.startQueueBridge(peerQueue, notices::add, () -> idleWakes.add(1));
                    peerBus.drainNow(peerQueue);
                    List<MessageQueue.QueuedMessage> queued = peerQueue.getAll();
                    assertEquals(1, queued.size());
                    String content = queued.get(0).getContent();
                    assertTrue(content.startsWith("[Agent message " + delivered.get(0).getMessageId()
                            + " from broadcast-sender, kind=" + AgentBroadcastManager.MESSAGE_KIND + "]\n"),
                            "the model sees who wrote and which message it is: " + content);
                    assertTrue(content.endsWith("\ncheck the build"),
                            "a broadcast expects no reply, so nothing follows its text: " + content);
                    assertTrue(peer.readMessages(20).isEmpty(),
                            "bridge must acknowledge absorbed broadcasts");
                    assertEquals(1, notices.size());
                    assertTrue(notices.get(0).contains("broadcast-sender"));
                    assertEquals(1, idleWakes.size(),
                            "an absorbed message must nudge the idle dispatcher");

                    // Ordinary targeted mailbox traffic is bridged too — send_message
                    // reaches the recipient like user input instead of rotting in the
                    // mailbox until its expiry.
                    sender.sendMessage("broadcast-peer", "request", "ordinary mailbox traffic", null);
                    peerBus.drainNow(peerQueue);
                    assertTrue(peer.readMessages(20).isEmpty(),
                            "bridged messages must be acknowledged");
                    assertEquals(2, peerQueue.size(),
                            "targeted messages must enter the queue");
                    assertEquals(2, notices.size());
                    assertTrue(notices.get(1).contains("kind=request"));
                    assertEquals(2, idleWakes.size());
                } finally {
                    peerBus.close();
                }
            } finally {
                senderBus.close();
            }
        } finally {
            managers.forEach(CoordinationStateManager::shutdown);
            managers.clear();
            if (previousHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", previousHome);
        }
    }

    @Test
    void mailStaysInTheMailboxUntilTheQueueItWentIntoIsOnDisk() throws Exception {
        Path home = tempDir.resolve("home-unsaved");
        Files.createDirectories(home);
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            CoordinationStateManager sender = manager(tempDir, "unsaved-sender");
            CoordinationStateManager chat = manager(tempDir, "unsaved-chat");
            MessageQueue queue = new MessageQueue("unsaved-chat");
            // A directory sits where the queue file belongs, so the queue cannot be written.
            Path queueFile = home.resolve(".kompile/queues/queue-unsaved-chat.json");
            Files.createDirectories(queueFile);
            List<String> notices = new ArrayList<>();
            AgentBroadcastManager bus = new AgentBroadcastManager(chat, "unsaved-chat");
            try {
                sender.sendMessage("unsaved-chat", "request", "rebase before you build", null);
                bus.startQueueBridge(queue, notices::add, null);
                bus.drainNow(queue);

                assertEquals(1, queue.size(), "the chat still gets the message");
                assertEquals(1, chat.readMessages(20).size(),
                        "the mailbox keeps the only durable copy while the queue is not on disk");

                bus.drainNow(queue);
                assertEquals(1, queue.size(), "a message held back is not queued a second time");
                assertEquals(1, notices.stream().filter(notice -> notice.contains("could not be saved")).count(),
                        "the outage is reported once: " + notices);

                Files.delete(queueFile);
                bus.drainNow(queue);
                assertTrue(chat.readMessages(20).isEmpty(),
                        "once the queue is on disk the message is acknowledged");
                assertTrue(Files.isRegularFile(queueFile));
                assertTrue(Files.readString(queueFile).contains("rebase before you build"));
                assertEquals(1, queue.size());
            } finally {
                bus.close();
            }
        } finally {
            managers.forEach(CoordinationStateManager::shutdown);
            managers.clear();
            if (previousHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", previousHome);
        }
    }

    @Test
    void bridgeHandsWakesToTheTurnAndNeverQueuesActivityReports() throws Exception {
        Path home = tempDir.resolve("home");
        Files.createDirectories(home);
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            CoordinationStateManager host = manager(tempDir, "wake-host");
            CoordinationStateManager chat = manager(tempDir, "wake-chat");
            MessageQueue queue = new MessageQueue("wake-chat");
            List<String> notices = new ArrayList<>();
            List<String> wakes = new ArrayList<>();
            List<Integer> idleWakes = new ArrayList<>();
            AgentBroadcastManager bus = new AgentBroadcastManager(chat, "wake-chat");
            try {
                bus.setWakeSink(wakes::add);
                host.sendMessage("wake-chat", "wake.process", "Process proc-007 finished", null);
                host.sendMessage("wake-chat", "activity.intent", "High-memory activity starting", null);
                bus.startQueueBridge(queue, notices::add, () -> idleWakes.add(1));
                bus.drainNow(queue);

                assertEquals(List.of("Process proc-007 finished"), wakes,
                        "a wake goes to the running turn, not the user queue");
                assertEquals(0, queue.size(),
                        "queued input starts a model turn; neither message may be queued");
                assertTrue(idleWakes.isEmpty());
                assertTrue(chat.readMessages(20).isEmpty(), "both messages are acknowledged");
                assertEquals(1, notices.size(), "only the activity report is announced");
                assertFalse(notices.get(0).contains("queued"));

                // A chat that cannot take the wake right now still gets it, as queued input.
                bus.setWakeSink(wake -> false);
                host.sendMessage("wake-chat", "wake.resource", "resources are free", null);
                bus.drainNow(queue);
                assertEquals(1, queue.size());
                assertEquals("resources are free", queue.getAll().get(0).getContent());
                assertEquals(1, idleWakes.size());
            } finally {
                bus.close();
            }
        } finally {
            managers.forEach(CoordinationStateManager::shutdown);
            managers.clear();
            if (previousHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", previousHome);
        }
    }

    @Test
    void loopBroadcastSlashCommandsDriveTheBroadcastLoopManager() throws Exception {
        String previousHome = System.getProperty("user.home");
        String previousDirectory = System.getProperty("user.dir");
        Path home = tempDir.resolve("home");
        Path project = tempDir.resolve("project");
        Files.createDirectories(home);
        Files.createDirectories(project);
        System.setProperty("user.home", home.toString());
        System.setProperty("user.dir", project.toString());

        ChatRepl repl = null;
        try {
            ChatConfig config = new ChatConfig(
                    "custom", null, "broadcast-command-test", "http://unused.invalid");
            repl = new ChatRepl(
                    null, null, "broadcast-command-test", false, "default", false, config);
            ChatCommandRouter router = field(repl, "commandRouter", ChatCommandRouter.class);
            ScheduledLoopManager broadcastLoops = repl.getBroadcastLoopManager();

            assertTrue(broadcastLoops.list().isEmpty());

            assertTrue(router.handleSlashCommand("/loop-broadcast list"));
            assertTrue(broadcastLoops.list().isEmpty(), "list on empty must not create state");

            assertTrue(router.handleSlashCommand(
                    "/loop-broadcast add 1h ping every agent"));
            assertEquals(1, broadcastLoops.list().size());
            assertEquals("ping every agent", broadcastLoops.list().get(0).getPrompt());

            assertTrue(router.handleSlashCommand(
                    "/loop-broadcast add cron */5 * * * * -- hourly nudge"));
            assertEquals(2, broadcastLoops.list().size());
            assertTrue(broadcastLoops.list().get(1).isCron());
            assertFalse(broadcastLoops.list().get(0).isCron());

            assertTrue(router.handleSlashCommand("/loop-broadcast list"));
            String prefix = broadcastLoops.list().get(0).getId().substring(0, 4);

            assertTrue(router.handleSlashCommand("/loop-broadcast pause " + prefix));
            assertEquals(ScheduledLoopManager.ScheduledLoop.LoopStatus.PAUSED,
                    broadcastLoops.list().get(0).getStatus());
            assertTrue(router.handleSlashCommand("/loop-broadcast resume " + prefix));
            assertEquals(ScheduledLoopManager.ScheduledLoop.LoopStatus.ACTIVE,
                    broadcastLoops.list().get(0).getStatus());
            assertTrue(router.handleSlashCommand("/loop-broadcast remove "
                    + broadcastLoops.list().get(1).getId()));
            assertEquals(1, broadcastLoops.list().size());

            assertTrue(router.handleSlashCommand("/loop-broadcast 2h shorthand nudge"));
            assertEquals(2, broadcastLoops.list().size(),
                    "shorthand must add without the add keyword");

            assertTrue(router.handleSlashCommand("/loop-broadcast clear"));
            assertTrue(broadcastLoops.list().isEmpty());
            assertTrue(Files.isRegularFile(home.resolve(".kompile")
                    .resolve("conversations")
                    .resolve("broadcast-command-test.broadcast-loops.json")));

            // Without other active agents a one-shot broadcast is handled, not an error.
            assertTrue(router.handleSlashCommand("/message-broadcast hello agents"));
            assertTrue(router.handleSlashCommand("/message-broadcast"));
            assertTrue(router.handleSlashCommand("/loop-broadcast add 5m"));
        } finally {
            if (repl != null) {
                repl.close();
                field(repl, "processManager", BackgroundProcessManager.class).close();
                DirectLlmClient client = field(repl, "directClient", DirectLlmClient.class);
                if (client != null) client.close();
            }
            if (previousHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", previousHome);
            if (previousDirectory == null) System.clearProperty("user.dir");
            else System.setProperty("user.dir", previousDirectory);
            ChatCompleter.setActivity(null);
        }
    }

    private CoordinationStateManager manager(Path workDir, String sessionId) {
        CoordinationStateManager manager = new CoordinationStateManager(workDir, sessionId,
                JsonUtils.standardMapper());
        managers.add(manager);
        return manager;
    }

    private static <T> T field(Object target, String name, Class<T> type) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(target));
    }
}
