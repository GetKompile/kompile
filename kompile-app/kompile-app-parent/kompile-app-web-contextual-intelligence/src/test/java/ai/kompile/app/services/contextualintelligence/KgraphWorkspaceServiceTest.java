/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.contextualintelligence;

import ai.kompile.app.facts.domain.FactSheet;
import ai.kompile.app.facts.service.FactSheetService;
import ai.kompile.graph.reasoning.confidence.Opinion;
import ai.kompile.graph.reasoning.model.FuzzyTypeMembership;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import ai.kompile.knowledgegraph.domain.NodeLevel;
import ai.kompile.knowledgegraph.service.KnowledgeGraphService;
import ai.kompile.knowledgegraph.unified.UnifiedGraphBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KgraphWorkspaceServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void listsInspectsReadsArtifactAndDetectsLiveChanges() throws Exception {
        Path archive1 = tempDir.resolve("ontology-sample.kgraph");
        UnifiedGraph graph = new UnifiedGraph()
                .meta("domain", "research")
                .addEntity(GraphEntity.builder("e-alice")
                        .type("Person")
                        .label("Alice")
                        .additionalType("Researcher")
                        .fuzzyType(FuzzyTypeMembership.crisp("Person", "owl"))
                        .fuzzyType(FuzzyTypeMembership.of("Engineer", 0.82, "owl-fuzzy"))
                        .tag("verified")
                        .attribute("department", "Logic")
                        .build())
                .addEntity(GraphEntity.builder("e-acme")
                        .type("Organization")
                        .label("Acme Labs")
                        .fuzzyType(FuzzyTypeMembership.of("ResearchInstitute", 0.65, "llm"))
                        .build())
                .addRelation("r-works", "e-alice", "e-acme", "worksFor", 0.9)
                .putEntityOpinion("e-alice", new Opinion(0.75, 0.05, 0.20, 0.50))
                .putEntityOpinion("e-acme", new Opinion(0.0, 0.0, 1.0, 0.50))
                .putRelationOpinion("r-works", new Opinion(0.45, 0.40, 0.15, 0.50))
                .putArtifact("rules/reasoning.psl",
                        "0.8: worksFor(A, O) & Organization(O) -> Affiliated(A, O)\n"
                                .getBytes(StandardCharsets.UTF_8));
        graph.save(archive1);

        KgraphWorkspaceService service = new KgraphWorkspaceService(null, List.of(tempDir));

        // 1. Archive discovery
        List<KgraphWorkspaceService.KgraphArchiveSummary> archives = service.listArchives(null);
        assertEquals(1, archives.size());
        KgraphWorkspaceService.KgraphArchiveSummary summary = archives.get(0);
        assertEquals("ontology-sample.kgraph", summary.name());
        assertEquals(2, summary.entityCount());
        assertEquals(1, summary.linkCount());
        assertNull(summary.error());

        // 2. Full inspection (entities, relations, fuzzy types, Subjective Logic opinions, artifacts)
        KgraphWorkspaceService.KgraphInspectResponse inspect =
                service.inspectArchive(archive1.toString(), 50, 50);
        assertFalse(inspect.truncated());
        assertEquals(2, inspect.entities().size());
        assertEquals(1, inspect.relations().size());
        assertEquals(1, inspect.entityTypeCounts().get("Person"));
        assertEquals(1, inspect.entityTypeCounts().get("Organization"));
        assertEquals(1, inspect.predicateCounts().get("worksFor"));

        // Fuzzy type summaries & multi-type entities (both Alice and Acme carry crisp + fuzzy types)
        assertTrue(inspect.fuzzyTypes().stream().anyMatch(f -> "Engineer".equals(f.type()) && f.entityCount() == 1));
        assertTrue(inspect.fuzzyTypes().stream().anyMatch(f -> "ResearchInstitute".equals(f.type()) && f.entityCount() == 1));
        assertEquals(2, inspect.logicSummary().multiTypeEntityCount());

        // Subjective Logic opinion analytics
        assertEquals(2, inspect.logicSummary().entityOpinionCount());
        assertEquals(1, inspect.logicSummary().relationOpinionCount());
        assertEquals(1, inspect.logicSummary().conflictedOpinionCount());
        assertEquals(1, inspect.logicSummary().vacuousOpinionCount());

        // Embedded reasoning artifact listing & preview
        assertTrue(inspect.artifacts().stream().anyMatch(a -> "rules/reasoning.psl".equals(a.name())));
        KgraphWorkspaceService.ArtifactPreview preview =
                service.readArtifact(archive1.toString(), "rules/reasoning.psl");
        assertEquals("rules/reasoning.psl", preview.name());
        assertEquals("text/plain", preview.contentType());
        assertFalse(preview.truncated());
        assertTrue(preview.content().contains("worksFor(A, O)"));

        // 3. Real-time SSE live state & change detection
        KgraphWorkspaceService.LiveGraphEvent snap = service.currentSnapshot();
        assertEquals("snapshot", snap.type());
        assertEquals(1L, snap.revision());
        assertEquals(1, snap.kgraphCount());
        assertEquals(2, snap.totalKgraphEntities());
        assertNull(service.pollOnce(), "Unchanged workspace should not emit a diff event");

        // Write a second .kgraph archive and verify pollOnce detects it and advances revision
        Path archive2 = tempDir.resolve("second.kgraph");
        new UnifiedGraph()
                .addEntity("e-bob", "Person", "Bob")
                .save(archive2);

        KgraphWorkspaceService.LiveGraphEvent update = service.pollOnce();
        assertNotNull(update);
        assertEquals("graph-update", update.type());
        assertEquals(2L, update.revision());
        assertEquals(2, update.kgraphCount());
        assertEquals(3, update.totalKgraphEntities());
        assertTrue(update.changedKgraphs().contains(archive2.toAbsolutePath().normalize().toString()));
    }

    @Test
    void streamsArchiveLargerThanRequestedWindowWithoutMaterializationBudgetError() throws Exception {
        Path largeArchive = tempDir.resolve("large-compact.kgraph");
        UnifiedGraph graph = new UnifiedGraph().meta("domain", "scale-test");
        for (int i = 0; i < 40; i++) {
            String id = "e-" + i;
            graph.addEntity(GraphEntity.builder(id)
                    .type(i % 2 == 0 ? "Concept" : "Document")
                    .label("Node " + i)
                    .fuzzyType(FuzzyTypeMembership.crisp(i % 2 == 0 ? "Concept" : "Document", "owl"))
                    .build());
            if (i > 0) {
                graph.addRelation("r-" + i, "e-" + (i - 1), id, "linksTo", 0.8);
            }
        }
        graph.save(largeArchive);

        KgraphWorkspaceService service = new KgraphWorkspaceService(null, List.of(tempDir));
        KgraphWorkspaceService.KgraphInspectResponse inspect =
                service.inspectArchive(largeArchive.toString(), 12, 10);

        assertTrue(inspect.truncated());
        assertEquals(40, inspect.summary().entityCount());
        assertEquals(39, inspect.summary().linkCount());
        assertEquals(12, inspect.entities().size());
        assertEquals(10, inspect.relations().size());
        assertEquals(12, inspect.entityTypeCounts().values().stream().mapToInt(Integer::intValue).sum());
    }

    @Test
    void activatesKgraphAsActiveFactSheetReusesSheetAndReloadsOnDemand() throws Exception {
        Path archive = tempDir.resolve("workspace-demo.kgraph");
        new UnifiedGraph()
                .addEntity("e-1", "Person", "Alice")
                .addEntity("e-2", "Organization", "Acme")
                .addRelation("r-1", "e-1", "e-2", "worksFor", 0.9)
                .save(archive);

        FactSheetService factSheetService = mock(FactSheetService.class);
        UnifiedGraphBridge bridge = mock(UnifiedGraphBridge.class);
        KnowledgeGraphService kgService = mock(KnowledgeGraphService.class);

        FactSheet created = new FactSheet();
        created.setId(42L);
        created.setName("workspace-demo.kgraph");
        created.setDescription("[kgraph:" + archive.toAbsolutePath().normalize() + "] Loaded from portable .kgraph archive");

        when(factSheetService.getAllSheets()).thenReturn(List.of(), List.of(created), List.of(created));
        when(factSheetService.getSheetByName("workspace-demo.kgraph")).thenReturn(Optional.empty());
        when(factSheetService.createSheet(eq("workspace-demo.kgraph"), anyString(), eq("#2563eb"), eq("hub")))
                .thenReturn(created);
        when(factSheetService.activateSheet(42L)).thenReturn(created);
        when(factSheetService.getActiveSheet()).thenReturn(created);
        when(bridge.importFromFile(eq(archive.toAbsolutePath().normalize()), eq(42L)))
                .thenReturn(new UnifiedGraphBridge.ImportSummary(2, 1, 0, 3, true));
        when(kgService.countNodesByTypeInFactSheet(42L, NodeLevel.ENTITY)).thenReturn(0L, 2L, 2L);
        when(kgService.countNodesByTypeInFactSheet(42L, NodeLevel.CUSTOM)).thenReturn(0L);

        KgraphWorkspaceService service = new KgraphWorkspaceService(
                factSheetService, bridge, kgService, List.of(tempDir));

        // First activation creates FactSheet, imports, and activates
        KgraphWorkspaceService.KgraphActivationResult first =
                service.activateArchive(archive.toString(), null, false);
        assertEquals(42L, first.factSheetId());
        assertEquals("workspace-demo.kgraph", first.factSheetName());
        assertTrue(first.imported());
        assertEquals(2, first.nodes());
        assertEquals(1, first.edges());
        assertEquals(3, first.atoms());

        // Active archive resolves from the active FactSheet
        KgraphWorkspaceService.ActiveKgraphState active = service.getActiveArchive();
        assertNotNull(active);
        assertEquals(archive.toAbsolutePath().normalize().toString(), active.path());
        assertEquals(42L, active.factSheetId());

        // Second activation with unchanged file & reload=false skips re-import
        KgraphWorkspaceService.KgraphActivationResult second =
                service.activateArchive(archive.toString(), null, false);
        assertFalse(second.imported());
        verify(bridge, times(1)).importFromFile(any(Path.class), eq(42L));

        // Explicit reload=true re-imports from disk
        KgraphWorkspaceService.KgraphActivationResult third =
                service.activateArchive(archive.toString(), null, true);
        assertTrue(third.imported());
        verify(bridge, times(2)).importFromFile(any(Path.class), eq(42L));
    }
}
