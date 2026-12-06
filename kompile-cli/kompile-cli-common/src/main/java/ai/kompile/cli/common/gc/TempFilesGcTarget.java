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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Removes abandoned temporary files: stale {@code .metrics-*.tmp} files in the conversations
 * directory and entries directly under {@code <kompile-home>/tmp}. Anything younger than a day
 * may still belong to a running process and is kept. Lock files and credential temporaries are
 * never candidates, whatever their age.
 */
public final class TempFilesGcTarget implements GcTarget {

    public static final String ID = "temp";

    static final Duration MIN_AGE = Duration.ofHours(24);
    static final Duration TRUNCATED_OUTPUT_MAX_AGE = Duration.ofDays(7);

    @Override public String id() { return ID; }

    @Override public String description() {
        return "Delete abandoned temporary files (tmp, metrics/registry .tmp, aged truncated-outputs)";
    }

    @Override public boolean reversible() { return false; }

    @Override public boolean defaultSelected() { return true; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        long cutoff = Instant.now().minus(MIN_AGE).toEpochMilli();
        long truncatedCutoff = Instant.now().minus(TRUNCATED_OUTPUT_MAX_AGE).toEpochMilli();
        long scanned = 0;
        List<Path> candidates = new ArrayList<>();
        Path conversations = options.conversationsDirectory();
        for (Path entry : list(conversations)) {
            String name = entry.getFileName().toString();
            boolean staleConvTmp = (name.startsWith(".metrics-") && name.endsWith(".tmp"))
                    || name.startsWith(".search-index.db.gc-rebuild-")
                    || name.startsWith(".search-index.db.gc-backup-");
            if (staleConvTmp && Files.isRegularFile(entry, NOFOLLOW_LINKS)) {
                long[] st = GcFiles.stats(entry);
                scanned += st[0];
                if (st[1] < cutoff) candidates.add(entry);
            }
        }
        for (Path entry : list(options.getKompileHome().resolve("tmp"))) {
            String name = entry.getFileName().toString();
            if (SessionTmpPaths.TOMCAT_DIR_NAME.equals(name) && Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                for (Path child : list(entry)) {
                    if (Files.isSymbolicLink(child)) continue;
                    String childName = child.getFileName().toString();
                    long[] st = GcFiles.stats(child);
                    scanned += st[0];
                    long pid = SessionTmpPaths.parseTomcatDirPid(childName);
                    if (pid > 0L) {
                        if (!SessionTmpPaths.isLiveTomcatPidDir(childName)) {
                            candidates.add(child);
                        }
                    } else if (!protectedName(childName) && st[1] < cutoff) {
                        candidates.add(child);
                    }
                }
                continue;
            }
            long[] st = GcFiles.stats(entry);
            scanned += st[0];
            if (!protectedName(name) && st[1] < cutoff) candidates.add(entry);
        }
        // Abandoned atomic-save temporaries left behind by killed SessionRegistry writers.
        for (Path entry : list(options.getKompileHome().resolve("sessions"))) {
            String name = entry.getFileName().toString();
            if (name.startsWith("registry-") && name.endsWith(".tmp")
                    && Files.isRegularFile(entry, NOFOLLOW_LINKS)) {
                long[] st = GcFiles.stats(entry);
                scanned += st[0];
                if (st[1] < cutoff) candidates.add(entry);
            }
        }
        // OutputTruncator saves >12 KiB tool outputs under truncated-outputs/ with a 7-day TTL.
        for (Path entry : list(options.getKompileHome().resolve("truncated-outputs"))) {
            if (!Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue;
            long[] st = GcFiles.stats(entry);
            scanned += st[0];
            if (st[1] < truncatedCutoff) candidates.add(entry);
        }
        // Orphaned web-chat attachment staging directories under run/ left behind after abnormal exits.
        for (Path entry : list(options.getKompileHome().resolve("run"))) {
            String name = entry.getFileName().toString();
            if (name.startsWith("web-chat-attachment-") && Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                long[] st = GcFiles.stats(entry);
                scanned += st[0];
                if (st[1] < cutoff) candidates.add(entry);
            }
        }

        long reclaimed = 0;
        int removed = 0;
        List<String> failures = new ArrayList<>();
        for (Path candidate : candidates) {
            long bytes = GcFiles.size(candidate);
            if (!dryRun) {
                try {
                    GcFiles.delete(candidate);
                } catch (IOException failure) {
                    failures.add(candidate.getFileName() + ": " + failure.getMessage());
                    continue;
                }
            }
            reclaimed += bytes;
            removed++;
        }
        String note = (dryRun ? "would delete " : "deleted ") + removed + " temporary entr" + (removed == 1 ? "y" : "ies");
        return new GcResult(ID, dryRun, scanned, reclaimed, removed, List.of(note), failures);
    }

    /** Lock inodes are shared with live writers and credential temporaries are never ours to touch. */
    static boolean protectedName(String name) {
        return name.startsWith("auth.json") || name.endsWith(".lock");
    }

    private static List<Path> list(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return List.of();
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.toList();
        }
    }
}
