/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

/**
 * Runtime descriptor for a direct Kompile Chat provider.
 *
 * <p>The descriptor owns connection/authentication metadata and the model
 * discovery strategy for that provider. Model ids and thinking variants are
 * never maintained as an application-wide catalog.</p>
 */
public interface ChatProvider {
    String id();

    String displayName();

    default String defaultBaseUrl() {
        return null;
    }

    default String environmentVariable() {
        return null;
    }

    default boolean supportsApiKey() {
        return true;
    }

    /** Label shown when this provider's API-key credential has a vendor-specific meaning. */
    default String apiKeyAuthLabel() {
        return "API key";
    }

    /**
     * Returns the provider-owned model discovery implementation.
     *
     * <p>The default keeps existing third-party descriptors source-compatible
     * while the built-in providers migrate to explicit strategies.</p>
     */
    default ModelDiscovery.Strategy modelDiscoveryStrategy() {
        return ModelDiscoveryHttp::legacy;
    }

    /**
     * Whether discovery needs an HTTP base URL and request credentials.
     * Native provider runtimes override this so a provider switch cannot route
     * their catalog request through another provider's endpoint.
     */
    default boolean modelDiscoveryRequiresBaseUrl() {
        return true;
    }

    /**
     * Resolves thinking controls from the selected model's live metadata, then
     * from that provider's explicitly sourced documented fallback resource.
     */
    default ThinkingCapabilityProvider thinkingCapabilityProvider() {
        return ProviderThinkingCapabilities.forProvider(id());
    }

    /**
     * Context management advertised by this provider. Model-aware gateways may
     * refine this at route resolution time; the default preserves source and
     * binary compatibility for third-party ServiceLoader descriptors.
     */
    default ProviderCompactionCapabilities compactionCapabilities() {
        return ProviderCompactionCapabilities.forProvider(id());
    }

    /** Documented fast-mode eligibility; independent of reasoning effort. */
    default ProviderFastModeCapabilities fastModeCapabilities() {
        return ProviderFastModeCapabilities.forProvider(id());
    }

    /** Prompt-prefix caching, usage, affinity, and retention behavior. */
    default ProviderPromptCacheCapabilities promptCacheCapabilities() {
        return ProviderPromptCacheCapabilities.forProvider(id());
    }

    /** Connection, stream-idle and retry limits owned by this provider. */
    default ProviderConnectivityPolicy connectivityPolicy() {
        return ProviderConnectivityPolicy.forProvider(id());
    }

    default boolean localOnly() {
        return false;
    }

    /**
     * The vendor this provider is a route of. A route of another vendor (Gemini's Code Assist
     * loop) is reached through that vendor's authentication methods, never listed as a vendor.
     */
    default String vendorId() {
        return id();
    }
}

abstract class StaticChatProvider implements ChatProvider {
    private final String id;
    private final String displayName;
    private final String defaultBaseUrl;
    private final String environmentVariable;

    StaticChatProvider(String id, String displayName, String defaultBaseUrl,
                       String environmentVariable) {
        this.id = id;
        this.displayName = displayName;
        this.defaultBaseUrl = defaultBaseUrl;
        this.environmentVariable = environmentVariable;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String displayName() {
        return displayName;
    }

    @Override
    public String defaultBaseUrl() {
        return defaultBaseUrl;
    }

    @Override
    public String environmentVariable() {
        return environmentVariable;
    }

}

/**
 * The descriptor of OpenAI's ChatGPT-login route ({@code openai} + {@code oauth}), keyed by
 * {@link ChatConfig#OPENAI_SUBSCRIPTION_ROUTE}. Never listed as a provider of its own.
 */
final class OpenAiCodexChatProvider extends StaticChatProvider {
    OpenAiCodexChatProvider() {
        super(ChatConfig.OPENAI_SUBSCRIPTION_ROUTE, "OpenAI (ChatGPT login)", "https://chatgpt.com/backend-api", null);
    }

    @Override
    public boolean supportsApiKey() {
        return false;
    }

    @Override
    public ModelDiscovery.Strategy modelDiscoveryStrategy() {
        return ProviderModelDiscoveryStrategies.openAiCodex();
    }

    @Override
    public boolean modelDiscoveryRequiresBaseUrl() {
        return false;
    }

}

final class KompileLocalChatProvider extends StaticChatProvider {
    KompileLocalChatProvider() {
        super("kompile-local", "Kompile local model", null, null);
    }

    @Override
    public boolean localOnly() {
        return true;
    }

    @Override
    public boolean supportsApiKey() {
        return false;
    }

    @Override
    public ModelDiscovery.Strategy modelDiscoveryStrategy() {
        return ProviderModelDiscoveryStrategies.kompileLocal();
    }

    @Override
    public boolean modelDiscoveryRequiresBaseUrl() {
        return false;
    }
}

final class KompilePeerChatProvider extends StaticChatProvider {
    KompilePeerChatProvider() {
        super("kompile-peer", "Kompile peer model / provider", null, null);
    }

    @Override
    public boolean localOnly() {
        return true;
    }

    @Override
    public boolean supportsApiKey() {
        return false;
    }

    @Override
    public ModelDiscovery.Strategy modelDiscoveryStrategy() {
        return ProviderModelDiscoveryStrategies.kompilePeer();
    }

    @Override
    public boolean modelDiscoveryRequiresBaseUrl() {
        return false;
    }
}

/**
 * Dynamic provider descriptor representing a remote/subscription provider or subagent harness
 * hosted on a paired mTLS peer (e.g. {@code peer:macbook/anthropic:oauth} or {@code peer:macbook/subagent}).
 */
final class PeerScopedChatProvider extends StaticChatProvider {
    private final ai.kompile.cli.main.sync.PeerModelClient.PeerVendorRef ref;

    PeerScopedChatProvider(ai.kompile.cli.main.sync.PeerModelClient.PeerVendorRef ref) {
        super(ref.vendorId(), buildDisplayName(ref), null, null);
        this.ref = ref;
    }

    private static String buildDisplayName(ai.kompile.cli.main.sync.PeerModelClient.PeerVendorRef ref) {
        if (ref.subagent()) {
            return "Subagents (peer: " + ref.peerName() + ")";
        }
        String baseLabel = ChatProviderRegistry.label(ref.remoteProvider());
        String authSuffix = ref.remoteAuthMethod() != null && !ref.remoteAuthMethod().isBlank()
                ? ref.remoteAuthMethod() + " · " : "";
        return baseLabel + " (" + authSuffix + "peer: " + ref.peerName() + ")";
    }

    @Override
    public boolean localOnly() {
        return false;
    }

    @Override
    public boolean supportsApiKey() {
        return false;
    }

    @Override
    public ModelDiscovery.Strategy modelDiscoveryStrategy() {
        return ProviderModelDiscoveryStrategies.peerScoped(ref);
    }

    @Override
    public boolean modelDiscoveryRequiresBaseUrl() {
        return false;
    }
}

final class BrowserWebGpuChatProvider extends StaticChatProvider {
    BrowserWebGpuChatProvider() {
        super("browser-webgpu", "Browser WebGPU", null, null);
    }

    @Override
    public boolean localOnly() {
        return true;
    }

    @Override
    public boolean supportsApiKey() {
        return false;
    }

    @Override
    public ModelDiscovery.Strategy modelDiscoveryStrategy() {
        return ProviderModelDiscoveryStrategies.browserWebGpu();
    }

    @Override
    public boolean modelDiscoveryRequiresBaseUrl() {
        return false;
    }
}
