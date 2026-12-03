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
 *  limitations under the License.
 */

package ai.kompile.cli.common.gc;

import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.logs.LogArchiver;
import ai.kompile.cli.common.metrics.ToolInvocationDetails;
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
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Lossless, verified in-place compression of pre-existing uncompressed archives and historical
 * stores. Deletes nothing that isn't replaced by a read-back-verified compressed artifact:
 * <ul>
 *   <li>Legacy {@code conversations/tool-calls/details/<session>/<invocation>/} to {@code <invocation>.json.gz}</li>
 *   <li>Pre-existing uncompressed {@code logs/archive/<dest>/<yyyy-MM>/*.log} to {@code *.log.gz}</li>
 *   <li>Unpacked {@code conversations/.trash/<id>/<uuid>/files/} to {@code files.tar.gz}</li>
 *   <li>Inactive exited sessions' {@code process-output/<session>/*.log} (&gt;24h idle) to {@code *.log.gz}</li>
 *   <li>Inactive {@code logs/transcripts/<segment>/cli.log} (&gt;24h idle, writer lock unheld) to {@code cli.<ts>.log.gz}</li>
 *   <li>Uncompressed snapshot directories in {@code memory-backups/}, {@code .kompile/enforcer-archive/},
 *       and {@code <home>/archive/} (&gt;24h idle) to verified {@code <name>.tar.gz}</li>
 * </ul>
 */
public final class CompressArchivesGcTarget implements GcTarget {

    public static final String ID = "compress";
    private static final Logger log = LoggerFactory.getLogger(CompressArchivesGcTarget.class);
    private static final Duration MIN_IDLE_BEFORE_COMPRESS = Duration.ofHours(24);

    @Override public String id() { return ID; }

    @Override public String description() {
        return "Compress pre-existing archives and legacy trees in place (details, log archives, trash, "
                + "idle process-output/transcript logs, memory-backups, enforcer/home archives)";
    }

    @Override public boolean reversible() { return true; }

    @Override public boolean defaultSelected() { return true; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        Path home = options.getKompileHome().toAbsolutePath().normalize();
        Path conversations = options.conversationsDirectory().toAbsolutePath().normalize();
        Path working = options.getWorkingDirectory() == null ? null
                : options.getWorkingDirectory().toAbsolutePath().normalize();
        long cutoff = Instant.now().minus(MIN_IDLE_BEFORE_COMPRESS).toEpochMilli();

        long scanned = 0L;
        long reclaimed = 0L;
        int items = 0;
        List<String> notes = new ArrayList<>();
        List<String> failures = new ArrayList<>();

        // 1. Legacy 5-file tool-calls/details/<session>/<invocation>/ -> <invocation>.json.gz
        ToolInvocationDetails details = new ToolInvocationDetails(conversations.resolve("tool-calls"));
        ToolInvocationDetails.CompressionResult detailsRes = details.compressLegacy(dryRun);
        scanned += detailsRes.originalBytes();
        items += detailsRes.migrated();
        failures.addAll(detailsRes.failures());
        if (detailsRes.migrated() > 0) {
            if (dryRun) {
                notes.add("would compress " + detailsRes.migrated() + " legacy tool-call detail dir(s) ("
                        + GcReport.formatBytes(detailsRes.originalBytes()) + ")");
            } else {
                reclaimed += detailsRes.reclaimedBytes();
                notes.add("compressed " + detailsRes.migrated() + " legacy tool-call detail dir(s): "
                        + GcReport.formatBytes(detailsRes.originalBytes()) + " -> "
                        + GcReport.formatBytes(detailsRes.compressedBytes()));
            }
        }

        // 2. Unpacked conversations/.trash archives -> files.tar.gz
        ChatTranscriptRetention.PackResult trashPack = ChatTranscriptRetention.packTrash(conversations.toFile(), dryRun);
        scanned += trashPack.originalBytes();
        items += trashPack.packed();
        failures.addAll(trashPack.failures());
        if (trashPack.packed() > 0) {
            if (dryRun) {
                notes.add("would pack " + trashPack.packed() + " chat trash archive(s) ("
                        + GcReport.formatBytes(trashPack.originalBytes()) + ")");
            } else {
                reclaimed += trashPack.reclaimedBytes();
                notes.add("packed " + trashPack.packed() + " chat trash archive(s): "
                        + GcReport.formatBytes(trashPack.originalBytes()) + " -> "
                        + GcReport.formatBytes(trashPack.packedBytes()));
            }
        }

        // 3. Pre-existing uncompressed logs/archive/**/*.log -> *.log.gz
        long[] logArchiveStats = compressLogArchive(home.resolve("logs"), dryRun, failures);
        scanned += logArchiveStats[1];
        reclaimed += logArchiveStats[2];
        items += (int) logArchiveStats[0];
        if (logArchiveStats[0] > 0) {
            notes.add((dryRun ? "would gzip " : "gzipped ") + logArchiveStats[0]
                    + " archived log file(s) (" + GcReport.formatBytes(logArchiveStats[1])
                    + (dryRun ? ")" : ", saved " + GcReport.formatBytes(logArchiveStats[2]) + ")"));
        }

        // 4. Exited idle (>24h) process-output/<session>/*.log -> *.log.gz
        Set<Path> processRoots = new LinkedHashSet<>();
        processRoots.add(home.resolve("process-output"));
        if (working != null) processRoots.add(working.resolve(".kompile").resolve("process-output"));
        long[] procStats = compressIdleProcessLogs(processRoots, conversations, options.getCurrentSessionId(),
                cutoff, dryRun, failures);
        scanned += procStats[1];
        reclaimed += procStats[2];
        items += (int) procStats[0];
        if (procStats[0] > 0) {
            notes.add((dryRun ? "would gzip " : "gzipped ") + procStats[0]
                    + " idle process-output log(s) (" + GcReport.formatBytes(procStats[1])
                    + (dryRun ? ")" : ", saved " + GcReport.formatBytes(procStats[2]) + ")"));
        }

        // 5. Inactive (>24h, writer lock unheld) logs/transcripts/<segment>/cli.log -> cli.<mtime>.log.gz
        long[] txStats = compressIdleTranscriptLogs(home.resolve("logs").resolve("transcripts"),
                conversations, options.getCurrentSessionId(), cutoff, dryRun, failures);
        scanned += txStats[1];
        reclaimed += txStats[2];
        items += (int) txStats[0];
        if (txStats[0] > 0) {
            notes.add((dryRun ? "would gzip " : "gzipped ") + txStats[0]
                    + " inactive transcript cli.log file(s) (" + GcReport.formatBytes(txStats[1])
                    + (dryRun ? ")" : ", saved " + GcReport.formatBytes(txStats[2]) + ")"));
        }

        // 6. Pre-existing snapshot directories in memory-backups/, enforcer-archive/, and <home>/archive/
        Set<Path> snapshotRoots = new LinkedHashSet<>();
        snapshotRoots.add(home.resolve("memory-backups"));
        snapshotRoots.add(home.resolve("archive"));
        if (working != null) {
            snapshotRoots.add(working.resolve(".kompile").resolve("memory-backups"));
            snapshotRoots.add(working.resolve(".kompile").resolve("enforcer-archive"));
        }
        long[] dirPackStats = packSnapshotDirectories(snapshotRoots, conversations, options.getCurrentSessionId(),
                cutoff, dryRun, failures);
        scanned += dirPackStats[1];
        reclaimed += dirPackStats[2];
        items += (int) dirPackStats[0];
        if (dirPackStats[0] > 0) {
            notes.add((dryRun ? "would tar.gz-pack " : "tar.gz-packed ") + dirPackStats[0]
                    + " archive/backup snapshot dir(s) (" + GcReport.formatBytes(dirPackStats[1])
                    + (dryRun ? ")" : ", saved " + GcReport.formatBytes(dirPackStats[2]) + ")"));
        }

        if (notes.isEmpty()) {
            notes.add("no pre-existing uncompressed archives eligible for compression");
        }
        return new GcResult(ID, dryRun, scanned, reclaimed, items, notes, failures);
    }

    // Returns [count, originalBytes, reclaimedBytes]
    private static long[] compressLogArchive(Path logsDir, boolean dryRun, List<String> failures) {
        Path archiveRoot = logsDir.resolve("archive");
        if (!Files.isDirectory(archiveRoot, NOFOLLOW_LINKS)) return new long[]{0, 0, 0};
        long count = 0, original = 0;
        try (Stream<Path> walk = Files.walk(archiveRoot, 4)) {
            for (Path file : walk.filter(p -> Files.isRegularFile(p, NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(p) && isUncompressedLogName(p.getFileName().toString())).toList()) {
                count++;
                original += Files.size(file);
            }
        } catch (IOException e) {
            failures.add("logs/archive: " + e.getMessage());
            return new long[]{0, 0, 0};
        }
        if (dryRun || count == 0) return new long[]{count, original, 0};
        long before = safeSize(archiveRoot);
        int compressed = new LogArchiver(logsDir.toFile()).compressExistingArchives();
        long after = safeSize(archiveRoot);
        return new long[]{compressed, original, Math.max(0L, before - after)};
    }

    private static long[] compressIdleProcessLogs(Set<Path> roots, Path conversations, String currentSessionId,
                                                  long cutoff, boolean dryRun, List<String> failures) throws IOException {
        long count = 0, original = 0, reclaimed = 0;
        for (Path root : roots) {
            for (Path sessionDir : list(root)) {
                if (!Files.isDirectory(sessionDir, NOFOLLOW_LINKS) || Files.isSymbolicLink(sessionDir)) continue;
                String sessionId = sessionDir.getFileName().toString();
                if (sessionId.equals(currentSessionId) || protectedFromCleanup(conversations, sessionId)) continue;
                for (Path file : list(sessionDir)) {
                    if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) continue;
                    String name = file.getFileName().toString();
                    if (!name.endsWith(".log")) continue;
                    long[] st = GcFiles.stats(file);
                    if (st[0] == 0 || st[1] >= cutoff) continue;
                    count++;
                    original += st[0];
                    if (!dryRun) {
                        try {
                            Path target = file.resolveSibling(name + ".gz");
                            long compressed = gzipVerifiedAndReplace(file, target);
                            reclaimed += Math.max(0L, st[0] - compressed);
                        } catch (IOException e) {
                            failures.add(sessionId + "/" + name + ": " + e.getMessage());
                        }
                    }
                }
            }
        }
        return new long[]{count, original, reclaimed};
    }

    private static long[] compressIdleTranscriptLogs(Path transcriptsRoot, Path conversations, String currentSessionId,
                                                     long cutoff, boolean dryRun, List<String> failures) throws IOException {
        long count = 0, original = 0, reclaimed = 0;
        for (Path segDir : list(transcriptsRoot)) {
            if (!Files.isDirectory(segDir, NOFOLLOW_LINKS) || Files.isSymbolicLink(segDir)) continue;
            Path cliLog = segDir.resolve("cli.log");
            if (!Files.isRegularFile(cliLog, NOFOLLOW_LINKS) || Files.isSymbolicLink(cliLog)) continue;
            long[] st = GcFiles.stats(cliLog);
            if (st[0] == 0 || st[1] >= cutoff) continue;
            String sessionId = decodeSegment(segDir.getFileName().toString());
            if (sessionId != null && (sessionId.equals(currentSessionId) || protectedFromCleanup(conversations, sessionId))) {
                continue;
            }
            if (dryRun) {
                count++;
                original += st[0];
                continue;
            }
            Path lockFile = segDir.resolve("writer.lock");
            try (FileChannel ch = Files.exists(lockFile, NOFOLLOW_LINKS)
                    ? FileChannel.open(lockFile, StandardOpenOption.WRITE, NOFOLLOW_LINKS) : null;
                 FileLock lock = ch == null ? null : ch.tryLock()) {
                if (ch != null && lock == null) continue; // active writer
                Path target = segDir.resolve("cli." + st[1] + ".log.gz");
                long compressed = gzipVerifiedAndReplace(cliLog, target);
                count++;
                original += st[0];
                reclaimed += Math.max(0L, st[0] - compressed);
            } catch (OverlappingFileLockException busy) {
                // active writer in this JVM
            } catch (IOException e) {
                failures.add("logs/transcripts/" + segDir.getFileName() + ": " + e.getMessage());
            }
        }
        return new long[]{count, original, reclaimed};
    }

    private static long[] packSnapshotDirectories(Set<Path> roots, Path conversations, String currentSessionId,
                                                  long cutoff, boolean dryRun, List<String> failures) throws IOException {
        long count = 0, original = 0, reclaimed = 0;
        for (Path root : roots) {
            for (Path entry : list(root)) {
                if (!Files.isDirectory(entry, NOFOLLOW_LINKS) || Files.isSymbolicLink(entry)) continue;
                String name = entry.getFileName().toString();
                if (name.startsWith(".")) continue;
                if (name.equals(currentSessionId) || protectedFromCleanup(conversations, name)) continue;
                long[] st = GcFiles.stats(entry);
                if (st[0] == 0 || st[1] >= cutoff) continue;
                Path target = root.resolve(name + ".tar.gz");
                if (Files.exists(target, NOFOLLOW_LINKS)) continue;
                count++;
                original += st[0];
                if (!dryRun) {
                    try {
                        long compressed = tarGzVerifiedAndReplace(entry, target, FileTime.fromMillis(st[1]));
                        reclaimed += Math.max(0L, st[0] - compressed);
                    } catch (IOException e) {
                        failures.add(root.getFileName() + "/" + name + ": " + e.getMessage());
                    }
                }
            }
        }
        return new long[]{count, original, reclaimed};
    }

    /** Atomically gzips {@code src} -> {@code target}, verifies SHA-256 round-trip, then removes {@code src}. */
    static long gzipVerifiedAndReplace(Path src, Path target) throws IOException {
        if (Files.isSymbolicLink(src) || Files.isSymbolicLink(target)) throw new IOException("Symlink refused");
        FileTime mtime = Files.getLastModifiedTime(src, NOFOLLOW_LINKS);
        Path tmp = Files.createTempFile(target.getParent(), ".compress-", ".gz.tmp");
        try {
            MessageDigest writeDigest = sha256();
            byte[] buf = new byte[1 << 16];
            long written = 0L;
            try (InputStream in = new BufferedInputStream(Files.newInputStream(src, NOFOLLOW_LINKS), 1 << 16);
                 OutputStream out = new GZIPOutputStream(new BufferedOutputStream(
                         Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING), 1 << 16))) {
                for (int n; (n = in.read(buf)) >= 0; written += n) {
                    out.write(buf, 0, n);
                    writeDigest.update(buf, 0, n);
                }
            }
            // Verify gzip stream + CRC trailer + exact uncompressed content digest.
            MessageDigest readDigest = sha256();
            long read = 0L;
            try (GZIPInputStream verify = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(tmp, NOFOLLOW_LINKS), 1 << 16))) {
                for (int n; (n = verify.read(buf)) >= 0; read += n) {
                    readDigest.update(buf, 0, n);
                }
            }
            if (read != written || !MessageDigest.isEqual(writeDigest.digest(), readDigest.digest())) {
                throw new IOException("Gzip verification digest mismatch");
            }
            Files.setLastModifiedTime(tmp, mtime);
            moveAtomically(tmp, target);
            long packedBytes = Files.size(target);
            Files.deleteIfExists(src);
            return packedBytes;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Packs directory {@code dir} into {@code target} (.tar.gz), verifies digest + trailer, then removes {@code dir}. */
    static long tarGzVerifiedAndReplace(Path dir, Path target, FileTime preservedMtime) throws IOException {
        if (Files.isSymbolicLink(dir) || Files.isSymbolicLink(target)) throw new IOException("Symlink refused");
        Path tmp = Files.createTempFile(target.getParent(), ".pack-", ".tar.gz.tmp");
        try {
            MessageDigest writeDigest = sha256();
            long[] writeEntries = {0L};
            byte[] buf = new byte[1 << 16];
            try (OutputStream raw = Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                 TarArchiveOutputStream tar = new TarArchiveOutputStream(
                         new GZIPOutputStream(new BufferedOutputStream(raw, 1 << 16)))) {
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
                Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                    @Override public FileVisitResult preVisitDirectory(Path sub, BasicFileAttributes attrs) throws IOException {
                        if (sub.equals(dir)) return FileVisitResult.CONTINUE;
                        String name = relName(dir, sub);
                        TarArchiveEntry e = new TarArchiveEntry(name + "/");
                        e.setModTime(attrs.lastModifiedTime().toMillis());
                        tar.putArchiveEntry(e);
                        tar.closeArchiveEntry();
                        absorb(writeDigest, 'd', name);
                        writeEntries[0]++;
                        return FileVisitResult.CONTINUE;
                    }

                    @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        String name = relName(dir, file);
                        if (attrs.isSymbolicLink()) {
                            String link = Files.readSymbolicLink(file).toString();
                            TarArchiveEntry e = new TarArchiveEntry(name, TarConstants.LF_SYMLINK);
                            e.setLinkName(link);
                            e.setModTime(attrs.lastModifiedTime().toMillis());
                            tar.putArchiveEntry(e);
                            tar.closeArchiveEntry();
                            absorb(writeDigest, 'l', name);
                            writeDigest.update(link.getBytes(StandardCharsets.UTF_8));
                        } else if (attrs.isRegularFile()) {
                            TarArchiveEntry e = new TarArchiveEntry(name);
                            e.setSize(attrs.size());
                            e.setModTime(attrs.lastModifiedTime().toMillis());
                            tar.putArchiveEntry(e);
                            absorb(writeDigest, 'f', name);
                            long copied = 0L;
                            try (InputStream in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                                for (int n; (n = in.read(buf)) >= 0; copied += n) {
                                    tar.write(buf, 0, n);
                                    writeDigest.update(buf, 0, n);
                                }
                            }
                            if (copied != attrs.size()) throw new IOException("File changed while packing: " + name);
                            tar.closeArchiveEntry();
                        } else {
                            throw new IOException("Unsupported entry: " + name);
                        }
                        writeEntries[0]++;
                        return FileVisitResult.CONTINUE;
                    }
                });
                tar.finish();
            }

            // Full read-back verification including gzip CRC trailer.
            MessageDigest readDigest = sha256();
            long readEntries = 0L;
            try (GZIPInputStream gz = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(tmp, NOFOLLOW_LINKS), 1 << 16));
                 TarArchiveInputStream tar = new TarArchiveInputStream(gz)) {
                for (TarArchiveEntry e; (e = tar.getNextEntry()) != null; readEntries++) {
                    String name = e.getName();
                    if (e.isDirectory() && name.endsWith("/")) name = name.substring(0, name.length() - 1);
                    if (e.isDirectory()) {
                        absorb(readDigest, 'd', name);
                    } else if (e.isSymbolicLink()) {
                        absorb(readDigest, 'l', name);
                        readDigest.update(e.getLinkName().getBytes(StandardCharsets.UTF_8));
                    } else {
                        absorb(readDigest, 'f', name);
                        for (int n; (n = tar.read(buf)) >= 0; ) readDigest.update(buf, 0, n);
                    }
                }
                while (gz.read(buf) >= 0) { /* drain gzip trailer */ }
            }
            if (readEntries != writeEntries[0] || !MessageDigest.isEqual(writeDigest.digest(), readDigest.digest())) {
                throw new IOException("tar.gz verification mismatch");
            }
            if (preservedMtime != null) Files.setLastModifiedTime(tmp, preservedMtime);
            moveAtomically(tmp, target);
            long packedBytes = Files.size(target);
            GcFiles.delete(dir);
            return packedBytes;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void moveAtomically(Path src, Path target) throws IOException {
        try {
            Files.move(src, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(src, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isUncompressedLogName(String name) {
        return name.endsWith(".log") || name.matches(".*\\.log\\.[0-9]+");
    }

    private static String relName(Path root, Path file) {
        return root.relativize(file).toString().replace(File.separatorChar, '/');
    }

    private static void absorb(MessageDigest digest, char kind, String name) {
        digest.update((byte) kind);
        digest.update(name.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static long safeSize(Path path) {
        try { return GcFiles.size(path); } catch (IOException e) { return 0L; }
    }

    private static String decodeSegment(String segment) {
        if (segment == null || segment.isEmpty()) return null;
        if (segment.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) return segment;
        if (segment.startsWith("~") && segment.length() > 1 && (segment.length() - 1) % 2 == 0) {
            try { return new String(HexFormat.of().parseHex(segment.substring(1)), StandardCharsets.UTF_8); }
            catch (IllegalArgumentException ignored) { return null; }
        }
        return segment;
    }

    private static boolean protectedFromCleanup(Path conversations, String id) {
        try { return ChatTranscriptRetention.protectedFromCleanup(conversations.toFile(), id); }
        catch (IOException failure) {
            log.debug("Could not evaluate protection for {}: {}", id, failure.getMessage());
            return true;
        }
    }

    private static List<Path> list(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return List.of();
        try (Stream<Path> entries = Files.list(directory)) { return entries.toList(); }
    }
}
