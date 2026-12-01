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

import ai.kompile.cli.main.coordination.CoordinationMessage;
import ai.kompile.cli.main.coordination.CoordinationStateManager;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Broadcasts a message to every other active agent on this machine through the
 * edit-coordinator message bus, and absorbs ALL inbound mailbox traffic addressed
 * to this session — broadcasts and ordinary targeted messages alike — into its
 * message queue so each recipient sees it exactly like a queued user message.
 *
 * <p>Sending is one durable {@link CoordinationStateManager#broadcastMessage} call
 * per fire: the mailbox kind is {@link #MESSAGE_KIND}.</p>
 *
 * <p>The receiving bridge polls this session's mailbox, enqueues each message into
 * the session's {@link MessageQueue} (queue display, auto-dequeue and /queue-send
 * all treat it like user input), acknowledges it, reports the arrival, and nudges
 * the idle-dispatch hook so a waiting turn starts without user input. Before the
 * bridge claimed every kind, targeted {@code send_message} traffic had no delivery
 * path at all and silently rotted in the mailbox until its 24h expiry.</p>
 */
public final class AgentBroadcastManager {

    /** Mailbox kind used by /message-broadcast and /loop-broadcast. */
    public static final String MESSAGE_KIND = "message-broadcast";

    /** How often a receiving session scans its mailbox for broadcasts. */
    static final long POLL_MILLIS = 2000;
    private static final int POLL_BATCH = 100;

    private final CoordinationStateManager coordinator;
    private final String sessionId;
    private final ScheduledExecutorService poller;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile Consumer<String> arrivalNotice = notice -> { };
    private volatile Runnable idleWake = () -> { };
    private volatile Predicate<String> wakeSink = wake -> false;
    /** Mail already queued whose acknowledgment waits for the queue to reach disk. */
    private final Set<String> unsaved = ConcurrentHashMap.newKeySet();
    private volatile boolean unsavedReported;

    public AgentBroadcastManager(CoordinationStateManager coordinator, String sessionId) {
        this.coordinator = coordinator;
        this.sessionId = sessionId;
        this.poller = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agent-broadcast-bridge");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Queue the same durable message into every other active agent's mailbox.
     *
     * @throws IllegalArgumentException when the message is blank or too large
     */
    public List<CoordinationMessage> broadcast(String message) {
        return coordinator.broadcastMessage(MESSAGE_KIND, message, sessionId);
    }

    public void startQueueBridge(MessageQueue queue, Consumer<String> notice) {
        startQueueBridge(queue, notice, null);
    }

    /**
     * Where host-raised wakes go: a tool host reporting that a watched process ended, resources
     * freed or an edit lock was released. The sink hands the text to the running turn and
     * returns true; when it declines, the wake is queued like any other message. It runs on
     * the poll thread.
     */
    public void setWakeSink(Predicate<String> sink) {
        this.wakeSink = sink == null ? wake -> false : sink;
    }

    /**
     * Start absorbing all inbound mailbox messages into the message queue.
     * The notice consumer runs on the poll thread; it must only schedule UI work.
     * The idle wake runs on the poll thread after at least one message was queued;
     * it must be self-guarding against a busy turn.
     */
    public void startQueueBridge(MessageQueue queue, Consumer<String> notice, Runnable idleWake) {
        if (notice != null) this.arrivalNotice = notice;
        this.idleWake = idleWake == null ? () -> { } : idleWake;
        poller.scheduleWithFixedDelay(() -> drainBroadcasts(queue),
                POLL_MILLIS, POLL_MILLIS, TimeUnit.MILLISECONDS);
    }

    /** One manual drain pass now; also used right after start to catch up on restarts. */
    public void drainNow(MessageQueue queue) {
        drainBroadcasts(queue);
    }

    private void drainBroadcasts(MessageQueue queue) {
        if (closed.get() || queue == null) return;
        List<CoordinationMessage> pending;
        try {
            pending = coordinator.readMessages(POLL_BATCH);
        } catch (RuntimeException failure) {
            return; // next tick retries; a mailbox hiccup must not break the session
        }
        boolean deliveredAny = false;
        Set<String> seen = new HashSet<>();
        for (CoordinationMessage message : pending) {
            String id = message.getMessageId();
            seen.add(id);
            String content = message.getMessage() == null ? "" : message.getMessage().strip();
            boolean broadcast = MESSAGE_KIND.equalsIgnoreCase(message.getKind())
                    || CoordinationMessage.BROADCAST_INFO_KIND.equalsIgnoreCase(message.getKind());
            // Queued on an earlier pass while the queue could not be saved: nothing is left to
            // do with it but acknowledge it once the queue is on disk.
            boolean heldBack = unsaved.contains(id);
            // A wake enters the running turn when the chat takes it. A peer activity report is
            // shown but never queued: queued input starts a model turn in every idle chat.
            boolean handedToTurn = !heldBack && !content.isEmpty() && message.isWake() && offerWake(content);
            boolean queued = !heldBack && !content.isEmpty() && !handedToTurn && !message.isInformational();
            if (queued) {
                // A declined wake is a system event, not agent mail: it carries no envelope.
                queue.enqueue(message.isWake() ? content : envelope(message, content));
                deliveredAny = true;
            }
            // Until the queue is on disk the mailbox holds the only durable copy, so the message
            // stays there: a chat that dies first leaves it for the next chat on this session.
            if ((queued || heldBack) && !queue.ensureSaved()) {
                unsaved.add(id);
                reportUnsaved(queue.saveFailure());
            } else {
                unsaved.remove(id);
                coordinator.acknowledgeMessage(id);
            }
            if (!heldBack && !content.isEmpty() && !handedToTurn) {
                String notice = "  📨 "
                        + (broadcast ? "Broadcast" : "Message (kind=" + message.getKind() + ")")
                        + " from "
                        + (message.getSenderSessionId() == null ? "another agent"
                        : message.getSenderSessionId())
                        + (queued ? " queued: " : ": ")
                        + truncate(content, queued ? 60 : 200);
                try {
                    arrivalNotice.accept(notice);
                } catch (RuntimeException ignored) {
                    // A disposed view must never break the drain.
                }
            }
        }
        unsaved.retainAll(seen);
        if (unsaved.isEmpty()) unsavedReported = false;
        if (deliveredAny) {
            try {
                idleWake.run();
            } catch (RuntimeException ignored) {
                // A wake failure must never break the drain.
            }
        }
    }

    /** Said once per outage: a save failure is otherwise invisible until a restart loses the queue. */
    private void reportUnsaved(String reason) {
        if (unsavedReported) return;
        unsavedReported = true;
        try {
            arrivalNotice.accept("  ! Queued messages could not be saved (" + reason
                    + "); they stay in the mailbox until they can be");
        } catch (RuntimeException ignored) {
            // A disposed view must never break the drain.
        }
    }

    private boolean offerWake(String content) {
        try {
            return wakeSink.test(content);
        } catch (RuntimeException unavailable) {
            return false; // queued instead, so the wake is never dropped
        }
    }

    /**
     * What the model sees for a queued message: who sent it, its id, and how to answer. The bare
     * text left the model no way to tell agent mail from user input, nor whom to reply to.
     */
    static String envelope(CoordinationMessage message, String content) {
        String sender = message.getSenderSessionId() == null || message.getSenderSessionId().isBlank()
                ? null : message.getSenderSessionId();
        StringBuilder sb = new StringBuilder("[Agent message ").append(message.getMessageId())
                .append(" from ").append(sender == null ? "another agent" : sender)
                .append(", kind=").append(message.getKind());
        // A broadcast carries its sender's session as a return address in replyTo; only a
        // different id names a message this one answers.
        if (message.getReplyTo() != null && !message.getReplyTo().equals(sender)) {
            sb.append(", replying to ").append(message.getReplyTo());
        }
        sb.append("]\n").append(content);
        if (message.requiresReply() && sender != null) {
            sb.append("\n[Reply expected: answer with edit_coordinator action=send_message target_session_id=")
                    .append(sender).append(" reply_to=").append(message.getMessageId())
                    .append(" message=<your answer>. Your tool calls are refused until you do.]");
        }
        return sb.toString();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, Math.max(1, max - 1)) + "…";
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        poller.shutdownNow();
    }
}
