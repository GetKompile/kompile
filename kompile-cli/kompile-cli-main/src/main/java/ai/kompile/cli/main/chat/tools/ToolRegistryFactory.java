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

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.extensions.tools.ToolExtensionContext;
import ai.kompile.cli.main.extensions.tools.ToolExtensionLoader;
import ai.kompile.cli.common.routing.CompanionModuleDetector;
import ai.kompile.cli.common.routing.KompileService;
import ai.kompile.cli.common.routing.KompileServiceEndpoints;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.DirectSubagentRunner;
import ai.kompile.cli.main.chat.agent.ServerSubagentRunner;
import ai.kompile.cli.main.chat.agent.SubagentRunner;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.chat.tools.grounding.CrawlControlTool;
import ai.kompile.cli.main.chat.tools.grounding.CrawlDiscoveryTool;
import ai.kompile.cli.main.chat.tools.grounding.CrawlDocumentsTool;
import ai.kompile.cli.main.chat.tools.grounding.ModelRuntimeTool;
import ai.kompile.cli.main.chat.tools.grounding.PipelineTool;
import ai.kompile.cli.main.chat.tools.grounding.CrawlResultTool;
import ai.kompile.cli.main.chat.tools.grounding.GraphReasoningQueryTool;
import ai.kompile.cli.main.chat.tui.SidePanelManager;
import ai.kompile.cli.main.graph.GraphServiceRouting;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphAssertTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphClaimTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphExplainTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphFusedTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphMebnTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphQueryTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphRetractTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphSubscribeTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphSynthesizeTool;
import ai.kompile.cli.main.chat.tools.grounding.AskGraphVerifyTool;
import ai.kompile.cli.main.chat.tools.grounding.CrawlSourceTool;
import ai.kompile.cli.main.chat.tools.grounding.GraphExportTool;
import ai.kompile.cli.main.chat.tools.grounding.GraphImportTool;
import ai.kompile.cli.main.chat.tools.grounding.GraphReasonTool;
import ai.kompile.cli.main.chat.tools.grounding.VlmModelDefinitionTool;

/**
 * Factory for creating a fully-wired ToolRegistry with all built-in tools.
 */
public class ToolRegistryFactory {

    /**
     * Create a ToolRegistry for server mode (kompile-app backend).
     */
    public static ToolRegistry create(ObjectMapper objectMapper, String baseUrl,
                                       AgentRegistry agentRegistry,
                                       PermissionService permissionService,
                                       TerminalRenderer renderer,
                                       BackgroundProcessManager processManager) {
        return create(objectMapper, baseUrl, agentRegistry, permissionService,
                renderer, processManager, null, null);
    }

    /**
     * Create a ToolRegistry with all built-in tools registered.
     * In local mode (chatConfig != null, baseUrl empty), uses DirectSubagentRunner
     * for subagent execution. In server mode, uses ServerSubagentRunner.
     *
     * @param objectMapper    Jackson ObjectMapper for JSON
     * @param baseUrl         kompile-app base URL for subagent communication
     * @param agentRegistry   agent registry for subagent lookup
     * @param permissionService permission service for tool access control
     * @param renderer        terminal renderer for output formatting
     * @param processManager  background process manager for process tracking
     * @param chatConfig      LLM config for direct mode (null for server mode)
     * @param roleManager     role manager for role-based agent configuration (null to skip role tool)
     * @return fully populated ToolRegistry
     */
    public static ToolRegistry create(ObjectMapper objectMapper, String baseUrl,
                                       AgentRegistry agentRegistry,
                                       PermissionService permissionService,
                                       TerminalRenderer renderer,
                                       BackgroundProcessManager processManager,
                                       ChatConfig chatConfig,
                                       RoleManager roleManager) {
        return create(objectMapper, baseUrl, agentRegistry, permissionService, renderer,
                processManager, chatConfig, roleManager, null);
    }

    /**
     * Create a registry with an optional crawl-manager routing override.
     *
     * <p>The override is intentionally independent from {@code baseUrl}: an offline
     * direct LLM worker has no chat-server URL, but still needs to address a local
     * crawl/index service.</p>
     */
    public static ToolRegistry create(ObjectMapper objectMapper, String baseUrl,
                                       AgentRegistry agentRegistry,
                                       PermissionService permissionService,
                                       TerminalRenderer renderer,
                                       BackgroundProcessManager processManager,
                                       ChatConfig chatConfig,
                                       RoleManager roleManager,
                                       String crawlBaseUrlOverride) {
        return create(objectMapper, baseUrl, agentRegistry, permissionService, renderer,
                processManager, chatConfig, roleManager, crawlBaseUrlOverride, null, null);
    }

    /**
     * Create a fully wired registry for a live chat/exec session.
     *
     * <p>The caller owns {@code coordinationManager} and must shut it down with the
     * surrounding session. Keeping ownership outside the registry prevents hidden
     * heartbeat threads in tests and short-lived utility callers.</p>
     */
    public static ToolRegistry create(ObjectMapper objectMapper, String baseUrl,
                                       AgentRegistry agentRegistry,
                                       PermissionService permissionService,
                                       TerminalRenderer renderer,
                                       BackgroundProcessManager processManager,
                                       ChatConfig chatConfig,
                                       RoleManager roleManager,
                                       String crawlBaseUrlOverride,
                                       Path workingDirectory,
                                       CoordinationStateManager coordinationManager) {
        ToolRegistry registry = new ToolRegistry(objectMapper);
        HighMemoryToolCallGuard highMemoryGuard = coordinationManager == null
                ? null : new HighMemoryToolCallGuard(coordinationManager);
        Path resolvedWorkingDirectory = workingDirectory == null
                ? Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
                : workingDirectory.toAbsolutePath().normalize();
        GraphServiceRouting.Resolution graphResolution = GraphServiceRouting.resolve(null);
        String graphBaseUrl = resolveGraphBaseUrl(baseUrl, graphResolution);
        String crawlRoutingUrl = crawlBaseUrlOverride == null || crawlBaseUrlOverride.isBlank()
                ? baseUrl : crawlBaseUrlOverride;
        CompanionModuleDetector.Status companionStatus = CompanionModuleDetector.detect();
        boolean localRuntimePresent = InstalledCliExtensions.isLocalRuntimePresent();
        String crawlBaseUrl = crawlRoutingUrl == null || crawlRoutingUrl.isBlank()
                ? CompanionModuleDetector.resolveCrawlManagerForCli(baseUrl, localRuntimePresent, companionStatus)
                : KompileServiceEndpoints.resolve(KompileService.CRAWL, crawlRoutingUrl).baseUrl();
        String contextualIntelligenceUrl = CompanionModuleDetector.resolveContextualIntelligenceForCli(
                baseUrl, localRuntimePresent, companionStatus);

        ToolExtensionLoader sharedTools = ToolExtensionLoader.builtins(new ToolExtensionContext(
                objectMapper, baseUrl, graphBaseUrl, crawlBaseUrl, contextualIntelligenceUrl,
                resolvedWorkingDirectory, ToolExtensionContext.Surface.CHAT));

        // File I/O tools
        registry.register(new ReadTool());
        registry.register(new ReadBatchTool());
        registry.register(new FileContextTool());
        registry.register(new FileNoteTool());
        registry.register(new WriteTool(coordinationManager));
        registry.register(new EditTool(coordinationManager));
        registry.register(new EditBatchTool(coordinationManager));
        registry.register(new PatchTool(coordinationManager));
        registry.register(new EditPatchTool(coordinationManager));
        registry.register(new DraftTool(coordinationManager));
        registry.register(new DraftBatchTool(coordinationManager));

        // Search tools
        registry.register(new GrepTool());
        registry.register(new GrepBatchTool());
        registry.register(new GlobTool());
        registry.register(new ListTool());
        registry.register(new ExploreTool());

        // Language-server code intelligence
        registerShared(registry, highMemoryGuard, sharedTools, "code_search", "code_graph", "local_code_index");
        registry.register(new LspTool(coordinationManager));

        // Execution tools
        registerGuarded(registry, highMemoryGuard, new BashTool());
        // Registered script components: script_manager authors them, script runs them —
        // the sanctioned path the script enforcer points one-off interpreter work at.
        registry.register(new ScriptManagerTool());
        registry.register(new ScriptTool());
        // build runs whitelisted build-tool commands and records provenance; build_provenance
        // browses/records the ledger — the sanctioned path the build enforcer points builds at.
        registry.register(new BuildTool());
        registry.register(new BuildProvenanceTool());

        // Network tools
        registry.register(new WebFetchTool());
        registry.register(new WebSearchTool());
        registry.register(new BrowserTool());
        registry.register(new ComputerTool());
        registry.register(new PhoneTool());
        registry.register(new ChannelTool(baseUrl, objectMapper));
        registry.register(new IntegrationsTool(baseUrl));

        // Workflow and TUI tools
        registry.register(new TodoWriteTool());
        registry.register(new TodoApplyBatchTool());
        registry.register(new TodoReadTool());
        registry.register(new ProgressTool());
        registry.register(new QuestionTool());
        registry.register(new SidePanelTool(new SidePanelManager()));
        registry.register(new ActivateToolsTool(registry.getDynamicToolManager()));
        registry.register(new ConfigArchiveTool());
        registry.register(new ProjectConfigTool());
        registry.register(new EnforcerConfigTool());
        registry.register(new PolicyEnforceTool(objectMapper));
        registry.register(new JudgeControlTool());
        registry.register(new HooksTool());
        registry.register(new PeerTool(coordinationManager));
        registry.register(new KourierTool(coordinationManager));
        registry.register(new HarnessManagerTool(coordinationManager));
        registry.register(new OnboardingTool(coordinationManager));
        registry.register(new SourcesTool());
        registry.register(new TestMilestoneTool());
        registry.register(new IncidentTool());

        // Process management tools
        if (processManager != null) {
            ProcessNotificationHub notifyHub = new ProcessNotificationHub(processManager, coordinationManager);
            registerGuarded(registry, highMemoryGuard,
                    new ProcessManagementTool(processManager, coordinationManager, notifyHub));
            registry.register(new ProcessLogTool(processManager, coordinationManager));
            registry.register(new ProcessNotifyTool(notifyHub));
        }
        if (coordinationManager != null) {
            registry.register(new EditCoordinatorTool(coordinationManager));
            registry.register(new SessionListTool(coordinationManager));
        }
        registry.register(new ServerModeTool());

        // Knowledge & memory tools
        registry.register(new TranscriptSearchTool());
        registry.register(new ConversationImportTool());
        registerShared(registry, highMemoryGuard, sharedTools, "knowledge_search", "knowledge_status");
        if (registry.get("knowledge_status") == null) {
            registry.register(new FallbackKnowledgeStatusTool(baseUrl));
        }
        registry.register(new DiffIndexTool(baseUrl, objectMapper));
        registry.register(new CostTool(objectMapper));
        registry.register(new ProviderAccountsTool(objectMapper));
        registry.register(new ModelLibraryTool(objectMapper));
        registry.register(highMemoryGuard == null
                ? new ModelWorkflowTool(objectMapper)
                : highMemoryGuard.wrap(new ModelWorkflowTool(objectMapper)));
        registry.register(new ToolCallCatalogTool());
        // Crawls and graphs are read from where the crawl and knowledge-graph tools read them.
        registry.register(new InsightsTool(crawlBaseUrl, baseUrl));
        registerShared(registry, highMemoryGuard, sharedTools,
                "rag_search", "graph_search", "graph_aggregate", "graph_forecast", "graph_centrality",
                "knowledge_graph", "ask_graph_query", "ask_graph_verify", "ask_graph_assert", "ask_graph_retract",
                "ask_graph_mebn", "ask_graph_explain", "ask_graph_explain_fused", "ask_graph_synthesize",
                "ask_graph_subscribe", "graph_reason", "graph_import", "graph_export", "crawl_source",
                "crawl_documents", "crawl_discover", "model_runtime", "vlm_model_definition", "pipeline",
                "crawl_control", "crawl_result");
        // Selected only at freeze when the installed manifest opts into native content authority.
        // Ordinary/legacy registries retain their original instances, routes and resource guards.
        if (registry.hasProductConstructionGuards()) {
            registerContentGuarded(registry, highMemoryGuard, new PipelineTool(objectMapper));
            registerContentGuarded(registry, highMemoryGuard, new ModelRuntimeTool(objectMapper));
            registry.registerProductContentDelegate(new CrawlDiscoveryTool((String) null, objectMapper));
            registerContentGuarded(registry, highMemoryGuard, new CrawlDocumentsTool((String) null, objectMapper));
            registerContentGuarded(registry, highMemoryGuard, new CrawlControlTool((String) null, objectMapper));
            registerContentGuarded(registry, highMemoryGuard, new CrawlResultTool((String) null, objectMapper));
            registry.registerProductContentDelegate(new KnowledgeGraphTool(null, objectMapper));
            registerProductContentReaders(registry, objectMapper);
        }
        registerShared(registry, highMemoryGuard, sharedTools,
                "subprocess_watchdog", "process_mining", "ask_graph_claim", "graph_reasoning_query",
                "graph_bayes", "graph_embeddings", "graph_psl", "graph_simulate", "graph_extraction");
        registry.register(new MemoryTool());
        registry.register(new GcTool(objectMapper));
        registry.register(new BlobStoreTool(objectMapper));

        // Provider-neutral lifecycle tools that do not own background workers.
        registry.register(new SkillManagerTool(objectMapper, resolvedWorkingDirectory));
        registry.register(new SpinTool(objectMapper, resolvedWorkingDirectory));
        try {
            registry.register(new ResumeTool(true));
        } catch (IOException e) {
            System.err.println("[Tools] Resume tool unavailable: " + e.getMessage());
        }

        // Delegation tools (subagent spawning)
        // Use DirectSubagentRunner in local mode, ServerSubagentRunner for server mode
        SubagentRunner subagentRunner;
        boolean isLocalMode = chatConfig != null && (baseUrl == null || baseUrl.isEmpty());
        if (isLocalMode) {
            subagentRunner = new DirectSubagentRunner(
                    chatConfig, objectMapper, registry, permissionService, renderer);
        } else {
            subagentRunner = new ServerSubagentRunner(
                    baseUrl, registry, permissionService, objectMapper, renderer);
        }
        registry.register(new TaskTool(agentRegistry, subagentRunner, roleManager));
        var resumeService = new ai.kompile.cli.main.chat.agent.SubagentResumeService(objectMapper);
        var cliResumeRunner = new ai.kompile.cli.mcp.stdio.DirectSubagentRunnerStdio(resolvedWorkingDirectory, roleManager);
        cliResumeRunner.setProcessTracking(processManager, coordinationManager);
        var cliResume = new ai.kompile.cli.mcp.stdio.StdioSubagentResumeTool(
                new ai.kompile.cli.mcp.stdio.StdioTaskTool(agentRegistry, cliResumeRunner, objectMapper, roleManager, resolvedWorkingDirectory),
                objectMapper, resumeService);
        var nativeResume = SubagentResumeTool.chatExecutor(agentRegistry, subagentRunner, roleManager);
        registry.register(new SubagentResumeTool(objectMapper, resumeService, (metadata, params, context) -> {
            String target = params.path("agent").asText("");
            if (isLocalMode && (target.isEmpty() || "kompile".equalsIgnoreCase(target) || "general".equalsIgnoreCase(target))) {
                var nativeParams = params.deepCopy();
                ((com.fasterxml.jackson.databind.node.ObjectNode) nativeParams).remove("agent");
                if (!target.isEmpty() && !nativeParams.hasNonNull("agent_type") && !nativeParams.hasNonNull("role")) {
                    ((com.fasterxml.jackson.databind.node.ObjectNode) nativeParams).put("agent_type", "general");
                }
                return nativeResume.resume(metadata, nativeParams, context);
            }
            SubagentResumeTool.checkCliPermissionCeiling(context);
            var cliParams = params.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) cliParams).put("background", false);
            return cliResume.execute(cliParams, context);
        }));
        registry.register(new TaskTranscriptTool(objectMapper));
        registry.register(new ai.kompile.cli.mcp.stdio.ResolveModelTool(objectMapper, resolvedWorkingDirectory,
                () -> chatConfig != null ? chatConfig : ChatConfig.loadOrFromEnv(resolvedWorkingDirectory)));
        registry.setSubagentRunner(subagentRunner);

        // Evaluation tools
        registerGuarded(registry, highMemoryGuard, new EvalTool());
        registerGuarded(registry, highMemoryGuard, new BuiltinEvalTool());

        // Role management tool (exposed as MCP tool for subagent coordination)
        if (roleManager != null) {
            registry.register(new RoleManagerTool(roleManager, objectMapper));
        }

        for (var contribution : sharedTools.additionalContributions(registry.ids())) {
            if (contribution.chatHighMemoryGuard()) registerGuarded(registry, highMemoryGuard, contribution.tool());
            else registry.register(contribution.tool());
        }
        return registry;
    }

    /** Explicit null URLs select only the native local backends, never inherited app/graph routes. */
    static void registerProductContentReaders(ToolRegistry registry, ObjectMapper mapper) {
        registry.registerProductContentDelegate(new KnowledgeStatusCliTool(null, mapper));
        registry.registerProductContentDelegate(new KnowledgeSearchCliTool(null, mapper));
        registry.registerProductContentDelegate(new RagSearchTool(null, mapper));
        registry.registerProductContentDelegate(new GraphRagSearchTool(null, mapper));
        registry.registerProductContentDelegate(new GraphReasoningQueryTool((String) null, mapper));
    }

    private static void registerShared(ToolRegistry registry, HighMemoryToolCallGuard guard,
                                       ToolExtensionLoader sharedTools, String... ids) {
        for (String id : ids) {
            var contribution = sharedTools.contributionIfPresent(id);
            if (contribution.isEmpty()) continue;
            if (contribution.get().chatHighMemoryGuard()) registerGuarded(registry, guard, contribution.get().tool());
            else registry.register(contribution.get().tool());
        }
    }

    private static void registerGuarded(ToolRegistry registry,
                                        HighMemoryToolCallGuard guard,
                                        CliTool tool) {
        registry.register(guard == null ? tool : guard.wrap(tool));
    }

    private static void registerContentGuarded(ToolRegistry registry,
                                               HighMemoryToolCallGuard guard,
                                               CliTool tool) {
        registry.registerProductContentDelegate(guard == null ? tool : guard.wrap(tool));
    }

    /**
     * Standard local chat owns a project-local graph archive. Default and discovered managed
     * routes are intentionally ignored in that mode because registrations can outlive their
     * process. A deliberate property, environment, or explicit route still overrides local.
     */
    static String resolveGraphBaseUrl(
            String appBaseUrl, GraphServiceRouting.Resolution graphResolution) {
        boolean localChat = appBaseUrl == null || appBaseUrl.isBlank();
        boolean explicitlyConfigured = switch (graphResolution.source()) {
            case EXPLICIT, SYSTEM_PROPERTY, ENVIRONMENT -> true;
            case MANAGED_INSTANCE, DEFAULT -> false;
        };
        if (localChat && !explicitlyConfigured) {
            return null;
        }
        return graphResolution.baseUrl();
    }
}
