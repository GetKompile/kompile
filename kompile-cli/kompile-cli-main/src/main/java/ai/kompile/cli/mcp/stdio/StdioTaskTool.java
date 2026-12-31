package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentLaunchDefaults;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.SubagentBudget;
import ai.kompile.cli.main.chat.agent.SubagentToolPreload;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.SubagentRoutes;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.workflow.WorkflowLaunch;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.cli.main.chat.workflow.WorkflowTeam;
import ai.kompile.cli.main.chat.workflow.WorkflowTeamEnforcement;
import ai.kompile.cli.main.chat.workflow.WorkflowTeamSnapshot;
import ai.kompile.cli.main.chat.workflow.WorkflowTeamStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

public class StdioTaskTool {

    static final String DEFAULT_AGENT = "codex";
    // MCP can delegate to Kompile itself as well as explicitly selected vendor CLIs.
    // Do not add these native identities to AgentLaunchDefaults' CLI allowlist.
    static final List<String> SUPPORTED_AGENTS = Stream.concat(
            AgentLaunchDefaults.SUPPORTED_AGENTS.stream(), Stream.of("kompile", "general")).toList();

    private final AgentRegistry agentRegistry;
    private final DirectSubagentRunnerStdio subagentRunner;
    private final ObjectMapper objectMapper;
    private final RoleManager roleManager;
    private final Path workDir;

    public StdioTaskTool(AgentRegistry agentRegistry,
                         DirectSubagentRunnerStdio subagentRunner,
                         ObjectMapper objectMapper,
                         RoleManager roleManager) {
        this(agentRegistry, subagentRunner, objectMapper, roleManager, null);
    }

    public StdioTaskTool(AgentRegistry agentRegistry,
                         DirectSubagentRunnerStdio subagentRunner,
                         ObjectMapper objectMapper,
                         RoleManager roleManager,
                         Path workDir) {
        this.agentRegistry = agentRegistry;
        this.subagentRunner = subagentRunner;
        this.objectMapper = objectMapper;
        this.roleManager = roleManager;
        this.workDir = workDir;
    }

    /**
     * Constructor with optional coordination state manager for multi-agent
     * edit tracking and conflict detection.
     */
    public StdioTaskTool(AgentRegistry agentRegistry,
                         DirectSubagentRunnerStdio subagentRunner,
                         ObjectMapper objectMapper,
                         RoleManager roleManager,
                         Object coordinationStateManager) {
        this(agentRegistry, subagentRunner, objectMapper, roleManager);
        // coordinationStateManager stored for future use
    }

    public String id() { return "task"; }

    public String description() {
        return "Delegate one task; use multi_task for 2+ independent subtasks in one parallel batch. " +
            "Background by default; set background=false to wait for the result. Completion is monitored automatically; if needed, use poll action=monitor, never status polling. " +
            "Do not call task repeatedly and wait for each result when the work can run concurrently. " +
            "Use sequential task calls only when later work needs an earlier result, or shared files/resources require serialization.\n\n" +
            "Use agent=kompile (general is a native alias) to run Kompile's own agent on the project's configured " +
            "chat provider and stored credentials, with its own context and tools. Pass model and thinking as request-scoped overrides. " +
            "This is Kompile-managed dispatch, not the vendor Agent tool. Anthropic switches use authentication_method=oauth by default; " +
            "authentication_method: " + ChatConfig.ANTHROPIC_AUTH_ROUTES + ". The dispatch line names the login used. " +
            "The delegating session's provider and login are inherited. A rejected or exhausted login fails over to the /subagent-config fallback routes, else the route's other logins, each switch reported. Example: {\"agent\":\"kompile\",\"model\":\"gpt-6.1-sol\",\"thinking\":\"xhigh\"}. " +
            "The model id auto-routes the provider: claude-* runs on anthropic, gpt-* on openai/codex, glm-* on zai, etc. " +
            "When several configured providers host that family and none is its owner (aggregators like openrouter), " +
            "the dispatch errors naming candidates — pass provider=<id> to pick one, or call resolve_model " +
            "(action=families or models) to see routes and live catalogs first.\n\n" +
            "External CLI agents: codex (default), claude, opencode, gemini, qwen, pi; selecting one uses that CLI's authentication, not Kompile chat credentials. Roles customize the prompt and " +
            "model defaults without disabling tools, edits, execution, or delegation.\n" +
            "In a workflow team, pass purpose (or a team role) and no agent or model: the team picks the " +
            "participant, whose CLI agent, model, and thinking the task runs on.\n" +
            "Returns a concise summary. Full output is written to a file under .kompile/task-results/ " +
            "which can be read with the `read` tool if more detail is needed.\n" +
            "The subagent runs once and returns — it cannot send follow-up messages.";
    }

    /** Keep parallel-tool discovery visible in compact MCP tools/list responses. */
    public String compactHint() {
        return "Delegate task: agent=kompile; provider/model/authentication_method. Anthropic oauth=Claude login. resolve_model. 2+: multi_task parallel batch. Background by default; background=false waits.";
    }

    public JsonNode parameterSchema() {
        var schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        var props = schema.putObject("properties");
        var desc = props.putObject("description");
        desc.put("type", "string");
        desc.put("description", "A short (3-5 word) description of the task");
        var prompt = props.putObject("prompt");
        prompt.put("type", "string");
        prompt.put("description", "Detailed task description for the subagent. Include all necessary context.");
        var agent = props.putObject("agent");
        agent.put("type", "string");
        agent.put("default", DEFAULT_AGENT);
        agent.put("description", "kompile (alias general): Kompile's configured chat provider/auth, not a vendor CLI. codex (default), claude, opencode, gemini, qwen, pi: external CLI/auth.");
        ArrayNode enumValues = agent.putArray("enum");
        SUPPORTED_AGENTS.forEach(enumValues::add);
        var model = props.putObject("model");
        model.put("type", "string");
        model.put("description", "Optional model override. Precedence: explicit value, selected role default, project default, user default, provider native default. For agent=kompile the id auto-routes the provider (claude-* to anthropic, glm-* to zai, ...); an ambiguous multi-host family errors listing candidates.");
        props.putObject("authentication_method").put("type", "string").put("description",
                "Auth route, not a secret: " + ChatConfig.ANTHROPIC_AUTH_ROUTES + ". Omitted, the child uses its /subagent-config route; it never borrows the delegating session's login. A rejected or exhausted login fails over only to the /subagent-config fallback routes.")
                .putArray("enum").add("oauth").add("native").add("api-key");
        props.putObject("credential").put("type", "string").put("description", SubagentRoutes.CREDENTIAL_PARAM);
        var provider = props.putObject("provider");
        provider.put("type", "string");
        provider.put("description", "Optional Kompile chat provider override for agent=kompile/general (e.g. anthropic, openai, zai). Selects the provider's own auth route. Anthropic defaults to Claude Code login; authentication_method=api-key explicitly selects its HTTP API. Use resolve_model to get exact provider/model/auth arguments.");
        var thinking = props.putObject("thinking");
        thinking.put("type", "string");
        thinking.put("description", "Optional thinking/effort override. When omitted, exact-model/default thinking from the selected role is tried before project/user defaults. Native mapping: Codex reasoning effort, Claude effort, OpenCode variant.");
        var role = props.putObject("role");
        role.put("type", "string");
        role.put("description", "Optional role to assign to the subagent. When omitted, the agent's persisted role assignment is used. Roles may define prompt, model, and thinking defaults; all tools remain enabled.");
        var purpose = props.putObject("purpose");
        purpose.put("type", "string");
        purpose.put("description", "Workflow teams only: the routing purpose (e.g. implement, review). The team picks the participant, whose CLI agent, model, and thinking the task runs on.");
        props.putObject("background").put("type", "boolean").put("default", true).put("description",
                "Background by default so the parent continues immediately. Set false to wait for the result. "
                        + "Automatic completion notification; use poll action=monitor for a held wait, not status polling. Default: true.");
        props.putObject("token_budget").put("type", "integer").put("minimum", 0).put("description",
                "E1: cumulative billed-equivalent token ceiling for this session (input + cache-write + output + 0.1x cache-read; budget_components=RAW sums raw counters). Can only LOWER the harness limit (never raise or disable it); omit or 0 = harness limit. At 100% the session stops after posting its progress report.");
        props.putObject("cost_budget_usd").put("type", "number").put("minimum", 0).put("description",
                "Dollar ceiling on priced spend for this session (priced requests only; the price catalog decides what is priced). Can only LOWER the harness cost limit (never raise or disable it); omit or 0 = harness limit. Projected stop: the session checkpoints before the next request would cross it.");
        props.putObject("context_ceiling_tok").put("type", "integer").put("minimum", 0).put("description",
                "E1: max request-context size before a forced checkpoint. Can only LOWER the harness limit; omit or 0 = harness limit.");
        var budgetComponents = props.putObject("budget_components");
        budgetComponents.put("type", "string");
        budgetComponents.putArray("enum").add("BILLED_EQUIVALENT").add("RAW");
        budgetComponents.put("description", "Usage accounting for the budget: BILLED_EQUIVALENT (default, cache reads at 0.1x) or RAW.");
        props.putObject("fresh_session").put("type", "boolean").put("default", false).put("description",
                "E3 override: force a fresh dispatch even when the worker pool advises resuming this task's prior lean session.");
        var preload = props.putObject("preload_tools");
        preload.put("type", "array");
        preload.putObject("items").put("type", "string");
        preload.put("description", SubagentToolPreload.ARGUMENT_DESCRIPTION);
        props.putObject("task_type").put("type", "string").put("description",
                "Optional eval category / task type (coding, reasoning, grounding, long-context, memory, computer-use, structured-data, multilingual, throughput, general). "
                        + "When supplied without an explicit model+provider (or with model='auto'), PeerTaskScheduler automatically selects the best peer and model across local + paired peers given live resource availability.");
        props.putObject("local_only").put("type", "boolean").put("default", false).put("description",
                "When using peer-scheduled task_type / model='auto', restrict candidates to locally hosted models on local or paired peers.");
        props.putObject("min_free_vram_mb").put("type", "integer").put("minimum", 0).put("description",
                "When using peer-scheduled task_type / model='auto', minimum free GPU VRAM (MB) required on the selected peer.");
        props.putObject("peer").put("type", "string").put("description",
                "Optional paired TLS peer name on which to execute this subagent (e.g. 'macbook'). "
                        + "Runs the subagent on that peer using its configured providers/subscriptions, streams output live over mTLS, and copies the transcript locally.");
        props.putObject("project_dir").put("type", "string").put("description",
                "Optional absolute project/working directory on the target peer when peer= is set (e.g. '/home/user/repo'). Must be an existing directory on the peer.");
        schema.putArray("required").add("description").add("prompt");
        return schema;
    }

    public ToolResult execute(Map<String, Object> arguments) {
        return execute(arguments, null);
    }

    public ToolResult execute(Map<String, Object> arguments, ToolContext context) {
        return execute(arguments, context, null);
    }

    boolean hasWorkflow() { return workflowEnforcement(workDir, roleManager) != null; }

    ToolResult resumeNative(String sessionId, Map<String, Object> arguments, ToolContext context) {
        return execute(arguments, context, sessionId);
    }

    private ToolResult execute(Map<String, Object> arguments, ToolContext context, String resumeSessionId) {
        if (context != null && context.isAborted()) return ToolResult.error("Task cancelled");
        String desc = (String) arguments.getOrDefault("description", "");
        String prompt = (String) arguments.getOrDefault("prompt", "");
        Object explicitAgent = arguments.get("agent");
        String requestedAgent = String.valueOf(explicitAgent != null ? explicitAgent : DEFAULT_AGENT)
                .toLowerCase(Locale.ROOT);
        String model = (String) arguments.get("model");
        String thinking = (String) arguments.get("thinking");
        String provider = (String) arguments.get("provider");
        String authenticationMethod = (String) arguments.get("authentication_method");
        String credential = (String) arguments.get("credential");
        String roleName = (String) arguments.get("role"); // optional
        String taskType = arguments.get("task_type") instanceof String s ? s.trim() : null;
        String targetPeer = arguments.get("peer") instanceof String s && !s.isBlank() ? s.trim() : null;
        String remoteProjectDir = firstNonBlankString(arguments.get("project_dir"),
                arguments.get("projectDir"), arguments.get("working_directory"));
        boolean localOnly = Boolean.TRUE.equals(arguments.get("local_only"));
        Long minFreeVramMb = longArgument(arguments, "min_free_vram_mb");
        Long tokenBudget = longArgument(arguments, "token_budget");
        Double costBudgetUsd = SubagentBudget.parseCostBudgetUsd(arguments.get("cost_budget_usd"));
        Long contextCeilingTok = longArgument(arguments, "context_ceiling_tok");
        String budgetComponents = (String) arguments.get("budget_components");
        boolean freshSession = Boolean.TRUE.equals(arguments.get("fresh_session"));
        List<String> preloadTools = SubagentToolPreload.fromArgument(arguments.get("preload_tools"));

        if (prompt == null || prompt.isEmpty()) {
            return ToolResult.error("prompt is required");
        }
        try {
            SubagentBudget.parseComponents(budgetComponents);
        } catch (IllegalArgumentException invalid) {
            return ToolResult.error(invalid.getMessage());
        }

        // E3/E4 pre-dispatch gates: worker-pool resume advice and the per-scope review cap.
        DispatchGate.Decision gate = DispatchGate.check(workDir != null ? workDir : Path.of(""),
                new DispatchGate.Dispatch(desc, roleName,
                        (String) arguments.get("purpose"), freshSession, prompt));
        if (!gate.allowed()) return ToolResult.error(gate.denyMessage());
        if (gate.promptGuidance() != null) prompt = gate.promptGuidance() + "\n\n" + prompt;

        // ── Workflow team enforcement (harness-owned identity) ─────────────
        WorkflowTeamEnforcement workflow;
        try {
            workflow = workflowEnforcement(workDir, roleManager);
        } catch (IllegalStateException e) {
            return ToolResult.error(e.getMessage());
        }
        String participant = null;
        if (workflow != null) {
            if ((provider != null && !provider.isBlank()) || (authenticationMethod != null && !authenticationMethod.isBlank())) {
                return ToolResult.error("The workflow owns provider and authentication_method; change its participant binding instead.");
            }
            WorkflowTeamEnforcement.ToolDecision toolDecision =
                    workflow.evaluateToolUse("task");
            if (!toolDecision.allowed()) {
                return ToolResult.error(toolDecision.reason());
            }
            String purpose = (String) arguments.get("purpose");
            WorkflowTeamEnforcement.DelegationDecision decision =
                    workflow.evaluateDelegation(purpose, roleName);
            if (decision instanceof WorkflowTeamEnforcement.DelegationDecision.Denied denied) {
                return ToolResult.error(denied.reason());
            }
            // The team owns the destination: the resolved participant's role, CLI
            // agent, model, and thinking are what the child runs.
            ParticipantLaunch launch;
            try {
                launch = participantLaunch(workflow.team(),
                        (WorkflowTeamEnforcement.DelegationDecision.Allowed) decision,
                        explicitAgent != null ? requestedAgent : null, model, thinking);
            } catch (IllegalArgumentException e) {
                return ToolResult.error(e.getMessage());
            }
            participant = launch.participant();
            requestedAgent = launch.agent();
            roleName = launch.role();
            model = launch.model();
            thinking = launch.thinking();
        }

        if (!isSupportedAgent(requestedAgent)) {
            return ToolResult.error("Agent '" + requestedAgent
                + "' is not available. Available agents: " + String.join(", ", SUPPORTED_AGENTS) + ".");
        }

        // ── Direct peer-hosted subagent execution (explicit peer= or <peer>/subagent/<agent>) ──
        if (targetPeer == null) {
            var peerSpec = ("kompile-peer".equalsIgnoreCase(provider)
                    || ai.kompile.cli.main.sync.PeerModelClient.isPeerScopedProvider(provider))
                    ? ai.kompile.cli.main.sync.PeerModelClient.parseProviderSpec(provider, null, model, authenticationMethod)
                    : null;
            if (peerSpec != null && peerSpec.kind() == ai.kompile.cli.main.sync.PeerModelClient.Kind.SUBAGENT) {
                targetPeer = peerSpec.peerName();
                if (peerSpec.subagentAgent() != null && !peerSpec.subagentAgent().isBlank()) {
                    requestedAgent = peerSpec.subagentAgent().toLowerCase(Locale.ROOT);
                }
                model = (peerSpec.modelId() != null && !peerSpec.modelId().equals(peerSpec.subagentAgent()))
                        ? peerSpec.modelId() : null;
                provider = null;
                authenticationMethod = null;
            }
        }
        if (targetPeer != null) {
            return executeOnRemotePeer(targetPeer, remoteProjectDir, desc, prompt, requestedAgent, roleName,
                    provider, model, authenticationMethod, thinking, credential,
                    tokenBudget, costBudgetUsd, contextCeilingTok, context);
        }
        if (roleName != null && !roleName.isBlank() && roleManager != null
                && roleManager.getRole(roleName) == null) {
            return ToolResult.error("Unknown role '" + roleName + "'; refusing to launch subagent.");
        }

        // ── Peer-based automatic scheduling by task type & resource availability ──
        ai.kompile.cli.main.sync.PeerTaskRouteResolver.ResolvedRoute scheduledRoute = null;
        if (workflow == null) {
            boolean explicitVendorCli = explicitAgent != null
                    && !KompileNativeTaskRunner.supports(requestedAgent);
            if (!explicitVendorCli) {
                scheduledRoute = ai.kompile.cli.main.sync.PeerTaskRouteResolver.resolveForTask(
                        workDir, taskType, model, provider, roleName,
                        desc + " " + prompt, localOnly, minFreeVramMb, null).orElse(null);
                if (scheduledRoute != null) {
                    requestedAgent = "kompile";
                    provider = scheduledRoute.provider();
                    model = scheduledRoute.model();
                    System.err.println("\u001B[36m  ⇄ PeerScheduler [" + scheduledRoute.category().id()
                            + "] → peer=" + scheduledRoute.peer()
                            + " model=" + scheduledRoute.model()
                            + " provider=" + scheduledRoute.provider()
                            + " (" + scheduledRoute.reason() + ")\u001B[0m");
                }
            }
        }

        String displayName = requestedAgent.substring(0, 1).toUpperCase(Locale.ROOT) + requestedAgent.substring(1);
        AgentConfig agentConfig = AgentConfig.builder(requestedAgent)
            .displayName(displayName)
            .description((DirectSubagentRunnerStdio.runsNatively(requestedAgent) ? "Native " : "External ") + displayName + " agent")
            .systemPrompt(prompt).isSubagent(true).canSpawnSubagents(true)
            .roleName(roleName)
            .modelOverride(model)
            .thinkingOverride(thinking)
            .providerOverride(provider)
            .authenticationMethodOverride(authenticationMethod)
            .credentialOverride(credential)
            .workflowParticipant(participant)
            .tokenBudget(tokenBudget)
            .costBudgetUsd(costBudgetUsd)
            .contextCeilingTok(contextCeilingTok)
            .budgetComponents(budgetComponents)
            .preloadTools(preloadTools)
            .build();

        System.err.println("\u001B[32m  ⟳ Spawning " + displayName + " subagent: " + desc + "\u001B[0m");

        try {
            // The shared runner is a factory, never the cancellation target of a request.
            DirectSubagentRunnerStdio ownedRunner = subagentRunner.forkForSubagent();
            String result;
            if (resumeSessionId == null) {
                result = runWithCancellation(ownedRunner, agentConfig, prompt, context);
            } else {
                if (!DirectSubagentRunnerStdio.runsNatively(requestedAgent)) return ToolResult.error(
                        "Native resume requires agent=kompile/general or a vendor that runs on its chat route (claude, opencode, agy)");
                try (CancellationWatch watch = new CancellationWatch(() -> context != null && context.isAborted(), ownedRunner)) {
                    result = ownedRunner.resumeNativeSubagent(agentConfig, resumeSessionId, prompt, context);
                    if (context != null && context.isAborted()) throw new InterruptedException("Subagent resume cancelled");
                }
            }
            if (isAgentMissing(result)) {
                return ToolResult.error(displayName + " is not available on PATH.");
            }
            String effectiveRoleName = roleName;
            RoleConfig effectiveRole = roleName != null && !roleName.isBlank() && roleManager != null
                    ? roleManager.getRole(roleName) : null;
            if ((effectiveRoleName == null || effectiveRoleName.isBlank()) && roleManager != null) {
                effectiveRoleName = roleManager.getAgentRole(requestedAgent);
                effectiveRole = effectiveRoleName == null ? null : roleManager.getRole(effectiveRoleName);
            }
            boolean nativeAgent = KompileNativeTaskRunner.supports(requestedAgent);
            String effectiveModel = model;
            String effectiveThinking = thinking;
            if (!nativeAgent) {
                AgentLaunchDefaults.Selection selection = AgentLaunchDefaults.resolve(
                        requestedAgent, workDir != null ? workDir : Path.of("."), model, thinking,
                        effectiveRole != null ? effectiveRole.getAgentDefaultsFor(requestedAgent) : null);
                effectiveModel = selection.model();
                effectiveThinking = selection.thinking();
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("agent", requestedAgent);
            if (ownedRunner.getLastTaskId() != null) metadata.put("sessionId", ownedRunner.getLastTaskId());
            metadata.put("description", desc);
            metadata.put("mode", nativeAgent ? "kompile-native" : "managed-terminal");
            metadata.put("role", effectiveRoleName == null ? "" : effectiveRoleName);
            metadata.put("model", effectiveModel == null ? "" : effectiveModel);
            metadata.put("thinking", effectiveThinking == null ? "" : effectiveThinking);
            metadata.put("provider", provider == null ? "" : provider);
            metadata.put("authentication_method", authenticationMethod == null ? "" : authenticationMethod);
            metadata.put("policy", "FULL_ACCESS");
            metadata.put("fallbacksUsed", "0");
            if (tokenBudget != null) metadata.put("token_budget", tokenBudget);
            if (costBudgetUsd != null) metadata.put("cost_budget_usd", costBudgetUsd);
            if (contextCeilingTok != null) metadata.put("context_ceiling_tok", contextCeilingTok);
            if (workflow != null) {
                metadata.put("workflow", workflow.team().name());
                metadata.put("workflowParticipant", participant);
            }
            if (scheduledRoute != null) {
                metadata.putAll(scheduledRoute.toMetadataMap());
            }
            registerInWorkerPool(workDir, desc, requestedAgent,
                    ownedRunner.lastResumableChildId() != null
                            ? ownedRunner.lastResumableChildId()
                            : (String) metadata.get("sessionId"));
            return ToolResult.success("task:" + requestedAgent, result, metadata);
        } catch (RateLimitException e) {
            System.err.println("\u001B[33m  \u26a0 " + displayName + " rate limited; provider fallback is disabled.\u001B[0m");
            return ToolResult.error(displayName + " is rate limited. No provider fallback was attempted.");
        } catch (Exception e) {
            return ToolResult.error("Subagent execution failed: " + e.getMessage());
        }
    }

    private static String firstNonBlankString(Object... candidates) {
        if (candidates == null) return null;
        for (Object c : candidates) {
            if (c instanceof String s && !s.isBlank()) return s.trim();
        }
        return null;
    }

    private ToolResult executeOnRemotePeer(
            String peerName,
            String remoteProjectDir,
            String desc,
            String prompt,
            String agent,
            String roleName,
            String provider,
            String model,
            String authenticationMethod,
            String thinking,
            String credential,
            Long tokenBudget,
            Double costBudgetUsd,
            Long contextCeilingTok,
            ToolContext context) {
        try {
            if (context != null && context.isAborted()) {
                return ToolResult.error("Task cancelled");
            }
            var req = ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode();
            req.put("agent", agent == null || agent.isBlank() ? "kompile" : agent);
            req.put("prompt", prompt);
            req.put("description", desc == null || desc.isBlank() ? "Peer subagent task" : desc);
            if (remoteProjectDir != null && !remoteProjectDir.isBlank()) req.put("projectDir", remoteProjectDir);
            if (roleName != null && !roleName.isBlank()) req.put("role", roleName);
            if (provider != null && !provider.isBlank()
                    && !"kompile-peer".equalsIgnoreCase(provider)
                    && !ai.kompile.cli.main.sync.PeerModelClient.isPeerScopedProvider(provider)) {
                req.put("provider", provider);
            }
            if (model != null && !model.isBlank()) req.put("model", model);
            if (authenticationMethod != null && !authenticationMethod.isBlank()) {
                req.put("authentication_method", authenticationMethod);
            }
            if (thinking != null && !thinking.isBlank()) req.put("thinking", thinking);
            if (credential != null && !credential.isBlank()) req.put("credential", credential);
            if (tokenBudget != null) req.put("tokenBudget", tokenBudget);
            if (costBudgetUsd != null) req.put("costBudgetUsd", costBudgetUsd);
            if (contextCeilingTok != null) req.put("contextCeilingTok", contextCeilingTok);

            Path home = ai.kompile.cli.common.KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
            System.err.println("\u001B[36m  ⇄ Remote peer subagent → peer=" + peerName
                    + " agent=" + req.path("agent").asText()
                    + (provider != null && !provider.isBlank() ? " provider=" + provider : "")
                    + (model != null && !model.isBlank() ? " model=" + model : "") + "\u001B[0m");

            var resp = ai.kompile.cli.main.sync.PeerModelClient.runPeerSubagentStreaming(
                    home,
                    workDir,
                    peerName,
                    req,
                    java.time.Duration.ofMinutes(10),
                    delta -> {
                        if (context != null && context.getOutputConsumer() != null) {
                            context.getOutputConsumer().accept(delta);
                        } else {
                            System.err.print(delta);
                        }
                    },
                    status -> System.err.println("\u001B[2m  [peer:" + peerName + "] " + status + "\u001B[0m"));

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("agent", resp.agent());
            metadata.put("peer", resp.peerName());
            metadata.put("mode", "peer-subagent");
            metadata.put("via", resp.via());
            metadata.put("description", desc);
            metadata.put("sessionId", resp.localSessionId());
            metadata.put("remoteSessionId", resp.remoteSessionId());
            metadata.put("turnsCopied", resp.turnsCopied());
            metadata.put("streamedLive", resp.streamedLive());
            metadata.put("provider", resp.provider());
            metadata.put("model", resp.model());
            if (roleName != null) metadata.put("role", roleName);
            return ToolResult.success("task:peer:" + peerName + ":" + resp.agent(), resp.output(), metadata);
        } catch (Exception e) {
            return ToolResult.error("Peer subagent execution on '" + peerName + "' failed: " + e.getMessage());
        }
    }

    static String runWithCancellation(DirectSubagentRunnerStdio runner, AgentConfig agent,
                                      String prompt, ToolContext context) throws Exception {
        if (context == null) return runner.runSubagent(agent, prompt);
        try (CancellationWatch watch = new CancellationWatch(context, runner)) {
            if (context.isAborted()) throw new InterruptedException("Task cancelled");
            String result = runner.runSubagent(agent, prompt);
            if (context.isAborted()) throw new InterruptedException("Task cancelled");
            return result;
        }
    }

    /** Batch-local timeout cancellation must not abort the shared parent ToolContext. */
    static String runWithCancellation(DirectSubagentRunnerStdio runner, AgentConfig agent,
                                      String prompt, ToolContext context,
                                      java.util.function.BooleanSupplier stop) throws Exception {
        java.util.function.BooleanSupplier cancelled = () -> stop.getAsBoolean()
                || (context != null && context.isAborted());
        try (CancellationWatch watch = new CancellationWatch(cancelled, runner)) {
            if (cancelled.getAsBoolean()) throw new InterruptedException("Task cancelled");
            String result = runner.runSubagent(agent, prompt);
            if (cancelled.getAsBoolean()) throw new InterruptedException("Task cancelled");
            return result;
        } finally {
            // Future.cancel(true) can interrupt a worker before its watcher polls.
            // Still signal the owning runner, without ever blocking the batch collector.
            if (cancelled.getAsBoolean()) runner.cancel();
        }
    }

    /** One execution owns one fork and one watcher; no shared runner or global cancel state. */
    static final class CancellationWatch implements AutoCloseable {
        private final java.util.function.BooleanSupplier cancelled;
        private final DirectSubagentRunnerStdio runner;
        final Thread thread;
        private volatile boolean closed;

        CancellationWatch(ToolContext context, DirectSubagentRunnerStdio runner) {
            this(context::isAborted, runner);
        }

        CancellationWatch(java.util.function.BooleanSupplier cancelled, DirectSubagentRunnerStdio runner) {
            this.cancelled = cancelled;
            this.runner = runner;
            thread = new Thread(() -> {
                try {
                    while (checkCancellation()) Thread.sleep(50);
                } catch (InterruptedException ignored) {
                    // close() retires the watcher, not the request's worker thread.
                }
            }, "mcp-task-cancellation");
            thread.setDaemon(true);
            thread.start();
        }

        private boolean checkCancellation() {
            if (closed) return false;
            // Cancellation may block while a process exits. Never hold the watch's
            // close monitor across it: the worker must be able to retire this watch.
            // Retry across the managed runner's startup/reset publication race.
            if (cancelled.getAsBoolean()) runner.cancel();
            return !closed;
        }

        @Override
        public void close() {
            closed = true;
            thread.interrupt();
        }
    }

    /**
     * E3: record the completed run in the worker pool so a follow-up dispatch of the same
     * task id can be routed to a cheap resume. The pool entry's session id is the child's
     * RESUMABLE id (the native child's subagent id, or the managed session id).
     */
    private static void registerInWorkerPool(Path workDir, String taskKey, String agentName,
                                             String sessionId) {
        if (workDir == null || taskKey == null || taskKey.isBlank()) return;
        try {
            TaskRecord record = null;
            try {
                record = TaskLineage.registry(workDir).get(sessionId);
            } catch (Exception ignored) {
                // Registry lookups are best effort.
            }
            long lastCtx = WorkerPoolRegistry.lastCtxFromUsageJson(
                    record != null ? record.getUsageSnapshot() : null);
            WorkerPoolRegistry.put(workDir, taskKey, new WorkerPoolRegistry.Entry(
                    sessionId, agentName, lastCtx,
                    WorkerPoolRegistry.Entry.STATUS_IDLE, java.time.Instant.now().toString()));
        } catch (Exception poolFailure) {
            System.err.println("[worker-pool] registration failed: " + poolFailure.getMessage());
        }
    }

    private static Long longArgument(Map<String, Object> arguments, String key) {
        Object value = arguments.get(key);
        if (value instanceof Number number) return number.longValue();
        if (value instanceof String text && !text.isBlank()) {
            try { return Long.parseLong(text.trim()); }
            catch (NumberFormatException ignored) { }
        }
        return null;
    }

    static boolean isSupportedAgent(String agentName) {
        return agentName != null && SUPPORTED_AGENTS.contains(agentName.toLowerCase(Locale.ROOT));
    }

    // ── Workflow team support ───────────────────────────────────────────────

    /**
     * Resolves the active workflow enforcement for this process, or {@code null}
     * outside a workflow. Identity comes from the harness, never from tool
     * arguments: the in-process session context (the chat lead, whose JVM cannot
     * mutate its own environment, with the gates the user approved), else the
     * environment a delegated server process inherited.
     *
     * @throws IllegalStateException when a workflow is configured but cannot be
     *         resolved; delegation then fails closed rather than running unenforced
     */
    static WorkflowTeamEnforcement workflowEnforcement(Path workDir, RoleManager roleManager) {
        WorkflowSessionContext context = WorkflowSessionContext.current();
        if (context != null) {
            return context.enforcement();
        }
        return inheritedEnforcement(workDir != null ? workDir : Path.of("").toAbsolutePath(), roleManager,
                System.getenv(WorkflowTeamEnforcement.ENV_WORKFLOW_NAME),
                System.getenv(WorkflowTeamEnforcement.ENV_WORKFLOW_PARTICIPANT),
                System.getenv(WorkflowTeamEnforcement.ENV_WORKFLOW_SESSION));
    }

    /**
     * Enforcement for a server launched as {@code participant} of workflow
     * {@code workflowName} in chat session {@code sessionId} (a blank participant
     * is the lead). The session's recorded team is the one enforced: if the
     * stored definition is changed outside this chat after the session started,
     * delegation fails closed until a new chat session starts rather than
     * switching to rules the session did not start under. The gates the user
     * approved in that session are re-read on every call. {@code null} when no
     * workflow is named.
     *
     * @throws IllegalStateException when the named team, session, or participant
     *         cannot be resolved, or the team changed since the session started
     */
    static WorkflowTeamEnforcement inheritedEnforcement(Path workDir, RoleManager roleManager,
                                                        String workflowName, String participant,
                                                        String sessionId) {
        if (workflowName == null || workflowName.isBlank()) return null;
        String name = workflowName.trim();
        String session = sessionId == null || sessionId.isBlank() ? null : sessionId.trim();
        WorkflowTeamSnapshot snapshot;
        try {
            snapshot = WorkflowSessionContext.restore(session, workDir);
            if (snapshot == null) {
                WorkflowTeam team = WorkflowTeamStore.get(workDir, name);
                if (team == null) {
                    throw new IllegalStateException("Workflow '" + name + "' is not defined in "
                            + WorkflowTeamStore.path(workDir) + "; refusing to delegate outside it.");
                }
                snapshot = storedSnapshot(workDir, roleManager, team);
            }
        } catch (IOException e) {
            // A configured workflow that cannot be read must fail closed, not open.
            throw new IllegalStateException("Workflow '" + name
                    + "' is configured but could not be read: " + e.getMessage(), e);
        }
        WorkflowTeam team = snapshot.team();
        if (!WorkflowTeam.key(team.name()).equals(WorkflowTeam.key(name))) {
            throw new IllegalStateException("Chat session " + session + " runs workflow '" + team.name()
                    + "', not '" + name + "'; refusing to delegate.");
        }
        String caller = participant == null || participant.isBlank() ? team.lead() : WorkflowTeam.key(participant);
        if (team.participant(caller) == null) {
            throw new IllegalStateException("Workflow '" + team.name() + "' has no participant '" + caller
                    + "'; refusing to delegate.");
        }
        WorkflowTeamEnforcement enforcement = WorkflowTeamEnforcement.forCaller(snapshot, caller, session);
        WorkflowSessionContext.satisfiedGates(session).forEach(enforcement::satisfyGate);
        return enforcement;
    }

    /** Enforcement for an already-resolved team, as this process's inherited participant. */
    static WorkflowTeamEnforcement workflowEnforcementWith(Path workDir, RoleManager roleManager,
                                                           WorkflowTeam team) {
        return WorkflowTeamEnforcement.forCaller(storedSnapshot(workDir, roleManager, team),
                WorkflowTeamEnforcement.resolveCallerParticipant(team));
    }

    /** The stored team's snapshot. Fails closed unless every referenced role exists. */
    private static WorkflowTeamSnapshot storedSnapshot(Path workDir, RoleManager roleManager, WorkflowTeam team) {
        RoleManager roles = roleManager != null ? roleManager : new RoleManager(workDir);
        Map<String, String> resolved = new LinkedHashMap<>();
        for (WorkflowTeam.Participant participant : team.participants().values()) {
            if (roles.getRole(participant.role()) == null) {
                throw new IllegalStateException("Workflow '" + team.name() + "' participant '"
                        + participant.id() + "' references unknown role '" + participant.role()
                        + "'. Create the role or fix the workflow before delegating.");
            }
            resolved.put(participant.id(), participant.role());
        }
        return new WorkflowTeamSnapshot(team, resolved, null);
    }

    /** What a workflow delegation launches: the participant, its role, CLI agent, model, and thinking. */
    record ParticipantLaunch(String participant, String role, String agent, String model, String thinking) {}

    /**
     * The launch for the participant a workflow resolved. A participant bound to
     * a model runs as that binding's CLI agent on that model; an explicit agent,
     * model, or thinking that contradicts the binding is refused rather than
     * silently replaced, so the lead learns what the team assigned. An unbound
     * participant runs the requested selectors (agent defaulting to codex).
     *
     * @param agent the explicitly requested agent, or {@code null}
     * @throws IllegalArgumentException when the request contradicts the binding,
     *         or no supported CLI agent runs it
     */
    static ParticipantLaunch participantLaunch(WorkflowTeam team,
                                               WorkflowTeamEnforcement.DelegationDecision.Allowed allowed,
                                               String agent, String model, String thinking) {
        WorkflowTeam.Participant participant = team.participant(allowed.resolvedParticipant());
        String role = allowed.resolvedRole() != null ? allowed.resolvedRole() : participant.role();
        String requestedAgent = blankToNull(agent);
        String requestedModel = blankToNull(model);
        String requestedThinking = blankToNull(thinking);
        WorkflowTeam.ModelBinding binding = participant.model();
        if (binding == null) {
            return new ParticipantLaunch(participant.id(), role,
                    requestedAgent != null ? requestedAgent.toLowerCase(Locale.ROOT) : DEFAULT_AGENT,
                    requestedModel, requestedThinking);
        }
        String subject = "Workflow '" + team.name() + "' runs participant '" + participant.id() + "'";
        String hint = " The user can change its model with /workflow model " + participant.id() + ".";
        String boundAgent = WorkflowLaunch.agentFor(binding);
        if (boundAgent == null) {
            throw new IllegalArgumentException(subject + " on " + binding.label()
                    + ", which no supported CLI agent runs." + hint);
        }
        if (requestedAgent != null && !requestedAgent.equalsIgnoreCase(boundAgent)) {
            throw new IllegalArgumentException(subject + " as the " + boundAgent
                    + " CLI agent; omit agent (requested " + requestedAgent + ")." + hint);
        }
        if (requestedModel != null && !requestedModel.equals(binding.model())) {
            throw new IllegalArgumentException(subject + " on " + binding.label()
                    + "; omit model (requested " + requestedModel + ")." + hint);
        }
        if (requestedThinking != null && binding.thinking() != null
                && !requestedThinking.equalsIgnoreCase(binding.thinking())) {
            throw new IllegalArgumentException(subject + " with thinking " + binding.thinking()
                    + "; omit thinking (requested " + requestedThinking + ")." + hint);
        }
        return new ParticipantLaunch(participant.id(), role, boundAgent, binding.model(),
                requestedThinking != null ? requestedThinking : binding.thinking());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    static boolean isAgentMissing(String result) {
        return result != null && (result.contains("not found in PATH") || result.contains("not found on PATH"));
    }
}
