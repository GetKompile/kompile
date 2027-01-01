package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.ChatTitleGenerator;
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelCatalogSelection;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.SetupWizard;
import ai.kompile.cli.main.chat.config.SystemPromptManager;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.NativeResumeCoordinator;
import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/** One bounded native turn, on the existing CLI JSONL transport. No terminal or latest-session fallback. */
public final class HeadlessPassthroughRunner {
    @FunctionalInterface
    interface RunnerFactory { SubprocessAgentRunner create(String framework, Path cwd, ChatConfig config, boolean skip); }

    /** Starts a framework's own session already holding the chat's transcript; returns its native id. */
    @FunctionalInterface
    interface NativeSeeder { String seed(String framework, List<ChatHistory.Turn> turns, Path cwd) throws IOException; }

    private final Path nativeSessions;
    private final RunnerFactory factory;
    private final ai.kompile.cli.common.ChatWorkspaceStore workspace;
    private final Function<ChatConfig, ModelDiscovery.Result> modelDiscovery;
    private final NativeSeeder seeder;
    private final ChatSourceRegistry sources;

    public HeadlessPassthroughRunner() {
        this(defaultNativeSessions(),
                (framework, cwd, config, skip) -> new SubprocessAgentRunner(framework, cwd.toString(),
                        skip, true, null, 0, SystemPromptManager.resolve(null, null, null), null, null));
    }

    HeadlessPassthroughRunner(Path nativeSessions, RunnerFactory factory) {
        this(nativeSessions, factory, new ai.kompile.cli.common.ChatWorkspaceStore());
    }

    HeadlessPassthroughRunner(Path nativeSessions, RunnerFactory factory,
                              ai.kompile.cli.common.ChatWorkspaceStore workspace) {
        this(nativeSessions, factory, workspace, WebModelCatalog::discover);
    }

    HeadlessPassthroughRunner(Path nativeSessions, RunnerFactory factory,
                              ai.kompile.cli.common.ChatWorkspaceStore workspace,
                              Function<ChatConfig, ModelDiscovery.Result> modelDiscovery) {
        this(nativeSessions, factory, workspace, modelDiscovery, NativeResumeCoordinator::seed);
    }

    HeadlessPassthroughRunner(Path nativeSessions, RunnerFactory factory,
                              ai.kompile.cli.common.ChatWorkspaceStore workspace,
                              Function<ChatConfig, ModelDiscovery.Result> modelDiscovery, NativeSeeder seeder) {
        this(nativeSessions, factory, workspace, modelDiscovery, seeder, ChatSourceRegistry.getInstance());
    }

    HeadlessPassthroughRunner(Path nativeSessions, RunnerFactory factory,
                              ai.kompile.cli.common.ChatWorkspaceStore workspace,
                              Function<ChatConfig, ModelDiscovery.Result> modelDiscovery, NativeSeeder seeder,
                              ChatSourceRegistry sources) {
        this.nativeSessions = nativeSessions;
        this.factory = factory;
        this.workspace = workspace;
        this.modelDiscovery = modelDiscovery;
        this.seeder = seeder;
        this.sources = sources;
    }

    /**
     * Persistent JSONL worker for web passthrough chats (primarily Antigravity {@code agy} over ACP):
     * keeps one {@link SubprocessAgentRunner}, its live {@code agy acp} process, and its MCP config
     * lease alive across turns so background daemons are not killed and restarted between turns.
     */
    public int runWorker(HeadlessAgentRunner.Options baseOpts, InputStream input, PrintStream out, PrintStream err) {
        Objects.requireNonNull(baseOpts, "Missing worker options");
        SubprocessAgentRunner runner = null;
        Thread shutdown = null;
        Thread stdinReader = null;
        AtomicBoolean closing = new AtomicBoolean(false);
        try {
            Path cwd = baseOpts.workingDirectory().toRealPath();
            ChatConfig config = Objects.requireNonNull(baseOpts.chatConfig(), "Missing passthrough config");
            if (!config.isPassthroughManaged()) {
                throw new IllegalArgumentException("Direct passthrough styles are terminal-only");
            }
            String framework = config.getPassthroughAgent();
            if (!SubprocessAgentRunner.supportsHeadless(framework)) {
                throw new IllegalArgumentException("No verified structured/exact-resume contract for native agent: " + framework);
            }
            framework = framework.toLowerCase(Locale.ROOT);
            SubprocessAgentRunner[] runnerRef = {null};
            shutdown = new Thread(() -> {
                closing.set(true);
                SubprocessAgentRunner active = runnerRef[0];
                if (active != null) {
                    active.cancelHeadless();
                    active.cleanup();
                }
            }, "native-passthrough-worker-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);

            final class WorkerFrame {
                final String rawInput;
                final String supplementalContext;
                final String sessionId;
                final long timeoutMs;
                final boolean configQuery;
                final String modelVendor;
                final boolean close;

                WorkerFrame(String rawInput, String supplementalContext, String sessionId,
                            long timeoutMs, boolean configQuery, String modelVendor, boolean close) {
                    this.rawInput = rawInput;
                    this.supplementalContext = supplementalContext;
                    this.sessionId = sessionId;
                    this.timeoutMs = timeoutMs;
                    this.configQuery = configQuery;
                    this.modelVendor = modelVendor;
                    this.close = close;
                }
            }
            WorkerFrame closeSentinel = new WorkerFrame("", "", "", 0L, false, null, true);
            BlockingQueue<WorkerFrame> queue = new LinkedBlockingQueue<>();
            BlockingQueue<String> followUpInputs = new LinkedBlockingQueue<>();
            AtomicReference<Consumer<HeadlessRunEvent>> activeEventsRef = new AtomicReference<>();
            AtomicReference<String> activeSessionRef = new AtomicReference<>(baseOpts.sessionId());

            stdinReader = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.isBlank()) continue;
                        JsonNode frame;
                        try {
                            frame = JsonUtils.standardMapper().readTree(line);
                        } catch (Exception malformed) {
                            err.println("Ignoring malformed worker frame: " + malformed.getMessage());
                            continue;
                        }
                        String action = frame.path("action").asText("");
                        if ("cancel".equalsIgnoreCase(action)) {
                            SubprocessAgentRunner active = runnerRef[0];
                            if (active != null) active.cancelHeadless();
                            continue;
                        }
                        if ("close".equalsIgnoreCase(action)) {
                            closing.set(true);
                            SubprocessAgentRunner active = runnerRef[0];
                            if (active != null) active.cancelHeadless();
                            queue.offer(closeSentinel);
                            return;
                        }
                        if ("input".equalsIgnoreCase(action) || "command".equalsIgnoreCase(action)) {
                            String text = frame.path("text").asText("");
                            if (!text.isBlank()) {
                                Consumer<HeadlessRunEvent> liveSink = activeEventsRef.get();
                                String sid = activeSessionRef.get();
                                if (liveSink != null) {
                                    followUpInputs.offer(text);
                                    emitControlReply(liveSink, sid, frame, true,
                                            "Queued for the next turn", null);
                                } else {
                                    queue.offer(new WorkerFrame(text, "", sid,
                                            baseOpts.timeoutMs(), false, null, false));
                                }
                            }
                            continue;
                        }
                        if ("process_list".equalsIgnoreCase(action)
                                || "process_output".equalsIgnoreCase(action)
                                || "process_kill".equalsIgnoreCase(action)) {
                            Consumer<HeadlessRunEvent> liveSink = activeEventsRef.get();
                            String sid = activeSessionRef.get();
                            if (liveSink != null) {
                                handlePassthroughProcessControl(liveSink, sid, cwd, frame);
                            }
                            continue;
                        }
                        if ("turn".equalsIgnoreCase(action) || (action.isEmpty() && frame.has("rawInput"))) {
                            String rawInput = frame.path("rawInput").asText("");
                            String supplemental = frame.path("supplementalContext").asText("");
                            String turnSessionId = frame.path("sessionId").asText("");
                            if (turnSessionId.isBlank()) turnSessionId = baseOpts.sessionId();
                            long timeoutMs = frame.has("timeoutMs")
                                    ? Math.max(0L, frame.path("timeoutMs").asLong(baseOpts.timeoutMs()))
                                    : baseOpts.timeoutMs();
                            boolean configQuery = frame.path("configQuery").asBoolean(false);
                            String modelVendor = frame.path("modelVendor").isTextual()
                                    ? frame.path("modelVendor").asText() : null;
                            queue.offer(new WorkerFrame(rawInput, supplemental, turnSessionId,
                                    timeoutMs, configQuery, modelVendor, false));
                        }
                    }
                } catch (IOException ignored) {
                    // Parent closed stdin or exited.
                } finally {
                    closing.set(true);
                    SubprocessAgentRunner active = runnerRef[0];
                    if (active != null) active.cancelHeadless();
                    queue.offer(closeSentinel);
                }
            }, "native-passthrough-worker-stdin");
            stdinReader.setDaemon(true);
            stdinReader.start();

            ObjectNode ready = JsonUtils.standardMapper().createObjectNode();
            ready.put("type", "worker_ready");
            ready.put("version", 1);
            ready.put("sessionId", baseOpts.sessionId());
            ready.put("framework", framework);
            synchronized (out) {
                out.println(ready.toString());
                out.flush();
            }

            String[] boundNativeId = {null};
            boolean hasRanTurn = false;
            while (!closing.get()) {
                WorkerFrame req;
                try {
                    req = queue.take();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (req.close) break;

                ChatConfig loaded = ChatConfig.loadSession(req.sessionId);
                if (loaded != null) {
                    if (!"passthrough".equalsIgnoreCase(loaded.getChatMode())
                            || !loaded.isPassthroughManaged()
                            || loaded.getPassthroughAgent() == null
                            || !framework.equalsIgnoreCase(loaded.getPassthroughAgent())) {
                        emitWorkerEvent(out, baseOpts.eventSink(), new AtomicLong(),
                                HeadlessRunEvent.failed(req.sessionId,
                                        "Session route switched away from " + framework + "; restarting turn", 1));
                        break;
                    }
                    config = loaded;
                    SubprocessAgentRunner active = runnerRef[0];
                    if (active != null) {
                        active.setLaunchOverrides(config.getModel(), config.getThinking());
                    }
                }

                WebChatInput webInput = new WebChatInput(WebChatInput.VERSION, req.rawInput,
                        req.supplementalContext, req.sessionId, req.configQuery, req.modelVendor);
                HeadlessAgentRunner.Options turnOpts = new HeadlessAgentRunner.Options(
                        req.rawInput,
                        req.sessionId,
                        hasRanTurn || baseOpts.resume(),
                        framework,
                        config.getModel(),
                        HeadlessAgentRunner.OutputMode.JSON,
                        cwd,
                        req.timeoutMs,
                        null,
                        baseOpts.crawlBaseUrl(),
                        baseOpts.runController(),
                        baseOpts.eventSink(),
                        config,
                        baseOpts.serverBaseUrl(),
                        baseOpts.ragEnabled(),
                        baseOpts.memoryEnabled(),
                        baseOpts.roleName(),
                        baseOpts.autoApproveTools(),
                        List.of(),
                        webInput,
                        baseOpts.sessionStateStore());

                executeTurn(turnOpts, cwd, config, framework, runnerRef, boundNativeId, true,
                        followUpInputs, activeEventsRef, activeSessionRef, out, err);
                runner = runnerRef[0];
                hasRanTurn = true;
                if (!req.configQuery) {
                    WebCommandResolver.publishRoute(req.sessionId, cwd);
                }

                ChatConfig after = ChatConfig.loadSession(req.sessionId);
                if (after != null && (!"passthrough".equalsIgnoreCase(after.getChatMode())
                        || !after.isPassthroughManaged()
                        || after.getPassthroughAgent() == null
                        || !framework.equalsIgnoreCase(after.getPassthroughAgent()))) {
                    // Route switched away from this framework (for example via /model): exit cleanly after the turn.
                    break;
                }
            }
            return 0;
        } catch (Exception e) {
            emitWorkerEvent(out, baseOpts.eventSink(), new AtomicLong(),
                    HeadlessRunEvent.failed(baseOpts.sessionId(), e.getMessage(), 1));
            err.println(e.getMessage());
            return 1;
        } finally {
            closing.set(true);
            if (shutdown != null) {
                try { Runtime.getRuntime().removeShutdownHook(shutdown); } catch (IllegalStateException ignored) { }
            }
            if (runner != null) {
                runner.cancelHeadless();
                runner.cleanup();
            }
        }
    }

    private static void emitWorkerEvent(PrintStream out, HeadlessRunEventSink sink, AtomicLong sequence,
                                        HeadlessRunEvent event) {
        HeadlessRunEvent ordered = event.withSequence(sequence.incrementAndGet());
        if (sink != null) sink.accept(ordered);
        synchronized (out) {
            out.println(ExecJsonEvents.event(JsonUtils.standardMapper(), ordered));
            out.flush();
        }
    }

    public HeadlessAgentRunner.Result run(HeadlessAgentRunner.Options opts) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        SubprocessAgentRunner[] runnerRef = {null};
        Thread shutdown = null;
        try {
            Path cwd = opts.workingDirectory().toRealPath();
            ChatConfig config = Objects.requireNonNull(opts.chatConfig(), "Missing passthrough config");
            if (!config.isPassthroughManaged()) throw new IllegalArgumentException("Direct passthrough styles are terminal-only");
            String framework = config.getPassthroughAgent();
            if (!SubprocessAgentRunner.supportsHeadless(framework))
                throw new IllegalArgumentException("No verified structured/exact-resume contract for native agent: " + framework);
            framework = framework.toLowerCase(Locale.ROOT);
            shutdown = new Thread(() -> {
                SubprocessAgentRunner active = runnerRef[0];
                if (active != null) active.cancelHeadless();
            }, "native-headless-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            return executeTurn(opts, cwd, config, framework, runnerRef, new String[]{null}, false,
                    null, null, null, out, err);
        } catch (Exception e) {
            int exit = e instanceof NativeFailure nativeFailure ? nativeFailure.exit : 1;
            AtomicLong sequence = new AtomicLong();
            HeadlessRunEvent ordered = HeadlessRunEvent.failed(opts.sessionId(), e.getMessage(), exit)
                    .withSequence(sequence.incrementAndGet());
            if (opts.eventSink() != null) opts.eventSink().accept(ordered);
            if (opts.outputMode() == HeadlessAgentRunner.OutputMode.JSON) {
                synchronized (out) {
                    out.println(ExecJsonEvents.event(JsonUtils.standardMapper(), ordered));
                    out.flush();
                }
            } else {
                err.println(e.getMessage());
            }
            return new HeadlessAgentRunner.Result(exit, "", opts.sessionId());
        } finally {
            if (shutdown != null) {
                try { Runtime.getRuntime().removeShutdownHook(shutdown); } catch (IllegalStateException ignored) { }
            }
            SubprocessAgentRunner runner = runnerRef[0];
            if (runner != null) { runner.cancelHeadless(); runner.cleanup(); }
        }
    }

    private HeadlessAgentRunner.Result executeTurn(HeadlessAgentRunner.Options opts, Path cwd, ChatConfig config,
                                                   String framework, SubprocessAgentRunner[] runnerRef,
                                                   String[] boundNativeId, boolean persistentWorker,
                                                   BlockingQueue<String> followUpInputs,
                                                   AtomicReference<Consumer<HeadlessRunEvent>> activeEventsRef,
                                                   AtomicReference<String> activeSessionRef,
                                                   PrintStream out, PrintStream err) {
        AtomicLong sequence = new AtomicLong();
        Consumer<HeadlessRunEvent> events = event -> {
            HeadlessRunEvent ordered = event.withSequence(sequence.incrementAndGet());
            if (opts.eventSink() != null) opts.eventSink().accept(ordered);
            if (opts.outputMode() == HeadlessAgentRunner.OutputMode.JSON) {
                synchronized (out) {
                    out.println(ExecJsonEvents.event(JsonUtils.standardMapper(), ordered));
                    out.flush();
                }
            }
        };
        ChatHistory history = null;
        ChatTitleGenerator titleGeneration = null;
        ScheduledExecutorService activityHeartbeat = null;
        StringBuilder answer = new StringBuilder();
        try {
            WebCommandResolver.Resolution command = resolveCommand(opts, config, cwd, modelDiscovery, nativeSessions);
            events.accept(HeadlessRunEvent.started(opts.sessionId(), config.getModel(), cwd.toString(),
                    Map.of("mode", "passthrough", "framework", framework,
                            "web_controls", persistentWorker ? "supported" : "unsupported",
                            "cancellation", persistentWorker ? "cooperative" : "process-tree-kill")));
            if (command != null && command.isCommandOutcome()) {
                events.accept(HeadlessRunEvent.commandOutcome(opts.sessionId(), command));
                String renamed = HeadlessAgentRunner.renamedTitle(command);
                if (renamed != null) events.accept(HeadlessRunEvent.sessionTitle(opts.sessionId(), renamed));
                events.accept(HeadlessRunEvent.completed(opts.sessionId(), command.text(), command.exitCode(), 0));
                writeAnswer(opts, out, command.text());
                return new HeadlessAgentRunner.Result(command.exitCode(), command.text(), opts.sessionId());
            }
            // Model turns pin the route; read-only menus never create a transcript or pin.
            config.bindSession(opts.sessionId());
            // A vendor chat opened in Kompile chat and switched here before its first turn still gets
            // its vendor history into the chat's transcript, so a later Kompile turn has it too.
            carryOverNativeTranscript(nativeSessions, workspace, sources, opts.sessionId(), cwd);
            var reference = workspace.findChat(cwd, opts.sessionId());
            String nativeId;
            List<ChatHistory.Turn> missed = List.of();
            // An imported native chat resumes its source session when run on that source's framework,
            // whichever framework it was opened in; any other framework's own recorded session applies.
            if (reference != null && reference.nativeSource() != null
                    && framework.equals(ChatWorkspaceStore.nativeFramework(reference.nativeSource()))) {
                var existingRecord = record(nativeSessions, opts.sessionId(), cwd, framework);
                String existingId = existingRecord == null ? "" : existingRecord.path("nativeSessionId").asText();
                nativeId = !existingId.isBlank() ? existingId : reference.nativeSessionId();
                // The source session holds history only it has, so it is resumed rather than re-seeded;
                // the turns other vendors ran since it last answered are handed to it with this prompt.
                missed = missedTurns(opts.sessionId(), cwd, framework);
                // Pin before launch, so a provider returning a different ID fails closed even on first use.
                saveNativeId(opts.sessionId(), cwd, framework, nativeId);
            } else {
                nativeId = opts.resume() ? loadNativeId(opts.sessionId(), cwd, framework) : null;
                // A framework this chat switched to starts its own session holding the chat's transcript so far.
                if (nativeId == null) nativeId = handOff(opts.sessionId(), cwd, framework);
            }
            if (!opts.attachments().isEmpty()) throw new IllegalArgumentException("Native web passthrough attachments are unsupported");
            if (opts.roleName() != null && !opts.roleName().isBlank())
                throw new IllegalArgumentException("Kompile harness roles are unsupported for native web passthrough");
            String prompt = withMissedTurns(missed, command == null ? opts.prompt() : command.modelPrompt());
            SubprocessAgentRunner runner = runnerRef[0];
            if (runner == null) {
                // Headless passthrough has no interactive permission prompt channel (e.g. agy ACP
                // auto-rejects session/request_permission when skipPermissions is false), so launch
                // the native CLI non-interactively just like terminal passthrough and DirectLlmClient.
                runner = factory.create(framework, cwd, config, true);
                runner.setOutputConsumer(err::println);
                runner.setExactResumeRequired(true);
                runner.setLaunchOverrides(config.getModel(), config.getThinking());
                runner.setExtraEnvironment(Map.of(
                        "KOMPILE_TOOL_SESSION_ID", opts.sessionId(),
                        "KOMPILE_TRANSCRIPT_UUID", opts.sessionId()));
                runner.injectMcpTools();
                runnerRef[0] = runner;
            }
            if (nativeId != null && !nativeId.equals(boundNativeId[0])) {
                runner.restoreNativeSession(nativeId);
                boundNativeId[0] = nativeId;
            }
            history = new ChatHistory(opts.sessionId());
            history.open(null, framework, false, cwd);
            // Same first-prompt title policy as the standard headless runner: a
            // provisional title from the prompt now, a model-generated one as
            // soon as its isolated utility request answers.
            String storedTitle = history.readSessionTitle();
            boolean emptyTranscript = false;
            if (opts.webInput() != null && storedTitle == null) {
                try { emptyTranscript = history.readTurns().isEmpty(); }
                catch (IOException ignored) { /* Unreadable history is not a new session. */ }
            }
            boolean generateTitle = opts.webInput() != null && storedTitle == null && emptyTranscript;
            String fallbackTitle = generateTitle ? KompileTranscriptFormat.normalizeTitle(
                    ReminderManager.stripReminderBlock(opts.webInput().rawInput())) : storedTitle;
            if (generateTitle && fallbackTitle != null) history.logSessionTitle(fallbackTitle);
            if (opts.webInput() != null && fallbackTitle != null)
                events.accept(HeadlessRunEvent.sessionTitle(opts.sessionId(), fallbackTitle));
            final ChatHistory titleHistory = history;
            ChatConfig titleRoute = ChatTitleGenerator.vendorRoute(config, framework);
            titleGeneration = generateTitle && fallbackTitle != null && opts.serverBaseUrl() == null
                    && titleRoute != null
                    ? ChatTitleGenerator.start(titleRoute, opts.workingDirectory(), opts.webInput().rawInput(), title -> {
                        synchronized (titleHistory) {
                            if (titleHistory.readTitleOverride() == null
                                    && fallbackTitle.equals(titleHistory.readSessionTitle())) {
                                titleHistory.logSessionTitle(title);
                                events.accept(HeadlessRunEvent.sessionTitle(opts.sessionId(), title));
                            }
                        }
                    }) : null;
            history.logUserMessage(opts.webInput() == null ? opts.prompt() : opts.webInput().rawInput());
            String pinnedFramework = framework;
            // Same per-request journal as terminal chats, so the project token timeline sees web turns.
            ChatSessionMetrics usage = new ChatSessionMetrics(opts.sessionId());
            usage.setAgentName(framework);
            usage.setProvider(config.getProvider());
            usage.setModel(config.getModel());
            if (history.getTranscriptFile() != null) usage.enableUsageJournal(TokenUsageJournal.pathFor(
                    history.getTranscriptFile().getParent(), opts.sessionId()), opts.workingDirectory());
            long[] toolCount = {0};
            final class PendingTool {
                final String id;
                final String nativeCallId;
                String name;
                String input;
                final StringBuilder output = new StringBuilder();
                final long startedAt;
                final ai.kompile.cli.main.chat.ToolUsageAccounting.Invocation usage;

                PendingTool(String id, String nativeCallId, String name, String input, long startedAt,
                            ai.kompile.cli.main.chat.ToolUsageAccounting.Invocation usage) {
                    this.id = id;
                    this.nativeCallId = nativeCallId == null ? "" : nativeCallId;
                    this.name = name == null || name.isBlank() ? "tool" : name;
                    this.input = input == null ? "" : input;
                    this.startedAt = startedAt;
                    this.usage = usage;
                }
            }
            Map<String, PendingTool> pendingByCallId = new HashMap<>();
            Map<String, ArrayDeque<PendingTool>> pendingTools = new HashMap<>();
            PendingTool[] activeTool = {null};
            StringBuilder turnThinking = new StringBuilder();
            boolean[] thinkingBoundary = {false};
            String frameworkLabel = frameworkDisplayName(pinnedFramework);
            Consumer<PassthroughStreamParser.PassthroughEvent> passthroughConsumer = event -> {
                if (event instanceof PassthroughStreamParser.SessionInit init) {
                    boundNativeId[0] = init.sessionId();
                    try { saveNativeId(opts.sessionId(), cwd, pinnedFramework, init.sessionId()); }
                    catch (IOException e) { throw new IllegalStateException("Cannot persist native session id", e); }
                    events.accept(HeadlessRunEvent.status(opts.sessionId(), "thinking",
                            frameworkLabel + " is working…", config.getModel(), "", 0L));
                } else if (event instanceof PassthroughStreamParser.TextChunk text) {
                    if (answer.length() + text.text().length() > 8_388_608)
                        throw new IllegalStateException("Native answer exceeds 8 MiB");
                    if (!turnThinking.isEmpty()) thinkingBoundary[0] = true;
                    answer.append(text.text());
                    events.accept(HeadlessRunEvent.assistantDelta(opts.sessionId(), text.text()));
                } else if (event instanceof PassthroughStreamParser.ThinkingChunk thinking) {
                    if (thinking.text() != null && !thinking.text().isEmpty()) {
                        if (thinkingBoundary[0] && !turnThinking.isEmpty()) turnThinking.append("\n\n");
                        thinkingBoundary[0] = false;
                        turnThinking.append(thinking.text());
                    }
                    events.accept(HeadlessRunEvent.thinkingDelta(opts.sessionId(), thinking.text()));
                } else if (event instanceof PassthroughStreamParser.ToolUse use) {
                    if (!turnThinking.isEmpty()) thinkingBoundary[0] = true;
                    String id = "native-" + (++toolCount[0]);
                    ai.kompile.cli.main.chat.ToolUsageAccounting.Invocation usageInv =
                            ai.kompile.cli.main.chat.ToolUsageAccounting.isKompileMcpTool(use.name())
                            ? null
                            : ai.kompile.cli.main.chat.ToolUsageAccounting.shared().begin(opts.sessionId(), use.name(),
                                    pinnedFramework, "headless-passthrough",
                                    ai.kompile.cli.main.chat.ToolUsageAccounting.parseArgumentsNode(use.input()), id);
                    PendingTool call = new PendingTool(id, use.callId(), use.name(), use.input(),
                            System.nanoTime(), usageInv);
                    if (!call.nativeCallId.isEmpty()) pendingByCallId.put(call.nativeCallId, call);
                    pendingTools.computeIfAbsent(call.name, name -> new ArrayDeque<>()).addLast(call);
                    activeTool[0] = call;
                    events.accept(HeadlessRunEvent.toolStarted(opts.sessionId(), id, call.name, call.input,
                            nativeToolDetail(call.name, call.input, "", false, -1)));
                    emitPassthroughActivity(events, opts.sessionId(), cwd, true, persistentWorker);
                } else if (event instanceof PassthroughStreamParser.ToolUpdate update) {
                    PendingTool call = update.callId() != null && !update.callId().isBlank()
                            ? pendingByCallId.get(update.callId()) : activeTool[0];
                    if (call == null) call = activeTool[0];
                    if (call != null) {
                        if (update.name() != null && !update.name().isBlank() && !update.name().equals(call.name)) {
                            var oldQueue = pendingTools.get(call.name);
                            if (oldQueue != null) oldQueue.remove(call);
                            call.name = update.name();
                            pendingTools.computeIfAbsent(call.name, name -> new ArrayDeque<>()).addLast(call);
                        }
                        if (update.input() != null && !update.input().isBlank()) {
                            call.input = update.input();
                        }
                        events.accept(HeadlessRunEvent.toolStarted(opts.sessionId(), call.id, call.name, call.input,
                                nativeToolDetail(call.name, call.input, call.output.toString(), false, -1)));
                    }
                } else if (event instanceof PassthroughStreamParser.ToolOutput output) {
                    PendingTool call = output.callId() != null && !output.callId().isBlank()
                            ? pendingByCallId.get(output.callId()) : activeTool[0];
                    if (call == null) call = activeTool[0];
                    if (call != null && output.output() != null && !output.output().isEmpty()) {
                        // Pi and agy ACP send cumulative snapshots; Codex sends deltas. Keep a bounded preview.
                        String chunk = output.output();
                        if ("pi".equals(pinnedFramework)
                                || ("agy".equals(pinnedFramework) && (call.output.isEmpty() || chunk.startsWith(call.output.toString())))) {
                            call.output.setLength(0);
                        }
                        int remaining = 65_536 - call.output.length();
                        if (remaining > 0) {
                            call.output.append(chunk, 0, Math.min(remaining, chunk.length()));
                        }
                        events.accept(HeadlessRunEvent.toolOutput(opts.sessionId(), call.id, call.name,
                                nativeToolDetail(call.name, call.input, call.output.toString(), false, -1)));
                    }
                } else if (event instanceof PassthroughStreamParser.ToolComplete done) {
                    PendingTool call = done.callId() != null && !done.callId().isBlank()
                            ? pendingByCallId.remove(done.callId()) : null;
                    if (call != null) {
                        var byName = pendingTools.get(call.name);
                        if (byName != null) byName.remove(call);
                    } else {
                        var pending = pendingTools.get(done.name());
                        call = pending == null ? null : pending.pollFirst();
                        if (call != null && !call.nativeCallId.isEmpty()) {
                            pendingByCallId.remove(call.nativeCallId);
                        }
                    }
                    String output = done.output() == null ? "" : done.output();
                    if (call != null && !call.output.isEmpty()) {
                        String live = call.output.toString();
                        // Both adapters emit only the unstreamed suffix at completion.
                        if ("pi".equals(pinnedFramework) || "codex".equals(pinnedFramework)) output = live + output;
                        else if (output.isEmpty() || live.contains(output)) output = live;
                        else if (!output.contains(live)) output = live + output;
                    }
                    long duration = call == null ? 0 : Math.max(0, (System.nanoTime() - call.startedAt) / 1_000_000);
                    boolean failed = done.error() || done.exitCode() > 0;
                    String toolName = done.name() != null && !done.name().isBlank()
                            ? done.name() : (call == null ? "tool" : call.name);
                    String inputStr = call == null ? "" : call.input;
                    usage.recordToolCall(toolName, failed, duration);
                    ai.kompile.cli.main.chat.tools.ToolResult observedResult = failed
                            ? ai.kompile.cli.main.chat.tools.ToolResult.error(output)
                            : ai.kompile.cli.main.chat.tools.ToolResult.success(toolName, output);
                    String invId = call != null && call.usage != null ? call.usage.invocationId() : null;
                    ai.kompile.cli.main.chat.ToolCallIndex.getInstance().recordWithDetails(
                            opts.sessionId(), toolName, inputStr, pinnedFramework, "headless-passthrough",
                            failed, duration, cwd.toString(), call == null ? null : call.id,
                            observedResult, observedResult, invId);
                    if (call != null && call.usage != null) {
                        var finalized = call.usage.finish(observedResult, observedResult,
                                ai.kompile.cli.common.metrics.ToolCallUsage.ExecutionOutcome.EXECUTED);
                        if (finalized != null && finalized.payloadMeasurement() != null
                                && finalized.payloadMeasurement().isMeasured()) {
                            usage.recordToolPayloadTokens(finalized.payloadMeasurement().tokens(), true);
                        } else {
                            usage.recordToolPayloadTokens(0, false);
                        }
                    }
                    events.accept(HeadlessRunEvent.toolCompleted(opts.sessionId(), call == null ? "" : call.id, toolName,
                            inputStr, !failed, duration,
                            nativeToolDetail(toolName, inputStr, output, failed, done.exitCode())));
                    if (call == activeTool[0]) activeTool[0] = null;
                    emitPassthroughActivity(events, opts.sessionId(), cwd, true, persistentWorker);
                } else if (event instanceof PassthroughStreamParser.TokenUsage reported) {
                    usage.recordTokenUsage(reported.inputTokens(), reported.outputTokens(),
                            reported.cacheReadTokens(), reported.cacheCreationTokens());
                    events.accept(HeadlessRunEvent.tokenUsage(opts.sessionId(), reported.inputTokens(), reported.outputTokens(),
                            reported.cacheReadTokens(), reported.cacheCreationTokens()));
                } else if (event instanceof PassthroughStreamParser.TurnComplete done) {
                    ObjectNode stats = JsonUtils.standardMapper().createObjectNode();
                    stats.put("durationMs", done.durationMs());
                    stats.put("costUsd", done.costUsd());
                    stats.put("numTurns", done.numTurns());
                    stats.put("isError", false);
                    if (done.inputTokens() > 0 || done.outputTokens() > 0
                            || done.cacheReadTokens() > 0 || done.cacheCreationTokens() > 0) {
                        usage.recordTokenUsage(done.inputTokens(), done.outputTokens(),
                                done.cacheReadTokens(), done.cacheCreationTokens());
                        events.accept(HeadlessRunEvent.tokenUsage(opts.sessionId(), done.inputTokens(), done.outputTokens(),
                                done.cacheReadTokens(), done.cacheCreationTokens()));
                        ObjectNode tokens = stats.putObject("tokenMetrics");
                        tokens.put("inputTokens", done.inputTokens());
                        tokens.put("outputTokens", done.outputTokens());
                        tokens.put("cacheReadTokens", done.cacheReadTokens());
                        tokens.put("cacheCreationTokens", done.cacheCreationTokens());
                        tokens.put("totalGenerationMs", done.durationMs());
                        tokens.put("tokensPerSecond", done.durationMs() > 0 ? done.outputTokens() * 1000.0 / done.durationMs() : 0);
                    }
                    events.accept(HeadlessRunEvent.stats(opts.sessionId(), stats.toString()));
                }
            };
            if (activeSessionRef != null) activeSessionRef.set(opts.sessionId());
            if (activeEventsRef != null) activeEventsRef.set(events);
            events.accept(HeadlessRunEvent.status(opts.sessionId(), "connecting",
                    "Starting " + frameworkLabel + "…", config.getModel(), "", 0L));
            emitPassthroughActivity(events, opts.sessionId(), cwd, true, persistentWorker);
            activityHeartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "passthrough-activity-heartbeat");
                t.setDaemon(true);
                return t;
            });
            activityHeartbeat.scheduleWithFixedDelay(
                    () -> emitPassthroughActivity(events, opts.sessionId(), cwd, true, persistentWorker),
                    1500L, 1500L, TimeUnit.MILLISECONDS);

            var result = runner.runHeadless(prompt, opts.timeoutMs(), passthroughConsumer);
            if (result.exitCode() != 0 && answer.isEmpty() && toolCount[0] == 0
                    && "agy".equals(framework) && nativeId != null
                    && isUnreadableAgySessionError(result.error())) {
                String sourceName = reference != null && reference.nativeSource() != null
                        ? reference.nativeSource() : "agy";
                List<ChatHistory.Turn> recovered = recoverUnreadableAgyHistory(
                        opts.sessionId(), sourceName, nativeId, history, err);
                if (!recovered.isEmpty()) {
                    String rawUserPrompt = command == null ? opts.prompt() : command.modelPrompt();
                    String seededPrompt = withRecoveredHistory(recovered, rawUserPrompt);
                    startFreshNativeSession(nativeSessions, opts.sessionId(), cwd, framework);
                    runner.resetNativeSession();
                    boundNativeId[0] = null;
                    result = runner.runHeadless(seededPrompt, opts.timeoutMs(), passthroughConsumer);
                }
            }
            String recordedThinking = turnThinking.toString().trim();
            if (!answer.isEmpty() || !recordedThinking.isEmpty()) {
                history.logAgentResponse(framework, answer.toString(),
                        recordedThinking.isEmpty() ? null : recordedThinking, 0);
            }
            // Drain any follow-up user messages queued live during the persistent worker turn.
            while (result.exitCode() == 0 && persistentWorker && followUpInputs != null) {
                String queuedText = followUpInputs.poll();
                if (queuedText == null) break;
                ObjectNode turnDone = JsonUtils.standardMapper().createObjectNode();
                turnDone.put("text", answer.toString());
                turnDone.put("tools", toolCount[0]);
                events.accept(new HeadlessRunEvent(0, HeadlessRunEvent.Type.TURN_COMPLETE, opts.sessionId(),
                        "", "", "", "", true, 0, 0, "", Map.of(), turnDone));
                ObjectNode nextStart = JsonUtils.standardMapper().createObjectNode();
                nextStart.put("message", queuedText);
                nextStart.put("source", "queued");
                events.accept(new HeadlessRunEvent(0, HeadlessRunEvent.Type.TURN_STARTED, opts.sessionId(),
                        "", "", "", "", true, 0, 0, "", Map.of(), nextStart));
                answer.setLength(0);
                turnThinking.setLength(0);
                thinkingBoundary[0] = false;
                pendingByCallId.clear();
                pendingTools.clear();
                activeTool[0] = null;
                history.logUserMessage(queuedText);
                events.accept(HeadlessRunEvent.status(opts.sessionId(), "thinking",
                        frameworkLabel + " is working…", config.getModel(), "", 0L));
                result = runner.runHeadless(queuedText, opts.timeoutMs(), passthroughConsumer);
                String followThinking = turnThinking.toString().trim();
                if (!answer.isEmpty() || !followThinking.isEmpty()) {
                    history.logAgentResponse(framework, answer.toString(),
                            followThinking.isEmpty() ? null : followThinking, 0);
                }
            }
            if (activeEventsRef != null) activeEventsRef.set(null);
            if (activityHeartbeat != null) {
                activityHeartbeat.shutdownNow();
                activityHeartbeat = null;
            }
            emitPassthroughActivity(events, opts.sessionId(), cwd, false, false);
            if (result.exitCode() != 0) throw new NativeFailure(result.exitCode(), result.error());
            if (result.nativeSessionId() == null || result.nativeSessionId().isBlank())
                throw new IllegalStateException("Native adapter returned no session id; this session cannot be resumed exactly");
            markTurnsSeen(opts.sessionId(), cwd, framework, history.readTurns().size(), err);
            // Headless transports keep the event stream open until the bounded
            // title request settles, exactly like the standard runner.
            if (titleGeneration != null) titleGeneration.await();
            events.accept(HeadlessRunEvent.completed(opts.sessionId(), answer.toString(), 0, (int) toolCount[0]));
            writeAnswer(opts, out, answer.toString());
            return new HeadlessAgentRunner.Result(0, answer.toString(), opts.sessionId());
        } catch (Exception e) {
            if (activeEventsRef != null) activeEventsRef.set(null);
            if (activityHeartbeat != null) {
                activityHeartbeat.shutdownNow();
                activityHeartbeat = null;
            }
            emitPassthroughActivity(events, opts.sessionId(), cwd, false, false);
            int exit = e instanceof NativeFailure nativeFailure ? nativeFailure.exit : 1;
            events.accept(HeadlessRunEvent.failed(opts.sessionId(), e.getMessage(), exit));
            if (opts.outputMode() != HeadlessAgentRunner.OutputMode.JSON) err.println(e.getMessage());
            return new HeadlessAgentRunner.Result(exit, answer.toString(), opts.sessionId());
        } finally {
            if (activeEventsRef != null) activeEventsRef.set(null);
            if (activityHeartbeat != null) activityHeartbeat.shutdownNow();
            if (titleGeneration != null) titleGeneration.close();
            if (history != null) history.close();
        }
    }

    private static String frameworkDisplayName(String framework) {
        if (framework == null || framework.isBlank()) return "Agent";
        return switch (framework.toLowerCase(Locale.ROOT)) {
            case "agy", "antigravity" -> "Antigravity";
            case "claude" -> "Claude Code";
            case "codex" -> "Codex";
            case "opencode" -> "OpenCode";
            case "gemini" -> "Gemini CLI";
            case "pi" -> "Pi";
            default -> framework;
        };
    }

    private static void emitControlReply(Consumer<HeadlessRunEvent> events, String sessionId,
                                         JsonNode frame, boolean ok, String message, JsonNode extra) {
        if (events == null) return;
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("requestId", frame == null ? "" : frame.path("requestId").asText(""));
        data.put("action", frame == null ? "" : frame.path("action").asText(""));
        data.put("ok", ok);
        data.put("message", message == null ? "" : message);
        if (extra != null && extra.isObject()) {
            extra.fields().forEachRemaining(e -> data.set(e.getKey(), e.getValue()));
        }
        events.accept(new HeadlessRunEvent(0, HeadlessRunEvent.Type.CONTROL, sessionId,
                "", "", "", "", ok, 0, 0, "", Map.of(), data));
    }

    private static void handlePassthroughProcessControl(Consumer<HeadlessRunEvent> events, String sessionId,
                                                        Path cwd, JsonNode frame) {
        String action = frame.path("action").asText("");
        String targetId = frame.path("targetId").asText("");
        List<ObjectNode> processes = readSessionProcessSnapshots(sessionId, cwd);
        if ("process_list".equalsIgnoreCase(action)) {
            emitPassthroughActivity(events, sessionId, cwd, true, true);
            emitControlReply(events, sessionId, frame, true,
                    processes.size() + " process(es)", null);
            return;
        }
        ObjectNode match = processes.stream()
                .filter(p -> targetId.equals(p.path("id").asText("")))
                .findFirst().orElse(null);
        if (match == null) {
            emitControlReply(events, sessionId, frame, false, "Process not found: " + targetId, null);
            return;
        }
        if ("process_output".equalsIgnoreCase(action)) {
            ObjectNode extra = JsonUtils.standardMapper().createObjectNode();
            extra.put("targetId", targetId);
            extra.put("output", match.path("output").asText(""));
            emitControlReply(events, sessionId, frame, true, "Loaded output for " + targetId, extra);
            return;
        }
        if ("process_kill".equalsIgnoreCase(action)) {
            long pid = match.path("pid").asLong(-1L);
            boolean killed = false;
            if (pid > 0) {
                var handle = ProcessHandle.of(pid);
                if (handle.isPresent() && handle.get().isAlive()) {
                    handle.get().descendants().forEach(ProcessHandle::destroyForcibly);
                    killed = handle.get().destroyForcibly();
                }
            }
            emitPassthroughActivity(events, sessionId, cwd, true, true);
            emitControlReply(events, sessionId, frame, killed,
                    killed ? "Killed process " + targetId : "Process " + targetId + " is no longer running", null);
        }
    }

    static void emitPassthroughActivity(Consumer<HeadlessRunEvent> events, String sessionId,
                                        Path cwd, boolean turnActive, boolean controlsOpen) {
        if (events == null || sessionId == null || sessionId.isBlank()) return;
        try {
            ObjectNode data = JsonUtils.standardMapper().createObjectNode();
            data.put("backgroundable", false);
            data.put("turnActive", turnActive);
            data.put("controlsOpen", controlsOpen);
            ArrayNode processes = data.putArray("processes");
            for (ObjectNode proc : readSessionProcessSnapshots(sessionId, cwd)) {
                processes.add(proc);
            }
            data.putArray("tasks");
            data.putArray("subagents");
            events.accept(new HeadlessRunEvent(0, HeadlessRunEvent.Type.ACTIVITY, sessionId,
                    "", "", "", "", true, 0, 0, "", Map.of(), data));
        } catch (RuntimeException ignored) {
            // Live activity snapshots are advisory and must never break a turn.
        }
    }

    private static List<ObjectNode> readSessionProcessSnapshots(String sessionId, Path cwd) {
        List<ObjectNode> result = new ArrayList<>();
        if (sessionId == null || !BackgroundProcessManager.isSafeSessionId(sessionId)) return result;
        Path outputDir = BackgroundProcessManager.locateOutputRoot(cwd)
                .resolve("process-output").resolve(sessionId);
        Path historyFile = outputDir.resolve("processes.json");
        if (!Files.isRegularFile(historyFile)) return result;
        try {
            JsonNode records = JsonUtils.standardMapper().readTree(Files.readString(historyFile)).path("processes");
            if (!records.isArray()) return result;
            List<JsonNode> all = new ArrayList<>();
            records.forEach(all::add);
            int start = Math.max(0, all.size() - 12);
            for (int i = start; i < all.size(); i++) {
                JsonNode rec = all.get(i);
                String id = rec.path("id").asText("");
                if (id.isBlank()) continue;
                String state = rec.path("state").asText("RUNNING");
                long pid = rec.path("pid").asLong(-1L);
                String osStartRaw = rec.path("osStart").asText("");
                if ("RUNNING".equals(state) && pid > 0) {
                    boolean alive = false;
                    try {
                        Instant osStart = osStartRaw.isBlank() ? null : Instant.parse(osStartRaw);
                        alive = osStart != null
                                ? BackgroundProcessManager.isProcessAlive(pid, osStart)
                                : ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
                    } catch (Exception ignored) {
                        alive = ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
                    }
                    if (!alive) state = "COMPLETED";
                }
                ObjectNode item = JsonUtils.standardMapper().createObjectNode();
                item.put("id", id);
                item.put("description", rec.path("description").asText(rec.path("command").asText("")));
                item.put("command", rec.path("command").asText(""));
                item.put("state", state);
                item.put("kind", "command");
                item.put("killable", "RUNNING".equals(state) && pid > 0);
                if (pid > 0) item.put("pid", pid);
                String startTime = rec.path("startTime").asText("");
                if (!startTime.isBlank()) {
                    item.put("startedAt", startTime);
                    try {
                        Instant started = Instant.parse(startTime);
                        String endTime = rec.path("endTime").asText("");
                        Instant ended = endTime.isBlank() ? Instant.now() : Instant.parse(endTime);
                        item.put("durationMs", Math.max(0L, Duration.between(started, ended).toMillis()));
                    } catch (Exception ignored) { }
                }
                String endTime = rec.path("endTime").asText("");
                if (!endTime.isBlank()) item.put("endedAt", endTime);
                if (rec.has("exitCode") && rec.get("exitCode").isInt()) {
                    item.put("exitCode", rec.get("exitCode").intValue());
                }
                Path logFile = outputDir.resolve(id + ".log");
                if (Files.isRegularFile(logFile)) {
                    item.put("logFile", logFile.toString());
                    String tail = BackgroundProcessManager.readOutputFile(logFile, 40);
                    if (tail != null && !tail.isBlank()) {
                        item.put("output", tail.length() > 4000 ? tail.substring(tail.length() - 4000) : tail);
                    }
                }
                result.add(item);
            }
        } catch (Exception ignored) {
            // Unreadable history file during concurrent atomic swap: next heartbeat retries.
        }
        return result;
    }

    /** Native tools use the same printable, bounded row/body as in-process CLI tools. */
    private static ObjectNode nativeToolDetail(String name, String input, String output, boolean error, int exitCode) {
        try {
            var result = new ai.kompile.cli.main.chat.tools.ToolResult("", output,
                    exitCode < 0 ? Map.of() : Map.of("exitCode", exitCode), error);
            return ToolCallJson.detail(JsonUtils.standardMapper(), name, input, result);
        } catch (RuntimeException renderFailure) {
            return null; // Display failure must not suppress the tool's lifecycle event.
        }
    }

    static boolean isUnreadableAgySessionError(String error) {
        if (error == null || error.isBlank()) return false;
        String lower = error.toLowerCase(Locale.ROOT);
        return lower.contains("failed to read session")
                || lower.contains("session/load")
                || lower.contains("session not found");
    }

    /**
     * When {@code agy acp} cannot resume or load an existing Antigravity session (for example after
     * an unclean shutdown on Windows or a pruned/moved native DB), recover its readable history from
     * Kompile's own transcript and/or {@link ChatSourceRegistry} ({@code AgyAdapter}) so the turn
     * can continue in a fresh {@code agy} session without losing conversation context.
     */
    private List<ChatHistory.Turn> recoverUnreadableAgyHistory(String sessionId, String sourceName,
                                                               String nativeId, ChatHistory history,
                                                               PrintStream err) {
        List<ChatHistory.Turn> recovered = new java.util.ArrayList<>();
        try {
            var adapter = sources.find(sourceName);
            if (adapter.isPresent()) {
                List<ChatTurn> nativeTurns = adapter.get().readTurns(nativeId);
                if (nativeTurns != null && !nativeTurns.isEmpty()) {
                    Path transcript = history.getTranscriptFile();
                    boolean alreadyImported = transcript != null
                            && KompileTranscriptFormat.carriesOver(transcript, sourceName, nativeId);
                    if (!alreadyImported) {
                        history.logSystem(KompileTranscriptFormat.carriedOverEvent(sourceName, nativeId));
                    }
                    for (ChatTurn turn : nativeTurns) {
                        if (turn.content() == null || turn.content().isBlank()) continue;
                        String role = "assistant".equalsIgnoreCase(turn.role()) ? "assistant" : "user";
                        recovered.add(new ChatHistory.Turn(role, turn.content()));
                        if (!alreadyImported) {
                            if ("user".equals(role)) {
                                history.logHistoricalUserMessage(turn.content(), turn.timestamp());
                            } else {
                                history.logHistoricalAssistantMessage(turn.content(), turn.timestamp());
                            }
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            err.println("Warning: could not read " + sourceName + " transcript for recovery: " + e.getMessage());
        }
        if (recovered.isEmpty()) {
            try {
                List<ChatHistory.Turn> stored = history.readTurns();
                // Drop the current turn's user message that was just logged right before runHeadless.
                int priorCount = stored.size() > 1 ? stored.size() - 1 : 0;
                if (priorCount > 0) {
                    recovered.addAll(stored.subList(0, priorCount));
                }
            } catch (IOException ignored) { }
        }
        return recovered;
    }

    static String withRecoveredHistory(List<ChatHistory.Turn> history, String prompt) {
        if (history == null || history.isEmpty()) return prompt;
        StringBuilder text = new StringBuilder(
                "Antigravity could not resume the previous native session directly, so Kompile recovered "
                        + "the prior conversation transcript for continuity:\n\n");
        for (ChatHistory.Turn turn : history) {
            text.append("assistant".equalsIgnoreCase(turn.role()) ? "Assistant" : "User").append(":\n")
                    .append(turn.content()).append("\n\n");
        }
        return text.append("My message now:\n").append(prompt).toString();
    }

    /**
     * The transcript hand-off of a vendor switch, as Kompile's own harness carries its history across
     * vendors: the framework's new session starts with every turn of this chat, whichever vendor ran it.
     * Null when the chat has no turns yet. Fails the turn rather than silently dropping the conversation.
     */
    private String handOff(String session, Path cwd, String framework) throws IOException {
        if (!ChatHistory.exists(session)) return null;
        List<ChatHistory.Turn> turns = new ChatHistory(session).readTurns();
        if (turns.isEmpty()) return null;
        String id;
        try {
            id = seeder.seed(framework, turns, cwd);
        } catch (IOException | RuntimeException e) {
            throw new IOException("Could not hand this chat's transcript to " + framework + ": " + e.getMessage()
                    + ". Switch back, or start a new chat for " + framework + ".", e);
        }
        saveNativeId(session, cwd, framework, id, turns.size());
        return id;
    }

    /**
     * A vendor chat opened in Kompile chat: before its first turn, the vendor session's turns are copied into
     * the chat's transcript under a marker, and that vendor framework's record is set to the original session
     * having seen them, so a switch back to the vendor resumes it and hands it only the turns since. False when
     * there is nothing to copy: not such a chat, copied already, or the chat has turns of its own. Fails
     * rather than letting the chat continue without its history.
     */
    public static boolean carryOverNativeTranscript(String session, Path cwd) throws IOException {
        return carryOverNativeTranscript(defaultNativeSessions(), new ChatWorkspaceStore(),
                ChatSourceRegistry.getInstance(), session, cwd);
    }

    static boolean carryOverNativeTranscript(Path nativeSessions, ChatWorkspaceStore workspace,
                                             ChatSourceRegistry sources, String session, Path cwd) throws IOException {
        // Workspace chats belong to registered, existing folders only.
        if (session == null || cwd == null || !Files.isDirectory(cwd)) return false;
        Path folder = cwd.toRealPath();
        var reference = workspace.findChat(folder, session);
        if (reference == null || reference.nativeSource() == null || !"standard".equals(reference.framework()))
            return false;
        String source = reference.nativeSource();
        String nativeId = reference.nativeSessionId();
        String framework = ChatWorkspaceStore.nativeFramework(source);
        if (framework == null) return false;
        ChatHistory history = new ChatHistory(session);
        Path transcript = history.getTranscriptFile();
        if (KompileTranscriptFormat.carriesOver(transcript, source, nativeId) || !history.readTurns().isEmpty())
            return false;
        String failure = "Could not carry over this chat's " + source + " history: ";
        var adapter = sources.find(source).orElseThrow(() -> new IOException(failure + "no reader for " + source + " chats"));
        Path nativeFolder = adapter.resolveWorkingDirectory(nativeId)
                .orElseThrow(() -> new IOException(failure + "the " + source + " session is no longer available"))
                .toRealPath();
        if (!nativeFolder.equals(folder)) throw new IOException(failure + "the " + source + " session belongs to another folder");
        List<ChatTurn> turns = adapter.readTurns(nativeId);
        try {
            history.open(null, null, false, folder);
            history.logSystem(KompileTranscriptFormat.carriedOverEvent(source, nativeId));
            for (ChatTurn turn : turns) {
                if ("user".equalsIgnoreCase(turn.role())) {
                    history.logHistoricalUserMessage(turn.content(), turn.timestamp());
                } else if ("assistant".equalsIgnoreCase(turn.role())) {
                    history.logHistoricalAssistantMessage(turn.content(), turn.timestamp());
                }
            }
        } finally {
            history.close();
        }
        if (!KompileTranscriptFormat.carriesOver(transcript, source, nativeId))
            throw new IOException(failure + "the transcript " + transcript + " could not be written");
        pin(nativeSessions, session, folder, framework, nativeId, history.readTurns().size());
        return true;
    }

    /**
     * The chat's turns a resumed session has not seen: every turn after the last one it answered. A
     * record from before turns were counted catches up with the whole transcript once it was switched
     * back to, and with nothing otherwise.
     */
    private List<ChatHistory.Turn> missedTurns(String session, Path cwd, String framework) throws IOException {
        var saved = record(nativeSessions, session, cwd, framework);
        if (saved == null || !ChatHistory.exists(session)) return List.of();
        List<ChatHistory.Turn> turns = new ChatHistory(session).readTurns();
        int seen = saved.has("turnsSeen") ? saved.path("turnsSeen").asInt()
                : saved.path("fresh").asBoolean(false) ? 0 : turns.size();
        return seen >= turns.size() ? List.of() : List.copyOf(turns.subList(Math.max(0, seen), turns.size()));
    }

    static String withMissedTurns(List<ChatHistory.Turn> missed, String prompt) {
        if (missed.isEmpty()) return prompt;
        StringBuilder text = new StringBuilder("This chat continued with another vendor since your last reply. "
                + "These turns are part of our conversation:\n\n");
        for (ChatHistory.Turn turn : missed) {
            text.append("assistant".equalsIgnoreCase(turn.role()) ? "Assistant" : "User").append(":\n")
                    .append(turn.content()).append("\n\n");
        }
        return text.append("My message now:\n").append(prompt).toString();
    }

    /**
     * Records how many of the chat's turns the framework's session holds after a turn it answered. A
     * failure only means the next catch-up repeats turns, so it warns instead of failing the answered turn.
     */
    private void markTurnsSeen(String session, Path cwd, String framework, int turns, PrintStream err) {
        try {
            var saved = record(nativeSessions, session, cwd, framework);
            String id = saved == null ? "" : saved.path("nativeSessionId").asText();
            if (!id.isBlank()) saveNativeId(session, cwd, framework, id, turns);
        } catch (IOException e) {
            err.println("Warning: could not record which turns " + framework + " has seen: " + e.getMessage());
        }
    }

    private static void writeAnswer(HeadlessAgentRunner.Options opts, PrintStream out, String answer) throws IOException {
        if (opts.outputMode() != HeadlessAgentRunner.OutputMode.JSON
                && opts.outputMode() != HeadlessAgentRunner.OutputMode.QUIET) out.println(answer);
        if (opts.outputLastMessage() != null) Files.writeString(opts.outputLastMessage(), answer, StandardCharsets.UTF_8);
    }

    /** Native config/menu operations must not invoke the standard provider model resolver. */
    static WebCommandResolver.Resolution resolveCommand(HeadlessAgentRunner.Options opts, ChatConfig config, Path cwd,
                                                        Function<ChatConfig, ModelDiscovery.Result> modelDiscovery)
            throws IOException {
        return resolveCommand(opts, config, cwd, modelDiscovery, defaultNativeSessions());
    }

    static WebCommandResolver.Resolution resolveCommand(HeadlessAgentRunner.Options opts, ChatConfig config, Path cwd,
                                                        Function<ChatConfig, ModelDiscovery.Result> modelDiscovery,
                                                        Path nativeSessions)
            throws IOException {
        WebChatInput input = opts.webInput();
        if (input == null) return null;
        String raw = input.rawInput().strip();
        if (input.configQuery() || raw.equals("/model") || raw.startsWith("/model ")) {
            String requested = raw.startsWith("/model ") ? raw.substring(7).strip() : "";
            String command = input.configQuery() ? "/config" : "/model";
            // Frameworks and standard vendors are both vendors: "<vendor>:<model>" switches the chat onto
            // either, a bare vendor (or modelVendor) browses its live list, a bare model stays on this framework.
            String agent = config.getPassthroughAgent();
            ChatConfig standard = standardBase(cwd);
            int separator = requested.indexOf(':');
            String vendor;
            String selected;
            if (separator > 0) {
                vendor = requested.substring(0, separator).strip();
                selected = requested.substring(separator + 1).strip();
            } else if (requested.isEmpty()) {
                vendor = input.modelVendor() == null || input.modelVendor().isBlank() ? agent : input.modelVendor().strip();
                selected = "";
            } else if (WebModelCatalog.webFramework(requested) || WebModelCatalog.canonicalVendor(standard, requested) != null) {
                vendor = requested;
                selected = "";
            } else {
                vendor = agent;
                selected = requested;
            }
            WebCommandResolver.Resolution resolution;
            // One live listing per route per request: the config snapshot's thinking section reuses the model's.
            Map<String, ModelDiscovery.Result> listings = new HashMap<>();
            Function<ChatConfig, ModelDiscovery.Result> discover = route -> listings.computeIfAbsent(
                    route.getChatMode() + "\n" + route.getPassthroughAgent() + "\n" + route.getProvider(),
                    key -> modelDiscovery.apply(route));
            // A key shared by a framework and a standard vendor (opencode) means the kind this chat runs now.
            if (vendor.equals(agent) || ChatConfig.getPassthroughAgents().containsKey(vendor)) {
                resolution = frameworkModel(command, config, opts.sessionId(), cwd, vendor, selected, discover,
                        nativeSessions, new ChatSessionStateStore());
            } else if (WebModelCatalog.canonicalVendor(standard, vendor) == null) {
                return unsupported("/model", "'" + vendor + "' is not a vendor or native framework this chat can switch to");
            } else if (!selected.isEmpty()) {
                // Leaving the framework: Kompile's own harness carries the chat's transcript to the vendor.
                return WebCommandResolver.switchToStandardVendor("/model", standard, vendor, selected, opts.sessionId(), cwd);
            } else {
                ObjectNode data = WebCommandResolver.standardVendorModels(standard, vendor);
                if (data == null) return new WebCommandResolver.Resolution(WebCommandResolver.Status.INVALID, command,
                        "Vendor '" + vendor + "' has no configured provider route. Run /setup in the interactive CLI.", null);
                // The chat's own route stays current; the browsed vendor's models are offered for a switch.
                data.putNull("currentModel");
                nativeRoute(data, config);
                WebModelCatalog.putVendors(data, config);
                resolution = new WebCommandResolver.Resolution(WebCommandResolver.Status.COMPLETED, command,
                        "Models for vendor '" + vendor + "': select with /model " + vendor + ":<id>.", null, data);
            }
            if (!input.configQuery() || !resolution.isCommandOutcome() || resolution.exitCode() != 0) return resolution;
            ObjectNode payload = JsonUtils.standardMapper().createObjectNode();
            payload.put("menu", "config").put("available", true).put("sessionId", opts.sessionId());
            payload.set("model", resolution.data());
            payload.set("thinking", nativeThinking(config, discover.apply(config)));
            return new WebCommandResolver.Resolution(WebCommandResolver.Status.COMPLETED, "/config",
                    resolution.text(), null, payload);
        }
        if (raw.equals("/thinking") || raw.startsWith("/thinking ")) {
            String requested = raw.substring("/thinking".length()).strip();
            ModelDiscovery.Result discovery = modelDiscovery.apply(config);
            ObjectNode data = nativeThinking(config, discovery);
            if (!requested.isEmpty() && !"status".equalsIgnoreCase(requested)) {
                String value = "default".equalsIgnoreCase(requested) ? "" : requested;
                String canonical = value.isEmpty() ? "" : nativeThinkingVariants(config, discovery).stream()
                        .map(LiveModelDiscovery.Variant::value).filter(value::equalsIgnoreCase).findFirst().orElse(null);
                if (canonical == null)
                    return new WebCommandResolver.Resolution(WebCommandResolver.Status.INVALID, "/thinking", "'"
                            + requested + "' is not an effort level " + config.getPassthroughAgent() + " offers for "
                            + (config.getModel() == null ? "its default model" : config.getModel()) + "; no change was made", null);
                config.setThinking(canonical.isEmpty() ? null : canonical);
                config.bindSession(opts.sessionId());
                data = nativeThinking(config, discovery);
                data.putObject("state").put("sessionId", opts.sessionId()).put("thinking", canonical);
            }
            return new WebCommandResolver.Resolution(WebCommandResolver.Status.INTERACTION_REQUIRED, "/thinking",
                    "Thinking/effort: " + (config.getThinking() == null ? "framework default" : config.getThinking()), null, data);
        }
        String slashName = raw.startsWith("/") ? raw.substring(1).split("\\s+", 2)[0].toLowerCase(Locale.ROOT) : "";
        // Session-keyed reports and broadcasts read the same stores whichever harness ran the chat.
        if (raw.startsWith("/") && !raw.equals("/help") && !raw.equals("/skills")
                && !raw.startsWith("/insights") && !raw.startsWith("/process")
                && !ChatCommandCatalog.answersInPassthrough(slashName))
            return unsupported(raw.split("\\s+", 2)[0], "This command requires the standard harness or terminal, not native web passthrough");
        if (input.workflowApprove() != null)
            return unsupported("/workflow", "Workflow controls are unsupported for native web passthrough");
        // The native agent is no Kompile agent: reports read as the default local agent, which only reads.
        String principalAgent = ChatCommandCatalog.answersInPassthrough(slashName) ? null : config.getPassthroughAgent();
        return WebCommandResolver.resolve(input, cwd,
                new WebCommandResolver.RunPermissions(principalAgent, null, opts.autoApproveTools()));
    }

    /**
     * Model-section payload for a passthrough chat's config snapshot: either the chat's own framework,
     * another browsed framework, or a browsed standard vendor (keeping the chat's own framework current).
     */
    static ObjectNode configModelSection(ChatConfig config, String sessionId, Path cwd,
                                         String modelVendor, ModelDiscovery.Result discovery) {
        String agent = config.getPassthroughAgent();
        String target = modelVendor == null || modelVendor.isBlank() ? agent : modelVendor.trim();
        if (target != null && (target.equals(agent) || ChatConfig.getPassthroughAgents().containsKey(target))) {
            boolean own = target.equals(agent);
            WebCommandResolver.Resolution resolved = frameworkModel("/config",
                    own ? config : config.copy(), sessionId, cwd, target, "",
                    own ? route -> discovery : WebModelCatalog::discover);
            if (resolved.data() instanceof ObjectNode menu) return menu;
        } else if (target != null && !target.isBlank()) {
            ChatConfig standard = standardBase(cwd);
            String canonical = WebModelCatalog.canonicalVendor(standard, target);
            if (canonical != null) {
                ObjectNode data = WebCommandResolver.standardVendorModels(standard, canonical);
                if (data != null) {
                    data.putNull("currentModel");
                    nativeRoute(data, config);
                    WebModelCatalog.putVendors(data, config);
                    return data;
                }
            }
        }
        return (ObjectNode) frameworkModel("/config", config, sessionId, cwd, agent, "", route -> discovery).data();
    }

    /** The framework's effort levels for the selected model, from its live model metadata, like the new-chat wizard. */
    static ObjectNode nativeThinking(ChatConfig config, ModelDiscovery.Result discovery) {
        String agent = config.getPassthroughAgent();
        List<LiveModelDiscovery.Variant> variants = nativeThinkingVariants(config, discovery);
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "thinking");
        data.put("currentThinking", config.getThinking() == null ? "" : config.getThinking());
        data.put("provider", agent);
        data.put("model", config.getModel() == null ? "" : config.getModel());
        data.put("supported", !variants.isEmpty());
        ArrayNode options = data.putArray("thinkingOptions");
        if (!variants.isEmpty()) options.addObject().put("value", "").put("label", "framework default");
        for (LiveModelDiscovery.Variant variant : variants)
            options.addObject().put("value", variant.value()).put("label", variant.label());
        if (variants.isEmpty()) data.put("note", !SetupWizard.supportsPassthroughThinking(agent, config.isPassthroughManaged())
                ? agent + " does not take an effort level in this launch mode."
                : config.getModel() == null ? "Choose a model to see its effort levels."
                : discovery != null && discovery.status() != ModelDiscovery.Status.SUCCESS && !discovery.message().isBlank()
                ? "Effort levels are unavailable: " + discovery.message()
                : agent + " lists no effort levels for " + config.getModel() + ".");
        return data;
    }

    private static List<LiveModelDiscovery.Variant> nativeThinkingVariants(ChatConfig config, ModelDiscovery.Result discovery) {
        if (discovery == null || config.getModel() == null
                || !SetupWizard.supportsPassthroughThinking(config.getPassthroughAgent(), config.isPassthroughManaged()))
            return List.of();
        return discovery.models().stream().filter(model -> model.id().equalsIgnoreCase(config.getModel())).findFirst()
                .map(LiveModelDiscovery.Model::thinkingVariants).orElse(List.of());
    }

    private static WebCommandResolver.Resolution unsupported(String command, String message) {
        return new WebCommandResolver.Resolution(WebCommandResolver.Status.NOT_YET_SUPPORTED, command, message, null);
    }

    /**
     * A native framework's live models, browsed or selected from any chat. Selecting a model of another
     * framework moves the chat onto it — from a framework or from a standard vendor — and its next turn
     * starts that framework's own session holding the chat's transcript.
     */
    public static WebCommandResolver.Resolution frameworkModel(String command, ChatConfig config, String sessionId,
                                                               Path cwd, String target, String selected,
                                                               Function<ChatConfig, ModelDiscovery.Result> modelDiscovery) {
        return frameworkModel(command, config, sessionId, cwd, target, selected, modelDiscovery, new ChatSessionStateStore());
    }

    static WebCommandResolver.Resolution frameworkModel(String command, ChatConfig config, String sessionId, Path cwd,
                                                        String target, String selected,
                                                        Function<ChatConfig, ModelDiscovery.Result> modelDiscovery,
                                                        ChatSessionStateStore store) {
        return frameworkModel(command, config, sessionId, cwd, target, selected, modelDiscovery,
                defaultNativeSessions(), store);
    }

    static WebCommandResolver.Resolution frameworkModel(String command, ChatConfig config, String sessionId, Path cwd,
                                                        String target, String selected,
                                                        Function<ChatConfig, ModelDiscovery.Result> modelDiscovery,
                                                        Path nativeSessions, ChatSessionStateStore store) {
        boolean nativeRoute = "passthrough".equals(config.getChatMode());
        String agent = nativeRoute ? config.getPassthroughAgent() : null;
        boolean switching = !target.equals(agent);
        if (switching && !WebModelCatalog.webFramework(target))
            return unsupported("/model", "'" + target + "' is not a native framework that runs in the browser");
        ChatConfig listing = config;
        if (switching) {
            listing = config.copy();
            onFramework(listing, target);
            listing.setModel(null);
        }
        // The framework's live list, decided exactly like the terminal /model picker.
        ModelDiscovery.Result discovery = modelDiscovery.apply(listing);
        ModelCatalogSelection.CatalogList catalog = ModelCatalogSelection.listForPicker(discovery, target);
        List<String> listed = catalog.models();
        if (!selected.isEmpty()) {
            if (ModelCatalogSelection.decisionFor(discovery, target, selected)
                    == ModelCatalogSelection.SelectionDecision.UNKNOWN)
                return unsupported("/model", "'" + selected + "' is not in " + target
                        + "'s live model list or the last known good catalog; choose a listed model");
            if (sessionId == null || sessionId.isBlank())
                return new WebCommandResolver.Resolution(WebCommandResolver.Status.INVALID, command,
                        "Choose a chat to switch; no state was changed.", null);
            try {
                // Always a fresh session on switching in: the hand-off seeds it with the whole transcript,
                // including turns other vendors ran since this framework last had the chat.
                if (switching) startFreshNativeSession(nativeSessions, sessionId, cwd, target);
                ChatConfig chosen = switching ? listing : config;
                chosen.setModel(listed.stream().filter(id -> id.equalsIgnoreCase(selected)).findFirst().orElse(selected));
                // An effort level the newly selected model does not offer is dropped, as the terminal picker does.
                if (chosen.getThinking() != null && nativeThinkingVariants(chosen, discovery).stream()
                        .noneMatch(variant -> variant.value().equals(chosen.getThinking()))) chosen.setThinking(null);
                chosen.bindSession(sessionId);
                if (switching) onFramework(config, target);
                config.setModel(chosen.getModel());
                config.setThinking(chosen.getThinking());
            } catch (IOException | RuntimeException e) {
                return new WebCommandResolver.Resolution(WebCommandResolver.Status.INVALID, command,
                        "Could not switch this chat to " + target + ": " + e.getMessage(), null);
            }
            // A standard route's web model override belonged to the vendor this chat left.
            if (!nativeRoute && !store.clearRoute(sessionId, cwd).applied())
                return new WebCommandResolver.Resolution(WebCommandResolver.Status.INVALID, command, "Switched to "
                        + target + ", but an earlier web model override could not be cleared while the session "
                        + "state is locked; switch again.", null);
            listing = config;
        }
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "model");
        data.put("currentModel", listing == config ? config.getModel() : null);
        data.put("provider", target);
        if (listing != config) data.put("vendor", target);
        // The chat's own route, not the browsed vendor's, decides what the rest of the dialog offers.
        if ("passthrough".equals(config.getChatMode())) nativeRoute(data, config);
        WebModelCatalog.putVendors(data, config);
        ArrayNode models = data.putArray("models");
        for (String id : listed) {
            ObjectNode entry = models.addObject().put("id", id);
            if (listing == config && id.equals(config.getModel())) entry.put("current", true);
        }
        data.put("liveListingAvailable", !catalog.fromFallback() && !listed.isEmpty());
        String note = !catalog.banner().isBlank() ? catalog.banner()
                : listed.isEmpty() && discovery != null ? discovery.message() : null;
        if (note != null && !note.isBlank()) data.put("note", note);
        if (!selected.isEmpty()) data.putObject("state").put("sessionId", sessionId)
                .put("framework", config.getPassthroughAgent()).put("model", config.getModel());
        return new WebCommandResolver.Resolution(WebCommandResolver.Status.COMPLETED, command,
                selected.isEmpty() ? "Models for " + target + ": select with /model " + target + ":<id>."
                        : "Native model: " + target + " / " + config.getModel(), null, data);
    }

    private static void nativeRoute(ObjectNode data, ChatConfig config) {
        data.put("mode", "passthrough");
        data.put("framework", config.getPassthroughAgent());
        data.put("nativeModelSelection", true);
        data.put("liveControls", false);
        data.put("interactiveInput", false);
    }

    /** Puts a chat config onto a framework's managed one-turn route; the effort level is the framework's own. */
    private static void onFramework(ChatConfig config, String framework) {
        config.setChatMode("passthrough");
        config.setPassthroughManaged(true);
        config.setPassthroughAgent(framework);
        config.setThinking(null);
    }

    /** The folder's standard settings a switch onto a standard vendor builds from, whatever route the chat runs. */
    private static ChatConfig standardBase(Path cwd) {
        ChatConfig folder = ChatConfig.loadOrFromEnv(cwd);
        ChatConfig base = folder == null ? new ChatConfig() : folder.copy();
        base.setChatMode("standard");
        return base;
    }

    private static Path defaultNativeSessions() {
        return KompileHome.homeDirectory().toPath().resolve("conversations/native-sessions");
    }

    private static Path hashed(Path directory, String key) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return directory.resolve(HexFormat.of().formatHex(hash) + ".json");
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /**
     * This chat's record for one framework, or null when that framework has none yet. Records are kept per
     * framework, so switching a chat's framework never touches another framework's session; a record from
     * before that (one per chat) still answers for the framework it names.
     */
    private static com.fasterxml.jackson.databind.JsonNode record(Path directory, String session, Path cwd,
                                                                  String framework) throws IOException {
        Path path = hashed(directory, session + "\n" + framework);
        boolean perChat = !Files.isRegularFile(path);
        if (perChat) path = hashed(directory, session);
        if (!Files.isRegularFile(path)) return null;
        var saved = JsonUtils.standardMapper().readTree(Files.readString(path));
        if (perChat && !framework.equals(saved.path("framework").asText())) return null;
        if (!session.equals(saved.path("session").asText())
                || !cwd.toRealPath().toString().equals(saved.path("folder").asText())
                || !framework.equals(saved.path("framework").asText()))
            throw new IOException("Native session belongs to a different folder or framework");
        return saved;
    }

    /** {@code turnsSeen} is how many of the chat's turns that session holds; negative when unknown. */
    private static void write(Path directory, String session, Path cwd, String framework, String id,
                              int turnsSeen) throws IOException {
        Files.createDirectories(directory);
        ObjectNode saved = JsonUtils.standardMapper().createObjectNode();
        saved.put("version", 2).put("session", session).put("folder", cwd.toRealPath().toString())
                .put("framework", framework).put("nativeSessionId", id);
        // A switched-in framework has no session of its own yet; its first turn starts one.
        if (id.isEmpty()) saved.put("fresh", true);
        if (turnsSeen >= 0) saved.put("turnsSeen", turnsSeen);
        Path temporary = Files.createTempFile(directory, "native-", ".tmp");
        try {
            Files.writeString(temporary, saved.toString(), StandardCharsets.UTF_8);
            Files.move(temporary, hashed(directory, session + "\n" + framework),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    /**
     * A chat switched to {@code framework}: its next turn starts a new native session for that framework,
     * seeded with the chat's whole transcript. A session the framework had earlier in this chat is not
     * resumed — it would miss every turn other vendors ran since.
     */
    public static void startFreshNativeSession(String session, Path cwd, String framework) throws IOException {
        startFreshNativeSession(defaultNativeSessions(), session, cwd, framework);
    }

    static void startFreshNativeSession(Path directory, String session, Path cwd, String framework) throws IOException {
        if (session == null || session.isBlank()) throw new IOException("Choose a chat to switch");
        // Refuses a record that belongs to another folder. An imported chat's source session is resumed
        // rather than replaced, so how far it has seen the chat is kept for its catch-up.
        var existing = record(directory, session, cwd, framework);
        write(directory, session, cwd, framework, "", turnsSeen(existing));
    }

    private static int turnsSeen(com.fasterxml.jackson.databind.JsonNode saved) {
        return saved != null && saved.has("turnsSeen") ? saved.path("turnsSeen").asInt() : -1;
    }

    /** Null when the framework was switched in and has not started its session yet. */
    String loadNativeId(String session, Path cwd, String framework) throws IOException {
        var saved = record(nativeSessions, session, cwd, framework);
        if (saved == null) throw new IOException("No native session id recorded for resume; refusing to start a fresh native session");
        String id = saved.path("nativeSessionId").asText();
        if (id.isBlank() && saved.path("fresh").asBoolean(false)) return null;
        if (id.isBlank()) throw new IOException("Recorded native session id is empty; refusing a fresh session");
        return id;
    }

    void saveNativeId(String session, Path cwd, String framework, String id) throws IOException {
        saveNativeId(session, cwd, framework, id, -1);
    }

    /** {@code turnsSeen} negative keeps what the record already counted. */
    private void saveNativeId(String session, Path cwd, String framework, String id, int turnsSeen) throws IOException {
        pin(nativeSessions, session, cwd, framework, id, turnsSeen);
    }

    private static void pin(Path directory, String session, Path cwd, String framework, String id,
                            int turnsSeen) throws IOException {
        if (id == null || id.isBlank()) throw new IOException("Native session id is empty");
        var existing = record(directory, session, cwd, framework);
        String pinned = existing == null ? "" : existing.path("nativeSessionId").asText();
        if (!pinned.isBlank() && !pinned.equals(id))
            throw new IOException("Refusing to replace the pinned native session id");
        write(directory, session, cwd, framework, id, turnsSeen >= 0 ? turnsSeen : turnsSeen(existing));
    }

    private static final class NativeFailure extends RuntimeException {
        final int exit;
        NativeFailure(int exit, String message) { super(message); this.exit = exit; }
    }
}
