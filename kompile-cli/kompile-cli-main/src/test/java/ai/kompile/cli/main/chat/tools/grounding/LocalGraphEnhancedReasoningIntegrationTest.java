/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.extensions.tools.BuiltinToolExtensions;
import ai.kompile.cli.main.chat.tools.DynamicToolManager;
import ai.kompile.cli.main.chat.tools.GraphBayesTool;
import ai.kompile.cli.main.chat.tools.GraphRagSearchTool;
import ai.kompile.cli.main.chat.tools.GraphSimulateTool;
import ai.kompile.cli.main.chat.tools.KnowledgeGraphTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.graph.reasoning.lifecycle.UnifiedGraphReasoningLifecycle;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end integration tests for Phases 1-3 of the local CLI neuro-symbolic graph
 * reasoning upgrades: Datalog + DeepWhyNot + Fragility + Conformal, QBAF (DF-QuAD/QE),
 * HighConflictFusion (PCR5/SL), AnswerSynthesizer + PPR, ATMS dryRun & belief revision,
 * PROV-N/PROV-JSON + Shapley + Belnap, Bayesian MRE/WoE/VoI, Louvain communities,
 * portable PSL ADMM, local enrich/learn/snapshots, and pure-Java graph_simulate.
 */
@TemporaryUserHome
class LocalGraphEnhancedReasoningIntegrationTest {

    @TempDir
    Path projectDir;

    private ObjectMapper mapper;
    private ToolContext context;
    private Path graphPath;

    @BeforeEach
    void setUp() throws Exception {
        mapper = new ObjectMapper();
        AgentConfig agent = AgentConfig.builder("graph-reasoning-test")
                .enabledTools(Set.of("*"))
                .build();
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        ToolRegistry registry = new ToolRegistry(mapper);
        context = new ToolContext("test-session", agent, permissions, projectDir, registry);

        String folderKb = projectDir.getFileName().toString() + "-knowledge";
        Path crawlDir = projectDir.resolve("data").resolve("crawls").resolve(folderKb);
        Files.createDirectories(crawlDir);
        graphPath = crawlDir.resolve("graph.kgraph");
        buildFixtureGraph().save(graphPath);
    }

    private UnifiedGraph buildFixtureGraph() {
        UnifiedGraph graph = new UnifiedGraph().graphId("default");
        graph.meta("knowledgeBaseId", "default");

        // Cluster 1: Acme organization + people + location
        graph.addEntity(GraphEntity.builder("alice")
                .type("PERSON").label("Alice Chen").confidence(0.95)
                .embedding(new double[]{0.95, 0.05, 0.0, 0.0})
                .attribute("documentId", "doc-1")
                .attribute("description", "Principal AI researcher leading Acme labs")
                .build());
        graph.addEntity(GraphEntity.builder("bob")
                .type("PERSON").label("Bob Smith").confidence(0.9)
                .embedding(new double[]{0.88, 0.12, 0.0, 0.0})
                .attribute("description", "Systems architect collaborating with Alice")
                .build());
        graph.addEntity(GraphEntity.builder("acme")
                .type("ORGANIZATION").label("Acme Corp").confidence(0.96)
                .embedding(new double[]{0.92, 0.08, 0.0, 0.0})
                .attribute("documentId", "doc-1")
                .attribute("description", "AI research company headquartered in Boston")
                .build());
        graph.addEntity(GraphEntity.builder("boston")
                .type("LOCATION").label("Boston").confidence(0.94)
                .embedding(new double[]{0.85, 0.15, 0.0, 0.0})
                .build());
        graph.addEntity(GraphEntity.builder("doc-1")
                .type("DOCUMENT").label("Acme Profile").confidence(1.0).build());
        graph.addEntity(GraphEntity.builder("chunk-1")
                .type("CHUNK").label("Chunk 1").confidence(1.0)
                .attribute("documentId", "doc-1")
                .attribute("text", "Alice Chen works at Acme Corp in Boston.")
                .build());

        // Cluster 2: Beta robotics (distinct Louvain community)
        graph.addEntity(GraphEntity.builder("carol")
                .type("PERSON").label("Carol Wu").confidence(0.92)
                .embedding(new double[]{0.0, 0.05, 0.95, 0.0})
                .attribute("description", "Robotics engineer at Beta Robotics")
                .build());
        graph.addEntity(GraphEntity.builder("dave")
                .type("PERSON").label("Dave Patel").confidence(0.91)
                .embedding(new double[]{0.0, 0.08, 0.92, 0.0})
                .build());
        graph.addEntity(GraphEntity.builder("beta")
                .type("ORGANIZATION").label("Beta Robotics").confidence(0.95)
                .embedding(new double[]{0.0, 0.10, 0.90, 0.0})
                .build());
        graph.addEntity(GraphEntity.builder("seattle")
                .type("LOCATION").label("Seattle").confidence(0.93)
                .embedding(new double[]{0.0, 0.05, 0.90, 0.05})
                .build());

        // Cluster 1 relations (including occurredAt metadata for timestamp normalization)
        graph.addRelation(GraphRelation.builder("r1", "alice", "acme")
                .type("WORKS_AT").weight(0.95).confidence(0.95).directed(true)
                .attribute("occurredAt", "2025-03-15T10:00:00Z")
                .build());
        graph.addRelation(GraphRelation.builder("r2", "acme", "boston")
                .type("LOCATED_IN").weight(0.92).confidence(0.92).directed(true)
                .attribute("occurredAt", "2024-01-10")
                .build());
        graph.addRelation(GraphRelation.builder("r3", "alice", "bob")
                .type("COLLABORATES_WITH").weight(0.88).confidence(0.88).directed(true).build());
        graph.addRelation(GraphRelation.builder("r4", "bob", "acme")
                .type("WORKS_AT").weight(0.90).confidence(0.90).directed(true).build());
        graph.addRelation(GraphRelation.builder("r-doc-chunk", "doc-1", "chunk-1")
                .type("HAS_CHUNK").weight(1.0).confidence(1.0).directed(true).build());

        // Conflicting claim: bob WORKS_AT beta AND NOT_WORKS_AT beta (for PCR5 + Belnap + QBAF)
        graph.addRelation(GraphRelation.builder("r-conflict-pos", "bob", "beta")
                .type("ADVISED").weight(0.92).confidence(0.92).directed(true).build());
        graph.addRelation(GraphRelation.builder("r-conflict-neg", "bob", "beta")
                .type("NOT_ADVISED").weight(0.90).confidence(0.90).directed(true).build());

        // Heuristic code call (must NEVER be treated as verified direct fact!)
        graph.addEntity(GraphEntity.builder("orphan-fn")
                .type("FUNCTION").label("orphanFn").confidence(0.9).build());
        graph.addRelation(GraphRelation.builder("r-heuristic", "alice", "orphan-fn")
                .type("CALLS").weight(0.99).confidence(0.99).directed(true)
                .attribute("_kompileProjectionOwner", "local-code-index")
                .build());

        // Cluster 2 relations
        graph.addRelation(GraphRelation.builder("r5", "carol", "beta")
                .type("WORKS_AT").weight(0.94).confidence(0.94).directed(true).build());
        graph.addRelation(GraphRelation.builder("r6", "dave", "beta")
                .type("WORKS_AT").weight(0.91).confidence(0.91).directed(true).build());
        graph.addRelation(GraphRelation.builder("r7", "carol", "dave")
                .type("COLLABORATES_WITH").weight(0.89).confidence(0.89).directed(true).build());
        graph.addRelation(GraphRelation.builder("r8", "beta", "seattle")
                .type("LOCATED_IN").weight(0.93).confidence(0.93).directed(true).build());

        // Datalog rules bundled in .kgraph
        graph.putArtifactText("datalog_rules",
                "["
                        + "{\"head\":\"BASED_IN\",\"headArgs\":[\"?X\",\"?C\"],\"body\":["
                        + "{\"pred\":\"WORKS_AT\",\"args\":[\"?X\",\"?O\"]},"
                        + "{\"pred\":\"LOCATED_IN\",\"args\":[\"?O\",\"?C\"]}"
                        + "]}"
                        + "]");

        // Conformal calibration artifact (12 balanced samples across 3 classes)
        graph.putArtifactText(LocalGraphReasoningBridge.CONFORMAL_ARTIFACT,
                "{\"alpha\":0.15,\"calibrationSamples\":["
                        + "{\"probs\":[0.92,0.04,0.04],\"trueClass\":0},"
                        + "{\"probs\":[0.88,0.06,0.06],\"trueClass\":0},"
                        + "{\"probs\":[0.90,0.05,0.05],\"trueClass\":0},"
                        + "{\"probs\":[0.85,0.08,0.07],\"trueClass\":0},"
                        + "{\"probs\":[0.05,0.90,0.05],\"trueClass\":1},"
                        + "{\"probs\":[0.06,0.88,0.06],\"trueClass\":1},"
                        + "{\"probs\":[0.04,0.92,0.04],\"trueClass\":1},"
                        + "{\"probs\":[0.08,0.84,0.08],\"trueClass\":1},"
                        + "{\"probs\":[0.10,0.10,0.80],\"trueClass\":2},"
                        + "{\"probs\":[0.12,0.08,0.80],\"trueClass\":2},"
                        + "{\"probs\":[0.09,0.09,0.82],\"trueClass\":2},"
                        + "{\"probs\":[0.11,0.11,0.78],\"trueClass\":2}"
                        + "]}");

        return graph;
    }

    @Test
    void verifyAndQueryUseDatalogFragilityDeepWhyNotBelnapAndConformal() throws Exception {
        AskGraphVerifyTool verifyTool = new AskGraphVerifyTool((String) null, mapper);

        // 1. Datalog-derived fact: BASED_IN(alice, boston) from WORKS_AT(alice, acme) + LOCATED_IN(acme, boston)
        ObjectNode p1 = mapper.createObjectNode();
        p1.put("atom", "BASED_IN(alice, boston)");
        ToolResult r1 = verifyTool.execute(p1, context);
        assertFalse(r1.isError(), r1.getOutput());
        JsonNode j1 = mapper.readTree(r1.getOutput());
        assertEquals("SUPPORTED", j1.path("verdict").asText(), r1.getOutput());
        assertEquals("datalog-derivation", j1.path("verdictBasis").asText());
        assertTrue(j1.has("fragility"), "expected fragility report: " + r1.getOutput());
        assertEquals("SUPPORTED", j1.path("conformalDecision").asText(),
                "expected conformalDecision: " + r1.getOutput());

        // 2. UNKNOWN fact with Datalog rules -> DeepWhyNot suggests missing facts
        ObjectNode p2 = mapper.createObjectNode();
        p2.put("atom", "BASED_IN(alice, seattle)");
        ToolResult r2 = verifyTool.execute(p2, context);
        assertFalse(r2.isError(), r2.getOutput());
        JsonNode j2 = mapper.readTree(r2.getOutput());
        assertEquals("UNKNOWN", j2.path("verdict").asText(), r2.getOutput());
        assertTrue(j2.has("deepWhyNot"), "expected deepWhyNot on UNKNOWN: " + r2.getOutput());
        assertTrue(j2.path("deepWhyNot").path("completionCount").asInt() >= 1, r2.getOutput());

        // 3. Contested claim: ADVISED(bob, beta) vs NOT_ADVISED(bob, beta) -> Belnap conflict detected
        ObjectNode p3 = mapper.createObjectNode();
        p3.put("atom", "ADVISED(bob, beta)");
        ToolResult r3 = verifyTool.execute(p3, context);
        assertFalse(r3.isError(), r3.getOutput());
        JsonNode j3 = mapper.readTree(r3.getOutput());
        assertTrue(j3.path("inconsistency").path("belnapConflictCount").asInt() >= 1, r3.getOutput());
        assertTrue(j3.path("inconsistency").path("claimBlame").asInt() >= 1, r3.getOutput());

        // 4. Conjunctive query joining observed + Datalog-derived BASED_IN
        AskGraphQueryTool queryTool = new AskGraphQueryTool((String) null, mapper);
        ObjectNode qp = mapper.createObjectNode();
        ArrayNode conjuncts = qp.putArray("conjuncts");
        ObjectNode c = conjuncts.addObject();
        c.put("predicate", "BASED_IN");
        c.putArray("args").add("?person").add("boston");
        ToolResult qr = queryTool.execute(qp, context);
        assertFalse(qr.isError(), qr.getOutput());
        JsonNode qj = mapper.readTree(qr.getOutput());
        assertTrue(qj.path("total").asInt() >= 1, "expected derived BASED_IN bindings: " + qr.getOutput());
        assertTrue(qr.getOutput().contains("alice"), qr.getOutput());
    }

    @Test
    void claimUsesDossierBuilderQbafDfQuadAndQeAndExcludesHeuristicCodeCalls() throws Exception {
        AskGraphClaimTool claimTool = new AskGraphClaimTool((String) null, mapper);

        // DF_QUAD on valid relation
        ObjectNode p1 = mapper.createObjectNode();
        p1.put("subject", "alice");
        p1.put("predicate", "WORKS_AT");
        p1.put("object", "acme");
        ToolResult r1 = claimTool.execute(p1, context);
        assertFalse(r1.isError(), r1.getOutput());
        JsonNode j1 = mapper.readTree(r1.getOutput());
        assertTrue(j1.path("fusionPerformed").asBoolean(), r1.getOutput());
        assertEquals("DF_QUAD", j1.path("qbafSemantics").asText());
        assertEquals("SUPPORTED", j1.path("verdict").asText(), r1.getOutput());

        // QE semantics opt-in on conflicted relation
        ObjectNode p2 = mapper.createObjectNode();
        p2.put("subject", "bob");
        p2.put("predicate", "ADVISED");
        p2.put("object", "beta");
        p2.put("semantics", "QE");
        ToolResult r2 = claimTool.execute(p2, context);
        assertFalse(r2.isError(), r2.getOutput());
        JsonNode j2 = mapper.readTree(r2.getOutput());
        assertEquals("QE", j2.path("qbafSemantics").asText());
        assertTrue(j2.path("supportingCount").asInt() >= 1, r2.getOutput());
        assertTrue(j2.path("refutingCount").asInt() >= 1, r2.getOutput());
        assertTrue(j2.path("inconsistency").path("belnapConflictCount").asInt() >= 1, r2.getOutput());

        // Heuristic code CALLS relation must NOT be treated as verified direct fact
        ObjectNode p3 = mapper.createObjectNode();
        p3.put("subject", "alice");
        p3.put("predicate", "CALLS");
        p3.put("object", "orphan-fn");
        ToolResult r3 = claimTool.execute(p3, context);
        assertFalse(r3.isError(), r3.getOutput());
        JsonNode j3 = mapper.readTree(r3.getOutput());
        assertEquals("UNKNOWN", j3.path("verdict").asText(),
                "heuristic code call must not produce SUPPORTED: " + r3.getOutput());
        assertEquals(0, j3.path("supportingCount").asInt(), r3.getOutput());
    }

    @Test
    void explainFusedTriggersPcr5OnHighConflictAndSynthesizeUsesAnswerSynthesizer() throws Exception {
        AskGraphFusedTool fusedTool = new AskGraphFusedTool(null, mapper);

        // High-conflict claim (ADVISED + NOT_ADVISED) -> PCR5_HIGH_CONFLICT
        ObjectNode fp1 = mapper.createObjectNode();
        fp1.put("target", "ADVISED(bob, beta)");
        ToolResult fr1 = fusedTool.execute(fp1, context);
        assertFalse(fr1.isError(), fr1.getOutput());
        JsonNode fj1 = mapper.readTree(fr1.getOutput());
        assertEquals("PCR5_HIGH_CONFLICT", fj1.path("fusionMethod").asText(), fr1.getOutput());
        assertTrue(fj1.path("maxPairwiseConflictK").asDouble() > 0.45, fr1.getOutput());

        // Non-conflicting claim -> SUBJECTIVE_LOGIC_AVERAGING
        ObjectNode fp2 = mapper.createObjectNode();
        fp2.put("target", "WORKS_AT(alice, acme)");
        ToolResult fr2 = fusedTool.execute(fp2, context);
        assertFalse(fr2.isError(), fr2.getOutput());
        JsonNode fj2 = mapper.readTree(fr2.getOutput());
        assertEquals("SUBJECTIVE_LOGIC_AVERAGING", fj2.path("fusionMethod").asText(), fr2.getOutput());
        assertTrue(fj2.path("fusedConfidence").asDouble() > 0.7, fr2.getOutput());

        // AnswerSynthesizer with dense embeddings + PPR + type filter
        AskGraphSynthesizeTool synthTool = new AskGraphSynthesizeTool((String) null, mapper);
        ObjectNode sp = mapper.createObjectNode();
        sp.put("query", "who leads Acme labs?");
        sp.put("expectedType", "PERSON");
        ToolResult sr = synthTool.execute(sp, context);
        assertFalse(sr.isError(), sr.getOutput());
        JsonNode sj = mapper.readTree(sr.getOutput());
        assertTrue(sj.path("synthesisPerformed").asBoolean(), sr.getOutput());
        assertTrue(sj.path("answerCount").asInt() >= 1, sr.getOutput());
        assertEquals("alice", sj.path("answers").get(0).path("entityId").asText(), sr.getOutput());
    }

    @Test
    void retractSupportsAtmsDryRunAndBeliefRevisionAndExplainSupportsProvShapleyBelnap() throws Exception {
        // 1. AskGraphExplain with PROV-N, Shapley attribution, and Belnap inconsistency
        AskGraphExplainTool explainTool = new AskGraphExplainTool((String) null, mapper);
        ObjectNode ep = mapper.createObjectNode();
        ep.put("atom", "BASED_IN(alice, boston)");
        ep.put("format", "prov-n");
        ep.put("attribution", "shapley");
        ep.put("inconsistency", true);
        ToolResult er = explainTool.execute(ep, context);
        assertFalse(er.isError(), er.getOutput());
        assertTrue(er.getOutput().contains("document"), "expected PROV-N output: " + er.getOutput());
        assertTrue(er.getOutput().contains("Shapley Attribution"), er.getOutput());
        assertTrue(er.getOutput().contains("Belnap Neighborhood Inconsistency"), er.getOutput());

        // 2. PROV-JSON format
        ObjectNode epJson = mapper.createObjectNode();
        epJson.put("atom", "WORKS_AT(alice, acme)");
        epJson.put("format", "prov-json");
        ToolResult erJson = explainTool.execute(epJson, context);
        assertFalse(erJson.isError(), erJson.getOutput());
        assertTrue(erJson.getOutput().contains("PROV-JSON"), erJson.getOutput());

        // 3. ATMS dryRun=true previews retraction cascade WITHOUT mutating .kgraph
        AskGraphRetractTool retractTool = new AskGraphRetractTool((String) null, mapper);
        ObjectNode rpDry = mapper.createObjectNode();
        rpDry.put("atomKey", "WORKS_AT(alice, acme)");
        rpDry.put("dryRun", true);
        ToolResult rrDry = retractTool.execute(rpDry, context);
        assertFalse(rrDry.isError(), rrDry.getOutput());
        JsonNode rjDry = mapper.readTree(rrDry.getOutput());
        assertEquals("DRY_RUN_PREVIEW", rjDry.path("status").asText(), rrDry.getOutput());
        assertTrue(rjDry.path("dryRun").asBoolean());
        assertEquals(0, rjDry.path("removed").asInt());
        assertTrue(rjDry.path("dependentAtomsUnsupported").toString().contains("BASED_IN(alice, boston)"),
                "expected ATMS cascade to flag BASED_IN(alice, boston): " + rrDry.getOutput());

        // Verify relation is still intact after dryRun
        UnifiedGraph afterDry = UnifiedGraph.load(graphPath);
        assertTrue(afterDry.relations().stream().anyMatch(r -> "r1".equals(r.id())));

        // 4. Actual mode=revise removes relation
        ObjectNode rpRevise = mapper.createObjectNode();
        rpRevise.put("atomKey", "WORKS_AT(alice, acme)");
        rpRevise.put("mode", "revise");
        ToolResult rrRevise = retractTool.execute(rpRevise, context);
        assertFalse(rrRevise.isError(), rrRevise.getOutput());
        UnifiedGraph afterRevise = UnifiedGraph.load(graphPath);
        assertFalse(afterRevise.relations().stream().anyMatch(r -> "r1".equals(r.id())));
    }

    @Test
    void bayesMreWoeNextEvidenceAndGraphSearchPprCommunitiesAndReasoningQueryIntentsWork() throws Exception {
        // 1. graph_bayes: mre, woe, next_evidence
        GraphBayesTool bayesTool = new GraphBayesTool(null, mapper);

        ObjectNode mre = mapper.createObjectNode();
        mre.put("action", "mre");
        mre.set("evidence", mapper.valueToTree(Map.of("alice", "true")));
        ToolResult mreRes = bayesTool.execute(mre, context);
        assertFalse(mreRes.isError(), mreRes.getOutput());
        JsonNode mreJson = mapper.readTree(mreRes.getOutput());
        assertTrue(mreJson.has("mreAssignment") && mreJson.has("generalizedBayesFactor"), mreRes.getOutput());

        ObjectNode woe = mapper.createObjectNode();
        woe.put("action", "woe");
        woe.put("query_node", "boston");
        woe.set("evidence", mapper.valueToTree(Map.of("alice", "true")));
        ToolResult woeRes = bayesTool.execute(woe, context);
        assertFalse(woeRes.isError(), woeRes.getOutput());
        JsonNode woeJson = mapper.readTree(woeRes.getOutput());
        assertTrue(woeJson.path("findingWeights").isArray() && !woeJson.path("findingWeights").isEmpty(),
                woeRes.getOutput());

        ObjectNode voi = mapper.createObjectNode();
        voi.put("action", "next_evidence");
        voi.put("node_id", "boston");
        voi.set("evidence", mapper.valueToTree(Map.of("alice", "true")));
        ToolResult voiRes = bayesTool.execute(voi, context);
        assertFalse(voiRes.isError(), voiRes.getOutput());
        JsonNode voiJson = mapper.readTree(voiRes.getOutput());
        assertTrue(voiJson.path("nextEvidenceCandidates").isArray()
                && !voiJson.path("nextEvidenceCandidates").isEmpty(), voiRes.getOutput());

        // 2. graph_search: HYBRID (PPR) and GLOBAL (Louvain communities)
        GraphRagSearchTool searchTool = new GraphRagSearchTool(null, mapper);

        ObjectNode hybridParams = mapper.createObjectNode();
        hybridParams.put("query", "Alice");
        hybridParams.put("search_type", "hybrid");
        hybridParams.put("max_results", 8);
        ToolResult hybridRes = searchTool.execute(hybridParams, context);
        assertFalse(hybridRes.isError(), hybridRes.getOutput());
        assertTrue(hybridRes.getOutput().contains("Alice Chen"), hybridRes.getOutput());
        assertTrue(hybridRes.getOutput().contains("Acme Corp") || hybridRes.getOutput().contains("Bob Smith"),
                "expected PPR-expanded neighbors in hybrid search: " + hybridRes.getOutput());

        ObjectNode globalParams = mapper.createObjectNode();
        globalParams.put("query", "robotics");
        globalParams.put("search_type", "global");
        ToolResult globalRes = searchTool.execute(globalParams, context);
        assertFalse(globalRes.isError(), globalRes.getOutput());
        assertTrue(globalRes.getOutput().contains("### Community Summaries"),
                "expected Louvain community summaries in global search: " + globalRes.getOutput());

        // 3. graph_reasoning_query: SUBGRAPH and COMMUNITIES
        GraphReasoningQueryTool queryTool = new GraphReasoningQueryTool((String) null, mapper);

        ObjectNode subParams = mapper.createObjectNode();
        subParams.put("operation", "SUBGRAPH");
        subParams.put("entityId", "alice");
        subParams.put("maxDepth", 2);
        ToolResult subRes = queryTool.execute(subParams, context);
        assertFalse(subRes.isError(), subRes.getOutput());
        assertTrue(subRes.getOutput().contains("Alice") || subRes.getOutput().contains("alice"), subRes.getOutput());

        ObjectNode commParams = mapper.createObjectNode();
        commParams.put("operation", "COMMUNITIES");
        ToolResult commRes = queryTool.execute(commParams, context);
        assertFalse(commRes.isError(), commRes.getOutput());
        assertTrue(commRes.getOutput().toLowerCase().contains("communit"), commRes.getOutput());
    }

    @Test
    void localEnrichLearnPslInferCommunitiesAndSnapshotsWorkEndToEnd() throws Exception {
        KnowledgeGraphTool kgTool = new KnowledgeGraphTool(null, mapper);

        // 1. Enrich: entity↔chunk MENTIONED_IN links, timestamp normalization, communities
        ObjectNode enrichParams = mapper.createObjectNode().put("action", "enrich");
        ToolResult enrichRes = kgTool.execute(enrichParams, context);
        assertFalse(enrichRes.isError(), enrichRes.getOutput());
        JsonNode enrichJson = mapper.readTree(enrichRes.getOutput());
        assertTrue(enrichJson.path("chunkLinksAdded").asInt() >= 1, enrichRes.getOutput());
        assertTrue(enrichJson.path("timestampsNormalized").asInt() >= 2, enrichRes.getOutput());
        assertTrue(enrichJson.path("communityCount").asInt() >= 1, enrichRes.getOutput());

        // 2. Learn: UnifiedGraphReasoningLifecycle (decoupled truth + salience + PSL + MEBN + communities)
        ObjectNode learnParams = mapper.createObjectNode().put("action", "learn");
        ToolResult learnRes = kgTool.execute(learnParams, context);
        assertFalse(learnRes.isError(), learnRes.getOutput());
        JsonNode learnJson = mapper.readTree(learnRes.getOutput());
        assertEquals("COMPLETED", learnJson.path("status").asText(), learnRes.getOutput());
        assertTrue(learnJson.path("communitiesAttached").asBoolean(), learnRes.getOutput());
        assertFalse(learnJson.path("reasoningStale").asBoolean(), learnRes.getOutput());

        // Verify decoupled weight maps persisted
        UnifiedGraph learned = UnifiedGraph.load(graphPath);
        assertFalse(learned.weightMap(UnifiedGraphReasoningLifecycle.ENTITY_SALIENCE_WEIGHT_MAP).isEmpty());
        assertFalse(learned.weightMap(UnifiedGraphReasoningLifecycle.RELATION_TRUTH_WEIGHT_MAP).isEmpty());

        // 3. graph_psl ADMM inference over archived portable PSL program
        GraphPslTool pslTool = new GraphPslTool(mapper);
        ObjectNode pslParams = mapper.createObjectNode();
        pslParams.put("maxIterations", 100);
        ToolResult pslRes = pslTool.execute(pslParams, context);
        assertFalse(pslRes.isError(), pslRes.getOutput());
        JsonNode pslJson = mapper.readTree(pslRes.getOutput());
        assertEquals("OK", pslJson.path("status").asText(), pslRes.getOutput());
        assertTrue(pslJson.path("logicalRuleCount").asInt() >= 1, pslRes.getOutput());
        assertTrue(pslJson.path("converged").asBoolean(), pslRes.getOutput());

        // 4. Local snapshots: create -> mutate -> restore -> delete
        ObjectNode snapCreate = mapper.createObjectNode()
                .put("action", "create_snapshot").put("label", "before-mutation");
        ToolResult snapCreated = kgTool.execute(snapCreate, context);
        assertFalse(snapCreated.isError(), snapCreated.getOutput());
        String snapId = mapper.readTree(snapCreated.getOutput()).path("snapshotId").asText();
        assertFalse(snapId.isBlank());

        // Mutate graph by deleting a node, then restore snapshot
        UnifiedGraph mutated = UnifiedGraph.load(graphPath);
        int origEntities = mutated.entityCount();
        mutated.addEntity(GraphEntity.builder("ephemeral-temp").type("TEMP").label("Temp").build());
        mutated.save(graphPath);
        assertEquals(origEntities + 1, UnifiedGraph.load(graphPath).entityCount());

        ObjectNode snapRestore = mapper.createObjectNode()
                .put("action", "restore_snapshot").put("snapshot_id", snapId);
        ToolResult restored = kgTool.execute(snapRestore, context);
        assertFalse(restored.isError(), restored.getOutput());
        assertEquals(origEntities, UnifiedGraph.load(graphPath).entityCount());

        ObjectNode snapDelete = mapper.createObjectNode()
                .put("action", "delete_snapshot").put("snapshot_id", snapId);
        ToolResult deleted = kgTool.execute(snapDelete, context);
        assertFalse(deleted.isError(), deleted.getOutput());
    }

    @Test
    void localGraphSimulateRunsFullSandboxLifecycleAndPromotesIntoGraph() throws Exception {
        GraphSimulateTool simTool = new GraphSimulateTool(null, mapper);

        // 1. List scenarios
        ToolResult scRes = simTool.execute(mapper.createObjectNode().put("action", "scenarios"), context);
        assertFalse(scRes.isError(), scRes.getOutput());
        JsonNode scenarios = mapper.readTree(scRes.getOutput()).path("scenarios");
        assertTrue(scenarios.isArray() && !scenarios.isEmpty(), scRes.getOutput());
        String scenarioId = scenarios.get(0).path("id").asText();

        // 2. Create run in STEP mode
        ObjectNode create = mapper.createObjectNode()
                .put("action", "create_run")
                .put("scenario_id", scenarioId)
                .put("mode", "STEP")
                .put("seed", 42L);
        ToolResult created = simTool.execute(create, context);
        assertFalse(created.isError(), created.getOutput());
        String runId = mapper.readTree(created.getOutput()).path("runId").asText();
        assertFalse(runId.isBlank());

        // 3. Step + play + reason + ground_truth
        assertFalse(simTool.execute(mapper.createObjectNode().put("action", "step").put("run_id", runId), context).isError());
        assertFalse(simTool.execute(mapper.createObjectNode().put("action", "play").put("run_id", runId), context).isError());

        ToolResult reasonRes = simTool.execute(
                mapper.createObjectNode().put("action", "reason").put("run_id", runId), context);
        assertFalse(reasonRes.isError(), reasonRes.getOutput());

        ToolResult gtRes = simTool.execute(
                mapper.createObjectNode().put("action", "ground_truth").put("run_id", runId), context);
        assertFalse(gtRes.isError(), gtRes.getOutput());
        assertTrue(mapper.readTree(gtRes.getOutput()).has("macroF1"), gtRes.getOutput());

        // 4. Promote into project-local graph & verify entities grew
        int before = UnifiedGraph.load(graphPath).entityCount();
        ToolResult promoteRes = simTool.execute(
                mapper.createObjectNode().put("action", "promote").put("run_id", runId), context);
        assertFalse(promoteRes.isError(), promoteRes.getOutput());
        assertTrue(mapper.readTree(promoteRes.getOutput()).path("promoted").asBoolean());
        assertTrue(UnifiedGraph.load(graphPath).entityCount() > before);

        // 5. Delete sandbox run
        ToolResult delRes = simTool.execute(
                mapper.createObjectNode().put("action", "delete").put("run_id", runId), context);
        assertFalse(delRes.isError(), delRes.getOutput());
    }

    @Test
    void graphPslToolIsRegisteredInBuiltinExtensionsDynamicGroupsAndPermissions() {
        var graphExt = new BuiltinToolExtensions.Graph();
        assertTrue(graphExt.descriptor().tools().stream().anyMatch(t -> "graph_psl".equals(t.id())));

        DynamicToolManager dtm = new DynamicToolManager();
        GraphPslTool pslTool = new GraphPslTool(mapper);
        dtm.register(pslTool.id(), pslTool.description(), pslTool.parameterSchema());
        assertTrue(dtm.activateGroup("graph_analysis").contains("graph_psl"));

        PermissionService perms = new PermissionService();
        assertEquals(PermissionService.PermissionResult.ALLOWED,
                perms.check(null, "graph_psl", "PSL MAP inference"));
    }

    @Test
    void enhancedVerifySurfacesMultiHopPathsObservedFactsAndBlocksVPivots() throws Exception {
        // Build an open-schema crawled graph (hashed semantic IDs, human-readable labels, no hand-authored rules).
        UnifiedGraph openGraph = new UnifiedGraph().graphId("open-schema");
        openGraph.addEntity(GraphEntity.builder("ent:alice").type("PERSON").label("Alice").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("ent:bob").type("PERSON").label("Bob").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("ent:acmenyc").type("ORG").label("AcmeNYC").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("ent:acme").type("ORG").label("Acme Corporation").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("ent:nyc").type("LOCATION").label("NYC").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("ent:secops").type("TEAM").label("SecOps").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("ent:vault").type("SYSTEM").label("AuditVault").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("ent:globex").type("ORG").label("Globex").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("ent:ceeu").type("CERT").label("CE-EU").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("ent:nordic").type("ORG").label("NordicFab").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("ent:act").type("PRODUCT").label("ActuatorZ9").confidence(0.95).build());
        openGraph.addEntity(GraphEntity.builder("chunk:1").type("CHUNK").label("Chunk 1").confidence(1.0).build());

        // Valid multi-hop chains
        openGraph.addRelation(GraphRelation.builder("r-w1", "ent:alice", "ent:acmenyc").type("WORKS_AT").confidence(0.95).build());
        openGraph.addRelation(GraphRelation.builder("r-w2", "ent:bob", "ent:acmenyc").type("WORKS_AT").confidence(0.95).build());
        openGraph.addRelation(GraphRelation.builder("r-sub", "ent:acme", "ent:acmenyc").type("HAS_SUBSIDIARY").confidence(0.95).build());
        openGraph.addRelation(GraphRelation.builder("r-hq", "ent:acme", "ent:nyc").type("HEADQUARTERED_IN").confidence(0.95).build());
        openGraph.addRelation(GraphRelation.builder("r-mem", "ent:alice", "ent:secops").type("MEMBER_OF").confidence(0.95).build());
        openGraph.addRelation(GraphRelation.builder("r-acc", "ent:secops", "ent:vault").type("HAS_ACCESS_TO").confidence(0.95).build());
        openGraph.addRelation(GraphRelation.builder("r-mfg", "ent:act", "ent:nordic").type("MANUFACTURED_BY").confidence(0.95).build());
        openGraph.addRelation(GraphRelation.builder("r-cert", "ent:nordic", "ent:ceeu").type("CERTIFIED_UNDER").confidence(0.95).build());
        // Structural container edges linking unrelated Alice & Globex through the same CHUNK
        openGraph.addRelation(GraphRelation.builder("r-c1", "ent:alice", "chunk:1").type("MENTIONED_IN").confidence(1.0).build());
        openGraph.addRelation(GraphRelation.builder("r-c2", "ent:globex", "chunk:1").type("MENTIONED_IN").confidence(1.0).build());
        openGraph.save(graphPath);

        AskGraphVerifyTool verifyTool = new AskGraphVerifyTool((String) null, mapper);

        // 1. 2-hop compositional chain with inverse HAS_SUBSIDIARY: human-readable labels, verdict remains sound UNKNOWN
        JsonNode emp = mapper.readTree(verifyTool.execute(
                mapper.createObjectNode().put("atom", "isEmployedBy(Alice, Acme)"), context).getOutput());
        assertEquals("UNKNOWN", emp.path("verdict").asText(), emp.toString());
        assertEquals(2, emp.path("relatedPaths").get(0).path("hops").asInt(), emp.toString());
        String empAtoms = emp.path("relatedPathAtoms").toString();
        assertTrue(empAtoms.contains("WORKS_AT(Alice, AcmeNYC)"), empAtoms);
        assertTrue(empAtoms.contains("HAS_SUBSIDIARY(Acme Corporation, AcmeNYC)"), empAtoms);

        // 2. 3-hop chain: Alice -> AcmeNYC <- Acme Corporation -> NYC
        JsonNode loc = mapper.readTree(verifyTool.execute(
                mapper.createObjectNode().put("atom", "employerLocatedIn(Alice, NYC)"), context).getOutput());
        assertEquals(3, loc.path("relatedPaths").get(0).path("hops").asInt(), loc.toString());
        assertTrue(loc.path("relatedPathAtoms").toString().contains("HEADQUARTERED_IN(Acme Corporation, NYC)"), loc.toString());

        // 3. Normalized identifier match: CE_EU resolves "CE-EU"
        JsonNode cert = mapper.readTree(verifyTool.execute(
                mapper.createObjectNode().put("atom", "eligibleForRegion(ActuatorZ9, CE_EU)"), context).getOutput());
        assertEquals(2, cert.path("relatedPaths").get(0).path("hops").asInt(), cert.toString());
        assertTrue(cert.path("relatedPathAtoms").toString().contains("CERTIFIED_UNDER(NordicFab, CE-EU)"), cert.toString());

        // 4. Same-predicate V-pivot guard: Bob --WORKS_AT--> AcmeNYC <--WORKS_AT-- Alice --MEMBER_OF--> SecOps must NOT leak
        JsonNode vPivot = mapper.readTree(verifyTool.execute(
                mapper.createObjectNode().put("atom", "memberOf(Bob, SecOps)"), context).getOutput());
        assertEquals("UNKNOWN", vPivot.path("verdict").asText(), vPivot.toString());
        assertTrue(vPivot.path("relatedPaths").isMissingNode() || vPivot.path("relatedPaths").isEmpty(),
                "V-pivot must not connect co-workers across identical WORKS_AT edges: " + vPivot);

        // 5. Structural container exclusion: Alice & Globex share chunk:1 via MENTIONED_IN -> must NOT connect
        JsonNode container = mapper.readTree(verifyTool.execute(
                mapper.createObjectNode().put("atom", "isEmployedBy(Alice, Globex)"), context).getOutput());
        assertTrue(container.path("relatedPaths").isMissingNode() || container.path("relatedPaths").isEmpty(),
                "Container CHUNK/MENTIONED_IN edges must not connect unrelated entities: " + container);

        // 6. Observed same-predicate fact surfacing: headquarteredIn(Acme, London) surfaces HEADQUARTERED_IN(Acme, NYC)
        JsonNode hq = mapper.readTree(verifyTool.execute(
                mapper.createObjectNode().put("atom", "headquarteredIn(Acme, London)"), context).getOutput());
        assertEquals("UNKNOWN", hq.path("verdict").asText(), hq.toString());
        assertTrue(hq.path("observedSubjectFacts").toString().contains("HEADQUARTERED_IN(Acme Corporation, NYC)"), hq.toString());
    }
}
