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
                + "syntax are rejected. Run the `build_provenance` tool to list or record entries.";
    }

    @Override
    public String compactHint() {
        return "build: run a whitelisted build tool with provenance — {\"command\": \"mvn -pl :module install\", "
                + "\"description\": \"what and why\", \"timeout_seconds\": N}; banned through bash/process "
                + "by the build enforcer; see build_provenance for records.";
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

        ProcessManager.ProcessResult result = ProcessManager.executeInterruptibly(
                command, workDir, timeout * 1000, context::isAborted, liveOutput);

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
        record.put("outputTruncated", result.isOutputTruncated());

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
        meta.put("buildTool", head);
        meta.put("provenanceId", provenanceId);
        meta.put("provenanceSaved", provenanceSaved);

        String output = result.getOutput();
        String title = "build: " + command;
        if (provenanceWarning != null) {
            output = provenanceWarning + "\n" + output;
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
