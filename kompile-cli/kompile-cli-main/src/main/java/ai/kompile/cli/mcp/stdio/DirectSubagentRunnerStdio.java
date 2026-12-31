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

package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.common.agent.acp.AgyAccountPolicy;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentLaunchDefaults;
import ai.kompile.cli.main.chat.agent.DirectSubagentRunner;
import ai.kompile.cli.main.chat.agent.DirectSubagentSupervision;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.agent.SubagentBudget;
import ai.kompile.cli.main.chat.agent.SubagentReportGate;
import ai.kompile.cli.main.chat.agent.SubagentSessionTally;
import ai.kompile.cli.main.chat.agent.SubagentUsageJournal;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.SubagentChatConfig;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import ai.kompile.cli.main.chat.config.SystemPromptManager;
import ai.kompile.cli.main.chat.config.VendorAgentRoutes;
import ai.kompile.cli.main.chat.mcp.McpBundleToolLoader;
import ai.kompile.cli.main.chat.config.KompileToolGuidance;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.skill.SkillsInjection;
import ai.kompile.cli.main.chat.workflow.WorkflowController;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.chat.tools.ProgressTool;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.mcp.McpHttpSubagentHost;
import ai.kompile.core.llm.ModelContextWindows;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs delegated MCP subagents through the same managed terminal runner used by
 * interactive passthrough sessions.
 * <p>
 * This class lives inside {@code kompile mcp-stdio}, where {@code System.out}
 * is the MCP JSON-RPC response pipe. Human-readable status goes to
 * {@code System.err}, while child output is captured through
 * {@link SubprocessAgentRunner#setOutputConsumer(java.util.function.Consumer)}.
 */
public class DirectSubagentRunnerStdio {

    private static final String RESET = "\033[0m";
    private static final String GREEN = "\033[32m";
    private static final String DIM = "\033[2m";
    private static final String RED = "\033[31m";
    private static final int SUMMARY_MAX_CHARS = 2000;

    /** Maximum subagent recursion depth before MCP tool injection is disabled. */
    private static final int MAX_SUBAGENT_DEPTH = 3;

    private final Path workDir;
    private final RoleManager roleManager;

    private volatile McpSessionTracker sessionTracker;
    private volatile SkillsInjection skillsInjection;
    private volatile SystemPromptManager systemPromptManager;
    private volatile Map<String, String> baseEnvironment = Map.of();
    private volatile Map<String, String> extraEnvironment = Map.of();
    private volatile String lastTaskId;
    private volatile String lastChildSessionId;
    /** E1 budget built in runSubagent for the managed path (AgentConfig is lost past that point). */
    private volatile SubagentBudget pendingBudget;
    private volatile BackgroundProcessManager processManager;
    private volatile CoordinationStateManager coordinator;

    /** Use the MCP session's existing log store and cross-JVM process publisher. */
    public void setProcessTracking(BackgroundProcessManager processes, CoordinationStateManager coordinator) {
        this.processManager = processes;
        this.coordinator = coordinator;
    }

    private final AtomicBoolean cancelSignal = new AtomicBoolean(false);
    private volatile SubprocessAgentRunner currentRunner;
    private volatile java.util.function.Consumer<String> liveOutputConsumer;
    private Thread waitingThread;
    private final Object waitingThreadLock = new Object();

    public DirectSubagentRunnerStdio(Path workDir) {
        this(workDir, null);
    }

    public DirectSubagentRunnerStdio(Path workDir, RoleManager roleManager) {
        this.workDir = workDir;
        this.roleManager = roleManager;
    }

    public void setSessionTracker(McpSessionTracker tracker) {
        this.sessionTracker = tracker;
    }

    public void setSkillsInjection(SkillsInjection injection) {
        this.skillsInjection = injection;
    }

    public void setSystemPromptManager(SystemPromptManager spm) {
        this.systemPromptManager = spm;
    }

    /** Environment that every delegated agent inherits, independent of temporary policy overlays. */
    public void setBaseEnvironment(Map<String, String> env) {
        this.baseEnvironment = env != null ? Map.copyOf(env) : Map.of();
    }

    public void setExtraEnvironment(Map<String, String> env) {
        this.extraEnvironment = env != null ? Map.copyOf(env) : Map.of();
    }

    /** Optional live streaming consumer receiving subagent output chunks as they arrive (e.g. peer streaming). */
    public void setLiveOutputConsumer(java.util.function.Consumer<String> consumer) {
        this.liveOutputConsumer = consumer;
    }

    public String getLastTaskId() {
        return lastTaskId;
    }

    /** The resumable session id of the last child this runner ran (native child id, else its session id). */
    public String lastResumableChildId() {
        return lastChildSessionId != null ? lastChildSessionId : lastTaskId;
    }

    DirectSubagentRunnerStdio forkForSubagent() {
        DirectSubagentRunnerStdio fork = new DirectSubagentRunnerStdio(workDir, roleManager);
        fork.setSessionTracker(sessionTracker);
        fork.setSkillsInjection(skillsInjection);
        fork.setSystemPromptManager(systemPromptManager);
        fork.setBaseEnvironment(baseEnvironment);
        fork.setExtraEnvironment(extraEnvironment);
        fork.setProcessTracking(processManager, coordinator);
        return fork;
    }

    /**
     * Cancel the current delegated turn through the managed runner.
     */
    public void cancel() {
        cancelSignal.set(true);
        SubprocessAgentRunner runner = currentRunner;
        if (runner != null) {
            runner.cancel();
        }
        synchronized (waitingThreadLock) {
            // Retirement uses this same short lock. A delayed cancel must not
            // interrupt this executor thread after the owning turn has returned.
            if (waitingThread != null) waitingThread.interrupt();
        }
    }

    /**
     * The identity the agent's own MCP server would have run under: this session's, with
     * the launch's environment on top. The caller's background id and subtask label stay
     * with the caller, so the agent's own delegations never record under them.
     */
    static Map<String, String> subagentMcpIdentity(Map<String, String> launchEnvironment) {
        Map<String, String> identity = TaskLineage.childOverlay(SessionEnvironment.current(), null);
        launchEnvironment.forEach((name, value) -> {
            if (value != null) identity.put(name, value);
        });
        // Claude Code loads the project's .mcp.json servers itself.
        identity.put(McpBundleToolLoader.HOST_LOADS_PROJECT_ENV, "true");
        return identity;
    }

    private int getCurrentSubagentDepth() {
        String depthStr = SessionEnvironment.get("KOMPILE_SUBAGENT_DEPTH");
        if (depthStr != null) {
            try {
                return Integer.parseInt(depthStr);
            } catch (NumberFormatException ignored) {
                // Treat malformed depth as top-level.
            }
        }
        return 0;
    }

    public String runSubagent(AgentConfig agent, String prompt) throws Exception {
        String agentName = agent.getName();
        String effectivePrompt = prompt;

        String roleName = agent.getRoleName();
        if (roleName == null || roleName.isBlank()) {
            roleName = resolveAssignedRole(agentName);
        }

        RoleConfig role = null;
        if (roleName != null && !roleName.isBlank()) {
            role = resolveRole(roleName);
            if (role == null) {
                throw new IllegalArgumentException("Unknown role '" + roleName + "'; refusing to launch subagent");
            }
            effectivePrompt = buildRolePrompt(role) + "\n\n---\n\n" + prompt;
            System.err.println(DIM + "  Role: " + roleName + RESET);
        }

        if (KompileNativeTaskRunner.supports(agentName)) {
            // Reuse the native chat harness, never pass native selectors to a vendor CLI.
            return executeNativeSubagent(agent.toBuilder().roleName(roleName).build(), prompt);
        }

        if ((agent.getProviderOverride() != null && !agent.getProviderOverride().isBlank())
                || (agent.getAuthenticationMethodOverride() != null && !agent.getAuthenticationMethodOverride().isBlank())) {
            throw new IllegalArgumentException("provider/authentication_method select a Kompile-managed route; "
                    + "use agent=kompile (or general), not agent=" + agentName
                    + ". Vendor CLI agents own their own login.");
        }
        AgentLaunchDefaults.Selection launchDefaults = AgentLaunchDefaults.resolve(
                agentName,
                workDir,
                agent.getModelOverride(),
                agent.getThinkingOverride(),
                role != null ? role.getAgentDefaultsFor(agentName) : null);
        // A vendor the normal chat already drives through its own client (same CLI, same
        // login) runs exactly like a normal agent: the native harness on that route, with
        // per-request usage, budget + context ceiling, and a resumable session.
        AgentConfig normalAgent = asNormalAgent(agent, roleName, launchDefaults);
        if (normalAgent != null) {
            System.err.println(GREEN + "Running " + agentName + " subagent on its chat route: provider="
                    + normalAgent.getProviderOverride() + ", model=" + launchDefaults.model() + RESET);
            return executeNativeSubagent(normalAgent, prompt);
        }
        // E1: the dispatch's budget rides this fork into the managed execution below.
        this.pendingBudget = SubagentBudget.of(agent.getTokenBudget(), agent.getContextCeilingTok(),
                agent.getBudgetComponents(), agent.getCostBudgetUsd());
        // Unless the user set a smaller one, the ceiling is the launched model's own window.
        // An unknown model gets no guessed window: the vendor CLI enforces its own.
        String launchModel = launchDefaults.model();
        if (launchModel != null && !launchModel.isBlank() && ModelContextWindows.isKnown(launchModel)) {
            pendingBudget.withModelContextWindow(ModelContextWindows.getContextWindow(launchModel));
        }
        System.err.println(GREEN + "Spawning managed subagent: " + agentName + RESET);
        System.err.println(DIM + "  Role: " + (roleName == null ? "(none)" : roleName)
                + ", model: " + launchDefaults.model() + ", thinking: " + launchDefaults.thinking()
                + ", policy: FULL_ACCESS" + RESET);
        System.err.println(DIM + "  Prompt: " + effectivePrompt.substring(0, Math.min(80, effectivePrompt.length())) + "..." + RESET);
        System.err.flush();

        // A vendor CLI never sees Kompile's chat envelope; its first message carries the memory.
        effectivePrompt = withWorkerMemory(workDir, prompt, effectivePrompt);

        int currentDepth = getCurrentSubagentDepth();
        boolean injectMcpTools = currentDepth < MAX_SUBAGENT_DEPTH;
        if (!injectMcpTools) {
            System.err.println(DIM + "  Warning: subagent depth limit reached (" + currentDepth
                    + "), skipping MCP tool injection" + RESET);
        }

        return executeManagedSubagent(agentName, effectivePrompt, currentDepth, injectMcpTools,
                launchDefaults.model(), launchDefaults.thinking(), agent.getWorkflowParticipant());
    }

    static String withWorkerMemory(Path directory, String task, String prompt) {
        String required = WorkflowController.requiredMemorySection(WorkflowController.requiredMemoryContext(directory));
        String brief = MemoryTool.subagentMemoryBrief(directory).replace("</memory_context>", "&lt;/memory_context>");
        String relevant = MemoryTool.subagentMemoryEnabled() ? MemoryTool.taskMemoryContext(directory, task) : "";
        return MemoryTool.prependMemoryContext(prompt, required + brief + relevant);
    }

    /**
     * {@code agent} moved onto its vendor's normal-chat route ({@link VendorAgentRoutes#sameLoginRoute}),
     * or {@code null} when the vendor has no such route and stays a managed CLI child.
     */
    static AgentConfig asNormalAgent(AgentConfig agent, String roleName, AgentLaunchDefaults.Selection defaults) {
        VendorAgentRoutes.Route route = VendorAgentRoutes.sameLoginRoute(agent.getName());
        if (route == null) return null;
        return agent.toBuilder()
                .roleName(roleName)
                .providerOverride(route.provider())
                .authenticationMethodOverride(route.authenticationMethod())
                .modelOverride(defaults == null ? agent.getModelOverride() : defaults.model())
                .thinkingOverride(defaults == null ? agent.getThinkingOverride() : defaults.thinking())
                .build();
    }

    /** Whether {@code agent} runs on the native harness (kompile/general, or a same-login vendor route). */
    public static boolean runsNatively(String agent) {
        return KompileNativeTaskRunner.supports(agent) || VendorAgentRoutes.sameLoginRoute(agent) != null;
    }

    String executeNativeSubagent(AgentConfig agent, String prompt) throws Exception {
        synchronized (waitingThreadLock) { waitingThread = Thread.currentThread(); }
        KompileNativeTaskRunner nativeRunner = createNativeRunner();
        try {
            String result = nativeRunner.run(agent, prompt, cancelSignal);
            lastChildSessionId = nativeRunner.lastChildSessionId();
            return result;
        } catch (Exception failure) {
            if (cancelSignal.get() || failure instanceof InterruptedException) throw failure;
            SubagentHarnessConfig harness = SubagentHarnessConfig.load();
            String childId = nativeRunner.lastChildSessionId();
            if (!harness.workerAutoResume() || childId == null || !resumable(failure)) throw failure;
            lastChildSessionId = childId;
            System.err.println(DIM + "  Worker " + childId
                    + " died without completing; auto-resuming once" + RESET);
            if (harness.workerResumeGraceSeconds() > 0) {
                // The full configured grace: the launch settles before the resume fires.
                try {
                    Thread.sleep(harness.workerResumeGraceSeconds() * 1000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
            try {
                return nativeRunner.resume(agent, childId,
                        WORKER_RESUME_NOTICE + "\n\n---\n\n" + prompt, cancelSignal, null);
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                throw cancelled;
            } catch (Exception resumeFailure) {
                System.err.println(RED + "  Worker auto-resume failed: "
                        + resumeFailure.getMessage() + RESET);
                // The parent must see BOTH causes: the resume failure is the fresher
                // signal, the original crash is what first killed the worker.
                Exception combined = new IllegalStateException("Worker " + childId
                        + " died and its auto-resume also failed: " + resumeFailure.getMessage()
                        + "; original crash: " + failure.getMessage(), failure);
                combined.addSuppressed(resumeFailure);
                throw combined;
            }
        } finally {
            synchronized (waitingThreadLock) { waitingThread = null; }
        }
    }

    /**
     * Whether a failed worker may be auto-resumed. A verdict - the provider refused the request
     * (quota, auth, permission, refusal, bad request), supervision rejected the work, or the request
     * itself was invalid - fails identically on resume and bills the restored history again, so only
     * a crash or a transient provider failure (TEMPORARY, RATE_LIMITED) is worth the grace and retry.
     */
    static boolean resumable(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof DirectSubagentRunner.ProviderRequestFailedException rejected) {
                return rejected.failureKind() == FailureKind.TEMPORARY
                        || rejected.failureKind() == FailureKind.RATE_LIMITED;
            }
            if (cause instanceof DirectSubagentSupervision.SupervisionFailure
                    || cause instanceof IllegalArgumentException) {
                return false;
            }
            if (cause.getCause() == cause) break;
        }
        return true;
    }

    /** E2.2: the resume notice a crash-resumed worker sees first. */
    static final String WORKER_RESUME_NOTICE =
            "Resumed after the parent process died mid-run. Your prior conversation state was "
            + "restored — do NOT restart the task from scratch. First finalize and post your progress "
            + "report with the progress tool (the orchestrator reads it from the report log), then "
            + "continue any remaining work.";

    /** Limit (token/runtime/session) and stall termination markers for a finished managed run, each on its own paragraph. */
    static String harnessMarkers(SubprocessAgentRunner runner, boolean reportPosted) {
        StringBuilder markers = new StringBuilder();
        for (String marker : new String[]{runner.getBudgetNotice(reportPosted), runner.getStallNotice()}) {
            if (marker != null) markers.append("\n\n").append(marker);
        }
        return markers.toString();
    }

    /**
     * E1/E6: the child's usage — persisted onto the task record for task_transcript and onto
     * its process entry, so the process panel and the mirrored web view show its tokens and
     * model-turn time.
     */
    static Map<String, String> usageSnapshot(ChatSessionMetrics metrics, SubagentBudget budget) {
        Map<String, String> usage = new LinkedHashMap<>();
        usage.put("input_tokens", Long.toString(metrics.getInputTokens()));
        usage.put("output_tokens", Long.toString(metrics.getOutputTokens()));
        usage.put("cache_read_tokens", Long.toString(metrics.getCacheReadTokens()));
        usage.put("cache_creation_tokens", Long.toString(metrics.getCacheCreationTokens()));
        if (budget != null && budget.hasLimits()) {
            usage.put("budget_state", budget.state().name());
            usage.put("budget_pct", Integer.toString(budget.budgetPercent()));
        }
        // Model-turn time (tool execution and waiting excluded).
        if (budget != null && budget.activeMillis() > 0) {
            usage.put("active_ms", Long.toString(budget.activeMillis()));
        }
        return usage;
    }

    private static String usageSnapshotJson(Map<String, String> usage) {
        try {
            return JsonUtils.standardMapper().writeValueAsString(usage);
        } catch (Exception bestEffort) {
            return null;
        }
    }

    String resumeNativeSubagent(AgentConfig agent, String sessionId, String prompt,
                               ai.kompile.cli.main.chat.tools.ToolContext parentContext) throws Exception {
        synchronized (waitingThreadLock) { waitingThread = Thread.currentThread(); }
        try {
            // A same-login vendor resumes on its chat route, never on the parent's provider.
            AgentConfig normalAgent = asNormalAgent(agent, agent.getRoleName(), AgentLaunchDefaults.resolve(
                    agent.getName(), workDir, agent.getModelOverride(), agent.getThinkingOverride()));
            return createNativeRunner().resume(normalAgent != null ? normalAgent : agent,
                    sessionId, prompt, cancelSignal, parentContext);
        } finally {
            synchronized (waitingThreadLock) { waitingThread = null; }
        }
    }

    KompileNativeTaskRunner createNativeRunner() {
        KompileNativeTaskRunner nativeRunner = new KompileNativeTaskRunner(workDir, roleManager, processManager, coordinator,
                new SilentTerminalRenderer());
        if (liveOutputConsumer != null) {
            nativeRunner.setLiveOutputConsumer(liveOutputConsumer);
        }
        return nativeRunner;
    }

    String executeManagedSubagent(String agentName, String effectivePrompt,
                                  int currentDepth, boolean injectMcpTools) throws Exception {
        return executeManagedSubagent(agentName, effectivePrompt, currentDepth, injectMcpTools,
                null, null);
    }

    String executeManagedSubagent(String agentName, String effectivePrompt,
                                  int currentDepth, boolean injectMcpTools,
                                  String modelOverride, String thinkingOverride) throws Exception {
        return executeManagedSubagent(agentName, effectivePrompt, currentDepth, injectMcpTools,
                modelOverride, thinkingOverride, null);
    }

    /**
     * @param workflowParticipant the workflow participant the child runs as, or {@code null}
     *                            when it acts as this process (no workflow, or not a delegate)
     */
    String executeManagedSubagent(String agentName, String effectivePrompt,
                                  int currentDepth, boolean injectMcpTools,
                                  String modelOverride, String thinkingOverride,
                                  String workflowParticipant) throws Exception {
        Map<String, String> childEnvironment = new LinkedHashMap<>(baseEnvironment);
        childEnvironment.putAll(extraEnvironment);
        String googleRefusal = managedGoogleLoginRefusal(agentName, childEnvironment);
        if (googleRefusal != null) throw new IllegalArgumentException(googleRefusal);
        try (var admission = ai.kompile.cli.main.chat.agent.SubagentAdmission.acquire(agentName, modelOverride,
                SessionEnvironment.get("KOMPILE_PARENT_SESSION_ID"))) {
            return executeAdmittedManagedSubagent(agentName, effectivePrompt, currentDepth, injectMcpTools,
                    modelOverride, thinkingOverride, workflowParticipant, admission.sessionTally());
        }
    }

    /**
     * Why a managed Google CLI child (agy, Gemini CLI) may not run on the login it inherits; null
     * for any other agent or an allowed login. A subagent is delegated work, which Google does not
     * allow on a personal Google login ({@link AgyAccountPolicy}). {@code childEnvironment} is what
     * the child gets on top of this process's environment, so a key handed to it there counts.
     */
    static String managedGoogleLoginRefusal(String agentName, Map<String, String> childEnvironment) {
        String name = agentName == null ? "" : agentName.toLowerCase(Locale.ROOT);
        Map<String, String> overrides = childEnvironment == null ? Map.of() : childEnvironment;
        if (name.contains("agy") || name.contains("antigravity")) {
            return AgyAccountPolicy.automationRefusal(overrides, SubagentChatConfig.SUBAGENT_LANE);
        }
        if (name.contains("gemini")) {
            return AgyAccountPolicy.geminiCliAutomationRefusal(overrides, SubagentChatConfig.SUBAGENT_LANE);
        }
        return null;
    }

    private String executeAdmittedManagedSubagent(String agentName, String effectivePrompt,
                                  int currentDepth, boolean injectMcpTools,
                                  String modelOverride, String thinkingOverride,
                                  String workflowParticipant,
                                  SubagentSessionTally sessionTally) throws Exception {
        // Workflow team identity: the child is enforced as the participant it was
        // delegated to, resolved by the harness and never from prompt content. With
        // no participant it inherits this process's identity. A chat lead (whose JVM
        // cannot mutate its own env) sources the values from the session context.
        Map<String, String> workflowEnvironment = WorkflowSessionContext.inheritableEnvironment(workflowParticipant);
        long startTime = System.currentTimeMillis();
        cancelSignal.set(false);
        synchronized (waitingThreadLock) { waitingThread = Thread.currentThread(); }

        StringBuilder captured = new StringBuilder();
        Path captureFile;
        try {
            Path resultsDir = workDir.resolve(".kompile").resolve("task-results");
            Files.createDirectories(resultsDir);
            captureFile = Files.createTempFile(resultsDir, "capture-" + agentName + "-", ".tmp");
        } catch (IOException e) {
            captureFile = SessionTmpPaths.createTempFile("kompile-capture-", ".tmp");
        }

        String sessionId = "subagent-" + agentName.replaceAll("[^a-zA-Z0-9_-]", "_")
                + "-" + UUID.randomUUID().toString().substring(0, 8);
        lastTaskId = sessionId;

        ChatHistory history = new ChatHistory(sessionId);
        try {
            history.open("mcp-subagent", agentName, false);
        } catch (IOException ignored) {
            // Transcript persistence is best effort; task-result capture remains authoritative.
        }

        // E1: limits for this run. The runner records each usage report into the budget it
        // is handed (runner.setBudget), exactly once — the metrics here only count for the
        // usage snapshot, never into the budget a second time.
        SubagentBudget budget = pendingBudget != null ? pendingBudget : SubagentBudget.of(null, null, null);
        // #4: this run's usage also counts toward the parent session's total.
        budget.withSessionTally(sessionTally);
        ChatSessionMetrics metrics = new ChatSessionMetrics(sessionId);
        metrics.setAgentName(agentName + " (subagent)");

        SubprocessAgentRunner runner = createManagedRunner(agentName, injectMcpTools);
        runner.setLaunchOverrides(modelOverride, thinkingOverride);
        runner.setSkipPermissions(true);
        // Token, active-runtime and session limits all ride the budget; the runner charges
        // model-turn time only and stops the child at a turn boundary when one trips. It is
        // attached even without limits: its runtime clock feeds the token dashboards.
        runner.setBudget(budget);
        // The project token journal (dashboards) gets every settled usage report, stamped with
        // the launching chat and this child's model-turn time.
        runner.setUsageJournal(SubagentUsageJournal.open(sessionId,
                SessionEnvironment.get("KOMPILE_PARENT_SESSION_ID"), workDir, agentName, agentName,
                modelOverride, runner::activeMillis, 0));
        Map<String, String> env = new LinkedHashMap<>(baseEnvironment);
        env.putAll(extraEnvironment);
        env.put("KOMPILE_SUBAGENT_DEPTH", String.valueOf(currentDepth + 1));
        env.put("KOMPILE_AGENT_NAME", agentName);
        env.putAll(workflowEnvironment);
        // Whatever this child delegates in turn records it as the parent.
        env.put(TaskLineage.PARENT_TASK_KEY, sessionId);
        runner.setExtraEnvironment(env);
        BackgroundProcessManager processes = processManager;
        CoordinationStateManager publisher = coordinator;
        BackgroundProcessManager.ProcessEntry log = processes == null ? null : processes.registerVirtual(
                BackgroundProcessManager.ProcessKind.COMMAND, agentName,
                "Subagent: " + effectivePrompt.substring(0, Math.min(80, effectivePrompt.length())),
                Map.of("source", "mcp-subagent", "kind", "subagent", "task_type", "agent", "sessionId", sessionId,
                        "transcript", history.getTranscriptFile().toString()), this::cancel);
        // The same typed transcript a native child keeps: the process view renders it through
        // the main chat projection (live here, via the sidecar in a mirroring parent chat).
        var transcript = new ai.kompile.cli.main.chat.render.SubagentTranscript();
        transcript.message("user", effectivePrompt);
        var transcriptPublisher = new ChildTranscriptPublisher(processes, publisher, log, () -> transcript);
        runner.setTranscript(transcript, transcriptPublisher::changed);
        if (log != null) {
            processes.setVirtualTranscript(log.getId(), transcript);
            processes.appendVirtualOutput(log.getId(), "User:\n" + effectivePrompt + "\n");
            if (publisher != null) {
                publisher.publishProcess(log.getId(), log.getCommand(), log.getDescription(), -1L,
                        "RUNNING", log.getOutputFile().toString(), agentName, null, "subagent",
                        log.getStartTime(), null, null);
            }
        }
        TaskLineage.Handle lineage = TaskLineage.start(workDir, TaskRecord.builder()
                .taskId(sessionId)
                .taskType(TaskLineage.SUBAGENT_TYPE)
                .agentName(agentName)
                .description(log != null ? log.getDescription() : "Subagent " + agentName)
                .promptSummary(effectivePrompt)
                .sessionId(sessionId)
                .parentSessionId(SessionEnvironment.get("KOMPILE_PARENT_SESSION_ID"))
                .outputPath(log != null ? log.getOutputFile().toString() : null)
                .transcriptPath(history.getTranscriptFile().toString())
                .build());
        runner.setOutputConsumer(line -> {
            synchronized (captured) {
                captured.append(line == null ? "" : line).append('\n');
            }
            if (log != null) processes.appendVirtualOutput(log.getId(), line);
            java.util.function.Consumer<String> live = liveOutputConsumer;
            if (live != null && line != null && !line.isEmpty()) {
                live.accept(line + "\n");
            }
        });
        runner.setInputProvider(prompt -> null);

        // A Claude agent's tools are a session of this server rather than a server process
        // of its own, so its first prompt does not wait for one to boot.
        McpHttpSubagentHost.Ticket mcpSession = injectMcpTools
                && agentName.toLowerCase(Locale.ROOT).contains("claude")
                ? McpHttpSubagentHost.openTicket(workDir, subagentMcpIdentity(env)) : null;
        if (mcpSession != null) runner.setHttpMcpEndpoint(mcpSession.url(), mcpSession.bearerToken());

        boolean completed = false;
        String failureDetail = null;
        String completionSummary = null;
        try {
            currentRunner = runner;
            try {
                if (injectMcpTools) {
                    runner.injectMcpTools();
                }
                if (skillsInjection != null) {
                    runner.injectSkills();
                }

                // Task, batch and quorum share this boundary. Do not depend on a parent
                // prompt manager or on provider-specific system-prompt support to guide children.
                String response = runner.runMessage(KompileToolGuidance.PROMPT + "\n\n"
                        + (injectMcpTools ? SubagentReportGate.GUIDANCE + "\n\n" : "") + effectivePrompt,
                        history, metrics);
                String containmentNotice = runner.getContainmentNotice();
                if (containmentNotice != null) {
                    throw new IllegalStateException("Subagent '" + agentName + "' "
                            + (containmentNotice.startsWith("BLOCKED") ? "refused: " : "stopped: ")
                            + containmentNotice);
                }
                String blockingNotice = runner.getBlockingNotice();
                // The runner classifies only the agent's own error events, never tool output or
                // file contents it read, so only its notice can say the provider limited the run.
                if (blockingNotice != null && isRateLimited(blockingNotice)) {
                    throw new RateLimitException(agentName, blockingNotice);
                }
                if (blockingNotice != null) {
                    throw new IllegalStateException("Subagent '" + agentName + "' stopped: "
                            + blockingNotice + ". Select another agent or retry after the limit resets.");
                }
                if (response != null && !response.isBlank()) {
                    synchronized (captured) {
                        if (captured.indexOf(response) < 0) {
                            // The result keeps the raw response; the log already shows it if it streamed.
                            captured.append(response).append('\n');
                            if (log != null && !runner.hasStreamedResponse()) {
                                processes.appendVirtualOutput(log.getId(), response);
                            }
                        }
                    }
                }
                // Exit gate: the child's kompile tools tag its reports with this run id
                // (KOMPILE_PARENT_TASK_ID); resume the same CLI session until one exists.
                // A run the harness stopped (budget, wall clock, no-output stall) is never
                // restarted here: its limits are spent, and the termination marker tells the
                // orchestrator to finalize through subagent_resume instead.
                if (injectMcpTools) {
                    String reportSession = ProgressTool.reportSessionFor(null);
                    for (int reminder = 0; reminder < SubagentReportGate.MAX_REMINDERS && !cancelSignal.get()
                            && !runner.wasHarnessStopped()
                            && !ProgressTool.hasRunReport(reportSession, sessionId); reminder++) {
                        System.err.println(DIM + "  Exit gate: no progress report from " + sessionId
                                + "; asking for one" + RESET);
                        if (log != null) {
                            processes.appendVirtualOutput(log.getId(), "[exit gate] no progress report yet; asking for one");
                        }
                        runner.runMessage(SubagentReportGate.reminder(null), history, metrics);
                    }
                }
            } finally {
                currentRunner = null;
                synchronized (waitingThreadLock) { waitingThread = null; }
                runner.cleanup();
                if (mcpSession != null) mcpSession.close();
            }

            if (cancelSignal.get()) {
                throw new InterruptedException("Subagent '" + agentName + "' was cancelled");
            }

            long elapsed = System.currentTimeMillis() - startTime;
            String output;
            synchronized (captured) {
                output = captured.toString();
            }
            Files.writeString(captureFile, output, StandardCharsets.UTF_8);

            // CLI transcripts were already durable; add their provider-neutral resume index.
            if (workflowParticipant == null || workflowParticipant.isBlank()) {
                try {
                    new ai.kompile.cli.main.chat.agent.SubagentResumeService(ai.kompile.cli.common.util.JsonUtils.standardMapper())
                            .registerTranscript(sessionId, agentName, modelOverride, baseEnvironment.get("KOMPILE_PARENT_SESSION_ID"));
                } catch (Exception persistenceFailure) {
                    System.err.println("[subagent] Resume history unavailable: " + persistenceFailure.getMessage());
                }
            }
            String header = String.format(
                    "Subagent '%s' completed in %.1fs%n%nDispatch: model=%s, thinking=%s, policy=%s",
                    agentName, elapsed / 1000.0,
                    modelOverride == null || modelOverride.isBlank() ? "(native/default)" : modelOverride,
                    thinkingOverride == null || thinkingOverride.isBlank() ? "(native/default)" : thinkingOverride,
                    "FULL_ACCESS");
            System.err.println(DIM + "  Full output (" + output.length() + " chars) written to: "
                    + captureFile.toAbsolutePath() + RESET);
            System.err.flush();

            // Termination markers carry the real report state: the child's kompile tools tag
            // its reports with this run id, so the report log says whether one was posted.
            boolean reportPosted = injectMcpTools
                    && ProgressTool.hasRunReport(ProgressTool.reportSessionFor(null), sessionId);
            String harnessMarkers = harnessMarkers(runner, reportPosted);

            if (output.isBlank()) {
                Files.deleteIfExists(captureFile);
                completed = true;
                completionSummary = String.format("Subagent '%s' completed successfully in %.1fs (no output captured).",
                        agentName, elapsed / 1000.0)
                        + harnessMarkers;
                return completionSummary;
            }

            Path resultFile = renameResultFile(captureFile, agentName, header);
            String summary = buildSummaryFromBuffers(output.trim(), output, output.length());
            completed = true;
            completionSummary = "Full output: " + resultFile.toAbsolutePath() + "\n" + summary
                    + harnessMarkers;
            return header + "\n\n"
                    + "## Summary\n" + summary + "\n\n"
                    + "**Full output (" + output.length() + " chars) written to:** `"
                    + resultFile.toAbsolutePath() + "`\n"
                    + "Use the `read` tool to access the full result if needed."
                    + harnessMarkers;
        } catch (Exception failure) {
            failureDetail = "Subagent stopped: " + failure.getClass().getSimpleName() + ": " + failure.getMessage();
            throw failure;
        } finally {
            // Cancellation interrupts the worker; finish disk/coordination writes before restoring it.
            boolean interrupted = Thread.interrupted();
            try {
                Map<String, String> usage = usageSnapshot(metrics, budget);
                String usageJson = usageSnapshotJson(usage);
                if (usageJson != null) {
                    lineage.update(record -> record.setUsageSnapshot(usageJson));
                }
                if (log != null) {
                    Map<String, String> withUsage = new LinkedHashMap<>(log.getMetadata());
                    withUsage.putAll(usage);
                    processes.updateVirtual(log.getId(), null, withUsage, false);
                }
                history.close();
                if (completed) lineage.completed(completionSummary);
                else if (cancelSignal.get()) lineage.cancelled(failureDetail);
                else lineage.failed(failureDetail != null ? failureDetail : "Subagent stopped");
                if (failureDetail != null) transcript.message("error", failureDetail);
                transcript.finish();
                transcriptPublisher.ended();
                if (log != null) {
                    if (failureDetail != null) processes.appendVirtualOutput(log.getId(), failureDetail);
                    if (completed) processes.complete(log.getId());
                    else processes.fail(log.getId(), -1);
                    if (publisher != null) {
                        Map<String, String> metadata = new LinkedHashMap<>(log.getMetadata());
                        metadata.putAll(transcriptPublisher.reference());
                        publisher.updateProcessState(log.getId(), log.getState().name(),
                                log.getEndTime(), log.getExitCode(), metadata);
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    SubprocessAgentRunner createManagedRunner(String agentName, boolean injectMcpTools) {
        TerminalRenderer renderer = new SilentTerminalRenderer();
        AsciiRenderer ascii = new AsciiRenderer(renderer, 100);
        SubprocessAgentRunner runner = new SubprocessAgentRunner(agentName, workDir.toString(), true, injectMcpTools,
                "", 0, systemPromptManager, renderer, ascii);
        return runner;
    }

    private static final class SilentTerminalRenderer extends TerminalRenderer {
        SilentTerminalRenderer() {
            super(false);
        }

        @Override
        public TerminalRenderer.SpinnerHandle startSpinner(String toolName) {
            return noOpSpinner();
        }

        @Override
        public TerminalRenderer.SpinnerHandle startStaticSpinner(String chainInfo) {
            return noOpSpinner();
        }

        @Override
        public TerminalRenderer.SpinnerHandle startGeneratingSpinner(String chainInfo) {
            return noOpSpinner();
        }

        @Override
        public TerminalRenderer.SpinnerHandle startPinnedSpinner(int row, String chainInfo) {
            return noOpSpinner();
        }

        @Override
        public void setTerminalTitle(String title) {
            // MCP stdio stdout is JSON-RPC; terminal OSC writes are not allowed here.
        }

        @Override
        public void resetTerminalTitle() {
            // No-op for MCP stdio.
        }
    }

    /**
     * Concatenate every {@code type=="text"} part of an opencode message
     * response, skipping reasoning/tool/step parts.
     */
    static String extractOpencodeText(ObjectMapper json, String responseBody) throws IOException {
        JsonNode root = json.readTree(responseBody);
        StringBuilder sb = new StringBuilder();
        collectOpencodeTextParts(root, sb);
        return sb.toString().trim();
    }

    private static void collectOpencodeTextParts(JsonNode node, StringBuilder sb) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            JsonNode type = node.get("type");
            JsonNode text = node.get("text");
            if (type != null && "text".equals(type.asText()) && text != null && text.isTextual()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(text.asText());
            }
            node.forEach(child -> collectOpencodeTextParts(child, sb));
        } else if (node.isArray()) {
            node.forEach(child -> collectOpencodeTextParts(child, sb));
        }
    }

    private static boolean isRateLimited(String output) {
        if (output == null || output.isEmpty()) {
            return false;
        }

        String lower = output.toLowerCase();
        return lower.contains("rate limit") || lower.contains("rate_limit")
                || lower.contains("too many requests") || lower.contains("429 too many")
                || lower.contains("token limit") || lower.contains("token_limit")
                || lower.contains("quota exceeded") || lower.contains("resource_exhausted");
    }

    private RoleConfig resolveRole(String roleName) {
        if (roleManager != null) {
            return roleManager.getRole(roleName);
        }
        try {
            RoleManager fallbackManager = new RoleManager(workDir);
            return fallbackManager.getRole(roleName);
        } catch (Exception e) {
            return null;
        }
    }

    private String resolveAssignedRole(String agentName) {
        if (roleManager != null) {
            return roleManager.getAgentRole(agentName);
        }
        try {
            RoleManager fallbackManager = new RoleManager(workDir);
            return fallbackManager.getAgentRole(agentName);
        } catch (Exception e) {
            return null;
        }
    }

    private String buildRolePrompt(RoleConfig role) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Role: ").append(role.getDisplayName()).append("\n\n");
        sb.append(role.getSystemPrompt());
        if (role.getDescription() != null && !role.getDescription().isEmpty()) {
            sb.append("\n\n## Context\n");
            sb.append(role.getDescription());
        }
        return sb.toString();
    }

    Path renameResultFile(Path captureFile, String agentName, String header) {
        try {
            Path resultsDir = workDir.resolve(".kompile").resolve("task-results");
            Files.createDirectories(resultsDir);

            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            String sanitizedName = agentName.replaceAll("[^a-zA-Z0-9_-]", "_");
            Path resultFile = resultsDir.resolve(sanitizedName + "-" + timestamp + ".md");

            String headerBlock = "# Task Result: " + agentName + "\n\n" + header + "\n\n---\n\n";
            Path tempResult = resultFile.resolveSibling(resultFile.getFileName() + ".tmp");
            try (var writer = Files.newBufferedWriter(tempResult, StandardCharsets.UTF_8)) {
                writer.write(headerBlock);
                try (var reader = Files.newBufferedReader(captureFile, StandardCharsets.UTF_8)) {
                    char[] buf = new char[8192];
                    int n;
                    while ((n = reader.read(buf)) != -1) {
                        writer.write(buf, 0, n);
                    }
                }
            }
            Files.move(tempResult, resultFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Files.deleteIfExists(captureFile);
            return resultFile;
        } catch (IOException e) {
            System.err.println(RED + "  Warning: could not rename result file: " + e.getMessage() + RESET);
            return captureFile;
        }
    }

    String buildSummaryFromBuffers(String head, String tail, long totalChars) {
        if (totalChars <= SUMMARY_MAX_CHARS) {
            return head;
        }

        String[] headLines = head.split("\n");
        StringBuilder summary = new StringBuilder();

        int headLineCount = Math.min(20, headLines.length);
        int charCount = 0;
        for (int i = 0; i < headLineCount && charCount < SUMMARY_MAX_CHARS * 2 / 3; i++) {
            summary.append(headLines[i]).append("\n");
            charCount += headLines[i].length() + 1;
        }

        summary.append("\n... (").append(totalChars).append(" chars total) ...\n\n");

        String[] tailLines = tail.split("\n");
        int tailStart = Math.max(0, tailLines.length - 10);
        for (int i = tailStart; i < tailLines.length; i++) {
            summary.append(tailLines[i]).append("\n");
        }

        return summary.toString().trim();
    }
}
