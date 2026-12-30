/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.channel.runtime;

import ai.kompile.channel.api.ChannelType;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.CliLiveEventLog;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
import ai.kompile.cli.common.kourier.KourierModels;
import ai.kompile.cli.common.kourier.KourierScheduleStore;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.web.WebHarnessUrlBuilder;
import ai.kompile.gateway.core.gateway.channel.ChannelAdapter;
import ai.kompile.kclaw.task.KompileCliRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JDK, non-blocking, per-session serialized channel turn executor backed by
 * {@link KompileCliRunner} ({@code kompile exec --json}).
 *
 * <p>Supports per-connection workspace directories, {@link InstanceRegistry} harness instance
 * attachment, and built-in in-channel harness control commands ({@code /help}, {@code /status},
 * {@code /new}, {@code /agent}, {@code /model}, {@code /cd}, {@code /instances}, {@code /use})
 * identically across Discord, WhatsApp, Slack, Telegram, and Email.</p>
 */
@Slf4j
public final class HarnessChannelExecutor implements AutoCloseable {

    public static final long DEFAULT_TYPING_INTERVAL_MS = 6_000L;

    private static final Pattern KOURIER_SESSION_REF =
            Pattern.compile("\\b(kourier-ksc-[0-9a-f]{8})\\b", Pattern.CASE_INSENSITIVE);

    private record KourierReplyTarget(
            String sessionId,
            String title,
            File workingDirectory,
            String agent,
            String model) {}

    @FunctionalInterface
    public interface TurnRunner {
        KompileCliRunner.Result run(String prompt, KompileCliRunner.RunOptions options);
    }

    /** Metadata returned immediately when a persistent running Web Harness chat turn is launched. */
    public record PersistentChatLaunch(
            String runId,
            String sessionId,
            File workingDirectory,
            String chatUrl) {}

    /**
     * Optional launcher backed by the running Web Harness ({@code ChatHarnessClient}) so channel
     * messages start a live, persistent, reconnectable chat (no timeout) instead of a throwaway
     * {@code kompile exec} subprocess.
     */
    @FunctionalInterface
    public interface PersistentChatLauncher {
        PersistentChatLaunch launch(
                String sessionId,
                String title,
                String prompt,
                String agentName,
                String model,
                File workingDirectory,
                Consumer<KompileCliRunner.Result> onComplete) throws Exception;
    }

    private static final class ConversationState {
        volatile String agentOverride;
        volatile String modelOverride;
        volatile File workingDirectoryOverride;
        volatile String instanceNameOverride;
        volatile String attachedSessionId;
        volatile int sessionEpoch = 0;
        volatile String userSessionId;
    }

    /** Serializable snapshot persisted to {@code <dataDir>/kclaw/harness-channel-sessions.json}. */
    private record PersistedState(
            List<String> activeCliSessions,
            Map<String, PersistedConversation> conversations) {}

    private record PersistedConversation(
            String agentOverride,
            String modelOverride,
            String workingDirectoryOverride,
            String instanceNameOverride,
            String attachedSessionId,
            int sessionEpoch,
            String userSessionId) {}

    private final TurnRunner turnRunner;
    private volatile PersistentChatLauncher persistentChatLauncher;
    private final BooleanSupplier availability;
    private final File defaultWorkingDirectory;
    private final Supplier<List<InstanceInfo>> instanceProvider;
    private final Path stateFile;
    private final Path conversationsDir;
    private final long typingIntervalMs;
    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final Object persistLock = new Object();
    private final ExecutorService executor;
    private final ScheduledExecutorService typingScheduler;
    private final ConcurrentHashMap<String, CompletableFuture<Void>> sessionChains =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConversationState> conversationStates =
            new ConcurrentHashMap<>();
    private final Set<String> activeCliSessions = ConcurrentHashMap.newKeySet();

    public HarnessChannelExecutor(KompileCliRunner runner, File defaultWorkingDirectory) {
        this(runner, defaultWorkingDirectory, null);
    }

    public HarnessChannelExecutor(KompileCliRunner runner, File defaultWorkingDirectory, Path stateFile) {
        this(runner::runWithOptions, runner::isAvailable, defaultWorkingDirectory,
                HarnessChannelExecutor::loadLiveInstances, stateFile, DEFAULT_TYPING_INTERVAL_MS);
    }

    public HarnessChannelExecutor(
            TurnRunner turnRunner,
            BooleanSupplier availability,
            File defaultWorkingDirectory) {
        this(turnRunner, availability, defaultWorkingDirectory,
                HarnessChannelExecutor::loadLiveInstances, null, DEFAULT_TYPING_INTERVAL_MS);
    }

    public HarnessChannelExecutor(
            TurnRunner turnRunner,
            BooleanSupplier availability,
            File defaultWorkingDirectory,
            Supplier<List<InstanceInfo>> instanceProvider) {
        this(turnRunner, availability, defaultWorkingDirectory,
                instanceProvider, null, DEFAULT_TYPING_INTERVAL_MS);
    }

    public HarnessChannelExecutor(
            TurnRunner turnRunner,
            BooleanSupplier availability,
            File defaultWorkingDirectory,
            Supplier<List<InstanceInfo>> instanceProvider,
            Path stateFile,
            long typingIntervalMs) {
        this(turnRunner, availability, defaultWorkingDirectory, instanceProvider,
                stateFile, deriveConversationsDir(stateFile), typingIntervalMs);
    }

    public HarnessChannelExecutor(
            TurnRunner turnRunner,
            BooleanSupplier availability,
            File defaultWorkingDirectory,
            Supplier<List<InstanceInfo>> instanceProvider,
            Path stateFile,
            Path conversationsDir,
            long typingIntervalMs) {
        this.turnRunner = turnRunner;
        this.availability = availability;
        this.defaultWorkingDirectory = defaultWorkingDirectory;
        this.instanceProvider = instanceProvider != null
                ? instanceProvider
                : HarnessChannelExecutor::loadLiveInstances;
        this.stateFile = stateFile;
        this.conversationsDir = conversationsDir != null
                ? conversationsDir.toAbsolutePath().normalize()
                : SessionChannelInbox.defaultConversationsDir();
        this.typingIntervalMs = Math.max(0L, typingIntervalMs);
        AtomicInteger ids = new AtomicInteger(1);
        this.executor = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "harness-channel-turn-" + ids.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.typingScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "harness-channel-typing");
            t.setDaemon(true);
            return t;
        });
        loadPersistedState();
    }

    private static Path deriveConversationsDir(Path stateFile) {
        if (stateFile != null) {
            Path kclawDir = stateFile.toAbsolutePath().normalize().getParent();
            if (kclawDir != null && "kclaw".equals(kclawDir.getFileName().toString())
                    && kclawDir.getParent() != null) {
                return kclawDir.getParent().resolve("conversations");
            }
        }
        return SessionChannelInbox.defaultConversationsDir();
    }

    public boolean isAvailable() {
        return persistentChatLauncher != null || availability.getAsBoolean();
    }

    public void setPersistentChatLauncher(PersistentChatLauncher persistentChatLauncher) {
        this.persistentChatLauncher = persistentChatLauncher;
    }

    public CompletableFuture<Void> dispatch(
            String connectionName,
            String agentId,
            String model,
            ChannelAdapter.IncomingMessage message,
            ChannelAdapter.MessageResponder responder) {
        return dispatch(connectionName, agentId, model, null, null, null, message, responder);
    }

    public CompletableFuture<Void> dispatch(
            String connectionName,
            String agentId,
            String model,
            String configuredWorkingDirectory,
            String configuredHarnessInstance,
            ChannelAdapter.IncomingMessage message,
            ChannelAdapter.MessageResponder responder) {
        return dispatch(connectionName, agentId, model, configuredWorkingDirectory,
                configuredHarnessInstance, null, message, responder);
    }

    public CompletableFuture<Void> dispatch(
            String connectionName,
            String agentId,
            String model,
            String configuredWorkingDirectory,
            String configuredHarnessInstance,
            String configuredSessionId,
            ChannelAdapter.IncomingMessage message,
            ChannelAdapter.MessageResponder responder) {
        return dispatch(connectionName, agentId, model, configuredWorkingDirectory,
                configuredHarnessInstance, configuredSessionId,
                ChannelType.RESPOND, List.of(), message, responder);
    }

    public CompletableFuture<Void> dispatch(
            String connectionName,
            String agentId,
            String model,
            String configuredWorkingDirectory,
            String configuredHarnessInstance,
            String configuredSessionId,
            ChannelType channelType,
            List<String> sessionUserNames,
            ChannelAdapter.IncomingMessage message,
            ChannelAdapter.MessageResponder responder) {
        ChannelType effectiveType = channelType == null ? ChannelType.RESPOND : channelType;
        KourierReplyTarget kourierTarget = resolveKourierReplyTarget(message);
        String resolvedUserLabel = effectiveType == ChannelType.USER_SESSIONS
                ? ChannelUserSessionResolver.resolveUserLabel(message, sessionUserNames)
                : null;
        String sessionKey;
        if (kourierTarget != null) {
            String conn = connectionName == null ? "channel" : connectionName.trim().toLowerCase(Locale.ROOT);
            sessionKey = conn + ":kourier:" + kourierTarget.sessionId();
        } else {
            sessionKey = resolvedUserLabel != null
                    ? ChannelUserSessionResolver.buildUserSessionKey(connectionName, resolvedUserLabel)
                    : buildSessionKey(connectionName, message);
        }
        return sessionChains.compute(sessionKey, (key, previous) -> {
            CompletableFuture<Void> base = previous == null
                    ? CompletableFuture.completedFuture(null)
                    : previous.exceptionally(ignored -> null);
            CompletableFuture<Void> next = base.thenRunAsync(
                    () -> runTurn(connectionName, sessionKey, agentId, model,
                            configuredWorkingDirectory, configuredHarnessInstance, configuredSessionId,
                            effectiveType, resolvedUserLabel, kourierTarget, message, responder),
                    executor);
            next.whenComplete((ignored, err) -> sessionChains.remove(key, next));
            return next;
        });
    }

    private void runTurn(
            String connectionName,
            String sessionKey,
            String defaultAgentId,
            String defaultModel,
            String configuredWorkingDirectory,
            String configuredHarnessInstance,
            String configuredSessionId,
            ChannelType channelType,
            String resolvedUserLabel,
            KourierReplyTarget kourierTarget,
            ChannelAdapter.IncomingMessage message,
            ChannelAdapter.MessageResponder responder) {
        try {
            ConversationState state = conversationStates.computeIfAbsent(sessionKey, ignored -> new ConversationState());
            String rawPrompt = message.content() == null ? "" : message.content();
            String commandCandidate = extractCommandCandidate(rawPrompt);
            if (commandCandidate != null) {
                String commandReply = handleCommand(
                        commandCandidate, connectionName, sessionKey, state,
                        defaultAgentId, defaultModel, configuredWorkingDirectory,
                        configuredHarnessInstance, configuredSessionId,
                        channelType, resolvedUserLabel);
                if (commandReply != null) {
                    responder.reply(ChannelAdapter.OutgoingMessage.reply(commandReply, message.messageId()));
                    return;
                }
            }

            safeTyping(responder);
            String effectiveAgent = state.agentOverride != null
                    ? state.agentOverride
                    : (kourierTarget != null && kourierTarget.agent() != null && !kourierTarget.agent().isBlank()
                            ? kourierTarget.agent()
                            : defaultAgentId);
            String effectiveModel = state.modelOverride != null
                    ? state.modelOverride
                    : (kourierTarget != null && kourierTarget.model() != null && !kourierTarget.model().isBlank()
                            ? kourierTarget.model()
                            : defaultModel);
            String attachedSession = kourierTarget != null
                    ? kourierTarget.sessionId()
                    : resolveAttachedSession(state, configuredSessionId, configuredHarnessInstance);
            File effectiveDir = (kourierTarget != null
                    && (state.workingDirectoryOverride == null || !state.workingDirectoryOverride.isDirectory())
                    && kourierTarget.workingDirectory() != null)
                    ? kourierTarget.workingDirectory()
                    : resolveWorkingDirectory(state, configuredWorkingDirectory, configuredHarnessInstance);
            boolean userManagedSession = channelType == ChannelType.USER_SESSIONS
                    && resolvedUserLabel != null
                    && attachedSession == null;
            String cliSessionId;
            boolean resume;
            if (attachedSession != null) {
                cliSessionId = attachedSession;
                resume = true;
            } else if (userManagedSession) {
                cliSessionId = resolveOrProvisionUserSession(state, connectionName, resolvedUserLabel);
                resume = activeCliSessions.contains(cliSessionId)
                        || ChannelUserSessionResolver.transcriptExists(conversationsDir, cliSessionId);
            } else {
                cliSessionId = toCliSessionId(sessionKey, state.sessionEpoch);
                resume = activeCliSessions.contains(cliSessionId);
            }

            String prompt = rawPrompt.length() > 16_000 ? rawPrompt.substring(0, 16_000) : rawPrompt;
            String sender = message.userName() != null && !message.userName().isBlank()
                    ? message.userName()
                    : message.userId();
            String sourceLabel = connectionName + (sender == null || sender.isBlank() ? "" : ":" + sender);
            String attributedPrompt = "[" + sourceLabel + "] " + prompt;
            String chatTitle = resolveChatTitle(kourierTarget, message, connectionName, sender, cliSessionId);
            boolean harnessSession = attachedSession != null || userManagedSession;
            PersistentChatLauncher launcher = this.persistentChatLauncher;

            if (harnessSession && SessionChannelInbox.isLiveListener(conversationsDir, cliSessionId)) {
                log.info("Channel '{}' routing message to LIVE interactive chat session {}",
                        connectionName, cliSessionId);
                String liveUrl = launcher != null
                        ? buildPersistentChatUrl(cliSessionId, effectiveDir, chatTitle)
                        : null;
                if (liveUrl != null) {
                    responder.reply(ChannelAdapter.OutgoingMessage.reply(
                            formatPersistentChatStartedReply(cliSessionId, effectiveDir, liveUrl, chatTitle),
                            message.messageId()));
                }
                SessionChannelInbox.Response liveReply = SessionChannelInbox.submitAndAwait(
                        conversationsDir, cliSessionId, sourceLabel, prompt, Duration.ZERO);
                if (liveReply != null) {
                    deliverTurnResult(
                            new KompileCliRunner.Result(liveReply.success(), liveReply.output(), liveReply.error()),
                            attachedSession, cliSessionId, liveUrl, message, responder);
                    return;
                }
                log.info("Channel '{}' live listener gone for session {}; starting persistent chat turn",
                        connectionName, cliSessionId);
            }

            if (launcher != null) {
                log.info("Channel '{}' starting RUNNING PERSISTENT chat for session {} (dir={})",
                        connectionName, cliSessionId, effectiveDir);
                final java.util.concurrent.atomic.AtomicReference<PersistentChatLaunch> launchRef =
                        new java.util.concurrent.atomic.AtomicReference<>();
                final String targetSessionId = cliSessionId;
                final File targetDir = effectiveDir;
                PersistentChatLaunch launch = launcher.launch(
                        cliSessionId,
                        chatTitle,
                        harnessSession ? attributedPrompt : prompt,
                        effectiveAgent,
                        effectiveModel,
                        effectiveDir,
                        completion -> {
                            PersistentChatLaunch info = launchRef.get();
                            String url = info != null && info.chatUrl() != null
                                    ? info.chatUrl()
                                    : buildPersistentChatUrl(targetSessionId, targetDir, chatTitle);
                            try {
                                deliverTurnResult(completion, attachedSession, targetSessionId, url, message, responder);
                            } catch (Exception callbackErr) {
                                log.warn("Failed to deliver persistent chat completion for session {}: {}",
                                        targetSessionId, callbackErr.getMessage());
                            }
                        });
                launchRef.set(launch);
                if (attachedSession == null && activeCliSessions.add(launch.sessionId())) {
                    persistState();
                }
                String chatUrl = launch.chatUrl() != null && !launch.chatUrl().isBlank()
                        ? launch.chatUrl()
                        : buildPersistentChatUrl(launch.sessionId(), launch.workingDirectory(), chatTitle);
                responder.reply(ChannelAdapter.OutgoingMessage.reply(
                        formatPersistentChatStartedReply(launch.sessionId(), launch.workingDirectory(), chatUrl, chatTitle),
                        message.messageId()));
                return;
            }

            ScheduledFuture<?> typingKeepalive = typingIntervalMs > 0
                    ? typingScheduler.scheduleAtFixedRate(
                            () -> safeTyping(responder),
                            typingIntervalMs,
                            typingIntervalMs,
                            TimeUnit.MILLISECONDS)
                    : null;
            KompileCliRunner.Result result;
            try {
                if (harnessSession) {
                    log.info("Channel '{}' running headless kompile exec for {} session {} (resume={})",
                            connectionName, userManagedSession ? "user" : "attached", cliSessionId, resume);
                    result = runAttachedHeadlessTurn(
                            cliSessionId, effectiveModel, effectiveAgent, effectiveDir, attributedPrompt, resume);
                } else {
                    log.info("Channel '{}' running headless kompile exec for session {} (resume={})",
                            connectionName, cliSessionId, resume);
                    KompileCliRunner.RunOptions options = new KompileCliRunner.RunOptions(
                            effectiveModel,
                            effectiveAgent,
                            cliSessionId,
                            resume,
                            effectiveDir);
                    result = turnRunner.run(prompt, options);
                }
            } finally {
                if (typingKeepalive != null) {
                    typingKeepalive.cancel(false);
                }
            }
            deliverTurnResult(result, attachedSession, cliSessionId, null, message, responder);
        } catch (Exception e) {
            log.error("Harness channel turn failed for connection {}: {}", connectionName, e.getMessage(), e);
            try {
                responder.replyError("Internal error processing your request");
            } catch (Exception replyErr) {
                log.warn("Failed to deliver channel error reply: {}", replyErr.getMessage());
            }
        }
    }

    private void deliverTurnResult(
            KompileCliRunner.Result result,
            String attachedSession,
            String cliSessionId,
            String persistentChatUrl,
            ChannelAdapter.IncomingMessage message,
            ChannelAdapter.MessageResponder responder) {
        if (result != null && result.success()) {
            if (attachedSession == null && activeCliSessions.add(cliSessionId)) {
                persistState();
            }
            String reply = result.output() == null || result.output().isBlank()
                    ? "(No response)"
                    : result.output();
            if (persistentChatUrl != null && !persistentChatUrl.isBlank()
                    && !reply.contains("sessionId=" + cliSessionId)) {
                reply = reply.stripTrailing()
                        + "\n\n---\n**Chat:** `" + cliSessionId + "` · [Open in Kompile Web Harness](" + persistentChatUrl + ")";
            }
            responder.reply(ChannelAdapter.OutgoingMessage.reply(reply, message.messageId()));
        } else {
            String error = result == null || result.error() == null || result.error().isBlank()
                    ? "Harness agent turn failed"
                    : result.error();
            if (persistentChatUrl != null && !persistentChatUrl.isBlank()) {
                error = error + "\n\n[Open chat in Kompile Web Harness](" + persistentChatUrl + ")";
            }
            responder.replyError(error);
        }
    }

    private String buildPersistentChatUrl(String sessionId, File workingDir, String title) {
        Path workPath = workingDir != null ? workingDir.toPath().toAbsolutePath().normalize() : null;
        return WebHarnessUrlBuilder.buildChatUrl(deriveKompileHome(), null, sessionId, workPath, title);
    }

    private static String formatPersistentChatStartedReply(
            String sessionId,
            File workingDir,
            String chatUrl,
            String title) {
        StringBuilder sb = new StringBuilder();
        sb.append("Started working on this in a running persistent chat:\n\n");
        sb.append("[Open live chat in Kompile Web Harness](").append(chatUrl).append(")\n\n");
        if (title != null && !title.isBlank()) {
            sb.append("- **Title:** ").append(title).append('\n');
        }
        sb.append("- **Chat:** `").append(sessionId).append("`\n");
        if (workingDir != null) {
            sb.append("- **Workspace:** `").append(workingDir.getAbsolutePath()).append("`\n");
        }
        sb.append("- **Status:** Running (no timeout — follow or steer live via the link above; I will reply here when finished.)");
        return sb.toString();
    }

    private static String resolveChatTitle(
            KourierReplyTarget kourierTarget,
            ChannelAdapter.IncomingMessage message,
            String connectionName,
            String sender,
            String cliSessionId) {
        if (kourierTarget != null && kourierTarget.title() != null && !kourierTarget.title().isBlank()) {
            return kourierTarget.title().trim();
        }
        if (message != null && message.metadata() != null) {
            Object rawSubject = message.metadata().get("subject");
            if (rawSubject != null) {
                String subject = String.valueOf(rawSubject)
                        .replaceFirst("(?i)^(?:(?:re|fwd?)\\s*:\\s*)+", "")
                        .trim();
                if (!subject.isEmpty()) {
                    return subject.length() <= 160 ? subject : subject.substring(0, 157) + "...";
                }
            }
        }
        if (sender != null && !sender.isBlank()) {
            return ChannelUserSessionResolver.formatSessionTitle(connectionName, sender);
        }
        return cliSessionId;
    }

    private String resolveOrProvisionUserSession(
            ConversationState state,
            String connectionName,
            String userLabel) {
        String resolved = state.userSessionId;
        if (resolved == null || !SessionChannelInbox.isSafeSessionId(resolved)) {
            resolved = ChannelUserSessionResolver.resolveOrCreateSessionId(
                    conversationsDir,
                    connectionName,
                    userLabel,
                    state.sessionEpoch,
                    listRecentSessions(),
                    SessionChannelInbox.listLiveSessions(conversationsDir));
            state.userSessionId = resolved;
            persistState();
        }
        ChannelUserSessionResolver.ensureSessionTitle(
                conversationsDir,
                resolved,
                ChannelUserSessionResolver.formatSessionTitle(connectionName, userLabel));
        return resolved;
    }

    private KompileCliRunner.Result runAttachedHeadlessTurn(
            String cliSessionId,
            String effectiveModel,
            String effectiveAgent,
            File effectiveDir,
            String attributedPrompt,
            boolean resume) {
        // Publish live turn start immediately so any open Web Harness tab appends the
        // incoming integration user message right away instead of waiting for JVM startup.
        CliLiveEventLog.turnStart(conversationsDir, cliSessionId, attributedPrompt);
        try {
            KompileCliRunner.RunOptions options = new KompileCliRunner.RunOptions(
                    effectiveModel,
                    effectiveAgent,
                    cliSessionId,
                    resume,
                    effectiveDir);
            return turnRunner.run(attributedPrompt, options);
        } finally {
            CliLiveEventLog.turnEnd(conversationsDir, cliSessionId);
        }
    }

    private String handleCommand(
            String line,
            String connectionName,
            String sessionKey,
            ConversationState state,
            String defaultAgentId,
            String defaultModel,
            String configuredWorkingDirectory,
            String configuredHarnessInstance,
            String configuredSessionId,
            ChannelType channelType,
            String resolvedUserLabel) {
        String trimmed = line.trim();
        int space = trimmed.indexOf(' ');
        String rawVerb = (space < 0 ? trimmed : trimmed.substring(0, space)).toLowerCase(Locale.ROOT);
        String verb = rawVerb.startsWith("!") ? "/" + rawVerb.substring(1) : rawVerb;
        String arg = space < 0 ? "" : trimmed.substring(space + 1).trim();

        return switch (verb) {
            case "/help" -> """
                    Kompile Harness Channel Commands (use '/' or '!' prefix — '!' works in Slack & Discord):
                    - /status (or !status) — show active harness instance, workspace, agent, model, and session
                    - /sessions (or !sessions) — list live interactive CLI chats and recent saved Kompile chats
                    - /attach <session-id> — route messages into an existing interactive or saved Kompile chat
                    - /detach — return to this channel's own dedicated harness session
                    - /new (or /reset) — start a fresh conversation session
                    - /agent <name|default> — switch harness agent for this conversation
                    - /model <id|default> — override model for this conversation
                    - /cd <dir> (or /workspace <dir>) — switch workspace directory
                    - /instances — list live registered Kompile harness instances
                    - /use <instance|local> — attach this conversation to a registered harness instance""";
            case "/status" -> formatStatus(
                    connectionName, sessionKey, state, defaultAgentId, defaultModel,
                    configuredWorkingDirectory, configuredHarnessInstance, configuredSessionId,
                    channelType, resolvedUserLabel);
            case "/sessions" -> formatSessions();
            case "/attach" -> attachToSession(arg, state);
            case "/detach" -> {
                if (state.attachedSessionId == null && (configuredSessionId == null || configuredSessionId.isBlank())) {
                    yield "Not attached to an external chat session.";
                }
                state.attachedSessionId = null;
                persistState();
                String ownId = channelType == ChannelType.USER_SESSIONS && resolvedUserLabel != null
                        ? (state.userSessionId != null
                                ? state.userSessionId
                                : ChannelUserSessionResolver.toUserSessionId(connectionName, resolvedUserLabel, state.sessionEpoch))
                        : toCliSessionId(sessionKey, state.sessionEpoch);
                yield "Detached. Messages now use this channel's own session (" + ownId + ").";
            }
            case "/new", "/reset" -> {
                state.attachedSessionId = null;
                state.userSessionId = null;
                state.sessionEpoch++;
                String nextId = channelType == ChannelType.USER_SESSIONS && resolvedUserLabel != null
                        ? ChannelUserSessionResolver.toUserSessionId(connectionName, resolvedUserLabel, state.sessionEpoch)
                        : toCliSessionId(sessionKey, state.sessionEpoch);
                if (channelType == ChannelType.USER_SESSIONS && resolvedUserLabel != null) {
                    state.userSessionId = nextId;
                }
                persistState();
                yield "Started a fresh harness session (" + nextId + ").";
            }
            case "/agent" -> {
                if (arg.isEmpty()) {
                    String current = state.agentOverride != null ? state.agentOverride : defaultAgentId;
                    yield "Current agent: " + (current == null ? "coder" : current)
                            + ". Usage: /agent <name|default>";
                }
                if ("default".equalsIgnoreCase(arg)) {
                    state.agentOverride = null;
                    persistState();
                    yield "Agent reset to connection default ("
                            + (defaultAgentId == null ? "coder" : defaultAgentId) + ").";
                }
                state.agentOverride = arg;
                persistState();
                yield "Agent switched to '" + arg + "' for this conversation.";
            }
            case "/model" -> {
                if (arg.isEmpty()) {
                    String current = state.modelOverride != null ? state.modelOverride : defaultModel;
                    yield "Current model: " + (current == null || current.isBlank() ? "(harness default)" : current)
                            + ". Usage: /model <modelId|default>";
                }
                if ("default".equalsIgnoreCase(arg) || "clear".equalsIgnoreCase(arg)) {
                    state.modelOverride = null;
                    persistState();
                    yield "Model override cleared (using connection/harness default).";
                }
                state.modelOverride = arg;
                persistState();
                yield "Model switched to '" + arg + "' for this conversation.";
            }
            case "/cd", "/workspace" -> {
                if (arg.isEmpty()) {
                    File dir = resolveWorkingDirectory(state, configuredWorkingDirectory, configuredHarnessInstance);
                    yield "Current workspace: " + (dir == null ? "(default)" : dir.getAbsolutePath())
                            + ". Usage: /cd <directory>";
                }
                File base = resolveWorkingDirectory(state, configuredWorkingDirectory, configuredHarnessInstance);
                File candidate = new File(arg);
                if (!candidate.isAbsolute() && base != null) {
                    candidate = new File(base, arg);
                }
                try {
                    candidate = candidate.getCanonicalFile();
                } catch (IOException ignored) {
                    candidate = candidate.getAbsoluteFile();
                }
                if (!candidate.isDirectory()) {
                    yield "Workspace directory does not exist: " + candidate.getAbsolutePath();
                }
                state.workingDirectoryOverride = candidate;
                persistState();
                yield "Workspace switched to: " + candidate.getAbsolutePath();
            }
            case "/instances" -> formatInstances();
            case "/use" -> {
                if (arg.isEmpty()) {
                    yield "Usage: /use <instanceName|local>\n" + formatInstances();
                }
                if ("local".equalsIgnoreCase(arg) || "default".equalsIgnoreCase(arg)) {
                    state.instanceNameOverride = null;
                    state.workingDirectoryOverride = null;
                    persistState();
                    yield "Reset to local default harness workspace.";
                }
                InstanceInfo matched = findInstance(arg);
                if (matched == null) {
                    yield "Harness instance '" + arg + "' was not found.\n" + formatInstances();
                }
                state.instanceNameOverride = matched.getName();
                if (matched.getProjectDir() != null && !matched.getProjectDir().isBlank()) {
                    File projDir = new File(matched.getProjectDir());
                    if (projDir.isDirectory()) {
                        state.workingDirectoryOverride = projDir;
                    }
                }
                persistState();
                yield "Attached to harness instance '" + matched.getName() + "' [" + matched.getType()
                        + "] (" + matched.getUrl() + ")"
                        + (matched.getProjectDir() != null ? " workspace=" + matched.getProjectDir() : "") + ".";
            }
            default -> null; // Unknown command prefix -> forward to the harness agent normally
        };
    }

    private String formatStatus(
            String connectionName,
            String sessionKey,
            ConversationState state,
            String defaultAgentId,
            String defaultModel,
            String configuredWorkingDirectory,
            String configuredHarnessInstance,
            String configuredSessionId,
            ChannelType channelType,
            String resolvedUserLabel) {
        String agent = state.agentOverride != null ? state.agentOverride : defaultAgentId;
        String model = state.modelOverride != null ? state.modelOverride : defaultModel;
        String instanceName = state.instanceNameOverride != null ? state.instanceNameOverride : configuredHarnessInstance;
        File dir = resolveWorkingDirectory(state, configuredWorkingDirectory, configuredHarnessInstance);
        String attachedSession = resolveAttachedSession(state, configuredSessionId, configuredHarnessInstance);
        boolean userManaged = channelType == ChannelType.USER_SESSIONS
                && resolvedUserLabel != null
                && attachedSession == null;
        String cliSessionId;
        if (attachedSession != null) {
            cliSessionId = attachedSession;
        } else if (userManaged) {
            cliSessionId = state.userSessionId != null
                    ? state.userSessionId
                    : ChannelUserSessionResolver.toUserSessionId(connectionName, resolvedUserLabel, state.sessionEpoch);
        } else {
            cliSessionId = toCliSessionId(sessionKey, state.sessionEpoch);
        }
        String sessionState;
        if (attachedSession != null) {
            sessionState = SessionChannelInbox.isLiveListener(conversationsDir, attachedSession)
                    ? " (attached · LIVE interactive CLI)"
                    : " (attached · saved/web chat)";
        } else if (userManaged) {
            if (SessionChannelInbox.isLiveListener(conversationsDir, cliSessionId)) {
                sessionState = " (user session · LIVE interactive CLI)";
            } else if (activeCliSessions.contains(cliSessionId)
                    || ChannelUserSessionResolver.transcriptExists(conversationsDir, cliSessionId)) {
                sessionState = " (user session · active)";
            } else {
                sessionState = " (user session · new)";
            }
        } else {
            sessionState = activeCliSessions.contains(cliSessionId) ? " (active)" : " (new)";
        }
        int liveCount = safeInstances().size();
        String typeLine = channelType == ChannelType.USER_SESSIONS
                ? "USER_SESSIONS" + (resolvedUserLabel != null ? " (from=" + resolvedUserLabel + ")" : " (default fallback)")
                : "RESPOND";
        return "Harness Status:\n"
                + "- Connection: " + connectionName + "\n"
                + "- Type: " + typeLine + "\n"
                + "- Instance: " + (instanceName == null || instanceName.isBlank() ? "local" : instanceName)
                + " (" + liveCount + " live registered)\n"
                + "- Workspace: " + (dir == null ? "(default)" : dir.getAbsolutePath()) + "\n"
                + "- Agent: " + (agent == null || agent.isBlank() ? "coder" : agent) + "\n"
                + "- Model: " + (model == null || model.isBlank() ? "(harness default)" : model) + "\n"
                + "- Session: " + cliSessionId + sessionState;
    }

    private String formatSessions() {
        List<String> liveIds = SessionChannelInbox.listLiveSessions(conversationsDir);
        Set<String> liveSet = new LinkedHashSet<>(liveIds);
        List<ChatSessionSummary> summaries = listRecentSessions();
        Map<String, ChatSessionSummary> byId = new LinkedHashMap<>();
        for (ChatSessionSummary s : summaries) {
            if (s != null && s.sessionId() != null) {
                byId.put(s.sessionId(), s);
            }
        }
        if (liveSet.isEmpty() && byId.isEmpty()) {
            return "No Kompile chat sessions found in " + conversationsDir + ".";
        }
        StringBuilder sb = new StringBuilder("Kompile Chat Sessions (use !attach <session-id>):\n");
        int count = 0;
        for (String id : liveSet) {
            ChatSessionSummary s = byId.remove(id);
            sb.append("- ").append(id).append(" [LIVE interactive CLI]");
            appendSessionDetails(sb, s);
            sb.append('\n');
            if (++count >= 15) break;
        }
        for (ChatSessionSummary s : byId.values()) {
            if (count >= 15) break;
            sb.append("- ").append(s.sessionId()).append(" [saved/web]");
            appendSessionDetails(sb, s);
            sb.append('\n');
            count++;
        }
        return sb.toString().trim();
    }

    private static void appendSessionDetails(StringBuilder sb, ChatSessionSummary summary) {
        if (summary == null) return;
        if (summary.title() != null && !summary.title().isBlank()) {
            sb.append(" — ").append(summary.title().trim());
        }
        if (summary.workingDirectory() != null && !summary.workingDirectory().isBlank()) {
            sb.append(" (workspace=").append(summary.workingDirectory().trim()).append(")");
        }
    }

    private String attachToSession(String arg, ConversationState state) {
        if (arg == null || arg.isBlank()) {
            return "Usage: !attach <session-id>\n" + formatSessions();
        }
        String target = arg.trim();
        if (!SessionChannelInbox.isSafeSessionId(target)) {
            return "Invalid session ID: " + target;
        }
        boolean live = SessionChannelInbox.isLiveListener(conversationsDir, target);
        ChatSessionSummary matched = null;
        for (ChatSessionSummary s : listRecentSessions()) {
            if (s != null && target.equals(s.sessionId())) {
                matched = s;
                break;
            }
        }
        boolean transcriptExists = Files.isRegularFile(conversationsDir.resolve(target + ".txt"));
        if (!live && matched == null && !transcriptExists) {
            return "Chat session '" + target + "' was not found.\n" + formatSessions();
        }
        state.attachedSessionId = target;
        if (matched != null && matched.workingDirectory() != null && !matched.workingDirectory().isBlank()) {
            File projDir = new File(matched.workingDirectory().trim());
            if (projDir.isDirectory()) {
                state.workingDirectoryOverride = projDir;
            }
        }
        persistState();
        String mode = live
                ? "LIVE interactive CLI chat (messages will appear directly in your open terminal)"
                : "saved/web Kompile chat (resumes transcript and updates Web Harness live)";
        return "Attached to chat session '" + target + "' [" + mode + "]."
                + (state.workingDirectoryOverride != null
                        ? " Workspace: " + state.workingDirectoryOverride.getAbsolutePath()
                        : "");
    }

    private List<ChatSessionSummary> listRecentSessions() {
        try {
            if (!Files.isDirectory(conversationsDir)) {
                return List.of();
            }
            return new KompileAdapter(conversationsDir).list();
        } catch (Exception e) {
            return List.of();
        }
    }

    private String resolveAttachedSession(
            ConversationState state, String configuredSessionId, String configuredHarnessInstance) {
        if (state.attachedSessionId != null && SessionChannelInbox.isSafeSessionId(state.attachedSessionId)) {
            return state.attachedSessionId;
        }
        if (configuredSessionId != null && SessionChannelInbox.isSafeSessionId(configuredSessionId.trim())) {
            return configuredSessionId.trim();
        }
        // If a user pasted a live/saved chat session UUID into harnessInstance instead of sessionId
        // (and it is not a registered InstanceRegistry name), honor it cleanly as the target session.
        if (configuredHarnessInstance != null && !configuredHarnessInstance.isBlank()) {
            String candidate = configuredHarnessInstance.trim();
            if (SessionChannelInbox.isSafeSessionId(candidate) && findInstance(candidate) == null) {
                if (SessionChannelInbox.isLiveListener(conversationsDir, candidate)
                        || (conversationsDir != null && Files.isRegularFile(conversationsDir.resolve(candidate + ".txt")))) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private String formatInstances() {
        List<InstanceInfo> instances = safeInstances();
        if (instances.isEmpty()) {
            return "No live Kompile instances registered in InstanceRegistry.";
        }
        StringBuilder sb = new StringBuilder("Registered Kompile Harness Instances:\n");
        for (InstanceInfo info : instances) {
            sb.append("- ").append(info.getName())
                    .append(" [").append(info.getType()).append("] ")
                    .append(info.getUrl());
            if (info.getProjectDir() != null && !info.getProjectDir().isBlank()) {
                sb.append(" workspace=").append(info.getProjectDir());
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    private KourierReplyTarget resolveKourierReplyTarget(ChannelAdapter.IncomingMessage message) {
        if (message == null) {
            return null;
        }
        String candidate = null;
        if (message.metadata() != null) {
            Object subject = message.metadata().get("subject");
            if (subject != null) {
                candidate = extractKourierSessionRef(subject.toString());
            }
        }
        if (candidate == null) {
            candidate = extractKourierSessionRef(message.content());
        }
        if (candidate == null || !SessionChannelInbox.isSafeSessionId(candidate)) {
            return null;
        }
        try {
            KourierScheduleStore store = new KourierScheduleStore(deriveKompileHome());
            for (KourierModels.ScheduleItem item : store.listAll()) {
                if (item != null && item.targetSessionId() != null
                        && item.targetSessionId().equalsIgnoreCase(candidate)) {
                    File dir = null;
                    if (item.workingDirectory() != null && !item.workingDirectory().isBlank()) {
                        File f = new File(item.workingDirectory().trim());
                        if (f.isDirectory()) {
                            dir = f;
                        }
                    }
                    return new KourierReplyTarget(item.targetSessionId(), item.title(), dir, item.agent(), item.model());
                }
            }
        } catch (Exception e) {
            log.debug("Could not resolve Kourier schedule target for '{}': {}", candidate, e.getMessage());
        }
        return null;
    }

    static String extractKourierSessionRef(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher matcher = KOURIER_SESSION_REF.matcher(text);
        return matcher.find() ? matcher.group(1).toLowerCase(Locale.ROOT) : null;
    }

    private Path deriveKompileHome() {
        if (conversationsDir != null && conversationsDir.getParent() != null) {
            return conversationsDir.getParent();
        }
        return KompileHome.homeDirectory().toPath();
    }

    private File resolveWorkingDirectory(
            ConversationState state,
            String configuredWorkingDirectory,
            String configuredHarnessInstance) {
        if (state.workingDirectoryOverride != null && state.workingDirectoryOverride.isDirectory()) {
            return state.workingDirectoryOverride;
        }
        String instanceName = state.instanceNameOverride != null
                ? state.instanceNameOverride
                : configuredHarnessInstance;
        if (instanceName != null && !instanceName.isBlank()) {
            InstanceInfo matched = findInstance(instanceName);
            if (matched != null && matched.getProjectDir() != null && !matched.getProjectDir().isBlank()) {
                File dir = new File(matched.getProjectDir());
                if (dir.isDirectory()) {
                    return dir;
                }
            }
        }
        if (configuredWorkingDirectory != null && !configuredWorkingDirectory.isBlank()) {
            File dir = new File(configuredWorkingDirectory.trim());
            if (dir.isDirectory()) {
                return dir;
            }
        }
        return defaultWorkingDirectory;
    }

    private InstanceInfo findInstance(String name) {
        for (InstanceInfo info : safeInstances()) {
            if (info != null && info.getName() != null && info.getName().equalsIgnoreCase(name.trim())) {
                return info;
            }
        }
        return null;
    }

    private List<InstanceInfo> safeInstances() {
        try {
            List<InstanceInfo> list = instanceProvider.get();
            return list == null ? List.of() : list;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<InstanceInfo> loadLiveInstances() {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            return InstanceRegistry.listLive(home);
        } catch (Exception e) {
            return List.of();
        }
    }

    static String extractCommandCandidate(String rawPrompt) {
        if (rawPrompt == null) return null;
        String trimmed = rawPrompt.trim();
        if (trimmed.startsWith("Subject:")) {
            int split = trimmed.indexOf("\n\n");
            if (split > 0) {
                trimmed = trimmed.substring(split + 2).trim();
            }
        }
        if ((!trimmed.startsWith("/") && !trimmed.startsWith("!")) || trimmed.contains("\n")) {
            return null;
        }
        return trimmed;
    }

    private static void safeTyping(ChannelAdapter.MessageResponder responder) {
        try {
            responder.typing();
        } catch (Exception e) {
            log.debug("Ignoring typing indicator error: {}", e.getMessage());
        }
    }

    private void loadPersistedState() {
        if (stateFile == null || !Files.isRegularFile(stateFile)) {
            return;
        }
        try {
            PersistedState snapshot = mapper.readValue(stateFile.toFile(), PersistedState.class);
            if (snapshot == null) {
                return;
            }
            if (snapshot.activeCliSessions() != null) {
                for (String sessionId : snapshot.activeCliSessions()) {
                    if (sessionId != null && !sessionId.isBlank()) {
                        activeCliSessions.add(sessionId);
                    }
                }
            }
            if (snapshot.conversations() != null) {
                for (Map.Entry<String, PersistedConversation> entry : snapshot.conversations().entrySet()) {
                    PersistedConversation persisted = entry.getValue();
                    if (entry.getKey() == null || persisted == null) continue;
                    ConversationState state = new ConversationState();
                    state.agentOverride = persisted.agentOverride();
                    state.modelOverride = persisted.modelOverride();
                    state.instanceNameOverride = persisted.instanceNameOverride();
                    state.attachedSessionId = persisted.attachedSessionId();
                    state.sessionEpoch = Math.max(0, persisted.sessionEpoch());
                    state.userSessionId = persisted.userSessionId();
                    if (persisted.workingDirectoryOverride() != null
                            && !persisted.workingDirectoryOverride().isBlank()) {
                        File dir = new File(persisted.workingDirectoryOverride());
                        if (dir.isDirectory()) {
                            state.workingDirectoryOverride = dir;
                        }
                    }
                    conversationStates.put(entry.getKey(), state);
                }
            }
        } catch (Exception e) {
            log.warn("Could not load persisted channel session state from {}: {}", stateFile, e.getMessage());
        }
    }

    private void persistState() {
        if (stateFile == null) {
            return;
        }
        synchronized (persistLock) {
            try {
                Path parent = stateFile.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Map<String, PersistedConversation> conversations = new LinkedHashMap<>();
                for (Map.Entry<String, ConversationState> entry : conversationStates.entrySet()) {
                    ConversationState s = entry.getValue();
                    if (s == null) continue;
                    boolean hasState = s.agentOverride != null
                            || s.modelOverride != null
                            || s.workingDirectoryOverride != null
                            || s.instanceNameOverride != null
                            || s.attachedSessionId != null
                            || s.userSessionId != null
                            || s.sessionEpoch > 0;
                    if (!hasState) continue;
                    conversations.put(entry.getKey(), new PersistedConversation(
                            s.agentOverride,
                            s.modelOverride,
                            s.workingDirectoryOverride == null ? null : s.workingDirectoryOverride.getAbsolutePath(),
                            s.instanceNameOverride,
                            s.attachedSessionId,
                            s.sessionEpoch,
                            s.userSessionId));
                }
                PersistedState snapshot = new PersistedState(
                        new ArrayList<>(activeCliSessions),
                        conversations);
                Path tmp = stateFile.resolveSibling(stateFile.getFileName() + ".tmp");
                mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), snapshot);
                try {
                    Files.move(tmp, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                log.warn("Could not persist channel session state to {}: {}", stateFile, e.getMessage());
            }
        }
    }

    public static String buildSessionKey(String connectionName, ChannelAdapter.IncomingMessage message) {
        Object canonical = message.metadata() == null ? null : message.metadata().get("conversation_key");
        String conversation = canonical != null && !canonical.toString().isBlank()
                ? canonical.toString()
                : (message.channelId() == null || message.channelId().isBlank() ? "direct" : message.channelId());
        return connectionName + ":" + conversation + ":" + message.userId();
    }

    public static String toCliSessionId(String sessionKey) {
        return toCliSessionId(sessionKey, 0);
    }

    public static String toCliSessionId(String sessionKey, int epoch) {
        String material = epoch <= 0 ? sessionKey : sessionKey + "#epoch=" + epoch;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            return "channel-" + HexFormat.of().formatHex(digest, 0, 12);
        } catch (Exception e) {
            return "channel-" + Integer.toHexString(material.hashCode());
        }
    }

    @Override
    public void close() {
        persistState();
        sessionChains.clear();
        conversationStates.clear();
        typingScheduler.shutdownNow();
        executor.shutdownNow();
    }
}
