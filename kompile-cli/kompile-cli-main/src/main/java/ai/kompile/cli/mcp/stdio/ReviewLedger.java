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

package ai.kompile.cli.mcp.stdio;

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
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Review ledger (E4): per-scope review round counting with a change gate, so a
 * review recursion loop (review → fix → review → fix → round 3 over unchanged
 * files) is capped deterministically instead of by orchestrator discipline.
 *
 * <p>Persisted at {@code <workDir>/.kompile/coordination/review-ledger.json}. The
 * scope key is derived from the dispatch's task-id cluster prefix (E4.2 fallback —
 * worker prompts carry no {@code Scope:} line, and the persisted edit-lock store is
 * transient). A re-review of unchanged files is definitionally worthless: round
 * {@code >= 2} on a fileset whose hash has not changed since the last review is
 * denied. A verify-after-fix re-review is exactly round 2 and passes.</p>
 */
public final class ReviewLedger {

    /** Reviews allowed per scope before the unchanged-file gate starts refusing. */
    public static final int FREE_ROUNDS = 2;

    public record GateDecision(boolean allowed, String reason) {
        public static GateDecision allow() { return new GateDecision(true, null); }
        public static GateDecision deny(String reason) { return new GateDecision(false, reason); }
    }

    private record ScopeEntry(int round, String lastReviewTs, List<String> files, String filesHash) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    private ReviewLedger() {}

    public static Path path(Path workDir) {
        return workDir.resolve(".kompile").resolve("coordination").resolve("review-ledger.json");
    }

    /**
     * Gate a review-shaped ({@code review=true}) or rework-shaped ({@code fx=true})
     * dispatch. Increment and record on allow; deny with the cap message when the
     * scope's files are unchanged since the last review.
     */
    public static GateDecision gate(Path workDir, String scopeKey, boolean review, List<String> files) {
        if (scopeKey == null || scopeKey.isBlank()) return GateDecision.allow();
        try {
            ObjectNode root = readRoot(workDir);
            String hash = hashOf(files);
            JsonNode node = root.get(scopeKey);
            int round = node == null ? 0 : node.path("round").asInt(0);
            String lastTs = node == null ? null : node.path("lastReviewTs").asText(null);
            String lastHash = node == null ? null : node.path("filesHash").asText(null);
            List<String> lastFiles = node == null ? List.of() : readFiles(node);
            List<String> currentFiles = files == null ? List.of() : files;
            // E4.3: changed = the fileset differs, or any file in it was written after the
            // last review. Same fileset re-written on disk reopens the cap; nothing in
            // flight falls back to the recorded fileset's mtimes.
            List<String> compareFiles = currentFiles.isEmpty() ? lastFiles : currentFiles;
            boolean unchanged;
            if (compareFiles.isEmpty()) {
                unchanged = false;
            } else if (lastTs == null) {
                unchanged = false;
            } else if (!currentFiles.isEmpty() && hash != null && !hash.isEmpty()
                    && !hash.equals(lastHash)) {
                unchanged = false;
            } else {
                unchanged = !noneModifiedSince(compareFiles, lastTs) ? false : true;
            }

            if (round >= FREE_ROUNDS && unchanged) {
                return GateDecision.deny("REVIEW CAP (" + FREE_ROUNDS + ") reached for " + scopeKey
                        + "; files unchanged since " + lastTs
                        + ". Route findings to the fix backlog or dispatch a build/test checkpoint.");
            }
            ObjectNode entry;
            JsonNode existing = root.get(scopeKey);
            if (existing != null && existing.isObject()) {
                entry = (ObjectNode) existing;
            } else {
                entry = root.putObject(scopeKey);
            }
            entry.put("round", round + 1);
            entry.put("lastReviewTs", Instant.now().toString());
            entry.put("filesHash", hash == null ? "" : hash);
            entry.set("files", JSON.valueToTree(new TreeSet<>(files == null ? List.of() : files)));
            if (review) {
                Set<String> sessions = new LinkedHashSet<>();
                if (node != null && node.path("reviewSessions").isArray()) {
                    node.path("reviewSessions").forEach(s -> {
                        if (s.isTextual()) sessions.add(s.asText());
                    });
                }
                entry.set("reviewSessions", JSON.valueToTree(new ArrayList<>(sessions)));
            }
            save(workDir, root);
            return GateDecision.allow();
        } catch (IOException | RuntimeException ledgerFailure) {
            // A broken ledger must not wedge dispatch; degrade to allowed.
            System.err.println("[review-ledger] gate failed: " + ledgerFailure.getMessage());
            return GateDecision.allow();
        }
    }

    /** Mark that a scope's files changed (a fix wave landed) so the next re-review is allowed. */
    public static void recordChange(Path workDir, String scopeKey, List<String> files) {
        if (scopeKey == null || scopeKey.isBlank()) return;
        try {
            ObjectNode root = readRoot(workDir);
            JsonNode existing = root.get(scopeKey);
            ObjectNode entry = existing != null && existing.isObject()
                    ? (ObjectNode) existing : root.putObject(scopeKey);
            entry.put("filesHash", String.valueOf(hashOf(files)));
            entry.set("files", JSON.valueToTree(new TreeSet<>(files == null ? List.of() : files)));
            save(workDir, root);
        } catch (IOException | RuntimeException ignored) {
            // Best-effort; the gate still allows when the hash cannot be recorded.
        }
    }

    /** True when no file in the list was last modified after {@code sinceIso}. */
    private static boolean noneModifiedSince(List<String> files, String sinceIso) {
        Instant since;
        try {
            since = Instant.parse(sinceIso);
        } catch (RuntimeException unparseable) {
            return false; // Unparsable timestamp: assume changed.
        }
        for (String file : files) {
            try {
                if (Files.getLastModifiedTime(Path.of(file.trim())).toInstant().isAfter(since)) {
                    return false;
                }
            } catch (java.nio.file.NoSuchFileException gone) {
                // A file that does not exist cannot have been written after the review;
                // scope entries may also be labels rather than on-disk paths.
            } catch (IOException | RuntimeException unreadable) {
                return false; // Unreadable file: assume it changed.
            }
        }
        return true;
    }

    private static List<String> readFiles(JsonNode node) {
        List<String> files = new ArrayList<>();
        if (node.path("files").isArray()) {
            node.path("files").forEach(f -> { if (f.isTextual()) files.add(f.asText()); });
        }
        return files;
    }

    private static String hashOf(List<String> files) {
        if (files == null || files.isEmpty()) return null;
        // Stable, collision-adequate for gating: sorted joined list fingerprint.
        StringBuilder sb = new StringBuilder();
        for (String file : new TreeSet<>(files)) sb.append(file.trim()).append('\n');
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : bytes) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            return String.valueOf(sb.toString().hashCode());
        }
    }

    private static ObjectNode readRoot(Path workDir) throws IOException {
        Path file = path(workDir);
        if (Files.isRegularFile(file)) {
            JsonNode existing = JSON.readTree(file.toFile());
            if (existing != null && existing.isObject()) return (ObjectNode) existing;
        }
        return JSON.createObjectNode();
    }

    private static void save(Path workDir, ObjectNode root) throws IOException {
        Path file = path(workDir);
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), "review-ledger-", ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), root);
            try { Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
