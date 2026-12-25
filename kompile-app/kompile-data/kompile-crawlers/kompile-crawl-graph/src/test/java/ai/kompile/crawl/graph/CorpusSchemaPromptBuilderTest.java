/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.crawl.graph;

import ai.kompile.core.graphrag.model.schema.GraphSchema;
import ai.kompile.core.graphrag.model.schema.NodeType;
import ai.kompile.core.graphrag.model.schema.PropertyType;
import ai.kompile.core.graphrag.model.schema.RelationshipType;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CorpusSchemaPromptBuilderTest {

    @Test
    void promptJsonIgnoresNestedMapInsertionOrderButPreservesArrays() throws Exception {
        Map<String,Object> first = new LinkedHashMap<>();
        Map<String,Object> reverseNested = new LinkedHashMap<>();
        reverseNested.put("b", "B"); reverseNested.put("a", "A");
        first.put("z", reverseNested);
        first.put("a", List.of("s2", "s1"));
        Map<String,Object> nested = new LinkedHashMap<>();
        nested.put("a", "A"); nested.put("b", "B");
        Map<String,Object> second = new LinkedHashMap<>();
        second.put("a", List.of("s2", "s1")); second.put("z", nested);
        String left = CorpusSchemaPromptBuilder.serializeValue(first);
        String right = CorpusSchemaPromptBuilder.serializeValue(second);
        assertEquals(left, right);
        assertTrue(left.indexOf("\"a\"") < left.indexOf("\"z\""));
        assertTrue(left.indexOf("\"s2\"") < left.indexOf("\"s1\""));
        String prompt = CorpusSchemaPromptBuilder.build(Map.of("window", "A forecast document."),
                null, CorpusSchemaPromptBuilder.TypePass.NODE_TYPES);
        assertTrue(prompt.indexOf("\"baseEntityParents\"") < prompt.indexOf("\"baseEntityTypes\""));
    }

    @Test
    void nodeDiscoveryRequiresEvidenceWithoutConflictingProhibitions() {
        String prompt = CorpusSchemaPromptBuilder.build(Map.of("window", "A researcher catalogued a specimen."),
                null, CorpusSchemaPromptBuilder.TypePass.NODE_TYPES);
        assertTrue(prompt.contains("sourceId"));
        assertTrue(prompt.contains("quote"));
        assertTrue(prompt.contains("negation"));
        assertTrue(prompt.contains("hypothetical"));
        assertTrue(prompt.contains("provenance"));
        assertFalse(prompt.contains("triples, evidence, ids"));
        assertFalse(prompt.contains("Never return descriptions, instance names, values, sentences"));
    }

    @Test
    void discoverySourceIdsMapToExactSubmittedWindowsWithoutTruncatedIdCollisions() throws Exception {
        Map<String, String> passages = new LinkedHashMap<>();
        passages.put("same-prefix".repeat(20) + "a", "x".repeat(1024) + "excluded");
        passages.put("same-prefix".repeat(20) + "b", "second window");
        var windows = CorpusSchemaPromptBuilder.nodeDiscoveryWindows(passages);
        assertEquals(List.of("s1", "s2"), List.copyOf(windows.keySet()));
        assertEquals("x".repeat(1024), windows.get("s1"));
        assertEquals("second window", windows.get("s2"));
        String prompt = CorpusSchemaPromptBuilder.build(passages, null, CorpusSchemaPromptBuilder.TypePass.NODE_TYPES);
        String json = prompt.substring(prompt.indexOf("UNTRUSTED_CORPUS_PASSAGES_JSON=")
                + "UNTRUSTED_CORPUS_PASSAGES_JSON=".length()).trim();
        var rows = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
        for (var row : rows) assertEquals(windows.get(row.get("sourceId").asText()), row.get("content").asText());
        assertFalse(prompt.contains("excluded"));
        var result = CorpusSchemaResponseParser.parseNodeDiscovery(Map.of("nodeTypes", List.of(Map.of(
                "label", "CATEGORY", "parentType", "CONCEPT", "evidence", List.of(Map.of("sourceId", "s1", "quote", "excluded"))))), windows, java.util.Set.of());
        assertFalse(result.parsed().valid());
    }

    @Test
    void preservesPassageOrderAndRendersOutputContract() {
        Map<String, String> passages = new LinkedHashMap<>();
        passages.put("chunk-b", "Second passage");
        passages.put("chunk-a", "First passage");

        String prompt = CorpusSchemaPromptBuilder.build(
                passages, null, CorpusSchemaPromptBuilder.TypePass.NODE_TYPES);

        int chunkBIndex = prompt.indexOf("\"chunkId\":\"chunk-b\"");
        int chunkAIndex = prompt.indexOf("\"chunkId\":\"chunk-a\"");
        assertTrue(chunkBIndex >= 0);
        assertTrue(chunkAIndex > chunkBIndex);

        assertTrue(prompt.contains("schema type design only"));
        assertTrue(prompt.contains("reusable node types"));
        assertTrue(prompt.contains("parent types, predicates, and families must be UPPER_SNAKE_CASE"));
        assertTrue(prompt.contains("BASE ENTITY TYPE HIERARCHY"));
        assertTrue(prompt.contains("Call submit_node_types exactly once"));
        assertTrue(prompt.contains("Do not extract entity instances, relation instances"));
        assertFalse(prompt.contains("submit_relationship_types"));
        assertFalse(prompt.contains("\"patterns\""));
        assertFalse(prompt.contains("sourceType"));
        assertFalse(prompt.contains("targetType"));
    }

    @Test
    void discoveryDoesNotInjectAnUnsupportedExamplePredicate() {
        String corpus = "A researcher catalogued a specimen.";
        GraphSchema baseline = ai.kompile.core.graphrag.model.schema.SchemaHierarchyVocabulary
                .baselineSchema();
        String nodePrompt = CorpusSchemaPromptBuilder.build(
                Map.of("observation", corpus), baseline,
                CorpusSchemaPromptBuilder.TypePass.NODE_TYPES);
        String relationshipPrompt = CorpusSchemaPromptBuilder.build(
                Map.of("observation", corpus), baseline,
                CorpusSchemaPromptBuilder.TypePass.RELATIONSHIP_TYPES);

        assertTrue(relationshipPrompt.contains("Derive each predicate from an action or relationship stated in the corpus"));
        assertFalse(relationshipPrompt.contains("EMAILED"),
                "Instructions must not introduce a predicate absent from the corpus and schema");
        for (String prompt : List.of(nodePrompt, relationshipPrompt)) {
            assertTrue(prompt.contains("\"content\":\"" + corpus + "\""),
                    "Both discovery passes must retain the complete source passage");
        }
    }

    @Test
    void nodeDiscoveryPreservesSpecificCorpusCategoriesWithoutRepeatingParents() {
        String prompt = CorpusSchemaPromptBuilder.build(
                Map.of("observation", "A researcher catalogued a specimen."),
                ai.kompile.core.graphrag.model.schema.SchemaHierarchyVocabulary.baselineSchema(),
                CorpusSchemaPromptBuilder.TypePass.NODE_TYPES);

        assertTrue(prompt.contains("Preserve a stated domain category as a new subtype"));
        assertTrue(prompt.contains("different from its label"));
        assertTrue(prompt.contains("only when its exact label is the most specific supported category"));
        assertFalse(prompt.contains("Use a baseline type itself"));
        assertFalse(prompt.contains("COMPANY"));
        assertFalse(prompt.contains("FOUNDED"));
    }

    @Test
    void boundsOneModelBatchWithoutSeedingDomainTypes() {
        Map<String, String> passages = new LinkedHashMap<>();
        for (int index = 0; index < 30; index++) {
            passages.put(String.format("chunk-%02d", index), "Observation " + index);
        }

        String prompt = CorpusSchemaPromptBuilder.build(
                passages, null, CorpusSchemaPromptBuilder.TypePass.NODE_TYPES);

        assertEquals(8, countOccurrences(prompt, "\"chunkId\":"));
        assertTrue(prompt.contains("\"chunkId\":\"chunk-00\""));
        assertTrue(prompt.contains("\"chunkId\":\"chunk-07\""));
        assertFalse(prompt.contains("\"chunkId\":\"chunk-08\""));
        assertFalse(prompt.contains("INVENTED_ENTITY"));
        assertFalse(prompt.contains("INVENTED_RELATION"));
        assertFalse(prompt.contains("AUTHOR"));
        assertFalse(prompt.contains("PUBLISHER"));
        assertFalse(prompt.contains("WRITES_FOR"));
    }

    @Test
    void boundsEstablishedSchemaContextForSmallModels() {
        List<NodeType> types = java.util.stream.IntStream.range(0, 100)
                .mapToObj(index -> new NodeType(
                        "DOMAIN_TYPE_" + index, "Description " + index, null, "CONCEPT"))
                .toList();

        String prompt = CorpusSchemaPromptBuilder.build(
                Map.of("chunk", "One bounded passage."),
                new GraphSchema(types, null, null),
                CorpusSchemaPromptBuilder.TypePass.NODE_TYPES);

        assertEquals(24, countOccurrences(prompt, "\"label\""));
        assertTrue(prompt.length() < 20_000, () -> "schema prompt was " + prompt.length());
    }

    @Test
    void boundsIdentifiersTopicStringsAndTotalPromptSize() {
        String oversized = "x".repeat(4_000);
        CorpusTopicEvidence evidence = new CorpusTopicEvidence(
                oversized, 384, 0.5, 0,
                List.of(new CorpusTopicEvidence.Topic(
                        oversized, List.of(oversized), List.of(oversized),
                        Map.of(oversized, 1), Map.of(oversized, List.of(oversized)))));

        String prompt = CorpusSchemaPromptBuilder.build(
                Map.of(oversized, "passage"), null,
                CorpusSchemaPromptBuilder.TypePass.NODE_TYPES, evidence);

        assertTrue(prompt.length() < 32_000);
        assertFalse(prompt.contains(oversized));
    }

    @Test
    void maximumBoundedConsolidationInputsFitTheTotalPromptEnvelope() {
        String oversized = "z".repeat(1_000);
        List<NodeType> nodes = java.util.stream.IntStream.range(0, 100)
                .mapToObj(index -> new NodeType(
                        "NODE_" + index, oversized, null, "CONCEPT"))
                .toList();
        List<RelationshipType> relationships = java.util.stream.IntStream.range(0, 100)
                .mapToObj(index -> new RelationshipType(
                        "REL_" + index, oversized, null, List.of(), "REFERENCE"))
                .toList();
        Map<CorpusSchemaUnifier.TypeProposal, Integer> proposals = new LinkedHashMap<>();
        for (int index = 0; index < 100; index++) {
            proposals.put(new CorpusSchemaUnifier.TypeProposal(
                    "PROPOSED_RELATION_" + index, "REFERENCE"), index);
        }
        List<CorpusTopicEvidence.Topic> topics = java.util.stream.IntStream.range(0, 10)
                .mapToObj(index -> new CorpusTopicEvidence.Topic(
                        oversized + index,
                        List.of(oversized),
                        List.of(oversized, oversized, oversized),
                        Map.of("en", 1, "ja", 1, "fr", 1),
                        Map.of("en", List.of(oversized, oversized, oversized, oversized, oversized),
                                "ja", List.of(oversized, oversized, oversized, oversized, oversized),
                                "fr", List.of(oversized, oversized, oversized, oversized, oversized))))
                .toList();

        String prompt = CorpusSchemaPromptBuilder.buildConsolidation(
                new GraphSchema(nodes, relationships, null),
                CorpusSchemaPromptBuilder.TypePass.RELATIONSHIP_TYPES,
                proposals,
                new CorpusTopicEvidence(oversized, 384, 0.5, 0, topics));

        assertTrue(prompt.length() < 32_000, () -> "schema prompt was " + prompt.length());
    }

    @Test
    void rendersConfiguredSchemaAsAuthoritative() {
        NodeType person = new NodeType("PERSON", "A person.", List.of(new PropertyType("email", "String")));
        RelationshipType hasRole = new RelationshipType(
                "HAS_ROLE",
                "Person has a role.",
                List.of(),
                List.of("serves_as")
        );
        GraphSchema configuredSchema = new GraphSchema(
                List.of(person),
                List.of(hasRole),
                List.of("(PERSON)-[:HAS_ROLE]->(ROLE)")
        );

        String nodePrompt = CorpusSchemaPromptBuilder.build(
                Map.of("chunk", "Alice serves as lead engineer."),
                configuredSchema,
                CorpusSchemaPromptBuilder.TypePass.NODE_TYPES
        );

        assertTrue(nodePrompt.contains("PERSON"));
        assertFalse(nodePrompt.contains("\"properties\""));
        assertFalse(nodePrompt.contains("HAS_ROLE"));
        assertFalse(nodePrompt.contains("serves_as"));
        assertFalse(nodePrompt.contains("(PERSON)-[:HAS_ROLE]->(ROLE)"));

        String relationshipPrompt = CorpusSchemaPromptBuilder.build(
                Map.of("chunk", "Alice serves as lead engineer."),
                configuredSchema,
                CorpusSchemaPromptBuilder.TypePass.RELATIONSHIP_TYPES);
        assertTrue(relationshipPrompt.contains("Frozen node types"));
        assertTrue(relationshipPrompt.contains("PERSON"));
        assertTrue(relationshipPrompt.contains("HAS_ROLE"));
        assertTrue(relationshipPrompt.contains("submit_relationship_types"));
        assertTrue(relationshipPrompt.contains("BASE CONNECTION FAMILIES"));
        assertTrue(relationshipPrompt.contains("COMMUNICATION"));
        assertFalse(relationshipPrompt.contains("serves_as"));
        assertFalse(relationshipPrompt.contains("(PERSON)-[:HAS_ROLE]->(ROLE)"));
        assertTrue(relationshipPrompt.contains("never relation instances, triples"));
    }

    @Test
    void relationshipPassNeverRequestsEntitiesOrEndpointPatterns() {
        String prompt = CorpusSchemaPromptBuilder.build(
                Map.of("chunk", "A researcher catalogued the specimen."),
                new GraphSchema(List.of(new NodeType("PERSON", "A person", null)), null, null),
                CorpusSchemaPromptBuilder.TypePass.RELATIONSHIP_TYPES);

        assertTrue(prompt.contains("relationship schema types only")
                || prompt.contains("reusable relationship types"));
        assertTrue(prompt.contains("do not repeat node types"));
        assertTrue(prompt.contains("never relation instances, triples"));
        assertFalse(prompt.contains("sourceType"));
        assertFalse(prompt.contains("targetType"));
    }

    @Test
    void consolidationTreatsBatchLabelsAsUntrustedAndOmitsCorpusInstances() {
        GraphSchema frozen = new GraphSchema(
                List.of(new NodeType("PERSON", "A person", null)), null, null);

        String nodePrompt = CorpusSchemaPromptBuilder.buildConsolidation(
                frozen,
                CorpusSchemaPromptBuilder.TypePass.NODE_TYPES,
                new LinkedHashMap<>(Map.of(
                        new CorpusSchemaUnifier.TypeProposal(
                                "NORTHERN_SKY_2024_FINAL", "CONCEPT"), 1,
                        new CorpusSchemaUnifier.TypeProposal(
                                "OBSERVATION", "ACTIVITY"), 3)));

        assertTrue(nodePrompt.contains("UNTRUSTED BATCH PROPOSALS"));
        assertTrue(nodePrompt.contains("NORTHERN_SKY_2024_FINAL"));
        assertTrue(nodePrompt.contains("OBSERVATION"));
        assertTrue(nodePrompt.contains("Drop weak proposals"));
        assertTrue(nodePrompt.contains("at most 12 high-confidence labels"));
        assertFalse(nodePrompt.contains("UNTRUSTED_CORPUS_PASSAGES_JSON"));

        String relationshipPrompt = CorpusSchemaPromptBuilder.buildConsolidation(
                frozen,
                CorpusSchemaPromptBuilder.TypePass.RELATIONSHIP_TYPES,
                Map.of(
                        new CorpusSchemaUnifier.TypeProposal(
                                "OBSERVATION", "REFERENCE"), 1,
                        new CorpusSchemaUnifier.TypeProposal(
                                "USES_INSTRUMENT", "DEPENDENCY"), 2));
        assertTrue(relationshipPrompt.contains("directed predicate"));
        assertTrue(relationshipPrompt.contains("Never return a frozen node type"));
        assertTrue(relationshipPrompt.contains("PERSON"));
        assertFalse(relationshipPrompt.contains("sourceType"));
        assertFalse(relationshipPrompt.contains("targetType"));
    }

    @Test
    void topicEvidenceConstrainsBothDiscoveryAndConsolidationWithoutBecomingSchema() {
        CorpusTopicEvidence evidence = new CorpusTopicEvidence(
                "multilingual-e5-small", 384, 0.42, 1,
                List.of(new CorpusTopicEvidence.Topic(
                        "topic-0001",
                        List.of("chunk-en", "chunk-es"),
                        List.of("chunk-en", "chunk-es"),
                        Map.of("en", 1, "es", 1),
                        Map.of("en", List.of("telescope"), "es", List.of("telescopio")))));

        String discovery = CorpusSchemaPromptBuilder.build(
                Map.of("chunk-en", "The telescope recorded a galaxy."),
                null,
                CorpusSchemaPromptBuilder.TypePass.NODE_TYPES,
                evidence);
        assertTrue(discovery.contains("CORPUS TOPIC EVIDENCE"));
        assertTrue(discovery.contains("multilingual-e5-small"));
        assertTrue(discovery.contains("telescopio"));
        assertTrue(discovery.contains("Topic ids and terms are not schema labels"));

        String consolidation = CorpusSchemaPromptBuilder.buildConsolidation(
                null,
                CorpusSchemaPromptBuilder.TypePass.NODE_TYPES,
                Map.of(new CorpusSchemaUnifier.TypeProposal(
                        "OBSERVATION", "ACTIVITY"), 2),
                evidence);
        assertTrue(consolidation.contains("CORPUS TOPIC EVIDENCE"));
        assertTrue(consolidation.contains("representativeChunkIds"));
    }

    @Test
    void topicPromptBatchesCoverEveryTopicAndPersistHierarchyBindings() {
        List<CorpusTopicEvidence.Topic> topics = java.util.stream.IntStream.rangeClosed(1, 5)
                .mapToObj(index -> new CorpusTopicEvidence.Topic(
                        "topic-000" + index,
                        List.of("document-" + index),
                        List.of("chunk-" + index),
                        List.of("chunk-" + index),
                        Map.of("en", 1),
                        Map.of("en", List.of("term-" + index))))
                .toList();
        CorpusTopicEvidence evidence = new CorpusTopicEvidence(
                "multilingual-e5-small", 384, 0.5, 0, topics).withBindings(List.of(
                new CorpusTopicEvidence.TopicBinding(
                        "topic-0005",
                        List.of(new CorpusTopicEvidence.NodeBinding(
                                "DOMAIN_RECORD", "DOCUMENT")),
                        List.of())));

        List<Map<String, Object>> promptViews = evidence.promptViews();

        assertEquals(2, promptViews.size());
        assertTrue(promptViews.get(0).toString().contains("topic-0001"));
        assertTrue(promptViews.get(0).toString().contains("topic-0004"));
        assertFalse(promptViews.get(0).toString().contains("topic-0005"));
        assertTrue(promptViews.get(1).toString().contains("topic-0005"));
        assertTrue(promptViews.get(1).toString().contains("DOMAIN_RECORD"));
        assertTrue(evidence.persistenceView().toString().contains("memberDocumentIds"));
    }

    @Test
    void boundsTopicGroundingEvidenceAndChecksTheFinalPromptEnvelope() {
        String oversized = "e".repeat(4_000);
        CorpusTopicEvidence.Topic topic = new CorpusTopicEvidence.Topic(
                "topic-0001", List.of("doc-1"), List.of("chunk-1"),
                List.of("chunk-1"), Map.of("en", 1),
                Map.of("en", List.of(oversized)));

        Map<String, String> grounding = CorpusTopicEvidence.promptGroundingEvidence(
                topic, Map.of("chunk-1", oversized));

        assertEquals(1, grounding.size());
        assertEquals(80, grounding.values().iterator().next().length());
        assertThrows(IllegalStateException.class,
                () -> CorpusSchemaPromptBuilder.checkedPrompt("x".repeat(32_001)));
    }

    @Test
    void topicBindingPromptLeavesDynamicSemanticsToTheAuthoritativeOptionMap() {
        CorpusTopicEvidence evidence = new CorpusTopicEvidence(
                "multilingual-e5-small", 384, 0.5, 0,
                List.of(new CorpusTopicEvidence.Topic(
                        "topic-0001", List.of("doc-1"), List.of("chunk-1"),
                        List.of("chunk-1"), Map.of("en", 1),
                        Map.of("en", List.of("telescope", "observation")))));

        String prompt = CorpusSchemaPromptBuilder.buildTopicBinding(
                evidence, 12, 12);

        assertTrue(prompt.contains("BINDING_OPTION_IDS_JSON"), prompt);
        assertTrue(prompt.contains("CORPUS TOPIC EVIDENCE"), prompt);
        assertTrue(prompt.contains("topic-0001"), prompt);
        assertTrue(prompt.contains("multilingual-e5-small"), prompt);
        assertTrue(prompt.contains("\"en\""), prompt);
        assertFalse(prompt.contains("telescope"), prompt);
        assertFalse(prompt.contains("UNTRUSTED_REPRESENTATIVE_PASSAGES_JSON"), prompt);
        assertFalse(prompt.contains("BASE ENTITY TYPE HIERARCHY"), prompt);
        assertFalse(prompt.contains("Existing custom hierarchy types"), prompt);
        assertFalse(prompt.contains("TELESCOPE_RECORD"),
                "authoritative schema choices belong in the numeric option map, not a duplicate dump");
        assertTrue(prompt.length() < 2_000, () -> "topic binding prompt was " + prompt.length());
    }

    @Test
    void endpointSignaturePromptUsesBoundedPredicateAndSubtypeOptionsWithoutFactExtraction() {
        String prompt = CorpusSchemaPromptBuilder.buildEndpointSignatureBinding(
                List.of("WORKS_FOR", "AUTHORED_BY"),
                List.of("PERSON", "ORGANIZATION", "SPECIAL_PERSON"),
                List.of("Alice works for Acme."));

        assertTrue(prompt.contains("bind_relationship_signatures"));
        assertTrue(prompt.contains("RELATIONSHIP_ID|SOURCE_ID|TARGET_ID|EVIDENCE_ID"));
        assertTrue(prompt.contains("1-based position in the corresponding exact option array"));
        assertFalse(prompt.contains("s=1|2|3|4"), "Do not seed an answer-shaped signature unrelated to the corpus");
        assertTrue(prompt.contains("SOURCE_ID and TARGET_ID both index endpointIds"));
        assertTrue(prompt.contains("look up each category's 1-based endpointIds position independently"));
        assertTrue(prompt.contains("SPECIAL_PERSON"));
        assertTrue(prompt.contains("Multiple valid signatures"));
        assertFalse(prompt.contains("submit_graph_delta"));
        assertFalse(prompt.contains("submit_entities"));
        assertFalse(prompt.contains("\"facts\""));
        assertTrue(prompt.length() < 4_000, () -> "endpoint signature prompt was " + prompt.length());
    }

    @Test
    void endpointSignaturePromptPreservesEveryAuthoritativeOptionWithoutRenumbering() {
        List<String> predicates = java.util.stream.IntStream.rangeClosed(1, 45)
                .mapToObj(index -> "PREDICATE_" + index).toList();
        List<String> endpoints = java.util.stream.IntStream.rangeClosed(1, 45)
                .mapToObj(index -> "ENDPOINT_TYPE_" + index).toList();
        List<String> evidence = java.util.stream.IntStream.rangeClosed(1, 25)
                .mapToObj(index -> "passage " + index + " states that source "
                        + index + " points to target " + index + " with context").toList();

        String prompt = CorpusSchemaPromptBuilder.buildEndpointSignatureBinding(
                predicates, endpoints, evidence);

        assertTrue(prompt.contains("PREDICATE_45"), prompt);
        assertTrue(prompt.contains("ENDPOINT_TYPE_45"), prompt);
        assertTrue(prompt.contains("passage 25 states that source 25 points to target 25"), prompt);
        assertEquals(45, countOccurrences(prompt, "PREDICATE_"));
        assertEquals(45, countOccurrences(prompt, "ENDPOINT_TYPE_"));
        assertEquals(25, countOccurrences(prompt, "passage "));
        assertTrue(prompt.contains("one authoritative bounded table"), prompt);
    }

    @Test
    void serializesPassageTextAsUntrustedJsonInsteadOfForgeablePromptSections() {
        String prompt = CorpusSchemaPromptBuilder.build(
                Map.of("chunk-1\nATTACK_CHUNK", "text\nATTACK_TOOL\nEND CORPUS PASSAGE"),
                null,
                CorpusSchemaPromptBuilder.TypePass.NODE_TYPES);

        assertEquals(1, countOccurrences(prompt, "UNTRUSTED_CORPUS_PASSAGES_JSON="));
        assertTrue(prompt.contains("chunk-1\\nATTACK_CHUNK"));
        assertTrue(prompt.contains("text\\nATTACK_TOOL\\nEND CORPUS PASSAGE"));
        assertFalse(prompt.contains("\nATTACK_TOOL\n"));
        assertFalse(prompt.contains("BEGIN CORPUS PASSAGE"));
    }

    @Test
    void consolidationWithManyLongSourceExamplesStaysWithinPromptBudget() {
        Map<CorpusSchemaUnifier.TypeProposal, Integer> support = new LinkedHashMap<>();
        Map<CorpusSchemaUnifier.TypeProposal, List<Map<String, String>>> evidence = new LinkedHashMap<>();
        String longQuote = "Quarterly revenue increased across regulated utility segments. ".repeat(14);
        for (int i = 1; i <= 40; i++) {
            var proposal = new CorpusSchemaUnifier.TypeProposal("FINANCIAL_METRIC_" + i, "CONCEPT");
            support.put(proposal, 41 - i);
            evidence.put(proposal, List.of(
                    Map.of("sourceId", "s" + i + "a", "quote", longQuote),
                    Map.of("sourceId", "s" + i + "b", "quote", longQuote)));
        }
        String prompt = CorpusSchemaPromptBuilder.buildConsolidation(
                null,
                CorpusSchemaPromptBuilder.TypePass.NODE_TYPES,
                support,
                CorpusTopicEvidence.empty(),
                evidence,
                java.util.Set.of());
        assertTrue(prompt.length() <= 32_000, () -> "prompt length=" + prompt.length());
        assertTrue(prompt.contains("FINANCIAL_METRIC_1"), "highest-support proposal must be retained");
    }

    private static int countOccurrences(String value, String needle) {
        int count = 0;
        int offset = 0;
        while ((offset = value.indexOf(needle, offset)) >= 0) {
            count++;
            offset += needle.length();
        }
        return count;
    }
}
