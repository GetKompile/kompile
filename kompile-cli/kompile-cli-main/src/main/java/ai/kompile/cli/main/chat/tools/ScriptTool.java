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
import ai.kompile.cli.main.chat.render.ProcessManager;
import ai.kompile.cli.main.chat.scripts.ScriptConfig;
import ai.kompile.cli.main.chat.scripts.ScriptRegistry;
import ai.kompile.cli.main.coordination.VerificationLedger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Run a registered script component by name. The declared interpreter executes the
 * registered source with caller arguments — the sanctioned execution path the script
 * enforcer points at instead of ad-hoc {@code python3 -c …} / {@code node -e …} shell work.
 *
 * <p>Execution goes through {@link ProcessManager} (live output, abort, timeout, bounded
 * capture) in the project working directory. Arguments are shell-quoted; the script itself
 * is registry-controlled, so neither side can inject shell syntax.</p>
 */
public final class ScriptTool implements CliTool {

    private static final ObjectMapper OM = JsonUtils.standardMapper();
    private static final int MAX_TIMEOUT_SECONDS = 3600;

    @Override
    public String id() { return "script"; }

    @Override
    public String description() {
        return "Run a registered script component by name (see script_manager). "
                + "Executes the script's declared interpreter against its stored source with your args, "
                + "in the project working directory. Args is a JSON array of strings. "
                + "This is the sanctioned path for reusable programming-language work — "
                + "one-off interpreter execution via bash is banned by the script enforcer.";
    }

    @Override
    public String compactHint() {
        return "script: run a registered script — {\"name\": \"<script>\", \"args\": [..], \"timeout_seconds\": N}; "
                + "list registered scripts with script_manager action=list_scripts.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = OM.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("name").put("type", "string")
                .put("description", "Registered script name (script_manager list_scripts)");
        ObjectNode args = props.putObject("args");
        args.put("type", "array");
        args.put("description", "Positional arguments passed to the script");
        args.putObject("items").put("type", "string");
        props.putObject("timeout_seconds").put("type", "integer")
                .put("description", "Override the manifest timeout for this run (seconds, max 3600)");
        props.putObject("description").put("type", "string")
                .put("description", "Brief description of what this run does");
        props.putObject("no_cache").put("type", "boolean")
                .put("description", "Skip the verification cache and really run, even for a "
                        + "cache_results script whose inputs are unchanged (default false)");
        schema.putArray("required").add("name");
        return schema;
    }

    @Override
    public String permissionKey() { return "script"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.DESTRUCTIVE; }

    @Override
    public boolean isBackgroundable() { return true; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return ToolResult.error("name is required");
        }
        context.checkPermission(permissionKey(), "Run registered script: " + name);

        ScriptRegistry registry = new ScriptRegistry(context.getWorkingDirectory());
        ScriptRegistry.ScriptRef ref = registry.resolve(name).orElse(null);
        if (ref == null) {
            return ToolResult.error("No registered script named '" + name
                    + "'. Register one with script_manager create_script (list_scripts shows what exists).");
        }
        ScriptConfig config = ref.config();

        List<String> args = new java.util.ArrayList<>();
        JsonNode argsNode = params.path("args");
        if (argsNode.isArray()) {
            argsNode.forEach(arg -> args.add(arg.isTextual() ? arg.asText() : arg.toString()));
        }

        int timeout = config.effectiveTimeoutSeconds();
        if (params.has("timeout_seconds") && params.path("timeout_seconds").isInt()) {
            timeout = Math.min(params.path("timeout_seconds").asInt(), MAX_TIMEOUT_SECONDS);
        }
        timeout = Math.max(1, timeout);

        Path workDir = context.getWorkingDirectory();

        // E10: memoize green runs of pure verification scripts (opt-in via
        // cache_results=true in the manifest). Same source, args, and unchanged file
        // inputs answer from the ledger instead of re-running the check.
        String scriptContent;
        try {
            scriptContent = Files.readString(ref.scriptFile());
        } catch (IOException unreadable) {
            return ToolResult.error("Could not read script source '" + name + "': " + unreadable.getMessage());
        }
        String desc = params.path("description").asText("").trim();
        String title = desc.isEmpty() ? "script: " + name : desc;

        String contentHash = VerificationLedger.hashScriptContent(scriptContent);
        boolean noCache = params.path("no_cache").asBoolean(false);
        if (config.cachesResults() && !noCache) {
            Map<String, String> fileInputs = fileInputFingerprints(workDir, args);
            VerificationLedger.Cached cached = VerificationLedger.lookup(
                    workDir, name, contentHash, args, fileInputs, VerificationLedger.DEFAULT_TTL_SECONDS);
            if (cached.hit()) {
                String runId = saveRunRecord(
                        workDir, context.getSessionId(), ref, args, desc,
                        "cached", 0, 0L, true, cached.priorRuns(), cached.ageSeconds(),
                        cached.output(), false);
                Map<String, Object> cachedMeta = new LinkedHashMap<>();
                cachedMeta.put("cached", true);
                cachedMeta.put("priorRuns", cached.priorRuns());
                cachedMeta.put("ageSeconds", cached.ageSeconds());
                cachedMeta.put("script", name);
                if (runId != null) {
                    cachedMeta.put("runId", runId);
                }
                return ToolResult.success("script: " + name + " [cached]",
                        VerificationLedger.marker(cached) + "\n\n" + cached.output(), cachedMeta);
            }
        }

        String command = buildCommand(config.interpreter(), ref.scriptFile().toString(), args);
        Consumer<String> liveOutput = context.getOutputConsumer();

        ProcessManager.ProcessResult result = ProcessManager.executeInterruptibly(
                command, workDir, timeout * 1000, context::isAborted, liveOutput,
                SessionTmpPaths.tmpEnvironment(context.getSessionId()));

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

        String output = result.getOutput();
        String runId = saveRunRecord(
                workDir, context.getSessionId(), ref, args, desc,
                status, result.getExitCode(), result.getDurationMs(), false, null, null,
                output, result.isOutputTruncated());

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("exitCode", result.getExitCode());
        meta.put("durationMs", result.getDurationMs());
        meta.put("truncated", result.isOutputTruncated());
        meta.put("script", name);
        meta.put("interpreter", config.interpreter());
        if (runId != null) {
            meta.put("runId", runId);
        }

        if (config.cachesResults() && !noCache && !result.isAborted()
                && !result.isTimedOut() && result.getExitCode() == 0) {
            VerificationLedger.record(workDir, name, contentHash, args,
                    fileInputFingerprints(workDir, args), result.getExitCode(), output,
                    CACHED_OUTPUT_CAP);
        }
        if (result.isAborted()) {
            return ToolResult.success(title, "[Aborted]\n" + output, meta);
        }
        if (result.isTimedOut()) {
            return new ToolResult(title, "timed out after " + timeout + "s\n" + output, meta, true);
        }
        if (result.getExitCode() != 0) {
            return new ToolResult(title, "exited with code " + result.getExitCode() + "\n" + output, meta, true);
        }
        return ToolResult.success(title, output, meta);
    }

    /** Single-quote every argv element so the ProcessManager bash -c wrapper sees literal words. */
    static String buildCommand(String interpreter, String scriptFile, List<String> args) {
        StringBuilder sb = new StringBuilder(shellQuote(interpreter))
                .append(' ')
                .append(shellQuote(scriptFile));
        for (String arg : args) {
            sb.append(' ').append(shellQuote(arg));
        }
        return sb.toString();
    }

    /** How much of a green run's output is worth persisting in the verification ledger. */
    static final int CACHED_OUTPUT_CAP = 8 * 1024;

    /**
     * Fingerprints every arg that names an existing file under the working directory
     * (size + mtime). These are the inputs a pure check reads; one changed file must
     * invalidate the cached verdict. Args that are not files are simply not keyed.
     */
    static Map<String, String> fileInputFingerprints(Path workDir, List<String> args) {
        Map<String, String> inputs = new LinkedHashMap<>();
        for (String arg : args == null ? List.<String>of() : args) {
            if (arg == null || arg.isBlank() || arg.startsWith("-")) continue;
            Path candidate;
            try {
                candidate = workDir.resolve(arg).normalize();
            } catch (RuntimeException invalidPath) {
                continue;
            }
            if (!candidate.startsWith(workDir) || !Files.isRegularFile(candidate)) continue;
            try {
                inputs.put(candidate.toString(),
                        Files.size(candidate) + ":"
                                + Files.getLastModifiedTime(candidate).toMillis());
            } catch (IOException unreadable) {
                inputs.put(candidate.toString(), "unreadable");
            }
        }
        return inputs;
    }

    private static String saveRunRecord(
            Path workDir,
            String sessionId,
            ScriptRegistry.ScriptRef ref,
            List<String> args,
            String description,
            String status,
            int exitCode,
            long durationMs,
            boolean cached,
            Integer priorRuns,
            Long ageSeconds,
            String output,
            boolean truncated) {
        try {
            String runId = ScriptRunStore.newId();
            Map<String, Object> revision = ScriptRunStore.revision(workDir);
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("id", runId);
            record.put("timestamp", Instant.now().toString());
            record.put("scriptName", ref.config().name());
            record.put("interpreter", ref.config().interpreter());
            record.put("scope", ref.projectScope() ? "project" : "user");
            record.put("scriptFile", ref.scriptFile().toString());
            record.put("args", List.copyOf(args));
            if (description != null && !description.isEmpty()) {
                record.put("description", description);
            } else if (ref.config().description() != null && !ref.config().description().isBlank()) {
                record.put("description", ref.config().description());
            }
            if (sessionId != null && !sessionId.isBlank()) {
                record.put("sessionId", sessionId);
            }
            record.put("source", cached ? "verification-ledger-hit" : "script-tool");
            if (revision.get("commit") != null) {
                record.put("commit", revision.get("commit"));
                record.put("commitShort", revision.get("commitShort"));
            }
            if (revision.get("branch") != null) {
                record.put("branch", revision.get("branch"));
            }
            record.put("exitCode", exitCode);
            record.put("durationMs", durationMs);
            record.put("status", status);
            record.put("cached", cached);
            if (priorRuns != null) {
                record.put("priorRuns", priorRuns);
            }
            if (ageSeconds != null) {
                record.put("ageSeconds", ageSeconds);
            }
            String safeOut = output == null ? "" : output;
            record.put("outputChars", safeOut.length());
            record.put("outputTruncated", truncated);
            if (!safeOut.isEmpty()) {
                record.put("outputPreview", ScriptRunStore.boundPreview(safeOut));
            }
            ScriptRunStore.save(workDir, record);
            return runId;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
