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

package ai.kompile.cli.common.logs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

/**
 * Moves retired log runs into the cold archive tree (gzip-compressed) and prunes expired archives.
 *
 * <p>Layout:
 * <pre>
 *   ~/.kompile/logs/archive/
 *     agents/2026-08/&lt;processId&gt;.log.gz (+ .meta.json)
 *     subprocesses/2026-08/&lt;runId&gt;.log.gz (+ .meta.json)
 *     crawls/2026-08/&lt;jobId&gt;.log.gz
 *     lsp/2026-08/&lt;server&gt;.log.gz
 *     cli/2026-08/&lt;name&gt;.log.gz
 * </pre>
 *
 * <p>The month bucket is derived from the log's modification time. Cold retention
 * deletes a bucket only once the entire month is older than {@code coldRetention}.
 * Archiving preserves the original mtime so read-back ordering is stable.
 */
public final class LogArchiver {

    private static final Logger log = LoggerFactory.getLogger(LogArchiver.class);
    private final File logsRootOverride;

    public LogArchiver() {
        this(null);
    }

    /** Explicit logs root (for non-default {@code kompileHome} runs and tests). */
    public LogArchiver(File logsRootOverride) {
        this.logsRootOverride = logsRootOverride;
    }

    /** {@code <logs-root>/archive} */
    public File archiveRoot() {
        File base = logsRootOverride != null ? logsRootOverride : LogPaths.logsDirectory();
        return new File(base, "archive");
    }

    /** {@code <logs-root>/archive/<destination>} */
    public File destinationRoot(String destination) {
        return new File(archiveRoot(), LogPaths.safePathSegment(destination));
    }

    /**
     * Compresses a single log file (gzip, unless already {@code .gz}) into the archive tree under
     * the given destination's month bucket, removing the original only after durable replacement,
     * and moves its optional {@code .meta.json} sidecar beside it.
     */
    public boolean archive(File logFile, File metaFile, String destination) {
        if (logFile == null || !logFile.isFile()) {
            return false;
        }
        try {
            File monthDir = monthDir(destination, logFile.lastModified());
            Files.createDirectories(monthDir.toPath());
            if (logFile.getName().endsWith(".gz")) {
                moveInto(logFile, monthDir);
            } else {
                gzipInto(logFile, monthDir);
            }
            if (metaFile != null && metaFile.isFile()) {
                moveInto(metaFile, monthDir);
            }
            return true;
        } catch (IOException e) {
            log.warn("Failed to archive {}: {}", logFile, e.getMessage());
            return false;
        }
    }

    /** Archive a log with no metadata sidecar (e.g. crawl logs). */
    public boolean archive(File logFile, String destination) {
        return archive(logFile, null, destination);
    }

    /** Deletes expired month buckets for one destination. Returns the number of buckets removed. */
    public int applyColdRetention(String destination, Duration coldRetention) {
        File root = destinationRoot(destination);
        File[] months = root.listFiles(File::isDirectory);
        if (months == null) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(coldRetention);
        int deleted = 0;
        for (File month : months) {
            YearMonth ym = parseYearMonth(month.getName());
            if (ym == null) {
                continue;
            }
            Instant monthEnd = ym.atEndOfMonth().atTime(23, 59, 59).toInstant(ZoneOffset.UTC);
            if (monthEnd.isBefore(cutoff) && deleteRecursively(month)) {
                deleted++;
            }
        }
        return deleted;
    }

    /** Applies cold retention across every destination under the archive root. */
    public int applyColdRetentionAll(Duration coldRetention) {
        File root = archiveRoot();
        File[] destinations = root.listFiles(File::isDirectory);
        if (destinations == null) {
            return 0;
        }
        int total = 0;
        for (File dest : destinations) {
            total += applyColdRetention(dest.getName(), coldRetention);
        }
        return total;
    }

    private File monthDir(String destination, long epochMillis) {
        YearMonth ym = YearMonth.from(Instant.ofEpochMilli(epochMillis).atZone(ZoneOffset.UTC));
        return new File(destinationRoot(destination),
                String.format("%04d-%02d", ym.getYear(), ym.getMonthValue()));
    }

    private static void gzipInto(File src, File monthDir) throws IOException {
        Path srcPath = src.toPath();
        FileTime originalMtime = Files.getLastModifiedTime(srcPath, LinkOption.NOFOLLOW_LINKS);
        String gzName = src.getName() + ".gz";
        Path target = monthDir.toPath().resolve(gzName);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            target = monthDir.toPath().resolve(uniqueName(src.getName()) + ".gz");
        }
        Path temporary = Files.createTempFile(monthDir.toPath(), ".archive-", ".gz.tmp");
        try {
            byte[] buffer = new byte[1 << 16];
            try (InputStream in = new BufferedInputStream(Files.newInputStream(srcPath, LinkOption.NOFOLLOW_LINKS), 1 << 16);
                 OutputStream out = new GZIPOutputStream(new BufferedOutputStream(
                         Files.newOutputStream(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING), 1 << 16))) {
                for (int n; (n = in.read(buffer)) >= 0; ) {
                    out.write(buffer, 0, n);
                }
            }
            Files.setLastModifiedTime(temporary, originalMtime);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.deleteIfExists(srcPath);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Compresses any legacy uncompressed {@code *.log} files already sitting inside the archive
     * tree into {@code *.log.gz}. Returns the number of archived logs compressed.
     */
    public int compressExistingArchives() {
        File root = archiveRoot();
        if (!root.isDirectory()) return 0;
        int compressed = 0;
        try (Stream<Path> walk = Files.walk(root.toPath(), 4)) {
            for (Path file : walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(p)
                    && (p.getFileName().toString().endsWith(".log")
                    || p.getFileName().toString().matches(".*\\.log\\.[0-9]+"))).toList()) {
                try {
                    gzipInto(file.toFile(), file.getParent().toFile());
                    compressed++;
                } catch (IOException e) {
                    log.warn("Failed to compress archived log {}: {}", file, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("Failed to scan archive root {}: {}", root, e.getMessage());
        }
        return compressed;
    }

    private static void moveInto(File src, File monthDir) throws IOException {
        Path target = monthDir.toPath().resolve(src.getName());
        if (Files.exists(target)) {
            target = monthDir.toPath().resolve(uniqueName(src.getName()));
        }
        Files.move(src.toPath(), target, StandardCopyOption.REPLACE_EXISTING);
    }

    private static String uniqueName(String name) {
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        return base + "-" + UUID.randomUUID().toString().substring(0, 8) + ext;
    }

    private static YearMonth parseYearMonth(String name) {
        try {
            return YearMonth.parse(name);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static boolean deleteRecursively(File dir) {
        try (Stream<Path> walk = Files.walk(dir.toPath())) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best-effort prune
                }
            });
            return true;
        } catch (IOException e) {
            log.warn("Failed to delete archive bucket {}: {}", dir, e.getMessage());
            return false;
        }
    }
}
