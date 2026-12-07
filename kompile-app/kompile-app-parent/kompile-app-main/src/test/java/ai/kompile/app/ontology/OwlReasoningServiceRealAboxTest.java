/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.ontology;

import ai.kompile.knowledgegraph.domain.EdgeProvenance;
import ai.kompile.knowledgegraph.domain.EdgeType;
import ai.kompile.knowledgegraph.domain.GraphEdge;
import ai.kompile.knowledgegraph.domain.GraphNode;
import ai.kompile.knowledgegraph.domain.NodeLevel;
import ai.kompile.knowledgegraph.service.KnowledgeGraphService;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlClass;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlIri;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.ReasoningGraph;
import ai.kompile.app.web.dto.ontology.OwlClassificationResponse;
import ai.kompile.app.web.dto.ontology.OwlReasoningResponse;
import ai.kompile.process.ontology.EntityTypeDefinition;
import ai.kompile.process.ontology.OntologySchema;
import ai.kompile.process.ontology.RelationshipTypeDefinition;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Integration test for the crawl-enrichment OWL seam. {@code OwlReasoningService.owlDerivedPslRules}
 * is the {@code OwlDerivedRuleProvider} that {@code IncrementalReasoningOrchestrator.injectOwlDerivedRules}
 * calls during the crawl ENRICHMENT phase. This verifies it now reasons over the <b>real</b> crawled
 * graph (entities + their inter-entity edges) rather than an empty ABox: a transitive
 * {@code CONTAINS} chain {@code a→b→c} (has-a / part-of) yields an OWL-RL transitive-closure edge
 * {@code a→c}, which {@code owlDerivedPslRules} turns into a grounded transitive PSL rule the cascade
 * can use for has-a navigation.
 *
 * <p>This asserts the reliable BFS-closure path (mirrors {@code OwlRlReasonerTest.t4_prpTrp_bfs}); the
 * complementary is-a (subClassOf → cax-sco) structural mapping is covered by
 * {@link OwlOntologyBridgeTransitiveTest}.</p>
 */
class OwlReasoningServiceRealAboxTest {

    @Test
    void owlDerivedPslRules_overRealCrawledGraph_emitsTransitiveClosureRule() {
        // Ontology bound to the fact sheet: a transitive CONTAINS relationship (has-a / part-of).
        OntologySchema schema = OntologySchema.builder()
                .id("composition").name("composition")
                .relationshipTypes(List.of(
                        RelationshipTypeDefinition.builder()
                                .type("CONTAINS").sourceEntityType("Assembly").targetEntityType("Part")
                                .transitive(true).build()))
                .build();

        GraphOntologyBindingService binding = mock(GraphOntologyBindingService.class);
        when(binding.resolveActiveOntology(7L)).thenReturn(Optional.of(schema));

        // Real crawled entities a, b, c connected by a CONTAINS chain a→b→c.
        GraphNode a = entityNode("a");
        GraphNode b = entityNode("b");
        GraphNode c = entityNode("c");

        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        when(kg.getNodesByTypeInFactSheet(7L, NodeLevel.ENTITY)).thenReturn(List.of(a, b, c));
        when(kg.getEdgesInFactSheet(7L)).thenReturn(List.of(
                containsEdge("e-ab", a, b),
                containsEdge("e-bc", b, c)));
        // The Jul-8 refactor switched from per-edge createEdgeWithMetadata to createEdgesBatch.
        // createEdgesBatch is a default method that delegates to createEdgeWithMetadata; instruct the mock
        // to execute the real default so the underlying createEdgeWithMetadata call is observable.
        doCallRealMethod().when(kg).createEdgesBatch(anyList());

        OwlReasoningService service = new OwlReasoningService(binding, new OwlOntologyBridge(), kg);
        List<String> rules = service.owlDerivedPslRules(7L, 1.0);

        assertTrue(rules.stream().anyMatch(r -> r.contains("contains(?X, ?Y) & contains(?Y, ?Z)")),
                "OWL-RL transitive closure over the real CONTAINS chain (a→b→c) should emit a "
                        + "transitive PSL rule for has-a navigation; got: " + rules);

        // A3: the inferred closure edge a→c is materialized back as an INFERRED has-a edge.
        verify(kg).createEdgeWithMetadata(eq("a"), eq("c"), eq(EdgeType.HIERARCHICAL), anyDouble(),
                eq("CONTAINS"), anyString(), isNull(), eq(EdgeProvenance.INFERRED), eq(7L));
    }

    @Test
    void buildAbox_preservesDeterministicTypeMembershipMetadata() throws Exception {
        GraphOntologyBindingService binding = mock(GraphOntologyBindingService.class);
        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        GraphNode entity = entityNode("acct-1", Map.of(
                "entity_type", "Account",
                "additionalTypes", List.of("Customer"),
                "ontology.typeCandidates", List.of(
                        Map.of("type", "AuditableEntity", "source", "owl-rl", "confidence", 1.0d),
                        Map.of("type", "NeuralGuess", "source", "samediff", "confidence", 0.99d))));
        when(kg.getNodesByTypeInFactSheet(7L, NodeLevel.ENTITY)).thenReturn(List.of(entity));
        when(kg.getEdgesInFactSheet(7L)).thenReturn(List.of());

        OwlReasoningService service = new OwlReasoningService(binding, new OwlOntologyBridge(), kg);
        ReasoningGraph abox = service.buildAbox(7L);
        GraphEntity graphEntity = abox.entity("acct-1").orElseThrow();

        assertTrue(graphEntity.typeMemberships().contains("Account"));
        assertTrue(graphEntity.typeMemberships().contains("Customer"));
        assertTrue(graphEntity.typeMemberships().contains("AuditableEntity"));
        assertFalse(graphEntity.typeMemberships().contains("NeuralGuess"),
                "SameDiff/neural scores must not be promoted to crisp ABox type assertions");
    }

    @Test
    void classify_overRealAbox_materializesSubclassDomainAndRangeTypes() {
        OntologySchema schema = OntologySchema.builder()
                .id("workforce")
                .name("workforce")
                .entityTypes(List.of(
                        EntityTypeDefinition.builder().name("Person").build(),
                        EntityTypeDefinition.builder().name("Employee").parentType("Person").build(),
                        EntityTypeDefinition.builder().name("Animal").build(),
                        EntityTypeDefinition.builder().name("Dog").parentType("Animal").build()))
                .relationshipTypes(List.of(
                        RelationshipTypeDefinition.builder()
                                .type("MANAGES")
                                .sourceEntityType("Employee")
                                .targetEntityType("Person")
                                .build()))
                .build();

        GraphOntologyBindingService binding = mock(GraphOntologyBindingService.class);
        when(binding.autoProvisionStructuralOntology(7L)).thenReturn(Optional.of(schema));

        GraphNode alice = entityNode("alice", Map.of("entity_type", "Thing"));
        GraphNode bob = entityNode("bob", Map.of("entity_type", "Thing"));
        GraphNode fido = entityNode("fido", Map.of("entity_type", "Dog"));

        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        when(kg.getNodesByTypeInFactSheet(7L, NodeLevel.ENTITY)).thenReturn(List.of(alice, bob, fido));
        when(kg.getEdgesInFactSheet(7L)).thenReturn(List.of(
                relationEdge("e-manages", alice, bob, "MANAGES")));
        // updateNodesBatch is a default method that loops and calls updateNode per entry. Instruct the
        // mock to execute the real default so per-node updateNode calls are observable. Also provide
        // getNode stubs so the default can look up each node before merging metadata.
        doCallRealMethod().when(kg).updateNodesBatch(anyList());
        when(kg.getNode(eq("alice"))).thenReturn(Optional.of(alice));
        when(kg.getNode(eq("bob"))).thenReturn(Optional.of(bob));
        when(kg.getNode(eq("fido"))).thenReturn(Optional.of(fido));

        OwlReasoningService service = new OwlReasoningService(binding, new OwlOntologyBridge(), kg);
        OwlClassificationResponse response = service.classify(7L);

        assertEquals(4, response.getInferredTypeCount(),
                "Domain, range, and subclass closure should produce four inferred type memberships");
        assertEquals(3, response.getEntitiesClassified(),
                "All three entities should receive persisted OWL-RL type candidates");

        ArgumentCaptor<String> nodeIdCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> metadataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kg, times(3)).updateNode(nodeIdCaptor.capture(), isNull(), isNull(), metadataCaptor.capture());

        Map<String, Map<String, Object>> metadataByNode = new LinkedHashMap<>();
        for (int i = 0; i < nodeIdCaptor.getAllValues().size(); i++) {
            metadataByNode.put(nodeIdCaptor.getAllValues().get(i), metadataCaptor.getAllValues().get(i));
        }

        assertEquals(List.of("Employee", "Person"), metadataByNode.get("alice").get("owlInferredTypes"),
                "MANAGES source must materialize Employee domain and Person superclass");
        assertEquals(List.of("Person"), metadataByNode.get("bob").get("owlInferredTypes"),
                "MANAGES target must materialize Person range");
        assertEquals(List.of("Animal"), metadataByNode.get("fido").get("owlInferredTypes"),
                "Dog instance must materialize Animal superclass");
        List<?> fidoHierarchy = assertInstanceOf(List.class,
                metadataByNode.get("fido").get("ontology.typeHierarchy"));
        Map<?, ?> dogHierarchy = assertInstanceOf(Map.class, fidoHierarchy.get(0));
        assertEquals("Dog", dogHierarchy.get("type"));
        assertEquals("Animal", dogHierarchy.get("parentType"));
        assertEquals("owl-rl", dogHierarchy.get("source"));
        assertEquals("schema-parentType", dogHierarchy.get("basis"));

        List<?> aliceCandidates = assertInstanceOf(List.class,
                metadataByNode.get("alice").get("ontology.typeCandidates"));
        assertEquals("owl-rl", candidateByType(aliceCandidates, "Employee").get("source"));
        assertEquals("owl-rl", candidateByType(aliceCandidates, "Person").get("source"));
    }

    @Test
    void owlInferredTypeMaterialization_writesStructuredTypeCandidates() throws Exception {
        GraphOntologyBindingService binding = mock(GraphOntologyBindingService.class);
        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        GraphNode entity = entityNode("a", Map.of(
                "entity_type", "Thing",
                "ontology.typeCandidates", List.of(Map.of(
                        "type", "ExistingCandidate",
                        "confidence", 0.25d,
                        "source", "llm"))));
        when(kg.getNodesByTypeInFactSheet(7L, NodeLevel.ENTITY)).thenReturn(List.of(entity));
        // updateNodesBatch is a default method; make the mock execute it so updateNode is observable.
        doCallRealMethod().when(kg).updateNodesBatch(anyList());
        when(kg.getNode(eq("a"))).thenReturn(Optional.of(entity));

        OwlReasoningService service = new OwlReasoningService(binding, new OwlOntologyBridge(), kg);
        int updated = service.materializeInferredTypes(7L, Map.of("a", "https://example.org/ontology#Assembly"));

        assertEquals(1, updated);
        ArgumentCaptor<Map<String, Object>> metadataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kg).updateNode(eq("a"), isNull(), isNull(), metadataCaptor.capture());
        Map<String, Object> metadata = metadataCaptor.getValue();
        assertEquals(List.of("Assembly"), metadata.get("owlInferredTypes"));

        Object rawCandidates = metadata.get("ontology.typeCandidates");
        assertNotNull(rawCandidates);
        List<?> candidates = assertInstanceOf(List.class, rawCandidates);
        assertEquals(2, candidates.size());

        Map<?, ?> existingCandidate = assertInstanceOf(Map.class, candidates.get(0));
        assertEquals("ExistingCandidate", existingCandidate.get("type"));

        Map<?, ?> owlCandidate = assertInstanceOf(Map.class, candidates.get(1));
        assertEquals("Assembly", owlCandidate.get("type"));
        assertEquals(1.0d, owlCandidate.get("confidence"));
        assertEquals("owl-rl", owlCandidate.get("source"));
        assertEquals("class-subsumption", owlCandidate.get("basis"));
        assertEquals(List.of("https://example.org/ontology#Assembly"), owlCandidate.get("evidence"));
    }

    @Test
    void owlInferredTypeMaterialization_writesMultipleStructuredTypeCandidatesForEntity() throws Exception {
        GraphOntologyBindingService binding = mock(GraphOntologyBindingService.class);
        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        GraphNode entity = entityNode("a", Map.of("entity_type", "Thing"));
        when(kg.getNodesByTypeInFactSheet(7L, NodeLevel.ENTITY)).thenReturn(List.of(entity));
        doCallRealMethod().when(kg).updateNodesBatch(anyList());
        when(kg.getNode(eq("a"))).thenReturn(Optional.of(entity));

        OwlReasoningService service = new OwlReasoningService(binding, new OwlOntologyBridge(), kg);
        int updated = service.materializeInferredTypes(7L, Map.of(
                "a", List.of(
                        "https://example.org/ontology#Assembly",
                        "https://example.org/ontology#Component")));

        assertEquals(1, updated);
        ArgumentCaptor<Map<String, Object>> metadataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kg).updateNode(eq("a"), isNull(), isNull(), metadataCaptor.capture());
        Map<String, Object> metadata = metadataCaptor.getValue();
        assertEquals(List.of("Assembly", "Component"), metadata.get("owlInferredTypes"));

        List<?> candidates = assertInstanceOf(List.class, metadata.get("ontology.typeCandidates"));
        assertEquals(2, candidates.size());

        Map<?, ?> assemblyCandidate = assertInstanceOf(Map.class, candidates.get(0));
        assertEquals("Assembly", assemblyCandidate.get("type"));
        assertEquals("owl-rl", assemblyCandidate.get("source"));
        assertEquals(List.of("https://example.org/ontology#Assembly"), assemblyCandidate.get("evidence"));

        Map<?, ?> componentCandidate = assertInstanceOf(Map.class, candidates.get(1));
        assertEquals("Component", componentCandidate.get("type"));
        assertEquals("owl-rl", componentCandidate.get("source"));
        assertEquals(List.of("https://example.org/ontology#Component"), componentCandidate.get("evidence"));
    }

    @Test
    void owlInferredTypeMaterialization_normalizesMapCandidatesAndDeduplicatesOwlRows() throws Exception {
        GraphOntologyBindingService binding = mock(GraphOntologyBindingService.class);
        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        GraphNode entity = entityNode("a", Map.of(
                "entity_type", "Thing",
                "ontology.typeCandidates", Map.of(
                        "Person", 0.35d,
                        "Assembly", Map.of(
                                "confidence", 1.0d,
                                "source", "owl-rl",
                                "basis", "class-subsumption",
                                "evidence", List.of("https://example.org/ontology#Assembly")))));
        when(kg.getNodesByTypeInFactSheet(7L, NodeLevel.ENTITY)).thenReturn(List.of(entity));
        doCallRealMethod().when(kg).updateNodesBatch(anyList());
        when(kg.getNode(eq("a"))).thenReturn(Optional.of(entity));

        OwlReasoningService service = new OwlReasoningService(binding, new OwlOntologyBridge(), kg);
        int updated = service.materializeInferredTypes(7L, Map.of("a", "https://example.org/ontology#Assembly"));

        assertEquals(1, updated);
        ArgumentCaptor<Map<String, Object>> metadataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kg).updateNode(eq("a"), isNull(), isNull(), metadataCaptor.capture());
        List<?> candidates = assertInstanceOf(List.class,
                metadataCaptor.getValue().get("ontology.typeCandidates"));
        assertEquals(2, candidates.size());

        Map<?, ?> personCandidate = candidateByType(candidates, "Person");
        assertEquals("Person", personCandidate.get("type"));
        assertEquals(0.35d, personCandidate.get("confidence"));

        Map<?, ?> owlCandidate = candidateByType(candidates, "Assembly");
        assertEquals("Assembly", owlCandidate.get("type"));
        assertEquals("owl-rl", owlCandidate.get("source"));
        assertEquals("class-subsumption", owlCandidate.get("basis"));
    }

    @Test
    void owlInferredTypeMaterialization_writesCrawlTypeHierarchyMetadata() throws Exception {
        GraphOntologyBindingService binding = mock(GraphOntologyBindingService.class);
        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        GraphNode entity = entityNode("wine-red", Map.of(
                "entity_category", "Wine",
                "entity_type", "RedWine",
                "typeInferenceScore", 0.93d));
        when(kg.getNodesByTypeInFactSheet(7L, NodeLevel.ENTITY)).thenReturn(List.of(entity));
        doCallRealMethod().when(kg).updateNodesBatch(anyList());
        when(kg.getNode(eq("wine-red"))).thenReturn(Optional.of(entity));

        OwlReasoningService service = new OwlReasoningService(binding, new OwlOntologyBridge(), kg);
        int updated = service.materializeInferredTypes(7L, Map.of("wine-red", "https://example.org/ontology#Wine"));

        assertEquals(1, updated);
        ArgumentCaptor<Map<String, Object>> metadataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(kg).updateNode(eq("wine-red"), isNull(), isNull(), metadataCaptor.capture());
        List<?> hierarchy = assertInstanceOf(List.class, metadataCaptor.getValue().get("ontology.typeHierarchy"));
        Map<?, ?> row = assertInstanceOf(Map.class, hierarchy.get(0));
        assertEquals("RedWine", row.get("type"));
        assertEquals("Wine", row.get("parentType"));
        assertEquals(0.93d, row.get("confidence"));
        assertEquals("crawl-schema", row.get("source"));
        assertEquals("entity_type/entity_category", row.get("basis"));
    }

    @Test
    void reason_populatesSchemaSummaryAndEntailmentDecisionTraces() {
        OntologySchema schema = OntologySchema.builder()
                .id("workforce-comp")
                .name("workforce-comp")
                .entityTypes(List.of(
                        EntityTypeDefinition.builder().name("Person").build(),
                        EntityTypeDefinition.builder().name("Employee").parentType("Person").build(),
                        EntityTypeDefinition.builder().name("Assembly").build(),
                        EntityTypeDefinition.builder().name("Part").build()))
                .relationshipTypes(List.of(
                        RelationshipTypeDefinition.builder()
                                .type("CONTAINS")
                                .sourceEntityType("Assembly")
                                .targetEntityType("Part")
                                .transitive(true)
                                .build()))
                .build();

        GraphOntologyBindingService binding = mock(GraphOntologyBindingService.class);
        when(binding.resolveActiveOntology(7L)).thenReturn(Optional.of(schema));

        GraphNode alice = entityNode("alice", Map.of("entity_type", "Employee"));
        GraphNode a = entityNode("a", Map.of("entity_type", "Assembly"));
        GraphNode b = entityNode("b", Map.of("entity_type", "Assembly"));
        GraphNode c = entityNode("c", Map.of("entity_type", "Part"));

        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        when(kg.getNodesByTypeInFactSheet(7L, NodeLevel.ENTITY)).thenReturn(List.of(alice, a, b, c));
        when(kg.getEdgesInFactSheet(7L)).thenReturn(List.of(
                containsEdge("e-ab", a, b),
                containsEdge("e-bc", b, c)));

        OwlReasoningService service = new OwlReasoningService(binding, new OwlOntologyBridge(), kg);
        OwlReasoningResponse response = service.reason(7L);

        assertTrue(response.isOntologyBound());
        assertTrue(response.isConsistent());
        assertNotNull(response.getSchema(), "Schema summary should be populated");
        assertTrue(response.getSchema().getClasses().stream()
                        .anyMatch(cls -> "Employee".equals(cls.getName())
                                && cls.getSuperClasses().contains("Person")
                                && cls.getEntityCount() == 1),
                "Schema summary should expose Employee -> Person subclass axiom and entity count");
        assertTrue(response.getSchema().getObjectProperties().stream()
                        .anyMatch(prop -> "CONTAINS".equals(prop.getName())
                                && "Assembly".equals(prop.getDomain())
                                && "Part".equals(prop.getRange())
                                && prop.getCharacteristics().contains("transitive")),
                "Schema summary should expose CONTAINS domain, range, and transitive characteristic");

        assertNotNull(response.getEntailmentTraces());
        OwlReasoningResponse.EntailmentDecision subclassTrace = response.getEntailmentTraces().stream()
                .filter(d -> "INFERRED_TYPE".equals(d.getKind())
                        && "alice".equals(d.getSubjectId())
                        && "Person".equals(d.getObjectLabel()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected cax-sco trace for alice -> Person; got: "
                        + response.getEntailmentTraces()));
        assertEquals("cax-sco", subclassTrace.getRuleId());
        assertFalse(subclassTrace.getPremises().isEmpty(), "Subclass trace should include premises");
        assertTrue(subclassTrace.getPremises().stream().anyMatch(p -> p.contains("Employee") && p.contains("Person")));

        OwlReasoningResponse.EntailmentDecision transitiveTrace = response.getEntailmentTraces().stream()
                .filter(d -> "INFERRED_RELATION".equals(d.getKind())
                        && "a".equals(d.getSubjectId())
                        && "c".equals(d.getObjectId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected prp-trp trace for a -> c; got: "
                        + response.getEntailmentTraces()));
        assertEquals("prp-trp", transitiveTrace.getRuleId());
        assertTrue(transitiveTrace.getPremises().stream().anyMatch(p -> p.contains("CONTAINS") && p.contains("b")),
                "Transitive trace should include intermediate witness chain through b; got: "
                        + transitiveTrace.getPremises());
    }

    @Test
    void reason_surfacesDisjointClassInconsistencyWithRuleAndPremises() {
        OntologySchema schema = OntologySchema.builder().id("disjoint-test").name("disjoint-test").build();
        OwlOntology tbox = OwlOntology.of(OwlIri.ontologyIri("disjoint-test"))
                .addClass(OwlClass.of(OwlIri.classIri("Human"))
                        .disjointWith(OwlIri.classIri("Machine"))
                        .build())
                .addClass(OwlClass.of(OwlIri.classIri("Machine")).build())
                .build();

        GraphOntologyBindingService binding = mock(GraphOntologyBindingService.class);
        when(binding.resolveActiveOntology(9L)).thenReturn(Optional.of(schema));
        OwlOntologyBridge bridge = mock(OwlOntologyBridge.class);
        when(bridge.toOwlOntology(schema)).thenReturn(tbox);

        GraphNode cyborg = entityNode("cyborg-1", Map.of(
                "entity_type", "Human",
                "additionalTypes", List.of("Machine")));
        KnowledgeGraphService kg = mock(KnowledgeGraphService.class);
        when(kg.getNodesByTypeInFactSheet(9L, NodeLevel.ENTITY)).thenReturn(List.of(cyborg));
        when(kg.getEdgesInFactSheet(9L)).thenReturn(List.of());

        OwlReasoningService service = new OwlReasoningService(binding, bridge, kg);
        OwlReasoningResponse response = service.reason(9L);

        assertFalse(response.isConsistent());
        assertEquals(1, response.getInconsistencies().size());
        OwlReasoningResponse.InconsistencyEntry entry = response.getInconsistencies().get(0);
        assertEquals("cax-dw", entry.getRuleId());
        assertEquals("cyborg-1", entry.getEntityId());
        assertFalse(entry.getPremises().isEmpty());
        assertTrue(response.getEntailmentTraces().stream()
                .anyMatch(d -> "INCONSISTENCY".equals(d.getKind())
                        && "cax-dw".equals(d.getRuleId())
                        && "cyborg-1".equals(d.getSubjectId())));
        assertTrue(response.getSchema().getClasses().stream()
                .anyMatch(c -> "Human".equals(c.getName()) && c.getDisjointWith().contains("Machine")));
    }

    private static Map<?, ?> candidateByType(List<?> candidates, String type) {
        Map<?, ?> found = null;
        for (Object candidate : candidates) {
            Map<?, ?> map = assertInstanceOf(Map.class, candidate);
            if (type.equals(map.get("type"))) {
                found = map;
                break;
            }
        }
        assertNotNull(found, "Expected candidate with type=" + type);
        return found;
    }

    private static GraphNode entityNode(String id) {
        return entityNode(id, Map.of("entity_type", "Thing"));
    }

    private static GraphNode entityNode(String id, Map<String, Object> metadata) {
        GraphNode node = mock(GraphNode.class);
        when(node.getNodeId()).thenReturn(id);
        when(node.getMetadata()).thenReturn(metadata);
        return node;
    }

    private static GraphEdge containsEdge(String id, GraphNode source, GraphNode target) {
        // Real edge: relationType carries the semantic ontology relationship ("CONTAINS"),
        // distinct from the structural EdgeType — this is what buildAbox keys the ABox edge on.
        return GraphEdge.builder()
                .edgeId(id)
                .sourceNode(source)
                .targetNode(target)
                .edgeType(EdgeType.CONTAINS)
                .relationType("CONTAINS")
                .build();
    }

    private static GraphEdge relationEdge(String id, GraphNode source, GraphNode target, String relationType) {
        return GraphEdge.builder()
                .edgeId(id)
                .sourceNode(source)
                .targetNode(target)
                .edgeType(EdgeType.HIERARCHICAL)
                .relationType(relationType)
                .build();
    }
}
