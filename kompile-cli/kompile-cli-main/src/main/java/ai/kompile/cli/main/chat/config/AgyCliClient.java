/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.agent.acp.AcpContent;
import ai.kompile.cli.common.agent.acp.AcpEvent;
import ai.kompile.cli.common.agent.acp.AgyAccountPolicy;
import ai.kompile.cli.common.agent.acp.AgyAcpSession;
import ai.kompile.cli.common.agent.acp.AgyAppDataDirSupport;
import ai.kompile.cli.common.agent.acp.AgyKompileServer;
import ai.kompile.cli.common.agent.acp.AgyNativeToolGuard;
import ai.kompile.cli.common.agent.acp.McpToolsReady;
import ai.kompile.cli.common.chat.sources.adapters.AgyAdapter;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.main.auth.AgyNativeLogin;
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.cli.main.chat.TranscriptLogScope;
import ai.kompile.cli.main.chat.agent.AgyAcpEvents;
import ai.kompile.cli.main.chat.agent.HarnessInstaller;
import ai.kompile.cli.main.chat.agent.SubagentContainment;
import ai.kompile.cli.main.chat.agent.SubagentDelegationGuard;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.main.chat.mcp.McpDiagnostics;
import ai.kompile.cli.main.chat.mcp.McpToolInjection;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The chat's transport for Gemini turns that run on the Antigravity CLI (agy).
 * <p>
 * Turns ride agy's Agent Client Protocol server ({@code agy acp}, {@link AgyAcpSession}):
 * one long-lived process per client holds the conversation, each turn is one
 * {@code session/prompt}, and the server's {@code session/update} stream arrives as the
 * {@link PassthroughStreamParser} events the chat already renders. A new conversation seeds
 * the earlier one as text ahead of the message; later turns stay in the same ACP session,
 * and a restarted server resumes it with {@code session/resume}. The server runs on the
 * login the chat chose ({@link #setLogin}: a stored Gemini credential, else agy's own
 * sign-in); a different login restarts it on the same conversation. agy owns its tool loop
 * and its compaction — the ownership split the Claude Code route has with {@code claude -p}.
 * <p>
 * The MCP config comes from the injection the owner runs once per client: Antigravity reads
 * the shared user-wide {@code ~/.gemini/config/mcp_config.json}, whose Kompile entry is the
 * same for every session. agy starts that server in its own working directory and environment,
 * so the server's transcript and workflow identity ride this client's launch environment
 * ({@link #setMcpServerEnvironment}). A Kompile worker adds its {@code tools: []} agent
 * ({@link McpToolInjection#agyWorkerWorkspace}).
 */
final class AgyCliClient implements AutoCloseable {

    static final class TurnNotStartedException extends Exception {
        TurnNotStartedException(String message) { super(message); }
    }

    static final class TurnFailedException extends Exception {
        TurnFailedException(String message) { super(message); }
    }

    private final String workingDirectory;
    private final AgyAcpSession acp = new AgyAcpSession();
    /** Memory files and skills this conversation used, re-delivered after agy compacts it. */
    private final NativeCompactionReload compactionReload;

    /** The agy conversation this client keeps; null until a session is open. */
    private volatile String nativeSessionId;
    private volatile boolean firstMessageSent;
    /** Resolved non-default {@code --app-data-dir} (e.g. {@code antigravity} for Desktop), preserved across turns. */
    private volatile String resolvedAppDataDir;
    /** Optional Desktop/app-data-dir {@code mcp_config.json} lease acquired for a cross-app resume. */
    private volatile Path injectedAppDataMcpConfig;
    private volatile boolean skipPermissions = true;
    /** KOMPILE_SUBAGENT_DEPTH of the agent this client serves; 0 for a top-level chat. */
    private volatile int subagentDepth;
    /** The delegating runner's run identity for a subagent's turns (ProgressTool.subagentEnvironment). */
    private volatile Map<String, String> subagentEnvironment = Map.of();
    private volatile BooleanSupplier cancellationCheck = () -> false;
    /** Tool calls this turn has observed, for the blank-turn report. */
    private final AtomicLong turnToolCalls = new AtomicLong();
    private volatile String lastToolName;
    /** Per-client memory mandate gate file ({@code {"gate":true|false}}), read by agy's hooks and MCP server. */
    private volatile boolean memoryGateClosed;
    private volatile Path memoryGateFile;
    private final Object memoryGateLock = new Object();
    /** Utility/one-shot mode: no tools, no Kompile MCP wait, no native-tool guard, preferred effort when offered. */
    private volatile boolean toolFree;
    private volatile String preferredEffort = "";
    /** Testing seams for isolated ACP server tests. */
    private volatile String binaryOverride;
    private volatile Map<String, String> extraLaunchEnvironment = Map.of();

    AgyCliClient(String workingDirectory) {
        this.workingDirectory = workingDirectory == null || workingDirectory.isBlank()
                ? "." : workingDirectory;
        this.compactionReload = new NativeCompactionReload(Path.of(this.workingDirectory), new ObjectMapper());
    }

    /** What this conversation must get back once agy compacts it; the caller prepends it. */
    NativeCompactionReload compactionReload() {
        return compactionReload;
    }

    /**
     * Feeds the compaction reload from one stream event: a settled Kompile memory or skill
     * call (paired with the call's parameters by tool name, in order), or agy's own compaction.
     */
    void observeForReload(PassthroughStreamParser.PassthroughEvent event,
                          Map<String, ArrayDeque<String>> toolInputs) {
        if (event instanceof PassthroughStreamParser.ToolUse use) {
            toolInputs.computeIfAbsent(use.name(), name -> new ArrayDeque<>()).addLast(use.input());
        } else if (event instanceof PassthroughStreamParser.ToolComplete done) {
            ArrayDeque<String> inputs = toolInputs.get(done.name());
            String input = inputs == null ? null : inputs.pollFirst();
            if (!done.error()) compactionReload.recordToolUse(done.name(), input, done.output());
        } else if (event instanceof PassthroughStreamParser.ContextCompacted) {
            compactionReload.compacted();
        }
    }

    void setSkipPermissions(boolean skipPermissions) {
        this.skipPermissions = skipPermissions;
    }

    /**
     * Run as a tool-free utility session (e.g., title generation or one-shot): no permission
     * bypass, no Kompile MCP wait, no native-tool guard, no memory gate file, and best-effort
     * {@code thought_level} selection when {@code preferredEffort} is non-blank.
     */
    void setToolFree(boolean toolFree, String preferredEffort) {
        this.toolFree = toolFree;
        this.preferredEffort = preferredEffort == null ? "" : preferredEffort.trim();
    }

    boolean isToolFree() {
        return toolFree;
    }

    String preferredEffort() {
        return preferredEffort;
    }

    /** Testing seam: the agy binary to launch instead of resolving {@code agy} from PATH. */
    void setBinaryOverride(String binary) {
        this.binaryOverride = binary;
    }

    /** Testing seam: extra environment variables added to the launched agy process. */
    void setExtraLaunchEnvironment(Map<String, String> environment) {
        this.extraLaunchEnvironment = environment == null ? Map.of() : Map.copyOf(environment);
    }

    /**
     * Serve a Kompile subagent: the server carries the depth into its environment (and so
     * into the kompile MCP server it starts), adds the sub-agent guard workspace, and the
     * turn stops when its stream shows a sub-agent tool anyway ({@link SubagentContainment}).
     */
    void setSubagentDepth(int depth) {
        this.subagentDepth = Math.max(0, depth);
    }

    /** The subagent run identity the server (and the Kompile MCP server it starts) carries. */
    void setSubagentEnvironment(Map<String, String> environment) {
        this.subagentEnvironment = environment == null ? Map.of() : Map.copyOf(environment);
    }

    /**
     * The Kompile tools a Kompile worker this client serves has loaded from its first request;
     * null when it serves no Kompile worker. A worker runs as {@link McpToolInjection#AGY_WORKER_AGENT}
     * ({@link McpToolInjection#agyWorkerWorkspace}): no Antigravity tool, on the shared Kompile
     * server, whose redirect targets are eager and every other tool lazy behind {@code call_mcp_tool}.
     */
    private volatile List<String> workerPreloadTools;

    void setWorkerPreloadTools(List<String> tools) {
        workerPreloadTools = tools == null ? null : List.copyOf(tools);
    }

    boolean servesKompileWorker() {
        return workerPreloadTools != null;
    }

    /**
     * The chat's process panel; its session id rides into agy's environment as
     * {@link ChatConfig#PARENT_SESSION_ENV} so the Kompile MCP server agy launches registers as a
     * child of that chat and routes edit-coordinator mail, wakes, and monitored processes back to it.
     */
    private volatile BackgroundProcessManager processPanel;

    void setProcessPanel(BackgroundProcessManager panel) {
        this.processPanel = panel;
    }

    BackgroundProcessManager processPanel() {
        return processPanel;
    }

    static String parentSessionId(BackgroundProcessManager panel) {
        String parent = panel == null ? null : panel.getSessionId();
        return parent == null || parent.isBlank() ? null : parent.trim();
    }

    /**
     * agy starts Kompile's MCP server with its own environment, so setting
     * {@code KOMPILE_PARENT_SESSION_ID} here lets the server register under the owning chat.
     * Mail addressed to the tool host and wakes it raises then reach the chat's mailbox bridge.
     */
    static void applyParentSession(Map<String, String> environment, String parentSession) {
        if (parentSession != null && !parentSession.isBlank()) {
            environment.put(ChatConfig.PARENT_SESSION_ENV, parentSession.trim());
        }
    }

    static void populateLaunchEnvironment(Map<String, String> environment,
                                          ChatConfig.AgyLogin selected,
                                          String parentSession,
                                          int depth,
                                          Map<String, String> runEnvironment,
                                          Map<String, String> serverEnvironment) {
        populateLaunchEnvironment(environment, selected, parentSession, depth,
                runEnvironment, serverEnvironment, null);
    }

    static void populateLaunchEnvironment(Map<String, String> environment,
                                          ChatConfig.AgyLogin selected,
                                          String parentSession,
                                          int depth,
                                          Map<String, String> runEnvironment,
                                          Map<String, String> serverEnvironment,
                                          Path memoryGateFile) {
        environment.put("GEMINI_CLI_TRUST_WORKSPACE", "true");
        applyLogin(environment, selected);
        applyParentSession(environment, parentSession);
        if (parentSession != null) {
            SessionTmpPaths.applyTmpEnvironment(environment, parentSession);
        }
        if (depth > 0) {
            environment.put(SubagentDelegationGuard.DEPTH_ENV, Integer.toString(depth));
            environment.putAll(runEnvironment);
            environment.remove(MemoryResponseMandate.TOOL_GATE_STATE_ENV);
        } else if (memoryGateFile != null) {
            environment.put(MemoryResponseMandate.TOOL_GATE_STATE_ENV, memoryGateFile.toString());
        } else {
            environment.remove(MemoryResponseMandate.TOOL_GATE_STATE_ENV);
        }
        if (serverEnvironment == null) {
            environment.remove(McpToolsReady.ENV);
        }
        McpToolInjection.applyAgyServerEnvironment(environment, serverEnvironment);
        // Ensure agy's Kompile MCP server registers toolSessionId == parentSessionId
        // even when no TranscriptLogScope was active when the client was created, replacing any
        // stale inherited KOMPILE_TRANSCRIPT_ID from an ancestor process (such as chat-harness).
        if (parentSession != null) {
            if (serverEnvironment == null || !serverEnvironment.containsKey(TranscriptLogScope.TRANSCRIPT_ID_ENV)) {
                environment.put(TranscriptLogScope.TRANSCRIPT_ID_ENV, parentSession);
            } else {
                environment.putIfAbsent(TranscriptLogScope.TRANSCRIPT_ID_ENV, parentSession);
            }
        }
    }

    /** Close or open the memory mandate's pre-tool gate for the running and any later agy process. */
    void setMemoryToolGate(boolean closed) {
        memoryGateClosed = closed;
        if (toolFree || subagentDepth > 0) return;
        Path gate = ensureMemoryGateFile();
        if (gate == null) return;
        try {
            MemoryResponseMandate.writeToolGate(gate, closed);
        } catch (IOException e) {
            McpDiagnostics.log("[MCP] Warning: could not update the agy memory gate: " + e.getMessage());
        }
    }

    private Path ensureMemoryGateFile() {
        if (toolFree || subagentDepth > 0) return null;
        Path existing = memoryGateFile;
        if (existing != null) return existing;
        synchronized (memoryGateLock) {
            if (memoryGateFile != null) return memoryGateFile;
            try {
                Path dir = KompileHome.runtimeDirectory().toPath().resolve("memory-mandate");
                Files.createDirectories(dir);
                sweepStaleGateFiles(dir);
                Path gate = Files.createTempFile(dir, "agy-gate-" + ProcessHandle.current().pid() + "-", ".json");
                gate.toFile().deleteOnExit();
                MemoryResponseMandate.writeToolGate(gate, memoryGateClosed);
                memoryGateFile = gate;
                return gate;
            } catch (IOException e) {
                McpDiagnostics.log("[MCP] Warning: could not create the agy memory gate file: " + e.getMessage());
                return null;
            }
        }
    }

    private static void sweepStaleGateFiles(Path dir) {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir, "agy-gate-*.json")) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                int firstDash = "agy-gate-".length();
                int nextDash = name.indexOf('-', firstDash);
                if (nextDash <= firstDash) continue;
                try {
                    long pid = Long.parseLong(name.substring(firstDash, nextDash));
                    if (ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isEmpty()) {
                        Files.deleteIfExists(entry);
                    }
                } catch (NumberFormatException | IOException ignored) {
                    // Best-effort cleanup of exited processes.
                }
            }
        } catch (IOException ignored) {
            // Directory sweep is best-effort.
        }
    }

    /**
     * The identity of the Kompile server agy starts from the shared config
     * ({@link McpToolInjection#agyServerEnvironment}); null when no Kompile server was injected.
     * With one, a new server's first prompt waits until agy holds Kompile's tools.
     */
    private volatile Map<String, String> mcpServerEnvironment;

    void setMcpServerEnvironment(Map<String, String> environment) {
        this.mcpServerEnvironment = environment == null ? null : Map.copyOf(environment);
    }

    /** Session-scoped external MCP servers forwarded natively in ACP {@code session/new}. */
    private volatile List<AcpProtocol.McpServerConfig> additionalMcpServers = List.of();

    void setAdditionalMcpServers(List<AcpProtocol.McpServerConfig> servers) {
        this.additionalMcpServers = servers == null ? List.of() : List.copyOf(servers);
    }

    static List<AgyAcpSession.McpServer> toAgyMcpServers(List<AcpProtocol.McpServerConfig> servers) {
        if (servers == null || servers.isEmpty()) return List.of();
        List<AgyAcpSession.McpServer> out = new ArrayList<>();
        for (AcpProtocol.McpServerConfig s : servers) {
            if (s == null || s.name() == null || s.name().isBlank()) continue;
            if ("kompile".equalsIgnoreCase(s.name().trim())) continue;
            if (s.isRemote()) {
                out.add(AgyAcpSession.McpServer.remote(s.name().trim(), s.url()));
            } else if (s.command() != null && !s.command().isBlank()) {
                out.add(AgyAcpSession.McpServer.stdio(s.name().trim(), s.command(), s.args(), s.env()));
            }
        }
        return List.copyOf(out);
    }

    /** The stored Gemini API key the server runs on; null runs agy on its own sign-in. */
    private volatile ChatConfig.AgyLogin login;

    void setLogin(ChatConfig.AgyLogin login) {
        this.login = login;
    }

    /**
     * Text a new or resumed session appends to agy's own system prompt (ACP
     * {@code _meta.antigravity.systemPrompt.append}); null appends nothing. Only a session on a
     * login Google allows a harness on carries Kompile's instructions this way.
     */
    private volatile String systemPromptAppend;

    void setSystemPromptAppend(String systemPromptAppend) {
        this.systemPromptAppend = systemPromptAppend == null || systemPromptAppend.isBlank()
                ? null : systemPromptAppend.strip();
    }

    /** Variables through which agy would take a credential other than the one this chat chose. */
    static final List<String> CREDENTIAL_ENVIRONMENT = List.of(
            "GEMINI_API_KEY", "GOOGLE_API_KEY", "AGY_ADC_AUTH");

    /**
     * Point agy's environment at exactly the chat's login: an inherited key or ADC switch
     * never decides it. No login keeps agy on its own sign-in; an API key rides as
     * {@code GEMINI_API_KEY}.
     */
    static void applyLogin(Map<String, String> environment, ChatConfig.AgyLogin login) {
        CREDENTIAL_ENVIRONMENT.forEach(environment::remove);
        if (login != null && login.geminiApiKey() != null) {
            environment.put("GEMINI_API_KEY", login.geminiApiKey());
        }
    }

    /**
     * Which login a server runs on, for reuse decisions only: the credential name plus a
     * fingerprint of the key, or agy's active own-login state, so a changed key or switched
     * Google account restarts the server. Never logged.
     */
    static String loginIdentity(ChatConfig.AgyLogin login) {
        return loginIdentity(login, null, null, false);
    }

    static String loginIdentity(ChatConfig.AgyLogin login, String binary, Path geminiDir,
                                boolean allowLiveStatusProbe) {
        if (login == null) {
            Path resolvedDir = geminiDir != null ? geminiDir : AgyAccountPolicy.geminiDir(System.getenv());
            return allowLiveStatusProbe
                    ? AgyNativeLogin.resolveOwnLoginIdentity(binary, resolvedDir, true)
                    : AgyNativeLogin.ownLoginIdentity(resolvedDir);
        }
        return login.credentialName() + "#" + Integer.toHexString(("key:" + login.geminiApiKey()).hashCode());
    }

    void setCancellationCheck(BooleanSupplier check) {
        this.cancellationCheck = check == null ? () -> false : check;
    }

    String nativeSessionId() {
        return nativeSessionId;
    }

    boolean firstTurnSent() {
        return firstMessageSent;
    }

    /** Forget the native conversation: the next turn starts a fresh one (seeded again). */
    void startNewSession() {
        nativeSessionId = null;
        firstMessageSent = false;
        acp.forgetSession();
    }

    /** Reattach to an existing agy conversation across restarts without starting a new one. */
    void resumeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        if (!Objects.equals(nativeSessionId, sessionId)) {
            acp.forgetSession();
            resolvedAppDataDir = null;
        }
        nativeSessionId = sessionId;
        firstMessageSent = true;
    }

    @Override
    public void close() {
        acp.close();
        Path appDataMcp = injectedAppDataMcpConfig;
        injectedAppDataMcpConfig = null;
        McpToolInjection.removeTools(appDataMcp);
        Path gate;
        synchronized (memoryGateLock) {
            gate = memoryGateFile;
            memoryGateFile = null;
        }
        if (gate != null) {
            try {
                Files.deleteIfExists(gate);
            } catch (IOException ignored) {
                // Best-effort cleanup.
            }
        }
    }

    /**
     * Dedicated scratch workspace for internal tool-free judge/enforcer/utility turns so their
     * ephemeral sessions do not pollute the user's project workspace in agy's conversation catalog.
     */
    private static Path resolveUtilityWorkDir(String fallbackWorkingDirectory) {
        Path dir = ai.kompile.cli.common.KompileHome.runtimeDirectory().toPath().resolve("agy-utility");
        try {
            Files.createDirectories(dir);
            return dir;
        } catch (IOException e) {
            return Path.of(fallbackWorkingDirectory);
        }
    }

    /** Ask agy to stop the running turn; the server and conversation stay usable. */
    void cancelActiveRun() {
        acp.cancel();
    }

    /**
     * The {@code agy acp} arguments for this client: permission bypass, the native-tool guard
     * (agy's file, shell, search and web tools redirected to Kompile's), the subagent guard
     * workspace for a subagent, and the worker agent with its workspace for a Kompile worker.
     */
    List<String> launchArguments() throws TurnNotStartedException {
        List<String> arguments = new ArrayList<>(List.of("acp"));
        if (toolFree) {
            // Utility sessions run without permission auto-approval, native-tool redirects,
            // subagent containment, or worker tool profiles.
            return arguments;
        }
        if (skipPermissions) arguments.add("--dangerously-skip-permissions");
        if (mcpServerEnvironment != null) {
            try {
                arguments.addAll(AgyNativeToolGuard.launchArguments());
            } catch (IOException e) {
                throw new TurnNotStartedException("BLOCKED: could not prepare the guard that keeps agy on Kompile's "
                        + "tools, so agy is not launched: " + e.getMessage());
            }
        }
        if (subagentDepth > 0) {
            try {
                arguments.addAll(SubagentContainment.launchArguments("agy"));
            } catch (IOException e) {
                throw new TurnNotStartedException("BLOCKED: could not prepare the agy subagent guard, "
                        + "so the subagent is not launched: " + e.getMessage());
            }
        }
        List<String> preload = workerPreloadTools;
        if (preload != null) {
            try {
                Path workspace = McpToolInjection.agyWorkerWorkspace();
                arguments.addAll(List.of("--agent", McpToolInjection.AGY_WORKER_AGENT,
                        "--add-dir", workspace.toString()));
            } catch (IOException e) {
                throw new TurnNotStartedException("BLOCKED: could not prepare the agy worker's Kompile tools, "
                        + "so the worker is not launched: " + e.getMessage());
            }
        }
        return arguments;
    }

    /**
     * Run one agy turn. Returns the settled turn text. The conversation id stays
     * in this client; per-event observations surface through {@code onEvent}.
     * Failure kinds shape replayability: problems before the turn reaches agy are
     * replayable ({@link TurnNotStartedException}); anything after is not
     * ({@link TurnFailedException}).
     *
     * @param model  the model id agy runs the turn on, or null for the session's current one
     * @param prompt the full turn prompt (system instructions, restored seed, user message)
     */
    String send(String model, String prompt, Consumer<PassthroughStreamParser.PassthroughEvent> onEvent)
            throws TurnNotStartedException, TurnFailedException {
        return send(model, prompt, List.of(), onEvent);
    }

    /** {@link #send(String, String, Consumer)} with images or files after the prompt text. */
    String send(String model, String prompt, List<AcpContent> attachments,
                Consumer<PassthroughStreamParser.PassthroughEvent> onEvent)
            throws TurnNotStartedException, TurnFailedException {
        return send(model, prompt, attachments, onEvent, null);
    }

    /** {@link #send(String, String, List, Consumer)} with live ACP {@code usage_update} observations. */
    String send(String model, String prompt, List<AcpContent> attachments,
                Consumer<PassthroughStreamParser.PassthroughEvent> onEvent,
                Consumer<AgyAcpSession.ContextUsage> onContextUsage)
            throws TurnNotStartedException, TurnFailedException {
        return sendAcp(model, prompt, attachments, AgyAcpEvents.forwardingTo(onEvent), onContextUsage);
    }

    /**
     * Run one agy turn, delivering raw {@link AcpEvent}s (preserving ACP {@code toolCallId}
     * and late {@link AcpEvent.ToolUpdated} input/name updates) to {@code onAcpEvent}.
     */
    String sendAcp(String model, String prompt, List<AcpContent> attachments,
                   Consumer<AcpEvent> onAcpEvent,
                   Consumer<AgyAcpSession.ContextUsage> onContextUsage)
            throws TurnNotStartedException, TurnFailedException {
        if (prompt == null || prompt.isBlank()) {
            throw new TurnFailedException("The agy turn prompt is empty");
        }
        if (firstMessageSent && (nativeSessionId == null || nativeSessionId.isBlank())) {
            throw new TurnFailedException("Missing agy conversation id for exact resume");
        }
        String binary = binaryOverride;
        if (binary == null || binary.isBlank()) {
            binary = SubprocessAgentRunner.resolveAgentBinary("agy");
        }
        if (binary == null) {
            binary = HarnessInstaller.ensureInstalled("agy", System.out::println);
        }
        if (binary == null) {
            throw new TurnNotStartedException("The 'agy' CLI is not installed or not on PATH;"
                    + " install Antigravity with `/install agy` and run `kompile auth login agy` once");
        }
        if (cancellationCheck.getAsBoolean()) {
            throw new TurnFailedException("Native run cancelled");
        }
        boolean utilityToolFree = toolFree;
        boolean effectiveSkipPermissions = !utilityToolFree && skipPermissions;
        int depth = utilityToolFree ? 0 : subagentDepth;
        Map<String, String> runEnvironment = depth > 0 ? subagentEnvironment : Map.of();
        ChatConfig.AgyLogin selected = login;
        String instructions = systemPromptAppend;
        Map<String, String> serverEnvironment = utilityToolFree ? null : mcpServerEnvironment;
        Map<String, String> extraEnvironment = extraLaunchEnvironment;
        String parentSession = utilityToolFree ? null : parentSessionId(processPanel);
        Path gateFile = utilityToolFree || depth > 0 ? null : ensureMemoryGateFile();
        List<String> baseArguments = launchArguments();
        String initialAppDataDir = null;
        if (firstMessageSent && nativeSessionId != null && !nativeSessionId.isBlank()
                && AgyAppDataDirSupport.currentAppDataDir(baseArguments) == null) {
            initialAppDataDir = resolvedAppDataDir;
            if (initialAppDataDir == null) {
                initialAppDataDir = new AgyAdapter().resolveAppDataDir(nativeSessionId).orElse(null);
                if (initialAppDataDir != null
                        && !AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR.equals(initialAppDataDir)) {
                    resolvedAppDataDir = initialAppDataDir;
                }
            }
        }
        Map<String, String> effectiveGeminiEnv = new HashMap<>(System.getenv());
        effectiveGeminiEnv.putAll(extraEnvironment);
        Path geminiDir = AgyAccountPolicy.geminiDir(effectiveGeminiEnv);
        boolean allowLiveStatusProbe = (binaryOverride == null || binaryOverride.isBlank())
                && !extraEnvironment.containsKey("GEMINI_HOME");
        Path launchWorkDir = utilityToolFree ? resolveUtilityWorkDir(workingDirectory) : Path.of(workingDirectory);
        List<AgyAcpSession.McpServer> sessionMcpServers = new ArrayList<>(utilityToolFree
                ? List.of() : toAgyMcpServers(additionalMcpServers));
        if (!utilityToolFree && serverEnvironment != null
                && sessionMcpServers.stream().noneMatch(s -> AgyKompileServer.NAME.equals(s.name()))) {
            String cliLauncher = AgyKompileServer.installedLauncher();
            if (cliLauncher != null) {
                AgyAcpSession.McpServer kompileServer = AgyKompileServer.forSession(
                        cliLauncher, launchWorkDir, null, serverEnvironment);
                if (kompileServer != null) {
                    sessionMcpServers.add(kompileServer);
                }
            }
        }
        String loginId = loginIdentity(selected, binary, geminiDir, allowLiveStatusProbe);
        String resolvedBinary = binary;
        java.util.function.Function<String, AgyAcpSession.Launch> launchForAppDataDir = appDir -> {
            List<String> args = new ArrayList<>(baseArguments);
            boolean nonDefaultAppDir = appDir != null && !appDir.isBlank()
                    && !AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR.equals(appDir)
                    && AgyAppDataDirSupport.currentAppDataDir(args) == null;
            if (nonDefaultAppDir) {
                args.add(AgyAppDataDirSupport.APP_DATA_DIR_FLAG);
                args.add(appDir);
                if (!utilityToolFree && serverEnvironment != null && injectedAppDataMcpConfig == null) {
                    try {
                        injectedAppDataMcpConfig = McpToolInjection.injectAgyAppDataDir(appDir, extraEnvironment);
                    } catch (IOException e) {
                        McpDiagnostics.log("[MCP] Warning: could not inject Antigravity app-data-dir MCP config ("
                                + appDir + "): " + e.getMessage());
                    }
                }
            }
            String id = String.join("\u0000", args) + "|"
                    + loginId
                    + "|toolFree=" + utilityToolFree
                    + "|parent=" + (parentSession == null ? "" : parentSession)
                    + "|depth=" + depth + "|" + new TreeMap<>(runEnvironment)
                    + "|" + (serverEnvironment == null ? "no-kompile-server" : new TreeMap<>(serverEnvironment))
                    + "|" + new TreeMap<>(extraEnvironment)
                    + "|mcp=" + sessionMcpServers
                    + "|gate=" + (gateFile == null ? "" : gateFile);
            AgyAcpSession.Launch built = new AgyAcpSession.Launch(resolvedBinary, args, launchWorkDir,
                    environment -> {
                        populateLaunchEnvironment(environment, selected, parentSession, depth,
                                runEnvironment, serverEnvironment, gateFile);
                        environment.putAll(extraEnvironment);
                        return List.of();
                    }, id, effectiveSkipPermissions, sessionMcpServers, instructions);
            return serverEnvironment != null ? built.awaitingKompileTools() : built;
        };
        AgyAcpSession.Launch launch = launchForAppDataDir.apply(initialAppDataDir);

        String sessionId;
        acp.setContextUsageListener(onContextUsage);
        try {
            sessionId = AgyAppDataDirSupport.openWithAppDataDirRetry(
                    acp, launch, firstMessageSent ? nativeSessionId : null,
                    requiredDir -> {
                        resolvedAppDataDir = requiredDir;
                        return launchForAppDataDir.apply(requiredDir);
                    });
            acp.selectOption("model", model);
            String effort = preferredEffort;
            if (utilityToolFree && !effort.isBlank()) {
                try {
                    acp.selectOption("thought_level", effort);
                } catch (AgyAcpSession.NotStartedException ignored) {
                    // Models without a thought_level option keep their default effort.
                }
            }
            if (onContextUsage != null) {
                AgyAcpSession.ContextUsage currentUsage = acp.contextUsage();
                if (currentUsage != null && currentUsage.contextWindowTokens() > 0L) {
                    onContextUsage.accept(currentUsage);
                }
            }
        } catch (AgyAcpSession.NotStartedException e) {
            acp.setContextUsageListener(null);
            throw new TurnNotStartedException(e.getMessage());
        }
        if (instructions != null && !acp.appendsSystemPrompt()) {
            // An agy without the system-prompt append takes the instructions ahead of the turn.
            prompt = "[Instructions]\n" + instructions + "\n\n" + prompt;
        }
        if (firstMessageSent && !Objects.equals(nativeSessionId, sessionId)) {
            throw new TurnFailedException("agy changed the exact resumed conversation id");
        }
        nativeSessionId = sessionId;

        AtomicReference<String> failure = new AtomicReference<>();
        Map<String, String> toolInputsById = new HashMap<>();
        turnToolCalls.set(0);
        lastToolName = null;
        acp.setRawLineObserver(depth <= 0 ? null : line -> {
            String delegated = SubagentContainment.violationInLine("agy", line);
            if (delegated != null) failure.compareAndSet(null, "agy " + delegated);
        });
        Consumer<AcpEvent> events = event -> {
            if (failure.get() != null) return;
            if (event instanceof AcpEvent.ToolStarted started) {
                turnToolCalls.incrementAndGet();
                lastToolName = started.name();
                if (depth > 0) {
                    String violation = SubagentContainment.violation("agy", started.name());
                    if (violation != null) {
                        failure.compareAndSet(null, "agy " + violation);
                        return;
                    }
                }
                if (started.toolCallId() != null && !started.toolCallId().isEmpty()) {
                    toolInputsById.put(started.toolCallId(), started.input() == null ? "" : started.input());
                }
            } else if (event instanceof AcpEvent.ToolUpdated updated) {
                if (updated.name() != null && !updated.name().isBlank()) {
                    lastToolName = updated.name();
                }
                if (depth > 0) {
                    String violation = SubagentContainment.violation("agy", updated.name());
                    if (violation != null) {
                        failure.compareAndSet(null, "agy " + violation);
                        return;
                    }
                }
                if (updated.toolCallId() != null && !updated.toolCallId().isEmpty()
                        && updated.input() != null && !updated.input().isEmpty()) {
                    toolInputsById.put(updated.toolCallId(), updated.input());
                }
            } else if (event instanceof AcpEvent.ToolFinished finished) {
                String input = finished.toolCallId() == null ? null : toolInputsById.remove(finished.toolCallId());
                if (!finished.failed()) compactionReload.recordToolUse(finished.name(), input, finished.output());
            }
            if (onAcpEvent != null) onAcpEvent.accept(event);
        };
        AgyAcpSession.TurnResult result;
        try {
            // No time limit: a turn ends when agy ends it, the user cancels, or agy exits.
            result = acp.prompt(prompt, attachments, events,
                    () -> cancellationCheck.getAsBoolean() || failure.get() != null, 0L);
        } catch (AgyAcpSession.NotStartedException e) {
            throw new TurnNotStartedException(e.getMessage());
        } catch (AgyAcpSession.TurnFailedException e) {
            // The prompt was already sent to nativeSessionId; any continuation retry must
            // resume this conversation rather than opening a blank session/new.
            firstMessageSent = true;
            if (failure.get() != null) throw new TurnFailedException(failure.get());
            throw new TurnFailedException(e.getMessage());
        } finally {
            acp.setRawLineObserver(null);
            acp.setContextUsageListener(null);
        }
        if (failure.get() != null) {
            firstMessageSent = true;
            throw new TurnFailedException(failure.get());
        }
        // A settled turn with no response text is not a quiet success: it is the CLI
        // admitting it produced nothing (e.g. a silent quota cutoff). Surface it instead
        // of letting the chat render an empty answer.
        if (result.text().isBlank()) {
            firstMessageSent = true;
            long tools = turnToolCalls.get();
            throw new TurnFailedException("agy settled the turn with no response text"
                    + (result.stopReason().isBlank() || "end_turn".equals(result.stopReason())
                            ? "" : " (stop reason " + result.stopReason() + ")")
                    + (tools == 0 ? ""
                            : " after " + tools + " tool call" + (tools == 1 ? "" : "s")
                            + " (last: " + lastToolName + ")"));
        }
        firstMessageSent = true;
        return result.text();
    }
}
