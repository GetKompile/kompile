package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChatStatsSubagentCostTest {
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

    @Test
    void subagentCostsSumEveryRunAndNameUnpricedRunsPerAgentAndModel() throws Exception {
        ModelPriceCatalog catalog = catalog();
        Instant now = Instant.now();
        String project = "/work/alpha";
        List<TokenUsageJournal.Entry> entries = List.of(
                TokenUsageJournal.priced(new TokenUsageJournal.Entry(now, "sub-1", project, "explore", "test",
                        "fixture-m", 1000, 200, 0, 0, "chat-1", 0), catalog),
                TokenUsageJournal.priced(new TokenUsageJournal.Entry(now, "sub-2", project, "reviewer", "nobody",
                        "mystery", 10, 10, 0, 0, "chat-1", 0), catalog),
                // A chat's own request is never a subagent run, so it is not in the subagent cost.
                TokenUsageJournal.priced(new TokenUsageJournal.Entry(now, "chat-1", project, "chat", "test",
                        "fixture-m", 999, 999, 0, 0), catalog));

        ChatStatsCommand.SubagentCosts costs = ChatStatsCommand.SubagentCosts.of(entries,
                e -> "chat-1".equals(e.parentSessionId()));
        assertEquals(2, costs.total().requests());
        assertEquals(1, costs.total().priced());
        assertEquals(0.0018, costs.total().totalUsd(), 1e-9);
        assertEquals(2, costs.byAgentAndModel().size());

        List<String> lines = costs.lines();
        assertTrue(lines.get(0).startsWith("Cost:"), lines.toString());
        assertTrue(lines.get(0).contains("$0.0018") && lines.get(0).contains("1 unpriced, excluded"), lines.toString());
        assertTrue(lines.stream().anyMatch(line -> line.contains("explore / fixture-m") && line.contains("$0.0018")),
                lines.toString());
        assertTrue(lines.stream().anyMatch(line -> line.contains("reviewer / mystery") && line.contains("unpriced")),
                lines.toString());
    }

    @Test
    void anAllUnpricedSubagentSetSaysUnpricedNotZero() {
        Instant now = Instant.now();
        List<TokenUsageJournal.Entry> entries = List.of(new TokenUsageJournal.Entry(now, "sub-3", "/work/alpha",
                "reviewer", "nobody", "mystery", 10, 10, 0, 0, "chat-1", 0));
        ChatStatsCommand.SubagentCosts costs = ChatStatsCommand.SubagentCosts.of(entries, e -> true);
        assertEquals("Cost:        unpriced (no request matched a price rule; never $0)", costs.lines().get(0));
    }
}
