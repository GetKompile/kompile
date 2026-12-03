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

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.KompileHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The per-session total subagent budget: every subagent a parent session launches, on any
 * lane, charges its billed-equivalent usage to one shared tally. When the tally reaches the
 * harness limit ({@code defaultSessionTokenBudget}), running children wind down exactly as
 * at their own budget and admission refuses new dispatches.
 *
 * <p>A real session key persists its tally beside the session's conversation files, so a
 * restarted chat (or a redeploy) cannot reset what the session already spent. Launches
 * without a session id share one in-memory tally for the life of this JVM — an empty key
 * must never become a durable, process-spanning total.</p>
 */
public final class SubagentSessionTally {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, SubagentSessionTally> TALLIES = new ConcurrentHashMap<>();

    private final String sessionKey;
    private final Path file;
    private long limit;
    private double billed;

    private SubagentSessionTally(String sessionKey, Path file, long limit, double billed) {
        this.sessionKey = sessionKey;
        this.file = file;
        this.limit = limit;
        this.billed = billed;
    }

    /**
     * The tally for {@code sessionKey} under the current harness limit, or {@code null} when
     * the user disabled the session total ({@code limit <= 0}). The limit is re-read on every
     * admission, so raising it in the settings takes effect for the next dispatch.
     */
    public static SubagentSessionTally forSession(String sessionKey, long limit) {
        if (limit <= 0) return null;
        String key = sessionKey == null ? "" : sessionKey.strip();
        SubagentSessionTally tally = TALLIES.computeIfAbsent(key, k -> {
            Path file = k.isEmpty() ? null : fileFor(k);
            return new SubagentSessionTally(k, file, limit, load(file));
        });
        tally.setLimit(limit);
        return tally;
    }

    /**
     * Read-only view for reports: the billed total a session's subagents have spent (live
     * when this JVM holds the tally, else as persisted), without creating or registering a
     * tally. 0 when nothing was spent or the key is empty.
     */
    public static double billedFor(String sessionKey) {
        String key = sessionKey == null ? "" : sessionKey.strip();
        if (key.isEmpty()) return 0;
        SubagentSessionTally live = TALLIES.get(key);
        return live != null ? live.billed() : load(fileFor(key));
    }

    static Path fileFor(String sessionKey) {
        String safe = sessionKey.replaceAll("[^A-Za-z0-9_.-]", "_");
        return KompileHome.homeDirectory().toPath().resolve("conversations")
                .resolve(safe + ".subagent-total.json");
    }

    /** Test seam: forget every in-memory tally (persisted totals stay on disk). */
    static void resetForTests() {
        TALLIES.clear();
    }

    private static double load(Path file) {
        if (file == null || Files.notExists(file)) return 0;
        try {
            JsonNode node = JSON.readTree(file.toFile());
            double billed = node == null ? 0 : node.path("billed").asDouble(0);
            return billed > 0 ? billed : 0;
        } catch (IOException | RuntimeException unreadable) {
            System.err.println("Warning: session subagent total unreadable (" + file + "): "
                    + unreadable.getMessage());
            return 0;
        }
    }

    private synchronized void setLimit(long limit) {
        this.limit = limit;
    }

    /** Charge one settled usage delta (billed-equivalent tokens) to the session. */
    public synchronized void add(double delta) {
        if (!(delta > 0)) return;
        billed += delta;
        // Written under the lock so concurrent children can never land an older total last.
        persist(billed);
    }

    public synchronized double billed() { return billed; }

    public synchronized long limit() { return limit; }

    public String sessionKey() { return sessionKey; }

    /** Fraction of the session total consumed (0 when nothing was spent). */
    public synchronized double fraction() {
        return limit <= 0 ? 0 : billed / limit;
    }

    public synchronized boolean exhausted() {
        return limit > 0 && billed >= limit;
    }

    private void persist(double snapshot) {
        if (file == null) return;
        try {
            Files.createDirectories(file.getParent());
            ObjectNode node = JSON.createObjectNode();
            node.put("sessionKey", sessionKey);
            node.put("billed", snapshot);
            Path temp = Files.createTempFile(file.getParent(), "subagent-total-", ".tmp");
            try {
                JSON.writeValue(temp.toFile(), node);
                try {
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException unwritable) {
            // Accounting stays correct in memory; only cross-restart persistence is lost.
            System.err.println("Warning: session subagent total not saved (" + file + "): "
                    + unwritable.getMessage());
        }
    }
}
