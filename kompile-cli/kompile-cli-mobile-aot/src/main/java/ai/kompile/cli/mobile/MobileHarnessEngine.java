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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.WebAuthBridge;
import ai.kompile.cli.main.auth.oauth.OAuthCredentialManager;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.blob.BlobStoreRegistry;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatProvider;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.mcp.McpConfigStore;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.skill.CustomSkillLoader;
import ai.kompile.cli.main.chat.skill.SkillConfig;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.chat.tools.PeerTool;
import ai.kompile.cli.main.chat.tools.SourcesTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.WebFetchTool;
import ai.kompile.cli.main.chat.tools.WebSearchTool;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.sources.HarnessComponent;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sync.PeerService;
import ai.kompile.cli.main.sync.SyncPeerStore;
import ai.kompile.cli.plugin.api.CliExtension;
import ai.kompile.cli.plugin.api.CliExtensionCatalog;
import ai.kompile.cli.plugin.api.CliExtensionDescriptor;
import ai.kompile.cli.plugin.api.CliToolDescriptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Embedded mobile Kompile CLI harness engine.
 *
 * <p>Delegates directly to {@code kompile-cli-main}'s real implementations for provider auth
 * (API keys + OAuth), direct cloud &amp; peer LLM streaming, TLS peers &amp; sync, unified
 * harness sources, blob stores, persistent memories, skills, roles, conversations, remote MCP
 * configuration, and compiled-in {@link CliExtension} plugins — with zero reimplementation.</p>
 *
 * <p>Designed to run identically on a JVM (unit tests) and inside a stock-GraalVM 21 AOT
 * Android {@code arm64-v8a} shared library ({@code libkompile_harness_android.so}).</p>
 */
public final class MobileHarnessEngine implements AutoCloseable {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_TOOL_ROUNDS = 12;

    private final Path userHome;
    private final Path kompileHome;
    private final Path workDir;
    private final int installedCaCertCount;
    private final CoordinationStateManager coordination;
    private final MobileOAuthSessionManager oauthSessions = new MobileOAuthSessionManager();
    private final Map<String, ChatTurnSession> activeTurns = new ConcurrentHashMap<>();
    private final Map<String, DirectLlmClient> sessionClients = new ConcurrentHashMap<>();
    private final Map<String, ChatHistory> sessionHistories = new ConcurrentHashMap<>();

    public MobileHarnessEngine(Path userHome, Path workDir, String caCertsPem) throws Exception {
        this.userHome = userHome.toAbsolutePath().normalize();
        Files.createDirectories(this.userHome);
        System.setProperty("user.home", this.userHome.toString());
        this.kompileHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        Files.createDirectories(this.kompileHome);
        this.workDir = (workDir == null ? this.kompileHome.resolve("workspace") : workDir)
                .toAbsolutePath().normalize();
        Files.createDirectories(this.workDir);
        this.installedCaCertCount = MobileTrustStoreInstaller.installFromPemBundle(caCertsPem);
        this.coordination = new CoordinationStateManager(this.kompileHome.resolve("coordination"), "mobile-harness", MAPPER);
    }

    public Path kompileHome() {
        return kompileHome;
    }

    public Path workDir() {
        return workDir;
    }

    public int installedCaCertCount() {
        return installedCaCertCount;
    }

    /**
     * Single synchronous JSON-RPC dispatch surface for every non-streaming harness operation.
     */
    public String callJson(String method, String paramsJson) {
        try {
            JsonNode params = (paramsJson == null || paramsJson.isBlank())
                    ? MAPPER.createObjectNode()
                    : MAPPER.readTree(paramsJson);
            if (params == null || !params.isObject()) {
                params = MAPPER.createObjectNode();
            }
            ObjectNode result = dispatch(method == null ? "" : method.trim(), params);
            return MAPPER.writeValueAsString(result);
        } catch (Exception e) {
            return errorJson(e);
        }
    }

    private ObjectNode dispatch(String method, JsonNode params) throws Exception {
        return switch (method) {
            case "health", "status" -> handleStatus();
            // Auth & Providers
            case "auth.status" -> handleAuthStatus();
            case "auth.api_key" -> handleAuthMutation("api-key", params);
            case "auth.switch" -> handleAuthMutation("switch", params);
            case "auth.logout" -> handleAuthMutation("logout", params);
            case "auth.oauth_start" -> oauthSessions.start(params, credentialStore(), new OAuthProviderRegistry());
            case "auth.oauth_poll" -> oauthSessions.poll(
                    params.path("sessionId").asText(""),
                    params.path("timeoutMs").asLong(500L));
            case "auth.oauth_reply" -> oauthSessions.submitReply(
                    params.path("sessionId").asText(""),
                    params.path("promptId").asText(""),
                    params.path("value").asText(""));
            case "auth.oauth_cancel" -> oauthSessions.cancel(params.path("sessionId").asText(""));
            case "providers.list" -> handleProvidersList();
            case "providers.models" -> handleProviderModels(params);
            // Chat config
            case "config.get" -> handleConfigGet();
            case "config.set" -> handleConfigSet(params);
            // Peers (all PeerService actions)
            case "peer.execute" -> peerService().execute(params);
            // Unified Sources (all SourcesTool / HarnessSourceService actions)
            case "sources.execute" -> handleSourcesExecute(params);
            // Blob stores
            case "blob.list" -> handleBlobList();
            case "blob.add" -> handleBlobAdd(params);
            case "blob.remove" -> handleBlobRemove(params);
            // Memories
            case "memory.execute" -> handleMemoryExecute(params);
            // Skills
            case "skills.list" -> handleSkillsList();
            case "skills.save" -> handleSkillsSave(params);
            case "skills.delete" -> handleSkillsDelete(params);
            // Roles
            case "roles.list" -> handleRolesList();
            case "roles.set_active" -> handleRolesSetActive(params);
            // Remote MCP servers
            case "mcp.list" -> handleMcpList();
            case "mcp.add" -> handleMcpAdd(params);
            case "mcp.remove" -> handleMcpRemove(params);
            // Compiled-in plugins / extensions
            case "plugins.list" -> handlePluginsList();
            // Persistent sessions / transcripts
            case "sessions.list" -> handleSessionsList();
            case "sessions.read" -> handleSessionsRead(params);
            case "sessions.rename" -> handleSessionsRename(params);
            case "sessions.delete" -> handleSessionsDelete(params);
            case "sessions.clear_context" -> handleSessionsClearContext(params);
            default -> errorNode("Unknown mobile harness method: " + method);
        };
    }

    // ── Status & Config ───────────────────────────────────────────────────────

    private ObjectNode handleStatus() throws IOException {
        ChatConfig cfg = loadConfig();
        SyncPeerStore peerStore = new SyncPeerStore(kompileHome);
        HarnessSourceConfig sourceCfg = HarnessSourceConfig.load(kompileHome);
        BlobStoreConfig blobCfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        CliExtensionCatalog catalog = safeExtensionCatalog();

        ObjectNode out = ok();
        out.put("abiVersion", 1);
        out.put("kompileHome", kompileHome.toString());
        out.put("workDir", workDir.toString());
        out.put("installedCaCertCount", installedCaCertCount);
        out.put("peerCount", peerStore.listPeers().size());
        out.put("sourceCount", sourceCfg.sources.size());
        out.put("blobStoreCount", blobCfg.stores.size());
        out.put("pluginCount", catalog.extensions().size());
        out.put("sessionCount", ChatHistory.listConversations().size());
        out.set("config", configToJson(cfg));
        return out;
    }

    private ObjectNode handleConfigGet() {
        ObjectNode out = ok();
        out.set("config", configToJson(loadConfig()));
        return out;
    }

    private ObjectNode handleConfigSet(JsonNode params) throws IOException {
        ChatConfig cfg = loadConfig();
        if (params.has("provider")) cfg.setProvider(blankToNull(params.path("provider").asText(null)));
        if (params.has("model")) cfg.setModel(blankToNull(params.path("model").asText(null)));
        if (params.has("baseUrl")) cfg.setBaseUrl(blankToNull(params.path("baseUrl").asText(null)));
        if (params.has("credentialName")) cfg.setCredentialName(blankToNull(params.path("credentialName").asText(null)));
        if (params.has("authMethod")) cfg.setAuthenticationMethod(blankToNull(params.path("authMethod").asText(null)));
        if (params.has("thinking")) cfg.setThinking(blankToNull(params.path("thinking").asText(null)));
        if (params.has("defaultMemory")) cfg.setDefaultMemory(params.path("defaultMemory").asBoolean(true));
        cfg.saveGlobal();
        // Reset cached clients so the updated route takes effect on the next turn.
        closeSessionClients();
        ObjectNode out = ok();
        out.set("config", configToJson(cfg));
        return out;
    }

    private ObjectNode configToJson(ChatConfig cfg) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("provider", nullToEmpty(cfg.getProvider()));
        node.put("model", nullToEmpty(cfg.getModel()));
        node.put("baseUrl", nullToEmpty(cfg.getBaseUrl()));
        node.put("credentialName", nullToEmpty(cfg.getCredentialName()));
        node.put("authMethod", nullToEmpty(cfg.getAuthenticationMethod()));
        node.put("thinking", nullToEmpty(cfg.getThinking()));
        node.put("defaultMemory", cfg.isDefaultMemory());
        return node;
    }

    // ── Auth & Providers ──────────────────────────────────────────────────────

    private ObjectNode handleAuthStatus() throws IOException {
        ObjectNode status = WebAuthBridge.buildEmbeddedStatus(credentialStore(), new OAuthProviderRegistry());
        status.set("config", configToJson(loadConfig()));
        return status;
    }

    private ObjectNode handleAuthMutation(String action, JsonNode params) throws IOException {
        ObjectNode req = params.isObject() ? ((ObjectNode) params).deepCopy() : MAPPER.createObjectNode();
        req.put("action", action);
        ObjectNode res = WebAuthBridge.handleEmbeddedAction(req, credentialStore(), new OAuthProviderRegistry());
        if (res.path("ok").asBoolean(false)) {
            closeSessionClients();
        }
        return res;
    }

    private ObjectNode handleProvidersList() throws IOException {
        ObjectNode status = WebAuthBridge.buildEmbeddedStatus(credentialStore(), new OAuthProviderRegistry());
        ObjectNode out = ok();
        ArrayNode arr = out.putArray("providers");

        // Local on-device SDX route is always available first.
        ObjectNode local = arr.addObject();
        local.put("id", "kompile-local");
        local.put("label", "On-Device Local Model (SDX)");
        local.put("kind", "local");
        local.put("localOnly", true);
        local.put("supportsApiKey", false);
        local.put("interactiveLogin", false);
        local.put("connected", true);
        local.put("statusText", "On-device hardware-accelerated inference");

        // Paired peer models route.
        int peerCount = new SyncPeerStore(kompileHome).listPeers().size();
        ObjectNode peer = arr.addObject();
        peer.put("id", "kompile-peer");
        peer.put("label", "Kompile Peer Models");
        peer.put("kind", "peer");
        peer.put("localOnly", true);
        peer.put("supportsApiKey", false);
        peer.put("interactiveLogin", false);
        peer.put("connected", peerCount > 0);
        peer.put("statusText", peerCount > 0
                ? peerCount + " paired peer" + (peerCount == 1 ? "" : "s")
                : "No peers paired yet");

        // All direct cloud & OAuth providers from CLI's canonical WebAuthBridge status.
        JsonNode bridged = status.path("providers");
        if (bridged.isArray()) {
            for (JsonNode p : bridged) {
                String id = p.path("id").asText("");
                // Exclude desktop-only binary CLI login entry on mobile.
                if ("agy".equals(id)) {
                    continue;
                }
                arr.add(p);
            }
        }
        out.set("config", configToJson(loadConfig()));
        return out;
    }

    private ObjectNode handleProviderModels(JsonNode params) throws IOException {
        String providerId = params.path("provider").asText("").trim();
        if (providerId.isEmpty()) {
            providerId = nullToEmpty(loadConfig().getProvider());
        }
        if (providerId.isEmpty()) {
            return errorNode("Provider id is required.");
        }
        ChatProvider provider = ChatProviderRegistry.find(providerId);
        if (provider == null) {
            return errorNode("Unknown provider: " + providerId);
        }

        String baseUrl = params.path("baseUrl").asText("").trim();
        if (baseUrl.isEmpty()) {
            baseUrl = provider.defaultBaseUrl();
        }
        String credentialName = blankToNull(params.path("credentialName").asText(null));
        OAuthProviderFlow.RequestAuth auth = null;
        try {
            OAuthCredentialManager mgr = new OAuthCredentialManager(credentialStore(), new OAuthProviderRegistry());
            auth = mgr.resolve(providerId, null, credentialName);
        } catch (Exception ignored) {
            // Unauthenticated providers (e.g. kompile-peer) or missing credentials fall through cleanly.
        }

        ModelDiscovery.Context ctx = new ModelDiscovery.Context(
                providerId,
                baseUrl,
                null,
                auth,
                null,
                Duration.ofSeconds(15));
        ModelDiscovery.Result discovery = provider.modelDiscoveryStrategy().discover(ctx);

        ObjectNode out = ok();
        out.put("provider", providerId);
        out.put("status", discovery.status().name());
        out.put("message", discovery.message());
        ArrayNode models = out.putArray("models");
        if (discovery.hasModels()) {
            for (LiveModelDiscovery.Model m : discovery.models()) {
                ObjectNode item = models.addObject();
                item.put("id", m.id());
                item.put("contextWindow", m.contextWindow());
                item.put("maxOutputTokens", m.maxOutputTokens());
                if (m.defaultVariant() != null && !m.defaultVariant().isBlank()) {
                    item.put("defaultVariant", m.defaultVariant());
                }
                ArrayNode variants = item.putArray("variants");
                for (String v : m.variants()) variants.add(v);
            }
        }
        return out;
    }

    // ── Sources, Blob Stores, Memory, Skills, Roles, MCP, Plugins ─────────────

    private ObjectNode handleSourcesExecute(JsonNode params) throws Exception {
        SourcesTool tool = new SourcesTool();
        ToolResult res = tool.executeWithHome(params, mobileToolContext("sources"), kompileHome);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", !res.isError());
        out.put("title", nullToEmpty(res.getTitle()));
        out.put("output", nullToEmpty(res.getOutput()));
        if (res.getOutput() != null && res.getOutput().trim().startsWith("{")) {
            try {
                out.set("data", MAPPER.readTree(res.getOutput()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private ObjectNode handleBlobList() {
        BlobStoreConfig cfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);
        ObjectNode out = ok();
        out.put("defaultPush", nullToEmpty(cfg.defaultPush));
        ArrayNode arr = out.putArray("stores");
        for (Map.Entry<String, BlobStoreConfig.StoreEntry> e : cfg.stores.entrySet()) {
            BlobStoreConfig.StoreEntry s = e.getValue();
            ObjectNode item = arr.addObject();
            item.put("name", e.getKey());
            item.put("provider", nullToEmpty(s.provider));
            item.put("enabled", s.enabled);
            item.put("endpoint", nullToEmpty(s.endpoint));
            item.put("bucket", nullToEmpty(s.bucket));
            item.put("region", nullToEmpty(s.region));
            item.put("prefix", nullToEmpty(s.prefix));
            item.put("localPath", nullToEmpty(s.localPath));
            item.put("hasCredentials", registry.hasStoredCredentials(e.getKey()));
        }
        return out;
    }

    private ObjectNode handleBlobAdd(JsonNode params) throws IOException {
        String name = params.path("name").asText("").trim();
        if (!BlobStoreConfig.isValidStoreName(name)) {
            return errorNode("Invalid blob store name: " + name);
        }
        String provider = params.path("provider").asText(BlobStoreConfig.PROVIDER_S3).trim().toLowerCase(Locale.ROOT);
        Path cfgFile = BlobStoreConfig.configFile(kompileHome);
        BlobStoreConfig cfg = BlobStoreConfig.load(cfgFile);
        BlobStoreConfig.StoreEntry entry = new BlobStoreConfig.StoreEntry();
        entry.enabled = true;
        entry.provider = provider;
        entry.endpoint = blankToNull(params.path("endpoint").asText(null));
        entry.region = params.path("region").asText("us-east-1");
        entry.bucket = blankToNull(params.path("bucket").asText(null));
        entry.prefix = params.path("prefix").asText("");
        entry.pathStyle = params.path("pathStyle").asBoolean(true);
        entry.localPath = blankToNull(params.path("localPath").asText(null));
        entry.fingerprint = blankToNull(params.path("fingerprint").asText(null));
        cfg.stores.put(name, entry);
        cfg.save(cfgFile);

        BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);
        String accessKey = blankToNull(params.path("accessKey").asText(null));
        String secretKey = blankToNull(params.path("secretKey").asText(null));
        String bearerToken = blankToNull(params.path("bearerToken").asText(null));
        if (accessKey != null || secretKey != null) {
            registry.saveS3Credentials(name, accessKey, secretKey);
        }
        if (bearerToken != null) {
            registry.saveBearerToken(name, bearerToken);
        }
        return ok().put("name", name).put("message", "Saved blob store '" + name + "'.");
    }

    private ObjectNode handleBlobRemove(JsonNode params) throws IOException {
        String name = params.path("name").asText("").trim();
        Path cfgFile = BlobStoreConfig.configFile(kompileHome);
        BlobStoreConfig cfg = BlobStoreConfig.load(cfgFile);
        boolean removed = cfg.stores.remove(name) != null;
        if (removed) {
            cfg.save(cfgFile);
            new BlobStoreRegistry(kompileHome).deleteCredentials(name);
        }
        return ok().put("removed", removed).put("name", name);
    }

    private ObjectNode handleMemoryExecute(JsonNode params) throws Exception {
        MemoryTool tool = new MemoryTool();
        ToolResult res = tool.execute(params, mobileToolContext("memory"));
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", !res.isError());
        out.put("title", nullToEmpty(res.getTitle()));
        out.put("output", nullToEmpty(res.getOutput()));
        return out;
    }

    private ObjectNode handleSkillsList() {
        SkillRegistry registry = loadSkillRegistry();
        ObjectNode out = ok();
        ArrayNode arr = out.putArray("skills");
        for (SkillConfig skill : registry.all()) {
            ObjectNode item = arr.addObject();
            item.put("name", skill.getName());
            item.put("displayName", nullToEmpty(skill.getDisplayName()));
            item.put("description", nullToEmpty(skill.getDescription()));
            item.put("category", nullToEmpty(skill.getCategory()));
            item.put("builtIn", skill.isBuiltIn());
            item.put("promptTemplate", nullToEmpty(skill.getPromptTemplate()));
        }
        return out;
    }

    private ObjectNode handleSkillsSave(JsonNode params) throws IOException {
        String name = params.path("name").asText("").trim();
        if (!name.matches("[A-Za-z][A-Za-z0-9_-]{0,63}")) {
            return errorNode("Invalid skill name: " + name);
        }
        String description = params.path("description").asText("").trim();
        String category = params.path("category").asText("custom").trim();
        String body = params.path("promptTemplate").asText("").trim();
        if (body.isEmpty()) {
            return errorNode("Skill promptTemplate must not be blank.");
        }
        Path dir = kompileHome.resolve("skills");
        Files.createDirectories(dir);
        String md = "---\n"
                + "name: " + name + "\n"
                + "description: " + description.replace('\n', ' ') + "\n"
                + "category: " + category + "\n"
                + "---\n\n"
                + body + "\n";
        Files.writeString(dir.resolve(name + ".md"), md, StandardCharsets.UTF_8);
        return ok().put("name", name).put("message", "Saved skill '" + name + "'.");
    }

    private ObjectNode handleSkillsDelete(JsonNode params) throws IOException {
        String name = params.path("name").asText("").trim();
        if (!name.matches("[A-Za-z][A-Za-z0-9_-]{0,63}")) {
            return errorNode("Invalid skill name: " + name);
        }
        boolean deleted = Files.deleteIfExists(kompileHome.resolve("skills").resolve(name + ".md"));
        return ok().put("deleted", deleted).put("name", name);
    }

    private ObjectNode handleRolesList() {
        RoleManager rm = new RoleManager(workDir);
        ObjectNode out = ok();
        out.put("activeRole", nullToEmpty(rm.getActiveRoleName()));
        ArrayNode arr = out.putArray("roles");
        for (RoleConfig role : rm.getAllRoles()) {
            ObjectNode item = arr.addObject();
            item.put("name", role.getName());
            item.put("displayName", nullToEmpty(role.getDisplayName()));
            item.put("description", nullToEmpty(role.getDescription()));
            item.put("category", nullToEmpty(role.getCategory()));
            item.put("builtIn", role.isBuiltIn());
            item.put("active", role.getName().equalsIgnoreCase(nullToEmpty(rm.getActiveRoleName())));
        }
        return out;
    }

    private ObjectNode handleRolesSetActive(JsonNode params) {
        RoleManager rm = new RoleManager(workDir);
        String name = blankToNull(params.path("name").asText(null));
        if (name == null) {
            rm.setActiveRole(null);
            return ok().put("activeRole", "");
        }
        RoleConfig active = rm.setActiveRole(name);
        if (active == null) {
            return errorNode("Unknown role: " + name);
        }
        return ok().put("activeRole", active.getName()).put("displayName", nullToEmpty(active.getDisplayName()));
    }

    private ObjectNode handleMcpList() throws IOException {
        McpConfigStore store = new McpConfigStore(workDir);
        ObjectNode out = ok();
        ArrayNode arr = out.putArray("servers");
        for (McpConfigStore.ConfiguredServer server : store.list(McpConfigStore.View.EFFECTIVE)) {
            ObjectNode item = arr.addObject();
            item.put("name", server.name());
            item.put("scope", server.scope().name().toLowerCase(Locale.ROOT));
            item.put("transport", McpConfigStore.transportOf(server.config()).name().toLowerCase(Locale.ROOT));
            item.put("endpoint", nullToEmpty(McpConfigStore.redactedEndpoint(
                    McpConfigStore.endpointOf(server.config()))));
        }
        return out;
    }

    private ObjectNode handleMcpAdd(JsonNode params) throws IOException {
        String name = params.path("name").asText("").trim();
        String url = params.path("url").asText("").trim();
        String transport = params.path("transport").asText("http").trim().toLowerCase(Locale.ROOT);
        if (name.isEmpty() || url.isEmpty()) {
            return errorNode("Both name and url are required for remote MCP servers.");
        }
        ObjectNode cfg = MAPPER.createObjectNode();
        cfg.put("type", "sse".equals(transport) ? "sse" : "http");
        cfg.put("url", url);
        if (params.has("headers") && params.get("headers").isObject()) {
            cfg.set("headers", params.get("headers"));
        }
        McpConfigStore store = new McpConfigStore(workDir);
        store.put(name, cfg, McpConfigStore.Scope.USER, true);
        return ok().put("name", name).put("message", "Added remote MCP server '" + name + "'.");
    }

    private ObjectNode handleMcpRemove(JsonNode params) throws IOException {
        String name = params.path("name").asText("").trim();
        McpConfigStore store = new McpConfigStore(workDir);
        boolean removed = store.remove(name, McpConfigStore.Scope.USER);
        return ok().put("removed", removed).put("name", name);
    }

    private ObjectNode handlePluginsList() {
        CliExtensionCatalog catalog = safeExtensionCatalog();
        ObjectNode out = ok();
        ArrayNode arr = out.putArray("plugins");
        for (CliExtension ext : catalog.extensions()) {
            CliExtensionDescriptor desc = catalog.descriptorOf(ext);
            ObjectNode item = arr.addObject();
            item.put("id", desc.id());
            item.put("version", nullToEmpty(desc.version()));
            ArrayNode caps = item.putArray("capabilities");
            for (String c : desc.provides()) caps.add(c);
            ArrayNode tools = item.putArray("tools");
            for (CliToolDescriptor td : desc.tools()) {
                ObjectNode tn = tools.addObject();
                tn.put("id", td.id());
                ArrayNode reqs = tn.putArray("requires");
                for (String r : td.requires()) reqs.add(r);
            }
        }
        return out;
    }

    // ── Persistent Sessions / Transcripts ─────────────────────────────────────

    private ObjectNode handleSessionsList() {
        List<ChatHistory.ConversationSummary> list = ChatHistory.listConversations();
        ObjectNode out = ok();
        ArrayNode arr = out.putArray("sessions");
        for (ChatHistory.ConversationSummary s : list) {
            ObjectNode item = arr.addObject();
            item.put("id", s.sessionId());
            item.put("title", nullToEmpty(s.title()));
            item.put("timestamp", nullToEmpty(s.started()));
            item.put("agent", nullToEmpty(s.agent()));
            item.put("lastModified", s.lastModified());
        }
        return out;
    }

    private ObjectNode handleSessionsRead(JsonNode params) throws IOException {
        String sessionId = params.path("sessionId").asText("").trim();
        if (sessionId.isEmpty()) {
            return errorNode("sessionId is required.");
        }
        ChatHistory history = new ChatHistory(sessionId);
        List<ChatHistory.Turn> turns = history.readTurns();
        ObjectNode out = ok();
        out.put("sessionId", sessionId);
        out.put("title", nullToEmpty(history.readSessionTitle()));
        ArrayNode arr = out.putArray("turns");
        for (ChatHistory.Turn t : turns) {
            ObjectNode item = arr.addObject();
            item.put("role", nullToEmpty(t.role()));
            item.put("content", nullToEmpty(t.content()));
        }
        return out;
    }

    private ObjectNode handleSessionsRename(JsonNode params) {
        String sessionId = params.path("sessionId").asText("").trim();
        String title = params.path("title").asText("").trim();
        if (sessionId.isEmpty() || title.isEmpty()) {
            return errorNode("sessionId and title are required.");
        }
        ChatHistory history = new ChatHistory(sessionId);
        String applied = history.renameSession(title);
        return ok().put("sessionId", sessionId).put("title", nullToEmpty(applied));
    }

    private ObjectNode handleSessionsDelete(JsonNode params) throws IOException {
        String sessionId = params.path("sessionId").asText("").trim();
        if (sessionId.isEmpty() || sessionId.contains("/") || sessionId.contains("..")) {
            return errorNode("Invalid sessionId.");
        }
        sessionClients.remove(sessionId);
        sessionHistories.remove(sessionId);
        Path convDir = kompileHome.resolve("conversations");
        boolean deleted = Files.deleteIfExists(convDir.resolve(sessionId + ".txt"));
        return ok().put("sessionId", sessionId).put("deleted", deleted);
    }

    private ObjectNode handleSessionsClearContext(JsonNode params) {
        String sessionId = params.path("sessionId").asText("").trim();
        if (sessionId.isEmpty()) {
            closeSessionClients();
        } else {
            DirectLlmClient removed = sessionClients.remove(sessionId);
            if (removed != null) {
                try { removed.close(); } catch (Exception ignored) { }
            }
        }
        return ok().put("sessionId", sessionId);
    }

    // ── Streaming Agentic Chat (Cloud Providers + Kompile Peer + Host Tools) ──

    /**
     * Starts an asynchronous streaming chat turn through {@link DirectLlmClient}, exposing
     * built-in mobile harness tools (memory, peer, sources, websearch, webfetch) plus any
     * host-provided external tools (such as Android's local {@code .kgraph} tools).
     */
    public String startChatTurn(String paramsJson) {
        try {
            JsonNode params = MAPPER.readTree(paramsJson);
            String userMessage = params.path("message").asText("").trim();
            if (userMessage.isEmpty()) {
                return MAPPER.writeValueAsString(errorNode("Message must not be empty."));
            }
            String sessionId = params.path("sessionId").asText("").trim();
            if (sessionId.isEmpty()) {
                sessionId = "mobile-" + UUID.randomUUID().toString().substring(0, 12);
            }
            String turnId = "turn-" + UUID.randomUUID().toString().substring(0, 12);

            ChatConfig cfg = loadConfig();
            String providerOverride = blankToNull(params.path("provider").asText(null));
            String modelOverride = blankToNull(params.path("model").asText(null));
            String baseUrlOverride = blankToNull(params.path("baseUrl").asText(null));
            String credentialOverride = blankToNull(params.path("credentialName").asText(null));
            String roleOverride = blankToNull(params.path("role").asText(null));
            boolean enableTools = params.path("enableTools").asBoolean(true);
            boolean includeMemory = params.path("includeMemory").asBoolean(cfg.isDefaultMemory());

            if (providerOverride != null) cfg.setProvider(providerOverride);
            if (modelOverride != null) cfg.setModel(modelOverride);
            if (baseUrlOverride != null) cfg.setBaseUrl(baseUrlOverride);
            if (credentialOverride != null) cfg.setCredentialName(credentialOverride);

            if (cfg.getProvider() == null || cfg.getProvider().isBlank()) {
                return MAPPER.writeValueAsString(errorNode("No remote or peer provider selected."));
            }

            List<ObjectNode> hostToolDefs = new ArrayList<>();
            JsonNode hostToolsNode = params.path("hostTools");
            if (hostToolsNode.isArray()) {
                for (JsonNode n : hostToolsNode) {
                    if (n.isObject() && !n.path("name").asText("").isBlank()) {
                        hostToolDefs.add((ObjectNode) n.deepCopy());
                    }
                }
            }

            ChatTurnSession turn = new ChatTurnSession(
                    turnId, sessionId, userMessage, cfg, roleOverride,
                    enableTools, includeMemory, hostToolDefs);
            activeTurns.put(turnId, turn);
            turn.start();

            ObjectNode out = ok();
            out.put("turnId", turnId);
            out.put("sessionId", sessionId);
            out.put("provider", nullToEmpty(cfg.getProvider()));
            out.put("model", nullToEmpty(cfg.getModel()));
            return MAPPER.writeValueAsString(out);
        } catch (Exception e) {
            return errorJson(e);
        }
    }

    public String pollChatEvents(String turnId, long timeoutMs) {
        try {
            ChatTurnSession turn = activeTurns.get(turnId);
            if (turn == null) {
                return MAPPER.writeValueAsString(errorNode("Unknown chat turn: " + turnId));
            }
            ObjectNode out = turn.poll(Math.max(0L, Math.min(timeoutMs, 15_000L)));
            return MAPPER.writeValueAsString(out);
        } catch (Exception e) {
            return errorJson(e);
        }
    }

    public String submitHostToolResult(String turnId, String callId, String resultJson, boolean isError) {
        try {
            ChatTurnSession turn = activeTurns.get(turnId);
            if (turn == null) {
                return MAPPER.writeValueAsString(errorNode("Unknown chat turn: " + turnId));
            }
            turn.completeHostToolCall(callId, resultJson == null ? "" : resultJson, isError);
            return MAPPER.writeValueAsString(ok().put("turnId", turnId).put("callId", callId));
        } catch (Exception e) {
            return errorJson(e);
        }
    }

    public String cancelChatTurn(String turnId) {
        try {
            ChatTurnSession turn = activeTurns.get(turnId);
            if (turn == null) {
                return MAPPER.writeValueAsString(ok().put("cancelled", false));
            }
            turn.cancel();
            return MAPPER.writeValueAsString(ok().put("cancelled", true).put("turnId", turnId));
        } catch (Exception e) {
            return errorJson(e);
        }
    }

    private final class ChatTurnSession {
        private final String turnId;
        private final String sessionId;
        private final String userMessage;
        private final ChatConfig config;
        private final String roleOverride;
        private final boolean enableTools;
        private final boolean includeMemory;
        private final List<ObjectNode> hostToolDefs;

        private final BlockingQueue<ObjectNode> events = new LinkedBlockingQueue<>();
        private final Map<String, CompletableFuture<ToolCallResultInput>> pendingHostCalls = new ConcurrentHashMap<>();
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile boolean finished = false;
        private volatile Thread worker;

        ChatTurnSession(
                String turnId,
                String sessionId,
                String userMessage,
                ChatConfig config,
                String roleOverride,
                boolean enableTools,
                boolean includeMemory,
                List<ObjectNode> hostToolDefs) {
            this.turnId = turnId;
            this.sessionId = sessionId;
            this.userMessage = userMessage;
            this.config = config;
            this.roleOverride = roleOverride;
            this.enableTools = enableTools;
            this.includeMemory = includeMemory;
            this.hostToolDefs = hostToolDefs;
        }

        void start() {
            Thread t = new Thread(this::run, "mobile-chat-" + turnId);
            t.setDaemon(true);
            this.worker = t;
            t.start();
        }

        private void emit(String type, java.util.function.Consumer<ObjectNode> populator) {
            ObjectNode ev = MAPPER.createObjectNode();
            ev.put("type", type);
            populator.accept(ev);
            events.offer(ev);
        }

        private void run() {
            long startMs = System.currentTimeMillis();
            try {
                emit("phase", n -> n.put("phase", "preparing"));

                // Expand /skill invocation if present.
                String effectiveMessage = expandSkillInvocation(userMessage);
                String systemPrompt = buildMobileSystemPrompt(roleOverride, includeMemory);

                ChatHistory history = sessionHistories.computeIfAbsent(sessionId, id -> {
                    ChatHistory h = new ChatHistory(id);
                    try {
                        h.open(nullToEmpty(config.getBaseUrl()), nullToEmpty(config.getProvider()), false, workDir);
                    } catch (IOException ignored) {
                    }
                    return h;
                });
                history.logUserMessage(userMessage);

                // Assemble mobile harness tools + host tools.
                Map<String, CliTool> localTools = new LinkedHashMap<>();
                ArrayNode toolDefs = MAPPER.createArrayNode();
                Map<String, ObjectNode> hostToolsByName = new LinkedHashMap<>();
                if (enableTools) {
                    for (CliTool tool : mobileChatTools()) {
                        localTools.put(tool.id(), tool);
                        ObjectNode def = MAPPER.createObjectNode();
                        def.put("name", tool.id());
                        def.put("description", tool.description());
                        def.set("inputSchema", tool.parameterSchema());
                        toolDefs.add(def);
                    }
                    for (ObjectNode hostDef : hostToolDefs) {
                        String name = hostDef.path("name").asText("");
                        if (!name.isBlank() && !localTools.containsKey(name)) {
                            hostToolsByName.put(name, hostDef);
                            toolDefs.add(hostDef);
                        }
                    }
                }

                String clientKey = sessionId + "::" + nullToEmpty(config.getProvider())
                        + "::" + nullToEmpty(config.getModel())
                        + "::" + nullToEmpty(config.getCredentialName());
                DirectLlmClient client = sessionClients.computeIfAbsent(clientKey,
                        ignored -> new DirectLlmClient(config, MAPPER, workDir));
                client.setTranscriptSessionId(sessionId);
                client.setCancelSignal(cancelled);
                client.setOutputConsumer(chunk -> {
                    if (chunk != null && !chunk.isEmpty()) {
                        emit("text", n -> n.put("delta", chunk));
                    }
                });
                client.setThinkingConsumer(chunk -> {
                    if (chunk != null && !chunk.isEmpty()) {
                        emit("thinking", n -> n.put("delta", chunk));
                    }
                });

                StringBuilder fullAnswer = new StringBuilder();
                List<ToolCallResultInput> pendingResults = null;
                String currentUserInput = effectiveMessage;
                DirectLlmClient.StreamResult lastResult = null;

                for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
                    if (cancelled.get()) {
                        emit("done", n -> n.put("cancelled", true).put("text", fullAnswer.toString()));
                        return;
                    }
                    final int roundIdx = round;
                    emit("phase", n -> n.put("phase", roundIdx == 0 ? "generating" : "continuing"));

                    DirectLlmClient.StreamResult result = client.streamChat(
                            currentUserInput,
                            systemPrompt,
                            toolDefs.isEmpty() ? null : toolDefs,
                            pendingResults);
                    lastResult = result;

                    if (result.text != null && !result.text.isEmpty()) {
                        if (fullAnswer.length() > 0) fullAnswer.append("\n");
                        fullAnswer.append(result.text);
                    }
                    if (result.cancelled || cancelled.get()) {
                        emit("done", n -> n.put("cancelled", true).put("text", fullAnswer.toString()));
                        return;
                    }
                    if (result.failed) {
                        String err = (result.failureMessage != null && !result.failureMessage.isBlank())
                                ? result.failureMessage
                                : "Provider request failed (" + result.failureKind + ")";
                        emit("error", n -> n.put("error", err).put("statusCode", result.failureStatusCode));
                        return;
                    }
                    if (result.toolCalls == null || result.toolCalls.isEmpty()) {
                        break;
                    }

                    // Execute requested tool calls (harness-local or bridged to mobile host).
                    emit("phase", n -> n.put("phase", "tools"));
                    List<ToolCallResultInput> nextResults = new ArrayList<>();
                    ToolContext ctx = mobileToolContext(sessionId);
                    for (ToolCallOutput call : result.toolCalls) {
                        if (cancelled.get()) break;
                        String callId = (call.id == null || call.id.isBlank())
                                ? "call-" + UUID.randomUUID().toString().substring(0, 8)
                                : call.id;
                        String toolName = nullToEmpty(call.name);
                        String argsJson = call.arguments == null ? "{}" : MAPPER.writeValueAsString(call.arguments);

                        emit("tool_call", n -> n.put("callId", callId).put("tool", toolName).put("argsJson", argsJson));

                        ToolCallResultInput toolOut;
                        if (localTools.containsKey(toolName)) {
                            toolOut = executeLocalTool(localTools.get(toolName), callId, call.arguments, ctx);
                        } else if (hostToolsByName.containsKey(toolName)) {
                            toolOut = executeHostTool(callId, toolName, argsJson);
                        } else {
                            toolOut = new ToolCallResultInput(callId, toolName,
                                    "Unknown tool: " + toolName, true);
                        }
                        nextResults.add(toolOut);
                        emit("tool_result", n -> n
                                .put("callId", callId)
                                .put("tool", toolName)
                                .put("output", nullToEmpty(toolOut.output))
                                .put("isError", toolOut.isError));
                    }
                    pendingResults = nextResults;
                    currentUserInput = null;
                }

                long elapsed = System.currentTimeMillis() - startMs;
                String finalText = fullAnswer.toString();
                if (!finalText.isBlank()) {
                    history.logAssistantMessage(finalText, 0, elapsed);
                }
                final DirectLlmClient.StreamResult summary = lastResult;
                emit("done", n -> {
                    n.put("cancelled", false);
                    n.put("text", finalText);
                    n.put("elapsedMs", elapsed);
                    if (summary != null) {
                        n.put("inputTokens", summary.inputTokens);
                        n.put("outputTokens", summary.outputTokens);
                    }
                });
            } catch (Exception e) {
                String msg = e.getMessage() == null || e.getMessage().isBlank()
                        ? e.getClass().getSimpleName() : e.getMessage();
                emit("error", n -> n.put("error", msg));
            } finally {
                finished = true;
            }
        }

        private ToolCallResultInput executeLocalTool(
                CliTool tool, String callId, JsonNode args, ToolContext ctx) {
            try {
                JsonNode effectiveArgs = (args == null || args.isNull()) ? MAPPER.createObjectNode() : args;
                ToolResult res = tool instanceof SourcesTool st
                        ? st.executeWithHome(effectiveArgs, ctx, kompileHome)
                        : tool.execute(effectiveArgs, ctx);
                return new ToolCallResultInput(callId, tool.id(), nullToEmpty(res.getOutput()), res.isError());
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                return new ToolCallResultInput(callId, tool.id(), "Tool error: " + msg, true);
            }
        }

        private ToolCallResultInput executeHostTool(String callId, String toolName, String argsJson) {
            CompletableFuture<ToolCallResultInput> future = new CompletableFuture<>();
            pendingHostCalls.put(callId, future);
            emit("host_tool_call", n -> n
                    .put("callId", callId)
                    .put("tool", toolName)
                    .put("argsJson", argsJson));
            try {
                return future.get(60, TimeUnit.SECONDS);
            } catch (Exception e) {
                return new ToolCallResultInput(callId, toolName,
                        "Host tool '" + toolName + "' timed out or was cancelled.", true);
            } finally {
                pendingHostCalls.remove(callId);
            }
        }

        void completeHostToolCall(String callId, String resultJson, boolean isError) {
            CompletableFuture<ToolCallResultInput> future = pendingHostCalls.remove(callId);
            if (future != null) {
                future.complete(new ToolCallResultInput(callId, "", resultJson, isError));
            }
        }

        ObjectNode poll(long timeoutMs) {
            ObjectNode out = ok();
            out.put("turnId", turnId);
            out.put("sessionId", sessionId);
            ArrayNode arr = out.putArray("events");
            try {
                ObjectNode first = (timeoutMs > 0 && !finished)
                        ? events.poll(timeoutMs, TimeUnit.MILLISECONDS)
                        : events.poll();
                if (first != null) {
                    arr.add(first);
                    ObjectNode next;
                    while ((next = events.poll()) != null) {
                        arr.add(next);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            out.put("finished", finished && events.isEmpty());
            if (finished && events.isEmpty()) {
                activeTurns.remove(turnId);
            }
            return out;
        }

        void cancel() {
            cancelled.set(true);
            for (Map.Entry<String, CompletableFuture<ToolCallResultInput>> e : pendingHostCalls.entrySet()) {
                e.getValue().cancel(true);
            }
            pendingHostCalls.clear();
            Thread t = worker;
            if (t != null) t.interrupt();
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private List<CliTool> mobileChatTools() {
        List<CliTool> list = new ArrayList<>();
        list.add(new MemoryTool());
        list.add(new PeerTool(coordination));
        list.add(new SourcesTool());
        list.add(new WebFetchTool());
        list.add(new WebSearchTool());
        return list;
    }

    private String expandSkillInvocation(String message) {
        if (message == null || !message.startsWith("/")) {
            return message;
        }
        int sp = message.indexOf(' ');
        String name = (sp > 0 ? message.substring(1, sp) : message.substring(1)).trim();
        String args = sp > 0 ? message.substring(sp + 1).trim() : "";
        SkillConfig skill = loadSkillRegistry().get(name);
        return skill == null ? message : skill.expandTemplate(args);
    }

    private String buildMobileSystemPrompt(String roleOverride, boolean includeMemory) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are Kompile Mobile, a local-first AI assistant with access to persistent memory, ")
                .append("paired Kompile peers, unified harness sources, skills, roles, and local knowledge graphs.\n");

        RoleManager rm = new RoleManager(workDir);
        RoleConfig role = roleOverride != null ? rm.getRole(roleOverride) : rm.getActiveRole();
        if (role != null && role.getSystemPrompt() != null && !role.getSystemPrompt().isBlank()) {
            sb.append("\n## Active Role: ").append(role.getDisplayName()).append("\n")
                    .append(role.getSystemPrompt()).append("\n");
        }

        Path sysPromptFile = kompileHome.resolve("system-prompt.md");
        if (Files.isRegularFile(sysPromptFile)) {
            try {
                String custom = Files.readString(sysPromptFile, StandardCharsets.UTF_8).trim();
                if (!custom.isEmpty()) {
                    sb.append("\n## User System Prompt\n").append(custom).append("\n");
                }
            } catch (IOException ignored) {
            }
        }

        if (includeMemory) {
            String mem = MemoryTool.loadMemoryForContext(workDir);
            if (mem != null && !mem.isBlank()) {
                sb.append("\n## Persistent Memory\n").append(mem).append("\n");
            }
        }
        return sb.toString();
    }

    private SkillRegistry loadSkillRegistry() {
        SkillRegistry registry = new SkillRegistry();
        Map<String, SkillConfig> custom = new CustomSkillLoader(workDir).loadAll();
        custom.values().forEach(registry::register);
        return registry;
    }

    private PeerService peerService() {
        return new PeerService(kompileHome, workDir, coordination);
    }

    private CredentialStore credentialStore() {
        return new CredentialStore(kompileHome.resolve(CredentialStore.AUTH_FILE));
    }

    private ChatConfig loadConfig() {
        ChatConfig cfg = ChatConfig.loadGlobal();
        return cfg != null ? cfg : new ChatConfig();
    }

    private ToolContext mobileToolContext(String sessionId) {
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        ToolContext ctx = new ToolContext(sessionId, null, perms, workDir, null);
        ctx.bindCoordinator(coordination);
        return ctx;
    }

    private CliExtensionCatalog safeExtensionCatalog() {
        try {
            return InstalledCliExtensions.discover();
        } catch (Throwable ignored) {
            return new CliExtensionCatalog(List.of(), java.util.Set.of());
        }
    }

    private void closeSessionClients() {
        for (DirectLlmClient client : sessionClients.values()) {
            try { client.close(); } catch (Exception ignored) { }
        }
        sessionClients.clear();
    }

    @Override
    public void close() {
        for (ChatTurnSession turn : activeTurns.values()) {
            turn.cancel();
        }
        activeTurns.clear();
        oauthSessions.closeAll();
        closeSessionClients();
        sessionHistories.clear();
    }

    private static ObjectNode ok() {
        return MAPPER.createObjectNode().put("ok", true);
    }

    private static ObjectNode errorNode(String message) {
        return MAPPER.createObjectNode()
                .put("ok", false)
                .put("error", message == null ? "Unknown error" : message);
    }

    private static String errorJson(Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.isBlank()) msg = t.getClass().getSimpleName();
        try {
            return MAPPER.writeValueAsString(errorNode(msg));
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"" + msg.replace("\"", "'") + "\"}";
        }
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
