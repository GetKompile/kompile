/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.coordination;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostWakeOutboxTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path tempDir;

    private final List<CoordinationStateManager> managers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        managers.forEach(CoordinationStateManager::shutdown);
    }

    private CoordinationStateManager manager(String sessionId) {
        CoordinationStateManager manager = new CoordinationStateManager(
                tempDir, sessionId, OM, tempDir.resolve("system-coordination"));
        managers.add(manager);
        return manager;
    }

    /** A tool host registered the way a chat's MCP server is: the chat is its parent and its tool session. */
    private CoordinationStateManager host(String sessionId, String chat) {
        CoordinationStateManager host = manager(sessionId);
        host.registerAgent("tool host", chat, "claude", 0, ProcessHandle.current().pid(), chat, null);
        return host;
    }

    private CoordinationStateManager bridgedChat(String sessionId) {
        CoordinationStateManager chat = manager(sessionId);
        chat.registerAgent("chat", null, "claude", 0, ProcessHandle.current().pid());
        chat.advertiseWakeBridge(true);
        return chat;
    }

    private Path store(String chat, String host) {
        return tempDir.resolve(".kompile/coordination/wakes").resolve(chat).resolve(host + ".json");
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
    }

    @Test
    void wakesRaisedWhileTheChatIsDownAreKeptAndHandedOverInOrder() throws Exception {
        CoordinationStateManager host = host("mcp-stdio-down", "down-chat");
        Path store = store("down-chat", "mcp-stdio-down");

        assertTrue(host.wakeOutbox().deliver("edit-lock", "the lock on Build.java was released"),
                "a host that serves a chat keeps a wake the chat cannot take yet");
        assertTrue(host.wakeOutbox().deliver("resource", "resources are free"));
        String kept = Files.readString(store);
        assertTrue(kept.contains("Build.java") && kept.contains("resources are free"), kept);

        CoordinationStateManager chat = bridgedChat("down-chat");
        await(() -> !Files.exists(store));
        assertFalse(Files.exists(store), "nothing is owed once the chat has both");
        List<CoordinationMessage> mail = chat.readMessages(20);
        assertEquals(List.of("wake.edit-lock", "wake.resource"),
                mail.stream().map(CoordinationMessage::getKind).toList());
        assertTrue(mail.get(0).getMessage().contains("Build.java"), mail.get(0).getMessage());
    }

    @Test
    void aWaitThatEndsWithItsHostIsReportedByTheNextHost() throws Exception {
        CoordinationStateManager chat = bridgedChat("lost-chat");
        CoordinationStateManager first = host("mcp-stdio-first", "lost-chat");
        String session = first.getSessionId();
        Path store = store("lost-chat", "mcp-stdio-first");
        first.wakeOutbox().trackOpen(() -> HostWakeOutbox.openWaits(first, List.of(session)));
        first.activityWaits().setChangeListener(first.wakeOutbox()::refreshSoon);
        assertFalse(Files.exists(store), "a host with nothing open keeps no store");

        ActivityWaitRegistry.Snapshot watch = first.activityWaits()
                .watch(session, "build", "process launch", "mvn install", () -> false);
        await(() -> Files.exists(store));
        assertTrue(Files.readString(store).contains("mvn install"),
                "an open watch is on record as soon as it is registered");

        // The host goes away with the watch still open: nothing in this JVM can fire it now.
        first.shutdown();
        assertTrue(Files.exists(store), "what was open is left for the next host");
        assertTrue(chat.readMessages(20).isEmpty());

        CoordinationStateManager second = host("mcp-stdio-second", "lost-chat");
        second.wakeOutbox().adopt();

        List<CoordinationMessage> mail = chat.readMessages(20);
        assertEquals(1, mail.size(), "the chat is told once that its watch is gone");
        assertEquals("wake.resource", mail.get(0).getKind());
        String wake = mail.get(0).getMessage();
        assertTrue(wake.contains(watch.waitId()) && wake.contains("was lost"), wake);
        assertTrue(wake.contains("mvn install") && wake.contains("Retry the blocked tool call"), wake);
        assertFalse(Files.exists(store), "an adopted store is not adopted again");
    }

    @Test
    void aWatchThatIsCancelledIsNoLongerOnRecord() throws Exception {
        bridgedChat("cancel-chat");
        CoordinationStateManager host = host("mcp-stdio-cancel", "cancel-chat");
        String session = host.getSessionId();
        Path store = store("cancel-chat", "mcp-stdio-cancel");
        host.wakeOutbox().trackOpen(() -> HostWakeOutbox.openWaits(host, List.of(session)));
        host.activityWaits().setChangeListener(host.wakeOutbox()::refreshSoon);

        ActivityWaitRegistry.Snapshot watch = host.activityWaits()
                .watch(session, "build", "process launch", "mvn install", () -> false);
        await(() -> Files.exists(store));
        assertTrue(Files.exists(store));

        host.activityWaits().cancel(session, watch.waitId());
        await(() -> !Files.exists(store));
        assertFalse(Files.exists(store), "a watch that ended on its own is not reported as lost later");
    }

    @Test
    void aStoreALiveHostStillOwnsIsLeftToIt() throws Exception {
        CoordinationStateManager chat = bridgedChat("shared-chat");
        long otherLivePid = ProcessHandle.current().parent().orElseThrow().pid();
        Path theirs = store("shared-chat", "mcp-stdio-theirs");
        Files.createDirectories(theirs.getParent());
        String owned = OM.createObjectNode().put("ownerPid", otherLivePid).set("owed",
                OM.createArrayNode().add(OM.createObjectNode()
                        .put("kind", "process").put("message", "theirs to deliver"))).toString();
        Files.writeString(theirs, owned);

        host("mcp-stdio-mine", "shared-chat").wakeOutbox().adopt();

        assertTrue(chat.readMessages(20).isEmpty(), "a running host delivers its own wakes");
        assertEquals(owned, Files.readString(theirs));
    }

    @Test
    void aHostThatServesNoChatKeepsNothing() {
        CoordinationStateManager standalone = manager("mcp-stdio-standalone");
        standalone.registerAgent("external MCP client", null, "codex", 0,
                ProcessHandle.current().pid(), "tool-transcript", null);

        assertFalse(standalone.wakeOutbox().deliver("process", "nobody to wake"),
                "there is no chat to hold it for, so the caller is told it went nowhere");
        assertFalse(Files.exists(tempDir.resolve(".kompile/coordination/wakes")));
    }
}
