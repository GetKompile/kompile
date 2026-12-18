/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.auth.ManagedCredential;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

/**
 * Read-only resolver for Kompile's stored provider credentials ({@code ~/.kompile/auth.json}).
 *
 * <p>Checks an explicit environment variable first, then falls back to Kompile's active stored
 * credential for the provider (supporting both v2 multi-account {@code auth.json} and legacy v1).
 * Never logs or writes secret values.</p>
 */
public final class KompileCredentialResolver {

    public static final String AUTH_FILE = "auth.json";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record ResolvedSecret(String secret, String source, String credentialType) {
    }

    private KompileCredentialResolver() {
    }

    public static Path defaultAuthPath() {
        return KompileHome.homeDirectory().toPath().resolve(AUTH_FILE);
    }

    /**
     * Resolve a provider API key: explicit env var wins; otherwise reads the active
     * {@code api_key} (or optional {@code oauth} access token) from Kompile's {@code auth.json}.
     */
    public static Optional<ResolvedSecret> resolve(
            String providerId,
            String envVarName,
            String credentialName,
            boolean allowOauth) throws IOException {
        return resolve(providerId, envVarName, System.getenv(envVarName), defaultAuthPath(), credentialName, allowOauth);
    }

    static Optional<ResolvedSecret> resolve(
            String providerId,
            String envVarName,
            String envValue,
            Path authPath,
            String credentialName,
            boolean allowOauth) throws IOException {
        if (envValue != null && !envValue.isBlank()) {
            return Optional.of(new ResolvedSecret(envValue.trim(), "env:" + envVarName, ManagedCredential.API_KEY));
        }
        if (authPath == null || !Files.isRegularFile(authPath)) {
            return Optional.empty();
        }
        String normalizedProvider = normalizeProvider(providerId);
        JsonNode root = MAPPER.readTree(authPath.toFile());
        if (root == null || !root.isObject()) {
            return Optional.empty();
        }

        JsonNode credNode;
        String chosenName;
        if (root.has("version") || root.has("providers")) {
            JsonNode providers = root.path("providers");
            JsonNode providerNode = findProviderNode(providers, normalizedProvider);
            if (providerNode == null || !providerNode.isObject()) {
                return Optional.empty();
            }
            JsonNode creds = providerNode.path("credentials");
            if (!creds.isObject() || creds.isEmpty()) {
                return Optional.empty();
            }
            chosenName = (credentialName != null && !credentialName.isBlank())
                    ? credentialName.trim()
                    : providerNode.path("active").asText("");
            credNode = creds.get(chosenName);
            if (credNode == null && (credentialName == null || credentialName.isBlank())) {
                // Fallback to first matching api_key credential if active is missing.
                var fields = creds.fields();
                while (fields.hasNext()) {
                    var entry = fields.next();
                    if (ManagedCredential.API_KEY.equals(entry.getValue().path("type").asText())) {
                        chosenName = entry.getKey();
                        credNode = entry.getValue();
                        break;
                    }
                }
            }
        } else {
            // Legacy v1 auth.json: { "<provider>": { "type": "api_key", "key": "..." } }
            chosenName = "default";
            credNode = findProviderNode(root, normalizedProvider);
        }

        if (credNode == null || !credNode.isObject()) {
            return Optional.empty();
        }
        String type = credNode.path("type").asText("");
        if (ManagedCredential.API_KEY.equals(type)) {
            String key = credNode.path("key").asText("");
            if (!key.isBlank()) {
                return Optional.of(new ResolvedSecret(
                        key.trim(), "kompile-auth:" + normalizedProvider + "/" + chosenName, ManagedCredential.API_KEY));
            }
            return Optional.empty();
        }
        if (allowOauth && ManagedCredential.OAUTH.equals(type)) {
            String access = credNode.path("access").asText("");
            long expires = credNode.path("expires").asLong(0L);
            boolean expired = expires > 0L && expires <= System.currentTimeMillis();
            if (!access.isBlank() && !expired) {
                return Optional.of(new ResolvedSecret(
                        access.trim(), "kompile-auth:" + normalizedProvider + "/" + chosenName, ManagedCredential.OAUTH));
            }
        }
        return Optional.empty();
    }

    private static JsonNode findProviderNode(JsonNode container, String normalizedProvider) {
        if (container == null || !container.isObject()) {
            return null;
        }
        JsonNode direct = container.get(normalizedProvider);
        if (direct != null) {
            return direct;
        }
        var fields = container.fields();
        while (fields.hasNext()) {
            var e = fields.next();
            if (e.getKey().trim().toLowerCase(Locale.ROOT).equals(normalizedProvider)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String normalizeProvider(String providerId) {
        if (providerId == null) {
            return "";
        }
        String p = providerId.trim().toLowerCase(Locale.ROOT);
        if (p.equals("openai-compat")) {
            return "openai";
        }
        return p;
    }
}
