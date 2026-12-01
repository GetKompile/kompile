package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog.RuleView;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class UsagePricesCommandTest {
    @TempDir Path temp;

    private ModelPriceCatalog withUserTable() throws Exception {
        Path prices = temp.resolve("model-prices.json");
        Files.writeString(prices, """
                {"schemaVersion": 1, "version": "test-2026", "rules": [
                  {"provider": "test", "model": "fixture-*", "input": 1, "cacheWrite5m": 2,
                   "cacheWrite1h": 3, "cacheRead": 0.5, "output": 4}
                ]}
                """);
        return ModelPriceCatalog.withOverride(prices);
    }

    @Test
    void rulesListUserRulesBeforeShippedOnesInMatchOrder() throws Exception {
        ModelPriceCatalog catalog = withUserTable();
        List<RuleView> rules = catalog.rules();
        assertFalse(rules.isEmpty());
        assertEquals("user", rules.get(0).source(), "the user's rule is tried first");
        assertEquals("fixture-*", rules.get(0).model());
        int firstShipped = -1;
        for (int i = 0; i < rules.size(); i++) {
            if ("shipped".equals(rules.get(i).source())) {
                firstShipped = i;
                break;
            }
        }
        assertTrue(firstShipped > 0, "shipped rules follow the user's");
        for (int i = firstShipped; i < rules.size(); i++) {
            assertEquals("shipped", rules.get(i).source(), "no user rule after a shipped one");
        }
    }

    @Test
    void theTableNamesItsVersionTheOverrideFileAndTheCacheWriteLifetimePerSource() throws Exception {
        ModelPriceCatalog catalog = withUserTable();
        String text = UsagePricesCommand.render(catalog, catalog.rules(), temp.resolve("model-prices.json"));
        assertTrue(text.contains("Model price table · version test-2026"), text);
        assertTrue(text.contains("User overrides: " + temp.resolve("model-prices.json")), text);
        assertTrue(text.contains("import:claude-code"), text);
        assertTrue(text.contains("any other source"), text);
        assertTrue(text.contains("Rates are USD per million tokens"), text);
    }

    @Test
    void checkNamesTheFirstRuleThatMatchesAProviderAndModel() throws Exception {
        ModelPriceCatalog catalog = withUserTable();
        String user = UsagePricesCommand.check(catalog, catalog.rules(), "test", "fixture-m");
        assertTrue(user.contains("Matched the user rule for test / fixture-m"), user);
        assertTrue(user.contains("cache write 5m 2"), user);

        ModelPriceCatalog shippedOnly = ModelPriceCatalog.withOverride(temp.resolve("absent.json"));
        String shipped = UsagePricesCommand.check(shippedOnly, shippedOnly.rules(), "anthropic", "claude-haiku-5-5");
        assertTrue(shipped.contains("Matched the shipped rule for anthropic / claude-haiku-5-5"), shipped);
        assertTrue(shipped.contains("*haiku*"), shipped);
    }

    @Test
    void checkSaysWhenNoRuleMatchesInsteadOfPricingAtZero() throws Exception {
        ModelPriceCatalog catalog = withUserTable();
        String none = UsagePricesCommand.check(catalog, catalog.rules(), "nobody", "mystery");
        assertTrue(none.contains("No rule matches nobody / mystery"), none);
        assertTrue(none.contains("never $0"), none);
    }

    @Test
    void globMatchingIsCaseInsensitiveAndWholeValue() {
        assertTrue(UsagePricesCommand.matches("*opus*", "Claude-Opus-5-5"));
        assertTrue(UsagePricesCommand.matches("fixture-?", "fixture-m"));
        assertFalse(UsagePricesCommand.matches("fixture-?", "fixture-mm"));
        assertFalse(UsagePricesCommand.matches("*", ""), "an empty model matches no rule, as in the catalog");
    }
}
