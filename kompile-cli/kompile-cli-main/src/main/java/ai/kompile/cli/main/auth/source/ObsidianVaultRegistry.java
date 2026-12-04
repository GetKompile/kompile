/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth.source;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Local harness registry for Obsidian vault profiles (non-secret configuration in
 * {@code ~/.kompile/config/obsidian-vaults.json}; optional Local REST API tokens in
 * {@link CredentialStore} under provider {@code obsidian-rest}, never in the config file).
 */
public final class ObsidianVaultRegistry {

    public static final String REST_TOKEN_PROVIDER = "obsidian-rest";
    public static final String CONFIG_FILE = "obsidian-vaults.json";
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    public record VaultProfile(
            String name,
            String vaultPath,
            String restApiUrl,
            boolean enabled,
            boolean autoWatch,
            int syncIntervalMinutes,
            boolean hasRestApiToken) {
    }

    private final Path configPath;
    private final CredentialStore credentialStore;

    public static ObsidianVaultRegistry create(CredentialStore store) {
        return new ObsidianVaultRegistry(
                KompileHome.homeDirectory().toPath().resolve("config").resolve(CONFIG_FILE), store);
    }

    public ObsidianVaultRegistry(Path configPath, CredentialStore credentialStore) {
        this.configPath = configPath;
        this.credentialStore = credentialStore;
    }

    public Path getConfigPath() {
        return configPath;
    }

    public List<VaultProfile> list() throws IOException {
        ObjectNode root = readRoot();
        JsonNode vaultsNode = root.path("vaults");
        if (!vaultsNode.isObject()) {
            return List.of();
        }
        List<VaultProfile> out = new ArrayList<>();
        vaultsNode.fields().forEachRemaining(entry -> {
            String name = entry.getKey();
            JsonNode node = entry.getValue();
            if (!node.isObject()) {
                return;
            }
            boolean hasToken = false;
            if (credentialStore != null) {
                try {
                    hasToken = credentialStore.read(REST_TOKEN_PROVIDER, name) != null;
                } catch (IOException ignored) {
                    hasToken = false;
                }
            }
            out.add(new VaultProfile(
                    name,
                    textOrEmpty(node, "vaultPath"),
                    textOrEmpty(node, "restApiUrl"),
                    node.path("enabled").asBoolean(true),
                    node.path("autoWatch").asBoolean(true),
                    clampInterval(node.path("syncIntervalMinutes").asInt(15)),
                    hasToken));
        });
        out.sort(Comparator.comparing(VaultProfile::name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    public VaultProfile save(
            String rawName,
            String vaultPath,
            String restApiUrl,
            String restApiToken,
            Boolean enabled,
            Boolean autoWatch,
            Integer syncIntervalMinutes) throws IOException {
        String name = validateName(rawName);
        String cleanPath = trimToEmpty(vaultPath);
        String cleanRestUrl = trimToEmpty(restApiUrl);
        if (cleanPath.isEmpty() && cleanRestUrl.isEmpty()) {
            throw new IllegalArgumentException(
                    "Obsidian vault requires either a local vaultPath or a Local REST API restApiUrl.");
        }
        if (!cleanRestUrl.isEmpty()) {
            validateHttpUrl(cleanRestUrl);
        }
        if (cleanPath.contains("\r") || cleanPath.contains("\n")) {
            throw new IllegalArgumentException("Obsidian vaultPath must be single-line.");
        }
        boolean isEnabled = enabled == null || enabled;
        boolean watch = autoWatch == null || autoWatch;
        int interval = clampInterval(syncIntervalMinutes == null ? 15 : syncIntervalMinutes);

        ObjectNode root = readRoot();
        ObjectNode vaults = root.withObject("/vaults");
        ObjectNode node = vaults.putObject(name);
        if (!cleanPath.isEmpty()) {
            node.put("vaultPath", cleanPath);
        }
        if (!cleanRestUrl.isEmpty()) {
            node.put("restApiUrl", cleanRestUrl);
        }
        node.put("enabled", isEnabled);
        node.put("autoWatch", watch);
        node.put("syncIntervalMinutes", interval);
        writeRoot(root);

        boolean hasToken = false;
        if (credentialStore != null) {
            if (restApiToken != null && !restApiToken.isBlank()) {
                if (restApiToken.contains("\r") || restApiToken.contains("\n")) {
                    throw new IllegalArgumentException("Obsidian REST API token must be single-line.");
                }
                credentialStore.putApiKey(REST_TOKEN_PROVIDER, name, restApiToken.trim(), false);
                hasToken = true;
            } else {
                hasToken = credentialStore.read(REST_TOKEN_PROVIDER, name) != null;
            }
        }
        return new VaultProfile(name, cleanPath, cleanRestUrl, isEnabled, watch, interval, hasToken);
    }

    public boolean remove(String rawName) throws IOException {
        String name = validateName(rawName);
        ObjectNode root = readRoot();
        JsonNode vaults = root.path("vaults");
        boolean removed = false;
        if (vaults.isObject()) {
            removed = ((ObjectNode) vaults).remove(name) != null;
            if (removed) {
                writeRoot(root);
            }
        }
        if (credentialStore != null) {
            boolean tokenRemoved = credentialStore.deleteCredential(REST_TOKEN_PROVIDER, name);
            removed = removed || tokenRemoved;
        }
        return removed;
    }

    public ArrayNode toJsonArray() throws IOException {
        ArrayNode arr = MAPPER.createArrayNode();
        for (VaultProfile profile : list()) {
            arr.add(toJson(profile));
        }
        return arr;
    }

    public static ObjectNode toJson(VaultProfile profile) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("name", profile.name());
        node.put("vaultPath", profile.vaultPath());
        node.put("restApiUrl", profile.restApiUrl());
        node.put("enabled", profile.enabled());
        node.put("autoWatch", profile.autoWatch());
        node.put("syncIntervalMinutes", profile.syncIntervalMinutes());
        node.put("hasRestApiToken", profile.hasRestApiToken());
        if (!profile.vaultPath().isEmpty()) {
            node.put("vaultPathExists", Files.isDirectory(Path.of(profile.vaultPath())));
        }
        return node;
    }

    public Map<String, Object> toNoteSyncConfigUpdate(VaultProfile profile) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("obsidianEnabled", profile.enabled());
        map.put("obsidianFileWatchEnabled", profile.autoWatch());
        map.put("schedulerCheckIntervalMs", profile.syncIntervalMinutes() * 60_000L);
        return map;
    }

    private ObjectNode readRoot() throws IOException {
        if (!Files.exists(configPath)) {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("version", 1);
            root.putObject("vaults");
            return root;
        }
        String raw = Files.readString(configPath, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("version", 1);
            root.putObject("vaults");
            return root;
        }
        JsonNode parsed = MAPPER.readTree(raw);
        if (!parsed.isObject()) {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("version", 1);
            root.putObject("vaults");
            return root;
        }
        return (ObjectNode) parsed;
    }

    private void writeRoot(ObjectNode root) throws IOException {
        Path parent = configPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = configPath.resolveSibling(configPath.getFileName() + ".tmp");
        Files.writeString(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root), StandardCharsets.UTF_8);
        Files.move(tmp, configPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String validateName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Obsidian vault name is required.");
        }
        String trimmed = raw.trim();
        if (!SAFE_NAME.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Obsidian vault name must be 1-64 characters matching [A-Za-z0-9._-].");
        }
        return trimmed;
    }

    private static void validateHttpUrl(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid Obsidian Local REST API URL: " + value, e);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ((!"http".equals(scheme) && !"https".equals(scheme)) || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("Obsidian Local REST API URL must be an http:// or https:// URL.");
        }
    }

    private static int clampInterval(int minutes) {
        return Math.max(1, Math.min(minutes, 1440));
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String textOrEmpty(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || !child.isTextual() ? "" : child.asText().trim();
    }
}
