/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.project;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ClaudeCliClient;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelDiscoveryHttp;
import ai.kompile.cli.main.chat.config.ProviderConnectivityPolicy;
import ai.kompile.cli.main.chat.config.ProviderStructuredOutputCapabilities;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.oauth.ClaudeCodeOAuthFlow;
import ai.kompile.cli.main.auth.oauth.GeminiCodeAssistOAuthFlow;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatProfiles;
import ai.kompile.cli.main.chat.config.ChatProvider;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.sync.PeerModelClient;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Native chat boundary shared by MCP pipelines and graph extraction. No CLI or artifact fallback. */
public final class NativeChatModels {
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final java.util.concurrent.ConcurrentHashMap<Thread, Integer> ACTIVE_REQUESTS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Path, RequestClientFactory> TEST_REQUEST_CLIENTS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final List<String> OPERATIONS = List.of(
            "text", "graph_extraction", "image", "pdf", "json_schema",
            "tools", "embedding", "tensor", "learning");
    private static final Set<String> SECRET_KEYS = Set.of(
            "apikey", "accesstoken", "refreshtoken", "authorization", "credentials",
            "password", "secret", "clientsecret", "headers", "cookie", "cookies", "token");
    static final int PROMPT_CACHE_KEY_MAX_CHARS = 64;
    private static final int ONE_SHOT_UTILITY_PREFIX_CHARS = "utility:".length();

    private NativeChatModels() { }

    @FunctionalInterface
    interface RequestClientFactory {
        DirectLlmClient create(ChatConfig config, ObjectMapper mapper, ProviderConnectivityPolicy policy, Path root);
    }

    // Package-private, root-scoped fixture seam. Resolution and all unset production paths are unchanged.
    static AutoCloseable withRequestClientFactoryForTest(Path root, RequestClientFactory factory) {
        Path key = root.toAbsolutePath().normalize();
        if (TEST_REQUEST_CLIENTS.putIfAbsent(key, java.util.Objects.requireNonNull(factory)) != null)
            throw new IllegalStateException("Native request client fixture already installed for this project");
        return () -> TEST_REQUEST_CLIENTS.remove(key, factory);
    }

    public static String normalizeProvider(String provider) {
        if (provider == null || provider.isBlank()) return null;
        String value = provider.strip().toLowerCase(Locale.ROOT);
        if (value.startsWith("chat:")) value = value.substring(5);
        return switch (value) {
            case "chat", "active-chat", "configured-chat" -> null;
            // OpenAI's ChatGPT login: a request for it matches only that route.
            case "codex" -> ChatConfig.OPENAI_SUBSCRIPTION_ROUTE;
            case "claude", "claude-code" -> "anthropic";
            case "google" -> "gemini";
            default -> value;
        };
    }

    /** Reads settings only: no migration, save, credential refresh, catalog lookup, or inference. */
    public static Selection resolve(Path root, String provider, String model) throws IOException {
        return resolve(root, provider, model, null, null);
    }

    /**
     * Resolve a native chat selection with an optional request-scoped thinking override.
     * A blank/omitted override retains the inherited project/global policy; nonblank values
     * are applied only to the detached in-memory configuration used by this request.
     */
    public static Selection resolve(Path root, String provider, String model, String thinking) throws IOException {
        return resolve(root, provider, model, thinking, null);
    }

    /**
     * Resolve a native chat selection with optional request-scoped thinking and prompt-cache
     * retention overrides ({@code none}, {@code short}, or {@code long}). Omitted/blank values
     * retain the inherited project/global chat policy.
     */
    public static Selection resolve(Path root, String provider, String model, String thinking,
                                    String promptCacheRetention) throws IOException {
        return resolve(root, provider, model, thinking, promptCacheRetention, null);
    }

    /**
     * Resolve a native chat selection with optional request-scoped thinking, prompt-cache
     * retention ({@code none}, {@code short}, or {@code long}), and named credential overrides.
     * Omitted/blank values retain the inherited project/global chat policy.
     */
    public static Selection resolve(Path root, String provider, String model, String thinking,
                                    String promptCacheRetention, String credentialName) throws IOException {
        ChatConfig selected = configuration(root, provider);
        if (model != null && !model.isBlank()) selected.setModel(model.strip());
        if (thinking != null && !thinking.isBlank()) selected.setThinking(thinking.strip());
        if (promptCacheRetention != null && !promptCacheRetention.isBlank()) {
            selected.setPromptCacheRetention(normalizePromptCacheRetention(promptCacheRetention));
        }
        if (credentialName != null && !credentialName.isBlank()) {
            applyRequestCredentialName(selected, credentialName.strip());
        }
        if (selected.getModel() == null || selected.getModel().isBlank()) throw new IOException(
                "CHAT_MODEL requires an explicit model when no matching provider model is configured");
        try (DirectLlmClient client = new DirectLlmClient(selected, MAPPER, root)) {
            return new Selection(selected, client.resolveRoute(selected.getModel()).protocol());
        }
    }

    private static void applyRequestCredentialName(ChatConfig selected, String credentialName) throws IOException {
        CredentialStore store = CredentialStore.create();
        String primaryProvider = selected.credentialProvider();
        ManagedCredential stored = primaryProvider == null ? null : store.read(primaryProvider, credentialName);
        String resolvedStoreProvider = primaryProvider;
        if (stored == null && "openai".equals(selected.getProvider())) {
            String alternate = ChatConfig.OPENAI_SUBSCRIPTION_ROUTE.equals(primaryProvider)
                    ? "openai" : ChatConfig.OPENAI_SUBSCRIPTION_ROUTE;
            ManagedCredential altStored = store.read(alternate, credentialName);
            if (altStored != null) {
                stored = altStored;
                resolvedStoreProvider = alternate;
            }
        } else if (stored == null && ("gemini".equals(selected.getProvider())
                || ChatConfig.GEMINI_CODE_ASSIST.equals(selected.getProvider()))) {
            for (String candidate : List.of("gemini", GeminiCodeAssistOAuthFlow.PROVIDER_ID, ChatConfig.GEMINI_CODE_ASSIST)) {
                if (candidate.equals(primaryProvider)) continue;
                ManagedCredential altStored = store.read(candidate, credentialName);
                if (altStored != null) {
                    stored = altStored;
                    resolvedStoreProvider = candidate;
                    break;
                }
            }
        }
        if (stored == null) {
            throw new IOException("Unknown CHAT_MODEL credentialName '" + credentialName
                    + "' for provider '" + selected.routeProvider() + "'");
        }
        if (stored.isOAuth()) {
            if (ChatConfig.GEMINI_CODE_ASSIST.equals(resolvedStoreProvider)
                    || GeminiCodeAssistOAuthFlow.PROVIDER_ID.equals(resolvedStoreProvider)) {
                selected.setProvider(ChatConfig.GEMINI_CODE_ASSIST);
            }
            selected.setAuthenticationMethod("oauth");
        } else if (stored.isApiKey()) {
            selected.setAuthenticationMethod("api-key");
        }
        selected.setApiKey(null);
        selected.setCredentialName(credentialName);
    }

    public static String normalizePromptCacheRetention(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "none", "short", "long" -> normalized;
            default -> throw new IllegalArgumentException(
                    "Unsupported CHAT_MODEL promptCacheRetention '" + value + "'; use none, short, or long");
        };
    }

    /**
     * Normalize a caller-supplied prompt-cache affinity key so the outgoing provider key never
     * exceeds OpenAI's 64-character {@code prompt_cache_key} limit. Keys exceeding the effective
     * budget are deterministically SHA-256 hashed instead of truncated so distinct keys sharing
     * a long prefix never collide. For {@code streamOneShotJson}, {@link DirectLlmClient}
     * prepends {@code "utility:"} (8 chars), so the pre-prefix budget is 56 characters.
     */
    public static String normalizePromptCacheKey(String key, boolean oneShotJson) {
        if (key == null || key.isBlank()) return null;
        String normalized = key.strip();
        int maxDirectChars = oneShotJson
                ? PROMPT_CACHE_KEY_MAX_CHARS - ONE_SHOT_UTILITY_PREFIX_CHARS
                : PROMPT_CACHE_KEY_MAX_CHARS;
        if (normalized.length() <= maxDirectChars) return normalized;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String hex = HexFormat.of().formatHex(digest.digest(normalized.getBytes(StandardCharsets.UTF_8)));
            return hex.substring(0, maxDirectChars);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static ChatConfig configuration(Path root, String provider) throws IOException {
        String requested = normalizeProvider(provider);
        ChatConfig selected = findMatchingConfig(root, requested);
        if (selected == null) {
            if (requested == null) throw new IOException(
                    "CHAT_MODEL requires project/global chat settings or an explicit provider and model");
            // Never inherit another provider's endpoint, model, reasoning policy, or credentials.
            selected = new ChatConfig(requested, null, null, null);
            inferStoredAuthenticationMethod(selected);
        }
        if (requested == null && "passthrough".equalsIgnoreCase(selected.getChatMode())) {
            throw new IOException("CHAT_MODEL requires standard native chat; select an explicit provider to avoid passthrough mode");
        }
        String configured = normalizeProvider(selected.getProvider());
        if (configured == null) throw new IOException("CHAT_MODEL has no configured provider");
        selected.setProvider(configured);
        // Endpoint and descriptor are keyed by route: OpenAI's ChatGPT login has its own.
        String canonical = selected.routeProvider();
        selected.setChatMode("standard");
        ChatProvider descriptor = ChatProviderRegistry.find(canonical);
        // The configurable OpenAI-compatible endpoint and mTLS peer route are ChatConfig built-ins, not SPI providers.
        if (descriptor == null && !"custom".equals(canonical) && !"kompile-peer".equals(canonical)) {
            throw new IOException("Unknown native chat provider: " + canonical);
        }
        if (selected.isKompileLocalServing()) throw new IOException(
                "CHAT_MODEL cannot run local artifacts. Use UNIFIED_PIPELINE for local serving models");
        if (selected.isKompileServer() || selected.isOpenCodeNative()) throw new IOException(
                "CHAT_MODEL requires a direct native chat provider, not a managed server or CLI runtime");
        if (!selected.isKompilePeerServing()
                && (selected.getBaseUrl() == null || selected.getBaseUrl().isBlank())
                && (ChatConfig.getDefaultBaseUrl(canonical) == null || ChatConfig.getDefaultBaseUrl(canonical).isBlank())) {
            throw new IOException("CHAT_MODEL provider requires an endpoint in its matching chat configuration");
        }
        return selected;
    }

    /**
     * Read-only lookup of Kompile's active chat configuration (parent session → spin project →
     * global {@code ~/.kompile/chat-config.json} → legacy project) without mutating disk or
     * refreshing tokens. Returns {@code null} when no chat configuration exists.
     */
    public static ChatConfig configuredDefault(Path root) {
        try {
            return findMatchingConfig(root, null);
        } catch (IOException unreadable) {
            return null;
        }
    }

    /**
     * Whether {@code provider} names a direct remote chat provider registered in Kompile
     * (excluding local serving, managed kompile server, and external CLI runtimes).
     */
    public static boolean isDirectRemoteProvider(String provider) {
        String normalized = normalizeProvider(provider);
        if (normalized == null || Set.of("kompile", "kompile-local", "opencode").contains(normalized)) {
            return false;
        }
        if ("custom".equals(normalized) || "kompile-peer".equals(normalized)
                || ChatConfig.GEMINI_CODE_ASSIST.equals(normalized)
                || ChatConfig.OPENAI_SUBSCRIPTION_ROUTE.equals(normalized)) {
            return true;
        }
        ChatProvider descriptor = ChatProviderRegistry.find(normalized);
        return descriptor != null && !descriptor.localOnly();
    }

    private static ChatConfig findMatchingConfig(Path root, String requested) throws IOException {
        // Active parent chat session (e.g., inside an interactive `kompile chat` turn where the
        // user switched model/provider/auth with /model or /auth) takes priority when it matches.
        try {
            ChatConfig parent = ChatConfig.loadParentSession();
            if (parent != null && matchesRequestedProvider(parent, requested)) {
                return parent.copy();
            }
        } catch (RuntimeException ignored) {
            // Fall through to persisted config files.
        }

        Path effectiveRoot = root == null ? Path.of(".").toAbsolutePath().normalize() : root;
        Path projectPath = ChatConfig.projectConfigPath(effectiveRoot);
        Path globalPath = ChatConfig.globalConfigPath();
        List<Path> ordered = new ArrayList<>();
        if (Files.isRegularFile(projectPath)) {
            ChatConfig projectCandidate;
            try {
                projectCandidate = ChatConfig.read(projectPath);
            } catch (IOException invalid) {
                throw new IOException("Cannot read native chat settings; repair chat-config.json before running a pipeline");
            }
            if (projectCandidate.isManagedBySpin()) {
                ordered.add(projectPath);
            }
        }
        ordered.add(globalPath);
        if (!ordered.contains(projectPath)) {
            ordered.add(projectPath);
        }
        for (Path path : ordered) {
            if (!Files.isRegularFile(path)) continue;
            ChatConfig candidate;
            try {
                candidate = ChatConfig.read(path);
            } catch (IOException invalid) {
                throw new IOException("Cannot read native chat settings; repair chat-config.json before running a pipeline");
            }
            if (matchesRequestedProvider(candidate, requested)) {
                return candidate;
            }
        }
        // When an explicit provider is requested and isn't the currently active provider in
        // chat-config.json, check saved standard ChatProfiles (~/.kompile/chat-profiles.json)
        // so that provider's saved endpoint, auth method, model, and thinking policy are reused.
        if (requested != null) {
            try {
                for (ChatProfiles.Profile profile : ChatProfiles.list(effectiveRoot, "standard")) {
                    ChatConfig candidate = profile.toConfig();
                    if (matchesRequestedProvider(candidate, requested)) {
                        return candidate;
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // Unreadable/missing profiles never block explicit resolution.
            }
        }
        return null;
    }

    private static boolean matchesRequestedProvider(ChatConfig candidate, String requested) {
        if (candidate == null) return false;
        // "openai" is whichever OpenAI login the settings chose; the ChatGPT route id only that login.
        return requested == null
                || requested.equals(normalizeProvider(candidate.getProvider()))
                || requested.equals(normalizeProvider(candidate.routeProvider()));
    }

    /**
     * Pure local read of Kompile's {@link CredentialStore} to align a detached provider config
     * with the user's existing Kompile OAuth login when no API key is configured for that provider.
     * Never writes files, refreshes tokens, or contacts the network.
     */
    private static void inferStoredAuthenticationMethod(ChatConfig selected) {
        if (selected == null || selected.getAuthenticationMethod() != null) {
            return;
        }
        String provider = selected.getProvider();
        if (provider == null || provider.isBlank() || selected.isKompilePeerServing()) {
            return;
        }
        if (ChatConfig.GEMINI_CODE_ASSIST.equals(provider)) {
            selected.setAuthenticationMethod("oauth");
            return;
        }
        try {
            CredentialStore store = CredentialStore.create();
            if ("openai".equals(provider)) {
                if (!hasDirectApiKey(store, "openai", "OPENAI_API_KEY")
                        && hasStoredCredential(store, ChatConfig.OPENAI_SUBSCRIPTION_ROUTE, ManagedCredential.OAUTH)) {
                    selected.setAuthenticationMethod("oauth");
                }
            } else if ("gemini".equals(provider)) {
                if (!hasDirectApiKey(store, "gemini", "GEMINI_API_KEY", "GOOGLE_API_KEY")
                        && (hasStoredCredential(store, GeminiCodeAssistOAuthFlow.PROVIDER_ID, ManagedCredential.OAUTH)
                        || hasStoredCredential(store, ChatConfig.GEMINI_CODE_ASSIST, ManagedCredential.OAUTH))) {
                    selected.setProvider(ChatConfig.GEMINI_CODE_ASSIST);
                    selected.setAuthenticationMethod("oauth");
                }
            } else if ("anthropic".equals(provider)) {
                if (!hasDirectApiKey(store, "anthropic", "ANTHROPIC_API_KEY")
                        && hasStoredCredential(store, ClaudeCodeOAuthFlow.PROVIDER_ID, ManagedCredential.OAUTH)) {
                    selected.setAuthenticationMethod("oauth");
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Keep default auth method when auth store cannot be read.
        }
    }

    private static boolean hasDirectApiKey(CredentialStore store, String providerId, String... envVars)
            throws IOException {
        ManagedCredential stored = store.read(providerId);
        if (stored != null && stored.isApiKey() && stored.getKey() != null && !stored.getKey().isBlank()) {
            return true;
        }
        for (String env : envVars) {
            String value = System.getenv(env);
            if (value != null && !value.isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasStoredCredential(CredentialStore store, String providerId, String expectedType)
            throws IOException {
        ManagedCredential stored = store.read(providerId);
        if (stored == null) return false;
        if (expectedType == null) return true;
        return expectedType.equals(stored.getType());
    }

    /** Explicit catalog lookup using native chat discovery/auth, not an inference probe or a model allowlist. */
    public static Map<String, Object> listModels(Path root, String provider) throws IOException {
        return listModels(root, provider, false);
    }

    /** Product discovery guards the actual detached config before CLI discovery or auth. */
    public static Map<String, Object> listModels(Path root, String provider, boolean httpOnly) throws IOException {
        ChatConfig selected = configuration(root, provider);
        if (httpOnly) {
            try (DirectLlmClient client = new DirectLlmClient(selected, MAPPER, root)) {
                requireInHostHttp(client.resolveRoute(selected.getModel()).protocol());
            }
        }
        if (selected.isKompilePeerServing()) {
            return listPeerModels(selected);
        }
        ModelDiscovery.Result catalog;
        try {
            catalog = selected.isClaudeCliNative()
                    ? ModelDiscoveryHttp.discoverClaudeCliResult(selected)
                    : ModelDiscoveryHttp.discoverResultWithAuth(
                            selected.routeProvider(), selected.resolveRequestAuth(), selected.getBaseUrl());
        } catch (RuntimeException unavailable) {
            // Auth/transport exceptions may contain credentials or endpoint query strings.
            catalog = ModelDiscovery.Result.failure(ModelDiscovery.Status.UNAVAILABLE, "", List.of());
        }
        List<Map<String, Object>> models = new ArrayList<>();
        for (var model : catalog.models()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", model.id());
            entry.put("thinkingVariants", model.variants());
            if (model.defaultVariant() != null) entry.put("defaultThinkingVariant", model.defaultVariant());
            entry.put("reasoningMandatory", model.reasoningMandatory());
            entry.put("modelSupport", "UNKNOWN");
            models.add(Map.copyOf(entry));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("provider", selected.getProvider());
        result.put("catalogStatus", catalog.status().name());
        result.put("catalogSource", "native-chat-discovery (may use a recent provider catalog cache)");
        result.put("models", List.copyOf(models));
        if (selected.getModel() != null && !selected.getModel().isBlank()) result.put("configuredModel", selected.getModel());
        result.put("manualModelSelectionAllowed", true);
        result.put("readiness", "UNKNOWN");
        result.put("note", "Catalog discovery may contact the provider and refresh host authentication; it does not run inference. "
                + "Select any exact model id, including unlisted ids. A missing/failed catalog is not proof a model is unsupported. "
                + "Probe text, image, PDF-page images, graph_extraction or json_schema separately for that provider/model; "
                + "thinking variants and catalog membership do not establish modality support.");
        // Never expose catalog messages/endpoints: they may echo credentials or remote response bodies.
        return Map.copyOf(result);
    }

    private static Map<String, Object> listPeerModels(ChatConfig selected) {
        List<Map<String, Object>> models = new ArrayList<>();
        String status = ModelDiscovery.Status.SUCCESS_EMPTY.name();
        try {
            Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
            ObjectNode discovered = PeerModelClient.discoverAllPeerModels(home);
            for (JsonNode m : discovered.path("models")) {
                String qid = m.path("qualifiedId").asText("").trim();
                if (qid.isEmpty()) continue;
                List<String> variants = new ArrayList<>();
                if (m.path("thinkingVariants").isArray()) {
                    for (JsonNode v : m.path("thinkingVariants")) {
                        String val = v.asText("").trim();
                        if (!val.isEmpty()) variants.add(val);
                    }
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", qid);
                String peerName = m.path("peer").asText("").trim();
                if (!peerName.isEmpty()) entry.put("peer", peerName);
                String remoteId = m.path("remoteModelId").asText("").trim();
                if (!remoteId.isEmpty()) entry.put("remoteModelId", remoteId);
                entry.put("thinkingVariants", List.copyOf(variants));
                String defaultThinking = m.path("defaultThinking").asText("").trim();
                if (!defaultThinking.isEmpty()) entry.put("defaultThinkingVariant", defaultThinking);
                entry.put("reasoningMandatory", false);
                entry.put("modelSupport", "UNKNOWN");
                models.add(Map.copyOf(entry));
            }
            if (!models.isEmpty()) {
                status = ModelDiscovery.Status.SUCCESS.name();
            }
        } catch (RuntimeException unavailable) {
            status = ModelDiscovery.Status.UNAVAILABLE.name();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("provider", selected.getProvider());
        result.put("catalogStatus", status);
        result.put("catalogSource", "kompile-peer-discovery");
        result.put("models", List.copyOf(models));
        if (selected.getModel() != null && !selected.getModel().isBlank()) result.put("configuredModel", selected.getModel());
        result.put("manualModelSelectionAllowed", true);
        result.put("readiness", "UNKNOWN");
        result.put("note", "Discovers models exposed by paired mTLS peers over pinned TLS without API-key or OAuth credentials. "
                + "Select any exact '<peer>/<modelId>' id, including unlisted ids.");
        return Map.copyOf(result);
    }

    private static final Set<DirectLlmClient.WireProtocol> IN_HOST_HTTP_PROTOCOLS = Set.of(
            DirectLlmClient.WireProtocol.OPENAI_CHAT,
            DirectLlmClient.WireProtocol.OPENAI_RESPONSES,
            DirectLlmClient.WireProtocol.ANTHROPIC_MESSAGES,
            DirectLlmClient.WireProtocol.PI_MESSAGES,
            DirectLlmClient.WireProtocol.CODE_ASSIST,
            DirectLlmClient.WireProtocol.KOMPILE_PEER);

    public static boolean isInHostHttpProtocol(DirectLlmClient.WireProtocol protocol) {
        return protocol != null && IN_HOST_HTTP_PROTOCOLS.contains(protocol);
    }

    public static boolean isInHostHttpProtocol(String protocolName) {
        if (protocolName == null || protocolName.isBlank()) return false;
        try {
            return isInHostHttpProtocol(DirectLlmClient.WireProtocol.valueOf(protocolName.trim()));
        } catch (IllegalArgumentException unknown) {
            return false;
        }
    }

    private static void requireInHostHttp(DirectLlmClient.WireProtocol protocol) throws IOException {
        if (!isInHostHttpProtocol(protocol))
            throw new IOException("Product CHAT_MODEL requires an in-host HTTP route, not " + protocol);
    }

    /** Selection deliberately does not serialize or print its private, possibly credential-bearing config. */
    public static final class Selection {
        private final ChatConfig config;
        private final DirectLlmClient.WireProtocol protocol;

        private Selection(ChatConfig config, DirectLlmClient.WireProtocol protocol) {
            this.config = config;
            this.protocol = protocol;
        }

        public String provider() { return config.getProvider(); }
        public String model() { return config.getModel(); }
        public String protocol() { return protocol.name(); }
        public String thinking() { return config.getThinking(); }
        public String promptCacheRetention() { return config.getPromptCacheRetention(); }
        public String credentialName() { return config.getCredentialName(); }

        private boolean supports(String operation) {
            return switch (operation) {
                case "text", "graph_extraction" -> true;
                case "image", "pdf" -> protocol == DirectLlmClient.WireProtocol.OPENAI_CHAT
                        || protocol == DirectLlmClient.WireProtocol.OPENAI_RESPONSES
                        || protocol == DirectLlmClient.WireProtocol.ANTHROPIC_MESSAGES
                        || protocol == DirectLlmClient.WireProtocol.CODE_ASSIST
                        || protocol == DirectLlmClient.WireProtocol.KOMPILE_PEER;
                // Structured output is a transport capability declared by the
                // provider descriptor (see ProviderStructuredOutputCapabilities);
                // DirectLlmClient emits response_format json_schema, or documented
                // json_object mode with a prompt-level schema, for every provider
                // that declares support. Anthropic/custom chat routes without
                // a declared contract still fall back to validated text.
                case "json_schema" -> protocol == DirectLlmClient.WireProtocol.OPENAI_RESPONSES
                        || protocol == DirectLlmClient.WireProtocol.CLAUDE_CLI
                        || protocol == DirectLlmClient.WireProtocol.KOMPILE_PEER
                        || (protocol == DirectLlmClient.WireProtocol.OPENAI_CHAT
                                && ProviderStructuredOutputCapabilities.forProvider(provider())
                                        .supportsJsonSchema());
                default -> false;
            };
        }

        public void requireSupported(String operation) throws IOException {
            if (operation == null || !supports(operation)) throw new IOException(
                    "CHAT_MODEL does not support operation '" + operation + "' on " + protocol
                            + "; chat is not an embedding, tensor, native-tool, or learning executor");
        }

        public Map<String, Object> preview() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "RESOLVED");
            result.put("execution", "CHAT_MODEL");
            result.put("provider", provider());
            result.put("model", model());
            if (thinking() != null && !thinking().isBlank()) result.put("thinking", thinking());
            result.put("protocol", protocol.name());
            result.put("readiness", "UNKNOWN");
            result.put("authentication", "NOT_CHECKED");
            result.put("credentialSource", "project/global chat configuration and provider credential store");
            result.put("credentialsPersistedInCrawl", false);
            result.put("localModelArtifactRequired", false);
            Map<String, Object> capabilities = new LinkedHashMap<>();
            for (String operation : OPERATIONS) capabilities.put(operation, Map.of(
                    "adapterSupport", supports(operation) ? "SUPPORTED" : "UNSUPPORTED",
                    "modelSupport", supports(operation) ? "UNKNOWN" : "NOT_APPLICABLE"));
            result.put("capabilities", capabilities);
            result.put("note", "Adapter support is not model or authentication proof. Live probes are opt-in, synthetic smoke tests only. "
                    + "Graph extraction uses validated text, not native tool choice. PDF pages use image attachments.");
            return Map.copyOf(result);
        }
    }

    public static List<Map<String, Object>> providers() {
        Map<String, ChatProvider> descriptors = new LinkedHashMap<>();
        for (ChatProvider provider : ChatProviderRegistry.all()) descriptors.put(provider.id(), provider);
        List<Map<String, Object>> result = new ArrayList<>();
        for (ChatProvider provider : descriptors.values()) {
            if (provider == null) continue;
            boolean direct = !Set.of("kompile", "kompile-local", "opencode").contains(provider.id())
                    && (provider.defaultBaseUrl() != null || "custom".equals(provider.id()));
            result.add(Map.of("provider", provider.id(), "displayName", provider.displayName(),
                    "nativeChatAdapter", direct ? "AVAILABLE" : "UNSUPPORTED",
                    "readiness", "UNKNOWN", "modelCapabilities", "NOT_PROBED"));
        }
        if (!descriptors.containsKey("custom")) {
            result.add(Map.of("provider", "custom", "displayName", "OpenAI-compatible endpoint",
                    "nativeChatAdapter", "AVAILABLE", "readiness", "UNKNOWN", "modelCapabilities", "NOT_PROBED"));
        }
        if (!descriptors.containsKey("kompile-peer")) {
            result.add(Map.of("provider", "kompile-peer", "displayName", "Kompile peer model",
                    "nativeChatAdapter", "AVAILABLE", "readiness", "UNKNOWN", "modelCapabilities", "NOT_PROBED"));
        }
        return List.copyOf(result);
    }

    public static String complete(Path root, String provider, String model, String prompt,
                                  String systemPrompt, Duration timeout) throws Exception {
        return complete(root, provider, model, null, prompt, systemPrompt, timeout);
    }

    public static String complete(Path root, String provider, String model, String thinking,
                                  String prompt, String systemPrompt, Duration timeout) throws Exception {
        return call(root, resolve(root, provider, model, thinking), prompt, systemPrompt, List.of(), null,
                timeout, 4_000_000);
    }

    /** Bounded isolated call; no tool definitions/history and no credentials in returned diagnostics. */
    public static String call(Path root, Selection selection, String prompt, String systemPrompt,
                              List<AttachmentInput> attachments, JsonNode schema,
                              Duration timeout, int maxResponseChars) throws Exception {
        return call(root, selection, prompt, systemPrompt, attachments, schema, timeout, maxResponseChars, null);
    }

    /**
     * Bounded isolated call that additionally forwards every streamed answer-text chunk
     * through {@code chunkConsumer} while the response is still in flight. The callback is
     * observational: cancellation and the {@code maxResponseChars} bound are enforced exactly
     * as before, the returned string stays the complete final answer, and a throwing observer
     * never alters the captured result.
     */
    public static String call(Path root, Selection selection, String prompt, String systemPrompt,
                              List<AttachmentInput> attachments, JsonNode schema,
                              Duration timeout, int maxResponseChars,
                              Consumer<String> chunkConsumer) throws Exception {
        return call(root, selection, prompt, systemPrompt, attachments, schema, timeout, maxResponseChars,
                chunkConsumer, null);
    }

    /** Observational hook for token usage and v1 transport performance telemetry. */
    @FunctionalInterface
    public interface CallObserver {
        void onCallComplete(DirectLlmClient.StreamResult result,
                            NativePipelinePerformanceV1.RequestTracker performance);
    }

    /**
     * Bounded isolated call with optional streamed-chunk observer and explicit prompt-cache
     * session affinity key. Omitting or blanking {@code promptCacheKey} leaves provider
     * session affinity unset (backwards-compatible default).
     */
    public static String call(Path root, Selection selection, String prompt, String systemPrompt,
                              List<AttachmentInput> attachments, JsonNode schema,
                              Duration timeout, int maxResponseChars,
                              Consumer<String> chunkConsumer,
                              String promptCacheKey) throws Exception {
        return call(root, selection, prompt, systemPrompt, attachments, schema, timeout, maxResponseChars,
                chunkConsumer, promptCacheKey, null);
    }

    /** Optional per-call generation controls forwarded to the underlying chat transport. */
    public record GenerationOptions(
            Integer maxOutputTokens,
            Double temperature,
            Double topP,
            JsonNode responseFormat) {
        public static final GenerationOptions EMPTY = new GenerationOptions(null, null, null, null);
    }

    /**
     * Bounded isolated call with optional streamed-chunk observer, explicit prompt-cache
     * session affinity key, and observational usage/performance callback.
     */
    public static String call(Path root, Selection selection, String prompt, String systemPrompt,
                              List<AttachmentInput> attachments, JsonNode schema,
                              Duration timeout, int maxResponseChars,
                              Consumer<String> chunkConsumer,
                              String promptCacheKey,
                              CallObserver observer) throws Exception {
        return call(root, selection, prompt, systemPrompt, attachments, schema, timeout, maxResponseChars,
                chunkConsumer, promptCacheKey, observer, GenerationOptions.EMPTY);
    }

    /**
     * Bounded isolated call with optional streamed-chunk observer, explicit prompt-cache
     * session affinity key, observational usage/performance callback, and per-call generation controls.
     */
    public static String call(Path root, Selection selection, String prompt, String systemPrompt,
                              List<AttachmentInput> attachments, JsonNode schema,
                              Duration timeout, int maxResponseChars,
                              Consumer<String> chunkConsumer,
                              String promptCacheKey,
                              CallObserver observer,
                              GenerationOptions generationOptions) throws Exception {
        GenerationOptions options = generationOptions == null ? GenerationOptions.EMPTY : generationOptions;
        if (timeout == null || timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("Positive chat timeout required");
        if (maxResponseChars < 1) throw new IllegalArgumentException("Positive response limit required");
        selection.requireSupported(schema != null ? "json_schema" : attachments.isEmpty() ? "text" : "image");
        if (schema != null && (!schema.isObject())) throw new IOException(
                "CHAT_MODEL strict JSON requires a schema object");
        if (schema != null && !attachments.isEmpty()
                && !ProviderStructuredOutputCapabilities.forProvider(selection.provider()).isJsonObjectOnly())
            throw new IOException(
                "CHAT_MODEL strict JSON with image input is only available on object-mode structured-output providers "
                        + "(schema travels prompt-level; response_format is text-model-only on Z.AI)");
        Thread owner = Thread.currentThread();
        if (owner.isInterrupted()) throw new InterruptedException("CHAT_MODEL cancelled");
        AtomicLong streamedChars = new AtomicLong();
        // Thread-pool owners may be reused and blocking reads may clear interrupts.
        // Retain cancellation until the underlying request has actually exited.
        AtomicBoolean cancelled = new AtomicBoolean();
        FutureTask<String> request = new FutureTask<>(() -> {
            ProviderConnectivityPolicy defaults = selection.config.connectivityPolicy();
            ProviderConnectivityPolicy policy = new ProviderConnectivityPolicy(
                    min(defaults.connectTimeout(), timeout), timeout, min(defaults.streamIdleTimeout(), timeout),
                    timeout, 1, defaults.initialBackoff(), defaults.maxBackoff());
            RequestClientFactory fixture = root == null || TEST_REQUEST_CLIENTS.isEmpty()
                    ? null : TEST_REQUEST_CLIENTS.get(root.toAbsolutePath().normalize());
            String normalizedCacheKey = normalizePromptCacheKey(promptCacheKey, schema != null);
            NativePipelinePerformanceV1.RequestTracker tracker = new NativePipelinePerformanceV1.RequestTracker(
                    selection.provider(), selection.model(), selection.protocol(),
                    schema != null, normalizedCacheKey != null, selection.config.getPromptCacheRetention());
            tracker.setModality(attachments != null && !attachments.isEmpty() ? "image" : "text");
            DirectLlmClient.StreamResult capturedResponse = null;
            String outcome = "FAILED";
            try (DirectLlmClient client = fixture == null
                    ? DirectLlmClient.withConnectivityPolicy(selection.config, MAPPER, policy, root)
                    : fixture.create(selection.config, MAPPER, policy, root)) {
                // A pipeline stage answers from its prompt: on a CLI route, no tools or MCP servers.
                client.runToolFree(true, "");
                client.setPipelinePerformanceRequest(tracker);
                if (normalizedCacheKey != null) {
                    client.setPromptCacheSessionId(normalizedCacheKey);
                }
                if (options.maxOutputTokens() != null && options.maxOutputTokens() > 0) {
                    client.setWireMaxOutputTokens(options.maxOutputTokens());
                }
                if (options.temperature() != null) {
                    client.setWireTemperature(options.temperature());
                }
                if (options.topP() != null) {
                    client.setWireTopP(options.topP());
                }
                if (options.responseFormat() != null && !options.responseFormat().isNull()) {
                    client.setWireResponseFormat(options.responseFormat());
                }
                Thread worker = Thread.currentThread();
                client.setCancellationCheck(() -> cancelled.get() || owner.isInterrupted() || worker.isInterrupted()
                        || streamedChars.get() > maxResponseChars);
                client.setOutputConsumer(chunk -> {
                    if (chunk == null) return;
                    if (streamedChars.addAndGet(chunk.length()) > maxResponseChars)
                        throw new IllegalStateException("CHAT_MODEL response exceeds maxResponseChars=" + maxResponseChars);
                    tracker.recordChunk(chunk);
                    if (chunkConsumer == null) return;
                    try {
                        chunkConsumer.accept(chunk);
                    } catch (RuntimeException observerFailure) {
                        // A misbehaving observer must never corrupt the captured answer text.
                    }
                });
                if (!selection.config.isValid()) throw new IOException(
                        "Native chat provider authentication/configuration is unavailable; configure this provider with kompile chat --setup");
                DirectLlmClient.StreamResult response;
                if (schema == null) {
                    response = client.streamChat(prompt, systemPrompt, null, null, selection.model(), attachments);
                } else {
                    List<AttachmentInput> schemaAttachments = ProviderStructuredOutputCapabilities
                            .forProvider(selection.provider()).isJsonObjectOnly()
                            ? attachments : List.of();
                    if (selection.protocol == DirectLlmClient.WireProtocol.CLAUDE_CLI) {
                        response = ClaudeCliClient.withJsonSchema(schema.toString(),
                                () -> client.streamOneShotJson(prompt, systemPrompt, selection.model(),
                                        "pipeline_output", schema, true, schemaAttachments));
                    } else {
                        response = client.streamOneShotJson(prompt, systemPrompt, selection.model(),
                                "pipeline_output", schema, true, schemaAttachments);
                    }
                }
                capturedResponse = response;
                if (streamedChars.get() > maxResponseChars) throw new IOException("CHAT_MODEL response exceeds maxResponseChars=" + maxResponseChars);
                if (cancelled.get() || worker.isInterrupted() || owner.isInterrupted() || (response != null && response.cancelled)) {
                    outcome = "CANCELLED";
                    throw new InterruptedException("CHAT_MODEL cancelled");
                }
                if (response == null) throw new IOException("Native chat provider returned no result");
                if (response.failed) {
                    String detail = safeFailureDetail(response.failureMessage);
                    String suffix = detail == null ? "" : ", detail=" + detail;
                    String schemaSuffix = schema != null
                            ? strictSchemaFailureDetail(response, null, response.text) : "";
                    throw new IOException("Native chat request failed: provider=" + selection.provider()
                            + ", kind=" + response.failureKind + ", HTTP=" + response.failureStatusCode
                            + suffix + schemaSuffix);
                }
                if (response.toolCalls != null && !response.toolCalls.isEmpty()) throw new IOException(
                        "CHAT_MODEL received unexpected tool calls; this operation accepts only text");
                String text = response.text == null ? "" : response.text.strip();
                if (text.isEmpty()) throw new IOException("Native chat provider returned empty text");
                if (text.length() > maxResponseChars) throw new IOException("CHAT_MODEL response exceeds maxResponseChars=" + maxResponseChars);
                if (schema != null) {
                    if (response.isTruncatedDetected() || response.failureKind == FailureKind.TRUNCATED) {
                        throw new IOException("Native chat provider returned truncated JSON for strict schema output"
                                + strictSchemaFailureDetail(response, null, text));
                    }
                    if (response.isRefusalDetected()) {
                        throw new IOException("Native chat provider refused strict schema output"
                                + strictSchemaFailureDetail(response, null, text));
                    }
                    if (!response.isTerminalEventSeen()
                            && selection.protocol != DirectLlmClient.WireProtocol.CLAUDE_CLI) {
                        throw new IOException("Native chat provider ended strict schema stream without a terminal event"
                                + strictSchemaFailureDetail(response, null, text));
                    }
                    try {
                        MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text);
                    } catch (IOException invalid) {
                        throw new IOException("Native chat provider returned invalid JSON for strict schema output"
                                + strictSchemaFailureDetail(response, invalid, text));
                    }
                }
                outcome = "COMPLETED";
                return text;
            } finally {
                tracker.complete(capturedResponse, outcome);
                if (observer != null) {
                    try {
                        observer.onCallComplete(capturedResponse, tracker);
                    } catch (RuntimeException ignored) {
                        // Observational telemetry must never disturb pipeline execution.
                    }
                }
            }
        });
        ACTIVE_REQUESTS.merge(owner, 1, Integer::sum);
        Thread worker = new Thread(() -> {
            try { request.run(); }
            finally { ACTIVE_REQUESTS.computeIfPresent(owner, (key, count) -> count <= 1 ? null : count - 1); }
        }, "mcp-native-chat");
        worker.setDaemon(true);
        worker.start();
        try {
            return request.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException expired) {
            throw new TimeoutException("CHAT_MODEL request timed out after " + timeout);
        } catch (InterruptedException interrupted) {
            owner.interrupt();
            throw interrupted;
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof Exception exception) throw exception;
            throw new IOException("Native chat execution failed");
        } finally {
            cancelled.set(true);
            request.cancel(true);
        }
    }

    /** No network by default. Live=true spends one bounded request using synthetic data, never project content. */
    public static Map<String, Object> probe(Path root, String provider, String model, String operation,
                                            boolean live, Duration timeout) throws Exception {
        return probe(root, provider, model, null, operation, live, timeout);
    }

    public static Map<String, Object> probe(Path root, String provider, String model, String thinking,
                                            String operation, boolean live, Duration timeout) throws Exception {
        return probe(root, provider, model, thinking, operation, live, timeout, false);
    }

    /** Guard this execution's selection, not a manager preview from an earlier config read. */
    public static Map<String, Object> probe(Path root, String provider, String model, String thinking,
                                            String operation, boolean live, Duration timeout, boolean httpOnly) throws Exception {
        Selection selection = resolve(root, provider, model, thinking);
        if (httpOnly) requireInHostHttp(selection.protocol);
        String requested = operation == null ? "text" : operation;
        selection.requireSupported(requested);
        Map<String, Object> result = new LinkedHashMap<>(selection.preview());
        result.put("operation", requested);
        result.put("live", live);
        result.put("probeStatus", "NOT_PROBED");
        if (!live) return Map.copyOf(result);
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(60)) > 0)
            throw new IllegalArgumentException("Live probe timeout must be positive and at most 60 seconds");
        String marker = "probe-" + UUID.randomUUID();
        List<AttachmentInput> attachments = List.of();
        JsonNode schema = null;
        JsonNode expectedGraph = null;
        String prompt = "Return exactly this text and nothing else: " + marker;
        if ("image".equals(requested) || "pdf".equals(requested)) {
            // The answer exists only in randomized pixels, not in the prompt or a fixed fixture.
            String[] names = {"RED", "GREEN", "BLUE", "YELLOW", "BLACK", "WHITE"};
            int[] colors = {0xFF0000, 0x00FF00, 0x0000FF, 0xFFFF00, 0x000000, 0xFFFFFF};
            SecureRandom random = new SecureRandom();
            List<String> expectedColors = new ArrayList<>();
            // Painted and encoded without AWT: under GraalVM native image any BufferedImage/ImageIO use
            // loads libawt, whose JNI_OnLoad aborts the whole process (see LocalDocumentLoaderRegistry#load).
            int width = 432;
            int height = 96;
            int[] pixels = new int[width * height];
            Arrays.fill(pixels, 0x808080);
            for (int tile = 0; tile < 6; tile++) {
                int index = random.nextInt(colors.length);
                expectedColors.add(names[index]);
                for (int y = 8; y < 88; y++) {
                    Arrays.fill(pixels, y * width + tile * 72 + 4, y * width + tile * 72 + 68, colors[index]);
                }
            }
            attachments = List.of(new AttachmentInput("probe.png", "image/png", true,
                    Base64.getEncoder().encodeToString(rgbPng(width, height, pixels)), null));
            prompt = "Identify the colors of the six squares from left to right, ignoring the gray background. "
                    + "Use RED, GREEN, BLUE, YELLOW, BLACK or WHITE. Colors may repeat. "
                    + "Return only six uppercase color names separated by commas, without spaces.";
            marker = String.join(",", expectedColors);
        } else if ("graph_extraction".equals(requested)) {
            var graph = MAPPER.createObjectNode();
            graph.putArray("entities").addObject().put("name", "Ada").put("type", "PERSON");
            graph.withArray("entities").addObject().put("name", marker).put("type", "ORGANIZATION");
            graph.putArray("relations").addObject().put("source", "Ada").put("target", marker).put("type", "WORKS_AT");
            expectedGraph = graph;
            prompt = "Extract the graph from this synthetic sentence: Ada works at " + marker
                    + ". Return only JSON with entities (name,type) and relations (source,target,type). "
                    + "Use PERSON, ORGANIZATION, WORKS_AT. Order the person before the organization; no extra fields.";
        } else if ("json_schema".equals(requested)) {
            schema = MAPPER.readTree("{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}},\"required\":[\"ok\"],\"additionalProperties\":false}");
            prompt = "Return an object with ok set to true.";
        }
        String output;
        try {
            output = call(root, selection, prompt, "Follow the probe output contract exactly.", attachments, schema, timeout, 4096);
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (Exception failed) {
            result.put("probeStatus", "FAILED");
            result.put("failureKind", failed instanceof TimeoutException ? "TIMEOUT" : "REQUEST_FAILED");
            result.put("authentication", "NOT_ESTABLISHED");
            result.put("evidence", "The synthetic request did not complete successfully. Authentication, transport or output failures "
                    + "do not establish that this model lacks the requested capability; support remains UNKNOWN.");
            return Map.copyOf(result);
        }
        boolean matched;
        if (expectedGraph != null || schema != null) {
            try {
                JsonNode parsed = MAPPER.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(output);
                matched = expectedGraph != null ? expectedGraph.equals(parsed)
                        : parsed.isObject() && parsed.size() == 1 && parsed.path("ok").isBoolean() && parsed.path("ok").asBoolean();
            } catch (IOException invalid) { matched = false; }
        } else {
            matched = marker.equals(output);
        }
        result.put("probeStatus", matched ? "PASSED" : "INCONCLUSIVE");
        result.put("readiness", matched ? "PROBED" : "UNKNOWN");
        result.put("authentication", "REQUEST_ACCEPTED");
        Map<String, Object> capabilities = new LinkedHashMap<>();
        for (String candidate : OPERATIONS) capabilities.put(candidate, Map.of(
                "adapterSupport", selection.supports(candidate) ? "SUPPORTED" : "UNSUPPORTED",
                "modelSupport", matched && candidate.equals(requested) ? "PROBED"
                        : selection.supports(candidate) ? "UNKNOWN" : "NOT_APPLICABLE"));
        result.put("capabilities", capabilities);
        result.put("evidence", "One synthetic " + requested + " request for this exact provider/model; "
                + "readiness applies only to this operation. No guarantee for other models, operations or future requests. "
                + "PDF probes test rendered-page image understanding, not native PDF parsing.");
        return Map.copyOf(result);
    }

    /** Minimal 8-bit RGB PNG (IHDR, one zlib IDAT, IEND) that needs neither AWT nor ImageIO. */
    private static byte[] rgbPng(int width, int height, int[] pixels) throws IOException {
        ByteArrayOutputStream scanlines = new ByteArrayOutputStream();
        try (DeflaterOutputStream zlib = new DeflaterOutputStream(scanlines)) {
            byte[] row = new byte[1 + width * 3]; // row[0] stays 0: filter type None
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int pixel = pixels[y * width + x];
                    row[1 + x * 3] = (byte) (pixel >> 16);
                    row[2 + x * 3] = (byte) (pixel >> 8);
                    row[3 + x * 3] = (byte) pixel;
                }
                zlib.write(row);
            }
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        png.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        // Bit depth 8, color type 2 (RGB), deflate compression, adaptive filtering, no interlace.
        writePngChunk(png, "IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height)
                .put((byte) 8).put((byte) 2).put((byte) 0).put((byte) 0).put((byte) 0).array());
        writePngChunk(png, "IDAT", scanlines.toByteArray());
        writePngChunk(png, "IEND", new byte[0]);
        return png.toByteArray();
    }

    private static void writePngChunk(ByteArrayOutputStream png, String type, byte[] data) {
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(name);
        crc.update(data);
        png.writeBytes(ByteBuffer.allocate(12 + data.length).putInt(data.length).put(name).put(data)
                .putInt((int) crc.getValue()).array());
    }

    /** Native credentials are host-owned, including on the document-crawl entry point. */
    public static void rejectInlineCredentials(Object value) throws IOException {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (SECRET_KEYS.contains(key.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT)))
                    throw new IOException("CHAT_MODEL credentials belong in host chat configuration, not pipeline JSON");
                if (!"jsonSchema".equals(key)) rejectInlineCredentials(entry.getValue());
            }
        } else if (value instanceof Iterable<?> items) {
            for (Object item : items) rejectInlineCredentials(item);
        }
    }

    /** Cancellation acknowledgement is not proof that the native HTTP/auth worker has stopped. */
    public static boolean hasActiveRequest(Thread owner) {
        return owner != null && ACTIVE_REQUESTS.containsKey(owner);
    }

    private static String safeFailureDetail(String failureMessage) {
        if (failureMessage == null || failureMessage.isBlank()) return null;
        String lower = failureMessage.toLowerCase(Locale.ROOT);
        for (String sensitive : List.of("secret", "private source", "api_key", "apikey",
                "authorization", "bearer ", "password", "credential", "cookie", "token")) {
            if (lower.contains(sensitive)) return null;
        }
        String compact = failureMessage.replaceAll("[\\r\\n\\t]+", " ").strip();
        if (compact.length() > 600) compact = compact.substring(0, 600) + "...";
        return compact;
    }

    /**
     * Bounded, credential-safe diagnostic for a strict-schema failure: parser
     * reason, stream outcome signals, and a sanitized response prefix. Without these
     * the failure cannot be attributed to truncation, refusal, dropped streams, framing,
     * or malformed JSON.
     */
    private static String strictSchemaFailureDetail(
            DirectLlmClient.StreamResult response, IOException cause, String text) {
        StringBuilder detail = new StringBuilder(160);
        boolean hasEntry = false;
        if (cause != null) {
            detail.append("; parser=").append(cause.getClass().getSimpleName()).append(": ")
                    .append(safeFailureDetail(String.valueOf(cause.getMessage())));
            hasEntry = true;
        }
        if (response != null) {
            if (response.isTruncatedDetected() || response.failureKind == FailureKind.TRUNCATED) {
                detail.append(hasEntry ? ", " : "; ").append("truncated=finish_reason:length");
                hasEntry = true;
            }
            if (response.isRefusalDetected()) {
                detail.append(hasEntry ? ", " : "; ").append("refused=content_filter");
                hasEntry = true;
            }
            if (!response.isTerminalEventSeen()) {
                detail.append(hasEntry ? ", " : "; ").append("noTerminalStreamEvent=true");
                hasEntry = true;
            }
        }
        if (text != null && !text.isBlank()) {
            String safePrefix = safeFailureDetail(text);
            if (safePrefix != null && !safePrefix.isBlank()) {
                if (safePrefix.length() > 240) safePrefix = safePrefix.substring(0, 240) + "...";
                detail.append(hasEntry ? ", " : "; ").append("responsePrefix=\"").append(safePrefix).append('\"');
            }
        }
        return detail.toString();
    }

    private static Duration min(Duration left, Duration right) { return left.compareTo(right) <= 0 ? left : right; }
}
