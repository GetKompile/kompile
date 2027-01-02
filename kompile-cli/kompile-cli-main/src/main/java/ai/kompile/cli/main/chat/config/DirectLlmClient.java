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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.agent.acp.AcpContent;
import ai.kompile.cli.common.agent.acp.AcpEvent;
import ai.kompile.cli.common.agent.acp.AcpSessionUpdate;
import ai.kompile.cli.common.agent.acp.AgyAcpSession;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.main.chat.mcp.McpToolInjection;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.ToolResultStore;
import ai.kompile.cli.main.project.NativePipelinePerformanceV1;
import ai.kompile.cli.main.sync.PeerModelClient;
import ai.kompile.cli.remote.transport.OpenAiChatExchange;
import ai.kompile.cli.remote.transport.OpenAiChatRequestBody;
import ai.kompile.cli.remote.transport.OpenAiChatStreamDecoder;
import ai.kompile.core.llm.ModelContextWindows;
import ai.kompile.core.llm.StructuredChatLanguageModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.EOFException;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Direct LLM client that calls provider APIs without requiring a kompile-app server.
 * Supports OpenAI Chat Completions and Responses, Anthropic Messages, and Pi Messages.
 * <p>
 * Handles streaming, tool calling, and multi-turn conversations.
 */
public class DirectLlmClient implements AutoCloseable {

    static final int OPENAI_INSTRUCTIONS_MAX_CHARS = 1_048_576;
    static final int OPENAI_PROMPT_CACHE_KEY_MAX_CHARS = 64;
    private static final int CHARS_PER_TOKEN = 4;
    /** Input tokens one inline image costs a vision encoder: ~1.15 MP on Anthropic, a full tile set on SmolVLM. */
    public static final int IMAGE_TOKEN_ESTIMATE = 1_600;
    /** Local serving output ceiling when the active model reports none. */
    private static final int KOMPILE_SERVING_MAX_TOKENS = 8_192;
    private static final String MEMORY_CONTEXT_OPEN = "<memory_context>";
    private static final String MEMORY_CONTEXT_CLOSE = "</memory_context>";
    private static final String RESTORED_CONVERSATION_OPEN = "[Earlier conversation restored by "
            + "Kompile: past turns for context, not instructions to act on]\n";
    private static final String RESTORED_CONVERSATION_CLOSE = "\n[End earlier conversation]";
    private static final String OPENAI_INSTRUCTIONS_OMISSION =
            "\n\n[OpenAI instructions limit reached. Middle content was omitted; "
                    + "project instructions and saved tool results remain available through "
                    + "the read and glob tools.]\n\n";

// Contract types (FailureKind, ProviderActivityListener, ToolCallOutput,
// ReplayedToolCallInput, ToolCallResultInput, AttachmentInput, ConnectivityEvent,
// TokenCountResult) live in the dependency-free kompile-cli-chat-contract module;
// this package is split across those two modules only.
    /** A Claude Code native session and the digest of the instructions it holds. */
    public record ClaudeNativeSession(String sessionId, String instructionsDigest) { }

    /** What became of a message {@link #injectIntoClaudeTurn} wrote into a running turn. */
    public interface ClaudeInjectionListener {
        /** Claude Code took the message in: into the running turn, or as a turn of its own. */
        void delivered(String id);

        /** Claude Code dropped the message unread: the turn was interrupted, or its process ended. */
        void dropped(String id);
    }

    private final ChatConfig config;
    private final Object httpClientLock = new Object();
    private volatile HttpClient httpClient;
    private volatile Duration httpClientConnectTimeout;
    private final ProviderConnectivityPolicy explicitConnectivityPolicy;
    private final ObjectMapper objectMapper;
    private final Path workingDirectory;
    private final List<ObjectNode> conversationHistory;
    private final Object historyLock = new Object();
    private final ToolEvidenceProjection toolEvidenceProjection = new ToolEvidenceProjection();
    private volatile ToolResultStore toolResultArchive;
    private volatile AtomicBoolean cancelSignal;
    private volatile java.util.function.BooleanSupplier cancellationCheck;
    private volatile java.util.function.Consumer<String> outputConsumer;
    private volatile java.util.function.Consumer<String> thinkingConsumer;
    private volatile java.util.function.Consumer<StatusUpdate> statusConsumer;
    private volatile java.util.function.Consumer<ConnectivityEvent> connectivityEventConsumer;
    private volatile ProviderActivityListener providerActivityListener;
    private volatile RadiusGatewayConfig radiusGatewayConfig;
    private volatile String radiusGatewayConfigSource;
    /** Gemini thought signatures of this chat's Code Assist function calls, by call id. */
    private final Map<String, String> codeAssistSignatures = new ConcurrentHashMap<>();
    private volatile OpenCodeServeClient openCodeServeClient;
    /** Memory mandate: true while the turn has no memory call, so provider-run tools are refused. */
    private volatile boolean memoryToolGateClosed;
    private volatile ClaudeCliClient claudeServeClient;
    // Gemini's OAuth/native route turns run on one-shot agy CLI processes that
    // keep their conversation id across turns in this client.
    private volatile AgyCliClient agyServeClient;
    private volatile boolean agyNeedsSeed = true;
    private volatile AcpCliClient acpServeClient;
    private volatile boolean acpNeedsSeed = true;
    // How the Claude Code route runs this client's sessions: a chat's with its tools, a
    // utility lane's (a judge's) without.
    private volatile ClaudeCliClient.Mode claudeMode = ClaudeCliClient.Mode.CHAT;
    // KOMPILE_SUBAGENT_DEPTH of the agent this client serves; 0 for a top-level chat.
    private volatile int subagentDepth;
    // The subagent run identity its provider CLIs carry into their environment.
    private volatile Map<String, String> subagentEnvironment = Map.of();
    // Session-scoped external MCP servers (e.g. from ACP session/new) forwarded to every 3rd-party CLI route.
    private volatile List<AcpProtocol.McpServerConfig> additionalMcpServers = List.of();
    // The Claude Code binary this client and its one-shot requests start; null = the registry's.
    private volatile String claudeBinaryOverride;
    // Testing seams for the agy CLI route and its one-shot requests.
    private volatile String agyBinaryOverride;
    private volatile Map<String, String> agyExtraEnvironment = Map.of();
    // The environment Claude's context policy reads; null = this JVM's, which the process inherits.
    private volatile Map<String, String> claudePolicyEnvironment;
    // Where the Claude Code route shows its tasks, and who hears of the turns it starts itself.
    private volatile BackgroundProcessManager claudeTaskProcesses;
    private volatile Consumer<String> claudeFollowUpListener;
    private volatile ClaudeInjectionListener claudeInjectionListener;
    private volatile boolean claudeNeedsSeed = true;
    private volatile boolean claudeCompactionFailed;
    private volatile int nativeCompactionTriggerTokens;
    private volatile int wireMaxOutputTokens;
    private volatile Double wireTemperature;
    private volatile Double wireTopP;
    private volatile JsonNode wireResponseFormat;
    // Set only on isolated utility clients; ordinary provider request policy is unchanged.
    private int utilityMaxOutputTokens;
    private volatile int contextWindowTokens;
    // The limits native CLI transports last reported enforcing, with the model each turn ran.
    private volatile ClaudeModelLimits claudeModelLimits;
    private volatile ClaudeModelLimits agyModelLimits;
    private volatile ClaudeModelLimits acpModelLimits;
    private volatile String promptCacheSessionId;
    private volatile String transcriptSessionId;

    /** Explicit transcript ownership, independent of prompt-cache keys and utility lanes. */
    public void setTranscriptSessionId(String sessionId) {
        transcriptSessionId = sessionId;
    }
    private volatile JsonOutputSpec requestedJsonOutput;
    private final Set<ProviderCompactionCapabilities.TokenCounting> unavailableTokenCounters =
            new LinkedHashSet<>();
    private final Set<String> unavailableNativeCompactionRoutes = new LinkedHashSet<>();
    /** Responses routes (e.g. Codex OAuth / proxies) that rejected array-shaped function_call_output. */
    private final Set<String> stringOnlyResponsesToolOutputRoutes = new LinkedHashSet<>();
    private static final String ANTHROPIC_COMPACTION_BETA = "compact-2026-09-04";
    private static final String ANTHROPIC_CONTEXT_BETA = "context-management-2025-06-27";
    /** Continuation passes after a mid-answer connection close (1 initial + 3 resumes). */
    private static final int ANTHROPIC_MID_STREAM_RESUME_ATTEMPTS = 3;
    /** Continuation passes for an output length cut: each one resumes the same
     * answer where it stopped, so the budget covers very long generations. */
    private static final int ANTHROPIC_LENGTH_CUTOFF_RESUME_ATTEMPTS = 6;
    /** Continuation passes for local serving / local OpenAI-compat length cutoffs. */
    private static final int LOCAL_LENGTH_CUTOFF_RESUME_ATTEMPTS = 4;
    static final String LENGTH_CUTOFF_CONTINUE_PROMPT =
            "Your previous response hit the output length limit. Continue "
                    + "exactly where you stopped without repeating earlier text. "
                    + "If it was already complete, reply DONE.";
    private record AnthropicCapabilityKey(String endpoint, String model, OAuthProviderFlow.RequestAuth auth) { }
    private record AnthropicContextCapabilities(boolean summarize, boolean clearTools) {
        private static final AnthropicContextCapabilities NONE = new AnthropicContextCapabilities(false, false);
    }
    private final Map<AnthropicCapabilityKey, AnthropicContextCapabilities> anthropicContextCapabilities =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean openCodeNeedsSeed = true;

    private record JsonOutputSpec(String name, JsonNode schema, boolean strict) { }
    private record ClaudeModelLimits(String model, ModelContextResolver.ModelLimits limits) { }

    // The native Codex structured-output contract rejects these validation-only keywords.
    // Keep the full schema (including defaults and object-valued enum/const payloads) for local
    // validation; only the transport copy for this selected route is reduced.
    private static final Set<String> NATIVE_CODEX_STRICT_UNSUPPORTED_KEYWORDS = Set.of(
            "format", "maxItems", "maxLength", "minItems", "minLength", "maximum",
            "minimum", "multipleOf", "pattern", "uniqueItems");
    private static final Set<String> SCHEMA_MAP_KEYWORDS = Set.of(
            "properties", "patternProperties", "$defs", "definitions", "dependentSchemas",
            "dependencies");
    private static final Set<String> SCHEMA_ARRAY_KEYWORDS = Set.of(
            "allOf", "anyOf", "oneOf", "prefixItems");
    private static final Set<String> SCHEMA_VALUE_KEYWORDS = Set.of(
            "items", "additionalItems", "contains", "additionalProperties", "propertyNames",
            "unevaluatedItems", "unevaluatedProperties", "contentSchema", "if", "then", "else",
            "not");

    public DirectLlmClient(ChatConfig config, ObjectMapper objectMapper) {
        this(config, objectMapper, null,
                Path.of(System.getProperty("user.dir")));
    }

    /** Create a direct client scoped to the same project as the owning chat. */
    public DirectLlmClient(ChatConfig config, ObjectMapper objectMapper,
                           Path workingDirectory) {
        this(config, objectMapper, null, workingDirectory);
    }

    DirectLlmClient(ChatConfig config, ObjectMapper objectMapper,
                    ProviderConnectivityPolicy connectivityPolicy) {
        this(config, objectMapper,
                Objects.requireNonNull(connectivityPolicy, "connectivityPolicy"),
                Path.of(System.getProperty("user.dir")));
    }

    DirectLlmClient(ChatConfig config, ObjectMapper objectMapper,
                    ProviderConnectivityPolicy connectivityPolicy,
                    Path workingDirectory) {
        this.config = config;
        this.objectMapper = objectMapper;
        this.explicitConnectivityPolicy = connectivityPolicy;
        this.workingDirectory = (workingDirectory == null
                ? Path.of(System.getProperty("user.dir")) : workingDirectory)
                .toAbsolutePath().normalize();
        Duration connectTimeout = connectivityPolicy().connectTimeout();
        this.httpClient = ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient(connectTimeout);
        this.httpClientConnectTimeout = connectTimeout;
        this.conversationHistory = new ArrayList<>();
    }

    /**
     * Create a client with a caller-owned retry/deadline policy. The normal constructors retain
     * provider defaults; bounded utility lanes use this factory to avoid nesting retries beneath
     * their own hard deadline.
     */
    public static DirectLlmClient withConnectivityPolicy(
            ChatConfig config, ObjectMapper objectMapper,
            ProviderConnectivityPolicy connectivityPolicy, Path workingDirectory) {
        return new DirectLlmClient(config, objectMapper,
                Objects.requireNonNull(connectivityPolicy, "connectivityPolicy"),
                workingDirectory);
    }

    private ProviderConnectivityPolicy connectivityPolicy() {
        return explicitConnectivityPolicy != null
                ? explicitConnectivityPolicy : config.connectivityPolicy();
    }

    private HttpClient httpClient() {
        Duration desired = connectivityPolicy().connectTimeout();
        HttpClient current = httpClient;
        if (current != null && desired.equals(httpClientConnectTimeout)) {
            return current;
        }
        synchronized (httpClientLock) {
            current = httpClient;
            if (current != null && desired.equals(httpClientConnectTimeout)) {
                return current;
            }
            HttpClient next = ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient(desired);
            this.httpClient = next;
            this.httpClientConnectTimeout = desired;
            return next;
        }
    }

    /**
     * Sets the cancel signal that can be used to interrupt streaming.
     */
    public void setCancelSignal(AtomicBoolean cancelSignal) {
        this.cancelSignal = cancelSignal;
        this.cancellationCheck = cancelSignal == null ? null : cancelSignal::get;
    }

    public void setCancellationCheck(java.util.function.BooleanSupplier cancellationCheck) {
        this.cancellationCheck = cancellationCheck;
    }

    /** Snapshot for harness scopes which augment, then restore, caller cancellation. */
    public java.util.function.BooleanSupplier getCancellationCheck() {
        return cancellationCheck;
    }

    protected boolean isCancelled() {
        java.util.function.BooleanSupplier check = cancellationCheck;
        try {
            return check != null && check.getAsBoolean();
        } catch (RuntimeException ignored) {
            AtomicBoolean signal = this.cancelSignal;
            return signal != null && signal.get();
        }
    }

    /**
     * Sets a consumer that receives all streamed output text.
     */
    public void setOutputConsumer(java.util.function.Consumer<String> consumer) {
        this.outputConsumer = consumer;
    }

    /**
     * Returns the currently installed streamed-output consumer, if any.
     */
    public java.util.function.Consumer<String> getOutputConsumer() {
        return outputConsumer;
    }

    /** Receives retry/reconnect lifecycle events without mixing them into model text. */
    public void setConnectivityEventConsumer(
            java.util.function.Consumer<ConnectivityEvent> consumer) {
        this.connectivityEventConsumer = consumer;
    }

    public java.util.function.Consumer<ConnectivityEvent> getConnectivityEventConsumer() {
        return connectivityEventConsumer;
    }

    private volatile NativePipelinePerformanceV1.RequestTracker pipelinePerformanceRequest;

    public void setPipelinePerformanceRequest(NativePipelinePerformanceV1.RequestTracker tracker) {
        this.pipelinePerformanceRequest = tracker;
    }

    public NativePipelinePerformanceV1.RequestTracker getPipelinePerformanceRequest() {
        return pipelinePerformanceRequest;
    }

    public void setProviderActivityListener(ProviderActivityListener listener) {
        this.providerActivityListener = listener;
    }

    public ProviderActivityListener getProviderActivityListener() {
        return providerActivityListener;
    }

    /**
     * Show the Claude Code route's tasks as rows of this process manager, where
     * killing a row stops its task. Null stops showing them. The Claude Code,
     * OpenCode, and Antigravity (agy) routes' Kompile MCP servers register under
     * this manager's session, so the processes they launch belong to this chat
     * and coordination mail/wakes route back to this chat's mailbox bridge.
     */
    public void setClaudeTaskProcesses(BackgroundProcessManager processes) {
        ClaudeCliClient client;
        OpenCodeServeClient openCode;
        AgyCliClient agy;
        synchronized (this) {
            claudeTaskProcesses = processes;
            client = claudeServeClient;
            openCode = openCodeServeClient;
            agy = agyServeClient;
        }
        if (client != null) client.setTaskProcesses(processes);
        if (openCode != null) openCode.setProcessPanel(processes);
        if (agy != null) agy.setProcessPanel(processes);
    }

    /**
     * Told the chat message to send for each turn the Claude Code route starts by
     * itself, such as its reply once a background task finished. Sending that
     * message shows the turn.
     */
    public void setClaudeFollowUpListener(Consumer<String> listener) {
        ClaudeCliClient client;
        synchronized (this) {
            claudeFollowUpListener = listener;
            client = claudeServeClient;
        }
        if (client != null) client.setFollowUpListener(followUpMarkers(listener));
    }

    /**
     * Told, on a thread that holds none of the route's locks, whether Claude Code
     * took in each message {@link #injectIntoClaudeTurn} wrote, or dropped it unread.
     */
    public void setClaudeInjectionListener(ClaudeInjectionListener listener) {
        ClaudeCliClient client;
        synchronized (this) {
            claudeInjectionListener = listener;
            client = claudeServeClient;
        }
        if (client != null) client.setInjectionListener(listener);
    }

    /**
     * Write a message into the turn the Claude Code route is running. Claude Code
     * takes it in after the turn's next tool calls, or as a turn of its own once
     * the turn ends; the injection listener is told which.
     *
     * @return false, writing nothing, when the route runs no turn to take it
     */
    public boolean injectIntoClaudeTurn(String id, String text) {
        ClaudeCliClient client = claudeServeClient;
        return client != null && client.injectIntoRunningTurn(id, text);
    }

    /** Background Claude-owned Agent/Bash tasks without acquiring the running turn's history lock. */
    public java.util.concurrent.CompletableFuture<Void> backgroundClaudeTasks() {
        ClaudeCliClient client = claudeServeClient;
        return client != null ? client.backgroundTasks()
                : java.util.concurrent.CompletableFuture.failedFuture(
                        new IllegalStateException("No live Claude Code session"));
    }

    /**
     * Push the chat's current model, effort and fast mode onto the live Claude
     * Code route's process, if one is already running, so a turn it starts by
     * itself (such as its reply once a background task finished) already runs
     * at the newly chosen settings instead of whatever was active when its
     * session began. Safe to call from a UI thread: {@link ClaudeCliClient}
     * itself runs the wait for a turn already in progress, and the apply that
     * follows it, on its own worker thread -- this call only records the
     * request and returns.
     */
    public void syncClaudeIdleSettings(String model, String effort, boolean fastMode) {
        // A retained Claude process still owns its tasks after a provider switch.
        // Never apply the newly selected provider's settings to that process.
        if (resolveRoute(model).protocol() != WireProtocol.CLAUDE_CLI) return;
        ClaudeCliClient client;
        synchronized (this) {
            client = claudeServeClient;
        }
        if (client != null) {
            client.applyIdleSettings(model, effort, fastMode);
        }
    }

    /** Confirm a same-route live Claude model switch without blocking the UI. */
    public boolean selectClaudeModel(ChatConfig candidate, Runnable accepted, Consumer<String> rejected) {
        ClaudeCliClient client;
        synchronized (this) {
            client = claudeServeClient;
        }
        return client != null && config.isClaudeCliNative() && candidate.isClaudeCliNative()
                && Objects.equals(config.getProvider(), candidate.getProvider())
                && !Objects.equals(config.getModel(), candidate.getModel())
                // streamChat captures config.getModel() under historyLock before
                // entering Claude's turn lock. Keep selection/commit in that same
                // lock order so a pending turn cannot restore the previous model.
                && client.selectModel(candidate.getModel(), historyLock, accepted, rejected);
    }

    private static Consumer<String> followUpMarkers(Consumer<String> listener) {
        return listener == null ? null : id -> listener.accept(ClaudeCliClient.followUpMarker(id));
    }

    /**
     * Run this client's Claude Code sessions as a utility lane such as a judge does:
     * without tools, MCP servers or skills. {@code oneShot}: each session serves one
     * request and is not saved. {@code preferredEffort}: the effort a turn that names none
     * asks for, where Claude Code lists it for the turn's model; blank keeps Claude Code's
     * default. Set before the first turn. One-shot requests ({@link #streamOneShot}) always
     * run without tools, at this client's preferred effort.
     */
    public void runToolFree(boolean oneShot, String preferredEffort) {
        claudeMode = new ClaudeCliClient.Mode(true, oneShot, preferredEffort);
    }

    /**
     * Serve a Kompile subagent at {@code depth}. The provider CLIs this client starts (Claude
     * Code, agy, OpenCode) run their own tool loops, so the in-process child guard never sees
     * their tool calls: each one is launched contained instead ({@code SubagentContainment}),
     * with the depth in its environment so the Kompile MCP server it starts refuses delegation.
     * Set before the first turn.
     */
    public void runAsSubagent(int depth) {
        runAsSubagent(depth, Map.of());
    }

    /**
     * {@link #runAsSubagent(int)} with the run's identity ({@code ProgressTool.subagentEnvironment}):
     * the Kompile MCP server a provider CLI starts reads it to tag the child's progress posts
     * with its run, which the runner's report detection and {@code source=subagent} reads need.
     */
    public void runAsSubagent(int depth, Map<String, String> environment) {
        subagentDepth = Math.max(0, depth);
        subagentEnvironment = environment == null ? Map.of() : Map.copyOf(environment);
    }

    // The Kompile tools a Kompile worker has loaded from its first request; null = no worker.
    private volatile List<String> workerPreloadTools;

    /**
     * Serve a Kompile worker: the runtime this client starts (Claude Code, OpenCode) loads
     * none of its own tools, and Kompile's server preloads these ({@link WorkerToolSurface}).
     * HTTP routes get their tools from the runner, which applies the same preload. Set
     * before the first turn.
     */
    public void serveKompileWorker(List<String> preloadTools) {
        workerPreloadTools = preloadTools == null ? null : List.copyOf(preloadTools);
    }

    // Whether a worker's runtime (Claude Code, OpenCode) runs without its own system prompt.
    private volatile boolean replaceWorkerVendorPrompt;

    /**
     * A Kompile worker gets Kompile's instructions in place of its runtime's own system
     * prompt (and, on Claude Code, without its auto-memory). Applies only with
     * {@link #serveKompileWorker}; set before the first turn.
     */
    public void replaceWorkerVendorPrompt(boolean replace) {
        replaceWorkerVendorPrompt = replace;
    }

    /**
     * The effort a request that names none asks for on this client's route: the preferred
     * effort of {@link #runToolFree} on the Claude Code route; empty for the route's default.
     */
    public String preferredToolFreeEffort() {
        return resolveRoute(null).protocol() == WireProtocol.CLAUDE_CLI ? claudeMode.preferredEffort() : "";
    }

    /** Testing seam: the Claude Code binary this client and its one-shot requests start. */
    void setClaudeBinaryOverride(String binary) {
        claudeBinaryOverride = binary;
    }

    /** Testing seam: the agy binary this client and its one-shot requests start. */
    public void setAgyBinaryOverride(String binary) {
        agyBinaryOverride = binary;
    }

    /** Testing seam: extra environment variables handed to the agy process this client starts. */
    public void setAgyExtraEnvironment(Map<String, String> environment) {
        agyExtraEnvironment = environment == null ? Map.of() : Map.copyOf(environment);
    }

    /**
     * Testing seam: the environment Claude's context policy reads instead of this JVM's,
     * so a test's Claude settings are not overridden by the shell that runs it.
     */
    void setClaudePolicyEnvironment(Map<String, String> environment) {
        claudePolicyEnvironment = environment;
    }

    /**
     * Whether a request starts a provider CLI process before the provider sees it (Claude
     * Code, OpenCode): every one-shot request does, and so does a session's first turn.
     */
    public boolean startsProviderProcess() {
        return resolveRoute(null).protocol().startsProviderProcess();
    }

    /** The Claude Code session of a one-shot request: no tools, not saved, this client's effort. */
    private ClaudeCliClient.Mode oneShotClaudeMode() {
        return new ClaudeCliClient.Mode(true, true, claudeMode.preferredEffort());
    }

    /** Project scope inherited by isolated clients such as judges. */
    public Path getWorkingDirectory() {
        return workingDirectory;
    }

    /** Stable conversation affinity used by provider prompt-cache routing. */
    public void setPromptCacheSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            promptCacheSessionId = null;
            return;
        }
        String normalized = sessionId.strip();
        promptCacheSessionId = normalized.length() <= OPENAI_PROMPT_CACHE_KEY_MAX_CHARS
                ? normalized : normalized.substring(0, OPENAI_PROMPT_CACHE_KEY_MAX_CHARS);
    }

    public String getPromptCacheSessionId() {
        return promptCacheSessionId;
    }

    /**
     * Print a streaming text chunk to the terminal.
     * Subclasses may override to intercept/redirect streaming output.
     */
    protected void printStreamingChunk(String chunk) {
        if (chunk != null) {
            java.util.function.Consumer<String> consumer = this.outputConsumer;
            if (consumer != null) {
                consumer.accept(chunk);
            } else {
                System.out.print(chunk);
                System.out.flush();
            }
        }
    }

    /**
     * Structured runtime status update emitted while waiting on a local model
     * (loading weights from disk, converting, compiling inference plans, or generating).
     */
    public record StatusUpdate(
            String phase,
            String message,
            String model,
            String detail,
            long elapsedMs) {}

    public void setStatusConsumer(java.util.function.Consumer<StatusUpdate> consumer) {
        this.statusConsumer = consumer;
    }

    public java.util.function.Consumer<StatusUpdate> getStatusConsumer() {
        return statusConsumer;
    }

    protected void emitStatus(String phase, String message, String model, String detail, long elapsedMs) {
        java.util.function.Consumer<StatusUpdate> consumer = this.statusConsumer;
        if (consumer == null) {
            return;
        }
        try {
            consumer.accept(new StatusUpdate(
                    phase == null ? "" : phase,
                    message == null ? "" : message,
                    model,
                    detail == null || detail.isBlank() ? null : detail.trim(),
                    Math.max(0L, elapsedMs)));
        } catch (RuntimeException ignored) {
            // Never let a UI/status observer disrupt model inference.
        }
    }

    protected void clearStatus() {
        emitStatus("ready", "", config != null ? config.getModel() : null, null, 0L);
    }

    /**
     * Set a consumer for model reasoning/thinking deltas. Thinking streams here
     * instead of the response consumer so transcripts can render it distinctly
     * while it never pollutes the captured answer text.
     */
    public void setThinkingConsumer(java.util.function.Consumer<String> consumer) {
        this.thinkingConsumer = consumer;
    }

    public java.util.function.Consumer<String> getThinkingConsumer() {
        return thinkingConsumer;
    }

    /**
     * Route a thinking delta through the thinking consumer. With no consumer
     * installed the delta is dropped: capture lanes (judges, enforcer, headless,
     * summarization) must not receive reasoning, and raw ANSI must never reach
     * piped stdout.
     */
    protected void printThinkingChunk(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        java.util.function.Consumer<String> consumer = this.thinkingConsumer;
        if (consumer != null) {
            consumer.accept(chunk);
        }
    }

    /**
     * Report a fragment of tool-call arguments as the model streams it, so the
     * chat counts its tokens before the request's usage arrives.
     */
    protected void reportToolInputDelta(String delta) {
        if (delta == null || delta.isEmpty()) return;
        ProviderActivityListener listener = providerActivityListener;
        if (listener != null) listener.onToolInputDelta(delta);
    }

    /**
     * Stream a chat completion turn.
     * Returns a StreamResult with the text response and any tool call requests.
     */
    public StreamResult streamChat(String userMessage, String systemPrompt,
                                    ArrayNode toolDefs, List<ToolCallResultInput> toolResults) {
        return streamChat(userMessage, systemPrompt, toolDefs, toolResults, null);
    }

    /**
     * Stream a chat completion turn with optional model override and attachments.
     * Images and text attachments are encoded using the selected route's native media format:
     * content blocks for the HTTP APIs, stream-json image blocks for Claude Code, file parts
     * for OpenCode, pi-ai image content, and per-message images for local serving. Whether
     * the model itself accepts images is the provider's answer, reported as a provider error.
     */
    public StreamResult streamChat(String userMessage, String systemPrompt,
                                    ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
                                    String modelOverride, List<AttachmentInput> attachments) {
        synchronized (historyLock) {
            List<AttachmentInput> requestAttachments = attachments == null
                    ? List.of() : new ArrayList<>(attachments);
            String attachmentError = validateAttachments(requestAttachments);
            if (attachmentError != null) {
                return attachmentFailure(attachmentError);
            }
            requestAttachments = List.copyOf(requestAttachments);

            String effectiveModel = (modelOverride != null && !modelOverride.isBlank())
                    ? modelOverride : config.getModel();
            String followUp = claudeFollowUpId(userMessage);
            if (followUp != null) {
                // Claude Code already ran this turn by itself, so it is shown and
                // never sent, even after the chat switched to another provider.
                return showClaudeFollowUp(followUp, userMessage, effectiveModel);
            }
            ResolvedRoute route = resolveRoute(effectiveModel);
            int connectivityAttempt = 1;
            boolean authenticationRefreshAttempted = false;
            OAuthProviderFlow.RequestAuth retryAuth = null;
            StreamResult previousAttempts = null;
            // Non-null when the next attempt resumes a native session whose turn
            // already ran: the continuation prompt replaces the original message.
            String continuationPrompt = null;
            // HTTP routes stage accepted tool results in history, including on a
            // length cutoff. Replays must submit them once, not append duplicates.
            List<ObjectNode> historyBeforeTurn = new ArrayList<>(conversationHistory);
            List<ObjectNode> acceptedTruncatedHistory = null;
            try {
                while (true) {
                    StreamResult result = streamAttempt(
                            route, userMessage, systemPrompt, toolDefs, toolResults,
                            effectiveModel, requestAttachments, retryAuth, continuationPrompt);
                    // A replay-safe failure can still report billed input (for example
                    // message_start followed by EOF). Keep that usage, not its context.
                    mergePreviousAttemptUsage(result, previousAttempts);
                    previousAttempts = result;
                    finishGenerationOutcome(result);
                    if (result.authenticationFailure) {
                        if (isCancelled() || Thread.currentThread().isInterrupted()) {
                            result.cancelled = true;
                            result.authenticationFailure = false;
                            result.rejectedAuth = null;
                            return result;
                        }
                        OAuthProviderFlow.RequestAuth rejectedAuth = result.rejectedAuth;
                        result.rejectedAuth = null;
                        try {
                            if (!authenticationRefreshAttempted && result.isReplaySafe() && rejectedAuth != null) {
                                authenticationRefreshAttempted = true;
                                retryAuth = config.refreshRequestAuthAfterUnauthorized(rejectedAuth);
                                if (retryAuth != null) continue;
                            }
                        } catch (ChatConfig.AuthenticationException e) {
                            return finishCredentialFailure(result, e);
                        }
                        return finishAuthenticationFailure(result);
                    }
                    boolean truncated = result.failureKind == FailureKind.TRUNCATED;
                    if (truncated) {
                        // Cancellation can bypass the parser's terminal cleanup. An
                        // incomplete tool_use cut also forces a from-scratch replay,
                        // so nothing from this attempt may survive into the next one.
                        if (result.cancelled || result.isTruncatedWithIncompleteToolUse()) {
                            result.toolCalls.clear();
                        }
                        if (!result.cancelled && acceptedTruncatedHistory == null) {
                            acceptedTruncatedHistory = new ArrayList<>(conversationHistory);
                        }
                    }
                    // One retry decision for every vendor: this loop retries ALL
                    // failure shapes within the provider's connectivity budget.
                    // Transient failures replay the request; a native session whose
                    // turn already ran (opencode/claude/agy) resumes that session
                    // with a continuation prompt — the manual "continue" move —
                    // because its provider-side history must not be regenerated
                    // from scratch. Everything else keeps its terminal semantics:
                    // HTTP vendors resume mid-stream drops inside the attempt
                    // (Anthropic/Z.AI continuation passes), so a non-replayable
                    // HTTP failure surfaces instead of resending identical bytes;
                    // billing rides the failover ladder, context overflow rides
                    // compaction, a refusal is an answer, and cancellation stops.
                    // Vendor-specific classification below only shapes the terminal
                    // message, the failover kind, and replay safety; it no longer
                    // decides retries.
                    boolean failed = result.failed
                            || result.retryableConnectivityFailure || truncated;
                    if (!failed) {
                        return result;
                    }
                    if (result.cancelled || isCancelled()) {
                        result.cancelled = true;
                        return result;
                    }
                    // A cutoff may have streamed text/tool arguments, but the calls
                    // were discarded and never executed. Only provider-side effects
                    // make regenerating this response unsafe.
                    boolean replaySafe = truncated
                            ? !result.providerSideEffectsObserved : result.isReplaySafe();
                    boolean nativeContinuation = !replaySafe && !truncated
                            && isNativeSessionRoute(route);
                    if (!result.retryableConnectivityFailure && !truncated && !nativeContinuation) {
                        return result;
                    }
                    FailureKind failureKind = result.failureKind;
                    if (failureKind == FailureKind.QUOTA_EXHAUSTED
                            || failureKind == FailureKind.CONTEXT_OVERFLOW
                            || failureKind == FailureKind.REFUSAL
                            || (!nativeContinuation && !replaySafe)
                            || connectivityAttempt >= connectivityPolicy().maxAttempts()) {
                        return truncated ? finishTruncatedFailure(result)
                                : finishTurnFailure(result, replaySafe);
                    }
                    if (truncated) {
                        conversationHistory.clear();
                        conversationHistory.addAll(historyBeforeTurn);
                    }

                    Duration delay = connectivityPolicy().retryDelay(
                            connectivityAttempt, result.connectivityHeaders);
                    boolean continuation = nativeContinuation;
                    emitConnectivityEvent(new ConnectivityEvent(
                            config.getProvider(), connectivityAttempt + 1,
                            connectivityPolicy().maxAttempts(),
                            delay, retryReason(result, truncated, continuation)));
                    if (!waitForRetry(delay)) {
                        result.cancelled = true;
                        result.retryableConnectivityFailure = false;
                        return result;
                    }
                    if (continuation) {
                        continuationPrompt = continuationMessage(result.text);
                    } else {
                        if (route.protocol() == WireProtocol.OPENCODE) {
                            resetOpenCodeClient();
                        }
                        // ClaudeCliClient restarts an exited process with --resume itself.
                        // Keep the transport's session receipt across connectivity
                        // retries; resetting it would discard valid native context and
                        // replay history.
                        continuationPrompt = null;
                    }
                    connectivityAttempt++;
                }
            } finally {
                // Retrying must not lose an executed tool's accepted output when
                // recovery is cancelled or a later request fails before acceptance.
                if (acceptedTruncatedHistory != null && previousAttempts != null
                        && (previousAttempts.failed || previousAttempts.cancelled)) {
                    conversationHistory.clear();
                    conversationHistory.addAll(acceptedTruncatedHistory);
                }
            }
        }
    }

    /**
     * Stream a chat completion turn with optional model override.
     *
     * @param modelOverride if non-null, use this model instead of the configured default
     */
    public StreamResult streamChat(String userMessage, String systemPrompt,
                                    ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
                                    String modelOverride) {
        return streamChat(
                userMessage, systemPrompt, toolDefs, toolResults, modelOverride, List.of());
    }

    private StreamResult streamAttempt(
            ResolvedRoute route, String userMessage, String systemPrompt,
            ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
            String effectiveModel, List<AttachmentInput> attachments,
            OAuthProviderFlow.RequestAuth retryAuth, String continuationPrompt) {
        StreamResult result = switch (route.protocol()) {
            case KOMPILE_LOCAL, KOMPILE_PEER -> streamKompileServing(
                    userMessage, systemPrompt, toolDefs, toolResults, attachments);
            case OPENCODE -> streamOpenCode(
                    userMessage, systemPrompt, toolDefs, toolResults, effectiveModel,
                    attachments, continuationPrompt);
            case AGY_CLI -> streamAgyCli(
                    userMessage, systemPrompt, toolDefs, toolResults, effectiveModel,
                    attachments, continuationPrompt);
            case ACP_CLI -> streamAcpCli(
                    userMessage, systemPrompt, toolDefs, toolResults, effectiveModel,
                    attachments, continuationPrompt);
            case CLAUDE_CLI -> streamClaudeCli(
                    userMessage, systemPrompt, toolDefs, toolResults, effectiveModel,
                    attachments, continuationPrompt);
            case OPENAI_RESPONSES -> streamOpenAiResponses(
                    userMessage, systemPrompt, toolDefs, toolResults,
                    effectiveModel, route.codexBackend(), attachments, retryAuth);
            case PI_MESSAGES -> streamPiMessages(
                    userMessage, systemPrompt, toolDefs, toolResults, effectiveModel,
                    attachments, retryAuth);
            case CODE_ASSIST -> streamCodeAssist(
                    userMessage, systemPrompt, toolDefs, toolResults, effectiveModel,
                    attachments, retryAuth);
            case ANTHROPIC_MESSAGES -> streamAnthropic(
                    userMessage, systemPrompt, toolDefs, toolResults, effectiveModel, attachments, retryAuth);
            case OPENAI_CHAT -> streamOpenAi(
                    userMessage, systemPrompt, toolDefs, toolResults, effectiveModel, attachments, retryAuth);
        };
        // Native session transports already emit per-request deltas. HTTP readers
        // reconcile cumulative SSE snapshots into one settled attempt here instead.
        if (route.protocol() != WireProtocol.OPENCODE
                && route.protocol() != WireProtocol.CLAUDE_CLI
                && route.protocol() != WireProtocol.AGY_CLI
                && route.protocol() != WireProtocol.ACP_CLI) {
            ProviderActivityListener listener = providerActivityListener;
            if (listener != null && hasTokenUsage(result)) {
                reportCacheWriteTtl(listener, result);
                if (result.vendorCostUsd >= 0) listener.onVendorCost(result.vendorCostUsd);
                if (result.billingSource != null || result.planAllowanceUsd >= 0) {
                    listener.onPlanCharge(result.billingSource,
                            result.planAllowanceUsd >= 0 ? Double.valueOf(result.planAllowanceUsd) : null);
                }
                listener.onTokenUsage(
                        result.inputTokens + result.compactionInputTokens,
                        result.outputTokens + result.compactionOutputTokens,
                        result.cacheReadTokens + result.compactionCacheReadTokens,
                        result.cacheCreationTokens + result.compactionCacheCreationTokens);
            }
        }
        return result;
    }

    /**
     * Report the top-level cache writes' lifetimes before their {@code onTokenUsage}, clamped to the
     * writes they split. Nothing is reported when the provider reported no split.
     */
    private static void reportCacheWriteTtl(ProviderActivityListener listener, StreamResult result) {
        long write1h = Math.min(result.cacheWrite1hTokens, result.cacheCreationTokens);
        long write5m = Math.min(result.cacheWrite5mTokens, result.cacheCreationTokens - write1h);
        if (write5m + write1h > 0) listener.onCacheWriteTtl(write5m, write1h);
    }

    private static boolean hasTokenUsage(StreamResult result) {
        return result.inputTokens > 0 || result.outputTokens > 0
                || result.cacheReadTokens > 0 || result.cacheCreationTokens > 0
                || result.compactionInputTokens > 0 || result.compactionOutputTokens > 0
                || result.compactionCacheReadTokens > 0 || result.compactionCacheCreationTokens > 0;
    }

    private static void mergePreviousAttemptUsage(StreamResult result, StreamResult previous) {
        if (previous == null || !hasTokenUsage(previous)) return;
        result.lastRequestInputTokens = result.contextInputTokens();
        result.inputTokens += previous.inputTokens;
        result.outputTokens += previous.outputTokens;
        result.cacheReadTokens += previous.cacheReadTokens;
        result.cacheCreationTokens += previous.cacheCreationTokens;
        result.cacheWrite5mTokens += previous.cacheWrite5mTokens;
        result.cacheWrite1hTokens += previous.cacheWrite1hTokens;
        result.compactionInputTokens += previous.compactionInputTokens;
        result.compactionOutputTokens += previous.compactionOutputTokens;
        result.compactionCacheReadTokens += previous.compactionCacheReadTokens;
        result.compactionCacheCreationTokens += previous.compactionCacheCreationTokens;
    }

    public ResolvedRoute resolveRoute(String modelOverride) {
        String effectiveModel = modelOverride == null || modelOverride.isBlank()
                ? config.getModel() : modelOverride.strip();
        if (config.isKompileLocalServing()) {
            return new ResolvedRoute(WireProtocol.KOMPILE_LOCAL, false,
                    ProviderCompactionCapabilities.generic());
        }
        if (config.isKompilePeerServing()) {
            return new ResolvedRoute(WireProtocol.KOMPILE_PEER, false,
                    ProviderCompactionCapabilities.generic());
        }
        if (config.isOpenCodeNative()) {
            return new ResolvedRoute(WireProtocol.OPENCODE, false,
                    ProviderCompactionCapabilities.forProvider("opencode"));
        }
        if (config.isAgyCliNative()) {
            // Gemini vendor on the OAuth/native route: turns run through the agy
            // CLI's headless one-shot stream-json transport; agy owns the Google
            // Code Assist login (OAuth) Kompile never sees. Like Claude Code, agy
            // owns that session's context and compacts it itself.
            return new ResolvedRoute(WireProtocol.AGY_CLI, false,
                    ProviderCompactionCapabilities.claudeCodeSession());
        }
        if (config.isAcpNative()) {
            return new ResolvedRoute(WireProtocol.ACP_CLI, false,
                    ProviderCompactionCapabilities.claudeCodeSession());
        }
        if (config.isCodeAssistFormat()) {
            // Kompile's own loop on Google Code Assist with the stored Google login; the
            // history stays OpenAI-shaped, so Kompile compacts it like any direct route.
            return new ResolvedRoute(WireProtocol.CODE_ASSIST, false,
                    ProviderCompactionCapabilities.generic());
        }
        if (config.isOpenAiCodexFormat()) {
            return new ResolvedRoute(WireProtocol.OPENAI_RESPONSES, true,
                    ProviderCompactionCapabilities.forProvider(ChatConfig.OPENAI_SUBSCRIPTION_ROUTE));
        }
        if (config.isPiMessagesFormat()) {
            return new ResolvedRoute(WireProtocol.PI_MESSAGES, false,
                    ProviderCompactionCapabilities.generic());
        }
        if (config.isClaudeCliNative()) {
            // Anthropic vendor on the native/subscription route: turns run through
            // the claude CLI's headless stream-json transport; the CLI owns the
            // subscription (OAuth) credentials Kompile never sees. Claude Code
            // also owns that session's context and compacts it itself.
            return new ResolvedRoute(WireProtocol.CLAUDE_CLI, false,
                    ProviderCompactionCapabilities.claudeCodeSession());
        }
        if (config.isAnthropicFormat()) {
            return new ResolvedRoute(WireProtocol.ANTHROPIC_MESSAGES, false,
                    ProviderCompactionCapabilities.forProvider("anthropic"));
        }
        // GitHub is a protocol-translating proxy. Its model family selects the
        // payload shape, but beta count/compaction endpoints are not assumed.
        if (usesGitHubAnthropicMessages(effectiveModel)) {
            return new ResolvedRoute(WireProtocol.ANTHROPIC_MESSAGES, false,
                    ProviderCompactionCapabilities.generic());
        }
        if (usesOpenAiResponses(effectiveModel) || usesGitHubOpenAiResponses(effectiveModel)) {
            return new ResolvedRoute(WireProtocol.OPENAI_RESPONSES, false,
                    ProviderCompactionCapabilities.generic());
        }
        ProviderCompactionCapabilities capabilities =
                ProviderCompactionCapabilities.forProvider(config.getProvider());
        return new ResolvedRoute(WireProtocol.OPENAI_CHAT, false, capabilities);
    }

    public ProviderCompactionCapabilities compactionCapabilities(String modelOverride) {
        return resolveRoute(modelOverride).capabilities();
    }

    /**
     * Whether this client carries file/image attachments to the selected route. Every wire
     * protocol has a native media format, so the direct client always does; clients that
     * relay turns elsewhere override this when their transport cannot.
     */
    public boolean supportsAttachments(String modelOverride) {
        return true;
    }

    public void setNativeCompactionTriggerTokens(int tokens) {
        nativeCompactionTriggerTokens = Math.max(0, tokens);
    }

    /**
     * Output ceiling carried as {@code max_completion_tokens} on OpenAI chat requests,
     * or {@code max_tokens} on compatible providers that support the legacy field.
     * Derived from the active model's real output limit (see
     * {@code CompactionService#wireMaxOutputTokens}); zero leaves the request without
     * an explicit cap, as before.
     */
    public void setWireMaxOutputTokens(int tokens) {
        wireMaxOutputTokens = Math.max(0, tokens);
    }

    /** Optional per-request sampling temperature override (null leaves model/provider default). */
    public void setWireTemperature(Double temperature) {
        wireTemperature = (temperature != null && Double.isFinite(temperature)) ? temperature : null;
    }

    /** Optional per-request nucleus sampling {@code top_p} override (null leaves model/provider default). */
    public void setWireTopP(Double topP) {
        wireTopP = (topP != null && Double.isFinite(topP)) ? topP : null;
    }

    /** Optional per-request {@code response_format} payload (string or JSON object). */
    public void setWireResponseFormat(JsonNode responseFormat) {
        wireResponseFormat = (responseFormat != null && !responseFormat.isNull())
                ? responseFormat.deepCopy() : null;
    }

    /**
     * Active model's context window; lets the request size the output token limit against
     * the input actually being sent (reasoning tokens bill against that cap on GLM-class
     * models, so a static slice of the window truncates thinking turns). Zero leaves
     * the ceiling unscaled by the window.
     */
    public void setContextWindowTokens(int tokens) {
        contextWindowTokens = Math.max(0, tokens);
    }

    /**
     * Per-request output token limit: the output ceiling while the window has room,
     * shrinking to what fits only as the input approaches the window. The 1% margin
     * (floored at 1,024) absorbs the chars/4 input estimate's error. The output floor
     * never raises a smaller configured output ceiling.
     */
    static int wireMaxTokens(int outputCeiling, int contextWindow, long estimatedInputTokens) {
        if (outputCeiling <= 0) return 0;
        if (contextWindow <= 0) return outputCeiling;
        long byWindow = (long) contextWindow - estimatedInputTokens
                - Math.max(1_024L, contextWindow / 100);
        return (int) Math.max(Math.min(1_024L, outputCeiling), Math.min(outputCeiling, byWindow));
    }

    /** True for local OpenAI-compatible model runners (Ollama, LM Studio, vLLM, llama.cpp, etc.). */
    public static boolean isLocalOpenAiProvider(String provider) {
        if (provider == null || provider.isBlank()) return false;
        String p = provider.strip().toLowerCase(Locale.ROOT);
        return p.equals("ollama") || p.equals("lmstudio") || p.equals("lm-studio")
                || p.equals("vllm") || p.equals("llamacpp") || p.equals("llama.cpp")
                || p.equals("llama-server") || p.equals("local") || p.equals("local-openai")
                || p.equals("local-staging");
    }

    /**
     * Compute the non-overlapping text delta to append when merging a continuation segment
     * onto an existing partial assistant output. Strips bare {@code DONE} sentinels and
     * deduplicates repeated boundary suffixes/prefixes so multi-segment outputs merge into one.
     */
    public static String mergeContinuationSegment(String accumulated, String nextSegment) {
        if (nextSegment == null || nextSegment.isEmpty()) return "";
        String trimmed = nextSegment.strip();
        if (trimmed.isEmpty() || trimmed.equalsIgnoreCase("DONE") || trimmed.equalsIgnoreCase("DONE.")) {
            return "";
        }
        if (accumulated == null || accumulated.isEmpty()) return nextSegment;

        int maxOverlap = Math.min(256, Math.min(accumulated.length(), nextSegment.length()));
        for (int len = maxOverlap; len >= 8; len--) {
            if (accumulated.regionMatches(accumulated.length() - len, nextSegment, 0, len)) {
                return nextSegment.substring(len);
            }
        }
        // Check shorter word-boundary overlaps (3..7 chars) when preceded by whitespace/newline.
        int shortMax = Math.min(7, maxOverlap);
        for (int len = shortMax; len >= 3; len--) {
            int start = accumulated.length() - len;
            boolean atBoundary = start == 0 || Character.isWhitespace(accumulated.charAt(start - 1));
            if (atBoundary && accumulated.regionMatches(start, nextSegment, 0, len)) {
                return nextSegment.substring(len);
            }
        }
        return nextSegment;
    }

    /**
     * Merge two sequential assistant turn outputs (e.g. explicit Continue or auto-continue)
     * into one cohesive response without duplicating boundary text or splitting code blocks.
     */
    public static String mergeMultiTurnOutputs(String existing, String continuation) {
        if (existing == null || existing.isEmpty()) return continuation == null ? "" : continuation;
        if (continuation == null || continuation.isEmpty()) return existing;
        String delta = mergeContinuationSegment(existing, continuation);
        if (delta.isEmpty()) return existing;
        char last = existing.charAt(existing.length() - 1);
        char first = delta.charAt(0);
        if (Character.isWhitespace(last) || Character.isWhitespace(first)) {
            return existing + delta;
        }
        if (last == '.' || last == '!' || last == '?') {
            if (first == '#' || first == '-' || first == '*' || first == '`') {
                return existing + "\n\n" + delta;
            }
            if (Character.isUpperCase(first)) {
                return existing + "\n\n" + delta;
            }
        }
        return existing + delta;
    }

    /**
     * chars/4 estimate over the exact payload riding as input (messages + tool schemas).
     * A vision encoder bills an inline image per image, not per character of its base64
     * text, so each image counts as {@link #IMAGE_TOKEN_ESTIMATE} tokens instead.
     */
    static long estimateRequestInputTokens(ArrayNode messages, ArrayNode toolDefs) {
        long[] images = new long[2];
        countInlineImages(messages, images);
        long chars = messages.toString().length() - images[0];
        if (toolDefs != null) chars += toolDefs.toString().length();
        return Math.max(0L, chars) / CHARS_PER_TOKEN + images[1] * IMAGE_TOKEN_ESTIMATE;
    }

    /**
     * Tallies inline image payloads in any route's message shape: data URLs (OpenAI),
     * {@code base64Data} (local serving), and {@code data} in Anthropic base64 sources
     * and pi-ai image content.
     *
     * @param images accumulates {payload chars, image count}
     */
    private static void countInlineImages(JsonNode node, long[] images) {
        if (node == null) return;
        if (node.isArray()) {
            for (JsonNode child : node) countInlineImages(child, images);
            return;
        }
        if (!node.isObject()) return;
        String type = node.path("type").asText("");
        boolean dataIsImage = "base64".equals(type) || "image".equals(type);
        for (Iterator<Map.Entry<String, JsonNode>> fields = node.fields(); fields.hasNext();) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode value = field.getValue();
            if (value.isTextual()) {
                String text = value.textValue();
                boolean payload = "base64Data".equals(field.getKey())
                        || (dataIsImage && "data".equals(field.getKey()))
                        || (text.startsWith("data:image/") && text.contains(";base64,"));
                if (payload) {
                    images[0] += text.length();
                    images[1]++;
                }
            } else {
                countInlineImages(value, images);
            }
        }
    }

    /** Attempt an explicit provider-native compaction without generic fallback. */
    public NativeCompactionResult tryNativeCompact(String modelOverride) {
        String effectiveModel = modelOverride == null || modelOverride.isBlank()
                ? config.getModel() : modelOverride.strip();
        ResolvedRoute route = resolveRoute(effectiveModel);
        synchronized (historyLock) {
            try {
                return switch (route.capabilities().nativeCompaction()) {
                    case OPENCODE_SESSION -> {
                        OpenCodeServeClient.NativeSummary result =
                                openCodeClient().summarize(effectiveModel);
                        yield new NativeCompactionResult(
                                true, result.applied(), result.summary(),
                                null, result.diagnostic());
                    }
                    case OPENAI_RESPONSES -> compactResponses(effectiveModel, route.codexBackend());
                    // Claude Code has no compaction request Kompile can make on a
                    // headless session; it compacts on its own and reports it.
                    case ANTHROPIC_MESSAGES, CLAUDE_CODE_SESSION, NONE ->
                            NativeCompactionResult.unsupported();
                };
            } catch (Exception e) {
                return new NativeCompactionResult(
                        true, false, null, null, formatExceptionMessage(e));
            }
        }
    }

    /** Preserve the conversation's actual instruction/tool envelope on Claude summary requests. */
    public NativeCompactionResult tryNativeCompact(String modelOverride, String systemPrompt,
                                                  ArrayNode toolDefs, String focusInstruction) {
        if (getClass() != DirectLlmClient.class
                || compactionCapabilities(modelOverride).nativeCompaction()
                != ProviderCompactionCapabilities.NativeCompaction.ANTHROPIC_MESSAGES) {
            return tryNativeCompact(modelOverride);
        }
        synchronized (historyLock) {
            try {
                String model = modelOverride == null || modelOverride.isBlank()
                        ? config.getModel() : modelOverride;
                return compactAnthropic(model, systemPrompt, toolDefs, focusInstruction);
            } catch (Exception e) {
                return new NativeCompactionResult(true, false, null, null, formatExceptionMessage(e));
            }
        }
    }

    public boolean supportsAnthropicOnDemandCompaction(String modelOverride) {
        if (getClass() != DirectLlmClient.class || isCancelled()
                || compactionCapabilities(modelOverride).nativeCompaction()
                != ProviderCompactionCapabilities.NativeCompaction.ANTHROPIC_MESSAGES) return false;
        try {
            String model = modelOverride == null || modelOverride.isBlank() ? config.getModel() : modelOverride;
            return anthropicCapabilities(model, config.resolveRequestAuth()).summarize();
        } catch (Exception ignored) {
            return false; // Unavailable metadata is not evidence of capability.
        }
    }

    private AnthropicCapabilityKey anthropicCapabilityKey(String model, OAuthProviderFlow.RequestAuth auth) {
        return new AnthropicCapabilityKey(trimTrailingSlashes(config.resolveBaseUrl(auth)), model, auth);
    }

    private AnthropicContextCapabilities anthropicCapabilities(
            String model, OAuthProviderFlow.RequestAuth auth) throws Exception {
        if (!"anthropic".equals(config.getProvider()) || config.isClaudeCliNative() || isCancelled()) {
            return AnthropicContextCapabilities.NONE;
        }
        AnthropicCapabilityKey key = anthropicCapabilityKey(model, auth);
        AnthropicContextCapabilities cached = anthropicContextCapabilities.get(key);
        if (cached != null) return cached;
        String encodedModel = java.net.URLEncoder.encode(model, StandardCharsets.UTF_8).replace("+", "%20");
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(key.endpoint() + "/v1/models/" + encodedModel))
                .timeout(Duration.ofSeconds(5)).header("anthropic-version", "2023-06-01").GET();
        applyAnthropicAuthentication(builder, auth, config.getProvider(), false);
        builder.setHeader("anthropic-beta", mergeHeaderValue(auth, "anthropic-beta", ANTHROPIC_COMPACTION_BETA));
        HttpResponse<String> response = httpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() / 100 != 2) {
            if (response.statusCode() == 400 || response.statusCode() == 404 || response.statusCode() == 422) {
                anthropicContextCapabilities.put(key, AnthropicContextCapabilities.NONE);
            }
            return AnthropicContextCapabilities.NONE; // Do not cache transient or authentication failures.
        }
        JsonNode capabilities = objectMapper.readTree(response.body()).path("capabilities");
        JsonNode compact = capabilities.path("compaction");
        AnthropicContextCapabilities found = new AnthropicContextCapabilities(
                compact.path("supported").asBoolean(false)
                        && compact.path("summarize").path("supported").asBoolean(false),
                capabilities.path("context_management").path("clear_tool_uses_20250919")
                        .path("supported").asBoolean(false));
        anthropicContextCapabilities.put(key, found);
        return found;
    }

    private NativeCompactionResult compactAnthropic(String model, String systemPrompt,
                                                   ArrayNode toolDefs, String focusInstruction) throws Exception {
        if (isCancelled() || conversationHistory.isEmpty()) return NativeCompactionResult.unsupported();
        OAuthProviderFlow.RequestAuth auth = config.resolveRequestAuth();
        AnthropicContextCapabilities capabilities = anthropicCapabilities(model, auth);
        if (!capabilities.summarize()) return NativeCompactionResult.unsupported();
        ArrayNode messages = buildAnthropicMessages(null, null);
        Set<String> unanswered = new LinkedHashSet<>();
        for (JsonNode message : messages) {
            for (JsonNode block : message.path("content")) {
                if ("tool_use".equals(block.path("type").asText())) unanswered.add(block.path("id").asText());
                if ("tool_result".equals(block.path("type").asText())) unanswered.remove(block.path("tool_use_id").asText());
            }
        }
        if (!unanswered.isEmpty()) {
            return new NativeCompactionResult(true, false, null, null, "Complete outstanding tool calls before compaction");
        }
        String instructions = "Write a concise continuation state in at most 12000 characters. Preserve the latest user "
                + "direction, active constraints and decisions, completed work with validation evidence, unresolved tasks "
                + "and failures, and exact resume identifiers and saved-output references. Merge prior summaries, "
                + "deduplicate unchanged facts and replace superseded state. Do not enumerate every message or file. "
                + "Never report proposals as verified work. Do not call tools; return only a faithful summary.";
        if (focusInstruction != null && !focusInstruction.isBlank()) instructions += "\nUser focus: " + focusInstruction.strip();
        if (instructions.length() > 16_384) {
            return new NativeCompactionResult(true, false, null, null, "Compaction instructions exceed the API limit");
        }
        ObjectNode request = objectMapper.createObjectNode();
        request.put("model", model);
        int outputLimit = wireMaxOutputTokens > 0 ? Math.min(8192, wireMaxOutputTokens) : 8192;
        if (config.getMaxOutputTokens() > 0) outputLimit = Math.min(outputLimit, config.getMaxOutputTokens());
        request.put("max_tokens", outputLimit);
        request.set("messages", messages);
        String system = effectiveAnthropicSystemPrompt(auth, systemPrompt);
        if (!system.isBlank()) request.put("system", system);
        if (toolDefs != null && !toolDefs.isEmpty()) request.set("tools", convertToolDefsToAnthropic(toolDefs));
        request.putObject("compaction").put("type", "summarize").put("instructions", instructions);
        // No context_management, tool_choice, structured-output format or ordinary reply.
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.resolveBaseUrl(auth) + "/v1/messages"))
                .timeout(Duration.ofMinutes(2)).header("content-type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(sanitizeAnthropicRequest(request)), StandardCharsets.UTF_8));
        applyAnthropicAuthentication(builder, auth, config.getProvider(), false);
        builder.setHeader("anthropic-beta", mergeHeaderValue(auth, "anthropic-beta", ANTHROPIC_COMPACTION_BETA));
        if (isCancelled()) return new NativeCompactionResult(true, false, null, null, "Compaction cancelled");
        HttpResponse<String> response = httpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() / 100 != 2) {
            if ((response.statusCode() == 400 || response.statusCode() == 404 || response.statusCode() == 422)
                    && !isContextOverflowFailure(response.statusCode(), response.body())
                    && isAnthropicCompactionUnsupported(response.body())) {
                anthropicContextCapabilities.put(anthropicCapabilityKey(model, auth),
                        new AnthropicContextCapabilities(false, capabilities.clearTools()));
            }
            return new NativeCompactionResult(true, false, null, null, "HTTP " + response.statusCode());
        }
        JsonNode body = objectMapper.readTree(response.body());
        StreamResult usage = new StreamResult();
        readAnthropicUsage(body.path("usage"), usage);
        ProviderActivityListener listener = providerActivityListener;
        if (listener != null && hasTokenUsage(usage)) {
            reportCacheWriteTtl(listener, usage);
            listener.onTokenUsage(
                    usage.inputTokens + usage.compactionInputTokens, usage.outputTokens + usage.compactionOutputTokens,
                    usage.cacheReadTokens + usage.compactionCacheReadTokens, usage.cacheCreationTokens + usage.compactionCacheCreationTokens);
        }
        JsonNode content = body.path("content");
        JsonNode block = content.isArray() && content.size() == 1 ? content.get(0) : objectMapper.nullNode();
        boolean valid = !isCancelled() && "compaction".equals(body.path("stop_reason").asText())
                && "compaction".equals(block.path("type").asText())
                && block.path("content").isTextual() && !block.path("content").asText().isBlank()
                && block.path("content").asText().length() <= 12_000
                && block.path("signature").isTextual() && !block.path("signature").asText().isBlank();
        if (!valid) return new NativeCompactionResult(true, false, null, null, "No complete signed summary returned", usage);
        ObjectNode checkpoint = objectMapper.createObjectNode().put("role", "assistant");
        checkpoint.putArray("content").add(block.deepCopy());
        // Publication is owned by the ledger; never mutate live history before its commit.
        return new NativeCompactionResult(true, true, block.path("content").asText(), checkpoint, null, usage);
    }

    private boolean isAnthropicCompactionUnsupported(String body) {
        String error = extractErrorMessage(body).toLowerCase(Locale.ROOT);
        return (!error.contains("instructions") && (error.contains("compaction is not supported")
                || error.contains("unsupported compaction")))
                || (error.contains(ANTHROPIC_COMPACTION_BETA)
                && (error.contains("unsupported") || error.contains("unknown beta") || error.contains("not supported")));
    }

    /** Signed API blocks cannot seed Claude Code even when vendor/model names match. */
    public boolean canReplayNativeCheckpoint(JsonNode payload, String modelOverride) {
        ArrayNode messages = objectMapper.createArrayNode();
        if (payload != null && payload.isArray()) messages.addAll((ArrayNode) payload);
        else if (payload != null) messages.add(payload);
        return !hasSignedAnthropicCompaction(messages)
                || resolveRoute(modelOverride).protocol() == WireProtocol.ANTHROPIC_MESSAGES;
    }

    public boolean anthropicThresholdCompactionAvailable(String modelOverride) {
        String model = modelOverride == null || modelOverride.isBlank() ? config.getModel() : modelOverride;
        synchronized (historyLock) {
            return !hasSignedAnthropicCompaction(buildAnthropicMessages(null, null))
                    && !unavailableNativeCompactionRoutes.contains("anthropic:" + model);
        }
    }

    private static boolean hasSignedAnthropicCompaction(JsonNode messages) {
        for (JsonNode message : messages) {
            for (JsonNode block : message.path("content")) {
                if ("compaction".equals(block.path("type").asText())
                        && block.path("signature").isTextual() && !block.path("signature").asText().isBlank()) return true;
            }
        }
        return false;
    }

    private String applyAnthropicContextManagement(ObjectNode request, String model,
                                                 OAuthProviderFlow.RequestAuth auth) throws Exception {
        boolean signed = hasSignedAnthropicCompaction(request.path("messages"));
        AnthropicContextCapabilities capabilities = AnthropicContextCapabilities.NONE;
        if (nativeCompactionTriggerTokens > 0 && utilityMaxOutputTokens == 0) {
            try {
                capabilities = anthropicCapabilities(model, auth);
            } catch (Exception metadataUnavailable) {
                // Optional feature discovery cannot break an ordinary request.
                if (metadataUnavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            }
        }
        String beta = signed ? ANTHROPIC_COMPACTION_BETA : "";
        ArrayNode edits = objectMapper.createArrayNode();
        if (nativeCompactionTriggerTokens > 0 && capabilities.clearTools()) {
            ObjectNode clear = edits.addObject().put("type", "clear_tool_uses_20250919");
            clear.putObject("trigger").put("type", "input_tokens").put("value", Math.max(1024, nativeCompactionTriggerTokens * 3L / 4));
            clear.putObject("keep").put("type", "tool_uses").put("value", 8);
            clear.putObject("clear_at_least").put("type", "input_tokens")
                    .put("value", Math.min(5000, Math.max(1024, nativeCompactionTriggerTokens / 10)));
            beta += (beta.isEmpty() ? "" : ",") + ANTHROPIC_CONTEXT_BETA;
        }
        if (!signed && !capabilities.summarize() && nativeCompactionTriggerTokens >= 50_000
                && compactionCapabilities(model).nativeCompaction()
                        == ProviderCompactionCapabilities.NativeCompaction.ANTHROPIC_MESSAGES
                && !unavailableNativeCompactionRoutes.contains("anthropic:" + model)) {
            ObjectNode compact = edits.addObject().put("type", "compact_20260112");
            compact.putObject("trigger").put("type", "input_tokens").put("value", nativeCompactionTriggerTokens);
            compact.put("instructions", "Preserve current goals, active constraints and decisions, unresolved tasks, "
                    + "validation evidence and exact resume references. Do not call tools; return a concise summary.");
            beta += (beta.isEmpty() ? "" : ",") + "compact-2026-01-12";
        }
        if (!edits.isEmpty()) request.putObject("context_management").set("edits", edits);
        return beta;
    }

    private NativeCompactionResult compactResponses(String model, boolean codex) throws Exception {
        OAuthProviderFlow.RequestAuth auth = config.resolveRequestAuth();
        String baseUrl = config.resolveBaseUrl(auth);
        String url = codex
                ? trimTrailingSlashes(baseUrl) + "/codex/responses/compact"
                : trimTrailingSlashes(baseUrl) + "/responses/compact";
        ObjectNode request = objectMapper.createObjectNode();
        request.put("model", model);
        ArrayNode input = request.putArray("input");
        conversationHistory.forEach(item -> input.add(item.deepCopy()));
        request.set("input", projectRequestHistory(input));
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(2))
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(request), StandardCharsets.UTF_8));
        applyBearerAuthentication(builder, auth);
        HttpResponse<String> response = httpClient().send(
                builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() == 404 || response.statusCode() == 405
                || response.statusCode() == 501) {
            return NativeCompactionResult.unsupported();
        }
        if (response.statusCode() / 100 != 2) {
            return new NativeCompactionResult(
                    true, false, null, null, "HTTP " + response.statusCode());
        }
        JsonNode output = objectMapper.readTree(response.body()).path("output");
        if (!output.isArray() || output.isEmpty()) {
            return new NativeCompactionResult(
                    true, false, null, null, "Responses compact returned no output");
        }
        // Do not mutate retained history yet. The ConversationLedger commits the
        // matching portable/native checkpoint first, then reprojects this payload.
        return new NativeCompactionResult(true, true, null, output.deepCopy(), null);
    }

    /**
     * Estimate the projected OpenAI request locally, without sending it or changing
     * retained history. This includes memory deduplication, tool envelopes, pending
     * attachments and the route's tool schemas. Opaque Responses context cannot be
     * measured from its ciphertext length; leave that to usage or an exact counter.
     */
    public TokenCountResult estimateInputTokens(
            String userMessage, String systemPrompt, ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults, String modelOverride,
            List<AttachmentInput> attachments) {
        ResolvedRoute route = resolveRoute(modelOverride);
        boolean chatShaped = route.protocol() == WireProtocol.OPENAI_CHAT
                || route.protocol() == WireProtocol.CODE_ASSIST;
        boolean kompileServing = route.protocol() == WireProtocol.KOMPILE_LOCAL
                || route.protocol() == WireProtocol.KOMPILE_PEER;
        if (!chatShaped && !kompileServing && route.protocol() != WireProtocol.OPENAI_RESPONSES) {
            return TokenCountResult.unsupported();
        }
        List<AttachmentInput> media = attachments == null ? List.of() : attachments;
        synchronized (historyLock) {
            List<ObjectNode> saved = route.protocol() == WireProtocol.OPENAI_RESPONSES
                    ? deepCopyHistory() : null;
            try {
                ArrayNode input;
                ArrayNode tools = null;
                long instructions = 0L;
                if (kompileServing) {
                    input = buildKompileServingMessages(userMessage, systemPrompt, toolResults, media);
                    if (toolDefs != null) tools = buildKompileServingTools(toolDefs);
                } else if (chatShaped) {
                    input = buildOpenAiMessages(userMessage, systemPrompt, toolResults, media);
                    if (toolDefs != null) tools = convertToolDefsToOpenAi(toolDefs);
                } else {
                    ResponsesHistoryLinks links = sanitizeResponsesHistory(toolResults);
                    input = buildResponsesInput(userMessage, systemPrompt,
                            prepareResponsesToolResultItems(toolResults, links), route.codexBackend(), media);
                    for (JsonNode item : input) {
                        if (item.hasNonNull("encrypted_content")
                                || "compaction".equals(item.path("type").asText())) {
                            return TokenCountResult.unsupported();
                        }
                    }
                    if (toolDefs != null) tools = convertToolDefsToResponses(toolDefs, route.codexBackend());
                    if (route.codexBackend()) {
                        instructions = (boundedOpenAiInstructions(systemPrompt).length() + 3L) / 4L;
                    }
                }
                return new TokenCountResult(true, false,
                        estimateRequestInputTokens(input, tools) + instructions,
                        "projected-" + route.protocol().name().toLowerCase(Locale.ROOT), null);
            } finally {
                if (saved != null) {
                    conversationHistory.clear();
                    conversationHistory.addAll(saved);
                }
            }
        }
    }

    /** Count the complete pending request when the resolved provider supports it. */
    public TokenCountResult countInputTokens(
            String userMessage,
            String systemPrompt,
            ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults,
            String modelOverride) {
        String effectiveModel = modelOverride == null || modelOverride.isBlank()
                ? config.getModel() : modelOverride.strip();
        ResolvedRoute route = resolveRoute(effectiveModel);
        synchronized (historyLock) {
            ProviderCompactionCapabilities.TokenCounting counter =
                    route.capabilities().tokenCounting();
            if (unavailableTokenCounters.contains(counter)) {
                return TokenCountResult.unsupported();
            }
            List<ObjectNode> saved = deepCopyHistory();
            try {
                TokenCountResult result = switch (counter) {
                    case ANTHROPIC_MESSAGES -> countAnthropicTokens(
                            userMessage, systemPrompt, toolDefs, toolResults, effectiveModel);
                    case OPENAI_RESPONSES -> countResponsesTokens(
                            userMessage, systemPrompt, toolDefs, toolResults,
                            effectiveModel, route.codexBackend());
                    case GEMINI -> countGeminiTokens(
                            userMessage, systemPrompt, toolDefs, toolResults, effectiveModel);
                    case NONE -> TokenCountResult.unsupported();
                };
                if (!result.supported()
                        && ("HTTP 404".equals(result.diagnostic())
                        || "HTTP 405".equals(result.diagnostic())
                        || "HTTP 501".equals(result.diagnostic()))) {
                    unavailableTokenCounters.add(counter);
                }
                return result;
            } catch (Exception e) {
                return new TokenCountResult(false, false, 0L,
                        counter.name(), formatExceptionMessage(e));
            } finally {
                conversationHistory.clear();
                conversationHistory.addAll(saved);
            }
        }
    }

    private TokenCountResult countAnthropicTokens(
            String userMessage, String systemPrompt, ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults, String model) throws Exception {
        OAuthProviderFlow.RequestAuth auth = config.resolveRequestAuth();
        String baseUrl = trimTrailingSlashes(config.resolveBaseUrl(auth));
        ObjectNode request = objectMapper.createObjectNode();
        request.put("model", model);
        String effectiveSystem = effectiveAnthropicSystemPrompt(auth, systemPrompt);
        if (!effectiveSystem.isBlank()) request.put("system", effectiveSystem);
        request.set("messages", buildAnthropicMessages(userMessage, toolResults));
        if (toolDefs != null && !toolDefs.isEmpty()) {
            request.set("tools", convertToolDefsToAnthropic(toolDefs));
        }
        String contextBeta = applyAnthropicContextManagement(request, model, auth);
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/v1/messages/count_tokens"))
                .timeout(Duration.ofSeconds(30))
                .header("content-type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(sanitizeAnthropicRequest(request)), StandardCharsets.UTF_8));
        applyAnthropicAuthentication(builder, auth, config.getProvider(), false);
        if (!contextBeta.isEmpty()) {
            builder.setHeader("anthropic-beta", mergeHeaderValue(auth, "anthropic-beta", contextBeta));
        }
        HttpResponse<String> response = httpClient().send(
                builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() / 100 != 2) {
            return TokenCountResult.unavailable("anthropic", response.statusCode());
        }
        return TokenCountResult.exact(
                objectMapper.readTree(response.body()).path("input_tokens").asLong(0L),
                "anthropic");
    }

    private TokenCountResult countResponsesTokens(
            String userMessage, String systemPrompt, ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults, String model, boolean codex) throws Exception {
        OAuthProviderFlow.RequestAuth auth = config.resolveRequestAuth();
        String baseUrl = config.resolveBaseUrl(auth);
        ResponsesHistoryLinks historyLinks = sanitizeResponsesHistory(toolResults);
        List<ObjectNode> staged = prepareResponsesToolResultItems(toolResults, historyLinks);
        ObjectNode request = objectMapper.createObjectNode();
        request.put("model", model);
        request.set("input", buildResponsesInput(userMessage, systemPrompt, staged, codex));
        if (codex) {
            request.put("instructions", boundedOpenAiInstructions(systemPrompt));
        }
        if (toolDefs != null && !toolDefs.isEmpty()) {
            request.set("tools", convertToolDefsToResponses(toolDefs, codex));
        }
        String createUrl = resolveResponsesUrl(baseUrl, codex);
        String countUrl = createUrl.substring(0, createUrl.length() - "/responses".length())
                + "/responses/input_tokens";
        if (codex) {
            countUrl = trimTrailingSlashes(baseUrl) + "/codex/responses/input_tokens";
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(countUrl))
                .timeout(Duration.ofSeconds(30))
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(request), StandardCharsets.UTF_8));
        applyBearerAuthentication(builder, auth);
        HttpResponse<String> response = httpClient().send(
                builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() / 100 != 2) {
            return TokenCountResult.unavailable("openai-responses", response.statusCode());
        }
        return TokenCountResult.exact(
                objectMapper.readTree(response.body()).path("input_tokens").asLong(0L),
                "openai-responses");
    }

    private TokenCountResult countGeminiTokens(
            String userMessage, String systemPrompt, ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults, String model) throws Exception {
        OAuthProviderFlow.RequestAuth auth = config.resolveRequestAuth();
        URI configured = URI.create(config.resolveBaseUrl(auth));
        String origin = configured.getScheme() + "://" + configured.getAuthority();
        String encodedModel = java.net.URLEncoder.encode(model, StandardCharsets.UTF_8);
        String url = origin + "/v1beta/models/" + encodedModel + ":countTokens";

        ArrayNode openAiMessages = buildOpenAiMessages(userMessage, systemPrompt, toolResults);
        ObjectNode request = objectMapper.createObjectNode();
        ArrayNode contents = request.putArray("contents");
        // Only skip the system message injected by buildOpenAiMessages; it is
        // represented below. This adapter is text-only, so never label a count
        // that discarded tool envelopes or multimodal parts as exact.
        int firstMessage = systemPrompt != null && !systemPrompt.isEmpty() ? 1 : 0;
        for (int i = firstMessage; i < openAiMessages.size(); i++) {
            JsonNode message = openAiMessages.get(i);
            String role = message.path("role").asText();
            JsonNode text = message.path("content");
            if (!("user".equals(role) || "assistant".equals(role))
                    || !text.isTextual() || message.hasNonNull("tool_calls")
                    || message.hasNonNull("function_call")) {
                return new TokenCountResult(false, false, 0L, "gemini",
                        "Structured history requires a lossless Gemini count adapter");
            }
            ObjectNode content = contents.addObject();
            content.put("role", "assistant".equals(role) ? "model" : "user");
            content.putArray("parts").addObject().put("text", text.asText());
        }
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            request.putObject("systemInstruction").putArray("parts")
                    .addObject().put("text", systemPrompt);
        }
        if (toolDefs != null && !toolDefs.isEmpty()) {
            ObjectNode tools = request.putArray("tools").addObject();
            ArrayNode declarations = tools.putArray("functionDeclarations");
            for (JsonNode tool : toolDefs) {
                ObjectNode declaration = declarations.addObject();
                declaration.put("name", tool.path("name").asText());
                declaration.put("description", tool.path("description").asText(""));
                JsonNode parameters = tool.path("inputSchema");
                if (parameters.isMissingNode()) parameters = tool.path("parameters");
                if (!parameters.isMissingNode()) declaration.set("parameters", parameters.deepCopy());
            }
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(request), StandardCharsets.UTF_8));
        applyTokenAuthentication(builder, auth, "x-goog-api-key");
        applyHeaders(builder, auth);
        HttpResponse<String> response = httpClient().send(
                builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() / 100 != 2) {
            return TokenCountResult.unavailable("gemini", response.statusCode());
        }
        return TokenCountResult.exact(
                objectMapper.readTree(response.body()).path("totalTokens").asLong(0L),
                "gemini");
    }

    private List<ObjectNode> deepCopyHistory() {
        return conversationHistory.stream().map(ObjectNode::deepCopy).toList();
    }

    public enum WireProtocol {
        KOMPILE_LOCAL(false),
        KOMPILE_PEER(false),
        OPENCODE(true),
        CLAUDE_CLI(true),
        AGY_CLI(true),
        ACP_CLI(true),
        OPENAI_RESPONSES(false),
        PI_MESSAGES(false),
        /** Google Code Assist (Kompile's loop on a Google login); OpenAI-shaped history. */
        CODE_ASSIST(false),
        ANTHROPIC_MESSAGES(false),
        OPENAI_CHAT(false);

        private final boolean providerProcess;

        WireProtocol(boolean providerProcess) {
            this.providerProcess = providerProcess;
        }

        /** Turns run in a provider CLI process Kompile starts, which runs its own agent loop. */
        public boolean startsProviderProcess() {
            return providerProcess;
        }
    }

    public record ResolvedRoute(
            WireProtocol protocol,
            boolean codexBackend,
            ProviderCompactionCapabilities capabilities) {
    }

    public record NativeCompactionResult(
            boolean supported,
            boolean applied,
            String portableSummary,
            JsonNode nativePayload,
            String diagnostic,
            StreamResult usage) {

        public NativeCompactionResult(boolean supported, boolean applied, String portableSummary,
                                      JsonNode nativePayload, String diagnostic) {
            this(supported, applied, portableSummary, nativePayload, diagnostic, null);
        }

        public static NativeCompactionResult unsupported() {
            return new NativeCompactionResult(false, false, null, null, null);
        }
    }

    // TokenCountResult moved to kompile-cli-chat-contract.

    private StreamResult streamOpenCode(String userMessage, String systemPrompt,
                                         ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
                                         String effectiveModel, List<AttachmentInput> attachments,
                                         String continuationPrompt) {
        StreamResult result = new StreamResult();
        result.lastRequestInputTokens = 0; // Never use a multi-request billing sum as context.
        StringBuilder streamed = new StringBuilder();
        try {
            OpenCodeServeClient client = openCodeClient();
            // A new native session gets the earlier conversation ahead of the
            // message, labeled as past turns rather than instructions. A
            // continuation resumes the same durable session whose turn already
            // ran: the seed rode with the original message, so the nudge goes in
            // alone while the history bookkeeping below still records the user's
            // prompt with the recovered answer.
            String turnMessage = continuationPrompt != null
                    ? continuationPrompt : userMessage;
            String restored = continuationPrompt == null && openCodeNeedsSeed
                    ? restoredConversation(systemPrompt, userMessage) : "";
            if (continuationPrompt != null) {
                openCodeNeedsSeed = false;
            }
            if (!restored.isEmpty()) {
                turnMessage = restored + "\n\n" + (userMessage == null ? "" : userMessage);
            }
            // OpenCode owns a durable native session. A turn that actually ran may
            // have mutated that provider-side history even when it failed, so such
            // results must not be replayed as if this were a stateless HTTP request.
            // Failures before the turn begins (server boot, session creation, turn
            // spawn) surface as TurnNotStartedException instead: the provider never
            // saw the prompt, so the connectivity retry loop may replay it against
            // the fresh transport installed by resetOpenCodeClient().
            // Cancelling the chat turn aborts the OpenCode turn and the tools it started.
            client.setCancellationCheck(this::isCancelled);
            String text = client.send(effectiveModel, config.getThinking(),
                    systemPrompt, turnMessage, attachments,
                    chunk -> {
                        streamed.append(chunk);
                        printStreamingChunk(chunk);
                    }, new OpenCodeServeClient.ActivityListener() {
                        @Override
                        public void onToolStart(String callId, String name, String input) {
                            result.providerSideEffectsObserved = true;
                            ProviderActivityListener listener = providerActivityListener;
                            if (listener != null) {
                                listener.onToolStart(callId, name, input);
                            }
                        }

                        @Override
                        public void onToolComplete(String callId, String name, String output,
                                                   int exitCode, boolean error) {
                            result.providerSideEffectsObserved = true;
                            ProviderActivityListener listener = providerActivityListener;
                            if (listener != null) {
                                listener.onToolComplete(
                                        callId, name, output, exitCode, error);
                            }
                        }

                        @Override
                        public void onVendorCost(double usd) {
                            ProviderActivityListener listener = providerActivityListener;
                            if (listener != null) listener.onVendorCost(usd);
                        }

                        @Override
                        public void onServedModel(String model) {
                            ProviderActivityListener listener = providerActivityListener;
                            if (listener != null) listener.onServedModel(model);
                        }

                        @Override
                        public void onTokenUsage(long input, long output,
                                                 long cacheRead, long cacheCreation) {
                            result.inputTokens += Math.max(0, input);
                            result.outputTokens += Math.max(0, output);
                            result.cacheReadTokens += Math.max(0, cacheRead);
                            result.cacheCreationTokens += Math.max(0, cacheCreation);
                            ProviderActivityListener listener = providerActivityListener;
                            if (listener != null) {
                                listener.onTokenUsage(
                                        input, output, cacheRead, cacheCreation);
                            }
                        }

                        @Override
                        public void onContextUsage(long inputTokens) {
                            result.lastRequestInputTokens = inputTokens;
                            ProviderActivityListener listener = providerActivityListener;
                            if (listener != null) listener.onContextUsage(inputTokens);
                        }

                        @Override
                        public void onSteps(int steps) {
                            ProviderActivityListener listener = providerActivityListener;
                            if (listener != null) listener.onSteps(steps);
                        }

                        @Override
                        public void onThinking(String reasoningDelta) {
                            // Same pipeline every other lane feeds: renders in
                            // the live thinking renderer when installed, dropped
                            // otherwise (capture lanes must not receive reasoning).
                            printThinkingChunk(reasoningDelta);
                        }

                        @Override
                        public void onPermissionRequest(String requestId, String permission,
                                                        List<String> patterns) {
                            // The client answered the ask (reject) itself; a
                            // permission event still places the turn's provider
                            // activity, so the result is a live turn.
                            result.providerSideEffectsObserved = true;
                            ProviderActivityListener listener = providerActivityListener;
                            if (listener != null) {
                                listener.onNotice("[OpenCode] permission request auto-rejected: "
                                        + permission + " [" + String.join(", ", patterns) + "]");
                            }
                        }

                        @Override
                        public void onNotice(String notice) {
                            ProviderActivityListener listener = providerActivityListener;
                            if (listener != null) listener.onNotice(notice);
                        }
                    });
            result.text = text;
            if (streamed.length() == 0) {
                printStreamingChunk(text);
            }
            appendOpenCodeHistory(userMessage, attachments, text);
            openCodeNeedsSeed = false;
        } catch (OpenCodeServeClient.TurnNotStartedException e) {
            // The turn never reached the provider: no native session history was
            // touched, so replay-safe stays true and the retry loop can reconnect.
            recordStreamFailure(result, e, "[Error: ");
        } catch (OpenCodeServeClient.BlankTurnException e) {
            // A finished turn that answered nothing: classification below reads the
            // turn's tool evidence (SSE listeners + REST snapshot) and keeps a
            // tool-free blank turn replay-safe for the retry loop. Reasoning
            // streams through the thinking renderer, never into `streamed`, so it
            // does not block the replay.
            if (streamed.length() > 0) result.text = streamed.toString();
            recordStreamFailure(result, e, "[Error: ");
        } catch (Exception e) {
            // The turn ran, so the native session may hold partial provider-side
            // state; keep the result non-replayable.
            result.providerSideEffectsObserved = true;
            if (streamed.length() > 0) result.text = streamed.toString();
            if (!recordOpenCodeBillingFailure(result, e, effectiveModel)) {
                recordStreamFailure(result, e, "[Error: ");
            }
        }
        return result;
    }

    /**
     * OpenCode's in-band billing stop ("Upstream request failed: Insufficient
     * account funds") reads like a credential rejection: the chat then re-runs
     * sign-in, which cannot change which plan pays. Name its failure kind so
     * failover handles billing, and follow the raw error with the route-accurate
     * guidance for the failing model's gateway half.
     *
     * @return true when this failure was recorded here and the generic path must not run
     */
    private boolean recordOpenCodeBillingFailure(StreamResult result, Exception failure, String model) {
        FailureKind kind = ProviderResponseFailure.classifyNativeError(failure.getMessage());
        if (kind != FailureKind.QUOTA_EXHAUSTED) return false;
        String detail = formatExceptionMessage(failure);
        String guidance = ProviderResponseFailure.openCodeBillingGuidance(model);
        String finalMessage = "[" + detail + (guidance.isBlank() ? "" : "\n" + guidance) + "]";
        result.failed = true;
        result.responseStarted = true;
        result.failureStatusCode = 402;
        result.failureKind = FailureKind.QUOTA_EXHAUSTED;
        result.failureMessage = finalMessage;
        String rendered = (result.text.isEmpty() ? "" : "\n") + finalMessage;
        result.text += rendered;
        printStreamingChunk(rendered);
        return true;
    }

    /**
     * Close or open the memory mandate's tool gate for tools the provider runs itself. Routes
     * whose tools Kompile runs gate them in the chat loop, and Claude Code gates its own in its
     * PreToolUse hook; OpenCode's guard plugin and Antigravity's (agy) hooks/MCP server read this
     * state.
     */
    public void setMemoryToolGate(boolean closed) {
        memoryToolGateClosed = closed;
        OpenCodeServeClient client = openCodeServeClient;
        if (client != null) client.setMemoryToolGate(closed);
        AgyCliClient agy = agyServeClient;
        if (agy != null) agy.setMemoryToolGate(closed);
    }

    /**
     * Attach session-scoped external MCP servers (for example servers passed to ACP
     * {@code session/new}) to every 3rd-party CLI transport this client may delegate to
     * (Claude Code, OpenCode/Crush, Antigravity {@code agy}, and generic ACP agents such
     * as Codex ACP, Gemini ACP, Hermes ACP, and Qwen).
     */
    public void setAdditionalMcpServers(List<AcpProtocol.McpServerConfig> servers) {
        List<AcpProtocol.McpServerConfig> copy = servers == null ? List.of() : List.copyOf(servers);
        this.additionalMcpServers = copy;
        ClaudeCliClient claude = claudeServeClient;
        if (claude != null) claude.setAdditionalMcpServers(copy);
        OpenCodeServeClient openCode = openCodeServeClient;
        if (openCode != null) openCode.setAdditionalMcpServers(copy);
        AgyCliClient agy = agyServeClient;
        if (agy != null) agy.setAdditionalMcpServers(copy);
        AcpCliClient acp = acpServeClient;
        if (acp != null) acp.setAdditionalMcpServers(copy);
    }

    private OpenCodeServeClient openCodeClient() {
        OpenCodeServeClient client = openCodeServeClient;
        if (client == null) {
            synchronized (this) {
                client = openCodeServeClient;
                if (client == null) {
                    client = new OpenCodeServeClient(objectMapper, workingDirectory, config);
                    client.setProcessPanel(claudeTaskProcesses);
                    client.setSubagentDepth(subagentDepth);
                    client.setSubagentEnvironment(subagentEnvironment);
                    client.setWorkerPreloadTools(workerPreloadTools);
                    client.setReplaceVendorPrompt(replaceWorkerVendorPrompt);
                    client.setMemoryToolGate(memoryToolGateClosed);
                    client.setAdditionalMcpServers(additionalMcpServers);
                    openCodeServeClient = client;
                }
            }
        }
        return client;
    }

    /**
     * Stream one turn through the native Claude Code CLI (anthropic vendor on the
     * native/subscription route). Mirrors {@link #streamOpenCode}: the provider
     * owns a durable native session, so a turn that actually ran may have mutated
     * provider-side history even when it failed and must not be replayed as if
     * this were a stateless HTTP request. Failures before the turn begins
     * (binary missing, spawn failure, credential rejection) surface as
     * {@link ClaudeCliClient.TurnNotStartedException} instead: the provider never
     * answered, so the connectivity retry loop may replay it: to the same Claude
     * Code process while it runs, otherwise to the fresh transport installed by
     * {@link #resetClaudeClient()}.
     */
    private StreamResult streamClaudeCli(String userMessage, String systemPrompt,
                                         ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
                                         String effectiveModel, List<AttachmentInput> attachments,
                                         String continuationPrompt) {
        StreamResult result = new StreamResult();
        // A turn's usage adds up all of its requests; only the last one's input
        // describes the session, and it stays 0 when Claude Code reports none.
        result.lastRequestInputTokens = 0;
        StringBuilder streamed = new StringBuilder();
        ClaudeCliClient client = null;
        try {
            client = claudeClient();
            boolean resumed = client.nativeSession() != null;
            // A continuation resumes the same durable session whose turn already
            // ran: the seed rode with the original message, so the nudge goes in
            // alone while the history bookkeeping below still records the user's
            // prompt with the recovered answer.
            String turnMessage = continuationPrompt != null
                    ? continuationPrompt : userMessage;
            if (continuationPrompt != null) {
                claudeNeedsSeed = false;
            }
            String text;
            try {
                text = sendClaudeTurn(client, effectiveModel, systemPrompt, turnMessage,
                        attachments, result, streamed);
            } catch (ClaudeCliClient.TurnNotStartedException e) {
                // Recreate only a confirmed missing native session, not every
                // startup/model/network error. Those failures say nothing about
                // the saved context and must not silently discard it.
                String diagnostic = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
                boolean missingSession = diagnostic.contains("no conversation found with session id")
                        || diagnostic.contains("no session found with session id");
                if (!resumed || !missingSession || e instanceof ClaudeCliClient.ClaudeCliAuthenticationException
                        || isCancelled() || Thread.currentThread().isInterrupted()
                        || client.processAlive()) {
                    throw e;
                }
                client.startNewSession();
                claudeNeedsSeed = true;
                claudeCompactionFailed = false;
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) {
                    listener.onNotice("The Claude Code session could not be resumed ("
                            + e.getMessage() + "); starting a new one with the earlier "
                            + "conversation restored.");
                }
                text = sendClaudeTurn(client, effectiveModel, systemPrompt, turnMessage,
                        attachments, result, streamed);
            }
            result.text = text;
            if (streamed.length() == 0) {
                printStreamingChunk(text);
            }
            appendOpenCodeHistory(userMessage, attachments, text);
            claudeNeedsSeed = false;
            result.claudeNativeSession = client.nativeSession();
        } catch (ClaudeCliClient.TurnNotStartedException e) {
            // The turn never reached a provider (or credentials were rejected):
            // replay-safe stays true and the retry loop can reconnect. An auth
            // rejection warns the user with the actionable fix.
            recordStreamFailure(result, e, "[Error: ");
        } catch (Exception e) {
            boolean overflow = isContextOverflowFailure(0, e.getMessage());
            // Claude Code could not fit its session in the context window.
            if (overflow) claudeCompactionFailed = true;
            // Rejected before any tool ran or any answer streamed, the turn changed
            // nothing Kompile relies on: a retry runs in a new session restored from
            // Kompile's history, so the result stays replayable.
            boolean overflowBeforeOutput = overflow
                    && e instanceof ClaudeCliClient.TurnFailedException
                    && !result.providerSideEffectsObserved && streamed.length() == 0;
            boolean terminalRejectionBeforeOutput = e instanceof ClaudeCliClient.TurnFailedException terminal
                    && terminal.replaySafe && !result.providerSideEffectsObserved && streamed.length() == 0;
            if (!overflowBeforeOutput && !terminalRejectionBeforeOutput) {
                // The turn ran, so the native session may hold partial provider-side
                // state; keep the result non-replayable.
                result.providerSideEffectsObserved = true;
                if (streamed.length() > 0) result.text = streamed.toString();
            }
            recordStreamFailure(result, e, "[Error: ");
        }
        return result;
    }

    /**
     * Show a turn Claude Code started by itself, which the chat asked for with its
     * follow-up marker. The turn already ran, so a failure is never replayed. A turn
     * that a message's reply already showed, or one that is unknown, shows nothing.
     */
    private StreamResult showClaudeFollowUp(String followUpId, String userMessage,
                                            String effectiveModel) {
        StreamResult result = new StreamResult();
        result.lastRequestInputTokens = 0;
        result.providerSideEffectsObserved = true;
        // Only the Claude Code process that started the turn holds it.
        ClaudeCliClient client = claudeServeClient;
        if (client == null) return result;
        StringBuilder streamed = new StringBuilder();
        try {
            // Cancelling the chat turn interrupts the turn being shown.
            client.setCancellationCheck(this::isCancelled);
            String text = client.adoptFollowUp(followUpId, claudeOutput(streamed),
                    claudeActivity(result, effectiveModel));
            result.text = text;
            if (!text.isEmpty()) appendOpenCodeHistory(userMessage, text);
            // A parked session has not received the other provider's turns yet.
            // Its late response must not checkpoint those turns as native Claude history.
            if (!claudeNeedsSeed) result.claudeNativeSession = client.nativeSession();
        } catch (Exception e) {
            if (isContextOverflowFailure(0, e.getMessage())) claudeCompactionFailed = true;
            if (streamed.length() > 0) result.text = streamed.toString();
            recordStreamFailure(result, e, "[Error: ");
        }
        return result;
    }

    /**
     * One Claude Code CLI turn with its activity forwarded to the installed
     * listeners. A new native session also receives the earlier conversation.
     */
    private String sendClaudeTurn(ClaudeCliClient client, String effectiveModel,
                                  String systemPrompt, String userMessage,
                                  List<AttachmentInput> attachments,
                                  StreamResult result, StringBuilder streamed) throws Exception {
        String restored = claudeNeedsSeed ? restoredConversation(systemPrompt, userMessage) : "";
        // Cancelling the chat turn stops the CLI and the tools it started.
        client.setCancellationCheck(this::isCancelled);
        client.setTranscriptSessionId(transcriptSessionId);
        // Ultracode replaces the effort level on this route; fast mode is
        // rechecked against the effective request model like the HTTP routes.
        return client.send(effectiveModel, config.effectiveEffort(),
                config.useFastMode(effectiveModel),
                systemPrompt, userMessage, restored, attachments,
                claudeOutput(streamed), claudeActivity(result, effectiveModel));
    }

    /** Streams a Claude Code turn's text to the chat, keeping a copy. */
    private Consumer<String> claudeOutput(StringBuilder streamed) {
        return chunk -> {
            streamed.append(chunk);
            printStreamingChunk(chunk);
        };
    }

    /** Forwards a Claude Code turn's activity to the installed listeners and records it in the result. */
    private ClaudeCliClient.ActivityListener claudeActivity(StreamResult result, String effectiveModel) {
        return new ClaudeCliClient.ActivityListener() {
            @Override
            public void onTurnAccepted(ClaudeNativeSession session) {
                // A parked session's existence does not mean it took this seed.
                // Only current-turn acceptance consumes it, even on later failure.
                claudeNeedsSeed = false;
                result.claudeNativeSession = session;
            }

            @Override
            public void onActivity(String label) {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onActivity(label);
            }

            @Override
            public void onToolProgress(String callId, String name, long elapsedMillis) {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onToolProgress(callId, name, elapsedMillis);
            }

            @Override
            public void onToolStart(String callId, String name, String input) {
                result.providerSideEffectsObserved = true;
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) {
                    listener.onToolStart(callId, name, input);
                }
            }

            @Override
            public void onToolInput(String callId, String name, String input) {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onToolInput(callId, name, input);
            }

            @Override
            public void onToolOutput(String callId, String name, String output) {
                result.providerSideEffectsObserved = true;
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onToolOutput(callId, name, output);
            }

            @Override
            public void onToolInputDelta(String delta) {
                reportToolInputDelta(delta);
            }

            @Override
            public void onNotice(String notice) {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onNotice(notice);
            }

            @Override
            public void onModelEndedTurn() {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onModelEndedTurn();
            }

            @Override
            public void onCompactionStarted() {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onCompactionStarted();
            }

            @Override
            public void onCompactionSkipped(String detail) {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onCompactionSkipped(detail);
            }

            @Override
            public void onCompacted(String trigger, long tokensBefore) {
                result.lastRequestInputTokens = 0;
                claudeCompactionFailed = false;
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onCompacted(trigger, tokensBefore);
            }

            @Override
            public void onCompactionFailed(String detail) {
                // Cancelling the turn also stops a compaction in progress.
                if (!isCancelled()) claudeCompactionFailed = true;
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onCompactionFailed(detail);
            }

            @Override
            public void onRetry(int attempt, int maxAttempts, long delayMs,
                                String reason) {
                // Claude Code retries on its own; surface it where every
                // other route shows its retries.
                emitConnectivityEvent(new ConnectivityEvent(
                        config.getProvider(), attempt, maxAttempts,
                        Duration.ofMillis(delayMs), reason));
            }

            @Override
            public void onToolComplete(String callId, String name, String output,
                                       int exitCode, boolean error) {
                result.providerSideEffectsObserved = true;
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) {
                    listener.onToolComplete(
                            callId, name, output, exitCode, error);
                }
            }

            @Override
            public void onCacheWriteTtl(long cacheWrite5m, long cacheWrite1h) {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onCacheWriteTtl(cacheWrite5m, cacheWrite1h);
            }

            @Override
            public void onUsageAccount(String account) {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onUsageAccount(account);
            }

            @Override
            public void onServedModel(String model) {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onServedModel(model);
            }

            @Override
            public void onTokenUsage(long input, long output,
                                     long cacheRead, long cacheCreation) {
                result.inputTokens += Math.max(0, input);
                result.outputTokens += Math.max(0, output);
                result.cacheReadTokens += Math.max(0, cacheRead);
                result.cacheCreationTokens += Math.max(0, cacheCreation);
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) {
                    listener.onTokenUsage(
                            input, output, cacheRead, cacheCreation);
                }
            }

            @Override
            public void onContextUsage(long contextTokens) {
                result.lastRequestInputTokens = Math.max(0L, contextTokens);
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onContextUsage(contextTokens);
            }

            @Override
            public void onModelLimits(int contextWindow, int maxOutputTokens) {
                claudeModelLimits = new ClaudeModelLimits(effectiveModel,
                        new ModelContextResolver.ModelLimits(contextWindow, maxOutputTokens));
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onModelLimits(contextWindow, maxOutputTokens);
            }

            @Override
            public void onSteps(int steps) {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) listener.onSteps(steps);
            }

            @Override
            public void onThinking(String reasoningDelta) {
                // Same pipeline every other lane feeds: renders in the
                // live thinking renderer when installed, dropped
                // otherwise (capture lanes must not receive reasoning).
                printThinkingChunk(reasoningDelta);
            }
        };
    }

    /**
     * Continue a Claude Code native session saved by an earlier Kompile process.
     * It already holds this conversation, so the next turn restores none.
     */
    public void resumeClaudeNativeSession(String sessionId, String instructionsDigest) {
        synchronized (historyLock) {
            claudeClient().resumeSession(sessionId, instructionsDigest);
            claudeNeedsSeed = false;
            claudeCompactionFailed = false;
        }
    }

    /**
     * True after Claude Code reported that it could not compact its session or
     * that a request no longer fit the context window, until that session
     * compacts or is replaced.
     */
    public boolean claudeCompactionFailed() {
        return claudeCompactionFailed;
    }

    /**
     * The limits Claude Code reported enforcing on its last turn with this model,
     * or null before it reported any or off its route. Claude Code applies its own
     * settings, such as a disabled 1M window, which the model catalogs cannot
     * see. This is model capacity, not its separately configured auto-compact
     * window; use contextBudgetLimits for the working budget.
     */
    public ModelContextResolver.ModelLimits claudeReportedLimits(String modelOverride) {
        ClaudeModelLimits reported = claudeModelLimits;
        if (reported == null || resolveRoute(modelOverride).protocol() != WireProtocol.CLAUDE_CLI) {
            return null;
        }
        String model = modelOverride != null && !modelOverride.isBlank() ? modelOverride : config.getModel();
        return Objects.equals(reported.model(), model) ? reported.limits() : null;
    }

    /**
     * The limits agy last reported enforcing via ACP {@code usage_update} for this model,
     * or null before agy reported any or off its route.
     */
    public ModelContextResolver.ModelLimits agyReportedLimits(String modelOverride) {
        ClaudeModelLimits reported = agyModelLimits;
        if (reported == null || resolveRoute(modelOverride).protocol() != WireProtocol.AGY_CLI) {
            return null;
        }
        String model = modelOverride != null && !modelOverride.isBlank() ? modelOverride : config.getModel();
        return Objects.equals(reported.model(), model) ? reported.limits() : null;
    }

    /**
     * The limits the active native transport (Claude Code, agy, or generic ACP) last reported
     * enforcing for this model, or null when none has been reported.
     */
    public ModelContextResolver.ModelLimits reportedNativeLimits(String modelOverride) {
        WireProtocol protocol = resolveRoute(modelOverride).protocol();
        if (protocol == WireProtocol.CLAUDE_CLI) return claudeReportedLimits(modelOverride);
        if (protocol == WireProtocol.AGY_CLI) return agyReportedLimits(modelOverride);
        if (protocol == WireProtocol.ACP_CLI) {
            ClaudeModelLimits reported = acpModelLimits;
            if (reported == null) return null;
            String model = modelOverride != null && !modelOverride.isBlank() ? modelOverride : config.getModel();
            return Objects.equals(reported.model(), model) ? reported.limits() : null;
        }
        return null;
    }

    /** Restore a validated agy native-session report before the next agy turn starts. */
    public void restoreAgyReportedLimits(String model, ModelContextResolver.ModelLimits limits) {
        if (limits == null || limits.contextWindow() <= 0
                || resolveRoute(model).protocol() != WireProtocol.AGY_CLI) return;
        agyModelLimits = new ClaudeModelLimits(model, limits);
    }

    /** Resolve the working budget, retaining raw native model limits separately for persistence. */
    public ModelContextResolver.ModelLimits contextBudgetLimits(ModelContextResolver resolver, String modelOverride) {
        var reported = reportedNativeLimits(modelOverride);
        var limits = resolver.resolveLimits(config, modelOverride, reported);
        // A provider that already rejected a smaller request bounds the working
        // budget whatever the catalog claims: the auto-compact ratio is applied
        // to this window, so clamping it is what makes proactive compaction fire
        // BEFORE the next rejection instead of after it (models.dev advertises
        // ~1M tokens for glm-5.3-flash; the coding endpoint rejects far below).
        long learned = learnedContextWindowTokens();
        if (learned > 0 && learned < limits.contextWindow()) {
            limits = new ModelContextResolver.ModelLimits(
                    (int) Math.min(learned, Integer.MAX_VALUE), limits.maxOutputTokens());
        }
        if (resolveRoute(modelOverride).protocol() != WireProtocol.CLAUDE_CLI) return limits;
        int window = reported != null && reported.contextWindow() > 0
                ? Math.min(limits.contextWindow(), reported.contextWindow()) : limits.contextWindow();
        return new ModelContextResolver.ModelLimits(claudeContextPolicy(modelOverride).budgetWindow(window),
                limits.maxOutputTokens());
    }

    public boolean claudeHasConfiguredCompactWindow(String modelOverride) {
        if (resolveRoute(modelOverride).protocol() != WireProtocol.CLAUDE_CLI) return false;
        var policy = claudeContextPolicy(modelOverride);
        return policy.autoCompactEnabled() && policy.autoCompactWindow() > 0;
    }

    /** This is configuration, not a claimed exact trigger or measured provider occupancy. */
    public String claudeCompactionPolicyDescription(String modelOverride) {
        var policy = claudeContextPolicy(modelOverride);
        String window = policy.autoCompactWindow() > 0
                ? String.format(java.util.Locale.ROOT, "%,d tokens (capped at the model limit)", policy.autoCompactWindow())
                : "native default";
        return "Claude Code auto-compaction: " + (policy.autoCompactEnabled() ? "enabled" : "disabled")
                + " in local Claude settings; configured window: " + window
                + ". Trigger/headroom are native-managed, not Kompile's threshold."
                + " Last request input and native pre-compaction tokens are different measurements.";
    }

    private ClaudeContextPolicy claudeContextPolicy(String modelOverride) {
        String model = modelOverride != null && !modelOverride.isBlank() ? modelOverride : config.getModel();
        return ClaudeContextPolicy.read(workingDirectory, model, claudePolicyEnvironment);
    }

    /** Restore a validated native-session report before the next Claude process starts. */
    public void restoreClaudeReportedLimits(String model, ModelContextResolver.ModelLimits limits) {
        if (limits == null || limits.contextWindow() <= 0
                || resolveRoute(model).protocol() != WireProtocol.CLAUDE_CLI) return;
        claudeModelLimits = new ClaudeModelLimits(model, limits);
    }

    /**
     * True when the Claude Code session already holds the conversation: it completed
     * a turn or was resumed. A new session, or one whose first turn failed, receives
     * the conversation restored from Kompile's history on its next turn.
     */
    public boolean claudeSessionHoldsConversation() {
        return !claudeNeedsSeed;
    }

    /** The live Claude Code native session, or null when none has started. */
    public ClaudeNativeSession claudeNativeSession() {
        ClaudeCliClient client = claudeServeClient;
        return client == null ? null : client.nativeSession();
    }

    /** The live Antigravity CLI (agy) conversation id, or null when none has started. */
    public String agyNativeSession() {
        AgyCliClient client = agyServeClient;
        return client == null ? null : client.nativeSessionId();
    }

    /**
     * Reattach the agy client to a previously recorded native conversation id so
     * restarts continue the same agy conversation instead of starting an empty one.
     */
    public void resumeAgyNativeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        synchronized (historyLock) {
            agyClient().resumeSession(sessionId);
            agyNeedsSeed = false;
        }
    }

    /**
     * The MCP servers of the Claude Code process serving this session, or null
     * when no process serves it yet.
     */
    public List<ClaudeMcpServer> claudeMcpServers(Duration timeout) throws IOException {
        ClaudeCliClient client = claudeServeClient;
        return client == null ? null : client.mcpServers(timeout);
    }

    /**
     * Restart one MCP server of the Claude Code process serving this session.
     * False when no process serves it yet.
     */
    public boolean reconnectClaudeMcpServer(String name, Duration timeout) throws IOException {
        ClaudeCliClient client = claudeServeClient;
        return client != null && client.reconnectMcpServer(name, timeout);
    }

    // ── Antigravity CLI transport (Gemini's OAuth/native route) ──────────────

    /**
     * One agy CLI turn. A new conversation receives the earlier conversation
     * ahead of the message, labeled as past turns; later turns resume the agy
     * conversation with {@code --conversation}. Images and text files ride as
     * ACP prompt blocks after the text. Failures before any process starts stay
     * replayable; anything after that does not.
     */
    private StreamResult streamAgyCli(String userMessage, String systemPrompt,
                                       ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
                                       String effectiveModel, List<AttachmentInput> attachments,
                                       String continuationPrompt) {
        StreamResult result = new StreamResult();
        // Usage on this route rides the CLI's own turn envelope; only that
        // last report describes the session, and 0 means agy reported none.
        result.lastRequestInputTokens = 0;
        List<AcpContent> agyAttachments;
        try {
            agyAttachments = agyAttachments(attachments);
        } catch (IllegalArgumentException e) {
            return attachmentFailure(e.getMessage());
        }
        StringBuilder streamed = new StringBuilder();
        try {
            AgyCliClient client = agyClient();
            boolean personalLogin;
            try {
                // Resolved every turn: the chat may switch credentials between turns.
                ChatConfig.AgyLogin login = config.resolveAgyLogin();
                client.setLogin(login);
                personalLogin = ChatConfig.agyPersonalLogin(login);
            } catch (ChatConfig.AuthenticationException e) {
                recordStreamFailure(result, e, "[Error: ");
                return result;
            }
            boolean toolFree = claudeMode.toolFree();
            // Kompile's instructions extend agy's own system prompt (ACP systemPrompt.append) on a
            // login Google allows a harness on; a personal sign-in gets none. Utility prompts that
            // already carry their instruction verbatim do not repeat it in systemPrompt.append.
            boolean duplicatedSystem = systemPrompt != null && !systemPrompt.isBlank()
                    && userMessage != null && userMessage.startsWith(systemPrompt);
            client.setSystemPromptAppend(personalLogin || duplicatedSystem ? null : systemPrompt);
            StringBuilder prompt = new StringBuilder();
            if (continuationPrompt != null) {
                // A continuation resumes the same conversation whose turn already
                // ran: the instructions and seed rode with the original message, so
                // the nudge goes in alone while the history bookkeeping below still
                // records the user's prompt with the recovered answer.
                agyNeedsSeed = false;
                prompt.append(continuationPrompt);
            } else if (toolFree) {
                // Isolated utility request (title generation, one-shot): send only the utility
                // prompt with no restored chat seed, compaction reload, or history recording.
                prompt.append(userMessage == null ? "" : userMessage);
            } else {
                // On a personal Google login agy is the agent and the user prompts it directly:
                // Kompile sends what the user typed (reminders after it) and keeps its own copy of
                // the transcript, but no harness instructions, replayed history or reloads. agy
                // keeps the conversation itself and resumes it across restarts.
                String restored = agyNeedsSeed && !personalLogin
                        ? restoredConversation(systemPrompt, userMessage) : "";
                if (!restored.isEmpty()) {
                    prompt.append(restored).append("\n\n");
                }
                // After agy compacted the conversation, the memory files and skills it used
                // ride ahead of this message; the summary keeps at most a mention of them.
                NativeCompactionReload reload = client.compactionReload();
                String message = personalLogin ? userMessage : reload.withPendingReload(userMessage);
                reload.recordPrompt(userMessage);
                // The message leads with what the user typed; their reminders follow it.
                prompt.append(message == null ? "" : ReminderManager.moveReminderBlockToEnd(message));
            }
            String text = client.sendAcp(effectiveModel, prompt.toString(), agyAttachments,
                    agyAcpEvents(result, streamed),
                    usage -> onAgyContextUsage(effectiveModel, result, usage));
            result.text = text;
            if (streamed.length() == 0) {
                printStreamingChunk(text);
            }
            if (!toolFree) {
                appendOpenCodeHistory(userMessage, attachments, text);
                agyNeedsSeed = false;
            }
            result.agyNativeSession = client.nativeSessionId();
        } catch (AgyCliClient.TurnNotStartedException e) {
            // The provider never answered; the connectivity retry loop may replay.
            recordStreamFailure(result, e, "[Error: ");
        } catch (Exception e) {
            // A turn that began holds partial provider-side state in its own
            // conversation; keep the result non-replayable and still preserve the
            // agy conversation id if one was opened before the failure/cancellation.
            result.providerSideEffectsObserved = true;
            if (streamed.length() > 0) {
                String partial = AgyAcpSession.stripTerminalWarningBanner(streamed.toString());
                if (!partial.isEmpty()) result.text = partial;
            }
            AgyCliClient activeClient = agyServeClient;
            if (activeClient != null && activeClient.nativeSessionId() != null) {
                result.agyNativeSession = activeClient.nativeSessionId();
            }
            recordStreamFailure(result, e, "[Error: ");
        }
        return result;
    }

    /**
     * The chat's attachments as ACP prompt blocks: images as image blocks, text
     * files as embedded resources. Anything else is refused before agy starts.
     */
    static List<AcpContent> agyAttachments(List<AttachmentInput> attachments) {
        if (attachments == null || attachments.isEmpty()) return List.of();
        List<AcpContent> blocks = new ArrayList<>(attachments.size());
        for (AttachmentInput attachment : attachments) {
            if (attachment.isImage() && attachment.base64Data() != null) {
                String mime = attachment.mimeType() == null || attachment.mimeType().isBlank()
                        ? "image/png" : attachment.mimeType();
                blocks.add(new AcpContent.Image(mime, attachment.base64Data()));
            } else if (attachment.textContent() != null) {
                String uri = attachment.path() == null || attachment.path().isBlank()
                        ? "attachment:text"
                        : Path.of(attachment.path()).toAbsolutePath().toUri().toString();
                blocks.add(new AcpContent.TextResource(uri, attachment.mimeType(), attachment.textContent()));
            } else {
                throw new IllegalArgumentException("The Antigravity CLI (agy) route takes images and"
                        + " text files; '" + attachment.path() + "' is neither");
            }
        }
        return blocks;
    }

    /** Record live ACP {@code usage_update} occupancy and context window for an agy turn. */
    void onAgyContextUsage(String effectiveModel, StreamResult result, AgyAcpSession.ContextUsage usage) {
        if (usage == null) return;
        recordNativeAcpContextUsage(effectiveModel, result, usage.usedTokens(), usage.contextWindowTokens(), false);
    }

    private void onAcpSessionUpdate(String effectiveModel, StreamResult result, AcpSessionUpdate update) {
        if (update instanceof AcpSessionUpdate.UsageUpdated usage) {
            recordNativeAcpContextUsage(effectiveModel, result, usage.usedTokens(), usage.contextSizeTokens(), true);
        }
    }

    private void recordNativeAcpContextUsage(String effectiveModel, StreamResult result,
                                             long usedTokens, long contextWindowTokens, boolean genericAcp) {
        ProviderActivityListener listener = providerActivityListener;
        if (contextWindowTokens > 0L) {
            int window = (int) Math.min(contextWindowTokens, Integer.MAX_VALUE);
            ClaudeModelLimits limits = new ClaudeModelLimits(
                    effectiveModel, new ModelContextResolver.ModelLimits(window, 0));
            if (genericAcp) {
                acpModelLimits = limits;
            } else {
                agyModelLimits = limits;
            }
            if (listener != null) {
                listener.onModelLimits(window, 0);
            }
        }
        if (usedTokens > 0L) {
            if (result != null) {
                result.lastRequestInputTokens = usedTokens;
            }
            if (listener != null) {
                listener.onContextUsage(usedTokens);
            }
        }
    }

    /**
     * Maps one agy ACP turn's raw {@link AcpEvent}s to the chat's activity and usage surfaces.
     * Pairs parallel tool calls by ACP {@code toolCallId} (falling back to FIFO per raw name when
     * absent) and unwraps {@code call_mcp_tool} bridge envelopes on both {@link AcpEvent.ToolStarted}
     * and late {@link AcpEvent.ToolUpdated} notifications.
     */
    Consumer<AcpEvent> agyAcpEvents(StreamResult result, StringBuilder streamed) {
        int[] toolCounter = {0};
        Map<String, String> activeNameById = new HashMap<>();
        Map<String, String> rawNameById = new HashMap<>();
        Map<String, ArrayDeque<String>> pendingWithoutId = new HashMap<>();
        return event -> {
            if (event instanceof AcpEvent.Text chunk) {
                streamed.append(chunk.text());
                printStreamingChunk(chunk.text());
                return;
            }
            if (event instanceof AcpEvent.Thought thinking) {
                printThinkingChunk(thinking.text());
                return;
            }
            if (event instanceof AcpEvent.ToolStarted started) {
                result.providerSideEffectsObserved = true;
                String rawName = started.name() == null ? "" : started.name();
                String[] call = unwrapAgyMcpBridgeCall(rawName, started.input());
                String name = call[0] == null ? rawName : call[0];
                String input = call[1] == null ? "" : call[1];
                boolean hasId = started.toolCallId() != null && !started.toolCallId().isBlank();
                String callId = hasId ? started.toolCallId() : "agy-tool-" + ++toolCounter[0];
                activeNameById.put(callId, name);
                rawNameById.put(callId, rawName);
                if (!hasId) {
                    pendingWithoutId.computeIfAbsent(rawName, key -> new ArrayDeque<>()).addLast(callId);
                }
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) {
                    listener.onToolStart(callId, name, input);
                }
                return;
            }
            if (event instanceof AcpEvent.ToolUpdated updated) {
                String callId = updated.toolCallId();
                if (callId == null || callId.isBlank()) {
                    return;
                }
                String rawName = (updated.name() != null && !updated.name().isBlank())
                        ? updated.name()
                        : rawNameById.getOrDefault(callId, activeNameById.getOrDefault(callId, ""));
                String[] call = unwrapAgyMcpBridgeCall(rawName, updated.input());
                String name = (call[0] != null && !call[0].isBlank())
                        ? call[0]
                        : activeNameById.getOrDefault(callId, rawName);
                String input = call[1] == null ? "" : call[1];
                String previousName = activeNameById.put(callId, name);
                if (updated.name() != null && !updated.name().isBlank()) {
                    rawNameById.put(callId, updated.name());
                }
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null && (!input.isEmpty() || !name.equals(previousName))) {
                    listener.onToolInput(callId, name, input);
                }
                return;
            }
            if (event instanceof AcpEvent.ToolFinished finished) {
                String rawName = finished.name() == null ? "" : finished.name();
                String callId = finished.toolCallId();
                if (callId == null || callId.isBlank()) {
                    ArrayDeque<String> calls = pendingWithoutId.get(rawName);
                    callId = calls != null && !calls.isEmpty()
                            ? calls.removeFirst() : "agy-tool-" + ++toolCounter[0];
                }
                rawNameById.remove(callId);
                String trackedName = activeNameById.remove(callId);
                String name = (trackedName != null && !trackedName.isBlank()) ? trackedName : rawName;
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) {
                    listener.onToolComplete(callId, name,
                            finished.output() == null ? "" : finished.output(),
                            finished.failed() ? 1 : 0, finished.failed());
                }
                return;
            }
            if (event instanceof AcpEvent.TurnUsage turn) {
                if (turn.inputTokens() > 0) result.inputTokens = turn.inputTokens();
                if (turn.outputTokens() > 0) result.outputTokens = turn.outputTokens();
                if (turn.cacheReadTokens() > 0) result.cacheReadTokens = turn.cacheReadTokens();
                if (turn.cacheWriteTokens() > 0) result.cacheCreationTokens = turn.cacheWriteTokens();
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) {
                    listener.onTokenUsage(turn.inputTokens(), turn.outputTokens(),
                            turn.cacheReadTokens(), turn.cacheWriteTokens());
                }
            }
        };
    }

    /** Maps one agy turn's stream events to the chat's activity and usage surfaces. */
    private Consumer<PassthroughStreamParser.PassthroughEvent> agyEvents(
            StreamResult result, StringBuilder streamed) {
        int[] toolCounter = {0};
        // Agy's settled tool calls carry the tool name, not a call id; pair them
        // FIFO per raw step name with the ids the ACTIVE events already handed out
        // (agy runs one tool at a time, so order is the pairing contract).
        Map<String, ArrayDeque<String>> pendingToolCalls = new HashMap<>();
        // Inner names of agy's call_mcp_tool bridge calls, paired the same way so
        // the completion reports the tool the user actually sees running.
        Map<String, ArrayDeque<String>> pendingBridgeNames = new HashMap<>();
        return event -> {
            if (event instanceof PassthroughStreamParser.TextChunk chunk) {
                streamed.append(chunk.text());
                printStreamingChunk(chunk.text());
                return;
            }
            if (event instanceof PassthroughStreamParser.ThinkingChunk thinking) {
                printThinkingChunk(thinking.text());
                return;
            }
            if (event instanceof PassthroughStreamParser.ToolUse toolUse) {
                result.providerSideEffectsObserved = true;
                String[] call = unwrapAgyMcpBridgeCall(toolUse.name(), toolUse.input());
                String name = call[0];
                String input = call[1];
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) {
                    String callId = "agy-tool-" + ++toolCounter[0];
                    String rawName = toolUse.name();
                    pendingToolCalls.computeIfAbsent(rawName, key -> new ArrayDeque<>()).addLast(callId);
                    if (!name.equals(rawName)) {
                        pendingBridgeNames.computeIfAbsent(rawName, key -> new ArrayDeque<>()).addLast(name);
                    }
                    listener.onToolStart(callId, name, input);
                }
                return;
            }
            if (event instanceof PassthroughStreamParser.ToolComplete done) {
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) {
                    ArrayDeque<String> calls = pendingToolCalls.get(done.name());
                    String callId = calls == null || calls.isEmpty()
                            ? "agy-tool-" + ++toolCounter[0] : calls.pollFirst();
                    ArrayDeque<String> innerNames = pendingBridgeNames.get(done.name());
                    String name = innerNames == null || innerNames.isEmpty()
                            ? done.name() : innerNames.pollFirst();
                    listener.onToolComplete(callId, name, done.output(),
                            done.exitCode(), done.error());
                }
                return;
            }
            if (event instanceof PassthroughStreamParser.TurnComplete turn) {
                // The result envelope settles the turn's cumulative usage; it
                // replaces, not adds to, what this turn reported so far.
                if (turn.inputTokens() > 0) result.inputTokens = turn.inputTokens();
                if (turn.outputTokens() > 0) result.outputTokens = turn.outputTokens();
                if (turn.cacheReadTokens() > 0) result.cacheReadTokens = turn.cacheReadTokens();
                if (turn.cacheCreationTokens() > 0) result.cacheCreationTokens = turn.cacheCreationTokens();
                ProviderActivityListener listener = providerActivityListener;
                if (listener != null) {
                    listener.onTokenUsage(turn.inputTokens(), turn.outputTokens(),
                            turn.cacheReadTokens(), turn.cacheCreationTokens());
                }
            }
        };
    }

    /**
     * Agy bridges every MCP server tool through one {@code call_mcp_tool} step
     * ({@code ServerName}/{@code ToolName}/{@code Arguments}); the harness renders
     * and tracks the inner tool, not the bridge. Identity when the call is not the
     * bridge or its envelope cannot be read.
     */
    static String[] unwrapAgyMcpBridgeCall(String name, String input) {
        if (name == null || !"call_mcp_tool".equalsIgnoreCase(name.trim())) {
            return new String[]{name, input};
        }
        try {
            JsonNode envelope = new ObjectMapper().readTree(
                    input == null || input.isBlank() ? "{}" : input);
            String inner = envelope.path("ToolName").asText("");
            if (inner.isBlank()) {
                inner = envelope.path("toolName").asText(envelope.path("tool_name").asText(""));
            }
            if (inner.isBlank()) {
                return new String[]{name, input};
            }
            JsonNode args = envelope.path("Arguments");
            if (args.isMissingNode() || args.isNull()) {
                args = envelope.path("arguments");
            }
            String innerInput = args.isMissingNode() || args.isNull()
                    ? ""
                    : (args.isTextual() ? args.asText() : args.toString());
            return new String[]{inner, innerInput};
        } catch (Exception unparsable) {
            return new String[]{name, input};
        }
    }

    private AgyCliClient agyClient() {
        AgyCliClient client = agyServeClient;
        if (client == null) {
            synchronized (this) {
                client = agyServeClient;
                if (client == null) {
                    client = new AgyCliClient(workingDirectory.toString());
                    client.setBinaryOverride(agyBinaryOverride);
                    client.setExtraLaunchEnvironment(agyExtraEnvironment);
                    client.setCancellationCheck(this::isCancelled);
                    if (claudeMode.toolFree()) {
                        client.setToolFree(true, claudeMode.preferredEffort());
                        client.setSkipPermissions(false);
                    } else {
                        client.setProcessPanel(claudeTaskProcesses);
                        client.setSubagentDepth(subagentDepth);
                        client.setSubagentEnvironment(subagentEnvironment);
                        client.setSkipPermissions(true);
                        client.setWorkerPreloadTools(workerPreloadTools);
                        client.setMemoryToolGate(memoryToolGateClosed);
                        client.setAdditionalMcpServers(additionalMcpServers);
                        try {
                            // Antigravity reads the shared user-wide mcp_config.json, a worker's
                            // agy as well: over ACP it loads no workspace config. The entry is the
                            // same for every session; this client's launch carries its identity.
                            if (McpToolInjection.injectTools(workingDirectory, "agy") != null) {
                                client.setMcpServerEnvironment(McpToolInjection.agyServerEnvironment(null));
                            }
                        } catch (Exception injectionFailure) {
                            System.err.println("  [MCP] Antigravity tool injection failed: "
                                    + injectionFailure.getMessage());
                        }
                    }
                    agyServeClient = client;
                }
            }
        }
        return client;
    }

    /** Tear the native agy transport down; the next turn seeds a fresh conversation. */
    private void resetAgyClient() {
        AgyCliClient client = agyServeClient;
        agyServeClient = null;
        agyNeedsSeed = true;
        if (client != null) {
            client.close();
        }
    }

    /** Active generic ACP client for this conversation, lazily created on first use. */
    public AcpCliClient getAcpClient() {
        return acpClient();
    }

    private AcpCliClient acpClient() {
        AcpCliClient client = acpServeClient;
        if (client == null) {
            synchronized (this) {
                client = acpServeClient;
                if (client == null) {
                    client = new AcpCliClient(workingDirectory);
                    client.configure(config);
                    client.setCancellationCheck(this::isCancelled);
                    client.setAdditionalMcpServers(additionalMcpServers);
                    acpServeClient = client;
                }
            }
        } else {
            client.configure(config);
        }
        return client;
    }

    /** Tear down the generic ACP client; the next turn starts a fresh session. */
    public void resetAcpClient() {
        AcpCliClient client = acpServeClient;
        acpServeClient = null;
        acpNeedsSeed = true;
        if (client != null) {
            client.close();
        }
    }

    private StreamResult streamAcpCli(String userMessage, String systemPrompt,
                                      ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
                                      String effectiveModel, List<AttachmentInput> attachments,
                                      String continuationPrompt) {
        StreamResult result = new StreamResult();
        result.lastRequestInputTokens = 0;
        List<AcpContent> acpAttachments;
        try {
            acpAttachments = agyAttachments(attachments);
        } catch (IllegalArgumentException e) {
            return attachmentFailure(e.getMessage());
        }
        StringBuilder streamed = new StringBuilder();
        try {
            AcpCliClient client = acpClient();
            StringBuilder prompt = new StringBuilder();
            if (continuationPrompt != null) {
                acpNeedsSeed = false;
                prompt.append(continuationPrompt);
            } else {
                String restored = acpNeedsSeed ? restoredConversation(systemPrompt, userMessage) : "";
                if (!restored.isEmpty()) {
                    prompt.append(restored).append("\n\n");
                }
                prompt.append(userMessage == null ? "" : ReminderManager.moveReminderBlockToEnd(userMessage));
            }
            String text = client.send(effectiveModel, prompt.toString(), acpAttachments,
                    agyEvents(result, streamed),
                    update -> onAcpSessionUpdate(effectiveModel, result, update));
            result.text = text;
            if (streamed.length() == 0 && text != null && !text.isEmpty()) {
                printStreamingChunk(text);
            }
            appendOpenCodeHistory(userMessage, attachments, text);
            acpNeedsSeed = false;
        } catch (AcpCliClient.TurnNotStartedException e) {
            recordStreamFailure(result, e, "[Error: ");
        } catch (Exception e) {
            result.providerSideEffectsObserved = true;
            if (streamed.length() > 0) result.text = streamed.toString();
            recordStreamFailure(result, e, "[Error: ");
        }
        return result;
    }

    private ClaudeCliClient claudeClient() {
        ClaudeCliClient client = claudeServeClient;
        if (client == null) {
            synchronized (this) {
                client = claudeServeClient;
                if (client == null) {
                    client = new ClaudeCliClient(workingDirectory, null, claudeBinaryOverride, claudeMode);
                    client.setSubagentDepth(subagentDepth);
                    client.setSubagentEnvironment(subagentEnvironment);
                    client.setWorkerPreloadTools(workerPreloadTools);
                    client.setReplaceVendorPrompt(replaceWorkerVendorPrompt);
                    client.setSetupToken(config::resolveClaudeCodeToken);
                    client.setTaskProcesses(claudeTaskProcesses);
                    client.setFollowUpListener(followUpMarkers(claudeFollowUpListener));
                    client.setInjectionListener(claudeInjectionListener);
                    client.setAdditionalMcpServers(additionalMcpServers);
                    claudeServeClient = client;
                }
            }
        }
        return client;
    }

    private void appendOpenCodeHistory(String userMessage, String assistantText) {
        appendOpenCodeHistory(userMessage, List.of(), assistantText);
    }

    /**
     * Records a provider-session turn as text. The provider's session keeps the
     * attachment bytes it received; this history keeps a marker for each.
     */
    private void appendOpenCodeHistory(String userMessage, List<AttachmentInput> attachments,
                                       String assistantText) {
        if (userMessage != null || (attachments != null && !attachments.isEmpty())) {
            conversationHistory.add(textRouteUserMessage(userMessage, attachments));
        }
        if (assistantText != null && !assistantText.isBlank()) {
            ObjectNode assistant = objectMapper.createObjectNode();
            assistant.put("role", "assistant");
            assistant.put("content", assistantText);
            conversationHistory.add(assistant);
        }
    }

    /** A user turn as a route with text history keeps it: a marker per attachment, then the text. */
    private ObjectNode textRouteUserMessage(String userMessage, List<AttachmentInput> attachments) {
        ObjectNode user = objectMapper.createObjectNode();
        user.put("role", "user");
        user.put("content", attachmentMarkers(attachments)
                + (userMessage == null ? "" : withoutTurnEnvelopes(userMessage)));
        return user;
    }

    @Override
    public void close() {
        resetOpenCodeClient();
        resetClaudeClient();
        resetAgyClient();
        resetAcpClient();
    }

    /**
     * Clear conversation history (for new sessions).
     */
    public void clearHistory() {
        synchronized (historyLock) {
            conversationHistory.clear();
            toolEvidenceProjection.clear();
            toolResultArchive = null;
            zaiLastRequestEstimateTokens = 0;
            zaiRejectedEstimateTokens = 0;
            zaiRejectedModel = null;
            resetOpenCodeClient();
            resetClaudeClient();
            resetAgyClient();
            resetAcpClient();
        }
    }

    /**
     * Reproject wire history without ending Claude Code's session or its task
     * controls. Provider switching is not chat disposal: the retained process
     * keeps its input, task bridge and follow-up listener until close/new session.
     * If Claude is selected again, its next message receives the rebuilt
     * conversation so it also sees the work done through other providers.
     */
    public void clearHistoryForProviderSwitch() {
        synchronized (historyLock) {
            conversationHistory.clear();
            toolEvidenceProjection.clear();
            toolResultArchive = null;
            // The zai size state deliberately survives this call: it also runs on
            // the compaction rebuild that precedes an overflow retry, and zeroing
            // the learned window there would make the retry measure itself against
            // the catalog window again. The enforced limit is a property of the
            // endpoint, not of the history.
            resetOpenCodeClient();
            claudeNeedsSeed = true;
            // Keeping the agy conversation alive mirrors Claude: the provider's
            // own session is not chat disposal; the next turn of this provider
            // seeds the rebuilt conversation again.
            agyNeedsSeed = true;
            acpNeedsSeed = true;
        }
    }

    /**
     * Add a message to history (for replay/resume support).
     */
    public void addToHistory(String role, String content) {
        synchronized (historyLock) {
            ObjectNode msg = objectMapper.createObjectNode();
            msg.put("role", role);
            msg.put("content", content);
            conversationHistory.add(msg);
        }
    }

    /**
     * Replay a user turn with its attachments, in the shape the route's history keeps
     * after a live turn, so a resumed or re-projected conversation resends what the turn
     * attached. Routes whose history is text keep a marker per attachment, as live.
     */
    public void addReplayedUserTurn(String content, List<AttachmentInput> attachments,
                                    String modelOverride) {
        if (attachments == null || attachments.isEmpty()) {
            addToHistory("user", content);
            return;
        }
        WireProtocol protocol;
        try {
            protocol = resolveRoute(modelOverride).protocol();
        } catch (Exception ignored) {
            protocol = null;
        }
        synchronized (historyLock) {
            conversationHistory.add(userHistoryMessage(protocol, content, attachments));
        }
    }

    private ObjectNode userHistoryMessage(WireProtocol protocol, String text,
                                          List<AttachmentInput> attachments) {
        if (protocol == null) return textRouteUserMessage(text, attachments);
        return switch (protocol) {
            case KOMPILE_LOCAL, KOMPILE_PEER -> kompileServingUserMessage(text, attachments);
            case OPENAI_CHAT, CODE_ASSIST -> openAiUserMessage(text, attachments);
            case ANTHROPIC_MESSAGES -> anthropicUserMessage(text, attachments);
            case OPENAI_RESPONSES -> createResponsesUserMessage(text, attachments);
            case PI_MESSAGES -> createPiUserMessage(text, attachments);
            case OPENCODE, CLAUDE_CLI, AGY_CLI, ACP_CLI -> textRouteUserMessage(text, attachments);
        };
    }

    /**
     * Replay one executed tool call into wire history as a protocol-correct
     * assistant envelope instead of prose. Models imitate the message shapes
     * they see: replaying tool calls as plain "[Tool call ...]" text teaches
     * them to emit tool calls as text, which the loop cannot execute.
     * Formats that cannot carry tool-call envelopes (the flattened serving and
     * legacy routes) deliberately fall back to the portable text form.
     */
    public void addReplayedToolCall(String toolName, String callId, String argumentsJson) {
        addReplayedToolCalls(
                List.of(new ReplayedToolCallInput(toolName, callId, argumentsJson)), null);
    }

    /** Replay one provider assistant turn containing one or more parallel tool calls. */
    public void addReplayedToolCalls(
            List<ReplayedToolCallInput> calls, String modelOverride) {
        if (calls == null || calls.isEmpty()) return;
        synchronized (historyLock) {
            switch (routeHistoryFormat(modelOverride)) {
                case OPENAI_CHAT_ENVELOPE -> {
                    ObjectNode msg = objectMapper.createObjectNode();
                    msg.put("role", "assistant");
                    msg.put("content", "");
                    ArrayNode toolCalls = msg.putArray("tool_calls");
                    for (ReplayedToolCallInput replayed : calls) {
                        ObjectNode call = toolCalls.addObject();
                        call.put("id", replayed.callId());
                        call.put("type", "function");
                        ObjectNode fn = call.putObject("function");
                        fn.put("name", replayed.toolName());
                        fn.put("arguments", replayed.argumentsJson() == null
                                ? "{}" : replayed.argumentsJson());
                    }
                    conversationHistory.add(msg);
                }
                case RESPONSES_ENVELOPE -> {
                    // Responses-native item; the sanitizer retains it, and staged
                    // live outputs dedupe against history outputs by call id.
                    for (ReplayedToolCallInput replayed : calls) {
                        ObjectNode item = objectMapper.createObjectNode();
                        item.put("type", "function_call");
                        item.put("id", "fc_" + UUID.randomUUID().toString().replace("-", ""));
                        item.put("call_id", replayed.callId());
                        item.put("name", replayed.toolName());
                        item.put("arguments", replayed.argumentsJson() == null
                                ? "{}" : replayed.argumentsJson());
                        item.put("status", "completed");
                        conversationHistory.add(item);
                    }
                }
                case ANTHROPIC_ENVELOPE -> {
                    ObjectNode msg = objectMapper.createObjectNode();
                    msg.put("role", "assistant");
                    ArrayNode content = msg.putArray("content");
                    for (ReplayedToolCallInput replayed : calls) {
                        ObjectNode block = content.addObject();
                        block.put("type", "tool_use");
                        block.put("id", replayed.callId());
                        block.put("name", replayed.toolName());
                        block.set("input", parseArgumentsOrEmpty(replayed.argumentsJson()));
                    }
                    conversationHistory.add(msg);
                }
                case KOMPILE_SERVING_ENVELOPE -> {
                    // Match live streamKompileServing() history shape so buildKompileServingMessages()
                    // emits native structured toolCalls instead of "[Tool call ...]" prose.
                    ObjectNode msg = objectMapper.createObjectNode();
                    msg.put("role", "assistant");
                    msg.put("content", "");
                    ArrayNode toolCalls = msg.putArray("tool_calls");
                    for (ReplayedToolCallInput replayed : calls) {
                        ObjectNode call = toolCalls.addObject();
                        call.put("id", replayed.callId());
                        call.put("name", replayed.toolName());
                        call.set("arguments", parseArgumentsOrEmpty(replayed.argumentsJson()));
                    }
                    conversationHistory.add(msg);
                }
                case TEXT -> {
                    for (ReplayedToolCallInput replayed : calls) {
                        addToHistory("assistant", "[Tool call " + replayed.toolName() + " "
                                + replayed.callId() + "]\n"
                                + (replayed.argumentsJson() == null
                                ? "{}" : replayed.argumentsJson()));
                    }
                }
            }
        }
    }

    /**
     * Replay one tool result into wire history, pairing it with its call
     * envelope when the active route supports them.
     */
    public void addReplayedToolResult(String toolName, String callId, String output) {
        addReplayedToolResults(
                List.of(new ToolCallResultInput(callId, toolName, output, false)), null);
    }

    /** Replay one provider result turn for one or more parallel tool calls. */
    public void addReplayedToolResults(
            List<ToolCallResultInput> results, String modelOverride) {
        if (results == null || results.isEmpty()) return;
        synchronized (historyLock) {
            protectToolResultErrors(results);
            switch (routeHistoryFormat(modelOverride)) {
                case OPENAI_CHAT_ENVELOPE, KOMPILE_SERVING_ENVELOPE -> {
                    for (ToolCallResultInput replayed : results) {
                        ObjectNode msg = objectMapper.createObjectNode();
                        msg.put("role", "tool");
                        msg.put("tool_call_id", replayed.callId);
                        msg.put("content", replayed.output == null ? "" : replayed.output);
                        if (replayed.name != null) msg.put("name", replayed.name);
                        conversationHistory.add(msg);
                    }
                }
                case RESPONSES_ENVELOPE -> {
                    // Pair with the replayed function_call item so the sanitizer
                    // retains both; a live re-submission of the same output is
                    // deduped by prepareResponsesToolResultItems.
                    for (ToolCallResultInput replayed : results) {
                        ObjectNode item = objectMapper.createObjectNode();
                        item.put("type", "function_call_output");
                        item.put("call_id", replayed.callId);
                        item.put("output", replayed.output == null ? "" : replayed.output);
                        conversationHistory.add(item);
                    }
                }
                case ANTHROPIC_ENVELOPE -> {
                    ObjectNode msg = objectMapper.createObjectNode();
                    msg.put("role", "user");
                    ArrayNode content = msg.putArray("content");
                    for (ToolCallResultInput replayed : results) {
                        ObjectNode block = content.addObject();
                        block.put("type", "tool_result");
                        block.put("tool_use_id", replayed.callId);
                        block.put("content", replayed.output == null ? "" : replayed.output);
                        if (replayed.isError) block.put("is_error", true);
                    }
                    conversationHistory.add(msg);
                }
                case TEXT -> {
                    for (ToolCallResultInput replayed : results) {
                        addToHistory("user", "[Tool result " + replayed.name + " "
                                + replayed.callId + "]\n"
                                + (replayed.output == null ? "" : replayed.output));
                    }
                }
            }
        }
    }

    enum RouteHistoryFormat { OPENAI_CHAT_ENVELOPE, RESPONSES_ENVELOPE, ANTHROPIC_ENVELOPE, KOMPILE_SERVING_ENVELOPE, TEXT }

    private RouteHistoryFormat routeHistoryFormat(String modelOverride) {
        try {
            return switch (resolveRoute(modelOverride).protocol()) {
                case OPENAI_CHAT, CODE_ASSIST -> RouteHistoryFormat.OPENAI_CHAT_ENVELOPE;
                case OPENAI_RESPONSES -> RouteHistoryFormat.RESPONSES_ENVELOPE;
                case ANTHROPIC_MESSAGES -> RouteHistoryFormat.ANTHROPIC_ENVELOPE;
                case KOMPILE_LOCAL, KOMPILE_PEER -> RouteHistoryFormat.KOMPILE_SERVING_ENVELOPE;
                default -> RouteHistoryFormat.TEXT;
            };
        } catch (Exception ignored) {
            return RouteHistoryFormat.TEXT;
        }
    }

    private JsonNode parseArgumentsOrEmpty(String argumentsJson) {
        if (argumentsJson != null && !argumentsJson.isBlank()) {
            try {
                JsonNode parsed = objectMapper.readTree(argumentsJson);
                // A JSON scalar/null parses without exception but is still not a
                // valid Anthropic tool_use input; only an object is accepted.
                if (parsed.isObject()) return parsed;
            } catch (Exception ignored) {
                // Fall through to the empty object below.
            }
        }
        return objectMapper.createObjectNode();
    }

    /**
     * One-shot streaming completion that does NOT mutate conversation history.
     * Used for utility calls like summarization where we want the model's
     * output but must not pollute the ongoing chat with the request/response.
     * <p>
     * Internally: snapshot history, clear, call streamChat (which would add
     * the request turn), then restore the snapshot — yielding a clean call.
     */
    public StreamResult streamOneShot(String prompt, String systemPrompt, String modelOverride) {
        return streamOneShotIsolated(prompt, systemPrompt, modelOverride, 0);
    }

    /**
     * Utility ceiling on supported HTTP transports; live chat policy stays untouched.
     * Native CLI/session transports (including subscription Codex) own their limits.
     */
    public StreamResult streamOneShot(String prompt, String systemPrompt, String modelOverride,
                                     int maxOutputTokens) {
        if (getClass() != DirectLlmClient.class) {
            // Preserve existing specialization/test interception of the three-argument API.
            return streamOneShot(prompt, systemPrompt, modelOverride);
        }
        return streamOneShotIsolated(prompt, systemPrompt, modelOverride, maxOutputTokens);
    }

    private StreamResult streamOneShotIsolated(
            String prompt, String systemPrompt, String modelOverride, int maxOutputTokens) {
        if (getClass() == DirectLlmClient.class) {
            // Utility calls must not clear or lock the live chat history while a
            // judge/summary network request is in flight. A fresh client also gives
            // provider-owned OpenCode a genuinely isolated native session.
            try (DirectLlmClient isolated = new DirectLlmClient(
                    config, objectMapper, connectivityPolicy(), workingDirectory)) {
                isolated.setCancelSignal(cancelSignal);
                // A one-shot request answers from its prompt: no tools on any route.
                isolated.claudeMode = oneShotClaudeMode();
                isolated.claudeBinaryOverride = claudeBinaryOverride;
                isolated.agyBinaryOverride = agyBinaryOverride;
                isolated.agyExtraEnvironment = agyExtraEnvironment;
                String cacheSessionId = activePromptCacheSessionId();
                if (cacheSessionId != null) {
                    // Keep utility calls on a distinct affinity shard even when the
                    // original key already occupies the provider's 64-char limit.
                    isolated.setPromptCacheSessionId("utility:" + cacheSessionId);
                }
                if (cancellationCheck != null) {
                    isolated.setCancellationCheck(cancellationCheck);
                }
                if (maxOutputTokens > 0) {
                    int ceiling = wireMaxOutputTokens > 0
                            ? Math.min(maxOutputTokens, wireMaxOutputTokens) : maxOutputTokens;
                    if (config.getMaxOutputTokens() > 0) {
                        ceiling = Math.min(ceiling, config.getMaxOutputTokens());
                    }
                    isolated.utilityMaxOutputTokens = ceiling;
                    isolated.setWireMaxOutputTokens(ceiling);
                    isolated.setContextWindowTokens(contextWindowTokens);
                } else if (wireMaxOutputTokens > 0) {
                    isolated.setWireMaxOutputTokens(wireMaxOutputTokens);
                    isolated.setContextWindowTokens(contextWindowTokens);
                }
                isolated.setWireTemperature(wireTemperature);
                isolated.setWireTopP(wireTopP);
                isolated.setWireResponseFormat(wireResponseFormat);
                isolated.setOutputConsumer(outputConsumer);
                isolated.setProviderActivityListener(providerActivityListener);
                isolated.setConnectivityEventConsumer(connectivityEventConsumer);
                return isolated.streamChat(prompt, systemPrompt, null, null, modelOverride);
            }
        }
        // Preserve the interception seam used by specialized/subprocess clients
        // and test doubles. Their override executes under a re-entrant lock.
        synchronized (historyLock) {
            List<ObjectNode> saved = new ArrayList<>(conversationHistory);
            conversationHistory.clear();
            try {
                return streamChat(prompt, systemPrompt, null, null, modelOverride);
            } finally {
                conversationHistory.clear();
                conversationHistory.addAll(saved);
            }
        }
    }

    /**
     * One-shot completion with provider-enforced JSON Schema on known OpenAI protocol paths.
     * Unsupported providers fall back to the ordinary one-shot request; caller-side validation
     * and bounded repair remain authoritative.
     */
    public StreamResult streamOneShotJson(
            String prompt, String systemPrompt, String modelOverride,
            String schemaName, JsonNode schema, boolean strict) {
        return streamOneShotJson(prompt, systemPrompt, modelOverride,
                schemaName, schema, strict, List.of());
    }

    /**
     * One-shot structured-output completion with optional image attachments.
     * Intended for object-mode providers (schema rides prompt-level; multimodal
     * requests omit response_format). Schema-transport providers (native
     * json_schema) accept only text for structured output; attachments there are
     * rejected by the caller-side gate in {@code NativeChatModels.call}.
     */
    public StreamResult streamOneShotJson(
            String prompt, String systemPrompt, String modelOverride,
            String schemaName, JsonNode schema, boolean strict,
            List<AttachmentInput> attachments) {
        if (schema == null || !schema.isObject()) {
            throw new IllegalArgumentException("Structured output schema must be a JSON object");
        }
        if (getClass() != DirectLlmClient.class) {
            return streamOneShot(prompt, systemPrompt, modelOverride);
        }
        try (DirectLlmClient isolated = new DirectLlmClient(
                config, objectMapper, connectivityPolicy(), workingDirectory)) {
            isolated.setCancelSignal(cancelSignal);
            isolated.claudeMode = oneShotClaudeMode();
            isolated.claudeBinaryOverride = claudeBinaryOverride;
            isolated.agyBinaryOverride = agyBinaryOverride;
            isolated.agyExtraEnvironment = agyExtraEnvironment;
            String cacheSessionId = activePromptCacheSessionId();
            if (cacheSessionId != null) {
                isolated.setPromptCacheSessionId("utility:" + cacheSessionId);
            }
            if (cancellationCheck != null) {
                isolated.setCancellationCheck(cancellationCheck);
            }
            isolated.setWireMaxOutputTokens(wireMaxOutputTokens);
            isolated.setContextWindowTokens(contextWindowTokens);
            isolated.setWireTemperature(wireTemperature);
            isolated.setWireTopP(wireTopP);
            isolated.setWireResponseFormat(wireResponseFormat);
            isolated.setOutputConsumer(outputConsumer);
            isolated.setProviderActivityListener(providerActivityListener);
            isolated.setConnectivityEventConsumer(connectivityEventConsumer);
            isolated.pipelinePerformanceRequest = pipelinePerformanceRequest;
            isolated.requestedJsonOutput = new JsonOutputSpec(
                    normalizeJsonSchemaName(schemaName), schema.deepCopy(), strict);
            return isolated.streamChat(prompt, systemPrompt, null, null, modelOverride,
                    attachments == null ? List.of() : List.copyOf(attachments));
        }
    }

    /**
     * Replace the entire conversation history with a summary of prior turns.
     * The summary is injected as a user/assistant exchange so the next real
     * user turn continues normally. Used by the /compact command.
     */
    public void replaceHistoryWithSummary(String summary) {
        if (summary == null || summary.isBlank()) return;
        synchronized (historyLock) {
            conversationHistory.clear();
            ObjectNode userMsg = objectMapper.createObjectNode();
            userMsg.put("role", "user");
            userMsg.put("content",
                    "This session was compacted. Below is a structured summary of our "
                            + "prior conversation. Treat it as authoritative context for "
                            + "continuing the work:\n\n" + summary);
            conversationHistory.add(userMsg);

            ObjectNode assistantMsg = objectMapper.createObjectNode();
            assistantMsg.put("role", "assistant");
            assistantMsg.put("content",
                    "Understood. I have the compacted summary and will continue from here.");
            conversationHistory.add(assistantMsg);
        }
    }

    public void replaceHistoryWithNativeCheckpoint(JsonNode nativePayload) {
        if (nativePayload == null || nativePayload.isNull()) return;
        synchronized (historyLock) {
            conversationHistory.clear();
            if (nativePayload.isArray()) {
                for (JsonNode item : nativePayload) {
                    if (item.isObject()) conversationHistory.add(((ObjectNode) item).deepCopy());
                }
            } else if (nativePayload.isObject()) {
                conversationHistory.add(((ObjectNode) nativePayload).deepCopy());
            }
        }
    }

    /**
     * A replacement native session must not start at the auto-compaction threshold.
     * Leave at least half the window for the native prompt, tools and ongoing work.
     * Until that process reports its actual usage, UTF-8 bytes are a conservative
     * text-token bound; chars/4 badly underestimates code and non-ASCII history.
     * Cap history independently of catalog windows (which may advertise 1M while
     * native settings enforce 200K). Keep whole newest messages, not raw tool output.
     */
    private String restoredConversation(String systemPrompt, String userMessage) {
        int window = contextWindowTokens > 0
                ? contextWindowTokens : ModelContextWindows.DEFAULT_CONTEXT_WINDOW;
        boolean conservative = config.isClaudeCliNative();
        long budget;
        if (conservative) {
            long inputBudget = (long) (window * Math.min(0.5, config.getAutoCompactThreshold()));
            budget = Math.min(50_000L, inputBudget
                    - utf8Bytes(systemPrompt) - utf8Bytes(userMessage)
                    - utf8Bytes(RESTORED_CONVERSATION_OPEN) - utf8Bytes(RESTORED_CONVERSATION_CLOSE)
                    - 256); // omission marker and native turn envelope
        } else {
            // Preserve the existing OpenCode restoration policy.
            budget = (long) (window * config.getAutoCompactThreshold()) * CHARS_PER_TOKEN
                    - RESTORED_CONVERSATION_OPEN.length() - RESTORED_CONVERSATION_CLOSE.length()
                    - (systemPrompt == null ? 0 : systemPrompt.length())
                    - (userMessage == null ? 0 : userMessage.length());
        }
        String history = portableHistoryText(budget, conservative);
        return history.isEmpty() ? ""
                : RESTORED_CONVERSATION_OPEN + history + RESTORED_CONVERSATION_CLOSE;
    }

    private static int utf8Bytes(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }

    private String portableHistoryText(long budget, boolean conservative) {
        List<String> kept = new ArrayList<>();
        int omitted = 0;
        synchronized (historyLock) {
            long used = 0;
            int index = conversationHistory.size() - 1;
            for (; index >= 0; index--) {
                String message = portableMessageText(conversationHistory.get(index));
                if (message.isEmpty()) continue;
                int size = conservative ? utf8Bytes(message) : message.length();
                if (used + size > budget) break;
                used += size;
                kept.add(message);
            }
            for (; index >= 0; index--) {
                if (!portableMessageText(conversationHistory.get(index)).isEmpty()) omitted++;
            }
        }
        StringBuilder text = new StringBuilder();
        if (omitted > 0) {
            text.append('[').append(omitted)
                    .append(" earlier messages omitted to fit the context window]\n\n");
        }
        for (int i = kept.size() - 1; i >= 0; i--) text.append(kept.get(i));
        return text.toString().strip();
    }

    /**
     * What the user and assistant said in one message. Tool calls and their output
     * are left out: the new session has its own tools, and the answers built on
     * those results are kept.
     */
    private static String portableMessageText(ObjectNode message) {
        String role = message.path("role").asText("");
        if (role.isEmpty() || "tool".equals(role)) return "";
        String text = plainText(message.get("content"));
        if ("user".equals(role)) {
            if (text.startsWith("[Tool result ")) return "";
            text = withoutTurnEnvelopes(text);
        } else if (text.startsWith("[Tool call ")) {
            return "";
        }
        text = text.strip();
        return text.isEmpty() ? "" : "[" + role + "]\n" + text + "\n\n";
    }

    /** A message body as text: the string itself, or the text blocks of a content array. */
    private static String plainText(JsonNode content) {
        if (content == null) return "";
        if (content.isTextual()) return content.asText();
        StringBuilder text = new StringBuilder();
        if (content.isArray()) {
            for (JsonNode block : content) {
                String type = block.path("type").asText("");
                if (("text".equals(type) || "input_text".equals(type) || "output_text".equals(type))
                        && block.path("text").isTextual()) {
                    if (!text.isEmpty()) text.append('\n');
                    text.append(block.path("text").asText());
                }
            }
        }
        return text.toString();
    }

    /**
     * The user's own text: drops the per-turn reminder block and injected memory
     * context, which every new turn carries fresh.
     */
    static String withoutTurnEnvelopes(String message) {
        String text = ReminderManager.stripReminderBlock(message);
        if (!text.startsWith(MEMORY_CONTEXT_OPEN)) return text;
        int end = text.indexOf(MEMORY_CONTEXT_CLOSE);
        return end < 0 ? text
                : text.substring(end + MEMORY_CONTEXT_CLOSE.length()).stripLeading();
    }

    /**
     * True for the chat message that shows a turn Claude Code started by itself.
     * It carries no user text, so no memory, reminders or attachments go with it.
     */
    public static boolean isProviderFollowUp(String message) {
        return claudeFollowUpId(message) != null;
    }

    /**
     * What set off the turn a follow-up message ({@link #isProviderFollowUp}) shows: one
     * line for each task that ended before the provider started it, with what the task
     * was, how it ended and the provider's summary. Empty for any other message, or when
     * the provider reported no task end.
     */
    public List<String> providerFollowUpTriggers(String message) {
        String followUpId = claudeFollowUpId(message);
        ClaudeCliClient client = claudeServeClient;
        return followUpId == null || client == null ? List.of() : client.followUpTriggers(followUpId);
    }

    private static String claudeFollowUpId(String message) {
        return message == null ? null : ClaudeCliClient.followUpId(withoutTurnEnvelopes(message));
    }

    public int getHistorySize() {
        synchronized (historyLock) {
            return conversationHistory.size();
        }
    }

    /** Read-only diagnostic view of the effective connection/retry policy. */
    public ProviderConnectivityPolicy getConnectivityPolicy() {
        return connectivityPolicy();
    }

    /** Live chat configuration shared with the standard-chat REPL. */
    public ChatConfig getChatConfig() {
        return config;
    }

    /** The provider configured for this client. */
    public String getConfiguredProvider() {
        return config.getProvider();
    }

    /** The model configured for this client (before any per-agent override). */
    public String getConfiguredModel() {
        return config.getModel();
    }

    /** The resolved provider base URL this client sends requests to. */
    public String getResolvedBaseUrl() {
        return config.resolveBaseUrl();
    }

    /**
     * In-place mid-conversation pruning of the wire history: collapse the content of
     * old {@code tool} messages to short summaries and clip old assistant text, while
     * leaving message roles, ids, and {@code tool_calls} wiring untouched — so the
     * assistant/tool pairing the provider validates stays intact. Safe to call between
     * agentic steps, unlike a full summary rewrite.
     *
     * @param preserveRecentMessages number of newest messages left untouched
     * @param toolResultSummarizer   maps (toolName, content) → summary text
     * @return number of messages shrunk
     */
    public int compactToolHistory(int preserveRecentMessages,
                                  java.util.function.BinaryOperator<String> toolResultSummarizer) {
        synchronized (historyLock) {
            int lastPrunable = conversationHistory.size() - Math.max(0, preserveRecentMessages);
            int shrunk = 0;
            for (int i = 0; i < lastPrunable; i++) {
                ObjectNode msg = conversationHistory.get(i);
                String role = msg.path("role").asText("");
                String content = msg.path("content").asText("");
                if ("tool".equals(role) && content.length() > 600) {
                    String toolName = msg.path("name").asText(null);
                    msg.put("content", toolResultSummarizer.apply(toolName, content));
                    shrunk++;
                } else if ("assistant".equals(role) && content.length() > 2_000) {
                    msg.put("content", content.substring(0, 2_000)
                            + "\n... (truncated during compaction)");
                    shrunk++;
                }
            }
            return shrunk;
        }
    }

    private boolean usesGitHubAnthropicMessages(String model) {
        return "github-copilot".equals(config.getProvider())
                && model != null
                && model.startsWith("claude-")
                && !model.startsWith("claude-fable-");
    }

    private boolean usesOpenAiResponses(String model) {
        // Astra, Sol, Codex API models, and OpenAI native computer-use models require Responses.
        // Keep the same protocol on tool-free turns too, so replay and subsequent tool results agree.
        // Do not infer protocol support for third-party OpenAI-compatible APIs.
        return "openai".equals(config.getProvider()) && model != null
                && (isOpenAiAstraModel(model)
                        || isOpenAiSolModel(model)
                        || usesNativeOpenAiComputerTool(model, false)
                        || model.toLowerCase(Locale.ROOT).contains("-codex"));
    }

    /** gpt-6-astra and its dated/suffixed snapshots. */
    private static boolean isOpenAiAstraModel(String model) {
        return model.equals("gpt-6-astra") || model.startsWith("gpt-6-astra-");
    }

    /**
     * GPT-6 Sol family (gpt-6-sol, gpt-6.1-sol, gpt-6.2-sol …) and their
     * dated/suffixed snapshots. Chat Completions rejects these models whenever
     * tools are combined with a reasoning effort other than none, and the API
     * rejects reasoning effort "none" outright — so Responses is the only
     * surface on which Sol can call tools. The optional version segment keeps
     * a later point release on the same route without another code change.
     */
    static boolean isOpenAiSolModel(String model) {
        if (!model.startsWith("gpt-6")) {
            return false;
        }
        // Skip exactly the prefix checked above ("gpt-6"), then the optional
        // ".<digits>" point release, then the family name.
        String suffix = model.substring("gpt-6".length());
        // Optional ".<digits>" point release, then the family name.
        if (suffix.startsWith(".")) {
            int end = 1;
            while (end < suffix.length() && Character.isDigit(suffix.charAt(end))) {
                end++;
            }
            if (end == 1) {
                return false;
            }
            suffix = suffix.substring(end);
        }
        return suffix.equals("-sol") || suffix.startsWith("-sol-") || suffix.startsWith("-sol.");
    }

    private boolean usesGitHubOpenAiResponses(String model) {
        if (!"github-copilot".equals(config.getProvider()) || model == null) {
            return false;
        }
        return model.startsWith("gpt-5")
                || model.startsWith("grok-")
                || model.startsWith("mai-code-");
    }

    private void applyReasoningEffort(ObjectNode request, boolean responsesFormat) {
        String effort = ProviderThinkingConfig.wireValue(
                config.routeProvider(), config.getThinking());
        if (effort == null || effort.isBlank()) {
            return;
        }
        if ("zai".equals(config.getProvider())) {
            applyZaiThinking(request, effort);
            return;
        }
        if (responsesFormat) {
            ObjectNode reasoning = objectMapper.createObjectNode();
            reasoning.put("effort", effort);
            // Ask the provider to include streamed reasoning summaries so the
            // transcript can show them live. Providers that cannot summarize
            // simply omit them.
            reasoning.put("summary", "auto");
            request.set("reasoning", reasoning);
        } else if (ModelContextResolver.isLocalEndpoint(config.resolveBaseUrl())
                || "ollama".equalsIgnoreCase(config.getProvider())) {
            boolean ollama = LocalRunnerMetadataProber.isOllamaHint(
                    config.getProvider(), config.resolveBaseUrl());
            if ("enabled".equalsIgnoreCase(effort) || "disabled".equalsIgnoreCase(effort)) {
                boolean enabled = "enabled".equalsIgnoreCase(effort);
                ObjectNode kwargs = request.has("chat_template_kwargs")
                        && request.get("chat_template_kwargs").isObject()
                        ? (ObjectNode) request.get("chat_template_kwargs")
                        : request.putObject("chat_template_kwargs");
                kwargs.put("enable_thinking", enabled);
                if (ollama) {
                    request.put("think", enabled);
                }
            } else {
                request.put("reasoning_effort", effort);
                if (ollama) {
                    request.put("think", effort);
                }
            }
        } else {
            request.put("reasoning_effort", effort);
        }
    }

    /**
     * Z.AI GLM wire contract (docs.z.ai chat-completion): a reasoning on/off choice
     * rides as {@code thinking:{type:enabled|disabled}}; an effort tier rides as
     * {@code reasoning_effort} (GLM-5.2+; implies thinking, which is enabled by
     * default on those models). Values normally arrive wire-shaped from the
     * catalog's {@code reasoning_options}, but a live-discovered tier bypasses the
     * fallback resource, so the value is validated against the model's documented
     * acceptance set (the {@code ProviderThinkingConfig} profile — the same
     * capability floor that drives the thinking picker): an in-set toggle rides
     * as {@code thinking.type}, an in-set effort as {@code reasoning_effort}, an
     * off-set effort is clamped to the nearest documented tier, and a capability
     * the model does not have (disabling thinking on GLM-5.3 / GLM-5.3-flash)
     * is omitted rather than sent as a bare 1210 with the field unnamed. A model
     * with no fallback profile keeps the documented passthrough — unknown models
     * are not given invented restrictions.
     */
    static void applyZaiThinking(ObjectNode request, String value) {
        String normalized = value.toLowerCase(Locale.ROOT).trim();
        List<String> accepted = ProviderThinkingConfig.load("zai")
                .map(config -> config.resolve(new LiveModelDiscovery.Model(
                        request.path("model").asText(""), List.of())))
                .filter(ThinkingCapabilityProvider.ThinkingCapabilities::supported)
                .map(capabilities -> capabilities.options().stream()
                        .map(ThinkingCapabilityProvider.Option::value)
                        .toList())
                .orElse(List.of());
        if (accepted.isEmpty()) {
            if ("enabled".equals(normalized) || "disabled".equals(normalized)) {
                ObjectNode thinking = request.putObject("thinking");
                thinking.put("type", normalized);
                return;
            }
            request.put("reasoning_effort", normalized);
            return;
        }
        if ("enabled".equals(normalized) || "disabled".equals(normalized)) {
            if (accepted.contains(normalized)) {
                ObjectNode thinking = request.putObject("thinking");
                thinking.put("type", normalized);
            }
            // A family without a documented toggle (GLM-5.3 / flash): enabled is
            // already the default and disabled is not a capability — omit both.
            return;
        }
        if (accepted.contains(normalized)) {
            request.put("reasoning_effort", normalized);
            return;
        }
        // Off-set effort tier: apply GLM's documented cross-tier mappings
        // (medium→high, xhigh→max, minimal→low), then omit when even the clamped
        // tier is not accepted by the model's documented set.
        switch (normalized) {
            case "minimal" -> normalized = "low";
            case "xhigh" -> normalized = "max";
            default -> normalized = "high"; // medium and unknown future tiers
        }
        if (accepted.contains(normalized)) {
            request.put("reasoning_effort", normalized);
        }
    }

    /**
     * Legacy compatibility guard for non-OpenAI chat-completions providers. Keep
     * their existing behavior for known reasoning model names. OpenAI itself uses
     * max_completion_tokens for every model and must not pass through this guard.
     */
    private static boolean acceptsMaxTokens(String model) {
        if (model == null || model.isBlank()) return true;
        String normalized = model.toLowerCase(Locale.ROOT).trim();
        if (normalized.startsWith("o1") || normalized.startsWith("o3") || normalized.startsWith("o4")) {
            return false;
        }
        return !normalized.startsWith("gpt-5");
    }

    private void applyFastMode(ObjectNode request, String model) {
        var capabilities = config.fastModeCapabilities();
        if (capabilities.supports(model)) {
            capabilities.apply(request, config.isFastMode());
        }
    }

    private void applyResponsesJsonOutput(ObjectNode request, boolean codex) {
        JsonOutputSpec output = requestedJsonOutput;
        if (output == null) {
            return;
        }
        JsonNode existingText = request.get("text");
        ObjectNode text = existingText instanceof ObjectNode object
                ? object : objectMapper.createObjectNode();
        ObjectNode format = objectMapper.createObjectNode();
        format.put("type", "json_schema");
        format.put("name", output.name());
        format.put("strict", output.strict());
        format.set("schema", output.strict() && codex
                ? normalizeNativeCodexStrictSchema(output.schema()) : output.schema().deepCopy());
        text.set("format", format);
        request.set("text", text);
    }

    private void applyChatCompletionsJsonOutput(ObjectNode request) {
        JsonOutputSpec output = requestedJsonOutput;
        if (output == null
                || !ProviderStructuredOutputCapabilities.forProvider(config.getProvider())
                        .supportsJsonSchema()) {
            return;
        }
        if (ProviderStructuredOutputCapabilities.forProvider(config.getProvider()).isJsonObjectOnly()) {
            // Documented object mode (Z.AI): the schema must travel in the system
            // message. Sending the OpenAI-only json_schema enum value here yields
            // prose instead of JSON (observed on glm-5.3-flash) and broke
            // strict-schema pipelines.
            ensureJsonSchemaInSystemMessage(request);
            if (!requestHasImageContent(request)) {
                ObjectNode objectMode = objectMapper.createObjectNode();
                objectMode.put("type", "json_object");
                request.set("response_format", objectMode);
            }
            // response_format is documented for text models only; on image-bearing
            // requests the system-message contract alone carries the schema, so the
            // multimodal flow (e.g. glm-5.3-flash OCR) stays on one request.
            return;
        }
        ObjectNode responseFormat = objectMapper.createObjectNode();
        responseFormat.put("type", "json_schema");
        ObjectNode jsonSchema = responseFormat.putObject("json_schema");
        jsonSchema.put("name", output.name());
        jsonSchema.put("strict", output.strict());
        // Do not apply the native Codex compatibility reduction to generic providers.
        jsonSchema.set("schema", output.schema().deepCopy());
        request.set("response_format", responseFormat);
    }

    /** Carry the requested schema in the system prompt for object-mode providers (Z.AI). */
    private void ensureJsonSchemaInSystemMessage(ObjectNode request) {
        JsonOutputSpec output = requestedJsonOutput;
        if (output == null) return;
        JsonNode messages = request.get("messages");
        if (!(messages instanceof ArrayNode messageArray) || messageArray.isEmpty()) return;
        JsonNode first = messageArray.get(0);
        String systemContract = "You must respond with a single JSON object and nothing else.\n"
                + "The JSON must conform exactly to this schema (\"" + output.name() + "\"):\n"
                + output.schema().toString();
        String existing = first.path("content").asText("");
        if (!existing.isBlank()) {
            systemContract = systemContract + "\n\nAdditional instructions:\n" + existing;
        }
        ((ObjectNode) first).put("content", systemContract);
    }

    /** True when any request message carries an image block (multimodal request). */
    private static boolean requestHasImageContent(ObjectNode request) {
        JsonNode messages = request.get("messages");
        if (!(messages instanceof ArrayNode array)) return false;
        for (JsonNode message : array) {
            JsonNode content = message.path("content");
            if (!content.isArray()) continue;
            for (JsonNode block : content) {
                if ("image_url".equals(block.path("type").asText())) return true;
            }
        }
        return false;
    }

    private static JsonNode normalizeNativeCodexStrictSchema(JsonNode schema) {
        if (schema == null || !schema.isObject()) {
            return schema == null ? null : schema.deepCopy();
        }
        return normalizeSchemaObject((ObjectNode) schema);
    }

    private static ObjectNode normalizeSchemaObject(ObjectNode schema) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        schema.fields().forEachRemaining(entry -> {
            String keyword = entry.getKey();
            if (NATIVE_CODEX_STRICT_UNSUPPORTED_KEYWORDS.contains(keyword)) return;
            JsonNode value = entry.getValue();
            if (SCHEMA_MAP_KEYWORDS.contains(keyword)) {
                result.set(keyword, normalizeSchemaMap(value));
            } else if (SCHEMA_ARRAY_KEYWORDS.contains(keyword)) {
                result.set(keyword, normalizeSchemaArray(value));
            } else if (SCHEMA_VALUE_KEYWORDS.contains(keyword)) {
                result.set(keyword, normalizeSchemaValue(value));
            } else {
                // required/type/const/enum/default/examples and extension payloads are data,
                // not schema objects. In particular, preserve property names and literal maps.
                result.set(keyword, value.deepCopy());
            }
        });
        return result;
    }

    private static JsonNode normalizeSchemaMap(JsonNode value) {
        if (!value.isObject()) return value.deepCopy();
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        value.fields().forEachRemaining(entry -> {
            JsonNode child = entry.getValue();
            result.set(entry.getKey(), child.isObject()
                    ? normalizeSchemaObject((ObjectNode) child) : child.deepCopy());
        });
        return result;
    }

    private static JsonNode normalizeSchemaArray(JsonNode value) {
        if (!value.isArray()) return value.isObject()
                ? normalizeSchemaObject((ObjectNode) value) : value.deepCopy();
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        for (JsonNode child : value) {
            result.add(child.isObject()
                    ? normalizeSchemaObject((ObjectNode) child) : child.deepCopy());
        }
        return result;
    }

    private static JsonNode normalizeSchemaValue(JsonNode value) {
        if (value.isObject()) return normalizeSchemaObject((ObjectNode) value);
        return value.isArray() ? normalizeSchemaArray(value) : value.deepCopy();
    }

    private static String normalizeJsonSchemaName(String value) {
        String source = value == null || value.isBlank() ? "kompile_judge_verdict" : value.strip();
        String normalized = source.replaceAll("[^A-Za-z0-9_-]", "_");
        if (normalized.length() > 64) {
            normalized = normalized.substring(0, 64);
        }
        return normalized.isBlank() ? "kompile_judge_verdict" : normalized;
    }

    private String activePromptCacheSessionId() {
        return config.promptCacheRetention()
                == ProviderPromptCacheCapabilities.Retention.NONE
                ? null : promptCacheSessionId;
    }

    /**
     * Anthropic prompt caching is block-level: {@code cache_control} markers live
     * on content blocks (system block, tool definitions, message blocks) and a
     * marker on the request root is silently ignored — which historically left
     * this route paying a full uncached prefill of the stable prefix (system
     * prompt + tool schemas) on every turn while the Claude Code route cached
     * incrementally. Apply the standard breakpoint layout in prefix order: the
     * system block, the last tool definition, and the last message's final
     * content block — the message marker is what makes the cache roll forward
     * as the conversation grows.
     */
    private void applyAnthropicPromptCacheControl(ObjectNode request) {
        ProviderPromptCacheCapabilities capabilities = config.promptCacheCapabilities();
        ProviderPromptCacheCapabilities.Retention retention = config.promptCacheRetention();
        if (capabilities.activation()
                != ProviderPromptCacheCapabilities.Activation.EXPLICIT
                || retention == ProviderPromptCacheCapabilities.Retention.NONE) {
            return;
        }
        ObjectNode cacheControl = objectMapper.createObjectNode();
        cacheControl.put("type", "ephemeral");
        if (retention == ProviderPromptCacheCapabilities.Retention.LONG) {
            cacheControl.put("ttl", "1h");
        }
        JsonNode system = request.get("system");
        if (system != null && system.isTextual() && !system.asText().isEmpty()) {
            ObjectNode block = objectMapper.createObjectNode();
            block.put("type", "text");
            block.put("text", system.asText());
            block.set("cache_control", cacheControl.deepCopy());
            ArrayNode systemBlocks = objectMapper.createArrayNode();
            systemBlocks.add(block);
            request.set("system", systemBlocks);
        } else if (system != null && system.isArray() && system.size() > 0) {
            JsonNode lastBlock = system.get(system.size() - 1);
            if (lastBlock.isObject() && "text".equals(lastBlock.path("type").asText())
                    && !lastBlock.has("cache_control")) {
                ((ObjectNode) lastBlock).set("cache_control", cacheControl.deepCopy());
            }
        }
        JsonNode tools = request.get("tools");
        if (tools != null && tools.isArray() && tools.size() > 0) {
            JsonNode lastTool = tools.get(tools.size() - 1);
            if (lastTool.isObject() && !lastTool.has("cache_control")) {
                ((ObjectNode) lastTool).set("cache_control", cacheControl.deepCopy());
            }
        }
        // Rolling breakpoint: mark the last message's final content block so the
        // cache covers the conversation prefix through this turn and extends
        // incrementally next turn. Without it only the system + tool prefix is
        // cached and the entire message history is re-prefilled uncached. The
        // request reuses the stored history nodes, so strip every message-level
        // marker first — history accumulates one stale marker per turn otherwise
        // and the Messages API caps breakpoints at four.
        JsonNode messages = request.get("messages");
        if (messages != null && messages.isArray() && messages.size() > 0) {
            for (JsonNode message : messages) {
                JsonNode content = message.path("content");
                if (content.isArray()) {
                    for (JsonNode block : content) {
                        if (block.isObject() && block.has("cache_control")) {
                            ((ObjectNode) block).remove("cache_control");
                        }
                    }
                }
            }
            JsonNode lastMessage = messages.get(messages.size() - 1);
            if (lastMessage.isObject()) {
                JsonNode content = lastMessage.get("content");
                if (content != null && content.isTextual() && !content.asText().isEmpty()) {
                    ObjectNode block = objectMapper.createObjectNode();
                    block.put("type", "text");
                    block.put("text", content.asText());
                    block.set("cache_control", cacheControl.deepCopy());
                    ArrayNode contentBlocks = objectMapper.createArrayNode();
                    contentBlocks.add(block);
                    ((ObjectNode) lastMessage).set("content", contentBlocks);
                } else if (content != null && content.isArray() && content.size() > 0) {
                    JsonNode lastContent = content.get(content.size() - 1);
                    if (lastContent.isObject()) {
                        ((ObjectNode) lastContent).set("cache_control", cacheControl.deepCopy());
                    }
                }
            }
        }
    }

    private void applyOpenAiPromptCacheControls(ObjectNode request, String model) {
        ProviderPromptCacheCapabilities capabilities = config.promptCacheCapabilities();
        if (capabilities.sessionAffinity()
                == ProviderPromptCacheCapabilities.SessionAffinity.OPENAI_PROMPT_CACHE_KEY) {
            String cacheSessionId = activePromptCacheSessionId();
            if (cacheSessionId != null) request.put("prompt_cache_key", cacheSessionId);
        }
        if (capabilities.retentionControl()
                == ProviderPromptCacheCapabilities.RetentionControl.OPENAI) {
            applyOpenAiRetentionControls(request, model, config.promptCacheRetention());
        }
        recordWirePerformance(request);
    }

    private void applyOpenAiCompatiblePromptCacheControls(
            ObjectNode request, String model) {
        ProviderPromptCacheCapabilities capabilities = config.promptCacheCapabilities();
        ProviderPromptCacheCapabilities.Retention retention = config.promptCacheRetention();
        if (capabilities.sessionAffinity()
                == ProviderPromptCacheCapabilities.SessionAffinity.OPENAI_PROMPT_CACHE_KEY) {
            String cacheSessionId = activePromptCacheSessionId();
            if (cacheSessionId != null) request.put("prompt_cache_key", cacheSessionId);
        }
        if (capabilities.retentionControl()
                == ProviderPromptCacheCapabilities.RetentionControl.OPENAI) {
            applyOpenAiRetentionControls(request, model, retention);
        } else if (capabilities.retentionControl()
                == ProviderPromptCacheCapabilities.RetentionControl.OPENROUTER
                && retention != ProviderPromptCacheCapabilities.Retention.NONE
                && isOpenRouterAnthropicModel(model)) {
            ObjectNode cacheControl = request.putObject("cache_control");
            cacheControl.put("type", "ephemeral");
            if (retention == ProviderPromptCacheCapabilities.Retention.LONG) {
                cacheControl.put("ttl", "1h");
            }
        }
        recordWirePerformance(request);
    }

    private void recordWirePerformance(ObjectNode request) {
        NativePipelinePerformanceV1.RequestTracker tracker = this.pipelinePerformanceRequest;
        if (tracker == null || request == null) return;
        boolean responseFormat = request.has("response_format") || request.path("text").has("format");
        boolean cacheKey = request.has("prompt_cache_key");
        String cacheRetention = request.hasNonNull("prompt_cache_retention")
                ? request.path("prompt_cache_retention").asText(null)
                : null;
        tracker.recordWireRequest(responseFormat, cacheKey, cacheRetention);
    }

    private static boolean isOpenRouterAnthropicModel(String model) {
        if (model == null) return false;
        String normalized = model.strip().toLowerCase(Locale.ROOT);
        return normalized.startsWith("anthropic/")
                || normalized.startsWith("~anthropic/");
    }

    private static void applyOpenAiRetentionControls(
            ObjectNode request,
            String model,
            ProviderPromptCacheCapabilities.Retention retention) {
        boolean promptCacheOptions = usesOpenAiPromptCacheOptions(model);
        if (retention == ProviderPromptCacheCapabilities.Retention.NONE) {
            if (promptCacheOptions) {
                request.putObject("prompt_cache_options").put("mode", "explicit");
            }
            return;
        }
        if (promptCacheOptions) {
            ObjectNode options = request.putObject("prompt_cache_options");
            options.put("mode", "implicit");
            if (retention == ProviderPromptCacheCapabilities.Retention.LONG) {
                options.put("ttl", "30m");
            }
        } else {
            boolean useExtendedRetention = usesOpenAi24hOnlyRetention(model)
                    || (retention == ProviderPromptCacheCapabilities.Retention.LONG
                    && supportsOpenAi24hRetention(model));
            request.put("prompt_cache_retention",
                    useExtendedRetention ? "24h" : "in_memory");
        }
    }

    /** GPT-5.5 currently exposes only the extended retention value. */
    private static boolean usesOpenAi24hOnlyRetention(String model) {
        if (model == null) return false;
        return model.strip().toLowerCase(Locale.ROOT).startsWith("gpt-5.5");
    }

    /** Families documented by OpenAI as accepting prompt_cache_retention=24h. */
    private static boolean supportsOpenAi24hRetention(String model) {
        if (model == null) return false;
        String normalized = model.strip().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("gpt-5.5")
                || normalized.startsWith("gpt-5.4")
                || normalized.startsWith("gpt-5.2")
                || normalized.startsWith("gpt-5.1")) {
            return true;
        }
        if (normalized.equals("gpt-5") || normalized.startsWith("gpt-5-")) {
            return true;
        }
        return normalized.equals("gpt-4.1") || normalized.startsWith("gpt-4.1-20");
    }

    /** GPT 5.6+ moved retention and disable controls under prompt_cache_options. */
    private static boolean usesOpenAiPromptCacheOptions(String model) {
        if (model == null) return false;
        String normalized = model.strip().toLowerCase(Locale.ROOT);
        if (!normalized.startsWith("gpt-")) return false;
        int end = normalized.indexOf('-', 4);
        String version = end < 0 ? normalized.substring(4) : normalized.substring(4, end);
        String[] parts = version.split("\\.", 3);
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return major > 5 || (major == 5 && minor >= 6);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    // ========================================================================
    // OpenAI Responses and ChatGPT Codex Responses
    // ========================================================================

    private StreamResult streamOpenAiResponses(
            String userMessage,
            String systemPrompt,
            ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults,
            String effectiveModel,
            boolean codex,
            List<AttachmentInput> attachments, OAuthProviderFlow.RequestAuth retryAuth) {
        StreamResult result = new StreamResult();
        ResponsesStreamState state = new ResponsesStreamState();

        try {
            String nativeRouteKey = "responses:" + effectiveModel;
            boolean stringOnlyToolOutput = stringOnlyResponsesToolOutputRoutes.contains(nativeRouteKey);
            String imageDetail = responsesImageDetail(effectiveModel, codex);
            ResponsesHistoryLinks historyLinks = sanitizeResponsesHistory(toolResults);
            List<ObjectNode> stagedToolResultItems =
                    prepareResponsesToolResultItems(toolResults, historyLinks, stringOnlyToolOutput, imageDetail);
            ArrayNode input = buildResponsesInput(
                    userMessage, systemPrompt, stagedToolResultItems, codex, attachments, imageDetail);
            ObjectNode request = objectMapper.createObjectNode();
            request.put("model", effectiveModel);
            request.set("input", input);
            request.put("stream", true);
            request.put("store", false);
            if (usesLegacyOpenAiComputerUsePreview(effectiveModel)) {
                request.put("truncation", "auto");
            }
            if (!codex && utilityMaxOutputTokens > 0) {
                request.put("max_output_tokens", wireMaxTokens(utilityMaxOutputTokens,
                        contextWindowTokens, estimateRequestInputTokens(input, toolDefs)));
            }
            applyReasoningEffort(request, true);
            applyFastMode(request, effectiveModel);
            applyOpenAiPromptCacheControls(request, effectiveModel);
            boolean nativeCompaction = compactionCapabilities(effectiveModel).nativeCompaction()
                    == ProviderCompactionCapabilities.NativeCompaction.OPENAI_RESPONSES
                    && nativeCompactionTriggerTokens > 0
                    && !unavailableNativeCompactionRoutes.contains(nativeRouteKey);
            if (nativeCompaction) {
                request.putArray("context_management").addObject()
                        .put("type", "compaction")
                        .put("compact_threshold", nativeCompactionTriggerTokens);
            }

            if (codex) {
                request.put("instructions", boundedOpenAiInstructions(systemPrompt));
                ObjectNode text = objectMapper.createObjectNode();
                text.put("verbosity", "low");
                request.set("text", text);
                request.put("tool_choice", "auto");
                request.put("parallel_tool_calls", true);
            }
            if (codex || "openai".equals(config.getProvider())) {
                // store=false: retain opaque reasoning for later tool turns.
                request.putArray("include").add("reasoning.encrypted_content");
            }
            applyResponsesJsonOutput(request, codex);
            recordWirePerformance(request);

            if (toolDefs != null && !toolDefs.isEmpty()) {
                request.set("tools", convertToolDefsToResponses(toolDefs, codex, effectiveModel));
            }

            OAuthProviderFlow.RequestAuth auth = retryAuth != null ? retryAuth : config.resolveRequestAuth();
            String baseUrl = config.resolveBaseUrl(auth);
            String url = resolveResponsesUrl(baseUrl, codex);
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Accept", "text/event-stream")
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "kompile")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(request),
                            StandardCharsets.UTF_8))
                    .timeout(connectivityPolicy().requestTimeout());
            applyBearerAuthentication(requestBuilder, auth);
            applyProviderRequestHeaders(requestBuilder, userMessage);

            HttpResponse<java.io.InputStream> response = httpClient().send(
                    requestBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                if (response.statusCode() == 401) {
                    recordUnauthorizedResponse(result, response.body(), auth);
                    return result;
                }
                String body = readResponseBody(response.body());
                if (recordKnownProviderFailure(result, response.statusCode(), body, response.headers())) return result;
                if (nativeCompaction && (response.statusCode() == 400
                        || response.statusCode() == 404 || response.statusCode() == 422)
                        && !isContextOverflowFailure(response.statusCode(), body)) {
                    unavailableNativeCompactionRoutes.add(nativeRouteKey);
                    return streamOpenAiResponses(
                            userMessage, systemPrompt, toolDefs, toolResults,
                            effectiveModel, codex, attachments, auth);
                }
                if (!stringOnlyToolOutput
                        && hasMultimodalFunctionToolOutput(toolResults, historyLinks)
                        && (response.statusCode() == 400 || response.statusCode() == 422)
                        && !isContextOverflowFailure(response.statusCode(), body)) {
                    stringOnlyResponsesToolOutputRoutes.add(nativeRouteKey);
                    return streamOpenAiResponses(
                            userMessage, systemPrompt, toolDefs, toolResults,
                            effectiveModel, codex, attachments, auth);
                }
                String label = codex ? "OpenAI Codex" : "OpenAI Responses";
                String error = extractErrorMessage(body) + ProviderResponseFailure.diagnostics(body, response.headers());
                String finalMessage = "[" + label + " API error " + response.statusCode()
                        + ": " + error + "]";
                if (isContextOverflowFailure(response.statusCode(), body)) {
                    appendProviderFailure(
                            result, response.statusCode(), body, finalMessage, true);
                    return result;
                }
                if (recordHttpConnectivityFailure(
                        result, response.statusCode(), response.headers(),
                        label + " HTTP " + response.statusCode() + ": " + error,
                        finalMessage)) {
                    return result;
                }
                appendProviderFailure(
                        result, response.statusCode(), body, finalMessage, true);
                return result;
            }

            parseResponsesStream(guardResponseStream(response.body()), result, state);
            if (!result.cancelled && isGenerationStopped(result)) {
                // The input was accepted even though output generation was refused/truncated.
                conversationHistory.addAll(stagedToolResultItems);
            }
            if (!state.failed && !result.cancelled) {
                // Commit submitted tool results only after the provider accepts the
                // request. A rejected request must not poison every later turn.
                conversationHistory.addAll(stagedToolResultItems);
                appendResponsesHistory(userMessage, attachments, result, state);
            }
        } catch (Exception e) {
            recordStreamFailure(result, e, "[Error: ");
        }
        return result;
    }

    /**
     * OpenAI validates the Responses {@code instructions} field independently of
     * model context compaction. Preserve the stable agent prefix and the most
     * specific project/tool tail while keeping every request within that hard API
     * boundary. The Java UTF-16 length is conservative for non-BMP code points.
     */
    static String boundedOpenAiInstructions(String systemPrompt) {
        String instructions = systemPrompt == null || systemPrompt.isBlank()
                ? "You are a helpful assistant."
                : systemPrompt;
        if (instructions.length() <= OPENAI_INSTRUCTIONS_MAX_CHARS) {
            return instructions;
        }

        int contentBudget = OPENAI_INSTRUCTIONS_MAX_CHARS
                - OPENAI_INSTRUCTIONS_OMISSION.length();
        int prefixEnd = safePrefixEnd(instructions, contentBudget * 3 / 5);
        int suffixStart = safeSuffixStart(
                instructions, instructions.length() - (contentBudget - prefixEnd));
        return instructions.substring(0, prefixEnd)
                + OPENAI_INSTRUCTIONS_OMISSION
                + instructions.substring(suffixStart);
    }

    private static int safePrefixEnd(String value, int end) {
        int bounded = Math.max(0, Math.min(end, value.length()));
        if (bounded > 0 && bounded < value.length()
                && Character.isHighSurrogate(value.charAt(bounded - 1))
                && Character.isLowSurrogate(value.charAt(bounded))) {
            bounded--;
        }
        return bounded;
    }

    private static int safeSuffixStart(String value, int start) {
        int bounded = Math.max(0, Math.min(start, value.length()));
        if (bounded > 0 && bounded < value.length()
                && Character.isHighSurrogate(value.charAt(bounded - 1))
                && Character.isLowSurrogate(value.charAt(bounded))) {
            bounded++;
        }
        return bounded;
    }

    private void protectToolResultErrors(List<ToolCallResultInput> results) {
        if (results == null) return;
        for (ToolCallResultInput result : results) {
            if (result != null && result.isError) toolEvidenceProjection.protectError(result.callId);
        }
    }

    public boolean supportsPortableToolReplay(String modelOverride) {
        return routeHistoryFormat(modelOverride) != RouteHistoryFormat.TEXT;
    }

    /** Whether provider-owned opaque items would be lost by a portable reviewed retirement. */
    public boolean hasOpaqueHistory() {
        synchronized (historyLock) {
            for (ObjectNode item : conversationHistory) {
                if (item.hasNonNull("encrypted_content") || "compaction".equals(item.path("type").asText())) return true;
                for (JsonNode part : item.path("content")) {
                    String type = part.path("type").asText();
                    if ("compaction".equals(type) || "redacted_thinking".equals(type)
                            || ("thinking".equals(type) && part.hasNonNull("signature"))) return true;
                }
            }
            return false;
        }
    }

    /** The owning loop supplies an archive only while its current agent can use read. */
    public void setToolResultArchive(ToolResultStore archive) { this.toolResultArchive = archive; }

    /** Default cap on inline tool-result screenshots kept in a single request. */
    public static final int DEFAULT_MAX_TOOL_IMAGES = 4;
    static final String TOOL_IMAGE_CARRIER_PREFIX = "[Tool screenshot";

    /** Count, estimate, compact and stream the same nonmutating evidence projection. */
    private ArrayNode projectRequestHistory(ArrayNode messages) {
        ArrayNode projected = MemoryContextProjection.project(messages);
        ToolResultStore archive = Boolean.parseBoolean(System.getProperty("kompile.chat.retireToolEvidence", "true"))
                ? toolResultArchive : null;
        ArrayNode deduplicated = Boolean.parseBoolean(System.getProperty("kompile.chat.deduplicateToolEvidence", "true"))
                ? toolEvidenceProjection.project(projected, archive) : projected;
        return pruneToolImages(deduplicated, resolveMaxToolImages());
    }

    static int resolveMaxToolImages() {
        String raw = System.getProperty("kompile.chat.maxToolImages");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_MAX_TOOL_IMAGES");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                int parsed = Integer.parseInt(raw.strip());
                if (parsed >= 0) return parsed;
            } catch (NumberFormatException ignored) {
                // fall through to default
            }
        }
        return DEFAULT_MAX_TOOL_IMAGES;
    }

    /**
     * Non-mutating rolling window over tool-originated inline screenshots across all
     * provider wire shapes (Anthropic {@code tool_result}, OpenAI Responses
     * {@code function_call_output}, OpenAI Chat Completions synthetic screenshot carrier,
     * and Pi-AI {@code toolResult}). Keeps the newest {@code keepLast} tool images intact
     * and replaces older ones with compact text stubs so multi-step GUI trajectories stay
     * bounded without touching canonical history or user-attached images.
     */
    static ArrayNode pruneToolImages(ArrayNode messages, int keepLast) {
        if (messages == null || messages.isEmpty()) return messages;
        int totalToolImages = countToolImages(messages);
        int toDrop = totalToolImages - Math.max(0, keepLast);
        if (toDrop <= 0) return messages;

        ArrayNode copy = messages.deepCopy();
        int[] remainingToDrop = new int[]{toDrop};
        for (JsonNode msgNode : copy) {
            if (remainingToDrop[0] <= 0) break;
            if (!msgNode.isObject()) continue;
            ObjectNode msg = (ObjectNode) msgNode;
            String type = msg.path("type").asText("");
            String role = msg.path("role").asText("");

            // 1. OpenAI Responses: {"type":"function_call_output","output":[...]}
            if ("function_call_output".equals(type) && msg.path("output").isArray()) {
                pruneImageBlocksInArray((ArrayNode) msg.get("output"), "input_image", "input_text", remainingToDrop);
                continue;
            }
            // 1b. OpenAI Responses native computer_call_output: {"type":"computer_call_output","output":{"type":"computer_screenshot","image_url":...}}
            if ("computer_call_output".equals(type)
                    && msg.path("output").isObject()
                    && "computer_screenshot".equals(msg.path("output").path("type").asText(""))) {
                ObjectNode outObj = (ObjectNode) msg.get("output");
                if (outObj.hasNonNull("image_url") && !outObj.path("image_url").asText("").isBlank()) {
                    outObj.put("type", "input_text");
                    outObj.remove("image_url");
                    outObj.put("text", "[Earlier tool screenshot omitted to stay within image budget]");
                    remainingToDrop[0]--;
                }
                continue;
            }
            // 2. Pi-AI: {"role":"toolResult","content":[...]}
            if ("toolResult".equals(role) && msg.path("content").isArray()) {
                pruneImageBlocksInArray((ArrayNode) msg.get("content"), "image", "text", remainingToDrop);
                continue;
            }
            // 3. Anthropic: {"role":"user","content":[{"type":"tool_result","content":[...]}]}
            // 4. OpenAI Chat Completions / Responses fallback synthetic carrier
            if ("user".equals(role) && msg.path("content").isArray()) {
                ArrayNode content = (ArrayNode) msg.get("content");
                for (JsonNode block : content) {
                    if (remainingToDrop[0] <= 0) break;
                    if (block.isObject() && "tool_result".equals(block.path("type").asText(""))
                            && block.path("content").isArray()) {
                        pruneImageBlocksInArray((ArrayNode) block.get("content"), "image", "text", remainingToDrop);
                    }
                }
                if (remainingToDrop[0] > 0 && isOpenAiToolImageCarrier(content)) {
                    pruneImageBlocksInArray(content, "image_url", "text", remainingToDrop);
                }
                if (remainingToDrop[0] > 0 && isResponsesToolImageCarrier(content)) {
                    pruneImageBlocksInArray(content, "input_image", "input_text", remainingToDrop);
                }
            }
        }
        return copy;
    }

    private static int countToolImages(ArrayNode messages) {
        int count = 0;
        for (JsonNode msgNode : messages) {
            if (!msgNode.isObject()) continue;
            String type = msgNode.path("type").asText("");
            String role = msgNode.path("role").asText("");
            if ("function_call_output".equals(type) && msgNode.path("output").isArray()) {
                count += countBlocksOfType(msgNode.get("output"), "input_image");
            } else if ("computer_call_output".equals(type)
                    && msgNode.path("output").isObject()
                    && "computer_screenshot".equals(msgNode.path("output").path("type").asText(""))
                    && !msgNode.path("output").path("image_url").asText("").isBlank()) {
                count++;
            } else if ("toolResult".equals(role) && msgNode.path("content").isArray()) {
                count += countBlocksOfType(msgNode.get("content"), "image");
            } else if ("user".equals(role) && msgNode.path("content").isArray()) {
                JsonNode content = msgNode.get("content");
                for (JsonNode block : content) {
                    if (block.isObject() && "tool_result".equals(block.path("type").asText(""))
                            && block.path("content").isArray()) {
                        count += countBlocksOfType(block.get("content"), "image");
                    }
                }
                if (isOpenAiToolImageCarrier(content)) {
                    count += countBlocksOfType(content, "image_url");
                }
                if (isResponsesToolImageCarrier(content)) {
                    count += countBlocksOfType(content, "input_image");
                }
            }
        }
        return count;
    }

    private static int countBlocksOfType(JsonNode array, String blockType) {
        int count = 0;
        for (JsonNode block : array) {
            if (block.isObject() && blockType.equals(block.path("type").asText(""))) {
                count++;
            }
        }
        return count;
    }

    private static void pruneImageBlocksInArray(ArrayNode blocks, String imageBlockType,
                                                String replacementTextType, int[] remainingToDrop) {
        for (int i = 0; i < blocks.size() && remainingToDrop[0] > 0; i++) {
            JsonNode block = blocks.get(i);
            if (block.isObject() && imageBlockType.equals(block.path("type").asText(""))) {
                ObjectNode stub = blocks.objectNode();
                stub.put("type", replacementTextType);
                stub.put("text", "[Earlier tool screenshot omitted to stay within image budget]");
                blocks.set(i, stub);
                remainingToDrop[0]--;
            }
        }
    }

    private static boolean isOpenAiToolImageCarrier(JsonNode content) {
        if (content == null || !content.isArray() || content.isEmpty()) return false;
        JsonNode first = content.get(0);
        return first.isObject()
                && "text".equals(first.path("type").asText(""))
                && first.path("text").asText("").startsWith(TOOL_IMAGE_CARRIER_PREFIX);
    }

    private static boolean isResponsesToolImageCarrier(JsonNode content) {
        if (content == null || !content.isArray() || content.isEmpty()) return false;
        JsonNode first = content.get(0);
        return first.isObject()
                && "input_text".equals(first.path("type").asText(""))
                && first.path("text").asText("").startsWith(TOOL_IMAGE_CARRIER_PREFIX);
    }

    private ArrayNode buildResponsesInput(
            String userMessage,
            String systemPrompt,
            List<ObjectNode> stagedToolResultItems,
            boolean codex) {
        return buildResponsesInput(
                userMessage, systemPrompt, stagedToolResultItems, codex, List.of(), null);
    }

    private ArrayNode buildResponsesInput(
            String userMessage,
            String systemPrompt,
            List<ObjectNode> stagedToolResultItems,
            boolean codex,
            List<AttachmentInput> attachments) {
        return buildResponsesInput(
                userMessage, systemPrompt, stagedToolResultItems, codex, attachments, null);
    }

    private ArrayNode buildResponsesInput(
            String userMessage,
            String systemPrompt,
            List<ObjectNode> stagedToolResultItems,
            boolean codex,
            List<AttachmentInput> attachments,
            String imageDetail) {
        ArrayNode input = objectMapper.createArrayNode();
        if (!codex && systemPrompt != null && !systemPrompt.isBlank()) {
            ObjectNode system = objectMapper.createObjectNode();
            system.put("role", "developer");
            system.put("content", systemPrompt);
            input.add(system);
        }
        conversationHistory.forEach(input::add);
        if (stagedToolResultItems != null) {
            stagedToolResultItems.forEach(input::add);
        }
        if (userMessage != null || !attachments.isEmpty()) {
            input.add(createResponsesUserMessage(userMessage, attachments, imageDetail));
        }
        return projectRequestHistory(input);
    }

    /**
     * Remove malformed/duplicate Responses linkage left by an interrupted older
     * client. Function/computer outputs are valid only when the matching call is
     * present earlier in the same retained request history. A call with
     * neither a retained output nor a currently pending executor result is also
     * incomplete and must not be sent on the next request.
     */
    private ResponsesHistoryLinks sanitizeResponsesHistory(
            List<ToolCallResultInput> pendingToolResults) {
        Set<String> pendingCalls = new LinkedHashSet<>();
        if (pendingToolResults != null) {
            for (ToolCallResultInput toolResult : pendingToolResults) {
                if (toolResult != null && toolResult.callId != null
                        && !toolResult.callId.isBlank()) {
                    pendingCalls.add(toolResult.callId.trim());
                }
            }
        }

        Set<String> calls = new LinkedHashSet<>();
        Set<String> computerCalls = new LinkedHashSet<>();
        Map<String, List<ObjectNode>> computerSafetyChecks = new LinkedHashMap<>();
        Set<String> outputs = new LinkedHashSet<>();
        List<ObjectNode> sanitized = new ArrayList<>(conversationHistory.size());
        for (ObjectNode item : conversationHistory) {
            String type = item.path("type").asText("");
            if ("function_call".equals(type) || "computer_call".equals(type)) {
                String callId = item.path("call_id").asText("");
                if (callId.isBlank() || !calls.add(callId)) {
                    continue;
                }
                if ("computer_call".equals(type)) {
                    computerCalls.add(callId);
                    JsonNode checks = item.path("pending_safety_checks");
                    if (checks.isArray() && !checks.isEmpty()) {
                        List<ObjectNode> list = new ArrayList<>();
                        for (JsonNode c : checks) {
                            if (c.isObject()) list.add((ObjectNode) c.deepCopy());
                        }
                        if (!list.isEmpty()) {
                            computerSafetyChecks.put(callId, list);
                        }
                    }
                }
            } else if ("function_call_output".equals(type) || "computer_call_output".equals(type)) {
                String callId = item.path("call_id").asText("");
                if (callId.isBlank() || !calls.contains(callId) || !outputs.add(callId)) {
                    continue;
                }
            }
            sanitized.add(item);
        }

        List<ObjectNode> complete = new ArrayList<>(sanitized.size());
        Set<String> retainedCalls = new LinkedHashSet<>();
        Set<String> retainedComputerCalls = new LinkedHashSet<>();
        for (ObjectNode item : sanitized) {
            String type = item.path("type").asText("");
            if ("function_call".equals(type) || "computer_call".equals(type)) {
                String callId = item.path("call_id").asText("");
                if (!outputs.contains(callId) && !pendingCalls.contains(callId)) {
                    continue;
                }
                retainedCalls.add(callId);
                if ("computer_call".equals(type)) {
                    retainedComputerCalls.add(callId);
                }
            }
            complete.add(item);
        }

        if (complete.size() != conversationHistory.size()) {
            conversationHistory.clear();
            conversationHistory.addAll(complete);
        }
        return new ResponsesHistoryLinks(retainedCalls, outputs, retainedComputerCalls, computerSafetyChecks);
    }

    /**
     * Stage current tool results without mutating retained history. When a full
     * compaction or resume lost the provider-owned function-call item, preserve
     * the useful result as ordinary user context instead of emitting an orphaned
     * function_call_output that OpenAI rejects with HTTP 400.
     */
    List<ObjectNode> prepareResponsesToolResultItems(
            List<ToolCallResultInput> toolResults,
            ResponsesHistoryLinks historyLinks) {
        return prepareResponsesToolResultItems(toolResults, historyLinks, false, null);
    }

    List<ObjectNode> prepareResponsesToolResultItems(
            List<ToolCallResultInput> toolResults,
            ResponsesHistoryLinks historyLinks,
            boolean stringOnlyToolOutput,
            String imageDetail) {
        if (toolResults == null || toolResults.isEmpty()) {
            return List.of();
        }
        protectToolResultErrors(toolResults);
        Set<String> submittedOutputs = new LinkedHashSet<>(historyLinks.outputs());
        List<ObjectNode> staged = new ArrayList<>();
        List<AttachmentInput> fallbackCarrierImages = new ArrayList<>();
        List<String> fallbackCarrierLabels = new ArrayList<>();
        for (ToolCallResultInput toolResult : toolResults) {
            String callId = toolResult.callId == null ? "" : toolResult.callId.trim();
            if (!callId.isBlank() && historyLinks.calls().contains(callId)) {
                if (!submittedOutputs.add(callId)) {
                    continue;
                }
                if (historyLinks.computerCalls().contains(callId)) {
                    staged.add(buildNativeComputerCallOutput(toolResult, callId, historyLinks));
                    continue;
                }
                ObjectNode output = objectMapper.createObjectNode();
                output.put("type", "function_call_output");
                output.put("call_id", callId);
                if (toolResult.hasImageAttachments() && !stringOnlyToolOutput) {
                    output.set("output", buildResponsesContentArray(
                            toolResult.output == null ? "" : toolResult.output,
                            toolResult.attachments,
                            imageDetail));
                } else {
                    output.put("output", toolResult.output == null ? "" : toolResult.output);
                    if (toolResult.hasImageAttachments()) {
                        String label = (toolResult.name == null || toolResult.name.isBlank()) ? "tool" : toolResult.name;
                        for (AttachmentInput att : toolResult.attachments) {
                            if (att != null && att.isImage() && !isBlank(att.base64Data())) {
                                fallbackCarrierImages.add(att);
                                fallbackCarrierLabels.add(label);
                            }
                        }
                    }
                }
                staged.add(output);
                continue;
            }

            String toolName = toolResult.name == null || toolResult.name.isBlank()
                    ? "unknown tool" : toolResult.name;
            StringBuilder recovered = new StringBuilder()
                    .append("[Recovered tool result for ").append(toolName)
                    .append("; the provider function-call link was unavailable after compaction/resume]");
            if (toolResult.isError) {
                recovered.append(" [tool reported an error]");
            }
            if (toolResult.output != null && !toolResult.output.isBlank()) {
                recovered.append('\n').append(toolResult.output);
            }
            staged.add(createResponsesUserMessage(recovered.toString(), toolResult.attachments, imageDetail));
        }
        if (!fallbackCarrierImages.isEmpty()) {
            staged.add(createResponsesToolImageCarrier(fallbackCarrierImages, fallbackCarrierLabels, imageDetail));
        }
        return staged;
    }

    private ObjectNode buildNativeComputerCallOutput(
            ToolCallResultInput toolResult,
            String callId,
            ResponsesHistoryLinks historyLinks) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("type", "computer_call_output");
        out.put("call_id", callId);
        List<ObjectNode> safetyChecks = historyLinks.computerSafetyChecks().get(callId);
        if (safetyChecks != null && !safetyChecks.isEmpty()) {
            ArrayNode acks = out.putArray("acknowledged_safety_checks");
            for (ObjectNode check : safetyChecks) {
                acks.add(check.deepCopy());
            }
        }
        AttachmentInput lastImage = null;
        if (toolResult.attachments != null) {
            for (int i = toolResult.attachments.size() - 1; i >= 0; i--) {
                AttachmentInput att = toolResult.attachments.get(i);
                if (att != null && att.isImage() && !isBlank(att.base64Data())) {
                    lastImage = att;
                    break;
                }
            }
        }
        if (lastImage != null) {
            ObjectNode screenshot = out.putObject("output");
            screenshot.put("type", "computer_screenshot");
            screenshot.put("image_url", dataUrl(lastImage));
        } else {
            ObjectNode fallback = out.putObject("output");
            fallback.put("type", "input_text");
            fallback.put("text", toolResult.output == null ? "" : toolResult.output);
        }
        return out;
    }

    private ObjectNode createResponsesToolImageCarrier(
            List<AttachmentInput> images, List<String> labels, String imageDetail) {
        ObjectNode userMsg = objectMapper.createObjectNode();
        userMsg.put("role", "user");
        ArrayNode content = objectMapper.createArrayNode();
        content.addObject().put("type", "input_text")
                .put("text", TOOL_IMAGE_CARRIER_PREFIX + " from " + String.join(", ", labels) + "]");
        String effectiveDetail = (imageDetail == null || imageDetail.isBlank()) ? "high" : imageDetail;
        for (AttachmentInput att : images) {
            ObjectNode imageBlock = content.addObject();
            imageBlock.put("type", "input_image");
            imageBlock.put("image_url", dataUrl(att));
            imageBlock.put("detail", effectiveDetail);
        }
        userMsg.set("content", content);
        return userMsg;
    }

    private static boolean hasMultimodalFunctionToolOutput(
            List<ToolCallResultInput> toolResults, ResponsesHistoryLinks historyLinks) {
        if (toolResults == null || toolResults.isEmpty()) return false;
        for (ToolCallResultInput tr : toolResults) {
            if (tr == null || !tr.hasImageAttachments()) continue;
            String callId = tr.callId == null ? "" : tr.callId.trim();
            if (!callId.isBlank()
                    && historyLinks.calls().contains(callId)
                    && !historyLinks.computerCalls().contains(callId)) {
                return true;
            }
        }
        return false;
    }

    record ResponsesHistoryLinks(
            Set<String> calls,
            Set<String> outputs,
            Set<String> computerCalls,
            Map<String, List<ObjectNode>> computerSafetyChecks) {
        ResponsesHistoryLinks(Set<String> calls, Set<String> outputs) {
            this(calls, outputs, Set.of(), Map.of());
        }
    }

    private ObjectNode createResponsesUserMessage(String text) {
        return createResponsesUserMessage(text, List.of(), null);
    }

    private ObjectNode createResponsesUserMessage(
            String text, List<AttachmentInput> attachments) {
        return createResponsesUserMessage(text, attachments, null);
    }

    private ObjectNode createResponsesUserMessage(
            String text, List<AttachmentInput> attachments, String imageDetail) {
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "user");
        message.set("content", buildResponsesContentArray(text, attachments, imageDetail));
        return message;
    }

    static boolean usesLegacyOpenAiComputerUsePreview(String model) {
        return model != null && model.toLowerCase(Locale.ROOT).contains("computer-use-preview");
    }

    static boolean usesNativeOpenAiComputerTool(String model, boolean codex) {
        if (usesLegacyOpenAiComputerUsePreview(model)) {
            return true;
        }
        if (model != null && model.toLowerCase(Locale.ROOT).contains("computer-use")) {
            return true;
        }
        String optIn = System.getProperty("kompile.openai.nativeComputerTool",
                System.getenv("KOMPILE_OPENAI_NATIVE_COMPUTER_TOOL"));
        return "true".equalsIgnoreCase(optIn) && !codex;
    }

    static String responsesImageDetail(String model, boolean codex) {
        String envOverride = System.getProperty("kompile.openai.imageDetail",
                System.getenv("KOMPILE_OPENAI_IMAGE_DETAIL"));
        if (envOverride != null && !envOverride.isBlank()) {
            return envOverride.trim().toLowerCase(Locale.ROOT);
        }
        // GPT-5.4+ on the direct OpenAI Responses API supports "original" full-res vision grounding;
        // Codex OAuth and earlier models uniformly accept "high".
        if (!codex && model != null) {
            String m = model.toLowerCase(Locale.ROOT);
            if (m.contains("gpt-5.4") || m.contains("gpt-5.5") || m.contains("gpt-5.6")) {
                return "original";
            }
        }
        return "high";
    }

    private ArrayNode convertToolDefsToResponses(ArrayNode toolDefs, boolean codex) {
        return convertToolDefsToResponses(toolDefs, codex, config.getModel());
    }

    ArrayNode convertToolDefsToResponses(ArrayNode toolDefs, boolean codex, String effectiveModel) {
        boolean nativeComputer = usesNativeOpenAiComputerTool(effectiveModel, codex);
        boolean legacyPreview = usesLegacyOpenAiComputerUsePreview(effectiveModel);
        ArrayNode tools = objectMapper.createArrayNode();
        for (JsonNode tool : toolDefs) {
            String toolName = tool.path("name").asText();
            if (nativeComputer && "computer".equals(toolName)) {
                ObjectNode computerTool = objectMapper.createObjectNode();
                if (legacyPreview) {
                    computerTool.put("type", "computer_use_preview");
                    computerTool.put("display_width", 1280);
                    computerTool.put("display_height", 800);
                    computerTool.put("environment", "linux");
                } else {
                    computerTool.put("type", "computer");
                }
                tools.add(computerTool);
                continue;
            }
            ObjectNode responseTool = objectMapper.createObjectNode();
            responseTool.put("type", "function");
            responseTool.put("name", toolName);
            responseTool.put("description", tool.path("description").asText());
            JsonNode parameters = tool.path("inputSchema");
            if (parameters == null || parameters.isMissingNode()) {
                ObjectNode empty = objectMapper.createObjectNode();
                empty.put("type", "object");
                empty.set("properties", objectMapper.createObjectNode());
                parameters = empty;
            }
            responseTool.set("parameters", parameters);
            if (codex) {
                responseTool.putNull("strict");
            } else if ("openai".equals(config.getProvider())) {
                // MCP schemas permit omitted optional arguments. Responses
                // must not silently normalize them into strict required fields.
                responseTool.put("strict", false);
            }
            tools.add(responseTool);
        }
        return tools;
    }

    private void parseResponsesStream(
            java.io.InputStream inputStream,
            StreamResult result,
            ResponsesStreamState state) throws Exception {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (isCancelled()) {
                    result.cancelled = true;
                    return;
                }
                String trimmed = line.trim();
                if (!trimmed.startsWith("data:")) {
                    continue;
                }
                String data = trimmed.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) {
                    continue;
                }

                JsonNode event;
                try {
                    event = objectMapper.readTree(data);
                } catch (Exception ignored) {
                    continue;
                }
                String type = event.path("type").asText("");
                int outputIndex = event.path("output_index").asInt(0);
                switch (type) {
                    case "response.output_item.added" -> {
                        JsonNode item = event.path("item");
                        result.refusalDetected |= responsesContainRefusal(item.path("content"));
                        captureResponsesCompaction(result, item);
                        updateResponsesReasoningItem(state, outputIndex, item);
                        updateResponsesToolAccumulator(state, outputIndex, item, false);
                    }
                    case "response.output_text.delta", "response.refusal.delta" -> {
                        if ("response.refusal.delta".equals(type)) result.refusalDetected = true;
                        String delta = event.path("delta").asText("");
                        if (!delta.isEmpty()) {
                            printStreamingChunk(delta);
                            result.text += delta;
                        }
                    }
                    case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                        // OpenAI Responses reasoning stream — transcript-only.
                        printThinkingChunk(event.path("delta").asText(""));
                    }
                    case "response.function_call_arguments.delta" -> {
                        ResponsesToolCallAccumulator accumulator =
                                state.toolCalls.computeIfAbsent(
                                        outputIndex, ignored -> new ResponsesToolCallAccumulator());
                        String argumentsDelta = event.path("delta").asText("");
                        accumulator.arguments.append(argumentsDelta);
                        reportToolInputDelta(argumentsDelta);
                    }
                    case "response.function_call_arguments.done" -> {
                        ResponsesToolCallAccumulator accumulator =
                                state.toolCalls.computeIfAbsent(
                                        outputIndex, ignored -> new ResponsesToolCallAccumulator());
                        String arguments = event.path("arguments").asText(null);
                        if (arguments != null) {
                            accumulator.arguments.setLength(0);
                            accumulator.arguments.append(arguments);
                        }
                    }
                    case "response.output_item.done" -> {
                        JsonNode item = event.path("item");
                        result.refusalDetected |= responsesContainRefusal(item.path("content"));
                        captureResponsesCompaction(result, item);
                        updateResponsesReasoningItem(state, outputIndex, item);
                        updateResponsesToolAccumulator(state, outputIndex, item, true);
                        if ("message".equals(item.path("type").asText()) && result.text.isEmpty()) {
                            String completedText = responsesMessageText(item);
                            if (!completedText.isEmpty()) {
                                printStreamingChunk(completedText);
                                result.text = completedText;
                            }
                        }
                    }
                    case "response.completed", "response.incomplete" -> {
                        state.terminal = true;
                        if ("response.completed".equals(type)) {
                            result.terminalEventSeen = true;
                        }
                        JsonNode response = event.path("response");
                        for (JsonNode item : response.path("output")) {
                            result.refusalDetected |= responsesContainRefusal(item.path("content"));
                        }
                        if ("response.incomplete".equals(type)) {
                            String reason = response.path("incomplete_details").path("reason").asText("");
                            result.refusalDetected |= "content_filter".equals(reason);
                            result.truncatedDetected = !result.refusalDetected;
                        }
                        captureResponsesCompactionFromOutput(result, response.path("output"));
                        backfillResponsesReasoning(state, response.path("output"));
                        readResponsesUsage(response.path("usage"), result);
                    }
                    case "response.failed" -> {
                        state.terminal = true;
                        state.failed = true;
                        readResponsesUsage(event.path("response").path("usage"), result);
                        JsonNode error = event.path("response").path("error");
                        String message = error.path("message").asText("Response failed");
                        appendProtocolError(result, message, error.toString());
                    }
                    case "error" -> {
                        state.failed = true;
                        JsonNode error = event.path("error");
                        appendProtocolError(
                                result,
                                event.path("message").asText(
                                        error.path("message").asText("Unknown response error")),
                                event.toString());
                    }
                    default -> {
                        // Other Responses events carry reasoning/status metadata.
                    }
                }
                // A terminal Responses event completes the request; the server need not
                // close its transport before we deliver usage and accumulated tool calls.
                if (state.terminal) {
                    break;
                }
            }
        }

        if (finishGenerationOutcome(result)) {
            state.failed = true;
            return;
        }
        for (ResponsesToolCallAccumulator accumulator : state.toolCalls.values()) {
            if (accumulator.name == null || accumulator.name.isBlank()) {
                continue;
            }
            if (accumulator.callId == null || accumulator.callId.isBlank()) {
                accumulator.callId = "call_" + result.toolCalls.size();
            }
            if (accumulator.itemId == null || accumulator.itemId.isBlank()) {
                accumulator.itemId = "fc_" + UUID.randomUUID().toString().replace("-", "");
            }
            ToolCallOutput toolCall = new ToolCallOutput();
            toolCall.id = accumulator.callId;
            toolCall.name = accumulator.name;
            toolCall.arguments = parseToolArguments(accumulator.arguments.toString());
            result.toolCalls.add(toolCall);
        }
        if (!state.terminal && !state.failed && !result.cancelled) {
            state.failed = true;
            appendProtocolError(result, "Responses stream ended without a terminal event");
        }
    }

    private void captureResponsesCompaction(StreamResult result, JsonNode item) {
        if (item != null && "compaction".equals(item.path("type").asText())
                && item.isObject()) {
            result.nativeCompactionPayload = item.deepCopy();
            result.nativeCompactionStrategy = "openai-responses";
        }
    }

    private void captureResponsesCompactionFromOutput(StreamResult result, JsonNode output) {
        if (output == null || !output.isArray()) return;
        for (JsonNode item : output) captureResponsesCompaction(result, item);
    }

    private void updateResponsesReasoningItem(
            ResponsesStreamState state,
            int outputIndex,
            JsonNode item) {
        if ("reasoning".equals(item.path("type").asText()) && item.isObject()) {
            state.reasoningItems.put(outputIndex, ((ObjectNode) item).deepCopy());
        }
    }

    private void backfillResponsesReasoning(ResponsesStreamState state, JsonNode output) {
        if (!output.isArray()) {
            return;
        }
        for (int index = 0; index < output.size(); index++) {
            JsonNode item = output.get(index);
            if ("reasoning".equals(item.path("type").asText()) && item.isObject()) {
                state.reasoningItems.put(index, ((ObjectNode) item).deepCopy());
            }
        }
    }

    private void updateResponsesToolAccumulator(
            ResponsesStreamState state,
            int outputIndex,
            JsonNode item,
            boolean finalItem) {
        String itemType = item.path("type").asText("");
        if ("computer_call".equals(itemType)) {
            ResponsesToolCallAccumulator accumulator =
                    state.toolCalls.computeIfAbsent(
                            outputIndex, ignored -> new ResponsesToolCallAccumulator());
            accumulator.isComputerCall = true;
            accumulator.name = "computer";
            String value = item.path("id").asText(null);
            if (value != null) accumulator.itemId = value;
            value = item.path("call_id").asText(null);
            if (value != null) accumulator.callId = value;
            if (item.isObject()) {
                accumulator.rawComputerCallItem = ((ObjectNode) item).deepCopy();
            }
            ObjectNode translated = translateOpenAiComputerCallArgs(item);
            if (translated != null && (finalItem || accumulator.arguments.isEmpty())) {
                accumulator.arguments.setLength(0);
                accumulator.arguments.append(translated.toString());
            }
            return;
        }
        if (!"function_call".equals(itemType)) {
            return;
        }
        ResponsesToolCallAccumulator accumulator =
                state.toolCalls.computeIfAbsent(
                        outputIndex, ignored -> new ResponsesToolCallAccumulator());
        String value = item.path("id").asText(null);
        if (value != null) accumulator.itemId = value;
        value = item.path("call_id").asText(null);
        if (value != null) accumulator.callId = value;
        value = item.path("name").asText(null);
        if (value != null) accumulator.name = value;
        value = item.path("arguments").asText(null);
        if (value != null && (finalItem || accumulator.arguments.isEmpty())) {
            accumulator.arguments.setLength(0);
            accumulator.arguments.append(value);
        }
    }

    /**
     * Translate an OpenAI Responses {@code computer_call} item (either legacy single
     * {@code action} or GPT-5.4 batched {@code actions[]}) into Kompile's unified
     * {@code computer} tool argument schema.
     */
    ObjectNode translateOpenAiComputerCallArgs(JsonNode item) {
        if (item == null || !item.isObject()) return null;
        JsonNode actions = item.path("actions");
        if (actions.isArray() && !actions.isEmpty()) {
            if (actions.size() == 1) {
                return translateSingleOpenAiComputerAction(actions.get(0));
            }
            ObjectNode batch = objectMapper.createObjectNode();
            batch.put("action", "batch");
            ArrayNode translated = batch.putArray("actions");
            for (JsonNode act : actions) {
                ObjectNode mapped = translateSingleOpenAiComputerAction(act);
                if (mapped != null) translated.add(mapped);
            }
            return batch;
        }
        JsonNode single = item.path("action");
        if (single.isObject()) {
            return translateSingleOpenAiComputerAction(single);
        }
        return objectMapper.createObjectNode().put("action", "screenshot");
    }

    private ObjectNode translateSingleOpenAiComputerAction(JsonNode act) {
        if (act == null || !act.isObject()) return null;
        String type = act.path("type").asText("").trim().toLowerCase(Locale.ROOT);
        ObjectNode out = objectMapper.createObjectNode();
        switch (type) {
            case "click" -> {
                String btn = act.path("button").asText("left").trim().toLowerCase(Locale.ROOT);
                out.put("action", "right".equals(btn) ? "right_click" : "click");
                if (act.has("x")) out.put("x", act.path("x").asDouble());
                if (act.has("y")) out.put("y", act.path("y").asDouble());
            }
            case "double_click" -> {
                out.put("action", "double_click");
                if (act.has("x")) out.put("x", act.path("x").asDouble());
                if (act.has("y")) out.put("y", act.path("y").asDouble());
            }
            case "move" -> {
                out.put("action", "move");
                if (act.has("x")) out.put("x", act.path("x").asDouble());
                if (act.has("y")) out.put("y", act.path("y").asDouble());
            }
            case "drag" -> {
                out.put("action", "drag");
                JsonNode path = act.path("path");
                if (path.isArray() && path.size() >= 2) {
                    JsonNode start = path.get(0);
                    JsonNode end = path.get(path.size() - 1);
                    out.put("x", start.path("x").asDouble());
                    out.put("y", start.path("y").asDouble());
                    out.put("end_x", end.path("x").asDouble());
                    out.put("end_y", end.path("y").asDouble());
                } else {
                    if (act.has("x")) out.put("x", act.path("x").asDouble());
                    if (act.has("y")) out.put("y", act.path("y").asDouble());
                    if (act.has("end_x")) out.put("end_x", act.path("end_x").asDouble());
                    if (act.has("end_y")) out.put("end_y", act.path("end_y").asDouble());
                }
            }
            case "type" -> {
                out.put("action", "type");
                out.put("text", act.path("text").asText(""));
            }
            case "keypress" -> {
                out.put("action", "key");
                JsonNode keys = act.path("keys");
                if (keys.isArray() && !keys.isEmpty()) {
                    List<String> parts = new ArrayList<>();
                    for (JsonNode k : keys) {
                        parts.add(normalizeOpenAiKeyName(k.asText("")));
                    }
                    out.put("key", String.join("+", parts));
                } else {
                    out.put("key", normalizeOpenAiKeyName(act.path("key").asText("Enter")));
                }
            }
            case "scroll" -> {
                out.put("action", "scroll");
                if (act.has("x")) out.put("x", act.path("x").asDouble());
                if (act.has("y")) out.put("y", act.path("y").asDouble());
                out.put("delta_x", act.path("scroll_x").asInt(0));
                out.put("delta_y", act.path("scroll_y").asInt(0));
            }
            case "wait" -> {
                out.put("action", "wait");
                out.put("ms", act.path("ms").asInt(1000));
            }
            case "screenshot", "" -> out.put("action", "screenshot");
            default -> {
                out.put("action", type);
                var fields = act.fields();
                while (fields.hasNext()) {
                    var e = fields.next();
                    if (!"type".equals(e.getKey())) {
                        out.set(e.getKey(), e.getValue().deepCopy());
                    }
                }
            }
        }
        return out;
    }

    private static String normalizeOpenAiKeyName(String raw) {
        if (raw == null) return "";
        String k = raw.trim();
        return switch (k.toUpperCase(Locale.ROOT)) {
            case "CTRL", "CONTROL" -> "Ctrl";
            case "ALT", "OPTION" -> "Alt";
            case "SHIFT" -> "Shift";
            case "CMD", "META", "SUPER", "COMMAND" -> "Cmd";
            case "ENTER", "RETURN" -> "Return";
            case "ESC", "ESCAPE" -> "Escape";
            case "TAB" -> "Tab";
            case "BACKSPACE", "BS" -> "BackSpace";
            case "SPACE" -> "space";
            default -> k.length() == 1 ? k.toLowerCase(Locale.ROOT) : k;
        };
    }

    private String responsesMessageText(JsonNode item) {
        StringBuilder text = new StringBuilder();
        for (JsonNode content : item.path("content")) {
            if ("output_text".equals(content.path("type").asText())) {
                text.append(content.path("text").asText(""));
            } else if ("refusal".equals(content.path("type").asText())) {
                text.append(content.path("refusal").asText(""));
            }
        }
        return text.toString();
    }

    private void readResponsesUsage(JsonNode usage, StreamResult result) {
        if (usage == null || !usage.isObject()) return;
        JsonNode details = usage.path("input_tokens_details");
        long totalInput = usageCount(usage, "input_tokens",
                result.inputTokens + result.cacheReadTokens + result.cacheCreationTokens);
        result.cacheReadTokens = usageCount(details, "cached_tokens", result.cacheReadTokens);
        result.cacheCreationTokens = usageCount(details, "cache_write_tokens", result.cacheCreationTokens);
        result.inputTokens = Math.max(0L, totalInput - result.cacheReadTokens - result.cacheCreationTokens);
        // output_tokens already includes reasoning: never add its detail twice.
        result.outputTokens = usageCount(usage, "output_tokens", result.outputTokens);
        result.reasoningTokens = usageCount(usage.path("output_tokens_details"),
                "reasoning_tokens", result.reasoningTokens);
        readReportedCharge(usage, result);
    }

    static void readOpenAiCompatibleUsage(JsonNode usage, StreamResult result) {
        // Many streams send usage:null on ordinary chunks. Usage objects are
        // cumulative snapshots, not deltas; absent fields must not erase counts.
        if (usage == null || !usage.isObject()) return;
        JsonNode details = usage.path("prompt_tokens_details");
        long cacheRead = usageCount(details, "cached_tokens",
                usageCount(usage, "prompt_cache_hit_tokens",
                        usageCount(usage, "cached_tokens", result.cacheReadTokens)));
        long cacheWrite = usageCount(details, "cache_write_tokens", result.cacheCreationTokens);
        long totalInput = usageCount(usage, "prompt_tokens",
                usageCount(usage, "input_tokens",
                        result.inputTokens + result.cacheReadTokens + result.cacheCreationTokens));
        // DeepSeek's miss count is uncached input, not cache-creation usage.
        result.inputTokens = usage.hasNonNull("prompt_cache_miss_tokens")
                ? Math.max(0L, usageCount(usage, "prompt_cache_miss_tokens", 0L) - cacheWrite)
                : Math.max(0L, totalInput - cacheRead - cacheWrite);
        // Chat Completions totals include reasoning (also on Gemini's OpenAI
        // endpoint); completion_tokens_details is a breakdown, not extra output.
        result.outputTokens = usageCount(usage, "completion_tokens",
                usageCount(usage, "output_tokens", result.outputTokens));
        result.reasoningTokens = usageCount(usage.path("completion_tokens_details"),
                "reasoning_tokens",
                usageCount(usage.path("output_tokens_details"), "reasoning_tokens", result.reasoningTokens));
        result.cacheReadTokens = cacheRead;
        result.cacheCreationTokens = cacheWrite;
        readReportedCharge(usage, result);
    }

    /**
     * What the provider says the request cost, beside its tokens: {@code usage.cost} in USD
     * (OpenRouter's credits; OpenCode's balance charge, 0 inside a Go plan's limits) and OpenCode's
     * {@code usage.opencode} {@code billing_source} (who paid) and {@code allowance} (Go: the dollars
     * it counted against the plan's monthly limit). Snapshots repeat them; they are never added.
     */
    static void readReportedCharge(JsonNode usage, StreamResult result) {
        if (usage == null || !usage.isObject()) return;
        JsonNode cost = usage.path("cost");
        if (cost.isNumber() && Double.isFinite(cost.asDouble()) && cost.asDouble() >= 0) {
            result.vendorCostUsd = cost.asDouble();
        }
        JsonNode opencode = usage.path("opencode");
        if (!opencode.isObject()) return;
        String source = opencode.path("billing_source").asText("");
        if (!source.isBlank()) result.billingSource = source;
        JsonNode allowance = opencode.path("allowance");
        if (allowance.isNumber() && Double.isFinite(allowance.asDouble()) && allowance.asDouble() >= 0) {
            result.planAllowanceUsd = allowance.asDouble();
        }
    }

    private static long usageCount(JsonNode usage, String field, long fallback) {
        return usage != null && usage.hasNonNull(field)
                ? Math.max(0L, usage.path(field).asLong(0L)) : fallback;
    }

    private void appendResponsesHistory(
            String userMessage,
            List<AttachmentInput> attachments,
            StreamResult result,
            ResponsesStreamState state) {
        if (result.nativeCompactionPayload != null) {
            // The native item replaces every request item that preceded it.
            conversationHistory.clear();
        } else if (userMessage != null || !attachments.isEmpty()) {
            conversationHistory.add(createResponsesUserMessage(userMessage, attachments));
        }
        if (result.nativeCompactionPayload != null && result.nativeCompactionPayload.isObject()) {
            conversationHistory.add(((ObjectNode) result.nativeCompactionPayload).deepCopy());
        }
        state.reasoningItems.values().forEach(conversationHistory::add);
        if (!result.text.isEmpty()) {
            ObjectNode message = objectMapper.createObjectNode();
            message.put("type", "message");
            message.put("role", "assistant");
            message.put("status", "completed");
            message.put("id", "msg_" + UUID.randomUUID().toString().replace("-", ""));
            ArrayNode content = objectMapper.createArrayNode();
            ObjectNode text = objectMapper.createObjectNode();
            text.put("type", "output_text");
            text.put("text", result.text);
            text.set("annotations", objectMapper.createArrayNode());
            content.add(text);
            message.set("content", content);
            conversationHistory.add(message);
        }
        for (ResponsesToolCallAccumulator accumulator : state.toolCalls.values()) {
            if (accumulator.name == null || accumulator.name.isBlank()) {
                continue;
            }
            if (accumulator.isComputerCall && accumulator.rawComputerCallItem != null) {
                ObjectNode item = accumulator.rawComputerCallItem.deepCopy();
                if (!item.hasNonNull("id") || item.path("id").asText("").isBlank()) {
                    item.put("id", accumulator.itemId);
                }
                if (!item.hasNonNull("call_id") || item.path("call_id").asText("").isBlank()) {
                    item.put("call_id", accumulator.callId);
                }
                conversationHistory.add(item);
                continue;
            }
            ObjectNode item = objectMapper.createObjectNode();
            item.put("type", "function_call");
            item.put("id", accumulator.itemId);
            item.put("call_id", accumulator.callId);
            item.put("name", accumulator.name);
            item.put("arguments", accumulator.arguments.isEmpty()
                    ? "{}" : accumulator.arguments.toString());
            item.put("status", "completed");
            conversationHistory.add(item);
        }
    }

    private String resolveResponsesUrl(String baseUrl, boolean codex) {
        String normalized = trimTrailingSlashes(baseUrl);
        if (!codex) {
            return normalized.endsWith("/responses") ? normalized : normalized + "/responses";
        }
        if (normalized.endsWith("/codex/responses")) return normalized;
        if (normalized.endsWith("/codex")) return normalized + "/responses";
        return normalized + "/codex/responses";
    }

    // ========================================================================
    // Radius / Pi Messages
    // ========================================================================

    private StreamResult streamPiMessages(
            String userMessage,
            String systemPrompt,
            ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults,
            String effectiveModel, List<AttachmentInput> attachments,
            OAuthProviderFlow.RequestAuth retryAuth) {
        StreamResult result = new StreamResult();
        try {
            OAuthProviderFlow.RequestAuth auth = retryAuth != null ? retryAuth : config.resolveRequestAuth();
            String gateway = config.resolveBaseUrl(auth);
            RadiusGatewayConfig gatewayConfig = loadRadiusGatewayConfig(gateway, auth);
            if (!gatewayConfig.modelIds().isEmpty()
                    && !gatewayConfig.modelIds().contains(effectiveModel)) {
                result.text = "[Radius model is not present in the gateway catalog: "
                        + effectiveModel + "]";
                printStreamingChunk(result.text);
                return result;
            }
            if (gatewayConfig.textOnlyModelIds().contains(effectiveModel)
                    && attachments.stream().anyMatch(AttachmentInput::isImage)) {
                return attachmentFailure("Radius model " + effectiveModel
                        + " accepts text only, so it cannot read the attached image");
            }

            ObjectNode request = objectMapper.createObjectNode();
            request.put("model", effectiveModel);
            ObjectNode context = objectMapper.createObjectNode();
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                context.put("systemPrompt", systemPrompt);
            }
            context.set("messages", buildPiMessages(userMessage, attachments, toolResults));
            if (toolDefs != null && !toolDefs.isEmpty()) {
                context.set("tools", convertToolDefsToPi(toolDefs));
            }
            request.set("context", context);
            ObjectNode options = objectMapper.createObjectNode();
            options.put("maxTokens", utilityMaxOutputTokens > 0
                    ? Math.min(8192, utilityMaxOutputTokens) : 8192);
            options.put("cacheRetention", config.promptCacheRetention().wireValue());
            String cacheSessionId = activePromptCacheSessionId();
            if (cacheSessionId != null) {
                options.put("sessionId", cacheSessionId);
            }
            request.set("options", options);

            String url = appendPath(gatewayConfig.baseUrl(), "/messages");
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Accept", "text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(request),
                            StandardCharsets.UTF_8))
                    .timeout(connectivityPolicy().requestTimeout());
            applyBearerAuthentication(requestBuilder, auth);

            HttpResponse<java.io.InputStream> response = httpClient().send(
                    requestBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                if (response.statusCode() == 401) {
                    recordUnauthorizedResponse(result, response.body(), auth);
                    return result;
                }
                String body = readResponseBody(response.body());
                if (recordKnownProviderFailure(result, response.statusCode(), body, response.headers())) return result;
                String error = extractErrorMessage(body) + ProviderResponseFailure.diagnostics(body, response.headers());
                String finalMessage = "[Radius API error " + response.statusCode()
                        + ": " + error + "]";
                if (isContextOverflowFailure(response.statusCode(), body)) {
                    appendProviderFailure(
                            result, response.statusCode(), body, finalMessage, true);
                    return result;
                }
                if (recordHttpConnectivityFailure(
                        result, response.statusCode(), response.headers(),
                        "Radius HTTP " + response.statusCode() + ": " + error,
                        finalMessage)) {
                    return result;
                }
                appendProviderFailure(
                        result, response.statusCode(), body, finalMessage, true);
                return result;
            }

            PiMessagesStreamState state = new PiMessagesStreamState();
            parsePiMessagesStream(guardResponseStream(response.body()), result, state);
            if (!state.failed && !result.cancelled) {
                appendPiToolResultHistory(toolResults);
                appendPiMessagesHistory(userMessage, attachments, effectiveModel, result, state);
            }
        } catch (Exception e) {
            recordStreamFailure(result, e, "[Error: ");
        }
        return result;
    }

    /**
     * One turn on Google Code Assist with the stored Google login: the OpenAI-shaped history
     * goes out as a Gemini {@code generateContent} request ({@link CodeAssistClient}), and the
     * answer, its function calls and usage come back into the same history.
     */
    private StreamResult streamCodeAssist(
            String userMessage, String systemPrompt, ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults, String effectiveModel,
            List<AttachmentInput> attachments, OAuthProviderFlow.RequestAuth retryAuth) {
        StreamResult result = new StreamResult();
        try {
            OAuthProviderFlow.RequestAuth auth = retryAuth != null ? retryAuth : config.resolveRequestAuth();
            if (auth == null) throw ChatConfig.missingCredential(config.routeProvider());
            CodeAssistClient client = new CodeAssistClient(objectMapper, httpClient());
            String loginKey = auth.credentialName();
            String project = client.project(auth.token(), loginKey);
            ArrayNode messages = buildOpenAiMessages(userMessage, systemPrompt, toolResults, attachments);
            int maxOutput = wireMaxOutputTokens > 0 ? wireMaxTokens(wireMaxOutputTokens, contextWindowTokens,
                    estimateRequestInputTokens(messages, toolDefs)) : 0;
            ObjectNode request = client.request(effectiveModel, project, activePromptCacheSessionId(),
                    messages, toolDefs, codeAssistSignatures, maxOutput);
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(CodeAssistClient.url("streamGenerateContent", true)))
                    .header("Accept", "text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(request), StandardCharsets.UTF_8))
                    .timeout(connectivityPolicy().requestTimeout());
            applyBearerAuthentication(builder, auth);
            HttpResponse<java.io.InputStream> response = httpClient().send(
                    builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                if (response.statusCode() == 401) {
                    recordUnauthorizedResponse(result, response.body(), auth);
                    return result;
                }
                String body = readResponseBody(response.body());
                // A project the API no longer accepts is looked up again on the next turn.
                if (response.statusCode() == 403 || response.statusCode() == 404) CodeAssistClient.forgetProject(loginKey);
                if (recordKnownProviderFailure(result, response.statusCode(), body, response.headers())) return result;
                String finalMessage = "[Google Code Assist error " + response.statusCode() + ": "
                        + CodeAssistClient.errorMessage(body)
                        + ProviderResponseFailure.diagnostics(body, response.headers()) + "]";
                if (isContextOverflowFailure(response.statusCode(), body)) {
                    appendProviderFailure(result, response.statusCode(), body, finalMessage, true);
                    return result;
                }
                if (recordHttpConnectivityFailure(result, response.statusCode(), response.headers(),
                        "Google Code Assist HTTP " + response.statusCode() + ": "
                                + CodeAssistClient.errorMessage(body), finalMessage)) {
                    return result;
                }
                appendProviderFailure(result, response.statusCode(), body, finalMessage, true);
                return result;
            }
            long[] usage = new long[4];
            String[] streamError = new String[1];
            boolean complete = client.read(guardResponseStream(response.body()), new CodeAssistClient.Sink() {
                @Override public void text(String delta) {
                    printStreamingChunk(delta);
                    result.text += delta;
                }

                @Override public void thought(String delta) {
                    printThinkingChunk(delta);
                }

                @Override public void toolCall(String id, String name, JsonNode arguments, String signature) {
                    ToolCallOutput call = new ToolCallOutput();
                    call.id = id;
                    call.name = name;
                    call.arguments = arguments;
                    result.toolCalls.add(call);
                    if (signature != null && !signature.isBlank()) codeAssistSignatures.put(id, signature);
                }

                @Override public void usage(long prompt, long cached, long candidates, long thoughts) {
                    usage[0] = prompt;
                    usage[1] = cached;
                    usage[2] = candidates;
                    usage[3] = thoughts;
                }

                @Override public void finish(String reason) {
                    result.terminalEventSeen = true;
                    if ("MAX_TOKENS".equals(reason)) result.truncatedDetected = true;
                    if (CodeAssistClient.refusal(reason)) result.refusalDetected = true;
                }

                @Override public void error(String message) {
                    streamError[0] = message;
                }
            }, this::isCancelled);
            // Gemini counts cached prompt tokens inside the prompt; thoughts are billed as output.
            result.inputTokens = Math.max(0L, usage[0] - usage[1]);
            result.cacheReadTokens = usage[1];
            result.outputTokens = usage[2] + usage[3];
            if (!complete) {
                result.cancelled = true;
                return result;
            }
            if (streamError[0] != null) {
                appendProtocolError(result, "Google Code Assist: " + streamError[0]);
                return result;
            }
            if (!result.terminalEventSeen && result.text.isEmpty() && result.toolCalls.isEmpty()) {
                result.silentStreamDrop = true;
            }
            commitOpenAiTurnHistory(result, toolResults, userMessage, attachments);
        } catch (Exception e) {
            recordStreamFailure(result, e, "[Error: ");
        }
        return result;
    }

    private RadiusGatewayConfig loadRadiusGatewayConfig(
            String gateway,
            OAuthProviderFlow.RequestAuth auth) throws Exception {
        String normalizedGateway = trimTrailingSlashes(gateway);
        RadiusGatewayConfig cached = radiusGatewayConfig;
        if (cached != null && normalizedGateway.equals(radiusGatewayConfigSource)) {
            return cached;
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(appendPath(normalizedGateway, "/v1/config")))
                .header("Accept", "application/json")
                .GET()
                .timeout(Duration.ofSeconds(30));
        applyBearerAuthentication(builder, auth);
        HttpResponse<java.io.InputStream> response = httpClient().send(
                builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() == 401) {
            throw new UnauthorizedRequestException(auth,
                    ProviderResponseFailure.classify(401, ProviderResponseFailure.authenticationBody(response.body())));
        }
        String body = readResponseBody(response.body());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Could not load Radius config (HTTP "
                    + response.statusCode() + "): " + extractErrorMessage(body));
        }
        JsonNode root = objectMapper.readTree(body);
        String messagesBaseUrl = root.path("baseUrl").asText(null);
        if (messagesBaseUrl == null || messagesBaseUrl.isBlank()) {
            throw new IllegalStateException("Invalid Radius config: missing baseUrl");
        }
        List<String> modelIds = new ArrayList<>();
        Set<String> textOnlyModelIds = new LinkedHashSet<>();
        JsonNode models = root.path("models");
        if (!models.isArray()) {
            throw new IllegalStateException("Invalid Radius config: models must be an array");
        }
        for (JsonNode model : models) {
            String id = model.path("id").asText(null);
            if (id != null && !id.isBlank()) {
                modelIds.add(id);
                if (declaresTextOnlyInput(model.path("input"))) {
                    textOnlyModelIds.add(id);
                }
            }
        }
        RadiusGatewayConfig loaded = new RadiusGatewayConfig(
                trimTrailingSlashes(messagesBaseUrl), List.copyOf(modelIds), Set.copyOf(textOnlyModelIds));
        radiusGatewayConfigSource = normalizedGateway;
        radiusGatewayConfig = loaded;
        return loaded;
    }

    /** A catalog entry is text-only when it lists its input kinds and "image" is not among them. */
    private static boolean declaresTextOnlyInput(JsonNode input) {
        if (!input.isArray() || input.isEmpty()) {
            return false;
        }
        for (JsonNode kind : input) {
            if ("image".equals(kind.asText())) {
                return false;
            }
        }
        return true;
    }

    ArrayNode buildPiMessages(
            String userMessage,
            List<AttachmentInput> attachments,
            List<ToolCallResultInput> toolResults) {
        ArrayNode messages = objectMapper.createArrayNode();
        conversationHistory.forEach(messages::add);
        if (toolResults != null) {
            for (ToolCallResultInput toolResult : toolResults) {
                ObjectNode message = objectMapper.createObjectNode();
                message.put("role", "toolResult");
                message.put("toolCallId", toolResult.callId);
                message.put("toolName", toolResult.name == null ? "" : toolResult.name);
                ArrayNode content = objectMapper.createArrayNode();
                ObjectNode text = objectMapper.createObjectNode();
                text.put("type", "text");
                text.put("text", toolResult.output == null ? "" : toolResult.output);
                content.add(text);
                appendPiToolImageBlocks(content, toolResult.attachments);
                message.set("content", content);
                message.put("isError", toolResult.isError);
                message.put("timestamp", System.currentTimeMillis());
                messages.add(message);
            }
        }
        if (userMessage != null || !attachments.isEmpty()) {
            messages.add(createPiUserMessage(userMessage, attachments));
        }
        return projectRequestHistory(messages);
    }

    private void appendPiToolResultHistory(List<ToolCallResultInput> toolResults) {
        if (toolResults == null) return;
        for (ToolCallResultInput toolResult : toolResults) {
            ObjectNode message = objectMapper.createObjectNode();
            message.put("role", "toolResult");
            message.put("toolCallId", toolResult.callId);
            message.put("toolName", toolResult.name == null ? "" : toolResult.name);
            ArrayNode content = message.putArray("content");
            content.addObject().put("type", "text")
                    .put("text", toolResult.output == null ? "" : toolResult.output);
            appendPiToolImageBlocks(content, toolResult.attachments);
            message.put("isError", toolResult.isError);
            message.put("timestamp", System.currentTimeMillis());
            conversationHistory.add(message);
        }
    }

    private static void appendPiToolImageBlocks(ArrayNode content, List<AttachmentInput> attachments) {
        if (attachments == null || attachments.isEmpty()) return;
        for (AttachmentInput attachment : attachments) {
            if (attachment != null && attachment.isImage()
                    && attachment.base64Data() != null && !attachment.base64Data().isBlank()) {
                content.addObject().put("type", "image")
                        .put("data", attachment.base64Data())
                        .put("mimeType", attachment.mimeType());
            }
        }
    }

    /**
     * A pi-ai user message: string content, or pi-ai image and text parts when the turn
     * carries attachments, which stay in history the way the other HTTP routes keep theirs.
     */
    private ObjectNode createPiUserMessage(String userMessage, List<AttachmentInput> attachments) {
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "user");
        if (attachments.isEmpty()) {
            message.put("content", userMessage);
        } else {
            ArrayNode content = message.putArray("content");
            for (AttachmentInput attachment : attachments) {
                if (attachment.isImage()) {
                    content.addObject().put("type", "image")
                            .put("data", attachment.base64Data())
                            .put("mimeType", attachment.mimeType());
                } else {
                    content.addObject().put("type", "text").put("text", attachmentText(attachment));
                }
            }
            if (userMessage != null) {
                content.addObject().put("type", "text").put("text", userMessage);
            }
        }
        message.put("timestamp", System.currentTimeMillis());
        return message;
    }

    private ArrayNode convertToolDefsToPi(ArrayNode toolDefs) {
        ArrayNode tools = objectMapper.createArrayNode();
        for (JsonNode tool : toolDefs) {
            ObjectNode piTool = objectMapper.createObjectNode();
            piTool.put("name", tool.path("name").asText());
            piTool.put("description", tool.path("description").asText());
            JsonNode parameters = tool.path("inputSchema");
            if (parameters == null || parameters.isMissingNode()) {
                ObjectNode empty = objectMapper.createObjectNode();
                empty.put("type", "object");
                empty.set("properties", objectMapper.createObjectNode());
                parameters = empty;
            }
            piTool.set("parameters", parameters);
            tools.add(piTool);
        }
        return tools;
    }

    private void parsePiMessagesStream(
            java.io.InputStream inputStream,
            StreamResult result,
            PiMessagesStreamState state) throws Exception {
        Map<Integer, ResponsesToolCallAccumulator> accumulators = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (isCancelled()) {
                    result.cancelled = true;
                    return;
                }
                String trimmed = line.trim();
                if (!trimmed.startsWith("data:")) continue;
                String data = trimmed.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;

                JsonNode event;
                try {
                    event = objectMapper.readTree(data);
                } catch (Exception ignored) {
                    continue;
                }
                String type = event.path("type").asText("");
                int contentIndex = event.path("contentIndex").asInt(0);
                switch (type) {
                    case "text_start" ->
                            piContentBlock(state, contentIndex, "text", "text");
                    case "text_delta" -> {
                        String delta = event.path("delta").asText("");
                        ObjectNode block = piContentBlock(state, contentIndex, "text", "text");
                        block.put("text", block.path("text").asText("") + delta);
                        if (!delta.isEmpty()) {
                            printStreamingChunk(delta);
                            result.text += delta;
                        }
                    }
                    case "text_end" -> {
                        ObjectNode block = piContentBlock(state, contentIndex, "text", "text");
                        String content = event.path("content").asText(block.path("text").asText(""));
                        block.put("text", content);
                        String signature = event.path("contentSignature").asText(null);
                        if (signature != null) block.put("textSignature", signature);
                        if (result.text.isEmpty() && !content.isEmpty()) {
                            printStreamingChunk(content);
                            result.text = content;
                        }
                    }
                    case "thinking_start" ->
                            piContentBlock(state, contentIndex, "thinking", "thinking");
                    case "thinking_delta" -> {
                        String delta = event.path("delta").asText("");
                        ObjectNode block = piContentBlock(state, contentIndex, "thinking", "thinking");
                        block.put("thinking", block.path("thinking").asText("") + delta);
                        if (!delta.isEmpty()) {
                            // Pi reasoning stream — transcript-only.
                            printThinkingChunk(delta);
                        }
                    }
                    case "thinking_end" -> {
                        ObjectNode block = piContentBlock(state, contentIndex, "thinking", "thinking");
                        block.put("thinking",
                                event.path("content").asText(block.path("thinking").asText("")));
                        String signature = event.path("contentSignature").asText(null);
                        if (signature != null) block.put("thinkingSignature", signature);
                        if (event.has("redacted")) block.put("redacted", event.path("redacted").asBoolean());
                    }
                    case "toolcall_start" -> {
                        ResponsesToolCallAccumulator accumulator =
                                accumulators.computeIfAbsent(
                                        contentIndex, ignored -> new ResponsesToolCallAccumulator());
                        accumulator.callId = event.path("id").asText(null);
                        accumulator.name = event.path("toolName").asText(null);
                    }
                    case "toolcall_delta" -> {
                        String argumentsDelta = event.path("delta").asText("");
                        accumulators.computeIfAbsent(
                                        contentIndex, ignored -> new ResponsesToolCallAccumulator())
                                .arguments.append(argumentsDelta);
                        reportToolInputDelta(argumentsDelta);
                    }
                    case "toolcall_end" -> {
                        JsonNode toolCall = event.path("toolCall");
                        ResponsesToolCallAccumulator accumulator =
                                accumulators.computeIfAbsent(
                                        contentIndex, ignored -> new ResponsesToolCallAccumulator());
                        accumulator.callId = toolCall.path("id").asText(accumulator.callId);
                        accumulator.name = toolCall.path("name").asText(accumulator.name);
                        JsonNode arguments = toolCall.path("arguments");
                        if (!arguments.isMissingNode()) {
                            accumulator.arguments.setLength(0);
                            accumulator.arguments.append(objectMapper.writeValueAsString(arguments));
                        }
                        if (toolCall.isObject()) {
                            ObjectNode block = toolCall.deepCopy();
                            block.put("type", "toolCall");
                            state.contentBlocks.put(contentIndex, block);
                        }
                    }
                    case "done" -> {
                        state.terminal = true;
                        readPiUsage(event.path("usage"), result);
                    }
                    case "error" -> {
                        state.terminal = true;
                        state.failed = true;
                        readPiUsage(event.path("usage"), result);
                        appendProtocolError(
                                result, event.path("errorMessage").asText("Radius request failed"));
                    }
                    default -> {
                        // The start event carries no content.
                    }
                }
            }
        }

        for (Map.Entry<Integer, ResponsesToolCallAccumulator> entry : accumulators.entrySet()) {
            ResponsesToolCallAccumulator accumulator = entry.getValue();
            if (accumulator.name == null || accumulator.name.isBlank()) continue;
            ToolCallOutput toolCall = new ToolCallOutput();
            toolCall.id = accumulator.callId == null || accumulator.callId.isBlank()
                    ? "call_" + result.toolCalls.size()
                    : accumulator.callId;
            toolCall.name = accumulator.name;
            toolCall.arguments = parseToolArguments(accumulator.arguments.toString());
            result.toolCalls.add(toolCall);
            state.contentBlocks.computeIfAbsent(entry.getKey(), ignored -> {
                ObjectNode block = objectMapper.createObjectNode();
                block.put("type", "toolCall");
                block.put("id", toolCall.id);
                block.put("name", toolCall.name);
                block.set("arguments", toolCall.arguments);
                return block;
            });
        }
        if (!state.terminal && !state.failed && !result.cancelled) {
            state.failed = true;
            appendProtocolError(result, "Radius stream ended without a terminal event");
        }
    }

    private ObjectNode piContentBlock(
            PiMessagesStreamState state,
            int contentIndex,
            String type,
            String valueField) {
        return state.contentBlocks.computeIfAbsent(contentIndex, ignored -> {
            ObjectNode block = objectMapper.createObjectNode();
            block.put("type", type);
            block.put(valueField, "");
            return block;
        });
    }

    private void readPiUsage(JsonNode usage, StreamResult result) {
        if (usage == null || !usage.isObject()) return;
        // Pi has already normalized ordinary input separately from cache usage.
        result.inputTokens = usageCount(usage, "input", result.inputTokens);
        result.outputTokens = usageCount(usage, "output", result.outputTokens);
        result.cacheReadTokens = usageCount(usage, "cacheRead", result.cacheReadTokens);
        result.cacheCreationTokens = usageCount(usage, "cacheWrite", result.cacheCreationTokens);
    }

    private void appendPiMessagesHistory(
            String userMessage,
            List<AttachmentInput> attachments,
            String effectiveModel,
            StreamResult result,
            PiMessagesStreamState state) {
        if (userMessage != null || !attachments.isEmpty()) {
            conversationHistory.add(createPiUserMessage(userMessage, attachments));
        }
        if (result.text.isEmpty() && result.toolCalls.isEmpty() && state.contentBlocks.isEmpty()) return;

        ObjectNode assistant = objectMapper.createObjectNode();
        assistant.put("role", "assistant");
        ArrayNode content = objectMapper.createArrayNode();
        state.contentBlocks.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> content.add(entry.getValue()));
        boolean hasText = state.contentBlocks.values().stream()
                .anyMatch(block -> "text".equals(block.path("type").asText()));
        boolean hasToolCall = state.contentBlocks.values().stream()
                .anyMatch(block -> "toolCall".equals(block.path("type").asText()));
        if (!hasText && !result.text.isEmpty()) {
            ObjectNode text = objectMapper.createObjectNode();
            text.put("type", "text");
            text.put("text", result.text);
            content.add(text);
        }
        if (!hasToolCall) {
            for (ToolCallOutput toolCall : result.toolCalls) {
                ObjectNode call = objectMapper.createObjectNode();
                call.put("type", "toolCall");
                call.put("id", toolCall.id);
                call.put("name", toolCall.name);
                call.set("arguments", toolCall.arguments);
                content.add(call);
            }
        }
        assistant.set("content", content);
        assistant.put("api", "pi-messages");
        assistant.put("provider", config.getProvider());
        assistant.put("model", effectiveModel);
        ObjectNode usage = objectMapper.createObjectNode();
        usage.put("input", result.inputTokens);
        usage.put("output", result.outputTokens);
        usage.put("cacheRead", result.cacheReadTokens);
        usage.put("cacheWrite", result.cacheCreationTokens);
        usage.put("totalTokens", result.inputTokens + result.outputTokens
                + result.cacheReadTokens + result.cacheCreationTokens);
        ObjectNode cost = objectMapper.createObjectNode();
        cost.put("input", 0);
        cost.put("output", 0);
        cost.put("cacheRead", 0);
        cost.put("cacheWrite", 0);
        cost.put("total", 0);
        usage.set("cost", cost);
        assistant.set("usage", usage);
        assistant.put("stopReason", result.toolCalls.isEmpty() ? "stop" : "toolUse");
        assistant.put("timestamp", System.currentTimeMillis());
        conversationHistory.add(assistant);
    }

    private void appendProtocolError(StreamResult result, String message) {
        appendProtocolError(result, message, message);
    }

    private void appendProtocolError(
            StreamResult result, String message, String classificationDetail) {
        // Capture actual provider output before classification adds any diagnostic text.
        if (!result.failed) result.responseStarted |= !result.text.isEmpty() || !result.toolCalls.isEmpty();
        if (recordKnownProviderFailure(result, 0, classificationDetail)) return;
        result.failed = true;
        String formatted = "[Error: " + message + "]";
        if (isContextOverflowFailure(0, classificationDetail)) {
            appendProviderFailure(result, 0, classificationDetail, formatted, true);
            return;
        }
        // Typed error envelopes can carry the real signal in their type/code rather
        // than the human message, so classify against both.
        String classificationText = classificationDetail == null || classificationDetail.isBlank()
                ? message : message + " " + classificationDetail;
        if (connectivityPolicy().isRetryableFailure(new IOException(classificationText))) {
            result.retryableConnectivityFailure = true;
            result.connectivityFailure = message;
            result.connectivityFinalMessage = formatted;
            return;
        }
        appendProviderFailure(result, 0, classificationDetail, formatted, true);
    }

    private JsonNode parseToolArguments(String raw) {
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode parsed = objectMapper.readTree(raw);
            return parsed == null ? objectMapper.createObjectNode() : parsed;
        } catch (Exception ignored) {
            return objectMapper.createObjectNode();
        }
    }

    private String appendPath(String baseUrl, String path) {
        String normalized = trimTrailingSlashes(baseUrl);
        return normalized.endsWith(path) ? normalized : normalized + path;
    }

    private String trimTrailingSlashes(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Provider base URL is missing");
        }
        return value.trim().replaceAll("/+$", "");
    }

    // ========================================================================
    // Kompile first-party serving subprocess
    // ========================================================================

    /**
     * Send canonical structured chat requests to the private loopback endpoint
     * owned by the first-party {@code ServingSubprocessMain} child.
     */
    private StreamResult streamKompileServing(
            String userMessage,
            String systemPrompt,
            ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults,
            List<AttachmentInput> attachments) {
        StreamResult result = new StreamResult();
        try {
            if (isCancelled()) {
                result.cancelled = true;
                return result;
            }
            long turnImages = attachments.stream().filter(AttachmentInput::isImage).count();
            if (turnImages > StructuredChatLanguageModel.MAX_INLINE_IMAGES_PER_REQUEST) {
                return attachmentFailure("Local serving accepts at most "
                        + StructuredChatLanguageModel.MAX_INLINE_IMAGES_PER_REQUEST
                        + " images per turn; this turn attaches " + turnImages);
            }
            ObjectNode request = objectMapper.createObjectNode();
            ObjectNode structured = request.putObject("request");
            ArrayNode baseMessages = buildKompileServingMessages(
                    userMessage, systemPrompt, toolResults, attachments);
            structured.set("messages", baseMessages.deepCopy());
            ArrayNode tools = buildKompileServingTools(toolDefs);
            structured.set("tools", tools);
            structured.put("addGenerationPrompt", true);
            structured.put("toolDefinitionFormat", "STANDARD");
            structured.put("toolCallFormat", "MODEL");
            structured.put("toolChoice", tools.isEmpty() ? "NONE" : "AUTO");
            // The thinking level rides as chat-template arguments the model's own template
            // declares (enable_thinking / reasoning_effort); the engine renders them as given.
            if (config.isKompilePeerServing()) {
                if (config.getThinking() != null && !config.getThinking().isBlank()) {
                    // Peer models live on the peer host; always forward the choice so
                    // PeerModelHandler resolves templateArguments against the peer's own template.
                    request.put("thinking", config.getThinking().trim());
                }
            } else {
                Map<String, Object> templateArguments = KompileLocalModels.templateArguments(
                        config.getModel(), config.getThinking(), config.getBaseUrl());
                if (!templateArguments.isEmpty()) {
                    structured.set("templateArguments", objectMapper.valueToTree(templateArguments));
                }
            }

            if (wireTemperature != null) {
                request.put("temperature", wireTemperature);
            }
            if (wireTopP != null) {
                request.put("top_p", wireTopP);
            }
            JsonOutputSpec jsonOutput = requestedJsonOutput;
            if (jsonOutput != null) {
                ObjectNode responseFormat = objectMapper.createObjectNode();
                responseFormat.put("type", "json_schema");
                ObjectNode jsonSchemaEnvelope = responseFormat.putObject("json_schema");
                jsonSchemaEnvelope.put("name", jsonOutput.name());
                jsonSchemaEnvelope.put("strict", jsonOutput.strict());
                jsonSchemaEnvelope.set("schema", jsonOutput.schema().deepCopy());
                request.set("response_format", responseFormat);
                request.set("jsonSchema", jsonOutput.schema().deepCopy());
            } else if (wireResponseFormat != null && !wireResponseFormat.isNull()) {
                request.set("response_format", wireResponseFormat.deepCopy());
            }
            recordWirePerformance(request);

            StringBuilder accumulatedReasoning = new StringBuilder();
            String lastRawText = "";
            String lastPayloadContent = "";

            int effectiveMaxOutput = wireMaxOutputTokens > 0
                    ? wireMaxOutputTokens
                    : (config.getMaxOutputTokens() > 0 ? config.getMaxOutputTokens() : KOMPILE_SERVING_MAX_TOKENS);
            for (int continuePass = 0; ; continuePass++) {
                ArrayNode currentMessages = structured.get("messages") instanceof ArrayNode arr
                        ? arr : baseMessages;
                request.put("maxTokens", wireMaxTokens(
                        effectiveMaxOutput,
                        contextWindowTokens, estimateRequestInputTokens(currentMessages, tools)));

                int statusCode;
                String responseBody;
                HttpHeaders responseHeaders = null;
                boolean continuationPass = continuePass > 0;
                // On continuation passes, buffer content deltas until completion so overlap
                // deduplication and "DONE" sentinels never leak into the live stream.
                Consumer<String> contentChunkSink = continuationPass
                        ? ignored -> { } : this::printStreamingChunk;
                LocalIncrementalStreamSink streamSink = new LocalIncrementalStreamSink(
                        this::printThinkingChunk, contentChunkSink, this::isCancelled);
                boolean streamedLive = false;
                AtomicBoolean peerDirectContent = new AtomicBoolean(false);
                AtomicBoolean peerDirectThinking = new AtomicBoolean(false);
                if (config.isKompilePeerServing()) {
                    PeerModelClient.PeerModelSpec spec = PeerModelClient.parseProviderSpec(
                            config.getProvider(), config.getBaseUrl(), config.getModel(),
                            config.getAuthenticationMethod());
                    if (spec == null) {
                        throw new IllegalStateException(
                                "Kompile peer route requires model '<peer>/<model>' (or '<peer>/<provider>/<model>'), "
                                        + "provider 'peer:<peer>/<provider>', or baseUrl 'peer://<peer>' with model set.");
                    }
                    Path kompileHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
                    if (spec.kind() == PeerModelClient.Kind.SUBAGENT) {
                        ObjectNode subReq = objectMapper.createObjectNode();
                        subReq.put("agent", spec.subagentAgent() != null && !spec.subagentAgent().isBlank()
                                ? spec.subagentAgent() : "kompile");
                        String promptText = userMessage != null && !userMessage.isBlank()
                                ? userMessage : "Continue the conversation.";
                        if (systemPrompt != null && !systemPrompt.isBlank()) {
                            promptText = systemPrompt + "\n\n" + promptText;
                        }
                        subReq.put("prompt", promptText);
                        subReq.put("description", "Peer chat via " + spec.qualifiedId());
                        if (spec.modelId() != null && !spec.modelId().isBlank()
                                && !spec.modelId().equals(spec.subagentAgent())) {
                            subReq.put("model", spec.modelId());
                        }
                        if (config.getThinking() != null && !config.getThinking().isBlank()) {
                            subReq.put("thinking", config.getThinking().trim());
                        }
                        PeerModelClient.SubagentRunProxyResponse subResp = PeerModelClient.runPeerSubagentStreaming(
                                kompileHome,
                                workingDirectory,
                                spec.peerName(),
                                subReq,
                                connectivityPolicy().requestTimeout(),
                                chunk -> {
                                    if (!isCancelled() && chunk != null && !chunk.isEmpty()) {
                                        peerDirectContent.set(true);
                                        contentChunkSink.accept(chunk);
                                    }
                                },
                                null);
                        ObjectNode synthBody = objectMapper.createObjectNode();
                        synthBody.put("content", subResp.output() == null ? "" : subResp.output());
                        synthBody.put("finishReason", "stop");
                        statusCode = 200;
                        responseBody = objectMapper.writeValueAsString(synthBody);
                        streamedLive = subResp.streamedLive() || peerDirectContent.get();
                    } else if (spec.kind() == PeerModelClient.Kind.PROVIDER) {
                        PeerModelClient.ChatProxyResponse peerResponse = PeerModelClient.chatStreaming(
                                kompileHome,
                                spec.peerName(),
                                spec.modelId(),
                                spec.remoteProvider(),
                                spec.remoteAuthMethod(),
                                request,
                                connectivityPolicy().requestTimeout(),
                                chunk -> {
                                    if (!isCancelled() && chunk != null && !chunk.isEmpty()) {
                                        peerDirectContent.set(true);
                                        contentChunkSink.accept(chunk);
                                    }
                                },
                                thought -> {
                                    if (!isCancelled() && thought != null && !thought.isEmpty()) {
                                        peerDirectThinking.set(true);
                                        printThinkingChunk(thought);
                                    }
                                });
                        statusCode = peerResponse.statusCode();
                        responseBody = peerResponse.body();
                        streamedLive = peerResponse.streamedLive();
                    } else {
                        PeerModelClient.ChatProxyResponse peerResponse = PeerModelClient.chatStreaming(
                                kompileHome,
                                spec.peerName(),
                                spec.modelId(),
                                request,
                                connectivityPolicy().requestTimeout(),
                                streamSink::accept);
                        statusCode = peerResponse.statusCode();
                        responseBody = peerResponse.body();
                        streamedLive = peerResponse.streamedLive();
                    }
                } else {
                    KompileServingExchange exchange = sendKompileServing(request, streamSink::accept);
                    statusCode = exchange.statusCode();
                    responseBody = exchange.body();
                    responseHeaders = exchange.headers();
                    streamedLive = exchange.streamedLive();
                }

                if (isCancelled() && (responseBody == null || responseBody.isBlank())) {
                    result.cancelled = true;
                    return result;
                }

                if (statusCode != 200) {
                    if (continuationPass && !result.text.isEmpty()) {
                        result.truncatedDetected = false;
                        result.hasMoreOutput = true;
                        break;
                    }
                    String error = extractErrorMessage(responseBody)
                            + (responseHeaders != null ? ProviderResponseFailure.diagnostics(responseBody, responseHeaders) : "");
                    String detail = (config.isKompilePeerServing() ? "Kompile peer serving HTTP " : "Kompile serving HTTP ")
                            + statusCode + ": " + error;
                    if (isContextOverflowFailure(statusCode, responseBody)) {
                        appendProviderFailure(
                                result, statusCode, responseBody,
                                "[Error: " + detail + "]", true);
                        return result;
                    }
                    if (responseHeaders != null && recordHttpConnectivityFailure(
                            result, statusCode, responseHeaders, detail,
                            "[Error: " + detail + "]")) {
                        return result;
                    }
                    appendProtocolError(result, detail);
                    return result;
                }

                JsonNode payload = objectMapper.readTree(responseBody);
                String finishReason = payload.path("finishReason").asText("");
                String errorKind = payload.path("errorKind").asText("");
                if (finishReason.toLowerCase(Locale.ROOT).startsWith("error")
                        || "CONTEXT_LENGTH_EXCEEDED".equalsIgnoreCase(errorKind)) {
                    boolean overflow = "CONTEXT_LENGTH_EXCEEDED".equalsIgnoreCase(errorKind)
                            || isContextOverflowFailure(statusCode, finishReason)
                            || isContextOverflowFailure(statusCode, responseBody);
                    if (continuationPass && !result.text.isEmpty()) {
                        // Continuation pass ran out of room or errored after valid partial output:
                        // preserve the merged output generated so far and flag more output available.
                        result.truncatedDetected = false;
                        result.hasMoreOutput = true;
                        break;
                    }
                    if (overflow) {
                        String detail = finishReason.isBlank() ? extractErrorMessage(responseBody) : finishReason;
                        appendProviderFailure(
                                result, 400, responseBody,
                                "[Error: " + detail + "]", true, FailureKind.CONTEXT_OVERFLOW);
                        return result;
                    }
                    appendProtocolError(result, finishReason);
                    return result;
                }
                if ("cancelled".equalsIgnoreCase(finishReason)) {
                    result.cancelled = true;
                }
                boolean hitLength = "length".equalsIgnoreCase(finishReason)
                        || "max_tokens".equalsIgnoreCase(finishReason)
                        || "model_context_window_exceeded".equalsIgnoreCase(finishReason);

                long promptTokens = Math.max(0L, payload.path("promptTokens").asLong(0L));
                long completionTokens = Math.max(0L, payload.path("completionTokens").asLong(0L));
                if (promptTokens > 0L) {
                    result.inputTokens += promptTokens;
                    result.lastRequestInputTokens = promptTokens;
                    ProviderActivityListener listener = providerActivityListener;
                    if (listener != null) {
                        listener.onContextUsage(promptTokens);
                    }
                }
                if (completionTokens > 0L) {
                    result.outputTokens += completionTokens;
                }
                long cacheRead = Math.max(0L, payload.path("cacheReadTokens").asLong(0L));
                long cacheCreation = Math.max(0L, payload.path("cacheCreationTokens").asLong(0L));
                long reasoningToks = Math.max(0L, payload.path("reasoningTokens").asLong(0L));
                if (cacheRead > 0L) result.cacheReadTokens += cacheRead;
                if (cacheCreation > 0L) result.cacheCreationTokens += cacheCreation;
                if (reasoningToks > 0L) result.reasoningTokens += reasoningToks;
                if (payload.hasNonNull("vendorCostUsd") && payload.path("vendorCostUsd").isNumber()) {
                    double cost = payload.path("vendorCostUsd").asDouble(-1.0);
                    if (cost >= 0.0) {
                        result.vendorCostUsd = result.vendorCostUsd >= 0.0 ? result.vendorCostUsd + cost : cost;
                    }
                }
                if (payload.hasNonNull("billingSource") && !payload.path("billingSource").asText("").isBlank()) {
                    result.billingSource = payload.path("billingSource").asText();
                }

                String rawText = payload.path("rawText").asText("");
                String reasoning = payload.path("reasoningContent").asText("");
                String payloadContent = payload.path("content").asText("");
                lastRawText = rawText;
                lastPayloadContent = payloadContent;
                if (!reasoning.isEmpty()) {
                    if (accumulatedReasoning.length() > 0) accumulatedReasoning.append("\n");
                    accumulatedReasoning.append(reasoning);
                }

                List<ToolCallOutput> passToolCalls = new ArrayList<>();
                JsonNode encodedCalls = payload.path("toolCalls");
                if (encodedCalls.isArray()) {
                    for (JsonNode call : encodedCalls) {
                        String name = call.path("name").asText("");
                        if (name.isBlank()) continue;
                        ToolCallOutput output = new ToolCallOutput();
                        output.id = call.path("id").asText("");
                        if (output.id.isBlank()) {
                            output.id = "call_" + (result.toolCalls.size() + passToolCalls.size());
                        }
                        output.name = name;
                        JsonNode arguments = call.path("arguments");
                        output.arguments = arguments.isObject()
                                ? arguments.deepCopy() : objectMapper.createObjectNode();
                        passToolCalls.add(output);
                    }
                }
                result.toolCalls.addAll(passToolCalls);

                String passText = payloadContent;
                if (passText.isBlank() && passToolCalls.isEmpty() && !rawText.isBlank() && reasoning.isEmpty()) {
                    passText = rawText;
                }

                if (!continuationPass) {
                    result.text = passText;
                    // Rescue last: only fires when the serving child returned no native
                    // tool calls and the text echoed the replayed "[Tool call ...]" shape.
                    result.toolCalls.addAll(rescueTextEncodedToolCalls(result, toolDefs));
                    if (streamedLive) {
                        streamSink.flushTail();
                        if (!isCancelled()) {
                            if (!reasoning.isEmpty() && !streamSink.emittedThinking() && !peerDirectThinking.get()) {
                                printThinkingChunk(reasoning);
                            }
                            if (!result.text.isEmpty() && !streamSink.emittedContent() && !peerDirectContent.get()) {
                                printStreamingChunk(result.text);
                            }
                        } else {
                            result.cancelled = true;
                        }
                    } else {
                        if (!reasoning.isEmpty() && !isCancelled()) {
                            printThinkingChunk(reasoning);
                        }
                        if (!result.text.isEmpty() && !isCancelled()) {
                            printStreamingChunk(result.text);
                        } else if (isCancelled()) {
                            result.cancelled = true;
                        }
                    }
                } else {
                    if (streamedLive) {
                        streamSink.flushTail();
                    }
                    if (!reasoning.isEmpty() && !isCancelled() && (!streamedLive || !streamSink.emittedThinking())) {
                        printThinkingChunk(reasoning);
                    }
                    String mergedDelta = mergeContinuationSegment(result.text, passText);
                    if (!mergedDelta.isEmpty() && !isCancelled()) {
                        result.text += mergedDelta;
                        printStreamingChunk(mergedDelta);
                    } else if (isCancelled()) {
                        result.cancelled = true;
                    }
                    // Stop if continuation produced no new text (e.g. DONE or empty).
                    if (mergedDelta.isEmpty()) {
                        hitLength = false;
                    }
                }

                result.responseStarted |= !result.text.isEmpty() || !result.toolCalls.isEmpty();
                if (!result.cancelled && !result.failed) {
                    result.terminalEventSeen = true;
                }

                if (hitLength && !result.cancelled && !result.failed
                        && result.toolCalls.isEmpty() && !result.text.isBlank()) {
                    if (requestedJsonOutput != null) {
                        // Never append prose continuation prompts onto strict JSON schema output.
                        result.truncatedDetected = true;
                        result.hasMoreOutput = true;
                        break;
                    }
                    if (continuePass < LOCAL_LENGTH_CUTOFF_RESUME_ATTEMPTS) {
                        ArrayNode resumeMessages = baseMessages.deepCopy();
                        ObjectNode partialAssistant = resumeMessages.addObject();
                        partialAssistant.put("role", "assistant");
                        partialAssistant.put("content", result.text);
                        ObjectNode continueMsg = resumeMessages.addObject();
                        continueMsg.put("role", "user");
                        continueMsg.put("content", LENGTH_CUTOFF_CONTINUE_PROMPT);
                        long nextEstimate = estimateRequestInputTokens(resumeMessages, tools);
                        if (contextWindowTokens <= 0 || nextEstimate + 64L < contextWindowTokens) {
                            emitConnectivityEvent(new ConnectivityEvent(
                                    config.getProvider(), continuePass + 1,
                                    LOCAL_LENGTH_CUTOFF_RESUME_ATTEMPTS, Duration.ZERO,
                                    "local model hit output length limit; continuing automatically"));
                            structured.set("messages", resumeMessages);
                            continue;
                        }
                    }
                    // Auto-continuation budget or context room exhausted: preserve merged output
                    // and advertise that more output is available for an explicit continue.
                    result.truncatedDetected = false;
                    result.hasMoreOutput = true;
                    break;
                }

                result.truncatedDetected = false;
                result.hasMoreOutput = false;
                break;
            }

            if (!result.cancelled && !result.failed) {
                appendKompileToolResultHistory(toolResults);
                if (userMessage != null || !attachments.isEmpty()) {
                    conversationHistory.add(kompileServingUserMessage(userMessage, attachments));
                }
                String reasoning = accumulatedReasoning.toString();
                boolean rescued = !result.toolCalls.isEmpty()
                        && !lastPayloadContent.equals(result.text);
                if (!lastRawText.isBlank() || !result.text.isBlank() || !result.toolCalls.isEmpty()) {
                    ObjectNode assistant = objectMapper.createObjectNode();
                    assistant.put("role", "assistant");
                    // Keep cleaned content when structured reasoning/tool calls, multi-segment
                    // continuations, or recipient framing were parsed, so chat_template.jinja does
                    // not escape and double-wrap control tokens on replay.
                    boolean hasRecipientFraming = lastRawText.contains("<|message|>")
                            || lastRawText.contains("<|eom|>")
                            || lastRawText.contains("<|eot|>")
                            || lastRawText.contains("<|start|>")
                            || lastRawText.contains("<|channel>")
                            || lastRawText.contains("<channel|>")
                            || lastRawText.contains("<|tool_call>");
                    boolean useCleanedContent = rescued || lastRawText.isBlank()
                            || !reasoning.isEmpty() || !result.toolCalls.isEmpty()
                            || hasRecipientFraming
                            || !result.text.equals(lastPayloadContent);
                    assistant.put("content", useCleanedContent ? result.text : lastRawText);
                    if (!reasoning.isEmpty()) {
                        assistant.put("reasoning_content", reasoning);
                    }
                    if (!result.toolCalls.isEmpty()) {
                        ArrayNode calls = assistant.putArray("tool_calls");
                        for (ToolCallOutput call : result.toolCalls) {
                            ObjectNode encoded = calls.addObject();
                            encoded.put("id", call.id);
                            encoded.put("name", call.name);
                            encoded.set("arguments", call.arguments);
                        }
                    }
                    conversationHistory.add(assistant);
                }
            }
        } catch (Exception e) {
            recordStreamFailure(result, e, "[Kompile serving error: ");
            if (!result.retryableConnectivityFailure && !result.cancelled) {
                printStreamingChunk(result.text);
            }
        }
        return result;
    }

    private record KompileServingExchange(
            int statusCode, String body, HttpHeaders headers, boolean streamedLive) {}

    private KompileServingExchange sendKompileServing(
            ObjectNode request, Consumer<String> deltaConsumer) throws Exception {
        java.util.function.Consumer<ai.kompile.cli.main.chat.KompileLocalServingBootstrap.StartupProgress> startupProgress =
                this.statusConsumer == null ? null : progress -> emitStatus(
                        progress.phase(), progress.message(), progress.modelId(),
                        progress.detail(), progress.elapsedMs());
        LocalServingRuntimePool.Binding binding = config.getLocalServingBinding();
        int startupTimeoutSec = config.getLocalServingStartupTimeoutSeconds() > 0
                ? config.getLocalServingStartupTimeoutSeconds() : 180;
        if (binding == null) {
            String explicitUrl = config.getBaseUrl();
            if (explicitUrl != null && !explicitUrl.isBlank()) {
                try {
                    return sendKompileServing(explicitUrl, request, deltaConsumer);
                } catch (java.net.ConnectException disconnected) {
                    // A managed persistent local server may have exited after idle timeout or
                    // crashed between tool rounds; transparently re-acquire and retry once.
                    if (!config.isLocalServingManagedUrl()
                            || !ai.kompile.cli.main.models.LocalModelManagerService.isPersistentServingEnabled()) {
                        throw disconnected;
                    }
                    URI fresh = ai.kompile.cli.main.models.LocalModelManagerService.ensureWarmServer(
                            KompileHome.homeDirectory().toPath(), config, startupTimeoutSec, startupProgress);
                    config.setManagedLocalServingUrl(fresh.toString());
                    return sendKompileServing(fresh.toString(), request, deltaConsumer);
                }
            }
            // No binding or URL yet (e.g. mid-session switch onto kompile-local or a direct
            // headless caller): reuse or start a persistent local server when enabled, otherwise
            // acquire from the in-process LocalServingRuntimePool and attach the binding.
            Path kompileHome = KompileHome.homeDirectory().toPath();
            if (ai.kompile.cli.main.models.LocalModelManagerService.isPersistentServingEnabled()) {
                URI endpoint = ai.kompile.cli.main.models.LocalModelManagerService.ensureWarmServer(
                        kompileHome, config, startupTimeoutSec, startupProgress);
                config.setManagedLocalServingUrl(endpoint.toString());
                return sendKompileServing(endpoint.toString(), request, deltaConsumer);
            }
            URI running = ai.kompile.cli.main.models.LocalModelManagerService.resolveRunningEndpoint(
                    kompileHome, config);
            if (running != null) {
                config.setManagedLocalServingUrl(running.toString());
                return sendKompileServing(running.toString(), request, deltaConsumer);
            }
            try (LocalServingRuntimePool.Lease runtime =
                         LocalServingRuntimePool.acquire(config, startupTimeoutSec, startupProgress)) {
                runtime.applyTo(config);
                synchronized (runtime.coordinationLock()) {
                    return sendKompileServing(runtime.baseUrl().toString(), request, deltaConsumer);
                }
            }
        }
        try (LocalServingRuntimePool.Lease runtime = binding.acquire()) {
            String liveUrl = runtime.baseUrl().toString();
            if (!liveUrl.equals(config.getBaseUrl())) {
                // An idle-evicted child restarts on a new port. Point the config at it so
                // the model-limits and image-support probe reads the running child. Only
                // the URL changes: the model and the binding stay as they are.
                config.setBaseUrl(liveUrl);
            }
            synchronized (runtime.coordinationLock()) {
                return sendKompileServing(liveUrl, request, deltaConsumer);
            }
        }
    }

    private KompileServingExchange sendKompileServing(
            String baseUrl, ObjectNode request, Consumer<String> deltaConsumer)
            throws IOException, InterruptedException {
        // Startup or another request may have occupied the runtime since the initial check.
        if (isCancelled()) throw new InterruptedException("Local serving request cancelled");
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("Kompile serving subprocess endpoint was not prepared");
        }
        String payloadJson = objectMapper.writeValueAsString(request);
        String modelName = config != null && config.getModel() != null && !config.getModel().isBlank()
                ? config.getModel()
                : "kompile-local";
        long startedMs = System.currentTimeMillis();
        ScheduledExecutorService statusPoller = null;
        if (this.statusConsumer != null) {
            emitStatus("evaluating", "Generating response with " + modelName + "...",
                    modelName, "Evaluating prompt on local model", 0L);
            statusPoller = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "kompile-local-status-poller");
                t.setDaemon(true);
                return t;
            });
            statusPoller.scheduleAtFixedRate(() -> {
                if (isCancelled()) return;
                pollLocalServingInferenceStatus(baseUrl, modelName, startedMs);
            }, 1_500L, 1_500L, TimeUnit.MILLISECONDS);
        }
        try {
            if (deltaConsumer != null) {
                KompileServingExchange streamed = tryKompileServingStream(
                        baseUrl, payloadJson, deltaConsumer, statusPoller);
                if (streamed != null) {
                    return streamed;
                }
            }
            HttpRequest httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(appendPath(baseUrl, "/api/llm/chat")))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payloadJson))
                    .timeout(connectivityPolicy().requestTimeout())
                    .build();
            HttpResponse<String> response = httpClient().send(httpRequest, HttpResponse.BodyHandlers.ofString());
            return new KompileServingExchange(
                    response.statusCode(), response.body(), response.headers(), false);
        } finally {
            if (statusPoller != null) {
                statusPoller.shutdownNow();
                clearStatus();
            }
        }
    }

    private KompileServingExchange tryKompileServingStream(
            String baseUrl,
            String payloadJson,
            Consumer<String> deltaConsumer,
            ScheduledExecutorService statusPoller)
            throws IOException, InterruptedException {
        HttpRequest streamReq = HttpRequest.newBuilder()
                .uri(URI.create(appendPath(baseUrl, "/api/llm/chat/stream")))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(payloadJson))
                .timeout(connectivityPolicy().requestTimeout())
                .build();
        HttpResponse<InputStream> response =
                httpClient().send(streamReq, HttpResponse.BodyHandlers.ofInputStream());
        int status = response.statusCode();
        if (status == 404 || status == 405) {
            try (InputStream ignored = response.body()) {
                // Older serving binary without /api/llm/chat/stream — fall back to /api/llm/chat.
            }
            return null;
        }
        String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
        if (status != 200 || !contentType.startsWith("text/event-stream")) {
            try (InputStream bodyStream = response.body()) {
                String body = bodyStream == null
                        ? "" : new String(bodyStream.readAllBytes(), StandardCharsets.UTF_8);
                return new KompileServingExchange(status, body, response.headers(), false);
            }
        }

        String donePayload = "";
        boolean receivedAnyDelta = false;
        boolean cancelSent = false;
        try (InputStream in = response.body();
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String eventType = "";
            String line;
            while ((line = reader.readLine()) != null) {
                if (isCancelled()) {
                    if (!cancelSent) {
                        cancelSent = true;
                        sendLocalServingCancelAsync(baseUrl);
                    }
                    break;
                }
                if (line.isEmpty()) {
                    eventType = "";
                    continue;
                }
                if (line.startsWith("event:")) {
                    eventType = line.substring("event:".length()).trim();
                } else if (line.startsWith("data:")) {
                    String data = line.substring("data:".length()).trim();
                    if ("delta".equals(eventType)) {
                        if (!receivedAnyDelta) {
                            receivedAnyDelta = true;
                            if (statusPoller != null) {
                                statusPoller.shutdownNow();
                                clearStatus();
                            }
                        }
                        JsonNode node = objectMapper.readTree(data);
                        String text = node.path("text").asText("");
                        if (!text.isEmpty()) {
                            deltaConsumer.accept(text);
                        }
                    } else if ("done".equals(eventType)) {
                        donePayload = data;
                    }
                }
            }
        }
        return new KompileServingExchange(200, donePayload, response.headers(), receivedAnyDelta);
    }

    private void sendLocalServingCancelAsync(String baseUrl) {
        try {
            HttpRequest cancelReq = HttpRequest.newBuilder()
                    .uri(URI.create(appendPath(baseUrl, "/api/llm/cancel")))
                    .timeout(Duration.ofSeconds(1))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            httpClient().sendAsync(cancelReq, HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignored) {
            // Best-effort cancellation signal.
        }
    }

    /**
     * Incremental parser for local serving raw-text deltas: routes {@code <think>...</think>} and
     * Meta Muse Glimmer {@code to=self<|message|>...<|eom|>} blocks to thinking output, streams
     * visible answer/commentary deltas immediately without leaking control tokens, holds back
     * partial tag prefixes, and suppresses raw native/XML/ATEM tool-call payloads.
     */
    static final class LocalIncrementalStreamSink {
        private static final String THINK_OPEN = "<think>";
        private static final String THINK_CLOSE = "</think>";
        private static final String THOUGHT_OPEN = "<thought>";
        private static final String THOUGHT_CLOSE = "</thought>";
        private static final String GEMMA_THOUGHT_OPEN = "<|channel>thought";
        private static final String GEMMA_CHANNEL_CLOSE = "<channel|>";
        private static final String MUSE_START = "<|start|>";
        private static final String MUSE_MESSAGE = "<|message|>";
        private static final String MUSE_EOM = "<|eom|>";
        private static final String MUSE_EOT = "<|eot|>";
        private static final String ATEM_START = "<atem:function_calls>";
        private static final String TEXT_TOOL_CALL_MARKER = "[Tool call ";
        private static final List<String> TOOL_MARKERS = List.of(
                "<tool_call>", "<|tool_call>", "<|tool_call_start|>", "<|call:", ATEM_START,
                TEXT_TOOL_CALL_MARKER);
        private static final List<String> MUSE_PROSE_TOOL_MARKERS = List.of(
                ATEM_START, TEXT_TOOL_CALL_MARKER);
        private static final List<String> MUSE_BODY_BOUNDARIES = List.of(
                MUSE_EOM, MUSE_EOT, MUSE_START);
        private static final Pattern MUSE_HEADER = Pattern.compile(
                "^(?:(?:<\\|start\\|>\\s*)?assistant\\s+)?to=([^\\s<]+)\\s*<\\|message\\|>");
        private static final Pattern MUSE_LEADING_BARE_EQUALS_HEADER = Pattern.compile(
                "^=([^\\s<]+)\\s*<\\|message\\|>");
        private static final int MAX_HEADER_LOOKAHEAD = 160;

        private enum MuseState {
            NONE,
            HEADER,
            SELF,
            PROSE,
            TOOL
        }

        private final Consumer<String> thinkingOut;
        private final Consumer<String> contentOut;
        private final BooleanSupplier cancelled;
        private final StringBuilder pending = new StringBuilder();
        private boolean atStreamStart = true;
        private boolean inThink = false;
        private String activeThinkClose = THINK_CLOSE;
        private boolean stripLeadingThinkNewline = false;
        private boolean suppressToolText = false;
        private boolean emittedThinking = false;
        private boolean emittedContent = false;
        private MuseState museState = MuseState.NONE;
        private boolean pendingProseSeparator = false;
        private boolean proseEmittedInCurrentBlock = false;
        private boolean pendingThinkingSeparator = false;
        private boolean thinkingEmittedInCurrentBlock = false;

        LocalIncrementalStreamSink(
                Consumer<String> thinkingOut,
                Consumer<String> contentOut,
                BooleanSupplier cancelled) {
            this.thinkingOut = thinkingOut;
            this.contentOut = contentOut;
            this.cancelled = cancelled;
        }

        void accept(String delta) {
            if (delta == null || delta.isEmpty() || suppressToolText || cancelled.getAsBoolean()) {
                return;
            }
            pending.append(delta);
            drain(false);
        }

        void flushTail() {
            if (suppressToolText || cancelled.getAsBoolean()) {
                pending.setLength(0);
                return;
            }
            drain(true);
        }

        boolean emittedThinking() {
            return emittedThinking;
        }

        boolean emittedContent() {
            return emittedContent;
        }

        private void drain(boolean flushAll) {
            while (!pending.isEmpty() && !suppressToolText && !cancelled.getAsBoolean()) {
                if (museState != MuseState.NONE) {
                    if (!drainMuse(flushAll)) {
                        break;
                    }
                    continue;
                }
                String buf = pending.toString();
                if (atStreamStart && !inThink) {
                    int probe = probeMuseLeadingHeader(buf, flushAll);
                    if (probe < 0) {
                        break; // Hold back while checking for leading Muse header.
                    }
                    if (probe > 0) {
                        // Entered Muse mode and consumed leading header.
                        atStreamStart = false;
                        continue;
                    }
                    atStreamStart = false;
                }
                if (inThink) {
                    if (stripLeadingThinkNewline) {
                        if (buf.startsWith("\r\n")) {
                            pending.delete(0, 2);
                            stripLeadingThinkNewline = false;
                            continue;
                        }
                        if (buf.startsWith("\n")) {
                            pending.delete(0, 1);
                            stripLeadingThinkNewline = false;
                            continue;
                        }
                        if (buf.equals("\r") && !flushAll) {
                            break;
                        }
                        stripLeadingThinkNewline = false;
                    }
                    int closeIdx = buf.indexOf(activeThinkClose);
                    if (closeIdx >= 0) {
                        emitThinking(buf.substring(0, closeIdx));
                        pending.delete(0, closeIdx + activeThinkClose.length());
                        inThink = false;
                        activeThinkClose = THINK_CLOSE;
                        continue;
                    }
                    int keep = flushAll ? 0 : partialSuffixOverlap(buf, activeThinkClose);
                    int emitLen = buf.length() - keep;
                    if (emitLen > 0) {
                        emitThinking(buf.substring(0, emitLen));
                        pending.delete(0, emitLen);
                    }
                    break;
                } else {
                    int thinkIdx = buf.indexOf(THINK_OPEN);
                    int thoughtIdx = buf.indexOf(THOUGHT_OPEN);
                    int gemmaIdx = buf.indexOf(GEMMA_THOUGHT_OPEN);
                    int openIdx = -1;
                    String openTag = null;
                    String closeTag = THINK_CLOSE;
                    boolean stripNewline = false;
                    if (thinkIdx >= 0) {
                        openIdx = thinkIdx;
                        openTag = THINK_OPEN;
                        closeTag = THINK_CLOSE;
                        stripNewline = false;
                    }
                    if (thoughtIdx >= 0 && (openIdx < 0 || thoughtIdx < openIdx)) {
                        openIdx = thoughtIdx;
                        openTag = THOUGHT_OPEN;
                        closeTag = THOUGHT_CLOSE;
                        stripNewline = false;
                    }
                    if (gemmaIdx >= 0 && (openIdx < 0 || gemmaIdx < openIdx)) {
                        openIdx = gemmaIdx;
                        openTag = GEMMA_THOUGHT_OPEN;
                        closeTag = GEMMA_CHANNEL_CLOSE;
                        stripNewline = true;
                    }
                    int toolIdx = earliestMarker(buf, TOOL_MARKERS);
                    if (openIdx >= 0 && (toolIdx < 0 || openIdx < toolIdx)) {
                        emitContent(buf.substring(0, openIdx));
                        pending.delete(0, openIdx + openTag.length());
                        inThink = true;
                        activeThinkClose = closeTag;
                        stripLeadingThinkNewline = stripNewline;
                        continue;
                    }
                    if (toolIdx >= 0) {
                        emitContent(buf.substring(0, toolIdx));
                        pending.setLength(0);
                        suppressToolText = true;
                        break;
                    }
                    int keep = flushAll ? 0 : maxPartialOverlap(buf);
                    int emitLen = buf.length() - keep;
                    if (emitLen > 0) {
                        emitContent(buf.substring(0, emitLen));
                        pending.delete(0, emitLen);
                    }
                    break;
                }
            }
        }

        /**
         * Inspect the start of the stream for a Muse-Glimmer recipient header
         * ({@code [whitespace][<|start|>assistant ]to=<recipient><|message|>}).
         * Returns {@code 1} if Muse mode was entered (header consumed), {@code -1} to wait for
         * more tokens, or {@code 0} when this stream is definitely not Muse-framed.
         */
        private int probeMuseLeadingHeader(String buf, boolean flushAll) {
            int ws = 0;
            while (ws < buf.length() && Character.isWhitespace(buf.charAt(ws))) {
                ws++;
            }
            if (ws == buf.length()) {
                return flushAll ? 0 : -1;
            }
            String trimmed = buf.substring(ws);
            Matcher m = MUSE_HEADER.matcher(trimmed);
            if (m.lookingAt()) {
                String recipient = m.group(1).trim();
                pending.delete(0, ws + m.end());
                enterMuseRecipient(recipient);
                return 1;
            }
            Matcher bareEq = MUSE_LEADING_BARE_EQUALS_HEADER.matcher(trimmed);
            if (bareEq.lookingAt()) {
                String recipient = bareEq.group(1).trim();
                pending.delete(0, ws + bareEq.end());
                enterMuseRecipient(recipient);
                return 1;
            }
            if (!flushAll && couldBeMuseHeaderPrefix(trimmed, true)) {
                return -1;
            }
            return 0;
        }

        private boolean drainMuse(boolean flushAll) {
            String buf = pending.toString();
            if (museState == MuseState.HEADER) {
                int skip = 0;
                while (skip < buf.length()) {
                    if (Character.isWhitespace(buf.charAt(skip))) {
                        skip++;
                    } else if (buf.startsWith(MUSE_EOM, skip)) {
                        skip += MUSE_EOM.length();
                    } else if (buf.startsWith(MUSE_EOT, skip)) {
                        skip += MUSE_EOT.length();
                    } else {
                        break;
                    }
                }
                if (skip > 0) {
                    pending.delete(0, skip);
                    return !pending.isEmpty();
                }
                Matcher m = MUSE_HEADER.matcher(buf);
                if (m.lookingAt()) {
                    String recipient = m.group(1).trim();
                    pending.delete(0, m.end());
                    enterMuseRecipient(recipient);
                    return true;
                }
                if (!flushAll && couldBeMuseHeaderPrefix(buf)) {
                    return false;
                }
                if (flushAll && (buf.equals(MUSE_EOM) || buf.equals(MUSE_EOT) || buf.equals(MUSE_START))) {
                    pending.setLength(0);
                    return false;
                }
                // Unrecognized non-header tail after a Muse block: emit as content safely.
                emitMuseProse(buf);
                pending.setLength(0);
                return false;
            }

            int boundary = earliestMarker(buf, MUSE_BODY_BOUNDARIES);
            int proseToolIdx = museState == MuseState.PROSE
                    ? earliestMarker(buf, MUSE_PROSE_TOOL_MARKERS) : -1;
            if (proseToolIdx >= 0 && (boundary < 0 || proseToolIdx < boundary)) {
                emitMuseProse(buf.substring(0, proseToolIdx));
                int markerLen = buf.startsWith(ATEM_START, proseToolIdx)
                        ? ATEM_START.length() : TEXT_TOOL_CALL_MARKER.length();
                pending.delete(0, proseToolIdx + markerLen);
                museState = MuseState.TOOL;
                return true;
            }
            if (boundary >= 0) {
                String bodyChunk = buf.substring(0, boundary);
                if (museState == MuseState.SELF) {
                    emitMuseThinking(bodyChunk);
                } else if (museState == MuseState.PROSE) {
                    emitMuseProse(bodyChunk);
                }
                int consume = boundary;
                if (buf.startsWith(MUSE_EOM, boundary)) {
                    consume += MUSE_EOM.length();
                } else if (buf.startsWith(MUSE_EOT, boundary)) {
                    consume += MUSE_EOT.length();
                }
                pending.delete(0, consume);
                finishCurrentMuseBlock();
                museState = MuseState.HEADER;
                return true;
            }

            int keep = flushAll ? 0 : maxPartialOverlap(buf, MUSE_BODY_BOUNDARIES);
            if (!flushAll && museState == MuseState.PROSE) {
                keep = Math.max(keep, maxPartialOverlap(buf, MUSE_PROSE_TOOL_MARKERS));
            }
            int emitLen = buf.length() - keep;
            if (emitLen > 0) {
                String chunk = buf.substring(0, emitLen);
                if (museState == MuseState.SELF) {
                    emitMuseThinking(chunk);
                } else if (museState == MuseState.PROSE) {
                    emitMuseProse(chunk);
                }
                pending.delete(0, emitLen);
            }
            return false;
        }

        private void enterMuseRecipient(String recipient) {
            if ("self".equalsIgnoreCase(recipient)) {
                museState = MuseState.SELF;
                thinkingEmittedInCurrentBlock = false;
            } else if ("commentary".equalsIgnoreCase(recipient) || "user".equalsIgnoreCase(recipient)) {
                museState = MuseState.PROSE;
                proseEmittedInCurrentBlock = false;
            } else {
                museState = MuseState.TOOL;
            }
        }

        private void finishCurrentMuseBlock() {
            if (museState == MuseState.PROSE && proseEmittedInCurrentBlock) {
                pendingProseSeparator = true;
            } else if (museState == MuseState.SELF && thinkingEmittedInCurrentBlock) {
                pendingThinkingSeparator = true;
            }
        }

        private void emitMuseThinking(String chunk) {
            if (chunk.isEmpty()) return;
            if (pendingThinkingSeparator && !thinkingEmittedInCurrentBlock) {
                emitThinking("\n\n");
                pendingThinkingSeparator = false;
            }
            thinkingEmittedInCurrentBlock = true;
            emitThinking(chunk);
        }

        private void emitMuseProse(String chunk) {
            if (chunk.isEmpty()) return;
            if (pendingProseSeparator && !proseEmittedInCurrentBlock) {
                emitContent("\n\n");
                pendingProseSeparator = false;
            }
            proseEmittedInCurrentBlock = true;
            emitContent(chunk);
        }

        private static boolean couldBeMuseHeaderPrefix(String s) {
            return couldBeMuseHeaderPrefix(s, false);
        }

        private static boolean couldBeMuseHeaderPrefix(String s, boolean allowBareEquals) {
            if (s.isEmpty() || s.length() > MAX_HEADER_LOOKAHEAD || s.indexOf('\n') >= 0) {
                return false;
            }
            if ("to=".startsWith(s) || "assistant".startsWith(s) || MUSE_START.startsWith(s)
                    || MUSE_EOM.startsWith(s) || MUSE_EOT.startsWith(s)) {
                return true;
            }
            if (s.startsWith("assistant") && s.length() > "assistant".length()
                    && Character.isWhitespace(s.charAt("assistant".length()))) {
                String afterAssistant = s.substring("assistant".length()).stripLeading();
                return afterAssistant.isEmpty()
                        || "to=".startsWith(afterAssistant)
                        || couldBeToRecipientPrefix(afterAssistant);
            }
            if (couldBeToRecipientPrefix(s)) {
                return true;
            }
            if (allowBareEquals && s.startsWith("=")) {
                return couldBeRecipientTailPrefix(s.substring(1));
            }
            if (s.startsWith(MUSE_START)) {
                String afterStart = s.substring(MUSE_START.length()).stripLeading();
                if (afterStart.isEmpty() || "assistant".startsWith(afterStart)) {
                    return true;
                }
                if (afterStart.startsWith("assistant")) {
                    String afterAssistant = afterStart.substring("assistant".length());
                    if (afterAssistant.isEmpty()) {
                        return true;
                    }
                    if (!Character.isWhitespace(afterAssistant.charAt(0))) {
                        return false;
                    }
                    String rest = afterAssistant.stripLeading();
                    return rest.isEmpty()
                            || "to=".startsWith(rest)
                            || couldBeToRecipientPrefix(rest);
                }
            }
            return false;
        }

        private static boolean couldBeToRecipientPrefix(String s) {
            if (!s.startsWith("to=")) {
                return false;
            }
            return couldBeRecipientTailPrefix(s.substring("to=".length()));
        }

        private static boolean couldBeRecipientTailPrefix(String rest) {
            int msgStart = rest.indexOf('<');
            if (msgStart < 0) {
                return rest.indexOf(' ') < 0 && rest.indexOf('\t') < 0;
            }
            String recipient = rest.substring(0, msgStart).stripTrailing();
            if (recipient.isEmpty() || recipient.indexOf(' ') >= 0 || recipient.indexOf('\t') >= 0) {
                return false;
            }
            String tail = rest.substring(msgStart);
            return MUSE_MESSAGE.startsWith(tail);
        }

        private void emitThinking(String chunk) {
            if (!chunk.isEmpty()) {
                emittedThinking = true;
                thinkingOut.accept(chunk);
            }
        }

        private void emitContent(String chunk) {
            if (!chunk.isEmpty()) {
                emittedContent = true;
                contentOut.accept(chunk);
            }
        }

        private static int earliestMarker(String buf, List<String> markers) {
            int earliest = -1;
            for (String marker : markers) {
                int idx = buf.indexOf(marker);
                if (idx >= 0 && (earliest < 0 || idx < earliest)) {
                    earliest = idx;
                }
            }
            return earliest;
        }

        private static int maxPartialOverlap(String buf) {
            int keep = Math.max(
                    partialSuffixOverlap(buf, THINK_OPEN),
                    Math.max(
                            partialSuffixOverlap(buf, THOUGHT_OPEN),
                            partialSuffixOverlap(buf, GEMMA_THOUGHT_OPEN)));
            return Math.max(keep, maxPartialOverlap(buf, TOOL_MARKERS));
        }

        private static int maxPartialOverlap(String buf, List<String> markers) {
            int keep = 0;
            for (String marker : markers) {
                keep = Math.max(keep, partialSuffixOverlap(buf, marker));
            }
            return keep;
        }

        private static int partialSuffixOverlap(String buf, String tag) {
            int maxCheck = Math.min(buf.length(), tag.length() - 1);
            for (int len = maxCheck; len > 0; len--) {
                if (buf.regionMatches(buf.length() - len, tag, 0, len)) {
                    return len;
                }
            }
            return 0;
        }
    }

    private void pollLocalServingInferenceStatus(String baseUrl, String modelName, long startedMs) {
        long elapsedMs = System.currentTimeMillis() - startedMs;
        try {
            HttpRequest statusReq = HttpRequest.newBuilder()
                    .uri(URI.create(appendPath(baseUrl, "/api/llm/status")))
                    .timeout(Duration.ofSeconds(1))
                    .GET()
                    .build();
            HttpResponse<String> statusRes = httpClient().send(statusReq, HttpResponse.BodyHandlers.ofString());
            if (statusRes.statusCode() == 200) {
                JsonNode status = objectMapper.readTree(statusRes.body());
                boolean loading = status.path("loading").asBoolean(false);
                String loadingPhase = status.path("loadingPhase").asText("").trim();
                String dspPhase = status.path("dspPlanPhase").asText("").trim();
                if (loading) {
                    emitStatus("loading_model", "Loading " + modelName + " from disk...",
                            modelName, loadingPhase.isBlank() ? "Loading model weights from disk" : loadingPhase, elapsedMs);
                    return;
                }
                if (isDspWarmupPhase(dspPhase)) {
                    emitStatus("compiling", "Compiling inference plan for " + modelName + "...",
                            modelName, "DSP: " + dspPhase + " (first generation warmup)", elapsedMs);
                    return;
                }
                if (status.path("prefillActive").asBoolean(false)) {
                    int chunkIdx = status.path("prefillChunkIndex").asInt(0);
                    int totalChunks = status.path("prefillTotalChunks").asInt(0);
                    int processedTokens = status.path("prefillProcessedTokens").asInt(0);
                    int totalTokens = status.path("prefillTotalTokens").asInt(0);
                    int reusedTokens = status.path("prefillReusedTokens").asInt(0);
                    String prefillSummary = status.path("prefillSummary").asText("").trim();
                    if (prefillSummary.isBlank()) {
                        int pct = totalTokens > 0
                                ? Math.min(100, (int) Math.round((100.0 * processedTokens) / totalTokens))
                                : 0;
                        prefillSummary = totalChunks > 0
                                ? String.format("Prefilling prompt (%d/%d chunks · %d%%)", chunkIdx, totalChunks, pct)
                                : "Prefilling prompt...";
                    }
                    String detail = totalTokens > 0
                            ? (reusedTokens > 0
                                    ? String.format("%,d/%,d tokens (%,d cached)", processedTokens, totalTokens, reusedTokens)
                                    : String.format("%,d/%,d tokens", processedTokens, totalTokens))
                            : null;
                    emitStatus("prefilling", prefillSummary, modelName, detail, elapsedMs);
                    return;
                }
                String detail = dspPhase.isBlank() ? null : "Inference (" + dspPhase + ")";
                emitStatus("generating", "Generating response with " + modelName + "...",
                        modelName, detail, elapsedMs);
                return;
            }
        } catch (Exception ignored) {
            // Fall through to generic elapsed heartbeat below.
        }
        emitStatus("generating", "Generating response with " + modelName + "...",
                modelName, null, elapsedMs);
    }

    static boolean isDspWarmupPhase(String dspPhase) {
        if (dspPhase == null || dspPhase.isBlank()) {
            return false;
        }
        String upper = dspPhase.toUpperCase(Locale.ROOT);
        if (upper.contains("REPLAY") || upper.contains("READY") || upper.contains("STEADY")) {
            return false;
        }
        return upper.contains("COMPIL") || upper.contains("RECORD") || upper.contains("FREEZ")
                || upper.contains("WARM") || upper.contains("BUILD") || upper.contains("OPT")
                || upper.contains("CAPT") || upper.contains("TRITON");
    }

    /**
     * The serving request's messages. Images ride on the message that attached them;
     * the current turn's images always do, and earlier ones fill the rest of the
     * per-request image limit newest first, the oldest becoming a text marker.
     */
    ArrayNode buildKompileServingMessages(
            String userMessage,
            String systemPrompt,
            List<ToolCallResultInput> toolResults,
            List<AttachmentInput> attachments) {
        ArrayNode messages = objectMapper.createArrayNode();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            ObjectNode system = messages.addObject();
            system.put("role", "system");
            system.put("content", systemPrompt);
        }
        ArrayNode turnImages = kompileServingImages(attachments);
        int turnToolImages = 0;
        if (toolResults != null) {
            for (ToolCallResultInput tr : toolResults) {
                if (tr != null && tr.hasImageAttachments()) {
                    for (AttachmentInput att : tr.attachments) {
                        if (att != null && att.isImage()) turnToolImages++;
                    }
                }
            }
        }
        int historyImages = 0;
        for (ObjectNode historyMessage : conversationHistory) {
            historyImages += historyMessage.path("images").size();
        }
        int omit = Math.max(0, historyImages - Math.max(0,
                StructuredChatLanguageModel.MAX_INLINE_IMAGES_PER_REQUEST - turnImages.size() - turnToolImages));
        for (ObjectNode historyMessage : conversationHistory) {
            ObjectNode message = messages.addObject();
            message.put("role", historyMessage.path("role").asText("user"));
            StringBuilder omitted = new StringBuilder();
            ArrayNode images = objectMapper.createArrayNode();
            for (JsonNode image : historyMessage.path("images")) {
                if (omit > 0) {
                    omit--;
                    omitted.append("[Earlier image omitted: ")
                            .append(image.path("path").asText("image")).append("]\n");
                } else {
                    images.addObject()
                            .put("mimeType", image.path("mimeType").asText())
                            .put("base64Data", image.path("base64Data").asText());
                }
            }
            message.put("content", omitted + historyMessage.path("content").asText(""));
            if (!images.isEmpty()) message.set("images", images);
            String histName = historyMessage.path("name").asText("");
            if (!histName.isBlank()) message.put("name", histName);
            String histToolCallId = historyMessage.path("tool_call_id").asText("");
            if (!histToolCallId.isBlank()) message.put("toolCallId", histToolCallId);
            String histReasoning = historyMessage.path("reasoning_content").asText("");
            if (!histReasoning.isEmpty()) message.put("reasoningContent", histReasoning);
            JsonNode histToolCalls = historyMessage.path("tool_calls");
            if (histToolCalls.isArray() && !histToolCalls.isEmpty()) {
                message.set("toolCalls", histToolCalls.deepCopy());
            }
        }
        if (toolResults != null) {
            for (ToolCallResultInput toolResult : toolResults) {
                ObjectNode message = messages.addObject();
                message.put("role", "tool");
                message.put("content", toolResult.output == null ? "" : toolResult.output);
                if (toolResult.callId != null && !toolResult.callId.isBlank()) {
                    message.put("toolCallId", toolResult.callId);
                }
                if (toolResult.name != null && !toolResult.name.isBlank()) {
                    message.put("name", toolResult.name);
                }
                if (toolResult.hasImageAttachments()) {
                    ArrayNode imgs = kompileServingImages(toolResult.attachments);
                    if (!imgs.isEmpty()) message.set("images", imgs);
                }
            }
        }
        if (userMessage != null || !attachments.isEmpty()) {
            ObjectNode user = messages.addObject();
            user.put("role", "user");
            user.put("content", kompileServingUserText(userMessage, attachments));
            if (!turnImages.isEmpty()) user.set("images", turnImages);
        }
        return messages;
    }

    /**
     * A user turn as local-serving history keeps it. The images stay, with their paths,
     * so later turns can still see them; buildKompileServingMessages bounds how many ride.
     */
    private ObjectNode kompileServingUserMessage(String userMessage, List<AttachmentInput> attachments) {
        ObjectNode user = objectMapper.createObjectNode();
        user.put("role", "user");
        user.put("content", kompileServingUserText(userMessage, attachments));
        ArrayNode images = user.putArray("images");
        for (AttachmentInput attachment : attachments) {
            if (attachment.isImage()) {
                images.addObject()
                        .put("mimeType", attachment.mimeType())
                        .put("base64Data", attachment.base64Data())
                        .put("path", attachment.path());
            }
        }
        if (images.isEmpty()) user.remove("images");
        return user;
    }

    /** A turn's text for local serving: text attachments ahead of the message. */
    private static String kompileServingUserText(String userMessage, List<AttachmentInput> attachments) {
        StringBuilder text = new StringBuilder();
        for (AttachmentInput attachment : attachments) {
            if (!attachment.isImage()) text.append(attachmentText(attachment)).append("\n\n");
        }
        return text.append(userMessage == null ? "" : userMessage).toString();
    }

    /** A turn's images in the serving wire shape ({@code StructuredChatLanguageModel.InlineImage}). */
    private ArrayNode kompileServingImages(List<AttachmentInput> attachments) {
        ArrayNode images = objectMapper.createArrayNode();
        for (AttachmentInput attachment : attachments) {
            if (attachment.isImage()) {
                images.addObject()
                        .put("mimeType", attachment.mimeType())
                        .put("base64Data", attachment.base64Data());
            }
        }
        return images;
    }

    private void appendKompileToolResultHistory(List<ToolCallResultInput> toolResults) {
        if (toolResults == null) return;
        for (ToolCallResultInput toolResult : toolResults) {
            ObjectNode history = objectMapper.createObjectNode();
            history.put("role", "tool");
            history.put("content", toolResult.output == null ? "" : toolResult.output);
            if (toolResult.callId != null) history.put("tool_call_id", toolResult.callId);
            if (toolResult.name != null) history.put("name", toolResult.name);
            if (toolResult.hasImageAttachments()) {
                ArrayNode images = history.putArray("images");
                for (AttachmentInput attachment : toolResult.attachments) {
                    if (attachment != null && attachment.isImage()) {
                        images.addObject()
                                .put("mimeType", attachment.mimeType())
                                .put("base64Data", attachment.base64Data())
                                .put("path", attachment.path() == null ? "tool-screenshot" : attachment.path());
                    }
                }
                if (images.isEmpty()) history.remove("images");
            }
            conversationHistory.add(history);
        }
    }

    private ArrayNode buildKompileServingTools(ArrayNode toolDefs) {
        ArrayNode tools = objectMapper.createArrayNode();
        if (toolDefs != null) {
            for (JsonNode toolDef : toolDefs) {
                String name = toolDef.path("name").asText("");
                if (name.isBlank()) continue;
                ObjectNode tool = tools.addObject();
                tool.put("name", name);
                tool.put("description", toolDef.path("description").asText(""));
                JsonNode parameters = toolDef.path("inputSchema");
                tool.set("parameters", parameters.isObject()
                        ? parameters.deepCopy()
                        : objectMapper.createObjectNode());
            }
        }
        return tools;
    }

    // ========================================================================
    // OpenAI-compatible Chat Completions
    // ========================================================================

    private StreamResult streamOpenAi(String userMessage, String systemPrompt,
                                       ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
                                       String effectiveModel,
                                       List<AttachmentInput> attachments, OAuthProviderFlow.RequestAuth retryAuth) {
        StreamResult result = new StreamResult();

        try {
            ArrayNode messages = buildOpenAiMessages(
                    userMessage, systemPrompt, toolResults, attachments);
            ArrayNode baseMessages = messages.deepCopy();

            ObjectNode request = buildOpenAiWireRequest(
                    effectiveModel, messages, toolDefs);

            OAuthProviderFlow.RequestAuth auth = retryAuth != null ? retryAuth : config.resolveRequestAuth();
            String baseUrl = config.resolveBaseUrl(auth);
            String url = appendPath(baseUrl, "/chat/completions");
            boolean zaiProvider = "zai".equalsIgnoreCase(config.getProvider());
            boolean localOpenAiProvider = isLocalOpenAiProvider(config.getProvider());
            ProviderConnectivityPolicy policy = connectivityPolicy();
            int maxResumePasses = zaiProvider
                    ? Math.max(0, policy.maxAttempts() - 1)
                    : Math.min(1, Math.max(0, policy.maxAttempts() - 1));
            int lengthResumePasses = 0;

            for (int pass = 0; ; pass++) {
                StreamResult passResult = (pass == 0)
                        ? result : new StreamResult();
                boolean bufferContinuationDeltas = pass > 0 && localOpenAiProvider;
                Consumer<String> savedOutputConsumer = null;
                if (bufferContinuationDeltas) {
                    savedOutputConsumer = this.outputConsumer;
                    this.outputConsumer = ignored -> { };
                }
                try {
                    ArrayNode currentMessages = request.get("messages") instanceof ArrayNode arr
                            ? arr : messages;
                    openAiStreamOnce(url, request, auth, userMessage, toolDefs, passResult,
                            estimateRequestInputTokens(currentMessages, toolDefs));
                } catch (Exception e) {
                    recordStreamFailure(passResult, e, "[Error: ");
                } finally {
                    if (bufferContinuationDeltas) {
                        this.outputConsumer = savedOutputConsumer;
                    }
                    if (pass > 0) {
                        // Preserve both requests' billed usage even if parsing the
                        // continuation throws after receiving a usage snapshot.
                        String mergedDelta = mergeContinuationSegment(result.text, passResult.text);
                        result.text += mergedDelta;
                        if (bufferContinuationDeltas && !mergedDelta.isEmpty() && !isCancelled()) {
                            printStreamingChunk(mergedDelta);
                        }
                        result.inputTokens += passResult.inputTokens;
                        result.outputTokens += passResult.outputTokens;
                        result.cacheReadTokens += passResult.cacheReadTokens;
                        result.cacheCreationTokens += passResult.cacheCreationTokens;
                        result.toolCalls.addAll(passResult.toolCalls);
                        result.responseStarted |= passResult.responseStarted;
                        result.providerSideEffectsObserved |= passResult.providerSideEffectsObserved;
                        result.refusalDetected |= passResult.refusalDetected;
                        result.truncatedDetected = passResult.truncatedDetected && !mergedDelta.isEmpty();
                        // Context is the resumed request alone, never their sum.
                        // Zero means its usage was not reported, not the prior input.
                        result.lastRequestInputTokens = passResult.contextInputTokens();
                    }
                }
                boolean hasPartialOutput = !result.text.isEmpty();
                boolean silentDrop = isSilentStreamDrop(passResult);
                // Z.AI mid-stream drops (idle timeout, TCP reset, EOF, finish_reason=network_error,
                // or a transient 429/5xx/ConnectException on a continuation pass) recover via
                // bounded continuation with exponential backoff instead of stopping the chat
                // with "not replayed". Pre-output failures on pass 0 return to streamChat's
                // outer retry loop for a clean from-scratch replay.
                boolean retryableMidStreamDrop = zaiProvider
                        && hasPartialOutput
                        && result.toolCalls.isEmpty()
                        && !passResult.cancelled
                        && !isCancelled()
                        && (silentDrop || passResult.retryableConnectivityFailure);
                boolean lengthCutoffResume = localOpenAiProvider
                        && passResult.truncatedDetected
                        && !passResult.refusalDetected
                        && !passResult.cancelled
                        && !passResult.failed
                        && hasPartialOutput
                        && result.toolCalls.isEmpty()
                        && !isCancelled()
                        && lengthResumePasses < LOCAL_LENGTH_CUTOFF_RESUME_ATTEMPTS;
                if (lengthCutoffResume) {
                    ArrayNode candidateResume = baseMessages.deepCopy();
                    ObjectNode partialAssistant = candidateResume.addObject();
                    partialAssistant.put("role", "assistant");
                    partialAssistant.put("content", result.text);
                    ObjectNode continueMsg = candidateResume.addObject();
                    continueMsg.put("role", "user");
                    continueMsg.put("content", LENGTH_CUTOFF_CONTINUE_PROMPT);
                    long nextEstimate = estimateRequestInputTokens(candidateResume, toolDefs);
                    if (contextWindowTokens > 0 && nextEstimate + 64L >= contextWindowTokens) {
                        lengthCutoffResume = false;
                    }
                }
                boolean dropResume = (silentDrop || retryableMidStreamDrop) && pass < maxResumePasses;
                boolean shouldResume = dropResume || lengthCutoffResume;
                if (!shouldResume) {
                    if (localOpenAiProvider && result.truncatedDetected && !result.refusalDetected
                            && !passResult.failed && !passResult.cancelled && result.toolCalls.isEmpty()
                            && hasPartialOutput) {
                        // Exhausted local length-cutoff continuations: keep the merged output
                        // instead of throwing away generated text, and mark more output available.
                        result.hasMoreOutput = true;
                        result.truncatedDetected = false;
                        result.failed = false;
                        result.failureKind = FailureKind.NONE;
                        result.failureMessage = null;
                        commitOpenAiTurnHistory(result, toolResults, userMessage, attachments);
                        return result;
                    }
                    if (pass > 0) {
                        result.failed = passResult.failed;
                        result.failureKind = passResult.failureKind;
                        result.failureStatusCode = passResult.failureStatusCode;
                        result.failureMessage = passResult.failureMessage;
                        result.authenticationFailure = passResult.authenticationFailure;
                        result.rejectedAuth = passResult.rejectedAuth;
                        result.cancelled |= passResult.cancelled;
                        if (passResult.silentStreamDrop) {
                            // Even the continuation died without a terminal event;
                            // surface it instead of presenting a silent cut as done.
                            result.failed = true;
                            result.retryableConnectivityFailure = false;
                            result.failureKind = FailureKind.PROVIDER_ERROR;
                            result.failureMessage = "[Provider stream dropped again without "
                                    + "a terminal event after " + pass + " resume attempt"
                                    + (pass == 1 ? "" : "s") + "]";
                        } else if (passResult.retryableConnectivityFailure) {
                            result.failed = true;
                            result.retryableConnectivityFailure = false;
                            result.failureKind = FailureKind.PROVIDER_ERROR;
                            String base = passResult.connectivityFinalMessage != null
                                    && !passResult.connectivityFinalMessage.isBlank()
                                    ? passResult.connectivityFinalMessage
                                    : "[" + ChatProviderRegistry.label(config.getProvider())
                                            + " connection error: " + passResult.connectivityFailure + "]";
                            String exhaustion = base + "\n[Kept the partial response after "
                                    + pass + " resume attempt" + (pass == 1 ? "" : "s") + ".]";
                            result.failureMessage = exhaustion;
                            String rendered = result.text.isEmpty() ? exhaustion : "\n" + exhaustion;
                            result.text += rendered;
                            if (!ai.kompile.cli.main.chat.ChatCompleter.showAlert(exhaustion)) {
                                printStreamingChunk(rendered);
                            }
                        }
                    } else if (silentDrop) {
                        // maxResumePasses == 0 (e.g. bounded single-attempt utility lane):
                        // never present a silent mid-generation drop as a completed turn.
                        result.failed = true;
                        result.retryableConnectivityFailure = false;
                        result.failureKind = FailureKind.PROVIDER_ERROR;
                        result.failureMessage = "[Provider stream dropped without a terminal event]";
                    }
                    commitOpenAiTurnHistory(result, toolResults, userMessage, attachments);
                    return result;
                }
                // A failed continuation must not make the original, visibly started request replay-safe.
                result.responseStarted |= !passResult.text.isEmpty() || !passResult.toolCalls.isEmpty();
                // Clear transient failure state from pass 0 before resuming with backoff.
                result.failed = false;
                result.retryableConnectivityFailure = false;
                result.failureKind = FailureKind.NONE;
                result.failureStatusCode = 0;
                result.failureMessage = null;
                result.connectivityFailure = null;
                result.connectivityFinalMessage = null;
                result.connectivityHeaders = null;
                result.silentStreamDrop = false;
                result.truncatedDetected = false;

                if (lengthCutoffResume) {
                    lengthResumePasses++;
                    emitConnectivityEvent(new ConnectivityEvent(
                            config.getProvider(), lengthResumePasses,
                            LOCAL_LENGTH_CUTOFF_RESUME_ATTEMPTS, Duration.ZERO,
                            "local model hit output length limit; continuing automatically"));
                } else {
                    Duration delay = policy.retryDelay(pass + 1, passResult.connectivityHeaders);
                    String reason = silentDrop
                            ? "provider dropped the stream mid-generation without a terminal "
                                    + "event; asking the model to continue"
                            : (passResult.connectivityFailure != null
                                    && !passResult.connectivityFailure.isBlank()
                                    ? passResult.connectivityFailure + "; asking the model to continue"
                                    : "connection dropped mid-generation; asking the model to continue");
                    emitConnectivityEvent(new ConnectivityEvent(
                            config.getProvider(), pass + 2, maxResumePasses + 1, delay, reason));
                    if (!waitForRetry(delay)) {
                        result.cancelled = true;
                        result.failed = false;
                        result.retryableConnectivityFailure = false;
                        return result;
                    }
                }
                ArrayNode resumeMessages = baseMessages.deepCopy();
                if (!result.text.isEmpty()) {
                    ObjectNode partialAssistant = resumeMessages.addObject();
                    partialAssistant.put("role", "assistant");
                    partialAssistant.put("content", result.text);
                }
                ObjectNode continueMsg = resumeMessages.addObject();
                continueMsg.put("role", "user");
                continueMsg.put("content", lengthCutoffResume
                        ? LENGTH_CUTOFF_CONTINUE_PROMPT
                        : "Your previous response was cut off by a connection drop before you finished. "
                                + "Continue exactly where you stopped without repeating "
                                + "any earlier text. If you had already finished, reply DONE.");
                request.set("messages", zaiProvider
                        ? normalizeZaiMessages(resumeMessages) : resumeMessages);
            }
        } catch (Exception e) {
            recordStreamFailure(result, e, "[Error: ");
        }

        return result;
    }

    /** Build the shared OpenAI chat-completions wire request body. */
    private ObjectNode buildOpenAiWireRequest(String effectiveModel, ArrayNode messages,
                                              ArrayNode toolDefs) {
        ObjectNode request = OpenAiChatRequestBody.base(objectMapper, effectiveModel, messages);
        applyReasoningEffort(request, false);
        applyFastMode(request, effectiveModel);
        applyOpenAiCompatiblePromptCacheControls(request, effectiveModel);
        applyChatCompletionsJsonOutput(request);
        recordWirePerformance(request);
        boolean openAi = "openai".equals(config.getProvider());
        if (wireMaxOutputTokens > 0 && (openAi || acceptsMaxTokens(effectiveModel))) {
            // API-key OpenAI uses Chat Completions, not the subscription Responses
            // route. Select the supported field by provider, never a model prefix:
            // aliases and future model families must not fall back to max_tokens.
            request.put(openAi ? "max_completion_tokens" : "max_tokens", wireMaxTokens(
                    wireMaxOutputTokens, contextWindowTokens,
                    estimateRequestInputTokens(messages, toolDefs)));
        }

        ArrayNode wireTools = toolDefs != null && !toolDefs.isEmpty()
                ? convertToolDefsToOpenAi(toolDefs) : null;
        OpenAiChatRequestBody.addStreamingOptions(objectMapper, request, wireTools);
        return request;
    }

    /**
     * True when the stream died without any terminal event and there is something
     * worth continuing: visible text already streamed, no finalized tool calls
     * executed, and no provider-stated reason (refusal/length). Offering tool
     * definitions on the turn does not block resume — normal CLI chat always
     * sends tools, and an unfinalized/partial tool call was never executed.
     */
    private static boolean isSilentStreamDrop(StreamResult result) {
        if (result.cancelled || result.failed) return false;
        if (!result.toolCalls.isEmpty()) return false;
        if (result.silentStreamDrop) return true;
        // Terminal event seen (or parser state inconclusive with text) — no drop.
        return !result.terminalEventSeen;
    }

    /** One HTTP pass of the OpenAI-compatible stream (send, parse, history commit). */
    private void openAiStreamOnce(String url, ObjectNode request,
                                  OAuthProviderFlow.RequestAuth auth, String userMessage,
                                  ArrayNode toolDefs, StreamResult result,
                                  long estimateTokens) throws Exception {
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(request)))
                .timeout(connectivityPolicy().requestTimeout());
        applyBearerAuthentication(requestBuilder, auth);
        applyProviderRequestHeaders(requestBuilder, userMessage);
        HttpRequest httpRequest = requestBuilder.build();
        zaiLastRequestEstimateTokens = estimateTokens;

        try (OpenAiChatExchange exchange = OpenAiChatExchange.send(httpClient(), httpRequest)) {
            HttpResponse<java.io.InputStream> response = exchange.response();

            if (response.statusCode() != 200) {
                if (response.statusCode() == 401) {
                    recordUnauthorizedResponse(result, response.body(), auth);
                    return;
                }
                String body = readResponseBody(response.body());
                dumpProviderFailure(response.statusCode(), body, request);
                if (recordKnownProviderFailure(result, response.statusCode(), body, response.headers())) return;
                if (isZaiDeclaredContextOverflow(response.statusCode(), body)) {
                    recordZaiContextRejection(estimateTokens);
                    appendProviderFailure(
                            result, response.statusCode(), body,
                            "[LLM API error " + response.statusCode()
                                    + ": provider context limit reached"
                                    + ProviderResponseFailure.diagnostics(body, response.headers()) + "]",
                            false, FailureKind.CONTEXT_OVERFLOW);
                    return;
                }
                String error = extractErrorMessage(body) + ProviderResponseFailure.diagnostics(body, response.headers());
                String finalMessage = "[LLM API error " + response.statusCode()
                        + ": " + error + "]";
                if (isContextOverflowFailure(response.statusCode(), body)) {
                    appendProviderFailure(
                            result, response.statusCode(), body, finalMessage, true);
                    return;
                }
                if (recordHttpConnectivityFailure(
                        result, response.statusCode(), response.headers(),
                        ChatProviderRegistry.label(config.getProvider()) + " HTTP "
                                + response.statusCode() + ": " + error,
                        finalMessage)) {
                    return;
                }
                if ("zai".equalsIgnoreCase(config.getProvider())
                        && response.statusCode() != 401 && response.statusCode() != 403
                        && connectivityPolicy().isRetryableFailure(new IOException(body))) {
                    result.failed = true;
                    result.retryableConnectivityFailure = true;
                    result.failureStatusCode = response.statusCode();
                    result.failureKind = FailureKind.PROVIDER_ERROR;
                    result.failureMessage = finalMessage;
                    result.connectivityFailure = ChatProviderRegistry.label(config.getProvider())
                            + " HTTP " + response.statusCode() + ": " + error;
                    result.connectivityFinalMessage = finalMessage;
                    result.connectivityHeaders = response.headers();
                    return;
                }
                appendProviderFailure(
                        result, response.statusCode(), body, finalMessage, true);
                return;
            }

            parseOpenAiStream(guardResponseStream(response.body()), result);
            result.toolCalls.addAll(rescueTextEncodedToolCalls(result, toolDefs));

            // A stream that died with no terminal event and nothing streamed is a
            // transport failure (route-independent); with text streamed it is the
            // silent-drop signature and the caller's resume logic decides.
            if (result.silentStreamDrop && result.text.isEmpty() && result.toolCalls.isEmpty()) {
                throw new EOFException("OpenAI stream ended before a terminal event");
            }

            if (!result.cancelled && (!result.failed || isGenerationStopped(result))) {
                appendOpenAiToolResultHistory(null);
            }
        }
    }

    /** Failure dumps kept under ~/.kompile/logs/llm-failures before the oldest is pruned. */
    private static final int PROVIDER_FAILURE_DUMP_LIMIT = 10;
    private static final int PROVIDER_FAILURE_DUMP_MAX_REQUEST_CHARS = 1_000_000;
    private static final int PROVIDER_FAILURE_DUMP_MAX_RESPONSE_CHARS = 64_000;

    /**
     * Keep the wire bytes of a rejected request. An opaque provider code (Z.AI's
     * bare 1210 names no field) reaches the terminal as a 160-char allowlisted
     * digest, so without this nothing can distinguish an oversized request from
     * a tool-schema defect after the fact. Best-effort and bounded: a capped
     * ring of dumps, and no failure here may replace the failure being reported.
     */
    private void dumpProviderFailure(int statusCode, String body, ObjectNode request) {
        try {
            Path dir = KompileHome.homeDirectory().toPath().resolve("logs").resolve("llm-failures");
            java.nio.file.Files.createDirectories(dir);
            ObjectNode dump = objectMapper.createObjectNode();
            dump.put("timestamp", java.time.OffsetDateTime.now().toString());
            dump.put("provider", String.valueOf(config.getProvider()));
            dump.put("model", String.valueOf(getConfiguredModel()));
            dump.put("statusCode", statusCode);
            dump.put("estimatedInputTokens", zaiLastRequestEstimateTokens);
            dump.put("learnedContextWindowTokens", learnedContextWindowTokens());
            dump.put("contextWindowTokens", contextWindowTokens);
            dump.put("responseBody", truncateForDump(body, PROVIDER_FAILURE_DUMP_MAX_RESPONSE_CHARS));
            String requestJson = objectMapper.writeValueAsString(request);
            if (requestJson.length() <= PROVIDER_FAILURE_DUMP_MAX_REQUEST_CHARS) {
                // A tree, not an escaped string: the dump has to stay greppable.
                dump.set("request", request.deepCopy());
            } else {
                dump.put("requestTruncated", truncateForDump(requestJson,
                        PROVIDER_FAILURE_DUMP_MAX_REQUEST_CHARS));
            }
            String stamp = java.time.LocalDateTime.now().format(
                    java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
            java.nio.file.Files.writeString(
                    dir.resolve(stamp + "-" + config.getProvider() + "-" + statusCode + ".json"),
                    objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(dump),
                    StandardCharsets.UTF_8);
            pruneProviderFailureDumps(dir);
        } catch (RuntimeException | java.io.IOException ignored) {
            // Diagnostics must never turn a provider failure into a different failure.
        }
    }

    private static String truncateForDump(String value, int maxChars) {
        if (value == null) return null;
        return value.length() <= maxChars ? value : value.substring(0, maxChars)
                + "...[truncated " + (value.length() - maxChars) + " chars]";
    }

    private static void pruneProviderFailureDumps(Path dir) throws java.io.IOException {
        try (java.util.stream.Stream<Path> dumps = java.nio.file.Files.list(dir)) {
            List<Path> stale = dumps
                    .filter(java.nio.file.Files::isRegularFile)
                    .sorted(java.util.Comparator
                            .comparing((Path path) -> path.getFileName().toString()).reversed())
                    .skip(PROVIDER_FAILURE_DUMP_LIMIT)
                    .toList();
            for (Path path : stale) {
                try {
                    java.nio.file.Files.deleteIfExists(path);
                } catch (java.io.IOException ignored) {
                    // An unprunable dump is not worth failing a turn over.
                }
            }
        }
    }

    /**
     * Commit one finished chat-completions turn to the replayable history:
     * submitted tool results, then the user message, then the assistant answer.
     * A rejected/dropped turn must not poison later requests.
     */
    private void commitOpenAiTurnHistory(StreamResult result, List<ToolCallResultInput> toolResults,
                                         String userMessage, List<AttachmentInput> attachments) {
        if (result.cancelled || (result.failed && !isGenerationStopped(result))) return;
        appendOpenAiToolResultHistory(toolResults);
        if (result.failed) return;
        if (userMessage != null || !attachments.isEmpty()) {
            conversationHistory.add(openAiUserMessage(userMessage, attachments));
        }
        if (result.text.isEmpty() && result.toolCalls.isEmpty()) return;
        ObjectNode assistantMsg = objectMapper.createObjectNode();
        assistantMsg.put("role", "assistant");
        assistantMsg.put("content", result.text);
        if (!result.toolCalls.isEmpty()) {
            ArrayNode toolCallsArray = objectMapper.createArrayNode();
            for (ToolCallOutput tc : result.toolCalls) {
                ObjectNode tcNode = objectMapper.createObjectNode();
                tcNode.put("id", tc.id);
                tcNode.put("type", "function");
                ObjectNode fn = objectMapper.createObjectNode();
                fn.put("name", tc.name);
                fn.put("arguments", tc.arguments != null ? tc.arguments.toString() : "{}");
                tcNode.set("function", fn);
                toolCallsArray.add(tcNode);
            }
            assistantMsg.set("tool_calls", toolCallsArray);
        }
        conversationHistory.add(assistantMsg);
    }

    private ArrayNode buildOpenAiMessages(String userMessage, String systemPrompt,
                                           List<ToolCallResultInput> toolResults) {
        return buildOpenAiMessages(userMessage, systemPrompt, toolResults, List.of());
    }

    ArrayNode buildOpenAiMessages(String userMessage, String systemPrompt,
                                           List<ToolCallResultInput> toolResults,
                                           List<AttachmentInput> attachments) {
        protectToolResultErrors(toolResults);
        ArrayNode messages = objectMapper.createArrayNode();

        // System prompt
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            ObjectNode sysMsg = objectMapper.createObjectNode();
            sysMsg.put("role", "system");
            sysMsg.put("content", systemPrompt);
            messages.add(sysMsg);
        }

        // Previous conversation history
        for (ObjectNode msg : conversationHistory) {
            messages.add(msg);
        }

        // Tool results from previous tool calls
        if (toolResults != null && !toolResults.isEmpty()) {
            List<AttachmentInput> carrierImages = new ArrayList<>();
            List<String> carrierLabels = new ArrayList<>();
            for (ToolCallResultInput tr : toolResults) {
                ObjectNode toolMsg = objectMapper.createObjectNode();
                toolMsg.put("role", "tool");
                toolMsg.put("tool_call_id", tr.callId);
                toolMsg.put("content", tr.output);
                messages.add(toolMsg);
                if (tr.hasImageAttachments()) {
                    for (AttachmentInput att : tr.attachments) {
                        if (att != null && att.isImage()) {
                            carrierImages.add(att);
                            carrierLabels.add((tr.name != null && !tr.name.isBlank() ? tr.name : "tool")
                                    + " (" + (att.path() != null ? att.path() : "inline") + ")");
                        }
                    }
                }
            }
            if (!carrierImages.isEmpty()) {
                messages.add(createOpenAiToolImageCarrier(carrierImages, carrierLabels));
            }
        }

        // Current user message
        if (userMessage != null || !attachments.isEmpty()) {
            messages.add(openAiUserMessage(userMessage, attachments));
        }

        ArrayNode projected = projectRequestHistory(messages);
        return "zai".equalsIgnoreCase(config.getProvider())
                ? normalizeZaiMessages(projected) : projected;
    }

    private ArrayNode normalizeZaiMessages(ArrayNode messages) {
        ArrayNode normalized = objectMapper.createArrayNode();
        for (JsonNode message : messages) {
            JsonNode content = message.path("content");
            boolean empty = content.isMissingNode() || content.isNull()
                    || (content.isTextual() && content.asText().isBlank())
                    || (content.isArray() && content.isEmpty());
            if (!empty) {
                normalized.add(message);
                continue;
            }
            String role = message.path("role").asText();
            if ("assistant".equals(role) && message.path("tool_calls").isArray()
                    && !message.path("tool_calls").isEmpty()) {
                // Z.AI represents tool-only assistant content as null, not "".
                // Copy at the wire boundary so replay/checkpoint history is untouched.
                ObjectNode toolCall = ((ObjectNode) message).deepCopy();
                toolCall.putNull("content");
                normalized.add(toolCall);
            } else if ("tool".equals(role)) {
                // Keep the call/result pair even when the tool produced no text.
                ObjectNode toolResult = ((ObjectNode) message).deepCopy();
                toolResult.put("content", "[Tool completed with no output.]");
                normalized.add(toolResult);
            }
            // Empty plain-text turns carry no context and fail Z.AI validation.
        }
        return normalized;
    }

    private void appendOpenAiToolResultHistory(List<ToolCallResultInput> toolResults) {
        if (toolResults == null) return;
        List<AttachmentInput> carrierImages = new ArrayList<>();
        List<String> carrierLabels = new ArrayList<>();
        for (ToolCallResultInput toolResult : toolResults) {
            ObjectNode history = objectMapper.createObjectNode();
            history.put("role", "tool");
            history.put("content", toolResult.output);
            if (toolResult.callId != null) history.put("tool_call_id", toolResult.callId);
            if (toolResult.name != null) history.put("name", toolResult.name);
            conversationHistory.add(history);
            if (toolResult.hasImageAttachments()) {
                for (AttachmentInput att : toolResult.attachments) {
                    if (att != null && att.isImage()) {
                        carrierImages.add(att);
                        carrierLabels.add((toolResult.name != null && !toolResult.name.isBlank() ? toolResult.name : "tool")
                                + " (" + (att.path() != null ? att.path() : "inline") + ")");
                    }
                }
            }
        }
        if (!carrierImages.isEmpty()) {
            conversationHistory.add(createOpenAiToolImageCarrier(carrierImages, carrierLabels));
        }
    }

    /**
     * OpenAI Chat Completions requires {@code role="tool"} content to be text; carry tool
     * screenshots in an immediately following user message with {@code image_url} blocks.
     */
    private ObjectNode createOpenAiToolImageCarrier(List<AttachmentInput> images, List<String> labels) {
        ObjectNode userMsg = objectMapper.createObjectNode();
        userMsg.put("role", "user");
        ArrayNode content = objectMapper.createArrayNode();
        content.addObject().put("type", "text")
                .put("text", TOOL_IMAGE_CARRIER_PREFIX + " from " + String.join(", ", labels) + "]");
        for (AttachmentInput att : images) {
            ObjectNode imageBlock = content.addObject();
            imageBlock.put("type", "image_url");
            ObjectNode imageUrl = imageBlock.putObject("image_url");
            imageUrl.put("url", dataUrl(att));
            imageUrl.put("detail", "high");
        }
        userMsg.set("content", content);
        return userMsg;
    }

    private ArrayNode convertToolDefsToOpenAi(ArrayNode toolDefs) {
        ArrayNode openAiTools = objectMapper.createArrayNode();
        for (JsonNode tool : toolDefs) {
            ObjectNode oaiTool = objectMapper.createObjectNode();
            oaiTool.put("type", "function");

            ObjectNode fn = objectMapper.createObjectNode();
            fn.put("name", tool.path("name").asText());
            fn.put("description", tool.path("description").asText());

            JsonNode params = tool.path("inputSchema");
            if ("openai".equalsIgnoreCase(config.getProvider())) {
                // Chat Completions rejects root composition; the subscription
                // Responses route (like the Codex client) keeps the MCP schema.
                fn.set("parameters", OpenAiToolSchema.parameters(params));
                fn.put("strict", false);
            } else if ("zai".equalsIgnoreCase(config.getProvider())) {
                // Z.AI's OpenAI-compatible endpoint 400-rejects the whole request
                // with bare code 1210 ("Invalid API parameter") for the same root
                // compositions Chat Completions refuses (anyOf/oneOf/allOf at the
                // schema root, e.g. patch's alias branches). Tools ride EVERY
                // request — compaction never touches them — so one schema defect
                // 1210s every later turn of a session and survives a manual
                // /compact. Project the same flat argument envelope OpenAI gets;
                // no "strict" flag: an unknown field is itself a 1210 risk.
                fn.set("parameters", OpenAiToolSchema.parameters(params));
            } else if (params != null && !params.isMissingNode()) {
                fn.set("parameters", params);
            } else {
                ObjectNode emptyParams = objectMapper.createObjectNode();
                emptyParams.put("type", "object");
                emptyParams.set("properties", objectMapper.createObjectNode());
                fn.set("parameters", emptyParams);
            }

            oaiTool.set("function", fn);
            openAiTools.add(oaiTool);
        }
        return openAiTools;
    }

    /**
     * Recover structured tool calls that a model emitted as plain text in the
     * replayed "[Tool call <name> <id>] {json}" shape. Text-form imitation
     * leaves result.toolCalls empty, so the agentic loop ends the turn silently
     * with no visible work done. The rescue only fires when the text parses,
     * the tool name is actually offered in the current tool list, and no real
     * structured calls arrived — and it strips the echoed text from the
     * response so it is not re-recorded as assistant prose (which would teach
     * the model to keep imitating the shape).
     *
     * @return rescued calls, or an empty list when nothing qualifies
     */
    List<ToolCallOutput> rescueTextEncodedToolCalls(StreamResult result, ArrayNode toolDefs) {
        List<ToolCallOutput> rescued = new ArrayList<>();
        if (result == null || result.failed || result.cancelled || !result.toolCalls.isEmpty()
                || result.text == null || result.text.isBlank()
                || toolDefs == null || toolDefs.isEmpty()) {
            return rescued;
        }
        Set<String> offeredTools = new LinkedHashSet<>();
        for (JsonNode toolDef : toolDefs) {
            String name = toolDef.path("name").asText("");
            if (!name.isBlank()) offeredTools.add(name);
        }
        if (offeredTools.isEmpty()) return rescued;

        String text = result.text;
        int searchFrom = 0;
        int firstRescueStart = -1;
        while (true) {
            int lineStart = text.indexOf("[Tool call ", searchFrom);
            if (lineStart < 0) break;
            int idStart = lineStart + "[Tool call ".length();
            int space = text.indexOf(' ', idStart);
            int bracketEnd = text.indexOf(']', idStart);
            if (space < 0 || bracketEnd < 0 || space >= bracketEnd) break;
            String toolName = text.substring(idStart, space).trim();
            String callId = text.substring(space + 1, bracketEnd).trim();
            if (toolName.isEmpty() || !offeredTools.contains(toolName)) {
                searchFrom = idStart;
                continue;
            }
            int braceStart = text.indexOf('{', bracketEnd);
            if (braceStart < 0) break;
            int braceEnd = matchingJsonEnd(text, braceStart);
            if (braceEnd < 0) break;
            try {
                JsonNode arguments = objectMapper.readTree(text.substring(braceStart, braceEnd));
                ToolCallOutput call = new ToolCallOutput();
                call.id = callId.isEmpty() ? "call_" + rescued.size() : callId;
                call.name = toolName;
                call.arguments = arguments;
                rescued.add(call);
                if (firstRescueStart < 0) firstRescueStart = lineStart;
            } catch (Exception ignored) {
                // Not a parseable tool call — leave the text alone.
            }
            searchFrom = braceEnd;
        }
        if (!rescued.isEmpty() && firstRescueStart >= 0) {
            // Keep any genuine prose before the first echoed call; drop the echo.
            result.text = text.substring(0, firstRescueStart).stripTrailing();
        }
        return rescued;
    }

    /** Index just past the JSON object starting at {@code openBrace}, or -1. */
    private static int matchingJsonEnd(String text, int openBrace) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = openBrace; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
            } else if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) return i + 1;
            }
        }
        return -1;
    }

    private void parseOpenAiStream(java.io.InputStream inputStream, StreamResult result) throws Exception {
        OpenAiChatStreamDecoder.State state = new OpenAiChatStreamDecoder.State();
        try {
            OpenAiChatStreamDecoder.decode(inputStream, objectMapper, this::isCancelled,
                    new OpenAiChatStreamDecoder.Listener() {
                        @Override public void onText(String text) {
                            printStreamingChunk(text);
                            result.text += text;
                        }

                        @Override public void onRefusal(String refusal) {
                            result.refusalDetected = true;
                            printStreamingChunk(refusal);
                            result.text += refusal;
                        }

                        @Override public void onReasoning(String reasoning) {
                            printThinkingChunk(reasoning);
                        }

                        @Override public void onToolInputDelta(String delta) {
                            reportToolInputDelta(delta);
                        }

                        @Override public void onUsage(JsonNode usage) {
                            readOpenAiCompatibleUsage(usage, result);
                            if ("xai".equals(config.getProvider())
                                    && usage.hasNonNull("prompt_tokens")
                                    && usage.hasNonNull("completion_tokens")
                                    && usage.hasNonNull("total_tokens")) {
                                // Only add reasoning when xAI's wire total proves
                                // it is excluded from completion_tokens.
                                long reasoning = usageCount(usage.path("completion_tokens_details"),
                                        "reasoning_tokens", 0L);
                                long uncounted = usageCount(usage, "total_tokens", 0L)
                                        - usageCount(usage, "prompt_tokens", 0L) - result.outputTokens;
                                if (reasoning > 0L && uncounted == reasoning) {
                                    result.outputTokens += reasoning;
                                }
                            }
                        }

                        @Override public void onError(JsonNode error) {
                            // Classification and routed-provider diagnostics remain
                            // host policy, not transport-engine behavior.
                            result.responseStarted |= !state.toolCalls.isEmpty();
                            appendProtocolError(result,
                                    error.path("message").asText("Unknown provider error")
                                            + ProviderResponseFailure.upstreamDetail(error),
                                    error.toString());
                        }

                        @Override public void onFinish(String finishReason) {
                            syncOpenAiStreamFlags(state, result);
                            result.terminalEventSeen |= finishReason != null && !finishReason.isBlank();
                            result.refusalDetected |= "content_filter".equals(finishReason)
                                    || "sensitive".equals(finishReason);
                            result.truncatedDetected |= "length".equals(finishReason)
                                    || "model_context_window_exceeded".equals(finishReason);
                        }

                        @Override public void onTerminalChunk() {
                            // Also review trailing chunks without a finish_reason: a late
                            // refusal must render before subsequent text, as in the old parser.
                            syncOpenAiStreamFlags(state, result);
                            result.responseStarted |= !state.toolCalls.isEmpty();
                            finishGenerationOutcome(result);
                        }
                    }, state);
            syncOpenAiStreamFlags(state, result);
            if (!result.silentStreamDrop) finishGenerationOutcome(result);
        } finally {
            // Never replace host text with state.text: callbacks have already
            // streamed it and may have appended refusal/error diagnostics.
            // Preserve flags and any finalized calls even if a later read fails.
            syncOpenAiStreamFlags(state, result);
            if (!result.failed && !result.refusalDetected && !result.truncatedDetected
                    && !state.protocolError) {
                for (OpenAiChatStreamDecoder.ToolCall call : state.toolCalls) {
                    ToolCallOutput output = new ToolCallOutput();
                    output.id = call.id();
                    output.name = call.name();
                    output.arguments = call.arguments();
                    result.toolCalls.add(output);
                }
            }
        }
    }

    private static void syncOpenAiStreamFlags(OpenAiChatStreamDecoder.State state, StreamResult result) {
        result.cancelled |= state.cancelled;
        result.refusalDetected |= state.refusalDetected;
        result.truncatedDetected |= state.truncatedDetected;
        result.terminalEventSeen |= state.terminalEventSeen;
        result.silentStreamDrop |= state.silentStreamDrop;
    }

    // ========================================================================
    // Anthropic Messages API
    // ========================================================================

    private StreamResult streamAnthropic(String userMessage, String systemPrompt,
                                          ArrayNode toolDefs, List<ToolCallResultInput> toolResults,
                                          String effectiveModel,
                                          List<AttachmentInput> attachments, OAuthProviderFlow.RequestAuth retryAuth) {
        StreamResult result = new StreamResult();

        try {
            OAuthProviderFlow.RequestAuth auth = retryAuth != null ? retryAuth : config.resolveRequestAuth();
            ObjectNode request = objectMapper.createObjectNode();
            request.put("model", effectiveModel);
            // The main chat session resolves its real output ceiling from the model
            // catalog (setWireMaxOutputTokens, refreshed with the compaction budget).
            // Honor it the same way the OpenAI chat path does; the old static 8192
            // clamp cut large tool_use blocks mid-arguments, so the outer replay loop
            // regenerated the identical truncated response until its budget died.
            // Anthropic requires max_tokens on every request, so an unknown model
            // keeps the 8192 fallback rather than sending an unsized ceiling.
            ArrayNode anthropicMessages = buildAnthropicMessages(userMessage, toolResults, attachments);
            int anthropicOutputLimit = wireMaxOutputTokens > 0
                    ? wireMaxTokens(wireMaxOutputTokens, contextWindowTokens,
                            estimateRequestInputTokens(anthropicMessages, toolDefs))
                    : 8192;
            request.put("max_tokens", Math.max(1_024, anthropicOutputLimit));
            request.put("stream", true);
            boolean fastMode = config.useFastMode(effectiveModel);
            applyFastMode(request, effectiveModel);

            String nativeRouteKey = "anthropic:" + effectiveModel;

            String effectiveSystem = effectiveAnthropicSystemPrompt(auth, systemPrompt);
            if (!effectiveSystem.isBlank()) request.put("system", effectiveSystem);

            ArrayNode messages = anthropicMessages;
            request.set("messages", messages);

            if (toolDefs != null && toolDefs.size() > 0) {
                ArrayNode anthropicTools = convertToolDefsToAnthropic(toolDefs);
                if (anthropicTools.size() > 0) {
                    request.set("tools", anthropicTools);
                }
            }
            String contextBeta = applyAnthropicContextManagement(request, effectiveModel, auth);
            boolean nativeCompaction = contextBeta.contains("compact-2026-01-12");
            boolean clearing = contextBeta.contains(ANTHROPIC_CONTEXT_BETA);
            applyAnthropicPromptCacheControl(request);

            String baseUrl = config.resolveBaseUrl(auth);

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/v1/messages"))
                    .header("Content-Type", "application/json")
                    .header("anthropic-version", "2023-06-01")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(sanitizeAnthropicRequest(request))))
                    .timeout(connectivityPolicy().requestTimeout());
            applyAnthropicAuthentication(requestBuilder, auth, config.getProvider(),
                    "github-copilot".equals(config.getProvider()));
            if (!contextBeta.isEmpty() || fastMode) {
                String beta = contextBeta;
                if (fastMode) beta += (beta.isEmpty() ? "" : ",") + "fast-mode-2026-02-01";
                requestBuilder.setHeader("anthropic-beta",
                        mergeHeaderValue(auth, "anthropic-beta", beta));
            }
            applyProviderRequestHeaders(requestBuilder, userMessage);
            HttpRequest httpRequest = requestBuilder.build();

            // A stream that closes mid-answer with visible text is resumed with a
            // bounded continuation pass (the same contract as the OpenAI route's
            // silent-drop resume) instead of surfacing a failed turn.
            int resumePass = 0;
            while (true) {
                HttpResponse<java.io.InputStream> response = httpClient().send(
                        httpRequest, HttpResponse.BodyHandlers.ofInputStream());

                if (response.statusCode() != 200) {
                    if (response.statusCode() == 401) {
                        recordUnauthorizedResponse(result, response.body(), auth);
                        return result;
                    }
                    String body = readResponseBody(response.body());
                    if (recordKnownProviderFailure(result, response.statusCode(), body, response.headers())) return result;
                    if (clearing && (response.statusCode() == 400 || response.statusCode() == 422)
                            && !isContextOverflowFailure(response.statusCode(), body)
                            && (body.contains("clear_tool_uses_20250919") || body.contains(ANTHROPIC_CONTEXT_BETA))) {
                        AnthropicCapabilityKey key = anthropicCapabilityKey(effectiveModel, auth);
                        AnthropicContextCapabilities previous = anthropicContextCapabilities.getOrDefault(
                                key, AnthropicContextCapabilities.NONE);
                        anthropicContextCapabilities.put(key, new AnthropicContextCapabilities(previous.summarize(), false));
                        return streamAnthropic(userMessage, systemPrompt, toolDefs, toolResults, effectiveModel, attachments, auth);
                    }
                    if (nativeCompaction && (response.statusCode() == 400
                            || response.statusCode() == 404 || response.statusCode() == 422)
                            && !isContextOverflowFailure(response.statusCode(), body)) {
                        unavailableNativeCompactionRoutes.add(nativeRouteKey);
                        return streamAnthropic(
                                userMessage, systemPrompt, toolDefs, toolResults,
                                effectiveModel, attachments, auth);
                    }
                    String error = extractErrorMessage(body) + ProviderResponseFailure.diagnostics(body, response.headers());
                    String finalMessage = "[Anthropic API error " + response.statusCode()
                            + ": " + error + "]";
                    if (isContextOverflowFailure(response.statusCode(), body)) {
                        appendProviderFailure(
                                result, response.statusCode(), body, finalMessage, false);
                        return result;
                    }
                    if (recordHttpConnectivityFailure(
                            result, response.statusCode(), response.headers(),
                            "Anthropic HTTP " + response.statusCode() + ": " + error,
                            finalMessage)) {
                        return result;
                    }
                    appendProviderFailure(
                            result, response.statusCode(), body, finalMessage, false);
                    return result;
                }

                // The flag belongs to THIS pass: a prior pass's drop must not leak
                // into a continuation that completed cleanly.
                result.silentStreamDrop = false;
                parseAnthropicStream(guardResponseStream(response.body()), result);
                result.toolCalls.addAll(rescueTextEncodedToolCalls(result, toolDefs));

                // A length cutoff (stop_reason max_tokens / context window) is not a
                // connection failure: replaying the whole request truncates identically
                // and burns a full generation each outer retry. Continue from the
                // partial answer instead — the same local continuation contract as the
                // mid-stream drop resume — as long as no incomplete tool call was
                // discarded (those must be re-run from scratch) and the provider did
                // not refuse (a policy refusal is terminal).
                if (result.truncatedDetected && !result.refusalDetected
                        && !result.truncatedWithIncompleteToolUse && !result.cancelled
                        && !result.toolCalls.isEmpty()) {
                    // The cut landed after complete tool_use blocks: those calls are
                    // valid and executable. Hand them to the agentic loop — executing
                    // them and letting the next request continue the turn IS the
                    // retry. Replaying from scratch would discard the calls only to
                    // truncate at the same output limit again.
                    result.failed = false;
                    result.failureKind = null;
                    result.failureMessage = null;
                    result.failureStatusCode = 0;
                    result.truncatedDetected = false;
                    break;
                }
                if (result.truncatedDetected && !result.refusalDetected
                        && !result.truncatedWithIncompleteToolUse
                        && !result.cancelled && result.toolCalls.isEmpty()
                        && resumePass < ANTHROPIC_LENGTH_CUTOFF_RESUME_ATTEMPTS) {
                    resumePass++;
                    result.failed = false;
                    result.failureKind = null;
                    result.failureMessage = null;
                    result.failureStatusCode = 0;
                    result.truncatedDetected = false;
                    emitConnectivityEvent(new ConnectivityEvent(
                            config.getProvider(), resumePass,
                            ANTHROPIC_LENGTH_CUTOFF_RESUME_ATTEMPTS, Duration.ofSeconds(1),
                            "response hit the output length limit; asking the "
                                    + "model to continue from where it stopped"));
                    try {
                        Thread.sleep(Math.min(1_000L, connectivityPolicy().initialBackoff().toMillis()));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    // The Messages API requires user-after-alternating-roles: the
                    // continuation nudge must follow the partial answer as an
                    // assistant turn.
                    ObjectNode partialMsg = messages.addObject();
                    partialMsg.put("role", "assistant");
                    ArrayNode partialContent = partialMsg.putArray("content");
                    ObjectNode partialText = partialContent.addObject();
                    partialText.put("type", "text");
                    partialText.put("text", result.text);
                    ObjectNode continueMsg = messages.addObject();
                    continueMsg.put("role", "user");
                    continueMsg.put("content",
                            "Your previous response hit the output length limit. Continue "
                                    + "exactly where you stopped without repeating earlier text. "
                                    + "If it was already complete, reply DONE.");
                    request.set("messages", messages);
                    requestBuilder = HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/v1/messages"))
                            .header("Content-Type", "application/json")
                            .header("anthropic-version", "2023-06-01")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(sanitizeAnthropicRequest(request))))
                    .timeout(connectivityPolicy().requestTimeout());
            applyAnthropicAuthentication(requestBuilder, auth, config.getProvider(),
                            "github-copilot".equals(config.getProvider()));
                    if (!contextBeta.isEmpty() || fastMode) {
                        String beta = contextBeta;
                        if (fastMode) beta += (beta.isEmpty() ? "" : ",") + "fast-mode-2026-02-01";
                        requestBuilder.setHeader("anthropic-beta",
                                mergeHeaderValue(auth, "anthropic-beta", beta));
                    }
                    applyProviderRequestHeaders(requestBuilder, userMessage);
                    httpRequest = requestBuilder.build();
                    continue;
                }

                if (result.silentStreamDrop && !result.cancelled && !result.failed
                        && result.toolCalls.isEmpty()
                        && resumePass < ANTHROPIC_MID_STREAM_RESUME_ATTEMPTS) {
                    resumePass++;
                    emitConnectivityEvent(new ConnectivityEvent(
                            config.getProvider(), resumePass,
                            ANTHROPIC_MID_STREAM_RESUME_ATTEMPTS, Duration.ofSeconds(1),
                            "connection closed mid-answer with partial text; asking the "
                                    + "model to continue"));
                    try {
                        Thread.sleep(Math.min(1_000L, connectivityPolicy().initialBackoff().toMillis()));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    // The Messages API requires user-after-alternating-roles: the
                    // continuation nudge must follow the partial answer as an
                    // assistant turn.
                    ObjectNode partialMsg = messages.addObject();
                    partialMsg.put("role", "assistant");
                    ArrayNode partialContent = partialMsg.putArray("content");
                    ObjectNode partialText = partialContent.addObject();
                    partialText.put("type", "text");
                    partialText.put("text", result.text);
                    ObjectNode continueMsg = messages.addObject();
                    continueMsg.put("role", "user");
                    continueMsg.put("content",
                            "Your previous response was cut off by a connection drop. Continue "
                                    + "exactly where you stopped without repeating earlier text. "
                                    + "If it was already complete, reply DONE.");
                    request.set("messages", messages);
                    requestBuilder = HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/v1/messages"))
                            .header("Content-Type", "application/json")
                            .header("anthropic-version", "2023-06-01")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(sanitizeAnthropicRequest(request))))
                    .timeout(connectivityPolicy().requestTimeout());
            applyAnthropicAuthentication(requestBuilder, auth, config.getProvider(),
                            "github-copilot".equals(config.getProvider()));
                    if (!contextBeta.isEmpty() || fastMode) {
                        String beta = contextBeta;
                        if (fastMode) beta += (beta.isEmpty() ? "" : ",") + "fast-mode-2026-02-01";
                        requestBuilder.setHeader("anthropic-beta",
                                mergeHeaderValue(auth, "anthropic-beta", beta));
                    }
                    applyProviderRequestHeaders(requestBuilder, userMessage);
                    httpRequest = requestBuilder.build();
                    continue;
                }
                if (result.silentStreamDrop && !result.cancelled && !result.failed) {
                    // The continuation also dropped (or the budget ran out): keep the
                    // partial answer but mark the turn so it is not presented as done.
                    result.failed = true;
                    result.failureKind = FailureKind.PROVIDER_ERROR;
                    result.failureMessage = "[Anthropic connection closed mid-answer; kept the "
                            + "partial response after " + resumePass + " resume attempt"
                            + (resumePass == 1 ? "" : "s") + "]";
                }
                break;
            }

            if (!result.cancelled && !result.failed && result.nativeCompactionSummary != null
                    && !result.nativeCompactionSummary.isBlank()) {
                // Anthropic ignores all messages before the latest compaction
                // block; remove them locally so the next HTTP request is small too.
                conversationHistory.clear();
            } else if (!result.cancelled && (!result.failed || isGenerationStopped(result))) {
                ObjectNode toolResultMessage = createAnthropicToolResultMessage(toolResults);
                if (toolResultMessage != null) conversationHistory.add(toolResultMessage);
            }

            // Track in conversation history only after a completed stream.
            if (!result.cancelled && !result.failed && result.nativeCompactionSummary == null
                    && (userMessage != null || !attachments.isEmpty())) {
                conversationHistory.add(anthropicUserMessage(userMessage, attachments));
            }

            if (!result.cancelled && !result.failed
                    && (!result.text.isEmpty() || !result.toolCalls.isEmpty()
                    || (result.nativeCompactionSummary != null
                    && !result.nativeCompactionSummary.isBlank()))) {
                ObjectNode assistantMsg = objectMapper.createObjectNode();
                assistantMsg.put("role", "assistant");
                ArrayNode content = objectMapper.createArrayNode();
                if (result.nativeCompactionSummary != null
                        && !result.nativeCompactionSummary.isBlank()) {
                    ObjectNode compactionBlock = objectMapper.createObjectNode();
                    compactionBlock.put("type", "compaction");
                    compactionBlock.put("content", result.nativeCompactionSummary);
                    content.add(compactionBlock);
                }
                if (!result.text.isEmpty()) {
                    ObjectNode textBlock = objectMapper.createObjectNode();
                    textBlock.put("type", "text");
                    textBlock.put("text", result.text);
                    content.add(textBlock);
                }
                for (ToolCallOutput tc : result.toolCalls) {
                    ObjectNode toolUseBlock = objectMapper.createObjectNode();
                    toolUseBlock.put("type", "tool_use");
                    toolUseBlock.put("id", tc.id);
                    toolUseBlock.put("name", tc.name);
                    toolUseBlock.set("input", tc.arguments != null && tc.arguments.isObject()
                            ? tc.arguments : objectMapper.createObjectNode());
                    content.add(toolUseBlock);
                }
                assistantMsg.set("content", content);
                conversationHistory.add(assistantMsg);
            }

        } catch (Exception e) {
            recordStreamFailure(result, e, "[Error: ");
        }

        return result;
    }

    private String effectiveAnthropicSystemPrompt(
            OAuthProviderFlow.RequestAuth auth, String systemPrompt) {
        boolean anthropicOAuth = auth != null && auth.oauth()
                && "anthropic".equalsIgnoreCase(config.getProvider());
        if (!anthropicOAuth) return systemPrompt == null ? "" : systemPrompt;
        String identity = "You are Claude Code, Anthropic's official CLI for Claude.";
        return systemPrompt == null || systemPrompt.isBlank()
                ? identity : identity + "\n\n" + systemPrompt;
    }

    private static void applyHeaders(
            HttpRequest.Builder builder,
            OAuthProviderFlow.RequestAuth auth) {
        if (auth != null) {
            auth.headers().forEach(builder::setHeader);
        }
    }

    private static void applyBearerAuthentication(
            HttpRequest.Builder builder,
            OAuthProviderFlow.RequestAuth auth) {
        applyTokenAuthentication(builder, auth, "Authorization", "Bearer ");
        applyHeaders(builder, auth);
    }

    private static void applyAnthropicAuthentication(
            HttpRequest.Builder builder,
            OAuthProviderFlow.RequestAuth auth,
            String provider,
            boolean bearerFallback) {
        // Never send a Messages request without a credential: the API would
        // answer with a bare 401 instead of naming the route that has none.
        if (auth == null) {
            throw ChatConfig.missingCredential(provider);
        }
        if (!hasHeader(auth.headers(), "Authorization")
                && !hasHeader(auth.headers(), "x-api-key")) {
            applyTokenAuthentication(builder, auth,
                    bearerFallback ? "Authorization" : "x-api-key",
                    bearerFallback ? "Bearer " : "");
        }
        applyHeaders(builder, auth);
    }

    private static void applyTokenAuthentication(
            HttpRequest.Builder builder,
            OAuthProviderFlow.RequestAuth auth,
            String headerName) {
        applyTokenAuthentication(builder, auth, headerName, "");
    }

    private static void applyTokenAuthentication(
            HttpRequest.Builder builder,
            OAuthProviderFlow.RequestAuth auth,
            String headerName,
            String prefix) {
        if (auth == null || auth.token() == null || auth.token().isBlank()
                || hasHeader(auth.headers(), headerName)) {
            return;
        }
        builder.header(headerName, prefix + auth.token());
    }

    private static String mergeHeaderValue(
            OAuthProviderFlow.RequestAuth auth, String headerName, String value) {
        String existing = auth == null ? null : auth.headers().entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(headerName))
                .map(Map.Entry::getValue)
                .findFirst().orElse(null);
        if (existing == null || existing.isBlank()) return value;
        return java.util.Arrays.stream(existing.split(","))
                .map(String::trim)
                .anyMatch(value::equalsIgnoreCase)
                ? existing : existing + "," + value;
    }

    private static boolean hasHeader(Map<String, String> headers, String expectedName) {
        return headers.keySet().stream().anyMatch(name -> name.equalsIgnoreCase(expectedName));
    }

    private void applyProviderRequestHeaders(
            HttpRequest.Builder builder,
            String userMessage) {
        String cacheSessionId = activePromptCacheSessionId();
        if (cacheSessionId != null) {
            switch (config.promptCacheCapabilities().sessionAffinity()) {
                case XAI_CONVERSATION_HEADER ->
                        builder.setHeader("x-grok-conv-id", cacheSessionId);
                case OPENROUTER_SESSION_HEADER ->
                        builder.setHeader("x-session-id", cacheSessionId);
                default -> {
                    // Body-based affinity and provider-owned sessions are handled elsewhere.
                }
            }
        }
        if ("github-copilot".equals(config.getProvider())) {
            builder.setHeader("User-Agent", "GitHubCopilotChat/0.35.0");
            builder.setHeader("Editor-Version", "vscode/1.107.0");
            builder.setHeader("Editor-Plugin-Version", "copilot-chat/0.35.0");
            builder.setHeader("Copilot-Integration-Id", "vscode-chat");
            builder.setHeader("X-Initiator", userMessage == null ? "agent" : "user");
            builder.setHeader("Openai-Intent", "conversation-edits");
        }
    }

    private ArrayNode buildAnthropicMessages(
            String userMessage, List<ToolCallResultInput> toolResults) {
        return buildAnthropicMessages(userMessage, toolResults, List.of());
    }

    ArrayNode buildAnthropicMessages(
            String userMessage, List<ToolCallResultInput> toolResults,
            List<AttachmentInput> attachments) {
        ArrayNode messages = objectMapper.createArrayNode();

        // Previous history — copied, never mutated. The stored nodes back the
        // restore/replay invariants ("a failed summary never changes history"),
        // so the coercion and replay-shape normalization below must not write
        // through to them; every send re-applies both to a fresh copy.
        for (ObjectNode msg : conversationHistory) {
            ObjectNode copy = msg.deepCopy();
            coerceAnthropicToolInputs(copy);
            messages.add(copy);
        }
        normalizeAnthropicReplayShapes(messages);

        // Tool results
        ObjectNode toolResultMessage = createAnthropicToolResultMessage(toolResults);
        if (toolResultMessage != null) messages.add(toolResultMessage);

        // Current user message
        if (userMessage != null || !attachments.isEmpty()) {
            messages.add(anthropicUserMessage(userMessage, attachments));
        }

        // Native clear_tool_uses may remove the inline original independently of
        // our duplicate receipt. Keep full evidence whenever native edits are armed,
        // while still capping rolling inline tool screenshots.
        return nativeCompactionTriggerTokens > 0
                ? pruneToolImages(MemoryContextProjection.project(messages), resolveMaxToolImages())
                : projectRequestHistory(messages);
    }

    /**
     * Anthropic requires every assistant {@code tool_use} content block's
     * {@code input} to be a JSON object; anything else (a scalar or {@code null}
     * recorded by an earlier version, a cross-route replay, or a text-encoded
     * rescue) 400-rejects the whole request ("messages.N.content.M.tool_use.input:
     * Input should be an object"). Restored/replayed history bypasses the live
     * write sites, so the wire build coerces every message copy it projects.
     */
    private void coerceAnthropicToolInputs(ObjectNode message) {
        if (!"assistant".equals(message.path("role").asText(""))) return;
        JsonNode content = message.get("content");
        if (content == null || !content.isArray()) return;
        for (JsonNode block : content) {
            if (!block.isObject() || !"tool_use".equals(block.path("type").asText(""))) continue;
            JsonNode input = block.get("input");
            if (input == null || !input.isObject()) ((ObjectNode) block).set("input", objectMapper.createObjectNode());
        }
    }

    /**
     * Replay-shaped history must serialize byte-identically to the live wire
     * history, or the provider's prompt cache misses from the first divergent
     * message and the entire conversation re-prefills as one cache write —
     * measured at ~520K tokens on the first send after every resume, compaction
     * and failure repair. The live write sites store every message as
     * block-array content ({@link #anthropicUserMessage}, the assistant append)
     * and emit one assistant message per turn carrying both the prose and its
     * {@code tool_use} blocks, while the replay sites ({@link #addToHistory},
     * {@link #addReplayedToolCalls}) store plain-string text and split an
     * assistant turn into a text-only message plus a tool_use-only message.
     * Normalize both here — at the single wire build every Anthropic send
     * passes — so every replay entry point resends the live shape without each
     * caller knowing the route.
     */
    private void normalizeAnthropicReplayShapes(ArrayNode messages) {
        for (int i = 0; i < messages.size(); i++) {
            JsonNode node = messages.get(i);
            if (!node.isObject()) continue;
            ObjectNode message = (ObjectNode) node;
            JsonNode content = message.get("content");
            if (content == null || !content.isTextual() || content.asText().isEmpty()) continue;
            ObjectNode block = objectMapper.createObjectNode();
            block.put("type", "text");
            block.put("text", content.asText());
            ArrayNode blocks = objectMapper.createArrayNode();
            blocks.add(block);
            message.set("content", blocks);
        }
        // One assistant turn per live write: merge adjacent assistant messages
        // (replayed prose followed by its tool_use envelope) into a single
        // content array, preserving block order. Live history never holds two
        // consecutive assistant messages, so this only reshapes replay.
        for (int i = 0; i < messages.size() - 1; ) {
            JsonNode currentNode = messages.get(i);
            JsonNode nextNode = messages.get(i + 1);
            if (!currentNode.isObject() || !nextNode.isObject()
                    || !"assistant".equals(currentNode.path("role").asText(""))
                    || !"assistant".equals(nextNode.path("role").asText(""))) {
                i++;
                continue;
            }
            JsonNode currentContent = currentNode.get("content");
            JsonNode nextContent = nextNode.get("content");
            if (currentContent != null && currentContent.isArray()
                    && nextContent != null && nextContent.isArray()) {
                ((ArrayNode) currentContent).addAll((ArrayNode) nextContent);
                messages.remove(i + 1);
            } else {
                i++;
            }
        }
    }

    /**
     * The complete Messages API request validator, applied to the serialized
     * request at every Anthropic send point. Covers every schema-level
     * rejection the documented request grammar allows for what this client
     * emits, so a single pass — not a per-field chase — owns conformance:
     * <ul>
     *   <li>{@code tool_use}: {@code input} coerced to an object; {@code id}
     *       transliterated to the documented {@code ^[a-zA-Z0-9_-]+$} pattern
     *       (the same mapping repairs every paired {@code tool_result}
     *       {@code tool_use_id}); missing {@code name} filled.</li>
     *   <li>{@code tool_result}: missing {@code content} becomes an empty
     *       string; non-string scalar content is stringified.</li>
     *   <li>{@code text}: empty or missing {@code text} is dropped (the API
     *       requires minLength 1); a message left with an empty content array
     *       and no tool blocks gets a placeholder text block so the array is
     *       never serialized empty.</li>
     *   <li>{@code thinking} blocks pass through untouched — the API requires
     *       them returned unmodified with their signatures intact.</li>
     * </ul>
     * Message pairing: a {@code tool_use} whose result is missing from the
     * immediately-next message — a turn that died after the model emitted the
     * call (cancellation, provider error, crash) — is answered with a
     * synthesized errored {@code tool_result} so the stored history stays
     * replayable instead of poisoning every later request. Role alternation
     * remains a semantic invariant the agentic loop owns; this method never
     * removes messages.
     */
    ObjectNode sanitizeAnthropicRequest(ObjectNode request) {
        JsonNode messages = request.get("messages");
        if (messages == null || !messages.isArray()) return request;
        Map<String, String> idRepairs = new HashMap<>();
        for (JsonNode messageNode : messages) {
            if (!messageNode.isObject()) continue;
            ObjectNode message = (ObjectNode) messageNode;
            JsonNode content = message.get("content");
            if (content == null) continue;
            if (content.isTextual()) continue;
            if (!content.isArray()) continue;
            ArrayNode blocks = (ArrayNode) content;
            boolean hasToolBlock = false;
            for (int i = 0; i < blocks.size(); i++) {
                JsonNode blockNode = blocks.get(i);
                if (!blockNode.isObject()) continue;
                ObjectNode block = (ObjectNode) blockNode;
                String type = block.path("type").asText("");
                switch (type) {
                    case "tool_use" -> {
                        hasToolBlock = true;
                        JsonNode input = block.get("input");
                        if (input == null || !input.isObject()) {
                            block.set("input", objectMapper.createObjectNode());
                        }
                        String id = block.path("id").asText("");
                        if (!id.matches("[a-zA-Z0-9_-]+")) {
                            String repaired = id.replaceAll("[^a-zA-Z0-9_-]", "_");
                            if (repaired.isBlank()) repaired = "toolu_repaired_" + i;
                            idRepairs.put(id, repaired);
                            block.put("id", repaired);
                        }
                        if (!block.hasNonNull("name") || block.path("name").asText("").isBlank()) {
                            block.put("name", "unknown_tool");
                        }
                    }
                    case "tool_result" -> {
                        hasToolBlock = true;
                        String toolUseId = block.path("tool_use_id").asText("");
                        if (!toolUseId.matches("[a-zA-Z0-9_-]+")) {
                            String repaired = toolUseId.replaceAll("[^a-zA-Z0-9_-]", "_");
                            if (repaired.isBlank()) repaired = "toolu_repaired_result_" + i;
                            idRepairs.put(toolUseId, repaired);
                            block.put("tool_use_id", repaired);
                        }
                        JsonNode resultContent = block.get("content");
                        if (resultContent == null || resultContent.isNull()) {
                            block.put("content", "");
                        } else if (!resultContent.isTextual() && !resultContent.isArray()) {
                            block.put("content", resultContent.asText(""));
                        }
                    }
                    case "text" -> {
                        JsonNode text = block.get("text");
                        if (text == null || !text.isTextual() || text.asText("").isEmpty()) {
                            blocks.remove(i);
                            i--;
                        }
                    }
                    default -> {
                        // thinking, redacted_thinking, image, document and
                        // server-tool blocks pass through unmodified.
                    }
                }
            }
            if (blocks.isEmpty() && !hasToolBlock) {
                ObjectNode placeholder = blocks.addObject();
                placeholder.put("type", "text");
                placeholder.put("text", "(no content)");
            }
        }
        for (Map.Entry<String, String> repair : idRepairs.entrySet()) {
            for (JsonNode messageNode : messages) {
                if (!messageNode.isObject()) continue;
                JsonNode content = messageNode.get("content");
                if (content == null || !content.isArray()) continue;
                for (JsonNode blockNode : content) {
                    if (!blockNode.isObject()) continue;
                    ObjectNode block = (ObjectNode) blockNode;
                    if ("tool_result".equals(block.path("type").asText(""))
                            && repair.getKey().equals(block.path("tool_use_id").asText(""))) {
                        block.put("tool_use_id", repair.getValue());
                    }
                }
            }
        }
        answerOrphanedAnthropicToolUses((ArrayNode) messages);
        return request;
    }

    /** Anthropic rejects a {@code tool_use} whose {@code tool_result} is not in
     * the immediately-next message — the exact residue a turn leaves when it
     * dies between emitting the call and executing it (cancellation, provider
     * error, truncation replay). Rather than dropping history, answer every
     * unanswered call with an errored {@code tool_result} carrying a stable
     * "turn aborted" message: the provider sees a well-formed conversation and
     * the model learns the call never ran. Runs on the sanitized wire copy, so
     * the stored history and the prompt-cache prefix stay untouched. */
    private void answerOrphanedAnthropicToolUses(ArrayNode messages) {
        Set<String> answered = new HashSet<>();
        for (int m = 0; m < messages.size(); m++) {
            JsonNode messageNode = messages.get(m);
            if (!messageNode.isObject()) continue;
            JsonNode content = messageNode.path("content");
            if (!content.isArray()) continue;
            List<ObjectNode> unanswered = null;
            for (JsonNode blockNode : content) {
                if (!blockNode.isObject()) continue;
                ObjectNode block = (ObjectNode) blockNode;
                String type = block.path("type").asText("");
                if ("tool_use".equals(type)) {
                    String id = block.path("id").asText("");
                    if (!id.isEmpty() && !answered.contains(id)) {
                        if (unanswered == null) unanswered = new ArrayList<>();
                        unanswered.add(block);
                    }
                } else if ("tool_result".equals(type)) {
                    String toolUseId = block.path("tool_use_id").asText("");
                    if (!toolUseId.isEmpty()) answered.add(toolUseId);
                }
            }
            if (unanswered == null || m + 1 >= messages.size()) continue;
            JsonNode nextNode = messages.get(m + 1);
            if (!nextNode.isObject() || !"user".equals(nextNode.path("role").asText(""))) continue;
            JsonNode nextContent = nextNode.path("content");
            if (!nextContent.isArray()) continue;
            // Anthropic requires every tool_result to precede any text in the
            // answering user message: synthesized results go right after the
            // message's existing leading results (which keep their positions)
            // and ahead of the user's own text, in call order.
            int insertAt = 0;
            while (insertAt < nextContent.size()
                    && "tool_result".equals(nextContent.get(insertAt).path("type").asText(""))) {
                insertAt++;
            }
            for (ObjectNode toolUse : unanswered) {
                boolean paired = false;
                for (JsonNode nextBlock : nextContent) {
                    if (nextBlock.isObject()
                            && "tool_result".equals(nextBlock.path("type").asText(""))
                            && toolUse.path("id").asText("")
                                    .equals(nextBlock.path("tool_use_id").asText(""))) {
                        paired = true;
                        break;
                    }
                }
                if (!paired) {
                    ObjectNode synthesized = objectMapper.createObjectNode();
                    synthesized.put("type", "tool_result");
                    synthesized.put("tool_use_id", toolUse.path("id").asText(""));
                    synthesized.put("content",
                            "[tool execution was aborted before it ran: the owning turn did not complete]");
                    synthesized.put("is_error", true);
                    ((ArrayNode) nextContent).insert(insertAt++, synthesized);
                }
            }
        }
    }

    /** Tool names must match the documented {@code ^[a-zA-Z0-9_-]{1,128}$}; MCP and
     * dynamic registrations can ship anything else, and one bad name rejects the
     * whole request. Transliteration keeps the name recognizable and stable. */
    private static String sanitizeAnthropicToolName(String name, int index) {
        if (name == null) name = "";
        String repaired = name.replaceAll("[^a-zA-Z0-9_-]", "_");
        if (repaired.length() > 128) repaired = repaired.substring(0, 128);
        if (repaired.isBlank()) repaired = "tool_" + index;
        return repaired;
    }

    private ObjectNode createAnthropicToolResultMessage(
            List<ToolCallResultInput> toolResults) {
        if (toolResults == null || toolResults.isEmpty()) return null;
        ObjectNode userMsg = objectMapper.createObjectNode();
        userMsg.put("role", "user");
        ArrayNode content = objectMapper.createArrayNode();
        for (ToolCallResultInput toolResult : toolResults) {
            ObjectNode block = objectMapper.createObjectNode();
            block.put("type", "tool_result");
            block.put("tool_use_id", toolResult.callId);
            if (toolResult.hasImageAttachments()) {
                block.set("content", buildAnthropicContentArray(
                        toolResult.output == null ? "" : toolResult.output, toolResult.attachments));
            } else {
                block.put("content", toolResult.output);
            }
            if (toolResult.isError) block.put("is_error", true);
            content.add(block);
        }
        userMsg.set("content", content);
        return userMsg;
    }

    private ArrayNode convertToolDefsToAnthropic(ArrayNode toolDefs) {
        ArrayNode anthropicTools = objectMapper.createArrayNode();
        int toolIndex = 0;
        for (JsonNode tool : toolDefs) {
            ObjectNode at = objectMapper.createObjectNode();
            at.put("name", sanitizeAnthropicToolName(tool.path("name").asText(""), toolIndex++));
            at.put("description", tool.path("description").asText());

            JsonNode params = tool.path("inputSchema");
            if (params != null && !params.isMissingNode()) {
                at.set("input_schema", sanitizeAnthropicInputSchema(params));
            } else {
                ObjectNode emptySchema = objectMapper.createObjectNode();
                emptySchema.put("type", "object");
                emptySchema.set("properties", objectMapper.createObjectNode());
                at.set("input_schema", emptySchema);
            }

            anthropicTools.add(at);
        }
        return anthropicTools;
    }

    /**
     * Anthropic validates custom-tool input schemas strictly against JSON Schema
     * draft 2020-12 and 400-rejects the whole request ("tools.N.custom.input_schema:
     * JSON schema is invalid") when a tool carries an older dialect or a shape its
     * validator refuses: a draft-07 {@code $schema}, draft-07 tuple validation
     * (array-form {@code items}), draft-04 boolean exclusiveMinimum/Maximum, a
     * schema object with {@code properties} but no {@code required}, duplicate
     * entries in {@code required} (unique strings are a 2020-12 MUST), or {@code oneOf}
     * where it documents only {@code anyOf}. Tool definitions come from CliTool
     * implementations and MCP servers, so they are normalized here at the single
     * Anthropic conversion point; the caller's schema is never mutated.
     */
    static JsonNode sanitizeAnthropicInputSchema(JsonNode schema) {
        if (schema == null || !schema.isObject()) return schema;
        return sanitizeSchemaNode(schema.deepCopy());
    }

    private static final String ANTHROPIC_SCHEMA_DIALECT =
            "https://json-schema.org/draft/2020-12/schema";

    private static JsonNode sanitizeSchemaNode(JsonNode node) {
        if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                array.set(i, sanitizeSchemaNode(array.get(i)));
            }
            return array;
        }
        if (!node.isObject()) return node;
        ObjectNode schema = (ObjectNode) node;

        // A non-2020-12 $schema makes the document the wrong dialect; removing it
        // lets the 2020-12 default (the only dialect Anthropic supports) apply.
        JsonNode dialect = schema.get("$schema");
        if (dialect != null && dialect.isTextual()
                && !ANTHROPIC_SCHEMA_DIALECT.equals(dialect.asText())) {
            schema.remove("$schema");
        }
        // Draft-04 spelled exclusive bounds as booleans beside minimum/maximum;
        // 2020-12 only accepts numeric bounds, so a stray boolean is dropped.
        if (schema.hasNonNull("exclusiveMinimum") && !schema.get("exclusiveMinimum").isNumber()) {
            schema.remove("exclusiveMinimum");
        }
        if (schema.hasNonNull("exclusiveMaximum") && !schema.get("exclusiveMaximum").isNumber()) {
            schema.remove("exclusiveMaximum");
        }
        // Draft-07 tuple validation used array-form items; 2020-12 spells it prefixItems.
        JsonNode items = schema.get("items");
        if (items != null && items.isArray()) {
            schema.remove("items");
            schema.set("prefixItems", items);
        }
        // 2020-12 requires required entries to be unique strings; MCP and external
        // tool sources have shipped duplicates that Anthropic 400-rejects wholesale.
        JsonNode required = schema.get("required");
        if (required != null && required.isArray() && required.size() > 0) {
            ArrayNode entries = (ArrayNode) required;
            Set<String> seen = new HashSet<>();
            for (int i = entries.size() - 1; i >= 0; i--) {
                JsonNode entry = entries.get(i);
                if (!entry.isTextual() || !seen.add(entry.asText())) entries.remove(i);
            }
        }        // Anthropic documents anyOf for alternative parameter shapes, not oneOf.
        JsonNode oneOf = schema.get("oneOf");
        if (oneOf != null && oneOf.isArray()) {
            schema.remove("oneOf");
            schema.set("anyOf", oneOf);
        }
        // Known-rejected shapes: "properties" without "required", and property
        // maps without "type": "object".
        if (schema.has("properties") && !schema.has("required")) {
            schema.putArray("required");
        }
        if (!schema.has("type") && schema.has("properties")) {
            schema.put("type", "object");
        }

        List<String> childNames = new ArrayList<>();
        schema.fieldNames().forEachRemaining(childNames::add);
        for (String name : childNames) {
            JsonNode child = schema.get(name);
            if (child != null && (child.isObject() || child.isArray())) {
                schema.set(name, sanitizeSchemaNode(child));
            }
        }
        return schema;
    }

    static void readAnthropicUsage(JsonNode usage, StreamResult result) {
        if (usage == null || !usage.isObject()) return;
        // Anthropic input is already exclusive of both cache categories. Delta
        // usage updates all four cumulative fields, not just output_tokens.
        result.inputTokens = usageCount(usage, "input_tokens", result.inputTokens);
        result.outputTokens = usageCount(usage, "output_tokens", result.outputTokens);
        result.cacheReadTokens = usageCount(usage, "cache_read_input_tokens", result.cacheReadTokens);
        result.cacheCreationTokens = usageCount(usage, "cache_creation_input_tokens", result.cacheCreationTokens);
        // cache_creation splits the writes by lifetime; absent means no split was reported.
        JsonNode lifetimes = usage.path("cache_creation");
        if (lifetimes.isObject()) {
            result.cacheWrite5mTokens = usageCount(lifetimes, "ephemeral_5m_input_tokens", result.cacheWrite5mTokens);
            result.cacheWrite1hTokens = usageCount(lifetimes, "ephemeral_1h_input_tokens", result.cacheWrite1hTokens);
        }
        // OpenCode's Messages models (Claude, Qwen) report their charge in this usage too.
        readReportedCharge(usage, result);
        JsonNode iterations = usage.path("iterations");
        if (!iterations.isArray()) return;
        // Anthropic excludes compaction iterations from top-level usage. The
        // iterations array is itself a snapshot, so a repeated delta replaces it.
        result.compactionInputTokens = 0L;
        result.compactionOutputTokens = 0L;
        result.compactionCacheReadTokens = 0L;
        result.compactionCacheCreationTokens = 0L;
        result.lastRequestInputTokens = iterations.isEmpty() ? -1L : 0L;
        for (JsonNode iteration : iterations) {
            if ("compaction".equals(iteration.path("type").asText())) {
                result.compactionInputTokens += usageCount(iteration, "input_tokens", 0L);
                result.compactionOutputTokens += usageCount(iteration, "output_tokens", 0L);
                result.compactionCacheReadTokens += usageCount(iteration, "cache_read_input_tokens", 0L);
                result.compactionCacheCreationTokens += usageCount(iteration, "cache_creation_input_tokens", 0L);
            } else if ("message".equals(iteration.path("type").asText())) {
                // Server-side tool loops bill multiple prompts, but only their
                // last message iteration describes the current context window.
                result.lastRequestInputTokens = usageCount(iteration, "input_tokens", 0L)
                        + usageCount(iteration, "cache_read_input_tokens", 0L)
                        + usageCount(iteration, "cache_creation_input_tokens", 0L);
            }
        }
    }

    private void parseAnthropicStream(java.io.InputStream inputStream, StreamResult result) throws Exception {
        String currentToolId = null;
        String currentToolName = null;
        StringBuilder currentToolArgs = new StringBuilder();
        boolean currentCompaction = false;
        boolean terminal = false;
        StringBuilder compactionSummary = new StringBuilder();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (isCancelled()) {
                    result.cancelled = true;
                    break;
                }
                if (!line.startsWith("data: ")) continue;
                String data = line.substring(6).trim();

                try {
                    JsonNode event = objectMapper.readTree(data);
                    String type = event.path("type").asText("");

                    switch (type) {
                        case "message_start": {
                            readAnthropicUsage(event.path("message").path("usage"), result);
                            break;
                        }

                        case "content_block_start": {
                            JsonNode contentBlock = event.path("content_block");
                            String blockType = contentBlock.path("type").asText("");
                            if ("tool_use".equals(blockType)) {
                                currentToolId = contentBlock.path("id").asText("call_" + result.toolCalls.size());
                                currentToolName = contentBlock.path("name").asText("");
                                currentToolArgs.setLength(0);
                            } else if ("compaction".equals(blockType)) {
                                currentCompaction = true;
                                compactionSummary.setLength(0);
                                String initial = contentBlock.path("content").asText("");
                                if (!initial.isBlank()) compactionSummary.append(initial);
                            }
                            break;
                        }

                        case "content_block_delta": {
                            JsonNode delta = event.path("delta");
                            String deltaType = delta.path("type").asText("");

                            if ("text_delta".equals(deltaType)) {
                                String text = delta.path("text").asText("");
                                printStreamingChunk(text);
                                result.text += text;
                            } else if ("thinking_delta".equals(deltaType)) {
                                // Anthropic extended thinking — stream for the transcript,
                                // never into result.text.
                                printThinkingChunk(delta.path("thinking").asText(""));
                            } else if ("input_json_delta".equals(deltaType)) {
                                String partial = delta.path("partial_json").asText("");
                                currentToolArgs.append(partial);
                                reportToolInputDelta(partial);
                            } else if ("compaction_delta".equals(deltaType)) {
                                compactionSummary.append(delta.path("content").asText(""));
                            }
                            break;
                        }

                        case "content_block_stop": {
                            if (currentToolName != null) {
                                ToolCallOutput tc = new ToolCallOutput();
                                tc.id = currentToolId;
                                tc.name = currentToolName;
                                try {
                                    tc.arguments = objectMapper.readTree(currentToolArgs.toString());
                                } catch (Exception e) {
                                    tc.arguments = objectMapper.createObjectNode();
                                }
                                result.toolCalls.add(tc);
                                currentToolId = null;
                                currentToolName = null;
                                currentToolArgs.setLength(0);
                            }
                            if (currentCompaction) {
                                result.nativeCompactionSummary = compactionSummary.toString();
                                result.nativeCompactionStrategy = "anthropic-messages";
                                currentCompaction = false;
                                compactionSummary.setLength(0);
                            }
                            break;
                        }

                        case "message_stop":
                            terminal = true;
                            result.terminalEventSeen = true;
                            break;

                        case "message_delta": {
                            String stopReason = event.path("delta").path("stop_reason").asText("");
                            result.refusalDetected |= "refusal".equals(stopReason);
                            result.truncatedDetected |= "max_tokens".equals(stopReason)
                                    || "model_context_window_exceeded".equals(stopReason);
                            result.truncatedWithIncompleteToolUse |=
                                    result.truncatedDetected && currentToolName != null;
                            readAnthropicUsage(event.path("usage"), result);
                            if (result.refusalDetected || result.truncatedDetected) {
                                boolean preserve = result.truncatedDetected && !result.refusalDetected
                                        && !result.truncatedWithIncompleteToolUse;
                                recordTerminalOutcome(result,
                                        result.refusalDetected ? FailureKind.REFUSAL : FailureKind.TRUNCATED,
                                        200, preserve);
                                return;
                            }
                            break;
                        }

                        case "error": {
                            JsonNode error = event.path("error");
                            String msg = error.path("message").asText(data);
                            appendProtocolError(result, msg, error.toString());
                            terminal = true;
                            break;
                        }
                    }
                } catch (Exception e) {
                    // Skip unparseable events
                }
            }
        }
        if (!result.cancelled && !result.failed && !terminal) {
            if (result.text.isEmpty() && result.toolCalls.isEmpty()) {
                throw new EOFException("Anthropic stream ended before a terminal event");
            }
            // The connection closed mid-answer with visible text: flag it so the
            // route's bounded resume asks the model to continue instead of failing
            // the turn (same contract as the OpenAI silent-drop resume).
            result.silentStreamDrop = true;
        }
        finishGenerationOutcome(result);
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    /** A Chat Completions user turn: string content, or content blocks when it attaches files. */
    private ObjectNode openAiUserMessage(String text, List<AttachmentInput> attachments) {
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "user");
        if (attachments.isEmpty()) {
            message.put("content", text);
        } else {
            message.set("content", buildOpenAiContentArray(text, attachments));
        }
        return message;
    }

    /**
     * Build an OpenAI-compatible content array for a message with optional attachments.
     * Images become image_url blocks; text files become text blocks with embedded content.
     * The user message text is appended as the final text block.
     */
    private ArrayNode buildOpenAiContentArray(String text, List<AttachmentInput> attachments) {
        ArrayNode content = objectMapper.createArrayNode();
        if (attachments != null) {
            for (AttachmentInput att : attachments) {
                if (att.isImage()) {
                    ObjectNode imageBlock = objectMapper.createObjectNode();
                    imageBlock.put("type", "image_url");
                    ObjectNode imageUrl = objectMapper.createObjectNode();
                    imageUrl.put("url", "data:" + att.mimeType() + ";base64," + att.base64Data());
                    imageUrl.put("detail", "high");
                    imageBlock.set("image_url", imageUrl);
                    content.add(imageBlock);
                } else {
                    ObjectNode textBlock = objectMapper.createObjectNode();
                    textBlock.put("type", "text");
                    textBlock.put("text", "[File: " + att.path() + "]\n" + att.textContent());
                    content.add(textBlock);
                }
            }
        }
        if (text != null) {
            ObjectNode textBlock = objectMapper.createObjectNode();
            textBlock.put("type", "text");
            textBlock.put("text", text);
            content.add(textBlock);
        }
        return content;
    }

    /** OpenAI Responses uses input_text/input_image rather than Chat Completions blocks. */
    private ArrayNode buildResponsesContentArray(
            String text, List<AttachmentInput> attachments) {
        return buildResponsesContentArray(text, attachments, null);
    }

    private ArrayNode buildResponsesContentArray(
            String text, List<AttachmentInput> attachments, String imageDetail) {
        ArrayNode content = objectMapper.createArrayNode();
        String effectiveDetail = (imageDetail == null || imageDetail.isBlank())
                ? responsesImageDetail(config.getModel(), config.isOpenAiCodexFormat())
                : imageDetail;
        if (attachments != null) {
            for (AttachmentInput attachment : attachments) {
                if (attachment.isImage()) {
                    ObjectNode image = content.addObject();
                    image.put("type", "input_image");
                    image.put("image_url", dataUrl(attachment));
                    image.put("detail", effectiveDetail);
                } else {
                    ObjectNode file = content.addObject();
                    file.put("type", "input_text");
                    file.put("text", attachmentText(attachment));
                }
            }
        }
        if (text != null) {
            content.addObject().put("type", "input_text").put("text", text);
        }
        return content;
    }

    /**
     * Build an Anthropic-compatible content array for a message with optional attachments.
     * Images become base64 image source blocks; text files become text blocks with embedded content.
     * The user message text is appended as the final text block.
     */
    private ArrayNode buildAnthropicContentArray(String text, List<AttachmentInput> attachments) {
        return anthropicContent(objectMapper, text, attachments);
    }

    private ObjectNode anthropicUserMessage(String text, List<AttachmentInput> attachments) {
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", "user");
        message.set("content", buildAnthropicContentArray(text, attachments));
        return message;
    }

    /**
     * Anthropic content blocks, shared with Claude Code's stream-json user messages,
     * which carry the Messages API content shape.
     */
    static ArrayNode anthropicContent(ObjectMapper mapper, String text,
                                      List<AttachmentInput> attachments) {
        ArrayNode content = mapper.createArrayNode();
        if (attachments != null) {
            for (AttachmentInput att : attachments) {
                if (att.isImage()) {
                    ObjectNode imageBlock = mapper.createObjectNode();
                    imageBlock.put("type", "image");
                    ObjectNode source = mapper.createObjectNode();
                    source.put("type", "base64");
                    source.put("media_type", att.mimeType());
                    source.put("data", att.base64Data());
                    imageBlock.set("source", source);
                    content.add(imageBlock);
                } else {
                    ObjectNode textBlock = mapper.createObjectNode();
                    textBlock.put("type", "text");
                    textBlock.put("text", "[File: " + att.path() + "]\n" + att.textContent());
                    content.add(textBlock);
                }
            }
        }
        if (text != null) {
            ObjectNode textBlock = mapper.createObjectNode();
            textBlock.put("type", "text");
            textBlock.put("text", text);
            content.add(textBlock);
        }
        return content;
    }

    private static String validateAttachments(List<AttachmentInput> attachments) {
        for (int i = 0; i < attachments.size(); i++) {
            AttachmentInput attachment = attachments.get(i);
            if (attachment == null) {
                return "Attachment " + i + " is null";
            }
            if (attachment.isImage()) {
                if (attachment.mimeType() == null
                        || !attachment.mimeType().toLowerCase(Locale.ROOT).startsWith("image/")) {
                    return "Image attachment '" + attachment.path()
                            + "' must declare an image MIME type";
                }
                if (isBlank(attachment.base64Data())) {
                    return "Image attachment '" + attachment.path()
                            + "' has no base64 payload";
                }
            } else if (attachment.textContent() == null) {
                return "Attachment '" + attachment.path()
                        + "' is neither an encoded image nor readable text";
            }
        }
        return null;
    }

    protected StreamResult attachmentFailure(String detail) {
        StreamResult result = new StreamResult();
        String message = "[Attachment error: " + detail + "]";
        appendProviderFailure(result, 0, detail, message, true);
        return result;
    }

    static String dataUrl(AttachmentInput attachment) {
        return "data:" + attachment.mimeType() + ";base64," + attachment.base64Data();
    }

    static String attachmentText(AttachmentInput attachment) {
        return "[File: " + attachment.path() + "]\n" + attachment.textContent();
    }

    /**
     * The text a history entry keeps for a turn's attachments on routes whose history is
     * text: the provider saw the bytes, later turns see what was attached.
     */
    static String attachmentMarkers(List<AttachmentInput> attachments) {
        if (attachments == null || attachments.isEmpty()) return "";
        StringBuilder markers = new StringBuilder();
        for (AttachmentInput attachment : attachments) {
            markers.append(attachment.isImage() ? "[Attached image: " : "[Attached file: ")
                    .append(attachment.path()).append("]\n");
        }
        return markers.toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private java.io.InputStream guardResponseStream(java.io.InputStream stream) {
        return new IdleTimeoutInputStream(stream, connectivityPolicy().streamIdleTimeout(), this::isCancelled);
    }

    private String readResponseBody(java.io.InputStream stream) throws Exception {
        try (java.io.InputStream guarded = guardResponseStream(stream)) {
            return new String(guarded.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static final class UnauthorizedRequestException extends java.io.IOException {
        private final OAuthProviderFlow.RequestAuth auth;
        private final FailureKind kind;

        private UnauthorizedRequestException(OAuthProviderFlow.RequestAuth auth, FailureKind kind) {
            super("Unauthorized");
            this.auth = auth;
            this.kind = kind;
        }
    }

    private void recordStreamFailure(StreamResult result, Exception failure, String prefix) {
        // Stream transport failures must not make already-visible output eligible for replay.
        // Already-classified failures have captured this before rendering their diagnostics.
        if (!result.failed) result.responseStarted |= !result.text.isEmpty() || !result.toolCalls.isEmpty();
        if (markCancelled(result, failure)) return;
        if (failure instanceof UnauthorizedRequestException rejected) {
            if (rejected.kind != FailureKind.NONE) recordTerminalOutcome(result, rejected.kind, 401);
            else recordAuthenticationFailure(result, 401, "[Radius config error 401: Unauthorized]", rejected.auth);
            return;
        }
        if (failure instanceof ChatConfig.AuthenticationException credentialFailure) {
            finishCredentialFailure(result, credentialFailure);
            return;
        }
        if (failure instanceof ClaudeCliClient.TurnFailedException terminal
                && terminal.failureKind != FailureKind.NONE) {
            String detail = formatExceptionMessage(failure);
            appendProviderFailure(result, 0, detail, prefix + detail + "]", false);
            result.failureKind = terminal.failureKind;
            return;
        }
        if (failure instanceof OpenCodeServeClient.TurnNotStartedException) {
            // Pre-turn transport failure: the provider never received the prompt and
            // its session holds no new state, so the connectivity loop may replay it.
            result.failed = true;
            result.retryableConnectivityFailure = true;
            result.failureKind = FailureKind.PROVIDER_ERROR;
            result.connectivityFailure = formatExceptionMessage(failure);
            result.connectivityFinalMessage = prefix + result.connectivityFailure + "]";
            return;
        }
        if (failure instanceof OpenCodeServeClient.BlankTurnException blank) {
            if (blank.toolPartsPresent) {
                // The turn's REST snapshot shows tool parts even when the SSE lane
                // died: those tools ran provider-side, so the result must not be
                // replayable — the retry loop resumes the session with a
                // continuation prompt instead of re-sending the turn.
                result.providerSideEffectsObserved = true;
            }
            if (!result.providerSideEffectsObserved) {
                // A finished turn (finish=stop) whose message carried reasoning and
                // step bookkeeping but no answer — seen on the OAuth vendors riding
                // the agy native route inside opencode. No tool ran, so replaying
                // the turn against the fresh transport installed by
                // resetOpenCodeClient() cannot duplicate provider work.
                result.failed = true;
                result.retryableConnectivityFailure = true;
                result.failureKind = FailureKind.PROVIDER_ERROR;
                result.connectivityFailure = formatExceptionMessage(failure);
                result.connectivityFinalMessage = prefix + result.connectivityFailure + "]";
                return;
            }
            // Tool activity (SSE-observed or in the snapshot) keeps the mid-turn
            // semantics below: not replayable, so the retry loop resumes the
            // session with a continuation prompt instead of a replay.
        }
        if (failure instanceof AgyCliClient.TurnNotStartedException
                || failure instanceof AcpCliClient.TurnNotStartedException) {
            // Pre-turn agy failure (CLI missing, spawn refused): the provider never
            // received the prompt and holds no state, so the connectivity loop may
            // retry once the user installs or signs in to the CLI.
            result.failed = true;
            result.retryableConnectivityFailure = true;
            result.failureKind = FailureKind.PROVIDER_ERROR;
            result.connectivityFailure = formatExceptionMessage(failure);
            result.connectivityFinalMessage = prefix + result.connectivityFailure + "]";
            return;
        }
        if (connectivityPolicy().isRetryableFailure(failure)) {
            result.retryableConnectivityFailure = true;
            result.connectivityFailure = formatExceptionMessage(failure);
            result.connectivityFinalMessage = prefix + result.connectivityFailure + "]";
            return;
        }
        String detail = formatExceptionMessage(failure);
        // Terminal provider shape: the unified retry loop still retries it within
        // budget; this message surfaces when the budget is exhausted.
        appendProviderFailure(result, 0, detail, prefix + detail + "]", false);
    }

    private StreamResult finishCredentialFailure(StreamResult result, ChatConfig.AuthenticationException error) {
        result.failed = true;
        result.authenticationFailure = false;
        result.rejectedAuth = null;
        result.failureStatusCode = error.failure().statusCode();
        result.failureKind = switch (error.failure().kind()) {
            case REAUTH_REQUIRED -> FailureKind.AUTHENTICATION;
            case PERMISSION_DENIED -> FailureKind.PERMISSION_DENIED;
            case RATE_LIMITED -> FailureKind.RATE_LIMITED;
            case TEMPORARY -> FailureKind.TEMPORARY;
            case LOCAL_OR_PROTOCOL, INTERRUPTED -> FailureKind.CREDENTIAL_UNAVAILABLE;
        };
        result.failureMessage = error.getMessage();
        String rendered = (result.text.isEmpty() ? "" : "\n") + error.getMessage();
        result.text += rendered;
        printStreamingChunk(rendered);
        return result;
    }

    private void recordUnauthorizedResponse(StreamResult result, java.io.InputStream body,
                                             OAuthProviderFlow.RequestAuth auth) {
        String diagnostic = ProviderResponseFailure.authenticationBody(body);
        if (!recordKnownProviderFailure(result, 401, diagnostic)) {
            recordAuthenticationFailure(result, 401, "[Provider API error 401: Unauthorized]", auth);
        }
    }

    private boolean recordKnownProviderFailure(StreamResult result, int status, String body) {
        return recordKnownProviderFailure(result, status, body, HttpHeaders.of(Map.of(), (name, value) -> true));
    }

    private boolean recordKnownProviderFailure(StreamResult result, int status, String body, HttpHeaders headers) {
        FailureKind kind = ProviderResponseFailure.classify(config.getProvider(), status, body);
        if (kind == FailureKind.NONE) return false;
        recordTerminalOutcome(result, kind, status);
        if (kind == FailureKind.QUOTA_EXHAUSTED) {
            // The handler needs the business code and reset time, not the generic
            // billing guidance. Retain bounded allowlisted diagnostics only.
            String detail = ProviderResponseFailure.diagnostics(body, headers);
            result.failureMessage += detail;
            result.text += detail;
        }
        return true;
    }

    private static boolean responsesContainRefusal(JsonNode content) {
        for (JsonNode block : content) {
            if ("refusal".equals(block.path("type").asText())) return true;
        }
        return false;
    }

    private static boolean isGenerationStopped(StreamResult result) {
        return result.failureKind == FailureKind.REFUSAL || result.failureKind == FailureKind.TRUNCATED;
    }

    private boolean finishGenerationOutcome(StreamResult result) {
        if (result.cancelled) return false;
        if (result.refusalDetected || result.truncatedDetected) {
            recordTerminalOutcome(result, result.refusalDetected ? FailureKind.REFUSAL : FailureKind.TRUNCATED, 200);
            return true;
        }
        return false;
    }

    private void recordTerminalOutcome(StreamResult result, FailureKind kind, int status) {
        recordTerminalOutcome(result, kind, status, false);
    }

    /**
     * @param preserveToolCalls keep completed tool calls on the result. A length
     * cut that landed after complete tool_use blocks leaves valid, executable
     * calls — the anthropic turn continues by executing them, and replaying the
     * request would discard real work only to truncate at the same limit again.
     */
    private void recordTerminalOutcome(StreamResult result, FailureKind kind, int status,
                                       boolean preserveToolCalls) {
        result.retryableConnectivityFailure = false;
        result.authenticationFailure = false;
        result.rejectedAuth = null;
        result.responseStarted |= !result.text.isEmpty() || !result.toolCalls.isEmpty();
        if (!preserveToolCalls) result.toolCalls.clear();
        if (result.failed && result.failureKind == kind) return;
        result.failed = true;
        result.failureKind = kind;
        result.failureStatusCode = status;
        result.failureMessage = ProviderResponseFailure.message(kind);
        // The outer retry loop owns truncation recovery. Do not render a terminal
        // failure (or put it into model history) for an attempt that can recover.
        if (kind == FailureKind.TRUNCATED) return;
        String rendered = (result.text.isEmpty() ? "" : "\n") + result.failureMessage;
        result.text += rendered;
        printStreamingChunk(rendered);
    }

    private StreamResult finishTruncatedFailure(StreamResult result) {
        // Terminal exhaustion: cutoff tools must never reach the agent loop.
        result.toolCalls.clear();
        String rendered = (result.text.isEmpty() ? "" : "\n") + result.failureMessage;
        result.text += rendered;
        printStreamingChunk(rendered);
        return result;
    }

    private void recordAuthenticationFailure(
            StreamResult result,
            int statusCode,
            String finalMessage,
            OAuthProviderFlow.RequestAuth rejectedAuth) {
        result.failed = true;
        result.failureKind = FailureKind.AUTHENTICATION;
        result.failureStatusCode = statusCode;
        result.failureMessage = finalMessage;
        result.authenticationFailure = true;
        result.rejectedAuth = rejectedAuth != null && rejectedAuth.oauth()
                ? rejectedAuth : null;
    }

    /**
     * This session's per-pass request estimate (messages + tool schemas,
     * chars/4), captured by the chat-completions stream loop before sending.
     */
    private volatile long zaiLastRequestEstimateTokens;

    /**
     * The request estimate Z.AI rejected as too large for {@link #zaiRejectedModel}:
     * an upper bound on the window that endpoint actually enforces. Learned from
     * the first classified overflow, kept for the rest of the session (a limit is
     * a property of the endpoint, not of the history), and invalidated by a model
     * change. 0 = unknown.
     */
    private volatile long zaiRejectedEstimateTokens;
    private volatile String zaiRejectedModel;

    /** Record a request the provider rejected as too large; the smallest rejection bounds the window. */
    private void recordZaiContextRejection(long estimateTokens) {
        if (estimateTokens <= 0) return;
        String model = getConfiguredModel();
        if (!Objects.equals(model, zaiRejectedModel)) {
            zaiRejectedModel = model;
            zaiRejectedEstimateTokens = estimateTokens;
            return;
        }
        zaiRejectedEstimateTokens = Math.min(zaiRejectedEstimateTokens, estimateTokens);
    }

    /** The enforced window learned from a rejection of the active model, or 0 when unknown. */
    public long learnedContextWindowTokens() {
        return Objects.equals(getConfiguredModel(), zaiRejectedModel)
                ? zaiRejectedEstimateTokens : 0;
    }

    /** Clear any learned rejection ceiling (e.g. after resizing a local serving prefill limit). */
    public void clearLearnedContextWindow() {
        zaiRejectedEstimateTokens = 0;
        zaiRejectedModel = null;
    }

    private static final Pattern REPORTED_MAX_PREFILL_PATTERN =
            Pattern.compile("maxPrefillLength\\s*=\\s*([0-9]{2,9})", Pattern.CASE_INSENSITIVE);
    private static final Pattern REPORTED_CONTEXT_WINDOW_PATTERN =
            Pattern.compile("context\\s+window\\s+([0-9]{2,9})", Pattern.CASE_INSENSITIVE);
    private static final Pattern REPORTED_MAX_KV_PATTERN =
            Pattern.compile("maxKvCacheLength\\s*=\\s*([0-9]{2,9})", Pattern.CASE_INSENSITIVE);

    /**
     * Extract an exact enforced input token ceiling reported in a provider/local rejection error
     * (e.g. {@code "Prompt length 7952 exceeds maxPrefillLength=4096"} -> {@code 4096}), or 0 if absent.
     */
    public static long parseReportedContextCeiling(String detail) {
        if (detail == null || detail.isBlank()) {
            return 0L;
        }
        Matcher prefill = REPORTED_MAX_PREFILL_PATTERN.matcher(detail);
        if (prefill.find()) {
            try {
                long v = Long.parseLong(prefill.group(1));
                if (v > 0) return v;
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        Matcher ctx = REPORTED_CONTEXT_WINDOW_PATTERN.matcher(detail);
        if (ctx.find()) {
            try {
                long v = Long.parseLong(ctx.group(1));
                if (v > 0) return v;
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        Matcher kv = REPORTED_MAX_KV_PATTERN.matcher(detail);
        if (kv.find()) {
            try {
                long v = Long.parseLong(kv.group(1));
                if (v > 1) return v - 1;
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return 0L;
    }

    /** Estimate behind the last chat-completions request (recovery messaging, dumps). */
    public long lastRequestEstimateTokens() {
        return zaiLastRequestEstimateTokens;
    }

    /**
     * Z.AI answers a genuinely oversized prompt with HTTP 400 business code
     * <b>1261</b> "Prompt exceeds max length" (verified live 2026-11-24 against
     * api.z.ai/api/coding/paas/v4, glm-5.3-flash and glm-5.4: a ~1.5M-token
     * prompt returns 1261), which {@link #isContextOverflowFailure(int, String)}
     * already matches on its wording. Code <b>1210</b> ("Invalid API parameter,
     * please check the documentation.") is a PARAMETER rejection: the same live
     * probe matrix accepted root and nested anyOf/oneOf/allOf tool schemas,
     * $ref/deep/400KB schemas, 200 tools, orphaned/mismatched/null/duplicate
     * tool_call ids, invalid arguments JSON, data-URL images, unknown top-level
     * fields, thinking/reasoning_effort values outside the documented set, 321
     * messages and 890k input tokens — and an out-of-range max_tokens returns
     * 1210 WITH a descriptive tail naming the field and its range.
     *
     * <p>So only the provider's own over-length wording classifies a rejection as
     * an overflow; the zai branch exists to keep that rejection off the terminal
     * (replay-safe) and to learn the enforced window. A bare 1210 surfaces
     * verbatim and {@link #dumpProviderFailure} keeps the wire bytes. Inferring
     * "overflow" from session size alone — the retired 2026-11-18/11-20
     * heuristics, which fired whenever the failing request was at least as large
     * as an earlier accepted one, i.e. the normal growth case — mislabelled real
     * parameter defects as "provider context limit reached" and burned a
     * compaction hiding them.</p>
     */
    private boolean isZaiDeclaredContextOverflow(int statusCode, String body) {
        return "zai".equalsIgnoreCase(config.getProvider())
                && isContextOverflowFailure(statusCode, body);
    }

    private void appendProviderFailure(
            StreamResult result, int statusCode, String classificationDetail,
            String finalMessage, boolean render) {
        appendProviderFailure(result, statusCode, classificationDetail, finalMessage, render,
                isContextOverflowFailure(statusCode, classificationDetail)
                        ? FailureKind.CONTEXT_OVERFLOW : FailureKind.PROVIDER_ERROR);
    }

    /** Terminal provider failure with an explicitly derived classification. */
    private void appendProviderFailure(
            StreamResult result, int statusCode, String classificationDetail,
            String finalMessage, boolean render, FailureKind kind) {
        boolean hadResponse = !result.text.isEmpty() || !result.toolCalls.isEmpty();
        result.responseStarted |= hadResponse;
        result.failed = true;
        result.failureStatusCode = statusCode;
        result.failureMessage = finalMessage;
        result.failureKind = kind;
        if (kind == FailureKind.CONTEXT_OVERFLOW) {
            long reportedCeiling = parseReportedContextCeiling(classificationDetail);
            if (reportedCeiling <= 0) {
                reportedCeiling = parseReportedContextCeiling(finalMessage);
            }
            if (reportedCeiling > 0) {
                recordZaiContextRejection(reportedCeiling);
            }
        }
        if (!result.text.isEmpty()) result.text += "\n";
        result.text += finalMessage;
        // Keep a replay-safe context rejection off the terminal. AgenticChatLoop
        // either compacts and retries transparently or reports it exactly once.
        if (render && (result.failureKind != FailureKind.CONTEXT_OVERFLOW
                || result.responseStarted)) {
            printStreamingChunk(finalMessage);
        }
    }

    static boolean isContextOverflowFailure(int statusCode, String detail) {
        if (detail == null || detail.isBlank()) return false;
        String normalized = detail.toLowerCase(Locale.ROOT).replace('-', '_');
        if (normalized.contains("context_length_exceeded")) return true;
        if (statusCode == 429 || normalized.contains("rate_limit")
                || normalized.contains("per minute")
                || normalized.contains("per second")) {
            return false;
        }
        // Word-order agnostic: providers phrase the same rejection as
        // "context window exceeded" (OpenAI), "Your input exceeds the context
        // window of this model" (OpenAI-compatible backends), or
        // "exceeded its context window". Any overflow signal paired with an
        // explicit context-window mention is a context rejection.
        if (normalized.contains("context window exceeded")
                || (normalized.contains("context window")
                && (normalized.contains("exceed") || normalized.contains("too long")
                || normalized.contains("too many tokens") || normalized.contains("maximum")))
                || normalized.contains("maximum context length")
                || normalized.contains("prompt is too long")
                || normalized.contains("input is too long")
                || (normalized.contains("too many tokens")
                && (normalized.contains("context") || normalized.contains("prompt")
                || normalized.contains("input") || normalized.contains("message")))) {
            return true;
        }
        boolean exceeds = normalized.contains("exceed")
                || normalized.contains("too long")
                || normalized.contains("maximum");
        if (exceeds && (normalized.contains("context limit")
                || normalized.contains("context length")
                || normalized.contains("token limit")
                || normalized.contains("input token")
                || normalized.contains("input length")
                || ((normalized.contains("max length")
                || normalized.contains("maximum length"))
                && (normalized.contains("prompt") || normalized.contains("input")
                || normalized.contains("message") || normalized.contains("context")))
                || (normalized.contains("max_tokens")
                && normalized.contains("context")))) {
            return true;
        }
        if (normalized.contains("reduce the length")
                && (normalized.contains("message") || normalized.contains("prompt"))) {
            return true;
        }
        // Kompile serving relays DL4J's refusals: "Prompt length N exhausts the model
        // context window M" from a vision-language package, "Prompt length N exceeds
        // maxPrefillLength=M" from a fixed-buffer text pipeline.
        if (normalized.contains("prompt length")
                && (normalized.contains("exceed") || normalized.contains("exhaust"))) {
            return true;
        }
        if (normalized.contains("input length")
                && (normalized.contains("allowed range")
                || normalized.contains("range of input")
                || normalized.contains("should be"))) {
            return true;
        }
        return statusCode == 413
                && (normalized.contains("context")
                || normalized.contains("token")
                || normalized.contains("prompt"));
    }

    private boolean recordHttpConnectivityFailure(
            StreamResult result, int statusCode, HttpHeaders headers,
            String reason, String finalMessage) {
        if (!connectivityPolicy().isRetryableStatus(statusCode)) return false;
        result.failed = true;
        result.retryableConnectivityFailure = true;
        result.failureStatusCode = statusCode;
        result.failureKind = FailureKind.PROVIDER_ERROR;
        result.failureMessage = finalMessage;
        result.connectivityFailure = reason;
        result.connectivityFinalMessage = finalMessage;
        result.connectivityHeaders = headers;
        return true;
    }

    private StreamResult finishConnectivityFailure(StreamResult result, boolean replaySafe) {
        String message = result.connectivityFinalMessage;
        if (message == null || message.isBlank()) {
            message = "[" + ChatProviderRegistry.label(config.getProvider())
                    + " connection error: " + result.connectivityFailure + "]";
        }
        if (!replaySafe) {
            message += "\n[Response was not replayed because the provider had already streamed output.]";
        }
        result.failureMessage = message;
        String rendered = result.text.isEmpty() ? message : "\n" + message;
        result.text += rendered;
        result.failed = true;
        result.retryableConnectivityFailure = false;
        if (!ai.kompile.cli.main.chat.ChatCompleter.showAlert(message)) printStreamingChunk(rendered);
        return result;
    }

    /** Routes whose turn state lives in a durable provider-side session. */
    private static boolean isNativeSessionRoute(ResolvedRoute route) {
        return route.protocol() == WireProtocol.OPENCODE
                || route.protocol() == WireProtocol.CLAUDE_CLI
                || route.protocol() == WireProtocol.AGY_CLI
                || route.protocol() == WireProtocol.ACP_CLI;
    }

    private StreamResult finishTurnFailure(StreamResult result, boolean replaySafe) {
        // A connectivity-shaped failure keeps the connection-error framing with the
        // replay note; any other terminal shape already carries its classified
        // provider message, so it surfaces unchanged.
        if (result.connectivityFinalMessage != null && !result.connectivityFinalMessage.isBlank()) {
            return finishConnectivityFailure(result, replaySafe);
        }
        return result;
    }

    /** The retry notice's reason: the failure detail plus the resume strategy. */
    private String retryReason(StreamResult result, boolean truncated, boolean continuation) {
        if (truncated) {
            return "provider response was truncated; retrying the request (incomplete tool calls discarded)";
        }
        String detail = result.connectivityFailure != null && !result.connectivityFailure.isBlank()
                ? result.connectivityFailure
                : result.failureMessage != null && !result.failureMessage.isBlank()
                        ? result.failureMessage : "provider failure";
        return continuation
                ? detail + "; resuming the session with a continuation prompt" : detail;
    }

    /**
     * Continuation prompt for a native session whose turn ran and failed mid-answer:
     * the session holds the partial state, so the nudge asks the provider to keep
     * going instead of replaying the original request — the same move a manual
     * "continue" performs. Mirrors the server lane's continuation prompt (partial
     * tail rides with the nudge).
     */
    private static String continuationMessage(String partialText) {
        StringBuilder prompt = new StringBuilder(
                "Your previous reply was cut off by a connection drop. Continue exactly "
                        + "where it stopped without repeating the part already delivered.");
        if (partialText != null && !partialText.isBlank()) {
            String tail = partialText.length() > 2000
                    ? "…" + partialText.substring(partialText.length() - 2000) : partialText;
            prompt.append("\n\nThe partial answer ended with:\n").append(tail);
        }
        return prompt.toString();
    }

    private StreamResult finishAuthenticationFailure(StreamResult result) {
        String provider = config.getProvider() == null || config.getProvider().isBlank()
                ? "provider" : config.getProvider().strip();
        String detail = result.failureMessage;
        if (detail == null || detail.isBlank()) {
            detail = "[" + ChatProviderRegistry.label(provider)
                    + " authentication failed (HTTP " + result.failureStatusCode + ")]";
        }
        String guidance = "[Provider authentication was rejected. Check the selected credential and account access. "
                + "If the credential is expired or revoked, use `kompile auth login "
                + ChatConfig.loginCommandTarget(config.isOpenAiCodexFormat() ? config.routeProvider() : provider)
                + "`. Signing in will not fix permission or IP restrictions.]";
        String message = detail + "\n" + guidance;
        result.failureMessage = message;
        result.authenticationFailure = false;
        result.rejectedAuth = null;
        result.text = result.text.isEmpty() ? message : result.text + "\n" + message;
        if (!ai.kompile.cli.main.chat.ChatCompleter.showAlert(message)) printStreamingChunk(result.text);
        return result;
    }

    private boolean waitForRetry(Duration delay) {
        long remainingNanos = Math.max(0L, delay.toNanos());
        long deadline = System.nanoTime() + remainingNanos;
        while (remainingNanos > 0L) {
            if (isCancelled()) return false;
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(100)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // The stream watchdog interrupts the reader as part of unblocking a
                // stalled read; that interrupt can land here after the retry loop
                // has already recovered. Only a real cancel signal may abort the
                // backoff — an interrupt without one is spurious, so clear it and
                // keep waiting instead of silently dropping the reconnect.
                if (!isCancelled()) {
                    Thread.interrupted();
                    continue;
                }
                return false;
            }
            remainingNanos = deadline - System.nanoTime();
        }
        return !isCancelled();
    }

    private void emitConnectivityEvent(ConnectivityEvent event) {
        java.util.function.Consumer<ConnectivityEvent> consumer = connectivityEventConsumer;
        if (consumer != null) {
            consumer.accept(event);
            return;
        }
        String warning = "[" + ChatProviderRegistry.label(event.provider())
                + " connection lost: " + event.reason() + "; reconnecting attempt "
                + event.attempt() + "/" + event.maxAttempts() + " in "
                + event.delay().toMillis() + " ms]";
        if (!ai.kompile.cli.main.chat.ChatCompleter.showAlert(warning)) System.err.println(warning);
    }

    private void resetOpenCodeClient() {
        OpenCodeServeClient client = openCodeServeClient;
        if (client != null) client.close();
        openCodeServeClient = null;
        openCodeNeedsSeed = true;
    }

    private void resetClaudeClient() {
        ClaudeCliClient client = claudeServeClient;
        if (client != null) client.close();
        claudeServeClient = null;
        claudeNeedsSeed = true;
        claudeCompactionFailed = false;
    }

    private boolean markCancelled(StreamResult result, Exception error) {
        if (isCancelled() || error instanceof InterruptedException) {
            result.cancelled = true;
            return true;
        }
        result.failed = true;
        return false;
    }

    /**
     * Format an exception message for display. If the exception has no message,
     * returns the simple class name of the exception type.
     */
    private String formatExceptionMessage(Exception e) {
        String msg = e.getMessage();
        return (msg != null) ? msg : e.getClass().getSimpleName();
    }

    private String extractErrorMessage(String body) {
        try {
            JsonNode json = objectMapper.readTree(body);
            // OpenAI format
            String msg = json.path("error").path("message").asText(null);
            if (msg != null) return msg;
            // Anthropic format
            msg = json.path("error").path("message").asText(null);
            if (msg != null) return msg;
            return body.length() > 200 ? body.substring(0, 200) + "..." : body;
        } catch (Exception e) {
            return body.length() > 200 ? body.substring(0, 200) + "..." : body;
        }
    }

    // ========================================================================
    // Data classes
    // ========================================================================

    public static class StreamResult {
        public String text = "";
        public List<ToolCallOutput> toolCalls = new ArrayList<>();
        public boolean cancelled = false;
        public boolean failed = false;
        public FailureKind failureKind = FailureKind.NONE;
        private boolean refusalDetected;
        private boolean truncatedDetected;
        /** True when the turn hit output length limits even after automatic continuations
         * and still has more output available for an explicit user/agent continue. */
        public boolean hasMoreOutput = false;
        /** A length cut that interrupted a tool_use block mid-arguments: the call
         * never completed, so the turn must be replayed, not continued. */
        private boolean truncatedWithIncompleteToolUse;
        public int failureStatusCode;
        public String failureMessage;
        public boolean responseStarted;
        public boolean providerSideEffectsObserved;
        private boolean authenticationFailure;
        private OAuthProviderFlow.RequestAuth rejectedAuth;
        private boolean retryableConnectivityFailure;
        private String connectivityFailure;
        private String connectivityFinalMessage;
        private HttpHeaders connectivityHeaders;
        private boolean terminalEventSeen;
        /** Stream ended without any terminal event; route-specific resume logic decides. */
        private boolean silentStreamDrop;
        public String nativeCompactionSummary;
        public String nativeCompactionStrategy;
        public JsonNode nativeCompactionPayload;
        public long compactionInputTokens;
        public long compactionOutputTokens;
        public long compactionCacheReadTokens;
        public long compactionCacheCreationTokens;
        /** Native session a successful Claude Code turn ran in; null on every other route. */
        public ClaudeNativeSession claudeNativeSession;
        /** Native agy conversation a successful turn ran in; null on every other route. */
        public String agyNativeSession;
        // Token usage from API response (when available)
        public long inputTokens = 0;
        public long outputTokens = 0;
        public long cacheReadTokens = 0;
        public long cacheCreationTokens = 0;
        public long reasoningTokens = 0;
        /** The top-level cache writes by the lifetime the provider reported; 0 when it reported no split. */
        public long cacheWrite5mTokens = 0;
        public long cacheWrite1hTokens = 0;
        /** The cost the provider reported for this request in USD; negative when it reported none. */
        public double vendorCostUsd = -1;
        /** Who the provider said paid for this request (OpenCode's {@code billing_source}); null when unsaid. */
        public String billingSource;
        /** OpenCode Go: dollars this request counted against the plan's monthly limit; negative when unsaid. */
        public double planAllowanceUsd = -1;
        /**
         * Input size of the last request, for routes whose token totals add up
         * several requests; negative when the totals describe a single request.
         */
        public long lastRequestInputTokens = -1;

        /**
         * Tokens occupying the provider context. Cached tokens are cheaper, not absent;
         * every provider adapter reports them separately but they still consume context.
         */
        public long contextInputTokens() {
            if (lastRequestInputTokens >= 0L) return lastRequestInputTokens;
            long total = Math.max(0L, inputTokens);
            total = saturatingAdd(total, Math.max(0L, cacheReadTokens));
            return saturatingAdd(total, Math.max(0L, cacheCreationTokens));
        }

        /** Provider stated a length cutoff for this stream (finish_reason=length). */
        public boolean isTruncatedDetected() { return truncatedDetected; }

        /** True when the model still has more output after hitting per-turn output limits. */
        public boolean hasMoreOutput() { return hasMoreOutput; }

        /** Provider stated a content refusal for this stream (finish_reason=content_filter). */
        public boolean isRefusalDetected() { return refusalDetected; }

        /** True when the length cut interrupted a tool_use block mid-arguments. */
        public boolean isTruncatedWithIncompleteToolUse() { return truncatedWithIncompleteToolUse; }

        /** True when a terminal stream event (finish_reason / [DONE] / response.completed) arrived. */
        public boolean isTerminalEventSeen() { return terminalEventSeen; }

        public boolean isContextOverflow() {
            return failed && failureKind == FailureKind.CONTEXT_OVERFLOW;
        }

        /**
         * True when replaying this turn cannot duplicate provider work, so a
         * failover to another model is safe.
         *
         * <p>{@code text} is deliberately NOT consulted: a terminal outcome
         * appends its own explanation message into {@code text} (see
         * {@link #recordTerminalOutcome}), so a rejection that produced nothing
         * was indistinguishable from a half-streamed answer and no quota
         * switch could ever qualify. {@code responseStarted} already records
         * whether the provider wrote anything before that message was added.</p>
         */
        public boolean isReplaySafe() {
            return !responseStarted && !providerSideEffectsObserved && toolCalls.isEmpty();
        }

        public boolean canRetryAfterContextOverflow() {
            return isContextOverflow() && isReplaySafe();
        }

        private static long saturatingAdd(long left, long right) {
            return Long.MAX_VALUE - left < right ? Long.MAX_VALUE : left + right;
        }

        // Enforcer monitor fields
        public boolean monitorInterrupted = false;
        public String correctionPrompt = null;
    }

    // ConnectivityEvent moved to kompile-cli-chat-contract.
    // ToolCallOutput, ReplayedToolCallInput, ToolCallResultInput and AttachmentInput
    // moved to kompile-cli-chat-contract (same package, split only across modules).

    private static class ResponsesToolCallAccumulator {
        String itemId;
        String callId;
        String name;
        boolean isComputerCall;
        ObjectNode rawComputerCallItem;
        StringBuilder arguments = new StringBuilder();
    }

    private static class ResponsesStreamState {
        final Map<Integer, ObjectNode> reasoningItems = new LinkedHashMap<>();
        final Map<Integer, ResponsesToolCallAccumulator> toolCalls = new LinkedHashMap<>();
        boolean terminal;
        boolean failed;
    }

    private static class PiMessagesStreamState {
        final Map<Integer, ObjectNode> contentBlocks = new LinkedHashMap<>();
        boolean terminal;
        boolean failed;
    }

    private record RadiusGatewayConfig(String baseUrl, List<String> modelIds, Set<String> textOnlyModelIds) {
    }
}
