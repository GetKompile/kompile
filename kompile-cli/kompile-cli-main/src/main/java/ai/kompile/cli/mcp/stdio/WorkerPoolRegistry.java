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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Worker pool registry (E3): keyed by the dispatcher's task id (a {@code task}
 * description or a {@code multi_task} subtask {@code name}), records the child
 * session a task ran on so a follow-up dispatch can be routed to a cheap
 * {@code subagent_resume} instead of a brand-new session.
 *
 * <p>Persisted at {@code <workDir>/.kompile/coordination/worker-pool.json}.
 * The server knows {@code lastCtxTok} exactly — it is the child's last request
 * context size from its usage telemetry — so the dispatch gate's 120K break-even
 * (pooled resume wins for follow-ups of a few turns on lean sessions) is measured,
 * not guessed.</p>
 */
public final class WorkerPoolRegistry {

    public static final long RESUME_CTX_LIMIT = 120_000L;

    public record Entry(String sessionId, String agentName, long lastCtxTok,
                        String status, String lastSeen) {
        public static final String STATUS_IDLE = "idle";
        public static final String STATUS_RUNNING = "running";
        public static final String STATUS_EXITED = "exited";
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private WorkerPoolRegistry() {}

    public static Path path(Path workDir) {
        return workDir.resolve(".kompile").resolve("coordination").resolve("worker-pool.json");
    }

    public static Map<String, Entry> load(Path workDir) {
        Map<String, Entry> pool = new LinkedHashMap<>();
        Path file = path(workDir);
        if (!Files.isRegularFile(file)) return pool;
        try {
            JsonNode root = JSON.readTree(file.toFile());
            if (root == null || !root.isObject()) return pool;
            root.properties().forEach(e -> {
                JsonNode node = e.getValue();
                if (!node.isObject()) return;
                pool.put(e.getKey(), new Entry(
                        text(node, "sessionId"),
                        text(node, "agentName"),
                        node.path("lastCtxTok").asLong(0),
                        text(node, "status"),
                        text(node, "lastSeen")));
            });
        } catch (IOException | RuntimeException unreadable) {
            // An unreadable pool must never block dispatch; it degrades to no pool.
        }
        return pool;
    }

    public static Entry get(Path workDir, String taskKey) {
        if (taskKey == null || taskKey.isBlank()) return null;
        return load(workDir).get(taskKey);
    }

    public static void put(Path workDir, String taskKey, Entry entry) {
        if (taskKey == null || taskKey.isBlank() || entry == null) return;
        try {
            ObjectNode root = readRoot(workDir);
            JsonNode existing = root.get(taskKey);
            ObjectNode node = existing != null && existing.isObject()
                    ? (ObjectNode) existing : root.putObject(taskKey);
            if (entry.sessionId() != null) node.put("sessionId", entry.sessionId());
            if (entry.agentName() != null) node.put("agentName", entry.agentName());
            node.put("lastCtxTok", entry.lastCtxTok());
            node.put("status", entry.status() == null ? Entry.STATUS_EXITED : entry.status());
            node.put("lastSeen", entry.lastSeen() == null ? Instant.now().toString() : entry.lastSeen());
            save(workDir, root);
        } catch (IOException | RuntimeException persistenceFailure) {
            // The pool is an optimization; a failed write only costs the next resume hint.
            System.err.println("[worker-pool] update failed: " + persistenceFailure.getMessage());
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
        Path temp = Files.createTempFile(file.getParent(), "worker-pool-", ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), root);
            try { Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    /** The last request-context size from a usage snapshot JSON string, 0 when unknown. */
    public static long lastCtxFromUsageJson(String usageJson) {
        if (usageJson == null || usageJson.isBlank()) return 0;
        return numberField(usageJson, "context_tokens") != null
                ? numberField(usageJson, "context_tokens")
                : orZero(numberField(usageJson, "cache_read_tokens"));
    }

    private static Long numberField(String json, String field) {
        int key = json.indexOf("\"" + field + "\"");
        if (key < 0) return null;
        int colon = json.indexOf(':', key + field.length() + 2);
        if (colon < 0) return null;
        int i = colon + 1;
        while (i < json.length() && !Character.isDigit(json.charAt(i))) i++;
        int start = i;
        while (i < json.length() && Character.isDigit(json.charAt(i))) i++;
        if (start == i) return null;
        try { return Long.parseLong(json.substring(start, i)); }
        catch (NumberFormatException unparseable) { return null; }
    }

    private static long orZero(Long value) {
        return value == null ? 0 : value;
    }
}
