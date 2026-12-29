/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.channel.runtime;

import ai.kompile.channel.api.ChannelChatEngine;
import ai.kompile.channel.api.ChannelConnectionRequest;
import ai.kompile.channel.api.ChannelConnectionUpdate;
import ai.kompile.channel.api.ChannelConnectionView;
import ai.kompile.channel.api.ChannelConnectionView.RuntimeState;
import ai.kompile.channel.api.ChannelEngineDescriptor;
import ai.kompile.channel.api.ChannelProviderAuthView;
import ai.kompile.channel.api.ChannelProviderDescriptor;
import ai.kompile.channel.api.ChannelTestRequest;
import ai.kompile.channel.api.ChannelTestResult;
import ai.kompile.channel.api.ChannelType;
import ai.kompile.channel.api.TelegramDiagnosticsView;
import ai.kompile.channel.api.TelegramPairingApprovalRequest;
import ai.kompile.channel.api.TelegramPairingStartView;
import ai.kompile.channel.api.TelegramPairingView;
import ai.kompile.channel.api.TelegramWebhookInfoView;
import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.gateway.core.gateway.channel.ChannelAdapter;
import ai.kompile.gateway.core.gateway.channel.ChannelManager;
import ai.kompile.gateway.core.gateway.channel.DefaultTelegramApiClient;
import ai.kompile.kclaw.gateway.integration.ChannelConnectionStore;
import ai.kompile.kclaw.gateway.integration.ChannelProviderCatalog;
import ai.kompile.kclaw.gateway.integration.StoredChannelConnection;
import ai.kompile.kclaw.gateway.telegram.TelegramBotLeaseRegistry;
import ai.kompile.kclaw.gateway.telegram.TelegramPairingRegistry;
import ai.kompile.kclaw.gateway.telegram.TelegramRuntimeStateStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Slim, ML-free channel integration control plane and live runtime supervisor for the
 * Kompile Harness environment ({@code kompile-app-chat-harness} and standalone CLI).
 *
 * <p>Persists to the exact same {@code <dataDir>/kclaw/channel-connections.json} and
 * {@code <dataDir>/config/oauth-encryption.key} as the admin server so connections
 * created in CLI, Web Harness, or Admin Console stay interoperable.</p>
 */
@Slf4j
public final class HarnessChannelService implements AutoCloseable {

    private static final Pattern CONNECTION_NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,62}");
    private static final Duration STARTUP_GRACE = Duration.ofSeconds(60);

    private final Path dataDir;
    private final ObjectMapper mapper;
    private final ChannelConnectionStore store;
    private final ChannelProviderCatalog catalog;
    private final ChannelSecretCipher cipher;
    private final SharedIntegrationCredentialReader sharedIntegrationCredentials;
    private final HarnessChannelExecutor executor;
    private final HarnessChannelAdapters.ClientFactory clientFactory;
    private final ChannelManager channelManager;
    private final TelegramPairingRegistry pairings;
    private final TelegramBotLeaseRegistry leases;
    private final Function<String, String> environment;
    private final Map<String, String> runtimeErrors = new ConcurrentHashMap<>();
    private final Map<String, Instant> runtimeStartedAt = new ConcurrentHashMap<>();
    private final Map<String, String> runtimeCredentialRevisions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService supervisor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "harness-channel-supervisor");
                t.setDaemon(true);
                return t;
            });
    private final AtomicBoolean supervisorStarted = new AtomicBoolean();

    public HarnessChannelService(
            Path dataDir,
            HarnessChannelExecutor executor) throws IOException {
        this(dataDir, executor, HarnessChannelAdapters.ClientFactory.DEFAULT, System::getenv, null);
    }

    public HarnessChannelService(
            Path dataDir,
            HarnessChannelExecutor executor,
            HarnessChannelAdapters.ClientFactory clientFactory,
            Function<String, String> environment,
            String configuredEncryptionKey) throws IOException {
        this.dataDir = dataDir;
        this.mapper = JsonUtils.standardMapper();
        this.store = new ChannelConnectionStore(
                dataDir.resolve("kclaw").resolve("channel-connections.json"), mapper);
        this.catalog = new ChannelProviderCatalog();
        this.cipher = new ChannelSecretCipher(dataDir, configuredEncryptionKey);
        this.sharedIntegrationCredentials = new SharedIntegrationCredentialReader(dataDir, mapper);
        this.executor = executor;
        this.clientFactory = clientFactory != null ? clientFactory : HarnessChannelAdapters.ClientFactory.DEFAULT;
        this.channelManager = new ChannelManager();
        this.pairings = new TelegramPairingRegistry();
        this.leases = new TelegramBotLeaseRegistry();
        this.environment = environment != null ? environment : ignored -> null;
    }

    public void startSupervisor() {
        if (!supervisorStarted.compareAndSet(false, true)) return;
        restoreEnabledConnections();
        supervisor.scheduleWithFixedDelay(() -> {
            try {
                restoreEnabledConnections();
            } catch (RuntimeException ignored) {
                // Per-connection errors are surfaced in runtimeErrors.
            }
        }, 15L, 15L, TimeUnit.SECONDS);
    }

    public synchronized void restoreEnabledConnections() {
        store.list().stream()
                .filter(StoredChannelConnection::enabled)
                .forEach(conn -> startConnection(conn, false));
    }

    public List<ChannelProviderDescriptor> providers() {
        return catalog.providers();
    }

    public ChannelProviderAuthView providerAuth(String providerId) {
        ChannelProviderDescriptor descriptor = catalog.require(providerId);
        SharedIntegrationCredentialReader.SharedCredential shared =
                sharedIntegrationCredentials.readForChannelProvider(descriptor.id());
        Map<String, String> resolvedSources = new LinkedHashMap<>();
        Set<String> missing = new LinkedHashSet<>();
        boolean hasSharedIntegration = false;
        for (ChannelProviderDescriptor.Field field : descriptor.secrets()) {
            String sharedVal = shared == null ? null : clean(shared.secrets().get(field.name()));
            if (sharedVal != null) {
                String label = shared.credentialName() == null || shared.credentialName().isBlank()
                        ? descriptor.id()
                        : descriptor.id() + ":" + shared.credentialName();
                resolvedSources.put(field.name(), "integration:" + label);
                hasSharedIntegration = true;
                continue;
            }
            String hint = field.environmentHint();
            String val = hint == null || hint.isBlank() ? null : clean(environment.apply(hint));
            if (val != null) {
                resolvedSources.put(field.name(), "environment:" + hint);
            } else if (field.required()) {
                missing.add(field.name());
            }
        }
        String guidance = hasSharedIntegration
                ? "Credentials from Kompile Integrations (" + descriptor.id()
                        + ") are reused automatically; leave those fields blank or paste a value to override."
                : "Provide secrets directly (stored encrypted locally) or connect "
                        + descriptor.displayName() + " in Kompile Integrations to share credentials automatically.";
        return new ChannelProviderAuthView(
                descriptor.id(),
                ChannelProviderAuthView.Mode.MANUAL_SECRET,
                false, hasSharedIntegration, hasSharedIntegration,
                List.of(), List.of(),
                Set.copyOf(missing),
                Map.copyOf(resolvedSources),
                guidance);
    }

    public List<ChannelEngineDescriptor> engines() {
        boolean ready = executor.isAvailable();
        return List.of(
                new ChannelEngineDescriptor(
                        ChannelChatEngine.KOMPILE_CLI,
                        "Kompile CLI Harness",
                        "Runs inbound channel messages through the Kompile CLI harness (`kompile exec --json`).",
                        true,
                        true,
                        ready,
                        ready ? "ready" : "kompile CLI binary or jar not found"));
    }

    public record ChatSessionOption(
            String sessionId,
            boolean live,
            String title,
            String workingDirectory,
            long lastModifiedMillis) {}

    public List<ChatSessionOption> listAvailableChatSessions() {
        Path conversationsDir = dataDir.resolve("conversations");
        List<String> liveIds = SessionChannelInbox.listLiveSessions(conversationsDir);
        Map<String, ChatSessionSummary> summaries = new LinkedHashMap<>();
        try {
            if (Files.isDirectory(conversationsDir)) {
                for (ChatSessionSummary summary : new KompileAdapter(conversationsDir).list()) {
                    if (summary != null && summary.sessionId() != null) {
                        summaries.put(summary.sessionId(), summary);
                    }
                }
            }
        } catch (IOException ignored) {
            // Fall through with live sessions only.
        }
        List<ChatSessionOption> options = new ArrayList<>();
        for (String id : liveIds) {
            ChatSessionSummary s = summaries.remove(id);
            options.add(new ChatSessionOption(
                    id,
                    true,
                    s == null ? null : s.title(),
                    s == null ? null : s.workingDirectory(),
                    s == null ? System.currentTimeMillis() : s.lastModifiedMillis()));
            if (options.size() >= 25) return List.copyOf(options);
        }
        for (ChatSessionSummary s : summaries.values()) {
            options.add(new ChatSessionOption(
                    s.sessionId(),
                    false,
                    s.title(),
                    s.workingDirectory(),
                    s.lastModifiedMillis()));
            if (options.size() >= 25) break;
        }
        return List.copyOf(options);
    }

    public List<ChannelConnectionView> list() {
        return store.list().stream().map(this::view).toList();
    }

    public ChannelConnectionView get(String name) {
        return view(require(name));
    }

    public synchronized ChannelConnectionView create(ChannelConnectionRequest request) {
        if (request == null) throw new IllegalArgumentException("Channel connection request is required");
        String name = normalizeName(request.name());
        if (store.get(name).isPresent()) {
            throw new ChannelConnectionConflictException("Channel connection already exists: " + name);
        }
        String providerId = catalog.normalizeProviderId(request.providerId());
        Map<String, Object> rawSettings = mergeSharedSettingDefaults(providerId, request.settings());
        Map<String, Object> settings = catalog.normalizeSettings(providerId, rawSettings);
        Map<String, String> plainSecrets = sanitizeSecrets(request.secrets());
        ChannelChatEngine engine = request.engine() != null ? request.engine() : ChannelChatEngine.KOMPILE_CLI;
        requireSupportedEngine(engine);
        String agentId = normalizeAgentId(request.agentId());
        String model = clean(request.model());

        Map<String, String> resolvedSecrets = resolveSecrets(providerId, plainSecrets);
        catalog.validateSecrets(providerId, resolvedSecrets);

        Instant now = Instant.now();
        ChannelType channelType = request.channelType() != null ? request.channelType() : ChannelType.RESPOND;
        StoredChannelConnection connection = new StoredChannelConnection(
                UUID.randomUUID(), name, providerId, engine, agentId, model,
                request.enabled(), settings, encryptSecrets(plainSecrets), now, now, channelType);
        store.save(connection);
        if (connection.enabled()) {
            startConnection(connection, true);
        }
        return view(connection);
    }

    public synchronized ChannelConnectionView update(String name, ChannelConnectionUpdate update) {
        if (update == null) throw new IllegalArgumentException("Channel connection update is required");
        StoredChannelConnection current = require(name);
        Map<String, Object> mergedSettings = update.settings() != null
                ? catalog.normalizeSettings(current.providerId(), update.settings())
                : current.settings();
        Map<String, String> plainSecrets = decryptSecrets(current.encryptedSecrets());
        if (update.secrets() != null) {
            plainSecrets.putAll(sanitizeSecrets(update.secrets()));
        }
        Map<String, String> resolvedSecrets = resolveSecrets(current.providerId(), plainSecrets);
        catalog.validateSecrets(current.providerId(), resolvedSecrets);

        ChannelChatEngine engine = update.engine() != null ? update.engine() : current.engine();
        requireSupportedEngine(engine);
        String agentId = update.agentId() != null ? normalizeAgentId(update.agentId()) : current.agentId();
        String model = update.model() != null ? clean(update.model()) : current.model();
        boolean enabled = update.enabled() != null ? update.enabled() : current.enabled();
        ChannelType channelType = update.channelType() != null ? update.channelType() : current.channelType();

        StoredChannelConnection updated = new StoredChannelConnection(
                current.id(), current.name(), current.providerId(), engine, agentId, model,
                enabled, mergedSettings, encryptSecrets(plainSecrets), current.createdAt(), Instant.now(), channelType);
        store.save(updated);
        if (updated.enabled()) {
            startConnection(updated, true);
        } else {
            stopConnection(updated.name());
        }
        return view(updated);
    }

    public synchronized ChannelConnectionView enable(String name) {
        StoredChannelConnection current = require(name);
        StoredChannelConnection enabled = new StoredChannelConnection(
                current.id(), current.name(), current.providerId(), current.engine(),
                current.agentId(), current.model(), true,
                current.settings(), current.encryptedSecrets(), current.createdAt(), Instant.now(),
                current.channelType());
        store.save(enabled);
        startConnection(enabled, true);
        return view(enabled);
    }

    public synchronized ChannelConnectionView disable(String name) {
        StoredChannelConnection current = require(name);
        stopConnection(current.name());
        StoredChannelConnection disabled = new StoredChannelConnection(
                current.id(), current.name(), current.providerId(), current.engine(),
                current.agentId(), current.model(), false,
                current.settings(), current.encryptedSecrets(), current.createdAt(), Instant.now(),
                current.channelType());
        store.save(disabled);
        return view(disabled);
    }

    public ChannelTestResult test(String name, ChannelTestRequest request) {
        StoredChannelConnection connection = require(name);
        if (request == null || request.target() == null || request.target().isBlank()) {
            throw new IllegalArgumentException("target is required");
        }
        String message = request.message() == null || request.message().isBlank()
                ? "Kompile harness channel test message"
                : request.message();
        ChannelAdapter adapter = channelManager.getConnectionAdapter(connection.name())
                .orElseThrow(() -> new IllegalStateException("Channel connection is not running: " + connection.name()));
        ChannelAdapter.DeliveryResult delivery = adapter.send(
                request.target().trim(), request.subject(), message);
        return new ChannelTestResult(delivery.accepted(), delivery.message());
    }

    public ChannelTestResult deliver(String name, ChannelTestRequest request) {
        StoredChannelConnection connection = require(name);
        if (!Boolean.TRUE.equals(connection.settings().get("allowHarnessSend"))) {
            throw new IllegalStateException("Harness delivery is not enabled on connection: " + connection.name());
        }
        if (request == null || request.target() == null || request.target().isBlank()) {
            throw new IllegalArgumentException("target is required");
        }
        if (!isAllowlistedTarget(connection, request.target().trim())) {
            throw new IllegalStateException("Target is not in the explicit allowlist for connection: " + connection.name());
        }
        return test(name, request);
    }

    public synchronized void disconnect(String name) {
        StoredChannelConnection current = require(name);
        stopConnection(current.name());
        if ("telegram".equals(current.providerId())) {
            try {
                new TelegramRuntimeStateStore(telegramStateDir().resolve(current.name() + ".json"), mapper).delete();
            } catch (IOException ignored) {
                // Best effort cleanup.
            }
        }
        store.delete(current.name());
    }

    public TelegramPairingStartView startTelegramPairing(String name) {
        HarnessChannelAdapters.TelegramHarnessAdapter tg = requireTelegramAdapter(name);
        return pairings.start(normalizeName(name), tg.botUsername());
    }

    public TelegramPairingView telegramPairing(String name, String pairingId) {
        require(name);
        return pairings.get(normalizeName(name), pairingId);
    }

    public synchronized ChannelConnectionView approveTelegramPairing(
            String name, String pairingId, TelegramPairingApprovalRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("expectedChatId is required");
        }
        StoredChannelConnection current = require(name);
        long chatId = pairings.approve(current.name(), pairingId, request.expectedChatId()).chatId();
        Map<String, Object> nextSettings = new LinkedHashMap<>(current.settings());
        List<Long> allowed = new ArrayList<>();
        Object existing = nextSettings.get("allowedChatIds");
        if (existing instanceof Collection<?> items) {
            for (Object item : items) {
                allowed.add(item instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(item)));
            }
        }
        if (!allowed.contains(chatId)) allowed.add(chatId);
        nextSettings.put("allowedChatIds", List.copyOf(allowed));
        StoredChannelConnection updated = new StoredChannelConnection(
                current.id(), current.name(), current.providerId(), current.engine(),
                current.agentId(), current.model(), current.enabled(),
                Map.copyOf(nextSettings), current.encryptedSecrets(), current.createdAt(), Instant.now(),
                current.channelType());
        store.save(updated);
        channelManager.getConnectionAdapter(current.name()).ifPresent(adapter -> {
            if (adapter instanceof HarnessChannelAdapters.TelegramHarnessAdapter tg) {
                tg.addAllowedChat(chatId);
            }
        });
        return view(updated);
    }

    public void cancelTelegramPairing(String name, String pairingId) {
        pairings.cancel(normalizeName(name), pairingId);
    }

    public TelegramDiagnosticsView telegramDiagnostics(String name) {
        return requireTelegramAdapter(name).diagnostics();
    }

    public TelegramWebhookInfoView telegramWebhookInfo(String name) {
        StoredChannelConnection conn = require(name);
        if (!"telegram".equals(conn.providerId())) {
            throw new IllegalArgumentException("Connection is not a Telegram channel: " + name);
        }
        var active = channelManager.getConnectionAdapter(conn.name()).orElse(null);
        if (active instanceof HarnessChannelAdapters.TelegramHarnessAdapter tg) {
            return tg.webhookInfo();
        }
        Map<String, String> secrets = resolveSecrets("telegram", decryptSecrets(conn.encryptedSecrets()));
        var info = clientFactory.telegramClient(secrets.get("botToken")).getWebhookInfo();
        return new TelegramWebhookInfoView(
                info.configured(), info.redactedHost(), info.pendingUpdateCount(), info.lastErrorMessage());
    }

    public TelegramWebhookInfoView deleteTelegramWebhook(String name, boolean dropPendingUpdates) {
        StoredChannelConnection conn = require(name);
        if (!"telegram".equals(conn.providerId())) {
            throw new IllegalArgumentException("Connection is not a Telegram channel: " + name);
        }
        var active = channelManager.getConnectionAdapter(conn.name()).orElse(null);
        if (active instanceof HarnessChannelAdapters.TelegramHarnessAdapter tg) {
            return tg.deleteWebhook(dropPendingUpdates);
        }
        Map<String, String> secrets = resolveSecrets("telegram", decryptSecrets(conn.encryptedSecrets()));
        var client = clientFactory.telegramClient(secrets.get("botToken"));
        client.deleteWebhook(dropPendingUpdates);
        var info = client.getWebhookInfo();
        return new TelegramWebhookInfoView(
                info.configured(), info.redactedHost(), info.pendingUpdateCount(), info.lastErrorMessage());
    }

    /** Verify Meta WhatsApp webhook GET challenge across all running WhatsApp adapters. */
    public String verifyWhatsAppWebhook(String mode, String token, String challenge) {
        for (ChannelAdapter adapter : channelManager.getAdaptersByProvider("whatsapp")) {
            if (adapter instanceof HarnessChannelAdapters.WhatsAppHarnessAdapter wa) {
                String result = wa.getApiClient().verifyWebhook(mode, token, challenge);
                if (result != null) return result;
            }
        }
        return null;
    }

    /** Authenticate HMAC-SHA256 signature and dispatch WhatsApp webhook payload to matching adapter(s). */
    public WebhookDispatchOutcome handleWhatsAppWebhook(byte[] rawPayload, String signature) throws IOException {
        Map<String, HarnessChannelAdapters.WhatsAppHarnessAdapter> authorized = new LinkedHashMap<>();
        channelManager.getConnectionAdaptersByProvider("whatsapp").forEach((name, adapter) -> {
            if (adapter instanceof HarnessChannelAdapters.WhatsAppHarnessAdapter wa
                    && wa.getApiClient().verifyWebhookSignature(rawPayload, signature)) {
                authorized.put(name, wa);
            }
        });
        if (authorized.isEmpty()) {
            return WebhookDispatchOutcome.UNAUTHORIZED;
        }
        Map<String, Object> body = mapper.readValue(rawPayload, new TypeReference<Map<String, Object>>() {});
        Set<String> phoneNumberIds = extractWhatsAppPhoneIds(body);
        int dispatched = 0;
        for (HarnessChannelAdapters.WhatsAppHarnessAdapter wa : authorized.values()) {
            if (phoneNumberIds.isEmpty() || phoneNumberIds.contains(wa.getPhoneNumberId())) {
                wa.processWebhookPayload(body);
                dispatched++;
            }
        }
        return dispatched > 0 ? WebhookDispatchOutcome.ACCEPTED : WebhookDispatchOutcome.NOT_FOUND;
    }

    public enum WebhookDispatchOutcome { ACCEPTED, UNAUTHORIZED, NOT_FOUND }

    public List<ChannelManager.ChannelStatus> runtimeStatuses() {
        return channelManager.getStatus();
    }

    private HarnessChannelAdapters.TelegramHarnessAdapter requireTelegramAdapter(String name) {
        StoredChannelConnection conn = require(name);
        if (!"telegram".equals(conn.providerId())) {
            throw new IllegalArgumentException("Connection is not a Telegram channel: " + name);
        }
        ChannelAdapter adapter = channelManager.getConnectionAdapter(conn.name())
                .orElseThrow(() -> new IllegalStateException("Telegram connection is not running: " + conn.name()));
        if (!(adapter instanceof HarnessChannelAdapters.TelegramHarnessAdapter tg)) {
            throw new IllegalStateException("Connection is not a Telegram adapter: " + conn.name());
        }
        return tg;
    }

    private boolean startConnection(StoredChannelConnection connection, boolean replaceHealthy) {
        Map<String, String> resolved;
        String revision;
        try {
            resolved = resolveSecrets(connection.providerId(), decryptSecrets(connection.encryptedSecrets()));
            catalog.validateSecrets(connection.providerId(), resolved);
            revision = digest(resolved);
        } catch (RuntimeException e) {
            runtimeErrors.put(connection.name(), safeError(e));
            return false;
        }
        ChannelAdapter existing = channelManager.getConnectionAdapter(connection.name()).orElse(null);
        if (!replaceHealthy && existing != null && existing.isRunning()
                && existing.getLastError() == null
                && revision.equals(runtimeCredentialRevisions.get(connection.name()))) {
            Instant startedAt = runtimeStartedAt.get(connection.name());
            if (existing.isReady() || (startedAt != null && startedAt.plus(STARTUP_GRACE).isAfter(Instant.now()))) {
                runtimeErrors.remove(connection.name());
                return true;
            }
        }
        runtimeErrors.remove(connection.name());
        ChannelAdapter candidate = null;
        try {
            if (existing != null) {
                channelManager.unregisterAdapter(connection.name());
                runtimeStartedAt.remove(connection.name());
            }
            candidate = HarnessChannelAdapters.create(
                    connection, resolved, executor, clientFactory,
                    telegramStateDir(), mapper, pairings, leases);
            candidate.start();
            if (!candidate.isRunning()) {
                throw new IllegalStateException("Channel adapter did not reach RUNNING state");
            }
            channelManager.registerAdapter(connection.name(), candidate);
            runtimeStartedAt.put(connection.name(), Instant.now());
            runtimeCredentialRevisions.put(connection.name(), revision);
            return true;
        } catch (RuntimeException e) {
            if (candidate != null) {
                try { candidate.stop(); } catch (RuntimeException ignored) {}
            }
            runtimeErrors.put(connection.name(), safeError(e));
            return false;
        }
    }

    private void stopConnection(String name) {
        String normalized = normalizeName(name);
        channelManager.unregisterAdapter(normalized);
        runtimeErrors.remove(normalized);
        runtimeStartedAt.remove(normalized);
        runtimeCredentialRevisions.remove(normalized);
    }

    private ChannelConnectionView view(StoredChannelConnection connection) {
        boolean ready = channelManager.getConnectionAdapter(connection.name())
                .map(ChannelAdapter::isReady)
                .orElse(false);
        String error = runtimeErrors.get(connection.name());
        if (error == null) {
            error = channelManager.getConnectionAdapter(connection.name())
                    .map(ChannelAdapter::getLastError)
                    .orElse(null);
        }
        RuntimeState state = !connection.enabled()
                ? RuntimeState.DISABLED
                : error != null
                        ? RuntimeState.ERROR
                        : (ready ? RuntimeState.RUNNING : RuntimeState.STARTING);
        Set<String> configuredSecrets = new LinkedHashSet<>(connection.encryptedSecrets().keySet());
        configuredSecrets.addAll(sharedIntegrationCredentials.availableSecretFields(connection.providerId()));
        return new ChannelConnectionView(
                connection.id(), connection.name(), connection.providerId(),
                connection.engine(), connection.agentId(), connection.model(),
                connection.enabled(), state, connection.settings(),
                Set.copyOf(configuredSecrets),
                connection.createdAt(), connection.updatedAt(), error,
                connection.channelType());
    }

    private StoredChannelConnection require(String name) {
        String normalized = normalizeName(name);
        return store.get(normalized)
                .orElseThrow(() -> new ChannelConnectionNotFoundException(
                        "Channel connection does not exist: " + normalized));
    }

    private Map<String, String> resolveSecrets(String providerId, Map<String, String> explicit) {
        ChannelProviderDescriptor descriptor = catalog.require(providerId);
        SharedIntegrationCredentialReader.SharedCredential shared =
                sharedIntegrationCredentials.readForChannelProvider(descriptor.id());
        Map<String, String> resolved = new LinkedHashMap<>();
        for (ChannelProviderDescriptor.Field field : descriptor.secrets()) {
            String value = clean(explicit.get(field.name()));
            if (value == null && shared != null) {
                value = clean(shared.secrets().get(field.name()));
            }
            if (value == null && field.environmentHint() != null && !field.environmentHint().isBlank()) {
                value = clean(environment.apply(field.environmentHint()));
            }
            if (value != null) {
                resolved.put(field.name(), value);
            }
        }
        return resolved;
    }

    private Map<String, Object> mergeSharedSettingDefaults(String providerId, Map<String, Object> supplied) {
        SharedIntegrationCredentialReader.SharedCredential shared =
                sharedIntegrationCredentials.readForChannelProvider(providerId);
        if (shared == null || shared.defaultSettings().isEmpty()) {
            return supplied;
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.putAll(shared.defaultSettings());
        if (supplied != null) {
            supplied.forEach((k, v) -> {
                if (v != null && !(v instanceof String s && s.isBlank())) {
                    merged.put(k, v);
                }
            });
        }
        return merged;
    }

    private Map<String, String> encryptSecrets(Map<String, String> plain) {
        Map<String, String> encrypted = new LinkedHashMap<>();
        plain.forEach((k, v) -> {
            if (v != null && !v.isBlank()) encrypted.put(k, cipher.encrypt(v));
        });
        return Map.copyOf(encrypted);
    }

    private Map<String, String> decryptSecrets(Map<String, String> encrypted) {
        Map<String, String> plain = new LinkedHashMap<>();
        if (encrypted != null) {
            encrypted.forEach((k, v) -> {
                if (v != null && !v.isBlank()) plain.put(k, cipher.decrypt(v));
            });
        }
        return plain;
    }

    private static Map<String, String> sanitizeSecrets(Map<String, String> raw) {
        Map<String, String> cleanMap = new LinkedHashMap<>();
        if (raw != null) {
            raw.forEach((k, v) -> {
                String val = clean(v);
                if (k != null && !k.isBlank() && val != null) cleanMap.put(k.trim(), val);
            });
        }
        return cleanMap;
    }

    private static boolean isAllowlistedTarget(StoredChannelConnection connection, String target) {
        Map<String, Object> s = connection.settings();
        return switch (connection.providerId()) {
            case "telegram" -> containsString(s.get("allowedChatIds"), target);
            case "slack" -> containsString(s.get("allowedChannelIds"), target);
            case "discord" -> containsString(s.get("allowedChannelIds"), target);
            case "whatsapp" -> containsNormalizedPhone(s.get("allowedPhoneNumbers"), target);
            case "email" -> containsLower(s.get("allowedSenders"), target);
            default -> false;
        };
    }

    private static boolean containsString(Object list, String target) {
        if (!(list instanceof Collection<?> items)) return false;
        return items.stream().anyMatch(i -> target.equals(String.valueOf(i).trim()));
    }

    private static boolean containsNormalizedPhone(Object list, String target) {
        if (!(list instanceof Collection<?> items)) return false;
        String cleanTarget = target.replaceAll("[^0-9]", "");
        return items.stream().anyMatch(i -> String.valueOf(i).replaceAll("[^0-9]", "").equals(cleanTarget));
    }

    private static boolean containsLower(Object list, String target) {
        if (!(list instanceof Collection<?> items)) return false;
        String lower = target.toLowerCase(Locale.ROOT);
        return items.stream().anyMatch(i -> String.valueOf(i).trim().toLowerCase(Locale.ROOT).equals(lower));
    }

    @SuppressWarnings("unchecked")
    private static Set<String> extractWhatsAppPhoneIds(Map<String, Object> body) {
        Set<String> ids = new LinkedHashSet<>();
        Object entries = body.get("entry");
        if (!(entries instanceof List<?> entryList)) return ids;
        for (Object e : entryList) {
            if (!(e instanceof Map<?, ?> entry) || !(entry.get("changes") instanceof List<?> changes)) continue;
            for (Object c : changes) {
                if (!(c instanceof Map<?, ?> change) || !(change.get("value") instanceof Map<?, ?> value)) continue;
                if (value.get("metadata") instanceof Map<?, ?> meta && meta.get("phone_number_id") != null) {
                    ids.add(String.valueOf(meta.get("phone_number_id")));
                }
            }
        }
        return ids;
    }

    private Path telegramStateDir() {
        return dataDir.resolve("kclaw").resolve("telegram-state");
    }

    private static void requireSupportedEngine(ChannelChatEngine engine) {
        if (engine != ChannelChatEngine.KOMPILE_CLI) {
            throw new IllegalArgumentException(
                    "Slim harness channels support only KOMPILE_CLI engine (requested: " + engine + "). "
                            + "Pass --engine KOMPILE_CLI or omit --engine.");
        }
    }

    private static String normalizeName(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Connection name is required");
        String normalized = name.trim().toLowerCase(Locale.ROOT);
        if (!CONNECTION_NAME.matcher(normalized).matches()) {
            throw new IllegalArgumentException("Invalid connection name: " + name);
        }
        return normalized;
    }

    private static String normalizeAgentId(String agentId) {
        String cleaned = clean(agentId);
        return cleaned == null ? "coder" : cleaned;
    }

    private static String clean(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String safeError(Throwable e) {
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) return e.getClass().getSimpleName();
        return msg.length() <= 300 ? msg : msg.substring(0, 300);
    }

    private static String digest(Map<String, String> values) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            new TreeMap<>(values).forEach((k, v) -> {
                md.update(k.getBytes(StandardCharsets.UTF_8));
                md.update((byte) '=');
                md.update(v.getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            });
            return Base64.getEncoder().encodeToString(md.digest());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        supervisor.shutdownNow();
        channelManager.stopAll();
        executor.close();
    }

    public static final class ChannelConnectionNotFoundException extends RuntimeException {
        public ChannelConnectionNotFoundException(String message) { super(message); }
    }

    public static final class ChannelConnectionConflictException extends RuntimeException {
        public ChannelConnectionConflictException(String message) { super(message); }
    }
}
