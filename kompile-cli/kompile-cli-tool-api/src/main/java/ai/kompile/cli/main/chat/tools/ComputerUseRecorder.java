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

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Standardized harness SPI for recording and logging computer-use actions and visual frames
 * across desktop ({@code computer}), browser ({@code browser}), mobile ({@code phone}),
 * peer remote control ({@code peer_host_computer}), and mobile AOT host tools.
 *
 * <p>Controlled globally by {@code KOMPILE_COMPUTER_USE_RECORDING} (or system property
 * {@code kompile.computerUse.recording}): {@code full} (default, actions + deduplicated frames),
 * {@code metadata-only} (actions + timings without image bytes), or {@code off} (no-op).
 * Legacy {@code KOMPILE_COMPUTER_RECORD_REPLAY=false} is also honored as {@code off}.</p>
 */
public interface ComputerUseRecorder extends AutoCloseable {

    enum RecordingMode {
        FULL,
        METADATA_ONLY,
        OFF;

        public static RecordingMode fromEnvironment() {
            String legacy = System.getProperty("kompile.computer.recordReplay",
                    System.getenv("KOMPILE_COMPUTER_RECORD_REPLAY"));
            if ("false".equalsIgnoreCase(legacy) || "0".equals(legacy)) {
                return OFF;
            }
            String raw = System.getProperty("kompile.computerUse.recording",
                    System.getenv("KOMPILE_COMPUTER_USE_RECORDING"));
            if (raw == null || raw.isBlank()) {
                return FULL;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "off", "false", "0", "none", "disabled" -> OFF;
                case "metadata", "metadata-only", "actions", "actions-only" -> METADATA_ONLY;
                default -> FULL;
            };
        }
    }

    /** Record one computer-use event. Implementations must be fail-safe (never throw out of tool calls). */
    void record(ComputerUseEvent event);

    /** Recording mode active for this recorder. */
    default RecordingMode mode() {
        return RecordingMode.FULL;
    }

    default void flush() {}

    @Override
    default void close() {}

    /** Silent no-op recorder used when recording is disabled. */
    ComputerUseRecorder NOOP = new ComputerUseRecorder() {
        @Override public void record(ComputerUseEvent event) {}
        @Override public RecordingMode mode() { return RecordingMode.OFF; }
    };

    /** Fan-out recorder forwarding each event to multiple sinks (e.g., disk replay store + telemetry). */
    final class Composite implements ComputerUseRecorder {
        private final List<ComputerUseRecorder> delegates;

        public Composite(List<ComputerUseRecorder> delegates) {
            this.delegates = delegates == null ? List.of() : List.copyOf(delegates);
        }

        @Override
        public void record(ComputerUseEvent event) {
            if (event == null) return;
            for (ComputerUseRecorder r : delegates) {
                if (r != null) {
                    try {
                        r.record(event);
                    } catch (Exception ignored) {
                        // Never allow one sink failure to break other sinks or tool execution.
                    }
                }
            }
        }

        @Override
        public void flush() {
            for (ComputerUseRecorder r : delegates) {
                if (r != null) {
                    try { r.flush(); } catch (Exception ignored) {}
                }
            }
        }

        @Override
        public void close() {
            for (ComputerUseRecorder r : delegates) {
                if (r != null) {
                    try { r.close(); } catch (Exception ignored) {}
                }
            }
        }
    }

    /**
     * Built-in redaction policy applied before any event hits persistent storage:
     * <ul>
     *   <li>Scrubs API keys, bearer tokens, passwords, and 6-digit OTP codes in typed text &amp; outputs.</li>
     *   <li>Masks typed text completely when the action targets a password/passcode/PIN/OTP/secret field.</li>
     *   <li>Drops screenshot image bytes whenever {@code flagSecure == true} or {@code mode == METADATA_ONLY}.</li>
     * </ul>
     */
    final class Redactor {
        private static final Pattern SECRET_TOKENS = Pattern.compile(
                "(?i)(?:sk-[A-Za-z0-9_-]{12,}|ghp_[A-Za-z0-9]{20,}|gho_[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,}|"
                        + "xox[baprs]-[A-Za-z0-9-]{10,}|Bearer\\s+[A-Za-z0-9._-]{16,})");
        private static final Pattern SENSITIVE_FIELD_HINT = Pattern.compile(
                "(?i)(password|passwd|passcode|pin\\b|otp|2fa|totp|verification.?code|secret|cvv|card.?number|api.?key)");
        private static final Pattern OTP_DIGITS = Pattern.compile("(?<!\\d)\\d{6}(?!\\d)");

        private Redactor() {}

        public static ComputerUseEvent sanitize(ComputerUseEvent event, RecordingMode mode) {
            if (event == null) return null;
            boolean dropImage = event.flagSecure() || mode == RecordingMode.METADATA_ONLY;
            boolean wasRedacted = event.flagSecure();

            String text = event.text();
            if (text != null && !text.isEmpty()) {
                boolean sensitiveTarget = matchesSensitiveHint(event.ref())
                        || matchesSensitiveHint(event.urlOrApp())
                        || matchesSensitiveHint(event.a11ySummary())
                        || matchesSensitiveHint(event.output());
                if (sensitiveTarget && ("type".equalsIgnoreCase(event.action()) || "fill".equalsIgnoreCase(event.action()))) {
                    text = "[REDACTED_INPUT]";
                    wasRedacted = true;
                } else {
                    String scrubbed = scrubSecrets(text);
                    if (!scrubbed.equals(text)) {
                        text = scrubbed;
                        wasRedacted = true;
                    }
                }
            }

            String output = event.output();
            if (output != null && !output.isEmpty()) {
                String scrubbed = scrubSecrets(output);
                if (!scrubbed.equals(output)) {
                    output = scrubbed;
                    wasRedacted = true;
                }
            }

            if (!wasRedacted && !dropImage) {
                return event;
            }
            return event.withRedaction(text, output, dropImage, wasRedacted);
        }

        static boolean matchesSensitiveHint(String value) {
            return value != null && !value.isBlank() && SENSITIVE_FIELD_HINT.matcher(value).find();
        }

        static String scrubSecrets(String value) {
            if (value == null || value.isEmpty()) return value;
            String out = SECRET_TOKENS.matcher(value).replaceAll("[REDACTED_SECRET]");
            if (SENSITIVE_FIELD_HINT.matcher(out).find()) {
                out = OTP_DIGITS.matcher(out).replaceAll("[REDACTED_CODE]");
            }
            return out;
        }
    }
}
