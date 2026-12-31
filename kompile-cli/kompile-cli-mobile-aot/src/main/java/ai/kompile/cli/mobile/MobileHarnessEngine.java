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
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.WebAuthBridge;
import ai.kompile.cli.main.auth.oauth.OAuthCredentialManager;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.blob.BlobStoreRegistry;
import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.SessionModelLadder;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatProvider;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelContextResolver;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.format.ConversationCompactor;
import ai.kompile.cli.main.chat.harness.LoopDetector;
import ai.kompile.cli.main.chat.mcp.McpConfigStore;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.CompactionService;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.skill.CustomSkillLoader;
import ai.kompile.cli.main.chat.skill.SkillConfig;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ComputerReplayStore;
import ai.kompile.cli.main.chat.tools.ComputerUseEvent;
import ai.kompile.cli.main.chat.tools.ComputerUseRecorder;
import ai.kompile.cli.main.chat.tools.CostTool;
import ai.kompile.cli.main.chat.tools.EnforcerConfigTool;
import ai.kompile.cli.main.chat.tools.GcTool;
import ai.kompile.cli.main.chat.tools.HooksTool;
import ai.kompile.cli.main.chat.tools.IntegrationsTool;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.chat.tools.PeerTool;
import ai.kompile.cli.main.chat.tools.ProgressTool;
import ai.kompile.cli.main.chat.tools.ProviderAccountsTool;
import ai.kompile.cli.main.chat.tools.SourcesTool;
import ai.kompile.cli.main.chat.tools.TodoReadTool;
import ai.kompile.cli.main.chat.tools.TodoWriteTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.TranscriptSearchTool;
import ai.kompile.cli.main.chat.tools.WebFetchTool;
import ai.kompile.cli.main.chat.tools.WebSearchTool;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.sources.HarnessComponent;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sync.PeerModelClient;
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
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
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
    private static final long MAX_EVENT_IMAGE_B64_CHARS = 2_000_000L;

    private final Path userHome;
    private final Path kompileHome;
    private final Path workDir;
    private final int installedCaCertCount;
    private final CoordinationStateManager coordination;
    private final MobileSettingsBridge settingsBridge;
    private final MobileInsightsBridge insightsBridge;
    private final MobileTasksAndLogsBridge tasksAndLogsBridge;
    private final MobileIntegrationsAndChannelsBridge integrationsAndChannelsBridge;
    private final MobileStorageBridge storageBridge;
    private final MobileAudioBridge audioBridge = new MobileAudioBridge();
    private final MobileWebModelRunnerBridge webModelRunnerBridge;
    private final MobileKourierBridge kourierBridge;
    private final MobileOAuthSessionManager oauthSessions = new MobileOAuthSessionManager();
    private final Map<String, ChatTurnSession> activeTurns = new ConcurrentHashMap<>();
    private final Map<String, DirectLlmClient> sessionClients = new ConcurrentHashMap<>();
    private final Map<String, ChatHistory> sessionHistories = new ConcurrentHashMap<>();
    private final Map<String, Long> sessionLastUsedTokens = new ConcurrentHashMap<>();
    private final ModelContextResolver modelContextResolver = new ModelContextResolver();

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
        this.settingsBridge = new MobileSettingsBridge(this.kompileHome, this.workDir);
        this.insightsBridge = new MobileInsightsBridge(this.kompileHome, this.workDir);
        this.tasksAndLogsBridge = new MobileTasksAndLogsBridge(this.kompileHome, this.workDir, this.coordination);
        this.integrationsAndChannelsBridge = new MobileIntegrationsAndChannelsBridge(this.kompileHome);
        this.storageBridge = new MobileStorageBridge(this.kompileHome, this.workDir);
        this.webModelRunnerBridge = new MobileWebModelRunnerBridge(this.kompileHome);
        this.kourierBridge = new MobileKourierBridge(this.kompileHome);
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
            // Peers (client-only PeerService actions; listener hosting stays out of mobile AOT)
            case "peer.execute" -> peerService().executeClientAction(params);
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
            case "sessions.create" -> handleSessionsCreate(params);
            case "sessions.read" -> handleSessionsRead(params);
            case "sessions.rename" -> handleSessionsRename(params);
            case "sessions.delete" -> handleSessionsDelete(params);
            case "sessions.clear_context" -> handleSessionsClearContext(params);
            case "sessions.state_get" -> settingsBridge.getSessionState(params.path("sessionId").asText("default"));
            case "sessions.state_set" -> settingsBridge.updateSessionState(params);
            // Slash Commands & Chat Capabilities / Compaction
            case "command.catalog" -> handleCommandCatalog();
            case "command.execute" -> handleCommandExecute(params);
            case "chat.capabilities" -> handleChatCapabilities();
            case "chat.context_budget" -> handleContextBudget(params);
            case "chat.compact" -> handleCompact(params);
            // Session Config, Failover, Safety (Permissions & Hooks), Enforcer, Reminders, Loops, Queue
            case "settings.subagents_get" -> settingsBridge.getSubagentPolicy();
            case "settings.subagents_set" -> settingsBridge.saveSubagentPolicy(params);
            case "settings.failover_get" -> settingsBridge.getFailover(params);
            case "settings.failover_set" -> settingsBridge.saveFailover(params);
            case "settings.permissions_get" -> settingsBridge.getPermissions(mobileToolContext(params.path("sessionId").asText("default")));
            case "settings.permissions_set" -> settingsBridge.mutatePermissions(params, mobileToolContext(params.path("sessionId").asText("default")));
            case "settings.hooks_get" -> settingsBridge.getHooks(mobileToolContext(params.path("sessionId").asText("default")));
            case "settings.hooks_mutate" -> settingsBridge.mutateHooks(params, mobileToolContext(params.path("sessionId").asText("default")));
            case "settings.enforcers_get" -> settingsBridge.getEnforcers();
            case "settings.enforcers_set" -> settingsBridge.saveEnforcer(params);
            case "settings.autocompact_get" -> settingsBridge.getAutoCompact(loadConfig());
            case "settings.autocompact_set" -> settingsBridge.setAutoCompact(loadConfig(), params);
            case "reminders.list" -> settingsBridge.listReminders(params);
            case "reminders.add" -> settingsBridge.addReminder(params);
            case "reminders.remove" -> settingsBridge.removeReminder(params);
            case "reminders.clear" -> settingsBridge.clearReminders(params);
            case "loops.list" -> settingsBridge.listLoops(params);
            case "loops.add" -> settingsBridge.addLoop(params);
            case "loops.remove" -> settingsBridge.mutateLoop("remove", params);
            case "loops.pause" -> settingsBridge.mutateLoop("pause", params);
            case "loops.resume" -> settingsBridge.mutateLoop("resume", params);
            case "queue.list" -> settingsBridge.listQueue(params);
            case "queue.add" -> settingsBridge.addQueueItem(params);
            case "queue.remove" -> settingsBridge.removeQueueItem(params);
            case "queue.clear" -> settingsBridge.clearQueue(params);
            // Dashboard, Insights, Cost & Metrics
            case "insights.query" -> insightsBridge.queryInsights(params, mobileToolContext(params.path("sessionId").asText("default")));
            case "insights.config_get" -> insightsBridge.getInsightsConfig();
            case "insights.config_set" -> insightsBridge.saveInsightsConfig(params);
            case "insights.cost" -> insightsBridge.getCostReport(params, mobileToolContext(params.path("sessionId").asText("default")));
            case "insights.usage" -> insightsBridge.getUsageQuota(loadConfig());
            case "insights.dashboard" -> insightsBridge.getDashboard(params, mobileToolContext(params.path("sessionId").asText("default")));
            case "metrics.summary" -> insightsBridge.getSessionMetrics(params);
            // Tasks, Durable Subagents & Logs
            case "tasks.todos" -> tasksAndLogsBridge.handleTodos(params, mobileToolContext(params.path("sessionId").asText("default")));
            case "tasks.progress" -> tasksAndLogsBridge.handleProgressReports(params);
            case "tasks.timeline" -> tasksAndLogsBridge.handleTimeline(params, mobileToolContext(params.path("sessionId").asText("default")));
            case "subagents.manage" -> tasksAndLogsBridge.handleSubagents(params, mobileToolContext(params.path("sessionId").asText("default")));
            case "subagents.breakdown" -> tasksAndLogsBridge.handleSubagentBreakdown(params);
            case "logs.list" -> tasksAndLogsBridge.listLogs(params);
            case "logs.read" -> tasksAndLogsBridge.readLog(params);
            // Auth Extensions (OAuth Client Registration) + Integrations & Channels
            case "auth.client_set" -> handleAuthMutation("client-set", params);
            case "auth.client_remove" -> handleAuthMutation("client-remove", params);
            case "integrations.status" -> integrationsAndChannelsBridge.integrationsStatus(credentialStore());
            case "integrations.client_set" -> integrationsAndChannelsBridge.integrationsAction("client-set", params, credentialStore());
            case "integrations.client_remove" -> integrationsAndChannelsBridge.integrationsAction("client-remove", params, credentialStore());
            case "integrations.obsidian_save" -> integrationsAndChannelsBridge.integrationsAction("obsidian-save", params, credentialStore());
            case "integrations.obsidian_remove" -> integrationsAndChannelsBridge.integrationsAction("obsidian-remove", params, credentialStore());
            case "integrations.erp_save" -> integrationsAndChannelsBridge.integrationsAction("erp-save", params, credentialStore());
            case "integrations.erp_remove" -> integrationsAndChannelsBridge.integrationsAction("erp-remove", params, credentialStore());
            case "integrations.execute" -> integrationsAndChannelsBridge.integrationsExecuteTool(params, mobileToolContext(params.path("sessionId").asText("default")));
            case "channels.providers" -> integrationsAndChannelsBridge.channelProviders(params);
            case "channels.list" -> integrationsAndChannelsBridge.listChannels(params);
            case "channels.save" -> integrationsAndChannelsBridge.saveChannel(params);
            case "channels.enable" -> integrationsAndChannelsBridge.toggleChannel(params, true);
            case "channels.disable" -> integrationsAndChannelsBridge.toggleChannel(params, false);
            case "channels.delete" -> integrationsAndChannelsBridge.deleteChannel(params);
            case "channels.test" -> integrationsAndChannelsBridge.testOrDeliverChannel(params, false);
            case "channels.deliver" -> integrationsAndChannelsBridge.testOrDeliverChannel(params, true);
            case "channels.telegram_start_pairing" -> integrationsAndChannelsBridge.telegramAction("start_pairing", params);
            case "channels.telegram_get_pairing" -> integrationsAndChannelsBridge.telegramAction("get_pairing", params);
            case "channels.telegram_approve_pairing" -> integrationsAndChannelsBridge.telegramAction("approve_pairing", params);
            case "channels.telegram_reject_pairing" -> integrationsAndChannelsBridge.telegramAction("reject_pairing", params);
            case "channels.telegram_diagnostics" -> integrationsAndChannelsBridge.telegramAction("diagnostics", params);
            case "channels.telegram_webhook_get" -> integrationsAndChannelsBridge.telegramAction("webhook_get", params);
            case "channels.telegram_webhook_delete" -> integrationsAndChannelsBridge.telegramAction("webhook_delete", params);
            // Storage & Disk Space / GC
            case "storage.overview" -> storageBridge.overview();
            case "storage.browse" -> storageBridge.browse(params);
            case "storage.gc" -> storageBridge.runGc(params, mobileToolContext(params.path("sessionId").asText("default")));
            case "storage.config_get" -> storageBridge.getGcConfig();
            case "storage.config_set" -> storageBridge.saveGcConfig(params);
            case "storage.log_retention_set" -> storageBridge.saveLogRetention(params);
            case "storage.caches_clear" -> storageBridge.clearCachesOrTmp(false);
            case "storage.tmp_clear" -> storageBridge.clearCachesOrTmp(true);
            case "storage.session_tmp_clear" -> storageBridge.clearSessionTmp(params);
            // Blob test & Skill expand & Role CRUD
            case "blob.test" -> handleBlobTest(params);
            case "skills.expand" -> handleSkillsExpand(params);
            case "roles.save" -> handleRolesSave(params);
            case "roles.delete" -> handleRolesDelete(params);
            // Real-time audio synthesis streaming
            case "audio.stream_start" -> audioBridge.startStream(params);
            case "audio.stream_poll" -> audioBridge.pollStream(params);
            case "audio.stream_cancel" -> audioBridge.cancelStream(params);
            // Self-contained WebGPU + WebAssembly SDX model runner
            case "models.web_runner_status" -> webModelRunnerBridge.status();
            case "models.web_runner_serve" -> webModelRunnerBridge.serve(params);
            case "models.web_runner_stop" -> webModelRunnerBridge.stop();
            case "models.web_runner_package" -> webModelRunnerBridge.packageModel(params);
            // Embedded Kourier (real-time peer events, shared inbox/notifications, schedules)
            case "kourier.snapshot" -> kourierBridge.snapshot(params);
            case "kourier.models" -> kourierBridge.models(params);
            case "kourier.schedule_upsert" -> kourierBridge.scheduleUpsert(params);
            case "kourier.schedule_action" -> kourierBridge.scheduleAction(params);
            case "kourier.inbox_ack" -> kourierBridge.inboxAck(params);
            case "kourier.session_prompt" -> kourierBridge.sessionPrompt(params);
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
        String previousProvider = nullToEmpty(cfg.getProvider());
        String nextProvider = previousProvider;
        if (params.has("provider")) {
            String rawProv = blankToNull(params.path("provider").asText(null));
            if (rawProv != null && "local".equalsIgnoreCase(rawProv)) {
                rawProv = "kompile-local";
            }
            cfg.setProvider(rawProv);
            nextProvider = nullToEmpty(rawProv);
        }
        boolean providerChanged = !previousProvider.equalsIgnoreCase(nextProvider);
        if (providerChanged) {
            if (!params.has("baseUrl")) {
                cfg.setBaseUrl(null);
            }
            if (!params.has("credentialName")) {
                cfg.setCredentialName(null);
            }
            if (!params.has("authMethod")) {
                cfg.setAuthenticationMethod(null);
            }
        }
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
        if ("kompile-peer".equalsIgnoreCase(providerId)) {
            return handlePeerProviderModels(params);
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

    private ObjectNode handlePeerProviderModels(JsonNode params) throws IOException {
        String peerFilter = params.path("peer").asText("").trim();
        boolean singlePeer = !peerFilter.isEmpty() && !"all".equalsIgnoreCase(peerFilter);

        ObjectNode out = ok();
        out.put("provider", "kompile-peer");
        if (singlePeer) {
            out.put("peer", peerFilter);
        }
        ArrayNode modelsOut = out.putArray("models");
        ArrayNode peersOut = out.putArray("peers");
        ArrayNode errorsOut = out.putArray("peerErrors");

        if (singlePeer) {
            try {
                ObjectNode single = PeerModelClient.listPeerModels(kompileHome, peerFilter);
                peersOut.add(single);
                appendPeerModels(single.path("models"), peerFilter, modelsOut);
            } catch (Exception e) {
                String msg = formatError(e);
                errorsOut.add(peerFilter + ": " + msg);
                ObjectNode errPeer = peersOut.addObject();
                errPeer.put("ok", false);
                errPeer.put("peer", peerFilter);
                errPeer.put("error", msg);
                errPeer.put("count", 0);
                errPeer.putArray("models");
            }
        } else {
            ObjectNode discovered = PeerModelClient.discoverAllPeerModels(kompileHome);
            JsonNode rawPeers = discovered.path("peers");
            if (rawPeers.isArray()) {
                for (JsonNode p : rawPeers) {
                    peersOut.add(p);
                    if (!p.path("ok").asBoolean(true)) {
                        String pName = p.path("peer").asText("").trim();
                        String err = p.path("error").asText("").trim();
                        if (!err.isEmpty()) {
                            errorsOut.add(pName.isEmpty() ? err : pName + ": " + err);
                        }
                    }
                }
            }
            if (!discovered.path("error").asText("").isBlank()) {
                errorsOut.add(discovered.path("error").asText(""));
            }
            appendPeerModels(discovered.path("models"), "", modelsOut);
        }

        if (!modelsOut.isEmpty()) {
            out.put("status", ModelDiscovery.Status.SUCCESS.name());
            out.put("message", "Found " + modelsOut.size() + " peer model" + (modelsOut.size() == 1 ? "" : "s") + ".");
        } else if (!errorsOut.isEmpty()) {
            out.put("status", ModelDiscovery.Status.UNAVAILABLE.name());
            out.put("message", errorsOut.get(0).asText("No peer models available."));
        } else if (peersOut.isEmpty()) {
            out.put("status", ModelDiscovery.Status.SUCCESS_EMPTY.name());
            out.put("message", "No paired TLS peers yet. Pair a peer first, then start it with `kompile peer listen --bind 0.0.0.0 --port 7337 --allow-models --only skills,memories,roles,transcripts --yes`.");
        } else {
            out.put("status", ModelDiscovery.Status.SUCCESS_EMPTY.name());
            out.put("message", "Connected peers did not report any local/staged models. Install or stage a model on your peer and start it with `--allow-models`.");
        }
        return out;
    }

    private static void appendPeerModels(JsonNode rawModels, String fallbackPeer, ArrayNode target) {
        if (rawModels == null || !rawModels.isArray()) return;
        for (JsonNode m : rawModels) {
            if (!m.isObject()) continue;
            String peer = m.path("peer").asText(fallbackPeer).trim();
            String remoteId = m.path("remoteModelId").asText(m.path("id").asText("")).trim();
            String qualifiedId = m.path("qualifiedId").asText("").trim();
            if (qualifiedId.isEmpty()) {
                if (remoteId.isEmpty()) continue;
                qualifiedId = (!peer.isEmpty() && !remoteId.startsWith(peer + "/")) ? (peer + "/" + remoteId) : remoteId;
            }
            if (remoteId.isEmpty()) {
                int slash = qualifiedId.indexOf('/');
                remoteId = slash > 0 ? qualifiedId.substring(slash + 1) : qualifiedId;
            }
            ObjectNode item = target.addObject();
            item.put("id", qualifiedId);
            item.put("qualifiedId", qualifiedId);
            item.put("remoteModelId", remoteId);
            item.put("peerModelId", remoteId);
            item.put("name", remoteId);
            if (!peer.isEmpty()) item.put("peer", peer);
            item.put("provider", "kompile-peer");
            item.put("contextWindow", Math.max(0, m.path("contextWindow").asInt(0)));
            item.put("maxOutputTokens", Math.max(0, m.path("maxOutputTokens").asInt(0)));
            String defaultThinking = m.path("defaultThinking").asText(m.path("defaultVariant").asText("")).trim();
            if (!defaultThinking.isEmpty()) {
                item.put("defaultVariant", defaultThinking);
            }
            ArrayNode variants = item.putArray("variants");
            JsonNode tv = m.path("thinkingVariants");
            if (!tv.isArray()) tv = m.path("variants");
            if (tv.isArray()) {
                for (JsonNode v : tv) {
                    String val = v.asText("").trim();
                    if (!val.isEmpty()) variants.add(val);
                }
            }
        }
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

    private ObjectNode handleSessionsCreate(JsonNode params) throws IOException {
        String requestedId = params.path("sessionId").asText("").trim();
        String sessionId = (requestedId.isEmpty() || requestedId.contains("/") || requestedId.contains(".."))
                ? "mobile-" + UUID.randomUUID().toString().substring(0, 12)
                : requestedId;
        String title = params.path("title").asText("").trim();
        ChatConfig cfg = loadConfig();
        ChatHistory history = new ChatHistory(sessionId, kompileHome);
        try {
            history.open(nullToEmpty(cfg.getBaseUrl()), nullToEmpty(cfg.getProvider()), false, workDir);
            if (!title.isEmpty()) {
                history.logSystem("Session created: " + title);
            }
        } finally {
            history.close();
        }
        if (!title.isEmpty() && Files.isRegularFile(history.getTranscriptFile())) {
            KompileTranscriptFormat.writeTitleOverride(history.getTranscriptFile(), title);
        }
        ObjectNode out = ok();
        out.put("id", sessionId);
        out.put("sessionId", sessionId);
        out.put("title", title.isEmpty() ? sessionId : title);
        out.put("updatedAt", java.time.Instant.now().toString());
        out.put("messageCount", 0);
        return out;
    }

    private ObjectNode handleSessionsRead(JsonNode params) throws IOException {
        String sessionId = params.path("sessionId").asText("").trim();
        if (sessionId.isEmpty()) {
            return errorNode("sessionId is required.");
        }
        ChatHistory history = new ChatHistory(sessionId);
        ObjectNode out = ok();
        out.put("sessionId", sessionId);
        out.put("title", nullToEmpty(history.readSessionTitle()));
        ArrayNode arr = out.putArray("turns");
        Path transcriptFile = kompileHome.resolve("conversations").resolve(sessionId + ".txt");
        if (Files.isRegularFile(transcriptFile)) {
            for (ChatSourceAdapter.RichTurn rt : KompileTranscriptFormat.readRichTurns(transcriptFile)) {
                ObjectNode item = arr.addObject();
                item.put("role", nullToEmpty(rt.role()));
                item.put("content", nullToEmpty(rt.content()));
                if (rt.thinking() != null && !rt.thinking().isBlank()) {
                    item.put("thinking", rt.thinking());
                }
            }
        } else {
            for (ChatHistory.Turn t : history.readTurns()) {
                ObjectNode item = arr.addObject();
                item.put("role", nullToEmpty(t.role()));
                item.put("content", nullToEmpty(t.content()));
            }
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
            sessionLastUsedTokens.clear();
        } else {
            sessionClients.entrySet().removeIf(entry -> {
                if (entry.getKey().startsWith(sessionId + "::") || entry.getKey().equals(sessionId)) {
                    try { entry.getValue().close(); } catch (Exception ignored) { }
                    return true;
                }
                return false;
            });
            sessionLastUsedTokens.put(sessionId, 0L);
        }
        return ok().put("sessionId", sessionId);
    }

    // ── Slash Commands, Capabilities, Context Budget & Compaction ─────────────

    private ObjectNode handleCommandCatalog() {
        ObjectNode out = ok();
        ArrayNode commands = out.putArray("commands");
        for (ChatCommandCatalog.Entry entry : ChatCommandCatalog.entries()) {
            if (entry.webSupport() == ChatCommandCatalog.WebSupport.SUPPORTED) {
                ObjectNode item = commands.addObject();
                item.put("name", entry.name());
                item.put("command", "/" + entry.name());
                item.put("support", entry.webSupport().name());
            }
        }
        for (SkillConfig skill : loadSkillRegistry().all()) {
            ObjectNode item = commands.addObject();
            item.put("name", skill.getName());
            item.put("command", "/" + skill.getName());
            item.put("support", "SKILL");
            item.put("description", nullToEmpty(skill.getDescription()));
        }
        return out;
    }

    private ObjectNode handleCommandExecute(JsonNode params) throws Exception {
        String raw = params.path("command").asText("").trim();
        if (raw.isEmpty()) {
            raw = params.path("input").asText("").trim();
        }
        if (raw.isEmpty()) {
            return errorNode("Command text is required.");
        }
        if (!raw.startsWith("/")) {
            raw = "/" + raw;
        }
        String sessionId = params.path("sessionId").asText("default").trim();
        if (sessionId.isEmpty()) sessionId = "default";

        String body = raw.substring(1).trim();
        int sp = body.indexOf(' ');
        String name = (sp >= 0 ? body.substring(0, sp) : body).toLowerCase(Locale.ROOT);
        String args = sp >= 0 ? body.substring(sp + 1).trim() : "";

        ObjectNode req = MAPPER.createObjectNode();
        req.put("sessionId", sessionId);
        req.put("arguments", args);

        ObjectNode out = switch (name) {
            case "help" -> buildHelpCommandOutput();
            case "status" -> dispatch("config.get", req);
            case "stats", "cost" -> dispatch("insights.cost", req);
            case "insights" -> dispatch("insights.query", req);
            case "dashboard" -> {
                req.put("topic", args.isEmpty() ? "overview" : args);
                yield dispatch("insights.dashboard", req);
            }
            case "todos", "todo" -> dispatch("tasks.todos", req);
            case "progress-reports" -> {
                req.put("subagentsOnly", false);
                yield dispatch("tasks.progress", req);
            }
            case "progress-reports-subagents" -> {
                req.put("subagentsOnly", true);
                yield dispatch("tasks.progress", req);
            }
            case "timeline" -> dispatch("tasks.timeline", req);
            case "subagents" -> dispatch("subagents.manage", req);
            case "subagent-breakdown" -> dispatch("subagents.breakdown", req);
            case "logs" -> dispatch("logs.list", req);
            case "plan" -> {
                if ("on".equalsIgnoreCase(args) || "true".equalsIgnoreCase(args)) {
                    req.put("planMode", true);
                    yield dispatch("sessions.state_set", req);
                } else if ("off".equalsIgnoreCase(args) || "false".equalsIgnoreCase(args)) {
                    req.put("planMode", false);
                    yield dispatch("sessions.state_set", req);
                } else {
                    yield dispatch("sessions.state_get", req);
                }
            }
            case "mode" -> {
                if (!args.isEmpty()) {
                    req.put("mode", args);
                    yield dispatch("sessions.state_set", req);
                }
                yield dispatch("sessions.state_get", req);
            }
            case "thinking" -> {
                if (!args.isEmpty()) {
                    req.put("thinking", args);
                    yield dispatch("sessions.state_set", req);
                }
                yield dispatch("sessions.state_get", req);
            }
            case "auto-compact" -> {
                if ("on".equalsIgnoreCase(args) || "off".equalsIgnoreCase(args)) {
                    req.put("enabled", "on".equalsIgnoreCase(args));
                    yield dispatch("settings.autocompact_set", req);
                }
                yield dispatch("settings.autocompact_get", req);
            }
            case "compact" -> dispatch("chat.compact", req);
            case "clear" -> dispatch("sessions.clear_context", req);
            case "title" -> {
                req.put("title", args);
                yield dispatch("sessions.rename", req);
            }
            case "sessions" -> dispatch("sessions.list", req);
            case "permissions" -> dispatch("settings.permissions_get", req);
            case "hooks" -> dispatch("settings.hooks_get", req);
            case "enforcer" -> dispatch("settings.enforcers_get", req);
            case "reminders", "reminder" -> dispatch("reminders.list", req);
            case "loop", "loops" -> dispatch("loops.list", req);
            case "queue" -> dispatch("queue.list", req);
            case "skills" -> dispatch("skills.list", req);
            case "roles" -> dispatch("roles.list", req);
            case "sources" -> {
                req.put("action", "list");
                yield dispatch("sources.execute", req);
            }
            case "peers" -> {
                req.put("action", "list");
                yield dispatch("peer.execute", req);
            }
            case "integrations" -> dispatch("integrations.status", req);
            case "channels" -> dispatch("channels.list", req);
            case "storage" -> dispatch("storage.overview", req);
            case "gc" -> {
                req.put("dryRun", !args.contains("apply") && !args.contains("run"));
                yield dispatch("storage.gc", req);
            }
            default -> {
                req.put("name", name);
                req.put("arguments", args);
                ObjectNode skillExpanded = handleSkillsExpand(req);
                if (skillExpanded.path("ok").asBoolean(false)) {
                    skillExpanded.put("status", "MODEL_INPUT");
                    skillExpanded.put("command", "/" + name);
                    skillExpanded.put("handled", true);
                    skillExpanded.put("text", "Expanded skill /" + name);
                    yield skillExpanded;
                }
                ObjectNode unknown = ok();
                unknown.put("status", "UNKNOWN_COMMAND");
                unknown.put("command", "/" + name);
                unknown.put("handled", true);
                unknown.put("text", "Unknown command: /" + name + ". Type /help for supported commands.");
                yield unknown;
            }
        };
        if (!out.has("command")) out.put("command", "/" + name);
        if (!out.has("handled")) out.put("handled", true);
        if (!out.has("text") && !out.has("output")) {
            out.put("text", out.toPrettyString());
        }
        if (!out.has("output") && out.has("text")) {
            out.put("output", out.path("text").asText(""));
        }
        out.put("sessionId", sessionId);
        return out;
    }

    private ObjectNode buildHelpCommandOutput() {
        ObjectNode out = ok();
        StringBuilder sb = new StringBuilder("Available commands:\n");
        for (ChatCommandCatalog.Entry entry : ChatCommandCatalog.entries()) {
            if (entry.webSupport() == ChatCommandCatalog.WebSupport.SUPPORTED) {
                sb.append("  /").append(entry.name()).append('\n');
            }
        }
        out.put("status", "COMPLETED");
        out.put("text", sb.toString().trim());
        out.put("output", sb.toString().trim());
        return out;
    }

    private ObjectNode handleChatCapabilities() {
        ObjectNode out = ok();
        out.put("slashCommands", true);
        out.put("attachments", true);
        out.put("planMode", true);
        out.put("thinkingControl", true);
        out.put("failoverLadders", true);
        out.put("compaction", true);
        out.put("insights", true);
        out.put("storageGc", true);
        out.put("integrations", true);
        out.put("channels", true);
        out.put("peerHostControl", true);
        out.set("commands", handleCommandCatalog().path("commands"));
        return out;
    }

    private record ResolvedContextBudget(
            int contextWindow,
            int maxOutputTokens,
            int modelMaxContextWindow,
            int inputBudgetTokens) {}

    private DirectLlmClient findActiveClient(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        for (Map.Entry<String, DirectLlmClient> e : sessionClients.entrySet()) {
            if (e.getKey().startsWith(sessionId + "::") || e.getKey().equals(sessionId)) {
                return e.getValue();
            }
        }
        return null;
    }

    private ResolvedContextBudget resolveContextBudget(ChatConfig cfg, DirectLlmClient activeClient) {
        ModelContextResolver.ModelLimits limits = activeClient != null
                ? activeClient.contextBudgetLimits(modelContextResolver, null)
                : modelContextResolver.resolveLimits(cfg, null);
        int contextWindow = limits.contextWindow() > 0 ? limits.contextWindow() : 128_000;
        int maxOutput = limits.maxOutputTokens() > 0 ? limits.maxOutputTokens() : 8_192;
        int modelMax = modelContextResolver.resolveNativeMaxContextWindow(cfg, null);
        if (activeClient != null) {
            long learned = activeClient.learnedContextWindowTokens();
            if (learned > 0 && learned < Integer.MAX_VALUE) {
                int learnedInt = (int) learned;
                contextWindow = Math.min(contextWindow, learnedInt);
                modelMax = modelMax > 0 ? Math.min(modelMax, learnedInt) : learnedInt;
            }
        }
        if (modelMax <= 0) {
            modelMax = contextWindow;
        }
        if (cfg.getContextWindowTokens() > 0) {
            int capped = modelMax > 0 ? Math.min(cfg.getContextWindowTokens(), modelMax) : cfg.getContextWindowTokens();
            if (capped >= 512) {
                contextWindow = capped;
            }
        }
        if (cfg.getMaxOutputTokens() > 0 && cfg.getMaxOutputTokens() < contextWindow) {
            maxOutput = cfg.getMaxOutputTokens();
        }
        CompactionService comp = new CompactionService(MAPPER, contextWindow);
        comp.configure(cfg.isAutoCompactEnabled(), cfg.getAutoCompactThreshold(), maxOutput, cfg.getCompactionReserveTokens());
        return new ResolvedContextBudget(contextWindow, maxOutput, modelMax, comp.triggerTokens());
    }

    private List<ChatHistory.Turn> readActiveWindowTurns(String sessionId) {
        Path transcriptFile = kompileHome.resolve("conversations").resolve(sessionId + ".txt");
        if (Files.isRegularFile(transcriptFile)) {
            try {
                List<ChatSourceAdapter.RichTurn> rich = KompileTranscriptFormat.readRichTurns(transcriptFile);
                int lastCompactionIdx = -1;
                for (int i = rich.size() - 1; i >= 0; i--) {
                    if ("compaction".equalsIgnoreCase(rich.get(i).role())) {
                        lastCompactionIdx = i;
                        break;
                    }
                }
                List<ChatHistory.Turn> active = new ArrayList<>();
                if (lastCompactionIdx >= 0) {
                    String payload = nullToEmpty(rich.get(lastCompactionIdx).content());
                    String summaryText = extractCompactionSummaryText(payload);
                    if (!summaryText.isBlank()) {
                        active.add(new ChatHistory.Turn("user", summaryText));
                    }
                    for (int i = lastCompactionIdx + 1; i < rich.size(); i++) {
                        ChatSourceAdapter.RichTurn rt = rich.get(i);
                        if (!"compaction".equalsIgnoreCase(rt.role())) {
                            active.add(new ChatHistory.Turn(rt.role(), nullToEmpty(rt.content())));
                        }
                    }
                    return active;
                }
                for (ChatSourceAdapter.RichTurn rt : rich) {
                    active.add(new ChatHistory.Turn(rt.role(), nullToEmpty(rt.content())));
                }
                return active;
            } catch (Exception ignored) {
            }
        }
        try {
            return new ChatHistory(sessionId).readTurns();
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private String extractCompactionSummaryText(String rawPayload) {
        if (rawPayload == null || rawPayload.isBlank()) return "";
        try {
            JsonNode node = MAPPER.readTree(rawPayload);
            if (node != null && node.isObject()) {
                return node.path("summary").asText("");
            }
        } catch (Exception ignored) {
        }
        return rawPayload;
    }

    private long estimateWindowTokens(String sessionId, DirectLlmClient activeClient, List<ChatHistory.Turn> activeTurns) {
        if (activeClient != null) {
            long clientEst = activeClient.lastRequestEstimateTokens();
            if (clientEst > 0L) {
                return clientEst;
            }
        }
        Long recorded = sessionLastUsedTokens.get(sessionId);
        if (recorded != null) {
            return Math.max(0L, recorded);
        }
        long totalChars = 0L;
        for (ChatHistory.Turn t : activeTurns) {
            totalChars += nullToEmpty(t.content()).length();
        }
        return totalChars / 4L;
    }

    private ObjectNode handleContextBudget(JsonNode params) {
        String sessionId = params.path("sessionId").asText("default").trim();
        if (sessionId.isEmpty()) sessionId = "default";
        ChatConfig cfg = loadConfig();
        DirectLlmClient activeClient = findActiveClient(sessionId);
        ResolvedContextBudget resolved = resolveContextBudget(cfg, activeClient);
        List<ChatHistory.Turn> activeTurns = readActiveWindowTurns(sessionId);
        long estimatedTokens = estimateWindowTokens(sessionId, activeClient, activeTurns);
        double pct = resolved.contextWindow() > 0
                ? Math.min(100.0, (estimatedTokens * 100.0) / resolved.contextWindow())
                : 0.0;
        ObjectNode out = ok();
        out.put("sessionId", sessionId);
        out.put("estimatedTokens", estimatedTokens);
        out.put("usedTokens", estimatedTokens);
        out.put("contextWindowTokens", resolved.contextWindow());
        out.put("maxTokens", resolved.contextWindow());
        out.put("modelMaxContextWindow", resolved.modelMaxContextWindow());
        out.put("maxOutputTokens", resolved.maxOutputTokens());
        out.put("inputBudgetTokens", resolved.inputBudgetTokens());
        out.put("percentUsed", Math.round(pct * 10.0) / 10.0);
        out.put("autoCompactEnabled", cfg.isAutoCompactEnabled());
        out.put("autoCompactThreshold", cfg.getAutoCompactThreshold());
        out.put("messageCount", activeTurns.size());
        return out;
    }

    private ObjectNode handleCompact(JsonNode params) {
        String sessionId = params.path("sessionId").asText("default").trim();
        if (sessionId.isEmpty()) sessionId = "default";
        return compactSessionInternal(sessionId, loadConfig(), findActiveClient(sessionId), false);
    }

    private ObjectNode compactSessionInternal(
            String sessionId, ChatConfig cfg, DirectLlmClient activeClient, boolean isAuto) {
        ResolvedContextBudget resolved = resolveContextBudget(cfg, activeClient);
        List<ChatHistory.Turn> activeTurns = readActiveWindowTurns(sessionId);
        int tokensBefore = (int) Math.min(Integer.MAX_VALUE, estimateWindowTokens(sessionId, activeClient, activeTurns));
        ChatHistory history = sessionHistories.computeIfAbsent(sessionId, id -> {
            ChatHistory h = new ChatHistory(id);
            try {
                h.open(nullToEmpty(cfg.getBaseUrl()), nullToEmpty(cfg.getProvider()), false, workDir);
            } catch (IOException ignored) {
            }
            return h;
        });

        if (activeClient != null) {
            try {
                DirectLlmClient.NativeCompactionResult res = activeClient.tryNativeCompact(null);
                if (res != null && res.applied()) {
                    String summaryText = nullToEmpty(res.portableSummary());
                    int tokensAfter = !summaryText.isBlank()
                            ? Math.max(1, summaryText.length() / 4)
                            : Math.max(0, (int) Math.min(Integer.MAX_VALUE, activeClient.lastRequestEstimateTokens()));
                    sessionLastUsedTokens.put(sessionId, (long) tokensAfter);
                    history.logCompaction(
                            tokensBefore, tokensAfter, resolved.contextWindow(),
                            nullToEmpty(cfg.getModel()), false, "native", summaryText);
                    String msg = (isAuto ? "Auto-compacted" : "Compacted")
                            + " session natively (~" + tokensBefore + " -> ~" + tokensAfter + " tokens).";
                    return ok()
                            .put("sessionId", sessionId)
                            .put("compacted", true)
                            .put("auto", isAuto)
                            .put("strategy", "native")
                            .put("tokensBefore", tokensBefore)
                            .put("tokensAfter", tokensAfter)
                            .put("contextWindow", resolved.contextWindow())
                            .put("summary", summaryText)
                            .put("message", msg);
                }
            } catch (Exception ignored) {
            }
        }

        if (!activeTurns.isEmpty()) {
            int maxChars = Math.max(4_000, Math.min(24_000, resolved.contextWindow()));
            ConversationCompactor.CompactResult compacted = ConversationCompactor.compact(activeTurns, maxChars, 4);
            StringBuilder summaryBuilder = new StringBuilder();
            for (ChatHistory.Turn t : compacted.turns()) {
                if (t == null || t.content() == null || t.content().isBlank()) continue;
                if (summaryBuilder.length() > 0) summaryBuilder.append("\n\n");
                if (summaryBuilder.length() == 0 && t.content().startsWith("[")) {
                    summaryBuilder.append(t.content().trim());
                } else {
                    summaryBuilder.append(t.role()).append(": ").append(t.content().trim());
                }
            }
            String summaryText = summaryBuilder.toString().trim();
            if (summaryText.isBlank()) {
                summaryText = "Compacted " + activeTurns.size() + " prior messages into rolling context checkpoint.";
            }
            if (summaryText.length() > maxChars) {
                summaryText = summaryText.substring(0, maxChars) + "\n…[truncated]";
            }
            if (activeClient != null) {
                activeClient.replaceHistoryWithSummary(summaryText);
            }
            int tokensAfter = Math.max(1, summaryText.length() / 4);
            sessionLastUsedTokens.put(sessionId, (long) tokensAfter);
            history.logCompaction(
                    tokensBefore, tokensAfter, resolved.contextWindow(),
                    nullToEmpty(cfg.getModel()), false, "summary", summaryText);
            String msg = (isAuto ? "Auto-compacted" : "Compacted")
                    + " session context (~" + tokensBefore + " -> ~" + tokensAfter + " tokens).";
            return ok()
                    .put("sessionId", sessionId)
                    .put("compacted", true)
                    .put("auto", isAuto)
                    .put("strategy", "summary")
                    .put("tokensBefore", tokensBefore)
                    .put("tokensAfter", tokensAfter)
                    .put("contextWindow", resolved.contextWindow())
                    .put("summary", summaryText)
                    .put("message", msg);
        }

        handleSessionsClearContext(MAPPER.createObjectNode().put("sessionId", sessionId));
        return ok()
                .put("sessionId", sessionId)
                .put("compacted", true)
                .put("auto", isAuto)
                .put("strategy", "reset")
                .put("tokensBefore", 0)
                .put("tokensAfter", 0)
                .put("contextWindow", resolved.contextWindow())
                .put("summary", "")
                .put("message", "Reset in-memory session context window; transcript history preserved on disk.");
    }

    private ObjectNode handleBlobTest(JsonNode params) throws IOException {
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return errorNode("Blob store name is required.");
        }
        BlobStoreConfig cfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        BlobStoreConfig.StoreEntry entry = cfg.stores.get(name);
        if (entry == null) {
            return errorNode("Unknown blob store: " + name);
        }
        String provider = nullToEmpty(entry.provider).toLowerCase(Locale.ROOT);
        if ("local".equals(provider) || "filesystem".equals(provider)) {
            Path p = Path.of(nullToEmpty(entry.localPath));
            boolean exists = Files.exists(p);
            return ok()
                    .put("name", name)
                    .put("reachable", exists)
                    .put("message", exists ? "Local blob store directory exists." : "Local directory does not exist yet: " + p);
        }
        boolean configured = entry.bucket != null && !entry.bucket.isBlank();
        return ok()
                .put("name", name)
                .put("reachable", configured)
                .put("message", configured
                        ? "Blob store '" + name + "' (" + entry.provider + ") configuration validated for bucket '" + entry.bucket + "'."
                        : "Blob store '" + name + "' is missing bucket configuration.");
    }

    private ObjectNode handleSkillsExpand(JsonNode params) {
        String name = params.path("name").asText("").trim();
        String args = params.path("arguments").asText("").trim();
        SkillConfig skill = loadSkillRegistry().get(name);
        if (skill == null) {
            return errorNode("Unknown skill: " + name);
        }
        return ok()
                .put("name", name)
                .put("expanded", skill.expandTemplate(args));
    }

    private ObjectNode handleRolesSave(JsonNode params) throws IOException {
        String name = params.path("name").asText("").trim();
        String systemPrompt = params.path("systemPrompt").asText("").trim();
        if (name.isEmpty() || systemPrompt.isEmpty()) {
            return errorNode("Both role name and systemPrompt are required.");
        }
        if (!name.matches("[A-Za-z0-9._-]{1,64}")) {
            return errorNode("Invalid role name.");
        }
        String displayName = params.path("displayName").asText(name).trim();
        String description = params.path("description").asText("").trim();
        Path rolesDir = kompileHome.resolve("roles");
        Files.createDirectories(rolesDir);
        StringBuilder md = new StringBuilder();
        md.append("---\n")
                .append("name: ").append(name).append("\n")
                .append("displayName: ").append(displayName).append("\n")
                .append("description: ").append(description).append("\n")
                .append("---\n\n")
                .append(systemPrompt).append("\n");
        Files.writeString(rolesDir.resolve(name + ".md"), md.toString(), StandardCharsets.UTF_8);
        return ok().put("name", name).put("message", "Saved role '" + name + "'.");
    }

    private ObjectNode handleRolesDelete(JsonNode params) throws IOException {
        String name = params.path("name").asText("").trim();
        if (name.isEmpty() || !name.matches("[A-Za-z0-9._-]{1,64}")) {
            return errorNode("Invalid role name.");
        }
        boolean deleted = Files.deleteIfExists(kompileHome.resolve("roles").resolve(name + ".md"));
        return ok().put("name", name).put("deleted", deleted);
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
                userMessage = params.path("prompt").asText("").trim();
            }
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
            String thinkingOverride = blankToNull(params.path("thinking").asText(null));
            boolean planMode = params.has("planMode")
                    ? params.path("planMode").asBoolean(false)
                    : settingsBridge.sessionStateStore().loadPlanMode(sessionId, workDir);
            boolean enableTools = params.path("enableTools").asBoolean(true);
            boolean includeMemory = params.path("includeMemory").asBoolean(cfg.isDefaultMemory());

            if (providerOverride != null) {
                cfg.setProvider("local".equalsIgnoreCase(providerOverride) ? "kompile-local" : providerOverride);
            }
            if (modelOverride != null) cfg.setModel(modelOverride);
            if (baseUrlOverride != null) cfg.setBaseUrl(baseUrlOverride);
            if (credentialOverride != null) cfg.setCredentialName(credentialOverride);
            if (thinkingOverride != null) cfg.setThinking(thinkingOverride);

            if (cfg.getProvider() == null || cfg.getProvider().isBlank()) {
                return MAPPER.writeValueAsString(errorNode("No remote or peer provider selected."));
            }
            if (cfg.isKompilePeerServing()
                    && PeerModelClient.parseSpec(cfg.getBaseUrl(), cfg.getModel()) == null) {
                return MAPPER.writeValueAsString(errorNode(
                        "Kompile peer chat requires a peer model (<peer>/<model>). Open Peers -> Models or Providers -> Kompile Peer Models to pick one."));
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

            List<AttachmentInput> attachments = new ArrayList<>();
            JsonNode attachNode = params.path("attachments");
            if (attachNode.isArray()) {
                for (JsonNode n : attachNode) {
                    if (n.isObject()) {
                        String b64 = n.hasNonNull("base64Data")
                                ? n.get("base64Data").asText()
                                : (n.hasNonNull("base64Content") ? n.get("base64Content").asText() : null);
                        String mime = n.path("mimeType").asText("text/plain");
                        boolean isImg = n.has("isImage")
                                ? n.path("isImage").asBoolean(false)
                                : mime.toLowerCase(Locale.ROOT).startsWith("image/");
                        attachments.add(new AttachmentInput(
                                n.path("path").asText(n.path("name").asText("")),
                                mime,
                                isImg,
                                b64,
                                n.hasNonNull("textContent") ? n.get("textContent").asText() : null));
                    }
                }
            }

            ChatTurnSession turn = new ChatTurnSession(
                    turnId, sessionId, userMessage, cfg, roleOverride,
                    planMode, enableTools, includeMemory, hostToolDefs, attachments);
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
        private final boolean planMode;
        private final boolean enableTools;
        private final boolean includeMemory;
        private final List<ObjectNode> hostToolDefs;
        private final List<AttachmentInput> attachments;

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
                boolean planMode,
                boolean enableTools,
                boolean includeMemory,
                List<ObjectNode> hostToolDefs,
                List<AttachmentInput> attachments) {
            this.turnId = turnId;
            this.sessionId = sessionId;
            this.userMessage = userMessage;
            this.config = config;
            this.roleOverride = roleOverride;
            this.planMode = planMode;
            this.enableTools = enableTools;
            this.includeMemory = includeMemory;
            this.hostToolDefs = hostToolDefs;
            this.attachments = attachments == null ? List.of() : List.copyOf(attachments);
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

                // Expand /skill invocation if present and apply session/project reminders.
                String effectiveMessage = expandSkillInvocation(userMessage);
                effectiveMessage = new ReminderManager(MAPPER, sessionId, workDir).decorateUserTurn(effectiveMessage);
                String systemPrompt = buildMobileSystemPrompt(roleOverride, includeMemory, planMode);

                ChatHistory history = sessionHistories.computeIfAbsent(sessionId, id -> {
                    ChatHistory h = new ChatHistory(id, kompileHome);
                    try {
                        h.open(nullToEmpty(config.getBaseUrl()), nullToEmpty(config.getProvider()), false, workDir);
                    } catch (IOException ignored) {
                    }
                    return h;
                });
                List<ChatHistory.Turn> priorTurns = List.of();
                try {
                    priorTurns = history.readTurns();
                } catch (IOException ignored) {
                }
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
                if (client.getHistorySize() == 0 && !priorTurns.isEmpty()) {
                    int start = Math.max(0, priorTurns.size() - 200);
                    for (int i = start; i < priorTurns.size(); i++) {
                        ChatHistory.Turn t = priorTurns.get(i);
                        if (t == null || t.content() == null || t.content().isBlank()) continue;
                        String role = t.role() == null ? "" : t.role().trim().toLowerCase(Locale.ROOT);
                        if ("user".equals(role) || "assistant".equals(role)) {
                            client.addToHistory(role, t.content());
                        }
                    }
                }
                ResolvedContextBudget resolvedBudget = resolveContextBudget(config, client);
                client.setContextWindowTokens(resolvedBudget.contextWindow());
                client.setTranscriptSessionId(sessionId);
                client.setCancelSignal(cancelled);
                final long[] firstTokenAtMs = {0L};
                final long[] thinkingStartMs = {0L};
                final long[] thinkingEndMs = {0L};
                client.setOutputConsumer(chunk -> {
                    if (chunk != null && !chunk.isEmpty()) {
                        long now = System.currentTimeMillis();
                        if (firstTokenAtMs[0] == 0L) firstTokenAtMs[0] = now;
                        emit("text", n -> n.put("delta", chunk));
                    }
                });
                client.setThinkingConsumer(chunk -> {
                    if (chunk != null && !chunk.isEmpty()) {
                        long now = System.currentTimeMillis();
                        if (firstTokenAtMs[0] == 0L) firstTokenAtMs[0] = now;
                        if (thinkingStartMs[0] == 0L) thinkingStartMs[0] = now;
                        thinkingEndMs[0] = now;
                        emit("thinking", n -> n.put("delta", chunk));
                    }
                });

                StringBuilder fullAnswer = new StringBuilder();
                List<ToolCallResultInput> pendingResults = null;
                String currentUserInput = effectiveMessage;
                DirectLlmClient.StreamResult lastResult = null;
                MobileVisualStallTracker visualStall = new MobileVisualStallTracker();
                boolean overflowRetried = false;
                long totalToolMs = 0L;

                for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
                    if (cancelled.get()) {
                        emit("done", n -> n.put("cancelled", true).put("text", fullAnswer.toString()));
                        return;
                    }
                    final int roundIdx = round;
                    ResolvedContextBudget roundBudget = resolveContextBudget(config, client);
                    client.setContextWindowTokens(roundBudget.contextWindow());
                    if (config.isAutoCompactEnabled() && client.getHistorySize() > 2) {
                        long estInput = Math.max(
                                client.lastRequestEstimateTokens(),
                                sessionLastUsedTokens.getOrDefault(sessionId, 0L))
                                + (currentUserInput == null ? 0L : currentUserInput.length() / 4L);
                        if (estInput >= roundBudget.inputBudgetTokens()) {
                            emit("phase", n -> n.put("phase", "compacting"));
                            ObjectNode compRes = compactSessionInternal(sessionId, config, client, true);
                            if (compRes.path("compacted").asBoolean(false)) {
                                emit("compaction", n -> {
                                    n.put("auto", true);
                                    n.put("strategy", compRes.path("strategy").asText("summary"));
                                    n.put("tokensBefore", compRes.path("tokensBefore").asInt(0));
                                    n.put("tokensAfter", compRes.path("tokensAfter").asInt(0));
                                    n.put("contextWindow", compRes.path("contextWindow").asInt(roundBudget.contextWindow()));
                                    n.put("message", compRes.path("message").asText("Compacted session context."));
                                    n.put("summary", compRes.path("summary").asText(""));
                                });
                            }
                        }
                    }
                    emit("phase", n -> n.put("phase", roundIdx == 0 ? "generating" : "continuing"));

                    DirectLlmClient.StreamResult result = client.streamChat(
                            currentUserInput,
                            systemPrompt,
                            toolDefs.isEmpty() ? null : toolDefs,
                            pendingResults,
                            null,
                            round == 0 ? attachments : List.of());
                    if (result.failed && result.isContextOverflow() && !overflowRetried && !cancelled.get()) {
                        overflowRetried = true;
                        emit("phase", n -> n.put("phase", "compacting"));
                        ObjectNode compRes = compactSessionInternal(sessionId, config, client, true);
                        if (compRes.path("compacted").asBoolean(false)) {
                            emit("compaction", n -> {
                                n.put("auto", true);
                                n.put("strategy", compRes.path("strategy").asText("summary"));
                                n.put("tokensBefore", compRes.path("tokensBefore").asInt(0));
                                n.put("tokensAfter", compRes.path("tokensAfter").asInt(0));
                                n.put("contextWindow", compRes.path("contextWindow").asInt(roundBudget.contextWindow()));
                                n.put("message", compRes.path("message").asText("Recovered from context overflow by compacting."));
                                n.put("summary", compRes.path("summary").asText(""));
                            });
                            result = client.streamChat(
                                    currentUserInput,
                                    systemPrompt,
                                    toolDefs.isEmpty() ? null : toolDefs,
                                    pendingResults,
                                    null,
                                    round == 0 ? attachments : List.of());
                        }
                    }
                    if (result.failed && !result.cancelled && !cancelled.get()) {
                        SessionModelLadder ladder = SessionModelLadder.load(sessionId, workDir);
                        if (ladder.enabled() && !ladder.rungs().isEmpty()) {
                            for (SessionModelLadder.ModelRung rung : ladder.rungs()) {
                                if (cancelled.get()) break;
                                String rungModel = rung.model();
                                if (rungModel == null || rungModel.isBlank()) continue;
                                emit("phase", n -> n.put("phase", "failover:" + rungModel));
                                ChatConfig fallbackCfg = loadConfig();
                                if (rung.provider() != null && !rung.provider().isBlank()) {
                                    fallbackCfg.setProvider(rung.provider());
                                }
                                fallbackCfg.setModel(rungModel);
                                if (rung.credentialName() != null && !rung.credentialName().isBlank()) {
                                    fallbackCfg.setCredentialName(rung.credentialName());
                                }
                                try (DirectLlmClient fallbackClient = new DirectLlmClient(fallbackCfg, MAPPER, workDir)) {
                                    fallbackClient.setTranscriptSessionId(sessionId);
                                    fallbackClient.setCancelSignal(cancelled);
                                    fallbackClient.setOutputConsumer(chunk -> {
                                        if (chunk != null && !chunk.isEmpty()) emit("text", n -> n.put("delta", chunk));
                                    });
                                    fallbackClient.setThinkingConsumer(chunk -> {
                                        if (chunk != null && !chunk.isEmpty()) emit("thinking", n -> n.put("delta", chunk));
                                    });
                                    DirectLlmClient.StreamResult retryRes = fallbackClient.streamChat(
                                            currentUserInput, systemPrompt, toolDefs.isEmpty() ? null : toolDefs,
                                            pendingResults, rungModel, round == 0 ? attachments : List.of());
                                    if (!retryRes.failed) {
                                        result = retryRes;
                                        break;
                                    }
                                } catch (Exception ignored) {
                                }
                            }
                        }
                    }
                    lastResult = result;
                    if (result.inputTokens > 0 || result.outputTokens > 0) {
                        final long pTok = result.inputTokens;
                        final long cTok = result.outputTokens;
                        if (pTok > 0) {
                            sessionLastUsedTokens.put(sessionId, pTok + Math.max(0L, cTok));
                        }
                        emit("usage", n -> n
                                .put("promptTokens", pTok)
                                .put("completionTokens", cTok)
                                .put("inputTokens", pTok)
                                .put("outputTokens", cTok)
                                .put("totalTokens", pTok + cTok));
                    }

                    if (result.text != null && !result.text.isEmpty()) {
                        if (fullAnswer.length() > 0) fullAnswer.append("\n");
                        fullAnswer.append(result.text);
                    }
                    if (result.cancelled || cancelled.get()) {
                        emit("done", n -> n.put("cancelled", true).put("text", fullAnswer.toString()));
                        return;
                    }
                    if (result.failed) {
                        final String err = (result.failureMessage != null && !result.failureMessage.isBlank())
                                ? result.failureMessage
                                : "Provider request failed (" + result.failureKind + ")";
                        final int statusCode = result.failureStatusCode;
                        emit("error", n -> n.put("error", err).put("statusCode", statusCode));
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

                        long toolStartMs = System.currentTimeMillis();
                        ToolCallResultInput toolOut;
                        if (localTools.containsKey(toolName)) {
                            toolOut = executeLocalTool(localTools.get(toolName), callId, call.arguments, ctx);
                        } else if (hostToolsByName.containsKey(toolName)) {
                            toolOut = executeHostTool(callId, toolName, argsJson);
                            recordMobileHostComputerUse(
                                    sessionId, turnId, callId, config, toolName, call.arguments,
                                    toolOut, System.currentTimeMillis() - toolStartMs);
                        } else {
                            toolOut = new ToolCallResultInput(callId, toolName,
                                    "Unknown tool: " + toolName, true);
                        }
                        totalToolMs += Math.max(0L, System.currentTimeMillis() - toolStartMs);

                        // Device-Peer Hybrid Escalation: track visual stalls across tool screenshots.
                        if (toolOut.hasImageAttachments()) {
                            int identicalFrames = visualStall.observe(toolOut.attachments);
                            if (identicalFrames >= MobileVisualStallTracker.ESCALATION_THRESHOLD) {
                                final int stallCount = identicalFrames;
                                final String escalationMsg = "Screen stayed visually unchanged across "
                                        + stallCount + " consecutive frames. Consider escalating to a paired "
                                        + "peer VLM or requesting user takeover.";
                                emit("escalation_recommended", n -> n
                                        .put("reason", "visual_stall")
                                        .put("unchangedCount", stallCount)
                                        .put("suggestedTarget", "peer")
                                        .put("tool", toolName)
                                        .put("message", escalationMsg));
                                String baseOutput = nullToEmpty(toolOut.output);
                                String hinted = baseOutput + (baseOutput.isEmpty() ? "" : "\n")
                                        + "[Device-Peer Escalation Hint] " + escalationMsg;
                                toolOut = new ToolCallResultInput(
                                        toolOut.callId, toolOut.name, hinted, toolOut.isError, toolOut.attachments);
                            }
                        }

                        nextResults.add(toolOut);
                        final ToolCallResultInput emittedOut = toolOut;
                        emit("tool_result", n -> {
                            n.put("callId", callId);
                            n.put("tool", toolName);
                            n.put("output", nullToEmpty(emittedOut.output));
                            n.put("isError", emittedOut.isError);
                            List<AttachmentInput> atts = emittedOut.attachments;
                            if (atts != null && !atts.isEmpty()) {
                                int imageCount = 0;
                                long totalB64 = 0L;
                                ArrayNode imgsArr = MAPPER.createArrayNode();
                                for (AttachmentInput att : atts) {
                                    if (att != null && att.isImage()
                                            && att.base64Data() != null && !att.base64Data().isBlank()) {
                                        imageCount++;
                                        if (totalB64 + att.base64Data().length() <= MAX_EVENT_IMAGE_B64_CHARS) {
                                            totalB64 += att.base64Data().length();
                                            ObjectNode imgNode = MAPPER.createObjectNode();
                                            imgNode.put("mimeType", nullToEmpty(att.mimeType()));
                                            imgNode.put("base64Data", att.base64Data());
                                            if (att.path() != null && !att.path().isBlank()) {
                                                imgNode.put("path", att.path());
                                            }
                                            imgsArr.add(imgNode);
                                        }
                                    }
                                }
                                if (imageCount > 0) {
                                    n.put("imageCount", imageCount);
                                    if (!imgsArr.isEmpty()) {
                                        n.set("images", imgsArr);
                                    }
                                }
                            }
                        });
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
                final long prefillMs = firstTokenAtMs[0] > startMs ? (firstTokenAtMs[0] - startMs) : 0L;
                final long thinkingMs = (thinkingStartMs[0] > 0L && thinkingEndMs[0] >= thinkingStartMs[0])
                        ? (thinkingEndMs[0] - thinkingStartMs[0]) : 0L;
                final long toolMsFinal = totalToolMs;
                final long decodeMs = Math.max(0L, elapsed - prefillMs - thinkingMs - toolMsFinal);
                emit("done", n -> {
                    n.put("cancelled", false);
                    n.put("text", finalText);
                    n.put("elapsedMs", elapsed);
                    if (prefillMs > 0L) n.put("prefillMs", prefillMs);
                    if (thinkingMs > 0L) n.put("thinkingMs", thinkingMs);
                    if (decodeMs > 0L) n.put("decodeMs", decodeMs);
                    if (toolMsFinal > 0L) n.put("toolMs", toolMsFinal);
                    if (summary != null) {
                        n.put("inputTokens", summary.inputTokens);
                        n.put("outputTokens", summary.outputTokens);
                    }
                });
            } catch (Exception e) {
                String msg = formatError(e);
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
                return fromLocalToolResult(callId, tool.id(), res);
            } catch (Exception e) {
                String msg = formatError(e);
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
                ToolCallResultInput res = future.get(60, TimeUnit.SECONDS);
                if (res != null && (res.name == null || res.name.isBlank())) {
                    return new ToolCallResultInput(
                            callId, toolName, nullToEmpty(res.output), res.isError, res.attachments);
                }
                return res != null
                        ? res
                        : new ToolCallResultInput(callId, toolName, "", false);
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
                future.complete(parseHostToolResult(callId, "", resultJson, isError));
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

    static ToolCallResultInput fromLocalToolResult(String callId, String toolId, ToolResult res) {
        if (res == null) {
            return new ToolCallResultInput(callId, toolId, "", false);
        }
        List<AttachmentInput> images = List.of();
        if (res.hasImages()) {
            List<AttachmentInput> list = new ArrayList<>();
            for (ToolResult.ImageContent img : res.getImages()) {
                if (img == null || img.base64Data() == null || img.base64Data().isBlank()) continue;
                String mime = (img.mimeType() == null || img.mimeType().isBlank()) ? "image/png" : img.mimeType();
                list.add(new AttachmentInput(nullToEmpty(img.path()), mime, true, img.base64Data(), null));
            }
            images = list;
        }
        return new ToolCallResultInput(callId, toolId, nullToEmpty(res.getOutput()), res.isError(), images);
    }

    /**
     * Parse a host tool result JSON payload, extracting any inline {@code _kompileImages}
     * array into multimodal {@link AttachmentInput} entries so the model receives screenshots
     * returned by mobile host tools (e.g. Android Accessibility {@code phone} tool).
     */
    static ToolCallResultInput parseHostToolResult(
            String callId, String toolName, String resultJson, boolean isError) {
        String raw = resultJson == null ? "" : resultJson;
        String trimmed = raw.trim();
        if (!trimmed.startsWith("{")) {
            return new ToolCallResultInput(callId, toolName, raw, isError);
        }
        try {
            JsonNode root = MAPPER.readTree(trimmed);
            if (!root.isObject()) {
                return new ToolCallResultInput(callId, toolName, raw, isError);
            }
            JsonNode imagesNode = root.path("_kompileImages");
            if (!imagesNode.isArray() || imagesNode.isEmpty()) {
                return new ToolCallResultInput(callId, toolName, raw, isError);
            }
            List<AttachmentInput> images = new ArrayList<>();
            for (JsonNode n : imagesNode) {
                if (!n.isObject()) continue;
                String b64 = n.path("base64Data").asText("").trim();
                if (b64.isEmpty()) continue;
                String mime = n.path("mimeType").asText("image/jpeg").trim();
                if (mime.isEmpty()) mime = "image/jpeg";
                String path = n.hasNonNull("path")
                        ? n.path("path").asText("")
                        : n.path("filename").asText("");
                images.add(new AttachmentInput(path, mime, true, b64, null));
            }
            if (images.isEmpty()) {
                return new ToolCallResultInput(callId, toolName, raw, isError);
            }
            String textOut;
            if (root.has("output") && root.get("output").isTextual()) {
                textOut = root.get("output").asText();
            } else {
                ObjectNode copy = ((ObjectNode) root).deepCopy();
                copy.remove("_kompileImages");
                textOut = MAPPER.writeValueAsString(copy);
            }
            return new ToolCallResultInput(callId, toolName, textOut, isError, images);
        } catch (Exception ignored) {
            return new ToolCallResultInput(callId, toolName, raw, isError);
        }
    }

    /**
     * Tracks consecutive visually unchanged screenshots within a mobile chat turn.
     * Uses {@link LoopDetector#computeDHash(byte[])} when AWT/ImageIO is available and falls
     * back to SHA-256 byte identity inside AOT mobile isolates where AWT is absent.
     */
    static final class MobileVisualStallTracker {
        static final int ESCALATION_THRESHOLD = 3;
        static final int VISUAL_DHASH_TOLERANCE_BITS = 4;

        private Long lastDHash;
        private String lastSha256;
        private int identicalFrameCount;

        int observe(List<AttachmentInput> attachments) {
            if (attachments == null || attachments.isEmpty()) {
                return 0;
            }
            AttachmentInput lastImage = null;
            for (int i = attachments.size() - 1; i >= 0; i--) {
                AttachmentInput att = attachments.get(i);
                if (att != null && att.isImage()
                        && att.base64Data() != null && !att.base64Data().isBlank()) {
                    lastImage = att;
                    break;
                }
            }
            if (lastImage == null) {
                return 0;
            }
            byte[] decoded;
            try {
                decoded = Base64.getDecoder().decode(lastImage.base64Data().strip());
            } catch (IllegalArgumentException ignored) {
                return 0;
            }
            if (decoded.length == 0) {
                return 0;
            }
            OptionalLong dHash = OptionalLong.empty();
            try {
                dHash = LoopDetector.computeDHash(decoded);
            } catch (Throwable ignored) {
                // GraalVM mobile AOT isolates may omit AWT/ImageIO; fall back to SHA-256 below.
            }
            String sha = sha256Hex(decoded);
            boolean same;
            if (dHash.isPresent() && lastDHash != null) {
                same = LoopDetector.hammingDistance(lastDHash, dHash.getAsLong())
                        <= VISUAL_DHASH_TOLERANCE_BITS;
            } else if (lastSha256 != null) {
                same = lastSha256.equals(sha);
            } else {
                same = false;
            }
            identicalFrameCount = same ? identicalFrameCount + 1 : 1;
            lastDHash = dHash.isPresent() ? dHash.getAsLong() : null;
            lastSha256 = sha;
            return identicalFrameCount;
        }

        private static String sha256Hex(byte[] bytes) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
                StringBuilder sb = new StringBuilder(digest.length * 2);
                for (byte b : digest) {
                    sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                    sb.append(Character.forDigit(b & 0xF, 16));
                }
                return sb.toString();
            } catch (Exception e) {
                return Integer.toHexString(java.util.Arrays.hashCode(bytes));
            }
        }
    }

    private static void recordMobileHostComputerUse(
            String sessionId,
            String turnId,
            String callId,
            ChatConfig cfg,
            String toolName,
            JsonNode args,
            ToolCallResultInput result,
            long latencyMs) {
        if (!"phone".equalsIgnoreCase(toolName) && !"computer".equalsIgnoreCase(toolName)
                && !"browser".equalsIgnoreCase(toolName)) {
            return;
        }
        ComputerUseRecorder recorder = ComputerReplayStore.sharedRecorder();
        if (recorder.mode() == ComputerUseRecorder.RecordingMode.OFF) return;
        ComputerUseEvent.Surface surface = ComputerUseEvent.Surface.parse(toolName);
        String action = args != null ? args.path("action").asText("action") : "action";
        if ("status".equalsIgnoreCase(action)) return;

        byte[] imgBytes = null;
        String mime = null;
        if (result != null && result.attachments != null) {
            for (AttachmentInput att : result.attachments) {
                if (att != null && att.isImage() && att.base64Data() != null && !att.base64Data().isBlank()) {
                    try {
                        imgBytes = Base64.getDecoder().decode(att.base64Data().strip());
                        mime = att.mimeType();
                        break;
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        }
        String output = result == null ? "" : nullToEmpty(result.output);
        boolean flagSecure = output.contains("FLAG_SECURE");
        ComputerUseEvent.Builder b = ComputerUseEvent.builder(surface, action)
                .sessionId(sessionId)
                .turnId(turnId)
                .callId(callId)
                .provider(cfg != null ? cfg.getProvider() : null)
                .model(cfg != null ? cfg.getModel() : null)
                .target("mobile-host")
                .backend("mobile-host-" + toolName)
                .source("mobile-agent")
                .x(args != null && args.has("x") && args.get("x").isNumber() ? args.get("x").asDouble() : null)
                .y(args != null && args.has("y") && args.get("y").isNumber() ? args.get("y").asDouble() : null)
                .endX(args != null && args.has("end_x") && args.get("end_x").isNumber() ? args.get("end_x").asDouble() : null)
                .endY(args != null && args.has("end_y") && args.get("end_y").isNumber() ? args.get("end_y").asDouble() : null)
                .coordMode(args != null ? args.path("coord_mode").asText(null) : null)
                .ref(args != null ? args.path("ref").asText(null) : null)
                .text(args != null && args.has("text") ? args.path("text").asText(null) : null)
                .key(args != null && args.has("key") ? args.path("key").asText(null) : null)
                .urlOrApp(args != null ? args.path("package").asText(args.path("url").asText(null)) : null)
                .latencyMs(latencyMs)
                .isError(result != null && result.isError)
                .output(output)
                .flagSecure(flagSecure);
        if (imgBytes != null && imgBytes.length > 0) {
            b.image(mime, imgBytes, 0, 0);
        }
        recorder.record(b.build());
    }

    private List<CliTool> mobileChatTools() {
        List<CliTool> list = new ArrayList<>();
        list.add(new MemoryTool());
        list.add(PeerTool.clientOnly(coordination));
        list.add(new SourcesTool());
        list.add(new WebFetchTool());
        list.add(new WebSearchTool());
        list.add(new TodoWriteTool());
        list.add(new TodoReadTool());
        list.add(new ProgressTool());
        list.add(new CostTool(MAPPER));
        list.add(new HooksTool());
        list.add(new EnforcerConfigTool());
        list.add(new IntegrationsTool());
        list.add(new GcTool(MAPPER));
        list.add(new ProviderAccountsTool(MAPPER));
        list.add(new TranscriptSearchTool());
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

    private String buildMobileSystemPrompt(String roleOverride, boolean includeMemory, boolean planMode) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are Kompile Mobile, a local-first AI assistant with access to persistent memory, ")
                .append("paired Kompile peers, unified harness sources, tasks/todos, progress reports, ")
                .append("integrations, skills, roles, and local knowledge graphs.\n")
                .append("To view or control a paired desktop computer (move mouse, click, type, screenshot), ")
                .append("list paired peers via peer(action=\"list\") and use peer(action=\"host_computer\", ...).\n");
        if (planMode) {
            sb.append("\n## Plan Mode Active\n")
                    .append("Do not execute mutating operations before presenting a clear step-by-step plan ")
                    .append("and obtaining user confirmation.\n");
        }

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
        AgentConfig principal = AgentConfig.builder("mobile-harness")
                .description("Kompile Mobile Harness Principal")
                .enabledTools(Set.of("*"))
                .build();
        ToolContext ctx = new ToolContext(sessionId, principal, perms, workDir, null);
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
        audioBridge.close();
        webModelRunnerBridge.close();
        settingsBridge.close();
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

    private static String formatError(Throwable t) {
        if (t == null) return "Unknown error";
        String msg = t.getMessage();
        if (msg == null || msg.isBlank()) return t.getClass().getSimpleName();
        if (t instanceof java.nio.file.FileSystemException) {
            return t.getClass().getSimpleName() + ": " + msg;
        }
        return msg;
    }

    private static String errorJson(Throwable t) {
        String msg = formatError(t);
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
