/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import java.util.Arrays;
import java.util.Locale;

/**
 * Standardized v1 computer-use trajectory event recorded across every Kompile execution
 * surface ({@link Surface#DESKTOP}, {@link Surface#BROWSER}, {@link Surface#PHONE}).
 *
 * <p>Immutable and reflection-free so it works identically in the JVM CLI, MCP server,
 * web harness, and GraalVM AOT mobile isolates.</p>
 */
public record ComputerUseEvent(
        int schemaVersion,
        String recordingId,
        Surface surface,
        String sessionId,
        String turnId,
        String callId,
        String provider,
        String model,
        String target,
        String backend,
        String source,
        String action,
        Double x,
        Double y,
        Double endX,
        Double endY,
        String coordMode,
        String ref,
        String text,
        String key,
        String urlOrApp,
        long latencyMs,
        boolean isError,
        String output,
        String a11ySummary,
        String mimeType,
        byte[] imageBytes,
        int width,
        int height,
        boolean redacted,
        boolean flagSecure,
        long timestampMs
) {
    public static final int SCHEMA_VERSION = 1;

    public enum Surface {
        DESKTOP("desktop"),
        BROWSER("browser"),
        PHONE("phone");

        private final String wireName;

        Surface(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static Surface parse(String raw) {
            if (raw == null || raw.isBlank()) return DESKTOP;
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "browser", "web", "cdp" -> BROWSER;
                case "phone", "mobile", "android", "ios" -> PHONE;
                default -> DESKTOP;
            };
        }
    }

    public ComputerUseEvent {
        schemaVersion = schemaVersion <= 0 ? SCHEMA_VERSION : schemaVersion;
        surface = surface == null ? Surface.DESKTOP : surface;
        imageBytes = (imageBytes == null || imageBytes.length == 0) ? null : Arrays.copyOf(imageBytes, imageBytes.length);
        timestampMs = timestampMs <= 0L ? System.currentTimeMillis() : timestampMs;
    }

    public byte[] imageBytesCopy() {
        return imageBytes == null ? null : Arrays.copyOf(imageBytes, imageBytes.length);
    }

    public boolean hasImage() {
        return imageBytes != null && imageBytes.length > 0;
    }

    public ComputerUseEvent withRedaction(String redactedText, String redactedOutput, boolean dropImage, boolean wasRedacted) {
        return new ComputerUseEvent(
                schemaVersion, recordingId, surface, sessionId, turnId, callId, provider, model,
                target, backend, source, action, x, y, endX, endY, coordMode, ref,
                redactedText, key, urlOrApp, latencyMs, isError, redactedOutput, a11ySummary,
                dropImage ? null : mimeType,
                dropImage ? null : imageBytes,
                dropImage ? 0 : width,
                dropImage ? 0 : height,
                redacted || wasRedacted,
                flagSecure,
                timestampMs
        );
    }

    public static Builder builder(Surface surface, String action) {
        return new Builder(surface, action);
    }

    public static final class Builder {
        private String recordingId;
        private final Surface surface;
        private String sessionId;
        private String turnId;
        private String callId;
        private String provider;
        private String model;
        private String target = "local";
        private String backend;
        private String source = "agent";
        private final String action;
        private Double x;
        private Double y;
        private Double endX;
        private Double endY;
        private String coordMode;
        private String ref;
        private String text;
        private String key;
        private String urlOrApp;
        private long latencyMs;
        private boolean isError;
        private String output;
        private String a11ySummary;
        private String mimeType;
        private byte[] imageBytes;
        private int width;
        private int height;
        private boolean redacted;
        private boolean flagSecure;
        private long timestampMs;

        private Builder(Surface surface, String action) {
            this.surface = surface == null ? Surface.DESKTOP : surface;
            this.action = (action == null || action.isBlank()) ? "frame" : action.trim();
        }

        public Builder recordingId(String v) { this.recordingId = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder turnId(String v) { this.turnId = v; return this; }
        public Builder callId(String v) { this.callId = v; return this; }
        public Builder provider(String v) { this.provider = v; return this; }
        public Builder model(String v) { this.model = v; return this; }
        public Builder target(String v) { this.target = v; return this; }
        public Builder backend(String v) { this.backend = v; return this; }
        public Builder source(String v) { this.source = v; return this; }
        public Builder x(Double v) { this.x = v; return this; }
        public Builder y(Double v) { this.y = v; return this; }
        public Builder endX(Double v) { this.endX = v; return this; }
        public Builder endY(Double v) { this.endY = v; return this; }
        public Builder coordMode(String v) { this.coordMode = v; return this; }
        public Builder ref(String v) { this.ref = v; return this; }
        public Builder text(String v) { this.text = v; return this; }
        public Builder key(String v) { this.key = v; return this; }
        public Builder urlOrApp(String v) { this.urlOrApp = v; return this; }
        public Builder latencyMs(long v) { this.latencyMs = Math.max(0L, v); return this; }
        public Builder isError(boolean v) { this.isError = v; return this; }
        public Builder output(String v) { this.output = v; return this; }
        public Builder a11ySummary(String v) { this.a11ySummary = v; return this; }
        public Builder image(String mimeType, byte[] bytes, int width, int height) {
            this.mimeType = mimeType;
            this.imageBytes = bytes;
            this.width = width;
            this.height = height;
            return this;
        }
        public Builder redacted(boolean v) { this.redacted = v; return this; }
        public Builder flagSecure(boolean v) { this.flagSecure = v; return this; }
        public Builder timestampMs(long v) { this.timestampMs = v; return this; }

        public ComputerUseEvent build() {
            return new ComputerUseEvent(
                    SCHEMA_VERSION, recordingId, surface, sessionId, turnId, callId, provider, model,
                    target, backend, source, action, x, y, endX, endY, coordMode, ref,
                    text, key, urlOrApp, latencyMs, isError, output, a11ySummary,
                    mimeType, imageBytes, width, height, redacted, flagSecure, timestampMs
            );
        }
    }
}
