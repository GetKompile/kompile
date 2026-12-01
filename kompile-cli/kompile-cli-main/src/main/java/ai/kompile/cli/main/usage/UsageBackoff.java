/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Usage-endpoint backoff shared by every Kompile process, in
 * {@code ~/.kompile/usage/usage-backoff.json}. A 429 from a vendor's usage endpoint stops every
 * process from querying that endpoint with that credential until the vendor's {@code Retry-After}
 * (at most {@link #MOST_RETRY_AFTER}) or, without one, 1, 2, 4 … {@link #LONGEST} minutes for
 * consecutive 429s. A success clears the entry. Keys are keyed hashes of host and credential, never
 * the credential. Never throws: an unreadable file means no backoff.
 */
public final class UsageBackoff {
    static final String FILE = "usage-backoff.json";
    static final Duration FIRST = Duration.ofMinutes(1);
    static final Duration LONGEST = Duration.ofMinutes(30);
    static final Duration MOST_RETRY_AFTER = Duration.ofHours(1);
    /** Entries whose backoff ended this long ago are dropped, which also resets their strike count. */
    private static final Duration FORGET_AFTER = Duration.ofDays(1);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private UsageBackoff() { }

    public static Path defaultPath() {
        return QuotaReadingJournal.defaultPath().resolveSibling(FILE);
    }

    /** The backoff key of {@code credential} at {@code host}; null when no keyed hash can be made. */
    public static String key(String host, String credential) {
        if (host == null || host.isBlank() || credential == null || credential.isBlank()) return null;
        return UsageAccounts.key("usage-gate", "", host.toLowerCase(Locale.ROOT), credential);
    }

    /** When {@code key}'s backoff ends, if it has not ended by {@code now}; otherwise null. */
    public static Instant blockedUntil(Path file, String key, Instant now) {
        if (file == null || key == null || !Files.isRegularFile(file)) return null;
        try {
            Instant until = instant(MAPPER.readTree(Files.readString(file)).path(key).path("until"));
            return until != null && until.isAfter(now) ? until : null;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * Records a 429 for {@code key} and returns when its backoff ends. A null {@code file} or
     * {@code key} records nothing and returns the first backoff's end.
     */
    public static Instant strike(Path file, String key, Instant now, Duration retryAfter) {
        Instant[] until = {now.plus(delay(1, retryAfter))};
        if (file == null || key == null) return until[0];
        try {
            update(file, now, root -> {
                JsonNode previous = root.path(key);
                int strikes = Math.max(0, previous.path("strikes").asInt(0)) + 1;
                Instant next = now.plus(delay(strikes, retryAfter));
                Instant earlier = instant(previous.path("until"));
                if (earlier != null && earlier.isAfter(next)) next = earlier;
                until[0] = next;
                root.putObject(key).put("until", next.toString()).put("strikes", strikes);
            });
        } catch (IOException | RuntimeException unwritable) {
            // Only this lookup knows about the backoff; the next 429 records it again.
        }
        return until[0];
    }

    /** A success: {@code key} is no longer backed off. */
    public static void clear(Path file, String key) {
        if (file == null || key == null || !Files.isRegularFile(file)) return;
        try {
            // Most successes have nothing to clear: check before taking the lock.
            if (!MAPPER.readTree(Files.readString(file)).has(key)) return;
            update(file, Instant.now(), root -> root.remove(key));
        } catch (IOException | RuntimeException unwritable) {
            // The entry expires on its own.
        }
    }

    static Duration delay(int strikes, Duration retryAfter) {
        if (retryAfter != null && !retryAfter.isNegative() && !retryAfter.isZero()) {
            return retryAfter.compareTo(MOST_RETRY_AFTER) > 0 ? MOST_RETRY_AFTER : retryAfter;
        }
        Duration delay = FIRST.multipliedBy(1L << Math.min(Math.max(strikes - 1, 0), 10));
        return delay.compareTo(LONGEST) > 0 ? LONGEST : delay;
    }

    private static void update(Path file, Instant now, Consumer<ObjectNode> change) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(channel.size(), 1024 * 1024));
            while (buffer.hasRemaining() && channel.read(buffer) > 0) { }
            ObjectNode root;
            try {
                JsonNode parsed = buffer.position() == 0 ? null : MAPPER.readTree(buffer.array(), 0, buffer.position());
                root = parsed instanceof ObjectNode object ? object : MAPPER.createObjectNode();
            } catch (IOException malformed) {
                root = MAPPER.createObjectNode();
            }
            List<String> expired = new ArrayList<>();
            root.fields().forEachRemaining(entry -> {
                Instant until = instant(entry.getValue().path("until"));
                if (until == null || until.plus(FORGET_AFTER).isBefore(now)) expired.add(entry.getKey());
            });
            root.remove(expired);
            change.accept(root);
            channel.truncate(0);
            channel.write(ByteBuffer.wrap(MAPPER.writeValueAsBytes(root)), 0);
        }
    }

    private static Instant instant(JsonNode node) {
        if (node == null || !node.isTextual()) return null;
        try {
            return Instant.parse(node.asText());
        } catch (RuntimeException malformed) {
            return null;
        }
    }
}
