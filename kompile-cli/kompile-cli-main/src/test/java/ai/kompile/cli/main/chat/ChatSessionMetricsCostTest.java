/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Per-request cost in the token journal and the session's priced cost; prices come from the shipped table. */
@TemporaryUserHome
class ChatSessionMetricsCostTest {
    @TempDir Path root;

    @Test
    void journalLineCarriesTheCacheWriteLifetimeAndItsCost() {
        Path conversations = root.resolve("conversations");
        Path project = root.resolve("project");
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-cost");
        metrics.setProvider("anthropic");
        metrics.setModel("claude-opus-4-5");
        metrics.enableUsageJournal(TokenUsageJournal.pathFor(conversations, "chat-cost"), project);
        metrics.recordCacheWriteTtl(0, 2000);
        metrics.recordTokenUsage(1000, 100, 0, 2000);

        var entries = TokenUsageJournal.read(conversations, project.toString(),
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(5)).entries();
        assertEquals(1, entries.size());
        TokenUsageJournal.Entry entry = entries.get(0);
        assertEquals(2000, entry.detail().cacheWrite1h(), "the reported 1h lifetime is journaled");
        assertEquals(0, entry.detail().cacheWrite5m());
        assertEquals("kompile", entry.detail().source());
        // Opus 4.5 per million tokens: input $5, 1h cache write $10, output $25.
        double expected = 1000 * 5 / 1e6 + 2000 * 10 / 1e6 + 100 * 25 / 1e6;
        assertEquals(expected, entry.costUsd().doubleValue(), 1e-9);
    }

    @Test
    void eachJournaledRequestNamesTheUserMessageItAnswers() {
        Path conversations = root.resolve("conversations");
        Path project = root.resolve("project");
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-turns");
        metrics.setProvider("anthropic");
        metrics.setModel("claude-opus-4-5");
        metrics.enableUsageJournal(TokenUsageJournal.pathFor(conversations, "chat-turns"), project);
        metrics.recordTokenUsage(10, 1, 0, 0); // before any message: no turn
        metrics.recordUserTurn("  Fix   the build\nthen run the tests");
        metrics.recordTokenUsage(10, 1, 0, 0);
        metrics.recordTokenUsage(10, 1, 0, 0);
        int turnsBefore = metrics.getUserTurns();
        metrics.beginUsageTurn("x".repeat(200)); // a route that counts its turns elsewhere
        metrics.recordTokenUsage(10, 1, 0, 0);

        assertEquals(turnsBefore, metrics.getUserTurns(), "beginUsageTurn changes no counter");
        var entries = TokenUsageJournal.read(conversations, project.toString(),
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(5)).entries();
        assertEquals(4, entries.size());
        assertEquals(null, entries.get(0).detail().turnAt());
        assertEquals("Fix the build", entries.get(1).detail().prompt(), "first line, whitespace collapsed");
        assertEquals(entries.get(1).detail().turnAt(), entries.get(2).detail().turnAt(), "one turn, one stamp");
        String clipped = entries.get(3).detail().prompt();
        assertEquals(TokenUsageJournal.Detail.PROMPT_PREVIEW_CHARS, clipped.length());
        assertTrue(clipped.endsWith("…"), clipped);
        assertTrue(entries.get(3).detail().turnAt().isAfter(entries.get(1).detail().turnAt())
                || entries.get(3).detail().turnAt().equals(entries.get(1).detail().turnAt()));
    }

    @Test
    void sessionCostAddsPricedRequestsAndCountsUnpricedOnesWithoutDollars() {
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-session");
        metrics.setProvider("anthropic");
        metrics.setModel("claude-opus-4-5");
        metrics.recordTokenUsage(1000, 100, 0, 0);
        metrics.setProvider("no-such-vendor");
        metrics.recordTokenUsage(500, 50, 0, 0);

        assertEquals(1, metrics.getPricedRequestCount());
        assertEquals(1, metrics.getUnpricedRequestCount());
        assertEquals(1000 * 5 / 1e6 + 100 * 25 / 1e6, metrics.getCostUsd(), 1e-9);
        assertTrue(metrics.compactTokenSummary().endsWith("· $0.0075 (+1 unpriced)"),
                metrics.compactTokenSummary());
    }

    @Test
    void anUnpricedSessionShowsNoDollarFigureAtAll() {
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-unpriced");
        metrics.setProvider("no-such-vendor");
        metrics.setModel("some-model");
        metrics.recordTokenUsage(500, 50, 0, 0);

        assertEquals(0, metrics.getPricedRequestCount());
        assertEquals(1, metrics.getUnpricedRequestCount());
        assertEquals("", metrics.costSummary());
        assertFalse(metrics.compactTokenSummary().contains("$"), metrics.compactTokenSummary());
    }

    @Test
    void unsplitWritesOfAClaudeCodeChatArePricedAtClaudeCodesDefaultLifetime() {
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-claude-code");
        metrics.setProvider("anthropic");
        metrics.setModel("claude-sonnet-4-5");
        metrics.setUsageSource("claude-code");
        metrics.recordTokenUsage(0, 0, 0, 1_000_000);

        assertEquals("claude-code", metrics.getUsageSource());
        // Sonnet 4 per million tokens: the claude-code default lifetime is 1h, so 1M writes cost $6.
        assertEquals(6.0, metrics.getCostUsd(), 1e-9);
    }
}
