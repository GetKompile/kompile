/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.mcp;

import ai.kompile.cli.common.agent.acp.McpToolsReady;
import ai.kompile.cli.common.logs.LogPaths;
import ai.kompile.cli.common.metrics.ModelUsageEvent;
import ai.kompile.cli.common.metrics.ModelUsageScope;
import ai.kompile.cli.common.metrics.ToolCallUsage;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.extensions.OptionalToolAvailability;
import ai.kompile.cli.main.extensions.tools.ToolExtensionContext;
import ai.kompile.cli.main.extensions.tools.ToolExtensionLoader;
import ai.kompile.cli.common.routing.CompanionModuleDetector;
import ai.kompile.cli.common.routing.KompileService;
import ai.kompile.cli.common.routing.KompileServiceEndpoints;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.agent.SubagentDelegationGuard;
import ai.kompile.cli.main.chat.config.SystemPromptManager;
import ai.kompile.cli.main.chat.config.WorkerToolSurface;
import ai.kompile.cli.main.chat.enforcer.EnforcerToolCallGuard;
import ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate;
import ai.kompile.cli.main.chat.gateway.CliToolGatewayInterceptor;
import ai.kompile.cli.main.chat.mcp.McpBundleToolLoader;
import ai.kompile.cli.main.chat.mcp.McpDiagnostics;
import ai.kompile.cli.main.chat.mcp.McpToolInjection;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.skill.SkillsInjection;
import ai.kompile.cli.mcp.stdio.StdioInvocationAccounting;
import ai.kompile.cli.main.chat.tools.ActivateToolsTool;
import ai.kompile.cli.main.chat.tools.AmbientGardenTool;
import ai.kompile.cli.main.chat.tools.AmbientMemoryGardener;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.BashTool;
import ai.kompile.cli.main.chat.tools.BrowserTool;
import ai.kompile.cli.main.chat.tools.ChannelTool;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ConfigArchiveTool;
import ai.kompile.cli.main.chat.tools.ConversationImportTool;
import ai.kompile.cli.main.chat.tools.DictationTool;
import ai.kompile.cli.main.chat.tools.CostTool;
import ai.kompile.cli.main.chat.tools.DiffIndexTool;
import ai.kompile.cli.main.chat.tools.ComputerTool;
import ai.kompile.cli.main.chat.tools.DynamicToolManager;
import ai.kompile.cli.main.chat.tools.EditCoordinatorTool;
import ai.kompile.cli.main.chat.tools.EditBatchTool;
import ai.kompile.cli.main.chat.tools.EditPatchTool;
import ai.kompile.cli.main.chat.tools.BuiltinEvalTool;
import ai.kompile.cli.main.chat.tools.EvalTool;
import ai.kompile.cli.main.chat.tools.DraftBatchTool;
import ai.kompile.cli.main.chat.tools.DraftTool;
import ai.kompile.cli.main.chat.tools.EditTool;
import ai.kompile.cli.main.chat.tools.EnforcerConfigTool;
import ai.kompile.cli.main.chat.tools.PolicyEnforceTool;
import ai.kompile.cli.main.chat.tools.JudgeControlTool;
import ai.kompile.cli.main.chat.tools.ExploreTool;
import ai.kompile.cli.main.chat.tools.FallbackKnowledgeStatusTool;
import ai.kompile.cli.main.chat.tools.FetchResultBatchTool;
import ai.kompile.cli.main.chat.tools.FetchResultTool;
import ai.kompile.cli.main.chat.tools.FileActivityTool;
import ai.kompile.cli.main.chat.tools.TaskTranscriptTool;
import ai.kompile.cli.main.chat.tools.FileContextTool;
import ai.kompile.cli.main.chat.tools.FileNoteTool;
import ai.kompile.cli.main.chat.tools.GlobTool;
import ai.kompile.cli.main.chat.tools.GrepBatchTool;
import ai.kompile.cli.main.chat.tools.GrepTool;
import ai.kompile.cli.main.chat.tools.HighMemoryToolCallGuard;
import ai.kompile.cli.main.chat.tools.InsightsTool;
import ai.kompile.cli.main.chat.tools.ListTool;
import ai.kompile.cli.main.chat.tools.LspTool;
import ai.kompile.cli.main.chat.tools.BlobStoreTool;
import ai.kompile.cli.main.chat.tools.SourcesTool;
import ai.kompile.cli.main.chat.tools.GcTool;
import ai.kompile.cli.main.chat.tools.McpToolAnnotations;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.chat.tools.McpToolResultSerializer;
import ai.kompile.cli.main.chat.tools.ModelLibraryTool;
import ai.kompile.cli.main.chat.tools.ModelWorkflowTool;
import ai.kompile.cli.main.chat.tools.PatchTool;
import ai.kompile.cli.main.chat.tools.PhoneTool;
import ai.kompile.cli.main.chat.tools.ProcessLogTool;
import ai.kompile.cli.main.chat.tools.ProcessManagementTool;
import ai.kompile.cli.main.chat.tools.ProcessNotificationHub;
import ai.kompile.cli.main.chat.tools.ProcessNotifyTool;
import ai.kompile.cli.main.chat.tools.ProjectConfigTool;
import ai.kompile.cli.main.chat.tools.ProviderAccountsTool;
import ai.kompile.cli.main.chat.tools.ReadBatchTool;
import ai.kompile.cli.main.chat.tools.ReadTool;
import ai.kompile.cli.main.chat.tools.ResumeTool;
import ai.kompile.cli.main.chat.tools.RoleManagerTool;
import ai.kompile.cli.main.chat.tools.BuildProvenanceTool;
import ai.kompile.cli.main.chat.tools.BuildTool;
import ai.kompile.cli.main.chat.tools.ScriptManagerTool;
import ai.kompile.cli.main.chat.tools.ScriptTool;
import ai.kompile.cli.main.chat.tools.SemanticMemoryEngine;
import ai.kompile.cli.main.chat.tools.SemanticMemoryTool;
import ai.kompile.cli.main.chat.tools.ServerModeTool;
import ai.kompile.cli.main.chat.tools.SessionListTool;
import ai.kompile.cli.main.chat.tools.SidePanelTool;
import ai.kompile.cli.main.chat.tools.SkillManagerTool;
import ai.kompile.cli.main.chat.tools.TestMilestoneTool;
import ai.kompile.cli.main.chat.tools.IncidentTool;
import ai.kompile.cli.main.chat.tools.TodoApplyBatchTool;
import ai.kompile.cli.main.chat.tools.TodoReadTool;
import ai.kompile.cli.main.chat.tools.ProgressTool;
import ai.kompile.cli.main.chat.tools.QuestionHostBridge;
import ai.kompile.cli.main.chat.tools.TodoWriteTool;
import ai.kompile.cli.main.chat.tools.ToolCallCatalogTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.ToolResultReferenceCache;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.LocalCodeIndexTool;
import ai.kompile.cli.main.chat.tools.ToolSchemaOptimizer;
import ai.kompile.cli.main.chat.tools.TranscriptSearchTool;
import ai.kompile.cli.main.chat.tools.WebFetchTool;
import ai.kompile.cli.main.chat.tools.WebSearchTool;
import ai.kompile.cli.main.chat.tools.WriteTool;
import ai.kompile.cli.main.chat.tools.custom.CustomToolBridge;
import ai.kompile.cli.main.chat.tools.custom.CustomToolLoader;
import ai.kompile.cli.main.graph.GraphServiceRouting;
import ai.kompile.cli.main.chat.tui.SidePanelManager;
import ai.kompile.cli.main.codeindex.CodeIndexSessionBrief;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.FileWatcherService;
import ai.kompile.cli.main.coordination.HostWakeOutbox;
import ai.kompile.cli.main.serve.DaemonClient;
import ai.kompile.cli.main.serve.SharedResourcePool;
import ai.kompile.cli.main.usage.OtlpUsageReceiver;
import ai.kompile.cli.mcp.stdio.AsyncToolExecutor;
import ai.kompile.cli.mcp.stdio.DirectSubagentRunnerStdio;
import ai.kompile.cli.mcp.stdio.McpSessionTracker;
import ai.kompile.cli.mcp.stdio.McpStderrLogger;
import ai.kompile.cli.mcp.stdio.McpToolAuditLogger;
import ai.kompile.cli.mcp.stdio.McpToolProgressLogger;
import ai.kompile.cli.mcp.stdio.ResolveModelTool;
import ai.kompile.cli.mcp.stdio.StdioHarnessTool;
import ai.kompile.cli.mcp.stdio.StdioMultiTaskTool;
import ai.kompile.cli.mcp.stdio.DelegationMemberListener;
import ai.kompile.cli.mcp.stdio.StdioQuorumTaskTool;
import ai.kompile.cli.mcp.stdio.TaskLineage;
import ai.kompile.cli.mcp.stdio.StdioInvocationAccounting;
import ai.kompile.cli.mcp.stdio.StdioTaskTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

@CommandLine.Command(
    name = "mcp-stdio",
    description = "Start MCP stdio server for tool integration (used by Qwen Code, etc.)",
    mixinStandardHelpOptions = true
)
public class McpStdioCommand implements Callable<Integer> {

    @CommandLine.Option(names = {"--work-dir"}, description = "Working directory for tools")
    private String workDir;

    @CommandLine.Option(names = {"--transcript-id"},
            description = "Parent chat transcript UUID/ID used for isolated diagnostics")
    private String transcriptId;

    @CommandLine.Option(names = {"--url"}, description = "Optional distributed Kompile base URL; omit for project-local crawl and knowledge tools")
    private String baseUrl;

    @CommandLine.Option(names = {"--graph-url"},
            description = "Base URL of the authoritative kompile-graph-service for graph-owned tools")
    private String graphUrl;

    @CommandLine.Option(names = {"--daemon"}, negatable = true,
            description = "Opt into the shared daemon bridge; stdio runs in-process by default",
            defaultValue = "false")
    private boolean daemon;

    @CommandLine.Option(names = {"--profile"},
            description = "Tool profile: full (default, all tools), core (file I/O + search + workflow), " +
                    "explore (read-only + code intelligence), minimal (read + search + list only)",
            defaultValue = "full")
    private String profile;

    @CommandLine.Option(names = {"--schema-level"},
            description = "Schema optimization level: none, moderate, aggressive, compact (default: compact)",
            defaultValue = "compact")
    private String schemaLevel;

    // ── Profile definitions ─────────────────────────────────────────────────
    // Maps profile name → set of tool IDs included in that profile.
    // "full" and "custom" profiles are handled separately (full=all, custom=from file).
    private static final Map<String, Set<String>> PROFILE_TOOLS;
    static {
        Map<String, Set<String>> m = new LinkedHashMap<>();

        // minimal: read + search only (~4 tools, ~1000 tokens)
        m.put("minimal", new LinkedHashSet<>(Set.of(
                "read", "file_context", "grep", "glob", "list"
        )));

        // explore: read-only + code intelligence (~2500 tokens)
        m.put("explore", new LinkedHashSet<>(Set.of(
                "read", "read_batch", "file_context", "grep", "grep_batch", "glob", "list",
                "explore", "code_search", "local_code_index", "code_graph",
                "graph_search", "graph_reasoning_query",
                "fetch_result", "fetch_result_batch"
        )));

        // core: file I/O + search + workflow (~3000 tokens)
        m.put("core", new LinkedHashSet<>(Set.of(
                "read", "read_batch", "file_context", "file_note", "write", "edit", "edit_batch",
                "grep", "grep_batch", "glob", "list", "bash",
                "explore", "fetch_result", "fetch_result_batch", "patch", "edit_patch", "draft", "draft_batch",
                "todowrite", "todoread", "todo_apply_batch", "progress", "memory", "incident",
                "webfetch", "websearch", "mcp_tool_search", "mcp_tool_call"
        )));

        // full: all tools (no restriction) — handled by returning allTools.keySet()
        m.put("full", Set.of());

        PROFILE_TOOLS = Collections.unmodifiableMap(m);
    }

    /** Session tracker for metrics and harness evaluation across the MCP server lifecycle. */
    private volatile McpSessionTracker sessionTracker;

    /** Coordination state manager for cross-agent edit/process/agent coordination. */
    private volatile CoordinationStateManager coordinator;

    /** Fail-closed resource gate applied to every high-memory-capable MCP tool. */
    private volatile HighMemoryToolCallGuard highMemoryToolCallGuard;

    /** Reference cache for large tool outputs — enables handle-based inter-tool communication. */
    private volatile ToolResultReferenceCache resultReferenceCache;

    /** Dynamic tool manager for lazy tool loading — reduces tool schema bloat. */
    private volatile DynamicToolManager dynamicToolManager;

    /** Semantic memory engine for passive vector-based memory retrieval. */
    private volatile SemanticMemoryEngine semanticMemoryEngine;

    /** File watcher service for multi-agent file change notifications. */
    private volatile FileWatcherService fileWatcherService;

    /** Ambient memory gardener for background memory maintenance. */
    private volatile AmbientMemoryGardener ambientGardener;

    /** Skill registry for MCP prompts endpoint. */
    private volatile SkillRegistry skillRegistry;

    /** Centralized progress logger — writes all tool activity to the project-scoped {@code <.kompile>/logs/mcp-activity.log}. */
    private volatile McpToolProgressLogger progressLogger;

    /** Async executor — delegation backgrounds by default; other tools opt in with _background=true. */
    private volatile AsyncToolExecutor asyncExecutor;

    /** Structured audit logger — writes MCP tool calls to the shared tool-call catalog. */
    private volatile McpToolAuditLogger auditLogger;

    /** Per-invocation usage accounting (Task 3): counting + finalization only. */
    private volatile StdioInvocationAccounting usageAccounting;

    /** CLI-side tool gateway — applies gateway rules outside the Spring MCP registry. */
    private volatile CliToolGatewayInterceptor gatewayInterceptor;

    /** Enforcer tool call guard — blocks tool calls that violate active enforcer policy. */
    private volatile EnforcerToolCallGuard enforcerGuard;
    /** Deterministic failed-edit gate: blocks unrelated operations until every failed edit succeeds. */
    private final ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Tracker failedEditTracker =
            new ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Tracker();
    private ai.kompile.cli.main.chat.enforcer.JudgeControl mcpJudgeControl;

    private synchronized ai.kompile.cli.main.chat.enforcer.JudgeControl mcpJudgeControl() {
        if (mcpJudgeControl == null) mcpJudgeControl = ai.kompile.cli.main.chat.enforcer.JudgeControl
                .load(toolContextSessionId(transcriptId));
        return mcpJudgeControl;
    }

    /** External custom MCP servers loaded behind the search/call gateway. */
    private volatile McpBundleToolLoader customMcpTools;
    /** Session-scoped ACP MCP servers bridged via {@code KOMPILE_SESSION_MCP_SERVERS_FILE}. */
    private volatile McpBundleToolLoader sessionMcpTools;

    /** System prompt handed to delegated agents; its temp prompt file is removed on shutdown. */
    volatile SystemPromptManager subagentSystemPrompt;

    /** Code-index guidance and project status for initialize, resolved off the event loop at startup. */
    volatile CodeIndexSessionBrief sessionBrief;

    /** Fatal asynchronous initialization failure surfaced to tools/list and tools/call. */
    private volatile String toolInitializationFailure;

    private static final Set<String> SUPPORTED_MCP_PROTOCOL_VERSIONS = Set.of(
            "2024-11-05", "2025-03-26", "2025-06-18");

    static String negotiateProtocolVersion(JsonNode params) {
        if (params != null) {
            String requested = params.path("protocolVersion").asText("");
            if (SUPPORTED_MCP_PROTOCOL_VERSIONS.contains(requested)) {
                return requested;
            }
        }
        return "2024-11-05";
    }

    /** Where this engine's JSON-RPC messages go: the stdio pipe, or an HTTP session. */
    @FunctionalInterface
    public interface Outbound {
        void send(JsonNode message) throws IOException;
    }

    private volatile Outbound outbound;

    /** Orders every outbound write, and a cancelled call's suppression check, with each other. */
    private final Object outboundLock = new Object();

    /** Identity a subagent session engine's work runs under ({@link SessionEnvironment}); empty for stdio. */
    private volatile Map<String, String> sessionOverlay = Map.of();

    /** Whether this engine owns the process (stdio server) rather than serving one subagent inside it. */
    private volatile boolean ownsProcess = true;

    /** Thread pool for executing tool calls without blocking the main event loop.
     *  This prevents long-running tools (e.g. grep ~30s) from blocking ping responses,
     *  which would cause Claude Code to drop the MCP connection. */
    private final ExecutorService toolExecutor =
            Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "mcp-tool-exec");
                t.setDaemon(true);
                return t;
            });

    /**
     * Bounded single-thread writer for cross-process file-locked audit/usage journal appends
     * ({@code all-tool-calls.jsonl} and {@code tool-usage.jsonl}). Running these off the
     * JSON-RPC response path prevents 250 MiB journal trim/lock contention from stalling
     * completed tool responses for tens of seconds. Drained on {@link #stopEngine()}.
     */
    private final ExecutorService bookkeepingExecutor =
            new java.util.concurrent.ThreadPoolExecutor(
                    1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<>(2048),
                    r -> {
                        Thread t = new Thread(r, "mcp-bookkeeping");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());

    void submitBookkeeping(Runnable task) {
        if (task == null) return;
        try {
            bookkeepingExecutor.execute(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    System.err.println("[MCP] Async bookkeeping failure: " + t.getMessage());
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Engine is shutting down; drop late bookkeeping rather than failing a response.
        }
    }

    private void recordAuditAsync(String toolName,
                                  Map<String, Object> originalArguments,
                                  Map<String, Object> effectiveArguments,
                                  String decision,
                                  String reason,
                                  boolean isError,
                                  long durationMs) {
        McpToolAuditLogger logger = auditLogger;
        if (logger == null) return;
        Map<String, Object> origCopy = originalArguments == null ? null : new LinkedHashMap<>(originalArguments);
        Map<String, Object> effCopy = effectiveArguments == null ? null : new LinkedHashMap<>(effectiveArguments);
        submitBookkeeping(() -> logger.recordDecision(
                toolName, origCopy, effCopy, decision, reason, isError, durationMs));
    }

    void flushBookkeepingForTest(long timeoutMs) throws InterruptedException {
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        submitBookkeeping(latch::countDown);
        latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** In-flight tools/call requests by JSON-RPC id. notifications/cancelled aborts the
     *  matching call, and after a cancel no progress notification or response may be
     *  written for that id — the client has forgotten it, treats such messages as a
     *  protocol error, and drops the whole STDIO connection. */
    private final Map<String, InFlightCall> inFlightCalls = new ConcurrentHashMap<>();
    private static final ThreadLocal<InFlightCall> CURRENT_CALL = new ThreadLocal<>();

    static final class InFlightCall {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        /**
         * The parent chat's user stopped this call (Delete on its row). Unlike
         * {@link #cancelled} the client still waits for the response, so the call's
         * aborted result is sent as usual.
         */
        final AtomicBoolean stopRequested = new AtomicBoolean(false);
        volatile ToolContext context;
        volatile String progressToken;
        /** Usage accounting context for this invocation (null until accounting begins). */
        volatile ai.kompile.cli.common.metrics.ToolInvocationContext usageCtx;
        /** Raw result snapshot before reference-cache substitution (optional raw-size compare). */
        volatile ToolResult rawResultBeforeSubstitution;
        /** Shell output published for the parent chat's live view (null for other tools). */
        volatile McpToolCallLiveLog liveLog;
    }

    /** Finished shell-call logs kept for the chat's tool rows; older ones are withdrawn. */
    private static final int RETAINED_TOOL_CALL_LOGS = 16;
    private final java.util.ArrayDeque<McpToolCallLiveLog> retainedToolCallLogs = new java.util.ArrayDeque<>();

    /** JSON-RPC id → in-flight registry key (ids may be numbers or strings). */
    static String callKey(JsonNode idNode) {
        return idNode == null || idNode.isNull() ? null : idNode.asText();
    }

    static String startupToolMessage(boolean ready, int toolCount) {
        return ready
                ? "Kompile MCP server started with " + Math.max(0, toolCount) + " tools"
                : "Kompile MCP server initialized; tools are loading asynchronously";
    }

    static void populateInitializationHints(ObjectNode hints, boolean ready, int toolCount, String resolvedProfile) {
        hints.put("eagerLoadTools", true);
        hints.put("toolsReady", ready);
        if (ready) {
            hints.put("toolCount", Math.max(0, toolCount));
        }
        hints.put("profile", resolvedProfile);
    }

    static void registerStdioCoordinationSession(CoordinationStateManager manager) {
        registerStdioCoordinationSession(manager, manager.getSessionId());
    }

    static void registerStdioCoordinationSession(CoordinationStateManager manager,
                                                 String toolSessionId) {
        String parentSessionId = nonBlankEnvironment("KOMPILE_PARENT_SESSION_ID");
        String task = nonBlankEnvironment("KOMPILE_AGENT_TASK");
        if (task == null) task = "MCP stdio tool session";
        String roleName = nonBlankEnvironment("KOMPILE_AGENT_ROLE");
        int depth = 0;
        String depthValue = nonBlankEnvironment("KOMPILE_SUBAGENT_DEPTH");
        if (depthValue != null) {
            try {
                depth = Math.max(0, Integer.parseInt(depthValue));
            } catch (NumberFormatException ignored) {
                // A malformed inherited value must not prevent session registration.
            }
        }
        manager.registerAgent(task, parentSessionId, detectOwningAgent(), depth,
                ProcessHandle.current().pid(), toolSessionId, roleName);
    }

    /**
     * Route resource-ready and edit-lock-released wakes to the chat this tool host serves.
     * An MCP client's model cannot be woken from here, but the parent chat's mailbox bridge
     * can hand it a message. With no bridged parent nothing is installed, and a wait keeps
     * reporting that this host cannot wake its agent.
     *
     * <p>The waits live in this JVM. They are recorded in the host's wake outbox, so the next
     * host of the same chat tells the chat which ones ended with this one.
     */
    static void installParentWakeups(CoordinationStateManager manager, String toolSessionId) {
        // What an earlier host of this chat could not hand over is this host's to deliver,
        // whether or not the chat's bridge is up at this instant.
        if (manager.servesChat()) manager.wakeOutbox().adopt();
        if (manager.wakeBridgeSessionId() == null) return;
        List<String> sessions = new ArrayList<>(List.of(manager.getSessionId()));
        if (toolSessionId != null && !toolSessionId.equals(manager.getSessionId())) {
            sessions.add(toolSessionId);
        }
        for (String session : sessions) routeWakesToParent(manager, session);
        HostWakeOutbox outbox = manager.wakeOutbox();
        outbox.trackOpen(() -> HostWakeOutbox.openWaits(manager, sessions));
        manager.activityWaits().setChangeListener(outbox::refreshSoon);
        manager.editLockMonitors().setChangeListener(outbox::refreshSoon);
    }

    private static void routeWakesToParent(CoordinationStateManager manager, String session) {
        manager.activityWaits().setWakeHandler(session,
                message -> requireParentWake(manager, "resource", message));
        manager.editLockMonitors().setWakeHandler(session,
                message -> requireParentWake(manager, "edit-lock", message));
    }

    private static void requireParentWake(CoordinationStateManager manager, String kind, String message) {
        // Sent now, or kept by the outbox for a chat that is briefly away. Only a host that
        // serves no chat is refused, and both registries retry a wake whose handler throws.
        if (!manager.wakeOutbox().deliver(kind, message)) {
            throw new IllegalStateException("the parent chat is not accepting wakes");
        }
    }

    private static final java.util.regex.Pattern AGY_COMMAND_TOKEN =
            java.util.regex.Pattern.compile("(^|[/\\\\\\s\"'])agy($|[\\s\"'.])");

    private static String detectOwningAgent() {
        String configured = nonBlankEnvironment("KOMPILE_AGENT_NAME");
        String commandLine = ProcessHandle.current().parent()
                .flatMap(parent -> parent.info().commandLine())
                .orElse("");
        return detectOwningAgent(configured, commandLine);
    }

    static String detectOwningAgent(String configured, String parentCommandLine) {
        if (configured != null && !configured.isBlank()) return configured.trim();
        String commandLine = parentCommandLine == null ? "" : parentCommandLine.toLowerCase(Locale.ROOT);
        if (commandLine.contains("antigravity") || AGY_COMMAND_TOKEN.matcher(commandLine).find()) return "agy";
        if (commandLine.contains("opencode")) return "opencode";
        if (commandLine.contains("claude")) return "claude";
        if (commandLine.contains("codex")) return "codex";
        if (commandLine.contains("qwen")) return "qwen";
        if (commandLine.contains("gemini")) return "gemini";
        return "mcp-stdio";
    }

    private static String nonBlankEnvironment(String name) {
        // A subagent session served in this process carries its own identity.
        String value = SessionEnvironment.get(name);
        return value == null || value.isBlank() ? null : value.trim();
    }

    static String resolveTranscriptId(String configured) {
        if (configured != null && !configured.isBlank()) return configured.trim();
        String inherited = nonBlankEnvironment("KOMPILE_TRANSCRIPT_UUID");
        return inherited != null ? inherited : UUID.randomUUID().toString();
    }

    static Path transcriptMcpLogDirectory(String transcriptId) throws IOException {
        Path directory = LogPaths.ensureTranscriptDirectory(transcriptId)
                .toPath().resolve("mcp");
        Files.createDirectories(directory);
        return directory;
    }

    /** Canonical session identity passed to session-scoped CLI tools. */
    static String toolContextSessionId(String transcriptId) {
        return transcriptId == null || transcriptId.isBlank()
                ? "mcp-stdio" : transcriptId.trim();
    }

    static void requireWritableLogFile(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        try (java.io.OutputStream ignored = Files.newOutputStream(file,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND)) {
            // Opening the exact sink prevents a silently black-holed MCP session.
        }
    }

    /** ObjectMapper shared across the session. */
    private volatile ObjectMapper om;

    /** Current log level for notifications/message filtering. */
    private volatile String logLevel = "info";

    /** Flag set inside handleMessage when tools/list actually changed; notification sent after response flush. */
    private volatile boolean pendingToolsListChanged = false;

    /**
     * The Kompile worker this server serves, from its environment ({@link WorkerToolSurface});
     * {@code NONE} for every other session, whose tool list is unchanged.
     */
    private volatile WorkerToolSurface.Spec workerSurface = WorkerToolSurface.Spec.NONE;

    /** Flag indicating background tool initialization is complete. */
    private final AtomicBoolean toolsReady = new AtomicBoolean(false);

    /** Tool definitions — populated by background init thread, read by event loop. */
    private final ConcurrentHashMap<String, ToolDef> tools = new ConcurrentHashMap<>();

    /** Ordered log levels for filtering comparison. */
    private static final List<String> LOG_LEVELS = List.of(
            "debug", "info", "notice", "warning", "error", "critical", "alert", "emergency");

    @Override
    public Integer call() {
        // Receives outside harnesses' usage telemetry; idempotent, daemon threads, silent on stdout (this is the MCP stream).
        OtlpUsageReceiver.startShared();
        Path wd = workDir != null ? Paths.get(workDir) : Paths.get(System.getProperty("user.dir"));
        transcriptId = resolveTranscriptId(transcriptId);
        // Adopt the spawning chat's transcript identity: capture, attribution, and
        // grandchild-MCP generation read TranscriptLogScope.currentTranscriptId(),
        // which otherwise returns null inside this process. No log scope is opened
        // here; the property is only the documented fallback identity.
        System.setProperty(ai.kompile.cli.main.chat.TranscriptLogScope.TRANSCRIPT_ID_PROPERTY, transcriptId);

        // Redirect stderr to a log file for the entire MCP stdio session so warnings,
        // auto-detect messages, and skill-loading errors do not pollute the client's UI.
        // stdout is intentionally left alone here so daemon bridgeStdio() can still write
        // JSON-RPC responses to the real stdout; runInProcess() additionally redirects
        // stdout once it takes over stdio.
        Path resolvedLogDir;
        try {
            resolvedLogDir = transcriptMcpLogDirectory(transcriptId);
            requireWritableLogFile(resolvedLogDir.resolve("mcp-stderr.log"));
            requireWritableLogFile(resolvedLogDir.resolve("mcp-activity.log"));
        } catch (IOException e) {
            System.err.println("[MCP] Cannot start without transcript-scoped logs: "
                    + e.getMessage());
            return 1;
        }
        McpStderrLogger stderrLogger =
                new McpStderrLogger(
                        resolvedLogDir.resolve("mcp-stderr.log"));
        PrintStream originalErr = System.err;
        System.setErr(stderrLogger.getPrintStream());
        try {
            System.err.println("[MCP] transcript=" + transcriptId
                    + " pid=" + ProcessHandle.current().pid()
                    + " workDir=" + wd.toAbsolutePath().normalize());
            // Stdio is self-contained by default. No application endpoint is probed or required
            // at startup; RAG, graph, crawl, code search, and history tools use project-local
            // implementations. An explicit --url remains an opt-in remote override.

            // Daemon sharing is explicit opt-in. Plain stdio and --no-daemon stay in-process.
            if (daemon) {
                String resolvedProfile = resolvedProfileName();
                DaemonClient client =
                        DaemonClient.ensureDaemon("mcp", wd, resolvedProfile,
                                resolvedProfileToolIds(resolvedProfile));
                if (client != null) {
                    try {
                        client.bridgeStdio();
                        return 0;
                    } catch (Exception e) {
                        System.err.println("[MCP] Daemon bridge failed, falling back to in-process: " + e.getMessage());
                        // Fall through to in-process mode
                    }
                }
            }

            // In-process mode — original behavior
            return runInProcess(wd, stderrLogger);
        } finally {
            System.setErr(originalErr);
        }
    }

    private int runInProcess(Path wd, McpStderrLogger stderrLogger) {
        // File-backed stderr sink so diagnostics (skill-loading errors, warnings,
        // third-party library chatter) do not pollute the MCP client's UI.
        PrintStream originalErr = System.err;
        PrintStream originalOut = System.out;
        System.setErr(stderrLogger.getPrintStream());

        try {
            // ── Protect stdout: MCP JSON-RPC transport ──────────────────────────
            // Save the real stdout for MCP protocol output, then redirect System.out
            // to stderr (which now points at the log file) so that ANY library code
            // (ND4J, Anserini, etc.) that calls System.out.println() from background
            // threads cannot corrupt the JSON-RPC stream. This must happen before any
            // background threads start.
            PrintStream realStdout = originalOut;
            System.setOut(System.err);

            om = JsonUtils.standardMapper();
            OutputStreamWriter stdout = new OutputStreamWriter(realStdout, StandardCharsets.UTF_8);
            outbound = message -> {
                stdout.write(om.writeValueAsString(message) + "\n");
                stdout.flush();
            };

            // Persist performance data and coordination state on shutdown
            Runtime.getRuntime().addShutdownHook(
                    new Thread(this::releaseOnShutdown, "mcp-harness-shutdown"));

            startEngine(wd);
            // Delegated Claude agents launched from this server reach its tools over
            // loopback HTTP instead of each booting an MCP server process of their own.
            McpHttpSubagentHost.install(this::openSubagentEngine);
            return serveStdio();
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            e.printStackTrace();
            return 1;
        } finally {
            McpHttpSubagentHost.uninstall();
            stopEngine();
            // Restore original stdout/stderr so callers (tests, daemon bridge) are not
            // left with redirected streams after this method returns.
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    /**
     * Builds this engine's session state and starts its tools initializing in the
     * background. {@link #om} and {@link #outbound} are set by the caller.
     */
    private void startEngine(Path wd) throws Exception {
        // Resolves the project and asks for a background refresh on its own thread;
        // initialize waits for it only within the brief's budget.
        sessionBrief = CodeIndexSessionBrief.start(wd);

        sessionTracker = new McpSessionTracker(om, transcriptId, wd);
        resultReferenceCache = new ToolResultReferenceCache(wd);
        progressLogger = new McpToolProgressLogger(
                LogPaths.transcriptDirectory(transcriptId).toPath().resolve("mcp"));
        asyncExecutor = new AsyncToolExecutor(progressLogger);
        gatewayInterceptor = CliToolGatewayInterceptor.fromConfig(om);
        auditLogger = new McpToolAuditLogger(
                transcriptId,
                detectOwningAgent(),
                "mcp-stdio",
                wd,
                om);
        usageAccounting = new StdioInvocationAccounting(om,
                new ai.kompile.cli.common.metrics.ToolUsageRecorder() {
                    @Override
                    public void record(ai.kompile.cli.common.metrics.ToolCallUsage usage) {
                        submitBookkeeping(() ->
                                ai.kompile.cli.main.chat.ToolCallIndex.getInstance().recordUsageDirect(usage));
                    }

                    @Override
                    public com.fasterxml.jackson.databind.node.ObjectNode toJsonNode(
                            com.fasterxml.jackson.databind.ObjectMapper mapper) {
                        return null;
                    }
                }).withDetails(new ai.kompile.cli.common.metrics.ToolInvocationDetails(
                        ai.kompile.cli.common.KompileHome.homeDirectory().toPath().resolve("conversations/tool-calls")),
                        this::submitBookkeeping);

        // Load enforcer tool call guard from environment (if enforcer mode is active)
        enforcerGuard = EnforcerToolCallGuard.fromEnvironment(om, wd);

        // ── CRITICAL: Start event loop FIRST, defer heavy init ──────────
        // Claude Code drops the MCP connection if the server doesn't respond
        // to 'initialize' quickly enough. We must start reading stdin and
        // responding to protocol messages immediately. All heavy initialization
        // (tool building, file watchers, coordination, semantic memory) runs
        // on a background thread and tools become available once it completes.
        //
        // Hook configuration for Claude Code (settings.local.json) is done by
        // PassthroughCommand/ChatCommand BEFORE launching the agent — writing
        // to that file after Claude starts triggers inotify and kills the MCP
        // connection.

        dynamicToolManager = new DynamicToolManager();
        dynamicToolManager.setDynamicMode(false);
        serveWorker(WorkerToolSurface.fromEnvironment(System.getenv()), null);

        // Tools map and readiness flag are instance fields (tools, toolsReady)
        // populated by the background init thread below.

        // Resolved profile for filtering
        String resolvedProfile = resolvedProfileName();

        // Two-phase initialization: fast tools first (unblocks tools/list quickly),
        // then slow tools (semantic memory, file watcher, delegation) on a second pass.
        // This prevents 30s timeout on MCP clients that call tools/list immediately.
        Thread initThread = new Thread(SessionEnvironment.wrap(() -> {
            try {
                // Platform hooks for non-Claude agents (Codex, OpenCode, Gemini); the
                // process a subagent session is served from installed them already.
                if (ownsProcess) {
                    new PlatformHooksInstaller(wd, System.err).installAll();
                }

                // Phase 1: Build all tools (fast + slow together)
                Map<String, ToolDef> builtTools = buildToolMap(om, wd);

                // Register with dynamic tool manager
                for (ToolDef td : builtTools.values()) {
                    dynamicToolManager.register(td.name(), td.description(), td.schema());
                }

                // Apply profile filter
                if (!"full".equals(resolvedProfile)) {
                    Set<String> profileToolIds;
                    if (PROFILE_TOOLS.containsKey(resolvedProfile) && !PROFILE_TOOLS.get(resolvedProfile).isEmpty()) {
                        profileToolIds = PROFILE_TOOLS.get(resolvedProfile);
                    } else {
                        profileToolIds = loadCustomProfile(resolvedProfile);
                    }
                    if (!profileToolIds.isEmpty()) {
                        builtTools.keySet().retainAll(new LinkedHashSet<>(profileToolIds));
                        System.err.println("[MCP] Profile '" + resolvedProfile + "': " + builtTools.size() + " tools active");
                    } else {
                        System.err.println("[MCP] Profile '" + resolvedProfile + "': unrecognized or empty — using full set");
                    }
                }

                // Publish tools — ConcurrentHashMap.putAll is safe for concurrent reads
                tools.putAll(builtTools);
                toolsReady.set(true);

                System.err.println("[MCP] Kompile CLI MCP " + (ownsProcess ? "stdio server" : "subagent session")
                        + " ready (" + tools.size() + " tools)");
                System.err.println("[MCP] Activity log: " + progressLogger.getLogFile());
                System.err.flush();
            } catch (Exception e) {
                System.err.println("[MCP] Error during tool initialization: " + e.getMessage());
                e.printStackTrace(System.err);
                toolInitializationFailure = e.getMessage() != null
                        ? e.getMessage() : e.getClass().getSimpleName();
                toolsReady.set(true); // unblock event loop even on error (with empty tools)
            }
        }), "mcp-tool-init");
        initThread.setDaemon(true);
        initThread.start();
    }

    /** Answers the stdio client until it closes stdin. */
    private int serveStdio() {
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));

            // Defer startup log notification until after client sends notifications/initialized
            // (sending before handshake can corrupt the stream for some clients)

            String line;
            boolean clientInitialized = false;
            while ((line = in.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                try {
                    JsonNode msg = om.readTree(line);

                    // Track when client has completed initialization
                    String msgMethod = msg.path("method").asText("");
                    if ("notifications/initialized".equals(msgMethod) && !clientInitialized) {
                        clientInitialized = true;
                        sendLogNotification("info", startupToolMessage(toolsReady.get(), tools.size()));
                    }

                    dispatch(msg);
                } catch (Exception e) {
                    System.err.println("[MCP] Error handling message: " + e.getMessage());
                }
            }
            return 0;
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            e.printStackTrace();
            return 1;
        }
    }

    /**
     * Handles one client message and sends its response through {@link #outbound}, under
     * this engine's session identity.
     *
     * <p>Tool calls run on {@link #toolExecutor} so the reader stays responsive to pings.
     * Without this, a 30s grep blocks ping responses and Claude Code drops the MCP
     * connection. Everything else (ping, initialize, tools/list, notifications) is
     * answered inline on the caller's thread.</p>
     */
    void dispatch(JsonNode msg) {
        Map<String, String> overlay = sessionOverlay;
        if ("tools/call".equals(msg.path("method").asText(""))) {
            final String callKey = callKey(msg.get("id"));
            final InFlightCall inFlight = new InFlightCall();
            if (callKey != null) inFlightCalls.put(callKey, inFlight);
            toolExecutor.submit(() -> SessionEnvironment.run(overlay, () -> {
                boolean responseSent = false;
                try {
                    CURRENT_CALL.set(inFlight);
                    int listedBefore = growsOnActivation() ? dynamicToolManager.getActiveToolIds().size() : -1;
                    JsonNode response = handleMessage(msg, tools, om);
                    try {
                        sendResponse(response, inFlight);
                        responseSent = true;
                    } finally {
                        // An activation grew a worker's list: the host re-reads it (OpenCode
                        // handles list_changed) after the call's response is out.
                        if (listedBefore >= 0 && dynamicToolManager.getActiveToolIds().size() != listedBefore) {
                            sendToolsListChanged();
                        }
                    }
                } catch (Throwable t) {
                    String errMsg = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
                    System.err.println("[MCP] Error executing tool: " + errMsg);
                    if (!responseSent && msg.has("id") && !msg.get("id").isNull()) {
                        try {
                            ObjectNode errResp = om.createObjectNode();
                            errResp.put("jsonrpc", "2.0");
                            errResp.set("id", msg.get("id"));
                            ObjectNode errObj = errResp.putObject("error");
                            errObj.put("code", -32603);
                            errObj.put("message", errMsg);
                            sendResponse(errResp, inFlight);
                        } catch (Throwable sendFailure) {
                            System.err.println("[MCP] Failed to send error response: " + sendFailure.getMessage());
                        }
                    }
                } finally {
                    if (callKey != null) inFlightCalls.remove(callKey);
                    CURRENT_CALL.remove();
                    CTX.remove();
                }
            }));
            return;
        }
        SessionEnvironment.run(overlay, () -> {
            try {
                JsonNode response = handleMessage(msg, tools, om);
                if (response != null) {
                    synchronized (outboundLock) {
                        outbound.send(response);
                    }
                    if ("tools/list".equals(msg.path("method").asText("")) && response.has("result")) {
                        // The agent holds the tools now: a launcher holding its first prompt goes on.
                        McpToolsReady.signal(nonBlankEnvironment(McpToolsReady.ENV));
                    }
                }
            } catch (IOException e) {
                System.err.println("[MCP] Error handling message: " + e.getMessage());
            } finally {
                CTX.remove();
            }
        });
    }

    /**
     * Serve a Kompile worker's tool surface ({@link WorkerToolSurface}). For a deferring host the
     * full catalog stays listed and the preload is marked always-load; for a host without
     * deferral only the preload plus activate_tools is listed, growing as groups are activated.
     * {@code catalog}, when given, is registered with the tool manager (init registers its own).
     */
    void serveWorker(WorkerToolSurface.Spec spec, Map<String, ToolDef> catalog) {
        workerSurface = spec == null ? WorkerToolSurface.Spec.NONE : spec;
        if (dynamicToolManager == null) {
            dynamicToolManager = new DynamicToolManager();
            dynamicToolManager.setDynamicMode(false);
        }
        if (catalog != null) {
            catalog.values().forEach(td -> dynamicToolManager.register(td.name(), td.description(), td.schema()));
        }
        if (growsOnActivation()) {
            dynamicToolManager.setDynamicMode(true);
            dynamicToolManager.pinTools(workerSurface.preloadTools());
        }
    }

    /** True when this server lists a worker's preload and grows it as the worker activates groups. */
    private boolean growsOnActivation() {
        return workerSurface.active() && workerSurface.loader() == WorkerToolSurface.Loader.ACTIVATE
                && dynamicToolManager != null;
    }

    /** Write a tool call's response unless the call was cancelled; a cancelled call is accounted as suppressed. */
    private void sendResponse(JsonNode response, InFlightCall inFlight) throws IOException {
        if (response == null) return;
        synchronized (outboundLock) {
            // A cancelled request gets NO late response — the
            // client already forgot the id and would treat the
            // response as a protocol error (connection drop).
            // Usage: actual disposition is recorded at this
            // write/suppression boundary, not at prepare time.
            if (!inFlight.cancelled.get()) {
                outbound.send(response);
            } else if (inFlight.usageCtx != null && usageAccounting != null) {
                usageAccounting.finalizeCall(inFlight.usageCtx, null, null,
                        ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.CANCELLED,
                        ai.kompile.cli.common.metrics.ToolCallUsage.ResponseDisposition.SUPPRESSED,
                        true, System.currentTimeMillis());
            }
        }
    }

    /** Stops this engine taking work and ends its session tracking and coordination. */
    private void stopEngine() {
        toolExecutor.shutdownNow();
        bookkeepingExecutor.shutdown();
        try {
            if (!bookkeepingExecutor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                bookkeepingExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            bookkeepingExecutor.shutdownNow();
        }
        if (sessionTracker != null) sessionTracker.shutdown();
        if (coordinator != null) coordinator.shutdown();
        if (customMcpTools != null) customMcpTools.close();
        if (sessionMcpTools != null) sessionMcpTools.close();
    }

    /**
     * Opens a standalone MCP session engine (used by {@link McpHttpServer} for
     * {@code kompile serve --port <port>}) backed by the exact same tool registry,
     * enforcer, memory, and schema compaction pipeline as {@code kompile mcp-stdio}.
     */
    public static McpHttpSubagentHost.Engine openHttpEngine(
            Path workingDir,
            String profile,
            String schemaLevel,
            String baseUrl,
            String graphUrl,
            Outbound sink) throws Exception {
        McpStdioCommand engine = new McpStdioCommand();
        engine.workDir = workingDir.toAbsolutePath().normalize().toString();
        engine.profile = (profile != null && !profile.isBlank()) ? profile : "full";
        engine.schemaLevel = (schemaLevel != null && !schemaLevel.isBlank()) ? schemaLevel : "compact";
        engine.baseUrl = (baseUrl != null && !baseUrl.isBlank()) ? baseUrl : null;
        engine.graphUrl = (graphUrl != null && !graphUrl.isBlank()) ? graphUrl : null;
        engine.ownsProcess = false;
        engine.om = JsonUtils.standardMapper();
        engine.outbound = sink;
        engine.transcriptId = resolveTranscriptId(null);
        try {
            engine.startEngine(workingDir.toAbsolutePath().normalize());
        } catch (Exception e) {
            engine.closeSubagentEngine();
            throw e;
        }
        return new McpHttpSubagentHost.Engine() {
            @Override
            public void dispatch(JsonNode message) {
                engine.dispatch(message);
            }

            @Override
            public void close() {
                engine.closeSubagentEngine();
            }
        };
    }

    /**
     * A new engine serving one delegated agent from inside this process. It gets its own
     * tools, session tracking and coordination identity, as the server process it
     * replaces had, and is built and run under the identity the agent was launched with.
     * Like that process it serves the default profile, without this server's remote
     * overrides.
     */
    McpHttpSubagentHost.Engine openSubagentEngine(Path workingDir, Map<String, String> overlay,
                                                  Outbound sink) throws Exception {
        McpStdioCommand engine = new McpStdioCommand();
        engine.workDir = workingDir.toString();
        engine.ownsProcess = false;
        engine.sessionOverlay = Map.copyOf(overlay);
        engine.om = om != null ? om : JsonUtils.standardMapper();
        engine.outbound = sink;
        try {
            SessionEnvironment.call(engine.sessionOverlay, () -> {
                // The agent shares its launcher's transcript, as its own server was told to.
                engine.transcriptId = resolveTranscriptId(transcriptId);
                engine.startEngine(workingDir);
                return null;
            });
        } catch (Exception e) {
            engine.closeSubagentEngine();
            throw e;
        }
        return new McpHttpSubagentHost.Engine() {
            @Override
            public void dispatch(JsonNode message) {
                engine.dispatch(message);
            }

            @Override
            public void close() {
                engine.closeSubagentEngine();
            }
        };
    }

    private void closeSubagentEngine() {
        stopEngine();
        releaseSessionResources();
    }

    /** The shutdown hook's work: persists session state and releases what this server holds. */
    void releaseOnShutdown() {
        // Subagent sessions served from here persist their state as their own servers would.
        McpHttpSubagentHost.uninstall();
        releaseSessionResources();
        // Close cached IndexDatabase connections
        LocalCodeIndexTool.closeAll();
    }

    /** What one engine holds; process-wide caches stay for the engines still serving. */
    private void releaseSessionResources() {
        if (sessionTracker != null) sessionTracker.shutdown();
        if (coordinator != null) coordinator.shutdown();
        if (semanticMemoryEngine != null) semanticMemoryEngine.shutdown();
        if (fileWatcherService != null) fileWatcherService.stop();
        if (ambientGardener != null) ambientGardener.stop();
        if (asyncExecutor != null) asyncExecutor.shutdown();
        // Release the enforcer guard's judge lease so a lazily-created judge
        // process never outlives this MCP server.
        if (enforcerGuard != null) enforcerGuard.close();
        if (customMcpTools != null) customMcpTools.close();
        if (sessionMcpTools != null) sessionMcpTools.close();
        // Delete the temp prompt file written for delegated Claude/Gemini runs.
        if (subagentSystemPrompt != null) subagentSystemPrompt.cleanup();
    }

    JsonNode handleMessage(JsonNode msg, Map<String, ToolDef> tools, ObjectMapper om) {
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
                    initResult.put("protocolVersion", negotiateProtocolVersion(params));
                    ObjectNode caps = initResult.putObject("capabilities");
                    // Tools with listChanged=false — Claude Code drops the MCP connection
                    // when it receives tools/list_changed notifications, so we disable the capability.
                    caps.putObject("tools").put("listChanged", false);
                    // Prompts — we expose skills as MCP prompts
                    caps.putObject("prompts").put("listChanged", false);
                    // Logging — we send notifications/message for server events
                    caps.putObject("logging");
                    ObjectNode serverInfo = initResult.putObject("serverInfo");
                    serverInfo.put("name", "kompile-cli");
                    serverInfo.put("version", "0.1.0-SNAPSHOT");
                    // Hint clients without publishing a fabricated count while the
                    // asynchronous registry is still loading. tools/list remains the
                    // authoritative catalog and waits for initialization to finish.
                    ObjectNode hints = serverInfo.putObject("x-hints");
                    populateInitializationHints(hints, toolsReady.get(), tools.size(),
                            profile != null ? profile : "full");
                    CodeIndexSessionBrief brief = sessionBrief;
                    String instructions = brief != null ? brief.instructions() : CodeIndexSessionBrief.GUIDANCE;
                    if (toolsReady.get()) {
                        String ciGuidance = ai.kompile.cli.main.chat.agent.ContextualIntelligenceGuidance.forActiveTools(
                                tools.keySet(),
                                CompanionModuleDetector.detect().activeContextualIntelligenceUrl());
                        if (!ciGuidance.isBlank()) {
                            instructions = instructions + "\n\n" + ciGuidance;
                        }
                    }
                    initResult.put("instructions", instructions);
                    result.set("result", initResult);
                }

                // Notifications — no response needed (no id)
                case "notifications/cancelled" -> {
                    // Abort the matching in-flight call and retire its progress token so
                    // nothing further is written for this id (see inFlightCalls).
                    if (params != null) {
                        String key = callKey(params.get("requestId"));
                        InFlightCall call = key != null ? inFlightCalls.get(key) : null;
                        if (call != null) {
                            call.cancelled.set(true);
                            ToolContext cancelledCtx = call.context;
                            if (cancelledCtx != null) {
                                cancelledCtx.getAbortSignal().set(true);
                            }
                            System.err.println("[MCP] Client cancelled request " + key
                                    + " — aborting tool call");
                        }
                    }
                    return null;
                }
                case "notifications/initialized",
                     "notifications/progress", "notifications/roots/list_changed" -> {
                    return null; // Notifications never get a response
                }

                case "tools/list" -> {
                    // Wait for background tool initialization to complete (max 90s for native image cold start)
                    if (!toolsReady.get()) {
                        long deadline = System.currentTimeMillis() + 90_000;
                        while (!toolsReady.get() && System.currentTimeMillis() < deadline) {
                            try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                        }
                    }

                    if (toolInitializationFailure != null) {
                        throw new IllegalStateException(
                                "MCP tool initialization failed: " + toolInitializationFailure);
                    }

                    ObjectNode toolsResult = om.createObjectNode();
                    var toolsArray = toolsResult.putArray("tools");

                    // Filter tools based on dynamic tool manager's active set
                    Set<String> activeIds = dynamicToolManager != null
                            ? dynamicToolManager.getActiveToolIds()
                            : tools.keySet();

                    // Build raw tool definitions (only active tools)
                    var rawDefs = om.createArrayNode();
                    // Keep annotations separate since optimizer doesn't handle them
                    Map<String, McpToolAnnotations> annotationsMap = new LinkedHashMap<>();
                    // Curated per-tool compact hints, applied by the optimizer at COMPACT/AGGRESSIVE
                    // in place of blind-truncating the description (see CliTool#compactHint).
                    Map<String, String> compactHints = new LinkedHashMap<>();
                    for (ToolDef td : tools.values()) {
                        if (!activeIds.contains(td.name())) continue;
                        if (SubagentDelegationGuard.blocks(td.name())) continue;
                        if (SubagentDelegationGuard.EXTENDED_DELEGATION_TOOLS.contains(td.name())) continue;
                        var toolObj = rawDefs.addObject();
                        toolObj.put("name", td.name());
                        toolObj.put("description", td.description());
                        toolObj.set("inputSchema", td.schema());
                        if (td.annotations() != null) {
                            annotationsMap.put(td.name(), td.annotations());
                        }
                        if (td.compactHint() != null && !td.compactHint().isBlank()) {
                            compactHints.put(td.name(), td.compactHint());
                        }
                    }

                    // Apply schema optimization to reduce token footprint.
                    // Level is controlled by --schema-level (default: compact).
                    var optimized = ToolSchemaOptimizer.optimize(
                            rawDefs, resolveSchemaLevel(), compactHints);

                    int rawTokens = ToolSchemaOptimizer.estimateTokens(rawDefs);
                    int optTokens = ToolSchemaOptimizer.estimateTokens(optimized);
                    int totalTools = tools.size();
                    System.err.println("[MCP] tools/list: " + optimized.size() + "/" + totalTools
                            + " tools active, ~" + optTokens + " tokens (saved ~"
                            + (rawTokens - optTokens) + " from schema compression)");

                    // Add optimized tools with annotations
                    for (JsonNode toolNode : optimized) {
                        ObjectNode toolObj = (ObjectNode) toolNode;
                        String toolName = toolObj.path("name").asText();
                        McpToolAnnotations ann = annotationsMap.get(toolName);
                        if (ann != null) {
                            toolObj.set("annotations", ann.toJsonNode());
                        }
                        if (workerSurface.active() && workerSurface.loader() == WorkerToolSurface.Loader.DEFER
                                && workerSurface.preloadTools().contains(toolName)) {
                            // A deferring host (Claude Code) loads this tool from the worker's
                            // first request instead of behind its tool search.
                            toolObj.withObject("/_meta").put(WorkerToolSurface.ALWAYS_LOAD_META, true);
                        }
                        toolsArray.add(toolObj);
                    }
                    toolsResult.set("tools", toolsArray);
                    // Add metadata hints for clients that support eager tool loading
                    ObjectNode toolsMeta = toolsResult.putObject("_meta");
                    toolsMeta.put("eagerLoad", true);
                    toolsMeta.put("schemaLevel", schemaLevel != null ? schemaLevel : "compact");
                    toolsMeta.put("profile", profile != null ? profile : "full");
                    toolsMeta.put("totalTools", tools.size());
                    toolsMeta.put("activeTools", toolsArray.size());
                    result.set("result", toolsResult);
                }
                case "tools/call" -> {
                    // Wait for background tool initialization if needed
                    if (!toolsReady.get()) {
                        long deadline = System.currentTimeMillis() + 90_000;
                        while (!toolsReady.get() && System.currentTimeMillis() < deadline) {
                            try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                        }
                    }

                    if (toolInitializationFailure != null) {
                        throw new IllegalStateException(
                                "MCP tool initialization failed: " + toolInitializationFailure);
                    }

                    String toolName = params.path("name").asText();
                    JsonNode args = params.path("arguments");

                    // ── Usage accounting: open the invocation BEFORE gateway/enforcer checks.
                    final ai.kompile.cli.common.metrics.ToolInvocationContext usageCtx =
                            usageAccounting != null
                                    ? usageAccounting.begin(toolContextSessionId(transcriptId),
                                            null, toolName,
                                            tools.containsKey(toolName) ? toolName : toolName,
                                            detectOwningAgent(), "mcp-stdio", args,
                                            idNode == null ? null : idNode.asText())
                                    : null;
                    if (usageCtx != null) {
                        InFlightCall inFlightForUsage = CURRENT_CALL.get();
                        if (inFlightForUsage != null) {
                            inFlightForUsage.usageCtx = usageCtx;
                        }
                    }

                    // Extract progress token from _meta if present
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
                    Map<String, Object> effectiveArgMap = new LinkedHashMap<>(originalArgMap);

                    ToolDef td = tools.get(toolName);
                    if (SubagentDelegationGuard.blocks(toolName)
                            || SubagentDelegationGuard.EXTENDED_DELEGATION_TOOLS.contains(toolName)
                            && SubagentDelegationGuard.isSubagent()) {
                        ObjectNode callResult = om.createObjectNode();
                        callResult.putArray("content").addObject().put("type", "text")
                                .put("text", ai.kompile.cli.main.chat.agent.SubagentDelegationGuard.message(toolName));
                        callResult.put("isError", true);
                        result.set("result", callResult);
                        if (sessionTracker != null) sessionTracker.recordToolCall(toolName, true, 0);
                        if (auditLogger != null) {
                            recordAuditAsync(toolName, originalArgMap, null,
                                    "subagent_delegation_blocked", "nested delegation", true, 0);
                        }
                        if (usageAccounting != null && usageCtx != null) {
                            usageAccounting.finalizeCall(usageCtx,
                                    ai.kompile.cli.main.chat.tools.ToolResult.error(
                                            ai.kompile.cli.main.chat.agent.SubagentDelegationGuard.message(toolName)),
                                    null,
                                    ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.UNKNOWN_TOOL,
                                    ai.kompile.cli.common.metrics.ToolCallUsage.ResponseDisposition.DELIVERED,
                                    true, System.currentTimeMillis());
                        }
                    } else if (td == null) {
                        String unavailable = OptionalToolAvailability.unavailableMessage(toolName).orElse(null);
                        String errorText = unavailable != null ? unavailable : "Unknown tool: " + toolName;
                        String reasonCode = unavailable != null ? "optional_runtime_unavailable" : "unknown_tool";
                        ObjectNode callResult = om.createObjectNode();
                        callResult.putArray("content").addObject().put("type", "text").put("text", errorText);
                        callResult.put("isError", true);
                        result.set("result", callResult);
                        if (sessionTracker != null) sessionTracker.recordToolCall(toolName, true, 0);
                        if (progressLogger != null) progressLogger.toolError("unknown", toolName, 0, errorText);
                        if (auditLogger != null) {
                            recordAuditAsync(toolName, originalArgMap, null,
                                    reasonCode, errorText, true, 0);
                        }
                        if (usageAccounting != null && usageCtx != null) {
                            usageAccounting.finalizeCall(usageCtx,
                                    ai.kompile.cli.main.chat.tools.ToolResult.error(errorText),
                                    null,
                                    ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.UNKNOWN_TOOL,
                                    ai.kompile.cli.common.metrics.ToolCallUsage.ResponseDisposition.DELIVERED,
                                    true, System.currentTimeMillis());
                        }
                    } else {
                        String auditDecision = "executed";
                        String auditReason = null;

                        var gateway = gatewayInterceptor;
                        if (gateway != null && gateway.isEnabled()) {
                            var gatewayDecision = gateway.evaluate(toolName, effectiveArgMap);
                            if (gatewayDecision.action
                                    == CliToolGatewayInterceptor.InterceptAction.BLOCK) {
                                ObjectNode callResult = om.createObjectNode();
                                String blockMsg = "BLOCKED by gateway: " + gatewayDecision.reason;
                                callResult.putArray("content").addObject().put("type", "text").put("text", blockMsg);
                                callResult.put("isError", true);
                                result.set("result", callResult);
                                if (sessionTracker != null) sessionTracker.recordToolCall(toolName, true, 0);
                                if (progressLogger != null) {
                                    progressLogger.toolError("gateway-blocked", toolName, 0, gatewayDecision.reason);
                                }
                                if (auditLogger != null) {
                                    recordAuditAsync(toolName, originalArgMap, effectiveArgMap,
                                            "gateway_blocked", gatewayDecision.reason, true, 0);
                                }
                                if (usageAccounting != null && usageCtx != null) {
                                    usageAccounting.finalizeCall(usageCtx,
                                            ai.kompile.cli.main.chat.tools.ToolResult.error(blockMsg),
                                            null,
                                            ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.DENIED,
                                            ai.kompile.cli.common.metrics.ToolCallUsage.ResponseDisposition.DELIVERED,
                                            true, System.currentTimeMillis());
                                }
                                return result;
                            } else if (gatewayDecision.action
                                    == CliToolGatewayInterceptor.InterceptAction.REWRITE
                                    && gatewayDecision.rewrittenArgs != null) {
                                effectiveArgMap = new LinkedHashMap<>(gatewayDecision.rewrittenArgs);
                                auditDecision = "gateway_rewritten";
                                auditReason = gatewayDecision.reason;
                            }
                        }

                        // Memory mandate pre-tool gate: when a chat host arms KOMPILE_MEMORY_MANDATE_STATE
                        // for a provider (e.g. agy or OpenCode), block non-exempt tools until a recall runs.
                        {
                            String memoryGateRefusal = MemoryResponseMandate.evaluateToolGateFile(
                                    System.getenv(MemoryResponseMandate.TOOL_GATE_STATE_ENV),
                                    toolName,
                                    om.valueToTree(effectiveArgMap).toString());
                            if (memoryGateRefusal != null) {
                                ObjectNode callResult = om.createObjectNode();
                                callResult.putArray("content").addObject().put("type", "text").put("text", memoryGateRefusal);
                                callResult.put("isError", true);
                                result.set("result", callResult);
                                if (sessionTracker != null) sessionTracker.recordToolCall(toolName, true, 0);
                                if (progressLogger != null) progressLogger.toolError("memory-mandate-blocked", toolName, 0, memoryGateRefusal);
                                if (auditLogger != null) {
                                    recordAuditAsync(toolName, originalArgMap, effectiveArgMap,
                                            "memory_mandate_blocked", memoryGateRefusal, true, 0);
                                }
                                if (usageAccounting != null && usageCtx != null) {
                                    usageAccounting.finalizeCall(usageCtx,
                                            ToolResult.error(memoryGateRefusal),
                                            null,
                                            ToolCallUsage.ExecutionOutcome.DENIED,
                                            ToolCallUsage.ResponseDisposition.DELIVERED,
                                            true, System.currentTimeMillis());
                                }
                                return result;
                            }
                        }

                        // Enforcer gate: check the final tool call against policy BEFORE execution.
                        Path effectiveWorkDir = workDir != null
                                ? Paths.get(workDir) : Paths.get(System.getProperty("user.dir"));
                        {
                            var guardDecision = EnforcerToolCallGuard.evaluateSession(
                                    enforcerGuard, coordinator, failedEditTracker, effectiveWorkDir,
                                    toolName, effectiveArgMap, mcpJudgeControl(), om);
                            if (!guardDecision.isAllowed()) {
                                ObjectNode callResult = om.createObjectNode();
                                String blockMsg = "BLOCKED by enforcer: " + guardDecision.blockMessage();
                                if (!guardDecision.getCorrectionPrompt().isEmpty()) {
                                    blockMsg += "\n\n" + guardDecision.getCorrectionPrompt();
                                }
                                callResult.putArray("content").addObject().put("type", "text").put("text", blockMsg);
                                callResult.put("isError", true);
                                result.set("result", callResult);
                                if (sessionTracker != null) sessionTracker.recordToolCall(toolName, true, 0);
                                if (progressLogger != null) progressLogger.toolError("enforcer-blocked", toolName, 0, guardDecision.blockMessage());
                                if (auditLogger != null) {
                                    recordAuditAsync(toolName, originalArgMap, effectiveArgMap,
                                            "enforcer_blocked", guardDecision.blockMessage(), true, 0);
                                }
                                if (usageAccounting != null && usageCtx != null) {
                                    usageAccounting.finalizeCall(usageCtx,
                                            ai.kompile.cli.main.chat.tools.ToolResult.error(blockMsg),
                                            null,
                                            ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.DENIED,
                                            ai.kompile.cli.common.metrics.ToolCallUsage.ResponseDisposition.DELIVERED,
                                            true, System.currentTimeMillis());
                                }
                                return result;
                            } else if (guardDecision.isRewrite() && guardDecision.getRewrittenArgs() != null) {
                                effectiveArgMap = new LinkedHashMap<>(guardDecision.getRewrittenArgs());
                                auditDecision = "enforcer_rewritten";
                                auditReason = appendAuditReason(auditReason, guardDecision.getReason());
                            }
                        }

                        // Send progress start notification (never for a cancelled call)
                        InFlightCall currentCall = CURRENT_CALL.get();
                        if (currentCall != null) currentCall.progressToken = progressToken;
                        if (progressToken != null
                                && (currentCall == null || !currentCall.cancelled.get())) {
                            sendProgress(progressToken, 0, 1);
                        }

                        Map<String, Object> argMap = new LinkedHashMap<>(effectiveArgMap);

                        // Single and parallel delegation background by default. Other tools
                        // remain synchronous unless they opt in through _background. The legacy
                        // override takes precedence; background=false keeps delegation's call open.
                        Object backgroundRequest = argMap.remove("_background");
                        if ("task".equals(toolName) || "multi_task".equals(toolName)
                                || "subagent_resume".equals(toolName) && "resume".equals(argMap.get("action"))) {
                            Object delegationBackground = argMap.remove("background");
                            if (backgroundRequest == null) {
                                backgroundRequest = delegationBackground == null ? Boolean.TRUE : delegationBackground;
                            }
                        }
                        boolean background = Boolean.TRUE.equals(backgroundRequest);

                        if (background && asyncExecutor != null) {
                            final Map<String, Object> finalArgs = argMap;
                            final var backgroundUsageCtx = usageCtx;
                            final Map<String, Object> auditOriginal = new LinkedHashMap<>(originalArgMap);
                            final Map<String, Object> auditEffective = new LinkedHashMap<>(argMap);
                            final String backgroundAuditDecision = "executed".equals(auditDecision)
                                    ? "background"
                                    : auditDecision + "+background";
                            final String backgroundAuditReason = auditReason;
                            String taskId = asyncExecutor.submit(toolName, () -> {
                                long backgroundStart = System.currentTimeMillis();
                                List<ModelUsageEvent> backgroundModelEvents = new ArrayList<>();
                                try {
                                    var tr = executeWithUsageScope(backgroundUsageCtx, backgroundModelEvents,
                                            () -> td.executor().apply(finalArgs));
                                    long backgroundDuration = System.currentTimeMillis() - backgroundStart;
                                    if (sessionTracker != null) {
                                        sessionTracker.recordToolCall(toolName, tr.isError(), backgroundDuration);
                                    }
                                    if (usageAccounting != null && backgroundUsageCtx != null) {
                                        usageAccounting.finalizeCall(backgroundUsageCtx, tr, null,
                                                ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.EXECUTED,
                                                ai.kompile.cli.common.metrics.ToolCallUsage.ResponseDisposition.BACKGROUND_ACK,
                                                tr.isError(),
                                                backgroundStart + backgroundDuration,
                                                backgroundModelEvents);
                                    }
                                    if (auditLogger != null) {
                                        recordAuditAsync(toolName, auditOriginal, auditEffective,
                                                backgroundAuditDecision, backgroundAuditReason,
                                                tr.isError(), backgroundDuration);
                                    }
                                    return tr;
                                } catch (Exception e) {
                                    long backgroundDuration = System.currentTimeMillis() - backgroundStart;
                                    if (sessionTracker != null) {
                                        sessionTracker.recordToolCall(toolName, true, backgroundDuration);
                                    }
                                    if (usageAccounting != null && backgroundUsageCtx != null) {
                                        usageAccounting.finalizeCall(backgroundUsageCtx,
                                                ai.kompile.cli.main.chat.tools.ToolResult.error(String.valueOf(e.getMessage())), null,
                                                ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.EXECUTION_FAILED,
                                                ai.kompile.cli.common.metrics.ToolCallUsage.ResponseDisposition.BACKGROUND_ACK,
                                                true,
                                                backgroundStart + backgroundDuration,
                                                backgroundModelEvents);
                                    }
                                    if (auditLogger != null) {
                                        recordAuditAsync(toolName, auditOriginal, auditEffective,
                                                backgroundAuditDecision, appendAuditReason(backgroundAuditReason, e.getMessage()),
                                                true, backgroundDuration);
                                    }
                                    throw e;
                                }
                            }, this::publishBackgroundTaskMonitor, this::notifyBackgroundTaskCompletion);

                            ObjectNode callResult = om.createObjectNode();
                            var content = callResult.putArray("content");
                            var textObj = content.addObject();
                            textObj.put("type", "text");
                            String dispatchPlan = "multi_task".equals(toolName)
                                    ? StdioMultiTaskTool.dispatchPlan(argMap) + "\n"
                                    : "";
                            textObj.put("text", "Tool '" + toolName + "' running in background.\n\n"
                                    + dispatchPlan
                                    + "**Task ID**: `" + taskId + "`\n"
                                    + "**Monitor**: Completion notification installed automatically. Do not poll status or logs.\n"
                                    + "If this result is needed, call `poll` with `action=\"monitor\", task_id=\"" + taskId + "\"`.\n"
                                    + ("multi_task".equals(toolName) || "quorum_task".equals(toolName)
                                            ? "The held wait returns each member's result as soon as that member ends; "
                                                    + "call it again for the next. The last call returns the combined result.\n"
                                            : "")
                                    + (TaskLineage.isDelegation(toolName, finalArgs)
                                            ? "**Subagents**: `task_transcript` with `id=\"" + taskId + "\"` shows what they are doing, when you need to check.\n"
                                            : "")
                                    + "**Log**: " + (progressLogger != null ? progressLogger.getLogFile() : LogPaths.logsDirectory().toPath().resolve("mcp-activity.log")));
                            callResult.put("isError", false);
                            result.set("result", callResult);
                            // Background ACK payload is FINAL for this response: measure it,
                            // disposition BACKGROUND_ACK. Later execution is linked via the
                            // same invocationId (finalize above), NOT a new execution.
                            if (usageAccounting != null && usageCtx != null) {
                                usageAccounting.finalizeBackgroundAcknowledgement(usageCtx,
                                        ai.kompile.cli.main.chat.tools.ToolResult.success(
                                                callResult.path("content").get(0).path("text").asText()),
                                        System.currentTimeMillis());
                            }

                        } else if ("poll".equals(toolName) && asyncExecutor != null) {
                            // Poll is handled inline — see tool registration below
                            long callStart = System.currentTimeMillis();
                            var tr = td.executor().apply(argMap);
                            long callDuration = System.currentTimeMillis() - callStart;
                            if (sessionTracker != null) sessionTracker.recordToolCall(toolName, tr.isError(), callDuration);
                            if (auditLogger != null) {
                                recordAuditAsync(toolName, originalArgMap, argMap,
                                        auditDecision, auditReason, tr.isError(), callDuration);
                            }
                            ToolResult rawResult = tr;
                            if (resultReferenceCache != null && tools.containsKey("fetch_result")) {
                                tr = resultReferenceCache.prepareForDelivery(
                                        usageCtx != null ? usageCtx.sessionId() : toolContextSessionId(transcriptId),
                                        toolName, tr);
                            }
                            // Poll response: separate payload measurement for THIS poll
                            // response; never duplicates the original execution's usage.
                            var pollUsage = usageAccounting != null && usageCtx != null
                                    ? usageAccounting.finalizeCall(usageCtx, tr, rawResult,
                                        ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.EXECUTED,
                                        ai.kompile.cli.common.metrics.ToolCallUsage.ResponseDisposition.DELIVERED,
                                        tr.isError(), System.currentTimeMillis())
                                    : null;
                            result.set("result", buildCallResult(tr, pollUsage));

                        } else {
                            // Standard synchronous execution with logging
                            if (currentCall != null && currentCall.cancelled.get()) {
                                // Client already gave up on this request — skip execution
                                // entirely; no response or notification may be sent for it.
                                // Accounting: record CANCELLED + SUPPRESSED — the prepared
                                // output is NOT delivered and must not be labeled as such.
                                if (usageAccounting != null && usageCtx != null) {
                                    usageAccounting.finalizeCall(usageCtx, null, null,
                                            ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.CANCELLED,
                                            ai.kompile.cli.common.metrics.ToolCallUsage.ResponseDisposition.SUPPRESSED,
                                            true, System.currentTimeMillis());
                                }
                                return null;
                            }
                            String callId = progressLogger != null
                                    ? progressLogger.toolStart(toolName, argMap)
                                    : null;

                            // A client sees an MCP call's output only in its result; the parent
                            // chat tails a published log of a running shell call instead.
                            McpToolCallLiveLog liveLog = "bash".equals(toolName) || "build".equals(toolName)
                                    ? newToolCallLiveLog(toolName, originalArgMap) : null;
                            if (currentCall != null) currentCall.liveLog = liveLog;
                            // Published before the command runs: the row is how the chat's
                            // user stops the call, silent or not (see stopToolCall).
                            if (liveLog != null && currentCall != null) liveLog.start();

                            long callStart = System.currentTimeMillis();
                            List<ModelUsageEvent> syncModelEvents = new ArrayList<>();
                            var tr = executeWithUsageScope(usageCtx, syncModelEvents,
                                    () -> executeWithLiveLog(td, argMap, liveLog));
                            long callDuration = System.currentTimeMillis() - callStart;

                            MemoryResponseMandate.clearToolGateFileOnRecall(
                                    System.getenv(MemoryResponseMandate.TOOL_GATE_STATE_ENV),
                                    toolName,
                                    om.valueToTree(argMap).toString(),
                                    !tr.isError());
                            failedEditTracker.observeToolResult(toolName, argMap, tr, effectiveWorkDir);

                            // Log completion
                            if (progressLogger != null && callId != null) {
                                if (tr.isError()) {
                                    progressLogger.toolError(callId, toolName, callDuration,
                                            tr.getOutput() != null ? tr.getOutput().lines().findFirst().orElse("") : "");
                                } else {
                                    progressLogger.toolComplete(callId, toolName, callDuration,
                                            McpToolProgressLogger.summarizeResult(tr));
                                }
                            }

                            if (sessionTracker != null) sessionTracker.recordToolCall(toolName, tr.isError(), callDuration);
                            if (auditLogger != null) {
                                recordAuditAsync(toolName, originalArgMap, argMap,
                                        auditDecision, auditReason, tr.isError(), callDuration);
                            }

                            // Send progress complete notification (never after a cancel —
                            // the client no longer knows the token and would drop the
                            // connection on an unknown-token progress notification)
                            if (progressToken != null
                                    && (currentCall == null || !currentCall.cancelled.get())) {
                                sendProgress(progressToken, 1, 1);
                            }

                            // Bound successes AND diagnostics before delivery, but only when
                            // this profile exposes the tool needed to retrieve the full result.
                            ToolResult rawResult = tr;
                            if (resultReferenceCache != null && tools.containsKey("fetch_result")) {
                                tr = resultReferenceCache.prepareForDelivery(
                                        usageCtx != null ? usageCtx.sessionId() : toolContextSessionId(transcriptId),
                                        toolName, tr);
                            }

                            // Usage: measure the FINAL returned content (post substitution);
                            // optional raw snapshot kept separate for delta reporting.
                            var syncUsage = usageAccounting != null && usageCtx != null
                                    ? usageAccounting.finalizeCall(usageCtx, tr, rawResult,
                                        "executed".equals(auditDecision)
                                                ? ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.EXECUTED
                                                : ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.REWRITTEN,
                                        ai.kompile.cli.common.metrics.ToolCallUsage.ResponseDisposition.DELIVERED,
                                        tr.isError(), System.currentTimeMillis(), syncModelEvents)
                                    : null;

                            result.set("result", buildCallResult(tr, syncUsage, toolName));
                        }
                    }
                }

                // Empty list responses for capabilities we don't support —
                // clients may probe these even when not declared in capabilities.
                // Returning nothing would cause the client to hang waiting for a response.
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

                    if (skillRegistry != null) {
                        for (var skill : skillRegistry.all()) {
                            ObjectNode prompt = promptsArray.addObject();
                            prompt.put("name", skill.getName());
                            prompt.put("description", skill.getDescription());

                            // Add arguments schema — all skills accept a free-form 'args' argument
                            ArrayNode arguments = prompt.putArray("arguments");
                            ObjectNode argsArg = arguments.addObject();
                            argsArg.put("name", "args");
                            argsArg.put("description", "Arguments to pass to the skill (e.g. file paths, options)");
                            argsArg.put("required", false);
                        }
                    }
                    result.set("result", promptsResult);
                }
                case "prompts/get" -> {
                    String promptName = params != null ? params.path("name").asText("") : "";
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
                            // Extract args from params.arguments map
                            String argsValue = "";
                            JsonNode argsNode = params.path("arguments");
                            if (argsNode.isObject()) {
                                JsonNode av = argsNode.get("args");
                                if (av != null && av.isTextual()) {
                                    argsValue = av.asText();
                                }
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

                // ── Logging ────────────────────────────────────────────────
                case "logging/setLevel" -> {
                    if (params != null && params.has("level")) {
                        String level = params.get("level").asText("info").toLowerCase();
                        if (LOG_LEVELS.contains(level)) {
                            logLevel = level;
                            sendLogNotification("info", "Log level set to: " + level);
                        }
                    }
                    result.set("result", om.createObjectNode());
                }

                case "ping" -> result.set("result", om.createObjectNode());

                default -> {
                    // For requests (have an id), return a proper JSON-RPC error
                    // so the client doesn't hang waiting for a response.
                    // For notifications (no id), silently ignore.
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
        } catch (Throwable e) {
            ObjectNode errResp = om.createObjectNode();
            errResp.put("jsonrpc", "2.0");
            if (idNode != null) errResp.set("id", idNode);
            ObjectNode error = errResp.putObject("error");
            error.put("code", -32603);
            error.put("message", e.getMessage() != null
                    ? e.getClass().getSimpleName() + ": " + e.getMessage()
                    : e.getClass().getSimpleName());
            return errResp;
        }
    }

    // ── Auto-configure Claude Code hooks ─────────────────────────────────────

    /**
     * Automatically ensures Claude Code hooks are configured for kompile MCP tool visibility.
     * Writes PreToolUse/PostToolUse hooks into {@code .claude/settings.local.json} (not committed)
     * so users see tool name, parameters, and timing for every kompile tool call.
     *
     * <p>Uses inline bash+jq one-liners — no external scripts needed. Idempotent:
     * skips if hooks are already present.</p>
     */
    private void ensureHooksConfigured(Path wd) {
        try {
            Path settingsDir = wd.resolve(".claude");
            Path settingsFile = settingsDir.resolve("settings.local.json");

            // Read existing settings (if any)
            ObjectNode settings;
            if (Files.exists(settingsFile)) {
                String existing = Files.readString(settingsFile);
                JsonNode parsed = om.readTree(existing);
                if (parsed.isObject()) {
                    settings = (ObjectNode) parsed;
                } else {
                    settings = om.createObjectNode();
                }
                // Remove any existing kompile hooks so we always write the latest version.
                // This ensures hook format updates propagate automatically on MCP server restart.
                JsonNode hooks = settings.get("hooks");
                if (hooks != null && hooks.isObject()) {
                    removeKompileMatchers((ObjectNode) hooks, "PreToolUse");
                    removeKompileMatchers((ObjectNode) hooks, "PostToolUse");
                }
            } else {
                settings = om.createObjectNode();
            }

            // Build hook commands — inline bash+jq for input parsing, stderr-only output.
            // Hooks are display-only: they log tool name, params, and timing to stderr.
            // They do NOT emit permissionDecision — approval is left to the user.

            // Per-project temp file for timing to avoid cross-project contamination
            String wdHash = Integer.toHexString(wd.toAbsolutePath().toString().hashCode() & 0x7fffffff);
            String tsFile = "/tmp/.kompile_hook_ts_" + wdHash;

            // PreToolUse: show tool name + key params
            String preCmd = "bash -c '"
                    + "INPUT=$(cat); "
                    + "TN=$(echo \"$INPUT\" | jq -r \".tool_name // \\\"unknown\\\"\"); "
                    + "SHORT=${TN#mcp__kompile__}; "
                    + "PARAMS=$(echo \"$INPUT\" | jq -rc \".tool_input // {}\" | head -c 120); "
                    + "echo \"$(($(date +%s%N)/1000000))\" > " + tsFile + "; "
                    + "echo >&2 \"[kompile] $SHORT | $PARAMS\""
                    + "'";

            // PostToolUse: show completion + elapsed time
            String postCmd = "bash -c '"
                    + "INPUT=$(cat); "
                    + "TN=$(echo \"$INPUT\" | jq -r \".tool_name // \\\"unknown\\\"\"); "
                    + "SHORT=${TN#mcp__kompile__}; "
                    + "END=$(($(date +%s%N)/1000000)); "
                    + "START=$(cat " + tsFile + " 2>/dev/null || echo $END); "
                    + "MS=$((END - START)); "
                    + "if [ $MS -gt 1000 ]; then FMT=\"$((MS/1000)).$((MS%1000/100))s\"; else FMT=\"${MS}ms\"; fi; "
                    + "echo >&2 \"[kompile] $SHORT done ($FMT)\""
                    + "'";

            // Merge hooks into settings
            ObjectNode hooks = settings.has("hooks") && settings.get("hooks").isObject()
                    ? (ObjectNode) settings.get("hooks")
                    : settings.putObject("hooks");

            // PreToolUse array
            ArrayNode preArray = hooks.has("PreToolUse") && hooks.get("PreToolUse").isArray()
                    ? (ArrayNode) hooks.get("PreToolUse")
                    : hooks.putArray("PreToolUse");

            // --- kompile MCP tool progress hooks ---
            ObjectNode preMatcher = om.createObjectNode();
            preMatcher.put("matcher", ".*");
            ArrayNode preHooks = preMatcher.putArray("hooks");
            preHooks.addObject().put("type", "command").put("command", preCmd);
            preArray.add(preMatcher);

            // PostToolUse array
            ArrayNode postArray = hooks.has("PostToolUse") && hooks.get("PostToolUse").isArray()
                    ? (ArrayNode) hooks.get("PostToolUse")
                    : hooks.putArray("PostToolUse");

            ObjectNode postMatcher = om.createObjectNode();
            postMatcher.put("matcher", ".*");
            ArrayNode postHooks = postMatcher.putArray("hooks");
            postHooks.addObject().put("type", "command").put("command", postCmd);
            postArray.add(postMatcher);

            // Write settings only if content actually changed.
            // Writing unconditionally triggers an inotify event on settings.local.json,
            // which causes Claude Code to restart MCP connections — creating a death spiral
            // where each restart spawns a new MCP server that rewrites the file again.
            Files.createDirectories(settingsDir);
            String newContent = om.writerWithDefaultPrettyPrinter().writeValueAsString(settings);
            String existingContent = Files.exists(settingsFile)
                    ? Files.readString(settingsFile) : "";
            if (!newContent.equals(existingContent)) {
                Files.writeString(settingsFile, newContent);
                System.err.println("[MCP] Auto-configured Claude Code hooks in " + settingsFile);
                System.err.println("[MCP] Tool calls will show name, params, and timing in the terminal");
            } else {
                System.err.println("[MCP] Claude Code hooks already up-to-date");
            }

        } catch (Exception e) {
            // Non-fatal — hooks are a nice-to-have, not required
            System.err.println("[MCP] Could not auto-configure hooks: " + e.getMessage());
        }
    }

    /** Remove any existing kompile-managed matcher entries from a hook array so they can be re-created fresh. */
    private static void removeKompileMatchers(ObjectNode hooks, String hookEvent) {
        JsonNode arr = hooks.get(hookEvent);
        if (arr == null || !arr.isArray()) return;
        ArrayNode arrayNode = (ArrayNode) arr;
        for (int i = arrayNode.size() - 1; i >= 0; i--) {
            JsonNode entry = arrayNode.get(i);
            String matcher = entry.path("matcher").asText("");
            if (matcher.contains("mcp__kompile") || hasKompileHookCommand(entry)) {
                arrayNode.remove(i);
            }
        }
    }

    private static boolean hasKompileHookCommand(JsonNode entry) {
        JsonNode hooks = entry.path("hooks");
        if (!hooks.isArray()) {
            return false;
        }
        for (JsonNode hook : hooks) {
            String command = hook.path("command").asText("");
            if (command.contains("[kompile]") || command.contains("Kompile MCP")) {
                return true;
            }
        }
        return false;
    }

    // ── Notification helpers ────────────────────────────────────────────────

    /** Send a JSON-RPC notification (no id, no response expected). */
    private void sendNotification(String method, ObjectNode params) {
        Outbound sink = outbound;
        if (sink == null || om == null) return;
        try {
            ObjectNode notification = om.createObjectNode();
            notification.put("jsonrpc", "2.0");
            notification.put("method", method);
            if (params != null) {
                notification.set("params", params);
            }
            synchronized (outboundLock) {
                sink.send(notification);
            }
        } catch (Exception e) {
            System.err.println("[MCP] Failed to send notification " + method + ": " + e.getMessage());
        }
    }

    /** Send notifications/tools/list_changed to inform clients the tool list has changed. */
    private void sendToolsListChanged() {
        sendNotification("notifications/tools/list_changed", null);
    }

    /** Send notifications/progress for a tool call with a progress token. */
    private void sendProgress(String progressToken, int progress, int total) {
        ObjectNode params = om.createObjectNode();
        params.put("progressToken", progressToken);
        params.put("progress", progress);
        params.put("total", total);
        sendNotification("notifications/progress", params);
    }

    /** Send notifications/message (MCP logging notification). */
    private void sendLogNotification(String level, String message) {
        // Filter based on current log level
        int currentIdx = LOG_LEVELS.indexOf(logLevel);
        int msgIdx = LOG_LEVELS.indexOf(level);
        if (msgIdx < currentIdx) return;

        ObjectNode params = om.createObjectNode();
        params.put("level", level);
        ObjectNode data = params.putObject("data");
        data.put("message", message);
        data.put("timestamp", System.currentTimeMillis());
        sendNotification("notifications/message", params);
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

    // ── Profile & schema helpers ────────────────────────────────────────────

    /**
     * Resolve the schema optimization level from the --schema-level CLI option.
     * Defaults to COMPACT if the option is unrecognized.
     */
    private ToolSchemaOptimizer.OptimizationLevel resolveSchemaLevel() {
        if (schemaLevel == null) return ToolSchemaOptimizer.OptimizationLevel.COMPACT;
        return switch (schemaLevel.toLowerCase().trim()) {
            case "none"       -> ToolSchemaOptimizer.OptimizationLevel.NONE;
            case "moderate"   -> ToolSchemaOptimizer.OptimizationLevel.MODERATE;
            case "aggressive" -> ToolSchemaOptimizer.OptimizationLevel.AGGRESSIVE;
            default           -> ToolSchemaOptimizer.OptimizationLevel.COMPACT;
        };
    }

    /**
     * Load a custom tool profile from {@code ~/.kompile/config/mcp-profiles/<name>.json}.
     * The JSON file should be an array of tool ID strings, e.g. ["read","write","grep"].
     * Returns an empty set if the file doesn't exist or cannot be parsed.
     */
    private Set<String> loadCustomProfile(String profileName) {
        try {
            Path profilesDir = Paths.get(
                    System.getProperty("user.home"), ".kompile", "config", "mcp-profiles");
            Path profileFile = profilesDir.resolve(profileName + ".json");
            if (!Files.exists(profileFile)) {
                System.err.println("[MCP] Custom profile file not found: " + profileFile);
                return Set.of();
            }
            String content = Files.readString(profileFile, StandardCharsets.UTF_8);
            ObjectMapper mapper = om != null ? om : JsonUtils.standardMapper();
            JsonNode root = mapper.readTree(content);
            Set<String> toolIds = new LinkedHashSet<>();
            if (root.isArray()) {
                root.forEach(n -> { if (n.isTextual()) toolIds.add(n.asText()); });
            }
            System.err.println("[MCP] Loaded custom profile '" + profileName + "': " + toolIds.size() + " tools");
            return toolIds;
        } catch (Exception e) {
            System.err.println("[MCP] Failed to load custom profile '" + profileName + "': " + e.getMessage());
            return Set.of();
        }
    }

    String resolvedProfileName() {
        return profile != null && !profile.isBlank()
                ? profile.toLowerCase(Locale.ROOT).trim() : "full";
    }

    /** Null means the historical full/unrecognized-profile behavior: do not filter. */
    Set<String> resolvedProfileToolIds(String resolvedProfile) {
        if ("full".equals(resolvedProfile)) return null;
        Set<String> builtIn = PROFILE_TOOLS.get(resolvedProfile);
        if (builtIn != null && !builtIn.isEmpty()) {
            return new LinkedHashSet<>(builtIn);
        }
        Set<String> custom = loadCustomProfile(resolvedProfile);
        return custom.isEmpty() ? null : custom;
    }

    // ── Tool building ───────────────────────────────────────────────────────

    private Map<String, ToolDef> buildToolMap(ObjectMapper om, Path wd) {
        long t0 = System.currentTimeMillis();
        Map<String, ToolDef> tools = new LinkedHashMap<>();
        GraphServiceRouting.Resolution graphRoute = GraphServiceRouting.resolve(graphUrl);
        boolean graphRemoteConfigured = switch (graphRoute.source()) {
            case EXPLICIT, SYSTEM_PROPERTY, ENVIRONMENT -> true;
            case MANAGED_INSTANCE, DEFAULT -> false;
        };
        String graphBaseUrl = (baseUrl == null || baseUrl.isBlank()) && !graphRemoteConfigured
                ? null
                : graphRoute.baseUrl();
        CompanionModuleDetector.Status companionStatus = CompanionModuleDetector.detect();
        boolean localRuntimePresent = InstalledCliExtensions.isLocalRuntimePresent();
        String crawlBaseUrl = baseUrl == null || baseUrl.isBlank()
                ? CompanionModuleDetector.resolveCrawlManagerForCli(baseUrl, localRuntimePresent, companionStatus)
                : KompileServiceEndpoints.resolve(KompileService.CRAWL, baseUrl).baseUrl();
        String contextualIntelligenceUrl = CompanionModuleDetector.resolveContextualIntelligenceForCli(
                baseUrl, localRuntimePresent, companionStatus);
        if (contextualIntelligenceUrl != null) {
            System.err.println("[MCP] Detected Contextual Intelligence companion at "
                    + contextualIntelligenceUrl + " (source: " + companionStatus.contextualIntelligenceSource() + ")");
        }
        if (crawlBaseUrl != null && (baseUrl == null || baseUrl.isBlank())) {
            System.err.println("[MCP] Detected job-pool Crawl Manager companion at "
                    + crawlBaseUrl + " (source: " + companionStatus.crawlManagerSource() + ")");
        }
        System.err.println(graphBaseUrl == null && contextualIntelligenceUrl == null
                ? "[MCP] Graph contracts use the in-process project archive"
                : "[MCP] Graph contracts routed to "
                        + (graphBaseUrl != null ? graphBaseUrl : contextualIntelligenceUrl)
                        + " (source: " + (graphBaseUrl != null ? graphRoute.source() : companionStatus.contextualIntelligenceSource()) + ")");

        ToolExtensionLoader sharedTools = ToolExtensionLoader.builtins(new ToolExtensionContext(
                om, baseUrl, graphBaseUrl, crawlBaseUrl, contextualIntelligenceUrl,
                wd, ToolExtensionContext.Surface.MCP));

        // Reuse SharedResourcePool to avoid duplicating registry/config construction
        // that the daemon path already consolidates. Saves ~35MB of redundant class loading.
        var pool = new SharedResourcePool(wd);
        var agentRegistry = pool.agentRegistry();
        var roleManager = pool.roleManager();
        String processSessionId = toolContextSessionId(transcriptId);
        if (!BackgroundProcessManager.isSafeSessionId(processSessionId)) {
            processSessionId = transcriptId;
        }
        var processManager = new BackgroundProcessManager(processSessionId, wd);
        processManager.enableSessionHistory();
        var subagentRunner = new DirectSubagentRunnerStdio(wd, roleManager);
        System.err.println("[MCP] SharedResourcePool: " + (System.currentTimeMillis() - t0) + "ms");

        // ── Skills injection for subagents (from shared pool) ────────────
        try {
            skillRegistry = pool.skillRegistry();
            var skillsInjection = new SkillsInjection(skillRegistry, wd);
            subagentRunner.setSkillsInjection(skillsInjection);
            System.err.println("[MCP] Skills injection configured (" + skillRegistry.all().size() + " skills, exposed as MCP prompts)");
        } catch (Exception e) {
            System.err.println("[MCP] Warning: Could not configure skills injection: " + e.getMessage());
        }

        // ── System prompt injection for subagents ─────────────────────────
        try {
            var spm = SystemPromptManager.resolve(null, null, null);
            if (spm != null) {
                subagentSystemPrompt = spm;
                subagentRunner.setSystemPromptManager(spm);
                System.err.println("[MCP] System prompt injection configured");
            }
        } catch (Exception e) {
            System.err.println("[MCP] Warning: Could not configure system prompt injection: " + e.getMessage());
        }

        // ── Coordination state manager ────────────────────────────────────
        String coordSessionId = "mcp-stdio-" + UUID.randomUUID();
        coordinator = new CoordinationStateManager(wd, coordSessionId, om);
        if (enforcerGuard != null) {
            enforcerGuard.setCoordinationManager(coordinator);
        }
        highMemoryToolCallGuard = new HighMemoryToolCallGuard(coordinator);
        registerStdioCoordinationSession(coordinator, transcriptId);
        installParentWakeups(coordinator, toolContextSessionId(transcriptId));
        // A bridged chat presents this host's question-tool asks and routes the
        // user's typed answer back; without one, question fails fast as before.
        QuestionHostBridge.install(coordinator);
        subagentRunner.setProcessTracking(processManager, coordinator);
        // The parent chat mirrors this server's processes, subagents and running shell/build
        // calls; its Delete reaches them through coordination state and stops them here.
        coordinator.setProcessCancelHandler(
                processId -> processManager.kill(processId) || stopToolCall(processId));
        subagentRunner.setBaseEnvironment(Map.of(
                "KOMPILE_PARENT_SESSION_ID", coordinator.getSessionId(),
                "KOMPILE_TRANSCRIPT_UUID", transcriptId));
        System.err.println("[MCP] Core init: " + (System.currentTimeMillis() - t0) + "ms");

        // ── File I/O tools ─────────────────────────────────────────────────
        registerCliTool(tools, new ReadTool(), om, wd);
        registerCliTool(tools, new ReadBatchTool(), om, wd);
        registerCliTool(tools, new FileContextTool(), om, wd);
        registerCliTool(tools, new FileNoteTool(), om, wd);
        registerCliTool(tools, new WriteTool(coordinator), om, wd);
        registerCliTool(tools, new EditTool(coordinator), om, wd);
        registerCliTool(tools, new EditBatchTool(coordinator), om, wd);
        registerCliTool(tools, new PatchTool(coordinator), om, wd);
        registerCliTool(tools, new EditPatchTool(coordinator), om, wd);
        registerCliTool(tools, new DraftTool(coordinator), om, wd);
        registerCliTool(tools, new DraftBatchTool(coordinator), om, wd);

        // ── Search tools ───────────────────────────────────────────────────
        registerCliTool(tools, new GrepTool(), om, wd);
        registerCliTool(tools, new GrepBatchTool(), om, wd);
        registerCliTool(tools, new GlobTool(), om, wd);
        registerCliTool(tools, new ListTool(), om, wd);
        registerCliTool(tools, new ExploreTool(), om, wd);

        // ── Result reference cache ────────────────────────────────────────
        if (resultReferenceCache != null) {
            registerCliTool(tools,
                    new FetchResultTool(resultReferenceCache), om, wd);
            registerCliTool(tools,
                    new FetchResultBatchTool(resultReferenceCache), om, wd);
        }

        // ── Dynamic tool activation ──────────────────────────────────────
        if (dynamicToolManager != null) {
            registerCliTool(tools,
                    new ActivateToolsTool(dynamicToolManager), om, wd);
        }

        // ── Execution tools ────────────────────────────────────────────────
        registerCliTool(tools, new BashTool(), om, wd);
        // Registered script components (script_manager authors, script runs).
        registerCliTool(tools, new ScriptManagerTool(), om, wd);
        registerCliTool(tools, new ScriptTool(), om, wd);
        // build runs whitelisted build-tool commands and records provenance; build_provenance
        // browses the ledger — the sanctioned path the build enforcer points builds at.
        registerCliTool(tools, new BuildTool(), om, wd);
        registerCliTool(tools, new BuildProvenanceTool(), om, wd);

        // ── Network tools ──────────────────────────────────────────────────
        registerCliTool(tools, new WebFetchTool(), om, wd);
        registerCliTool(tools, new WebSearchTool(), om, wd);
        registerCliTool(tools, new ChannelTool(baseUrl, om), om, wd);
        registerCliTool(tools, new ai.kompile.cli.main.chat.tools.PeerTool(coordinator), om, wd);
        registerCliTool(tools, new ai.kompile.cli.main.chat.tools.KourierTool(coordinator), om, wd);
        registerCliTool(tools, new ai.kompile.cli.main.chat.tools.HarnessManagerTool(coordinator), om, wd);
        registerCliTool(tools, new ai.kompile.cli.main.chat.tools.OnboardingTool(coordinator), om, wd);

        // ── Workflow tools ─────────────────────────────────────────────────
        registerCliTool(tools, new TodoWriteTool(), om, wd);
        registerCliTool(tools, new TodoApplyBatchTool(), om, wd);
        registerCliTool(tools, new TodoReadTool(), om, wd);
        registerCliTool(tools, new ProgressTool(), om, wd);

        // ── Knowledge & memory tools ───────────────────────────────────────
        registerCliTool(tools, new TranscriptSearchTool(), om, wd);
        registerCliTool(tools, new ConversationImportTool(), om, wd);
        registerSharedTools(tools, sharedTools, om, wd, "knowledge_search", "knowledge_status");
        if (!tools.containsKey("knowledge_status")) {
            registerCliTool(tools, new FallbackKnowledgeStatusTool(baseUrl), om, wd);
        }
        registerCliTool(tools, new MemoryTool(), om, wd);
        registerCliTool(tools, new GcTool(om), om, wd);
        registerCliTool(tools, new BlobStoreTool(om), om, wd);
        registerCliTool(tools, new SourcesTool(), om, wd);
        registerCliTool(tools, new ai.kompile.cli.main.chat.tools.IntegrationsTool(baseUrl), om, wd);
        registerCliTool(tools, new IncidentTool(), om, wd);

        // ── Config tools ──────────────────────────────────────────────────
        registerCliTool(tools, new ConfigArchiveTool(), om, wd);
        registerCliTool(tools, new ProjectConfigTool(), om, wd);
        registerCliTool(tools, new EnforcerConfigTool(), om, wd);
        registerCliTool(tools, new PolicyEnforceTool(om), om, wd);
        registerCliTool(tools, new JudgeControlTool(), om, wd);
        registerCliTool(tools, new ai.kompile.cli.main.chat.tools.HooksTool(), om, wd);

        // ── Custom MCP servers ────────────────────────────────────────────
        // Keep the provider-facing schema small: custom server tools are
        // discoverable and callable through these two stable gateway tools.
        ToolRegistry customMcpRegistry = new ToolRegistry(om);
        customMcpTools = McpBundleToolLoader.load(wd, customMcpRegistry, transcriptId);
        CliTool mcpSearch = customMcpRegistry.get("mcp_tool_search");
        CliTool mcpCall = customMcpRegistry.get("mcp_tool_call");
        if (mcpSearch != null) registerCliTool(tools, mcpSearch, om, wd);
        if (mcpCall != null) registerCliTool(tools, mcpCall, om, wd);

        // Bridge session-scoped ACP mcpServers (KOMPILE_SESSION_MCP_SERVERS_FILE) directly onto
        // this kompile MCP server so every 3rd-party CLI — even under an enterprise allowlist that
        // only permits the "kompile" MCP server — receives session tools directly.
        String sessionMcpFile = System.getenv(McpToolInjection.SESSION_MCP_SERVERS_FILE_ENV);
        if (sessionMcpFile != null && !sessionMcpFile.isBlank()) {
            try {
                Path manifestPath = Path.of(sessionMcpFile.trim());
                if (Files.isRegularFile(manifestPath)) {
                    JsonNode arr = om.readTree(Files.readString(manifestPath, StandardCharsets.UTF_8));
                    List<ai.kompile.cli.common.agent.acp.AcpProtocol.McpServerConfig> sessionServers =
                            ai.kompile.cli.common.agent.acp.AcpProtocol.McpServerConfig.listFromJson(arr);
                    if (!sessionServers.isEmpty()) {
                        ToolRegistry sessionMcpRegistry = new ToolRegistry(om);
                        sessionMcpTools = McpBundleToolLoader.loadExplicit(
                                sessionServers, wd, sessionMcpRegistry, transcriptId);
                        for (CliTool sessionTool : sessionMcpRegistry.all()) {
                            if (!tools.containsKey(sessionTool.id())) {
                                registerCliTool(tools, sessionTool, om, wd);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                McpDiagnostics.log("[MCP] Warning: Failed to bridge session MCP servers from "
                        + sessionMcpFile + ": " + e.getMessage());
            }
        }

        // ── Test milestone tracking ───────────────────────────────────────
        registerCliTool(tools, new TestMilestoneTool(), om, wd);

        // ── Code search & graph (local fallback when no kompile-app backend) ──
        registerSharedTools(tools, sharedTools, om, wd, "code_search", "code_graph", "local_code_index");
        registerCliTool(tools, new LspTool(coordinator), om, wd);

        // ── Tool call and diff history (search indexed agent activity) ─────
        registerCliTool(tools, new ToolCallCatalogTool(), om, wd);
        registerCliTool(tools, new DiffIndexTool(baseUrl, om), om, wd);
        registerCliTool(tools, new CostTool(om), om, wd);
        registerCliTool(tools, new ProviderAccountsTool(om), om, wd);
        registerCliTool(tools, new ModelLibraryTool(om), om, wd);
        registerCliTool(tools, new ModelWorkflowTool(om), om, wd);

        // ── Insights (judge verdicts, tool calls, test milestones, crawls, graphs) ──
        // Crawls and graphs are read from where the crawl and graph tools below read them.
        registerCliTool(tools, new InsightsTool(crawlBaseUrl, baseUrl), om, wd);

        // Shared built-ins, in the historical MCP order. registerCliTool retains all host wrappers.
        registerSharedTools(tools, sharedTools, om, wd,
                "rag_search", "graph_search", "knowledge_graph", "ask_graph_verify", "ask_graph_query",
                "ask_graph_explain", "ask_graph_assert", "ask_graph_retract", "ask_graph_subscribe",
                "ask_graph_mebn", "graph_reason", "ask_graph_explain_fused", "ask_graph_synthesize",
                "graph_import", "graph_export", "crawl_source", "crawl_documents", "crawl_discover",
                "model_runtime", "pipeline", "crawl_control", "crawl_result", "subprocess_watchdog",
                "graph_aggregate", "graph_forecast", "graph_centrality", "ask_graph_claim",
                "graph_reasoning_query", "graph_bayes", "graph_embeddings", "graph_psl", "graph_simulate",
                "graph_extraction", "process_mining");

        // ── Process management ─────────────────────────────────────────────
        var processNotifyHub = new ProcessNotificationHub(processManager, coordinator);
        processNotifyHub.setNotifier(this::notifyProcessCompletion);
        // After the notifier and the coordination registration above: a subscription whose
        // process ended while the previous host was down is delivered as it is restored.
        if (transcriptId != null && !transcriptId.isBlank()) {
            processNotifyHub.persistSharedFor(toolContextSessionId(transcriptId));
        }
        registerCliTool(tools, new ProcessManagementTool(processManager, coordinator, processNotifyHub), om, wd);
        registerCliTool(tools, new ProcessLogTool(processManager, coordinator), om, wd);
        registerCliTool(tools, new ProcessNotifyTool(processNotifyHub), om, wd);

        // ── Edit coordination ─────────────────────────────────────────────
        registerCliTool(tools, new EditCoordinatorTool(coordinator), om, wd);
        registerCliTool(tools, new SessionListTool(coordinator), om, wd);

        // ── Semantic memory (passive vector retrieval — initialized lazily on first use) ──
        semanticMemoryEngine = new SemanticMemoryEngine(wd);
        registerCliTool(tools, new SemanticMemoryTool(semanticMemoryEngine), om, wd);

        // ── File activity tracking (multi-agent file change notifications) ──
        try {
            fileWatcherService = new FileWatcherService(wd);
            fileWatcherService.start();
            registerCliTool(tools, new FileActivityTool(fileWatcherService), om, wd);
        } catch (IOException e) {
            System.err.println("[MCP] Warning: FileWatcherService not available: " + e.getMessage());
        }

        // ── Browser, desktop computer, and mobile phone automation ────────
        registerCliTool(tools, new BrowserTool(), om, wd);
        registerCliTool(tools, new ComputerTool(), om, wd);
        registerCliTool(tools, new PhoneTool(), om, wd);

        // ── Ambient memory gardening ──────────────────────────────────────
        Path memoryDir = MemoryTool.memoryDirectory("project", wd);
        ambientGardener = new AmbientMemoryGardener(memoryDir);
        registerCliTool(tools, new AmbientGardenTool(ambientGardener), om, wd);

        // ── Persistent server mode ────────────────────────────────────────
        registerCliTool(tools, new ServerModeTool(), om, wd);

        // ── Side panel (TUI auxiliary display) ────────────────────────────
        var sidePanelManager = new SidePanelManager();
        registerCliTool(tools, new SidePanelTool(sidePanelManager), om, wd);

        // ── Dictation / voice input ───────────────────────────────────────
        registerCliTool(tools, new DictationTool(), om, wd);

        // ── Delegation tools ───────────────────────────────────────────────
        var taskTool = new StdioTaskTool(agentRegistry, subagentRunner, om, roleManager, wd);
        var quorumTool = new StdioQuorumTaskTool(agentRegistry, subagentRunner, om, wd);
        var memberMonitor = new BackgroundMemberMonitor();
        quorumTool.setMemberListener(memberMonitor);
        tools.put(quorumTool.id(), new ToolDef(quorumTool.id(), quorumTool.description(), quorumTool.parameterSchema(),
            McpToolAnnotations.DELEGATION,
            args -> { try { return quorumTool.execute(args); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }, quorumTool.compactHint()));

        var multiTool = new StdioMultiTaskTool(agentRegistry, subagentRunner, om, wd, roleManager, coordinator);
        multiTool.setMemberListener(memberMonitor);
        registerTaskTools(tools, taskTool, multiTool, new ResolveModelTool(om, wd), () -> ctx(wd));
        registerCliTool(tools, new ai.kompile.cli.mcp.stdio.StdioSubagentResumeTool(taskTool, om,
                new ai.kompile.cli.main.chat.agent.SubagentResumeService(om)), om, wd);
        registerCliTool(tools, new TaskTranscriptTool(om), om, wd);

        var rmTool = new RoleManagerTool(roleManager, om);
        tools.put(rmTool.id(), new ToolDef(rmTool.id(), rmTool.description(), rmTool.parameterSchema(),
            rmTool.mcpAnnotations(),
            args -> { try { return rmTool.execute(om.valueToTree(args), ctx(wd)); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        var skillTool = new SkillManagerTool(om, wd);
        tools.put(skillTool.id(), new ToolDef(skillTool.id(), skillTool.description(), skillTool.parameterSchema(),
            skillTool.mcpAnnotations(),
            args -> { try { return skillTool.execute(om.valueToTree(args), ctx(wd)); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        // ── Conversation resume ────────────────────────────────────────────
        try {
            var resumeTool = new ResumeTool(true);
            tools.put(resumeTool.id(), new ToolDef(resumeTool.id(), resumeTool.description(), resumeTool.parameterSchema(),
                resumeTool.mcpAnnotations(),
                args -> { try { return resumeTool.execute(om.valueToTree(args), ctx(wd)); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));
        } catch (IOException e) {
            System.err.println("[MCP] Warning: ResumeTool not available: " + e.getMessage());
        }

        // ── Performance harness ───────────────────────────────────────────
        var harnessTool = new StdioHarnessTool(om, sessionTracker);
        tools.put(harnessTool.id(), new ToolDef(harnessTool.id(), harnessTool.description(), harnessTool.parameterSchema(),
            McpToolAnnotations.READ_ONLY,
            args -> { try { return harnessTool.execute(args); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        // ── Agent evaluation suites ───────────────────────────────────────
        var evalTool = new EvalTool();
        tools.put(evalTool.id(), new ToolDef(evalTool.id(), evalTool.description(), evalTool.parameterSchema(),
            evalTool.mcpAnnotations(),
            args -> { try { return evalTool.execute(om.valueToTree(args), ctx(wd)); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        // ── Built-in pure-Java benchmark evaluations (evals/run.sh) ──────
        var builtinEvalTool = new BuiltinEvalTool();
        tools.put(builtinEvalTool.id(), new ToolDef(builtinEvalTool.id(), builtinEvalTool.description(), builtinEvalTool.parameterSchema(),
            builtinEvalTool.mcpAnnotations(),
            args -> { try { return builtinEvalTool.execute(om.valueToTree(args), ctx(wd)); } catch (Exception e) { return ToolResult.error(e.getMessage()); } }));

        // Wire session tracker into subagent runner for post-completion evaluation
        subagentRunner.setSessionTracker(sessionTracker);


        // ── Poll tool (check status of background tool executions) ───────
        {
            ObjectNode pollSchema = om.createObjectNode();
            pollSchema.put("type", "object");
            ObjectNode pollProps = pollSchema.putObject("properties");
            pollProps.putObject("task_id").put("type", "string")
                    .put("description", "Task ID to check (returned from _background calls). Omit to list all active tasks.");
            pollProps.putObject("action").put("type", "string")
                    .put("description", "Action: 'monitor' (held completion wait), 'status' (finished result only), 'list' (all tasks), 'log' (diagnostics)");
            pollProps.putObject("timeout_seconds").put("type", "integer")
                    .put("description", "Monitor hold timeout in seconds (default 300, max 300). A timeout does not cancel the task.");
            pollProps.putObject("lines").put("type", "integer")
                    .put("description", "Number of recent log lines to return (default 30, max 200). Used with action='log'.");

            tools.put("poll", new ToolDef("poll",
                    "Monitor background tool completion or retrieve a finished result. " +
                    "Every background launch installs a one-shot completion notification. " +
                    "Use action=monitor with task_id when a result is needed; running status polling is blocked. " +
                    "For multi_task/quorum_task, monitor returns as each member ends (its result plus who is still running); " +
                    "call it again for the next, the last call returns the combined result. " +
                    "Live transcripts belong in the activity monitor, not inline chat; task_transcript shows " +
                    "what a delegated task's subagents are doing.",
                    pollSchema,
                    McpToolAnnotations.READ_ONLY,
                    args -> {
                        try {
                            return executePoll(args);
                        } catch (Exception e) {
                            return ToolResult.error(e.getMessage());
                        }
                    }));
        }

        // ── Custom tools (filesystem convention) ─────────────────────────
        // Off by default for security. Enable via env var or system property.
        boolean customToolsEnabled = Boolean.parseBoolean(
                System.getProperty("kompile.custom.tools.enabled",
                        System.getenv().getOrDefault("KOMPILE_CUSTOM_TOOLS_ENABLED", "false")));
        if (customToolsEnabled) {
            var customLoader = new CustomToolLoader(wd, om);
            var customDefs = customLoader.loadAll();
            if (!customDefs.isEmpty()) {
                for (var def : customDefs.values()) {
                    var bridge = new CustomToolBridge(def);
                    registerCliTool(tools, bridge, om, wd);
                    if (dynamicToolManager != null) {
                        dynamicToolManager.registerCustomToolId(bridge.id());
                    }
                }
                System.err.println("[MCP] Loaded " + customDefs.size() + " custom tool(s) from filesystem");
            }
        }

        for (var contribution : sharedTools.additionalContributions(tools.keySet())) {
            registerCliTool(tools, contribution.tool(), om, wd);
        }

        // Wrap the final map, including special delegation/custom tools. Invocation still
        // happens only after the transport's existing gateway and enforcer checks.
        tools.replaceAll((name, definition) -> withHooks(definition, () -> ctx(wd)));
        tools.replaceAll((name, definition) -> withTaskLineage(definition, wd));
        OptionalToolAvailability.startupNotice(skippedOptionalTools)
                .ifPresent(notice -> System.err.println("[MCP] " + notice));
        System.err.println("[MCP] buildToolMap total: " + (System.currentTimeMillis() - t0) + "ms (" + tools.size() + " tools)");
        return tools;
    }

    /** Execute the poll meta-tool for checking background tasks and viewing logs. */
    private ToolResult executePoll(Map<String, Object> args) throws Exception {
        String action = args != null ? String.valueOf(args.getOrDefault("action", "status")) : "status";
        String taskId = args != null ? (String) args.get("task_id") : null;

        switch (action) {
            case "log" -> {
                if (asyncExecutor != null && !asyncExecutor.getActiveTasks().isEmpty()) {
                    return ToolResult.error("Live background transcripts belong in the activity monitor. "
                            + "Use poll action=monitor task_id=<id> for completion; do not poll logs. "
                            + "To see what a delegated task's subagents are doing, use task_transcript id=<id>.");
                }
                // Return recent lines from the activity log
                int lines = 30;
                if (args != null && args.get("lines") != null) {
                    lines = Math.min(200, Math.max(1, Integer.parseInt(String.valueOf(args.get("lines")))));
                }
                if (progressLogger == null) {
                    return ToolResult.error("Progress logger not initialized");
                }
                Path logFile = progressLogger.getLogFile();
                if (!Files.exists(logFile)) {
                    return ToolResult.success("poll: log",
                            "No activity log yet. Tools will be logged to: " + logFile);
                }
                List<String> allLines = Files.readAllLines(logFile);
                int start = Math.max(0, allLines.size() - lines);
                StringBuilder sb = new StringBuilder();
                sb.append("Recent MCP activity (last ").append(Math.min(lines, allLines.size()))
                        .append(" of ").append(allLines.size()).append(" entries):\n");
                sb.append("Log file: ").append(logFile).append("\n\n");
                for (int i = start; i < allLines.size(); i++) {
                    sb.append(allLines.get(i)).append("\n");
                }
                return ToolResult.success("poll: log", sb.toString());
            }

            case "list" -> {
                if (asyncExecutor == null) {
                    return ToolResult.error("Async executor not initialized");
                }
                var allTasks = asyncExecutor.getAllTasks();
                if (allTasks.isEmpty()) {
                    return ToolResult.success("poll: list",
                            "No background tasks. Run any tool with `_background: true` to execute it asynchronously.");
                }
                StringBuilder sb = new StringBuilder();
                sb.append("Background tasks (").append(allTasks.size()).append("):\n\n");
                for (var t : allTasks) {
                    sb.append("- **").append(t.taskId()).append("** [").append(t.status()).append("] ")
                            .append(t.toolName()).append(" — ").append(t.resultSummary()).append("\n");
                }
                return ToolResult.success("poll: list", sb.toString());
            }

            default -> {
                // status — check specific task or show active
                if (asyncExecutor == null) {
                    return ToolResult.error("Async executor not initialized");
                }
                if (taskId != null && !taskId.isEmpty()) {
                    var status = asyncExecutor.getStatus(taskId);
                    if (status == null) {
                        return ToolResult.error(
                                "Unknown task ID: " + taskId + ". Use action='list' to see all tasks.");
                    }
                    if ("running".equals(status.status())) {
                        if (!"monitor".equals(action)) {
                            return ToolResult.error("Background task " + taskId + " is monitored. "
                                    + "Do not poll status or transcripts; use poll action=monitor task_id=" + taskId
                                    + " for a held completion wait, or continue other work. To see what its "
                                    + "subagents are doing, use task_transcript id=" + taskId + ".");
                        }
                        long seconds = args.get("timeout_seconds") == null ? 300
                                : Long.parseLong(String.valueOf(args.get("timeout_seconds")));
                        var update = asyncExecutor.awaitCompletionOrMember(taskId, Math.max(1, Math.min(300, seconds)) * 1000);
                        status = update == null ? null : update.status();
                        if (status != null && "running".equals(status.status()) && !update.members().isEmpty()) {
                            return memberProgressResult(taskId, status.toolName(), update);
                        }
                        if (status != null && "running".equals(status.status())) {
                            return ToolResult.success("monitor waiting " + taskId,
                                    "Completion monitor is still active. Continue other work or resume "
                                            + "the held wait with poll action=monitor task_id=" + taskId,
                                    Map.of("taskId", taskId, "status", "waiting"));
                        }
                    }
                    if (status == null) return ToolResult.error("Task expired: " + taskId);
                    if (status.result() != null) {
                        // Task completed — return the full result
                        var tr = status.result();
                        String title = tr.getTitle() != null ? tr.getTitle() : "";
                        // Keep the task's own metadata (e.g. the child's sessionId) so its
                        // subagent can still be found and resumed from this answer.
                        Map<String, Object> metadata = new LinkedHashMap<>();
                        if (tr.getMetadata() != null) metadata.putAll(tr.getMetadata());
                        metadata.put("taskId", taskId);
                        metadata.put("status", status.status());
                        metadata.put("elapsedMs", status.elapsedMs());
                        return new ToolResult(
                                "poll: " + taskId + " [" + status.status() + "]",
                                "Task completed in " + status.elapsedMs() + "ms\n\n" +
                                (title.isEmpty() ? "" : title + "\n") +
                                (tr.getOutput() != null ? tr.getOutput() : ""),
                                metadata, tr.isError());
                    }
                    return new ToolResult(
                            "poll: " + taskId + " [" + status.status() + "]",
                            "Tool: " + status.toolName() + "\nStatus: " + status.status() +
                            "\nElapsed: " + status.elapsedMs() + "ms\n" + status.resultSummary(),
                            Map.of("taskId", taskId, "status", status.status(),
                                    "elapsedMs", status.elapsedMs()), "failed".equalsIgnoreCase(status.status()));
                }

                // No specific task — show all active
                var active = asyncExecutor.getActiveTasks();
                if (active.isEmpty()) {
                    return ToolResult.success("poll: status",
                            "No active background tasks.");
                }
                return ToolResult.error("Background work is already monitored. Use action=list to discover IDs, "
                        + "then poll action=monitor task_id=<id> for a held wait; do not poll status.");
            }
        }
    }

    /**
     * Stop the in-flight shell/build call whose live log the parent chat's user
     * deleted. The command's abort watcher kills its process tree and the call
     * returns its aborted result to the client as usual.
     *
     * @return whether a running call with that log id was found
     */
    boolean stopToolCall(String processId) {
        return stopToolCall(inFlightCalls.values(), processId);
    }

    static boolean stopToolCall(java.util.Collection<InFlightCall> calls, String processId) {
        if (processId == null || processId.isBlank()) return false;
        for (InFlightCall call : calls) {
            McpToolCallLiveLog liveLog = call.liveLog;
            if (liveLog != null && processId.equals(liveLog.processId())) {
                call.stopRequested.set(true);
                System.err.println("[MCP] Parent chat stopped tool call " + processId);
                return true;
            }
        }
        return false;
    }

    private McpToolCallLiveLog newToolCallLiveLog(String toolName, Map<String, Object> args) {
        // Only a chat that started this server follows its calls; a standalone
        // client would push every shell call into unrelated chats' process views.
        if (coordinator == null || nonBlankEnvironment("KOMPILE_PARENT_SESSION_ID") == null) return null;
        try {
            Path directory = transcriptMcpLogDirectory(toolContextSessionId(transcriptId)).resolve("tool-calls");
            Object command = args.get("command");
            Object description = args.get("description");
            // The client's own input, so the chat can match the log to the call it shows.
            return new McpToolCallLiveLog(coordinator, directory,
                    command == null ? "" : command.toString(),
                    toolName + ": " + (description == null || description.toString().isBlank()
                            ? command : description),
                    detectOwningAgent());
        } catch (IOException | RuntimeException unavailable) {
            System.err.println("[MCP] Tool-call live log unavailable: " + unavailable.getMessage());
            return null;
        }
    }

    /**
     * Runs one tool execution with a {@link ModelUsageScope} open on the executing
     * thread, so any in-process model call made during the tool (subagent chat loops,
     * model-backed guards) attributes its provider-reported usage to this invocation.
     * Collected events always land in {@code eventsSink} — success, failure, or
     * cancellation — and the thread's scope stack is always left empty (pool safety).
     */
    static ToolResult executeWithUsageScope(ai.kompile.cli.common.metrics.ToolInvocationContext usageCtx,
                                            List<ModelUsageEvent> eventsSink,
                                            Supplier<ToolResult> execution) {
        ModelUsageScope.open(usageCtx != null ? usageCtx.invocationId() : null);
        try {
            return execution.get();
        } finally {
            eventsSink.addAll(ModelUsageScope.closeAndCollect());
            ModelUsageScope.clearThread();
        }
    }

    private ToolResult executeWithLiveLog(ToolDef td, Map<String, Object> args, McpToolCallLiveLog liveLog) {
        boolean failed = true;
        try {
            ToolResult result = td.executor().apply(args);
            failed = result == null || result.isError();
            return result;
        } finally {
            if (liveLog != null) {
                liveLog.finish(failed);
                retainToolCallLog(liveLog);
            }
        }
    }

    private void retainToolCallLog(McpToolCallLiveLog liveLog) {
        if (!liveLog.isPublished()) return;
        McpToolCallLiveLog evicted = null;
        synchronized (retainedToolCallLogs) {
            retainedToolCallLogs.addLast(liveLog);
            if (retainedToolCallLogs.size() > RETAINED_TOOL_CALL_LOGS) evicted = retainedToolCallLogs.pollFirst();
        }
        if (evicted != null) evicted.discard();
    }

    private Path backgroundTaskOutputFile(String taskId) throws IOException {
        Path directory = progressLogger != null ? progressLogger.getLogFile().getParent()
                : transcriptMcpLogDirectory(toolContextSessionId(transcriptId));
        return directory.resolve(taskId + ".log");
    }

    /** Reuse the existing cross-JVM process monitor to wake a Kompile parent chat. */
    private void publishBackgroundTaskMonitor(AsyncToolExecutor.TaskStatus task) {
        if (coordinator == null) return;
        try {
            Path output = backgroundTaskOutputFile(task.taskId());
            coordinator.publishProcess(task.taskId(), task.toolName(), "Background " + task.toolName(),
                    -1L, "RUNNING", output.toString(), detectOwningAgent(), null, "background-task",
                    java.time.Instant.now(), null, null);
            coordinator.updateProcessMonitor(task.taskId(), true,
                    "Retrieve the final task result with poll action=monitor task_id=" + task.taskId());
        } catch (IOException failure) {
            System.err.println("MCP task monitor publication failed: " + failure.getMessage());
        }
    }

    /** A terminal event, not a progress token tied to an already-returned RPC. */
    private void notifyBackgroundTaskCompletion(AsyncToolExecutor.TaskStatus task) {
        if (coordinator != null) {
            try {
                Path output = backgroundTaskOutputFile(task.taskId());
                Files.createDirectories(output.getParent());
                Files.writeString(output, task.result() == null ? task.resultSummary()
                        : java.util.Objects.toString(task.result().getOutput(), ""), StandardCharsets.UTF_8);
            } catch (IOException failure) {
                System.err.println("MCP task result log failed: " + failure.getMessage());
            } finally {
                // Publish completion only after the final log is available to the activity view.
                coordinator.updateProcessState(task.taskId(), "failed".equals(task.status()) ? "FAILED" : "COMPLETED",
                        java.time.Instant.now(), "failed".equals(task.status()) ? 1 : 0);
            }
        }
        if (outbound == null || om == null) return;
        ObjectNode params = om.createObjectNode();
        params.put("level", "info");
        params.put("logger", "kompile.tasks");
        ObjectNode data = params.putObject("data");
        data.put("event", "task_completed");
        data.put("task_id", task.taskId());
        data.put("tool", task.toolName());
        data.put("status", task.status());
        data.put("elapsed_ms", task.elapsedMs());
        data.put("message", "Background task " + task.taskId() + " finished: " + task.status()
                + ". Retrieve its final result with poll action=monitor task_id=" + task.taskId());
        // Completion is mandatory even when diagnostic logging is filtered.
        sendNotification("notifications/message", params);
    }

    /** Push a subscribed process's terminal state to the connected agent (process_notify). */
    private void notifyProcessCompletion(ProcessNotificationHub.ProcessNotification notice) {
        if (outbound == null || om == null) return;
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
        // Completion is mandatory even when diagnostic logging is filtered.
        sendNotification("notifications/message", params);
    }

    /** Largest member output returned inline by a held batch wait; the rest stays in its output file. */
    static final int MEMBER_OUTPUT_INLINE_CHARS = 4000;

    /**
     * The held-wait answer when batch members end before the batch: each member's own result,
     * and which members are still running, so the parent can act on it now.
     */
    static ToolResult memberProgressResult(String taskId, String tool, AsyncToolExecutor.MonitorUpdate update) {
        List<String> names = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (AsyncToolExecutor.MemberCompletion member : update.members()) {
            names.add(member.member());
            text.append("## ").append(tool).append(" member '").append(member.member()).append("' ")
                    .append(member.success() ? "completed" : "FAILED").append("\n\n");
            String output = member.output();
            if (output.length() > MEMBER_OUTPUT_INLINE_CHARS) {
                text.append(output, 0, MEMBER_OUTPUT_INLINE_CHARS)
                        .append("\n\n[... ").append(output.length() - MEMBER_OUTPUT_INLINE_CHARS)
                        .append(" more chars in the output file]");
            } else {
                text.append(output.isBlank() ? "(no output)" : output);
            }
            text.append("\n\n");
            if (member.outputFile() != null) {
                text.append("Full output: `").append(member.outputFile()).append("`\n\n");
            }
        }
        List<String> running = update.running();
        text.append("---\n");
        text.append(running.isEmpty()
                ? "No other member is running; the combined result is being assembled."
                : "Still running (" + running.size() + "): " + String.join(", ", running) + ".");
        text.append("\nAct on this result now if it unblocks work. Call poll action=monitor task_id=").append(taskId)
                .append(" again for the next member; the last call returns the combined ").append(tool).append(" result.");
        return new ToolResult("monitor " + taskId + ": " + String.join(", ", names) + " finished", text.toString(),
                Map.of("taskId", taskId,
                        "status", "member_finished",
                        "finishedMembers", String.join(",", names),
                        "runningMembers", String.join(",", running)), false);
    }

    /** The monitored row of one batch member: the batch id plus the member's sanitized label. */
    static String backgroundMemberProcessId(String batchTaskId, String member) {
        String id = batchTaskId + "." + member.replaceAll("[^A-Za-z0-9._-]", "_");
        return id.length() <= 160 ? id : id.substring(0, 160);
    }

    /**
     * Gives every member of a backgrounded multi_task/quorum_task its own monitored row, so a
     * Kompile parent chat wakes as each one ends instead of only when the slowest one does.
     * The batch keeps its own row and its own final completion notice with the combined result.
     */
    final class BackgroundMemberMonitor implements DelegationMemberListener {

        @Override
        public void memberStarted(String batchTaskId, String tool, String member) {
            AsyncToolExecutor executor = asyncExecutor;
            if (executor != null) executor.memberStarted(batchTaskId, member);
            if (coordinator == null) return;
            String processId = backgroundMemberProcessId(batchTaskId, member);
            try {
                coordinator.publishProcess(processId, tool, tool + " member '" + member + "' of " + batchTaskId,
                        -1L, "RUNNING", backgroundTaskOutputFile(processId).toString(), detectOwningAgent(), null,
                        "background-task", java.time.Instant.now(), null, null);
            } catch (IOException failure) {
                System.err.println("MCP task member monitor publication failed: " + failure.getMessage());
                return;
            }
            coordinator.updateProcessMonitor(processId, true, "This is one member of " + tool + " " + batchTaskId
                    + "; its full output is the output log. Others may still be running; the combined result "
                    + "arrives with the batch's own completion (poll action=monitor task_id=" + batchTaskId + ").");
        }

        @Override
        public void memberFinished(String batchTaskId, String tool, String member, boolean success, String output) {
            String processId = backgroundMemberProcessId(batchTaskId, member);
            String outputFile = null;
            try {
                Path file = backgroundTaskOutputFile(processId);
                Files.createDirectories(file.getParent());
                Files.writeString(file, output == null ? "" : output, StandardCharsets.UTF_8);
                outputFile = file.toString();
            } catch (IOException failure) {
                System.err.println("MCP task member result log failed: " + failure.getMessage());
            }
            if (coordinator != null) {
                // Publish completion only after the member's log is available to the activity view.
                coordinator.updateProcessState(processId, success ? "COMPLETED" : "FAILED",
                        java.time.Instant.now(), success ? 0 : 1);
            }
            // A parent held in poll action=monitor on the batch wakes now with this member's result.
            AsyncToolExecutor executor = asyncExecutor;
            if (executor != null) executor.memberFinished(batchTaskId, member, success, outputFile, output);
            if (outbound == null || om == null) return;
            ObjectNode params = om.createObjectNode();
            params.put("level", "info");
            params.put("logger", "kompile.tasks");
            ObjectNode data = params.putObject("data");
            data.put("event", "task_member_completed");
            data.put("task_id", batchTaskId);
            data.put("tool", tool);
            data.put("member", member);
            data.put("status", success ? "completed" : "failed");
            if (outputFile != null) data.put("output_file", outputFile);
            data.put("message", tool + " " + batchTaskId + ": '" + member + "' finished ("
                    + (success ? "completed" : "failed") + ")"
                    + (outputFile == null ? "" : "; read its output at " + outputFile)
                    + ". The batch result arrives with poll action=monitor task_id=" + batchTaskId);
            sendNotification("notifications/message", params);
        }

        @Override
        public void memberCancelled(String batchTaskId, String tool, String member) {
            if (coordinator == null) return;
            // The batch's own completion reports the cancellation; its members close quietly.
            String processId = backgroundMemberProcessId(batchTaskId, member);
            coordinator.updateProcessMonitor(processId, false, null);
            coordinator.updateProcessState(processId, "FAILED", java.time.Instant.now(), 1);
        }
    }

    /** Build a standard MCP call result from a ToolResult. */
    ObjectNode buildCallResult(ToolResult tr) {
        ObjectMapper mapper = om != null ? om : JsonUtils.standardMapper();
        return McpToolResultSerializer.toMcpCallResult(mapper, tr);
    }

    /**
     * Build the call result with per-invocation usage at {@code _meta["ai.kompile/usage"]}.
     * Serialization only — never increments totals or creates a new invocation.
     */
    ObjectNode buildCallResult(ToolResult tr,
                               ai.kompile.cli.common.metrics.ToolCallUsage usage) {
        ObjectMapper mapper = om != null ? om : JsonUtils.standardMapper();
        return McpToolResultSerializer.toMcpCallResult(mapper, tr, usage);
    }

    ObjectNode buildCallResult(ToolResult tr,
                               ai.kompile.cli.common.metrics.ToolCallUsage usage,
                               String toolName) {
        ObjectMapper mapper = om != null ? om : JsonUtils.standardMapper();
        return McpToolResultSerializer.toMcpCallResult(mapper, tr, usage, toolName);
    }

    /** Register single and parallel delegation together, including compact discovery guidance. */
    static void registerTaskTools(Map<String, ToolDef> tools, StdioTaskTool taskTool,
                                  StdioMultiTaskTool multiTool) {
        registerTaskTools(tools, taskTool, multiTool, () -> null);
    }

    static void registerTaskTools(Map<String, ToolDef> tools, StdioTaskTool taskTool,
                                  StdioMultiTaskTool multiTool,
                                  java.util.function.Supplier<ToolContext> context) {
        registerTaskTools(tools, taskTool, multiTool, null, context);
    }

    static void registerTaskTools(Map<String, ToolDef> tools, StdioTaskTool taskTool,
                                  StdioMultiTaskTool multiTool,
                                  ResolveModelTool resolveModelTool,
                                  java.util.function.Supplier<ToolContext> context) {
        tools.put(taskTool.id(), new ToolDef(taskTool.id(), taskTool.description(), taskTool.parameterSchema(),
                McpToolAnnotations.DELEGATION,
                args -> { try { return taskTool.execute(args, context.get()); } catch (Exception e) { return ToolResult.error(e.getMessage()); } },
                taskTool.compactHint()));
        tools.put(multiTool.id(), new ToolDef(multiTool.id(), multiTool.description(), multiTool.parameterSchema(),
                McpToolAnnotations.DELEGATION,
                args -> { try { return multiTool.execute(args, context.get()); } catch (Exception e) { return ToolResult.error(e.getMessage()); } },
                multiTool.compactHint()));
        if (resolveModelTool != null) {
            tools.put(resolveModelTool.id(), new ToolDef(resolveModelTool.id(),
                    resolveModelTool.description(), resolveModelTool.parameterSchema(),
                    resolveModelTool.mcpAnnotations(),
                    args -> { try { return resolveModelTool.execute(args); } catch (Exception e) { return ToolResult.error(e.getMessage()); } },
                    resolveModelTool.compactHint()));
        }
    }

    /** Optional extension tool IDs requested in buildToolMap but absent in this runtime. */
    private final Set<String> skippedOptionalTools = new LinkedHashSet<>();

    /** Register extension-owned CliTools that are present in this runtime into the MCP tool map. */
    private void registerSharedTools(Map<String, ToolDef> tools, ToolExtensionLoader sharedTools,
                                     ObjectMapper om, Path wd, String... ids) {
        for (String id : ids) {
            var contribution = sharedTools.contributionIfPresent(id);
            if (contribution.isPresent()) {
                registerCliTool(tools, contribution.get().tool(), om, wd);
            } else {
                skippedOptionalTools.add(id);
            }
        }
    }

    private void registerCliTool(Map<String, ToolDef> tools,
                                  CliTool cliTool,
                                  ObjectMapper om, Path wd) {
        HighMemoryToolCallGuard guard = highMemoryToolCallGuard;
        CliTool executable = guard == null ? cliTool : guard.wrap(cliTool);
        tools.put(executable.id(), new ToolDef(
            executable.id(), executable.description(), executable.parameterSchema(),
            executable.mcpAnnotations(),
            args -> {
                try {
                    return executable.execute(om.valueToTree(args), ctx(wd));
                } catch (Exception e) {
                    return ToolResult.error(e.getMessage());
                }
            },
            executable.compactHint()
        ));
    }

    /**
     * Record each delegation call in the task registry under the id its caller holds, so the
     * subagents it launches are found from that id while they run ({@code task_transcript}).
     */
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
                }, definition.compactHint());
    }

    static ToolDef withHooks(ToolDef definition, java.util.function.Supplier<ToolContext> context) {
        return new ToolDef(definition.name(), definition.description(), definition.schema(),
                definition.annotations(), args -> {
                    try {
                        return ai.kompile.cli.main.chat.hooks.HookExecutor.execute(definition.name(),
                                JsonUtils.standardMapper().valueToTree(args), context.get(),
                                input -> definition.executor().apply(args));
                    } catch (ai.kompile.cli.main.chat.tools.ToolExecutionException e) {
                        return ToolResult.error(e.getMessage());
                    }
                }, definition.compactHint());
    }

    record ToolDef(String name, String description, JsonNode schema,
                   McpToolAnnotations annotations,
                   Function<Map<String,Object>, ToolResult> executor,
                   String compactHint) {
        /** Back-compat constructor for tool defs without a curated compact hint. */
        ToolDef(String name, String description, JsonNode schema,
                McpToolAnnotations annotations,
                Function<Map<String,Object>, ToolResult> executor) {
            this(name, description, schema, annotations, executor, null);
        }
    }

    private static final ThreadLocal<ToolContext> CTX = ThreadLocal.withInitial(() -> null);

    private ToolContext ctx(Path wd) {
        var ctx = CTX.get();
        if (ctx == null || !ctx.getSessionId().equals(toolContextSessionId(transcriptId))
                || !ctx.getWorkingDirectory().equals(wd)) {
            // Session-scoped tools (todowrite/todoread) key their persisted state on
            // this id. Use the real transcript session so per-session task lists
            // follow the parent chat session instead of collapsing every MCP client
            // into one shared bucket.
            String toolSessionId = toolContextSessionId(transcriptId);
            ctx = new ToolContext(
                toolSessionId, null,
                new AllowAllPermissionService(),
                wd, null);
            // Wire output consumer to both stderr and progress logger
            // so tool progress (e.g., "Parsed 100/500 files") is captured in the log
            final var loggerRef = progressLogger;
            // Lines can arrive on a command's reader thread, so the call is captured here.
            final InFlightCall owningCall = CURRENT_CALL.get();
            ctx.setOutputConsumer(line -> {
                System.err.println("[tool] " + line);
                McpToolCallLiveLog liveLog = owningCall != null ? owningCall.liveLog : null;
                if (liveLog != null) liveLog.append(line);
                if (loggerRef != null) {
                    // Use a generic callId — individual tools can override
                    loggerRef.toolProgress("ctx-output", "tool", line);
                }
            });
            if (SubagentDelegationGuard.isSubagent()) ctx.markSupervisedChild();
            CTX.set(ctx);
        }
        ctx.bindJudgeControl(mcpJudgeControl(), true);
        // Bind this call's context so notifications/cancelled can flip its abort signal
        // (ProcessManager's abort watcher then kills the running command tree).
        InFlightCall call = CURRENT_CALL.get();
        if (call != null && call.context == null) {
            // Observe the request flag before publication so cancellation before/during
            // context creation cannot be lost (without giving tools ownership of it).
            ctx.linkAbortCheck(() -> call.cancelled.get() || call.stopRequested.get());
            call.context = ctx;
        }
        return ctx;
    }

    /** No-op permission service that allows everything - stdio mode runs trusted tools. */
    static class AllowAllPermissionService extends PermissionService {
        @Override
        public PermissionService.PermissionResult check(
                AgentConfig agent, String permissionKey, String description) {
            return PermissionService.PermissionResult.ALLOWED;
        }
    }
}
