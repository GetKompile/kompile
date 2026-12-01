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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Set;

/**
 * Immutable message exchanged through the project-local coordination mailbox.
 * Messages remain pending until the recipient explicitly acknowledges them.
 */
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class CoordinationMessage {

    public static final int CURRENT_SCHEMA_VERSION = 1;

    /** Kind of the notice a session delivers to a sender whose message expired unread. */
    public static final String EXPIRY_NOTICE_KIND = "expiry.notice";

    /**
     * Kind of a {@code broadcast_message requires_ack=false} delivery: the recipient's bridge
     * shows it and acknowledges it without queueing a model turn, so unrelated agents never
     * pay for it beyond one notice line.
     */
    public static final String BROADCAST_INFO_KIND = "broadcast.info";

    /** Kinds that only report peer activity; they never ask the recipient to stop and act. */
    public static final Set<String> INFORMATIONAL_KINDS =
            Set.of("activity.intent", "activity.complete", "activity.blocked",
                    BROADCAST_INFO_KIND, EXPIRY_NOTICE_KIND);

    /** Kind prefix of host-raised wakes: a watched process ended, resources freed, a lock was released. */
    public static final String WAKE_KIND_PREFIX = "wake.";

    @JsonProperty("schemaVersion")
    private int schemaVersion;

    @JsonProperty("messageId")
    private String messageId;

    @JsonProperty("senderSessionId")
    private String senderSessionId;

    @JsonProperty("targetSessionId")
    private String targetSessionId;

    @JsonProperty("kind")
    private String kind;

    @JsonProperty("message")
    private String message;

    @JsonProperty("replyTo")
    private String replyTo;

    @JsonProperty("sentAt")
    private Instant sentAt;

    @JsonProperty("expiresAt")
    private Instant expiresAt;

    /**
     * This sender's count of messages to this target, starting at 1. A recipient that sees a
     * number skipped knows an earlier message never reached it. Null on messages written by a
     * version that did not number them.
     */
    @JsonProperty("sequence")
    private Long sequence;

    /**
     * The sender expects an answer: once the recipient acknowledges this message it owes a
     * {@code send_message} with {@code reply_to} set to this id, and its tool calls stay
     * blocked until it sends one. Null (older writers) means no reply is expected.
     */
    @JsonProperty("expectReply")
    private Boolean expectReply;

    public CoordinationMessage(String messageId, String senderSessionId,
                               String targetSessionId, String kind, String message,
                               String replyTo, Instant sentAt, Instant expiresAt) {
        this.schemaVersion = CURRENT_SCHEMA_VERSION;
        this.messageId = messageId;
        this.senderSessionId = senderSessionId;
        this.targetSessionId = targetSessionId;
        this.kind = kind;
        this.message = message;
        this.replyTo = replyTo;
        this.sentAt = sentAt;
        this.expiresAt = expiresAt;
    }

    public boolean isExpired() {
        return expiresAt != null && Instant.now().isAfter(expiresAt);
    }

    @JsonIgnore
    public boolean isInformational() {
        return kind != null && INFORMATIONAL_KINDS.contains(kind);
    }

    @JsonIgnore
    public boolean isWake() {
        return kind != null && kind.startsWith(WAKE_KIND_PREFIX);
    }

    /** Whether acknowledging this message leaves its recipient owing the sender a reply. */
    @JsonIgnore
    public boolean requiresReply() {
        return Boolean.TRUE.equals(expectReply) && !isInformational() && !isWake();
    }
}
