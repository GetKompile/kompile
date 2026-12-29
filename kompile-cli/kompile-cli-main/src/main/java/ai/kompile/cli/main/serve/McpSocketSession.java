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

package ai.kompile.cli.main.serve;

import ai.kompile.cli.common.metrics.ModelUsageScope;
import ai.kompile.cli.common.metrics.ToolCallUsage;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ToolUsageAccounting;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.enforcer.EnforcerToolCallDecision;
import ai.kompile.cli.main.chat.enforcer.EnforcerToolCallGuard;
import ai.kompile.cli.main.chat.gateway.CliToolGatewayInterceptor;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.*;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphAssertTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphExplainTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphMebnTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphQueryTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphSubscribeTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphVerifyTool;
import ai.kompile.cli.main.chat.tools.grounding.GraphReasonTool;
import ai.kompile.cli.main.codeindex.CodeIndexSessionBrief;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.extensions.OptionalToolAvailability;
import ai.kompile.cli.mcp.stdio.DirectSubagentRunnerStdio;
import ai.kompile.cli.mcp.stdio.McpToolAuditLogger;
import ai.kompile.cli.mcp.stdio.StdioEnforcerTool;
import ai.kompile.cli.mcp.stdio.StdioMultiTaskTool;
import ai.kompile.cli.mcp.stdio.StdioPostFeedbackTool;
import ai.kompile.cli.mcp.stdio.StdioQuorumTaskTool;
import ai.kompile.cli.mcp.stdio.TaskLineage;
import ai.kompile.cli.main.chat.tools.SourcesTool;
import ai.kompile.cli.mcp.stdio.StdioTaskTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Handles a single MCP client connection over a Unix domain socket.
 * <p>
 * Each connection gets its own working directory and tool context,
 * but shares the {@link SharedResourcePool} (ObjectMapper, registries, etc.)
 * with all other connections — this is where the memory savings come from.
 * <p>
 * Protocol: newline-delimited JSON-RPC 2.0, same as {@code McpStdioCommand}.
 */
public class McpSocketSession implements Runnable {

    private final SocketChannel channel;
    private final SharedResourcePool pool;
    private final String sessionId;
    private final Runnable onClose;
    private final ToolResultReferenceCache resultReferenceCache;

    /** Per-session tool map — built lazily in background after first initialize request. */
    private final ConcurrentHashMap<String, ToolDef> tools = new ConcurrentHashMap<>();
    private final AtomicBoolean toolsReady = new AtomicBoolean(false);
    private volatile Path workDir;
    /** Code-index guidance and this client's project status for initialize. */
    volatile CodeIndexSessionBrief sessionBrief;
    private volatile String requestedProfile = "full";
    private volatile Set<String> allowedToolIds;
    /**
     * The delegating runner's {@code KOMPILE_SUBAGENT_DEPTH} for this connection,
     * from the socket header. The daemon JVM's own env is not this client's: two
     * MCP clients — one a lead chat, one a subagent — can share one daemon.
     */
    private volatile String headerSubagentDepth;
    private volatile boolean headerHookRunning;

    void configureClientContext(JsonNode header) {
        headerSubagentDepth = header.hasNonNull(ai.kompile.cli.main.chat.agent.SubagentDelegationGuard.DEPTH_ENV)
                ? header.path(ai.kompile.cli.main.chat.agent.SubagentDelegationGuard.DEPTH_ENV).asText() : null;
        headerHookRunning = header.path("hookRunning").asBoolean(false);
    }
    private volatile CoordinationStateManager coordinator;
    private volatile HighMemoryToolCallGuard highMemoryToolCallGuard;
    private volatile EnforcerToolCallGuard enforcerGuard;
    private final ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Tracker failedEditTracker =
            new ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Tracker();
    private ai.kompile.cli.main.chat.enforcer.JudgeControl mcpJudgeControl;

    private synchronized ai.kompile.cli.main.chat.enforcer.JudgeControl mcpJudgeControl() {
        if (mcpJudgeControl == null) mcpJudgeControl = ai.kompile.cli.main.chat.enforcer.JudgeControl.load(sessionId);
        return mcpJudgeControl;
    }
    private volatile CliToolGatewayInterceptor gatewayInterceptor;
    private volatile McpToolAuditLogger auditLogger;

    /** Output writer for sending notifications. */
    private volatile OutputStreamWriter mcpOut;
    private volatile ObjectMapper sessionOm;

    public McpSocketSession(SocketChannel channel, SharedResourcePool pool,
                            String sessionId, Runnable onClose) {
        this(channel, pool, sessionId, onClose, new ToolResultReferenceCache());
    }

    McpSocketSession(SocketChannel channel, SharedResourcePool pool, String sessionId,
                     Runnable onClose, ToolResultReferenceCache resultReferenceCache) {
        this.channel = channel;
        this.pool = pool;
        this.sessionId = sessionId;
        this.onClose = onClose;
        this.resultReferenceCache = resultReferenceCache;
    }

    @Override
    public void run() {
        try (InputStream rawIn = Channels.newInputStream(channel);
             OutputStream rawOut = Channels.newOutputStream(channel)) {

            BufferedReader in = new BufferedReader(new InputStreamReader(rawIn, StandardCharsets.UTF_8));
            mcpOut = new OutputStreamWriter(rawOut, StandardCharsets.UTF_8);
            sessionOm = pool.objectMapper();

            // First line is the protocol header: {"type":"mcp","workDir":"/path"}
            String headerLine = in.readLine();
            if (headerLine == null) return;

            JsonNode header = sessionOm.readTree(headerLine);
            String workDirStr = header.has("workDir") ? header.get("workDir").asText() : null;
            this.workDir = workDirStr != null ? Paths.get(workDirStr) : pool.defaultWorkDir();
            resultReferenceCache.configureOutputBudget(this.workDir);
            // Resolved per client on the brief's own thread; initialize waits only within its budget.
            this.sessionBrief = CodeIndexSessionBrief.start(workDir);
                        this.requestedProfile = header.path("profile").asText("full");
            this.allowedToolIds = parseAllowedToolIds(header.get("allowedTools"));
            configureClientContext(header);
            this.gatewayInterceptor = CliToolGatewayInterceptor.fromConfig(sessionOm);
            this.auditLogger = new McpToolAuditLogger(
                    sessionId, "kompile-daemon", "mcp-daemon", workDir, sessionOm);
            String enforcerPolicyFile = header.has("enforcerPolicyFile")
                    ? header.get("enforcerPolicyFile").asText(null) : null;
            this.enforcerGuard = EnforcerToolCallGuard
                    .fromPolicyFile(enforcerPolicyFile, sessionOm);
            if (enforcerGuard != null && enforcerGuard.isActive()) {
                System.err.println("[daemon] Enforcer MCP guard active (" + enforcerGuard.describe() + ")");
            }

            System.err.println("[daemon] MCP session " + sessionId + " started (workDir="
                    + workDir + ", profile=" + requestedProfile + ")");

            // Build tools in background so the event loop can handle
            // initialize/ping immediately — prevents Claude Code timeout.
            Thread initThread = new Thread(() -> {
                try {
                    Map<String, ToolDef> builtTools = buildToolMap(sessionOm, workDir);
                    retainAllowedTools(builtTools, allowedToolIds);
                    tools.putAll(builtTools);
                    toolsReady.set(true);
                    System.err.println("[daemon] MCP session " + sessionId + " tools ready (" + tools.size() + " tools)");
                } catch (Exception e) {
                    System.err.println("[daemon] MCP session " + sessionId + " tool init error: " + e.getMessage());
                    toolsReady.set(true); // unblock even on error
                }
            }, "daemon-tool-init-" + sessionId);
            initThread.setDaemon(true);
            initThread.start();

            // Standard MCP JSON-RPC loop — same protocol as McpStdioCommand.
            // Tool calls dispatched to a thread pool so long-running tools
            // don't block ping responses (which would cause Claude Code to drop).
            ExecutorService toolExecutor =
                    Executors.newCachedThreadPool(r -> {
                        Thread t = new Thread(r, "daemon-tool-exec-" + sessionId);
                        t.setDaemon(true);
                        return t;
                    });
            try {
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.trim().isEmpty()) continue;
                    try {
                        JsonNode msg = sessionOm.readTree(line);
                        String msgMethod = msg.path("method").asText("");

                        // Dispatch tool calls to background thread so pings stay responsive
                        if ("tools/call".equals(msgMethod)) {
                            final JsonNode toolMsg = msg;
                            toolExecutor.submit(() -> {
                                try {
                                    JsonNode response = handleMessage(toolMsg, sessionOm);
                                    if (response != null) {
                                        synchronized (mcpOut) {
                                            mcpOut.write(sessionOm.writeValueAsString(response) + "\n");
                                            mcpOut.flush();
                                        }
                                    }
                                } catch (Exception e) {
                                    System.err.println("[daemon] MCP session " + sessionId + " tool exec error: " + e.getMessage());
                                }
                            });
                        } else {
                            JsonNode response = handleMessage(msg, sessionOm);
                            if (response != null) {
                                synchronized (mcpOut) {
                                    mcpOut.write(sessionOm.writeValueAsString(response) + "\n");
                                    mcpOut.flush();
                                }
                            }
                        }
                    } catch (Exception e) {
                        System.err.println("[daemon] MCP session " + sessionId + " error: " + e.getMessage());
                    }
                }
            } finally {
                toolExecutor.shutdownNow();
            }
        } catch (IOException e) {
            // Client disconnected — normal for Unix sockets
        } finally {
            System.err.println("[daemon] MCP session " + sessionId + " closed");
            if (enforcerGuard != null) enforcerGuard.close();
            if (coordinator != null) coordinator.shutdown();
            try { channel.close(); } catch (IOException ignored) {}
            onClose.run();
        }
    }

    JsonNode handleMessage(JsonNode msg, ObjectMapper om) {
        JsonNode idNode = msg.get("id");
        JsonNode methodNode = msg.get("method");
        if (methodNode == null) return null;

        String method = methodNode.asText();
        JsonNode params = msg.get("params");

        try {
            ObjectNode result = om.createObjectNode();
            result.put("jsonrpc", "2.0");
            if (idNode != null) result.set("id", idNode);

            switch (method) {
                case "initialize" -> {
                    ObjectNode initResult = om.createObjectNode();
                    initResult.put("protocolVersion", "2024-11-05");
                    ObjectNode caps = initResult.putObject("capabilities");
                    // listChanged=false — Claude Code drops MCP connections when it
                    // receives tools/list_changed notifications.
                    caps.putObject("tools").put("listChanged", false);
                    caps.putObject("prompts").put("listChanged", false);
                    caps.putObject("logging");
                    ObjectNode serverInfo = initResult.putObject("serverInfo");
                    serverInfo.put("name", "kompile-daemon");
                    serverInfo.put("version", "0.1.0-SNAPSHOT");
                    CodeIndexSessionBrief brief = sessionBrief;
                    initResult.put("instructions",
                            brief != null ? brief.instructions() : CodeIndexSessionBrief.GUIDANCE);
                    result.set("result", initResult);
                }

                case "notifications/initialized", "notifications/cancelled",
                     "notifications/progress", "notifications/roots/list_changed" -> {
                    return null;
                }

                case "tools/list" -> {
                    // Wait for background tool initialization (max 30s)
                    waitForTools();
                    boolean hideDelegation =
                            ai.kompile.cli.main.chat.agent.SubagentDelegationGuard.isSubagent(headerSubagentDepth);
                    ObjectNode toolsResult = om.createObjectNode();
                    var toolsArray = toolsResult.putArray("tools");
                    for (ToolDef td : tools.values()) {
                        if (hideDelegation && ai.kompile.cli.main.chat.agent.SubagentDelegationGuard
                                .DELEGATION_TOOLS.contains(td.name())) {
                            continue;
                        }
                        var toolObj = toolsArray.addObject();
                        toolObj.put("name", td.name());
                        toolObj.put("description", td.description());
                        toolObj.set("inputSchema", td.schema());
                        if (td.annotations() != null) {
                            toolObj.set("annotations", td.annotations().toJsonNode());
                        }
                    }
                    result.set("result", toolsResult);
                }

                case "tools/call" -> {
                    // Wait for background tool initialization if needed
                    waitForTools();
                    String toolName = params.path("name").asText();
                    JsonNode args = params.path("arguments");

                    // Extract progress token
                    String progressToken = null;
                    JsonNode metaNode = params.path("_meta");
                    if (metaNode.isObject()) {
                        JsonNode pt = metaNode.get("progressToken");
                        if (pt != null && !pt.isNull()) {
                            progressToken = pt.isTextual() ? pt.asText() : String.valueOf(pt.asInt());
                        }
                    }

                    @SuppressWarnings("unchecked")
                    Map<String, Object> originalArgMap = args != null && !args.isMissingNode() && !args.isNull()
                            ? om.convertValue(args, Map.class)
                            : new LinkedHashMap<>();
                    if (originalArgMap == null) {
                        originalArgMap = new LinkedHashMap<>();
                    }
                    Map<String, Object> argMap = new LinkedHashMap<>(originalArgMap);

                    ToolDef td = tools.get(toolName);
                    if (ai.kompile.cli.main.chat.agent.SubagentDelegationGuard
                            .blocksWithDepth(toolName, headerSubagentDepth)) {
                        ObjectNode callResult = om.createObjectNode();
                        callResult.putArray("content").addObject().put("type", "text")
                                .put("text", ai.kompile.cli.main.chat.agent.SubagentDelegationGuard.message(toolName));
                        callResult.put("isError", true);
                        result.set("result", callResult);
                    } else if (td == null) {
                        String unavailable = OptionalToolAvailability.unavailableMessage(toolName).orElse(null);
                        String errorText = unavailable != null ? unavailable : "Unknown tool: " + toolName;
                        ObjectNode callResult = om.createObjectNode();
                        callResult.putArray("content").addObject()
                                .put("type", "text").put("text", errorText);
                        callResult.put("isError", true);
                        result.set("result", callResult);
                        if (auditLogger != null) {
                            auditLogger.recordDecision(toolName, originalArgMap, null,
                                    unavailable != null ? "optional_tool_unavailable" : "unknown_tool",
                                    errorText, true, 0);
                        }
                    } else {
                        String auditDecision = "executed";
                        String auditReason = null;

                        var gatewayDecision = evaluateGatewayToolCall(toolName, argMap);
                        if (gatewayDecision != null) {
                            if (gatewayDecision.action
                                    == CliToolGatewayInterceptor.InterceptAction.BLOCK) {
                                result.set("result", gatewayBlockedCallResult(om, gatewayDecision.reason));
                                if (auditLogger != null) {
                                    auditLogger.recordDecision(toolName, originalArgMap, argMap,
                                            "gateway_blocked", gatewayDecision.reason, true, 0);
                                }
                                return result;
                            } else if (gatewayDecision.action
                                    == CliToolGatewayInterceptor.InterceptAction.REWRITE
                                    && gatewayDecision.rewrittenArgs != null) {
                                argMap = new LinkedHashMap<>(gatewayDecision.rewrittenArgs);
                                auditDecision = "gateway_rewritten";
                                auditReason = gatewayDecision.reason;
                            }
                        }

                        var guardDecision = evaluateEnforcerToolCall(toolName, argMap);
                        if (guardDecision != null && !guardDecision.isAllowed()) {
                            result.set("result", blockedCallResult(om, guardDecision));
                            if (auditLogger != null) {
                                auditLogger.recordDecision(toolName, originalArgMap, argMap,
                                        "enforcer_blocked", guardDecision.blockMessage(), true, 0);
                            }
                            return result;
                        } else {
                            if (guardDecision != null && guardDecision.isRewrite()) {
                                argMap = new LinkedHashMap<>(guardDecision.getRewrittenArgs());
                                auditDecision = "enforcer_rewritten";
                                auditReason = appendAuditReason(auditReason, guardDecision.getReason());
                            }
                            if (progressToken != null) sendProgress(om, progressToken, 0, 1);

                            long callStart = System.currentTimeMillis();
                            // Same per-call usage accounting as the stdio server: model usage made
                            // inside the tool (a subagent's requests) is charged to this call.
                            ToolUsageAccounting.Invocation usage = ToolUsageAccounting.shared().begin(
                                    sessionId, toolName, "kompile-daemon", "mcp-daemon", args, null);
                            ToolResult tr;
                            if (usage != null) usage.open();
                            try {
                                tr = td.executor().apply(argMap);
                            } catch (RuntimeException failure) {
                                if (usage != null) {
                                    usage.finish(ToolResult.error(String.valueOf(failure.getMessage())), null,
                                            ToolCallUsage.ExecutionOutcome.EXECUTION_FAILED);
                                }
                                throw failure;
                            } finally {
                                if (usage != null) {
                                    usage.close();
                                    ModelUsageScope.clearThread(); // the handler thread keeps no stale scope
                                }
                            }
                            if (usage != null) {
                                usage.finish(tr, tr, "executed".equals(auditDecision)
                                        ? ToolCallUsage.ExecutionOutcome.EXECUTED
                                        : ToolCallUsage.ExecutionOutcome.REWRITTEN);
                            }
                            failedEditTracker.observeToolResult(toolName, argMap, tr, workDir);
                            long callDuration = System.currentTimeMillis() - callStart;
                            if (auditLogger != null) {
                                auditLogger.recordDecision(toolName, originalArgMap, argMap,
                                        auditDecision, auditReason, tr.isError(), callDuration);
                            }

                            if (progressToken != null) sendProgress(om, progressToken, 1, 1);

                            result.set("result", toolCallResult(om, toolName, tr,
                                    tools.containsKey("fetch_result")));
                        }
                    }
                }

                case "resources/list" -> {
                    ObjectNode listResult = om.createObjectNode();
                    listResult.putArray("resources");
                    result.set("result", listResult);
                }
                case "resources/templates/list" -> {
                    ObjectNode listResult = om.createObjectNode();
                    listResult.putArray("resourceTemplates");
                    result.set("result", listResult);
                }

                // ── MCP Prompts: expose skills as prompts ──────────────────
                case "prompts/list" -> {
                    ObjectNode promptsResult = om.createObjectNode();
                    ArrayNode promptsArray = promptsResult.putArray("prompts");
                    var skillRegistry = pool.skillRegistry();
                    if (skillRegistry != null) {
                        for (var skill : skillRegistry.all()) {
                            ObjectNode prompt = promptsArray.addObject();
                            prompt.put("name", skill.getName());
                            prompt.put("description", skill.getDescription());
                            ArrayNode arguments = prompt.putArray("arguments");
                            ObjectNode argsArg = arguments.addObject();
                            argsArg.put("name", "args");
                            argsArg.put("description", "Arguments to pass to the skill");
                            argsArg.put("required", false);
                        }
                    }
                    result.set("result", promptsResult);
                }
                case "prompts/get" -> {
                    String promptName = params != null ? params.path("name").asText("") : "";
                    var skillRegistry = pool.skillRegistry();
                    if (skillRegistry == null || promptName.isEmpty()) {
                        ObjectNode error = result.putObject("error");
                        error.put("code", -32602);
                        error.put("message", "Unknown prompt: " + promptName);
                    } else {
                        var skill = skillRegistry.get(promptName);
                        if (skill == null) {
                            ObjectNode error = result.putObject("error");
                            error.put("code", -32602);
                            error.put("message", "Unknown prompt: " + promptName);
                        } else {
                            String argsValue = "";
                            JsonNode argsNode = params.path("arguments");
                            if (argsNode.isObject()) {
                                JsonNode av = argsNode.get("args");
                                if (av != null && av.isTextual()) argsValue = av.asText();
                            }
                            String expanded = skill.expandTemplate(argsValue);
                            ObjectNode getResult = om.createObjectNode();
                            getResult.put("description", skill.getDescription());
                            ArrayNode messages = getResult.putArray("messages");
                            ObjectNode userMsg = messages.addObject();
                            userMsg.put("role", "user");
                            ObjectNode contentObj = userMsg.putObject("content");
                            contentObj.put("type", "text");
                            contentObj.put("text", expanded);
                            result.set("result", getResult);
                        }
                    }
                }

                case "logging/setLevel" -> result.set("result", om.createObjectNode());
                case "ping" -> result.set("result", om.createObjectNode());

                default -> {
                    if (idNode != null) {
                        ObjectNode error = result.putObject("error");
                        error.put("code", -32601);
                        error.put("message", "Method not found: " + method);
                    } else {
                        return null;
                    }
                }
            }
            return result;
        } catch (Exception e) {
            ObjectNode errResp = om.createObjectNode();
            errResp.put("jsonrpc", "2.0");
            if (idNode != null) errResp.set("id", idNode);
            ObjectNode error = errResp.putObject("error");
            error.put("code", -32603);
            error.put("message", e.getMessage());
            return errResp;
        }
    }

    /** Block until background tool initialization completes (max 30s). */
    private void waitForTools() {
        if (toolsReady.get()) return;
        long deadline = System.currentTimeMillis() + 30_000;
        while (!toolsReady.get() && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(50); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    // ── Notification helpers ────────────────────────────────────────────────

    private void sendNotification(ObjectMapper om, String method, ObjectNode params) {
        if (mcpOut == null) return;
        try {
            ObjectNode notification = om.createObjectNode();
            notification.put("jsonrpc", "2.0");
            notification.put("method", method);
            if (params != null) notification.set("params", params);
            synchronized (mcpOut) {
                mcpOut.write(om.writeValueAsString(notification) + "\n");
                mcpOut.flush();
            }
        } catch (Exception e) {
            System.err.println("[daemon] Failed to send notification " + method + ": " + e.getMessage());
        }
    }

    private void sendProgress(ObjectMapper om, String progressToken, int progress, int total) {
        ObjectNode params = om.createObjectNode();
        params.put("progressToken", progressToken);
        params.put("progress", progress);
        params.put("total", total);
        sendNotification(om, "notifications/progress", params);
    }

    /** Push a subscribed process's terminal state to this connection's agent (process_notify). */
    private void notifyProcessCompletion(ObjectMapper om, ProcessNotificationHub.ProcessNotification notice) {
        ObjectNode params = om.createObjectNode();
        params.put("level", "info");
        params.put("logger", "kompile.process");
        ObjectNode data = params.putObject("data");
        data.put("event", "process_completed");
        data.put("process_id", notice.processId());
        data.put("requested_id", notice.requestedId());
        data.put("state", notice.state());
        if (notice.exitCode() != null) data.put("exit_code", notice.exitCode().intValue());
        data.put("description", notice.description() == null || notice.description().isBlank()
                ? java.util.Objects.toString(notice.command(), "") : notice.description());
        if (notice.duration() != null && !notice.duration().isBlank()) data.put("duration", notice.duration());
        if (notice.endedAt() != null) data.put("ended_at", notice.endedAt().toString());
        if (notice.outputFile() != null && !notice.outputFile().isBlank()) data.put("output_file", notice.outputFile());
        if (notice.terminationReason() != null && !notice.terminationReason().isBlank()) {
            data.put("termination_reason", notice.terminationReason());
        }
        data.put("message", notice.summary());
        sendNotification(om, "notifications/message", params);
    }

    /** Apply the same reference-backed delivery budget as stdio, preserving error status. */
    ObjectNode toolCallResult(ObjectMapper om, String toolName, ToolResult result, boolean fetchAvailable) {
        ToolResult delivered = fetchAvailable
                ? resultReferenceCache.prepareForDelivery(sessionId, toolName, result) : result;
        return McpToolResultSerializer.toMcpCallResult(om, delivered, null, toolName);
    }

    // ── Tool registration (mirrors McpStdioCommand.buildToolMap) ──────────

    /**
     * Tools that host agents already provide natively. When running as an MCP server
     * plugged into Claude Code, Codex, etc., these are skipped to avoid duplicates
     * that confuse the LLM and add latency from unnecessary stdio pipe roundtrips.
     */
    private static final Set<String> HOST_NATIVE_TOOLS = Set.of(
            "read", "write", "edit", "bash", "grep", "glob", "list",
            "webfetch", "websearch", "todowrite", "todoread", "todo_apply_batch"
    );

    private Map<String, ToolDef> buildToolMap(ObjectMapper om, Path wd) {
        Map<String, ToolDef> map = new LinkedHashMap<>();

        String coordSessionId = "daemon-mcp-" + sessionId;
        coordinator = new CoordinationStateManager(wd, coordSessionId, om);
        if (enforcerGuard != null) {
            enforcerGuard.setCoordinationManager(coordinator);
        }
        highMemoryToolCallGuard = new HighMemoryToolCallGuard(coordinator);
        coordinator.registerAgent("MCP daemon client session", null, "mcp-daemon", 0,
                ProcessHandle.current().pid(), sessionId, null);

        // Skip tools that the host agent already provides natively.
        // Registering duplicates (e.g. mcp__kompile__bash) causes the LLM to pick
        // the MCP version over its own native tool, adding latency and instability.

        // Patch is kompile-specific (multi-hunk unified diff), always register
        register(map, new PatchTool(coordinator), om, wd);
        // Version-controlled drafts replace out-of-tree overlay copies (blocked by the enforcer).
        register(map, new DraftTool(coordinator), om, wd);
        register(map, new DraftBatchTool(coordinator), om, wd);
        register(map, new ReadBatchTool(), om, wd);
        register(map, new FetchResultTool(resultReferenceCache), om, wd);
        register(map, new FetchResultBatchTool(resultReferenceCache), om, wd);

        // build runs whitelisted build-tool commands and records provenance; build_provenance
        // browses the ledger — the sanctioned path the build enforcer points builds at.
        register(map, new BuildTool(), om, wd);
        register(map, new BuildProvenanceTool(), om, wd);

        // Knowledge & memory (kompile-specific, always register)
        register(map, new TranscriptSearchTool(), om, wd);
        register(map, new ConversationImportTool(), om, wd);
        register(map, new MemoryTool(), om, wd);
        register(map, new GcTool(om), om, wd);
        register(map, new BlobStoreTool(om), om, wd);
        register(map, new IncidentTool(), om, wd);
        register(map, new FileContextTool(), om, wd);
        register(map, new FileNoteTool(), om, wd);
        register(map, new ChannelTool(null, om), om, wd);

        // Config tools
        register(map, new ConfigArchiveTool(), om, wd);
        register(map, new ProjectConfigTool(), om, wd);
        register(map, new EnforcerConfigTool(), om, wd);
        register(map, new PolicyEnforceTool(om), om, wd);
        register(map, new JudgeControlTool(), om, wd);
        register(map, new ai.kompile.cli.main.chat.tools.HooksTool(), om, wd);
        register(map, new ai.kompile.cli.main.chat.tools.PeerTool(coordinator), om, wd);
        register(map, new ai.kompile.cli.main.chat.tools.KourierTool(coordinator), om, wd);
        register(map, new ai.kompile.cli.main.chat.tools.HarnessManagerTool(coordinator), om, wd);
        register(map, new ai.kompile.cli.main.chat.tools.OnboardingTool(coordinator), om, wd);
        register(map, new SourcesTool(), om, wd);
        register(map, new ai.kompile.cli.main.chat.tools.IntegrationsTool(), om, wd);

        // Test milestone
        register(map, new TestMilestoneTool(), om, wd);

        // Code search & graph (local fallback, kompile-specific)
        register(map, new CodeSearchTool(null, om), om, wd);
        register(map, new CodeGraphTool(null, om), om, wd);
        register(map, new LocalCodeIndexTool(), om, wd);
        register(map, new LspTool(), om, wd);

        // Tool call catalog
        register(map, new ToolCallCatalogTool(), om, wd);
        register(map, new DiffIndexTool(null, om), om, wd);
        register(map, new CostTool(om), om, wd);
        register(map, new ProviderAccountsTool(om), om, wd);
        register(map, new ModelLibraryTool(om), om, wd);
        register(map, new ModelWorkflowTool(om), om, wd);
        register(map, new InsightsTool(), om, wd);

        // Full knowledge graph CRUD + graph capabilities
        register(map, new KnowledgeGraphTool(null, om), om, wd);

        // KB grounding tools (project-local by default; no application backend required)
        register(map, new AskGraphVerifyTool(null, om), om, wd);
        register(map, new AskGraphQueryTool(null, om), om, wd);
        register(map, new AskGraphExplainTool(null, om), om, wd);
        register(map, new AskGraphAssertTool(null, om), om, wd);
        register(map, new AskGraphSubscribeTool(null, om), om, wd);
        register(map, new AskGraphMebnTool(null, om), om, wd);
        register(map, new GraphReasonTool(null, om), om, wd);

        // Process management
        var processManager = new BackgroundProcessManager(coordSessionId, wd);
        var processNotifyHub = new ProcessNotificationHub(processManager, coordinator);
        processNotifyHub.setNotifier(notice -> notifyProcessCompletion(om, notice));
        register(map, new ProcessManagementTool(processManager, coordinator, processNotifyHub), om, wd);
        register(map, new ProcessLogTool(processManager, coordinator), om, wd);
        register(map, new ProcessNotifyTool(processNotifyHub), om, wd);

        // Edit coordination
        register(map, new EditCoordinatorTool(coordinator), om, wd);
        register(map, new SessionListTool(coordinator), om, wd);

        // Delegation tools — use shared registries from the pool
        var subagentRunner = new DirectSubagentRunnerStdio(wd, pool.roleManager());
        subagentRunner.setProcessTracking(processManager, coordinator);
        subagentRunner.setBaseEnvironment(Map.of(
                "KOMPILE_PARENT_SESSION_ID", coordinator.getSessionId()));
        var enforcerTool = new StdioEnforcerTool(subagentRunner, om, wd, processManager);
        map.put(enforcerTool.id(), new ToolDef(enforcerTool.id(), enforcerTool.description(), enforcerTool.parameterSchema(),
                McpToolAnnotations.DELEGATION,
                args -> { try { return enforcerTool.execute(args); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        var postFeedbackTool = new StdioPostFeedbackTool(om, wd);
        map.put(postFeedbackTool.id(), new ToolDef(postFeedbackTool.id(), postFeedbackTool.description(), postFeedbackTool.parameterSchema(),
                McpToolAnnotations.DELEGATION,
                args -> { try { return postFeedbackTool.execute(args); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        var taskTool = new StdioTaskTool(
                pool.agentRegistry(), subagentRunner, om, pool.roleManager(), wd);
        map.put(taskTool.id(), new ToolDef(taskTool.id(), taskTool.description(), taskTool.parameterSchema(),
                McpToolAnnotations.DELEGATION,
                args -> { try { return taskTool.execute(args); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        var quorumTool = new StdioQuorumTaskTool(
                pool.agentRegistry(), subagentRunner, om, wd);
        map.put(quorumTool.id(), new ToolDef(quorumTool.id(), quorumTool.description(), quorumTool.parameterSchema(),
                McpToolAnnotations.DELEGATION,
                args -> { try { return quorumTool.execute(args); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        var multiTool = new StdioMultiTaskTool(
                pool.agentRegistry(), subagentRunner, om, wd, pool.roleManager());
        map.put(multiTool.id(), new ToolDef(multiTool.id(), multiTool.description(), multiTool.parameterSchema(),
                McpToolAnnotations.DELEGATION,
                args -> { try { return multiTool.execute(args); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        var resolver = new ai.kompile.cli.mcp.stdio.ResolveModelTool(om, wd);
        map.put(resolver.id(), new ToolDef(resolver.id(), resolver.description(), resolver.parameterSchema(),
                resolver.mcpAnnotations(), resolver::execute));

        var rmTool = new RoleManagerTool(pool.roleManager(), om);
        map.put(rmTool.id(), new ToolDef(rmTool.id(), rmTool.description(), rmTool.parameterSchema(),
                rmTool.mcpAnnotations(),
                args -> { try { return rmTool.execute(om.valueToTree(args), ctx(wd)); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        var skillTool = new SkillManagerTool(om, wd);
        map.put(skillTool.id(), new ToolDef(skillTool.id(), skillTool.description(), skillTool.parameterSchema(),
                skillTool.mcpAnnotations(),
                args -> { try { return skillTool.execute(om.valueToTree(args), ctx(wd)); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        register(map, new ai.kompile.cli.mcp.stdio.StdioSubagentResumeTool(
                new StdioTaskTool(pool.agentRegistry(), subagentRunner, om, pool.roleManager(), wd), om,
                new ai.kompile.cli.main.chat.agent.SubagentResumeService(om)), om, wd);
        register(map, new TaskTranscriptTool(om), om, wd);

        // Resume tool — use MCP mode to avoid grabbing the system terminal/intercepting Ctrl+C
        try {
            var resumeTool = new ResumeTool(true);
            map.put(resumeTool.id(), new ToolDef(resumeTool.id(), resumeTool.description(), resumeTool.parameterSchema(),
                    resumeTool.mcpAnnotations(),
                    args -> { try { return resumeTool.execute(om.valueToTree(args), ctx(wd)); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));
        } catch (IOException e) {
            System.err.println("[daemon] Warning: ResumeTool not available: " + e.getMessage());
        }

        map.replaceAll((name, definition) -> withHooks(definition, () -> ctx(wd)));
        map.replaceAll((name, definition) -> withTaskLineage(definition, wd));
        return map;
    }

    /** Record each delegation call so its subagents are found by {@code task_transcript}. */
    static ToolDef withTaskLineage(ToolDef definition, Path workDir) {
        if (!TaskLineage.mayDelegate(definition.name())) return definition;
        return new ToolDef(definition.name(), definition.description(), definition.schema(),
                definition.annotations(), args -> {
                    try {
                        return TaskLineage.track(workDir, definition.name(), args,
                                () -> definition.executor().apply(args));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return ToolResult.error(definition.name() + " was cancelled");
                    } catch (Exception e) {
                        return ToolResult.error(e.getMessage());
                    }
                });
    }

    static ToolDef withHooks(ToolDef definition, java.util.function.Supplier<ToolContext> context) {
        return new ToolDef(definition.name(), definition.description(), definition.schema(),
                definition.annotations(), args -> {
                    try {
                        return ai.kompile.cli.main.chat.hooks.HookExecutor.execute(definition.name(),
                                JsonUtils.standardMapper().valueToTree(args), context.get(),
                                input -> definition.executor().apply(args));
                    } catch (ToolExecutionException e) {
                        return ToolResult.error(e.getMessage());
                    }
                });
    }

    static Set<String> parseAllowedToolIds(JsonNode node) {
        if (node == null || !node.isArray()) return null;
        Set<String> result = new LinkedHashSet<>();
        node.forEach(value -> {
            if (value.isTextual() && !value.asText().isBlank()) {
                result.add(value.asText().trim());
            }
        });
        return java.util.Collections.unmodifiableSet(result);
    }

    static void retainAllowedTools(Map<String, ?> tools, Set<String> allowedToolIds) {
        if (allowedToolIds != null) tools.keySet().retainAll(allowedToolIds);
    }

    private void register(Map<String, ToolDef> map, CliTool cliTool, ObjectMapper om, Path wd) {
        HighMemoryToolCallGuard guard = highMemoryToolCallGuard;
        CliTool executable = guard == null ? cliTool : guard.wrap(cliTool);
        map.put(executable.id(), new ToolDef(
                executable.id(), executable.description(), executable.parameterSchema(),
                executable.mcpAnnotations(),
                args -> {
                    try { return executable.execute(om.valueToTree(args), ctx(wd)); }
                    catch (Exception e) { return ToolResult.error(e.getMessage()); }
                }
        ));
    }

    ToolContext ctx(Path wd) {
        ToolContext context = new ToolContext(sessionId, null, new AllowAllPermissionService(), wd, null);
        context.setHookExecutionSuppressed(headerHookRunning);
        if (ai.kompile.cli.main.chat.agent.SubagentDelegationGuard.isSubagent(headerSubagentDepth)) {
            context.markSupervisedChild();
        }
        context.bindJudgeControl(mcpJudgeControl(), true);
        return context;
    }

    private EnforcerToolCallDecision evaluateEnforcerToolCall(
            String toolName, Map<String, Object> argMap) {
        return EnforcerToolCallGuard.evaluateSession(enforcerGuard, coordinator,
                failedEditTracker, workDir, toolName, argMap,
                mcpJudgeControl(), pool.objectMapper());
    }

    private CliToolGatewayInterceptor.InterceptResult evaluateGatewayToolCall(
            String toolName, Map<String, Object> argMap) {
        var gateway = gatewayInterceptor;
        if (gateway == null || !gateway.isEnabled()) {
            return null;
        }
        return gateway.evaluate(toolName, argMap);
    }

    private ObjectNode blockedCallResult(ObjectMapper om,
                                         EnforcerToolCallDecision decision) {
        ObjectNode callResult = om.createObjectNode();
        var content = callResult.putArray("content");
        var textObj = content.addObject();
        textObj.put("type", "text");
        String blockMsg = "Blocked by enforcer before MCP execution: " + decision.blockMessage();
        if (!decision.getCorrectionPrompt().isEmpty()) {
            blockMsg += "\n\n" + decision.getCorrectionPrompt();
        }
        textObj.put("text", blockMsg);
        callResult.put("isError", true);
        return callResult;
    }

    private ObjectNode gatewayBlockedCallResult(ObjectMapper om, String reason) {
        ObjectNode callResult = om.createObjectNode();
        var content = callResult.putArray("content");
        var textObj = content.addObject();
        textObj.put("type", "text");
        textObj.put("text", "Blocked by gateway before MCP execution: "
                + (reason != null && !reason.isBlank() ? reason : "Gateway policy blocked the tool call"));
        callResult.put("isError", true);
        return callResult;
    }

    private static String appendAuditReason(String existing, String next) {
        if (next == null || next.isBlank()) {
            return existing;
        }
        if (existing == null || existing.isBlank()) {
            return next;
        }
        return existing + "; " + next;
    }

    record ToolDef(String name, String description, JsonNode schema,
                   McpToolAnnotations annotations,
                   Function<Map<String, Object>, ToolResult> executor) {}

    /** MCP stdio sessions run trusted — all tools are auto-approved. */
    static class AllowAllPermissionService extends PermissionService {
        @Override
        public PermissionResult check(AgentConfig agent,
                                      String permissionKey, String description) {
            return PermissionResult.ALLOWED;
        }
    }
}
