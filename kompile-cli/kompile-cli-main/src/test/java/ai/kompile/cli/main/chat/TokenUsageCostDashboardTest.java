package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** The token dashboards ({@code /dashboard-tokens}, {@code /dashboard-timeline tokens}) show dollars beside tokens. */
class TokenUsageCostDashboardTest {
    @TempDir Path root;

    private ModelPriceCatalog catalog() throws Exception {
        Path prices = root.resolve("model-prices.json");
        Files.writeString(prices, """
                {"schemaVersion": 1, "version": "test-2026", "rules": [
                  {"provider": "test", "model": "fixture-*", "input": 1, "cacheWrite5m": 2,
                   "cacheWrite1h": 3, "cacheRead": 0.5, "output": 4}
                ]}
                """);
        return ModelPriceCatalog.withOverride(prices);
    }

    /** One priced chat request (1,000 in + 200 out = $0.0018) and one on a model no rule prices. */
    private TokenUsageJournal.Scan scan(String project, Instant now, ModelPriceCatalog catalog) {
        List<TokenUsageJournal.Entry> entries = List.of(
                TokenUsageJournal.priced(new TokenUsageJournal.Entry(now.minusSeconds(300), "chat-1", project,
                        "coder", "test", "fixture-m", 1000, 200, 0, 0), catalog),
                TokenUsageJournal.priced(new TokenUsageJournal.Entry(now.minusSeconds(200), "chat-2", project,
                        "coder", "nobody", "mystery", 10, 10, 0, 0), catalog));
        return new TokenUsageJournal.Scan(entries, 2, 0, 0);
    }

    @Test
    void projectTotalsShowDollarsByComponentAndNameUnpricedRequests() throws Exception {
        Instant now = Instant.now();
        String project = root.resolve("project").toString();
        String totals = TokenUsageTimelineReport.projectTotals(scan(project, now, catalog()), project,
                now.minus(Duration.ofHours(1)), now, ZoneOffset.UTC);
        assertTrue(totals.contains("2 requests across 2 chats"), totals);
        assertTrue(totals.contains("Cost $0.0018 · uncached input $0.0010"), totals);
        assertTrue(totals.contains("1 unpriced, excluded"), totals);
        assertTrue(totals.contains("fixture-m") && totals.contains("$0.0018 ("), totals);
        assertTrue(totals.contains("mystery") && totals.contains("unpriced"), totals);
    }

    @Test
    void timelineShowsADollarColumnPerModelAndAFootnoteForUnpricedRequests() throws Exception {
        Instant now = Instant.now();
        String project = root.resolve("project").toString();
        String timeline = TokenUsageTimelineReport.render(scan(project, now, catalog()), project,
                now.minus(Duration.ofHours(1)), now, ZoneOffset.UTC);
        assertTrue(timeline.contains("Cost $0.0018"), timeline);
        assertTrue(timeline.lines().anyMatch(line -> line.contains("COST") && line.contains("SHARE")), timeline);
        assertTrue(timeline.contains("* 1 unpriced request(s) excluded from $"), timeline);
        assertTrue(timeline.lines().anyMatch(line -> line.startsWith("  fixture-m") && line.contains("$0.0018")), timeline);
        assertTrue(timeline.lines().anyMatch(line -> line.startsWith("  mystery") && line.contains("unpriced")), timeline);
        // The existing per-model shape is unchanged: model, provider, REQ, CHATS, then the token columns.
        assertTrue(Pattern.compile("fixture-m\\s+test\\s+1\\s+1\\s").matcher(timeline).find(), timeline);
    }

    @Test
    void anAllUnpricedWindowSaysSoRatherThanShowingZeroDollars() throws Exception {
        Instant now = Instant.now();
        String project = root.resolve("project").toString();
        List<TokenUsageJournal.Entry> unpriced = List.of(new TokenUsageJournal.Entry(now.minusSeconds(60), "chat-9",
                project, "coder", "nobody", "mystery", 10, 10, 0, 0));
        String totals = TokenUsageTimelineReport.projectTotals(new TokenUsageJournal.Scan(unpriced, 1, 0, 0), project,
                now.minus(Duration.ofHours(1)), now, ZoneOffset.UTC);
        assertTrue(totals.contains("Cost unpriced: no request matched a price rule"), totals);
        assertFalse(totals.contains("Cost $"), totals);
    }
}
