package ai.kompile.cli.main.chat.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelPriceCatalogTest {

    @TempDir
    Path dir;

    private ModelPriceCatalog shippedOnly() {
        return ModelPriceCatalog.withOverride(dir.resolve("absent.json"));
    }

    @Test
    void aHaikuWorkersStartupRequestCostsWhatItsOneHourCacheWriteBills() {
        // 2026-11-21 live worker, request 1: 2 input, 21,098 written to the 1-hour cache, 467 output.
        ModelPriceCatalog.Cost cost = shippedOnly().price("anthropic", "haiku", "claude-code",
                2, 467, 0, 0, 21_098, 0).orElseThrow();
        assertEquals(0.0044533, cost.totalUsd(), 1e-9);
        assertEquals(0.0042196, cost.cacheWriteUsd(), 1e-9);
        assertFalse(cost.ttlAssumed());
        assertFalse(cost.longContext());
    }

    @Test
    void anOpusOrchestratorRequestIsMostlyItsCarriedContextReRead() {
        ModelPriceCatalog.Cost cost = shippedOnly().price("anthropic", "claude-opus-5-5", "otel:claude-code",
                2, 1_621, 462_220, 0, 2_500, 0).orElseThrow();
        assertEquals(0.144872, cost.totalUsd(), 1e-9);
        assertEquals(0.092444, cost.cacheReadUsd(), 1e-9);
        assertEquals("2026-11-22", cost.priceVersion());
    }

    @Test
    void claudeCodeRouteNamesArePricedAtAnthropicsRatesAndImportedLogsAssumeTheOneHourCache() {
        ModelPriceCatalog catalog = shippedOnly();
        double anthropic = catalog.price("anthropic", "haiku", "claude-code", 2, 467, 0, 0, 21_098, 0)
                .orElseThrow().totalUsd();
        for (String route : new String[] {"claude", "claude-cli", "Claude-Code"}) {
            assertEquals(anthropic, catalog.price(route, "haiku", "claude-code", 2, 467, 0, 0, 21_098, 0)
                    .orElseThrow().totalUsd(), 1e-12, route);
        }
        assertEquals("1h", catalog.defaultCacheWriteTtl("import:claude-code"));
    }

    @Test
    void haikuPromptsOverOneHundredThousandTokensPayTheLongContextRates() {
        ModelPriceCatalog.Cost cost = shippedOnly().price("anthropic", "claude-haiku-5-5", "kompile",
                5, 0, 120_000, 0, 0, 0).orElseThrow();
        assertTrue(cost.longContext());
        assertEquals(0.0060025, cost.totalUsd(), 1e-9);
    }

    @Test
    void aWriteWithoutItsLifetimeIsPricedAtTheSourcesDefaultAndMarkedAssumed() {
        ModelPriceCatalog catalog = shippedOnly();
        ModelPriceCatalog.Cost claudeCode = catalog.price("anthropic", "opus", "claude-code",
                0, 0, 0, 0, 0, 1_000).orElseThrow();
        ModelPriceCatalog.Cost api = catalog.price("anthropic", "opus", "kompile",
                0, 0, 0, 0, 0, 1_000).orElseThrow();
        assertEquals(0.008, claudeCode.totalUsd(), 1e-12);
        assertEquals(0.005, api.totalUsd(), 1e-12);
        assertTrue(claudeCode.ttlAssumed());
        assertEquals("1h", catalog.defaultCacheWriteTtl("otel:claude-code"));
    }

    @Test
    void anOlderModelMatchesItsOwnRuleBeforeTheBareAlias() {
        ModelPriceCatalog catalog = shippedOnly();
        assertEquals(1.0, catalog.rates("anthropic", "claude-haiku-4-5").orElseThrow().input());
        assertEquals(0.10, catalog.rates("anthropic", "haiku").orElseThrow().input());
        assertEquals(5.0, catalog.rates("anthropic", "claude-opus-5").orElseThrow().input());
        assertEquals(15.0, catalog.rates("anthropic", "claude-opus-4-1").orElseThrow().input());
        assertEquals(0.10, catalog.rates("anthropic", "claude-sonnet-5-5").orElseThrow().cacheRead());
    }

    @Test
    void otherVendorsArePricedAtTheirOwnRatesWithoutAnthropicsCacheMultipliers() {
        ModelPriceCatalog catalog = shippedOnly();
        // Z.AI GLM-5.3: $1.40 in, $0.26 cached, $4.40 out; no write surcharge, so a write bills as input.
        ModelPriceCatalog.Cost glm = catalog.price("zai", "glm-5.3", "kompile",
                1_000_000, 1_000_000, 1_000_000, 1_000_000, 0, 0).orElseThrow();
        assertEquals(1.4 + 0.26 + 4.4 + 1.4, glm.totalUsd(), 1e-9);
        // The longer id matches its own rule, not the shorter one it ends like.
        assertEquals(0.15, catalog.rates("zai", "glm-5.3-flash").orElseThrow().input(), 1e-12);
        // Gemini 2.5 Pro over 200k prompt tokens pays its long-context rates; a models/ prefix still matches.
        ModelPriceCatalog.Cost gemini = catalog.price("gemini", "models/gemini-2.5-pro", "kompile",
                250_000, 1_000, 0, 0, 0, 0).orElseThrow();
        assertTrue(gemini.longContext());
        assertEquals(0.625 + 0.015, gemini.totalUsd(), 1e-9);
        for (String[] route : new String[][] {{"deepseek", "deepseek-v4-pro"}, {"xai", "grok-4.7"},
                {"qwen", "qwen3.7-max"}, {"together", "moonshotai/kimi-k3"}, {"groq", "openai/gpt-oss-20b"},
                {"fireworks", "accounts/fireworks/models/glm-5p3"}, {"openai", "gpt-6.2-sol"}}) {
            assertTrue(catalog.rates(route[0], route[1]).isPresent(), route[0] + " " + route[1]);
        }
        // A vendor's rule never prices another vendor's route.
        assertTrue(catalog.rates("openrouter", "glm-5.3").isEmpty());
    }

    @Test
    void aRouteNoRuleMatchesIsUnpricedNotFree() {
        ModelPriceCatalog catalog = shippedOnly();
        assertTrue(catalog.price("openai", "gpt-6.1", "kompile", 1000, 100, 0, 0, 0, 0).isEmpty());
        assertTrue(catalog.price("anthropic", null, "kompile", 1000, 100, 0, 0, 0, 0).isEmpty());
    }

    @Test
    void theUsersFileIsTriedFirstAndMayOmitCacheRates() throws Exception {
        Path file = dir.resolve("model-prices.json");
        Files.writeString(file, """
                {"schemaVersion": 1, "version": "mine-1",
                 "rules": [
                   {"provider": "openai", "model": "gpt-6*", "input": 1, "output": 4},
                   {"provider": "anthropic", "model": "*haiku*", "input": 0.2, "output": 1}
                 ]}
                """);
        ModelPriceCatalog catalog = ModelPriceCatalog.withOverride(file);
        ModelPriceCatalog.Cost gpt = catalog.price("openai", "gpt-6.1", "kompile",
                1_000_000, 0, 1_000_000, 0, 0, 0).orElseThrow();
        // input $1 + cache read at the standard 0.1x of input
        assertEquals(1.1, gpt.totalUsd(), 1e-9);
        assertEquals("mine-1", gpt.priceVersion());
        assertEquals(0.2, catalog.rates("anthropic", "haiku").orElseThrow().input());
        // shipped rules still apply to what the user's file does not cover
        assertEquals(4.0, catalog.rates("anthropic", "opus").orElseThrow().input());
    }

    @Test
    void aMalformedUsersFileFallsBackToTheShippedPrices() throws Exception {
        Path file = dir.resolve("model-prices.json");
        Files.writeString(file, "{not json");
        assertEquals(4.0, ModelPriceCatalog.withOverride(file).rates("anthropic", "opus").orElseThrow().input());
    }
}
