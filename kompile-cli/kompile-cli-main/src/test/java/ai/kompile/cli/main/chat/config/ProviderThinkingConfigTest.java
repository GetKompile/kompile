package ai.kompile.cli.main.chat.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderThinkingConfigTest {
    private static final List<String> PROVIDERS = List.of(
            "openai",
            "openai-codex",
            "anthropic",
            "gemini",
            "openrouter",
            "xai",
            "github-copilot",
            "radius",
            "deepseek",
            "groq",
            "kompile-local",
            "opencode",
            "custom");

    @AfterEach
    void clearCache() {
        ProviderThinkingConfig.clearCacheForTests();
    }

    @Test
    void everySelectableProviderHasAnExplicitlySourcedResource() {
        for (String provider : PROVIDERS) {
            ProviderThinkingConfig.Config config =
                    ProviderThinkingConfig.load(provider).orElseThrow();
            assertEquals(provider, config.provider());
            assertEquals(ProviderThinkingConfig.DOCUMENTED_FALLBACK,
                    config.metadataSource());
            assertTrue(config.resourcePath().endsWith("/" + provider + ".json"));
            assertTrue(config.source().url().startsWith("https://")
                    || config.source().url().startsWith("repo:"));
            assertTrue(config.source().notice().contains(
                    ProviderThinkingConfig.DOCUMENTED_FALLBACK));
            assertEquals("2026-08-20", config.source().verifiedAt());
        }
    }

    @Test
    void documentedFallbackStopsAtMaxAndMigratesLegacyWireValues() {
        ThinkingCapabilityProvider.ThinkingCapabilities codex =
                ProviderThinkingConfig.forProvider("openai-codex").resolve(
                        new LiveModelDiscovery.Model("gpt-5.6-terra", List.of()));

        assertEquals(ThinkingCapabilityProvider.Source.DOCUMENTED_FALLBACK, codex.source());
        assertEquals(List.of("low", "medium", "high", "xhigh", "max"),
                codex.options().stream().map(ThinkingCapabilityProvider.Option::value).toList());
        assertEquals("medium", codex.defaultValue());
        assertEquals("max", ProviderThinkingConfig.wireValue("openai-codex", "ultra"));
        assertEquals("max", ProviderThinkingConfig.wireValue("openai-codex", "max"));

        ThinkingCapabilityProvider.ThinkingCapabilities astra =
                ProviderThinkingConfig.forProvider("openai-codex").resolve(
                        new LiveModelDiscovery.Model("gpt-6-astra", List.of()));
        assertEquals(List.of("low", "medium", "high", "xhigh", "max"),
                astra.options().stream()
                        .map(ThinkingCapabilityProvider.Option::value).toList());
        assertEquals("medium", astra.defaultValue());

        ThinkingCapabilityProvider.ThinkingCapabilities apiAstra =
                ProviderThinkingConfig.forProvider("openai").resolve(
                        new LiveModelDiscovery.Model("gpt-6-astra", List.of()));
        assertEquals(List.of("low", "medium", "high", "xhigh", "max"),
                apiAstra.options().stream()
                        .map(ThinkingCapabilityProvider.Option::value).toList());

        ThinkingCapabilityProvider.ThinkingCapabilities copilot =
                ProviderThinkingConfig.forProvider("github-copilot").resolve(
                        new LiveModelDiscovery.Model("gpt-5.6-sol", List.of()));
        assertEquals(List.of("low", "medium", "high", "xhigh", "max"),
                copilot.options().stream()
                        .map(ThinkingCapabilityProvider.Option::value).toList());
        assertEquals("max", ProviderThinkingConfig.wireValue("github-copilot", "ultra"));
        assertTrue(codex.sourceIndicator().contains("DOCUMENTED FALLBACK"));
        assertTrue(codex.sourceIndicator().contains("openai-codex.json"));
        assertTrue(codex.sourceIndicator().contains("developers.openai.com/codex/app-server"));
        String pickerIndicator = SetupWizard.thinkingOptions(
                "openai-codex", "gpt-5.6-terra").get(0).label();
        assertTrue(pickerIndicator.contains("DOCUMENTED FALLBACK"));
        assertTrue(pickerIndicator.contains("openai-codex.json"));
        assertTrue(pickerIndicator.contains("developers.openai.com/codex/app-server"));

        ThinkingCapabilityProvider.ThinkingCapabilities xai =
                ProviderThinkingConfig.forProvider("xai").resolve(
                        new LiveModelDiscovery.Model("grok-4.6", List.of()));
        assertEquals(List.of("low", "medium", "high", "xhigh"),
                xai.options().stream().map(ThinkingCapabilityProvider.Option::value).toList());
        assertEquals("high", xai.defaultValue());
        assertTrue(xai.mandatory());

        ThinkingCapabilityProvider.ThinkingCapabilities groq =
                ProviderThinkingConfig.forProvider("groq").resolve(
                        new LiveModelDiscovery.Model("openai/gpt-oss-120b", List.of()));
        assertEquals(List.of("low", "medium", "high"),
                groq.options().stream().map(ThinkingCapabilityProvider.Option::value).toList());
    }

    @Test
    void liveProviderMetadataAlwaysWinsOverTheDocumentedFallback() {
        LiveModelDiscovery.Model live = new LiveModelDiscovery.Model(
                "gpt-5.6",
                List.of("wire-low", "wire-high"),
                Map.of("wire-low", "Provider low", "wire-high", "Provider high"),
                "wire-high",
                false,
                "live:test-provider");

        ThinkingCapabilityProvider.ThinkingCapabilities capabilities =
                ChatProviderRegistry.find("openai")
                        .thinkingCapabilityProvider().resolve(live);

        assertEquals(ThinkingCapabilityProvider.Source.LIVE_PROVIDER, capabilities.source());
        assertEquals(List.of("wire-low", "wire-high"),
                capabilities.options().stream()
                        .map(ThinkingCapabilityProvider.Option::value).toList());
        assertEquals("wire-high", capabilities.defaultValue());
        assertFalse(capabilities.documentedFallback());
    }

    @Test
    void parsesAnthropicAndOpenRouterNativeCapabilityShapes() {
        LiveModelDiscovery.Model anthropic = LiveModelDiscovery.parseHttpModels("""
                {"data":[{"id":"claude-live","capabilities":{"effort":{
                  "supported":true,
                  "low":{"supported":true},
                  "medium":{"supported":true},
                  "high":{"supported":true},
                  "xhigh":{"supported":false},
                  "max":{"supported":true}
                }}}]}
                """, "anthropic").get(0);
        assertEquals(List.of("low", "medium", "high", "max"), anthropic.variants());

        LiveModelDiscovery.Model openRouter = LiveModelDiscovery.parseHttpModels("""
                {"data":[{"id":"router-live","reasoning":{
                  "supported_efforts":["high","medium","low","minimal"],
                  "default_effort":"medium",
                  "mandatory":true
                }}]}
                """, "openrouter").get(0);
        assertEquals(List.of("high", "medium", "low", "minimal"), openRouter.variants());
        assertEquals("medium", openRouter.defaultVariant());
        assertTrue(openRouter.reasoningMandatory());
    }

    @Test
    void unmatchedModelsRemainFreeOfAThinkingSelector() {
        assertFalse(ProviderThinkingConfig.forProvider("openai").resolve(
                new LiveModelDiscovery.Model("gpt-4o", List.of())).supported());
        assertFalse(ProviderThinkingConfig.forProvider("anthropic").resolve(
                new LiveModelDiscovery.Model("unknown-claude", List.of())).supported());
        assertTrue(SetupWizard.thinkingOptions("openai", "gpt-4o").isEmpty());
    }

    @Test
    void zaiModalitiesComeFromTheDocumentedProfiles() {
        // GLM-5.3-flash family is the vision-capable line (chat-completion
        // OpenAPI, verified 2026-11-20); plain glm-5.3 and older families are
        // text-only.
        assertEquals(Set.of("text", "image"),
                ProviderThinkingConfig.modalities("zai", "glm-5.3-flash"));
        assertEquals(Set.of("text", "image"),
                ProviderThinkingConfig.modalities("zai", "glm-5.3-flashx-legal"));
        assertEquals(Set.of("text"),
                ProviderThinkingConfig.modalities("zai", "glm-5.3"));
        assertEquals(Set.of("text"),
                ProviderThinkingConfig.modalities("zai", "glm-5.2"));
        // No match is UNKNOWN, never a negative: empty keeps send-and-see.
        assertTrue(ProviderThinkingConfig.modalities("zai", "glm-9.9").isEmpty());
        assertTrue(ProviderThinkingConfig.modalities("no-such-provider", "glm-5.3").isEmpty());
    }
}
