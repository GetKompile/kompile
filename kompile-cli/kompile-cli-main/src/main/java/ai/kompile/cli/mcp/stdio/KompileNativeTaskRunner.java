package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.DirectSubagentRunner;
import ai.kompile.cli.main.chat.agent.DirectSubagentSupervision;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.agent.SubagentRunner;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ModelRouting;
import ai.kompile.cli.main.chat.config.SubagentChatConfig;
import ai.kompile.cli.main.chat.config.SubagentRoutes;
import ai.kompile.cli.main.chat.agent.ProjectChatContext;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.enforcer.EnforcerConversationContext;
import ai.kompile.cli.main.chat.enforcer.EnforcerEvaluator;
import ai.kompile.cli.main.chat.enforcer.EnforcerJudge;
import ai.kompile.cli.main.chat.enforcer.EnforcerPolicy;
import ai.kompile.cli.main.chat.enforcer.KeywordEnforcerEvaluator;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import ai.kompile.cli.main.chat.workflow.WorkflowController;
import ai.kompile.cli.main.coordination.CoordinationStateManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** MCP adapter for Kompile's chat harness, including its provider-owned subscription transports. */
class KompileNativeTaskRunner {
    static final String TASK_SESSION_PREFIX = "kompile-task-";

    /**
     * Which chat a task's worker cost rolls up under: the dispatching context's own choice, else the
     * chat that launched this MCP server ({@code KOMPILE_PARENT_SESSION_ID}), else the dispatching
     * context's session. Null when none is known (the worker then rolls up under its task session).
     */
    static String usageParent(ToolContext parentContext, String launchingChat) {
        if (parentContext != null && parentContext.getUsageParentSessionId() != null) {
            return parentContext.getUsageParentSessionId();
        }
        if (launchingChat != null && !launchingChat.isBlank()) return launchingChat;
        return parentContext == null ? null : parentContext.getSessionId();
    }

    private final Path workDir;
    private final RoleManager roles;
    private final BackgroundProcessManager processes;
    private final CoordinationStateManager coordinator;
    private final TerminalRenderer renderer;
    /** E2: the live child's resumable session id, set when it starts; null before/after. */
    private volatile String lastChildSessionId;
    private volatile java.util.function.Consumer<String> liveOutputConsumer;

    void setLiveOutputConsumer(java.util.function.Consumer<String> consumer) {
        this.liveOutputConsumer = consumer;
    }

    KompileNativeTaskRunner(Path workDir, RoleManager roles, BackgroundProcessManager processes,
                            CoordinationStateManager coordinator, TerminalRenderer renderer) {
        this.workDir = workDir;
        this.roles = roles;
        this.processes = processes;
        this.coordinator = coordinator;
        this.renderer = renderer;
    }

    static boolean supports(String agent) {
        return "kompile".equalsIgnoreCase(agent) || "general".equalsIgnoreCase(agent);
    }

    /** Keep credentials/provider project-scoped and all overrides request-local. */
    static ChatConfig configuration(ChatConfig configured, String model, String thinking) {
        return configuration(configured, null, model, thinking);
    }

    /**
     * Apply the request's model/thinking overrides and, when given, its provider
     * override, to a copy of the project's stored configuration.
     *
     * <p>Provider routing has two levers: an explicit {@code provider} argument,
     * and auto-routing from the model id when no provider is given —
     * {@link ModelRouting} decides whether the configured route hosts the model's
     * family, routes to the family's first-party owner (e.g. {@code claude-*}
     * dispatched on the Codex route goes to anthropic), or refuses with
     * {@link ModelRouting.AmbiguousModelRouteException} when several configured
     * routes could host it and none is the owner. Refusals surface as dispatch
     * errors naming the candidates; dispatch never guesses between equivalent
     * credentials.</p>
     *
     * <p>A provider switch never carries the old route's credential selection,
     * base URL, or authentication method across (same rule as the REPL's
     * {@code buildModelProviderCandidateFrom} and workflow
     * {@code WorkflowLaunch.configFor}): the new route resolves its own stored
     * credential at request time.</p>
     */
    static ChatConfig configuration(ChatConfig configured, String provider, String model, String thinking) {
        return SubagentChatConfig.configure(configured, provider, model, thinking, null);
    }

    /** The delegating chat's own route and login, else the project's saved configuration. */
    ChatConfig loadConfiguration() {
        ChatConfig session = ChatConfig.loadParentSession();
        return session != null ? session : ChatConfig.loadOrFromEnv(workDir);
    }

    /** The resumable session id of the most recent child this runner started, or null. */
    String lastChildSessionId() {
        return lastChildSessionId;
    }

    /** E6: persist the child's live usage snapshot onto its task record for task_transcript. */
    private void recordUsageSnapshot(String childId, Map<String, String> metadata) {
        if (metadata == null || !metadata.containsKey("input_tokens") || workDir == null) return;
        try {
            String json = JsonUtils.standardMapper().writeValueAsString(metadata);
            TaskLineage.registry(workDir).update(childId, record -> record.setUsageSnapshot(json));
        } catch (Exception bestEffort) {
            // Usage display is best effort; never break the dispatch.
        }
    }

    ToolRegistry createRegistry(ChatConfig config, AgentRegistry agents, PermissionService permissions) {
        return ToolRegistryFactory.create(JsonUtils.standardMapper(), null, agents, permissions, renderer,
                processes, config, roles, null, workDir, coordinator);
    }

    HarnessConfig loadHarnessConfig() {
        return HarnessConfig.load(JsonUtils.standardMapper());
    }

    /** Native MCP calls have no parent chat loop from which to capture a reviewer. */
    AutoCloseable configureSupervision(ToolContext context, String prompt) throws Exception {
        if (context.getSubagentSupervision() != null) return () -> {};
        HarnessConfig harness = loadHarnessConfig();
        EnforcerConfig enforcer = EnforcerConfig.load(workDir);
        boolean required = harness.isJudgeGlobalEnabled() && (enforcer == null
                ? EnforcerConfig.exists(workDir) : enforcer.isEnforcementEnabled());
        if (!required) return () -> {};
        if (enforcer == null) throw new IllegalStateException("Configured enforcement policy could not be loaded");
        EnforcerPolicy policy = new EnforcerPolicy(enforcer.buildRulesText(workDir),
                enforcer.getMaxCorrections(), false);
        if (!policy.hasRules()) throw new IllegalStateException("Configured enforcement policy has no readable rules");
        if (enforcer.getJudgeMode() != null) harness.setJudgeMode(enforcer.getJudgeMode());
        if (enforcer.getJudgeProvider() != null) harness.setJudgeProvider(enforcer.getJudgeProvider());
        if (enforcer.getJudgeModel() != null) harness.setJudgeModel(enforcer.getJudgeModel());
        if (enforcer.getJudgeApiKey() != null) harness.setJudgeApiKey(enforcer.getJudgeApiKey());
        if (enforcer.getJudgeBaseUrl() != null) harness.setJudgeBaseUrl(enforcer.getJudgeBaseUrl());
        EnforcerEvaluator evaluator = enforcer.isKeywordMode()
                ? KeywordEnforcerEvaluator.fromPolicy(policy, JsonUtils.standardMapper(), enforcer)
                : new EnforcerJudge(harness, JsonUtils.standardMapper(), workDir);
        AutoCloseable owned = evaluator instanceof AutoCloseable closeable ? closeable : () -> {};
        try {
            WorkflowController workflow = new WorkflowController(workDir,
                    ProjectChatContext.load(workDir).skillRegistry(), context.getToolRegistry());
            workflow.beginTurn(prompt, context.getSessionId());
            try {
                context.setSubagentSupervision(new DirectSubagentSupervision.Contract(
                        workflow.captureChildContract(), prompt, evaluator, policy,
                        (childPrompt, assistant, name, input) -> evaluator instanceof EnforcerJudge judge
                                ? judge.evaluateToolCall(name, input, policy, EnforcerConversationContext.of(List.of(
                                        new EnforcerConversationContext.Message("user", childPrompt),
                                        new EnforcerConversationContext.Message("assistant", assistant))))
                                : evaluator.evaluateToolCall(name, input, policy),
                        true, enforcer.getMaxCorrections()).withCeiling(context));
            } finally {
                workflow.completeTurn();
            }
            return owned;
        } catch (Exception failure) {
            owned.close();
            throw failure;
        }
    }

    String run(AgentConfig request, String prompt, AtomicBoolean cancelled) throws Exception {
        return run(request, prompt, cancelled, null, null);
    }

    String resume(AgentConfig request, String sessionId, String prompt, AtomicBoolean cancelled, ToolContext parentContext) throws Exception {
        return run(request, prompt, cancelled, sessionId, parentContext);
    }

    private String run(AgentConfig request, String prompt, AtomicBoolean cancelled, String resumeSessionId, ToolContext parentContext) throws Exception {
        if (cancelled.get()) throw new InterruptedException("Native Kompile task cancelled");
        // The child's own route and login (never the delegating chat's credential).
        ChatConfig config = SubagentChatConfig.forSubagent(loadConfiguration(),
                SubagentRoutes.load().routeFor(DirectSubagentRunner.routeKey(request, request.getWorkflowParticipant())),
                request.getProviderOverride(), request.getModelOverride(), request.getThinkingOverride(),
                request.getAuthenticationMethodOverride(), request.getCredentialOverride());
        if ("passthrough".equalsIgnoreCase(config.getChatMode()) || !config.isValid()) {
            throw new IllegalStateException("Incomplete Kompile chat configuration for provider '"
                    + config.getProvider() + "'. Run kompile chat --setup; no vendor CLI fallback was attempted.");
        }
        AgentRegistry agents = new AgentRegistry();
        RoleConfig role = roles == null || request.getRoleName() == null
                ? null : roles.getRole(request.getRoleName());
        AgentConfig child = (role == null ? agents.get("general") : role.toAgentConfig()).toBuilder()
                .isSubagent(true).canSpawnSubagents(false).roleName(request.getRoleName())
                .modelOverride(config.getModel()).thinkingOverride(config.getThinking())
                .providerOverride(config.getProvider()).authenticationMethodOverride(config.getAuthenticationMethod())
                .credentialOverride(config.getCredentialName())
                .workflowParticipant(request.getWorkflowParticipant())
                // E1: the dispatch's budget fields ride to the child; the harness caps them.
                .tokenBudget(request.getTokenBudget()).costBudgetUsd(request.getCostBudgetUsd())
                .contextCeilingTok(request.getContextCeilingTok())
                .budgetComponents(request.getBudgetComponents())
                // The dispatcher's preload choice; null resolves to the configured default.
                .preloadTools(request.getPreloadTools()).build();
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true); // Same full-access contract as managed MCP delegation.
        ToolRegistry tools = createRegistry(config, agents, permissions);
        SubagentRunner runner = tools.getSubagentRunner();
        String sessionId = TASK_SESSION_PREFIX + UUID.randomUUID();
        ToolContext context = new ToolContext(parentContext == null ? sessionId : parentContext.getSessionId(), child, permissions, workDir, tools);
        context.linkAbortSignal(cancelled);
        // The worker's cost belongs to the chat that asked for this task, not to the task session.
        context.setUsageParentSessionId(usageParent(parentContext, SessionEnvironment.get("KOMPILE_PARENT_SESSION_ID")));
        if (parentContext != null) {
            context.linkAbortCheck(parentContext::isAborted);
            context.setSubagentSupervision(parentContext.getSubagentSupervision());
        }
        context.bindWorkflow(StdioTaskTool.workflowEnforcement(workDir, roles));
        String dispatch = "Dispatch: mode=kompile-native, provider=" + config.getProvider()
                + ", model=" + config.getModel() + ", thinking=" + config.getThinking()
                + ", auth=" + (config.getAuthenticationMethod() == null ? "provider-default" : config.getAuthenticationMethod())
                + ", transport=" + (config.isClaudeCliNative() ? "claude-code" : "provider")
                + ", login=" + config.describeLogin()
                + (request.getProviderOverride() != null && !request.getProviderOverride().isBlank()
                        ? ", providerOverride=" + request.getProviderOverride() : "");
        Path resultsDir = workDir.resolve(".kompile/task-results");
        Files.createDirectories(resultsDir);
        Path resultFile = resultsDir.resolve(sessionId + ".md");
        BackgroundProcessManager.ProcessEntry log = processes == null ? null : processes.registerVirtual(
                BackgroundProcessManager.ProcessKind.COMMAND, "kompile", "Native task: " + request.getDescription(),
                Map.of("source", "mcp-subagent", "kind", "subagent", "task_type", "agent", "sessionId", sessionId),
                () -> { cancelled.set(true); context.abort(); });
        if (log != null) {
            processes.appendVirtualOutput(log.getId(), dispatch + "\nUser:\n" + prompt + "\n");
            if (coordinator != null) coordinator.publishProcess(log.getId(), log.getCommand(), log.getDescription(),
                    -1L, "RUNNING", log.getOutputFile().toString(), "kompile", null, "subagent",
                    log.getStartTime(), null, null);
        }
        // ToolContext otherwise falls back to System.out, which is the MCP JSON-RPC wire.
        context.setOutputConsumer(text -> {
            if (log != null) processes.appendVirtualOutput(log.getId(), text);
            else System.err.println(text);
            java.util.function.Consumer<String> live = liveOutputConsumer;
            if (live != null && text != null && !text.isEmpty()) {
                live.accept(text);
            }
        });
        var childId = new java.util.concurrent.atomic.AtomicReference<String>();
        var transcriptPublisher = new ChildTranscriptPublisher(processes, coordinator, log, () -> {
            String id = childId.get();
            return id == null ? null : runner.transcriptOf(id);
        });
        runner.setLifecycleListener(new SubagentRunner.LifecycleListener() {
            public synchronized void onSubagentStart(String id, String type, String description) {
                childId.set(id);
                lastChildSessionId = id;
                if (log != null && runner.transcriptOf(id) != null) {
                    processes.setVirtualTranscript(log.getId(), runner.transcriptOf(id));
                }
                // The child's record is the one its caller finds; point it at this live log.
                if (log != null) {
                    TaskLineage.attachOutput(workDir, id, log.getOutputFile().toString(),
                            ChildTranscriptPublisher.snapshotFile(log).toString());
                }
                transcriptPublisher.changed();
            }
            public void onSubagentEnd(String id) {
                transcriptPublisher.ended();
            }
            public synchronized void onSubagentMetadata(String id, Map<String, String> metadata) {
                if (log == null) return;
                Map<String, String> snapshot = new java.util.LinkedHashMap<>(log.getMetadata());
                snapshot.putAll(metadata);
                processes.updateVirtual(log.getId(), null, snapshot, false);
                transcriptPublisher.changed();
                recordUsageSnapshot(id, metadata);
            }
            public void onSubagentActivity(String id, String summary, String detail) {
                if (log != null && detail != null && !detail.isBlank()) {
                    processes.appendVirtualOutput(log.getId(), detail);
                    transcriptPublisher.changed();
                }
            }
            public void onSubagentOutput(String id, String chunk) {
                if (log != null && chunk != null) {
                    processes.appendVirtualOutputChunk(log.getId(), chunk);
                    transcriptPublisher.changed();
                }
            }
        });
        boolean completed = false;
        try (AutoCloseable owned = runner instanceof AutoCloseable closeable ? closeable : () -> {};
             AutoCloseable supervision = configureSupervision(context, prompt)) {
            String result = resumeSessionId != null
                    ? runner.resumeSubagent(child, resumeSessionId, prompt, context)
                    : runner.runSubagent(child, prompt, context,
                            child.getWorkflowParticipant() == null
                                    ? ai.kompile.cli.main.chat.agent.SubagentRunOptions.resumable(null)
                                    : ai.kompile.cli.main.chat.agent.SubagentRunOptions.DEFAULT);
            if (cancelled.get()) throw new InterruptedException("Native Kompile task cancelled");
            Files.writeString(resultFile, dispatch + "\n\n" + result, StandardCharsets.UTF_8);
            completed = true;
            return dispatch + "\n\n" + result + "\n\nFull output: `" + resultFile.toAbsolutePath() + "`";
        } catch (Exception failure) {
            completed = false;
            if (log != null) processes.appendVirtualOutput(log.getId(), "Native task failed: " + failure.getMessage());
            if (failure instanceof InterruptedException || cancelled.get()) throw failure;
            throw new IllegalStateException(dispatch + "\nNative task failed: " + failure.getMessage()
                    + "\n" + failureGuidance(config, failure), failure);
        } finally {
            // Finish process state publication even when cancellation interrupted this worker.
            boolean interrupted = Thread.interrupted();
            try {
                if (log != null) {
                    if (completed) processes.complete(log.getId());
                    else processes.fail(log.getId(), -1);
                    if (coordinator != null) {
                        // A user kill may settle the row before onSubagentEnd. Publish its
                        // final display reference without mutating or resurrecting that row.
                        Map<String, String> metadata = new java.util.LinkedHashMap<>(log.getMetadata());
                        metadata.putAll(transcriptPublisher.reference());
                        coordinator.updateProcessState(log.getId(), log.getState().name(),
                                log.getEndTime(), log.getExitCode(), metadata);
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * What the caller can do next. An exhausted quota belongs to the login, so a
     * retry on that login with any model fails the same way until it resets.
     */
    static String failureGuidance(ChatConfig config, Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof DirectSubagentRunner.ProviderRequestFailedException rejected
                    && rejected.failureKind() == FailureKind.QUOTA_EXHAUSTED) {
                return "The quota of " + config.describeLogin() + " on " + config.getProvider()
                        + " is exhausted: retrying it with any model fails the same way until it resets. "
                        + "Subagents fail over only to configured fallback routes, and none was usable "
                        + "(subagent routes and fallbacks: /subagent-config; stored credentials: `kompile auth list`). "
                        + "Retry with credential=<name> of another stored login, configure another subagent route, "
                        + "or choose another provider with resolve_model. "
                        + "Do not substitute the vendor Agent tool.";
            }
        }
        return "Use resolve_model with this provider/authentication_method, then retry Kompile task with "
                + "agent=kompile, provider, model, and authentication_method (" + ChatConfig.ANTHROPIC_AUTH_ROUTES
                + "). Do not substitute the vendor Agent tool.";
    }
}
