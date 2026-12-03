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
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.EditCoordinatorTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MessageDeliveryTrackerTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final List<CoordinationStateManager> managers = new ArrayList<>();
    private final long pid = ProcessHandle.current().pid();

    @AfterEach
    void tearDown() {
        managers.forEach(CoordinationStateManager::shutdown);
    }

    @Test
    void unacknowledgedMessageIsRetriedThreeTimesThenItsSenderIsWoken() throws Exception {
        CoordinationStateManager sender = manager("retry-sender");
        CoordinationStateManager recipient = manager("retry-recipient");
        sender.registerAgent("sender task", null, "codex", 0, pid);
        recipient.registerAgent("recipient task", null, "claude", 0, pid);
        CoordinationMessage sent = sender.sendTrackedMessageAs("retry-sender", "retry-recipient",
                "request", "Which branch are you building?", null, true);
        Instant start = sent.getSentAt();

        sender.sweepDeliveries(start.plusSeconds(10));
        assertEquals(0, retries(sent), "nothing is retried before its first wait is over");

        // Waits of 30 s, 60 s and 120 s between the three retries; the check after the third wakes.
        Instant at = start.plus(MessageDeliveryTracker.FIRST_RETRY).plusSeconds(1);
        for (int retry = 1; retry <= MessageDeliveryTracker.MAX_RETRIES; retry++) {
            sender.sweepDeliveries(at);
            assertEquals(retry, retries(sent));
            assertTrue(sender.readMessages(20).isEmpty(), "the sender is not woken while retries remain");
            at = at.plus(MessageDeliveryTracker.retryInterval(retry)).plusSeconds(1);
        }
        sender.sweepDeliveries(at);

        List<CoordinationMessage> wakes = sender.readMessages(20);
        assertEquals(1, wakes.size(), "the sender is woken once the retries are spent");
        assertEquals(MessageDeliveryTracker.UNDELIVERED_KIND, wakes.get(0).getKind(),
                "a sender without a chat bridge gets mail its tool-call mandate makes it read");
        assertTrue(wakes.get(0).getMessage().contains(sent.getMessageId()));
        assertTrue(wakes.get(0).getMessage().contains("3 retries"));
        assertFalse(Files.exists(outbox(sent)), "a reported message is no longer followed up");
        assertEquals(1, recipient.readMessages(20).size(),
                "the message itself stays for the recipient until it expires");

        sender.sweepDeliveries(at.plusSeconds(600));
        assertEquals(1, sender.readMessages(20).size(), "the sender is told once");
    }

    @Test
    void senderWithAChatBridgeIsWokenInItsTurn() throws Exception {
        CoordinationStateManager chat = manager("bridged-chat");
        chat.registerAgent("chat", null, "claude", 0, pid);
        chat.advertiseWakeBridge(true);
        manager("silent-peer").registerAgent("peer", null, "codex", 0, pid);
        CoordinationMessage sent = chat.sendTrackedMessageAs("bridged-chat", "silent-peer",
                "request", "Ping", null, false);

        Instant at = sent.getSentAt().plus(MessageDeliveryTracker.FIRST_RETRY).plusSeconds(1);
        for (int retry = 1; retry <= MessageDeliveryTracker.MAX_RETRIES + 1; retry++) {
            chat.sweepDeliveries(at);
            at = at.plus(MessageDeliveryTracker.retryInterval(retry)).plusSeconds(1);
        }

        List<CoordinationMessage> wakes = chat.readMessages(20);
        assertEquals(1, wakes.size());
        assertTrue(wakes.get(0).isWake(), "a bridged chat takes it into the running turn");
        assertEquals("wake.mail-undelivered", wakes.get(0).getKind());
    }

    @Test
    void retryRedeliversToTheChatAToolHostNowServes() throws Exception {
        CoordinationStateManager sender = manager("redeliver-sender");
        CoordinationStateManager chat = manager("served-chat");
        CoordinationStateManager host = manager("mcp-stdio-served");
        sender.registerAgent("sender", null, "codex", 0, pid);
        chat.registerAgent("chat", null, "claude", 0, pid);
        host.registerAgent("tool host", "served-chat", "claude", 0, pid, "served-chat", null);
        // The chat's bridge is not up yet, so the mail goes to the host's own mailbox.
        CoordinationMessage sent = sender.sendTrackedMessageAs("redeliver-sender", "mcp-stdio-served",
                "request", "Please release the lock", null, false);
        assertEquals("mcp-stdio-served", sent.getTargetSessionId());

        chat.advertiseWakeBridge(true);
        sender.sweepDeliveries(sent.getSentAt().plus(MessageDeliveryTracker.FIRST_RETRY).plusSeconds(1));

        assertTrue(host.readMessages(20).isEmpty(), "the retry moved the message");
        List<CoordinationMessage> moved = chat.readMessages(20);
        assertEquals(1, moved.size(), "the chat whose bridge reaches the model now holds it");
        assertEquals(sent.getMessageId(), moved.get(0).getMessageId());
        assertEquals("served-chat", moved.get(0).getTargetSessionId());
    }

    @Test
    void acknowledgedMessageWithoutAReplyWakesItsSenderAfterTheDeadline() throws Exception {
        CoordinationStateManager sender = manager("deadline-sender");
        CoordinationStateManager recipient = manager("deadline-recipient");
        sender.registerAgent("sender", null, "codex", 0, pid);
        recipient.registerAgent("recipient", null, "claude", 0, pid);
        CoordinationMessage sent = sender.sendTrackedMessageAs("deadline-sender", "deadline-recipient",
                "request", "Can I take the build lane?", null, true);
        assertTrue(recipient.acknowledgeMessage(sent.getMessageId()));
        assertEquals(1, recipient.owedReplies(null).size(), "the recipient now owes an answer");

        Instant now = Instant.now();
        sender.sweepDeliveries(now.plus(Duration.ofMinutes(5)));
        assertTrue(sender.readMessages(20).isEmpty(), "the deadline has not passed");
        sender.sweepDeliveries(now.plus(MessageDeliveryTracker.REPLY_DEADLINE).plusSeconds(5));

        List<CoordinationMessage> wakes = sender.readMessages(20);
        assertEquals(1, wakes.size());
        assertEquals(MessageDeliveryTracker.NO_REPLY_KIND, wakes.get(0).getKind());
        assertTrue(wakes.get(0).getMessage().contains("no reply"));
    }

    @Test
    void replySettlesBothTheRecipientsObligationAndTheSendersWait() throws Exception {
        CoordinationStateManager sender = manager("settle-sender");
        CoordinationStateManager recipient = manager("settle-recipient");
        CoordinationMessage sent = sender.sendTrackedMessageAs("settle-sender", "settle-recipient",
                "request", "Status?", null, true);
        assertTrue(recipient.acknowledgeMessage(sent.getMessageId()));

        recipient.sendMessage("settle-sender", "response", "Green", sent.getMessageId());

        assertTrue(recipient.owedReplies(null).isEmpty());
        assertFalse(Files.exists(outbox(sent)));
        sender.sweepDeliveries(Instant.now().plus(Duration.ofHours(1)));
        assertEquals(1, sender.readMessages(20).size(), "the sender gets the reply and no wake");
        assertEquals("Green", sender.readMessages(20).get(0).getMessage());
    }

    @Test
    void toolHostOfABridgedChatSignsMailAsTheChatSoRepliesSurviveTheHost() throws Exception {
        CoordinationStateManager chat = manager("signing-chat");
        CoordinationStateManager host = manager("mcp-stdio-signing");
        CoordinationStateManager peer = manager("signing-peer");
        chat.registerAgent("chat", null, "claude", 0, pid);
        chat.advertiseWakeBridge(true);
        host.registerAgent("tool host", "signing-chat", "claude", 0, pid, "signing-chat", null);
        peer.registerAgent("peer", null, "codex", 0, pid);
        EditCoordinatorTool tool = new EditCoordinatorTool(host);
        ToolContext context = new ToolContext("signing", null, new PermissionService(), tempDir,
                new ToolRegistry(mapper));

        ObjectNode params = mapper.createObjectNode()
                .put("action", "send_message")
                .put("target_session_id", "signing-peer")
                .put("message", "Are you done with ChatRepl.java?")
                .put("expect_reply", true);
        ToolResult result = tool.execute(params, context);
        assertFalse(result.isError(), result.getOutput());

        List<CoordinationMessage> received = peer.readMessages(20);
        assertEquals(1, received.size());
        assertEquals("signing-chat", received.get(0).getSenderSessionId(),
                "the reply must go to the chat, not to this per-launch host id");
        assertTrue(received.get(0).requiresReply(),
                "an explicitly requested reply reaches the recipient as one");
    }

    private CoordinationStateManager manager(String sessionId) {
        CoordinationStateManager manager = new CoordinationStateManager(tempDir, sessionId, mapper,
                tempDir.resolve("system-coordination"));
        managers.add(manager);
        return manager;
    }

    private Path outbox(CoordinationMessage sent) {
        return tempDir.resolve(".kompile/coordination/outbox").resolve(sent.getMessageId() + ".json");
    }

    private int retries(CoordinationMessage sent) throws Exception {
        JsonNode record = mapper.readTree(outbox(sent).toFile());
        return record.path("retries").asInt();
    }
}
