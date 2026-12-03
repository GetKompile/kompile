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
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.enforcer.CoordinationMessageMandate;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.EditCoordinatorTool;
import ai.kompile.cli.main.chat.tools.SessionListTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class CoordinationMailboxTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final List<CoordinationStateManager> managers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        managers.forEach(CoordinationStateManager::shutdown);
    }

    @Test
    void managersFromDifferentSubdirectoriesConvergeOnProjectRoot() throws Exception {
        Files.writeString(tempDir.resolve("kompile.project.json"), "{}");
        Path firstDir = Files.createDirectories(tempDir.resolve("module-a/src"));
        Path secondDir = Files.createDirectories(tempDir.resolve("module-b/test"));
        CoordinationStateManager first = manager(firstDir, "session-first");
        CoordinationStateManager second = manager(secondDir, "session-second");

        first.registerAgent("first task", null, "codex", 0, 11L);
        second.registerAgent("second task", null, "claude", 0, 12L);

        assertEquals(tempDir.toAbsolutePath().normalize(), first.getProjectRoot());
        assertEquals(first.getProjectRoot(), second.getProjectRoot());
        assertEquals(Set.of("session-first", "session-second"),
                first.queryAgents().stream().map(AgentEntry::getSessionId).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void messageRemainsPendingUntilRecipientAcknowledgesIt() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "sender-session");
        CoordinationStateManager recipient = manager(tempDir, "recipient-session");

        CoordinationMessage delivered = sender.sendMessage(
                "recipient-session", "request", "Review the coordination plan", null);

        List<CoordinationMessage> firstRead = recipient.readMessages(20);
        assertEquals(1, firstRead.size());
        assertEquals(delivered.getMessageId(), firstRead.get(0).getMessageId());
        assertEquals("sender-session", firstRead.get(0).getSenderSessionId());
        assertEquals("Review the coordination plan", firstRead.get(0).getMessage());
        assertEquals(CoordinationMessage.CURRENT_SCHEMA_VERSION, firstRead.get(0).getSchemaVersion());
        assertEquals(1, recipient.readMessages(20).size(), "read must not imply acknowledgement");
        Path inbox = tempDir.resolve(".kompile/coordination/messages/recipient-session");
        if (Files.getFileStore(inbox).supportsFileAttributeView("posix")) {
            assertEquals(PosixFilePermissions.fromString("rwx------"),
                    Files.getPosixFilePermissions(inbox));
            assertEquals(PosixFilePermissions.fromString("rw-------"),
                    Files.getPosixFilePermissions(
                            inbox.resolve(delivered.getMessageId() + ".message.json")));
        }
        assertFalse(sender.acknowledgeMessage(delivered.getMessageId()),
                "a sender cannot acknowledge a recipient's inbox");

        assertTrue(recipient.acknowledgeMessage(delivered.getMessageId()));
        assertTrue(recipient.readMessages(20).isEmpty());
    }

    @Test
    void concurrentDeliveriesUseUniqueFilesWithoutLoss() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "parallel-sender");
        CoordinationStateManager recipient = manager(tempDir, "parallel-recipient");
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Future<CoordinationMessage>> deliveries = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                int index = i;
                deliveries.add(executor.submit(() -> sender.sendMessage(
                        "parallel-recipient", "notice", "message-" + index, null)));
            }
            Set<String> deliveredIds = new HashSet<>();
            for (Future<CoordinationMessage> delivery : deliveries) {
                deliveredIds.add(delivery.get().getMessageId());
            }

            List<CoordinationMessage> pending = recipient.readMessages(100);
            assertEquals(40, deliveredIds.size());
            assertEquals(40, pending.size());
            assertEquals(deliveredIds,
                    pending.stream().map(CoordinationMessage::getMessageId)
                            .collect(java.util.stream.Collectors.toSet()));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void mailboxRejectsUnsafeIdentifiersAndOversizedMessages() {
        CoordinationStateManager sender = manager(tempDir, "safe-sender");

        assertThrows(IllegalArgumentException.class,
                () -> sender.sendMessage("../other", "message", "hello", null));
        assertThrows(IllegalArgumentException.class,
                () -> sender.sendMessage("target", "bad/kind", "hello", null));
        assertThrows(IllegalArgumentException.class,
                () -> sender.sendMessage("target", "message", "x".repeat(65_537), null));
        assertThrows(IllegalArgumentException.class,
                () -> new CoordinationStateManager(tempDir, "../unsafe", mapper));
    }

    @Test
    void broadcastDeliversToEveryOtherActiveAgentOnly() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "broadcast-sender");
        CoordinationStateManager first = manager(tempDir, "broadcast-first");
        CoordinationStateManager second = manager(tempDir, "broadcast-second");
        sender.registerAgent("coordinate work", null, "sender", 0,
                ProcessHandle.current().pid());
        first.registerAgent("first peer", null, "first", 0,
                ProcessHandle.current().pid());
        second.registerAgent("second peer", null, "second", 0,
                ProcessHandle.current().pid());

        List<CoordinationMessage> delivered = sender.broadcastMessage(
                "notice", "System activity lane is reserved", null);

        assertEquals(2, delivered.size());
        assertTrue(sender.readMessages(20).isEmpty());
        assertEquals("System activity lane is reserved",
                first.readMessages(20).get(0).getMessage());
        assertEquals("System activity lane is reserved",
                second.readMessages(20).get(0).getMessage());
    }

    @Test
    void aChatAndItsToolHostReceiveOneBroadcastThroughTheChat() throws Exception {
        long pid = ProcessHandle.current().pid();
        CoordinationStateManager sender = manager(tempDir, "peer-chat");
        CoordinationStateManager chat = manager(tempDir, "chat-x");
        CoordinationStateManager host = manager(tempDir, "mcp-stdio-x");
        sender.registerAgent("peer", null, "codex", 0, pid);
        chat.registerAgent("chat", null, "claude", 0, pid);
        chat.advertiseWakeBridge(true);
        host.registerAgent("tool host", "chat-x", "claude", 0, pid, "chat-x", null);

        List<CoordinationMessage> delivered = sender.broadcastMessage("notice", "rebuild finished", null);

        assertEquals(1, delivered.size(), "a chat and its tool host are one recipient");
        assertEquals("chat-x", delivered.get(0).getTargetSessionId());
        assertTrue(host.readMessages(20).isEmpty(),
                "mail in the tool host's mailbox blocks its tools and wakes nobody");
        assertEquals(1, chat.readMessages(20).size());

        // Neither half of the pair broadcasts to the other.
        assertEquals(List.of("peer-chat"), host.broadcastMessage("notice", "from the host", null)
                .stream().map(CoordinationMessage::getTargetSessionId).toList());
        assertEquals(List.of("peer-chat"), chat.broadcastMessage("notice", "from the chat", null)
                .stream().map(CoordinationMessage::getTargetSessionId).toList());
        assertEquals(1, chat.readMessages(20).size());
        assertTrue(host.readMessages(20).isEmpty());
    }

    @Test
    void aToolHostWakesItsChatOnlyWhileTheChatRunsABridge() throws Exception {
        long pid = ProcessHandle.current().pid();
        CoordinationStateManager chat = manager(tempDir, "chat-y");
        CoordinationStateManager host = manager(tempDir, "mcp-stdio-y");
        CoordinationStateManager external = manager(tempDir, "mcp-stdio-external");
        chat.registerAgent("chat", null, "claude", 0, pid);
        host.registerAgent("tool host", "chat-y", "claude", 0, pid, "chat-y", null);
        external.registerAgent("external client", null, "claude", 0, pid);

        assertNull(host.wakeBridgeSessionId(), "a chat that drains no mailbox cannot be woken");
        assertFalse(host.sendWake("process", "proc-001 finished"));
        assertFalse(external.sendWake("process", "proc-001 finished"));
        assertTrue(chat.readMessages(20).isEmpty());

        chat.advertiseWakeBridge(true);

        assertEquals("chat-y", host.wakeBridgeSessionId());
        assertTrue(host.sendWake("process", "proc-001 finished"));
        CoordinationMessage wake = chat.readMessages(20).get(0);
        assertEquals("wake.process", wake.getKind());
        assertTrue(wake.isWake());
        assertEquals("proc-001 finished", wake.getMessage());
        assertEquals("chat-y", host.resolveMailTarget("mcp-stdio-y"),
                "mail for a tool host goes to the chat that can deliver it");
        assertEquals("mcp-stdio-external", host.resolveMailTarget("mcp-stdio-external"));
    }

    @Test
    void aTruncatedTargetResolvesToTheOneActiveSessionItNames() throws Exception {
        long pid = ProcessHandle.current().pid();
        CoordinationStateManager sender = manager(tempDir, "resolver");
        manager(tempDir, "mcp-stdio-aaaa1111").registerAgent("a", null, "claude", 0, pid);
        manager(tempDir, "mcp-stdio-aaaa2222").registerAgent("b", null, "claude", 0, pid);

        assertEquals("mcp-stdio-aaaa1111", sender.resolveAgentSessionId("mcp-stdio-aaaa1..."));
        assertEquals("closed-session", sender.resolveAgentSessionId("closed-session"),
                "a closed session still collects its mail when it resumes");
        assertThrows(IllegalArgumentException.class,
                () -> sender.resolveAgentSessionId("mcp-stdio-aaaa"));
    }

    @Test
    void editCoordinatorExposesSendReadAndAcknowledgeActions() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "tool-sender");
        CoordinationStateManager recipient = manager(tempDir, "tool-recipient");
        EditCoordinatorTool senderTool = new EditCoordinatorTool(sender);
        EditCoordinatorTool recipientTool = new EditCoordinatorTool(recipient);
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ToolContext senderContext = new ToolContext(
                "tool-sender", null, permissions, tempDir, new ToolRegistry(mapper));
        ToolContext recipientContext = new ToolContext(
                "tool-recipient", null, permissions, tempDir, new ToolRegistry(mapper));

        ObjectNode send = mapper.createObjectNode();
        send.put("action", "send_message");
        send.put("target_session_id", "tool-recipient");
        send.put("message_kind", "request");
        send.put("message", "Please inspect the pending diff");
        ToolResult sent = senderTool.execute(send, senderContext);
        assertFalse(sent.isError(), sent::getOutput);
        String messageId = String.valueOf(sent.getMetadata().get("messageId"));

        ObjectNode read = mapper.createObjectNode();
        read.put("action", "read_messages");
        ToolResult pending = recipientTool.execute(read, recipientContext);
        assertFalse(pending.isError(), pending::getOutput);
        assertTrue(pending.getOutput().contains(messageId));
        assertTrue(pending.getOutput().contains("Please inspect the pending diff"));

        ObjectNode acknowledge = mapper.createObjectNode();
        acknowledge.put("action", "ack_message");
        acknowledge.put("message_id", messageId);
        ToolResult acked = recipientTool.execute(acknowledge, recipientContext);
        assertFalse(acked.isError(), acked::getOutput);
        assertTrue(recipient.readMessages(20).isEmpty());
    }

    @Test
    void ackAllClearsTheMailboxInOneCall() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "ackall-sender");
        CoordinationStateManager recipient = manager(tempDir, "ackall-recipient");
        EditCoordinatorTool recipientTool = new EditCoordinatorTool(recipient);
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ToolContext context = new ToolContext(
                "ackall-recipient", null, permissions, tempDir, new ToolRegistry(mapper));

        sender.sendMessage("ackall-recipient", "request", "first", null);
        sender.sendMessage("ackall-recipient", "notice", "second", null);
        assertEquals(2, recipient.readMessages(20).size());

        ObjectNode ackAll = mapper.createObjectNode();
        ackAll.put("action", "ack_all");
        ToolResult result = recipientTool.execute(ackAll, context);
        assertFalse(result.isError(), result::getOutput);
        assertTrue(recipient.readMessages(20).isEmpty(), "ack_all clears the mailbox");
        assertEquals(2, result.getMetadata().get("count"));

        ToolResult again = recipientTool.execute(ackAll, context);
        assertFalse(again.isError(), again::getOutput);
        assertTrue(String.valueOf(again.getOutput()).contains("already empty"));
    }

    @Test
    void sendToAnUnregisteredSessionWarnsAboutMissingLiveness() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "liveness-sender");
        EditCoordinatorTool senderTool = new EditCoordinatorTool(sender);
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ToolContext context = new ToolContext(
                "liveness-sender", null, permissions, tempDir, new ToolRegistry(mapper));

        ObjectNode send = mapper.createObjectNode();
        send.put("action", "send_message");
        send.put("target_session_id", "gone-or-never-registered");
        send.put("message", "is anyone there?");
        ToolResult sent = senderTool.execute(send, context);
        assertFalse(sent.isError(), sent::getOutput);
        assertTrue(String.valueOf(sent.getOutput()).contains("WARNING"),
                "an inactive target must be disclosed to the sender");
        assertEquals(Boolean.FALSE, sent.getMetadata().get("targetActive"));
    }

    @Test
    void messagesAreNumberedPerRecipientAndASkippedNumberIsReported() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "seq-sender");
        CoordinationStateManager recipient = manager(tempDir, "seq-recipient");
        List<String> warnings = new ArrayList<>();
        recipient.installWarningSink(warnings::add);

        CoordinationMessage first = sender.sendMessage("seq-recipient", "request", "one", null);
        CoordinationMessage second = sender.sendMessage("seq-recipient", "request", "two", null);
        CoordinationMessage third = sender.sendMessage("seq-recipient", "request", "three", null);
        assertEquals(List.of(1L, 2L, 3L),
                List.of(first.getSequence(), second.getSequence(), third.getSequence()));
        assertEquals(Long.valueOf(1),
                sender.sendMessage("seq-elsewhere", "request", "other mailbox", null).getSequence(),
                "each recipient is counted on its own");

        assertTrue(recipient.acknowledgeMessage(first.getMessageId()));
        // The second message goes unread, as one that expired would.
        Files.delete(tempDir.resolve(".kompile/coordination/messages/seq-recipient/"
                + second.getMessageId() + ".message.json"));
        assertTrue(warnings.isEmpty(), warnings::toString);
        assertTrue(recipient.acknowledgeMessage(third.getMessageId()));
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.get(0).contains("1 earlier message from seq-sender never reached"), warnings.get(0));

        // Taking messages out of order is not a gap: the earlier one is still in the mailbox.
        CoordinationMessage fourth = sender.sendMessage("seq-recipient", "request", "four", null);
        CoordinationMessage fifth = sender.sendMessage("seq-recipient", "request", "five", null);
        assertTrue(recipient.acknowledgeMessage(fifth.getMessageId()));
        assertTrue(recipient.acknowledgeMessage(fourth.getMessageId()));
        assertEquals(1, warnings.size(), warnings::toString);

        // The count belongs to the session, not to the process that happens to run it.
        sender.shutdown();
        CoordinationStateManager restarted = manager(tempDir, "seq-sender");
        assertEquals(Long.valueOf(6),
                restarted.sendMessage("seq-recipient", "request", "six", null).getSequence());
    }

    @Test
    void aMessageNobodyTookSaysSoInItsReceipt() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "expiry-sender");
        CoordinationStateManager recipient = manager(tempDir, "expiry-recipient");
        CoordinationMessage sent = sender.sendMessage("expiry-recipient", "request", "too late", null);
        Path file = tempDir.resolve(".kompile/coordination/messages/expiry-recipient/"
                + sent.getMessageId() + ".message.json");
        // Age the message past its 24 hours where it lies.
        Files.writeString(file, Files.readString(file)
                .replaceAll("\"expiresAt\":\"[^\"]+\"", "\"expiresAt\":\"2000-01-01T00:00:00Z\""));

        assertEquals(CoordinationStateManager.ReceiptState.EXPIRED,
                sender.messageStatus(sent.getMessageId()).state(), "expired, though nothing has swept it yet");

        assertTrue(recipient.readMessages(20).isEmpty(), "an expired message is never delivered");
        assertFalse(Files.exists(file));
        CoordinationStateManager.MessageReceipt receipt = sender.messageStatus(sent.getMessageId());
        assertEquals(CoordinationStateManager.ReceiptState.EXPIRED, receipt.state(),
                "the sweep leaves a record, so the sender is not told the message never existed");
        assertEquals("expiry-recipient", receipt.targetSessionId());
        assertNull(receipt.ackedAt());

        // The sender is notified by mail, not only on demand.
        List<CoordinationMessage> notices = sender.readMessages(20);
        assertEquals(1, notices.size(), "the sender's mailbox holds the expiry notice");
        assertEquals(CoordinationMessage.EXPIRY_NOTICE_KIND, notices.get(0).getKind());
        assertEquals("expiry-recipient", notices.get(0).getSenderSessionId());
        assertTrue(notices.get(0).isInformational(),
                "an expiry notice never stops the sender's next tool call");
        assertTrue(notices.get(0).getMessage().contains(sent.getMessageId()));
        assertTrue(notices.get(0).getMessage().contains("expiry-recipient"));

        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ObjectNode status = mapper.createObjectNode();
        status.put("action", "message_status");
        status.put("message_id", sent.getMessageId());
        ToolResult reported = new EditCoordinatorTool(sender).execute(status, new ToolContext(
                "expiry-sender", null, permissions, tempDir, new ToolRegistry(mapper)));
        assertFalse(reported.isError(), reported::getOutput);
        assertEquals("EXPIRED", reported.getMetadata().get("state"));
        assertTrue(reported.getOutput().contains("expired unread"), reported.getOutput());
    }

    @Test
    void anExpiringExpiryNoticeDoesNotCascadeIntoAnotherNotice() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "cascade-sender");
        CoordinationStateManager recipient = manager(tempDir, "cascade-recipient");
        CoordinationMessage sent = sender.sendMessage("cascade-recipient", "request", "never read", null);
        Path file = tempDir.resolve(".kompile/coordination/messages/cascade-recipient/"
                + sent.getMessageId() + ".message.json");
        Files.writeString(file, Files.readString(file)
                .replaceAll("\"expiresAt\":\"[^\"]+\"", "\"expiresAt\":\"2000-01-01T00:00:00Z\""));

        assertTrue(recipient.readMessages(20).isEmpty());
        List<CoordinationMessage> notices = sender.readMessages(20);
        assertEquals(1, notices.size());
        Path noticeFile = tempDir.resolve(".kompile/coordination/messages/cascade-sender/"
                + notices.get(0).getMessageId() + ".message.json");
        Files.writeString(noticeFile, Files.readString(noticeFile)
                .replaceAll("\"expiresAt\":\"[^\"]+\"", "\"expiresAt\":\"2000-01-01T00:00:00Z\""));

        assertTrue(sender.readMessages(20).isEmpty(), "the expired notice is swept like any mail");
        assertTrue(sender.readMessages(20).isEmpty(),
                "no second notice is generated for a notice nobody took");
        assertTrue(recipient.readMessages(20).isEmpty(),
                "no second notice lands in the original recipient's mailbox either");
        try (var files = Files.list(tempDir.resolve(".kompile/coordination/message-acks"))) {
            Path journal = files.filter(p -> p.getFileName().toString().endsWith(".jsonl")).findFirst().orElseThrow();
            long expiredLines = Files.readAllLines(journal).stream()
                    .filter(line -> line.contains("\"expired\":true")).count();
            assertEquals(2, expiredLines, "both expiries are journaled, and nothing more");
        }
    }

    @Test
    void aSenderCanAskWhatBecameOfItsMessage() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "receipt-sender");
        CoordinationStateManager recipient = manager(tempDir, "receipt-recipient");
        EditCoordinatorTool senderTool = new EditCoordinatorTool(sender);
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ToolContext context = new ToolContext(
                "receipt-sender", null, permissions, tempDir, new ToolRegistry(mapper));

        CoordinationMessage delivered = sender.sendMessage(
                "receipt-recipient", "request", "Rebase before you build", null);
        CoordinationStateManager.MessageReceipt pending = sender.messageStatus(delivered.getMessageId());
        assertEquals(CoordinationStateManager.ReceiptState.PENDING, pending.state());
        assertEquals("receipt-recipient", pending.targetSessionId());
        assertNull(pending.ackedAt());

        assertTrue(recipient.acknowledgeMessage(delivered.getMessageId()));
        CoordinationStateManager.MessageReceipt taken = sender.messageStatus(delivered.getMessageId());
        assertEquals(CoordinationStateManager.ReceiptState.ACKNOWLEDGED, taken.state());
        assertEquals("receipt-recipient", taken.targetSessionId());
        assertNotNull(taken.ackedAt());
        assertNotNull(taken.latencyMs());

        ObjectNode status = mapper.createObjectNode();
        status.put("action", "message_status");
        status.put("message_id", delivered.getMessageId());
        ToolResult reported = senderTool.execute(status, context);
        assertFalse(reported.isError(), reported::getOutput);
        assertEquals("ACKNOWLEDGED", reported.getMetadata().get("state"));
        assertTrue(reported.getOutput().contains("receipt-recipient"), reported.getOutput());

        assertEquals(CoordinationStateManager.ReceiptState.UNKNOWN,
                sender.messageStatus("never-sent").state());
        ObjectNode missingId = mapper.createObjectNode();
        missingId.put("action", "message_status");
        assertTrue(senderTool.execute(missingId, context).isError());
    }

    @Test
    void acknowledgingAMessageRecordsAnAckJournalLine() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "journal-sender");
        CoordinationStateManager recipient = manager(tempDir, "journal-recipient");

        CoordinationMessage delivered = sender.sendMessage(
                "journal-recipient", "request", "Check the ack journal", null);
        assertFalse(recipient.acknowledgeMessage("no-such-message"));

        assertTrue(recipient.acknowledgeMessage(delivered.getMessageId()));
        assertTrue(recipient.readMessages(20).isEmpty(), "the ack still empties the mailbox");
        Path acksDir = tempDir.resolve(".kompile/coordination/message-acks");
        assertTrue(Files.isDirectory(acksDir), "the ack is journaled");
        try (var files = Files.list(acksDir)) {
            Path journal = files.filter(p -> p.getFileName().toString().endsWith(".jsonl")).findFirst().orElseThrow();
            com.fasterxml.jackson.databind.JsonNode ack = mapper.readTree(Files.readString(journal).trim());
            assertEquals(delivered.getMessageId(), ack.path("messageId").asText());
            assertEquals("journal-sender", ack.path("senderSessionId").asText());
            assertEquals("journal-recipient", ack.path("targetSessionId").asText());
            assertEquals("request", ack.path("kind").asText());
            assertEquals(delivered.getSentAt().toString(), ack.path("sentAt").asText());
            assertFalse(ack.path("ackedAt").asText().isEmpty());
            assertTrue(ack.path("latencyMs").asLong() >= 0, "send→ack latency is recorded");
        }
    }

    @Test
    void explicitRegistrationPreservesSuppliedParentSession() throws Exception {
        CoordinationStateManager child = manager(tempDir, "child-session");
        EditCoordinatorTool childTool = new EditCoordinatorTool(child);
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ToolContext context = new ToolContext(
                "tool-transcript-session",
                AgentConfig.builder("coder").roleName("architect").build(),
                permissions, tempDir, new ToolRegistry(mapper));
        ObjectNode register = mapper.createObjectNode();
        register.put("action", "register_agent");
        register.put("task", "child task");
        register.put("agent_name", "codex");
        register.put("parent_session_id", "parent-session");

        ToolResult result = childTool.execute(register, context);

        assertFalse(result.isError(), result::getOutput);
        AgentEntry entry = child.queryAgents().get(0);
        assertEquals("subagent", entry.getAgentType());
        assertEquals("parent-session", entry.getParentSessionId());
        assertEquals("tool-transcript-session", entry.getToolSessionId());
        assertEquals("architect", entry.getRoleName());
    }

    @Test
    void sessionsToolUsesProjectLocalCoordinationPresence() throws Exception {
        CoordinationStateManager manager = manager(tempDir, "stdio-session");
        manager.registerAgent("stdio task", null, "codex", 0,
                ProcessHandle.current().pid());
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ToolContext context = new ToolContext(
                "stdio-session", null, permissions, tempDir, new ToolRegistry(mapper));
        ObjectNode params = mapper.createObjectNode();
        params.put("section", "mcp_sessions");

        ToolResult result = new SessionListTool(manager).execute(params, context);

        assertFalse(result.isError(), result::getOutput);
        assertTrue(result.getOutput().contains("PROJECT AGENT SESSIONS"));
        assertTrue(result.getOutput().contains("stdio-session"));
        assertTrue(result.getOutput().contains("stdio task"));
    }

    /** A context like the one the subagent runners build for an in-process child's tool call. */
    private ToolContext subagentContext(String hostSession, String subagentId) {
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ToolContext context = new ToolContext(
                hostSession, null, permissions, tempDir, new ToolRegistry(mapper));
        context.markSupervisedChild();
        context.setCoordinationAgent(subagentId);
        return context;
    }

    @Test
    void hostedSubagentReadsAndAcknowledgesOnlyItsOwnMailbox() throws Exception {
        CoordinationStateManager host = manager(tempDir, "host-session");
        CoordinationStateManager peer = manager(tempDir, "peer-session");
        host.registerAgent("host", null, "claude", 0, ProcessHandle.current().pid());
        String subagent = "subagent-general-4820c328";
        host.registerHostedAgent(subagent, "fix the table", "general", 1);
        EditCoordinatorTool tool = new EditCoordinatorTool(host);
        ToolContext child = subagentContext("host-session", subagent);

        CoordinationMessage forParent = peer.sendMessage("host-session", "request", "for the parent", null);
        peer.sendMessage(subagent, "request", "for the subagent", null);

        ObjectNode read = mapper.createObjectNode();
        read.put("action", "read_messages");
        ToolResult childRead = tool.execute(read, child);
        assertTrue(childRead.getOutput().contains("for the subagent"), childRead.getOutput());
        assertFalse(childRead.getOutput().contains("for the parent"), childRead.getOutput());

        ObjectNode ackParent = mapper.createObjectNode();
        ackParent.put("action", "ack_message");
        ackParent.put("message_id", forParent.getMessageId());
        assertTrue(tool.execute(ackParent, child).isError(),
                "a subagent must not acknowledge its parent's mail");

        ObjectNode ackAll = mapper.createObjectNode();
        ackAll.put("action", "ack_all");
        assertEquals(1, tool.execute(ackAll, child).getMetadata().get("count"));
        assertTrue(host.readMessages(subagent, 20).isEmpty());
        assertEquals(List.of(forParent.getMessageId()),
                host.readMessages(20).stream().map(CoordinationMessage::getMessageId).toList(),
                "the parent's mail stays for the parent");
    }

    @Test
    void hostedSubagentIsAddressableWhileItRunsAndKeepsMailAfterwards() throws Exception {
        CoordinationStateManager host = manager(tempDir, "host-run");
        CoordinationStateManager peer = manager(tempDir, "peer-run");
        String subagent = "subagent-general-abcd1234";
        host.registerHostedAgent(subagent, "task", "general", 1);

        assertTrue(peer.queryAgents().stream().anyMatch(a -> subagent.equals(a.getSessionId())));
        assertEquals(subagent, peer.resolveAgentSessionId("subagent-general-abcd"));
        assertEquals(subagent, peer.resolveMailTarget(subagent),
                "a hosted subagent's mail is not redirected to its host");

        host.deregisterHostedAgent(subagent);
        assertTrue(peer.queryAgents().stream().noneMatch(a -> subagent.equals(a.getSessionId())));
        peer.sendMessage(subagent, "request", "read this when you resume", null);
        assertEquals(1, host.readMessages(subagent, 20).size(),
                "mail sent between runs waits for the next run");
    }

    @Test
    void subagentSendsAndBroadcastsUnderItsOwnIdentity() throws Exception {
        CoordinationStateManager host = manager(tempDir, "host-send");
        CoordinationStateManager peer = manager(tempDir, "peer-send");
        host.registerAgent("host", null, "claude", 0, ProcessHandle.current().pid());
        peer.registerAgent("peer", null, "codex", 0, ProcessHandle.current().pid());
        String subagent = "subagent-general-5e5e5e5e";
        host.registerHostedAgent(subagent, "task", "general", 1);
        EditCoordinatorTool tool = new EditCoordinatorTool(host);
        ToolContext child = subagentContext("host-send", subagent);

        ObjectNode send = mapper.createObjectNode();
        send.put("action", "send_message");
        send.put("target_session_id", "peer-send");
        send.put("message", "done with R1");
        assertFalse(tool.execute(send, child).isError());
        CoordinationMessage received = peer.readMessages(20).get(0);
        assertEquals(subagent, received.getSenderSessionId(), "a reply must reach the subagent");
        assertEquals(1L, received.getSequence());
        assertEquals(1L, host.sendMessage("peer-send", "notice", "host's own", null).getSequence(),
                "the host and its subagent count their sends separately");

        ObjectNode broadcast = mapper.createObjectNode();
        broadcast.put("action", "broadcast_message");
        broadcast.put("message", "heads up");
        assertFalse(tool.execute(broadcast, child).isError());
        assertTrue(host.readMessages(20).stream().anyMatch(m -> "heads up".equals(m.getMessage())),
                "the host is one of the subagent's peers");
        assertTrue(peer.readMessages(20).stream().anyMatch(m -> "heads up".equals(m.getMessage())));
        assertTrue(host.readMessages(subagent, 20).isEmpty(), "a broadcast never comes back to its sender");
    }

    @Test
    void messageStatusResolvesTheShortIdListingsPrint() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "short-sender");
        CoordinationStateManager recipient = manager(tempDir, "short-recipient");
        CoordinationMessage delivered = sender.sendMessage("short-recipient", "request", "rebase", null);
        String shortId = delivered.getMessageId().substring(0, 8);

        CoordinationStateManager.MessageReceipt pending = sender.messageStatus(shortId);
        assertEquals(CoordinationStateManager.ReceiptState.PENDING, pending.state());
        assertEquals(delivered.getMessageId(), pending.messageId());

        assertTrue(recipient.acknowledgeMessage(delivered.getMessageId()));
        CoordinationStateManager.MessageReceipt taken = sender.messageStatus(shortId);
        assertEquals(CoordinationStateManager.ReceiptState.ACKNOWLEDGED, taken.state(),
                "a short id must also find the message in the ack journal");
        assertEquals(delivered.getMessageId(), taken.messageId());

        assertEquals(CoordinationStateManager.ReceiptState.UNKNOWN,
                sender.messageStatus("ffffffff").state());
    }

    @Test
    void mailboxMandateGatesASubagentOnItsOwnMailOnly() throws Exception {
        CoordinationStateManager host = manager(tempDir, "host-mandate");
        CoordinationStateManager peer = manager(tempDir, "peer-mandate");
        String subagent = "subagent-general-77777777";

        peer.sendMessage("host-mandate", "request", "for the parent", null);
        assertNull(CoordinationMessageMandate.evaluate("read", "{}", host, subagent),
                "the parent's pending mail must not stop its subagent");
        assertNotNull(CoordinationMessageMandate.evaluate("read", "{}", host),
                "the parent itself is still stopped by its own mail");

        peer.sendMessage(subagent, "request", "for the subagent", null);
        assertNotNull(CoordinationMessageMandate.evaluate("read", "{}", host, subagent));
        assertNull(CoordinationMessageMandate.evaluate("edit_coordinator",
                "{\"action\":\"read_messages\"}", host, subagent), "draining stays allowed");
    }

    @Test
    void topicBroadcastReachesOnlySubscribersAndCheapModeNeverBlocks() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "topic-sender");
        CoordinationStateManager subscriber = manager(tempDir, "topic-subscriber");
        CoordinationStateManager bystander = manager(tempDir, "topic-bystander");
        sender.registerAgent("sender", null, "codex", 0, ProcessHandle.current().pid());
        subscriber.registerAgent("subscriber", null, "claude", 0, ProcessHandle.current().pid());
        bystander.registerAgent("bystander", null, "qwen", 0, ProcessHandle.current().pid());

        assertEquals(List.of("build", "crawl"),
                subscriber.subscribeTopics("topic-subscriber", List.of("build", "crawl")));

        List<CoordinationMessage> delivered = sender.broadcastToTopic(
                "topic-sender", "build", CoordinationMessage.BROADCAST_INFO_KIND,
                "build finished on lane 1", null);
        assertEquals(1, delivered.size(), "only the subscribed peer receives a topic broadcast");
        assertEquals("topic-subscriber", delivered.get(0).getTargetSessionId());
        assertEquals(CoordinationMessage.BROADCAST_INFO_KIND, delivered.get(0).getKind());
        assertTrue(delivered.get(0).isInformational());
        assertNull(CoordinationMessageMandate.evaluate("bash", "{\"command\":\"ls\"}", subscriber),
                "informational broadcast mail must not refuse the recipient's tool calls");
        assertTrue(bystander.readMessages(20).isEmpty(),
                "a peer that never subscribed must not pay for a topic broadcast");
        assertEquals(List.of("build", "crawl"), subscriber.subscribedTopics("topic-subscriber"));
        assertEquals(List.of(), bystander.subscribedTopics("topic-bystander"));

        // A topic-less broadcast keeps reaching every active peer.
        sender.broadcastMessage("notice", "rebuild finished", null);
        assertTrue(bystander.readMessages(20).stream()
                .anyMatch(m -> "rebuild finished".equals(m.getMessage())));
    }

    @Test
    void toolBroadcastTopicAndReadAckPreviewWorkEndToEnd() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "tool-broadcast-sender");
        CoordinationStateManager subscriber = manager(tempDir, "tool-broadcast-subscriber");
        sender.registerAgent("sender", null, "codex", 0, ProcessHandle.current().pid());
        subscriber.registerAgent("subscriber", null, "claude", 0, ProcessHandle.current().pid());

        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        EditCoordinatorTool subscriberTool = new EditCoordinatorTool(subscriber);
        ToolContext subscriberContext = new ToolContext(
                "tool-broadcast-subscriber", null, permissions, tempDir, new ToolRegistry(mapper));

        ObjectNode subscribe = mapper.createObjectNode();
        subscribe.put("action", "subscribe_topics");
        subscribe.putArray("topics").add("build").add("crawl");
        ToolResult subscribed = subscriberTool.execute(subscribe, subscriberContext);
        assertFalse(subscribed.isError(), subscribed::getOutput);
        assertTrue(String.valueOf(subscribed.getOutput()).contains("build"));

        EditCoordinatorTool senderTool = new EditCoordinatorTool(sender);
        ToolContext senderContext = new ToolContext(
                "tool-broadcast-sender", null, permissions, tempDir, new ToolRegistry(mapper));
        ObjectNode broadcast = mapper.createObjectNode();
        broadcast.put("action", "broadcast_message");
        broadcast.put("topic", "build");
        broadcast.put("requires_ack", false);
        broadcast.put("message", "lane 1 free\nfull details elsewhere");
        ToolResult cheap = senderTool.execute(broadcast, senderContext);
        assertFalse(cheap.isError(), cheap::getOutput);
        assertEquals(CoordinationMessage.BROADCAST_INFO_KIND, cheap.getMetadata().get("kind"));

        ObjectNode read = mapper.createObjectNode();
        read.put("action", "read_messages");
        read.put("ack", true);
        read.put("preview", true);
        ToolResult readBack = subscriberTool.execute(read, subscriberContext);
        assertFalse(readBack.isError(), readBack::getOutput);
        String listing = String.valueOf(readBack.getOutput());
        assertTrue(listing.contains("lane 1 free"), "the preview keeps the first line");
        assertFalse(listing.contains("full details elsewhere"), "preview must not carry later lines");
        assertTrue(subscriber.readMessages(20).isEmpty(), "ack=true acknowledged what it returned");
        assertEquals(1, readBack.getMetadata().get("acknowledged"));
    }

    @Test
    void sendMessageDoesNotOweAReplyUnlessTheSenderAsks() throws Exception {
        CoordinationStateManager sender = manager(tempDir, "reply-default-sender");
        CoordinationStateManager recipient = manager(tempDir, "reply-default-recipient");
        EditCoordinatorTool senderTool = new EditCoordinatorTool(sender);
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ToolContext context = new ToolContext(
                "reply-default-sender", null, permissions, tempDir, new ToolRegistry(mapper));

        ObjectNode plain = mapper.createObjectNode();
        plain.put("action", "send_message");
        plain.put("target_session_id", "reply-default-recipient");
        plain.put("message", "fyi only");
        ToolResult sent = senderTool.execute(plain, context);
        assertFalse(sent.isError(), sent::getOutput);
        assertEquals(Boolean.FALSE, sent.getMetadata().get("expectReply"));
        CoordinationMessage received = recipient.readMessages(20).get(0);
        assertFalse(received.requiresReply(), "plain mail must not open a reply obligation");

        recipient.acknowledgeMessage(received.getMessageId());
        assertNull(CoordinationMessageMandate.evaluate("bash", "{\"command\":\"ls\"}", recipient),
                "after acking a no-reply message the recipient owes nothing");

        ObjectNode obligedSend = mapper.createObjectNode();
        obligedSend.put("action", "send_message");
        obligedSend.put("target_session_id", "reply-default-recipient");
        obligedSend.put("message", "now answer me");
        obligedSend.put("expect_reply", true);
        ToolResult obligedSent = senderTool.execute(obligedSend, context);
        assertEquals(Boolean.TRUE, obligedSent.getMetadata().get("expectReply"));
        CoordinationMessage obliged = recipient.readMessages(20).get(0);
        assertTrue(obliged.requiresReply());
        recipient.acknowledgeMessage(obliged.getMessageId());
        assertNotNull(CoordinationMessageMandate.evaluate("bash", "{\"command\":\"ls\"}", recipient),
                "an acked expect_reply message keeps the recipient blocked until it answers");
    }

    private CoordinationStateManager manager(Path workDir, String sessionId) {
        CoordinationStateManager manager = new CoordinationStateManager(workDir, sessionId, mapper);
        managers.add(manager);
        return manager;
    }
}
