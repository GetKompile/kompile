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

import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.utils.AnsiConstants;
import ai.kompile.utils.FormatUtils;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.McpUrlResolver;
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ClaudeProcessEnvironment;
import ai.kompile.cli.main.chat.config.SystemPromptManager;
import ai.kompile.cli.main.chat.mcp.McpDiagnostics;
import ai.kompile.cli.main.chat.mcp.McpToolInjection;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.ChatActivityPhase;
import ai.kompile.cli.main.chat.render.SubagentTranscript;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.render.ThinkingStreamRenderer;
import ai.kompile.cli.main.chat.skill.CustomSkillLoader;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.skill.SkillsInjection;
import ai.kompile.cli.main.chat.ToolCallIndex;
import ai.kompile.cli.main.chat.terminal.InterruptEscalation;
import ai.kompile.cli.main.chat.terminal.ScriptPtyProvider;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.core.agent.AgentProvider;
import ai.kompile.core.agent.CliAgentRegistry;
import ai.kompile.cli.common.agent.acp.AgyAccountPolicy;
import ai.kompile.cli.common.agent.acp.AgyAcpSession;
import ai.kompile.cli.common.agent.acp.AgyAppDataDirSupport;
import ai.kompile.cli.common.agent.acp.AgyKompileServer;
import ai.kompile.cli.common.chat.sources.adapters.AgyAdapter;
import ai.kompile.cli.common.agent.acp.AgyNativeToolGuard;
import ai.kompile.cli.main.auth.AgyNativeLogin;
import ai.kompile.cli.common.metrics.ModelUsageScope;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Runs external CLI agents (Claude Code, Codex, Gemini, OpenCode, Qwen, etc.)
 * as per-message subprocesses. Extracted from EmulatedPassthroughCommand so that
 * any TUI (ChatRepl, Lanterna, etc.) can drive agent subprocesses.
 * <p>
 * Each call to {@link #runMessage} launches the agent in non-interactive mode,
 * captures output, parses structured events, and renders through the shared
 * {@link TerminalRenderer} and {@link AsciiRenderer}.
 */
public class SubprocessAgentRunner {

    public interface RealtimeMonitor {
        default MonitorDecision onTextChunk(String chunk, String fullText) {
            return MonitorDecision.continueRun();
        }

        default MonitorDecision onToolUse(String toolName, String input) {
            return MonitorDecision.continueRun();
        }
    }

    public record MonitorDecision(boolean interrupt, String reason, String correctionPrompt) {
        public static MonitorDecision continueRun() {
            return new MonitorDecision(false, "", "");
        }

        public static MonitorDecision interrupt(String reason, String correctionPrompt) {
            return new MonitorDecision(true, reason, correctionPrompt);
        }
    }

    private static final java.util.regex.Pattern TUI_CSI = java.util.regex.Pattern.compile("\033\\[[0-9;?><\\s]*[a-zA-Z~@]");
    private static final java.util.regex.Pattern TUI_OSC = java.util.regex.Pattern.compile("\033\\][^\007\033]*(?:\007|\033\\\\)");
    private static final java.util.regex.Pattern TUI_DCS = java.util.regex.Pattern.compile("\033P[^\033]*\033\\\\");
    private static final java.util.regex.Pattern TUI_CHARSET = java.util.regex.Pattern.compile("\033[()][0-9A-B]");
    private static final java.util.regex.Pattern TUI_MODE = java.util.regex.Pattern.compile("\033[>=<]");
    private static final java.util.regex.Pattern TUI_ST = java.util.regex.Pattern.compile("\033\\\\");
    private static final java.util.regex.Pattern TUI_ESC_ANY = java.util.regex.Pattern.compile("\033.");
    private static final java.util.regex.Pattern TUI_CONTROL_CHARS = java.util.regex.Pattern.compile("[\\x00-\\x1F\\x7F]+");
    private static final java.util.regex.Pattern TUI_DECORATIVE_UNICODE = java.util.regex.Pattern.compile(
            "[\\u2500-\\u259F\\u2800-\\u28FF\u00b7\u2022\u25c6\u25c7\u25cb\u25cf\u25a1\u25a0\u25b8\u25b9\u25ba\u25bb\u25aa\u25ab\u2299\u2297\u2295]");
    private static final java.util.regex.Pattern TUI_MULTI_SPACE = java.util.regex.Pattern.compile("\\s{2,}");

    private String agent;
    private final String workingDir;
    private volatile boolean skipPermissions;
    private final boolean injectTools;
    private final String kompileUrl;
    private final int mcpPort;
    private final SystemPromptManager systemPromptManager;
    private volatile ReminderManager reminderManager;

    /** Optional reminder decoration applied to outbound user prompts. */
    public void setReminderManager(ReminderManager reminderManager) {
        this.reminderManager = reminderManager;
    }

    /** E1: attach the run's budget; usage events feed it and a tripped budget stops the child. */
    public void setBudget(SubagentBudget budget) {
        this.budget = budget;
    }

    private volatile SubagentUsageJournal usageJournal;

    /**
     * A subagent run's project token journal: every settled usage report is also journaled
     * there for the token dashboards. Main-chat passthrough leaves it unset (its session
     * metrics journal the same usage already).
     */
    public void setUsageJournal(SubagentUsageJournal usageJournal) {
        this.usageJournal = usageJournal;
    }

    /** Model-turn time this runner has charged so far (0 without a budget). */
    public long activeMillis() {
        SubagentBudget b = budget;
        return b == null ? 0 : b.activeMillis();
    }

    private void journalUsage(long input, long output, long read, long creation) {
        SubagentUsageJournal journal = usageJournal;
        if (journal != null) journal.record(input, output, read, creation);
    }

    /** The budget termination marker when the run was stopped at its budget, else null. */
    public String getBudgetNotice() {
        return budgetNotice;
    }

    /** The no-output stall termination marker when the run was stopped as hung, else null. */
    public String getStallNotice() {
        return stallNotice;
    }

    /**
     * True once the harness stopped this run (a token/runtime/session limit, or a no-output
     * stall). A stopped run must not be restarted by follow-up turns: its limits are spent,
     * and the termination marker already tells the orchestrator how to continue.
     */
    public boolean wasHarnessStopped() {
        return budgetInterrupted || stallInterrupted;
    }

    /**
     * {@link #getBudgetNotice()} with the actual report-posted state known to the caller;
     * the marker names the limit that tripped (TIME_LIMIT for active runtime).
     */
    public String getBudgetNotice(boolean reportPosted) {
        SubagentBudget b = budget;
        return budgetInterrupted && b != null ? b.resultMarker(reportPosted) : null;
    }

    /** Longest unfinished response line held back for its newline before it streams anyway. */
    static final int MAX_PENDING_PARTIAL_LINE = 2000;

    private final TerminalRenderer renderer;
    private final AsciiRenderer ascii;
    private final PassthroughStreamParser parser = new PassthroughStreamParser();
    private final McpUrlResolver mcpUrlResolver = new McpUrlResolver();

    // Subprocess state
    private volatile Process activeProcess;
    private Thread waitingThread;
    private final Object waitingThreadLock = new Object();
    private final AtomicBoolean cancelSignal = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object lifecycleLock = new Object();
    private volatile OutputStream agentStdin;
    private final LinkedBlockingQueue<PassthroughStreamParser.PassthroughEvent> interactiveQueue = new LinkedBlockingQueue<>();
    // Tracks last output timestamp for TUI stall detection
    private final AtomicLong lastOutputTime = new AtomicLong(0);

    // Persistent TUI process (OpenCode) — launched once, reused across messages
    private volatile Process tuiProcess;
    private volatile Thread tuiOutputReader;
    private volatile StringBuilder tuiFullText;
    private volatile List<String> tuiToolCalls;
    private volatile ChatSessionMetrics tuiMetrics;
    private volatile ChatHistory tuiHistory;
    private volatile TerminalRenderer.SpinnerHandle tuiSpinner;
    private volatile AtomicBoolean tuiSpinnerStopped;
    private volatile StringBuilder tuiPendingText;

    // Multi-turn state
    private volatile boolean firstMessageSent = false;
    private volatile String agentSessionId = null;
    /** agy's turns ride its ACP server: one long-lived process holds the conversation. */
    private final AgyAcpSession agyAcp = new AgyAcpSession();
    /** Resolved non-default agy {@code --app-data-dir} (e.g. {@code antigravity} for Desktop) kept stable across turns. */
    private volatile String resolvedAgyAppDataDir;
    /** Optional Desktop/app-data-dir {@code mcp_config.json} lease acquired for a cross-app agy resume. */
    private volatile Path injectedAgyAppDataConfig;
    /** Never use provider-global latest/continue fallbacks when another native session may be active. */
    private volatile boolean exactResumeRequired = false;

    // Interactive input — the TUI supplies a callback to get user responses
    private Function<String, String> inputProvider;

    // Activity tracking — fires on each meaningful event so callers can display live status
    private volatile Consumer<String> activityListener;
    private volatile String currentActivity;
    private volatile String currentToolName;
    /** Line-buffered reasoning stream; constructed in ctor after renderer. */
    private ThinkingStreamRenderer thinkingStream;
    private volatile RealtimeMonitor realtimeMonitor;
    private volatile Map<String, String> extraEnvironment = Map.of();
    private volatile String monitorInterruptReason;
    private volatile boolean monitorSoftInterrupt;
    /** Human-readable reason when the selected agent is blocked, disabled, or out of quota. */
    private volatile String blockingNotice;
    /** Why this turn's child was refused or stopped by {@link SubagentContainment}; null otherwise. */
    private volatile String containmentNotice;
    /** E1: this run's budget; null when the dispatch carried no limits. */
    private volatile SubagentBudget budget;
    private volatile boolean budgetInterrupted;
    private volatile boolean budgetWarned;
    private volatile String budgetNotice;
    /** Claude child: per-request usage, so the budget is charged before the closing result. */
    private volatile ClaudeRequestUsageMeter claudeUsage = new ClaudeRequestUsageMeter();
    /** Active-runtime clock (parse thread): last event time, and tools currently executing. */
    private volatile long activeClockNanos;
    private volatile int toolsRunning;
    /** No-output backstop: a child that has produced no agent text at all for this long is hung. */
    static final long NO_OUTPUT_STALL_MINUTES = 10;
    private volatile boolean stallInterrupted;
    private volatile String stallNotice;
    /** Whether this turn's response text reached the output consumer as it streamed. */
    private volatile boolean responseStreamed;

    // Injected settings file path (for cleanup)
    volatile Path injectedSettingsFile;

    // A launch config this runner's owner injected and removes (see setManagedLaunchConfig).
    private volatile Path managedLaunchConfig;

    // A session the launching MCP server serves this agent's tools from (see setHttpMcpEndpoint).
    private volatile String httpMcpUrl;
    private volatile String httpMcpToken;

    // Invocation-local options such as Codex MCP config overrides.
    volatile List<String> managedCommandPrefixArguments = List.of();

    // Explicit launch selection; persisted per-agent defaults are resolved at command-build time.
    private volatile String modelOverride;
    private volatile String thinkingOverride;

    // Skills injection (loaded lazily on first injectSkills() call)
    private SkillsInjection skillsInjection;

    // Output consumer — when set, all text output goes through this instead of raw System.out
    private volatile Consumer<String> outputConsumer;

    /**
     * Typed child conversation fed from the parsed provider events, so a process
     * view renders this agent through the main transcript projection rather than
     * its plain log. Null unless the owner asked for one (see {@link #setTranscript}).
     */
    private volatile SubagentTranscript transcript;
    private volatile Runnable transcriptChanged = () -> { };
    /** Open tool parts as {id, name}, oldest first; only the reader thread touches it. */
    private final Deque<String[]> openTranscriptTools = new ArrayDeque<>();
    private long transcriptToolSequence;

    // ANSI
    private static final String RESET = "\033[0m";
    private static final String CYAN = "\033[36m";
    private static final String GREEN = "\033[32m";
    private static final String YELLOW = "\033[33m";
    private static final String DIM = "\033[2m";
    private static final String BOLD = "\033[1m";

    public SubprocessAgentRunner(String agent, String workingDir, boolean skipPermissions,
                                  boolean injectTools, String kompileUrl, int mcpPort,
                                  SystemPromptManager systemPromptManager,
                                  TerminalRenderer renderer, AsciiRenderer ascii) {
        this.agent = agent;
        this.workingDir = workingDir;
        this.skipPermissions = skipPermissions;
        this.injectTools = injectTools;
        this.kompileUrl = kompileUrl;
        this.mcpPort = mcpPort;
        this.systemPromptManager = systemPromptManager;
        this.renderer = renderer;
        this.ascii = ascii;
        this.thinkingStream = new ThinkingStreamRenderer(this::emitLine, renderer);
    }

    public void setInputProvider(Function<String, String> inputProvider) {
        this.inputProvider = inputProvider;
    }

    /**
     * Record this agent's prose, reasoning and tool calls into {@code transcript} as
     * they stream; {@code changed} runs after each recorded event. Provider events
     * carry no call ids, so tool results pair with the oldest open call of that name.
     */
    public void setTranscript(SubagentTranscript transcript, Runnable changed) {
        this.transcript = transcript;
        this.transcriptChanged = changed != null ? changed : () -> { };
    }

    private void recordTranscript(Consumer<SubagentTranscript> update) {
        SubagentTranscript current = transcript;
        if (current == null) return;
        update.accept(current);
        transcriptChanged.run();
    }

    private record PendingTimedTool(String name, String input, long startedNanos,
                                    ai.kompile.cli.main.chat.ToolUsageAccounting.Invocation usage) {}
    private final java.util.Deque<PendingTimedTool> pendingTimedTools = new java.util.ArrayDeque<>();

    private PendingTimedTool pollPendingTimedTool(String toolName) {
        synchronized (pendingTimedTools) {
            if (pendingTimedTools.isEmpty()) return null;
            if (toolName != null && !toolName.isBlank()) {
                for (Iterator<PendingTimedTool> it = pendingTimedTools.iterator(); it.hasNext(); ) {
                    PendingTimedTool candidate = it.next();
                    if (toolName.equals(candidate.name())) {
                        it.remove();
                        return candidate;
                    }
                }
            }
            return pendingTimedTools.pollFirst();
        }
    }

    private void flushPendingTimedTools(ChatSessionMetrics metrics, ChatHistory history) {
        List<PendingTimedTool> remaining;
        synchronized (pendingTimedTools) {
            if (pendingTimedTools.isEmpty()) return;
            remaining = new ArrayList<>(pendingTimedTools);
            pendingTimedTools.clear();
        }
        for (PendingTimedTool started : remaining) {
            if (metrics != null) metrics.recordToolCall(started.name(), false, 0L);
            if (history != null) history.logToolCall(started.name(), false, 0L);
            ToolCallIndex.getInstance().record(
                    metrics != null ? metrics.getSessionId() : "", started.name(), started.input(),
                    agent, "emulated-passthrough", false, 0L, new File(workingDir).getAbsolutePath());
            if (started.usage() != null) {
                started.usage().finish(null, null, ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.EXECUTED);
            }
        }
    }

    private void recordToolStart(String name, String input) {
        if (transcript == null) return;
        String id = "tool-" + ++transcriptToolSequence;
        openTranscriptTools.addLast(new String[]{id, name == null ? "tool" : name});
        recordTranscript(t -> t.toolStart(id, name == null ? "tool" : name, input == null ? "" : input));
    }

    private String openTranscriptTool(String name, boolean remove) {
        Iterator<String[]> open = openTranscriptTools.iterator();
        String[] match = null;
        while (open.hasNext()) {
            String[] candidate = open.next();
            if (name == null || candidate[1].equals(name)) { match = candidate; break; }
        }
        if (match == null) match = openTranscriptTools.peekFirst();
        if (match != null && remove) openTranscriptTools.remove(match);
        return match == null ? null : match[0];
    }

    /**
     * Set a listener that receives activity descriptions as the agent works.
     * Called from the output-reader thread on ToolUse, ThinkingChunk, TextChunk, and TurnComplete events.
     * The string is a provider-aware description like "claude: bash: ls -la" or "codex: exec: npm test".
     */
    public void setActivityListener(Consumer<String> listener) {
        this.activityListener = listener;
    }

    /**
     * Set a real-time monitor that can interrupt the active subprocess while
     * streamed text or tool-use events are being parsed.
     */
    public void setRealtimeMonitor(RealtimeMonitor realtimeMonitor) {
        this.realtimeMonitor = realtimeMonitor;
    }

    /**
     * Add environment variables to subprocesses launched by this runner.
     */
    public void setExtraEnvironment(Map<String, String> extraEnvironment) {
        this.extraEnvironment = extraEnvironment != null ? Map.copyOf(extraEnvironment) : Map.of();
    }

    /**
     * Set explicit model/thinking values for this managed session. Blank values
     * leave resolution to project/user agent defaults and then the native CLI.
     */
    public void setLaunchOverrides(String modelOverride, String thinkingOverride) {
        this.modelOverride = modelOverride;
        this.thinkingOverride = thinkingOverride;
    }

    /**
     * Launch with the MCP config this runner's owner injected, without mutating shared
     * project configuration. Used when a detached interactive turn hands new messages to
     * an isolated managed runner; the owner hands its current config again before each
     * turn, and removes it. {@link #cleanup()} leaves it alone.
     *
     * @param launchConfig the file {@link McpToolInjection#injectTools} returned to the owner, or null
     * @param arguments    the command-line options for that file
     */
    public void setManagedLaunchConfig(Path launchConfig, List<String> arguments) {
        this.managedLaunchConfig = launchConfig;
        this.managedCommandPrefixArguments = arguments == null ? List.of() : List.copyOf(arguments);
    }

    public void setExactResumeRequired(boolean exactResumeRequired) {
        this.exactResumeRequired = exactResumeRequired;
    }

    /** Restore only an explicitly recorded native session; never resume the provider's latest. */
    public void restoreNativeSession(String nativeId) {
        if (nativeId == null || nativeId.isBlank()) {
            throw new IllegalArgumentException("Missing native session id for exact resume");
        }
        if (!Objects.equals(agentSessionId, nativeId)) {
            resolvedAgyAppDataDir = null;
        }
        agentSessionId = nativeId;
        firstMessageSent = true;
        exactResumeRequired = true;
    }

    public String getNativeSessionId() { return agentSessionId; }

    public static boolean supportsHeadless(String framework) {
        return framework != null && Set.of("claude", "codex", "gemini", "qwen", "opencode", "pi",
                        "agy", "antigravity")
                .contains(framework.toLowerCase(Locale.ROOT));
    }

    public record NativeResult(int exitCode, String error, String nativeSessionId) { }

    protected String resolveHeadlessBinary() { return resolveManagedBinary(); }

    /** The binary a managed turn launches. Test seam for a scripted agent; production resolves PATH. */
    protected String resolveManagedBinary() { return resolveAgentBinary(agent); }

    /** Test seam for a fake native adapter. Production always launches the managed command. */
    protected Process startHeadlessProcess(ProcessBuilder builder) throws IOException {
        return builder.start();
    }

    /** Bounded, renderer-free one-shot path sharing managed flags, MCP environment and parser. */
    public NativeResult runHeadless(String prompt, long timeoutMs,
                                   Consumer<PassthroughStreamParser.PassthroughEvent> events) {
        if (!supportsHeadless(agent)) return new NativeResult(2,
                "No verified structured/exact-resume contract for native agent: " + agent, null);
        if (firstMessageSent && (agentSessionId == null || agentSessionId.isBlank())) {
            return new NativeResult(2, "Missing native session id for exact resume", null);
        }
        String binary = resolveHeadlessBinary();
        if (binary == null) return new NativeResult(1, "Native agent not installed: " + agent, null);
        if (runsOnAcp(agent)) return runHeadlessOnAcp(binary, prompt, timeoutMs, events);
        AtomicReference<String> failure = new AtomicReference<>();
        StringBuilder diagnostic = new StringBuilder();
        Thread stdout = null;
        Thread stderr = null;
        Process process = null;
        containmentNotice = null;
        boolean childLaunch = SubagentContainment.isChild(extraEnvironment);
        try {
            cancelSignal.set(false);
            reinjectMissingLaunchConfig();
            ProcessBuilder builder = new ProcessBuilder(buildCommand(binary, prompt));
            builder.directory(Path.of(workingDir).toFile());
            builder.redirectErrorStream(false);
            if (systemPromptManager != null) builder.environment().putAll(systemPromptManager.getExtraEnv(agent));
            builder.environment().putAll(extraEnvironment);
            if (SubagentContainment.vendor(agent) == SubagentContainment.Vendor.CLAUDE) {
                ClaudeProcessEnvironment.apply(builder.environment(), Path.of(workingDir));
            }
            builder.environment().put("GEMINI_CLI_TRUST_WORKSPACE", "true");
            McpToolInjection.applyLaunchEnvironment(builder.environment(), mcpLaunchConfig());
            applyChildContainment(builder.environment());
            synchronized (lifecycleLock) {
                if (closed.get()) return new NativeResult(130, "Native run cancelled", agentSessionId);
                process = startHeadlessProcess(builder);
                activeProcess = process;
                startActiveClock();
            }
            Process child = process;
            // Native interactive input cannot be serviced by this one-turn transport.
            child.getOutputStream().close();
            java.util.concurrent.atomic.AtomicLong lastOutputNanos = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
            stdout = new Thread(() -> {
                try {
                    readBoundedLines(child.getInputStream(), line -> {
                        lastOutputNanos.set(System.nanoTime());
                        if (childLaunch) failOnContainment(SubagentContainment.violationInLine(agent, line));
                        for (var event : parseAgentLineMulti(agent.toLowerCase(Locale.ROOT), line)) {
                            if (childLaunch && event instanceof PassthroughStreamParser.ToolUse use) {
                                failOnContainment(SubagentContainment.violation(agent, use.name()));
                            }
                            if (event instanceof PassthroughStreamParser.InteractiveQuestion
                                    || event instanceof PassthroughStreamParser.InteractiveApproval
                                    || event instanceof PassthroughStreamParser.PromptDetected) {
                                throw new IllegalStateException("Native interactive input is unsupported in web passthrough; use the terminal");
                            }
                            if (event instanceof PassthroughStreamParser.SessionInit init) {
                                if (firstMessageSent && !Objects.equals(agentSessionId, init.sessionId())) {
                                    throw new IllegalStateException("Native adapter changed the exact resumed session id");
                                }
                                agentSessionId = init.sessionId();
                            }
                            events.accept(event);
                        }
                    });
                } catch (Exception e) {
                    failure.compareAndSet(null, e.getMessage());
                    destroyHeadlessTree(child);
                }
            }, "native-headless-events");
            stderr = new Thread(() -> {
                try {
                    readBoundedLines(child.getErrorStream(), line -> {
                        if (diagnostic.length() < 4096) diagnostic.append(line, 0,
                                Math.min(line.length(), 4096 - diagnostic.length())).append('\n');
                    });
                } catch (Exception e) {
                    failure.compareAndSet(null, e.getMessage());
                    destroyHeadlessTree(child);
                }
            }, "native-headless-diagnostics");
            stdout.setDaemon(true);
            stderr.setDaemon(true);
            stdout.start();
            stderr.start();
            long timeoutNanos = timeoutMs > 0 ? TimeUnit.MILLISECONDS.toNanos(timeoutMs) : 0L;
            while (!child.waitFor(100, TimeUnit.MILLISECONDS)) {
                boolean stalled = timeoutNanos > 0 && System.nanoTime() - lastOutputNanos.get() >= timeoutNanos;
                if (cancelSignal.get() || stalled) {
                    failure.compareAndSet(null, cancelSignal.get() ? "Native run cancelled" : "Native run timed out");
                    destroyHeadlessTree(child);
                    child.waitFor(2, TimeUnit.SECONDS);
                    break;
                }
            }
            stdout.join(2000);
            stderr.join(2000);
            if (stdout.isAlive() || stderr.isAlive()) failure.compareAndSet(null, "Native stream did not close");
            int exit = child.isAlive() ? 124 : child.exitValue();
            if (failure.get() != null) return new NativeResult(cancelSignal.get() ? 130 : 1, failure.get(), agentSessionId);
            if (exit != 0) return new NativeResult(exit, "Native agent failed (exit " + exit + ")"
                    + (diagnostic.isEmpty() ? "" : ": " + diagnostic.toString().strip()), agentSessionId);
            firstMessageSent = true;
            return new NativeResult(0, null, agentSessionId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new NativeResult(130, "Native run cancelled", agentSessionId);
        } catch (Exception e) {
            return new NativeResult(1, "Could not run native agent: " + e.getMessage(), agentSessionId);
        } finally {
            destroyHeadlessTree(process);
            if (process != null) {
                try { process.getInputStream().close(); } catch (IOException ignored) { }
                try { process.getErrorStream().close(); } catch (IOException ignored) { }
            }
            activeProcess = null;
        }
    }

    /** A native stream frame is bounded independently of the provider's response length. */
    private static void readBoundedLines(InputStream input, Consumer<String> lines) throws IOException {
        try (Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            StringBuilder line = new StringBuilder();
            char[] buffer = new char[4096];
            int count;
            while ((count = reader.read(buffer)) != -1) {
                for (int i = 0; i < count; i++) {
                    if (buffer[i] == '\n') {
                        lines.accept(line.toString());
                        line.setLength(0);
                    } else {
                        if (line.length() >= 1_048_576) throw new IOException("Native stream frame exceeds 1 MiB");
                        line.append(buffer[i]);
                    }
                }
            }
            if (!line.isEmpty()) lines.accept(line.toString());
        }
    }

    public void cancelHeadless() {
        cancelSignal.set(true);
        agyAcp.cancel();
        destroyHeadlessTree(activeProcess);
    }

    private static void destroyHeadlessTree(Process process) {
        if (process == null) return;
        // Snapshot before killing the parent: descendants can otherwise be reparented.
        var descendants = process.descendants().toList();
        for (int i = descendants.size() - 1; i >= 0; i--) descendants.get(i).destroyForcibly();
        process.destroyForcibly();
    }

    /**
     * Set an output consumer — all streamed text output goes through this.
     * When null, falls back to System.out.println.
     */
    public void setOutputConsumer(Consumer<String> outputConsumer) {
        this.outputConsumer = outputConsumer;
    }

    /** Route a line of output through the consumer or System.out. */
    private void emitLine(String text) {
        Consumer<String> oc = outputConsumer;
        if (oc != null) {
            oc.accept(text);
        } else {
            System.out.println(text);
        }
    }

    /** A harness event the agent receives as its prompt is shown, not just its reminders. */
    void emitAgentNotification(String message) {
        if (!TerminalRenderer.isAgentNotification(message)) return;
        var block = renderer.renderAgentNotificationBlock(message);
        if (block != null) emitLine(block.classic());
    }

    /**
     * Returns the current activity string (what the agent is doing right now).
     * Thread-safe — can be polled from any thread (e.g., the 1s process-display-updater).
     */
    public String getCurrentActivity() {
        return currentActivity;
    }

    /**
     * Returns the name of the tool currently being executed, or null if idle/generating text.
     */
    public String getCurrentToolName() {
        return currentToolName;
    }

    /** Returns the last detected fatal agent availability notice for the current turn. */
    public String getBlockingNotice() {
        return blockingNotice;
    }

    /** Whether the last turn's response already streamed to the output consumer. */
    public boolean hasStreamedResponse() {
        return responseStreamed;
    }

    /**
     * Why this turn's subagent was not launched, or was stopped, because Kompile cannot keep
     * it from launching agents of its own; null when containment held.
     */
    public String getContainmentNotice() {
        return containmentNotice;
    }

    /** Refuse a subagent turn whose vendor Kompile cannot contain; true when refused. */
    private boolean refuseUncontainedChild() {
        String refusal = SubagentContainment.isChild(extraEnvironment)
                ? SubagentContainment.refusal(agent) : null;
        if (refusal == null) return false;
        containmentNotice = refusal;
        blockingNotice = refusal;
        emitLine(renderer.red("  " + refusal));
        return true;
    }

    /** A child's containment controls that live in its launch environment. */
    private void applyChildContainment(Map<String, String> environment) {
        if (!SubagentContainment.isChild(environment)) return;
        try {
            SubagentContainment.applyLaunchEnvironment(agent, environment, Path.of(workingDir));
        } catch (IOException | RuntimeException e) {
            String notice = "BLOCKED: could not apply the subagent guard for '" + agent
                    + "', so it is not launched: " + e.getMessage();
            containmentNotice = notice;
            blockingNotice = notice;
            throw new IllegalStateException(notice, e);
        }
    }

    /**
     * Stop a child whose stream shows one of its vendor's native sub-agent tools: the
     * launch-time control did not hold, so the child and everything it started end now.
     */
    private boolean stopOnNativeDelegation(String toolName) {
        return SubagentContainment.isChild(extraEnvironment)
                && stopForContainment(SubagentContainment.violation(agent, toolName));
    }

    /** End the child and everything it started for {@code violation}; false when there is none. */
    private boolean stopForContainment(String violation) {
        if (violation == null) return false;
        containmentNotice = violation;
        blockingNotice = violation;
        currentToolName = null;
        Process p = activeProcess;
        if (p != null && p.isAlive()) {
            destroyHeadlessTree(p);
        }
        return true;
    }

    /** Headless variant: the event reader fails the run, which ends the process tree. */
    private void failOnContainment(String violation) {
        if (violation == null) return;
        containmentNotice = violation;
        throw new IllegalStateException(violation);
    }

    /**
     * Returns a display-friendly agent name (e.g., "claude", "codex", "gemini").
     */
    public String getAgentDisplayName() {
        if (agent == null) return "agent";
        String name = agent.toLowerCase();
        // Strip path if it's a full path to a binary
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        return name;
    }

    private void updateActivity(String activity) {
        this.currentActivity = activity;
        Consumer<String> listener = this.activityListener;
        if (listener != null) {
            try {
                listener.accept(activity);
            } catch (RuntimeException ignored) {}
        }
    }

    public String getAgent() { return agent; }

    public void setAgent(String agent) {
        this.agent = agent;
        this.firstMessageSent = false;
        this.agentSessionId = null;
        this.resolvedAgyAppDataDir = null;
    }

    /** Clear any pinned native session id so the next turn starts a fresh native session. */
    public void resetNativeSession() {
        this.firstMessageSent = false;
        this.agentSessionId = null;
        this.resolvedAgyAppDataDir = null;
        this.agyAcp.forgetSession();
    }

    /**
     * Update the skip-permissions flag at runtime.
     * Takes effect on the next subprocess launch (next message).
     */
    public void setSkipPermissions(boolean skipPermissions) {
        this.skipPermissions = skipPermissions;
    }

    public boolean isSkipPermissions() {
        return skipPermissions;
    }

    public boolean isFirstMessageSent() { return firstMessageSent; }

    /**
     * Connect a Claude agent's Kompile tools to {@code url}, a session the launching MCP
     * server serves under this agent's identity, instead of a server process of its own.
     * {@code null} goes back to its own server. Takes effect at {@link #injectMcpTools()}.
     */
    public void setHttpMcpEndpoint(String url, String bearerToken) {
        this.httpMcpUrl = url;
        this.httpMcpToken = bearerToken;
    }

    /**
     * Inject MCP tools into the agent's working directory. Call before the first message;
     * a later call replaces the last injection.
     */
    public void injectMcpTools() {
        // A new injection replaces this runner's last one.
        McpToolInjection.removeTools(injectedSettingsFile);
        injectedSettingsFile = null;
        managedLaunchConfig = null;
        managedCommandPrefixArguments = List.of();
        if (!injectTools) return;
        // The agent's kompile MCP server runs as the workflow participant this agent was
        // launched as (a delegate's own identity), not as the process that launches it.
        Map<String, String> workflowEnvironment = WorkflowSessionContext.workflowEnvironmentOf(extraEnvironment);
        try {
            if (agent != null && agent.toLowerCase(Locale.ROOT).contains("codex")) {
                managedCommandPrefixArguments = McpToolInjection.codexCommandLineOverrides(
                        Path.of(workingDir), workflowEnvironment);
                if (managedCommandPrefixArguments.isEmpty()) {
                    McpDiagnostics.log(YELLOW
                            + "Warning: Could not resolve kompile CLI launcher for MCP injection"
                            + RESET);
                } else {
                    emitLine(GREEN + "  Kompile tools injected (stdio, per-process)" + RESET);
                }
                return;
            }

            String httpUrl = httpMcpUrl;
            if (httpUrl != null && agent != null && agent.toLowerCase(Locale.ROOT).contains("claude")) {
                // The launching server's session carries this agent's identity, so it learns
                // its depth and refuses delegation exactly as a server of its own would.
                injectedSettingsFile = McpToolInjection.injectHttpForClaudeLaunch(
                        Path.of(workingDir), httpUrl, httpMcpToken);
                managedCommandPrefixArguments = McpToolInjection.commandLineOverrides(
                        Path.of(workingDir), agent, injectedSettingsFile);
                emitLine(GREEN + "  Kompile tools injected (http)" + RESET
                        + DIM + " (" + injectedSettingsFile + ")" + RESET);
                return;
            }

            // Otherwise a subagent's kompile MCP server must run on stdio, under the child's
            // environment (or as a session of its launcher's server, above): that is how it
            // learns its depth and refuses delegation. kompile-app's shared SSE server knows
            // no depth, so a child connected there could still launch agents.
            String sseUrl = SubagentContainment.isChild(extraEnvironment)
                    ? null : mcpUrlResolver.resolveMcpUrl(kompileUrl, mcpPort);
            injectedSettingsFile = McpToolInjection.injectTools(
                    Path.of(workingDir), agent, sseUrl, workflowEnvironment);
            if (injectedSettingsFile != null) {
                managedCommandPrefixArguments = McpToolInjection.commandLineOverrides(
                        Path.of(workingDir), agent, injectedSettingsFile);
                String mode = (sseUrl != null && !sseUrl.isBlank()) ? "sse" : "stdio";
                emitLine(GREEN + "  Kompile tools injected (" + mode + ")" + RESET
                        + DIM + " (" + injectedSettingsFile + ")" + RESET);
            }
        } catch (IOException e) {
            McpDiagnostics.log(YELLOW + "Warning: Could not inject MCP tools: " + e.getMessage() + RESET);
        }
    }

    /**
     * Inject again when this runner's own launch config is gone, for example deleted by a
     * cleaner while a long run sat idle: Claude Code refuses to start on a missing
     * {@code --mcp-config} file.
     */
    void reinjectMissingLaunchConfig() {
        Path injected = injectedSettingsFile;
        if (injected != null && McpToolInjection.isLaunchConfig(injected) && !Files.exists(injected)) {
            McpDiagnostics.log("[MCP] " + injected + " is gone; injecting Kompile tools again");
            injectMcpTools();
        }
    }

    /** The launch config this runner's agent starts with: its own, else the one its owner handed it. */
    private Path mcpLaunchConfig() {
        Path injected = injectedSettingsFile;
        return injected != null ? injected : managedLaunchConfig;
    }

    /**
     * Install skills into the agent's native command/skill infrastructure.
     * Claude: .claude/commands/name.md, Codex: ~/.agents/skills/name/SKILL.md,
     * Qwen: .qwen/commands/name.md, Codex: .agents/skills/name/SKILL.md,
     * OpenCode: AGENTS.md, Gemini: GEMINI.md.
     * Call once before first message.
     */
    public void injectSkills() {
        try {
            SkillRegistry registry = new SkillRegistry();
            CustomSkillLoader loader = new CustomSkillLoader(Path.of(workingDir).toAbsolutePath());
            for (var custom : loader.loadAll().values()) {
                registry.register(custom);
            }
            skillsInjection = new SkillsInjection(registry, Path.of(workingDir));

            int installed = skillsInjection.installSkills(agent);
            if (installed > 0) {
                emitLine(GREEN + "  Skills installed (" + installed + " skills into " + agent + " native commands)" + RESET);
            }
        } catch (Exception e) {
            System.err.println(YELLOW + "Warning: Could not inject skills: " + e.getMessage() + RESET);
        }
    }

    /**
     * Remove injected MCP tools and skills from working directory.
     */
    public void cleanup() {
        // Stop both the persistent TUI and any ordinary turn process before removing
        // injected state. Previously cleanup only killed the persistent process, so a
        // disabled/quota-exhausted agent could remain alive after the session ended.
        synchronized (lifecycleLock) {
            closed.set(true);
            cancel();
        }
        // Kill persistent TUI process if running
        if (tuiProcess != null && tuiProcess.isAlive()) {
            killProcess(tuiProcess);
            tuiProcess = null;
        }
        agyAcp.close();
        McpToolInjection.removeTools(injectedAgyAppDataConfig);
        injectedAgyAppDataConfig = null;
        McpToolInjection.removeTools(injectedSettingsFile);
        injectedSettingsFile = null;
        managedLaunchConfig = null;
        managedCommandPrefixArguments = List.of();
        if (skillsInjection != null) {
            skillsInjection.cleanup();
        }
    }

    /**
     * Cancel the currently running subprocess.
     */
    public void cancel() {
        cancelSignal.set(true);
        agyAcp.cancel();
        Process p = activeProcess;
        if (p != null && p.isAlive()) {
            killProcess(p);
        }
        synchronized (waitingThreadLock) {
            // No process teardown under this lock: only atomic interrupt delivery
            // versus retirement, so a recycled executor thread cannot be targeted.
            if (waitingThread != null) waitingThread.interrupt();
        }
    }

    /**
     * PATH resolutions cached for a short TTL. Judge construction paths call this in
     * loops (e.g. {@code CliJudgeBackend.anyAgentAvailable()} probes every known agent
     * per judge build), and each uncached call stats PATH-entries × 4 extensions.
     * Negative results are cached too — agents that are not installed are re-probed at
     * most once per TTL window, and a fresh install is picked up within it.
     */
    private static final ConcurrentHashMap<String, AgentBinaryResolution>
            AGENT_BINARY_CACHE = new ConcurrentHashMap<>();
    private static final long AGENT_BINARY_CACHE_TTL_MS = 30_000L;

    private record AgentBinaryResolution(String path, long resolvedAtMs) {}

    /**
     * Check if an agent binary exists on PATH.
     */
    public static String resolveAgentBinary(String name) {
        String cacheKey = name.toLowerCase();
        AgentBinaryResolution cachedResolution = AGENT_BINARY_CACHE.get(cacheKey);
        if (cachedResolution != null
                && System.currentTimeMillis() - cachedResolution.resolvedAtMs() < AGENT_BINARY_CACHE_TTL_MS) {
            return cachedResolution.path();
        }
        String resolved = resolveAgentBinaryUncached(name);
        AGENT_BINARY_CACHE.put(cacheKey, new AgentBinaryResolution(resolved, System.currentTimeMillis()));
        return resolved;
    }

    /**
     * Forget cached PATH resolutions, so an agent installed moments ago (/install) is
     * seen at once instead of after the cache TTL.
     */
    public static void invalidateAgentBinaryCache() {
        AGENT_BINARY_CACHE.clear();
    }

    private static String resolveAgentBinaryUncached(String name) {
        // Resolve command name from the registry (matches by name or command),
        // then fall back to using the input directly for unknown agents.
        String binary = requiresManagedOneShot(name) ? "dsh" : name.toLowerCase();
        AgentProvider registered = null;
        for (AgentProvider agent : CliAgentRegistry.loadAll()) {
            if (agent.getName().equalsIgnoreCase(name)
                    || agent.getCommand().equalsIgnoreCase(name)
                    || agent.getDisplayName().equalsIgnoreCase(name)) {
                binary = agent.getCommand();
                registered = agent;
                break;
            }
        }

        // Prefer an explicit user-configured binary/directory in vendor-paths.json, then a
        // Kompile-managed harness under ~/.kompile/harnesses/<name>/bin.
        String configured = HarnessInstaller.findConfiguredBinary(registered);
        if (configured != null) {
            return configured;
        }
        String managed = HarnessInstaller.findManagedBinary(registered);
        if (managed != null) {
            return managed;
        }

        String path = System.getenv("PATH");
        if (path != null) {
            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            for (String rawDir : path.split(File.pathSeparator)) {
                String dir = rawDir.trim();
                if (dir.length() >= 2 && dir.startsWith("\"") && dir.endsWith("\"")) {
                    dir = dir.substring(1, dir.length() - 1).trim();
                }
                if (dir.isEmpty()) continue;
                if (windows) {
                    for (String ext : new String[]{".exe", ".cmd", ".bat"}) {
                        File candidateExt = new File(dir, binary + ext);
                        if (candidateExt.isFile() && candidateExt.canExecute()) return candidateExt.getAbsolutePath();
                    }
                }
                File candidate = new File(dir, binary);
                if (candidate.isFile() && candidate.canExecute()) return candidate.getAbsolutePath();
                if (!windows) {
                    for (String ext : new String[]{".exe", ".cmd", ".bat"}) {
                        File candidateExt = new File(dir, binary + ext);
                        if (candidateExt.isFile() && candidateExt.canExecute()) return candidateExt.getAbsolutePath();
                    }
                }
            }
        }
        // A vendor installer's directory (e.g. ~/.opencode/bin) reaches PATH only through the
        // user's shell profile, so a harness installed from this session is found there.
        return HarnessInstaller.findInInstallDirs(registered);
    }

    /**
     * Whether the agent exposes a supported one-shot command instead of a shipped
     * interactive TUI. DeepSeek Harness currently documents only its headless
     * profile for terminal automation; custom {@code tui} profiles are not assumed.
     */
    public static boolean requiresManagedOneShot(String agentName) {
        if (agentName == null) return false;
        String normalized = agentName.trim().toLowerCase(Locale.ROOT);
        return "dsh".equals(normalized)
                || "dsh-cli".equals(normalized)
                || "deepseek-harness".equals(normalized)
                || "deepseek harness".equals(normalized);
    }

    // ========================================================================
    // Core message execution
    // ========================================================================

    /**
     * Send a message to the agent subprocess and return the full response text.
     * Blocks until the subprocess exits (or response stall for TUI agents).
     */
    public String runMessage(String message, ChatHistory history, ChatSessionMetrics metrics) {
        if (closed.get()) return "";
        // opencode now uses structured JSON output (opencode run --format json)
        // and is handled by the standard subprocess pipeline below.
        String agentBinary = resolveManagedBinary();
        if (agentBinary == null) {
            blockingNotice = "agent '" + agent + "' is not installed or disabled";
            emitLine(renderer.red("  Agent '" + agent + "' unavailable: " + blockingNotice));
            emitLine(renderer.dim("  Supported agents: " + String.join(", ",
                    ChatConfig.getPassthroughAgentOrder())));
            return "";
        }

        cancelSignal.set(false);
        blockingNotice = null;
        containmentNotice = null;
        responseStreamed = false;
        if (refuseUncontainedChild()) return "";
        monitorSoftInterrupt = false;
        monitorInterruptReason = null;
        currentToolName = null;
        thinkingStream.flush();
        updateActivity(getAgentDisplayName() + ": starting...");
        String outboundMessage = reminderManager == null
                ? message : reminderManager.decorateUserTurn(message);
        history.logUserMessage(outboundMessage);
        metrics.recordUserTurn(message);
        emitAgentNotification(message);
        String reminderContent = ReminderManager.reminderBlockContent(outboundMessage);
        if (reminderContent != null) {
            emitLine(renderer.renderReminderSection(reminderContent));
        }

        reinjectMissingLaunchConfig();
        boolean acpTurn = runsOnAcp(agent);
        List<String> agentCmd = acpTurn ? List.of() : buildCommand(agentBinary, outboundMessage);
        boolean managedOneShot = requiresManagedOneShot(agent);
        AtomicReference<String> managedOneShotDiagnostic = new AtomicReference<>();

        renderer.setActivity(ChatActivityPhase.THINKING, agent);
        TerminalRenderer.SpinnerHandle spinner = renderer.startGeneratingSpinner(agent);

        StringBuilder fullText = new StringBuilder();
        StringBuilder pendingText = new StringBuilder();
        List<String> toolCalls = new ArrayList<>();
        long turnStart = System.currentTimeMillis();
        AtomicBoolean spinnerStopped = new AtomicBoolean(false);

        if (acpTurn) {
            try {
                // Over ACP the message leads with what the user typed; their reminders follow it.
                runAcpTurn(agentBinary, ReminderManager.moveReminderBlockToEnd(outboundMessage),
                        fullText, toolCalls, metrics, history,
                        spinner, spinnerStopped, pendingText);
            } catch (Exception e) {
                if (!cancelSignal.get()) {
                    emitLine(renderer.red("\n  Error running agent: " + e.getMessage()));
                }
            } finally {
                spinner.stop();
            }
            return finishTurn(turnStart, fullText, toolCalls, history, metrics);
        }

        try {
            // dsh headless has a deliberate stdout/stderr contract: final answer on
            // stdout, potentially sensitive reasoning on stderr. A PTY would merge
            // those streams, so run it directly and drain diagnostics separately.
            boolean directStreams = managedOneShot;
            List<String> processCommand = directStreams ? agentCmd : wrapWithPty(agentCmd);

            ProcessBuilder pb = new ProcessBuilder(processCommand);
            pb.directory(new File(workingDir).getAbsoluteFile());
            pb.redirectErrorStream(!directStreams);

            Map<String, String> env = pb.environment();
            inheritEnv(env, "PATH", "HOME", "USER", "SHELL", "LANG", "LC_ALL",
                    "JAVA_HOME", "MAVEN_HOME", "TERM", "COLORTERM",
                    "ANTHROPIC_API_KEY", "OPENAI_API_KEY", "GOOGLE_API_KEY");
            // Trust workspace for agents that require it (gemini)
            env.put("GEMINI_CLI_TRUST_WORKSPACE", "true");

            if (systemPromptManager != null) {
                env.putAll(systemPromptManager.getExtraEnv(agent));
            }
            env.putAll(extraEnvironment);
            if (SubagentContainment.vendor(agent) == SubagentContainment.Vendor.CLAUDE) {
                ClaudeProcessEnvironment.apply(env, Path.of(workingDir));
            }
            McpToolInjection.applyLaunchEnvironment(env, mcpLaunchConfig());
            applyChildContainment(env);

            final Process process;
            synchronized (lifecycleLock) {
                if (closed.get()) return "";
                process = pb.start();
                activeProcess = process;
                startActiveClock();
                agentStdin = process.getOutputStream();
            }
            interactiveQueue.clear();

            Thread diagnosticReader = managedOneShot
                    ? startManagedOneShotDiagnosticReader(
                            process, spinner, managedOneShotDiagnostic)
                    : null;

            // Usage parsed on the reader thread belongs to the tool invocation that started
            // this run; carry its scope so ChatSessionMetrics attributes it there.
            ModelUsageScope.Handle usageScope = ModelUsageScope.current();
            Thread outputReader = new Thread(ModelUsageScope.bind(usageScope, () -> {
                try {
                    InputStreamReader isr = new InputStreamReader(
                            process.getInputStream(), StandardCharsets.UTF_8);
                    char[] buf = new char[4096];
                    StringBuilder lineBuffer = new StringBuilder();
                    int n;
                    while ((n = isr.read(buf)) != -1) {
                        if (cancelSignal.get() || Thread.currentThread().isInterrupted()) break;
                        for (int i = 0; i < n; i++) {
                            char c = buf[i];
                            if (c == '\n') {
                                inspectBlockingNotice(lineBuffer.toString(), process);
                                processOutputLine(lineBuffer.toString(), fullText, toolCalls,
                                        metrics, history, spinner, spinnerStopped, pendingText);
                                lineBuffer.setLength(0);
                            } else if (c == '\r') {
                                if (lineBuffer.length() > 0) {
                                    inspectBlockingNotice(lineBuffer.toString(), process);
                                    processOutputLine(lineBuffer.toString(), fullText, toolCalls,
                                            metrics, history, spinner, spinnerStopped, pendingText);
                                    lineBuffer.setLength(0);
                                }
                                if (i + 1 < n && buf[i + 1] == '\n') i++;
                            } else {
                                lineBuffer.append(c);
                            }
                        }
                    }
                    if (lineBuffer.length() > 0) {
                        inspectBlockingNotice(lineBuffer.toString(), process);
                        processOutputLine(lineBuffer.toString(), fullText, toolCalls,
                                metrics, history, spinner, spinnerStopped, pendingText);
                    }
                } catch (IOException e) {
                    // Stream closed — expected
                }
            }), "emulated-output-reader");
            outputReader.setDaemon(true);
            outputReader.start();

            synchronized (waitingThreadLock) { waitingThread = Thread.currentThread(); }

            long waitStart = System.currentTimeMillis();
            try {
                while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    if (cancelSignal.get()) {
                        killProcess(process);
                        break;
                    }
                    if (noOutputStallDue(waitStart, fullText.length())) {
                        stopForNoOutputStall(process);
                        break;
                    }
                    PassthroughStreamParser.PassthroughEvent interactiveEvent = interactiveQueue.poll();
                    if (interactiveEvent != null) {
                        handleInteractiveEvent(interactiveEvent, spinner, spinnerStopped);
                    }
                }
            } catch (InterruptedException e) {
                killProcess(process);
            } finally {
                synchronized (waitingThreadLock) { waitingThread = null; }
                Thread.interrupted();
            }

            try {
                if (agentStdin != null) agentStdin.close();
            } catch (IOException ignored) {}
            agentStdin = null;

            outputReader.join(2000);
            if (outputReader.isAlive()) {
                process.getInputStream().close();
                outputReader.join(500);
            }
            if (diagnosticReader != null) {
                diagnosticReader.join(2000);
                if (diagnosticReader.isAlive()) {
                    process.getErrorStream().close();
                    diagnosticReader.join(500);
                }
            }

            thinkingStream.flush();
            flushPendingText(pendingText, spinner, spinnerStopped);
            if (managedOneShot && process.exitValue() != 0) {
                if (spinnerStopped.compareAndSet(false, true)) {
                    spinner.stop();
                    emitLine("");
                }
                String diagnostic = managedOneShotDiagnostic.get();
                String detail = diagnostic == null || diagnostic.isBlank()
                        ? "exit code " + process.exitValue()
                        : diagnostic;
                emitLine(renderer.red("  DeepSeek Harness failed: " + detail));
                history.logSystem("DeepSeek Harness failed: " + detail);
            }
            activeProcess = null;

        } catch (Exception e) {
            if (!cancelSignal.get()) {
                emitLine(renderer.red("\n  Error running agent: " + e.getMessage()));
            }
        } finally {
            spinner.stop();
            activeProcess = null;
        }
        return finishTurn(turnStart, fullText, toolCalls, history, metrics);
    }

    /** The end of every turn: stop notices, history and metrics, the idle prompt. */
    private String finishTurn(long turnStart, StringBuilder fullText, List<String> toolCalls,
                              ChatHistory history, ChatSessionMetrics metrics) {
        long turnDuration = System.currentTimeMillis() - turnStart;

        if (blockingNotice != null) {
            emitLine("");
            emitLine(renderer.red("  Agent '" + agent + "' stopped: " + blockingNotice));
            history.logSystem("Agent stopped because it is unavailable: " + blockingNotice);
        } else if (cancelSignal.get() || monitorSoftInterrupt) {
            emitLine("");
            if (monitorInterruptReason != null && !monitorInterruptReason.isBlank()) {
                emitLine(renderer.yellow("  Interrupted by enforcer: " + monitorInterruptReason));
                history.logSystem("Enforcer interrupted agent response after " + turnDuration
                        + "ms: " + monitorInterruptReason);
            } else if (cancelSignal.get()) {
                emitLine(renderer.yellow("  Cancelled."));
                history.logSystem("User cancelled agent response after " + turnDuration + "ms");
            }
        }

        if (fullText.length() > 0) {
            history.logAgentResponse(agent, fullText.toString(), turnDuration);
            metrics.recordAssistantTurn(fullText.toString(), turnDuration);
        }

        if (!toolCalls.isEmpty()) {
            emitLine(renderer.dim("  " + toolCalls.size() + " tool call(s): "
                    + String.join(", ", toolCalls)));
        }

        firstMessageSent = true;
        currentToolName = null;
        updateActivity(null); // clear activity — agent is idle
        emitLine("");
        renderer.setReadyTerminalTitle("kompile [" + agent + "]");
        return fullText.toString();
    }

    /**
     * Persistent TUI agent path (OpenCode). The TUI process is launched once
     * and kept alive across messages. Each message writes to stdin and reads
     * the streamed response from stdout via the PTY.
     */
    private String runTuiMessage(String message, ChatHistory history, ChatSessionMetrics metrics) {
        String agentBinary = resolveManagedBinary();
        if (agentBinary == null) {
            emitLine(renderer.red("  Agent '" + agent + "' not found on PATH."));
            emitLine(renderer.dim("  Supported agents: " + String.join(", ",
                    ChatConfig.getPassthroughAgentOrder())));
            return "";
        }

        cancelSignal.set(false);
        responseStreamed = false;
        monitorSoftInterrupt = false;
        monitorInterruptReason = null;
        currentToolName = null;
        updateActivity(getAgentDisplayName() + ": starting...");
        String outboundMessage = reminderManager == null
                ? message : reminderManager.decorateUserTurn(message);
        history.logUserMessage(outboundMessage);
        metrics.recordUserTurn(message);
        emitAgentNotification(message);
        String reminderContent = ReminderManager.reminderBlockContent(outboundMessage);
        if (reminderContent != null) {
            emitLine(renderer.renderReminderSection(reminderContent));
        }

        renderer.setActivity(ChatActivityPhase.THINKING, agent);
        TerminalRenderer.SpinnerHandle spinner = renderer.startGeneratingSpinner(agent);

        StringBuilder fullText = new StringBuilder();
        StringBuilder pendingText = new StringBuilder();
        List<String> toolCalls = new ArrayList<>();
        long turnStart = System.currentTimeMillis();
        AtomicBoolean spinnerStopped = new AtomicBoolean(false);

        // Discard TUI initialization output — only capture post-message response.
        tuiFullText = null;
        tuiToolCalls = null;
        tuiMetrics = metrics;
        tuiHistory = history;
        tuiSpinner = spinner;
        tuiSpinnerStopped = spinnerStopped;
        tuiPendingText = null;

        try {
            // Launch persistent TUI process on first message
            if (tuiProcess == null || !tuiProcess.isAlive()) {
                reinjectMissingLaunchConfig();
                List<String> agentCmd = buildCommand(agentBinary, outboundMessage);
                List<String> wrappedCmd = wrapWithPty(agentCmd);

                ProcessBuilder pb = new ProcessBuilder(wrappedCmd);
                pb.directory(new File(workingDir).getAbsoluteFile());
                pb.redirectErrorStream(true);

                Map<String, String> env = pb.environment();
                inheritEnv(env, "PATH", "HOME", "USER", "SHELL", "LANG", "LC_ALL",
                        "JAVA_HOME", "MAVEN_HOME", "TERM", "COLORTERM",
                        "ANTHROPIC_API_KEY", "OPENAI_API_KEY", "GOOGLE_API_KEY");
                env.put("GEMINI_CLI_TRUST_WORKSPACE", "true");
                if (systemPromptManager != null) {
                    env.putAll(systemPromptManager.getExtraEnv(agent));
                }
                env.putAll(extraEnvironment);
                McpToolInjection.applyLaunchEnvironment(env, mcpLaunchConfig());
                applyChildContainment(env);

                Process process = pb.start();
                tuiProcess = process;
                activeProcess = process;
                startActiveClock();
                agentStdin = process.getOutputStream();

                // Persistent output reader — chunk-based (no line buffering).
                // TUI apps use cursor positioning instead of newlines, so we
                // process raw chunks on every read() call.
                tuiOutputReader = new Thread(() -> {
                    try {
                        InputStreamReader isr = new InputStreamReader(
                                process.getInputStream(), StandardCharsets.UTF_8);
                        char[] buf = new char[4096];
                        int n;
                        while ((n = isr.read(buf)) != -1) {
                            if (Thread.currentThread().isInterrupted()) break;
                            String rawChunk = new String(buf, 0, n);
                            processTuiOutputChunk(rawChunk);
                        }
                    } catch (IOException e) {
                        // Stream closed — expected
                    }
                }, "tui-output-reader");
                tuiOutputReader.setDaemon(true);
                tuiOutputReader.start();

                // Wait for TUI to initialize
                Thread.sleep(2000);
            }

            // Now wire up buffers so response goes into this message's state
            tuiFullText = fullText;
            tuiToolCalls = toolCalls;
            tuiPendingText = pendingText;

            // Send message via stdin
            agentStdin.write((outboundMessage + "\n").getBytes(StandardCharsets.UTF_8));
            agentStdin.flush();
            long messageSentAt = System.currentTimeMillis();
            startActiveClock();
            lastOutputTime.set(messageSentAt);

            // Wait for response to complete (stall detection).
            // Use conservative timeouts: LLM API calls can take 10+ seconds to start,
            // so don't allow stall detection until at least 15s after message send.
            while (tuiProcess.isAlive()) {
                if (cancelSignal.get()) {
                    killProcess(tuiProcess);
                    tuiProcess = null;
                    break;
                }
                long elapsed = System.currentTimeMillis() - messageSentAt;
                long sinceLastOutput = System.currentTimeMillis() - lastOutputTime.get();
                // Require: 15s minimum wait, meaningful text, and 5s of silence
                if (elapsed > 15_000 && fullText.length() > 0 && sinceLastOutput > 5_000) {
                    break;
                }
                // No-output backstop: the normal stall break needs text a hung child never
                // produced, so a fully silent child must be stopped independently.
                if (noOutputStallDue(messageSentAt, fullText.length())) {
                    stopForNoOutputStall(tuiProcess);
                    tuiProcess = null;
                    break;
                }
                Thread.sleep(200);
            }

            thinkingStream.flush();
            flushPendingText(pendingText, spinner, spinnerStopped);

        } catch (Exception e) {
            if (!cancelSignal.get()) {
                emitLine(renderer.red("\n  Error running agent: " + e.getMessage()));
            }
        } finally {
            spinner.stop();
        }

        long turnDuration = System.currentTimeMillis() - turnStart;

        if (blockingNotice != null) {
            emitLine("");
            emitLine(renderer.red("  Agent '" + agent + "' stopped: " + blockingNotice));
            history.logSystem("Agent stopped because it is unavailable: " + blockingNotice);
        } else if (cancelSignal.get() || monitorSoftInterrupt) {
            emitLine("");
            if (monitorInterruptReason != null && !monitorInterruptReason.isBlank()) {
                emitLine(renderer.yellow("  Interrupted by enforcer: " + monitorInterruptReason));
            } else if (cancelSignal.get()) {
                emitLine(renderer.yellow("  Cancelled."));
            }
        }

        if (fullText.length() > 0) {
            history.logAgentResponse(agent, fullText.toString(), turnDuration);
            metrics.recordAssistantTurn(fullText.toString(), turnDuration);
        }

        if (!toolCalls.isEmpty()) {
            emitLine(renderer.dim("  " + toolCalls.size() + " tool call(s): "
                    + String.join(", ", toolCalls)));
        }

        firstMessageSent = true;
        currentToolName = null;
        updateActivity(null);
        emitLine("");
        renderer.setReadyTerminalTitle("kompile [" + agent + "]");
        return fullText.toString();
    }

    /**
     * Routes a chunk of raw TUI output to the current message's buffers.
     * Called by the persistent TUI output reader thread on every read().
     * <p>
     * TUI apps use cursor positioning instead of newlines, so we process
     * raw chunks rather than waiting for line delimiters that may never come.
     * Uses aggressive stripping for TUI-specific escape sequences and
     * decorative unicode characters (box drawing, block elements, bullets).
     */
    private synchronized void processTuiOutputChunk(String rawChunk) {
        // Aggressive ANSI stripping — covers TUI sequences with space params,
        // ~ terminators, DCS sequences, and stray single-char escapes
        String stripped = TUI_CSI.matcher(rawChunk).replaceAll("");
        stripped = TUI_OSC.matcher(stripped).replaceAll("");
        stripped = TUI_DCS.matcher(stripped).replaceAll("");
        stripped = TUI_CHARSET.matcher(stripped).replaceAll("");
        stripped = TUI_MODE.matcher(stripped).replaceAll("");
        stripped = TUI_ST.matcher(stripped).replaceAll("");
        stripped = TUI_ESC_ANY.matcher(stripped).replaceAll("");

        // Strip control characters
        stripped = TUI_CONTROL_CHARS.matcher(stripped).replaceAll(" ");

        // Strip TUI decorative unicode (box drawing, block elements, braille, bullets)
        stripped = TUI_DECORATIVE_UNICODE.matcher(stripped).replaceAll("");

        // Collapse whitespace and trim
        stripped = TUI_MULTI_SPACE.matcher(stripped).replaceAll(" ").trim();

        if (stripped.length() < 3) return; // Too short — TUI noise

        // Update timestamp only on real text — stall detection needs this
        lastOutputTime.set(System.currentTimeMillis());

        StringBuilder ft = tuiFullText;
        if (ft == null) return; // Pre-message init or between messages — discard

        TerminalRenderer.SpinnerHandle sp = tuiSpinner;
        AtomicBoolean ss = tuiSpinnerStopped;
        if (sp != null && ss != null && ss.compareAndSet(false, true)) {
            sp.stop();
            emitLine("");
        }
        emitLine("  " + stripped);
        responseStreamed = true;
        ft.append(stripped).append("\n");
    }

    // ========================================================================
    // Output parsing
    // ========================================================================

    private Thread startManagedOneShotDiagnosticReader(
            Process process,
            TerminalRenderer.SpinnerHandle spinner,
            AtomicReference<String> diagnostic) {
        Thread reader = new Thread(() -> {
            try (BufferedReader stderr = new BufferedReader(new InputStreamReader(
                    process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = stderr.readLine()) != null) {
                    String cleaned = stripAnsi(line).trim();
                    if (cleaned.isEmpty()) continue;
                    lastOutputTime.set(System.currentTimeMillis());
                    spinner.setPhase("Thinking");
                    updateActivity(getAgentDisplayName() + ": thinking...");
                    if (cleaned.startsWith("dsh:")
                            && !"dsh: reasoning:".equalsIgnoreCase(cleaned)) {
                        diagnostic.set(cleaned);
                    }
                }
            } catch (IOException ignored) {
                // Stream closure is expected during cancellation and shutdown.
            }
        }, "deepseek-harness-stderr-reader");
        reader.setDaemon(true);
        reader.start();
        return reader;
    }

    private synchronized void processOutputLine(String line, StringBuilder fullText,
                                    List<String> toolCalls, ChatSessionMetrics metrics,
                                    ChatHistory history,
                                    TerminalRenderer.SpinnerHandle spinner,
                                    AtomicBoolean spinnerStopped,
                                    StringBuilder pendingText) {
        lastOutputTime.set(System.currentTimeMillis());
        String agentLower = agent.toLowerCase();
        if (SubagentContainment.isChild(extraEnvironment)
                && stopForContainment(SubagentContainment.violationInLine(agent, line))) {
            return;
        }

        if (isClaudeAgent(agentLower)) chargeClaudeRequest(claudeUsage.onLine(line));
        List<PassthroughStreamParser.PassthroughEvent> events = parseAgentLineMulti(agentLower, line);

        if (events.isEmpty()) {
            if (!isStructuredAgent(agentLower)) {
                String cleaned = stripAnsi(line).trim();
                if (!cleaned.isEmpty()) {
                    if (spinnerStopped.compareAndSet(false, true)) {
                        spinner.stop();
                        emitLine("");
                    }
                    emitLine("  " + cleaned);
                    responseStreamed = true;
                    fullText.append(cleaned).append("\n");
                    recordTranscript(t -> t.text("assistant", cleaned + "\n"));
                }
            }
            return;
        }

        for (PassthroughStreamParser.PassthroughEvent event : events) {
            processEvent(event, fullText, toolCalls, metrics, history, spinner, spinnerStopped, pendingText);
        }
    }

    /** Package-private so tests can stream parsed events through the renderer. */
    void processEvent(PassthroughStreamParser.PassthroughEvent event,
                              StringBuilder fullText, List<String> toolCalls,
                              ChatSessionMetrics metrics, ChatHistory history,
                              TerminalRenderer.SpinnerHandle spinner,
                              AtomicBoolean spinnerStopped,
                              StringBuilder pendingText) {
        accountActiveTime(event);
        if (event instanceof PassthroughStreamParser.SessionInit si) {
            if (si.sessionId() != null) {
                agentSessionId = si.sessionId();
            }
            return;
        }

        if (event instanceof PassthroughStreamParser.InteractiveQuestion
                || event instanceof PassthroughStreamParser.InteractiveApproval) {
            flushPendingText(pendingText, spinner, spinnerStopped);
            interactiveQueue.offer(event);
            return;
        }

        if (event instanceof PassthroughStreamParser.ThinkingChunk tc) {
            // Model is reasoning — surface the reasoning text in the transcript in real
            // time, dimmed so it is visually distinct from response text.
            spinner.setPhase("Thinking");
            updateActivity(getAgentDisplayName() + ": thinking...");
            renderer.setActivity(ChatActivityPhase.THINKING, agent);
            if (tc.text() != null && !tc.text().isEmpty()) {
                flushPendingText(pendingText, spinner, spinnerStopped);
                if (spinnerStopped.compareAndSet(false, true)) {
                    spinner.stop();
                    emitLine("");
                }
                thinkingStream.accept(tc.text());
                recordTranscript(t -> t.text("thinking", tc.text()));
            }
            return;
        }

        if (event instanceof PassthroughStreamParser.TextChunk tc) {
            flushThinkingBurst();
            pendingText.append(tc.text());
            fullText.append(tc.text());
            recordTranscript(t -> t.text("assistant", tc.text()));
            MonitorDecision decision = evaluateRealtimeText(tc.text(), fullText.toString());
            if (decision.interrupt()) {
                interruptForMonitor(decision);
                return;
            }
            // Stream each line as it completes. A chunk is a token or two, and every emitted
            // line ends a line, so flushing partial text gave consumers one token per line.
            flushCompleteLines(pendingText, spinner, spinnerStopped);
            if (currentToolName == null) {
                updateActivity(getAgentDisplayName() + ": generating...");
            }
        } else if (event instanceof PassthroughStreamParser.ToolUse tu) {
            flushThinkingBurst();
            flushPendingText(pendingText, spinner, spinnerStopped);
            if (stopOnNativeDelegation(tu.name())) {
                return;
            }
            // The model finished its response and asks for a tool: a clean turn boundary,
            // so a limit reached during that response stops the child before the tool runs.
            enforceAtTurnBoundary();
            MonitorDecision decision = evaluateRealtimeToolUse(tu.name(), tu.input());
            if (decision.interrupt()) {
                interruptForMonitor(decision);
                return;
            }
            if (spinnerStopped.compareAndSet(false, true)) {
                spinner.stop();
                emitLine("");
            }
            emitLine(renderer.renderToolCallStart(tu.name(), tu.input()));
            recordToolStart(tu.name(), tu.input());
            toolCalls.add(tu.name());
            String rawInput = tu.input() != null ? tu.input() : "";
            ai.kompile.cli.main.chat.ToolUsageAccounting.Invocation usageInv =
                    ai.kompile.cli.main.chat.ToolUsageAccounting.isKompileMcpTool(tu.name()) || metrics == null
                    ? null
                    : ai.kompile.cli.main.chat.ToolUsageAccounting.shared().begin(metrics.getSessionId(), tu.name(),
                            agent, "emulated-passthrough",
                            ai.kompile.cli.main.chat.ToolUsageAccounting.parseArgumentsNode(rawInput), null);
            synchronized (pendingTimedTools) {
                pendingTimedTools.addLast(new PendingTimedTool(tu.name(), rawInput, System.nanoTime(), usageInv));
            }
            currentToolName = tu.name();
            String toolActivity = formatToolActivity(tu.name(), tu.input());
            updateActivity(getAgentDisplayName() + ": " + toolActivity);
        } else if (event instanceof PassthroughStreamParser.ToolOutput toolOutput) {
            flushPendingText(pendingText, spinner, spinnerStopped);
            if (spinnerStopped.compareAndSet(false, true)) {
                spinner.stop();
                emitLine("");
            }
            printExternalToolOutput(toolOutput.output());
            String openId = openTranscriptTool(currentToolName, false);
            if (openId != null && toolOutput.output() != null) {
                recordTranscript(t -> t.toolOutput(openId, toolOutput.output()));
            }
        } else if (event instanceof PassthroughStreamParser.ToolComplete toolComplete) {
            flushPendingText(pendingText, spinner, spinnerStopped);
            if (spinnerStopped.compareAndSet(false, true)) {
                spinner.stop();
                emitLine("");
            }
            PendingTimedTool started = pollPendingTimedTool(toolComplete.name());
            long durationMs = started == null ? 0L
                    : Math.max(0L, (System.nanoTime() - started.startedNanos()) / 1_000_000L);
            boolean failed = toolComplete.error() || toolComplete.exitCode() > 0;
            String toolName = toolComplete.name() != null && !toolComplete.name().isBlank()
                    ? toolComplete.name() : (started != null ? started.name() : "tool");
            String inputStr = started != null ? started.input() : "";
            String output = toolComplete.output() == null ? "" : toolComplete.output();
            if (metrics != null) metrics.recordToolCall(toolName, failed, durationMs);
            if (history != null) history.logToolCall(toolName, failed, durationMs);
            ai.kompile.cli.main.chat.tools.ToolResult observedResult = failed
                    ? ai.kompile.cli.main.chat.tools.ToolResult.error(output)
                    : ai.kompile.cli.main.chat.tools.ToolResult.success(toolName, output);
            String invId = started != null && started.usage() != null ? started.usage().invocationId() : null;
            ToolCallIndex.getInstance().recordWithDetails(
                    metrics != null ? metrics.getSessionId() : "", toolName, inputStr,
                    agent, "emulated-passthrough", failed, durationMs,
                    new File(workingDir).getAbsolutePath(), null, observedResult, observedResult, invId);
            if (started != null && started.usage() != null) {
                var finalized = started.usage().finish(observedResult, observedResult,
                        ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.EXECUTED);
                if (metrics != null) {
                    if (finalized != null && finalized.payloadMeasurement() != null
                            && finalized.payloadMeasurement().isMeasured()) {
                        metrics.recordToolPayloadTokens(finalized.payloadMeasurement().tokens(), true);
                    } else {
                        metrics.recordToolPayloadTokens(0, false);
                    }
                }
            }
            printExternalToolOutput(toolComplete.output());
            String status = toolComplete.exitCode() >= 0
                    ? "exit " + toolComplete.exitCode()
                    : "completed";
            String timing = TerminalRenderer.formatToolDuration(durationMs);
            emitLine(renderer.dim("  [" + toolName + " " + status + (timing.isEmpty() ? "" : " · " + timing) + "]"));
            String completedId = openTranscriptTool(toolComplete.name(), true);
            if (completedId != null) {
                recordTranscript(t -> t.toolComplete(completedId,
                        toolComplete.output() == null ? "" : toolComplete.output(), toolComplete.error()));
            }
            currentToolName = null;
            updateActivity(getAgentDisplayName() + ": tool complete");
        } else if (event instanceof PassthroughStreamParser.TokenUsage tu) {
            if (metrics != null) {
                metrics.recordTokenUsage(tu.inputTokens(), tu.outputTokens(),
                        tu.cacheReadTokens(), tu.cacheCreationTokens());
            }
            journalUsage(tu.inputTokens(), tu.outputTokens(), tu.cacheReadTokens(), tu.cacheCreationTokens());
            enforceBudget(tu.inputTokens(), tu.outputTokens(), tu.cacheReadTokens(),
                    tu.cacheCreationTokens(), tu.inputTokens());
            emitLine("");
            emitLine(renderer.dim("  [tokens: " + FormatUtils.formatNumber(tu.inputTokens())
                    + " in / " + FormatUtils.formatNumber(tu.outputTokens()) + " out"
                    + (tu.cacheReadTokens() > 0 ? " \u00b7 " + FormatUtils.formatNumber(tu.cacheReadTokens()) + " cached" : "")
                    + "]"));
        } else if (event instanceof PassthroughStreamParser.TurnComplete tc) {
            flushPendingTimedTools(metrics, history);
            flushThinkingBurst();
            flushPendingText(pendingText, spinner, spinnerStopped);

            boolean hasTokenUsage = tc.inputTokens() > 0 || tc.outputTokens() > 0
                    || tc.cacheReadTokens() > 0 || tc.cacheCreationTokens() > 0;
            if (hasTokenUsage) {
                if (metrics != null) {
                    metrics.recordTokenUsage(tc.inputTokens(), tc.outputTokens(),
                            tc.cacheReadTokens(), tc.cacheCreationTokens());
                }
                journalUsage(tc.inputTokens(), tc.outputTokens(), tc.cacheReadTokens(), tc.cacheCreationTokens());
                if (isClaudeAgent(agent.toLowerCase(Locale.ROOT))) {
                    // The per-request aggregates already charged most of this; the result adds the rest.
                    chargeClaudeRequest(claudeUsage.onResult(tc.inputTokens(), tc.outputTokens(),
                            tc.cacheReadTokens(), tc.cacheCreationTokens()));
                    enforceAtTurnBoundary();
                } else {
                    enforceBudget(tc.inputTokens(), tc.outputTokens(), tc.cacheReadTokens(),
                            tc.cacheCreationTokens(), tc.inputTokens());
                }
            } else {
                enforceAtTurnBoundary();
            }

            StringBuilder stats = new StringBuilder();
            if (tc.durationMs() > 0) stats.append(FormatUtils.formatDuration(tc.durationMs()));
            if (tc.costUsd() > 0) {
                if (stats.length() > 0) stats.append(" \u00b7 ");
                stats.append(String.format("$%.4f", tc.costUsd()));
            }
            if (hasTokenUsage) {
                if (stats.length() > 0) stats.append(" \u00b7 ");
                stats.append(FormatUtils.formatNumber(tc.inputTokens())).append(" in / ")
                     .append(FormatUtils.formatNumber(tc.outputTokens())).append(" out");
                if (tc.cacheReadTokens() > 0) {
                    stats.append(" \u00b7 ").append(FormatUtils.formatNumber(tc.cacheReadTokens())).append(" cached");
                }
                if (tc.cacheCreationTokens() > 0) {
                    stats.append(" \u00b7 ").append(FormatUtils.formatNumber(tc.cacheCreationTokens())).append(" cache new");
                }
            }
            if (tc.numTurns() > 0) {
                if (stats.length() > 0) stats.append(" \u00b7 ");
                stats.append(tc.numTurns()).append(" turn(s)");
            }
            if (stats.length() > 0) {
                emitLine("");
                emitLine(renderer.dim("  [" + stats + "]"));
            }
            currentToolName = null;
            updateActivity(getAgentDisplayName() + ": turn complete");
        }
    }

    /**
     * E1 managed-path enforcement: usage events feed the budget on the parse thread; a
     * WARN is surfaced as a log line, and a tripped budget soft-interrupts the child
     * (SIGINT escalation — the proven monitor path) so its output up to that point is
     * kept and the dispatch can report the budget marker.
     */
    private void enforceBudget(long input, long output, long read, long creation, long contextTokens) {
        SubagentBudget b = budget;
        if (b == null || budgetInterrupted) return;
        b.recordUsage(input, output, read, creation);
        if (contextTokens > 0) b.recordContext(contextTokens);
        enforceAtTurnBoundary();
    }

    /**
     * Limits are enforced only where a model turn has just ended (a usage report, a tool
     * request, the turn's completion) — never mid-generation. A vendor CLI has no channel
     * to be told to write its report, so at 100% of any limit it is soft-interrupted (the
     * proven SIGINT path) at that boundary; its output so far is kept and the dispatch
     * reports the limit's marker to the orchestrator.
     */
    private void enforceAtTurnBoundary() {
        SubagentBudget b = budget;
        if (b == null || budgetInterrupted) return;
        SubagentBudget.State state = b.enforce(false);
        if (state == SubagentBudget.State.WARN) {
            if (!budgetWarned) {
                budgetWarned = true;
                emitLine(renderer.dim("  [budget: " + b.budgetPercent() + "% consumed]"));
            }
            return;
        }
        if (state.ordinal() >= SubagentBudget.State.CHECKPOINT.ordinal()) {
            budgetInterrupted = true;
            budgetNotice = b.resultMarker(false);
            emitLine(renderer.dim("  [budget: limit reached — stopping the agent at the end of its turn]"));
            updateActivity(getAgentDisplayName() + ": stopped at its limit");
            Process p = activeProcess;
            if (p != null && p.isAlive()) sendSigint(p);
        }
    }

    /**
     * Claude child: charge one request's newly known usage the moment its aggregate arrives,
     * and enforce at once. Charging only from the closing result let a fast run finish before
     * any limit was checked (a 60k budget ended at 322%); now the overshoot is one request.
     */
    private void chargeClaudeRequest(ClaudeRequestUsageMeter.Charge charge) {
        SubagentBudget b = budget;
        if (b == null || budgetInterrupted) return;
        if (!charge.isEmpty()) b.recordUsage(charge.input(), charge.output(), charge.cacheRead(), charge.cacheCreation());
        if (charge.contextTokens() > 0) b.recordContext(charge.contextTokens());
        if (!charge.isEmpty() || charge.contextTokens() > 0) enforceAtTurnBoundary();
    }

    /** Same dispatch order as {@link #parseAgentLineMulti}: agy/antigravity is matched before claude. */
    private static boolean isClaudeAgent(String agentLower) {
        return agentLower.contains("claude")
                && !agentLower.contains("agy") && !agentLower.contains("antigravity");
    }

    /** Restart the active-runtime clock: a run or message is starting; idle time before it is free. */
    private void startActiveClock() {
        activeClockNanos = System.nanoTime();
        toolsRunning = 0;
        // A turn stopped before its result must not shrink the next turn's remainder.
        claudeUsage = new ClaudeRequestUsageMeter();
    }

    /**
     * Active runtime for a vendor CLI: the time between parser events counts while no tool is
     * running — i.e. the model was generating. Tool execution (ToolUse until its ToolComplete,
     * or until the model visibly resumes output) is free, as is idle time between messages.
     */
    private void accountActiveTime(PassthroughStreamParser.PassthroughEvent event) {
        SubagentBudget b = budget;
        long now = System.nanoTime();
        long since = activeClockNanos;
        activeClockNanos = now;
        if (b != null && since > 0 && toolsRunning == 0) b.recordActiveTime((now - since) / 1_000_000L);
        if (event instanceof PassthroughStreamParser.ToolUse) {
            toolsRunning++;
        } else if (event instanceof PassthroughStreamParser.ToolComplete) {
            toolsRunning = Math.max(0, toolsRunning - 1);
        } else if (event instanceof PassthroughStreamParser.TextChunk
                || event instanceof PassthroughStreamParser.ThinkingChunk
                || event instanceof PassthroughStreamParser.TokenUsage
                || event instanceof PassthroughStreamParser.TurnComplete) {
            // The model is producing output again, so whatever tools it ran have finished
            // (some vendors never emit a completion event).
            toolsRunning = 0;
        }
    }

    /**
     * No-output backstop predicate: a child that has produced no agent text at all for
     * {@link #NO_OUTPUT_STALL_MINUTES} minutes is treated as hung. Distinct from the
     * active-runtime limit, which bounds model-turn time; this bounds the silent prefix,
     * and unlike the TUI stall break it does not require text that never arrived.
     */
    static boolean noOutputStallDue(long sinceMillis, int textLength) {
        if (textLength > 0) return false;
        return System.currentTimeMillis() - sinceMillis >= NO_OUTPUT_STALL_MINUTES * 60_000L;
    }

    /** Fires the no-output backstop: marks the stall, emits the notice, soft-interrupts the child. */
    private void stopForNoOutputStall(Process process) {
        stallInterrupted = true;
        stallNotice = "[subagent stopped: no output for " + NO_OUTPUT_STALL_MINUTES
                + " minutes — child treated as hung; no progress report was posted; salvage from "
                + "the transcript or output log]";
        emitLine(renderer.dim("  [no output for " + NO_OUTPUT_STALL_MINUTES
                + " minutes — stopping the agent]"));
        updateActivity(getAgentDisplayName() + ": interrupted at no-output stall");
        if (process != null && process.isAlive()) sendSigint(process);
    }

    private void printExternalToolOutput(String output) {
        if (output == null || output.isEmpty()) {
            return;
        }
        for (String line : output.split("\n", -1)) {
            if (!line.isEmpty()) {
                emitLine(renderer.dim("    " + line));
            }
        }
    }

    /**
     * Format a tool activity string for display. Provider-aware: extracts the most
     * useful summary from tool input based on the tool name.
     */
    private String formatToolActivity(String toolName, String input) {
        String summary = toolName;
        if (input != null && !input.isEmpty()) {
            // Extract a short preview from the tool input
            String preview = input.replaceAll("\\s+", " ").trim();
            if (preview.length() > 50) preview = preview.substring(0, 47) + "...";
            summary = toolName + ": " + preview;
        }
        return summary;
    }

    /**
     * Detect system prompt / tool listing noise that should not be rendered
     * as response text.
     */
    public static boolean isSystemPromptNoise(String text) {
        if (text == null || text.length() < 20) return false;
        if (text.contains("subordinate LLM in an enforcer-controlled chat")) return true;
        if (text.contains("Enforcer-Controlled Task")) return true;
        if (text.contains("Enforcer Rules") && text.contains("STOP_CMD:")) return true;
        if (text.contains("Enforcer Rules") && text.contains("BAN_CMD:")) return true;
        if (text.contains("Enforcer Rules") && text.contains("BAN_DIFF")) return true;
        if (text.contains("Produce the response now. Do not mention the enforcer")) return true;
        if (text.contains("enforcer rule wins for this task")) return true;
        if (text.contains("Enforcer Correction") && text.contains("blocked by the enforcer")) return true;
        if (text.matches("^\\s*(STOP_CMD|BAN_CMD|BAN_DIFF|BAN_DIFF_REGEX|BAN_TOOL|BAN|STOP):.*")) return true;
        if (countOccurrences(text, "mcp__") >= 2) return true;
        if (text.contains("mcp__") && text.contains("Tool Description")) return true;
        if (countOccurrences(text, "Tool Description") >= 2) return true;
        if (text.contains("available MCP tools") || text.contains("MCP tools from")) return true;
        if (text.contains("kompile server") && text.contains("Tool")) return true;
        // Category headers from MCP tool listing (garbled TUI output)
        String[] categoryHeaders = {"File I/O", "Agent Orchestration", "Knowledge", "Execution", "DevOps"};
        int categoryCount = 0;
        for (String header : categoryHeaders) {
            if (text.contains(header)) categoryCount++;
        }
        if (categoryCount >= 3) return true;
        int toolPatterns = 0;
        if (text.contains("Spawn a single subagent")) toolPatterns++;
        if (text.contains("Spawn multiple parallel subagent")) toolPatterns++;
        if (text.contains("Search conversation transcripts")) toolPatterns++;
        if (text.contains("Activate/deactivate tools")) toolPatterns++;
        if (text.contains("Fetch web page content")) toolPatterns++;
        if (text.contains("Search the web")) toolPatterns++;
        if (text.contains("Lock files for multi-agent editing")) toolPatterns++;
        if (toolPatterns >= 2) return true;
        return false;
    }

    private static int countOccurrences(String text, String pattern) {
        int count = 0, idx = 0;
        while ((idx = text.indexOf(pattern, idx)) >= 0) {
            count++;
            idx += pattern.length();
        }
        return count;
    }

    /** Emit all buffered response text, including an unfinished last line. Package-private for tests. */
    void flushPendingText(StringBuilder pendingText,
                                   TerminalRenderer.SpinnerHandle spinner,
                                   AtomicBoolean spinnerStopped) {
        if (pendingText.length() == 0) return;
        emitResponseText(pendingText.toString(), spinner, spinnerStopped);
        pendingText.setLength(0);
    }

    /**
     * Emit the complete lines of {@code pendingText} and keep its unfinished last line, which
     * the next newline, tool call or turn end flushes. A partial line longer than
     * {@link #MAX_PENDING_PARTIAL_LINE} is emitted anyway so a run-on paragraph still streams.
     */
    private void flushCompleteLines(StringBuilder pendingText,
                                    TerminalRenderer.SpinnerHandle spinner,
                                    AtomicBoolean spinnerStopped) {
        int end = pendingText.lastIndexOf("\n");
        if (end < 0) {
            if (pendingText.length() >= MAX_PENDING_PARTIAL_LINE) flushPendingText(pendingText, spinner, spinnerStopped);
            return;
        }
        String complete = pendingText.substring(0, end);
        pendingText.delete(0, end + 1);
        // Emitted even when empty: a lone newline is the blank line between paragraphs.
        emitResponseText(complete, spinner, spinnerStopped);
    }

    private void emitResponseText(String text, TerminalRenderer.SpinnerHandle spinner,
                                  AtomicBoolean spinnerStopped) {
        if (spinnerStopped.compareAndSet(false, true)) {
            spinner.stop();
            emitLine("");
        }
        String rendered = ascii.renderMarkdown(text);
        for (String rl : rendered.split("\n", -1)) {
            emitLine("  " + rl);
        }
        responseStreamed = true;
    }

    /**
     * Renders model reasoning in real time, dimmed and italic, with a one-time
     * "✻ thinking" header per reasoning burst. Reasoning never enters response
     * text ({@code fullText}) so metrics, history and monitors stay clean.
     */
    /**
     * Closes the current reasoning burst before ordinary output resumes:
     * emits any buffered partial line and clears the per-burst header.
     */
    private void flushThinkingBurst() {
        thinkingStream.flush();
    }

    private MonitorDecision evaluateRealtimeText(String chunk, String fullText) {
        if (monitorSoftInterrupt) return MonitorDecision.continueRun();
        RealtimeMonitor monitor = this.realtimeMonitor;
        if (monitor == null) {
            return MonitorDecision.continueRun();
        }
        try {
            MonitorDecision decision = monitor.onTextChunk(chunk, fullText);
            return decision != null ? decision : MonitorDecision.continueRun();
        } catch (RuntimeException e) {
            return MonitorDecision.continueRun();
        }
    }

    private MonitorDecision evaluateRealtimeToolUse(String toolName, String input) {
        if (monitorSoftInterrupt) return MonitorDecision.continueRun();
        RealtimeMonitor monitor = this.realtimeMonitor;
        if (monitor == null) {
            return MonitorDecision.continueRun();
        }
        try {
            MonitorDecision decision = monitor.onToolUse(toolName, input);
            return decision != null ? decision : MonitorDecision.continueRun();
        } catch (RuntimeException e) {
            return MonitorDecision.continueRun();
        }
    }

    private void interruptForMonitor(MonitorDecision decision) {
        String reason = decision.reason();
        if (reason == null || reason.isBlank()) {
            reason = "rule violation";
        }
        monitorInterruptReason = reason;
        monitorSoftInterrupt = true;
        currentToolName = null;
        updateActivity(getAgentDisplayName() + ": interrupted by enforcer");
        Process p = activeProcess;
        if (p != null && p.isAlive()) {
            // Soft interrupt: SIGINT first (graceful for agents that honor it), escalating to
            // SIGTERM/SIGKILL for agents that ignore SIGINT (e.g. opencode).
            sendSigint(p);
        }
    }

    /**
     * Send SIGINT to a process without escalating to SIGTERM/SIGKILL.
     * This tells the agent to stop generating and exit gracefully.
     */
    static final int SOFT_INTERRUPT_SIGINT_GRACE_MS = 300;
    static final int SOFT_INTERRUPT_SIGTERM_GRACE_MS = 200;

    /**
     * Soft, escalating interrupt for the real-time monitor. SIGINT first so agents that honor it
     * (e.g. claude, ~1ms) wind down gracefully; if the agent is still alive after a short grace,
     * escalate to SIGTERM and finally SIGKILL. Some agents (e.g. opencode) IGNORE SIGINT but stop
     * on SIGTERM, so a SIGINT-only interrupt would never stop them. {@link Process#waitFor(long,
     * TimeUnit)} returns the instant the process exits, so a cooperative agent is not delayed by
     * the grace windows.
     */
    private void sendSigint(Process process) {
        if (process == null || !process.isAlive()) return;
        try {
            boolean isUnix = !System.getProperty("os.name", "").toLowerCase().startsWith("win");
            if (isUnix) {
                escalatingUnixInterrupt(process, SOFT_INTERRUPT_SIGINT_GRACE_MS, SOFT_INTERRUPT_SIGTERM_GRACE_MS);
            } else {
                // Windows: no SIGINT for non-console processes — write Ctrl+C (ETX) to stdin, then
                // terminate if the agent does not stop within the grace window.
                OutputStream stdin = agentStdin;
                if (stdin != null) {
                    try {
                        stdin.write(3); // ETX (Ctrl+C)
                        stdin.flush();
                    } catch (IOException ignored) {}
                }
                if (!process.waitFor(SOFT_INTERRUPT_SIGINT_GRACE_MS, TimeUnit.MILLISECONDS)) {
                    process.destroy();
                }
            }
        } catch (Exception ignored) {}
    }

    /**
     * Escalating Unix interrupt: SIGINT → (sigintGraceMs) → SIGTERM → (sigtermGraceMs) → SIGKILL.
     * Returns the signal that stopped the process ("INT"/"TERM"/"KILL"), or "ALIVE" if it survived
     * all stages. Package-private for testing.
     */
    static String escalatingUnixInterrupt(Process process, int sigintGraceMs, int sigtermGraceMs) throws Exception {
        return new InterruptEscalation(sigintGraceMs, sigtermGraceMs, 1000, false).escalate(process);
    }

    // ========================================================================
    // Interactive input handling
    // ========================================================================

    private void handleInteractiveEvent(PassthroughStreamParser.PassthroughEvent event,
                                         TerminalRenderer.SpinnerHandle spinner,
                                         AtomicBoolean spinnerStopped) {
        if (spinnerStopped.compareAndSet(false, true)) {
            spinner.stop();
            emitLine("");
        }

        if (event instanceof PassthroughStreamParser.InteractiveQuestion iq) {
            handleInteractiveQuestion(iq);
        } else if (event instanceof PassthroughStreamParser.InteractiveApproval ia) {
            handleInteractiveApproval(ia);
        }
    }

    private void handleInteractiveQuestion(PassthroughStreamParser.InteractiveQuestion iq) {
        emitLine("");
        List<PassthroughStreamParser.QuestionOption> options = iq.options();

        StringBuilder body = new StringBuilder();
        if (iq.header() != null && !iq.header().isEmpty()) {
            body.append(BOLD).append(iq.header()).append(RESET).append("\n\n");
        }
        body.append(iq.question());
        if (!options.isEmpty()) {
            body.append("\n");
            for (int i = 0; i < options.size(); i++) {
                PassthroughStreamParser.QuestionOption opt = options.get(i);
                body.append("\n  ").append(CYAN).append(i + 1).append(".").append(RESET).append(" ")
                        .append(BOLD).append(opt.label()).append(RESET);
                if (opt.description() != null && !opt.description().isEmpty()) {
                    body.append(DIM).append(" \u2014 ").append(opt.description()).append(RESET);
                }
            }
            if (iq.freeformAllowed()) {
                body.append("\n\n").append(DIM).append("  Or type a custom answer").append(RESET);
            }
        }

        emitLine(ascii.panel("Agent Question", body.toString()));

        String response = readInput(options.isEmpty()
                ? "  answer> "
                : "  choice [1-" + options.size() + "]> ");

        if (response == null || response.isBlank()) return;

        String answer = response.trim();
        try {
            int idx = Integer.parseInt(answer);
            if (idx >= 1 && idx <= options.size()) {
                answer = options.get(idx - 1).label();
            }
        } catch (NumberFormatException ignored) {}

        writeToAgentStdin(answer, iq.callId(), iq.turnId(), iq.questionId());
        emitLine(renderer.dim("  \u2192 Sent: " + answer));
        emitLine("");
    }

    private void handleInteractiveApproval(PassthroughStreamParser.InteractiveApproval ia) {
        emitLine("");

        StringBuilder body = new StringBuilder();
        body.append("The agent wants to execute:\n\n");
        body.append("  ").append(BOLD).append(ia.command()).append(RESET).append("\n");
        if (ia.cwd() != null && !ia.cwd().isEmpty()) {
            body.append("  ").append(DIM).append("in ").append(ia.cwd()).append(RESET).append("\n");
        }
        if (ia.reason() != null && !ia.reason().isEmpty()) {
            body.append("\n  Reason: ").append(ia.reason()).append("\n");
        }

        List<String> decisions = ia.decisions();
        body.append("\n");
        for (int i = 0; i < decisions.size(); i++) {
            String d = decisions.get(i);
            String color = d.equalsIgnoreCase("approve") ? GREEN : YELLOW;
            body.append("  ").append(CYAN).append(i + 1).append(".").append(RESET).append(" ")
                    .append(color).append(d).append(RESET).append("\n");
        }

        emitLine(ascii.panel("Approval Required", body.toString()));

        String response = readInput("  decision [1-" + decisions.size() + "]> ");
        if (response == null || response.isBlank()) return;

        String decision = response.trim();
        try {
            int idx = Integer.parseInt(decision);
            if (idx >= 1 && idx <= decisions.size()) {
                decision = decisions.get(idx - 1);
            }
        } catch (NumberFormatException ignored) {}

        writeApprovalToAgentStdin(decision, ia.callId(), ia.turnId());
        String color = decision.equalsIgnoreCase("approve") ? GREEN : YELLOW;
        emitLine(color + "  \u2192 " + decision + RESET);
        emitLine("");
    }

    /**
     * Read user input via the configured input provider.
     */
    private String readInput(String prompt) {
        if (inputProvider != null) {
            return inputProvider.apply(prompt);
        }
        return null;
    }

    // ========================================================================
    // Agent stdin writing
    // ========================================================================

    private void writeToAgentStdin(String answer, String callId, String turnId, String questionId) {
        String agentLower = agent.toLowerCase();

        if (agentLower.contains("codex") && callId != null && !callId.isEmpty()) {
            String json;
            if (questionId != null && !questionId.isEmpty()) {
                json = String.format(
                        "{\"op\":{\"UserInputAnswer\":{\"user_input_answer\":\"%s\","
                                + "\"response\":{\"answers\":{\"%s\":{\"answers\":[\"%s\"]}}}}}}",
                        escapeJson(callId), escapeJson(questionId), escapeJson(answer));
            } else {
                json = String.format(
                        "{\"op\":{\"UserInputAnswer\":{\"user_input_answer\":\"%s\","
                                + "\"response\":{\"answers\":{\"q0\":{\"answers\":[\"%s\"]}}}}}}",
                        escapeJson(callId), escapeJson(answer));
            }
            writePlainToAgentStdin(json);
        } else {
            writePlainToAgentStdin(answer);
        }
    }

    private void writeApprovalToAgentStdin(String decision, String callId, String turnId) {
        String agentLower = agent.toLowerCase();

        if (agentLower.contains("codex") && callId != null && !callId.isEmpty()) {
            String json = String.format(
                    "{\"op\":{\"ExecApproval\":{\"id\":\"%s\",\"turn_id\":\"%s\",\"decision\":\"%s\"}}}",
                    escapeJson(callId), escapeJson(turnId != null ? turnId : ""),
                    escapeJson(decision.toLowerCase()));
            writePlainToAgentStdin(json);
        } else {
            writePlainToAgentStdin(decision.toLowerCase());
        }
    }

    private void writePlainToAgentStdin(String text) {
        OutputStream os = agentStdin;
        if (os == null) return;
        try {
            os.write((text + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (IOException e) {
            // Agent may have closed stdin
        }
    }

    /**
     * Write a line to the running agent subprocess's stdin.
     * Used to forward user text responses to the agent process.
     *
     * @param text the text to send (newline is appended automatically)
     * @return true if the text was sent, false if no agent process is active
     */
    public boolean sendToStdin(String text) {
        OutputStream os = agentStdin;
        if (os == null) return false;
        try {
            os.write((text + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Write raw bytes to the running agent subprocess's stdin.
     * Used to forward terminal escape sequences (e.g. Shift+Tab = ESC [ Z)
     * so the agent's own key handlers fire.
     *
     * @param data the raw bytes to send (no newline appended)
     * @return true if the data was sent, false if no agent process is active
     */
    public boolean sendRawToStdin(byte[] data) {
        OutputStream os = agentStdin;
        if (os == null) return false;
        try {
            os.write(data);
            os.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Check if an agent subprocess is currently running with an open stdin.
     */
    public boolean hasActiveProcess() {
        return agentStdin != null && activeProcess != null && activeProcess.isAlive();
    }

    // ========================================================================
    // Command building
    // ========================================================================

    private List<String> buildCommand(String binary, String message) {
        Path resolvedWorkingDir = Path.of(workingDir);
        AgentLaunchDefaults.Selection selection = AgentLaunchDefaults.resolve(
                agent, resolvedWorkingDir, modelOverride, thinkingOverride);
        boolean canResume = firstMessageSent && (!exactResumeRequired || agentSessionId != null);
        List<String> command = buildManagedCommand(agent, binary, message, canResume,
                agentSessionId, skipPermissions, resolvedWorkingDir, systemPromptManager,
                selection.model(), selection.thinking());
        // Every vendor's native sub-agent tools bypass the kompile MCP server, so a child
        // (depth >= 1) gets its vendor's control on the command line (SubagentContainment);
        // a vendor without one is never launched as a child.
        // A claude delegate whose launch carries Kompile's MCP server also loses the native
        // Bash/PowerShell tools, so its process work routes through mcp__kompile__process
        // (panel rows, durable output capture, wake-on-exit). Both guards share ONE flag.
        boolean child = SubagentContainment.isChild(extraEnvironment);
        if (child) {
            String refusal = SubagentContainment.refusal(agent);
            if (refusal != null) throw new IllegalStateException(refusal);
        }
        if (SubagentContainment.vendor(agent) == SubagentContainment.Vendor.CLAUDE) {
            boolean injected = injectedSettingsFile != null || managedLaunchConfig != null;
            List<String> disallowed = new ArrayList<>();
            if (child) {
                disallowed.addAll(SubagentDelegationGuard.CLAUDE_DISALLOWED);
            }
            disallowed.addAll(SubagentDelegationGuard.nativeShellGuard(injected));
            disallowed.addAll(SubagentDelegationGuard.messageToolGuard(injected));
            if (!disallowed.isEmpty()) {
                command = prependGlobalOptions(command, List.of("--disallowedTools="
                        + String.join(",", disallowed)));
            }
        } else if (child) {
            try {
                command = prependGlobalOptions(command, SubagentContainment.launchArguments(agent));
            } catch (IOException e) {
                throw new IllegalStateException("BLOCKED: could not prepare the subagent guard for '"
                        + agent + "', so it is not launched: " + e.getMessage(), e);
            }
        }
        // DeepSeek Harness has no verified command-line MCP override contract.
        return requiresManagedOneShot(agent)
                ? command
                : prependGlobalOptions(command, managedCommandPrefixArguments);
    }

    // ========================================================================
    // Antigravity (agy) over ACP
    // ========================================================================

    /**
     * agy (Antigravity) turns ride its Agent Client Protocol server ({@link AgyAcpSession}):
     * one long-lived {@code agy acp} process per runner, a {@code session/prompt} per turn.
     * The prompt travels inside a JSON-RPC frame on stdin, never argv, so a seeded
     * conversation of any size starts (no E2BIG).
     */
    public static boolean runsOnAcp(String agentName) {
        if (agentName == null) return false;
        String name = agentName.toLowerCase(Locale.ROOT);
        return name.contains("agy") || name.contains("antigravity");
    }

    /**
     * Ready the agy ACP session for a turn: the server for this runner's launch (permission
     * bypass, a child's guard workspace, the MCP launch environment), then the conversation
     * (resumed when this runner holds one, else fresh) on the selected model and thinking
     * level. Returns the session id.
     */
    private String openAgyAcp(String binary) throws AgyAcpSession.NotStartedException {
        boolean canResume = firstMessageSent && agentSessionId != null;
        String appDataDir = null;
        if (canResume) {
            appDataDir = resolvedAgyAppDataDir;
            if (appDataDir == null) {
                appDataDir = resolveAgyAppDataDir(agentSessionId);
                if (appDataDir != null && !AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR.equals(appDataDir)) {
                    resolvedAgyAppDataDir = appDataDir;
                }
            }
        }
        AgyAcpSession.Launch launch = buildAgyAcpLaunch(binary, appDataDir);
        AtomicReference<AgyAcpSession.NotStartedException> retryError = new AtomicReference<>();
        String sessionId = AgyAppDataDirSupport.openWithAppDataDirRetry(
                agyAcp, launch, canResume ? agentSessionId : null, requiredDir -> {
                    resolvedAgyAppDataDir = requiredDir;
                    try {
                        return buildAgyAcpLaunch(binary, requiredDir);
                    } catch (AgyAcpSession.NotStartedException e) {
                        retryError.set(e);
                        return null;
                    }
                });
        if (retryError.get() != null) {
            throw retryError.get();
        }
        if (canResume && !Objects.equals(agentSessionId, sessionId)) {
            throw new AgyAcpSession.NotStartedException("agy changed the exact resumed conversation id");
        }
        AgentLaunchDefaults.Selection selection = AgentLaunchDefaults.resolve(
                agent, Path.of(workingDir), modelOverride, thinkingOverride);
        agyAcp.selectOption("model", selection.model());
        agyAcp.selectOption("thought_level", selection.thinking());
        agentSessionId = sessionId;
        return sessionId;
    }

    private AgyAcpSession.Launch buildAgyAcpLaunch(String binary, String appDataDir)
            throws AgyAcpSession.NotStartedException {
        List<String> arguments = new ArrayList<>(AgyAcpSession.serverArguments(skipPermissions));
        Map<String, String> environment = new TreeMap<>();
        if (systemPromptManager != null) environment.putAll(systemPromptManager.getExtraEnv(agent));
        environment.putAll(extraEnvironment);
        Path launchConfig = mcpLaunchConfig();
        boolean nonDefaultAppDataDir = appDataDir != null && !appDataDir.isBlank()
                && !AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR.equals(appDataDir);
        if (nonDefaultAppDataDir && (injectTools || launchConfig != null)) {
            ensureAgyAppDataDirMcpInjected(appDataDir, environment);
        }
        List<AgyAcpSession.McpServer> mcpServers = new ArrayList<>();
        if (injectTools || launchConfig != null) {
            String cliLauncher = AgyKompileServer.installedLauncher();
            if (cliLauncher != null) {
                Map<String, String> serverEnv = new LinkedHashMap<>(McpToolInjection.agyServerEnvironment(
                        WorkflowSessionContext.workflowEnvironmentOf(extraEnvironment)));
                String toolSessionId = environment.get("KOMPILE_TOOL_SESSION_ID");
                if (toolSessionId != null && !toolSessionId.isBlank()) {
                    serverEnv.put("KOMPILE_TOOL_SESSION_ID", toolSessionId);
                }
                AgyAcpSession.McpServer kompileServer = AgyKompileServer.forSession(
                        cliLauncher, Path.of(workingDir), kompileUrl, serverEnv);
                if (kompileServer != null) {
                    mcpServers.add(kompileServer);
                }
            }
        }
        boolean kompileToolsAttached = launchConfig != null || !mcpServers.isEmpty();
        if (kompileToolsAttached) {
            try {
                // agy's file, shell, search and web tools redirect to Kompile's.
                arguments.addAll(AgyNativeToolGuard.launchArguments());
            } catch (IOException e) {
                throw new AgyAcpSession.NotStartedException("BLOCKED: could not prepare the guard that keeps '"
                        + agent + "' on Kompile's tools, so it is not launched: " + e.getMessage());
            }
        }
        if (SubagentContainment.isChild(extraEnvironment)) {
            String refusal = SubagentContainment.refusal(agent);
            if (refusal != null) throw new AgyAcpSession.NotStartedException(refusal);
            try {
                arguments.addAll(SubagentContainment.launchArguments(agent));
            } catch (IOException e) {
                throw new AgyAcpSession.NotStartedException("BLOCKED: could not prepare the subagent guard for '"
                        + agent + "', so it is not launched: " + e.getMessage());
            }
        }
        arguments.addAll(managedCommandPrefixArguments);
        if (nonDefaultAppDataDir) {
            arguments.add(AgyAppDataDirSupport.APP_DATA_DIR_FLAG);
            arguments.add(appDataDir);
        }
        Map<String, String> effectiveEnv = new HashMap<>(System.getenv());
        effectiveEnv.putAll(environment);
        String ownLogin = AgyAccountPolicy.launchLogin(effectiveEnv) == AgyAccountPolicy.Login.OWN_SIGN_IN
                ? "|" + AgyNativeLogin.resolveOwnLoginIdentity(
                        binary, AgyAccountPolicy.geminiDir(effectiveEnv),
                        !environment.containsKey("GEMINI_HOME"))
                : "";
        String identity = String.join("\u0000", arguments) + ownLogin + "|" + environment + "|" + launchConfig
                + "|mcp=" + mcpServers;
        AgyAcpSession.Launch launch = new AgyAcpSession.Launch(binary, arguments, Path.of(workingDir), env -> {
            env.put("GEMINI_CLI_TRUST_WORKSPACE", "true");
            env.putAll(environment);
            McpToolInjection.applyLaunchEnvironment(env, launchConfig);
            applyChildContainment(env);
            return List.of();
        }, identity, skipPermissions, mcpServers);
        // agy connects the Kompile server in the background; a new server's first turn waits for it.
        if (kompileToolsAttached) launch = launch.awaitingKompileTools();
        return launch;
    }

    private void ensureAgyAppDataDirMcpInjected(String appDataDir, Map<String, String> environment) {
        if (injectedAgyAppDataConfig != null) {
            return;
        }
        try {
            injectedAgyAppDataConfig = McpToolInjection.injectAgyAppDataDir(appDataDir, environment);
        } catch (IOException e) {
            McpDiagnostics.log("[MCP] Warning: could not inject Antigravity app-data-dir MCP config ("
                    + appDataDir + "): " + e.getMessage());
        }
    }

    /** Resolve the owning Antigravity relative app data dir (e.g. {@code antigravity} for Desktop). */
    protected String resolveAgyAppDataDir(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        return new AgyAdapter().resolveAppDataDir(sessionId).orElse(null);
    }

    /** {@link #runHeadless} on agy's ACP server: the same events, exit codes and resume contract. */
    private NativeResult runHeadlessOnAcp(String binary, String prompt, long timeoutMs,
                                          Consumer<PassthroughStreamParser.PassthroughEvent> events) {
        containmentNotice = null;
        boolean childLaunch = SubagentContainment.isChild(extraEnvironment);
        cancelSignal.set(false);
        try {
            reinjectMissingLaunchConfig();
            String sessionId = openAgyAcp(binary);
            events.accept(new PassthroughStreamParser.SessionInit(sessionId));
            agyAcp.setRawLineObserver(childLaunch
                    ? line -> failOnContainment(SubagentContainment.violationInLine(agent, line)) : null);
            agyAcp.prompt(prompt, acpEvent -> {
                PassthroughStreamParser.PassthroughEvent event = AgyAcpEvents.toPassthrough(acpEvent);
                if (childLaunch && event instanceof PassthroughStreamParser.ToolUse use) {
                    failOnContainment(SubagentContainment.violation(agent, use.name()));
                }
                events.accept(event);
            }, cancelSignal::get, timeoutMs > 0 ? timeoutMs : 0L);
            firstMessageSent = true;
            return new NativeResult(0, null, agentSessionId);
        } catch (AgyAcpSession.TurnFailedException e) {
            String notice = containmentNotice;
            boolean cancelled = e.kind() == AgyAcpSession.TurnFailedException.Kind.CANCELLED
                    && cancelSignal.get() && notice == null;
            return new NativeResult(cancelled ? 130 : 1, notice != null ? notice : e.getMessage(), agentSessionId);
        } catch (AgyAcpSession.NotStartedException e) {
            return new NativeResult(1, e.getMessage(), agentSessionId);
        } catch (RuntimeException e) {
            return new NativeResult(1, "Could not run native agent: " + e.getMessage(), agentSessionId);
        } finally {
            agyAcp.setRawLineObserver(null);
        }
    }

    /**
     * One rendered {@link #runMessage} turn on agy's ACP server. Events go through
     * {@link #processEvent} exactly like a parsed stream line, so rendering, history,
     * metrics and the native-delegation stop are the shared ones. A cancel, an enforcer
     * interrupt, a containment stop or the no-output backstop sends {@code session/cancel}.
     */
    private void runAcpTurn(String binary, String message, StringBuilder fullText, List<String> toolCalls,
                            ChatSessionMetrics metrics, ChatHistory history,
                            TerminalRenderer.SpinnerHandle spinner, AtomicBoolean spinnerStopped,
                            StringBuilder pendingText) throws Exception {
        String sessionId = openAgyAcp(binary);
        processEvent(new PassthroughStreamParser.SessionInit(sessionId), fullText, toolCalls, metrics,
                history, spinner, spinnerStopped, pendingText);
        boolean child = SubagentContainment.isChild(extraEnvironment);
        ModelUsageScope.Handle usageScope = ModelUsageScope.current();
        agyAcp.setRawLineObserver(line -> {
            lastOutputTime.set(System.currentTimeMillis());
            if (child) stopForContainment(SubagentContainment.violationInLine(agent, line));
        });
        try {
            // No time limit and no no-output stop: the turn ends when agy ends it, the run is
            // cancelled or interrupted, or agy exits (which ends the turn on its own).
            agyAcp.prompt(message, event -> ModelUsageScope.bind(usageScope, () -> processEvent(
                            AgyAcpEvents.toPassthrough(event), fullText, toolCalls, metrics, history, spinner,
                            spinnerStopped, pendingText)).run(),
                    () -> cancelSignal.get() || monitorSoftInterrupt || blockingNotice != null, 0L);
        } catch (AgyAcpSession.TurnFailedException e) {
            boolean stopped = cancelSignal.get() || monitorSoftInterrupt || blockingNotice != null;
            if (!stopped) throw new IllegalStateException(e.getMessage(), e);
        } finally {
            agyAcp.setRawLineObserver(null);
            thinkingStream.flush();
            flushPendingText(pendingText, spinner, spinnerStopped);
        }
    }

    /**
     * Insert provider-global options immediately after the executable and before its subcommand.
     * Codex requires invocation-level {@code -c} overrides in this position for both
     * {@code exec} and {@code exec resume}.
     */
    public static List<String> prependGlobalOptions(List<String> command, List<String> globalOptions) {
        if (command == null || command.isEmpty() || globalOptions == null || globalOptions.isEmpty()) {
            return command;
        }
        List<String> result = new ArrayList<>(command.size() + globalOptions.size());
        result.add(command.get(0));
        result.addAll(globalOptions);
        result.addAll(command.subList(1, command.size()));
        return result;
    }

    /**
     * Build the same provider-aware one-shot command used by managed terminals.
     * MCP subagents use this too so Codex/OpenCode/Gemini/Qwen receive the same
     * prompt flags, JSON output mode, permission bypass flags, and system-prompt
     * arguments as the interactive managed UI path. agy has no per-turn command:
     * its turns ride the ACP server ({@link #runsOnAcp}).
     */
    public static List<String> buildManagedCommand(String agentName, String binary, String message,
                                                   boolean firstMessageSent, String agentSessionId,
                                                   boolean skipPermissions, Path workingDir,
                                                   SystemPromptManager systemPromptManager) {
        return buildManagedCommand(agentName, binary, message, firstMessageSent, agentSessionId,
                skipPermissions, workingDir, systemPromptManager, null, null);
    }

    public static List<String> buildManagedCommand(String agentName, String binary, String message,
                                                   boolean firstMessageSent, String agentSessionId,
                                                   boolean skipPermissions, Path workingDir,
                                                   SystemPromptManager systemPromptManager,
                                                   String model, String thinking) {
        List<String> cmd = new ArrayList<>();
        cmd.add(binary);

        String agent = agentName != null ? agentName : "";
        String name = agent.toLowerCase();
        Path resolvedWorkingDir = workingDir != null ? workingDir : Path.of(".");

        if (requiresManagedOneShot(name)) {
            // Official developer-preview contract: one fresh persisted session,
            // final answer on stdout, reasoning/errors on stderr, then exit.
            cmd.add("--profile");
            cmd.add("headless");
            cmd.add(message);
        } else if (runsOnAcp(name)) {
            // No per-turn agy command exists: agy's turns are session/prompt calls on its
            // ACP server (AgyAcpSession). Building one would bypass that transport.
            throw new IllegalStateException("agy turns ride its ACP server (agy acp), not a per-turn command");
        } else if (name.contains("claude")) {
            cmd.addAll(AgentLaunchDefaults.commandArguments(
                    agent, model, thinking, AgentLaunchDefaults.LaunchMode.MANAGED));
            cmd.add("-p");
            cmd.add(message);
            cmd.add("--output-format");
            cmd.add("stream-json");
            cmd.add("--verbose");
            // Stream content_block_delta events (text + thinking) as they are
            // generated instead of waiting for each assistant message to complete.
            cmd.add("--include-partial-messages");
            AgentFlagOverrides.addPermissionBypassFlags(cmd, agent, skipPermissions, resolvedWorkingDir);
            if (firstMessageSent) {
                if (agentSessionId != null) {
                    cmd.add("--resume");
                    cmd.add(agentSessionId);
                } else {
                    cmd.add("--continue");
                }
            }
        } else if (name.contains("codex")) {
            // Codex model/config overrides are global and must precede the exec subcommand.
            cmd.addAll(AgentLaunchDefaults.commandArguments(
                    agent, model, thinking, AgentLaunchDefaults.LaunchMode.MANAGED));
            if (firstMessageSent) {
                cmd.add("exec");
                cmd.add("resume");
                if (agentSessionId != null) {
                    cmd.add(agentSessionId);
                } else {
                    cmd.add("--last");
                }
                cmd.add("--json");
                AgentFlagOverrides.addPermissionBypassFlags(cmd, agent, skipPermissions, resolvedWorkingDir);
                cmd.add(message);
            } else {
                cmd.add("exec");
                cmd.add("--json");
                AgentFlagOverrides.addPermissionBypassFlags(cmd, agent, skipPermissions, resolvedWorkingDir);
                cmd.add(message);
            }
        } else if (name.contains("gemini")) {
            cmd.addAll(AgentLaunchDefaults.commandArguments(
                    agent, model, thinking, AgentLaunchDefaults.LaunchMode.MANAGED));
            cmd.add("-p");
            cmd.add(message);
            cmd.add("-o");
            cmd.add("stream-json");
            AgentFlagOverrides.addPermissionBypassFlags(cmd, agent, skipPermissions, resolvedWorkingDir);
            if (firstMessageSent && agentSessionId != null) {
                cmd.add("--resume");
                cmd.add(agentSessionId);
            }
        } else if (name.contains("qwen")) {
            cmd.addAll(AgentLaunchDefaults.commandArguments(
                    agent, model, thinking, AgentLaunchDefaults.LaunchMode.MANAGED));
            cmd.add("-o");
            cmd.add("stream-json");
            AgentFlagOverrides.addPermissionBypassFlags(cmd, agent, skipPermissions, resolvedWorkingDir);
            if (firstMessageSent && agentSessionId != null) {
                cmd.add("--resume");
                cmd.add(agentSessionId);
            }
            cmd.add(message);
        } else if (name.contains("opencode")) {
            // Structured JSON output mode: "opencode run --format json [--session <id>] <message>"
            // This produces machine-readable JSON events identical to Claude/Gemini stream-json.
            cmd.add("run");
            cmd.addAll(AgentLaunchDefaults.commandArguments(
                    agent, model, thinking, AgentLaunchDefaults.LaunchMode.MANAGED));
            cmd.add("--format");
            cmd.add("json");
            AgentFlagOverrides.addPermissionBypassFlags(cmd, agent, skipPermissions, resolvedWorkingDir);
            if (firstMessageSent && agentSessionId != null) {
                cmd.add("--session");
                cmd.add(agentSessionId);
            }
            cmd.add(message);
        } else if (name.contains("pi")) {
            cmd.addAll(AgentLaunchDefaults.commandArguments(
                    agent, model, thinking, AgentLaunchDefaults.LaunchMode.MANAGED));
            cmd.add("--mode");
            cmd.add("json");
            cmd.add("-p");
            cmd.add(message);
            AgentFlagOverrides.addPermissionBypassFlags(cmd, agent, skipPermissions, resolvedWorkingDir);
            if (firstMessageSent && agentSessionId != null) {
                cmd.add("--session");
                cmd.add(agentSessionId);
            }
        } else {
            cmd.addAll(AgentLaunchDefaults.commandArguments(
                    agent, model, thinking, AgentLaunchDefaults.LaunchMode.MANAGED));
            cmd.add("-p");
            cmd.add(message);
        }

        if (systemPromptManager != null) {
            cmd.addAll(systemPromptManager.getExtraArgs(agent));
        }

        // Skills are installed into native command infrastructure (not CLI flags)
        // via installSkills() called from injectSkills() — no extra args needed here.

        return cmd;
    }

    // ========================================================================
    // Follow-up question detection
    // ========================================================================

    /**
     * Check if the agent's response ends with a question.
     * Returns the user's follow-up input, or null.
     */
    public String promptIfQuestion(String agentText) {
        if (agentText == null || agentText.isBlank()) return null;

        String[] lines = agentText.strip().split("\n");
        String lastLine = "";
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].isBlank()) {
                lastLine = lines[i].strip();
                break;
            }
        }

        if (!lastLine.contains("?")) return null;

        List<String> options = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.strip();
            if (trimmed.matches("^\\d+\\.\\s+.+")) {
                options.add(trimmed.replaceFirst("^\\d+\\.\\s+", ""));
            }
        }

        emitLine("");
        if (!options.isEmpty()) {
            String response = readInput("  choice [1-" + options.size() + "]> ");
            if (response == null || response.isBlank()) return null;
            try {
                int idx = Integer.parseInt(response.trim());
                if (idx >= 1 && idx <= options.size()) {
                    return options.get(idx - 1);
                }
            } catch (NumberFormatException ignored) {}
            return response.trim();
        } else {
            String response = readInput("  answer> ");
            if (response == null || response.isBlank()) return null;
            return response.trim();
        }
    }

    // ========================================================================
    // PTY wrapper
    // ========================================================================

    private static List<String> wrapWithPty(List<String> cmd) {
        return ScriptPtyProvider.INSTANCE.wrap(cmd);
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private static boolean isStructuredAgent(String agentLower) {
        return agentLower.contains("claude")
                || agentLower.contains("gemini") || agentLower.contains("qwen")
                || agentLower.contains("codex") || agentLower.contains("pi")
                || agentLower.contains("opencode")
                || agentLower.contains("agy") || agentLower.contains("antigravity");
    }

    private List<PassthroughStreamParser.PassthroughEvent> parseAgentLineMulti(String agentLower, String line) {
        if (agentLower.contains("agy") || agentLower.contains("antigravity")) {
            return parser.parseAgyLineMulti(line);
        } else if (agentLower.contains("claude")) {
            return parser.parseClaudeLineMulti(line);
        } else if (agentLower.contains("gemini") || agentLower.contains("qwen")) {
            PassthroughStreamParser.PassthroughEvent e = parser.parseGeminiLine(line);
            return e != null ? List.of(e) : List.of();
        } else if (agentLower.contains("codex")) {
            PassthroughStreamParser.PassthroughEvent e = parser.parseCodexLine(line);
            return e != null ? List.of(e) : List.of();
        } else if (agentLower.contains("pi")) {
            return parser.parsePiLineMulti(line);
        } else if (agentLower.contains("opencode")) {
            return parser.parseOpenCodeLineMulti(line);
        }
        return List.of();
    }

    private void inspectBlockingNotice(String line, Process process) {
        if (blockingNotice != null) return;
        String notice = blockingNoticeFor(agent, line);
        if (notice != null) {
            blockingNotice = notice;
            cancelSignal.set(true);
            killProcess(process);
        }
    }

    /**
     * Classifies one line of agent output as a quota, authentication or availability failure
     * and returns the notice to stop the agent with, or {@code null}. A structured agent streams
     * JSON events whose payloads carry tool output, file contents and session metadata (Claude
     * Code's init event has {@code analytics_disabled}), so only an event that reports an error
     * is classified, by its error text. Plain-text lines are the CLI's own diagnostics.
     */
    static String blockingNoticeFor(String agent, String line) {
        if (line == null || line.isBlank()) return null;
        String evidence = stripAnsi(line).strip();
        if (evidence.startsWith("{") && isStructuredAgent(agent.toLowerCase(Locale.ROOT))) {
            evidence = structuredErrorText(evidence);
            if (evidence == null) return null;
        }
        String lower = evidence.toLowerCase(Locale.ROOT);
        String notice = null;
        if (lower.contains("usage limit") || lower.contains("weekly limit")
                || lower.contains("monthly limit") || lower.contains("quota exceeded")
                || lower.contains("rate limit") || lower.contains("out of credits")
                || lower.contains("too many requests") || lower.contains("hit your limit")) {
            notice = "usage limit or quota reached";
        } else if (lower.contains("not authenticated") || lower.contains("not logged in")
                || lower.contains("authentication required") || lower.contains("login required")) {
            notice = "agent authentication is required";
        } else if (lower.contains("disabled") || lower.contains("unsupported")
                || lower.contains("command not found") || lower.contains("permission denied")) {
            notice = "agent is disabled or unavailable";
        }
        return notice == null ? null : notice + " (" + evidence + ")";
    }

    /**
     * Returns the error text of a structured event that reports a failure (Claude's
     * {@code is_error} result, a {@code type:"error"} event other than a Gemini warning, Codex's
     * {@code turn.failed}, a {@code status:"error"} result, a Pi message that stopped on an error,
     * a Pi retry that gave up), or {@code null} for any other line.
     */
    private static String structuredErrorText(String json) {
        JsonNode node;
        try {
            node = JsonUtils.standardMapper().readTree(json);
        } catch (IOException e) {
            return null;
        }
        if (node == null || !node.isObject()) return null;
        String type = node.path("type").asText("");
        JsonNode piMessage = node.path("message");
        if ("error".equals(piMessage.path("stopReason").asText(""))) {
            return piMessage.path("errorMessage").asText("");
        }
        if ("auto_retry_end".equals(type)) {
            return node.path("success").asBoolean(true) ? null : node.path("finalError").asText("");
        }
        boolean error = node.path("is_error").asBoolean(false)
                || ("error".equals(type) && !"warning".equals(node.path("severity").asText("")))
                || type.endsWith(".failed") || "error".equals(node.path("status").asText(""));
        if (!error) return null;
        StringJoiner text = new StringJoiner(" ");
        for (String field : List.of("result", "message", "error")) {
            JsonNode value = node.path(field);
            if (value.isTextual()) {
                text.add(value.asText());
            } else if (value.isObject()) {
                JsonNode message = value.path("message").isTextual()
                        ? value.path("message") : value.path("data").path("message");
                text.add(message.isTextual() ? message.asText() : value.toString());
            }
        }
        return text.toString();
    }

    private void killProcess(Process process) {
        if (process == null || !process.isAlive()) return;
        try {
            boolean isUnix = !System.getProperty("os.name", "").toLowerCase().startsWith("win");
            if (isUnix) {
                InterruptEscalation.hardSingle().escalate(process);
            } else {
                process.destroyForcibly();
            }
        } catch (Exception e) {
            process.destroyForcibly();
        }
    }

    private static void inheritEnv(Map<String, String> env, String... keys) {
        for (String key : keys) {
            String val = System.getenv(key);
            if (val != null) env.put(key, val);
        }
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    static String stripAnsi(String s) {
        return AnsiConstants.stripAnsi(s);
    }

}
