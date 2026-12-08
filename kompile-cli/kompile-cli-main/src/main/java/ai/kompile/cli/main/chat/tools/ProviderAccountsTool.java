/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.oauth.OAuthCredentialManager;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatProvider;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.VendorUsageService;
import ai.kompile.cli.main.project.NativeChatModels;
import ai.kompile.cli.main.usage.QuotaReading;
import ai.kompile.cli.main.usage.QuotaSampler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MCP tool for inspecting, authenticating, switching, querying models/usage for, and removing
 * named provider accounts in Kompile's host {@link CredentialStore}. Never exposes raw API keys,
 * access tokens, or refresh tokens.
 */
public final class ProviderAccountsTool implements CliTool {
    private static final Set<String> ACTIONS = Set.of(
            "capabilities", "list", "status", "switch", "remove", "logout",
            "login", "reauth", "poll", "continue", "cancel", "models", "usage");
    private static final Set<String> MUTATING_ACTIONS = Set.of(
            "switch", "remove", "logout", "login", "reauth", "continue", "cancel");
    private static final long INITIAL_WAIT_MS = 1_500L;
    private static final int MAX_SESSIONS = 64;
    private static final Pattern DURATION_PATTERN = Pattern.compile("(?i)(\\d+)\\s*([mhdw])");

    @FunctionalInterface
    interface ModelsLister {
        Map<String, Object> list(Path workingDir, String provider) throws IOException;
    }

    @FunctionalInterface
    interface OAuthLoginExecutor {
        ManagedCredential login(CredentialStore store,
                                OAuthProviderRegistry registry,
                                String credentialProviderId,
                                String credentialName,
                                boolean activate,
                                OAuthProviderFlow.LoginOptions options,
                                OAuthProviderFlow.Interaction interaction)
                throws IOException, InterruptedException;
    }

    private final ObjectMapper mapper;
    private final Supplier<CredentialStore> storeSupplier;
    private final Supplier<OAuthProviderRegistry> oauthRegistrySupplier;
    private final Function<ChatConfig, VendorUsageService.Report> usageFetcher;
    private final ModelsLister modelsLister;
    private final OAuthLoginExecutor oauthLoginExecutor;
    private final ConcurrentHashMap<String, AuthSession> sessions = new ConcurrentHashMap<>();

    public ProviderAccountsTool(ObjectMapper mapper) {
        this(mapper, CredentialStore::create, OAuthProviderRegistry::new,
                QuotaSampler::usageReport, NativeChatModels::listModels,
                ProviderAccountsTool::defaultOAuthLogin);
    }

    ProviderAccountsTool(ObjectMapper mapper, Supplier<CredentialStore> storeSupplier) {
        this(mapper, storeSupplier, OAuthProviderRegistry::new,
                QuotaSampler::usageReport, NativeChatModels::listModels,
                ProviderAccountsTool::defaultOAuthLogin);
    }

    ProviderAccountsTool(ObjectMapper mapper,
                         Supplier<CredentialStore> storeSupplier,
                         Supplier<OAuthProviderRegistry> oauthRegistrySupplier,
                         Function<ChatConfig, VendorUsageService.Report> usageFetcher,
                         ModelsLister modelsLister,
                         OAuthLoginExecutor oauthLoginExecutor) {
        this.mapper = mapper;
        this.storeSupplier = storeSupplier;
        this.oauthRegistrySupplier = oauthRegistrySupplier;
        this.usageFetcher = usageFetcher;
        this.modelsLister = modelsLister;
        this.oauthLoginExecutor = oauthLoginExecutor;
    }

    private static ManagedCredential defaultOAuthLogin(CredentialStore store,
                                                       OAuthProviderRegistry registry,
                                                       String credentialProviderId,
                                                       String credentialName,
                                                       boolean activate,
                                                       OAuthProviderFlow.LoginOptions options,
                                                       OAuthProviderFlow.Interaction interaction)
            throws IOException, InterruptedException {
        return new OAuthCredentialManager(store, registry)
                .login(credentialProviderId, credentialName, activate, options, interaction);
    }

    @Override
    public String id() {
        return "provider_accounts";
    }

    @Override
    public String description() {
        return "Inspect, authenticate, switch, query models/usage for, and remove named provider "
                + "accounts in Kompile's host credential store (capabilities, list, status, login, "
                + "reauth, poll, continue, cancel, switch, logout, remove, models, usage). Never "
                + "returns raw secrets or tokens. Returned credentialName aliases can be passed to "
                + "CHAT_MODEL pipelines.";
    }

    @Override
    public String compactHint() {
        return "action=capabilities|list|status|login|reauth|poll|continue|cancel|switch|logout|remove|models|usage";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ArrayNode actions = props.putObject("action").put("type", "string")
                .put("description", "Account action.")
                .putArray("enum");
        ACTIONS.stream().sorted().forEach(actions::add);
        props.putObject("provider").put("type", "string")
                .put("description", "Provider id (e.g. openai, openai-codex, anthropic, claude-code, gemini, openrouter).");
        props.putObject("providerId").put("type", "string")
                .put("description", "Alias for provider.");
        props.putObject("credentialProviderId").put("type", "string")
                .put("description", "Explicit credential-store provider key (e.g. openai-codex).");
        props.putObject("credentialName").put("type", "string")
                .put("description", "Named credential alias (used by login, reauth, status, switch, logout, remove, usage).");
        props.putObject("method").put("type", "string")
                .put("description", "login/reauth: login method id (e.g. browser, device, manual, api_key).");
        props.putObject("manual").put("type", "boolean").put("default", true)
                .put("description", "login/reauth: prefer manual/headless URL+code exchange (default true for MCP).");
        props.putObject("activate").put("type", "boolean").put("default", true)
                .put("description", "login/reauth: make the saved credential active for its provider.");
        props.putObject("enterpriseDomain").put("type", "string")
                .put("description", "login/reauth: optional enterprise domain for providers that support it.");
        props.putObject("gateway").put("type", "string")
                .put("description", "login/reauth: optional gateway URL for providers that support it.");
        props.putObject("apiKey").put("type", "string")
                .put("description", "login/reauth: API key to store directly when method=api_key (never echoed back).");
        props.putObject("sessionId").put("type", "string")
                .put("description", "poll/continue/cancel: interactive auth session id returned by login/reauth.");
        props.putObject("loginId").put("type", "string")
                .put("description", "Alias for sessionId.");
        props.putObject("code").put("type", "string")
                .put("description", "continue: authorization code, callback URL, or prompted response.");
        props.putObject("callbackUrl").put("type", "string")
                .put("description", "continue: alias for code when pasting an OAuth redirect URL.");
        props.putObject("input").put("type", "string")
                .put("description", "continue: generic response to a pending login prompt.");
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
                    + ". Expected one of: " + String.join(", ", ACTIONS.stream().sorted().toList()) + ".");
        }
        if (MUTATING_ACTIONS.contains(action)) {
            context.checkPermission(permissionKey(), "Manage named provider accounts in host credential store");
        }
        try {
            CredentialStore store = storeSupplier.get();
            OAuthProviderRegistry registry = oauthRegistrySupplier.get();
            Map<String, Object> result = switch (action) {
                case "capabilities" -> capabilities(registry);
                case "list" -> listAccounts(store, registry, optionalProvider(params));
                case "status" -> statusAccount(store, registry, requiredProvider(params),
                        optionalText(params, "credentialName"));
                case "switch" -> switchAccount(store, registry, requiredProvider(params),
                        requiredText(params, "credentialName"));
                case "remove" -> removeAccount(store, registry, requiredProvider(params),
                        requiredText(params, "credentialName"), false);
                case "logout" -> removeAccount(store, registry, requiredProvider(params),
                        optionalText(params, "credentialName"), true);
                case "login" -> startLogin(store, registry, params, false);
                case "reauth" -> startLogin(store, registry, params, true);
                case "poll" -> pollSession(requiredSessionId(params));
                case "continue" -> continueSession(requiredSessionId(params), params);
                case "cancel" -> cancelSession(requiredSessionId(params));
                case "models" -> listModels(context, optionalProvider(params));
                case "usage" -> fetchUsage(store, registry, requiredProvider(params),
                        optionalText(params, "credentialName"));
                default -> throw new IllegalStateException("Unhandled action: " + action);
            };
            return ToolResult.success("provider_accounts " + action,
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result),
                    Map.of("action", action));
        } catch (Exception failure) {
            return ToolResult.error("provider_accounts " + action + " failed: " + failure.getMessage());
        }
    }

    private Map<String, Object> capabilities(OAuthProviderRegistry registry) {
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (OAuthProviderFlow flow : registry.flows()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("providerId", flow.userFacingProviderId());
            entry.put("credentialProviderId", flow.providerId());
            entry.put("displayName", flow.displayName());
            entry.put("supportsApiKey", flow.supportsApiKey());
            entry.put("supportsOAuth", true);
            entry.put("defaultLoginMethod", flow.defaultLoginMethod());
            List<Map<String, Object>> methods = new ArrayList<>();
            for (OAuthProviderFlow.LoginMethod m : flow.loginMethods()) {
                methods.add(Map.of("id", m.id(), "label", m.label()));
            }
            entry.put("loginMethods", List.copyOf(methods));
            byId.put(flow.providerId(), Collections.unmodifiableMap(entry));
        }
        for (ChatProvider provider : ChatProviderRegistry.all()) {
            String id = provider.id();
            if (byId.containsKey(id)) continue;
            Optional<String> oauthWire = registry.oauthProviderForVendor(id);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("providerId", id);
            entry.put("credentialProviderId", id);
            entry.put("displayName", provider.displayName());
            entry.put("supportsApiKey", provider.supportsApiKey());
            entry.put("supportsOAuth", oauthWire.isPresent());
            if (oauthWire.isPresent()) {
                entry.put("oauthCredentialProviderId", oauthWire.get());
            }
            entry.put("loginMethods", provider.supportsApiKey()
                    ? List.of(Map.of("id", "api_key", "label", provider.apiKeyAuthLabel()))
                    : List.of());
            byId.put(id, Collections.unmodifiableMap(entry));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("actions", ACTIONS.stream().sorted().toList());
        out.put("providers", List.copyOf(byId.values()));
        return Collections.unmodifiableMap(out);
    }

    private Map<String, Object> listAccounts(CredentialStore store, OAuthProviderRegistry registry,
                                             String providerFilter) throws IOException {
        String normalizedFilter = normalizeProvider(providerFilter);
        List<CredentialStore.CredentialInfo> infos = store.list();
        List<Map<String, Object>> accounts = new ArrayList<>();
        Map<String, List<Map<String, Object>>> byProvider = new LinkedHashMap<>();
        for (CredentialStore.CredentialInfo info : infos) {
            String userFacing = userFacingProviderId(info.providerId(), registry);
            if (normalizedFilter != null
                    && !normalizedFilter.equalsIgnoreCase(info.providerId())
                    && !normalizedFilter.equalsIgnoreCase(userFacing)) {
                continue;
            }
            Map<String, Object> entry = toAccountMap(info, registry);
            accounts.add(entry);
            byProvider.computeIfAbsent(info.providerId(), ignored -> new ArrayList<>()).add(entry);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (normalizedFilter != null) out.put("provider", normalizedFilter);
        out.put("count", accounts.size());
        out.put("accounts", List.copyOf(accounts));
        out.put("byProvider", byProvider);
        return Collections.unmodifiableMap(out);
    }

    private Map<String, Object> statusAccount(CredentialStore store, OAuthProviderRegistry registry,
                                              String rawProvider, String credentialName) throws IOException {
        String credentialProvider = resolveCredentialProvider(store, registry, rawProvider);
        String userFacing = userFacingProviderId(credentialProvider, registry);
        List<CredentialStore.CredentialInfo> infos = store.list(credentialProvider);
        String activeName = store.activeCredentialName(credentialProvider);
        List<Map<String, Object>> matched = new ArrayList<>();
        for (CredentialStore.CredentialInfo info : infos) {
            if (credentialName == null || info.credentialName().equalsIgnoreCase(credentialName)) {
                matched.add(toAccountMap(info, registry));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", credentialProvider);
        out.put("providerId", userFacing);
        out.put("credentialProviderId", credentialProvider);
        out.put("configured", !infos.isEmpty());
        if (activeName != null) out.put("activeCredentialName", activeName);
        if (credentialName != null) {
            out.put("credentialName", credentialName);
            out.put("found", !matched.isEmpty());
        }
        out.put("accounts", List.copyOf(matched));
        return Collections.unmodifiableMap(out);
    }

    private Map<String, Object> switchAccount(CredentialStore store, OAuthProviderRegistry registry,
                                              String rawProvider, String credentialName) throws IOException {
        String credentialProvider = resolveCredentialProvider(store, registry, rawProvider);
        boolean switched = store.switchCredential(credentialProvider, credentialName);
        if (!switched) {
            throw new IllegalArgumentException(
                    "Unknown credentialName '" + credentialName + "' for provider '" + credentialProvider + "'");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", credentialProvider);
        out.put("providerId", userFacingProviderId(credentialProvider, registry));
        out.put("credentialProviderId", credentialProvider);
        out.put("activeCredentialName", store.activeCredentialName(credentialProvider));
        out.put("switched", true);
        return Collections.unmodifiableMap(out);
    }

    private Map<String, Object> removeAccount(CredentialStore store, OAuthProviderRegistry registry,
                                              String rawProvider, String credentialName,
                                              boolean isLogout) throws IOException {
        String credentialProvider = resolveCredentialProvider(store, registry, rawProvider);
        String targetName = credentialName;
        if (targetName == null && isLogout) {
            targetName = store.activeCredentialName(credentialProvider);
            if (targetName == null) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("provider", credentialProvider);
                out.put("providerId", userFacingProviderId(credentialProvider, registry));
                out.put("credentialProviderId", credentialProvider);
                out.put("removed", false);
                out.put("loggedOut", false);
                return Collections.unmodifiableMap(out);
            }
        }
        if (targetName == null) {
            throw new IllegalArgumentException("credentialName is required");
        }
        // Best-effort revoke before local deletion for OAuth credentials.
        Optional<OAuthProviderFlow> flow = registry.find(credentialProvider);
        if (flow.isPresent()) {
            try {
                ManagedCredential existing = store.read(credentialProvider, targetName);
                if (existing != null && existing.isOAuth()) {
                    flow.get().revoke(existing.getAccess(), existing.getRefresh());
                }
            } catch (Exception ignored) {
                // Local logout proceeds even if upstream revocation fails.
            }
        }
        boolean removed = store.deleteCredential(credentialProvider, targetName);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", credentialProvider);
        out.put("providerId", userFacingProviderId(credentialProvider, registry));
        out.put("credentialProviderId", credentialProvider);
        out.put("credentialName", targetName);
        out.put("removed", removed);
        out.put("loggedOut", removed);
        String nextActive = store.activeCredentialName(credentialProvider);
        if (nextActive != null) out.put("activeCredentialName", nextActive);
        return Collections.unmodifiableMap(out);
    }

    private Map<String, Object> startLogin(CredentialStore store, OAuthProviderRegistry registry,
                                           JsonNode params, boolean reauth) throws IOException {
        String rawProvider = requiredProvider(params);
        String normalized = normalizeProvider(rawProvider);
        String method = optionalText(params, "method");
        String apiKey = optionalText(params, "apiKey");
        boolean activate = !params.hasNonNull("activate") || params.path("activate").asBoolean(true);
        boolean manual = !params.hasNonNull("manual") || params.path("manual").asBoolean(true);
        String enterpriseDomain = optionalText(params, "enterpriseDomain");
        String gateway = optionalText(params, "gateway");
        String credentialName = optionalText(params, "credentialName");

        if (apiKey != null || "api_key".equalsIgnoreCase(method)) {
            if (apiKey == null) {
                throw new IllegalArgumentException("apiKey is required when method=api_key");
            }
            if (credentialName == null && reauth) {
                credentialName = store.activeCredentialName(normalized);
            }
            String effectiveName = credentialName == null ? "default" : credentialName;
            store.putApiKey(normalized, effectiveName, apiKey, activate);
            Map<String, Object> savedAccount = findAccountMap(store, registry, normalized, effectiveName);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("sessionId", "apikey-" + UUID.randomUUID());
            out.put("loginId", out.get("sessionId"));
            out.put("providerId", userFacingProviderId(normalized, registry));
            out.put("credentialProviderId", normalized);
            out.put("credentialName", effectiveName);
            out.put("reauth", reauth);
            out.put("status", "completed");
            out.put("terminal", true);
            if (savedAccount != null) out.put("account", savedAccount);
            return Collections.unmodifiableMap(out);
        }

        String credentialProvider = registry.find(normalized)
                .map(OAuthProviderFlow::providerId)
                .or(() -> registry.oauthProviderForVendor(normalized))
                .orElseThrow(() -> new IllegalArgumentException(
                        "Provider '" + rawProvider + "' does not have a built-in OAuth flow; pass method=api_key with apiKey"));
        String userFacing = userFacingProviderId(credentialProvider, registry);
        if (credentialName == null && reauth) {
            credentialName = store.activeCredentialName(credentialProvider);
        }

        pruneSessions();
        String sessionId = "auth-" + UUID.randomUUID();
        OAuthProviderFlow.LoginOptions options = new OAuthProviderFlow.LoginOptions(
                method, manual, enterpriseDomain, gateway);
        AuthSession session = new AuthSession(
                sessionId, userFacing, credentialProvider, credentialName, reauth, store, registry);
        sessions.put(sessionId, session);
        session.start(oauthLoginExecutor, options, activate);
        session.awaitInitialSignal(INITIAL_WAIT_MS);
        return session.snapshot();
    }

    private Map<String, Object> pollSession(String sessionId) {
        AuthSession session = sessions.get(sessionId);
        if (session == null) {
            return Map.of(
                    "sessionId", sessionId,
                    "loginId", sessionId,
                    "status", "not_found",
                    "terminal", true);
        }
        return session.snapshot();
    }

    private Map<String, Object> continueSession(String sessionId, JsonNode params) {
        AuthSession session = sessions.get(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("Unknown auth sessionId: " + sessionId);
        }
        String response = optionalText(params, "code");
        if (response == null) response = optionalText(params, "callbackUrl");
        if (response == null) response = optionalText(params, "input");
        if (response == null) {
            throw new IllegalArgumentException("code, callbackUrl, or input is required for continue");
        }
        session.submitInput(response);
        session.awaitProgress(INITIAL_WAIT_MS);
        return session.snapshot();
    }

    private Map<String, Object> cancelSession(String sessionId) {
        AuthSession session = sessions.get(sessionId);
        if (session == null) {
            return Map.of(
                    "sessionId", sessionId,
                    "loginId", sessionId,
                    "status", "not_found",
                    "terminal", true,
                    "cancelled", false);
        }
        session.cancel();
        return session.snapshot();
    }

    private Map<String, Object> listModels(ToolContext context, String rawProvider) throws IOException {
        Path workingDir = context != null && context.getWorkingDirectory() != null
                ? context.getWorkingDirectory()
                : Path.of("").toAbsolutePath().normalize();
        String normalized = normalizeProvider(rawProvider);
        return modelsLister.list(workingDir, normalized);
    }

    private Map<String, Object> fetchUsage(CredentialStore store, OAuthProviderRegistry registry,
                                           String rawProvider, String credentialName) throws IOException {
        String credentialProvider = resolveCredentialProvider(store, registry, rawProvider);
        String userFacing = userFacingProviderId(credentialProvider, registry);
        String effectiveName = credentialName != null ? credentialName : store.activeCredentialName(credentialProvider);

        ChatConfig config = new ChatConfig();
        config.setProvider(credentialProvider);
        if (effectiveName != null && !effectiveName.isBlank()) {
            config.setCredentialName(effectiveName);
        }
        VendorUsageService.Report report = usageFetcher.apply(config);

        long observedAt = System.currentTimeMillis();
        List<Map<String, Object>> windows = new ArrayList<>();
        String account = null;
        String plan = null;
        String status = "UNAVAILABLE";
        String message = null;
        Long retryAt = null;

        if (report != null) {
            status = report.status() != null ? report.status().name() : "UNAVAILABLE";
            message = report.text();
            if (report.retryAt() != null) {
                retryAt = report.retryAt().toEpochMilli();
            }
            QuotaReading reading = report.reading();
            if (reading != null) {
                if (reading.at() != null) observedAt = reading.at().toEpochMilli();
                account = reading.account();
                plan = reading.plan();
                for (QuotaReading.Window w : reading.windows()) {
                    Map<String, Object> win = new LinkedHashMap<>();
                    win.put("limitId", w.id());
                    win.put("window", w.id());
                    win.put("usedPercent", w.usedPercent());
                    win.put("windowDurationMins", inferWindowDurationMins(w.id()));
                    win.put("resetsAt", w.resetsAt() != null ? w.resetsAt().toEpochMilli() : null);
                    windows.add(Collections.unmodifiableMap(win));
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", credentialProvider);
        out.put("providerId", userFacing);
        out.put("credentialProviderId", credentialProvider);
        if (effectiveName != null) out.put("credentialName", effectiveName);
        out.put("status", status);
        out.put("observedAt", observedAt);
        if (account != null) out.put("account", account);
        if (plan != null) out.put("plan", plan);
        if (retryAt != null) out.put("retryAt", retryAt);
        if (message != null && !message.isBlank()) out.put("message", message);
        out.put("windows", List.copyOf(windows));
        return Collections.unmodifiableMap(out);
    }

    static Integer inferWindowDurationMins(String windowId) {
        if (windowId == null || windowId.isBlank()) return null;
        String lower = windowId.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("weekly") || lower.equals("week")) return 7 * 24 * 60;
        if (lower.contains("daily") || lower.equals("day")) return 24 * 60;
        if (lower.contains("hourly") || lower.equals("hour")) return 60;
        Matcher m = DURATION_PATTERN.matcher(lower);
        if (m.find()) {
            try {
                int amount = Integer.parseInt(m.group(1));
                return switch (m.group(2).toLowerCase(Locale.ROOT)) {
                    case "m" -> amount;
                    case "h" -> amount * 60;
                    case "d" -> amount * 24 * 60;
                    case "w" -> amount * 7 * 24 * 60;
                    default -> null;
                };
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Map<String, Object> findAccountMap(CredentialStore store, OAuthProviderRegistry registry,
                                                      String credentialProvider, String credentialName) {
        try {
            for (CredentialStore.CredentialInfo info : store.list(credentialProvider)) {
                if (credentialName == null || info.credentialName().equalsIgnoreCase(credentialName)) {
                    return toAccountMap(info, registry);
                }
            }
        } catch (IOException ignored) {
            // Best-effort account lookup after login.
        }
        return null;
    }

    private static Map<String, Object> toAccountMap(CredentialStore.CredentialInfo info,
                                                    OAuthProviderRegistry registry) {
        String credentialProvider = info.providerId();
        String userFacing = userFacingProviderId(credentialProvider, registry);
        Long expiresAt = info.expiresAt() > 0L && info.expiresAt() != Long.MAX_VALUE ? info.expiresAt() : null;
        boolean expired = expiresAt != null && expiresAt <= System.currentTimeMillis();

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("providerId", userFacing);
        map.put("credentialProviderId", credentialProvider);
        map.put("provider", credentialProvider);
        map.put("credentialName", info.credentialName());
        map.put("type", info.type());
        map.put("status", info.status());
        map.put("identity", info.identity() != null && !info.identity().isBlank() ? info.identity() : null);
        map.put("active", info.active());
        map.put("refreshable", info.refreshable());
        map.put("expiresAt", expiresAt);
        map.put("expired", expired);
        return Collections.unmodifiableMap(map);
    }

    private static String userFacingProviderId(String credentialProviderId, OAuthProviderRegistry registry) {
        if (credentialProviderId == null) return null;
        return registry.find(credentialProviderId)
                .map(OAuthProviderFlow::userFacingProviderId)
                .orElse(credentialProviderId);
    }

    private static String resolveCredentialProvider(CredentialStore store, OAuthProviderRegistry registry,
                                                    String rawProvider) throws IOException {
        String normalized = normalizeProvider(rawProvider);
        if (normalized == null) {
            throw new IllegalArgumentException("provider is required");
        }
        if (!store.list(normalized).isEmpty()) {
            return normalized;
        }
        Optional<String> oauthWire = registry.oauthProviderForVendor(normalized);
        if (oauthWire.isPresent() && !store.list(oauthWire.get()).isEmpty()) {
            return oauthWire.get();
        }
        return normalized;
    }

    private void pruneSessions() {
        if (sessions.size() < MAX_SESSIONS) return;
        for (var entry : sessions.entrySet()) {
            if (entry.getValue().isTerminal()) {
                sessions.remove(entry.getKey());
            }
        }
    }

    private static String normalizeProvider(String rawProvider) {
        if (rawProvider == null || rawProvider.isBlank()) return null;
        String normalized = NativeChatModels.normalizeProvider(rawProvider);
        return normalized != null ? normalized : rawProvider.strip().toLowerCase(Locale.ROOT);
    }

    private static String requiredProvider(JsonNode params) {
        String value = optionalProvider(params);
        if (value == null) throw new IllegalArgumentException("provider is required");
        return value;
    }

    private static String optionalProvider(JsonNode params) {
        String value = optionalText(params, "credentialProviderId");
        if (value != null) return value;
        value = optionalText(params, "provider");
        if (value != null) return value;
        return optionalText(params, "providerId");
    }

    private static String requiredSessionId(JsonNode params) {
        String value = optionalText(params, "sessionId");
        if (value == null) value = optionalText(params, "loginId");
        if (value == null) throw new IllegalArgumentException("sessionId is required");
        return value;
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

    private static final class AuthSession {
        private final String sessionId;
        private final String providerId;
        private final String credentialProviderId;
        private final String requestedCredentialName;
        private final boolean reauth;
        private final CredentialStore store;
        private final OAuthProviderRegistry registry;
        private final long startedAt = System.currentTimeMillis();
        private final BlockingQueue<String> pendingInput = new LinkedBlockingQueue<>();
        private final CountDownLatch firstSignal = new CountDownLatch(1);
        private final List<String> messages = new ArrayList<>();

        private volatile Thread worker;
        private volatile CountDownLatch progressLatch = new CountDownLatch(1);
        private volatile String status = "starting";
        private volatile boolean terminal;
        private volatile boolean cancelled;
        private volatile String authUrl;
        private volatile String instructions;
        private volatile String userCode;
        private volatile String verificationUri;
        private volatile Integer intervalSeconds;
        private volatile Integer expiresInSeconds;
        private volatile String promptMessage;
        private volatile Map<String, Object> account;
        private volatile String error;

        AuthSession(String sessionId, String providerId, String credentialProviderId,
                    String requestedCredentialName, boolean reauth,
                    CredentialStore store, OAuthProviderRegistry registry) {
            this.sessionId = sessionId;
            this.providerId = providerId;
            this.credentialProviderId = credentialProviderId;
            this.requestedCredentialName = requestedCredentialName;
            this.reauth = reauth;
            this.store = store;
            this.registry = registry;
        }

        void start(OAuthLoginExecutor executor, OAuthProviderFlow.LoginOptions options, boolean activate) {
            OAuthProviderFlow.Interaction interaction = new OAuthProviderFlow.Interaction() {
                @Override
                public void info(String message) {
                    if (message != null && !message.isBlank()) {
                        synchronized (messages) {
                            messages.add(message);
                        }
                    }
                }

                @Override
                public void authorizationUrl(URI url, String instr) {
                    authUrl = url != null ? url.toString() : null;
                    instructions = instr;
                    if (!terminal && !"awaiting_input".equals(status)) {
                        status = "awaiting_user";
                    }
                    signalChange();
                }

                @Override
                public void deviceCode(String code, URI uri, Integer interval, Integer expiresIn) {
                    userCode = code;
                    verificationUri = uri != null ? uri.toString() : null;
                    intervalSeconds = interval;
                    expiresInSeconds = expiresIn;
                    if (!terminal) {
                        status = "awaiting_device";
                    }
                    signalChange();
                }

                @Override
                public String prompt(String message) throws IOException {
                    promptMessage = message;
                    if (!terminal) {
                        status = "awaiting_input";
                    }
                    signalChange();
                    try {
                        String answer = pendingInput.take();
                        promptMessage = null;
                        if (!terminal) {
                            status = "in_progress";
                        }
                        return answer;
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Auth session cancelled", interrupted);
                    }
                }
            };

            Thread thread = new Thread(() -> {
                try {
                    executor.login(store, registry, credentialProviderId, requestedCredentialName, activate, options, interaction);
                    if (!cancelled) {
                        String effectiveName = requestedCredentialName != null
                                ? requestedCredentialName
                                : store.activeCredentialName(credentialProviderId);
                        account = findAccountMap(store, registry, credentialProviderId, effectiveName);
                        status = "completed";
                        terminal = true;
                        signalChange();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    markCancelled();
                } catch (Exception failure) {
                    if (cancelled) {
                        markCancelled();
                    } else {
                        error = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
                        status = "failed";
                        terminal = true;
                        signalChange();
                    }
                }
            }, "mcp-provider-auth-" + sessionId);
            thread.setDaemon(true);
            this.worker = thread;
            thread.start();
        }

        void submitInput(String input) {
            if (terminal) {
                throw new IllegalStateException("Auth session " + sessionId + " is already " + status);
            }
            progressLatch = new CountDownLatch(1);
            pendingInput.offer(input);
        }

        void cancel() {
            cancelled = true;
            Thread t = worker;
            if (t != null) t.interrupt();
            markCancelled();
        }

        private void markCancelled() {
            cancelled = true;
            status = "cancelled";
            terminal = true;
            signalChange();
        }

        private void signalChange() {
            firstSignal.countDown();
            progressLatch.countDown();
        }

        void awaitInitialSignal(long timeoutMs) {
            try {
                firstSignal.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        void awaitProgress(long timeoutMs) {
            try {
                progressLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        boolean isTerminal() {
            return terminal;
        }

        Map<String, Object> snapshot() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("sessionId", sessionId);
            map.put("loginId", sessionId);
            map.put("providerId", providerId);
            map.put("credentialProviderId", credentialProviderId);
            if (requestedCredentialName != null) map.put("credentialName", requestedCredentialName);
            map.put("reauth", reauth);
            map.put("status", status);
            map.put("terminal", terminal);
            map.put("cancelled", cancelled);
            map.put("startedAt", startedAt);
            if (authUrl != null) map.put("authUrl", authUrl);
            if (instructions != null) map.put("instructions", instructions);
            if (userCode != null) map.put("userCode", userCode);
            if (verificationUri != null) map.put("verificationUri", verificationUri);
            if (intervalSeconds != null) map.put("intervalSeconds", intervalSeconds);
            if (expiresInSeconds != null) map.put("expiresInSeconds", expiresInSeconds);
            if (promptMessage != null) map.put("prompt", promptMessage);
            synchronized (messages) {
                if (!messages.isEmpty()) map.put("messages", List.copyOf(messages));
            }
            if (account != null) map.put("account", account);
            if (error != null) map.put("error", error);
            return Collections.unmodifiableMap(map);
        }
    }
}
