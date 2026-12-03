/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import java.util.Objects;

/**
 * One block of an ACP prompt besides its text: an image, or a text file embedded as a
 * resource. agy takes each only when its {@code promptCapabilities} advertise it.
 */
public sealed interface AcpContent {

    /** An image as base64 bytes ({@code promptCapabilities.image}). */
    record Image(String mimeType, String base64Data) implements AcpContent {
        public Image {
            Objects.requireNonNull(mimeType, "mimeType");
            Objects.requireNonNull(base64Data, "base64Data");
        }
    }

    /** A text file's content under its URI ({@code promptCapabilities.embeddedContext}). */
    record TextResource(String uri, String mimeType, String text) implements AcpContent {
        public TextResource {
            Objects.requireNonNull(uri, "uri");
            Objects.requireNonNull(text, "text");
        }
    }
}
