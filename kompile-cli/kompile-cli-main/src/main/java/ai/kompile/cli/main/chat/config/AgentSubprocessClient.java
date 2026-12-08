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

package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.utils.FormatUtils;
import ai.kompile.cli.main.chat.PassthroughStreamParser.PassthroughEvent;
import ai.kompile.cli.main.chat.PassthroughStreamParser.TextChunk;
import ai.kompile.cli.main.chat.PassthroughStreamParser.TokenUsage;
import ai.kompile.cli.main.chat.PassthroughStreamParser.ToolComplete;
import ai.kompile.cli.main.chat.PassthroughStreamParser.ToolOutput;
import ai.kompile.cli.main.chat.PassthroughStreamParser.ToolUse;
import ai.kompile.cli.main.chat.PassthroughStreamParser.TurnComplete;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.chat.enforcer.RealtimeInterruptEvent;
import ai.kompile.cli.main.chat.enforcer.ScoringRealtimeMonitor;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * LLM client that delegates to an external CLI agent (claude, codex, gemini, etc.)
 * as the backend for kompile's chat REPL.
 * <p>
 * Each {@link #streamChat} call launches the agent as a subprocess with the user
 * message piped to stdin and structured output (stream-json) on stdout. The output
 * is parsed via {@link PassthroughStreamParser} and streamed to System.out as it
 * arrives — same behavior as {@link DirectLlmClient}.
 * <p>
 * Conversation continuity is maintained via {@code --continue} / session flags
 * after the first message. This avoids the need for a persistent PTY-wrapped
 * subprocess (which produces TUI noise) while keeping the conversation state
 * across turns.
 * <p>
 * agy (Antigravity) is the exception: its turns ride the chat's agy transport,
 * {@link AgyCliClient} on agy's ACP server, which yields the same events.
 * <p>
 * Extends {@link DirectLlmClient} so it plugs directly into {@code AgenticChatLoop}.
 */
public class AgentSubprocessClient extends DirectLlmClient implements AutoCloseable {

    private final String agentName;
    private final String agentBinary;
    private final File workingDir;
    private final PassthroughStreamParser parser = new PassthroughStreamParser();

    // Track conversation state for multi-turn
    private volatile boolean firstMessageSent = false;
    private volatile String sessionId = null;

    // Active subprocess for cancellation
    private volatile Process activeProcess;

    /** agy's ACP transport; created on the first agy turn. */
    private volatile AgyCliClient agyClient;

    // Real-time monitor for enforcement, scoring, and auto-reprompt
    private volatile ScoringRealtimeMonitor realtimeMonitor;

    // Extra CLI args to pass to the agent on every invocation (e.g. system prompt flags)
    private volatile List<String> extraArgs = List.of();

    // Extra environment variables to set on the agent subprocess (e.g. GEMINI_SYSTEM_MD)
    private volatile Map<String, String> extraEnv = Map.of();

    // Internal model-orchestration calls collect output without rendering it into the active chat.
    private volatile boolean quiet;

    /** Same tool-row rendering the interactive runner uses — exact display parity. */
    private final TerminalRenderer renderer = new TerminalRenderer();

    public AgentSubprocessClient(String agentName, String workingDir, ObjectMapper objectMapper) {
        super(new ChatConfig(agentName, null, agentName, null), objectMapper);
        this.agentName = agentName;
        this.agentBinary = resolveAgentBinary(agentName);
        this.workingDir = new File(workingDir).getAbsoluteFile();
    }

    /**
     * Constructor for tests — accepts an explicit binary path.
     */
    protected AgentSubprocessClient(String agentName, String workingDir,
                                     ObjectMapper objectMapper, String binaryPath) {
        super(new ChatConfig(agentName, null, agentName, null), objectMapper);
        this.agentName = agentName;
        this.agentBinary = binaryPath;
        this.workingDir = new File(workingDir).getAbsoluteFile();
    }

    public String getAgentName() {
        return agentName;
    }

    public boolean isAvailable() {
        return agentBinary != null;
    }

    /**
     * Validate agent exists. Called before first streamChat.
     */
    public void start() throws IOException {
        if (agentBinary == null) {
            throw new IOException("Agent '" + agentName + "' not found on PATH");
        }
        System.out.println("Agent '" + agentName + "' ready at: " + agentBinary);
        System.out.flush();
    }

    /**
     * Install a real-time scoring monitor that evaluates agent output as it
     * streams in and can interrupt + auto-reprompt on rule violations.
     */
    public void setRealtimeMonitor(ScoringRealtimeMonitor monitor) {
        this.realtimeMonitor = monitor;
    }

    /**
     * Returns the installed real-time monitor, or null if none.
     */
    public ScoringRealtimeMonitor getRealtimeMonitor() {
        return realtimeMonitor;
    }

    /**
     * Set extra CLI arguments to pass to the agent on every subprocess invocation.
     * Used for system prompt injection (e.g. --append-system-prompt-file).
     */
    public void setExtraArgs(List<String> extraArgs) {
        this.extraArgs = extraArgs != null ? extraArgs : List.of();
    }

    /**
     * Set extra environment variables for the agent subprocess.
     * Used for system prompt injection (e.g. GEMINI_SYSTEM_MD).
     */
    public void setExtraEnv(Map<String, String> extraEnv) {
        this.extraEnv = extraEnv != null ? extraEnv : Map.of();
    }

    /** Suppress token/tool/status rendering while still parsing and returning the full response. */
    public void setQuiet(boolean quiet) {
        this.quiet = quiet;
    }

    /**
     * Start with a specific command — for tests that provide a mock agent.
     */
    protected void startWithCommand(List<String> command) throws IOException {
        // For test subclasses that override the subprocess directly
    }

    @Override
    public StreamResult streamChat(String userMessage, String systemPrompt,
                                    ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
                                    String modelOverride) {
        return streamChat(userMessage, systemPrompt, toolDefs, toolResults, modelOverride, null);
    }

    /** The agent CLI takes each turn as plain text, so no attachment can ride with it. */
    @Override
    public boolean supportsAttachments(String modelOverride) {
        return false;
    }

    @Override
    public StreamResult streamChat(String userMessage, String systemPrompt,
                                    ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
                                    String modelOverride, List<AttachmentInput> attachments) {
        if (attachments != null && !attachments.isEmpty()) {
            return attachmentFailure("Agent '" + agentName + "' takes its turns as plain text, "
                    + "so attachments cannot be sent to it; use a direct chat provider");
        }
        ScoringRealtimeMonitor monitor = this.realtimeMonitor;

        // Reset monitor for this turn
        if (monitor != null) {
            monitor.resetFull(userMessage);
        }

        // Auto-reprompt loop: if the monitor interrupts with a correction prompt,
        // kill the subprocess and send the correction as the next message.
        int maxAttempts = monitor != null ? monitor.getMaxAutoReprompts() + 1 : 1;
        String currentMessage = userMessage;
        StreamResult result = new StreamResult();

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            result = runSingleAttempt(currentMessage, monitor);

            // Check if this was an enforcer interrupt with a correction prompt
            if (result.monitorInterrupted && result.correctionPrompt != null
                    && !result.correctionPrompt.isBlank()
                    && attempt < maxAttempts) {
                // Fire reprompt event
                if (monitor != null) {
                    monitor.resetTurn(userMessage);
                }

                if (!quiet) {
                    System.out.println("\n  \033[33m[judge] violation detected — auto-reprompting "
                            + "(attempt " + (attempt + 1) + "/" + maxAttempts + ")\033[0m");
                    System.out.flush();
                }

                // Build correction message and retry
                String correction = monitor != null
                        ? monitor.buildCorrectionMessage(result.correctionPrompt)
                        : result.correctionPrompt;
                currentMessage = correction;
                firstMessageSent = true; // Use --continue for the retry
                continue;
            }

            break;
        }

        // Final turn-level score
        if (monitor != null && result.text != null && !result.text.isBlank()) {
            monitor.scoreTurn(result.text);
        }

        return result;
    }

    /**
     * Run a single subprocess attempt for one message. Returns the result
     * with optional monitor interrupt metadata.
     */
    private StreamResult runSingleAttempt(String message, ScoringRealtimeMonitor monitor) {
        StreamResult result = new StreamResult();

        if (agentBinary == null) {
            result.text = "Agent '" + agentName + "' not found on PATH";
            return result;
        }
        if (SubprocessAgentRunner.runsOnAcp(agentName)) {
            return runAgyAttempt(message, monitor);
        }

        List<String> cmd = buildCommand(message);

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(workingDir);
            pb.redirectErrorStream(true);
            inheritEnv(pb.environment(), "PATH", "HOME", "USER", "SHELL", "LANG",
                    "LC_ALL", "JAVA_HOME", "MAVEN_HOME", "TERM", "COLORTERM",
                    "ANTHROPIC_API_KEY", "OPENAI_API_KEY", "GOOGLE_API_KEY");
            // Apply extra environment variables (e.g. GEMINI_SYSTEM_MD for system prompt)
            pb.environment().putAll(extraEnv);
            if (agentName != null && agentName.toLowerCase(Locale.ROOT).contains("claude")) {
                ClaudeProcessEnvironment.apply(pb.environment(), workingDir != null ? workingDir.toPath() : null);
            }

            Process process = pb.start();
            activeProcess = process;

            // Pipe the message to stdin and close it so the agent reads EOF
            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write(message.getBytes(StandardCharsets.UTF_8));
                stdin.write('\n');
                stdin.flush();
            }

            // Read and parse stdout, streaming text to terminal
            StringBuilder fullText = new StringBuilder();
            // Accumulate token usage across assistant messages in this turn:
            // input, output, cache read, cache creation.
            long[] tokens = new long[4];
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (isCancelled()) {
                        result.cancelled = true;
                        process.destroyForcibly();
                        break;
                    }

                    for (PassthroughEvent event : parseAgentLineMulti(line)) {
                        if (handleEvent(event, fullText, tokens, result, monitor)) {
                            process.destroyForcibly();
                            activeProcess = null;
                            firstMessageSent = true;
                            return result;
                        }
                    }
                }
            }

            // Wait for process to finish
            try {
                process.waitFor(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                result.cancelled = true;
            }

            activeProcess = null;
            firstMessageSent = true;
            result.text = fullText.toString();
            settleTokens(result, tokens);

        } catch (IOException e) {
            result.text = "Error running agent: " + e.getMessage();
        }

        return result;
    }

    /**
     * One agy attempt on {@link AgyCliClient}: the same event handling, the same monitor
     * interrupt (a monitor stop cancels the ACP turn), the conversation kept across turns.
     */
    private StreamResult runAgyAttempt(String message, ScoringRealtimeMonitor monitor) {
        StreamResult result = new StreamResult();
        AgyCliClient client = agyClient;
        if (client == null) {
            client = new AgyCliClient(workingDir.getPath());
            client.setSkipPermissions(true);
            agyClient = client;
        }
        AtomicBoolean interrupted = new AtomicBoolean();
        client.setCancellationCheck(() -> isCancelled() || interrupted.get());
        StringBuilder fullText = new StringBuilder();
        long[] tokens = new long[4];
        try {
            client.send(null, message, event -> {
                if (!interrupted.get() && handleEvent(event, fullText, tokens, result, monitor)) {
                    interrupted.set(true);
                }
            });
        } catch (AgyCliClient.TurnNotStartedException | AgyCliClient.TurnFailedException e) {
            if (interrupted.get()) {
                // The monitor stopped the turn; its correction becomes the next message.
                firstMessageSent = true;
                return result;
            }
            if (isCancelled()) {
                result.cancelled = true;
            } else {
                result.text = "Error running agent: " + e.getMessage();
                return result;
            }
        }
        sessionId = client.nativeSessionId();
        firstMessageSent = true;
        result.text = fullText.toString();
        settleTokens(result, tokens);
        return result;
    }

    /** Populate token fields so AgenticChatLoop records them to sessionMetrics. */
    private static void settleTokens(StreamResult result, long[] tokens) {
        result.inputTokens = tokens[0];
        result.outputTokens = tokens[1];
        result.cacheReadTokens = tokens[2];
        result.cacheCreationTokens = tokens[3];
    }

    /**
     * Render one agent event and feed the monitor. True when the monitor interrupts the
     * turn: {@code result} then carries the correction and the text so far.
     *
     * @param tokens this turn's input, output, cache-read and cache-creation tokens
     */
    private boolean handleEvent(PassthroughEvent event, StringBuilder fullText, long[] tokens,
                                StreamResult result, ScoringRealtimeMonitor monitor) {
        if (event instanceof PassthroughStreamParser.ThinkingChunk tc) {
            // Stream model reasoning into the transcript, dimmed —
            // never into the captured response text.
            if (!quiet && tc.text() != null && !tc.text().isEmpty()) {
                printThinkingChunk(tc.text());
            }
            return false;
        }
        if (event instanceof TextChunk tc) {
            // Check monitor before rendering
            if (monitor != null) {
                fullText.append(tc.text());
                SubprocessAgentRunner.MonitorDecision decision =
                        monitor.onTextChunk(tc.text(), fullText.toString());
                if (decision.interrupt()) {
                    result.monitorInterrupted = true;
                    result.correctionPrompt = decision.correctionPrompt();
                    result.text = fullText.toString();
                    return true;
                }
                printStreamingChunk(tc.text());
            } else {
                printStreamingChunk(tc.text());
                fullText.append(tc.text());
            }
        } else if (event instanceof TokenUsage tu) {
            // Accumulate per-message token usage
            tokens[0] += tu.inputTokens();
            tokens[1] += tu.outputTokens();
            tokens[2] += tu.cacheReadTokens();
            tokens[3] += tu.cacheCreationTokens();
            // Display inline token stats
            if (!quiet) {
                System.out.println("\n" + formatTokenStats(
                        tu.inputTokens(), tu.outputTokens(),
                        tu.cacheReadTokens(), tu.cacheCreationTokens()));
                System.out.flush();
            }
        } else if (event instanceof ToolUse toolUse) {
            // Check monitor for tool calls
            if (monitor != null) {
                SubprocessAgentRunner.MonitorDecision decision =
                        monitor.onToolUse(toolUse.name(), toolUse.input());
                if (decision.interrupt()) {
                    result.monitorInterrupted = true;
                    result.correctionPrompt = decision.correctionPrompt();
                    result.text = fullText.toString();
                    return true;
                }
            }
            if (!quiet) {
                // Same start row the interactive runner prints
                // (SubprocessAgentRunner.renderToolCallStart): prettified
                // name + action summary, never the raw wire name.
                System.out.println();
                System.out.println(renderer.renderToolCallStart(toolUse.name(), toolUse.input()));
                System.out.flush();
            }
        } else if (event instanceof ToolOutput toolOutput) {
            if (!quiet) printToolOutput(toolOutput.output());
        } else if (event instanceof ToolComplete toolComplete) {
            if (!quiet) printToolOutput(toolComplete.output());
            if (!quiet) {
                // Same completion row the interactive runner prints
                // (renderToolCallSummary). The body above was streamed
                // live, so mark it streamed to suppress a repeated preview.
                Map<String, Object> streamed = Map.of(
                        ToolResult.OUTPUT_STREAMED_METADATA, true);
                ToolResult rowResult = toolComplete.error()
                        ? new ToolResult("error", toolComplete.output(), streamed, true)
                        : new ToolResult("", toolComplete.output(), streamed);
                System.out.println(renderer.renderToolCallSummary(
                        toolComplete.name(), "", rowResult));
                System.out.flush();
            }
        } else if (event instanceof TurnComplete tc) {
            // Use result-level tokens if available, otherwise use accumulated
            if (tc.inputTokens() > 0 || tc.outputTokens() > 0
                    || tc.cacheReadTokens() > 0 || tc.cacheCreationTokens() > 0) {
                tokens[0] = tc.inputTokens();
                tokens[1] = tc.outputTokens();
                tokens[2] = tc.cacheReadTokens();
                tokens[3] = tc.cacheCreationTokens();
            }
            // Stats line with tokens
            StringBuilder stats = new StringBuilder();
            if (tc.durationMs() > 0) {
                stats.append(String.format("%.1fs", tc.durationMs() / 1000.0));
            }
            if (tc.costUsd() > 0) {
                if (stats.length() > 0) stats.append(" · ");
                stats.append(String.format("$%.4f", tc.costUsd()));
            }
            if (tokens[0] > 0 || tokens[1] > 0 || tokens[2] > 0 || tokens[3] > 0) {
                if (stats.length() > 0) stats.append(" · ");
                stats.append(FormatUtils.formatNumber(tokens[0])).append(" in / ")
                     .append(FormatUtils.formatNumber(tokens[1])).append(" out");
                if (tokens[2] > 0) {
                    stats.append(" · ").append(FormatUtils.formatNumber(tokens[2])).append(" cached");
                }
                if (tokens[3] > 0) {
                    stats.append(" · ").append(FormatUtils.formatNumber(tokens[3])).append(" cache new");
                }
            }
            if (!quiet && stats.length() > 0) {
                System.out.println("\n  \033[2m[" + stats + "]\033[0m");
                System.out.flush();
            }
        } else if (event instanceof PassthroughStreamParser.SessionInit si) {
            if (si.sessionId() != null) {
                sessionId = si.sessionId();
            }
        }
        return false;
    }

    private static void printToolOutput(String output) {
        if (output == null || output.isEmpty()) {
            return;
        }
        System.out.print(output);
        if (!output.endsWith("\n")) {
            System.out.println();
        }
        System.out.flush();
    }

    /**
     * Format per-message token stats as a compact inline string.
     */
    private static String formatTokenStats(long input, long output, long cacheRead, long cacheCreate) {
        StringBuilder sb = new StringBuilder("  \033[2m[tokens: ");
        sb.append(FormatUtils.formatNumber(input)).append(" in / ").append(FormatUtils.formatNumber(output)).append(" out");
        if (cacheRead > 0) {
            sb.append(" · ").append(FormatUtils.formatNumber(cacheRead)).append(" cached");
        }
        if (cacheCreate > 0) {
            sb.append(" · ").append(FormatUtils.formatNumber(cacheCreate)).append(" new cache");
        }
        sb.append("]\033[0m");
        return sb.toString();
    }

    /**
     * Build the command for a message. Uses stdin for the message body (no -p flag).
     * Claude reads stdin when it detects piped input. Uses --continue for multi-turn.
     * agy has no per-turn command: its turns ride {@link AgyCliClient}.
     */
    protected List<String> buildCommand(String message) {
        List<String> cmd = new ArrayList<>();
        cmd.add(agentBinary);

        String name = agentName.toLowerCase();

        if (name.contains("claude")) {
            cmd.add("--output-format");
            cmd.add("stream-json");
            cmd.add("--verbose");
            cmd.add("--include-partial-messages");
            if (firstMessageSent) {
                cmd.add("--continue");
            }
        } else if (name.contains("gemini")) {
            cmd.add("-o");
            cmd.add("stream-json");
            if (firstMessageSent) {
                cmd.add("--resume");
                cmd.add("latest");
            }
        } else if (name.contains("codex")) {
            cmd.add("exec");
            cmd.add("--json");
            if (firstMessageSent && sessionId != null) {
                cmd.add("resume");
                cmd.add(sessionId);
            }
        } else if (name.contains("qwen")) {
            cmd.add("-o");
            cmd.add("stream-json");
            if (firstMessageSent) {
                cmd.add("--continue");
            }
        } else if (name.contains("opencode")) {
            cmd.add("run");
            cmd.add("--format");
            cmd.add("json");
            if (firstMessageSent) {
                cmd.add("--continue");
            }
        } else if (name.contains("pi")) {
            cmd.add("--mode");
            cmd.add("json");
            cmd.add("--print");
            if (firstMessageSent) {
                cmd.add("--continue");
            }
        }

        // Append extra args (e.g. system prompt flags) after agent-specific args
        cmd.addAll(extraArgs);

        return cmd;
    }

    private List<PassthroughEvent> parseAgentLineMulti(String line) {
        String name = agentName.toLowerCase();
        if (name.contains("claude")) {
            return parser.parseClaudeLineMulti(line);
        }
        PassthroughEvent event;
        if (name.contains("codex")) {
            event = parser.parseCodexLine(line);
        } else if (name.contains("opencode")) {
            return parser.parseOpenCodeLineMulti(line);
        } else if (name.contains("pi")) {
            return parser.parsePiLineMulti(line);
        } else if (name.contains("gemini") || name.contains("qwen")) {
            event = parser.parseGeminiLine(line);
        } else {
            return parser.parseClaudeLineMulti(line);
        }
        return event != null ? List.of(event) : List.of();
    }

    // ── Environment ───────────────────────────────────────────────────────

    private static void inheritEnv(Map<String, String> env, String... keys) {
        for (String key : keys) {
            String val = System.getenv(key);
            if (val != null) {
                env.put(key, val);
            }
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────

    @Override
    public void close() {
        AgyCliClient agy = agyClient;
        agyClient = null;
        if (agy != null) {
            agy.close();
        }
        Process p = activeProcess;
        if (p != null && p.isAlive()) {
            p.destroy();
            try {
                if (!p.waitFor(5, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException e) {
                p.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Resolve the agent binary on PATH.
     */
    private static String resolveAgentBinary(String name) {
        return SubprocessAgentRunner.resolveAgentBinary(name);
    }
}
