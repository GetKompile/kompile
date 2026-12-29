/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.channel.api;

/** Requests an outbound connection test or harness channel delivery. */
public record ChannelTestRequest(String target, String message, String subject) {

    public ChannelTestRequest(String target, String message) {
        this(target, message, null);
    }
}
