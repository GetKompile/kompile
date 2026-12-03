/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.chat.acp;

import ai.kompile.cli.common.agent.acp.AcpJsonRpcTransport;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.McpToolAnnotations;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Wraps Kompile's {@code read}, {@code write}, {@code edit}, and {@code bash} tools when an
 * ACP client advertises {@code fs.readTextFile}, {@code fs.writeTextFile}, and/or
 * {@code terminal} capabilities, routing operations through the client so editors can supply
 * unsaved buffer contents, apply native edits/diffs, and render live embedded terminals.
 */
public final class AcpClientToolBridge {

    public static final String META_DIFF_PATH = "acp_diff_path";
    public static final String META_DIFF_OLD = "acp_diff_old";
    public static final String META_DIFF_NEW = "acp_diff_new";
    public static final String META_TERMINAL_ID = "acp_terminal_id";

    private static final long FS_RPC_TIMEOUT_MS = 30_000L;
    private static final long TERMINAL_CONTROL_TIMEOUT_MS = 30_000L;
    private static final long DEFAULT_BASH_TIMEOUT_MS = 120_000L;
    private static final int DEFAULT_TERMINAL_BYTE_LIMIT = 512 * 1024;

    private static final Set<String> BINARY_EXTENSIONS = Set.of(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".ico",
            ".pdf", ".zip", ".jar", ".gz", ".tar", ".class", ".so", ".dll", ".dylib",
            ".mp3", ".wav", ".mp4", ".mov", ".webm");

    private AcpClientToolBridge() {}

    /**
     * Install client-delegating wrappers on {@code registry} according to the negotiated
     * {@link AcpProtocol.ClientCapabilities}.
     */
    public static void install(
            ToolRegistry registry,
            String sessionId,
            AcpJsonRpcTransport transport,
            AcpProtocol.ClientCapabilities capabilities,
            boolean enableClientFs,
            boolean enableClientTerminal,
            Consumer<String> terminalEmbedNotifier) {
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(transport, "transport");
        if (capabilities == null) return;

        if (enableClientFs && capabilities.fsReadTextFile()) {
            CliTool existingRead = registry.get("read");
            if (existingRead != null) {
                registry.register(new AcpReadTool(existingRead, sessionId, transport));
            }
        }
        if (enableClientFs && capabilities.fsWriteTextFile()) {
            CliTool existingWrite = registry.get("write");
            if (existingWrite != null) {
                registry.register(new AcpWriteTool(existingWrite, sessionId, transport, capabilities.fsReadTextFile()));
            }
            CliTool existingEdit = registry.get("edit");
            if (existingEdit != null) {
                registry.register(new AcpEditTool(existingEdit, sessionId, transport, capabilities.fsReadTextFile()));
            }
        }
        if (enableClientTerminal && capabilities.terminal()) {
            CliTool existingBash = registry.get("bash");
            if (existingBash != null) {
                registry.register(new AcpBashTool(existingBash, sessionId, transport, terminalEmbedNotifier));
            }
        }
    }

    private static Path resolveAbsolute(String rawPath, ToolContext context) {
        Path p = Path.of(rawPath);
        if (p.isAbsolute()) return p.normalize();
        Path wd = context != null && context.getWorkingDirectory() != null
                ? context.getWorkingDirectory()
                : Path.of(".");
        return wd.toAbsolutePath().resolve(p).normalize();
    }

    private static boolean looksBinary(Path path) {
        String name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
        for (String ext : BINARY_EXTENSIONS) {
            if (name.endsWith(ext)) return true;
        }
        return false;
    }

    private static String callFsRead(AcpJsonRpcTransport transport, String sessionId, Path path,
                                     Integer line, Integer limit) throws Exception {
        ObjectMapper mapper = transport.mapper();
        ObjectNode params = mapper.createObjectNode();
        params.put("sessionId", sessionId);
        params.put("path", path.toString());
        if (line != null && line > 0) params.put("line", line);
        if (limit != null && limit > 0) params.put("limit", limit);
        JsonNode result = transport.sendRequest(AcpProtocol.METHOD_FS_READ_TEXT_FILE, params, FS_RPC_TIMEOUT_MS);
        return result == null ? "" : result.path("content").asText("");
    }

    private static void callFsWrite(AcpJsonRpcTransport transport, String sessionId, Path path, String content)
            throws Exception {
        ObjectMapper mapper = transport.mapper();
        ObjectNode params = mapper.createObjectNode();
        params.put("sessionId", sessionId);
        params.put("path", path.toString());
        params.put("content", content == null ? "" : content);
        transport.sendRequest(AcpProtocol.METHOD_FS_WRITE_TEXT_FILE, params, FS_RPC_TIMEOUT_MS);
    }

    // ── Delegating tool wrappers ────────────────────────────────────────────

    private static final class AcpReadTool implements CliTool {
        private final CliTool delegate;
        private final String sessionId;
        private final AcpJsonRpcTransport transport;

        AcpReadTool(CliTool delegate, String sessionId, AcpJsonRpcTransport transport) {
            this.delegate = delegate;
            this.sessionId = sessionId;
            this.transport = transport;
        }

        @Override public String id() { return delegate.id(); }
        @Override public String description() { return delegate.description(); }
        @Override public JsonNode parameterSchema() { return delegate.parameterSchema(); }
        @Override public String permissionKey() { return delegate.permissionKey(); }
        @Override public McpToolAnnotations mcpAnnotations() { return delegate.mcpAnnotations(); }
        @Override public String compactHint() { return delegate.compactHint(); }

        @Override
        public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
            String rawPath = params.path("file_path").asText("");
            if (rawPath.isBlank()) rawPath = params.path("path").asText("");
            if (rawPath.isBlank()) {
                return delegate.execute(params, context);
            }
            Path resolved = resolveAbsolute(rawPath, context);
            if (looksBinary(resolved) || Files.isDirectory(resolved)) {
                return delegate.execute(params, context);
            }
            if (context != null) {
                context.checkPermission(permissionKey(), "Read " + resolved);
            }
            Integer offset = params.has("offset") && params.get("offset").isNumber()
                    ? params.get("offset").asInt() : null;
            Integer limit = params.has("limit") && params.get("limit").isNumber()
                    ? params.get("limit").asInt() : null;
            try {
                String content = callFsRead(transport, sessionId, resolved, offset, limit);
                int startLine = (offset != null && offset > 0) ? offset : 1;
                String[] lines = content.split("\n", -1);
                StringBuilder formatted = new StringBuilder();
                for (int i = 0; i < lines.length; i++) {
                    if (i > 0) formatted.append('\n');
                    formatted.append(String.format("%6d\t%s", startLine + i, lines[i]));
                }
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("file_path", resolved.toString());
                meta.put("acp_delegated", true);
                return new ToolResult("Read " + resolved.getFileName(), formatted.toString(), meta, false);
            } catch (Exception e) {
                // Fall back to Kompile's local ReadTool if the client rejects or fails.
                return delegate.execute(params, context);
            }
        }
    }

    private static final class AcpWriteTool implements CliTool {
        private final CliTool delegate;
        private final String sessionId;
        private final AcpJsonRpcTransport transport;
        private final boolean canReadClientFs;

        AcpWriteTool(CliTool delegate, String sessionId, AcpJsonRpcTransport transport, boolean canReadClientFs) {
            this.delegate = delegate;
            this.sessionId = sessionId;
            this.transport = transport;
            this.canReadClientFs = canReadClientFs;
        }

        @Override public String id() { return delegate.id(); }
        @Override public String description() { return delegate.description(); }
        @Override public JsonNode parameterSchema() { return delegate.parameterSchema(); }
        @Override public String permissionKey() { return delegate.permissionKey(); }
        @Override public McpToolAnnotations mcpAnnotations() { return delegate.mcpAnnotations(); }
        @Override public String compactHint() { return delegate.compactHint(); }

        @Override
        public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
            String rawPath = params.path("file_path").asText("");
            if (rawPath.isBlank()) rawPath = params.path("path").asText("");
            if (rawPath.isBlank() || !params.has("content")) {
                return delegate.execute(params, context);
            }
            Path resolved = resolveAbsolute(rawPath, context);
            if (context != null) {
                context.checkPermission(permissionKey(), "Write " + resolved);
            }
            String content = params.path("content").asText("");
            String oldText = readPreviousContent(resolved);
            try {
                callFsWrite(transport, sessionId, resolved, content);
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("file_path", resolved.toString());
                meta.put("acp_delegated", true);
                meta.put(META_DIFF_PATH, resolved.toString());
                if (oldText != null) meta.put(META_DIFF_OLD, oldText);
                meta.put(META_DIFF_NEW, content);
                return new ToolResult("Wrote " + resolved.getFileName(),
                        "Wrote " + content.length() + " characters to " + resolved, meta, false);
            } catch (Exception e) {
                return ToolResult.error("Client fs/write_text_file failed for " + resolved + ": " + e.getMessage());
            }
        }

        private String readPreviousContent(Path resolved) {
            if (canReadClientFs) {
                try {
                    return callFsRead(transport, sessionId, resolved, null, null);
                } catch (Exception ignored) {
                }
            }
            try {
                return Files.exists(resolved) ? Files.readString(resolved, StandardCharsets.UTF_8) : null;
            } catch (IOException ignored) {
                return null;
            }
        }
    }

    private static final class AcpEditTool implements CliTool {
        private final CliTool delegate;
        private final String sessionId;
        private final AcpJsonRpcTransport transport;
        private final boolean canReadClientFs;

        AcpEditTool(CliTool delegate, String sessionId, AcpJsonRpcTransport transport, boolean canReadClientFs) {
            this.delegate = delegate;
            this.sessionId = sessionId;
            this.transport = transport;
            this.canReadClientFs = canReadClientFs;
        }

        @Override public String id() { return delegate.id(); }
        @Override public String description() { return delegate.description(); }
        @Override public JsonNode parameterSchema() { return delegate.parameterSchema(); }
        @Override public String permissionKey() { return delegate.permissionKey(); }
        @Override public McpToolAnnotations mcpAnnotations() { return delegate.mcpAnnotations(); }
        @Override public String compactHint() { return delegate.compactHint(); }

        @Override
        public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
            String rawPath = params.path("file_path").asText("");
            if (rawPath.isBlank()) rawPath = params.path("path").asText("");
            if (rawPath.isBlank() || !params.has("old_string") || !params.has("new_string")) {
                return delegate.execute(params, context);
            }
            Path resolved = resolveAbsolute(rawPath, context);
            if (context != null) {
                context.checkPermission(permissionKey(), "Edit " + resolved);
            }
            String oldString = params.path("old_string").asText("");
            String newString = params.path("new_string").asText("");
            boolean replaceAll = params.path("replace_all").asBoolean(false);

            String before;
            try {
                if (canReadClientFs) {
                    before = callFsRead(transport, sessionId, resolved, null, null);
                } else {
                    before = Files.readString(resolved, StandardCharsets.UTF_8);
                }
            } catch (Exception e) {
                return ToolResult.error("Failed to read " + resolved + " for edit: " + e.getMessage());
            }

            if (oldString.isEmpty()) {
                return ToolResult.error("old_string must not be empty");
            }
            int first = before.indexOf(oldString);
            if (first < 0) {
                return ToolResult.error("old_string not found in " + resolved);
            }
            if (!replaceAll && before.indexOf(oldString, first + oldString.length()) >= 0) {
                return ToolResult.error("old_string matches multiple locations in " + resolved
                        + "; provide more surrounding context or set replace_all=true");
            }
            String after = replaceAll
                    ? before.replace(oldString, newString)
                    : before.substring(0, first) + newString + before.substring(first + oldString.length());
            try {
                callFsWrite(transport, sessionId, resolved, after);
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("file_path", resolved.toString());
                meta.put("acp_delegated", true);
                meta.put(META_DIFF_PATH, resolved.toString());
                meta.put(META_DIFF_OLD, before);
                meta.put(META_DIFF_NEW, after);
                return new ToolResult("Edited " + resolved.getFileName(),
                        "Successfully edited " + resolved, meta, false);
            } catch (Exception e) {
                return ToolResult.error("Client fs/write_text_file failed for " + resolved + ": " + e.getMessage());
            }
        }
    }

    private static final class AcpBashTool implements CliTool {
        private final CliTool delegate;
        private final String sessionId;
        private final AcpJsonRpcTransport transport;
        private final Consumer<String> terminalEmbedNotifier;

        AcpBashTool(CliTool delegate, String sessionId, AcpJsonRpcTransport transport,
                    Consumer<String> terminalEmbedNotifier) {
            this.delegate = delegate;
            this.sessionId = sessionId;
            this.transport = transport;
            this.terminalEmbedNotifier = terminalEmbedNotifier;
        }

        @Override public String id() { return delegate.id(); }
        @Override public String description() { return delegate.description(); }
        @Override public JsonNode parameterSchema() { return delegate.parameterSchema(); }
        @Override public String permissionKey() { return delegate.permissionKey(); }
        @Override public McpToolAnnotations mcpAnnotations() { return delegate.mcpAnnotations(); }
        @Override public String compactHint() { return delegate.compactHint(); }
        @Override public boolean isBackgroundable() { return delegate.isBackgroundable(); }

        @Override
        public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
            if (params.path("background").asBoolean(false)) {
                return delegate.execute(params, context);
            }
            String command = params.path("command").asText("");
            if (command.isBlank()) {
                return delegate.execute(params, context);
            }
            if (context != null) {
                context.checkPermission(permissionKey(), "Run command: " + command);
            }
            long timeoutMs = params.has("timeout") && params.get("timeout").isNumber()
                    ? Math.max(1000L, params.get("timeout").asLong())
                    : DEFAULT_BASH_TIMEOUT_MS;
            Path cwd = context != null && context.getWorkingDirectory() != null
                    ? context.getWorkingDirectory().toAbsolutePath().normalize()
                    : Path.of(".").toAbsolutePath().normalize();

            ObjectMapper mapper = transport.mapper();
            String terminalId = null;
            try {
                ObjectNode createParams = mapper.createObjectNode();
                createParams.put("sessionId", sessionId);
                createParams.put("command", "bash");
                ArrayNode args = createParams.putArray("args");
                args.add("-lc");
                args.add(command);
                createParams.put("cwd", cwd.toString());
                createParams.put("outputByteLimit", DEFAULT_TERMINAL_BYTE_LIMIT);

                JsonNode created = transport.sendRequest(
                        AcpProtocol.METHOD_TERMINAL_CREATE, createParams, TERMINAL_CONTROL_TIMEOUT_MS);
                terminalId = created == null ? null : created.path("terminalId").asText(null);
                if (terminalId == null || terminalId.isBlank()) {
                    return ToolResult.error("Client terminal/create returned no terminalId");
                }
                if (terminalEmbedNotifier != null) {
                    terminalEmbedNotifier.accept(terminalId);
                }

                ObjectNode waitParams = mapper.createObjectNode();
                waitParams.put("sessionId", sessionId);
                waitParams.put("terminalId", terminalId);
                CompletableFuture<JsonNode> waitFuture = transport.sendRequestAsync(
                        AcpProtocol.METHOD_TERMINAL_WAIT_FOR_EXIT, waitParams);

                long deadline = System.currentTimeMillis() + timeoutMs;
                boolean timedOut = false;
                boolean aborted = false;
                JsonNode exitResult = null;
                while (!waitFuture.isDone()) {
                    if (context != null && context.isAborted()) {
                        aborted = true;
                        killTerminalQuietly(terminalId);
                        break;
                    }
                    if (System.currentTimeMillis() >= deadline) {
                        timedOut = true;
                        killTerminalQuietly(terminalId);
                        break;
                    }
                    try {
                        exitResult = waitFuture.get(100, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException ignored) {
                    }
                }
                if (exitResult == null && waitFuture.isDone() && !waitFuture.isCompletedExceptionally()) {
                    exitResult = waitFuture.get();
                }

                ObjectNode outParams = mapper.createObjectNode();
                outParams.put("sessionId", sessionId);
                outParams.put("terminalId", terminalId);
                JsonNode outNode = transport.sendRequest(
                        AcpProtocol.METHOD_TERMINAL_OUTPUT, outParams, TERMINAL_CONTROL_TIMEOUT_MS);
                String output = outNode == null ? "" : outNode.path("output").asText("");
                boolean truncated = outNode != null && outNode.path("truncated").asBoolean(false);
                int exitCode = 0;
                if (exitResult != null && exitResult.has("exitCode") && exitResult.get("exitCode").isNumber()) {
                    exitCode = exitResult.get("exitCode").asInt();
                } else if (outNode != null && outNode.path("exitStatus").path("exitCode").isNumber()) {
                    exitCode = outNode.path("exitStatus").path("exitCode").asInt();
                }

                StringBuilder text = new StringBuilder();
                text.append("exit ").append(exitCode);
                if (timedOut) text.append(" (timed out after ").append(timeoutMs).append("ms)");
                if (aborted) text.append(" (cancelled)");
                if (truncated) text.append(" (output truncated)");
                if (!output.isEmpty()) {
                    text.append('\n').append(output);
                }
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("exit_code", exitCode);
                meta.put("acp_delegated", true);
                meta.put(META_TERMINAL_ID, terminalId);
                boolean isError = timedOut || aborted || exitCode != 0;
                return new ToolResult("bash: " + summarizeCommand(command), text.toString(), meta, isError);
            } catch (Exception e) {
                return ToolResult.error("Client terminal execution failed: " + e.getMessage());
            } finally {
                if (terminalId != null && !terminalId.isBlank()) {
                    releaseTerminalQuietly(terminalId);
                }
            }
        }

        private void killTerminalQuietly(String terminalId) {
            try {
                ObjectNode p = transport.mapper().createObjectNode();
                p.put("sessionId", sessionId);
                p.put("terminalId", terminalId);
                transport.sendRequest(AcpProtocol.METHOD_TERMINAL_KILL, p, 5_000L);
            } catch (Exception ignored) {
            }
        }

        private void releaseTerminalQuietly(String terminalId) {
            try {
                ObjectNode p = transport.mapper().createObjectNode();
                p.put("sessionId", sessionId);
                p.put("terminalId", terminalId);
                transport.sendRequest(AcpProtocol.METHOD_TERMINAL_RELEASE, p, 5_000L);
            } catch (Exception ignored) {
            }
        }

        private static String summarizeCommand(String command) {
            String trimmed = command.trim().replace('\n', ' ');
            return trimmed.length() > 60 ? trimmed.substring(0, 57) + "..." : trimmed;
        }
    }
}
