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

package ai.kompile.cli.main.chat.mcp;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.main.chat.TranscriptLogScope;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.CliProcessLauncher;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared support for generating MCP configs and launching the CLI stdio MCP server.
 *
 * <p>When a running kompile-app exposes MCP over SSE we prefer that endpoint so
 * agents receive server-side tools. If no running server is available, we fall
 * back to the CLI's own stdio MCP server hosted by {@code kompile mcp-stdio}.</p>
 */
public final class McpToolInjectionSupport {

    private static final ObjectMapper OBJECT_MAPPER = JsonUtils.standardMapper();
    private static final String SERVER_NAME = "kompile";

    private McpToolInjectionSupport() {}

    /**
     * Create the preferred MCP config for an external agent.
     * Prefers a live SSE endpoint when available, otherwise falls back to the
     * CLI stdio MCP server.
     */
    public static McpConfig createPreferredConfig(Path workingDir, String sseUrl) throws IOException {
        if (sseUrl != null && !sseUrl.isBlank()) {
            return createSseConfig(sseUrl);
        }
        return createStdioConfig(workingDir);
    }

    /**
     * Create an MCP config that launches the CLI stdio server.
     */
    public static McpConfig createStdioConfig(Path workingDir) throws IOException {
        CliLauncher launcher = findCliLauncher();
        if (launcher == null) {
            return null;
        }

        Path normalizedWorkingDir = normalizeWorkingDir(workingDir);
        ObjectNode root = OBJECT_MAPPER.createObjectNode();
        ObjectNode server = root.putObject("mcpServers").putObject(SERVER_NAME);
        server.put("command", launcher.command());

        String transcriptId = TranscriptLogScope.currentTranscriptId();
        if (transcriptId != null) {
            server.putObject("env").put(
                    TranscriptLogScope.TRANSCRIPT_ID_ENV, transcriptId);
        }

        ArrayNode args = server.putArray("args");
        for (String arg : launcher.buildArgs(normalizedWorkingDir, transcriptId)) {
            args.add(arg);
        }

        server.put("cwd", normalizedWorkingDir.toString());
        // Workflow team identity rides in the env block so the child MCP server's
        // delegation tools enforce the same team as the parent chat. The child's
        // ToolContext never reads participant identity from tool arguments.
        // Source is the harness-owned session context: a JVM cannot mutate its own
        // process environment, so a top-level chat lead carries the team there and
        // a delegated child (which did inherit real env values) forwards them.
        putEnvironment(server, "env", launcher.workflowEnvironment());
        return writeConfig(root, "kompile-cli stdio", "stdio");
    }

    /**
     * Adds {@code values} to a server entry's environment object, creating the object once.
     * Calling {@code putObject} per value replaces the object each time, so only the last
     * value would survive (a workflow identity without its workflow name enforces nothing).
     */
    static void putEnvironment(ObjectNode server, String field, Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        JsonNode existing = server.get(field);
        ObjectNode environment = existing instanceof ObjectNode object ? object : server.putObject(field);
        values.forEach(environment::put);
    }

    /**
     * Build a direct process command for starting the CLI stdio MCP server.
     */
    public static List<String> buildStdioServerProcessCommand(Path workingDir) {
        CliLauncher launcher = findCliLauncher();
        if (launcher == null) {
            return null;
        }

        Path normalizedWorkingDir = normalizeWorkingDir(workingDir);
        List<String> command = new ArrayList<>();
        command.add(launcher.command());
        command.addAll(launcher.buildArgs(
                normalizedWorkingDir, TranscriptLogScope.currentTranscriptId()));
        return command;
    }

    /**
     * Re-executes the installed CLI through its native binary or executable JAR ABI.
     * Development classpaths are deliberately not accepted.
     */
    public static List<String> buildCliProcessCommand(List<String> arguments) {
        CliLauncher launcher = findCliLauncher();
        if (launcher == null) {
            return null;
        }
        List<String> command = new ArrayList<>();
        command.add(launcher.command());
        command.addAll(launcher.prefixArgs());
        if (arguments != null) {
            command.addAll(arguments);
        }
        return command;
    }

    private static McpConfig createSseConfig(String sseUrl) throws IOException {
        ObjectNode root = OBJECT_MAPPER.createObjectNode();
        ObjectNode server = root.putObject("mcpServers").putObject(SERVER_NAME);
        server.put("url", sseUrl);
        server.put("transport", "sse");
        return writeConfig(root, sseUrl, "sse");
    }

    private static McpConfig writeConfig(ObjectNode root, String displayTarget, String transport) throws IOException {
        Path configPath = SessionTmpPaths.createTempFile("kompile-mcp-", ".json");
        Files.writeString(configPath, OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        configPath.toFile().deleteOnExit();
        return new McpConfig(configPath.toString(), displayTarget, transport);
    }

    static CliLauncher findCliLauncher() {
        CliProcessLauncher.Launcher launcher = CliProcessLauncher.find();
        if (launcher == null) return null;
        if (launcher.prefixArgs().contains("-jar")) {
            Path wrapper = KompileHome.installDirectory().toPath()
                    .resolve("bin").resolve("kompile").toAbsolutePath().normalize();
            if (!Files.isExecutable(wrapper)) {
                // A direct java -jar child bypasses the wrapper's pre-main stderr and
                // HotSpot ErrorFile routing. Do not silently launch an unobservable MCP.
                return null;
            }
            return new CliLauncher(wrapper.toString(), List.of());
        }
        return new CliLauncher(launcher.command(), launcher.prefixArgs());
    }

    /**
     * Normalizes the executable reported by {@link ProcessHandle}. Linux appends
     * {@code " (deleted)"} when a running native executable has been replaced on disk. Passing
     * that diagnostic suffix to a child as its command makes an otherwise healthy stdio MCP
     * server impossible to launch. Reuse the replacement path only when it is executable; all
     * other stale or malformed values fall through to the executable-JAR launcher.
     */
    static String normalizeCurrentCommand(String command) {
        return CliProcessLauncher.normalizeCurrentCommand(command);
    }

    private static Path normalizeWorkingDir(Path workingDir) {
        Path resolved = workingDir != null ? workingDir : Path.of(System.getProperty("user.dir"));
        return resolved.toAbsolutePath().normalize();
    }

    static record CliLauncher(String command, List<String> prefixArgs, Map<String, String> environment) {
        CliLauncher(String command, List<String> prefixArgs) {
            this(command, prefixArgs, null);
        }

        /**
         * This launcher with its MCP server running under {@code environment}'s workflow
         * identity (a delegated agent's) instead of this process's own. {@code null} keeps
         * this process's identity.
         */
        CliLauncher withWorkflowEnvironment(Map<String, String> environment) {
            return environment == null ? this : new CliLauncher(command, prefixArgs,
                    Collections.unmodifiableMap(new LinkedHashMap<>(environment)));
        }

        List<String> buildArgs(Path workingDir) {
            return buildArgs(workingDir, TranscriptLogScope.currentTranscriptId());
        }

        /**
         * The stdio server's arguments naming no working directory or transcript: the server
         * runs in its own working directory and takes its transcript from its environment.
         */
        List<String> serverArgs() {
            List<String> args = new ArrayList<>(prefixArgs);
            args.add("mcp-stdio");
            return args;
        }

        List<String> buildArgs(Path workingDir, String transcriptId) {
            List<String> args = new ArrayList<>(prefixArgs);
            args.add("mcp-stdio");
            args.add("--work-dir");
            args.add(workingDir.toString());
            if (transcriptId != null && !transcriptId.isBlank()) {
                args.add("--transcript-id");
                args.add(transcriptId.trim());
            }
            return args;
        }

        /**
         * Extra env for the child MCP server carrying the active workflow team: the
         * identity this launcher was given for a delegated agent, else the harness-owned
         * session context (chat lead) with inherited env as fallback (delegated child).
         */
        Map<String, String> workflowEnvironment() {
            return environment != null ? environment : WorkflowSessionContext.inheritableEnvironment();
        }
    }

    public record McpConfig(String path, String displayTarget, String transport) {}

    // ── Public accessors for persistent config writers ─────────────────────

    /**
     * Returns the command of the resolved CLI launcher, or {@code null} when no
     * launcher can be found. Callers that need the full argument list should also
     * call {@link #findCliLauncherArgs(Path)}.
     *
     * <p>This is an additive helper that exposes the package-private {@link CliLauncher}
     * for use by classes outside this package (e.g. {@code InitAgentProvisioner}).</p>
     */
    public static String findCliLauncherCommand() {
        CliLauncher l = findCliLauncher();
        return l == null ? null : l.command();
    }

    /**
     * Returns the full argument list for the CLI stdio MCP server, resolved for the
     * given working directory.  Returns {@code null} when no launcher is available.
     */
    public static List<String> findCliLauncherArgs(Path workingDir) {
        CliLauncher l = findCliLauncher();
        if (l == null) return null;
        return l.buildArgs(normalizeWorkingDir(workingDir));
    }
}
