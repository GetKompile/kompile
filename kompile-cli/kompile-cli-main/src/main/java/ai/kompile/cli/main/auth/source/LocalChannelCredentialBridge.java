/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.auth.source;

import ai.kompile.channel.api.ChannelCredentialView;
import ai.kompile.channel.runtime.ChannelSecretCipher;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.kclaw.gateway.integration.ChannelConnectionStore;
import ai.kompile.kclaw.gateway.integration.StoredChannelConnection;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Local bilateral bridge from Kompile's encrypted Channel connection store
 * ({@code <dataDir>/kclaw/channel-connections.json}) into Integrations status,
 * read-only source crawls, and Test Read previews for providers that exist as
 * both Channels and Integrations ({@code slack}, {@code discord}, {@code email}).
 *
 * <p>Reads directly from local disk without requiring a running admin server or
 * environment variables. Non-secret metadata methods never decrypt secrets.</p>
 */
public final class LocalChannelCredentialBridge {

    public static final Set<String> SHARED_PROVIDERS = Set.of("slack", "discord", "email");

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final Path dataDir;
    private final Path connectionsPath;

    private LocalChannelCredentialBridge(Path dataDir) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.connectionsPath = this.dataDir.resolve("kclaw").resolve("channel-connections.json");
    }

    public static LocalChannelCredentialBridge create() {
        return forDataDir(KompileHome.homeDirectory().toPath());
    }

    public static LocalChannelCredentialBridge forDataDir(Path dataDir) {
        if (dataDir == null) {
            return create();
        }
        return new LocalChannelCredentialBridge(dataDir);
    }

    /** Non-secret summary of a channel connection that can satisfy an Integration provider. */
    public record SharedChannelSummary(
            String connectionName,
            String providerId,
            boolean enabled,
            String identity,
            Instant updatedAt) {
        public String credentialName() {
            return "channel:" + connectionName;
        }
    }

    /**
     * Lists non-secret summaries of channel connections that carry the required
     * credential field for {@code providerId} ({@code botToken} for slack/discord,
     * {@code password} for email). Enabled connections come first, then newest.
     */
    public List<SharedChannelSummary> listMetadataForProvider(String providerId) {
        String normalized = normalize(providerId);
        if (!SHARED_PROVIDERS.contains(normalized) || !Files.isRegularFile(connectionsPath)) {
            return List.of();
        }
        String requiredSecret = requiredSecretKey(normalized);
        List<StoredChannelConnection> all = loadConnections();
        return all.stream()
                .filter(conn -> normalized.equals(normalize(conn.providerId())))
                .filter(conn -> hasNonBlankEncryptedSecret(conn, requiredSecret))
                .sorted(connectionOrder())
                .map(conn -> new SharedChannelSummary(
                        conn.name(),
                        normalized,
                        conn.enabled(),
                        describeIdentity(normalized, conn),
                        conn.updatedAt()))
                .toList();
    }

    public boolean hasCredentialForProvider(String providerId) {
        return !listMetadataForProvider(providerId).isEmpty();
    }

    /**
     * Resolves and decrypts the best matching local channel connection for {@code providerId}
     * (enabled first, then most recently updated), or {@code null} if none is configured.
     */
    public ChannelCredentialView resolveForProvider(String providerId) {
        String normalized = normalize(providerId);
        if (!SHARED_PROVIDERS.contains(normalized) || !Files.isRegularFile(connectionsPath)) {
            return null;
        }
        String requiredSecret = requiredSecretKey(normalized);
        List<StoredChannelConnection> matches = loadConnections().stream()
                .filter(conn -> normalized.equals(normalize(conn.providerId())))
                .filter(conn -> hasNonBlankEncryptedSecret(conn, requiredSecret))
                .sorted(connectionOrder())
                .toList();
        if (matches.isEmpty()) {
            return null;
        }
        return decryptView(matches.get(0));
    }

    /** Resolves and decrypts a specifically named local channel connection, or {@code null} if absent. */
    public ChannelCredentialView resolveByConnectionName(String connectionName) {
        if (connectionName == null || connectionName.isBlank() || !Files.isRegularFile(connectionsPath)) {
            return null;
        }
        String target = connectionName.trim();
        if (target.toLowerCase(Locale.ROOT).startsWith("channel:")) {
            target = target.substring("channel:".length()).trim();
        }
        if (target.isEmpty()) {
            return null;
        }
        try {
            ChannelConnectionStore store = new ChannelConnectionStore(connectionsPath, MAPPER);
            StoredChannelConnection found = store.get(target).orElse(null);
            return found == null ? null : decryptView(found);
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private List<StoredChannelConnection> loadConnections() {
        try {
            return new ChannelConnectionStore(connectionsPath, MAPPER).list();
        } catch (IOException | RuntimeException unreadable) {
            return List.of();
        }
    }

    private ChannelCredentialView decryptView(StoredChannelConnection connection) {
        Path keyFile = dataDir.resolve("config").resolve("oauth-encryption.key");
        if (!Files.isRegularFile(keyFile) && (System.getenv("KOMPILE_OAUTH_KEY") == null
                || System.getenv("KOMPILE_OAUTH_KEY").isBlank())) {
            return null;
        }
        try {
            ChannelSecretCipher cipher = new ChannelSecretCipher(dataDir, null);
            Map<String, String> decrypted = new LinkedHashMap<>();
            if (connection.encryptedSecrets() != null) {
                for (Map.Entry<String, String> entry : connection.encryptedSecrets().entrySet()) {
                    String raw = entry.getValue();
                    if (raw != null && !raw.isBlank()) {
                        String plain = cipher.decrypt(raw);
                        if (plain != null && !plain.isBlank()) {
                            decrypted.put(entry.getKey(), plain.trim());
                        }
                    }
                }
            }
            if (decrypted.isEmpty()) {
                return null;
            }
            return new ChannelCredentialView(
                    connection.providerId(),
                    Map.copyOf(decrypted),
                    connection.settings() == null ? Map.of() : connection.settings());
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private static Comparator<StoredChannelConnection> connectionOrder() {
        return Comparator.comparing(StoredChannelConnection::enabled).reversed()
                .thenComparing(
                        conn -> conn.updatedAt() != null ? conn.updatedAt() : Instant.EPOCH,
                        Comparator.reverseOrder())
                .thenComparing(StoredChannelConnection::name);
    }

    private static boolean hasNonBlankEncryptedSecret(StoredChannelConnection conn, String key) {
        if (conn == null || conn.encryptedSecrets() == null) {
            return false;
        }
        String value = conn.encryptedSecrets().get(key);
        return value != null && !value.isBlank();
    }

    private static String requiredSecretKey(String providerId) {
        return switch (providerId) {
            case "slack", "discord" -> "botToken";
            case "email" -> "password";
            default -> "";
        };
    }

    private static String describeIdentity(String providerId, StoredChannelConnection conn) {
        if ("email".equals(providerId) && conn.settings() != null) {
            Object username = conn.settings().get("username");
            if (username != null && !username.toString().isBlank()) {
                return username.toString().trim() + " · Shared from Channel '" + conn.name() + "'";
            }
        }
        return "Shared from Channel '" + conn.name() + "'" + (conn.enabled() ? "" : " (disabled)");
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
