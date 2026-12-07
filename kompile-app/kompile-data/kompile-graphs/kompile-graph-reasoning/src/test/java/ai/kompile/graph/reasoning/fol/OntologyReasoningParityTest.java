/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.graph.reasoning.fol;

import ai.kompile.graph.reasoning.discovery.RelationCandidateDiscovery;
import ai.kompile.graph.reasoning.fol.grounding.DefaultKbVerifier;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine.DatalogRule;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine.RuleAtom;
import ai.kompile.graph.reasoning.fol.grounding.VerifyResult;
import ai.kompile.graph.reasoning.fol.materialization.ForwardChainingMaterializer;
import ai.kompile.graph.reasoning.mebn.EntityType;
import ai.kompile.graph.reasoning.mebn.MFrag;
import ai.kompile.graph.reasoning.mebn.MTheory;
import ai.kompile.graph.reasoning.mebn.RandomVariable;
import ai.kompile.graph.reasoning.mebn.logic.Constraints;
import ai.kompile.graph.reasoning.mebn.logic.LogicalConstraint;
import ai.kompile.graph.reasoning.mebn.type.TypeHierarchy;
import ai.kompile.graph.reasoning.mebn.type.TypeRegistry;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlClass;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlObjectProperty;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlTurtleWriter;
import ai.kompile.graph.reasoning.mebn.type.owl.TableMemberOntologyBridge;
import ai.kompile.graph.reasoning.model.FuzzyTypeMembership;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.MutableReasoningGraph;
import ai.kompile.graph.reasoning.psl.GraphPslProgramBuilder;
import ai.kompile.graph.reasoning.psl.HlMrfMapInference;
import ai.kompile.graph.reasoning.psl.OntologicalConstraintBuilder;
import ai.kompile.graph.reasoning.psl.PslProgram;
import ai.kompile.graph.reasoning.query.GraphQueryEngine;
import ai.kompile.graph.reasoning.resolution.UnifiedGraphEntityResolver;
import ai.kompile.graph.reasoning.subgraph.SubgraphMaterializer;
import ai.kompile.graph.reasoning.subgraph.SubgraphSpec;
import ai.kompile.graph.reasoning.subgraph.SubgraphView;
import ai.kompile.graph.reasoning.tms.ContradictionDetector;
import ai.kompile.graph.reasoning.tms.ProbabilisticContradictionDetector;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OntologyReasoningParityTest {

    private static final String BASE = "https://kompile.ai/kg/test/";

    private static OwlOntology sampleOntology() {
        return OwlOntology.of(BASE + "ontology")
                .addClass(OwlClass.of(BASE + "Agent").build())
                .addClass(OwlClass.of(BASE + "Person")
                        .subClassOf(BASE + "Agent")
                        .disjointWith(BASE + "Organization")
                        .build())
                .addClass(OwlClass.of(BASE + "Engineer")
                        .subClassOf(BASE + "Person")
                        .build())
                .addClass(OwlClass.of(BASE + "Organization")
                        .subClassOf(BASE + "Agent")
                        .disjointWith(BASE + "Person")
                        .build())
                .addObjectProperty(OwlObjectProperty.of(BASE + "primaryEmployer")
                        .domain(BASE + "Person")
                        .range(BASE + "Organization")
                        .functional(true)
                        .build())
                .build();
    }

    private static UnifiedGraph graphWithOntology(OwlOntology ontology) {
        UnifiedGraph graph = new UnifiedGraph();
        graph.putArtifactText(TableMemberOntologyBridge.ONTOLOGY_ARTIFACT,
                new OwlTurtleWriter().write(ontology));
        return graph;
    }

    @Test
    @DisplayName("ReasoningGraphKnowledgeBase and Constraints propagate hierarchy subsumption and fuzzy degrees")
    void knowledgeBaseHierarchyAndFuzzyConstraints() {
        OwlOntology ontology = sampleOntology();
        UnifiedGraph graph = graphWithOntology(ontology);
        graph.addEntity(GraphEntity.builder("alice").type("Engineer").label("Alice").build());
        graph.addEntity(GraphEntity.builder("bob").type("Entity").label("Bob")
                .fuzzyType("Engineer", 0.72, "classifier")
                .build());

        ReasoningGraphKnowledgeBase kb = ReasoningGraphKnowledgeBase.withOntology(graph);

        assertTrue(kb.getEntitiesOfType("Person").contains("alice"));
        assertTrue(kb.getEntitiesOfType("Agent").contains("alice"));
        assertFalse(kb.getEntitiesOfType("Person").contains("bob"));
        assertEquals(0.72, kb.getEntityTypeDegree("bob", "Engineer"), 1e-6);
        assertEquals(0.72, kb.getEntityTypeDegree("bob", "Person"), 1e-6);
        assertEquals(0.72, kb.getEntityTypeDegree("bob", "Agent"), 1e-6);
        assertTrue(kb.getEntitiesOfType("Person", 0.7).contains("bob"));
        assertFalse(kb.getEntitiesOfType("Person", 0.8).contains("bob"));

        LogicalConstraint fuzzyPerson = Constraints.hasFuzzyType("X", "Person", 0.7);
        assertTrue(fuzzyPerson.evaluate(kb, Map.of("X", "bob")));
        assertEquals(0.72, fuzzyPerson.evaluateDegree(kb, Map.of("X", "bob")), 1e-6);

        LogicalConstraint combined = Constraints.and(
                Constraints.hasType("X", "Person"),
                Constraints.not(Constraints.hasType("X", "Organization")));
        assertEquals(0.72, combined.evaluateDegree(kb, Map.of("X", "bob")), 1e-6);
    }

    @Test
    @DisplayName("EntailmentEngine.entailFromMebn wires TypeHierarchy subsumption for SSBN grounding")
    void entailmentEngineMebnSubsumption() {
        OwlOntology ontology = sampleOntology();
        UnifiedGraph graph = graphWithOntology(ontology);
        graph.addEntity(GraphEntity.builder("alice").type("Engineer").label("Alice").build());

        MTheory theory = new MTheory("SubsumptionEntailment");
        EntityType person = new EntityType("Person");
        theory.addEntityType(person);
        MFrag frag = new MFrag("PersonFrag");
        frag.addResidentNode(RandomVariable.unary("IsActive", "x", person, RandomVariable.NodeRole.RESIDENT));
        frag.addContextConstraint(Constraints.hasType("x", "Person"));
        theory.addMFrag(frag);

        List<EntailmentRecord> records = EntailmentEngine.entailFromMebn(graph, new FindingStore(), theory);
        assertTrue(records.stream().anyMatch(r -> r.groundedRvOrAtomKey().contains("IsActive(alice)")),
                "Engineer alice must ground Person MFrag via EntailmentEngine TypeHierarchy wiring");
    }

    @Test
    @DisplayName("FolInferenceService emits fuzzy + binary Type atoms and evaluates graded constraints")
    void folInferenceFuzzyAndBinaryTypeAtoms() {
        OwlOntology ontology = sampleOntology();
        UnifiedGraph graph = graphWithOntology(ontology);
        graph.addEntity(GraphEntity.builder("alice").type("Engineer").label("Alice")
                .fuzzyType("Leader", 0.65, "classifier")
                .build());

        FolRule rule = FolRule.builder("fuzzy_leader_rule")
                .weight(2.0)
                .entityTypeScope("Person")
                .antecedent(Constraints.hasFuzzyType("X", "Leader", 0.5))
                .consequent(Constraints.hasType("X", "Agent"))
                .build();

        FolInferenceService service = new FolInferenceService();
        PslProgram program = service.buildProgram(graph, FolRuleSet.named("test").add(rule).build());

        assertEquals(0.65, program.value("Type_Leader(n0)"), 1e-6);
        assertEquals(0.65, program.value("Type(n0, Leader)"), 1e-6);
        assertEquals(1.0, program.value("Type(n0, Engineer)"), 1e-6);
        assertEquals(0.65, program.value("Ante_fuzzy_leader_rule(n0)"), 1e-6);
        assertEquals(1.0, program.value("Cons_fuzzy_leader_rule(n0)"), 1e-6);
    }

    @Test
    @DisplayName("GraphPslProgramBuilder.ontology wires OntologicalConstraintBuilder rules over Type(X, T)")
    void graphPslProgramBuilderOntologyConstraints() {
        OwlOntology ontology = sampleOntology();
        MutableReasoningGraph graph = new MutableReasoningGraph()
                .addEntity(GraphEntity.builder("bad")
                        .type("Person")
                        .additionalType("Organization")
                        .label("Bad")
                        .build());

        PslProgram program = new GraphPslProgramBuilder()
                .ontology(ontology)
                .build(graph);

        assertEquals(1.0, program.value("Type(n0, Person)"), 1e-6);
        assertEquals(1.0, program.value("Type(n0, Organization)"), 1e-6);
        HlMrfMapInference.Result result = HlMrfMapInference.solve(program);
        assertFalse(result.hardViolations().isEmpty(),
                "Disjoint Person + Organization entity must violate hard ontological PSL constraint");
        assertTrue(OntologicalConstraintBuilder.fromOntology(ontology).buildRules().size() >= 3);
    }

    @Test
    @DisplayName("TypeConstraintFolRuleCompiler compiles isA subsumption rules")
    void typeConstraintCompilerEmitsSubsumption() {
        TypeRegistry registry = new TypeRegistry()
                .declare("Person")
                .declare("Engineer")
                .subtype("Engineer", "Person");
        TypeHierarchy hierarchy = registry.buildFor(new MutableReasoningGraph()
                .addEntity(GraphEntity.builder("alice").type("Engineer").build()));

        FolRuleSet rules = TypeConstraintFolRuleCompiler.compile(hierarchy);
        assertTrue(rules.rules().stream().anyMatch(r -> r.name().equals("schema_subclass_Engineer_Person")));
    }

    @Test
    @DisplayName("UnifiedGraphEntityResolver preserves additionalTypes and merges fuzzyTypes without data loss")
    void entityResolverPreservesAdditionalAndFuzzyTypes() {
        UnifiedGraph graph = new UnifiedGraph();
        graph.addEntity(GraphEntity.builder("e1")
                .type("Person")
                .label("Alice Smith")
                .tag("semantic")
                .attribute("provenance", "unified-corpus-extraction")
                .attribute("email", "alice@example.com")
                .additionalType("Author")
                .fuzzyType("Researcher", 0.6, "src1")
                .fuzzyType("Mentor", 0.7, "src1")
                .build());
        graph.addEntity(GraphEntity.builder("e2")
                .type("Person")
                .label("Alice Smith")
                .tag("semantic")
                .attribute("provenance", "unified-corpus-extraction")
                .attribute("emailAddress", "alice@example.com")
                .additionalType("Speaker")
                .fuzzyType("Researcher", 0.9, "src2")
                .fuzzyType("Advisor", 0.8, "src2")
                .build());

        UnifiedGraphEntityResolver.Result resolved = new UnifiedGraphEntityResolver()
                .resolve(graph, UnifiedGraphEntityResolver.Config.defaults());
        assertEquals(1, resolved.graph().entityCount());
        GraphEntity merged = resolved.graph().entities().iterator().next();

        assertTrue(merged.hasTypeMembership("Person"));
        assertTrue(merged.hasTypeMembership("Author"), "Must preserve additionalTypes from first entity");
        assertTrue(merged.hasTypeMembership("Speaker"), "Must preserve additionalTypes from merged entity");
        assertEquals(0.9, merged.typeMembershipDegree("Researcher"), 1e-6, "Must max-merge fuzzy degree");
        assertEquals(0.7, merged.typeMembershipDegree("Mentor"), 1e-6);
        assertEquals(0.8, merged.typeMembershipDegree("Advisor"), 1e-6);
    }

    @Test
    @DisplayName("ContradictionDetector and DefaultKbVerifier enforce OWL disjointWith, subClassOf, and functional properties")
    void contradictionDetectorAndVerifierOntologySupport() {
        OwlOntology ontology = sampleOntology();
        FactStore fs = new FactStore();
        fs.assertFact(Fact.observed("Engineer(alice)", "test"));
        fs.assertFact(Fact.observed("Organization(alice)", "test"));
        fs.assertFact(Fact.observed("primaryEmployer(alice, acme)", "test"));
        fs.assertFact(Fact.observed("primaryEmployer(alice, globex)", "test"));

        List<ContradictionDetector.Pair<Fact, Fact>> contradictions =
                ContradictionDetector.findFactContradictions(fs, ontology);
        assertTrue(contradictions.stream().anyMatch(p ->
                (p.first().atomKey().equals("Engineer(alice)") && p.second().atomKey().equals("Organization(alice)"))
                        || (p.first().atomKey().equals("Organization(alice)") && p.second().atomKey().equals("Engineer(alice)"))),
                "Subclass-closed owl:disjointWith contradiction must be detected");
        assertTrue(contradictions.stream().anyMatch(p ->
                p.first().atomKey().startsWith("primaryEmployer(") && p.second().atomKey().startsWith("primaryEmployer(")),
                "OWL functional property conflict must be detected");

        FactStore cleanFs = new FactStore();
        cleanFs.assertFact(Fact.observed("Engineer(alice)", "test"));
        cleanFs.assertFact(Fact.observed("primaryEmployer(alice, acme)", "test"));
        DefaultKbVerifier verifier = new DefaultKbVerifier(new InMemoryInferredFactStore(), cleanFs)
                .withOntology(ontology);

        VerifyResult superType = verifier.verify("Person(alice)");
        assertEquals(VerifyResult.Status.SUPPORTED, superType.status());

        VerifyResult disjointType = verifier.verify("Organization(alice)");
        assertEquals(VerifyResult.Status.REFUTED, disjointType.status());
        assertTrue(disjointType.refutationBasis().startsWith("owl-disjoint-type:"));

        VerifyResult functionalConflict = verifier.verify("primaryEmployer(alice, globex)");
        assertEquals(VerifyResult.Status.REFUTED, functionalConflict.status());
    }

    @Test
    @DisplayName("ProbabilisticContradictionDetector detects soft fuzzy disjoint-type conflicts")
    void probabilisticOntologyTypeContradictions() {
        OwlOntology ontology = sampleOntology();
        MutableReasoningGraph graph = new MutableReasoningGraph()
                .addEntity(GraphEntity.builder("ambig")
                        .type("Entity")
                        .fuzzyType("Engineer", 0.8, "clf")
                        .fuzzyType("Organization", 0.75, "clf")
                        .build())
                .addEntity(GraphEntity.builder("multi")
                        .type("Engineer")
                        .fuzzyType("Person", 0.9, "clf")
                        .build());

        List<ProbabilisticContradictionDetector.ProbabilisticContradiction> conflicts =
                ProbabilisticContradictionDetector.detectOntologyTypeContradictions(graph, ontology);
        assertEquals(1, conflicts.size());
        assertEquals("ambig", conflicts.get(0).entityId());
    }

    @Test
    @DisplayName("ForwardChainingMaterializer.materializeSoft propagates sub-0.5 fuzzy facts and materializeAndAssert re-asserts")
    void forwardChainingSoftAndAssertFix() {
        FactStore fs = new FactStore();
        fs.assertFact(new Fact("Engineer(alice)", 0.4, "fuzzy", Instant.now(), false));
        List<DatalogRule> rules = List.of(
                new DatalogRule(
                        "Person", List.of("?X"),
                        List.of(new RuleAtom("Engineer", List.of("?X"), false))));

        InMemoryInferredFactStore sink = new InMemoryInferredFactStore();
        ForwardChainingMaterializer mat = new ForwardChainingMaterializer();
        mat.materializeSoft(fs, rules, sink);

        InferredFact derived = sink.latest("Person(alice)").orElseThrow();
        assertEquals(0.4, derived.confidence(), 1e-6);

        FactStore crispFs = new FactStore();
        crispFs.assertFact(Fact.observed("Engineer(bob)", "obs"));
        InMemoryInferredFactStore sink2 = new InMemoryInferredFactStore();
        mat.materializeAndAssert(crispFs, rules, sink2);
        assertTrue(crispFs.factFor("Person(bob)").isPresent(),
                "materializeAndAssert must re-assert derived deductive facts into FactStore");
    }

    @Test
    @DisplayName("InferredFactMaterializer materializes Type_ unary facts as additionalTypes or fuzzyTypes")
    void inferredFactMaterializerTypes() {
        MutableReasoningGraph graph = new MutableReasoningGraph()
                .addEntity(GraphEntity.builder("alice").type("Entity").label("Alice").build());

        InferredFact crispType = new InferredFact("Type_Person(alice)", 1.0, 1.0,
                List.of(), List.of("r1"), "run1", 1L, Instant.now());
        InferredFact softType = new InferredFact("Type_Leader(alice)", 0.75, 0.75,
                List.of(), List.of("r2"), "run1", 2L, Instant.now());

        InferredFactMaterializer.materialize(List.of(crispType, softType), graph);
        GraphEntity updated = graph.entity("alice").orElseThrow();

        assertTrue(updated.hasTypeMembership("Person"));
        assertEquals(0.75, updated.typeMembershipDegree("Leader"), 1e-6);
    }

    @Test
    @DisplayName("UnifiedGraph, SubgraphMaterializer, GraphQueryEngine, and RelationCandidateDiscovery respect ontology and fuzzy types")
    void surroundingGraphConsumersParity() {
        OwlOntology ontology = sampleOntology();
        UnifiedGraph graph = graphWithOntology(ontology);
        graph.addEntity(GraphEntity.builder("alice").type("Engineer").label("Alice")
                .fuzzyType("Mentor", 0.8, "clf")
                .build());
        graph.addEntity(GraphEntity.builder("acme").type("Organization").label("Acme Corp").build());
        graph.addRelation("r1", "alice", "acme", "COLLABORATES_WITH", 0.9);

        // UnifiedGraph fuzzy parity
        assertTrue(graph.allTypes().contains("Mentor"));
        assertEquals(1, graph.entitiesOfType("Mentor", 0.75).size());
        assertTrue(graph.facts().stream().anyMatch(f ->
                f.atomKey().equals("Mentor(alice)") && !f.hard() && Math.abs(f.value() - 0.8) < 1e-6));

        // SubgraphMaterializer seeds by supertype (Person matches Engineer) and fuzzy type (Mentor)
        SubgraphView personSub = new SubgraphMaterializer().materialize(graph,
                SubgraphSpec.builder().seedEntityType("Person").radius(0).build());
        assertTrue(personSub.graph().containsEntity("alice"));

        SubgraphView mentorSub = new SubgraphMaterializer().materialize(graph,
                SubgraphSpec.builder().seedEntityType("Mentor").radius(0).build());
        assertTrue(mentorSub.graph().containsEntity("alice"));

        // GraphQueryEngine surfaces fuzzyTypeMemberships & schema fuzzyEntityTypes
        GraphQueryEngine engine = new GraphQueryEngine();
        GraphQueryEngine.Result schema = engine.query(graph, GraphQueryEngine.Query.schema());
        @SuppressWarnings("unchecked")
        Map<String, Integer> fuzzyCounts = (Map<String, Integer>) schema.data().get("fuzzyEntityTypes");
        assertEquals(1, fuzzyCounts.get("Mentor"));

        GraphQueryEngine.Result search = engine.query(graph, GraphQueryEngine.Query.search("Mentor"));
        assertFalse(search.entities().isEmpty());
        assertEquals("alice", search.entities().get(0).id());
        assertTrue(search.entities().get(0).fuzzyTypeMemberships().contains(
                FuzzyTypeMembership.of("Mentor", 0.8, "clf")));

        // RelationCandidateDiscovery matches subtypes via ontology hierarchy
        RelationCandidateDiscovery.RelationProfile profile = RelationCandidateDiscovery.RelationProfile
                .builder("WORKS_AT")
                .sourceTypes("Person")
                .targetTypes("Organization")
                .minScore(0.0)
                .build();
        List<RelationCandidateDiscovery.Candidate> candidates = RelationCandidateDiscovery.discover(graph, profile);
        assertEquals(1, candidates.size());
        assertEquals("alice", candidates.get(0).sourceId());
        assertEquals("acme", candidates.get(0).targetId());
    }
}
