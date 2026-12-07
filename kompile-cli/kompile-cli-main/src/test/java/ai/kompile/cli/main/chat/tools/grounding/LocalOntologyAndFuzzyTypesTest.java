/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.core.graphrag.model.schema.GraphSchema;
import ai.kompile.core.graphrag.model.schema.NodeType;
import ai.kompile.core.graphrag.model.schema.RelationshipType;
import ai.kompile.crawl.graph.CanonicalGraphSchemaArtifact;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalOntologyAndFuzzyTypesTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private ToolContext testContext(Path projectRoot) {
        AgentConfig agent = AgentConfig.builder("ontology-test").enabledTools(Set.of("*")).build();
        return new ToolContext("ontology-test", agent, new PermissionService(), projectRoot,
                new ToolRegistry(mapper));
    }

    private Path createGraphWithSchemaAndFuzzyTypes(Path projectRoot) throws Exception {
        String kb = projectRoot.getFileName().toString() + "-knowledge";
        Path graphPath = projectRoot.resolve("data/crawls").resolve(kb).resolve("graph.kgraph");
        Files.createDirectories(graphPath.getParent());

        GraphSchema schema = new GraphSchema(
                List.of(
                        new NodeType("PERSON", "A human individual", List.of(), null),
                        new NodeType("FOUNDER", "Company founder", List.of(), "PERSON"),
                        new NodeType("ORGANIZATION", "Formal organization", List.of(), null)),
                List.of(
                        new RelationshipType("FOUNDED", "Founded an organization", List.of(), List.of(), "ATTRIBUTION")),
                List.of("(FOUNDER)-[:FOUNDED]->(ORGANIZATION)"));

        UnifiedGraph graph = new UnifiedGraph().graphId("local:test:" + kb);
        graph.addEntity(GraphEntity.builder("alice")
                .type("FOUNDER")
                .label("Alice Founder")
                .attribute("schema.parentType", "PERSON")
                .attribute("schema.typeAncestors", List.of("PERSON"))
                .build());
        graph.addEntity(GraphEntity.builder("bob")
                .type("PERSON")
                .label("Bob Person")
                .fuzzyType("FOUNDER", 0.78, "llm")
                .build());
        graph.addEntity(GraphEntity.builder("acme")
                .type("ORGANIZATION")
                .label("Acme Labs")
                .build());
        graph.addRelation(GraphRelation.builder("r1", "alice", "acme").type("FOUNDED").build());
        graph.putArtifact(CanonicalGraphSchemaArtifact.ARTIFACT_NAME,
                CanonicalGraphSchemaArtifact.encode(mapper, schema));
        graph.save(graphPath);
        return graphPath;
    }

    @Test
    void localOwlAndConformanceUseCanonicalGraphSchemaWithoutPenalizingValidSubtypes(@TempDir Path projectRoot)
            throws Exception {
        createGraphWithSchemaAndFuzzyTypes(projectRoot);
        LocalProjectGraphBackend backend = new LocalProjectGraphBackend(mapper);
        ToolContext ctx = testContext(projectRoot);

        ObjectNode owlParams = mapper.createObjectNode().put("action", "owl_reasoning");
        ToolResult owlRes = backend.knowledgeGraph(owlParams, ctx);
        assertFalse(owlRes.isError(), owlRes.getOutput());
        JsonNode owlJson = mapper.readTree(owlRes.getOutput());
        assertEquals("canonical-graph-schema", owlJson.path("ontologySource").asText());
        assertTrue(owlJson.path("consistent").asBoolean());
        assertTrue(owlJson.path("inferredFuzzyTypeCount").asInt() >= 1);

        ObjectNode confParams = mapper.createObjectNode().put("action", "ontology_conformance");
        ToolResult confRes = backend.knowledgeGraph(confParams, ctx);
        assertFalse(confRes.isError(), confRes.getOutput());
        JsonNode confJson = mapper.readTree(confRes.getOutput());
        assertEquals(1.0, confJson.path("conformanceScore").asDouble(), 1e-9,
                "Valid FOUNDER -> PERSON inheritance must not be penalized as non-conforming");
        assertEquals(0, confJson.path("violatingEntities").asInt());

        ObjectNode getOntParams = mapper.createObjectNode().put("action", "get_ontology");
        ToolResult getOntRes = backend.knowledgeGraph(getOntParams, ctx);
        assertFalse(getOntRes.isError(), getOntRes.getOutput());
        JsonNode ontJson = mapper.readTree(getOntRes.getOutput());
        assertEquals("canonical-graph-schema", ontJson.path("ontologySource").asText());
        assertTrue(ontJson.path("classes").size() >= 3);
    }

    @Test
    void listNodesVerifyQueryAndSynthesizeRespectHierarchyAndFuzzyTypes(@TempDir Path projectRoot) throws Exception {
        createGraphWithSchemaAndFuzzyTypes(projectRoot);
        LocalProjectGraphBackend backend = new LocalProjectGraphBackend(mapper);
        ToolContext ctx = testContext(projectRoot);

        // 1. list_nodes crisp PERSON includes FOUNDER alice via hierarchy/typeMemberships
        ObjectNode listPerson = mapper.createObjectNode()
                .put("action", "list_nodes")
                .put("node_type", "PERSON");
        JsonNode listPersonJson = mapper.readTree(backend.knowledgeGraph(listPerson, ctx).getOutput());
        Set<String> personIds = new LinkedHashSet<>();
        listPersonJson.path("nodes").forEach(n -> personIds.add(n.path("id").asText()));
        assertEquals(Set.of("alice", "bob"), personIds);

        // 2. list_nodes FOUNDER crisp -> only alice; with include_fuzzy_types -> alice + bob (0.78)
        ObjectNode listFounderCrisp = mapper.createObjectNode()
                .put("action", "list_nodes")
                .put("node_type", "FOUNDER");
        JsonNode crispFounderJson = mapper.readTree(backend.knowledgeGraph(listFounderCrisp, ctx).getOutput());
        assertEquals(1, crispFounderJson.path("count").asInt());
        assertEquals("alice", crispFounderJson.path("nodes").get(0).path("id").asText());

        ObjectNode listFounderFuzzy = mapper.createObjectNode()
                .put("action", "list_nodes")
                .put("node_type", "FOUNDER")
                .put("include_fuzzy_types", true)
                .put("min_type_confidence", 0.7);
        JsonNode fuzzyFounderJson = mapper.readTree(backend.knowledgeGraph(listFounderFuzzy, ctx).getOutput());
        assertEquals(2, fuzzyFounderJson.path("count").asInt());

        // 3. ask_graph_verify unary type atoms: crisp subtype + fuzzy candidate
        ObjectNode verifySubtype = mapper.createObjectNode().put("atom", "PERSON(alice)");
        JsonNode verifySubtypeJson = mapper.readTree(
                backend.executeOfflineTool("ask_graph_verify", verifySubtype, ctx).getOutput());
        assertEquals("SUPPORTED", verifySubtypeJson.path("verdict").asText());

        ObjectNode verifyFuzzy = mapper.createObjectNode()
                .put("atom", "FOUNDER(bob)")
                .put("minConfidence", 0.7);
        JsonNode verifyFuzzyJson = mapper.readTree(
                backend.executeOfflineTool("ask_graph_verify", verifyFuzzy, ctx).getOutput());
        assertEquals("SUPPORTED", verifyFuzzyJson.path("verdict").asText());
        assertEquals("fuzzy-type", verifyFuzzyJson.path("verdictBasis").asText());
        assertEquals(0.78, verifyFuzzyJson.path("confidence").asDouble(), 1e-6);

        // 4. ask_graph_query mixing unary type conjunct + binary relation conjunct
        ObjectNode queryParams = mapper.createObjectNode();
        ArrayNode conjuncts = queryParams.putArray("conjuncts");
        ObjectNode c1 = conjuncts.addObject().put("predicate", "PERSON");
        c1.putArray("args").add("?x");
        ObjectNode c2 = conjuncts.addObject().put("predicate", "FOUNDED");
        c2.putArray("args").add("?x").add("?org");
        JsonNode queryJson = mapper.readTree(
                backend.executeOfflineTool("ask_graph_query", queryParams, ctx).getOutput());
        assertEquals(1, queryJson.path("total").asInt());
        assertEquals("alice", queryJson.path("bindings").get(0).path("variables").path("x").asText());
        assertEquals("acme", queryJson.path("bindings").get(0).path("variables").path("org").asText());

        // 5. ask_graph_synthesize (both offline and LocalGraphReasoningBridge) scores fuzzy candidate bob for FOUNDER
        ObjectNode synthParams = mapper.createObjectNode()
                .put("query", "Bob")
                .put("expectedType", "FOUNDER");
        JsonNode synthJson = mapper.readTree(
                backend.executeOfflineTool("ask_graph_synthesize", synthParams, ctx).getOutput());
        assertEquals(1, synthJson.path("answerCount").asInt());
        assertEquals("bob", synthJson.path("answers").get(0).path("entityId").asText());
        assertEquals(0.78, synthJson.path("answers").get(0).path("typeMembershipDegree").asDouble(), 1e-6);

        UnifiedGraph loaded = UnifiedGraph.load(projectRoot.resolve("data/crawls")
                .resolve(projectRoot.getFileName().toString() + "-knowledge").resolve("graph.kgraph"));
        ObjectNode bridgeSynth = LocalGraphReasoningBridge.synthesizeAnswers(
                loaded, "Bob", "FOUNDER", 5, false, mapper);
        assertEquals(1, bridgeSynth.path("answerCount").asInt());
        assertEquals("bob", bridgeSynth.path("answers").get(0).path("entityId").asText());
        assertEquals(0.78, bridgeSynth.path("answers").get(0).path("typeMembershipDegree").asDouble(), 1e-6);

        // 6. LocalGraphReasoningBridge.buildLocalKb projects unary crisp + fuzzy entity-type facts
        LocalGraphReasoningBridge.LocalKb kb = LocalGraphReasoningBridge.buildLocalKb(loaded, false);
        assertTrue(kb.factStore().factFor("FOUNDER(alice)").isPresent());
        assertTrue(kb.factStore().factFor("PERSON(alice)").isPresent());
        assertTrue(kb.factStore().factFor("FOUNDER(bob)").isPresent());
        assertEquals(0.78, kb.factStore().factFor("FOUNDER(bob)").orElseThrow().value(), 1e-6);
    }

    @Test
    void localBindAndUnbindOntologyMaterializesAndPersistsDeclaredTurtle(@TempDir Path projectRoot) throws Exception {
        createGraphWithSchemaAndFuzzyTypes(projectRoot);
        LocalProjectGraphBackend backend = new LocalProjectGraphBackend(mapper);
        ToolContext ctx = testContext(projectRoot);

        String ttl = """
                @prefix ex: <urn:test:local#> .
                @prefix owl: <http://www.w3.org/2002/07/owl#> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
                ex:Agent a owl:Class .
                ex:PERSON a owl:Class ; rdfs:subClassOf ex:Agent .
                ex:FOUNDER a owl:Class ; rdfs:subClassOf ex:PERSON .
                ex:ORGANIZATION a owl:Class .
                """;
        ObjectNode bindParams = mapper.createObjectNode()
                .put("action", "bind_ontology")
                .put("ontology_turtle", ttl);
        ToolResult bindRes = backend.knowledgeGraph(bindParams, ctx);
        assertFalse(bindRes.isError(), bindRes.getOutput());
        JsonNode bindJson = mapper.readTree(bindRes.getOutput());
        assertEquals("BOUND", bindJson.path("status").asText());
        assertEquals("declared-artifact", bindJson.path("ontologySource").asText());

        // Verify alice now has materialized Agent membership via bound ontology.
        ObjectNode verifyAgent = mapper.createObjectNode().put("atom", "Agent(alice)");
        JsonNode verifyJson = mapper.readTree(
                backend.executeOfflineTool("ask_graph_verify", verifyAgent, ctx).getOutput());
        assertEquals("SUPPORTED", verifyJson.path("verdict").asText());

        // Unbind removes declared ontology.ttl cleanly.
        ObjectNode unbindParams = mapper.createObjectNode().put("action", "unbind_ontology");
        ToolResult unbindRes = backend.knowledgeGraph(unbindParams, ctx);
        assertFalse(unbindRes.isError(), unbindRes.getOutput());
        JsonNode unbindJson = mapper.readTree(unbindRes.getOutput());
        assertEquals("UNBOUND", unbindJson.path("status").asText());
        assertTrue(unbindJson.path("removed").asBoolean());
    }
}
