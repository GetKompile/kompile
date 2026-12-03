package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TokenUsageJournalCostTest {

    @TempDir
    Path root;

    private ModelPriceCatalog catalog() {
        return ModelPriceCatalog.withOverride(root.resolve("no-user-prices.json"));
    }

    @Test
    void everyEntryIsPricedWhenWrittenAndReadsBackWithItsCostSplit() throws Exception {
        Path conversations = root.resolve("conversations");
        Path journal = TokenUsageJournal.pathFor(conversations, "s1");
        Instant now = Instant.now();
        TokenUsageJournal.append(journal, new TokenUsageJournal.Entry(now, "s1", "/p", "worker", "anthropic",
                "haiku", 2, 467, 0, 21_098, "parent", 0,
                TokenUsageJournal.Detail.of(0, 21_098, "claude-code")), catalog());

        TokenUsageJournal.Entry read = TokenUsageJournal.read(conversations, null, now.minusSeconds(5),
                now.plusSeconds(5)).entries().get(0);
        assertEquals(0.0044533, read.costUsd(), 1e-9);
        assertEquals(21_098, read.detail().cacheWrite1h());
        assertEquals("claude-code", read.detail().source());
        assertEquals(0.0042196, read.detail().cost().cacheWriteUsd(), 1e-9);
        assertEquals("2026-11-22", read.detail().cost().priceVersion());
    }

    @Test
    void anEntryWithoutDetailIsPricedAsKompilesOwnRequest() throws Exception {
        Path journal = root.resolve("j.token-usage.jsonl");
        Instant now = Instant.now();
        TokenUsageJournal.append(journal, new TokenUsageJournal.Entry(now, "s2", "/p", "coder", "anthropic",
                "opus", 0, 0, 0, 1_000), catalog());
        TokenUsageJournal.Entry read = TokenUsageJournal.parse(Files.readAllLines(journal).get(0));
        // Kompile's own API client default lifetime is 5 minutes, and the cost says it was assumed.
        assertEquals(0.005, read.costUsd(), 1e-12);
        assertEquals(TokenUsageJournal.Detail.SOURCE_KOMPILE, read.detail().source());
        assertTrue(read.detail().cost().ttlAssumed());
    }

    @Test
    void anUnpricedRouteCarriesNoCostAndAnOldLineStillReads() throws Exception {
        Path journal = root.resolve("k.token-usage.jsonl");
        Instant now = Instant.now();
        TokenUsageJournal.append(journal, new TokenUsageJournal.Entry(now, "s3", "/p", "coder", "openai",
                "gpt-6.1", 100, 10, 0, 0), catalog());
        TokenUsageJournal.Entry unpriced = TokenUsageJournal.parse(Files.readAllLines(journal).get(0));
        assertNull(unpriced.costUsd());
        assertNotNull(unpriced.detail());

        TokenUsageJournal.Entry old = TokenUsageJournal.parse("{\"at\":\"" + now + "\",\"sessionId\":\"s4\","
                + "\"input\":5,\"output\":1,\"cacheRead\":0,\"cacheWrite\":0}");
        assertNull(old.detail());
        assertNull(old.costUsd());
        assertEquals(6, old.total());
    }

    @Test
    void aLineWrittenBeforeCostsWereJournaledIsPricedWhenTheJournalIsRead() throws Exception {
        Path journal = root.resolve("legacy.token-usage.jsonl");
        Instant now = Instant.now();
        Files.writeString(journal, "{\"at\":\"" + now + "\",\"sessionId\":\"s5\",\"provider\":\"anthropic\","
                + "\"model\":\"opus\",\"input\":1000,\"output\":0,\"cacheRead\":0,\"cacheWrite\":0}\n"
                + "{\"at\":\"" + now + "\",\"sessionId\":\"s5\",\"provider\":\"openai\","
                + "\"model\":\"gpt-6.1\",\"input\":1000,\"output\":0,\"cacheRead\":0,\"cacheWrite\":0}\n");

        List<TokenUsageJournal.Entry> entries = TokenUsageJournal.read(root, null, now.minusSeconds(5),
                now.plusSeconds(5), catalog()).entries();

        assertEquals(2, entries.size());
        assertNotNull(entries.get(0).costUsd(), "a priced route is priced on read");
        assertNull(entries.get(1).costUsd(), "an unpriced route stays unpriced, never $0");
    }
}
