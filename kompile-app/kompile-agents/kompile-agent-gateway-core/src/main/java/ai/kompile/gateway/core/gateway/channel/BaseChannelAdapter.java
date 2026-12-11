/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.gateway.core.gateway.channel;

import ai.kompile.gateway.core.model.AgentRequest;
import ai.kompile.gateway.core.model.AgentResponse;
import ai.kompile.gateway.core.service.AgentExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/**
 * Shared base class for channel adapters in kompile-kclaw.
 * Uses the {@link AgentExecutor} interface so the adapter does not depend on any
 * specific agent-service implementation.
 */
@Slf4j
public abstract class BaseChannelAdapter implements ChannelAdapter {

    private static final int MAX_DISPATCH_THREADS = 8;

    protected final AgentExecutor agentExecutor;
    protected final Map<String, AdapterConfig> channelConfigs = new ConcurrentHashMap<>();
    protected volatile boolean running = false;
    protected volatile boolean ready = false;
    protected volatile String lastError;
    private volatile boolean asyncDispatch = false;
    private volatile ExecutorService dispatchExecutor;
    private volatile BiFunction<AdapterConfig, IncomingMessage, String> sessionKeyResolver;
    private final ConcurrentHashMap<String, CompletableFuture<Void>> sessionChains =
            new ConcurrentHashMap<>();

    /**
     * Optional publisher for {@link ChannelMessageReceivedEvent}. Set by the wiring layer
     * (KClawAutoConfiguration) so inbound messages can drive graph-update pipelines via
     * GraphUpdateChannelBridge, independently of any agent response. Null in plain/test setups.
     */
    protected ApplicationEventPublisher eventPublisher;

    protected BaseChannelAdapter(AgentExecutor agentExecutor) {
        this.agentExecutor = agentExecutor;
    }

    public void setEventPublisher(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    /**
     * When enabled, inbound agent turns run off the transport I/O thread while remaining
     * strictly ordered per {@code sessionKey}. Live runtimes enable this so long agent turns
     * cannot starve WebSocket heartbeats, Socket Mode ACKs, or polling loops.
     */
    public void setAsyncDispatch(boolean asyncDispatch) {
        this.asyncDispatch = asyncDispatch;
    }

    /** Optional override for computing per-message session keys (for example, USER_SESSIONS mode). */
    public void setSessionKeyResolver(BiFunction<AdapterConfig, IncomingMessage, String> sessionKeyResolver) {
        this.sessionKeyResolver = sessionKeyResolver;
    }

    @Override
    public void start() {
        if (running) {
            log.warn("{} adapter already running", getChannelName());
            return;
        }
        try {
            lastError = null;
            ready = false;
            if (asyncDispatch) {
                ensureDispatchExecutor();
            }
            doStart();
            running = true;
            log.info("{} adapter started", getChannelName());
        } catch (RuntimeException e) {
            running = false;
            recordError(e);
            try {
                doStop();
            } catch (RuntimeException cleanupError) {
                e.addSuppressed(cleanupError);
            }
            shutdownDispatchExecutor();
            throw e;
        }
    }

    @Override
    public void stop() {
        if (!running) {
            shutdownDispatchExecutor();
            return;
        }
        running = false;
        ready = false;
        try {
            doStop();
        } finally {
            shutdownDispatchExecutor();
        }
        log.info("{} adapter stopped", getChannelName());
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public boolean isReady() {
        return running && ready;
    }

    @Override
    public String getLastError() {
        return lastError;
    }

    protected void recordError(Throwable error) {
        ready = false;
        String message = error == null ? null : error.getMessage();
        lastError = message == null || message.isBlank()
                ? error == null ? "Unknown channel error" : error.getClass().getSimpleName()
                : message.length() <= 300 ? message : message.substring(0, 300);
    }

    protected void clearError() {
        lastError = null;
    }

    protected void markReady() {
        ready = true;
        clearError();
    }

    @Override
    public void updateConfig(AdapterConfig config) {
        channelConfigs.put(config.channelId(), config);
        log.info("Updated config for channel: {}", config.channelId());
    }

    protected abstract void doStart();

    protected abstract void doStop();

    protected MessageHandler createAgentHandler() {
        return (message, responder) -> {
            // Offer every inbound message to graph-update pipelines (no-op unless a pipeline
            // is configured for this channel) — independent of whether an agent responds.
            publishReceived(message);
            AdapterConfig config = channelConfigs.get(message.channelId());
            if (config == null) {
                config = channelConfigs.get("*");
            }
            if (config == null || !config.enabled()) {
                log.warn("No config or disabled for channel: {}", message.channelId());
                return;
            }

            BiFunction<AdapterConfig, IncomingMessage, String> customResolver = sessionKeyResolver;
            String sessionKey = null;
            if (customResolver != null) {
                sessionKey = customResolver.apply(config, message);
            }
            if (sessionKey == null || sessionKey.isBlank()) {
                sessionKey = buildSessionKey(config, message);
            }
            String resolvedSessionKey = sessionKey;
            if (!asyncDispatch) {
                executeTurn(config, resolvedSessionKey, message, responder);
                return;
            }
            ExecutorService executor = ensureDispatchExecutor();
            AdapterConfig selectedConfig = config;
            sessionChains.compute(resolvedSessionKey, (key, previous) -> {
                CompletableFuture<Void> base = previous == null
                        ? CompletableFuture.completedFuture(null)
                        : previous.exceptionally(ignored -> null);
                CompletableFuture<Void> next = base.thenRunAsync(
                        () -> executeTurn(selectedConfig, resolvedSessionKey, message, responder),
                        executor);
                next.whenComplete((ignored, err) -> sessionChains.remove(key, next));
                return next;
            });
        };
    }

    private void executeTurn(
            AdapterConfig config,
            String sessionKey,
            IncomingMessage message,
            MessageResponder responder) {
        String agentId = config.agentId();
        responder.typing();

        try {
            Map<String, Object> metadata = new LinkedHashMap<>();
            if (message.metadata() != null) {
                for (String key : new String[]{"from", "reply_to", "phone_number", "slack_user_name", "slack_real_name"}) {
                    Object val = message.metadata().get(key);
                    if (val != null) {
                        metadata.put(key, val);
                    }
                }
            }
            metadata.put("channel", getChannelName());
            if (message.userId() != null) {
                metadata.put("userId", message.userId());
            }
            if (message.userName() != null) {
                metadata.put("userName", message.userName());
            }
            AgentRequest request = AgentRequest.builder()
                    .agentId(agentId)
                    .sessionKey(sessionKey)
                    .message(truncateMessage(message.content(), config.maxMessageLength()))
                    .metadata(Map.copyOf(metadata))
                    .build();

            AgentResponse response = agentExecutor.execute(request);

            if (response.isSuccess()) {
                responder.reply(OutgoingMessage.reply(response.getResponse(), message.messageId()));
            } else {
                responder.replyError(response.getError() != null ? response.getError() : "An error occurred");
            }

        } catch (Exception e) {
            log.error("Error processing message from {}: {}", getChannelName(), message.messageId(), e);
            responder.replyError("Internal error processing your request");
        }
    }

    private synchronized ExecutorService ensureDispatchExecutor() {
        if (dispatchExecutor == null || dispatchExecutor.isShutdown()) {
            AtomicInteger counter = new AtomicInteger(1);
            String channel = getChannelName();
            dispatchExecutor = Executors.newFixedThreadPool(MAX_DISPATCH_THREADS, r -> {
                Thread t = new Thread(r, "channel-dispatch-" + channel + "-" + counter.getAndIncrement());
                t.setDaemon(true);
                return t;
            });
        }
        return dispatchExecutor;
    }

    private synchronized void shutdownDispatchExecutor() {
        sessionChains.clear();
        if (dispatchExecutor != null) {
            dispatchExecutor.shutdownNow();
            dispatchExecutor = null;
        }
    }

    /** Publish a {@link ChannelMessageReceivedEvent} so graph-update pipelines can react. */
    private void publishReceived(IncomingMessage message) {
        if (eventPublisher == null) {
            return;
        }
        try {
            eventPublisher.publishEvent(new ChannelMessageReceivedEvent(this, message, getChannelName()));
        } catch (Exception e) {
            log.warn("Failed to publish channel message event for {}: {}", getChannelName(), e.getMessage());
        }
    }

    protected String buildSessionKey(AdapterConfig config, IncomingMessage message) {
        String prefix = config.sessionKeyPrefix();
        if (prefix == null || prefix.isEmpty()) {
            prefix = config.channelId() + ":";
        }
        Object canonical = message.metadata() == null
                ? null : message.metadata().get("conversation_key");
        String conversation = canonical != null && !canonical.toString().isBlank()
                ? canonical.toString()
                : message.channelId() == null || message.channelId().isBlank()
                        ? "direct" : message.channelId();
        return prefix + conversation + ":" + message.userId();
    }

    protected String truncateMessage(String content, int maxLength) {
        if (content == null) return "";
        if (maxLength <= 0 || content.length() <= maxLength) {
            return content;
        }
        return content.substring(0, maxLength) + "...";
    }
}
