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

import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.graph.reasoning.bayesian.BayesianNetwork;
import ai.kompile.graph.reasoning.bayesian.GraphBayesianNetworkBuilder;
import ai.kompile.graph.reasoning.community.GraphCommunitySummary;
import ai.kompile.graph.reasoning.embedding.Embeddings;
import ai.kompile.graph.reasoning.explain.ReasoningTrace;
import ai.kompile.graph.reasoning.explain.ReasoningTraceRenderer;
import ai.kompile.graph.reasoning.fol.InferredFact;
import ai.kompile.graph.reasoning.fol.grounding.ConjunctiveQueryEngine;
import ai.kompile.graph.reasoning.fol.grounding.QueryBinding;
import ai.kompile.graph.reasoning.hybrid.HybridReasoner;
import ai.kompile.graph.reasoning.lifecycle.UnifiedGraphReasoningLifecycle;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.query.PersonalizedPageRank;
import ai.kompile.graph.reasoning.query.PredicateNames;
import ai.kompile.graph.reasoning.subgraph.SubgraphMaterializer;
import ai.kompile.graph.reasoning.subgraph.SubgraphSpec;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import ai.kompile.project.KompileProjectStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ai.kompile.graph.reasoning.fol.Fact;
import ai.kompile.graph.reasoning.fol.InMemoryInferredFactStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Enhanced project-local dispatcher wired from {@link ai.kompile.cli.main.chat.tools.OfflineToolRuntime}
 * and {@link ai.kompile.cli.main.chat.tools.KnowledgeGraphTool}.
 *
 * <p>Delegates base CRUD/routing to {@link LocalProjectGraphBackend} while upgrading local chat
 * execution with the full pure-Java {@code kompile-graph-reasoning} suite via
 * {@link LocalGraphReasoningBridge} and {@link LocalGraphSimulator}.</p>
 */
public final class LocalGraphEnhancedDispatcher {

    public static final Set<String> ENHANCED_KG_ACTIONS = Set.of(
            "learn", "enrich", "communities", "psl_infer",
            "create_snapshot", "restore_snapshot", "delete_snapshot",
            "ontology_readiness", "search_terms", "get_term", "find_concept_path", "check_answerable");

    private static final KompileProjectStore PROJECT_STORE = new KompileProjectStore();

    private LocalGraphEnhancedDispatcher() { }

    /** Execute an enhanced offline tool call, falling back to {@code baseBackend} when appropriate. */
    public static ToolResult executeOfflineTool(
            String toolId,
            JsonNode params,
            ToolContext context,
            ObjectMapper mapper,
            LocalProjectGraphBackend baseBackend) {
        try {
            return switch (toolId) {
                case "ask_graph_claim" -> enhancedClaim(params, context, mapper);
                case "ask_graph_explain_fused" -> enhancedFused(params, context, mapper);
                case "ask_graph_synthesize" -> enhancedSynthesize(params, context, mapper);
                case "ask_graph_verify" -> enhancedVerify(params, context, mapper, baseBackend);
                case "ask_graph_query" -> enhancedQuery(params, context, mapper, baseBackend);
                case "ask_graph_retract" -> enhancedRetract(params, context, mapper, baseBackend);
                case "ask_graph_explain" -> enhancedExplain(params, context, mapper, baseBackend);
                case "graph_bayes" -> enhancedBayes(params, context, mapper, baseBackend);
                case "graph_search" -> enhancedGraphSearch(params, context, mapper, baseBackend);
                case "graph_simulate" -> enhancedSimulate(params, context, mapper);
                case "graph_psl" -> executePslInfer(params, context, mapper);
                default -> baseBackend.executeOfflineTool(toolId, params, context);
            };
        } catch (Exception e) {
            return ToolResult.error(toolId + " local error: " + safeMessage(e));
        }
    }

    /** Execute enhanced local {@code knowledge_graph} actions without touching remote routes. */
    public static ToolResult executeKnowledgeGraphAction(
            String action,
            JsonNode params,
            ToolContext context,
            ObjectMapper mapper) {
        try {
            return switch (action) {
                case "learn" -> executeLocalLearn(params, context, mapper);
                case "enrich" -> executeLocalEnrich(params, context, mapper);
                case "communities" -> executeLocalCommunities(params, context, mapper);
                case "psl_infer" -> executePslInfer(params, context, mapper);
                case "create_snapshot", "restore_snapshot", "delete_snapshot" ->
                        executeLocalSnapshot(action, params, context, mapper);
                case "ontology_readiness" ->
                        LocalOntologyExplorationHelper.readiness(loadSelectedGraph(context, params).graph(), mapper);
                case "search_terms" ->
                        LocalOntologyExplorationHelper.searchTerms(loadSelectedGraph(context, params).graph(), params, mapper);
                case "get_term" ->
                        LocalOntologyExplorationHelper.getTerm(loadSelectedGraph(context, params).graph(), params, mapper);
                case "find_concept_path" ->
                        LocalOntologyExplorationHelper.findConceptPath(loadSelectedGraph(context, params).graph(), params, mapper);
                case "check_answerable" ->
                        LocalOntologyExplorationHelper.checkAnswerable(loadSelectedGraph(context, params).graph(), params, mapper);
                default -> ToolResult.error("Unsupported enhanced local action: " + action);
            };
        } catch (Exception e) {
            return ToolResult.error("knowledge_graph." + action + " local error: " + safeMessage(e));
        }
    }

    // ── Claim (DossierBuilder + QBAF DF-QuAD/QE + KGE + Belnap) ──────────────

    private static ToolResult enhancedClaim(JsonNode params, ToolContext context, ObjectMapper mapper)
            throws Exception {
        String subject = text(params, "subject");
        String predicate = text(params, "predicate");
        String object = text(params, "object");
        if (subject == null || predicate == null || object == null) {
            return ToolResult.error("subject, predicate, and object are required");
        }
        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        String subjId = resolveEntityId(graph, subject);
        String objId = resolveEntityId(graph, object);
        if (subjId == null) subjId = subject;
        if (objId == null) objId = object;

        LocalGraphReasoningBridge.LocalKb kb = LocalGraphReasoningBridge.buildLocalKb(graph, true);
        boolean kgeFresh = !isStale(graph, "learning.kgeStale", "codeKgeGeneration.");
        String semantics = params.path("semantics").asText("DF_QUAD");
        ObjectNode out = LocalGraphReasoningBridge.assessClaim(
                graph, kb, subjId, predicate, objId, kgeFresh, semantics, mapper);
        attachEnvelope(out, loaded);
        return jsonSuccess("ask_graph_claim: " + subject + " " + predicate + " " + object, out, mapper,
                Map.of("backend", "project-local",
                        "verdict", out.path("verdict").asText("UNKNOWN"),
                        "fusedScore", out.path("fusedScore").asDouble(0.5),
                        "fusionPerformed", true));
    }

    // ── Multi-modality Fused Explain (HighConflictFusion PCR5/TBM + SL) ──────

    private static ToolResult enhancedFused(JsonNode params, ToolContext context, ObjectMapper mapper)
            throws Exception {
        String target = text(params, "target");
        if (target == null) {
            return ToolResult.error("target is required");
        }
        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        LocalGraphReasoningBridge.LocalKb kb = LocalGraphReasoningBridge.buildLocalKb(graph, true);
        boolean kgeFresh = !isStale(graph, "learning.kgeStale", "codeKgeGeneration.");
        boolean reasoningFresh = !isStale(graph, UnifiedGraphReasoningLifecycle.REASONING_STALE_META,
                "codeLearningGeneration.");
        ObjectNode out = LocalGraphReasoningBridge.explainFused(
                graph, kb, target, kgeFresh, reasoningFresh, mapper);
        if (params.path("preserve_uncertainty").asBoolean(false)) {
            double fusedScore = out.has("fusedConfidence")
                    ? out.path("fusedConfidence").asDouble(0.5)
                    : out.path("fusedScore").asDouble(0.5);
            List<Double> modalityScores = new ArrayList<>();
            JsonNode channels = out.path("channels");
            if (channels.isArray()) {
                for (JsonNode ch : channels) {
                    if (ch.has("score")) modalityScores.add(ch.path("score").asDouble());
                    else if (ch.has("confidence")) modalityScores.add(ch.path("confidence").asDouble());
                }
            }
            GraphRuleBookAuditor.UncertaintySummary uncertainty =
                    GraphRuleBookAuditor.assessFused(fusedScore, modalityScores, 0.5);
            out.set("uncertaintyPreservation", uncertainty.toJson(mapper));
        }
        Map<String, Object> fusedMeta = new LinkedHashMap<>();
        fusedMeta.put("backend", "project-local");
        fusedMeta.put("target", target);
        fusedMeta.put("fusionMethod", out.path("fusionMethod").asText("NONE"));
        if (params.path("audit_rules").asBoolean(false)) {
            GraphRuleBookAuditor.AuditReport audit = GraphRuleBookAuditor.induceAndAudit(graph);
            out.set("ruleBookAudit", audit.toJson(mapper));
            fusedMeta.put("ruleAuditAnomalyCount", audit.anomalies().size());
            fusedMeta.put("polysemyFindingCount", audit.polysemyFindings().size());
            if (!audit.relationReliability().isEmpty()) {
                fusedMeta.put("weakestRelationType", audit.relationReliability().get(0).relationType());
            }
        }
        attachEnvelope(out, loaded);
        return jsonSuccess("ask_graph_explain_fused: " + target, out, mapper, fusedMeta);
    }

    // ── Answer Synthesis (AnswerSynthesizer + PPR + Dense Vectors + Opinions) ─

    private static ToolResult enhancedSynthesize(JsonNode params, ToolContext context, ObjectMapper mapper)
            throws Exception {
        String query = text(params, "query");
        if (query == null) {
            return ToolResult.error("query is required");
        }
        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        String expectedType = text(params, "expectedType");
        int maxCandidates = Math.max(1, Math.min(100, params.path("maxCandidates").asInt(10)));
        boolean reasoningFresh = !isStale(graph, UnifiedGraphReasoningLifecycle.REASONING_STALE_META,
                "codeLearningGeneration.");
        ObjectNode out = LocalGraphReasoningBridge.synthesizeAnswers(
                graph, query, expectedType, maxCandidates, reasoningFresh, mapper);
        attachEnvelope(out, loaded);
        return jsonSuccess("ask_graph_synthesize: " + query, out, mapper,
                Map.of("backend", "project-local", "answerCount", out.path("answerCount").asInt(0)));
    }

    // ── Verify (Base + NOT_ + Datalog + DeepWhyNot + Fragility + Belnap) ─────

    private static ToolResult enhancedVerify(
            JsonNode params, ToolContext context, ObjectMapper mapper, LocalProjectGraphBackend baseBackend)
            throws Exception {
        ToolResult base = baseBackend.executeOfflineTool("ask_graph_verify", params, context);
        if (base.isError()) return base;
        ObjectNode result = (ObjectNode) mapper.readTree(base.getOutput());
        String atomText = text(params, "atom");
        if (atomText == null) return base;

        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        LocalGraphReasoningBridge.LocalKb kb = LocalGraphReasoningBridge.buildLocalKb(graph, true);

        ParsedAtom parsed = parseAtom(atomText);
        if (parsed != null) {
            String subj = resolveEntityId(graph, parsed.subject());
            String obj = parsed.object() == null ? null : resolveEntityId(graph, parsed.object());
            String canonicalKey = obj != null
                    ? parsed.predicate() + "(" + (subj != null ? subj : parsed.subject()) + ", " + obj + ")"
                    : parsed.predicate() + "(" + (subj != null ? subj : parsed.subject()) + ")";

            // Check explicit NOT_<predicate> counter-evidence
            double threshold = params.hasNonNull("minConfidence") ? params.path("minConfidence").asDouble(0.5) : 0.5;
            if (subj != null && obj != null) {
                String negKey = PredicateNames.key("NOT_" + parsed.predicate());
                List<GraphRelation> counters = graph.outgoing(subj).stream()
                        .filter(r -> obj.equals(r.targetId())
                                && !LocalGraphReasoningBridge.isHeuristicCodeCall(r)
                                && PredicateNames.key(r.type()).equals(negKey)
                                && r.strength() > 0.0)
                        .toList();
                if (!counters.isEmpty()) {
                    double maxCounter = counters.stream().mapToDouble(GraphRelation::strength).max().orElse(0.0);
                    ArrayNode counterArr = result.putArray("counterEvidence");
                    counters.forEach(r -> counterArr.add(r.type() + "(" + r.sourceId() + ", " + r.targetId() + ")"));
                    if (maxCounter >= threshold && !"SUPPORTED".equals(result.path("verdict").asText())) {
                        result.put("verdict", "REFUTED");
                        result.put("confidence", maxCounter);
                        result.put("verdictBasis", "negated-atom");
                        result.put("refutationBasis", "explicit-not-relation");
                    }
                }
            }

            // Check Datalog inferred facts if base verdict was UNKNOWN
            if ("UNKNOWN".equals(result.path("verdict").asText())) {
                Optional<InferredFact> derived = findInferred(kb, parsed.predicate(), subj, obj);
                if (derived.isPresent() && derived.get().value() >= threshold) {
                    InferredFact inf = derived.get();
                    result.put("verdict", "SUPPORTED");
                    result.put("confidence", inf.value());
                    result.put("verdictBasis", "datalog-derivation");
                    result.put("inferenceEngine", "RecursiveQueryEngine");
                    ArrayNode rulesArr = result.putArray("activatedRules");
                    inf.supportingRuleIds().forEach(rulesArr::add);
                    ArrayNode evArr = result.putArray("evidenceAtoms");
                    inf.supportingFactKeys().forEach(evArr::add);
                    result.remove("unknownReason");
                }
            }

            // On UNKNOWN binary claims, surface verified multi-hop semantic paths and/or
            // observed same-predicate facts for the subject without overstating the verdict.
            if ("UNKNOWN".equals(result.path("verdict").asText()) && parsed.object() != null) {
                List<String> summaryParts = new ArrayList<>();
                if (subj != null && obj != null && !subj.equals(obj)) {
                    List<LocalGraphReasoningBridge.SemanticPath> paths =
                            LocalGraphReasoningBridge.findSemanticRelationalPaths(graph, subj, obj, threshold, 3, 3);
                    if (!paths.isEmpty()) {
                        ArrayNode pathsArr = result.putArray("relatedPaths");
                        Set<String> flatAtoms = new LinkedHashSet<>();
                        for (LocalGraphReasoningBridge.SemanticPath sp : paths) {
                            ObjectNode pNode = pathsArr.addObject();
                            pNode.put("hops", sp.hops());
                            pNode.put("confidence", sp.minConfidence());
                            pNode.put("pathSummary", sp.pathSummary());
                            ArrayNode atomsArr = pNode.putArray("atoms");
                            for (String a : sp.formattedAtoms()) {
                                atomsArr.add(a);
                                flatAtoms.add(a);
                            }
                        }
                        ArrayNode flatArr = result.putArray("relatedPathAtoms");
                        flatAtoms.forEach(flatArr::add);
                        summaryParts.add(String.format(Locale.ROOT,
                                "No direct edge for %s, but authoritative %d-hop relational path connects %s and %s: %s",
                                atomText,
                                paths.get(0).hops(),
                                LocalGraphReasoningBridge.displayEntityLabel(graph, subj),
                                LocalGraphReasoningBridge.displayEntityLabel(graph, obj),
                                paths.get(0).pathSummary()));
                    }
                }
                if (subj != null) {
                    List<String> observed = LocalGraphReasoningBridge.findObservedSubjectFacts(
                            graph, subj, parsed.predicate(), threshold, 5);
                    if (!observed.isEmpty()) {
                        ArrayNode obsArr = result.putArray("observedSubjectFacts");
                        observed.forEach(obsArr::add);
                        summaryParts.add("Observed " + parsed.predicate() + " fact(s) for "
                                + LocalGraphReasoningBridge.displayEntityLabel(graph, subj)
                                + ": " + String.join(", ", observed));
                    }
                }
                if (!summaryParts.isEmpty()) {
                    result.put("relatedEvidenceSummary", String.join("; ", summaryParts));
                }
            }

            LocalGraphReasoningBridge.enrichVerification(
                    graph, kb, canonicalKey,
                    result.path("verdict").asText("UNKNOWN"),
                    result.path("confidence").asDouble(0.0),
                    result, mapper);
        }

        if (params.path("preserve_uncertainty").asBoolean(false)) {
            double threshold = params.hasNonNull("minConfidence") ? params.path("minConfidence").asDouble(0.5) : 0.5;
            String verdict = result.path("verdict").asText("UNKNOWN");
            double conf = result.path("confidence").asDouble(0.0);
            double calibrated = result.has("calibratedConfidence")
                    ? result.path("calibratedConfidence").asDouble(conf) : conf;
            JsonNode op = result.path("opinion");
            Double opB = (op.isObject() && op.has("b")) ? op.path("b").asDouble() : null;
            Double opD = (op.isObject() && op.has("d")) ? op.path("d").asDouble() : null;
            Double opU = (op.isObject() && op.has("u")) ? op.path("u").asDouble() : null;
            GraphRuleBookAuditor.UncertaintySummary uncertainty =
                    GraphRuleBookAuditor.assess(verdict, conf, calibrated, threshold, opB, opD, opU);
            result.set("uncertaintyPreservation", uncertainty.toJson(mapper));
        }

        return jsonSuccess(base.getTitle(), result, mapper,
                Map.of("backend", "project-local",
                        "verdict", result.path("verdict").asText("UNKNOWN"),
                        "confidence", result.path("confidence").asDouble(0.0)));
    }

    // ── Query (Base + Datalog derived bindings) ──────────────────────────────

    private static ToolResult enhancedQuery(
            JsonNode params, ToolContext context, ObjectMapper mapper, LocalProjectGraphBackend baseBackend)
            throws Exception {
        ToolResult base = baseBackend.executeOfflineTool("ask_graph_query", params, context);
        if (base.isError()) return base;

        String temporalQuery = firstNonBlank(text(params, "temporalQuery"), text(params, "temporal_query"));
        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        boolean hasDatalogRules = !LocalGraphReasoningBridge.loadDatalogRules(graph).isEmpty();
        if (!hasDatalogRules && temporalQuery == null) {
            return base;
        }

        ObjectNode result = (ObjectNode) mapper.readTree(base.getOutput());
        ArrayNode rows = result.has("bindings") && result.get("bindings").isArray()
                ? (ArrayNode) result.get("bindings") : result.putArray("bindings");
        int materializedCount = 0;

        if (hasDatalogRules) {
            LocalGraphReasoningBridge.LocalKb kb = LocalGraphReasoningBridge.buildLocalKb(graph, true);
            materializedCount = kb.inferredStore().size();
            if (!kb.inferredStore().isEmpty()) {
                // Run ConjunctiveQueryEngine over combined observed + Datalog-derived facts
                List<ConjunctiveQueryEngine.AtomPattern> conjuncts = new ArrayList<>();
                for (JsonNode c : params.path("conjuncts")) {
                    List<String> args = new ArrayList<>();
                    c.path("args").forEach(a -> args.add(a.asText()));
                    conjuncts.add(new ConjunctiveQueryEngine.AtomPattern(c.path("predicate").asText(""), args));
                }
                double threshold = params.hasNonNull("minConfidence") ? params.path("minConfidence").asDouble(0.3) : 0.3;
                int maxResults = Math.max(1, Math.min(500, params.path("maxResults").asInt(50)));
                InMemoryInferredFactStore combined = new InMemoryInferredFactStore();
                for (Fact f : kb.allFacts()) {
                    combined.store(InferredFact.of(f.atomKey(), f.value(), List.of(), List.of("observed"), "local-edb", 1L));
                }
                for (InferredFact inf : kb.inferredStore().allLatest()) {
                    combined.store(inf);
                }
                List<QueryBinding> derivedBindings = ConjunctiveQueryEngine.query(conjuncts, combined, maxResults).stream()
                        .filter(qb -> qb.confidence() >= threshold)
                        .toList();

                Set<String> seen = new LinkedHashSet<>();
                rows.forEach(row -> seen.add(row.path("variables").toString()));
                for (QueryBinding qb : derivedBindings) {
                    ObjectNode vars = mapper.createObjectNode();
                    qb.bindings().forEach((k, v) -> vars.put(k.startsWith("?") ? k.substring(1) : k, v));
                    if (seen.add(vars.toString()) && rows.size() < maxResults) {
                        ObjectNode row = rows.addObject();
                        row.put("confidence", qb.confidence());
                        row.put("heuristicEvidence", false);
                        row.put("derived", true);
                        row.set("variables", vars);
                        row.set("displayVariables", vars.deepCopy());
                    }
                }
                result.put("total", rows.size());
                result.put("datalogMaterializedFacts", materializedCount);
            }
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("backend", "project-local");
        meta.put("total", rows.size());
        meta.put("datalogMaterializedFacts", materializedCount);
        if (temporalQuery != null) {
            List<TemporalQueryRebaser.TimelineEvent> timeline = TemporalQueryRebaser.extractTimelineFromGraph(graph);
            TemporalQueryRebaser.RebasedQuery rebased = TemporalQueryRebaser.rebase(temporalQuery, timeline);
            result.set("temporalRebase", rebased.toJson(mapper));
            meta.put("temporalOffsetDetected", rebased.temporalOffsetDetected());
            meta.put("temporalResolvedCompletely", rebased.resolvedCompletely());
        }
        return jsonSuccess("ask_graph_query: " + rows.size() + " binding(s)", result, mapper, meta);
    }

    // ── Retract (dryRun ATMS preview + mode=revise + JustificationIndex) ─────

    private static ToolResult enhancedRetract(
            JsonNode params, ToolContext context, ObjectMapper mapper, LocalProjectGraphBackend baseBackend)
            throws Exception {
        String atomKey = firstNonBlank(text(params, "atomKey"), text(params, "atom"));
        if (atomKey == null) {
            return ToolResult.error("atomKey is required");
        }
        String mode = params.path("mode").asText("retract").trim().toLowerCase(Locale.ROOT);
        boolean dryRun = params.path("dryRun").asBoolean(params.path("dry_run").asBoolean(false));

        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        LocalGraphReasoningBridge.LocalKb kb = LocalGraphReasoningBridge.buildLocalKb(graph, true);
        ParsedAtom parsed = parseAtom(atomKey);
        List<String> matchingKeys = new ArrayList<>();
        if (parsed != null) {
            String subj = resolveEntityId(graph, parsed.subject());
            String obj = parsed.object() == null ? null : resolveEntityId(graph, parsed.object());
            String predKey = PredicateNames.key(parsed.predicate());
            for (GraphRelation rel : graph.relations()) {
                if (PredicateNames.key(rel.type()).equals(predKey)
                        && (subj == null || subj.equals(rel.sourceId()))
                        && (obj == null || obj.equals(rel.targetId()))) {
                    matchingKeys.add(rel.type() + "(" + rel.sourceId() + ", " + rel.targetId() + ")");
                }
            }
        }
        if (matchingKeys.isEmpty()) {
            matchingKeys.add(atomKey);
        }
        ObjectNode impact = LocalGraphReasoningBridge.analyzeRetractionImpact(kb, matchingKeys, mapper);

        if (dryRun) {
            ObjectNode preview = mapper.createObjectNode();
            attachEnvelope(preview, loaded);
            preview.put("status", "DRY_RUN_PREVIEW");
            preview.put("mode", mode);
            preview.put("atomKey", atomKey);
            preview.put("removed", 0);
            preview.put("dryRun", true);
            preview.setAll(impact);
            return jsonSuccess("ask_graph_retract (dryRun): " + atomKey, preview, mapper,
                    Map.of("backend", "project-local", "dryRun", true));
        }

        // Execute the underlying atomic retraction via baseBackend (passing mode=retract so it mutates cleanly)
        ObjectNode baseParams = (ObjectNode) params.deepCopy();
        baseParams.put("mode", "retract");
        ToolResult retracted = baseBackend.executeOfflineTool("ask_graph_retract", baseParams, context);
        if (retracted.isError()) return retracted;

        ObjectNode result = (ObjectNode) mapper.readTree(retracted.getOutput());
        result.put("mode", mode);
        result.setAll(impact);

        // For mode=revise, also remove any sole-dependent edges that exist as stored relations
        int revisedRemoved = 0;
        if ("revise".equals(mode) && impact.path("dependentAtomsUnsupported").isArray()) {
            ArrayNode purged = result.putArray("revisedPurgedAtoms");
            for (JsonNode dep : impact.path("dependentAtomsUnsupported")) {
                ObjectNode depParams = mapper.createObjectNode();
                copySelector(params, depParams);
                depParams.put("atomKey", dep.asText());
                depParams.put("mode", "retract");
                ToolResult depRes = baseBackend.executeOfflineTool("ask_graph_retract", depParams, context);
                if (!depRes.isError()) {
                    purged.add(dep.asText());
                    revisedRemoved++;
                }
            }
            result.put("revisedPurgedCount", revisedRemoved);
        }
        return jsonSuccess("ask_graph_retract: " + atomKey, result, mapper,
                Map.of("backend", "project-local", "mode", mode,
                        "dependencyAnalysisPerformed", true, "revisedPurgedCount", revisedRemoved));
    }

    // ── Explain (PROV-N / PROV-JSON + Shapley + Belnap + mode routing) ───────

    private static ToolResult enhancedExplain(
            JsonNode params, ToolContext context, ObjectMapper mapper, LocalProjectGraphBackend baseBackend)
            throws Exception {
        String target = firstNonBlank(text(params, "atom"), text(params, "target"));
        if (target == null) {
            return ToolResult.error("atom is required");
        }
        String mode = params.path("mode").asText("").trim().toUpperCase(Locale.ROOT);
        if ("PSL".equals(mode)) {
            return executePslInfer(params, context, mapper);
        }
        if ("MEBN".equals(mode)) {
            ObjectNode mebnParams = (ObjectNode) params.deepCopy();
            if (!mebnParams.hasNonNull("nodeId")) {
                ParsedAtom p = parseAtom(target);
                mebnParams.put("nodeId", p != null ? p.subject() : target);
            }
            return baseBackend.executeOfflineTool("ask_graph_mebn", mebnParams, context);
        }

        ToolResult base = baseBackend.executeOfflineTool("ask_graph_explain", params, context);
        if (base.isError()) return base;

        boolean wantsFormat = !params.path("format").asText("").isBlank();
        boolean wantsShapley = "shapley".equalsIgnoreCase(params.path("attribution").asText(""));
        boolean wantsInconsistency = params.path("inconsistency").asBoolean(false);
        if (!wantsFormat && !wantsShapley && !wantsInconsistency) {
            return base;
        }

        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        LocalGraphReasoningBridge.LocalKb kb = LocalGraphReasoningBridge.buildLocalKb(graph, true);
        ReasoningTrace trace = buildExplainTrace(target, base);
        ObjectNode extras = LocalGraphReasoningBridge.explainExtras(kb, target, trace, params, mapper);

        StringBuilder out = new StringBuilder(base.getOutput());
        if (extras.has("provDocument")) {
            out.append("\n\n--- ").append(extras.path("format").asText().toUpperCase(Locale.ROOT))
                    .append(" ---\n").append(extras.path("provDocument").asText());
        }
        if (extras.has("shapleyAttribution")) {
            out.append("\n\nShapley Attribution:\n")
                    .append(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(extras.get("shapleyAttribution")));
        }
        if (extras.has("inconsistency")) {
            out.append("\n\nBelnap Neighborhood Inconsistency:\n")
                    .append(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(extras.get("inconsistency")));
        }
        Map<String, Object> meta = new LinkedHashMap<>(base.getMetadata());
        extras.fields().forEachRemaining(e -> meta.put(e.getKey(), e.getValue()));
        return ToolResult.success(base.getTitle(), out.toString(), meta);
    }

    // ── Bayes (add MRE, WoE, next_evidence / VoI) ────────────────────────────

    private static ToolResult enhancedBayes(
            JsonNode params, ToolContext context, ObjectMapper mapper, LocalProjectGraphBackend baseBackend)
            throws Exception {
        String action = params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (!Set.of("mre", "woe", "next_evidence").contains(action)) {
            return baseBackend.executeOfflineTool("graph_bayes", params, context);
        }

        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        String requestedNode = firstNonBlank(
                text(params, "node_id"), text(params, "nodeId"),
                text(params, "query_node"), text(params, "queryNode"), text(params, "target"));
        int depth = Math.max(0, Math.min(10, params.path("max_depth").asInt(params.path("maxDepth").asInt(3))));
        int maxNodes = Math.max(2, Math.min(200, params.path("max_nodes").asInt(params.path("maxNodes").asInt(60))));

        SubgraphSpec.Builder spec = SubgraphSpec.builder().radius(depth).maxNodes(maxNodes);
        if (requestedNode != null) {
            String resolved = resolveEntityId(graph, requestedNode);
            if (resolved == null) return ToolResult.error("Unknown Bayesian graph node: " + requestedNode);
            spec.seedId(resolved);
        }
        JsonNode seeds = params.has("seed_node_ids") ? params.get("seed_node_ids") : params.get("seedNodeIds");
        if (seeds != null && seeds.isArray()) {
            for (JsonNode s : seeds) {
                String resolved = resolveEntityId(graph, s.asText());
                if (resolved != null) spec.seedId(resolved);
            }
        }
        JsonNode evNode = params.get("evidence");
        if (evNode != null && evNode.isObject()) {
            var it = evNode.fieldNames();
            while (it.hasNext()) {
                String resolved = resolveEntityId(graph, it.next());
                if (resolved != null) spec.seedId(resolved);
            }
        }
        SubgraphSpec built = spec.build();
        var scopedGraph = built.seedIds().isEmpty()
                ? graph
                : SubgraphMaterializer.INSTANCE.materialize(graph, built).graph();

        GraphBayesianNetworkBuilder builder = new GraphBayesianNetworkBuilder();
        BayesianNetwork network = builder.build(scopedGraph);
        Map<String, String> varToEntity = new LinkedHashMap<>();
        builder.entityIdToVariable().forEach((eid, var) -> varToEntity.put(var, eid));

        Map<String, Integer> evidence = new LinkedHashMap<>();
        if (evNode != null && evNode.isObject()) {
            var fields = evNode.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                String eid = resolveEntityId(graph, e.getKey());
                String var = eid != null ? builder.entityIdToVariable().get(eid) : e.getKey();
                if (var != null && network.getNode(var) != null) {
                    evidence.put(var, e.getValue().asInt(1) != 0 ? 1 : 0);
                }
            }
        }

        ObjectNode result = mapper.createObjectNode();
        attachEnvelope(result, loaded);
        result.put("action", action);
        result.put("nodeCount", network.size());

        switch (action) {
            case "mre" -> LocalGraphReasoningBridge.populateMre(network, evidence, varToEntity, params, result);
            case "woe" -> {
                if (requestedNode == null) return ToolResult.error("node_id is required for action=woe");
                String eid = resolveEntityId(graph, requestedNode);
                String var = eid == null ? null : builder.entityIdToVariable().get(eid);
                if (var == null) return ToolResult.error("Target node is not in scoped Bayesian network: " + requestedNode);
                LocalGraphReasoningBridge.populateWoe(network, var, eid, evidence, varToEntity, result);
            }
            case "next_evidence" -> {
                if (requestedNode == null) return ToolResult.error("node_id is required for action=next_evidence");
                String eid = resolveEntityId(graph, requestedNode);
                String var = eid == null ? null : builder.entityIdToVariable().get(eid);
                if (var == null) return ToolResult.error("Target node is not in scoped Bayesian network: " + requestedNode);
                int topK = Math.max(1, Math.min(50, params.path("top_k").asInt(10)));
                LocalGraphReasoningBridge.populateNextEvidence(network, var, eid, evidence, varToEntity, topK, result);
            }
        }
        return jsonSuccess("graph_bayes: " + action, result, mapper,
                Map.of("backend", "project-local", "action", action, "nodeCount", network.size()));
    }

    // ── Graph Search (Dense Vectors + PPR + Louvain Community Summaries) ─────

    private static ToolResult enhancedGraphSearch(
            JsonNode params, ToolContext context, ObjectMapper mapper, LocalProjectGraphBackend baseBackend)
            throws Exception {
        ToolResult base = baseBackend.executeOfflineTool("graph_search", params, context);
        if (base.isError()) return base;

        String searchType = params.path("search_type").asText("LOCAL").trim().toUpperCase(Locale.ROOT);
        if ("LOCAL".equals(searchType)) {
            return base;
        }
        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        ObjectNode result = (ObjectNode) mapper.readTree(base.getOutput());

        Set<String> containerTypes = Set.of(
                "KOMPILE_PROJECT", "KNOWLEDGE_BASE", "COLLECTION", "SOURCE", "DOCUMENT", "CHUNK");
        boolean explicitScope = (params.hasNonNull("entity_type") && !params.path("entity_type").asText("").isBlank())
                || (params.hasNonNull("entityType") && !params.path("entityType").asText("").isBlank())
                || (params.hasNonNull("code_project_id") && !params.path("code_project_id").asText("").isBlank())
                || (params.hasNonNull("codeProjectId") && !params.path("codeProjectId").asText("").isBlank());

        // Seed Personalized PageRank from initial ranked (hop=0) entities, isolating away structural
        // super-hubs (KNOWLEDGE_BASE/DOCUMENT/CHUNK) so random walks don't leak across unrelated docs.
        Map<String, Double> seeds = new LinkedHashMap<>();
        ArrayNode seedNodes = mapper.createArrayNode();
        ArrayNode bfsNeighborNodes = mapper.createArrayNode();
        for (JsonNode ent : result.path("entities")) {
            String id = ent.path("id").asText("");
            String type = ent.path("type").asText("").trim().toUpperCase(Locale.ROOT);
            int hop = ent.path("hop").asInt(0);
            if (!id.isEmpty() && hop == 0) {
                seeds.put(id, Math.max(0.1, ent.path("score").asDouble(1.0)));
                seedNodes.add(ent);
            } else if (!id.isEmpty() && (explicitScope || !containerTypes.contains(type))) {
                bfsNeighborNodes.add(ent);
            }
        }
        boolean filterContainers = !explicitScope && seeds.keySet().stream()
                .anyMatch(id -> graph.entity(id)
                        .map(e -> e.type() == null || !containerTypes.contains(e.type().trim().toUpperCase(Locale.ROOT)))
                        .orElse(false));
        if (!seeds.isEmpty()) {
            UnifiedGraph pprGraph = graph;
            if (filterContainers) {
                UnifiedGraph semantic = new UnifiedGraph().graphId(graph.graphId());
                for (GraphEntity ge : graph.entities()) {
                    String t = ge.type() == null ? "" : ge.type().trim().toUpperCase(Locale.ROOT);
                    if (!containerTypes.contains(t)) {
                        semantic.addEntity(ge);
                    }
                }
                for (GraphRelation rel : graph.relations()) {
                    if (semantic.entity(rel.sourceId()).isPresent() && semantic.entity(rel.targetId()).isPresent()) {
                        semantic.addRelation(rel);
                    }
                }
                if (!semantic.entities().isEmpty()) {
                    pprGraph = semantic;
                }
            }
            Map<String, Double> ppr = PersonalizedPageRank.compute(pprGraph, seeds);
            int maxResults = Math.max(1, Math.min(500, params.path("max_results").asInt(5)));
            ArrayNode merged = mapper.createArrayNode();
            Set<String> emitted = new LinkedHashSet<>();
            for (JsonNode s : seedNodes) {
                merged.add(s);
                emitted.add(s.path("id").asText(""));
            }
            for (Map.Entry<String, Double> e : ppr.entrySet()) {
                if (merged.size() >= maxResults) break;
                if (emitted.contains(e.getKey())) continue;
                pprGraph.entity(e.getKey()).ifPresent(ent -> {
                    ObjectNode row = merged.addObject();
                    row.put("id", ent.id());
                    row.put("name", firstNonBlank(ent.label(), ent.id()));
                    row.put("type", ent.type());
                    row.put("description", firstNonBlank(ent.stringAttribute("description"), ""));
                    row.put("score", e.getValue());
                    row.put("hop", 1);
                    row.put("matchKind", "ppr");
                    emitted.add(ent.id());
                });
            }
            for (JsonNode bn : bfsNeighborNodes) {
                if (merged.size() >= maxResults) break;
                String id = bn.path("id").asText("");
                if (emitted.add(id)) {
                    merged.add(bn);
                }
            }
            result.set("entities", merged);
            result.put("pprApplied", true);
        }

        if ("GLOBAL".equals(searchType)) {
            ObjectNode commReport = LocalGraphReasoningBridge.communities(graph, params, mapper);
            result.put("modeNote",
                    "Folder-local GLOBAL search combines Personalized PageRank expansion with Louvain community summaries.");
            result.put("communityModularity", commReport.path("modularity").asDouble(0.0));
            result.set("communities", commReport.path("communities"));
        }
        return jsonSuccess(base.getTitle(), result, mapper, base.getMetadata());
    }

    // ── Local Sandbox Simulation (Scenarios + PatternRecoveryScorer) ─────────

    private static ToolResult enhancedSimulate(JsonNode params, ToolContext context, ObjectMapper mapper)
            throws Exception {
        String action = params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (action.isEmpty()) {
            return ToolResult.error("action is required");
        }
        ObjectNode out = switch (action) {
            case "scenarios" -> LocalGraphSimulator.listScenarios(mapper);
            case "create_run" -> LocalGraphSimulator.createRun(params, mapper);
            case "runs" -> LocalGraphSimulator.listRuns(mapper);
            case "run" -> LocalGraphSimulator.getRun(params, mapper);
            case "step" -> LocalGraphSimulator.step(params, mapper);
            case "play" -> LocalGraphSimulator.play(params, mapper);
            case "pause" -> LocalGraphSimulator.pause(params, mapper);
            case "reason" -> LocalGraphSimulator.reason(params, mapper);
            case "ground_truth" -> LocalGraphSimulator.groundTruth(params, mapper);
            case "delete" -> LocalGraphSimulator.deleteRun(params, mapper);
            case "promote" -> {
                LocalGraphSimulator.SandboxRun run = LocalGraphSimulator.requireRun(params);
                LoadedGraph loaded = loadSelectedGraph(context, params);
                int merged = LocalGraphSimulator.mergeIntoGraph(run, loaded.graph());
                loaded.graph().meta(UnifiedGraphReasoningLifecycle.REASONING_STALE_META, true);
                saveCompact(loaded.graph(), loaded.path());
                ObjectNode res = mapper.createObjectNode();
                attachEnvelope(res, loaded);
                res.put("runId", run.runId);
                res.put("promoted", true);
                res.put("mergedItems", merged);
                yield res;
            }
            default -> throw new IllegalArgumentException(
                    "Unknown graph_simulate action '" + action
                            + "'. Valid: scenarios, create_run, runs, run, step, play, pause, reason, ground_truth, promote, delete");
        };
        return jsonSuccess("graph_simulate: " + action, out, mapper,
                Map.of("backend", "project-local", "action", action));
    }

    // ── Local PSL ADMM, Learn, Enrich, Communities, Snapshots ────────────────

    private static ToolResult executePslInfer(JsonNode params, ToolContext context, ObjectMapper mapper)
            throws Exception {
        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        boolean fresh = !isStale(graph, UnifiedGraphReasoningLifecycle.REASONING_STALE_META, "codeLearningGeneration.");
        ObjectNode out = LocalGraphReasoningBridge.inferPortablePsl(graph, params, fresh, mapper);
        attachEnvelope(out, loaded);
        return jsonSuccess("graph_psl", out, mapper,
                Map.of("backend", "project-local", "status", out.path("status").asText("OK")));
    }

    private static ToolResult executeLocalLearn(JsonNode params, ToolContext context, ObjectMapper mapper)
            throws Exception {
        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        int pslSteps = Math.max(1, Math.min(20, params.path("pslSteps").asInt(1)));
        int mebnEpochs = Math.max(1, Math.min(20, params.path("mebnEpochs").asInt(1)));
        int rounds = Math.max(1, Math.min(5, params.path("consensusRounds").asInt(1)));
        UnifiedGraphReasoningLifecycle.Summary summary = UnifiedGraphReasoningLifecycle.learn(
                graph, new UnifiedGraphReasoningLifecycle.Config(true, pslSteps, mebnEpochs, rounds, 0.35, 25));
        saveCompact(graph, loaded.path());

        ObjectNode out = mapper.createObjectNode();
        attachEnvelope(out, loaded);
        out.put("status", summary.enabled() ? "COMPLETED" : "SKIPPED");
        out.put("folPslLearned", summary.folPslLearned());
        out.put("mebnLearned", summary.mebnLearned());
        out.put("pslRuleCount", summary.pslRuleCount());
        out.put("mebnFragmentCount", summary.mebnFragmentCount());
        out.put("observedTargetCount", summary.observedTargetCount());
        out.put("communitiesAttached", graph.artifactText(GraphCommunitySummary.ARTIFACT) != null);
        out.put("reasoningStale", Boolean.TRUE.equals(graph.meta().get(UnifiedGraphReasoningLifecycle.REASONING_STALE_META)));
        return jsonSuccess("knowledge_graph.learn", out, mapper,
                Map.of("backend", "project-local", "action", "learn", "status", out.path("status").asText()));
    }

    /**
     * Enrich a local {@code .kgraph} archive in-place:
     * 1) Link semantic entities to their source {@code CHUNK} nodes via {@code MENTIONED_IN} edges.
     * 2) Populate {@link GraphRelation#timestamp()} from {@code occurredAt} attributes when missing.
     * 3) Populate primary dense entity embeddings ({@code vectors/embedding.kvec}) when a local encoder is configured.
     * 4) Compute and attach Louvain community summaries ({@code reasoning/communities.v1.json}).
     */
    private static ToolResult executeLocalEnrich(JsonNode params, ToolContext context, ObjectMapper mapper)
            throws Exception {
        LoadedGraph loaded = loadSelectedGraph(context, params);
        UnifiedGraph graph = loaded.graph();
        String kbId = String.valueOf(graph.meta().getOrDefault("knowledgeBaseId", loaded.kbName()));

        int chunkLinksAdded = materializeEntityChunkLinks(graph, kbId);
        int timestampsNormalized = normalizeRelationTimestamps(graph);
        int entitiesEmbedded = populatePrimaryEmbeddings(loaded.projectRoot(), graph, mapper);
        GraphCommunitySummary.Report comm = GraphCommunitySummary.computeAndAttach(graph);
        saveCompact(graph, loaded.path());

        ObjectNode out = mapper.createObjectNode();
        attachEnvelope(out, loaded);
        out.put("status", "COMPLETED");
        out.put("chunkLinksAdded", chunkLinksAdded);
        out.put("timestampsNormalized", timestampsNormalized);
        out.put("entitiesEmbedded", entitiesEmbedded);
        out.put("communityCount", comm.communityCount());
        out.put("communityModularity", comm.modularity());
        return jsonSuccess("knowledge_graph.enrich", out, mapper,
                Map.of("backend", "project-local", "action", "enrich",
                        "chunkLinksAdded", chunkLinksAdded, "entitiesEmbedded", entitiesEmbedded));
    }

    private static ToolResult executeLocalCommunities(JsonNode params, ToolContext context, ObjectMapper mapper)
            throws Exception {
        LoadedGraph loaded = loadSelectedGraph(context, params);
        ObjectNode out = LocalGraphReasoningBridge.communities(loaded.graph(), params, mapper);
        attachEnvelope(out, loaded);
        return jsonSuccess("knowledge_graph.communities", out, mapper,
                Map.of("backend", "project-local", "action", "communities",
                        "communityCount", out.path("communityCount").asInt(0)));
    }

    private static ToolResult executeLocalSnapshot(
            String action, JsonNode params, ToolContext context, ObjectMapper mapper) throws Exception {
        LoadedGraph loaded = loadSelectedGraph(context, params);
        Path snapshotsDir = loaded.path().getParent().resolve("snapshots");
        Files.createDirectories(snapshotsDir);

        ObjectNode out = mapper.createObjectNode();
        attachEnvelope(out, loaded);
        out.put("action", action);

        switch (action) {
            case "create_snapshot" -> {
                String label = firstNonBlank(text(params, "label"), text(params, "name"), "snapshot");
                String safeLabel = label.replaceAll("[^A-Za-z0-9._-]", "_");
                String snapshotId = safeLabel + "-" + Instant.now().toEpochMilli();
                Path dest = snapshotsDir.resolve(snapshotId + ".kgraph");
                Files.copy(loaded.path(), dest, StandardCopyOption.REPLACE_EXISTING);
                out.put("snapshotId", snapshotId);
                out.put("snapshotPath", dest.toString());
                out.put("created", true);
            }
            case "restore_snapshot" -> {
                String snapshotId = firstNonBlank(text(params, "snapshot_id"), text(params, "snapshotId"));
                if (snapshotId == null) return ToolResult.error("snapshot_id is required for restore_snapshot");
                Path src = resolveSnapshotFile(snapshotsDir, snapshotId);
                if (src == null) return ToolResult.error("Snapshot not found: " + snapshotId);
                Files.copy(src, loaded.path(), StandardCopyOption.REPLACE_EXISTING);
                out.put("snapshotId", snapshotId);
                out.put("restored", true);
            }
            case "delete_snapshot" -> {
                String snapshotId = firstNonBlank(text(params, "snapshot_id"), text(params, "snapshotId"));
                if (snapshotId == null) return ToolResult.error("snapshot_id is required for delete_snapshot");
                Path src = resolveSnapshotFile(snapshotsDir, snapshotId);
                if (src == null) return ToolResult.error("Snapshot not found: " + snapshotId);
                Files.deleteIfExists(src);
                out.put("snapshotId", snapshotId);
                out.put("deleted", true);
            }
        }
        return jsonSuccess("knowledge_graph." + action, out, mapper,
                Map.of("backend", "project-local", "action", action));
    }

    // ── Graph Enrichment Helpers ─────────────────────────────────────────────

    static int materializeEntityChunkLinks(UnifiedGraph graph, String kbId) {
        int added = 0;
        Map<String, String> chunkIdToNodeId = new LinkedHashMap<>();
        Map<String, List<String>> docIdToChunkNodes = new LinkedHashMap<>();
        Map<String, String> chunkTextLower = new LinkedHashMap<>();
        for (GraphEntity e : graph.entities()) {
            if ("CHUNK".equalsIgnoreCase(e.type())) {
                chunkIdToNodeId.put(e.id(), e.id());
                Object rawChunkId = e.attributes().get("chunkId");
                if (rawChunkId != null) {
                    chunkIdToNodeId.put(String.valueOf(rawChunkId), e.id());
                }
                Object content = e.attributes().get("content");
                if (content != null) {
                    chunkTextLower.put(e.id(), String.valueOf(content).toLowerCase(Locale.ROOT));
                }
                Object docId = e.attributes().get("documentId");
                if (docId != null && !String.valueOf(docId).isBlank()) {
                    docIdToChunkNodes.computeIfAbsent(String.valueOf(docId), ignored -> new ArrayList<>())
                            .add(e.id());
                }
            }
        }
        if (chunkIdToNodeId.isEmpty()) return 0;

        for (GraphEntity entity : List.copyOf(graph.entities())) {
            String entityType = entity.type() == null ? "" : entity.type();
            if ("CHUNK".equalsIgnoreCase(entityType)
                    || "DOCUMENT".equalsIgnoreCase(entityType)
                    || "TABLE".equalsIgnoreCase(entityType)
                    || "KOMPILE_PROJECT".equalsIgnoreCase(entityType)
                    || "KNOWLEDGE_BASE".equalsIgnoreCase(entityType)
                    || Boolean.TRUE.equals(entity.attributes().get("tableMember"))
                    || "TABLE_ROW".equalsIgnoreCase(String.valueOf(entity.attributes().get("schema.parentType")))) {
                continue;
            }
            Set<String> targetChunks = new LinkedHashSet<>();
            Object rawTextUnits = entity.attributes().get("textUnits");
            if (rawTextUnits != null) {
                List<String> unitIds = new ArrayList<>();
                if (rawTextUnits instanceof Collection<?> col) {
                    for (Object item : col) {
                        if (item != null) unitIds.add(String.valueOf(item).trim());
                    }
                } else {
                    for (String token : String.valueOf(rawTextUnits).split("[,;\\s]+")) {
                        if (!token.isBlank()) unitIds.add(token.trim());
                    }
                }
                for (String unitId : unitIds) {
                    String chunkNode = chunkIdToNodeId.get(unitId);
                    if (chunkNode == null) {
                        chunkNode = chunkIdToNodeId.get("chunk:" + stableId(kbId + "\n" + unitId));
                    }
                    if (chunkNode != null) targetChunks.add(chunkNode);
                }
            }
            if (targetChunks.isEmpty()) {
                Object docId = entity.attributes().get("documentId");
                if (docId != null) {
                    List<String> docChunks = docIdToChunkNodes.get(String.valueOf(docId));
                    if (docChunks != null && !docChunks.isEmpty()) {
                        if (docChunks.size() <= 16) {
                            targetChunks.addAll(docChunks);
                        } else {
                            String needle = entity.label() == null ? "" : entity.label().trim().toLowerCase(Locale.ROOT);
                            if (needle.length() >= 3) {
                                for (String chunkNode : docChunks) {
                                    String text = chunkTextLower.getOrDefault(chunkNode, "");
                                    if (text.contains(needle)) {
                                        targetChunks.add(chunkNode);
                                        if (targetChunks.size() >= 8) break;
                                    }
                                }
                            }
                            if (targetChunks.isEmpty()) {
                                targetChunks.add(docChunks.get(0));
                            }
                        }
                    }
                }
            }
            for (String chunkNode : targetChunks) {
                if (!chunkNode.equals(entity.id())) {
                    String relId = "relation:" + stableId(entity.id() + "\nMENTIONED_IN\n" + chunkNode);
                    if (graph.relation(relId).isEmpty()) {
                        graph.addRelation(GraphRelation.builder(relId, entity.id(), chunkNode)
                                .type("MENTIONED_IN")
                                .weight(1.0)
                                .confidence(1.0)
                                .directed(true)
                                .attribute("provenance", "entity-chunk-projection")
                                .build());
                        added++;
                    }
                }
            }
        }
        return added;
    }

    static int normalizeRelationTimestamps(UnifiedGraph graph) {
        int updated = 0;
        for (GraphRelation rel : List.copyOf(graph.relations())) {
            if (rel.timestamp() != null) continue;
            Object raw = rel.attributes().get("occurredAt");
            if (raw == null) continue;
            Instant parsed = parseInstant(String.valueOf(raw));
            if (parsed != null) {
                graph.addRelation(GraphRelation.builder(rel.id(), rel.sourceId(), rel.targetId())
                        .type(rel.type())
                        .weight(rel.weight())
                        .confidence(rel.confidence())
                        .directed(rel.directed())
                        .tags(rel.tags())
                        .embedding(rel.embedding())
                        .timestamp(parsed)
                        .attributes(rel.attributes())
                        .build());
                updated++;
            }
        }
        return updated;
    }

    private static int populatePrimaryEmbeddings(Path projectRoot, UnifiedGraph graph, ObjectMapper mapper) {
        try {
            if (!LocalEmbeddingRuntime.hasConfiguredEncoder(projectRoot, mapper)) {
                return 0;
            }
        } catch (IOException ignored) {
            return 0;
        }
        List<GraphEntity> targets = graph.entities().stream()
                .filter(e -> !e.hasEmbedding())
                .filter(e -> !Set.of("KOMPILE_PROJECT", "KNOWLEDGE_BASE").contains(e.type()))
                .limit(1_000)
                .toList();
        if (targets.isEmpty()) return 0;

        int embedded = 0;
        try (LocalProjectRagSearch.EmbeddingRuntime runtime =
                     LocalEmbeddingRuntime.open(projectRoot, mapper)) {
            int batchSize = 32;
            for (int i = 0; i < targets.size(); i += batchSize) {
                List<GraphEntity> batch = targets.subList(i, Math.min(targets.size(), i + batchSize));
                List<String> texts = batch.stream().map(LocalGraphEnhancedDispatcher::embeddingText).toList();
                List<float[]> vectors = runtime.embedBatch(texts);
                for (int k = 0; k < Math.min(batch.size(), vectors.size()); k++) {
                    float[] raw = vectors.get(k);
                    if (raw == null || raw.length == 0) continue;
                    double[] vec = new double[raw.length];
                    for (int d = 0; d < raw.length; d++) vec[d] = raw[d];
                    if (Embeddings.magnitude(vec) <= 0.0) continue;
                    GraphEntity e = batch.get(k);
                    graph.addEntity(GraphEntity.builder(e.id())
                            .type(e.type())
                            .label(e.label())
                            .weight(e.weight())
                            .confidence(e.confidence())
                            .tags(e.tags())
                            .embedding(vec)
                            .timestamp(e.timestamp())
                            .attributes(e.attributes())
                            .build());
                    embedded++;
                }
            }
        } catch (Exception ignored) {
            return embedded;
        }
        return embedded;
    }

    // ── Storage & Parsing Utilities ──────────────────────────────────────────

    private record LoadedGraph(UnifiedGraph graph, Path path, Path projectRoot, String kbName) { }

    private static LoadedGraph loadSelectedGraph(ToolContext context, JsonNode params) throws IOException {
        Path working = context.getWorkingDirectory().toAbsolutePath().normalize();
        Path root = PROJECT_STORE.findProjectRoot(working).orElse(working);
        String kb = firstNonBlank(text(params, "knowledgeBase"), text(params, "knowledge_base"));
        Path crawlsDir = root.resolve("data/crawls");
        Path graphPath;
        String kbName;
        if (kb != null) {
            kbName = kb;
            graphPath = crawlsDir.resolve(kb).resolve(LocalProjectGraphBackend.GRAPH_FILE);
        } else {
            String folderKb = (root.getFileName() != null ? root.getFileName().toString() : "default") + "-knowledge";
            Path preferred = crawlsDir.resolve(folderKb).resolve(LocalProjectGraphBackend.GRAPH_FILE);
            graphPath = Files.isRegularFile(preferred) ? preferred : findDefaultGraphFile(crawlsDir);
            kbName = graphPath != null ? graphPath.getParent().getFileName().toString() : folderKb;
            if (graphPath == null) {
                graphPath = preferred;
            }
        }
        UnifiedGraph graph = Files.isRegularFile(graphPath)
                ? UnifiedGraph.load(graphPath)
                : new UnifiedGraph().graphId("local:" + kbName);
        return new LoadedGraph(graph, graphPath, root, kbName);
    }

    private static Path findDefaultGraphFile(Path crawlsDir) throws IOException {
        if (!Files.isDirectory(crawlsDir)) return null;
        try (Stream<Path> dirs = Files.list(crawlsDir)) {
            return dirs.filter(Files::isDirectory)
                    .map(d -> d.resolve(LocalProjectGraphBackend.GRAPH_FILE))
                    .filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getParent().getFileName().toString()))
                    .findFirst().orElse(null);
        }
    }

    private static void saveCompact(UnifiedGraph graph, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        graph.saveCompact(target);
    }

    private static Path resolveSnapshotFile(Path snapshotsDir, String snapshotId) {
        String safe = snapshotId.replaceAll("[^A-Za-z0-9._-]", "");
        Path direct = snapshotsDir.resolve(safe.endsWith(".kgraph") ? safe : safe + ".kgraph");
        return Files.isRegularFile(direct) ? direct : null;
    }

    private static boolean isStale(UnifiedGraph graph, String flagKey, String receiptPrefix) {
        if (Boolean.TRUE.equals(graph.meta().get(flagKey))) return true;
        for (Map.Entry<String, Object> entry : graph.meta().entrySet()) {
            if (!entry.getKey().startsWith("codeIndexGeneration.")) continue;
            String project = entry.getKey().substring("codeIndexGeneration.".length());
            Object receipt = graph.meta().get(receiptPrefix + project);
            if (receipt == null || !String.valueOf(receipt).equals(String.valueOf(entry.getValue()))) {
                return true;
            }
        }
        return false;
    }

    private static Optional<InferredFact> findInferred(
            LocalGraphReasoningBridge.LocalKb kb, String pred, String subj, String obj) {
        String predKey = PredicateNames.key(pred);
        for (InferredFact f : kb.inferredStore().allLatest()) {
            ParsedAtom pa = parseAtom(f.atomKey());
            if (pa == null) continue;
            if (!PredicateNames.key(pa.predicate()).equals(predKey)) continue;
            if (subj != null && !subj.equals(pa.subject())) continue;
            if (obj != null && !obj.equals(pa.object())) continue;
            return Optional.of(f);
        }
        return Optional.empty();
    }

    private static ReasoningTrace buildExplainTrace(String target, ToolResult base) {
        double conf = base.getMetadata().get("confidence") instanceof Number n ? n.doubleValue() : 0.5;
        String verdict = String.valueOf(base.getMetadata().getOrDefault("verdict", "UNKNOWN"));
        return ReasoningTrace.of(ReasoningTrace.Step.derived(
                ReasoningTrace.StepKind.INFERENCE,
                "verdict " + verdict + " for " + target,
                "local_explain", conf, null, Map.of("verdict", verdict), List.of()));
    }

    private record ParsedAtom(String predicate, String subject, String object) { }

    private static ParsedAtom parseAtom(String atom) {
        if (atom == null) return null;
        int open = atom.indexOf('(');
        int close = atom.lastIndexOf(')');
        if (open <= 0 || close <= open) return null;
        String pred = atom.substring(0, open).trim();
        String[] parts = atom.substring(open + 1, close).split(",");
        if (parts.length == 1) return new ParsedAtom(pred, parts[0].trim(), null);
        if (parts.length == 2) return new ParsedAtom(pred, parts[0].trim(), parts[1].trim());
        return null;
    }

    private static String resolveEntityId(UnifiedGraph graph, String input) {
        if (input == null || input.isBlank()) return null;
        String trimmed = input.trim();
        if (graph.entity(trimmed).isPresent()) return trimmed;
        for (GraphEntity e : graph.entities()) {
            if (e.id().equalsIgnoreCase(trimmed)
                    || (e.label() != null && e.label().equalsIgnoreCase(trimmed))) {
                return e.id();
            }
        }
        String norm = LocalGraphReasoningBridge.normalizeEntityIdentifier(trimmed);
        if (norm.length() >= 2) {
            String uniqueMatch = null;
            for (GraphEntity e : graph.entities()) {
                if (e.label() != null && norm.equals(LocalGraphReasoningBridge.normalizeEntityIdentifier(e.label()))) {
                    if (uniqueMatch != null && !uniqueMatch.equals(e.id())) {
                        return null;
                    }
                    uniqueMatch = e.id();
                }
            }
            if (uniqueMatch != null) {
                return uniqueMatch;
            }
            String stem = LocalGraphReasoningBridge.normalizeEntityStem(trimmed);
            if (stem.length() >= 2) {
                String uniqueStemMatch = null;
                for (GraphEntity e : graph.entities()) {
                    if (e.label() != null && stem.equals(LocalGraphReasoningBridge.normalizeEntityStem(e.label()))) {
                        if (uniqueStemMatch != null && !uniqueStemMatch.equals(e.id())) {
                            return null;
                        }
                        uniqueStemMatch = e.id();
                    }
                }
                if (uniqueStemMatch != null) {
                    return uniqueStemMatch;
                }
            }
        }
        return null;
    }

    private static void attachEnvelope(ObjectNode node, LoadedGraph loaded) {
        node.put("backend", "project-local");
        node.put("graphId", loaded.graph().graphId());
        node.put("graphPath", loaded.path().toString());
    }

    private static void copySelector(JsonNode from, ObjectNode to) {
        for (String key : List.of("knowledgeBase", "knowledge_base", "factSheetId", "fact_sheet_id")) {
            if (from.hasNonNull(key)) to.set(key, from.get(key));
        }
    }

    private static String embeddingText(GraphEntity e) {
        StringBuilder sb = new StringBuilder();
        if (e.type() != null && !e.type().isBlank()) sb.append(e.type()).append(": ");
        sb.append(firstNonBlank(e.label(), e.id()));
        Object desc = e.attributes().get("description");
        if (desc != null && !String.valueOf(desc).isBlank()) sb.append(" — ").append(desc);
        Object content = e.attributes().get("content");
        if (content != null && !String.valueOf(content).isBlank()) {
            String text = String.valueOf(content);
            sb.append(" — ").append(text.length() > 512 ? text.substring(0, 512) : text);
        }
        return sb.toString();
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            try {
                return java.time.LocalDate.parse(trimmed).atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
            } catch (DateTimeParseException ignoredDate) {
                try {
                    long epoch = Long.parseLong(trimmed);
                    return epoch > 10_000_000_000L ? Instant.ofEpochMilli(epoch) : Instant.ofEpochSecond(epoch);
                } catch (NumberFormatException ignored2) {
                    return null;
                }
            }
        }
    }

    private static String stableId(String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 12);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static ToolResult jsonSuccess(
            String title, JsonNode body, ObjectMapper mapper, Map<String, Object> meta) throws Exception {
        return ToolResult.success(title, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(body), meta);
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return null;
        String value = node.path(field).asText("").trim();
        return value.isEmpty() ? null : value;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static String safeMessage(Throwable t) {
        return t.getMessage() != null && !t.getMessage().isBlank()
                ? t.getMessage() : t.getClass().getSimpleName();
    }
}
