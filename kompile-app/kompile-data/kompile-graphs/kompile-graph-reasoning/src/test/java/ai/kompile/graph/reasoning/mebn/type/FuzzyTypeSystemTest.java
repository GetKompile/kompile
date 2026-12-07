/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.graph.reasoning.mebn.type;

import ai.kompile.graph.reasoning.fol.MebnInferenceService;
import ai.kompile.graph.reasoning.mebn.EntityType;
import ai.kompile.graph.reasoning.mebn.MFrag;
import ai.kompile.graph.reasoning.mebn.MTheory;
import ai.kompile.graph.reasoning.mebn.RandomVariable;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlClass;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlObjectProperty;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlRlReasoner;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlRlResult;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlTurtleWriter;
import ai.kompile.graph.reasoning.mebn.type.owl.TableMemberOntologyBridge;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.model.MutableReasoningGraph;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import ai.kompile.graph.reasoning.unified.UnifiedGraphArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FuzzyTypeSystemTest {

    @Test
    void typeHierarchyPropagatesCrispAndFuzzyDegreesUpIsAChain() {
        MutableReasoningGraph graph = new MutableReasoningGraph();
        graph.addEntity(GraphEntity.builder("alice")
                .type("Employee")
                .additionalType("Mentor")
                .build());
        graph.addEntity(GraphEntity.builder("bob")
                .type("Contractor")
                .fuzzyType("Employee", 0.75, "llm")
                .build());

        TypeRegistry registry = new TypeRegistry()
                .declare("Agent")
                .declare("Person").subtype("Person", "Agent")
                .declare("Employee").subtype("Employee", "Person")
                .declare("Contractor").subtype("Contractor", "Agent");

        TypeHierarchy hierarchy = registry.buildFor(graph);

        // Crisp multi-type membership preserved; fuzzy member is NOT promoted to crisp set.
        assertEquals(Set.of("alice"), hierarchy.membersOf("Employee"));
        assertEquals(Set.of("alice"), hierarchy.membersOf("Mentor"));
        assertEquals(Set.of("alice"), hierarchy.entitiesOfType("Person", true));

        // Graded fuzzy membership propagates upward through Employee -> Person -> Agent.
        assertEquals(0.75, hierarchy.membershipDegree("bob", "Employee"), 1e-9);
        assertEquals(0.75, hierarchy.membershipDegree("bob", "Person"), 1e-9);
        assertEquals(1.0, hierarchy.membershipDegree("bob", "Agent"), 1e-9);

        Map<String, Double> personFuzzy = hierarchy.fuzzyMembersOf("Person", 0.7, true);
        assertEquals(Set.of("alice", "bob"), personFuzzy.keySet());
        assertEquals(1.0, personFuzzy.get("alice"), 1e-9);
        assertEquals(0.75, personFuzzy.get("bob"), 1e-9);
    }

    @Test
    void relationConstraintSupportsSubtypesAndFuzzySatisfactionDegree() {
        MutableReasoningGraph graph = new MutableReasoningGraph();
        graph.addEntity(GraphEntity.builder("alice").type("Employee").build());
        graph.addEntity(GraphEntity.builder("bob").type("Entity").fuzzyType("Employee", 0.65, "llm").build());
        graph.addEntity(GraphEntity.builder("acme").type("Company").build());
        graph.addRelation(GraphRelation.builder("r1", "alice", "acme").type("WORKS_AT").build());

        TypeRegistry registry = new TypeRegistry()
                .declare("Person")
                .declare("Employee").subtype("Employee", "Person")
                .declare("Organization")
                .declare("Company").subtype("Company", "Organization");
        TypeHierarchy hierarchy = registry.buildFor(graph);

        TypeConstraint.RelationConstraint worksAt =
                new TypeConstraint.RelationConstraint("WORKS_AT", "Person", "Organization");

        assertTrue(worksAt.isSatisfiedBy(graph, hierarchy));
        assertEquals(1.0, worksAt.satisfactionDegree(graph, hierarchy), 1e-9);

        graph.addRelation(GraphRelation.builder("r2", "bob", "acme").type("WORKS_AT").build());
        assertFalse(worksAt.isSatisfiedBy(graph, hierarchy));
        assertEquals(0.65, worksAt.satisfactionDegree(graph, hierarchy), 1e-9);
    }

    @Test
    void owlRlReasonerPropagatesFuzzyTypesAndMaterializesOntoUnifiedGraph() {
        OwlOntology ontology = OwlOntology.of("urn:test:org")
                .addClass(OwlClass.of("urn:test:org#Agent").build())
                .addClass(OwlClass.of("urn:test:org#Person").subClassOf("urn:test:org#Agent").build())
                .addClass(OwlClass.of("urn:test:org#Employee").subClassOf("urn:test:org#Person").build())
                .addClass(OwlClass.of("urn:test:org#Organization").build())
                .addObjectProperty(OwlObjectProperty.of("urn:test:org#WORKS_AT")
                        .domain("urn:test:org#Employee")
                        .range("urn:test:org#Organization")
                        .build())
                .build();

        UnifiedGraph graph = new UnifiedGraph().graphId("fuzzy-owl");
        graph.addEntity(GraphEntity.builder("alice").type("Employee").build());
        graph.addEntity(GraphEntity.builder("bob")
                .type("Unknown")
                .fuzzyType("Employee", 0.72, "samediff")
                .build());

        OwlRlResult result = TableMemberOntologyBridge.materializeInferredTypes(graph, ontology);
        assertTrue(result.inferredTypeCandidates().getOrDefault("alice", List.of())
                .contains("urn:test:org#Person"));
        assertEquals(0.72, result.inferredFuzzyTypes()
                .getOrDefault("bob", Map.of())
                .getOrDefault("urn:test:org#Person", 0.0), 1e-9);
        assertEquals(0.72, result.inferredFuzzyTypes()
                .getOrDefault("bob", Map.of())
                .getOrDefault("urn:test:org#Agent", 0.0), 1e-9);

        GraphEntity aliceAfter = graph.entity("alice").orElseThrow();
        assertTrue(aliceAfter.hasTypeMembership("Person"));
        assertTrue(aliceAfter.hasTypeMembership("Agent"));

        GraphEntity bobAfter = graph.entity("bob").orElseThrow();
        assertFalse(bobAfter.hasTypeMembership("Person"), "Fuzzy entailment must stay fuzzy, not crisp");
        assertEquals(0.72, bobAfter.typeMembershipDegree("Person"), 1e-9);
        assertEquals(0.72, bobAfter.typeMembershipDegree("Agent"), 1e-9);
    }

    @Test
    void unifiedGraphRoundTripsFuzzyTypesAcrossSaveAndArchive(@TempDir Path tempDir) throws Exception {
        UnifiedGraph graph = new UnifiedGraph().graphId("roundtrip-fuzzy");
        graph.addEntity(GraphEntity.builder("e1")
                .type("Person")
                .additionalType("Author")
                .fuzzyType("Founder", 0.84, "llm")
                .build());
        Path file = tempDir.resolve("fuzzy.kgraph");
        graph.save(file);

        UnifiedGraph loaded = UnifiedGraph.load(file);
        GraphEntity e1 = loaded.entity("e1").orElseThrow();
        assertEquals(Set.of("Person", "Author"), e1.typeMemberships());
        assertEquals(0.84, e1.typeMembershipDegree("Founder"), 1e-9);
        assertFalse(e1.hasTypeMembership("Founder"));

        try (UnifiedGraphArchive archive = UnifiedGraphArchive.open(file);
             UnifiedGraphArchive.EntityCursor cursor = archive.openEntities()) {
            GraphEntity archived = null;
            GraphEntity next;
            while ((next = cursor.next()) != null) {
                if ("e1".equals(next.id())) {
                    archived = next;
                    break;
                }
            }
            assertTrue(archived != null);
            assertEquals(0.84, archived.typeMembershipDegree("Founder"), 1e-9);
            assertFalse(archived.hasTypeMembership("Founder"));
        }
    }

    @Test
    void mebnInferenceAutoWiresOntologyTypeHierarchyForSubsumptionGrounding() {
        OwlOntology ontology = OwlOntology.of("urn:test:mebn")
                .addClass(OwlClass.of("urn:test:mebn#Person").build())
                .addClass(OwlClass.of("urn:test:mebn#Employee").subClassOf("urn:test:mebn#Person").build())
                .build();

        UnifiedGraph graph = new UnifiedGraph().graphId("mebn-subsumption");
        graph.putArtifactText(TableMemberOntologyBridge.ONTOLOGY_ARTIFACT, new OwlTurtleWriter().write(ontology));
        graph.addEntity(GraphEntity.builder("alice").type("Person").build());
        graph.addEntity(GraphEntity.builder("bob").type("Employee").build());

        EntityType personType = EntityType.fromGraph(graph, "Person");
        MFrag frag = new MFrag("ActiveFrag");
        frag.addResidentNode(RandomVariable.unary("isActive", personType, RandomVariable.NodeRole.RESIDENT));
        MTheory theory = new MTheory("SubsumptionTheory");
        theory.addEntityType(personType);
        theory.addMFrag(frag);

        Map<String, Double> posteriors = new MebnInferenceService().infer(graph, theory, Map.of());
        assertTrue(posteriors.containsKey("isActive(alice)"));
        assertTrue(posteriors.containsKey("isActive(bob)"),
                "Employee bob should ground under Person RV via ontology TypeHierarchy subsumption");
    }
}
