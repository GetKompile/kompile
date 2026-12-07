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
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Permanently deletes archived sessions older than the grace period, and cleans up orphaned
 * per-session sidecars, transcript logs, empty {@code .trash/<id>} parents, stale
 * {@code .retired/<id>} tombstones, aged {@code restored:true} archive records, and
 * {@code index.properties} entries for purged sessions. Not reversible, so it only runs when named.
 */
public final class TrashPurgeGcTarget implements GcTarget {

    public static final String ID = "trash";

    /** Sidecar suffixes not moved by legacy retention lists, cleaned when a session is purged. */
    static final List<String> EXTRA_SIDECAR_SUFFIXES = List.of(
            ".ledger.jsonl", ".subagent.json", ".subagent-total.json", ".progress.jsonl",
            ".chat-config.json", ".chat-ui-config.json", ".model-ladder.json",
            ".web-permissions.json", ".workflow", ".bounded-loops.json",
            ".loops.json", ".broadcast-loops.json", ".reminders.json",
            ".policies.json", ".policy-enforce.json");

    @Override public String id() { return ID; }

    @Override public String description() { return "Compress archived chats in .trash/ (deletion requires --delete-conversations)"; }

    @Override public boolean reversible() { return false; }

    @Override public boolean defaultSelected() { return false; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        Path conversations = options.conversationsDirectory().toAbsolutePath().normalize();
        Duration grace = Duration.ofDays(options.getTrashGraceDays());
        long scanned = GcFiles.size(conversations.resolve(".trash"));
        List<String> notes = new ArrayList<>();
        long reclaimed = 0L;
        int items = 0;
        List<String> failures = new ArrayList<>();

        if (options.isAllowConversationDeletion()) {
            reclaimed = ChatTranscriptRetention.purgeTrash(conversations.toFile(), grace, dryRun);
            notes.add((dryRun ? "would purge " : "purged ") + "archives retired more than "
                    + options.getTrashGraceDays() + " day(s) ago; pinned sessions are kept");
        } else {
            ChatTranscriptRetention.PackResult packed =
                    ChatTranscriptRetention.packTrash(conversations.toFile(), dryRun);
            reclaimed = packed.reclaimedBytes();
            items = packed.packed();
            failures.addAll(packed.failures());
            if (dryRun) {
                if (packed.originalBytes() > 0) {
                    notes.add(GcReport.formatBytes(packed.originalBytes())
                            + " of unpacked trash archive(s) would be gzip-packed");
                }
            } else if (packed.packed() > 0) {
                notes.add("packed " + packed.packed() + " archive(s): "
                        + GcReport.formatBytes(packed.originalBytes())
                        + " -> " + GcReport.formatBytes(packed.packedBytes()));
            }
            notes.add("conversation archives kept (lossless compression only); pass --delete-conversations "
                    + "to permanently delete archives past " + options.getTrashGraceDays() + " day(s)");
        }

        long extraReclaimed = cleanupPurgeDebris(options.getKompileHome().toAbsolutePath().normalize(),
                conversations, grace, dryRun, notes);
        return new GcResult(ID, dryRun, scanned, reclaimed + extraReclaimed, items, notes, failures);
    }

    private static long cleanupPurgeDebris(Path kompileHome, Path conversations, Duration grace,
                                           boolean dryRun, List<String> notes) throws IOException {
        long extraBytes = 0;
        long cutoff = Instant.now().minus(grace).toEpochMilli();
        Path trash = conversations.resolve(".trash");
        int restoredCleaned = 0;

        // 1. Clean aged "restored": true archive manifests and empty .trash/<id>/ parent directories.
        if (Files.isDirectory(trash, NOFOLLOW_LINKS)) {
            List<Path> sessionDirs;
            try (Stream<Path> entries = Files.list(trash)) { sessionDirs = entries.toList(); }
            for (Path sessionDir : sessionDirs) {
                if (!Files.isDirectory(sessionDir, NOFOLLOW_LINKS)) continue;
                List<Path> archiveDirs;
                try (Stream<Path> entries = Files.list(sessionDir)) { archiveDirs = entries.toList(); }
                for (Path archiveDir : archiveDirs) {
                    if (!Files.isDirectory(archiveDir, NOFOLLOW_LINKS)) continue;
                    Path manifestPath = archiveDir.resolve("manifest.json");
                    if (!Files.isRegularFile(manifestPath, NOFOLLOW_LINKS)) continue;
                    try {
                        JsonNode manifest = JsonUtils.standardMapper().readTree(manifestPath.toFile());
                        if (manifest != null && manifest.path("restored").asBoolean(false)
                                && manifest.path("retiredAt").asLong(Long.MAX_VALUE) < cutoff) {
                            long bytes = GcFiles.size(archiveDir);
                            if (!dryRun) GcFiles.delete(archiveDir);
                            extraBytes += bytes;
                            restoredCleaned++;
                        }
                    } catch (IOException ignored) { /* leave unreadable manifest untouched */ }
                }
                if (!dryRun) {
                    try (Stream<Path> remaining = Files.list(sessionDir)) {
                        if (remaining.findAny().isEmpty()) Files.deleteIfExists(sessionDir);
                    } catch (IOException ignored) { /* best effort */ }
                }
            }
        }

        // 2. For finalized purged sessions, remove orphaned sidecars, transcript logs, stale tombstones,
        // and prune conversations/index.properties.
        Set<String> purgedIds = collectPurgedIds(conversations);
        int sidecarsRemoved = 0;
        int transcriptLogsRemoved = 0;
        for (String id : purgedIds) {
            if (Files.exists(conversations.resolve(id + ".txt"), NOFOLLOW_LINKS)
                    || Files.exists(conversations.resolve(id + ".pinned"), NOFOLLOW_LINKS)) {
                continue;
            }
            for (String suffix : EXTRA_SIDECAR_SUFFIXES) {
                Path sidecar = conversations.resolve(id + suffix);
                if (Files.exists(sidecar, NOFOLLOW_LINKS) && !Files.isSymbolicLink(sidecar)) {
                    long bytes = GcFiles.size(sidecar);
                    if (!dryRun) GcFiles.delete(sidecar);
                    extraBytes += bytes;
                    sidecarsRemoved++;
                }
            }
            Path transcriptLogDir = kompileHome.resolve("logs").resolve("transcripts")
                    .resolve(transcriptSegment(id));
            if (Files.isDirectory(transcriptLogDir, NOFOLLOW_LINKS)) {
                long bytes = GcFiles.size(transcriptLogDir);
                if (!dryRun) GcFiles.delete(transcriptLogDir);
                extraBytes += bytes;
                transcriptLogsRemoved++;
            }
            if (!dryRun) {
                Path tombstone = conversations.resolve(".retired").resolve(id);
                if (Files.isRegularFile(tombstone, NOFOLLOW_LINKS)
                        && !Files.exists(trash.resolve(id), NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(tombstone);
                }
            }
        }

        if (!dryRun && !purgedIds.isEmpty()) {
            pruneIndexProperties(conversations.resolve("index.properties"), purgedIds);
        }
        if (sidecarsRemoved > 0 || transcriptLogsRemoved > 0 || restoredCleaned > 0) {
            String verb = dryRun ? "would clean " : "cleaned ";
            notes.add(verb + sidecarsRemoved + " orphaned sidecar(s), "
                    + transcriptLogsRemoved + " transcript log dir(s), "
                    + restoredCleaned + " aged restored archive(s)");
        }
        return extraBytes;
    }

    private static Set<String> collectPurgedIds(Path conversations) throws IOException {
        Set<String> ids = new HashSet<>();
        Path purgedDir = conversations.resolve(".purged");
        if (!Files.isDirectory(purgedDir, NOFOLLOW_LINKS)) return ids;
        try (Stream<Path> entries = Files.list(purgedDir)) {
            for (Path marker : entries.filter(p -> Files.isRegularFile(p, NOFOLLOW_LINKS)).toList()) {
                String id = marker.getFileName().toString();
                if (id.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*") && !id.contains("..")) ids.add(id);
            }
        }
        return ids;
    }

    private static String transcriptSegment(String id) {
        return id.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                ? id.toLowerCase(Locale.ROOT)
                : "~" + HexFormat.of().formatHex(id.getBytes(StandardCharsets.UTF_8));
    }

    private static void pruneIndexProperties(Path indexFile, Set<String> purgedIds) {
        if (!Files.isRegularFile(indexFile, NOFOLLOW_LINKS)) return;
        try {
            Properties props = new Properties();
            try (Reader r = Files.newBufferedReader(indexFile, StandardCharsets.UTF_8)) {
                props.load(r);
            }
            boolean changed = false;
            for (String key : new ArrayList<>(props.stringPropertyNames())) {
                int dot = key.lastIndexOf('.');
                if (dot > 0 && purgedIds.contains(key.substring(0, dot))) {
                    props.remove(key);
                    changed = true;
                }
            }
            if (!changed) return;
            Path temp = Files.createTempFile(indexFile.getParent(), ".index-", ".tmp");
            try {
                try (Writer w = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
                    props.store(w, "Kompile chat conversation index");
                }
                try { Files.move(temp, indexFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp, indexFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException ignored) {
            // Best-effort index maintenance.
        }
    }
}
