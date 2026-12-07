/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.graph.reasoning.local;

import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine.DatalogRule;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine.RuleAtom;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlClass;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlTurtleWriter;
import ai.kompile.graph.reasoning.mebn.type.owl.TableMemberOntologyBridge;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.unified.MiniJson;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalOntologyReasoningParityTest {

    private static final String BASE = "https://kompile.ai/kg/local-test/";

    private static OwlOntology sampleOntology() {
        return OwlOntology.of(BASE + "ontology")
                .addClass(OwlClass.of(BASE + "Person")
                        .disjointWith(BASE + "Organization")
                        .build())
                .addClass(OwlClass.of(BASE + "Engineer")
                        .subClassOf(BASE + "Person")
                        .build())
                .addClass(OwlClass.of(BASE + "Organization")
                        .disjointWith(BASE + "Person")
                        .build())
                .build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String json) {
        return (Map<String, Object>) MiniJson.parse(json);
    }

    @Test
    @DisplayName("LocalKbState projects fuzzy types, runs OWL RL, and uses Viterbi soft Datalog")
    void localKbStateFuzzyOwlAndViterbiParity() {
        UnifiedGraph g = new UnifiedGraph();
        g.putArtifactText(TableMemberOntologyBridge.ONTOLOGY_ARTIFACT,
                new OwlTurtleWriter().write(sampleOntology()));
        g.addEntity(GraphEntity.builder("alice")
                .type("Engineer")
                .label("Alice")
                .fuzzyType("Mentor", 0.72, "classifier")
                .build());
        g.addEntity(GraphEntity.builder("bob")
                .type("Entity")
                .label("Bob")
                .fuzzyType("Candidate", 0.4, "classifier")
                .build());

        List<DatalogRule> rules = List.of(
                new DatalogRule("Eligible", List.of("?X"),
                        List.of(new RuleAtom("Candidate", List.of("?X"), false))));
        g.putArtifact(DatalogRulesBundle.ARTIFACT_KEY,
                DatalogRulesBundle.toJson(rules).getBytes(StandardCharsets.UTF_8));

        LocalReasoningSession session = LocalReasoningSession.of(g);
        LocalToolDispatcher dispatcher = LocalToolDispatcher.create();

        // OWL RL entailed Person(alice) from Engineer(alice)
        Map<String, Object> personVerify = parse(dispatcher.dispatch(session, "ask_graph_verify",
                "{\"atom\":\"Person(alice)\"}"));
        assertEquals("SUPPORTED", personVerify.get("verdict"));

        // Fuzzy type Mentor(alice) at 0.72 is verifiable
        Map<String, Object> mentorVerify = parse(dispatcher.dispatch(session, "ask_graph_verify",
                "{\"atom\":\"Mentor(alice)\"}"));
        assertEquals("SUPPORTED", mentorVerify.get("verdict"));
        assertEquals(0.72, ((Number) mentorVerify.get("confidence")).doubleValue(), 1e-6);

        // Disjoint Organization(alice) is refuted by OWL ontology
        Map<String, Object> orgVerify = parse(dispatcher.dispatch(session, "ask_graph_verify",
                "{\"atom\":\"Organization(alice)\"}"));
        assertEquals("REFUTED", orgVerify.get("verdict"));

        // Viterbi soft Datalog propagated sub-0.5 Candidate(bob)=0.4 -> Eligible(bob)=0.4
        var derived = session.kbState().inferredFactStore().latest("Eligible(bob)");
        assertTrue(derived.isPresent(), "Sub-0.5 fuzzy fact must propagate via soft Viterbi Datalog");
        assertEquals(0.4, derived.get().confidence(), 1e-6);
    }

    @Test
    @DisplayName("GroundingHandlers.ask_graph_assert persists unary crisp and fuzzy types across reprime and checks OWL disjointness")
    void groundingHandlersUnaryPersistenceAndDisjointContradiction() {
        UnifiedGraph g = new UnifiedGraph();
        g.putArtifactText(TableMemberOntologyBridge.ONTOLOGY_ARTIFACT,
                new OwlTurtleWriter().write(sampleOntology()));
        g.addEntity(GraphEntity.builder("alice").type("Engineer").label("Alice").build());

        LocalReasoningSession session = LocalReasoningSession.of(g);
        LocalToolDispatcher dispatcher = LocalToolDispatcher.create();

        // Assert fuzzy unary type -> persists across reprime
        dispatcher.dispatch(session, "ask_graph_assert",
                "{\"atom\":\"Advisor(alice)\",\"value\":0.75,\"source\":\"user\"}");
        session.reprimeKb();
        assertEquals(0.75, session.graph().entity("alice").orElseThrow().typeMembershipDegree("Advisor"), 1e-6);
        Map<String, Object> advisorVerify = parse(dispatcher.dispatch(session, "ask_graph_verify",
                "{\"atom\":\"Advisor(alice)\"}"));
        assertEquals("SUPPORTED", advisorVerify.get("verdict"));

        // Assert disjoint crisp type -> surfaces OWL disjointWith contradiction
        Map<String, Object> disjointAssert = parse(dispatcher.dispatch(session, "ask_graph_assert",
                "{\"atom\":\"Organization(alice)\",\"value\":1.0,\"source\":\"user\"}"));
        @SuppressWarnings("unchecked")
        List<Object> contradictions = (List<Object>) disjointAssert.get("contradictions");
        assertNotNull(contradictions);
        assertFalse(contradictions.isEmpty(),
                "Asserting disjoint Organization(alice) on Engineer alice must report contradiction");
    }

    @Test
    @DisplayName("CoreHandlers serializes fuzzyTypes in query responses")
    void coreHandlersSerializesFuzzyTypes() {
        UnifiedGraph g = new UnifiedGraph();
        g.addEntity(GraphEntity.builder("alice")
                .type("Engineer")
                .label("Alice")
                .fuzzyType("Mentor", 0.85, "clf")
                .build());

        LocalReasoningSession session = LocalReasoningSession.of(g);
        LocalToolDispatcher dispatcher = LocalToolDispatcher.create();
        Map<String, Object> query = parse(dispatcher.dispatch(session, "graph_reasoning_query",
                "{\"intent\":\"SEARCH\",\"queryText\":\"Alice\"}"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> entities = (List<Map<String, Object>>) query.get("entities");
        assertFalse(entities.isEmpty());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fuzzyTypes = (List<Map<String, Object>>) entities.get(0).get("fuzzyTypes");
        assertNotNull(fuzzyTypes);
        assertEquals(1, fuzzyTypes.size());
        assertEquals("Mentor", fuzzyTypes.get(0).get("type"));
        assertEquals(0.85, ((Number) fuzzyTypes.get(0).get("degree")).doubleValue(), 1e-6);
    }
}
