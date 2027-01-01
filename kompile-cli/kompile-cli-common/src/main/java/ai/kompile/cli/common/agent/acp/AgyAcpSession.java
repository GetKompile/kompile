/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * One long-lived Antigravity ACP server ({@code agy acp}) and the session it serves.
 * <p>
 * The server speaks Agent Client Protocol v1: newline-delimited JSON-RPC 2.0 over stdio.
 * {@link #open} starts the server (or reuses the running one), runs {@code initialize},
 * then {@code session/new} for a fresh conversation or {@code session/resume} for a known
 * one; resume works across server processes and replays no history. {@link #prompt} runs
 * one {@code session/prompt} turn and reports its {@code session/update} notifications as
 * {@link AcpEvent}s: {@code agent_message_chunk} as text, {@code agent_thought_chunk} as
 * thought, {@code tool_call}/{@code tool_call_update} as tool start and finish, paired by
 * {@code toolCallId}. The prompt result carries the turn's own usage, reported last as an
 * {@link AcpEvent.TurnUsage}.
 * <p>
 * The process environment — the login the turn runs on — comes from the {@link Launch};
 * a launch with a different {@link Launch#identity()} restarts the server and resumes the
 * same session there. Cancel is {@code session/cancel}: the turn settles as cancelled and
 * the server and session stay usable. Permission requests are answered from
 * {@link Launch#skipPermissions()}. MCP servers in {@link Launch#mcpServers()} are given to
 * every session the launch opens.
 */
public final class AgyAcpSession implements AutoCloseable {

    public static final int PROTOCOL_VERSION = 1;
    /** agy's flag that runs every tool without asking. */
    public static final String SKIP_PERMISSIONS_FLAG = "--dangerously-skip-permissions";
    /** A JSON-RPC frame is bounded independently of the turn's answer length. */
    static final long MAX_FRAME_CHARS = 8L * 1024 * 1024;
    private static final long START_TIMEOUT_MS = 60_000L;
    private static final long SESSION_TIMEOUT_MS = 120_000L;
    private static final long CONFIG_TIMEOUT_MS = 30_000L;
    /** agy reuses a stored sign-in in about 2 s; longer means it is waiting on a browser. */
    private static final long HEAL_TIMEOUT_MS = 10_000L;
    private static final long CANCEL_GRACE_MS = 10_000L;
    private static final int MAX_DIAGNOSTIC_CHARS = 4096;
    /** JSON-RPC code agy answers when no credential is available. */
    static final int AUTH_REQUIRED = -32000;
    /** agy's ACP sign-in method ids ({@code initialize} lists them under {@code authMethods}). */
    static final String GEMINI_API_KEY_METHOD = "gemini-api-key";
    static final String AGENT_PLATFORM_METHOD = "agent-platform";
    static final String OAUTH_PERSONAL_METHOD = "oauth-personal";
    static final String OAUTH_BUSINESS_METHOD = "oauth-business";

    /** Nothing reached the model: the server, session or model selection could not be readied. */
    public static final class NotStartedException extends Exception {
        public NotStartedException(String message) { super(message); }
    }

    /** A turn that began did not settle normally; the model may already have acted. */
    public static final class TurnFailedException extends Exception {
        public enum Kind { FAILED, CANCELLED, TIMED_OUT }

        private final Kind kind;

        public TurnFailedException(Kind kind, String message) {
            super(message);
            this.kind = kind;
        }

        public Kind kind() { return kind; }
    }

    /**
     * Fills the server's environment when a process starts, returning the files it wrote
     * there (an ADC credential file, say) for deletion when that process stops.
     */
    @FunctionalInterface
    public interface EnvironmentSetup {
        List<Path> apply(Map<String, String> environment) throws IOException;
    }

    /**
     * An MCP server a session gets. A local one is a command ({@link #stdio}); a remote one is
     * a URL ({@link #remote}), sent over Streamable HTTP or SSE, whichever the agent advertises.
     */
    public record McpServer(String name, String command, List<String> args, Map<String, String> env, String url) {
        public McpServer {
            Objects.requireNonNull(name, "name");
            args = args == null ? List.of() : List.copyOf(args);
            env = env == null ? Map.of() : Map.copyOf(env);
        }

        public static McpServer stdio(String name, String command, List<String> args, Map<String, String> env) {
            return new McpServer(name, Objects.requireNonNull(command, "command"), args, env, null);
        }

        public static McpServer remote(String name, String url) {
            return new McpServer(name, null, List.of(), Map.of(), Objects.requireNonNull(url, "url"));
        }

        public boolean isRemote() {
            return url != null;
        }
    }

    /**
     * How the server is launched. {@code arguments} follow the binary ({@code acp} and its
     * flags). A running server is reused while {@code identity} is unchanged.
     */
    public record Launch(String binary, List<String> arguments, Path workingDirectory,
                         EnvironmentSetup environment, String identity, boolean skipPermissions,
                         List<McpServer> mcpServers, String systemPromptAppend, boolean awaitKompileTools) {
        public Launch {
            arguments = arguments == null ? List.of() : List.copyOf(arguments);
            mcpServers = mcpServers == null ? List.of() : List.copyOf(mcpServers);
            systemPromptAppend = systemPromptAppend == null || systemPromptAppend.isBlank()
                    ? null : systemPromptAppend;
        }

        public Launch(String binary, List<String> arguments, Path workingDirectory,
                      EnvironmentSetup environment, String identity, boolean skipPermissions,
                      List<McpServer> mcpServers, String systemPromptAppend) {
            this(binary, arguments, workingDirectory, environment, identity, skipPermissions, mcpServers,
                    systemPromptAppend, false);
        }

        /**
         * This launch, with agy's first prompt on each new server held until Kompile's MCP
         * server has handed agy its tools ({@link McpToolsReady}): agy connects its MCP servers
         * in the background, and a prompt that wins the race runs without them.
         */
        public Launch awaitingKompileTools() {
            return new Launch(binary, arguments, workingDirectory, environment, identity, skipPermissions,
                    mcpServers, systemPromptAppend, true);
        }

        public Launch(String binary, List<String> arguments, Path workingDirectory,
                      EnvironmentSetup environment, String identity, boolean skipPermissions,
                      List<McpServer> mcpServers) {
            this(binary, arguments, workingDirectory, environment, identity, skipPermissions, mcpServers, null);
        }

        public Launch(String binary, List<String> arguments, Path workingDirectory,
                      EnvironmentSetup environment, String identity, boolean skipPermissions) {
            this(binary, arguments, workingDirectory, environment, identity, skipPermissions, List.of(), null);
        }
    }

    /** One settled turn. Token counts are this turn's own: agy reports usage per prompt. */
    public record TurnResult(String text, String stopReason, long inputTokens, long outputTokens,
                             long cacheReadTokens, long cacheWriteTokens, long thoughtTokens) {}

    /** Context window occupancy and capacity reported by ACP {@code usage_update}. */
    public record ContextUsage(long usedTokens, long contextWindowTokens) {}

    /** One selectable model entry reported by ACP {@code session/new}. */
    public record ModelEntry(String id, String name) {}

    /** A JSON-RPC error answer. */
    static final class RpcException extends IOException {
        final int code;

        RpcException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** {@code acp} and, when tools run unasked, {@link #SKIP_PERMISSIONS_FLAG}. */
    public static List<String> serverArguments(boolean skipPermissions) {
        return skipPermissions ? List.of("acp", SKIP_PERMISSIONS_FLAG) : List.of("acp");
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong ids = new AtomicLong();
    private final Object lifecycle = new Object();

    private Connection connection;
    private volatile String sessionId;
    /** The session was created by this process and no prompt has used it yet. */
    private volatile boolean sessionFresh;
    private volatile String currentModel;
    private volatile String currentModelOption;
    /** The models agy offers this sign-in, from the last session it opened; empty when unreported. */
    private volatile Set<String> availableModels = Set.of();
    private volatile List<ModelEntry> availableModelEntries = List.of();
    private volatile List<String> configModelOptions = List.of();
    private volatile List<String> skippedMcpServers = List.of();
    private volatile Consumer<AcpEvent> listener;
    private volatile Consumer<ContextUsage> contextUsageListener;
    private volatile Consumer<String> rawLineObserver;
    private volatile RuntimeException listenerFailure;
    private final StringBuilder turnText = new StringBuilder();
    private final Map<String, String> toolNames = new ConcurrentHashMap<>();
    private final Map<String, String> toolInputs = new ConcurrentHashMap<>();
    private final Map<String, String> toolOutputs = new ConcurrentHashMap<>();
    private final Set<String> announcedTools = ConcurrentHashMap.newKeySet();
    private final Set<String> settledTools = ConcurrentHashMap.newKeySet();
    private final Map<String, ContextUsage> sessionContextUsage = new ConcurrentHashMap<>();
    private final Object usageMonitor = new Object();
    private long usageUpdateSeq;
    private long availableCommandsSeq;

    /** The session the server holds, or null before {@link #open}. */
    public String sessionId() {
        return sessionId;
    }

    /** The model the session reports it runs, or null when unknown. */
    public String currentModel() {
        return currentModel;
    }

    /** The active {@code configOptions[id="model"].currentValue}, or null when unreported. */
    public String currentModelOption() {
        return currentModelOption;
    }

    /** The models agy offers on this sign-in (Google decides the catalog); empty when unreported. */
    public Set<String> availableModels() {
        return availableModels;
    }

    /** The selectable models (id + display name) reported by {@code models.availableModels}. */
    public List<ModelEntry> availableModelEntries() {
        return availableModelEntries;
    }

    /** The distinct model family option values reported by {@code configOptions[id="model"].options}. */
    public List<String> configModelOptions() {
        return configModelOptions;
    }

    /** Latest context window occupancy/capacity reported by {@code usage_update} for this session, or null. */
    public ContextUsage contextUsage() {
        String sid = sessionId;
        return sid == null ? null : sessionContextUsage.get(sid);
    }

    /** Observes {@code usage_update} notifications on the active session; null removes it. */
    public void setContextUsageListener(Consumer<ContextUsage> listener) {
        this.contextUsageListener = listener;
    }

    /** Monotonic count of {@code usage_update} notifications observed on this session instance. */
    public long usageUpdateSequence() {
        synchronized (usageMonitor) {
            return usageUpdateSeq;
        }
    }

    /** Monotonic count of {@code available_commands_update} notifications observed on this session instance. */
    public long availableCommandsSequence() {
        synchronized (usageMonitor) {
            return availableCommandsSeq;
        }
    }

    /**
     * Wait up to {@code timeoutMs} for a {@code usage_update} reporting a positive context window
     * on the active session. Returns the latest {@link ContextUsage}, or null when none arrived.
     */
    public ContextUsage awaitContextUsage(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        synchronized (usageMonitor) {
            while (true) {
                ContextUsage current = contextUsage();
                if (current != null && current.contextWindowTokens() > 0) {
                    return current;
                }
                if (!isRunning()) {
                    return current;
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    return current;
                }
                try {
                    usageMonitor.wait(Math.min(remainingMs, 50L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return contextUsage();
                }
            }
        }
    }

    /**
     * Wait for the post-model-switch notification burst after {@link #selectOption}: returns as
     * soon as a new {@code usage_update} arrives, or after {@code available_commands_update} plus a
     * short {@code usageGraceMs} window when the switched model shares the previous context window.
     */
    public ContextUsage awaitModelSwitchUsage(long previousUsageSeq, long previousCommandsSeq,
                                              long commandsTimeoutMs, long usageGraceMs) {
        long commandsDeadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, commandsTimeoutMs));
        long graceDeadline = -1L;
        synchronized (usageMonitor) {
            while (true) {
                if (usageUpdateSeq > previousUsageSeq) {
                    return contextUsage();
                }
                if (!isRunning()) {
                    return contextUsage();
                }
                long now = System.nanoTime();
                if (graceDeadline < 0L && availableCommandsSeq > previousCommandsSeq) {
                    graceDeadline = now + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, usageGraceMs));
                }
                long targetDeadline = graceDeadline >= 0L
                        ? Math.min(commandsDeadline, graceDeadline)
                        : commandsDeadline;
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(targetDeadline - now);
                if (remainingMs <= 0) {
                    return contextUsage();
                }
                try {
                    usageMonitor.wait(Math.min(remainingMs, 25L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return contextUsage();
                }
            }
        }
    }

    /** Remote MCP servers the last session left out because the agent takes neither HTTP nor SSE. */
    public List<String> skippedMcpServers() {
        return skippedMcpServers;
    }

    /**
     * Whether the running server takes {@link Launch#systemPromptAppend()} (it advertised
     * {@code _meta.antigravity.systemPrompt.append}); false before {@link #open}.
     */
    public boolean appendsSystemPrompt() {
        synchronized (lifecycle) {
            return connection != null && connection.systemPromptAppend;
        }
    }

    /** Whether a server process is running. */
    public boolean isRunning() {
        synchronized (lifecycle) {
            return connection != null && !connection.closed && connection.process.isAlive();
        }
    }

    /** The running server process, or null; stopping it fails the running turn. */
    public Process process() {
        synchronized (lifecycle) {
            return connection == null ? null : connection.process;
        }
    }

    /** Observes every raw server line (a containment check, say); null removes it. */
    public void setRawLineObserver(Consumer<String> observer) {
        this.rawLineObserver = observer;
    }

    /** The next {@link #open} without a resume id starts a fresh conversation. */
    public void forgetSession() {
        sessionId = null;
        sessionFresh = false;
    }

    /**
     * Ready a session: start (or restart) the server for {@code launch}, then resume
     * {@code resumeSessionId} or, when it is null, keep an unused fresh session or open a
     * new one. Returns the session id.
     */
    public String open(Launch launch, String resumeSessionId) throws NotStartedException {
        Objects.requireNonNull(launch, "launch");
        synchronized (lifecycle) {
            Connection c = connection;
            // A closed stream is a dead server even before the OS has reaped its process.
            if (c == null || c.closed || !c.process.isAlive() || !Objects.equals(c.identity, launch.identity())) {
                stopProcess();
                c = startProcess(launch);
                // A new process holds no session until one is created or resumed there.
                sessionFresh = false;
                sessionId = null;
            }
            try {
                if (resumeSessionId != null && !resumeSessionId.isBlank()) {
                    if (!resumeSessionId.equals(sessionId)) {
                        // Clear active sessionId before resuming/loading so any historical
                        // session/update replay notifications from session/load are ignored.
                        sessionId = null;
                        sessionFresh = false;
                        JsonNode result = resumeOrLoad(c, launch, resumeSessionId);
                        String resumed = result.path("sessionId").asText(resumeSessionId);
                        if (!resumeSessionId.equals(resumed)) {
                            throw new NotStartedException("agy resumed conversation " + resumed
                                    + " instead of " + resumeSessionId);
                        }
                        sessionId = resumeSessionId;
                        sessionFresh = false;
                        currentModel = reportedModel(result);
                        currentModelOption = reportedModelOption(result);
                        recordModels(result);
                        ContextUsage initial = sessionContextUsage.get(sessionId);
                        if (initial != null) notifyContextUsage(initial);
                    }
                } else if (sessionId == null || !sessionFresh) {
                    JsonNode result = signedIn(c, "session/new", sessionParams(launch, c));
                    String created = result.path("sessionId").asText("");
                    if (created.isBlank()) {
                        throw new NotStartedException("agy's session/new answered no session id");
                    }
                    sessionId = created;
                    sessionFresh = true;
                    currentModel = reportedModel(result);
                    currentModelOption = reportedModelOption(result);
                    recordModels(result);
                    ContextUsage initial = sessionContextUsage.get(sessionId);
                    if (initial != null) notifyContextUsage(initial);
                }
            } catch (IOException e) {
                throw new NotStartedException(describe(e, c));
            }
            return sessionId;
        }
    }

    /**
     * Select a session configuration value before a turn: {@code model} first through
     * {@code session/set_config_option}, else {@code session/set_model}; any other option id
     * only through the config option. Nothing is sent when the value is already current.
     */
    public void selectOption(String configId, String value) throws NotStartedException {
        selectOption(configId, value, CONFIG_TIMEOUT_MS);
    }

    /**
     * Same as {@link #selectOption(String, String)} with an explicit per-RPC timeout bound
     * (used by read-only probes so a slow model switch cannot overrun their total budget).
     */
    public void selectOption(String configId, String value, long timeoutMs) throws NotStartedException {
        if (value == null || value.isBlank()) return;
        boolean model = "model".equals(configId);
        if (model && value.equals(currentModel)) return;
        Set<String> offered = availableModels;
        if (model && !offered.isEmpty() && !offered.contains(value)) {
            throw new NotStartedException("agy does not offer model '" + value + "' on this sign-in; it offers "
                    + String.join(", ", new TreeSet<>(offered)));
        }
        Connection c;
        String sid;
        synchronized (lifecycle) {
            c = connection;
            sid = sessionId;
        }
        if (c == null || sid == null) throw new NotStartedException("No agy ACP session is open");
        long rpcTimeout = timeoutMs > 0L ? timeoutMs : CONFIG_TIMEOUT_MS;
        ObjectNode params = mapper.createObjectNode().put("sessionId", sid).put("configId", configId).put("value", value);
        JsonNode response = null;
        try {
            response = c.request("session/set_config_option", params, rpcTimeout);
        } catch (IOException configFailure) {
            if (!model) {
                throw new NotStartedException("agy rejected " + configId + " '" + value + "': "
                        + configFailure.getMessage());
            }
            try {
                c.request("session/set_model",
                        mapper.createObjectNode().put("sessionId", sid).put("modelId", value), rpcTimeout);
            } catch (IOException modelFailure) {
                throw new NotStartedException("agy does not offer model '" + value + "': "
                        + configFailure.getMessage());
            }
        }
        if (model) {
            currentModel = value;
            String updatedOption = response == null ? null : reportedModelOption(response);
            if (updatedOption != null) currentModelOption = updatedOption;
        }
    }

    /**
     * Run one turn on the open session. {@code onEvent} sees the turn's events on the
     * server's reader thread. {@code cancelled} is polled while the turn runs; true sends
     * {@code session/cancel}. A turn past {@code timeoutMs} is cancelled the same way.
     */
    public TurnResult prompt(String text, Consumer<AcpEvent> onEvent, BooleanSupplier cancelled, long timeoutMs)
            throws NotStartedException, TurnFailedException {
        return prompt(text, List.of(), onEvent, cancelled, timeoutMs);
    }

    /**
     * {@link #prompt(String, Consumer, BooleanSupplier, long)} with blocks after the text: an
     * image or an embedded text file, each only when agy's {@code promptCapabilities} take it.
     */
    public TurnResult prompt(String text, List<AcpContent> content, Consumer<AcpEvent> onEvent,
                             BooleanSupplier cancelled, long timeoutMs)
            throws NotStartedException, TurnFailedException {
        Connection c;
        String sid;
        synchronized (lifecycle) {
            c = connection;
            sid = sessionId;
        }
        if (c == null || sid == null) throw new NotStartedException("No agy ACP session is open");
        ObjectNode params = mapper.createObjectNode().put("sessionId", sid);
        ArrayNode blocks = params.putArray("prompt");
        blocks.addObject().put("type", "text").put("text", text == null ? "" : text);
        for (AcpContent block : content == null ? List.<AcpContent>of() : content) {
            if (block instanceof AcpContent.Image image) {
                if (!c.promptImage) throw new NotStartedException("agy does not take images on this server");
                blocks.addObject().put("type", "image").put("mimeType", image.mimeType())
                        .put("data", image.base64Data());
            } else if (block instanceof AcpContent.TextResource file) {
                if (!c.embeddedContext) throw new NotStartedException("agy does not take embedded files on this server");
                ObjectNode resource = blocks.addObject().put("type", "resource").putObject("resource")
                        .put("uri", file.uri()).put("text", file.text());
                if (file.mimeType() != null) resource.put("mimeType", file.mimeType());
            }
        }
        BooleanSupplier stop = cancelled == null ? () -> false : cancelled;
        awaitKompileTools(c, stop);
        synchronized (turnText) {
            turnText.setLength(0);
        }
        toolNames.clear();
        toolInputs.clear();
        toolOutputs.clear();
        announcedTools.clear();
        settledTools.clear();
        listenerFailure = null;
        listener = onEvent;
        long started = System.nanoTime();
        CompletableFuture<JsonNode> answer;
        try {
            answer = c.send("session/prompt", params);
        } catch (IOException e) {
            listener = null;
            throw new NotStartedException("Could not send the turn to agy: " + describe(e, c));
        }
        sessionFresh = false;
        // timeoutMs <= 0 is no limit. A huge limit must not be added to nanoTime: toNanos
        // saturates at Long.MAX_VALUE and the sum overflows into a deadline already past.
        boolean limited = timeoutMs > 0;
        long deadline = limited ? started + TimeUnit.MILLISECONDS.toNanos(timeoutMs) : 0L;
        TurnFailedException.Kind stopKind = null;
        long cancelDeadline = 0;
        try {
            while (true) {
                try {
                    JsonNode result = answer.get(200, TimeUnit.MILLISECONDS);
                    if (stopKind != null) throw stopped(stopKind, timeoutMs);
                    RuntimeException failure = listenerFailure;
                    if (failure != null) throw new TurnFailedException(TurnFailedException.Kind.FAILED,
                            failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage());
                    return settle(c, result, onEvent, started);
                } catch (TimeoutException waiting) {
                    long now = System.nanoTime();
                    if (stopKind == null && (stop.getAsBoolean() || listenerFailure != null)) {
                        stopKind = TurnFailedException.Kind.CANCELLED;
                        cancelDeadline = now + TimeUnit.MILLISECONDS.toNanos(CANCEL_GRACE_MS);
                        sendCancel(c, sid);
                    } else if (stopKind == null && limited && now - deadline >= 0) {
                        stopKind = TurnFailedException.Kind.TIMED_OUT;
                        cancelDeadline = now + TimeUnit.MILLISECONDS.toNanos(CANCEL_GRACE_MS);
                        sendCancel(c, sid);
                    } else if (stopKind != null && now - cancelDeadline >= 0) {
                        // The server ignored the cancel: stop it; the next open resumes the session.
                        synchronized (lifecycle) {
                            if (connection == c) stopProcess();
                        }
                        throw stopped(stopKind, timeoutMs);
                    }
                }
            }
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (stopKind != null) throw stopped(stopKind, timeoutMs);
            // A caller that cancels by stopping the server process lands here, not on a poll.
            if (stop.getAsBoolean()) throw stopped(TurnFailedException.Kind.CANCELLED, timeoutMs);
            String detail = cause instanceof IOException io ? describe(io, c) : String.valueOf(cause.getMessage());
            if (isModelKeyNotFound(detail)) {
                // Recycle the wedged agy acp process so the next open starts with a clean model catalog
                // and resumes the same conversation id (upstream antigravity-cli #2091/#2092/#2099).
                synchronized (lifecycle) {
                    if (connection == c) stopProcess();
                }
            }
            throw new TurnFailedException(TurnFailedException.Kind.FAILED, "agy turn failed: " + detail);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendCancel(c, sid);
            throw new TurnFailedException(TurnFailedException.Kind.CANCELLED, "Native run cancelled");
        } finally {
            listener = null;
        }
    }

    /** Ask the server to stop the running turn; the session stays usable. */
    public void cancel() {
        Connection c;
        String sid;
        synchronized (lifecycle) {
            c = connection;
            sid = sessionId;
        }
        if (c != null && sid != null) sendCancel(c, sid);
    }

    /** Stop the server. The session id is kept, so a later {@link #open} can resume it. */
    @Override
    public void close() {
        synchronized (lifecycle) {
            stopProcess();
        }
    }

    // ── turn settlement ─────────────────────────────────────────────────────

    private static final String WARNING_GLYPH = "\u26A0 ";
    private static final Pattern ERROR_ID_LINE = Pattern.compile("^Error ID:\\s+[A-Za-z0-9._-]+$");

    record TerminalWarningError(String bannerLine, boolean poisonedModelRegistry, int stripFromOffset) {}

    /** True when an agy error indicates a poisoned in-memory model catalog (upstream #2091/#2092/#2099). */
    public static boolean isModelKeyNotFound(String text) {
        if (text == null || text.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("unknown model key ") && lower.contains(": model not found");
    }

    /** True when an agy error indicates a transient mid-turn backend 404 (upstream #2089/#2123/#1485). */
    public static boolean isTransientNotFound(String text) {
        if (text == null || text.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        return (lower.contains("not_found (code 404)") || lower.contains("http 404"))
                && lower.contains("requested entity was not found");
    }

    /**
     * Detects an agy ACP executor error emitted as a terminal {@code agent_message_chunk} warning
     * banner (starting at column 0 with {@code "⚠ "}, optionally followed by {@code Error ID: ...})
     * and settled with {@code stopReason: "end_turn"}. Quoted or indented occurrences in prose or
     * markdown lists/code blocks do not match.
     */
    static TerminalWarningError detectTerminalWarningError(String text) {
        if (text == null || text.isEmpty()) return null;
        int end = text.length();
        while (end > 0) {
            int lineStart = text.lastIndexOf('\n', end - 1) + 1;
            String rawLine = text.substring(lineStart, end);
            if (!rawLine.trim().isEmpty()) {
                String trimmedRight = stripTrailingHorizontal(rawLine);
                if (ERROR_ID_LINE.matcher(trimmedRight).matches()) {
                    end = lineStart > 0 ? lineStart - 1 : 0;
                    continue;
                }
                if (!trimmedRight.startsWith(WARNING_GLYPH)) {
                    return null;
                }
                if (isModelKeyNotFound(trimmedRight)) {
                    return new TerminalWarningError(trimmedRight, true, lineStart);
                }
                if (isTransientNotFound(trimmedRight)) {
                    return new TerminalWarningError(trimmedRight, false, lineStart);
                }
                return null;
            }
            end = lineStart > 0 ? lineStart - 1 : 0;
        }
        return null;
    }

    /**
     * Strips a trailing agy executor warning banner (and optional {@code Error ID: ...} line) from
     * partial turn output so continuation prompts only quote real assistant text.
     */
    public static String stripTerminalWarningBanner(String text) {
        if (text == null || text.isEmpty()) return "";
        TerminalWarningError error = detectTerminalWarningError(text);
        if (error == null) return text;
        return text.substring(0, error.stripFromOffset()).stripTrailing();
    }

    private static String stripTrailingHorizontal(String line) {
        int end = line.length();
        while (end > 0 && (line.charAt(end - 1) == ' ' || line.charAt(end - 1) == '\t' || line.charAt(end - 1) == '\r')) {
            end--;
        }
        return line.substring(0, end);
    }

    private TurnResult settle(Connection c, JsonNode result, Consumer<AcpEvent> onEvent, long started)
            throws TurnFailedException {
        String stopReason = result.path("stopReason").asText("");
        if ("cancelled".equals(stopReason)) {
            throw new TurnFailedException(TurnFailedException.Kind.CANCELLED, "agy cancelled the turn");
        }
        JsonNode usage = result.path("usage");
        long input = usage.path("inputTokens").asLong(0);
        long output = usage.path("outputTokens").asLong(0);
        long cacheRead = usage.path("cachedReadTokens").asLong(0);
        long cacheWrite = usage.path("cachedWriteTokens").asLong(0);
        long thought = usage.path("thoughtTokens").asLong(0);
        if (onEvent != null) {
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            onEvent.accept(new AcpEvent.TurnUsage(elapsed, input, output, cacheRead, cacheWrite, thought));
        }
        String text;
        synchronized (turnText) {
            text = turnText.toString();
        }
        TerminalWarningError terminalError = detectTerminalWarningError(text);
        if (terminalError != null) {
            if (terminalError.poisonedModelRegistry()) {
                // Recycle the wedged agy acp process so the next open starts with a clean model catalog
                // and resumes the same conversation id (upstream antigravity-cli #2091/#2092/#2099).
                synchronized (lifecycle) {
                    if (connection == c) stopProcess();
                }
            }
            throw new TurnFailedException(TurnFailedException.Kind.FAILED, terminalError.bannerLine());
        }
        return new TurnResult(text, stopReason, input, output, cacheRead, cacheWrite, thought);
    }

    private static TurnFailedException stopped(TurnFailedException.Kind kind, long timeoutMs) {
        return kind == TurnFailedException.Kind.TIMED_OUT
                ? new TurnFailedException(kind, "agy did not finish within "
                        + (timeoutMs >= 60_000L && timeoutMs % 60_000L == 0 ? timeoutMs / 60_000L + " minutes"
                        : Math.max(1, timeoutMs / 1000L) + " s"))
                : new TurnFailedException(kind, "Native run cancelled");
    }

    private void sendCancel(Connection c, String sid) {
        try {
            c.notifyServer("session/cancel", mapper.createObjectNode().put("sessionId", sid));
        } catch (IOException ignored) {
            // The server is gone; the waiting turn fails on the closed stream.
        }
    }

    /** How long a new server's first prompt waits for Kompile's MCP server to hand agy its tools. */
    static final long KOMPILE_TOOLS_TIMEOUT_MS = 60_000L;

    /**
     * Post-marker settle grace after {@code kompile mcp-stdio} writes {@code tools/list} and
     * signals {@link McpToolsReady}: agy still reads the ~100KB tool list, writes lazy schema
     * files, and registers eager {@code mcp_kompile_*} declarations asynchronously. Without this
     * brief grace, Turn 1's {@code session/prompt} can win the race and run without Kompile tools.
     */
    static final long KOMPILE_TOOLS_SETTLE_MS = 1_000L;

    /** {@link #KOMPILE_TOOLS_TIMEOUT_MS} for this session; shortened only by tests. */
    volatile long kompileToolsTimeoutMs = KOMPILE_TOOLS_TIMEOUT_MS;

    /** {@link #KOMPILE_TOOLS_SETTLE_MS} for this session; adjustable by tests. */
    volatile long kompileToolsSettleMs = KOMPILE_TOOLS_SETTLE_MS;
    /** Brief pause before retrying a transient {@code session/resume} read error; adjustable by tests. */
    volatile long resumeRetryDelayMs = 500L;

    /**
     * Hold a new server's first prompt until Kompile's MCP server has handed agy its tools, the
     * server exits or the turn is cancelled. agy connects MCP servers in the background, and a
     * prompt that wins the race runs without Kompile's tools while agy's own are redirected to
     * them. Past {@link #KOMPILE_TOOLS_TIMEOUT_MS} the turn runs anyway and says why.
     */
    private void awaitKompileTools(Connection c, BooleanSupplier stop) {
        Path marker = c.toolsReady;
        if (marker == null || c.toolsReadySeen) return;
        long timeoutMs = kompileToolsTimeoutMs;
        BooleanSupplier aborted = () -> c.closed || !c.process.isAlive() || stop.getAsBoolean();
        McpToolsReady.Outcome outcome = McpToolsReady.await(marker, timeoutMs, aborted);
        if (outcome == McpToolsReady.Outcome.STOPPED) return;
        if (outcome == McpToolsReady.Outcome.READY) {
            long settleMs = kompileToolsSettleMs;
            if (settleMs > 0L) {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settleMs);
                while (System.nanoTime() < deadline) {
                    if (aborted.getAsBoolean()) return;
                    long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                    try {
                        Thread.sleep(Math.min(50L, remainingMs));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
        c.toolsReadySeen = true;
        if (outcome == McpToolsReady.Outcome.TIMED_OUT) {
            System.err.println("[agy] Kompile's MCP server did not hand agy its tools within "
                    + timeoutMs + " ms, so this turn may run without them; its log is under "
                    + "~/.kompile/logs/transcripts/<transcript>/mcp/");
        }
    }

    // ── server process ──────────────────────────────────────────────────────

    private Connection startProcess(Launch launch) throws NotStartedException {
        if (launch.binary() == null || launch.binary().isBlank()) {
            throw new NotStartedException("The 'agy' CLI is not installed or not on PATH");
        }
        List<String> command = new ArrayList<>();
        command.add(launch.binary());
        command.addAll(launch.arguments());
        ProcessBuilder builder = new ProcessBuilder(command);
        Path workingDirectory = launch.workingDirectory() == null ? Path.of(".") : launch.workingDirectory();
        builder.directory(workingDirectory.toFile());
        builder.redirectErrorStream(false);
        List<Path> files;
        Path toolsReady = null;
        try {
            files = launch.environment() == null ? List.of() : launch.environment().apply(builder.environment());
            if (launch.awaitKompileTools()) {
                // agy hands its environment to the MCP servers it starts, so Kompile's learns the marker.
                toolsReady = McpToolsReady.newMarker();
                builder.environment().put(McpToolsReady.ENV, toolsReady.toString());
                files = new ArrayList<>(files == null ? List.of() : files);
                files.add(toolsReady);
            }
        } catch (IOException e) {
            throw new NotStartedException("Could not prepare agy's environment: " + e.getMessage());
        }
        AgyAccountPolicy.Login login = AgyAccountPolicy.launchLogin(builder.environment());
        Path geminiDir = AgyAccountPolicy.geminiDir(builder.environment());
        boolean kompileToolsAttached = launch.awaitKompileTools()
                || launch.mcpServers().stream().anyMatch(s -> AgyKompileServer.NAME.equals(s.name()));
        if (kompileToolsAttached) {
            // Ensure agy's settings.json allows mcp(kompile/*) so Kompile tools never pause on
            // interactive confirmation prompts, and surface any conflicting deny/ask rule early.
            String appDataDir = AgyAppDataDirSupport.currentAppDataDir(launch.arguments());
            for (AgyToolPermissions.EnsureResult ensured : AgyToolPermissions.ensureForLaunch(geminiDir, appDataDir)) {
                if (ensured.error() != null) {
                    System.err.println("[agy] Warning: " + ensured.error());
                }
                for (String conflict : ensured.conflicts()) {
                    System.err.println("[agy] Warning: " + conflict
                            + " (overrides " + AgyToolPermissions.KOMPILE_MCP_ALLOW_RULE + ")");
                }
            }
        }
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            deleteAll(files);
            throw new NotStartedException("Could not start the agy ACP server: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        Connection c = new Connection(process, launch.identity(), launch.skipPermissions(),
                kompileToolsAttached, files == null ? List.of() : List.copyOf(files));
        c.login = login;
        c.geminiDir = geminiDir;
        c.toolsReady = toolsReady;
        connection = c;
        c.startReaders();
        ObjectNode params = mapper.createObjectNode().put("protocolVersion", PROTOCOL_VERSION);
        ObjectNode capabilities = params.putObject("clientCapabilities");
        capabilities.putObject("fs").put("readTextFile", false).put("writeTextFile", false);
        capabilities.put("terminal", false);
        try {
            JsonNode init = c.request("initialize", params, START_TIMEOUT_MS);
            int version = init.path("protocolVersion").asInt(-1);
            if (version != PROTOCOL_VERSION) {
                throw new IOException("agy speaks ACP protocol " + version + ", Kompile speaks "
                        + PROTOCOL_VERSION);
            }
            JsonNode agent = init.path("agentCapabilities");
            c.mcpHttp = agent.path("mcpCapabilities").path("http").asBoolean(false);
            c.mcpSse = agent.path("mcpCapabilities").path("sse").asBoolean(false);
            c.loadSession = agent.path("loadSession").asBoolean(false)
                    || agent.path("load_session").asBoolean(false)
                    || !agent.path("sessionCapabilities").path("load").isMissingNode()
                    || !agent.path("session_capabilities").path("load").isMissingNode();
            c.promptImage = agent.path("promptCapabilities").path("image").asBoolean(false);
            c.embeddedContext = agent.path("promptCapabilities").path("embeddedContext").asBoolean(false);
            c.systemPromptAppend = agent.path("_meta").path("antigravity").path("systemPrompt")
                    .path("append").asBoolean(false);
            Set<String> methods = new LinkedHashSet<>();
            for (JsonNode method : init.path("authMethods")) {
                String id = method.path("id").asText("");
                if (!id.isBlank()) methods.add(id);
            }
            c.authMethods = Set.copyOf(methods);
        } catch (IOException e) {
            String message = describe(e, c);
            stopProcess();
            throw new NotStartedException("agy ACP server did not initialize: " + message);
        }
        // agy remembers the last sign-in a client chose (globally, per Gemini directory) and
        // otherwise silently reuses it, so a key or Agent Platform launch selects its own
        // method: the launch environment, never a cached personal sign-in, decides the account.
        String explicit = switch (login) {
            case API_KEY -> GEMINI_API_KEY_METHOD;
            case APPLICATION_DEFAULT -> AGENT_PLATFORM_METHOD;
            case OWN_SIGN_IN -> null;
        };
        if (explicit != null && c.authMethods.contains(explicit)) {
            try {
                c.request("authenticate", mapper.createObjectNode().put("methodId", explicit), CONFIG_TIMEOUT_MS);
            } catch (IOException e) {
                String message = describe(e, c);
                stopProcess();
                throw new NotStartedException("agy refused the " + (login == AgyAccountPolicy.Login.API_KEY
                        ? "Gemini API key" : "Agent Platform credentials") + ": " + message);
            }
        }
        return c;
    }

    /**
     * Resume {@code resumeSessionId} via {@code session/resume}. When agy returns a transient
     * read error or explicitly directs the client to load the session (for example after
     * Antigravity Desktop exits on Windows: {@code "Failed to read session <id>; retry, or load
     * it with session/load"}), retries {@code session/resume} once after a brief backoff and
     * falls back to {@code session/load} when advertised. Cross-app {@code --app-data-dir} errors
     * are rethrown immediately for {@link AgyAppDataDirSupport}.
     */
    private JsonNode resumeOrLoad(Connection c, Launch launch, String resumeSessionId) throws IOException {
        try {
            return signedIn(c, "session/resume", sessionParams(launch, c).put("sessionId", resumeSessionId));
        } catch (IOException firstError) {
            if (!shouldRetryOrLoadSession(firstError.getMessage())) {
                throw firstError;
            }
            long delayMs = resumeRetryDelayMs;
            if (delayMs > 0L) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw firstError;
                }
            }
            try {
                return signedIn(c, "session/resume", sessionParams(launch, c).put("sessionId", resumeSessionId));
            } catch (IOException retryError) {
                if (!c.loadSession || !shouldRetryOrLoadSession(retryError.getMessage())) {
                    throw retryError;
                }
                return signedIn(c, "session/load", sessionParams(launch, c).put("sessionId", resumeSessionId));
            }
        }
    }

    static boolean shouldRetryOrLoadSession(String errorMessage) {
        if (errorMessage == null || errorMessage.isBlank()) return false;
        if (AgyAppDataDirSupport.extractRequiredAppDataDir(errorMessage) != null) return false;
        String lower = errorMessage.toLowerCase(Locale.ROOT);
        return lower.contains("session/load") || lower.contains("failed to read session");
    }

    /**
     * {@code method} on agy's own sign-in. When agy answers "authentication required" because
     * the method it remembers is a key or Agent Platform one (a key launch ran in the same
     * Gemini directory), it re-selects the user's own Google sign-in once, which reuses agy's
     * stored login without a browser, and retries. Any other failure, or one after that, is the
     * caller's: a session that was never signed in gets the sign-in hint, never a browser.
     */
    private JsonNode signedIn(Connection c, String method, ObjectNode params) throws IOException {
        try {
            return c.request(method, params, SESSION_TIMEOUT_MS);
        } catch (RpcException e) {
            String own = e.code == AUTH_REQUIRED && c.login == AgyAccountPolicy.Login.OWN_SIGN_IN
                    && !c.ownSignInSelected ? ownSignInMethod(c) : null;
            if (own == null) throw e;
            c.ownSignInSelected = true;
            try {
                c.request("authenticate", mapper.createObjectNode().put("methodId", own), HEAL_TIMEOUT_MS);
            } catch (IOException notSignedIn) {
                throw e;
            }
            return c.request(method, params, SESSION_TIMEOUT_MS);
        }
    }

    /**
     * The own Google sign-in to re-select, or null when there is nothing to heal: agy remembers
     * no method, or remembers a Google one already (so the sign-in itself is missing), or its
     * logs hold no Google sign-in to reuse.
     */
    private static String ownSignInMethod(Connection c) {
        String remembered = AgyAccountPolicy.rememberedAcpMethod(c.geminiDir);
        if (remembered == null || OAUTH_PERSONAL_METHOD.equals(remembered)
                || OAUTH_BUSINESS_METHOD.equals(remembered)) {
            return null;
        }
        String own = switch (AgyAccountPolicy.ownSignInKind(c.geminiDir)) {
            case CONSUMER -> OAUTH_PERSONAL_METHOD;
            case BUSINESS -> OAUTH_BUSINESS_METHOD;
            case UNKNOWN -> null;
        };
        return own != null && c.authMethods.contains(own) ? own : null;
    }

    private ObjectNode sessionParams(Launch launch, Connection c) {
        Path cwd = launch.workingDirectory() == null ? Path.of(".") : launch.workingDirectory();
        ObjectNode params = mapper.createObjectNode().put("cwd", cwd.toAbsolutePath().normalize().toString());
        ArrayNode servers = params.putArray("mcpServers");
        List<String> skipped = new ArrayList<>();
        for (McpServer server : launch.mcpServers()) {
            ObjectNode entry;
            if (!server.isRemote()) {
                entry = servers.addObject().put("name", server.name()).put("command", server.command());
                ArrayNode args = entry.putArray("args");
                server.args().forEach(args::add);
                ArrayNode env = entry.putArray("env");
                server.env().forEach((name, value) -> env.addObject().put("name", name).put("value", value));
                Path toolsReady = c.toolsReady;
                if (toolsReady != null && !server.env().containsKey(McpToolsReady.ENV)) {
                    env.addObject().put("name", McpToolsReady.ENV).put("value", toolsReady.toString());
                }
            } else if (c.mcpHttp || c.mcpSse) {
                entry = servers.addObject().put("type", c.mcpHttp ? "http" : "sse")
                        .put("name", server.name()).put("url", server.url());
                entry.putArray("headers");
            } else {
                skipped.add(server.name());
            }
        }
        skippedMcpServers = List.copyOf(skipped);
        if (launch.systemPromptAppend() != null && c.systemPromptAppend) {
            params.putObject("_meta").putObject("antigravity").putObject("systemPrompt")
                    .put("append", launch.systemPromptAppend());
        }
        return params;
    }

    /** Record the models a session/new or session/resume answer offers, when it reports any. */
    private void recordModels(JsonNode result) {
        Set<String> offered = new LinkedHashSet<>();
        List<String> options = new ArrayList<>();
        for (JsonNode option : result.path("configOptions")) {
            if ("model".equals(option.path("id").asText())) {
                for (JsonNode value : option.path("options")) {
                    String id = value.path("value").asText("");
                    if (!id.isBlank()) {
                        offered.add(id);
                        options.add(id);
                    }
                }
            }
        }
        List<ModelEntry> entries = new ArrayList<>();
        for (JsonNode model : result.path("models").path("availableModels")) {
            String id = model.path("modelId").asText("");
            if (!id.isBlank()) {
                offered.add(id);
                String name = model.path("name").asText("");
                entries.add(new ModelEntry(id, name.isBlank() ? id : name));
            }
        }
        if (!offered.isEmpty()) availableModels = Set.copyOf(offered);
        if (!options.isEmpty()) configModelOptions = List.copyOf(options);
        if (!entries.isEmpty()) availableModelEntries = List.copyOf(entries);
    }

    /** The model a session/new or session/resume answer reports. */
    private static String reportedModel(JsonNode result) {
        String id = reportedModelOption(result);
        if (id != null) return id;
        String current = result.path("models").path("currentModelId").asText("");
        return current.isBlank() ? null : current;
    }

    private static String reportedModelOption(JsonNode result) {
        for (JsonNode option : result.path("configOptions")) {
            if ("model".equals(option.path("id").asText())) {
                String value = option.path("currentValue").asText("");
                if (!value.isBlank()) return value;
            }
        }
        return null;
    }

    private void stopProcess() {
        Connection c = connection;
        connection = null;
        if (c != null) {
            c.shutdown();
        }
        synchronized (usageMonitor) {
            usageMonitor.notifyAll();
        }
    }

    private static void deleteAll(List<Path> files) {
        if (files == null) return;
        for (Path file : files) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // An owner-only leftover; the next launch writes its own file.
            }
        }
    }

    private static String describe(IOException e, Connection c) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (e instanceof RpcException rpc && rpc.code == AUTH_REQUIRED) {
            message = "agy is not signed in (" + message + "); run `kompile auth login agy`"
                    + " or choose a stored Gemini API key with /auth";
        }
        String tail = c == null ? "" : c.diagnosticTail();
        return tail.isEmpty() ? message : message + " (agy stderr: " + tail + ")";
    }

    // ── server messages ─────────────────────────────────────────────────────

    private void onNotification(Connection c, JsonNode message) {
        if (!"session/update".equals(message.path("method").asText())) return;
        JsonNode params = message.path("params");
        String sid = params.path("sessionId").asText("");
        JsonNode update = params.path("update");
        String kind = update.path("sessionUpdate").asText("");
        if ("usage_update".equals(kind)) {
            onUsageUpdate(sid, update);
            return;
        }
        if ("available_commands_update".equals(kind)) {
            if (!sid.isEmpty() && (sessionId == null || sessionId.equals(sid))) {
                synchronized (usageMonitor) {
                    availableCommandsSeq++;
                    usageMonitor.notifyAll();
                }
            }
            return;
        }
        if (sessionId == null || !sessionId.equals(sid)) return;
        switch (kind) {
            case "agent_message_chunk" -> {
                String text = chunkText(update);
                if (text.isEmpty()) return;
                synchronized (turnText) {
                    turnText.append(text);
                }
                emit(new AcpEvent.Text(text));
            }
            case "agent_thought_chunk" -> {
                String text = chunkText(update);
                if (!text.isEmpty()) emit(new AcpEvent.Thought(text));
            }
            case "tool_call", "tool_call_update" -> onToolUpdate(update);
            default -> {
                // session_info_update, config_option_update, plan: not reported as turn events.
            }
        }
    }

    private void onUsageUpdate(String sid, JsonNode update) {
        if (sid == null || sid.isEmpty()) return;
        long used = Math.max(0L, update.path("used").asLong(0L));
        long size = Math.max(0L, update.path("size").asLong(0L));
        if (size <= 0L && used <= 0L) return;
        ContextUsage usage = new ContextUsage(used, size);
        sessionContextUsage.put(sid, usage);
        synchronized (usageMonitor) {
            usageUpdateSeq++;
            usageMonitor.notifyAll();
        }
        if (sid.equals(sessionId)) {
            notifyContextUsage(usage);
        }
    }

    private void notifyContextUsage(ContextUsage usage) {
        Consumer<ContextUsage> target = contextUsageListener;
        if (target == null || usage == null) return;
        try {
            target.accept(usage);
        } catch (RuntimeException ignored) {
            // Usage observers are advisory and must never interrupt the ACP reader loop.
        }
    }

    private void onToolUpdate(JsonNode update) {
        String id = firstNonBlankText(update, "toolCallId", "id", "callId");
        if (id.isEmpty()) return;
        String reported = extractToolName(update);
        String previousName = toolNames.get(id);
        boolean nameUpgraded = false;
        if (!reported.isBlank()) {
            if (previousName == null || "tool".equals(previousName)) {
                toolNames.put(id, reported);
                nameUpgraded = previousName != null && !previousName.equals(reported);
            }
        }
        String name = toolNames.getOrDefault(id, reported.isBlank() ? "tool" : reported);
        String inputText = extractToolInput(update);
        if (announcedTools.add(id)) {
            toolInputs.put(id, inputText);
            emit(new AcpEvent.ToolStarted(id, name, inputText));
        } else {
            String prevInput = toolInputs.getOrDefault(id, "");
            boolean inputUpdated = !inputText.isEmpty() && !inputText.equals(prevInput);
            if (inputUpdated || nameUpgraded) {
                String effectiveInput = inputText.isEmpty() ? prevInput : inputText;
                toolInputs.put(id, effectiveInput);
                emit(new AcpEvent.ToolUpdated(id, name, effectiveInput));
            }
        }
        String status = update.path("status").asText("").trim().toLowerCase(Locale.ROOT);
        boolean completed = "completed".equals(status);
        boolean failed = "failed".equals(status) || "error".equals(status)
                || "cancelled".equals(status) || "canceled".equals(status)
                || "denied".equals(status) || "rejected".equals(status);
        if ((completed || failed) && settledTools.add(id)) {
            emit(new AcpEvent.ToolFinished(id, name, toolOutput(update), failed));
        } else if (!completed && !failed && !settledTools.contains(id)) {
            String partial = toolOutput(update);
            if (!partial.isEmpty()) {
                String previous = toolOutputs.put(id, partial);
                if (!partial.equals(previous)) {
                    emit(new AcpEvent.ToolOutput(id, name, partial));
                }
            }
        }
    }

    static String firstNonBlankText(JsonNode node, String... fields) {
        if (node == null || !node.isObject()) return "";
        for (String field : fields) {
            String value = node.path(field).asText("");
            if (!value.isBlank()) return value;
        }
        return "";
    }

    static String extractToolName(JsonNode update) {
        String reported = firstNonBlankText(update, "name");
        if (!reported.isBlank()) return reported;
        JsonNode meta = update.path("_meta");
        reported = firstNonBlankText(meta, "toolName", "tool_name", "name");
        if (!reported.isBlank()) return reported;
        return firstNonBlankText(update, "title");
    }

    static String extractToolInput(JsonNode update) {
        for (String field : new String[]{"rawInput", "args", "arguments", "input"}) {
            if (!update.has(field)) continue;
            JsonNode input = update.get(field);
            if (input == null || input.isMissingNode() || input.isNull()) continue;
            if (input.isTextual()) {
                String text = input.asText();
                if (!text.isEmpty()) return text;
            } else if (input.isObject() && input.isEmpty()) {
                continue;
            } else {
                return input.toString();
            }
        }
        return "";
    }

    private static String chunkText(JsonNode update) {
        JsonNode content = update.path("content");
        return "text".equals(content.path("type").asText("text")) ? content.path("text").asText("") : "";
    }

    /** The text a settled tool call carries: its content blocks, else its raw output or error. */
    static String toolOutput(JsonNode update) {
        StringBuilder out = new StringBuilder();
        for (JsonNode block : update.path("content")) {
            JsonNode inner = block.path("content");
            String text = inner.isMissingNode() ? block.path("text").asText("") : inner.path("text").asText("");
            if (!text.isEmpty()) out.append(out.length() > 0 ? "\n" : "").append(text);
        }
        if (out.length() == 0) {
            JsonNode raw = update.path("rawOutput");
            if (raw.isTextual()) out.append(raw.asText());
            else if (!raw.isMissingNode() && !raw.isNull()) out.append(raw.toString());
        }
        if (out.length() == 0) {
            JsonNode error = update.path("error");
            if (error.isTextual()) out.append(error.asText());
            else if (error.isObject()) {
                String msg = firstNonBlankText(error, "message", "reason");
                out.append(!msg.isBlank() ? msg : error.toString());
            }
        }
        if (out.length() == 0) {
            JsonNode result = update.path("result");
            if (result.isTextual()) out.append(result.asText());
            else if (!result.isMissingNode() && !result.isNull()) out.append(result.toString());
        }
        return out.toString();
    }

    private void emit(AcpEvent event) {
        Consumer<AcpEvent> target = listener;
        if (target == null) return;
        try {
            target.accept(event);
        } catch (RuntimeException e) {
            // A consumer that refuses an event (a containment stop, say) ends the turn.
            if (listenerFailure == null) listenerFailure = e;
        }
    }

    private void onRequest(Connection c, JsonNode message) {
        JsonNode id = message.get("id");
        String method = message.path("method").asText("");
        try {
            if ("session/request_permission".equals(method)) {
                JsonNode params = message.path("params");
                JsonNode toolCall = params.path("toolCall");
                boolean allow = c.skipPermissions
                        || (c.kompileToolsAttached && AgyToolPermissions.isKompileMcpTool(toolCall));
                ObjectNode outcome = permissionOutcome(params.path("options"), allow);
                if (!allow || "cancelled".equals(outcome.path("outcome").path("outcome").asText())) {
                    String toolName = toolCall.path("name").asText(toolCall.path("title").asText("unknown"));
                    c.appendDiagnostic("ACP session/request_permission for '" + toolName
                            + "' -> " + outcome.path("outcome")
                            + " (skipPermissions=" + c.skipPermissions
                            + ", kompileToolsAttached=" + c.kompileToolsAttached + ")");
                }
                c.respond(id, outcome);
            } else {
                c.respondError(id, -32601, "Kompile's ACP client does not serve " + method);
            }
        } catch (IOException ignored) {
            // The server is gone; the turn fails on the closed stream.
        }
    }

    /** Allow (always, then once, then any allow-like option) when permitted; otherwise reject. */
    ObjectNode permissionOutcome(JsonNode options, boolean allow) {
        String[] preferred = allow
                ? new String[]{"allow_always", "allow_once"}
                : new String[]{"reject_once", "reject_always"};
        String chosen = null;
        for (String kind : preferred) {
            for (JsonNode option : options) {
                if (kind.equals(option.path("kind").asText())) {
                    chosen = option.path("optionId").asText(null);
                    break;
                }
            }
            if (chosen != null) break;
        }
        if (chosen == null && allow) {
            for (JsonNode option : options) {
                String kind = option.path("kind").asText("").toLowerCase(Locale.ROOT);
                String optionId = option.path("optionId").asText("");
                if (kind.startsWith("allow") || "allow".equalsIgnoreCase(optionId)) {
                    chosen = optionId.isBlank() ? null : optionId;
                    if (chosen != null) break;
                }
            }
        }
        ObjectNode result = mapper.createObjectNode();
        ObjectNode outcome = result.putObject("outcome");
        if (chosen == null) {
            outcome.put("outcome", "cancelled");
        } else {
            outcome.put("outcome", "selected").put("optionId", chosen);
        }
        return result;
    }

    /** One server process: its stdin, the requests awaiting answers, its stderr tail. */
    private final class Connection {
        final Process process;
        final String identity;
        final boolean skipPermissions;
        final boolean kompileToolsAttached;
        final List<Path> cleanup;
        final Writer stdin;
        final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
        final StringBuilder diagnostics = new StringBuilder();
        volatile boolean closed;
        /** The MCP transports for remote servers that {@code initialize} advertised. */
        volatile boolean mcpHttp;
        volatile boolean mcpSse;
        /** Whether {@code initialize} advertised {@code session/load} support. */
        volatile boolean loadSession;
        /** The prompt blocks besides text that {@code initialize} advertised. */
        volatile boolean promptImage;
        volatile boolean embeddedContext;
        /** {@code initialize} advertised {@code _meta.antigravity.systemPrompt.append}. */
        volatile boolean systemPromptAppend;
        /** The sign-in methods {@code initialize} advertised. */
        volatile Set<String> authMethods = Set.of();
        /** The login the launch environment selects, and the Gemini directory agy runs in. */
        volatile AgyAccountPolicy.Login login = AgyAccountPolicy.Login.OWN_SIGN_IN;
        volatile Path geminiDir;
        /** agy's own sign-in was re-selected once on this server. */
        volatile boolean ownSignInSelected;
        /**
         * The marker Kompile's MCP server creates once agy holds its tools ({@link McpToolsReady});
         * null when the launch does not wait for them. It stays the same for the process: agy
         * keeps one server per distinct server config, so a session server given another value
         * would be started again (agy 1.5.18, verified live).
         */
        volatile Path toolsReady;
        /** A prompt on this server already waited for {@link #toolsReady}. */
        volatile boolean toolsReadySeen;

        Connection(Process process, String identity, boolean skipPermissions, boolean kompileToolsAttached,
                   List<Path> cleanup) {
            this.process = process;
            this.identity = identity;
            this.skipPermissions = skipPermissions;
            this.kompileToolsAttached = kompileToolsAttached;
            this.cleanup = cleanup;
            this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        }

        void startReaders() {
            Thread out = new Thread(this::readMessages, "agy-acp-reader");
            Thread err = new Thread(this::readDiagnostics, "agy-acp-diagnostics");
            out.setDaemon(true);
            err.setDaemon(true);
            out.start();
            err.start();
        }

        CompletableFuture<JsonNode> send(String method, JsonNode params) throws IOException {
            if (closed) throw new IOException("the agy ACP server has stopped");
            long id = ids.incrementAndGet();
            CompletableFuture<JsonNode> future = new CompletableFuture<>();
            pending.put(id, future);
            ObjectNode message = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method);
            message.set("params", params);
            try {
                write(message);
            } catch (IOException e) {
                pending.remove(id);
                throw e;
            }
            return future;
        }

        JsonNode request(String method, JsonNode params, long timeoutMs) throws IOException {
            CompletableFuture<JsonNode> future = send(method, params);
            try {
                return future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                throw new IOException(method + " got no answer within " + (timeoutMs / 1000) + " s");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException io) throw io;
                throw new IOException(cause == null ? e.getMessage() : cause.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(method + " was interrupted");
            }
        }

        void notifyServer(String method, JsonNode params) throws IOException {
            ObjectNode message = mapper.createObjectNode().put("jsonrpc", "2.0").put("method", method);
            message.set("params", params);
            write(message);
        }

        void respond(JsonNode id, JsonNode result) throws IOException {
            ObjectNode message = mapper.createObjectNode().put("jsonrpc", "2.0");
            message.set("id", id);
            message.set("result", result);
            write(message);
        }

        void respondError(JsonNode id, int code, String text) throws IOException {
            ObjectNode message = mapper.createObjectNode().put("jsonrpc", "2.0");
            message.set("id", id);
            message.putObject("error").put("code", code).put("message", text);
            write(message);
        }

        synchronized void write(JsonNode message) throws IOException {
            stdin.write(mapper.writeValueAsString(message));
            stdin.write('\n');
            stdin.flush();
        }

        private void readMessages() {
            IOException ending = null;
            try {
                readBoundedLines(process.getInputStream(), this::onLine);
            } catch (IOException e) {
                ending = e;
            }
            String tail = diagnosticTail();
            fail(new IOException((ending != null && !closed ? ending.getMessage() : "the agy ACP server exited")
                    + (tail.isEmpty() ? "" : ": " + tail)));
        }

        private void onLine(String line) {
            Consumer<String> observer = rawLineObserver;
            if (observer != null) {
                try {
                    observer.accept(line);
                } catch (RuntimeException e) {
                    if (listenerFailure == null) listenerFailure = e;
                }
            }
            if (line.isBlank()) return;
            JsonNode message;
            try {
                message = mapper.readTree(line);
            } catch (IOException notJson) {
                appendDiagnostic(line);
                return;
            }
            if (message == null || !message.isObject()) return;
            if (message.has("method")) {
                if (message.has("id")) onRequest(this, message);
                else onNotification(this, message);
                return;
            }
            JsonNode id = message.get("id");
            if (id == null || !id.canConvertToLong()) return;
            CompletableFuture<JsonNode> future = pending.remove(id.asLong());
            if (future == null) return;
            JsonNode error = message.get("error");
            if (error != null && !error.isNull()) {
                String text = error.path("message").asText("error");
                JsonNode data = error.get("data");
                if (data != null && !data.isNull()) text += ": " + (data.isTextual() ? data.asText() : data.toString());
                future.completeExceptionally(new RpcException(error.path("code").asInt(0), text));
            } else {
                future.complete(message.path("result"));
            }
        }

        private void readDiagnostics() {
            try {
                readBoundedLines(process.getErrorStream(), this::appendDiagnostic);
            } catch (IOException ignored) {
                // The process ended; the message reader reports it.
            }
        }

        private void appendDiagnostic(String line) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) return;
            synchronized (diagnostics) {
                if (diagnostics.length() >= MAX_DIAGNOSTIC_CHARS) return;
                diagnostics.append(trimmed, 0, Math.min(trimmed.length(),
                        MAX_DIAGNOSTIC_CHARS - diagnostics.length())).append('\n');
            }
        }

        /** A short human stderr tail; JSON log lines are dropped. */
        String diagnosticTail() {
            StringBuilder human = new StringBuilder();
            synchronized (diagnostics) {
                for (String line : diagnostics.toString().split("\n")) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("{")) continue;
                    human.append(human.length() > 0 ? " " : "").append(trimmed);
                    if (human.length() >= 400) break;
                }
            }
            return human.length() > 400 ? human.substring(0, 400) : human.toString();
        }

        void fail(IOException cause) {
            closed = true;
            for (CompletableFuture<JsonNode> future : pending.values()) future.completeExceptionally(cause);
            pending.clear();
            synchronized (usageMonitor) {
                usageMonitor.notifyAll();
            }
        }

        void shutdown() {
            closed = true;
            try {
                stdin.close();
            } catch (IOException ignored) {
                // Already closed.
            }
            process.toHandle().descendants().forEach(ProcessHandle::destroy);
            process.destroy();
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            fail(new IOException("the agy ACP server was stopped"));
            deleteAll(cleanup);
        }
    }

    /** Newline-delimited frames, each bounded by {@link #MAX_FRAME_CHARS}. */
    private static void readBoundedLines(InputStream input, Consumer<String> lines) throws IOException {
        try (Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            StringBuilder line = new StringBuilder();
            char[] buffer = new char[8192];
            int count;
            while ((count = reader.read(buffer)) != -1) {
                for (int i = 0; i < count; i++) {
                    char ch = buffer[i];
                    if (ch == '\n') {
                        lines.accept(line.toString());
                        line.setLength(0);
                    } else if (ch != '\r') {
                        if (line.length() >= MAX_FRAME_CHARS) {
                            throw new IOException("an agy ACP frame exceeds " + (MAX_FRAME_CHARS >> 20) + " MiB");
                        }
                        line.append(ch);
                    }
                }
            }
            if (!line.isEmpty()) lines.accept(line.toString());
        }
    }
}
