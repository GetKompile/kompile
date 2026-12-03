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

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.main.coordination.CoordinationMessage;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.OwedReply;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Deterministic pre-execution enforce call for edit-coordinator mailbox messages.
 *
 * <p>While this session's coordination mailbox holds undelivered messages, every tool
 * call is refused except the mailbox-draining {@code edit_coordinator} actions, so the
 * agent stops what it is doing, reads the pending messages, and acknowledges each one
 * before resuming. A message that expects a reply keeps the calls refused after its ack,
 * until the agent answers it with {@code send_message reply_to=<id>}. Message delivery is
 * durable but does not wake an externally owned turn on its own; this mandate is the
 * enforcement that turns "delivered" into "handled" at the next tool-call boundary.</p>
 *
 * <p>Like {@link ShellMandatePolicy}, this runs before any judge and never depends on
 * an LLM. A failed mailbox read fails OPEN so a coordination storage hiccup cannot
 * brick the session; a refused call fails CLOSED (same as the shell mandate hook).</p>
 */
public final class CoordinationMessageMandate {

    private static final ObjectMapper ARGS_MAPPER = new ObjectMapper();

    /**
     * edit_coordinator actions that drain or answer the session mailbox and therefore
     * stay allowed while a mandate is pending. Everything else — including non-message
     * edit_coordinator actions — is refused until the mailbox is empty.
     */
    private static final Set<String> MAILBOX_ACTIONS = Set.of(
            "read_messages", "ack_message", "ack_all", "send_message", "broadcast_message",
            "message_status");

    private CoordinationMessageMandate() { }

    /**
     * Return a BLOCK mandate while this session's mailbox holds pending messages and the
     * proposed call is not a mailbox-draining one, or {@code null} when the call may
     * proceed (no coordinator, empty mailbox, mailbox read failure, or drain call).
     */
    public static EnforcerToolCallDecision evaluate(String toolName, String serializedArgs,
                                                    CoordinationStateManager coordinator) {
        return evaluate(toolName, serializedArgs, coordinator, null);
    }

    /**
     * {@link #evaluate(String, String, CoordinationStateManager)} for the mailbox of
     * {@code mailbox}: an in-process subagent's own, which its edit_coordinator calls drain.
     * Null or blank means the coordinator's own session mailbox.
     */
    public static EnforcerToolCallDecision evaluate(String toolName, String serializedArgs,
                                                    CoordinationStateManager coordinator,
                                                    String mailbox) {
        if (coordinator == null) return null;

        List<CoordinationMessage> pending;
        List<OwedReply> owed;
        try {
            pending = coordinator.readMessages(mailbox, 20);
            owed = coordinator.owedReplies(mailbox);
        } catch (RuntimeException failure) {
            return null;
        }
        // Peer activity reports ask nothing of this agent; only mail that needs handling stops it.
        pending = pending.stream().filter(message -> !message.isInformational()).toList();
        if (pending.isEmpty() && owed.isEmpty()) return null;
        if (isMailboxDrainCall(toolName, serializedArgs)) return null;
        if (pending.isEmpty()) return owedReplyMandate(owed);

        String messageIdList = mailboxSummary(pending);
        String reason = pending.size() + " pending edit-coordinator message(s) not acknowledged";
        String correction = "STOP your current task. " + pending.size()
                + " coordination message(s) are waiting in this session's mailbox and must be\n"
                + "read and acknowledged before any other tool call is permitted:\n"
                + "1. edit_coordinator action=read_messages\n"
                + "2. edit_coordinator action=ack_message message_id=<id> for EVERY message\n"
                + "   (or action=ack_all to clear the whole mailbox in one call)\n"
                + "3. Answer every message marked \"reply expected\": edit_coordinator action=send_message\n"
                + "   target_session_id=<from> reply_to=<id> message=<your answer>. Tool calls stay\n"
                + "   blocked until each is answered; a short reply saying what you will do is enough.\n"
                + "4. Resume the task you were on.\n"
                + "Pending: " + messageIdList
                + (owed.isEmpty() ? "" : "\nReplies already owed: " + owedSummary(owed));
        return new EnforcerToolCallDecision(EnforcerToolCallDecision.Action.BLOCK,
                reason, List.of(reason), correction, null);
    }

    /**
     * The owed-reply part of the mandate alone, for a caller that has no coordinator: the
     * provider's pre-tool hook, which gates native tools (Read, Edit, …) that never pass
     * through a Kompile tool host. Null when nothing is owed or the call is the reply.
     */
    public static EnforcerToolCallDecision evaluateOwedReplies(String toolName, String serializedArgs,
                                                               List<OwedReply> owed) {
        if (owed == null || owed.isEmpty() || isMailboxDrainCall(toolName, serializedArgs)) return null;
        return owedReplyMandate(owed);
    }

    /** Every message is acknowledged, but some that expect an answer have not been answered. */
    private static EnforcerToolCallDecision owedReplyMandate(List<OwedReply> owed) {
        String reason = owed.size() + " coordination message(s) acknowledged but not answered";
        StringBuilder correction = new StringBuilder("STOP your current task. ")
                .append(owed.size())
                .append(" agent message(s) you acknowledged expect a reply, and no other tool call is\n")
                .append("permitted until you send one for each. A short answer saying what you will do\n")
                .append("is enough; send the full result later. Reply with:\n");
        for (OwedReply reply : owed) {
            correction.append("- edit_coordinator action=send_message target_session_id=")
                    .append(reply.senderSessionId())
                    .append(" reply_to=").append(reply.messageId())
                    .append(" message=<your answer>\n")
                    .append("    they wrote (kind=").append(reply.kind()).append("): ")
                    .append(reply.excerpt() == null ? "" : reply.excerpt().replace("\n", "\n    "))
                    .append("\n");
        }
        correction.append("Then resume the task you were on.");
        return new EnforcerToolCallDecision(EnforcerToolCallDecision.Action.BLOCK,
                reason, List.of(reason), correction.toString(), null);
    }

    private static String owedSummary(List<OwedReply> owed) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < owed.size(); i++) {
            OwedReply reply = owed.get(i);
            if (i > 0) sb.append("; ");
            sb.append(reply.messageId()).append(" (to=").append(reply.senderSessionId()).append(")");
        }
        return sb.toString();
    }

    /**
     * True when the call is {@code edit_coordinator} with a mailbox-draining action.
     * A call without a readable action is NOT a drain call, so it stays blocked.
     */
    static boolean isMailboxDrainCall(String toolName, String serializedArgs) {
        if (!"edit_coordinator".equals(JudgeToolPolicy.canonicalToolName(toolName))) {
            return false;
        }
        JsonNode args = parseArgs(serializedArgs);
        if (args == null || !args.isObject()) return false;
        JsonNode action = args.get("action");
        return action != null && action.isTextual()
                && MAILBOX_ACTIONS.contains(action.asText().trim().toLowerCase(Locale.ROOT));
    }

    private static JsonNode parseArgs(String serializedArgs) {
        if (serializedArgs == null || serializedArgs.isBlank()) return null;
        try {
            return ARGS_MAPPER.readTree(serializedArgs);
        } catch (Exception e) {
            return null;
        }
    }

    private static String mailboxSummary(List<CoordinationMessage> pending) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pending.size(); i++) {
            CoordinationMessage message = pending.get(i);
            if (i > 0) sb.append("; ");
            sb.append(message.getMessageId())
                    .append(" (from=").append(message.getSenderSessionId())
                    .append(", kind=").append(message.getKind())
                    .append(message.requiresReply() ? ", reply expected" : "").append(")");
        }
        return sb.toString();
    }
}
