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
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.harness;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Configuration for the Agent Performance Harness.
 * Persisted to ~/.kompile/harness-config.json.
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class HarnessConfig {

    @JsonProperty private boolean enabled = true;
    @JsonProperty private boolean judgeEnabled = true;
    /** Persistent master switch for every judge/policy/direction intervention. */
    @JsonProperty private boolean judgeGlobalEnabled = true;
    @JsonProperty private String judgeModel = null;
    @JsonProperty private String judgeProvider = null;   // null = same as chat provider
    @JsonProperty private String judgeCredentialName = null; // optional named credential in auth.json for dedicated judgeProvider
    @JsonProperty private String judgeApiKey = null;     // null = same as chat API key
    @JsonProperty private String judgeBaseUrl = null;    // null = default for judgeProvider
    @JsonProperty private float swapThresholdScore = 2.5f;
    @JsonProperty private int rollingWindowSize = 5;
    @JsonProperty private boolean autoSwapEnabled = true;
    @JsonProperty private List<String> swapCandidateModels = new ArrayList<>();
    @JsonProperty private boolean rateLimitFallbackEnabled = true;
    @JsonProperty private int qualityCooldownMs = 60_000;
    @JsonProperty private int rateLimitCooldownMs = 300_000;
    @JsonProperty private boolean verboseLogging = false;
    @JsonProperty private boolean persistCrossSession = true;
    @JsonProperty private int maxRecordAge = 90;  // days
    @JsonProperty private int maxRecords = 10_000;

    // ── Composite score weights (sum to 1.0) ─────────────────────────
    @JsonProperty private float escapeWeight = 0.25f;
    @JsonProperty private float judgeWeight = 0.50f;
    @JsonProperty private float efficiencyWeight = 0.15f;
    @JsonProperty private float thinkingWeight = 0.10f;

    // ── Judge backend mode ──────────────────────────────────────
    // "auto" (default), "remote", "local", "auto-server"
    @JsonProperty private String judgeMode = null;           // null = auto
    @JsonProperty private String judgeLocalModel = null;     // e.g. "qwen3.5-0.8b" or file path
    @JsonProperty private String judgeLocalQuant = null;     // e.g. "Q4_K_M" (default if null)
    @JsonProperty private String judgeServerType = null;     // "kompile" (default when null); other values fail closed
    @JsonProperty private int judgeServerPort = 0;           // 0 = default for server type

    // ── Judge call robustness ─────────────────────────────────────
    @JsonProperty private int judgeDeadlineMs = 45_000;      // hard per-judge-call deadline (0 = none)
    /**
     * Per-verdict deadline for a judge that starts a provider CLI process for each verdict
     * (Claude Code, OpenCode, agy): the process start counts against it. 0 = {@link #judgeDeadlineMs}.
     */
    @JsonProperty private int judgeProcessDeadlineMs = 60_000;
    /**
     * Reasoning effort a verdict asks for when neither the judge profile nor the vendor default
     * sets one and the judge's route offers this level; blank = the route's own default.
     */
    @JsonProperty private String judgeEffort = "low";
    @JsonProperty private List<String> judgeSwapCandidates = new ArrayList<>(); // backup judge models on failure

    // ── Layer toggles ─────────────────────────────────────────────
    @JsonProperty private boolean escapeDetectionEnabled = true;
    @JsonProperty private boolean thinkingAnalysisEnabled = true;
    @JsonProperty private List<String> toolRequiredTaskTypes = List.of("code-review", "exploration", "indexing");

    // ── Multi-agent edit coordination ─────────────────────────────
    /**
     * Lease, in seconds, of an agent-owned edit lock (an {@code edit_coordinator} lock taken
     * with an {@code agent_name}, or by an in-process subagent). Every edit_coordinator call,
     * edit-tool call or register made under that agent name renews the lease of all of the
     * agent's locks; a lock whose lease runs out with no such activity is stale and can be
     * reclaimed by another agent, even while its session is alive. Session-level locks (no
     * agent name) have no lease. Values below 60 are raised to 60.
     */
    @JsonProperty private int editLockLeaseSeconds = 600;

    /**
     * Harness-level enforcement of edit coordination for every file-mutating native tool
     * call: {@code enforce} (default) refuses a write when another live owner holds the
     * target and auto-locks the target for this session before writing; {@code advisory}
     * keeps the historical warn-after-write behaviour; {@code off} disables coordination
     * work from mutation tools entirely. The environment variable
     * {@code KOMPILE_EDIT_COORDINATION=off|advisory|enforce} wins over this value.
     * Parsed by {@link ai.kompile.cli.main.coordination.EditEnforcement}.
     */
    @JsonProperty private String editCoordinationMode =
            ai.kompile.cli.main.coordination.EditEnforcement.DEFAULT.name().toLowerCase(java.util.Locale.ROOT);

    /**
     * Script enforcer: blanket ban on programming-language execution in shell commands
     * (python/node/java/perl/... and direct {@code ./x.py}-style execution), pushing reusable
     * work into registered scripts run via the {@code script} tool. Default on; enforced by
     * {@link ai.kompile.cli.main.chat.enforcer.ScriptEnforcerPolicy} inside the static shell
     * mandate. The environment variable {@code KOMPILE_SCRIPT_ENFORCER=off|false|0} disables
     * it for one process, {@code on|true|1} forces it on.
     */
    @JsonProperty private boolean scriptEnforcerEnabled = true;

    /**
     * Build enforcer: blanket ban on build tools (mvn/gradle/make/npm/cargo/...) running
     * through raw shell tools (bash/process), pushing builds into the tracked {@code build}
     * tool, which records build provenance (commit hash, session id, outputs, description).
     * Default on; enforced by {@link ai.kompile.cli.main.chat.enforcer.BuildEnforcerPolicy}
     * inside the static shell mandate. The environment variable
     * {@code KOMPILE_BUILD_ENFORCER=off|false|0} disables it for one process,
     * {@code on|true|1} forces it on.
     */
    @JsonProperty private boolean buildEnforcerEnabled = true;

    /**
     * Lane enforcer: ban on hand-rolled cross-session locks and queues in shell tools
     * ({@code flock} and its siblings, and private scripts that take such a lock), pushing
     * the wait for shared build/test capacity into the harness lane ({@code process launch}
     * admission, its queue and wake). Default on; enforced by
     * {@link ai.kompile.cli.main.chat.enforcer.LaneEnforcerPolicy} inside the static shell
     * mandate. The environment variable {@code KOMPILE_LANE_ENFORCER=off|false|0} disables
     * it for one process, {@code on|true|1} forces it on.
     */
    @JsonProperty private boolean laneEnforcerEnabled = true;

    /**
     * Draft enforcer: ban on improvised out-of-tree drafts — shadow copies of project files
     * ("overlays"), backup trees, hunk/draft markdown and sha256 manifests in scratch
     * directories, copying project files out of the tree, {@code diff3} merges, and writes
     * into the managed draft repository — pushing that work into the version-controlled,
     * audited {@code draft} tool. Default on; enforced by
     * {@link ai.kompile.cli.main.chat.enforcer.DraftEnforcerPolicy} inside the static shell
     * mandate. The environment variable {@code KOMPILE_DRAFT_ENFORCER=off|false|0} disables
     * it for one process, {@code on|true|1} forces it on.
     */
    @JsonProperty private boolean draftEnforcerEnabled = true;

    /**
     * Load config from disk, or return defaults if file doesn't exist.
     */
    public static HarnessConfig load() {
        return load(JsonUtils.standardMapper());
    }

    public static HarnessConfig load(ObjectMapper mapper) {
        Path configFile = getConfigFilePath();
        if (Files.exists(configFile)) {
            try {
                return mapper.readValue(configFile.toFile(), HarnessConfig.class);
            } catch (IOException e) {
                System.err.println("Warning: Failed to load harness config: " + e.getMessage());
            }
        }
        return new HarnessConfig();
    }

    /**
     * Save config to disk.
     */
    public void save() {
        save(JsonUtils.standardMapper());
    }

    public void save(ObjectMapper mapper) {
        Path configFile = getConfigFilePath();
        try {
            Files.createDirectories(configFile.getParent());
            mapper.writerWithDefaultPrettyPrinter().writeValue(configFile.toFile(), this);
        } catch (IOException e) {
            System.err.println("Warning: Failed to save harness config: " + e.getMessage());
        }
    }

    /** Resolved on each call, so a {@code user.home} changed after class load is honoured. */
    public static Path getConfigFilePath() {
        return Path.of(System.getProperty("user.home"), ".kompile", "harness-config.json");
    }
}
