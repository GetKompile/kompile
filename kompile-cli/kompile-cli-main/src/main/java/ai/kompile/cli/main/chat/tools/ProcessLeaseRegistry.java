/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.project.LocalSubprocessWatchdog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * User-wide record of the background commands every kompile chat and MCP session is running.
 *
 * <p>A session's own bookkeeping dies with its JVM: a SIGKILL or the kernel OOM killer skips
 * shutdown hooks, and the builds it launched keep running, reparented to init. One lease file per
 * running command under {@code ~/.kompile/run/process-leases/} lets any live session see every
 * session's commands, so the process watchdog can rank all of them for a memory-pressure kill and
 * reap the ones whose owning session is gone. Every PID is paired with its OS start time, so a
 * reused PID is never signalled.</p>
 *
 * <p>A session that kills another session's command writes the reason beside its lease first;
 * the owner reads it when its waiter sees the exit, so its consumers learn why the process died.</p>
 */
final class ProcessLeaseRegistry {

    /** Overrides the lease directory; tests point it into the build directory. */
    static final String DIR_PROPERTY = "kompile.process.leases.dir";
    static final String LOG_PREFIX = "[kompile process watchdog] ";

    private static final String KILL_STAMP = ".pressure-kill";
    private static final String REASON_SUFFIX = ".reason";
    private static final Duration START_TOLERANCE = Duration.ofSeconds(1);
    private static final Duration UNREADABLE_LEASE_AGE = Duration.ofMinutes(1);
    private static final long TERM_GRACE_MILLIS = 2_000L;
    private static final long EVENT_LOG_MAX_BYTES = 5L * 1024 * 1024;
    private static final int COMMAND_LIMIT = 500;
    private static final ObjectMapper JSON = JsonUtils.standardMapper();
    /** FileLock is per JVM: managers sharing a JVM must serialize before taking it. */
    private static final Object KILL_STAMP_LOCK = new Object();

    /** One running command, owned by the session JVM {@code ownerPid}. */
    record Lease(Path file, long ownerPid, Instant ownerStart, String sessionId, String processId,
                 long pid, Instant osStart, String command, String outputFile, long declaredRamMb) {
        Lease(Path file, long ownerPid, Instant ownerStart, String sessionId, String processId,
              long pid, Instant osStart, String command, String outputFile) {
            this(file, ownerPid, ownerStart, sessionId, processId, pid, osStart, command, outputFile, 0L);
        }

        String key() {
            String name = file.getFileName().toString();
            return name.substring(0, name.length() - ".json".length());
        }

        String label() {
            return sessionId + "/" + processId + " (pid " + pid + ")";
        }
    }

    /** A live leased command and the resident memory of its whole process tree. */
    record Candidate(Lease lease, ProcessHandle handle, long treeRssMb) {
        long declaredRamMb() {
            return lease.declaredRamMb();
        }

        /** The tree broke its resource-policy declaration. */
        boolean overDeclared() {
            return declaredRamMb() > 0 && treeRssMb > declaredRamMb();
        }
    }

    private final Path dir;
    private final Path eventLog;
    private final Map<Path, Lease> cache = new ConcurrentHashMap<>();

    ProcessLeaseRegistry(Path dir, Path eventLog) {
        this.dir = dir;
        this.eventLog = eventLog;
    }

    static ProcessLeaseRegistry defaultRegistry() {
        String override = System.getProperty(DIR_PROPERTY);
        if (override != null && !override.isBlank()) {
            Path dir = Path.of(override);
            return new ProcessLeaseRegistry(dir, dir.resolve("process-watchdog.log"));
        }
        return new ProcessLeaseRegistry(
                KompileHome.runtimeDirectory().toPath().resolve("process-leases"),
                KompileHome.homeDirectory().toPath().resolve("logs").resolve("process-watchdog.log"));
    }

    Path eventLog() {
        return eventLog;
    }

    // ── Leases ────────────────────────────────────────────────────────────────

    /**
     * Record a command this JVM launched. Returns null when it cannot be recorded safely (no OS
     * start time to verify the PID by, or an unwritable directory): watchdog bookkeeping never
     * fails a launch.
     */
    Lease register(String sessionId, String processId, ProcessHandle child, Instant osStart,
                   String command, Path outputFile) {
        return register(sessionId, processId, child, osStart, command, outputFile, 0L);
    }

    /** As above, with the RAM its resource-policy rule declared (0 when undeclared). */
    Lease register(String sessionId, String processId, ProcessHandle child, Instant osStart,
                   String command, Path outputFile, long declaredRamMb) {
        ProcessHandle self = ProcessHandle.current();
        return register(self.pid(), self.info().startInstant().orElse(null), sessionId, processId,
                child, osStart, command, outputFile, declaredRamMb);
    }

    /** As {@link #register(String, String, ProcessHandle, Instant, String, Path)}, for an explicit owner JVM. */
    Lease register(long ownerPid, Instant ownerStart, String sessionId, String processId, ProcessHandle child,
                   Instant osStart, String command, Path outputFile) {
        return register(ownerPid, ownerStart, sessionId, processId, child, osStart, command, outputFile, 0L);
    }

    Lease register(long ownerPid, Instant ownerStart, String sessionId, String processId, ProcessHandle child,
                   Instant osStart, String command, Path outputFile, long declaredRamMb) {
        if (child == null || osStart == null) return null;
        Path file = dir.resolve(ownerPid + "-" + child.pid() + ".json");
        Lease lease = new Lease(file, ownerPid, ownerStart, sessionId,
                processId, child.pid(), osStart, truncate(command),
                outputFile == null ? null : outputFile.toString(), Math.max(0L, declaredRamMb));
        try {
            Files.createDirectories(dir);
            ObjectNode node = JSON.createObjectNode();
            node.put("ownerPid", lease.ownerPid());
            if (lease.ownerStart() != null) node.put("ownerStart", lease.ownerStart().toString());
            node.put("sessionId", sessionId);
            node.put("processId", processId);
            node.put("pid", lease.pid());
            node.put("osStart", osStart.toString());
            node.put("command", lease.command());
            if (lease.outputFile() != null) node.put("outputFile", lease.outputFile());
            if (lease.declaredRamMb() > 0) node.put("declaredRamMb", lease.declaredRamMb());
            Path temp = Files.createTempFile(dir, ".lease-", ".tmp");
            try {
                Files.writeString(temp, JSON.writeValueAsString(node));
                try {
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
            cache.put(file, lease);
            return lease;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    void release(Lease lease) {
        if (lease == null) return;
        cache.remove(lease.file());
        try {
            Files.deleteIfExists(lease.file());
            Files.deleteIfExists(reasonFile(lease));
        } catch (IOException ignored) {
            // A leftover lease of a dead command is dropped by the next sweep.
        }
    }

    /** Every readable lease, from every session. Lease files never change once written. */
    List<Lease> list() {
        List<Lease> leases = new ArrayList<>();
        Set<Path> seen = new HashSet<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.json")) {
            for (Path file : files) {
                seen.add(file);
                Lease lease = cache.computeIfAbsent(file, ProcessLeaseRegistry::read);
                if (lease != null) {
                    leases.add(lease);
                } else {
                    dropIfStale(file);
                }
            }
        } catch (NoSuchFileException e) {
            // No session has leased anything yet.
        } catch (IOException | RuntimeException e) {
            return leases;
        }
        cache.keySet().retainAll(seen);
        return leases;
    }

    private static Lease read(Path file) {
        try {
            JsonNode node = JSON.readTree(file.toFile());
            Instant osStart = instant(node.path("osStart").asText(null));
            long pid = node.path("pid").asLong(-1);
            long ownerPid = node.path("ownerPid").asLong(-1);
            if (osStart == null || pid <= 0 || ownerPid <= 0) return null;
            return new Lease(file, ownerPid, instant(node.path("ownerStart").asText(null)),
                    node.path("sessionId").asText(""), node.path("processId").asText(""),
                    pid, osStart, node.path("command").asText(""), node.path("outputFile").asText(null),
                    Math.max(0L, node.path("declaredRamMb").asLong(0)));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** A lease that stays unreadable past a write's lifetime is debris, not a command. */
    private static void dropIfStale(Path file) {
        try {
            Instant modified = Files.getLastModifiedTime(file).toInstant();
            if (modified.plus(UNREADABLE_LEASE_AGE).isBefore(Instant.now())) Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // Gone already, or not ours to remove.
        }
    }

    // ── Liveness ──────────────────────────────────────────────────────────────

    /** The live process {@code pid} that started at {@code start}, never a later reuse of the PID. */
    static Optional<ProcessHandle> matching(long pid, Instant start) {
        if (pid <= 0 || start == null) return Optional.empty();
        return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).filter(handle -> handle.info().startInstant()
                .map(actual -> Duration.between(actual, start).abs().compareTo(START_TOLERANCE) <= 0)
                .orElse(false));
    }

    static boolean ownerAlive(Lease lease) {
        if (lease.ownerStart() == null) {
            // Unverifiable owner: only a vanished PID proves it is gone.
            return ProcessHandle.of(lease.ownerPid()).map(ProcessHandle::isAlive).orElse(false);
        }
        return matching(lease.ownerPid(), lease.ownerStart()).isPresent();
    }

    static Optional<ProcessHandle> command(Lease lease) {
        return matching(lease.pid(), lease.osStart());
    }

    /** Resident memory of {@code root} and every process below it, in MB. */
    static long treeRssMb(ProcessHandle root) {
        return LocalSubprocessWatchdog.treeRssMb(root);
    }

    /** Live leased commands whose tree holds at least {@code minRssMb}, largest first. */
    List<Candidate> rankedByMemory(long minRssMb) {
        List<Candidate> candidates = new ArrayList<>();
        for (Lease lease : list()) {
            Optional<ProcessHandle> handle = command(lease);
            if (handle.isEmpty()) continue;
            long rss = treeRssMb(handle.get());
            if (rss >= Math.max(1L, minRssMb)) candidates.add(new Candidate(lease, handle.get(), rss));
        }
        candidates.sort(Comparator.comparingLong(Candidate::treeRssMb).reversed());
        return candidates;
    }

    /** {@link #rankedByMemory} in pressure-kill order; see {@link #orderForKill}. */
    List<Candidate> rankedForKill(long minRssMb) {
        return orderForKill(rankedByMemory(minRssMb));
    }

    /**
     * Pressure-kill order (design 3.5): first trees that exceed their declared RAM, largest
     * overrun first, since they broke their declaration; then undeclared trees, largest first;
     * then trees within their declaration, most recently started first. A long build that
     * stays within what it declared is the last resort.
     */
    static List<Candidate> orderForKill(List<Candidate> candidates) {
        List<Candidate> ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator.comparingInt(ProcessLeaseRegistry::killTier)
                .thenComparing((left, right) -> switch (killTier(left)) {
                    case 0 -> Long.compare(right.treeRssMb() - right.declaredRamMb(),
                            left.treeRssMb() - left.declaredRamMb());
                    case 1 -> Long.compare(right.treeRssMb(), left.treeRssMb());
                    default -> right.lease().osStart().compareTo(left.lease().osStart());
                }));
        return ordered;
    }

    static int killTier(Candidate candidate) {
        if (candidate.overDeclared()) return 0;
        return candidate.declaredRamMb() <= 0 ? 1 : 2;
    }

    /** Why this candidate was chosen, for the kill notice. */
    static String victimReason(Candidate candidate) {
        return switch (killTier(candidate)) {
            case 0 -> "it used " + candidate.treeRssMb() + " MB against a declared "
                    + candidate.declaredRamMb() + " MB";
            case 1 -> "it was the largest undeclared background command tree (" + candidate.treeRssMb() + " MB)";
            default -> "it was the most recently started tree (" + candidate.treeRssMb() + " MB, declared "
                    + candidate.declaredRamMb() + " MB)";
        };
    }

    // ── Killing ───────────────────────────────────────────────────────────────

    /**
     * Claim the single box-wide pressure kill allowed per cooldown. Every session sees the same
     * host pressure; without this, each would kill something in the same breath. A failure to
     * coordinate falls back to the caller's in-JVM cooldown rather than blocking enforcement.
     */
    boolean claimPressureKill(long cooldownMs) {
        synchronized (KILL_STAMP_LOCK) {
            try {
                Files.createDirectories(dir);
                try (FileChannel channel = FileChannel.open(dir.resolve(KILL_STAMP), StandardOpenOption.CREATE,
                        StandardOpenOption.READ, StandardOpenOption.WRITE);
                     FileLock ignored = channel.lock()) {
                    ByteBuffer buffer = ByteBuffer.allocate(32);
                    channel.read(buffer, 0);
                    long last = parseLong(new String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8));
                    long now = System.currentTimeMillis();
                    if (last > 0 && now >= last && now - last < cooldownMs) return false;
                    channel.truncate(0);
                    channel.write(ByteBuffer.wrap(Long.toString(now).getBytes(StandardCharsets.UTF_8)), 0);
                    return true;
                }
            } catch (IOException | RuntimeException e) {
                return true;
            }
        }
    }

    /**
     * Kill a command another session (or another manager in this JVM) owns. The reason is written
     * first so the owner can report it when its waiter sees the exit.
     */
    boolean killOwnedElsewhere(Lease lease, String reason) {
        Optional<ProcessHandle> handle = command(lease);
        if (handle.isEmpty()) return false;
        try {
            Files.writeString(reasonFile(lease), reason);
        } catch (IOException ignored) {
            // The kill still matters more than its explanation.
        }
        killTree(handle.get());
        return true;
    }

    /** The reason another session recorded for killing this lease's command, if any. */
    Optional<String> takeReason(Lease lease) {
        if (lease == null) return Optional.empty();
        try {
            Path file = reasonFile(lease);
            if (!Files.exists(file)) return Optional.empty();
            String reason = Files.readString(file).strip();
            Files.deleteIfExists(file);
            return reason.isEmpty() ? Optional.empty() : Optional.of(reason);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * Kill every command whose owning session is gone, with its process tree. The command's own
     * log gets the reason (its owner's writer is gone, so appending is safe), as does the event log.
     */
    int reapOrphans(Consumer<String> notices) {
        int reaped = 0;
        for (Lease lease : list()) {
            if (ownerAlive(lease)) continue;
            Optional<ProcessHandle> handle = command(lease);
            if (handle.isPresent()) {
                long rss = treeRssMb(handle.get());
                String reason = "orphaned: the kompile session that launched it (" + lease.sessionId()
                        + ", pid " + lease.ownerPid() + ") is gone";
                appendToCommandLog(lease, reason);
                killTree(handle.get());
                record("reaped", lease, rss, reason);
                if (notices != null) {
                    notices.accept("Process watchdog reaped " + lease.label() + " [" + abbreviate(lease.command())
                            + "], " + rss + " MB: " + reason);
                }
                reaped++;
            }
            release(lease);
        }
        return reaped;
    }

    private void appendToCommandLog(Lease lease, String reason) {
        if (lease.outputFile() == null) return;
        try {
            Path log = Path.of(lease.outputFile());
            if (Files.exists(log)) {
                Files.writeString(log, System.lineSeparator() + LOG_PREFIX + reason + System.lineSeparator(),
                        StandardOpenOption.APPEND);
            }
        } catch (IOException | RuntimeException ignored) {
            // The event log still records it.
        }
    }

    /** SIGTERM the whole tree (descendants are captured first: they reparent once the root dies), then SIGKILL survivors. */
    static void killTree(ProcessHandle root) {
        List<ProcessHandle> tree = new ArrayList<>(root.descendants().toList());
        tree.add(root);
        tree.forEach(ProcessHandle::destroy);
        try {
            CompletableFuture.allOf(tree.stream().map(ProcessHandle::onExit).toArray(CompletableFuture[]::new))
                    .get(TERM_GRACE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException e) {
            // Survivors are force-killed below.
        }
        for (ProcessHandle handle : tree) {
            if (handle.isAlive()) handle.destroyForcibly();
        }
    }

    // ── Event log ─────────────────────────────────────────────────────────────

    /** One line per watchdog action in {@code ~/.kompile/logs/process-watchdog.log}. */
    void record(String action, Lease lease, long rssMb, String reason) {
        String line = Instant.now() + " " + action + " pid=" + lease.pid() + " session=" + lease.sessionId()
                + " id=" + lease.processId() + " ownerPid=" + lease.ownerPid() + " rssMb=" + rssMb
                + " reason=\"" + reason + "\" command=\"" + abbreviate(lease.command()) + "\"";
        record(line);
    }

    synchronized void record(String line) {
        try {
            Files.createDirectories(eventLog.getParent());
            if (Files.exists(eventLog) && Files.size(eventLog) > EVENT_LOG_MAX_BYTES) {
                Files.move(eventLog, eventLog.resolveSibling(eventLog.getFileName() + ".1"),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(eventLog, line.replaceAll("[\\r\\n]+", " ") + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ignored) {
            // Logging must never break enforcement.
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static Path reasonFile(Lease lease) {
        return lease.file().resolveSibling(lease.file().getFileName() + REASON_SUFFIX);
    }

    private static Instant instant(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            return Instant.parse(text);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long parseLong(String text) {
        try {
            return Long.parseLong(text.strip());
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private static String truncate(String command) {
        if (command == null) return "";
        return command.length() <= COMMAND_LIMIT ? command : command.substring(0, COMMAND_LIMIT);
    }

    static String abbreviate(String command) {
        String flat = command == null ? "" : command.replaceAll("\\s+", " ").strip();
        return flat.length() <= 120 ? flat : flat.substring(0, 117) + "...";
    }
}
