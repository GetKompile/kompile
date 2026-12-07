/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ReasoningTrailExtractorTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void extractsRichTrailAndDerivationTreeFromAskGraphExplain() throws Exception {
        Map<String, Object> trail = new LinkedHashMap<>();
        trail.put("targetId", "worksFor(Alice, Acme)");
        trail.put("confidence", 0.91);
        trail.put("entailments", List.of(Map.of(
                "axiom", "SubClassOf",
                "derivedFact", "Employee(Alice)",
                "decision", "ENTAILED")));

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("target", "worksFor(Alice, Acme)");
        meta.put("verdict", "SUPPORTED");
        meta.put("confidence", 0.91);
        meta.put("inferenceMode", "GROUNDING");
        meta.put("naturalLanguageSummary", "Alice is employed by Acme via direct KB rule.");
        meta.put("derivationTreeJson", "{\"atom\":\"worksFor(Alice, Acme)\",\"confidence\":0.91,\"children\":[]}");
        meta.put("evidence", List.of("contract(Alice, Acme)"));
        meta.put("activatedRules", List.of("contract(X, Y) -> worksFor(X, Y)"));
        meta.put("trail", trail);

        ToolResult result = ToolResult.success("ask_graph_explain", "ok", meta);
        ObjectNode extracted = ReasoningTrailExtractor.extract(
                "mcp__kompile__ask_graph_explain", "{\"atom\":\"worksFor(Alice, Acme)\"}", result, mapper);

        assertNotNull(extracted);
        assertEquals("worksFor(Alice, Acme)", extracted.path("targetId").asText());
        assertEquals(0.91, extracted.path("confidence").asDouble(), 0.001);
        assertEquals("GROUNDING", extracted.path("inferenceMode").asText());
        assertEquals("Alice is employed by Acme via direct KB rule.", extracted.path("naturalLanguageSummary").asText());
        assertTrue(extracted.path("derivationTree").isObject());
        assertEquals("worksFor(Alice, Acme)", extracted.path("derivationTree").path("atom").asText());
        assertEquals(1, extracted.path("entailments").size());
        assertEquals(1, extracted.path("evidence").size());
        assertEquals(1, extracted.path("activatedRules").size());
    }

    @Test
    void synthesizesTrailFromAskGraphVerifyMetadata() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("target", "owns(Bob, Car)");
        meta.put("verdict", "SUPPORTED");
        meta.put("confidence", 0.84);
        meta.put("strengthBand", "STRONG");
        meta.put("evidence", List.of("title(Bob, Car)"));
        meta.put("sourceProvenance", List.of("registry.pdf#p2"));

        ToolResult result = ToolResult.success("ask_graph_verify", "ok", meta);
        ObjectNode extracted = ReasoningTrailExtractor.extract("ask_graph_verify", "{}", result, mapper);

        assertNotNull(extracted);
        assertEquals("owns(Bob, Car)", extracted.path("targetId").asText());
        assertEquals(0.84, extracted.path("confidence").asDouble(), 0.001);
        assertEquals("GROUNDING", extracted.path("inferenceMode").asText());
        assertTrue(extracted.path("naturalLanguageSummary").asText().contains("SUPPORTED"));
        assertEquals(2, extracted.path("evidence").size());
    }

    @Test
    void serializesReasoningTraceEventInExecJsonEvents() throws Exception {
        ObjectNode trail = mapper.createObjectNode();
        trail.put("targetId", "worksFor(Alice, Acme)");
        trail.put("confidence", 0.88);
        HeadlessRunEvent event = HeadlessRunEvent.reasoningTrace("sess-1", "call-42", "ask_graph_explain", trail)
                .withSequence(7);

        String line = ExecJsonEvents.event(mapper, event);
        JsonNode json = mapper.readTree(line);
        assertEquals(7, json.path("seq").asLong());
        assertEquals("reasoning_trace", json.path("type").asText());
        assertEquals("call-42", json.path("call_id").asText());
        assertEquals("ask_graph_explain", json.path("tool_name").asText());
        assertEquals("worksFor(Alice, Acme)", json.path("trail").path("targetId").asText());
    }

    @Test
    void extractsPslTrailFromGraphPslMetadata() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("target", "node_42");
        meta.put("confidence", 0.86);
        meta.put("naturalLanguageSummary", "PSL inference evaluated 4 atoms across 2 rules.");
        meta.put("evidence", List.of("Acme [State(node_42)] = 0.860"));
        meta.put("activatedRules", List.of("1.0: State(X) & Link(X, Y) -> State(Y)"));

        ToolResult result = ToolResult.success("graph_psl", "ok", meta);
        ObjectNode extracted = ReasoningTrailExtractor.extract("graph_psl", "{}", result, mapper);

        assertNotNull(extracted);
        assertEquals("node_42", extracted.path("targetId").asText());
        assertEquals("PSL", extracted.path("inferenceMode").asText());
        assertEquals(0.86, extracted.path("confidence").asDouble(), 0.001);
        assertEquals(1, extracted.path("activatedRules").size());
    }

    @Test
    void ignoresNonReasoningAndErrorResults() {
        assertNull(ReasoningTrailExtractor.extract(
                "read", "{}", ToolResult.success("read", "content", Map.of("path", "/tmp/a")), mapper));
        assertNull(ReasoningTrailExtractor.extract(
                "ask_graph_explain", "{}", ToolResult.error("failed"), mapper));
    }
}
