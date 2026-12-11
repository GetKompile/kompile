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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.logs.LogPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Garbage-collects exited sessions' background process output directories under both
 * {@code <workingDirectory>/.kompile/process-output/<session>} and
 * {@code <kompileHome>/process-output/<session>}.
 *
 * <p>Never touches the current interactive session or any active/pinned session.
 * {@link #sweepAtStartup()} runs a best-effort, 12-hour rate-limited pass at CLI startup.
 */
public final class ProcessOutputGcTarget implements GcTarget {

    public static final String ID = "process-output";
    private static final Logger log = LoggerFactory.getLogger(ProcessOutputGcTarget.class);
    private static final Duration MIN_SWEEP_INTERVAL = Duration.ofHours(12);
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]*");

    @Override public String id() { return ID; }

    @Override public String description() {
        return "Delete exited sessions' background process-output logs idle past the configured age";
    }

    @Override public boolean reversible() { return false; }

    @Override public boolean defaultSelected() { return true; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        long idleDays = options.getProcessOutputMaxIdleDays();
        Set<Path> roots = new LinkedHashSet<>();
        roots.add(options.getKompileHome().resolve("process-output").toAbsolutePath().normalize());
        for (Path project : options.projectRoots()) {
            roots.add(project.resolve(".kompile").resolve("process-output").toAbsolutePath().normalize());
        }

        long scanned = 0;
        if (idleDays <= 0) {
            for (Path root : roots) scanned += GcFiles.size(root);
            return new GcResult(ID, dryRun, scanned, 0, 0,
                    List.of("age rule disabled (processOutputMaxIdleDays <= 0)"), List.of());
        }

        long cutoff = Instant.now().minus(Duration.ofDays(idleDays)).toEpochMilli();
        Path conversations = options.conversationsDirectory();
        List<Path> candidates = new ArrayList<>();
        List<Long> candidateBytes = new ArrayList<>();

        for (Path root : roots) {
            for (Path entry : list(root)) {
                if (Files.isSymbolicLink(entry)) continue;
                String id = entry.getFileName().toString();
                if (!SAFE_ID.matcher(id).matches() || id.contains("..")) continue;
                long[] st = GcFiles.stats(entry);
                scanned += st[0];
                if (id.equals(options.getCurrentSessionId())) continue;
                if (protectedFromCleanup(conversations, id)) continue;
                if (st[1] >= cutoff) continue;
                candidates.add(entry);
                candidateBytes.add(st[0]);
            }
        }

        long reclaimed = 0;
        int removed = 0;
        List<String> failures = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            Path candidate = candidates.get(i);
            long bytes = candidateBytes.get(i);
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
        String note = (dryRun ? "would delete " : "deleted ") + removed + " process-output session dir"
                + (removed == 1 ? "" : "s") + " (idle > " + idleDays + " day" + (idleDays == 1 ? "" : "s") + ")";
        return new GcResult(ID, dryRun, scanned, reclaimed, removed, List.of(note), failures);
    }

    /** Best-effort, 12h rate-limited startup sweep covering ~/.kompile and every known project's .kompile. */
    public static void sweepAtStartup() {
        try {
            File stamp = new File(LogPaths.logsDirectory(), ".process-output-sweep.stamp");
            if (stamp.isFile()
                    && System.currentTimeMillis() - stamp.lastModified() < MIN_SWEEP_INTERVAL.toMillis()) {
                return;
            }
            GcConfig config = GcConfig.load();
            Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
            Path workingDir = Files.isDirectory(cwd.resolve(".kompile"), NOFOLLOW_LINKS) ? cwd : null;
            Path kompileHome = KompileHome.homeDirectory().toPath();
            GcOptions options = config.toOptions(kompileHome, workingDir).toBuilder()
                    .projectDirectories(KnownProjects.roots(kompileHome, workingDir))
                    .build();
            new ProcessOutputGcTarget().run(options, false);
            File parent = stamp.getParentFile();
            if (parent != null) Files.createDirectories(parent.toPath());
            Files.writeString(stamp.toPath(), Instant.now().toString());
        } catch (Throwable failure) {
            log.debug("Automatic process-output sweep skipped: {}", failure.getMessage());
        }
    }

    private static boolean protectedFromCleanup(Path conversations, String id) {
        try {
            return ChatTranscriptRetention.protectedFromCleanup(conversations.toFile(), id);
        } catch (IOException failure) {
            log.debug("Could not evaluate protection for {}: {}", id, failure.getMessage());
            return true;
        }
    }

    private static List<Path> list(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return List.of();
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.toList();
        }
    }
}
