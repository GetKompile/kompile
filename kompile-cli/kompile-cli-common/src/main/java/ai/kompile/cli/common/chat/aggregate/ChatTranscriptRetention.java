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

package ai.kompile.cli.common.chat.aggregate;

import ai.kompile.cli.common.metrics.ToolJournalFiles;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Session-wide retention for Kompile-owned conversation artifacts.
 *
 * <p>Retirement moves a session into {@code .trash}, never follows native transcript
 * links, and leaves a {@code .retired/<id>} tombstone for derived catalogs. Active
 * writer leases, live registry PIDs and {@code <id>.pinned} markers protect sessions.
 * Shared catalogs and provider-owned originals are not deleted. Trash is purged only
 * by an explicit operation after a grace period; retirement alone reclaims no disk.
 * {@link #packTrash} compresses a complete archive into one verified {@code files.tar.gz},
 * which is what reclaims space before a purge; restore unpacks it again.
 * The legacy deleted-count accessors describe retired sessions for compatibility.</p>
 */
public class ChatTranscriptRetention {

    private static final Logger log = LoggerFactory.getLogger(ChatTranscriptRetention.class);

    private static final String PACK_NAME = "files.tar.gz";
    private static final String PACK_TEMPORARY = PACK_NAME + ".tmp";
    private static final String UNPACK_TEMPORARY = "files.unpack.tmp";
    private static final long EXCLUSIVE_LOCK_WAIT_MS = 1500L;

    private enum RetireOutcome { RETIRED, PROTECTED, ALREADY_GONE }

    private final Policy policy;

    public ChatTranscriptRetention(Policy policy) {
        this.policy = policy;
    }

    public Result apply(File conversationsDir) {
        return apply(conversationsDir, false);
    }

    public synchronized Result apply(File conversationsDir, boolean dryRun) {
        if (conversationsDir == null) return Result.empty();
        Path root = conversationsDir.toPath().toAbsolutePath().normalize();
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return Result.empty();
        try {
            safe(root);
            if (dryRun) return applyLocked(root, true);
            // Serialize maintenance passes via .maintenance.lock so the read-only directory
            // scan never blocks active chat sessions; acquire exclusive .retention.lock only
            // briefly per retired/recovered session.
            return ToolJournalFiles.exclusiveMaintenance(root, "Another retention operation is running", () -> {
                recover(root);
                return applyLocked(root, false);
            });
        } catch (IOException | OverlappingFileLockException e) {
            log.warn("Conversation retention skipped: {}", e.getMessage());
            return new Result(0, 0, 0, List.of(), 0, 0, 0, List.of(e.getMessage()));
        }
    }

    private Result applyLocked(Path root, boolean dryRun) throws IOException {
        Set<String> active = activeSessions(root);
        List<Session> sessions = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        try (Stream<Path> files = Files.list(root)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                    for (String suffix : List.of(".txt", ".context.json", ".native-session.json"))
                        if (name.endsWith(suffix)) ids.add(name.substring(0, name.length() - suffix.length()));
                } else if (Files.isDirectory(file, NOFOLLOW_LINKS)) {
                    if (name.endsWith(".context")) ids.add(name.substring(0, name.length() - ".context".length()));
                    else if (Files.isDirectory(file.resolve("tool-results"), NOFOLLOW_LINKS)
                            || Files.isDirectory(file.resolve("result-cache"), NOFOLLOW_LINKS)) ids.add(name);
                }
            }
        }
        for (String id : ids) {
            if (!safeId(id)) continue;
            List<Path> paths = artifacts(root, id);
            long bytes = 0, budgetBytes = 0, modified = 0;
            Path scratchDir = root.resolve(id).resolve("tmp");
            for (Path path : paths) {
                long pathBytes = size(path);
                bytes += pathBytes;
                // Disposable per-session scratch (conversations/<id>/tmp) is managed by
                // SessionTmpGcTarget; counting it against the transcript size cap would
                // let one session's scratch files evict unrelated idle conversations.
                long scratchBytes = path.equals(root.resolve(id)) && Files.isDirectory(scratchDir, NOFOLLOW_LINKS)
                        ? size(scratchDir) : 0;
                budgetBytes += Math.max(0L, pathBytes - scratchBytes);
                modified = Math.max(modified, lastModified(path));
            }
            boolean isProtected = Files.exists(root.resolve(id + ".pinned"), NOFOLLOW_LINKS)
                    || active.contains(id) || publisherAlive(root, id);
            sessions.add(new Session(id, root.resolve(id + ".txt"), paths, bytes, budgetBytes, modified, isProtected));
        }
        sessions.sort(Comparator.comparingLong(Session::modified).thenComparing(Session::id));
        Map<String, Integer> counts = new HashMap<>();
        long initialBytes = 0;
        long retirableBytes = 0;
        for (Session session : sessions) {
            initialBytes += session.bytes;
            if (!session.initiallyProtected) {
                counts.merge(source(session.id), 1, Integer::sum);
                retirableBytes += session.budgetBytes;
            }
        }
        long archivedBytes = 0;
        int byAge = 0, byCount = 0, bySize = 0, protectedCount = 0;
        List<File> retired = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        long cutoff = policy.maxAge == null || policy.maxAge.isZero() ? Long.MIN_VALUE
                : Instant.now().minus(policy.maxAge).toEpochMilli();
        for (Session session : sessions) {
            boolean aged = session.modified < cutoff;
            boolean counted = policy.maxFilesPerSource > 0
                    && counts.getOrDefault(source(session.id), 0) > policy.maxFilesPerSource;
            boolean sized = policy.maxTotalBytes > 0 && retirableBytes > policy.maxTotalBytes;
            if (!aged && !counted && !sized) continue;
            if (session.initiallyProtected
                    || Files.exists(root.resolve(session.id + ".pinned"), NOFOLLOW_LINKS)
                    || active.contains(session.id) || publisherAlive(root, session.id)) {
                protectedCount++;
                if (!session.initiallyProtected) {
                    retirableBytes = Math.max(0L, retirableBytes - session.budgetBytes);
                    counts.merge(source(session.id), -1, Integer::sum);
                }
                continue;
            }
            if (dryRun) {
                // Reuse the stable writer-lock inode used by TranscriptLogScope without creating
                // any lock files on dry run.
                Path writer = writerLock(root, session.id);
                safe(writer);
                try (FileChannel channel = !Files.exists(writer, NOFOLLOW_LINKS) ? null
                        : FileChannel.open(writer, StandardOpenOption.WRITE);
                     FileLock lock = channel == null ? null : channel.tryLock()) {
                    if (channel != null && lock == null) {
                        protectedCount++;
                        retirableBytes = Math.max(0L, retirableBytes - session.budgetBytes);
                        counts.merge(source(session.id), -1, Integer::sum);
                        continue;
                    }
                    if (activeSessions(root).contains(session.id) || publisherAlive(root, session.id)
                            || Files.exists(root.resolve(session.id + ".pinned"), NOFOLLOW_LINKS)) {
                        protectedCount++;
                        retirableBytes = Math.max(0L, retirableBytes - session.budgetBytes);
                        counts.merge(source(session.id), -1, Integer::sum);
                        continue;
                    }
                    retired.add(session.transcript.toFile());
                    archivedBytes += session.bytes;
                    retirableBytes = Math.max(0L, retirableBytes - session.budgetBytes);
                    counts.merge(source(session.id), -1, Integer::sum);
                    if (aged) byAge++; else if (counted) byCount++; else bySize++;
                } catch (OverlappingFileLockException busy) {
                    protectedCount++;
                    retirableBytes = Math.max(0L, retirableBytes - session.budgetBytes);
                    counts.merge(source(session.id), -1, Integer::sum);
                } catch (IOException failure) {
                    log.warn("Could not retire conversation {}: {}", session.id, failure.getMessage());
                    failures.add(session.id + ": " + failure.getMessage());
                }
                continue;
            }
            // Acquire exclusive .retention.lock only for this single session's archive moves
            // so concurrent active chat sessions can interleave cleanly between sessions.
            try {
                RetireOutcome outcome = ToolJournalFiles.exclusiveRetention(root, EXCLUSIVE_LOCK_WAIT_MS,
                        "Another retention operation is running", () -> {
                            Path writer = writerLock(root, session.id);
                            safe(writer);
                            Files.createDirectories(writer.getParent());
                            try (FileChannel channel = FileChannel.open(writer, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                                 FileLock lock = channel.tryLock()) {
                                if (lock == null) return RetireOutcome.PROTECTED;
                                if (activeSessions(root).contains(session.id) || publisherAlive(root, session.id)
                                        || Files.exists(root.resolve(session.id + ".pinned"), NOFOLLOW_LINKS)) {
                                    return RetireOutcome.PROTECTED;
                                }
                                List<Path> currentPaths = artifacts(root, session.id);
                                if (currentPaths.isEmpty()) return RetireOutcome.ALREADY_GONE;
                                long currentModified = shallowLastModified(currentPaths);
                                if (currentModified > session.modified) {
                                    // Session received a write after the unlocked scan; skip it on this pass.
                                    return RetireOutcome.PROTECTED;
                                }
                                Session refreshed = new Session(session.id, session.transcript, currentPaths,
                                        session.bytes, session.budgetBytes, session.modified, false);
                                try {
                                    archive(root, refreshed);
                                    return RetireOutcome.RETIRED;
                                } catch (IOException archiveFailure) {
                                    log.warn("Could not retire conversation {}: {}", session.id, archiveFailure.getMessage());
                                    failures.add(session.id + ": " + archiveFailure.getMessage());
                                    return RetireOutcome.ALREADY_GONE;
                                }
                            } catch (OverlappingFileLockException busy) {
                                return RetireOutcome.PROTECTED;
                            }
                        });
                if (outcome == RetireOutcome.PROTECTED) {
                    protectedCount++;
                    retirableBytes = Math.max(0L, retirableBytes - session.budgetBytes);
                    counts.merge(source(session.id), -1, Integer::sum);
                } else if (outcome == RetireOutcome.RETIRED) {
                    retired.add(session.transcript.toFile());
                    archivedBytes += session.bytes;
                    retirableBytes = Math.max(0L, retirableBytes - session.budgetBytes);
                    counts.merge(source(session.id), -1, Integer::sum);
                    if (aged) byAge++; else if (counted) byCount++; else bySize++;
                    yieldBetweenExclusiveLocks();
                } else {
                    retirableBytes = Math.max(0L, retirableBytes - session.budgetBytes);
                    counts.merge(source(session.id), -1, Integer::sum);
                }
            } catch (IOException retentionBusy) {
                // Propagate retention-lock contention out of applyLocked instead of stalling
                // once per remaining candidate session.
                throw retentionBusy;
            }
        }
        return new Result(byAge, byCount, bySize, List.copyOf(retired), archivedBytes,
                initialBytes, protectedCount, List.copyOf(failures));
    }

    private static final List<String> SESSION_SIDECAR_SUFFIXES = List.of(
            ".context.json", ".context", ".native-session.json", ".attachments",
            ".metrics.json", ".token-usage.jsonl", ".title", ".todos.json", ".activity",
            ".ledger.jsonl", ".subagent.json", ".subagent-total.json", ".progress.jsonl",
            ".chat-config.json", ".chat-ui-config.json", ".model-ladder.json",
            ".web-permissions.json", ".workflow", ".bounded-loops.json",
            ".loops.json", ".broadcast-loops.json", ".reminders.json",
            ".policies.json", ".policy-enforce.json");

    private static List<Path> artifacts(Path root, String id) throws IOException {
        List<Path> paths = new ArrayList<>();
        for (String suffix : SESSION_SIDECAR_SUFFIXES) {
            Path path = root.resolve(id + suffix);
            safe(path);
            if (Files.exists(path, NOFOLLOW_LINKS)) paths.add(path);
        }
        Path sessionDir = root.resolve(id);
        safe(sessionDir);
        if (Files.exists(sessionDir, NOFOLLOW_LINKS)) paths.add(sessionDir);
        Path activity = root.resolve("kompile__" + id + ".activity");
        safe(activity);
        if (Files.exists(activity, NOFOLLOW_LINKS)) paths.add(activity);
        for (Path path : List.of(root.resolve("tool-calls").resolve(id + ".jsonl"),
                root.resolve("tool-calls/details").resolve(id))) {
            safe(path);
            if (Files.exists(path, NOFOLLOW_LINKS)) paths.add(path);
        }
        // Hide the listing/resume entry first. If the process dies midway, an incomplete
        // archive must not advertise a resumable transcript with missing context/payloads.
        Path transcript = root.resolve(id + ".txt");
        if (Files.exists(transcript, NOFOLLOW_LINKS)) paths.add(0, transcript);
        return paths;
    }

    private static boolean ownedPath(String id, String name) {
        if (name.equals(id) || name.equals(id + ".txt") || name.equals("kompile__" + id + ".activity")
                || name.equals(Path.of("tool-calls", id + ".jsonl").toString())
                || name.equals(Path.of("tool-calls", "details", id).toString())) return true;
        for (String suffix : SESSION_SIDECAR_SUFFIXES)
            if (name.equals(id + suffix)) return true;
        return false;
    }

    private static void writeManifest(Path file, Object value) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), "manifest-", ".tmp");
        try {
            JsonUtils.standardMapper().writeValue(temporary.toFile(), value);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            try { Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temporary); }
    }

    private static void archive(Path root, Session session) throws IOException {
        Path directory = root.resolve(".trash").resolve(session.id).resolve(UUID.randomUUID().toString());
        safe(directory);
        Files.createDirectories(directory);
        List<String> relative = session.paths.stream().map(p -> root.relativize(p).toString()).toList();
        Path manifest = directory.resolve("manifest.json");
        writeManifest(manifest, Map.of("sessionId", session.id,
                "paths", relative, "retiredAt", Instant.now().toEpochMilli(), "complete", false));
        try {
            finishArchive(root, directory, session.id, relative);
            writeManifest(manifest, Map.of("sessionId", session.id,
                    "paths", relative, "retiredAt", Instant.now().toEpochMilli(), "complete", true));
        } catch (IOException failure) {
            // Roll back ordinary I/O failures while the writer lease is still held.
            // Crashes leave the durable pending manifest for the next cleanup pass.
            try {
                List<String> reversed = new ArrayList<>(relative); Collections.reverse(reversed);
                for (String name : reversed) {
                    Path original = root.resolve(name), archived = directory.resolve("files").resolve(name);
                    if (!Files.exists(archived, NOFOLLOW_LINKS)) continue;
                    safe(original); safe(archived);
                    if (Files.exists(original, NOFOLLOW_LINKS)) throw new IOException("Rollback conflict: " + name);
                    Files.createDirectories(original.getParent());
                    Files.move(archived, original);
                }
                Path tombstone = root.resolve(".retired").resolve(session.id); safe(tombstone);
                if (Files.isRegularFile(tombstone, NOFOLLOW_LINKS)
                        && Files.readString(tombstone).equals(root.relativize(directory).toString()))
                    Files.delete(tombstone);
                writeManifest(manifest, Map.of("sessionId", session.id, "paths", relative,
                        "retiredAt", Instant.now().toEpochMilli(), "complete", true, "restored", true));
            } catch (IOException rollback) { failure.addSuppressed(rollback); }
            throw failure;
        }
    }

    private static void finishArchive(Path root, Path directory, String id, List<String> relative) throws IOException {
        for (String name : relative) {
            Path source = root.resolve(name).normalize();
            Path target = directory.resolve("files").resolve(name).normalize();
            if (!source.startsWith(root) || !target.startsWith(directory.resolve("files")))
                throw new IOException("Invalid archive path");
            safe(source); safe(target);
            if (Files.exists(source, NOFOLLOW_LINKS)) {
                if (Files.exists(target, NOFOLLOW_LINKS)) throw new IOException("Conflicting archive artifact: " + name);
                Files.createDirectories(target.getParent());
                try { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE); }
                catch (AtomicMoveNotSupportedException unsupported) { Files.move(source, target); }
            } else if (!Files.exists(target, NOFOLLOW_LINKS)) {
                throw new IOException("Missing archived artifact: " + name);
            }
        }
        Path tombstone = root.resolve(".retired").resolve(id);
        safe(tombstone);
        Files.createDirectories(tombstone.getParent());
        Files.writeString(tombstone, root.relativize(directory).toString(), StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING);
    }

    /** Finish interrupted archives before selecting any more sessions. No symlinks are traversed. */
    private static void recover(Path root) throws IOException {
        Path trash = root.resolve(".trash");
        safe(trash);
        if (!Files.isDirectory(trash, NOFOLLOW_LINKS)) return;
        List<Path> pendingManifests = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(trash, 3)) {
            for (Path path : paths.filter(p -> p.getFileName().toString().equals("manifest.json")
                    && Files.isRegularFile(p, NOFOLLOW_LINKS)).toList()) {
                JsonNode manifest = JsonUtils.standardMapper().readTree(path.toFile());
                if (manifest.path("complete").asBoolean(false) || manifest.path("restoring").asBoolean(false)) continue;
                pendingManifests.add(path);
            }
        }
        for (Path path : pendingManifests) {
            JsonNode manifest = JsonUtils.standardMapper().readTree(path.toFile());
            if (manifest.path("complete").asBoolean(false) || manifest.path("restoring").asBoolean(false)) continue;
            String id = manifest.path("sessionId").asText();
            if (!safeId(id)) continue;
            List<String> relative = new ArrayList<>();
            manifest.path("paths").forEach(n -> relative.add(n.asText()));
            // Only paths originally owned by this ID may be recovered.
            for (String name : relative) {
                if (!ownedPath(id, name)) throw new IOException("Invalid archive manifest");
            }
            ToolJournalFiles.exclusiveRetention(root, EXCLUSIVE_LOCK_WAIT_MS,
                    "Another retention operation is running", () -> {
                        if (activeSessions(root).contains(id) || publisherAlive(root, id)
                                || Files.exists(root.resolve(id + ".pinned"), NOFOLLOW_LINKS)) return null;
                        Path writer = writerLock(root, id);
                        safe(writer); Files.createDirectories(writer.getParent());
                        try (FileChannel channel = FileChannel.open(writer, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                             FileLock lock = channel.tryLock()) {
                            if (lock == null) return null;
                            finishArchive(root, path.getParent(), id, relative);
                            ((com.fasterxml.jackson.databind.node.ObjectNode) manifest).put("complete", true);
                            writeManifest(path, manifest);
                        } catch (OverlappingFileLockException busy) { /* active local writer */ }
                        return null;
                    });
            yieldBetweenExclusiveLocks();
        }
    }

    /**
     * Give concurrent cross-process chat writers polling {@code .retention.lock} a clean window
     * to acquire their shared lease between consecutive per-session exclusive archive steps.
     */
    private static void yieldBetweenExclusiveLocks() {
        try {
            Thread.sleep(5L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Explicit irreversible purge; hot sessions and provider originals are never in scope. */
    public static long purgeTrash(File conversationsDir, Duration grace, boolean dryRun) throws IOException {
        if (grace == null || grace.compareTo(Duration.ofDays(1)) < 0)
            throw new IllegalArgumentException("Trash grace must be at least one day");
        Path root = conversationsDir.toPath().toAbsolutePath().normalize();
        Path trash = root.resolve(".trash"); safe(trash);
        if (!Files.isDirectory(trash, NOFOLLOW_LINKS)) return 0;
        if (dryRun) return purgeUnlocked(trash, grace, true);
        return ToolJournalFiles.exclusiveMaintenance(root, "Another retention operation is running",
                () -> ToolJournalFiles.sharedRetention(root, false, () -> purgeUnlocked(trash, grace, false)));
    }

    private static long purgeUnlocked(Path trash, Duration grace, boolean dryRun) throws IOException {
        long reclaimed = 0, cutoff = Instant.now().minus(grace).toEpochMilli();
        try (Stream<Path> paths = Files.walk(trash, 3)) {
            for (Path manifestPath : paths.filter(p -> p.getFileName().toString().equals("manifest.json")
                    && Files.isRegularFile(p, NOFOLLOW_LINKS)).toList()) {
                JsonNode manifest = JsonUtils.standardMapper().readTree(manifestPath.toFile());
                if (!manifest.path("complete").asBoolean(false)
                        || manifest.path("restoring").asBoolean(false) || manifest.path("restored").asBoolean(false)
                        || manifest.path("retiredAt").asLong(Long.MAX_VALUE) >= cutoff) continue;
                String id = manifest.path("sessionId").asText();
                if (!safeId(id) || Files.exists(trash.getParent().resolve(id + ".pinned"), NOFOLLOW_LINKS)) continue;
                Path directory = manifestPath.getParent();
                if (!directory.getParent().equals(trash.resolve(id)))
                    throw new IOException("Archive session identity does not match its directory");
                reclaimed += size(directory);
                if (!dryRun) {
                    Path root = trash.getParent();
                    Path purged = root.resolve(".purged").resolve(id); safe(purged);
                    Files.createDirectories(purged.getParent());
                    try (Stream<Path> entries = Files.walk(directory)) {
                        for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) Files.delete(entry);
                    }
                    // Only the archive currently named by the tombstone can finalize this ID.
                    // Older archives can coexist with a newer/restorable generation.
                    Path tombstone = root.resolve(".retired").resolve(id); safe(tombstone);
                    if (Files.isRegularFile(tombstone, NOFOLLOW_LINKS)
                            && Files.readString(tombstone).strip().equals(root.relativize(directory).toString())) {
                        Files.writeString(purged, Instant.now().toString(), StandardOpenOption.CREATE,
                                StandardOpenOption.TRUNCATE_EXISTING, NOFOLLOW_LINKS);
                        try (FileChannel marker = FileChannel.open(purged, StandardOpenOption.WRITE, NOFOLLOW_LINKS)) {
                            marker.force(true);
                        }
                    }
                }
            }
        }
        return reclaimed;
    }

    /** Restore an archive without replacing any newly created session data. */
    public static void restore(File conversationsDir, String id) throws IOException {
        if (!safeId(id)) throw new IllegalArgumentException("Invalid session ID");
        Path root = conversationsDir.toPath().toAbsolutePath().normalize();
        Path tombstone = root.resolve(".retired").resolve(id); safe(tombstone);
        if (!Files.isRegularFile(tombstone, NOFOLLOW_LINKS)) throw new IOException("No retired session: " + id);
        ToolJournalFiles.exclusiveMaintenance(root, "Session or retention is active", () -> {
            // Phase 1: unpack any gzipped archive under shared .retention.lock so active chat
            // sessions are never blocked during decompression.
            Path directory = ToolJournalFiles.sharedRetention(root, false, () -> {
                if (activeSessions(root).contains(id)) throw new IOException("Session or retention is active");
                Path dir = root.resolve(Files.readString(tombstone).strip()).normalize();
                if (!dir.startsWith(root.resolve(".trash").resolve(id))) throw new IOException("Invalid archive pointer");
                safe(dir);
                Path manifestPath = dir.resolve("manifest.json"); safe(manifestPath);
                var manifest = JsonUtils.standardMapper().readTree(manifestPath.toFile());
                if (manifest == null || !manifest.isObject() || !id.equals(manifest.path("sessionId").asText()))
                    throw new IOException("Invalid restore manifest");
                List<String> names = new ArrayList<>();
                manifest.path("paths").forEach(n -> names.add(n.asText()));
                Path pack = dir.resolve(PACK_NAME); safe(pack);
                if (manifest.path("packed").asBoolean(false)) {
                    // Refuse cheaply before decompressing: a packed archive is never mid-restore.
                    for (String name : names) {
                        if (!ownedPath(id, name)) throw new IOException("Invalid restore path");
                        Path original = root.resolve(name); safe(original);
                        if (Files.exists(original, NOFOLLOW_LINKS)) throw new IOException("Restore would overwrite: " + name);
                    }
                    unpack(dir, manifest);
                    ObjectNode unpacked = (ObjectNode) manifest;
                    unpacked.put("packed", false);
                    unpacked.remove(List.of("packSha256", "packedBytes", "packEntries"));
                    writeManifest(manifestPath, unpacked);
                }
                // Either just unpacked, or a stale leftover from an interrupted pack: files/ is authoritative now.
                Files.deleteIfExists(pack);
                return dir;
            });

            // Phase 2: briefly hold exclusive .retention.lock only for the atomic move-back and tombstone removal.
            ToolJournalFiles.exclusiveRetention(root, EXCLUSIVE_LOCK_WAIT_MS, "Session or retention is active", () -> {
                if (activeSessions(root).contains(id)) throw new IOException("Session or retention is active");
                Path manifestPath = directory.resolve("manifest.json"); safe(manifestPath);
                var manifest = JsonUtils.standardMapper().readTree(manifestPath.toFile());
                if (manifest == null || !manifest.isObject() || !id.equals(manifest.path("sessionId").asText()))
                    throw new IOException("Invalid restore manifest");
                boolean resuming = manifest.path("restoring").asBoolean(false);
                List<String> names = new ArrayList<>();
                manifest.path("paths").forEach(n -> names.add(n.asText()));
                names.sort(Comparator.comparing(name -> name.equals(id + ".txt"))); // publish listing last on restore
                for (String name : names) {
                    if (!ownedPath(id, name)) throw new IOException("Invalid restore path");
                    Path original = root.resolve(name); safe(original);
                    Path archived = directory.resolve("files").resolve(name); safe(archived);
                    if (Files.exists(original, NOFOLLOW_LINKS)
                            && (!resuming || Files.exists(archived, NOFOLLOW_LINKS)))
                        throw new IOException("Restore would overwrite: " + name);
                    if (!Files.exists(original, NOFOLLOW_LINKS) && !Files.exists(archived, NOFOLLOW_LINKS))
                        throw new IOException("Archive payload was purged: " + name);
                }
                Path writer = writerLock(root, id); safe(writer); Files.createDirectories(writer.getParent());
                try (FileChannel writerChannel = FileChannel.open(writer, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                     FileLock writerLease = writerChannel.tryLock()) {
                    if (writerLease == null) throw new IOException("Session is active");
                    var object = (com.fasterxml.jackson.databind.node.ObjectNode) manifest;
                    object.put("restoring", true); writeManifest(manifestPath, object);
                    for (String name : names) {
                        Path original = root.resolve(name), archived = directory.resolve("files").resolve(name);
                        if (!Files.exists(archived, NOFOLLOW_LINKS)) continue;
                        Files.createDirectories(original.getParent());
                        Files.move(archived, original);
                    }
                    object.put("restoring", false).put("restored", true);
                    writeManifest(manifestPath, object);
                    // Protect restored sessions from being immediately re-archived on the next GC pass
                    // while preserving their original file timestamps.
                    Path pinMarker = root.resolve(id + ".pinned"); safe(pinMarker);
                    if (!Files.exists(pinMarker, NOFOLLOW_LINKS)) {
                        Files.writeString(pinMarker, "Protected from transcript retention (restored from archive)\n",
                                StandardOpenOption.CREATE);
                    }
                    Files.delete(tombstone);
                } catch (OverlappingFileLockException busy) {
                    throw new IOException("Session or retention is active", busy);
                }
                return null;
            });
            return null;
        });
    }

    /**
     * Compress complete archives in place. Each archive's {@code files/} tree becomes one verified
     * {@code files.tar.gz}; the tree is removed only after the manifest durably records the pack.
     * Pinned, incomplete, restoring and restored archives are left alone. A dry run takes no lock,
     * writes nothing and reports the bytes that would be packed.
     */
    public static PackResult packTrash(File conversationsDir, boolean dryRun) throws IOException {
        if (conversationsDir == null) return PackResult.empty(dryRun);
        Path root = conversationsDir.toPath().toAbsolutePath().normalize();
        Path trash = root.resolve(".trash"); safe(trash);
        if (!Files.isDirectory(trash, NOFOLLOW_LINKS)) return PackResult.empty(dryRun);
        if (dryRun) return packUnlocked(root, trash, true);
        // .trash archives are already retired; serialize with other maintenance via .maintenance.lock
        // and hold only a shared .retention.lock so active chat sessions are never blocked during gzip.
        return ToolJournalFiles.exclusiveMaintenance(root, "Another retention operation is running",
                () -> ToolJournalFiles.sharedRetention(root, false, () -> packUnlocked(root, trash, false)));
    }

    private static PackResult packUnlocked(Path root, Path trash, boolean dryRun) throws IOException {
        int packed = 0, skipped = 0;
        long originalBytes = 0, packedBytes = 0;
        List<String> failures = new ArrayList<>();
        List<Path> manifests;
        try (Stream<Path> paths = Files.walk(trash, 3)) {
            manifests = paths.filter(p -> p.getFileName().toString().equals("manifest.json")
                    && Files.isRegularFile(p, NOFOLLOW_LINKS)).toList();
        }
        for (Path manifestPath : manifests) {
            Path directory = manifestPath.getParent();
            Path files = directory.resolve("files"), pack = directory.resolve(PACK_NAME);
            Path temporary = directory.resolve(PACK_TEMPORARY);
            try {
                JsonNode manifest = JsonUtils.standardMapper().readTree(manifestPath.toFile());
                if (manifest == null || !manifest.isObject() || !manifest.path("complete").asBoolean(false)
                        || manifest.path("restoring").asBoolean(false) || manifest.path("restored").asBoolean(false))
                    continue;
                String id = manifest.path("sessionId").asText();
                if (!safeId(id) || !directory.getParent().equals(trash.resolve(id)))
                    throw new IOException("Archive session identity does not match its directory");
                if (Files.exists(root.resolve(id + ".pinned"), NOFOLLOW_LINKS)) { skipped++; continue; }
                safe(files); safe(pack); safe(temporary);
                if (manifest.path("packed").asBoolean(false)) {
                    // Interrupted after the manifest commit: the verified pack is authoritative, so
                    // finish removing the payload tree it replaced.
                    if (!dryRun && Files.isRegularFile(pack, NOFOLLOW_LINKS) && Files.exists(files, NOFOLLOW_LINKS))
                        deleteTree(files);
                    continue;
                }
                if (!Files.isDirectory(files, NOFOLLOW_LINKS)) continue;
                if (dryRun) { packed++; originalBytes += size(files); continue; }
                // Interrupted before the manifest commit: the payload tree is still authoritative.
                Files.deleteIfExists(temporary);
                Files.deleteIfExists(pack);
                PackStats written = writePack(files, temporary);
                PackStats verified = readPack(temporary, null);
                if (written.entries() != verified.entries() || !written.contentDigest().equals(verified.contentDigest()))
                    throw new IOException("Pack verification failed");
                try { Files.move(temporary, pack, StandardCopyOption.ATOMIC_MOVE); }
                catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, pack); }
                long compressed = Files.size(pack);
                ObjectNode updated = (ObjectNode) manifest;
                updated.put("packed", true).put("packSha256", sha256(pack)).put("packedBytes", compressed)
                        .put("originalBytes", written.bytes()).put("packEntries", written.entries());
                writeManifest(manifestPath, updated);
                // Only now is the payload tree redundant.
                deleteTree(files);
                packed++; originalBytes += written.bytes(); packedBytes += compressed;
            } catch (IOException failure) {
                log.warn("Could not pack archive {}: {}", directory, failure.getMessage());
                failures.add(root.relativize(directory) + ": " + failure.getMessage());
                if (!dryRun) {
                    try { Files.deleteIfExists(temporary); }
                    catch (IOException cleanup) { failures.add(root.relativize(temporary) + ": " + cleanup.getMessage()); }
                }
            }
        }
        return new PackResult(dryRun, packed, skipped, originalBytes, packedBytes, List.copyOf(failures));
    }

    private record PackStats(long entries, long bytes, String contentDigest) {}

    /** Streams the payload tree into a gzip tar. Links are stored as links and never followed. */
    private static PackStats writePack(Path files, Path target) throws IOException {
        MessageDigest digest = newSha256();
        long[] counters = new long[2]; // entries, regular-file bytes
        byte[] buffer = new byte[1 << 16];
        try (OutputStream raw = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(
                     new GZIPOutputStream(new BufferedOutputStream(raw, 1 << 16)))) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
            Files.walkFileTree(files, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) throws IOException {
                    if (dir.equals(files)) return FileVisitResult.CONTINUE;
                    String name = entryName(files, dir);
                    TarArchiveEntry entry = new TarArchiveEntry(name + "/");
                    entry.setModTime(attributes.lastModifiedTime().toMillis());
                    tar.putArchiveEntry(entry);
                    tar.closeArchiveEntry();
                    absorb(digest, 'd', name);
                    counters[0]++;
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    String name = entryName(files, file);
                    if (attributes.isSymbolicLink()) {
                        String link = Files.readSymbolicLink(file).toString();
                        TarArchiveEntry entry = new TarArchiveEntry(name, TarConstants.LF_SYMLINK);
                        entry.setLinkName(link);
                        entry.setModTime(attributes.lastModifiedTime().toMillis());
                        tar.putArchiveEntry(entry);
                        tar.closeArchiveEntry();
                        absorb(digest, 'l', name);
                        digest.update(link.getBytes(StandardCharsets.UTF_8));
                    } else if (attributes.isRegularFile()) {
                        TarArchiveEntry entry = new TarArchiveEntry(name);
                        entry.setSize(attributes.size());
                        entry.setModTime(attributes.lastModifiedTime().toMillis());
                        tar.putArchiveEntry(entry);
                        absorb(digest, 'f', name);
                        long copied = 0;
                        try (InputStream in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                            for (int n; (n = in.read(buffer)) >= 0; copied += n) {
                                tar.write(buffer, 0, n);
                                digest.update(buffer, 0, n);
                            }
                        }
                        if (copied != attributes.size()) throw new IOException("Archived file changed while packing: " + name);
                        tar.closeArchiveEntry();
                        counters[1] += copied;
                    } else {
                        throw new IOException("Unsupported archive entry: " + name);
                    }
                    counters[0]++;
                    return FileVisitResult.CONTINUE;
                }
            });
            tar.finish();
        }
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.WRITE)) { channel.force(true); }
        return new PackStats(counters[0], counters[1], HexFormat.of().formatHex(digest.digest()));
    }

    /**
     * Reads a pack end to end, including the gzip trailer. With a destination the entries are
     * extracted beneath it; without one this only validates names and recomputes the digest.
     */
    private static PackStats readPack(Path pack, Path destination) throws IOException {
        MessageDigest digest = newSha256();
        long entries = 0, bytes = 0;
        byte[] buffer = new byte[1 << 16];
        List<Map.Entry<Path, FileTime>> directories = new ArrayList<>();
        try (GZIPInputStream gzip = new GZIPInputStream(
                new BufferedInputStream(Files.newInputStream(pack, NOFOLLOW_LINKS), 1 << 16));
             TarArchiveInputStream tar = new TarArchiveInputStream(gzip)) {
            for (TarArchiveEntry entry; (entry = tar.getNextEntry()) != null; entries++) {
                String name = entry.getName();
                if (entry.isDirectory() && name.endsWith("/")) name = name.substring(0, name.length() - 1);
                requireSafeEntryName(name);
                Path target = destination == null ? null : entryTarget(destination, name);
                FileTime modified = FileTime.fromMillis(entry.getModTime().getTime());
                if (entry.isDirectory()) {
                    absorb(digest, 'd', name);
                    if (target != null) {
                        Files.createDirectories(target);
                        directories.add(Map.entry(target, modified));
                    }
                } else if (entry.isSymbolicLink()) {
                    absorb(digest, 'l', name);
                    digest.update(entry.getLinkName().getBytes(StandardCharsets.UTF_8));
                    if (target != null) {
                        Files.createDirectories(target.getParent());
                        Files.createSymbolicLink(target, Path.of(entry.getLinkName()));
                    }
                } else if (entry.getLinkFlag() == TarConstants.LF_NORMAL || entry.getLinkFlag() == TarConstants.LF_OLDNORM) {
                    absorb(digest, 'f', name);
                    if (target != null) Files.createDirectories(target.getParent());
                    try (OutputStream out = target == null ? OutputStream.nullOutputStream()
                            : Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        for (int n; (n = tar.read(buffer)) >= 0; bytes += n) {
                            out.write(buffer, 0, n);
                            digest.update(buffer, 0, n);
                        }
                    }
                    if (target != null) Files.setLastModifiedTime(target, modified);
                } else {
                    throw new IOException("Unsupported packed entry: " + name);
                }
            }
            // The tar reader stops at its end marker; drain so the gzip CRC trailer is checked too.
            while (gzip.read(buffer) >= 0) { /* drain */ }
        }
        for (int i = directories.size() - 1; i >= 0; i--)
            Files.setLastModifiedTime(directories.get(i).getKey(), directories.get(i).getValue());
        return new PackStats(entries, bytes, HexFormat.of().formatHex(digest.digest()));
    }

    /** Restores the payload tree of a packed archive. The pack and manifest stay untouched on failure. */
    private static void unpack(Path directory, JsonNode manifest) throws IOException {
        Path pack = directory.resolve(PACK_NAME), files = directory.resolve("files");
        Path temporary = directory.resolve(UNPACK_TEMPORARY);
        safe(pack); safe(files); safe(temporary);
        if (!Files.isRegularFile(pack, NOFOLLOW_LINKS)) throw new IOException("Packed archive payload is missing");
        if (!manifest.path("packSha256").asText("").equals(sha256(pack)))
            throw new IOException("Packed archive failed its integrity check");
        if (Files.exists(temporary, NOFOLLOW_LINKS)) deleteTree(temporary);
        try {
            Files.createDirectories(temporary);
            PackStats extracted = readPack(pack, temporary);
            if (manifest.has("packEntries") && manifest.path("packEntries").asLong() != extracted.entries())
                throw new IOException("Packed archive entry count does not match its manifest");
            // A payload tree beside a verified pack is a partial leftover of an interrupted pack.
            if (Files.exists(files, NOFOLLOW_LINKS)) deleteTree(files);
            try { Files.move(temporary, files, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, files); }
        } catch (IOException failure) {
            try { if (Files.exists(temporary, NOFOLLOW_LINKS)) deleteTree(temporary); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static String entryName(Path files, Path path) {
        return files.relativize(path).toString().replace(File.separatorChar, '/');
    }

    private static void requireSafeEntryName(String name) throws IOException {
        if (name.isEmpty() || name.startsWith("/") || name.indexOf('\0') >= 0)
            throw new IOException("Unsafe packed entry: " + name);
        for (String segment : name.split("/", -1))
            if (segment.isEmpty() || segment.equals(".") || segment.equals(".."))
                throw new IOException("Unsafe packed entry: " + name);
    }

    private static Path entryTarget(Path destination, String name) throws IOException {
        Path target = destination.resolve(name).normalize();
        if (!target.startsWith(destination) || target.equals(destination))
            throw new IOException("Unsafe packed entry: " + name);
        for (Path p = target.getParent(); p != null && !p.equals(destination); p = p.getParent())
            if (Files.isSymbolicLink(p)) throw new IOException("Packed entry traverses a link: " + name);
        return target;
    }

    private static void absorb(MessageDigest digest, char type, String name) {
        digest.update((byte) type);
        digest.update(name.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    private static MessageDigest newSha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException missing) { throw new IllegalStateException("SHA-256 is unavailable", missing); }
    }

    private static String sha256(Path file) throws IOException {
        MessageDigest digest = newSha256();
        byte[] buffer = new byte[1 << 16];
        try (InputStream in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            for (int n; (n = in.read(buffer)) >= 0; ) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** Removes a tree without following links; a link is deleted, never its target. */
    private static void deleteTree(Path tree) throws IOException {
        Files.walkFileTree(tree, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public static void setPinned(File conversationsDir, String id, boolean pinned) throws IOException {
        if (!safeId(id)) throw new IllegalArgumentException("Invalid session ID");
        Path root = conversationsDir.toPath().toAbsolutePath().normalize();

        Path marker = root.resolve(id + ".pinned"); safe(marker);
        Files.createDirectories(root);
        ToolJournalFiles.exclusiveMaintenance(root, "Another retention operation is running",
                () -> ToolJournalFiles.sharedRetention(root, false, () -> {
                    if (pinned) Files.writeString(marker, "Protected from transcript retention\n", StandardOpenOption.CREATE);
                    else Files.deleteIfExists(marker);
                    return null;
                }));
    }

    /**
     * True when a conversation must not be touched by auxiliary cleanup (pinned, published by
     * a live process, or in the active-session registry). Invalid ids are always protected.
     */
    public static boolean protectedFromCleanup(File conversationsDir, String id) throws IOException {
        if (!safeId(id)) return true;
        Path root = conversationsDir.toPath().toAbsolutePath().normalize();
        if (Files.exists(root.resolve(id + ".pinned"), NOFOLLOW_LINKS)) return true;
        if (publisherAlive(root, id)) return true;
        return activeSessions(root).contains(id);
    }

    /**
     * Best-effort check whether a live CLI process currently owns {@code id} via either
     * {@code conversations/<id>/owner.pid} or {@code sessions/registry.json}.
     */
    public static boolean isLiveCliSession(Path conversationsDir, String id) {
        if (conversationsDir == null || !safeId(id)) return false;
        Path root = conversationsDir.toAbsolutePath().normalize();
        try {
            if (publisherAlive(root, id)) return true;
        } catch (IOException | RuntimeException ignored) {
            // Best-effort probe.
        }
        try {
            return activeSessions(root).contains(id);
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    /**
     * Best-effort set of conversation IDs currently owned by a live CLI process
     * ({@code sessions/registry.json} + {@code conversations/<id>/owner.pid}).
     */
    public static Set<String> liveCliSessionIds(Path conversationsDir) {
        if (conversationsDir == null) return Set.of();
        Path root = conversationsDir.toAbsolutePath().normalize();
        Set<String> live = new HashSet<>();
        try {
            live.addAll(activeSessions(root));
        } catch (IOException | RuntimeException ignored) {
            // Best-effort probe.
        }
        if (Files.isDirectory(root)) {
            try (Stream<Path> dirs = Files.list(root)) {
                for (Path entry : dirs.toList()) {
                    if (!Files.isDirectory(entry, NOFOLLOW_LINKS)) continue;
                    String id = entry.getFileName() == null ? "" : entry.getFileName().toString();
                    if (!safeId(id) || live.contains(id)) continue;
                    try {
                        if (publisherAlive(root, id)) {
                            live.add(id);
                        }
                    } catch (IOException | RuntimeException ignored) {
                        // Ignore corrupt/unreadable marker.
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // Best-effort probe.
            }
        }
        live.remove("");
        return live;
    }

    private static boolean publisherAlive(Path root, String id) throws IOException {
        Path marker = root.resolve(id).resolve("owner.pid"); safe(marker);
        if (!Files.isRegularFile(marker, NOFOLLOW_LINKS)) return false;
        if (Files.size(marker) > 32) throw new IOException("Invalid publisher PID marker");
        try {
            long pid = Long.parseLong(Files.readString(marker).strip());
            if (pid <= 0) throw new NumberFormatException("nonpositive PID");
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        } catch (NumberFormatException bad) { throw new IOException("Invalid publisher PID marker", bad); }
    }

    private static Set<String> activeSessions(Path root) throws IOException {
        Path registry = root.getParent().resolve("sessions/registry.json"); safe(registry);
        Set<String> active = new HashSet<>();
        if (!Files.isRegularFile(registry, NOFOLLOW_LINKS)) return active;
        JsonNode data = JsonUtils.standardMapper().readTree(registry.toFile());
        if (data == null || !data.isObject() || (data.has("sessions") && !data.path("sessions").isArray()))
            throw new IOException("Invalid session registry; refusing cleanup");
        for (JsonNode node : data.path("sessions")) {
            if (isTerminalRegistryStatus(node.path("status").asText(""))) continue;
            long pid = node.path("pid").asLong(0);
            if (pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                active.add(node.path("kompileSessionId").asText());
                active.add(node.path("conversationId").asText());
            }
        }
        return active;
    }

    /**
     * Best-effort map of live CLI session IDs to their registered project directories from
     * {@code sessions/registry.json}, used to surface active sessions before their first
     * transcript turn flushes to disk.
     */
    public static Map<String, LiveRegistrySession> liveRegistrySessions(Path conversationsDir) {
        if (conversationsDir == null) return Map.of();
        Path root = conversationsDir.toAbsolutePath().normalize();
        Path parent = root.getParent();
        if (parent == null) return Map.of();
        Path registry = parent.resolve("sessions/registry.json");
        Map<String, LiveRegistrySession> out = new LinkedHashMap<>();
        try {
            safe(registry);
            if (!Files.isRegularFile(registry, NOFOLLOW_LINKS)) return out;
            JsonNode data = JsonUtils.standardMapper().readTree(registry.toFile());
            if (data == null || !data.isObject() || !data.path("sessions").isArray()) return out;
            for (JsonNode node : data.path("sessions")) {
                if (isTerminalRegistryStatus(node.path("status").asText(""))) continue;
                long pid = node.path("pid").asLong(0);
                if (pid <= 0 || !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) continue;
                String id = node.path("kompileSessionId").asText("").trim();
                if (!safeId(id)) continue;
                String dir = node.path("projectDirectory").asText("").trim();
                String title = node.path("title").asText("").trim();
                String agent = node.path("agent").asText("").trim();
                String convId = node.path("conversationId").asText("").trim();
                out.put(id, new LiveRegistrySession(id, dir, title, agent, convId));
            }
        } catch (IOException | RuntimeException ignored) {
            // Best-effort probe.
        }
        return out;
    }

    public record LiveRegistrySession(String sessionId, String projectDirectory, String title,
                                      String agent, String conversationId) { }

    private static boolean isTerminalRegistryStatus(String status) {
        if (status == null || status.isBlank()) return false;
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "exited", "stopped", "ended", "completed", "failed", "cancelled", "canceled" -> true;
            default -> false;
        };
    }

    private static final Set<String> TERMINAL_PROCESS_STATES = Set.of(
            "COMPLETED", "FAILED", "KILLED", "CANCELLED", "CANCELED", "EXITED", "TIMED_OUT", "STOPPED");

    /**
     * Best-effort map of session IDs to the count of live OS background processes currently
     * owned by that session (or a child subagent whose {@code parentSessionId} points to it),
     * scanning both project coordination stores ({@code .kompile/coordination/processes/*.proc.json})
     * and per-session process histories ({@code process-output/<sessionId>/processes.json}).
     */
    public static Map<String, Integer> activeProcessSessionCounts(Path kompileHome, Collection<Path> projectDirs) {
        Map<String, Set<Long>> pidsBySession = new LinkedHashMap<>();
        Set<Path> scannedCoordDirs = new HashSet<>();
        Set<Path> scannedOutputRoots = new HashSet<>();
        if (projectDirs != null) {
            for (Path dir : projectDirs) {
                if (dir == null) continue;
                Path norm = dir.toAbsolutePath().normalize();
                Path dotKompile = norm.resolve(".kompile");
                if (Files.isDirectory(dotKompile, NOFOLLOW_LINKS)) {
                    scanCoordinationProcesses(dotKompile.resolve("coordination").resolve("processes"),
                            null, pidsBySession, scannedCoordDirs);
                    scanAllProcessOutputHistories(dotKompile.resolve("process-output"),
                            pidsBySession, scannedOutputRoots);
                }
            }
        }
        if (kompileHome != null) {
            Path home = kompileHome.toAbsolutePath().normalize();
            scanCoordinationProcesses(home.resolve("coordination").resolve("processes"),
                    null, pidsBySession, scannedCoordDirs);
            scanAllProcessOutputHistories(home.resolve("process-output"),
                    pidsBySession, scannedOutputRoots);
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map.Entry<String, Set<Long>> entry : pidsBySession.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                counts.put(entry.getKey(), entry.getValue().size());
            }
        }
        return counts;
    }

    /**
     * Targeted count of live OS background processes owned by {@code sessionId} in either
     * {@code projectDir/.kompile} or {@code kompileHome}.
     */
    public static int runningProcessCountForSession(Path kompileHome, Path projectDir, String sessionId) {
        if (!safeId(sessionId)) return 0;
        Map<String, Set<Long>> pidsBySession = new LinkedHashMap<>();
        Set<Path> scannedCoordDirs = new HashSet<>();
        if (projectDir != null) {
            Path norm = projectDir.toAbsolutePath().normalize();
            Path dotKompile = norm.resolve(".kompile");
            if (Files.isDirectory(dotKompile, NOFOLLOW_LINKS)) {
                scanCoordinationProcesses(dotKompile.resolve("coordination").resolve("processes"),
                        sessionId, pidsBySession, scannedCoordDirs);
                scanSingleSessionProcessHistory(
                        dotKompile.resolve("process-output").resolve(sessionId).resolve("processes.json"),
                        sessionId, pidsBySession);
            }
        }
        if (kompileHome != null) {
            Path home = kompileHome.toAbsolutePath().normalize();
            scanCoordinationProcesses(home.resolve("coordination").resolve("processes"),
                    sessionId, pidsBySession, scannedCoordDirs);
            scanSingleSessionProcessHistory(
                    home.resolve("process-output").resolve(sessionId).resolve("processes.json"),
                    sessionId, pidsBySession);
        }
        Set<Long> pids = pidsBySession.get(sessionId);
        return pids == null ? 0 : pids.size();
    }

    private static void scanCoordinationProcesses(Path processesDir, String filterSessionId,
                                                  Map<String, Set<Long>> pidsBySession,
                                                  Set<Path> scannedCoordDirs) {
        if (processesDir == null || !scannedCoordDirs.add(processesDir)) return;
        if (!Files.isDirectory(processesDir, NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(processesDir, "*.proc.json")) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) continue;
                try {
                    JsonNode node = JsonUtils.standardMapper().readTree(file.toFile());
                    if (node == null || !node.isObject()) continue;
                    String state = node.path("state").asText("").trim().toUpperCase(Locale.ROOT);
                    if (TERMINAL_PROCESS_STATES.contains(state)) continue;
                    if (!node.path("endedAt").isMissingNode() && !node.path("endedAt").isNull()
                            && !node.path("endedAt").asText("").isBlank()) continue;
                    long pid = node.path("pid").asLong(0L);
                    String owner = node.path("sessionId").asText("").trim();
                    String parent = node.path("parentSessionId").asText("").trim();
                    if (filterSessionId != null && !filterSessionId.equals(owner) && !filterSessionId.equals(parent)) {
                        continue;
                    }
                    if (!isProcessAlive(pid, null)) continue;
                    if (safeId(owner) && (filterSessionId == null || filterSessionId.equals(owner))) {
                        pidsBySession.computeIfAbsent(owner, ignored -> new HashSet<>()).add(pid);
                    }
                    if (safeId(parent) && !parent.equals(owner)
                            && (filterSessionId == null || filterSessionId.equals(parent))) {
                        pidsBySession.computeIfAbsent(parent, ignored -> new HashSet<>()).add(pid);
                    }
                } catch (IOException | RuntimeException ignored) {
                    // Best-effort probe.
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Best-effort probe.
        }
    }

    private static void scanAllProcessOutputHistories(Path outputRoot,
                                                      Map<String, Set<Long>> pidsBySession,
                                                      Set<Path> scannedOutputRoots) {
        if (outputRoot == null || !scannedOutputRoots.add(outputRoot)) return;
        if (!Files.isDirectory(outputRoot, NOFOLLOW_LINKS)) return;
        try (Stream<Path> dirs = Files.list(outputRoot)) {
            for (Path dir : dirs.toList()) {
                if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) continue;
                String id = dir.getFileName() == null ? "" : dir.getFileName().toString();
                if (!safeId(id)) continue;
                scanSingleSessionProcessHistory(dir.resolve("processes.json"), id, pidsBySession);
            }
        } catch (IOException | RuntimeException ignored) {
            // Best-effort probe.
        }
    }

    private static void scanSingleSessionProcessHistory(Path historyFile, String sessionId,
                                                        Map<String, Set<Long>> pidsBySession) {
        if (historyFile == null || !Files.isRegularFile(historyFile, NOFOLLOW_LINKS)) return;
        try {
            JsonNode root = JsonUtils.standardMapper().readTree(historyFile.toFile());
            if (root == null || !root.isObject() || !root.path("processes").isArray()) return;
            for (JsonNode record : root.path("processes")) {
                String state = record.path("state").asText("").trim().toUpperCase(Locale.ROOT);
                if (TERMINAL_PROCESS_STATES.contains(state)) continue;
                if (!record.path("endTime").isMissingNode() && !record.path("endTime").isNull()
                        && !record.path("endTime").asText("").isBlank()) continue;
                if (!record.path("endedAt").isMissingNode() && !record.path("endedAt").isNull()
                        && !record.path("endedAt").asText("").isBlank()) continue;
                long pid = record.path("pid").asLong(0L);
                String osStart = record.path("osStart").asText("").trim();
                if (isProcessAlive(pid, osStart)) {
                    pidsBySession.computeIfAbsent(sessionId, ignored -> new HashSet<>()).add(pid);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Best-effort probe.
        }
    }

    private static boolean isProcessAlive(long pid, String osStartText) {
        if (pid <= 0L) return false;
        Optional<ProcessHandle> handleOpt = ProcessHandle.of(pid);
        if (handleOpt.isEmpty() || !handleOpt.get().isAlive()) return false;
        if (osStartText != null && !osStartText.isBlank()) {
            try {
                Instant expected = Instant.parse(osStartText);
                Optional<Instant> actual = handleOpt.get().info().startInstant();
                if (actual.isPresent() && Math.abs(Duration.between(expected, actual.get()).toMillis()) > 2_000L) {
                    return false;
                }
            } catch (Exception ignored) {
                // Ignore unparseable timestamp; PID is alive.
            }
        }
        return true;
    }

    private static Path writerLock(Path root, String id) {
        String segment = id.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                ? id.toLowerCase(Locale.ROOT) : "~" + HexFormat.of().formatHex(id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return root.getParent().resolve("logs/transcripts").resolve(segment).resolve("writer.lock");
    }

    private static String source(String id) {
        int split = id.indexOf("__");
        return split > 0 ? id.substring(0, split) : "kompile";
    }

    private static boolean safeId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*") && !id.contains("..");
    }

    private static void safe(Path path) throws IOException {
        ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(path, "Symlinked retention path");
    }

    private static long size(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) return 0;
        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) return Files.size(path);
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) return 0;
        try (Stream<Path> files = Files.walk(path)) {
            long bytes = 0;
            for (Path file : files.filter(p -> Files.isRegularFile(p, NOFOLLOW_LINKS)).toList()) bytes += Files.size(file);
            return bytes;
        }
    }

    private static long lastModified(Path path) throws IOException {
        long latest = Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis();
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            try (Stream<Path> files = Files.walk(path)) {
                for (Path file : files.filter(p -> Files.isRegularFile(p, NOFOLLOW_LINKS)).toList())
                    latest = Math.max(latest, Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toMillis());
            }
        }
        return latest;
    }

    /**
     * Bounded O(sidecars) mtime check run inside the brief per-session exclusive lock to catch
     * sessions that received a write after the unlocked scan without walking deep subtrees.
     */
    private static long shallowLastModified(List<Path> paths) throws IOException {
        long latest = 0L;
        for (Path path : paths) {
            if (!Files.exists(path, NOFOLLOW_LINKS)) continue;
            latest = Math.max(latest, Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis());
            if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                Path scratch = path.resolve("tmp");
                try (Stream<Path> entries = Files.walk(path, 1)) {
                    for (Path entry : entries.toList()) {
                        if (entry.equals(scratch) || Files.isSymbolicLink(entry)) continue;
                        latest = Math.max(latest, Files.getLastModifiedTime(entry, NOFOLLOW_LINKS).toMillis());
                    }
                }
            }
        }
        return latest;
    }

    private record Session(String id, Path transcript, List<Path> paths,
                           long bytes, long budgetBytes, long modified, boolean initiallyProtected) {}

    public record Policy(Duration maxAge, long maxTotalBytes, int maxFilesPerSource) {

        public static final Policy DEFAULT = new Policy(
                Duration.ofDays(90),
                2L * 1024 * 1024 * 1024,
                1000);

        public Policy {
            if ((maxAge != null && maxAge.isNegative()) || maxTotalBytes < 0 || maxFilesPerSource < 0)
                throw new IllegalArgumentException("Retention limits must be nonnegative (0 disables a cap)");
        }

        public static Policy of(long maxAgeDays, long maxTotalMb, int maxFilesPerSource) {
            if (maxAgeDays < 0 || maxTotalMb < 0 || maxFilesPerSource < 0)
                throw new IllegalArgumentException("Retention limits must be nonnegative");
            return new Policy(
                    maxAgeDays > 0 ? Duration.ofDays(maxAgeDays) : Duration.ZERO,
                    Math.multiplyExact(maxTotalMb, 1024L * 1024L), maxFilesPerSource);
        }
    }

    /** Outcome of {@link #packTrash}. A dry run counts what would be packed and reclaims nothing. */
    public record PackResult(boolean dryRun, int packed, int skipped, long originalBytes, long packedBytes,
                             List<String> failures) {
        public long reclaimedBytes() { return dryRun ? 0 : Math.max(0, originalBytes - packedBytes); }

        public static PackResult empty(boolean dryRun) {
            return new PackResult(dryRun, 0, 0, 0, 0, List.of());
        }
    }

    public record Result(int deletedByAge, int deletedByCount, int deletedBySize, List<File> deletedFiles,
                         long archivedBytes, long hotBytesBefore, int protectedSessions, List<String> failures) {
        public Result(int byAge, int byCount, int bySize, List<File> files) {
            this(byAge, byCount, bySize, files, 0, 0, 0, List.of());
        }

        public Result(int byAge, int byCount, int bySize, List<File> files, long archived, long hot, int protectedCount) {
            this(byAge, byCount, bySize, files, archived, hot, protectedCount, List.of());
        }

        public int totalDeleted() {
            return deletedByAge + deletedByCount + deletedBySize;
        }

        public int totalRetired() { return totalDeleted(); }

        /** Archive moves do not free filesystem space. Purge reports actual payload bytes separately. */
        public long reclaimedBytes() { return 0; }

        public static Result empty() {
            return new Result(0, 0, 0, List.of());
        }
    }
}
