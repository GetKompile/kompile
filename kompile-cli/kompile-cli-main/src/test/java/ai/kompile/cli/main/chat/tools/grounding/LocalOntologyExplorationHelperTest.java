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

import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalOntologyExplorationHelperTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private UnifiedGraph buildSampleGraph() {
        UnifiedGraph graph = new UnifiedGraph().graphId("sales");
        graph.addEntity(GraphEntity.builder("e1").label("Order #101").type("Order").build());
        graph.addEntity(GraphEntity.builder("e2").label("Acme Corp").type("Customer").build());
        graph.addEntity(GraphEntity.builder("e3").label("Pennsylvania").type("Region").build());
        graph.addRelation(GraphRelation.builder("r1", "e1", "e2").type("PLACED_BY").directed(true).build());
        graph.addRelation(GraphRelation.builder("r2", "e2", "e3").type("IN_REGION").directed(true).build());
        return graph;
    }

    @Test
    void readinessSearchDetailPathAndAnswerableWorkOffline() throws Exception {
        UnifiedGraph graph = buildSampleGraph();

        ToolResult readiness = LocalOntologyExplorationHelper.readiness(graph, mapper);
        assertFalse(readiness.isError(), readiness.getOutput());
        JsonNode rJson = mapper.readTree(readiness.getOutput());
        assertTrue(rJson.path("ready").asBoolean());
        assertEquals(3, rJson.path("entityTypeCount").asInt());

        ObjectNode searchParams = mapper.createObjectNode().put("query", "cust");
        ToolResult terms = LocalOntologyExplorationHelper.searchTerms(graph, searchParams, mapper);
        assertFalse(terms.isError(), terms.getOutput());
        assertTrue(terms.getOutput().contains("Customer"));

        ObjectNode detailParams = mapper.createObjectNode().put("name", "Customer");
        ToolResult detail = LocalOntologyExplorationHelper.getTerm(graph, detailParams, mapper);
        assertFalse(detail.isError(), detail.getOutput());
        assertTrue(detail.getOutput().contains("PLACED_BY"));
        assertTrue(detail.getOutput().contains("IN_REGION"));

        ObjectNode pathParams = mapper.createObjectNode().put("from_node_id", "Order").put("to_node_id", "Region");
        ToolResult path = LocalOntologyExplorationHelper.findConceptPath(graph, pathParams, mapper);
        assertFalse(path.isError(), path.getOutput());
        JsonNode pJson = mapper.readTree(path.getOutput());
        assertTrue(pJson.path("found").asBoolean());
        assertEquals(2, pJson.path("hopCount").asInt());

        ObjectNode ansParams = mapper.createObjectNode().put("query", "orders placed by customer in Pennsylvania");
        ToolResult ans = LocalOntologyExplorationHelper.checkAnswerable(graph, ansParams, mapper);
        assertFalse(ans.isError(), ans.getOutput());
        assertEquals("ANSWERABLE", mapper.readTree(ans.getOutput()).path("verdict").asText());

        ObjectNode unansParams = mapper.createObjectNode().put("query", "advertising impressions clickthrough");
        ToolResult unans = LocalOntologyExplorationHelper.checkAnswerable(graph, unansParams, mapper);
        assertFalse(unans.isError(), unans.getOutput());
        assertEquals("UNANSWERABLE", mapper.readTree(unans.getOutput()).path("verdict").asText());
    }
}
