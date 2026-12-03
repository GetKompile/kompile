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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Verification-run ledger (E10): memoizes successful runs of pure verification
 * scripts so the same file is not syntax-checked again and again by every worker
 * in a wave. In the audited 20-hour orchestration, one gate script was re-invoked
 * 127 extra times and a single syntax-check script ran 3,603 times across 113
 * worker sessions (~19 per worker) on files that had not changed between checks.
 *
 * <p>Only scripts whose manifest opts in ({@code cache_results=true}) are memoized —
 * builds, benchmarks, and anything with side effects must keep really running. A
 * cached answer requires: identical script source, identical args, every file input
 * present in the fingerprint unchanged, and the entry within its TTL. The returned
 * marker makes the reuse visible ({@code [cached]}), never silent.</p>
 *
 * <p>Persisted at {@code <workDir>/.kompile/coordination/verification-ledger.json}.</p>
 */
public final class VerificationLedger {

    /** How long a green answer stays valid: files rarely pass a check for long. */
    public static final int DEFAULT_TTL_SECONDS = 3600;

    /** Maximum entries kept; the oldest are evicted on write. */
    static final int MAX_ENTRIES = 512;

    public record Cached(int exitCode, String output, int priorRuns, String recordedAtIso, long ageSeconds) {
        // lookup() only returns an entry after the exitCode == 0 green-run guard;
        // the MISS sentinel carries -1, so the exit code encodes the verdict.
        public boolean hit() { return exitCode == 0; }
    }

    public static final Cached MISS = new Cached(-1, null, 0, null, 0);

    private static final ObjectMapper JSON = new ObjectMapper();

    private VerificationLedger() {}

    public static Path path(Path workDir) {
        return workDir.resolve(".kompile").resolve("coordination").resolve("verification-ledger.json");
    }

    /**
     * Look up a previous successful run. {@code fileInputs} maps each input file to the
     * fingerprint the run covered (typically size + mtime); a missing or changed file is
     * a miss. Non-zero exit codes are never memoized: only green answers are reusable.
     */
    public static Cached lookup(Path workDir, String scriptName, String scriptContentHash,
                                List<String> args, Map<String, String> fileInputs, int ttlSeconds) {
        if (workDir == null || scriptContentHash == null || scriptContentHash.isBlank()) return MISS;
        String key = key(scriptName, scriptContentHash, args, fileInputs);
        try {
            JsonNode entry = readRoot(workDir).get(key);
            if (entry == null || !entry.isObject()) return MISS;
            int exitCode = entry.path("exitCode").asInt(-1);
            if (exitCode != 0) return MISS; // only green runs are reusable
            String recordedAt = entry.path("recordedAt").asText(null);
            if (recordedAt == null) return MISS;
            long age;
            try {
                age = Instant.now().getEpochSecond() - Instant.parse(recordedAt).getEpochSecond();
            } catch (RuntimeException unparseable) {
                return MISS;
            }
            if (age < 0 || age > ttlSeconds) return MISS;
            JsonNode inputs = entry.path("fileInputs");
            for (Map.Entry<String, String> input : fileInputs.entrySet()) {
                if (!inputs.path(input.getKey()).asText("").equals(input.getValue())) return MISS;
            }
            return new Cached(exitCode, entry.path("output").asText(""),
                    entry.path("runs").asInt(1), recordedAt, age);
        } catch (IOException | RuntimeException ledgerFailure) {
            return MISS; // a broken ledger only costs re-running the check
        }
    }

    /** Record a green run for later reuse. Failures of the store are silent (best effort). */
    public static void record(Path workDir, String scriptName, String scriptContentHash,
                              List<String> args, Map<String, String> fileInputs,
                              int exitCode, String output, int outputCap) {
        if (workDir == null || scriptContentHash == null || scriptContentHash.isBlank() || exitCode != 0) return;
        String key = key(scriptName, scriptContentHash, args, fileInputs);
        try {
            ObjectNode root = readRoot(workDir);
            JsonNode existing = root.get(key);
            int runs = existing != null && existing.isObject() ? existing.path("runs").asInt(0) + 1 : 1;
            ObjectNode entry = root.putObject(key);
            entry.put("script", scriptName == null ? "" : scriptName);
            entry.put("exitCode", exitCode);
            entry.put("output", output == null ? "" : output.substring(0, Math.min(output.length(), outputCap)));
            entry.put("runs", runs);
            entry.put("recordedAt", Instant.now().toString());
            ObjectNode inputs = entry.putObject("fileInputs");
            fileInputs.forEach(inputs::put);
            // Bound the ledger: drop the oldest entries beyond the cap.
            Map<String, JsonNode> ordered = new LinkedHashMap<>();
            root.fields().forEachRemaining(f -> ordered.put(f.getKey(), f.getValue()));
            while (ordered.size() > MAX_ENTRIES) {
                String oldest = ordered.keySet().iterator().next();
                ordered.remove(oldest);
            }
            ObjectNode bounded = JSON.createObjectNode();
            ordered.forEach(bounded::set);
            save(workDir, bounded);
        } catch (IOException | RuntimeException ignored) {
            // The ledger is an optimization; recording is best effort.
        }
    }

    /** The visible marker prepended to a cached answer. */
    public static String marker(Cached cached) {
        return "[cached] identical verification already green " + cached.ageSeconds()
                + "s ago (prior runs: " + cached.priorRuns() + ", recorded " + cached.recordedAtIso() + ")"
                + " — script source, args, and file inputs unchanged. Re-run with no_cache=true to force.";
    }

    /** Content hash of the script source, so an edited script invalidates every entry. */
    public static String hashScriptContent(String content) {
        if (content == null) return "";
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : bytes) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            return String.valueOf(content.hashCode());
        }
    }

    /** The stable cache key over everything that can change the answer. */
    static String key(String scriptName, String scriptContentHash, List<String> args, Map<String, String> fileInputs) {
        StringBuilder sb = new StringBuilder(scriptName == null ? "" : scriptName)
                .append('|').append(scriptContentHash).append('|');
        for (String arg : args == null ? List.<String>of() : args) sb.append(arg).append('\u0001');
        sb.append('|');
        new java.util.TreeMap<>(fileInputs == null ? Map.<String, String>of() : fileInputs)
                .forEach((file, fingerprint) -> sb.append(file).append('=').append(fingerprint).append('\u0002'));
        return hashScriptContent(sb.toString());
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
        Path temp = Files.createTempFile(store.getParent(), "verification-ledger-", ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), root);
            try { Files.move(temp, store, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, store, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
