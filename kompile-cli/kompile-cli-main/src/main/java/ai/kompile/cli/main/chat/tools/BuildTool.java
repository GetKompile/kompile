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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.enforcer.BuildEnforcerPolicy;
import ai.kompile.cli.main.chat.render.ProcessManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sanctioned build path the build enforcer points raw shell invocations at
 * ({@code bash: mvn …} is banned; {@code build command="mvn …"} is the compliant call).
 *
 * <p>Runs a whitelisted build-tool command ({@link BuildEnforcerPolicy#BUILD_TOOL_HEADS})
 * in the project working directory through {@link ProcessManager} (live output, abort,
 * timeout, bounded capture), then records a build provenance entry — commit hash, session
 * id, exit code, duration, and the caller's description — via {@link BuildProvenanceStore}.
 * Every record answers "what was built, against what, by whom, and what happened".</p>
 */
public final class BuildTool implements CliTool {

    private static final ObjectMapper OM = JsonUtils.standardMapper();
    private static final int DEFAULT_TIMEOUT_SECONDS = 1800;
    private static final int MAX_TIMEOUT_SECONDS = 3600;

    /**
     * Largest build output returned inline before it is spooled into the result cache and
     * replaced by a {@code fetch_result} handle. Sits under the cache's own delivery
     * threshold so a handled result is never summarised twice.
     */
    static final int INLINE_OUTPUT_CHARS = 12_000;

    private final ToolResultReferenceCache resultCache;

    /** Production constructor: durable, conversation-scoped result cache. */
    public BuildTool() {
        this(new ToolResultReferenceCache());
    }

    /** Test/injection constructor. */
    BuildTool(ToolResultReferenceCache resultCache) {
        this.resultCache = resultCache;
    }

    /** Prefix words that do not change the executed command; skipped when finding the head. */
    private static final java.util.Set<String> COMMAND_PREFIXES = java.util.Set.of(
            "sudo", "nohup", "env", "command", "exec", "time", "nice", "stdbuf", "timeout", "setsid");

    /** Shell chaining/redirection/substitution metacharacters rejected outright. */
    private static final Pattern BANNED_SHELL_SYNTAX = Pattern.compile("[;|&`$><()\n\r]");

    /** Leading environment assignment, e.g. MAVEN_OPTS=-Xmx1g. */
    private static final Pattern ENV_ASSIGNMENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*=.*");

    @Override
    public String id() { return "build"; }

    @Override
    public String description() {
        return "Run a whitelisted build tool (mvn, gradle, gradlew, make, cmake, npm, cargo, go, ...) "
                + "in the project working directory. This is the sanctioned path for builds — "
                + "build tools through bash/process are banned by the build enforcer. "
                + "Every run records build provenance (commit hash, session id, exit code, "
                + "duration, description) under .kompile/build-provenance/. "
                + "One build command per call: shell chaining, redirection, and substitution "
                + "syntax are rejected. Run the `build_provenance` tool to list or record entries. "
                + "Output is never discarded: a long build (success OR failure) comes back as "
                + "[Full result cached as ref:ID — N chars, M lines] with a first/last-lines "
                + "preview; a failed build also gets a failure digest (first error-looking lines "
                + "with their line numbers, plus the last ~4000 chars) inline. Read the rest with "
                + "fetch_result(result_id=ID, ...): pattern=\"ERROR|BUILD FAILURE|error:\" pulls just "
                + "the error lines, offset=<1-based line>/limit=<lines> pages through it (a digest "
                + "line number is a valid offset). Do NOT re-run the build to recover output you "
                + "already have.";
    }

    @Override
    public String compactHint() {
        return "build: run a whitelisted build tool with provenance — {\"command\": \"mvn -pl :module install\", "
                + "\"description\": \"what and why\", \"timeout_seconds\": N}; banned through bash/process "
                + "by the build enforcer; see build_provenance for records. Long output returns as "
                + "ref:ID (failures add an error digest + tail) — page it with fetch_result "
                + "result_id=ID pattern=<regex> or offset/limit; never re-run the build to see it.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = OM.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("command").put("type", "string")
                .put("description", "Build command whose head is a whitelisted build tool "
                        + "(mvn, gradle, gradlew, mvnw, make, cmake, npm, cargo, go, ...). "
                        + "No shell chaining/redirection/substitution.");
        props.putObject("description").put("type", "string")
                .put("description", "What this build does and why — stored in the provenance record");
        props.putObject("timeout_seconds").put("type", "integer")
                .put("description", "Timeout in seconds (default 1800, max 3600)");
        schema.putArray("required").add("command").add("description");
        return schema;
    }

    @Override
    public String permissionKey() { return "build"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.DESTRUCTIVE; }

    @Override
    public boolean isBackgroundable() { return true; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String command = params.path("command").asText("").trim();
        String violation = commandViolation(command);
        if (violation != null) {
            return ToolResult.error(violation);
        }
        String description = params.path("description").asText("").trim();
        if (description.isEmpty()) {
            return ToolResult.error("description is required — the build provenance record needs one");
        }
        context.checkPermission(permissionKey(), "Run build: " + command);

        int timeout = params.path("timeout_seconds").asInt(DEFAULT_TIMEOUT_SECONDS);
        timeout = Math.max(1, Math.min(timeout, MAX_TIMEOUT_SECONDS));

        Path workDir = context.getWorkingDirectory();
        Map<String, Object> revision = BuildProvenanceStore.revision(workDir);
        Consumer<String> liveOutput = context.getOutputConsumer();

        // FULL capture: a native build prints its error LAST, and an 11-minute run easily
        // overflows a 30k head window. Nothing is discarded so the failure is always readable.
        ProcessManager.ProcessResult result = ProcessManager.executeCapturing(
                command, workDir, timeout * 1000, context::isAborted, liveOutput,
                SessionTmpPaths.tmpEnvironment(context.getSessionId()));

        String head = buildHead(command);
        String status;
        if (result.isAborted()) {
            status = "aborted";
        } else if (result.isTimedOut()) {
            status = "timed_out";
        } else if (result.getExitCode() != 0) {
            status = "failed";
        } else {
            status = "success";
        }

        boolean failed = result.isAborted() || result.isTimedOut() || result.getExitCode() != 0;
        String fullOutput = result.getFullOutput();
        result.discardFullOutput();

        Map<String, Object> record = new LinkedHashMap<>();
        String provenanceId = BuildProvenanceStore.newId();
        record.put("id", provenanceId);
        record.put("timestamp", Instant.now().toString());
        record.put("description", description);
        record.put("sessionId", context.getSessionId());
        record.put("command", command);
        record.put("buildTool", head);
        record.put("source", "build-tool");
        if (revision.get("commit") != null) {
            record.put("commit", revision.get("commit"));
            record.put("commitShort", revision.get("commitShort"));
        }
        if (revision.get("branch") != null) {
            record.put("branch", revision.get("branch"));
        }
        record.put("exitCode", result.getExitCode());
        record.put("durationMs", result.getDurationMs());
        record.put("status", status);
        // Truncation is now a delivery decision (cached behind a handle), never data loss:
        // the ledger records the real output size so a failure is never "unexplained" again.
        record.put("outputChars", fullOutput.length());
        record.put("outputTruncated", fullOutput.length() > result.getOutput().length());
        if (!fullOutput.isEmpty()) {
            record.put("outputPreview", ScriptRunStore.boundPreview(fullOutput));
        }

        boolean provenanceSaved;
        String provenanceWarning = null;
        try {
            BuildProvenanceStore.save(workDir, record);
            provenanceSaved = true;
        } catch (IOException e) {
            provenanceSaved = false;
            provenanceWarning = "Build provenance could not be saved: " + e.getMessage();
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("exitCode", result.getExitCode());
        meta.put("durationMs", result.getDurationMs());
        meta.put("truncated", result.isOutputTruncated());
        meta.put("outputChars", fullOutput.length());
        meta.put("buildTool", head);
        meta.put("provenanceId", provenanceId);
        meta.put("provenanceSaved", provenanceSaved);
        if (result.getCaptureWarning() != null) {
            meta.put("captureWarning", result.getCaptureWarning());
        }

        String title = "build: " + command;
        String banner = "";
        if (provenanceWarning != null) {
            banner += provenanceWarning + "\n";
        }
        if (result.getCaptureWarning() != null) {
            banner += "[" + result.getCaptureWarning() + "]\n";
        }

        ToolResult delivered = deliver(context.getSessionId(), title, banner, result, fullOutput, failed, meta);
        if (result.isAborted()) {
            return new ToolResult(delivered.getTitle(), "[Aborted]\n" + delivered.getOutput(),
                    delivered.getMetadata(), false);
        }
        return delivered;
    }

    /**
     * Shape the output the model receives. Large output goes into the result cache and comes
     * back as the standard {@code [Full result cached as ref:…]} summary, which carries the
     * exact {@code fetch_result} instructions the agent is taught to paginate with. A failed
     * build keeps its head AND tail inline so the cause is visible without any fetch; the
     * summary's preview already shows first/last lines, so failures are not re-shaped.
     */
    private ToolResult deliver(String ownerSession, String title, String banner, ProcessManager.ProcessResult result,
                               String fullOutput, boolean failed, Map<String, Object> meta) {
        String label;
        if (result.isAborted()) {
            label = null;
        } else if (result.isTimedOut()) {
            label = "timed out after " + Math.max(1, result.getDurationMs() / 1000) + "s\n";
        } else if (result.getExitCode() != 0) {
            label = "exited with code " + result.getExitCode() + "\n";
        } else {
            label = "";
        }
        boolean error = result.isTimedOut() || result.getExitCode() != 0;

        if (fullOutput.length() <= INLINE_OUTPUT_CHARS) {
            String output = banner + (label == null ? "" : label) + fullOutput;
            return new ToolResult(title, output, meta, error);
        }

        // Too big for the context: cache once, hand back the handle. The summary carries the
        // fetch_result/pattern instructions; its preview is only first/last few lines, so a
        // failure also gets an error-line digest and a bounded tail inline.
        String body = (label == null ? "" : label) + fullOutput;
        String annotated = banner.isEmpty() ? body : banner + body;
        ToolResult summarized = resultCache.storeAndSummarize(ownerSession, "build", title, annotated, meta, error);
        if (ownerSession != null && Boolean.FALSE.equals(summarized.getMetadata().get("cached"))) {
            // An owner id the durable store rejects must not cost us the handle.
            summarized = resultCache.storeAndSummarize(null, "build", title, annotated, meta, error);
        }
        LinkedHashMap<String, Object> merged = new LinkedHashMap<>(summarized.getMetadata());
        boolean cached = Boolean.TRUE.equals(merged.get("cached"));
        merged.put("fullOutputCached", cached);
        String output = summarized.getOutput();
        if (failed && cached) {
            // Digest the cached text itself so its line numbers are exact fetch_result offsets.
            output = output + failureDigest(annotated);
        }
        return new ToolResult(summarized.getTitle(), output, merged, error);
    }

    /** Lines that typically carry a build failure's cause (mvn, javac, gcc/nvcc, make, cmake). */
    private static final Pattern ERROR_LINE = Pattern.compile(
            "\\[ERROR]|BUILD FAILURE|FAILED|\\berror\\b|\\bfatal\\b|Error [0-9]+|Killed",
            Pattern.CASE_INSENSITIVE);
    static final int DIGEST_ERROR_LINES = 40;
    static final int DIGEST_ERROR_CHARS = 4_000;
    static final int DIGEST_TAIL_CHARS = 4_000;
    private static final int DIGEST_LINE_CLIP = 300;

    /**
     * Inline evidence for an oversized failure: the first error-looking lines (where the
     * cause usually is — make/javac report it before the trailing summary) and the output's
     * tail (where Maven's reactor summary and exit reason are). Bounded; the full output stays
     * behind the handle.
     */
    static String failureDigest(String fullOutput) {
        StringBuilder errors = new StringBuilder();
        int matched = 0;
        int total = 0;
        int lineNo = 0;
        for (String raw : fullOutput.split("\n", -1)) {
            lineNo++;
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (!ERROR_LINE.matcher(line).find()) {
                continue;
            }
            total++;
            if (matched >= DIGEST_ERROR_LINES || errors.length() >= DIGEST_ERROR_CHARS) {
                continue;
            }
            String clipped = line.length() > DIGEST_LINE_CLIP ? line.substring(0, DIGEST_LINE_CLIP) + "…" : line;
            errors.append(lineNo).append(": ").append(clipped).append('\n');
            matched++;
        }
        StringBuilder sb = new StringBuilder("\n\n--- Failure digest ---\n");
        if (matched == 0) {
            sb.append("(no error-looking lines matched; see the tail below)\n");
        } else {
            sb.append("First ").append(matched).append(" of ").append(total)
                    .append(" error-looking lines (line numbers are fetch_result offsets):\n").append(errors);
        }
        int tailStart = Math.max(0, fullOutput.length() - DIGEST_TAIL_CHARS);
        if (tailStart > 0) {
            int nl = fullOutput.indexOf('\n', tailStart);
            if (nl >= 0 && nl + 1 < fullOutput.length()) {
                tailStart = nl + 1;
            }
        }
        sb.append("--- Last ").append(fullOutput.length() - tailStart).append(" chars ---\n")
                .append(fullOutput, tailStart, fullOutput.length());
        return sb.toString();
    }

    /**
     * Validation message for a candidate command, or {@code null} when the command is a
     * single whitelisted build-tool invocation with no shell chaining syntax.
     */
    static String commandViolation(String command) {
        if (command == null || command.isBlank()) {
            return "command is required";
        }
        Matcher metachar = BANNED_SHELL_SYNTAX.matcher(command);
        if (metachar.find()) {
            return "Shell chaining/redirection/substitution syntax is not allowed in the build tool"
                    + " (`" + metachar.group() + "` found) — one build command per call; run separate"
                    + " steps as separate build calls";
        }
        if (buildHead(command) == null) {
            return "Not a recognized build tool invocation. The command head must be one of: "
                    + new TreeSet<>(BuildEnforcerPolicy.BUILD_TOOL_HEADS)
                    + " — e.g. command=\"mvn -pl :module install\"";
        }
        String patternBan = BuildEnforcerPolicy.patternViolation(command);
        if (patternBan != null) {
            return patternBan;
        }
        return null;
    }

    /**
     * The build-tool head of a command: the first token that is not an option, a wrapper
     * prefix, its value, or an environment assignment. Path-prefixed heads
     * ({@code /usr/bin/mvn}, {@code ./gradlew}) are basename'd. {@code null} when none.
     */
    static String buildHead(String command) {
        if (command == null) {
            return null;
        }
        String trimmed = command.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        for (String token : trimmed.split("\\s+")) {
            String lower = token.toLowerCase(Locale.ROOT);
            int slash = lower.lastIndexOf('/');
            String base = slash >= 0 ? lower.substring(slash + 1) : lower;
            if (BuildEnforcerPolicy.BUILD_TOOL_HEADS.contains(base)) {
                return base;
            }
            if (base.startsWith("-") || base.matches("[0-9.]+")
                    || ENV_ASSIGNMENT.matcher(token).matches()
                    || COMMAND_PREFIXES.contains(base)) {
                continue;
            }
            return null;
        }
        return null;
    }
}
