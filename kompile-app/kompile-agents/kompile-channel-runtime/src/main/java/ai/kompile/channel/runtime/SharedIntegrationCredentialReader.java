/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.channel.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Read-only bilateral bridge from Kompile's Integration credential store
 * ({@code <dataDir>/auth.json}) into channel runtime secrets and non-secret defaults
 * for providers that exist as both Channels and Integrations ({@code slack},
 * {@code discord}, {@code email}).
 *
 * <p>No environment variables are required or consulted. Missing or unreadable
 * {@code auth.json} files degrade cleanly to empty results.</p>
 */
public final class SharedIntegrationCredentialReader {

    public static final Set<String> SHARED_PROVIDERS = Set.of("slack", "discord", "email");

    private final Path authPath;
    private final ObjectMapper mapper;

    public SharedIntegrationCredentialReader(Path dataDir, ObjectMapper mapper) {
        this.authPath = dataDir.resolve("auth.json").toAbsolutePath().normalize();
        this.mapper = mapper;
    }

    public record SharedCredential(
            String providerId,
            String credentialName,
            Map<String, String> secrets,
            Map<String, Object> defaultSettings) {
        public boolean hasSecrets() {
            return secrets != null && !secrets.isEmpty();
        }
    }

    /**
     * Resolves shared channel secret values and non-secret defaults from the active
     * Integration credential in {@code <dataDir>/auth.json} for {@code providerId}.
     */
    public SharedCredential readForChannelProvider(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return null;
        }
        String normalized = providerId.trim().toLowerCase(Locale.ROOT);
        if (!SHARED_PROVIDERS.contains(normalized) || !Files.isRegularFile(authPath)) {
            return null;
        }
        JsonNode root;
        try {
            root = mapper.readTree(authPath.toFile());
        } catch (IOException unreadable) {
            return null;
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        ActiveEntry active = resolveActiveEntry(root, normalized);
        if (active == null || active.node == null || !active.node.isObject()) {
            return null;
        }

        String type = clean(active.node.path("type").asText(null));
        Map<String, String> secrets = new LinkedHashMap<>();
        Map<String, Object> defaults = new LinkedHashMap<>();

        switch (normalized) {
            case "slack" -> {
                String token = extractSecretToken(active.node, type, true);
                if (token != null) {
                    secrets.put("botToken", token);
                }
            }
            case "discord" -> {
                String token = extractSecretToken(active.node, type, false);
                if (token != null) {
                    secrets.put("botToken", token);
                }
            }
            case "email" -> {
                String password = extractSecretToken(active.node, type, false);
                if (password != null) {
                    secrets.put("password", password);
                }
                copyMetadataString(active.node, "username", defaults, "username");
                String host = clean(firstMetadataText(active.node, "imapHost", "host"));
                if (host != null) {
                    defaults.put("imapHost", host);
                }
                String portText = clean(firstMetadataText(active.node, "imapPort", "port"));
                if (portText != null) {
                    try {
                        int port = Integer.parseInt(portText);
                        if (port > 0 && port <= 65535) {
                            defaults.put("imapPort", port);
                        }
                    } catch (NumberFormatException ignored) {
                        // Ignore malformed metadata port.
                    }
                }
            }
            default -> {
                return null;
            }
        }
        if (secrets.isEmpty()) {
            return null;
        }
        return new SharedCredential(normalized, active.name, Map.copyOf(secrets), Map.copyOf(defaults));
    }

    public Set<String> availableSecretFields(String providerId) {
        SharedCredential shared = readForChannelProvider(providerId);
        return shared == null ? Set.of() : shared.secrets().keySet();
    }

    private record ActiveEntry(String name, JsonNode node) { }

    private static ActiveEntry resolveActiveEntry(JsonNode root, String providerId) {
        if (root.has("version") && root.path("providers").isObject()) {
            JsonNode providerNode = root.path("providers").get(providerId);
            if (providerNode == null || !providerNode.isObject()) {
                return null;
            }
            JsonNode credentials = providerNode.path("credentials");
            if (!credentials.isObject() || credentials.isEmpty()) {
                return null;
            }
            String activeName = clean(providerNode.path("active").asText(null));
            if (activeName != null && credentials.has(activeName)) {
                return new ActiveEntry(activeName, credentials.get(activeName));
            }
            var fields = credentials.fields();
            if (fields.hasNext()) {
                Map.Entry<String, JsonNode> first = fields.next();
                return new ActiveEntry(first.getKey(), first.getValue());
            }
            return null;
        }
        JsonNode legacy = root.get(providerId);
        if (legacy != null && legacy.isObject()) {
            return new ActiveEntry("default", legacy);
        }
        return null;
    }

    private static String extractSecretToken(JsonNode node, String type, boolean allowOAuthAccess) {
        if ("api_key".equalsIgnoreCase(type)) {
            return clean(node.path("key").asText(null));
        }
        if (allowOAuthAccess && "oauth".equalsIgnoreCase(type)) {
            long expires = node.path("expires").asLong(0L);
            if (expires > 0L && expires <= System.currentTimeMillis()) {
                return null;
            }
            return clean(node.path("access").asText(null));
        }
        return null;
    }

    private static void copyMetadataString(JsonNode node, String fromKey, Map<String, Object> target, String toKey) {
        String value = clean(firstMetadataText(node, fromKey));
        if (value != null) {
            target.put(toKey, value);
        }
    }

    private static String firstMetadataText(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode value = node.get(key);
            if (value != null && value.isTextual() && !value.asText().isBlank()) {
                return value.asText();
            }
        }
        return null;
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
