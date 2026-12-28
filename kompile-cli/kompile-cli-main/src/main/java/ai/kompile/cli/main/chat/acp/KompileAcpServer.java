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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.agent.acp.AcpJsonRpcTransport;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.VersionProvider;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.AgenticChatLoop;
import ai.kompile.cli.main.chat.agent.CustomAgentLoader;
import ai.kompile.cli.main.chat.agent.ProjectChatContext;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.SubagentChatConfig;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.enforcer.EnforcerEvaluator;
import ai.kompile.cli.main.chat.enforcer.EnforcerJudge;
import ai.kompile.cli.main.chat.enforcer.EnforcerPolicy;
import ai.kompile.cli.main.chat.enforcer.JudgementLog;
import ai.kompile.cli.main.chat.enforcer.KeywordEnforcerEvaluator;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.harness.JudgeBackend;
import ai.kompile.cli.main.chat.harness.JudgeBackendFactory;
import ai.kompile.cli.main.chat.mcp.McpBundleToolLoader;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.TodoWriteTool;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Kompile CLI Agent Client Protocol (ACP) v1 Agent server over newline-delimited JSON-RPC 2.0.
 *
 * <p>Exposes Kompile's full chat harness ({@link AgenticChatLoop}, {@link ToolRegistry},
 * {@link PermissionService}, {@link ChatHistory}, MCP servers, skills, and memory) to any
 * ACP-compatible editor or client (Zed, JetBrains IDEs, Neovim, Emacs, or Kompile's own
 * generic ACP client).
 */
public final class KompileAcpServer implements AutoCloseable {

    private static final int LIST_PAGE_SIZE = 50;

    private static final List<AcpProtocol.AvailableCommand> SLASH_COMMANDS = List.of(
            new AcpProtocol.AvailableCommand("help", "Show available Kompile ACP slash commands", null),
            new AcpProtocol.AvailableCommand("status", "Show active session, mode, model, and usage", null),
            new AcpProtocol.AvailableCommand("mode", "Switch Kompile agent mode (e.g. coder, planner, crawler)", "mode id"),
            new AcpProtocol.AvailableCommand("model", "Switch the active LLM model for this session", "model id"),
            new AcpProtocol.AvailableCommand("thinking", "Set reasoning effort (off, low, medium, high)", "effort level"),
            new AcpProtocol.AvailableCommand("clear", "Clear in-memory conversation context for this session", null)
    );

    public record Options(
            Path defaultWorkingDirectory,
            String defaultAgent,
            String modelOverride,
            String providerOverride,
            String authOverride,
            String thinkingOverride,
            boolean skipPermissions,
            boolean enableClientFs,
            boolean enableClientTerminal,
            Path kompileHome,
            String credentialOverride,
            String baseUrlOverride,
            boolean noTools) {

        public Options {
            defaultWorkingDirectory = defaultWorkingDirectory == null
                    ? Path.of(".").toAbsolutePath().normalize()
                    : defaultWorkingDirectory.toAbsolutePath().normalize();
            defaultAgent = (defaultAgent == null || defaultAgent.isBlank()) ? "coder" : defaultAgent.trim();
            kompileHome = kompileHome == null
                    ? KompileHome.homeDirectory().toPath().toAbsolutePath().normalize()
                    : kompileHome.toAbsolutePath().normalize();
        }

        public Options(
                Path defaultWorkingDirectory,
                String defaultAgent,
                String modelOverride,
                String providerOverride,
                String authOverride,
                String thinkingOverride,
                boolean skipPermissions,
                boolean enableClientFs,
                boolean enableClientTerminal,
                Path kompileHome,
                String credentialOverride,
                String baseUrlOverride) {
            this(defaultWorkingDirectory, defaultAgent, modelOverride, providerOverride, authOverride,
                    thinkingOverride, skipPermissions, enableClientFs, enableClientTerminal, kompileHome,
                    credentialOverride, baseUrlOverride, false);
        }

        public Options(
                Path defaultWorkingDirectory,
                String defaultAgent,
                String modelOverride,
                String providerOverride,
                String authOverride,
                String thinkingOverride,
                boolean skipPermissions,
                boolean enableClientFs,
                boolean enableClientTerminal,
                Path kompileHome,
                String credentialOverride) {
            this(defaultWorkingDirectory, defaultAgent, modelOverride, providerOverride, authOverride,
                    thinkingOverride, skipPermissions, enableClientFs, enableClientTerminal, kompileHome,
                    credentialOverride, null, false);
        }

        public Options(
                Path defaultWorkingDirectory,
                String defaultAgent,
                String modelOverride,
                String providerOverride,
                String authOverride,
                String thinkingOverride,
                boolean skipPermissions,
                boolean enableClientFs,
                boolean enableClientTerminal,
                Path kompileHome) {
            this(defaultWorkingDirectory, defaultAgent, modelOverride, providerOverride, authOverride,
                    thinkingOverride, skipPermissions, enableClientFs, enableClientTerminal, kompileHome, null, null, false);
        }

        public static Options defaults(Path workingDirectory) {
            return new Options(workingDirectory, "coder", null, null, null, null,
                    false, true, true, null, null, null, false);
        }
    }

    public record PromptTurnRequest(
            String text,
            List<AttachmentInput> attachments,
            Consumer<String> onTextChunk,
            Consumer<String> onThoughtChunk,
            Consumer<ToolEvent> onToolEvent,
            Consumer<List<AcpProtocol.PlanEntry>> onPlanUpdate,
            Consumer<UsageSnapshot> onUsageUpdate) {}

    public record ToolEvent(
            String phase, // start, output, complete, denied, terminal
            String callId,
            String toolName,
            String rawInput,
            String outputDelta,
            ToolResult result,
            String terminalId) {}

    public record UsageSnapshot(
            long inputTokens,
            long outputTokens,
            long cacheReadTokens,
            long cacheWriteTokens,
            long contextUsed,
            long contextSize) {}

    public record TurnOutcome(
            String stopReason,
            String text,
            long inputTokens,
            long outputTokens,
            long cacheReadTokens,
            long cacheWriteTokens) {}

    /**
     * Pluggable session runtime abstraction. Production uses {@link KompileLoopSession};
     * tests may supply a deterministic backend to verify full ACP protocol flows without live LLMs.
     */
    public interface ManagedSession extends AutoCloseable {
        String sessionId();
        Path workingDirectory();
        String currentModeId();
        List<AcpProtocol.SessionMode> availableModes();
        String currentModel();
        List<String> availableModels();
        String currentThinking();
        void setMode(String modeId);
        void setModel(String modelId);
        void setThinking(String thinking);
        void clearHistory();
        void restoreTurns(List<ChatHistory.Turn> turns);
        TurnOutcome runTurn(PromptTurnRequest request, AtomicBoolean cancelSignal);
        void cancelActiveTurn();
        @Override void close();
    }

    @FunctionalInterface
    public interface SessionFactory {
        ManagedSession create(
                String sessionId,
                Path cwd,
                List<AcpProtocol.McpServerConfig> mcpServers,
                AcpJsonRpcTransport transport,
                AcpProtocol.ClientCapabilities clientCapabilities,
                Options options) throws IOException;
    }

    private final Options options;
    private final ObjectMapper mapper;
    private final SessionFactory sessionFactory;
    private final AcpJsonRpcTransport transport;
    private final Map<String, SessionSlot> sessions = new ConcurrentHashMap<>();
    private final ExecutorService turnExecutor;
    private volatile boolean initialized;
    private volatile AcpProtocol.ClientCapabilities clientCapabilities = AcpProtocol.ClientCapabilities.NONE;
    private volatile AcpProtocol.ImplementationInfo clientInfo =
            new AcpProtocol.ImplementationInfo("", "", "");

    public KompileAcpServer(InputStream input, OutputStream output, Options options) {
        this(input, output, options, null);
    }

    public KompileAcpServer(InputStream input, OutputStream output, Options options, SessionFactory sessionFactory) {
        this.options = options == null ? Options.defaults(Path.of(".")) : options;
        this.mapper = JsonUtils.newStandardMapper();
        this.sessionFactory = sessionFactory != null ? sessionFactory : this::createDefaultSession;
        this.turnExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "kompile-acp-turn");
            t.setDaemon(true);
            return t;
        });
        this.transport = new AcpJsonRpcTransport(
                mapper,
                input,
                output,
                this::handleRequest,
                this::handleNotification,
                this::closeAllSessions,
                true,
                "kompile-acp-server");
    }

    public void start() {
        transport.start();
    }

    public void runBlocking() throws InterruptedException {
        start();
        transport.awaitCompletion();
    }

    public AcpProtocol.ClientCapabilities negotiatedClientCapabilities() {
        return clientCapabilities;
    }

    public AcpProtocol.ImplementationInfo negotiatedClientInfo() {
        return clientInfo;
    }

    @Override
    public void close() {
        transport.close();
        closeAllSessions();
        turnExecutor.shutdownNow();
    }

    private void closeAllSessions() {
        for (SessionSlot slot : sessions.values()) {
            slot.close();
        }
        sessions.clear();
    }

    // ── Incoming JSON-RPC dispatch ──────────────────────────────────────────

    private void handleRequest(JsonNode id, String method, JsonNode params) {
        try {
            switch (method) {
                case AcpProtocol.METHOD_INITIALIZE -> handleInitialize(id, params);
                case AcpProtocol.METHOD_AUTHENTICATE -> handleAuthenticate(id, params);
                case AcpProtocol.METHOD_LOGOUT -> transport.sendResult(id, mapper.createObjectNode());
                case AcpProtocol.METHOD_SESSION_NEW -> handleSessionNew(id, params);
                case AcpProtocol.METHOD_SESSION_LOAD -> handleSessionLoadOrResume(id, params, true);
                case AcpProtocol.METHOD_SESSION_RESUME -> handleSessionLoadOrResume(id, params, false);
                case AcpProtocol.METHOD_SESSION_LIST -> handleSessionList(id, params);
                case AcpProtocol.METHOD_SESSION_CLOSE -> handleSessionClose(id, params);
                case AcpProtocol.METHOD_SESSION_DELETE -> handleSessionDelete(id, params);
                case AcpProtocol.METHOD_SESSION_SET_MODE -> handleSetMode(id, params);
                case AcpProtocol.METHOD_SESSION_SET_MODEL -> handleSetModel(id, params);
                case AcpProtocol.METHOD_SESSION_SET_CONFIG_OPTION -> handleSetConfigOption(id, params);
                case AcpProtocol.METHOD_SESSION_PROMPT -> handleSessionPrompt(id, params);
                default -> transport.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND,
                        "Unknown ACP method: " + method);
            }
        } catch (IllegalArgumentException e) {
            safeSendError(id, AcpProtocol.ERR_INVALID_PARAMS, e.getMessage());
        } catch (Exception e) {
            safeSendError(id, AcpProtocol.ERR_INTERNAL,
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private void handleNotification(String method, JsonNode params) {
        if (AcpProtocol.METHOD_SESSION_CANCEL.equals(method)) {
            String sid = params.path("sessionId").asText("");
            SessionSlot slot = sessions.get(sid);
            if (slot != null) {
                slot.cancelActiveTurn();
            }
        }
    }

    private void handleInitialize(JsonNode id, JsonNode params) throws IOException {
        if (params != null && params.isObject()) {
            this.clientCapabilities = AcpProtocol.ClientCapabilities.fromJson(params.path("clientCapabilities"));
            JsonNode info = params.path("clientInfo");
            if (info.isObject()) {
                this.clientInfo = new AcpProtocol.ImplementationInfo(
                        info.path("name").asText(""),
                        info.path("title").asText(info.path("name").asText("")),
                        info.path("version").asText(""));
            }
        }
        this.initialized = true;

        ObjectNode result = mapper.createObjectNode();
        result.put("protocolVersion", AcpProtocol.PROTOCOL_VERSION);
        AcpProtocol.AgentCapabilities agentCaps = new AcpProtocol.AgentCapabilities(
                true,  // loadSession
                true,  // listSessions
                true,  // resumeSession
                true,  // closeSession
                true,  // deleteSession
                true,  // promptImage
                false, // promptAudio
                true,  // promptEmbeddedContext
                true,  // mcpHttp
                true   // mcpSse
        );
        result.set("agentCapabilities", agentCaps.toJson(mapper));
        ObjectNode agentInfo = result.putObject("agentInfo");
        agentInfo.put("name", "kompile");
        agentInfo.put("title", "Kompile CLI");
        agentInfo.put("version", resolveVersion());
        result.putArray("authMethods");
        transport.sendResult(id, result);
    }

    private void handleAuthenticate(JsonNode id, JsonNode params) throws IOException {
        ChatConfig cfg = loadEffectiveConfig(options.defaultWorkingDirectory());
        if (cfg != null && cfg.isValid()) {
            transport.sendResult(id, mapper.createObjectNode());
        } else {
            transport.sendError(id, AcpProtocol.ERR_AUTH_REQUIRED,
                    "Kompile chat is not configured; run `kompile chat --setup` or `kompile auth login <provider>`.");
        }
    }

    private void handleSessionNew(JsonNode id, JsonNode params) throws IOException {
        Path cwd = resolveCwd(params);
        List<AcpProtocol.McpServerConfig> mcpServers =
                AcpProtocol.McpServerConfig.listFromJson(params.path("mcpServers"));
        String sid = UUID.randomUUID().toString();
        ManagedSession session = sessionFactory.create(
                sid, cwd, mcpServers, transport, clientCapabilities, options);
        SessionSlot slot = new SessionSlot(session);
        sessions.put(sid, slot);

        ObjectNode result = buildSessionSetupResult(session, true);
        transport.sendResult(id, result);
        emitAvailableCommands(sid);
    }

    private void handleSessionLoadOrResume(JsonNode id, JsonNode params, boolean replayHistory) throws IOException {
        String sid = params.path("sessionId").asText("");
        if (sid.isBlank()) {
            throw new IllegalArgumentException("Missing required parameter: sessionId");
        }
        Path cwd = resolveCwd(params);
        List<AcpProtocol.McpServerConfig> mcpServers =
                AcpProtocol.McpServerConfig.listFromJson(params.path("mcpServers"));

        SessionSlot existing = sessions.get(sid);
        ChatHistory history = new ChatHistory(sid, options.kompileHome());
        List<ChatHistory.Turn> turns = Files.exists(history.getTranscriptFile())
                ? history.readTurns() : List.of();

        if (existing == null && !Files.exists(history.getTranscriptFile())) {
            transport.sendError(id, AcpProtocol.ERR_RESOURCE_NOT_FOUND, "Session not found: " + sid);
            return;
        }

        ManagedSession session;
        if (existing != null) {
            session = existing.session;
        } else {
            session = sessionFactory.create(sid, cwd, mcpServers, transport, clientCapabilities, options);
            if (!turns.isEmpty()) {
                session.restoreTurns(turns);
            }
            sessions.put(sid, new SessionSlot(session));
        }

        if (replayHistory && !turns.isEmpty()) {
            for (ChatHistory.Turn turn : turns) {
                if (turn.content() == null || turn.content().isEmpty()) continue;
                String updateType = "user".equalsIgnoreCase(turn.role())
                        ? AcpProtocol.UPDATE_USER_MESSAGE_CHUNK
                        : AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK;
                emitTextChunk(sid, updateType, turn.content());
            }
        }

        ObjectNode result = buildSessionSetupResult(session, !replayHistory);
        transport.sendResult(id, result);
        emitAvailableCommands(sid);
    }

    private void handleSessionList(JsonNode id, JsonNode params) throws IOException {
        String cwdFilter = params == null ? null : params.path("cwd").asText(null);
        String cursor = params == null ? null : params.path("cursor").asText(null);
        int offset = 0;
        if (cursor != null && !cursor.isBlank()) {
            offset = decodeCursor(cursor);
        }

        List<ChatHistory.ConversationSummary> summaries;
        if (cwdFilter != null && !cwdFilter.isBlank()) {
            Path filterPath = Path.of(cwdFilter).toAbsolutePath().normalize();
            summaries = ChatHistory.listResumableConversations(filterPath);
        } else {
            summaries = ChatHistory.listResumableConversations();
        }

        // Include any active in-memory sessions not yet written to disk.
        Map<String, AcpProtocol.SessionInfo> merged = new LinkedHashMap<>();
        for (SessionSlot slot : sessions.values()) {
            Path slotCwd = slot.session.workingDirectory();
            if (cwdFilter != null && !cwdFilter.isBlank()) {
                Path filterPath = Path.of(cwdFilter).toAbsolutePath().normalize();
                if (!slotCwd.equals(filterPath)) continue;
            }
            merged.put(slot.session.sessionId(), new AcpProtocol.SessionInfo(
                    slot.session.sessionId(),
                    slotCwd.toString(),
                    slot.title,
                    Instant.ofEpochMilli(slot.updatedAtMs).toString()));
        }
        for (ChatHistory.ConversationSummary summary : summaries) {
            if (merged.containsKey(summary.sessionId())) continue;
            String wd = summary.workingDirectory() == null || summary.workingDirectory().isBlank()
                    ? options.defaultWorkingDirectory().toString()
                    : summary.workingDirectory();
            merged.put(summary.sessionId(), new AcpProtocol.SessionInfo(
                    summary.sessionId(),
                    wd,
                    summary.title(),
                    Instant.ofEpochMilli(summary.lastModified()).toString()));
        }

        List<AcpProtocol.SessionInfo> all = new ArrayList<>(merged.values());
        int start = Math.min(offset, all.size());
        int end = Math.min(start + LIST_PAGE_SIZE, all.size());

        ObjectNode result = mapper.createObjectNode();
        ArrayNode arr = result.putArray("sessions");
        for (int i = start; i < end; i++) {
            arr.add(all.get(i).toJson(mapper));
        }
        if (end < all.size()) {
            result.put("nextCursor", encodeCursor(end));
        }
        transport.sendResult(id, result);
    }

    private void handleSessionClose(JsonNode id, JsonNode params) throws IOException {
        String sid = requireSessionId(params);
        SessionSlot slot = sessions.remove(sid);
        if (slot != null) {
            slot.close();
        }
        transport.sendResult(id, mapper.createObjectNode());
    }

    private void handleSessionDelete(JsonNode id, JsonNode params) throws IOException {
        String sid = requireSessionId(params);
        SessionSlot slot = sessions.remove(sid);
        if (slot != null) {
            slot.close();
        }
        ChatHistory history = new ChatHistory(sid, options.kompileHome());
        Files.deleteIfExists(history.getTranscriptFile());
        transport.sendResult(id, mapper.createObjectNode());
    }

    private void handleSetMode(JsonNode id, JsonNode params) throws IOException {
        String sid = requireSessionId(params);
        String modeId = params.path("modeId").asText("");
        if (modeId.isBlank()) throw new IllegalArgumentException("Missing required parameter: modeId");
        SessionSlot slot = requireSessionSlot(sid);
        slot.session.setMode(modeId);
        transport.sendResult(id, mapper.createObjectNode());
        emitCurrentModeUpdate(sid, slot.session.currentModeId());
        emitConfigOptionsUpdate(sid, slot.session);
    }

    private void handleSetModel(JsonNode id, JsonNode params) throws IOException {
        String sid = requireSessionId(params);
        String modelId = params.path("modelId").asText("");
        if (modelId.isBlank()) modelId = params.path("model").asText("");
        if (modelId.isBlank()) throw new IllegalArgumentException("Missing required parameter: modelId");
        SessionSlot slot = requireSessionSlot(sid);
        slot.session.setModel(modelId);
        transport.sendResult(id, mapper.createObjectNode());
        emitConfigOptionsUpdate(sid, slot.session);
    }

    private void handleSetConfigOption(JsonNode id, JsonNode params) throws IOException {
        String sid = requireSessionId(params);
        String configId = params.path("configId").asText("");
        String value = params.path("value").asText("");
        if (configId.isBlank()) throw new IllegalArgumentException("Missing required parameter: configId");
        SessionSlot slot = requireSessionSlot(sid);
        switch (configId) {
            case "mode" -> {
                slot.session.setMode(value);
                emitCurrentModeUpdate(sid, slot.session.currentModeId());
            }
            case "model" -> slot.session.setModel(value);
            case "thought_level" -> slot.session.setThinking(value);
            default -> throw new IllegalArgumentException("Unsupported configId: " + configId);
        }
        ObjectNode result = mapper.createObjectNode();
        result.set("configOptions", buildConfigOptionsArray(slot.session));
        transport.sendResult(id, result);
        emitConfigOptionsUpdate(sid, slot.session);
    }

    private void handleSessionPrompt(JsonNode id, JsonNode params) {
        String sid = requireSessionId(params);
        SessionSlot slot = requireSessionSlot(sid);
        ParsedPrompt parsed = parsePromptBlocks(params.path("prompt"));

        turnExecutor.submit(() -> {
            synchronized (slot.turnLock) {
                AtomicBoolean cancelSignal = slot.beginTurn();
                try {
                    if (tryHandleSlashCommand(sid, slot, parsed.text())) {
                        ObjectNode res = mapper.createObjectNode();
                        res.put("stopReason", AcpProtocol.STOP_END_TURN);
                        transport.sendResult(id, res);
                        return;
                    }

                    PromptTurnRequest req = new PromptTurnRequest(
                            parsed.text(),
                            parsed.attachments(),
                            chunk -> emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK, chunk),
                            thought -> emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_THOUGHT_CHUNK, thought),
                            event -> emitToolEvent(sid, event),
                            entries -> emitPlanUpdate(sid, entries),
                            usage -> emitUsageUpdate(sid, usage));

                    TurnOutcome outcome = slot.session.runTurn(req, cancelSignal);
                    slot.updatedAtMs = System.currentTimeMillis();
                    if (slot.title == null && !parsed.text().isBlank()) {
                        slot.title = summarizeTitle(parsed.text());
                        emitSessionInfoUpdate(sid, slot.title, slot.updatedAtMs);
                    }

                    ObjectNode res = mapper.createObjectNode();
                    String stopReason = cancelSignal.get()
                            ? AcpProtocol.STOP_CANCELLED
                            : (outcome == null || outcome.stopReason() == null
                                    ? AcpProtocol.STOP_END_TURN : outcome.stopReason());
                    res.put("stopReason", stopReason);
                    if (outcome != null && (outcome.inputTokens() > 0 || outcome.outputTokens() > 0
                            || outcome.cacheReadTokens() > 0 || outcome.cacheWriteTokens() > 0)) {
                        ObjectNode usage = res.putObject("usage");
                        usage.put("inputTokens", outcome.inputTokens());
                        usage.put("outputTokens", outcome.outputTokens());
                        usage.put("cachedReadTokens", outcome.cacheReadTokens());
                        usage.put("cachedWriteTokens", outcome.cacheWriteTokens());
                        usage.put("totalTokens", outcome.inputTokens() + outcome.outputTokens());
                    }
                    transport.sendResult(id, res);
                } catch (Exception e) {
                    if (cancelSignal.get()) {
                        try {
                            ObjectNode res = mapper.createObjectNode();
                            res.put("stopReason", AcpProtocol.STOP_CANCELLED);
                            transport.sendResult(id, res);
                        } catch (IOException ignored) {
                        }
                    } else {
                        safeSendError(id, AcpProtocol.ERR_INTERNAL,
                                e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                    }
                } finally {
                    slot.endTurn();
                }
            }
        });
    }

    private boolean tryHandleSlashCommand(String sid, SessionSlot slot, String rawText) {
        if (rawText == null) return false;
        String trimmed = rawText.trim();
        if (!trimmed.startsWith("/")) return false;
        String[] parts = trimmed.substring(1).split("\\s+", 2);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        String arg = parts.length > 1 ? parts[1].trim() : "";
        switch (cmd) {
            case "help" -> {
                StringBuilder sb = new StringBuilder("Kompile ACP slash commands:\n");
                for (AcpProtocol.AvailableCommand c : SLASH_COMMANDS) {
                    sb.append("- `/").append(c.name()).append("` — ").append(c.description()).append('\n');
                }
                emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK, sb.toString());
                return true;
            }
            case "status" -> {
                String msg = "Session: `" + sid + "`\n"
                        + "Workspace: `" + slot.session.workingDirectory() + "`\n"
                        + "Mode: `" + slot.session.currentModeId() + "`\n"
                        + "Model: `" + slot.session.currentModel() + "`\n"
                        + "Thinking: `" + slot.session.currentThinking() + "`\n";
                emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK, msg);
                return true;
            }
            case "mode" -> {
                if (arg.isEmpty()) {
                    emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK,
                            "Current mode: `" + slot.session.currentModeId() + "`");
                } else {
                    slot.session.setMode(arg);
                    emitCurrentModeUpdate(sid, slot.session.currentModeId());
                    emitConfigOptionsUpdate(sid, slot.session);
                    emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK,
                            "Switched mode to `" + slot.session.currentModeId() + "`.");
                }
                return true;
            }
            case "model" -> {
                if (arg.isEmpty()) {
                    emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK,
                            "Current model: `" + slot.session.currentModel() + "`");
                } else {
                    slot.session.setModel(arg);
                    emitConfigOptionsUpdate(sid, slot.session);
                    emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK,
                            "Switched model to `" + slot.session.currentModel() + "`.");
                }
                return true;
            }
            case "thinking" -> {
                if (arg.isEmpty()) {
                    emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK,
                            "Current thinking level: `" + slot.session.currentThinking() + "`");
                } else {
                    slot.session.setThinking(arg);
                    emitConfigOptionsUpdate(sid, slot.session);
                    emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK,
                            "Set thinking level to `" + slot.session.currentThinking() + "`.");
                }
                return true;
            }
            case "clear" -> {
                slot.session.clearHistory();
                emitTextChunk(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK,
                        "Cleared conversation context for session `" + sid + "`.");
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    // ── Session update notification emitters ────────────────────────────────

    private void emitTextChunk(String sid, String updateType, String text) {
        if (text == null || text.isEmpty()) return;
        ObjectNode update = mapper.createObjectNode();
        update.put("sessionUpdate", updateType);
        ObjectNode content = update.putObject("content");
        content.put("type", "text");
        content.put("text", text);
        sendSessionUpdate(sid, update);
    }

    private void emitToolEvent(String sid, ToolEvent event) {
        if (event == null) return;
        ObjectNode update = mapper.createObjectNode();
        String callId = (event.callId() == null || event.callId().isBlank())
                ? "call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8)
                : event.callId();
        String toolName = event.toolName() == null ? "tool" : event.toolName();
        switch (event.phase()) {
            case "start" -> {
                update.put("sessionUpdate", AcpProtocol.UPDATE_TOOL_CALL);
                update.put("toolCallId", callId);
                update.put("name", toolName);
                update.put("title", buildToolTitle(toolName, event.rawInput()));
                update.put("kind", AcpProtocol.mapToolKind(toolName));
                update.put("status", AcpProtocol.TOOL_STATUS_IN_PROGRESS);
                JsonNode parsedInput = parseJsonQuietly(event.rawInput());
                if (parsedInput != null) {
                    update.set("rawInput", parsedInput);
                    List<String> paths = extractPaths(parsedInput);
                    if (!paths.isEmpty()) {
                        ArrayNode locs = update.putArray("locations");
                        for (String p : paths) {
                            locs.addObject().put("path", p);
                        }
                    }
                }
            }
            case "terminal" -> {
                update.put("sessionUpdate", AcpProtocol.UPDATE_TOOL_CALL_UPDATE);
                update.put("toolCallId", callId);
                update.put("status", AcpProtocol.TOOL_STATUS_IN_PROGRESS);
                ArrayNode content = update.putArray("content");
                ObjectNode term = content.addObject();
                term.put("type", "terminal");
                term.put("terminalId", event.terminalId());
            }
            case "output" -> {
                update.put("sessionUpdate", AcpProtocol.UPDATE_TOOL_CALL_UPDATE);
                update.put("toolCallId", callId);
                update.put("status", AcpProtocol.TOOL_STATUS_IN_PROGRESS);
                if (event.outputDelta() != null && !event.outputDelta().isEmpty()) {
                    ArrayNode content = update.putArray("content");
                    ObjectNode block = content.addObject();
                    block.put("type", "content");
                    ObjectNode inner = block.putObject("content");
                    inner.put("type", "text");
                    inner.put("text", event.outputDelta());
                }
            }
            case "complete", "denied" -> {
                ToolResult result = event.result();
                boolean failed = "denied".equals(event.phase()) || (result != null && result.isError());
                update.put("sessionUpdate", AcpProtocol.UPDATE_TOOL_CALL_UPDATE);
                update.put("toolCallId", callId);
                update.put("status", failed ? AcpProtocol.TOOL_STATUS_FAILED : AcpProtocol.TOOL_STATUS_COMPLETED);
                if (result != null && result.getTitle() != null && !result.getTitle().isBlank()) {
                    update.put("title", result.getTitle());
                }
                ArrayNode content = update.putArray("content");
                Map<String, Object> meta = result == null ? null : result.getMetadata();
                if (meta != null && meta.get(AcpClientToolBridge.META_TERMINAL_ID) instanceof String termId
                        && !termId.isBlank()) {
                    ObjectNode term = content.addObject();
                    term.put("type", "terminal");
                    term.put("terminalId", termId);
                }
                if (meta != null && meta.get(AcpClientToolBridge.META_DIFF_PATH) instanceof String diffPath
                        && meta.get(AcpClientToolBridge.META_DIFF_NEW) instanceof String newText) {
                    ObjectNode diff = content.addObject();
                    diff.put("type", "diff");
                    diff.put("path", diffPath);
                    if (meta.get(AcpClientToolBridge.META_DIFF_OLD) instanceof String oldText) {
                        diff.put("oldText", oldText);
                    } else {
                        diff.putNull("oldText");
                    }
                    diff.put("newText", newText);
                }
                String out = result == null ? "" : (result.getOutput() == null ? "" : result.getOutput());
                if (!out.isEmpty()) {
                    ObjectNode block = content.addObject();
                    block.put("type", "content");
                    ObjectNode inner = block.putObject("content");
                    inner.put("type", "text");
                    inner.put("text", out);
                    update.put("rawOutput", out);
                }
            }
            default -> {
                return;
            }
        }
        sendSessionUpdate(sid, update);
    }

    private void emitPlanUpdate(String sid, List<AcpProtocol.PlanEntry> entries) {
        if (entries == null) return;
        ObjectNode update = mapper.createObjectNode();
        update.put("sessionUpdate", AcpProtocol.UPDATE_PLAN);
        ArrayNode arr = update.putArray("entries");
        for (AcpProtocol.PlanEntry e : entries) {
            arr.add(e.toJson(mapper));
        }
        sendSessionUpdate(sid, update);
    }

    private void emitUsageUpdate(String sid, UsageSnapshot usage) {
        if (usage == null || usage.contextSize() <= 0) return;
        ObjectNode update = mapper.createObjectNode();
        update.put("sessionUpdate", AcpProtocol.UPDATE_USAGE);
        update.put("used", Math.max(0L, usage.contextUsed()));
        update.put("size", usage.contextSize());
        sendSessionUpdate(sid, update);
    }

    private void emitAvailableCommands(String sid) {
        ObjectNode update = mapper.createObjectNode();
        update.put("sessionUpdate", AcpProtocol.UPDATE_AVAILABLE_COMMANDS);
        ArrayNode arr = update.putArray("availableCommands");
        for (AcpProtocol.AvailableCommand cmd : SLASH_COMMANDS) {
            arr.add(cmd.toJson(mapper));
        }
        sendSessionUpdate(sid, update);
    }

    private void emitCurrentModeUpdate(String sid, String modeId) {
        ObjectNode update = mapper.createObjectNode();
        update.put("sessionUpdate", AcpProtocol.UPDATE_CURRENT_MODE);
        update.put("currentModeId", modeId);
        sendSessionUpdate(sid, update);
    }

    private void emitConfigOptionsUpdate(String sid, ManagedSession session) {
        ObjectNode update = mapper.createObjectNode();
        update.put("sessionUpdate", AcpProtocol.UPDATE_CONFIG_OPTION);
        update.set("configOptions", buildConfigOptionsArray(session));
        sendSessionUpdate(sid, update);
    }

    private void emitSessionInfoUpdate(String sid, String title, long updatedAtMs) {
        ObjectNode update = mapper.createObjectNode();
        update.put("sessionUpdate", AcpProtocol.UPDATE_SESSION_INFO);
        if (title != null) update.put("title", title);
        update.put("updatedAt", Instant.ofEpochMilli(updatedAtMs).toString());
        sendSessionUpdate(sid, update);
    }

    private void sendSessionUpdate(String sid, ObjectNode update) {
        try {
            ObjectNode params = mapper.createObjectNode();
            params.put("sessionId", sid);
            params.set("update", update);
            transport.sendNotification(AcpProtocol.METHOD_SESSION_UPDATE, params);
        } catch (IOException ignored) {
        }
    }

    // ── Response builders & parsers ─────────────────────────────────────────

    private ObjectNode buildSessionSetupResult(ManagedSession session, boolean includeSessionId) {
        ObjectNode result = mapper.createObjectNode();
        if (includeSessionId) {
            result.put("sessionId", session.sessionId());
        }
        ObjectNode modes = result.putObject("modes");
        modes.put("currentModeId", session.currentModeId());
        ArrayNode avail = modes.putArray("availableModes");
        for (AcpProtocol.SessionMode m : session.availableModes()) {
            avail.add(m.toJson(mapper));
        }
        result.set("configOptions", buildConfigOptionsArray(session));
        return result;
    }

    private ArrayNode buildConfigOptionsArray(ManagedSession session) {
        ArrayNode arr = mapper.createArrayNode();
        List<AcpProtocol.ConfigOptionValue> modeVals = new ArrayList<>();
        for (AcpProtocol.SessionMode m : session.availableModes()) {
            modeVals.add(new AcpProtocol.ConfigOptionValue(m.id(), m.name(), m.description()));
        }
        arr.add(new AcpProtocol.ConfigOption(
                "mode", "Mode", "Kompile agent mode", "mode", "select",
                session.currentModeId(), modeVals).toJson(mapper));

        List<AcpProtocol.ConfigOptionValue> modelVals = new ArrayList<>();
        String curModel = session.currentModel();
        if (curModel != null && !curModel.isBlank()) {
            modelVals.add(new AcpProtocol.ConfigOptionValue(curModel, curModel, null));
        }
        for (String m : session.availableModels()) {
            if (m != null && !m.isBlank() && !m.equals(curModel)) {
                modelVals.add(new AcpProtocol.ConfigOptionValue(m, m, null));
            }
        }
        if (!modelVals.isEmpty()) {
            arr.add(new AcpProtocol.ConfigOption(
                    "model", "Model", "Active LLM model", "model", "select",
                    curModel, modelVals).toJson(mapper));
        }

        List<AcpProtocol.ConfigOptionValue> thinkingVals = List.of(
                new AcpProtocol.ConfigOptionValue("default", "Default", "Model default reasoning"),
                new AcpProtocol.ConfigOptionValue("off", "Off", "Disable extended thinking"),
                new AcpProtocol.ConfigOptionValue("low", "Low", "Light reasoning effort"),
                new AcpProtocol.ConfigOptionValue("medium", "Medium", "Balanced reasoning effort"),
                new AcpProtocol.ConfigOptionValue("high", "High", "Deep reasoning effort"));
        arr.add(new AcpProtocol.ConfigOption(
                "thought_level", "Thinking", "Reasoning effort level", "thought_level", "select",
                session.currentThinking(), thinkingVals).toJson(mapper));
        return arr;
    }

    private record ParsedPrompt(String text, List<AttachmentInput> attachments) {}

    static ParsedPrompt parsePromptBlocks(JsonNode promptArray) {
        StringBuilder text = new StringBuilder();
        List<AttachmentInput> attachments = new ArrayList<>();
        if (promptArray == null || !promptArray.isArray()) {
            return new ParsedPrompt("", List.of());
        }
        int resourceIndex = 0;
        for (JsonNode block : promptArray) {
            if (!block.isObject()) continue;
            String type = block.path("type").asText("");
            switch (type) {
                case "text" -> {
                    String t = block.path("text").asText("");
                    if (!t.isEmpty()) {
                        if (text.length() > 0) text.append('\n');
                        text.append(t);
                    }
                }
                case "image" -> {
                    String data = block.path("data").asText("");
                    String mime = block.path("mimeType").asText("image/png");
                    String uri = block.path("uri").asText("acp-image-" + (++resourceIndex));
                    if (!data.isBlank()) {
                        attachments.add(new AttachmentInput(uri, mime, true, data, null));
                    }
                }
                case "resource" -> {
                    JsonNode res = block.path("resource");
                    String uri = res.path("uri").asText("acp-resource-" + (++resourceIndex));
                    String mime = res.path("mimeType").asText("text/plain");
                    if (res.has("text")) {
                        String content = res.path("text").asText("");
                        attachments.add(new AttachmentInput(uri, mime, false, null, content));
                        if (text.length() > 0) text.append('\n');
                        text.append("Attached resource (").append(uri).append("):\n").append(content);
                    } else if (res.has("blob") && mime.startsWith("image/")) {
                        attachments.add(new AttachmentInput(uri, mime, true, res.path("blob").asText(""), null));
                    }
                }
                case "resource_link" -> {
                    String uri = block.path("uri").asText("");
                    String name = block.path("name").asText(uri);
                    String title = block.path("title").asText("");
                    if (!uri.isBlank()) {
                        if (text.length() > 0) text.append('\n');
                        text.append("[Resource: ").append(title.isBlank() ? name : title)
                                .append(" (").append(uri).append(")]");
                    }
                }
                default -> {
                    // Ignore unknown future content block types.
                }
            }
        }
        return new ParsedPrompt(text.toString(), List.copyOf(attachments));
    }

    private Path resolveCwd(JsonNode params) {
        String cwdStr = params == null ? "" : params.path("cwd").asText("");
        if (cwdStr.isBlank()) {
            return options.defaultWorkingDirectory();
        }
        Path p = Path.of(cwdStr);
        if (!p.isAbsolute()) {
            throw new IllegalArgumentException("ACP cwd must be an absolute path: " + cwdStr);
        }
        return p.normalize();
    }

    private String requireSessionId(JsonNode params) {
        String sid = params == null ? "" : params.path("sessionId").asText("");
        if (sid.isBlank()) {
            throw new IllegalArgumentException("Missing required parameter: sessionId");
        }
        return sid;
    }

    private SessionSlot requireSessionSlot(String sid) {
        SessionSlot slot = sessions.get(sid);
        if (slot == null) {
            throw new IllegalArgumentException("Unknown sessionId: " + sid);
        }
        return slot;
    }

    private static String encodeCursor(int offset) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("offset:" + offset).getBytes(StandardCharsets.UTF_8));
    }

    private static int decodeCursor(String cursor) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!decoded.startsWith("offset:")) {
                throw new IllegalArgumentException("Invalid cursor");
            }
            int val = Integer.parseInt(decoded.substring("offset:".length()));
            if (val < 0) throw new IllegalArgumentException("Invalid cursor");
            return val;
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid pagination cursor: " + cursor);
        }
    }

    private static String summarizeTitle(String prompt) {
        String singleLine = prompt.trim().replaceAll("\\s+", " ");
        return singleLine.length() > 72 ? singleLine.substring(0, 69) + "..." : singleLine;
    }

    private JsonNode parseJsonQuietly(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static List<String> extractPaths(JsonNode input) {
        if (input == null || !input.isObject()) return List.of();
        List<String> paths = new ArrayList<>();
        for (String key : List.of("file_path", "path", "Path", "target_path")) {
            String v = input.path(key).asText("");
            if (!v.isBlank()) paths.add(v);
        }
        return paths;
    }

    private static String buildToolTitle(String toolName, String rawInput) {
        if (rawInput == null || rawInput.isBlank()) return toolName;
        String compact = rawInput.trim().replaceAll("\\s+", " ");
        if (compact.length() > 80) compact = compact.substring(0, 77) + "...";
        return toolName + " " + compact;
    }

    private static String resolveVersion() {
        try {
            String[] v = new VersionProvider().getVersion();
            if (v != null && v.length > 0 && v[0] != null) return v[0].trim();
        } catch (Exception ignored) {
        }
        return "0.1.0";
    }

    private void safeSendError(JsonNode id, int code, String message) {
        try {
            transport.sendError(id, code, message);
        } catch (IOException ignored) {
        }
    }

    private ChatConfig loadEffectiveConfig(Path cwd) {
        ChatConfig base = ChatConfig.loadOrFromEnv(cwd);
        return applyOverrides(base, options);
    }

    /**
     * Resolve ACP session configuration using the same {@link SubagentChatConfig} routing logic
     * behind {@code resolve_model}, plus optional session-scoped {@code --credential} pinning.
     */
    private static final int LOCAL_SERVING_STARTUP_TIMEOUT_SECONDS = 180;

    static ChatConfig applyOverrides(ChatConfig base, Options opts) {
        ChatConfig seed = base == null ? new ChatConfig() : base.copy();
        if (seed.getChatMode() == null || seed.getChatMode().isBlank()) {
            seed.setChatMode("standard");
        }
        String effectiveProvider = opts.providerOverride();
        String defaultLocalBaseUrl = null;
        String defaultLocalAuth = null;
        if (present(effectiveProvider)) {
            switch (effectiveProvider.trim().toLowerCase(Locale.ROOT)) {
                case "local" -> effectiveProvider = "kompile-local";
                case "ollama" -> {
                    effectiveProvider = "custom";
                    defaultLocalBaseUrl = "http://localhost:11434/v1";
                    defaultLocalAuth = "none";
                }
                case "vllm" -> {
                    effectiveProvider = "custom";
                    defaultLocalBaseUrl = "http://localhost:8000/v1";
                    defaultLocalAuth = "none";
                }
                case "lmstudio" -> {
                    effectiveProvider = "custom";
                    defaultLocalBaseUrl = "http://localhost:1234/v1";
                    defaultLocalAuth = "none";
                }
                case "samediff-llm" -> {
                    effectiveProvider = "custom";
                    defaultLocalBaseUrl = "http://localhost:8080/v1";
                    defaultLocalAuth = "none";
                }
                default -> { }
            }
        }
        String effectiveAuth = present(opts.authOverride()) ? opts.authOverride() : defaultLocalAuth;
        boolean hasRouteOverride = present(effectiveProvider)
                || present(opts.modelOverride())
                || present(opts.thinkingOverride())
                || present(effectiveAuth);
        ChatConfig cfg = hasRouteOverride
                ? SubagentChatConfig.configure(
                        seed,
                        effectiveProvider,
                        opts.modelOverride(),
                        opts.thinkingOverride(),
                        effectiveAuth)
                : seed;
        if (present(opts.baseUrlOverride())) {
            cfg.setBaseUrl(opts.baseUrlOverride().trim());
        } else if (defaultLocalBaseUrl != null && !present(cfg.getBaseUrl())) {
            cfg.setBaseUrl(defaultLocalBaseUrl);
        }
        if (present(opts.credentialOverride())) {
            cfg.setAuthenticationScope("session");
            // A named setup token moves the Claude Code route off Claude Code's own login.
            if (cfg.isClaudeCliNative() && !present(opts.authOverride())) {
                cfg.setAuthenticationMethod("oauth");
            }
            cfg.setCredentialName(opts.credentialOverride().trim());
        }
        if (cfg.isKompileLocalServing()
                && !present(cfg.getBaseUrl())
                && cfg.getLocalServingBinding() == null) {
            cfg.setLocalServingBinding(
                    LocalServingRuntimePool.bindingFor(cfg, LOCAL_SERVING_STARTUP_TIMEOUT_SECONDS));
        }
        return cfg;
    }

    private static boolean present(String s) {
        return s != null && !s.isBlank();
    }

    // ── Default production ManagedSession backed by AgenticChatLoop ─────────

    private ManagedSession createDefaultSession(
            String sessionId,
            Path cwd,
            List<AcpProtocol.McpServerConfig> mcpServers,
            AcpJsonRpcTransport activeTransport,
            AcpProtocol.ClientCapabilities clientCaps,
            Options opts) throws IOException {
        ChatConfig config = loadEffectiveConfig(cwd);
        if (!config.isValid()) {
            throw new IOException("Kompile chat is not configured; run `kompile chat --setup` "
                    + "or pass --provider / --model.");
        }
        return new KompileLoopSession(sessionId, cwd, config, mcpServers, activeTransport, clientCaps, opts, mapper);
    }

    private static final class SessionSlot implements AutoCloseable {
        final ManagedSession session;
        final Object turnLock = new Object();
        final AtomicReference<AtomicBoolean> activeCancel = new AtomicReference<>();
        volatile String title;
        volatile long updatedAtMs = System.currentTimeMillis();

        SessionSlot(ManagedSession session) {
            this.session = session;
        }

        AtomicBoolean beginTurn() {
            AtomicBoolean flag = new AtomicBoolean(false);
            activeCancel.set(flag);
            return flag;
        }

        void endTurn() {
            activeCancel.set(null);
        }

        void cancelActiveTurn() {
            AtomicBoolean flag = activeCancel.get();
            if (flag != null) {
                flag.set(true);
            }
            session.cancelActiveTurn();
        }

        @Override
        public void close() {
            cancelActiveTurn();
            session.close();
        }
    }

    /** Production {@link ManagedSession} driving Kompile's real {@link AgenticChatLoop}. */
    private static final class KompileLoopSession implements ManagedSession {
        private final String sessionId;
        private final Path cwd;
        private final ChatConfig config;
        private final ObjectMapper mapper;
        private final AgentRegistry agentRegistry;
        private final PermissionService permissionService;
        private final AcpPermissionBridge permissionBridge;
        private final BackgroundProcessManager processManager;
        private final McpBundleToolLoader workspaceMcpLoader;
        private final McpBundleToolLoader explicitMcpLoader;
        private final AcpCapturingLlmClient llmClient;
        private final AgenticChatLoop loop;
        private final EnforcerJudge inlineEnforcerJudge;
        private final ChatHistory history;
        private final AtomicReference<Consumer<ToolEvent>> activeToolSink = new AtomicReference<>();
        private final AtomicReference<Consumer<List<AcpProtocol.PlanEntry>>> activePlanSink = new AtomicReference<>();
        private final AtomicReference<Consumer<UsageSnapshot>> activeUsageSink = new AtomicReference<>();
        private final AtomicReference<String> activeToolCallId = new AtomicReference<>();
        private final AtomicLong turnInputTokens = new AtomicLong();
        private final AtomicLong turnOutputTokens = new AtomicLong();
        private final AtomicLong turnCacheReadTokens = new AtomicLong();
        private final AtomicLong turnCacheWriteTokens = new AtomicLong();
        private volatile String currentMode;

        KompileLoopSession(
                String sessionId,
                Path cwd,
                ChatConfig config,
                List<AcpProtocol.McpServerConfig> mcpServers,
                AcpJsonRpcTransport transport,
                AcpProtocol.ClientCapabilities clientCaps,
                Options opts,
                ObjectMapper mapper) throws IOException {
            this.sessionId = sessionId;
            this.cwd = cwd.toAbsolutePath().normalize();
            this.config = config;
            this.mapper = mapper;

            this.agentRegistry = new AgentRegistry();
            new CustomAgentLoader(this.cwd).loadAll().values().forEach(agentRegistry::register);
            this.currentMode = agentRegistry.get(opts.defaultAgent()) != null ? opts.defaultAgent() : "coder";

            this.permissionService = new PermissionService();
            if (opts.skipPermissions()) {
                permissionService.setAutoApproveAll(true);
            }
            this.permissionBridge = new AcpPermissionBridge(sessionId, transport, mapper, permissionService);
            this.permissionBridge.install();

            CoordinationStateManager coordinationManager =
                    new CoordinationStateManager(this.cwd, sessionId, mapper);
            this.processManager = new BackgroundProcessManager(sessionId, this.cwd);
            TerminalRenderer renderer = new TerminalRenderer();
            RoleManager roleManager = new RoleManager(this.cwd);

            ToolRegistry toolRegistry;
            if (opts.noTools()) {
                toolRegistry = new ToolRegistry(mapper);
                this.workspaceMcpLoader = null;
                this.explicitMcpLoader = null;
            } else {
                toolRegistry = ToolRegistryFactory.create(
                        mapper, "", agentRegistry, permissionService, renderer, processManager,
                        config, roleManager, null, this.cwd, coordinationManager);

                // Install client fs/* and terminal/* tool delegation when advertised by the ACP client.
                AcpClientToolBridge.install(
                        toolRegistry,
                        sessionId,
                        transport,
                        clientCaps,
                        opts.enableClientFs(),
                        opts.enableClientTerminal(),
                        termId -> {
                            Consumer<ToolEvent> sink = activeToolSink.get();
                            String cid = activeToolCallId.get();
                            if (sink != null && cid != null) {
                                sink.accept(new ToolEvent("terminal", cid, "bash", null, null, null, termId));
                            }
                        });

                this.workspaceMcpLoader = McpBundleToolLoader.load(this.cwd, toolRegistry, sessionId);
                this.explicitMcpLoader = McpBundleToolLoader.loadExplicit(mcpServers, this.cwd, toolRegistry, sessionId);
            }

            this.llmClient = new AcpCapturingLlmClient(config, mapper, this.cwd);
            if (opts.noTools()) {
                this.llmClient.runToolFree(true, config.getThinking());
            } else if (mcpServers != null && !mcpServers.isEmpty()) {
                this.llmClient.setAdditionalMcpServers(mcpServers);
            }
            ProjectChatContext projectContext = ProjectChatContext.load(this.cwd);

            this.loop = new AgenticChatLoop(
                    null, mapper, toolRegistry, permissionService, agentRegistry,
                    this.cwd, llmClient, processManager, projectContext.skillRegistry());
            this.loop.setWorkflowGlobalEnabled(
                    !opts.noTools() && HarnessConfig.load(mapper).isJudgeGlobalEnabled());
            if (opts.noTools()) {
                this.loop.setMemoryMandateAllowed(false);
            }
            this.loop.configureConversationSession(sessionId);
            this.loop.setCoordinationManager(coordinationManager);
            this.loop.setReminderManager(new ReminderManager(mapper, sessionId, this.cwd));
            this.inlineEnforcerJudge = loadInlineEnforcerIfConfigured(
                    this.loop, this.cwd, this.llmClient, this.mapper, sessionId, opts.noTools());
            this.loop.setAgentConfig(agentRegistry.get(currentMode));
            this.loop.setPlanningMode("planner".equalsIgnoreCase(currentMode));

            long contextWindow = Math.max(128_000L, config.getContextWindowTokens() > 0
                    ? config.getContextWindowTokens() : 200_000L);
            this.loop.setSessionMetrics(new ChatSessionMetrics(sessionId) {
                @Override
                public void recordTokenUsage(long input, long output, long cacheRead, long cacheCreation) {
                    super.recordTokenUsage(input, output, cacheRead, cacheCreation);
                    turnInputTokens.addAndGet(Math.max(0L, input));
                    turnOutputTokens.addAndGet(Math.max(0L, output));
                    turnCacheReadTokens.addAndGet(Math.max(0L, cacheRead));
                    turnCacheWriteTokens.addAndGet(Math.max(0L, cacheCreation));
                    Consumer<UsageSnapshot> sink = activeUsageSink.get();
                    if (sink != null) {
                        sink.accept(new UsageSnapshot(input, output, cacheRead, cacheCreation,
                                input + cacheRead, contextWindow));
                    }
                }
            });

            this.loop.setToolActivityListener(new AgenticChatLoop.ToolActivityListener() {
                @Override
                public void onToolStart(String callId, String toolName, String rawInput) {
                    activeToolCallId.set(callId);
                    JsonNode parsed = null;
                    try {
                        if (rawInput != null && !rawInput.isBlank()) parsed = mapper.readTree(rawInput);
                    } catch (Exception ignored) {
                    }
                    permissionBridge.setActiveToolCall(new AcpPermissionBridge.ActiveToolCall(
                            callId, toolName, buildToolTitle(toolName, rawInput),
                            AcpProtocol.mapToolKind(toolName), parsed, extractPaths(parsed)));
                    Consumer<ToolEvent> sink = activeToolSink.get();
                    if (sink != null) {
                        sink.accept(new ToolEvent("start", callId, toolName, rawInput, null, null, null));
                    }
                }

                @Override
                public void onToolOutput(String callId, String toolName, String rawInput, String delta) {
                    Consumer<ToolEvent> sink = activeToolSink.get();
                    if (sink != null && delta != null && !delta.isEmpty()) {
                        sink.accept(new ToolEvent("output", callId, toolName, rawInput, delta, null, null));
                    }
                }

                @Override
                public void onToolComplete(String callId, String toolName, String rawInput, ToolResult result) {
                    permissionBridge.clearActiveToolCall();
                    activeToolCallId.compareAndSet(callId, null);
                    Consumer<ToolEvent> sink = activeToolSink.get();
                    if (sink != null) {
                        sink.accept(new ToolEvent("complete", callId, toolName, rawInput, null, result, null));
                    }
                    maybeEmitPlanFromTodoResult(toolName, result);
                }

                @Override
                public void onToolDenied(String callId, String toolName, String rawInput, String reason) {
                    permissionBridge.clearActiveToolCall();
                    activeToolCallId.compareAndSet(callId, null);
                    Consumer<ToolEvent> sink = activeToolSink.get();
                    if (sink != null) {
                        sink.accept(new ToolEvent("denied", callId, toolName, rawInput, null,
                                ToolResult.error(reason == null ? "Tool denied" : reason), null));
                    }
                }
            });

            this.history = new ChatHistory(sessionId, opts.kompileHome());
            this.history.open("acp://local", currentMode, false, this.cwd);
        }

        private void maybeEmitPlanFromTodoResult(String toolName, ToolResult result) {
            if (result == null || result.getMetadata() == null) return;
            if (!"todowrite".equals(toolName) && !"todo_apply_batch".equals(toolName)) return;
            Object rawTodos = result.getMetadata().get(TodoWriteTool.TASKS_METADATA);
            if (!(rawTodos instanceof JsonNode array) || !array.isArray()) return;
            List<AcpProtocol.PlanEntry> entries = new ArrayList<>();
            for (JsonNode item : array) {
                String subject = item.path("subject").asText("");
                String desc = item.path("description").asText("");
                String content = subject.isBlank() ? desc : subject;
                String status = item.path("status").asText("pending");
                if ("cancelled".equalsIgnoreCase(status)) continue;
                String priority = item.path("priority").asText("medium");
                entries.add(new AcpProtocol.PlanEntry(content, priority, status));
            }
            Consumer<List<AcpProtocol.PlanEntry>> planSink = activePlanSink.get();
            if (planSink != null) {
                planSink.accept(entries);
            }
        }

        @Override public String sessionId() { return sessionId; }
        @Override public Path workingDirectory() { return cwd; }
        @Override public String currentModeId() { return currentMode; }

        @Override
        public List<AcpProtocol.SessionMode> availableModes() {
            List<AcpProtocol.SessionMode> modes = new ArrayList<>();
            for (AgentConfig agent : agentRegistry.getPrimaryAgents()) {
                modes.add(new AcpProtocol.SessionMode(
                        agent.getName(),
                        agent.getDisplayName() != null ? agent.getDisplayName() : agent.getName(),
                        agent.getDescription()));
            }
            if (modes.isEmpty()) {
                modes.add(new AcpProtocol.SessionMode("coder", "Coder", "Full development agent"));
            }
            return List.copyOf(modes);
        }

        @Override
        public String currentModel() {
            return config.getModel() == null ? "" : config.getModel();
        }

        @Override
        public List<String> availableModels() {
            String current = currentModel();
            return current.isBlank() ? List.of() : List.of(current);
        }

        @Override
        public String currentThinking() {
            String t = config.getThinking();
            return (t == null || t.isBlank()) ? "default" : t;
        }

        @Override
        public void setMode(String modeId) {
            AgentConfig agent = agentRegistry.get(modeId);
            if (agent == null) {
                throw new IllegalArgumentException("Unknown Kompile mode/agent: " + modeId);
            }
            this.currentMode = agent.getName();
            this.loop.setAgentConfig(agent);
            this.loop.setPlanningMode("planner".equalsIgnoreCase(agent.getName()));
        }

        @Override
        public void setModel(String modelId) {
            if (modelId == null || modelId.isBlank()) {
                throw new IllegalArgumentException("Model ID must not be blank");
            }
            config.setModel(modelId.trim());
        }

        @Override
        public void setThinking(String thinking) {
            if (thinking == null || thinking.isBlank() || "default".equalsIgnoreCase(thinking)) {
                config.setThinking(null);
            } else {
                config.setThinking(thinking.trim().toLowerCase(Locale.ROOT));
            }
        }

        @Override
        public void clearHistory() {
            llmClient.clearHistory();
        }

        @Override
        public void restoreTurns(List<ChatHistory.Turn> turns) {
            if (turns != null && !turns.isEmpty()) {
                loop.restoreHistory(turns);
            }
        }

        @Override
        public TurnOutcome runTurn(PromptTurnRequest request, AtomicBoolean cancelSignal) {
            turnInputTokens.set(0L);
            turnOutputTokens.set(0L);
            turnCacheReadTokens.set(0L);
            turnCacheWriteTokens.set(0L);

            llmClient.setSinks(request.onTextChunk(), request.onThoughtChunk());
            activeToolSink.set(request.onToolEvent());
            activePlanSink.set(request.onPlanUpdate());
            activeUsageSink.set(request.onUsageUpdate());
            loop.setCancelSignal(cancelSignal);
            if (request.attachments() != null && !request.attachments().isEmpty()) {
                loop.setPendingAttachments(request.attachments());
            }

            long startMs = System.currentTimeMillis();
            history.logUserMessage(request.text());
            try {
                String response = loop.chat(request.text(), sessionId, currentMode, null, false);
                if (response != null && !response.isEmpty() && !llmClient.didStreamText()) {
                    request.onTextChunk().accept(response);
                }
                history.logAgentResponse(currentMode, response == null ? "" : response,
                        llmClient.consumeTurnThinking(),
                        Math.max(0L, System.currentTimeMillis() - startMs));
                String stopReason = cancelSignal.get() ? AcpProtocol.STOP_CANCELLED : AcpProtocol.STOP_END_TURN;
                return new TurnOutcome(stopReason, response == null ? "" : response,
                        turnInputTokens.get(), turnOutputTokens.get(),
                        turnCacheReadTokens.get(), turnCacheWriteTokens.get());
            } finally {
                llmClient.clearSinks();
                activeToolSink.set(null);
                activePlanSink.set(null);
                activeUsageSink.set(null);
            }
        }

        @Override
        public void cancelActiveTurn() {
            permissionBridge.cancelPending();
            loop.cancelActiveTurn();
        }

        @Override
        public void close() {
            cancelActiveTurn();
            if (inlineEnforcerJudge != null) {
                try { inlineEnforcerJudge.close(); } catch (Exception ignored) {}
            }
            if (explicitMcpLoader != null) {
                try { explicitMcpLoader.close(); } catch (Exception ignored) {}
            }
            if (workspaceMcpLoader != null) {
                try { workspaceMcpLoader.close(); } catch (Exception ignored) {}
            }
            try { llmClient.close(); } catch (Exception ignored) {}
            try { processManager.close(); } catch (Exception ignored) {}
            try { history.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * Auto-load {@code .kompile/enforcer-config.json} into an ACP session's {@link AgenticChatLoop},
     * matching interactive {@code ChatRepl.loadInlineEnforcer} parity for both keyword and LLM-judge
     * rules. Returns the owned {@link EnforcerJudge} (if one was created) so the session can close it
     * cleanly on teardown, or {@code null} when disabled or running in deterministic keyword mode.
     */
    static EnforcerJudge loadInlineEnforcerIfConfigured(
            AgenticChatLoop loop,
            Path cwd,
            DirectLlmClient llmClient,
            ObjectMapper mapper,
            String sessionId,
            boolean noTools) {
        if (loop == null || cwd == null || noTools) {
            return null;
        }
        HarnessConfig harnessConfig = HarnessConfig.load(mapper);
        if (harnessConfig == null || !harnessConfig.isJudgeGlobalEnabled()) {
            return null;
        }
        EnforcerConfig enforcerConfig = EnforcerConfig.load(cwd);
        if (enforcerConfig == null || !enforcerConfig.isEnforcementEnabled()) {
            return null;
        }
        try {
            String rulesText = enforcerConfig.buildRulesText(cwd);
            if (rulesText == null || rulesText.isBlank()) {
                return null;
            }
            EnforcerPolicy policy = new EnforcerPolicy(rulesText, enforcerConfig.getMaxCorrections(), false);
            if (enforcerConfig.isKeywordMode()) {
                EnforcerEvaluator evaluator = KeywordEnforcerEvaluator.fromPolicy(policy, mapper, enforcerConfig);
                if (evaluator != null && evaluator.isAvailable()) {
                    loop.setInlineEnforcer(evaluator, policy, enforcerConfig.getMaxCorrections());
                    loop.setInlineEnforcerEnabled(true);
                }
                return null;
            }
            if (enforcerConfig.getJudgeMode() != null && !enforcerConfig.getJudgeMode().isBlank()) {
                harnessConfig.setJudgeMode(enforcerConfig.getJudgeMode());
            }
            if (enforcerConfig.getJudgeProvider() != null && !enforcerConfig.getJudgeProvider().isBlank()) {
                harnessConfig.setJudgeProvider(enforcerConfig.getJudgeProvider());
            }
            if (enforcerConfig.getJudgeModel() != null && !enforcerConfig.getJudgeModel().isBlank()) {
                harnessConfig.setJudgeModel(enforcerConfig.getJudgeModel());
            }
            if (enforcerConfig.getJudgeApiKey() != null && !enforcerConfig.getJudgeApiKey().isBlank()) {
                harnessConfig.setJudgeApiKey(enforcerConfig.getJudgeApiKey());
            }
            if (enforcerConfig.getJudgeBaseUrl() != null && !enforcerConfig.getJudgeBaseUrl().isBlank()) {
                harnessConfig.setJudgeBaseUrl(enforcerConfig.getJudgeBaseUrl());
            }
            JudgeBackend backend = JudgeBackendFactory.create(llmClient, harnessConfig, mapper);
            if (backend != null && backend.isAvailable()) {
                EnforcerJudge judge = new EnforcerJudge(backend, mapper);
                if (sessionId != null && !sessionId.isBlank()) {
                    judge.setJudgementLog(JudgementLog.forSession(sessionId));
                }
                loop.setInlineEnforcer(judge, policy, enforcerConfig.getMaxCorrections());
                loop.setInlineEnforcerEnabled(true);
                return judge;
            }
        } catch (Exception ignored) {
            // Fail open if config is malformed or judge backend is unavailable in headless ACP mode.
        }
        return null;
    }

    private static final class AcpCapturingLlmClient extends DirectLlmClient {
        private volatile Consumer<String> textSink;
        private volatile Consumer<String> thoughtSink;
        private final AtomicBoolean streamedAny = new AtomicBoolean(false);

        AcpCapturingLlmClient(ChatConfig config, ObjectMapper mapper, Path workingDirectory) {
            super(config, mapper, workingDirectory);
        }

        private final StringBuilder capturedThinking = new StringBuilder();
        private boolean thinkingBoundary;

        void setSinks(Consumer<String> textSink, Consumer<String> thoughtSink) {
            this.streamedAny.set(false);
            synchronized (capturedThinking) {
                capturedThinking.setLength(0);
                thinkingBoundary = false;
            }
            this.textSink = textSink;
            this.thoughtSink = thoughtSink;
        }

        void clearSinks() {
            this.textSink = null;
            this.thoughtSink = null;
        }

        String consumeTurnThinking() {
            synchronized (capturedThinking) {
                String trimmed = capturedThinking.toString().trim();
                capturedThinking.setLength(0);
                thinkingBoundary = false;
                return trimmed.isEmpty() ? null : trimmed;
            }
        }

        boolean didStreamText() {
            return streamedAny.get();
        }

        @Override
        protected void printStreamingChunk(String chunk) {
            if (chunk == null || chunk.isEmpty()) return;
            streamedAny.set(true);
            synchronized (capturedThinking) {
                if (!capturedThinking.isEmpty()) thinkingBoundary = true;
            }
            Consumer<String> sink = textSink;
            if (sink != null) sink.accept(chunk);
        }

        @Override
        protected void printThinkingChunk(String chunk) {
            if (chunk == null || chunk.isEmpty()) return;
            synchronized (capturedThinking) {
                if (thinkingBoundary && !capturedThinking.isEmpty()) capturedThinking.append("\n\n");
                thinkingBoundary = false;
                capturedThinking.append(chunk);
            }
            Consumer<String> sink = thoughtSink;
            if (sink != null) sink.accept(chunk);
        }
    }
}
