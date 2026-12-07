package ai.kompile.cli.common.metrics;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.locks.ReentrantLock;

/** Stable OS lock inodes shared by all catalog writers and maintenance operations. */
public final class ToolJournalFiles {
    private ToolJournalFiles() { }
    // Fixed stripes avoid retaining every session path after its payloads are purged.
    private static final ReentrantLock[] LOCKS = java.util.stream.IntStream.range(0, 64)
            .mapToObj(ignored -> new ReentrantLock()).toArray(ReentrantLock[]::new);

    @FunctionalInterface public interface IOAction<T> { T run() throws IOException; }

    private static final java.util.Map<Path, SharedLease> SHARED = new java.util.HashMap<>();
    private static final java.util.Map<Path, Thread> EXCLUSIVE_OWNER = new java.util.HashMap<>();
    private static final java.util.Set<Path> MAINTENANCE_HELD = new java.util.HashSet<>();
    private static final ThreadLocal<java.util.Map<Path, Integer>> THREAD_SHARED_HOLDS =
            ThreadLocal.withInitial(java.util.HashMap::new);

    private static final class SharedLease {
        final FileChannel channel;
        final FileLock lock;
        int holders = 1;
        SharedLease(FileChannel channel, FileLock lock) { this.channel = channel; this.lock = lock; }
    }

    private static final long[] CROSS_PROCESS_LOCK_BACKOFF_MS = {15, 30, 60, 120, 200, 300, 400, 500, 500, 500, 500, 500, 500, 500};
    private static final long[] SAME_JVM_LOCK_BACKOFF_MS = {15, 30, 60};
    private static final long[] EXCLUSIVE_LOCK_BACKOFF_MS = {15, 30, 60, 120, 200};
    private static final long SAME_JVM_COOPERATIVE_WAIT_MS = 4500L;

    /**
     * Serializes maintenance operations (retention, archive packing, trash purge, restore,
     * pinning, journal compaction) against each other without blocking active chat writers
     * on {@code .retention.lock}.
     */
    public static <T> T exclusiveMaintenance(Path root, String busyMessage, IOAction<T> action) throws IOException {
        Path file = root.toAbsolutePath().normalize().resolve(".maintenance.lock"); safe(file);
        synchronized (MAINTENANCE_HELD) {
            if (!MAINTENANCE_HELD.add(file)) {
                throw new IOException(busyMessage);
            }
        }
        try {
            Files.createDirectories(file.getParent());
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock lock = channel.tryLock()) {
                if (lock == null) {
                    throw new IOException(busyMessage);
                }
                return action.run();
            } catch (java.nio.channels.OverlappingFileLockException busy) {
                throw new IOException(busyMessage, busy);
            }
        } finally {
            synchronized (MAINTENANCE_HELD) {
                MAINTENANCE_HELD.remove(file);
            }
        }
    }

    /**
     * Acquires an exclusive {@code .retention.lock} for a brief hot-state mutation (such as
     * retiring or restoring a single session), waiting up to {@code maxWaitMs} for concurrent
     * shared leases to finish and notifying waiting same-JVM shared callers immediately on release.
     */
    public static <T> T exclusiveRetention(Path root, long maxWaitMs, String busyMessage, IOAction<T> action)
            throws IOException {
        Path file = root.toAbsolutePath().normalize().resolve(".retention.lock"); safe(file);
        if (hasThreadSharedHold(file)) {
            throw new IOException(busyMessage);
        }
        long deadlineNanos = System.nanoTime()
                + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0L, maxWaitMs));
        int attempt = 0;
        while (true) {
            FileChannel acquiredChannel = null;
            FileLock acquiredLock = null;
            Throwable cause = null;
            synchronized (SHARED) {
                while (SHARED.containsKey(file) || EXCLUSIVE_OWNER.containsKey(file)) {
                    if (EXCLUSIVE_OWNER.get(file) == Thread.currentThread()) {
                        throw new IOException(busyMessage);
                    }
                    long remainingMs = remainingMillis(deadlineNanos);
                    if (remainingMs <= 0L) {
                        throw new IOException(busyMessage);
                    }
                    try {
                        SHARED.wait(remainingMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(busyMessage, interrupted);
                    }
                }
                Files.createDirectories(file.getParent());
                FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                try {
                    FileLock lock = channel.tryLock();
                    if (lock != null) {
                        EXCLUSIVE_OWNER.put(file, Thread.currentThread());
                        acquiredChannel = channel;
                        acquiredLock = lock;
                    } else {
                        channel.close();
                    }
                } catch (java.nio.channels.OverlappingFileLockException busy) {
                    cause = busy;
                    try { channel.close(); } catch (IOException closeFailure) { busy.addSuppressed(closeFailure); }
                } catch (IOException failure) {
                    try { channel.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
                    throw failure;
                }
            }
            if (acquiredLock != null) {
                try {
                    return action.run();
                } finally {
                    synchronized (SHARED) {
                        try {
                            try { acquiredLock.release(); } finally { acquiredChannel.close(); }
                        } finally {
                            EXCLUSIVE_OWNER.remove(file);
                            SHARED.notifyAll();
                        }
                    }
                }
            }
            long remainingMs = remainingMillis(deadlineNanos);
            if (remainingMs <= 0L) {
                throw new IOException(busyMessage, cause);
            }
            long sleepMs = EXCLUSIVE_LOCK_BACKOFF_MS[Math.min(attempt++, EXCLUSIVE_LOCK_BACKOFF_MS.length - 1)];
            try {
                Thread.sleep(Math.min(sleepMs, remainingMs));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(busyMessage, interrupted);
            }
        }
    }

    /** Reuses one shared OS lease across nested/concurrent publishers in this JVM. */
    public static <T> T sharedRetention(Path root, IOAction<T> action) throws IOException {
        return sharedRetention(root, true, action);
    }

    /**
     * Reuses one shared OS lease across nested/concurrent publishers in this JVM,
     * optionally retrying brief retention-lock contention before failing.
     */
    public static <T> T sharedRetention(Path root, boolean retryOnContention, IOAction<T> action) throws IOException {
        Path file = root.toAbsolutePath().normalize().resolve(".retention.lock"); safe(file);
        SharedLease lease = acquireSharedRetentionLease(file, retryOnContention);
        try { return action.run(); }
        finally {
            decrementThreadSharedHold(file);
            synchronized (SHARED) {
                if (--lease.holders == 0) {
                    SHARED.remove(file);
                    try {
                        try { lease.lock.release(); } finally { lease.channel.close(); }
                    } finally {
                        SHARED.notifyAll();
                    }
                }
            }
        }
    }

    private static SharedLease acquireSharedRetentionLease(Path file, boolean retryOnContention) throws IOException {
        long cooperativeDeadlineNanos = System.nanoTime()
                + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(SAME_JVM_COOPERATIVE_WAIT_MS);
        int attempt = 0;
        while (true) {
            boolean sameJvmContention = false;
            java.nio.channels.OverlappingFileLockException overlap = null;
            synchronized (SHARED) {
                while (EXCLUSIVE_OWNER.containsKey(file)) {
                    if (!retryOnContention || EXCLUSIVE_OWNER.get(file) == Thread.currentThread()) {
                        throw new IOException("Conversation retention is active (" + file + " is exclusively locked)");
                    }
                    long remainingMs = remainingMillis(cooperativeDeadlineNanos);
                    if (remainingMs <= 0L) {
                        throw new IOException("Conversation retention is active (" + file + " is exclusively locked)");
                    }
                    try {
                        SHARED.wait(remainingMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Conversation retention is active (" + file + " is exclusively locked)", interrupted);
                    }
                }
                SharedLease existing = SHARED.get(file);
                if (existing != null) {
                    existing.holders++;
                    incrementThreadSharedHold(file);
                    return existing;
                }
                Files.createDirectories(file.getParent());
                FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                        StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                try {
                    FileLock lock = channel.tryLock(0, Long.MAX_VALUE, true);
                    if (lock != null) {
                        SharedLease lease = new SharedLease(channel, lock);
                        SHARED.put(file, lease);
                        incrementThreadSharedHold(file);
                        return lease;
                    }
                    channel.close();
                } catch (java.nio.channels.OverlappingFileLockException busy) {
                    sameJvmContention = true;
                    overlap = busy;
                    try { channel.close(); } catch (IOException closeFailure) { busy.addSuppressed(closeFailure); }
                } catch (IOException failure) {
                    try { channel.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
                    throw failure;
                }
            }
            long[] schedule = sameJvmContention ? SAME_JVM_LOCK_BACKOFF_MS : CROSS_PROCESS_LOCK_BACKOFF_MS;
            if (!retryOnContention || attempt >= schedule.length) {
                throw new IOException("Conversation retention is active (" + file + " is exclusively locked)", overlap);
            }
            try {
                Thread.sleep(schedule[attempt++]);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Conversation retention is active (" + file + " is exclusively locked)", overlap);
            }
        }
    }

    private static long remainingMillis(long deadlineNanos) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) return 0L;
        return Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remainingNanos));
    }

    private static void incrementThreadSharedHold(Path file) {
        THREAD_SHARED_HOLDS.get().merge(file, 1, Integer::sum);
    }

    private static void decrementThreadSharedHold(Path file) {
        java.util.Map<Path, Integer> holds = THREAD_SHARED_HOLDS.get();
        Integer count = holds.get(file);
        if (count == null || count <= 1) {
            holds.remove(file);
        } else {
            holds.put(file, count - 1);
        }
    }

    private static boolean hasThreadSharedHold(Path file) {
        Integer count = THREAD_SHARED_HOLDS.get().get(file);
        return count != null && count > 0;
    }

    public static void safe(Path path) throws IOException {
        ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(path, "Symlinked journal path");
    }

    public static Path lockPath(Path file) {
        return file.resolveSibling("." + file.getFileName() + ".lock");
    }

    public static <T> T locked(Path file, IOAction<T> action) throws IOException {
        Path lockFile = lockPath(file.toAbsolutePath().normalize());
        safe(file); safe(lockFile);
        ReentrantLock local = LOCKS[Math.floorMod(lockFile.hashCode(), LOCKS.length)];
        local.lock();
        try {
            Files.createDirectories(lockFile.getParent());
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock lock = channel.lock()) {
                return action.run();
            }
        } finally { local.unlock(); }
    }

    /** Pair stays serialized with compaction across both JVM threads and processes. */
    public static void appendCatalog(Path directory, String session, String jsonLine) throws IOException {
        ToolCallUsageJournal.validateSessionKey(session);
        if (!session.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*") || session.contains(".."))
            throw new IOException("Unsafe catalog session ID");
        Path combined = directory.resolve("all-tool-calls.jsonl");
        locked(combined, () -> {
            Path perSession = directory.resolve(session + ".jsonl"); safe(perSession);
            Path purged = directory.getParent().resolve(".purged").resolve(session); safe(purged);
            if (Files.exists(purged, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Session was permanently purged; use a new session ID");
            Files.writeString(perSession, jsonLine, StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                    LinkOption.NOFOLLOW_LINKS);
            Files.writeString(combined, jsonLine, StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                    LinkOption.NOFOLLOW_LINKS);
            return null;
        });
    }
}
