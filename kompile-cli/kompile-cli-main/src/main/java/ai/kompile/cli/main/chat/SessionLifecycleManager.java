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

import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.AgenticChatLoop;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.TaskTool;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tui.KompileTui;

import ai.kompile.cli.main.chat.tools.ResumeTool;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Manages session lifecycle: restore, summary, mode switching, passthrough/resume tools.
 * Extracted from ChatRepl to reduce its size.
 */
public class SessionLifecycleManager {

    private static final long ACTIVITY_TOUCH_INTERVAL_MILLIS = 1_000L;

    private final ChatRepl repl;
    private final String sessionId;
    private final boolean localMode;
    private final ChatHistory chatHistory;
    private final ChatSessionMetrics sessionMetrics;
    private final TerminalRenderer renderer;
    private final AsciiRenderer ascii;
    private final AgenticChatLoop agenticLoop;
    private final AgentRegistry agentRegistry;
    private final ToolRegistry toolRegistry;
    private volatile long lastActivityTouchMillis;

    public SessionLifecycleManager(
            ChatRepl repl,
            String sessionId,
            boolean localMode,
            ChatHistory chatHistory,
            ChatSessionMetrics sessionMetrics,
            TerminalRenderer renderer,
            AsciiRenderer ascii,
            AgenticChatLoop agenticLoop,
            AgentRegistry agentRegistry,
            ToolRegistry toolRegistry) {
        this.repl = repl;
        this.sessionId = sessionId;
        this.localMode = localMode;
        this.chatHistory = chatHistory;
        this.sessionMetrics = sessionMetrics;
        this.renderer = renderer;
        this.ascii = ascii;
        this.agenticLoop = agenticLoop;
        this.agentRegistry = agentRegistry;
        this.toolRegistry = toolRegistry;
    }

    // ========================================================================
    // Session registry tracking (crash recovery)
    // ========================================================================

    /**
     * Track this session in the persistent session registry so that
     * {@code kompile resume-all} (and the {@code resume} tool's
     * {@code recent}/{@code resume_all} actions) can restore it after a crash.
     * <p>
     * A live entry carries a real PID; a crashed session is detected as a
     * {@code running} entry whose PID is gone ({@link SessionRegistry#refreshStatuses()}).
     * Failures are non-fatal — registry tracking must never break chat startup.
     */
    public void registerSession() {
        try {
            SessionRegistry registry = SessionRegistry.load();
            String trackedAgent = repl != null ? repl.getAgentName() : null;
            if (trackedAgent == null || trackedAgent.isBlank()) {
                trackedAgent = "kompile";
            }
            registry.register(
                    sessionId,
                    trackedAgent,
                    workingDirectoryForRegistry(),
                    localMode ? "local" : "server",
                    ProcessHandle.current().pid());
        } catch (Exception e) {
            System.err.println("Warning: Could not track session in registry: " + e.getMessage());
        }
    }

    /**
     * Mirror the session title into the registry when it is first set, so
     * resume listings can show a human-readable label instead of a bare UUID.
     */
    void syncSessionTitle(String title) {
        if (title == null || title.isBlank()) return;
        try {
            SessionRegistry registry = SessionRegistry.load();
            registry.setTitle(sessionId, title);
        } catch (Exception ignored) {
            // Best-effort — title sync must never break the REPL.
        }
    }

    /**
     * Record recent activity in the session registry (throttled to at most once
     * per minute) so long-running sessions that later crash or reboot still
     * carry an accurate {@code lastActiveAt} timestamp for {@code resume-all}.
     */
    void touchSessionActivity() {
        long now = System.currentTimeMillis();
        if (now - lastActivityTouchMillis < ACTIVITY_TOUCH_INTERVAL_MILLIS) {
            return;
        }
        lastActivityTouchMillis = now;
        try {
            SessionRegistry.load().touchActivity(sessionId, ProcessHandle.current().pid());
        } catch (Exception ignored) {
            // Best-effort — activity heartbeat must never break the REPL.
        }
    }

    /**
     * Mark this session exited in the registry. Called from the REPL's clean
     * shutdown path; a crashed session leaves its entry {@code running} and is
     * detected later via dead-PID refresh.
     */
    void markSessionExited() {
        try {
            SessionRegistry registry = SessionRegistry.load();
            registry.markExited(sessionId, ProcessHandle.current().pid());
        } catch (Exception ignored) {
            // Best-effort — exit marking must never break shutdown.
        }
    }

    private String workingDirectoryForRegistry() {
        if (repl != null && repl.getWorkingDirectory() != null) {
            return repl.getWorkingDirectory().toAbsolutePath().normalize().toString();
        }
        return Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().toString();
    }

    // ========================================================================
    // Session restore
    // ========================================================================

    private static final String RESUME_LOADING_BLOCK_KEY = "__session_restore_loading__";

    /**
     * Restore a previous conversation session by replaying transcript turns
     * into the DirectLlmClient history (local mode) or printing the transcript (server mode).
     */
    public void restoreSession() {
        restoreSession(System.out::println);
    }

    /**
     * Restore a previous conversation into the managed TUI: show a single
     * {@code Loading...} indicator while reading/rendering turns and restoring
     * model context, then replace it with the complete transcript in one paint
     * instead of streaming intermediate frames line by line.
     */
    public void restoreSession(KompileTui tui) {
        if (tui == null) {
            restoreSession(System.out::println);
            return;
        }
        if (!ChatHistory.exists(sessionId)) return;

        tui.showTransientTranscriptStatus(RESUME_LOADING_BLOCK_KEY, renderer.dim("  Loading..."));
        List<String> lines = new ArrayList<>();
        boolean committed = false;
        try {
            if (collectRestoredSessionLines(lines)) {
                tui.replaceMainTranscriptBlockWithLines(RESUME_LOADING_BLOCK_KEY, lines);
                committed = true;
            }
        } finally {
            if (!committed) {
                tui.removeMainTranscriptBlock(RESUME_LOADING_BLOCK_KEY);
            }
        }
    }

    /**
     * Restore a previous conversation and send every display line through the
     * supplied output sink.
     */
    public void restoreSession(Consumer<String> output) {
        if (!ChatHistory.exists(sessionId)) return;

        Consumer<String> sink = output != null ? output : ignored -> { };
        List<String> lines = new ArrayList<>();
        if (collectRestoredSessionLines(lines)) {
            lines.forEach(sink);
        }
    }

    private boolean collectRestoredSessionLines(List<String> out) {
        try {
            ChatHistory history = new ChatHistory(sessionId);
            List<ChatHistory.Turn> turns = history.readTurns();

            if (turns.isEmpty()) return false;

            // A non-empty transcript means this is a continuation in a fresh CLI runtime.
            // Make that process boundary visible to the model on the first outbound turn;
            // the ReminderManager consumes the notice once and never persists it.
            if (repl != null && repl.getReminderManager() != null) {
                repl.getReminderManager().scheduleSessionResumeReminder();
            }

            // Render parsed turns rather than replaying the physical transcript file.
            // The file contains role prefixes and metadata for persistence; displaying
            // those raw lines makes resumed markdown look like literal inline code and
            // bypasses the TUI's normal role/markdown presentation.
            renderRestoredTurns(turns, out::add);

            // In local mode, replay turns into the DirectLlmClient
            if (localMode && agenticLoop != null) {
                agenticLoop.restoreHistory(turns);
                out.add(renderer.dim("  Restored " + turns.size() + " turns to context."));
            }

            // Validate and report subagent availability on resume
            validateAndReportSubagentAvailability(out::add);
            return true;
        } catch (Exception e) {
            System.err.println("Warning: Could not restore session: " + e.getMessage());
            return false;
        }
    }

    private void renderRestoredTurns(List<ChatHistory.Turn> turns, Consumer<String> sink) {
        sink.accept("");
        sink.accept(renderer.dim("─── previous conversation (" + turns.size() + " turns) ───"));
        for (ChatHistory.Turn turn : turns) {
            String role = turn.role() == null
                    ? "assistant"
                    : turn.role().trim().toLowerCase(Locale.ROOT);
            String label = switch (role) {
                case "user" -> renderer.cyan("You:");
                case "assistant" -> renderer.green("Assistant:");
                case "system" -> renderer.dim("System:");
                case "tool", "tool_result" -> renderer.yellow("Tool:");
                default -> renderer.dim(role + ":");
            };
            String stamp = renderer.renderMessageTimestamp(turn.timestamp());
            sink.accept(stamp.isEmpty() ? label : label + " " + stamp);

            String content = turn.content();
            if (content != null && !content.isBlank()) {
                String rendered = ascii.renderMarkdown(content);
                for (String line : rendered.split("\\n", -1)) {
                    sink.accept("  " + line);
                }
            }
            sink.accept("");
        }
        sink.accept(renderer.dim("─── end of previous conversation (" + turns.size() + " turns) ───"));
        sink.accept("");
    }

    /**
     * Validate that subagent delegation is properly configured and report
     * availability to the user when resuming a session.
     */
    public void validateAndReportSubagentAvailability() {
        validateAndReportSubagentAvailability(System.out::println);
    }

    private void validateAndReportSubagentAvailability(Consumer<String> output) {
        Consumer<String> sink = output != null ? output : ignored -> { };
        try {
            // Check if TaskTool is registered
            CliTool taskTool = toolRegistry.get("task");
            if (taskTool == null) {
                sink.accept(renderer.warn("  ⚠ Subagent delegation (task tool) not available"));
                return;
            }

            // Validate TaskTool health
            if (taskTool instanceof TaskTool) {
                TaskTool task = (TaskTool) taskTool;
                if (!task.isHealthy()) {
                    sink.accept(renderer.warn("  ⚠ Subagent delegation tool is not properly configured"));
                    return;
                }
            }

            // Check subagent registry health
            if (!agentRegistry.isSubagentDelegationHealthy()) {
                sink.accept(renderer.warn("  ⚠ Subagent registry may not be properly configured"));
            }

            // Report subagent availability
            String summary = agentRegistry.getSubagentSummary();
            sink.accept(renderer.dim("  ✓ Subagent delegation enabled: " + summary));

        } catch (Exception e) {
            // Non-fatal - subagents are optional, but log the issue
            sink.accept(renderer.dim("  ⚠ Subagent validation skipped: " + e.getMessage()));
        }
    }

    // ========================================================================
    // Session summary
    // ========================================================================

    /** Prints live session statistics without changing registry lifecycle state. */
    public void printSessionSummary() {
        printSessionSummary(true, false);
    }

    /** Prints the final summary and marks the current process-owned row exited. */
    void printSessionSummary(boolean includeResumeCommand) {
        printSessionSummary(includeResumeCommand, true);
    }

    private void printSessionSummary(boolean includeResumeCommand, boolean endingSession) {
        Duration duration = sessionMetrics.getSessionDuration();
        StringBuilder body = new StringBuilder();

        // Session info
        body.append(renderer.bold("Session")).append("\n");
        body.append("  ID:        ").append(sessionId).append("\n");
        body.append("  Duration:  ").append(sessionMetrics.formatDuration(duration)).append("\n");
        ChatConfig chatConfig = repl.getChatConfig();
        if (localMode && chatConfig != null) {
            body.append("  Provider:  ").append(chatConfig.getProvider()).append("/").append(chatConfig.getModel()).append("\n");
        }
        body.append("  Agent:     ").append(localMode ? repl.getLocalAgentName() : repl.getAgentName());
        if (localMode) body.append(" (local)");
        body.append("\n");
        body.append("  RAG:       ").append(repl.isRagEnabled() ? "enabled" : "disabled").append("\n");

        // Conversation
        body.append("\n").append(renderer.bold("Conversation")).append("\n");
        body.append("  Turns:     ").append(sessionMetrics.getUserTurns()).append(" user, ")
            .append(sessionMetrics.getAssistantTurns()).append(" assistant");
        if (sessionMetrics.getUserTurns() + sessionMetrics.getAssistantTurns() > 0) {
            body.append(" (").append(sessionMetrics.getTotalTurns()).append(" total)");
        }
        body.append("\n");

        if (sessionMetrics.getApiCalls() > 0) {
            body.append("  API calls: ").append(sessionMetrics.getApiCalls()).append("\n");
            body.append("  Avg time:  ").append(Math.round(sessionMetrics.getAvgResponseTimeMs())).append("ms per response\n");
        }

        // Tokens
        body.append("\n").append(renderer.bold("Tokens")).append("\n");
        if (sessionMetrics.hasActualTokenCounts()) {
            body.append("  Input:     ").append(formatNumber(sessionMetrics.getInputTokens())).append("\n");
            body.append("  Output:    ").append(formatNumber(sessionMetrics.getOutputTokens())).append("\n");
            body.append("  Total:     ").append(formatNumber(sessionMetrics.getTotalTokens())).append("\n");
            if (sessionMetrics.getCacheReadTokens() > 0) {
                body.append("  Cache hit: ").append(formatNumber(sessionMetrics.getCacheReadTokens())).append("\n");
            }
            if (sessionMetrics.getCacheCreationTokens() > 0) {
                body.append("  Cache new: ").append(formatNumber(sessionMetrics.getCacheCreationTokens())).append("\n");
            }
        } else {
            long estInput = sessionMetrics.getEstimatedInputTokens();
            long estOutput = sessionMetrics.getEstimatedOutputTokens();
            body.append("  ~Input:    ").append(formatNumber(estInput)).append(" (estimated)\n");
            body.append("  ~Output:   ").append(formatNumber(estOutput)).append(" (estimated)\n");
            body.append("  ~Total:    ").append(formatNumber(estInput + estOutput)).append(" (estimated)\n");
        }

        // Tools
        if (sessionMetrics.getTotalToolCalls() > 0) {
            body.append("\n").append(renderer.bold("Tools")).append("\n");
            body.append("  Total:     ").append(sessionMetrics.getTotalToolCalls()).append(" calls");
            if (sessionMetrics.getTotalToolErrors() > 0) {
                body.append(" (").append(sessionMetrics.getTotalToolErrors()).append(" errors)");
            }
            if (sessionMetrics.getTotalToolDurationMs() > 0) {
                body.append(" · ").append(TerminalRenderer.formatToolDuration(sessionMetrics.getTotalToolDurationMs()));
            }
            body.append("\n");
            if (sessionMetrics.getToolPayloadTokensMeasured() > 0 || sessionMetrics.getToolPayloadUnmeasuredCount() > 0) {
                body.append("  Payload:   ").append(formatNumber(sessionMetrics.getToolPayloadTokensMeasured()))
                    .append(" measured tokens");
                if (sessionMetrics.getToolPayloadUnmeasuredCount() > 0) {
                    body.append(" (").append(sessionMetrics.getToolPayloadUnmeasuredCount()).append(" unmeasured)");
                }
                body.append("\n");
            }

            // Top tools breakdown
            List<Map.Entry<String, Integer>> topTools = sessionMetrics.getTopTools(8);
            for (Map.Entry<String, Integer> entry : topTools) {
                body.append("  ").append(String.format("%-12s", entry.getKey()))
                    .append(" ").append(entry.getValue()).append("\n");
            }
        }

        // Agentic
        if (sessionMetrics.getCompactionEvents() > 0) {
            body.append("\n").append(renderer.bold("Agentic")).append("\n");
            body.append("  Compacts:  ").append(sessionMetrics.getCompactionEvents());
            if (sessionMetrics.getTotalTokensBeforeCompaction() > 0) {
                body.append(" (saved ").append(formatNumber(sessionMetrics.getTotalTokensSavedByCompaction()))
                    .append(" tokens, last ")
                    .append(formatNumber(sessionMetrics.getLastCompactionBeforeTokens())).append(" → ")
                    .append(formatNumber(sessionMetrics.getLastCompactionAfterTokens())).append(")");
            }
            body.append("\n");
        }

        // Judge session
        String judgeSummary = sessionMetrics.judgeTokenSummary();
        if (!judgeSummary.isEmpty()) {
            body.append("\n").append(renderer.bold("Judge")).append("\n");
            body.append("  ").append(judgeSummary).append("\n");
        }

        // RAG
        if (sessionMetrics.getRagQueries() > 0) {
            body.append("\n").append(renderer.bold("RAG")).append("\n");
            body.append("  Queries:   ").append(sessionMetrics.getRagQueries()).append("\n");
            body.append("  Docs:      ").append(sessionMetrics.getDocumentsRetrieved()).append(" retrieved\n");
        }

        // Queue
        if (sessionMetrics.getMessagesQueued() > 0 || sessionMetrics.getTasksBackgrounded() > 0) {
            body.append("\n").append(renderer.bold("Queue & Background")).append("\n");
            if (sessionMetrics.getMessagesQueued() > 0) {
                body.append("  Queued:    ").append(sessionMetrics.getMessagesQueued()).append(" messages\n");
            }
            if (sessionMetrics.getMessagesAutoDequeued() > 0) {
                body.append("  Auto-sent: ").append(sessionMetrics.getMessagesAutoDequeued()).append("\n");
            }
            if (sessionMetrics.getTasksBackgrounded() > 0) {
                body.append("  Bgnd:      ").append(sessionMetrics.getTasksBackgrounded()).append(" tasks\n");
            }
        }

        // Files
        body.append("\n").append(renderer.bold("Files")).append("\n");
        body.append("  Transcript: ").append(chatHistory.getTranscriptFile()).append("\n");
        body.append("  Metrics:    ").append(chatHistory.getTranscriptFile().resolveSibling(sessionId + ".metrics.json")).append("\n");
        if (includeResumeCommand) {
            body.append("  Resume:     kompile chat --resume ").append(sessionId)
                    .append(" --mode standard\n");
        }

        System.out.println();
        System.out.println(ascii.panel("Session Summary", body.toString(), AsciiRenderer.ROUNDED, "cyan"));
        System.out.println();

        if (endingSession) {
            chatHistory.logSystem("Session ended — " + sessionMetrics.formatDuration(duration) +
                    ", " + sessionMetrics.getTotalTurns() + " turns" +
                    (sessionMetrics.hasActualTokenCounts() ?
                            ", " + formatNumber(sessionMetrics.getTotalTokens()) + " tokens" :
                            ", ~" + formatNumber(sessionMetrics.getEstimatedInputTokens() + sessionMetrics.getEstimatedOutputTokens()) + " est. tokens") +
                    (sessionMetrics.getTotalToolCalls() > 0 ? ", " + sessionMetrics.getTotalToolCalls() + " tool calls" : ""));

            // Both run() and runHeadless() use this final-summary overload. Crashed
            // sessions never reach it and remain running until dead-PID refresh.
            markSessionExited();
        }
    }

    public String formatNumber(long n) {
        if (n < 1000) return String.valueOf(n);
        return String.format("%,d", n);
    }

    // ========================================================================
    // Main menu
    // ========================================================================

    /**
     * Show a quick menu to switch between modes from within chat.
     */
    public void showMainMenu() {
        System.out.println();
        System.out.println(ascii.panel("Kompile Main Menu",
                "  1. Chat        - Continue this conversation\n" +
                "  2. Passthrough - Launch external CLI agent (Claude, Codex, Qwen, etc.)\n" +
                "  3. Resume      - Browse one or restore recent crashed conversations\n" +
                "  4. Setup       - Reconfigure LLM provider settings\n" +
                "  5. Back        - Return to chat",
                AsciiRenderer.ROUNDED, "cyan"));
        System.out.println();
        System.out.print("  Select [1-5]: ");
        System.out.flush();

        // Read single key
        try {
            InputStream in = System.in;
            int b = in.read();
            while (b != -1) {
                if (b == '\n' || b == '\r') break;
                if (b == '1') {
                    System.out.println("1");
                    System.out.println("  " + renderer.dim("Continuing chat session..."));
                    return;
                } else if (b == '2') {
                    System.out.println("2");
                    launchPassthroughMode("");
                    return;
                } else if (b == '3') {
                    System.out.println("3");
                    launchResumeTool("");
                    return;
                } else if (b == '4') {
                    System.out.println("4");
                    repl.runSetupFromMenu();
                    return;
                } else if (b == '5' || b == 'q' || b == 27) {
                    System.out.println(b == 5 ? "5" : "q");
                    return;
                }
                b = in.read();
            }
        } catch (Exception e) {
            System.err.println("Menu error: " + e.getMessage());
        }
    }

    // ========================================================================
    // Passthrough and Resume integration
    // ========================================================================

    /**
     * Launch passthrough mode from within the chat REPL.
     * Delegates to PassthroughCommand to launch an external CLI agent.
     */
    public void launchPassthroughMode(String agentArg) {
        try {
            ChatConfig chatConfig = repl.getChatConfig();
            String agent = agentArg != null && !agentArg.isBlank() ? agentArg :
                          (chatConfig != null ? chatConfig.getPassthroughAgent() : "claude");

            System.out.println();
            System.out.println(renderer.dim("  Launching passthrough mode with agent: " + agent));
            System.out.println(renderer.dim("  The agent will take control of the terminal."));
            System.out.println(renderer.dim("  Return to chat when the agent session ends."));
            System.out.println();

            // Create and configure PassthroughCommand
            PassthroughCommand passthrough = new PassthroughCommand();
            passthrough.agent = agent;
            passthrough.workingDir = System.getProperty("user.dir");
            passthrough.skipPermissions = true;
            passthrough.injectTools = !localMode;
            if (!localMode && repl.getBaseUrl() != null) {
                passthrough.kompileUrl = repl.getBaseUrl();
            }

            // Execute passthrough
            int exitCode = passthrough.call();

            // Clean up terminal state after passthrough returns
            System.out.print("\033[0m"); // reset colors
            System.out.print("\033[?25h"); // show cursor
            System.out.println();

            System.out.println();
            System.out.println(renderer.green("  ✓ Passthrough session ended (exit code: " + exitCode + ")"));
            System.out.println(renderer.dim("  Returned to chat session: " + sessionId));
            System.out.println();

            // Log to transcript
            chatHistory.logSystem("Passthrough session with " + agent + " ended (exit: " + exitCode + ")");
        } catch (Exception e) {
            System.err.println("Error launching passthrough: " + e.getMessage());
            chatHistory.logSystem("Failed to launch passthrough: " + e.getMessage());
        }
    }

    record MidSessionResumeRequest(String sessionId, Path workingDirectory, List<String> commandArgs) {
        MidSessionResumeRequest {
            commandArgs = List.copyOf(commandArgs);
        }
    }

    /**
     * Launch resume tool from within the chat REPL.
     * With no arguments, opens the interactive ResumeTool browser.
     * With a session ID or CLI resume command (e.g. {@code <id>},
     * {@code <id> --mode standard}, or {@code kompile chat --resume <id> --mode standard}),
     * hands off cleanly in-place in the current terminal via {@link SessionRestartLauncher}.
     */
    public void launchResumeTool(String args) {
        String trimmed = args == null ? "" : args.trim();
        if (!trimmed.isEmpty()) {
            if ("help".equalsIgnoreCase(trimmed) || "--help".equalsIgnoreCase(trimmed)
                    || "-h".equalsIgnoreCase(trimmed)) {
                printResumeUsage();
                return;
            }
            try {
                MidSessionResumeRequest request = parseMidSessionResumeRequest(
                        trimmed, repl.getWorkingDirectory());
                SessionRestartLauncher.LaunchResult result = SessionRestartLauncher.resumeSessionInPlace(
                        request.sessionId(), request.workingDirectory(), request.commandArgs());
                if (!result.started()) {
                    System.out.println(renderer.red("  Could not resume session " + request.sessionId()
                            + ": " + result.error()));
                    return;
                }
                chatHistory.logSystem("Mid-session resume requested for " + request.sessionId()
                        + "; handing off in place.");
                System.out.println(renderer.cyan("  Resuming session " + request.sessionId()
                        + " in the current terminal..."));
                return;
            } catch (IllegalArgumentException invalid) {
                System.out.println(renderer.yellow("  " + invalid.getMessage()));
                printResumeUsage();
                return;
            }
        }

        try {
            System.out.println();
            System.out.println(renderer.dim("  Launching resume tool..."));
            System.out.println(renderer.dim("  Browse, search, and resume past conversations."));
            System.out.println(renderer.dim("  Return to chat when done."));
            System.out.println();

            // Create and execute ResumeTool
            ResumeTool resumeTool = new ResumeTool();

            // Launch interactive browser
            resumeTool.runInteractiveBrowser();

            // Clean up terminal state after resume tool returns
            System.out.print("\033[0m"); // reset colors
            System.out.print("\033[?25h"); // show cursor
            System.out.println();

            System.out.println();
            System.out.println(renderer.green("  ✓ Resume session ended"));
            System.out.println(renderer.dim("  Returned to chat session: " + sessionId));
            System.out.println();

            // Log to transcript
            chatHistory.logSystem("Resume tool session ended");
        } catch (Exception e) {
            System.err.println("Error launching resume tool: " + e.getMessage());
            chatHistory.logSystem("Failed to launch resume tool: " + e.getMessage());
        }
    }

    private void printResumeUsage() {
        System.out.println(renderer.dim("  Usage: /resume                                        Browse past sessions"));
        System.out.println(renderer.dim("         /resume <session-id> [--mode standard ...]     Resume a session in place"));
        System.out.println(renderer.dim("         /resume --resume <session-id> --mode standard  Same flags as `kompile chat --resume`"));
    }

    /**
     * Parse mid-session {@code /resume <args>} into a Kompile CLI subcommand suitable
     * for {@link SessionRestartLauncher#resumeSessionInPlace}.
     */
    static MidSessionResumeRequest parseMidSessionResumeRequest(String rawArgs, Path defaultWorkingDirectory) {
        List<String> tokens = tokenizeResumeArguments(rawArgs);
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("Session ID is required.");
        }

        int index = 0;
        if ("kompile".equalsIgnoreCase(tokens.get(index))) {
            index++;
        }
        String explicitSubcommand = null;
        if (index < tokens.size() && ("chat".equalsIgnoreCase(tokens.get(index))
                || "resume".equalsIgnoreCase(tokens.get(index)))) {
            explicitSubcommand = tokens.get(index).toLowerCase(Locale.ROOT);
            index++;
        }

        List<String> remaining = new ArrayList<>();
        String targetSessionId = null;
        boolean sawResumeFlag = false;
        boolean sawSessionIdFlag = false;
        Path workingDirectory = defaultWorkingDirectory;

        for (int i = index; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (token.startsWith(SessionRestartLauncher.PARENT_PID_ARGUMENT)
                    || token.startsWith(SessionRestartLauncher.SUPERVISOR_ARGUMENT)) {
                throw new IllegalArgumentException("Internal restart flags cannot be passed to /resume.");
            }
            if ("--resume".equals(token) || "-r".equals(token)) {
                if (i + 1 >= tokens.size() || tokens.get(i + 1).startsWith("-")) {
                    throw new IllegalArgumentException("Missing session ID after " + token + ".");
                }
                targetSessionId = tokens.get(++i);
                sawResumeFlag = true;
                remaining.add("--resume");
                remaining.add(targetSessionId);
                continue;
            }
            if (token.startsWith("--resume=")) {
                targetSessionId = token.substring("--resume=".length()).trim();
                if (targetSessionId.isEmpty()) {
                    throw new IllegalArgumentException("Missing session ID after --resume=.");
                }
                sawResumeFlag = true;
                remaining.add("--resume");
                remaining.add(targetSessionId);
                continue;
            }
            if ("--session-id".equals(token) || "-s".equals(token)) {
                if (i + 1 >= tokens.size() || tokens.get(i + 1).startsWith("-")) {
                    throw new IllegalArgumentException("Missing session ID after " + token + ".");
                }
                targetSessionId = tokens.get(++i);
                sawSessionIdFlag = true;
                remaining.add("--session-id");
                remaining.add(targetSessionId);
                continue;
            }
            if (token.startsWith("--session-id=")) {
                targetSessionId = token.substring("--session-id=".length()).trim();
                if (targetSessionId.isEmpty()) {
                    throw new IllegalArgumentException("Missing session ID after --session-id=.");
                }
                sawSessionIdFlag = true;
                remaining.add("--session-id");
                remaining.add(targetSessionId);
                continue;
            }
            if ("--working-dir".equals(token)) {
                if (i + 1 >= tokens.size() || tokens.get(i + 1).startsWith("-")) {
                    throw new IllegalArgumentException("Missing path after --working-dir.");
                }
                String dirArg = tokens.get(++i);
                workingDirectory = resolveResumeWorkingDir(dirArg, defaultWorkingDirectory);
                remaining.add("--working-dir");
                remaining.add(workingDirectory.toString());
                continue;
            }
            if (token.startsWith("--working-dir=")) {
                String dirArg = token.substring("--working-dir=".length()).trim();
                if (dirArg.isEmpty()) {
                    throw new IllegalArgumentException("Missing path after --working-dir=.");
                }
                workingDirectory = resolveResumeWorkingDir(dirArg, defaultWorkingDirectory);
                remaining.add("--working-dir");
                remaining.add(workingDirectory.toString());
                continue;
            }
            if (i == index && targetSessionId == null && !token.startsWith("-")) {
                targetSessionId = token;
                continue;
            }
            remaining.add(token);
        }

        if (targetSessionId == null || targetSessionId.isBlank()) {
            throw new IllegalArgumentException("Session ID is required to resume.");
        }

        boolean useChatSubcommand;
        if ("chat".equals(explicitSubcommand)) {
            useChatSubcommand = true;
        } else if ("resume".equals(explicitSubcommand) || sawSessionIdFlag) {
            useChatSubcommand = false;
        } else {
            useChatSubcommand = sawResumeFlag || !remaining.isEmpty();
        }

        List<String> commandArgs = new ArrayList<>();
        if (useChatSubcommand) {
            commandArgs.add("chat");
            if (!sawResumeFlag) {
                commandArgs.add("--resume");
                commandArgs.add(targetSessionId);
            }
            commandArgs.addAll(remaining);
        } else {
            commandArgs.add("resume");
            if (!sawSessionIdFlag) {
                commandArgs.add("--session-id");
                commandArgs.add(targetSessionId);
            }
            commandArgs.addAll(remaining);
        }
        return new MidSessionResumeRequest(targetSessionId, workingDirectory, commandArgs);
    }

    private static Path resolveResumeWorkingDir(String rawPath, Path baseDirectory) {
        try {
            Path parsed = Path.of(rawPath);
            if (!parsed.isAbsolute() && baseDirectory != null) {
                parsed = baseDirectory.resolve(parsed);
            }
            return parsed.toAbsolutePath().normalize();
        } catch (RuntimeException invalidPath) {
            throw new IllegalArgumentException("Invalid --working-dir path: " + rawPath, invalidPath);
        }
    }

    private static List<String> tokenizeResumeArguments(String raw) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaping = false;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (escaping) {
                current.append(ch);
                escaping = false;
                continue;
            }
            if (quote == 0 && ch == '\\') {
                escaping = true;
                continue;
            }
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(ch);
        }
        if (escaping || quote != 0) {
            throw new IllegalArgumentException("Unclosed quote or escape in /resume arguments.");
        }
        if (!current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /**
     * Restore the configured number of recent exited or crash-detected chats
     * directly from the standard chat REPL. The root CLI and in-chat command
     * share one implementation and option set.
     */
    public void launchResumeAll(String args) {
        try {
            int exitCode = repl.executeResumeAll(args);
            if (exitCode != 0) {
                System.err.println("Resume-all exited with code " + exitCode);
            }
            chatHistory.logSystem("Resume-all command ended (exit: " + exitCode + ")");
        } catch (RuntimeException e) {
            System.err.println("Error restoring recent sessions: " + e.getMessage());
            chatHistory.logSystem("Resume-all command failed: " + e.getMessage());
        }
    }

    /**
     * Handle mode switching from within the chat REPL.
     * Allows switching between standard and passthrough modes.
     */
    public void handleModeSwitch(String mode) {
        if (mode == null || mode.isBlank()) {
            ChatConfig chatConfig = repl.getChatConfig();
            String currentMode = localMode ? "local" :
                                (chatConfig != null && "passthrough".equals(chatConfig.getChatMode()) ? "passthrough" : "standard");
            if (agenticLoop.isPlanningMode()) {
                currentMode += " + plan";
            }
            System.out.println("Current mode: " + renderer.bold(currentMode));
            System.out.println("Usage: /mode <standard|passthrough|local|plan>");
            return;
        }

        String normalizedMode = mode.toLowerCase().trim();

        switch (normalizedMode) {
            case "passthrough":
                System.out.println("Switching to passthrough mode...");
                System.out.println("Use " + renderer.cyan("/passthrough") + " to launch an external agent.");
                chatHistory.logSystem("Mode switched to: passthrough");
                break;

            case "standard":
            case "normal":
                agenticLoop.setPlanningMode(false);
                System.out.println("Switching to standard mode...");
                System.out.println("Use " + renderer.cyan("/resume") + " to browse past conversations.");
                chatHistory.logSystem("Mode switched to: standard");
                break;

            case "plan":
            case "planning":
                agenticLoop.setPlanningMode(true);
                System.out.println(renderer.green("  ✓ Planning mode enabled"));
                System.out.println(renderer.dim("    Agent will plan before executing. Use /plan off to disable."));
                chatHistory.logSystem("Mode switched to: plan");
                break;

            case "local":
                if (!localMode) {
                    System.out.println(renderer.yellow("  Note: Already in server mode."));
                    System.out.println("  Local mode requires restarting the chat.");
                } else {
                    System.out.println("Already in local mode.");
                }
                break;

            default:
                System.out.println("Unknown mode: " + renderer.bold(mode));
                System.out.println("Available modes: standard, passthrough, local, plan");
                break;
        }
    }
}
