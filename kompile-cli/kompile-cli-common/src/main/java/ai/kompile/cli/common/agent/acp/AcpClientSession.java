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
package ai.kompile.cli.common.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Generic Agent Client Protocol (ACP) v1 client session capable of driving any ACP-speaking
 * coding agent subprocess over newline-delimited JSON-RPC 2.0 on stdio.
 *
 * <p>Supports the full ACP v1 client lifecycle: {@code initialize}, {@code authenticate},
 * {@code session/new}, {@code session/load}, {@code session/resume}, {@code session/list},
 * {@code session/close}, {@code session/delete}, {@code session/set_mode},
 * {@code session/set_config_option}, {@code session/prompt}, and {@code session/cancel}, as
 * well as servicing Agent -> Client callbacks ({@code session/request_permission},
 * {@code fs/read_text_file}, {@code fs/write_text_file}, and {@code terminal/*}).
 */
public final class AcpClientSession implements AutoCloseable {

    private static final long START_TIMEOUT_MS = 60_000L;
    private static final long SESSION_TIMEOUT_MS = 120_000L;
    private static final long CONTROL_TIMEOUT_MS = 30_000L;
    private static final long CANCEL_GRACE_MS = 10_000L;
    private static final int MAX_DIAGNOSTIC_CHARS = 4096;

    public static final class NotStartedException extends Exception {
        public NotStartedException(String message) { super(message); }
        public NotStartedException(String message, Throwable cause) { super(message, cause); }
    }

    public static final class TurnFailedException extends Exception {
        public enum Kind { FAILED, CANCELLED, TIMED_OUT }

        private final Kind kind;

        public TurnFailedException(Kind kind, String message) {
            super(message);
            this.kind = kind;
        }

        public TurnFailedException(Kind kind, String message, Throwable cause) {
            super(message, cause);
            this.kind = kind;
        }

        public Kind kind() { return kind; }
    }

    public record Launch(
            String command,
            List<String> args,
            Path workingDirectory,
            Map<String, String> environment,
            List<AcpProtocol.McpServerConfig> mcpServers,
            AcpProtocol.ClientCapabilities clientCapabilities,
            AcpProtocol.ImplementationInfo clientInfo,
            AcpClientHandlers.PermissionHandler permissionHandler,
            AcpClientHandlers.FileSystemHandler fileSystemHandler,
            AcpClientHandlers.TerminalHandler terminalHandler,
            String authMethodId) {

        public Launch {
            Objects.requireNonNull(command, "command");
            args = args == null ? List.of() : List.copyOf(args);
            workingDirectory = workingDirectory == null
                    ? Path.of(".").toAbsolutePath().normalize()
                    : workingDirectory.toAbsolutePath().normalize();
            environment = environment == null ? Map.of() : Map.copyOf(environment);
            mcpServers = mcpServers == null ? List.of() : List.copyOf(mcpServers);
            clientCapabilities = clientCapabilities == null
                    ? new AcpProtocol.ClientCapabilities(
                            fileSystemHandler != null,
                            fileSystemHandler != null,
                            terminalHandler != null)
                    : clientCapabilities;
            clientInfo = clientInfo == null
                    ? new AcpProtocol.ImplementationInfo("kompile", "Kompile CLI", "1.0.0")
                    : clientInfo;
            permissionHandler = permissionHandler == null
                    ? AcpClientHandlers.policyPermissionHandler(true)
                    : permissionHandler;
        }

        public String identity() {
            StringBuilder sb = new StringBuilder();
            sb.append(command).append('\0');
            for (String a : args) sb.append(a).append('\0');
            sb.append(workingDirectory).append('\0');
            TreeMap<String, String> sorted = new TreeMap<>(environment);
            for (Map.Entry<String, String> e : sorted.entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue()).append('\0');
            }
            sb.append(clientCapabilities.fsReadTextFile()).append(',')
                    .append(clientCapabilities.fsWriteTextFile()).append(',')
                    .append(clientCapabilities.terminal());
            return sb.toString();
        }
    }

    public record TurnResult(
            String sessionId,
            String text,
            String stopReason,
            long durationMs,
            long inputTokens,
            long outputTokens,
            long cacheReadTokens,
            long cacheWriteTokens,
            long thoughtTokens) {}

    public record SessionListPage(List<AcpProtocol.SessionInfo> sessions, String nextCursor) {
        public SessionListPage {
            sessions = sessions == null ? List.of() : List.copyOf(sessions);
        }
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final Object lifecycle = new Object();

    private volatile RunningProcess running;
    private volatile String launchIdentity;
    private volatile String sessionId;
    private volatile AcpProtocol.ImplementationInfo agentInfo =
            new AcpProtocol.ImplementationInfo("", "", "");
    private volatile AcpProtocol.AgentCapabilities agentCapabilities = AcpProtocol.AgentCapabilities.EMPTY;
    private volatile List<AcpProtocol.SessionMode> availableModes = List.of();
    private volatile String currentModeId;
    private volatile List<AcpProtocol.ConfigOption> configOptions = List.of();
    private volatile List<AcpProtocol.AvailableCommand> availableCommands = List.of();
    private volatile List<String> skippedMcpServers = List.of();

    // Per-turn state
    private final StringBuilder turnText = new StringBuilder();
    private final Set<String> announcedTools = ConcurrentHashMap.newKeySet();
    private final Set<String> settledTools = ConcurrentHashMap.newKeySet();
    private final Map<String, String> toolNames = new ConcurrentHashMap<>();
    private final Map<String, String> toolInputs = new ConcurrentHashMap<>();
    private volatile Consumer<AcpEvent> eventListener;
    private volatile Consumer<AcpSessionUpdate> updateListener;
    private volatile RuntimeException listenerFailure;

    public AcpClientSession() {}

    /**
     * Start the ACP agent process (or reuse an already-running process with the same launch
     * identity) and open, resume, or load a session.
     *
     * @param launch            process + capability launch configuration
     * @param existingSessionId existing session ID to resume/load, or null for {@code session/new}
     * @param replayHistory     when {@code existingSessionId} is non-null, prefer {@code session/load}
     *                          (replaying history) if true, or {@code session/resume} if false
     * @return the active ACP session ID
     */
    public String open(Launch launch, String existingSessionId, boolean replayHistory)
            throws NotStartedException {
        Objects.requireNonNull(launch, "launch");
        synchronized (lifecycle) {
            ensureStarted(launch);
            if (existingSessionId != null && existingSessionId.equals(sessionId)) {
                return sessionId;
            }
            openSession(launch, existingSessionId, replayHistory);
            return sessionId;
        }
    }

    public String open(Launch launch, String existingSessionId) throws NotStartedException {
        return open(launch, existingSessionId, false);
    }

    /** Reset the current session ID without stopping the underlying ACP server process. */
    public void forgetSession() {
        synchronized (lifecycle) {
            sessionId = null;
            availableModes = List.of();
            currentModeId = null;
            configOptions = List.of();
            availableCommands = List.of();
        }
    }

    public boolean isRunning() {
        RunningProcess p = running;
        return p != null && p.process.isAlive() && !p.transport.isClosed();
    }

    public Process process() {
        RunningProcess p = running;
        return p == null ? null : p.process;
    }

    public String sessionId() { return sessionId; }
    public AcpProtocol.ImplementationInfo agentInfo() { return agentInfo; }
    public AcpProtocol.AgentCapabilities agentCapabilities() { return agentCapabilities; }
    public List<AcpProtocol.SessionMode> availableModes() { return availableModes; }
    public String currentModeId() { return currentModeId; }
    public List<AcpProtocol.ConfigOption> configOptions() { return configOptions; }
    public List<AcpProtocol.AvailableCommand> availableCommands() { return availableCommands; }
    public List<String> skippedMcpServers() { return skippedMcpServers; }

    public void setUpdateListener(Consumer<AcpSessionUpdate> listener) {
        this.updateListener = listener;
    }

    public void setMode(String modeId) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(modeId, "modeId");
        RunningProcess p = requireRunning();
        String sid = requireSession();
        ObjectNode params = mapper.createObjectNode();
        params.put("sessionId", sid);
        params.put("modeId", modeId);
        p.transport.sendRequest(AcpProtocol.METHOD_SESSION_SET_MODE, params, CONTROL_TIMEOUT_MS);
        currentModeId = modeId;
    }

    public List<AcpProtocol.ConfigOption> setConfigOption(String configId, String value)
            throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(configId, "configId");
        Objects.requireNonNull(value, "value");
        RunningProcess p = requireRunning();
        String sid = requireSession();
        ObjectNode params = mapper.createObjectNode();
        params.put("sessionId", sid);
        params.put("configId", configId);
        params.put("value", value);
        JsonNode result = p.transport.sendRequest(
                AcpProtocol.METHOD_SESSION_SET_CONFIG_OPTION, params, CONTROL_TIMEOUT_MS);
        if (result != null && result.has("configOptions")) {
            configOptions = AcpProtocol.ConfigOption.listFromJson(result.get("configOptions"));
        }
        return configOptions;
    }

    public SessionListPage listSessions(Path cwdFilter, String cursor)
            throws IOException, InterruptedException, TimeoutException {
        RunningProcess p = requireRunning();
        ObjectNode params = mapper.createObjectNode();
        if (cwdFilter != null) {
            params.put("cwd", cwdFilter.toAbsolutePath().normalize().toString());
        }
        if (cursor != null && !cursor.isBlank()) {
            params.put("cursor", cursor);
        }
        JsonNode result = p.transport.sendRequest(AcpProtocol.METHOD_SESSION_LIST, params, CONTROL_TIMEOUT_MS);
        List<AcpProtocol.SessionInfo> sessions = new ArrayList<>();
        if (result != null && result.path("sessions").isArray()) {
            for (JsonNode item : result.get("sessions")) {
                AcpProtocol.SessionInfo info = AcpProtocol.SessionInfo.fromJson(item);
                if (info != null) sessions.add(info);
            }
        }
        String nextCursor = result == null ? null : result.path("nextCursor").asText(null);
        return new SessionListPage(sessions, nextCursor);
    }

    public void closeSession() throws IOException, InterruptedException, TimeoutException {
        RunningProcess p = running;
        String sid = sessionId;
        if (p == null || sid == null) return;
        if (agentCapabilities.closeSession()) {
            ObjectNode params = mapper.createObjectNode();
            params.put("sessionId", sid);
            p.transport.sendRequest(AcpProtocol.METHOD_SESSION_CLOSE, params, CONTROL_TIMEOUT_MS);
        }
        forgetSession();
    }

    public void deleteSession(String targetSessionId) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(targetSessionId, "targetSessionId");
        RunningProcess p = requireRunning();
        ObjectNode params = mapper.createObjectNode();
        params.put("sessionId", targetSessionId);
        p.transport.sendRequest(AcpProtocol.METHOD_SESSION_DELETE, params, CONTROL_TIMEOUT_MS);
        if (targetSessionId.equals(sessionId)) {
            forgetSession();
        }
    }

    /**
     * Send one {@code session/prompt} turn and stream updates until completion, cancellation, or error.
     * {@code timeoutMs <= 0} means no time limit (the default for interactive/LLM turns).
     */
    public TurnResult prompt(String text,
                             List<AcpContent> attachments,
                             Consumer<AcpEvent> onEvent,
                             Consumer<AcpSessionUpdate> onUpdate,
                             BooleanSupplier cancelled,
                             long timeoutMs) throws TurnFailedException {
        RunningProcess p;
        String sid;
        synchronized (lifecycle) {
            p = running;
            sid = sessionId;
        }
        if (p == null || sid == null || !isRunning()) {
            throw new TurnFailedException(TurnFailedException.Kind.FAILED, "ACP session is not open");
        }
        BooleanSupplier cancelCheck = cancelled == null ? () -> false : cancelled;
        synchronized (turnText) {
            turnText.setLength(0);
        }
        announcedTools.clear();
        settledTools.clear();
        toolNames.clear();
        toolInputs.clear();
        listenerFailure = null;
        eventListener = onEvent;
        Consumer<AcpSessionUpdate> priorUpdate = updateListener;
        if (onUpdate != null) {
            updateListener = onUpdate;
        }

        long startMs = System.currentTimeMillis();
        ObjectNode params = mapper.createObjectNode();
        params.put("sessionId", sid);
        ArrayNode blocks = params.putArray("prompt");
        if (text != null && !text.isEmpty()) {
            ObjectNode textBlock = blocks.addObject();
            textBlock.put("type", "text");
            textBlock.put("text", text);
        }
        if (attachments != null) {
            for (AcpContent attachment : attachments) {
                if (attachment instanceof AcpContent.Image image) {
                    if (!agentCapabilities.promptImage()) {
                        throw new TurnFailedException(TurnFailedException.Kind.FAILED,
                                "ACP agent does not advertise image prompt capability");
                    }
                    ObjectNode b = blocks.addObject();
                    b.put("type", "image");
                    b.put("mimeType", image.mimeType());
                    b.put("data", image.base64Data());
                } else if (attachment instanceof AcpContent.TextResource res) {
                    if (agentCapabilities.promptEmbeddedContext()) {
                        ObjectNode b = blocks.addObject();
                        b.put("type", "resource");
                        ObjectNode r = b.putObject("resource");
                        r.put("uri", res.uri());
                        if (res.mimeType() != null && !res.mimeType().isBlank()) {
                            r.put("mimeType", res.mimeType());
                        }
                        r.put("text", res.text());
                    } else {
                        ObjectNode b = blocks.addObject();
                        b.put("type", "text");
                        b.put("text", "Resource " + res.uri() + ":\n" + res.text());
                    }
                }
            }
        }
        if (blocks.isEmpty()) {
            ObjectNode empty = blocks.addObject();
            empty.put("type", "text");
            empty.put("text", "");
        }

        try {
            CompletableFuture<JsonNode> future = p.transport.sendRequestAsync(
                    AcpProtocol.METHOD_SESSION_PROMPT, params);
            long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : Long.MAX_VALUE;
            boolean cancelSent = false;
            long cancelDeadline = Long.MAX_VALUE;
            while (!future.isDone()) {
                if (!cancelSent && (cancelCheck.getAsBoolean() || listenerFailure != null)) {
                    cancelSent = true;
                    cancelDeadline = System.currentTimeMillis() + CANCEL_GRACE_MS;
                    sendCancelQuietly(p, sid);
                }
                if (!cancelSent && System.currentTimeMillis() >= deadline) {
                    sendCancelQuietly(p, sid);
                    throw new TurnFailedException(TurnFailedException.Kind.TIMED_OUT,
                            "ACP turn timed out after " + timeoutMs + "ms");
                }
                if (cancelSent && System.currentTimeMillis() >= cancelDeadline) {
                    throw new TurnFailedException(TurnFailedException.Kind.CANCELLED,
                            "ACP turn cancelled (server did not settle within grace window)");
                }
                try {
                    future.get(50, TimeUnit.MILLISECONDS);
                } catch (TimeoutException ignored) {
                    // Continue polling cancellation/deadline
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cancelSent || cancelCheck.getAsBoolean()) {
                        throw new TurnFailedException(TurnFailedException.Kind.CANCELLED,
                                "ACP turn cancelled", cause);
                    }
                    String detail = cause == null ? e.getMessage() : cause.getMessage();
                    String tail = p.diagnosticTail();
                    throw new TurnFailedException(TurnFailedException.Kind.FAILED,
                            tail.isEmpty() ? detail : detail + " (stderr: " + tail + ")", cause);
                }
            }
            JsonNode result;
            try {
                result = future.get();
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cancelSent || cancelCheck.getAsBoolean()) {
                    throw new TurnFailedException(TurnFailedException.Kind.CANCELLED, "ACP turn cancelled", cause);
                }
                String detail = cause == null ? e.getMessage() : cause.getMessage();
                String tail = p.diagnosticTail();
                throw new TurnFailedException(TurnFailedException.Kind.FAILED,
                        tail.isEmpty() ? detail : detail + " (stderr: " + tail + ")", cause);
            }
            if (listenerFailure != null) {
                throw new TurnFailedException(TurnFailedException.Kind.CANCELLED,
                        listenerFailure.getMessage(), listenerFailure);
            }
            String stopReason = result == null ? AcpProtocol.STOP_END_TURN
                    : result.path("stopReason").asText(AcpProtocol.STOP_END_TURN);
            if (AcpProtocol.STOP_CANCELLED.equals(stopReason) || cancelSent) {
                throw new TurnFailedException(TurnFailedException.Kind.CANCELLED, "ACP turn cancelled");
            }
            long durationMs = Math.max(0L, System.currentTimeMillis() - startMs);
            JsonNode usage = result == null ? null : result.path("usage");
            long inputTokens = usage == null ? 0L : usage.path("inputTokens").asLong(0L);
            long outputTokens = usage == null ? 0L : usage.path("outputTokens").asLong(0L);
            long cacheRead = usage == null ? 0L : usage.path("cachedReadTokens").asLong(0L);
            long cacheWrite = usage == null ? 0L : usage.path("cachedWriteTokens").asLong(0L);
            long thoughtTokens = usage == null ? 0L : usage.path("thoughtTokens").asLong(0L);
            emitEvent(new AcpEvent.TurnUsage(durationMs, inputTokens, outputTokens, cacheRead, cacheWrite, thoughtTokens));
            String finalText;
            synchronized (turnText) {
                finalText = turnText.toString();
            }
            return new TurnResult(sid, finalText, stopReason, durationMs,
                    inputTokens, outputTokens, cacheRead, cacheWrite, thoughtTokens);
        } catch (IOException e) {
            if (cancelCheck.getAsBoolean()) {
                throw new TurnFailedException(TurnFailedException.Kind.CANCELLED, "ACP turn cancelled", e);
            }
            String tail = p.diagnosticTail();
            throw new TurnFailedException(TurnFailedException.Kind.FAILED,
                    tail.isEmpty() ? e.getMessage() : e.getMessage() + " (stderr: " + tail + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendCancelQuietly(p, sid);
            throw new TurnFailedException(TurnFailedException.Kind.CANCELLED, "ACP turn interrupted", e);
        } finally {
            eventListener = null;
            if (onUpdate != null) {
                updateListener = priorUpdate;
            }
        }
    }

    @Override
    public void close() {
        synchronized (lifecycle) {
            stopProcess();
            sessionId = null;
        }
    }

    // ── Lifecycle helpers ───────────────────────────────────────────────────

    private void ensureStarted(Launch launch) throws NotStartedException {
        String id = launch.identity();
        if (isRunning() && id.equals(launchIdentity)) {
            running.updateHandlers(launch);
            return;
        }
        stopProcess();
        List<String> argv = new ArrayList<>();
        argv.add(launch.command());
        argv.addAll(launch.args());
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(launch.workingDirectory().toFile());
        pb.environment().putAll(launch.environment());
        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            throw new NotStartedException("Failed to start ACP agent '" + launch.command() + "': " + e.getMessage(), e);
        }
        RunningProcess rp = new RunningProcess(proc, launch);
        AcpJsonRpcTransport transport = new AcpJsonRpcTransport(
                mapper,
                proc.getInputStream(),
                proc.getOutputStream(),
                (reqId, method, params) -> handleIncomingRequest(rp, reqId, method, params),
                this::handleNotification,
                null,
                false,
                "acp-client");
        rp.attachTransport(transport);
        rp.startStderrDrain();
        transport.start();
        this.running = rp;
        this.launchIdentity = id;

        try {
            ObjectNode initParams = mapper.createObjectNode();
            initParams.put("protocolVersion", AcpProtocol.PROTOCOL_VERSION);
            initParams.set("clientCapabilities", launch.clientCapabilities().toJson(mapper));
            ObjectNode info = initParams.putObject("clientInfo");
            info.put("name", launch.clientInfo().name());
            info.put("title", launch.clientInfo().title());
            info.put("version", launch.clientInfo().version());

            JsonNode initResult = transport.sendRequest(AcpProtocol.METHOD_INITIALIZE, initParams, START_TIMEOUT_MS);
            if (initResult != null) {
                JsonNode aInfo = initResult.path("agentInfo");
                this.agentInfo = new AcpProtocol.ImplementationInfo(
                        aInfo.path("name").asText(launch.command()),
                        aInfo.path("title").asText(aInfo.path("name").asText(launch.command())),
                        aInfo.path("version").asText(""));
                this.agentCapabilities = AcpProtocol.AgentCapabilities.fromJson(initResult.path("agentCapabilities"));
            }

            if (launch.authMethodId() != null && !launch.authMethodId().isBlank()) {
                ObjectNode authParams = mapper.createObjectNode();
                authParams.put("methodId", launch.authMethodId());
                transport.sendRequest(AcpProtocol.METHOD_AUTHENTICATE, authParams, START_TIMEOUT_MS);
            }
        } catch (Exception e) {
            String tail = rp.diagnosticTail();
            stopProcess();
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new NotStartedException("ACP initialize failed: " + msg
                    + (tail.isEmpty() ? "" : " (stderr: " + tail + ")"), e);
        }
    }

    private void openSession(Launch launch, String existingSessionId, boolean replayHistory)
            throws NotStartedException {
        RunningProcess rp = running;
        ObjectNode params = mapper.createObjectNode();
        params.put("cwd", launch.workingDirectory().toString());
        ArrayNode mcpArray = params.putArray("mcpServers");
        List<String> skipped = new ArrayList<>();
        for (AcpProtocol.McpServerConfig server : launch.mcpServers()) {
            ObjectNode node = server.toJson(mapper, agentCapabilities);
            if (node == null) {
                skipped.add(server.name());
            } else {
                mcpArray.add(node);
            }
        }
        this.skippedMcpServers = List.copyOf(skipped);

        String method = AcpProtocol.METHOD_SESSION_NEW;
        if (existingSessionId != null && !existingSessionId.isBlank()) {
            if (replayHistory && agentCapabilities.loadSession()) {
                method = AcpProtocol.METHOD_SESSION_LOAD;
                params.put("sessionId", existingSessionId);
            } else if (!replayHistory && agentCapabilities.resumeSession()) {
                method = AcpProtocol.METHOD_SESSION_RESUME;
                params.put("sessionId", existingSessionId);
            } else if (agentCapabilities.loadSession()) {
                method = AcpProtocol.METHOD_SESSION_LOAD;
                params.put("sessionId", existingSessionId);
            }
        }

        try {
            JsonNode result = rp.transport.sendRequest(method, params, SESSION_TIMEOUT_MS);
            String resolvedId = result == null ? null : result.path("sessionId").asText(null);
            if ((resolvedId == null || resolvedId.isBlank()) && existingSessionId != null) {
                resolvedId = existingSessionId;
            }
            if (resolvedId == null || resolvedId.isBlank()) {
                throw new IOException("ACP " + method + " returned no sessionId");
            }
            this.sessionId = resolvedId;
            parseSessionMetadata(result);
        } catch (Exception e) {
            if (!AcpProtocol.METHOD_SESSION_NEW.equals(method)) {
                // Fall back cleanly to a fresh session if the previous session is gone.
                params.remove("sessionId");
                try {
                    JsonNode result = rp.transport.sendRequest(
                            AcpProtocol.METHOD_SESSION_NEW, params, SESSION_TIMEOUT_MS);
                    String resolvedId = result == null ? null : result.path("sessionId").asText(null);
                    if (resolvedId == null || resolvedId.isBlank()) {
                        throw new IOException("ACP session/new returned no sessionId");
                    }
                    this.sessionId = resolvedId;
                    parseSessionMetadata(result);
                    return;
                } catch (Exception fallbackErr) {
                    throw new NotStartedException("ACP session setup failed: " + fallbackErr.getMessage(), fallbackErr);
                }
            }
            String tail = rp.diagnosticTail();
            throw new NotStartedException("ACP " + method + " failed: " + e.getMessage()
                    + (tail.isEmpty() ? "" : " (stderr: " + tail + ")"), e);
        }
    }

    private void parseSessionMetadata(JsonNode result) {
        if (result == null) return;
        JsonNode modesNode = result.path("modes");
        if (modesNode.isObject()) {
            String current = modesNode.path("currentModeId").asText(null);
            if (current != null && !current.isBlank()) {
                this.currentModeId = current;
            }
            List<AcpProtocol.SessionMode> modes = new ArrayList<>();
            if (modesNode.path("availableModes").isArray()) {
                for (JsonNode m : modesNode.get("availableModes")) {
                    AcpProtocol.SessionMode parsed = AcpProtocol.SessionMode.fromJson(m);
                    if (parsed != null) modes.add(parsed);
                }
            }
            if (!modes.isEmpty()) {
                this.availableModes = List.copyOf(modes);
            }
        }
        if (result.has("configOptions")) {
            this.configOptions = AcpProtocol.ConfigOption.listFromJson(result.get("configOptions"));
        }
    }

    private void stopProcess() {
        RunningProcess p = running;
        running = null;
        launchIdentity = null;
        if (p != null) {
            p.shutdown();
        }
    }

    private RunningProcess requireRunning() throws IOException {
        RunningProcess p = running;
        if (p == null || !isRunning()) {
            throw new IOException("ACP server process is not running");
        }
        return p;
    }

    private String requireSession() throws IOException {
        String sid = sessionId;
        if (sid == null || sid.isBlank()) {
            throw new IOException("No active ACP session");
        }
        return sid;
    }

    private void sendCancelQuietly(RunningProcess p, String sid) {
        try {
            ObjectNode params = mapper.createObjectNode();
            params.put("sessionId", sid);
            p.transport.sendNotification(AcpProtocol.METHOD_SESSION_CANCEL, params);
        } catch (IOException ignored) {
        }
    }

    // ── Incoming notifications & requests from Agent ────────────────────────

    private void handleNotification(String method, JsonNode params) {
        if (!AcpProtocol.METHOD_SESSION_UPDATE.equals(method)) return;
        String sid = params.path("sessionId").asText("");
        if (sessionId != null && !sid.isEmpty() && !sessionId.equals(sid)) return;
        JsonNode update = params.path("update");
        String kind = update.path("sessionUpdate").asText("");
        switch (kind) {
            case AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK -> {
                String text = chunkText(update);
                if (text.isEmpty()) return;
                synchronized (turnText) {
                    turnText.append(text);
                }
                emitEvent(new AcpEvent.Text(text));
            }
            case AcpProtocol.UPDATE_AGENT_THOUGHT_CHUNK -> {
                String text = chunkText(update);
                if (!text.isEmpty()) emitEvent(new AcpEvent.Thought(text));
            }
            case AcpProtocol.UPDATE_USER_MESSAGE_CHUNK -> {
                String text = chunkText(update);
                if (!text.isEmpty()) emitUpdate(new AcpSessionUpdate.UserMessageChunk(text));
            }
            case AcpProtocol.UPDATE_TOOL_CALL, AcpProtocol.UPDATE_TOOL_CALL_UPDATE -> handleToolUpdate(update);
            case AcpProtocol.UPDATE_PLAN -> emitUpdate(
                    new AcpSessionUpdate.PlanUpdated(AcpProtocol.PlanEntry.listFromJson(update.path("entries"))));
            case AcpProtocol.UPDATE_CURRENT_MODE -> {
                String mode = update.path("currentModeId").asText("");
                if (!mode.isBlank()) {
                    currentModeId = mode;
                    emitUpdate(new AcpSessionUpdate.CurrentModeChanged(mode));
                }
            }
            case AcpProtocol.UPDATE_CONFIG_OPTION -> {
                List<AcpProtocol.ConfigOption> updated =
                        AcpProtocol.ConfigOption.listFromJson(update.path("configOptions"));
                configOptions = updated;
                emitUpdate(new AcpSessionUpdate.ConfigOptionsUpdated(updated));
            }
            case AcpProtocol.UPDATE_AVAILABLE_COMMANDS -> {
                List<AcpProtocol.AvailableCommand> cmds =
                        AcpProtocol.AvailableCommand.listFromJson(update.path("availableCommands"));
                availableCommands = cmds;
                emitUpdate(new AcpSessionUpdate.AvailableCommandsUpdated(cmds));
            }
            case AcpProtocol.UPDATE_SESSION_INFO -> emitUpdate(new AcpSessionUpdate.SessionInfoUpdated(
                    update.path("title").asText(null),
                    update.path("updatedAt").asText(null)));
            case AcpProtocol.UPDATE_USAGE -> {
                long used = update.path("used").asLong(0L);
                long size = update.path("size").asLong(0L);
                JsonNode cost = update.path("cost");
                Double amount = cost.has("amount") && cost.get("amount").isNumber()
                        ? cost.get("amount").asDouble() : null;
                String currency = cost.path("currency").asText(null);
                emitUpdate(new AcpSessionUpdate.UsageUpdated(used, size, amount, currency));
            }
            default -> {
                // Ignore unrecognized future sessionUpdate kinds gracefully.
            }
        }
    }

    private void handleToolUpdate(JsonNode update) {
        String id = AgyAcpSession.firstNonBlankText(update, "toolCallId", "id", "callId");
        if (id.isEmpty()) return;
        String reported = AgyAcpSession.extractToolName(update);
        String previousName = toolNames.get(id);
        boolean nameUpgraded = false;
        if (!reported.isBlank()) {
            if (previousName == null || "tool".equals(previousName)) {
                toolNames.put(id, reported);
                nameUpgraded = previousName != null && !previousName.equals(reported);
            }
        }
        String name = toolNames.getOrDefault(id, reported.isBlank() ? "tool" : reported);
        String inputText = AgyAcpSession.extractToolInput(update);
        if (announcedTools.add(id)) {
            toolInputs.put(id, inputText);
            emitEvent(new AcpEvent.ToolStarted(id, name, inputText));
        } else {
            String prevInput = toolInputs.getOrDefault(id, "");
            boolean inputUpdated = !inputText.isEmpty() && !inputText.equals(prevInput);
            if (inputUpdated || nameUpgraded) {
                String effectiveInput = inputText.isEmpty() ? prevInput : inputText;
                toolInputs.put(id, effectiveInput);
                emitEvent(new AcpEvent.ToolUpdated(id, name, effectiveInput));
            }
        }
        String status = update.path("status").asText("").trim().toLowerCase(java.util.Locale.ROOT);
        boolean completed = AcpProtocol.TOOL_STATUS_COMPLETED.equals(status);
        boolean failed = AcpProtocol.TOOL_STATUS_FAILED.equals(status)
                || "error".equals(status) || "cancelled".equals(status) || "canceled".equals(status)
                || "denied".equals(status) || "rejected".equals(status);
        if ((completed || failed) && settledTools.add(id)) {
            emitEvent(new AcpEvent.ToolFinished(id, name, extractToolOutput(update), failed));
        }
    }

    private void handleIncomingRequest(RunningProcess rp, JsonNode id, String method, JsonNode params) {
        try {
            switch (method) {
                case AcpProtocol.METHOD_SESSION_REQUEST_PERMISSION -> handlePermissionRequest(rp, id, params);
                case AcpProtocol.METHOD_FS_READ_TEXT_FILE -> handleFsRead(rp, id, params);
                case AcpProtocol.METHOD_FS_WRITE_TEXT_FILE -> handleFsWrite(rp, id, params);
                case AcpProtocol.METHOD_TERMINAL_CREATE -> handleTerminalCreate(rp, id, params);
                case AcpProtocol.METHOD_TERMINAL_OUTPUT -> handleTerminalOutput(rp, id, params);
                case AcpProtocol.METHOD_TERMINAL_WAIT_FOR_EXIT -> handleTerminalWait(rp, id, params);
                case AcpProtocol.METHOD_TERMINAL_KILL -> handleTerminalKill(rp, id, params);
                case AcpProtocol.METHOD_TERMINAL_RELEASE -> handleTerminalRelease(rp, id, params);
                default -> rp.transport.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND,
                        "ACP client does not implement method: " + method);
            }
        } catch (Exception e) {
            try {
                rp.transport.sendError(id, AcpProtocol.ERR_INTERNAL,
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } catch (IOException ignored) {
            }
        }
    }

    private void handlePermissionRequest(RunningProcess rp, JsonNode id, JsonNode params) throws IOException {
        JsonNode tc = params.path("toolCall");
        List<AcpProtocol.PermissionOption> options =
                AcpProtocol.PermissionOption.listFromJson(params.path("options"));
        AcpClientHandlers.PermissionRequest req = new AcpClientHandlers.PermissionRequest(
                params.path("sessionId").asText(""),
                tc.path("toolCallId").asText(""),
                tc.path("title").asText(""),
                tc.path("name").asText(""),
                tc.path("kind").asText(AcpProtocol.TOOL_KIND_OTHER),
                tc.get("rawInput"),
                options);
        AcpClientHandlers.PermissionDecision decision = rp.permissionHandler.decide(req);
        ObjectNode result = mapper.createObjectNode();
        ObjectNode outcome = result.putObject("outcome");
        if (decision == null || decision.cancelled() || decision.optionId() == null) {
            outcome.put("outcome", "cancelled");
        } else {
            outcome.put("outcome", "selected");
            outcome.put("optionId", decision.optionId());
        }
        rp.transport.sendResult(id, result);
    }

    private void handleFsRead(RunningProcess rp, JsonNode id, JsonNode params) throws IOException {
        AcpClientHandlers.FileSystemHandler fs = rp.fileSystemHandler;
        if (fs == null) {
            rp.transport.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "fs/read_text_file not enabled");
            return;
        }
        String pathStr = params.path("path").asText("");
        if (pathStr.isBlank()) {
            rp.transport.sendError(id, AcpProtocol.ERR_INVALID_PARAMS, "Missing path");
            return;
        }
        Integer line = params.has("line") && params.get("line").isNumber() ? params.get("line").asInt() : null;
        Integer limit = params.has("limit") && params.get("limit").isNumber() ? params.get("limit").asInt() : null;
        String content = fs.readTextFile(params.path("sessionId").asText(""), Path.of(pathStr), line, limit);
        ObjectNode res = mapper.createObjectNode();
        res.put("content", content == null ? "" : content);
        rp.transport.sendResult(id, res);
    }

    private void handleFsWrite(RunningProcess rp, JsonNode id, JsonNode params) throws IOException {
        AcpClientHandlers.FileSystemHandler fs = rp.fileSystemHandler;
        if (fs == null) {
            rp.transport.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "fs/write_text_file not enabled");
            return;
        }
        String pathStr = params.path("path").asText("");
        if (pathStr.isBlank()) {
            rp.transport.sendError(id, AcpProtocol.ERR_INVALID_PARAMS, "Missing path");
            return;
        }
        String content = params.path("content").asText("");
        fs.writeTextFile(params.path("sessionId").asText(""), Path.of(pathStr), content);
        rp.transport.sendResult(id, mapper.createObjectNode());
    }

    private void handleTerminalCreate(RunningProcess rp, JsonNode id, JsonNode params) throws IOException {
        AcpClientHandlers.TerminalHandler term = rp.terminalHandler;
        if (term == null) {
            rp.transport.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "terminal capability not enabled");
            return;
        }
        String command = params.path("command").asText("");
        if (command.isBlank()) {
            rp.transport.sendError(id, AcpProtocol.ERR_INVALID_PARAMS, "Missing command");
            return;
        }
        List<String> args = new ArrayList<>();
        if (params.path("args").isArray()) {
            for (JsonNode a : params.get("args")) args.add(a.asText(""));
        }
        Map<String, String> env = new LinkedHashMap<>();
        if (params.path("env").isArray()) {
            for (JsonNode pair : params.get("env")) {
                String k = pair.path("name").asText("");
                if (!k.isBlank()) env.put(k, pair.path("value").asText(""));
            }
        }
        String cwdStr = params.path("cwd").asText("");
        Path cwd = cwdStr.isBlank() ? null : Path.of(cwdStr);
        Integer byteLimit = params.has("outputByteLimit") && params.get("outputByteLimit").isNumber()
                ? params.get("outputByteLimit").asInt() : null;
        String termId = term.create(params.path("sessionId").asText(""), command, args, env, cwd, byteLimit);
        ObjectNode res = mapper.createObjectNode();
        res.put("terminalId", termId);
        rp.transport.sendResult(id, res);
    }

    private void handleTerminalOutput(RunningProcess rp, JsonNode id, JsonNode params) throws IOException {
        AcpClientHandlers.TerminalHandler term = rp.terminalHandler;
        if (term == null) {
            rp.transport.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "terminal capability not enabled");
            return;
        }
        AcpClientHandlers.TerminalOutput out = term.output(
                params.path("sessionId").asText(""), params.path("terminalId").asText(""));
        ObjectNode res = mapper.createObjectNode();
        res.put("output", out.output() == null ? "" : out.output());
        res.put("truncated", out.truncated());
        if (out.exited()) {
            ObjectNode status = res.putObject("exitStatus");
            if (out.exitCode() != null) status.put("exitCode", out.exitCode());
            else status.putNull("exitCode");
            if (out.signal() != null) status.put("signal", out.signal());
            else status.putNull("signal");
        }
        rp.transport.sendResult(id, res);
    }

    private void handleTerminalWait(RunningProcess rp, JsonNode id, JsonNode params)
            throws IOException, InterruptedException {
        AcpClientHandlers.TerminalHandler term = rp.terminalHandler;
        if (term == null) {
            rp.transport.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "terminal capability not enabled");
            return;
        }
        AcpClientHandlers.TerminalExitStatus status = term.waitForExit(
                params.path("sessionId").asText(""), params.path("terminalId").asText(""));
        ObjectNode res = mapper.createObjectNode();
        if (status.exitCode() != null) res.put("exitCode", status.exitCode());
        else res.putNull("exitCode");
        if (status.signal() != null) res.put("signal", status.signal());
        else res.putNull("signal");
        rp.transport.sendResult(id, res);
    }

    private void handleTerminalKill(RunningProcess rp, JsonNode id, JsonNode params) throws IOException {
        AcpClientHandlers.TerminalHandler term = rp.terminalHandler;
        if (term == null) {
            rp.transport.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "terminal capability not enabled");
            return;
        }
        term.kill(params.path("sessionId").asText(""), params.path("terminalId").asText(""));
        rp.transport.sendResult(id, mapper.createObjectNode());
    }

    private void handleTerminalRelease(RunningProcess rp, JsonNode id, JsonNode params) throws IOException {
        AcpClientHandlers.TerminalHandler term = rp.terminalHandler;
        if (term == null) {
            rp.transport.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "terminal capability not enabled");
            return;
        }
        term.release(params.path("sessionId").asText(""), params.path("terminalId").asText(""));
        rp.transport.sendResult(id, mapper.createObjectNode());
    }

    private void emitEvent(AcpEvent event) {
        Consumer<AcpEvent> target = eventListener;
        if (target == null) return;
        try {
            target.accept(event);
        } catch (RuntimeException e) {
            if (listenerFailure == null) listenerFailure = e;
        }
    }

    private void emitUpdate(AcpSessionUpdate update) {
        Consumer<AcpSessionUpdate> target = updateListener;
        if (target == null) return;
        try {
            target.accept(update);
        } catch (RuntimeException ignored) {
        }
    }

    private static String chunkText(JsonNode update) {
        JsonNode content = update.path("content");
        return "text".equals(content.path("type").asText("text")) ? content.path("text").asText("") : "";
    }

    private static String extractToolOutput(JsonNode update) {
        StringBuilder out = new StringBuilder();
        for (JsonNode block : update.path("content")) {
            String type = block.path("type").asText("");
            if ("diff".equals(type)) {
                String path = block.path("path").asText("");
                if (!path.isEmpty()) {
                    if (out.length() > 0) out.append('\n');
                    out.append("[diff ").append(path).append(']');
                }
            } else {
                JsonNode inner = block.path("content");
                String text = inner.isMissingNode() ? block.path("text").asText("") : inner.path("text").asText("");
                if (!text.isEmpty()) {
                    if (out.length() > 0) out.append('\n');
                    out.append(text);
                }
            }
        }
        if (out.length() == 0) {
            JsonNode raw = update.path("rawOutput");
            if (raw.isTextual()) out.append(raw.asText());
            else if (!raw.isMissingNode() && !raw.isNull()) out.append(raw.toString());
        }
        if (out.length() == 0) {
            JsonNode error = update.path("error");
            if (error.isTextual()) out.append(error.asText());
            else if (error.isObject()) {
                String msg = AgyAcpSession.firstNonBlankText(error, "message", "reason");
                out.append(!msg.isBlank() ? msg : error.toString());
            }
        }
        if (out.length() == 0) {
            JsonNode result = update.path("result");
            if (result.isTextual()) out.append(result.asText());
            else if (!result.isMissingNode() && !result.isNull()) out.append(result.toString());
        }
        return out.toString();
    }

    private static final class RunningProcess {
        final Process process;
        volatile AcpJsonRpcTransport transport;
        volatile AcpClientHandlers.PermissionHandler permissionHandler;
        volatile AcpClientHandlers.FileSystemHandler fileSystemHandler;
        volatile AcpClientHandlers.TerminalHandler terminalHandler;
        private final StringBuilder stderrTail = new StringBuilder();

        RunningProcess(Process process, Launch launch) {
            this.process = process;
            updateHandlers(launch);
        }

        void attachTransport(AcpJsonRpcTransport transport) {
            this.transport = transport;
        }

        void updateHandlers(Launch launch) {
            this.permissionHandler = launch.permissionHandler();
            this.fileSystemHandler = launch.fileSystemHandler();
            this.terminalHandler = launch.terminalHandler();
        }

        void startStderrDrain() {
            Thread t = new Thread(() -> {
                byte[] buf = new byte[1024];
                try (InputStream err = process.getErrorStream()) {
                    int n;
                    while ((n = err.read(buf)) != -1) {
                        String s = new String(buf, 0, n, StandardCharsets.UTF_8);
                        synchronized (stderrTail) {
                            stderrTail.append(s);
                            if (stderrTail.length() > MAX_DIAGNOSTIC_CHARS) {
                                stderrTail.delete(0, stderrTail.length() - MAX_DIAGNOSTIC_CHARS);
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "acp-client-stderr");
            t.setDaemon(true);
            t.start();
        }

        String diagnosticTail() {
            synchronized (stderrTail) {
                return stderrTail.toString().trim();
            }
        }

        void shutdown() {
            if (terminalHandler != null) {
                try {
                    terminalHandler.close();
                } catch (Exception ignored) {
                }
            }
            if (transport != null) {
                transport.close();
            }
            if (process.isAlive()) {
                process.destroy();
                try {
                    if (!process.waitFor(2, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                }
            }
        }
    }
}
