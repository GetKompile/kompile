/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Snapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Fast disk cache ({@code ~/.kompile/usage/usage-alarms.json}) for week-over-week
 * {@link UsageRegressionDetector} snapshots. Keeps CLI startup and web capabilities sub-millisecond
 * while coalescing asynchronous background refreshes whenever the cached snapshot ages past
 * {@link #TTL}.
 */
public final class UsageRegressionCache {

    static final String FILE_NAME = "usage-alarms.json";
    public static final Duration TTL = Duration.ofMinutes(30);

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "kompile-usage-alarms");
        thread.setDaemon(true);
        return thread;
    });
    private static final AtomicBoolean REFRESH_IN_FLIGHT = new AtomicBoolean(false);

    private UsageRegressionCache() {
    }

    public static Path defaultPath() {
        return KompileHome.homeDirectory().toPath().resolve("usage").resolve(FILE_NAME);
    }

    /** Non-blocking read of the default cache file; empty when missing or unreadable. */
    public static Optional<Snapshot> readCached() {
        return read(defaultPath());
    }

    /** Reads a snapshot from {@code file}; empty when missing, malformed, or unreadable. */
    public static Optional<Snapshot> read(Path file) {
        if (file == null || !Files.isRegularFile(file)) return Optional.empty();
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            JsonNode tree = MAPPER.readTree(raw);
            return Optional.ofNullable(UsageRegressionDetector.fromJson(tree));
        } catch (IOException | RuntimeException unreadable) {
            return Optional.empty();
        }
    }

    /** Writes {@code snapshot} atomically to {@code file}. */
    public static void write(Path file, Snapshot snapshot) throws IOException {
        if (file == null || snapshot == null) return;
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, "usage-alarms-", ".tmp");
        try {
            Files.writeString(tmp, MAPPER.writeValueAsString(UsageRegressionDetector.toJson(snapshot)) + "\n",
                    StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    public static boolean isStale(Snapshot snapshot, Instant now) {
        if (snapshot == null || snapshot.computedAt() == null) return true;
        Instant reference = now == null ? Instant.now() : now;
        return snapshot.computedAt().plus(TTL).isBefore(reference);
    }

    /** Synchronously evaluates the journals and updates the default cache file. */
    public static Snapshot computeAndCache(Path conversations, Path quotaReadings, Path cacheFile,
                                           Instant now, Duration window) {
        Snapshot snapshot = UsageRegressionDetector.evaluateFromDisk(conversations, quotaReadings, now, window);
        try {
            write(cacheFile, snapshot);
        } catch (IOException ignored) {
            // Cache write failure must never block displaying computed alarms.
        }
        return snapshot;
    }

    /**
     * Triggers one background refresh if none is already in flight. Never blocks the caller and
     * swallows all I/O failures so chat startup or capabilities probes cannot fail on disk issues.
     */
    public static void refreshAsyncIfStale(Consumer<Snapshot> onRefreshed) {
        Optional<Snapshot> cached = readCached();
        if (cached.isPresent() && !isStale(cached.get(), Instant.now())) {
            return;
        }
        if (!REFRESH_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        Path conversations = UsageCostCommand.defaultConversations();
        Path quotaReadings = QuotaReadingJournal.defaultPath();
        Path cacheFile = defaultPath();
        EXECUTOR.submit(() -> {
            try {
                Snapshot fresh = computeAndCache(conversations, quotaReadings, cacheFile,
                        Instant.now(), UsageRegressionDetector.DEFAULT_WINDOW);
                if (onRefreshed != null) {
                    onRefreshed.accept(fresh);
                }
            } catch (RuntimeException ignored) {
                // Background alarm scans are advisory only.
            } finally {
                REFRESH_IN_FLIGHT.set(false);
            }
        });
    }
}
