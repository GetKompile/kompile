/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.crawl.graph.simulation;

import ai.kompile.crawl.graph.GraphHydrationOrchestrator;
import ai.kompile.crawl.graph.HydrationConfig;
import ai.kompile.crawl.graph.HydrationResult;
import ai.kompile.crawl.graph.LearningMetrics;
import ai.kompile.crawl.graph.simulation.SimulationRunService.RunMode;
import ai.kompile.crawl.graph.simulation.SimulationRunService.RunSnapshot;
import ai.kompile.crawl.graph.simulation.SimulationRunService.SimEvent;
import ai.kompile.crawl.graph.simulation.SimulationRunService.StartSpec;
import ai.kompile.knowledgegraph.domain.EdgeProvenance;
import ai.kompile.knowledgegraph.domain.EdgeType;
import ai.kompile.knowledgegraph.domain.GraphEdge;
import ai.kompile.knowledgegraph.domain.GraphNode;
import ai.kompile.knowledgegraph.domain.NodeLevel;
import ai.kompile.knowledgegraph.service.KnowledgeGraphService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SimulationRunServiceTest {

    @Test
    void listsAllBuiltInScenarios(@TempDir Path tmpDir) {
        SimulationRunService service = new SimulationRunService(mock(ApplicationEventPublisher.class), tmpDir);
        List<Map<String, Object>> scenarios = service.listScenarios();
        assertEquals(4, scenarios.size());
    }

    @Test
    void stepModeHydratesReasonsEmitsSseAndReloadsFromJournal(@TempDir Path tmpDir) throws Exception {
        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        GraphHydrationOrchestrator orchestrator = mock(GraphHydrationOrchestrator.class);
        AtomicInteger nodeSeq = new AtomicInteger();

        when(kg.createNodesBatch(anyList(), anyLong())).thenAnswer(inv -> {
            List<KnowledgeGraphService.NodeSpec> specs = inv.getArgument(0);
            List<GraphNode> created = new ArrayList<>();
            for (KnowledgeGraphService.NodeSpec s : specs) {
                created.add(GraphNode.builder()
                        .nodeId("node-" + nodeSeq.incrementAndGet())
                        .title(s.title())
                        .externalId(s.externalId())
                        .nodeType(NodeLevel.ENTITY)
                        .build());
            }
            return created;
        });
        when(kg.createEdgesBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
        when(kg.getEdgesInFactSheet(anyLong())).thenReturn(List.of());
        when(kg.getNodesInFactSheet(anyLong())).thenReturn(List.of());
        when(orchestrator.run(anyLong(), any(HydrationConfig.class), any()))
                .thenReturn(new HydrationResult(3, 0, 2, 0, 0, 0, 0, 0, 1, 0,
                        "hyd-run-1", LearningMetrics.skipped()));

        SimulationRunService service = new SimulationRunService(mock(ApplicationEventPublisher.class), tmpDir);
        service.setKnowledgeGraphService(kg);
        service.setHydrationOrchestrator(orchestrator);

        StartSpec spec = new StartSpec("rule-world", 42L,
                Map.of("people", 6, "orgs", 2, "cities", 2, "ticks", 2),
                RunMode.STEP, 1, Set.of("DERIVATION"), 0.4, false);
        RunSnapshot created = service.startRun(101L, spec);
        assertEquals("WAITING", created.status());
        assertEquals(2, created.totalTicks());

        List<SimEvent> received = new CopyOnWriteArrayList<>();
        try (AutoCloseable ignored = service.subscribe(created.runId(), received::add)) {
            RunSnapshot stepping = service.step(created.runId());
            assertEquals("HYDRATING", stepping.status());

            RunSnapshot afterTick1 = waitUntil(service, created.runId(),
                    s -> s.ticksApplied() == 1 && "WAITING".equals(s.status()));
            assertTrue(afterTick1.nodesCreated() > 0);
            assertNotNull(afterTick1.lastScore());

            service.step(created.runId());
            RunSnapshot completed = waitUntil(service, created.runId(),
                    s -> "COMPLETED".equals(s.status()));
            assertEquals(2, completed.ticksApplied());
            assertTrue(completed.timeline().size() >= 2);
            assertTrue(received.stream().anyMatch(e -> "snapshot".equals(e.eventType())));
            assertTrue(received.stream().anyMatch(e -> "completed".equals(e.eventType())));
        }

        Map<String, Object> score = service.getScore(created.runId());
        assertEquals(Boolean.TRUE, score.get("scored"));

        // Verify persisted snapshot reloads into a brand-new service instance
        SimulationRunService restarted = new SimulationRunService(mock(ApplicationEventPublisher.class), tmpDir);
        restarted.loadPersistedRuns();
        List<RunSnapshot> reloaded = restarted.listRuns();
        assertEquals(1, reloaded.size());
        assertEquals(created.runId(), reloaded.get(0).runId());
        assertEquals("COMPLETED", reloaded.get(0).status());
        assertEquals(2, reloaded.get(0).totalTicks());

        // Dispose cleans up journal directory
        restarted.dispose(created.runId());
        assertFalse(Files.exists(tmpDir.resolve(created.runId())));
    }

    @Test
    void startForkRunClonesNonStaleNodesAndEdgesIntoSandbox(@TempDir Path tmpDir) throws Exception {
        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        GraphNode n1 = GraphNode.builder().nodeId("src-1").title("Alice").nodeType(NodeLevel.ENTITY)
                .metadataJson("{\"entity_type\":\"Person\"}").build();
        GraphNode n2 = GraphNode.builder().nodeId("src-2").title("Acme").nodeType(NodeLevel.ENTITY)
                .metadataJson("{\"entity_type\":\"Organization\"}").build();
        GraphNode stale = GraphNode.builder().nodeId("src-stale").title("Ghost").nodeType(NodeLevel.ENTITY)
                .stale(true).build();
        GraphEdge e1 = GraphEdge.builder().edgeId("e-1").sourceNode(n1).targetNode(n2)
                .edgeType(EdgeType.USER_DEFINED).relationType("WORKS_FOR").confidence(0.92)
                .provenanceType(EdgeProvenance.EXTRACTED).build();

        when(kg.getNodesInFactSheet(7L)).thenReturn(List.of(n1, n2, stale));
        when(kg.getEdgesInFactSheet(7L)).thenReturn(List.of(e1));
        when(kg.createNodesBatch(anyList(), anyLong())).thenAnswer(inv -> {
            List<KnowledgeGraphService.NodeSpec> specs = inv.getArgument(0);
            List<GraphNode> out = new ArrayList<>();
            int idx = 0;
            for (KnowledgeGraphService.NodeSpec s : specs) {
                out.add(GraphNode.builder().nodeId("sb-" + (++idx)).title(s.title()).nodeType(NodeLevel.ENTITY).build());
            }
            return out;
        });
        when(kg.createEdgesBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
        when(kg.getNodesInFactSheet(99L)).thenReturn(List.of());
        when(kg.getEdgesInFactSheet(99L)).thenReturn(List.of());

        SimulationRunService service = new SimulationRunService(mock(ApplicationEventPublisher.class), tmpDir);
        service.setKnowledgeGraphService(kg);

        StartSpec spec = new StartSpec(SimulationRunService.SCENARIO_FORK, 1L, Map.of("ticks", 1),
                RunMode.ALL, 0, Set.of(), 0.4, false);
        RunSnapshot snap = service.startForkRun(99L, 7L, "Production KB", spec);
        assertEquals(7L, snap.forkFactSheetId());

        RunSnapshot done = waitUntil(service, snap.runId(), s -> "COMPLETED".equals(s.status()));
        assertEquals(2, done.nodesCreated());
        assertEquals(1, done.edgesCreated());
        assertEquals(SimulationRunService.SCENARIO_FORK, done.scenarioId());
    }

    private static RunSnapshot waitUntil(SimulationRunService service, String runId,
                                         java.util.function.Predicate<RunSnapshot> cond) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        RunSnapshot snap = service.getRun(runId);
        while (!cond.test(snap) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
            snap = service.getRun(runId);
        }
        assertTrue(cond.test(snap), "Condition not met; last snapshot status=" + snap.status()
                + " ticks=" + snap.ticksApplied() + "/" + snap.totalTicks() + " error=" + snap.error());
        return snap;
    }
}
