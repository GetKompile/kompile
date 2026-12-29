/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.channel.runtime;

import ai.kompile.channel.api.TelegramDiagnosticsView;
import ai.kompile.channel.api.TelegramWebhookInfoView;
import ai.kompile.gateway.core.gateway.channel.ChannelAdapter;
import ai.kompile.gateway.core.gateway.channel.DefaultEmailClient;
import ai.kompile.gateway.core.gateway.channel.DefaultTelegramApiClient;
import ai.kompile.gateway.core.gateway.channel.DiscordApiClient;
import ai.kompile.gateway.core.gateway.channel.DiscordMessageResponder;
import ai.kompile.gateway.core.gateway.channel.EmailClient;
import ai.kompile.gateway.core.gateway.channel.EmailMessageResponder;
import ai.kompile.gateway.core.gateway.channel.SlackApiClient;
import ai.kompile.gateway.core.gateway.channel.SlackMessageResponder;
import ai.kompile.gateway.core.gateway.channel.TelegramApiClient;
import ai.kompile.gateway.core.gateway.channel.TelegramPoller;
import ai.kompile.kclaw.gateway.channel.DefaultDiscordApiClient;
import ai.kompile.kclaw.gateway.channel.DefaultSlackApiClient;
import ai.kompile.kclaw.gateway.channel.DefaultWhatsAppApiClient;
import ai.kompile.kclaw.gateway.channel.WhatsAppApiClient;
import ai.kompile.kclaw.gateway.integration.StoredChannelConnection;
import ai.kompile.kclaw.gateway.telegram.TelegramBotLeaseRegistry;
import ai.kompile.kclaw.gateway.telegram.TelegramPairingRegistry;
import ai.kompile.kclaw.gateway.telegram.TelegramRuntimeStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Slim, ML-free {@link ChannelAdapter} implementations for Discord, WhatsApp, Slack, Telegram,
 * and Email backed directly by the shared transport clients and {@link HarnessChannelExecutor}.
 */
@Slf4j
public final class HarnessChannelAdapters {

    public interface ClientFactory {
        default DefaultDiscordApiClient discordClient() { return new DefaultDiscordApiClient(); }
        default DefaultSlackApiClient slackClient() { return new DefaultSlackApiClient(); }
        default DefaultWhatsAppApiClient whatsAppClient() { return new DefaultWhatsAppApiClient(); }
        default TelegramApiClient telegramClient(String botToken) { return new DefaultTelegramApiClient(botToken); }
        default EmailClient emailClient() { return new DefaultEmailClient(); }

        ClientFactory DEFAULT = new ClientFactory() {};
    }

    private HarnessChannelAdapters() {}

    public static ChannelAdapter create(
            StoredChannelConnection connection,
            Map<String, String> secrets,
            HarnessChannelExecutor executor,
            ClientFactory clients,
            Path telegramStateDirectory,
            ObjectMapper mapper,
            TelegramPairingRegistry pairings,
            TelegramBotLeaseRegistry leases) {
        ClientFactory factory = clients != null ? clients : ClientFactory.DEFAULT;
        Map<String, Object> settings = connection.settings() == null ? Map.of() : connection.settings();
        return switch (connection.providerId()) {
            case "discord" -> new DiscordHarnessAdapter(connection, settings, secrets, executor, factory.discordClient());
            case "slack" -> new SlackHarnessAdapter(connection, settings, secrets, executor, factory.slackClient());
            case "whatsapp" -> new WhatsAppHarnessAdapter(connection, settings, secrets, executor, factory.whatsAppClient());
            case "telegram" -> new TelegramHarnessAdapter(
                    connection, settings, secrets, executor, factory.telegramClient(secrets.get("botToken")),
                    telegramStateDirectory, mapper, pairings, leases);
            case "email" -> new EmailHarnessAdapter(connection, settings, secrets, executor, factory.emailClient());
            default -> throw new IllegalArgumentException("Unsupported channel provider: " + connection.providerId());
        };
    }

    abstract static class BaseHarnessAdapter implements ChannelAdapter {
        final StoredChannelConnection connection;
        final HarnessChannelExecutor executor;
        volatile boolean running;
        volatile boolean ready;
        volatile String lastError;
        AdapterConfig config;

        BaseHarnessAdapter(StoredChannelConnection connection, HarnessChannelExecutor executor) {
            this.connection = connection;
            this.executor = executor;
            this.config = new AdapterConfig("*", connection.agentId(), true, connection.name() + ":", 16_000, false, false);
        }

        @Override public boolean isRunning() { return running; }
        @Override public boolean isReady() { return running && ready; }
        @Override public String getLastError() { return lastError; }
        @Override public AdapterConfig getAdapterConfig() { return config; }
        @Override public void updateConfig(AdapterConfig config) { this.config = config; }

        void markReady() {
            this.ready = true;
            this.lastError = null;
        }

        void recordError(Throwable error) {
            this.ready = false;
            String message = error == null ? null : error.getMessage();
            this.lastError = message == null || message.isBlank()
                    ? (error == null ? "Unknown channel error" : error.getClass().getSimpleName())
                    : (message.length() <= 300 ? message : message.substring(0, 300));
        }

        void dispatch(IncomingMessage incoming, MessageResponder responder) {
            Map<String, Object> settings = connection.settings() == null ? Map.of() : connection.settings();
            String workDir = string(settings, "workingDirectory");
            String harnessInstance = string(settings, "harnessInstance");
            String sessionId = string(settings, "sessionId");
            List<String> sessionUserNames = strings(settings, "sessionUserNames");
            executor.dispatch(
                    connection.name(),
                    connection.agentId(),
                    connection.model(),
                    workDir,
                    harnessInstance,
                    sessionId,
                    connection.channelType(),
                    sessionUserNames,
                    incoming,
                    responder);
        }
    }

    static final class DiscordHarnessAdapter extends BaseHarnessAdapter implements DiscordApiClient.DiscordMessageHandler {
        private final DefaultDiscordApiClient client;
        private final String botToken;
        private final Set<String> allowedChannels;
        private final Set<String> allowedGuilds;
        private final boolean allowAllInbound;
        private final boolean requireMentionInGuilds;

        DiscordHarnessAdapter(
                StoredChannelConnection connection,
                Map<String, Object> settings,
                Map<String, String> secrets,
                HarnessChannelExecutor executor,
                DefaultDiscordApiClient client) {
            super(connection, executor);
            this.client = client;
            this.botToken = secrets.get("botToken");
            this.allowedChannels = new HashSet<>(strings(settings, "allowedChannelIds"));
            this.allowedGuilds = new HashSet<>(strings(settings, "allowedGuildIds"));
            this.allowAllInbound = bool(settings, "allowAllInbound");
            this.requireMentionInGuilds = bool(settings, "requireMentionInGuilds");
        }

        @Override public String getChannelName() { return "discord"; }

        @Override
        public void start() {
            if (running) return;
            if (!client.validateCredentials(botToken)) {
                throw new IllegalStateException("Discord rejected the bot token");
            }
            lastError = null;
            ready = false;
            client.addMessageHandler(this);
            client.start(botToken);
            running = true;
        }

        @Override
        public void stop() {
            running = false;
            ready = false;
            client.removeMessageHandler(this);
            client.stop();
        }

        @Override
        public DeliveryResult send(String target, String content) {
            if (!running) throw new IllegalStateException("Discord connection is not running");
            client.sendMessage(target, content);
            return DeliveryResult.accepted("Discord accepted the message");
        }

        @Override
        public void onMessage(DiscordApiClient.DiscordMessage message) {
            if (message.author() == null || message.author().bot()) return;
            boolean allowed = allowAllInbound
                    || allowedChannels.contains(message.channelId())
                    || (message.guildId() != null && allowedGuilds.contains(message.guildId()));
            if (!allowed) {
                log.info("Discord channel '{}' skipped message from channelId={} guildId={} (not in allowlist; add to allowedChannelIds/allowedGuildIds or enable allowAllInbound)",
                        connection.name(), message.channelId(), message.guildId());
                return;
            }
            String content = message.content();
            if (content == null || content.isBlank()) return;
            String botId = client.getBotUserId();
            if (message.guildId() != null && requireMentionInGuilds) {
                if (botId == null || botId.isBlank()
                        || (!content.contains("<@" + botId + ">") && !content.contains("<@!" + botId + ">"))) {
                    log.info("Discord channel '{}' skipped guild message in channelId={} (requireMentionInGuilds=true and bot was not mentioned)",
                            connection.name(), message.channelId());
                    return;
                }
            }
            if (botId != null && !botId.isBlank()) {
                content = content.replace("<@" + botId + ">", "").replace("<@!" + botId + ">", "").trim();
                if (content.isEmpty()) return;
            }
            log.info("Discord channel '{}' dispatching message from {} in channelId={} (len={})",
                    connection.name(), message.author().username(), message.channelId(), content.length());
            IncomingMessage incoming = new IncomingMessage(
                    message.id(), message.author().id(), message.author().username(),
                    content, message.channelId(), message.timestamp(), message.referencedMessageId(),
                    message.guildId() == null ? Map.of() : Map.of("guild_id", message.guildId()));
            dispatch(incoming, new DiscordMessageResponder(client, message.channelId()));
        }

        @Override public void onReady() { markReady(); }
        @Override public void onError(Throwable error) { recordError(error); }
    }

    static final class SlackHarnessAdapter extends BaseHarnessAdapter implements SlackApiClient.SlackMessageHandler {
        private static final int DEDUP_SIZE = 512;
        private final DefaultSlackApiClient client;
        private final String botToken;
        private final String appToken;
        private final Set<String> allowedChannels;
        private final boolean respondToAllMessages;
        private final boolean allowAllInbound;
        private final Set<String> seen = Collections.synchronizedSet(
                Collections.newSetFromMap(new LinkedHashMap<String, Boolean>(DEDUP_SIZE, 0.75f, true) {
                    @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                        return size() > DEDUP_SIZE;
                    }
                }));

        SlackHarnessAdapter(
                StoredChannelConnection connection,
                Map<String, Object> settings,
                Map<String, String> secrets,
                HarnessChannelExecutor executor,
                DefaultSlackApiClient client) {
            super(connection, executor);
            this.client = client;
            this.botToken = secrets.get("botToken");
            this.appToken = secrets.get("appToken");
            this.allowedChannels = new HashSet<>(strings(settings, "allowedChannelIds"));
            this.respondToAllMessages = bool(settings, "respondToAllMessages");
            this.allowAllInbound = bool(settings, "allowAllInbound");
        }

        @Override public String getChannelName() { return "slack"; }

        @Override
        public void start() {
            if (running) return;
            if (!client.validateCredentials(botToken, appToken)) {
                String detail = client.getLastValidationError();
                throw new IllegalStateException(detail != null && !detail.isBlank()
                        ? detail
                        : "Slack rejected the configured credentials");
            }
            lastError = null;
            ready = false;
            client.addMessageHandler(this);
            client.start(botToken, appToken);
            running = true;
        }

        @Override
        public void stop() {
            running = false;
            ready = false;
            client.removeMessageHandler(this);
            client.stop();
        }

        @Override
        public DeliveryResult send(String target, String content) {
            if (!running) throw new IllegalStateException("Slack connection is not running");
            client.sendMessage(target, content, null);
            return DeliveryResult.accepted("Slack accepted the message");
        }

        @Override
        public void onMessage(SlackApiClient.SlackMessage message) {
            boolean isDm = (message.metadata() != null && "im".equals(message.metadata().get("channel_type")))
                    || (message.channelId() != null && message.channelId().startsWith("D"));
            if (!respondToAllMessages && !isDm) {
                log.info("Slack channel '{}' skipped non-DM message in channelId={} (respondToAllMessages=false; @mention the bot or enable respondToAllMessages)",
                        connection.name(), message.channelId());
                return;
            }
            process(message);
        }

        @Override public void onAppMention(SlackApiClient.SlackMessage message) { process(message); }

        private void process(SlackApiClient.SlackMessage message) {
            if (!allowAllInbound && !allowedChannels.contains(message.channelId())) {
                log.info("Slack channel '{}' skipped message in channelId={} (not in allowedChannelIds; add {} or enable allowAllInbound)",
                        connection.name(), message.channelId(), message.channelId());
                return;
            }
            if (message.text() == null || message.text().isBlank()) return;
            if (message.ts() != null && !message.ts().isBlank()
                    && !seen.add(message.channelId() + ":" + message.ts())) {
                return;
            }
            String cleanText = message.text()
                    .replaceAll("<@[A-Z0-9]+>", "")
                    .replaceAll("<#[A-Z0-9]+\\|[^>]+>", "")
                    .trim();
            if (cleanText.isEmpty()) return;
            log.info("Slack channel '{}' dispatching message from {} in channelId={} (len={})",
                    connection.name(), message.userId(), message.channelId(), cleanText.length());
            String threadId = message.threadTs() == null || message.threadTs().isBlank()
                    ? message.ts() : message.threadTs();
            SlackApiClient.SlackUser slackUser = resolveSlackUser(message.userId());
            String resolvedUserName = resolveUserName(message.userId(), slackUser);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("slack_channel", message.channelId());
            metadata.put("conversation_key", message.channelId() + ":" + threadId);
            if (slackUser != null) {
                if (slackUser.name() != null && !slackUser.name().isBlank()) {
                    metadata.put("slack_user_name", slackUser.name());
                }
                if (slackUser.realName() != null && !slackUser.realName().isBlank()) {
                    metadata.put("slack_real_name", slackUser.realName());
                }
            }
            IncomingMessage incoming = new IncomingMessage(
                    message.ts(), message.userId(), resolvedUserName,
                    cleanText, message.channelId(), System.currentTimeMillis(), message.threadTs(),
                    Map.copyOf(metadata));
            dispatch(incoming, new SlackMessageResponder(client, message.channelId(), threadId));
        }

        private SlackApiClient.SlackUser resolveSlackUser(String userId) {
            if (userId == null || userId.isBlank()) {
                return null;
            }
            try {
                return client.getUsers().stream()
                        .filter(u -> userId.equals(u.id()))
                        .findFirst()
                        .orElse(null);
            } catch (Exception ignored) {
                return null;
            }
        }

        private static String resolveUserName(String userId, SlackApiClient.SlackUser user) {
            if (user != null) {
                if (user.name() != null && !user.name().isBlank()) return user.name();
                if (user.realName() != null && !user.realName().isBlank()) return user.realName();
            }
            return "User" + userId;
        }

        @Override public void onReady() { markReady(); }
        @Override public void onError(Throwable error) { recordError(error); }
    }

    public static final class WhatsAppHarnessAdapter extends BaseHarnessAdapter implements WhatsAppApiClient.WhatsAppMessageHandler {
        private final DefaultWhatsAppApiClient client;
        private final String accessToken;
        private final String phoneNumberId;
        private final String verifyToken;
        private final String appSecret;
        private final Set<String> allowedPhones;
        private final boolean allowAllInbound;
        private final Set<String> seenMessageIds = Collections.newSetFromMap(
                Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, false) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                        return size() > 500;
                    }
                }));

        WhatsAppHarnessAdapter(
                StoredChannelConnection connection,
                Map<String, Object> settings,
                Map<String, String> secrets,
                HarnessChannelExecutor executor,
                DefaultWhatsAppApiClient client) {
            super(connection, executor);
            this.client = client;
            this.accessToken = secrets.get("accessToken");
            this.phoneNumberId = string(settings, "phoneNumberId");
            this.verifyToken = secrets.get("verifyToken");
            this.appSecret = secrets.get("appSecret");
            this.allowedPhones = new HashSet<>(strings(settings, "allowedPhoneNumbers"));
            this.allowAllInbound = bool(settings, "allowAllInbound");
        }

        @Override public String getChannelName() { return "whatsapp"; }
        public String getPhoneNumberId() { return phoneNumberId; }
        public DefaultWhatsAppApiClient getApiClient() { return client; }

        public void processWebhookPayload(Map<String, Object> payload) {
            if (!running) throw new IllegalStateException("WhatsApp connection is not running");
            client.processWebhookPayload(payload);
        }

        @Override
        public void start() {
            if (running) return;
            if (!client.validateCredentials(accessToken, phoneNumberId)) {
                String detail = client.getLastValidationError();
                throw new IllegalStateException(detail != null && !detail.isBlank()
                        ? detail : "WhatsApp rejected the configured credentials");
            }
            lastError = null;
            ready = false;
            client.addMessageHandler(this);
            client.start(accessToken, phoneNumberId, verifyToken, appSecret);
            running = true;
        }

        @Override
        public void stop() {
            running = false;
            ready = false;
            client.removeMessageHandler(this);
            client.stop();
        }

        @Override
        public DeliveryResult send(String target, String content) {
            if (!running) throw new IllegalStateException("WhatsApp connection is not running");
            client.sendTextMessage(target, content);
            return DeliveryResult.accepted("WhatsApp accepted the message");
        }

        @Override
        public void onMessage(WhatsAppApiClient.WhatsAppMessage message) {
            if (message.id() != null && !message.id().isBlank() && !seenMessageIds.add(message.id())) {
                log.debug("WhatsApp channel '{}' ignored duplicate webhook retry for id={}",
                        connection.name(), message.id());
                return;
            }
            String cleanFrom = cleanPhone(message.from());
            boolean allowed = allowAllInbound || allowedPhones.stream()
                    .anyMatch(a -> cleanPhone(a).equals(cleanFrom));
            if (!allowed) {
                log.info("WhatsApp channel '{}' skipped message from phone={} (not in allowedPhoneNumbers; add +{} or enable allowAllInbound)",
                        connection.name(), cleanFrom, cleanFrom);
                return;
            }
            if (message.text() == null || message.text().isBlank()) {
                log.info("WhatsApp channel '{}' skipped empty-text message from phone={}",
                        connection.name(), cleanFrom);
                return;
            }
            log.info("WhatsApp channel '{}' dispatching message from phone={} (len={})",
                    connection.name(), cleanFrom, message.text().length());
            IncomingMessage incoming = new IncomingMessage(
                    message.id(), cleanFrom,
                    message.fromName() != null && !message.fromName().isBlank() ? message.fromName() : cleanFrom,
                    message.text(), phoneNumberId, message.timestamp(), message.messageId(),
                    Map.of("phone_number", message.from()));
            String replyTo = message.messageId();
            String recipient = message.from();
            dispatch(incoming, new MessageResponder() {
                @Override public void reply(OutgoingMessage msg) {
                    if (replyTo != null && !replyTo.isBlank()) {
                        client.sendReply(recipient, msg.content(), replyTo);
                    } else {
                        client.sendTextMessage(recipient, msg.content());
                    }
                }
                @Override public void replyError(String error) {
                    client.sendTextMessage(recipient, "Error: " + error);
                }
                @Override public void typing() {}
            });
            client.markAsRead(message.messageId());
        }

        @Override public void onStatusUpdate(String messageId, String status, String recipientId) {}
        @Override public void onReady() { markReady(); }
        @Override public void onError(Throwable error) { recordError(error); }

        private static String cleanPhone(String phone) {
            return phone == null ? "" : phone.replaceAll("[^0-9]", "");
        }
    }

    public static final class TelegramHarnessAdapter extends BaseHarnessAdapter {
        private final TelegramApiClient client;
        private final Set<Long> allowedChats;
        private final boolean allowAllInbound;
        private final TelegramRuntimeStateStore stateStore;
        private final TelegramPairingRegistry pairings;
        private final TelegramBotLeaseRegistry leaseRegistry;
        private TelegramPoller poller;
        private TelegramBotLeaseRegistry.Lease lease;
        private TelegramApiClient.TelegramBotIdentity identity;
        private TelegramApiClient.TelegramWebhookInfo webhookInfo;
        private volatile Instant lastSuccessfulPoll;
        private volatile Instant lastUpdateAt;
        private volatile int consecutiveFailures;
        private volatile Integer lastErrorCode;

        TelegramHarnessAdapter(
                StoredChannelConnection connection,
                Map<String, Object> settings,
                Map<String, String> secrets,
                HarnessChannelExecutor executor,
                TelegramApiClient client,
                Path telegramStateDirectory,
                ObjectMapper mapper,
                TelegramPairingRegistry pairings,
                TelegramBotLeaseRegistry leaseRegistry) {
            super(connection, executor);
            this.client = client;
            this.allowedChats = new HashSet<>(longs(settings, "allowedChatIds"));
            this.allowAllInbound = bool(settings, "allowAllInbound");
            this.pairings = pairings;
            this.leaseRegistry = leaseRegistry;
            try {
                this.stateStore = new TelegramRuntimeStateStore(
                        telegramStateDirectory.resolve(connection.name() + ".json"), mapper);
            } catch (java.io.IOException e) {
                throw new IllegalStateException("Could not load Telegram checkpoint", e);
            }
        }

        @Override public String getChannelName() { return "telegram"; }
        public String botUsername() { return identity == null ? null : identity.username(); }
        public void addAllowedChat(long chatId) {
            allowedChats.add(chatId);
            if (poller != null) poller.addAllowedChat(chatId);
        }

        @Override
        public void start() {
            if (running) return;
            identity = client.getMe();
            webhookInfo = client.getWebhookInfo();
            if (webhookInfo.configured()) {
                throw new IllegalStateException("Telegram webhook is active on "
                        + webhookInfo.redactedHost() + "; delete it before enabling polling");
            }
            if (leaseRegistry != null) lease = leaseRegistry.acquire(identity.id(), connection.name());
            TelegramRuntimeStateStore.State state = stateStore.forBot(identity.id());
            if (!state.initialized()) {
                List<TelegramApiClient.TelegramUpdate> tail = client.getUpdates(-1L, 1, 0, List.of("message"));
                long next = tail.stream().mapToLong(TelegramApiClient.TelegramUpdate::updateId)
                        .max().stream().map(id -> id + 1L).findFirst().orElse(0L);
                stateStore.initialize(identity.id(), next);
            }
            TelegramPoller.OffsetStore offsets = new TelegramPoller.OffsetStore() {
                @Override public long nextOffset() { return stateStore.forBot(identity.id()).nextOffset(); }
                @Override public void advance(long nextOffset, Instant updateAt) {
                    stateStore.advance(identity.id(), nextOffset, updateAt);
                }
            };
            poller = new TelegramPoller(
                    client, this::dispatch, allowedChats, 1000, 30, offsets,
                    new TelegramPoller.Listener() {
                        @Override public boolean intercept(TelegramApiClient.TelegramMessage message) {
                            return pairings != null && pairings.intercept(connection.name(), message, client);
                        }
                        @Override public void onPollSuccess(long nextOffset, boolean receivedUpdate) {
                            lastSuccessfulPoll = Instant.now();
                            if (receivedUpdate) lastUpdateAt = lastSuccessfulPoll;
                            consecutiveFailures = 0;
                            lastErrorCode = null;
                            markReady();
                        }
                        @Override public void onPollError(Throwable error) {
                            consecutiveFailures++;
                            if (error instanceof TelegramApiClient.TelegramApiException api) {
                                lastErrorCode = api.errorCode();
                            }
                            recordError(error);
                        }
                        @Override public void onStopped() { releaseLease(); }
                    });
            poller.setAllowAllChats(allowAllInbound);
            poller.start();
            running = true;
            markReady();
        }

        @Override
        public void stop() {
            running = false;
            ready = false;
            if (poller != null) {
                poller.stop();
                poller = null;
            }
            releaseLease();
        }

        private synchronized void releaseLease() {
            if (lease != null) {
                lease.close();
                lease = null;
            }
        }

        @Override
        public DeliveryResult send(String target, String content) {
            if (!running) throw new IllegalStateException("Telegram connection is not running");
            client.sendMessage(target, content);
            return DeliveryResult.accepted("Telegram accepted the message");
        }

        public TelegramWebhookInfoView webhookInfo() {
            TelegramApiClient.TelegramWebhookInfo info = client.getWebhookInfo();
            webhookInfo = info;
            return new TelegramWebhookInfoView(
                    info.configured(), info.redactedHost(), info.pendingUpdateCount(), info.lastErrorMessage());
        }

        public TelegramWebhookInfoView deleteWebhook(boolean dropPendingUpdates) {
            client.deleteWebhook(dropPendingUpdates);
            return webhookInfo();
        }

        public TelegramDiagnosticsView diagnostics() {
            TelegramRuntimeStateStore.State state = stateStore.current();
            return new TelegramDiagnosticsView(
                    connection.name(),
                    identity == null ? null : identity.id(),
                    identity == null ? null : identity.username(),
                    poller != null && poller.isRunning(),
                    isReady(),
                    state == null ? 0L : state.nextOffset(),
                    state == null ? null : state.persistedAt(),
                    lastSuccessfulPoll,
                    lastUpdateAt,
                    consecutiveFailures,
                    lastErrorCode,
                    lastError,
                    webhookInfo != null && webhookInfo.configured(),
                    webhookInfo == null ? null : webhookInfo.redactedHost(),
                    webhookInfo == null ? 0 : webhookInfo.pendingUpdateCount(),
                    pairings == null ? 0 : pairings.activeCount(connection.name()));
        }
    }

    static final class EmailHarnessAdapter extends BaseHarnessAdapter implements EmailClient.EmailMessageHandler {
        private final EmailClient client;
        private final EmailClient.EmailConfig emailConfig;
        private final Set<String> allowedSenders;
        private final boolean allowAllInbound;

        EmailHarnessAdapter(
                StoredChannelConnection connection,
                Map<String, Object> settings,
                Map<String, String> secrets,
                HarnessChannelExecutor executor,
                EmailClient client) {
            super(connection, executor);
            this.client = client;
            this.emailConfig = new EmailClient.EmailConfig(
                    string(settings, "imapHost"),
                    integer(settings, "imapPort", 993),
                    string(settings, "username"),
                    secrets.get("password"),
                    "imaps", true, true,
                    string(settings, "smtpHost"),
                    integer(settings, "smtpPort", 587),
                    string(settings, "fromAddress"),
                    stringOrDefault(settings, "fromName", "Kompile"),
                    integer(settings, "pollIntervalSeconds", 60),
                    string(settings, "trustedAuthenticationServer"),
                    stringOrDefault(settings, "imapFolder", "INBOX"));
            this.allowedSenders = new HashSet<>();
            strings(settings, "allowedSenders").forEach(s -> allowedSenders.add(s.trim().toLowerCase(Locale.ROOT)));
            this.allowAllInbound = bool(settings, "allowAllInbound");
        }

        @Override public String getChannelName() { return "email"; }

        @Override
        public void start() {
            if (running) return;
            lastError = null;
            ready = false;
            client.addMessageHandler(this);
            client.start(emailConfig);
            if (!client.isRunning()) {
                client.removeMessageHandler(this);
                throw new IllegalStateException(
                        lastError != null && !lastError.isBlank()
                                ? lastError
                                : "Email client could not connect");
            }
            running = true;
        }

        @Override
        public void stop() {
            running = false;
            ready = false;
            client.removeMessageHandler(this);
            client.stop();
        }

        @Override
        public DeliveryResult send(String target, String content) {
            return send(target, null, content);
        }

        @Override
        public DeliveryResult send(String target, String subject, String content) {
            if (!running) throw new IllegalStateException("Email connection is not running");
            String body = content == null ? "" : content;
            String resolvedSubject = resolveEmailSubject(subject, body);
            if ((subject == null || subject.isBlank()) && body.stripLeading().startsWith("Subject:")) {
                body = stripLeadingSubjectLine(body);
            }
            client.sendEmail(target, resolvedSubject, body);
            return DeliveryResult.accepted("Email accepted the message");
        }

        static String resolveEmailSubject(String explicitSubject, String content) {
            String clean = sanitizeSubject(explicitSubject);
            if (!clean.isEmpty()) {
                return clean;
            }
            if (content != null && !content.isBlank()) {
                for (String rawLine : content.split("\\R")) {
                    String line = rawLine.trim();
                    if (line.isEmpty()) continue;
                    if (line.regionMatches(true, 0, "Subject:", 0, 8)) {
                        String fromHeader = sanitizeSubject(line.substring(8));
                        if (!fromHeader.isEmpty()) return fromHeader;
                    }
                    if (line.startsWith("#")) {
                        String heading = sanitizeSubject(line.replaceFirst("^#+\\s*", ""));
                        if (!heading.isEmpty()) return heading;
                    }
                    if (line.startsWith("**") && line.endsWith("**") && line.length() > 4) {
                        String bold = sanitizeSubject(line.substring(2, line.length() - 2));
                        if (!bold.isEmpty()) return bold;
                    }
                    break;
                }
            }
            return "Kompile message";
        }

        private static String stripLeadingSubjectLine(String content) {
            String trimmed = content.stripLeading();
            int nl = trimmed.indexOf('\n');
            if (nl < 0) return "";
            return trimmed.substring(nl + 1).stripLeading();
        }

        private static String sanitizeSubject(String raw) {
            if (raw == null) return "";
            String single = raw.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
            return single.length() <= 160 ? single : single.substring(0, 157) + "...";
        }

        @Override
        public void onMessage(EmailClient.EmailMessage message) {
            if (!message.authenticatedSender()) {
                log.info("Email channel '{}' skipped unauthenticated message from {}",
                        connection.name(), message.from());
                return;
            }
            String fromLower = message.from() == null ? "" : message.from().trim().toLowerCase(Locale.ROOT);
            if (!allowAllInbound && !allowedSenders.contains(fromLower)) {
                log.info("Email channel '{}' skipped message from non-allowlisted sender {}",
                        connection.name(), message.from());
                return;
            }
            String body = message.body() != null && !message.body().isEmpty() ? message.body() : message.bodyText();
            if (body == null || body.isEmpty()) {
                log.info("Email channel '{}' skipped empty-body message from {}",
                        connection.name(), message.from());
                return;
            }
            log.info("Email channel '{}' dispatching message from {} (subject='{}', len={})",
                    connection.name(), message.from(),
                    message.subject() == null ? "" : message.subject(), body.length());
            String subject = message.subject() != null ? message.subject() : "";
            String prompt = subject.isEmpty() ? body : "Subject: " + subject + "\n\n" + body;
            String convKey = message.references() != null && !message.references().isBlank()
                    ? message.references().trim().split("\\s+")[0]
                    : (message.inReplyTo() != null && !message.inReplyTo().isBlank()
                            ? message.inReplyTo() : message.messageId());
            IncomingMessage incoming = new IncomingMessage(
                    message.messageId(), message.from(),
                    message.fromName() != null ? message.fromName() : message.from(),
                    prompt, "email", message.timestamp(), message.inReplyTo(),
                    Map.of("subject", subject, "reply_to", message.from(), "conversation_key", convKey));
            client.markAsRead(message.messageId());
            dispatch(incoming, new EmailMessageResponder(client, message.from(), message.subject(), message.messageId()));
        }

        @Override public void onReady() { markReady(); }
        @Override public void onError(Throwable error) { recordError(error); }
    }

    private static String string(Map<String, Object> settings, String name) {
        Object value = settings.get(name);
        return value == null ? null : String.valueOf(value);
    }

    private static String stringOrDefault(Map<String, Object> settings, String name, String fallback) {
        String value = string(settings, name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static int integer(Map<String, Object> settings, String name, int fallback) {
        Object value = settings.get(name);
        if (value == null) return fallback;
        if (value instanceof Number n) return n.intValue();
        return Integer.parseInt(String.valueOf(value).trim());
    }

    private static boolean bool(Map<String, Object> settings, String name) {
        return Boolean.TRUE.equals(settings.get(name));
    }

    private static List<String> strings(Map<String, Object> settings, String name) {
        Object value = settings.get(name);
        if (!(value instanceof Collection<?> values)) return List.of();
        return values.stream().map(String::valueOf).toList();
    }

    private static List<Long> longs(Map<String, Object> settings, String name) {
        Object value = settings.get(name);
        if (!(value instanceof Collection<?> values)) return List.of();
        return values.stream()
                .map(v -> v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v)))
                .toList();
    }
}
