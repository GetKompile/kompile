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

import ai.kompile.cli.main.chat.ChatCompleter;
import ai.kompile.cli.main.chat.ChatSessionContext;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.ForegroundRequestProgress;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.ToolCallIndex;
import ai.kompile.cli.main.chat.ToolUsageAccounting;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.sources.CliLiveEventLog;
import ai.kompile.cli.common.metrics.ModelUsageScope;
import ai.kompile.cli.common.metrics.ToolCallUsage;
 
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.IdleTimeoutInputStream;
import ai.kompile.cli.main.chat.config.KompileLocalModels;
import ai.kompile.cli.main.chat.config.ModelContextResolver;
import ai.kompile.cli.main.chat.config.ProviderCompactionCapabilities;
import ai.kompile.cli.main.chat.config.ProviderConnectivityPolicy;
import ai.kompile.cli.main.chat.context.CompactionWorkingSet;
import ai.kompile.cli.main.chat.context.ConversationBoundaryPlanner;
import ai.kompile.cli.main.chat.context.ConversationLedger;
import ai.kompile.cli.main.chat.context.VccCompactionSupport;
import ai.kompile.cli.main.chat.enforcer.EnforcerConversationContext;
import ai.kompile.cli.main.chat.enforcer.EnforcerDecision;
import ai.kompile.cli.main.chat.enforcer.EnforcerEvaluator;
import ai.kompile.cli.main.chat.enforcer.EnforcerJudge;
import ai.kompile.cli.main.extensions.OptionalToolAvailability;
import ai.kompile.cli.main.chat.enforcer.EnforcerPolicy;
import ai.kompile.cli.main.chat.enforcer.EnforcerToolCallDecision;
import ai.kompile.cli.main.chat.enforcer.JudgeToolPolicy;
import ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate;
import ai.kompile.cli.main.chat.gateway.CliToolGatewayInterceptor;
import ai.kompile.cli.main.chat.workflow.TodoAutopilot;
import ai.kompile.cli.main.chat.harness.LoopDetector;
import ai.kompile.cli.main.chat.harness.PerformanceHarness;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.ChatDisplayBlock;
import ai.kompile.cli.main.chat.render.CompactionProgress;
import ai.kompile.cli.main.chat.render.CompactionProgressIndicator;
import ai.kompile.cli.main.chat.render.CompactionService;
import ai.kompile.cli.main.chat.render.ConversationSummarizer;
import ai.kompile.cli.main.chat.render.OutputTruncator;
import ai.kompile.cli.main.chat.render.StreamingMarkdownRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.render.ThinkingStreamRenderer;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.tui.SidePanelManager;
import ai.kompile.cli.main.chat.tools.*;
import ai.kompile.cli.main.chat.workflow.WorkflowController;
import ai.kompile.cli.main.chat.workflow.WorkflowPolicy;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.utils.StringUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.time.Instant;
import java.util.Objects;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.usage.QuotaSampler;

/**
 * Agentic chat loop with proper terminal rendering, output truncation,
 * and context compaction. Comparable to OpenCode's SessionPrompt.loop().
 * <p>
 * Supports two backends:
 * <ul>
 *   <li><b>Server mode</b>: Streams via kompile-app /api/agents/chat/stream endpoint</li>
 *   <li><b>Direct mode</b>: Calls LLM APIs directly via DirectLlmClient (no server needed)</li>
 * </ul>
 * <p>
 * Flow:
 * 1. Send user message + tool definitions to agent
 * 2. Stream response, collecting text + tool call requests
 * 3. Execute requested tools locally with spinner + colored output
 * 4. Send tool results back as follow-up message
 * 5. Repeat until agent returns text-only response (no tool calls)
 */
public class AgenticChatLoop {

    private final ChatSessionContext sessionContext = ChatSessionContext.current();

    private static final int MAX_LIVE_TOOL_OUTPUT_LINES = 500;
    private static final int MAX_LIVE_TOOL_OUTPUT_CHARS = 30_000;
    private static final int MAX_LIVE_TOOL_LINE_CHARS = 4_000;
    private static final long LIVE_TOOL_FRAME_DELAY_MS = 50L;
    /** Chars of used memory files and skills a portable checkpoint may carry. */
    private static final int COMPACTION_RELOAD_MAX_CHARS = 4_000;
    /** Ledger transport name for Claude Code CLI native sessions. */
    private static final String CLAUDE_NATIVE_TRANSPORT = "claude-cli";
    /** Ledger transport name for Antigravity CLI (agy) native sessions. */
    private static final String AGY_NATIVE_TRANSPORT = "agy-cli";
    /** Best-effort partial assistant output captured when a turn fails during ledger persistence. */
    private volatile String lastPartialTurnResponse;
    /** Accumulated model reasoning/thinking for the current turn, for transcript retention. */
    private final StringBuilder currentTurnThinking = new StringBuilder();
    private boolean currentTurnThinkingBoundary;
    private volatile String lastTurnThinking;

    /**
     * Optional standard-chat side channel for tool lifecycle activity. The listener
     * updates the activity panel while the normal transcript always renders tool
     * calls inline as they start and complete.
     */
    public interface ToolActivityListener {
        void onToolStart(String callId, String toolName, String rawInput);
        default void onToolInput(String callId, String toolName, String rawInput) { }
        default void onToolOutput(String callId, String toolName, String rawInput, String output) { }
        /** Provider heartbeat for a still-running call; carries elapsed time, not output. */
        default void onToolProgress(String callId, String toolName, long elapsedMillis) { }
        void onToolComplete(String callId, String toolName, String rawInput, ToolResult result);
        default void onToolDenied(String callId, String toolName, String rawInput, String reason) {
            onToolComplete(callId, toolName, rawInput, ToolResult.error(reason));
        }
    }

    public interface ServerEventListener {
        default void onBackendStarted(String agent, String processId) { }
        default void onSources(JsonNode sources) { }
        default void onStats(JsonNode stats) { }
    }

    /** Synchronous pre-execution review for a proposed main-REPL MCP tool call. */
    @FunctionalInterface
    public interface ToolCallInterceptor {
        EnforcerToolCallDecision intercept(
                String userPrompt, String assistantContext,
                String toolName, String toolInput) throws Exception;
    }

    /** Direct feedback/control lane from an auxiliary REPL to the main REPL owner. */
    @FunctionalInterface
    public interface SupervisorFeedbackHandler {
        boolean submit(String source, String feedback, boolean interrupt);
    }

    /**
     * A queue item claimed at a model/tool boundary but not yet owned by the
     * next provider request. Cancellation can restore the claim until accept()
     * linearizes ownership at the outbound request boundary.
     */
    public static final class QueuedInput {
        private enum State { CLAIMED, ACCEPTED, RESTORED }

        private final String content;
        private final BooleanSupplier acceptance;
        private final Runnable restoration;
        private State state = State.CLAIMED;

        public QueuedInput(
                String content, BooleanSupplier acceptance, Runnable restoration) {
            this.content = content == null ? "" : content;
            this.acceptance = acceptance != null ? acceptance : () -> true;
            this.restoration = restoration != null ? restoration : () -> { };
        }

        public static QueuedInput immediate(String content) {
            return new QueuedInput(content, () -> true, () -> { });
        }

        public String content() {
            return content;
        }

        public synchronized boolean accept() {
            if (state != State.CLAIMED) return state == State.ACCEPTED;
            if (!acceptance.getAsBoolean()) return false;
            state = State.ACCEPTED;
            return true;
        }

        public synchronized void restore() {
            if (state != State.CLAIMED) return;
            state = State.RESTORED;
            restoration.run();
        }
    }

    private final String baseUrl; // null for direct mode
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final ToolRegistry toolRegistry;
    private final PermissionService permissionService;
    private final AgentRegistry agentRegistry;
    private final Path workingDirectory;
    private final TerminalRenderer renderer;
    private final AsciiRenderer asciiRenderer;
    private final OutputTruncator truncator;
    private final CompactionService compactionService;
    private final DirectLlmClient directLlmClient; // null for server mode
    private final ProjectChatContext projectChatContext;
    private final String agentsMdContent; // loaded AGENTS.md content
    private final ai.kompile.cli.main.chat.tools.BackgroundProcessManager processManager; // background process tracking
    private ToolResultStore toolResultStore; // persists tool outputs to disk
    private ai.kompile.cli.main.chat.context.ReviewedContextRetirement.Plan reviewedRetirementPlan;
    private ai.kompile.cli.main.chat.ChatSessionMetrics sessionMetrics; // session metrics
    // The user message, route and time of the last quota reading (guarded by quotaLock: the loop
    // thread samples at each request, a provider's reader thread with each journaled usage).
    private final Object quotaLock = new Object();
    private Instant quotaSampledTurn;
    private String quotaSampledRoute;
    private Instant quotaSampledAt;
    // The login the transcript last recorded (guarded likewise).
    private String loggedLogin;
    private volatile Consumer<String> loginListener;

    /** Receives a transcript line each time the login this chat's requests run on takes effect. */
    public void setLoginListener(Consumer<String> listener) {
        this.loginListener = listener;
    }

    /**
     * One quota reading per user message and per route, credential or model switch, and during a
     * long turn again with its requests ({@code midTurn}, at most once per
     * {@link QuotaSampler#SPACING}): the live readout follows the quota the turn is spending, not
     * the value at its start. The sampler spaces and shares readings across processes. A route or
     * credential switch forgets the account: the next one says its own, and the transcript records
     * the login now in effect.
     */
    private void sampleQuota(ChatConfig config, boolean midTurn) {
        synchronized (quotaLock) {
            sampleQuotaLocked(config, midTurn);
        }
    }

    private void sampleQuotaLocked(ChatConfig config, boolean midTurn) {
        ai.kompile.cli.main.chat.ChatSessionMetrics metrics = sessionMetrics;
        if (metrics == null || config == null) return;
        Instant now = Instant.now();
        // Mid-turn calls come with every request: cheap until the spacing has passed.
        if (midTurn && (quotaSampledAt == null || now.isBefore(quotaSampledAt.plus(QuotaSampler.SPACING)))) return;
        Instant turn = metrics.getUsageTurnAt();
        String login = config.getProvider() + "|" + config.getAuthenticationMethod() + "|" + credentialOf(config);
        String route = login + "|" + config.getModel();
        Consumer<String> listener = loginListener;
        if (listener != null && !login.equals(loggedLogin)) {
            loggedLogin = login;
            QuotaSampler.describeLogin(config, listener);
        }
        if (!midTurn && Objects.equals(turn, quotaSampledTurn) && route.equals(quotaSampledRoute)) return;
        if (quotaSampledRoute != null && !route.equals(quotaSampledRoute)) {
            metrics.setUsageAccount(null);
            metrics.setQuotaReading(null);
        }
        quotaSampledTurn = turn;
        quotaSampledRoute = route;
        quotaSampledAt = now;
        QuotaSampler.sample(config, metrics::setUsageAccount, metrics::setQuotaReading);
    }

    /** The stored credential the route sends, by name; "" when none or unresolvable. */
    private static String credentialOf(ChatConfig config) {
        try {
            return Objects.toString(config.effectiveCredentialName(), "");
        } catch (RuntimeException unresolved) {
            return "";
        }
    }
    private volatile PerformanceHarness performanceHarness; // optional multi-signal agent evaluation
    private volatile ToolCallInterceptor judgeToolCallInterceptor;
    private volatile ToolCallInterceptor enforcerToolCallInterceptor;
    private volatile SupervisorFeedbackHandler supervisorFeedbackHandler;
    private volatile Consumer<String> inlineEnforcerActivityListener;
    // The chat's agent: a registered agent or a role. Its turns run as it, and
    // compaction and model routing read it between turns.
    private volatile AgentConfig currentAgentConfig;
    // The agent the running turn uses. It differs from currentAgentConfig only
    // in the planning pass, which runs as the planner; null between turns.
    private volatile AgentConfig turnAgentConfig;
    private final SidePanelManager sidePanelManager;
    private long lastRenderedSidePanelVersion = -1;

    // Planning mode state
    private volatile boolean planningMode = false;
    private ExitPlanModeTool exitPlanModeTool;

    // Canonical, durable conversation state. Provider wire histories are projections
    // of this ledger rather than an independent source of compaction truth.
    private final ConversationLedger conversationLedger;
    private volatile String conversationSessionId;

    // Resolves the active model's real context window (catalog first, then a local
    // staging-server probe for staged GGUFs the catalogs don't know).
    private final ModelContextResolver contextResolver = new ModelContextResolver();

    // Prompt tokens the provider reported for the most recent direct-mode call.
    // A truer context-usage signal than the char/4 estimate (it includes the system
    // prompt and tool definitions), used alongside the estimate to trigger compaction.
    private volatile long lastReportedInputTokens = 0L;
    // Heuristic history size at the moment the provider usage was reported. Growth
    // after that call (assistant/tool output and the next user turn) is projected on top.
    private volatile long lastReportedHistoryTokens = 0L;
    // Identity of the checkpoint measured by that usage; a replacement invalidates it.
    private volatile ConversationLedger.CompactionCheckpoint lastReportedCheckpoint;
    // Allows a no-usage turn to retain the last measurement only in the same native session/model.
    private ConversationLedger.NativeSession lastMeasuredClaudeSession;

    // Size-only observations at assembly time. /status must not rebuild prompts/tools,
    // re-project memory, count via a provider, or retain another copy of prompt contents.
    private volatile Long diagnosticSystemChars;
    private volatile LocalContextInventory.SchemaSize diagnosticToolSchemas;
    private volatile java.util.function.Consumer<PromptInjectionBudget.Report> promptContextListener;
    private volatile java.util.function.Consumer<CompactionEvent> compactionEventListener;
    private volatile java.util.function.Consumer<String> compactionStartListener;
    private volatile boolean lastTurnHasMoreOutput;

    /** Structured compaction event emitted whenever auto, overflow, or manual compaction commits. */
    public record CompactionEvent(
            int tokensBefore,
            int tokensAfter,
            int contextWindow,
            String model,
            String summary,
            boolean usedFallback,
            String strategy) { }
    private volatile PromptInjectionBudget.SystemPromptAssembly lastSystemPromptAssembly;
    private volatile String lastEmittedPromptContextSignature;

    // Cancel signal - set by ChatRepl when user presses Escape
    private volatile AtomicBoolean cancelSignal;
    public static final String DEFAULT_STOP_LABEL = "Interrupted by user";
    // What a cancelled turn shows and records; a session restart is not an Escape.
    private volatile String stopLabel = DEFAULT_STOP_LABEL;
    private final AtomicReference<AtomicBoolean> activeToolAbortSignal = new AtomicReference<>();
    private final AtomicReference<InputStream> activeResponseBody = new AtomicReference<>();
    private final AtomicReference<String> activeRemoteProcessId = new AtomicReference<>();

    // Optional production crawl/run controller. It is null for ordinary chat.
    private volatile AgentRunController runController;

    // Pending attachments for the next chat turn (consumed on first direct-mode call)
    private volatile List<AttachmentInput> pendingAttachments;

    // Callback fired once when the first model text or tool call is printed.
    // Used by ChatRepl to stop the generating spinner.
    private volatile Runnable onFirstOutput;
    /** Request-scoped progress tap for the live token/elapsed indicator (foreground only). */
    private volatile ForegroundRequestProgress foregroundProgress;
    private volatile ToolActivityListener toolActivityListener;
    private volatile ServerEventListener serverEventListener;
    /** Raw server-model deltas for non-terminal transports such as JSONL. */
    private volatile Consumer<String> assistantDeltaListener;
    private final AtomicLong transcriptBlockSequence = new AtomicLong();
    private volatile Supplier<QueuedInput> queuedMessageSupplier = () -> null;
    private volatile BooleanSupplier selfBackgroundRequest = () -> false;
    private volatile ReminderManager reminderManager;
    private final ai.kompile.cli.main.chat.workflow.TodoAutopilot todoAutopilot =
            new ai.kompile.cli.main.chat.workflow.TodoAutopilot();

    /** Test/advanced configuration of the harness todo autopilot. */
    ai.kompile.cli.main.chat.workflow.TodoAutopilot todoAutopilot() {
        return todoAutopilot;
    }
    private final AtomicReference<Consumer<String>> backgroundOutputConsumer = new AtomicReference<>();
    private final AtomicBoolean backgroundableToolPhase = new AtomicBoolean(false);
    private volatile Runnable backgroundEligibilityListener = () -> { };

    // Inline enforcer: deterministic or LLM-backed checker applied to every turn.
    // Auto-loaded from .kompile/enforcer-config.json when present. Toggle with /enforcer on|off.
    private volatile EnforcerEvaluator inlineEnforcer;
    private volatile EnforcerPolicy inlineEnforcerPolicy;
    private volatile boolean inlineEnforcerEnabled = false;
    // Configuration/user intent is independent of a loaded or available evaluator.
    private volatile boolean inlineEnforcerRequested = false;
    private int inlineEnforcerMaxCorrections = 3;

    // CLI-side LLM Tool Gateway interceptor (mirrors McpStdioCommand & McpSocketSession).
    // Disabled by default unless enabled in ~/.kompile/config/tool-gateway-config.json or feature-flags-config.json.
    private volatile CliToolGatewayInterceptor toolGatewayInterceptor;
    private volatile boolean toolGatewayInitialized = false;

    public void setToolGatewayInterceptor(CliToolGatewayInterceptor interceptor) {
        this.toolGatewayInterceptor = interceptor;
        this.toolGatewayInitialized = true;
    }

    public CliToolGatewayInterceptor getToolGatewayInterceptor() {
        if (!toolGatewayInitialized) {
            synchronized (this) {
                if (!toolGatewayInitialized) {
                    this.toolGatewayInterceptor = CliToolGatewayInterceptor.fromConfig(objectMapper);
                    this.toolGatewayInitialized = true;
                }
            }
        }
        return this.toolGatewayInterceptor;
    }

    public CliToolGatewayInterceptor reloadToolGateway() {
        CliToolGatewayInterceptor reloaded = CliToolGatewayInterceptor.fromConfig(objectMapper);
        this.toolGatewayInterceptor = reloaded;
        this.toolGatewayInitialized = true;
        return reloaded;
    }

    // User control over the judge (guidance + one-shot report-only override), captured
    // once per turn via beginTurn() so a single user decision covers every iteration
    // and tool call inside that turn.
    private volatile ai.kompile.cli.main.chat.enforcer.JudgeControl judgeControl;
    private volatile ai.kompile.cli.main.chat.enforcer.JudgeControl.TurnSnapshot activeJudgeSnapshot =
            ai.kompile.cli.main.chat.enforcer.JudgeControl.TurnSnapshot.NONE;

    // The user's most recent real (non-follow-up) request, remembered across any number of
    // provider-follow-up turns Claude Code starts on its own. judgedRequest() surfaces it so
    // the judge can weigh a self-started turn's tool calls against the ask that led to them,
    // instead of only seeing that background tasks ended.
    private volatile String lastRealUserRequest;

    // Direction judge: goal-drift supervision for long conversations. Strictly opt-in
    // (configured + enabled), and deliberately NOT subject to the one-shot /judge
    // override: direction monitoring is its own supervision contract.
    private volatile ai.kompile.cli.main.chat.enforcer.DirectionJudge directionJudge;

    // Deflection monitor: deterministic non-ownership-without-receipts detection, strictly
    // opt-in (configured + enabled via ChatRepl.loadDeflectionMonitor), its own supervision
    // contract like the direction judge. Never constructed or enabled implicitly.
    private volatile ai.kompile.cli.main.chat.enforcer.deflection.DeflectionMonitor deflectionMonitor;
    private volatile int deflectionMaxCorrections = 2;
    // Only completion callbacks/returned executions may add receipts. Never
    // count proposed or denied calls, and never carry receipts into a new turn.
    private final StringBuffer executedDeflectionReceipts = new StringBuffer();
    private final AtomicLong deflectionReceiptTurn = new AtomicLong();

    // Failed-edit mandate (FailedEditMandate): on by default, opt out per project config.
    // Whenever an edit fails (single or partial batch), block all unrelated operations and
    // turn completion until EVERY failed edit is applied cleanly.
    private final ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Tracker failedEditTracker =
            new ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Tracker();
    private volatile int failedEditMandateCorrections;

    // Evidence-carrying completion claim gate (CompletionClaimProvenanceGate): strictly opt-in
    // so existing suites stay unaffected unless enabled by a harness/caller.
    private volatile boolean completionClaimGateEnabled;
    private volatile int completionClaimGateMaxCorrections =
            ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate.DEFAULT_MAX_CORRECTIONS;
    private final ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate.Tracker completionClaimTracker =
            new ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate.Tracker();
    private volatile int completionClaimCorrections;

    // Memory mandate (MemoryResponseMandate): on by default, opt out per project config.
    // Set from the same completion receipts as deflection, so native and provider-run
    // (Claude Code, OpenCode, ...) memory calls both count, and never carry into a new turn.
    private final AtomicBoolean memoryCalledThisTurn = new AtomicBoolean();
    private volatile boolean memoryRecalledInSession;
    private volatile int memoryMandateCorrections;
    private volatile boolean memoryMandateAllowed = true;
    // Whether the mandate binds the current turn; while it is unmet, streamed response text
    // waits in responseHold so the user never sees an answer no memory call preceded.
    private volatile boolean memoryMandateActive;
    private final MemoryMandateResponseHold responseHold = new MemoryMandateResponseHold();

    // Host-applied workflow state is deterministic and independent from probabilistic
    // judge verdicts. The one-shot judge override therefore never bypasses this gate.
    private final WorkflowController workflowController;

    // Shared coordination state, used by the compile-error auto-fix to see whether
    // other agents hold edit locks before the harness keeps a turn open to repair
    // a failed build. Null for callers that never wire it: detection still runs
    // and the directive still renders, without the coordination/keep-open paths.
    private volatile ai.kompile.cli.main.coordination.CoordinationStateManager coordinationManager;

    // Compile-error auto-fix: turn-local state. Detection happens when a shell or
    // process tool finishes; the end-of-turn gate decides between keeping the turn
    // open with an automated directive (no other agent is editing) and handing the
    // directive to the supervisor lane (someone is editing). Bounded per turn.
    private static final int COMPILE_FIX_MAX_ATTEMPTS = 2;
    private final ai.kompile.cli.main.chat.workflow.CompileErrorAutoFix.Finding[] compileFixFindings =
            new ai.kompile.cli.main.chat.workflow.CompileErrorAutoFix.Finding[1];
    private int compileFixAttempts;


    /**
     * Server mode constructor - uses kompile-app REST endpoint.
     */
    public AgenticChatLoop(String baseUrl, ObjectMapper objectMapper,
                            ToolRegistry toolRegistry, PermissionService permissionService,
                            AgentRegistry agentRegistry, Path workingDirectory) {
        this(baseUrl, objectMapper, toolRegistry, permissionService,
                agentRegistry, workingDirectory, null, null);
    }

    /**
     * Dual mode constructor - uses DirectLlmClient when baseUrl is null.
     */
    public AgenticChatLoop(String baseUrl, ObjectMapper objectMapper,
                            ToolRegistry toolRegistry, PermissionService permissionService,
                            AgentRegistry agentRegistry, Path workingDirectory,
                            DirectLlmClient directLlmClient) {
        this(baseUrl, objectMapper, toolRegistry, permissionService,
                agentRegistry, workingDirectory, directLlmClient, null);
    }

    /**
     * Full constructor with background process manager.
     */
    public AgenticChatLoop(String baseUrl, ObjectMapper objectMapper,
                            ToolRegistry toolRegistry, PermissionService permissionService,
                            AgentRegistry agentRegistry, Path workingDirectory,
                            DirectLlmClient directLlmClient,
                            ai.kompile.cli.main.chat.tools.BackgroundProcessManager processManager) {
        this(baseUrl, objectMapper, toolRegistry, permissionService, agentRegistry,
                workingDirectory, directLlmClient, processManager, null);
    }

    /** Full constructor using the same skill registry owned by the normal ChatRepl. */
    public AgenticChatLoop(String baseUrl, ObjectMapper objectMapper,
                            ToolRegistry toolRegistry, PermissionService permissionService,
                            AgentRegistry agentRegistry, Path workingDirectory,
                            DirectLlmClient directLlmClient,
                            ai.kompile.cli.main.chat.tools.BackgroundProcessManager processManager,
                            SkillRegistry skillRegistry) {
        this.baseUrl = baseUrl;
        this.httpClient = ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient(Duration.ofSeconds(10));
        this.objectMapper = objectMapper;
        this.toolRegistry = toolRegistry;
        this.permissionService = permissionService;
        this.agentRegistry = agentRegistry;
        this.workingDirectory = workingDirectory;
        this.renderer = new TerminalRenderer();
        this.asciiRenderer = new AsciiRenderer(this.renderer);
        this.truncator = new OutputTruncator();
        this.compactionService = new CompactionService(objectMapper);
        this.conversationLedger = new ConversationLedger(objectMapper);
        this.directLlmClient = directLlmClient;
        this.processManager = processManager;
        this.sidePanelManager = findSidePanelManager(toolRegistry);

        // Set up exit callback for background process notifications
        if (processManager != null) {
            final TerminalRenderer r = this.renderer;
            Consumer<ai.kompile.cli.main.chat.tools.BackgroundProcessManager.ProcessEntry> exitCallback =
                    sessionContext.wrapConsumer(entry -> {
                String durationStr = ai.kompile.cli.main.chat.tools.ProcessManagementTool.formatDuration(
                        entry.getDuration());
                String desc = entry.getDescription() != null ? entry.getDescription() : entry.getCommand();
                int code = entry.getExitCode() != null ? entry.getExitCode() : -1;

                String notification;
                if (code == 0) {
                    notification = r.dim("[process:" + entry.getId() + "] exited with code 0 (took "
                            + durationStr + ") — \"" + desc + "\"");
                } else {
                    notification = r.red("[process:" + entry.getId() + "] exited with code " + code
                            + " (took " + durationStr + ") — \"" + desc + "\"");
                }
                emitLine("");
                emitLine(notification);
                emitLine("");
            });
            processManager.setExitCallback(exitCallback::accept);
        }

        // Initialize current agent config with default
        this.currentAgentConfig = agentRegistry.getDefault();

        SkillRegistry effectiveSkills = skillRegistry != null
                ? skillRegistry : ProjectChatContext.load(workingDirectory).skillRegistry();
        this.projectChatContext = ProjectChatContext.load(workingDirectory, effectiveSkills);
        this.agentsMdContent = projectChatContext.agentsMdContent();
        this.workflowController = new WorkflowController(
                workingDirectory, effectiveSkills, toolRegistry);
        this.workflowController.setTodoAutopilot(todoAutopilot);
        // setTodoAutopilot applies project startup settings; do not overwrite
        // a configured disable/interval with unconditional harness defaults.
    }

    private SidePanelManager findSidePanelManager(ToolRegistry registry) {
        CliTool sidePanelTool = registry != null ? registry.get("side_panel") : null;
        if (sidePanelTool instanceof SidePanelTool tool) {
            return tool.getSidePanelManager();
        }
        return null;
    }

    /**
     * Sets the session metrics tracker for recording tool calls, iterations, and token usage.
     */
    public void setSessionMetrics(ai.kompile.cli.main.chat.ChatSessionMetrics metrics) {
        this.sessionMetrics = metrics;
        if (metrics != null && directLlmClient != null) {
            // A long turn (a Claude Code turn is one provider call) refreshes its quota with its requests.
            metrics.setUsageRecordedListener(() -> sampleQuota(directLlmClient.getChatConfig(), true));
            refreshContextDisplayWindow(resolvedContextWindowTokens());
            restoreClaudeContextUsageIfCurrent();
            restoreAgyContextUsageIfCurrent();
        }
    }

    private String contextDisplayModelKey() {
        return directLlmClient.getConfiguredProvider() + "/" + activeModel();
    }

    private void refreshContextDisplayWindow(int window) {
        if (sessionMetrics == null) return;
        ChatConfig config = directLlmClient.getChatConfig();
        if (config == null) return; // A transport-only client need not expose local model metadata.
        boolean provisional = config.getContextWindowTokens() <= 0
                && directLlmClient.reportedNativeLimits(activeModelOverride()) == null
                && contextResolver.isContextWindowProvisional(config, activeModelOverride());
        sessionMetrics.recordContextWindow(contextDisplayModelKey(), window, provisional,
                directLlmClient.claudeHasConfiguredCompactWindow(activeModelOverride()));
    }

    /**
     * Sets the performance harness for multi-signal agent evaluation.
     * When set, each completed turn is evaluated asynchronously (escape detection,
     * judge LLM, thinking analysis) and scores feed into model routing.
     */
    public void setPerformanceHarness(PerformanceHarness harness) {
        this.performanceHarness = harness;
    }

    /**
     * Sets a callback to be fired once when the first output is produced.
     * The callback is consumed after firing (set to null).
     */
    public void setOnFirstOutput(Runnable onFirstOutput) {
        this.onFirstOutput = onFirstOutput;
    }

    /** Install the request-scoped progress tap (used by ChatMessageHandler per turn). */
    public void setForegroundProgress(ForegroundRequestProgress progress) {
        this.foregroundProgress = progress;
    }

    private java.util.function.Supplier<java.util.function.Predicate<ProviderChatFailure>> providerFailoverFactory;

    /** Each turn receives its own bounded failover budget; children install their own policy. */
    public void setProviderFailoverFactory(
            java.util.function.Supplier<java.util.function.Predicate<ProviderChatFailure>> factory) {
        this.providerFailoverFactory = factory;
    }

    private volatile String activeLiveSessionId;
    private final Path liveConversationsDir = KompileHome.homeDirectory().toPath().resolve("conversations");

    public void setToolActivityListener(ToolActivityListener listener) {
        this.toolActivityListener = listener;
    }

    public void setJudgeToolCallInterceptor(ToolCallInterceptor interceptor) {
        this.judgeToolCallInterceptor = interceptor;
    }

    public void setEnforcerToolCallInterceptor(ToolCallInterceptor interceptor) {
        this.enforcerToolCallInterceptor = interceptor;
        if (inlineEnforcer == null) {
            this.inlineEnforcerEnabled = interceptor != null;
            this.inlineEnforcerRequested = interceptor != null;
        }
    }

    public void setSupervisorFeedbackHandler(SupervisorFeedbackHandler handler) {
        this.supervisorFeedbackHandler = handler;
    }

    /**
     * Bind the session's shared coordination state so the compile-error auto-fix
     * can see which agents hold edit locks and acquire/release on the session's
     * behalf when the harness keeps a turn open to repair a failed build.
     */
    public void setCoordinationManager(
            ai.kompile.cli.main.coordination.CoordinationStateManager manager) {
        this.coordinationManager = manager;
    }

    /** Bind the session's user-judge control (guidance + one-shot override). */
    public void setJudgeControl(ai.kompile.cli.main.chat.enforcer.JudgeControl control) {
        this.judgeControl = control;
    }

    /**
     * Bind the direction judge. When present (and enabled), the loop periodically asks it
     * whether the conversation is still moving toward the user's goal; drift verdicts
     * redirect the agent in place and, after the redirect budget is exhausted, halt the
     * turn via the supervisor feedback lane. The judge must already be configured and
     * enabled by the caller — the loop never constructs or enables one implicitly.
     */
    public void setDirectionJudge(ai.kompile.cli.main.chat.enforcer.DirectionJudge judge) {
        this.directionJudge = judge;
    }

    public ai.kompile.cli.main.chat.enforcer.DirectionJudge getDirectionJudge() {
        return directionJudge;
    }

    /**
     * Bind the deflection monitor. When present and enabled, the loop checks every model
     * iteration's output for non-ownership claims without receipts and feeds the mandate
     * back in place; after the correction budget, the turn is blocked through the
     * supervisor feedback lane. The monitor must already be configured and enabled by the
     * caller — the loop never constructs or enables one implicitly.
     */
    public void setDeflectionMonitor(
            ai.kompile.cli.main.chat.enforcer.deflection.DeflectionMonitor monitor,
            int maxCorrections) {
        this.deflectionMonitor = monitor;
        this.deflectionMaxCorrections = Math.max(0, Math.min(4, maxCorrections));
    }

    public ai.kompile.cli.main.chat.enforcer.deflection.DeflectionMonitor getDeflectionMonitor() {
        return deflectionMonitor;
    }

    /**
     * Enable or disable the deterministic evidence-carrying completion claim gate
     * ({@link ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate}). Opt-in so
     * callers control when post-edit verification receipts are required before accepting
     * affirmative test/build completion claims.
     */
    public void setCompletionClaimGateEnabled(boolean enabled) {
        setCompletionClaimGateEnabled(enabled,
                ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate.DEFAULT_MAX_CORRECTIONS);
    }

    public void setCompletionClaimGateEnabled(boolean enabled, int maxCorrections) {
        this.completionClaimGateEnabled = enabled;
        this.completionClaimGateMaxCorrections = Math.max(0, Math.min(
                ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate.HARD_MAX_CORRECTIONS,
                maxCorrections));
    }

    public boolean isCompletionClaimGateEnabled() {
        return completionClaimGateEnabled;
    }

    public int getCompletionClaimCorrectionsThisTurn() {
        return completionClaimCorrections;
    }

    public ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate.Tracker getCompletionClaimTracker() {
        return completionClaimTracker;
    }

    /**
     * Allow or suppress the memory-before-response mandate for this loop regardless of the
     * project config. Only for loops whose turns never answer a user (evaluation harnesses);
     * user-facing chats leave it allowed and opt out through {@code /enforcer memory off}.
     */
    public void setMemoryMandateAllowed(boolean allowed) {
        this.memoryMandateAllowed = allowed;
    }

    public void setInlineEnforcerActivityListener(Consumer<String> listener) {
        this.inlineEnforcerActivityListener = listener;
    }

    /**
     * Observe raw assistant text chunks before terminal markdown rendering. Direct
     * model clients already expose their raw stream; this closes the equivalent
     * server-SSE gap for headless transports.
     */
    public void setAssistantDeltaListener(Consumer<String> listener) {
        this.assistantDeltaListener = listener;
    }

    public void setServerEventListener(ServerEventListener listener) {
        this.serverEventListener = listener;
    }

    private void notifyAssistantDelta(String chunk) {
        Consumer<String> listener = assistantDeltaListener;
        if (listener == null || chunk == null || chunk.isEmpty()) return;
        try {
            listener.accept(chunk);
        } catch (RuntimeException ignored) {
            // Output observers are transport concerns and must not fail the model turn.
        }
    }

    /**
     * Set pending attachments for the next chat turn.
     * They will be consumed (sent once) on the first direct-mode LLM call.
     */
    public void setPendingAttachments(List<AttachmentInput> attachments) {
        this.pendingAttachments = attachments;
    }

    /**
     * Fire the onFirstOutput callback if set, then clear it.
     */
    private void fireFirstOutput() {
        Runnable cb = this.onFirstOutput;
        if (cb != null) {
            this.onFirstOutput = null;
            cb.run();
        }
    }

    /** Print without damaging an active JLine input buffer, or retain it after Ctrl+B. */
    private void emitLine(String line) {
        Consumer<String> background = backgroundOutputConsumer.get();
        if (background != null) {
            background.accept((line == null ? "" : line) + System.lineSeparator());
            return;
        }
        ChatCompleter.printAbove(line);
    }

    /** Provider messages share the transcript's identity/lifecycle, never the alert lane. */
    private void emitProviderMessage(String classic, boolean error) {
        String text = TerminalRenderer.printableToolOutput(classic);
        Instant timestamp = Instant.now();
        ChatDisplayBlock block = new ChatDisplayBlock(
                "notice:" + conversationSessionId + ":" + transcriptBlockSequence.incrementAndGet(),
                "notice", "", text, classic,
                List.of(new ChatDisplayBlock.Section("body", "notice", "", text, classic)),
                error, false, timestamp);
        if (!publishForegroundBlock(block)) {
            emitLine(renderer.attachMessageTimestamp("notice", classic, timestamp, false));
        }
    }

    private void setForegroundActivity(String activity) {
        if (backgroundOutputConsumer.get() == null) {
            ChatCompleter.setActivity(activity);
        }
    }

    /** Supply queued user guidance from the owning normal-REPL session. */
    public void setQueuedMessageSupplier(Supplier<QueuedInput> supplier) {
        this.queuedMessageSupplier = supplier != null ? supplier : () -> null;
    }

    /**
     * Install the owning session's backgrounding hook so tools can detach their
     * own blocking work on the agent's initiative (the model-facing equivalent
     * of the user pressing Ctrl+B). The supplier must be safe to call from the
     * tool worker thread and return false whenever the transfer was rejected.
     */
    public void setSelfBackgroundRequest(BooleanSupplier selfBackgroundRequest) {
        this.selfBackgroundRequest = selfBackgroundRequest != null ? selfBackgroundRequest : () -> false;
    }

    /** Apply active session and project reminders at the provider request boundary. */
    public void setReminderManager(ReminderManager reminderManager) {
        this.reminderManager = reminderManager;
        bindReminderConstraints(inlineEnforcer);
    }

    private record ToolDetach(Consumer<String> output, Runnable detached,
                              Consumer<ToolResult> completed, Runnable rejected) { }
    private final Object backgroundTransferLock = new Object();
    /** Claude owns these calls; they need its native control, not a local worker transfer. */
    private final java.util.Set<String> claudeBackgroundableCalls = new java.util.HashSet<>();
    private boolean claudeBackgroundRequestPending;
    private final java.util.Set<Runnable> detachedInvocations = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Owning live harness shutdown; detached children must not outlive their session. */
    public void cancelDetachedInvocations() {
        for (Runnable cancel : detachedInvocations) cancel.run();
        detachedInvocations.clear();
    }

    /** Request a transfer of the currently blocking invocation, never a later invocation. */
    public boolean requestBackgroundActiveTurn(Consumer<String> output, Runnable detached,
                                                Consumer<ToolResult> completed, Runnable rejected) {
        synchronized (backgroundTransferLock) {
            if (!backgroundableToolPhase.get() || toolDetach.get() != null) return false;
            toolDetach.set(new ToolDetach(output, detached, completed, rejected));
            return true;
        }
    }

    private ToolDetach claimBackgroundTransfer(boolean alreadyCompleted) {
        synchronized (backgroundTransferLock) {
            return !alreadyCompleted && backgroundableToolPhase.get() ? toolDetach.getAndSet(null) : null;
        }
    }
    private final AtomicReference<ToolDetach> toolDetach = new AtomicReference<>();

    public void backgroundActiveTurn(Consumer<String> output, Runnable detached,
                                     Consumer<ToolResult> completed) {
        backgroundActiveTurn(output);
        toolDetach.set(new ToolDetach(output, detached, completed, () -> { }));
    }

    /** Route subsequent turn output to a retained background task. */
    public void backgroundActiveTurn(Consumer<String> outputConsumer) {
        if (outputConsumer != null) {
            backgroundOutputConsumer.set(outputConsumer);
            ChatCompleter.setActivity(null);
        }
    }

    /**
     * True only while a backgroundable tool's invocation is synchronously in
     * flight (the phase Ctrl+B and the agent's own background parameter detach).
     * Main-model thinking and retained interactive follow-ups are deliberately
     * excluded: neither owns the foreground work these are meant to detach.
     */
    public boolean isBackgroundableToolPhaseActive() {
        synchronized (backgroundTransferLock) {
            return backgroundableToolPhase.get()
                    || (!claudeBackgroundRequestPending && !claudeBackgroundableCalls.isEmpty());
        }
    }

    /** Submit native Ctrl+B without surrendering the provider turn's single owner. */
    public boolean requestClaudeBackground(Runnable accepted, Consumer<String> notice) {
        java.util.Set<String> requested;
        synchronized (backgroundTransferLock) {
            if (directLlmClient == null || claudeBackgroundRequestPending
                    || claudeBackgroundableCalls.isEmpty()) return false;
            claudeBackgroundRequestPending = true;
            requested = java.util.Set.copyOf(claudeBackgroundableCalls);
        }
        notifyBackgroundEligibility();
        directLlmClient.backgroundClaudeTasks().whenComplete((ignored, failure) -> sessionContext.wrap(() -> {
            synchronized (backgroundTransferLock) {
                claudeBackgroundRequestPending = false;
                if (failure == null) {
                    claudeBackgroundableCalls.removeAll(requested);
                }
            }
            if (failure == null) accepted.run();
            notifyBackgroundEligibility();
            Throwable problem = failure;
            while (problem != null && problem.getCause() != null) problem = problem.getCause();
            notice.accept(problem == null
                    ? "Claude work backgrounded; the conversation can continue. ↓ selects its task row."
                    : "Claude could not background work: " + (problem.getMessage() == null
                            ? problem.getClass().getSimpleName() : problem.getMessage()));
        }).run());
        return true;
    }

    private void trackClaudeBackgroundableCall(String callId, String name, boolean started) {
        boolean changed;
        synchronized (backgroundTransferLock) {
            // Claude routes Kompile's task/bash tools under the mcp__kompile__ prefix.
            // They block exactly like the native Agent/Task/Bash calls, so Ctrl+B must
            // offer the same native background control for them. Eligibility is only an
            // offer: acceptance still depends on Claude's own background_tasks control,
            // which rejects it when its CLI cannot detach the call.
            changed = started && isClaudeBackgroundableName(name)
                    ? claudeBackgroundableCalls.add(callId) : claudeBackgroundableCalls.remove(callId);
        }
        if (changed) notifyBackgroundEligibility();
    }

    /** Background-offer names on the Claude route, including Kompile's MCP namespaced tools. */
    static boolean isClaudeBackgroundableName(String name) {
        if (name == null || name.isBlank()) return false;
        if ("Agent".equals(name) || "Task".equals(name) || "Bash".equals(name)) return true;
        if (name.startsWith("mcp__kompile__")) {
            String tool = name.substring("mcp__kompile__".length());
            return "task".equals(tool) || "multi_task".equals(tool) || "quorum_task".equals(tool)
                    || "bash".equals(tool) || "task".equalsIgnoreCase(tool);
        }
        return false;
    }

    /** Repaint the owning REPL when local or Claude-native background eligibility changes. */
    public void setBackgroundEligibilityListener(Runnable listener) {
        backgroundEligibilityListener = listener != null ? listener : () -> { };
    }

    private void setBackgroundableToolPhase(boolean active) {
        ToolDetach rejected = null;
        synchronized (backgroundTransferLock) {
            if (backgroundableToolPhase.getAndSet(active) == active) return;
            if (!active) rejected = toolDetach.getAndSet(null);
        }
        if (rejected != null) {
            try { rejected.rejected().run(); }
            catch (RuntimeException ignored) { /* observational callback */ }
        }
        notifyBackgroundEligibility();
    }

    private void notifyBackgroundEligibility() {
        try {
            backgroundEligibilityListener.run();
        } catch (RuntimeException ignored) {
            // UI observers must never fail the tool invocation.
        }
    }

    /** Restore foreground output routing after the owning turn terminates. */
    public void clearBackgroundOutput() {
        backgroundOutputConsumer.set(null);
        toolDetach.set(null);
    }

    boolean isOutputBackgrounded() {
        return backgroundOutputConsumer.get() != null;
    }

    private QueuedInput claimQueuedMessage() {
        Supplier<QueuedInput> supplier = queuedMessageSupplier;
        return supplier != null ? supplier.get() : null;
    }

    /**
     * Sets the cancel signal for interrupting in-progress operations.
     * The signal is checked between agentic iterations and during LLM streaming.
     */
    public void setCancelSignal(AtomicBoolean cancelSignal) {
        this.cancelSignal = cancelSignal;
        if (directLlmClient != null) {
            directLlmClient.setCancelSignal(cancelSignal);
        }
    }

    /** Label a cancelled turn shows in the transcript and records in its reply. */
    public void setStopLabel(String label) {
        this.stopLabel = label == null || label.isBlank() ? DEFAULT_STOP_LABEL : label;
    }

    public String getStopLabel() {
        return stopLabel;
    }

    /** Interrupts a blocking server stream and asks the server to kill its agent process. */
    public void cancelActiveTurn() {
        AtomicBoolean signal = cancelSignal;
        if (signal != null) {
            signal.set(true);
        }
        AtomicBoolean toolAbort = activeToolAbortSignal.get();
        if (toolAbort != null) {
            toolAbort.set(true);
        }
        InputStream responseBody = activeResponseBody.getAndSet(null);
        if (responseBody != null) {
            try {
                responseBody.close();
            } catch (IOException ignored) {
                // The stream owner will observe the cancellation signal.
            }
        }
        String processId = activeRemoteProcessId.getAndSet(null);
        if (processId != null && !processId.isBlank() && baseUrl != null && !baseUrl.isBlank()) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/agents/chat/cancel/" + processId))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .timeout(Duration.ofSeconds(5))
                        .build();
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            } catch (Exception ignored) {
                // Local stream closure remains effective if remote cleanup is unavailable.
            }
        }
    }

    /** Attach a cooperative controller for a production crawl run. */
    public void setRunController(AgentRunController controller) {
        this.runController = controller;
    }

    public AgentRunController getRunController() {
        return runController;
    }

    /**
     * Make this the chat's agent, e.g. when a role is assigned. Its next turn
     * runs as it, and compaction and model routing use it from now on.
     */
    public void setAgentConfig(AgentConfig agentConfig) {
        this.currentAgentConfig = agentConfig;
    }

    /**
     * The chat's agent: the one its turns run as.
     */
    public AgentConfig getCurrentAgentConfig() {
        return currentAgentConfig;
    }

    /**
     * The agent a turn named {@code agentName} runs as, made the chat's agent.
     * The chat's agent answers to its own name, so a role assigned with
     * {@link #setAgentConfig} keeps its prompt and tools. Another name selects
     * the registered agent, else the role, of that name, and an unknown one
     * the default agent.
     */
    private AgentConfig selectAgent(String agentName) {
        AgentConfig current = currentAgentConfig;
        if (current != null && (agentName == null || agentName.isBlank()
                || agentName.equals(current.getName()))) {
            return current;
        }
        AgentConfig selected = null;
        if (agentName != null && !agentName.isBlank()) {
            selected = agentRegistry.get(agentName);
            if (selected == null) {
                selected = agentRegistry.getAgentForRole(agentName);
            }
        }
        if (selected == null) {
            selected = agentRegistry.getDefault();
        }
        currentAgentConfig = selected;
        return selected;
    }

    /** The agent the running turn uses, else the chat's agent. */
    private AgentConfig activeAgentConfig() {
        AgentConfig turn = turnAgentConfig;
        return turn != null ? turn : currentAgentConfig;
    }

    /** Snapshot the actual request route, including an agent-level model override. */
    public ChatConfig failoverSourceConfig() {
        if (directLlmClient == null) return null;
        ChatConfig source = new ChatConfig();
        source.applyLlmSettingsFrom(directLlmClient.getChatConfig());
        if (activeModelOverride() != null) source.setModel(activeModelOverride());
        return source;
    }

    public boolean isFailoverModelAllowed(String model) {
        AgentConfig agent = activeAgentConfig();
        return agent == null || agent.isModelAllowed(model);
    }

    private String turnFailoverModel;

    /** The active agent's model override, or the fallback selected inside this turn. */
    private String activeModelOverride() {
        if (turnFailoverModel != null) return turnFailoverModel;
        AgentConfig agent = activeAgentConfig();
        String model = agent == null ? null : agent.getModelOverride();
        return model == null || model.isBlank() ? null : model;
    }

    /**
     * Enable or disable planning mode. When enabled, the agent first runs a
     * read-only planning pass (planner agent), then asks the user to approve
     * before executing with the coder agent.
     */
    public void setPlanningMode(boolean planningMode) {
        this.planningMode = planningMode;
        if (planningMode) {
            this.exitPlanModeTool = new ExitPlanModeTool();
            toolRegistry.register(exitPlanModeTool);
        } else if (exitPlanModeTool != null) {
            toolRegistry.unregister("exit_plan_mode");
            exitPlanModeTool = null;
        }
    }

    /**
     * Whether planning mode is currently active.
     */
    public boolean isPlanningMode() {
        return planningMode;
    }

    // ── Inline enforcer ─────────────────────────────────────────────────────

    /**
     * Set the inline policy evaluator for this chat loop. When enabled, every LLM response
     * is checked against the configured rules; an LLM judge also receives active reminder
     * constraints. Violations trigger automatic correction attempts.
     */
    public void setInlineEnforcer(EnforcerEvaluator evaluator,
                                   EnforcerPolicy policy,
                                   int maxCorrections) {
        this.inlineEnforcer = evaluator;
        this.inlineEnforcerPolicy = policy;
        // Clearing readiness (e.g. a reload failure) is not a user request to disable policy.
        if (evaluator != null || policy != null) this.inlineEnforcerRequested = true;
        this.inlineEnforcerMaxCorrections = maxCorrections;
        boolean wasEnabled = this.inlineEnforcerEnabled;
        this.inlineEnforcerEnabled = evaluator != null && evaluator.isAvailable();
        bindReminderConstraints(evaluator);
        this.enforcerToolCallInterceptor = evaluator == null ? null
                : (userPrompt, assistantContext, toolName, toolInput) ->
                        evaluateInlineToolCall(evaluator, policy, userPrompt,
                                assistantContext, toolName, toolInput);
        // setInlineEnforcer() and setInlineEnforcerEnabled() are called back-to-back
        // for one logical transition (e.g. ChatRepl.clearInlineJudgePolicy) — announce
        // it once, and label it as the enforcer lane, not the judge: this is inline
        // tool-call policy readiness, unrelated to judgeControl/judgeGloballyEnabled,
        // which is the judge's own "[state]" event handled in ChatRepl.
        if (this.inlineEnforcerEnabled != wasEnabled) {
            emitInlineEnforcerActivity("[enforcer state] "
                    + (inlineEnforcerEnabled ? "ready" : "disabled"));
        }
    }

    private void bindReminderConstraints(EnforcerEvaluator evaluator) {
        if (evaluator instanceof EnforcerJudge judge) {
            ReminderManager reminders = reminderManager;
            judge.setReminderSupplier(reminders == null ? null : reminders::enforcementConstraints);
            judge.setWorkflowMemorySupplier(workflowController::activeMemoryConstraints);
            judge.setTaskStateSupplier(() -> {
                String transcript = ai.kompile.cli.main.chat.TranscriptLogScope.currentTranscriptId();
                return ai.kompile.cli.main.chat.enforcer.JudgeBookkeeping.taskState(
                        transcript != null ? transcript : conversationSessionId, workingDirectory);
            });
        }
    }

    private EnforcerToolCallDecision evaluateInlineToolCall(
            EnforcerEvaluator evaluator, EnforcerPolicy policy,
            String userPrompt, String assistantContext,
            String toolName, String toolInput) throws Exception {
        if (!(evaluator instanceof EnforcerJudge) && !(evaluator instanceof EnforcerJudge.CapturedEvaluator)) {
            return evaluator.evaluateToolCall(toolName, toolInput, policy);
        }
        List<EnforcerConversationContext.Message> messages = new ArrayList<>(2);
        if (userPrompt != null && !userPrompt.isBlank()) {
            messages.add(new EnforcerConversationContext.Message("user", userPrompt));
        }
        if (assistantContext != null && !assistantContext.isBlank()) {
            messages.add(new EnforcerConversationContext.Message("assistant", assistantContext));
        }
        var context = EnforcerConversationContext.of(messages);
        return evaluator instanceof EnforcerJudge.CapturedEvaluator captured
                ? captured.evaluateToolCall(toolName, toolInput, policy, context)
                : ((EnforcerJudge) evaluator).evaluateToolCall(toolName, toolInput, policy, context);
    }

    /**
     * Toggle enforcer on/off without changing configuration.
     */
    public void setInlineEnforcerEnabled(boolean enabled) {
        this.inlineEnforcerRequested = enabled;
        boolean wasEnabled = this.inlineEnforcerEnabled;
        this.inlineEnforcerEnabled = enabled && inlineEnforcer != null;
        if (this.inlineEnforcerEnabled != wasEnabled) {
            emitInlineEnforcerActivity("[enforcer state] "
                    + (inlineEnforcerEnabled ? "ready" : "disabled"));
        }
    }

    public boolean isInlineEnforcerEnabled() {
        return inlineEnforcerEnabled;
    }

    public String describeInlineEnforcer() {
        if (inlineEnforcer == null) return null;
        return inlineEnforcer.describe();
    }

    private void emitInlineEnforcerActivity(String event) {
        Consumer<String> listener = inlineEnforcerActivityListener;
        if (listener == null || event == null || event.isBlank()) return;
        try {
            listener.accept(event);
        } catch (RuntimeException ignored) {
            // Monitoring must not change enforcement semantics.
        }
    }

    /**
     * Check if cancellation has been requested.
     */
    private boolean isCancelled() {
        AtomicBoolean signal = this.cancelSignal;
        return signal != null && signal.get();
    }

    /**
     * Whether this loop operates in direct LLM mode (no server).
     */
    public boolean isDirectMode() {
        return directLlmClient != null && (baseUrl == null || baseUrl.isEmpty());
    }

    /**
     * After a restart, continue the Claude Code session that holds exactly this
     * conversation instead of restoring the history into a new one.
     */
    private void resumeClaudeNativeSessionIfCurrent() {
        if (!isDirectMode() || !directLlmClient.getChatConfig().isClaudeCliNative()
                || directLlmClient.claudeNativeSession() != null) {
            return;
        }
        ConversationLedger.NativeSession saved =
                conversationLedger.resumableNativeSession(CLAUDE_NATIVE_TRANSPORT);
        if (saved != null) {
            directLlmClient.resumeClaudeNativeSession(
                    saved.sessionId(), saved.instructionsDigest());
        }
    }

    /** Restore counters before the first prompt, but only for the native session we can resume. */
    private void restoreClaudeContextUsageIfCurrent() {
        if (!isDirectMode() || !claudeCodeRoute(activeModelOverride())) return;
        ConversationLedger.NativeSession saved =
                conversationLedger.resumableNativeSession(CLAUDE_NATIVE_TRANSPORT);
        ConversationLedger.NativeContextUsage usage = saved == null ? null : saved.contextUsage();
        if (usage == null || !Objects.equals(usage.model(), activeModel())) return;
        directLlmClient.restoreClaudeReportedLimits(usage.model(),
                new ModelContextResolver.ModelLimits(usage.contextWindow(), usage.maxOutputTokens()));
        lastReportedInputTokens = Math.max(0L, usage.inputTokens());
        lastReportedHistoryTokens = Math.max(0L, usage.historyTokens());
        lastReportedCheckpoint = conversationLedger.snapshot().checkpoint();
        lastMeasuredClaudeSession = saved;
        refreshCompactionBudget(activeAgentConfig());
        if (sessionMetrics != null) sessionMetrics.recordContextInputTokens(lastReportedInputTokens);
    }

    private void resumeAgyNativeSessionIfCurrent(String sessionId) {
        if (!isDirectMode() || !directLlmClient.getChatConfig().isAgyCliNative()
                || directLlmClient.agyNativeSession() != null) {
            return;
        }
        ConversationLedger.NativeSession saved =
                conversationLedger.resumableNativeSession(AGY_NATIVE_TRANSPORT);
        String agySessionId = saved == null ? null : saved.sessionId();
        if (agySessionId == null || agySessionId.isBlank()) {
            String harvested = ai.kompile.cli.main.chat.ChatHistory.resolveNativeSessionId(sessionId, "agy");
            if (harvested != null && !harvested.isBlank() && agyNativeDbExists(harvested)) {
                agySessionId = harvested;
            }
        }
        if (agySessionId != null && !agySessionId.isBlank()) {
            directLlmClient.resumeAgyNativeSession(agySessionId);
        }
    }

    private static boolean agyNativeDbExists(String agySessionId) {
        if (agySessionId == null || agySessionId.isBlank()) {
            return false;
        }
        if (new ai.kompile.cli.common.chat.sources.adapters.AgyAdapter().resolveAppDataDir(agySessionId).isPresent()) {
            return true;
        }
        String home = System.getProperty("user.home");
        if (home == null || home.isBlank()) {
            return false;
        }
        return java.nio.file.Files.isRegularFile(
                java.nio.file.Path.of(home, ".gemini", "antigravity-cli", "conversations", agySessionId + ".db"))
                || java.nio.file.Files.isRegularFile(
                java.nio.file.Path.of(home, ".gemini", "antigravity", "conversations", agySessionId + ".db"))
                || java.nio.file.Files.isRegularFile(
                java.nio.file.Path.of(home, ".gemini", "antigravity", "conversations", agySessionId + ".pb"));
    }

    private void restoreAgyContextUsageIfCurrent() {
        if (!isDirectMode() || directLlmClient.getChatConfig() == null
                || !directLlmClient.getChatConfig().isAgyCliNative()) {
            return;
        }
        ConversationLedger.NativeSession saved =
                conversationLedger.resumableNativeSession(AGY_NATIVE_TRANSPORT);
        ConversationLedger.NativeContextUsage usage = saved == null ? null : saved.contextUsage();
        if (usage == null || !Objects.equals(usage.model(), activeModel())) return;
        directLlmClient.restoreAgyReportedLimits(usage.model(),
                new ModelContextResolver.ModelLimits(usage.contextWindow(), usage.maxOutputTokens()));
        lastReportedInputTokens = Math.max(0L, usage.inputTokens());
        lastReportedHistoryTokens = Math.max(0L, usage.historyTokens());
        lastReportedCheckpoint = conversationLedger.snapshot().checkpoint();
        refreshCompactionBudget(activeAgentConfig());
        if (sessionMetrics != null && lastReportedInputTokens > 0L) {
            sessionMetrics.recordContextInputTokens(lastReportedInputTokens);
        }
    }

    private void recordAgyNativeSession(String sessionId, StreamResult result) {
        if (result == null || result.agyNativeSession == null || result.agyNativeSession.isBlank()) {
            return;
        }
        try {
            ModelContextResolver.ModelLimits limits = directLlmClient.agyReportedLimits(activeModelOverride());
            ConversationLedger.NativeContextUsage usage = null;
            if ((limits != null && limits.contextWindow() > 0) || result.contextInputTokens > 0L) {
                usage = new ConversationLedger.NativeContextUsage(
                        activeModel(),
                        Math.max(0L, result.contextInputTokens),
                        result.contextInputTokens > 0L ? lastReportedHistoryTokens : 0L,
                        limits == null ? 0 : limits.contextWindow(),
                        limits == null ? 0 : limits.maxOutputTokens());
            }
            conversationLedger.recordNativeSession(AGY_NATIVE_TRANSPORT,
                    result.agyNativeSession, null, usage);
        } catch (Exception ignored) {
            // Best-effort: still link the Kompile transcript below even if ledger persistence failed.
        }
        if (sessionId != null && !sessionId.isBlank()) {
            try {
                ai.kompile.cli.main.chat.ChatHistory.recordNativeSessionId(sessionId, result.agyNativeSession);
            } catch (Exception ignored) {
                // Best-effort transcript linking.
            }
        }
    }

    /**
     * Consume any assistant output produced before a turn threw (for example when
     * durable ledger persistence failed on ENOSPC), so callers can still attempt
     * best-effort transcript logging.
     */
    public String consumePartialTurnResponse() {
        String partial = lastPartialTurnResponse;
        lastPartialTurnResponse = null;
        return partial;
    }

    /**
     * Consume the model reasoning/thinking captured during the most recent turn
     * so transcript writers can persist it alongside the assistant response.
     */
    public String consumeTurnThinking() {
        String thinking = lastTurnThinking;
        lastTurnThinking = null;
        return thinking;
    }

    private void resetTurnThinking() {
        synchronized (currentTurnThinking) {
            currentTurnThinking.setLength(0);
            currentTurnThinkingBoundary = false;
        }
        lastTurnThinking = null;
    }

    private void appendTurnThinking(String chunk) {
        if (chunk == null || chunk.isEmpty()) return;
        synchronized (currentTurnThinking) {
            if (currentTurnThinkingBoundary && !currentTurnThinking.isEmpty()) {
                currentTurnThinking.append("\n\n");
            }
            currentTurnThinkingBoundary = false;
            currentTurnThinking.append(chunk);
        }
    }

    private void markTurnThinkingBoundary() {
        synchronized (currentTurnThinking) {
            if (!currentTurnThinking.isEmpty()) {
                currentTurnThinkingBoundary = true;
            }
        }
    }

    private void finalizeTurnThinking() {
        synchronized (currentTurnThinking) {
            String trimmed = currentTurnThinking.toString().trim();
            lastTurnThinking = trimmed.isEmpty() ? null : trimmed;
            currentTurnThinking.setLength(0);
            currentTurnThinkingBoundary = false;
        }
    }

    private void recordClaudeNativeSession(StreamResult result) {
        if (result.claudeNativeSession == null) return;
        ModelContextResolver.ModelLimits limits = directLlmClient.claudeReportedLimits(activeModelOverride());
        ConversationLedger.NativeContextUsage prior = lastMeasuredClaudeSession != null
                && Objects.equals(lastMeasuredClaudeSession.sessionId(), result.claudeNativeSession.sessionId())
                ? lastMeasuredClaudeSession.contextUsage() : null;
        if (prior != null && !Objects.equals(prior.model(), activeModel())) prior = null;
        long input = result.contextInputTokens > 0 ? result.contextInputTokens
                : prior == null ? 0 : prior.inputTokens();
        long history = result.contextInputTokens > 0 ? lastReportedHistoryTokens
                : prior == null ? 0 : prior.historyTokens();
        ConversationLedger.NativeContextUsage usage = new ConversationLedger.NativeContextUsage(
                activeModel(), input, history,
                limits == null ? 0 : limits.contextWindow(), limits == null ? 0 : limits.maxOutputTokens());
        conversationLedger.recordNativeSession(CLAUDE_NATIVE_TRANSPORT,
                result.claudeNativeSession.sessionId(), result.claudeNativeSession.instructionsDigest(), usage);
        lastMeasuredClaudeSession = conversationLedger.resumableNativeSession(CLAUDE_NATIVE_TRANSPORT);
    }

    /**
     * Build a cache-stable system prefix. Reusable agent/project/workflow instructions
     * precede session-local result paths, and the changing result inventory stays in the
     * durable index instead of rewriting this prompt after every tool call.
     */
    String buildSystemPrompt(AgentConfig agent) {
        PromptInjectionBudget.SystemPromptAssembly assembly =
                assembleSystemPrompt(agent, activePromptBudgetPolicy());
        lastSystemPromptAssembly = assembly;
        diagnosticSystemChars = (long) assembly.prompt().length();
        return assembly.prompt();
    }

    PromptInjectionBudget.SystemPromptAssembly assembleSystemPrompt(
            AgentConfig agent, PromptInjectionBudget.Policy policy) {
        StringBuilder sb = new StringBuilder();

        String rawBase = agent.getSystemPrompt();
        boolean compactCoder = policy.useCompactCoderPrompt()
                && "coder".equalsIgnoreCase(agent.getName())
                && rawBase != null && rawBase.length() > PromptInjectionBudget.COMPACT_LOCAL_CODER_PROMPT.length();
        String base = compactCoder ? PromptInjectionBudget.COMPACT_LOCAL_CODER_PROMPT : rawBase;
        long baseTokens = PromptInjectionBudget.estimateTokens(base);
        long baseSavedTokens = compactCoder
                ? Math.max(0L, PromptInjectionBudget.estimateTokens(rawBase) - baseTokens)
                : 0L;
        if (base != null && !base.isBlank()) {
            sb.append(base.strip());
        }

        String rawProject = projectChatContext.renderSystemPrompt(
                directLlmClient != null && directLlmClient.getChatConfig().isClaudeCliNative());
        long rawProjectTokens = PromptInjectionBudget.estimateTokens(rawProject);
        long projectTokens = 0L;
        long projectOmittedTokens = 0L;
        boolean omittedProject = false;
        boolean trimmedProject = false;
        if (!rawProject.isBlank()) {
            if (policy.maxProjectContextChars() <= 0) {
                omittedProject = true;
                projectOmittedTokens = rawProjectTokens;
            } else if (rawProject.length() > policy.maxProjectContextChars()) {
                trimmedProject = true;
                String trimmed = rawProject.substring(0, policy.maxProjectContextChars())
                        + "\n... (trimmed for local model context budget)";
                sb.append("\n\n").append(trimmed);
                projectTokens = PromptInjectionBudget.estimateTokens(trimmed);
                projectOmittedTokens = Math.max(0L, rawProjectTokens - projectTokens);
            } else {
                sb.append("\n\n").append(rawProject);
                projectTokens = rawProjectTokens;
            }
        }

        String workflowPrompt = workflowController.activeSystemPrompt();
        if (!workflowPrompt.isBlank()) {
            sb.append("\n\n").append(workflowPrompt);
            baseTokens += PromptInjectionBudget.estimateTokens(workflowPrompt);
        }

        if (toolRegistry != null && policy.profile() == PromptInjectionBudget.Profile.COMPACT_SMALL) {
            boolean hasMemory = toolRegistry.get(MemoryResponseMandate.MEMORY_TOOL) != null
                    && toolRegistry.getDynamicToolManager().isActive(MemoryResponseMandate.MEMORY_TOOL);
            boolean hasActivate = toolRegistry.get("activate_tools") != null;
            String compactHint = PromptInjectionBudget.compactToolNavigationHint(
                    hasMemory, hasActivate, toolRegistry.getDynamicToolManager().availableGroupNames());
            if (!compactHint.isBlank()) {
                sb.append("\n\n").append(compactHint);
                baseTokens += PromptInjectionBudget.estimateTokens(compactHint);
            }
        }

        if (toolRegistry != null && policy.profile() != PromptInjectionBudget.Profile.COMPACT_SMALL) {
            String ciUrl = ai.kompile.cli.common.routing.CompanionModuleDetector.detect()
                    .activeContextualIntelligenceUrl();
            String ciGuidance = ContextualIntelligenceGuidance.forActiveTools(toolRegistry.ids(), ciUrl);
            if (!ciGuidance.isBlank()) {
                sb.append("\n\n").append(ciGuidance);
                baseTokens += PromptInjectionBudget.estimateTokens(ciGuidance);
            }
        }

        // Workflow TEAM context (participants, models, routing, gates): changes
        // only when the user rebinds a model, so it belongs in this cache-stable
        // prefix. This is the harness acknowledging the team to the model; the
        // task tool still enforces every delegation in code.
        WorkflowSessionContext workflowTeam = WorkflowSessionContext.current();
        if (workflowTeam != null) {
            String teamSection = workflowTeam.systemPromptSection(
                    directLlmClient == null ? null : directLlmClient.getChatConfig());
            sb.append("\n\n").append(teamSection);
            baseTokens += PromptInjectionBudget.estimateTokens(teamSection);
        }

        if (toolResultStore != null && policy.profile() != PromptInjectionBudget.Profile.COMPACT_SMALL) {
            StringBuilder toolFiles = new StringBuilder();
            toolFiles.append("# Tool Result Files\n\n");
            toolFiles.append("All tool call outputs for this session are saved to: ")
                    .append(toolResultStore.getResultDir()).append("\n");
            toolFiles.append("After context compaction, use the `read` tool with a saved result path.\n");
            toolFiles.append("Use `glob` with pattern \"").append(toolResultStore.getResultDir())
                    .append("/*.txt\" to list results, or read ")
                    .append(toolResultStore.getResultDir().resolve("_index.txt"))
                    .append(" for the complete index.\n");
            sb.append("\n\n").append(toolFiles);
            baseTokens += PromptInjectionBudget.estimateTokens(toolFiles.toString());
        }

        return new PromptInjectionBudget.SystemPromptAssembly(
                sb.toString(),
                baseTokens,
                baseSavedTokens,
                projectTokens,
                projectOmittedTokens,
                compactCoder,
                omittedProject,
                trimmedProject);
    }

    public void setPromptContextListener(java.util.function.Consumer<PromptInjectionBudget.Report> listener) {
        this.promptContextListener = listener;
    }

    public void setCompactionEventListener(java.util.function.Consumer<CompactionEvent> listener) {
        this.compactionEventListener = listener;
    }

    public void setCompactionStartListener(java.util.function.Consumer<String> listener) {
        this.compactionStartListener = listener;
    }

    private void notifyCompactionStart(String message) {
        java.util.function.Consumer<String> listener = compactionStartListener;
        if (listener == null || message == null || message.isBlank()) return;
        try {
            listener.accept(message);
        } catch (RuntimeException ignored) {
            // Best-effort status callback.
        }
    }

    /** True when the most recent turn still had more output after auto-continuations ran out. */
    public boolean lastTurnHasMoreOutput() {
        return lastTurnHasMoreOutput;
    }

    private void emitCompactionEvent(int tokensBefore, int tokensAfter, String model,
                                     String summary, boolean usedFallback, String strategy) {
        java.util.function.Consumer<CompactionEvent> listener = compactionEventListener;
        if (listener == null) return;
        int window = resolvedContextWindowTokens();
        if (window <= 0) window = compactionService.getMaxTokens();
        try {
            listener.accept(new CompactionEvent(
                    tokensBefore, tokensAfter, window,
                    model == null ? activeModelForBudget() : model,
                    summary, usedFallback, strategy));
        } catch (RuntimeException ignored) {
            // Best-effort telemetry callback; never disrupt compaction commit.
        }
    }

    PromptInjectionBudget.Policy activePromptBudgetPolicy() {
        String model = activeModelForBudget();
        int window = compactionService.getMaxTokens();
        if (directLlmClient != null) {
            int resolved = resolvedContextWindowTokens();
            if (resolved > 0) {
                window = resolved;
            }
        }
        return PromptInjectionBudget.resolvePolicy(isLocalProviderRoute(), model, window);
    }

    private String activeModelForBudget() {
        String override = activeModelOverride();
        if (override != null && !override.isBlank()) {
            return override;
        }
        if (directLlmClient != null) {
            ChatConfig cfg = directLlmClient.getChatConfig();
            if (cfg != null && cfg.getModel() != null && !cfg.getModel().isBlank()) {
                return cfg.getModel();
            }
            String configured = directLlmClient.getConfiguredModel();
            if (configured != null && !configured.isBlank()) {
                return configured;
            }
        }
        return "";
    }

    private String activeProviderForBudget() {
        if (directLlmClient == null) return "";
        ChatConfig cfg = directLlmClient.getChatConfig();
        if (cfg != null && cfg.routeProvider() != null && !cfg.routeProvider().isBlank()) {
            return cfg.routeProvider();
        }
        String configured = directLlmClient.getConfiguredProvider();
        return configured == null ? "" : configured;
    }

    private void emitPromptContextNotice(long rawToolTokens, long effectiveToolTokens,
                                         int toolCount, boolean toolsCompacted,
                                         String outboundUserMessage) {
        PromptInjectionBudget.Policy policy = activePromptBudgetPolicy();
        PromptInjectionBudget.Report report = PromptInjectionBudget.buildReport(
                activeModelForBudget(),
                activeProviderForBudget(),
                policy,
                lastSystemPromptAssembly,
                rawToolTokens,
                effectiveToolTokens,
                toolCount,
                toolsCompacted,
                outboundUserMessage);
        if (!report.shouldNotifyUser()) {
            return;
        }
        java.util.function.Consumer<PromptInjectionBudget.Report> listener = promptContextListener;
        if (listener != null) {
            listener.accept(report);
            return;
        }
        String signature = report.dedupSignature();
        if (signature.equals(lastEmittedPromptContextSignature)) {
            return;
        }
        lastEmittedPromptContextSignature = signature;
        String line = "  " + report.summaryLine();
        emitLine(report.warnings().isEmpty() ? renderer.dim(line) : renderer.yellow(line));
    }

    /**
     * Direct models default to progressive tool disclosure: a large fixed catalog
     * costs context on every tool step, whether the model is local or hosted.
     * A JVM property preserves an explicit full-catalog override.
     */
    boolean usesProgressiveToolLoading() {
        String configured = System.getProperty("kompile.chat.progressiveTools");
        if (configured != null && !configured.isBlank()) {
            return Boolean.parseBoolean(configured);
        }
        return isDirectMode();
    }

    private ArrayNode toolDefinitions(AgentConfig agent, boolean progressive) {
        ArrayNode definitions;
        if (isDirectMode()) {
            definitions = progressive
                    ? toolRegistry.buildProgressiveDirectToolDefinitions(agent)
                    : toolRegistry.buildDirectToolDefinitions(agent);
        } else {
            definitions = progressive
                    ? toolRegistry.buildProgressiveToolDefinitions(agent)
                    : toolRegistry.buildToolDefinitions(agent);
        }
        if (directLlmClient != null) {
            boolean canRecover = false;
            for (com.fasterxml.jackson.databind.JsonNode definition : definitions) {
                if ("read".equals(definition.path("name").asText())) canRecover = true;
            }
            directLlmClient.setToolResultArchive(canRecover ? toolResultStore : null);
        }
        diagnosticToolSchemas = LocalContextInventory.schemaSize(definitions);
        return definitions;
    }

    /**
     * Get the loaded AGENTS.md content (for display by /help or /config).
     */
    public String getAgentsMdContent() {
        return agentsMdContent;
    }

    /** Supplemental AGENTS.md and skill catalog shared with non-agentic chat routes. */
    public String getProjectContextPrompt() {
        return projectChatContext.renderSystemPrompt();
    }

    public List<Path> getAgentsMdFiles() {
        return projectChatContext.agentsMdFiles();
    }

    public boolean isWorkflowActive() {
        return workflowController.isActive();
    }

    public boolean isWorkflowEnforced() {
        return workflowController.isEnforced();
    }

    public WorkflowController.Status workflowStatus() {
        return workflowController.status();
    }

    public void setWorkflowSessionMode(WorkflowPolicy.Mode mode, List<String> requiredSkills) {
        workflowController.setSessionMode(mode, requiredSkills);
    }

    public void setWorkflowGlobalEnabled(boolean enabled) {
        workflowController.setGlobalEnabled(enabled);
    }

    public void setWorkflowSessionEnabled(boolean enabled) {
        workflowController.setSessionEnabled(enabled);
    }

    public void reloadWorkflowConfiguration() {
        workflowController.reload();
    }

    /** Bind durable context state and provider cache affinity before the first turn. */
    public void configureConversationSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        if (directLlmClient != null) {
            directLlmClient.setPromptCacheSessionId(sessionId);
            directLlmClient.setTranscriptSessionId(sessionId);
        }
        if (sessionId.equals(conversationSessionId)) return;
        conversationLedger.configureSession(sessionId);
        conversationSessionId = sessionId;
        if (conversationLedger.hasDurableState() && directLlmClient != null) {
            rebuildDirectHistoryForProviderSwitch();
            restoreClaudeContextUsageIfCurrent();
        }
    }

    /**
     * Reload and repair the bound conversation journal from disk (clearing stale
     * fingerprints, poisoned handles, or partial EOF fragments) and resync the
     * active LLM wire history to match.
     */
    public ConversationLedger.RecoveryResult recoverConversationFromDisk() {
        ConversationLedger.RecoveryResult result = conversationLedger.reloadFromDisk();
        lastReportedCheckpoint = conversationLedger.snapshot().checkpoint();
        lastMeasuredClaudeSession = null;
        if (directLlmClient != null) {
            rebuildDirectHistoryForProviderSwitch();
            restoreClaudeContextUsageIfCurrent();
        }
        return result;
    }

    /**
     * Rescue the current in-memory conversation into a fresh durable session without
     * modifying the old session's files. Updates this loop's session binding on success.
     */
    public ConversationLedger.RecoveryResult forkConversationToSession(String newSessionId) {
        ConversationLedger.RecoveryResult result = conversationLedger.forkToSession(newSessionId);
        conversationSessionId = result.sessionId();
        lastReportedCheckpoint = conversationLedger.snapshot().checkpoint();
        lastMeasuredClaudeSession = null;
        if (directLlmClient != null) {
            directLlmClient.setPromptCacheSessionId(result.sessionId());
            directLlmClient.setTranscriptSessionId(result.sessionId());
            rebuildDirectHistoryForProviderSwitch();
        }
        return result;
    }

    /** Diagnostic health report for the durable conversation ledger. */
    public ConversationLedger.DiagnosticStatus conversationLedgerStatus() {
        return conversationLedger.diagnosticStatus();
    }

    /**
     * Restore conversation history from previous session turns.
     * Replays turns into the DirectLlmClient and conversation history.
     */
    public void restoreHistory(java.util.List<ai.kompile.cli.main.chat.ChatHistory.Turn> turns) {
        conversationLedger.importLegacyTurns(turns);
        rebuildDirectHistoryForProviderSwitch();
        restoreClaudeContextUsageIfCurrent();
    }

    /**
     * Rebuild the direct client's wire history after a provider switch.
     * Provider-specific tool-call envelopes cannot safely cross API formats, so
     * replay the canonical text transcript while retaining this loop's complete
     * conversation and the outer ChatHistory/session unchanged.
     *
     * @return number of provider-neutral messages replayed
     */
    public int rebuildDirectHistoryForProviderSwitch() {
        return rebuildDirectHistoryForProviderSwitch(false);
    }

    private int rebuildDirectHistoryForProviderSwitch(boolean keepClaudeProcess) {
        if (directLlmClient == null) {
            return 0;
        }

        ConversationLedger.Snapshot snapshot = conversationLedger.snapshot();
        ConversationLedger.CompactionCheckpoint checkpoint = snapshot.checkpoint();
        boolean restoredNative = canReplayNativeCheckpoint(checkpoint);
        // Interruption repairs tool envelopes, not the native checkpoint's occupancy.
        // Keep its measured baseline (and subsequent ledger growth), but never carry
        // pre-compaction usage into a replacement checkpoint or another model.
        boolean keepUsage = restoredNative && checkpoint == lastReportedCheckpoint;
        long reportedInput = lastReportedInputTokens;
        long reportedHistory = lastReportedHistoryTokens;
        if (keepClaudeProcess) {
            directLlmClient.clearHistoryForProviderSwitch();
        }
        if (restoredNative) {
            directLlmClient.replaceHistoryWithNativeCheckpoint(checkpoint.nativePayload());
        }
        int replayed = rebuildDirectHistory(snapshot.activeEntries(),
                !restoredNative && !keepClaudeProcess, restoredNative);
        if (keepUsage) {
            lastReportedInputTokens = reportedInput;
            lastReportedHistoryTokens = reportedHistory;
            lastReportedCheckpoint = checkpoint;
        }
        return replayed;
    }

    private boolean canReplayNativeCheckpoint(ConversationLedger.CompactionCheckpoint checkpoint) {
        if (directLlmClient == null || checkpoint == null) return false;
        String modelOverride = activeModelOverride();
        String effectiveModel = modelOverride != null
                ? modelOverride : directLlmClient.getConfiguredModel();
        return checkpoint.nativePayload() != null
                && checkpoint.provider() != null
                && checkpoint.provider().equalsIgnoreCase(directLlmClient.getConfiguredProvider())
                && Objects.equals(checkpoint.model(), effectiveModel)
                && directLlmClient.canReplayNativeCheckpoint(checkpoint.nativePayload(), modelOverride);
    }

    /**
     * Apply a change of the chat's LLM settings and carry the conversation onto
     * them. When neither the provider nor the route changes and that route's
     * provider holds the conversation in its own session (Claude Code,
     * OpenCode), the session stays: its process and the tasks it runs survive,
     * and the next turn applies the new model to it. Any other change rebuilds
     * the wire history for the new route, as a provider switch does. Claude's
     * process remains owned by this chat even while another route is selected.
     *
     * @param applySettings changes the direct client's chat config
     */
    public DirectSettingsChange changeDirectSettings(Runnable applySettings) {
        return changeDirectSettings(applySettings, false);
    }

    /** Install the target override between resolving the old and new routes. */
    public DirectSettingsChange changeDirectSettings(Runnable applySettings, boolean automaticFailover) {
        if (directLlmClient == null) {
            applySettings.run();
            return new DirectSettingsChange(0, false);
        }
        String previousProvider = directLlmClient.getConfiguredProvider();
        DirectLlmClient.ResolvedRoute previousRoute =
                directLlmClient.resolveRoute(activeModelOverride());
        applySettings.run();
        turnFailoverModel = automaticFailover ? directLlmClient.getConfiguredModel() : null;
        if (sessionMetrics != null) refreshContextDisplayWindow(resolvedContextWindowTokens());
        DirectLlmClient.ResolvedRoute route = directLlmClient.resolveRoute(activeModelOverride());
        boolean keepSession = route.equals(previousRoute)
                && route.capabilities().historyOwnership()
                        == ProviderCompactionCapabilities.HistoryOwnership.PROVIDER
                && Objects.equals(previousProvider, directLlmClient.getConfiguredProvider());
        if (keepSession) {
            return new DirectSettingsChange(
                    conversationLedger.snapshot().activeEntries().size(), true);
        }
        // Wire envelopes must change, but Claude's background tasks still belong
        // to this chat and remain controllable in its process panel.
        return new DirectSettingsChange(rebuildDirectHistoryForProviderSwitch(true), false);
    }

    /**
     * How a settings change carried the conversation.
     *
     * @param retainedMessages    the conversation messages the chat kept
     * @param keptProviderSession true when the provider's own session, with its
     *                            process, carries on unchanged
     */
    public record DirectSettingsChange(int retainedMessages, boolean keptProviderSession) {
    }

    private int rebuildDirectHistory(List<CompactionService.ConversationEntry> entries) {
        return rebuildDirectHistory(entries, true, false);
    }

    private int rebuildDirectHistory(
            List<CompactionService.ConversationEntry> entries,
            boolean clearHistory,
            boolean skipPortableSummary) {
        return rebuildDirectHistory(entries, clearHistory, skipPortableSummary, true);
    }

    private int rebuildDirectHistory(
            List<CompactionService.ConversationEntry> entries,
            boolean clearHistory,
            boolean skipPortableSummary,
            boolean closeDanglingToolCalls) {
        String modelOverride = activeModelOverride();
        String replayModel = modelOverride != null
                ? modelOverride : directLlmClient.getConfiguredModel();
        return rebuildDirectHistory(
                entries, clearHistory, skipPortableSummary,
                closeDanglingToolCalls, replayModel);
    }

    private int rebuildDirectHistory(
            List<CompactionService.ConversationEntry> entries,
            boolean clearHistory,
            boolean skipPortableSummary,
            boolean closeDanglingToolCalls,
            String replayModel) {
        if (clearHistory) {
            if (directLlmClient.resolveRoute(replayModel).protocol()
                    == DirectLlmClient.WireProtocol.CLAUDE_CLI) {
                directLlmClient.clearHistory();
            } else {
                // Replaying/compacting another provider must not dispose the
                // retained Claude process and the tasks it still owns.
                directLlmClient.clearHistoryForProviderSwitch();
            }
        }
        int replayed = 0;
        // Tool calls interrupted before execution have no durable result. Wire
        // APIs reject an unanswered tool envelope, so each pending call is held
        // until its result arrives (or the replay ends) and then closed with a
        // synthetic cancellation result.
        Map<String, CompactionService.ConversationEntry> pendingToolCalls = new LinkedHashMap<>();
        // A model known to take no images gets them as markers: one rejected image would
        // fail every later request of the conversation.
        boolean imagesAsMarkers = entries.stream().anyMatch(AgenticChatLoop::carriesImage)
                && contextResolver.resolveImageInput(directLlmClient.getChatConfig(), replayModel)
                        .equals(Optional.of(false));
        for (int index = 0; index < entries.size();) {
            CompactionService.ConversationEntry entry = entries.get(index);
            if (entry == null || ((entry.content == null || entry.content.isBlank())
                    && (entry.type != CompactionService.EntryType.USER || entry.attachments.isEmpty())
                    && entry.type != CompactionService.EntryType.TOOL_CALL
                    && entry.type != CompactionService.EntryType.TOOL_RESULT)) {
                index++;
                continue;
            }
            if (skipPortableSummary && entry.type == CompactionService.EntryType.SYSTEM
                    && entry.content.startsWith(ConversationLedger.SUMMARY_MARKER)) {
                index++;
                continue;
            }
            if (entry.type == CompactionService.EntryType.TOOL_CALL) {
                List<ReplayedToolCallInput> calls = new ArrayList<>();
                while (index < entries.size()) {
                    CompactionService.ConversationEntry call = entries.get(index);
                    if (call == null || call.type != CompactionService.EntryType.TOOL_CALL) break;
                    calls.add(new ReplayedToolCallInput(
                            call.toolName, call.toolCallId, call.content));
                    if (call.toolCallId != null && !call.toolCallId.isBlank()) {
                        pendingToolCalls.put(call.toolCallId, call);
                    }
                    index++;
                }
                directLlmClient.addReplayedToolCalls(calls, replayModel);
                replayed += calls.size();
                continue;
            }
            if (entry.type == CompactionService.EntryType.TOOL_RESULT) {
                List<ToolCallResultInput> results = new ArrayList<>();
                while (index < entries.size()) {
                    CompactionService.ConversationEntry toolResult = entries.get(index);
                    if (toolResult == null
                            || toolResult.type != CompactionService.EntryType.TOOL_RESULT) break;
                    results.add(new ToolCallResultInput(
                            toolResult.toolCallId, toolResult.toolName,
                            toolResult.content, toolResult.outcome != null && toolResult.outcome.error()));
                    if (toolResult.toolCallId != null) {
                        pendingToolCalls.remove(toolResult.toolCallId);
                    }
                    index++;
                }
                directLlmClient.addReplayedToolResults(results, replayModel);
                replayed += results.size();
                continue;
            }
            switch (entry.type) {
                case SYSTEM -> {
                    directLlmClient.addToHistory(
                            "user", "[Conversation summary]\n" + entry.content);
                    directLlmClient.addToHistory(
                            "assistant", "Understood. I will continue from that conversation summary.");
                    replayed += 2;
                }
                case USER -> {
                    replayUserTurn(entry, answered(entries, index), imagesAsMarkers, replayModel);
                    replayed++;
                }
                case ASSISTANT -> {
                    directLlmClient.addToHistory(entry.role, entry.content);
                    replayed++;
                }
                case TOOL_CALL, TOOL_RESULT -> { }
            }
            index++;
        }
        if (closeDanglingToolCalls) {
            List<ToolCallResultInput> interrupted = new ArrayList<>();
            for (CompactionService.ConversationEntry pending : pendingToolCalls.values()) {
                interrupted.add(new ToolCallResultInput(
                        pending.toolCallId, pending.toolName,
                        InterruptedToolOutcomeFormatter.formatInterruptedUnknownOutcome(
                                pending.toolName, pending.toolCallId, "ledger recovery"),
                        true));
            }
            if (!interrupted.isEmpty()) {
                directLlmClient.addReplayedToolResults(interrupted, replayModel);
            }
            replayed += interrupted.size();
        }
        resetReportedContextUsage();
        return replayed;
    }

    /**
     * Replay a user turn with what it attached. An attachment goes back as bytes only when
     * the turn was answered: a provider that rejected an attachment must not receive it
     * again with every later request. It is a marker instead, as it is when its bytes are
     * gone or when it is an image and the model takes none.
     */
    private void replayUserTurn(CompactionService.ConversationEntry entry, boolean answered,
                                boolean imagesAsMarkers, String replayModel) {
        if (entry.attachments.isEmpty()) {
            directLlmClient.addToHistory(entry.role, entry.content);
            return;
        }
        List<AttachmentInput> attachments = new ArrayList<>();
        StringBuilder markers = new StringBuilder();
        for (CompactionService.Attachment attachment : entry.attachments) {
            byte[] data = !answered || (attachment.image() && imagesAsMarkers)
                    ? null : conversationLedger.readAttachment(attachment);
            if (data == null) {
                if (!markers.isEmpty()) markers.append('\n');
                markers.append(attachment.image() ? "[Attached image: " : "[Attached file: ")
                        .append(attachment.path()).append(']');
            } else if (attachment.image()) {
                attachments.add(new AttachmentInput(attachment.path(),
                        attachment.mimeType(), true, Base64.getEncoder().encodeToString(data), null));
            } else {
                attachments.add(new AttachmentInput(attachment.path(),
                        attachment.mimeType(), false, null, new String(data, StandardCharsets.UTF_8)));
            }
        }
        // After the text: a turn's leading envelopes are recognised only as its prefix.
        String content = entry.content == null ? "" : entry.content;
        if (!markers.isEmpty()) {
            content = content.isEmpty() ? markers.toString() : content + "\n" + markers;
        }
        directLlmClient.addReplayedUserTurn(content, attachments, replayModel);
    }

    /** Whether the model answered this user turn: anything but a user turn follows it first. */
    private static boolean answered(List<CompactionService.ConversationEntry> entries, int index) {
        for (int next = index + 1; next < entries.size(); next++) {
            CompactionService.ConversationEntry entry = entries.get(next);
            if (entry == null || entry.type == CompactionService.EntryType.SYSTEM) continue;
            return entry.type != CompactionService.EntryType.USER;
        }
        return false;
    }

    private static boolean carriesImage(CompactionService.ConversationEntry entry) {
        return entry != null && entry.attachments.stream().anyMatch(CompactionService.Attachment::image);
    }

    /** Store a turn's attachments with the ledger, which keeps each one's bytes once. */
    private List<CompactionService.Attachment> ledgerAttachments(
            List<AttachmentInput> attachments) {
        if (attachments == null || attachments.isEmpty()) return List.of();
        List<CompactionService.Attachment> recorded = new ArrayList<>(attachments.size());
        for (AttachmentInput attachment : attachments) {
            byte[] data = attachmentBytes(attachment);
            if (data != null) {
                recorded.add(conversationLedger.storeAttachment(
                        attachment.path(), attachment.mimeType(), attachment.isImage(), data));
            }
        }
        return recorded;
    }

    /** An attachment's bytes: the decoded image, or the text file as UTF-8; null when it has none. */
    private static byte[] attachmentBytes(AttachmentInput attachment) {
        if (attachment == null) return null;
        if (!attachment.isImage()) {
            return attachment.textContent() == null
                    ? null : attachment.textContent().getBytes(StandardCharsets.UTF_8);
        }
        if (attachment.base64Data() == null) return null;
        try {
            return Base64.getMimeDecoder().decode(attachment.base64Data());
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /**
     * Current estimated token count of the tracked conversation history.
     * Uses the heuristic char/4 estimate from CompactionService.
     */
    public int estimateConversationTokens() {
        return compactionService.estimateTokens(
                conversationLedger.snapshot().activeEntries());
    }

    /**
     * Number of tracked conversation entries (user, assistant, tool calls, tool results).
     */
    public int conversationEntryCount() {
        return conversationLedger.snapshot().activeEntries().size();
    }

    /** Read-only local text inventory; never a per-request or billed-token attribution. */
    public Map<String, String> contextInventory() {
        return LocalContextInventory.describe(conversationLedger.snapshot().activeEntries(),
                diagnosticSystemChars, diagnosticToolSchemas, claudeCodeCompactsSession());
    }

    /**
     * Whether LLM-driven compaction is available. Requires a DirectLlmClient
     * (local mode); in server mode the CLI does not hold LLM credentials.
     */
    public boolean supportsForceCompact() {
        return directLlmClient != null;
    }

    /**
     * Force a manual LLM-based compaction of the conversation. Produces a
     * structured summary via the configured LLM, then replaces the history
     * (both this loop's tracked history and the DirectLlmClient's own
     * message list) with that summary.
     * <p>
     * Recent turns are preserved in full to keep continuity: the last two
     * user turns plus any assistant response immediately following them
     * survive compaction intact.
     *
     * @param focusInstruction optional user focus hint (e.g. "preserve API
     *                          changes"). Null/blank is fine.
     * @return result describing tokens before/after and the summary text
     */
    public ForceCompactResult forceCompact(String focusInstruction) {
        return forceCompact(focusInstruction, null);
    }

    /**
     * Same as {@link #forceCompact(String)} with live progress reporting to the
     * given callback (phase announcements only; never throws through the
     * compaction itself).
     */
    public ForceCompactResult forceCompact(String focusInstruction,
                                           CompactionProgress progress) {
        CompactionProgress progressRef = progress == null
                ? CompactionProgress.NO_OP : progress;
        if (directLlmClient == null) {
            return ForceCompactResult.unsupported(
                    "LLM-based /compact requires local mode (no DirectLlmClient configured).");
        }
        ConversationLedger.Snapshot ledgerSnapshot = conversationLedger.snapshot();
        List<CompactionService.ConversationEntry> conversationHistory =
                ledgerSnapshot.activeEntries();
        if (conversationHistory.isEmpty()) {
            return ForceCompactResult.noop("Nothing to compact — conversation is empty.");
        }
        progressRef.phase("Inspecting " + conversationHistory.size() + " conversation entr"
                + (conversationHistory.size() == 1 ? "y" : "ies"));

        int tokensBefore = compactionService.estimateTokens(conversationHistory);

        // Split off recent turns to preserve after summarization
        int preserveIndex = ConversationBoundaryPlanner.preserveFrom(
                conversationHistory, compactionService,
                compactionService.preserveRecentTokens());
        List<CompactionService.ConversationEntry> toSummarize =
                new ArrayList<>(conversationHistory.subList(0, preserveIndex));
        List<CompactionService.ConversationEntry> toPreserve =
                new ArrayList<>(conversationHistory.subList(preserveIndex, conversationHistory.size()));

        if (toSummarize.isEmpty()) {
            // A single large recent turn used to make both manual and automatic
            // compaction a permanent NOOP. Summarize that turn too; retaining an
            // oversized tail would defeat the operation.
            toSummarize = new ArrayList<>(conversationHistory);
            toPreserve = new ArrayList<>();
            preserveIndex = conversationHistory.size();
        }

        String modelOverride = activeModelOverride();
        progressRef.phase("Checking provider compaction support");
        DirectLlmClient.NativeCompactionResult nativeResult =
                directLlmClient.tryNativeCompact(modelOverride, buildSystemPrompt(activeAgentConfig()),
                        toolDefinitions(activeAgentConfig(), usesProgressiveToolLoading()),
                        focusInstruction);
        if (sessionMetrics != null && nativeResult.usage() != null) {
            DirectLlmClient.StreamResult usage = nativeResult.usage();
            sessionMetrics.recordTokenUsage(usage.inputTokens + usage.compactionInputTokens,
                    usage.outputTokens + usage.compactionOutputTokens,
                    usage.cacheReadTokens + usage.compactionCacheReadTokens,
                    usage.cacheCreationTokens + usage.compactionCacheCreationTokens);
        }
        String strategy = "generic";
        ConversationSummarizer.SummaryResult summary;
        VccCompactionSupport.CompiledBundle vccBundle = null;
        if (nativeResult.applied()) {
            strategy = "native-" + directLlmClient.compactionCapabilities(modelOverride)
                    .nativeCompaction().name().toLowerCase(Locale.ROOT);
            // Provider-owned native sessions summarize their complete active
            // context, so the portable checkpoint must cover the same range.
            preserveIndex = conversationHistory.size();
            toPreserve = new ArrayList<>();
            String portableSummary = nativeResult.portableSummary();
            if (portableSummary == null || portableSummary.isBlank()) {
                portableSummary = compactionService.renderDigest(conversationHistory);
            }
            summary = new ConversationSummarizer.SummaryResult(
                    portableSummary, 0L, 0L);
        } else {
            progressRef.phase("Compiling VCC views for " + toSummarize.size() + " older entr"
                    + (toSummarize.size() == 1 ? "y" : "ies"));
            vccBundle = VccCompactionSupport.compileAndArchive(
                    toSummarize, exactToolArchive(), conversationSessionId, objectMapper);
            if (isLocalProviderRoute() && isFastLocalCompactionMode()) {
                progressRef.phase("Writing fast deterministic VCC continuation digest");
                String digest = vccBundle.deterministicDigest();
                if (digest.isBlank()) {
                    digest = compactionService.renderDigest(toSummarize);
                }
                strategy = "deterministic-fast-local";
                summary = new ConversationSummarizer.SummaryResult(digest, 0L, 0L, !digest.isBlank());
            } else {
                progressRef.phase("Summarizing " + toSummarize.size() + " older entr"
                        + (toSummarize.size() == 1 ? "y" : "ies") + " with the model");
                ConversationSummarizer summarizer = new ConversationSummarizer(directLlmClient);
                if (isLocalProviderRoute()) {
                    int localBudget = Math.max(1_024, (int) Math.floor(compactionService.getMaxTokens() * 0.55d));
                    summary = summarizer.summarizeCompiledWithinBudget(
                            vccBundle, focusInstruction, modelOverride, localBudget);
                } else {
                    summary = summarizer.summarizeCompiled(vccBundle, focusInstruction, modelOverride);
                }
            }
        }

        if (isCancelled()) {
            if (nativeResult.applied()) rebuildDirectHistoryForProviderSwitch();
            return ForceCompactResult.failed("Compaction was cancelled; history unchanged.");
        }

        boolean usedDeterministicFallback = "deterministic-fast-local".equals(strategy);
        if (summary.isEmpty() || looksLikeFailedSummary(summary.getSummary())) {
            if (isLocalProviderRoute() && !nativeResult.applied()) {
                // Local models may fail or return empty on tight windows: fall back cleanly
                // to the deterministic VCC digest so manual /compact stays reliable.
                String fallbackDigest = vccBundle.deterministicDigest();
                if (fallbackDigest.isBlank()) {
                    fallbackDigest = compactionService.renderDigest(toSummarize);
                }
                if (!fallbackDigest.isBlank()) {
                    summary = new ConversationSummarizer.SummaryResult(fallbackDigest, 0L, 0L, true);
                    strategy = "deterministic-local-fallback";
                    usedDeterministicFallback = true;
                }
            }
        }
        if (summary.isEmpty() || looksLikeFailedSummary(summary.getSummary())) {
            if (nativeResult.applied()) rebuildDirectHistoryForProviderSwitch();
            return ForceCompactResult.failed("Summarization returned empty output; history unchanged.");
        }
        // A provider-native checkpoint is what that provider replays; only a portable
        // summary is what the model reads, so only it can carry the reload and VCC trace handle.
        if (!nativeResult.applied()) {
            String reloaded = withCompactionReload(
                    summary.getSummary(), toSummarize, toPreserve, tokensBefore);
            reloaded = withVccRecoveryBlock(reloaded, vccBundle, toPreserve, tokensBefore);
            if (!reloaded.equals(summary.getSummary())) {
                summary = new ConversationSummarizer.SummaryResult(
                        reloaded, summary.getInputTokens(), summary.getOutputTokens());
            }
        }

        List<CompactionService.ConversationEntry> candidate = new ArrayList<>();
        candidate.add(CompactionService.ConversationEntry.system(
                ConversationLedger.SUMMARY_MARKER + summary.getSummary()));
        candidate.addAll(toPreserve);
        progressRef.phase("Measuring the compacted checkpoint");
        int tokensAfter = compactionService.estimateTokens(candidate);
        // Opaque native payload occupancy cannot be measured by its portable digest.
        // Only textual compactions must demonstrate a reduction in this estimate.
        boolean opaqueNativeCheckpoint = nativeResult.applied() && nativeResult.nativePayload() != null;
        if (!opaqueNativeCheckpoint && tokensAfter >= tokensBefore && isLocalProviderRoute() && !usedDeterministicFallback) {
            // If the local LLM summary was too verbose to shrink context, try deterministic digest.
            String fallbackDigest = vccBundle.deterministicDigest();
            if (fallbackDigest.isBlank() || estimateCompactedTokens(fallbackDigest, toPreserve) >= tokensBefore) {
                fallbackDigest = compactionService.renderDigest(toSummarize);
            }
            if (!fallbackDigest.isBlank()) {
                fallbackDigest = withCompactionReload(fallbackDigest, toSummarize, toPreserve, tokensBefore);
                fallbackDigest = withVccRecoveryBlock(fallbackDigest, vccBundle, toPreserve, tokensBefore);
                List<CompactionService.ConversationEntry> fallbackCandidate = new ArrayList<>();
                fallbackCandidate.add(CompactionService.ConversationEntry.system(
                        ConversationLedger.SUMMARY_MARKER + fallbackDigest));
                fallbackCandidate.addAll(toPreserve);
                int fallbackTokens = compactionService.estimateTokens(fallbackCandidate);
                if (fallbackTokens < tokensBefore) {
                    summary = new ConversationSummarizer.SummaryResult(fallbackDigest, 0L, 0L, true);
                    tokensAfter = fallbackTokens;
                    strategy = "deterministic-local-fallback";
                    usedDeterministicFallback = true;
                }
            }
        }
        if (!opaqueNativeCheckpoint && tokensAfter >= tokensBefore) {
            if (nativeResult.applied()) rebuildDirectHistoryForProviderSwitch();
            return ForceCompactResult.failed(
                    "Compaction did not reduce the active context; history unchanged.");
        }
        if (isCancelled()) {
            if (nativeResult.applied()) rebuildDirectHistoryForProviderSwitch();
            return ForceCompactResult.failed("Compaction was cancelled; history unchanged.");
        }
        progressRef.phase("Committing checkpoint");
        long coveredThrough = ledgerSnapshot.coveredThroughForPrefix(preserveIndex);
        String effectiveModel = modelOverride != null
                ? modelOverride : directLlmClient.getConfiguredModel();
        boolean checkpointCommitted = nativeResult.nativePayload() == null
                ? conversationLedger.commitCompaction(
                        ledgerSnapshot.version(), coveredThrough, summary.getSummary(), strategy,
                        directLlmClient.getConfiguredProvider(), effectiveModel,
                        tokensBefore, tokensAfter)
                : conversationLedger.commitNativeCompaction(
                        ledgerSnapshot.version(), coveredThrough, summary.getSummary(), strategy,
                        directLlmClient.getConfiguredProvider(), effectiveModel,
                        tokensBefore, tokensAfter, nativeResult.nativePayload());
        if (!checkpointCommitted) {
            if (nativeResult.applied()) rebuildDirectHistoryForProviderSwitch();
            return ForceCompactResult.failed(
                    "Conversation changed while it was being summarized; history unchanged.");
        }

        // The checkpoint is now authoritative. Reproject the provider wire view
        // from that exact committed state rather than mutating two histories.
        rebuildDirectHistoryForProviderSwitch();

        if (sessionMetrics != null) {
            sessionMetrics.recordCompaction(tokensBefore, tokensAfter);
            sessionMetrics.recordTokenUsage(
                    summary.getInputTokens(), summary.getOutputTokens(), 0, 0);
        }

        // The provider-reported prompt size described the pre-compaction history.
        resetReportedContextUsage();
        emitCompactionEvent(tokensBefore, tokensAfter, effectiveModel,
                summary.getSummary(), usedDeterministicFallback, strategy);

        return ForceCompactResult.ok(tokensBefore, tokensAfter, toPreserve.size(),
                summary.getSummary(), usedDeterministicFallback);
    }

    /** Explicit user maintenance only: prepare, then apply a bound semantic review. */
    public String reviewedCompact(String arguments) throws java.io.IOException {
        if (directLlmClient == null || conversationSessionId == null) {
            throw new IllegalArgumentException("Reviewed retirement requires a bound direct session.");
        }
        Path root = ai.kompile.cli.common.KompileHome.homeDirectory().toPath().resolve("conversations");
        return ai.kompile.cli.common.metrics.ToolJournalFiles.sharedRetention(root,
                () -> reviewedCompactUnderLease(arguments));
    }

    private String reviewedCompactUnderLease(String arguments) throws java.io.IOException {
        if (directLlmClient == null || conversationSessionId == null
                || !directLlmClient.supportsPortableToolReplay(activeModelOverride())
                || directLlmClient.compactionCapabilities(activeModelOverride()).historyOwnership()
                    != ai.kompile.cli.main.chat.config.ProviderCompactionCapabilities.HistoryOwnership.CLIENT) {
            throw new IllegalArgumentException("Reviewed retirement requires client-owned structured tool replay.");
        }
        if (!detachedInvocations.isEmpty() || (processManager != null && processManager.listRunning().stream().anyMatch(p ->
                p.getKind() != ai.kompile.cli.main.chat.tools.BackgroundProcessManager.ProcessKind.SHARED))) {
            throw new IllegalArgumentException("Finish owned background work before retiring scopes.");
        }
        if (directLlmClient.hasOpaqueHistory()) {
            throw new IllegalArgumentException("Opaque provider history cannot be replaced by portable reviewed retirement.");
        }
        ArrayNode definitions = toolDefinitions(activeAgentConfig(), usesProgressiveToolLoading());
        boolean recoveryAvailable = false;
        for (com.fasterxml.jackson.databind.JsonNode definition : definitions) {
            if ("fetch_result".equals(definition.path("name").asText())) recoveryAvailable = true;
        }
        if (!recoveryAvailable) throw new IllegalArgumentException("Expose fetch_result before retiring exact context.");
        String model = activeModel();
        String binding = conversationSessionId + ":" + ai.kompile.cli.main.chat.context.ReviewedContextRetirement.sha256(
                directLlmClient.getConfiguredProvider() + "\0" + model + "\0" + directLlmClient.getResolvedBaseUrl()
                        + "\0" + definitions);
        var snapshot = conversationLedger.snapshot();
        var archive = exactToolArchive();
        var current = ai.kompile.cli.main.chat.context.ReviewedContextRetirement.prepare(snapshot, binding, archive, objectMapper);
        String request = arguments == null ? "" : arguments.strip();
        if (request.isEmpty() || request.equals("prepare")) {
            if (isCancelled()) throw new IllegalStateException("Retirement preparation cancelled; context unchanged.");
            String handle = ai.kompile.cli.main.chat.context.ReviewedContextRetirement.archiveCandidate(
                    current, archive, conversationSessionId, objectMapper);
            reviewedRetirementPlan = current;
            return ai.kompile.cli.main.chat.context.ReviewedContextRetirement.template(current, objectMapper)
                    + "\nInspect the exact candidate, including full requested/effective programs: fetch_result(result_id=\"" + handle + "\").";
        }
        if (request.length() > 32_768 || reviewedRetirementPlan == null
                || !current.digest().equals(reviewedRetirementPlan.digest())) {
            throw new IllegalArgumentException("No current reviewed plan; prepare again after any context/settings change.");
        }
        com.fasterxml.jackson.databind.JsonNode review = objectMapper.reader()
                .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(request);
        ai.kompile.cli.main.chat.context.ReviewedContextRetirement.validateReview(current, review);
        if (isCancelled()) throw new IllegalStateException("Retirement cancelled; context unchanged.");
        String handle = ai.kompile.cli.main.chat.context.ReviewedContextRetirement.archivePacket(
                current, review, archive, conversationSessionId, objectMapper);
        String receipt = ai.kompile.cli.main.chat.context.ReviewedContextRetirement.receipt(current, review, handle);
        int before = compactionService.estimateTokens(snapshot.activeEntries());
        java.util.List<CompactionService.ConversationEntry> candidate = new java.util.ArrayList<>();
        candidate.add(CompactionService.ConversationEntry.system(ConversationLedger.SUMMARY_MARKER + receipt));
        candidate.addAll(snapshot.activeEntries().subList(current.prefixEntries(), snapshot.activeEntries().size()));
        int after = compactionService.estimateTokens(candidate);
        if (after >= before) throw new IllegalArgumentException("Reviewed retirement would not reduce context; unchanged.");
        if (isCancelled()) throw new IllegalStateException("Retirement cancelled; context unchanged.");
        if (!conversationLedger.commitCompaction(current.version(), current.coveredThrough(), receipt,
                "reviewed-prefix-v1", directLlmClient.getConfiguredProvider(), model, before, after)) {
            throw new IllegalStateException("Context changed or checkpoint publication failed; retirement not applied.");
        }
        reviewedRetirementPlan = null;
        rebuildDirectHistoryForProviderSwitch();
        if (sessionMetrics != null) sessionMetrics.recordCompaction(before, after);
        resetReportedContextUsage();
        return "Reviewed scope retired; newest exchange preserved. Exact archive: " + handle;
    }

    /**
     * Emergency compaction after a provider rejects an otherwise replay-safe request for
     * exceeding its context window. Unlike manual compaction, this method never absorbs
     * the pending user/tool-result payload into the checkpoint: that tail is resent once
     * after the older complete exchanges have been summarized.
     */
    private ForceCompactResult compactForContextOverflow(
            String currentMessage,
            List<ToolCallResult> pendingToolResults,
            String modelOverride) {
        ConversationLedger.Snapshot snapshot = conversationLedger.snapshot();
        List<CompactionService.ConversationEntry> history = snapshot.activeEntries();
        int requestTailStart = pendingRequestTailStart(
                history, currentMessage, pendingToolResults);
        int normalPreserveIndex = ConversationBoundaryPlanner.preserveFrom(
                history, compactionService, compactionService.preserveRecentTokens());
        if (requestTailStart >= history.size()) {
            return ForceCompactResult.failed(
                    "The rejected request could not be isolated from retained history.");
        }
        int preserveIndex = normalPreserveIndex > 0
                ? Math.min(requestTailStart, normalPreserveIndex)
                : requestTailStart;
        if (preserveIndex <= 0 || preserveIndex >= history.size()) {
            if (isLocalProviderRoute()) {
                int limit = compactionService.getMaxTokens();
                long promptTok = compactionService.estimateTextTokens(currentMessage);
                return ForceCompactResult.failed(
                        "Local request exceeds the active prefill limit (~" + promptTok
                                + " user tokens; active limit=" + limit
                                + ") with no older completed exchange to compact. "
                                + "Run `/local-runtime prefill <tokens|auto>` or "
                                + "`kompile local-models config --max-prefill <tokens|auto>` to raise the limit.");
            }
            return ForceCompactResult.failed(
                    "No completed older exchange can be compacted without changing the rejected request.");
        }

        List<CompactionService.ConversationEntry> prefix = new ArrayList<>(
                history.subList(0, preserveIndex));
        List<CompactionService.ConversationEntry> tail = new ArrayList<>(
                history.subList(preserveIndex, history.size()));
        int tokensBefore = compactionService.estimateTokens(history);

        VccCompactionSupport.CompiledBundle vccBundle = VccCompactionSupport.compileAndArchive(
                prefix, exactToolArchive(), conversationSessionId, objectMapper);
        ConversationSummarizer.SummaryResult summary;
        if (isLocalProviderRoute() && isFastLocalCompactionMode()) {
            summary = new ConversationSummarizer.SummaryResult("", 0, 0, false);
        } else {
            try {
                ConversationSummarizer summarizer = new ConversationSummarizer(directLlmClient);
                if (isLocalProviderRoute()) {
                    int localBudget = Math.max(1_024, (int) Math.floor(compactionService.getMaxTokens() * 0.55d));
                    summary = summarizer.summarizeCompiledWithinBudget(
                            vccBundle,
                            "Recover from a provider context-window rejection",
                            modelOverride,
                            localBudget);
                } else {
                    summary = summarizer.summarizeCompiled(vccBundle,
                            "Recover from a provider context-window rejection",
                            modelOverride);
                }
            } catch (RuntimeException failure) {
                summary = new ConversationSummarizer.SummaryResult("", 0, 0, false);
            }
        }
        if (isCancelled()) {
            return ForceCompactResult.failed("Context recovery was cancelled; history unchanged.");
        }

        String strategy = "overflow-recovery";
        String summaryText = summary.isEmpty() || looksLikeFailedSummary(summary.getSummary())
                ? null : summary.getSummary();
        int tokensAfter = estimateCompactedTokens(summaryText, tail);
        if (summaryText == null || tokensAfter >= tokensBefore) {
            summaryText = vccBundle.deterministicDigest();
            tokensAfter = estimateCompactedTokens(summaryText, tail);
            if (summaryText.isBlank() || tokensAfter >= tokensBefore) {
                summaryText = compactionService.renderDigest(prefix);
                tokensAfter = estimateCompactedTokens(summaryText, tail);
            }
            strategy = "deterministic-overflow-recovery";
        }
        if (summaryText != null && tokensAfter < tokensBefore) {
            summaryText = withCompactionReload(summaryText, prefix, tail, tokensBefore);
            summaryText = withVccRecoveryBlock(summaryText, vccBundle, tail, tokensBefore);
            tokensAfter = estimateCompactedTokens(summaryText, tail);
        }
        if (summaryText == null || summaryText.isBlank() || tokensAfter >= tokensBefore) {
            return ForceCompactResult.failed(
                    "Compaction could not reduce the rejected request; history unchanged.");
        }

        if (isCancelled()) {
            return ForceCompactResult.failed("Context recovery was cancelled; history unchanged.");
        }

        long coveredThrough = snapshot.coveredThroughForPrefix(preserveIndex);
        String effectiveModel = modelOverride != null
                ? modelOverride : directLlmClient.getConfiguredModel();
        if (!conversationLedger.commitCompaction(
                snapshot.version(), coveredThrough, summaryText, strategy,
                directLlmClient.getConfiguredProvider(), effectiveModel,
                tokensBefore, tokensAfter)) {
            return ForceCompactResult.failed(
                    "Conversation changed during context recovery; history unchanged.");
        }

        rebuildDirectHistoryForRetry(currentMessage, pendingToolResults, modelOverride);
        if (sessionMetrics != null) {
            sessionMetrics.recordCompaction(tokensBefore, tokensAfter);
            if (summary != null && strategy.equals("overflow-recovery")) {
                sessionMetrics.recordTokenUsage(
                        summary.getInputTokens(), summary.getOutputTokens(), 0, 0);
            }
        }
        resetReportedContextUsage();
        boolean usedFallback = !"overflow-recovery".equals(strategy);
        emitCompactionEvent(tokensBefore, tokensAfter, effectiveModel, summaryText, usedFallback, strategy);
        return ForceCompactResult.ok(tokensBefore, tokensAfter, tail.size(), summaryText, usedFallback);
    }

    /**
     * The summary plus the memory files and skills {@code covered} used, which the
     * summary would otherwise reduce to a mention. Kept only while the checkpoint still
     * shrinks the context: the reload must never make a compaction fail. Bounded well
     * below the Claude hook's 12K for the same reason.
     */
    private String withCompactionReload(String summary,
                                        List<CompactionService.ConversationEntry> covered,
                                        List<CompactionService.ConversationEntry> tail,
                                        int tokensBefore) {
        if (summary == null || summary.isBlank() || workingDirectory == null || !Boolean.parseBoolean(
                System.getProperty("kompile.chat.compactionReload", "true"))) {
            return summary;
        }
        // A tail without a user message means the running turn's own prompt — and the
        // reminders and memory it carried — is being summarized away mid-turn.
        boolean promptCovered = tail.stream()
                .noneMatch(e -> e != null && e.type == CompactionService.EntryType.USER);
        String reload = CompactionWorkingSet.reloadFor(
                covered, workingDirectory, COMPACTION_RELOAD_MAX_CHARS, objectMapper, promptCovered);
        if (reload == null) return summary;
        String reloaded = summary + "\n\n" + reload;
        return estimateCompactedTokens(reloaded, tail) < tokensBefore ? reloaded : summary;
    }

    /**
     * Append the compact {@code <kompile_vcc_trace>} recovery handle block when it still
     * keeps the compacted checkpoint strictly smaller than {@code tokensBefore}.
     */
    private String withVccRecoveryBlock(String summary,
                                        VccCompactionSupport.CompiledBundle vccBundle,
                                        List<CompactionService.ConversationEntry> tail,
                                        int tokensBefore) {
        if (summary == null || summary.isBlank() || vccBundle == null || !vccBundle.hasArchiveHandle()) {
            return summary;
        }
        String withTrace = vccBundle.appendRecoveryBlock(summary, conversationSessionId);
        return estimateCompactedTokens(withTrace, tail) < tokensBefore ? withTrace : summary;
    }

    private int estimateCompactedTokens(
            String summary, List<CompactionService.ConversationEntry> tail) {
        if (summary == null || summary.isBlank()) return Integer.MAX_VALUE;
        List<CompactionService.ConversationEntry> candidate = new ArrayList<>();
        candidate.add(CompactionService.ConversationEntry.system(
                ConversationLedger.SUMMARY_MARKER + summary));
        candidate.addAll(tail);
        return compactionService.estimateTokens(candidate);
    }

    private int pendingRequestTailStart(
            List<CompactionService.ConversationEntry> history,
            String currentMessage,
            List<ToolCallResult> pendingToolResults) {
        int start = history.size();
        if (currentMessage != null) {
            for (int i = history.size() - 1; i >= 0; i--) {
                CompactionService.ConversationEntry entry = history.get(i);
                if (entry.type == CompactionService.EntryType.USER
                        && Objects.equals(currentMessage, entry.content)) {
                    start = i;
                    break;
                }
            }
        }

        Set<String> pendingCallIds = new LinkedHashSet<>();
        if (pendingToolResults != null) {
            for (ToolCallResult result : pendingToolResults) {
                if (result != null && result.callId != null) {
                    pendingCallIds.add(result.callId);
                }
            }
        }
        if (!pendingCallIds.isEmpty()) {
            for (int i = history.size() - 1; i >= 0; i--) {
                CompactionService.ConversationEntry entry = history.get(i);
                if ((entry.type == CompactionService.EntryType.TOOL_CALL
                        || entry.type == CompactionService.EntryType.TOOL_RESULT)
                        && pendingCallIds.contains(entry.toolCallId)) {
                    start = Math.min(start, i);
                }
            }
        }

        if (start < history.size()) {
            for (int i = start; i >= 0; i--) {
                CompactionService.ConversationEntry entry = history.get(i);
                if (entry.type == CompactionService.EntryType.USER) return i;
            }
        }
        return start;
    }

    private void rebuildDirectHistoryForRetry(
            String currentMessage, List<ToolCallResult> pendingToolResults,
            String modelOverride) {
        rebuildDirectHistoryForRetry(currentMessage, pendingToolResults, modelOverride, false);
    }

    private void rebuildDirectHistoryForRetry(
            String currentMessage, List<ToolCallResult> pendingToolResults,
            String modelOverride, boolean keepNativeProcess) {
        List<CompactionService.ConversationEntry> entries = new ArrayList<>(
                conversationLedger.snapshot().activeEntries());
        Set<String> pendingCallIds = new LinkedHashSet<>();
        if (pendingToolResults != null) {
            for (ToolCallResult result : pendingToolResults) {
                if (result != null && result.callId != null) {
                    pendingCallIds.add(result.callId);
                }
            }
        }

        boolean pendingUserRemoved = currentMessage == null;
        for (int i = entries.size() - 1; i >= 0; i--) {
            CompactionService.ConversationEntry entry = entries.get(i);
            if (!pendingUserRemoved && entry.type == CompactionService.EntryType.USER
                    && Objects.equals(currentMessage, entry.content)) {
                entries.remove(i);
                pendingUserRemoved = true;
                continue;
            }
            if (entry.type == CompactionService.EntryType.TOOL_RESULT
                    && pendingCallIds.contains(entry.toolCallId)) {
                entries.remove(i);
            }
        }
        // Pending call envelopes deliberately remain dangling here: the exact matching
        // tool results are supplied once on the retried request.
        if (keepNativeProcess) directLlmClient.clearHistoryForProviderSwitch();
        rebuildDirectHistory(entries, !keepNativeProcess, false, false, modelOverride);
    }

    private boolean looksLikeFailedSummary(String summary) {
        if (summary == null) return true;
        String normalized = summary.strip().toLowerCase(Locale.ROOT);
        return normalized.startsWith("[error:")
                || normalized.startsWith("[kompile serving error:")
                || normalized.startsWith("[anthropic api error")
                || normalized.startsWith("[radius api error");
    }

    /**
     * Refresh the compaction budget from the real context window of the model this
     * chat is talking to: per-agent override first, then the configured model; the
     * resolver consults the live CLI catalogs, the static table, and — for staged
     * local GGUFs unknown to both — the local serving origin's /api/llm/status.
     * On the Claude Code route, reported model limits precede the catalogs and
     * the local native auto-compact window bounds the working budget. Neither
     * that window nor Kompile's fallback threshold claims a native trigger.
     * Server mode keeps the default budget (the server bounds its own context).
     */
    private void refreshCompactionBudget(AgentConfig agent) {
        if (directLlmClient == null) return;
        try {
            String override = agent != null ? activeModelOverride() : null;
            ChatConfig chatConfig = directLlmClient.getChatConfig();
            ModelContextResolver.ModelLimits limits = directLlmClient.contextBudgetLimits(contextResolver, override);
            compactionService.setMaxTokens(limits.contextWindow());
            compactionService.configure(
                    chatConfig.isAutoCompactEnabled(),
                    chatConfig.getAutoCompactThreshold(),
                    limits.maxOutputTokens(),
                    chatConfig.getCompactionReserveTokens());
            directLlmClient.setContextWindowTokens(limits.contextWindow());
            refreshContextDisplayWindow(limits.contextWindow());
            directLlmClient.setWireMaxOutputTokens(compactionService.wireMaxOutputTokens());
            refreshNativeCompactionTrigger();
        } catch (Exception e) {
            // Budget refresh must never break a chat turn; keep the previous budget.
        }
    }

    private boolean hasAutoCompactableHistory() {
        if (!compactionService.isAutoCompactEnabled()) return false;
        var entries = conversationLedger.snapshot().activeEntries();
        if (compactionService.estimateTokens(entries) <= compactionService.preserveRecentTokens()) return false;
        return ConversationBoundaryPlanner.preserveFrom(
                entries, compactionService, compactionService.preserveRecentTokens()) > 0
                || (directLlmClient != null && directLlmClient.supportsAnthropicOnDemandCompaction(activeModelOverride()));
    }

    private void refreshNativeCompactionTrigger() {
        directLlmClient.setNativeCompactionTriggerTokens(
                hasAutoCompactableHistory() ? compactionService.triggerTokens() : 0);
    }

    /** Refresh policy immediately after a live /auto-compact configuration change. */
    public void refreshCompactionPolicy() {
        refreshCompactionBudget(activeAgentConfig());
    }

    /**
     * Turn-start auto-compaction. Runs the same LLM summarization as /compact when
     * the tracked history (or the provider-reported prompt size of the last call)
     * is near the model's context window; falls back to deterministic pruning plus
     * a digest rewrite of the wire history when summarization fails. Turn start is
     * the only point where wholesale wire-history replacement is safe — mid-loop,
     * only in-place tool-content shrinking is allowed.
     */
    private void maybeAutoCompactBeforeTurn(
            String pendingMessage, String systemPrompt, ArrayNode toolDefs,
            String modelOverride) {
        if (directLlmClient == null) return;
        compactHistoryBeforeTurn(pendingMessage, systemPrompt, toolDefs, modelOverride);
        // Each compaction Kompile commits replaces the Claude Code session and clears
        // the reported failure. If it is still reported, Kompile could not compact its
        // own history, which is often too short to summarize because the session's
        // tool output never reaches it. Leave the session that no longer fits for a
        // new one restored from that history.
        if (directLlmClient.claudeCompactionFailed() && compactionService.isAutoCompactEnabled()
                && !isCancelled() && claudeCodeRoute(modelOverride)) {
            emitLine(renderer.dim("Claude Code could not compact its session. The conversation "
                    + "continues in a new Claude Code session restored from Kompile's history, "
                    + "without the old session's tool output."));
            rebuildDirectHistory(conversationLedger.snapshot().activeEntries());
            // Nothing was committed, so the ledger would still resume the old session.
            conversationLedger.forgetNativeSession(CLAUDE_NATIVE_TRANSPORT);
        }
    }

    /**
     * Pre-flight validation that the incoming user message can fit inside the active model's
     * context window. Runs after turn-start auto-compaction so compactable history is already
     * shrunk; rejects only messages that cannot fit even on their own, giving the user clear
     * token counts and actionable guidance before dispatching to the local runner or API.
     */
    private void validateInputFitsContext(String pendingMessage, String systemPrompt) {
        if (!isDirectMode() || directLlmClient == null
                || pendingMessage == null || pendingMessage.isBlank()
                || DirectLlmClient.isProviderFollowUp(pendingMessage)) {
            return;
        }
        int contextWindow = compactionService.getMaxTokens();
        if (contextWindow <= 0) return;

        long messageTokens = compactionService.estimateTextTokens(pendingMessage);
        if (pendingAttachments != null && !pendingAttachments.isEmpty()) {
            for (AttachmentInput att : pendingAttachments) {
                if (att == null) continue;
                if (att.isImage()) {
                    messageTokens += 1_000L;
                } else if (att.textContent() != null) {
                    messageTokens += compactionService.estimateTextTokens(att.textContent());
                }
            }
        }
        String modelLabel = activeModelForBudget();
        if (modelLabel.isBlank()) modelLabel = "the active model";
        boolean localRoute = isLocalProviderRoute();

        if (messageTokens >= contextWindow) {
            String detail = "Input message is too long (~" + messageTokens + " tokens) for "
                    + modelLabel + "'s context window (" + contextWindow + " tokens). "
                    + "Shorten your message"
                    + (localRoute
                            ? ", reduce attachments, or raise the local limit (/local-runtime prefill <tokens|auto>)."
                            : ", reduce attachments, or switch to a model with a larger context window.");
            emitLine(renderer.red("  ✗ " + detail));
            throw new ProviderChatFailure(detail, FailureKind.CONTEXT_OVERFLOW, 400, true);
        }

        if (localRoute && !hasAutoCompactableHistory()) {
            long systemTokens = compactionService.estimateTextTokens(systemPrompt);
            long totalBase = saturatingAdd(messageTokens, systemTokens);
            if (totalBase >= contextWindow) {
                String detail = "Input message (~" + messageTokens + " tokens) plus system prompt (~"
                        + systemTokens + " tokens) exceeds " + modelLabel
                        + "'s active context window (" + contextWindow + " tokens). "
                        + "Shorten your message or raise the local limit (/local-runtime prefill <tokens|auto>).";
                emitLine(renderer.red("  ✗ " + detail));
                throw new ProviderChatFailure(detail, FailureKind.CONTEXT_OVERFLOW, 400, true);
            }
        }
    }

    private void compactHistoryBeforeTurn(
            String pendingMessage, String systemPrompt, ArrayNode toolDefs,
            String modelOverride) {
        if (!hasAutoCompactableHistory()) return;
        ProviderCompactionCapabilities capabilities = directLlmClient.compactionCapabilities(modelOverride);
        ProviderCompactionCapabilities.NativeCompaction nativeCompaction = capabilities.nativeCompaction();
        // Claude Code compacts the session it owns and reports it on its stream.
        // Summarizing here would replace that session with a new one seeded from
        // Kompile's summary, so Kompile steps in only after Claude Code reported
        // that its own compaction failed.
        boolean claudeCodeFallback =
                nativeCompaction == ProviderCompactionCapabilities.NativeCompaction.CLAUDE_CODE_SESSION;
        if (claudeCodeFallback && !directLlmClient.claudeCompactionFailed()) return;
        // A restored provider-owned session is opaque. Its portable ledger can be
        // much larger than the bounded seed or already-compacted native context.
        // Unknown occupancy is not evidence of pressure: wait for native usage
        // (or an actual overflow), rather than compacting immediately on resume.
        if (!claudeCodeFallback && lastReportedInputTokens <= 0L
                && capabilities.historyOwnership() == ProviderCompactionCapabilities.HistoryOwnership.PROVIDER) {
            return;
        }
        String pendingRequestMessage = reminderManager == null
                ? pendingMessage : reminderManager.previewUserTurn(pendingMessage);
        long fallbackInputTokens = projectedInputTokens(pendingRequestMessage);
        if (lastReportedInputTokens <= 0L && toolDefs != null) {
            fallbackInputTokens = saturatingAdd(fallbackInputTokens,
                    compactionService.estimateTextTokens(toolDefs.toString()));
        }
        long projectedInputTokens = projectedRequestInputTokens(
                fallbackInputTokens, pendingRequestMessage, systemPrompt, toolDefs,
                null, modelOverride, pendingAttachments);
        // This counter has no attachment input. Do not label a text-only count as
        // authoritative for a request that will also send pending media/documents.
        // The provider-reported occupancy recorded after every completed send is
        // the total context input (uncached + cache-read + cache-write), so the
        // anchored projection is already authoritative mid-conversation; the
        // count_tokens HTTP round trip over the full request is only needed when
        // no anchor exists (first turn after a replay/restore), and at ~500K
        // tokens it otherwise adds a full server-side tokenization pass per turn.
        TokenCountResult exact = lastReportedInputTokens <= 0L
                && (pendingAttachments == null || pendingAttachments.isEmpty())
                ? directLlmClient.countInputTokens(
                        pendingRequestMessage, systemPrompt, toolDefs, null, modelOverride)
                : TokenCountResult.unsupported();
        if (exact.exact() && exact.inputTokens() > 0L) {
            // A count of this request supersedes both the estimate and older usage.
            // Anchor growth to the raw user entry the caller appends next. The count
            // already includes its reminder-decorated wire form, system prompt and tools.
            projectedInputTokens = exact.inputTokens();
            recordReportedContextUsage(exact.inputTokens(),
                    compactionService.estimateTextTokens(pendingMessage));
        }
        // On the Claude Code route the reported failure is the trigger: Claude Code
        // attempts compaction only past its own threshold, and Kompile's measure of
        // that session lags behind it (the session's tool output is not in the
        // ledger, and a request refused as too long reports no usage).
        // On kompile-local, run Tier 1 eager zero-LLM tool pruning at ~70% of the active ceiling
        // before hitting the 85% LLM-compaction threshold so most turns never stall on summarization.
        boolean localEagerPruneNeeded = !claudeCodeFallback
                && isLocalProviderRoute()
                && compactionService.isAutoCompactEnabled()
                && projectedInputTokens >= (long) Math.floor(compactionService.getMaxTokens() * 0.70d);
        if (!claudeCodeFallback && !localEagerPruneNeeded && !compactionService.needsCompaction(projectedInputTokens)) return;

        // Anthropic performs compaction inside the pending Messages request and
        // returns a portable compaction block that is committed below with the
        // response. Do not preempt it with generic summarization.
        if (nativeCompaction == ProviderCompactionCapabilities.NativeCompaction.ANTHROPIC_MESSAGES
                && compactionService.triggerTokens() >= 50_000
                && !directLlmClient.supportsAnthropicOnDemandCompaction(modelOverride)
                && directLlmClient.anthropicThresholdCompactionAvailable(modelOverride)) {
            return;
        }

        // Generic client-owned, measurable wire histories get the cheap tier first.
        // Do not rewrite native checkpoints or provider-owned sessions: their opaque
        // state cannot be reconstructed or measured from the portable ledger.
        if (nativeCompaction == ProviderCompactionCapabilities.NativeCompaction.NONE
                && directLlmClient.estimateInputTokens(pendingRequestMessage, systemPrompt,
                        toolDefs, null, modelOverride, pendingAttachments).supported()) {
            ConversationLedger.Snapshot pruningSnapshot = conversationLedger.snapshot();
            int keepFrom = ConversationBoundaryPlanner.preserveFrom(
                    pruningSnapshot.activeEntries(), compactionService,
                    compactionService.preserveRecentTokens());
            CompactionService.CompactionResult pruned = compactionService.pruneToolResults(
                    pruningSnapshot.activeEntries(), keepFrom);
            if (pruned.isCompacted() && !isCancelled()) {
                rebuildDirectHistory(pruned.getEntries());
                TokenCountResult measured = pendingAttachments == null
                        || pendingAttachments.isEmpty()
                        ? directLlmClient.countInputTokens(pendingRequestMessage, systemPrompt,
                                toolDefs, null, modelOverride)
                        : TokenCountResult.unsupported();
                if (!measured.exact()) {
                    measured = directLlmClient.estimateInputTokens(pendingRequestMessage, systemPrompt,
                            toolDefs, null, modelOverride, pendingAttachments);
                }
                if (measured.supported()) {
                    projectedInputTokens = measured.inputTokens();
                    // Anchor projected occupancy to the unchanged raw ledger. Otherwise
                    // its archived tool bodies would falsely refill the next request.
                    recordReportedContextUsage(projectedInputTokens,
                            compactionService.estimateTextTokens(pendingMessage));
                    if (!compactionService.needsCompaction(projectedInputTokens)) return;
                }
            }
        }
        // If we entered only for Tier 1 eager local pruning and remain below the main compaction
        // threshold, do not escalate to Tier 2 summarization yet.
        if (!claudeCodeFallback && !compactionService.needsCompaction(projectedInputTokens)) return;

        ConversationLedger.Snapshot snapshot = conversationLedger.snapshot();
        List<CompactionService.ConversationEntry> conversationHistory = snapshot.activeEntries();
        int preserveIndex = ConversationBoundaryPlanner.preserveFrom(
                conversationHistory, compactionService,
                compactionService.preserveRecentTokens());
        // Fixed system instructions and tool definitions are not reducible. If
        // every prior conversation entry belongs to the newest exchange, an LLM
        // summary cannot create headroom and may actually grow a tiny history.
        if (preserveIndex <= 0 && !directLlmClient.supportsAnthropicOnDemandCompaction(modelOverride)) {
            return;
        }
        int tokensBefore = compactionService.estimateTokens(conversationHistory);
        long irreducibleInputTokens = Math.max(0L, projectedInputTokens - tokensBefore);
        // A new Claude Code session drops everything the old one held, so none of
        // it is irreducible there.
        if (!claudeCodeFallback && irreducibleInputTokens >= compactionService.triggerTokens()) {
            // The system prompt, tool schemas, and pending user input already fill
            // the budget. Summarizing conversation history cannot cross the trigger.
            return;
        }
        if (claudeCodeFallback) {
            emitLine(renderer.dim("Claude Code could not compact its session. Kompile is "
                    + "compacting the conversation; it continues in a new Claude Code session."));
        }
        // Auto-compaction runs silently otherwise (activity is not yet "Thinking"
        // at this point); show the same live "Compacting" surface as /compact.
        notifyCompactionStart("Compacting context (~" + tokensBefore + " tokens)...");
        CompactionProgressIndicator autoProgress = CompactionProgressIndicator.start(
                "compact:auto:" + System.nanoTime(), renderer,
                conversationHistory.size(), tokensBefore,
                this::emitLine, this::setForegroundActivity);
        try {
            ForceCompactResult forced = forceCompact(null, autoProgress);
            if (forced.isSuccess()) {
                autoProgress.complete(forced.getTokensBefore(), forced.getTokensAfter(),
                        forced.getPreservedTurns());
                resetReportedContextUsage();
                return;
            }
            if (forced.getStatus() == ForceCompactResult.Status.NOOP) {
                autoProgress.noop(forced.getMessage());
                return;
            }
            if (isCancelled()) {
                autoProgress.failed("Compaction was cancelled; retrying next turn.");
                return;
            }
            autoProgress.phase("Writing a deterministic digest checkpoint");

            // Summarization unavailable or failed — commit a deterministic VCC portable
            // digest at the same complete-exchange boundary. Raw events remain durable.
            List<CompactionService.ConversationEntry> prefixEntries =
                    conversationHistory.subList(0, preserveIndex);
            List<CompactionService.ConversationEntry> tail = new ArrayList<>(
                    conversationHistory.subList(preserveIndex, conversationHistory.size()));
            VccCompactionSupport.CompiledBundle vccFallback = VccCompactionSupport.compileAndArchive(
                    prefixEntries, exactToolArchive(), conversationSessionId, objectMapper);
            String digest = vccFallback.deterministicDigest();
            if (digest.isBlank() || estimateCompactedTokens(digest, tail) >= tokensBefore) {
                digest = compactionService.renderDigest(prefixEntries);
            }
            if (digest.isBlank()) {
                autoProgress.abandonIfActive(
                        "Nothing could be summarized from the older history.");
                return;
            }
            digest = withCompactionReload(digest, prefixEntries, tail, tokensBefore);
            digest = withVccRecoveryBlock(digest, vccFallback, tail, tokensBefore);
            List<CompactionService.ConversationEntry> candidate = new ArrayList<>();
            candidate.add(CompactionService.ConversationEntry.system(
                    ConversationLedger.SUMMARY_MARKER + digest));
            candidate.addAll(tail);
            int tokensAfter = compactionService.estimateTokens(candidate);
            if (tokensAfter >= tokensBefore || isCancelled()) {
                autoProgress.failed(
                        "A deterministic digest could not reduce the context; retrying next turn.");
                return;
            }
            if (!conversationLedger.commitCompaction(
                    snapshot.version(), snapshot.coveredThroughForPrefix(preserveIndex), digest,
                    "deterministic", directLlmClient.getConfiguredProvider(),
                    directLlmClient.getConfiguredModel(), tokensBefore, tokensAfter)) {
                autoProgress.failed("Conversation changed during compaction; retrying next turn.");
                return;
            }
            rebuildDirectHistoryForProviderSwitch();
            if (sessionMetrics != null) {
                sessionMetrics.recordCompaction(tokensBefore, tokensAfter);
            }
            autoProgress.complete(tokensBefore, tokensAfter, tail.size());
            resetReportedContextUsage();
            emitCompactionEvent(tokensBefore, tokensAfter, directLlmClient.getConfiguredModel(),
                    digest, true, "deterministic");
        } catch (RuntimeException autoCompactFailure) {
            autoProgress.failed(AgenticChatLoop.describeThrowable(autoCompactFailure));
            throw autoCompactFailure;
        } finally {
            // Catches any early return this refactor missed; a no-op when the
            // indicator already reached a terminal state above.
            autoProgress.abandonIfActive(null);
        }
    }

    private long projectedInputTokens(String pendingMessage) {
        ConversationLedger.Snapshot snapshot = conversationLedger.snapshot();
        List<CompactionService.ConversationEntry> entries = snapshot.activeEntries();
        long pendingTokens = compactionService.estimateTextTokens(pendingMessage);
        if (lastReportedInputTokens <= 0L) {
            if (canReplayNativeCheckpoint(snapshot.checkpoint()) && !entries.isEmpty()
                    && entries.get(0).type == CompactionService.EntryType.SYSTEM
                    && entries.get(0).content.startsWith(ConversationLedger.SUMMARY_MARKER)) {
                // This portable digest is omitted from the native wire projection.
                // Opaque occupancy remains unknown until a count/usage arrives; only
                // visible growth is estimable, with overflow recovery still available.
                entries = entries.subList(1, entries.size());
            }
            long systemTokens = compactionService.estimateTextTokens(
                    buildSystemPrompt(activeAgentConfig()));
            return saturatingAdd(saturatingAdd(
                    compactionService.estimateTokens(entries), pendingTokens), systemTokens);
        }
        long historyGrowth = Math.max(0L,
                compactionService.estimateTokens(entries) - lastReportedHistoryTokens);
        return saturatingAdd(saturatingAdd(lastReportedInputTokens, historyGrowth), pendingTokens);
    }

    private long projectedRequestInputTokens(
            long fallback, String message, String systemPrompt, ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults, String modelOverride,
            List<AttachmentInput> attachments) {
        if (lastReportedInputTokens > 0L || directLlmClient == null) return fallback;
        // Without a valid usage anchor (initial restore or textual history repair),
        // both compaction decisions must measure the wire projection, not repeated
        // memory snapshots in the ledger. Opaque checkpoints use the visible-growth
        // fallback above, never their portable-only digest.
        TokenCountResult estimate = directLlmClient.estimateInputTokens(
                message, systemPrompt, toolDefs, toolResults, modelOverride, attachments);
        return estimate.supported() ? estimate.inputTokens() : fallback;
    }

    private static long saturatingAdd(long left, long right) {
        if (left < 0L) left = 0L;
        if (right < 0L) right = 0L;
        return Long.MAX_VALUE - left < right ? Long.MAX_VALUE : left + right;
    }

    private void recordReportedContextUsage(long inputTokens, long pendingHistoryTokens) {
        ConversationLedger.Snapshot snapshot = conversationLedger.snapshot();
        lastReportedInputTokens = inputTokens;
        lastReportedHistoryTokens = saturatingAdd(
                compactionService.estimateTokens(snapshot.activeEntries()), pendingHistoryTokens);
        lastReportedCheckpoint = snapshot.checkpoint();
    }

    private void resetReportedContextUsage() {
        lastReportedInputTokens = 0L;
        lastReportedHistoryTokens = 0L;
        lastReportedCheckpoint = null;
        lastMeasuredClaudeSession = null;
    }

    /** The model-aware context budget currently in effect, in tokens. */
    public int contextWindowTokens() {
        return compactionService.getMaxTokens();
    }

    /**
     * The active model's context window resolved now, the same way a turn resolves its
     * budget, so it is right before the first turn and after a model switch.
     */
    public int resolvedContextWindowTokens() {
        if (directLlmClient == null) return contextWindowTokens();
        String override = activeModelOverride();
        return directLlmClient.contextBudgetLimits(contextResolver, override).contextWindow();
    }

    /**
     * Whether the active model accepts images: the serving status for a staged model,
     * else the catalogs. Empty when nothing knows.
     */
    public Optional<Boolean> imageInputSupport() {
        if (directLlmClient == null) return Optional.empty();
        return contextResolver.resolveImageInput(directLlmClient.getChatConfig(), activeModelOverride());
    }

    /** The model the next turn talks to: the active agent's override, else the configured model. */
    public String activeModel() {
        String override = activeModelOverride();
        if (override != null || directLlmClient == null) return override;
        return directLlmClient.getChatConfig().getModel();
    }

    /** Most recent provider-measured request size, from exact counting or usage (0 if none yet). */
    public long lastReportedInputTokens() {
        return lastReportedInputTokens;
    }

    /**
     * True on the Claude Code route: Claude Code compacts the session it owns,
     * and that session holds tool output Kompile's history never sees, so only
     * its reported usage measures the context.
     */
    public boolean claudeCodeCompactsSession() {
        return claudeCodeRoute(activeModelOverride());
    }

    private boolean claudeCodeRoute(String modelOverride) {
        return directLlmClient != null
                && directLlmClient.compactionCapabilities(modelOverride).nativeCompaction()
                        == ProviderCompactionCapabilities.NativeCompaction.CLAUDE_CODE_SESSION;
    }

    /** Invalidate cached local status and learned rejection ceilings after runtime sizing changes. */
    public void invalidateLocalContextCache() {
        contextResolver.invalidateCache();
        if (directLlmClient != null) {
            directLlmClient.clearLearnedContextWindow();
        }
    }

    private boolean isLocalProviderRoute() {
        if (directLlmClient == null) return false;
        ChatConfig cfg = directLlmClient.getChatConfig();
        String provider = cfg != null ? cfg.routeProvider() : directLlmClient.getConfiguredProvider();
        return "kompile-local".equalsIgnoreCase(provider)
                || DirectLlmClient.isLocalOpenAiProvider(provider);
    }

    private boolean isFastLocalCompactionMode() {
        if (directLlmClient == null || directLlmClient.getChatConfig() == null) return false;
        return ChatConfig.LOCAL_COMPACTION_MODE_FAST.equalsIgnoreCase(
                directLlmClient.getChatConfig().getLocalCompactionMode());
    }

    /**
     * Compact verbose local-model tool schemas when they exceed this token budget even if the
     * model advertises a large context window (e.g. 128k small GGUFs where multi-thousand-token
     * tool prose slows prefill and degrades tool-calling quality).
     */
    static final long LOCAL_TOOL_COMPACTION_THRESHOLD_TOKENS = 2_000L;

    /**
     * Adaptive prompt defense for local provider routes: trims verbose prose descriptions inside
     * a copy of {@code toolDefs} while preserving every tool name, parameter name, type, and
     * required list whenever either (a) a tight window ({@code <= 8192} tokens) would exceed 50%
     * utilization on system + tool tokens, or (b) tool schemas alone exceed
     * {@link #LOCAL_TOOL_COMPACTION_THRESHOLD_TOKENS}.
     */
    ArrayNode adaptToolDefinitionsForLocalWindow(ArrayNode toolDefs, String systemPrompt) {
        if (toolDefs == null || toolDefs.isEmpty()) {
            return toolDefs;
        }
        int window = compactionService.getMaxTokens();
        long toolTokens = compactionService.estimateTextTokens(toolDefs.toString());
        long threshold = Math.min(LOCAL_TOOL_COMPACTION_THRESHOLD_TOKENS,
                activePromptBudgetPolicy().toolCompactionThresholdTokens());
        boolean tightWindowExceeded = window > 0 && window <= 8_192
                && compactionService.estimateTextTokens(systemPrompt) + toolTokens
                > (long) Math.floor(window * 0.50d);
        if (!tightWindowExceeded && toolTokens <= threshold) {
            return toolDefs;
        }
        Map<String, String> compactHints = toolRegistry != null
                ? toolRegistry.compactHintsForAgent(turnAgentConfig)
                : Map.of();
        return compactToolDefinitionsForTightWindow(toolDefs, 120, 48, compactHints);
    }

    public static ArrayNode compactToolDefinitionsForTightWindow(
            ArrayNode toolDefs, int maxToolDescChars, int maxParamDescChars) {
        return compactToolDefinitionsForTightWindow(toolDefs, maxToolDescChars, maxParamDescChars, Map.of());
    }

    public static ArrayNode compactToolDefinitionsForTightWindow(
            ArrayNode toolDefs, int maxToolDescChars, int maxParamDescChars,
            Map<String, String> compactHints) {
        if (toolDefs == null) return null;
        Map<String, String> hints = compactHints == null ? Map.of() : compactHints;
        ArrayNode copy = toolDefs.deepCopy();
        for (JsonNode entry : copy) {
            if (!(entry instanceof ObjectNode toolObj)) continue;
            // Supports OpenAI {function: {...}}, direct MCP {name, description, inputSchema},
            // and Anthropic {name, description, input_schema} shapes.
            ObjectNode target = toolObj.path("function").isObject()
                    ? (ObjectNode) toolObj.get("function") : toolObj;
            String toolName = target.path("name").asText(null);
            String curatedHint = toolName == null ? null : hints.get(toolName);
            if (curatedHint != null && !curatedHint.isBlank()) {
                target.put("description", curatedHint.length() > 200
                        ? curatedHint.substring(0, 197) + "..." : curatedHint);
            } else {
                trimJsonStringField(target, "description", maxToolDescChars);
            }
            JsonNode schema = target.has("inputSchema") ? target.get("inputSchema")
                    : target.has("input_schema") ? target.get("input_schema")
                    : target.get("parameters");
            if (schema instanceof ObjectNode schemaObj) {
                schemaObj.remove("additionalProperties");
                JsonNode props = schemaObj.get("properties");
                if (props instanceof ObjectNode propsObj) {
                    propsObj.fields().forEachRemaining(e -> {
                        if (e.getValue() instanceof ObjectNode propObj) {
                            propObj.remove("additionalProperties");
                            propObj.remove("minimum");
                            propObj.remove("maximum");
                            trimJsonStringField(propObj, "description", maxParamDescChars);
                        }
                    });
                }
            }
        }
        return copy;
    }

    private static void trimJsonStringField(ObjectNode obj, String field, int maxChars) {
        JsonNode node = obj.get(field);
        if (node == null || !node.isTextual()) return;
        String text = node.asText().replaceAll("\\s+", " ").trim();
        if (text.length() <= maxChars) return;
        int period = text.indexOf(". ");
        if (period > 16 && period + 1 <= maxChars) {
            obj.put(field, text.substring(0, period + 1));
            return;
        }
        obj.put(field, text.substring(0, Math.max(16, maxChars - 3)).trim() + "...");
    }

    public String claudeCompactionPolicyDescription() {
        return directLlmClient.claudeCompactionPolicyDescription(activeModelOverride());
    }

    public boolean autoCompactEnabled() { return compactionService.isAutoCompactEnabled(); }
    public int compactionTriggerTokens() { return compactionService.triggerTokens(); }
    public int compactionReserveTokens() { return compactionService.effectiveReserveTokens(); }
    public int maxOutputTokens() { return compactionService.getMaxOutputTokens(); }
    public double autoCompactThreshold() { return compactionService.getTriggerRatio(); }

    public String compactionStrategyDescription() {
        if (directLlmClient == null) return "server-managed";
        String model = activeModelOverride();
        var capabilities = directLlmClient.compactionCapabilities(model);
        String compaction = switch (capabilities.nativeCompaction()) {
            case ANTHROPIC_MESSAGES -> "Anthropic server compaction";
            case OPENAI_RESPONSES -> "OpenAI Responses compaction";
            case OPENCODE_SESSION -> "OpenCode session summarize";
            case CLAUDE_CODE_SESSION -> "Claude Code session compaction";
            case NONE -> "generic structured summary";
        };
        String counting = switch (capabilities.tokenCounting()) {
            case ANTHROPIC_MESSAGES -> "Anthropic count_tokens";
            case OPENAI_RESPONSES -> "Responses input_tokens";
            case GEMINI -> "Gemini countTokens";
            case NONE -> "reported usage + estimate";
        };
        return compaction + " (" + counting + ", deterministic fallback)";
    }

    /**
     * Result of a forced compaction invocation.
     */
    public static class ForceCompactResult {
        public enum Status { OK, NOOP, UNSUPPORTED, FAILED }

        private final Status status;
        private final String message;
        private final int tokensBefore;
        private final int tokensAfter;
        private final int preservedTurns;
        private final String summary;
        private final boolean usedFallback;

        private ForceCompactResult(Status status, String message, int tokensBefore,
                                   int tokensAfter, int preservedTurns, String summary,
                                   boolean usedFallback) {
            this.status = status;
            this.message = message;
            this.tokensBefore = tokensBefore;
            this.tokensAfter = tokensAfter;
            this.preservedTurns = preservedTurns;
            this.summary = summary;
            this.usedFallback = usedFallback;
        }

        public static ForceCompactResult ok(int before, int after, int preserved, String summary) {
            return new ForceCompactResult(Status.OK, null, before, after, preserved, summary, false);
        }

        public static ForceCompactResult ok(int before, int after, int preserved, String summary,
                                            boolean usedFallback) {
            return new ForceCompactResult(Status.OK, null, before, after, preserved, summary, usedFallback);
        }

        public static ForceCompactResult noop(String msg) {
            return new ForceCompactResult(Status.NOOP, msg, 0, 0, 0, null, false);
        }

        public static ForceCompactResult unsupported(String msg) {
            return new ForceCompactResult(Status.UNSUPPORTED, msg, 0, 0, 0, null, false);
        }

        public static ForceCompactResult failed(String msg) {
            return new ForceCompactResult(Status.FAILED, msg, 0, 0, 0, null, false);
        }

        public Status getStatus() { return status; }
        public String getMessage() { return message; }
        public int getTokensBefore() { return tokensBefore; }
        public int getTokensAfter() { return tokensAfter; }
        public int getPreservedTurns() { return preservedTurns; }
        public String getSummary() { return summary; }
        public boolean isUsedFallback() { return usedFallback; }
        public boolean isSuccess() { return status == Status.OK; }
    }

    /**
     * Run the agentic chat loop for a single user message.
     * When planning mode is active, first runs a read-only planning pass,
     * then returns the plan for user approval before executing.
     */
    public String chat(String message, String sessionId, String agentName,
                        String serverAgent, boolean ragEnabled) {
        String originalUserPrompt = extractOriginalUserPrompt(message);
        if (!DirectLlmClient.isProviderFollowUp(message)) {
            lastRealUserRequest = originalUserPrompt;
        }
        // One agent per turn: its prompt, tools, compaction and model routing
        // all come from the chat's agent, which this name selects.
        AgentConfig agent = selectAgent(agentName);
        workflowController.beginTurn(originalUserPrompt, sessionId);
        todoAutopilot.beginTurn();
        synchronized (executedDeflectionReceipts) {
            deflectionReceiptTurn.incrementAndGet();
            executedDeflectionReceipts.setLength(0);
            memoryCalledThisTurn.set(false);
        }
        failedEditTracker.clear();
        failedEditMandateCorrections = 0;
        completionClaimTracker.resetForTurn();
        completionClaimCorrections = 0;
        memoryMandateCorrections = 0;
        memoryMandateActive = memoryMandateApplies();
        if (memoryMandateActive) {
            MemoryResponseMandate.Settings mandateSettings = MemoryResponseMandate.Settings.load(workingDirectory);
            if (mandateSettings.mode() == MemoryResponseMandate.Mode.SMART
                    && MemoryResponseMandate.isSmartSatisfied(message, memoryRecalledInSession)) {
                memoryCalledThisTurn.set(true);
            }
        }
        responseHold.discard();
        // Ask for the memory call up front; the hold and the turn-end gate enforce it.
        if (memoryMandateActive && !memoryCalledThisTurn.get()
                && !DirectLlmClient.isProviderFollowUp(message)
                && !TodoAutopilot.isHarnessReminder(message)) {
            message = MemoryResponseMandate.withTurnDirective(message, memoryAlreadyActiveInDirectLoop());
        }
        compileFixAttempts = 0;
        compileFixFindings[0] = null;
        lastTurnHasMoreOutput = false;
        resetTurnThinking();
        boolean recordLive = sessionId != null && !sessionId.isBlank() && !SubagentDelegationGuard.isSubagent();
        if (recordLive) {
            this.activeLiveSessionId = sessionId;
            CliLiveEventLog.turnStart(liveConversationsDir, sessionId, originalUserPrompt);
        }
        try {
            if (planningMode && exitPlanModeTool != null) {
                return chatWithPlanning(
                        message, originalUserPrompt, sessionId, agent, serverAgent, ragEnabled);
            }

            return chatInternal(
                    message, originalUserPrompt, sessionId, agent, serverAgent, ragEnabled);
        } finally {
            // However the turn ended, text still held is the last thing the agent said.
            releaseHeldResponse();
            finalizeTurnThinking();
            if (directLlmClient != null) directLlmClient.setMemoryToolGate(false);
            turnAgentConfig = null;
            workflowController.completeTurn();
            if (recordLive) {
                CliLiveEventLog.turnEnd(liveConversationsDir, sessionId);
                this.activeLiveSessionId = null;
            }
        }
    }

    /** Whether the memory mandate binds a turn of this loop. */
    private boolean memoryMandateApplies() {
        if (!memoryMandateAllowed || SubagentDelegationGuard.isSubagent()) return false;
        // A session without the memory tool cannot satisfy the mandate.
        if (toolRegistry != null && toolRegistry.get(MemoryResponseMandate.MEMORY_TOOL) == null) {
            return false;
        }
        // Local instruct models whose chat template declares no tool-calling support (e.g.
        // EXAONE-3.5) cannot invoke `memory`; holding and retrying their reply wastes tokens
        // and causes them to print inline fake memoryRecall blocks.
        if (directLlmClient != null) {
            ChatConfig cfg = directLlmClient.getChatConfig();
            if (cfg != null && "kompile-local".equalsIgnoreCase(cfg.routeProvider())
                    && !KompileLocalModels.supportsToolCalling(cfg.getModel())) {
                return false;
            }
        }
        return MemoryResponseMandate.Settings.load(workingDirectory).enabled();
    }

    /** Whether Kompile's own direct tool loop already exposes {@code memory} as an active tool. */
    private boolean memoryAlreadyActiveInDirectLoop() {
        if (!isDirectMode() || toolRegistry == null) return false;
        ChatConfig cfg = directLlmClient == null ? null : directLlmClient.getChatConfig();
        if (cfg != null && (cfg.isClaudeCliNative() || cfg.isAgyCliNative()
                || cfg.isOpenCodeNative() || cfg.isAcpNative())) {
            return false;
        }
        return toolRegistry.getDynamicToolManager().isActive(MemoryResponseMandate.MEMORY_TOOL);
    }

    /** Response text is held while the turn's memory mandate is unmet. */
    private boolean holdingResponse() {
        return memoryMandateActive && !memoryCalledThisTurn.get();
    }

    /** Render the held response text, if any. */
    private void releaseHeldResponse() {
        String held = responseHold.release();
        if (held == null) return;
        StreamingMarkdownRenderer markdown = presentationMarkdownRenderer();
        markdown.accept(held);
        markdown.flush();
    }

    private String chatWithPlanning(String message, String originalUserPrompt,
                                    String sessionId, AgentConfig agent,
                                    String serverAgent, boolean ragEnabled) {
        exitPlanModeTool.reset();

        // Phase 1: Planning pass with planner agent
        AgentConfig plannerAgent = agentRegistry.get("planner");
        if (plannerAgent == null) {
            plannerAgent = agentRegistry.getDefault();
        }

        emitLine(renderer.bold(renderer.cyan("  ╭─ Planning Mode ─────────────────────────────────────╮")));
        emitLine(renderer.cyan("  │") + renderer.dim("  Analyzing task with read-only tools...              ") + renderer.cyan("│"));
        emitLine(renderer.cyan("  │") + renderer.dim("  Call exit_plan_mode when plan is ready.             ") + renderer.cyan("│"));
        emitLine(renderer.bold(renderer.cyan("  ╰───────────────────────────────────────────────────────╯")));
        emitLine("");

        String planResponse = chatInternal(
                message, originalUserPrompt, sessionId, plannerAgent, serverAgent, ragEnabled);

        // Show the checklist after planning
        List<TodoWriteTool.TodoItem> todos = TodoWriteTool.getTodos(sessionId, workingDirectory);
        if (!todos.isEmpty()) {
            emitLine("");
            emitLine(renderer.bold(renderer.cyan("  ── Plan Checklist ──")));
            emitLine(renderer.renderTodoList(todos));
            emitLine("");
        }

        // Check if plan was approved via exit_plan_mode tool
        if (exitPlanModeTool.isPlanApproved()) {
            emitLine(renderer.bold(renderer.yellow("  Plan ready for approval.")));
            emitLine(renderer.dim("  The agent will now proceed with execution."));
            emitLine("");

            // Phase 2: Execution pass with coder agent
            emitLine(renderer.bold(renderer.green("  ╭─ Execution Mode ────────────────────────────────────╮")));
            emitLine(renderer.green("  │") + renderer.dim("  Executing plan with full tool access...             ") + renderer.green("│"));
            emitLine(renderer.bold(renderer.green("  ╰───────────────────────────────────────────────────────╯")));
            emitLine("");

            String executionPrompt = "Execute the plan you just created. "
                    + "Update each task status as you complete it using todowrite. "
                    + "Here was the plan:\n\n" + planResponse;
            // exit_plan_mode is a one-shot planning signal. Carrying its approved
            // state into execution would make the execution loop stop at its first
            // queue/tool boundary and could discard newly claimed input.
            exitPlanModeTool.reset();
            String executionResponse = chatInternal(
                    executionPrompt, executionPrompt,
                    sessionId, agent, serverAgent, ragEnabled);

            return planResponse + "\n\n--- Execution ---\n\n" + executionResponse;
        }

        return planResponse;
    }

    private String chatInternal(String message, String originalUserPrompt,
                                String sessionId, AgentConfig agent,
                                String serverAgent, boolean ragEnabled) {
        // Compaction and model routing read the agent this turn runs as.
        turnAgentConfig = agent;
        turnFailoverModel = null;
        configureConversationSession(sessionId);
        long turnStartMs = System.currentTimeMillis();
        java.util.function.Predicate<ProviderChatFailure> providerFailover = providerFailoverFactory == null
                ? failure -> false : providerFailoverFactory.get();

        // Capture the user's judge posture (guidance + one-shot override) once per turn.
        // beginTurn() also consumes the one-shot override, so a single /judge override
        // decision covers every model iteration and tool call within this turn.
        ai.kompile.cli.main.chat.enforcer.JudgeControl control = judgeControl;
        if (control == null || !control.getSessionId().equals(sessionId)) {
            control = ai.kompile.cli.main.chat.enforcer.JudgeControl.load(sessionId);
            judgeControl = control;
        }
        if (control != null) {
            activeJudgeSnapshot = control.beginTurn();
        } else {
            activeJudgeSnapshot = ai.kompile.cli.main.chat.enforcer.JudgeControl.TurnSnapshot.NONE;
        }

        // Direction judge turn lifecycle: reset per-turn counters and reuse the user's
        // durable judge guidance in every direction prompt.
        ai.kompile.cli.main.chat.enforcer.DirectionJudge direction = directionJudge;
        if (activeJudgeSnapshot.enabled() && direction != null) {
            direction.beginTurn();
            direction.setGuidanceSupplier(() -> activeJudgeSnapshot.hasGuidance()
                    ? activeJudgeSnapshot.guidance() : null);
        }

        // Deflection monitor turn lifecycle: reset per-turn correction counters.
        ai.kompile.cli.main.chat.enforcer.deflection.DeflectionMonitor deflection = deflectionMonitor;
        if (deflection != null) {
            deflection.beginTurn();
        }

        // Initialize tool result store for this session
        this.toolResultStore = new ToolResultStore(sessionId);

        AtomicBoolean turnToolAbort = new AtomicBoolean(isCancelled());
        activeToolAbortSignal.set(turnToolAbort);
        ToolContext toolContext = new ToolContext(
                sessionId, agent, permissionService, workingDirectory, toolRegistry);
        toolContext.bindJudgeControl(control, false);
        toolContext.bindCoordinator(coordinationManager);
        toolContext.linkAbortSignal(turnToolAbort);
        toolContext.linkSelfBackgroundRequest(selfBackgroundRequest);
        toolContext.setOutputConsumer(sessionContext.wrapConsumer(this::emitLine));
        // The lead's tools run as its workflow participant. Bound per turn because
        // /workflow model swaps the team between turns.
        WorkflowSessionContext workflowTeam = WorkflowSessionContext.current();
        toolContext.bindWorkflow(workflowTeam == null ? null : workflowTeam.enforcement());

        boolean progressiveToolLoading = usesProgressiveToolLoading();
        if (progressiveToolLoading) {
            toolRegistry.prepareProgressiveTools(agent);
        }

        // Compose a stable prefix: agent/project/workflow first, session result path last.
        String systemPrompt = buildSystemPrompt(agent);
        ArrayNode initialToolDefs = toolDefinitions(agent, progressiveToolLoading);

        lastPartialTurnResponse = null;
        TurnHost host = new TurnHost(message, originalUserPrompt, sessionId, agent,
                serverAgent, ragEnabled, providerFailover, direction, toolContext,
                turnToolAbort, progressiveToolLoading, systemPrompt, initialToolDefs);
        try {
            IterationDriver.run(host, host);
        } catch (RuntimeException failure) {
            if (!host.fullResponse.isEmpty()) {
                lastPartialTurnResponse = host.fullResponse.toString();
            }
            if (host.result != null && host.result.agyNativeSession != null) {
                recordAgyNativeSession(sessionId, host.result);
            }
            throw failure;
        }

        // Evaluate turn with performance harness if configured
        String output = host.fullResponse.toString();
        if (activeJudgeSnapshot.enabled() && performanceHarness != null && !output.isBlank()
                && !isCancelled() && !host.providerCancelledTurn) {
            try {
                long turnLatency = System.currentTimeMillis() - turnStartMs;
                ChatSessionMetrics.ToolTally turnTools = sessionMetrics != null
                        ? sessionMetrics.toolTally().since(host.toolsBeforeTurn)
                        : new ChatSessionMetrics.ToolTally(0, 0, Map.of());
                performanceHarness.evaluateTurnAsync(performanceHarness.turnMetrics()
                        .sessionId(sessionId)
                        .agentName(agent.getName())
                        .model(activeModelOverride() != null
                                ? activeModelOverride() : directLlmClient.getConfiguredModel())
                        .latencyMs(turnLatency)
                        .agentOutput(output)
                        .taskPrompt(judgedRequest(message, originalUserPrompt))
                        .agenticSteps(Math.max(host.iteration, host.turnSteps))
                        .toolCallsTotal(turnTools.calls())
                        .toolCallErrors(turnTools.errors())
                        .toolCallBreakdown(turnTools.byTool())
                        .build());
            } catch (Exception e) {
                // Harness evaluation is best-effort — never fail the turn
            }
        }
        return output;
    }

    private enum TurnTransition { PROCEED, CONTINUE, STOP, RETRY }

    /** Only per-turn/per-attempt/per-batch data; live host controls stay on the owner. */
    private static class TurnState {
        final StringBuilder fullResponse = new StringBuilder();
        int fullResponseLengthBeforeIteration;
        int iteration;
        int inlineEnforcerCorrections;
        // Model requests this turn made: one per iteration, or as many as the provider
        // reports for the agent loop it runs (Claude Code, OpenCode).
        int turnSteps;
        // Always-on, content-based guard; independent of optional judge settings.
        // New results break cycles, so long productive work has no step cutoff.
        final LoopDetector loopDetector = new LoopDetector();
        ChatSessionMetrics.ToolTally toolsBeforeTurn;
        String currentMessage;
        // Only an accepted user input can replace the objective under review;
        // internal continuations, corrections and redirects must not replace it.
        String promptUnderReview;
        List<ToolCallResult> pendingToolResults = null;
        QueuedInput pendingQueuedInput = null;
        boolean directionHaltedTurn = false;
        boolean directionLoopCompleted = false;
        boolean providerCancelledTurn = false;
        boolean directHistoryHasUnsubmittedToolCalls = false;
        ArrayNode toolDefs;
        ConversationLedger.Snapshot ledgerBeforeRequest;
        String outboundMessage;
        StreamResult result;
        boolean retryProjectionInstalled;
        List<AttachmentInput> requestAttachments;
        List<ToolCallResult> toolResults;
        String queuedMessage;
        boolean awaitingProductApproval;
    }

    /** Per-call data whose lifetime includes the driver's observation finally block. */
    private static final class ToolAttempt {
        final ToolCallRequest call;
        final int resultsBeforeCall;
        String normalizedToolName;
        String rawToolInput;
        String rewriteNotice;
        boolean loopObserved;

        ToolAttempt(ToolCallRequest call, int resultsBeforeCall) {
            this.call = call;
            this.resultsBeforeCall = resultsBeforeCall;
        }
    }

    /**
     * The one production iteration algorithm. Host operations never start an iteration
     * or execute a tool batch themselves. Existing host result types remain intentional
     * dependencies of this in-place extraction, not a host-free execution API.
     */
    private static final class IterationDriver {
        static void run(TurnState state, TurnHost host) {
            try {
                host.prepareTurn();
                while (true) {
                    if (host.prepareIteration() == TurnTransition.STOP) break;
                    host.requestAttempt();
                    if (host.shouldRecoverAttempt()
                            && host.recoverAttempt() == TurnTransition.RETRY) {
                        host.retryRecoveredAttempt();
                    }
                    while (host.shouldFailoverAttempt()) host.retryFailoverAttempt();
                    state.turnSteps += Math.max(1, state.result.providerSteps);
                    if (host.acceptProviderOutcome() == TurnTransition.STOP) break;
                    TurnTransition review = host.reviewEnforcer();
                    if (review == TurnTransition.STOP) break;
                    if (review == TurnTransition.CONTINUE) continue;
                    review = host.reviewDeflection();
                    if (review == TurnTransition.STOP) break;
                    if (review == TurnTransition.CONTINUE) continue;
                    review = host.reviewDirection();
                    if (review == TurnTransition.STOP) break;
                    if (review == TurnTransition.CONTINUE) continue;
                    if (state.result.toolCalls.isEmpty()) {
                        if (host.resolveCompileGate() == TurnTransition.CONTINUE) continue;
                        TurnTransition finalDecision = host.resolveWorkflowFinal();
                        if (finalDecision == TurnTransition.STOP) break;
                        if (finalDecision == TurnTransition.CONTINUE) continue;
                        if (host.resolveFailedEditMandate() == TurnTransition.CONTINUE) continue;
                        if (host.resolveCompletionClaimGate() == TurnTransition.CONTINUE) continue;
                        if (host.resolveMemoryMandate() == TurnTransition.CONTINUE) continue;
                        if (host.resolveTextOnlyCompletion() == TurnTransition.CONTINUE) continue;
                        break;
                    }
                    host.beginToolBatch();
                    // Register the complete request before admitting the first call.
                    for (ToolCallRequest call : state.result.toolCalls) host.registerToolCall(call);
                    host.prepareToolBatch();
                    for (int index = 0; index < state.result.toolCalls.size(); index++) {
                        ToolCallRequest call = state.result.toolCalls.get(index);
                        if (host.skipTerminatedTool(call)) continue;
                        ToolAttempt attempt = new ToolAttempt(call, state.toolResults.size());
                        try {
                            if (host.rejectWhileAwaitingApproval(call)) continue;
                            if (host.cancelBeforeTool(index)) break;
                            if (host.steerBeforeTool(index)) break;
                            TurnTransition admission = host.reviewTool(attempt);
                            if (admission == TurnTransition.STOP) break;
                            if (admission == TurnTransition.CONTINUE) continue;
                            if (host.admitTool(attempt) == TurnTransition.CONTINUE) continue;
                            if (host.executeTool(attempt) == TurnTransition.STOP) break;
                        } finally {
                            host.observeTool(attempt);
                        }
                    }
                    if (host.resolveBatchLoopStop() == TurnTransition.STOP) break;
                    if (host.resolveApprovalWait() == TurnTransition.STOP) break;
                    // Neither exit path above may consume a queued successor.
                    if (host.isPlanApproved()) break;
                    host.claimAfterBatch();
                    host.continueAfterBatch();
                }
                state.directionLoopCompleted = true;
            } finally {
                host.finishTurn();
            }
        }
    }

    /**
     * Stateful host adapter. Inheriting the explicit data carrier keeps the moved policy
     * bodies readable without copying mutable turn data into callback-local snapshots.
     * The static driver sees the same carrier; cancellation, queue and tool controls are
     * still read dynamically from AgenticChatLoop.
     */
    private final class TurnHost extends TurnState {
        private final String message;
        private final String originalUserPrompt;
        private final String sessionId;
        private final AgentConfig agent;
        private final String serverAgent;
        private final boolean ragEnabled;
        private final java.util.function.Predicate<ProviderChatFailure> providerFailover;
        private final ai.kompile.cli.main.chat.enforcer.DirectionJudge direction;
        private final ToolContext toolContext;
        private final AtomicBoolean turnToolAbort;
        private final boolean progressiveToolLoading;
        private final String systemPrompt;
        private final ArrayNode initialToolDefs;

        TurnHost(String message, String originalUserPrompt, String sessionId, AgentConfig agent,
                 String serverAgent, boolean ragEnabled,
                 java.util.function.Predicate<ProviderChatFailure> providerFailover,
                 ai.kompile.cli.main.chat.enforcer.DirectionJudge direction,
                 ToolContext toolContext, AtomicBoolean turnToolAbort,
                 boolean progressiveToolLoading, String systemPrompt, ArrayNode initialToolDefs) {
            this.message = message;
            this.originalUserPrompt = originalUserPrompt;
            this.sessionId = sessionId;
            this.agent = agent;
            this.serverAgent = serverAgent;
            this.ragEnabled = ragEnabled;
            this.providerFailover = providerFailover;
            this.direction = direction;
            this.toolContext = toolContext;
            this.turnToolAbort = turnToolAbort;
            this.progressiveToolLoading = progressiveToolLoading;
            this.systemPrompt = systemPrompt;
            this.initialToolDefs = initialToolDefs;
            currentMessage = message;
            promptUnderReview = originalUserPrompt;
            inlineEnforcerCorrections = inheritedEnforcerCorrectionCount(originalUserPrompt);
            toolsBeforeTurn = sessionMetrics != null ? sessionMetrics.toolTally() : null;
        }

        void prepareTurn() {
        // Refresh the compaction budget from the active model's real context window,
        // then auto-compact BEFORE this turn if the prior conversation is already near it.
        refreshCompactionBudget(agent);
        maybeAutoCompactBeforeTurn(
                message, systemPrompt, initialToolDefs, activeModelOverride());
        validateInputFitsContext(message, systemPrompt);
        resumeClaudeNativeSessionIfCurrent();
        resumeAgyNativeSessionIfCurrent(sessionId);

        // Track conversation for compaction. The turn's attachments are recorded with it
        // so a resumed or re-projected conversation resends them.
        conversationLedger.append(CompactionService.ConversationEntry.user(
                message, ledgerAttachments(isDirectMode() ? pendingAttachments : null)));

        }

        TurnTransition prepareIteration() {
            // The turn goes on without its memory call yet: text from before it stays unseen.
            responseHold.discard();
            if (directLlmClient != null) directLlmClient.setMemoryToolGate(holdingResponse());
            // Check cancellation and external crawl controls before each iteration.
            if (isCancelled()) {
                String label = stopLabel;
                emitLine("\n" + renderer.yellow("  ⊘ " + label));
                fullResponse.append("\n[").append(label).append("]");
                return TurnTransition.STOP;
            }
            if (directHistoryHasUnsubmittedToolCalls
                    && (pendingToolResults == null || pendingToolResults.isEmpty())
                    && directLlmClient != null) {
                // A supervision redirect/correction replaced the message before the
                // provider's tool calls ran. Rebuild so the new prompt is sent exactly
                // once and the superseded calls close with synthetic results.
                rebuildDirectHistoryForRetry(
                        currentMessage, pendingToolResults, activeModelOverride());
                directHistoryHasUnsubmittedToolCalls = false;
            }

            int nextStep = iteration + 1;
            if (runController != null && !runController.beforeStep(nextStep)) {
                fullResponse.append("\n[Agent run is " + runController.state().name().toLowerCase() + "]");
                return TurnTransition.STOP;
            }
            iteration = nextStep;
            setForegroundActivity("Thinking");

            // Rebuild after every iteration. activate_tools mutates the active capability
            // set, so its selected group must be visible to the very next model call.
            toolDefs = iteration == 1
                    ? initialToolDefs
                    : toolDefinitions(agent, progressiveToolLoading);
            long rawToolTokens = toolDefs == null || toolDefs.isEmpty()
                    ? 0L : compactionService.estimateTextTokens(toolDefs.toString());
            boolean toolsCompacted = false;
            if (isLocalProviderRoute() && toolDefs != null && !toolDefs.isEmpty()) {
                ArrayNode adapted = adaptToolDefinitionsForLocalWindow(toolDefs, systemPrompt);
                toolsCompacted = adapted != toolDefs;
                toolDefs = adapted;
            }
            if (iteration == 1 && isDirectMode()) {
                long effectiveToolTokens = toolsCompacted
                        ? compactionService.estimateTextTokens(toolDefs.toString())
                        : rawToolTokens;
                int toolCount = toolDefs == null ? 0 : toolDefs.size();
                emitPromptContextNotice(rawToolTokens, effectiveToolTokens, toolCount, toolsCompacted, currentMessage);
            }
            if (pendingQueuedInput != null) {
                if (!pendingQueuedInput.accept()) {
                    pendingQueuedInput.restore();
                    pendingQueuedInput = null;
                    return TurnTransition.STOP;
                }
                promptUnderReview = extractOriginalUserPrompt(pendingQueuedInput.content());
                loopDetector.reset();
                conversationLedger.append(
                        CompactionService.ConversationEntry.user(currentMessage));
                pendingQueuedInput = null;
            }
            String loopWarning = loopDetector.drainWarning();
            if (loopWarning != null) {
                emitLine(renderer.yellow(loopWarning));
                conversationLedger.append(CompactionService.ConversationEntry.user(loopWarning));
                currentMessage = currentMessage == null ? loopWarning
                        : currentMessage + "\n\n" + loopWarning;
            }
            ledgerBeforeRequest = conversationLedger.snapshot();
            // A turn Claude Code started by itself is shown, not sent, so reminders
            // stay for the user's next message.
            outboundMessage = reminderManager == null
                    || DirectLlmClient.isProviderFollowUp(currentMessage)
                    || ai.kompile.cli.main.chat.workflow.TodoAutopilot.isHarnessReminder(currentMessage)
                    ? currentMessage : reminderManager.decorateUserTurn(currentMessage);
            String reminderContent = ReminderManager.reminderBlockContent(outboundMessage);
            if (reminderContent != null) {
                emitLine(renderer.renderReminderSection(reminderContent));
            }
            if (ai.kompile.cli.main.chat.workflow.TodoAutopilot.isHarnessReminder(currentMessage)) {
                ChatDisplayBlock notification = renderer.renderAgentNotificationBlock(currentMessage);
                if (!publishForegroundBlock(notification)) emitLine(notification.classic());
            }

            return TurnTransition.PROCEED;
        }

        void requestAttempt() {
            retryProjectionInstalled = false;
            requestAttachments = null;
            if (isDirectMode()) {
                requestAttachments = pendingAttachments;
                pendingAttachments = null;
                result = streamDirectTurn(
                        outboundMessage, systemPrompt, toolDefs, pendingToolResults,
                        activeModelOverride(), requestAttachments, loopDetector);
            } else {
                result = streamServerTurn(
                        outboundMessage, sessionId, serverAgent, ragEnabled,
                        systemPrompt, toolDefs, pendingToolResults);
            }
        }

        boolean shouldRecoverAttempt() {
            return isDirectMode() && result.contextOverflow && result.contextOverflowRetrySafe
                    && !isCancelled();
        }

        TurnTransition recoverAttempt() {
                    emitLine(renderer.yellow(
                            "  ↻ Provider context limit reached; compacting and retrying"));
                    CompactionProgressIndicator recoveryProgress =
                            CompactionProgressIndicator.start(
                                    "compact:recovery:" + System.nanoTime(), renderer,
                                    conversationLedger.snapshot().activeEntries().size(),
                                    compactionService.estimateTokens(
                                            conversationLedger.snapshot().activeEntries()),
                                    AgenticChatLoop.this::emitLine,
                                    AgenticChatLoop.this::setForegroundActivity);
            recoveryProgress.phase("Recovering from the context-window rejection");
            // The rejection taught us the window this endpoint really enforces;
            // size the recovery compaction against that, not the catalog's.
            refreshCompactionBudget(agent);
            ForceCompactResult recovery;
                    try {
                        recovery = compactForContextOverflow(
                                currentMessage, pendingToolResults, activeModelOverride());
                    } catch (RuntimeException recoveryFailure) {
                        // The recovery path can throw through; still close the block.
                        recoveryProgress.failed(AgenticChatLoop.describeThrowable(recoveryFailure));
                        throw recoveryFailure;
                    }
                    boolean retry = recovery.isSuccess();
                    if (retry) {
                        recoveryProgress.complete(recovery.getTokensBefore(),
                                recovery.getTokensAfter(), recovery.getPreservedTurns());
                    } else {
                        // Failed/NOOP recovery: publish the reason. Other routes continue
                        // the turn normally (no retry).
                        recoveryProgress.abandonIfActive(recovery.getMessage());
                        String enforcedHint = enforcedWindowHint();
                        if (enforcedHint != null) {
                            emitLine(renderer.yellow("  " + enforcedHint));
                        }
                        // A Claude Code session that held the conversation also holds tool
                        // output Kompile's history never saw, so a new session restored from
                        // that history is smaller even when the history cannot be compacted.
                        // A rejected session that was itself just restored would receive
                        // the same request again.
                        if (!isCancelled() && claudeCodeRoute(activeModelOverride())
                                && directLlmClient.claudeSessionHoldsConversation()) {
                            emitLine(renderer.dim("Retrying in a new Claude Code session "
                                    + "restored from Kompile's history, without the old "
                                    + "session's tool output."));
                            rebuildDirectHistoryForRetry(
                                    currentMessage, pendingToolResults, activeModelOverride());
                            retry = true;
                        }
                    }
                    return retry ? TurnTransition.RETRY : TurnTransition.PROCEED;
        }

        /**
         * What the endpoint really enforces, once a rejection has taught us: the
         * catalog window is wrong for routes like Z.AI's coding endpoint, and an
         * opaque 400 that names no field is undiagnosable without the two numbers.
         * Null until a size-justified rejection has been seen.
         */
        private String enforcedWindowHint() {
            if (directLlmClient == null) return null;
            long learned = directLlmClient.learnedContextWindowTokens();
            if (learned <= 0) return null;
            return directLlmClient.getConfiguredModel() + " rejected ~"
                    + directLlmClient.lastRequestEstimateTokens()
                    + " estimated input tokens and has already refused ~" + learned
                    + " on this endpoint. /compact harder or switch model; wire dump:"
                    + " ~/.kompile/logs/llm-failures/";
        }

        void retryRecoveredAttempt() {
            ledgerBeforeRequest = conversationLedger.snapshot();
            retryProjectionInstalled = true;
            try {
                result = streamDirectTurn(
                        outboundMessage, systemPrompt, toolDefs, pendingToolResults,
                        activeModelOverride(), requestAttachments, loopDetector);
            } catch (RuntimeException retryFailure) {
                rebuildDirectHistoryForProviderSwitch();
                throw retryFailure;
            }
        }

        boolean shouldFailoverAttempt() {
            // Retry only the rejected request, inside this turn. The ledger already
            // contains completed tool results; never redispatch the original task.
            return isDirectMode() && result.failed && result.replaySafe && !isCancelled()
                    && !result.cancelled && !loopDetector.isTerminated()
                    && providerFailover.test(new ProviderChatFailure(
                            result.providerFailureMessage == null ? result.text : result.providerFailureMessage,
                            result.failureKind, result.failureStatusCode, true));
        }

        void retryFailoverAttempt() {
                turnFailoverModel = directLlmClient.getConfiguredModel();
                refreshCompactionBudget(agent);
                rebuildDirectHistoryForRetry(currentMessage, pendingToolResults, activeModelOverride(), true);
                ledgerBeforeRequest = conversationLedger.snapshot();
                retryProjectionInstalled = true;
                result = streamDirectTurn(outboundMessage, systemPrompt, toolDefs, pendingToolResults,
                        activeModelOverride(), requestAttachments, loopDetector);
            }

        TurnTransition acceptProviderOutcome() {
            // Acceptance, not successful completion, determines whether Claude owns
            // this turn. Persist it before the cancellation/failure exits; otherwise
            // a restart discards the native context and seeds a replacement session.
            // An unread/rejected turn has no receipt, so the strict version guard
            // still prevents resuming a session that missed a ledger turn.
            if (result.claudeNativeSession != null
                    && (isCancelled() || result.cancelled || result.failed || loopDetector.isTerminated())) {
                if (!result.text.isEmpty()) {
                    conversationLedger.append(CompactionService.ConversationEntry.assistant(result.text));
                }
                recordClaudeNativeSession(result);
            }
            if (result.agyNativeSession != null
                    && (isCancelled() || result.cancelled || result.failed || loopDetector.isTerminated())) {
                recordAgyNativeSession(sessionId, result);
            }

            // Preserve provider/caller cancellation too, but let a loop-guard
            // stop retain its specific diagnosis rather than a user-stop label.
            if (isCancelled() || (result.cancelled && !loopDetector.isTerminated())) {
                providerCancelledTurn = result.cancelled;
                if (!result.text.isEmpty()) {
                    fullResponse.append(result.text);
                    if (result.claudeNativeSession == null) {
                        conversationLedger.append(CompactionService.ConversationEntry.assistant(result.text));
                    }
                }
                String label = stopLabel;
                emitLine("\n" + renderer.yellow("  ⊘ " + label));
                fullResponse.append("\n[").append(label).append("]");
                return TurnTransition.STOP;
            }

            if (loopDetector.isTerminated()) {
                fullResponse.append(result.text);
                if (result.claudeNativeSession == null && !result.text.isEmpty()) {
                    conversationLedger.append(CompactionService.ConversationEntry.assistant(result.text));
                }
                reportLoopStop(loopDetector, fullResponse);
                return TurnTransition.STOP;
            }

            if (result.failed) {
                if (retryProjectionInstalled && directLlmClient != null) {
                    rebuildDirectHistoryForProviderSwitch();
                    directHistoryHasUnsubmittedToolCalls = false;
                }
                String failure = result.providerFailureMessage;
                if (failure == null || failure.isBlank()) failure = result.text;
                if (result.contextOverflow) {
                    // The provider's own words are useless here (Z.AI answers an
                    // oversized request with a bare "Invalid API parameter"), so
                    // say what it cost and where the wire bytes are.
                    String enforcedHint = enforcedWindowHint();
                    if (enforcedHint != null) emitLine(renderer.yellow("  " + enforcedHint));
                }
                throw new ProviderChatFailure(failure == null || failure.isBlank()
                        ? "Standard Chat provider request failed" : failure,
                        result.failureKind, result.failureStatusCode, result.replaySafe);
            }
            if (isDirectMode()) {
                if (pendingToolResults != null && !pendingToolResults.isEmpty()) {
                    directHistoryHasUnsubmittedToolCalls = false;
                }
                if (!result.toolCalls.isEmpty()) {
                    directHistoryHasUnsubmittedToolCalls = true;
                }
            }

            boolean rebuildAfterRejectedNativeCheckpoint = false;
            if ((result.nativeCompactionSummary != null
                    && !result.nativeCompactionSummary.isBlank())
                    || result.nativeCompactionPayload != null) {
                int tokensBefore = compactionService.estimateTokens(
                        ledgerBeforeRequest.activeEntries());
                String portableSummary = result.nativeCompactionSummary;
                if (portableSummary == null || portableSummary.isBlank()) {
                    portableSummary = compactionService.renderDigest(
                            ledgerBeforeRequest.activeEntries());
                }
                int tokensAfter = compactionService.estimateTextTokens(
                        ConversationLedger.SUMMARY_MARKER + portableSummary);
                long coveredThrough = ledgerBeforeRequest.coveredThroughForPrefix(
                        ledgerBeforeRequest.activeEntries().size());
                String model = activeModelOverride() != null
                        ? activeModelOverride() : directLlmClient.getConfiguredModel();
                // The portable digest is a replay fallback, not a token count of
                // encrypted native context. Keep the version/persistence guard,
                // but never undo provider compaction because that fallback grows.
                boolean committed = (result.nativeCompactionPayload != null || tokensAfter < tokensBefore)
                        && (result.nativeCompactionPayload == null
                        ? conversationLedger.commitCompaction(
                                ledgerBeforeRequest.version(), coveredThrough, portableSummary,
                                "native-" + result.nativeCompactionStrategy,
                                directLlmClient.getConfiguredProvider(), model,
                                tokensBefore, tokensAfter)
                        : conversationLedger.commitNativeCompaction(
                                ledgerBeforeRequest.version(), coveredThrough, portableSummary,
                                "native-" + result.nativeCompactionStrategy,
                                directLlmClient.getConfiguredProvider(), model,
                                tokensBefore, tokensAfter, result.nativeCompactionPayload));
                if (committed) {
                    // Usage belongs to the request before its native compaction checkpoint.
                    // Do not carry that high-water mark into the newly shortened history.
                    resetReportedContextUsage();
                    emitLine(renderer.renderCompactionNotice(tokensBefore, tokensAfter));
                    if (sessionMetrics != null) {
                        sessionMetrics.recordCompaction(tokensBefore, tokensAfter);
                    }
                } else {
                    rebuildAfterRejectedNativeCheckpoint = true;
                }
            }

            // Accumulate text output
            fullResponseLengthBeforeIteration = fullResponse.length();
            if (!result.text.isEmpty()) {
                fullResponse.append(result.text);
                conversationLedger.append(
                        CompactionService.ConversationEntry.assistant(result.text));
            }
            if (result.hasMoreOutput && result.toolCalls.isEmpty()) {
                lastTurnHasMoreOutput = true;
                emitLine("\n" + renderer.yellow(
                        "  ⋯ Output reached the model's per-turn limit; send 'continue' to keep generating."));
            }
            if (result.claudeNativeSession != null) {
                // The Claude Code session now holds everything the ledger does.
                recordClaudeNativeSession(result);
            }
            if (result.agyNativeSession != null) {
                recordAgyNativeSession(sessionId, result);
            }
            if (rebuildAfterRejectedNativeCheckpoint && directLlmClient != null) {
                rebuildDirectHistoryForProviderSwitch();
            }

            if (result.toolCalls.isEmpty()
                    && loopDetector.afterAssistantText(result.text).shouldStopTurn()) {
                reportLoopStop(loopDetector, fullResponse);
                return TurnTransition.STOP;
            }

            return TurnTransition.PROCEED;
        }

        TurnTransition reviewEnforcer() {
            // ── Inline enforcer check ─────────────────────────────────────
            if (activeJudgeSnapshot.enabled()
                    && inlineEnforcerEnabled && inlineEnforcer != null && !result.text.isEmpty()) {
                // User guidance rides with the prompt so the judge sees it verbatim.
                String guidance = activeJudgeSnapshot.hasGuidance()
                        ? promptUnderReview + "\n\n[USER GUIDANCE TO THE JUDGE]\n"
                          + activeJudgeSnapshot.guidance()
                        : promptUnderReview;
                emitInlineEnforcerActivity("[turn review] assistant output · "
                        + result.text.length() + " chars");
                EnforcerDecision decision = null;
                try {
                    if (inlineEnforcer instanceof EnforcerJudge judge) {
                        decision = judge.evaluate(guidance, result.text, inlineEnforcerPolicy,
                                inlineEnforcerCorrections + 1, pendingToolContext(result.toolCalls));
                    } else if (inlineEnforcer instanceof EnforcerJudge.CapturedEvaluator captured) {
                        decision = captured.evaluate(guidance, result.text, inlineEnforcerPolicy,
                                inlineEnforcerCorrections + 1, pendingToolContext(result.toolCalls));
                    } else {
                        decision = inlineEnforcer.evaluate(
                                guidance, result.text, inlineEnforcerPolicy,
                                inlineEnforcerCorrections + 1);
                    }
                } catch (Exception failure) {
                    String feedback = "Enforcer evaluation failed: " + failure.getMessage();
                    emitInlineEnforcerActivity("[turn decision] FAIL-OPEN · " + feedback);
                    emitLine("\n" + renderer.yellow("[judge] " + feedback
                            + " — failing open"));
                    decision = EnforcerDecision.pass(feedback);
                }
                if (decision != null) {
                    emitInlineEnforcerActivity("[turn decision] "
                            + (decision.isCompliant() ? "ALLOW" : decision.isStop() ? "STOP" : "CORRECT")
                            + (activeJudgeSnapshot.reportOnly() ? " (overridden: report-only)" : "")
                            + " · " + decision.getReasoning());
                    if (activeJudgeSnapshot.reportOnly()) {
                        if (!decision.isCompliant()) {
                            emitLine(renderer.yellow("[judge] (overridden) would flag: "
                                    + String.join("; ", decision.getViolations())));
                            if (judgeControl != null) {
                                judgeControl.recordReportOnlyOverride(decision);
                            }
                        }
                    } else if (!decision.isCompliant()) {
                        String violations = String.join("; ", decision.getViolations());
                        emitLine("\n" + (decision.isStop()
                                ? renderer.red("[judge] BLOCKED: " + violations)
                                : renderer.yellow("[judge] violation: " + violations)));
                        if (inlineEnforcerCorrections < inlineEnforcerMaxCorrections) {
                            inlineEnforcerCorrections++;
                            emitLine(renderer.yellow("[judge] sending correction (attempt "
                                    + inlineEnforcerCorrections + "/"
                                    + inlineEnforcerMaxCorrections + ")"));
                            String correction = enforcerFeedback(decision);
                            String userFeedback = enforcerFeedbackForUser(
                                    correction, inlineEnforcerCorrections,
                                    inlineEnforcerMaxCorrections, promptUnderReview);
                            if (submitSupervisorFeedback("enforcer", userFeedback, true)) {
                                fullResponse.append(
                                        "\n[Interrupted by judge; correction queued as user feedback]");
                                return TurnTransition.STOP;
                            }
                            // Headless/embedded callers have no main REPL owner. Preserve
                            // their bounded in-loop correction behavior as a fallback.
                            currentMessage = correction;
                            pendingToolResults = null;
                            conversationLedger.append(
                                    CompactionService.ConversationEntry.user(currentMessage));
                            return TurnTransition.CONTINUE;
                        }
                        emitLine(renderer.red("[judge] max corrections exceeded; response blocked"));
                        fullResponse.append("\n[Blocked by judge policy]");
                        return TurnTransition.STOP;
                    }
                }
            }

            return TurnTransition.PROCEED;
        }

        TurnTransition reviewDeflection() {
            // ── Deflection check (ownership mandate) ────────────────────────
            // Deterministic, opt-in, and independent of the judge lane. Runs on every
            // model iteration like the direction check: a deflecting FINAL answer is
            // exactly the lazy-model pattern this lane exists to catch. In-place
            // correction keeps the agent's context; after the budget, the turn ends
            // through the supervisor feedback lane. Report-only mode never corrects.
            {
                ai.kompile.cli.main.chat.enforcer.deflection.DeflectionMonitor deflectionMon =
                        deflectionMonitor;
                if (deflectionMon != null && !result.text.isEmpty()) {
                    String trace = executedDeflectionReceipts.toString();
                    var outcome = deflectionMon.check(promptUnderReview, result.text, trace);
                    if (outcome.shouldCorrect()) {
                        emitLine("\n" + renderer.yellow("[deflection] "
                                + outcome.decision().getReasoning()));
                        if (deflectionMon.getCorrectionsThisTurn() <= deflectionMaxCorrections) {
                            emitLine(renderer.yellow("[deflection] sending ownership mandate (correction "
                                    + deflectionMon.getCorrectionsThisTurn() + "/"
                                    + deflectionMaxCorrections + ")"));
                            String correction = outcome.correctionPrompt();
                            String userFeedback = enforcerFeedbackForUser(
                                    correction, deflectionMon.getCorrectionsThisTurn(),
                                    deflectionMaxCorrections, promptUnderReview);
                            if (submitSupervisorFeedback("deflection", userFeedback, true)) {
                                fullResponse.append(
                                        "\n[Interrupted by deflection enforcer; correction queued as user feedback]");
                                return TurnTransition.STOP;
                            }
                            // Headless/embedded callers: bounded in-loop correction.
                            currentMessage = correction;
                            pendingToolResults = null;
                            conversationLedger.append(
                                    CompactionService.ConversationEntry.user(currentMessage));
                            return TurnTransition.CONTINUE;
                        }
                        emitLine(renderer.red("[deflection] max corrections exceeded; response blocked"));
                        fullResponse.append("\n[Blocked by deflection policy]");
                        return TurnTransition.STOP;
                    } else if (outcome.shouldStop()) {
                        emitLine("\n" + renderer.red("[deflection] BLOCKED: "
                                + outcome.decision().getReasoning()));
                        fullResponse.append("\n[Blocked by deflection policy: "
                                + outcome.decision().getReasoning() + "]");
                        submitSupervisorFeedback("deflection",
                                "[deflection] turn blocked: "
                                        + outcome.decision().getReasoning(), true);
                        return TurnTransition.STOP;
                    } else if (outcome.shouldLog()) {
                        emitInlineEnforcerActivity("[deflection] "
                                + (outcome.reportOnlyOverride() ? "(report-only) " : "")
                                + outcome.verdict().action() + " · "
                                + outcome.decision().getReasoning());
                    }
                }
            }

            return TurnTransition.PROCEED;
        }

        TurnTransition reviewDirection() {
            // ── Direction check (goal-drift supervision) ────────────────────
            // Runs on EVERY model iteration, including the final text-only one: a
            // drifting final answer is exactly the long-conversation derailment this
            // judge exists to catch. In-place redirect: the agent keeps its context
            // and receives a corrective instruction as the next message (tool calls
            // in flight are superseded, never executed). Halt: the turn ends with a
            // supervisor feedback hand-off, never a silent stop.
            if (activeJudgeSnapshot.enabled() && direction != null && direction.isEnabled()) {
                DirectionJudgement judgement = checkDirection(
                        direction, originalUserPrompt, iteration, fullResponse, currentMessage,
                        result.toolCalls.isEmpty());
                if (judgement.redirected()) {
                    currentMessage = judgement.redirectPrompt();
                    pendingToolResults = null;
                    conversationLedger.append(
                            CompactionService.ConversationEntry.user(currentMessage));
                    return TurnTransition.CONTINUE;
                }
                if (judgement.halted()) {
                    directionHaltedTurn = true;
                    fullResponse.append("\n[Direction judge halted the turn: ")
                            .append(judgement.reason()).append("]");
                    submitSupervisorFeedback("direction-judge",
                            directionFeedback(judgement.reason(), judgement.redirectPrompt()),
                            true);
                    return TurnTransition.STOP;
                }
            }

            return TurnTransition.PROCEED;
        }

        TurnTransition resolveCompileGate() {
                // Compile-error auto-fix gate: the turn does not quietly end with a
                // red build. With no other agent editing, the automated directive is
                // fed back as the next message so this same turn repairs the code;
                // with agents holding locks the directive goes to the supervisor lane.
                String compileDirective = compileErrorGate(fullResponse);
                if (compileDirective != null) {
                    currentMessage = compileDirective;
                    pendingToolResults = null;
                    conversationLedger.append(
                            CompactionService.ConversationEntry.user(currentMessage));
                    return TurnTransition.CONTINUE;
                }
                return TurnTransition.PROCEED;
        }

        TurnTransition resolveWorkflowFinal() {
                WorkflowController.FinalDecision workflowFinal =
                        workflowController.beforeFinalResponse();
                if (!workflowFinal.allowed()) {
                    if (workflowFinal.retry()) {
                        emitLine(renderer.yellow("[workflow] " + workflowFinal.reason()
                                + " — sending correction"));
                        currentMessage = workflowFinal.correctionPrompt();
                        pendingToolResults = null;
                        conversationLedger.append(
                                CompactionService.ConversationEntry.user(currentMessage));
                        return TurnTransition.CONTINUE;
                    }
                    emitLine(renderer.red("[workflow] BLOCKED: " + workflowFinal.reason()));
                    fullResponse.append("\n[Blocked by workflow: ")
                            .append(workflowFinal.reason()).append("]");
                    submitSupervisorFeedback(
                            "workflow", workflowFinal.correctionPrompt(), true);
                    return TurnTransition.STOP;
                }
                return TurnTransition.PROCEED;
        }

        /**
         * Failed-edit mandate: a final response with unapplied failed edits is held and the
         * agent is forced to apply every failed edit cleanly before ending the turn (bounded).
         */
        TurnTransition resolveFailedEditMandate() {
                if (!failedEditTracker.hasPendingFailures() || isCancelled() || providerCancelledTurn) {
                    return TurnTransition.PROCEED;
                }
                ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Settings settings =
                        ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Settings.load(workingDirectory);
                if (!settings.enabled()) {
                    return TurnTransition.PROCEED;
                }
                List<ai.kompile.cli.main.chat.enforcer.FailedEditMandate.PendingFailure> pending =
                        failedEditTracker.pendingFailures();
                if (pending.isEmpty()) {
                    return TurnTransition.PROCEED;
                }
                if (failedEditMandateCorrections >= settings.maxCorrections()) {
                    emitLine(renderer.red("[failed-edit] "
                            + ai.kompile.cli.main.chat.enforcer.FailedEditMandate.exhaustedNotice(
                                    settings.maxCorrections(), pending)));
                    return TurnTransition.PROCEED;
                }
                responseHold.discard();
                fullResponse.setLength(fullResponseLengthBeforeIteration);
                failedEditMandateCorrections++;
                emitLine(renderer.yellow("[failed-edit] " + pending.size()
                        + " failed edit(s) still unapplied — holding the response (correction "
                        + failedEditMandateCorrections + "/" + settings.maxCorrections() + ")"));
                currentMessage = ai.kompile.cli.main.chat.enforcer.FailedEditMandate.turnEndCorrectionPrompt(
                        pending, failedEditMandateCorrections, settings.maxCorrections());
                pendingToolResults = null;
                conversationLedger.append(CompactionService.ConversationEntry.user(currentMessage));
                return TurnTransition.CONTINUE;
        }

        /**
         * Evidence-carrying completion claim gate (opt-in): if workspace files were modified
         * this turn and the model asserts passing tests/build without a passing post-edit
         * verification receipt for the current edit generation, hold the response for a bounded
         * correction pass.
         */
        TurnTransition resolveCompletionClaimGate() {
                if (!completionClaimGateEnabled || !completionClaimTracker.hasEdits()
                        || isCancelled() || providerCancelledTurn) {
                    return TurnTransition.PROCEED;
                }
                ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate.Assessment assessment =
                        ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate.evaluate(
                                result.text, completionClaimTracker);
                if (!assessment.needsEvidence()) {
                    return TurnTransition.PROCEED;
                }
                if (completionClaimCorrections >= completionClaimGateMaxCorrections) {
                    emitLine(renderer.red("[completion-claim] "
                            + ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate.exhaustedNotice(
                                    completionClaimGateMaxCorrections, assessment)));
                    return TurnTransition.PROCEED;
                }
                responseHold.discard();
                fullResponse.setLength(fullResponseLengthBeforeIteration);
                completionClaimCorrections++;
                emitLine(renderer.yellow("[completion-claim] unverified claim \""
                        + assessment.matchedClaimSnippet() + "\" after edit — holding response (correction "
                        + completionClaimCorrections + "/" + completionClaimGateMaxCorrections + ")"));
                currentMessage = ai.kompile.cli.main.chat.enforcer.CompletionClaimProvenanceGate.turnEndCorrectionPrompt(
                        assessment, completionClaimCorrections, completionClaimGateMaxCorrections);
                pendingToolResults = null;
                conversationLedger.append(CompactionService.ConversationEntry.user(currentMessage));
                return TurnTransition.CONTINUE;
        }

        /**
         * Memory mandate: a final response with no memory call this turn is held, and the
         * agent is told to call memory and answer again (bounded). Vendor routes count the
         * memory calls their own tool loop made, reported through the provider listener.
         */
        TurnTransition resolveMemoryMandate() {
                if (!memoryMandateActive || memoryCalledThisTurn.get()
                        || isCancelled() || providerCancelledTurn) {
                    releaseHeldResponse();
                    return TurnTransition.PROCEED;
                }
                MemoryResponseMandate.Settings settings = MemoryResponseMandate.Settings.load(workingDirectory);
                if (!settings.enabled()) {
                    releaseHeldResponse();
                    return TurnTransition.PROCEED;
                }
                if (memoryMandateCorrections >= settings.maxCorrections()) {
                    releaseHeldResponse();
                    emitLine(renderer.red("[memory] "
                            + MemoryResponseMandate.exhaustedNotice(settings.maxCorrections())));
                    return TurnTransition.PROCEED;
                }
                // The agent answers again after its memory call; the held answer is not shown.
                responseHold.discard();
                fullResponse.setLength(fullResponseLengthBeforeIteration);
                memoryMandateCorrections++;
                emitLine(renderer.yellow("[memory] no memory call this turn — holding the response (correction "
                        + memoryMandateCorrections + "/" + settings.maxCorrections() + ")"));
                currentMessage = MemoryResponseMandate.correctionPrompt(
                        memoryMandateCorrections, settings.maxCorrections(), memoryAlreadyActiveInDirectLoop());
                pendingToolResults = null;
                conversationLedger.append(CompactionService.ConversationEntry.user(currentMessage));
                return TurnTransition.CONTINUE;
        }

        TurnTransition resolveTextOnlyCompletion() {
                pendingQueuedInput = claimQueuedMessage();
                if (pendingQueuedInput != null
                        && !pendingQueuedInput.content().isBlank()) {
                    currentMessage = pendingQueuedInput.content();
                    pendingToolResults = null;
                    return TurnTransition.CONTINUE;
                }
                if (pendingQueuedInput != null) {
                    pendingQueuedInput.restore();
                    pendingQueuedInput = null;
                }
                if (runController != null) runController.afterStep();
                return TurnTransition.STOP;
        }

        void beginToolBatch() {
            // Execute tool calls with proper rendering
            emitLine("");
            toolResults = new ArrayList<>();
            workflowController.beginToolBatch();

            // Record the complete provider request before executing anything.
            // Every branch below publishes exactly one matching result, including
            // denial, missing-tool, exception, and cancellation outcomes.
        }

        void registerToolCall(ToolCallRequest requested) {
            conversationLedger.append(CompactionService.ConversationEntry.toolCall(
                    requested.name, requested.id,
                    requested.arguments == null ? "{}" : requested.arguments.toString()));
        }

        void prepareToolBatch() {
            queuedMessage = null;
            awaitingProductApproval = false;
        }

        boolean skipTerminatedTool(ToolCallRequest call) {
                if (loopDetector.isTerminated()) {
                    String skipped = "Not executed: " + loopDetector.stopNotice();
                    notifyToolDenied(call, call.arguments == null ? "" : call.arguments.toString(), skipped);
                    publishToolDenied(call, call.arguments == null ? "" : call.arguments.toString(), skipped);
                    toolResults.add(new ToolCallResult(call.id, call.name, skipped, true));
                    conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                                call.name, call.id, skipped));
                    return true;
                }
                return false;
        }

        boolean rejectWhileAwaitingApproval(ToolCallRequest call) {
                if (awaitingProductApproval) {
                    String rejected = "Not executed: waiting for human content approval";
                    notifyToolDenied(call, call.arguments == null ? "" : call.arguments.toString(), rejected);
                    publishToolDenied(call, call.arguments == null ? "" : call.arguments.toString(), rejected);
                    toolResults.add(new ToolCallResult(call.id, call.name, rejected, true));
                    conversationLedger.append(CompactionService.ConversationEntry.toolResult(call.name, call.id, rejected));
                    if (sessionMetrics != null) sessionMetrics.recordToolCall(call.name, true, 0);
                    return true;
                }
                return false;
        }

        boolean cancelBeforeTool(int toolIndex) {
                // Check cancellation before each tool
                if (isCancelled()) {
                    String label = stopLabel;
                    emitLine("\n" + renderer.yellow("  ⊘ " + label + " — skipping remaining tools"));
                    fullResponse.append("\n[").append(label).append(" — tools skipped]");
                    for (int skippedIndex = toolIndex;
                         skippedIndex < result.toolCalls.size(); skippedIndex++) {
                        ToolCallRequest skipped = result.toolCalls.get(skippedIndex);
                        conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                                skipped.name, skipped.id, "Cancelled before tool execution"));
                    }
                    return true;
                }
                return false;
        }

        boolean steerBeforeTool(int toolIndex) {
                // This is the safe steering point: the previous tool (if any) has
                // returned and no next tool/subprocess has started yet.
                pendingQueuedInput = claimQueuedMessage();
                queuedMessage = pendingQueuedInput == null
                        ? null : pendingQueuedInput.content();
                if (queuedMessage != null && !queuedMessage.isBlank()) {
                    addSupersededToolResults(
                            result.toolCalls, toolIndex, toolResults, queuedMessage);
                    return true;
                }
                if (pendingQueuedInput != null) {
                    pendingQueuedInput.restore();
                    pendingQueuedInput = null;
                }

                return false;
        }

        TurnTransition reviewTool(ToolAttempt attempt) {
                ToolCallRequest call = attempt.call;
                attempt.normalizedToolName = TerminalRenderer.stripMcpPrefix(call.name);
                String rawToolInput = call.arguments != null ? call.arguments.toString() : "";
                attempt.rawToolInput = rawToolInput;
                ToolInterception supervision = interceptToolCall(
                        originalUserPrompt, result.text, call.name, call.arguments);
                if (isCancelled()) {
                    String cancelled = "Cancelled during supervisory tool review";
                    notifyToolDenied(call, rawToolInput, cancelled);
                    publishToolDenied(call, rawToolInput, cancelled);
                    toolResults.add(new ToolCallResult(
                            call.id, call.name, cancelled, true));
                    conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                            call.name, call.id, cancelled));
                    if (sessionMetrics != null) {
                        sessionMetrics.recordToolCall(call.name, true, 0);
                    }
                    return TurnTransition.STOP;
                }
                if (supervision.rewrittenArguments() != call.arguments) {
                    call.arguments = supervision.rewrittenArguments();
                    rawToolInput = call.arguments == null ? "" : call.arguments.toString();
                    attempt.rawToolInput = rawToolInput;
                    attempt.rewriteNotice = "Arguments rewritten by " + supervision.source()
                            + " before execution: " + rawToolInput;
                    emitLine(renderer.yellow("[" + supervision.source()
                            + "] rewrote MCP tool arguments before execution"));
                }
                if (supervision.blocked()) {
                    String denied = "Blocked by " + supervision.source()
                            + ": " + supervision.reason();
                    if ("failed edit mandate".equals(supervision.source())
                            && supervision.feedback() != null && !supervision.feedback().isBlank()) {
                        denied = denied + "\n\n" + supervision.feedback();
                    }
                    fireFirstOutput();
                    notifyToolDenied(call, rawToolInput, denied);
                    emitToolDenied(call, rawToolInput, denied);
                    toolResults.add(new ToolCallResult(call.id, call.name, denied, true));
                    conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                            call.name, call.id, denied));
                    if (sessionMetrics != null) {
                        sessionMetrics.recordToolCall(call.name, true, 0);
                    }
                    submitSupervisorFeedback(
                            supervision.source(), supervision.feedback(), true);
                    return TurnTransition.CONTINUE;
                }
                return TurnTransition.PROCEED;
        }

        TurnTransition admitTool(ToolAttempt attempt) {
                ToolCallRequest call = attempt.call;
                String rawToolInput = attempt.rawToolInput;
                // Memory mandate: the turn's first action is a memory call.
                if (holdingResponse() && !MemoryResponseMandate.passesToolGate(call.name, rawToolInput)) {
                    String denied = MemoryResponseMandate.toolGateRefusal(call.name, memoryAlreadyActiveInDirectLoop());
                    fireFirstOutput();
                    notifyToolDenied(call, rawToolInput, denied);
                    emitToolDenied(call, rawToolInput, "call memory first");
                    toolResults.add(new ToolCallResult(call.id, call.name, denied, true));
                    conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                            call.name, call.id, denied));
                    if (sessionMetrics != null) sessionMetrics.recordToolCall(call.name, true, 0);
                    return TurnTransition.CONTINUE;
                }
                if (runController != null) {
                    AgentRunController.Decision decision = runController.beforeTool(call.name, call.arguments);
                    if (!decision.allowed()) {
                        String denied = "Tool call held: " + decision.reason();
                        fireFirstOutput();
                        notifyToolDenied(call, rawToolInput, decision.reason());
                        emitToolDenied(call, rawToolInput, decision.reason());
                        toolResults.add(new ToolCallResult(call.id, call.name, denied, true));
                        conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                                call.name, call.id, denied));
                        if (sessionMetrics != null) sessionMetrics.recordToolCall(call.name, true, 0);
                        return TurnTransition.CONTINUE;
                    }
                }
                return TurnTransition.PROCEED;
        }

        TurnTransition executeTool(ToolAttempt attempt) {
                ToolCallRequest call = attempt.call;
                String rawToolInput = attempt.rawToolInput;
                String normalizedToolName = attempt.normalizedToolName;
                String rewriteNotice = attempt.rewriteNotice;
                // Every tool is visible inline. The previous read-only grouping hid
                // read/grep/glob calls until the entire batch had completed.
                fireFirstOutput();
                String callSummary = TerminalRenderer.summarizeToolCall(
                        call.name, rawToolInput, 96);
                setForegroundActivity("Working: " + callSummary);
                notifyToolStart(call, rawToolInput);
                String transcriptKey = "tool:" + sessionId + ":"
                        + transcriptBlockSequence.incrementAndGet() + ":"
                        + (call.id == null ? "" : call.id);
                ToolTranscriptBlock transcriptBlock = new ToolTranscriptBlock(
                        transcriptKey, call.name, rawToolInput);
                // Capture on the owner thread before task execution moves to a worker.
                toolContext.setSubagentSupervision(captureSubagentSupervision(promptUnderReview, toolContext));
                ToolContext callToolContext = toolContext.forkForToolExecution();
                String outputToolInput = rawToolInput;
                callToolContext.setOutputConsumer(sessionContext.wrapConsumer(output -> {
                    transcriptBlock.appendOutput(output);
                    ToolActivityListener listener = toolActivityListener;
                    if (listener != null) {
                        try {
                            // Local tool callbacks are transcript lines, unlike provider token deltas.
                            listener.onToolOutput(call.id, call.name, outputToolInput, output + "\n");
                        } catch (RuntimeException ignored) {
                            // A transport display failure must not interrupt the actual tool.
                        }
                    }
                }));

                // JLine owns the cursor while the asynchronous REPL accepts queued
                // input. In that mode the bottom status bar is the activity spinner;
                // a carriage-return spinner would erase the user's draft.
                TerminalRenderer.SpinnerHandle spinner = null;
                if (!ChatCompleter.hasLineReader()) {
                    spinner = renderer.startSpinner(call.name);
                }

                // Per-call usage: model usage made inside the tool (a subagent's requests, a
                // model-backed guard) is charged to this call in the tool dashboards.
                ToolUsageAccounting.Invocation usage = null;
                try {
                    CliTool tool = toolRegistry.get(call.name);
                    if (tool == null) {
                        if (spinner != null) spinner.stop();
                        String errMsg = OptionalToolAvailability.unavailableMessage(call.name)
                                .orElseGet(() -> toolRegistry.getDynamicToolManager().unknownToolHint(call.name));
                        ToolResult missing = ToolResult.error(errMsg);
                        workflowController.afterTool(call.name, call.arguments, missing);
                        notifyToolComplete(call, rawToolInput, missing);
                        transcriptBlock.complete(missing);
                        toolResults.add(new ToolCallResult(call.id, call.name, errMsg, true));
                        conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                                call.name, call.id, errMsg));
                        if (sessionMetrics != null) sessionMetrics.recordToolCall(call.name, true, 0);
                        return TurnTransition.CONTINUE;
                    }

                    long toolStart = System.currentTimeMillis();
                    boolean backgroundableTool = tool.isBackgroundable();
                    if (backgroundableTool) {
                        setBackgroundableToolPhase(true);
                    }
                    ToolResult toolResult;
                    String completionSession = sessionId + "-background-" + java.util.UUID.randomUUID();
                    String completionInput = rawToolInput;
                    usage = ToolUsageAccounting.shared().begin(toolContext.getSessionId(), call.name,
                            toolContext.getAgent() != null ? toolContext.getAgent().getName() : "kompile-agent",
                            "local-chat", call.arguments, call.id);
                    final ToolUsageAccounting.Invocation accounted = usage;
                    if (accounted != null) accounted.open();
                    try {
                        toolResult = executeToolInterruptibly(
                                tool, call.arguments, callToolContext, call.name,
                                completed -> new ToolResultStore(completionSession).save(
                                        call.name, call.id, completionInput,
                                        completed.getOutput(), completed.isError()),
                                accounted == null ? null : accounted::markDetached);
                    } finally {
                        if (accounted != null) accounted.close();
                        if (backgroundableTool) {
                            setBackgroundableToolPhase(false);
                        }
                    }
                    long toolDurationMs = System.currentTimeMillis() - toolStart;
                    if (rewriteNotice != null) {
                        toolResult = new ToolResult(
                                toolResult.getTitle(),
                                rewriteNotice + "\n" + toolResult.getOutput(),
                                toolResult.getMetadata(), toolResult.isError(), toolResult.getImages());
                    }

                    workflowController.afterTool(call.name, call.arguments, toolResult);
                    failedEditTracker.observeToolResult(call.name, call.arguments, toolResult, workingDirectory);

                    // Keep the full result readable in insights even when the model receives a shortened payload.
                    ToolResult rawToolResult = toolResult;
                    loopDetector.afterToolResult(call.name, call.arguments,
                            rawToolResult.getOutput(), rawToolResult.isError(), rawToolResult.getImages());
                    attempt.loopObserved = true;
                    awaitingProductApproval |= Boolean.TRUE.equals(rawToolResult.getMetadata().get("productApprovalRequired"));
                    // Truncate large outputs
                    OutputTruncator.TruncationResult truncResult = toolRegistry != null && toolRegistry.isProductMode()
                            ? truncator.truncateProduct(toolResult.getOutput(), call.name, objectMapper)
                            : truncator.truncate(toolResult.getOutput(), call.name);
                    if (!Objects.equals(truncResult.getOutput(), toolResult.getOutput())) {
                        toolResult = new ToolResult(toolResult.getTitle(),
                                truncResult.getOutput(), toolResult.getMetadata(), toolResult.isError(),
                                toolResult.getImages());
                    }

                    // Truncation rebuilds a plain ToolResult, which would drop the private typed MCP
                    // presentation carrier. Re-attach it from the complete raw result so a bounded
                    // output change cannot silently remove display provenance. Truncation note remains.
                    if (toolResult != rawToolResult) {
                        ObjectNode presentation = ai.kompile.cli.main.chat.mcp.McpBundleToolLoader.presentation(rawToolResult);
                        if (presentation != null) toolResult = ai.kompile.cli.main.chat.mcp.McpBundleToolLoader.reattach(toolResult, presentation);
                    }

                    if (spinner != null) spinner.stop();

                    notifyToolComplete(call, rawToolInput, toolResult);
                    transcriptBlock.complete(toolResult, toolDurationMs);

                    if ("side_panel".equals(normalizedToolName) && !toolResult.isError()) {
                        renderSidePanelUpdate(true);
                    }

                    // Persist exact call content before special tools can terminate the loop.
                    recordToolDetails(toolContext, call, toolResult, rawToolResult, toolDurationMs, usage,
                            rewriteNotice != null ? ToolCallUsage.ExecutionOutcome.REWRITTEN
                                    : ToolCallUsage.ExecutionOutcome.EXECUTED);

                    // Check if exit_plan_mode was called — stop tool loop
                    if ("exit_plan_mode".equals(call.name) && exitPlanModeTool != null
                            && exitPlanModeTool.isPlanApproved()) {
                        toolResults.add(new ToolCallResult(call.id, call.name,
                                toolResult.getOutput(), toolResult.isError()));
                        conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                                call.name, call.id, toolResult.getOutput()));
                        return TurnTransition.STOP;
                    }

                    // Save result to disk for later access
                    String argsStr = call.arguments != null ? call.arguments.toString() : "";
                    Path savedPath = toolResultStore.save(
                            call.name, call.id, argsStr,
                            toolResult.getOutput(), toolResult.isError());

                    // Append file path to output so compacted summaries reference it
                    String outputWithPath = toolResult.getOutput();
                    if (savedPath != null) {
                        outputWithPath += "\n[saved to: " + savedPath + "]";
                    }

                    toolResults.add(new ToolCallResult(call.id, call.name,
                            toolResult.getOutput(), toolResult.isError(),
                            toImageAttachments(toolResult.getImages())));

                    // Record metrics
                    if (sessionMetrics != null) {
                        sessionMetrics.recordToolCall(call.name, toolResult.isError(), toolDurationMs);
                    }

                    // Track in conversation history (include file path for compaction)
                    conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                            call.name, call.id, outputWithPath, captureToolOutcome(call, rawToolResult)));

                    // Compile-error auto-fix: watch shell and background-process tool
                    // executions for failed builds so the end-of-turn gate can keep
                    // this turn open with a repair directive instead of letting the
                    // agent stop and ask the user what to do.
                    observeToolForCompileErrors(call.name, call.arguments, rawToolResult);

                } catch (ToolExecutionException e) {
                    if (spinner != null) spinner.stop();

                    if (e.isPermissionDenied()) {
                        notifyToolDenied(call, rawToolInput, e.getMessage());
                        transcriptBlock.completeDenied(e.getMessage());
                    } else {
                        ToolResult failed = ToolResult.error(e.getMessage());
                        notifyToolComplete(call, rawToolInput, failed);
                        transcriptBlock.complete(failed);
                    }

                    String errMsg = "Error: " + e.getMessage();
                    if (!e.isPermissionDenied()) {
                        workflowController.afterTool(
                                call.name, call.arguments, ToolResult.error(errMsg));
                    }
                    toolResultStore.save(call.name, call.id, null, errMsg, true);
                    recordToolDetails(toolContext, call, ToolResult.error(errMsg), ToolResult.error(errMsg), 0, usage,
                            e.isPermissionDenied() ? ToolCallUsage.ExecutionOutcome.DENIED
                                    : isCancelled() || toolContext.isAborted() ? ToolCallUsage.ExecutionOutcome.CANCELLED
                                    : ToolCallUsage.ExecutionOutcome.EXECUTION_FAILED);
                    toolResults.add(new ToolCallResult(call.id, call.name, errMsg, true));
                    conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                            call.name, call.id, errMsg));
                    if (sessionMetrics != null) sessionMetrics.recordToolCall(call.name, true, 0);
                } catch (Throwable unexpectedToolFailure) {
                    // Never let a non-ToolExecutionException (LinkageError/NoClassDefFoundError
                    // from a jar swapped under a running JVM, OOM, native crash recovery, ...)
                    // escape this loop: it would unwind the turn thread with zero output, which
                    // is exactly the "silent crash" signature. Report the failure as a normal
                    // tool error so the model sees it and the turn continues.
                    if (spinner != null) spinner.stop();
                    String failure = describeThrowable(unexpectedToolFailure);
                    ToolResult failed = ToolResult.error(failure);
                    notifyToolComplete(call, rawToolInput, failed);
                    transcriptBlock.complete(failed);

                    String errMsg = "Error: " + failure;
                    workflowController.afterTool(call.name, call.arguments, failed);
                    toolResultStore.save(call.name, call.id, null, errMsg, true);
                    recordToolDetails(toolContext, call, ToolResult.error(errMsg), ToolResult.error(errMsg), 0, usage,
                            ToolCallUsage.ExecutionOutcome.EXECUTION_FAILED);
                    toolResults.add(new ToolCallResult(call.id, call.name, errMsg, true));
                    conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                            call.name, call.id, errMsg));
                    if (sessionMetrics != null) sessionMetrics.recordToolCall(call.name, true, 0);
                }
                return TurnTransition.PROCEED;
        }

        void observeTool(ToolAttempt attempt) {
                    // Denials, unknown tools and exceptions must be observed too;
                    // otherwise a model can retry a rejected call forever.
                    if (!attempt.loopObserved && toolResults.size() > attempt.resultsBeforeCall) {
                        ToolCallResult observed = toolResults.get(attempt.resultsBeforeCall);
                        loopDetector.afterToolResult(attempt.call.name, attempt.call.arguments,
                                observed.output, observed.isError);
                    }
        }

        TurnTransition resolveBatchLoopStop() {
            if (loopDetector.isTerminated()) {
                reportLoopStop(loopDetector, fullResponse);
                if (runController != null) runController.afterStep();
                return TurnTransition.STOP;
            }
            return TurnTransition.PROCEED;
        }

        TurnTransition resolveApprovalWait() {
            if (awaitingProductApproval) {
                String waiting = "[Waiting for human content approval]";
                emitLine(renderer.yellow(waiting));
                notifyAssistantDelta("\n" + waiting);
                fullResponse.append("\n").append(waiting);
                if (runController != null) runController.afterStep();
                return TurnTransition.STOP; // Only a subsequent genuine user turn may retry.
            }
            return TurnTransition.PROCEED;
        }

        boolean isPlanApproved() {
            return exitPlanModeTool != null && exitPlanModeTool.isPlanApproved();
        }

        void claimAfterBatch() {
            // Also poll after the last tool, before the follow-up model request.
            if ((queuedMessage == null || queuedMessage.isBlank()) && !isCancelled()) {
                pendingQueuedInput = claimQueuedMessage();
                queuedMessage = pendingQueuedInput == null
                        ? null : pendingQueuedInput.content();
                if (queuedMessage != null && queuedMessage.isBlank()) {
                    pendingQueuedInput.restore();
                    pendingQueuedInput = null;
                    queuedMessage = null;
                }
            }

        }

        void continueAfterBatch() {
            if (runController != null) runController.afterStep();

            // Set up next iteration with tool results
            pendingToolResults = toolResults;
            currentMessage = queuedMessage == null || queuedMessage.isBlank()
                    ? null : queuedMessage;

            // Harness-driven periodic todo reminder: sent with the next request so a long
            // tool loop cannot drift away from its task list.
            for (ToolCallResult executed : toolResults) {
                todoAutopilot.recordTool(executed.toolName);
            }
            if (currentMessage == null) {
                // Harness auto-start: once per turn, right after a plan exists, the first
                // pending task moves to in_progress. Enabled only by project config.
                if (todoAutopilot.isEnabled() && workflowController.shouldAutoStartFirstTask()) {
                    try {
                        TodoWriteTool.applyHarnessMutation(
                                new TodoWriteTool.HarnessMutation(sessionId,
                                        TodoWriteTool.HarnessMutationKind.AUTO_START_FIRST),
                                workingDirectory);
                    } catch (RuntimeException ignored) {
                        // Advisory: a failed auto-start must never break the chat turn.
                    }
                }
                String todoReminder = todoAutopilot.nextReminder(
                        TodoWriteTool.getTodos(sessionId, workingDirectory));
                if (todoReminder != null) currentMessage = todoReminder;
            }
        }

        void finishTurn() {
            if (pendingQueuedInput != null) {
                pendingQueuedInput.restore();
            }
            if (activeJudgeSnapshot.enabled() && direction != null) {
                try {
                    boolean countTurn = directionHaltedTurn
                            || (directionLoopCompleted && !isCancelled() && !providerCancelledTurn);
                    ai.kompile.cli.main.chat.enforcer.DirectionJudge.SessionState state =
                            direction.completeTurn(countTurn);
                    if (direction.getChecksThisTurn() > 0) {
                        emitInlineEnforcerActivity("[direction] turn state · streak "
                                + state.consecutiveDriftTurns() + "/"
                                + (state.crossTurnDriftLimit() == 0
                                        ? "off" : state.crossTurnDriftLimit())
                                + " · total " + state.totalDriftTurns());
                    }
                } catch (RuntimeException failure) {
                    emitInlineEnforcerActivity(
                            "[direction] state FAIL-OPEN · " + failure.getMessage());
                }
            }
            deflectionReceiptTurn.incrementAndGet();
            if (deflectionMonitor != null) {
                try {
                    deflectionMonitor.completeTurn(directionLoopCompleted && !isCancelled() && !providerCancelledTurn);
                } catch (RuntimeException failure) {
                    emitInlineEnforcerActivity(
                            "[deflection] state FAIL-OPEN · " + failure.getMessage());
                }
            }
            try {
                truncator.cleanupOldFiles();
                // A cancelled direct turn may have left provider-native tool-call
                // envelopes without a submitted result. Reproject before the queued
                // successor starts so the next provider request is valid. Claude Code
                // closes the tool calls it interrupted in the session it keeps;
                // reprojecting would stop its process, with the tasks it runs, and
                // continue in a new session without their output.
                if ((isCancelled() || providerCancelledTurn || directHistoryHasUnsubmittedToolCalls)
                        && directLlmClient != null
                        && !claudeCodeRoute(activeModelOverride())) {
                    rebuildDirectHistoryForProviderSwitch();
                    directHistoryHasUnsubmittedToolCalls = false;
                }
            } finally {
                // Provider failures, including an unrecoverable context rejection,
                // must release per-turn abort state just like normal completion.
                activeToolAbortSignal.compareAndSet(turnToolAbort, null);
            }
        }

    }

    /**
     * The request the judge weighs a turn against. A turn Claude Code started by itself
     * carries no user text: it answers the background tasks that ended before it, so the
     * judge gets what each task was, how it ended and its summary.
     */
    private String judgedRequest(String message, String originalUserPrompt) {
        if (!DirectLlmClient.isProviderFollowUp(message)) {
            return originalUserPrompt;
        }
        DirectLlmClient client = directLlmClient;
        List<String> triggers = client == null
                ? List.of() : client.providerFollowUpTriggers(message);
        // A follow-up carries no user text of its own, but the judge still needs the ask
        // that led to it — otherwise every self-started turn looks unmoored from intent.
        String lastRequest = lastRealUserRequest;
        boolean haveLastRequest = lastRequest != null && !lastRequest.isBlank();
        if (triggers.isEmpty()) {
            return "Claude Code started this turn by itself, without a user message, and "
                    + "reported no background task that ended before it."
                    + (haveLastRequest
                            ? "\n\nThe user's last request, which this turn continues:\n"
                                    + StringUtils.truncateWithSize(lastRequest, 4_000)
                            : "");
        }
        return "Claude Code started this turn by itself, without a user message, after "
                + (triggers.size() == 1 ? "this background task" : "these background tasks")
                + " ended. The turn should report what came of "
                + (triggers.size() == 1 ? "it" : "them") + ":\n- "
                + String.join("\n- ", triggers)
                + (haveLastRequest
                        ? "\n\nThe user's last request, which these tasks served:\n"
                                + StringUtils.truncateWithSize(lastRequest, 4_000)
                        : "");
    }

    private void recordDeflectionReceipt(String name, String input, long receiptTurn, boolean success) {
        if (success && MemoryResponseMandate.isRecall(name, input)) {
            boolean thisTurn;
            synchronized (executedDeflectionReceipts) {
                thisTurn = receiptTurn == deflectionReceiptTurn.get();
                if (thisTurn) {
                    memoryCalledThisTurn.set(true);
                    memoryRecalledInSession = true;
                }
            }
            // The provider's own tool gate (OpenCode's guard plugin) opens with it.
            DirectLlmClient client = directLlmClient;
            if (thisTurn && client != null) client.setMemoryToolGate(false);
        }
        synchronized (executedDeflectionReceipts) {
            if (receiptTurn == deflectionReceiptTurn.get()) {
                completionClaimTracker.observeToolOutcome(name, input, success, workingDirectory);
            }
        }
        if (deflectionMonitor == null) return;
        synchronized (executedDeflectionReceipts) {
            if (receiptTurn != deflectionReceiptTurn.get()) return;
            executedDeflectionReceipts.append("Executed tool: ").append(name).append(' ')
                    .append(StringUtils.truncateWithSize(input == null ? "" : input, 1_200)).append('\n');
            if (executedDeflectionReceipts.length() > 8_000) {
                executedDeflectionReceipts.delete(0, executedDeflectionReceipts.length() - 8_000);
            }
        }
    }

    static EnforcerConversationContext pendingToolContext(List<ToolCallRequest> calls) {
        if (calls.isEmpty()) {
            return EnforcerConversationContext.of(List.of(new EnforcerConversationContext.Message(
                    "pending_tools", "No pending tool calls; final response.")));
        }
        List<ToolCallRequest> updates = calls.stream()
                .filter(call -> JudgeToolPolicy.isRoutineSessionTool(call.name)
                        && (call.name.trim().toLowerCase(java.util.Locale.ROOT).endsWith("todowrite")
                            || call.name.trim().toLowerCase(java.util.Locale.ROOT).endsWith("todo_apply_batch")))
                .toList();
        // Keep the whole context under the judge's 8K budget. Project repairs separately:
        // a late todowrite must remain visible even when the ordinary sample is full.
        java.util.function.Function<ToolCallRequest, String> summary = call ->
                StringUtils.truncate(call.name, 80) + " "
                        + StringUtils.truncateWithSize(String.valueOf(call.arguments), 250);
        return EnforcerConversationContext.of(List.of(
                new EnforcerConversationContext.Message("pending_tools",
                        "Proposed calls, not yet executed: (first 10 of " + calls.size() + ")\n"
                                + calls.stream().limit(10).map(summary)
                                .collect(java.util.stream.Collectors.joining("\n"))),
                new EnforcerConversationContext.Message("pending_task_updates",
                        "Pending todowrite updates in full batch: " + updates.size()
                                + ". Not persisted yet; allow pending repairs to execute.\n"
                                + updates.stream().limit(10).map(summary)
                                .collect(java.util.stream.Collectors.joining("\n"))
                                + (updates.size() > 10 ? "\nAdditional task updates omitted from sample; do not assume no repair." : ""))));
    }

    private void addSupersededToolResults(
            List<ToolCallRequest> calls,
            int firstSkippedIndex,
            List<ToolCallResult> toolResults,
            String queuedMessage) {
        String reason = "Skipped before execution because queued user guidance superseded "
                + "the remaining tool calls: " + queuedMessage;
        emitLine(renderer.dim("  ↪ Queued guidance superseded "
                + (calls.size() - firstSkippedIndex) + " pending tool call(s)"));
        for (int i = firstSkippedIndex; i < calls.size(); i++) {
            ToolCallRequest skipped = calls.get(i);
            String rawToolInput = skipped.arguments != null ? skipped.arguments.toString() : "";
            ToolResult skippedResult = ToolResult.error(reason);
            notifyToolDenied(skipped, rawToolInput, reason);
            toolResults.add(new ToolCallResult(
                    skipped.id, skipped.name, skippedResult.getOutput(), true));
            conversationLedger.append(CompactionService.ConversationEntry.toolResult(
                    skipped.name, skipped.id, skippedResult.getOutput()));
            if (sessionMetrics != null) {
                sessionMetrics.recordToolCall(skipped.name, true, 0);
            }
        }
    }

    DirectSubagentSupervision.Contract captureSubagentSupervision(String userPrompt, ToolContext parent) {
        // Deflection propagation: children get a child-scoped deflection review from the
        // parent's monitor (own correction counter per child; the parent keeps the
        // cross-turn streak). Subagents are the worst deflection offenders.
        ai.kompile.cli.main.chat.enforcer.deflection.DeflectionMonitor deflectionMon = deflectionMonitor;
        DirectSubagentSupervision.Contract contract = buildBaseSupervisionContract(userPrompt, parent);
        if (deflectionMon != null) {
            var childReview = deflectionMon.childReview();
            contract = contract.withDeflectionReview((childPrompt, output, toolTrace) -> {
                try {
                    return childReview.review(childPrompt, output, toolTrace);
                } catch (IllegalStateException escalation) {
                    throw new DirectSubagentSupervision.SupervisionFailure(
                            "Child completion blocked by deflection enforcer: "
                                    + escalation.getMessage());
                }
            });
        }
        return contract;
    }

    private DirectSubagentSupervision.Contract buildBaseSupervisionContract(
            String userPrompt, ToolContext parent) {
        EnforcerEvaluator captured = inlineEnforcer;
        try {
            if (captured instanceof EnforcerJudge judge) captured = judge.captureForChild();
        } catch (RuntimeException failure) {
            emitInlineEnforcerActivity("[child supervision] Cannot capture judge constraints: " + failure.getMessage());
            captured = null; // Required review remains required, and reports unavailable explicitly.
        }
        EnforcerEvaluator evaluator = captured;
        EnforcerPolicy policy = inlineEnforcerPolicy;
        String objective = userPrompt + (activeJudgeSnapshot.hasGuidance()
                ? "\n\n[USER GUIDANCE TO THE JUDGE]\n" + activeJudgeSnapshot.guidance() : "");
        ReminderManager reminders = reminderManager;
        if (reminders != null) objective += "\n\n[Captured reminder constraints]\n" + reminders.enforcementConstraints();
        return new DirectSubagentSupervision.Contract(
                workflowController.captureChildContract(), objective, evaluator, policy,
                evaluator == null ? null : (childPrompt, assistant, name, input) ->
                        evaluateInlineToolCall(evaluator, policy, childPrompt, assistant, name, input),
                activeJudgeSnapshot.enabled() && inlineEnforcerRequested, inlineEnforcerMaxCorrections)
                .withCeiling(parent);
    }

    ToolInterception interceptToolCall(
            String userPrompt, String assistantContext,
            String toolName, JsonNode arguments) {
        WorkflowController.Decision workflow =
                workflowController.beforeTool(toolName, arguments);
        if (!workflow.allowed()) {
            return new ToolInterception(arguments, "workflow", workflow.reason(),
                    workflow.correctionPrompt(), true);
        }
        String toolInput = arguments == null ? "{}" : arguments.toString();
        // Hard tool protections apply even without an optional judge/interceptor,
        // including external shell tools that do not guard their own execution.
        EnforcerToolCallDecision mandate = ai.kompile.cli.main.chat.enforcer.ShellMandatePolicy
                .evaluateFromSerializedArgs(toolName, toolInput);
        if (mandate != null) {
            return new ToolInterception(arguments, "shell mandate", mandate.blockMessage(),
                    mandate.getCorrectionPrompt(), true);
        }
        // Coordination-message mandate: while this session's edit-coordinator mailbox holds
        // undelivered messages, refuse everything but the mailbox drain calls so the agent
        // stops, reads the messages, and acknowledges them before continuing.
        EnforcerToolCallDecision messageMandate = ai.kompile.cli.main.chat.enforcer.CoordinationMessageMandate
                .evaluate(toolName, toolInput, coordinationManager);
        if (messageMandate != null) {
            return new ToolInterception(arguments, "coordination message mandate",
                    messageMandate.blockMessage(), messageMandate.getCorrectionPrompt(), true);
        }
        // Failed-edit mandate: whenever an edit fails, block all unrelated operations until
        // every failed edit is applied cleanly.
        EnforcerToolCallDecision failedEditMandate = failedEditTracker.evaluate(
                toolName, toolInput, workingDirectory);
        if (failedEditMandate != null) {
            return new ToolInterception(arguments, "failed edit mandate",
                    failedEditMandate.blockMessage(), failedEditMandate.getCorrectionPrompt(), true);
        }
        // CLI Tool Gateway evaluation (mirrors McpStdioCommand & McpSocketSession).
        // Zero-cost no-op when disabled; read/grep/glob/list always bypass network gating.
        CliToolGatewayInterceptor gateway = getToolGatewayInterceptor();
        if (gateway != null && gateway.isEnabled()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> argMap = arguments != null && arguments.isObject()
                    ? objectMapper.convertValue(arguments, Map.class)
                    : Map.of();
            CliToolGatewayInterceptor.InterceptResult gwDecision = gateway.evaluate(toolName, argMap);
            if (gwDecision != null
                    && gwDecision.action == CliToolGatewayInterceptor.InterceptAction.BLOCK) {
                String reason = gwDecision.reason != null && !gwDecision.reason.isBlank()
                        ? gwDecision.reason : "Blocked by Tool Gateway policy";
                String feedback = "The proposed tool call '" + toolName
                        + "' was blocked by the Tool Gateway before execution.\nReason: " + reason;
                return new ToolInterception(arguments, "tool gateway", reason, feedback, true);
            } else if (gwDecision != null
                    && gwDecision.action == CliToolGatewayInterceptor.InterceptAction.REWRITE
                    && gwDecision.rewrittenArgs != null) {
                arguments = objectMapper.valueToTree(gwDecision.rewrittenArgs);
                toolInput = arguments.toString();
            }
        }
        if (!activeJudgeSnapshot.enabled()) {
            return new ToolInterception(arguments, "", "", "", false);
        }
        // Controls enforce user confirmation/permission in the tool, not through the judge
        // they are meant to correct. Workflow and child supervision remain independent.
        if ("judge_control".equals(toolName)) {
            return new ToolInterception(arguments, "judge control", "", "", false);
        }
        if (activeJudgeSnapshot.approvesCommand(toolName, toolInput)) {
            emitInlineEnforcerActivity("[user command approval] " + toolName + " " + toolInput);
            if (judgeControl != null) {
                judgeControl.recordApprovalUsed(activeJudgeSnapshot, toolName, toolInput);
            }
            return new ToolInterception(arguments, "user approval", "", "", false);
        }
        NamedToolDecision enforcement = null;

        ToolCallInterceptor enforcer = enforcerToolCallInterceptor;
        if (inlineEnforcerEnabled && enforcer != null) {
            emitInlineEnforcerActivity("[tool review] " + toolName + " " + toolInput);
            EnforcerToolCallDecision readOnlyGit = JudgeToolPolicy.evaluateReadOnlyGitTool(
                    toolName, toolInput, inlineEnforcerPolicy, objectMapper);
            enforcement = readOnlyGit != null
                    ? new NamedToolDecision("enforcer", readOnlyGit)
                    : invokeToolInterceptor(
                            "enforcer", enforcer, userPrompt, assistantContext,
                            toolName, toolInput, false);
        }
        if (isCancelled()) {
            return new ToolInterception(arguments, "", "", "", false);
        }

        // There is one tool reviewer. A configured policy judge is authoritative;
        // only when no policy judge exists does the quality judge run as advisory.
        // Routine bookkeeping never needs a speculative advisory model call.
        ToolCallInterceptor judge = judgeToolCallInterceptor;
        if (judge != null && enforcement == null
                && !JudgeToolPolicy.isRoutineSessionTool(toolName)
                && JudgeToolPolicy.evaluateReadOnlyGitTool(
                        toolName, toolInput, inlineEnforcerPolicy, objectMapper) == null) {
            String judgeToolInput = redactSensitiveToolInput(arguments);
            NamedToolDecision advisory = invokeToolInterceptor(
                    "judge", judge, userPrompt, assistantContext,
                    toolName, judgeToolInput, false);
            EnforcerToolCallDecision decision = advisory.decision();
            emitInlineEnforcerActivity("[judge advisory"
                    + (activeJudgeSnapshot.reportOnly() ? " · override armed" : "")
                    + "] " + toolName + " · " + decision.getAction()
                    + (decision.getReason().isBlank() ? "" : " · " + decision.getReason()));
        }

        if (enforcement == null) {
            return new ToolInterception(arguments, "", "", "", false);
        }

        EnforcerToolCallDecision decision = enforcement.decision();
        if (!decision.isAllowed()
                || (decision.isRewrite() && decision.getRewrittenArgs() == null)) {
            String reason = decision.blockMessage();
            if (ai.kompile.cli.main.chat.enforcer.ShellMandatePolicy.isShellTool(toolName)) {
                reason += "\nUser controls: /judge approve <exact bash command> (next turn only),"
                        + " or /judge feedback <correction>. Permissions and hard tool protections still apply.";
            }
            String feedback = decision.getCorrectionPrompt();
            if (feedback.isBlank()) {
                feedback = "The proposed MCP tool call '" + toolName
                        + "' was blocked before execution. Revise the approach.\nReason: " + reason;
            }
            return new ToolInterception(
                    arguments, enforcement.source(), reason, feedback, true);
        }

        if (decision.isRewrite()) {
            JsonNode rewritten = objectMapper.valueToTree(decision.getRewrittenArgs());
            EnforcerToolCallDecision rewrittenMandate = ai.kompile.cli.main.chat.enforcer.ShellMandatePolicy
                    .evaluateFromSerializedArgs(toolName, rewritten.toString());
            if (rewrittenMandate != null) {
                return new ToolInterception(rewritten, "shell mandate", rewrittenMandate.blockMessage(),
                        rewrittenMandate.getCorrectionPrompt(), true);
            }
            return new ToolInterception(rewritten, enforcement.source(), "", "", false);
        }
        return new ToolInterception(arguments, "", "", "", false);
    }

    private static String redactSensitiveToolInput(JsonNode arguments) {
        if (arguments == null) return "{}";
        JsonNode copy = arguments.deepCopy();
        redactSensitiveFields(copy);
        return copy.toString();
    }

    private static void redactSensitiveFields(JsonNode node) {
        if (node == null) return;
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                JsonNode value = object.get(name);
                if (isSensitiveField(name)) {
                    object.put(name, "***REDACTED***");
                } else {
                    redactSensitiveFields(value);
                }
            }
        } else if (node.isArray()) {
            node.forEach(AgenticChatLoop::redactSensitiveFields);
        }
    }

    private static boolean isSensitiveField(String name) {
        if (name == null) return false;
        String normalized = name.toLowerCase(Locale.ROOT)
                .replace("_", "").replace("-", "");
        return normalized.contains("apikey")
                || normalized.contains("accesstoken")
                || normalized.contains("refreshtoken")
                || normalized.contains("password")
                || normalized.contains("secret")
                || normalized.contains("authorization")
                || normalized.contains("cookie")
                || normalized.contains("privatekey")
                || normalized.contains("credential");
    }

    private NamedToolDecision invokeToolInterceptor(
            String source,
            ToolCallInterceptor interceptor,
            String userPrompt,
            String assistantContext,
            String toolName,
            String toolInput,
            boolean failClosed) {
        try {
            EnforcerToolCallDecision decision = interceptor.intercept(
                    userPrompt, assistantContext, toolName, toolInput);
            if (decision == null) {
                decision = failClosed
                        ? EnforcerToolCallDecision.block(source + " returned no decision")
                        : EnforcerToolCallDecision.allow(source + " returned no decision");
            }
            if ("enforcer".equals(source)) {
                emitInlineEnforcerActivity("[tool decision] " + decision.getAction()
                        + " · " + decision.getReason());
            }
            return new NamedToolDecision(source, decision);
        } catch (Exception failure) {
            String reason = source + " tool-call review failed: " + failure.getMessage();
            EnforcerToolCallDecision decision = failClosed
                    ? new EnforcerToolCallDecision(
                            EnforcerToolCallDecision.Action.BLOCK,
                            reason, List.of(reason),
                            "Stop and choose a policy-compliant tool path.", null)
                    : EnforcerToolCallDecision.allow(reason);
            if ("enforcer".equals(source)) {
                emitInlineEnforcerActivity("[tool decision] " + decision.getAction()
                        + " · " + reason);
            }
            return new NamedToolDecision(source, decision);
        }
    }

    private boolean submitSupervisorFeedback(
            String source, String feedback, boolean interrupt) {
        SupervisorFeedbackHandler handler = supervisorFeedbackHandler;
        if (handler == null || feedback == null || feedback.isBlank()) return false;
        try {
            return handler.submit(source, feedback, interrupt);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void reportLoopStop(LoopDetector detector, StringBuilder response) {
        String notice = "[" + detector.stopNotice() + "]";
        emitLine("\n" + renderer.yellow(notice));
        notifyAssistantDelta("\n" + notice);
        response.append("\n").append(notice);
        conversationLedger.append(CompactionService.ConversationEntry.assistant(notice));
        submitSupervisorFeedback("loop-guard", detector.stopNotice(), false);
    }

    // ── Compile-error auto-fix ───────────────────────────────────────────

    /**
     * Called after every executed tool. Shell and background-process tools are
     * the only outputs a failed build can reach the model through; remember the
     * most recent compilation failure so the end-of-turn gate can act on it.
     * Non-build tools (reads, edits, MCP calls) never clear an armed finding:
     * the usual blocked sequence is build → inspect → ask the user, and the
     * inspection must not erase the evidence.
     */
    private void observeToolForCompileErrors(String toolName, JsonNode arguments, ToolResult result) {
        boolean buildTool = "bash".equals(toolName) || "process".equals(toolName);
        if (!buildTool) return;
        compileFixFindings[0] = null;
        if (result == null || !result.isError() || arguments == null) return;
        String command = arguments.path("command").asText("");
        if (command.isBlank()) return;
        ai.kompile.cli.main.chat.workflow.CompileErrorAutoFix.Finding finding =
                ai.kompile.cli.main.chat.workflow.CompileErrorAutoFix.detect(
                        command, exitCodeOf(result), result.getOutput());
        if (finding == null || finding.isEmpty()) return;
        compileFixFindings[0] = finding;
    }

    /** Exit code of a bash/process tool result, falling back to nonzero when absent. */
    private static int exitCodeOf(ToolResult result) {
        Object value = result.getMetadata().get("exitCode");
        if (value instanceof Number number) return number.intValue();
        // A timed-out or aborted build can still be a compile failure; treat a
        // missing code as the generic failure exit rather than hiding it.
        return 1;
    }

    /**
     * Locks on the files this turn's failing build named, held by agents other
     * than this session (any session-level or foreign-agent lock counts).
     */
    private List<String> foreignEditLocks() {
        var coordinator = coordinationManager;
        if (coordinator == null) return List.of();
        try {
            List<String> out = new ArrayList<>();
            for (var entry : coordinator.queryEdits()) {
                boolean ours = Objects.equals(entry.getSessionId(), conversationSessionId);
                if (!ours) {
                    out.add((entry.getAgentName() != null ? entry.getAgentName()
                            : entry.getSessionId()) + " → "
                            + entry.getAbsolutePath());
                }
            }
            return out;
        } catch (RuntimeException failure) {
            return List.of();
        }
    }

    /**
     * True when no other agent or session currently holds ANY edit lock, meaning
     * the harness can keep the turn open and repair the build itself without
     * stepping on a sibling agent's work.
     */
    private boolean noAgentsAreEditing() {
        var coordinator = coordinationManager;
        if (coordinator == null) return true;
        try {
            return coordinator.queryEdits().isEmpty();
        } catch (RuntimeException failure) {
            return true;
        }
    }

    /**
     * End-of-turn compile-error gate. A turn whose last executed build failed
     * to compile does not quietly end and ask the user what to do: with no
     * other agent editing, the directive is fed straight back as the next
     * message so the same turn repairs the failure (bounded); with other agents
     * holding locks, the directive goes to the supervisor feedback lane so the
     * coordinating REPL relays it with the lock context.
     *
     * @return the directive to continue this turn with, or null to let the turn end
     */
    private String compileErrorGate(StringBuilder fullResponse) {
        var finding = compileFixFindings[0];
        if (finding == null) return null;
        if (compileFixAttempts >= COMPILE_FIX_MAX_ATTEMPTS) {
            emitLine(renderer.yellow("[build] compile error persists after "
                    + compileFixAttempts + " automated correction"
                    + (compileFixAttempts == 1 ? "" : "s") + "; ending the turn"));
            compileFixFindings[0] = null;
            return null;
        }
        compileFixAttempts++;
        List<String> locks = foreignEditLocks();
        if (noAgentsAreEditing()) {
            emitLine(renderer.yellow("[build] compile error detected — auto-fixing in this "
                    + "turn (attempt " + compileFixAttempts + "/" + COMPILE_FIX_MAX_ATTEMPTS + ")"));
            fullResponse.append("\n[Interrupted by harness compile-error auto-fix]");
            String directive = ai.kompile.cli.main.chat.workflow.CompileErrorAutoFix.message(
                    finding, locks, true);
            // Consume the finding: the repair attempt's own tools re-arm it.
            compileFixFindings[0] = null;
            return directive;
        }
        emitLine(renderer.yellow("[build] compile error detected — other agents are editing; "
                + "sending coordination directive"));
        String directive = ai.kompile.cli.main.chat.workflow.CompileErrorAutoFix.message(
                finding, locks, false);
        submitSupervisorFeedback("compile-error", directive, true);
        compileFixFindings[0] = null;
        return null;
    }

    private static String enforcerFeedback(EnforcerDecision decision) {
        if (decision != null && decision.getCorrectionPrompt() != null
                && !decision.getCorrectionPrompt().isBlank()) {
            return decision.getCorrectionPrompt();
        }
        String reason = decision == null || decision.getViolations().isEmpty()
                ? "The active enforcer stopped the response."
                : String.join("; ", decision.getViolations());
        return "Stop the current path and produce a compliant response.\nReason: " + reason;
    }

    private static String enforcerFeedbackForUser(
            String correction, int attempt, int maxCorrections, String originalUserPrompt) {
        return "[correction " + attempt + "/" + maxCorrections + "]\n"
                + "Original user request:\n"
                + StringUtils.truncateWithSize(originalUserPrompt, 4_000) + "\n\n"
                + correction;
    }

    /** Carry the configured correction budget across interrupting feedback turns. */
    private static int inheritedEnforcerCorrectionCount(String message) {
        if (message == null) return 0;
        String normalized = message.stripLeading().replace("\r\n", "\n");
        String prefix = "[enforcer feedback]\n[correction ";
        if (!normalized.startsWith(prefix)) return 0;
        int slash = normalized.indexOf('/', prefix.length());
        int end = slash < 0 ? -1 : normalized.indexOf(']', slash + 1);
        if (slash < 0 || end < 0) return 0;
        try {
            return Math.max(0, Integer.parseInt(normalized.substring(prefix.length(), slash)));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /**
     * Chat memory is provider context, not the user's request. Supervisors must
     * judge the actual text after the injected memory envelope.
     */
    private static String extractOriginalUserPrompt(String message) {
        if (message == null || message.isBlank()) return message == null ? "" : message;
        String normalized = message.stripLeading();
        if (!normalized.startsWith("<memory_context>")) return message;
        int end = normalized.indexOf("</memory_context>");
        if (end < 0) return message;
        String userPrompt = normalized.substring(end + "</memory_context>".length()).stripLeading();
        return userPrompt.isBlank() ? message : userPrompt;
    }

    // ── Direction judge (goal-drift supervision) ────────────────────────────

    /** Outcome of one direction check: none / in-place redirect / turn halt. */
    private record DirectionJudgement(
            String redirectPrompt, String reason, boolean redirected, boolean halted) {
        static final DirectionJudgement NONE =
                new DirectionJudgement(null, null, false, false);
        static DirectionJudgement redirect(String prompt) {
            return new DirectionJudgement(prompt, null, true, false);
        }
        static DirectionJudgement halt(String reason, String redirect) {
            return new DirectionJudgement(redirect, reason, false, true);
        }
    }

    /**
     * Run the direction judge at the configured cadence. Returns what, if anything,
     * the turn should do about drift. The judge is NEVER trusted on a degraded check:
     * unavailable backends, malformed verdicts, or low-confidence flags are fail-open.
     */
    private DirectionJudgement checkDirection(
            ai.kompile.cli.main.chat.enforcer.DirectionJudge direction,
            String turnGoal, int iteration, StringBuilder fullResponse,
            String currentMessage, boolean finalResponse) {
        if (!finalResponse && direction.getCheckEvery() > 1
                && iteration % direction.getCheckEvery() != 0) {
            return DirectionJudgement.NONE;
        }
        String outputSoFar = fullResponse.toString();
        if (outputSoFar.isBlank() && (currentMessage == null || currentMessage.isBlank())) {
            return DirectionJudgement.NONE;
        }
        String goal = firstNonBlankText(direction.getGoal(), turnGoal);
        ai.kompile.cli.main.chat.enforcer.DirectionJudge.Verdict verdict;
        emitInlineEnforcerActivity("[direction] check #" + (direction.getChecksThisTurn() + 1)
                + " · iteration " + iteration);
        try {
            verdict = direction.checkTurn(
                    goal, turnGoal == null ? "" : turnGoal,
                    renderRecentConversation(), outputSoFar, iteration);
        } catch (RuntimeException failure) {
            emitInlineEnforcerActivity("[direction] FAIL-OPEN · " + failure.getMessage());
            return DirectionJudgement.NONE;
        }
        if (verdict.failOpen()) {
            emitInlineEnforcerActivity("[direction] FAIL-OPEN · " + verdict.reason());
            return DirectionJudgement.NONE;
        }
        if (verdict.onTrack()) {
            emitInlineEnforcerActivity("[direction] ON TRACK · " + verdict.reason());
            return DirectionJudgement.NONE;
        }
        if (!direction.isActionable(verdict)) {
            emitInlineEnforcerActivity("[direction] IGNORED · confidence "
                    + verdict.confidence() + " < " + direction.getConfidenceThreshold());
            return DirectionJudgement.NONE;
        }
        emitInlineEnforcerActivity("[direction] DRIFT · " + verdict.reason());
        if (direction.isReportOnly()) {
            emitLine(renderer.yellow("[direction] (report-only) drift: " + verdict.reason()));
            return DirectionJudgement.NONE;
        }
        if (direction.isCrossTurnEscalationDue()) {
            int streak = direction.projectedConsecutiveDriftTurns();
            String haltReason = "persistent direction drift across " + streak
                    + " consecutive turns: " + verdict.reason();
            String recovery = persistentDirectionRedirect(
                    goal, streak, verdict.redirectPrompt());
            emitLine(renderer.red("[direction] HALTING turn — " + haltReason));
            return DirectionJudgement.halt(haltReason, recovery);
        }
        // Confident drift verdict. Redirect in place while budget remains; otherwise
        // halt the turn and hand control back through the supervisor lane.
        if (verdict.redirectPrompt() != null && direction.canRedirect()) {
            direction.recordRedirect();
            String notice = "[direction] drift detected — redirecting in place: "
                    + verdict.reason();
            emitLine(renderer.yellow(notice));
            return DirectionJudgement.redirect(verdict.redirectPrompt());
        }
        String haltReason = "direction drift exceeded redirect budget: " + verdict.reason();
        emitLine(renderer.red("[direction] HALTING turn — " + haltReason));
        return DirectionJudgement.halt(haltReason, verdict.redirectPrompt());
    }

    private static String persistentDirectionRedirect(
            String goal, int streak, String judgeRedirect) {
        StringBuilder sb = new StringBuilder();
        sb.append("Persistent direction drift has recurred across ")
                .append(streak).append(" consecutive turns. Stop the current approach and ")
                .append("re-anchor before doing more work.");
        if (goal != null && !goal.isBlank()) {
            String boundedGoal = goal.strip();
            if (boundedGoal.length() > 1_000) {
                boundedGoal = boundedGoal.substring(0, 1_000) + "… [truncated]";
            }
            sb.append("\nOriginal goal: ").append(boundedGoal);
        }
        sb.append("\nState a concise recovery plan, identify which prior path failed to ")
                .append("converge, and continue only with steps that directly serve the goal.");
        if (judgeRedirect != null && !judgeRedirect.isBlank()) {
            sb.append("\nDirection judge guidance: ").append(judgeRedirect.strip());
        }
        return sb.toString();
    }

    private static String directionFeedback(String reason, String redirectPrompt) {
        StringBuilder sb = new StringBuilder();
        sb.append("The direction judge stopped this turn because the conversation was ")
          .append("no longer moving toward the goal.\nReason: ")
          .append(reason == null ? "unspecified" : reason);
        if (redirectPrompt != null && !redirectPrompt.isBlank()) {
            sb.append("\nSuggested redirection for your next turn: ").append(redirectPrompt);
        }
        return sb.toString();
    }

    private static String firstNonBlankText(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        return b;
    }

    /**
     * Render a bounded recent-conversation trail from the durable ledger for the
     * direction judge: goal first, then the newest events last.
     */
    private String renderRecentConversation() {
        try {
            List<CompactionService.ConversationEntry> entries =
                    conversationLedger.snapshot().activeEntries();
            int from = Math.max(0, entries.size() - 40);
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < entries.size(); i++) {
                CompactionService.ConversationEntry entry = entries.get(i);
                String label = switch (entry.type) {
                    case USER -> "user";
                    case ASSISTANT -> "assistant";
                    case TOOL_CALL -> "tool_call " + entry.toolName;
                    case TOOL_RESULT -> "tool_result";
                    case SYSTEM -> "system";
                };
                String content = entry.content == null ? "" : entry.content.strip();
                if (content.length() > 600) {
                    content = content.substring(0, 600) + "… [truncated]";
                }
                if (content.isBlank()) continue;
                sb.append(label).append(": ").append(content).append("\n");
            }
            return sb.toString();
        } catch (RuntimeException ignored) {
            return "(conversation trail unavailable)";
        }
    }

    private record NamedToolDecision(
            String source, EnforcerToolCallDecision decision) { }

    record ToolInterception(
            JsonNode rewrittenArguments,
            String source,
            String reason,
            String feedback,
            boolean blocked) { }

    /**
     * Execute a synchronous tool away from the dispatch owner. Escape can then
     * release the owner immediately even if an extension blocks or swallows
     * interruption; cooperative built-ins also observe ToolContext's shared abort
     * signal and terminate their underlying subprocess/network operation.
     */
    private ToolResult executeToolInterruptibly(
            CliTool tool, JsonNode arguments, ToolContext context, String toolName,
            java.util.function.Function<ToolResult, Path> saveCompletion, Runnable onDetached)
            throws ToolExecutionException {
        long executionReceiptTurn = deflectionReceiptTurn.get();
        if (toolRegistry != null && toolRegistry.isProductMode()) {
            ToolResult result = executeProductToolAwaitingCompletion(tool, arguments, context, toolName);
            recordDeflectionReceipt(toolName, String.valueOf(arguments), executionReceiptTurn, !result.isError());
            return result;
        }
        ToolContext executionContext = context.forkForToolExecution();
        // Children may retain this signal/supplier and consumer before Ctrl+B.
        // Switch their routing through stable indirections, not by replacing a
        // context field after the child has already copied it.
        AtomicBoolean detached = new AtomicBoolean(false);
        executionContext.linkAbortSignal(new AtomicBoolean(false));
        executionContext.linkAbortCheck(() -> !detached.get() && context.isAborted());
        AtomicReference<Consumer<String>> output = new AtomicReference<>(context.getOutputConsumer());
        executionContext.setOutputConsumer(sessionContext.wrapConsumer(line -> {
            Consumer<String> sink = output.get();
            if (sink != null) sink.accept(line);
        }));
        // The worker inherits the call's usage scope (opened on this thread) so model usage the
        // tool makes there is charged to the call.
        FutureTask<ToolResult> execution = new FutureTask<>(ModelUsageScope.bind(ModelUsageScope.current(),
                sessionContext.wrapCallable(() -> {
            ToolResult result = toolRegistry.execute(toolName, arguments, executionContext);
            // Record real completion, never a detached acknowledgement. A late
            // old-turn worker cannot lend evidence to a newer user request.
            recordDeflectionReceipt(toolName, String.valueOf(arguments), executionReceiptTurn, !result.isError());
            return result;
        })));
        Thread worker = new Thread(execution,
                "chat-tool-" + (toolName == null ? "unknown"
                        : toolName.replaceAll("[^A-Za-z0-9_.-]", "_")));
        worker.setDaemon(true);
        worker.start();

        try {
            while (true) {
                ToolDetach transfer = claimBackgroundTransfer(execution.isDone());
                if (transfer != null) {
                    detached.set(true);
                    output.set(transfer.output());
                    setBackgroundableToolPhase(false);
                    Runnable cancelDetached = () -> {
                        output.set(ignored -> { });
                        executionContext.abort();
                        execution.cancel(true);
                    };
                    detachedInvocations.add(cancelDetached);
                    if (onDetached != null) onDetached.run();
                    transfer.detached().run();
                    Thread completion = new Thread(sessionContext.wrap(() -> {
                        ToolResult result;
                        try {
                            result = execution.get();
                        } catch (Exception failure) {
                            result = ToolResult.error(describeThrowable(failure instanceof ExecutionException
                                    ? failure.getCause() : failure));
                        }
                        try {
                            Path saved = saveCompletion.apply(result);
                            if (saved != null) transfer.output().accept("\n[Final tool result saved to: " + saved + "]\n");
                        } finally {
                            try {
                                transfer.completed().accept(result);
                            } finally {
                                detachedInvocations.remove(cancelDetached);
                            }
                        }
                    }), "chat-detached-tool-completion");
                    completion.setDaemon(true);
                    completion.start();
                    return ToolResult.success("Task is still running in the background; this is not its final result. "
                            + "Continue handling user input. Completion will be retained in the activity panel.");
                }
                if (isCancelled() || context.isAborted()) {
                    output.set(ignored -> { });
                    executionContext.abort();
                    executionContext.setOutputConsumer(ignored -> { });
                    execution.cancel(true);
                    throw new ToolExecutionException("Cancelled by user");
                }
                try {
                    return execution.get(100, TimeUnit.MILLISECONDS);
                } catch (TimeoutException ignored) {
                    // Poll the shared abort signal without blocking the dispatch owner.
                }
            }
        } catch (InterruptedException e) {
            context.abort();
            executionContext.abort();
            output.set(ignored -> { });
            executionContext.setOutputConsumer(ignored -> { });
            execution.cancel(true);
            Thread.currentThread().interrupt();
            throw new ToolExecutionException("Cancelled by user", e);
        } catch (CancellationException e) {
            executionContext.setOutputConsumer(ignored -> { });
            throw new ToolExecutionException("Cancelled by user", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ToolExecutionException toolFailure) {
                throw toolFailure;
            }
            throw new ToolExecutionException(
                    cause == null ? "Tool execution failed" : cause.getMessage(), cause);
        }
    }

    /**
     * Product cancellation stops model generation/admission, not an admitted tool.
     * In particular, interrupting an MCP wait says nothing about server mutations.
     * Never cancel this Future: join the actual worker even if the turn owner is
     * interrupted. Transport uncertainty is separately sticky in ToolRegistry.
     */
    private ToolResult executeProductToolAwaitingCompletion(
            CliTool tool, JsonNode arguments, ToolContext context, String toolName)
            throws ToolExecutionException {
        if (isCancelled() || context.isAborted() || Thread.currentThread().isInterrupted()) {
            toolRegistry.stopProductAdmission();
            throw new ToolExecutionException("Cancelled by user");
        }
        ToolContext executionContext = context.forkForToolExecution();
        // Do not let a running delegate convert turn cancellation into transport
        // interruption via an inherited cooperative abort hook either.
        executionContext.linkAbortSignal(new AtomicBoolean(false));
        executionContext.linkAbortCheck(() -> false);
        executionContext.linkSelfBackgroundRequest(null);
        AtomicReference<Consumer<String>> output = new AtomicReference<>(context.getOutputConsumer());
        executionContext.setOutputConsumer(sessionContext.wrapConsumer(line -> {
            Consumer<String> sink = output.get();
            if (sink != null) sink.accept(line);
        }));
        FutureTask<ToolResult> execution = new FutureTask<>(
                sessionContext.wrapCallable(() -> tool.execute(arguments, executionContext)));
        Thread worker = new Thread(execution, "chat-product-tool-" + (toolName == null ? "unknown"
                : toolName.replaceAll("[^A-Za-z0-9_.-]", "_")));
        worker.setDaemon(true);
        worker.start();
        boolean interrupted = false;
        boolean cancelled = false;
        try {
            for (;;) {
                if (isCancelled() || context.isAborted() || interrupted) {
                    cancelled = true;
                    toolRegistry.stopProductAdmission();
                    output.set(ignored -> { });
                }
                try {
                    ToolResult result = execution.get(100, TimeUnit.MILLISECONDS);
                    if (cancelled || isCancelled() || context.isAborted())
                        throw new ToolExecutionException("Cancelled by user");
                    return result;
                } catch (InterruptedException e) {
                    interrupted = true;
                    toolRegistry.stopProductAdmission();
                    cancelActiveTurn(); // model stream only; never the tool worker
                } catch (TimeoutException ignored) {
                    // Keep ownership until the real callable has settled.
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof ToolExecutionException toolFailure) throw toolFailure;
                    throw new ToolExecutionException(
                            cause == null ? "Tool execution failed" : cause.getMessage(), cause);
                }
            }
        } finally {
            // Future state alone is not our lifetime proof. The thread must exit.
            while (worker.isAlive()) {
                try { worker.join(); }
                catch (InterruptedException e) {
                    interrupted = true;
                    toolRegistry.stopProductAdmission();
                    cancelActiveTurn();
                }
            }
            // Once the delegate has exited, revoke any execution context it retained.
            // This must not happen earlier: running tools must not turn it into an
            // interrupt/cancellation of their remote transport.
            executionContext.abort();
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * Human-readable, single-line description of any tool failure. Internal errors
     * (NoClassDefFoundError / LinkageError / NoSuchMethodError) carry raw slashed
     * class names like "ai/kompile/cli/main/chat/tools/GrepTool$LineEntry", which
     * read as gibberish in transcripts; expand them into a diagnostic that names
     * the failure class and points at the usual cause.
     */
    public static String describeThrowable(Throwable t) {
        if (t == null) {
            return "unknown tool failure";
        }
        if (t instanceof LinkageError || t instanceof ExceptionInInitializerError) {
            String missing = t.getMessage() == null ? "" : t.getMessage().replace('/', '.');
            String kind = t instanceof NoClassDefFoundError ? "class initialization/lookup failed"
                    : t instanceof NoSuchMethodError ? "binary mismatch (stale build)"
                    : "class linkage failure";
            return "internal " + t.getClass().getSimpleName() + " (" + kind + ")"
                    + (missing.isBlank() ? "" : ": " + missing)
                    + " — the running process may have been built/deployed while this session was live";
        }
        String base = t.getMessage() == null || t.getMessage().isBlank()
                ? t.getClass().getName() : t.getMessage();
        if (t instanceof ConversationLedger.PersistenceException) {
            return base;
        }
        Throwable cause = t.getCause();
        if (cause != null && cause != t) {
            String causeMsg = cause.getMessage();
            String causeDesc = cause.getClass().getSimpleName()
                    + (causeMsg == null || causeMsg.isBlank() ? "" : ": " + causeMsg);
            if ((causeMsg == null || causeMsg.isBlank() || !base.contains(causeMsg))
                    && !base.contains(causeDesc)) {
                return base + " (" + causeDesc + ")";
            }
        }
        return base;
    }

    /** Capture identity/raw content before formatting; renderer callbacks supply classic lines. */
    private StreamingMarkdownRenderer presentationMarkdownRenderer() {
        return new PresentationMarkdownRenderer(new TextTranscriptBurst("assistant"));
    }

    private final class PresentationMarkdownRenderer extends StreamingMarkdownRenderer {
        private final TextTranscriptBurst block;

        private PresentationMarkdownRenderer(TextTranscriptBurst block) {
            super(AgenticChatLoop.this.asciiRenderer, block::rendered);
            this.block = block;
        }

        @Override
        public void accept(String chunk) {
            block.appendRaw(chunk);
            super.accept(chunk);
            block.publish(true, pendingLinePreview());
        }

        @Override
        public void flush() {
            super.flush();
            block.finish();
        }

        private void boundary() {
            // Existing append-only/headless flush timing remains unchanged.
            if (block.managed) flush();
        }
    }

    /** One bounded card per burst, superseded in place rather than one card per token. */
    private final class TextTranscriptBurst {
        private final String kind;
        private String key;
        private Instant timestamp;
        private final StringBuilder raw = new StringBuilder();
        private final StringBuilder classic = new StringBuilder();
        private long omittedRawChars;
        private boolean classicTruncated;
        private boolean managed;
        private int renderedLines;

        private TextTranscriptBurst(String kind) { this.kind = kind; }

        private void appendRaw(String chunk) {
            if (chunk == null || chunk.isEmpty()) return;
            if (key == null) {
                key = kind + ":" + conversationSessionId + ":"
                        + transcriptBlockSequence.incrementAndGet();
                timestamp = Instant.now();
            }
            String safe = TerminalRenderer.printableToolOutput(chunk);
            int count = Math.min(safe.length(), ChatDisplayBlock.MAX_SECTION_CHARS - raw.length());
            if (count > 0 && count < safe.length()
                    && Character.isHighSurrogate(safe.charAt(count - 1))) count--;
            raw.append(safe, 0, count);
            omittedRawChars += safe.length() - count;
        }

        private void rendered(String line) {
            if (key == null) {
                // Renderer-only synthetic lines keep their existing append-only route.
                emitLine(line);
                return;
            }
            boolean firstLine = renderedLines == 0;
            if (!classicTruncated) {
                String next = (renderedLines++ == 0 ? "" : "\n") + line;
                if (classic.length() + next.length() <= ChatDisplayBlock.MAX_SECTION_CHARS) {
                    classic.append(next);
                } else {
                    // Cutting styled output inside an escape would leave the viewer styled.
                    String safe = ChatDisplayBlock.boundedPlainText(classic + next,
                            ChatDisplayBlock.MAX_SECTION_CHARS);
                    classic.setLength(0);
                    classic.append(safe);
                    classicTruncated = true;
                }
            } else {
                renderedLines++;
            }
            if (!publish(true)) {
                if (firstLine && timestamp != null) {
                    emitLine(renderer.attachMessageTimestamp(kind, line, timestamp, false));
                } else {
                    emitLine(line);
                }
            }
        }

        private boolean publish(boolean running) {
            return publish(running, "");
        }

        private boolean publish(boolean running, String pendingLine) {
            if (key == null) return false;
            String content = raw.toString();
            if (omittedRawChars > 0) {
                content = ChatDisplayBlock.boundedPlainText(content,
                        ChatDisplayBlock.MAX_SECTION_CHARS - 100)
                        + "\n… (" + omittedRawChars + " streamed chars omitted)";
            }
            // Preview is not committed to classic: the newline/flush callback will
            // render that line once, replacing this snapshot rather than appending it.
            String display = classic.toString();
            if (!pendingLine.isEmpty()) display = ChatDisplayBlock.boundedStyledText(
                    display + (renderedLines == 0 ? "" : "\n") + pendingLine, ChatDisplayBlock.MAX_SECTION_CHARS);
            managed = publishForegroundBlock(new ChatDisplayBlock(key, kind, "", "", display,
                    List.of(new ChatDisplayBlock.Section("body", kind, "", content, display.isEmpty() ? content : display)),
                    false, running, timestamp));
            return managed;
        }

        private void finish() {
            publish(false);
            key = null;
            timestamp = null;
            raw.setLength(0);
            classic.setLength(0);
            omittedRawChars = 0;
            classicTruncated = false;
            managed = false;
            renderedLines = 0;
        }
    }

    /** One replaceable provider-style block for a running tool and its live output. */
    private final class ToolTranscriptBlock {
        private final String key;
        private final String toolName;
        private String rawInput;
        private String start;
        private final Deque<String> liveOutput = new ArrayDeque<>();
        private int liveOutputChars;
        private long omittedOutputLines;
        private boolean managed;
        private boolean updateScheduled;
        private boolean backgroundMarkerPublished;
        private boolean startPending;
        private ToolResult result;
        private String terminalHeader;
        private String deniedReason;
        private final StringBuilder retainedOutput = new StringBuilder();
        private long omittedOutputChars;

        private ToolTranscriptBlock(String key, String toolName, String rawInput) {
            this(key, toolName, rawInput, false);
        }

        /**
         * @param awaitInput the call opened before its arguments arrived, as provider
         *        tool calls do. Append-only output then holds the header back until
         *        they arrive, or until output needs it, rather than printing it bare.
         */
        private ToolTranscriptBlock(String key, String toolName, String rawInput,
                                    boolean awaitInput) {
            this.key = key;
            this.toolName = toolName;
            this.rawInput = rawInput;
            this.start = renderer.renderToolCallStart(toolName, rawInput);
            if (backgroundOutputConsumer.get() != null) {
                this.backgroundMarkerPublished = true;
                this.managed = false;
            } else {
                this.managed = publishBlock(start);
            }
            if (!managed) {
                if (awaitInput) startPending = true;
                else emitLine(start);
            }
        }

        private synchronized void appendOutput(String output) {
            if (backgroundOutputConsumer.get() != null) {
                releasePendingStart();
                routeToBackground(output);
                return;
            }
            retainOutput(output);
            // Keep raw output for the tool/result store and activity listeners, but
            // never stream a second conversation or process log into Main.
            if (TerminalRenderer.isMonitoredActivityTool(toolName)) return;
            String rendered = renderer.renderToolOutput(output);
            for (String rawLine : rendered.split("\\R", -1)) {
                String line = rawLine.length() <= MAX_LIVE_TOOL_LINE_CHARS
                        ? rawLine
                        : rawLine.substring(0, MAX_LIVE_TOOL_LINE_CHARS - 1) + "…";
                liveOutput.addLast(line);
                liveOutputChars += line.length();
            }
            while (liveOutput.size() > MAX_LIVE_TOOL_OUTPUT_LINES
                    || liveOutputChars > MAX_LIVE_TOOL_OUTPUT_CHARS) {
                String omitted = liveOutput.removeFirst();
                liveOutputChars -= omitted.length();
                omittedOutputLines++;
            }
            if (!managed) {
                managed = publishTypedBlock(renderBlock(), true);
                if (managed) startPending = false;
                else {
                    releasePendingStart();
                    emitLine(output);
                }
            } else {
                scheduleManagedUpdate();
            }
        }

        private synchronized void updateInput(String input) {
            if (input == null || input.isBlank() || input.equals(rawInput)) return;
            rawInput = input;
            start = renderer.renderToolCallStart(toolName, input);
            // Provider tool calls start with empty input. A managed block repaints
            // its header in place; append-only output prints the header it held
            // back. A header already printed is not repeated, and never followed by
            // the raw arguments: the completion row carries them.
            if (managed && backgroundOutputConsumer.get() == null) {
                scheduleManagedUpdate();
            } else if (backgroundOutputConsumer.get() == null && publishTypedBlock(start, true)) {
                managed = true;
                startPending = false;
            } else {
                releasePendingStart();
            }
        }

        /** Prints a header held back for its arguments before anything that belongs under it. */
        private void releasePendingStart() {
            if (!startPending) return;
            startPending = false;
            emitLine(start);
        }

        private long durationMs;

        private synchronized void complete(ToolResult completed) {
            complete(completed, 0L);
        }

        private synchronized void complete(ToolResult completed, long durationMs) {
            this.result = completed;
            this.durationMs = Math.max(0L, durationMs);
            String completedBlock = renderer.renderToolCallComplete(toolName, rawInput, completed, this.durationMs);
            if (!routeToBackground(completedBlock)) publishCompletion(completedBlock);
        }

        private synchronized void completeDenied(String reason) {
            this.deniedReason = reason == null ? "Tool denied" : reason;
            this.terminalHeader = renderer.renderToolCallDenied(toolName, reason);
            if (!routeToBackground(terminalHeader)) publishCompletion(terminalHeader);
        }

        private boolean routeToBackground(String output) {
            if (backgroundOutputConsumer.get() == null) return false;
            if (managed && !backgroundMarkerPublished) {
                publishBlock(start + "\n" + renderer.dim("  ↳ continued in background"), false);
                backgroundMarkerPublished = true;
                managed = false;
            }
            emitLine(output);
            return true;
        }

        private void scheduleManagedUpdate() {
            if (!managed || updateScheduled) return;
            updateScheduled = true;
            CompletableFuture.delayedExecutor(
                    LIVE_TOOL_FRAME_DELAY_MS, TimeUnit.MILLISECONDS)
                    .execute(sessionContext.wrap(this::publishManagedUpdate));
        }

        private synchronized void publishManagedUpdate() {
            updateScheduled = false;
            if (managed && backgroundOutputConsumer.get() == null) {
                managed = publishBlock(renderBlock());
            }
        }

        private void publishCompletion(String appendOnlyRendering) {
            if (managed) {
                managed = publishBlock(renderBlock());
            } else {
                managed = publishTypedBlock(renderBlock(), false);
            }
            if (!managed) emitLine(appendOnlyRendering);
        }

        private void retainOutput(String output) {
            String plain = TerminalRenderer.printableToolOutput(output);
            int remaining = ChatDisplayBlock.MAX_SECTION_CHARS - retainedOutput.length();
            // Tool callbacks are transcript lines, not model token deltas.
            if (!retainedOutput.isEmpty() && remaining > 0) {
                retainedOutput.append('\n');
                remaining--;
            }
            int count = Math.min(remaining, plain.length());
            if (count > 0 && count < plain.length()
                    && Character.isHighSurrogate(plain.charAt(count - 1))) count--;
            retainedOutput.append(plain, 0, count);
            omittedOutputChars += plain.length() - count;
        }

        private boolean publishBlock(String classic) {
            return publishBlock(classic, result == null && terminalHeader == null);
        }

        private boolean publishBlock(String classic, boolean running) {
            return publishTypedBlock(classic, running)
                    || ChatCompleter.upsertTranscriptBlock(key, classic);
        }

        private boolean publishTypedBlock(String classic, boolean running) {
            ToolResult displayResult = deniedReason == null ? result : ToolResult.error(deniedReason);
            String live = retainedOutput.toString();
            if (omittedOutputChars > 0) {
                live = ChatDisplayBlock.boundedPlainText(live,
                        ChatDisplayBlock.MAX_SECTION_CHARS - 100)
                        + "\n… (" + omittedOutputChars + " live output chars omitted)";
            }
            String summary = result != null
                    ? renderer.renderToolCallSummary(toolName, rawInput, result, durationMs)
                    : terminalHeader != null ? terminalHeader : start;
            String kind = TerminalRenderer.isTodoTool(toolName) ? "todos" : "tool";
            ChatDisplayBlock block = new ChatDisplayBlock(key, kind, toolName, summary, classic,
                    TerminalRenderer.isMonitoredActivityTool(toolName) ? List.of()
                            : renderer.renderToolDisplaySections(toolName, rawInput, displayResult, live,
                                    ChatDisplayBlock.MAX_SECTION_CHARS),
                    displayResult != null && displayResult.isError(), running);
            return ChatCompleter.upsertDisplayBlock(block);
        }

        private String renderBlock() {
            String header = terminalHeader != null
                    ? terminalHeader
                    : result != null
                            ? renderer.renderToolCallSummary(toolName, rawInput, result, durationMs)
                            : start;
            if (TerminalRenderer.isMonitoredActivityTool(toolName)) return header;
            StringBuilder block = new StringBuilder(header);
            if (omittedOutputLines > 0) {
                block.append('\n').append(renderer.renderToolOutput(
                        "… (" + omittedOutputLines + " earlier output lines omitted)"));
            }
            for (String line : liveOutput) block.append('\n').append(line);
            if (result != null) {
                String detail = renderer.renderToolResultDetail(toolName, rawInput, result);
                if (!detail.isBlank()) block.append('\n').append(detail);
            }
            return block.toString();
        }
    }

    /**
     * A provider-side tool result. Claude Code hands the model a Kompile MCP tool's
     * structured result serialized as JSON; reading it back into title, output and
     * metadata renders it like the same tool run locally instead of as that JSON.
     */
    private ToolResult providerToolResult(boolean agenticProvider, boolean agyCliRoute,
                                          String toolName, String output, boolean error) {
        String text = output == null ? "" : output;
        // Claude's MCP tools are named mcp__<server>__<tool>, OpenCode's are kompile_<tool>,
        // and Antigravity's are mcp_kompile_<tool> (or bare inner names unwrapped from
        // call_mcp_tool). All return the raw structured tool JSON as text when present.
        if (agenticProvider && toolName != null
                && (toolName.startsWith("mcp__") || toolName.startsWith("kompile_")
                        || toolName.startsWith("mcp_kompile_") || agyCliRoute)) {
            ToolResult structured =
                    McpToolResultSerializer.fromStructuredContentText(objectMapper, text, error);
            if (structured != null) return structured;
        }
        return error ? ToolResult.error(text) : ToolResult.success(text);
    }

    /** A streamed provider tool call opens with no arguments; they follow as input deltas. */
    private static boolean isEmptyToolInput(String input) {
        return input == null || input.isBlank() || input.strip().equals("{}");
    }

    private void notifyToolStart(ToolCallRequest call, String rawInput) {
        ToolActivityListener listener = toolActivityListener;
        if (listener == null) return;
        try {
            listener.onToolStart(call.id, call.name, rawInput);
        } catch (RuntimeException ignored) {
            // A status-panel failure must not hide the inline transcript event.
        }
    }

    private ai.kompile.cli.main.chat.tools.DurableToolResultStore exactToolArchive() {
        return new ai.kompile.cli.main.chat.tools.DurableToolResultStore(
                ai.kompile.cli.common.KompileHome.homeDirectory().toPath().resolve("conversations"));
    }

    private CompactionService.ToolOutcome captureToolOutcome(ToolCallRequest call, ToolResult rawResult) {
        String name = TerminalRenderer.stripMcpPrefix(call.name);
        String executed = call.arguments == null ? "{}" : call.arguments.toString();
        boolean terminal = java.util.Set.of("read", "write", "edit", "edit_batch", "edit_patch", "patch",
                "list", "glob", "grep", "grep_batch", "webfetch", "websearch", "fetch_result",
                "fetch_result_batch", "file_context").contains(name);
        if ("bash".equals(name)) terminal = rawResult.getMetadata() != null
                && rawResult.getMetadata().get("exitCode") instanceof Number code && code.intValue() >= 0;
        if (rawResult.getMetadata() != null && (Boolean.TRUE.equals(rawResult.getMetadata().get("timedOut"))
                || Boolean.TRUE.equals(rawResult.getMetadata().get("aborted"))
                || Boolean.TRUE.equals(rawResult.getMetadata().get("background"))
                || Boolean.TRUE.equals(rawResult.getMetadata().get("detached")))) terminal = false;
        if (call.arguments != null && call.arguments.path("background").asBoolean(false)) terminal = false;
        if (!terminal) return new CompactionService.ToolOutcome(rawResult.isError(), false, executed, null, null, 0);
        String raw = rawResult.getOutput() == null ? "" : rawResult.getOutput();
        String digest = ai.kompile.cli.main.chat.context.ReviewedContextRetirement.sha256(raw);
        try {
            var archive = exactToolArchive();
            String handle = archive.store(conversationSessionId, call.name, raw,
                    java.util.Map.of("callId", call.id, "error", rawResult.isError()));
            if (archive.verify(handle, digest, raw.length())) {
                Integer exitCode = rawResult.getMetadata() != null
                        && rawResult.getMetadata().get("exitCode") instanceof Number code ? code.intValue() : null;
                boolean truncated = rawResult.getMetadata() != null
                        && Boolean.TRUE.equals(rawResult.getMetadata().get("truncated"));
                return new CompactionService.ToolOutcome(rawResult.isError(), true, executed, handle, digest,
                        raw.length(), exitCode, truncated);
            }
        } catch (Exception unavailable) { /* Missing archival proof blocks retirement, never normal tool delivery. */ }
        return new CompactionService.ToolOutcome(rawResult.isError(), false, executed, null, null, 0);
    }

    private void recordToolDetails(ToolContext toolContext, ToolCallRequest call, ToolResult result, ToolResult rawResult,
                                   long durationMs, ToolUsageAccounting.Invocation usage,
                                   ToolCallUsage.ExecutionOutcome outcome) {
        try {
            // The catalog row and the usage record share one id, so a call's detail view
            // finds the tokens charged to it.
            ToolCallIndex.getInstance().recordWithDetails(toolContext.getSessionId(), call.name,
                    call.arguments != null ? call.arguments.toString() : "{}",
                    toolContext.getAgent() != null ? toolContext.getAgent().getName() : "kompile-agent",
                    "local-chat", result.isError(), durationMs,
                    toolContext.getWorkingDirectory() != null ? toolContext.getWorkingDirectory().toString() : null,
                    call.id, result, rawResult, usage == null ? null : usage.invocationId());
        } catch (RuntimeException ignored) {
            // Optional diagnostic persistence must not turn a completed tool into a failure.
        }
        if (usage != null) {
            var finalized = usage.finish(result, rawResult, outcome);
            if (sessionMetrics != null) {
                if (finalized != null && finalized.payloadMeasurement() != null
                        && finalized.payloadMeasurement().isMeasured()) {
                    sessionMetrics.recordToolPayloadTokens(finalized.payloadMeasurement().tokens(), true);
                } else {
                    sessionMetrics.recordToolPayloadTokens(0, false);
                }
            }
        }
    }

    /** Display observers are not execution gates, including on native-provider paths. */
    private void notifyToolActivity(Consumer<ToolActivityListener> notification) {
        ToolActivityListener listener = toolActivityListener;
        if (listener == null) return;
        try {
            notification.accept(listener);
        } catch (RuntimeException ignored) {
            // Rendering/transport failure must not stop real work or leak stream state.
        }
    }

    private void notifyToolComplete(ToolCallRequest call, String rawInput, ToolResult result) {
        ToolActivityListener listener = toolActivityListener;
        if (listener == null) return;
        try {
            listener.onToolComplete(call.id, call.name, rawInput, result);
        } catch (RuntimeException ignored) {
            // A status-panel failure must not hide the inline transcript event.
        }
    }

    private void notifyToolDenied(ToolCallRequest call, String rawInput, String reason) {
        ToolActivityListener listener = toolActivityListener;
        if (listener == null) return;
        try {
            listener.onToolDenied(call.id, call.name, rawInput, reason);
        } catch (RuntimeException ignored) {
            // A status-panel failure must not hide the inline transcript event.
        }
    }

    private void emitToolDenied(ToolCallRequest call, String rawInput, String reason) {
        if (!publishToolDenied(call, rawInput, reason)) {
            emitLine(renderer.renderToolCallDenied(call.name, reason));
        }
    }

    private boolean publishToolDenied(ToolCallRequest call, String rawInput, String reason) {
        String classic = renderer.renderToolCallDenied(call.name, reason);
        String key = "tool:" + conversationSessionId + ":"
                + transcriptBlockSequence.incrementAndGet() + ":" + call.id;
        ChatDisplayBlock block = new ChatDisplayBlock(key, "tool", call.name, classic, classic,
                renderer.renderToolDisplaySections(call.name, rawInput, ToolResult.error(reason), "",
                        ChatDisplayBlock.MAX_SECTION_CHARS), true, false);
        return publishForegroundBlock(block);
    }

    /** Detaching a tool does not transfer its output back to the foreground UI. */
    private boolean publishForegroundBlock(ChatDisplayBlock block) {
        return backgroundOutputConsumer.get() == null && ChatCompleter.upsertDisplayBlock(block);
    }

    private void renderSidePanelUpdate(boolean force) {
        if (sidePanelManager == null) {
            return;
        }
        SidePanelManager.Snapshot snapshot = sidePanelManager.snapshot();
        if (!force && snapshot.version() == lastRenderedSidePanelVersion) {
            return;
        }
        lastRenderedSidePanelVersion = snapshot.version();

        String key = "custom:side-panel:" + conversationSessionId;
        if (!snapshot.visible()) {
            // Empty custom snapshot is the host's remove/hide-card contract.
            if (!publishForegroundBlock(new ChatDisplayBlock(key, "custom", "", "", "",
                    List.of(), false, false))) emitLine(renderer.dim("  Side panel hidden"));
            return;
        }

        String title = snapshot.title() != null && !snapshot.title().isBlank()
                ? snapshot.title() : "Side Panel";
        String content = boundedSidePanelContent(snapshot.content());
        String classic = asciiRenderer.panel(title, content);
        ChatDisplayBlock block = new ChatDisplayBlock(key, "custom", "", title, classic,
                List.of(new ChatDisplayBlock.Section("body", "custom", title, snapshot.content(),
                        asciiRenderer.renderMarkdown(ChatDisplayBlock.boundedPlainText(snapshot.content(), ChatDisplayBlock.MAX_SECTION_CHARS)))),
                false, false);
        if (!publishForegroundBlock(block)) emitLine(classic);
    }

    private String boundedSidePanelContent(String content) {
        if (content == null || content.isBlank()) {
            return renderer.dim("(empty)");
        }

        String[] lines = content.split("\\R", -1);
        StringBuilder body = new StringBuilder();
        int maxLines = Math.min(lines.length, 18);
        for (int i = 0; i < maxLines; i++) {
            if (i > 0) body.append('\n');
            body.append(TerminalRenderer.truncatePreview(lines[i], 100));
        }
        if (lines.length > maxLines) {
            body.append('\n').append(renderer.dim("... "))
                    .append(lines.length - maxLines)
                    .append(renderer.dim(" more lines"));
        }
        return body.toString();
    }

    // ========================================================================
    // Direct LLM mode (no server)
    // ========================================================================

    private StreamResult streamDirectTurn(String message, String systemPrompt,
                                           ArrayNode toolDefs, List<ToolCallResult> toolResults,
                                           String modelOverride,
                                           List<AttachmentInput> attachments,
                                           LoopDetector loopDetector) {
        refreshNativeCompactionTrigger();
        StreamResult result = new StreamResult();
        long requestReceiptTurn = deflectionReceiptTurn.get();

        // Convert tool results to DirectLlmClient format
        List<ToolCallResultInput> directToolResults = null;
        if (toolResults != null && !toolResults.isEmpty()) {
            boolean visionExplicitlyDisabled = Boolean.FALSE.equals(imageInputSupport().orElse(null));
            directToolResults = new ArrayList<>();
            for (ToolCallResult tr : toolResults) {
                List<AttachmentInput> trAttachments = tr.attachments;
                String trOutput = tr.output;
                if (visionExplicitlyDisabled && trAttachments != null && !trAttachments.isEmpty()) {
                    StringBuilder omitted = new StringBuilder(trOutput == null ? "" : trOutput);
                    for (AttachmentInput att : trAttachments) {
                        if (att != null && att.isImage()) {
                            if (!omitted.isEmpty()) omitted.append('\n');
                            omitted.append("[Image omitted: active model does not support vision; path=")
                                    .append(att.path() == null ? "inline" : att.path()).append(']');
                        }
                    }
                    trOutput = omitted.toString();
                    trAttachments = List.of();
                }
                directToolResults.add(new ToolCallResultInput(
                        tr.callId, tr.toolName, trOutput, tr.isError, trAttachments));
            }
        }

        long projectedInputTokens = projectedRequestInputTokens(
                projectedInputTokens(null), message, systemPrompt, toolDefs,
                directToolResults, modelOverride, attachments);
        if (!isCancelled() && compactionService.needsCompaction(projectedInputTokens)) {
            // A wholesale checkpoint is legal only at a completed-turn boundary.
            // Mid-exchange, shrink provider bodies in place, preserving call/result
            // identifiers and the canonical ledger. Use this actual pending request
            // so duplicate memory alone cannot silently truncate older context.
            directLlmClient.compactToolHistory(8, CompactionService::summarizeToolResultContent);
        }

        StreamingMarkdownRenderer markdownRenderer =
                presentationMarkdownRenderer();
        java.util.function.Consumer<String> previousConsumer = directLlmClient.getOutputConsumer();
        java.util.function.Consumer<String> previousThinkingConsumer = directLlmClient.getThinkingConsumer();
        java.util.function.Consumer<ConnectivityEvent> previousConnectivityConsumer =
                directLlmClient.getConnectivityEventConsumer();
        ProviderActivityListener previousProviderActivityListener =
                directLlmClient.getProviderActivityListener();
        BooleanSupplier previousCancellationCheck = directLlmClient.getCancellationCheck();
        boolean claudeCliRoute = directLlmClient.getChatConfig().isClaudeCliNative();
        // The usage this chat journals and prices: a Claude Code CLI route is claude-code, else kompile.
        if (sessionMetrics != null) {
            sessionMetrics.setUsageSource(claudeCliRoute ? "claude-code" : "kompile");
            sampleQuota(directLlmClient.getChatConfig(), false);
        }
        // Rich provider-activity surfaces (thinking rendering, tool transcript
        // blocks, foreground tool states) work for any lane that emits the tool
        // and thinking callbacks; today that is Claude Code and OpenCode's
        // native turn bus, not the plain HTTP streaming routes.
        boolean openCodeRoute = directLlmClient.getChatConfig().isOpenCodeNative();
        // The agy (Gemini OAuth) native route streams tool and thinking callbacks
        // like the other native lanes; without the rich surfaces its long agentic
        // turns show nothing between "Thinking" and the answer, which reads as a
        // dead TUI.
        boolean agyCliRoute = directLlmClient.getChatConfig().isAgyCliNative();
        boolean providerRichActivity = claudeCliRoute || openCodeRoute || agyCliRoute;
        String providerWaitingLabel = claudeCliRoute ? "Waiting for Claude response"
                : openCodeRoute ? "Responding"
                : agyCliRoute ? "Waiting for agy response" : null;
        DirectLlmClient.StreamResult directResult = null;
        AtomicBoolean reconnecting = new AtomicBoolean();
        AtomicReference<CompactionProgressIndicator> providerCompaction = new AtomicReference<>();
        AtomicLong providerContextInput = new AtomicLong(lastReportedInputTokens);
        // Line-buffered reasoning rendering: word-sized deltas coalesce into
        // complete transcript lines instead of one fragmented line per delta.
        TextTranscriptBurst thinkingBlock = new TextTranscriptBurst("thinking");
        ThinkingStreamRenderer thinkingRenderer =
                new ThinkingStreamRenderer(thinkingBlock::rendered, asciiRenderer.getTerminalRenderer());
        Map<String, ToolTranscriptBlock> providerToolBlocks = new HashMap<>();
        Map<String, String> providerToolInputs = new HashMap<>();
        Map<String, String> providerToolNames = new LinkedHashMap<>();
        // Model requests of the agent loop the provider runs for this call.
        AtomicInteger providerSteps = new AtomicInteger();
        // Live usage is per-call. Reconcile the final result against these deltas
        // rather than counting both the callbacks and the completed turn total.
        AtomicLong reportedInput = new AtomicLong();
        AtomicLong reportedOutput = new AtomicLong();
        AtomicLong reportedCacheRead = new AtomicLong();
        AtomicLong reportedCacheCreation = new AtomicLong();
        // Claude Code output usage, which replaced the foreground estimate as it arrived.
        AtomicLong liveOutput = new AtomicLong();
        ForegroundRequestProgress requestProgress = foregroundProgress;
        long progressSequence = requestProgress == null ? -1 : requestProgress.sequence();
        final AtomicLong firstTokenNs = new AtomicLong(-1L);
        final AtomicLong firstThinkingNs = new AtomicLong(-1L);
        final AtomicLong lastThinkingNs = new AtomicLong(-1L);
        final AtomicLong firstAnswerNs = new AtomicLong(-1L);
        directLlmClient.setOutputConsumer(sessionContext.wrapConsumer(chunk -> {
            if (chunk != null && !chunk.isEmpty()) {
                long nowNs = System.nanoTime();
                firstTokenNs.compareAndSet(-1L, nowNs);
                firstAnswerNs.compareAndSet(-1L, nowNs);
            }
            fireFirstOutput();
            reconnecting.set(false);
            setForegroundActivity("Responding");
            markTurnThinkingBoundary();
            if (requestProgress != null) requestProgress.recordTextDelta(progressSequence, chunk);
            String liveId = activeLiveSessionId;
            if (liveId != null && chunk != null && !chunk.isEmpty()) {
                CliLiveEventLog.chunk(liveConversationsDir, liveId, chunk);
            }
            thinkingRenderer.flush();
            thinkingBlock.finish();
            String shown = responseHold.offer(chunk, holdingResponse());
            if (shown != null) markdownRenderer.accept(shown);
        }));
        directLlmClient.setThinkingConsumer(sessionContext.wrapConsumer(chunk -> {
            if (chunk == null || chunk.isEmpty()) return;
            long nowNs = System.nanoTime();
            firstTokenNs.compareAndSet(-1L, nowNs);
            firstThinkingNs.compareAndSet(-1L, nowNs);
            lastThinkingNs.set(nowNs);
            setForegroundActivity("Thinking");
            appendTurnThinking(chunk);
            if (requestProgress != null) requestProgress.recordTextDelta(progressSequence, chunk);
            String liveId = activeLiveSessionId;
            if (liveId != null) {
                CliLiveEventLog.thinking(liveConversationsDir, liveId, chunk);
            }
            ((PresentationMarkdownRenderer) markdownRenderer).boundary();
            thinkingBlock.appendRaw(chunk);
            thinkingRenderer.accept(chunk);
            thinkingBlock.publish(true, thinkingRenderer.pendingLinePreview());
        }));
        directLlmClient.setConnectivityEventConsumer(sessionContext.wrapConsumer(event -> {
            markdownRenderer.flush();
            reconnecting.set(true);
            // Retry state is transient, not a permanent transcript notification.
            String warning = "Reconnecting " + event.provider() + " · "
                    + event.attempt() + "/" + event.maxAttempts()
                    + " in " + event.delay().toMillis() + " ms (" + event.reason() + ")";
            if (!ChatCompleter.showAlert(warning)) setForegroundActivity(warning);
        }));
        if (providerWaitingLabel != null) setForegroundActivity(providerWaitingLabel);
        directLlmClient.setCancellationCheck(() -> loopDetector.isTerminated() || isCancelled()
                || (previousCancellationCheck != null && previousCancellationCheck.getAsBoolean()));
        directLlmClient.setProviderActivityListener(
                new ProviderActivityListener() {
                    @Override
                    public void onActivity(String label) {
                        sessionContext.wrap(() -> {
                            if (providerRichActivity) {
                                reconnecting.set(false);
                                setForegroundActivity(label);
                            }
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onActivity(label);
                            }
                        }).run();
                    }

                    @Override
                    public void onToolProgress(String callId, String name, long elapsedMillis) {
                        sessionContext.wrap(() -> {
                            // Ignore late heartbeats for already-completed/backgrounded calls.
                            if (providerRichActivity && providerToolNames.containsKey(callId)) {
                                setForegroundActivity("Running: " + TerminalRenderer.summarizeToolCall(
                                        name, providerToolInputs.get(callId), 72)
                                        + " · tool " + elapsedMillis / 1000 + "s");
                            }
                            // Claude's heartbeat is the only signal during a silent call;
                            // without it the pane row's elapsed time freezes until completion.
                            if (providerToolNames.containsKey(callId)) {
                                notifyToolActivity(listener -> listener.onToolProgress(callId, name, elapsedMillis));
                            }
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onToolProgress(callId, name, elapsedMillis);
                            }
                        }).run();
                    }

                    @Override
                    public void onToolStart(String callId, String name, String input) {
                        sessionContext.wrap(() -> {
                            if (reconnecting.getAndSet(false)) setForegroundActivity("Thinking");
                            // Text before the turn's memory call is never shown; the agent
                            // says it again once memory has run.
                            responseHold.beforeTool();
                            if (providerRichActivity) {
                                ((PresentationMarkdownRenderer) markdownRenderer).boundary();
                                thinkingRenderer.flush();
                                thinkingBlock.finish();
                                fireFirstOutput();
                                setForegroundActivity((isEmptyToolInput(input) ? "Preparing tool: " : "Running: ")
                                        + TerminalRenderer.summarizeToolCall(name, input, 96));
                                ToolTranscriptBlock existing = providerToolBlocks.get(callId);
                                String key = existing != null ? existing.key : "provider-tool:" + conversationSessionId + ":"
                                        + transcriptBlockSequence.incrementAndGet() + ":" + callId;
                                providerToolBlocks.put(callId, new ToolTranscriptBlock(
                                        key, name, input, isEmptyToolInput(input)));
                                // Only Claude's native runner tracks backgrounded
                                // calls; OpenCode runs its tools sequentially.
                                if (claudeCliRoute) trackClaudeBackgroundableCall(callId, name, true);
                            }
                            providerToolInputs.put(callId, input == null ? "" : input);
                            providerToolNames.put(callId, name);
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onToolStart(callId, name, input);
                            }
                            notifyToolActivity(listener -> listener.onToolStart(callId, name, input));
                        }).run();
                    }

                    @Override
                    public void onToolInput(String callId, String name, String input) {
                        sessionContext.wrap(() -> {
                            providerToolInputs.put(callId, input == null ? "" : input);
                            if (name != null && !name.isBlank()) {
                                String prev = providerToolNames.get(callId);
                                if (prev == null || prev.isBlank() || "tool".equals(prev)
                                        || "call_mcp_tool".equalsIgnoreCase(prev)) {
                                    providerToolNames.put(callId, name);
                                }
                            }
                            String effectiveName = providerToolNames.getOrDefault(callId, name);
                            if (providerRichActivity) {
                                setForegroundActivity("Running: "
                                        + TerminalRenderer.summarizeToolCall(effectiveName, input, 96));
                                ToolTranscriptBlock block = providerToolBlocks.get(callId);
                                if (block != null) block.updateInput(input);
                            }
                            ProviderActivityListener previous =
                                    previousProviderActivityListener;
                            if (previous != null) previous.onToolInput(callId, effectiveName, input);
                            notifyToolActivity(listener -> listener.onToolInput(callId, effectiveName, input));
                        }).run();
                    }

                    @Override
                    public void onToolOutput(String callId, String name, String output) {
                        sessionContext.wrap(() -> {
                            if (providerRichActivity) {
                                ToolTranscriptBlock block = providerToolBlocks.get(callId);
                                if (block != null && output != null && !output.isEmpty()) {
                                    block.appendOutput(output);
                                }
                            }
                            ProviderActivityListener previous =
                                    previousProviderActivityListener;
                            if (previous != null) previous.onToolOutput(callId, name, output);
                            notifyToolActivity(listener -> listener.onToolOutput(callId, name,
                                    providerToolInputs.getOrDefault(callId, ""), output));
                        }).run();
                    }

                    @Override
                    public void onToolInputDelta(String delta) {
                        sessionContext.wrap(() -> {
                            // Tool arguments are output; estimated until usage settles them.
                            if (requestProgress != null) requestProgress.recordTextDelta(progressSequence, delta);
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onToolInputDelta(delta);
                            }
                        }).run();
                    }

                    @Override
                    public void onToolComplete(String callId, String name, String output,
                                               int exitCode, boolean error) {
                        sessionContext.wrap(() -> {
                            String rawInput = providerToolInputs.remove(callId);
                            LoopDetector.Verdict loopVerdict = loopDetector.afterProviderToolResult(
                                    name, rawInput, output, error);
                            if (loopVerdict.action() == LoopDetector.Action.WARN) {
                                emitLine(renderer.yellow(loopVerdict.notice()));
                            }
                            if (rawInput == null) rawInput = "";
                            String toolName = providerToolNames.remove(callId);
                            if (toolName == null || toolName.isBlank()) toolName = name;
                            recordDeflectionReceipt(toolName, rawInput, requestReceiptTurn, !error && exitCode == 0);
                            failedEditTracker.observeToolOutcome(
                                    toolName, rawInput, output, error || exitCode != 0, workingDirectory);
                            if (providerRichActivity) {
                                ((PresentationMarkdownRenderer) markdownRenderer).boundary();
                                thinkingRenderer.flush();
                                thinkingBlock.finish();
                                if (claudeCliRoute) trackClaudeBackgroundableCall(callId, name, false);
                            }
                            ToolTranscriptBlock block = providerRichActivity
                                    ? providerToolBlocks.remove(callId) : null;
                            ToolResult providerResult =
                                    providerToolResult(providerRichActivity, agyCliRoute, toolName, output, error);
                            // The provider ran this tool: it counts like a tool Kompile runs.
                            ChatSessionMetrics toolMetrics = sessionMetrics;
                            if (toolMetrics != null) {
                                toolMetrics.recordToolCall(
                                        toolName == null || toolName.isBlank() ? "unknown" : toolName,
                                        providerResult.isError(), 0);
                            }
                            if (providerRichActivity) {
                                if (block == null) {
                                    block = new ToolTranscriptBlock(
                                            "provider-tool:" + conversationSessionId + ":"
                                                    + transcriptBlockSequence.incrementAndGet() + ":" + callId,
                                            toolName, rawInput);
                                } else {
                                    block.updateInput(rawInput);
                                }
                                block.complete(providerResult);
                                // The tool is done even if the provider takes a
                                // long time to start its next request. Keep other
                                // concurrent calls visible.
                                String pending = providerToolNames.keySet().stream().findFirst().orElse(null);
                                setForegroundActivity(pending == null ? providerWaitingLabel
                                        : "Running: " + TerminalRenderer.summarizeToolCall(
                                                providerToolNames.get(pending), providerToolInputs.get(pending), 96));
                            }
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onToolComplete(
                                        callId, toolName, output, exitCode, error);
                            }
                            String completedName = toolName;
                            String completedInput = rawInput;
                            notifyToolActivity(listener -> listener.onToolComplete(
                                    callId, completedName, completedInput, providerResult));
                        }).run();
                    }

                    @Override
                    public void onContextUsage(long inputTokens) {
                        sessionContext.wrap(() -> {
                            providerContextInput.set(Math.max(0L, inputTokens));
                            if (sessionMetrics != null) sessionMetrics.recordContextInputTokens(inputTokens);
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onContextUsage(inputTokens);
                            }
                        }).run();
                    }

                    @Override
                    public void onModelLimits(int window, int maxOutputTokens) {
                        sessionContext.wrap(() -> {
                            if (claudeCliRoute || agyCliRoute) {
                                // DirectLlmClient has cached the raw model report. Re-resolve
                                // the working budget and mark the footer window non-provisional.
                                refreshCompactionBudget(activeAgentConfig());
                            } else if (sessionMetrics != null) {
                                sessionMetrics.recordContextWindow(contextDisplayModelKey(), window);
                            }
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onModelLimits(window, maxOutputTokens);
                            }
                        }).run();
                    }

                    @Override
                    public void onCacheWriteTtl(long cacheWrite5m, long cacheWrite1h) {
                        if (sessionMetrics != null) sessionMetrics.recordCacheWriteTtl(cacheWrite5m, cacheWrite1h);
                        if (previousProviderActivityListener != null) {
                            previousProviderActivityListener.onCacheWriteTtl(cacheWrite5m, cacheWrite1h);
                        }
                    }

                    @Override
                    public void onVendorCost(double usd) {
                        if (sessionMetrics != null) sessionMetrics.recordVendorCost(usd);
                        if (previousProviderActivityListener != null) {
                            previousProviderActivityListener.onVendorCost(usd);
                        }
                    }

                    @Override
                    public void onPlanCharge(String billingSource, Double planAllowanceUsd) {
                        if (sessionMetrics != null) sessionMetrics.recordPlanCharge(billingSource, planAllowanceUsd);
                        if (previousProviderActivityListener != null) {
                            previousProviderActivityListener.onPlanCharge(billingSource, planAllowanceUsd);
                        }
                    }

                    @Override
                    public void onUsageAccount(String account) {
                        if (sessionMetrics != null) sessionMetrics.setUsageAccount(account);
                        if (previousProviderActivityListener != null) {
                            previousProviderActivityListener.onUsageAccount(account);
                        }
                    }

                    @Override
                    public void onServedModel(String model) {
                        if (sessionMetrics != null) sessionMetrics.setServedModel(model);
                        if (previousProviderActivityListener != null) {
                            previousProviderActivityListener.onServedModel(model);
                        }
                    }

                    @Override
                    public void onTokenUsage(long input, long output,
                                             long cacheRead, long cacheCreation) {
                        sessionContext.wrap(() -> {
                            reportedInput.addAndGet(Math.max(0, input));
                            reportedOutput.addAndGet(Math.max(0, output));
                            reportedCacheRead.addAndGet(Math.max(0, cacheRead));
                            reportedCacheCreation.addAndGet(Math.max(0, cacheCreation));
                            if (sessionMetrics != null) {
                                sessionMetrics.recordTokenUsage(input, output, cacheRead, cacheCreation);
                            }
                            // Claude Code reports each request's output as the request
                            // runs, counted once, so it replaces that request's estimate
                            // at once. Other routes' callbacks can be incomplete snapshots
                            // or precede REST fallback text; they settle at return below.
                            if (claudeCliRoute && requestProgress != null && output > 0) {
                                requestProgress.recordExactOutput(progressSequence, output);
                                liveOutput.addAndGet(output);
                            }
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onTokenUsage(
                                        input, output, cacheRead, cacheCreation);
                            }
                        }).run();
                    }

                    @Override
                    public void onNotice(String notice) {
                        sessionContext.wrap(() -> {
                            // Close partial prose before the provider message in every
                            // output mode, not just when a typed sink is installed.
                            markdownRenderer.flush();
                            thinkingRenderer.flush();
                            thinkingBlock.finish();
                            if (notice != null && !notice.isBlank()) {
                                fireFirstOutput();
                                String label = claudeCliRoute ? "[Claude] "
                                        : openCodeRoute ? "[OpenCode] " : "";
                                emitProviderMessage(renderer.dim(label + notice), false);
                            }
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onNotice(notice);
                            }
                        }).run();
                    }

                    @Override
                    public void onCompactionStarted() {
                        sessionContext.wrap(() -> {
                            if (providerCompaction.get() == null && backgroundOutputConsumer.get() == null) {
                                markdownRenderer.flush();
                                thinkingRenderer.flush();
                                thinkingBlock.finish();
                                fireFirstOutput();
                                providerCompaction.set(CompactionProgressIndicator.startProvider(
                                        "compact:provider:" + conversationSessionId + ":"
                                                + transcriptBlockSequence.incrementAndGet(),
                                        renderer, "Claude Code", providerContextInput.get(),
                                        AgenticChatLoop.this::emitLine, AgenticChatLoop.this::setForegroundActivity));
                            }
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onCompactionStarted();
                            }
                        }).run();
                    }

                    @Override
                    public void onCompactionSkipped(String detail) {
                        sessionContext.wrap(() -> {
                            CompactionProgressIndicator progress = providerCompaction.getAndSet(null);
                            if (progress != null) progress.noop("Context compaction skipped"
                                    + (detail == null || detail.isBlank() ? "" : ": " + detail));
                            if (claudeCliRoute) setForegroundActivity("Waiting for Claude response");
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onCompactionSkipped(detail);
                            }
                        }).run();
                    }

                    @Override
                    public void onCompacted(String trigger, long tokensBefore) {
                        sessionContext.wrap(() -> {
                            markdownRenderer.flush();
                            thinkingRenderer.flush();
                            thinkingBlock.finish();
                            fireFirstOutput();
                            // Earlier usage measured the context the provider just
                            // compacted.
                            providerContextInput.set(0L);
                            resetReportedContextUsage();
                            if (sessionMetrics != null) sessionMetrics.recordProviderCompaction();
                            CompactionProgressIndicator progress = providerCompaction.getAndSet(null);
                            if (progress != null) progress.completeProvider(trigger, tokensBefore);
                            else emitProviderMessage(renderer.renderProviderCompactionNotice(
                                    "Claude Code", trigger, tokensBefore), false);
                            if (claudeCliRoute) setForegroundActivity("Waiting for Claude response");
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onCompacted(trigger, tokensBefore);
                            }
                        }).run();
                    }

                    @Override
                    public void onCompactionFailed(String detail) {
                        sessionContext.wrap(() -> {
                            markdownRenderer.flush();
                            thinkingRenderer.flush();
                            thinkingBlock.finish();
                            fireFirstOutput();
                            String failure = "Context compaction failed"
                                    + (detail == null || detail.isBlank() ? "" : ": " + detail);
                            CompactionProgressIndicator progress = providerCompaction.getAndSet(null);
                            if (progress != null) progress.failed(failure);
                            else emitProviderMessage(renderer.red("  ✗ " + failure), true);
                            if (claudeCliRoute) setForegroundActivity("Waiting for Claude response");
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onCompactionFailed(detail);
                            }
                        }).run();
                    }

                    @Override
                    public void onSteps(int steps) {
                        sessionContext.wrap(() -> {
                            if (steps > 0) providerSteps.addAndGet(steps);
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onSteps(steps);
                            }
                        }).run();
                    }

                    @Override
                    public void onModelEndedTurn() {
                        sessionContext.wrap(() -> {
                            // If the provider keeps the turn going (a blocking Stop hook),
                            // the held text is superseded by the answer that follows.
                            responseHold.modelEndedTurn();
                            if (previousProviderActivityListener != null) {
                                previousProviderActivityListener.onModelEndedTurn();
                            }
                        }).run();
                    }
                });
        final long llmCallStartNs = System.nanoTime();
        long llmCallEndNs = llmCallStartNs;
        try {
            directResult = directLlmClient.streamChat(message, systemPrompt, toolDefs, directToolResults, modelOverride, attachments);
            llmCallEndNs = System.nanoTime();
        } finally {
            try {
            CompactionProgressIndicator progress = providerCompaction.getAndSet(null);
            if (progress != null) progress.abandonIfActive(isCancelled()
                    ? "Context compaction interrupted" : "Claude stream ended before compaction reported a result");
            // Tool-only, empty, failed and cancelled responses may emit no text.
            if (reconnecting.getAndSet(false)) setForegroundActivity("Thinking");
            thinkingRenderer.flush();
            thinkingBlock.finish();
            // A failed or cancelled call ends the turn on whatever the agent said. Text before
            // tool calls the loop runs next precedes the memory call, so it is dropped; a final
            // answer waits for the memory mandate's verdict.
            if (directResult == null || directResult.failed || directResult.cancelled || isCancelled()) {
                String held = responseHold.release();
                if (held != null) markdownRenderer.accept(held);
            } else if (!directResult.toolCalls.isEmpty()) {
                responseHold.discard();
            }
            markdownRenderer.flush();
            // A cancelled turn ends before Claude Code reports the tools it interrupted.
            String unfinished = isCancelled() ? stopLabel
                    : "Claude stream ended before this tool reported a result.";
            for (Map.Entry<String, ToolTranscriptBlock> entry : providerToolBlocks.entrySet()) {
                String callId = entry.getKey();
                String name = providerToolNames.getOrDefault(callId, "unknown");
                String input = providerToolInputs.getOrDefault(callId, "");
                ToolResult incomplete = ToolResult.error(unfinished);
                entry.getValue().complete(incomplete);
                notifyToolActivity(listener -> listener.onToolComplete(callId, name, input, incomplete));
            }
            providerToolBlocks.clear();
            synchronized (backgroundTransferLock) {
                claudeBackgroundableCalls.clear();
            }
            notifyBackgroundEligibility();
            } finally {
            // Cleanup/display callbacks can throw too. Never leak the temporary
            // loop predicate or stream consumers into the next user turn.
            directLlmClient.setOutputConsumer(previousConsumer);
            directLlmClient.setThinkingConsumer(previousThinkingConsumer);
            directLlmClient.setConnectivityEventConsumer(previousConnectivityConsumer);
            directLlmClient.setProviderActivityListener(previousProviderActivityListener);
            directLlmClient.setCancellationCheck(previousCancellationCheck);
            }
        }

        // Some routes only return totals; others already reported live per-call
        // deltas. Retain compaction usage and any unreported remainder exactly once.
        long remainingInput = Math.max(0, directResult.inputTokens
                + directResult.compactionInputTokens - reportedInput.get());
        long remainingOutput = Math.max(0, directResult.outputTokens
                + directResult.compactionOutputTokens - reportedOutput.get());
        long remainingCacheRead = Math.max(0, directResult.cacheReadTokens
                + directResult.compactionCacheReadTokens - reportedCacheRead.get());
        long remainingCacheCreation = Math.max(0, directResult.cacheCreationTokens
                + directResult.compactionCacheCreationTokens - reportedCacheCreation.get());
        if (sessionMetrics != null && (remainingInput > 0 || remainingOutput > 0
                || remainingCacheRead > 0 || remainingCacheCreation > 0)) {
            sessionMetrics.recordTokenUsage(remainingInput, remainingOutput,
                    remainingCacheRead, remainingCacheCreation);
        }
        if (requestProgress != null) {
            boolean hasUsage = reportedInput.get() > 0 || reportedOutput.get() > 0
                    || reportedCacheRead.get() > 0 || reportedCacheCreation.get() > 0
                    || remainingInput > 0 || remainingOutput > 0
                    || remainingCacheRead > 0 || remainingCacheCreation > 0;
            // Output already settled live is not counted again.
            long output = Math.max(0, directResult.outputTokens
                    + directResult.compactionOutputTokens - liveOutput.get());
            // Failed/cancelled streams can report only message_start usage. Keep
            // the estimate as well as that lower bound, never label it exact.
            if (!hasUsage || directResult.failed || directResult.cancelled) {
                requestProgress.recordIncompleteOutput(progressSequence, output);
            } else {
                requestProgress.recordExactOutput(progressSequence, output);
            }
        }
        long contextInputTokens = directResult.contextInputTokens();
        if (contextInputTokens > 0) {
            if (sessionMetrics != null) sessionMetrics.recordContextInputTokens(contextInputTokens);
            // Cached tokens still occupy the context even though providers bill them
            // separately. Capture the matching tracked-history size so later growth
            // can be projected before the next request.
            recordReportedContextUsage(contextInputTokens, 0L);
        }

        // Emit measured per-turn latency breakdown (prefill/TTFT, thinking, decode, throughput)
        // for web harness / headless consumers. Never fabricate unmeasured values.
        ServerEventListener statsListener = serverEventListener;
        if (statsListener != null && !directResult.failed && !directResult.cancelled) {
            long totalGenMs = Math.max(0L, (llmCallEndNs - llmCallStartNs) / 1_000_000L);
            long ftNs = firstTokenNs.get();
            long prefillMs = ftNs > 0L ? Math.max(0L, (ftNs - llmCallStartNs) / 1_000_000L) : -1L;
            long decodeMs = ftNs > 0L ? Math.max(0L, (llmCallEndNs - ftNs) / 1_000_000L) : -1L;
            long firstThink = firstThinkingNs.get();
            long thinkingMs = -1L;
            if (firstThink > 0L) {
                long thinkEnd = firstAnswerNs.get() > firstThink
                        ? firstAnswerNs.get()
                        : Math.max(lastThinkingNs.get(), firstThink);
                thinkingMs = Math.max(0L, (thinkEnd - firstThink) / 1_000_000L);
            }
            long inTok = Math.max(0L, directResult.inputTokens + directResult.compactionInputTokens);
            long outTok = Math.max(0L, directResult.outputTokens + directResult.compactionOutputTokens);
            long cacheReadTok = Math.max(0L, directResult.cacheReadTokens + directResult.compactionCacheReadTokens);
            long cacheCreateTok = Math.max(0L, directResult.cacheCreationTokens + directResult.compactionCacheCreationTokens);

            ObjectNode statsNode = objectMapper.createObjectNode();
            statsNode.put("isError", false);
            statsNode.put("durationMs", totalGenMs);
            ObjectNode tm = statsNode.putObject("tokenMetrics");
            tm.put("inputTokens", inTok);
            tm.put("outputTokens", outTok);
            if (cacheReadTok > 0L) tm.put("cacheReadTokens", cacheReadTok);
            if (cacheCreateTok > 0L) tm.put("cacheCreationTokens", cacheCreateTok);
            tm.put("totalGenerationMs", totalGenMs);
            if (prefillMs >= 0L) {
                tm.put("prefillMs", prefillMs);
                if (inTok > 0L && prefillMs > 0L) {
                    tm.put("prefillTokensPerSecond", inTok * 1000.0 / prefillMs);
                }
            }
            if (thinkingMs > 0L) {
                tm.put("thinkingMs", thinkingMs);
            }
            if (decodeMs >= 0L) {
                tm.put("decodeMs", decodeMs);
            }
            if (outTok > 0L && decodeMs > 0L) {
                tm.put("tokensPerSecond", outTok * 1000.0 / decodeMs);
            } else if (outTok > 0L && totalGenMs > 0L) {
                tm.put("tokensPerSecond", outTok * 1000.0 / totalGenMs);
            }
            String effectiveModelName = modelOverride != null && !modelOverride.isBlank()
                    ? modelOverride : directLlmClient.getConfiguredModel();
            if (effectiveModelName != null && !effectiveModelName.isBlank()) {
                tm.put("model", effectiveModelName);
            }
            statsListener.onStats(statsNode);
        }

        result.text = directResult.text;
        result.cancelled = directResult.cancelled;
        result.providerSteps = providerSteps.get();
        result.failed = directResult.failed && !directResult.cancelled;
        result.contextOverflow = directResult.isContextOverflow();
        result.contextOverflowRetrySafe = directResult.canRetryAfterContextOverflow();
        result.providerFailureMessage = directResult.failureMessage;
        result.failureKind = directResult.failureKind;
        result.failureStatusCode = directResult.failureStatusCode;
        result.replaySafe = directResult.isReplaySafe();
        result.nativeCompactionSummary = directResult.nativeCompactionSummary;
        result.nativeCompactionStrategy = directResult.nativeCompactionStrategy;
        result.nativeCompactionPayload = directResult.nativeCompactionPayload;
        result.claudeNativeSession = directResult.claudeNativeSession;
        result.agyNativeSession = directResult.agyNativeSession;
        result.contextInputTokens = contextInputTokens;
        result.hasMoreOutput = directResult.hasMoreOutput;
        for (ToolCallOutput tc : directResult.toolCalls) {
            ToolCallRequest req = new ToolCallRequest();
            req.id = tc.id;
            req.name = tc.name;
            req.arguments = tc.arguments;
            result.toolCalls.add(req);
        }

        return result;
    }

    // ========================================================================
    // Server mode (kompile-app)
    // ========================================================================

    private String systemPromptForServerAgent(String systemPrompt, String serverAgent) {
        if (systemPrompt == null || systemPrompt.isEmpty()) return "";
        String normalized = serverAgent == null ? "" : serverAgent.toLowerCase(Locale.ROOT);
        if (!normalized.contains("codex") && !normalized.contains("opencode")) {
            return systemPrompt;
        }
        String projectPrompt = projectChatContext.renderSystemPrompt();
        return projectPrompt.isBlank()
                ? systemPrompt
                : systemPrompt.replace(projectPrompt, projectChatContext.renderSkillsPrompt());
    }

    private StreamResult streamServerTurn(String message, String sessionId, String serverAgent,
                                          boolean ragEnabled, String systemPrompt,
                                          ArrayNode toolDefs, List<ToolCallResult> toolResults) {
        ProviderConnectivityPolicy policy = ProviderConnectivityPolicy.forProvider("kompile");
        StreamResult merged = null;
        for (int attempt = 1; attempt <= policy.maxAttempts(); attempt++) {
            // A mid-stream close keeps the partial answer and asks the server agent to
            // continue from it; a pre-stream failure resends the original request.
            String attemptMessage = merged != null && !merged.text.isEmpty()
                    ? continuationMessage(message, merged.text) : message;
            StreamResult result = streamServerTurnAttempt(
                    attemptMessage, sessionId, serverAgent, ragEnabled, systemPrompt,
                    toolDefs, toolResults, policy);
            if (merged != null) {
                // Prior attempts' partial output was already rendered to the terminal;
                // keep it as the answer prefix so the continuation appends, not restarts.
                result.text = merged.text + result.text;
            }
            merged = result;
            if (result.terminalError != null && !result.terminalError.isBlank()) {
                // The server relayed a terminal error event. Transport-shaped failures
                // ("Connection Error: Connection Closed" and similar) are the same
                // transient drop the mid-stream path already recovers from: reconnect
                // with the same bounded budget instead of ending the conversation.
                boolean transientDrop = policy.isRetryableFailure(
                        new IOException(result.terminalError));
                if (transientDrop && !isCancelled()) {
                    if (!merged.toolCalls.isEmpty()) {
                        // Calls arrived before the error: they never executed, so surface
                        // them for normal execution instead of replaying the request.
                        result.terminalError = null;
                        return merged;
                    }
                    if (attempt < policy.maxAttempts()) {
                        Duration delay = policy.retryDelay(attempt, result.connectivityHeaders);
                        String warning = "Reconnecting Kompile · " + (attempt + 1) + "/"
                                + policy.maxAttempts() + " in " + delay.toMillis()
                                + " ms (" + result.terminalError + ")";
                        if (!ChatCompleter.showAlert(warning)) setForegroundActivity(warning);
                        try {
                            if (!waitForServerRetry(delay)) {
                                throw new ServerChatException(result.terminalError);
                            }
                        } finally {
                            setForegroundActivity("Thinking");
                        }
                        continue;
                    }
                    if (!merged.text.isEmpty()) {
                        // Budget exhausted with visible output: keep the partial answer,
                        // as the mid-stream path does, instead of discarding the turn.
                        emitLine(renderer.yellow("[Kompile connection error kept the partial "
                                + "answer after " + attempt + " attempts ("
                                + result.terminalError + ")]"));
                        return merged;
                    }
                }
                throw new ServerChatException(result.terminalError);
            }
            if (result.midStreamDrop && result.toolCalls.isEmpty()) {
                // No tool call arrived, so nothing executed and reconnecting cannot
                // duplicate side effects. With partial text the retry asks the server
                // agent to continue; with nothing streamed it resends the turn.
                if (attempt == policy.maxAttempts()) {
                    merged.midStreamDrop = false;
                    emitLine(renderer.yellow("[Kompile connection closed mid-response; kept the "
                            + "partial answer after " + attempt + " attempts]"));
                    return merged;
                }
                Duration delay = policy.retryDelay(attempt, result.connectivityHeaders);
                String warning = "Reconnecting Kompile · " + (attempt + 1) + "/"
                        + policy.maxAttempts() + " in " + delay.toMillis()
                        + " ms (" + (result.connectivityFailure == null
                        ? "connection closed" : result.connectivityFailure) + ")";
                if (!ChatCompleter.showAlert(warning)) setForegroundActivity(warning);
                try {
                    if (!waitForServerRetry(delay)) {
                        merged.midStreamDrop = false;
                        merged.retryableConnectivityFailure = false;
                        return merged;
                    }
                } finally {
                    setForegroundActivity("Thinking");
                }
                continue;
            }
            if (result.midStreamDrop) {
                // The stream died after complete tool_call events: those calls never
                // ran, so surface them for normal execution — replaying the request
                // would only regenerate them.
                merged.midStreamDrop = false;
                return merged;
            }
            if (!result.retryableConnectivityFailure) return merged;

            boolean replaySafe = !result.streamStarted
                    && result.text.isEmpty() && result.toolCalls.isEmpty();
            if (!replaySafe || attempt == policy.maxAttempts()) {
                String error = "[Kompile connection error: " + result.connectivityFailure + "]";
                if (!replaySafe) {
                    error += "\n[Response was not replayed because the server agent had already started.]";
                }
                emitLine(renderer.red(error));
                throw new ServerChatException(error);
            }

            Duration delay = policy.retryDelay(attempt, result.connectivityHeaders);
            String warning = "Reconnecting Kompile · " + (attempt + 1) + "/"
                    + policy.maxAttempts() + " in " + delay.toMillis()
                    + " ms (" + result.connectivityFailure + ")";
            if (!ChatCompleter.showAlert(warning)) setForegroundActivity(warning);
            try {
                if (!waitForServerRetry(delay)) {
                    result.retryableConnectivityFailure = false;
                    return merged;
                }
            } finally {
                setForegroundActivity("Thinking");
            }
        }
        throw new IllegalStateException("Unreachable server connectivity retry state");
    }

    /**
     * Continuation prompt for a response the server connection cut mid-stream: the
     * partial answer lives only in this client, so the tail rides with the nudge.
     */
    private static String continuationMessage(String original, String partialText) {
        String tail = partialText.length() > 2000
                ? "…" + partialText.substring(partialText.length() - 2000) : partialText;
        return (original == null ? "" : original)
                + "\n\n[Your previous reply was cut off by a connection drop. Continue exactly "
                + "where you stopped without repeating earlier text. The partial reply so far "
                + "was:\n" + tail + "\nIf it was already complete, reply DONE.]";
    }

    private StreamResult streamServerTurnAttempt(
            String message, String sessionId, String serverAgent,
            boolean ragEnabled, String systemPrompt,
            ArrayNode toolDefs, List<ToolCallResult> toolResults,
            ProviderConnectivityPolicy policy) {
        StreamResult result = new StreamResult();

        StreamingMarkdownRenderer markdownRenderer =
                presentationMarkdownRenderer();
        InputStream responseBody = null;
        try {
            ObjectNode request = objectMapper.createObjectNode();
            if (message != null) {
                request.put("message", message);
            }
            request.put("agentName", serverAgent);
            request.put("enableRag", ragEnabled);
            request.put("skipPermissions", true);
            request.put("timeoutSeconds", 300);
            // Agy-backed server agents need the CLI project context to create
            // prompt files and resolve their project-scoped configuration.
            if (workingDirectory != null) {
                request.put("workingDirectory", workingDirectory.toAbsolutePath().toString());
            }
            // Current Gemini CLI versions load MCP from project .gemini/settings.json
            // and reject the legacy --mcp-server flag. The crawl wrapper provisions
            // that project transport; other agents continue using server-side injection.
            boolean geminiServerAgent = serverAgent != null
                    && serverAgent.toLowerCase(Locale.ROOT).contains("gemini");
            request.put("injectMcpTools", !geminiServerAgent);

            if (toolDefs != null && toolDefs.size() > 0) {
                request.set("tools", toolDefs);
            }

            if (toolResults != null && !toolResults.isEmpty()) {
                ArrayNode resultsArray = objectMapper.createArrayNode();
                for (ToolCallResult tr : toolResults) {
                    ObjectNode trNode = objectMapper.createObjectNode();
                    trNode.put("tool_call_id", tr.callId);
                    trNode.put("name", tr.toolName);
                    trNode.put("output", tr.output);
                    trNode.put("error", tr.isError);
                    resultsArray.add(trNode);
                }
                request.set("toolResults", resultsArray);
            }

            ArrayNode restoredHistory = serverChatHistory(message);
            if (!restoredHistory.isEmpty()) {
                request.set("chatHistory", restoredHistory);
            }

            String effectiveSystemPrompt = systemPromptForServerAgent(systemPrompt, serverAgent);
            if (!effectiveSystemPrompt.isEmpty()) {
                request.put("systemPromptOverride", effectiveSystemPrompt);
            }

            String body = objectMapper.writeValueAsString(request);

            HttpRequest httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/agents/chat/stream"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .timeout(policy.requestTimeout())
                    .build();

            HttpResponse<java.io.InputStream> response = httpClient.send(
                    httpRequest, HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() != 200) {
                response.body().close();
                if (policy.isRetryableStatus(response.statusCode())) {
                    result.retryableConnectivityFailure = true;
                    result.connectivityFailure = "HTTP " + response.statusCode();
                    result.connectivityHeaders = response.headers();
                    return result;
                }
                result.terminalError = "Agent HTTP error " + response.statusCode();
                return result;
            }

            // Parse SSE stream
            responseBody = new IdleTimeoutInputStream(
                    response.body(), policy.streamIdleTimeout());
            activeResponseBody.set(responseBody);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(responseBody))) {
                String eventType = null;
                StringBuilder dataBuffer = new StringBuilder();
                boolean terminalEvent = false;
                String line;

                while ((line = reader.readLine()) != null) {
                    if (isCancelled()) {
                        break;
                    }
                    if (line.startsWith("event:")) {
                        eventType = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        dataBuffer.append(line.substring(5).trim());
                    } else if (line.isEmpty() && eventType != null) {
                        String data = dataBuffer.toString();
                        result.streamStarted = true;
                        terminalEvent = terminalEvent || "complete".equals(eventType)
                                || "cancelled".equals(eventType)
                                || "error".equals(eventType);
                        processStreamEvent(eventType, data, result, markdownRenderer);
                        eventType = null;
                        dataBuffer.setLength(0);
                    }
                }
                if (!isCancelled() && !terminalEvent) {
                    // A connection that dies mid-response must not kill the whole
                    // session: flag it so the caller reconnects (bounded) and keeps
                    // whatever the stream already produced.
                    result.midStreamDrop = true;
                    result.retryableConnectivityFailure = true;
                    result.connectivityFailure = "Server connection closed before a terminal event";
                    return result;
                }
            }
            markdownRenderer.flush();

        } catch (Exception e) {
            markdownRenderer.flush();
            if (!isCancelled() && policy.isRetryableFailure(e)) {
                result.retryableConnectivityFailure = true;
                result.connectivityFailure = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
            } else {
                result.terminalError = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
            }
        } finally {
            if (responseBody != null) {
                activeResponseBody.compareAndSet(responseBody, null);
            }
        }

        return result;
    }

    /** Project the restored canonical ledger into the server DTO's text history. */
    private ArrayNode serverChatHistory(String currentMessage) {
        ArrayNode history = objectMapper.createArrayNode();
        List<CompactionService.ConversationEntry> entries =
                conversationLedger.snapshot().activeEntries();
        int end = entries.size();
        if (end > 0) {
            CompactionService.ConversationEntry last = entries.get(end - 1);
            if (last.type == CompactionService.EntryType.USER
                    && Objects.equals(last.content, currentMessage)) {
                end--;
            }
        }
        for (int i = 0; i < end; i++) {
            CompactionService.ConversationEntry entry = entries.get(i);
            if (entry.type != CompactionService.EntryType.SYSTEM
                    && entry.type != CompactionService.EntryType.USER
                    && entry.type != CompactionService.EntryType.ASSISTANT) {
                continue;
            }
            if (entry.content == null || entry.content.isBlank()) continue;
            ObjectNode item = objectMapper.createObjectNode();
            item.put("role", entry.role);
            item.put("content", entry.content);
            history.add(item);
        }
        return history;
    }

    private boolean waitForServerRetry(Duration delay) {
        long deadline = System.nanoTime() + delay.toNanos();
        while (System.nanoTime() < deadline) {
            if (isCancelled()) return false;
            try {
                long remaining = deadline - System.nanoTime();
                TimeUnit.NANOSECONDS.sleep(Math.min(
                        remaining, TimeUnit.MILLISECONDS.toNanos(100)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !isCancelled();
    }

    private void processStreamEvent(String eventType, String data, StreamResult result,
                                    StreamingMarkdownRenderer markdownRenderer) {
        switch (eventType) {
            case "chunk":
                String chunk = data;
                if (chunk.startsWith("\"") && chunk.endsWith("\"")) {
                    try { chunk = objectMapper.readValue(chunk, String.class); }
                    catch (Exception ignored) {}
                }
                fireFirstOutput();
                setForegroundActivity("Responding");
                notifyAssistantDelta(chunk);
                markdownRenderer.accept(chunk);
                result.text += chunk;
                break;

            case "tool_call":
                markdownRenderer.flush();
                try {
                    JsonNode toolCall = objectMapper.readTree(data);
                    ToolCallRequest req = new ToolCallRequest();
                    req.id = toolCall.path("id").asText("call_" + result.toolCalls.size());
                    req.name = toolCall.path("name").asText("");
                    req.arguments = toolCall.path("arguments");
                    result.toolCalls.add(req);
                } catch (Exception e) {
                    emitLine(renderer.red("  [Error parsing tool call: " + e.getMessage() + "]"));
                }
                break;

            case "start":
                markdownRenderer.flush();
                try {
                    JsonNode json = objectMapper.readTree(data);
                    String agent = json.path("agent").asText("");
                    String processId = json.path("processId").asText("");
                    if (!processId.isBlank()) {
                        activeRemoteProcessId.set(processId);
                        if (isCancelled()) {
                            cancelActiveTurn();
                        }
                    }
                    if (!agent.isEmpty()) {
                        emitLine(renderer.dim("[Agent: " + agent + "]"));
                    }
                    ServerEventListener listener = serverEventListener;
                    if (listener != null) listener.onBackendStarted(agent, processId);
                } catch (Exception ignored) {}
                break;

            case "sources":
                markdownRenderer.flush();
                try {
                    JsonNode sources = objectMapper.readTree(data);
                    if (sources.isArray() && sources.size() > 0) {
                        String classic = renderer.dim("[Retrieved " + sources.size() + " documents]");
                        ChatDisplayBlock block = new ChatDisplayBlock(
                                "sources:" + conversationSessionId, "sources", "", classic, classic,
                                List.of(new ChatDisplayBlock.Section("sources", "sources", "Sources",
                                        sources.toPrettyString())), false, false);
                        if (!publishForegroundBlock(block)) emitLine(classic);
                    }
                    ServerEventListener listener = serverEventListener;
                    if (listener != null) listener.onSources(sources.deepCopy());
                } catch (Exception ignored) {}
                break;

            case "stats":
                markdownRenderer.flush();
                try {
                    JsonNode stats = objectMapper.readTree(data);
                    long durationMs = stats.path("durationMs").asLong(0);
                    JsonNode tokens = stats.path("tokenMetrics");
                    long inputTokens = tokens.path("inputTokens").asLong(0L);
                    long outputTokens = tokens.path("outputTokens").asLong(0L);
                    long cacheReadTokens = tokens.path("cacheReadTokens").asLong(0L);
                    long cacheCreationTokens = tokens.path("cacheCreationTokens").asLong(0L);
                    if (sessionMetrics != null && (inputTokens > 0 || outputTokens > 0
                            || cacheReadTokens > 0 || cacheCreationTokens > 0)) {
                        sessionMetrics.recordTokenUsage(
                                inputTokens, outputTokens,
                                cacheReadTokens, cacheCreationTokens);
                    }
                    long contextInputTokens = tokens.has("contextInputTokens")
                            ? tokens.path("contextInputTokens").asLong(0L)
                            : inputTokens + cacheReadTokens + cacheCreationTokens;
                    if (contextInputTokens > 0) {
                        result.contextInputTokens = contextInputTokens;
                        recordReportedContextUsage(contextInputTokens, 0L);
                    }
                    if (durationMs > 0) {
                        emitLine(renderer.dim("  [completed in " + durationMs + "ms]"));
                    }
                    ServerEventListener listener = serverEventListener;
                    if (listener != null) listener.onStats(stats.deepCopy());
                } catch (Exception ignored) {}
                break;

            case "error":
                markdownRenderer.flush();
                try {
                    JsonNode error = objectMapper.readTree(data);
                    String msg = error.path("message").asText(data);
                    result.terminalError = msg;
                    // Rendering belongs to streamServerTurn: a transport-shaped message
                    // is a transient drop it reconnects from, so the red [Error: ...]
                    // line appears only when the failure is actually terminal.
                } catch (Exception e) {
                    result.terminalError = data;
                }
                activeRemoteProcessId.set(null);
                break;

            case "complete":
            case "cancelled":
                markdownRenderer.flush();
                activeRemoteProcessId.set(null);
                break;
        }
    }

    public TerminalRenderer getRenderer() {
        return renderer;
    }

    // ========================================================================
    // Internal data classes
    // ========================================================================

    static class StreamResult {
        String text = "";
        List<ToolCallRequest> toolCalls = new ArrayList<>();
        boolean failed;
        boolean cancelled;
        boolean contextOverflow;
        boolean contextOverflowRetrySafe;
        String providerFailureMessage;
        /**
         * Typed provider failure category. A failover decision must never be
         * derived from prose: {@code QUOTA_EXHAUSTED} and a policy
         * {@code REFUSAL} read nothing alike but both end up as text here.
         */
        FailureKind failureKind = FailureKind.NONE;
        int failureStatusCode;
        /** The failed attempt produced no text, tool calls or provider side effects. */
        boolean replaySafe;
        boolean streamStarted;
        boolean retryableConnectivityFailure;
        String connectivityFailure;
        HttpHeaders connectivityHeaders;
        String terminalError;
        /** Server stream ended without a terminal event; the caller reconnects instead of failing the turn. */
        boolean midStreamDrop;
        String nativeCompactionSummary;
        String nativeCompactionStrategy;
        JsonNode nativeCompactionPayload;
        DirectLlmClient.ClaudeNativeSession claudeNativeSession;
        String agyNativeSession;
        long contextInputTokens;
        /** True when the model hit output length limits even after automatic continuations. */
        boolean hasMoreOutput;
        /** Model requests of the agent loop the provider ran for this call; 0 when none reported. */
        int providerSteps;
    }

    private static final class ServerChatException extends RuntimeException {
        private ServerChatException(String message) {
            super(message);
        }
    }

    /**
     * A terminal provider failure for the turn. Carries the typed evidence a
     * failover decision needs; {@code getMessage()} stays exactly the rendered
     * failure text so string-based consumers (the usage-limit watchdog) keep
     * working unchanged.
     */
    public static final class ProviderChatFailure extends RuntimeException {
        private final FailureKind failureKind;
        private final int failureStatusCode;
        private final boolean replaySafe;

        private ProviderChatFailure(String message, FailureKind failureKind,
                                    int failureStatusCode, boolean replaySafe) {
            super(message);
            this.failureKind = failureKind == null ? FailureKind.NONE : failureKind;
            this.failureStatusCode = failureStatusCode;
            this.replaySafe = replaySafe;
        }

        public FailureKind failureKind() { return failureKind; }

        public int failureStatusCode() { return failureStatusCode; }

        /** True when replaying this turn on another model cannot duplicate side effects. */
        public boolean replaySafe() { return replaySafe; }
    }

    static class ToolCallRequest {
        String id;
        String name;
        JsonNode arguments;
    }

    private static List<AttachmentInput> toImageAttachments(List<ToolResult.ImageContent> images) {
        if (images == null || images.isEmpty()) return List.of();
        List<AttachmentInput> out = new ArrayList<>(images.size());
        for (ToolResult.ImageContent img : images) {
            if (img == null || img.base64Data() == null || img.base64Data().isBlank()) continue;
            String mime = img.mimeType() != null && !img.mimeType().isBlank() ? img.mimeType() : "image/png";
            String path = img.path() != null && !img.path().isBlank() ? img.path() : "tool-screenshot";
            out.add(new AttachmentInput(path, mime, true, img.base64Data(), null));
        }
        return out.isEmpty() ? List.of() : List.copyOf(out);
    }

    static class ToolCallResult {
        String callId;
        String toolName;
        String output;
        boolean isError;
        List<AttachmentInput> attachments;

        ToolCallResult(String callId, String toolName, String output, boolean isError) {
            this(callId, toolName, output, isError, List.of());
        }

        ToolCallResult(String callId, String toolName, String output, boolean isError,
                       List<AttachmentInput> attachments) {
            this.callId = callId;
            this.toolName = toolName;
            this.output = output;
            this.isError = isError;
            this.attachments = attachments != null && !attachments.isEmpty() ? List.copyOf(attachments) : List.of();
        }
    }
}
