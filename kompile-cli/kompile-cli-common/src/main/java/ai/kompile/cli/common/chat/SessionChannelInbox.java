/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.common.chat;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-JDK, file-backed per-session channel inbox allowing external channels (Discord, Slack,
 * WhatsApp, Telegram, Email) and the Web Harness to deliver messages directly into a live
 * running interactive {@code kompile chat} session.
 *
 * <p>Layout under {@code <conversationsDir>/<sessionId>/channel-inbox/}:
 * <ul>
 *   <li>{@code listener.pid} — PID of the active interactive chat process listening on this inbox.</li>
 *   <li>{@code req-<timestamp>-<uuid>.json} — atomically published inbound channel request.</li>
 *   <li>{@code proc-<requestId>.json} — claimed in-flight request owned by the live chat process.</li>
 *   <li>{@code res-<requestId>.json} — atomically published reply from the live chat process.</li>
 * </ul>
 */
public final class SessionChannelInbox {

    public static final String SOURCE_WEB = "web";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final String INBOX_DIR_NAME = "channel-inbox";
    private static final String LISTENER_PID_FILE = "listener.pid";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request(
            String requestId,
            String source,
            String prompt,
            String createdAt,
            Boolean expectResponse) {

        @JsonCreator
        public Request(
                @JsonProperty("requestId") String requestId,
                @JsonProperty("source") String source,
                @JsonProperty("prompt") String prompt,
                @JsonProperty("createdAt") String createdAt,
                @JsonProperty("expectResponse") Boolean expectResponse) {
            this.requestId = requestId;
            this.source = source;
            this.prompt = prompt;
            this.createdAt = createdAt;
            this.expectResponse = expectResponse;
        }

        public Request(String requestId, String source, String prompt, String createdAt) {
            this(requestId, source, prompt, createdAt, Boolean.TRUE);
        }

        public boolean expectsResponse() {
            return !Boolean.FALSE.equals(expectResponse);
        }

        public boolean isWebSource() {
            return SOURCE_WEB.equalsIgnoreCase(source);
        }
    }

    public record Response(
            String requestId,
            boolean success,
            String output,
            String error,
            String completedAt) {}

    public record LiveQueueSnapshot(
            List<String> messages,
            String fingerprint) {
        public static final LiveQueueSnapshot EMPTY = new LiveQueueSnapshot(List.of(), "");
    }

    private SessionChannelInbox() {}

    public static Path defaultConversationsDir() {
        return KompileHome.homeDirectory().toPath().resolve("conversations");
    }

    public static boolean isSafeSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        return !sessionId.contains("/") && !sessionId.contains("\\") && !sessionId.contains("..");
    }

    public static Path inboxDir(Path conversationsDir, String sessionId) {
        if (conversationsDir == null || !isSafeSessionId(sessionId)) {
            throw new IllegalArgumentException("Invalid sessionId: " + sessionId);
        }
        return conversationsDir.toAbsolutePath().normalize().resolve(sessionId).resolve(INBOX_DIR_NAME);
    }

    public static void registerListener(Path conversationsDir, String sessionId) throws IOException {
        Path dir = inboxDir(conversationsDir, sessionId);
        Files.createDirectories(dir);
        Path pidFile = dir.resolve(LISTENER_PID_FILE);
        writeAtomic(pidFile, Long.toString(ProcessHandle.current().pid()).getBytes(StandardCharsets.UTF_8));
    }

    public static void unregisterListener(Path conversationsDir, String sessionId) {
        if (conversationsDir == null || !isSafeSessionId(sessionId)) {
            return;
        }
        Path pidFile = inboxDir(conversationsDir, sessionId).resolve(LISTENER_PID_FILE);
        try {
            if (!Files.isRegularFile(pidFile)) {
                return;
            }
            String raw = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
            if (raw.equals(Long.toString(ProcessHandle.current().pid()))) {
                Files.deleteIfExists(pidFile);
            }
        } catch (IOException ignored) {
            // Best-effort cleanup on shutdown.
        }
    }

    public static boolean isLiveListener(Path conversationsDir, String sessionId) {
        if (conversationsDir == null || !isSafeSessionId(sessionId)) {
            return false;
        }
        Path pidFile = inboxDir(conversationsDir, sessionId).resolve(LISTENER_PID_FILE);
        if (!Files.isRegularFile(pidFile)) {
            return false;
        }
        try {
            long pid = Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8).trim());
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        } catch (Exception e) {
            return false;
        }
    }

    /** Returns all session IDs that currently have a live interactive channel inbox listener. */
    public static List<String> listLiveSessions(Path conversationsDir) {
        if (conversationsDir == null || !Files.isDirectory(conversationsDir)) {
            return List.of();
        }
        List<String> live = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(conversationsDir)) {
            for (Path entry : entries) {
                if (!Files.isDirectory(entry)) continue;
                String id = entry.getFileName().toString();
                if (isSafeSessionId(id) && isLiveListener(conversationsDir, id)) {
                    live.add(id);
                }
            }
        } catch (IOException ignored) {
            return List.of();
        }
        live.sort(Comparator.naturalOrder());
        return List.copyOf(live);
    }

    /**
     * Enqueues a message for a live interactive chat session and waits for its response.
     * Returns {@code null} if the session does not have a live listener.
     */
    public static Response submitAndAwait(
            Path conversationsDir,
            String sessionId,
            String source,
            String prompt,
            Duration timeout) throws IOException, InterruptedException {
        if (!isLiveListener(conversationsDir, sessionId)) {
            return null;
        }
        Path dir = inboxDir(conversationsDir, sessionId);
        Files.createDirectories(dir);
        String requestId = System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8);
        Request request = new Request(
                requestId,
                source == null || source.isBlank() ? "channel" : source.trim(),
                prompt == null ? "" : prompt,
                Instant.now().toString());
        Path reqFile = dir.resolve("req-" + requestId + ".json");
        Path resFile = dir.resolve("res-" + requestId + ".json");
        writeAtomic(reqFile, MAPPER.writeValueAsBytes(request));

        boolean hasTimeout = timeout != null && !timeout.isZero() && !timeout.isNegative();
        long deadlineNs = hasTimeout
                ? System.nanoTime() + Math.max(1_000L, timeout.toMillis()) * 1_000_000L
                : Long.MAX_VALUE;
        WatchService watcher = tryOpenWatcher(dir);
        try {
            while (!hasTimeout || System.nanoTime() < deadlineNs) {
                if (Files.isRegularFile(resFile)) {
                    Response response = MAPPER.readValue(resFile.toFile(), Response.class);
                    Files.deleteIfExists(resFile);
                    return response;
                }
                if (!isLiveListener(conversationsDir, sessionId) && !Files.isRegularFile(resFile)) {
                    Files.deleteIfExists(reqFile);
                    return new Response(
                            requestId, false, "",
                            "Interactive chat session '" + sessionId + "' disconnected before replying.",
                            Instant.now().toString());
                }
                long remainingMs = hasTimeout
                        ? Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()))
                        : 2_000L;
                if (watcher != null) {
                    WatchKey key = watcher.poll(Math.min(2_000L, remainingMs), TimeUnit.MILLISECONDS);
                    if (key != null) {
                        key.pollEvents();
                        key.reset();
                    }
                } else {
                    Thread.sleep(Math.min(50L, remainingMs));
                }
            }
            Files.deleteIfExists(reqFile);
            return new Response(
                    requestId, false, "",
                    "Interactive chat session '" + sessionId + "' timed out waiting for reply.",
                    Instant.now().toString());
        } catch (InterruptedException e) {
            Files.deleteIfExists(reqFile);
            throw e;
        } finally {
            if (watcher != null) {
                try {
                    watcher.close();
                } catch (IOException ignored) {
                    // Best effort during cleanup.
                }
            }
        }
    }

    /**
     * Watches the session channel inbox using OS-native filesystem notifications
     * ({@link WatchService} / Linux {@code inotify}) with zero polling, falling back
     * to a lightweight directory poll if OS watch instances (e.g. Linux inotify) are exhausted.
     */
    public static AutoCloseable watchRequests(
            Path conversationsDir,
            String sessionId,
            Runnable onRequestAvailable) throws IOException {
        Path dir = inboxDir(conversationsDir, sessionId);
        Files.createDirectories(dir);
        WatchService watcher = tryOpenWatcher(dir);
        AtomicBoolean active = new AtomicBoolean(true);
        Thread thread = new Thread(() -> {
            // Drain any requests that landed before the watch registered.
            safeInvoke(onRequestAvailable);
            if (watcher == null) {
                while (active.get()) {
                    try {
                        Thread.sleep(100L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    if (!active.get()) {
                        break;
                    }
                    if (hasPendingRequestFiles(dir)) {
                        safeInvoke(onRequestAvailable);
                    }
                }
                return;
            }
            while (active.get()) {
                WatchKey key;
                try {
                    key = watcher.take();
                } catch (ClosedWatchServiceException e) {
                    break;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                boolean relevant = false;
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                        relevant = true;
                        break;
                    }
                    Object ctx = event.context();
                    if (ctx instanceof Path p) {
                        String name = p.getFileName().toString();
                        if (name.startsWith("req-") && name.endsWith(".json")) {
                            relevant = true;
                        }
                    }
                }
                boolean valid = key.reset();
                if (relevant && active.get()) {
                    safeInvoke(onRequestAvailable);
                }
                if (!valid) {
                    break;
                }
            }
        }, "chat-channel-inbox-" + sessionId);
        thread.setDaemon(true);
        thread.start();
        return () -> {
            active.set(false);
            if (watcher != null) {
                try {
                    watcher.close();
                } catch (IOException ignored) {
                    // Best effort during shutdown.
                }
            }
            thread.interrupt();
        };
    }

    private static WatchService tryOpenWatcher(Path dir) {
        try {
            WatchService watcher = FileSystems.getDefault().newWatchService();
            try {
                dir.register(watcher,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY);
                return watcher;
            } catch (IOException registerFailure) {
                try {
                    watcher.close();
                } catch (IOException ignored) {
                    // Best effort cleanup.
                }
                return null;
            }
        } catch (IOException | UnsupportedOperationException unavailable) {
            return null;
        }
    }

    private static boolean hasPendingRequestFiles(Path dir) {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "req-*.json")) {
            for (Path p : stream) {
                if (Files.isRegularFile(p)) {
                    return true;
                }
            }
        } catch (IOException ignored) {
            return false;
        }
        return false;
    }

    private static void safeInvoke(Runnable runnable) {
        try {
            runnable.run();
        } catch (Throwable ignored) {
            // Keep watcher alive on transient callback errors.
        }
    }

    /** Atomically claims pending inbound requests in FIFO order for the owning live chat session. */
    public static List<Request> claimPendingRequests(Path conversationsDir, String sessionId) {
        if (conversationsDir == null || !isSafeSessionId(sessionId)) {
            return List.of();
        }
        Path dir = inboxDir(conversationsDir, sessionId);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<Path> reqFiles = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "req-*.json")) {
            for (Path p : stream) {
                if (Files.isRegularFile(p)) {
                    reqFiles.add(p);
                }
            }
        } catch (IOException ignored) {
            return List.of();
        }
        reqFiles.sort(Comparator.comparing(p -> p.getFileName().toString()));
        List<Request> claimed = new ArrayList<>();
        for (Path reqFile : reqFiles) {
            String fileName = reqFile.getFileName().toString();
            String id = fileName.substring("req-".length(), fileName.length() - ".json".length());
            Path procFile = dir.resolve("proc-" + id + ".json");
            try {
                moveAtomic(reqFile, procFile);
                Request req = MAPPER.readValue(procFile.toFile(), Request.class);
                if (req != null && req.requestId() != null) {
                    claimed.add(req);
                } else {
                    Files.deleteIfExists(procFile);
                }
            } catch (IOException ignored) {
                // Already claimed or transient I/O error.
            }
        }
        return claimed;
    }

    /**
     * Non-blocking fire-and-forget enqueue into a live interactive chat session's inbox.
     * Returns the generated {@code requestId}, or {@code null} if no live listener is attached.
     */
    public static String enqueue(
            Path conversationsDir,
            String sessionId,
            String source,
            String prompt) throws IOException {
        if (!isLiveListener(conversationsDir, sessionId)) {
            return null;
        }
        Path dir = inboxDir(conversationsDir, sessionId);
        Files.createDirectories(dir);
        String requestId = System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8);
        Request request = new Request(
                requestId,
                source == null || source.isBlank() ? SOURCE_WEB : source.trim(),
                prompt == null ? "" : prompt,
                Instant.now().toString(),
                Boolean.FALSE);
        Path reqFile = dir.resolve("req-" + requestId + ".json");
        writeAtomic(reqFile, MAPPER.writeValueAsBytes(request));
        return requestId;
    }

    /** Cleans up the in-flight marker for a fire-and-forget request once accepted into the session queue/turn. */
    public static void completeFireAndForget(Path conversationsDir, String sessionId, String requestId) {
        if (conversationsDir == null || !isSafeSessionId(sessionId) || requestId == null || requestId.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(inboxDir(conversationsDir, sessionId).resolve("proc-" + requestId + ".json"));
        } catch (IOException ignored) {
            // Best-effort cleanup.
        }
    }

    /**
     * Reads the live session's persisted {@code MessageQueue} plus any unclaimed inbox requests
     * so Web Harness views can render and live-track the running CLI's actual message queue.
     */
    public static LiveQueueSnapshot readLiveQueueSnapshot(
            Path kompileHome,
            Path conversationsDir,
            String sessionId) {
        if (!isSafeSessionId(sessionId)) {
            return LiveQueueSnapshot.EMPTY;
        }
        Set<String> seen = new LinkedHashSet<>();
        StringBuilder fp = new StringBuilder();

        Path queueFile = resolveQueueFile(kompileHome, conversationsDir, sessionId);
        if (queueFile != null && Files.isRegularFile(queueFile)) {
            try {
                long mtime = Files.getLastModifiedTime(queueFile).toMillis();
                long size = Files.size(queueFile);
                fp.append("qf:").append(mtime).append(':').append(size);
                JsonNode root = MAPPER.readTree(queueFile.toFile());
                if (root != null && root.isArray()) {
                    for (JsonNode entry : root) {
                        String content = entry.path("content").asText("");
                        if (!content.isBlank()) {
                            seen.add(content);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Best-effort read while CLI may be atomically swapping the queue file.
            }
        }

        if (conversationsDir != null) {
            Path dir = inboxDir(conversationsDir, sessionId);
            if (Files.isDirectory(dir)) {
                List<Path> reqFiles = new ArrayList<>();
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "req-*.json")) {
                    for (Path p : stream) {
                        if (Files.isRegularFile(p)) {
                            reqFiles.add(p);
                        }
                    }
                } catch (IOException ignored) {
                    // Best-effort read.
                }
                reqFiles.sort(Comparator.comparing(p -> p.getFileName().toString()));
                for (Path reqFile : reqFiles) {
                    try {
                        Request req = MAPPER.readValue(reqFile.toFile(), Request.class);
                        if (req != null && req.prompt() != null && !req.prompt().isBlank()) {
                            seen.add(req.prompt());
                            fp.append("|in:").append(reqFile.getFileName());
                        }
                    } catch (IOException ignored) {
                        // Request may have just been claimed by the live CLI.
                    }
                }
            }
        }

        if (seen.isEmpty() && fp.isEmpty()) {
            return LiveQueueSnapshot.EMPTY;
        }
        return new LiveQueueSnapshot(List.copyOf(seen), fp.toString());
    }

    private static Path resolveQueueFile(Path kompileHome, Path conversationsDir, String sessionId) {
        String fileName = "queue-" + sessionId + ".json";
        if (kompileHome != null) {
            Path primary = kompileHome.toAbsolutePath().normalize().resolve("queues").resolve(fileName);
            if (Files.isRegularFile(primary)) {
                return primary;
            }
        }
        if (conversationsDir != null) {
            Path parent = conversationsDir.toAbsolutePath().normalize().getParent();
            if (parent != null) {
                Path sibling = parent.resolve("queues").resolve(fileName);
                if (Files.isRegularFile(sibling)) {
                    return sibling;
                }
            }
        }
        return kompileHome != null
                ? kompileHome.toAbsolutePath().normalize().resolve("queues").resolve(fileName)
                : null;
    }

    public static void writeResponse(
            Path conversationsDir,
            String sessionId,
            String requestId,
            boolean success,
            String output,
            String error) throws IOException {
        Path dir = inboxDir(conversationsDir, sessionId);
        Files.createDirectories(dir);
        Response response = new Response(
                requestId,
                success,
                output == null ? "" : output,
                error,
                Instant.now().toString());
        Path resFile = dir.resolve("res-" + requestId + ".json");
        writeAtomic(resFile, MAPPER.writeValueAsBytes(response));
        Files.deleteIfExists(dir.resolve("proc-" + requestId + ".json"));
    }

    private static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + UUID.randomUUID().toString().substring(0, 6));
        Files.write(tmp, bytes);
        moveAtomic(tmp, target);
    }

    private static void moveAtomic(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
