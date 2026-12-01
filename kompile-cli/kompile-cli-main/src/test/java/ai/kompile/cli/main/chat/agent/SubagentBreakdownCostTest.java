/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The per-request and run cost in /subagent-breakdown; prices come from the shipped table. */
@TemporaryUserHome
class SubagentBreakdownCostTest {

    @Test
    void rendersEachRequestsDollarsAndTheRunTotalNamingTheUnpricedOnes() {
        SubagentBreakdown breakdown = new SubagentBreakdown("cost-run");
        breakdown.describe("reviewer", "anthropic|kompile", "claude-opus-4-5", List.of());
        // Opus 4.5 per million tokens: input $5, 1h cache write $10, output $25 -> $0.0275.
        breakdown.recordRequest(1000, 100, 0, 2000, 0, 0, 2000, "anthropic", "claude-opus-4-5", "kompile");
        // No rate for this route: unpriced, never $0.
        breakdown.recordRequest(500, 50, 0, 0, 0, 0, 0, "no-such-vendor", "some-model", "kompile");

        String text = breakdown.render();
        assertTrue(text.contains("cost $0.0275"), text);
        assertTrue(text.contains("cost unpriced"), text);
        assertTrue(text.contains("total cost $0.0275 (+1 unpriced)"), text);
    }

    @Test
    void aRunWithNoPricedRequestSaysUnpricedInTheTotal() {
        SubagentBreakdown breakdown = new SubagentBreakdown("unpriced-run");
        breakdown.describe("reviewer", "no-such-vendor", "some-model", List.of());
        breakdown.recordRequest(500, 50, 0, 0, 0, 0, 0, "no-such-vendor", "some-model", "kompile");

        String text = breakdown.render();
        assertTrue(text.contains("total cost unpriced"), text);
        assertFalse(text.contains("$"), text);
    }

    @Test
    void theCostSurvivesASaveAndLoad() throws IOException {
        SubagentBreakdown breakdown = new SubagentBreakdown("persisted-run");
        breakdown.describe("reviewer", "anthropic|kompile", "claude-opus-4-5", List.of());
        breakdown.recordRequest(1000, 100, 0, 2000, 0, 0, 2000, "anthropic", "claude-opus-4-5", "kompile");
        breakdown.recordRequest(500, 50, 0, 0, 0, 0, 0, "no-such-vendor", "some-model", "kompile");
        breakdown.save();

        SubagentBreakdown loaded = SubagentBreakdown.load("persisted-run");
        assertNotNull(loaded);
        String text = loaded.render();
        assertTrue(text.contains("cost $0.0275"), text);
        assertTrue(text.contains("cost unpriced"), text);
        assertTrue(text.contains("total cost $0.0275 (+1 unpriced)"), text);
    }
}
