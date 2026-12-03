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

package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.KompileHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Harness-level subagent policy beyond admission: the per-session token budget and
 * context ceiling defaults (E1) and the worker crash auto-resume switch (E2).
 *
 * <p>Reads its keys from the same user-wide file admission reads,
 * {@code ~/.kompile/config/subagent-config.json}; every key is optional and falls
 * back to a measured default. Unknown keys are tolerated so the settings UI can
 * keep storing what it already does.</p>
 *
 * <ul>
 *   <li>{@code defaultTokenBudget} — cumulative billed-equivalent token ceiling per
 *       subagent session (default 30M; the median worker never reaches it, the
 *       &gt;1000-turn tail does)</li>
 *   <li>{@code defaultContextCeilingTok} — max request-context size before a forced
 *       checkpoint. 0 (the default) is the child model's own context window, resolved per
 *       model when the subagent starts; a configured value is clamped to that window.</li>
 *   <li>{@code defaultWallClockMinutes} — active runtime limit per subagent: minutes spent
 *       inside model turns (tool execution and idle waiting do not count), carried across
 *       resumes; at the limit the subagent winds down like at its token budget (0 disables;
 *       default 30). The key keeps its historical name so existing files stay valid.</li>
 *   <li>{@code defaultSessionTokenBudget} — total billed-equivalent tokens all subagents of
 *       one parent session may spend; at the total, running subagents wind down and new
 *       dispatches are refused (0 disables; default 100M)</li>
 *   <li>{@code defaultCostBudgetUsd} — dollar ceiling per subagent session, priced request by
 *       request from the model price catalog; a route the catalog does not price cannot be
 *       enforced (0 disables; default 0)</li>
 *   <li>{@code workerAutoResume} — resume a native worker that died without posting
 *       its report (default true)</li>
 *   <li>{@code workerResumeGraceSeconds} — delay before the auto-resume fires</li>
 * </ul>
 */
public record SubagentHarnessConfig(long defaultTokenBudget, long defaultContextCeilingTok,
                                    long defaultWallClockMinutes,
                                    boolean workerAutoResume, int workerResumeGraceSeconds,
                                    long defaultSessionTokenBudget, double defaultCostBudgetUsd) {

    /** Calibrated so the median worker is untouched and the >1000-turn tail is caught. */
    public static final long DEFAULT_TOKEN_BUDGET = 30_000_000L;
    /** 0 = the child model's own context window (a fixed ceiling cuts off larger-window models). */
    public static final long DEFAULT_CONTEXT_CEILING_TOK = 0L;
    /** Active model minutes per subagent; 0 disables the runtime limit. */
    public static final long DEFAULT_WALL_CLOCK_MINUTES = 30L;
    public static final boolean DEFAULT_WORKER_AUTO_RESUME = true;
    public static final int DEFAULT_WORKER_RESUME_GRACE_SECONDS = 30;
    /** One parent session's total across all of its subagents; 0 disables the session total. */
    public static final long DEFAULT_SESSION_TOKEN_BUDGET = 100_000_000L;
    /** One subagent session's dollar ceiling; 0 disables the cost limit. */
    public static final double DEFAULT_COST_BUDGET_USD = 0.0;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The shape before the dollar ceiling existed: the cost limit stays off. */
    public SubagentHarnessConfig(long defaultTokenBudget, long defaultContextCeilingTok,
                                 long defaultWallClockMinutes, boolean workerAutoResume,
                                 int workerResumeGraceSeconds, long defaultSessionTokenBudget) {
        this(defaultTokenBudget, defaultContextCeilingTok, defaultWallClockMinutes, workerAutoResume,
                workerResumeGraceSeconds, defaultSessionTokenBudget, DEFAULT_COST_BUDGET_USD);
    }

    public static SubagentHarnessConfig defaults() {
        return new SubagentHarnessConfig(DEFAULT_TOKEN_BUDGET, DEFAULT_CONTEXT_CEILING_TOK,
                DEFAULT_WALL_CLOCK_MINUTES, DEFAULT_WORKER_AUTO_RESUME,
                DEFAULT_WORKER_RESUME_GRACE_SECONDS, DEFAULT_SESSION_TOKEN_BUDGET, DEFAULT_COST_BUDGET_USD);
    }

    public SubagentHarnessConfig withTokenBudget(long tokens) {
        return new SubagentHarnessConfig(tokens, defaultContextCeilingTok, defaultWallClockMinutes,
                workerAutoResume, workerResumeGraceSeconds, defaultSessionTokenBudget, defaultCostBudgetUsd);
    }

    public SubagentHarnessConfig withContextCeiling(long tokens) {
        return new SubagentHarnessConfig(defaultTokenBudget, tokens, defaultWallClockMinutes,
                workerAutoResume, workerResumeGraceSeconds, defaultSessionTokenBudget, defaultCostBudgetUsd);
    }

    public SubagentHarnessConfig withActiveMinutes(long minutes) {
        return new SubagentHarnessConfig(defaultTokenBudget, defaultContextCeilingTok, minutes,
                workerAutoResume, workerResumeGraceSeconds, defaultSessionTokenBudget, defaultCostBudgetUsd);
    }

    public SubagentHarnessConfig withAutoResume(boolean enabled) {
        return new SubagentHarnessConfig(defaultTokenBudget, defaultContextCeilingTok, defaultWallClockMinutes,
                enabled, workerResumeGraceSeconds, defaultSessionTokenBudget, defaultCostBudgetUsd);
    }

    public SubagentHarnessConfig withResumeGrace(int seconds) {
        return new SubagentHarnessConfig(defaultTokenBudget, defaultContextCeilingTok, defaultWallClockMinutes,
                workerAutoResume, seconds, defaultSessionTokenBudget, defaultCostBudgetUsd);
    }

    public SubagentHarnessConfig withSessionTokenBudget(long tokens) {
        return new SubagentHarnessConfig(defaultTokenBudget, defaultContextCeilingTok, defaultWallClockMinutes,
                workerAutoResume, workerResumeGraceSeconds, tokens, defaultCostBudgetUsd);
    }

    /** The dollar ceiling per subagent session; 0 disables it. */
    public SubagentHarnessConfig withCostBudgetUsd(double usd) {
        return new SubagentHarnessConfig(defaultTokenBudget, defaultContextCeilingTok, defaultWallClockMinutes,
                workerAutoResume, workerResumeGraceSeconds, defaultSessionTokenBudget, usd);
    }

    public static Path path() {
        return KompileHome.homeDirectory().toPath().resolve("config/subagent-config.json");
    }

    public static SubagentHarnessConfig load() {
        return load(path());
    }

    public static SubagentHarnessConfig load(Path path) {
        if (path == null || Files.notExists(path)) return defaults();
        try {
            JsonNode root = JSON.readTree(path.toFile());
            if (root == null || !root.isObject()) return defaults();
            long tokenBudget = longValue(root, "defaultTokenBudget", DEFAULT_TOKEN_BUDGET);
            long contextCeiling = longValue(root, "defaultContextCeilingTok", DEFAULT_CONTEXT_CEILING_TOK);
            long wallClockMinutes = longValue(root, "defaultWallClockMinutes", DEFAULT_WALL_CLOCK_MINUTES);
            boolean autoResume = root.has("workerAutoResume") && root.get("workerAutoResume").isBoolean()
                    ? root.get("workerAutoResume").booleanValue() : DEFAULT_WORKER_AUTO_RESUME;
            int grace = (int) longValue(root, "workerResumeGraceSeconds", DEFAULT_WORKER_RESUME_GRACE_SECONDS);
            long sessionBudget = longValue(root, "defaultSessionTokenBudget", DEFAULT_SESSION_TOKEN_BUDGET);
            double costBudget = doubleValue(root, "defaultCostBudgetUsd", DEFAULT_COST_BUDGET_USD);
            return new SubagentHarnessConfig(tokenBudget, contextCeiling, Math.max(0, wallClockMinutes),
                    autoResume, Math.max(0, grace), sessionBudget, costBudget);
        } catch (IOException | RuntimeException unreadable) {
            // A broken harness config must not break dispatch; fall back to defaults.
            return defaults();
        }
    }

    private static long longValue(JsonNode root, String field, long fallback) {
        JsonNode value = root.get(field);
        if (value == null || !value.canConvertToLong() || value.longValue() < 0) return fallback;
        return value.longValue();
    }

    /** A finite, non-negative dollar amount; anything else falls back. */
    private static double doubleValue(JsonNode root, String field, double fallback) {
        JsonNode value = root.get(field);
        if (value == null || !value.isNumber()) return fallback;
        double parsed = value.doubleValue();
        return Double.isFinite(parsed) && parsed >= 0 ? parsed : fallback;
    }

    public void save(Path path) throws IOException {
        Path target = path.toAbsolutePath();
        Files.createDirectories(target.getParent());
        // Preserve keys this record does not model (the SubagentConfig policy keys and any
        // settings-UI extras) — a harness rewrite must never silently drop them, the same
        // contract SubagentConfig.save upholds in the other direction.
        ObjectNode root = null;
        if (Files.exists(target)) {
            try {
                JsonNode existing = JSON.readTree(target.toFile());
                if (existing != null && existing.isObject()) root = (ObjectNode) existing;
            } catch (IOException | RuntimeException ignored) {
                // An unreadable previous file is replaced below.
            }
        }
        if (root == null) root = JSON.createObjectNode();
        // Tree serialization also works in the native CLI without registering this record for reflection.
        Path temp = Files.createTempFile(target.getParent(), "subagent-config-", ".tmp");
        try {
            root.put("defaultTokenBudget", defaultTokenBudget);
            root.put("defaultContextCeilingTok", defaultContextCeilingTok);
            root.put("defaultWallClockMinutes", defaultWallClockMinutes);
            root.put("workerAutoResume", workerAutoResume);
            root.put("workerResumeGraceSeconds", workerResumeGraceSeconds);
            root.put("defaultSessionTokenBudget", defaultSessionTokenBudget);
            root.put("defaultCostBudgetUsd", defaultCostBudgetUsd);
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), root);
            try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
