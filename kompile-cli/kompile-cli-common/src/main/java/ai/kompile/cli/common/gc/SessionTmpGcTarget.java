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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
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
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Garbage-collects the per-session scratch directories created by the {@code /tmp} write
 * ban redirect ({@code conversations/<id>/tmp}). Two modes:
 *
 * <ul>
 *   <li>{@code explicitSessionTmpId} set — delete that one conversation's scratch regardless
 *       of age (the {@code session_id} gc parameter; {@code "current"} is resolved by the
 *       caller). This is the "empty my session's scratch" path.</li>
 *   <li>Otherwise — delete scratch of conversations idle longer than
 *       {@code sessionTmpMaxIdleDays} (last write inside the subtree), never the current
 *       interactive session and never pinned/active/published conversations.</li>
 * </ul>
 *
 * <p>Only {@code tmp/} subtrees are touched; tool results and transcripts stay with the
 * chats target. {@link #sweepAtStartup()} is a best-effort, rate-limited automatic pass.
 */
public final class SessionTmpGcTarget implements GcTarget {

    public static final String ID = "session-tmp";
    private static final Logger log = LoggerFactory.getLogger(SessionTmpGcTarget.class);
    private static final Duration MIN_SWEEP_INTERVAL = Duration.ofHours(12);
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]*");

    @Override public String id() { return ID; }

    @Override public String description() {
        return "Delete per-session scratch dirs (conversations/<id>/tmp) idle past the configured age";
    }

    @Override public boolean reversible() { return false; }

    @Override public boolean defaultSelected() { return true; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        Path conversations = options.conversationsDirectory();
        List<Path> candidates = new ArrayList<>();
        String note;
        String explicit = options.getExplicitSessionTmpId();
        if (explicit != null && !explicit.isBlank()) {
            if (!SAFE_ID.matcher(explicit).matches() || explicit.contains("..")) {
                throw new IOException("Invalid session id for session-tmp gc: " + explicit);
            }
            Path scratch = conversations.resolve(explicit).resolve(SessionTmpPaths.DIR_NAME);
            if (Files.isDirectory(scratch, NOFOLLOW_LINKS)) candidates.add(scratch);
            note = "explicit session " + explicit;
        } else {
            long idleDays = options.getSessionTmpMaxIdleDays();
            if (idleDays <= 0) {
                return new GcResult(ID, dryRun, 0, 0, 0,
                        List.of("age rule disabled (sessionTmpMaxIdleDays <= 0)"), List.of());
            }
            long cutoff = Instant.now().minus(Duration.ofDays(idleDays)).toEpochMilli();
            for (Path entry : list(conversations)) {
                String id = entry.getFileName().toString();
                if (!SAFE_ID.matcher(id).matches() || id.contains("..")) continue;
                if (id.equals(options.getCurrentSessionId())) continue;
                Path scratch = entry.resolve(SessionTmpPaths.DIR_NAME);
                if (!Files.isDirectory(scratch, NOFOLLOW_LINKS)) continue;
                if (protectedFromCleanup(conversations, id)) continue;
                if (lastModified(scratch) >= cutoff) continue;
                candidates.add(scratch);
            }
            note = "idle > " + idleDays + " day" + (idleDays == 1 ? "" : "s");
        }

        long scanned = 0, reclaimed = 0;
        int removed = 0;
        List<String> failures = new ArrayList<>();
        for (Path candidate : candidates) {
            long bytes = GcFiles.size(candidate);
            scanned += bytes;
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
        String summary = (dryRun ? "would delete " : "deleted ") + removed + " scratch director"
                + (removed == 1 ? "y" : "ies") + " (" + note + ")";
        return new GcResult(ID, dryRun, scanned, reclaimed, removed, List.of(summary), failures);
    }

    /**
     * Best-effort automatic sweep of aged session scratch, rate-limited like the log
     * retention sweep and never fatal. Called from the CLI entry point.
     */
    public static void sweepAtStartup() {
        try {
            File stamp = new File(LogPaths.logsDirectory(), ".session-tmp-sweep.stamp");
            if (stamp.isFile()
                    && System.currentTimeMillis() - stamp.lastModified() < MIN_SWEEP_INTERVAL.toMillis()) {
                return;
            }
            GcConfig config = GcConfig.load();
            new SessionTmpGcTarget().run(config.toOptions(KompileHome.homeDirectory().toPath(), null), false);
            File parent = stamp.getParentFile();
            if (parent != null) Files.createDirectories(parent.toPath());
            Files.writeString(stamp.toPath(), Instant.now().toString());
        } catch (Throwable failure) {
            log.debug("Automatic session-tmp sweep skipped: {}", failure.getMessage());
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

    private static long lastModified(Path scratch) throws IOException {
        long latest = Files.getLastModifiedTime(scratch, NOFOLLOW_LINKS).toMillis();
        try (Stream<Path> files = Files.walk(scratch)) {
            for (Path file : files.filter(p -> Files.isRegularFile(p, NOFOLLOW_LINKS)).toList()) {
                latest = Math.max(latest, Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toMillis());
            }
        }
        return latest;
    }

    private static List<Path> list(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return List.of();
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.toList();
        }
    }
}
