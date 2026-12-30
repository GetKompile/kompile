/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link TemporalQueryRebaser} (arXiv:2612.45998).
 */
class TemporalQueryRebaserTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static List<TemporalQueryRebaser.TimelineEvent> sampleCommits() {
        return List.of(
                new TemporalQueryRebaser.TimelineEvent("c1", "release-v1", Instant.parse("2026-12-01T00:00:00Z"), 0, Map.of()),
                new TemporalQueryRebaser.TimelineEvent("c2", "fix-auth-cache", Instant.parse("2026-12-05T00:00:00Z"), 1, Map.of()),
                new TemporalQueryRebaser.TimelineEvent("c3", "release-v2", Instant.parse("2026-12-10T00:00:00Z"), 2, Map.of()),
                new TemporalQueryRebaser.TimelineEvent("c4", "add-graph-audit", Instant.parse("2026-12-15T00:00:00Z"), 3, Map.of()),
                new TemporalQueryRebaser.TimelineEvent("c5", "release-v3", Instant.parse("2026-12-20T00:00:00Z"), 4, Map.of())
        );
    }

    @Test
    void countedStepOffsetBeforeAnchorResolvesExactTargetAndRebasesQuestion() {
        TemporalQueryRebaser.RebasedQuery rebased = TemporalQueryRebaser.rebase(
                "What changed 2 commits before release-v3?",
                sampleCommits());

        assertTrue(rebased.temporalOffsetDetected());
        assertTrue(rebased.resolvedCompletely());
        assertEquals("BEFORE", rebased.direction());
        assertEquals(2, rebased.requestedSteps());
        assertEquals(0, rebased.remainingSteps());
        assertNotNull(rebased.resolvedAnchor());
        assertEquals("release-v3", rebased.resolvedAnchor().label());
        assertNotNull(rebased.resolvedTarget());
        assertEquals("release-v2", rebased.resolvedTarget().label());
        assertTrue(rebased.rebasedQuestion().contains("'release-v2'"), rebased.rebasedQuestion());

        ObjectNode json = rebased.toJson(MAPPER);
        assertEquals("release-v2", json.path("resolvedTarget").path("label").asText());
        assertTrue(rebased.formatMarkdown().contains("RESOLVED"));
    }

    @Test
    void wordNumberOffsetAndBoundaryClampingReportRemainingSteps() {
        TemporalQueryRebaser.RebasedQuery rebased = TemporalQueryRebaser.rebase(
                "Show state three revisions prior to fix-auth-cache",
                sampleCommits());

        assertTrue(rebased.temporalOffsetDetected());
        assertFalse(rebased.resolvedCompletely());
        assertEquals(3, rebased.requestedSteps());
        assertEquals(2, rebased.remainingSteps());
        assertEquals("release-v1", rebased.resolvedTarget().label());
        assertTrue(rebased.guidance().contains("2 revision still unresolved"), rebased.guidance());
    }

    @Test
    void previousAndNextSingleStepOffsetsResolveDeterministically() {
        TemporalQueryRebaser.RebasedQuery prev = TemporalQueryRebaser.rebase(
                "Who authored the previous commit before release-v3?",
                sampleCommits());
        assertTrue(prev.resolvedCompletely());
        assertEquals("add-graph-audit", prev.resolvedTarget().label());

        TemporalQueryRebaser.RebasedQuery next = TemporalQueryRebaser.rebase(
                "What shipped in the next commit after release-v2?",
                sampleCommits());
        assertTrue(next.resolvedCompletely());
        assertEquals("AFTER", next.direction());
        assertEquals("add-graph-audit", next.resolvedTarget().label());
    }

    @Test
    void calendarOffsetBeforeIsoDateSelectsNearestTimelineEvent() {
        TemporalQueryRebaser.RebasedQuery rebased = TemporalQueryRebaser.rebase(
                "What was active 5 days before 2026-12-20?",
                sampleCommits());

        assertTrue(rebased.temporalOffsetDetected());
        assertTrue(rebased.resolvedCompletely());
        assertEquals("day", rebased.unit());
        assertEquals("add-graph-audit", rebased.resolvedTarget().label());
    }

    @Test
    void extractsChronologicalTimelineFromUnifiedGraphEntitiesAndRelations() {
        UnifiedGraph graph = new UnifiedGraph();
        graph.addEntity(GraphEntity.builder("e2")
                .label("v2-deploy")
                .type("Release")
                .timestamp(Instant.parse("2026-12-12T00:00:00Z"))
                .build());
        graph.addEntity(GraphEntity.builder("e1")
                .label("v1-deploy")
                .type("Release")
                .timestamp(Instant.parse("2026-12-02T00:00:00Z"))
                .build());
        graph.addEntity(GraphEntity.builder("e3")
                .label("v3-deploy")
                .type("Release")
                .attributes(Map.of("occurredAt", "2026-12-22T00:00:00Z"))
                .build());
        graph.addRelation(GraphRelation.builder("r1", "e2", "e3")
                .type("SUPERSEDED_BY")
                .timestamp(Instant.parse("2026-12-18T00:00:00Z"))
                .build());

        List<TemporalQueryRebaser.TimelineEvent> timeline = TemporalQueryRebaser.extractTimelineFromGraph(graph);
        assertEquals(4, timeline.size());
        assertEquals("v1-deploy", timeline.get(0).label());
        assertEquals("v2-deploy", timeline.get(1).label());
        assertEquals("v3-deploy", timeline.get(3).label());

        TemporalQueryRebaser.RebasedQuery latest = TemporalQueryRebaser.rebase(
                "What was the latest release before v3-deploy?",
                timeline);
        assertTrue(latest.resolvedCompletely());
        assertEquals("SUPERSEDED_BY(v2-deploy, v3-deploy)", latest.resolvedTarget().label());
    }

    @Test
    void nonTemporalQueryPassesThroughUntouched() {
        TemporalQueryRebaser.RebasedQuery res = TemporalQueryRebaser.rebase(
                "Who is the maintainer of kompile-cli-main?",
                sampleCommits());
        assertFalse(res.temporalOffsetDetected());
        assertEquals("NONE", res.direction());
        assertEquals("Who is the maintainer of kompile-cli-main?", res.rebasedQuestion());
    }
}
