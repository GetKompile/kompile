/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.modelmanager.xet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Bounded, content-addressed on-disk LRU cache for compressed Xet XORB chunk ranges.
 *
 * <p>Layout: {@code <cacheDir>/<xorbHash[0..2)>/<xorbHash>/<chunkStart>-<chunkEnd>.xorb}.
 * Storing compressed serialized XORB ranges keeps disk usage small while enabling cross-model
 * and cross-quantization deduplication across all Kompile downloaders. Any cached range
 * {@code [a, b)} covering a requested range {@code [s, e)} ({@code a <= s && e <= b}) is
 * sliced locally via {@link XorbDecoder#sliceSerializedRange} with zero network traffic.</p>
 */
public final class XetChunkCache {

    private static final Logger log = LoggerFactory.getLogger(XetChunkCache.class);
    public static final String CACHE_DIR_PROP = "kompile.xet.cache.dir";
    public static final String CACHE_DIR_ENV = "KOMPILE_XET_CACHE_DIR";
    public static final String CACHE_MAX_BYTES_PROP = "kompile.xet.cache.maxBytes";
    public static final String CACHE_MAX_BYTES_ENV = "KOMPILE_XET_CACHE_MAX_BYTES";
    public static final long DEFAULT_MAX_BYTES = 8L * 1024L * 1024L * 1024L; // 8 GiB
    private static final long EVICT_CHECK_WRITE_STRIDE = 128L * 1024L * 1024L; // 128 MiB
    private static final Pattern RANGE_FILE_PATTERN = Pattern.compile("^([0-9]+)-([0-9]+)\\.xorb$");
    private static final Pattern SAFE_HEX_64 = Pattern.compile("^[0-9a-f]{64}$");

    private static volatile XetChunkCache defaultInstance;

    private final Path rootDir;
    private final long maxBytes;
    private final AtomicLong bytesWrittenSincePrune = new AtomicLong(0L);
    private final AtomicBoolean pruning = new AtomicBoolean(false);
    private final AtomicLong hits = new AtomicLong(0L);
    private final AtomicLong misses = new AtomicLong(0L);

    public XetChunkCache(Path rootDir, long maxBytes) {
        this.rootDir = rootDir.toAbsolutePath().normalize();
        this.maxBytes = Math.max(0L, maxBytes);
    }

    public static XetChunkCache defaultCache() {
        XetChunkCache existing = defaultInstance;
        if (existing != null) {
            return existing;
        }
        synchronized (XetChunkCache.class) {
            if (defaultInstance == null) {
                defaultInstance = new XetChunkCache(resolveDefaultCacheDir(), resolveDefaultMaxBytes());
            }
            return defaultInstance;
        }
    }

    public boolean isEnabled() {
        return maxBytes > 0L;
    }

    public Path rootDir() {
        return rootDir;
    }

    public long maxBytes() {
        return maxBytes;
    }

    public long hitCount() {
        return hits.get();
    }

    public long missCount() {
        return misses.get();
    }

    /**
     * Looks up serialized XORB bytes for {@code (xorbHash, [wantStart, wantEnd))}.
     * Returns {@code null} on cache miss or corrupt entry.
     */
    public byte[] get(String xorbHash, int wantStart, int wantEnd) {
        if (!isEnabled() || wantStart < 0 || wantEnd <= wantStart) {
            return null;
        }
        String normalizedHash = normalizeHash(xorbHash);
        if (normalizedHash == null) {
            return null;
        }
        Path xorbDir = xorbDirectory(normalizedHash);
        if (!Files.isDirectory(xorbDir)) {
            misses.incrementAndGet();
            return null;
        }

        // Fast path: exact match
        Path exact = xorbDir.resolve(wantStart + "-" + wantEnd + ".xorb");
        if (Files.isRegularFile(exact)) {
            byte[] data = readAndTouch(exact);
            if (data != null && XorbDecoder.isValidSerializedRange(data, wantEnd - wantStart)) {
                hits.incrementAndGet();
                return data;
            }
            deleteQuietly(exact);
        }

        // Superset path: any cached [a, b) with a <= wantStart && wantEnd <= b
        try (Stream<Path> entries = Files.list(xorbDir)) {
            List<Path> candidates = entries.toList();
            for (Path candidate : candidates) {
                String name = candidate.getFileName().toString();
                Matcher m = RANGE_FILE_PATTERN.matcher(name);
                if (!m.matches()) {
                    continue;
                }
                int a = Integer.parseInt(m.group(1));
                int b = Integer.parseInt(m.group(2));
                if (a <= wantStart && wantEnd <= b) {
                    byte[] full = readAndTouch(candidate);
                    if (full == null) {
                        continue;
                    }
                    byte[] sliced = XorbDecoder.sliceSerializedRange(full, a, b, wantStart, wantEnd);
                    if (sliced != null) {
                        hits.incrementAndGet();
                        return sliced;
                    }
                    deleteQuietly(candidate);
                }
            }
        } catch (IOException | NumberFormatException ignored) {
            // Treat unreadable cache dir as miss.
        }
        misses.incrementAndGet();
        return null;
    }

    /**
     * Atomically stores compressed serialized XORB range bytes in the cache.
     */
    public void put(String xorbHash, int chunkStart, int chunkEnd, byte[] serializedBytes) {
        if (!isEnabled() || serializedBytes == null || serializedBytes.length == 0
                || chunkStart < 0 || chunkEnd <= chunkStart) {
            return;
        }
        if (serializedBytes.length > maxBytes) {
            return;
        }
        String normalizedHash = normalizeHash(xorbHash);
        if (normalizedHash == null) {
            return;
        }
        Path xorbDir = xorbDirectory(normalizedHash);
        Path target = xorbDir.resolve(chunkStart + "-" + chunkEnd + ".xorb");
        if (Files.isRegularFile(target)) {
            return;
        }
        Path tmp = null;
        try {
            Files.createDirectories(xorbDir);
            tmp = Files.createTempFile(xorbDir, "." + chunkStart + "-" + chunkEnd + "-", ".tmp");
            Files.write(tmp, serializedBytes);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
            if (bytesWrittenSincePrune.addAndGet(serializedBytes.length) >= EVICT_CHECK_WRITE_STRIDE) {
                bytesWrittenSincePrune.set(0L);
                evictIfNeeded();
            }
        } catch (IOException e) {
            log.debug("Failed writing Xet cache entry {}/{}-{}: {}", normalizedHash, chunkStart, chunkEnd, e.getMessage());
        } finally {
            if (tmp != null) {
                deleteQuietly(tmp);
            }
        }
    }

    /**
     * Evicts least-recently-used {@code .xorb} entries if total cache usage exceeds {@link #maxBytes}.
     */
    public void evictIfNeeded() {
        if (!isEnabled() || !Files.isDirectory(rootDir)) {
            return;
        }
        if (!pruning.compareAndSet(false, true)) {
            return;
        }
        try {
            record CacheEntry(Path path, long size, long mtimeMs) { }
            List<CacheEntry> entries = new ArrayList<>();
            long totalBytes = 0L;
            try (Stream<Path> walk = Files.walk(rootDir, 4)) {
                List<Path> paths = walk.filter(p -> Files.isRegularFile(p)
                        && p.getFileName().toString().endsWith(".xorb")).toList();
                for (Path p : paths) {
                    try {
                        long sz = Files.size(p);
                        long mtime = Files.getLastModifiedTime(p).toMillis();
                        entries.add(new CacheEntry(p, sz, mtime));
                        totalBytes += sz;
                    } catch (IOException ignored) {
                        // Concurrent delete; skip.
                    }
                }
            } catch (IOException ignored) {
                return;
            }
            if (totalBytes <= maxBytes) {
                return;
            }
            long targetBytes = (long) (maxBytes * 0.85);
            entries.sort(Comparator.comparingLong(CacheEntry::mtimeMs));
            for (CacheEntry entry : entries) {
                if (totalBytes <= targetBytes) {
                    break;
                }
                if (deleteQuietly(entry.path())) {
                    totalBytes -= entry.size();
                }
            }
        } finally {
            pruning.set(false);
        }
    }

    private Path xorbDirectory(String normalizedHash) {
        return rootDir.resolve(normalizedHash.substring(0, 2)).resolve(normalizedHash);
    }

    private static byte[] readAndTouch(Path file) {
        try {
            byte[] data = Files.readAllBytes(file);
            try {
                Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
            } catch (IOException ignored) {
                // Best-effort LRU touch.
            }
            return data;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static boolean deleteQuietly(Path path) {
        try {
            return Files.deleteIfExists(path);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String normalizeHash(String hash) {
        if (hash == null) {
            return null;
        }
        String lower = hash.trim().toLowerCase(Locale.ROOT);
        return SAFE_HEX_64.matcher(lower).matches() ? lower : null;
    }

    public static Path resolveDefaultCacheDir() {
        String configured = System.getProperty(CACHE_DIR_PROP);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(CACHE_DIR_ENV);
        }
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.trim());
        }
        return Path.of(System.getProperty("user.home"), ".kompile", "cache", "xet");
    }

    public static long resolveDefaultMaxBytes() {
        String configured = System.getProperty(CACHE_MAX_BYTES_PROP);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(CACHE_MAX_BYTES_ENV);
        }
        if (configured != null && !configured.isBlank()) {
            try {
                return Math.max(0L, Long.parseLong(configured.trim()));
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return DEFAULT_MAX_BYTES;
    }
}
