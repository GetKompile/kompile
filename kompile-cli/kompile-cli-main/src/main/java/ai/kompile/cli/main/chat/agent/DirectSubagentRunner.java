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

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.metrics.ModelUsageScope;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.ChatSessionContext;
import ai.kompile.cli.main.chat.ModelFailoverController;
import ai.kompile.cli.main.chat.SessionModelLadder;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.usage.QuotaSampler;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.enforcer.CoordinationMessageMandate;
import ai.kompile.cli.main.chat.enforcer.EnforcerToolCallDecision;
import ai.kompile.cli.main.coordination.CoordinationStateManager;

import ai.kompile.cli.main.chat.harness.LoopDetector;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.CompactionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.render.OutputTruncator;
import ai.kompile.cli.main.chat.tools.*;
import ai.kompile.cli.main.chat.workflow.WorkflowLaunch;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.cli.main.chat.workflow.WorkflowTeam;
import ai.kompile.cli.main.chat.workflow.WorkflowTeamEnforcement;
import ai.kompile.cli.mcp.stdio.TaskLineage;
import ai.kompile.cli.mcp.stdio.TaskRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import ai.kompile.cli.main.chat.config.SubagentChatConfig;
import ai.kompile.cli.main.chat.config.SubagentConfig;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import ai.kompile.cli.main.chat.config.SubagentRoutes;
import ai.kompile.utils.StringUtils;

/**
 * Runs subagents through the selected provider transport (HTTP or provider-owned login; no kompile-app server needed).
 * Creates a fresh DirectLlmClient for each subagent invocation with its own conversation
 * history, ensuring context isolation between the parent and subagent.
 *
 * Each subagent runs a complete agentic loop: send prompt → receive response →
 * execute tool calls → send results → repeat until text-only response.
 */
public class DirectSubagentRunner implements SubagentRunner, AutoCloseable {

    /** The provider refused the subagent's request; the kind says whether retrying can help. */
    public static final class ProviderRequestFailedException extends IllegalStateException {
        private final FailureKind failureKind;

        ProviderRequestFailedException(String message, FailureKind failureKind) {
            super(message);
            this.failureKind = failureKind;
        }

        public FailureKind failureKind() { return failureKind; }
    }

    private final ChatSessionContext sessionContext = ChatSessionContext.current();
    private final ChatConfig chatConfig;
    private final ObjectMapper objectMapper;
    private final ToolRegistry toolRegistry;
    private final PermissionService permissionService;
    private final TerminalRenderer renderer;
    private final OutputTruncator outputTruncator = new OutputTruncator();
    private volatile LifecycleListener lifecycleListener;
    private volatile java.util.function.BiConsumer<String, String> asyncCompletionListener;

    @Override
    public void setAsyncCompletionListener(java.util.function.BiConsumer<String, String> listener) {
        this.asyncCompletionListener = listener;
    }
    private volatile ReminderManager reminderManager;
    private final Map<String, DirectSession> sessions = new ConcurrentHashMap<>();
    private static final int MAX_RETAINED_SESSIONS = 16;
    /** Bounded compact-and-retry attempts per child session after an overflow. */
    private static final int MAX_OVERFLOW_RECOVERIES = 2;

    private static final class DirectSession {
        private final String id;
        private final AgentConfig agent;
        private final ToolContext parentContext;
        private final DirectLlmClient client;
        private final String systemPrompt;
        private volatile String modelOverride;
        /** The transport retains this isolated config, never the parent's defaults. */
        private final ChatConfig config;
        private final DirectSubagentSupervision supervision;
        private final DirectSubagentCompactor compactor;
        /** The workflow participant this child runs as; {@code null} outside a workflow team. */
        private final WorkflowTeamEnforcement workflow;
        /** How rows name this child (see {@link DirectSubagentRunner#displayName}). */
        private final String label;
        /** Ledger for resumable runs; {@code null} means this run is not resumable. */
        private final SubagentLedger ledger;
        /** How many committed projection entries the ledger already holds. */
        private volatile int ledgerFlushed;
        private final LoopDetector loopDetector = new LoopDetector();
        private final ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Tracker failedEditTracker =
                new ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Tracker();
        private final AtomicInteger overflowRecoveryCount = new AtomicInteger();
        private final ConcurrentLinkedQueue<String> followUps = new ConcurrentLinkedQueue<>();
        /** Exit gate: whether this run posted a progress report, and how often it was asked to. */
        private volatile boolean reportPosted;
        /** When the current run started: only reports posted since then are its own. */
        volatile Instant runStartedAt;
        private int reportReminders;
        private boolean reportToolOffered;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicBoolean cancelled;
        private final AtomicBoolean terminalClaimed = new AtomicBoolean(false);
        private volatile Thread ownerThread;
        /** Parent chat session id: the per-session admission key for follow-up turns. */
        private volatile String parentSessionId;
        private SubagentAdmission.Lease admission;
        private String provider;
        private volatile ToolContext activeToolContext;
        private volatile long lastTouched = System.currentTimeMillis();
        /** Transcript-only stream boundary; reasoning never enters the returned answer. */
        private String streamKind = "";
        /** Set once the cost budget has been reported as unenforceable on this run's route. */
        private boolean unpricedCostNoticed;
        /** Same typed parts the main chat renders; the parent panel projects them directly. */
        private final ai.kompile.cli.main.chat.render.SubagentTranscript transcript =
                new ai.kompile.cli.main.chat.render.SubagentTranscript();
        private final ai.kompile.cli.main.chat.SubagentTelemetry telemetry =
                new ai.kompile.cli.main.chat.SubagentTelemetry();
        /** E1: budget + context ceiling for this run; null when the run carries no limits. */
        volatile SubagentBudget budget;
        volatile boolean budgetCheckpointAnnounced;
        volatile boolean budgetWarnAnnounced;
        /** Usage scope of the tool invocation running this conversation; null outside an instrumented call. */
        volatile ModelUsageScope.Handle usageScope;
        /** A progress report posted after the checkpoint was announced: the run then ends cleanly. */
        volatile boolean reportPostedSinceCheckpoint;
        /** Start of the model request in flight (System.nanoTime), 0 between requests. */
        volatile long requestStartNanos;
        /** This run's entries in the project token journal (dashboards); created on first usage. */
        volatile SubagentUsageJournal usageJournal;
        /** The route the last quota reading was taken for; a failover to another route takes one more. */
        volatile String quotaSampledRoute;
        /** When this worker last asked the quota sampler for a reading, so long runs sample periodically. */
        volatile Instant quotaSampledAt;
        /** The model the provider last said served a request (Claude Code's stream); null until it names one. */
        volatile String reportedModel;
        /** Model-turn time a resume restored: already journaled by the earlier runs. */
        volatile long journalBaselineMillis;
        /** The cache writes' reported lifetimes for the usage about to settle (onCacheWriteTtl sets, onTokenUsage takes). */
        volatile long pendingCacheWrite5m;
        volatile long pendingCacheWrite1h;
        /** The cost the provider reported for the usage about to settle (onVendorCost sets, onTokenUsage takes). */
        volatile Double pendingVendorCost;
        /** Who paid for the usage about to settle and its plan charge (onPlanCharge sets, onTokenUsage takes). */
        volatile TokenUsageJournal.PlanCharge pendingPlanCharge;
        /**
         * Mid-turn limit stop: set when a limit trips inside a provider-run turn (Claude Code,
         * OpenCode), where one call runs many requests and tools. The cancellation check polls
         * it; the interrupted turn's work is kept and the child gets its report-only turn.
         */
        volatile boolean budgetInterruptRequested;
        /** The route's startup-overhead key; a fresh run records its first request under it. */
        volatile String overheadRouteKey;
        volatile boolean overheadPending;
        /** Tools loaded from the first request: the dispatcher's choice or the configured default, with progress. */
        volatile List<String> preloadTools = List.of(SubagentToolPreload.REPORT_TOOL);
        /** This worker's own tool surface (HTTP routes); built on its first request. */
        volatile DynamicToolManager toolSurface;

        private DirectSession(String id, AgentConfig agent, ToolContext parentContext,
                              DirectLlmClient client, String systemPrompt,
                              String modelOverride, ChatConfig config, AtomicBoolean cancelled,
                              DirectSubagentSupervision supervision,
                              DirectSubagentCompactor compactor,
                              WorkflowTeamEnforcement workflow, String label) {
            this(id, agent, parentContext, client, systemPrompt, modelOverride, config, cancelled,
                    supervision, compactor, workflow, label, null);
        }

        private DirectSession(String id, AgentConfig agent, ToolContext parentContext,
                              DirectLlmClient client, String systemPrompt,
                              String modelOverride, ChatConfig config, AtomicBoolean cancelled,
                              DirectSubagentSupervision supervision,
                              DirectSubagentCompactor compactor,
                              WorkflowTeamEnforcement workflow, String label,
                              SubagentLedger ledger) {
            this.id = id;
            this.agent = agent;
            this.parentContext = parentContext;
            this.client = client;
            this.systemPrompt = systemPrompt;
            this.modelOverride = modelOverride;
            this.config = config;
            this.cancelled = cancelled;
            this.supervision = supervision;
            this.compactor = compactor;
            this.workflow = workflow;
            this.label = label;
            this.ledger = ledger;
            this.breakdown = new SubagentBreakdown(id);
        }

        /** Where this worker's tokens came from; saved per request for /subagent-breakdown. */
        volatile SubagentBreakdown breakdown;
        /** Whether the HTTP route's first tool definitions were counted as a startup section. */
        volatile boolean toolDefinitionsCounted;
    }

    public DirectSubagentRunner(ChatConfig chatConfig, ObjectMapper objectMapper,
                                 ToolRegistry toolRegistry, PermissionService permissionService,
                                 TerminalRenderer renderer) {
        this.chatConfig = chatConfig;
        this.objectMapper = objectMapper;
        this.toolRegistry = toolRegistry;
        this.permissionService = permissionService;
        this.renderer = renderer;
    }

    /** Isolated transport per child; provider-owned login routes remain supported. */
    protected DirectLlmClient createClient(ChatConfig config, ToolContext context) {
        return new DirectLlmClient(config, objectMapper, context.getWorkingDirectory());
    }

    /**
     * The depth a child of this process runs at. A provider CLI route (Claude Code, agy,
     * OpenCode) runs its own tool loop outside the supervised child context, so its client
     * must know it serves a subagent ({@link DirectLlmClient#runAsSubagent}).
     */
    static int childDepth() {
        return SubagentDelegationGuard.depth(System.getenv(SubagentDelegationGuard.DEPTH_ENV)) + 1;
    }

    @Override
    public void setLifecycleListener(LifecycleListener listener) {
        this.lifecycleListener = listener;
    }


    @Override
    public void setReminderManager(ReminderManager reminderManager) {
        this.reminderManager = reminderManager;
    }

    @Override
    public String runSubagent(AgentConfig agent, String prompt, ToolContext parentContext) throws Exception {
        return runSubagent(agent, prompt, parentContext, SubagentRunOptions.DEFAULT);
    }

    @Override
    public String runSubagent(AgentConfig agent, String prompt, ToolContext parentContext,
                              SubagentRunOptions options) throws Exception {
        // Startup is interruptable: a cancel key before the child does any work
        // must not wait for the first model stream to notice it.
        if (parentContext.isAborted()) throw new InterruptedException("Subagent cancelled before launch");
        boolean resumable = options != null && options.effectiveResumable();
        if (resumable && agent.getWorkflowParticipant() != null
                && !agent.getWorkflowParticipant().isBlank()) {
            throw new IllegalArgumentException(
                    "Workflow participant subagents cannot be resumable: the team's delegation "
                            + "graph is turn-scoped, so there is no correct context to resume into.");
        }
        agent = agent.toBuilder()
                .enabledTools(agent.getEnabledTools() == null ? java.util.Set.of("*") : java.util.Set.copyOf(agent.getEnabledTools()))
                .permissionOverrides(agent.getPermissionOverrides() == null ? Map.of() : Map.copyOf(agent.getPermissionOverrides()))
                .allowedModels(agent.getAllowedModels() == null ? List.of() : List.copyOf(agent.getAllowedModels())).build();
        long startTime = System.currentTimeMillis();
        // Resumable runs carry the subagent- id prefix — the identity boundary that
        // keeps them out of every main resume listing (and out of their own callers'
        // session-id namespaces) by construction. Non-resumable ids are unchanged.
        String subagentId = resumable
                ? "subagent-" + agent.getName().replaceAll("[^a-zA-Z0-9_-]", "_") + "-"
                        + UUID.randomUUID().toString().substring(0, 8)
                : agent.getName() + "-" + UUID.randomUUID();
        SubagentLedger ledger = null;
        if (resumable) {
            Path conversationsDir = KompileHome.homeDirectory()
                    .toPath().resolve("conversations");
            ledger = new SubagentLedger(
                    SubagentLedger.fileFor(conversationsDir, subagentId), objectMapper);
        }
        // Create an isolated, retained LLM history for this subagent while
        // sharing the parent turn's cancellation signal. Retention is what lets
        // the selected subagent accept later follow-up messages. A workflow
        // participant runs on its bound model with that route's own credential.
        WorkflowTeamEnforcement workflow =
                WorkflowSessionContext.participantEnforcement(agent.getWorkflowParticipant(), parentContext);
        WorkflowTeam.ModelBinding binding = workflow == null ? null
                : workflow.team().participant(workflow.callerParticipant()).model();
        String label = displayName(agent, workflow == null ? null : workflow.callerParticipant(), binding);
        ChatConfig childConfig = WorkflowLaunch.configFor(chatConfig, binding);
        childConfig = SubagentChatConfig.forSubagent(childConfig,
                SubagentRoutes.load().routeFor(routeKey(agent, workflow == null ? null : workflow.callerParticipant())),
                binding != null ? binding.provider() : agent.getProviderOverride(),
                agent.getModelOverride(), agent.getThinkingOverride(),
                binding != null ? binding.authenticationMethod() : agent.getAuthenticationMethodOverride(),
                agent.getCredentialOverride());
        if (binding != null && !childConfig.isValid()) {
            throw new IllegalArgumentException("Workflow participant '" + workflow.callerParticipant()
                    + "' runs on " + binding.label() + ", which is not usable here (no stored credential "
                    + "or endpoint). Configure it with kompile chat --setup, or the user can change the "
                    + "participant's model with /workflow model " + workflow.callerParticipant() + ".");
        }
        String model = childConfig.getModel();
        if (!agent.isModelAllowed(model)) {
            throw new IllegalArgumentException("Model is not allowed for " + agent.getName() + ": " + model);
        }
        childConfig.setModel(model);
        if (agent.getThinkingOverride() != null && !agent.getThinkingOverride().isBlank()) {
            childConfig.setThinking(agent.getThinkingOverride());
        }
        try (SubagentAdmission.Lease admission = SubagentAdmission.acquire(childConfig.getProvider(), model,
                parentContext.getSessionId())) {
        SubagentBudget budget = SubagentBudget.of(agent.getTokenBudget(), agent.getContextCeilingTok(),
                agent.getBudgetComponents(), agent.getCostBudgetUsd()).withSessionTally(admission.sessionTally());
        // A run whose fixed startup overhead alone reaches its budget could only end over
        // budget, before its report: refuse it before anything is spent.
        String overheadRoute = SubagentOverheadFloor.routeKey(childConfig, model);
        String overheadRefusal = SubagentOverheadFloor.shared().refusal(overheadRoute, budget);
        if (overheadRefusal != null) throw new IllegalArgumentException(overheadRefusal);
        DirectLlmClient subClient = createClient(childConfig, parentContext);
        // A provider CLI's own Kompile tools post as this run, like the in-process ones.
        subClient.runAsSubagent(childDepth(), ProgressTool.subagentEnvironment(
                ProgressTool.reportSessionFor(parentContext), subagentId, label));
        // Kompile's tools only, the dispatcher's preload loaded up front (SubagentToolPreload).
        List<String> preloadTools = SubagentToolPreload.resolve(agent.getPreloadTools());
        subClient.serveKompileWorker(preloadTools);
        boolean replaceVendorPrompt = WorkerVendorPrompt.replaces(WorkerAgentsMd.runtime(childConfig));
        subClient.replaceWorkerVendorPrompt(replaceVendorPrompt);
        subClient.setPromptCacheSessionId(subagentId);
        AtomicBoolean subagentCancelled = new AtomicBoolean(false);
        subClient.setCancellationCheck(
                () -> subagentCancelled.get() || parentContext.isAborted());
        DirectSubagentCompactor compactor = new DirectSubagentCompactor(objectMapper);
        compactor.configure(childConfig, model);
        subClient.setContextWindowTokens(compactor.contextWindowTokens());
        subClient.setWireMaxOutputTokens(compactor.wireMaxOutputTokens());
        // Unless the user set a smaller one, the ceiling is this model's own window.
        budget.withModelContextWindow(compactor.contextWindowTokens());
        String systemPrompt = agent.getSystemPrompt();
        if (systemPrompt == null) systemPrompt = "";
        ProjectChatContext projectContext = ProjectChatContext.load(parentContext.getWorkingDirectory());
        // AGENTS.md per agent runtime: a runtime that loads it itself is not sent a second copy.
        String runtime = WorkerAgentsMd.runtime(childConfig);
        String agentsMdMode = WorkerAgentsMd.configuredMode(runtime);
        String projectPrompt = projectContext.renderWorkerSystemPrompt(runtime, agentsMdMode);
        if (!projectPrompt.isBlank()) {
            systemPrompt = systemPrompt.isBlank()
                    ? projectPrompt : systemPrompt.strip() + "\n\n" + projectPrompt;
        }
        // The parent's memory rides the system prompt, which compaction never summarizes.
        String memoryBrief = MemoryTool.subagentMemoryBrief(parentContext.getWorkingDirectory());
        if (!memoryBrief.isBlank()) {
            systemPrompt = systemPrompt.isBlank()
                    ? memoryBrief : systemPrompt.strip() + "\n\n" + memoryBrief;
        }
        if (workflow != null) {
            systemPrompt = systemPrompt.isBlank()
                    ? workflow.participantBrief() : systemPrompt.strip() + "\n\n" + workflow.participantBrief();
        }
        DirectSubagentSupervision.Contract contract = parentContext.getSubagentSupervision();
        if (contract == null) {
            // Standalone callers still use local workflow configuration, captured once.
            var localWorkflow = new ai.kompile.cli.main.chat.workflow.WorkflowController(
                    parentContext.getWorkingDirectory(), projectContext.skillRegistry(),
                    toolRegistry);
            localWorkflow.beginTurn(prompt, subagentId);
            try {
                contract = standaloneContract(localWorkflow.captureChildContract(), prompt, parentContext,
                        ai.kompile.cli.main.chat.harness.HarnessConfig.load(objectMapper).isJudgeGlobalEnabled());
            } finally {
                localWorkflow.completeTurn();
            }
        }
        contract = contract.withCeiling(parentContext);
        if (ledger != null) {
            ledger.open();
            SubagentResumeMetadata metadata = SubagentResumeMetadata.create(
                    subagentId, options.name(), agent.getName(),
                    parentContext.getSessionId(), agent.getWorkflowParticipant(), model)
                    .withRoute(childConfig.getProvider(), childConfig.getAuthenticationMethod(),
                            model, childConfig.getCredentialName(), childConfig.getThinking());
            try {
                new SubagentResumeService(objectMapper).writeMetadata(metadata);
            } catch (IOException sidecarFailure) {
                // Without a sidecar the run is not discoverable/resumable; the ledger
                // alone is inert. Warn once and continue — the delegation still runs.
                System.err.println("Warning: Resumable subagent metadata unavailable ("
                        + sidecarFailure.getMessage() + "); this run will not be resumable.");
                try {
                    ledger.close();
                } catch (RuntimeException ignored) {
                }
                ledger = null;
            }
            // The prompt cache keys on the exact prefix: a resume must send this same system
            // prompt, not one rebuilt from memory/project state that changed since.
            if (ledger != null) saveSystemPrompt(ledger.file(), systemPrompt);
        }
        DirectSession session = new DirectSession(
                subagentId, agent, parentContext, subClient,
                systemPrompt, model, childConfig, subagentCancelled,
                new DirectSubagentSupervision(contract, toolRegistry, objectMapper), compactor, workflow, label,
                ledger);
        session.parentSessionId = parentContext.getSessionId();
        session.admission = admission;
        session.provider = childConfig.getProvider();
        session.budget = budget;
        session.overheadRouteKey = overheadRoute;
        session.overheadPending = true;
        session.preloadTools = preloadTools;
        // Startup context, section by section, with where each was loaded from.
        session.breakdown.describe(label, overheadRoute, model, preloadTools);
        if (childConfig.isAgyCliNative()) session.breakdown.usagePerTurn();
        if (replaceVendorPrompt) session.breakdown.vendorPromptReplaced();
        session.breakdown.parentSession(parentContext.getSessionId());
        session.breakdown.workingDirectory(parentContext.getWorkingDirectory());
        session.breakdown.addSection("agent/role prompt", agent.getRoleName() == null
                ? "agent " + agent.getName() : "role " + agent.getRoleName(), agent.getSystemPrompt());
        for (SubagentBreakdown.Section section : projectContext.promptSections(runtime, agentsMdMode)) {
            session.breakdown.addSection(section.name(), section.source(), section.chars());
        }
        for (SubagentBreakdown.Section section : projectContext.runtimeLoadedSections(runtime, agentsMdMode)) {
            session.breakdown.addRuntimeLoaded(section.name(), section.source(), section.chars());
        }
        session.breakdown.addSection("memory brief", "MemoryTool.subagentMemoryBrief", memoryBrief);
        if (workflow != null) {
            session.breakdown.addSection("workflow brief", "participant " + workflow.callerParticipant(),
                    workflow.participantBrief());
        }
        session.breakdown.addSection("task message", "dispatch prompt", prompt);
        session.breakdown.save();
        wireTranscript(session, childConfig);
        sessions.put(subagentId, session);
        trimSessions();
        session.running.set(true);
        session.ownerThread = Thread.currentThread();
        joinCoordination(session, prompt);
        TaskLineage.Handle lineage = startLineage(subagentId, agent, label, prompt, parentContext);
        try {
            if (parentContext.isAborted()) throw new InterruptedException("Subagent cancelled during startup");
            // Startup callbacks are inside the cleanup boundary too: a failed
            // observer must not strand the active ledger's writer lock.
            if (lifecycleListener != null) {
                lifecycleListener.onSubagentStart(subagentId, label, StringUtils.truncate(prompt, 60));
                publishMetadata(session);
            }
            emitActivity(subagentId, "starting",
                    renderer.renderSubagentStart(label, StringUtils.truncate(prompt, 80)),
                    parentContext);
            String reminderContent = ReminderManager.reminderBlockContent(prompt);
            if (reminderContent != null) {
                emitActivity(subagentId, "starting",
                        renderer.renderReminderSection(reminderContent), parentContext);
            }
            notifyStatus(subagentId, "starting");
            String result = TaskLineage.callAs(subagentId, () -> runConversation(session, prompt, startTime));
            recordLineageUsage(lineage, session);
            lineage.completed(result);
            return result;
        } catch (Exception e) {
            recordLineageUsage(lineage, session);
            endLineage(lineage, e, subagentCancelled);
            recordFailure(session, e);
            notifyStatus(subagentId, "failed · " + e.getClass().getSimpleName());
            emitActivity(subagentId, "failed · " + e.getClass().getSimpleName(),
                    renderer.renderSubagentError(label, e.getMessage()), parentContext);
            throw e;
        } finally {
            finishRun(session);
        }
        }
    }

    /** A run that ended on an error keeps that error as its breakdown's stop reason. */
    private static void recordFailure(DirectSession session, Exception failure) {
        String message = failure.getMessage() == null || failure.getMessage().isBlank()
                ? failure.getClass().getSimpleName() : failure.getMessage().strip();
        session.breakdown.stopped("failed: " + StringUtils.truncate(message, 400));
        session.breakdown.save();
    }

    /** Record the run so {@code task_transcript} finds it, and its delegations, by its id. */
    private static TaskLineage.Handle startLineage(String id, AgentConfig agent, String label, String prompt,
                                                   ToolContext parentContext) {
        return TaskLineage.start(parentContext.getWorkingDirectory(), TaskRecord.builder()
                .taskId(id)
                .taskType(TaskLineage.SUBAGENT_TYPE)
                .agentName(agent.getName())
                .roleName(agent.getRoleName())
                .description(label)
                .promptSummary(prompt)
                .sessionId(id)
                .parentSessionId(parentContext.getSessionId())
                .build());
    }

    /**
     * Persist the run's final usage (tokens, model-turn time) onto its task record before the
     * record ends, so {@code /dashboard-tasks} and {@code task_transcript} show what it spent.
     */
    private void recordLineageUsage(TaskLineage.Handle lineage, DirectSession session) {
        Map<String, String> usage = new LinkedHashMap<>(session.telemetry.snapshot());
        if (session.budget != null && session.budget.activeMillis() > 0) {
            usage.put("active_ms", Long.toString(session.budget.activeMillis()));
        }
        if (!usage.containsKey("input_tokens") && !usage.containsKey("active_ms")) return;
        try {
            String json = objectMapper.writeValueAsString(usage);
            lineage.update(record -> record.setUsageSnapshot(json));
        } catch (Exception bestEffort) {
            // Usage display is best effort; never break the run's terminal transition.
        }
    }

    private static void endLineage(TaskLineage.Handle lineage, Exception failure, AtomicBoolean cancelled) {
        String detail = failure.getClass().getSimpleName() + ": " + failure.getMessage();
        if (failure instanceof InterruptedException || cancelled.get()) lineage.cancelled(detail);
        else lineage.failed(detail);
    }

    /**
     * How rows name a child: a workflow participant the way its delegation line does,
     * {@code participant (role on provider/model)}, else the agent. Package-private for
     * {@link ServerSubagentRunner} and tests.
     */
    static String displayName(AgentConfig agent, String participant, WorkflowTeam.ModelBinding binding) {
        if (participant == null || participant.isBlank()) return agent.getName();
        String role = agent.getRoleName() != null && !agent.getRoleName().isBlank()
                ? agent.getRoleName() : agent.getName();
        return participant + " (" + role + (binding != null ? " on " + binding.label() : "") + ")";
    }

    /**
     * Rehydrate a persisted resumable run and continue it with a new prompt, as a
     * child of the resuming caller. The child keeps its original {@code subagent-}
     * id and appends to the same ledger; permissions, supervision and tool access
     * are re-derived from the resuming caller exactly as for a fresh delegation —
     * a resumed child is a subagent of whoever resumed it, never a resurrected
     * free-floating conversation.
     *
     * @throws IllegalArgumentException when the session id is not a persisted
     *         resumable subagent (unknown id, missing ledger, non-subagent id)
     */
    @Override
    public String resumeSubagent(AgentConfig agent, String sessionId, String prompt,
                                 ToolContext parentContext) throws Exception {
        if (sessionId == null || !sessionId.matches("subagent-[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException(
                    "Only subagent- prefixed sessions are resumable: " + sessionId);
        }
        if (agent.getWorkflowParticipant() != null
                || ai.kompile.cli.main.chat.workflow.WorkflowSessionContext.enforcementFor(parentContext) != null) {
            throw new IllegalArgumentException("Durable subagent resume cannot enter a turn-scoped workflow team");
        }
        Path conversationsDir = KompileHome.homeDirectory()
                .toPath().resolve("conversations");
        SubagentResumeService service = new SubagentResumeService(objectMapper);
        SubagentResumeMetadata metadata = service.metadataFor(sessionId);
        if (metadata == null) {
            throw new IllegalArgumentException(
                    "No resumable subagent metadata for " + sessionId);
        }
        List<CompactionService.ConversationEntry> restored =
                SubagentLedger.read(SubagentLedger.fileFor(conversationsDir, sessionId), objectMapper);
        if (restored.isEmpty()) {
            throw new IllegalArgumentException(
                    "Resumable subagent " + sessionId + " has no committed history to resume");
        }

        agent = agent.toBuilder()
                .enabledTools(agent.getEnabledTools() == null ? java.util.Set.of("*") : java.util.Set.copyOf(agent.getEnabledTools()))
                .permissionOverrides(agent.getPermissionOverrides() == null ? Map.of() : Map.copyOf(agent.getPermissionOverrides()))
                .allowedModels(agent.getAllowedModels() == null ? List.of() : List.copyOf(agent.getAllowedModels()))
                .canSpawnSubagents(false).build();
        long startTime = System.currentTimeMillis();
        String label = displayName(agent, null, null);

        // A new target owns its whole route, never a mix with the saved agent's auth/model.
        boolean targetRoute = agent.getProviderOverride() != null
                || agent.getModelOverride() != null || agent.getAuthenticationMethodOverride() != null;
        // A resumed child keeps its own saved login (never the resuming caller's); a new
        // target resolves its login like a new child, from the dispatch or configured route.
        ChatConfig childConfig = SubagentChatConfig.forSubagent(chatConfig,
                targetRoute ? SubagentRoutes.load().routeFor(routeKey(agent, null)) : null,
                targetRoute ? agent.getProviderOverride() : metadata.provider(),
                targetRoute ? agent.getModelOverride() : metadata.model(),
                agent.getThinkingOverride() != null ? agent.getThinkingOverride()
                        : targetRoute ? null : metadata.thinking(),
                targetRoute ? agent.getAuthenticationMethodOverride() : metadata.authenticationMethod(),
                agent.getCredentialOverride() != null || targetRoute
                        ? agent.getCredentialOverride() : metadata.credentialName());
        if (!targetRoute && agent.getThinkingOverride() == null) {
            childConfig.setThinking(metadata.thinking());
        }
        String model = childConfig.getModel();
        if (!agent.isModelAllowed(model)) {
            throw new IllegalArgumentException("Model is not allowed for " + agent.getName() + ": " + model);
        }
        childConfig.setModel(model);
        if (agent.getThinkingOverride() != null && !agent.getThinkingOverride().isBlank()) {
            childConfig.setThinking(agent.getThinkingOverride());
        }
        try (SubagentAdmission.Lease admission = SubagentAdmission.acquire(childConfig.getProvider(), model,
                parentContext.getSessionId())) {
        DirectLlmClient subClient = createClient(childConfig, parentContext);
        subClient.runAsSubagent(childDepth(), ProgressTool.subagentEnvironment(
                ProgressTool.reportSessionFor(parentContext), sessionId, label));
        List<String> preloadTools = SubagentToolPreload.resolve(agent.getPreloadTools());
        subClient.serveKompileWorker(preloadTools);
        subClient.replaceWorkerVendorPrompt(WorkerVendorPrompt.replaces(WorkerAgentsMd.runtime(childConfig)));
        subClient.setPromptCacheSessionId(sessionId);
        AtomicBoolean subagentCancelled = new AtomicBoolean(false);
        subClient.setCancellationCheck(
                () -> subagentCancelled.get() || parentContext.isAborted());
        DirectSubagentCompactor compactor = new DirectSubagentCompactor(objectMapper);
        compactor.configure(childConfig, model);
        subClient.setContextWindowTokens(compactor.contextWindowTokens());
        subClient.setWireMaxOutputTokens(compactor.wireMaxOutputTokens());
        ProjectChatContext projectContext = ProjectChatContext.load(parentContext.getWorkingDirectory());
        // Warm-cache resume: reuse the exact system prompt the child was launched with. The
        // memory brief carries the newest memories, so a rebuilt prompt differs after any
        // memory save and the provider re-prefills the whole conversation as a cache write.
        String systemPrompt = loadSystemPrompt(SubagentLedger.fileFor(conversationsDir, sessionId));
        if (systemPrompt == null) {
            systemPrompt = agent.getSystemPrompt();
            if (systemPrompt == null) systemPrompt = "";
            String runtime = WorkerAgentsMd.runtime(childConfig);
            String projectPrompt = projectContext.renderWorkerSystemPrompt(runtime, WorkerAgentsMd.configuredMode(runtime));
            if (!projectPrompt.isBlank()) {
                systemPrompt = systemPrompt.isBlank()
                        ? projectPrompt : systemPrompt.strip() + "\n\n" + projectPrompt;
            }
            // The parent's memory rides the system prompt, which compaction never summarizes.
            String memoryBrief = MemoryTool.subagentMemoryBrief(parentContext.getWorkingDirectory());
            if (!memoryBrief.isBlank()) {
                systemPrompt = systemPrompt.isBlank()
                        ? memoryBrief : systemPrompt.strip() + "\n\n" + memoryBrief;
            }
        }
        DirectSubagentSupervision.Contract contract = parentContext.getSubagentSupervision();
        if (contract == null) {
            var localWorkflow = new ai.kompile.cli.main.chat.workflow.WorkflowController(
                    parentContext.getWorkingDirectory(), projectContext.skillRegistry(),
                    toolRegistry);
            localWorkflow.beginTurn(prompt, sessionId);
            try {
                contract = standaloneContract(localWorkflow.captureChildContract(), prompt, parentContext,
                        ai.kompile.cli.main.chat.harness.HarnessConfig.load(objectMapper).isJudgeGlobalEnabled());
            } finally {
                localWorkflow.completeTurn();
            }
        }
        contract = contract.withCeiling(parentContext);

        // Rehydrate: replay the committed ledger into the wire history and mark it
        // all committed, then append to the same ledger file on later commits.
        SubagentLedger ledger = new SubagentLedger(
                SubagentLedger.fileFor(conversationsDir, sessionId), objectMapper);
        try {
            ledger.open();
            // Re-read only after acquiring ownership: another run may have
            // committed or pruned this child while configuration was resolved.
            restored = SubagentLedger.read(ledger.file(), objectMapper);
            if (restored.isEmpty()) throw new IllegalArgumentException("Subagent history is no longer available: " + sessionId);
            compactor.restore(subClient, model, restored);
        } catch (RuntimeException failure) {
            ledger.close();
            subClient.close();
            throw failure;
        }

        SubagentLedger finalLedger = ledger;
        DirectSession session = new DirectSession(
                sessionId, agent, parentContext, subClient,
                systemPrompt, model, childConfig, subagentCancelled,
                new DirectSubagentSupervision(contract, toolRegistry, objectMapper), compactor, null, label,
                finalLedger);
        session.ledgerFlushed = restored.size();
        session.preloadTools = preloadTools;
        // A resume keeps adding to the run's breakdown.
        try {
            SubagentBreakdown saved = SubagentBreakdown.load(sessionId);
            if (saved != null) session.breakdown = saved;
        } catch (IOException | RuntimeException unreadable) {
            // A fresh record still shows this continuation.
        }
        session.breakdown.describe(label, SubagentOverheadFloor.routeKey(childConfig, model), model, preloadTools);
        if (childConfig.isAgyCliNative()) session.breakdown.usagePerTurn();
        if (WorkerVendorPrompt.replaces(WorkerAgentsMd.runtime(childConfig))) session.breakdown.vendorPromptReplaced();

        // Adopting parent: the resuming caller owns this run's continuation.
        try {
            service.writeMetadata(metadata.withParent(parentContext.getSessionId()).withRoute(
                    childConfig.getProvider(), childConfig.getAuthenticationMethod(), model,
                    childConfig.getCredentialName(), childConfig.getThinking()));
        } catch (IOException ignored) {
            // Continuation proceeds; the parent update is metadata, not history.
        }

        session.admission = admission;
        session.provider = childConfig.getProvider();
        // A resumed session always keeps its running totals — tokens and active runtime
        // (E1.3): a resume never buys a fresh budget or fresh time. Only the user grants
        // one, with /subagent-config refresh <id>, which clears the persisted totals.
        session.budget = SubagentBudget.of(agent.getTokenBudget(), agent.getContextCeilingTok(),
                agent.getBudgetComponents(), agent.getCostBudgetUsd())
                .withModelContextWindow(compactor.contextWindowTokens());
        session.budget.restoreUsage(loadBudgetUsage(objectMapper, finalLedger.file()));
        // The restored runtime was journaled by the runs that spent it.
        session.journalBaselineMillis = session.budget.activeMillis();
        session.budget.withSessionTally(admission.sessionTally());
        wireTranscript(session, childConfig);
        sessions.put(sessionId, session);
        trimSessions();
        session.running.set(true);
        session.ownerThread = Thread.currentThread();
        joinCoordination(session, "resumed: " + prompt);
        TaskLineage.Handle lineage = startLineage(sessionId, agent, label, "resumed: " + prompt, parentContext);
        try {
            if (lifecycleListener != null) {
                lifecycleListener.onSubagentStart(sessionId, label,
                        StringUtils.truncate("resumed: " + prompt, 60));
                publishMetadata(session);
            }
            emitActivity(sessionId, "starting",
                    renderer.renderSubagentStart(label + " [resumed]",
                            StringUtils.truncate(prompt, 80)),
                    parentContext);
            notifyStatus(sessionId, "starting");
            String result = TaskLineage.callAs(sessionId, () -> runConversation(session, prompt, startTime));
            recordLineageUsage(lineage, session);
            lineage.completed(result);
            return result;
        } catch (Exception e) {
            recordLineageUsage(lineage, session);
            endLineage(lineage, e, subagentCancelled);
            recordFailure(session, e);
            notifyStatus(sessionId, "failed · " + e.getClass().getSimpleName());
            emitActivity(sessionId, "failed · " + e.getClass().getSimpleName(),
                    renderer.renderSubagentError(label, e.getMessage()), parentContext);
            throw e;
        } finally {
            finishRun(session);
        }
        }
    }

    /**
     * Delta-append the committed projection to the run's ledger. Called only at
     * commit points (accepted exchange, tool-call envelope commit), so the ledger
     * is always exactly the committed wire prefix. Resumable runs only; a
     * non-resumable session's ledger is null and this is a no-op.
     */
    private void flushLedger(DirectSession session) {
        SubagentLedger ledger = session.ledger;
        if (ledger == null || !ledger.usable()) return;
        List<CompactionService.ConversationEntry> committed =
                session.compactor.committedProjection();
        if (committed.size() > ledgerFlushedEntries(session)) {
            ledger.appendAll(committed.subList(ledgerFlushedEntries(session), committed.size()));
            if (ledger.usable()) markLedgerFlushed(session, committed.size());
        }
    }

    /** How many of this session's committed entries the ledger already holds. */
    private int ledgerFlushedEntries(DirectSession session) {
        return session.ledgerFlushed;
    }

    private void markLedgerFlushed(DirectSession session, int count) {
        session.ledgerFlushed = count;
    }

    /** The {@link SubagentRoutes} role a child is configured under: participant, else role, else agent name. */
    public static String routeKey(AgentConfig agent, String participant) {
        if (participant != null && !participant.isBlank()) return participant;
        if (agent.getRoleName() != null && !agent.getRoleName().isBlank()) return agent.getRoleName();
        return agent.getName();
    }

    /** Switch only the child's transport after current policy admits the route. */
    private boolean activateFailover(DirectSession session, ChatConfig candidate) {
        if (session.cancelled.get() || session.parentContext.isAborted()
                || Thread.currentThread().isInterrupted()) return false;
        if (!session.agent.isModelAllowed(candidate.getModel())) return false;
        // A fallback onto another Kompile-billed provider must name its own credential too.
        if (candidate.usesKompileCredential() && candidate.getCredentialName() == null) return false;
        try {
            SubagentAdmission.validateRoute(candidate.getProvider(), candidate.getModel());
        } catch (IOException | IllegalStateException refused) {
            return false;
        }
        // Keep config/client/supervision identities and the existing admission
        // lease: a fallback is not a new child (and must work at maxConcurrent=1).
        session.config.applyLlmSettingsFrom(candidate);
        session.modelOverride = candidate.getModel();
        session.provider = candidate.getProvider();
        session.compactor.configure(session.config, session.modelOverride);
        session.client.setContextWindowTokens(session.compactor.contextWindowTokens());
        session.client.setWireMaxOutputTokens(session.compactor.wireMaxOutputTokens());
        wireTranscript(session, session.config);
        publishMetadata(session);
        if (session.ledger != null) {
            try {
                var service = new SubagentResumeService(objectMapper);
                var metadata = service.metadataFor(session.id);
                if (metadata != null) service.writeMetadata(metadata.withRoute(
                        session.provider, session.config.getAuthenticationMethod(), session.modelOverride,
                        session.config.getCredentialName(), session.config.getThinking()));
            } catch (IOException persistenceFailure) {
                emitActivity(session.id, "failover",
                        renderer.renderSubagentStatus(session.label,
                                "fallback active, but its resume route could not be saved"), session.parentContext);
            }
        }
        return true;
    }

    private String runConversation(DirectSession session, String prompt, long startTime) throws Exception {
        // The tool invocation that started this run owns its model usage; provider callbacks
        // may arrive on reader threads, so they capture into this explicit scope.
        session.usageScope = ModelUsageScope.current();
        session.loopDetector.reset();
        // Each run (including a resume) owes its own report.
        session.reportPosted = false;
        session.runStartedAt = Instant.now();
        session.reportReminders = 0;
        session.transcript.message("user", prompt);
        var previousCancellationCheck = session.client.getCancellationCheck();
        session.client.setCancellationCheck(() -> session.loopDetector.isTerminated()
                || session.cancelled.get() || session.parentContext.isAborted()
                || session.budgetInterruptRequested || activeTimeTrippedInFlight(session)
                || (previousCancellationCheck != null && previousCancellationCheck.getAsBoolean()));
        try {
            session.supervision.begin(prompt, session.id);
            try {
                return runSupervisedConversation(session, prompt, startTime);
            } finally {
                session.supervision.end();
            }
        } finally {
            session.client.setCancellationCheck(previousCancellationCheck);
        }
    }

    /**
     * The checkpoint notice the child reads. A provider-run child reaches {@code progress}
     * through the provider's deferred MCP tools: without being told its tool loader is allowed
     * it reads "all tools except write/edit/progress are denied" and gives up on the report.
     */
    private static String checkpointMessage(DirectSession session) {
        String notice = session.budget.checkpointNotice();
        return providerRunsTurn(session)
                ? notice + " If the `progress` tool is not loaded yet, load it with ToolSearch first; that is"
                        + " allowed. Then post your report with it."
                : notice;
    }

    /** Provider-run turns (Claude Code, OpenCode) execute many requests and tools inside one call. */
    private static boolean providerRunsTurn(DirectSession session) {
        return session.config != null && (session.config.isClaudeCliNative() || session.config.isOpenCodeNative());
    }

    /**
     * Mid-turn limit check for provider-run turns. The loop's between-turn check would see this
     * usage only after the whole turn (every tool call and the answer) had already happened, so a
     * tripped limit interrupts the turn here instead. Not during the report-only turn: that turn
     * exists to write the report.
     */
    private static void interruptIfBudgetTripped(DirectSession session) {
        SubagentBudget budget = session.budget;
        if (budget == null || !budget.hasLimits() || !providerRunsTurn(session)
                || session.requestStartNanos == 0 || session.budgetCheckpointAnnounced) return;
        if (budget.enforce(session.reportPosted).ordinal() >= SubagentBudget.State.CHECKPOINT.ordinal()) {
            session.budgetInterruptRequested = true;
        }
    }

    /** The active-runtime limit, counted with the provider-run turn still in flight. */
    private static boolean activeTimeTrippedInFlight(DirectSession session) {
        SubagentBudget budget = session.budget;
        long started = session.requestStartNanos;
        if (budget == null || started == 0 || !providerRunsTurn(session) || session.budgetCheckpointAnnounced) {
            return false;
        }
        long limit = budget.activeTimeLimitMillis();
        if (limit <= 0 || budget.activeMillis() + (System.nanoTime() - started) / 1_000_000L < limit) return false;
        session.budgetInterruptRequested = true;
        return true;
    }

    /**
     * The report-only turn of a provider-run child: its tools are the provider's, so the
     * checkpoint's tool filter cannot reach them. Any tool other than the report tools (and the
     * provider's tool loaders, which it needs to reach them) interrupts the turn.
     */
    private static void interruptIfNotReportTool(DirectSession session, String toolName) {
        if (!session.budgetCheckpointAnnounced || !providerRunsTurn(session) || session.requestStartNanos == 0) return;
        if (!isReportTurnTool(toolName)) session.budgetInterruptRequested = true;
    }

    /**
     * A {@code progress} post the provider ran itself (Claude Code: {@code mcp__kompile__progress};
     * OpenCode: {@code kompile_progress}). Without this a provider-run child that did report would
     * still be held at the exit gate and stopped as unreported at its limit.
     */
    private boolean isProviderReportPost(String toolName, String input) {
        if (toolName == null || input == null || input.isBlank()) return false;
        try {
            // Antigravity: mcp_kompile_progress when preloaded, call_mcp_tool{ToolName=progress} when lazy.
            SubagentToolPreload.Call call = SubagentToolPreload.unwrap(toolName, objectMapper.readTree(input));
            return SubagentReportGate.isReportPost(call.tool(), call.arguments());
        } catch (Exception unparsable) {
            return false;
        }
    }

    /**
     * Claude Code names MCP tools {@code mcp__<server>__<tool>}, OpenCode {@code kompile_<tool>},
     * Antigravity {@code mcp_kompile_<tool>} (its lazy loader {@code call_mcp_tool} counts: the
     * report may be reached through it).
     */
    static boolean isReportTurnTool(String providerToolName) {
        if (providerToolName == null) return false;
        String lower = SubagentToolPreload.bareToolId(providerToolName);
        return SubagentBudget.isCheckpointTool(lower) || "toolsearch".equals(lower) || "activate_tools".equals(lower)
                || SubagentToolPreload.AGY_MCP_LOADER.equals(lower);
    }

    private String runSupervisedConversation(DirectSession session, String prompt, long startTime) throws Exception {
        StringBuilder fullResponse = new StringBuilder();
        boolean budgetStopped = false;
        LoopDetector loopDetector = session.loopDetector;
        SubagentConfig policy = SubagentConfig.load();
        // Configured fallback routes only: a child never fails over onto the user's other
        // stored logins, which would bill accounts nobody configured for subagents.
        List<SessionModelLadder.ModelRung> rungs = new ArrayList<>(policy.failoverRungs());
        ModelFailoverController failover = new ModelFailoverController(
                SessionModelLadder.forSubagent(session.id, session.parentContext.getWorkingDirectory(),
                        rungs, policy.failoverEnabled()),
                () -> {
                    ChatConfig active = session.config.copy();
                    active.setModel(session.modelOverride);
                    return active;
                },
                candidate -> activateFailover(session, candidate),
                notice -> emitActivity(session.id, "failover",
                        renderer.renderSubagentStatus(session.label, notice), session.parentContext));

        String currentMessage = MemoryTool.withTaskMemory(session.parentContext.getWorkingDirectory(), prompt);
        List<ToolCallResultInput> pendingToolResults = null;

        // Direct subagents run until they finish or their shared abort signal
        // fires. Chat does not impose an arbitrary execution-limit cutoff.
        while (true) {
            if (session.cancelled.get() || session.parentContext.isAborted()) {
                notifyStatus(session.id, "aborted");
                emitActivity(session.id, "aborted",
                        renderer.renderSubagentError(session.label, "Aborted"),
                        session.parentContext);
                return fullResponse + "\n[Subagent aborted]";
            }

            notifyStatus(session.id, "thinking");

            // E1 budget state machine, evaluated between turns: WARN prepends a finalize
            // reminder, CHECKPOINT filters tools to the report-finalizing allowlist, and
            // HARD_STOP terminates the session even without a posted report.
            SubagentBudget.State budgetState = null;
            if (session.budget != null && session.budget.hasLimits()) {
                // A provider-run child's own Kompile server tags its posts with this run, so
                // the log counts even when the stream never showed the call.
                if (!session.reportPosted && session.runStartedAt != null && ProgressTool.hasRunReport(
                        ProgressTool.reportSessionFor(session.parentContext), session.id, session.runStartedAt)) {
                    session.reportPosted = true;
                    if (session.budgetCheckpointAnnounced) session.reportPostedSinceCheckpoint = true;
                }
                budgetState = session.budget.enforce(session.reportPosted);
                if (budgetState == SubagentBudget.State.HARD_STOP && !session.budgetCheckpointAnnounced) {
                    // Never stop a child that was never told it hit its limit: one request, or a
                    // whole provider-run turn, can jump past the margin at once. It first gets the
                    // checkpoint notice and a report-only turn; the hard stop applies after that.
                    budgetState = SubagentBudget.State.CHECKPOINT;
                }
                if (budgetState == SubagentBudget.State.HARD_STOP) {
                    budgetStopped = true;
                    emitActivity(session.id, "budget stop",
                            renderer.renderSubagentStatus(session.label,
                                    "limit exceeded without a progress report; stopping"),
                            session.parentContext);
                    break;
                }
                if (budgetState.ordinal() < SubagentBudget.State.CHECKPOINT.ordinal()) {
                    // A compaction relaxed a ceiling checkpoint: a later one is a new checkpoint.
                    session.budgetCheckpointAnnounced = false;
                    session.reportPostedSinceCheckpoint = false;
                }
                // E1.2 CHECKPOINT end: the final report was posted after the checkpoint, so
                // the session stops cleanly (BUDGET_EXHAUSTED marker) instead of continuing
                // with write/edit/progress until a hard stop.
                if (budgetState.ordinal() >= SubagentBudget.State.CHECKPOINT.ordinal()
                        && session.budgetCheckpointAnnounced && session.reportPostedSinceCheckpoint) {
                    emitActivity(session.id, "budget checkpoint",
                            renderer.renderSubagentStatus(session.label,
                                    "final progress report posted at the limit; stopping"),
                            session.parentContext);
                    break;
                }
                if (budgetState == SubagentBudget.State.WARN && !session.budgetWarnAnnounced) {
                    session.budgetWarnAnnounced = true;
                    emitActivity(session.id, "budget warning",
                            renderer.renderSubagentStatus(session.label, session.budget.warnNotice()),
                            session.parentContext);
                    currentMessage = currentMessage == null
                            ? session.budget.warnNotice()
                            : currentMessage + "\n\n" + session.budget.warnNotice();
                }
                if (budgetState.ordinal() >= SubagentBudget.State.CHECKPOINT.ordinal()
                        && !session.budgetCheckpointAnnounced) {
                    session.budgetCheckpointAnnounced = true;
                    session.reportPostedSinceCheckpoint = false;
                    emitActivity(session.id, "budget checkpoint",
                            renderer.renderSubagentStatus(session.label, session.budget.checkpointNotice()),
                            session.parentContext);
                    currentMessage = currentMessage == null
                            ? checkpointMessage(session)
                            : currentMessage + "\n\n" + checkpointMessage(session);
                }
            }
            boolean budgetCheckpoint = budgetState != null
                    && budgetState.ordinal() >= SubagentBudget.State.CHECKPOINT.ordinal();

            // Rebuild on every iteration so an activate_tools call immediately exposes
            // its selected capability group to the subagent's next request.
            ArrayNode toolDefinitions = directToolDefinitionsFor(session);
            if (!session.toolDefinitionsCounted && !providerRunsTurn(session)
                    && (session.config == null || !session.config.isAgyCliNative())) {
                // HTTP routes send Kompile's tool definitions themselves: count the first set.
                session.toolDefinitionsCounted = true;
                session.breakdown.addSection("tool definitions", toolDefinitions.size() + " tools (preload + activate_tools)",
                        toolDefinitions.toString().length());
            }
            for (int i = toolDefinitions.size() - 1; i >= 0; i--) {
                String offeredName = toolDefinitions.get(i).path("name").asText();
                if (!session.supervision.permitsTool(offeredName)
                        || (budgetCheckpoint && !SubagentBudget.isCheckpointTool(offeredName)))
                    toolDefinitions.remove(i);
            }
            session.reportToolOffered = false;
            for (JsonNode definition : toolDefinitions) {
                if ("progress".equals(definition.path("name").asText())) session.reportToolOffered = true;
            }
            // Model-aware auto-compaction, mirroring main chat: when the next request
            // would cross the trigger, Tier 1 shrinks old tool/assistant bodies in
            // place first — it is legal mid-exchange and keeps call/result ids intact.
            String loopWarning = loopDetector.drainWarning();
            if (loopWarning != null) {
                currentMessage = currentMessage == null ? loopWarning
                        : currentMessage + "\n\n" + loopWarning;
                emitActivity(session.id, "loop warning", loopWarning, session.parentContext);
            }
            String outboundMessage = reminderManager == null
                    ? currentMessage : reminderManager.prependTo(currentMessage);
            if (session.compactor.preventiveNeeded(outboundMessage)) {
                int shrunkBodies = session.compactor.shrinkInPlace(session.client);
                if (session.budget != null) session.budget.relaxAfterContextReset();
                if (session.ledger != null && session.ledger.usable()) {
                    session.ledger.rewrite(session.compactor.committedProjection());
                    session.ledgerFlushed = session.compactor.committedProjection().size();
                }
                emitActivity(session.id, "compacting",
                        renderer.renderSubagentStatus(session.label,
                                shrunkBodies > 0
                                        ? "context nearing the model limit; pruned " + shrunkBodies + " old bodies"
                                        : "context nearing the model limit"),
                        session.parentContext);
                if (session.compactor.preventiveNeeded(outboundMessage)) {
                    DirectSubagentCompactor.CommitResult committed =
                            session.compactor.compactAtBoundary(session.client,
                                    session.modelOverride,
                                    "Free context before the next subagent step");
                    if (committed.committed()) {
                        if (session.budget != null) session.budget.relaxAfterContextReset();
                        if (session.ledger != null && session.ledger.usable()) {
                            session.ledger.rewrite(session.compactor.committedProjection());
                            session.ledgerFlushed =
                                    session.compactor.committedProjection().size();
                        }
                        emitActivity(session.id, "compacted",
                                renderer.renderCompactionNotice(
                                        committed.tokensBefore(), committed.tokensAfter()),
                                session.parentContext);
                    }
                }
            }
            // The pending outbound participates in overflow handling, but a rejected
            // request must not keep it in the projection: failed requests commit no
            // client history, and the retry re-sends the message exactly once.
            int requestStart = session.compactor.markRequestStart();
            session.compactor.appendUser(outboundMessage);
            session.telemetry.beginRequest();
            long requestStartNanos = System.nanoTime();
            // A limit that tripped in the previous turn was handled above; this turn starts clean.
            session.budgetInterruptRequested = false;
            session.requestStartNanos = requestStartNanos;
            DirectLlmClient.StreamResult result;
            try {
                result = session.client.streamChat(
                        outboundMessage, session.systemPrompt + "\n\n" + session.supervision.systemPrompt()
                                + (session.reportToolOffered ? "\n\n" + SubagentReportGate.GUIDANCE : ""),
                        toolDefinitions,
                        pendingToolResults, session.modelOverride);
            } finally {
                session.requestStartNanos = 0;
            }
            // Active runtime = model-turn time only: tools run after streamChat returns, so
            // their execution (and any idle wait for follow-ups) is never charged here.
            if (session.budget != null) {
                session.budget.recordActiveTime((System.nanoTime() - requestStartNanos) / 1_000_000L);
                // Persist per turn, not only at run end: a crashed run must not hand its
                // resume a lower total than it actually spent.
                if (session.ledger != null) saveBudgetUsage(objectMapper, session.ledger.file(), session.budget);
            }
            session.compactor.recordReportedTokens(result.contextInputTokens());
            // E1 context ceiling: HTTP routes (Anthropic, chat completions, Responses, Pi)
            // never fire onContextUsage, so the settled request context feeds the budget here
            // for every route. Context = input + cache reads + cache writes of the last request.
            long requestContext = result.contextInputTokens();
            if (session.budget != null && requestContext > 0) session.budget.recordContext(requestContext);
            if (loopDetector.isTerminated() && !session.cancelled.get()
                    && !session.parentContext.isAborted()) {
                session.compactor.appendAssistant(result.text);
                throw stopLoop(session, loopDetector);
            }
            if (result.cancelled && session.budgetInterruptRequested
                    && !session.cancelled.get() && !session.parentContext.isAborted()) {
                // Stopped at a limit mid-turn, not aborted: the provider session already holds
                // what the turn did, so the projection keeps it too, and the loop top hands the
                // child its checkpoint notice and report-only turn.
                session.budgetInterruptRequested = false;
                session.compactor.appendAssistant(result.text);
                session.compactor.commitThroughPendingOutbound();
                flushLedger(session);
                if (result.text != null && !result.text.isEmpty()) {
                    if (fullResponse.length() > 0) fullResponse.append('\n');
                    fullResponse.append(result.text);
                }
                emitActivity(session.id, "budget checkpoint",
                        renderer.renderSubagentStatus(session.label, !session.budgetCheckpointAnnounced
                                ? "limit reached mid-turn; interrupted, asking for the final report"
                                : session.reportPostedSinceCheckpoint
                                ? "final progress report posted; ending the turn before its closing answer"
                                : "report turn used a non-report tool; interrupted"),
                        session.parentContext);
                pendingToolResults = null;
                currentMessage = session.budgetCheckpointAnnounced
                        || session.budget.state().ordinal() < SubagentBudget.State.CHECKPOINT.ordinal()
                        ? checkpointMessage(session) : null;
                continue;
            }
            if (result.cancelled || session.cancelled.get()
                    || session.parentContext.isAborted()) {
                session.compactor.rollbackTo(requestStart);
                notifyStatus(session.id, "aborted");
                emitActivity(session.id, "aborted",
                        renderer.renderSubagentError(session.label, "Aborted"),
                        session.parentContext);
                return fullResponse + "\n[Subagent aborted]";
            }

            // Provider context-window rejection: the failed request committed no
            // history, so a Tier-2 rewrite plus a same-turn retry cannot duplicate
            // anything. Each recovery must strictly shrink the history (the compactor
            // refuses to commit otherwise), and a per-session cap bounds the worst case.
            if (result.canRetryAfterContextOverflow()) {
                session.compactor.rollbackTo(requestStart);
                if (session.overflowRecoveryCount.incrementAndGet()
                        > MAX_OVERFLOW_RECOVERIES) {
                    notifyStatus(session.id, "failed · context overflow");
                    emitActivity(session.id, "failed · context overflow",
                            renderer.renderSubagentError(session.label,
                                    "Context still exceeded after compaction"),
                            session.parentContext);
                    throw new IllegalStateException(
                            "Subagent context exceeded the model window after compaction");
                }
                DirectSubagentCompactor.CommitResult committed =
                        session.compactor.compactAtBoundary(session.client,
                                session.modelOverride,
                                "Recover from a provider context-window rejection");
                emitActivity(session.id, "compacting",
                        renderer.renderSubagentStatus(session.label,
                                committed.committed()
                                        ? "provider rejected the request as too long; compacted child context"
                                        : "provider rejected the request as too long; no reduction possible: "
                                                + committed.rejection()),
                        session.parentContext);
                if (!committed.committed()) {
                    throw new IllegalStateException(
                            "Subagent history cannot be reduced below the provider context limit: "
                                    + committed.rejection());
                }
                if (session.ledger != null && session.ledger.usable()) {
                    session.ledger.rewrite(session.compactor.committedProjection());
                    session.ledgerFlushed = session.compactor.committedProjection().size();
                }
                continue;
            }

            if (result.failed) {
                session.compactor.rollbackTo(requestStart);
                String reason = result.failureMessage != null && !result.failureMessage.isBlank()
                        ? result.failureMessage : result.text;
                if (failover.tryFailover(result.failureKind, reason, result.isReplaySafe())) {
                    // The rejected tail was never committed. Completed local tools,
                    // however, must cross the provider boundary as results, not be
                    // executed again or replaced by replay's dangling-call repairs.
                    var history = new ArrayList<>(session.compactor.committedProjection());
                    if (pendingToolResults != null) {
                        for (var tool : pendingToolResults) {
                            history.add(CompactionService.ConversationEntry.toolResult(
                                    tool.name, tool.callId, tool.output));
                        }
                    }
                    session.compactor.restore(session.client, session.modelOverride, history, true);
                    pendingToolResults = null;
                    flushLedger(session);
                    continue;
                }
                throw new ProviderRequestFailedException("Subagent provider request failed: "
                        + (reason == null || reason.isBlank() ? result.failureKind : reason), result.failureKind);
            }

            // Accepted response: the adapter has committed the previous pending tool
            // results, the outbound user message, and this response to the history.
            session.compactor.appendAssistant(result.text);
            session.compactor.commitThroughPendingOutbound();
            flushLedger(session);
            if (result.text != null && !result.text.isEmpty()) {
                if (fullResponse.length() > 0) fullResponse.append('\n');
                fullResponse.append(result.text);
                // Streaming chunks are already retained through onSubagentOutput.
                emitActivity(session.id, "responding",
                        "", session.parentContext);
            }

            if (result.toolCalls.isEmpty()) {
                if (loopDetector.afterAssistantText(result.text).shouldStopTurn()) {
                    throw stopLoop(session, loopDetector);
                }
                // Exit gate: hold the exit until the child posts its progress report. The
                // answer so far is kept; the reminder turn only adds the report.
                if (session.reportToolOffered && !session.reportPosted && session.followUps.isEmpty()
                        && session.reportReminders < SubagentReportGate.MAX_REMINDERS) {
                    session.reportReminders++;
                    emitActivity(session.id, "exit gate", renderer.renderSubagentStatus(session.label,
                            "no progress report yet; asking for one"), session.parentContext);
                    currentMessage = SubagentReportGate.reminder(null);
                    pendingToolResults = null;
                    continue;
                }
                String correction = session.supervision.beforeCompletion(fullResponse.toString());
                if (correction != null) {
                    fullResponse.setLength(0);
                    currentMessage = "[Child supervision correction]\n" + correction;
                    pendingToolResults = null;
                    continue;
                }
                String followUp = session.followUps.poll();
                if (followUp == null) break;
                session.supervision.end();
                session.supervision.begin(followUp, session.id);
                loopDetector.reset();
                fullResponse.setLength(0);
                currentMessage = followUp;
                pendingToolResults = null;
                continue;
            }

            // Mirror the assistant tool-call envelope this response just committed,
            // then advance the committed mark before execution appends results.
            for (ToolCallOutput tc : result.toolCalls) {
                session.compactor.appendToolCall(tc.name, tc.id,
                        tc.arguments == null ? null : tc.arguments.toString());
            }
            session.compactor.commitThroughPendingOutbound();
            flushLedger(session);

            session.supervision.beginToolBatch();
            List<ToolCallResultInput> toolResults = new ArrayList<>();
            for (ToolCallOutput tc : result.toolCalls) {
                if (loopDetector.isTerminated()) {
                    String skipped = "Not executed: " + loopDetector.stopNotice();
                    session.compactor.appendToolResult(tc.name, tc.id, skipped);
                    session.transcript.toolComplete(tc.id, skipped, true);
                    toolResults.add(new ToolCallResultInput(tc.id, tc.name, skipped, true));
                    continue;
                }
                if (session.cancelled.get() || session.parentContext.isAborted()) {
                    notifyStatus(session.id, "aborted");
                    break;
                }
                String rawInput = tc.arguments == null ? "" : tc.arguments.toString();
                session.telemetry.tool();
                publishMetadata(session);
                session.transcript.toolStart(tc.id, tc.name, rawInput);
                String callSummary = TerminalRenderer.summarizeToolCall(tc.name, rawInput, 88);
                emitActivity(session.id, callSummary + " …",
                        renderer.renderToolCallStart(tc.name, rawInput), session.parentContext);
                if (budgetCheckpoint && !SubagentBudget.isCheckpointTool(tc.name)) {
                    String refusal = "Not executed: budget checkpoint active — only write/edit/progress "
                            + "are permitted until the final progress report is posted. "
                            + session.budget.checkpointNotice();
                    session.compactor.appendToolResult(tc.name, tc.id, refusal);
                    session.transcript.toolComplete(tc.id, refusal, true);
                    toolResults.add(new ToolCallResultInput(tc.id, tc.name, refusal, true));
                    emitActivity(session.id, callSummary + " ✗ budget checkpoint",
                            renderer.renderSubagentToolCall(tc.name, rawInput, ToolResult.error(refusal)),
                            session.parentContext);
                    continue;
                }
                String mailRefusal = mailboxMandate(session.id, tc.name, rawInput);
                if (mailRefusal != null) {
                    session.compactor.appendToolResult(tc.name, tc.id, mailRefusal);
                    session.transcript.toolComplete(tc.id, mailRefusal, true);
                    toolResults.add(new ToolCallResultInput(tc.id, tc.name, mailRefusal, true));
                    emitActivity(session.id, callSummary + " ✗ mailbox has pending messages",
                            renderer.renderSubagentToolCall(tc.name, rawInput, ToolResult.error(mailRefusal)),
                            session.parentContext);
                    continue;
                }
                EnforcerToolCallDecision failedEditDecision = session.failedEditTracker.evaluate(
                        tc.name, rawInput, session.parentContext.getWorkingDirectory());
                if (failedEditDecision != null) {
                    String failedEditRefusal = "Not executed: " + failedEditDecision.blockMessage()
                            + "\n" + failedEditDecision.getCorrectionPrompt();
                    session.compactor.appendToolResult(tc.name, tc.id, failedEditRefusal);
                    session.transcript.toolComplete(tc.id, failedEditRefusal, true);
                    toolResults.add(new ToolCallResultInput(tc.id, tc.name, failedEditRefusal, true));
                    emitActivity(session.id, callSummary + " ✗ pending failed edit must be applied first",
                            renderer.renderSubagentToolCall(tc.name, rawInput, ToolResult.error(failedEditRefusal)),
                            session.parentContext);
                    continue;
                }
                ToolContext subContext = new ToolContext(
                        session.id,
                        session.agent,
                        permissionService,
                        session.parentContext.getWorkingDirectory(),
                        toolRegistry
                );
                subContext.markSupervisedChild();
                // activate_tools acts on this worker's own surface, never the parent's.
                subContext.setToolSurface(session.toolSurface);
                subContext.bindWorkflow(session.workflow);
                // Sibling subagents share the parent's coordination session; their own id
                // scopes edit-lock ownership so they arbitrate against each other.
                subContext.setCoordinationAgent(session.id);
                subContext.bindCoordinator(session.parentContext.getCoordinator());
                // Reports go to the orchestrator's log, tagged with this run.
                subContext.bindProgressReport(ProgressTool.reportSessionFor(session.parentContext), session.id);
                subContext.linkAbortCheck(
                        () -> session.cancelled.get() || session.parentContext.isAborted());
                subContext.setOutputConsumer(session.parentContext.getOutputConsumer());

                var executedArguments = new java.util.concurrent.atomic.AtomicReference<>(tc.arguments);
                try {
                    session.activeToolContext = subContext;
                    ToolResult toolResult = session.supervision.execute(
                            tc.name, tc.arguments, fullResponse.toString(), subContext,
                            (tool, arguments, context) -> {
                                executedArguments.set(arguments.deepCopy());
                                return executeChildToolInterruptibly(session, tool, arguments, context);
                            });
                    loopDetector.afterToolResult(tc.name, executedArguments.get(),
                            toolResult.getOutput(), toolResult.isError());
                    session.failedEditTracker.observeToolResult(tc.name, executedArguments.get(),
                            toolResult, session.parentContext.getWorkingDirectory());
                    session.breakdown.recordTool(tc.name, String.valueOf(executedArguments.get()),
                            toolResult.getOutput(), toolResult.isError());
                    if (!toolResult.isError() && SubagentReportGate.isReportPost(tc.name, executedArguments.get())) {
                        session.reportPosted = true;
                        if (session.budgetCheckpointAnnounced) session.reportPostedSinceCheckpoint = true;
                    }
                    String outcome = TerminalRenderer.summarizeToolResult(toolResult, 72);
                    emitActivity(session.id,
                            callSummary + (toolResult.isError() ? " ✗ " : " ✓ ") + outcome,
                            renderer.renderSubagentToolCall(tc.name, rawInput, toolResult),
                            session.parentContext);

                    // Match main chat's UTF-8/line budget and preserve the full
                    // result on disk instead of silently discarding the tail.
                    String output = childExecutionOutput(tc.arguments, executedArguments.get(),
                            outputTruncator.truncate(toolResult.getOutput(), tc.name).getOutput());

                    session.compactor.appendToolResult(tc.name, tc.id, output);
                    session.transcript.toolComplete(tc.id, output, toolResult.isError());
                    // Not flushed here: a tool result rides the next request and only
                    // becomes committed wire history at the next commit point, where
                    // the ledger delta-append picks it up.

                    toolResults.add(new ToolCallResultInput(
                            tc.id, tc.name, output, toolResult.isError()));
                } catch (DirectSubagentSupervision.SupervisionFailure failure) {
                    session.compactor.appendToolResult(tc.name, tc.id,
                            "Error: " + failure.getMessage());
                    throw failure;
                } catch (ToolExecutionException e) {
                    loopDetector.afterToolResult(tc.name, executedArguments.get(), "Error: " + e.getMessage(), true);
                    session.breakdown.recordTool(tc.name, String.valueOf(executedArguments.get()),
                            "Error: " + e.getMessage(), true);
                    String output = childExecutionOutput(tc.arguments, executedArguments.get(), "Error: " + e.getMessage());
                    session.compactor.appendToolResult(tc.name, tc.id, output);
                    session.transcript.toolComplete(tc.id, output, true);
                    ToolResult failed = ToolResult.error(e.getMessage());
                    emitActivity(session.id, callSummary + " ✗ "
                                    + TerminalRenderer.truncatePreview(e.getMessage(), 72),
                            renderer.renderSubagentToolCall(tc.name, rawInput, failed),
                            session.parentContext);
                    toolResults.add(new ToolCallResultInput(
                            tc.id, tc.name, output, true));
                } catch (Throwable unexpectedToolFailure) {
                    // Same contract as the main loop: an uncaught LinkageError must not
                    // unwind the subagent turn silently — surface it as a tool error.
                    String failure = AgenticChatLoop.describeThrowable(unexpectedToolFailure);
                    loopDetector.afterToolResult(tc.name, executedArguments.get(), "Error: " + failure, true);
                    String output = childExecutionOutput(tc.arguments, executedArguments.get(), "Error: " + failure);
                    session.compactor.appendToolResult(tc.name, tc.id, output);
                    session.transcript.toolComplete(tc.id, output, true);
                    ToolResult failed = ToolResult.error(failure);
                    emitActivity(session.id, callSummary + " ✗ "
                                    + TerminalRenderer.truncatePreview(failure, 72),
                            renderer.renderSubagentToolCall(tc.name, rawInput, failed),
                            session.parentContext);
                    toolResults.add(new ToolCallResultInput(
                            tc.id, tc.name, output, true));
                } finally {
                    session.activeToolContext = null;
                }
            }

            if (loopDetector.isTerminated()) throw stopLoop(session, loopDetector);
            pendingToolResults = toolResults;
            currentMessage = null;
        }

        long durationMs = System.currentTimeMillis() - startTime;
        String finalResult = fullResponse.toString().trim();

        if (session.cancelled.get() || session.parentContext.isAborted()
                || !session.terminalClaimed.compareAndSet(false, true)) {
            notifyStatus(session.id, "aborted");
            return finalResult + "\n[Subagent aborted]";
        }

        notifyStatus(session.id, "completed");
        emitActivity(session.id, "completed",
                renderer.renderSubagentComplete(session.label, durationMs),
                session.parentContext);

        String reported = finalResult.isEmpty() ? "(subagent returned empty response)" : finalResult;
        // E1 termination markers: the orchestrator learns the session ended at its budget
        // and whether a report is available to continue from.
        if (budgetStopped) {
            String marker = session.budget.resultMarker(false, session.breakdown.lastEvent());
            session.breakdown.stopped(marker);
            session.breakdown.save();
            return reported + "\n\n" + marker;
        }
        if (session.budget != null
                && session.budget.state().ordinal() >= SubagentBudget.State.CHECKPOINT.ordinal()
                && session.reportPosted) {
            String marker = session.budget.resultMarker(true, session.breakdown.lastEvent());
            session.breakdown.stopped(marker);
            session.breakdown.save();
            return reported + "\n\n" + marker;
        }
        session.breakdown.save();
        // Kept despite a failed review, but never passed off as a reviewed answer.
        String unreviewed = session.supervision.unreviewedReason();
        if (unreviewed == null) return reported;
        session.transcript.message("metadata", "Accepted without completion review: " + unreviewed);
        return reported + "\n\n[Accepted without child completion review: " + unreviewed + "]";
    }

    private static String childExecutionOutput(JsonNode requested, JsonNode executed, String output) {
        if (java.util.Objects.equals(requested, executed)
                || (requested == null && executed != null && executed.isObject() && executed.isEmpty())) return output;
        return "Arguments rewritten by child supervision before execution: " + executed + "\n" + output;
    }

    /** Match main chat's cancellation boundary even for a tool which swallows interrupts. */
    private ToolResult executeChildToolInterruptibly(DirectSession session, CliTool tool,
            JsonNode arguments, ToolContext context) throws ToolExecutionException {
        // An admitted product mutation retains ownership until it really settles.
        if (toolRegistry.isProductMode()) {
            return tool.execute(arguments, context);
        }
        var execution = new java.util.concurrent.FutureTask<ToolResult>(sessionContext.wrapCallable(
                () -> tool.execute(arguments, context)));
        Thread worker = new Thread(execution, "subagent-tool-" + session.id);
        worker.setDaemon(true);
        worker.start();
        try {
            while (true) {
                if (session.cancelled.get() || session.parentContext.isAborted()) {
                    throw new InterruptedException("Subagent aborted");
                }
                try {
                    return execution.get(100, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException waiting) {
                    // Long productive tools have no arbitrary deadline; cancellation
                    // must still release the turn owner without joining the delegate.
                }
            }
        } catch (InterruptedException interrupted) {
            context.abort();
            context.setOutputConsumer(ignored -> { });
            execution.cancel(true);
            Thread.currentThread().interrupt();
            throw new ToolExecutionException("Subagent aborted", interrupted);
        } catch (java.util.concurrent.ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof ToolExecutionException toolFailure) throw toolFailure;
            if (cause instanceof RuntimeException runtimeFailure) throw runtimeFailure;
            if (cause instanceof Error error) throw error;
            throw new ToolExecutionException(AgenticChatLoop.describeThrowable(cause), cause);
        }
    }

    private IllegalStateException stopLoop(DirectSession session, LoopDetector detector) {
        session.compactor.appendAssistant("[" + detector.stopNotice() + "]");
        // No further request will submit the last results. Close the envelope
        // locally so retained/resumable children remain protocol-valid.
        session.compactor.commitThroughPendingOutbound();
        session.compactor.restore(session.client, session.modelOverride,
                session.compactor.committedProjection());
        flushLedger(session);
        return new IllegalStateException(detector.stopNotice());
    }

    @Override
    public boolean sendMessage(String subagentId, String message) {
        DirectSession session = sessions.get(subagentId);
        if (session == null || !canSendMessage(subagentId)
                || message == null || message.isBlank() || session.followUps.size() >= 64) return false;
        session.lastTouched = System.currentTimeMillis();
        session.followUps.add(message.strip());
        emitActivity(session.id, "follow-up queued", "\n  You › " + message.strip(),
                session.parentContext);
        startQueuedRun(session);
        return true;
    }

    @Override
    public boolean canSendMessage(String subagentId) {
        DirectSession session = sessions.get(subagentId);
        return session != null && !session.cancelled.get() && !session.parentContext.isAborted();
    }

    @Override
    public boolean hasPendingWork(String subagentId) {
        DirectSession session = sessions.get(subagentId);
        return session != null && (session.running.get() || !session.followUps.isEmpty());
    }

    @Override
    public ai.kompile.cli.main.chat.render.SubagentTranscript transcriptOf(String subagentId) {
        DirectSession session = sessions.get(subagentId);
        return session == null ? null : session.transcript;
    }

    @Override
    public boolean canCancel(String subagentId) {
        DirectSession session = sessions.get(subagentId);
        return session != null && session.running.get()
                && !session.terminalClaimed.get() && !session.cancelled.get();
    }

    @Override
    public boolean cancel(String subagentId) {
        DirectSession session = sessions.get(subagentId);
        if (session == null || !session.running.get()
                || !session.terminalClaimed.compareAndSet(false, true)) return false;
        session.cancelled.set(true);
        session.followUps.clear();
        ToolContext activeTool = session.activeToolContext;
        if (activeTool != null) activeTool.abort();
        notifyStatus(session.id, "cancelling");
        emitActivity(session.id, "cancelling",
                renderer.renderSubagentError(session.label, "Cancelled by user"),
                session.parentContext);
        Thread owner = session.ownerThread;
        if (owner != null && owner != Thread.currentThread()) owner.interrupt();
        return true;
    }

    private void finishRun(DirectSession session) {
        session.lastTouched = System.currentTimeMillis();
        session.ownerThread = null;
        // E1.3: a resumable run's running total outlives the run, so a resume carries it.
        if (session.ledger != null && session.budget != null) {
            saveBudgetUsage(objectMapper, session.ledger.file(), session.budget);
        }
        if (session.ledger != null) session.ledger.close();
        if (session.cancelled.get()) Thread.interrupted();
        // The run is over (completed, failed or cancelled): free every edit lock it took
        // under its coordination identity now, before anyone is told it ended. A later
        // follow-up run re-registers what it needs.
        EditCoordinatorTool.releaseAgentLocks(toolRegistry, session.id);
        // Off the bus until a follow-up or resume; mail sent meanwhile waits in its mailbox.
        CoordinationStateManager coordinator = EditCoordinatorTool.coordinatorOf(toolRegistry);
        if (coordinator != null) coordinator.deregisterHostedAgent(session.id);
        try {
            sampleSubagentQuota(session, session.usageJournal, true);
            finishStream(session);
            session.transcript.finish();
            if (lifecycleListener != null) lifecycleListener.onSubagentEnd(session.id);
        } catch (RuntimeException observerFailure) {
            System.err.println("Warning: Subagent completion observer failed: " + observerFailure.getMessage());
        }
        if (session.admission != null) session.admission.close();
        session.running.set(false);
        if (session.cancelled.get()) {
            session.followUps.clear();
            sessions.remove(session.id, session);
        } else {
            startQueuedRun(session);
        }
    }

    /**
     * Put the run on the coordination bus under the subagent's own id, so mail addressed to
     * it lands in a mailbox it reads (see {@link #mailboxMandate}) instead of nowhere.
     */
    private void joinCoordination(DirectSession session, String task) {
        CoordinationStateManager coordinator = EditCoordinatorTool.coordinatorOf(toolRegistry);
        if (coordinator == null) return;
        coordinator.registerHostedAgent(session.id, StringUtils.truncate(task, 200),
                session.agent.getName(), 1);
    }

    /**
     * The refusal for a child tool call while the subagent's OWN mailbox holds unhandled mail,
     * or null. Same rule as the main chat loop, against the subagent's mailbox — never its
     * parent's, which only the parent may read and answer.
     */
    String mailboxMandate(String subagentId, String toolName, String rawInput) {
        EnforcerToolCallDecision mandate = CoordinationMessageMandate.evaluate(
                toolName, rawInput, EditCoordinatorTool.coordinatorOf(toolRegistry), subagentId);
        return mandate == null ? null
                : "Not executed: " + mandate.blockMessage() + "\n" + mandate.getCorrectionPrompt();
    }

    private void startQueuedRun(DirectSession session) {
        if (session.cancelled.get() || session.followUps.isEmpty()
                || !session.running.compareAndSet(false, true)) return;
        session.terminalClaimed.set(false);
        String first = session.followUps.poll();
        // The invocation that queued the follow-up (a send_message call, or the run that just
        // ended) owns its model usage; the worker thread would otherwise see no scope.
        ModelUsageScope.Handle usageScope = ModelUsageScope.current();
        Thread worker = new Thread(ModelUsageScope.bind(usageScope, sessionContext.wrap(() -> {
            session.ownerThread = Thread.currentThread();
            joinCoordination(session, first);
            try {
                String result;
                try (SubagentAdmission.Lease admission = SubagentAdmission.acquire(session.provider, session.modelOverride,
                        session.parentSessionId)) {
                    session.admission = admission;
                    if (lifecycleListener != null) {
                        lifecycleListener.onSubagentStart(session.id, session.label, "Interactive follow-up");
                        publishMetadata(session);
                    }
                    session.transcript.reactivate();
                    if (session.ledger != null && session.ledger.usable()) {
                        session.ledger.open();
                        var restored = SubagentLedger.read(session.ledger.file(), objectMapper);
                        if (restored.isEmpty()) throw new IllegalStateException("Subagent history is no longer available: " + session.id);
                        session.compactor.restore(session.client, session.modelOverride, restored);
        session.ledgerFlushed = restored.size();
                    }
                    result = runConversation(session, first, System.currentTimeMillis());
                } catch (Exception e) {
                    result = "Subagent follow-up failed: " + AgenticChatLoop.describeThrowable(e);
                    notifyStatus(session.id, "failed · " + e.getClass().getSimpleName());
                    emitActivity(session.id, "failed · " + e.getClass().getSimpleName(),
                            renderer.renderSubagentError(session.label, e.getMessage()),
                            session.parentContext);
                }
                // Publish before releasing ownership: a live host must not observe
                // an idle child and terminate before its completion is delivered.
                var listener = asyncCompletionListener;
                if (listener != null) listener.accept(session.id, session.cancelled.get()
                        ? "Subagent follow-up cancelled." : result);
            } finally {
                finishRun(session);
            }
        })), "subagent-followup-" + session.id);
        worker.setDaemon(true);
        worker.start();
    }

    /** Release retained provider clients when a one-shot harness no longer owns any children. */
    @Override
    public void close() {
        for (DirectSession session : sessions.values()) {
            cancel(session.id);
            session.client.close();
        }
        sessions.clear();
    }

    private void trimSessions() {
        if (sessions.size() <= MAX_RETAINED_SESSIONS) return;
        sessions.values().stream()
                .filter(session -> !session.running.get())
                .sorted(Comparator.comparingLong(session -> session.lastTouched))
                .limit(Math.max(0, sessions.size() - MAX_RETAINED_SESSIONS))
                .map(session -> session.id)
                .toList()
                .forEach(sessions::remove);
    }

    /** Capture local policy intent without provisioning a standalone policy reviewer. */
    static DirectSubagentSupervision.Contract standaloneContract(
            ai.kompile.cli.main.chat.workflow.WorkflowController.ChildContract workflow,
            String prompt, ToolContext parent, boolean enabled) {
        var config = ai.kompile.cli.main.chat.enforcer.EnforcerConfig.load(parent.getWorkingDirectory());
        boolean required = enabled && (config == null
                ? ai.kompile.cli.main.chat.enforcer.EnforcerConfig.exists(parent.getWorkingDirectory())
                : config.isEnforcementEnabled());
        // No backend is launched for standalone callers. Requested policy without a captured
        // reviewer is explicitly unavailable, not silently disabled.
        return new DirectSubagentSupervision.Contract(workflow, prompt, null, null, null,
                required, config == null ? 3 : config.getMaxCorrections()).withCeiling(parent);
    }

    /**
     * A worker's tools for its next request: the dispatcher's preload set (plus
     * activate_tools) and whatever groups the worker activated since, from the session's own
     * surface so the parent chat's tools never change. Every other tool costs nothing until
     * the worker loads it.
     */
    ArrayNode directToolDefinitionsFor(DirectSession session) {
        if (session.toolSurface == null) {
            session.toolSurface = toolRegistry.newWorkerToolSurface(session.agent, session.preloadTools);
        }
        return toolRegistry.buildProgressiveDirectToolDefinitions(session.agent, session.toolSurface);
    }

    /** Provider-neutral schema consumed by every DirectLlmClient adapter. */
    ArrayNode directToolDefinitionsFor(AgentConfig agent) {
        // Provider adapters translate this top-level name/inputSchema shape to Responses,
        // Chat Completions, Anthropic, or Pi. The nested MCP/function shape is not accepted here.
        if (usesProgressiveToolLoading()) {
            toolRegistry.prepareProgressiveTools(agent);
            return toolRegistry.buildProgressiveDirectToolDefinitions(agent);
        }
        return toolRegistry.buildDirectToolDefinitions(agent);
    }

    private boolean usesProgressiveToolLoading() {
        String configured = System.getProperty("kompile.chat.progressiveTools");
        if (configured != null && !configured.isBlank()) {
            return Boolean.parseBoolean(configured);
        }
        return chatConfig != null && chatConfig.isKompileLocalServing();
    }

    private void notifyStatus(String subagentId, String status) {
        if (lifecycleListener != null) {
            lifecycleListener.onSubagentStatus(subagentId, status);
        }
    }

    private void emitActivity(String subagentId, String summary, String detail,
                              ToolContext parentContext) {
        DirectSession session = sessions.get(subagentId);
        if (session != null) finishStream(session);
        if (lifecycleListener != null) {
            lifecycleListener.onSubagentActivity(subagentId, summary, detail);
        } else {
            parentContext.emitOutput(detail);
        }
    }

    private void publishMetadata(DirectSession session) {
        if (session.budget != null && session.budget.hasLimits()) {
            session.telemetry.put("budget_state", session.budget.state().name());
            session.telemetry.put("budget_pct", Integer.toString(session.budget.budgetPercent()));
            if (session.budget.activeTimeLimitMillis() > 0) {
                session.telemetry.put("time_limit_min",
                        Long.toString(session.budget.activeTimeLimitMillis() / 60_000L));
            }
        }
        // Model-turn time is shown whether or not a time limit is set.
        if (session.budget != null && session.budget.activeMillis() > 0) {
            session.telemetry.put("active_ms", Long.toString(session.budget.activeMillis()));
        }
        LifecycleListener listener = lifecycleListener;
        if (listener != null) listener.onSubagentMetadata(session.id, session.telemetry.snapshot());
    }

    /**
     * The run's project token journal, opened on its first usage report so the parent session
     * and route are known. Its runtime clock is the budget's model-turn time plus the request
     * in flight (usage arrives before the request is charged to the budget).
     */
    private static SubagentUsageJournal usageJournal(DirectSession session) {
        SubagentUsageJournal journal = session.usageJournal;
        if (journal == null) {
            synchronized (DirectSubagentRunner.class) {
                journal = session.usageJournal;
                if (journal == null) {
                    Path project = session.parentContext == null ? null : session.parentContext.getWorkingDirectory();
                    // An MCP task's worker rolls up under the chat that asked for the task.
                    String usageParent = session.parentContext == null
                            || session.parentContext.getUsageParentSessionId() == null
                            ? session.parentSessionId : session.parentContext.getUsageParentSessionId();
                    journal = SubagentUsageJournal.open(session.id, usageParent, project,
                            session.agent.getName(), session.provider, servedModel(session),
                            () -> activeMillisNow(session), session.journalBaselineMillis);
                    session.usageJournal = journal;
                }
            }
        }
        if (journal != null) {
            journal.route(session.provider, servedModel(session));
            journal.requested(requestedModel(session));
            sampleSubagentQuota(session, journal, false);
        }
        return journal;
    }

    /**
     * Samples the subagent's quota route at first usage, on any route/credential switch, periodically
     * during long runs ({@link QuotaSampler#SPACING}), and when the run completes. {@link QuotaSampler}
     * enforces per-vendor and per-account cross-process spacing and 429 backoff.
     */
    private static void sampleSubagentQuota(DirectSession session, SubagentUsageJournal journal, boolean onComplete) {
        ChatConfig config = session.config;
        if (config == null || journal == null) return;
        String credential;
        try {
            credential = java.util.Objects.toString(config.effectiveCredentialName(), "");
        } catch (RuntimeException unresolved) {
            credential = "";
        }
        String route = session.provider + "|" + config.getAuthenticationMethod() + "|" + credential
                + "|" + requestedModel(session);
        Instant now = Instant.now();
        boolean routeChanged = !route.equals(session.quotaSampledRoute);
        Instant last = session.quotaSampledAt;
        if (!routeChanged && last != null && now.isBefore(last.plus(QuotaSampler.SPACING))) return;
        if (onComplete && !routeChanged && last == null) return;
        session.quotaSampledRoute = route;
        session.quotaSampledAt = now;
        QuotaSampler.sample(config, journal::account);
    }

    /**
     * The model serving the child: the one the provider says served its last request, else the one
     * asked for. A requested alias (Claude Code's {@code default}) is not a model to price or fit.
     */
    private static String servedModel(DirectSession session) {
        String reported = session.reportedModel;
        return reported != null && !reported.isBlank() ? reported : requestedModel(session);
    }

    /** The model the child was asked to run on: its override, else its own (isolated) config's model. */
    private static String requestedModel(DirectSession session) {
        String override = session.modelOverride;
        if (override != null && !override.isBlank()) return override;
        return session.config == null ? null : session.config.getModel();
    }

    /**
     * Prices one request on its route into the run's cost budget. A route the catalog cannot
     * price never moves the cost limit, so a run with a cost budget there is told once that the
     * cap cannot bind on this route. Only priced requests count toward the cost; a cost the
     * provider reported prices a request the catalog has no rule for.
     */
    private void priceForCostBudget(DirectSession session, long input, long output, long read, long creation,
                                    long write5m, long write1h, String source, Double vendorCost) {
        SubagentBudget budget = session.budget;
        String model = servedModel(session);
        Optional<ModelPriceCatalog.Cost> cost = ModelPriceCatalog.shared().price(session.provider, model, source,
                input, output, read, write5m, write1h, Math.max(0, creation - write5m - write1h));
        if (cost.isPresent()) {
            budget.recordRequestCost(cost.get().totalUsd());
        } else if (vendorCost != null) {
            budget.recordRequestCost(vendorCost);
        } else if (budget.costBudgetUsd() > 0 && !session.unpricedCostNoticed) {
            session.unpricedCostNoticed = true;
            emitActivity(session.id, "cost budget not enforced",
                    String.format(Locale.ROOT, "No price in the catalog for %s / %s (%s), so the $%.2f cost budget "
                            + "cannot be enforced on this route.", session.provider, model, source,
                            budget.costBudgetUsd()),
                    session.parentContext);
        }
    }

    /** Model-turn time so far, including the request still streaming. */
    static long activeMillisNow(DirectSession session) {
        SubagentBudget budget = session.budget;
        long settled = budget == null ? 0 : budget.activeMillis();
        long start = session.requestStartNanos;
        return settled + (start == 0 ? 0 : Math.max(0, (System.nanoTime() - start) / 1_000_000L));
    }

    /** The running-total sidecar beside a resumable run's ledger. */
    static Path budgetUsageFile(Path ledgerFile) {
        return ledgerFile.resolveSibling(ledgerFile.getFileName() + ".budget.json");
    }

    static void saveBudgetUsage(ObjectMapper objectMapper, Path ledgerFile, SubagentBudget budget) {
        if (ledgerFile == null) return;
        long[] usage = budget.usageSnapshot();
        Path target = budgetUsageFile(ledgerFile);
        try {
            Files.createDirectories(target.getParent());
            Path temp = Files.createTempFile(target.getParent(), "budget-", ".tmp");
            try {
                objectMapper.writeValue(temp.toFile(), Map.of("input", usage[0], "output", usage[1],
                        "cacheRead", usage[2], "cacheCreation", usage[3], "activeMillis", usage[4],
                        "costMicroUsd", usage[5]));
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException unwritable) {
            System.err.println("Warning: Subagent budget total not persisted: " + unwritable.getMessage());
        }
    }

    /** The persisted running total for a resumable run, or {@code null} when none was recorded. */
    static long[] loadBudgetUsage(ObjectMapper objectMapper, Path ledgerFile) {
        if (ledgerFile == null) return null;
        Path file = budgetUsageFile(ledgerFile);
        if (!Files.isRegularFile(file)) return null;
        try {
            JsonNode node = objectMapper.readTree(file.toFile());
            return new long[]{node.path("input").asLong(0), node.path("output").asLong(0),
                    node.path("cacheRead").asLong(0), node.path("cacheCreation").asLong(0),
                    node.path("activeMillis").asLong(0), node.path("costMicroUsd").asLong(0)};
        } catch (IOException | RuntimeException unreadable) {
            System.err.println("Warning: Subagent budget total unreadable: " + unreadable.getMessage());
            return null;
        }
    }

    /**
     * User-only budget grant ({@code /subagent-config refresh <id>}): drop the persisted
     * running totals so the subagent's next resume starts with a fresh token budget and
     * runtime. Returns whether totals were recorded. No dispatch parameter reaches this.
     */
    public static boolean grantFreshBudget(String sessionId) throws IOException {
        if (sessionId == null || !sessionId.strip().matches("subagent-[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Not a subagent id: " + sessionId
                    + " (expected subagent-…; see subagent_resume action=list)");
        }
        Path conversationsDir = KompileHome.homeDirectory()
                .toPath().resolve("conversations");
        return Files.deleteIfExists(
                budgetUsageFile(SubagentLedger.fileFor(conversationsDir, sessionId.strip())));
    }

    /** The launch-time system prompt sidecar beside a resumable run's ledger. */
    static Path systemPromptFile(Path ledgerFile) {
        return ledgerFile.resolveSibling(ledgerFile.getFileName() + ".system.txt");
    }

    static void saveSystemPrompt(Path ledgerFile, String systemPrompt) {
        if (ledgerFile == null || systemPrompt == null) return;
        Path target = systemPromptFile(ledgerFile);
        try {
            Files.createDirectories(target.getParent());
            Path temp = Files.createTempFile(target.getParent(), "system-", ".tmp");
            try {
                Files.writeString(temp, systemPrompt, StandardCharsets.UTF_8);
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException unwritable) {
            // The resume then rebuilds the prompt: correct, only colder on the provider cache.
            System.err.println("Warning: Subagent system prompt not persisted: " + unwritable.getMessage());
        }
    }

    /** The launch-time system prompt for a resumable run, or {@code null} when none was saved. */
    static String loadSystemPrompt(Path ledgerFile) {
        if (ledgerFile == null) return null;
        Path file = systemPromptFile(ledgerFile);
        if (!Files.isRegularFile(file)) return null;
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException unreadable) {
            System.err.println("Warning: Subagent system prompt unreadable: " + unreadable.getMessage());
            return null;
        }
    }

    private void wireTranscript(DirectSession session, ChatConfig config) {
        session.telemetry.put("model", config.getModel());
        session.telemetry.put("vendor", config.getProvider());
        session.telemetry.put("authentication", config.getAuthenticationMethod());
        session.telemetry.put("thinking", config.getThinking());
        session.client.setProviderActivityListener(new ProviderActivityListener() {
            private final Map<String, String> inputs = new ConcurrentHashMap<>();
            @Override
            public void onToolStart(String callId, String name, String input) {
                if (callId != null && input != null) inputs.put(callId, input);
                interruptIfNotReportTool(session, name);
                session.telemetry.tool();
                publishMetadata(session);
            }
            @Override
            public void onToolInput(String callId, String name, String input) {
                if (callId != null && input != null) inputs.put(callId, input);
            }
            @Override
            public void onToolComplete(String callId, String name, String output, int exitCode, boolean error) {
                String input = callId == null ? null : inputs.remove(callId);
                session.breakdown.recordTool(name, input, output, error);
                // The provider ran this tool itself, so the local post detection never sees it.
                if (!error && isProviderReportPost(name, input)) {
                    session.reportPosted = true;
                    if (session.budgetCheckpointAnnounced) {
                        session.reportPostedSinceCheckpoint = true;
                        // The report is the report-only turn's whole point: end the turn here
                        // rather than pay one more full-context request for a closing answer.
                        if (providerRunsTurn(session) && session.requestStartNanos != 0) {
                            session.budgetInterruptRequested = true;
                        }
                    }
                }
                LoopDetector.Verdict verdict = session.loopDetector.afterProviderToolResult(name, input, output, error);
                if (verdict.action() == LoopDetector.Action.WARN) {
                    emitActivity(session.id, "loop warning", verdict.notice(), session.parentContext);
                }
            }
            @Override
            public void onToolInputDelta(String delta) {
                session.telemetry.stream(delta);
                publishMetadata(session);
            }
            @Override
            public void onCacheWriteTtl(long cacheWrite5m, long cacheWrite1h) {
                session.pendingCacheWrite5m = Math.max(0, cacheWrite5m);
                session.pendingCacheWrite1h = Math.max(0, cacheWrite1h);
            }
            @Override
            public void onVendorCost(double usd) {
                if (Double.isFinite(usd) && usd >= 0) session.pendingVendorCost = usd;
            }
            @Override
            public void onPlanCharge(String billingSource, Double planAllowanceUsd) {
                session.pendingPlanCharge = TokenUsageJournal.PlanCharge.of(billingSource, planAllowanceUsd);
            }
            @Override
            public void onUsageAccount(String account) {
                SubagentUsageJournal journal = usageJournal(session);
                if (journal != null) journal.account(account);
            }
            @Override
            public void onServedModel(String model) {
                if (model != null && !model.isBlank()) session.reportedModel = model.strip();
            }
            @Override
            public void onTokenUsage(long input, long output, long read, long creation) {
                // The lifetimes the provider reported for this usage: taken once, by this usage.
                long write5m = session.pendingCacheWrite5m, write1h = session.pendingCacheWrite1h;
                session.pendingCacheWrite5m = 0;
                session.pendingCacheWrite1h = 0;
                Double vendorCost = session.pendingVendorCost;
                session.pendingVendorCost = null;
                TokenUsageJournal.PlanCharge planCharge = session.pendingPlanCharge;
                session.pendingPlanCharge = null;
                // Claude Code's route prices and journals as claude-code; every other route as kompile.
                String source = session.config != null && session.config.isClaudeCliNative()
                        ? "claude-code" : TokenUsageJournal.Detail.SOURCE_KOMPILE;
                session.telemetry.usage(input, output, read, creation);
                // Every direct route reports per request, which lets the budget project the
                // next request and stop before the one that would leave no room for the report.
                if (session.budget != null) {
                    session.budget.recordRequestUsage(input, output, read, creation);
                    priceForCostBudget(session, input, output, read, creation, write5m, write1h, source, vendorCost);
                }
                session.breakdown.recordRequest(input, output, read, creation, session.budget != null
                        ? session.budget.billedFor(input, output, read, creation)
                        : input + output + creation + 0.1 * read,
                        write5m, write1h, session.provider, servedModel(session), source);
                session.breakdown.save();
                if (session.overheadPending) {
                    // A fresh run's first request is the route's fixed startup overhead.
                    session.overheadPending = false;
                    SubagentOverheadFloor.shared().record(session.overheadRouteKey, input, output, read, creation);
                }
                interruptIfBudgetTripped(session);
                long defaultWrite = Math.max(0L, creation - write5m - write1h);
                String modelUsed = servedModel(session);
                Double eventCostUsd = ModelPriceCatalog.shared()
                        .price(session.provider, modelUsed, source, input, output, read, write5m, write1h, defaultWrite)
                        .map(ModelPriceCatalog.Cost::totalUsd)
                        .orElse(vendorCost);
                ModelUsageScope.capture(session.usageScope, session.provider, modelUsed,
                        input, output, read, creation, eventCostUsd);
                SubagentUsageJournal journal = usageJournal(session);
                if (journal != null) {
                    journal.record(input, output, read, creation, write5m, write1h, source, vendorCost, planCharge);
                }
                publishMetadata(session);
            }
            @Override
            public void onContextUsage(long inputTokens) {
                session.telemetry.put("context_tokens", Long.toString(inputTokens));
                if (session.budget != null) session.budget.recordContext(inputTokens);
                publishMetadata(session);
            }
        });
        session.client.setOutputConsumer(sessionContext.wrapConsumer(
                chunk -> emitStream(session, "assistant", chunk)));
        session.client.setThinkingConsumer(sessionContext.wrapConsumer(
                chunk -> emitStream(session, "thinking", chunk)));
    }

    /** Keep deltas intact and label reasoning in the child's transcript, not its result. */
    private void emitStream(DirectSession session, String kind, String chunk) {
        if (chunk == null || chunk.isEmpty()) return;
        synchronized (session) {
            session.telemetry.stream(chunk);
            publishMetadata(session);
            session.transcript.text(kind, chunk);
            if (!kind.equals(session.streamKind)) {
                if (!session.streamKind.isEmpty()) emitOutput(session.id, "\n");
                if (kind.equals("thinking")) emitOutput(session.id, renderer.dim("Thinking:\n"));
                else if (session.streamKind.equals("thinking")) emitOutput(session.id, "Assistant:\n");
                session.streamKind = kind;
            }
            emitOutput(session.id, kind.equals("thinking") ? renderer.dim(chunk) : chunk);
        }
    }

    private void finishStream(DirectSession session) {
        synchronized (session) {
            if (session.streamKind.isEmpty()) return;
            emitOutput(session.id, "\n");
            session.streamKind = "";
        }
    }

    private void emitOutput(String subagentId, String chunk) {
        LifecycleListener listener = lifecycleListener;
        if (listener != null) listener.onSubagentOutput(subagentId, chunk);
    }

}
