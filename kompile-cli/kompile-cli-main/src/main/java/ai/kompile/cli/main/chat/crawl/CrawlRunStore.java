/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.crawl;

import ai.kompile.cli.main.chat.agent.AgentRunController;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Durable, append-only checkpoints for production crawl sessions.
 *
 * <p>ChatHistory remains the human-readable transcript. This store is the
 * machine-readable run ledger used to resume/inspect control state without
 * coupling the CLI to backend job persistence.</p>
 */
public final class CrawlRunStore {
    /** Operator controls another process may request; the run applies them at its next poll. */
    public static final Set<String> CONTROLS = Set.of("pause", "resume", "continue", "step", "approve", "allow", "stop", "cancel");
    /** Last events of a run that has ended, so it takes no more controls. */
    public static final Set<String> CLOSING_EVENTS = Set.of("session_closed", "offline_worker_completed",
            "offline_worker_failed", "direct_worker_completed");
    static final long CONTROL_POLL_MILLIS = 500;

    private final String runId;
    private final Path runDirectory;
    private final Path eventsFile;
    private final Path controlFile;
    private final ObjectMapper mapper;
    private ScheduledExecutorService controlWatcher;
    private long controlOffset;

    public CrawlRunStore(String runId, ObjectMapper mapper) {
        this.runId = runId;
        this.mapper = mapper;
        this.runDirectory = root().resolve(runId);
        this.eventsFile = runDirectory.resolve("events.jsonl");
        this.controlFile = runDirectory.resolve("control.jsonl");
    }

    /** Where every crawl run keeps its ledger: {@code kompile.crawl.runRoot}, the env override, else ~/.kompile/crawl-runs. */
    public static Path root() {
        String configuredRoot = System.getProperty("kompile.crawl.runRoot");
        if (configuredRoot == null || configuredRoot.isBlank()) {
            configuredRoot = System.getenv("KOMPILE_CRAWL_RUN_ROOT");
        }
        return configuredRoot == null || configuredRoot.isBlank()
                ? Path.of(System.getProperty("user.home"), ".kompile", "crawl-runs")
                : Path.of(configuredRoot);
    }

    public synchronized void open(AgentRunController controller, String baseUrl, String agent) {
        try {
            Files.createDirectories(runDirectory);
            // The owner's pid and start time let a reader tell a live run from one whose process died unclosed.
            ProcessHandle self = ProcessHandle.current();
            append("run_started", "baseUrl", withoutUserInfo(baseUrl), "agent", agent,
                    "pid", String.valueOf(self.pid()),
                    "processStart", self.info().startInstant().map(Instant::toString).orElse(""));
            checkpoint(controller, "started");
        } catch (IOException ignored) {
            // Run persistence is best effort and must not stop an active crawl.
        }
        watchControls(controller);
    }

    /**
     * Apply controls other processes request ({@link #requestControl}), as the terminal's
     * {@code /crawl} applies its own: the same controller call, event and checkpoint. Requests
     * already in the file when the run opens were meant for an earlier run and are skipped.
     */
    private synchronized void watchControls(AgentRunController controller) {
        if (controlWatcher != null || controller == null) return;
        try {
            controlOffset = Files.exists(controlFile) ? Files.size(controlFile) : 0L;
        } catch (IOException unreadable) {
            controlOffset = 0L;
        }
        controlWatcher = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "crawl-control-" + runId);
            thread.setDaemon(true);
            return thread;
        });
        controlWatcher.scheduleWithFixedDelay(() -> applyRequestedControls(controller),
                CONTROL_POLL_MILLIS, CONTROL_POLL_MILLIS, TimeUnit.MILLISECONDS);
    }

    /** A URL without its user:password@ part, which the ledger must not keep: any chat can read it. */
    static String withoutUserInfo(String url) {
        return url == null ? null : url.replaceFirst("^([A-Za-z][A-Za-z0-9+.-]*://)[^/?#@]*@", "$1");
    }

    /** Requested controls not yet applied, in order; each moves the read offset past it. */
    synchronized void applyRequestedControls(AgentRunController controller) {
        try {
            if (!Files.exists(controlFile)) return;
            long size = Files.size(controlFile);
            if (size < controlOffset) controlOffset = 0L; // Truncated or replaced: read the new file from its start.
            if (size <= controlOffset) return;
            byte[] bytes = Files.readAllBytes(controlFile);
            int end = bytes.length;
            while (end > controlOffset && bytes[end - 1] != '\n') end--; // A partly written line waits.
            if (end <= controlOffset) return;
            String fresh = new String(bytes, (int) controlOffset, end - (int) controlOffset, StandardCharsets.UTF_8);
            controlOffset = end;
            for (String line : fresh.split("\n")) {
                if (line.isBlank()) continue;
                JsonNode request;
                try { request = mapper.readTree(line); } catch (IOException corrupt) { continue; }
                String op = request.path("op").asText("").toLowerCase(Locale.ROOT);
                String source = request.path("source").asText("operator");
                String applied = appliedEvent(op);
                if (applied == null) continue;
                try {
                    switch (applied) {
                        case "paused" -> controller.pause();
                        case "resumed" -> controller.resume();
                        case "step_requested" -> controller.stepOnce();
                        case "approved" -> controller.approveOnce();
                        default -> controller.stop();
                    }
                } catch (RuntimeException refused) {
                    // One control the controller refuses must not drop the requests after it.
                    event("control_failed", op + ": " + refused.getMessage());
                    continue;
                }
                event(applied, source);
                checkpoint(controller, "operator_" + op);
            }
        } catch (IOException | RuntimeException unreadable) {
            // A damaged request file never stops the crawl; later requests are still read.
        }
    }

    /** The event a control records once applied (the terminal's names); null for an unknown control. */
    public static String appliedEvent(String op) {
        return switch (op == null ? "" : op.toLowerCase(Locale.ROOT)) {
            case "pause" -> "paused";
            case "resume", "continue" -> "resumed";
            case "step" -> "step_requested";
            case "approve", "allow" -> "approved";
            case "stop", "cancel" -> "stopped";
            default -> null;
        };
    }

    /**
     * Ask the live run to apply {@code op} (one of {@link #CONTROLS}). Returns false when the run
     * has no ledger, so nothing is listening for it.
     */
    public boolean requestControl(String op, String source) throws IOException {
        String normalized = op == null ? "" : op.toLowerCase(Locale.ROOT);
        if (!CONTROLS.contains(normalized)) throw new IllegalArgumentException("Unknown crawl control: " + op);
        if (!Files.exists(eventsFile)) return false;
        ObjectNode node = mapper.createObjectNode();
        node.put("timestamp", Instant.now().toString());
        node.put("op", normalized);
        node.put("source", source == null || source.isBlank() ? "operator" : source);
        // The leading newline ends any line a dead writer left unfinished, so it cannot swallow this request.
        Files.writeString(controlFile, "\n" + mapper.writeValueAsString(node) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return true;
    }

    /** Stop applying requested controls; the run has ended. */
    public synchronized void close() {
        if (controlWatcher != null) controlWatcher.shutdownNow();
        controlWatcher = null;
    }

    public synchronized void checkpoint(AgentRunController controller, String phase) {
        AgentRunController.Snapshot snapshot = controller.snapshot();
        try {
            Files.createDirectories(runDirectory);
            ObjectNode node = mapper.createObjectNode();
            node.put("timestamp", Instant.now().toString());
            node.put("type", "checkpoint");
            node.put("phase", phase == null ? "" : phase);
            node.put("mode", snapshot.mode().name());
            node.put("state", snapshot.state().name());
            node.put("completedSteps", snapshot.completedSteps());
            node.put("toolCalls", snapshot.toolCalls());
            node.put("approvalPending", snapshot.approvalPending());
            appendNode(node);
        } catch (IOException ignored) {
            // Best effort.
        }
    }

    public synchronized void event(String type, String detail) {
        try {
            Files.createDirectories(runDirectory);
            append(type, "detail", detail == null ? "" : detail);
        } catch (IOException ignored) {
            // Best effort.
        }
    }

    public Path runDirectory() { return runDirectory; }
    public Path eventsFile() { return eventsFile; }
    public String runId() { return runId; }

    public List<String> readEvents() throws IOException {
        if (!Files.exists(eventsFile)) return List.of();
        return Files.readAllLines(eventsFile, StandardCharsets.UTF_8);
    }

    /** Return the last valid checkpoint, or {@code null} when the run is new/corrupt. */
    public synchronized AgentRunController.Snapshot latestCheckpoint() {
        try {
            List<String> lines = readEvents();
            for (int i = lines.size() - 1; i >= 0; i--) {
                JsonNode node = mapper.readTree(lines.get(i));
                if (node == null || !"checkpoint".equals(node.path("type").asText())) continue;
                AgentRunController.Mode mode = parseMode(node.path("mode").asText());
                AgentRunController.State state = parseState(node.path("state").asText());
                return new AgentRunController.Snapshot(mode, state,
                        node.path("completedSteps").asInt(0), node.path("toolCalls").asInt(0),
                        node.path("approvalPending").asBoolean(false));
            }
        } catch (IOException | RuntimeException ignored) {
            // A damaged ledger should not prevent transcript resume.
        }
        return null;
    }

    private AgentRunController.Mode parseMode(String value) {
        try {
            return AgentRunController.Mode.valueOf(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            return AgentRunController.Mode.SUPERVISED;
        }
    }

    private AgentRunController.State parseState(String value) {
        try {
            return AgentRunController.State.valueOf(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            return AgentRunController.State.RUNNING;
        }
    }

    private void append(String type, String key, String value, String... extra) throws IOException {
        ObjectNode node = mapper.createObjectNode();
        node.put("timestamp", Instant.now().toString());
        node.put("type", type);
        node.put(key, value);
        for (int i = 0; i + 1 < extra.length; i += 2) {
            node.put(extra[i], extra[i + 1]);
        }
        appendNode(node);
    }

    private void appendNode(ObjectNode node) throws IOException {
        Files.writeString(eventsFile, mapper.writeValueAsString(node) + System.lineSeparator(),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
