/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Provider, auth-route and model discovery for choosing a {@code task} route: the logic behind
 * the {@code resolve_model} tool, shared with interactive pickers. Routes are built exactly the
 * way delegation builds them ({@link SubagentChatConfig#configure}), so what is listed here is
 * what a dispatched child would reach. Never runs a model turn, logs in, or falls back to
 * another account.
 */
public final class ModelRouteCatalog {

    /** One registered provider and the route a task would take with its default login. */
    public record ProviderRoute(String id, String label, boolean configured, boolean localOnly,
                                String authenticationMethod, String transport, String login,
                                List<String> authenticationMethods) { }

    /**
     * A provider's catalog on one auth route, filtered by a query. {@code authenticationMethod}
     * is the route's explicit method, or null when the provider default applies.
     */
    public record Models(String provider, String authenticationMethod, String transport, String login,
                         List<LiveModelDiscovery.Model> models, int catalogSize) {
        public String describeAuthentication() {
            return authenticationMethod == null ? "provider-default" : authenticationMethod;
        }
    }

    /** Discovery reached the route but did not return a usable catalog. */
    public static final class DiscoveryException extends Exception {
        public DiscoveryException(String message) {
            super(message);
        }
    }

    private final Supplier<ChatConfig> configuration;
    private final Function<ChatConfig, ModelDiscovery.Result> discovery;

    public ModelRouteCatalog(Supplier<ChatConfig> configuration) {
        this(configuration, ModelRouteCatalog::discover);
    }

    /** {@code discovery} is the seam tests use to avoid real logins and network calls. */
    public ModelRouteCatalog(Supplier<ChatConfig> configuration, Function<ChatConfig, ModelDiscovery.Result> discovery) {
        this.configuration = configuration == null ? () -> null : configuration;
        this.discovery = discovery;
    }

    /** Every registered provider (plus the aliased ones registries hide), with its default route. */
    public List<ProviderRoute> providers() {
        ChatConfig current = configuration.get();
        Map<String, ChatProvider> providers = new LinkedHashMap<>();
        ChatProviderRegistry.all().forEach(p -> providers.put(p.id(), p));
        for (String alias : List.of("kompile-local", "kompile-peer")) {
            ChatProvider p = ChatProviderRegistry.find(alias);
            if (p != null) providers.putIfAbsent(p.id(), p);
        }
        // Surface exposed remote/subscription providers and subagents from paired peers as first-class vendors.
        try {
            var discovered = ai.kompile.cli.main.sync.PeerModelClient.discoverAllPeerModelsCached(
                    ai.kompile.cli.common.KompileHome.homeDirectory().toPath().toAbsolutePath().normalize());
            for (var pNode : discovered.path("providers")) {
                String vendorId = pNode.path("peerVendorId").asText("").trim();
                if (!vendorId.isEmpty()) {
                    ChatProvider peerProv = ChatProviderRegistry.find(vendorId);
                    if (peerProv != null) providers.putIfAbsent(peerProv.id(), peerProv);
                }
            }
            for (var sNode : discovered.path("subagents")) {
                String vendorId = sNode.path("peerVendorId").asText("").trim();
                if (!vendorId.isEmpty()) {
                    ChatProvider peerSub = ChatProviderRegistry.find(vendorId);
                    if (peerSub != null) providers.putIfAbsent(peerSub.id(), peerSub);
                }
            }
        } catch (Exception ignored) {
            // Peer discovery is best-effort and must never fail local provider enumeration.
        }
        List<ProviderRoute> rows = new ArrayList<>();
        for (ChatProvider provider : providers.values()) {
            ChatConfig route = route(current, provider.id(), "");
            rows.add(new ProviderRoute(provider.id(), provider.displayName(),
                    current != null && provider.id().equalsIgnoreCase(current.getProvider()),
                    provider.localOnly(), auth(route), transport(route), route.describeLogin(),
                    authenticationMethods(provider.id())));
        }
        return rows;
    }

    /** The explicit auth routes a provider offers; empty when it has only its default login. */
    public static List<String> authenticationMethods(String provider) {
        if (ChatConfig.isClaudeCliNativeProvider(provider)) return List.of("oauth", "native", "api-key");
        // OpenAI: the API key by default, oauth for the ChatGPT login (Codex Responses route).
        return "openai".equalsIgnoreCase(provider) ? List.of("api-key", "oauth") : List.of();
    }

    /**
     * The provider's models on the given auth route ({@code null}/blank inherits the selected
     * route), keeping ids that contain {@code query} case-insensitively.
     *
     * @throws IllegalArgumentException for a missing or unregistered provider
     * @throws DiscoveryException       when the route returned no usable catalog
     */
    public Models models(String provider, String authenticationMethod, String query) throws DiscoveryException {
        String trimmed = provider == null ? "" : provider.strip();
        String providerId = ai.kompile.cli.main.sync.PeerModelClient.isPeerScopedProvider(trimmed)
                ? trimmed : trimmed.toLowerCase(Locale.ROOT);
        if (ChatConfig.isLegacyOpenAiSubscriptionProvider(providerId)) {
            providerId = "openai";
            if (authenticationMethod == null || authenticationMethod.isBlank()) authenticationMethod = "oauth";
        }
        if (providerId.isEmpty()) {
            throw new IllegalArgumentException("provider is required for action=models; call action=providers to list ids");
        }
        if (ChatProviderRegistry.find(providerId) == null) {
            throw new IllegalArgumentException("Unknown provider '" + providerId + "'; call action=providers to list registered ids");
        }
        ChatConfig route = route(configuration.get(), providerId, authenticationMethod == null ? "" : authenticationMethod.strip());
        ModelDiscovery.Result result = discovery.apply(route);
        if (result.status() != ModelDiscovery.Status.SUCCESS && result.status() != ModelDiscovery.Status.SUCCESS_EMPTY) {
            throw new DiscoveryException("Model discovery for provider=" + providerId + ", authentication_method=" + auth(route)
                    + " returned " + result.status() + ": " + result.message()
                    + ". Correct provider/authentication_method or the login; no API-key/subscription fallback was attempted.");
        }
        String filter = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        List<LiveModelDiscovery.Model> matched = result.models().stream()
                .filter(model -> model.id().toLowerCase(Locale.ROOT).contains(filter))
                .toList();
        return new Models(providerId, route.getAuthenticationMethod(), transport(route), route.describeLogin(),
                matched, result.models().size());
    }

    /** The same discovery delegation performs for the route. */
    public static ModelDiscovery.Result discover(ChatConfig route) {
        if (route.isClaudeCliNative()) return ModelDiscoveryHttp.discoverClaudeCliResult(route);
        return ModelDiscoveryHttp.discoverResultWithAuth(route.routeProvider(), route.resolveRequestAuth(), route.getBaseUrl());
    }

    private static ChatConfig route(ChatConfig current, String provider, String auth) {
        return SubagentChatConfig.configure(current == null ? new ChatConfig() : current, provider, null, null, auth);
    }

    private static String auth(ChatConfig config) {
        return config.getAuthenticationMethod() == null ? "provider-default" : config.getAuthenticationMethod();
    }

    private static String transport(ChatConfig route) {
        return route.isClaudeCliNative() ? "claude-code" : "provider";
    }
}
