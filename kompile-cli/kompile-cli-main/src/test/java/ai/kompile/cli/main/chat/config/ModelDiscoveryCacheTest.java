package ai.kompile.cli.main.chat.config;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelDiscoveryCacheTest {

    @Test
    void freshEntriesExpireWithoutAStaleFallbackTier() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        ModelDiscoveryCache cache = new ModelDiscoveryCache(
                clock, Duration.ofMinutes(5));
        ModelDiscovery.Result result = ModelDiscovery.Result.success(
                List.of(new LiveModelDiscovery.Model("provider/model", List.of())),
                List.of("https://example.test/models"));

        cache.put("Provider", "https://example.test/v1/", result);
        assertEquals(1, cache.size());
        assertTrue(cache.fresh("provider", "https://example.test/v1").isPresent());

        clock.advance(Duration.ofMinutes(10));
        assertFalse(cache.fresh("provider", "https://example.test/v1").isPresent());
    }

    @Test
    void emptyOrFailedResultsAreNeverCached() {
        ModelDiscoveryCache cache = new ModelDiscoveryCache();
        cache.put("provider", "https://example.test", ModelDiscovery.Result.success(
                List.of(), List.of("https://example.test/models")));
        cache.put("provider", "https://example.test", ModelDiscovery.Result.failure(
                ModelDiscovery.Status.UNAVAILABLE, "offline", List.of()));
        assertEquals(0, cache.size());
    }

    @Test
    void credentialsDoNotShareModelLists() {
        ModelDiscoveryCache cache = new ModelDiscoveryCache();
        ModelDiscovery.Result result = ModelDiscovery.Result.success(
                List.of(new LiveModelDiscovery.Model("provider/model", List.of())),
                List.of("https://example.test/models"));

        cache.put("provider", "https://example.test", "account-a", result);
        assertTrue(cache.fresh("provider", "https://example.test", "account-a").isPresent());
        assertFalse(cache.fresh("provider", "https://example.test", "account-b").isPresent());
    }

    @Test
    void removingOneIdentityDoesNotEvictAnother() {
        ModelDiscoveryCache cache = new ModelDiscoveryCache();
        ModelDiscovery.Result result = ModelDiscovery.Result.success(
                List.of(new LiveModelDiscovery.Model("provider/model", List.of())),
                List.of("https://example.test/models"));
        cache.put("provider", "https://example.test", "account-a", result);
        cache.put("provider", "https://example.test", "account-b", result);

        cache.remove("provider", "https://example.test", "account-a");

        assertFalse(cache.fresh("provider", "https://example.test", "account-a").isPresent());
        assertTrue(cache.fresh("provider", "https://example.test", "account-b").isPresent());
    }

    @Test
    void cacheSizeIsBounded() {
        ModelDiscoveryCache cache = new ModelDiscoveryCache();
        ModelDiscovery.Result result = ModelDiscovery.Result.success(
                List.of(new LiveModelDiscovery.Model("provider/model", List.of())),
                List.of("https://example.test/models"));

        for (int i = 0; i < 129; i++) {
            cache.put("provider-" + i, "https://example.test", result);
        }
        assertEquals(128, cache.size());
    }

    @Test
    void diskBackedCachePersistsAcrossInstancesAndExpires(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        java.nio.file.Path file = dir.resolve("model-discovery-cache.json");
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        ModelDiscoveryCache writer = ModelDiscoveryCache.diskBacked(clock, Duration.ofMinutes(5), file);
        LiveModelDiscovery.Model model = new LiveModelDiscovery.Model(
                "gemini-4-neon-high",
                List.of("gemini-4-neon-high"),
                java.util.Map.of("gemini-4-neon-high", "Gemini Neon (High)"),
                "gemini-4-neon-high",
                false,
                "agy:acp",
                1_000_000,
                65_536);
        writer.put("gemini", "native:agy", "own-login",
                ModelDiscovery.Result.success(List.of(model), List.of("native:agy")));

        ModelDiscoveryCache reader = ModelDiscoveryCache.diskBacked(clock, Duration.ofMinutes(5), file);
        var loaded = reader.fresh("gemini", "native:agy", "own-login");
        assertTrue(loaded.isPresent());
        assertEquals(1, loaded.get().models().size());
        LiveModelDiscovery.Model restored = loaded.get().models().get(0);
        assertEquals("gemini-4-neon-high", restored.id());
        assertEquals(List.of("gemini-4-neon-high"), restored.variants());
        assertEquals("Gemini Neon (High)", restored.variantLabels().get("gemini-4-neon-high"));
        assertEquals(1_000_000, restored.contextWindow());
        assertEquals(65_536, restored.maxOutputTokens());

        clock.advance(Duration.ofMinutes(6));
        assertFalse(reader.fresh("gemini", "native:agy", "own-login").isPresent());

        reader.clear();
        assertFalse(java.nio.file.Files.exists(file));
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant current) {
            this.current = current;
        }

        private void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
