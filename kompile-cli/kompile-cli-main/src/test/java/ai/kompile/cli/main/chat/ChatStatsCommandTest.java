package ai.kompile.cli.main.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChatStatsCommandTest {

    @Test
    void kompileSessionTotalsTreatCacheCountersAsDisjointInputClasses() {
        ChatStatsCommand.SessionData session = new ChatStatsCommand.SessionData();
        session.inputTokens = 70;
        session.outputTokens = 10;
        session.cacheReadTokens = 20;
        session.cacheCreationTokens = 5;

        assertEquals(105, ChatStatsCommand.sessionTotalTokens(session));
    }

    @Test
    void importedProviderTotalsDoNotDoubleCountCacheBreakdowns() {
        ChatStatsCommand.ProviderUsageData usage = new ChatStatsCommand.ProviderUsageData();
        usage.inputTokens = 100;
        usage.outputTokens = 10;
        usage.totalTokens = 110;
        usage.cacheReadTokens = 80;
        usage.cacheCreationTokens = 5;

        assertEquals(110, ChatStatsCommand.providerTotalTokens(usage));
    }

    @Test
    void importedProviderTotalsFallBackForLegacyRecordsWithoutTotal() {
        ChatStatsCommand.ProviderUsageData usage = new ChatStatsCommand.ProviderUsageData();
        usage.inputTokens = 100;
        usage.outputTokens = 10;
        usage.cacheReadTokens = 80;

        assertEquals(110, ChatStatsCommand.providerTotalTokens(usage));
    }

    @Test
    void subagentTotalsComeFromEveryProjectsJournalAndCountRunsTokensAndModelTime(@TempDir Path conversations)
            throws Exception {
        Instant at = Instant.now().minusSeconds(30);
        TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, "subagent-a"), new TokenUsageJournal.Entry(
                at, "subagent-a", "/work/alpha", "explore", "openai", "m", 100, 10, 50, 5, "chat-1", 4_000));
        TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, "subagent-a"), new TokenUsageJournal.Entry(
                at.plusSeconds(1), "subagent-a", "/work/alpha", "explore", "openai", "m", 20, 2, 0, 0, "chat-1", 61_000));
        TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, "subagent-b"), new TokenUsageJournal.Entry(
                at, "subagent-b", "/work/beta", "coder", "openai", "m", 7, 3, 0, 0, "chat-2", 1_000));
        // A chat's own usage is never a subagent run.
        TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, "chat-1"), new TokenUsageJournal.Entry(
                at, "chat-1", "/work/alpha", "chat", "openai", "m", 999, 999, 0, 0));

        List<TokenUsageJournal.Entry> entries = TokenUsageJournal.read(conversations, null,
                Instant.EPOCH, Instant.now().plusSeconds(1)).entries();
        assertEquals(4, entries.size(), "a null project reads every project's journal");

        ChatStatsCommand.SubagentTotals chat1 = ChatStatsCommand.SubagentTotals.of(entries,
                e -> "chat-1".equals(e.parentSessionId()));
        assertEquals(new ChatStatsCommand.SubagentTotals(1, 120, 12, 50, 5, 187, 65_000), chat1);
        assertEquals(List.of("Runs:        1",
                "Tokens:      187  (in 120 / out 12 / cache read 50 / cache new 5)",
                "Model time:  1m 5s"), chat1.lines());

        ChatStatsCommand.SubagentTotals all = ChatStatsCommand.SubagentTotals.of(entries, e -> true);
        assertEquals(2, all.runs());
        assertEquals(197, all.totalTokens());
        assertEquals(0, ChatStatsCommand.SubagentTotals.of(entries, e -> false).runs());
    }
}
