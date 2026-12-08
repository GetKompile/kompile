/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.project.NativeChatModels;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * MCP tool for listing, inspecting, switching, and removing named provider credentials in
 * Kompile's host {@link CredentialStore}. Never exposes raw API keys, access tokens, or refresh
 * tokens.
 */
public final class ProviderAccountsTool implements CliTool {
    private static final Set<String> ACTIONS = Set.of("list", "status", "switch", "remove");

    private final ObjectMapper mapper;
    private final Supplier<CredentialStore> storeSupplier;

    public ProviderAccountsTool(ObjectMapper mapper) {
        this(mapper, CredentialStore::create);
    }

    ProviderAccountsTool(ObjectMapper mapper, Supplier<CredentialStore> storeSupplier) {
        this.mapper = mapper;
        this.storeSupplier = storeSupplier;
    }

    @Override
    public String id() {
        return "provider_accounts";
    }

    @Override
    public String description() {
        return "Inspect and manage named provider accounts stored in Kompile's host credential store "
                + "(list, status, switch active account, remove named account). Never returns raw secrets "
                + "or tokens. Returned credentialName aliases can be passed to CHAT_MODEL pipelines.";
    }

    @Override
    public String compactHint() {
        return "action=list|status|switch|remove; inspect or switch named host provider accounts without exposing secrets";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ArrayNode actions = props.putObject("action").put("type", "string")
                .put("description", "Account action: list, status, switch, or remove.")
                .putArray("enum");
        ACTIONS.stream().sorted().forEach(actions::add);
        props.putObject("provider").put("type", "string")
                .put("description", "Provider id (e.g. openai, openai-codex, anthropic, gemini, zai, openrouter).");
        props.putObject("credentialName").put("type", "string")
                .put("description", "Named credential alias (required for switch and remove; optional filter for status).");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "provider_accounts";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.WRITE;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Unknown provider_accounts action: " + action
                    + ". Expected one of: list, status, switch, remove.");
        }
        if ("switch".equals(action) || "remove".equals(action)) {
            context.checkPermission(permissionKey(), "Modify named provider accounts in host credential store");
        }
        try {
            CredentialStore store = storeSupplier.get();
            Map<String, Object> result = switch (action) {
                case "list" -> listAccounts(store, optionalText(params, "provider"));
                case "status" -> statusAccount(store, requiredText(params, "provider"),
                        optionalText(params, "credentialName"));
                case "switch" -> switchAccount(store, requiredText(params, "provider"),
                        requiredText(params, "credentialName"));
                case "remove" -> removeAccount(store, requiredText(params, "provider"),
                        requiredText(params, "credentialName"));
                default -> throw new IllegalStateException("Unhandled action: " + action);
            };
            return ToolResult.success("provider_accounts " + action,
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result),
                    Map.of("action", action));
        } catch (IllegalArgumentException | IOException failure) {
            return ToolResult.error("provider_accounts " + action + " failed: " + failure.getMessage());
        }
    }

    private Map<String, Object> listAccounts(CredentialStore store, String rawProvider) throws IOException {
        String provider = normalizeProvider(rawProvider);
        List<CredentialStore.CredentialInfo> infos = provider == null ? store.list() : store.list(provider);
        List<Map<String, Object>> accounts = new ArrayList<>(infos.size());
        Map<String, List<Map<String, Object>>> byProvider = new LinkedHashMap<>();
        for (CredentialStore.CredentialInfo info : infos) {
            Map<String, Object> item = toAccountMap(info);
            accounts.add(item);
            byProvider.computeIfAbsent(info.providerId(), ignored -> new ArrayList<>()).add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (provider != null) out.put("provider", provider);
        out.put("count", accounts.size());
        out.put("accounts", List.copyOf(accounts));
        out.put("byProvider", byProvider);
        return out;
    }

    private Map<String, Object> statusAccount(CredentialStore store, String rawProvider,
                                              String credentialName) throws IOException {
        String provider = normalizeProvider(rawProvider);
        List<CredentialStore.CredentialInfo> infos = store.list(provider);
        String activeName = store.activeCredentialName(provider);
        List<Map<String, Object>> matched = new ArrayList<>();
        for (CredentialStore.CredentialInfo info : infos) {
            if (credentialName == null || info.credentialName().equalsIgnoreCase(credentialName)) {
                matched.add(toAccountMap(info));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", provider);
        out.put("configured", !infos.isEmpty());
        if (activeName != null) out.put("activeCredentialName", activeName);
        if (credentialName != null) {
            out.put("credentialName", credentialName);
            out.put("found", !matched.isEmpty());
        }
        out.put("accounts", List.copyOf(matched));
        return out;
    }

    private Map<String, Object> switchAccount(CredentialStore store, String rawProvider,
                                              String credentialName) throws IOException {
        String provider = normalizeProvider(rawProvider);
        boolean switched = store.switchCredential(provider, credentialName);
        if (!switched) {
            throw new IllegalArgumentException(
                    "Unknown credentialName '" + credentialName + "' for provider '" + provider + "'");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", provider);
        out.put("activeCredentialName", store.activeCredentialName(provider));
        out.put("switched", true);
        return out;
    }

    private Map<String, Object> removeAccount(CredentialStore store, String rawProvider,
                                              String credentialName) throws IOException {
        String provider = normalizeProvider(rawProvider);
        boolean removed = store.deleteCredential(provider, credentialName);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", provider);
        out.put("credentialName", credentialName);
        out.put("removed", removed);
        String nextActive = store.activeCredentialName(provider);
        if (nextActive != null) out.put("activeCredentialName", nextActive);
        return out;
    }

    private static Map<String, Object> toAccountMap(CredentialStore.CredentialInfo info) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("provider", info.providerId());
        map.put("credentialName", info.credentialName());
        map.put("type", info.type());
        map.put("active", info.active());
        if (info.identity() != null && !info.identity().isBlank()) {
            map.put("identity", info.identity());
        }
        if (info.expiresAt() > 0L && info.expiresAt() != Long.MAX_VALUE) {
            map.put("expiresAt", Instant.ofEpochMilli(info.expiresAt()).toString());
            map.put("expired", info.expiresAt() <= System.currentTimeMillis());
        }
        map.put("refreshable", info.refreshable());
        map.put("status", info.status());
        return Map.copyOf(map);
    }

    private static String normalizeProvider(String rawProvider) {
        if (rawProvider == null || rawProvider.isBlank()) return null;
        String normalized = NativeChatModels.normalizeProvider(rawProvider);
        return normalized != null ? normalized : rawProvider.strip().toLowerCase(Locale.ROOT);
    }

    private static String requiredText(JsonNode params, String field) {
        String value = optionalText(params, field);
        if (value == null) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String optionalText(JsonNode params, String field) {
        String value = params.path(field).asText(null);
        return value == null || value.isBlank() ? null : value.strip();
    }
}
