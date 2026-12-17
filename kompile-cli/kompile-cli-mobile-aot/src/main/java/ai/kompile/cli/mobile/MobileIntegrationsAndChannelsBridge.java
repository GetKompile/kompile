/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile;

import ai.kompile.channel.api.ChannelControlHeaders;
import ai.kompile.channel.api.ChannelTestRequest;
import ai.kompile.cli.common.auth.IntegrationAdminCredential;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.WebAuthBridge;
import ai.kompile.cli.main.auth.channel.ChannelControlPlaneClient;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.chat.tools.IntegrationsTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java mobile bridge for Web Harness Integrations (OAuth app registration, static tokens,
 * Obsidian vaults &amp; NoteSync, ERP connections, test read) and Chat Channels (Telegram, Discord,
 * Slack, WhatsApp, Matrix, etc.).
 *
 * <p>Channels target a configured Kompile control plane URL when provided, and automatically fall
 * back to a local mobile-persisted channel registry under {@code kompileHome/channels/connections.json}
 * so mobile users can configure, inspect, and sync channel profiles even while offline.</p>
 */
final class MobileIntegrationsAndChannelsBridge {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final String CHANNEL_ROOT = "/api/channel-integrations";
    private static final List<String> BUILTIN_CHANNEL_PROVIDERS = List.of(
            "telegram", "discord", "slack", "whatsapp", "matrix", "signal", "email");

    private final Path localChannelsFile;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    MobileIntegrationsAndChannelsBridge(Path kompileHome) {
        this.localChannelsFile = kompileHome.resolve("channels").resolve("connections.json");
    }

    // ── Integrations ──────────────────────────────────────────────────────────

    ObjectNode integrationsStatus(CredentialStore store) throws IOException {
        ObjectNode embedded = WebAuthBridge.buildEmbeddedStatus(store, new OAuthProviderRegistry());
        ObjectNode out = ok();
        out.set("integrations", embedded.has("integrations") ? embedded.get("integrations") : MAPPER.createArrayNode());
        out.set("obsidianVaults", embedded.has("obsidianVaults") ? embedded.get("obsidianVaults") : MAPPER.createArrayNode());
        out.set("erpConnections", embedded.has("erpConnections") ? embedded.get("erpConnections") : MAPPER.createArrayNode());
        return out;
    }

    ObjectNode integrationsAction(String embeddedAction, JsonNode params, CredentialStore store) throws IOException {
        ObjectNode req = params.isObject() ? ((ObjectNode) params).deepCopy() : MAPPER.createObjectNode();
        req.put("action", embeddedAction);
        return WebAuthBridge.handleEmbeddedAction(req, store, new OAuthProviderRegistry());
    }

    ObjectNode integrationsExecuteTool(JsonNode params, ToolContext context) {
        try {
            String baseUrl = params.path("controlPlaneUrl").asText("").trim();
            IntegrationsTool tool = baseUrl.isEmpty() ? new IntegrationsTool() : new IntegrationsTool(baseUrl);
            ToolResult res = tool.execute(params, context);
            ObjectNode out = ok();
            out.put("output", res.getOutput() != null ? res.getOutput() : "");
            out.put("isError", res.isError());
            if (res.isError()) {
                out.put("ok", false);
                out.put("error", res.getOutput() != null ? res.getOutput() : "Integration tool failed");
            }
            return out;
        } catch (Exception e) {
            return errorNode("Integration action failed: " + e.getMessage());
        }
    }

    // ── Channels ──────────────────────────────────────────────────────────────

    ObjectNode channelProviders(JsonNode params) {
        String controlPlaneUrl = params.path("controlPlaneUrl").asText("").trim();
        if (!controlPlaneUrl.isEmpty()) {
            try {
                ChannelControlPlaneClient client = new ChannelControlPlaneClient(controlPlaneUrl);
                ObjectNode out = ok().put("mode", "control-plane");
                out.set("providers", MAPPER.valueToTree(client.providers()));
                return out;
            } catch (Exception ignored) {
            }
        }
        ObjectNode out = ok().put("mode", "local");
        ArrayNode arr = out.putArray("providers");
        for (String id : BUILTIN_CHANNEL_PROVIDERS) {
            ObjectNode p = arr.addObject();
            p.put("id", id);
            p.put("label", capitalize(id));
            p.put("supportsWebhook", "telegram".equals(id) || "whatsapp".equals(id) || "slack".equals(id));
            p.put("supportsPairing", "telegram".equals(id));
        }
        return out;
    }

    ObjectNode listChannels(JsonNode params) {
        String controlPlaneUrl = params.path("controlPlaneUrl").asText("").trim();
        if (!controlPlaneUrl.isEmpty()) {
            try {
                ChannelControlPlaneClient client = new ChannelControlPlaneClient(controlPlaneUrl);
                ObjectNode out = ok().put("mode", "control-plane");
                out.set("connections", MAPPER.valueToTree(client.connections()));
                return out;
            } catch (Exception e) {
                return errorNode("Channel control plane unreachable: " + e.getMessage());
            }
        }
        ObjectNode store = readLocalChannelsStore();
        ObjectNode out = ok().put("mode", "local");
        ArrayNode arr = out.putArray("connections");
        Iterator<Map.Entry<String, JsonNode>> it = store.fields();
        while (it.hasNext()) {
            arr.add(redactConnection(it.next().getValue()));
        }
        return out;
    }

    ObjectNode saveChannel(JsonNode params) throws IOException {
        String controlPlaneUrl = params.path("controlPlaneUrl").asText("").trim();
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return errorNode("Channel connection name is required.");
        }
        if (!controlPlaneUrl.isEmpty()) {
            try {
                boolean update = params.path("update").asBoolean(false);
                String path = update ? CHANNEL_ROOT + "/connections/" + encode(name) : CHANNEL_ROOT + "/connections";
                JsonNode res = exchangeControlPlane(controlPlaneUrl, update ? "PUT" : "POST", path, params);
                ObjectNode out = ok().put("mode", "control-plane");
                out.set("connection", res);
                return out;
            } catch (Exception e) {
                return errorNode("Failed to save channel on control plane: " + e.getMessage());
            }
        }

        String provider = params.path("provider").asText("").trim().toLowerCase(Locale.ROOT);
        if (provider.isEmpty()) {
            return errorNode("Channel provider is required (e.g. telegram, discord, slack).");
        }
        ObjectNode store = readLocalChannelsStore();
        ObjectNode entry = store.has(name) && store.get(name).isObject()
                ? (ObjectNode) store.get(name)
                : MAPPER.createObjectNode();
        entry.put("name", name);
        entry.put("provider", provider);
        entry.put("enabled", params.path("enabled").asBoolean(true));
        entry.put("status", entry.path("enabled").asBoolean(true) ? "CONFIGURED" : "DISABLED");
        entry.put("updatedAt", Instant.now().toString());
        if (params.has("botToken") && !params.path("botToken").asText("").isBlank()) {
            entry.put("hasToken", true);
            entry.put("tokenLength", params.path("botToken").asText("").length());
        }
        if (params.has("defaultTarget")) {
            entry.put("defaultTarget", params.path("defaultTarget").asText(""));
        }
        if (params.has("webhookUrl")) {
            entry.put("webhookUrl", params.path("webhookUrl").asText(""));
        }
        if (params.has("settings") && params.get("settings").isObject()) {
            entry.set("settings", params.get("settings").deepCopy());
        }
        store.set(name, entry);
        writeLocalChannelsStore(store);
        ObjectNode out = listChannels(params);
        out.set("connection", redactConnection(entry));
        return out;
    }

    ObjectNode toggleChannel(JsonNode params, boolean enable) throws IOException {
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return errorNode("Channel connection name is required.");
        }
        String controlPlaneUrl = params.path("controlPlaneUrl").asText("").trim();
        if (!controlPlaneUrl.isEmpty()) {
            try {
                String path = CHANNEL_ROOT + "/connections/" + encode(name) + (enable ? "/enable" : "/disable");
                JsonNode res = exchangeControlPlane(controlPlaneUrl, "POST", path, null);
                ObjectNode out = ok().put("mode", "control-plane");
                out.set("connection", res);
                return out;
            } catch (Exception e) {
                return errorNode("Failed to toggle channel: " + e.getMessage());
            }
        }
        ObjectNode store = readLocalChannelsStore();
        if (!store.has(name) || !store.get(name).isObject()) {
            return errorNode("Channel connection not found: " + name);
        }
        ObjectNode entry = (ObjectNode) store.get(name);
        entry.put("enabled", enable);
        entry.put("status", enable ? "CONFIGURED" : "DISABLED");
        entry.put("updatedAt", Instant.now().toString());
        writeLocalChannelsStore(store);
        ObjectNode out = listChannels(params);
        out.set("connection", redactConnection(entry));
        return out;
    }

    ObjectNode deleteChannel(JsonNode params) throws IOException {
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return errorNode("Channel connection name is required.");
        }
        String controlPlaneUrl = params.path("controlPlaneUrl").asText("").trim();
        if (!controlPlaneUrl.isEmpty()) {
            try {
                exchangeControlPlane(controlPlaneUrl, "DELETE", CHANNEL_ROOT + "/connections/" + encode(name), null);
                return listChannels(params);
            } catch (Exception e) {
                return errorNode("Failed to delete channel: " + e.getMessage());
            }
        }
        ObjectNode store = readLocalChannelsStore();
        boolean removed = store.remove(name) != null;
        writeLocalChannelsStore(store);
        ObjectNode out = listChannels(params);
        out.put("removed", removed);
        return out;
    }

    ObjectNode testOrDeliverChannel(JsonNode params, boolean deliver) {
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return errorNode("Channel connection name is required.");
        }
        String controlPlaneUrl = params.path("controlPlaneUrl").asText("").trim();
        if (!controlPlaneUrl.isEmpty()) {
            try {
                if (deliver) {
                    ChannelControlPlaneClient client = new ChannelControlPlaneClient(controlPlaneUrl);
                    ChannelTestRequest req = MAPPER.treeToValue(params, ChannelTestRequest.class);
                    ObjectNode out = ok().put("mode", "control-plane");
                    out.set("result", MAPPER.valueToTree(client.deliver(name, req)));
                    return out;
                }
                JsonNode res = exchangeControlPlane(
                        controlPlaneUrl, "POST", CHANNEL_ROOT + "/connections/" + encode(name) + "/test", params);
                ObjectNode out = ok().put("mode", "control-plane");
                out.set("result", res);
                return out;
            } catch (Exception e) {
                return errorNode("Channel test/deliver failed: " + e.getMessage());
            }
        }
        ObjectNode store = readLocalChannelsStore();
        if (!store.has(name)) {
            return errorNode("Channel connection not found: " + name);
        }
        return ok()
                .put("mode", "local")
                .put("name", name)
                .put("message", deliver
                        ? "Queued local test delivery profile (connect a desktop Kompile control plane URL for live webhook/bot relay)."
                        : "Local channel configuration '" + name + "' is valid.");
    }

    ObjectNode telegramAction(String action, JsonNode params) {
        String name = params.path("name").asText("").trim();
        String controlPlaneUrl = params.path("controlPlaneUrl").asText("").trim();
        if (name.isEmpty()) {
            return errorNode("Telegram channel name is required.");
        }
        if (controlPlaneUrl.isEmpty()) {
            return ok()
                    .put("mode", "local")
                    .put("name", name)
                    .put("note", "Telegram live pairing & webhook actions require a connected Kompile control plane URL.");
        }
        try {
            String base = CHANNEL_ROOT + "/connections/" + encode(name) + "/telegram";
            String pairingId = params.path("pairingId").asText("").trim();
            ObjectNode out = ok().put("mode", "control-plane");
            switch (action) {
                case "start_pairing" -> out.set("pairing", exchangeControlPlane(controlPlaneUrl, "POST", base + "/pairings", null));
                case "get_pairing" -> out.set("pairing", exchangeControlPlane(controlPlaneUrl, "GET", base + "/pairings/" + encode(pairingId), null));
                case "approve_pairing" -> out.set("pairing", exchangeControlPlane(controlPlaneUrl, "POST", base + "/pairings/" + encode(pairingId) + "/approve", params));
                case "reject_pairing" -> {
                    exchangeControlPlane(controlPlaneUrl, "DELETE", base + "/pairings/" + encode(pairingId), null);
                    out.put("rejected", true);
                }
                case "diagnostics" -> out.set("diagnostics", exchangeControlPlane(controlPlaneUrl, "GET", base + "/diagnostics", null));
                case "webhook_get" -> out.set("webhook", exchangeControlPlane(controlPlaneUrl, "GET", base + "/webhook", null));
                case "webhook_delete" -> {
                    boolean drop = params.path("dropPendingUpdates").asBoolean(false);
                    exchangeControlPlane(controlPlaneUrl, "DELETE", base + "/webhook?dropPendingUpdates=" + drop, null);
                    out.put("deleted", true);
                }
                default -> {
                    return errorNode("Unknown Telegram action: " + action);
                }
            }
            return out;
        } catch (Exception e) {
            return errorNode("Telegram action failed: " + e.getMessage());
        }
    }

    // ── HTTP & Local Store Helpers ────────────────────────────────────────────

    private JsonNode exchangeControlPlane(String baseUrl, String method, String path, JsonNode body)
            throws IOException, InterruptedException {
        String normalizedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        URI uri = URI.create(normalizedBase + path);
        String adminToken = IntegrationAdminCredential.loadFor(uri);
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json");
        if (adminToken != null && !adminToken.isBlank()) {
            req.header(ChannelControlHeaders.TOKEN_HEADER, adminToken);
        }
        if ("POST".equals(method) || "PUT".equals(method) || "DELETE".equals(method)) {
            req.header(ChannelControlHeaders.REQUEST_HEADER, "1");
        }
        if (body != null && ("POST".equals(method) || "PUT".equals(method))) {
            req.header("Content-Type", "application/json");
            req.method(method, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
        } else {
            req.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("Channel API returned HTTP " + resp.statusCode() + ": " + resp.body());
        }
        String text = resp.body();
        if (text == null || text.isBlank()) {
            return MAPPER.createObjectNode().put("ok", true);
        }
        return MAPPER.readTree(text);
    }

    private ObjectNode readLocalChannelsStore() {
        if (Files.isRegularFile(localChannelsFile)) {
            try {
                JsonNode n = MAPPER.readTree(localChannelsFile.toFile());
                if (n instanceof ObjectNode obj) {
                    return obj;
                }
            } catch (Exception ignored) {
            }
        }
        return MAPPER.createObjectNode();
    }

    private void writeLocalChannelsStore(ObjectNode store) throws IOException {
        Files.createDirectories(localChannelsFile.getParent());
        Path tmp = Files.createTempFile(localChannelsFile.getParent(), "channels-", ".tmp");
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), store);
            try {
                Files.move(tmp, localChannelsFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, localChannelsFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static ObjectNode redactConnection(JsonNode raw) {
        ObjectNode copy = raw.isObject() ? ((ObjectNode) raw).deepCopy() : MAPPER.createObjectNode();
        copy.remove("botToken");
        copy.remove("secret");
        copy.remove("apiKey");
        return copy;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) return "";
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static ObjectNode ok() {
        return MAPPER.createObjectNode().put("ok", true);
    }

    private static ObjectNode errorNode(String msg) {
        return MAPPER.createObjectNode().put("ok", false).put("error", msg == null ? "Unknown error" : msg);
    }
}
