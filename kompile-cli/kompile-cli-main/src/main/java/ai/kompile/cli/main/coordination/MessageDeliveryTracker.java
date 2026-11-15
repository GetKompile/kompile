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

package ai.kompile.cli.main.coordination;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * Delivery guarantees an agent's mail gets on top of the durable mailbox.
 *
 * <p>Sender side, {@code outbox/<messageId>.json}: a message an agent sent that is not settled.
 * While nobody acknowledges it, it is retried {@link #MAX_RETRIES} times with backoff — each
 * retry resolves the recipient again and moves the message to the mailbox that session is
 * read from now (a tool host that restarted, or a chat whose bridge came up). When the last
 * retry is not acknowledged either, the sender is woken. A message that expects a reply stays
 * tracked after its ack; when no reply comes within {@link #REPLY_DEADLINE}, the sender is
 * woken again.</p>
 *
 * <p>Recipient side, {@code owed-replies/<messageId>.json}: a message the recipient
 * acknowledged that expects an answer. {@code CoordinationMessageMandate} refuses the
 * recipient's tool calls until it sends a {@code send_message} with {@code reply_to} set.</p>
 *
 * <p>Only the JVM that speaks for a record's sender sweeps it, so retries and wakes are never
 * doubled. A failure here is reported and never fails the send or the ack it rides on.</p>
 */
final class MessageDeliveryTracker {

    /** Retries of an unacknowledged message before its sender is woken. */
    static final int MAX_RETRIES = 3;
    /** Wait before the first retry; each later wait doubles, up to {@link #MAX_RETRY_INTERVAL}. */
    static final Duration FIRST_RETRY = Duration.ofSeconds(30);
    static final Duration MAX_RETRY_INTERVAL = Duration.ofSeconds(120);
    /** How long a sender waits for the reply to an acknowledged message before it is woken. */
    static final Duration REPLY_DEADLINE = Duration.ofMinutes(10);
    /** An obligation nobody settled lapses with the message lifetime. */
    static final Duration OWED_REPLY_TTL = Duration.ofHours(24);
    /** Kind of the mail that tells a sender without a chat bridge that its message never arrived. */
    static final String UNDELIVERED_KIND = "mail.undelivered";
    /** Kind of the mail that tells a sender without a chat bridge that no reply came. */
    static final String NO_REPLY_KIND = "mail.no-reply";
    private static final int EXCERPT_CHARS = 600;

    /** One sent message the sender still waits on. */
    @Data
    @NoArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    static final class Outbound {
        private String messageId;
        private String senderSessionId;
        /** The recipient as the sender named it; resolved again on every retry. */
        private String requestedTarget;
        /** The mailbox the message is in now. */
        private String mailbox;
        private String kind;
        private Instant sentAt;
        private Instant expiresAt;
        private boolean expectReply;
        private int retries;
        private Instant nextCheckAt;
    }

    private final CoordinationStateManager manager;
    private final ObjectMapper mapper;
    private final Path outboxDir;
    private final Path owedDir;

    MessageDeliveryTracker(CoordinationStateManager manager, ObjectMapper mapper, Path coordinationDir) {
        this.manager = manager;
        this.mapper = mapper;
        this.outboxDir = coordinationDir.resolve("outbox");
        this.owedDir = owedDirectory(coordinationDir);
    }

    /** Start tracking {@code sent}, which {@code requestedTarget} named and its mailbox now holds. */
    void track(CoordinationMessage sent, String requestedTarget, Instant now) {
        Outbound record = new Outbound();
        record.setMessageId(sent.getMessageId());
        record.setSenderSessionId(sent.getSenderSessionId());
        record.setRequestedTarget(requestedTarget == null || requestedTarget.isBlank()
                ? sent.getTargetSessionId() : requestedTarget.trim());
        record.setMailbox(sent.getTargetSessionId());
        record.setKind(sent.getKind());
        record.setSentAt(sent.getSentAt());
        record.setExpiresAt(sent.getExpiresAt());
        record.setExpectReply(sent.requiresReply());
        record.setNextCheckAt(now.plus(FIRST_RETRY));
        try {
            manager.ensurePrivateDirectory(outboxDir);
            manager.writeJsonAtomically(outboxFile(sent.getMessageId()), record);
        } catch (IOException | RuntimeException e) {
            manager.warn("[Coordination] Warning: message " + sent.getMessageId()
                    + " was sent but will not be retried: " + e.getMessage());
        }
    }

    /** {@code mailbox} acknowledged {@code acked}; when it expects an answer, the mailbox now owes one. */
    void owe(String mailbox, CoordinationMessage acked, Instant now) {
        if (!acked.requiresReply()) return;
        String body = acked.getMessage() == null ? "" : acked.getMessage().strip();
        String excerpt = body.length() <= EXCERPT_CHARS ? body : body.substring(0, EXCERPT_CHARS) + "…";
        OwedReply owed = new OwedReply(acked.getMessageId(), mailbox, acked.getSenderSessionId(),
                acked.getKind(), excerpt, now);
        try {
            manager.ensurePrivateDirectory(owedDir);
            manager.writeJsonAtomically(owedFile(acked.getMessageId()), owed);
        } catch (IOException | RuntimeException e) {
            manager.warn("[Coordination] Warning: could not record the reply owed for message "
                    + acked.getMessageId() + ": " + e.getMessage());
        }
    }

    /** A reply to {@code messageId} was sent: its recipient owes nothing and its sender stops waiting. */
    void replied(String messageId) {
        try {
            Files.deleteIfExists(owedFile(messageId));
            Files.deleteIfExists(outboxFile(messageId));
        } catch (IOException | RuntimeException e) {
            manager.warn("[Coordination] Warning: could not settle the reply to message "
                    + messageId + ": " + e.getMessage());
        }
    }

    /** Replies {@code mailboxes} owe, oldest first. Lapsed obligations are dropped on the way. */
    List<OwedReply> owedReplies(Collection<String> mailboxes, Instant now) {
        try {
            return readOwedReplies(owedDir, mapper, mailboxes, now, true);
        } catch (IOException e) {
            manager.warn("[Coordination] Warning: could not list owed replies: " + e.getMessage());
            return List.of();
        }
    }

    /**
     * Read the replies {@code mailboxes} owe from {@code owedDir}, oldest first, ignoring lapsed
     * ones (and deleting them when {@code dropLapsed}). Used without a manager by the provider
     * hook, which checks every native tool call and must stay cheap.
     */
    static List<OwedReply> readOwedReplies(Path owedDir, ObjectMapper mapper, Collection<String> mailboxes,
                                           Instant now, boolean dropLapsed) throws IOException {
        if (mailboxes.isEmpty() || !Files.isDirectory(owedDir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<OwedReply> owed = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(owedDir, "*.json")) {
            for (Path file : files) {
                try {
                    OwedReply reply = mapper.readValue(file.toFile(), OwedReply.class);
                    if (reply.ackedAt() != null && now.isAfter(reply.ackedAt().plus(OWED_REPLY_TTL))) {
                        if (dropLapsed) Files.deleteIfExists(file);
                    } else if (mailboxes.contains(reply.mailbox())) {
                        owed.add(reply);
                    }
                } catch (IOException | RuntimeException unreadable) {
                    // A record being replaced or one that is damaged; the next read tries again.
                }
            }
        }
        owed.sort(Comparator.comparing(OwedReply::ackedAt, Comparator.nullsLast(Comparator.naturalOrder())));
        return List.copyOf(owed);
    }

    /** Where the owed-reply records of a project's coordination directory live. */
    static Path owedDirectory(Path coordinationDir) {
        return coordinationDir.resolve("owed-replies");
    }

    /** Retry, settle or report every tracked message one of {@code senders} sent. */
    void sweep(Set<String> senders, Instant now) {
        if (!Files.isDirectory(outboxDir, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(outboxDir, "*.json")) {
            stream.forEach(files::add);
        } catch (IOException e) {
            manager.warn("[Coordination] Warning: could not list the message outbox: " + e.getMessage());
            return;
        }
        for (Path file : files) {
            Outbound record;
            try {
                record = mapper.readValue(file.toFile(), Outbound.class);
            } catch (IOException | RuntimeException unreadable) {
                continue;
            }
            if (record.getMessageId() == null || !senders.contains(record.getSenderSessionId())) continue;
            try {
                settle(record, file, now);
            } catch (IOException | RuntimeException e) {
                manager.warn("[Coordination] Warning: could not follow up message "
                        + record.getMessageId() + ": " + e.getMessage());
            }
        }
    }

    private void settle(Outbound record, Path file, Instant now) throws IOException {
        CoordinationStateManager.MessageReceipt receipt = manager.messageStatus(record.getMessageId());
        switch (receipt.state()) {
            case PENDING -> {
                if (record.getNextCheckAt() != null && now.isBefore(record.getNextCheckAt())) return;
                if (record.getRetries() >= MAX_RETRIES) {
                    wakeSender(record, false, undeliveredText(record));
                    Files.deleteIfExists(file);
                    return;
                }
                retry(record);
                record.setRetries(record.getRetries() + 1);
                record.setNextCheckAt(now.plus(retryInterval(record.getRetries())));
                manager.writeJsonAtomically(file, record);
            }
            case ACKNOWLEDGED -> {
                if (!record.isExpectReply()) {
                    Files.deleteIfExists(file);
                    return;
                }
                Instant acked = receipt.ackedAt() == null ? now : receipt.ackedAt();
                if (now.isBefore(acked.plus(REPLY_DEADLINE))) return;
                wakeSender(record, true, noReplyText(record, acked));
                Files.deleteIfExists(file);
            }
            // An expired message already mailed its sender an expiry notice; an unknown one is gone.
            case EXPIRED, UNKNOWN -> Files.deleteIfExists(file);
        }
    }

    /** Wait after the {@code retries}-th retry: doubling from {@link #FIRST_RETRY}, capped. */
    static Duration retryInterval(int retries) {
        Duration wait = FIRST_RETRY.multipliedBy(1L << Math.min(retries, 10));
        return wait.compareTo(MAX_RETRY_INTERVAL) > 0 ? MAX_RETRY_INTERVAL : wait;
    }

    /** Deliver the message again to wherever its recipient is read from now. */
    private void retry(Outbound record) {
        String resolved;
        try {
            resolved = manager.resolveMailTarget(manager.resolveAgentSessionId(record.getRequestedTarget()));
        } catch (IllegalArgumentException ambiguous) {
            resolved = record.getMailbox();
        }
        if (!resolved.equals(record.getMailbox())
                && manager.moveMessage(record.getMessageId(), record.getMailbox(), resolved)) {
            record.setMailbox(resolved);
        }
        manager.warn("[Coordination] Message " + shortId(record.getMessageId()) + " to "
                + record.getMailbox() + " not acknowledged yet; retry " + (record.getRetries() + 1)
                + "/" + MAX_RETRIES + ".");
    }

    /**
     * Tell the sender. A sender with a chat bridge gets a wake that enters its model turn; any
     * other gets mail its tool-call mandate makes it read before its next call.
     */
    private void wakeSender(Outbound record, boolean noReply, String text) {
        String target = manager.resolveMailTarget(record.getSenderSessionId());
        String kind = manager.isBridgedChat(target)
                ? CoordinationMessage.WAKE_KIND_PREFIX + (noReply ? "mail-no-reply" : "mail-undelivered")
                : (noReply ? NO_REPLY_KIND : UNDELIVERED_KIND);
        try {
            manager.sendMessage(target, kind, text, null);
        } catch (IOException | IllegalArgumentException e) {
            manager.warn("[Coordination] Warning: could not tell " + target + " about message "
                    + record.getMessageId() + ": " + e.getMessage());
        }
        manager.warn("[Coordination] " + text);
    }

    private String undeliveredText(Outbound record) {
        boolean active = manager.queryAgents().stream()
                .anyMatch(agent -> record.getMailbox().equals(agent.getSessionId()));
        return "Your message " + record.getMessageId() + " (kind=" + record.getKind() + ") to "
                + record.getMailbox() + " was not acknowledged after " + MAX_RETRIES + " retries. "
                + (active ? "That session is registered but is not reading its mail."
                          : "No active session is registered as " + record.getMailbox() + ".")
                + " It stays in their mailbox until "
                + (record.getExpiresAt() == null ? "it expires" : record.getExpiresAt()) + ". "
                + "Send it to another session (edit_coordinator action=query_agents), "
                + "broadcast it, or continue without it.";
    }

    private static String noReplyText(Outbound record, Instant acked) {
        return "Your message " + record.getMessageId() + " (kind=" + record.getKind() + ") to "
                + record.getMailbox() + " was acknowledged at " + acked + " but no reply arrived within "
                + REPLY_DEADLINE.toMinutes() + " minutes. Follow up with edit_coordinator "
                + "action=send_message target_session_id=" + record.getMailbox()
                + ", or continue without the answer.";
    }

    private Path outboxFile(String messageId) {
        return outboxDir.resolve(messageId + ".json");
    }

    private Path owedFile(String messageId) {
        return owedDir.resolve(messageId + ".json");
    }

    private static String shortId(String id) {
        return id.length() <= 8 ? id : id.substring(0, 8);
    }
}
