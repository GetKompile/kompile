/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The cache-write lifetimes (ephemeral 5m / 1h) a Claude Code stream reports per request and per result. */
class ClaudeCliStreamParserCacheWriteTtlTest {

    @Test
    void requestUsageCarriesTheEphemeralLifetimesTheStreamReports() {
        var parser = new ClaudeCliStreamParser();
        var events = parser.parse("""
                {"type":"stream_event","event":{"type":"message_start","message":{"id":"main-1","usage":{"input_tokens":7,"cache_creation_input_tokens":3000,"cache_creation":{"ephemeral_5m_input_tokens":1000,"ephemeral_1h_input_tokens":2000}}}}}
                """.strip());
        var request = events.stream()
                .filter(ClaudeCliStreamParser.RequestUsage.class::isInstance)
                .map(ClaudeCliStreamParser.RequestUsage.class::cast)
                .findFirst().orElseThrow();
        assertEquals(3000, request.usage().cacheCreation(), "the lifetimes are a split of the cache writes, not extra writes");
        assertEquals(1000, request.usage().cacheWrite5m());
        assertEquals(2000, request.usage().cacheWrite1h());
        assertTrue(request.usage().lifetimeSplit());
    }

    @Test
    void resultUsageCarriesTheSplitToTheTurnsUsage() {
        var parser = new ClaudeCliStreamParser();
        var complete = (ClaudeCliStreamParser.TurnComplete) parser.parse("""
                {"type":"result","subtype":"success","usage":{"input_tokens":1,"output_tokens":2,"cache_creation_input_tokens":500,"cache_creation":{"ephemeral_1h_input_tokens":500}}}
                """.strip()).get(0);
        assertEquals(0, complete.cacheWrite5mTokens());
        assertEquals(500, complete.cacheWrite1hTokens());
        assertEquals(0, complete.usage().cacheWrite5m());
        assertEquals(500, complete.usage().cacheWrite1h());
    }

    @Test
    void usageWithoutAReportedSplitReportsNoLifetimes() {
        var parser = new ClaudeCliStreamParser();
        var complete = (ClaudeCliStreamParser.TurnComplete) parser.parse("""
                {"type":"result","subtype":"success","usage":{"input_tokens":1,"output_tokens":2,"cache_creation_input_tokens":500}}
                """.strip()).get(0);
        assertEquals(500, complete.usage().cacheCreation());
        assertFalse(complete.usage().lifetimeSplit(), "no split reported means the writes are priced at the default lifetime");
        assertEquals(0, complete.usage().cacheWrite1h());
    }
}
