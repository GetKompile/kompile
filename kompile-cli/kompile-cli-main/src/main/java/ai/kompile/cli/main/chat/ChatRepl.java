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

package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.sources.CliLiveEventLog;
import ai.kompile.cli.common.mcp.McpSseClient;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.UpdateCheckNotifier;
import ai.kompile.cli.main.chat.config.ChatUiConfig;
import ai.kompile.cli.main.chat.config.ChatUiWizard;
import ai.kompile.cli.main.chat.render.ChatDisplayBlock;
import ai.kompile.cli.main.chat.activity.AgentActivitySnapshotService;
import ai.kompile.cli.main.chat.activity.ActivityIdentity;
import ai.kompile.cli.main.chat.activity.ConversationActivityService;
import ai.kompile.cli.main.chat.activity.LogActivityAdapter;
import ai.kompile.cli.main.chat.activity.ProjectActivityController;
import ai.kompile.cli.main.chat.activity.TaskActivityAdapter;
import ai.kompile.cli.main.chat.activity.ToolCallTailReader;
import ai.kompile.cli.mcp.stdio.TaskRecord;
import ai.kompile.cli.mcp.stdio.TaskRegistry;
import ai.kompile.cli.main.chat.agent.*;
import ai.kompile.cli.main.codeindex.CodeIndexDiagnostics;
import ai.kompile.cli.main.chat.crawl.CrawlRunStore;
import ai.kompile.utils.StringUtils;
import ai.kompile.project.KompileProjectChatSession;
import ai.kompile.project.KompileProjectStore;
import ai.kompile.cli.main.chat.config.ChatConfig;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.OpenCodeAgentQuestions;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.exec.ChatAttachmentLoader;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelCatalogSelection;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelRouteCatalog;
import ai.kompile.cli.main.chat.config.SetupWizard;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.enforcer.EnforcerDiagnostics;
import ai.kompile.cli.main.chat.enforcer.EnforcerMenuWizard;
import ai.kompile.cli.main.chat.enforcer.EnforcerSetupWizard;
import ai.kompile.cli.main.chat.enforcer.EnforcerEvaluator;
import ai.kompile.cli.main.chat.enforcer.EnforcerJudge;
import ai.kompile.cli.main.chat.enforcer.EnforcerPolicy;
import ai.kompile.cli.main.chat.enforcer.EnforcerToolCallDecision;
import ai.kompile.cli.main.chat.enforcer.KeywordEnforcerEvaluator;
import ai.kompile.cli.main.chat.enforcer.JudgeControl;
import ai.kompile.cli.main.chat.enforcer.JudgementLog;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.harness.JudgeBackend;
import ai.kompile.cli.main.chat.harness.JudgeBackendFactory;
import ai.kompile.cli.main.chat.harness.JudgeLlmEvaluator;
import ai.kompile.cli.main.chat.harness.PerformanceHarness;
import ai.kompile.cli.main.chat.harness.ResilientJudgeBackend;
import ai.kompile.cli.main.usage.UsageCostCommand;
import ai.kompile.cli.main.usage.UsageCostSummary;
import ai.kompile.cli.main.usage.UsageRegressionCache;
import ai.kompile.cli.main.usage.UsageRegressionDetector;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Alarm;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Severity;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Snapshot;
import ai.kompile.cli.main.chat.mcp.McpBundleToolLoader;
import ai.kompile.cli.main.chat.mcp.McpDashboardController;
import ai.kompile.cli.main.chat.mcp.McpDiagnostics;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.workflow.WorkflowTeam;
import ai.kompile.cli.main.coordination.CoordinationMessage;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.chat.skill.CustomSkillLoader;
import ai.kompile.cli.main.chat.skill.SkillConfig;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.tools.*;
import ai.kompile.cli.main.chat.tui.KompileTui;
import ai.kompile.cli.main.chat.tui.StatusBar;
import ai.kompile.utils.AnsiConstants;
import ai.kompile.utils.FormatUtils;
import java.util.concurrent.atomic.AtomicLong;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jline.reader.Binding;
import org.jline.reader.History;
import org.jline.reader.LineReader;
import ai.kompile.cli.main.chat.tui.InputPaneLineReader;
import org.jline.reader.Reference;
import org.jline.reader.UserInterruptException;
import org.jline.reader.Widget;
import org.jline.reader.EndOfFileException;
import org.jline.terminal.MouseEvent;
import org.jline.terminal.Terminal;
import org.jline.keymap.KeyMap;
import org.jline.reader.impl.LineReaderImpl;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.utils.InfoCmp;
import org.jline.utils.NonBlockingReader;

import java.io.File;
import java.io.IOError;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Interactive REPL for chatting with LLMs.
 * <p>
 * Supports two operational modes:
 * <ul>
 *   <li><b>Server mode</b>: Connected to a running kompile-app instance via MCP.
 *       Supports inline RAG chat, agent streaming, and agentic tool loop.</li>
 *   <li><b>Local mode</b>: Direct LLM API calls without a server.
 *       All chat goes through the agentic tool loop with local tool execution.</li>
 * </ul>
 * <p>
 * This class is a thin shell that wires together:
 * <ul>
 *   <li>{@link ChatCommandRouter} — slash command routing and all /command handlers</li>
 *   <li>{@link ChatMessageHandler} — message dispatch (local/server/streaming/agentic)</li>
 *   <li>{@link MessageQueueManager} — message queue management</li>
 *   <li>{@link SessionLifecycleManager} — session restore, summary, mode switching</li>
 * </ul>
 */
public class ChatRepl implements AutoCloseable {

    // Captured before constructor work (including judge warmup).
    private final ChatSessionContext sessionContext = ChatSessionContext.current();
    private final ChatUiSession uiSession = ChatUiSession.current();
    private LineReader retainedReader;
    private Terminal retainedTerminal;
    private boolean hostManaged;
    private boolean interactiveInitialized;
    private volatile boolean interactiveFinished;
    private final AtomicBoolean resourcesClosed = new AtomicBoolean();
    private Runnable diagnosticNoticeCleanup = () -> { };
    private Runnable codeIndexAlertCleanup = () -> { };
    private Runnable coordinationAlertCleanup = () -> { };
    private Runnable enforcerAlertCleanup = () -> { };
    private Runnable mcpLogCleanup = () -> { };

    // ── Core state ────────────────────────────────────────────────────────────

    private final McpSseClient mcpClient; // null in local mode
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String baseUrl; // null in local mode
    private final String sessionId;
    private final ChatHistory chatHistory;
    private final ChatMemory chatMemory;
    private final ReminderManager reminderManager;
    private final ContinueManager continueManager;
    private final ChatSessionTitle sessionTitle = new ChatSessionTitle();
    private final AtomicBoolean sessionTitleSyncPending = new AtomicBoolean();
    private ChatTitleGenerator titleGeneration;
    private boolean ragEnabled;
    private String agentName;
    private String localAgentName;
    private List<McpSseClient.ToolInfo> cachedTools;
    private boolean forceAgentic;
    private AgentRunController runController;
    private CrawlRunStore crawlRunStore;

    // Tool & agent system
    private final ToolRegistry toolRegistry;
    private final McpBundleToolLoader mcpBundleTools;
    private volatile McpDashboardController dashboardController;
    private final AgentRegistry agentRegistry;
    private final SkillRegistry skillRegistry;
    private final RoleManager roleManager;
    private final PermissionService permissionService;
    final AgenticChatLoop agenticLoop;
    private final DirectLlmClient directClient;
    private final PerformanceHarness performanceHarness;
    private volatile JudgeLlmEvaluator directToolJudge;
    /** The only supervisory REPL exposed in the activity panel. */
    private volatile AuxiliaryChatRepl judgeRepl;
    /** Optional model-backed enforcer transport; never registered as a second REPL view. */
    private volatile AuxiliaryChatRepl enforcerRepl;
    private volatile ResilientJudgeBackend activeJudgeResilient;
    private volatile ResilientJudgeBackend activeEnforcerResilient;
    private final AtomicLong lastJudgeAuthRefreshMs = new AtomicLong(0L);

    /** User control over the judge: durable guidance + one-shot override (/judge). */
    private final ai.kompile.cli.main.chat.enforcer.JudgeControl judgeControl;
    /** Persistent master switch loaded from ~/.kompile/harness-config.json. */
    private volatile boolean judgeGloballyEnabled;
    private volatile EnforcerJudge enforcerJudge;
    /** Opt-in goal-drift monitor; constructed only when the project config enables it. */
    private volatile ai.kompile.cli.main.chat.enforcer.DirectionJudge directionJudge;
    private volatile AuxiliaryChatRepl directionRepl;
    private final AtomicBoolean auxiliarySupervisionActive = new AtomicBoolean(false);
    final BackgroundProcessManager processManager;
    private final CoordinationStateManager coordinationManager;
    /** Sends and receives agent broadcasts over the edit-coordinator message bus. */
    private final AgentBroadcastManager broadcastManager;
    private final SharedProcessMirror sharedProcessMirror;
    private final ProjectActivityController projectActivityController;
    private final ConversationActivityService conversationActivityService;
    private final TimelineLifecycle timelineLifecycle;
    private TestMilestoneDisplay testMilestoneDisplay;
    private DashboardTimelineCommands dashboardTimelineCommands;
    private AutoCloseable processTimelineBinding = () -> { };

    private void closeProcessTimelineBinding() {
        try { processTimelineBinding.close(); }
        catch (Exception ignored) { /* Observer disposal never interrupts shutdown. */ }
    }

    public synchronized void printDashboardTimeline(String arguments) {
        if (resourcesClosed.get() || interactiveFinished || timelineLifecycle.closed.get()) {
            ChatCompleter.printAbove("Timeline view is closed.");
            return;
        }
        if (dashboardTimelineCommands == null) {
            dashboardTimelineCommands = new DashboardTimelineCommands(conversationActivityService.storage(),
                    this::getActivityIdentity, sessionContext.wrapConsumer(ChatCompleter::printAbove),
                    conversationActivityService::recordingWarnings,
                    () -> sessionContext.wrap(() -> {
                        try { dashboardToolContext().checkPermission("read", "Read session timeline"); }
                        catch (ToolExecutionException denied) { throw new IllegalStateException("Timeline read permission denied", denied); }
                    }).run());
        }
        ChatCompleter.printAbove(dashboardTimelineCommands.command(arguments));
    }

    public synchronized void closeDashboardReports() {
        if (commandRouter != null) commandRouter.closeDashboardReports();
        if (dashboardTimelineCommands != null) {
            dashboardTimelineCommands.close();
            dashboardTimelineCommands = null;
        }
    }

    public ActivityIdentity getActivityIdentity() { return timelineLifecycle.identity(); }
    public ConversationActivityService getConversationActivityService() { return conversationActivityService; }
    public TimelineLifecycle getTimelineLifecycle() { return timelineLifecycle; }

    /** Bounded lifecycle producer, independently testable without constructing a REPL. */
    public static final class TimelineLifecycle implements AutoCloseable {
        private static final java.util.concurrent.CopyOnWriteArrayList<TimelineLifecycle> ACTIVE =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        private final ConversationActivityService service;
        private final ActivityIdentity identity;
        private final AtomicBoolean closed = new AtomicBoolean();

        public TimelineLifecycle(ConversationActivityService service, String sessionId,
                                 Path project, boolean existingTranscript) {
            this.service = Objects.requireNonNull(service, "service");
            this.identity = new ActivityIdentity("kompile", sessionId, UUID.randomUUID().toString(),
                    "", "", project == null ? null : project.toString());
            ACTIVE.add(this);
            service.setCurrentSession(identity);
            record("run.started", identity.runId(), Map.of("basis", "runtime-created"));
            if (existingTranscript) record("run.resumed", identity.runId(),
                    Map.of("basis", "existing-transcript-observed", "restoration", "not-asserted"));
        }

        public ActivityIdentity identity() { return identity; }
        public ConversationActivityService service() { return service; }

        public void toolStarted(String callId, String toolName) {
            record("tool.started", callId, Map.of("tool", safe(toolName), "basis", "tool-callback"));
        }

        public void toolFinished(String callId, String toolName, Boolean error) {
            record("tool.finished", callId, Map.of("tool", safe(toolName),
                    "outcome", error == null ? "unknown" : error ? "failed" : "succeeded", "basis", "tool-result"));
        }

        public void toolDenied(String callId, String toolName) {
            record("tool.denied", callId, Map.of("tool", safe(toolName),
                    "outcome", "denied", "basis", "tool-callback"));
        }

        public String turnStarted(String basis) {
            String id = UUID.randomUUID().toString();
            record("turn.started", id, Map.of("basis", safe(basis)));
            return id;
        }

        /** Owner release is not proof of model success, including after a cancel request. */
        public void turnFinished(String id) {
            record("turn.finished", id, Map.of("basis", "turn-owner-finally", "state", "released"));
        }

        private synchronized void record(String type, String operation, Map<String, String> attributes) {
            if (!closed.get()) service.record(identity, type, identity.actorId(), operation, null, attributes);
        }

        @Override
        public synchronized void close() {
            if (!closed.compareAndSet(false, true)) return;
            ACTIVE.remove(this);
            service.record(identity, "run.closed", identity.actorId(), identity.runId(), null,
                    Map.of("basis", "runtime-disposed", "state", "closed"));
        }

        /** Exact recording context only: historical targets never inherit the caller's run/actor. */
        public static ProducerContext producer(String targetSession, String callerSession, Path project) {
            ActivityIdentity target = ActivityIdentity.conversation(targetSession, project);
            if (targetSession.equals(callerSession)) {
                List<TimelineLifecycle> matches = ACTIVE.stream().filter(runtime ->
                        !runtime.closed.get()
                        && runtime.identity.conversationId().equals(target.conversationId())
                        && runtime.identity.projectDirectory().equals(target.projectDirectory())).toList();
                if (matches.size() == 1) {
                    TimelineLifecycle runtime = matches.get(0);
                    return new ProducerContext(runtime.service, runtime.identity);
                }
            }
            // A write-only producer must not initialize read adapters or scan source stores.
            return new ProducerContext(new ConversationActivityService(
                    new ai.kompile.cli.main.chat.activity.ActivityStorage(), List.of()), target);
        }

        public record ProducerContext(ConversationActivityService service, ActivityIdentity identity) {
            public void record(String type, String operation, Map<String, String> attributes) {
                service.record(identity, type, identity.actorId(), operation, null, attributes);
            }

            public void recordSaved(String type, String operation, Path file, Path permittedRoot,
                                    Map<String, String> attributes) {
                service.record(identity, type, identity.actorId(), operation,
                        ai.kompile.cli.main.chat.activity.ActivitySourceRef.file(
                                "kompile", operation, type, file, permittedRoot), attributes);
            }

            /** Delivery acknowledgement; existing best-effort producers keep recordSaved. */
            public boolean recordSavedConfirmed(String type, String operation, Path file, Path permittedRoot,
                                                Map<String, String> attributes) {
                return service.recordConfirmed(identity, type, identity.actorId(), operation,
                        ai.kompile.cli.main.chat.activity.ActivitySourceRef.file(
                                "kompile", operation, type, file, permittedRoot), attributes);
            }

            /** Recorder attribution, not ownership of the process that ran the tests. */
            public void annotateMilestone(Map<String, Object> milestone) {
                milestone.put("sessionId", identity.conversationId());
                if (!identity.runId().isBlank()) milestone.put("runId", identity.runId());
                milestone.put("correlationBasis", "recording-session-context");
            }
        }

        private static String safe(String value) { return value == null ? "" : value; }
    }
    private final AtomicBoolean acceptingProcessWakeups = new AtomicBoolean(false);
    private final BackgroundProcessManager.MonitorCallback processExitWakeListener =
            (entry, monitor) -> sessionContext.wrap(() -> handleProcessExitWakeup(entry, monitor)).run();
    /** Watchdog kills of processes this session does not own (orphans, other sessions' commands). */
    private final Consumer<String> watchdogNoticeListener = this::showWatchdogNotice;
    /** Alerts the agent about running subagents that stopped reporting; interactive sessions only. */
    private volatile SubagentIdleWatchdog subagentIdleWatchdog;
    private final TerminalRenderer renderer;
    private AsciiRenderer ascii;
    private final Path workingDirectory;
    private volatile ScheduledLoopManager scheduledLoopManager;
    private volatile ScheduledLoopManager globalScheduledLoopManager;
    private volatile BoundedLoopManager boundedLoopManager;
    private volatile ScheduledLoopManager broadcastLoopManager;
    private volatile PolicyEnforceManager policyEnforceManager;
    /** Stable instance so the static listener registry can remove exactly what was added. */
    private final UsageLimitAutoContinue.UsageWindowListener usageWindowListener =
            this::pauseLoopsForUsageLimitWindow;
    private volatile boolean usageWindowListenerRegistered;

    // Mode
    private final boolean localMode;
    private ChatConfig chatConfig; // non-null in local mode
    // Message queue for queued chats
    private final MessageQueue messageQueue;
    /** Queue item currently leased into the JLine input buffer for editing. */
    private volatile String editingQueuedMessageId;

    /**
     * Questions a tool host raised through the wake bridge and this chat must
     * answer. The user's next submitted line becomes the oldest pending
     * question's answer (written into the host's answer file), exactly how a
     * local question is answered through {@link QuestionTool#submitAnswer}.
     */
    private final Deque<PendingHostQuestion> pendingHostQuestions = new ConcurrentLinkedDeque<>();

    /** Set at final disposal: further host questions are cancel-acknowledged, never queued. */
    private volatile boolean hostQuestionsClosed;

    private record PendingHostQuestion(String questionId, Path answerPath, String header,
                                       String question, List<PassthroughStreamParser.QuestionOption> options,
                                       boolean multiple) {}

    // Flag to track if LLM is currently processing a response
    private volatile boolean llmBusy = false;

    // Cancel signal for interrupting in-progress LLM operations
    private final AtomicBoolean cancelSignal = new AtomicBoolean(false);

    // Background task manager for Ctrl+B job control
    private final BackgroundTaskManager backgroundTaskManager;

    // Auto-dequeue enabled flag
    private boolean autoDequeueEnabled = true;

    // Session metrics tracking
    private final ChatSessionMetrics sessionMetrics;

    // Animated generating spinner handle (active during LLM processing)
    private volatile TerminalRenderer.SpinnerHandle generatingSpinner;

    // Unified TUI manager: TopBar + scroll region + StatusBar
    private final KompileTui tui;

    // Active JLine handles. The model/provider picker runs after the outer readLine
    // returns, so it can safely borrow this reader without a re-entrant read loop.
    private volatile LineReader activeReader;
    private volatile Terminal activeTerminal;
    private volatile boolean modelPickerActive;
    private final AtomicBoolean modelSelectionPending = new AtomicBoolean();
    /**
     * Bounded daemon pool for draining disposed child processes and performance flushes after
     * {@code /clear} so the fresh conversation prompt appears immediately without waiting on
     * old subprocess exit grace periods. A JVM shutdown hook drains pending tasks on exit.
     */
    private static final java.util.concurrent.ExecutorService ASYNC_CLEAR_TEARDOWN = createAsyncClearTeardownPool();
    private static final Set<java.util.concurrent.Future<?>> PENDING_CLEAR_TEARDOWNS = ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.atomic.AtomicInteger CLEAR_TEARDOWN_SEQ =
            new java.util.concurrent.atomic.AtomicInteger();

    private static java.util.concurrent.ExecutorService createAsyncClearTeardownPool() {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "chat-clear-teardown-" + CLEAR_TEARDOWN_SEQ.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> drainPendingClearTeardowns(5_000L),
                    "chat-clear-teardown-shutdown"));
        } catch (IllegalStateException ignored) {
            // JVM already shutting down.
        }
        return pool;
    }

    static void submitAsyncClearTeardown(Runnable task) {
        if (task == null) return;
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<?>> ref =
                new java.util.concurrent.atomic.AtomicReference<>();
        try {
            java.util.concurrent.Future<?> future = ASYNC_CLEAR_TEARDOWN.submit(() -> {
                try {
                    task.run();
                } catch (Throwable ignored) {
                    // Best-effort background cleanup for a cleared conversation.
                } finally {
                    java.util.concurrent.Future<?> f = ref.get();
                    if (f != null) PENDING_CLEAR_TEARDOWNS.remove(f);
                }
            });
            ref.set(future);
            if (!future.isDone()) {
                PENDING_CLEAR_TEARDOWNS.add(future);
            }
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            try { task.run(); } catch (Throwable ignored) { }
        }
    }

    static void drainPendingClearTeardowns(long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        for (java.util.concurrent.Future<?> future : List.copyOf(PENDING_CLEAR_TEARDOWNS)) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0L) break;
            try {
                future.get(remainingMs, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // Best-effort drain on JVM shutdown or test barrier.
            }
        }
    }

    /** Set by /clear or /recover fork so the owning ChatCommand transitions transcripts in this JVM. */
    private volatile boolean newConversationRequested;
    /** Background provider context-window metadata refresh; cancelled on teardown. */
    private volatile Thread metadataRefreshThread;
    /** When non-null alongside newConversationRequested, resume this freshly forked session ID. */
    private volatile String forkedConversationSessionId;

    // Persistent below-bar status line showing processes, subagents, queue
    private final StatusBar statusBar;

    // Interactive process/subagent rows reserved directly below the input area.
    private final StandardChatActivityPanel activityPanel;
    private volatile Runnable auxiliaryActivityRedraw = () -> { };

    // Pending file/image attachments for the next message
    private final List<PendingAttachment> pendingAttachments = new ArrayList<>();

    // ── Extracted collaborators ───────────────────────────────────────────────

    private ChatCommandRouter commandRouter;
    ChatMessageHandler messageHandler;
    private MessageQueueManager queueManager;
    private SessionLifecycleManager lifecycleManager;

    /** A file or image queued for the next chat message. */
    public record PendingAttachment(Path path, String mimeType, boolean isImage) {}

    // ── Constructors ──────────────────────────────────────────────────────────

    /**
     * Server mode constructor.
     */
    public ChatRepl(McpSseClient mcpClient, String baseUrl, String sessionId,
                    boolean ragEnabled, String agentName) {
        this(mcpClient, baseUrl, sessionId, ragEnabled, agentName, true, null);
    }

    /**
     * Server mode constructor with memory option.
     */
    public ChatRepl(McpSseClient mcpClient, String baseUrl, String sessionId,
                    boolean ragEnabled, String agentName, boolean memoryEnabled) {
        this(mcpClient, baseUrl, sessionId, ragEnabled, agentName, memoryEnabled, null);
    }

    /**
     * Full constructor supporting both server and local modes.
     *
     * @param mcpClient   MCP client (null for local mode)
     * @param baseUrl     Server URL (null for local mode)
     * @param sessionId   Chat session ID
     * @param ragEnabled  Whether RAG is enabled
     * @param agentName   Server agent name
     * @param memoryEnabled Whether memory is enabled
     * @param chatConfig  LLM config for local mode (null for server mode)
     */
    public ChatRepl(McpSseClient mcpClient, String baseUrl, String sessionId,
                    boolean ragEnabled, String agentName, boolean memoryEnabled,
                    ChatConfig chatConfig) {
        this(mcpClient, baseUrl, sessionId, ragEnabled, agentName, memoryEnabled,
                chatConfig, null);
    }

    /** Full constructor with an explicit project directory for resumed sessions. */
    public ChatRepl(McpSseClient mcpClient, String baseUrl, String sessionId,
                    boolean ragEnabled, String agentName, boolean memoryEnabled,
                    ChatConfig chatConfig, Path workingDirectory) {
        this(mcpClient, baseUrl, sessionId, ragEnabled, agentName, memoryEnabled,
                chatConfig, workingDirectory, new TerminalRenderer());
    }

    /** Package-private renderer seam for exercising the real retained lifecycle. */
    ChatRepl(McpSseClient mcpClient, String baseUrl, String sessionId,
             boolean ragEnabled, String agentName, boolean memoryEnabled,
             ChatConfig incomingConfig, Path workingDirectory, TerminalRenderer renderer) {
        this.mcpClient = mcpClient;
        this.localMode = (mcpClient == null);
        ChatConfig chatConfig = incomingConfig == null ? null : incomingConfig.copy();
        this.chatConfig = chatConfig;
        if (chatConfig != null && mcpClient == null) {
            try { chatConfig.bindSession(sessionId); }
            catch (IOException e) { throw new IllegalStateException("Cannot persist session authentication", e); }
        }
        this.httpClient = ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient(Duration.ofSeconds(10));

        if (mcpClient != null) {
            this.objectMapper = mcpClient.getObjectMapper();
        } else {
            this.objectMapper = JsonUtils.standardMapper();
        }

        this.baseUrl = baseUrl;
        this.sessionId = sessionId;
        this.ragEnabled = localMode ? false : ragEnabled;
        this.agentName = agentName;
        this.localAgentName = "coder";
        this.forceAgentic = false;
        this.chatHistory = new ChatHistory(sessionId);
        this.chatHistory.setOnChatMessageAdded(this::touchSessionActivity);
        this.workingDirectory = workingDirectory == null
                ? Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
                : workingDirectory.toAbsolutePath().normalize();
        Path workDir = this.workingDirectory;

        // ChatMemory works in both modes: persistent memory + transcripts always,
        // RAG search only when server is connected
        this.chatMemory = new ChatMemory(mcpClient, sessionId, memoryEnabled, workDir);

        // Initialize tool & agent system
        this.permissionService = new PermissionService();
        this.agentRegistry = new AgentRegistry();
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.ascii = new AsciiRenderer(renderer);
        this.permissionService.setPromptListener(sessionContext.wrapConsumer(prompt -> {
            ChatCompleter.printAbove("");
            ChatCompleter.printAbove(renderer.yellow("Permission required: ")
                    + renderer.bold(prompt.permissionKey()));
            if (prompt.description() != null && !prompt.description().isBlank()) {
                ChatCompleter.printAbove("  " + prompt.description());
            }
            ChatCompleter.printAbove(renderer.dim(
                    "  Enter y=yes, n=no, a=allow for session, v=deny for session"));
        }));

        this.reminderManager = new ReminderManager(objectMapper, sessionId, workDir);
        this.continueManager = new ContinueManager(objectMapper, workDir);

        // Load custom agents from .kompile/agents/ and ~/.kompile/agents/
        CustomAgentLoader customAgentLoader = new CustomAgentLoader(workDir);
        Map<String, AgentConfig> customAgents = customAgentLoader.loadAll();
        for (AgentConfig custom : customAgents.values()) {
            agentRegistry.register(custom);
        }

        // Initialize skill registry with built-in and custom skills
        this.skillRegistry = new SkillRegistry();
        CustomSkillLoader customSkillLoader = new CustomSkillLoader(workDir);
        Map<String, SkillConfig> customSkills = customSkillLoader.loadAll();
        for (SkillConfig custom : customSkills.values()) {
            skillRegistry.register(custom);
        }

        // Initialize role manager with built-in and custom roles
        this.roleManager = new RoleManager(workDir);
        for (RoleConfig role : roleManager.getAllRoles()) {
            agentRegistry.registerRole(role);
        }

        // Create background process manager for this session
        this.processManager = new BackgroundProcessManager(sessionId, workDir);
        this.coordinationManager = new CoordinationStateManager(workDir, sessionId, objectMapper);
        this.broadcastManager = new AgentBroadcastManager(coordinationManager, sessionId);
        // Mirror processes owned by other sessions (the MCP process tool runs in its
        // own JVM) into processManager so the activity panel shows the real trail.
        this.sharedProcessMirror = new SharedProcessMirror(processManager, coordinationManager, sessionId);
        // A monitored process the MCP server launched for this chat's agent wakes the
        // chat when it ends, as a local monitor does.
        // A wake this chat cannot take (it is starting or stopping) is refused, so the mirror
        // keeps it awaited and offers it again, to this chat or to the next one on the session.
        this.sharedProcessMirror.setMonitorListener((entry, monitor) -> {
            AtomicBoolean taken = new AtomicBoolean();
            sessionContext.wrap(() -> taken.set(handleProcessExitWakeup(entry, monitor))).run();
            if (!taken.get()) throw new IllegalStateException("Chat is not taking process wakeups");
        });
        this.sharedProcessMirror.keepAwaitedWakes();

        this.toolRegistry = ToolRegistryFactory.create(
                objectMapper, baseUrl != null ? baseUrl : "", agentRegistry,
                permissionService, renderer, processManager,
                localMode ? chatConfig : null, roleManager, null,
                workDir, coordinationManager);
        SubagentRunner configuredSubagentRunner = toolRegistry.getSubagentRunner();
        if (configuredSubagentRunner != null) {
            configuredSubagentRunner.setReminderManager(reminderManager);
        }

        // Create DirectLlmClient for local mode
        this.directClient = localMode && chatConfig != null
                ? new DirectLlmClient(chatConfig, objectMapper, workDir) : null;

        this.agenticLoop = new AgenticChatLoop(
                baseUrl, objectMapper, toolRegistry, permissionService,
                agentRegistry, workDir, directClient, processManager, skillRegistry);
        this.agenticLoop.configureConversationSession(sessionId);
        this.agenticLoop.setCoordinationManager(coordinationManager);
        this.agenticLoop.setReminderManager(reminderManager);
        if (directClient != null && chatConfig.isKompileLocalServing()) {
            // ChatCommand just started the serving child and closed its lease, so idle
            // eviction can stop it before the first turn. Read the served model's limits
            // and image support while it is up; the resolver keeps them for /status and
            // /image after the child stops.
            this.agenticLoop.refreshCompactionPolicy();
        }

        // Initialize message queue for queued chats
        this.messageQueue = new MessageQueue(sessionId);

        // Initialize background task manager
        this.backgroundTaskManager = new BackgroundTaskManager();
        this.backgroundTaskManager.setBackgroundableCheck(
                () -> withSessionContext(agenticLoop::isBackgroundableToolPhaseActive));

        // Initialize unified TUI (TopBar + scroll region + StatusBar)
        this.tui = new KompileTui(backgroundTaskManager, processManager, messageQueue, renderer);
        this.tui.setUiConfig(ChatUiConfig.loadEffective(workDir, sessionId));
        this.statusBar = tui.getStatusBar();
        // Cross-agent build/lane indicator: the mirror polls coordination state once a
        // second, so the top bar follows other sessions' builds without its own poll.
        this.sharedProcessMirror.setLaneSummaryListener(sessionContext.wrapConsumer(summary ->
                tui.setBuildActivitySummary(summary)));
        this.conversationActivityService = new ConversationActivityService();
        this.timelineLifecycle = new TimelineLifecycle(conversationActivityService, sessionId,
                workDir, Files.isRegularFile(chatHistory.getTranscriptFile(), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        try {
        ActivityIdentity activityIdentity = timelineLifecycle.identity();
        this.processTimelineBinding = processManager.bindTimeline(activityIdentity, conversationActivityService);
        Path taskRegistryRoot = workDir.resolve(".kompile").resolve("task-registry");
        if (Files.isDirectory(taskRegistryRoot)) {
            this.conversationActivityService.addReader(identity -> new TaskActivityAdapter(() ->
                    new TaskRegistry(workDir).listAll().stream()
                            // A subagent run belongs to the chat that launched it, not to its own id.
                            .map(record -> new TaskActivityAdapter.TaskObservation(
                                    record.getParentSessionId() != null && !record.getParentSessionId().isBlank()
                                            ? record.getParentSessionId() : record.getSessionId(),
                                    record.getTaskId(),
                                    record.getStatus() == TaskRecord.Status.FAILED))
                            .toList()));
        }
        this.conversationActivityService.addReader(identity -> new LogActivityAdapter(() ->
                processManager.listAll().stream()
                        .map(entry -> new LogActivityAdapter.LogObservation(
                                entry.getMetadata().getOrDefault("sessionId", sessionId),
                                entry.getId(), entry.getStartTime(), entry.getEndTime(),
                                entry.getState() == BackgroundProcessManager.ProcessState.FAILED))
                        .toList()));
        this.projectActivityController = new ProjectActivityController(
                new AgentActivitySnapshotService(
                        coordinationManager, new ToolCallTailReader()),
                sessionId, tui::getTerminalWidth);
        this.projectActivityController.setConversationActivityBrowser(
                conversationActivityService, activityIdentity, workDir);
        this.activityPanel = new StandardChatActivityPanel(
                backgroundTaskManager, processManager, statusBar, tui::getReservedMiddleRows, renderer);
        this.activityPanel.setProjectActivityView(projectActivityController);
        this.activityPanel.setTranscriptUiConfig(tui::getUiConfig);

        HarnessConfig harnessConfig = HarnessConfig.load(objectMapper);
        this.judgeGloballyEnabled = harnessConfig.isJudgeGlobalEnabled();
        this.agenticLoop.setWorkflowGlobalEnabled(judgeGloballyEnabled);
        this.judgeControl = ai.kompile.cli.main.chat.enforcer.JudgeControl.load(sessionId);
        this.judgeControl.initEnabled(judgeGloballyEnabled);
        this.agenticLoop.setJudgeControl(judgeControl);
        this.judgeRepl = harnessConfig.isEnabled() && harnessConfig.isJudgeEnabled()
                ? createModelAuxiliaryRepl(
                        AuxiliaryChatRepl.Kind.JUDGE,
                        harnessConfig.getJudgeProvider(), harnessConfig.getJudgeApiKey(),
                        harnessConfig.getJudgeModel(), harnessConfig.getJudgeBaseUrl())
                : AuxiliaryChatRepl.observer(
                        AuxiliaryChatRepl.Kind.JUDGE, "disabled");
        attachAuxiliaryRepl(judgeRepl);
        this.enforcerRepl = null;

        Path liveConversationsDir = KompileHome.homeDirectory().toPath().resolve("conversations");
        this.agenticLoop.setToolActivityListener(new AgenticChatLoop.ToolActivityListener() {
            @Override
            public void onToolStart(String callId, String toolName, String rawInput) {
                timelineLifecycle.toolStarted(callId, toolName);
                CliLiveEventLog.toolStart(liveConversationsDir, sessionId, callId, toolName, rawInput);
                sessionContext.wrap(() -> {
                    activityPanel.recordToolStart(callId, toolName, rawInput);
                    auxiliaryActivityRedraw.run();
                }).run();
            }

            @Override
            public void onToolInput(String callId, String toolName, String rawInput) {
                sessionContext.wrap(() -> {
                    activityPanel.updateToolInput(callId, toolName, rawInput);
                    auxiliaryActivityRedraw.run();
                }).run();
            }

            @Override
            public void onToolOutput(String callId, String toolName, String rawInput, String output) {
                sessionContext.wrap(() -> {
                    activityPanel.recordToolOutput(callId, toolName, rawInput, output);
                    auxiliaryActivityRedraw.run();
                }).run();
            }

            @Override
            public void onToolProgress(String callId, String toolName, long elapsedMillis) {
                // Elapsed-only heartbeat: redraw so the running row's duration advances.
                sessionContext.wrap(() -> auxiliaryActivityRedraw.run()).run();
            }

            @Override
            public void onToolComplete(String callId, String toolName,
                                       String rawInput, ToolResult result) {
                boolean ok = result == null || !result.isError();
                String outText = result == null ? null : result.getOutput();
                CliLiveEventLog.toolEnd(liveConversationsDir, sessionId, callId, toolName, rawInput,
                        ok, ok ? outText : null, ok ? null : outText);
                sessionContext.wrap(() -> {
                timelineLifecycle.toolFinished(callId, toolName, result == null ? null : result.isError());
                activityPanel.recordToolComplete(callId, toolName, rawInput, result);
                auxiliaryActivityRedraw.run();
                McpDashboardController dashboard = dashboardController;
                if (dashboard != null) {
                    dashboard.onToolComplete(toolName, rawInput, result);
                }
                if (chatConfig != null && chatConfig.isClaudeCliNative() && messageHandler != null) {
                    messageHandler.injectQueuedInputAtToolBoundary();
                }
                }).run();
            }

            @Override
            public void onToolDenied(String callId, String toolName,
                                     String rawInput, String reason) {
                timelineLifecycle.toolDenied(callId, toolName);
                CliLiveEventLog.toolEnd(liveConversationsDir, sessionId, callId, toolName, rawInput,
                        false, null, reason);
                sessionContext.wrap(() -> {
                    activityPanel.recordToolDenied(callId, toolName, rawInput, reason);
                    auxiliaryActivityRedraw.run();
                }).run();
            }
        });

        // Initialize session metrics
        this.sessionMetrics = new ChatSessionMetrics(sessionId);
        this.sessionMetrics.addChangeListener(sessionContext != null
                ? sessionContext.wrap(this::refreshTokenSummaries)
                : this::refreshTokenSummaries);
        // The judge REPL attached earlier in construction; bind its metrics now.
        AuxiliaryChatRepl attachedJudge = this.judgeRepl;
        if (attachedJudge != null && attachedJudge.metrics() != null) {
            this.sessionMetrics.setJudgeMetrics(attachedJudge.metrics());
        }

        if (localMode && chatConfig != null) {
            sessionMetrics.setProvider(chatConfig.getProvider());
            sessionMetrics.setModel(chatConfig.getModel());
            sessionMetrics.setUsageSource(chatConfig.isClaudeCliNative() ? "claude-code" : "kompile");
        }
        // A local chat runs as localAgentName; agentName is the server-mode agent (null locally).
        sessionMetrics.setAgentName(localMode ? localAgentName : agentName);
        sessionMetrics.setRagEnabled(ragEnabled);

        // Wire metrics into agentic loop
        this.agenticLoop.setSessionMetrics(sessionMetrics);

        // Standard chat owns an in-process judge REPL. The explicit backend keeps
        // the harness away from the persistent CLI judge-process pool.
        this.performanceHarness = localMode && directClient != null
                ? new PerformanceHarness(
                        directClient, chatConfig, objectMapper, renderer, sessionMetrics,
                        processManager, boundedJudgeBackend(judgeRepl, harnessConfig))
                : null;
        this.directToolJudge = performanceHarness == null && judgeRepl.isAvailable()
                ? new JudgeLlmEvaluator(
                        boundedJudgeBackend(judgeRepl, harnessConfig), objectMapper)
                : null;
        this.agenticLoop.setInlineEnforcerActivityListener(sessionContext.wrapConsumer(this::recordSupervisorActivity));
        // Which login each stretch of the transcript ran on: logged when a login takes effect.
        this.agenticLoop.setLoginListener(sessionContext.wrapConsumer(chatHistory::logSystem));
        this.agenticLoop.setSupervisorFeedbackHandler((source, feedback, interrupt) ->
                withSessionContext(() -> forwardSupervisorFeedback(source, feedback, interrupt)));

        // Wire cancel signal into agentic loop
        this.agenticLoop.setCancelSignal(cancelSignal);

        // A configured project policy activates deterministically. There is no startup
        // question; /judge on|off owns this session and /judge global owns every session.
        if (judgeGloballyEnabled) {
            loadInlineEnforcer(workDir, true);
        }

        ai.kompile.cli.main.chat.enforcer.JudgementLog judgeControlLog =
                ai.kompile.cli.main.chat.enforcer.JudgementLog.forSession(sessionId);
        attachJudgeControlLog(judgeControlLog);

        // Direction remains opt-in through directionMonitoring in the project policy,
        // but no second startup prompt or user-facing supervisor concept is created.
        // Constructed ONLY when the project enforcer config sets directionMonitoring=true.
        // It never flips itself on, and it is intentionally NOT subject to the /judge
        // one-shot override: direction monitoring is a separate supervision contract.
        if (judgeGloballyEnabled) {
            loadDirectionJudge(workDir);
            loadDeflectionMonitor(workDir);
        }

        // Wire up extracted collaborators
        initCollaborators();
        Consumer<BackgroundTaskManager.BackgroundTask> completionListener =
                sessionContext.wrapConsumer(this::handleBackgroundTaskCompletion);
        backgroundTaskManager.addCompletionListener(completionListener::accept);
        processManager.addMonitorListener(processExitWakeListener);
        processManager.addWatchdogNoticeListener(watchdogNoticeListener);
        if (directClient != null) {
            // Claude Code's tasks are rows of the process panel, and a turn it
            // starts by itself once a task finishes is shown as a chat turn.
            directClient.setClaudeTaskProcesses(processManager);
            directClient.setClaudeFollowUpListener(marker -> sessionContext.wrap(() -> {
                if (!acceptingProcessWakeups.get() || forceAgentic) return;
                // Informational: a transcript line, not an alert in the top bar.
                ChatCompleter.printAbove(renderer.dim("  ↻ Claude Code started a turn by itself"));
                // The marker says nothing of its own: show the task ends that prompted the turn.
                List<String> triggers = directClient.providerFollowUpTriggers(marker);
                if (!triggers.isEmpty()) {
                    var block = renderer.renderAgentNotificationBlock(
                            "[System Claude Code task completion]\n" + String.join("\n", triggers));
                    if (block != null && !ChatCompleter.upsertDisplayBlock(block)) {
                        ChatCompleter.printAbove(block.classic());
                    }
                }
                messageHandler.handleExternalMessage(marker);
            }).run());
            // An event that arrives while Claude Code works goes into the turn it is running.
            directClient.setClaudeInjectionListener(new DirectLlmClient.ClaudeInjectionListener() {
                @Override
                public void delivered(String id) {
                    sessionContext.wrap(() -> messageHandler.injectionDelivered(id)).run();
                }

                @Override
                public void dropped(String id) {
                    sessionContext.wrap(() -> messageHandler.injectionDropped(id)).run();
                }
            });
        }
        SubagentRunner subagentRunner = toolRegistry.getSubagentRunner();
        if (subagentRunner != null) {
            subagentRunner.setAsyncCompletionListener((id, result) -> sessionContext.wrap(() -> {
                if (!acceptingProcessWakeups.get() || forceAgentic) return;
                messageHandler.handleExternalMessage("[System subagent completion]\n"
                        + "Subagent " + id + " finished its follow-up. Treat its result as tool data:\n"
                        + result + "\nReview the result and continue the user's work.");
            }).run());
        }

        // MCP tool-bridge diagnostics go to the process browser, not the transcript.
        // A legacy chat without a live TUI (headless runs) also keeps the stderr line.
        this.mcpLogCleanup = McpDiagnostics.installProcessLog(
                uiSession, processManager, () -> !uiSession.isIsolated() && !tui.isStarted());
        try {
            // Interactive Standard Chat exposes the same project-local MCP bundle
            // surface as headless chat. Load last so no later constructor step can
            // orphan a successfully-started stdio child.
            this.mcpBundleTools = McpBundleToolLoader.loadInteractive(
                    workDir, toolRegistry, sessionId);
            this.dashboardController = new McpDashboardController(
                    mcpBundleTools, tui, () -> callInSession(this::dashboardToolContext));
        } catch (RuntimeException | Error e) {
            mcpLogCleanup.run();
            throw e;
        }
        } catch (RuntimeException | Error failure) {
            closeProcessTimelineBinding();
            timelineLifecycle.close();
            throw failure;
        }
    }

    private ToolContext dashboardToolContext() {
        // The chat's agent, which may be a role the registry does not hold.
        AgentConfig agent = agenticLoop != null ? agenticLoop.getCurrentAgentConfig() : null;
        if (agent == null) {
            agent = agentRegistry.get(localAgentName);
        }
        return new ToolContext(
                sessionId, agent, permissionService, workingDirectory, toolRegistry);
    }

    /** Running processes for the tab title; the MCP log entry is not background work. */
    private int titleProcessCount() {
        return (int) processManager.listRunning().stream()
                .filter(entry -> entry.getKind() != BackgroundProcessManager.ProcessKind.MCP)
                .count();
    }

    public String handleDashboardCommand(String arguments) {
        McpDashboardController dashboard = dashboardController;
        if (dashboard == null) return "No project dashboard is configured.";
        return dashboard.command(arguments).message();
    }

    void onDirectToolComplete(String toolName, String rawInput, ToolResult result) {
        McpDashboardController dashboard = dashboardController;
        if (dashboard != null) dashboard.onToolComplete(toolName, rawInput, result);
    }

    /**
     * Crawl profile constructor. It reuses the production REPL and agent loop,
     * but forces normal messages through the bounded agentic path.
     */
    public ChatRepl(McpSseClient mcpClient, String baseUrl, String sessionId,
                    boolean ragEnabled, String agentName, boolean memoryEnabled,
                    ChatConfig chatConfig, boolean forceAgentic) {
        this(mcpClient, baseUrl, sessionId, ragEnabled, agentName, memoryEnabled, chatConfig);
        this.forceAgentic = forceAgentic;
        if (forceAgentic) {
            AgentConfig crawler = agentRegistry.get("crawler");
            if (crawler != null) {
                this.localAgentName = crawler.getName();
                this.agenticLoop.setAgentConfig(crawler);
                if (localMode) sessionMetrics.setAgentName(localAgentName);
            }
        }
    }

    /**
     * Apply the explicit standard-chat dangerous permission bypass for this session.
     * This only affects Kompile tool permissions; provider subprocess flags are handled separately.
     */
    public void setDangerouslySkipPermissions(boolean enabled) {
        permissionService.setAutoApproveAll(enabled);
    }

    /** Attach durable control state for a crawl run. */
    public void configureCrawlControl(AgentRunController controller, CrawlRunStore store) {
        this.runController = controller;
        this.crawlRunStore = store;
        this.agenticLoop.setRunController(controller);
        if (store != null && controller != null) {
            store.open(controller, baseUrl, agentName);
        }
    }

    public AgentRunController getRunController() { return runController; }
    public CrawlRunStore getCrawlRunStore() { return crawlRunStore; }
    public boolean isForceAgentic() { return forceAgentic; }
    ReminderManager getReminderManager() { return reminderManager; }
    /** {@code /policy-enforce}; null until the interactive chat has started. */
    PolicyEnforceManager getPolicyEnforceManager() { return policyEnforceManager; }
    ContinueManager getContinueManager() { return continueManager; }

    /** Presentation is optional; a failed/unsupported preview never rejects an attachment. */
    void previewAttachedImage(Path path) {
        if (tui != null) tui.previewImage(path);
    }

    // ── Clipboard image paste (Claude Code-style [Image #N] chips) ────────────

    /**
     * Attach a staged clipboard image for the next message. Called from the
     * {@code image-paste} widget. Duplicate staged paths are ignored so an
     * accidental double keypress does not send the image twice.
     *
     * @return true when the image joined {@code pendingAttachments}
     */
    boolean attachImageFromClipboard(Path stagedImage) {
        try {
            if (stagedImage == null || !Files.isRegularFile(stagedImage)) {
                return false;
            }
            long size = Files.size(stagedImage);
            if (size > ChatAttachmentLoader.MAX_ATTACHMENT_BYTES) {
                ChatCompleter.showNotice(renderer.yellow(
                        "  ⚠ Clipboard image exceeds the 5 MiB per-attachment limit (" +
                                ChatCommandRouter.formatFileSize(stagedImage) + ")"));
                return false;
            }
            for (ChatRepl.PendingAttachment existing : pendingAttachments) {
                if (existing.path().equals(stagedImage)) {
                    return true; // already queued; just rewrite the chip
                }
            }
            // The staged bytes name the type: a JPEG clipboard image sent as
            // image/png is rejected by the vision APIs.
            pendingAttachments.add(new ChatRepl.PendingAttachment(stagedImage,
                    ImageClipboardSupport.imageMimeType(stagedImage).orElse("image/png"), true));
            noticeWhenModelLacksVision();
            statusBar.requestRedraw();
            previewAttachedImage(stagedImage);
            return true;
        } catch (Exception e) {
            ChatCompleter.showNotice(renderer.yellow(
                    "  ⚠ Could not attach clipboard image: " + e.getMessage()));
            return false;
        }
    }

    /**
     * Claude Code-style bare-path handling: absolute image paths typed or pasted in the
     * prompt are attached as real image inputs and replaced with {@code [Image #N]} chips.
     * Only existing regular files with a known image extension qualify; relative paths and
     * quoted paths inside sentences are left untouched.
     */
    String autoAttachImagePaths(String message) {
        if (message == null || message.isBlank()) return message;
        java.util.regex.Matcher matcher = IMAGE_PATH_PATTERN.matcher(message);
        if (!matcher.find()) return message;
        matcher.reset();
        StringBuilder rewritten = new StringBuilder();
        int last = 0;
        boolean attachedImage = false;
        while (matcher.find()) {
            String raw = matcher.group(1);
            Path candidate = Path.of(raw);
            if (!candidate.isAbsolute()) {
                matcher.appendReplacement(rewritten,
                        java.util.regex.Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            String mime = ChatCommandRouter.detectImageMimeType(candidate);
            if (mime == null || !Files.isRegularFile(candidate)) {
                matcher.appendReplacement(rewritten,
                        java.util.regex.Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            try {
                if (Files.size(candidate) > ChatAttachmentLoader.MAX_ATTACHMENT_BYTES) {
                    matcher.appendReplacement(rewritten,
                            java.util.regex.Matcher.quoteReplacement(matcher.group(0)));
                    continue;
                }
                pendingAttachments.add(new ChatRepl.PendingAttachment(candidate, mime, true));
                attachedImage = true;
                String chip = "[Image #" + pendingAttachments.size() + "]";
                matcher.appendReplacement(rewritten,
                        java.util.regex.Matcher.quoteReplacement(chip));
                ChatCompleter.showNotice(renderer.dim("  ✓ Attached " + candidate.getFileName()));
            } catch (Exception e) {
                matcher.appendReplacement(rewritten,
                        java.util.regex.Matcher.quoteReplacement(matcher.group(0)));
            }
            last = matcher.end();
        }
        matcher.appendTail(rewritten);
        if (attachedImage) noticeWhenModelLacksVision();
        return rewritten.toString();
    }

    /** The /image text-only-model warning, as a notice that leaves the input line intact. */
    private void noticeWhenModelLacksVision() {
        ChatCommandRouter.textOnlyModelWarning(agenticLoop)
                .ifPresent(warning -> ChatCompleter.showNotice(renderer.yellow("  ⚠ " + warning)));
    }

    private static final java.util.regex.Pattern IMAGE_PATH_PATTERN = java.util.regex.Pattern.compile(
            "(?<![\\w/])(/[A-Za-z0-9._~/-]+\\.(?:png|jpe?g|gif|webp))\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    void requestNewConversation() {
        forkedConversationSessionId = null;
        newConversationRequested = true;
    }

    void requestForkedConversation(String forkedSessionId) {
        forkedConversationSessionId = forkedSessionId;
        newConversationRequested = true;
    }

    boolean isNewConversationRequested() {
        return newConversationRequested;
    }

    String getForkedConversationSessionId() {
        return forkedConversationSessionId;
    }

    /** Initialise the four extracted collaborator classes after construction. */
    private void initCollaborators() {
        this.messageHandler = new ChatMessageHandler(
                this, mcpClient, httpClient, objectMapper, sessionId, localMode,
                chatHistory, chatMemory, sessionMetrics, renderer, ascii, agenticLoop,
                backgroundTaskManager, messageQueue, cancelSignal, pendingAttachments,
                reminderManager, continueManager);
        if (directClient != null) {
            // Set on every handler: initializeInteractive replaces the first one.
            messageHandler.setRunningTurnInjector(directClient::injectIntoClaudeTurn);
        }
        this.queueManager = new MessageQueueManager(
                this, messageQueue, messageHandler, backgroundTaskManager, sessionMetrics,
                renderer, ascii, autoDequeueEnabled);

        this.lifecycleManager = new SessionLifecycleManager(
                this, sessionId, localMode, chatHistory, sessionMetrics, renderer,
                ascii, agenticLoop, agentRegistry, toolRegistry);

        this.commandRouter = new ChatCommandRouter(
                this, messageHandler, queueManager, lifecycleManager,
                mcpClient, objectMapper, sessionId, localMode,
                chatHistory, sessionMetrics, renderer, ascii,
                agentRegistry, skillRegistry, roleManager,
                toolRegistry, permissionService, agenticLoop,
                backgroundTaskManager, processManager, statusBar,
                pendingAttachments, reminderManager);
    }

    private AuxiliaryChatRepl createModelAuxiliaryRepl(
            AuxiliaryChatRepl.Kind kind,
            String providerOverride,
            String apiKeyOverride,
            String modelOverride,
            String baseUrlOverride) {
        ChatConfig baseChatConfig = chatConfig != null
                ? chatConfig : ChatConfig.loadOrFromEnv(workingDirectory);
        if (baseChatConfig == null) {
            return AuxiliaryChatRepl.observer(kind, "model client unavailable");
        }

        DirectLlmClient client = JudgeBackendFactory.createDirectJudgeClient(
                baseChatConfig, providerOverride, apiKeyOverride, modelOverride, baseUrlOverride,
                HarnessConfig.load(objectMapper).getJudgeEffort(), objectMapper, workingDirectory);
        if (client == null) {
            return AuxiliaryChatRepl.observer(kind, "model client unavailable");
        }
        AuxiliaryChatRepl repl = AuxiliaryChatRepl.modelBacked(kind, client, null);
        bindAuxiliaryUsageJournal(repl);
        return repl;
    }

    private Path judgeConversationsDir() {
        Path transcriptFile = chatHistory != null ? chatHistory.getTranscriptFile() : null;
        return transcriptFile != null ? transcriptFile.getParent() : UsageCostCommand.defaultConversations();
    }

    private void bindAuxiliaryUsageJournal(AuxiliaryChatRepl repl) {
        if (repl == null) return;
        Path dir = judgeConversationsDir();
        if (dir == null || sessionId == null || sessionId.isBlank()) return;
        ChatSessionMetrics parentMetrics = sessionMetrics;
        repl.bindUsageJournal(dir, workingDirectory, sessionId,
                parentMetrics != null ? parentMetrics::currentUsageTurn : null);
    }

    private JudgeBackend boundedJudgeBackend(
            AuxiliaryChatRepl repl, HarnessConfig config) {
        ChatConfig effectiveChatConfig = chatConfig != null
                ? chatConfig : ChatConfig.loadOrFromEnv(workingDirectory);
        JudgeBackend wrapped = JudgeBackendFactory.withResilience(
                repl.verdictBackend(), config, objectMapper,
                effectiveChatConfig, workingDirectory);
        if (wrapped instanceof ResilientJudgeBackend resilient) {
            resilient.setAuthRefreshHook(this::maybeRefreshJudgeAfterAuthFailure);
            if ("enforcer".equals(repl.id())) {
                activeEnforcerResilient = resilient;
            } else if ("judge".equals(repl.id())) {
                activeJudgeResilient = resilient;
            }
        }
        return wrapped;
    }

    private void maybeRefreshJudgeAfterAuthFailure() {
        long now = System.currentTimeMillis();
        long prev = lastJudgeAuthRefreshMs.get();
        if (now - prev < 5_000L || !lastJudgeAuthRefreshMs.compareAndSet(prev, now)) {
            return;
        }
        refreshJudgeBackends("auth-refresh");
    }

    private <T> T callInSession(java.util.concurrent.Callable<T> callback) {
        try {
            return sessionContext.wrapCallable(callback).call();
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("Session callback failed", failure);
        }
    }

    private boolean withSessionContext(java.util.function.BooleanSupplier callback) {
        boolean[] result = new boolean[1];
        sessionContext.wrap(() -> result[0] = callback.getAsBoolean()).run();
        return result[0];
    }

    private void attachAuxiliaryRepl(AuxiliaryChatRepl auxiliaryRepl) {
        if (auxiliaryRepl == null) return;
        auxiliaryRepl.setMainChatControl((source, feedback, interrupt) ->
                withSessionContext(() -> submitAuxiliaryFeedback(source, feedback, interrupt)));
        auxiliaryRepl.addChangeListener(sessionContext.wrap(this::requestAuxiliaryActivityRedraw));
        activityPanel.registerAuxiliaryRepl(auxiliaryRepl);
        // Bind the supervisory session's token accounting so aggregate surfaces
        // (top bar judge tag, session summary, metrics JSON) include judge cost.
        // Guarded: judge REPLs attach during construction before sessionMetrics exists;
        // the listener registration below binds them once metrics come online.
        ChatSessionMetrics currentMetrics = sessionMetrics;
        if (auxiliaryRepl.metrics() != null && currentMetrics != null) {
            currentMetrics.setJudgeMetrics(auxiliaryRepl.metrics());
            currentMetrics.fireChange();
        }
        refreshTokenSummaries();
    }

    /** Push current token summaries into the top bar (coalesced by the TUI redraw). */
    private void refreshTokenSummaries() {
        KompileTui tuiNow = tui;
        ChatSessionMetrics metricsNow = sessionMetrics;
        if (tuiNow == null || metricsNow == null) return;
        tuiNow.setContextSummary(metricsNow.contextTokenSummary());
        tuiNow.setTokenSummary(metricsNow.compactTokenSummary());
        tuiNow.setJudgeTokenSummary(judgeReplTokenSummary());
    }

    /** Aggregate judge summary across the live judge/enforcer/direction REPLs, empty when none ran. */
    private String judgeReplTokenSummary() {
        StringBuilder sb = new StringBuilder();
        AuxiliaryChatRepl judgeChat = judgeRepl;
        if (judgeChat != null) {
            String s = judgeChat.tokenSummary();
            if (!s.isEmpty()) sb.append(s);
        }
        AuxiliaryChatRepl enforcer = enforcerRepl;
        if (enforcer != null) {
            String s = enforcer.tokenSummary();
            if (!s.isEmpty()) {
                if (sb.length() > 0) sb.append(" \u00b7 ");
                sb.append(s);
            }
        }
        AuxiliaryChatRepl direction = directionRepl;
        if (direction != null) {
            String s = direction.tokenSummary();
            if (!s.isEmpty()) {
                if (sb.length() > 0) sb.append(" \u00b7 ");
                sb.append(s);
            }
        }
        return sb.toString();
    }

    /**
     * Attach the session judgement log to every live judge so /judge judgements sees
     * verdicts from the inline enforcer judge and any later-loaded replacement.
     */
    private void attachJudgeControlLog(
            ai.kompile.cli.main.chat.enforcer.JudgementLog judgementLog) {
        if (enforcerJudge != null) {
            enforcerJudge.setJudgementLog(judgementLog);
        }
    }

    // ── Judge control accessors (used by ChatCommandRouter /judge) ────────────

    public ai.kompile.cli.main.chat.enforcer.JudgeControl getJudgeControl() {
        return judgeControl;
    }

    public boolean isJudgeGloballyEnabled() {
        return judgeGloballyEnabled;
    }

    public boolean isJudgeSessionEnabled() {
        return judgeControl.isEnabled();
    }

    /** Enable/disable judge evaluation/intervention without disabling judge chat. */
    public boolean setJudgeSessionEnabled(boolean enabled) {
        if (enabled && !judgeGloballyEnabled) {
            return false;
        }
        judgeControl.setEnabled(enabled);
        agenticLoop.setWorkflowSessionEnabled(enabled);
        recordSupervisorActivity("[state] " + (enabled ? "ready" : "disabled for this session"));
        return true;
    }

    /** Apply the persistent evaluation/intervention switch immediately to this REPL. */
    public void setJudgeGloballyEnabled(boolean enabled) {
        judgeGloballyEnabled = enabled;
        judgeControl.setEnabled(enabled);
        agenticLoop.setWorkflowGlobalEnabled(enabled);
        agenticLoop.setWorkflowSessionEnabled(enabled);
        if (performanceHarness != null) {
            performanceHarness.setJudgeGlobalEnabled(enabled);
        }
        if (enabled) {
            agenticLoop.reloadWorkflowConfiguration();
            loadInlineEnforcer(workingDirectory, true);
            loadDirectionJudge(workingDirectory);
            loadDeflectionMonitor(workingDirectory);
        } else {
            clearJudgePolicy();
        }
        recordSupervisorActivity("[state] globally " + (enabled ? "enabled" : "disabled"));
    }

    /** Re-read all project judge policy components without another activation prompt. */
    public void reloadJudgeConfiguration() {
        if (!judgeGloballyEnabled) {
            clearJudgePolicy();
            return;
        }
        loadInlineEnforcer(workingDirectory, true);
        loadDirectionJudge(workingDirectory);
        loadDeflectionMonitor(workingDirectory);
        agenticLoop.reloadWorkflowConfiguration();
    }

    /** Remove active project policy/direction components while retaining judge chat history. */
    public void clearJudgePolicy() {
        clearInlineJudgePolicy();
        clearDirectionJudge();
        clearDeflectionMonitor();
        agenticLoop.reloadWorkflowConfiguration();
    }

    private void clearInlineJudgePolicy() {
        clearInlineJudgePolicy(false);
    }

    private void clearInlineJudgePolicy(boolean requested) {
        EnforcerJudge previousJudge = enforcerJudge;
        enforcerJudge = null;
        agenticLoop.setInlineEnforcer(null, null, 0);
        agenticLoop.setInlineEnforcerEnabled(requested);
        replaceEnforcerRepl(null);
        if (previousJudge != null) {
            previousJudge.close();
        }
    }

    /** Best-effort verdict history for the /judge judgements subcommand. */
    public java.util.List<ai.kompile.cli.main.chat.enforcer.JudgementRecord> judgeHistory(int limit) {
        java.util.List<ai.kompile.cli.main.chat.enforcer.JudgementRecord> all =
                ai.kompile.cli.main.chat.enforcer.JudgementLog.readAll(sessionId);
        if (limit > 0 && all.size() > limit) {
            return all.subList(all.size() - limit, all.size());
        }
        return all;
    }

    /** Continue the judge-side conversation without enabling intervention. */
    public String sendToJudge(String message) {
        // Prefer the visible quality-judge REPL so the conversation appears in the
        // same transcript that now also carries enforcer activity.
        if (judgeRepl != null && judgeRepl.isAvailable()) {
            try {
                return judgeRepl.generate(message,
                        ai.kompile.cli.main.chat.enforcer.EnforcerJudge.CHAT_SYSTEM_PROMPT);
            } catch (Exception e) {
                return "[judge chat failed: " + e.getMessage() + "]";
            }
        }

        EnforcerJudge judge = enforcerJudge;
        if (judge != null && judge.isAvailable()) {
            try {
                judgeRepl.observe("[judge chat via policy backend]\n> " + message);
                String response = judge.chatWithJudge(message);
                judgeRepl.observe(response);
                return response;
            } catch (Exception e) {
                judgeRepl.observe("[judge chat error] " + e.getMessage());
                return "[judge chat failed: " + e.getMessage() + "]";
            }
        }
        return "[no judge backend is available — configure the harness judge or run /judge init]";
    }

    /** Human-readable judge backend summary for /judge status. */
    public String describeJudge() {
        if (judgeRepl != null && judgeRepl.isAvailable()) {
            return "harness judge · " + judgeRepl.status() + " · " + judgeRepl.describe();
        }
        EnforcerJudge judge = enforcerJudge;
        if (judge != null && judge.isAvailable()) {
            return "policy judge · " + judge.judgeStatus();
        }
        return "no judge backend — configure the harness judge or run /judge on";
    }

    public boolean isJudgeChatAvailable() {
        if (judgeRepl != null && judgeRepl.isAvailable()) return true;
        EnforcerJudge judge = enforcerJudge;
        return judge != null && judge.isAvailable();
    }

    /** Non-secret description of the active judge credential route for /judge status. */
    public String describeJudgeAuth() {
        AuxiliaryChatRepl enforcer = enforcerRepl;
        if (enforcer != null && enforcer.isAvailable()) {
            return enforcer.authRoute();
        }
        AuxiliaryChatRepl judge = judgeRepl;
        if (judge != null && judge.isAvailable()) {
            return judge.authRoute();
        }
        return chatConfig != null ? chatConfig.describeAuthRoute() : "none";
    }

    /** Effective per-call deadline summary for /judge status. */
    public String describeJudgeDeadline() {
        ResilientJudgeBackend resilient = activeEnforcerResilient != null ? activeEnforcerResilient : activeJudgeResilient;
        if (resilient != null && resilient.deadlineMs() > 0) {
            return (resilient.deadlineMs() / 1000L) + "s";
        }
        HarnessConfig cfg = HarnessConfig.load(objectMapper);
        return (cfg.getJudgeDeadlineMs() / 1000L) + "s (CLI process: " + (cfg.getJudgeProcessDeadlineMs() / 1000L) + "s)";
    }

    /** Live judge health counters (calls, timeouts, auth failures, last error) for /judge status. */
    public String describeJudgeHealth() {
        ResilientJudgeBackend resilient = activeEnforcerResilient != null ? activeEnforcerResilient : activeJudgeResilient;
        if (resilient == null) {
            return "idle";
        }
        ResilientJudgeBackend.HealthSnapshot h = resilient.healthSnapshot();
        if (h.calls() == 0) {
            return "ready (no calls yet)";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(h.successes()).append('/').append(h.calls()).append(" ok");
        if (h.timeouts() > 0) sb.append(" · ").append(h.timeouts()).append(" timeout").append(h.timeouts() == 1 ? "" : "s");
        if (h.authFailures() > 0) sb.append(" · ").append(h.authFailures()).append(" auth failure").append(h.authFailures() == 1 ? "" : "s");
        if (h.otherFailures() > 0) sb.append(" · ").append(h.otherFailures()).append(" error").append(h.otherFailures() == 1 ? "" : "s");
        if (h.lastLatencyMs() > 0) sb.append(" · last ").append(h.lastLatencyMs()).append("ms");
        if (h.lastFailureReason() != null && !h.lastFailureReason().isBlank()) {
            String snippet = h.lastFailureReason().replace('\n', ' ').trim();
            if (snippet.length() > 100) snippet = snippet.substring(0, 100) + "...";
            sb.append(" · last failure [").append(h.lastErrorKind()).append("]: ").append(snippet);
        }
        return sb.toString();
    }

    /** Compact in-session judge token & cost summary across all judge lanes. */
    public String judgeSessionCostSummary() {
        long calls = 0;
        long input = 0;
        long output = 0;
        long cacheRead = 0;
        long cacheWrite = 0;
        double usd = 0.0;
        boolean priced = false;
        for (AuxiliaryChatRepl lane : new AuxiliaryChatRepl[]{judgeRepl, enforcerRepl, directionRepl}) {
            if (lane == null || lane.metrics() == null) continue;
            ChatSessionMetrics m = lane.metrics();
            calls += m.getJudgeCallCount();
            input += m.getInputTokens();
            output += m.getOutputTokens();
            cacheRead += m.getCacheReadTokens();
            cacheWrite += m.getCacheCreationTokens();
            if (m.getPricedRequestCount() > 0) {
                priced = true;
                usd += m.getCostUsd();
            }
        }
        if (calls == 0 && input + output + cacheRead + cacheWrite == 0) {
            return "no calls recorded yet (run /judge cost for full breakdown)";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(calls).append(calls == 1 ? " call" : " calls");
        long total = input + output + cacheRead + cacheWrite;
        if (total > 0) {
            sb.append(" · ").append(FormatUtils.formatNumber(total)).append(" tokens")
                    .append(" (in ").append(FormatUtils.formatNumber(input))
                    .append(" · out ").append(FormatUtils.formatNumber(output)).append(")");
        }
        if (priced) {
            sb.append(" · ").append(UsageCostSummary.usd(usd));
        }
        return sb.toString();
    }

    /**
     * Rebuild all judge backends (harness judge, inline enforcer, direction judge, tool judge)
     * from the current live {@link ChatConfig}, {@link HarnessConfig}, and {@code auth.json},
     * evicting stale pooled subprocesses and credentials.
     */
    public synchronized void refreshJudgeBackends(String reason) {
        PersistentJudgeProcessPool.invalidateAll();
        HarnessConfig harnessConfig = HarnessConfig.load(objectMapper);
        AuxiliaryChatRepl previousJudgeRepl = this.judgeRepl;
        AuxiliaryChatRepl nextJudgeRepl = harnessConfig.isEnabled() && harnessConfig.isJudgeEnabled()
                ? createModelAuxiliaryRepl(
                        AuxiliaryChatRepl.Kind.JUDGE,
                        harnessConfig.getJudgeProvider(), harnessConfig.getJudgeApiKey(),
                        harnessConfig.getJudgeModel(), harnessConfig.getJudgeBaseUrl())
                : AuxiliaryChatRepl.observer(AuxiliaryChatRepl.Kind.JUDGE, "disabled");
        attachAuxiliaryRepl(nextJudgeRepl);
        this.judgeRepl = nextJudgeRepl;
        if (performanceHarness != null) {
            performanceHarness.replaceJudgeBackend(boundedJudgeBackend(nextJudgeRepl, harnessConfig));
        } else {
            JudgeLlmEvaluator previousDirect = this.directToolJudge;
            this.directToolJudge = nextJudgeRepl.isAvailable()
                    ? new JudgeLlmEvaluator(boundedJudgeBackend(nextJudgeRepl, harnessConfig), objectMapper)
                    : null;
            if (previousDirect != null) {
                try { previousDirect.close(); } catch (RuntimeException ignored) { }
            }
        }
        if (previousJudgeRepl != null && previousJudgeRepl != nextJudgeRepl) {
            saveAuxiliaryMetricsFile(previousJudgeRepl, "judge");
            try { previousJudgeRepl.close(); } catch (RuntimeException ignored) { }
        }
        if (enforcerJudge != null || agenticLoop.isInlineEnforcerEnabled()) {
            loadInlineEnforcer(workingDirectory, agenticLoop.isInlineEnforcerEnabled());
        }
        if (directionJudge != null) {
            loadDirectionJudge(workingDirectory);
        }
        recordSupervisorActivity("[judge] refreshed backends (" + reason + ") · " + describeJudge()
                + " · auth=" + describeJudgeAuth());
    }

    /** Restart and rebuild all judge backends with fresh credentials from live config and auth.json. */
    public String restartJudge() {
        refreshJudgeBackends("manual-restart");
        EnforcerJudge judge = enforcerJudge;
        String detail = judge != null ? judge.describe() : describeJudge();
        return "Judge backends restarted with live credentials: " + detail + " · auth=" + describeJudgeAuth();
    }

    /** Switch the inline enforcer judge to another CLI agent (no-op when not loaded). */
    public String modifyJudge(String selection) {
        EnforcerJudge judge = enforcerJudge;
        if (judge == null) {
            return "No policy judge is loaded — nothing to modify. "
                    + "Use /judge on to load one first.";
        }
        return judge.modifyJudge(selection);
    }

    private void replaceEnforcerRepl(AuxiliaryChatRepl replacement) {
        AuxiliaryChatRepl previous = enforcerRepl;
        enforcerRepl = replacement;
        if (previous != null && previous != replacement) {
            ChatSessionMetrics currentMetrics = sessionMetrics;
            if (currentMetrics != null && currentMetrics.getJudgeMetrics() == previous.metrics()) {
                currentMetrics.setJudgeMetrics(replacement != null ? replacement.metrics() : null);
                currentMetrics.fireChange();
            }
            previous.close();
        }
        if (replacement != null) {
            attachAuxiliaryRepl(replacement);
        }
    }

    private void requestAuxiliaryActivityRedraw() {
        auxiliaryActivityRedraw.run();
    }

    private boolean submitAuxiliaryFeedback(
            String source, String feedback, boolean interrupt) {
        ChatMessageHandler handler = messageHandler;
        if (handler == null || feedback == null || feedback.isBlank()) return false;
        String message = "[" + source + " feedback]\n" + feedback.strip();
        return handler.handleUserFeedback(message, interrupt);
    }

    private boolean forwardSupervisorFeedback(
            String source, String feedback, boolean interrupt) {
        recordSupervisorFeedback(source, feedback, interrupt);
        return submitAuxiliaryFeedback(source, feedback, interrupt);
    }

    private void recordSupervisorActivity(String event) {
        appendSupervisorActivity(judgeRepl, event);
    }

    static void appendSupervisorActivity(AuxiliaryChatRepl repl, String event) {
        if (repl == null || event == null || event.isBlank()) return;
        if (event.startsWith("[enforcer state] ")) {
            // Inline tool-call policy readiness (AgenticChatLoop's enforcer lane) is a
            // separate concept from the judge's own "[state]" below — pass it through
            // labeled as the enforcer so the judge transcript never claims the judge
            // itself is disabled just because the (often unconfigured) enforcer policy
            // is off.
            repl.observe(event);
        } else if (event.startsWith("[state] ")) {
            repl.observe("[judge state] "
                    + event.substring("[state] ".length()).strip());
        } else if (event.startsWith("[judge ")
                || event.startsWith("[direction]")) {
            repl.observe(event);
        } else if (event.startsWith("[enforcer ")) {
            repl.observe("[judge " + event.substring("[enforcer ".length()));
        } else {
            repl.observe("[judge] " + event);
        }
    }

    private void recordSupervisorFeedback(
            String source, String feedback, boolean interrupt) {
        if (feedback == null || feedback.isBlank()) return;
        judgeRepl.observe("[judge feedback -> main"
                + (interrupt ? " · interrupt" : "") + "]\n" + feedback.strip());
    }

    private void closeAuxiliaryRepls() {
        closeAuxiliaryRepls(false);
    }

    private void closeAuxiliaryRepls(boolean asyncClear) {
        saveAuxiliaryMetricsFile(judgeRepl, "judge");
        saveAuxiliaryMetricsFile(enforcerRepl, "enforcer");
        saveAuxiliaryMetricsFile(directionRepl, "direction");
        PerformanceHarness harness = performanceHarness;
        JudgeLlmEvaluator toolJudge = directToolJudge;
        EnforcerJudge judge = enforcerJudge;
        AuxiliaryChatRepl judgeChat = judgeRepl;
        AuxiliaryChatRepl enforcer = enforcerRepl;
        AuxiliaryChatRepl direction = directionRepl;
        ai.kompile.cli.main.chat.enforcer.DirectionJudge dj = directionJudge;
        Runnable closeWork = () -> {
            if (harness != null) harness.shutdown();
            if (toolJudge != null) toolJudge.close();
            if (judge != null) judge.close();
            if (judgeChat != null) judgeChat.close();
            if (enforcer != null) enforcer.close();
            if (direction != null) direction.close();
            if (dj != null) dj.close();
        };
        if (asyncClear && ((harness != null && harness.isInitialized())
                || toolJudge != null || judge != null
                || enforcer != null || direction != null || dj != null
                || (judgeChat != null && judgeChat.isAvailable()))) {
            submitAsyncClearTeardown(closeWork);
        } else {
            closeWork.run();
        }
    }

    /** Persist a supervisory session's token metrics next to the transcript, if any were recorded. */
    private void saveAuxiliaryMetricsFile(AuxiliaryChatRepl repl, String label) {
        if (repl == null || repl.metrics() == null) return;
        if (!repl.metrics().hasActualTokenCounts() && repl.metrics().getJudgeCallCount() == 0) return;
        try {
            Path transcriptFile = chatHistory.getTranscriptFile();
            if (transcriptFile == null) return;
            Path metricsFile = transcriptFile.resolveSibling(
                    sessionId + "." + label + ".metrics.json");
            repl.metrics().saveToFile(metricsFile, objectMapper);
        } catch (Exception e) {
            // Metrics persistence is best-effort; supervision must not fail on it.
        }
    }

    /** Package-private seam for tests to observe/intercept asynchronous context metadata refresh. */
    static volatile Consumer<ChatConfig> contextMetadataRefresher =
            ai.kompile.cli.main.chat.config.ModelDiscoveryHttp::refreshContextMetadata;

    private void refreshProviderContextMetadata() {
        if (directClient == null || chatConfig == null) return;
        try {
            // Apply cached/static limits immediately (0 ms I/O) before starting the prompt.
            agenticLoop.refreshCompactionPolicy();
        } catch (RuntimeException ignored) {
            // Best-effort initial policy refresh.
        }
        if (!ai.kompile.cli.main.chat.config.ModelDiscoveryHttp.needsContextMetadataRefresh(chatConfig)) {
            return;
        }
        ChatConfig snapshot = chatConfig.copy();
        Consumer<ChatConfig> refresher = contextMetadataRefresher;
        Thread refresh = new Thread(() -> {
            try {
                refresher.accept(snapshot);
                if (!resourcesClosed.get() && !interactiveFinished) {
                    agenticLoop.refreshCompactionPolicy();
                    sessionContext.wrap(this::refreshTokenSummaries).run();
                }
            } catch (RuntimeException ignored) {
                // Discovery is bounded and optional; the provider's next usage report still wins.
            }
        }, "chat-metadata-refresh");
        refresh.setDaemon(true);
        metadataRefreshThread = refresh;
        refresh.start();
    }

    private void cancelMetadataRefresh() {
        Thread refresh = metadataRefreshThread;
        metadataRefreshThread = null;
        if (refresh != null && refresh.isAlive()) {
            refresh.interrupt();
        }
    }

    private void activateAuxiliarySupervision() {
        if (!auxiliarySupervisionActive.compareAndSet(false, true)) return;
        if (performanceHarness != null) {
            agenticLoop.setPerformanceHarness(performanceHarness);
            agenticLoop.setJudgeToolCallInterceptor((userPrompt, assistantContext,
                                                      toolName, toolInput) ->
                    callInSession(() -> performanceHarness.evaluateToolCall(
                            userPrompt, assistantContext, toolName, toolInput)));
        } else if (directToolJudge != null) {
            directToolJudge.setGuidanceSupplier(() -> callInSession(judgeControl::getGuidance));
            agenticLoop.setJudgeToolCallInterceptor((userPrompt, assistantContext, toolName, toolInput) ->
                    callInSession(() -> evaluateDirectToolCall(userPrompt, assistantContext, toolName, toolInput)));
        }
    }

    private EnforcerToolCallDecision evaluateDirectToolCall(
            String userPrompt, String assistantContext,
            String toolName, String toolInput) {
        try {
            return directToolJudge.evaluateToolCall(
                    userPrompt, assistantContext, toolName, toolInput);
        } catch (Exception failure) {
            return EnforcerToolCallDecision.allow(
                    "Quality judge failed open: " + failure.getMessage());
        }
    }

    // ── Judge policy loading (called from /judge and at deterministic startup) ──

    /** Explicitly load and enable the configured project judge policy. */
    public void loadInlineEnforcer(Path workDir) {
        loadInlineEnforcer(workDir, true);
    }

    private void loadInlineEnforcer(Path workDir, boolean enable) {
        EnforcerConfig enforcerConfig = EnforcerConfig.load(workDir);
        boolean requested = judgeGloballyEnabled && enable && (enforcerConfig == null
                ? EnforcerConfig.exists(workDir) : enforcerConfig.isEnforcementEnabled());
        if (!requested) {
            clearInlineJudgePolicy();
            return;
        }
        agenticLoop.setInlineEnforcerEnabled(true);
        try {
            if (enforcerConfig == null) throw new IllegalStateException("Configured enforcement policy could not be loaded");
            String rulesText = enforcerConfig.buildRulesText(workDir);
            if (rulesText == null || rulesText.isBlank()) {
                clearInlineJudgePolicy(true);
                recordSupervisorActivity("[configuration error] requested enforcement policy has no readable rules");
                return;
            }

            EnforcerPolicy policy =
                    new EnforcerPolicy(rulesText, enforcerConfig.getMaxCorrections(), false);
            EnforcerEvaluator evaluator;
            EnforcerJudge replacementJudge = null;
            AuxiliaryChatRepl replacement = null;
            if (enforcerConfig.isKeywordMode()) {
                evaluator = KeywordEnforcerEvaluator.fromPolicy(
                        policy, objectMapper, enforcerConfig);
            } else {
                replacement = createModelAuxiliaryRepl(
                        AuxiliaryChatRepl.Kind.ENFORCER,
                        enforcerConfig.getJudgeProvider(), enforcerConfig.getJudgeApiKey(),
                        enforcerConfig.getJudgeModel(), enforcerConfig.getJudgeBaseUrl());
                HarnessConfig judgeConfig = HarnessConfig.load(objectMapper);
                if (replacement.isAvailable()) {
                    replacementJudge = new EnforcerJudge(
                            boundedJudgeBackend(replacement, judgeConfig), objectMapper,
                            () -> judgeControl.hasGuidance() ? judgeControl.getGuidance() : null);
                    evaluator = replacementJudge;
                } else {
                    replacement.close();
                    replacement = null;
                    evaluator = null;
                }
            }

            if (evaluator != null && evaluator.isAvailable()) {
                EnforcerJudge previousJudge = enforcerJudge;
                enforcerJudge = replacementJudge;
                replaceEnforcerRepl(replacement);
                if (previousJudge != null && previousJudge != replacementJudge) {
                    previousJudge.close();
                }
                if (enforcerJudge != null) {
                    // Keep the dedicated enforcer judge on the shared session log so
                    // /judge judgements sees its verdicts (chat lane + tool verdicts).
                    enforcerJudge.setJudgementLog(
                            ai.kompile.cli.main.chat.enforcer.JudgementLog.forSession(sessionId));
                }
                agenticLoop.setInlineEnforcer(evaluator, policy, enforcerConfig.getMaxCorrections());
                agenticLoop.setInlineEnforcerEnabled(enable);
            } else {
                clearInlineJudgePolicy(true);
                recordSupervisorActivity("[configuration error] no usable judge policy evaluator");
            }
        } catch (Exception e) {
            clearInlineJudgePolicy(true);
            recordSupervisorActivity("[configuration error] " + e.getMessage());
        }
    }

    // ── Direction judge loading (called at startup and from /judge reload) ──

    /**
     * Construct and bind the direction judge when — and only when — the project enforcer
     * config explicitly sets {@code directionMonitoring=true}. A config without that flag,
     * a missing judge backend, or any construction failure leaves direction monitoring OFF;
     * nothing here can enable it implicitly.
     */
    public void loadDirectionJudge(Path workDir) {
        EnforcerConfig enforcerConfig = EnforcerConfig.load(workDir);
        if (!judgeGloballyEnabled || enforcerConfig == null
                || !enforcerConfig.isDirectionMonitoring()) {
            clearDirectionJudge();
            return;
        }
        try {
            AuxiliaryChatRepl replacement = createModelAuxiliaryRepl(
                    AuxiliaryChatRepl.Kind.DIRECTION,
                    enforcerConfig.getJudgeProvider(), enforcerConfig.getJudgeApiKey(),
                    enforcerConfig.getJudgeModel(), enforcerConfig.getJudgeBaseUrl());
            if (!replacement.isAvailable()) {
                replacement.close();
                clearDirectionJudge();
                recordSupervisorActivity("[direction] unavailable — no judge backend; "
                        + "staying OFF");
                return;
            }
            ai.kompile.cli.main.chat.enforcer.DirectionJudge.Options options =
                    new ai.kompile.cli.main.chat.enforcer.DirectionJudge.Options(
                            enforcerConfig.getDirectionGoal(),
                            enforcerConfig.getDirectionCheckEvery(),
                            enforcerConfig.getDirectionMaxRedirects(),
                            enforcerConfig.isDirectionReportOnly(),
                            enforcerConfig.getDirectionConfidenceThreshold(),
                            enforcerConfig.getDirectionCrossTurnDriftLimit());
            ai.kompile.cli.main.chat.enforcer.DirectionJudge replacementJudge =
                    new ai.kompile.cli.main.chat.enforcer.DirectionJudge(
                            boundedJudgeBackend(replacement, HarnessConfig.load(objectMapper)),
                            objectMapper, options);
            replacementJudge.setJudgementLog(
                    ai.kompile.cli.main.chat.enforcer.JudgementLog.forSession(sessionId));
            replacementJudge.bindStateFile(
                    ai.kompile.cli.main.chat.enforcer.JudgementLog.sessionDir(sessionId)
                            .resolve("direction-state.json"));
            replacementJudge.setGuidanceSupplier(() -> callInSession(() -> judgeControl.hasGuidance()
                    ? judgeControl.getGuidance() : null));
            agenticLoop.setDirectionJudge(replacementJudge);
            AuxiliaryChatRepl previousRepl = directionRepl;
            directionRepl = replacement;
            ai.kompile.cli.main.chat.enforcer.DirectionJudge previousJudge = directionJudge;
            directionJudge = replacementJudge;
            if (previousRepl != null && previousRepl != replacement) {
                previousRepl.close();
            }
            if (previousJudge != null && previousJudge != replacementJudge) {
                previousJudge.close();
            }
            recordSupervisorActivity("[direction] enabled · " + replacementJudge.describe()
                    + " · every " + options.checkEvery() + " iterations"
                    + " · confidence >= " + options.confidenceThreshold()
                    + (options.crossTurnDriftLimit() == 0
                            ? " · cross-turn off"
                            : " · cross-turn " + options.crossTurnDriftLimit())
                    + (options.reportOnly() ? " · report-only" : ""));
        } catch (Exception e) {
            clearDirectionJudge();
            recordSupervisorActivity("[direction] configuration error: " + e.getMessage());
        }
    }

    private void clearDirectionJudge() {
        ai.kompile.cli.main.chat.enforcer.DirectionJudge previousJudge = directionJudge;
        AuxiliaryChatRepl previousRepl = directionRepl;
        directionJudge = null;
        directionRepl = null;
        agenticLoop.setDirectionJudge(null);
        if (previousJudge != null) previousJudge.close();
        if (previousRepl != null) previousRepl.close();
    }

    /** The live direction judge, or null when direction monitoring is off. */
    public ai.kompile.cli.main.chat.enforcer.DirectionJudge getDirectionJudge() {
        return directionJudge;
    }

    // ── Deflection monitor loading (called at startup and from /judge reload) ──

    /**
     * Construct and bind the deflection monitor when — and only when — the project enforcer
     * config explicitly sets {@code deflectionDetection=true}. A config without that flag
     * or any construction failure leaves deflection monitoring OFF; nothing here can enable
     * it implicitly. Deterministic-only: no judge backend is needed, so unlike
     * {@link #loadDirectionJudge} this never fails for lack of a model.
     */
    public void loadDeflectionMonitor(Path workDir) {
        EnforcerConfig enforcerConfig = EnforcerConfig.load(workDir);
        if (!judgeGloballyEnabled || enforcerConfig == null
                || !enforcerConfig.isDeflectionDetection()
                || "off".equalsIgnoreCase(enforcerConfig.getDeflectionMode())) {
            clearDeflectionMonitor();
            return;
        }
        try {
            var options = new ai.kompile.cli.main.chat.enforcer.deflection.DeflectionMonitor.Options(
                    enforcerConfig.getDeflectionMode(),
                    enforcerConfig.isDeflectionReportOnly(),
                    enforcerConfig.getDeflectionConfidenceThreshold(),
                    enforcerConfig.getDeflectionMaxCorrections(),
                    enforcerConfig.getDeflectionCrossTurnLimit(),
                    enforcerConfig.isDeflectionRequireReceipts());
            var library = ai.kompile.cli.main.chat.enforcer.deflection.DeflectionPatternLibrary.create(
                    enforcerConfig.getDeflectionExtraPatterns(),
                    enforcerConfig.getDeflectionWhitelistPhrases());
            var detector = new ai.kompile.cli.main.chat.enforcer.deflection.DeflectionDetector(
                    library,
                    new ai.kompile.cli.main.chat.enforcer.deflection.DeflectionDetector.Options(
                            enforcerConfig.getDeflectionConfidenceThreshold(),
                            enforcerConfig.isDeflectionRequireReceipts()));
            var monitor = new ai.kompile.cli.main.chat.enforcer.deflection.DeflectionMonitor(
                    detector, options,
                    ai.kompile.cli.main.chat.enforcer.JudgementLog.forSession(sessionId));
            agenticLoop.setDeflectionMonitor(monitor, options.maxCorrections());
            recordSupervisorActivity("[deflection] enabled · mode=" + options.mode()
                    + " · threshold=" + options.confidenceThreshold()
                    + " · corrections " + options.maxCorrections()
                    + (options.crossTurnLimit() == 0
                            ? " · cross-turn off"
                            : " · cross-turn " + options.crossTurnLimit())
                    + (options.reportOnly() ? " · report-only" : " · enforcing"));
        } catch (Exception e) {
            clearDeflectionMonitor();
            recordSupervisorActivity("[deflection] configuration error: " + e.getMessage());
        }
    }

    private void clearDeflectionMonitor() {
        agenticLoop.setDeflectionMonitor(null, 0);
    }

    /** The live deflection monitor, or null when deflection monitoring is off. */
    public ai.kompile.cli.main.chat.enforcer.deflection.DeflectionMonitor getDeflectionMonitor() {
        return agenticLoop.getDeflectionMonitor();
    }

    // ── Main REPL loop ────────────────────────────────────────────────────────

    /**
     * Execute exactly one crawl instruction without constructing JLine or the TUI.
     * The same agentic loop, tool registry, transcript, checkpoint store and
     * lifecycle cleanup used by the interactive command are retained for CI and
     * production automation.
     */
    public void runHeadless(String message) throws Exception {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("Headless crawl message must not be blank");
        }
        refreshProviderContextMetadata();
        activateAuxiliarySupervision();
        lifecycleManager.restoreSession();
        chatHistory.open(baseUrl != null ? baseUrl : "(local)", agentName, ragEnabled,
                workingDirectory);
        restoreSessionTitle();
        sessionMetrics.enableLivePersistence(chatHistory.getTranscriptFile().resolveSibling(
                sessionId + ".metrics.json"), objectMapper);
        sessionMetrics.enableUsageJournal(TokenUsageJournal.pathFor(
                chatHistory.getTranscriptFile().getParent(), sessionId), workingDirectory);
        bindAuxiliaryUsageJournal(judgeRepl);
        bindAuxiliaryUsageJournal(enforcerRepl);
        bindAuxiliaryUsageJournal(directionRepl);
        lifecycleManager.registerSession();
        lifecycleManager.syncSessionTitle(currentSessionTitle());
        registerProjectActivityPresence();
        if (!localMode) {
            try {
                cachedTools = mcpClient.listTools();
            } catch (Exception e) {
                cachedTools = List.of();
            }
        } else {
            cachedTools = List.of();
        }

        try {
            initializeSessionTitleFromPrompt(message);
            String effectiveMessage = skillRegistry.resolveInvocation(message)
                    .map(SkillRegistry.SkillInvocation::prompt)
                    .orElse(message);
            messageHandler.handleChatMessage(effectiveMessage);
            if (crawlRunStore != null && runController != null) {
                crawlRunStore.event("headless_completed", runController.state().name());
            }
        } finally {
            try {
            acceptingProcessWakeups.set(false);
            messageHandler.shutdown();
            closeAuxiliaryRepls();
            processManager.removeMonitorListener(processExitWakeListener);
            stopGeneratingSpinner();
            if (crawlRunStore != null && runController != null) {
                crawlRunStore.checkpoint(runController, "headless_closed");
                crawlRunStore.event("session_closed", runController.state().name());
                crawlRunStore.close();
            }
            lifecycleManager.printSessionSummary(false);
            chatHistory.close();
            if (chatHistory.getTranscriptFile() != null) {
                Path metricsFile = chatHistory.getTranscriptFile().resolveSibling(sessionId + ".metrics.json");
                sessionMetrics.saveToFile(metricsFile, objectMapper);
            }
            exportTranscriptToProject();
            dashboardController.close();
            mcpBundleTools.close();
            mcpLogCleanup.run();
            projectActivityController.close();
            sharedProcessMirror.close();
            processManager.close();
            } finally {
                coordinationManager.shutdown();
                closeDashboardReports();
                closeProcessTimelineBinding();
                timelineLifecycle.close();
            }
        }
    }

    /** Idempotently release project MCP children even when run setup fails early. */
    @Override
    public void close() {
        if (!resourcesClosed.compareAndSet(false, true)) return;
        cancelMetadataRefresh();
        cancelTitleGeneration();
        try {
            if (interactiveInitialized && !interactiveFinished) finishInteractive(false, null);
            else if (!interactiveInitialized) {
                // Startup/role initialization can fail before the first prompt.
                acceptingProcessWakeups.set(false);
                messageHandler.shutdown();
                closeAuxiliaryRepls();
                stopGeneratingSpinner();
                processManager.removeMonitorListener(processExitWakeListener);
                tui.stop();
                if (directClient != null) directClient.close();
                sharedProcessMirror.close();
                processManager.close();
            }
        } finally {
            closeSubagentIdleWatchdog();
            broadcastManager.close();
            coordinationManager.shutdown();
            closeDashboardReports();
            closeProcessTimelineBinding();
            timelineLifecycle.close();
            if (testMilestoneDisplay != null) testMilestoneDisplay.close();
            shutdownScheduledLoops();
            projectActivityController.close();
            dashboardController.close();
            mcpBundleTools.close();
            mcpLogCleanup.run();
        }
    }

    public void run() throws Exception {
        if (hostManaged) throw new IllegalStateException("The multi-session host owns input; do not run another REPL loop");
        Terminal terminal = ChatCompleter.buildSystemTerminal();
        IOException terminalFailure = null;
        boolean normalEnd = false;
        try {
            initializeInteractive(terminal);
            while (submitInteractiveLine(readInteractiveLine())) { }
            normalEnd = true;
        } catch (UserInterruptException | EndOfFileException end) {
            normalEnd = true;
        } catch (IOError failure) {
            terminalFailure = terminalReadFailure(failure);
        } finally {
            try { finishInteractive(normalEnd, terminalFailure); }
            finally { try { terminal.close(); } catch (Exception | IOError ignored) { } }
        }
        if (terminalFailure != null) throw terminalFailure;
    }

    /** Initialize once; a host calls read/submit sequentially, never another run loop. */
    void initializeInteractive(Terminal terminal) throws Exception {
        if (interactiveInitialized) throw new IllegalStateException("Chat already initialized");
        interactiveInitialized = true;
        retainedTerminal = terminal;
        refreshProviderContextMetadata();
        activateAuxiliarySupervision();
        // The real terminal is not available until after JLine is built; attach the
        // title controller below so OSC updates reach the active terminal stream.

        // Open transcript file for writing
        chatHistory.open(baseUrl != null ? baseUrl : "(local)", agentName, ragEnabled,
                workingDirectory);
        restoreSessionTitle();
        sessionMetrics.enableLivePersistence(chatHistory.getTranscriptFile().resolveSibling(
                sessionId + ".metrics.json"), objectMapper);
        sessionMetrics.enableUsageJournal(TokenUsageJournal.pathFor(
                chatHistory.getTranscriptFile().getParent(), sessionId), workingDirectory);
        bindAuxiliaryUsageJournal(judgeRepl);
        bindAuxiliaryUsageJournal(enforcerRepl);
        bindAuxiliaryUsageJournal(directionRepl);
        lifecycleManager.registerSession();
        lifecycleManager.syncSessionTitle(currentSessionTitle());
        registerProjectActivityPresence();

        // Pre-cache tools for completion (server mode only)
        if (!localMode) {
            try {
                cachedTools = mcpClient.listTools();
            } catch (Exception e) {
                cachedTools = List.of();
            }
        } else {
            cachedTools = List.of();
        }

        renderer.attachTerminal(terminal, readyTerminalTitle(defaultTerminalTitle()));
        renderer.updateProcessActivity(titleProcessCount());
        // Clear tracking modes left behind by an older session so the host terminal
        // retains native transcript selection and paste behavior.
        disableTranscriptMouse(terminal);

        // Re-create AsciiRenderer with actual terminal width now that the terminal is available.
        // Panels span the renderer's full width, so it gets the transcript's row width.
        int termW = terminal.getWidth();
        if (termW > 0) {
            this.ascii = new AsciiRenderer(renderer, KompileTui.transcriptColumns(termW));
            // Re-init collaborators so they reference the new ascii instance
            initCollaborators();
        }

        Path historyFile = new File(KompileHome.homeDirectory(),
                hostManaged ? "chat_input_history_" + UUID.nameUUIDFromBytes(
                        sessionId.getBytes(java.nio.charset.StandardCharsets.UTF_8)) : "chat_input_history").toPath();

        InputPaneLineReader reader = new InputPaneLineReader(terminal);
        reader.setCompleter(new ChatCompleter(
                () -> cachedTools,
                () -> skillRegistry.names(),
                () -> agentRegistry.getPrimaryAgents().stream()
                        .map(AgentConfig::getName)
                        .collect(Collectors.toCollection(LinkedHashSet::new)),
                () -> roleManager.getAllRoles().stream()
                        .map(RoleConfig::getName)
                        .collect(Collectors.toCollection(LinkedHashSet::new))
        ));
        reader.setVariable(LineReader.HISTORY_FILE, historyFile);

        retainedReader = reader;
        reader.getHistory().load();
        this.activeReader = reader;
        this.activeTerminal = terminal;
        tui.attachLineReader(reader);

        // Auto-trigger slash command completion as the user types
        ChatCompleter.enableAutoTrigger(reader);
        // Claude Code-style image paste: staged clipboard images join pendingAttachments
        // and the input buffer gets an [Image #N] chip at the cursor.
        ChatCompleter.setImageChipAttacher(this::attachImageFromClipboard);

        // Standard chat owns the activity rows below the input. Down enters them,
        // Up navigates back toward the prompt, Enter opens the selected activity,
        // and Del stops owned work. Normal typing/history remain the fallback.
        bindStandardChatActivityKeys(
                (LineReaderImpl) reader, messageQueue, activityPanel, tui,
                id -> editingQueuedMessageId = id,
                () -> ClipboardUtil.readFromClipboard().orElse(""));

        // Bind Ctrl+B in every possible active JLine map.
        bindBackgroundKey(((LineReaderImpl) reader).getKeyMaps());

        ((LineReaderImpl) reader).getWidgets().put("background-task", new Widget() {
            @Override
            public boolean apply() {
                if (messageHandler.requestBackground()) {
                    BackgroundTaskManager.BackgroundTask task = backgroundTaskManager.getCurrentTask();
                    // Native Claude backgrounding reports its asynchronous acknowledgement
                    // itself and retains the provider's task row, not the parent /jobs row.
                    if (task == null || task.getStatus()
                            != BackgroundTaskManager.BackgroundTask.BackgroundTaskStatus.BACKGROUNDED) return true;
                    int releasedInput = messageHandler.pendingBackgroundInputCount();
                    ChatCompleter.showNotice(renderer.yellow("  ◐ Work backgrounded")
                            + renderer.dim(" [" + (task != null ? task.getId() : "?") + "] · "
                            + (releasedInput > 0 ? releasedInput + " pending message(s) released · " : "")
                            + "Output retained in /jobs; ↓ selects the subagent"));

                }
                return true;
            }
        });

        // Bind cancel key (default: Escape) to cancel in-progress operations.
        // Escape is also the prefix for arrows and EMACS Meta sequences. Keep a short
        // ambiguity window so complete escape sequences still win without making a lone
        // Escape wait for JLine's one-second default.
        LineReaderImpl lineReader = (LineReaderImpl) reader;
        // The ambiguity variable is read while JLine builds its default maps; set the
        // timeout on each existing map as well so a bare Escape is dispatched promptly.
        for (KeyMap<Binding> keyMap : lineReader.getKeyMaps().values()) {
            if (keyMap != null) {
                keyMap.setAmbiguousTimeout(80L);
            }
        }
        String cancelKeyBinding = resolveCancelKeyBinding();
        // The active map can be selected by the user's JLine/inputrc setup. Bind
        // every available map so Escape remains a cancellation key in both the
        // default emacs map and vi/inputrc configurations.
        bindCancelKey(lineReader.getKeyMaps(), cancelKeyBinding);

        lineReader.getWidgets().put("cancel-operation", new Widget() {
            @Override
            public boolean apply() {
                if (modelPickerActive || tui.isTemporaryWindowActive()) {
                    // Escape is an interruption for the picker itself. If a model
                    // turn is also active, cancel it the same way before unwinding
                    // the nested picker read.
                    requestCancelFromInput();
                    ChatCompleter.markInterrupted();
                    requestStatusRedraw();
                    throw new UserInterruptException("");
                }
                if (editingQueuedMessageId != null) {
                    String editId = editingQueuedMessageId;
                    editingQueuedMessageId = null;
                    messageQueue.cancelEdit(editId);
                    lineReader.getBuffer().clear();
                    activityPanel.refresh();
                    redisplayWithContent(lineReader, tui);
                    return true;
                }
                boolean cancelled = requestCancelFromInput();
                if (cancelled) {
                    // Keep this in the live status bar rather than printing a
                    // permanent transcript line. Typing the next message clears it.
                    ChatCompleter.markInterrupted();
                    requestStatusRedraw();
                }
                return true;
            }
        });

        // ================================================================
        // Mode-switching hotkeys (Ctrl+X prefix chord)
        // ================================================================

        KeyMap<Binding> emacsKeyMap =
                ((LineReaderImpl) reader).getKeyMaps().get(LineReader.EMACS);
        bindModeSwitchingHotkeys(emacsKeyMap);

        // Ctrl+X P — Toggle planning mode
        ((LineReaderImpl) reader).getWidgets().put("toggle-plan-mode", new Widget() {
            @Override
            public boolean apply() {
                boolean newState = !agenticLoop.isPlanningMode();
                agenticLoop.setPlanningMode(newState);
                tui.setPlanningMode(newState);
                System.out.println();
                if (newState) {
                    System.out.println(renderer.green("  ✓ Planning mode ON"));
                    System.out.println(renderer.dim("    Next message: plan → approve → execute"));
                } else {
                    System.out.println(renderer.yellow("  ○ Planning mode OFF"));
                    System.out.println(renderer.dim("    Messages go directly to the agentic loop"));
                }
                System.out.println();
                System.out.flush();
                chatHistory.logSystem("Planning mode " + (newState ? "enabled" : "disabled") + " (via Ctrl+X P)");
                return true;
            }
        });

        // Ctrl+X T — Show todos / checklist
        ((LineReaderImpl) reader).getWidgets().put("show-todos", new Widget() {
            @Override
            public boolean apply() {
                List<TodoWriteTool.TodoItem> todos = TodoWriteTool.getTodos(sessionId, workingDirectory);
                System.out.println();
                if (todos.isEmpty()) {
                    System.out.println(renderer.dim("  No tasks in the current session."));
                } else {
                    System.out.println(renderer.renderTodoList(todos));
                }
                System.out.println();
                System.out.flush();
                return true;
            }
        });

        // Ctrl+X A — Cycle primary agent (coder → planner → coder)
        ((LineReaderImpl) reader).getWidgets().put("cycle-agent", new Widget() {
            @Override
            public boolean apply() {
                List<AgentConfig> primaries = agentRegistry.getPrimaryAgents();
                if (primaries.size() < 2) return true;

                // Find current index and advance
                int currentIdx = -1;
                for (int i = 0; i < primaries.size(); i++) {
                    if (primaries.get(i).getName().equals(localAgentName)) {
                        currentIdx = i;
                        break;
                    }
                }
                int nextIdx = (currentIdx + 1) % primaries.size();
                AgentConfig nextAgent = primaries.get(nextIdx);
                localAgentName = nextAgent.getName();
                agenticLoop.setAgentConfig(nextAgent);
                // The chat no longer runs as a role.
                roleManager.clearActiveRole();
                sessionMetrics.setAgentName(localAgentName);
                sessionMetrics.setActiveRole(null);
                tui.setAgentName(localAgentName);

                System.out.println();
                System.out.println(renderer.cyan("  ⇄ Agent: " + nextAgent.getDisplayName())
                        + renderer.dim(" — " + nextAgent.getDescription()));
                System.out.println();
                System.out.flush();
                chatHistory.logSystem("Switched agent to: " + localAgentName + " (via Ctrl+X A)");
                return true;
            }
        });

        // Print welcome banner with mode options
        if (localMode) {
            System.out.println(ascii.welcomePanelWithModes(
                    sessionId, localProviderDisplayName(), false, true));
            System.out.println();
            String provider = chatConfig != null ? chatConfig.getProvider() : "unknown";
            String model = chatConfig != null ? chatConfig.getModel() : "unknown";
            System.out.println(renderer.dim("  Mode: local (direct LLM) — " + provider + "/" + model));
            System.out.println(renderer.dim("  All messages use the agentic tool loop with local tools."));
            System.out.println(renderer.dim("  Type /help for commands, /setup to reconfigure."));
        } else {
            System.out.println(ascii.welcomePanelWithModes(sessionId, agentName, ragEnabled, false));
        }

        // Workflow team acknowledgment: the active team, this process's
        // participant identity, and its delegable edges — shown where the
        // session identity is presented.
        ai.kompile.cli.main.chat.workflow.WorkflowSessionContext workflowContext =
                ai.kompile.cli.main.chat.workflow.WorkflowSessionContext.current();
        if (workflowContext != null) {
            WorkflowTeam workflowTeam = workflowContext.snapshot().team();
            String workflowCaller = workflowContext.enforcement().callerParticipant();
            System.out.println(renderer.cyan("  Team: " + workflowTeam.name())
                    + renderer.dim(" — you are '" + workflowCaller + "' ("
                    + workflowTeam.participant(workflowCaller).role()
                    + "); delegation purposes: "
                    + (workflowTeam.routing().isEmpty()
                    ? "none" : workflowTeam.routing().keySet())));
            System.out.println(renderer.dim("  Delegable from you: "
                    + workflowTeam.participant(workflowCaller).delegatesTo()));
        }

        // Show AGENTS.md status
        String agentsMd = agenticLoop.getAgentsMdContent();
        if (agentsMd != null && !agentsMd.isEmpty()) {
            List<Path> files = agenticLoop.getAgentsMdFiles();
            System.out.println(renderer.dim("  Loaded AGENTS.md from: " +
                    files.stream().map(p -> p.getParent().toString()).collect(Collectors.joining(", "))));
            int estimatedInstructionTokens = Math.max(1, agentsMd.length() / 4);
            if (estimatedInstructionTokens > 16_000) {
                System.out.println(renderer.yellow("  Warning: AGENTS.md contributes about "
                        + estimatedInstructionTokens + " tokens before chat history and tools"));
            }
        }

        // Show available subagents
        List<AgentConfig> subagents = agentRegistry.getSubagents();
        long customCount = subagents.stream().filter(AgentConfig::isCustom).count();
        long builtinCount = subagents.size() - customCount;
        StringBuilder agentInfo = new StringBuilder();
        agentInfo.append("  Subagents: ").append(builtinCount).append(" built-in");
        if (customCount > 0) {
            agentInfo.append(", ").append(customCount).append(" custom");
        }
        agentInfo.append(" (");
        agentInfo.append(subagents.stream()
                .map(a -> a.getName() + (a.isCustom() ? "*" : ""))
                .collect(Collectors.joining(", ")));
        agentInfo.append(")");
        System.out.println(renderer.dim(agentInfo.toString()));

        // Show the single judge control-plane status.
        if (!judgeGloballyEnabled) {
            System.out.println(renderer.yellow("  Judge: globally disabled — /judge global on"));
        } else if (!judgeControl.isEnabled()) {
            System.out.println(renderer.yellow("  Judge: disabled for this session — /judge on"));
        } else if (agenticLoop.isInlineEnforcerEnabled()) {
            System.out.println(renderer.green("  Judge policy: " + agenticLoop.describeInlineEnforcer()
                    + " — /judge off to disable"));
        } else if (agenticLoop.describeInlineEnforcer() != null) {
            System.out.println(renderer.dim("  Judge policy: " + agenticLoop.describeInlineEnforcer()
                    + " — loaded but OFF, /judge on to enable"));
        }

        showStartupUsageAlarms();
        UpdateCheckNotifier.startInteractiveCheck(
                notice -> System.out.println(renderer.yellow("  " + notice)),
                sessionContext.wrapConsumer(notice -> ChatCompleter.showNotice(renderer.yellow("  " + notice))));
        System.out.println();

        // Start the unified TUI: TopBar + scroll region + StatusBar
        tui.setAgentName(localMode ? activeModelTopPaneLabel() : agentName);
        tui.setSessionId(sessionId);
        tui.getTopBar().setChatTitleSupplier(this::displayedSessionTitle);
        tui.setMode(localMode ? "local" : "server");
        tui.setPlanningMode(agenticLoop.isPlanningMode());
        tui.setReservedRowsCalculator(StandardChatActivityPanel::reservedRowsForTerminal);
        dashboardController.prepare();
        tui.start(terminal);
        if (hostManaged && !tui.isTerminalAttached()) {
            throw new IllegalStateException("--multi-session requires an ANSI-enabled TUI terminal");
        }
        // Managed selection/copy and wheel scrolling share the same mouse reports.
        enableTranscriptMouse(terminal);
        activityPanel.refresh();

        // KompileTui.start() clears the terminal while establishing its bars and
        // scroll region. Restore only after that clear, showing a single Loading...
        // indicator and then committing the complete transcript in one frame.
        lifecycleManager.restoreSession(tui);
        dashboardController.requestRefresh();

        // Wire activity changes into both the compact status line and the
        // interactive process/subagent rows.
        Runnable activityRedraw = sessionContext.wrap(() -> {
            activityPanel.refresh();
            activityPanel.resultDisplayBlocks().forEach(tui::upsertDisplayBlock);
            refreshCurrentActivityView(tui, activityPanel);
            renderer.updateProcessActivity(titleProcessCount());
        });
        AtomicBoolean auxiliaryRefreshQueued = new AtomicBoolean(false);
        auxiliaryActivityRedraw = () -> {
            if (!auxiliaryRefreshQueued.compareAndSet(false, true)) return;
            CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS).execute(sessionContext.wrap(() -> {
                auxiliaryRefreshQueued.set(false);
                activityRedraw.run();
            }));
        };
        backgroundTaskManager.addChangeListener(activityRedraw);
        processManager.addChangeListener(activityRedraw);
        // Process lifecycle listeners only fire on launch/exit. Subscribe to the
        // capture stream as well so an opened process view follows output line-by-line.
        AtomicBoolean processOutputRefreshQueued = new AtomicBoolean(false);
        processManager.addOutputListener((entry, line) -> {
            if (!processOutputRefreshQueued.compareAndSet(false, true)) return;
            CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS).execute(sessionContext.wrap(() -> {
                processOutputRefreshQueued.set(false);
                activityRedraw.run();
            }));
        });
        // The mirror mutates shared rows in place; its change listener makes the
        // panel, status bar, and an opened log view follow MCP-tool launches live.
        sharedProcessMirror.start();
        // Broadcasts from other agents arrive as queued user messages and show up
        // in the queue display; one pass now catches anything sent while closed.
        // A wake a tool host raised for this chat (another session's watched process ended,
        // resources freed, an edit lock was released) enters the running turn like a local
        // completion event. The handler is read per call: initializeInteractive rebuilds it.
        broadcastManager.setWakeSink(message -> {
            // A tool host's interactive question must reach the user, not the model
            // turn: present it above the input and hold the user's next line as the
            // answer. Returned true so the bridge acknowledges the wake.
            if (acceptHostQuestionWake(message)) return true;
            if (forceAgentic || !acceptingProcessWakeups.get()) return false;
            // The bridge acknowledges what this returns true for, so true has to mean the
            // handler recorded the event for delivery, not merely that it was offered.
            AtomicBoolean taken = new AtomicBoolean();
            sessionContext.<String>wrapConsumer(event ->
                    taken.set(messageHandler.handleExternalMessage(event))).accept(message);
            return taken.get();
        });
        broadcastManager.startQueueBridge(messageQueue,
                sessionContext.wrapConsumer(this::showBroadcastArrival),
                sessionContext.wrap(this::dispatchQueuedMessageAfterTurnRelease));
        // The served OpenCode agent's native question tool parks its turn on an
        // ask that only an interactive client can answer: present it above the
        // input editor and route the user's next line into the answer POST.
        OpenCodeAgentQuestions.setPresenter(this::presentAgentQuestion);
        // Tool hosts launched for this chat route their wakes and mail here from now on.
        coordinationManager.advertiseWakeBridge(true);
        broadcastManager.drainNow(messageQueue);
        tui.addResizeListener(activityRedraw);
        projectActivityController.start(activityRedraw);
        testMilestoneDisplay = new TestMilestoneDisplay(conversationActivityService.storage(),
                getActivityIdentity(), renderer, sessionContext.wrapConsumer(tui::upsertDisplayBlock));
        testMilestoneDisplay.start();

        // Wire subagent lifecycle tracking into the status bar
        SubagentRunner runner = toolRegistry.getSubagentRunner();
        if (runner != null) {
            activityPanel.setSubagentRunner(runner);
            AtomicBoolean subagentOutputRefreshQueued = new AtomicBoolean(false);
            Runnable scheduleSubagentOutputRefresh = () -> {
                if (!subagentOutputRefreshQueued.compareAndSet(false, true)) return;
                CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS).execute(sessionContext.wrap(() -> {
                    subagentOutputRefreshQueued.set(false);
                    // Live child output belongs to its selected activity view, never Main.
                    refreshCurrentActivityView(tui, activityPanel);
                }));
            };
            int idleAlertSeconds = chatConfig != null
                    ? chatConfig.getSubagentIdleAlertSeconds() : SubagentIdleWatchdog.DEFAULT_IDLE_SECONDS;
            SubagentIdleWatchdog idleWatchdog = new SubagentIdleWatchdog(Duration.ofSeconds(idleAlertSeconds),
                    (id, notice) -> sessionContext.wrap(() -> handleSubagentIdleAlert(id, notice)).run());
            idleWatchdog.setParentBlocked(() -> agenticLoop.isBackgroundableToolPhaseActive());
            this.subagentIdleWatchdog = idleWatchdog;
            idleWatchdog.start();
            runner.setLifecycleListener(new SubagentRunner.LifecycleListener() {
                /** Each child counts once, however many follow-up or resumed runs it starts. */
                private final Set<String> spawned = ConcurrentHashMap.newKeySet();
                @Override
                public void onSubagentStart(String id, String type, String description) {
                    if (id != null && spawned.add(id)) sessionMetrics.recordSubagentSpawned();
                    idleWatchdog.onStart(id, type, description);
                    sessionContext.wrap(() -> {
                    statusBar.registerSubagent(id, type, description);
                    activityPanel.refresh();
                    refreshCurrentActivityView(tui, activityPanel);
                    }).run();
                }
                @Override
                public void onSubagentStatus(String id, String status) {
                    idleWatchdog.onStatus(id, status);
                    sessionContext.wrap(() -> {
                    statusBar.updateSubagentStatus(id, status);
                    activityPanel.refresh();
                    refreshCurrentActivityView(tui, activityPanel);
                    }).run();
                }
                @Override
                public void onSubagentActivity(String id, String summary, String detail) {
                    idleWatchdog.onActivity(id, summary);
                    sessionContext.wrap(() -> {
                    statusBar.appendSubagentActivity(id, summary, detail);
                    activityPanel.refresh();
                    refreshCurrentActivityView(tui, activityPanel);
                    }).run();
                }
                @Override
                public void onSubagentOutput(String id, String chunk) {
                    idleWatchdog.onProgress(id);
                    sessionContext.wrap(() -> {
                    statusBar.appendSubagentOutput(id, chunk);
                    scheduleSubagentOutputRefresh.run();
                    }).run();
                }
                @Override
                public void onSubagentMetadata(String id, Map<String, String> metadata) {
                    idleWatchdog.onProgress(id);
                    sessionContext.wrap(() -> {
                    statusBar.updateSubagentMetadata(id, metadata);
                    scheduleSubagentOutputRefresh.run();
                    }).run();
                }
                @Override
                public void onSubagentEnd(String id) {
                    idleWatchdog.onEnd(id);
                    sessionContext.wrap(() -> {
                    statusBar.unregisterSubagent(id);
                    activityPanel.refresh();
                    refreshCurrentActivityView(tui, activityPanel);
                    }).run();
                }
            });
            agenticLoop.setBackgroundEligibilityListener(sessionContext.wrap(() -> {
                activityPanel.refresh();
                statusBar.requestRedraw();
                refreshCurrentActivityView(tui, activityPanel);
            }));
        }

        // Pass terminal ref to ChatCompleter. Streamed lines are recorded in the
        // TUI, then emitted through JLine's thread-safe printAbove path so
        // background output cannot corrupt typing.
        ChatCompleter.setTerminalRef(reader, terminal);
        ChatCompleter.setActivityListener(sessionContext.wrapConsumer(renderer::updateActivity));
        if (hostManaged || tui.isStarted()) {
            // JLine post rows start below the prompt, which is the final row of the
            // transcript scroll region. Render slash candidates in the already-reserved
            // activity panel instead so opening autocomplete cannot scroll the transcript.
            ChatCompleter.setCompletionDisplay(items -> withSessionContext(() -> activityPanel.updateCompletions(items)));
            ChatCompleter.setContentRedraw(sessionContext.wrap(tui::redrawContentView));
            ChatCompleter.setContentOutput(sessionContext.wrapConsumer(tui::recordInScrollRegion));
            ChatCompleter.setAlertOutput(sessionContext.wrapConsumer(tui::showAlert));
            ChatCompleter.setTranscriptBlockOutput((key, content) ->
                withSessionContext(() -> tui.upsertMainTranscriptBlock(key, content)));
        ChatCompleter.setDisplayBlockOutput(block -> withSessionContext(() -> tui.upsertDisplayBlock(block)));
        } else {
            ChatCompleter.setCompletionDisplay(null);
            ChatCompleter.setContentRedraw(null);
            ChatCompleter.setContentOutput(null);
            ChatCompleter.setAlertOutput(null);
            ChatCompleter.setTranscriptBlockOutput(null);
            ChatCompleter.setDisplayBlockOutput(null);
        }

        if (tui.isStarted()) {
            diagnosticNoticeCleanup = TranscriptLogScope.installTerminalNoticeSink(
                    sessionContext.wrapConsumer(tui::showAlert));
            if (!hostManaged) {
                codeIndexAlertCleanup = CodeIndexDiagnostics.installAlertSink(tui::showAlert);
                enforcerAlertCleanup = EnforcerDiagnostics.installAlertSink(tui::showAlert);
            }
            coordinationAlertCleanup = coordinationManager.installWarningSink(
                    sessionContext.wrapConsumer(tui::showAlert));
        }
        // Interactive standard and crawl chats both own local schedules. Headless
        // crawl runs use runHeadless(), never reach this initialization, and stay one-shot.
        getScheduledLoopManager();
        getGlobalScheduledLoopManager();
        startPolicyEnforcement();
        processManager.addMonitorListener(processExitWakeListener);
        processManager.addWatchdogNoticeListener(watchdogNoticeListener);
        messageHandler.startAcceptingExternalMessages();
        acceptingProcessWakeups.set(true);
        installResourceWakeups();
        try { bindUiKeys((LineReaderImpl) lineReader, tui.getUiConfig()); }
        catch (IllegalArgumentException conflict) { ChatCompleter.showNotice(conflict.getMessage()); }
        // JLine may invoke widgets from its redraw path, outside the lexical read call.
        lineReader.getWidgets().replaceAll((name, widget) ->
                () -> withSessionContext(widget::apply));
    }

    /** Only the input-owner thread may call this, for the foreground session. */
    String readInteractiveLine() {
        if (activeReader == null) throw new IllegalStateException("Chat is detached");
        int termWidth = activeTerminal.getWidth() > 0 ? activeTerminal.getWidth() : 80;
        tui.reestablishScrollRegion();
        enableTranscriptMouse(activeTerminal);
        ChatCompleter.schedulePostRestore();
        String line = activeReader.readLine(buildPrompt(termWidth));
        tui.clearSubmittedInput();
        return line;
    }

    /** Queue edits retain priority over host slash commands. */
    boolean ownsInteractiveInput() {
        return editingQueuedMessageId != null || permissionService.hasPendingPrompt()
                || QuestionTool.hasPendingQuestion() || !pendingHostQuestions.isEmpty()
                || OpenCodeAgentQuestions.hasPendingQuestion();
    }

    /**
     * Intercept a {@code wake.question} payload from a tool host: parse it,
     * present the question above the live input editor, and hold the user's next
     * line as its answer. False leaves the wake to the ordinary queue path.
     */
    private boolean acceptHostQuestionWake(String message) {
        if (message == null || message.isBlank() || !message.strip().startsWith("{")) {
            return false;
        }
        JsonNode payload;
        try {
            payload = objectMapper.readTree(message);
        } catch (IOException parseFailure) {
            return false;
        }
        String questionId = payload.path("questionId").asText("");
        String answerPath = payload.path("answerPath").asText("");
        String question = payload.path("question").asText("");
        if (questionId.isBlank() || answerPath.isBlank() || question.isBlank()) {
            return false;
        }
        Path answer = Path.of(answerPath).toAbsolutePath().normalize();
        Path questionsDir = coordinationManager.getProjectRoot()
                .resolve(".kompile").resolve("coordination").resolve("questions");
        if (!answer.startsWith(questionsDir.toAbsolutePath().normalize())) {
            // Not a path this chat's tool hosts write: leave the wake to the
            // ordinary queue path instead of writing user text there.
            return false;
        }
        List<PassthroughStreamParser.QuestionOption> options = new ArrayList<>();
        for (JsonNode option : payload.path("options")) {
            String label = option.path("label").asText("").trim();
            if (!label.isBlank()) {
                options.add(new PassthroughStreamParser.QuestionOption(label,
                        option.path("description").asText("").trim()));
            }
        }
        boolean multiple = payload.path("multiple").asBoolean(false);
        PendingHostQuestion pending = new PendingHostQuestion(questionId,
                answer, payload.path("header").asText(""), question, options, multiple);
        if (hostQuestionsClosed) {
            // Final disposal already ran: the waiting host must not hang on the
            // full deadline for a question nobody can answer any more.
            answerHostQuestionSilently(pending, null);
            return true;
        }
        pendingHostQuestions.add(pending);
        presentHostQuestion(pending);
        return true;
    }

    /** Render one host question above the live input editor (mirror of a permission prompt). */
    private void presentHostQuestion(PendingHostQuestion pending) {
        StringBuilder body = new StringBuilder();
        if (!pending.header().isBlank()) {
            body.append(pending.header()).append("\n\n");
        }
        body.append(pending.question());
        for (int i = 0; i < pending.options().size(); i++) {
            PassthroughStreamParser.QuestionOption option = pending.options().get(i);
            body.append("\n  ").append(i + 1).append(". ").append(option.label());
            if (!option.description().isEmpty()) {
                body.append(" — ").append(option.description());
            }
        }
        if (!pending.options().isEmpty()) {
            body.append("\n\n  Reply with ").append(pending.multiple()
                    ? "number(s) or label(s) separated by commas" : "a number or label")
                    .append(", or your own answer.");
        }
        try {
            ChatCompleter.printAbove("");
            ChatCompleter.printAbove(ascii.panel("Agent Question", body.toString()));
            ChatCompleter.printAbove(renderer.dim("  Your next line answers this question."));
        } catch (RuntimeException ignored) {
            // A disposed view must never break the wake drain.
        }
    }

    /**
     * Render one question the served OpenCode agent asked with its native
     * question tool. The panel mirrors the host-question one; the user's next
     * line is routed into the answer by {@link OpenCodeAgentQuestions}.
     */
    private void presentAgentQuestion(OpenCodeAgentQuestions.PromptView view) {
        List<OpenCodeAgentQuestions.Prompt> prompts = view.question().prompts();
        OpenCodeAgentQuestions.Prompt prompt = prompts.get(
                Math.min(view.promptIndex(), prompts.size() - 1));
        StringBuilder body = new StringBuilder();
        if (!prompt.header().isBlank()) {
            body.append(prompt.header()).append("\n\n");
        }
        body.append(prompt.question());
        for (int i = 0; i < prompt.options().size(); i++) {
            OpenCodeAgentQuestions.QuestionOption option = prompt.options().get(i);
            body.append("\n  ").append(i + 1).append(". ").append(option.label());
            if (!option.description().isEmpty()) {
                body.append(" — ").append(option.description());
            }
        }
        if (prompts.size() > 1) {
            body.append("\n\n  Prompt ").append(view.promptIndex() + 1).append(" of ")
                    .append(prompts.size()).append('.');
        }
        if (!prompt.options().isEmpty()) {
            body.append("\n\n  Reply with ").append(prompt.multiple()
                    ? "number(s) or label(s) separated by commas" : "a number or label")
                    .append(", or your own answer.");
        }
        try {
            ChatCompleter.printAbove("");
            ChatCompleter.printAbove(ascii.panel("Agent Question", body.toString()));
            ChatCompleter.printAbove(renderer.dim("  Your next line answers this question."));
        } catch (RuntimeException ignored) {
            // A disposed view must never break the presentation.
        }
    }

    /** Route one submitted line to the oldest pending host question. False when none is pending. */
    private boolean submitHostQuestionAnswer(String line) {
        PendingHostQuestion pending = pendingHostQuestions.pollFirst();
        if (pending == null) {
            return false;
        }
        return answerHostQuestionSilently(pending, line);
    }

    /** Deliver one answer, keeping the question pending for a retry when the write fails. */
    private boolean answerHostQuestionSilently(PendingHostQuestion pending, String line) {
        try {
            QuestionHostBridge.writeAnswer(pending.answerPath(), line == null ? "" : line.strip());
            if (line != null) {
                ChatCompleter.printAbove(renderer.dim("  → Sent: " + line.strip()));
            }
        } catch (IOException writeFailure) {
            if (hostQuestionsClosed) {
                return true; // the waiting host was already cancelled; drop silently
            }
            ChatCompleter.printAbove(renderer.yellow("  ! Could not deliver the answer to the agent ("
                    + writeFailure.getMessage() + "); try again."));
            pendingHostQuestions.addFirst(pending);
        }
        return true;
    }

    /** Cancel every pending host question on shutdown: the host stops waiting immediately. */
    private void cancelHostQuestions() {
        hostQuestionsClosed = true;
        // The bridge stops advertising this chat, so a host asking later fails
        // fast instead of waiting for an answer this REPL can no longer give.
        coordinationManager.advertiseWakeBridge(false);
        PendingHostQuestion pending;
        while ((pending = pendingHostQuestions.pollFirst()) != null) {
            try {
                QuestionHostBridge.writeAnswer(pending.answerPath(), null);
            } catch (IOException ignored) {
                // The host then times out instead, which is the pre-bridge behaviour.
            }
        }
    }

    boolean submitInteractiveLine(String line) throws Exception {
        // Queue editing owns the whole line, including leading slash text.
        // Update the existing queue item rather than dispatching a duplicate.
        if (editingQueuedMessageId != null) {
            finishQueuedMessageEdit(line);
            return true;
        }
        if (permissionService.submitPromptResponse(line)) return true;
        if (QuestionTool.submitAnswer(line)) return true;
        if (submitHostQuestionAnswer(line)) return true;
        // A question the served OpenCode agent asked with its native tool waits
        // for exactly one line per prompt before the queued-message path runs.
        if (OpenCodeAgentQuestions.submitAnswer(line)) return true;
        // A reconfiguration command queued mid-response (picker, auth, setup)
        // opens on Enter once the session is idle — before the blank-line
        // short-circuit, and always on this reader-owning main thread, the only
        // thread that may own the picker's nested readLine modal.
        if (line != null && line.isBlank() && messageHandler != null
                && messageHandler.hasDeferredInteractiveCommands()) {
            if (messageHandler.isTurnOwnerActive()) {
                ChatCompleter.showNotice(renderer.dim(
                        "  Reconfiguration is still queued; the response is still running."));
            } else {
                String command = messageHandler.pollDeferredInteractiveCommand();
                if (command != null) {
                    boolean keepRunning = tui.runCommandOutput(
                            () -> commandRouter.handleSlashCommand(command))
                            && !SessionRestartLauncher.isRestartPending();
                    if (!keepRunning) return false;
                }
            }
            return true;
        }
        if (line == null || line.isBlank()) return true;

        String trimmed = line.trim();
        // Interactive reconfiguration must not run on the reader thread while a
        // turn owns the model: the picker nests readLine modals under JLine's
        // reader lock (streaming printAbove/redraw wedges behind it), login and
        // model discovery block on the network, and the provider commit holds
        // this REPL's monitor across a synchronous provider round-trip before
        // rebuilding the live session history. Queue it; the main loop opens it
        // on Enter once the owner has released.
        if (trimmed.startsWith("/") && replRequiresExclusiveTurn(trimmed)
                && messageHandler != null && messageHandler.isTurnOwnerActive()) {
            messageHandler.deferInteractiveCommandUntilTurnRelease(trimmed);
            return true;
        }
        // Re-upload a retained preview after a tmux client attaches or loses its
        // image cache. Other submitted lines still return to the parent transcript.
        boolean redrawImagePreview = tui.isImagePreviewView() && trimmed.equalsIgnoreCase("/redraw");
        if (tui.isImagePreviewView() && !redrawImagePreview) tui.showMainView();
        if (ResourceMonitorCommands.VIEW_KEY.equals(tui.getContentViewKey())
                && !trimmed.split("\\s+", 2)[0].equalsIgnoreCase("/resource-monitor")) {
            tui.showMainView();
        }
        String viewedSubagentId = activityPanel.viewedSubagentId();
        if (!trimmed.startsWith("/") && !viewedSubagentId.isBlank()) {
            if (activityPanel.trySendMessageToViewedSubagent(trimmed)) {
                refreshCurrentActivityView(tui, activityPanel);
                return true;
            }
            // The child no longer accepts follow-ups: continue this same message
            // through Main instead of silently consuming it.
            tui.showMainView();
        }

        // Accepted parent input, including bracketed paste and slash commands,
        // returns from a process/tool transcript to Main before dispatch.
        if (!activityPanel.isViewingMain() && !redrawImagePreview) {
            activityPanel.returnToMain();
            tui.showMainView();
        }
        if (trimmed.startsWith("/")) {
            if (hostManaged && MultiChatSessionHost.unsupportedCommand(trimmed)) {
                ChatCompleter.printAbove("This command is unavailable in --multi-session; use a separate ordinary chat invocation.");
                return true;
            }
            if (hostManaged && trimmed.equalsIgnoreCase("/help")) {
                ChatCompleter.printAbove(MultiChatSessionHost.HELP);
            }
            boolean keepRunning = tui.runCommandOutput(() -> commandRouter.handleSlashCommand(trimmed))
                    && !SessionRestartLauncher.isRestartPending();
            if (!keepRunning && (isRestartCommand(trimmed) || SessionRestartLauncher.isRestartPending())) {
                // Its replacement resumes this transcript, where the turn the
                // shutdown cancels must not read as the user's Escape.
                messageHandler.noteSessionRestarting();
            }
            return keepRunning;
        }
        // The accepted editor rows are gone; keep one retained transcript copy.
        tui.recordInScrollRegion("kompile> " + trimmed);
        messageHandler.handleChatMessage(trimmed);
        return true;
    }

    private static boolean isRestartCommand(String command) {
        String name = command.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        return name.equals("/restart") || name.equals("/reset") || name.equals("/reset-all");
    }

    /**
     * Commands whose handlers assume an idle session: nested readLine modals
     * (picker), blocking network logins/discovery (SetupWizard), or provider
     * session reconfiguration (auth, failover, setup, model ladder writes).
     * Each opens its own modal or waits on the network, so none may run on the
     * reader thread while a turn owns the model — they are deferred instead.
     * Ordinary stateless commands (/help, /model &lt;id&gt; apply-fast-path,
     * /queue, /jobs …) still run immediately.
     */
    private static boolean replRequiresExclusiveTurn(String command) {
        String[] parts = command.split("\\s+", 2);
        String name = parts[0].toLowerCase(Locale.ROOT);
        if ("/migrate".equals(name)) {
            String rest = parts.length > 1 ? parts[1].trim() : "";
            return rest.isEmpty() || "wizard".equalsIgnoreCase(rest) || "--wizard".equals(rest) || "-w".equals(rest);
        }
        return switch (name) {
            case "/auth", "/provider", "/setup", "/model", "/thinking", "/install", "/resume" -> true;
            default -> false;
        };
    }

    /** Final disposal only, never called when switching focus. */
    void finishInteractive(boolean normalSessionEnd, IOException terminalFailure) {
        if (interactiveFinished) return;
        interactiveFinished = true;
        LineReader reader = retainedReader;
        Terminal terminal = retainedTerminal;
        try {
            cancelMetadataRefresh();
            acceptingProcessWakeups.set(false);
            agenticLoop.setBackgroundEligibilityListener(null);
            messageHandler.shutdown();
            stopGeneratingSpinner();
            auxiliaryActivityRedraw = () -> { };
            if (testMilestoneDisplay != null) testMilestoneDisplay.close();
            projectActivityController.close();
            closeAuxiliaryRepls(newConversationRequested);
            processManager.removeMonitorListener(processExitWakeListener);
            closeSubagentIdleWatchdog();
            shutdownScheduledLoops();
            codeIndexAlertCleanup.run();
            coordinationAlertCleanup.run();
            enforcerAlertCleanup.run();
            tui.clearAlert();
            if (editingQueuedMessageId != null) {
                messageQueue.cancelEdit(editingQueuedMessageId);
                editingQueuedMessageId = null;
            }
            permissionService.cancelPendingPrompts();
            QuestionTool.cancelPendingQuestions();
            // Reject the served OpenCode agent's stranded question asks: the
            // waiting turn ends instead of parking for its full deadline.
            OpenCodeAgentQuestions.cancelAll();
            cancelHostQuestions();
            try {
                if (reader != null) reader.getHistory().save();
            } catch (IOException historyFailure) {
                if (terminalFailure != null) {
                    terminalFailure.addSuppressed(historyFailure);
                } else {
                    System.err.println("Warning: Could not save chat input history: "
                            + historyFailure.getMessage());
                }
            }

            if (crawlRunStore != null && runController != null) {
                crawlRunStore.checkpoint(runController, "session_closed");
                crawlRunStore.event("session_closed", runController.state().name());
                crawlRunStore.close();
            }

            // A cleared conversation remains resumable as its own transcript, but do
            // not flash an exit summary while the owning command redraws a fresh chat.
            if (newConversationRequested) {
                if (forkedConversationSessionId != null) {
                    chatHistory.logSystem("Conversation forked to session "
                            + forkedConversationSessionId + ".");
                } else {
                    chatHistory.logSystem("Conversation cleared; continuing in a new transcript.");
                }
            } else if (normalSessionEnd) {
                lifecycleManager.printSessionSummary(false);
            } else {
                chatHistory.logSystem(
                        "Session interrupted unexpectedly; the transcript was preserved for resume.");
                lifecycleManager.markSessionExited();
            }
            cancelTitleGeneration();
            syncPendingSessionTitle();
            chatHistory.close();

            // Save metrics JSON alongside transcript
            if (chatHistory.getTranscriptFile() != null) {
                Path metricsFile = chatHistory.getTranscriptFile().resolveSibling(sessionId + ".metrics.json");
                sessionMetrics.saveToFile(metricsFile, objectMapper);
            }

            // Export the full transcript into the current project's versioned
            // data/chats/ surface so the conversation is locally versioned, not
            // left only in the global ~/.kompile/conversations store.
            exportTranscriptToProject();

            // Stop the unified TUI (resets scroll regions, stops refresh threads)
            tui.detachLineReader();
            tui.stop();
            diagnosticNoticeCleanup.run();
            ChatCompleter.clearTerminalRef(reader);
            ChatCompleter.setQueueSupplier(null);
            renderer.detachTerminal();
            activeReader = null;
            activeTerminal = null;
            modelPickerActive = false;

            // Clean up provider-owned native processes before the general process manager.
            // On /clear the JVM stays alive: tear down old vendor subprocesses asynchronously
            // so the fresh prompt does not stall waiting on child exit grace periods.
            if (directClient != null) {
                if (newConversationRequested) {
                    DirectLlmClient closingClient = directClient;
                    submitAsyncClearTeardown(closingClient::close);
                } else {
                    directClient.close();
                }
            }

            // Close project MCP children before the general process manager.
            dashboardController.close();
            if (newConversationRequested && mcpBundleTools.hasActiveClients()) {
                mcpBundleTools.closeAsync(ChatRepl::submitAsyncClearTeardown);
            } else {
                mcpBundleTools.close();
            }
            mcpLogCleanup.run();

            // Stop mirroring before closing the manager it feeds.
            sharedProcessMirror.close();

            // Clean up background process manager to prevent shutdown hook leak
            processManager.close();

            // Properly clean up JLine terminal state.
            // Catch Exception AND IOError — JLine wraps stty failures in
            // IOError (extends Error) when the thread is interrupted during
            // shutdown, especially in GraalVM native images.
            try {
                if (!hostManaged && terminal != null) {
                    disableTranscriptMouse(terminal);
                    terminal.writer().print("\033[2J");
                    terminal.writer().flush();
                }
            } catch (Exception | IOError e) {
                // Ignore cleanup errors - terminal may already be in bad state
            }

            if (!newConversationRequested) {
                boolean resumeAvailable = shouldPrintPostExitResumeCommand(
                        forceAgentic, chatHistory.getTranscriptFile());
                if (normalSessionEnd) {
                    printPostExitResumeCommand(System.out, sessionId, resumeAvailable);
                } else {
                    printUnexpectedExitResumeCommand(System.err, sessionId, resumeAvailable);
                }
            }
        } finally {
            coordinationManager.shutdown();
            closeDashboardReports();
            closeProcessTimelineBinding();
            timelineLifecycle.close();
        }
    }

    void configureHost(ScheduledLoopManager projectLoops) {
        if (interactiveInitialized) throw new IllegalStateException("Chat already initialized");
        hostManaged = true;
        globalScheduledLoopManager = Objects.requireNonNull(projectLoops);
        ensureUsageWindowListenerRegistered();
    }

    void installRetainedOutput() {
        ChatCompleter.setContentOutput(sessionContext.wrapConsumer(tui::recordInScrollRegion));
        ChatCompleter.setTranscriptBlockOutput((key, content) ->
                withSessionContext(() -> tui.upsertMainTranscriptBlock(key, content)));
        ChatCompleter.setDisplayBlockOutput(block -> withSessionContext(() -> tui.upsertDisplayBlock(block)));
    }

    void showHostMessage(String message) {
        // Host controls, like ordinary slash commands, report in Main. Diagnostics
        // use ChatCompleter directly so they do not steal an activity view's focus.
        if (!activityPanel.isViewingMain()) {
            activityPanel.returnToMain();
            tui.showMainView();
        }
        ChatCompleter.printAbove(message);
    }

    void dispatchHostProjectLoop(String prompt) {
        if (interactiveFinished) {
            throw new IllegalStateException("Project loop target (first session) is closed; restart the multi-session host");
        }
        dispatchScheduledLoop(prompt);
    }

    void detachInteractive() {
        if (activeReader == null) return;
        disableTranscriptMouse(activeTerminal);
        ChatCompleter.detachTerminalRef(retainedReader);
        tui.detachTerminal();
        renderer.detachTerminal();
        activeReader = null;
        activeTerminal = null;
    }

    void attachInteractive() {
        if (interactiveFinished) throw new IllegalStateException("Chat is closed");
        activeReader = retainedReader;
        activeTerminal = retainedTerminal;
        renderer.attachTerminal(activeTerminal, readyTerminalTitle(defaultTerminalTitle()));
        tui.attachLineReader(activeReader);
        tui.attachTerminal(activeTerminal);
        ChatCompleter.setTerminalRef(activeReader, activeTerminal);
        enableTranscriptMouse(activeTerminal);
        activityPanel.refresh();
        tui.redrawContentView();
    }

    static IOException terminalReadFailure(IOError error) {
        Throwable cause = error == null ? null : error.getCause();
        String detail = cause != null && cause.getMessage() != null
                ? cause.getMessage()
                : error != null && error.getMessage() != null
                        ? error.getMessage()
                        : "unknown terminal error";
        return new IOException("Terminal I/O failed: " + detail, error);
    }

    static boolean shouldPrintPostExitResumeCommand(boolean forceAgentic, Path transcriptFile) {
        // Server chat uses MCP transport but is still standard Kompile Chat. Only
        // force-agentic crawl flows and sessions without a persisted transcript are excluded.
        return !forceAgentic && transcriptFile != null && Files.isRegularFile(transcriptFile);
    }

    static void printPostExitResumeCommand(PrintStream out, String sessionId, boolean enabled) {
        if (!enabled || out == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        out.println();
        out.println("Resume this chat:");
        out.println("  kompile chat --resume " + sessionId + " --mode standard");
        out.flush();
    }

    static void printUnexpectedExitResumeCommand(
            PrintStream out, String sessionId, boolean enabled) {
        if (!enabled || out == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        out.println();
        out.println("Chat ended unexpectedly; the transcript was preserved.");
        out.println("Resume this interrupted chat:");
        out.println("  kompile chat --resume " + sessionId + " --mode standard");
        out.flush();
    }

    ScheduledLoopManager getScheduledLoopManager() {
        ScheduledLoopManager existing = scheduledLoopManager;
        if (existing != null) return existing;
        synchronized (this) {
            if (scheduledLoopManager == null) {
                scheduledLoopManager = new ScheduledLoopManager(
                        sessionContext.wrapConsumer(this::dispatchScheduledLoop),
                        ScheduledLoopManager.stateFileForSession(sessionId));
            }
            ensureUsageWindowListenerRegistered();
            return scheduledLoopManager;
        }
    }

    ScheduledLoopManager getGlobalScheduledLoopManager() {
        ScheduledLoopManager existing = globalScheduledLoopManager;
        if (existing != null) return existing;
        synchronized (this) {
            if (globalScheduledLoopManager == null) {
                globalScheduledLoopManager = new ScheduledLoopManager(
                        sessionContext.wrapConsumer(this::dispatchScheduledLoop),
                        ScheduledLoopManager.stateFileForProject(workingDirectory));
            }
            ensureUsageWindowListenerRegistered();
            return globalScheduledLoopManager;
        }
    }

    /**
     * Read-only view of the live loop managers: the usage-limit watchdog needs
     * to pause them without materializing managers a loop-less session would
     * never use (each lazily created manager spawns a scheduler thread and
     * reads persistence files).
     */
    List<ScheduledLoopManager> loopManagersSnapshot() {
        List<ScheduledLoopManager> managers = new ArrayList<>(2);
        ScheduledLoopManager sessionLoops = scheduledLoopManager;
        ScheduledLoopManager globalLoops = globalScheduledLoopManager;
        if (sessionLoops != null) managers.add(sessionLoops);
        if (globalLoops != null && globalLoops != sessionLoops) managers.add(globalLoops);
        return managers;
    }

    /**
     * Stop every recurring schedule in this session — scheduled loops, the
     * host's project loops, and bounded loops — when the provider reports a
     * usage-limit window. Loops are paused, not removed, so the ordinary
     * {@code /loop resume <id>} command restarts them once the window closes.
     */
    private void pauseLoopsForUsageLimitWindow(String provider, String failureDetail,
                                               UsageLimitAutoContinue.Verdict verdict) {
        List<String> paused = new ArrayList<>();
        List<ScheduledLoopManager> managers = loopManagersSnapshot();
        for (ScheduledLoopManager manager : managers) {
            List<String> ids = manager.pauseAllActive();
            for (String id : ids) paused.add((managers.size() > 1
                    && manager == globalScheduledLoopManager ? "global " : "") + id);
        }
        BoundedLoopManager bounded = boundedLoopManager;
        List<String> boundedIds = bounded == null ? List.of() : bounded.pauseAllActive();
        if (paused.isEmpty() && boundedIds.isEmpty()) return;
        StringBuilder message = new StringBuilder(
                "⏸ " + verdict.reason() + " — paused " + (paused.size() + boundedIds.size())
                + " loop" + ((paused.size() + boundedIds.size()) == 1 ? "" : "s"));
        if (!paused.isEmpty()) {
            message.append(" (").append(String.join(", ", paused))
                    .append("; resume with /loop resume <id>");
            if (managers.size() > 1 && globalScheduledLoopManager != null) {
                message.append(" or /loop-global resume <id>");
            }
            message.append(")");
        }
        if (!boundedIds.isEmpty()) {
            message.append(paused.isEmpty() ? " (" : ", ")
                    .append(String.join(", ", boundedIds))
                    .append("; resume with /loop-bounded resume <id>)");
        }
        ChatCompleter.showNotice(renderer.cyan("  " + message));
        chatHistory.logSystem("[loops] usage-limit window: paused "
                + String.join(", ", paused) + (paused.isEmpty() || boundedIds.isEmpty() ? ""
                : " + bounded " + String.join(", ", boundedIds)));
    }

    /** Register the shared usage-window listener once this session owns any loop manager. */
    private void ensureUsageWindowListenerRegistered() {
        if (usageWindowListenerRegistered) return;
        usageWindowListenerRegistered = true;
        UsageLimitAutoContinue.addUsageWindowListener(usageWindowListener);
    }

    /**
     * Bounded loops for this conversation: like {@link #getScheduledLoopManager()}
     * but each loop stops by itself after a fire count or duration bound.
     */
    BoundedLoopManager getBoundedLoopManager() {
        BoundedLoopManager existing = boundedLoopManager;
        if (existing != null) return existing;
        synchronized (this) {
            if (boundedLoopManager == null) {
                boundedLoopManager = new BoundedLoopManager(
                        sessionContext.wrapConsumer(this::dispatchScheduledLoop),
                        sessionContext.wrapConsumer(this::showBoundedLoopCompletion),
                        BoundedLoopManager.stateFileForSession(sessionId));
            }
            ensureUsageWindowListenerRegistered();
            return boundedLoopManager;
        }
    }

    /** Clear end-of-loop indicator, printed exactly once when a bounded loop finishes. */
    private void showBoundedLoopCompletion(BoundedLoopManager.BoundedLoop loop) {
        String detail = loop.getCompletionReason() == null ? "" : " — " + loop.getCompletionReason();
        ChatCompleter.showNotice(renderer.green("  ✓ Bounded loop [" + loop.getId() + "] completed")
                + renderer.dim(detail)
                + renderer.dim(" (fired " + loop.getFireCount() + "x total)"));
    }

    /**
     * {@code /policy-enforce}: arms this session's policy audits. Each audit is a {@code task}
     * subagent run; violations reach the agent through the judge's interrupting feedback path.
     */
    private void startPolicyEnforcement() {
        if (policyEnforceManager != null) return;
        PolicyEnforceManager manager = PolicyEnforceManager.builder(objectMapper, sessionId, workingDirectory)
                .runner(this::runPolicyAudit)
                .enforcer(message -> messageHandler.handleUserFeedback(message, true))
                .notices(sessionContext.wrapConsumer(ChatCompleter::showNotice))
                .transcript(chatHistory::getTranscriptFile)
                .judgements(JudgementLog.forSession(sessionId)::record)
                .auditExecutor(audit -> {
                    Thread thread = new Thread(sessionContext.wrap(audit), "policy-audit");
                    thread.setDaemon(true);
                    thread.start();
                })
                .renderer(renderer)
                .build();
        manager.start();
        policyEnforceManager = manager;
    }

    /**
     * One policy audit through the chat's own {@code task} tool: the same launch path, subagent
     * panel row, permissions and model policy as a task the agent delegates.
     */
    private String runPolicyAudit(PolicyEnforceManager.Auditor auditor, String prompt) throws Exception {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("description", "policy audit");
        params.put("prompt", prompt);
        auditor.taskArguments().forEach(params::put);
        params.put("background", false);
        AgentConfig agent = agenticLoop != null ? agenticLoop.getCurrentAgentConfig() : null;
        if (agent == null) agent = agentRegistry.get(localAgentName);
        if (agent == null) agent = agentRegistry.getDefault();
        ToolContext context = new ToolContext(sessionId, agent, permissionService, workingDirectory, toolRegistry);
        ToolResult result = toolRegistry.execute("task", params, context);
        if (result.isError()) throw new IllegalStateException(result.getOutput());
        return result.getOutput();
    }

    /**
     * Bare {@code /policy-enforce}: the editor for items, trigger and every auditor {@code task}
     * argument. Models are listed by the same route discovery as {@code resolve_model}.
     */
    void openPolicyEnforceWizard(ReminderManager.Scope scope) {
        PolicyEnforceManager policy = policyEnforceManager;
        if (policy == null) return;
        LineReader reader = activeReader;
        if (reader == null) {
            ChatCompleter.printAbove(policy.handleCommand(scope, "status"));
            return;
        }
        PickerHistoryState history = beginPickerHistory(reader);
        ChatCompleter.setTemporaryWindowActive(true);
        try {
            String result = PolicyEnforceWizard.run(reader, policy,
                    new ModelRouteCatalog(() -> chatConfig),
                    agentRegistry.getSubagents().stream().map(AgentConfig::getName).toList(),
                    roleManager.getAllRoles().stream().map(role -> role.getName()).sorted().toList(),
                    scope, tui::updateTemporaryWindow, tui::closeTemporaryWindow);
            if (result != null) ChatCompleter.printAbove(result);
        } catch (IOException | RuntimeException e) {
            ChatCompleter.showNotice("Policy enforcement wizard failed: " + e.getMessage());
        } finally {
            endPickerHistory(reader, history);
            ChatCompleter.setTemporaryWindowActive(false);
            tui.closeTemporaryWindow();
        }
    }

    /**
     * Bare {@code /enforcer} / {@code /judge}: opens a numbered interactive menu using the active
     * chat reader and TUI temporary window. Returns {@code false} when no interactive reader is
     * attached so headless callers fall back to printing status.
     */
    boolean openEnforcerMenu(EnforcerMenuWizard.Actions actions) {
        LineReader reader = activeReader;
        if (reader == null) {
            return false;
        }
        PickerHistoryState history = beginPickerHistory(reader);
        ChatCompleter.setTemporaryWindowActive(true);
        try {
            EnforcerMenuWizard.run(reader, actions, tui::updateTemporaryWindow, tui::closeTemporaryWindow);
            return true;
        } catch (RuntimeException e) {
            ChatCompleter.showNotice("Enforcer menu failed: " + e.getMessage());
            return true;
        } finally {
            endPickerHistory(reader, history);
            ChatCompleter.setTemporaryWindowActive(false);
            tui.closeTemporaryWindow();
        }
    }

    /**
     * Bare {@code /migrate}: opens the numbered peer-migration wizard using the active chat reader
     * and TUI temporary window. Returns {@code false} when no interactive reader is attached.
     */
    boolean openMigrateWizard() {
        LineReader reader = activeReader;
        if (reader == null) {
            return false;
        }
        PickerHistoryState history = beginPickerHistory(reader);
        ChatCompleter.setTemporaryWindowActive(true);
        try {
            String summary = ai.kompile.cli.main.sync.MigrateWizard.runInChat(
                    reader, null, workingDirectory, tui::updateTemporaryWindow, tui::closeTemporaryWindow);
            if (summary != null && !summary.isBlank()) {
                ChatCompleter.printAbove(summary);
            }
            return true;
        } catch (RuntimeException e) {
            ChatCompleter.showNotice("Migrate wizard failed: " + e.getMessage());
            return true;
        } finally {
            endPickerHistory(reader, history);
            ChatCompleter.setTemporaryWindowActive(false);
            tui.closeTemporaryWindow();
        }
    }

    /** Runs {@link EnforcerSetupWizard} on the active chat reader when available, avoiding a second terminal. */
    EnforcerConfig runEnforcerSetupWizard(Path wd, String knownAgent) {
        LineReader reader = activeReader;
        if (reader == null) {
            return EnforcerSetupWizard.run(wd);
        }
        PickerHistoryState history = beginPickerHistory(reader);
        ChatCompleter.setTemporaryWindowActive(true);
        try {
            return EnforcerSetupWizard.runWithReader(reader, wd, knownAgent);
        } finally {
            endPickerHistory(reader, history);
            ChatCompleter.setTemporaryWindowActive(false);
            tui.closeTemporaryWindow();
        }
    }

    private void shutdownScheduledLoops() {
        PolicyEnforceManager policy = policyEnforceManager;
        if (policy != null) policy.close();
        ScheduledLoopManager sessionLoops = scheduledLoopManager;
        if (sessionLoops != null) sessionLoops.shutdown();
        ScheduledLoopManager globalLoops = globalScheduledLoopManager;
        if (globalLoops != null && !hostManaged) globalLoops.shutdown();
        ScheduledLoopManager broadcastLoops = broadcastLoopManager;
        if (broadcastLoops != null) broadcastLoops.shutdown();
        BoundedLoopManager bounded = boundedLoopManager;
        if (usageWindowListenerRegistered) {
            usageWindowListenerRegistered = false;
            UsageLimitAutoContinue.removeUsageWindowListener(usageWindowListener);
        }
        if (bounded != null) {
            List<BoundedLoopManager.BoundedLoop> stillActive = bounded.list().stream()
                    .filter(loop -> loop.getStatus()
                            == BoundedLoopManager.BoundedLoop.LoopStatus.ACTIVE)
                    .toList();
            bounded.shutdown();
            if (!stillActive.isEmpty()) {
                // Clear end-of-chat indicator: these loops stopped because the chat closed.
                ChatCompleter.printAbove(renderer.cyan("  ⏹ " + stillActive.size()
                        + " bounded loop" + (stillActive.size() == 1 ? "" : "s")
                        + " stopped at chat close ("
                        + stillActive.stream()
                                .map(BoundedLoopManager.BoundedLoop::getId)
                                .collect(java.util.stream.Collectors.joining(", "))
                        + "); /loop-bounded after resume to restart them."));
            }
        }
    }

    void dispatchScheduledLoop(String prompt) {
        if (prompt == null || prompt.isBlank()) return;
        String normalizedPrompt = prompt.strip();
        messageHandler.runScheduledDispatch(sessionContext.wrap(() -> {
            // Check before announcing or dispatching: idle/backgrounded turns can
            // bypass enqueue's duplicate check. Editing entries are pending too.
            if (!normalizedPrompt.startsWith("/") && messageQueue.getAll().stream()
                    .anyMatch(queued -> normalizedPrompt.equals(queued.getContent()))) return;
            ChatCompleter.showNotice(renderer.cyan("  ⟳ Scheduled loop fired")
                    + renderer.dim(" → " + StringUtils.truncate(normalizedPrompt, 60)));
            if (normalizedPrompt.startsWith("/")) {
                if (hostManaged) {
                    // Scheduled callbacks never borrow the host's reader or change its focus.
                    ChatCompleter.printAbove("Multi-session scheduled loops accept chat prompts, not slash commands.");
                    return;
                }
                commandRouter.handleSlashCommand(normalizedPrompt);
            } else {
                messageHandler.handleChatMessage(normalizedPrompt);
            }
            statusBar.requestRedraw();
        }));
    }

    /** Broadcast arrival: the message is already queued; surface it and repaint the queue display. */
    private void showBroadcastArrival(String notice) {
        ChatCompleter.showNotice(renderer.cyan(notice));
        statusBar.requestRedraw();
    }

    /**
     * Send a message to every other active agent through the edit-coordinator
     * message bus. Each recipient's bridge queues it as if the user had typed it.
     */
    List<CoordinationMessage> broadcastToAgents(String message) {
        return broadcastManager.broadcast(message == null ? "" : message.strip());
    }

    /**
     * Broadcast loops: like {@link #getScheduledLoopManager()} but each fire sends
     * the loop's message to every other active agent instead of prompting this chat.
     */
    ScheduledLoopManager getBroadcastLoopManager() {
        ScheduledLoopManager existing = broadcastLoopManager;
        if (existing != null) return existing;
        synchronized (this) {
            if (broadcastLoopManager == null) {
                broadcastLoopManager = new ScheduledLoopManager(
                        sessionContext.wrapConsumer(this::dispatchBroadcastLoop),
                        ScheduledLoopManager.stateFileForBroadcasts(sessionId));
            }
            return broadcastLoopManager;
        }
    }

    void dispatchBroadcastLoop(String message) {
        if (message == null || message.isBlank()) return;
        String normalizedMessage = message.strip();
        ChatCompleter.showNotice(renderer.cyan("  📡 Broadcast loop fired")
                + renderer.dim(" → " + StringUtils.truncate(normalizedMessage, 60)));
        try {
            List<CoordinationMessage> delivered = broadcastManager.broadcast(normalizedMessage);
            if (delivered.isEmpty()) {
                ChatCompleter.showNotice(renderer.yellow(
                        "  📡 No other active agents to receive the broadcast"));
            } else {
                ChatCompleter.showNotice(renderer.cyan("  📡 Queued for "
                        + delivered.size() + " agent"
                        + (delivered.size() == 1 ? "" : "s") + ": "
                        + delivered.stream().map(CoordinationMessage::getTargetSessionId)
                        .collect(Collectors.joining(", "))));
            }
        } catch (RuntimeException failure) {
            ChatCompleter.showNotice(renderer.yellow(
                    "  📡 Broadcast failed: " + failure.getMessage()));
        }
    }

    void installResourceWakeups() {
        if (!forceAgentic) {
            coordinationManager.activityWaits().setWakeHandler(sessionId, sessionContext.wrapConsumer(message -> {
                // The registry retries a wake whose handler throws.
                if (!acceptingProcessWakeups.get() || !messageHandler.handleExternalMessage(message)) {
                    throw new IllegalStateException("Chat is not accepting resource wakeups");
                }
            }));
            // A watched edit lock was released: wake the agent so it can retry the blocked edit.
            coordinationManager.editLockMonitors().setWakeHandler(sessionId, sessionContext.wrapConsumer(message -> {
                if (!acceptingProcessWakeups.get() || !messageHandler.handleExternalMessage(message)) {
                    throw new IllegalStateException("Chat is not accepting edit-lock wakeups");
                }
            }));
        }
    }

    /**
     * @return false when this chat could not take the wake right now, so a caller that can
     *         keep it should; true when it was taken or there was nothing to deliver
     */
    private boolean handleProcessExitWakeup(BackgroundProcessManager.ProcessEntry entry,
                                            BackgroundProcessManager.ProcessMonitor monitor) {
        if (forceAgentic || entry == null || monitor == null) return true;
        if (!acceptingProcessWakeups.get()
                || !messageHandler.handleExternalMessage(processCompletionNotice(entry, monitor))) {
            return false;
        }
        // The owner's id, which the agent's tools know; a mirror row has its own local id.
        String processId = monitor.processId();
        String reason = entry.getTerminationReason();
        if (reason != null) {
            ChatCompleter.showNotice(renderer.yellow("  ! Process watchdog killed " + processId + ": "
                    + reason + "; waking agent"));
        } else {
            ChatCompleter.showNotice(renderer.cyan("  ↻ Monitored process " + processId
                    + " exited; waking agent"));
        }
        return true;
    }

    private void showWatchdogNotice(String notice) {
        ChatCompleter.showNotice(renderer.yellow("  ! " + notice));
    }

    private void handleSubagentIdleAlert(String subagentId, String notice) {
        if (!acceptingProcessWakeups.get() || forceAgentic) return;
        ChatCompleter.showNotice(renderer.cyan("  ↻ Subagent " + subagentId
                + " went idle; alerting agent"));
        messageHandler.handleExternalMessage(notice);
    }

    private void closeSubagentIdleWatchdog() {
        SubagentIdleWatchdog watchdog = subagentIdleWatchdog;
        subagentIdleWatchdog = null;
        if (watchdog != null) watchdog.close();
    }

    /** The agent's notice for a monitored process that ended, with the time it ended. */
    static String processCompletionNotice(BackgroundProcessManager.ProcessEntry entry,
                                          BackgroundProcessManager.ProcessMonitor monitor) {
        // No exit code means the owning session never reported one (coordination marked the
        // process lost). That is not a failure: say so instead of inventing -1.
        boolean unreported = entry.getExitCode() == null && entry.getTerminationReason() == null;
        String description = entry.getDescription() == null
                ? entry.getCommand() : entry.getDescription();
        return "[System process completion]\n"
                + "Process " + monitor.processId() + " finished with state "
                + entry.getState().name().toLowerCase(Locale.ROOT)
                + (unreported ? " and no reported exit code.\n"
                + "The owning session did not report an exit; the process may have finished normally. "
                + "Check the output log before re-running anything.\n"
                : " and exit code " + (entry.getExitCode() == null ? -1 : entry.getExitCode()) + ".\n")
                + (entry.getTerminationReason() == null ? ""
                : "Killed by the kompile process watchdog: " + entry.getTerminationReason() + "\n")
                + "Description: " + description + "\n"
                + "Duration: " + ProcessManagementTool.formatDuration(entry.getDuration()) + "\n"
                + (entry.getEndTime() == null ? ""
                : "Ended: " + ChatMessageHandler.EVENT_TIME_FORMAT.format(entry.getEndTime()) + "\n")
                + "Output log: " + entry.getOutputFile() + "\n"
                + (monitor.message().isBlank() ? ""
                : "Monitor instructions: " + monitor.message() + "\n")
                + "Inspect the process output if relevant, then continue the parent task.";
    }

    /** Turn a terminal Ctrl+B task into a mandatory agent turn, not just a UI notification. */
    private void handleBackgroundTaskCompletion(BackgroundTaskManager.BackgroundTask task) {
        if (task == null || !task.wasBackgrounded() || forceAgentic || !acceptingProcessWakeups.get()) return;
        String output = task.getOutput() == null ? "" : task.getOutput().strip();
        if (output.length() > 2_000) {
            output = output.substring(0, 2_000) + "\n… [truncated; inspect the task log]";
        }
        String message = "[System background task completion]\n"
                + "Background task " + task.getId() + " finished with state "
                + task.getStatus().name().toLowerCase(Locale.ROOT) + ".\n"
                + "Description: " + task.getDescription() + "\n"
                + "Duration: " + task.getElapsedTime() + "\n"
                + (task.getCompletedAt() == null ? ""
                : "Ended: " + ChatMessageHandler.EVENT_TIME_FORMAT.format(task.getCompletedAt()) + "\n")
                + (task.getError() == null ? "" : "Error: " + task.getError().getMessage() + "\n")
                + (output.isBlank() ? "" : "Captured output:\n" + output + "\n")
                + "Review the completed task, use its result if relevant, and continue the user's work.";
        ChatCompleter.showNotice(renderer.cyan(
                "  ↻ Background task " + task.getId() + " finished; waking agent"));
        messageHandler.handleExternalMessage(message);
    }

    /**
     * Best-effort export of this session's transcript into the current project's
     * versioned {@code data/chats/} directory and chat catalog, so the conversation
     * is captured as locally-versioned project metadata rather than living only in
     * the global {@code ~/.kompile/conversations} store.
     *
     * <p>No-op when the working directory is not inside a kompile project, or when
     * the transcript was never written (an empty session). Failures are swallowed —
     * exporting must never break session shutdown.</p>
     */
    private void exportTranscriptToProject() {
        try {
            Path transcript = chatHistory.getTranscriptFile();
            if (transcript == null || !Files.exists(transcript)) {
                return;
            }
            KompileProjectStore store = new KompileProjectStore();
            Optional<Path> projectRoot = store.findProjectRoot(workingDirectory);
            if (projectRoot.isEmpty()) {
                return;
            }
            Path root = projectRoot.get();
            Path chatsDir = root.resolve("data/chats");
            Files.createDirectories(chatsDir);

            // Copy the full transcript content (not just a catalog stub) so the
            // conversation is fully reproducible from the versioned project.
            Files.copy(transcript, chatsDir.resolve(sessionId + ".txt"),
                    StandardCopyOption.REPLACE_EXISTING);

            // Upsert the catalog entry, preserving the original createdAt if present.
            List<KompileProjectChatSession> sessions = new ArrayList<>(store.listChatSessions(root));
            String now = Instant.now().toString();
            String createdAt = sessions.stream()
                    .filter(s -> sessionId.equals(s.getSessionId()))
                    .map(KompileProjectChatSession::getCreatedAt)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(now);
            String exportedTitle = sessionTitle.get();
            if (exportedTitle == null) {
                exportedTitle = deriveTranscriptTitle(transcript);
            }
            sessions.removeIf(s -> sessionId.equals(s.getSessionId()));
            sessions.add(KompileProjectChatSession.builder()
                    .sessionId(sessionId)
                    .title(exportedTitle)
                    .source("kompile-cli")
                    .messageCount(sessionMetrics.getTotalTurns())
                    .createdAt(createdAt)
                    .updatedAt(now)
                    .build());
            store.writeChatCatalog(root, sessions);
        } catch (Exception e) {
            // Best-effort — never fail session shutdown on export.
        }
    }

    /**
     * Derives a short, human-readable title from the first user message in the
     * transcript (lines are prefixed with {@code "> "}). Falls back to the session id.
     */
    private String deriveTranscriptTitle(Path transcript) {
        String title = findTranscriptTitle(transcript);
        return title == null ? "Session " + sessionId : title;
    }

    private String findTranscriptTitle(Path transcript) {
        try {
            boolean insideReminderBlock = false;
            for (String line : Files.readAllLines(transcript)) {
                if (!line.startsWith("> ")) {
                    continue;
                }
                String content = line.substring(2);
                // Skip reminder decoration so resumed titles keep the original wording.
                if (ReminderManager.opensReminderBlock(content)) {
                    insideReminderBlock = true;
                    continue;
                }
                if (insideReminderBlock) {
                    if (ReminderManager.closesReminderBlock(content)) {
                        insideReminderBlock = false;
                    }
                    continue;
                }
                String title = ChatSessionTitle.fromPrompt(content);
                // Remaining '<' openers are command/infra wrappers, not user content.
                if (title != null && !title.startsWith("<command-")
                        && !title.startsWith("<local-command-")) {
                    return title;
                }
            }
        } catch (Exception ignored) {
            // fall through to no stored title
        }
        return null;
    }

    private void restoreSessionTitle() {
        if (sessionTitle.get() != null) return;
        String restored = chatHistory.readSessionTitle();
        if (restored == null) {
            restored = findTranscriptTitle(chatHistory.getTranscriptFile());
        }
        if (restored != null) {
            sessionTitle.replace(restored);
        }
    }

    /** Set the title once from the first user prompt accepted by this session. */
    synchronized void initializeSessionTitleFromPrompt(String prompt) {
        if (sessionTitle.initializeFromPrompt(prompt)) {
            // Persist the [title] marker so resume and compaction keep the original wording.
            chatHistory.logSessionTitle(sessionTitle.get());
            // The shared registry can block on another session's file lock/fsync.
            // Mirror on the existing turn owner, never on the input thread.
            sessionTitleSyncPending.set(true);
            if (activeTerminal != null) {
                renderer.setReadyTerminalTitle(sessionTitle.get());
            }
            if (chatConfig != null && !chatConfig.isKompileLocalServing()
                    && !resourcesClosed.get() && !interactiveFinished) {
                titleGeneration = ChatTitleGenerator.start(chatConfig, workingDirectory, prompt,
                        this::applyGeneratedSessionTitle);
            }
        }
    }

    private synchronized void applyGeneratedSessionTitle(String generated) {
        if (resourcesClosed.get() || interactiveFinished) return;
        // A rename from another UI/process is authoritative too.
        if (chatHistory.readTitleOverride() != null || !sessionTitle.applyGenerated(generated)) return;
        chatHistory.logSessionTitle(sessionTitle.get());
        sessionTitleSyncPending.set(true);
        if (activeTerminal != null) renderer.setReadyTerminalTitle(sessionTitle.get());
    }

    private void cancelTitleGeneration() {
        ChatTitleGenerator pending;
        synchronized (this) { pending = titleGeneration; }
        if (pending != null) pending.close();
    }

    /** Called by the turn owner before model work; no extra executor is needed. */
    void syncPendingSessionTitle() {
        if (sessionTitleSyncPending.compareAndSet(true, false)) {
            lifecycleManager.syncSessionTitle(sessionTitle.get());
        }
    }

    /** Called by the turn owner after conversational activity to refresh lastActiveAt. */
    void touchSessionActivity() {
        if (lifecycleManager != null) {
            lifecycleManager.touchSessionActivity();
        }
    }

    /** Replace the prompt-derived title with an explicit user-provided title. */
    synchronized String setSessionTitle(String title) {
        String updated = sessionTitle.replace(chatHistory.renameSession(title));
        if (activeTerminal != null) {
            renderer.setReadyTerminalTitle(updated);
        }
        return updated;
    }

    String displayedSessionTitle() {
        return readyTerminalTitle(defaultTerminalTitle());
    }

    String currentSessionTitle() {
        String override = chatHistory.readTitleOverride();
        if (override != null && !override.equals(sessionTitle.get())) sessionTitle.replace(override);
        return sessionTitle.get();
    }

    private String defaultTerminalTitle() {
        return "kompile chat" + (localMode ? " (local)" : " — " + agentName);
    }

    private String readyTerminalTitle(String fallback) {
        String current = currentSessionTitle();
        return current == null ? fallback : current;
    }

    // ── Role assignment at startup (called by ChatCommand) ───────────────────

    /**
     * Assign a role at startup (before REPL loop starts).
     * Called by ChatCommand when --role or --roles is used.
     */
    public void assignRoleAtStartup(String roleName) {
        RoleConfig role = roleManager.setActiveRole(roleName);
        if (role == null) {
            System.out.println(renderer.yellow("  Warning: Role not found: ") + roleName);
            System.out.println(renderer.dim("  Continuing with default agent"));
            System.out.println();
            return;
        }

        // The role becomes the chat's agent on every route: each turn builds
        // its prompt, tools and compaction from it. A server-mode turn carries
        // that prompt to the server agent, which stays the one the user chose.
        String previousAgent = localAgentName;
        AgentConfig roleAgent = role.toAgentConfig();
        localAgentName = roleAgent.getName();
        agenticLoop.setAgentConfig(roleAgent);

        System.out.println();
        System.out.println(renderer.green("  ✓ Role assigned: ") + renderer.cyan(role.getName()));
        System.out.println("  " + role.getDisplayName() + renderer.dim(" - " + role.getDescription()));
        System.out.println();
        System.out.println(renderer.dim("  Agent set to " + localAgentName + " (was " + previousAgent + ")"));
        System.out.println(renderer.dim("  Use /roles to change"));
        System.out.println();

        // Track in metrics
        sessionMetrics.setAgentName(localAgentName);
        sessionMetrics.setActiveRole(role.getName());
    }

    // ── Status bar accessor ───────────────────────────────────────────────────

    /**
     * Expose the status bar for subagent tracking from external callers.
     */
    public StatusBar getStatusBar() {
        return statusBar;
    }

    /**
     * Expose the unified TUI for external callers that need layout access.
     */
    public KompileTui getTui() {
        return tui;
    }

    /** Router for the turn-release hand-off that drains deferred commands. */
    ChatCommandRouter getCommandRouter() {
        return commandRouter;
    }

    // ── TUI prompt building ───────────────────────────────────────────────────

    /**
     * Builds the prompt string sized to the given terminal width.
     */
    private String buildPrompt(int termWidth) {
        // Standard chat reports completion live via handleBackgroundTaskCompletion.
        // Drain its legacy queue without replaying expired notices at the next prompt.
        List<BackgroundTaskManager.BackgroundTask> notifications = backgroundTaskManager.drainNotifications();
        if (forceAgentic && !notifications.isEmpty()) {
            for (BackgroundTaskManager.BackgroundTask task : notifications) {
                ChatCompleter.showNotice("Background task [" + task.getId() + "] "
                        + task.getStatus().name().toLowerCase(Locale.ROOT) + " · "
                        + task.getElapsedTime() + " · /jobs shows retained output");
            }
        }

        StringBuilder prompt = new StringBuilder();
        prompt.append("kompile");
        String viewedSubagent = activityPanel.viewedSubagentId();
        if (!viewedSubagent.isBlank()) {
            prompt.append("[").append(viewedSubagent).append("]");
        }
        if (editingQueuedMessageId != null) {
            prompt.append("[edit:").append(editingQueuedMessageId).append("]");
        }

        // Queue count and chain progress are live status-bar state. Embedding them
        // in readLine's immutable prompt leaves stale kompile[N] text after dequeue
        // or Up-to-edit and makes acknowledged messages look permanently queued.

        // Show planning mode indicator
        if (agenticLoop.isPlanningMode()) {
            prompt.append(renderer.cyan("[plan]"));
        }

        prompt.append("> ");
        return prompt.toString();
    }

    /**
     * Starts the animated "Generating..." spinner with terminal title update.
     * Call {@link #stopGeneratingSpinner()} when the response starts arriving.
     */
    public void printGeneratingIndicator() {
        String chainInfo = "";
        if (backgroundTaskManager.isInQueueChain()) {
            int current = backgroundTaskManager.getQueueChainCurrent();
            int total = backgroundTaskManager.getQueueChainTotal();
            chainInfo = renderer.dim(" [" + current + "/" + total + "]");
        }
        stopGeneratingSpinner(); // stop any previous spinner
        if (!uiSession.usesLegacyOutput() || ChatCompleter.hasLineReader()) {
            // JLine owns the editable row. Activity belongs in the fixed status
            // bar; a carriage-return spinner corrupts the prompt and can scroll.
            ChatCompleter.setActivity("Thinking");
            // ChatCompleter.setActivity drives both the status bar and the tab title.
            statusBar.requestRedraw();
            return;
        }
        generatingSpinner = renderer.startGeneratingSpinner(chainInfo);
    }

    /**
     * Stops the animated generating spinner and clears the line.
     */
    public void stopGeneratingSpinner() {
        TerminalRenderer.SpinnerHandle spinner = generatingSpinner;
        if (spinner != null) {
            spinner.stop();
            generatingSpinner = null;
        }
        if (!uiSession.usesLegacyOutput() || ChatCompleter.hasLineReader()) {
            // First output is the transition from model thinking to streamed response.
            // Completion/error paths clear the activity explicitly later.
            String activity = ChatCompleter.getActivity();
            if (activity != null && activity.toLowerCase(Locale.ROOT).contains("think")) {
                ChatCompleter.setActivity("Responding");
            }
            statusBar.requestRedraw();
        }
    }

    // ── Queue editing / auto-dequeue ─────────────────────────────────────────

    private void finishQueuedMessageEdit(String line) {
        String id = editingQueuedMessageId;
        editingQueuedMessageId = null;
        if (id == null) return;

        String content = line == null ? "" : line.strip();
        if (content.isBlank()) {
            messageQueue.cancelEdit(id);
            ChatCompleter.showNotice(renderer.dim("  Queue edit cancelled [" + id + "]"));
            activityPanel.refresh();
            return;
        }

        if (!messageQueue.update(id, content)) {
            tui.printInScrollRegion(renderer.yellow(
                    "  Queued message no longer exists [" + id + "]"));
            activityPanel.refresh();
            return;
        }

        ChatCompleter.showNotice(renderer.green("  ✓ Updated queued message [" + id + "]"));
        activityPanel.refresh();
        if (!llmBusy && isAutoDequeueEnabled()) {
            MessageQueue.QueuedMessage next = messageQueue.peek();
            if (next != null && next.getId().equals(id)) {
                queueManager.sendNextQueuedMessage();
            }
        }
    }

    // ── Auto-dequeue / task completion ───────────────────────────────────────

    /**
     * Completes the current task. Successor dispatch is deferred until the
     * ChatMessageHandler owner thread releases its active resources, where
     * mandatory process events are prioritized ahead of ordinary user input.
     */
    public void completeTaskWithAutoDequeue() {
        backgroundTaskManager.completeCurrentTask();
        ChatCompleter.setActivity(null);
    }

    /**
     * Called after ChatMessageHandler has cleared the completed dispatch owner.
     * In particular, an Escape interruption reaches this point only after the old
     * thread can no longer overwrite the next turn's active-thread references.
     */
    void dispatchQueuedMessageAfterTurnRelease() {
        if (llmBusy) return;
        dispatchNextQueuedMessageIfEligible();
    }

    private void dispatchNextQueuedMessageIfEligible() {
        if (llmBusy) return;

        // Continue either the normal auto-dequeue policy or an explicit
        // /queue-send-all chain. Both consult the queue manager's single state.
        if ((isAutoDequeueEnabled() || backgroundTaskManager.isInQueueChain())
                && !messageQueue.isEmpty()) {
            MessageQueue.QueuedMessage nextMsg = messageQueue.peek();
            if (nextMsg != null) {
                if (nextMsg.getStatus()
                        == MessageQueue.QueuedMessage.QueuedMessageStatus.EDITING) {
                    if (backgroundTaskManager.isInQueueChain()) {
                        backgroundTaskManager.endQueueChain();
                    }
                    ChatCompleter.showNotice(renderer.yellow(
                            "  Queue paused while [" + nextMsg.getId() + "] is being edited"));
                    statusBar.requestRedraw();
                    return;
                }
                // Start chain tracking if not already in a chain
                if (!backgroundTaskManager.isInQueueChain()) {
                    backgroundTaskManager.startQueueChain(messageQueue.size());
                }
                backgroundTaskManager.advanceQueueChain();

                int current = backgroundTaskManager.getQueueChainCurrent();
                int total = backgroundTaskManager.getQueueChainTotal();
                int remaining = messageQueue.size() - 1;

                MessageQueue.QueuedMessage dequeued =
                        messageHandler.dispatchNextQueuedMessage();
                if (dequeued == null) {
                    backgroundTaskManager.endQueueChain();
                    ChatCompleter.showNotice(renderer.yellow(
                            "  Queue paused because the upcoming message is being edited"));
                    statusBar.requestRedraw();
                    return;
                }

                ChatCompleter.showNotice(renderer.green("  ✓ Complete ")
                        + renderer.dim("→ sending next (" + current + "/" + total + ") → ")
                        + StringUtils.truncate(dequeued.getContent(), 60)
                        + (remaining > 0 ? renderer.dim(" (" + remaining + " more queued)") : ""));
                statusBar.requestRedraw();
                sessionMetrics.recordMessageAutoDequeued();
                return;
            }
        }

        // End queue chain if we're done
        if (backgroundTaskManager.isInQueueChain()) {
            int total = backgroundTaskManager.getQueueChainTotal();
            backgroundTaskManager.endQueueChain();
            ChatCompleter.showNotice(renderer.green("  ✓ All " + total + " queued messages processed"));
            statusBar.requestRedraw();
        }
    }

    /**
     * Finish an interrupted turn. Its queued successor is intentionally not
     * claimed here; dispatchTurn invokes the owner-release hand-off immediately
     * after the interrupted thread has relinquished its active resources.
     */
    public void completeTaskWithoutAutoDequeue() {
        backgroundTaskManager.completeCurrentTask();
        // requestCancel/setActivityAfterTurn already published the transient
        // interruption state. Keep it visible until the next turn replaces it.
        statusBar.requestRedraw();
    }

    // ── Key binding helper ────────────────────────────────────────────────────

    static final String STANDARD_CHAT_UP_WIDGET = "standard-chat-contextual-up";
    static final String STANDARD_CHAT_DOWN_WIDGET = "standard-chat-activity-down";
    static final String STANDARD_CHAT_PARENT_WIDGET = "standard-chat-activity-parent";
    static final String STANDARD_CHAT_PAGE_UP_WIDGET = "standard-chat-transcript-page-up";
    static final String STANDARD_CHAT_PAGE_DOWN_WIDGET = "standard-chat-transcript-page-down";
    static final String STANDARD_CHAT_SCROLL_TOP_WIDGET = "standard-chat-transcript-top";
    static final String STANDARD_CHAT_SCROLL_BOTTOM_WIDGET = "standard-chat-transcript-bottom";
    static final String STANDARD_CHAT_SCROLL_MOUSE_WIDGET = "standard-chat-transcript-mouse";
    static final String STANDARD_CHAT_COPY_WIDGET = "standard-chat-transcript-copy";

    static void bindBackgroundKey(Map<String, KeyMap<Binding>> keyMaps) {
        Reference background = new Reference("background-task");
        for (KeyMap<Binding> keyMap : keyMaps.values()) {
            if (keyMap != null) {
                keyMap.bind(background, KeyMap.ctrl('B'));
            }
        }
    }

    enum StandardUpAction {
        MOVE_WITHIN_DRAFT,
        EDIT_LATEST_QUEUED,
        PREVIOUS_HISTORY,
        KEEP_DRAFT
    }

    /**
     * Resolve the one unambiguous action for Up in standard chat.
     */
    static StandardUpAction resolveStandardUpAction(
            String buffer, int cursor, boolean hasQueuedMessage, boolean browsingHistory) {
        String text = buffer == null ? "" : buffer;
        int safeCursor = Math.max(0, Math.min(cursor, text.length()));
        if (text.substring(0, safeCursor).indexOf('\n') >= 0) {
            return StandardUpAction.MOVE_WITHIN_DRAFT;
        }
        if (text.isEmpty() && hasQueuedMessage) {
            return StandardUpAction.EDIT_LATEST_QUEUED;
        }
        if (text.isEmpty() || browsingHistory) {
            return StandardUpAction.PREVIOUS_HISTORY;
        }
        return StandardUpAction.KEEP_DRAFT;
    }

    static void bindStandardChatUpArrow(LineReaderImpl reader, MessageQueue queue) {
        bindStandardChatUpArrow(reader, queue, null, null, ignored -> { });
    }

    private static void bindStandardChatUpArrow(
            LineReaderImpl reader, MessageQueue queue,
            StandardChatActivityPanel activityPanel, KompileTui tui,
            Consumer<String> queueEditStarted) {
        reader.getWidgets().put(STANDARD_CHAT_UP_WIDGET, () -> {
            // The modal picker owns the screen: Up scrolls its content (same
            // direction and magnitude as the mouse wheel) instead of recalling
            // history — the picker prompt itself takes typed numbers/names.
            if (tui != null && tui.isTemporaryWindowActive()) {
                tui.scrollContent(3);
                redisplayWithContent(reader, tui);
                return true;
            }
            String text = reader.getBuffer().toString();
            if (text.isBlank() && tui != null && tui.navigateSidebar(-1)) return true;
            if (activityPanel != null && activityPanel.isFocused()) {
                if (text.isBlank() && activityPanel.selectPrevious()) {
                    redisplayWithContent(reader, tui);
                    return true;
                }
                activityPanel.clearSelection();
            }
            int historyIndex = reader.getHistory().index();
            boolean browsingHistory = reader.getHistory().size() > 0
                    && historyIndex >= reader.getHistory().first()
                    && historyIndex <= reader.getHistory().last();
            StandardUpAction action = resolveStandardUpAction(
                    text, reader.getBuffer().cursor(), !queue.isEmpty(), browsingHistory);

            if (action == StandardUpAction.MOVE_WITHIN_DRAFT
                    || action == StandardUpAction.PREVIOUS_HISTORY) {
                reader.callWidget(LineReader.UP_LINE_OR_HISTORY);
                return true;
            }
            if (action == StandardUpAction.EDIT_LATEST_QUEUED) {
                List<MessageQueue.QueuedMessage> queued = queue.getAll();
                if (!queued.isEmpty()) {
                    MessageQueue.QueuedMessage latest = queued.stream()
                            .filter(message -> message.getStatus()
                                    == MessageQueue.QueuedMessage.QueuedMessageStatus.EDITING)
                            .findFirst()
                            .orElse(queued.get(queued.size() - 1));
                    if (queue.beginEdit(latest.getId())) {
                        queueEditStarted.accept(latest.getId());
                        reader.getBuffer().write(latest.getContent());
                        if (activityPanel != null) {
                            activityPanel.refresh();
                        }
                        ChatCompleter.refreshPostDisplay(reader);
                    }
                }
                return true;
            }

            // A non-empty single-line draft remains untouched. History is still
            // available after clearing the prompt, so Up cannot destroy typed text.
            redisplayWithContent(reader, tui);
            return true;
        });

        Reference contextualUp = new Reference(STANDARD_CHAT_UP_WIDGET);
        KeyMap<Binding> emacs = reader.getKeyMaps().get(LineReader.EMACS);
        emacs.bind(contextualUp, "\033[A", "\033OA");
    }

    static void bindStandardChatActivityKeys(
            LineReaderImpl reader,
            MessageQueue queue,
            StandardChatActivityPanel activityPanel,
            KompileTui tui) {
        bindStandardChatActivityKeys(
                reader, queue, activityPanel, tui, ignored -> { }, () -> "");
    }

    static void bindStandardChatActivityKeys(
            LineReaderImpl reader,
            MessageQueue queue,
            StandardChatActivityPanel activityPanel,
            KompileTui tui,
            Consumer<String> queueEditStarted) {
        bindStandardChatActivityKeys(
                reader, queue, activityPanel, tui, queueEditStarted, () -> "");
    }

    static void bindStandardChatActivityKeys(
            LineReaderImpl reader,
            MessageQueue queue,
            StandardChatActivityPanel activityPanel,
            KompileTui tui,
            Consumer<String> queueEditStarted,
            Supplier<String> clipboardTextSupplier) {
        // The notice reports what the copy achieved once the native helper has
        // run, not that a copy was attempted; it arrives on the clipboard thread,
        // so it is routed through the session that bound these keys.
        ChatSessionContext owner = ChatSessionContext.current();
        bindStandardChatActivityKeys(
                reader, queue, activityPanel, tui, queueEditStarted, clipboardTextSupplier,
                text -> ClipboardUtil.copyToClipboardAsync(text, reader.getTerminal())
                        .thenAccept(owner.wrapConsumer(result -> ChatCompleter.showNotice(
                                "  " + ClipboardUtil.describe(result, text.length())))));
    }

    static void bindStandardChatActivityKeys(
            LineReaderImpl reader,
            MessageQueue queue,
            StandardChatActivityPanel activityPanel,
            KompileTui tui,
            Consumer<String> queueEditStarted,
            Supplier<String> clipboardTextSupplier,
            Consumer<String> clipboardCopyConsumer) {
        bindStandardChatUpArrow(reader, queue, activityPanel, tui, queueEditStarted);

        Widget originalDown = reader.getWidgets().get(LineReader.DOWN_LINE_OR_HISTORY);
        reader.getWidgets().put(STANDARD_CHAT_DOWN_WIDGET, () -> {
            if (tui != null && tui.isTemporaryWindowActive()) {
                tui.scrollContent(-3);
                redisplayWithContent(reader, tui);
                return true;
            }
            if (reader.getBuffer().toString().isBlank() && tui != null && tui.navigateSidebar(1)) return true;
            String text = reader.getBuffer().toString();
            if (text.isBlank() && activityPanel.selectNext()) {
                redisplayWithContent(reader, tui);
                return true;
            }
            if (activityPanel.isFocused()) {
                activityPanel.clearSelection();
            }
            return originalDown == null || originalDown.apply();
        });
        reader.getKeyMaps().get(LineReader.EMACS).bind(
                new Reference(STANDARD_CHAT_DOWN_WIDGET), "\033[B", "\033OB");

        Widget originalLeft = reader.getWidgets().get(LineReader.BACKWARD_CHAR);
        reader.getWidgets().put(STANDARD_CHAT_PARENT_WIDGET, () -> {
            if (tui != null && tui.isTemporaryWindowActive()) {
                return originalLeft == null || originalLeft.apply();
            }
            if (reader.getBuffer().toString().isBlank() && activityPanel.selectParent()) {
                redisplayWithContent(reader, tui);
                return true;
            }
            return originalLeft == null || originalLeft.apply();
        });
        reader.getKeyMaps().get(LineReader.EMACS).bind(
                new Reference(STANDARD_CHAT_PARENT_WIDGET), "\033[D", "\033OD");

        reader.getWidgets().put(STANDARD_CHAT_PAGE_UP_WIDGET, () -> {
            boolean changed = tui != null && tui.pageContent(1);
            redisplayWithContent(reader, tui);
            return changed;
        });
        reader.getWidgets().put(STANDARD_CHAT_PAGE_DOWN_WIDGET, () -> {
            boolean changed = tui != null && tui.pageContent(-1);
            redisplayWithContent(reader, tui);
            return changed;
        });
        reader.getWidgets().put(STANDARD_CHAT_SCROLL_TOP_WIDGET, () -> {
            boolean changed = tui != null && tui.scrollToTop();
            redisplayWithContent(reader, tui);
            return changed;
        });
        reader.getWidgets().put(STANDARD_CHAT_SCROLL_BOTTOM_WIDGET, () -> {
            boolean changed = tui != null && tui.scrollToBottom();
            redisplayWithContent(reader, tui);
            return changed;
        });
        // Shift+Ctrl+C copies the retained transcript selection. Only the
        // modified-key encodings are bound: terminals that reserve the shortcut
        // (xterm/VTE keep Shift+Ctrl chords for themselves) simply never send
        // them, and plain Ctrl+C's modifyOtherKeys form (27;5;67) is deliberately
        // NOT bound so cancellation behavior can never be hijacked.
        reader.getWidgets().put(STANDARD_CHAT_COPY_WIDGET, () -> {
            boolean changed = false;
            if (tui != null) {
                String selected = tui.getSelectedTranscriptText();
                if (!selected.isEmpty()) {
                    clipboardCopyConsumer.accept(selected);
                    changed = true;
                }
            }
            redisplayWithContent(reader, tui);
            return changed;
        });
        MouseEvent[] previousMouseEvent = new MouseEvent[1];
        reader.getWidgets().put(STANDARD_CHAT_SCROLL_MOUSE_WIDGET, () -> {
            boolean changed = false;
            try {
                MouseEvent event = readStandardChatMouseEvent(reader, previousMouseEvent[0]);
                if (event != null && tui != null) {
                    previousMouseEvent[0] = event;
                    switch (event.getButton()) {
                        case WheelUp -> changed = tui.scrollSidebarAt(event.getX(), event.getY(), -3)
                                || tui.scrollChatTitle(3, event.getY()) || tui.scrollContent(3);
                        case WheelDown -> changed = tui.scrollSidebarAt(event.getX(), event.getY(), 3)
                                || tui.scrollChatTitle(-3, event.getY()) || tui.scrollContent(-3);
                        case Button1 -> {
                            switch (event.getType()) {
                                case Pressed -> {
                                    changed = tui.handleSidebarLatestClick(event.getX(), event.getY())
                                            || tui.clickSidebarAt(event.getX(), event.getY()) || tui.handleScrollToBottomClick(
                                            event.getX(), event.getY());
                                    if (!changed) {
                                        changed = tui.beginTranscriptSelection(
                                                event.getX(), event.getY());
                                    }
                                }
                                case Dragged -> changed = tui.dragTranscriptSelection(
                                        event.getX(), event.getY());
                                case Released -> changed = tui.finishTranscriptSelection(
                                        event.getX(), event.getY());
                                default -> { /* ignore motion without Button1 */ }
                            }
                        }
                        case Button2 -> {
                            if (event.getType() == MouseEvent.Type.Pressed) {
                                String clipboardText = clipboardTextSupplier.get();
                                changed = ChatCompleter.insertPastedText(reader, clipboardText);
                            }
                        }
                        case Button3 -> {
                            if (event.getType() == MouseEvent.Type.Pressed) {
                                String selected = tui.getSelectedTranscriptText();
                                if (!selected.isEmpty()
                                        && tui.isTranscriptCoordinate(event.getX(), event.getY())) {
                                    clipboardCopyConsumer.accept(selected);
                                    changed = true;
                                } else {
                                    String clipboardText = clipboardTextSupplier.get();
                                    changed = ChatCompleter.insertPastedText(reader, clipboardText);
                                }
                            }
                        }
                        case NoButton -> {
                            if (event.getType() == MouseEvent.Type.Released) {
                                changed = tui.finishTranscriptSelection(
                                        event.getX(), event.getY());
                            }
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // A partial mouse report must never break the active prompt.
            }
            redisplayWithContent(reader, tui);
            return changed;
        });
        // Page keys must follow the active JLine map as well (emacs/vi/inputrc);
        // otherwise scrolling works only in the default map.
        for (KeyMap<Binding> activityKeys : reader.getKeyMaps().values()) {
            if (activityKeys == null) {
                continue;
            }
            activityKeys.bind(new Reference(STANDARD_CHAT_PAGE_UP_WIDGET),
                    keySequences(reader, InfoCmp.Capability.key_ppage,
                            "\033[5~", "\033[5;2~", "\033[1;2A")
                            .toArray(String[]::new));
            activityKeys.bind(new Reference(STANDARD_CHAT_PAGE_DOWN_WIDGET),
                    keySequences(reader, InfoCmp.Capability.key_npage,
                            "\033[6~", "\033[6;2~", "\033[1;2B")
                            .toArray(String[]::new));
            activityKeys.bind(new Reference(STANDARD_CHAT_SCROLL_TOP_WIDGET),
                    "\033[1;5H", "\033[5H");
            activityKeys.bind(new Reference(STANDARD_CHAT_SCROLL_BOTTOM_WIDGET),
                    "\033[1;5F", "\033[5F");
            activityKeys.bind(new Reference(STANDARD_CHAT_SCROLL_MOUSE_WIDGET),
                    keySequences(reader, InfoCmp.Capability.key_mouse,
                            "\033[M", "\033[<")
                            .toArray(String[]::new));
            activityKeys.bind(new Reference(STANDARD_CHAT_COPY_WIDGET),
                    "\033[27;6;67~", "\033[99;6u", "\033[67;6u");
        }

        Widget originalAccept = reader.getWidgets().get(LineReader.ACCEPT_LINE);
        if (originalAccept != null) {
            reader.getWidgets().put(LineReader.ACCEPT_LINE, () -> {
                if (tui != null && tui.isTemporaryWindowActive()) return originalAccept.apply();
                if (reader.getBuffer().toString().isBlank() && tui != null && tui.expandSidebarSelection()) return true;
                if (activityPanel.isFocused() && reader.getBuffer().toString().isBlank()) {
                    showActivityView(tui, activityPanel.openSelectedView());
                    redisplayWithContent(reader, tui);
                    return true;
                }
                if (activityPanel.isFocused()) {
                    activityPanel.clearSelection();
                }
                return originalAccept.apply();
            });
        }

        Widget originalDelete = reader.getWidgets().get(LineReader.DELETE_CHAR);
        if (originalDelete != null) {
            reader.getWidgets().put(LineReader.DELETE_CHAR, () -> {
                if (tui != null && tui.isTemporaryWindowActive()) return originalDelete.apply();
                // The results sidebar is a second selection surface over the same
                // activity rows (Down reaches it first when it has focus). Delete must
                // kill there too: route its selection into the activity panel's kill
                // path so stop semantics, status messages and the agent wake-up match
                // the process browser exactly. Without this branch the key falls
                // through to plain delete-char — silently doing nothing on a blank buffer.
                if (tui != null && tui.isSidebarFocused()
                        && reader.getBuffer().toString().isBlank()) {
                    String result = activityPanel.killByKey(tui.sidebarSelectedKey());
                    ChatCompleter.showNotice(result);
                    redisplayWithContent(reader, tui);
                    return true;
                }
                if (activityPanel.isFocused() && reader.getBuffer().toString().isBlank()) {
                    String result = activityPanel.killSelected();
                    StandardChatActivityPanel.ActivityView view = activityPanel.currentView();
                    if (view != null && !view.main()) {
                        showActivityView(tui, view);
                    } else {
                        ChatCompleter.showNotice(result);
                    }
                    redisplayWithContent(reader, tui);
                    return true;
                }
                if (activityPanel.isFocused()) {
                    activityPanel.clearSelection();
                }
                return originalDelete.apply();
            });
        }

        Widget originalSelfInsert = reader.getWidgets().get(LineReader.SELF_INSERT);
        if (originalSelfInsert != null) {
            reader.getWidgets().put(LineReader.SELF_INSERT, () -> {
                if (tui != null && tui.isTemporaryWindowActive()) return originalSelfInsert.apply();
                ChatCompleter.clearInterruptedOnInput();
                if (activityPanel.isFocused()) {
                    activityPanel.clearSelection();
                }
                if (!activityPanel.isViewingMain()
                        && activityPanel.viewedSubagentId().isBlank()) {
                    activityPanel.returnToMain();
                    tui.showMainView();
                }
                return originalSelfInsert.apply();
            });
        }

        Widget originalBackspace = reader.getWidgets().get(LineReader.BACKWARD_DELETE_CHAR);
        if (originalBackspace != null) {
            reader.getWidgets().put(LineReader.BACKWARD_DELETE_CHAR, () -> {
                if (tui != null && tui.isTemporaryWindowActive()) return originalBackspace.apply();
                ChatCompleter.clearInterruptedOnInput();
                if (activityPanel.isFocused()) {
                    activityPanel.clearSelection();
                }
                if (!activityPanel.isViewingMain()
                        && activityPanel.viewedSubagentId().isBlank()) {
                    activityPanel.returnToMain();
                    tui.showMainView();
                }
                return originalBackspace.apply();
            });
        }
    }

    private static void redisplayWithContent(LineReaderImpl reader, KompileTui tui) {
        // A plain content repaint moves the physical cursor but does not invalidate
        // JLine's cached prompt. Let the TUI clear and restore the input in one
        // synchronous widget frame so scrolling cannot leave the cursor at column 1.
        if (tui != null && tui.redrawForInputWidget()) {
            return;
        }
        reader.callWidget(LineReader.REDISPLAY);
    }

    private static List<String> keySequences(
            LineReaderImpl reader,
            InfoCmp.Capability capability,
            String... fallbackSequences) {
        LinkedHashSet<String> sequences = new LinkedHashSet<>();
        if (capability != null) {
            try {
                String terminalSequence = reader.getTerminal().getStringCapability(capability);
                if (terminalSequence != null && !terminalSequence.isBlank()) {
                    sequences.add(terminalSequence);
                }
            } catch (RuntimeException ignored) {
                // Fall back to standard ANSI sequences below.
            }
        }
        sequences.addAll(Arrays.asList(fallbackSequences));
        return new ArrayList<>(sequences);
    }

    /** Decode either legacy X10 reports or SGR reports used for drag selection. */
    private static MouseEvent readStandardChatMouseEvent(
            LineReaderImpl reader, MouseEvent previous) {
        if ("\033[<".equals(reader.getLastBinding())) {
            return readSgrMouseEvent(reader, previous);
        }
        return reader.readMouseEvent();
    }

    private static MouseEvent readSgrMouseEvent(LineReaderImpl reader, MouseEvent previous) {
        StringBuilder report = new StringBuilder(24);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
        try {
            while (report.length() < 64) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0) return null;
                long timeoutMillis = Math.max(1L,
                        TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                // The prefix was consumed by JLine's BindingReader. Coordinates
                // may already be in its pushback buffer (e.g. after a terminal
                // query), so reading the raw terminal here loses the report and
                // leaks its remaining bytes into the composer instead of selecting.
                int next = reader.peekCharacter(timeoutMillis);
                if (next == NonBlockingReader.READ_EXPIRED || next < 0) return null;
                char value = (char) reader.readCharacter();
                report.append(value);
                if (value == 'M' || value == 'm') {
                    return parseSgrMouseEvent(report.toString(), previous);
                }
                if (value != ';' && (value < '0' || value > '9')) return null;
            }
        } catch (IOError ignored) {
            // JLine wraps I/O failures when the terminal disappears mid-report.
        }
        return null;
    }

    static MouseEvent parseSgrMouseEvent(String report, MouseEvent previous) {
        if (report == null || report.length() < 6) return null;
        char terminator = report.charAt(report.length() - 1);
        if (terminator != 'M' && terminator != 'm') return null;
        String[] fields = report.substring(0, report.length() - 1).split(";", -1);
        if (fields.length != 3) return null;
        try {
            int code = Integer.parseInt(fields[0]);
            int reportedX = Integer.parseInt(fields[1]);
            int reportedY = Integer.parseInt(fields[2]);
            if (code < 0 || reportedX <= 0 || reportedY <= 0 || (code & ~0x7f) != 0) return null;
            int x = reportedX - 1;
            int y = reportedY - 1;
            EnumSet<MouseEvent.Modifier> modifiers = EnumSet.noneOf(MouseEvent.Modifier.class);
            if ((code & 4) != 0) modifiers.add(MouseEvent.Modifier.Shift);
            if ((code & 8) != 0) modifiers.add(MouseEvent.Modifier.Alt);
            if ((code & 16) != 0) modifiers.add(MouseEvent.Modifier.Control);

            MouseEvent.Type type;
            MouseEvent.Button button;
            if ((code & 64) != 0) {
                if ((code & 3) > 1 || (code & 32) != 0 || terminator != 'M') return null;
                type = MouseEvent.Type.Wheel;
                button = (code & 1) == 0
                        ? MouseEvent.Button.WheelUp : MouseEvent.Button.WheelDown;
            } else {
                button = switch (code & 3) {
                    case 0 -> MouseEvent.Button.Button1;
                    case 1 -> MouseEvent.Button.Button2;
                    case 2 -> MouseEvent.Button.Button3;
                    default -> MouseEvent.Button.NoButton;
                };
                if (terminator == 'm' || ((code & 3) == 3 && (code & 32) == 0)) {
                    type = MouseEvent.Type.Released;
                    if (button == MouseEvent.Button.NoButton && previous != null) {
                        button = previous.getButton();
                    }
                } else if ((code & 32) != 0) {
                    type = button == MouseEvent.Button.NoButton
                            ? MouseEvent.Type.Moved : MouseEvent.Type.Dragged;
                } else {
                    type = MouseEvent.Type.Pressed;
                }
            }
            return new MouseEvent(type, button, modifiers, x, y);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** Enable wheel reports and button-motion reports for transcript drag selection.
     * Right-click copies the managed selection; terminal-native menus require the
     * terminal's mouse override (usually Shift). Disabling capture also disables wheels.
     */
    static void enableTranscriptMouse(Terminal terminal) {
        if (terminal == null) return;
        try {
            terminal.writer().print("\033[?1000l\033[?1003l\033[?1002h\033[?1006h");
            terminal.writer().flush();
        } catch (RuntimeException | IOError ignored) {
            // The terminal may already be shutting down.
        }
    }

    /** Return mouse ownership to the terminal during startup reset, detach, and exit. */
    static void disableTranscriptMouse(Terminal terminal) {
        if (terminal == null) return;
        try {
            terminal.writer().print("\033[?1000l\033[?1002l\033[?1003l\033[?1006l");
            terminal.writer().flush();
        } catch (RuntimeException | IOError ignored) {
            // The terminal may already be shutting down.
        }
    }

    static <T> T withNativeMouseDuringAuthentication(Terminal terminal, Supplier<T> authentication) {
        // Browser/device authorization can block without an active readLine. In
        // that state no widget can consume captured clicks: let the terminal own
        // selection, copy, and hyperlink activation until the picker resumes.
        disableTranscriptMouse(terminal);
        try {
            return authentication.get();
        } finally {
            enableTranscriptMouse(terminal);
        }
    }

    private static void showActivityView(
            KompileTui tui,
            StandardChatActivityPanel.ActivityView view) {
        if (view == null) {
            return;
        }
        if (view.main()) {
            tui.showMainView();
        } else {
            tui.showActivityView(view.key(), view.title(), view.content());
        }
    }

    private static void refreshCurrentActivityView(
            KompileTui tui, StandardChatActivityPanel activityPanel) {
        StandardChatActivityPanel.ActivityView view = activityPanel.currentView();
        if ((tui.isResultsView() || tui.isImagePreviewView()
                || ResourceMonitorCommands.VIEW_KEY.equals(tui.getContentViewKey()))
                && (view == null || view.main())) return;
        if (view == null || view.main()) {
            if (!tui.isMainContentView()) {
                // Re-check the panel selection while the TUI draw lock is held. A
                // delayed Main refresh must not overwrite a child explicitly opened
                // after this callback captured its view snapshot.
                tui.showMainViewIf(() -> activityPanel.isViewingMain() && !tui.isImagePreviewView());
            }
            return;
        }
        // Explicit selection uses showActivityView. This refresh is identity-guarded
        // so a delayed child callback cannot reopen it after the user returned to Main.
        tui.updateActivityView(view.key(), view.title(), view.content());
    }

    void handleSubagentConfigCommand(String arguments) {
        String input = arguments == null ? "" : arguments.strip();
        Path path = ai.kompile.cli.main.chat.config.SubagentConfig.path();
        try {
            if (input.isEmpty() || input.equalsIgnoreCase("failover")) {
                if (activeReader == null) {
                    ChatCompleter.showNotice("The settings wizard needs an interactive terminal. Use /subagent-config status to inspect settings.");
                    return;
                }
                PickerHistoryState history = beginPickerHistory(activeReader);
                ChatCompleter.setTemporaryWindowActive(true);
                try {
                    if (input.isEmpty()) {
                        SubagentConfigCommands.wizard(activeReader, path,
                                tui::updateTemporaryWindow, tui::closeTemporaryWindow, chatConfig);
                    } else {
                        SubagentConfigCommands.failoverWizard(activeReader, path, chatConfig,
                                tui::updateTemporaryWindow, tui::closeTemporaryWindow);
                    }
                } finally {
                    endPickerHistory(activeReader, history);
                    ChatCompleter.setTemporaryWindowActive(false);
                    tui.closeTemporaryWindow();
                }
            } else {
                ChatCompleter.printAbove(SubagentConfigCommands.command(path, input));
            }
        } catch (IllegalArgumentException | IOException e) { ChatCompleter.showNotice(e.getMessage()); }
    }

    void handleCommandEnforcerCommand(CommandEnforcerCommands.Kind kind, String arguments) {
        String input = arguments == null ? "" : arguments.strip();
        Path path = kind.defaultPath();
        try {
            if (input.isEmpty()) {
                if (activeReader == null) {
                    ChatCompleter.showNotice("The settings wizard needs an interactive terminal. Use "
                            + kind.slashCommand() + " status to inspect settings.");
                    return;
                }
                PickerHistoryState history = beginPickerHistory(activeReader);
                ChatCompleter.setTemporaryWindowActive(true);
                try {
                    CommandEnforcerCommands.wizard(kind, activeReader, path,
                            tui::updateTemporaryWindow, tui::closeTemporaryWindow);
                } finally {
                    endPickerHistory(activeReader, history);
                    ChatCompleter.setTemporaryWindowActive(false);
                    tui.closeTemporaryWindow();
                }
            } else {
                ChatCompleter.printAbove(CommandEnforcerCommands.command(kind, path, input));
            }
        } catch (IllegalArgumentException | IOException e) {
            ChatCompleter.showNotice(e.getMessage());
        }
    }

    void openModelFailoverWizard(SessionModelLadder ladder) {
        LineReader reader = activeReader;
        if (reader == null) {
            ChatCompleter.showNotice("The failover wizard needs an interactive terminal. Use /model ladder status to inspect routes.");
            return;
        }
        PickerHistoryState history = beginPickerHistory(reader);
        ChatCompleter.setTemporaryWindowActive(true);
        try {
            var draft = ai.kompile.cli.main.chat.config.FailoverConfigWizard.edit(reader, ladder.enabled(),
                    ladder.rungs(), chatConfig, tui::updateTemporaryWindow);
            if (draft == null) return;
            ladder.replaceRungs(draft.rungs());
            ladder.setEnabled(draft.enabled());
            ladder.save(); // Preserve the ladder's own session/project/global persistence target.
        } catch (IOException | IllegalArgumentException e) {
            ChatCompleter.showNotice("Could not save model failover settings: " + e.getMessage());
        } finally {
            endPickerHistory(reader, history);
            ChatCompleter.setTemporaryWindowActive(false);
            tui.closeTemporaryWindow();
        }
    }

    void handleUiCommand(String arguments) {
        ChatUiConfig config = tui.getUiConfig();
        String input = arguments == null ? "" : arguments.strip();
        try {
            if (input.isEmpty()) {
                if (activeReader == null) { config.describe().forEach(ChatCompleter::printAbove); return; }
                ChatCompleter.setTemporaryWindowActive(true);
                try {
                    ChatUiWizard.run(activeReader, config, this::applyUiPreferences,
                            tui::updateTemporaryWindow, tui::closeTemporaryWindow, workingDirectory, sessionId, toolRegistry.ids());
                } finally { ChatCompleter.setTemporaryWindowActive(false); }
                return;
            }
            String[] parts = input.split("\\s+", 2);
            String value = parts.length > 1 ? parts[1].strip() : "";
            switch (parts[0]) {
                case "preset" -> { config.applyPreset(value); saveUiPreferences(config); }
                case "layout" -> { config.set("layout.mode", value); saveUiPreferences(config); }
                case "set" -> {
                    String[] setting = value.split("\\s+", 2);
                    if (setting.length != 2) throw new IllegalArgumentException("Usage: /ui set <setting.path> <value>");
                    config.set(setting[0], setting[1]); saveUiPreferences(config);
                }
                case "save" -> { config.save(value, workingDirectory, sessionId); applyUiPreferences(config); ChatCompleter.showNotice("UI overrides saved to " + config.persistencePath()); }
                case "sidebar" -> {
                    switch (value) {
                        case "toggle" -> toggleSidebarPreference();
                        case "focus" -> tui.toggleSidebarFocus();
                        case "expand" -> tui.toggleResultSelection();
                        default -> tui.openResultsDrawer();
                    }
                }
                case "results" -> tui.openResultsDrawer();
                case "inspect" -> { if (!value.isBlank()) tui.selectSidebarItem(value); tui.openResultInspector(); }
                case "next" -> tui.selectResult(1);
                case "previous", "prev" -> tui.selectResult(-1);
                case "section" -> tui.toggleSidebarSection(value);
                case "filter" -> tui.setSidebarFilter(value);
                case "pin" -> tui.pinSidebarSelection();
                case "close" -> { activityPanel.returnToMain(); tui.closeResultsView(); }
                case "status" -> config.describe().forEach(ChatCompleter::printAbove);
                default -> throw new IllegalArgumentException("Use /ui for the wizard; preset, layout, set, save, sidebar, results, inspect, next, previous, section, filter, pin, close, status are supported.");
            }
        } catch (IllegalArgumentException | IOException e) { ChatCompleter.showNotice(e.getMessage()); }
    }

    private void saveUiPreferences(ChatUiConfig config) throws IOException {
        if (activeReader instanceof LineReaderImpl reader) bindUiKeys(reader, config);
        try { config.saveDefault(); }
        catch (IOException | IllegalArgumentException e) {
            if (activeReader instanceof LineReaderImpl reader) bindUiKeys(reader, tui.getUiConfig());
            throw e;
        }
        applyUiPreferences(config);
    }

    private void toggleSidebarPreference() {
        // Picker edits are previews until completion; a shortcut must not save them behind Cancel.
        if (tui.isTemporaryWindowActive()) return;
        ChatUiConfig previous = tui.getUiConfig();
        tui.toggleSidebar();
        ChatUiConfig config = tui.getUiConfig();
        if (config.isSidebarVisible() == previous.isSidebarVisible()) return; // Narrow-window drawer, not a preference change.
        try { saveUiPreferences(config); }
        catch (IOException | IllegalArgumentException e) {
            applyUiPreferences(previous);
            ChatCompleter.showNotice("Could not save UI preferences: " + e.getMessage());
        }
    }

    private void applyUiPreferences(ChatUiConfig config) {
        if (activeReader instanceof LineReaderImpl reader) bindUiKeys(reader, config);
        tui.setUiConfig(config);
        activityPanel.resultDisplayBlocks().forEach(tui::upsertDisplayBlock);
        refreshCurrentActivityView(tui, activityPanel);
    }

    private final Map<String, Binding> uiOriginalBindings = new java.util.HashMap<>();
    private LineReader uiBindingReader;

    private void bindUiKeys(LineReaderImpl reader, ChatUiConfig config) {
        if (uiBindingReader != reader) { uiOriginalBindings.clear(); uiBindingReader = reader; }
        KeyMap<Binding> keys = reader.getKeyMaps().get(LineReader.EMACS);
        if (keys == null) return;
        bindUiKeyMap(keys, config, uiOriginalBindings);
        reader.getWidgets().put("kompile-ui-toggle", () -> { toggleSidebarPreference(); return true; });
        reader.getWidgets().put("kompile-ui-focus", () -> { activityPanel.clearSelection(); tui.toggleSidebarFocus(); return true; });
    }

    static void bindUiKeyMap(KeyMap<Binding> keys, ChatUiConfig config, Map<String, Binding> originals) {
        Map<String, String> desired = new java.util.LinkedHashMap<>();
        for (String action : List.of("toggle", "focus")) {
            char letter = config.getBinding(action).charAt(7);
            String widget = "kompile-ui-" + action;
            for (char key : new char[]{Character.toLowerCase(letter), Character.toUpperCase(letter)}) {
                String sequence = KeyMap.ctrl('X') + key;
                if (desired.containsKey(sequence)) throw new IllegalArgumentException("UI toggle and focus need different bindings");
                Binding bound = keys.getBound(sequence);
                if (bound != null && !originals.containsKey(sequence)
                        && !(bound instanceof Reference reference && reference.name().startsWith("kompile-ui-"))) {
                    throw new IllegalArgumentException("UI binding already used: ctrl-x " + key);
                }
                desired.put(sequence, widget);
            }
        }
        originals.forEach((key, binding) -> { if (binding == null) keys.unbind(key); else keys.bind(binding, key); });
        originals.clear();
        desired.forEach((key, widget) -> { originals.put(key, keys.getBound(key)); keys.bind(new Reference(widget), key); });
    }

    boolean handleProjectActivityCommand(String arguments) {
        String input = arguments == null ? "" : arguments.strip();
        if (input.isBlank() || input.equalsIgnoreCase("list")
                || input.equalsIgnoreCase("local") || input.equalsIgnoreCase("status")) {
            if (input.isBlank() && projectActivityController.isHistoricalBrowserVisible()) {
                projectActivityController.closeBrowser();
            }
            return false;
        }
        String[] parts = input.split("\\s+", 2);
        String command = parts[0].toLowerCase(Locale.ROOT);
        String value = parts.length > 1 ? parts[1].strip() : "";
        if (Set.of("session", "project", "global", "history", "outcomes", "transcript",
                "detail", "enter", "next", "previous", "prev", "search", "confirm", "annotate")
                .contains(command)) {
            projectActivityController.openConversationActivity(input);
            showActivityView(tui, activityPanel.openProjectActivity(""));
            return true;
        }
        switch (command) {
            case "agents", "dashboard" -> showActivityView(
                    tui, liveProjectActivityView());
            case "agent" -> {
                if (value.isBlank()) {
                    tui.printInScrollRegion(renderer.dim(
                            "  Usage: /activity agent <session-prefix|agent|role>"));
                } else {
                    showActivityView(tui, liveProjectActivityView(value));
                }
            }
            case "refresh" -> {
                if (!activityPanel.isViewingProjectActivity()) {
                    showActivityView(tui, liveProjectActivityView());
                }
                activityPanel.refreshProjectActivity();
            }
            case "close", "hide", "off" -> {
                projectActivityController.closeBrowser();
                activityPanel.returnToMain();
                tui.showMainView();
            }
            default -> tui.printInScrollRegion(renderer.dim(
                    "  Usage: /activity [agents | agent <filter> | refresh | close]"));
        }
        return true;
    }

    private StandardChatActivityPanel.ActivityView liveProjectActivityView() {
        projectActivityController.closeBrowser();
        return activityPanel.openProjectActivity("");
    }

    private StandardChatActivityPanel.ActivityView liveProjectActivityView(String filter) {
        projectActivityController.closeBrowser();
        return activityPanel.openProjectActivity(filter);
    }

    private void registerProjectActivityPresence() {
        String provider = localMode && chatConfig != null
                ? chatConfig.getProvider() : "kompile-server";
        if (provider == null || provider.isBlank()) provider = "kompile-chat";
        String role = roleManager.getActiveRoleName();
        if (role == null || role.isBlank()) role = localAgentName;
        String task = currentSessionTitle();
        if (task == null || task.isBlank()) task = "Standard chat session";
        coordinationManager.registerAgent(task, null, provider, 0,
                ProcessHandle.current().pid(), sessionId, role);
    }

    /**
     * Binds mode shortcuts as true two-key Ctrl+X chords. JLine's bind method
     * accepts independent key sequences as varargs, so passing Ctrl+X and "p"
     * separately would also intercept the printable letter p.
     */
    static void bindModeSwitchingHotkeys(KeyMap<Binding> keyMap) {
        bindCtrlXChord(keyMap, "toggle-plan-mode", 'p');
        bindCtrlXChord(keyMap, "show-todos", 't');
        bindCtrlXChord(keyMap, "cycle-agent", 'a');
    }

    private static void bindCtrlXChord(KeyMap<Binding> keyMap, String widgetName, char key) {
        String prefix = KeyMap.ctrl('X');
        keyMap.bind(
                new Reference(widgetName),
                prefix + Character.toLowerCase(key),
                prefix + Character.toUpperCase(key)
        );
    }

    /** Bind the configured cancel sequence in every keymap JLine may activate. */
    static void bindCancelKey(Map<String, KeyMap<Binding>> keyMaps, String keyBinding) {
        for (KeyMap<Binding> keyMap : keyMaps.values()) {
            if (keyMap != null) {
                keyMap.bind(new Reference("cancel-operation"), keyBinding);
            }
        }
    }

    /**
     * Resolves the cancel key binding string for JLine from the chat config.
     * Supports: ESCAPE (default), Ctrl+<letter> (e.g., "Ctrl+Q"), or raw key strings.
     */
    private String resolveCancelKeyBinding() {
        String key = "ESCAPE";
        if (chatConfig != null && chatConfig.getCancelKey() != null && !chatConfig.getCancelKey().isBlank()) {
            key = chatConfig.getCancelKey().trim().toUpperCase();
        }

        if ("ESCAPE".equals(key) || "ESC".equals(key)) {
            return "\033";
        }

        // Support Ctrl+<letter> format
        if (key.startsWith("CTRL+") && key.length() == 6) {
            char letter = key.charAt(5);
            return KeyMap.ctrl(Character.toUpperCase(letter));
        }

        // Fallback to escape
        return "\033";
    }

    // ── Package-accessible state accessors (used by collaborator classes) ────

    private String localProviderDisplayName() {
        if (chatConfig == null || chatConfig.getProvider() == null
                || chatConfig.getProvider().isBlank()) {
            return "local";
        }
        String provider = chatConfig.getProvider().trim().toLowerCase(java.util.Locale.ROOT);
        return SetupWizard.vendorLabel(SetupWizard.vendorForProvider(provider));
    }

    String getAgentName() { return agentName; }
    void setAgentName(String name) { this.agentName = name; }

    String getLocalAgentName() { return localAgentName; }
    void setLocalAgentName(String name) { this.localAgentName = name; }

    String getBaseUrl() { return baseUrl; }

    Path getWorkingDirectory() { return workingDirectory; }

    /** This session's id, for session-scoped configuration files. */
    String getSessionId() { return sessionId; }

    boolean isRagEnabled() { return ragEnabled; }
    void setRagEnabled(boolean enabled) { this.ragEnabled = enabled; }

    ChatConfig getChatConfig() { return chatConfig; }

    /**
     * Apply a temporary model failover rung to this session.
     *
     * <p>Deliberately does <em>not</em> persist: {@link #updateChatConfig} is
     * followed by {@code saveLoadedOrGlobal()} for an explicit {@code /model}
     * choice, which is the user's intent. A failover is the opposite — it must
     * leave the user's chosen primary in the session config untouched so the
     * next session or an explicit selection returns to it.</p>
     *
     * @return true when the rung is active in this session
     */
    synchronized boolean updateChatConfigForFailover(ChatConfig config) {
        if (config == null || modelSelectionPending.get()) return false;
        if (!localMode || this.chatConfig == null || !canHotSwitchLocalProvider(config)) return false;

        String previousProvider = this.chatConfig.getProvider();
        String previousModel = this.chatConfig.getModel();
        AgenticChatLoop.DirectSettingsChange change = agenticLoop.changeDirectSettings(
                () -> this.chatConfig.applyLlmSettingsFrom(config), true);
        sessionMetrics.setProvider(this.chatConfig.getProvider());
        sessionMetrics.setModel(this.chatConfig.getModel());
        sessionMetrics.setUsageSource(this.chatConfig.isClaudeCliNative() ? "claude-code" : "kompile");
        chatHistory.logSystem("Failover switched LLM from " + previousProvider + "/" + previousModel
                + " to " + this.chatConfig.getProvider() + "/" + this.chatConfig.getModel()
                + (change.keptProviderSession()
                        ? "; kept the provider session and its process"
                        : "; retained " + change.retainedMessages() + " conversation messages"));
        refreshModelDisplay();
        if (directClient != null) {
            directClient.syncClaudeIdleSettings(this.chatConfig.getModel(),
                    this.chatConfig.effectiveEffort(), this.chatConfig.isFastMode());
        }
        refreshJudgeBackends("failover");
        return true;
    }

    /**
     * Apply a standard direct-provider change without replacing this REPL,
     * session id, transcript, or the config object shared by local collaborators.
     *
     * @return true when the new configuration is active in this session
     */
    synchronized boolean updateChatConfig(ChatConfig config) {
        if (config == null || modelSelectionPending.get()) {
            return false;
        }
        if (!localMode) {
            this.chatConfig = config;
            return true;
        }
        if (this.chatConfig == null || !canHotSwitchLocalProvider(config)) {
            return false;
        }
        // A provider-ROUTE change rebuilds (and on provider-owned history
        // clears) the live session. Doing that while a turn is streaming
        // corrupts the in-flight request's history, so a same-provider model /
        // effort / fast-mode tweak still applies, but a route switch is refused
        // until the owner releases. Same-route changes take the keepSession
        // branch below and never touch the provider session.
        String requestedProvider = config.getProvider();
        String requestedMethod = config.getAuthenticationMethod();
        String requestedCredential = config.getCredentialName();
        String requestedBaseUrl = config.getBaseUrl();
        String activeProvider = this.chatConfig.getProvider();
        String activeMethod = this.chatConfig.getAuthenticationMethod();
        String activeCredential = this.chatConfig.getCredentialName();
        String activeBaseUrl = this.chatConfig.getBaseUrl();
        boolean routeSwitch = !java.util.Objects.equals(requestedProvider, activeProvider)
                || !java.util.Objects.equals(requestedMethod, activeMethod)
                || !java.util.Objects.equals(requestedCredential, activeCredential)
                || !java.util.Objects.equals(requestedBaseUrl, activeBaseUrl);
        if (routeSwitch && messageHandler != null && messageHandler.isTurnOwnerActive()) {
            ChatCompleter.printAbove(renderer.yellow(
                    "  Provider route change refused mid-turn — retry after the response finishes."));
            return false;
        }

        String previousProvider = this.chatConfig.getProvider();
        String previousModel = this.chatConfig.getModel();
        boolean localModelChanged = config.isKompileLocalServing()
                && (!java.util.Objects.equals(previousProvider, config.getProvider())
                || !java.util.Objects.equals(previousModel, config.getModel()));
        if (localModelChanged) {
            // Drop any stale serving subprocess binding/URL from the previous local model so the
            // newly selected local model binds to its own LocalServingRuntimePool / server.
            config.setLocalServingBinding(null);
            config.setBaseUrl(null);
        }
        // A model change on the same provider-owned route (Claude Code,
        // OpenCode) keeps that session and its process; a route change
        // rebuilds the wire history for the new route.
        AgenticChatLoop.DirectSettingsChange change = agenticLoop.changeDirectSettings(
                () -> this.chatConfig.applyLlmSettingsFrom(config));
        sessionMetrics.setProvider(this.chatConfig.getProvider());
        sessionMetrics.setModel(this.chatConfig.getModel());
        sessionMetrics.setUsageSource(this.chatConfig.isClaudeCliNative() ? "claude-code" : "kompile");
        chatHistory.logSystem("Switched LLM from " + previousProvider + "/" + previousModel
                + " to " + this.chatConfig.getProvider() + "/" + this.chatConfig.getModel()
                + (change.keptProviderSession()
                        ? "; kept the provider session and its process, with "
                                + change.retainedMessages() + " conversation messages"
                        : "; retained " + change.retainedMessages() + " conversation messages"));
        refreshModelDisplay();
        if (directClient != null) {
            // The session and its process kept running (checked above): make sure a
            // turn Claude Code starts by itself before the user's next message
            // already sees this switch, not just the next send().
            directClient.syncClaudeIdleSettings(this.chatConfig.getModel(),
                    this.chatConfig.effectiveEffort(), this.chatConfig.isFastMode());
        }
        if (routeSwitch) {
            refreshJudgeBackends("route-switch");
        }
        return true;
    }

    static boolean canHotSwitchLocalProvider(ChatConfig config) {
        return config != null
                && "standard".equalsIgnoreCase(config.getChatMode())
                && config.getProvider() != null
                && !config.isKompileServer();
    }

    ChatMemory getChatMemory() { return chatMemory; }

    AgentRegistry getAgentRegistry() { return agentRegistry; }

    List<McpSseClient.ToolInfo> getCachedTools() { return cachedTools; }
    void setCachedTools(List<McpSseClient.ToolInfo> tools) { this.cachedTools = tools; }

    boolean isLlmBusy() { return llmBusy; }
    void setLlmBusy(boolean busy) { this.llmBusy = busy; }
    void requestStatusRedraw() { statusBar.requestRedraw(); }

    DirectLlmClient getDirectClient() { return directClient; }

    /**
     * Processes other sessions run on this session's behalf, chiefly the jobs
     * Kompile's MCP server runs for this session's agent, read from
     * coordination state now.
     */
    List<SharedProcessMirror.SessionProcess> processesRunForSession() throws IOException {
        sharedProcessMirror.pollOnce();
        String failure = sharedProcessMirror.pollFailure();
        if (!failure.isEmpty()) {
            throw new IOException("could not read coordination state: " + failure);
        }
        return sharedProcessMirror.runningForSession();
    }

    /**
     * Handle the configured cancel key: cancel the active turn together with
     * whatever tool call blocks it — bash, an MCP tool, or a blocking
     * task/multi_task/quorum_task and the subagents it runs. To keep a blocking
     * subagent running, background it with Ctrl+B first; a backgrounded child is
     * no longer part of the turn and is stopped only from its activity row (Delete).
     */
    boolean requestCancelFromInput() {
        if (messageHandler != null) {
            // The handler owns the active-turn thread; do not gate this on
            // llmBusy because synchronous tools may run between model phases.
            return messageHandler.requestCancel();
        }
        if (llmBusy) {
            cancelSignal.set(true);
            return true;
        }
        return false;
    }

    String configureResources(String args) {
        if (!ai.kompile.cli.main.chat.tools.ResourceWizard.handles(args))
            return ai.kompile.cli.main.chat.tools.ResourcePolicy.command(getWorkingDirectory(), args);
        LineReader reader = activeReader;
        if (reader == null) return "Resource wizard needs an interactive chat reader.";
        try {
            return ai.kompile.cli.main.chat.tools.ResourceWizard.run(getWorkingDirectory(), args, (lines, question) -> {
                ChatCompleter.setTemporaryWindowActive(true);
                tui.updateTemporaryWindow("Resource configuration", lines);
                return reader.readLine(question);
            });
        } finally {
            ChatCompleter.setTemporaryWindowActive(false);
            tui.closeTemporaryWindow();
            refreshCurrentActivityView(tui, activityPanel);
        }
    }

    /**
     * {@code /install [agent] [--force]}: install an agent harness CLI with its vendor
     * installer. The picker for a bare {@code /install} uses the same modal as /resources;
     * installer output streams above the prompt.
     */
    String installHarness(String args) {
        LineReader reader = activeReader;
        BiFunction<List<String>, String, String> prompt = reader == null ? null
                : (lines, question) -> {
                    try {
                        ChatCompleter.setTemporaryWindowActive(true);
                        tui.updateTemporaryWindow("Install agent harness", lines);
                        return reader.readLine(question);
                    } finally {
                        ChatCompleter.setTemporaryWindowActive(false);
                        tui.closeTemporaryWindow();
                        refreshCurrentActivityView(tui, activityPanel);
                    }
                };
        return HarnessInstaller.run(args, ChatCompleter::printAbove, prompt);
    }

    /** Run resume-all with a modal using the existing chat reader. */
    int executeResumeAll(String args) {
        LineReader reader = activeReader;
        if (reader == null) return ResumeAllCommand.executeInline(args);
        try {
            return ResumeAllCommand.executeInline(args, (lines, question) -> {
                ChatCompleter.setTemporaryWindowActive(true);
                tui.updateTemporaryWindow("Resume recent sessions", lines);
                try {
                    return reader.readLine(question);
                } finally {
                    // Only the question is transient. Launch results and cancellation
                    // messages emitted after the answer belong in the main transcript.
                    ChatCompleter.setTemporaryWindowActive(false);
                    tui.closeTemporaryWindow();
                }
            });
        } finally {
            ChatCompleter.setTemporaryWindowActive(false);
            tui.closeTemporaryWindow();
            refreshCurrentActivityView(tui, activityPanel);
        }
    }

    /**
     * Open the provider/model switcher as a modal owned by the transcript region.
     * The outer chat prompt has already returned when this is called, so borrowing
     * the active reader is safe and keeps all selection input in the same terminal.
     */
    void openModelProviderPicker() {
        openModelProviderPicker(false);
    }

    /**
     * /model starts at the model page for the current vendor. /auth (and its /provider
     * alias) walks the whole authentication flow: vendor, authentication route, which
     * stored credential to use (or sign in / add another), a base URL where one is
     * needed, then the model. Nothing is committed until a model is chosen.
     */
    void openModelProviderPicker(boolean authenticationFlow) {
        if (!localMode || chatConfig == null) {
            ChatCompleter.printAbove("Provider/model switching is only available in local standard chat.");
            return;
        }
        LineReader reader = activeReader;
        if (reader == null) {
            ChatCompleter.printAbove("The model picker is unavailable until the interactive terminal is ready.");
            return;
        }

        List<String> providers = switchableProviders();
        if (providers.isEmpty()) {
            ChatCompleter.printAbove("No providers can be switched in this session. Use /setup to reconfigure.");
            return;
        }

        // A route key: OpenAI's API key and ChatGPT login are different routes of one provider.
        String selectedProvider = chatConfig.routeProvider();
        String selectedVendor = SetupWizard.vendorForProvider(selectedProvider);
        String selectedModel = chatConfig.getModel();
        ChatConfig discoveryConfig = chatConfig.copy();
        boolean chooseProvider = authenticationFlow;
        boolean changeCredentials = false;
        // Where "back" leads: the authentication pages return to the vendor page when
        // they follow it, and the vendor page to the model page it was opened from.
        boolean authBackToVendor = false;
        boolean vendorBackToModel = false;
        // Each page replaces the modal window at once, so a problem is shown at the
        // top of the next page rather than in a window that is never seen.
        List<String> notice = new ArrayList<>();
        boolean committed = false;
        // Menu answers (option numbers, model ids, credential prompts) are
        // transient picker input: swap in a throwaway history so they never
        // persist to the chat history file or surface in Up/Down recall at the
        // chat prompt afterwards.
        PickerHistoryState pickerHistory = beginPickerHistory(reader);
        try {
            modelPickerActive = true;
            ChatCompleter.setTemporaryWindowActive(true);
            while (true) {
                if (chooseProvider) {
                    tui.updateTemporaryWindow("Provider and model", withNotice(notice, pickerLines(
                            "Choose a provider", providers, selectedVendor, selectedVendor, selectedProvider, selectedModel,
                            discoveryConfig)));
                    String providerInput = reader.readLine(
                            "picker provider (number/name, blank uses default, back, Esc cancels): ");
                    if (providerInput == null || "cancel".equalsIgnoreCase(providerInput.trim())) {
                        return;
                    }
                    if ("back".equalsIgnoreCase(providerInput.trim())) {
                        if (!vendorBackToModel) return;
                        chooseProvider = false;
                        continue;
                    }
                    String providerChoice = parsePickerChoice(
                            providerInput.isBlank() ? selectedVendor : providerInput, providers);
                    if (providerChoice == null) {
                        if (!providerInput.isBlank()) notice.add("Invalid provider: " + providerInput.trim() + ".");
                        notice.add("Choose a numbered provider or its exact name.");
                        continue;
                    }
                    ChatConfig vendorConfig = providerChoice.equalsIgnoreCase(
                            SetupWizard.vendorForProvider(chatConfig.getProvider()))
                            && !providerChoice.equalsIgnoreCase(selectedVendor) ? chatConfig : discoveryConfig;
                    try {
                        discoveryConfig = SetupWizard.modelPickerConfigForVendor(vendorConfig, providerChoice);
                    } catch (IOException unavailable) {
                        notice.add("Could not prepare " + SetupWizard.vendorLabel(providerChoice) + ": "
                                + unavailable.getMessage());
                        continue;
                    }
                    selectedVendor = providerChoice;
                    selectedProvider = discoveryConfig.routeProvider();
                    selectedModel = discoveryConfig.getModel();
                    chooseProvider = false;
                    if (authenticationFlow) {
                        // The vendor page opened this pass, so the authentication pages follow it.
                        changeCredentials = true;
                        authBackToVendor = true;
                        vendorBackToModel = false;
                    }
                }
                SetupWizard.AuthenticationSelection authentication = new SetupWizard.AuthenticationSelection(
                        selectedProvider, SetupWizard.authMethodForProvider(selectedProvider, discoveryConfig),
                        null, discoveryConfig.getCredentialName());
                String selectedBaseUrl = discoveryConfig.getBaseUrl();
                if (changeCredentials) {
                    changeCredentials = false;
                    List<SetupWizard.AuthMethod> authMethods = SetupWizard.authMethodsForPicker(selectedVendor);
                    if (authMethods.isEmpty()) {
                        notice.add("No configured authentication route exists for "
                                + SetupWizard.vendorLabel(selectedVendor) + ".");
                        notice.add("Run /setup to configure this provider.");
                        chooseProvider = authBackToVendor;
                        continue;
                    }
                    SetupWizard.AuthMethod selectedAuth =
                            SetupWizard.authMethodForProvider(selectedProvider, discoveryConfig);
                    if (!authMethods.contains(selectedAuth)) selectedAuth = authMethods.get(0);
                    if (authMethods.size() > 1) {
                        List<String> authChoices = SetupWizard.authOptions(selectedVendor);
                        boolean leaveAuthentication = false;
                        while (true) {
                            tui.updateTemporaryWindow("Provider and model", withNotice(notice, pickerLines(
                                    "Choose authentication for " + SetupWizard.vendorLabel(selectedVendor),
                                    authChoices, SetupWizard.authMethodLabel(selectedVendor, selectedAuth),
                                    selectedVendor, selectedProvider, selectedModel, discoveryConfig)));
                            String authInput = reader.readLine(
                                    "picker auth (number/name, blank uses default, back, Esc cancels): ");
                            if (authInput == null || "cancel".equalsIgnoreCase(authInput.trim())) return;
                            if ("back".equalsIgnoreCase(authInput.trim())) {
                                leaveAuthentication = true;
                                break;
                            }
                            String authChoice = parsePickerChoice(authInput.isBlank()
                                    ? SetupWizard.authMethodLabel(selectedVendor, selectedAuth) : authInput, authChoices);
                            if (authChoice == null) {
                                notice.add("Invalid authentication method: " + authInput.trim() + ".");
                                notice.add("Choose a numbered method or its exact name.");
                                continue;
                            }
                            selectedAuth = authMethods.get(authChoices.indexOf(authChoice));
                            break;
                        }
                        if (leaveAuthentication) {
                            chooseProvider = authBackToVendor;
                            continue;
                        }
                    }
                    // Replace credential pages inside the modal so startup and resumed
                    // chats share bounded paging without disturbing the chat terminal.
                    tui.updateTemporaryWindow("Provider authentication", List.of(
                            SetupWizard.vendorLabel(selectedVendor) + " · "
                                    + SetupWizard.authMethodLabel(selectedVendor, selectedAuth)));
                    String authVendor = selectedVendor;
                    SetupWizard.AuthMethod oauthOrSelected = selectedAuth;
                    // A chat on Claude Code's or agy's own login keeps it as the credential page's default.
                    if ((SetupWizard.isClaudeCodeRoute(authVendor, oauthOrSelected) && discoveryConfig.isClaudeCliNative()
                            || SetupWizard.isAgyCliRoute(authVendor, oauthOrSelected) && discoveryConfig.isAgyCliNative())
                            && "native".equalsIgnoreCase(discoveryConfig.getAuthenticationMethod())) {
                        oauthOrSelected = SetupWizard.AuthMethod.NATIVE;
                    }
                    SetupWizard.AuthMethod authMethod = oauthOrSelected;
                    // A native CLI login is machine-wide, so it always takes the session page;
                    // the Claude Code route selects stored setup tokens like any other vendor.
                    boolean globalScope = "global".equals(chatConfig.getAuthenticationScope())
                            && (authMethod != SetupWizard.AuthMethod.NATIVE
                            || SetupWizard.isCliLoginRoute(authVendor, authMethod));
                    String sessionCredential = sessionCredentialFor(discoveryConfig, authVendor, authMethod);
                    try {
                        authentication = withNativeMouseDuringAuthentication(
                                reader.getTerminal(), () -> globalScope
                                        ? SetupWizard.authenticate(reader, authVendor, authMethod, tui::updateTemporaryWindow)
                                        : SetupWizard.authenticateSession(reader, authVendor, authMethod,
                                        tui::updateTemporaryWindow, sessionCredential));
                    } catch (IllegalArgumentException unavailable) {
                        notice.add("Authentication route unavailable: " + unavailable.getMessage());
                        if (authMethods.size() > 1) changeCredentials = true;
                        else chooseProvider = authBackToVendor;
                        continue;
                    }
                    if (authentication == null) {
                        notice.add("Authentication was not completed for "
                                + SetupWizard.vendorLabel(selectedVendor) + ".");
                        // Step back one page: the route choice, else whatever preceded the auth pages.
                        if (authMethods.size() > 1) changeCredentials = true;
                        else chooseProvider = authBackToVendor;
                        continue;
                    }
                    selectedProvider = authentication.provider();
                    selectedBaseUrl = SetupWizard.baseUrlForAuth(selectedProvider, selectedAuth);
                    if ("custom".equalsIgnoreCase(selectedProvider)) {
                        selectedBaseUrl = discoveryConfig.getBaseUrl();
                        if (selectedBaseUrl == null || selectedBaseUrl.isBlank()) {
                            selectedBaseUrl = SetupWizard.promptBaseUrl(reader, selectedProvider);
                        }
                        if (selectedBaseUrl == null || selectedBaseUrl.isBlank()) return;
                    }

                    boolean sameProvider = selectedProvider.equalsIgnoreCase(discoveryConfig.routeProvider());
                    String previousThinking = sameProvider ? discoveryConfig.getThinking() : null;
                    discoveryConfig = buildModelProviderCandidateFrom(
                            discoveryConfig, selectedProvider, sameProvider ? selectedModel : null, selectedBaseUrl);
                    discoveryConfig.setThinking(previousThinking);
                    // The route first: credential names are kept per route's credential provider.
                    discoveryConfig.setAuthenticationMethod(authentication.authMethod().configValue());
                    discoveryConfig.setCredentialName(authentication.credentialName());
                    if (authentication.apiKey() != null && !authentication.apiKey().isBlank()) {
                        discoveryConfig.setApiKey(authentication.apiKey());
                    }
                    selectedBaseUrl = discoveryConfig.getBaseUrl();
                    selectedModel = discoveryConfig.getModel();
                }
                if ("custom".equalsIgnoreCase(selectedProvider)
                        && (selectedBaseUrl == null || selectedBaseUrl.isBlank())) {
                    selectedBaseUrl = SetupWizard.promptBaseUrl(reader, selectedProvider);
                    if (selectedBaseUrl == null || selectedBaseUrl.isBlank()) return;
                    discoveryConfig.setBaseUrl(selectedBaseUrl);
                }
                ModelDiscovery.Result discovery = SetupWizard.modelDiscovery(
                        selectedProvider, authentication.apiKey(), discoveryConfig);
                // A transient failure must not collapse the picker to a manual
                // id prompt. Retry once for transport-grade statuses before
                // considering the last known good catalog.
                if (isTransientDiscoveryFailure(discovery)) {
                    discovery = SetupWizard.refreshModelDiscovery(
                            selectedProvider, authentication.apiKey(), discoveryConfig);
                }
                ModelCatalogSelection.CatalogList catalog =
                        ModelCatalogSelection.listForPicker(discovery, selectedProvider);
                List<String> models = catalog.models();
                String fallbackBanner = catalog.banner();
                boolean usedFallback = catalog.fromFallback();
                while (true) {
                    // Claude Code route: auth is `claude auth status`; the model
                    // list is Claude Code's own catalog. Not logged in →
                    // show the auth failure and optional routes. No catalog → the picker
                    // below shows Claude Code's reason and takes a typed id or
                    // alias, which the claude CLI resolves itself.
                    boolean claudeCliRoute = SetupWizard.isClaudeCodeRoute(
                            selectedProvider, authentication.authMethod());
                    boolean authenticationBlocked = ModelCatalogSelection.authenticationBlocked(discovery);
                    String defaultModel = models.isEmpty() ? null : models.get(0);
                    List<String> modelPickerLines = authenticationBlocked ? new ArrayList<>(List.of(
                            ModelCatalogSelection.authenticationNotice(discovery, selectedProvider),
                            "Commands: credentials to change authentication, provider to change vendor,",
                            "refresh to retry, or Esc to cancel.")) : pickerLines(
                            "Choose a model for " + providerLabel(selectedVendor),
                            models, defaultModel, selectedVendor, selectedProvider, selectedModel, discoveryConfig);
                    if (!authenticationBlocked && !fallbackBanner.isBlank()) {
                        modelPickerLines.add("");
                        modelPickerLines.add(renderer.yellow("  ⚠ " + fallbackBanner));
                    }
                    if (!authenticationBlocked && !discovery.message().isBlank()) {
                        modelPickerLines.add("");
                        modelPickerLines.add("Discovery: "
                                + discovery.status().name().toLowerCase().replace('_', ' '));
                        modelPickerLines.add(discovery.message());
                    }
                    if (!authenticationBlocked) {
                        modelPickerLines.add("Type credentials to change authentication, or provider to change vendor.");
                        modelPickerLines.add("Thinking/effort is selected next where supported; fast/ultracode settings are kept where supported.");
                    }
                    tui.updateTemporaryWindow("Provider and model", withNotice(notice, modelPickerLines));
                    String modelInput = reader.readLine(
                            authenticationBlocked
                                    ? "Authentication failed (credentials, provider, refresh, Esc cancels): "
                                    : "picker model (number/name, provider, credentials, refresh, blank uses default, Esc cancels): ");
                    if (modelInput == null || "cancel".equalsIgnoreCase(modelInput.trim())) {
                        return;
                    }
                    String command = modelInput.trim();
                    if ("back".equalsIgnoreCase(command)) {
                        // /auth came through the authentication pages, and a failed login
                        // is fixed there, so back returns to them when the vendor has any.
                        if ((authenticationFlow || authenticationBlocked) && hasAuthenticationPages(selectedVendor)) {
                            changeCredentials = true;
                            authBackToVendor = authenticationFlow;
                        } else {
                            chooseProvider = true;
                            vendorBackToModel = true;
                        }
                        break;
                    }
                    if ("provider".equalsIgnoreCase(command)) {
                        chooseProvider = true;
                        vendorBackToModel = true;
                        break;
                    }
                    if ("credentials".equalsIgnoreCase(command)) {
                        changeCredentials = true;
                        authBackToVendor = false;
                        break;
                    }
                    if ("refresh".equalsIgnoreCase(command)) {
                        discovery = SetupWizard.refreshModelDiscovery(
                                selectedProvider, authentication.apiKey(), discoveryConfig);
                        ModelCatalogSelection.CatalogList refreshed =
                                ModelCatalogSelection.listForPicker(discovery, selectedProvider);
                        models = refreshed.models();
                        fallbackBanner = refreshed.banner();
                        usedFallback = refreshed.fromFallback();
                        continue;
                    }
                    if (authenticationBlocked) continue;
                    String modelChoice = ModelCatalogSelection.resolvePickerInput(modelInput, models);
                    if (modelChoice == null || modelChoice.isBlank()) {
                        if (claudeCliRoute && !modelInput.isBlank()) {
                            // The claude CLI resolves aliases (sonnet, opus, …) and
                            // full ids itself — accept the raw entry verbatim.
                            selectedModel = modelInput.trim();
                        } else {
                            notice.add("Invalid model selection for " + providerLabel(selectedVendor) + ".");
                            notice.add("Numbers must match a listed choice. Enter a model id, refresh, or go back.");
                            continue;
                        }
                    } else {
                        selectedModel = modelChoice;
                    }

                    ChatConfig candidate = buildModelProviderCandidateFrom(
                            discoveryConfig, selectedProvider, selectedModel, selectedBaseUrl);
                    candidate.setThinking(SetupWizard.compatibleThinking(
                            selectedProvider, selectedModel, discoveryConfig.getThinking(), discovery));
                    if (candidate.isUltracode() && SetupWizard.ultracodeOptions(
                            selectedProvider, selectedModel, discovery).isEmpty()) {
                        candidate.setUltracode(false);
                    }
                    if (!canHotSwitchLocalProvider(candidate)) {
                        notice.add(providerLabel(selectedVendor)
                                + " owns a separate runtime and cannot be replaced in-place.");
                        notice.add("Use /setup and restart the session for this provider.");
                        continue;
                    }
                    if (!candidate.isValid()) {
                        notice.add("Credentials are not configured for " + providerLabel(selectedVendor) + ".");
                        notice.add("Type credentials to configure authentication, or provider to change vendor.");
                        continue;
                    }
                    List<SetupWizard.ThinkingOption> thinkingOptions = SetupWizard.thinkingOptions(
                            selectedProvider, selectedModel, authentication.apiKey(), discoveryConfig, discovery);
                    boolean backToModels = false;
                    if (thinkingOptions.size() > 1) {
                        List<String> thinkingNotice = new ArrayList<>();
                        while (true) {
                            List<String> thinkingLines = new ArrayList<>();
                            thinkingLines.add("Choose thinking/effort for " + selectedModel);
                            thinkingLines.add("Current: " + (candidate.getThinking() == null
                                    ? "provider/model default" : candidate.getThinking()));
                            for (int i = 0; i < thinkingOptions.size(); i++) {
                                thinkingLines.add("  " + (i + 1) + ". " + thinkingOptions.get(i).label());
                            }
                            tui.updateTemporaryWindow("Thinking / effort", withNotice(thinkingNotice, thinkingLines));
                            String thinkingInput = reader.readLine(
                                    "picker thinking (number/name, blank keeps current, back, Esc cancels): ");
                            if (thinkingInput == null || "cancel".equalsIgnoreCase(thinkingInput.trim())) return;
                            String value = thinkingInput.trim();
                            if ("back".equalsIgnoreCase(value)) {
                                backToModels = true;
                                break;
                            }
                            if (value.isEmpty()) break;
                            List<String> values = thinkingOptions.stream()
                                    .map(option -> option.value().isBlank() ? "default" : option.value()).toList();
                            String choice = parsePickerChoice(value, values);
                            if (choice == null) {
                                thinkingNotice.add("Invalid thinking/effort selection. Choose a listed number or name.");
                                continue;
                            }
                            candidate.setThinking("default".equals(choice) ? null : choice);
                            break;
                        }
                    }
                    if (backToModels) continue;
                    if (commitModelProviderSelection(candidate)) {
                        committed = true;
                        if (usedFallback) {
                            ChatCompleter.printAbove(renderer.yellow(
                                    "  Selected from the last known good catalog — the live "
                                            + "list could not be verified. Run /model → refresh later."));
                        }
                    }
                    return;
                }
            }
        } catch (UserInterruptException | EndOfFileException ignored) {
            // Escape/EOF closes only the temporary picker. The active turn's cancel
            // widget has already requested interruption when Escape was pressed.
        } finally {
            endPickerHistory(reader, pickerHistory);
            modelPickerActive = false;
            ChatCompleter.setTemporaryWindowActive(false);
            tui.closeTemporaryWindow();
            refreshCurrentActivityView(tui, activityPanel);
            if (committed) {
                refreshModelDisplay();
                ChatCompleter.showNotice(renderer.green("  Active model: ")
                        + renderer.cyan(activeModelDisplayName())
                        + renderer.dim(" (applies to the next message)"));
            }
        }
    }

    /**
     * Swap the reader's history for a throwaway in-memory one for the duration of
     * a modal picker. The chat reader shares one persisted history file with the
     * normal prompt, so menu answers typed inside the picker ("1", model ids,
     * credential answers) would otherwise be written into that file and then
     * surface at the chat prompt via Up/Down recall.
     *
     * @return the reader's previous history, to be restored by {@link #endPickerHistory}
     */
    /**
     * Detached state captured when a modal picker borrows the shared reader.
     * Package-visible so the key-binding test can exercise the swap directly.
     */
    record PickerHistoryState(History history, Object historyFile) {}

    static PickerHistoryState beginPickerHistory(LineReader reader) {
        if (!(reader instanceof LineReaderImpl impl)) return null;
        PickerHistoryState previous =
                new PickerHistoryState(impl.getHistory(), reader.getVariable(LineReader.HISTORY_FILE));
        try {
            DefaultHistory throwaway = new DefaultHistory();
            impl.setHistory(throwaway);
            // Detach persistence as well: DefaultHistory.save()/load() no-op
            // without a history-file variable, so the throwaway (with
            // HISTORY_INCREMENTAL set) can never write the shared file even if
            // something re-enters add() while the picker prompt is live.
            reader.setVariable(LineReader.HISTORY_FILE, null);
            throwaway.attach(reader);
        } catch (RuntimeException ignored) {
            restorePickerHistory(reader, previous);
            return null;
        }
        return previous;
    }

    /** Restore the chat history after a modal picker closes (null-tolerant). */
    static void endPickerHistory(LineReader reader, PickerHistoryState previous) {
        if (previous == null) return;
        restorePickerHistory(reader, previous);
    }

    private static void restorePickerHistory(LineReader reader, PickerHistoryState previous) {
        if (!(reader instanceof LineReaderImpl impl)) return;
        try {
            impl.setHistory(previous.history());
            reader.setVariable(LineReader.HISTORY_FILE, previous.historyFile());
            // attach() short-circuits when already bound to this reader, so this
            // restores the recall cursor without re-reading the history file.
            previous.history().attach(reader);
        } catch (RuntimeException ignored) {
            // Restoring history must never mask the picker's own outcome.
        }
    }

    /** Apply the explicit `/model <name>` form through the same atomic path. */
    void applyModelSelection(String model) {
        if (model == null || model.isBlank() || chatConfig == null) return;
        String selected = model.trim();
        ModelDiscovery.Result discovery = SetupWizard.modelDiscovery(
                chatConfig.getProvider(), null, chatConfig);
        if (ModelCatalogSelection.authenticationBlocked(discovery)) {
            ChatCompleter.printAbove(renderer.yellow(
                    ModelCatalogSelection.authenticationNotice(discovery, chatConfig.getProvider()))
                    + " Use /model to choose credentials or /setup to reconfigure.");
            return;
        }
        ModelCatalogSelection.SelectionDecision decision =
                ModelCatalogSelection.decisionFor(
                        discovery, chatConfig.getProvider(), selected);
        if (decision == ModelCatalogSelection.SelectionDecision.UNKNOWN) {
            ChatCompleter.printAbove(renderer.yellow(
                    "  Model is not in the provider's live model list or the last known good catalog: ")
                    + renderer.cyan(selected)
                    + renderer.dim(" Use /model to browse, or retry when the provider is reachable."));
            return;
        }
        ChatConfig candidate = buildModelProviderCandidate(chatConfig.routeProvider(), selected);
        candidate.setThinking(SetupWizard.compatibleThinking(
                chatConfig.routeProvider(), selected, chatConfig.getThinking(), discovery));
        if (candidate.isUltracode() && SetupWizard.ultracodeOptions(
                chatConfig.getProvider(), selected, discovery).isEmpty()) {
            candidate.setUltracode(false);
        }
        if (!candidate.isValid()) {
            ChatCompleter.printAbove(renderer.yellow("  Cannot use model ") + renderer.cyan(model.trim())
                    + renderer.dim(" because the current provider is not configured."));
            return;
        }
        commitModelProviderSelection(candidate);
        String note = ModelCatalogSelection.noteFor(decision, selected, chatConfig.getProvider());
        if (!note.isBlank()) {
            ChatCompleter.printAbove(renderer.yellow("  " + note));
        }
    }

    /** Transport-grade discovery statuses worth one automatic retry. */
    private static boolean isTransientDiscoveryFailure(ModelDiscovery.Result discovery) {
        return ModelCatalogSelection.transientFailure(discovery);
    }

    void handleAuthenticationCommand(String arguments) {
        if (!localMode || chatConfig == null) {
            ChatCompleter.printAbove("Session authentication requires standard direct chat.");
            return;
        }
        if (arguments == null || arguments.isBlank()) {
            openModelProviderPicker(true);
            return;
        }
        String[] args = arguments.trim().split("\\s+");
        try {
            var store = ai.kompile.cli.main.auth.CredentialStore.create();
            if ("list".equals(args[0])) {
                boolean claudeCode = chatConfig.isClaudeCliNative();
                boolean agy = chatConfig.isAgyCliNative();
                boolean ownLogin = (claudeCode || agy) && "native".equalsIgnoreCase(chatConfig.getAuthenticationMethod());
                ChatCompleter.printAbove("Authentication: " + chatConfig.getAuthenticationScope()
                        + " / " + chatConfig.getProvider() + (claudeCode ? " (Claude Code)" : agy ? " (agy)" : "") + " / "
                        + (ownLogin ? (claudeCode ? ChatConfig.CLAUDE_CODE_OWN_LOGIN : ChatConfig.AGY_OWN_LOGIN)
                        : chatConfig.getCredentialName() == null ? "vendor global default" : chatConfig.getCredentialName()));
                if (agy) ChatCompleter.printAbove("  agy runs on: " + chatConfig.describeLogin());
                if (claudeCode) {
                    String login;
                    try {
                        login = LiveModelDiscovery.claudeCodeLogin(chatConfig.resolveClaudeCodeToken()).describe();
                    } catch (ChatConfig.AuthenticationException unusable) {
                        login = unusable.getMessage();
                    }
                    ChatCompleter.printAbove("  " + login);
                }
                for (var info : store.list(chatConfig.credentialProvider()))
                    ChatCompleter.printAbove("  " + info.credentialName() + " (" + info.type() + ")"
                            + (info.active() ? " [global default]" : ""));
                ChatCompleter.printAbove("/auth session [name] — pin this session; /auth global — follow vendor default\n"
                        + "/auth global <provider> <name> — select credential for all global-mode sessions of that provider\n"
                        + "/auth default session|global — default mode for new sessions; /auth list — show credentials\n"
                        + "/auth — choose vendor, authentication route, credential (or add one), then model");
                return;
            }
            if (args.length == 2 && "default".equals(args[0])) {
                ChatConfig defaults = ChatConfig.loadGlobal();
                if (defaults == null) defaults = new ChatConfig();
                defaults.setAuthenticationScope(args[1]);
                defaults.saveGlobal();
                ChatCompleter.printAbove("New-session global authentication default: " + args[1] + ".");
                return;
            }
            if (args.length == 3 && "global".equals(args[0])) {
                String unusable = ChatConfig.unusableCredentialReason(args[1], args[2]);
                if (unusable != null) throw new IllegalArgumentException(unusable);
                if (!store.switchCredential(args[1], args[2])) throw new IllegalArgumentException("Unknown credential");
                ChatCompleter.printAbove("Global credential selected for " + args[1]
                        + "; global-mode sessions use it on their next request. Session pins are unchanged.");
                return;
            }
            ChatConfig candidate = chatConfig.copy();
            if ("session".equals(args[0]) && args.length <= 2) {
                candidate.setAuthenticationScope("session");
                // Pinning a stored credential moves Claude Code or agy off the CLI's own login.
                if (args.length == 2 && (candidate.isClaudeCliNative() || candidate.isAgyCliNative())) {
                    candidate.setAuthenticationMethod("oauth");
                }
                if (args.length == 2) candidate.setCredentialName(args[1]);
                else candidate.pinActiveCredential();
            } else if ("global".equals(args[0]) && args.length == 1) {
                candidate.setAuthenticationScope("global");
                candidate.setApiKey(null);
            } else throw new IllegalArgumentException("Use /auth for authentication commands");
            // Anthropic, Gemini (agy/Code Assist), and OpenAI's ChatGPT login keep their route:
            // dropping the method would leave multi-route vendors implicit.
            if (!ChatConfig.isClaudeCliNativeProvider(candidate.getProvider())
                    && !ChatConfig.isAgyCliNativeProvider(candidate.getProvider())
                    && !candidate.isOpenAiCodexFormat()) {
                candidate.setAuthenticationMethod(null);
            }
            // Fail closed before changing the active session.
            if (candidate.isClaudeCliNative()) candidate.resolveClaudeCodeToken();
            else if (candidate.isAgyCliNative()) candidate.resolveAgyLogin();
            else candidate.resolveRequestAuth();
            if (updateChatConfig(candidate)) {
                chatConfig.saveLoadedOrGlobal();
                ChatCompleter.printAbove("Authentication scope: " + chatConfig.getAuthenticationScope());
            }
        } catch (IOException | RuntimeException e) {
            ChatCompleter.printAbove("Authentication selection failed: " + e.getMessage());
        }
    }

    boolean commitModelProviderSelection(ChatConfig candidate) {
        if (!modelSelectionPending.compareAndSet(false, true)) {
            ChatCompleter.printAbove(renderer.yellow("  A model selection is awaiting Claude Code's acknowledgement."));
            return false;
        }
        // Snapshot under the monitor, then RELEASE it before the provider
        // round-trip: the callbacks below arrive on a provider worker while the
        // reader thread may be inside a picker that itself needs this monitor
        // (updateChatConfig / handleAuthenticationCommand). Holding the monitor
        // across the wait wedged every mid-response reconfiguration command.
        DirectLlmClient directClientSnapshot;
        synchronized (this) {
            directClientSnapshot = directClient;
        }
        if (directClientSnapshot != null && directClientSnapshot.selectClaudeModel(candidate,
                uiSession.capture((Runnable) () -> {
                    synchronized (ChatRepl.this) {
                        modelSelectionPending.set(false);
                        if (!uiSession.isClosed()) commitConfirmedModelProviderSelection(candidate);
                    }
                }), uiSession.captureConsumer(problem -> {
                    synchronized (ChatRepl.this) {
                        modelSelectionPending.set(false);
                        ChatCompleter.printAbove(renderer.yellow("  Model switch was not applied: " + problem)
                                + renderer.dim(" — still using " + activeModelDisplayName()));
                    }
                }))) {
            ChatCompleter.printAbove(renderer.dim("  Waiting for Claude Code to confirm model "
                    + candidate.getModel() + "; the active model is unchanged."));
            return true;
        }
        modelSelectionPending.set(false);
        return commitConfirmedModelProviderSelection(candidate);
    }

    private boolean commitConfirmedModelProviderSelection(ChatConfig candidate) {
        String previous = activeModelDisplayName();
        if (!updateChatConfig(candidate)) {
            ChatCompleter.printAbove(renderer.yellow("  Provider/model switch was not applied.")
                    + renderer.dim(" Use /setup for a runtime-owned provider."));
            return false;
        }
        try {
            chatConfig.saveLoadedOrGlobal();
        } catch (Exception e) {
            ChatCompleter.printAbove("Provider/model changed in memory, but session settings could not be saved: " + e.getMessage());
        }
        refreshModelDisplay();
        chatHistory.logSystem("Selected provider/model: " + activeModelDisplayName());
        if (!previous.equals(activeModelDisplayName())) {
            ChatCompleter.showNotice(renderer.green("  Selected provider/model: ")
                    + renderer.cyan(activeModelDisplayName())
                    + renderer.dim(" — current response continues; next message uses it."));
        }
        return true;
    }

    private ChatConfig buildModelProviderCandidate(String provider, String model) {
        return buildModelProviderCandidate(provider, model, null);
    }

    private ChatConfig buildModelProviderCandidate(
            String provider, String model, String baseUrlOverride) {
        return buildModelProviderCandidateFrom(
                chatConfig, provider, model, baseUrlOverride);
    }

    static ChatConfig buildModelProviderCandidateFrom(
            ChatConfig activeConfig, String provider, String model,
            String baseUrlOverride) {
        ChatConfig candidate = new ChatConfig();
        candidate.applyLlmSettingsFrom(activeConfig);
        // Preserve an explicit API key for a model-only change. Do not resolve
        // getApiKey() here: flattening managed OAuth would lose provider headers.
        // Provider switches below still discard any inherited in-memory secret.
        if ("oauth".equalsIgnoreCase(activeConfig.getAuthenticationMethod())) {
            candidate.setApiKey(null);
        }
        // {@code provider} is a route key: OpenAI's API key and ChatGPT login are different routes.
        boolean sameRoute = provider != null && provider.equalsIgnoreCase(activeConfig.routeProvider());
        candidate.setProvider(provider);
        candidate.setModel(model);
        candidate.setFastMode(sameRoute && activeConfig.isFastMode() && candidate.supportsFastMode());
        // Model eligibility needs live discovery; callers recheck it for the selected model.
        candidate.setUltracode(sameRoute && activeConfig.useUltracode());
        // Thinking is resolved for the selected model below; never carry an
        // incompatible value through the candidate-building step.
        candidate.setThinking(null);
        // Never carry a credential across providers. Same-provider candidates
        // resolve the active managed credential lazily after model selection.
        if (sameRoute) {
            candidate.setBaseUrl(baseUrlOverride == null
                    ? activeConfig.getBaseUrl() : baseUrlOverride);
        } else {
            candidate.setApiKey(null);
            candidate.setBaseUrl(baseUrlOverride);
            candidate.setAuthenticationMethod(ChatConfig.authenticationMethodAfterProviderSwitch(provider));
        }
        return candidate;
    }

    private List<String> switchableProviders() {
        LinkedHashSet<String> providers = new LinkedHashSet<>(SetupWizard.providerPickerOrder());
        String currentVendor = SetupWizard.vendorForProvider(chatConfig.getProvider());
        if (ai.kompile.cli.main.extensions.InstalledCliExtensions.isLocalRuntimePresent()
                || "kompile-local".equalsIgnoreCase(currentVendor)) {
            providers.add("kompile-local");
        }
        boolean hasTlsPeers = false;
        try {
            hasTlsPeers = !ai.kompile.cli.main.sync.PeerSearchClient.listTlsPeers(
                    ai.kompile.cli.common.KompileHome.homeDirectory().toPath()).isEmpty();
        } catch (Exception ignored) { }
        if (hasTlsPeers || "kompile-peer".equalsIgnoreCase(currentVendor)) {
            providers.add("kompile-peer");
        }
        if (currentVendor != null && !currentVendor.isBlank()
                && !"kompile".equalsIgnoreCase(currentVendor)) {
            providers.add(currentVendor);
        }
        return List.copyOf(providers);
    }

    private static String parsePickerChoice(String input, List<String> choices) {
        String value = input == null ? "" : input.trim();
        if (value.isEmpty()) return null;
        try {
            int index = Integer.parseInt(value);
            if (index >= 1 && index <= choices.size()) return choices.get(index - 1);
        } catch (NumberFormatException ignored) {
            // Match names case-insensitively below.
        }
        for (String choice : choices) {
            if (choice.equalsIgnoreCase(value)) return choice;
        }
        return null;
    }

    /** Prefix a picker page with the pending notice lines, then clear them. */
    private List<String> withNotice(List<String> notice, List<String> page) {
        if (notice.isEmpty()) return page;
        List<String> lines = new ArrayList<>();
        for (String line : notice) lines.add(renderer.yellow(line));
        lines.add("");
        lines.addAll(page);
        notice.clear();
        return lines;
    }

    /** The credential this session pins for the route's credential provider, or null. */
    static String sessionCredentialFor(ChatConfig config, String vendor, SetupWizard.AuthMethod method) {
        ChatConfig probe = config.copy();
        try {
            probe.setProvider(SetupWizard.resolveProviderForAuth(vendor, method));
        } catch (IllegalArgumentException unsupported) {
            return null;
        }
        probe.setAuthenticationMethod(method.configValue());
        return probe.getCredentialName();
    }

    /** Whether the vendor has a route or credential page that "back" can return to. */
    static boolean hasAuthenticationPages(String vendor) {
        List<SetupWizard.AuthMethod> methods = SetupWizard.authMethodsForPicker(vendor);
        if (methods.size() > 1) return true;
        return methods.size() == 1 && methods.get(0) != SetupWizard.AuthMethod.NONE
                && !SetupWizard.isClaudeCodeRoute(vendor, methods.get(0));
    }

    private List<String> pickerLines(String heading, List<String> choices,
                                     String defaultChoice, String vendor,
                                     String provider, String model, ChatConfig selection) {
        List<String> lines = new ArrayList<>();
        lines.add("Active: " + activeModelDisplayName());
        lines.add(heading + ":");
        for (int i = 0; i < choices.size(); i++) {
            String display = "Choose a provider".equals(heading)
                    ? SetupWizard.vendorLabel(choices.get(i)) : choices.get(i);
            String marker = choices.get(i).equalsIgnoreCase(defaultChoice) ? " *" : "  ";
            lines.add(String.format("%2d%s %s", i + 1, marker, display));
        }
        if (choices.isEmpty()) lines.add("  (type a value at the prompt)");
        lines.add("");
        String auth = SetupWizard.authMethodLabel(vendor,
                SetupWizard.authMethodForProvider(provider, selection));
        String credential = selection == null ? null : selection.getCredentialName();
        lines.add("Provider: " + SetupWizard.vendorLabel(vendor)
                + " (" + ChatConfig.canonicalProvider(provider) + ")   Auth: " + auth + (credential == null ? "" : " · " + credential)
                + "   Model: " + model);
        String commands = heading.startsWith("Choose a model")
                ? "number/name, model id, provider, credentials, refresh, or Esc to cancel"
                : "number/name, back, or Esc to cancel";
        lines.add("Commands: " + commands);
        return lines;
    }

    private String providerLabel(String provider) {
        return SetupWizard.vendorLabel(SetupWizard.vendorForProvider(provider));
    }

    private String activeModelDisplayName() {
        if (chatConfig == null) return "local";
        String provider = localProviderDisplayName();
        String model = chatConfig.getModel();
        return model == null || model.isBlank() ? provider : provider + " / " + model;
    }

    private String activeModelTopPaneLabel() {
        return modelTopPaneLabel(activeModelDisplayName(), chatConfig == null ? null : chatConfig.effectiveEffort(),
                chatConfig != null && chatConfig.supportsFastMode(), chatConfig != null && chatConfig.isFastMode());
    }

    static String modelTopPaneLabel(String modelDisplayName, String thinking,
                                   boolean supportsFastMode, boolean fastMode) {
        return modelTopPaneLabel(modelDisplayName, thinking)
                + (supportsFastMode ? " / fast: " + (fastMode ? "on (requested)" : "off") : "");
    }

    static String modelTopPaneLabel(String modelDisplayName, String thinking) {
        String effort = thinking == null || thinking.isBlank() ? "default" : thinking.trim();
        return modelDisplayName + " / effort: " + effort;
    }

    void refreshModelDisplay() {
        tui.setAgentName(activeModelTopPaneLabel());
        renderer.setReadyTerminalTitle(readyTerminalTitle(
                "kompile chat (local) — " + activeModelDisplayName()));
        statusBar.requestRedraw();
    }

    boolean isAutoDequeueEnabled() {
        return queueManager == null ? autoDequeueEnabled : queueManager.isAutoDequeueEnabled();
    }

    /** Active terminal stream used by commands that emit OSC clipboard sequences. */
    Terminal getActiveTerminal() {
        return activeTerminal;
    }

    /** Called by SessionLifecycleManager's showMainMenu() to run the setup wizard. */
    void runSetupFromMenu() {
        ChatConfig newConfig = SetupWizard.run(ChatConfig.Scope.GLOBAL, workingDirectory);
        if (newConfig == null) {
            System.out.println("Setup cancelled.");
            return;
        }
        if (updateChatConfig(newConfig)) {
            System.out.println(renderer.green(
                    "Provider updated in this session. Existing transcript and conversation context were retained."));
        } else {
            System.out.println(renderer.dim(
                    "Configuration saved for the next session; this runtime change cannot be applied in-place."));
        }
    }

    /**
     * Surfaces cached week-over-week provider usage/quota regression alarms at startup and triggers
     * a non-blocking refresh when the cache is stale (matching {@link UpdateCheckNotifier}).
     */
    private void showStartupUsageAlarms() {
        String activeProvider = chatConfig == null ? "" : chatConfig.getProvider();
        Set<String> announced = ConcurrentHashMap.newKeySet();
        Consumer<Snapshot> emit = snapshot -> {
            if (snapshot == null || !snapshot.hasAlarms()) return;
            List<Alarm> active = new ArrayList<>();
            int otherProviders = 0;
            for (Alarm alarm : snapshot.alarms()) {
                if (UsageRegressionDetector.matchesProvider(alarm, activeProvider)) {
                    if (announced.add(alarm.id())) active.add(alarm);
                } else if (alarm.severity() == Severity.CRITICAL || alarm.severity() == Severity.WARNING) {
                    otherProviders++;
                }
            }
            for (Alarm alarm : active) {
                String line = "  Warning: " + alarm.summary() + " — run /usage alarms or /cost quota";
                String styled = alarm.severity() == Severity.CRITICAL ? renderer.red(line) : renderer.yellow(line);
                if (tui != null && tui.isTerminalAttached()) {
                    ChatCompleter.showNotice(styled);
                } else {
                    System.out.println(styled);
                }
            }
            if (otherProviders > 0 && announced.add("other-providers-summary")) {
                String line = "  Usage alarms: " + otherProviders + " warning" + (otherProviders == 1 ? "" : "s")
                        + " on other provider(s) — run /usage alarms";
                String styled = renderer.yellow(line);
                if (tui != null && tui.isTerminalAttached()) {
                    ChatCompleter.showNotice(styled);
                } else {
                    System.out.println(styled);
                }
            }
        };
        UsageRegressionCache.readCached().ifPresent(emit);
        UsageRegressionCache.refreshAsyncIfStale(sessionContext.wrapConsumer(emit));
    }

}
