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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Cleans stale auxiliary chat state that sits outside {@code conversations/}:
 * <ul>
 *   <li>{@code <home>/queues/queue-*.json} (empty {@code []} files &gt; 1 day, non-empty &gt; 7 days)</li>
 *   <li>{@code <home>/sessions/<id>/} subdirectories older than {@code auxMaxAgeDays} (never active/current)</li>
 *   <li>{@code <home>/subagents/breakdowns/*.json} older than {@code auxMaxAgeDays}</li>
 *   <li>{@code <home>/web-session-state/*} older than {@code auxMaxAgeDays}</li>
 *   <li>{@code <home>/chat_input_history_*} per-session files older than 7 days</li>
 *   <li>{@code <home>/memory-backups/} and {@code <project>/.kompile/memory-backups/} keeping newest N</li>
 *   <li>{@code <project>/.kompile/enforcer-archive/<session>} older than 7 days</li>
 *   <li>{@code <project>/.kompile/coordination/*} older than 7 days (excluding {@code *.lock})</li>
 *   <li>{@code <home>/logs/transcripts/<segment>} orphaned directories whose session no longer exists (&gt; 7 days)</li>
 * </ul>
 */
public final class AuxiliaryStoresGcTarget implements GcTarget {

    public static final String ID = "aux-state";
    private static final Logger log = LoggerFactory.getLogger(AuxiliaryStoresGcTarget.class);
    private static final Duration SHORT_TTL = Duration.ofDays(7);
    private static final Duration EMPTY_QUEUE_TTL = Duration.ofDays(1);
    private static final long MAX_CHAT_HISTORY_BYTES = 1024L * 1024L;
    private static final long KEEP_CHAT_HISTORY_BYTES = 512L * 1024L;

    @Override public String id() { return ID; }

    @Override public String description() {
        return "Clean stale auxiliary chat state (queues, old session dirs, breakdowns, web state, "
                + "enforcer archives, coordination, memory backups, orphaned transcript logs)";
    }

    @Override public boolean reversible() { return false; }

    @Override public boolean defaultSelected() { return true; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        Path home = options.getKompileHome().toAbsolutePath().normalize();
        Path conversations = options.conversationsDirectory().toAbsolutePath().normalize();
        Path working = options.getWorkingDirectory() == null ? null
                : options.getWorkingDirectory().toAbsolutePath().normalize();
        long auxAgeDays = options.getAuxMaxAgeDays();
        int keepBackups = options.getMemoryBackupsKeep();

        long now = Instant.now().toEpochMilli();
        long auxCutoff = auxAgeDays > 0 ? now - Duration.ofDays(auxAgeDays).toMillis() : Long.MIN_VALUE;
        long shortCutoff = now - SHORT_TTL.toMillis();
        long emptyQueueCutoff = now - EMPTY_QUEUE_TTL.toMillis();

        long[] scanned = {0L};
        List<Path> candidates = new ArrayList<>();
        List<Long> candidateBytes = new ArrayList<>();

        // 1. ~/.kompile/queues/queue-*.json
        for (Path entry : list(home.resolve("queues"))) {
            if (!Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue;
            long[] st = GcFiles.stats(entry);
            scanned[0] += st[0];
            boolean emptyQueue = st[0] <= 4; // "[]" or "[]\n"
            long cutoff = emptyQueue ? emptyQueueCutoff : shortCutoff;
            if (auxAgeDays > 0 && st[1] < cutoff) addCandidate(candidates, candidateBytes, entry, st[0]);
        }

        // 2. ~/.kompile/sessions/<dir> (skip registry.json, locks, active/current sessions)
        for (Path entry : list(home.resolve("sessions"))) {
            if (!Files.isDirectory(entry, NOFOLLOW_LINKS)) continue;
            String id = entry.getFileName().toString();
            long[] st = GcFiles.stats(entry);
            scanned[0] += st[0];
            if (auxAgeDays <= 0 || st[1] >= auxCutoff) continue;
            if (id.equals(options.getCurrentSessionId()) || protectedFromCleanup(conversations, id)) continue;
            addCandidate(candidates, candidateBytes, entry, st[0]);
        }

        // 3. ~/.kompile/subagents/breakdowns/*.json
        for (Path entry : list(home.resolve("subagents").resolve("breakdowns"))) {
            if (!Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue;
            long[] st = GcFiles.stats(entry);
            scanned[0] += st[0];
            if (auxAgeDays > 0 && st[1] < auxCutoff) addCandidate(candidates, candidateBytes, entry, st[0]);
        }

        // 4. ~/.kompile/web-session-state/*
        for (Path entry : list(home.resolve("web-session-state"))) {
            if (!Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue;
            String name = entry.getFileName().toString();
            if (name.endsWith(".lock")) continue;
            long[] st = GcFiles.stats(entry);
            scanned[0] += st[0];
            if (auxAgeDays > 0 && st[1] < auxCutoff) addCandidate(candidates, candidateBytes, entry, st[0]);
        }

        // 5. ~/.kompile/chat_input_history_<uuid>
        for (Path entry : list(home)) {
            String name = entry.getFileName().toString();
            if (!name.startsWith("chat_input_history_") || !Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue;
            long[] st = GcFiles.stats(entry);
            scanned[0] += st[0];
            if (auxAgeDays > 0 && st[1] < shortCutoff) addCandidate(candidates, candidateBytes, entry, st[0]);
        }

        // 6. memory-backups/ (global and project), keep newest memoryBackupsKeep snapshots
        collectBackupPruning(home.resolve("memory-backups"), keepBackups, scanned, candidates, candidateBytes);
        if (working != null) {
            Path projectBackups = working.resolve(".kompile").resolve("memory-backups");
            if (!projectBackups.equals(home.resolve("memory-backups"))) {
                collectBackupPruning(projectBackups, keepBackups, scanned, candidates, candidateBytes);
            }
        }

        // 6b. ~/.kompile/backups/lib/*.bak-* (deploy rollback jars), keep newest libBackupsKeep per artifact
        collectLibBackupPruning(home.resolve("backups").resolve("lib"), options.getLibBackupsKeep(),
                scanned, candidates, candidateBytes);

        // 7. <project>/.kompile/enforcer-archive/<session> (> 7d)
        if (working != null) {
            for (Path entry : list(working.resolve(".kompile").resolve("enforcer-archive"))) {
                if (Files.isSymbolicLink(entry)) continue;
                String id = entry.getFileName().toString();
                long[] st = GcFiles.stats(entry);
                scanned[0] += st[0];
                if (auxAgeDays <= 0 || st[1] >= shortCutoff) continue;
                if (id.equals(options.getCurrentSessionId()) || protectedFromCleanup(conversations, id)) continue;
                addCandidate(candidates, candidateBytes, entry, st[0]);
            }
            // 8. <project>/.kompile/coordination/* (> 7d, excluding *.lock)
            for (Path entry : list(working.resolve(".kompile").resolve("coordination"))) {
                if (Files.isSymbolicLink(entry)) continue;
                String name = entry.getFileName().toString();
                if (name.endsWith(".lock")) continue;
                long[] st = GcFiles.stats(entry);
                scanned[0] += st[0];
                if (auxAgeDays > 0 && st[1] < shortCutoff) addCandidate(candidates, candidateBytes, entry, st[0]);
            }
        }

        // 9. Orphaned ~/.kompile/logs/transcripts/<segment> dirs (> 7d, no live conversation artifact)
        for (Path entry : list(home.resolve("logs").resolve("transcripts"))) {
            if (!Files.isDirectory(entry, NOFOLLOW_LINKS)) continue;
            long[] st = GcFiles.stats(entry);
            scanned[0] += st[0];
            if (auxAgeDays <= 0 || st[1] >= shortCutoff) continue;
            String segment = entry.getFileName().toString();
            String sessionId = decodeTranscriptSegment(segment);
            if (sessionId == null) continue;
            if (sessionId.equals(options.getCurrentSessionId())) continue;
            if (sessionStillExists(conversations, sessionId) || protectedFromCleanup(conversations, sessionId)) continue;
            addCandidate(candidates, candidateBytes, entry, st[0]);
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

        // 10. Cap oversized ~/.kompile/chat_input_history (> 1 MiB -> keep newest 512 KiB of whole lines)
        Path historyFile = home.resolve("chat_input_history");
        if (Files.isRegularFile(historyFile, NOFOLLOW_LINKS)) {
            long histSize = Files.size(historyFile);
            scanned[0] += histSize;
            if (histSize > MAX_CHAT_HISTORY_BYTES) {
                if (dryRun) {
                    reclaimed += histSize - KEEP_CHAT_HISTORY_BYTES;
                    removed++;
                } else {
                    try {
                        long trimmed = ai.kompile.cli.common.metrics.ToolJournalCompactor
                                .trimToNewestWholeLines(historyFile, KEEP_CHAT_HISTORY_BYTES);
                        if (trimmed > 0) {
                            reclaimed += trimmed;
                            removed++;
                        }
                    } catch (IOException failure) {
                        failures.add("chat_input_history: " + failure.getMessage());
                    }
                }
            }
        }

        String note = (dryRun ? "would delete " : "deleted ") + removed + " stale auxiliary entr"
                + (removed == 1 ? "y" : "ies");
        return new GcResult(ID, dryRun, scanned[0], reclaimed, removed, List.of(note), failures);
    }

    private static void collectBackupPruning(Path backupsDir, int keep, long[] scanned,
                                             List<Path> candidates, List<Long> candidateBytes) throws IOException {
        List<Path> entries = new ArrayList<>();
        List<long[]> stats = new ArrayList<>();
        for (Path entry : list(backupsDir)) {
            if (Files.isSymbolicLink(entry)) continue;
            long[] st = GcFiles.stats(entry);
            scanned[0] += st[0];
            entries.add(entry);
            stats.add(st);
        }
        if (keep <= 0 || entries.size() <= keep) return;
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) order.add(i);
        order.sort(Comparator.comparingLong((Integer idx) -> stats.get(idx)[1]).reversed());
        for (int i = keep; i < order.size(); i++) {
            int idx = order.get(i);
            addCandidate(candidates, candidateBytes, entries.get(idx), stats.get(idx)[0]);
        }
    }

    private static void collectLibBackupPruning(Path libBackupsDir, int keepPerArtifact, long[] scanned,
                                                List<Path> candidates, List<Long> candidateBytes) throws IOException {
        java.util.Map<String, List<Path>> byArtifact = new java.util.LinkedHashMap<>();
        java.util.Map<Path, long[]> statMap = new java.util.HashMap<>();
        for (Path entry : list(libBackupsDir)) {
            if (!Files.isRegularFile(entry, NOFOLLOW_LINKS) || Files.isSymbolicLink(entry)) continue;
            String name = entry.getFileName().toString();
            int marker = name.indexOf(".bak-");
            if (marker <= 0) continue;
            long[] st = GcFiles.stats(entry);
            scanned[0] += st[0];
            statMap.put(entry, st);
            byArtifact.computeIfAbsent(name.substring(0, marker), ignored -> new ArrayList<>()).add(entry);
        }
        if (keepPerArtifact <= 0) return;
        for (List<Path> copies : byArtifact.values()) {
            if (copies.size() <= keepPerArtifact) continue;
            copies.sort(Comparator.<Path>comparingLong(p -> statMap.get(p)[1]).reversed()
                    .thenComparing(p -> p.getFileName().toString(), Comparator.reverseOrder()));
            for (int i = keepPerArtifact; i < copies.size(); i++) {
                Path old = copies.get(i);
                addCandidate(candidates, candidateBytes, old, statMap.get(old)[0]);
            }
        }
    }

    private static boolean sessionStillExists(Path conversations, String id) {
        if (Files.exists(conversations.resolve(id + ".txt"), NOFOLLOW_LINKS)
                || Files.exists(conversations.resolve(id + ".context"), NOFOLLOW_LINKS)
                || Files.exists(conversations.resolve(id + ".context.json"), NOFOLLOW_LINKS)
                || Files.exists(conversations.resolve(id), NOFOLLOW_LINKS)
                || Files.exists(conversations.resolve(".trash").resolve(id), NOFOLLOW_LINKS)) {
            return true;
        }
        return false;
    }

    private static String decodeTranscriptSegment(String segment) {
        if (segment == null || segment.isEmpty()) return null;
        if (segment.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            return segment;
        }
        if (segment.startsWith("~") && segment.length() > 1 && (segment.length() - 1) % 2 == 0) {
            try {
                byte[] decoded = java.util.HexFormat.of().parseHex(segment.substring(1));
                return new String(decoded, java.nio.charset.StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return segment;
    }

    private static boolean protectedFromCleanup(Path conversations, String id) {
        try {
            return ChatTranscriptRetention.protectedFromCleanup(conversations.toFile(), id);
        } catch (IOException failure) {
            log.debug("Could not evaluate protection for {}: {}", id, failure.getMessage());
            return true;
        }
    }

    private static void addCandidate(List<Path> candidates, List<Long> bytes, Path path, long size) {
        candidates.add(path);
        bytes.add(size);
    }

    private static List<Path> list(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return List.of();
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.toList();
        }
    }
}
