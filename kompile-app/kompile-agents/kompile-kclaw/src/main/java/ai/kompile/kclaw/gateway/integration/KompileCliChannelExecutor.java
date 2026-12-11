/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.kclaw.gateway.integration;

import ai.kompile.channel.api.ChannelType;
import ai.kompile.channel.runtime.ChannelUserSessionResolver;
import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.CliLiveEventLog;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
import ai.kompile.gateway.core.model.AgentRequest;
import ai.kompile.gateway.core.model.AgentResponse;
import ai.kompile.gateway.core.service.AgentExecutor;
import ai.kompile.gateway.core.service.SessionService;
import ai.kompile.kclaw.task.KompileCliRunner;
import ai.kompile.react.model.ReActMessage;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Runs inbound channel turns through {@code kompile exec --json} with persisted CLI sessions. */
public final class KompileCliChannelExecutor implements AgentExecutor {

    private static final int MAX_HISTORY_MESSAGES = 20;
    private static final int MAX_PROMPT_CHARS = 64_000;

    private final KompileCliRunner runner;
    private final SessionService sessions;
    private final Path conversationsDir;
    private final Map<String, Object> sessionLocks = new ConcurrentHashMap<>();
    private final Map<String, String> userSessionIds = new ConcurrentHashMap<>();

    public KompileCliChannelExecutor(KompileCliRunner runner, SessionService sessions) {
        this(runner, sessions, SessionChannelInbox.defaultConversationsDir());
    }

    public KompileCliChannelExecutor(KompileCliRunner runner, SessionService sessions, Path conversationsDir) {
        this.runner = runner;
        this.sessions = sessions;
        this.conversationsDir = conversationsDir != null
                ? conversationsDir.toAbsolutePath().normalize()
                : SessionChannelInbox.defaultConversationsDir();
    }

    public boolean isAvailable() {
        return runner.isAvailable();
    }

    @Override
    public AgentResponse execute(AgentRequest request) {
        String sessionKey = request.getSessionKey();
        Object lock = sessionLocks.computeIfAbsent(sessionKey, ignored -> new Object());
        synchronized (lock) {
            Map<String, Object> metadata = request.getMetadata() == null ? Map.of() : request.getMetadata();
            List<ReActMessage> history = sessions != null ? sessions.loadSession(sessionKey) : List.of();
            String model = string(metadata.get("model"));
            String workDirRaw = string(metadata.get("workingDirectory"));
            File workDir = workDirRaw != null ? new File(workDirRaw) : null;

            String userLabel = resolveUserSessionLabel(metadata);
            KompileCliRunner.Result result;
            if (userLabel != null) {
                String connectionName = string(metadata.get("connectionName"));
                if (connectionName == null) connectionName = "channel";
                String cliSessionId = resolveOrProvisionUserSession(sessionKey, connectionName, userLabel);
                String sourceLabel = connectionName + ":" + userLabel;
                String attributedPrompt = "[" + sourceLabel + "] " + request.getMessage();
                boolean resume = !history.isEmpty()
                        || ChannelUserSessionResolver.transcriptExists(conversationsDir, cliSessionId);
                if (SessionChannelInbox.isLiveListener(conversationsDir, cliSessionId)) {
                    SessionChannelInbox.Response liveReply = null;
                    try {
                        liveReply = SessionChannelInbox.submitAndAwait(
                                conversationsDir, cliSessionId, sourceLabel, request.getMessage(), Duration.ofMinutes(10));
                    } catch (Exception ignored) {
                        // Fall back to headless resume if live inbox handoff fails.
                    }
                    if (liveReply != null) {
                        result = new KompileCliRunner.Result(liveReply.success(), liveReply.output(), liveReply.error());
                    } else {
                        result = runUserHeadlessTurn(
                                cliSessionId, model, request.getAgentId(), workDir, attributedPrompt, true);
                    }
                } else {
                    result = runUserHeadlessTurn(
                            cliSessionId, model, request.getAgentId(), workDir, attributedPrompt, resume);
                }
            } else {
                String prompt = renderPrompt(history, request.getMessage());
                String cliSessionId = toCliSessionId(sessionKey);
                KompileCliRunner.RunOptions options = new KompileCliRunner.RunOptions(
                        model,
                        request.getAgentId(),
                        cliSessionId,
                        !history.isEmpty(),
                        workDir);
                result = runner.runWithOptions(prompt, options);
            }
            if (!result.success()) {
                return AgentResponse.error(result.error());
            }
            if (sessions != null) {
                sessions.appendMessage(sessionKey, ReActMessage.user(request.getMessage()));
                sessions.appendMessage(sessionKey, ReActMessage.assistant(result.output()));
            }
            return AgentResponse.builder()
                    .success(true)
                    .response(result.output())
                    .sessionKey(sessionKey)
                    .agentId(request.getAgentId())
                    .timestamp(Instant.now())
                    .build();
        }
    }

    private String resolveUserSessionLabel(Map<String, Object> metadata) {
        String rawType = string(metadata.get("channelType"));
        if (!ChannelType.USER_SESSIONS.name().equalsIgnoreCase(rawType)) {
            return null;
        }
        String userName = string(metadata.get("userName"));
        String userId = string(metadata.get("userId"));
        List<String> configuredNames = stringList(metadata.get("sessionUserNames"));
        return ChannelUserSessionResolver.resolveUserLabel(userName, userId, metadata, configuredNames);
    }

    private String resolveOrProvisionUserSession(String sessionKey, String connectionName, String userLabel) {
        String resolved = userSessionIds.computeIfAbsent(sessionKey, ignored ->
                ChannelUserSessionResolver.resolveOrCreateSessionId(
                        conversationsDir,
                        connectionName,
                        userLabel,
                        0,
                        listRecentSessions(),
                        SessionChannelInbox.listLiveSessions(conversationsDir)));
        ChannelUserSessionResolver.ensureSessionTitle(
                conversationsDir,
                resolved,
                ChannelUserSessionResolver.formatSessionTitle(connectionName, userLabel));
        return resolved;
    }

    private KompileCliRunner.Result runUserHeadlessTurn(
            String cliSessionId,
            String model,
            String agentId,
            File workDir,
            String attributedPrompt,
            boolean resume) {
        CliLiveEventLog.turnStart(conversationsDir, cliSessionId, attributedPrompt);
        try {
            KompileCliRunner.RunOptions options = new KompileCliRunner.RunOptions(
                    model,
                    agentId,
                    cliSessionId,
                    resume,
                    workDir);
            return runner.runWithOptions(attributedPrompt, options);
        } finally {
            CliLiveEventLog.turnEnd(conversationsDir, cliSessionId);
        }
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

    private static List<String> stringList(Object value) {
        if (!(value instanceof Collection<?> items)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : items) {
            String text = string(item);
            if (text != null) {
                out.add(text);
            }
        }
        return out;
    }

    static String toCliSessionId(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(sessionKey.getBytes(StandardCharsets.UTF_8));
            return "channel-" + HexFormat.of().formatHex(digest, 0, 12);
        } catch (Exception e) {
            return "channel-" + Integer.toHexString(sessionKey.hashCode());
        }
    }

    static String renderPrompt(List<ReActMessage> history, String currentMessage) {
        StringBuilder prompt = new StringBuilder();
        List<String> retained = new java.util.ArrayList<>();
        int remaining = Math.max(0, MAX_PROMPT_CHARS
                - currentMessage.length() - 128);
        int from = Math.max(0, history.size() - MAX_HISTORY_MESSAGES);
        for (int index = history.size() - 1; index >= from && remaining > 0; index--) {
            ReActMessage message = history.get(index);
            if (message.getContent() == null || message.getContent().isBlank()) continue;
            String prefix = switch (message.getRole()) {
                case USER -> "User: ";
                case ASSISTANT -> "Assistant: ";
                case SYSTEM -> "System: ";
                case TOOL -> "Tool: ";
            };
            int contentLimit = Math.max(0, remaining - prefix.length() - 1);
            String content = message.getContent();
            if (content.length() > contentLimit) {
                content = content.substring(content.length() - contentLimit);
            }
            String line = prefix + content + '\n';
            retained.add(0, line);
            remaining -= line.length();
        }
        if (!retained.isEmpty()) {
            prompt.append("Continue this conversation consistently.\n\nConversation history:\n");
            retained.forEach(prompt::append);
            prompt.append('\n');
        }
        return prompt.append("User: ").append(currentMessage).toString();
    }

    private static String string(Object value) {
        return value == null || value.toString().isBlank() ? null : value.toString();
    }
}
