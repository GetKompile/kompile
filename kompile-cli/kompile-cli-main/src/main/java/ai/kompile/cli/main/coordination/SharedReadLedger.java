/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.coordination;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Shared read-coverage ledger (E9): counts, per file content, how many distinct
 * agent sessions have already read that exact content. Every fresh session re-ingests
 * shared domain context at full price — cross-session provider cache reuse stops at the
 * ~13K harness prefix — and in the audited 20-hour orchestration that redundant ingest
 * was 17.9M tokens of the worker bill (one governing ADR was read by 88 separate
 * sessions). The ledger never blocks a read; it annotates the result with a
 * {@code [shared-read]} line so the reader (and the orchestrator reading its reports)
 * knows the same content is already covered elsewhere and a digest pointer would do.
 *
 * <p>Keyed by (path, content hash) so a changed file is new coverage, never stale.
 * Persisted at {@code <workDir>/.kompile/coordination/read-coverage.json} beside the
 * worker pool and review ledger.</p>
 */
public final class SharedReadLedger {

    /** Entries kept per file path before the oldest content generations are pruned. */
    static final int MAX_GENERATIONS_PER_FILE = 4;

    /** Distinct sessions retained per entry before older ones stop being counted. */
    static final int MAX_SESSIONS_RECORDED = 16;

    private record Entry(String path, String contentHash, int sessions, String lastReadTs,
                         List<String> sessionIds) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    private SharedReadLedger() {}

    public static Path path(Path workDir) {
        return workDir.resolve(".kompile").resolve("coordination").resolve("read-coverage.json");
    }

    /**
     * Record that {@code sessionId} read this file content and report how many OTHER
     * distinct sessions already had. The caller decides how to surface it; this method
     * only maintains coverage truth. Returns {@code -1} when the ledger is unwritable
     * (the annotation is then simply omitted — coverage tracking must never fail a read).
     */
    public static synchronized int record(Path workDir, String sessionId, Path file, String contentHash) {
        if (workDir == null || file == null || contentHash == null || contentHash.isBlank()) return -1;
        String rel = relative(workDir, file);
        if (rel == null) return -1;
        String session = sessionId == null ? "anonymous" : sessionId;
        try {
            ObjectNode root = readRoot(workDir);
            JsonNode fileNode = root.get(rel);
            int others = 0;
            List<Entry> generations = new ArrayList<>();
            if (fileNode != null && fileNode.isArray()) {
                fileNode.forEach(gen -> {
                    Entry entry = new Entry(rel,
                            gen.path("contentHash").asText(""),
                            gen.path("sessions").asInt(0),
                            gen.path("lastReadTs").asText(null),
                            sessionsOf(gen));
                    if (!entry.contentHash().isBlank()) generations.add(entry);
                });
            }
            Entry match = null;
            for (Entry entry : generations) {
                if (entry.contentHash().equals(contentHash)) { match = entry; break; }
            }
            if (match == null) {
                match = new Entry(rel, contentHash, 0, null, new ArrayList<>());
                generations.add(match);
            }
            boolean alreadyCovered = match.sessionIds().contains(session);
            if (!alreadyCovered) {
                others = match.sessions();
                List<String> ids = new ArrayList<>(match.sessionIds());
                if (ids.size() < MAX_SESSIONS_RECORDED) ids.add(session);
                else ids.set(ids.size() - 1, session);
                generations.set(generations.indexOf(match), new Entry(rel, contentHash,
                        match.sessions() + 1, Instant.now().toString(), ids));
                // Keep only the newest generations per file.
                while (generations.size() > MAX_GENERATIONS_PER_FILE) generations.remove(0);
                root.set(rel, JSON.valueToTree(generations));
                save(workDir, root);
                return others;
            }
            return match.sessions() > 0 ? match.sessions() - 1 : 0;
        } catch (IOException | RuntimeException ledgerFailure) {
            // Coverage tracking is advisory; a broken ledger must never fail a read.
            return -1;
        }
    }

    /** The annotation line prepended when other sessions already covered this content. */
    public static String annotation(int otherSessions, Path file) {
        return "[shared-read] this exact content was already read by " + otherSessions
                + " other worker session(s) (" + file.getFileName()
                + "). Cross-session re-ingest is full-price token cost — prefer a digest "
                + "pointer or resume the session that already holds it.";
    }

    /** True when the annotation is worth showing (more than one prior session). */
    public static boolean worthAnnotation(int otherSessions) {
        return otherSessions >= 1;
    }

    private static List<String> sessionsOf(JsonNode generation) {
        List<String> ids = new ArrayList<>();
        if (generation.path("sessionIds").isArray()) {
            generation.path("sessionIds").forEach(id -> { if (id.isTextual()) ids.add(id.asText()); });
        }
        return ids;
    }

    private static String relative(Path workDir, Path file) {
        try {
            String rel = workDir.toAbsolutePath().relativize(file.toAbsolutePath()).toString();
            // relativize between two absolute paths on Linux never throws — it silently
            // walks up with "..", so the escape must be detected from the result itself.
            if (rel.isEmpty() || rel.startsWith("..")) return null;
            return rel;
        } catch (RuntimeException outsideWorkDir) {
            return null;
        }
    }

    private static ObjectNode readRoot(Path workDir) throws IOException {
        Path store = path(workDir);
        if (Files.isRegularFile(store)) {
            JsonNode existing = JSON.readTree(store.toFile());
            if (existing != null && existing.isObject()) return (ObjectNode) existing;
        }
        return JSON.createObjectNode();
    }

    private static void save(Path workDir, ObjectNode root) throws IOException {
        Path store = path(workDir);
        Files.createDirectories(store.getParent());
        Path temp = Files.createTempFile(store.getParent(), "read-coverage-", ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), root);
            try { Files.move(temp, store, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, store, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
