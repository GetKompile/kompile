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

package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.mcp.McpBundleToolLoader;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.ProcessManagementTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import ai.kompile.cli.main.chat.workflow.WorkflowModelDefaults;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.cli.main.chat.workflow.WorkflowTeam;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatRepl;
import ai.kompile.cli.main.chat.activity.ActivityStorage;
import ai.kompile.cli.main.chat.activity.ConversationActivityService;
import ai.kompile.cli.main.chat.ModelFailoverController;
import ai.kompile.cli.main.chat.ChatMemory;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.ChatTitleGenerator;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.SharedProcessMirror;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.AgentRunController;
import ai.kompile.cli.main.chat.agent.AgenticChatLoop;
import ai.kompile.cli.main.chat.agent.CustomAgentLoader;
import ai.kompile.cli.main.chat.agent.ProjectChatContext;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.SessionModelLadder;

/**
 * Runs kompile's native agent ({@link AgenticChatLoop}) for a single prompt,
 * non-interactively, and streams its text to stdout — the engine behind
 * {@code kompile exec} (analogous to {@code codex exec} / {@code opencode run}).
 *
 * <p>The harness build mirrors {@code EvalRunner.executeInternal}: load the local
 * LLM {@link ChatConfig}, create a {@link DirectLlmClient}, auto-approve permissions
 * (no interactive prompts are possible), and run one {@code loop.chat(...)} turn.
 *
 * <p><b>Output routing.</b> The loop streams assistant text through
 * {@code DirectLlmClient.printStreamingChunk} and prints all of its "chrome"
 * (step markers, tool indicators, spinners) directly to {@code System.out}. To keep
 * stdout clean and pipe-friendly we:
 * <ul>
 *   <li>use {@link CapturingLlmClient}, which overrides {@code printStreamingChunk}
 *       to forward the <em>raw</em> text (no markdown/ANSI) to a mode-specific sink
 *       on the real stdout; and</li>
 *   <li>redirect {@code System.out} to stderr (or a sink in quiet mode) for the
 *       duration of the run, so all chrome lands on stderr.</li>
 * </ul>
 * Our own output always goes through the captured {@code realOut}/{@code realErr}
 * references, independent of the {@code System.out} redirect.
 */
public final class HeadlessAgentRunner {

    /** System.out is process-global; serialize the temporary chrome redirect. */
    private static final Object STDOUT_REDIRECT_LOCK = new Object();

    /** How the agent's output is presented on stdout. */
    public enum OutputMode {
        /** Stream raw assistant text to stdout; chrome/progress to stderr. */
        TEXT,
        /** Print only the final response text to stdout; suppress everything else. */
        QUIET,
        /** Emit a JSONL event stream (session/text/tool/result) to stdout; chrome to stderr. */
        JSON
    }

    /** Immutable run configuration. */
    public record Options(
            String prompt,
            String sessionId,
            boolean resume,
            String agentName,
            String modelOverride,
            OutputMode outputMode,
            Path workingDirectory,
            long timeoutMs,
            Path outputLastMessage,
            String crawlBaseUrl,
            AgentRunController runController,
            HeadlessRunEventSink eventSink,
            ChatConfig chatConfig,
            String serverBaseUrl,
            boolean ragEnabled,
            boolean memoryEnabled,
            String roleName,
            boolean autoApproveTools,
            List<AttachmentInput> attachments,
            WebChatInput webInput,
            ChatSessionStateStore sessionStateStore) {

        public Options {
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
        }

        /**
         * Session state root used for durable web selections; {@code null} uses the
         * Kompile-home default, matching pre-injection behavior.
         */
        public ChatSessionStateStore sessionStateStoreOrDefault() {
            return sessionStateStore != null ? sessionStateStore : new ChatSessionStateStore();
        }

        /** Test/injection seam: run with an explicit session state root. */
        public Options withSessionStateStore(ChatSessionStateStore store) {
            return new Options(prompt, sessionId, resume, agentName, modelOverride, outputMode,
                    workingDirectory, timeoutMs, outputLastMessage, crawlBaseUrl, runController,
                    eventSink, chatConfig, serverBaseUrl, ragEnabled, memoryEnabled, roleName,
                    autoApproveTools, attachments, webInput, store);
        }

        public Options withWebInput(WebChatInput input) {
            return new Options(prompt, sessionId, resume, agentName, modelOverride, outputMode,
                    workingDirectory, timeoutMs, outputLastMessage, crawlBaseUrl, runController,
                    eventSink, chatConfig, serverBaseUrl, ragEnabled, memoryEnabled, roleName,
                    autoApproveTools, attachments, input, sessionStateStore);
        }

        /** Compatibility constructor for the pre-store (attachments, webInput) shape. */
        public Options(String prompt, String sessionId, boolean resume, String agentName,
                       String modelOverride, OutputMode outputMode, Path workingDirectory,
                       long timeoutMs, Path outputLastMessage, String crawlBaseUrl,
                       AgentRunController runController, HeadlessRunEventSink eventSink,
                       ChatConfig chatConfig, String serverBaseUrl, boolean ragEnabled,
                       boolean memoryEnabled, String roleName, boolean autoApproveTools,
                       List<AttachmentInput> attachments,
                       WebChatInput webInput) {
            this(prompt, sessionId, resume, agentName, modelOverride, outputMode,
                    workingDirectory, timeoutMs, outputLastMessage, crawlBaseUrl,
                    runController, eventSink, chatConfig, serverBaseUrl, ragEnabled,
                    memoryEnabled, roleName, autoApproveTools, attachments, webInput, null);
        }

        /** Existing exec callers retain plain prompt semantics. */
        public Options(String prompt, String sessionId, boolean resume, String agentName,
                       String modelOverride, OutputMode outputMode, Path workingDirectory,
                       long timeoutMs, Path outputLastMessage, String crawlBaseUrl,
                       AgentRunController runController, HeadlessRunEventSink eventSink,
                       ChatConfig chatConfig, String serverBaseUrl, boolean ragEnabled,
                       boolean memoryEnabled, String roleName, boolean autoApproveTools,
                       List<AttachmentInput> attachments) {
            this(prompt, sessionId, resume, agentName, modelOverride, outputMode,
                    workingDirectory, timeoutMs, outputLastMessage, crawlBaseUrl,
                    runController, eventSink, chatConfig, serverBaseUrl, ragEnabled,
                    memoryEnabled, roleName, autoApproveTools, attachments, null, null);
        }

        /** Compatibility constructor for callers compiled against the pre-attachment shape. */
        public Options(String prompt, String sessionId, boolean resume, String agentName,
                       String modelOverride, OutputMode outputMode, Path workingDirectory,
                       long timeoutMs, Path outputLastMessage, String crawlBaseUrl,
                       AgentRunController runController, HeadlessRunEventSink eventSink,
                       ChatConfig chatConfig, String serverBaseUrl, boolean ragEnabled,
                       boolean memoryEnabled, String roleName, boolean autoApproveTools) {
            this(prompt, sessionId, resume, agentName, modelOverride, outputMode,
                    workingDirectory, timeoutMs, outputLastMessage, crawlBaseUrl,
                    runController, eventSink, chatConfig, serverBaseUrl, ragEnabled,
                    memoryEnabled, roleName, autoApproveTools, List.of());
        }

        /** Backward-compatible options used by the general {@code kompile exec} command. */
        public Options(String prompt, String sessionId, boolean resume, String agentName,
                       String modelOverride, OutputMode outputMode, Path workingDirectory,
                       long timeoutMs, Path outputLastMessage) {
            this(prompt, sessionId, resume, agentName, modelOverride, outputMode,
                    workingDirectory, timeoutMs, outputLastMessage, null, null, null,
                    null, null, false, false, null, true, List.of());
        }

        /** Backward-compatible options used by crawl workers. */
        public Options(String prompt, String sessionId, boolean resume, String agentName,
                       String modelOverride, OutputMode outputMode, Path workingDirectory,
                       long timeoutMs, Path outputLastMessage, String crawlBaseUrl,
                       AgentRunController runController) {
            this(prompt, sessionId, resume, agentName, modelOverride, outputMode,
                    workingDirectory, timeoutMs, outputLastMessage, crawlBaseUrl,
                    runController, null, null, null, false, false, null, true, List.of());
        }

        /** Compatibility constructor for callers that supplied an observational event sink. */
        public Options(String prompt, String sessionId, boolean resume, String agentName,
                       String modelOverride, OutputMode outputMode, Path workingDirectory,
                       long timeoutMs, Path outputLastMessage, String crawlBaseUrl,
                       AgentRunController runController, HeadlessRunEventSink eventSink) {
            this(prompt, sessionId, resume, agentName, modelOverride, outputMode,
                    workingDirectory, timeoutMs, outputLastMessage, crawlBaseUrl,
                    runController, eventSink, null, null, false, false, null, true,
                    List.of());
        }
    }

    /** Run outcome. {@code exitCode} 0 = ok, 124 = timed out, 1 = error. */
    public record Result(int exitCode, String text, String sessionId) {}

    private final WebHarnessControls webControls;
    private ProductSessionRuntime productSession;

    public static HeadlessAgentRunner productWorker(ProductSessionRuntime session) {
        HeadlessAgentRunner runner = new HeadlessAgentRunner();
        runner.productSession = java.util.Objects.requireNonNull(session);
        return runner;
    }
    /** The web command the caller already resolved; resolving it again would apply its effects twice. */
    private final WebCommandResolver.Resolution resolvedCommand;

    public HeadlessAgentRunner() { this(null); }

    public HeadlessAgentRunner(WebHarnessControls webControls) { this(webControls, null); }

    public HeadlessAgentRunner(WebHarnessControls webControls, WebCommandResolver.Resolution resolvedCommand) {
        this.webControls = webControls;
        this.resolvedCommand = resolvedCommand;
    }

    public Result run(Options opts) {
        synchronized (STDOUT_REDIRECT_LOCK) {
            try {
                if (webControls != null && (opts.webInput() == null || opts.outputMode() != OutputMode.JSON))
                    throw new IllegalArgumentException("Live controls require web-json input and JSON output");
                return runWithRedirect(opts);
            } finally {
                if (webControls != null) webControls.close();
                if (productSession != null) productSession.close();
            }
        }
    }

    private Result runWithRedirect(Options opts) {
        final PrintStream realOut = System.out;
        final PrintStream realErr = System.err;
        final ObjectMapper mapper = JsonUtils.standardMapper();
        HeadlessRunEventSink configuredEventSink = opts.eventSink();
        if (configuredEventSink == null && opts.outputMode() == OutputMode.JSON) {
            configuredEventSink = event -> {
                synchronized (realOut) {
                    realOut.println(ExecJsonEvents.event(mapper, event));
                    realOut.flush();
                }
            };
        }
        EventPublisher events = new EventPublisher(configuredEventSink);
        final PrintStream chromeTarget = (opts.outputMode() == OutputMode.QUIET)
                ? new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8)
                : realErr;
        System.setOut(chromeTarget);
        try {
            return runInternal(opts, realOut, realErr, mapper, events);
        } catch (RuntimeException e) {
            boolean durableCommand = opts.webInput() != null
                    && opts.webInput().rawInput().stripLeading().matches("(?s)/subagents(?:\\s.*)?");
            String message = durableCommand ? "Durable child command failed; no configuration details are exposed."
                    : e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            events.publishTerminal(HeadlessRunEvent.failed(opts.sessionId(), message, 1));
            if (opts.outputMode() != OutputMode.JSON) {
                if (System.getenv("KOMPILE_CHAT_DEBUG") != null) e.printStackTrace(realErr);
                realErr.println("Error: " + message);
            }
            return new Result(1, "", opts.sessionId());
        } finally {
            System.setOut(realOut);
            if (chromeTarget != realErr) {
                chromeTarget.close();
            }
        }
    }

    private Result runInternal(Options opts, PrintStream realOut, PrintStream realErr,
                               ObjectMapper mapper, EventPublisher events) {
        final var productPolicy = productSession == null ? null : productSession.policy();
        if (productPolicy != null && (opts.autoApproveTools() || opts.webInput() != null
                || opts.serverBaseUrl() != null || opts.roleName() != null || opts.agentName() != null
                || opts.resume() || opts.modelOverride() != null || opts.outputMode() != OutputMode.JSON
                || opts.memoryEnabled() || opts.ragEnabled() || !opts.attachments().isEmpty()
                || opts.timeoutMs() != 0 || opts.outputLastMessage() != null || opts.crawlBaseUrl() != null
                || (opts.prompt() != null && !opts.prompt().isBlank())
                || !opts.workingDirectory().toAbsolutePath().normalize().equals(productPolicy.workspace())))
            throw new IllegalArgumentException("Incompatible product worker options");
        // Explicit web input only: commands cannot fall through into an LLM, even
        // without provider configuration. Do not load memory/project instructions first.
        WebCommandResolver.Resolution webResolution = opts.webInput() == null ? null
                : resolvedCommand != null ? resolvedCommand
                : WebCommandResolver.resolveForRun(opts.webInput(), opts.workingDirectory(),
                        opts.sessionStateStoreOrDefault(), opts.chatConfig(),
                        new WebCommandResolver.RunPermissions(opts.agentName(), opts.roleName(), opts.autoApproveTools(),
                                opts.serverBaseUrl() != null || WorkflowSessionContext.current() != null));
        boolean durableResume = WebDurableSubagents.isResume(webResolution);
        boolean compactCommand = isWebCompactCommand(webResolution);
        if (webResolution != null && webResolution.isCommandOutcome() && !durableResume && !compactCommand) {
            events.publish(HeadlessRunEvent.started(opts.sessionId(), null,
                    opts.workingDirectory().toString(), Map.of("mode", "command")));
            events.publish(HeadlessRunEvent.commandOutcome(opts.sessionId(), webResolution));
            String renamed = renamedTitle(webResolution);
            if (renamed != null) events.publish(HeadlessRunEvent.sessionTitle(opts.sessionId(), renamed));
            events.publishTerminal(HeadlessRunEvent.completed(opts.sessionId(),
                    webResolution.text(), webResolution.exitCode(), 0));
            if (opts.outputMode() != OutputMode.JSON) realOut.println(webResolution.text());
            if (opts.outputLastMessage() != null) {
                try {
                    Files.writeString(opts.outputLastMessage(), webResolution.text(), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    realErr.println("Warning: could not write --output-last-message: " + e.getMessage());
                }
            }
            return new Result(webResolution.exitCode(), webResolution.text(), opts.sessionId());
        }
        boolean serverMode = opts.serverBaseUrl() != null && !opts.serverBaseUrl().isBlank();
        if (durableResume && (serverMode || WorkflowSessionContext.current() != null)) {
            return finishDurableCommand(opts, durableRefusal("Durable child continuation requires Standard Chat without a workflow team."), events, realOut);
        }

        // ── Resolve the same project-scoped config used by interactive chat ──
        ChatConfig config = opts.chatConfig();
        if (config == null && opts.webInput() != null) config = ChatConfig.loadSession(opts.sessionId());
        if (config == null) config = ChatConfig.loadOrFromEnv(opts.workingDirectory());
        if (config == null && serverMode) {
            config = new ChatConfig("kompile", null, null, opts.serverBaseUrl());
        }
        if (config == null) {
            String msg = "No LLM configuration found. Run `kompile chat --setup` to configure a provider and model.";
            events.publishTerminal(HeadlessRunEvent.failed(opts.sessionId(), msg, 1));
            if (opts.outputMode() != OutputMode.JSON) {
                realErr.println(msg);
            }
            return new Result(1, "", opts.sessionId());
        }
        // A durable explicit web /model selection overrides the configured and persona
        // default model. The persona selector itself is untouched. Applied BEFORE any
        // provider/client construction and reflected in the RUN_STARTED event.
        // A stored provider (web /model <vendor>:<model>) switches the wire provider
        // too: like the interactive picker, cross-provider secrets and base URL are
        // discarded so one vendor's credential can never leak into another.
        String durableRole = null;
        boolean durablePlanMode = false;
        if (opts.webInput() != null && !serverMode) {
            String stateSessionId = opts.webInput().sessionId() != null
                    && !opts.webInput().sessionId().isBlank()
                    ? opts.webInput().sessionId() : opts.sessionId();
            if (opts.modelOverride() == null || opts.modelOverride().isBlank()) {
                ChatSessionStateStore store = opts.sessionStateStoreOrDefault();
                String persistedProvider = store.loadProvider(stateSessionId, opts.workingDirectory());
                String persisted = store.loadModel(stateSessionId, opts.workingDirectory());
                if (persisted != null) {
                    boolean routeChanged = !persisted.equals(config.getModel());
                    if (persistedProvider != null
                            && !persistedProvider.equalsIgnoreCase(config.getProvider())
                            && !persistedProvider.equalsIgnoreCase(config.routeProvider())) {
                        routeChanged = true;
                        config.setProvider(persistedProvider);
                        config.setApiKey(null);
                        config.setBaseUrl(null);
                        config.setLocalServingBinding(null);
                        config.setAuthenticationMethod(
                                ChatConfig.authenticationMethodAfterProviderSwitch(persistedProvider));
                    } else if (routeChanged && config.isKompileLocalServing()) {
                        // Switching local models within kompile-local must drop any inherited
                        // serving URL/binding so the new model binds to its own warm server.
                        config.setBaseUrl(null);
                        config.setLocalServingBinding(null);
                    }
                    config.setModel(persisted);
                    if (routeChanged) config.setThinking(ai.kompile.cli.main.chat.config.SetupWizard.compatibleThinking(
                            config.getProvider(), config.getModel(), config.getThinking(), null));
                }
            }
            ChatSessionStateStore.SessionState sessionState = opts.sessionStateStoreOrDefault()
                    .load(stateSessionId, opts.workingDirectory());
            if (sessionState != null && sessionState.thinking() != null) {
                // Validated against the live model metadata when /thinking saved it; /model clears it.
                config.setThinking(sessionState.thinking().isBlank() ? null : sessionState.thinking());
            }
            // Web /plan on: every turn plans with the planner first, as the terminal's /plan does.
            durablePlanMode = sessionState != null && Boolean.TRUE.equals(sessionState.planMode());
            // A durable explicit web /role selection behaves like --role for this turn.
            if (opts.roleName() == null || opts.roleName().isBlank()) {
                durableRole = opts.sessionStateStoreOrDefault()
                        .loadRole(stateSessionId, opts.workingDirectory());
            }
        }
        if (opts.modelOverride() != null) {
            config.setModel(opts.modelOverride());
        }
        if (durableResume && !WebDurableSubagents.nativeRoute(config)) {
            return finishDurableCommand(opts, durableRefusal("Durable child continuation requires a native Standard Chat route."), events, realOut);
        }
        if (!serverMode && ("passthrough".equalsIgnoreCase(config.getChatMode())
                || !config.isValid())) {
            String msg = "Incomplete Standard Chat configuration for provider '"
                    + config.getProvider() + "'. Run `kompile chat --setup`.";
            events.publishTerminal(HeadlessRunEvent.failed(opts.sessionId(), msg, 2));
            if (opts.outputMode() != OutputMode.JSON) realErr.println(msg);
            return new Result(2, "", opts.sessionId());
        }

        // First-party local model mode in the web/headless harness: reuse a running persistent
        // local server for this model or start a detached auto-managed one (with prefix caching
        // and idle auto-shutdown) so subsequent web/CLI turns do not reload the model from disk.
        final java.util.function.Consumer<ai.kompile.cli.main.chat.KompileLocalServingBootstrap.StartupProgress> localStartupProgress =
                progress -> {
                    if (events.isClosed() || progress == null) return;
                    events.publish(HeadlessRunEvent.status(
                            opts.sessionId(),
                            progress.phase(),
                            progress.message(),
                            progress.modelId(),
                            progress.detail(),
                            progress.elapsedMs(),
                            progress.bytesDownloaded(),
                            progress.totalBytes(),
                            progress.fileIndex(),
                            progress.totalFiles()));
                };
        if (!serverMode && !durableResume && config.isKompileLocalServing()
                && config.getLocalServingBinding() == null
                && (config.getBaseUrl() == null || config.getBaseUrl().isBlank())) {
            int startupTimeoutSeconds = opts.timeoutMs() > 0
                    ? (int) Math.max(60L, Math.min(600L, opts.timeoutMs() / 1000L))
                    : 180;
            Path kompileHome = ai.kompile.cli.common.KompileHome.homeDirectory().toPath();
            if (ai.kompile.cli.main.models.LocalModelManagerService.isPersistentServingEnabled()) {
                try {
                    java.net.URI endpoint = ai.kompile.cli.main.models.LocalModelManagerService
                            .ensureWarmServer(kompileHome, config, startupTimeoutSeconds, localStartupProgress);
                    config.setManagedLocalServingUrl(endpoint.toString());
                } catch (ai.kompile.cli.main.chat.KompileLocalServingBootstrap.BootstrapException e) {
                    String msg = "Could not start Kompile local serving for model '"
                            + config.getModel() + "': " + e.getMessage();
                    events.publishTerminal(HeadlessRunEvent.failed(opts.sessionId(), msg, 2));
                    if (opts.outputMode() != OutputMode.JSON) realErr.println(msg);
                    return new Result(2, "", opts.sessionId());
                }
            } else {
                java.net.URI running = ai.kompile.cli.main.models.LocalModelManagerService
                        .resolveRunningEndpoint(kompileHome, config);
                if (running != null) {
                    config.setManagedLocalServingUrl(running.toString());
                } else {
                    try (ai.kompile.cli.main.chat.LocalServingRuntimePool.Lease runtime =
                                 ai.kompile.cli.main.chat.LocalServingRuntimePool.acquire(
                                         config, startupTimeoutSeconds, localStartupProgress)) {
                        runtime.applyTo(config);
                    } catch (ai.kompile.cli.main.chat.KompileLocalServingBootstrap.BootstrapException e) {
                        String msg = "Could not start Kompile local serving for model '"
                                + config.getModel() + "': " + e.getMessage();
                        events.publishTerminal(HeadlessRunEvent.failed(opts.sessionId(), msg, 2));
                        if (opts.outputMode() != OutputMode.JSON) realErr.println(msg);
                        return new Result(2, "", opts.sessionId());
                    }
                }
            }
        }

        if (productPolicy != null && (config.isKompileServer() || config.isClaudeCliNative() || config.isOpenCodeNative()
                || ai.kompile.cli.main.chat.workflow.WorkflowSessionContext.current() != null))
            throw new IllegalArgumentException("Product worker requires a direct/local configured model without a workflow");
        AgentRegistry agentRegistry = new AgentRegistry();
        for (var custom : (productPolicy == null
                ? new CustomAgentLoader(opts.workingDirectory()).loadAll()
                : java.util.Map.<String, AgentConfig>of()).values()) {
            agentRegistry.register(custom);
        }
        RoleManager roleManager = new RoleManager(opts.workingDirectory());
        String defaultAgent = firstNonBlank(
                serverMode ? null : opts.agentName(), config.getDefaultAgent(), "coder");
        String serverAgent = serverMode
                ? firstNonBlank(opts.agentName(), "claude-cli") : defaultAgent;
        RoleConfig productRole = productPolicy == null ? null
                : new ai.kompile.cli.main.chat.roles.RoleLoader(opts.workingDirectory())
                .parseRoleContent(productPolicy.roleFile(), productPolicy.roleSnapshot(), false);
        if (productRole != null && !productPolicy.role().equals(productRole.getName()))
            throw new IllegalArgumentException("Product role identity mismatch");
        AgentConfig frozenProductAgent = productRole == null ? null : productRole.toAgentConfig().toBuilder()
                .enabledTools(java.util.Set.copyOf(productRole.getEnabledTools()))
                .permissionOverrides(java.util.Map.copyOf(productRole.getPermissionOverrides()))
                .canSpawnSubagents(false).build();
        if (frozenProductAgent != null) agentRegistry.register(frozenProductAgent);
        String localAgent = productPolicy != null ? productPolicy.role() : localTurnAgent(
                agentRegistry, roleManager, opts.roleName(), durableRole, defaultAgent);
        if (durableResume && (localAgent == null || agentRegistry.get(localAgent) == null
                || (durableRole != null && !durableRole.isBlank() && roleManager.getRole(durableRole) == null))) {
            return finishDurableCommand(opts, durableRefusal("The current durable child principal is unavailable."), events, realOut);
        }
        if (localAgent == null) {
            String msg = "Role not found: " + opts.roleName();
            events.publishTerminal(HeadlessRunEvent.failed(opts.sessionId(), msg, 2));
            if (opts.outputMode() != OutputMode.JSON) realErr.println(msg);
            return new Result(2, "", opts.sessionId());
        }
        // A web harness is recreated between messages. Keep automatic runtime
        // selection separate from the user's configured/session primary.
        SessionModelLifecycle modelLifecycle = !durableResume && opts.webInput() != null && !serverMode
                && productPolicy == null && SessionModelLifecycle.switchable(config)
                ? new SessionModelLifecycle(opts, config) : null;
        if (modelLifecycle != null && (opts.modelOverride() == null || opts.modelOverride().isBlank())) {
            modelLifecycle.restore(config, agentRegistry.get(localAgent));
        }
        boolean effectiveRag = serverMode && opts.ragEnabled();
        // Effectively-final capture for the turn lambda below; a role (explicit or
        // durable) names a local run.
        final String effectiveAgent = serverMode ? serverAgent : localAgent;

        Map<String, String> effectiveConfiguration = new LinkedHashMap<>();
        effectiveConfiguration.put("mode", serverMode ? "server" : "standard");
        String effectiveProvider = serverMode ? "kompile" : config.getProvider();
        effectiveConfiguration.put("provider", nullToEmpty(effectiveProvider));
        effectiveConfiguration.put("auth", serverMode ? "none" : effectiveAuth(config));
        effectiveConfiguration.put("thinking", serverMode
                ? "" : nullToEmpty(config.effectiveEffort()));
        effectiveConfiguration.put("agent", effectiveAgent);
        effectiveConfiguration.put("role", durableRole != null && !durableRole.isBlank()
                ? durableRole : nullToEmpty(opts.roleName()));
        effectiveConfiguration.put("rag", Boolean.toString(effectiveRag));
        effectiveConfiguration.put("memory", Boolean.toString(opts.memoryEnabled()));
        String workflowTeam = workflowJson(config, mapper);
        if (workflowTeam != null) effectiveConfiguration.put("workflow", workflowTeam);
        events.publish(HeadlessRunEvent.started(opts.sessionId(),
                serverMode ? null : config.getModel(),
                opts.workingDirectory().toString(), effectiveConfiguration));

        // ── Mode-specific raw-text sink (writes to the REAL stdout) ─────────
        final StreamingTextCapture streamedText = new StreamingTextCapture();
        final TurnThinkingCapture turnThinking = new TurnThinkingCapture();
        final Path liveConversationsDir = KompileHome.homeDirectory().toPath().resolve("conversations");
        final boolean recordLiveEvents = opts.sessionId() != null && !opts.sessionId().isBlank()
                && !ai.kompile.cli.main.chat.agent.SubagentDelegationGuard.isSubagent();
        final Consumer<String> textSink = switch (opts.outputMode()) {
            case TEXT -> chunk -> {
                turnThinking.markBoundary();
                if (recordLiveEvents && chunk != null && !chunk.isEmpty()) {
                    ai.kompile.cli.common.chat.sources.CliLiveEventLog.chunk(
                            liveConversationsDir, opts.sessionId(), chunk);
                }
                if (events.isClosed()) return;
                streamedText.append(chunk);
                events.publish(HeadlessRunEvent.assistantDelta(opts.sessionId(), chunk));
                realOut.print(chunk);
            };
            case JSON -> chunk -> {
                turnThinking.markBoundary();
                if (recordLiveEvents && chunk != null && !chunk.isEmpty()) {
                    ai.kompile.cli.common.chat.sources.CliLiveEventLog.chunk(
                            liveConversationsDir, opts.sessionId(), chunk);
                }
                if (events.isClosed()) return;
                streamedText.append(chunk);
                events.publish(HeadlessRunEvent.assistantDelta(opts.sessionId(), chunk));
            };
            case QUIET -> chunk -> {
                turnThinking.markBoundary();
                if (recordLiveEvents && chunk != null && !chunk.isEmpty()) {
                    ai.kompile.cli.common.chat.sources.CliLiveEventLog.chunk(
                            liveConversationsDir, opts.sessionId(), chunk);
                }
                if (events.isClosed()) return;
                streamedText.append(chunk);
                events.publish(HeadlessRunEvent.assistantDelta(opts.sessionId(), chunk));
            };
        };

        // Thinking deltas are events only (never stdout) so TEXT/QUIET pipe
        // consumers keep receiving answer text exclusively, while retaining
        // reasoning in the turn transcript and live event log.
        final Consumer<String> thinkingSink = chunk -> {
            turnThinking.append(chunk);
            if (recordLiveEvents && chunk != null && !chunk.isEmpty()) {
                ai.kompile.cli.common.chat.sources.CliLiveEventLog.thinking(
                        liveConversationsDir, opts.sessionId(), chunk);
            }
            if (events.isClosed()) return;
            events.publish(HeadlessRunEvent.thinkingDelta(opts.sessionId(), chunk));
        };

        final CapturingLlmClient directClient = serverMode || durableResume
                ? null : new CapturingLlmClient(
                config, mapper, textSink, thinkingSink, opts.workingDirectory());
        if (directClient != null) {
            directClient.setStatusConsumer(update -> {
                if (events.isClosed() || update == null) return;
                events.publish(HeadlessRunEvent.status(
                        opts.sessionId(),
                        update.phase(),
                        update.message(),
                        update.model(),
                        update.detail(),
                        update.elapsedMs()));
            });
        }

        // ── Build the agent harness (auto-approve: non-interactive) ─────────
        PermissionService permissionService = new PermissionService();
        permissionService.setAutoApproveAll(opts.autoApproveTools());
        if (opts.webInput() != null && productPolicy == null) WebPermissionSettings.apply(opts.sessionId(), opts.workingDirectory(), permissionService);
        if (webControls != null || productPolicy != null) {
            // The JSONL reader owns stdin. ASK must fail closed, never consume a control frame.
            permissionService.setPromptListener(ignored -> permissionService.submitPromptResponse("deny"));
        }
        // Coordination first: it creates the project's .kompile directory, where process
        // logs are then rooted, so the first run's logs land where later runs look.
        CoordinationStateManager coordinationManager = new CoordinationStateManager(
                opts.workingDirectory(), opts.sessionId(), mapper);
        BackgroundProcessManager processManager = new BackgroundProcessManager(
                opts.sessionId(), opts.workingDirectory());
        if (webControls != null && BackgroundProcessManager.isSafeSessionId(opts.sessionId())) {
            // The web starts one harness per message: the session's process history lets
            // later runs, and commands sent between runs, reach what this run launches.
            processManager.enableSessionHistory();
        }
        TerminalRenderer renderer = new TerminalRenderer();
        final ChatConfig runtimeConfig = config;
        if (webControls != null) webControls.setSubagentIdleAlertSeconds(runtimeConfig.getSubagentIdleAlertSeconds());
        java.util.function.Supplier<ToolRegistry> registryFactory = () -> ToolRegistryFactory.create(
                mapper, serverMode ? opts.serverBaseUrl() : "", agentRegistry,
                permissionService, renderer, processManager,
                serverMode ? null : runtimeConfig, roleManager, opts.crawlBaseUrl(),
                opts.workingDirectory(), coordinationManager);
        ToolRegistry toolRegistry = productPolicy == null ? registryFactory.get() : ToolRegistry.createProduct(registryFactory);
        if (productPolicy != null) toolRegistry.freezeProductPolicy(productPolicy, productRole.getEnabledTools());
        ProjectChatContext projectContext = productPolicy == null
                ? ProjectChatContext.load(opts.workingDirectory()) : ProjectChatContext.forProduct(opts.workingDirectory());
        AgenticChatLoop loop = new AgenticChatLoop(
                serverMode ? opts.serverBaseUrl() : null,
                mapper, toolRegistry, permissionService, agentRegistry,
                opts.workingDirectory(), directClient, processManager,
                projectContext.skillRegistry());
        if (frozenProductAgent != null) loop.setAgentConfig(frozenProductAgent);
        if (durablePlanMode && !durableResume && productPolicy == null) loop.setPlanningMode(true);
        loop.setWorkflowGlobalEnabled(
                HarnessConfig.load(mapper).isJudgeGlobalEnabled());
        // Host-only continuation has no main model turn or main conversation ledger.
        if (!durableResume) loop.configureConversationSession(opts.sessionId());
        loop.setCoordinationManager(coordinationManager);
        if (!serverMode && !opts.attachments().isEmpty()) {
            loop.setPendingAttachments(opts.attachments());
        }
        ReminderManager reminderManager = new ReminderManager(
                mapper, opts.sessionId(), opts.workingDirectory());
        loop.setReminderManager(reminderManager);
        if (toolRegistry.getSubagentRunner() != null) {
            toolRegistry.getSubagentRunner().setReminderManager(reminderManager);
        }
        if (serverMode) {
            loop.setAssistantDeltaListener(textSink);
            loop.setServerEventListener(new AgenticChatLoop.ServerEventListener() {
                @Override
                public void onBackendStarted(String agent, String processId) {
                    events.publish(HeadlessRunEvent.backendStarted(
                            opts.sessionId(), agent, processId));
                }

                @Override
                public void onSources(com.fasterxml.jackson.databind.JsonNode sources) {
                    events.publish(HeadlessRunEvent.sources(
                            opts.sessionId(), sources.toString()));
                }

                @Override
                public void onStats(com.fasterxml.jackson.databind.JsonNode stats) {
                    events.publish(HeadlessRunEvent.stats(
                            opts.sessionId(), stats.toString()));
                }
            });
        }
        if (opts.runController() != null) {
            loop.setRunController(opts.runController());
        }

        // ── Ordered tool lifecycle events ───────────────────────────────────
        final ToolEventCounter toolCounter = new ToolEventCounter();
        Map<String, Long> toolStarts = new ConcurrentHashMap<>();
        Map<String, StringBuilder> toolOutput = new ConcurrentHashMap<>();
        Map<String, ai.kompile.cli.common.chat.sources.ProductDisplayTurn.ToolPresentation> productPresentations = new LinkedHashMap<>();
        // A web run journals its turns, tools and processes as a terminal chat does, so /timeline
        // reads them between runs. Set once the run scope opens; tools before that are not journaled.
        AtomicReference<ChatRepl.TimelineLifecycle> webTimeline = new AtomicReference<>();
        loop.setToolActivityListener(new AgenticChatLoop.ToolActivityListener() {
            @Override
            public void onToolStart(String callId, String toolName, String rawInput) {
                turnThinking.markBoundary();
                if (recordLiveEvents) {
                    ai.kompile.cli.common.chat.sources.CliLiveEventLog.toolStart(
                            liveConversationsDir, opts.sessionId(), callId, toolName, rawInput);
                }
                ChatRepl.TimelineLifecycle timeline = webTimeline.get();
                if (timeline != null) timeline.toolStarted(callId, toolName);
                String key = callId == null ? "" : callId;
                toolStarts.put(key, System.currentTimeMillis());
                toolOutput.put(key, new StringBuilder());
                events.publish(HeadlessRunEvent.toolStarted(opts.sessionId(), callId, toolName, rawInput,
                        toolDetail(mapper, toolName, rawInput, ToolResult.success(""))));
            }

            @Override
            public void onToolInput(String callId, String toolName, String rawInput) {
                onToolOutput(callId, toolName, rawInput, null);
            }

            @Override
            public void onToolOutput(String callId, String toolName, String rawInput, String delta) {
                StringBuilder output = toolOutput.get(callId == null ? "" : callId);
                if (output == null) return; // Late progress must not reopen a completed card.
                events.publish(HeadlessRunEvent.toolOutput(opts.sessionId(), callId, toolName,
                        runningToolDetail(mapper, toolName, rawInput, output, delta)));
            }

            @Override
            public void onToolComplete(String callId, String toolName, String rawInput, ToolResult result) {
                ChatRepl.TimelineLifecycle timeline = webTimeline.get();
                if (timeline != null) timeline.toolFinished(callId, toolName, result == null ? null : result.isError());
                publishCompleted(callId, toolName, rawInput, result);
            }

            @Override
            public void onToolDenied(String callId, String toolName, String rawInput, String reason) {
                ChatRepl.TimelineLifecycle timeline = webTimeline.get();
                if (timeline != null) timeline.toolDenied(callId, toolName);
                // The card still closes, as the interface default does, but the journal keeps the denial.
                publishCompleted(callId, toolName, rawInput, ToolResult.error(reason));
            }

            private void publishCompleted(String callId, String toolName, String rawInput, ToolResult result) {
                String key = callId == null ? "" : callId;
                Long started = toolStarts.remove(key);
                StringBuilder output = toolOutput.remove(key);
                long duration = started == null ? 0 : Math.max(0, System.currentTimeMillis() - started);
                toolCounter.inc();
                ToolResult displayResult = result;
                if (result != null && (result.getOutput() == null || result.getOutput().isEmpty()) && output != null) {
                    synchronized (output) {
                        displayResult = new ToolResult(result.getTitle(), output.toString(), result.getMetadata(), result.isError());
                    }
                }
                if (recordLiveEvents) {
                    boolean ok = displayResult == null || !displayResult.isError();
                    String outText = displayResult == null ? null : displayResult.getOutput();
                    ai.kompile.cli.common.chat.sources.CliLiveEventLog.toolEnd(
                            liveConversationsDir, opts.sessionId(), callId, toolName, rawInput,
                            ok, ok ? outText : null, ok ? null : outText);
                }
                JsonNode detail = toolDetail(mapper, toolName, rawInput, displayResult);
                if (productSession != null && detail instanceof ObjectNode object) {
                    try {
                        String turnId = productSession.currentTurnId();
                        ToolCallJson.identify(object, opts.sessionId(), turnId, callId);
                        var presentation = ai.kompile.cli.common.chat.sources.ProductDisplayTurn.presentation(
                                opts.sessionId(), turnId, callId, toolName, object.get("presentation"));
                        if (presentation != null) synchronized (productPresentations) {
                            var existing = productPresentations.get(callId);
                            if (existing != null) {
                                // Replay/collision cannot change the descriptor already bound to this call.
                                object.set("presentation", existing.presentation());
                            } else if (productPresentations.size() >= ai.kompile.cli.common.chat.sources.ProductDisplayTurn.MAX_PRESENTATIONS) {
                                object.remove("presentation");
                            } else {
                                var proposed = new ArrayList<>(productPresentations.values());
                                proposed.add(presentation);
                                var metadata = ai.kompile.cli.common.chat.sources.ProductDisplayTurn.metadata(opts.sessionId(), turnId, proposed);
                                if (metadata != null && metadata.path("toolPresentations").size() == proposed.size())
                                    productPresentations.put(callId, presentation);
                                else object.remove("presentation");
                            }
                        } else object.remove("presentation");
                    } catch (RuntimeException unavailable) { object.remove("presentation"); }
                }
                events.publish(HeadlessRunEvent.toolCompleted(opts.sessionId(), callId, toolName,
                        rawInput, result != null && !result.isError(), duration, detail));
                JsonNode reasoningTrail = ReasoningTrailExtractor.extract(toolName, rawInput, displayResult, mapper);
                if (reasoningTrail != null) {
                    events.publish(HeadlessRunEvent.reasoningTrace(opts.sessionId(), callId, toolName, reasoningTrail));
                }
                if (webControls != null && directClient != null && runtimeConfig.isClaudeCliNative()) {
                    webControls.nativeToolCompleted((id, prompt) -> directClient.injectIntoClaudeTurn(
                            id, reminderManager.decorateUserTurn(prompt)));
                }
            }
        });
        ChatSessionMetrics metrics = new EventEmittingMetrics(opts.sessionId(), events);
        metrics.setProvider(effectiveProvider);
        metrics.setModel(config.getModel());
        metrics.setUsageSource(config.isClaudeCliNative() ? "claude-code" : "kompile");
        metrics.setAgentName(effectiveAgent);
        metrics.enableUsageJournal(TokenUsageJournal.pathFor(
                KompileHome.homeDirectory().toPath().resolve("conversations"), opts.sessionId()),
                opts.workingDirectory());
        loop.setSessionMetrics(metrics);
        loop.setMemoryMandateAllowed(opts.memoryEnabled());
        loop.setPromptContextListener(report -> {
            if (!events.isClosed() && report != null) {
                events.publish(HeadlessRunEvent.promptContext(opts.sessionId(), report.toJson(mapper)));
            }
        });
        java.util.concurrent.atomic.AtomicReference<ChatHistory> compactionHistoryRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        final String compactionStatusModel = config.getModel();
        loop.setCompactionStartListener(statusMessage -> {
            if (!events.isClosed() && statusMessage != null && !statusMessage.isBlank()) {
                events.publish(HeadlessRunEvent.status(
                        opts.sessionId(), "compacting", statusMessage,
                        compactionStatusModel, null, 0L));
            }
        });
        loop.setCompactionEventListener(event -> {
            if (event == null) return;
            ChatHistory hist = compactionHistoryRef.get();
            if (hist != null) {
                hist.logCompaction(
                        event.tokensBefore(), event.tokensAfter(), event.contextWindow(),
                        event.model(), event.usedFallback(), event.strategy(), event.summary());
            }
            if (!events.isClosed()) {
                ObjectNode payload = mapper.createObjectNode();
                payload.put("tokensBefore", event.tokensBefore());
                payload.put("tokensAfter", event.tokensAfter());
                payload.put("contextWindow", event.contextWindow());
                if (event.model() != null && !event.model().isBlank()) {
                    payload.put("model", event.model());
                }
                if (event.summary() != null && !event.summary().isBlank()) {
                    payload.put("summary", event.summary());
                }
                payload.put("usedFallback", event.usedFallback());
                if (event.strategy() != null && !event.strategy().isBlank()) {
                    payload.put("strategy", event.strategy());
                }
                events.publish(HeadlessRunEvent.compaction(opts.sessionId(), payload));
            }
        });

        AtomicBoolean cancel = new AtomicBoolean(false);
        loop.setCancelSignal(cancel);
        if (durableResume) {
            return runDurableCommand(opts, webResolution, loop, toolRegistry, permissionService,
                    agentRegistry, agentRegistry.get(localAgent), runtimeConfig, processManager, coordinationManager,
                    cancel, events, realOut);
        }

        // ── A vendor chat opened in Kompile chat starts with its vendor history ─
        boolean carriedOver;
        try {
            carriedOver = productPolicy == null && HeadlessPassthroughRunner.carryOverNativeTranscript(
                    opts.sessionId(), opts.workingDirectory());
        } catch (java.io.IOException e) {
            events.publishTerminal(HeadlessRunEvent.failed(opts.sessionId(), e.getMessage(), 1));
            if (opts.outputMode() != OutputMode.JSON) realErr.println(e.getMessage());
            return new Result(1, "", opts.sessionId());
        }

        // ── Restore prior session (for --continue / --resume) ───────────────
        if ((opts.resume() || carriedOver || compactCommand) && ChatHistory.exists(opts.sessionId())) {
            try {
                List<ChatHistory.Turn> turns = new ChatHistory(opts.sessionId()).readTurns();
                if (turns != null && !turns.isEmpty()) {
                    loop.restoreHistory(turns);
                }
            } catch (Exception e) {
                realErr.println("Warning: could not restore session history: " + e.getMessage());
            }
        }
        if (compactCommand) {
            return runWebCompactCommand(opts, webResolution, loop, directClient,
                    processManager, coordinationManager, events, realOut,
                    serverMode ? opts.serverBaseUrl() : "(local)", effectiveAgent, effectiveRag);
        }

        // ── Persist this run's turns so future --resume picks them up ───────
        boolean priorTranscript = ChatHistory.exists(opts.sessionId());
        ChatHistory history = new ChatHistory(opts.sessionId());
        try {
            history.open(serverMode ? opts.serverBaseUrl() : "(local)", effectiveAgent,
                    effectiveRag, opts.workingDirectory());
            compactionHistoryRef.set(history);
        } catch (Exception ignored) {
            // Transcript persistence is best-effort; never block the run on it.
        }
        if (modelLifecycle != null) {
            modelLifecycle.install(loop, runtimeConfig, cancel, metrics, text -> {
                realErr.println(text);
                history.logSystem(text);
            });
        }
        // Web chat shares the interactive title policy. Restore existing names; only
        // a genuinely empty transcript gets one isolated first-prompt title request.
        String storedTitle = history.readSessionTitle();
        boolean emptyTranscript = false;
        if (opts.webInput() != null && storedTitle == null) {
            try { emptyTranscript = history.readTurns().isEmpty(); }
            catch (java.io.IOException ignored) { /* Unreadable history is not a new session. */ }
        }
        boolean generateTitle = opts.webInput() != null && storedTitle == null && emptyTranscript;
        String fallbackTitle = generateTitle ? KompileTranscriptFormat.normalizeTitle(
                ReminderManager.stripReminderBlock(opts.webInput().rawInput())) : storedTitle;
        if (generateTitle && fallbackTitle != null) history.logSessionTitle(fallbackTitle);
        if (opts.webInput() != null && fallbackTitle != null)
            events.publish(HeadlessRunEvent.sessionTitle(opts.sessionId(), fallbackTitle));
        // Single-tenant kompile-local serving serializes generations on one GPU/CPU runner;
        // a concurrent title request competes with Turn 1, thrashes the prefix cache, and can
        // stall await() at turn end. Keep the immediate prompt-derived fallbackTitle instead.
        ChatTitleGenerator titleGeneration = generateTitle && fallbackTitle != null
                && !serverMode && !config.isKompileLocalServing()
                ? ChatTitleGenerator.start(config, opts.workingDirectory(), opts.webInput().rawInput(), title -> {
                    synchronized (history) {
                        if (history.readTitleOverride() == null
                                && fallbackTitle.equals(history.readSessionTitle())) {
                            history.logSessionTitle(title);
                            events.publish(HeadlessRunEvent.sessionTitle(opts.sessionId(), title));
                        }
                    }
                }) : null;
        String resolvedPrompt = productPolicy != null ? "" : webResolution != null ? webResolution.modelPrompt()
                : projectContext.skillRegistry().resolveInvocation(opts.prompt())
                .map(SkillRegistry.SkillInvocation::prompt)
                .orElse(opts.prompt());
        ChatMemory chatMemory = new ChatMemory(
                null, opts.sessionId(), opts.memoryEnabled(), opts.workingDirectory());
        String memoryContext = productPolicy == null
                ? (config.isKompileLocalServing()
                        ? chatMemory.buildMemoryContext(resolvedPrompt,
                                ai.kompile.cli.main.chat.agent.PromptInjectionBudget.memoryBudgetChars(
                                        config.getModel(), loop.resolvedContextWindowTokens()))
                        : chatMemory.buildMemoryContext(resolvedPrompt))
                : null;
        String effectivePrompt = memoryContext == null || memoryContext.isBlank()
                ? resolvedPrompt
                : "<memory_context>\n" + memoryContext
                + "</memory_context>\n\n" + resolvedPrompt;
        // Decorate once here: the agentic loop's idempotent decoration will not tick or stack
        // a second block. Persist only the user's actual prompt to the transcript so web-chat
        // history and cross-session transcript search do not echo injected wrappers.
        String outboundPrompt = productPolicy == null ? reminderManager.decorateUserTurn(effectivePrompt) : "";
        if (productPolicy == null) {
            String loggedUserPrompt = opts.webInput() != null && !opts.webInput().rawInput().isBlank()
                    ? opts.webInput().rawInput()
                    : resolvedPrompt;
            history.logUserMessage(loggedUserPrompt);
        }

        // ── Run; the public wrapper already routed terminal chrome off stdout ─

        int exitCode = 0;
        String response = "";
        String failureMessage = null;
        com.fasterxml.jackson.databind.node.ObjectNode failureDiagnostics = null;
        long start = System.currentTimeMillis();
        McpBundleToolLoader mcpBundleTools = null;
        SharedProcessMirror sharedMirror = null;
        AutoCloseable processTimeline = null;
        try {
            if (webControls != null) {
                try {
                    ChatRepl.TimelineLifecycle timeline = new ChatRepl.TimelineLifecycle(
                            new ConversationActivityService(new ActivityStorage(), List.of()),
                            opts.sessionId(), opts.workingDirectory(), priorTranscript);
                    webTimeline.set(timeline);
                    processTimeline = processManager.bindTimeline(timeline.identity(), timeline.service());
                } catch (RuntimeException unavailable) {
                    // The journal is evidence for /timeline, never a precondition of the run.
                    realErr.println("Warning: session timeline unavailable: " + unavailable.getMessage());
                }
            }
            // Process-backed MCP bundles are intentionally acquired inside the cleanup
            // scope so even a required-server startup failure closes headless resources.
            mcpBundleTools = productPolicy == null ? McpBundleToolLoader.load(
                    opts.workingDirectory(), toolRegistry, opts.sessionId())
                    : McpBundleToolLoader.loadProduct(productPolicy, toolRegistry, opts.sessionId());
            if (productPolicy != null) restoreProductConversation(loop, opts.sessionId());
            final String turnAgent = localAgent;
            if (directClient != null) {
                // Always bind the session's process manager so native CLIs (agy/claude) get this
                // headless session's real sessionId / KOMPILE_TRANSCRIPT_ID instead of inheriting
                // an unrelated parent process's transcript ID.
                directClient.setClaudeTaskProcesses(processManager);
            }
            if (webControls != null) {
                // As in the CLI, processes owned by other sessions join the live activity panel.
                sharedMirror = new SharedProcessMirror(processManager, coordinationManager, opts.sessionId());
                // Read before the first turn: a process that ends after this read can wake the run.
                sharedMirror.pollOnce();
                sharedMirror.start();
                webControls.setSharedProcesses(sharedMirror);
                if (directClient != null) {
                    directClient.setClaudeInjectionListener(new DirectLlmClient.ClaudeInjectionListener() {
                        public void delivered(String id) { webControls.nativeInputDelivered(id); }
                        public void dropped(String id) { webControls.nativeInputDropped(id); }
                    });
                }
            }
            ProcessManagementTool processTool = webControls == null ? null
                    : new ProcessManagementTool(processManager, coordinationManager);
            ToolContext controlContext = webControls == null ? null
                    : new ToolContext(opts.sessionId(),
                    agentRegistry.get(turnAgent), permissionService, opts.workingDirectory(), toolRegistry);
            AtomicBoolean firstLiveTurn = new AtomicBoolean(true);
            if (webControls != null) {
                events.setOnActivity(webControls::noteActivity);
                WebChatInput initial = opts.webInput();
                webControls.setInitialDisplay(initial.rawInput());
                webControls.setBoundaryInputListener(prompt -> history.logUserMessage(
                        reminderManager.previewUserTurn(prompt)));
                // A live /command resolves as it would between runs, in the same session state.
                webControls.setCommandResolver(raw -> WebCommandResolver.resolve(
                        new WebChatInput(WebChatInput.VERSION, raw, "", initial.sessionId()),
                        opts.workingDirectory(), opts.sessionStateStoreOrDefault(), opts.chatConfig()));
            }
            final McpBundleToolLoader productMcp = mcpBundleTools;
            // A one-shot run is one turn: its prompt names every request it makes.
            if (productSession == null && webControls == null) metrics.beginUsageTurn(effectivePrompt);
            response = productSession != null
                    ? productSession.run(loop, toolRegistry, prompt -> {
                        history.logUserMessage(prompt);
                        metrics.beginUsageTurn(prompt);
                        String turnId = productSession.currentTurnId();
                        synchronized (productPresentations) { productPresentations.clear(); }
                        turnThinking.reset();
                        long turnStart = System.currentTimeMillis();
                        String text = "";
                        try {
                            text = loop.chat(prompt, opts.sessionId(), turnAgent, serverAgent, false);
                            return text;
                        } finally {
                            long elapsed = System.currentTimeMillis() - turnStart;
                            String thinking = turnThinking.consume();
                            List<ai.kompile.cli.common.chat.sources.ProductDisplayTurn.ToolPresentation> presentations;
                            synchronized (productPresentations) {
                                presentations = List.copyOf(productPresentations.values());
                                productPresentations.clear();
                            }
                            // Completed tool actions stay completed even if display storage is unavailable.
                            try { history.logProductAgentResponse(effectiveAgent, text, thinking, elapsed, turnId, presentations); }
                            catch (RuntimeException unavailable) {
                                realErr.println("Warning: Product display history unavailable; do not resubmit completed actions.");
                            }
                            metrics.recordAssistantTurn(text, elapsed);
                        }
                    }, capability -> productMcp.callReadCapability(capability,
                            new ToolContext(opts.sessionId(), frozenProductAgent, permissionService,
                                    opts.workingDirectory(), toolRegistry)), events::publish)
                    : webControls != null
                    ? webControls.run(loop, processManager, opts.sessionId(), outboundPrompt, opts.timeoutMs(), cancel,
                    prompt -> {
                        String outbound = reminderManager.decorateUserTurn(prompt);
                        if (!firstLiveTurn.getAndSet(false)) history.logUserMessage(outbound);
                        metrics.beginUsageTurn(prompt);
                        turnThinking.reset();
                        long turnStart = System.currentTimeMillis();
                        ChatRepl.TimelineLifecycle timeline = webTimeline.get();
                        String timelineTurn = timeline == null ? null : timeline.turnStarted("web-run-owner");
                        String text;
                        try {
                            text = executeChatWithAutoContinue(
                                    loop, new ai.kompile.cli.main.chat.ContinueManager(mapper, opts.workingDirectory()),
                                    outbound, opts.sessionId(), turnAgent, serverAgent, effectiveRag,
                                    cancel, events);
                        } finally {
                            if (timelineTurn != null) timeline.turnFinished(timelineTurn);
                        }
                        long turnDuration = System.currentTimeMillis() - turnStart;
                        history.logAgentResponse(effectiveAgent, text, turnThinking.consume(), turnDuration);
                        metrics.recordAssistantTurn(text, turnDuration);
                        return text;
                    },
                    WebHarnessControls.processControl(processTool, controlContext),
                    events::publish, toolRegistry.getSubagentRunner())
                    : opts.timeoutMs() > 0
                    ? runWithTimeout(loop, opts, outboundPrompt,
                    localAgent, serverAgent, effectiveRag, cancel)
                    : loop.chat(outboundPrompt, opts.sessionId(), localAgent,
                    serverAgent, effectiveRag);
            if (response == null) { // null sentinel from runWithTimeout == timed out
                response = streamedText.captured();
                exitCode = 124;
            }
        } catch (Exception e) {
            response = streamedText.captured();
            exitCode = 1;
            failureMessage = AgenticChatLoop.describeThrowable(e);
            failureDiagnostics = ChatFailureDiagnostics.build(
                    mapper, e, failureMessage, opts.sessionId(), opts.workingDirectory(), config);
            if (opts.outputMode() != OutputMode.JSON) {
                realErr.println("Error: " + failureMessage);
            }
        } finally {
            // Text has already streamed. Keep metadata delivery alive only for the
            // remainder of the bounded title job, never on a failed/cancelled run.
            if (titleGeneration != null) {
                if (exitCode == 0 && !cancel.get()) titleGeneration.await();
                else titleGeneration.close();
            }
            // Stop mirroring before the manager it feeds closes.
            if (sharedMirror != null) {
                sharedMirror.close();
            }
            if (processTimeline != null) {
                try { processTimeline.close(); }
                catch (Exception ignored) { /* Detaching observation never stops work or fails the run. */ }
            }
            ChatRepl.TimelineLifecycle timeline = webTimeline.getAndSet(null);
            if (timeline != null) timeline.close();
            boolean managedWorkStopped = productSession == null
                    || drainProductManagedWork(toolRegistry, Duration.ofSeconds(5));
            if (mcpBundleTools != null) {
                mcpBundleTools.close();
            }
            if (productSession != null) {
                boolean mcpStopped = mcpBundleTools != null && mcpBundleTools.productCleanupConfirmed();
                boolean confirmed = mcpStopped && managedWorkStopped;
                events.publish(new HeadlessRunEvent(0, HeadlessRunEvent.Type.SESSION_CLEANUP,
                        opts.sessionId(), "", "", "", "", confirmed, 0, 0, "", Map.of(),
                        mapper.createObjectNode().put("confirmed", confirmed)
                                .put("mcpCleanupConfirmed", mcpStopped)
                                .put("managedWorkCleanupConfirmed", managedWorkStopped)));
            }
            if (directClient != null) {
                directClient.close();
            }
        }
        if (response == null) {
            response = "";
        }
        long durationMs = System.currentTimeMillis() - start;

        try {
            if (webControls == null && productSession == null) {
                history.logAgentResponse(effectiveAgent, response, turnThinking.consume(), durationMs);
            }
        } catch (Exception ignored) {
            // best-effort
        }
        if (webControls == null && productSession == null) metrics.recordAssistantTurn(response, durationMs);
        metrics.saveToFile(
                KompileHome.homeDirectory().toPath().resolve("conversations")
                        .resolve(opts.sessionId() + ".metrics.json"), mapper);
        history.close();
        processManager.close();
        coordinationManager.shutdown();

        HeadlessRunEvent terminalEvent = exitCode == 1
                ? HeadlessRunEvent.failed(opts.sessionId(), failureMessage, exitCode, failureDiagnostics)
                : HeadlessRunEvent.completed(
                opts.sessionId(), response, exitCode, toolCounter.count(), loop.lastTurnHasMoreOutput());
        events.publishTerminal(terminalEvent);

        // ── Final output per mode ───────────────────────────────────────────
        switch (opts.outputMode()) {
            case TEXT -> {
                if (exitCode != 1) realOut.println(); // newline after the streamed text
            }
            case QUIET -> realOut.println(response.stripTrailing());
            case JSON -> { /* terminal JSON event was published above */ }
        }

        if (opts.outputLastMessage() != null) {
            try {
                Files.writeString(opts.outputLastMessage(), response, StandardCharsets.UTF_8);
            } catch (Exception e) {
                realErr.println("Warning: could not write --output-last-message: " + e.getMessage());
            }
        }

        if (exitCode == 124 && opts.outputMode() != OutputMode.JSON) {
            realErr.println("[timed out after " + (opts.timeoutMs() / 1000) + "s]");
        }
        return new Result(exitCode, response, opts.sessionId());
    }

    private static boolean isWebCompactCommand(WebCommandResolver.Resolution resolution) {
        return resolution != null
                && resolution.data() != null
                && "compact".equals(resolution.data().path("action").asText(""));
    }

    private Result runWebCompactCommand(
            Options opts,
            WebCommandResolver.Resolution intent,
            AgenticChatLoop loop,
            DirectLlmClient directClient,
            BackgroundProcessManager processManager,
            CoordinationStateManager coordinationManager,
            EventPublisher events,
            PrintStream realOut,
            String serverLabel,
            String effectiveAgent,
            boolean effectiveRag) {
        String focus = intent.data() == null ? null : intent.data().path("focus").asText(null);
        if (focus != null && focus.isBlank()) focus = null;
        try {
            AgenticChatLoop.ForceCompactResult compactResult = loop.forceCompact(focus);
            int contextWindow = loop.resolvedContextWindowTokens();
            String model = directClient != null ? directClient.getConfiguredModel() : "";
            ObjectNode data = JsonUtils.standardMapper().createObjectNode();
            data.put("action", "compact");
            data.put("compacted", compactResult.isSuccess());
            data.put("status", compactResult.getStatus().name());
            data.put("tokensBefore", compactResult.getTokensBefore());
            data.put("tokensAfter", compactResult.getTokensAfter());
            data.put("preservedTurns", compactResult.getPreservedTurns());
            data.put("contextWindow", contextWindow);
            data.put("model", model == null ? "" : model);
            data.put("usedFallback", compactResult.isUsedFallback());
            if (compactResult.getSummary() != null) {
                data.put("summary", compactResult.getSummary());
            }
            String text;
            WebCommandResolver.Status status;
            if (compactResult.isSuccess()) {
                try {
                    ChatHistory compactHistory = new ChatHistory(opts.sessionId());
                    compactHistory.open(serverLabel, effectiveAgent, effectiveRag, opts.workingDirectory());
                    compactHistory.logCompaction(
                            compactResult.getTokensBefore(), compactResult.getTokensAfter(),
                            contextWindow, model, compactResult.isUsedFallback(),
                            compactResult.isUsedFallback() ? "deterministic-digest" : "llm-summary",
                            compactResult.getSummary());
                    compactHistory.close();
                } catch (Exception ignored) {
                    // Best-effort transcript marker persistence.
                }
                text = "Context compacted: ~" + compactResult.getTokensBefore()
                        + " -> ~" + compactResult.getTokensAfter() + " tokens"
                        + (model != null && !model.isBlank() ? " (" + model + ")" : "")
                        + (compactResult.isUsedFallback() ? " [deterministic digest]" : "");
                status = WebCommandResolver.Status.COMPLETED;
            } else {
                text = compactResult.getMessage() != null && !compactResult.getMessage().isBlank()
                        ? compactResult.getMessage()
                        : "Nothing to compact.";
                data.put("reason", text);
                status = compactResult.getStatus() == AgenticChatLoop.ForceCompactResult.Status.NOOP
                        ? WebCommandResolver.Status.COMPLETED
                        : WebCommandResolver.Status.INVALID;
            }
            WebCommandResolver.Resolution outcome = new WebCommandResolver.Resolution(
                    status, intent.command(), text, null, data);
            events.publish(HeadlessRunEvent.commandOutcome(opts.sessionId(), outcome));
            events.publishTerminal(HeadlessRunEvent.completed(
                    opts.sessionId(), outcome.text(), outcome.exitCode(), 0));
            if (opts.outputMode() != OutputMode.JSON) realOut.println(outcome.text());
            return new Result(outcome.exitCode(), outcome.text(), opts.sessionId());
        } finally {
            if (directClient != null) directClient.close();
            processManager.close();
            coordinationManager.shutdown();
        }
    }

    private String executeChatWithAutoContinue(
            AgenticChatLoop loop,
            ai.kompile.cli.main.chat.ContinueManager continueManager,
            String outboundPrompt,
            String sessionId,
            String turnAgent,
            String serverAgent,
            boolean effectiveRag,
            AtomicBoolean cancel,
            EventPublisher events) {
        String merged = loop.chat(outboundPrompt, sessionId, turnAgent, serverAgent, effectiveRag);
        if (merged == null) merged = "";
        if (continueManager == null || !continueManager.isEnabled() || cancel.get()) {
            return merged;
        }
        String latest = merged;
        while (!cancel.get()) {
            ai.kompile.cli.main.chat.ContinueManager.Decision decision =
                    continueManager.decide(latest, true, loop.isPlanningMode());
            if (!decision.fire() || decision.reply() == null || decision.reply().isBlank()) {
                break;
            }
            events.publish(HeadlessRunEvent.status(
                    sessionId, "continue",
                    "Auto-continuing (" + decision.describe() + ")",
                    null, null, 0L));
            continueManager.noteAutoReplySent();
            String nextText = loop.chat(decision.reply(), sessionId, turnAgent, serverAgent, effectiveRag);
            if (nextText == null || nextText.isBlank()) {
                break;
            }
            merged = DirectLlmClient.mergeMultiTurnOutputs(merged, nextText);
            latest = nextText;
        }
        return merged;
    }

    private Result runDurableCommand(Options opts, WebCommandResolver.Resolution intent, AgenticChatLoop loop,
                                     ToolRegistry tools, PermissionService permissions, AgentRegistry agents, AgentConfig principal,
                                     ChatConfig config, BackgroundProcessManager processes,
                                     CoordinationStateManager coordinator, AtomicBoolean cancel,
                                     EventPublisher events, PrintStream realOut) {
        ToolContext context = new ToolContext(opts.sessionId(), principal, permissions, opts.workingDirectory(), tools);
        context.bindCoordinator(coordinator);
        context.linkAbortSignal(cancel);
        context.linkAbortCheck(() -> opts.runController() != null
                && opts.runController().snapshot().state() == ai.kompile.cli.main.chat.agent.AgentRunController.State.STOPPED);
        // Explicit host commands cannot turn --skip-permissions into a role-ceiling bypass.
        permissions.setAutoApproveAll(false);
        // ASK must never consume web JSONL (or a terminal prompt) in an explicit host command.
        permissions.setPromptListener(ignored -> permissions.submitPromptResponse("deny"));
        var result = new java.util.concurrent.atomic.AtomicReference<WebCommandResolver.Resolution>();
        AtomicBoolean invoked = new AtomicBoolean();
        java.util.concurrent.Callable<String> execute = () -> {
            // The live control driver may deliver process wakeups or queued text. They
            // must never become another resume invocation, nor a primary model request.
            if (!invoked.compareAndSet(false, true)) return "";
            WebCommandResolver.Resolution outcome;
            if (opts.runController() != null && !opts.runController().beforeTool("subagent_resume",
                    ((com.fasterxml.jackson.databind.node.ObjectNode) intent.data().path("request").deepCopy())
                            .put("action", "resume")).allowed()) {
                outcome = durableRefusal("Durable child continuation was refused by run controls.");
            } else {
                outcome = new WebDurableSubagents().execute(intent, context, config, agents);
            }
            result.set(outcome);
            return outcome.text();
        };
        ExecutorService executor = null;
        Future<String> future = null;
        WebCommandResolver.Resolution finalOutcome;
        boolean interrupted = false;
        try {
            String response;
            if (webControls != null) {
                response = webControls.run(loop, processes, opts.sessionId(), "Resume durable child", opts.timeoutMs(),
                        cancel, ignored -> execute.call(),
                        WebHarnessControls.processControl(new ai.kompile.cli.main.chat.tools.ProcessManagementTool(processes, coordinator), context),
                        events::publish, tools.getSubagentRunner());
            } else {
                executor = Executors.newSingleThreadExecutor(r -> {
                    Thread thread = new Thread(r, "kompile-durable-resume");
                    thread.setDaemon(true);
                    return thread;
                });
                future = executor.submit(execute);
                long deadline = opts.timeoutMs() > 0 ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(opts.timeoutMs()) : Long.MAX_VALUE;
                while (true) {
                    if (context.isAborted() || Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    if (System.nanoTime() >= deadline) throw new TimeoutException();
                    try { response = future.get(50, TimeUnit.MILLISECONDS); break; }
                    catch (TimeoutException waiting) { /* Recheck cancellation and deadline. */ }
                }
            }
            if (response == null) throw new TimeoutException();
            var outcome = result.get();
            finalOutcome = outcome == null ? durableRefusal("Durable child continuation did not execute.") : outcome;
        } catch (Exception failed) {
            cancel.set(true);
            interrupted = failed instanceof InterruptedException;
            finalOutcome = durableRefusal(failed instanceof TimeoutException
                    ? "Durable child continuation timed out." : "Durable child continuation was cancelled or failed.");
        } finally {
            cancel.set(true);
            context.abort();
            String childId = intent.data().path("request").path("session_id").asText();
            if (tools.getSubagentRunner() != null && childId.matches("subagent-[A-Za-z0-9_-]+")) {
                try { tools.getSubagentRunner().cancel(childId); }
                catch (RuntimeException ignored) { /* The shared abort signal still applies. */ }
            }
            if (future != null && !future.isDone()) future.cancel(true);
            if (executor != null) {
                executor.shutdownNow();
                try { executor.awaitTermination(2, TimeUnit.SECONDS); }
                catch (InterruptedException shutdownInterrupted) { Thread.currentThread().interrupt(); }
            }
            processes.close();
            coordinator.shutdown();
            if (interrupted) Thread.currentThread().interrupt();
        }
        // Publish only after execution and the usual host resource cleanup.
        return finishDurableCommand(opts, finalOutcome, events, realOut);
    }

    private static WebCommandResolver.Resolution durableRefusal(String text) {
        return new WebCommandResolver.Resolution(WebCommandResolver.Status.INVALID, "/subagents", text, null);
    }

    /** The title a completed {@code /title <text>} saved, published as the chat's title event; else null. */
    static String renamedTitle(WebCommandResolver.Resolution resolution) {
        if (resolution == null || resolution.status() != WebCommandResolver.Status.COMPLETED
                || !"/title".equals(resolution.command()) || resolution.data() == null
                || !resolution.data().path("renamed").asBoolean(false)) return null;
        String title = resolution.data().path("title").asText("");
        return title.isBlank() ? null : title;
    }

    private static Result finishDurableCommand(Options opts, WebCommandResolver.Resolution outcome,
                                               EventPublisher events, PrintStream realOut) {
        events.publish(HeadlessRunEvent.commandOutcome(opts.sessionId(), outcome));
        events.publishTerminal(HeadlessRunEvent.completed(opts.sessionId(), outcome.text(), outcome.exitCode(), 0));
        if (opts.outputMode() != OutputMode.JSON) realOut.println(outcome.text());
        if (opts.outputLastMessage() != null) {
            try { Files.writeString(opts.outputLastMessage(), outcome.text(), StandardCharsets.UTF_8); }
            catch (IOException ignored) { /* As for normal command outcomes, never reflect configuration. */ }
        }
        return new Result(outcome.exitCode(), outcome.text(), opts.sessionId());
    }

    static boolean drainProductManagedWork(ToolRegistry tools, Duration timeout) {
        var content = tools.productContentSession();
        if (content == null) return true;
        boolean confirmed = content.tracker().cancelAndAwait(timeout);
        if (!confirmed) tools.markProductUnknownOutcome();
        return confirmed;
    }

    /**
     * Run the loop on a worker thread bounded by {@code opts.timeoutMs()}.
     * On timeout, signals cancellation and returns {@code null} (the caller
     * substitutes whatever text was streamed so far).
     */
    private String runWithTimeout(AgenticChatLoop loop, Options opts, String prompt,
                                  String localAgent, String serverAgent, boolean effectiveRag,
                                  AtomicBoolean cancel) throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "kompile-exec");
            t.setDaemon(true);
            return t;
        });
        Future<String> future = exec.submit(() ->
                loop.chat(prompt, opts.sessionId(), localAgent,
                        serverAgent, effectiveRag));
        try {
            return future.get(opts.timeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            cancel.set(true);
            loop.cancelActiveTurn();
            future.cancel(true);
            return null;
        } catch (ExecutionException e) {
            cancel.set(true);
            future.cancel(true);
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) throw exception;
            throw new RuntimeException(cause);
        } catch (InterruptedException e) {
            cancel.set(true);
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            exec.shutdownNow();
            try {
                exec.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * The agent a local turn runs as: the explicit role, else the session's durable
     * role, else {@code agent}; a role it returns is registered in {@code agents}. Null
     * when the explicit role does not exist; a durable role that no longer exists is
     * ignored. Web commands sent between runs resolve their agent here too, so they
     * are permitted exactly as the live run would permit them.
     */
    static String localTurnAgent(AgentRegistry agents, RoleManager roles, String roleName,
                                 String durableRole, String agent) {
        if (roleName != null && !roleName.isBlank()) {
            RoleConfig role = roles.getRole(roleName);
            if (role == null) {
                return null;
            }
            agents.register(role.toAgentConfig());
            return role.getName();
        }
        if (durableRole != null && !durableRole.isBlank()) {
            RoleConfig role = roles.getRole(durableRole);
            if (role != null) {
                // The loop runs this agent: without registering the role it only renamed
                // the run while its prompt, tools and permissions never applied.
                agents.register(role.toAgentConfig());
                return role.getName();
            }
        }
        return agent;
    }

    static String firstNonBlank(String... values) {
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.isBlank()) return value;
            }
        }
        return "";
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /** Bounded cumulative provider-tool preview; arguments may arrive after the start event. */
    static JsonNode runningToolDetail(ObjectMapper mapper, String toolName, String rawInput,
                                      StringBuilder output, String delta) {
        synchronized (output) {
            if (delta != null && !delta.isEmpty()) {
                int remaining = 65_536 - output.length();
                output.append(delta, 0, Math.min(Math.max(0, remaining), delta.length()));
            }
            return toolDetail(mapper, toolName, rawInput, ToolResult.success(output.toString()));
        }
    }

    /**
     * The terminal's completion row and body for stream-json clients. Presentation only: a
     * rendering failure publishes the completion without it rather than not at all.
     */
    private static JsonNode toolDetail(ObjectMapper mapper, String toolName, String rawInput,
                                       ToolResult result) {
        if (result == null) return null;
        try {
            return ToolCallJson.detail(mapper, toolName, rawInput, result);
        } catch (RuntimeException renderFailure) {
            return null;
        }
    }

    /** Web-only runtime route continuity; never writes chat config or credential material. */
    static final class SessionModelLifecycle {
        private final Options options;
        private final ModelRoute primary;
        private final ChatSessionStateStore.SessionState selection;
        private boolean automaticSelection;
        private boolean clearPrimaryCredential;

        SessionModelLifecycle(Options options, ChatConfig config) {
            this.options = options;
            this.primary = ModelRoute.of(config);
            this.selection = options.sessionStateStoreOrDefault().load(
                    options.sessionId(), options.workingDirectory());
        }

        static boolean switchable(ChatConfig config) {
            return config != null && config.getProvider() != null
                    && "standard".equalsIgnoreCase(config.getChatMode())
                    && !config.isKompileServer() && !config.isKompileLocalServing()
                    && !config.isOpenCodeNative(); // opaque vendor requests cannot be replayed
        }

        SessionModelLadder current() {
            try { return SessionModelLadder.load(options.sessionId(), options.workingDirectory()); }
            catch (RuntimeException invalid) { return null; }
        }

        void install(AgenticChatLoop loop, ChatConfig config, AtomicBoolean cancel,
                     ChatSessionMetrics metrics, Consumer<String> notice) {
            java.util.function.BooleanSupplier stopped = () -> cancel.get()
                    || Thread.currentThread().isInterrupted()
                    || (options.runController() != null
                        && options.runController().state() == AgentRunController.State.STOPPED);
            loop.setProviderFailoverFactory(() -> {
                // chatInternal has installed this turn's agent and cleared its override.
                if (automaticSelection && !stopped.getAsBoolean() && loop.isFailoverModelAllowed(config.getModel())) {
                    loop.changeDirectSettings(() -> {}, true);
                }
                SessionModelLadder ladder = current();
                ModelFailoverController controller = new ModelFailoverController(ladder,
                        loop::failoverSourceConfig, candidate -> {
                            if (stopped.getAsBoolean()
                                    || !switchable(config) || !switchable(candidate)
                                    || !loop.isFailoverModelAllowed(candidate.getModel())) return false;
                            loop.changeDirectSettings(() -> config.applyLlmSettingsFrom(candidate), true);
                            metrics.setProvider(config.getProvider());
                            metrics.setModel(config.getModel());
                            metrics.setUsageSource(config.isClaudeCliNative() ? "claude-code" : "kompile");
                            automaticSelection = true;
                            return true;
                        }, notice);
                return failure -> {
                    if (stopped.getAsBoolean()
                            || !switchable(config) || !controller.tryFailover(failure)) return false;
                    SessionModelLadder.ModelRung rung = ladder.activeRung().orElseThrow();
                    clearPrimaryCredential |= rung.authenticationMethod() != null || rung.credentialName() != null
                            || !Objects.equals(primary.provider(), config.getProvider());
                    remember(config, rung, notice);
                    return true;
                };
            });
        }

        void restore(ChatConfig config, AgentConfig agent) {
            try {
                SessionModelLadder ladder = current();
                if (ladder == null || !ladder.enabled() || ladder.activeRung().isEmpty()) return;
                RuntimeRoute saved = JsonUtils.standardMapper().readValue(routePath().toFile(), RuntimeRoute.class);
                ModelRoute route = saved.active();
                if (!Objects.equals(saved.workspace(), workspace()) || !Objects.equals(saved.primary(), primary)
                        || !Objects.equals(saved.selection(), selection) || route == null
                        || !Objects.equals(saved.rung(), ladder.activeRung().orElseThrow())
                        || (agent != null && !agent.isModelAllowed(route.model()))) return;
                ChatConfig candidate = new ChatConfig();
                candidate.applyLlmSettingsFrom(config);
                boolean sameProvider = Objects.equals(config.getProvider(), route.provider());
                candidate.setProvider(route.provider());
                candidate.setModel(route.model());
                candidate.setAuthenticationMethod(route.authenticationMethod());
                if (!sameProvider) {
                    candidate.setApiKey(null);
                    candidate.setBaseUrl(null);
                }
                if (saved.clearPrimaryCredential() || !sameProvider
                        || !Objects.equals(primary.credentialName(), route.credentialName())
                        || !Objects.equals(primary.authenticationMethod(), route.authenticationMethod())
                        || route.credentialName() != null) {
                    candidate.setAuthenticationScope("session");
                    candidate.setCredentialName(route.credentialName());
                }
                candidate.setFastMode(sameProvider && config.isFastMode() && candidate.supportsFastMode());
                candidate.setUltracode(false);
                candidate.setThinking(route.thinking());
                if (!switchable(candidate) || !candidate.isValid()) return;
                if (candidate.isClaudeCliNative()) candidate.resolveClaudeCodeToken();
                else candidate.resolveRequestAuth();
                config.applyLlmSettingsFrom(candidate);
                automaticSelection = true;
                clearPrimaryCredential = saved.clearPrimaryCredential();
            } catch (IOException | RuntimeException unavailable) {
                // Missing, stale or unusable runtime state leaves the primary intact.
                // Never render credential-resolution errors or stored/provider bodies.
            }
        }

        private String workspace() { return options.workingDirectory().toAbsolutePath().normalize().toString(); }

        Path routePath() {
            return SessionModelLadder.sessionPath(options.sessionId()).resolveSibling(
                    options.sessionId() + ".web-model-route.json");
        }

        private void remember(ChatConfig config, SessionModelLadder.ModelRung rung, Consumer<String> notice) {
            try {
                Path target = routePath();
                Files.createDirectories(target.getParent());
                Path temporary = Files.createTempFile(target.getParent(), ".web-model-route-", ".tmp");
                try {
                    JsonUtils.standardMapper().writeValue(temporary.toFile(),
                            new RuntimeRoute(workspace(), primary, selection, ModelRoute.of(config), rung,
                                    clearPrimaryCredential));
                    try {
                        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally { Files.deleteIfExists(temporary); }
            } catch (IOException | RuntimeException unavailable) {
                notice.accept("[failover] Could not persist web runtime route");
            }
        }

        record ModelRoute(String provider, String model, String credentialName,
                          String authenticationMethod, String thinking, String endpointFingerprint) {
            static ModelRoute of(ChatConfig config) {
                return new ModelRoute(config.getProvider(), config.getModel(), config.getCredentialName(),
                        config.getAuthenticationMethod(), config.getThinking(), endpointFingerprint(config));
            }
            private static String endpointFingerprint(ChatConfig config) {
                try {
                    return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                            .digest(Objects.toString(config.getBaseUrl(), "").getBytes(StandardCharsets.UTF_8)));
                } catch (java.security.NoSuchAlgorithmException impossible) {
                    throw new IllegalStateException("SHA-256 unavailable");
                }
            }
        }
        record RuntimeRoute(String workspace, ModelRoute primary,
                            ChatSessionStateStore.SessionState selection, ModelRoute active,
                            SessionModelLadder.ModelRung rung, boolean clearPrimaryCredential) {}
    }

    /** Resume canonical conversation data only; role, model and tool policy remain frozen. */
    static void restoreProductConversation(AgenticChatLoop loop, String sessionId) throws IOException {
        if (!ChatHistory.exists(sessionId)) return;
        List<ChatHistory.Turn> turns = new ChatHistory(sessionId).readTurns();
        if (turns != null && !turns.isEmpty()) loop.restoreHistory(turns);
    }

    /** The run's auth as reported in its events; package-private for tests. */
    static String effectiveAuth(ChatConfig config) {
        if (config == null) return "none";
        if (config.isOpenCodeNative()) return "native";
        if (config.isClaudeCliNative()) return "claude-code";
        var auth = config.resolveRequestAuth();
        if (auth == null || auth.token() == null || auth.token().isBlank()) return "none";
        return auth.oauth() ? "oauth" : "api-key";
    }

    /**
     * The session's workflow team for its session event, or null without one: the lead
     * first, each participant's role, the model {@code config} runs it on, capabilities
     * and delegation edges, the routing, and the gates with those already approved.
     * Models appear by label, so credentials and endpoints stay out. Package-private for tests.
     */
    static String workflowJson(ChatConfig config, ObjectMapper mapper) {
        WorkflowSessionContext session = WorkflowSessionContext.current();
        if (session == null) return null;
        WorkflowTeam team = session.snapshot().team();
        ObjectNode root = mapper.createObjectNode();
        root.put("name", team.name());
        root.put("version", team.version());
        root.put("lead", team.lead());
        List<WorkflowTeam.Participant> ordered = new ArrayList<>();
        ordered.add(team.participant(team.lead()));
        team.participants().values().stream()
                .filter(participant -> !participant.id().equals(team.lead()))
                .forEach(ordered::add);
        ArrayNode participants = root.putArray("participants");
        for (WorkflowTeam.Participant participant : ordered) {
            ObjectNode entry = participants.addObject();
            entry.put("id", participant.id());
            entry.put("role", participant.role());
            entry.put("model", WorkflowModelDefaults.describe(team, participant, config));
            ArrayNode capabilities = entry.putArray("capabilities");
            participant.capabilities().forEach(capabilities::add);
            if (participant.canDelegate()) {
                ArrayNode delegatesTo = entry.putArray("delegatesTo");
                participant.delegatesTo().forEach(delegatesTo::add);
            }
        }
        ObjectNode routing = root.putObject("routing");
        team.routing().forEach(routing::put);
        WorkflowTeam.Gates gates = team.gates();
        ObjectNode gateNode = root.putObject("gates");
        if (gates.hasImplementationGate()) gateNode.put("implementationRequires", gates.implementationRequires());
        if (gates.hasCompletionGate()) gateNode.put("completionRequires", gates.completionRequires());
        ArrayNode approved = gateNode.putArray("approved");
        new TreeSet<>(session.enforcement().satisfiedGates()).forEach(approved::add);
        root.put("maxConcurrentWorkers", team.maxConcurrentWorkers());
        try {
            return mapper.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    // ========================================================================
    // Collaborators
    // ========================================================================

    /** Assigns a monotonic sequence and serializes delivery to each consumer. */
    static final class EventPublisher {
        private final HeadlessRunEventSink sink;
        private final AtomicLong sequence = new AtomicLong();
        private volatile Runnable onActivity;
        private boolean closed;

        EventPublisher(HeadlessRunEventSink sink) {
            this.sink = sink;
        }

        void setOnActivity(Runnable onActivity) {
            this.onActivity = onActivity;
        }

        synchronized void publish(HeadlessRunEvent event) {
            if (closed || event == null) return;
            Runnable hook = onActivity;
            if (hook != null) hook.run();
            try {
                if (sink != null) sink.accept(event.withSequence(sequence.incrementAndGet()));
            } catch (RuntimeException ignored) {
                // Event sinks are observational; a broken sink must not fail the run.
            }
        }

        synchronized void publishTerminal(HeadlessRunEvent event) {
            if (closed) return;
            try {
                if (sink != null && event != null) {
                    sink.accept(event.withSequence(sequence.incrementAndGet()));
                }
            } catch (RuntimeException ignored) {
                // Terminal delivery remains best-effort for observational sinks.
            } finally {
                closed = true;
            }
        }

        synchronized boolean isClosed() {
            return closed;
        }
    }

    /**
     * A {@link DirectLlmClient} that captures raw streamed text and forwards it to a
     * sink, deliberately bypassing the loop's markdown renderer (which writes ANSI to
     * {@code System.out}). This keeps stdout free of styling for pipe consumers.
     */
    static final class CapturingLlmClient extends DirectLlmClient {
        private final Consumer<String> sink;
        private final Consumer<String> thinkingSink;
        private final StringBuilder captured = new StringBuilder();

        CapturingLlmClient(ChatConfig config, ObjectMapper mapper, Consumer<String> sink,
                           Path workingDirectory) {
            this(config, mapper, sink, null, workingDirectory);
        }

        CapturingLlmClient(ChatConfig config, ObjectMapper mapper, Consumer<String> sink,
                           Consumer<String> thinkingSink, Path workingDirectory) {
            super(config, mapper, workingDirectory);
            this.sink = sink;
            this.thinkingSink = thinkingSink;
        }

        @Override
        protected void printStreamingChunk(String chunk) {
            if (chunk == null) {
                return;
            }
            captured.append(chunk);
            if (sink != null) {
                sink.accept(chunk);
            }
        }

        /** Reasoning is display-only chrome — never part of the captured answer,
         *  but streaming consumers (stream-json) receive it as thinking deltas. */
        @Override
        protected void printThinkingChunk(String chunk) {
            if (chunk == null || chunk.isEmpty() || thinkingSink == null) {
                return;
            }
            thinkingSink.accept(chunk);
        }

        String captured() {
            return captured.toString();
        }
    }

    /** Thread-safe capture shared by direct-model and server-SSE transports. */
    static final class StreamingTextCapture {
        private final StringBuilder text = new StringBuilder();

        synchronized void append(String chunk) {
            if (chunk != null) text.append(chunk);
        }

        synchronized String captured() {
            return text.toString();
        }
    }

    /** Thread-safe per-turn reasoning capture for persisting thinking in the transcript. */
    static final class TurnThinkingCapture {
        private final StringBuilder text = new StringBuilder();
        private boolean boundary;

        synchronized void append(String chunk) {
            if (chunk == null || chunk.isEmpty()) return;
            if (boundary && !text.isEmpty()) {
                text.append("\n\n");
            }
            boundary = false;
            text.append(chunk);
        }

        synchronized void markBoundary() {
            if (!text.isEmpty()) {
                boundary = true;
            }
        }

        synchronized void reset() {
            text.setLength(0);
            boundary = false;
        }

        synchronized String consume() {
            String trimmed = text.toString().trim();
            text.setLength(0);
            boundary = false;
            return trimmed.isEmpty() ? null : trimmed;
        }
    }

    /** Thread-safe counter for completed tool calls (used in the JSON {@code result} event). */
    static final class ToolEventCounter {
        private int n;

        synchronized void inc() { n++; }

        synchronized int count() { return n; }
    }

    /** Emits provider-reported token usage through the same ordered event stream. */
    static final class EventEmittingMetrics extends ChatSessionMetrics {
        private final String sessionId;
        private final EventPublisher events;

        EventEmittingMetrics(String sessionId, EventPublisher events) {
            super(sessionId);
            this.sessionId = sessionId;
            this.events = events;
        }

        @Override
        public void recordTokenUsage(long input, long output,
                                     long cacheRead, long cacheCreation) {
            super.recordTokenUsage(input, output, cacheRead, cacheCreation);
            if (input > 0 || output > 0 || cacheRead > 0 || cacheCreation > 0) {
                events.publish(HeadlessRunEvent.tokenUsage(
                        sessionId, input, output, cacheRead, cacheCreation));
            }
        }
    }
}
