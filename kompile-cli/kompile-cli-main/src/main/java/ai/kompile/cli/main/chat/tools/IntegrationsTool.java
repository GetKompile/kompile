/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.http.KompileHttpClient;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.AuthCommand;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.GitHubCredentials;
import ai.kompile.cli.main.auth.oauth.OAuthClientSettings;
import ai.kompile.cli.main.auth.source.ErpConnectionCredentials;
import ai.kompile.cli.main.auth.source.LocalChannelCredentialBridge;
import ai.kompile.cli.main.auth.source.ObsidianVaultRegistry;
import ai.kompile.cli.main.auth.source.SourceControlPlaneClient;
import ai.kompile.source.erp.ErpSourceConfiguration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Non-secret harness MCP tool ({@code integrations}) and shared {@code /integrations} command
 * parser for inspecting external integration readiness (Google, Microsoft, Notion, Reddit,
 * Atlassian, Slack, Discord, Email, Obsidian, ERP), configuring non-secret Obsidian vault
 * profiles, querying/updating Crawl Manager NoteSync settings & connections, and guiding
 * interactive authentication without ever passing secrets through model tool calls.
 */
public final class IntegrationsTool implements CliTool {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private static final List<String> OAUTH_PROVIDERS = List.of(
            "google", "microsoft", "notion", "reddit", "atlassian", "slack");
    private static final Set<String> STATIC_TOKEN_OAUTH_PROVIDERS = Set.of(
            "notion", "atlassian", "slack");
    private static final List<String> TOKEN_PROVIDERS = List.of(
            "discord", "email", GitHubCredentials.PROVIDER_ID);
    private static final Set<String> READ_ONLY_ACTIONS = Set.of(
            "status", "oauth_guide", "obsidian_list", "erp_list", "sync_connections", "sync_test");

    public static final String COMMAND_HELP = """
            /integrations                                                     show readiness of all external integrations
            /integrations status                                              show OAuth, token, Obsidian, ERP & NoteSync status
            /integrations guide <provider>                                    show OAuth/token setup instructions & redirect URI
            /integrations client <provider>                                   [terminal/web UI] register OAuth app client id & secret
            /integrations login <provider>                                    [terminal/web UI] run OAuth sign-in for an integration
            /integrations token <provider>                                    [terminal/web UI] store static bot/API/app-password token
            /integrations erp [list]                                          list configured ERP connections (or open terminal/web wizard)
            /integrations obsidian                                            list configured local Obsidian vault profiles
            /integrations obsidian set <name> path=<dir> [rest=<url>] [enabled=true|false] [watch=true|false] [interval=<min>]
                                                                              configure a local Obsidian vault profile
            /integrations obsidian remove <name> --yes                        remove a local Obsidian vault profile
            /integrations obsidian-token <name>                               [terminal/web UI] store Obsidian Local REST API token
            /integrations sync-config [obsidian=true|false] [watch=true|false] [notion=true|false] [scheduler=true|false] [interval-ms=<ms>]
                                                                              read or update Crawl Manager NoteSync configuration
            /integrations sync-connections <factSheetId>                      list Crawl Manager NoteSync connections
            /integrations sync-test <connectionId>                            test a Crawl Manager NoteSync connection
            /integrations sync-trigger <connectionId> [--pull-only] --yes     trigger NoteSync pull or bidirectional sync""";

    @FunctionalInterface
    public interface SyncClientFactory {
        SourceControlPlaneClient open() throws IOException;
    }

    public record Command(
            ObjectNode params,
            String message,
            boolean interactiveAuth,
            String interactiveAction,
            String interactiveTarget) {
        public boolean runs() {
            return params != null;
        }

        public boolean changes() {
            if (params == null) {
                return false;
            }
            String action = params.path("action").asText("");
            if (READ_ONLY_ACTIONS.contains(action)) {
                return false;
            }
            if ("sync_config".equals(action)) {
                return params.has("obsidianEnabled") || params.has("obsidianFileWatchEnabled")
                        || params.has("notionEnabled") || params.has("schedulerEnabled")
                        || params.has("schedulerCheckIntervalMs");
            }
            return true;
        }
    }

    private final CredentialStore store;
    private final OAuthClientSettings clientSettings;
    private final ObsidianVaultRegistry obsidianVaults;
    private final SyncClientFactory syncClientFactory;

    public IntegrationsTool() {
        this(null, null, null, null);
    }

    public IntegrationsTool(String baseUrl) {
        this(null, null, null, () -> new SourceControlPlaneClient(
                baseUrl != null && !baseUrl.isBlank()
                        ? new KompileHttpClient(baseUrl)
                        : KompileHttpClient.routed()));
    }

    public IntegrationsTool(
            CredentialStore store,
            OAuthClientSettings clientSettings,
            ObsidianVaultRegistry obsidianVaults,
            SyncClientFactory syncClientFactory) {
        this.store = store;
        this.clientSettings = clientSettings;
        this.obsidianVaults = obsidianVaults;
        this.syncClientFactory = syncClientFactory != null
                ? syncClientFactory
                : () -> new SourceControlPlaneClient(KompileHttpClient.routed());
    }

    @Override
    public String id() {
        return "integrations";
    }

    @Override
    public String description() {
        return "Inspect external integration readiness (Google, Microsoft, Notion, Reddit, Atlassian, "
                + "Slack, Discord, Email, Obsidian, ERP), manage non-secret local Obsidian vault profiles, "
                + "query/update Crawl Manager NoteSync configuration and connections, and obtain guided "
                + "interactive auth setup steps. Never accepts or returns secrets, passwords, or tokens.";
    }

    @Override
    public String compactHint() {
        return "Check integration readiness, configure Obsidian vaults, manage NoteSync, or get OAuth setup steps (non-secret).";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ArrayNode actions = props.putObject("action").put("type", "string").putArray("enum");
        for (String a : new String[]{
                "status", "oauth_guide", "obsidian_list", "obsidian_configure", "obsidian_remove",
                "erp_list", "sync_config", "sync_connections", "sync_test", "sync_trigger"
        }) {
            actions.add(a);
        }
        props.putObject("provider").put("type", "string")
                .put("description", "Integration provider id for oauth_guide (google, microsoft, notion, reddit, atlassian, slack, discord, email, obsidian, erp).");
        props.putObject("name").put("type", "string")
                .put("description", "Obsidian vault profile name for obsidian_configure/obsidian_remove.");
        props.putObject("vaultPath").put("type", "string")
                .put("description", "Local Obsidian vault directory path.");
        props.putObject("restApiUrl").put("type", "string")
                .put("description", "Optional Obsidian Local REST API URL (http/https). Token must be stored via Web Auth UI or /integrations obsidian-token.");
        props.putObject("enabled").put("type", "boolean");
        props.putObject("autoWatch").put("type", "boolean");
        props.putObject("syncIntervalMinutes").put("type", "integer");
        props.putObject("obsidianEnabled").put("type", "boolean")
                .put("description", "Crawl Manager NoteSync obsidianEnabled flag for sync_config.");
        props.putObject("obsidianFileWatchEnabled").put("type", "boolean")
                .put("description", "Crawl Manager NoteSync obsidianFileWatchEnabled flag for sync_config.");
        props.putObject("notionEnabled").put("type", "boolean")
                .put("description", "Crawl Manager NoteSync notionEnabled flag for sync_config.");
        props.putObject("schedulerEnabled").put("type", "boolean")
                .put("description", "Crawl Manager NoteSync schedulerEnabled flag for sync_config.");
        props.putObject("schedulerCheckIntervalMs").put("type", "integer")
                .put("description", "Crawl Manager NoteSync schedulerCheckIntervalMs for sync_config.");
        props.putObject("factSheetId").put("type", "integer")
                .put("description", "Fact sheet ID for sync_connections.");
        props.putObject("connectionId").put("type", "integer")
                .put("description", "NoteSync connection ID for sync_test or sync_trigger.");
        props.putObject("pullOnly").put("type", "boolean")
                .put("description", "When true, sync_trigger pulls remote changes without pushing.");
        props.putObject("confirmed").put("type", "boolean")
                .put("description", "Required true for obsidian_remove and sync_trigger.");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "integrations";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.WRITE;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("status").trim().toLowerCase(Locale.ROOT);
        try {
            return switch (action) {
                case "status" -> status();
                case "oauth_guide" -> oauthGuide(params.path("provider").asText(""));
                case "obsidian_list" -> obsidianList();
                case "obsidian_configure" -> obsidianConfigure(params, context);
                case "obsidian_remove" -> obsidianRemove(params, context);
                case "erp_list" -> erpList();
                case "sync_config" -> syncConfig(params, context);
                case "sync_connections" -> syncConnections(params);
                case "sync_test" -> syncTest(params);
                case "sync_trigger" -> syncTrigger(params, context);
                default -> throw new ToolExecutionException(
                        "Unknown integrations action: " + action);
            };
        } catch (ToolExecutionException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolExecutionException("Integrations " + action + " failed: " + e.getMessage(), e);
        }
    }

    private CredentialStore effectiveStore() {
        return store != null ? store : CredentialStore.create();
    }

    private OAuthClientSettings effectiveClientSettings() {
        return clientSettings != null ? clientSettings : OAuthClientSettings.create();
    }

    private ObsidianVaultRegistry effectiveObsidianVaults() {
        return obsidianVaults != null ? obsidianVaults : ObsidianVaultRegistry.create(effectiveStore());
    }

    private ToolResult status() throws IOException {
        CredentialStore credStore = effectiveStore();
        LocalChannelCredentialBridge localChannelBridge =
                LocalChannelCredentialBridge.forDataDir(credStore.getAuthPath().getParent());
        OAuthClientSettings clients = effectiveClientSettings();
        ObsidianVaultRegistry vaults = effectiveObsidianVaults();

        ObjectNode out = MAPPER.createObjectNode();
        ArrayNode oauthArr = out.putArray("oauthIntegrations");
        for (String provider : OAUTH_PROVIDERS) {
            ObjectNode node = oauthArr.addObject();
            node.put("provider", provider);
            AuthCommand.LoginCommand.ClientRequirement req =
                    AuthCommand.LoginCommand.ClientRequirement.forProvider(provider);
            String clientSource = req.source(provider, clients);
            node.put("clientConfigured", !"none".equals(clientSource));
            node.put("clientSource", clientSource);
            node.put("supportsStaticToken", STATIC_TOKEN_OAUTH_PROVIDERS.contains(provider));
            String redirectUri = AuthCommand.LoginCommand.ClientRequirement.redirectUriFor(provider);
            if (redirectUri != null) {
                node.put("redirectUri", redirectUri);
            }
            List<CredentialStore.CredentialInfo> creds = credStore.list(provider);
            List<LocalChannelCredentialBridge.SharedChannelSummary> sharedChannels =
                    localChannelBridge.listMetadataForProvider(provider);
            node.put("connected", !creds.isEmpty() || !sharedChannels.isEmpty());
            String active = credStore.activeCredentialName(provider);
            if (active != null && !active.isBlank()) {
                node.put("activeCredential", active);
            } else if (!sharedChannels.isEmpty()) {
                node.put("activeCredential", sharedChannels.get(0).credentialName());
            }
            ArrayNode names = node.putArray("credentials");
            for (CredentialStore.CredentialInfo info : creds) {
                names.add(info.credentialName() + " (" + info.type() + ")");
            }
            for (LocalChannelCredentialBridge.SharedChannelSummary ch : sharedChannels) {
                names.add(ch.credentialName() + " (shared channel)");
            }
        }

        ArrayNode tokenArr = out.putArray("tokenIntegrations");
        for (String provider : TOKEN_PROVIDERS) {
            ObjectNode node = tokenArr.addObject();
            node.put("provider", provider);
            List<CredentialStore.CredentialInfo> creds = credStore.list(provider);
            List<LocalChannelCredentialBridge.SharedChannelSummary> sharedChannels =
                    localChannelBridge.listMetadataForProvider(provider);
            node.put("connected", !creds.isEmpty() || !sharedChannels.isEmpty());
            String active = credStore.activeCredentialName(provider);
            if (active != null && !active.isBlank()) {
                node.put("activeCredential", active);
            } else if (!sharedChannels.isEmpty()) {
                node.put("activeCredential", sharedChannels.get(0).credentialName());
            }
            if (!sharedChannels.isEmpty()) {
                ArrayNode shared = node.putArray("sharedChannels");
                for (LocalChannelCredentialBridge.SharedChannelSummary ch : sharedChannels) {
                    shared.add(ch.connectionName());
                }
            }
        }

        out.set("obsidianVaults", vaults.toJsonArray());
        out.set("erpConnections", buildErpList(credStore));

        ObjectNode syncNode = out.putObject("noteSyncServer");
        try {
            JsonNode cfg = syncClientFactory.open().syncConfig();
            syncNode.put("reachable", true);
            syncNode.set("config", cfg);
        } catch (Exception unreachable) {
            syncNode.put("reachable", false);
            syncNode.put("note", "Crawl Manager NoteSync API not reachable (optional for local vault crawls).");
        }

        return ToolResult.success("Integrations status", MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(out));
    }

    private ToolResult oauthGuide(String rawProvider) throws IOException {
        String provider = rawProvider == null ? "" : rawProvider.trim().toLowerCase(Locale.ROOT);
        if (provider.isEmpty()) {
            throw new IllegalArgumentException(
                    "provider is required (google, microsoft, notion, reddit, atlassian, slack, discord, email, github, obsidian, erp).");
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("provider", provider);
        if ("obsidian".equals(provider)) {
            out.put("webUi", "Open Connections -> Provider Accounts & Sign-In -> Obsidian tab.");
            out.put("replCommand", "/integrations obsidian set default path=/path/to/vault");
            out.put("cliCommand", "kompile auth source sync-config --obsidian-enabled=true --obsidian-vault /path/to/vault");
            out.put("note", "Local REST API tokens must be saved via the Obsidian tab or `/integrations obsidian-token <name>`, never in chat messages.");
        } else if ("erp".equals(provider)) {
            out.put("webUi", "Open Connections -> Provider Accounts & Sign-In -> ERP tab.");
            out.put("replCommand", "/integrations erp");
            out.put("cliCommand", "kompile auth source erp");
            ArrayNode types = out.putArray("supportedTypes");
            ErpSourceConfiguration.TYPES.stream().sorted().forEach(types::add);
        } else if (TOKEN_PROVIDERS.contains(provider)) {
            out.put("webUi", "Open Connections -> Provider Accounts & Sign-In -> Integrations -> " + provider);
            out.put("replCommand", "/integrations token " + provider);
            out.put("cliCommand", "kompile auth login " + provider + " --stdin");
            out.put("note", "Static tokens/passwords are stored locally in CredentialStore and resolved automatically by crawl_documents.");
        } else {
            AuthCommand.LoginCommand.ClientRequirement req =
                    AuthCommand.LoginCommand.ClientRequirement.forProvider(provider);
            if (req == AuthCommand.LoginCommand.ClientRequirement.NONE) {
                throw new IllegalArgumentException("Unknown integration provider: " + provider);
            }
            OAuthClientSettings clients = effectiveClientSettings();
            String source = req.source(provider, clients);
            out.put("clientConfigured", !"none".equals(source));
            out.put("clientSource", source);
            out.put("requiresClientId", req.clientId());
            out.put("requiresClientSecret", req.clientSecret());
            out.put("requiresTenantId", req.tenantId());
            out.put("setupHint", req.setupHint());
            if (STATIC_TOKEN_OAUTH_PROVIDERS.contains(provider)) {
                out.put("supportsStaticToken", true);
                out.put("staticTokenCommand", "/integrations token " + provider + "  (or: kompile auth login " + provider + " --stdin)");
            }
            String redirectUri = AuthCommand.LoginCommand.ClientRequirement.redirectUriFor(provider);
            if (redirectUri != null) {
                out.put("redirectUri", redirectUri);
            }
            String envVar = AuthCommand.LoginCommand.ClientRequirement.envVarForClientId(provider);
            if (envVar != null) {
                out.put("envVar", envVar);
            }
            out.put("webUi", "Open Connections -> Provider Accounts & Sign-In -> Integrations -> " + provider);
            out.put("replCommands", "/integrations client " + provider + "  then  /integrations login " + provider);
            out.put("cliCommands", "kompile auth client set " + provider + "  then  kompile auth login " + provider);
        }
        return ToolResult.success("Integration setup guide: " + provider,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(out));
    }

    private ToolResult obsidianList() throws IOException {
        ObjectNode out = MAPPER.createObjectNode();
        out.set("obsidianVaults", effectiveObsidianVaults().toJsonArray());
        return ToolResult.success("Obsidian vaults", MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(out));
    }

    private ToolResult obsidianConfigure(JsonNode params, ToolContext context) throws Exception {
        if (params.has("restApiToken") && !params.path("restApiToken").asText("").isBlank()) {
            throw new ToolExecutionException(
                    "Obsidian Local REST API tokens cannot be passed through MCP tool arguments. "
                            + "Use the Web Auth dialog (Obsidian tab) or `/integrations obsidian-token <name>`.");
        }
        if (context != null) {
            context.checkPermission("integrations.obsidian", "Configure local Obsidian vault profile");
        }
        String name = params.path("name").asText("default").trim();
        String vaultPath = params.path("vaultPath").asText(null);
        String restApiUrl = params.path("restApiUrl").asText(null);
        Boolean enabled = params.has("enabled") && !params.get("enabled").isNull()
                ? params.get("enabled").asBoolean() : null;
        Boolean autoWatch = params.has("autoWatch") && !params.get("autoWatch").isNull()
                ? params.get("autoWatch").asBoolean() : null;
        Integer interval = params.has("syncIntervalMinutes") && !params.get("syncIntervalMinutes").isNull()
                ? params.get("syncIntervalMinutes").asInt() : null;
        ObsidianVaultRegistry.VaultProfile saved = effectiveObsidianVaults().save(
                name, vaultPath, restApiUrl, null, enabled, autoWatch, interval);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.set("vault", ObsidianVaultRegistry.toJson(saved));
        return ToolResult.success("Saved Obsidian vault: " + saved.name(),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(out));
    }

    private ToolResult obsidianRemove(JsonNode params, ToolContext context) throws Exception {
        if (!params.path("confirmed").asBoolean(false)) {
            throw new ToolExecutionException("Confirm obsidian_remove by passing confirmed=true.");
        }
        if (context != null) {
            context.checkPermission("integrations.obsidian", "Remove local Obsidian vault profile");
        }
        String name = params.path("name").asText("").trim();
        boolean removed = effectiveObsidianVaults().remove(name);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("name", name);
        out.put("removed", removed);
        return ToolResult.success("Removed Obsidian vault: " + name,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(out));
    }

    private ToolResult erpList() throws IOException {
        ObjectNode out = MAPPER.createObjectNode();
        ArrayNode types = out.putArray("supportedTypes");
        ErpSourceConfiguration.TYPES.stream().sorted().forEach(types::add);
        out.set("erpConnections", buildErpList(effectiveStore()));
        return ToolResult.success("ERP connections", MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(out));
    }

    private ArrayNode buildErpList(CredentialStore credStore) throws IOException {
        ArrayNode arr = MAPPER.createArrayNode();
        for (String type : ErpSourceConfiguration.TYPES.stream().sorted().toList()) {
            for (CredentialStore.CredentialInfo info : credStore.list(ErpConnectionCredentials.provider(type))) {
                ObjectNode entry = arr.addObject();
                entry.put("sourceType", type);
                entry.put("name", info.credentialName());
                try {
                    Map<String, Object> status = ErpConnectionCredentials.status(credStore, type, info.credentialName());
                    entry.put("serviceRoot", String.valueOf(status.getOrDefault("serviceRoot", "")));
                    entry.put("tenant", String.valueOf(status.getOrDefault("tenant", "")));
                    entry.put("username", String.valueOf(status.getOrDefault("username", "")));
                    entry.put("authMode", String.valueOf(status.getOrDefault("authMode", "")));
                    entry.put("expired", Boolean.TRUE.equals(status.get("expired")));
                } catch (IOException unreadable) {
                    entry.put("error", unreadable.getMessage());
                }
            }
        }
        return arr;
    }

    private ToolResult syncConfig(JsonNode params, ToolContext context) throws Exception {
        Map<String, Object> updates = new LinkedHashMap<>();
        if (params.has("obsidianEnabled") && !params.get("obsidianEnabled").isNull()) {
            updates.put("obsidianEnabled", params.get("obsidianEnabled").asBoolean());
        }
        if (params.has("obsidianFileWatchEnabled") && !params.get("obsidianFileWatchEnabled").isNull()) {
            updates.put("obsidianFileWatchEnabled", params.get("obsidianFileWatchEnabled").asBoolean());
        }
        if (params.has("notionEnabled") && !params.get("notionEnabled").isNull()) {
            updates.put("notionEnabled", params.get("notionEnabled").asBoolean());
        }
        if (params.has("schedulerEnabled") && !params.get("schedulerEnabled").isNull()) {
            updates.put("schedulerEnabled", params.get("schedulerEnabled").asBoolean());
        }
        if (params.has("schedulerCheckIntervalMs") && !params.get("schedulerCheckIntervalMs").isNull()) {
            updates.put("schedulerCheckIntervalMs", params.get("schedulerCheckIntervalMs").asLong());
        }
        SourceControlPlaneClient client = syncClientFactory.open();
        JsonNode result;
        if (updates.isEmpty()) {
            result = client.syncConfig();
        } else {
            if (context != null) {
                context.checkPermission("integrations.sync", "Update Crawl Manager NoteSync configuration");
            }
            result = client.updateSyncConfig(updates);
        }
        return ToolResult.success("NoteSync config", MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }

    private ToolResult syncConnections(JsonNode params) throws Exception {
        long factSheetId = params.path("factSheetId").asLong(0L);
        if (factSheetId <= 0) {
            throw new ToolExecutionException("factSheetId must be a positive integer.");
        }
        JsonNode result = syncClientFactory.open().syncConnections(factSheetId);
        return ToolResult.success("NoteSync connections", MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }

    private ToolResult syncTest(JsonNode params) throws Exception {
        long connectionId = params.path("connectionId").asLong(0L);
        if (connectionId <= 0) {
            throw new ToolExecutionException("connectionId must be a positive integer.");
        }
        JsonNode result = syncClientFactory.open().testSync(connectionId);
        return ToolResult.success("NoteSync connection test", MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }

    private ToolResult syncTrigger(JsonNode params, ToolContext context) throws Exception {
        if (!params.path("confirmed").asBoolean(false)) {
            throw new ToolExecutionException("Confirm sync_trigger by passing confirmed=true.");
        }
        long connectionId = params.path("connectionId").asLong(0L);
        if (connectionId <= 0) {
            throw new ToolExecutionException("connectionId must be a positive integer.");
        }
        if (context != null) {
            context.checkPermission("integrations.sync", "Trigger NoteSync sync");
        }
        boolean pullOnly = params.path("pullOnly").asBoolean(false);
        SourceControlPlaneClient client = syncClientFactory.open();
        JsonNode result = pullOnly ? client.pullSync(connectionId) : client.triggerSync(connectionId);
        return ToolResult.success(pullOnly ? "NoteSync pull triggered" : "NoteSync triggered",
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }

    /** Parses `/integrations ...` slash command arguments shared by TUI REPL and Web Chat. */
    public static Command parseCommand(String rest) {
        String trimmed = rest == null ? "" : rest.strip();
        if (trimmed.isEmpty() || "status".equalsIgnoreCase(trimmed)) {
            return new Command(MAPPER.createObjectNode().put("action", "status"), null, false, null, null);
        }
        List<String> tokens = splitTokens(trimmed);
        String sub = tokens.get(0).toLowerCase(Locale.ROOT);
        if ("help".equals(sub) || "--help".equals(sub) || "-h".equals(sub)) {
            return new Command(null, COMMAND_HELP, false, null, null);
        }
        if ("client".equals(sub) || "login".equals(sub) || "token".equals(sub) || "obsidian-token".equals(sub)) {
            if (tokens.size() < 2) {
                return new Command(null, "Usage: /integrations " + sub + " <provider-or-vault>", false, null, null);
            }
            return new Command(null, null, true, sub, tokens.get(1));
        }
        if ("guide".equals(sub)) {
            if (tokens.size() < 2) {
                return new Command(null, "Usage: /integrations guide <provider>", false, null, null);
            }
            return new Command(MAPPER.createObjectNode()
                    .put("action", "oauth_guide")
                    .put("provider", tokens.get(1)), null, false, null, null);
        }
        if ("erp".equals(sub)) {
            if (tokens.size() >= 2 && "list".equalsIgnoreCase(tokens.get(1))) {
                return new Command(MAPPER.createObjectNode().put("action", "erp_list"), null, false, null, null);
            }
            return new Command(null, null, true, "erp", tokens.size() >= 2 ? tokens.get(1) : null);
        }
        if ("obsidian".equals(sub)) {
            if (tokens.size() == 1 || "list".equalsIgnoreCase(tokens.get(1))) {
                return new Command(MAPPER.createObjectNode().put("action", "obsidian_list"), null, false, null, null);
            }
            String op = tokens.get(1).toLowerCase(Locale.ROOT);
            if ("set".equals(op) && tokens.size() >= 3) {
                ObjectNode p = MAPPER.createObjectNode().put("action", "obsidian_configure").put("name", tokens.get(2));
                for (int i = 3; i < tokens.size(); i++) {
                    String kv = tokens.get(i);
                    int eq = kv.indexOf('=');
                    if (eq <= 0) {
                        return new Command(null, "Expected key=value option, got: " + kv, false, null, null);
                    }
                    String k = kv.substring(0, eq).toLowerCase(Locale.ROOT);
                    String v = kv.substring(eq + 1);
                    switch (k) {
                        case "path", "vault", "vaultpath" -> p.put("vaultPath", v);
                        case "rest", "url", "restapiurl" -> p.put("restApiUrl", v);
                        case "enabled" -> p.put("enabled", Boolean.parseBoolean(v));
                        case "watch", "autowatch" -> p.put("autoWatch", Boolean.parseBoolean(v));
                        case "interval", "syncintervalminutes" -> p.put("syncIntervalMinutes", Integer.parseInt(v));
                        default -> {
                            return new Command(null, "Unknown obsidian option: " + k, false, null, null);
                        }
                    }
                }
                return new Command(p, null, false, null, null);
            }
            if ("remove".equals(op) && tokens.size() >= 3) {
                boolean confirmed = tokens.contains("--yes");
                ObjectNode p = MAPPER.createObjectNode()
                        .put("action", "obsidian_remove")
                        .put("name", tokens.get(2))
                        .put("confirmed", confirmed);
                return new Command(p, null, false, null, null);
            }
            return new Command(null,
                    "Usage: /integrations obsidian [list | set <name> path=<dir> [rest=<url>] | remove <name> --yes]",
                    false, null, null);
        }
        if ("sync-config".equals(sub)) {
            ObjectNode p = MAPPER.createObjectNode().put("action", "sync_config");
            for (int i = 1; i < tokens.size(); i++) {
                String kv = tokens.get(i);
                int eq = kv.indexOf('=');
                if (eq <= 0) {
                    return new Command(null, "Expected key=value option for sync-config, got: " + kv, false, null, null);
                }
                String k = kv.substring(0, eq).toLowerCase(Locale.ROOT);
                String v = kv.substring(eq + 1);
                switch (k) {
                    case "obsidian", "obsidianenabled" -> p.put("obsidianEnabled", Boolean.parseBoolean(v));
                    case "watch", "obsidianfilewatchenabled", "obsidianwatch" -> p.put("obsidianFileWatchEnabled", Boolean.parseBoolean(v));
                    case "notion", "notionenabled" -> p.put("notionEnabled", Boolean.parseBoolean(v));
                    case "scheduler", "schedulerenabled" -> p.put("schedulerEnabled", Boolean.parseBoolean(v));
                    case "interval-ms", "schedulercheckintervalms" -> p.put("schedulerCheckIntervalMs", Long.parseLong(v));
                    default -> {
                        return new Command(null, "Unknown sync-config option: " + k, false, null, null);
                    }
                }
            }
            return new Command(p, null, false, null, null);
        }
        if ("sync-connections".equals(sub) && tokens.size() >= 2) {
            try {
                return new Command(MAPPER.createObjectNode()
                        .put("action", "sync_connections")
                        .put("factSheetId", Long.parseLong(tokens.get(1))), null, false, null, null);
            } catch (NumberFormatException e) {
                return new Command(null, "factSheetId must be an integer.", false, null, null);
            }
        }
        if ("sync-test".equals(sub) && tokens.size() >= 2) {
            try {
                return new Command(MAPPER.createObjectNode()
                        .put("action", "sync_test")
                        .put("connectionId", Long.parseLong(tokens.get(1))), null, false, null, null);
            } catch (NumberFormatException e) {
                return new Command(null, "connectionId must be an integer.", false, null, null);
            }
        }
        if ("sync-trigger".equals(sub) && tokens.size() >= 2) {
            try {
                ObjectNode p = MAPPER.createObjectNode()
                        .put("action", "sync_trigger")
                        .put("connectionId", Long.parseLong(tokens.get(1)))
                        .put("pullOnly", tokens.contains("--pull-only"))
                        .put("confirmed", tokens.contains("--yes"));
                return new Command(p, null, false, null, null);
            } catch (NumberFormatException e) {
                return new Command(null, "connectionId must be an integer.", false, null, null);
            }
        }
        return new Command(null, "Unknown /integrations subcommand: " + sub + "\n" + COMMAND_HELP, false, null, null);
    }

    private static List<String> splitTokens(String raw) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    current.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (!current.isEmpty()) {
                    out.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) {
            out.add(current.toString());
        }
        return out;
    }
}
