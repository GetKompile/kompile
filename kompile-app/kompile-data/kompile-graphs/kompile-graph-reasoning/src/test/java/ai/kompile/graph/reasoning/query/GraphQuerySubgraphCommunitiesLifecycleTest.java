/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.graph.reasoning.query;

import ai.kompile.graph.reasoning.community.GraphCommunitySummary;
import ai.kompile.graph.reasoning.lifecycle.UnifiedGraphReasoningLifecycle;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GraphQuerySubgraphCommunitiesLifecycleTest {

    private UnifiedGraph sampleGraph() {
        UnifiedGraph graph = new UnifiedGraph().graphId("test-ppr-communities");
        // Cluster 1: core org
        graph.addEntity(GraphEntity.builder("acme").type("ORG").label("Acme Corp").build());
        graph.addEntity(GraphEntity.builder("alice").type("PERSON").label("Alice").build());
        graph.addEntity(GraphEntity.builder("bob").type("PERSON").label("Bob").build());
        graph.addEntity(GraphEntity.builder("chunk1").type("CHUNK").label("Alice joined Acme Corp").build());
        graph.addRelation(GraphRelation.builder("r1", "alice", "acme").type("WORKS_AT").weight(0.95).confidence(0.95).build());
        graph.addRelation(GraphRelation.builder("r2", "bob", "acme").type("WORKS_AT").weight(0.9).confidence(0.9).build());
        graph.addRelation(GraphRelation.builder("r3", "alice", "bob").type("COLLABORATES_WITH").weight(0.85).confidence(0.85).build());
        graph.addRelation(GraphRelation.builder("r4", "alice", "chunk1").type("MENTIONED_IN").weight(1.0).confidence(1.0).build());

        // Cluster 2: peripheral pair (well-evidenced, low centrality)
        graph.addEntity(GraphEntity.builder("dana").type("PERSON").label("Dana").confidence(0.2).build());
        graph.addEntity(GraphEntity.builder("eve").type("PERSON").label("Eve").confidence(0.2).build());
        graph.addRelation(GraphRelation.builder("dana-eve", "dana", "eve").type("KNOWS").weight(0.85).confidence(0.85).build());
        return graph;
    }

    @Test
    void subgraphIntentExtractsPprRankedConnectedNeighborhood() {
        UnifiedGraph graph = sampleGraph();
        GraphQueryEngine engine = new GraphQueryEngine();

        GraphQueryEngine.Result result = engine.query(graph, new GraphQueryEngine.Query(
                GraphQueryEngine.Intent.SUBGRAPH, "alice", null, GraphQueryEngine.Direction.BOTH,
                List.of(), 2, 10, null, null, null));

        assertEquals(GraphQueryEngine.Status.OK, result.status());
        assertEquals("PersonalizedPageRank", result.data().get("rankingAlgorithm"));
        assertTrue(result.entities().stream().anyMatch(e -> e.id().equals("alice")));
        assertTrue(result.entities().stream().anyMatch(e -> e.id().equals("chunk1")));
        assertFalse(result.entities().stream().anyMatch(e -> e.id().equals("dana")),
                "Disconnected component should not enter alice's 2-hop subgraph");
        assertFalse(result.relations().isEmpty());
    }

    @Test
    void communitiesIntentDetectsAndMatchesLouvainClusters() {
        UnifiedGraph graph = sampleGraph();
        GraphQueryEngine engine = new GraphQueryEngine();

        GraphQueryEngine.Result result = engine.query(graph, new GraphQueryEngine.Query(
                GraphQueryEngine.Intent.COMMUNITIES, null, null, GraphQueryEngine.Direction.BOTH,
                List.of(), null, 10, null, null, "Acme Alice"));

        assertEquals(GraphQueryEngine.Status.OK, result.status());
        assertEquals("LOUVAIN", result.data().get("algorithm"));
        assertTrue(((Number) result.data().get("totalCommunities")).intValue() >= 2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> communities = (List<Map<String, Object>>) result.data().get("communities");
        assertFalse(communities.isEmpty());
        assertTrue(communities.get(0).get("summary").toString().contains("Acme"),
                "Query-matched community should rank first: " + communities.get(0));
    }

    @Test
    void lifecyclePublishesDecoupledSalienceTruthAndCommunityArtifact() {
        UnifiedGraph graph = sampleGraph();
        UnifiedGraphReasoningLifecycle.learn(graph, UnifiedGraphReasoningLifecycle.Config.defaults());

        Map<String, Double> salience = graph.weightMap(UnifiedGraphReasoningLifecycle.ENTITY_SALIENCE_WEIGHT_MAP);
        Map<String, Double> truth = graph.weightMap(UnifiedGraphReasoningLifecycle.RELATION_TRUTH_WEIGHT_MAP);
        assertFalse(salience.isEmpty());
        assertFalse(truth.isEmpty());
        // Peripheral well-evidenced relation keeps at least its observed 0.85 truth confidence
        assertTrue(truth.get("dana-eve") >= 0.85 - 1e-9,
                "Peripheral fact truth must not be depressed by low centrality: " + truth.get("dana-eve"));
        // Communities artifact is attached
        String communitiesJson = graph.artifactText(GraphCommunitySummary.ARTIFACT);
        assertNotNull(communitiesJson);
        assertTrue(communitiesJson.contains(GraphCommunitySummary.CONTRACT));
    }

    @Test
    void personalizedPageRankPrefersCloserHigherStrengthNeighbors() {
        UnifiedGraph graph = sampleGraph();
        Map<String, Double> ppr = PersonalizedPageRank.compute(graph, Map.of("alice", 1.0));
        assertTrue(ppr.get("alice") > ppr.get("acme"));
        assertTrue(ppr.get("acme") > 0.0);
        assertNull(ppr.get("dana"), "Unreachable component gets 0 PPR");
    }
}
