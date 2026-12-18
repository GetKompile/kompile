/*
 *   Copyright 2026 Kompile Inc.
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

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic enforcer mandate for failed edits: whenever an edit fails (individually or as
 * part of a multi-file batch/patch), all subsequent unrelated operations are blocked until
 * EVERY failed edit has been applied cleanly.
 *
 * <p>Tracks each failed edit independently (by normalized target path, in failure order). While
 * one or more failed edits remain pending:</p>
 * <ul>
 *   <li>Retrying an edit ({@code edit}, {@code edit_batch}, {@code edit_patch}, {@code patch},
 *       {@code write}, or provider-native equivalents) on the failed file(s) is allowed.</li>
 *   <li>Reading the failed file(s) ({@code read}, {@code read_batch}, or native equivalents) to
 *       inspect current contents or refresh a stale read is allowed.</li>
 *   <li>{@code edit_coordinator} (for resolving edit lock conflicts and draining mandatory
 *       coordination mail) and {@code judge_control} (operator control) stay allowed so no
 *       deadlock is possible.</li>
 *   <li>When a failed edit targeted a non-existent or missing path, {@code glob}/{@code list}
 *       and edits/writes to any corrected path are allowed until an edit/write succeeds.</li>
 *   <li>Every other operation — including edits or reads on unrelated files, shell/build/process
 *       commands, searches, and subagent delegation — is BLOCKED.</li>
 * </ul>
 *
 * <p>On by default ({@link EnforcerConfig#isBlockOnFailedEdit()}). Never depends on an LLM
 * judge; runs across the agentic chat loop, MCP stdio/socket sessions, subagent runners, and
 * provider hooks.</p>
 */
public final class FailedEditMandate {

    public static final String MARKER = "[kompile] FAILED EDIT MANDATE";
    public static final int DEFAULT_MAX_CORRECTIONS = 3;
    public static final int HARD_MAX_CORRECTIONS = 6;
    static final String UNTARGETED_KEY = "<unknown-edit-target>";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Canonical (un-namespaced, lowercase) edit tools whose failure triggers the mandate. */
    private static final Set<String> EDIT_TOOLS = Set.of(
            "edit", "edit_batch", "edit_patch", "patch",
            "edit_file", "replace_file_content", "multi_replace_file_content",
            "sed_file", "multiedit", "notebookedit", "apply_patch");

    /** Multi-file batch edit tools that report per-file outcomes even on partial success. */
    private static final Set<String> BATCH_EDIT_TOOLS = Set.of("edit_batch", "edit_patch");

    /** Write tools: a successful write to a failed edit's file also resolves that failed edit. */
    private static final Set<String> WRITE_TOOLS = Set.of("write", "write_file", "write_to_file");

    /** Read tools allowed strictly for inspecting/refreshing the pending failed file(s). */
    private static final Set<String> READ_TOOLS = Set.of(
            "read", "read_batch", "read_file", "view_file", "view");

    /** Discovery tools allowed ONLY when a pending failure targeted a missing/unknown path. */
    private static final Set<String> DISCOVERY_TOOLS = Set.of(
            "glob", "find_by_name", "list", "list_dir", "ls");

    /** Always-exempt tools that prevent deadlocks with coordination mail, lock recovery, and operator overrides. */
    private static final Set<String> EXEMPT_TOOLS = Set.of("edit_coordinator", "judge_control");

    /** Argument keys carrying a single file path across Kompile and provider-native tools. */
    private static final List<String> SINGLE_PATH_FIELDS = List.of(
            "file_path", "path", "file", "notebook_path", "target_file", "TargetFile", "Path", "FilePath");

    /** Matches EditBatchTool / EditPatchTool success lines: "+ path/to/File.java (1 edit)" */
    private static final Pattern BATCH_SUCCESS_LINE = Pattern.compile(
            "^\\+\\s+(.+?)\\s+\\(\\d+\\s+(?:edit|edits|hunk|hunks)\\).*$");

    /** Matches EditBatchTool / EditPatchTool failure lines: "! path/to/File.java FAILED (file unchanged) — reason" */
    private static final Pattern BATCH_FAILURE_LINE = Pattern.compile(
            "^!\\s+(.+?)\\s+FAILED(?:\\s*\\([^)]*\\))?\\s*(?:—|--|-|:)?\\s*(.*)$");

    /** Matches apply_patch section headers: "*** Update File: path" / "*** Add File: path" / "*** Delete File: path" */
    private static final Pattern APPLY_PATCH_HEADER = Pattern.compile(
            "^\\*\\*\\*\\s+(?:Update|Add|Delete)\\s+File:\\s*(.+?)\\s*$");

    /** Matches unified diff file headers: "+++ b/path" or "--- a/path" */
    private static final Pattern UNIFIED_DIFF_NEW_FILE = Pattern.compile("^\\+\\+\\+\\s+(.+?)\\s*$");
    private static final Pattern UNIFIED_DIFF_OLD_FILE = Pattern.compile("^---\\s+(.+?)\\s*$");

    private FailedEditMandate() { }

    /** Resolved failed-edit mandate settings (defaults to enabled=true). */
    public record Settings(boolean enabled, int maxCorrections) {
        public Settings {
            maxCorrections = Math.max(0, Math.min(HARD_MAX_CORRECTIONS, maxCorrections));
        }

        public static Settings defaults() {
            return new Settings(true, DEFAULT_MAX_CORRECTIONS);
        }

        /**
         * Load project enforcer config, falling back to user config; missing/unreadable config
         * keeps the shipped default (enabled=true).
         */
        public static Settings load(Path workingDir) {
            EnforcerConfig project = workingDir == null ? null : EnforcerConfig.load(workingDir);
            return from(project != null ? project : EnforcerConfig.loadUser());
        }

        public static Settings from(EnforcerConfig config) {
            if (config == null) return defaults();
            return new Settings(config.isBlockOnFailedEdit(), DEFAULT_MAX_CORRECTIONS);
        }
    }

    /** One unresolved failed edit that must be applied cleanly before other work resumes. */
    public record PendingFailure(
            String key,
            String displayPath,
            String toolName,
            String reason,
            boolean targetExists,
            int failureCount) {
    }

    public static boolean isEditTool(String toolName) {
        return EDIT_TOOLS.contains(JudgeToolPolicy.canonicalToolName(toolName));
    }

    public static boolean isWriteTool(String toolName) {
        return WRITE_TOOLS.contains(JudgeToolPolicy.canonicalToolName(toolName));
    }

    /**
     * Thread-safe per-session/per-turn tracker for unresolved failed edits.
     */
    public static final class Tracker {
        private final Object lock = new Object();
        private final Map<String, PendingFailure> pending = new LinkedHashMap<>();

        public void clear() {
            synchronized (lock) {
                pending.clear();
            }
        }

        public boolean hasPendingFailures() {
            synchronized (lock) {
                return !pending.isEmpty();
            }
        }

        public int pendingCount() {
            synchronized (lock) {
                return pending.size();
            }
        }

        public List<PendingFailure> pendingFailures() {
            synchronized (lock) {
                return List.copyOf(pending.values());
            }
        }

        /**
         * Observe the result of an executed tool call (Kompile {@link ToolResult}).
         * Must be called ONLY for calls that actually executed (never pre-execution blocks).
         */
        public void observeToolResult(String toolName, Object args, ToolResult result, Path workingDirectory) {
            if (result == null) return;
            String canonical = JudgeToolPolicy.canonicalToolName(toolName);
            if (!EDIT_TOOLS.contains(canonical) && !WRITE_TOOLS.contains(canonical)) return;
            JsonNode argsNode = toJsonNode(args);
            observeInternal(canonical, argsNode, result.isError(), result.getOutput(),
                    result.getMetadata(), workingDirectory);
        }

        /**
         * Observe the outcome of a tool call reported as text + error flag (provider stream
         * listener or Claude Code JSONL transcript replay).
         */
        public void observeToolOutcome(String toolName, String serializedArgs, String output,
                                       boolean isError, Path workingDirectory) {
            String canonical = JudgeToolPolicy.canonicalToolName(toolName);
            if (!EDIT_TOOLS.contains(canonical) && !WRITE_TOOLS.contains(canonical)) return;
            JsonNode argsNode = parseJson(serializedArgs);
            observeInternal(canonical, argsNode, isError, output, null, workingDirectory);
        }

        /**
         * Evaluate a proposed tool call before execution. Returns a {@code BLOCK} decision when
         * failed edit(s) are pending and the call is not an allowed recovery operation, or
         * {@code null} when the call may proceed.
         */
        public EnforcerToolCallDecision evaluate(String toolName, String serializedArgs, Path workingDirectory) {
            if (!Settings.load(workingDirectory).enabled()) {
                return null;
            }
            return evaluateEnabled(toolName, serializedArgs, workingDirectory);
        }

        /**
         * Evaluate assuming enforcement is enabled (used directly in unit tests or after
         * config has already been checked).
         */
        EnforcerToolCallDecision evaluateEnabled(String toolName, String serializedArgs, Path workingDirectory) {
            List<PendingFailure> snapshot;
            Set<String> pendingKeys;
            boolean hasMissingOrUntargeted = false;
            synchronized (lock) {
                if (pending.isEmpty()) return null;
                snapshot = List.copyOf(pending.values());
                pendingKeys = new LinkedHashSet<>(pending.keySet());
                for (PendingFailure pf : snapshot) {
                    if (!pf.targetExists() || UNTARGETED_KEY.equals(pf.key())) {
                        hasMissingOrUntargeted = true;
                        break;
                    }
                }
            }

            String canonical = JudgeToolPolicy.canonicalToolName(toolName);
            if (EXEMPT_TOOLS.contains(canonical)) {
                return null;
            }
            if (DISCOVERY_TOOLS.contains(canonical) && hasMissingOrUntargeted) {
                return null;
            }

            JsonNode argsNode = parseJson(serializedArgs);

            if (READ_TOOLS.contains(canonical)) {
                if (hasMissingOrUntargeted) return null;
                List<ResolvedTarget> readTargets = extractReadTargets(canonical, argsNode, workingDirectory);
                if (!readTargets.isEmpty() && allTargetsPending(readTargets, pendingKeys)) {
                    return null;
                }
                return buildBlockDecision(toolName, snapshot);
            }

            if (EDIT_TOOLS.contains(canonical) || WRITE_TOOLS.contains(canonical)) {
                if (hasMissingOrUntargeted) return null;
                List<ResolvedTarget> editTargets = extractEditTargets(canonical, argsNode, workingDirectory);
                if (!editTargets.isEmpty() && allTargetsPending(editTargets, pendingKeys)) {
                    return null;
                }
                return buildBlockDecision(toolName, snapshot);
            }

            return buildBlockDecision(toolName, snapshot);
        }

        private void observeInternal(String canonical, JsonNode argsNode, boolean isError,
                                     String output, Map<String, Object> metadata, Path workingDirectory) {
            if (isError && isPolicyOrPermissionRefusal(output)) {
                return;
            }

            if (BATCH_EDIT_TOOLS.contains(canonical)) {
                BatchOutcomes batch = extractBatchOutcomes(metadata, output, workingDirectory);
                if (batch.hasPerFileData()) {
                    synchronized (lock) {
                        for (ResolvedTarget ok : batch.succeeded()) {
                            clearTargetLocked(ok.key());
                        }
                        if (!batch.succeeded().isEmpty()) {
                            clearMissingOrUntargetedLocked();
                        }
                        for (FailedTarget failed : batch.failed()) {
                            if (isPolicyOrPermissionRefusal(failed.reason())) continue;
                            recordFailureLocked(failed.target(), canonical, failed.reason());
                        }
                    }
                    return;
                }
            }

            List<ResolvedTarget> targets = extractEditTargets(canonical, argsNode, workingDirectory);

            if (WRITE_TOOLS.contains(canonical)) {
                synchronized (lock) {
                    if (!isError) {
                        for (ResolvedTarget target : targets) {
                            clearTargetLocked(target.key());
                        }
                        clearMissingOrUntargetedLocked();
                    } else {
                        String reason = summarizeReason(output);
                        for (ResolvedTarget target : targets) {
                            PendingFailure existing = pending.get(target.key());
                            if (existing != null) {
                                pending.put(target.key(), new PendingFailure(
                                        existing.key(), existing.displayPath(), canonical,
                                        reason, target.exists(), existing.failureCount() + 1));
                            }
                        }
                    }
                }
                return;
            }

            // Single/multi-file edit tool (edit, patch, edit_batch/edit_patch whole-call error, native edit)
            synchronized (lock) {
                if (isError) {
                    String reason = summarizeReason(output);
                    if (targets.isEmpty()) {
                        recordUntargetedFailureLocked(canonical, reason);
                    } else {
                        for (ResolvedTarget target : targets) {
                            recordFailureLocked(target, canonical, reason);
                        }
                    }
                } else {
                    for (ResolvedTarget target : targets) {
                        clearTargetLocked(target.key());
                    }
                    clearMissingOrUntargetedLocked();
                }
            }
        }

        private void recordFailureLocked(ResolvedTarget target, String toolName, String reason) {
            PendingFailure existing = pending.get(target.key());
            int count = existing == null ? 1 : existing.failureCount() + 1;
            pending.put(target.key(), new PendingFailure(
                    target.key(), target.displayPath(), toolName,
                    summarizeReason(reason), target.exists(), count));
        }

        private void recordUntargetedFailureLocked(String toolName, String reason) {
            PendingFailure existing = pending.get(UNTARGETED_KEY);
            int count = existing == null ? 1 : existing.failureCount() + 1;
            pending.put(UNTARGETED_KEY, new PendingFailure(
                    UNTARGETED_KEY, "(unspecified file)", toolName,
                    summarizeReason(reason), false, count));
        }

        private void clearTargetLocked(String key) {
            pending.remove(key);
        }

        private void clearMissingOrUntargetedLocked() {
            pending.entrySet().removeIf(entry ->
                    !entry.getValue().targetExists() || UNTARGETED_KEY.equals(entry.getKey()));
        }
    }

    /**
     * Build the deterministic BLOCK decision returned when a tool call is attempted while
     * one or more failed edits remain unresolved.
     */
    static EnforcerToolCallDecision buildBlockDecision(String blockedTool, List<PendingFailure> failures) {
        StringBuilder fileList = new StringBuilder();
        for (int i = 0; i < failures.size(); i++) {
            if (i > 0) fileList.append(", ");
            fileList.append(failures.get(i).displayPath());
        }
        String reason = failures.size() + " failed edit" + (failures.size() == 1 ? "" : "s")
                + " must be applied before running `" + blockedTool + "`: " + fileList;

        StringBuilder correction = new StringBuilder();
        correction.append(MARKER).append(": STOP doing anything else.\n")
                .append("You have ").append(failures.size()).append(" unresolved failed edit")
                .append(failures.size() == 1 ? "" : "s")
                .append(". All subsequent operations (including `").append(blockedTool)
                .append("` and edits to other files) are BLOCKED until EVERY failed edit below is applied correctly:\n");
        appendFailureList(correction, failures);
        correction.append("\nRequired next step:\n")
                .append("1. Re-read the failed file(s) (`read` / `read_batch`) if needed to check exact current lines.\n")
                .append("2. Re-apply the edit (`edit`, `edit_batch`, `edit_patch`, `patch`, or `write`) to each failed file above until it succeeds.\n")
                .append("3. If blocked by an edit lock, coordinate via `edit_coordinator` first.\n")
                .append("Do not run tests, builds, searches, or edit other files until every failed edit above succeeds.");

        return new EnforcerToolCallDecision(
                EnforcerToolCallDecision.Action.BLOCK,
                reason,
                List.of(reason),
                correction.toString(),
                null);
    }

    /**
     * Correction prompt sent when an agent attempts to end its turn while failed edits remain unresolved.
     */
    public static String turnEndCorrectionPrompt(List<PendingFailure> failures, int attempt, int maxCorrections) {
        StringBuilder sb = new StringBuilder();
        sb.append(MARKER).append(" (correction ").append(attempt).append("/").append(maxCorrections)
                .append("): STOP — you cannot finish this turn while ")
                .append(failures.size()).append(" failed edit")
                .append(failures.size() == 1 ? " remains" : "s remain")
                .append(" unapplied:\n");
        appendFailureList(sb, failures);
        sb.append("\nRe-read the failed file(s) if needed and apply each failed edit cleanly now before responding.");
        return sb.toString();
    }

    /** Notice shown when turn-end failed-edit corrections are exhausted. */
    public static String exhaustedNotice(int maxCorrections, List<PendingFailure> failures) {
        return "failed-edit mandate: " + failures.size() + " failed edit(s) remained unapplied after "
                + maxCorrections + " correction(s) (opt out with /enforcer failed-edit off)";
    }

    /**
     * Pre-tool hook helper for Claude Code ({@link ShellMandateHook}): replays the current turn's
     * tool results from {@code event.transcript_path} and blocks unrelated tools while any failed
     * edit remains unresolved. Fails OPEN ({@code null}) when disabled or transcript is unavailable.
     */
    public static EnforcerToolCallDecision evaluateClaudeTranscript(
            JsonNode hookEvent, String toolName, String serializedArgs, Path cwd) {
        if (hookEvent == null || !Settings.load(cwd).enabled()) return null;
        String transcript = hookEvent.path("transcript_path").asText("");
        if (transcript.isBlank()) return null;
        Path transcriptPath = Path.of(transcript);
        if (!Files.isRegularFile(transcriptPath)) return null;
        try {
            Tracker tracker = fromClaudeTranscript(transcriptPath, cwd);
            return tracker.evaluateEnabled(toolName, serializedArgs, cwd);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Stop-hook helper for Claude Code ({@link MemoryResponseHook}): returns any unresolved failed
     * edits in the current turn of {@code transcript}.
     */
    public static List<PendingFailure> pendingFromClaudeTranscript(Path transcript, Path cwd) throws IOException {
        if (transcript == null || !Files.isRegularFile(transcript) || !Settings.load(cwd).enabled()) {
            return List.of();
        }
        return fromClaudeTranscript(transcript, cwd).pendingFailures();
    }

    /**
     * Replay the current turn of a Claude Code JSONL transcript into a fresh {@link Tracker}.
     * Resets on each real user prompt (ignoring tool-result echoes, meta entries, sidechains,
     * and Kompile's own mandate correction prompts).
     */
    static Tracker fromClaudeTranscript(Path transcript, Path cwd) throws IOException {
        Tracker tracker = new Tracker();
        Map<String, ToolUseRecord> toolUses = new HashMap<>();
        try (BufferedReader reader = Files.newBufferedReader(transcript, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode entry;
                try {
                    entry = MAPPER.readTree(line);
                } catch (IOException malformed) {
                    continue;
                }
                if (entry == null || !entry.isObject() || entry.path("isSidechain").asBoolean(false)) {
                    continue;
                }
                String type = entry.path("type").asText("");
                if ("user".equals(type) && isNewUserTurnBoundary(entry)) {
                    tracker.clear();
                    toolUses.clear();
                    continue;
                }
                JsonNode content = entry.path("message").path("content");
                if (!content.isArray()) continue;
                if ("assistant".equals(type)) {
                    for (JsonNode block : content) {
                        if (!"tool_use".equals(block.path("type").asText())) continue;
                        String id = block.path("id").textValue();
                        String name = block.path("name").textValue();
                        if (id == null || id.isBlank() || name == null || name.isBlank()) continue;
                        JsonNode input = block.path("input");
                        String inputJson = input.isMissingNode() || input.isNull() ? "{}" : input.toString();
                        toolUses.put(id, new ToolUseRecord(name, inputJson));
                    }
                } else if ("user".equals(type)) {
                    for (JsonNode block : content) {
                        if (!"tool_result".equals(block.path("type").asText())) continue;
                        String useId = block.path("tool_use_id").textValue();
                        if (useId == null) continue;
                        ToolUseRecord use = toolUses.remove(useId);
                        if (use == null) continue;
                        JsonNode errNode = block.path("is_error");
                        boolean isError = errNode.isBoolean() && errNode.booleanValue();
                        String resultText = extractToolResultText(block.path("content"));
                        tracker.observeToolOutcome(use.name(), use.inputJson(), resultText, isError, cwd);
                    }
                }
            }
        }
        return tracker;
    }

    private record ToolUseRecord(String name, String inputJson) { }

    /**
     * True when a Claude transcript {@code user} entry starts a brand-new user turn (not a
     * tool_result echo, not meta, and not a Kompile mandate correction prompt).
     */
    private static boolean isNewUserTurnBoundary(JsonNode entry) {
        if (entry.path("isMeta").asBoolean(false)) return false;
        JsonNode content = entry.path("message").path("content");
        if (content.isTextual()) {
            String text = content.asText("").trim();
            return !text.isEmpty() && !isKompileCorrectionPrompt(text);
        }
        if (!content.isArray() || content.isEmpty()) return false;
        boolean sawText = false;
        for (JsonNode block : content) {
            if ("tool_result".equals(block.path("type").asText())) return false;
            if ("text".equals(block.path("type").asText())) {
                String text = block.path("text").asText("").trim();
                if (!text.isEmpty()) {
                    if (isKompileCorrectionPrompt(text)) return false;
                    sawText = true;
                }
            }
        }
        return sawText;
    }

    private static boolean isKompileCorrectionPrompt(String text) {
        return text.startsWith(MARKER) || text.startsWith(MemoryResponseMandate.MARKER);
    }

    private static String extractToolResultText(JsonNode content) {
        if (content == null || content.isMissingNode() || content.isNull()) return "";
        if (content.isTextual()) return content.asText("");
        if (!content.isArray()) return content.toString();
        StringBuilder sb = new StringBuilder();
        for (JsonNode block : content) {
            if (block.isTextual()) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(block.asText(""));
            } else if ("text".equals(block.path("type").asText())) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(block.path("text").asText(""));
            }
        }
        return sb.toString();
    }

    private static void appendFailureList(StringBuilder sb, List<PendingFailure> failures) {
        for (PendingFailure pf : failures) {
            sb.append("- ").append(pf.displayPath())
                    .append(" (via `").append(pf.toolName()).append("`");
            if (pf.failureCount() > 1) {
                sb.append(", failed ").append(pf.failureCount()).append("x");
            }
            sb.append(")");
            if (pf.reason() != null && !pf.reason().isBlank()) {
                sb.append(": ").append(pf.reason());
            }
            sb.append('\n');
        }
    }

    /**
     * Policy and permission refusals are unrecoverable prohibitions (the agent is forbidden from
     * mutating that path or the call never ran), NOT failed edits that should lock the session.
     */
    static boolean isPolicyOrPermissionRefusal(String output) {
        if (output == null || output.isBlank()) return false;
        String trimmed = output.trim();
        if (trimmed.startsWith("BLOCKED by enforcer:")
                || trimmed.startsWith("Blocked by enforcer")
                || trimmed.startsWith("Blocked by ")
                || trimmed.startsWith("Not executed:")
                || trimmed.startsWith("[kompile] ")) {
            return true;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return lower.contains("direct file mutation of managed memory is blocked")
                || lower.contains("permission denied:")
                || lower.contains("inherited parent permission ceiling:")
                || lower.contains("subagents cannot modify enforcement or configuration")
                || lower.contains("antigravity's brain")
                || lower.contains("antigravity brain")
                || lower.contains("managed job context cannot execute generic tools");
    }

    private static boolean allTargetsPending(List<ResolvedTarget> targets, Set<String> pendingKeys) {
        for (ResolvedTarget t : targets) {
            if (!pendingKeys.contains(t.key())) {
                return false;
            }
        }
        return true;
    }

    // ── Target path extraction ──────────────────────────────────────────────

    private record ResolvedTarget(String key, String displayPath, boolean exists) { }

    private record FailedTarget(ResolvedTarget target, String reason) { }

    private record BatchOutcomes(List<ResolvedTarget> succeeded, List<FailedTarget> failed) {
        boolean hasPerFileData() {
            return !succeeded.isEmpty() || !failed.isEmpty();
        }
    }

    private static BatchOutcomes extractBatchOutcomes(Map<String, Object> metadata, String output, Path cwd) {
        List<ResolvedTarget> succeeded = new ArrayList<>();
        List<FailedTarget> failed = new ArrayList<>();

        if (metadata != null) {
            Object okObj = metadata.get("succeededFiles");
            if (okObj instanceof Collection<?> okCol) {
                for (Object item : okCol) {
                    if (item != null) {
                        String raw = String.valueOf(item).trim();
                        if (!raw.isEmpty()) succeeded.add(resolveTarget(raw, cwd));
                    }
                }
            }
            Object failObj = metadata.get("failedFiles");
            if (failObj instanceof Map<?, ?> failMap) {
                for (Map.Entry<?, ?> entry : failMap.entrySet()) {
                    if (entry.getKey() != null) {
                        String raw = String.valueOf(entry.getKey()).trim();
                        String err = entry.getValue() == null ? "edit failed" : String.valueOf(entry.getValue());
                        if (!raw.isEmpty()) failed.add(new FailedTarget(resolveTarget(raw, cwd), err));
                    }
                }
            }
            if (!succeeded.isEmpty() || !failed.isEmpty()) {
                return new BatchOutcomes(succeeded, failed);
            }
        }

        if (output != null && !output.isBlank()) {
            for (String line : output.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                Matcher okMatcher = BATCH_SUCCESS_LINE.matcher(trimmed);
                if (okMatcher.matches()) {
                    String path = okMatcher.group(1).trim();
                    if (!path.isEmpty()) succeeded.add(resolveTarget(path, cwd));
                    continue;
                }
                Matcher failMatcher = BATCH_FAILURE_LINE.matcher(trimmed);
                if (failMatcher.matches()) {
                    String path = failMatcher.group(1).trim();
                    String err = failMatcher.group(2).trim();
                    if (!path.isEmpty()) {
                        failed.add(new FailedTarget(resolveTarget(path, cwd),
                                err.isEmpty() ? "edit failed" : err));
                    }
                }
            }
        }
        return new BatchOutcomes(succeeded, failed);
    }

    private static List<ResolvedTarget> extractReadTargets(String canonical, JsonNode args, Path cwd) {
        if (args == null || !args.isObject()) return List.of();
        Map<String, ResolvedTarget> found = new LinkedHashMap<>();
        if ("read_batch".equals(canonical)) {
            JsonNode files = args.get("files");
            if (files != null && files.isArray()) {
                for (JsonNode item : files) {
                    if (item.isTextual()) {
                        addTarget(found, item.asText(""), cwd);
                    } else if (item.isObject()) {
                        addTarget(found, firstNonBlankPath(item), cwd);
                    }
                }
            }
        }
        addTarget(found, firstNonBlankPath(args), cwd);
        return List.copyOf(found.values());
    }

    private static List<ResolvedTarget> extractEditTargets(String canonical, JsonNode args, Path cwd) {
        if (args == null || !args.isObject()) return List.of();
        Map<String, ResolvedTarget> found = new LinkedHashMap<>();

        // edit_batch: edits=[{file_path, ...}]
        JsonNode edits = args.get("edits");
        if (edits != null && edits.isArray()) {
            for (JsonNode entry : edits) {
                if (entry.isObject()) addTarget(found, firstNonBlankPath(entry), cwd);
            }
        }

        // edit_patch: patches=[{file_path, ...}]
        JsonNode patches = args.get("patches");
        if (patches != null && patches.isArray()) {
            for (JsonNode entry : patches) {
                if (entry.isObject()) addTarget(found, firstNonBlankPath(entry), cwd);
            }
        }

        // Single path field
        addTarget(found, firstNonBlankPath(args), cwd);

        // patch / apply_patch: parse diff / "*** Begin Patch" headers when no explicit path was given
        if (found.isEmpty() && ("patch".equals(canonical) || "apply_patch".equals(canonical))) {
            String patchText = firstText(args, "patch", "diff", "unified_diff", "input");
            if (!patchText.isBlank()) {
                for (String p : extractPatchPaths(patchText)) {
                    addTarget(found, p, cwd);
                }
            }
        }

        return List.copyOf(found.values());
    }

    private static List<String> extractPatchPaths(String patchText) {
        Set<String> paths = new LinkedHashSet<>();
        String pendingOld = null;
        for (String line : patchText.split("\\R")) {
            Matcher applyHeader = APPLY_PATCH_HEADER.matcher(line.trim());
            if (applyHeader.matches()) {
                String p = applyHeader.group(1).trim();
                if (!p.isEmpty()) paths.add(p);
                continue;
            }
            Matcher oldHeader = UNIFIED_DIFF_OLD_FILE.matcher(line);
            if (oldHeader.matches()) {
                pendingOld = cleanDiffHeaderPath(oldHeader.group(1));
                continue;
            }
            Matcher newHeader = UNIFIED_DIFF_NEW_FILE.matcher(line);
            if (newHeader.matches()) {
                String newPath = cleanDiffHeaderPath(newHeader.group(1));
                String target = "/dev/null".equals(newPath) ? pendingOld : newPath;
                if (target != null && !target.isBlank() && !"/dev/null".equals(target)) {
                    paths.add(stripGitDiffPrefix(target));
                }
                pendingOld = null;
            }
        }
        return List.copyOf(paths);
    }

    private static String cleanDiffHeaderPath(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim();
        int tab = cleaned.indexOf('\t');
        if (tab >= 0) cleaned = cleaned.substring(0, tab).trim();
        if (cleaned.startsWith("\"") && cleaned.endsWith("\"") && cleaned.length() >= 2) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        return cleaned;
    }

    private static String stripGitDiffPrefix(String path) {
        if (path.startsWith("a/") || path.startsWith("b/")) {
            return path.substring(2);
        }
        return path;
    }

    private static void addTarget(Map<String, ResolvedTarget> found, String rawPath, Path cwd) {
        if (rawPath == null || rawPath.isBlank()) return;
        ResolvedTarget resolved = resolveTarget(rawPath.trim(), cwd);
        found.putIfAbsent(resolved.key(), resolved);
    }

    private static ResolvedTarget resolveTarget(String rawPath, Path cwd) {
        try {
            Path base = cwd != null ? cwd.toAbsolutePath().normalize()
                    : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
            Path resolved = base.resolve(rawPath).toAbsolutePath().normalize();
            String display;
            try {
                Path rel = base.relativize(resolved);
                display = rel.toString().startsWith("..") ? resolved.toString() : rel.toString();
            } catch (IllegalArgumentException e) {
                display = rawPath;
            }
            return new ResolvedTarget(resolved.toString(), display, Files.exists(resolved));
        } catch (RuntimeException e) {
            return new ResolvedTarget(rawPath, rawPath, false);
        }
    }

    private static String firstNonBlankPath(JsonNode obj) {
        if (obj == null || !obj.isObject()) return "";
        for (String field : SINGLE_PATH_FIELDS) {
            JsonNode v = obj.get(field);
            if (v != null && v.isTextual() && !v.asText("").isBlank()) {
                return v.asText("").trim();
            }
        }
        return "";
    }

    private static String firstText(JsonNode obj, String... fields) {
        if (obj == null || !obj.isObject()) return "";
        for (String field : fields) {
            JsonNode v = obj.get(field);
            if (v != null && v.isTextual() && !v.asText("").isBlank()) {
                return v.asText("");
            }
        }
        return "";
    }

    private static JsonNode toJsonNode(Object args) {
        if (args == null) return null;
        if (args instanceof JsonNode node) return node;
        if (args instanceof String s) return parseJson(s);
        try {
            return MAPPER.valueToTree(args);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static JsonNode parseJson(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static String summarizeReason(String raw) {
        if (raw == null || raw.isBlank()) return "edit failed";
        String firstLine = raw.strip().lines().findFirst().orElse("edit failed").trim();
        if (firstLine.length() > 240) {
            return firstLine.substring(0, 237) + "...";
        }
        return firstLine;
    }
}
