/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.graph.reasoning.model;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MutableReasoningGraphTest {

    @Test
    void replacingAnIdKeepsOneCopyAndMovesItToTheEnd() {
        MutableReasoningGraph graph = new MutableReasoningGraph()
                .addRelation("r1", "a", "b", "T", 1.0)
                .addRelation("r2", "a", "c", "T", 1.0);
        GraphRelation replacement = SimpleGraphRelation.directed("r1", "a", "b", "T", 0.5);
        graph.addRelation(replacement);

        assertEquals(List.of("r2", "r1"), ids(graph.relations()));
        assertEquals(List.of("r2", "r1"), ids(graph.outgoing("a")));
        assertSame(replacement, graph.incoming("b").get(0));
        assertSame(replacement, graph.relation("r1").orElseThrow());
    }

    @Test
    void replacingAnIdWithNewEndpointsLeavesTheOldEndpoints() {
        MutableReasoningGraph graph = new MutableReasoningGraph().addRelation("r1", "a", "b", "T", 1.0);
        graph.addRelation("r1", "x", "y", "T", 1.0);

        assertTrue(graph.outgoing("a").isEmpty());
        assertTrue(graph.incoming("b").isEmpty());
        assertEquals(List.of("r1"), ids(graph.outgoing("x")));
        assertEquals(List.of("r1"), ids(graph.incoming("y")));
        assertEquals(1, graph.relations().size());
    }

    @Test
    void removingAnEntityRemovesItsRelationsFromTheOtherEndpoints() {
        MutableReasoningGraph graph = new MutableReasoningGraph()
                .addEntity("a", "T", "a").addEntity("b", "T", "b")
                .addRelation("ab", "a", "b", "T", 1.0)
                .addRelation("ba", "b", "a", "T", 1.0)
                .addRelation("aa", "a", "a", "T", 1.0)
                .addRelation("bc", "b", "c", "T", 1.0);
        graph.removeEntityById("a");

        assertEquals(List.of("bc"), ids(graph.relations()));
        assertEquals(List.of("bc"), ids(graph.outgoing("b")));
        assertTrue(graph.incoming("b").isEmpty());
        assertTrue(graph.outgoing("a").isEmpty());
        assertTrue(graph.entity("a").isEmpty());
    }

    @Test
    void removingByTripleOnlyMatchesThatTypeAndTarget() {
        MutableReasoningGraph graph = new MutableReasoningGraph()
                .addRelation("r1", "a", "b", "T", 1.0)
                .addRelation("r2", "a", "b", "U", 1.0)
                .addRelation("r3", "a", "c", "T", 1.0)
                .addRelation("r4", "a", "b", "T", 1.0);
        graph.removeRelation("a", "T", "b");

        assertEquals(List.of("r2", "r3"), ids(graph.relations()));
        assertEquals(List.of("r2"), ids(graph.incoming("b")));
    }

    @Test
    void adjacencyReadsAreImmutableSnapshotsThatFollowLaterChanges() {
        MutableReasoningGraph graph = new MutableReasoningGraph().addRelation("r1", "a", "b", "T", 1.0);
        List<GraphRelation> before = graph.outgoing("a");
        assertSame(before, graph.outgoing("a"), "an unchanged node reuses its snapshot");
        assertThrows(UnsupportedOperationException.class, () -> before.add(before.get(0)));

        graph.addRelation("r2", "a", "c", "T", 1.0);
        assertEquals(List.of("r1"), ids(before));
        assertEquals(List.of("r1", "r2"), ids(graph.outgoing("a")));

        // Removing while iterating a snapshot is safe; the live list would have thrown.
        for (GraphRelation relation : graph.outgoing("a")) graph.removeRelationById(relation.id());
        assertTrue(graph.outgoing("a").isEmpty());
        assertTrue(graph.relations().isEmpty());
    }

    /**
     * A code projection re-adds existing relation ids on a hub (the project node declares every
     * symbol). Each replacement used to scan the global list and the hub's list with record
     * equality, so this took minutes; with id-keyed indexes it takes well under a second.
     */
    @Test
    void replacingEveryEdgeOfALargeHubIsLinear() {
        int edges = 200_000;
        MutableReasoningGraph graph = new MutableReasoningGraph();
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < edges; i++) {
                    graph.addRelation("edge-" + i, "hub", "leaf-" + i, "DECLARES_SYMBOL", 1.0);
                }
            }
            for (int i = 0; i < edges; i += 2) graph.removeEntityById("leaf-" + i);
        });

        assertEquals(edges / 2, graph.relations().size());
        assertEquals(edges / 2, graph.outgoing("hub").size());
        assertEquals("edge-1", graph.outgoing("hub").get(0).id());
    }

    private static List<String> ids(Collection<GraphRelation> relations) {
        return relations.stream().map(GraphRelation::id).toList();
    }
}
