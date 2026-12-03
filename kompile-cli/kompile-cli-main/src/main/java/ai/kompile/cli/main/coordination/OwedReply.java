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

import java.time.Instant;

/**
 * A reply a mailbox owes: it acknowledged {@code messageId}, which expects an answer, and has
 * not sent a {@code send_message} with {@code reply_to=messageId} yet.
 *
 * @param mailbox         the mailbox that acknowledged the message and owes the reply
 * @param senderSessionId where the reply goes
 * @param excerpt         the start of the message, so the owner knows what it is answering
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OwedReply(String messageId, String mailbox, String senderSessionId, String kind,
                        String excerpt, Instant ackedAt) { }
