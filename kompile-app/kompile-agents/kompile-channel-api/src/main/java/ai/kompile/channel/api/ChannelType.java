/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.channel.api;

/**
 * Behavioral type of a channel connection.
 *
 * <ul>
 *   <li>{@link #RESPOND} — default behavior: inbound messages respond directly in the channel
 *       conversation (or into an explicitly attached {@code sessionId}).</li>
 *   <li>{@link #USER_SESSIONS} — automatically creates or reuses a separate named Kompile harness
 *       session per inbound sender ({@code from} / username), optionally filtered or aliased via
 *       the {@code sessionUserNames} setting.</li>
 * </ul>
 */
public enum ChannelType {
    RESPOND,
    USER_SESSIONS
}
