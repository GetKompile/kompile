/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Points Claude Code's OpenTelemetry log export at Kompile's receiver by merging a few keys into
 * its {@code settings.json} {@code env} object. Only keys this class wrote are ever removed again,
 * and the first change keeps a one-time backup. Which keys Kompile wrote, and their values, is kept
 * in a state file so a later disable removes exactly those and nothing else.
 */
public final class ClaudeCodeTelemetry {

    public static final String HARNESS = ManagedHarnessSessions.CLAUDE_CODE;
    static final String ENABLE_KEY = "CLAUDE_CODE_ENABLE_TELEMETRY";
    static final String LOGS_EXPORTER_KEY = "OTEL_LOGS_EXPORTER";
    static final String PROTOCOL_KEY = "OTEL_EXPORTER_OTLP_LOGS_PROTOCOL";
    static final String ENDPOINT_KEY = "OTEL_EXPORTER_OTLP_LOGS_ENDPOINT";
    static final String METRICS_EXPORTER_KEY = "OTEL_METRICS_EXPORTER";
    static final String BACKUP_SUFFIX = ".kompile-bak";
    static final String STATE_FILE = "telemetry-settings-state.json";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    /** The result of one command: success plus the lines to show the user. */
    public record Outcome(boolean ok, List<String> lines) { }

    private ClaudeCodeTelemetry() { }

    public static Path defaultSettingsFile() {
        return Path.of(System.getProperty("user.home"), ".claude", "settings.json");
    }

    public static Path defaultStateFile() {
        return KompileHome.homeDirectory().toPath().resolve("usage").resolve(STATE_FILE);
    }

    /** The env keys (in write order) that enable points at a receiver on {@code port}. */
    static Map<String, String> desired(int port) {
        Map<String, String> want = new LinkedHashMap<>();
        want.put(ENABLE_KEY, "1");
        want.put(LOGS_EXPORTER_KEY, "otlp");
        want.put(PROTOCOL_KEY, "http/json");
        want.put(ENDPOINT_KEY, "http://127.0.0.1:" + port + "/v1/logs");
        return want;
    }

    /**
     * Merges the telemetry keys into {@code settings}. A key that already holds another value is a
     * conflict: nothing is written unless {@code force} is set. A key Kompile itself wrote earlier
     * (per {@code state}) may be updated without force.
     */
    public static Outcome enable(Path settings, Path state, int port, boolean force) {
        List<String> out = new ArrayList<>();
        try {
            String key = key(settings);
            ObjectNode root = readObject(settings);
            JsonNode existingEnv = root.get("env");
            if (existingEnv != null && !existingEnv.isObject()) {
                return new Outcome(false, List.of("Not changed: " + settings + " has an \"env\" that is not an object."));
            }
            ObjectNode env = existingEnv == null ? MAPPER.createObjectNode() : (ObjectNode) existingEnv;
            Map<String, String> ours = readOurs(state, key);
            Map<String, String> toWrite = new LinkedHashMap<>();
            List<String> conflicts = new ArrayList<>();
            Map<String, String> forcedWrites = new LinkedHashMap<>();
            for (Map.Entry<String, String> want : desired(port).entrySet()) {
                String current = text(env, want.getKey());
                if (current == null) {
                    toWrite.put(want.getKey(), want.getValue());
                } else if (current.equals(want.getValue())) {
                    continue;
                } else if (current.equals(ours.get(want.getKey()))) {
                    toWrite.put(want.getKey(), want.getValue());
                } else {
                    conflicts.add(want.getKey() + " is \"" + current + "\" (Kompile would set \""
                            + want.getValue() + "\")");
                    forcedWrites.put(want.getKey(), want.getValue());
                }
            }
            if (text(env, METRICS_EXPORTER_KEY) == null) {
                toWrite.put(METRICS_EXPORTER_KEY, "none");
            }
            if (!conflicts.isEmpty() && !force) {
                out.add("Not changed: these keys in " + settings + " already hold other values:");
                for (String conflict : conflicts) out.add("  " + conflict);
                out.add("Re-run with --force to overwrite them (the original file is kept as "
                        + settings.getFileName() + BACKUP_SUFFIX + ").");
                return new Outcome(false, out);
            }
            // Forced: the conflicting keys are overwritten too (the original stays in the backup).
            toWrite.putAll(forcedWrites);
            if (toWrite.isEmpty()) {
                out.add("Claude Code telemetry already points at Kompile in " + settings + " (port " + port + ").");
                addReceiverNotes(out, port);
                return new Outcome(true, out);
            }
            for (Map.Entry<String, String> write : toWrite.entrySet()) {
                env.put(write.getKey(), write.getValue());
            }
            root.set("env", env);
            backupOnce(settings);
            writeAtomic(settings, root);
            Map<String, String> owned = new LinkedHashMap<>(ours);
            owned.putAll(toWrite);
            writeState(state, key, owned);
            out.add("Enabled Claude Code usage telemetry in " + settings + ":");
            for (Map.Entry<String, String> write : toWrite.entrySet()) {
                out.add("  " + write.getKey() + "=" + write.getValue());
            }
            if (!conflicts.isEmpty()) {
                out.add("Overwrote (forced): " + String.join("; ", conflicts));
            }
            addReceiverNotes(out, port);
            return new Outcome(true, out);
        } catch (IOException | RuntimeException failure) {
            return new Outcome(false, List.of("Not changed: " + failure.getMessage()));
        }
    }

    /** Removes only the keys Kompile wrote and that still hold the value it wrote. */
    public static Outcome disable(Path settings, Path state) {
        try {
            String key = key(settings);
            Map<String, String> ours = readOurs(state, key);
            if (!Files.isRegularFile(settings)) {
                writeState(state, key, null);
                return new Outcome(true, List.of("No " + settings + "; nothing to disable."));
            }
            ObjectNode root = readObject(settings);
            JsonNode envNode = root.get("env");
            List<String> lines = new ArrayList<>();
            if (ours.isEmpty() || envNode == null || !envNode.isObject()) {
                writeState(state, key, null);
                lines.add(ours.isEmpty()
                        ? "Kompile did not enable Claude Code telemetry in " + settings + "; nothing removed."
                        : "Nothing to remove in " + settings + ".");
                return new Outcome(true, lines);
            }
            ObjectNode env = (ObjectNode) envNode;
            List<String> removed = new ArrayList<>();
            for (Map.Entry<String, String> owned : ours.entrySet()) {
                String current = text(env, owned.getKey());
                if (current == null) continue;
                if (current.equals(owned.getValue())) {
                    env.remove(owned.getKey());
                    removed.add(owned.getKey());
                } else {
                    lines.add("Kept " + owned.getKey() + "=\"" + current + "\": changed since Kompile set it.");
                }
            }
            if (!removed.isEmpty()) {
                if (env.isEmpty()) root.remove("env");
                writeAtomic(settings, root);
            }
            writeState(state, key, null);
            lines.add(0, removed.isEmpty()
                    ? "Removed nothing from " + settings + "."
                    : "Disabled Claude Code usage telemetry in " + settings + ": removed " + String.join(", ", removed) + ".");
            return new Outcome(true, lines);
        } catch (IOException | RuntimeException failure) {
            return new Outcome(false, List.of("Not changed: " + failure.getMessage()));
        }
    }

    /**
     * What is configured now: each telemetry key's current value, whether the receiver port is
     * listening (when {@code probe} is set), and the last snapshot the receiver wrote.
     */
    public static List<String> status(Path settings, UsageTelemetryConfig config, Path receiverStatus, boolean probe) {
        List<String> lines = new ArrayList<>();
        lines.add("Harness: " + HARNESS);
        lines.add("Settings: " + settings);
        JsonNode env = null;
        try {
            env = readObject(settings).get("env");
        } catch (IOException | RuntimeException unreadable) {
            lines.add("  settings.json is not readable: " + unreadable.getMessage());
        }
        Map<String, String> want = desired(config.receiverPort());
        boolean all = true;
        for (Map.Entry<String, String> entry : want.entrySet()) {
            String current = env == null ? null : text(env, entry.getKey());
            if (!entry.getValue().equals(current)) all = false;
            lines.add("  " + entry.getKey() + " = " + (current == null ? "(unset)" : current));
        }
        lines.add("Claude Code telemetry: " + (all ? "enabled" : "not enabled for this receiver"));
        lines.add("Receiver config: " + (config.receiverEnabled() ? "enabled" : "disabled")
                + " at " + config.receiverHost() + ":" + config.receiverPort()
                + (config.exportEndpoint() == null ? "" : ", exporting to " + config.exportEndpoint()));
        if (probe) {
            lines.add("Receiver port: " + (listening(config.receiverPort()) ? "listening" : "not listening"));
        }
        lines.add(receiverSummary(receiverStatus));
        return lines;
    }

    private static void addReceiverNotes(List<String> out, int port) {
        out.add("Only new Claude Code sessions record usage; sessions started before this change do not.");
        out.add("The Kompile MCP server or `kompile chat` must be running to receive it (http://127.0.0.1:"
                + port + ").");
    }

    private static String receiverSummary(Path receiverStatus) {
        if (receiverStatus == null || !Files.isRegularFile(receiverStatus)) {
            return "Receiver status: no snapshot yet (no Kompile server or chat has run the receiver).";
        }
        try {
            JsonNode status = readObject(receiverStatus);
            JsonNode counts = status.path("counts");
            return "Receiver status: pid " + status.path("pid").asText("?")
                    + ", last event " + status.path("lastEventAt").asText("never")
                    + ", appended " + counts.path("appended").asLong(0)
                    + ", duplicates " + counts.path("duplicates").asLong(0)
                    + ", errors " + counts.path("errors").asLong(0);
        } catch (IOException | RuntimeException unreadable) {
            return "Receiver status: unreadable snapshot at " + receiverStatus;
        }
    }

    private static boolean listening(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (IOException notListening) {
            return false;
        }
    }

    private static String key(Path settings) {
        return settings.toAbsolutePath().normalize().toString();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    /** The settings object, or an empty one when the file is absent or blank. Malformed input throws. */
    static ObjectNode readObject(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return MAPPER.createObjectNode();
        String text = Files.readString(file, StandardCharsets.UTF_8);
        if (text.isBlank()) return MAPPER.createObjectNode();
        JsonNode node = MAPPER.readTree(text);
        if (node == null || !node.isObject()) {
            throw new IOException(file + " is not a JSON object");
        }
        return (ObjectNode) node;
    }

    private static Map<String, String> readOurs(Path state, String key) {
        Map<String, String> owned = new LinkedHashMap<>();
        try {
            JsonNode entry = readObject(state).get(key);
            if (entry != null && entry.isObject()) {
                entry.fields().forEachRemaining(field -> {
                    if (field.getValue().isTextual()) owned.put(field.getKey(), field.getValue().asText());
                });
            }
        } catch (IOException | RuntimeException unreadable) {
            // Unreadable state means Kompile claims no keys; enable then refuses to touch conflicts.
        }
        return owned;
    }

    private static void writeState(Path state, String key, Map<String, String> owned) throws IOException {
        ObjectNode root = readObject(state);
        if (owned == null || owned.isEmpty()) {
            root.remove(key);
        } else {
            ObjectNode entry = root.putObject(key);
            for (Map.Entry<String, String> field : owned.entrySet()) {
                entry.put(field.getKey(), field.getValue());
            }
        }
        writeAtomic(state, root);
    }

    /** The one-time backup of the user's original settings, taken before Kompile first changes them. */
    static void backupOnce(Path settings) throws IOException {
        if (!Files.isRegularFile(settings)) return;
        Path backup = settings.resolveSibling(settings.getFileName() + BACKUP_SUFFIX);
        if (!Files.exists(backup)) Files.copy(settings, backup);
    }

    /** Writes via a sibling temp file and renames it into place, so a crash never leaves half a file. */
    static void writeAtomic(Path target, JsonNode node) throws IOException {
        Path absolute = target.toAbsolutePath();
        Files.createDirectories(absolute.getParent());
        Path temp = absolute.resolveSibling(absolute.getFileName() + ".kompile-tmp-" + ProcessHandle.current().pid());
        try {
            Files.writeString(temp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node) + "\n",
                    StandardCharsets.UTF_8);
            try {
                Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
