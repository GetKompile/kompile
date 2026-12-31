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

import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java, LLM-free calibrated uncertainty preservation and readable knowledge-graph
 * rule-book anomaly auditing, inspired by:
 * <ul>
 *   <li><b>PROVE</b> (arXiv:2612.45335, ICLR 2027) — preserving calibrated perception and
 *       epistemic uncertainty rather than silently collapsing borderline evidence to crisp
 *       true/false decisions.</li>
 *   <li><b>RuleBookAD</b> (arXiv:2612.44548) — inducing readable structural, cardinality,
 *       and target-type rules directly from typed knowledge graphs and emitting single-sentence
 *       anomaly explanations without LLM calls.</li>
 * </ul>
 */
public final class GraphRuleBookAuditor {

    public static final double BORDERLINE_MARGIN = 0.15;
    public static final double HIGH_UNCERTAINTY_THRESHOLD = 0.35;
    public static final int DEFAULT_MIN_POPULATION = 3;
    public static final double DEFAULT_REQUIRED_RELATION_SUPPORT = 0.80;
    public static final double DEFAULT_FUNCTIONAL_CARDINALITY_SUPPORT = 0.85;
    public static final double DEFAULT_TARGET_TYPE_SUPPORT = 0.85;

    private static final Set<String> IGNORED_ENTITY_TYPES = Set.of(
            "", "chunk", "document_chunk", "text_chunk", "unknown");

    private GraphRuleBookAuditor() {
    }

    // ── Calibrated Uncertainty Preservation (PROVE) ──────────────────────────

    /** Preserved calibrated belief/disbelief/uncertainty breakdown for a graph verdict. */
    public record UncertaintySummary(
            String verdict,
            double rawConfidence,
            double calibratedConfidence,
            double threshold,
            double marginToThreshold,
            double belief,
            double disbelief,
            double epistemicUncertainty,
            boolean borderline,
            String recommendation) {

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("verdict", verdict);
            map.put("rawConfidence", round3(rawConfidence));
            map.put("calibratedConfidence", round3(calibratedConfidence));
            map.put("threshold", round3(threshold));
            map.put("marginToThreshold", round3(marginToThreshold));
            map.put("belief", round3(belief));
            map.put("disbelief", round3(disbelief));
            map.put("epistemicUncertainty", round3(epistemicUncertainty));
            map.put("borderline", borderline);
            map.put("recommendation", recommendation);
            return map;
        }

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("verdict", verdict);
            node.put("rawConfidence", round3(rawConfidence));
            node.put("calibratedConfidence", round3(calibratedConfidence));
            node.put("threshold", round3(threshold));
            node.put("marginToThreshold", round3(marginToThreshold));
            node.put("belief", round3(belief));
            node.put("disbelief", round3(disbelief));
            node.put("epistemicUncertainty", round3(epistemicUncertainty));
            node.put("borderline", borderline);
            node.put("recommendation", recommendation);
            return node;
        }

        public String formatBlock() {
            return String.format(Locale.ROOT,
                    "\nCalibrated uncertainty preservation: status=%s | calibrated=%.3f (threshold=%.2f, margin=%+.3f) "
                            + "| b=%.3f d=%.3f u=%.3f\n  Guidance: %s",
                    borderline ? "BORDERLINE" : "DECISIVE",
                    calibratedConfidence,
                    threshold,
                    marginToThreshold,
                    belief,
                    disbelief,
                    epistemicUncertainty,
                    recommendation);
        }
    }

    /**
     * Assess calibrated uncertainty for a verification verdict without discarding epistemic
     * uncertainty via hard binary rounding.
     */
    public static UncertaintySummary assess(
            String verdict,
            double rawConfidence,
            double calibratedConfidence,
            double threshold,
            Double opinionBelief,
            Double opinionDisbelief,
            Double opinionUncertainty) {
        String normalizedVerdict = (verdict == null || verdict.isBlank()) ? "UNKNOWN" : verdict.trim();
        double raw = clamp01(rawConfidence);
        double cal = clamp01(calibratedConfidence);
        double thresh = clamp01(threshold);
        double margin = cal - thresh;

        double b;
        double d;
        double u;
        if (opinionBelief != null && opinionDisbelief != null && opinionUncertainty != null) {
            b = clamp01(opinionBelief);
            d = clamp01(opinionDisbelief);
            u = clamp01(opinionUncertainty);
        } else {
            // Derive epistemic uncertainty from proximity to 0.5 when no explicit SL opinion is present.
            u = clamp01(1.0 - Math.abs(2.0 * cal - 1.0));
            b = clamp01(cal * (1.0 - u));
            d = clamp01((1.0 - cal) * (1.0 - u));
        }

        boolean unknown = "UNKNOWN".equalsIgnoreCase(normalizedVerdict);
        boolean borderline = unknown
                || Math.abs(margin) <= BORDERLINE_MARGIN
                || u >= HIGH_UNCERTAINTY_THRESHOLD;

        String recommendation;
        if (unknown) {
            recommendation = "Insufficient grounded evidence (UNKNOWN); keep epistemic uncertainty explicit and gather corroborating facts before deciding.";
        } else if (borderline) {
            recommendation = String.format(Locale.ROOT,
                    "BORDERLINE %s (margin %+.3f, uncertainty %.3f): preserve probabilistic uncertainty instead of hard-rounding; seek corroborating evidence.",
                    normalizedVerdict, margin, u);
        } else {
            recommendation = String.format(Locale.ROOT,
                    "DECISIVE %s (margin %+.3f, uncertainty %.3f): clear separation from threshold with low epistemic uncertainty.",
                    normalizedVerdict, margin, u);
        }

        return new UncertaintySummary(
                normalizedVerdict, raw, cal, thresh, margin, b, d, u, borderline, recommendation);
    }

    /**
     * Assess calibrated uncertainty for fused multi-modal explanations, factoring cross-modality
     * score dispersion into epistemic uncertainty so high-conflict modalities stay surfaced.
     */
    public static UncertaintySummary assessFused(
            double fusedConfidence, Collection<Double> modalityScores, double threshold) {
        double cal = clamp01(fusedConfidence);
        double baseUncertainty = clamp01(1.0 - Math.abs(2.0 * cal - 1.0));
        double dispersion = 0.0;
        if (modalityScores != null && modalityScores.size() >= 2) {
            double min = Double.POSITIVE_INFINITY;
            double max = Double.NEGATIVE_INFINITY;
            for (Double score : modalityScores) {
                if (score != null && !score.isNaN()) {
                    double s = clamp01(score);
                    if (s < min) min = s;
                    if (s > max) max = s;
                }
            }
            if (max >= min) {
                dispersion = clamp01(max - min);
            }
        }
        double u = clamp01(Math.max(baseUncertainty, dispersion));
        double b = clamp01(cal * (1.0 - u));
        double d = clamp01((1.0 - cal) * (1.0 - u));
        String verdict = cal >= threshold ? "SUPPORTED" : (cal <= (1.0 - threshold) ? "REFUTED" : "UNKNOWN");
        return assess(verdict, cal, cal, threshold, b, d, u);
    }

    // ── Readable KG Rule-Book Induction & Anomaly Audit (RuleBookAD) ─────────

    public enum RuleKind {
        REQUIRED_RELATION,
        MAX_CARDINALITY,
        EXPECTED_TARGET_TYPE
    }

    public record RuleSpec(
            RuleKind kind,
            String entityType,
            String relationType,
            int maxCardinality,
            String expectedTargetType,
            int supportCount,
            int populationCount,
            boolean induced) {

        public static RuleSpec requiredRelation(String entityType, String relationType) {
            return new RuleSpec(RuleKind.REQUIRED_RELATION, entityType, relationType, 0, "", 0, 0, false);
        }

        public static RuleSpec maxCardinality(String entityType, String relationType, int maxCardinality) {
            return new RuleSpec(RuleKind.MAX_CARDINALITY, entityType, relationType,
                    Math.max(1, maxCardinality), "", 0, 0, false);
        }

        public static RuleSpec expectedTargetType(
                String entityType, String relationType, String expectedTargetType) {
            return new RuleSpec(RuleKind.EXPECTED_TARGET_TYPE, entityType, relationType,
                    0, expectedTargetType, 0, 0, false);
        }

        public String describe() {
            String provenance = induced && populationCount > 0
                    ? String.format(Locale.ROOT, " (observed in %d/%d)", supportCount, populationCount)
                    : " (explicit rule)";
            return switch (kind) {
                case REQUIRED_RELATION ->
                        entityType + " must have outgoing relation '" + relationType + "'" + provenance;
                case MAX_CARDINALITY ->
                        entityType + " must have at most " + maxCardinality + " '" + relationType + "' relation(s)" + provenance;
                case EXPECTED_TARGET_TYPE ->
                        entityType + " --[" + relationType + "]--> target must have type '" + expectedTargetType + "'" + provenance;
            };
        }
    }

    public record Anomaly(
            String entityId,
            String entityLabel,
            String entityType,
            RuleSpec rule,
            String observedValue,
            String explanation) {
    }

    public record PolysemyFinding(
            String entityId,
            String entityLabel,
            String entityType,
            int clusterCount,
            List<List<String>> contextClusters,
            String explanation) {
    }

    public record RelationReliabilityMetric(
            String relationType,
            int edgeCount,
            double meanConfidence,
            double localEvidenceRate,
            double protagonistEdgeShare,
            int supportingEdgeCount,
            double priorityReviewScore,
            String recommendation) {
    }

    public record AuditReport(
            int entityCount,
            int relationCount,
            List<RuleSpec> rules,
            List<Anomaly> anomalies,
            List<PolysemyFinding> polysemyFindings,
            List<RelationReliabilityMetric> relationReliability) {

        public AuditReport(int entityCount, int relationCount, List<RuleSpec> rules, List<Anomaly> anomalies) {
            this(entityCount, relationCount, rules, anomalies, List.of(), List.of());
        }

        public boolean hasAnomalies() {
            return !anomalies.isEmpty();
        }

        public boolean hasPolysemyFindings() {
            return !polysemyFindings.isEmpty();
        }

        public String summary() {
            return String.format(Locale.ROOT,
                    "Audited %d entities and %d relations against %d readable rule(s): %d anomaly/anomalies, %d polysemy conflation(s), %d relation reliability profile(s).",
                    entityCount, relationCount, rules.size(), anomalies.size(),
                    polysemyFindings.size(), relationReliability.size());
        }

        public String formatMarkdown() {
            StringBuilder sb = new StringBuilder();
            sb.append("\n**Rule-book anomaly audit:** ").append(summary());
            if (!anomalies.isEmpty()) {
                int shown = 0;
                for (Anomaly anomaly : anomalies) {
                    if (shown++ >= 10) {
                        sb.append("\n  - ... (").append(anomalies.size() - 10).append(" more anomalies)");
                        break;
                    }
                    sb.append("\n  - ").append(anomaly.explanation());
                }
            }
            if (!polysemyFindings.isEmpty()) {
                sb.append("\n**Polysemy / node-conflation audit (DeNoM):**");
                int shown = 0;
                for (PolysemyFinding pf : polysemyFindings) {
                    if (shown++ >= 5) {
                        sb.append("\n  - ... (").append(polysemyFindings.size() - 5).append(" more conflated nodes)");
                        break;
                    }
                    sb.append("\n  - ").append(pf.explanation());
                }
            }
            if (!relationReliability.isEmpty()) {
                sb.append("\n**Per-relation reliability audit (weakest first):**");
                int shown = 0;
                for (RelationReliabilityMetric rel : relationReliability) {
                    if (shown++ >= 5) break;
                    sb.append(String.format(Locale.ROOT,
                            "\n  - `%s` (n=%d, meanConf=%.2f, localEvidence=%.0f%%, protagonistShare=%.0f%%, reviewPriority=%.2f): %s",
                            rel.relationType(), rel.edgeCount(), rel.meanConfidence(),
                            rel.localEvidenceRate() * 100.0, rel.protagonistEdgeShare() * 100.0,
                            rel.priorityReviewScore(), rel.recommendation()));
                }
            }
            return sb.toString();
        }

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode root = mapper.createObjectNode();
            root.put("entityCount", entityCount);
            root.put("relationCount", relationCount);
            root.put("ruleCount", rules.size());
            root.put("anomalyCount", anomalies.size());
            root.put("polysemyFindingCount", polysemyFindings.size());
            root.put("relationProfileCount", relationReliability.size());
            root.put("summary", summary());
            ArrayNode rulesArr = root.putArray("rules");
            for (RuleSpec r : rules) {
                ObjectNode rn = rulesArr.addObject();
                rn.put("kind", r.kind().name());
                rn.put("entityType", r.entityType());
                rn.put("relationType", r.relationType());
                if (r.kind() == RuleKind.MAX_CARDINALITY) rn.put("maxCardinality", r.maxCardinality());
                if (r.kind() == RuleKind.EXPECTED_TARGET_TYPE) rn.put("expectedTargetType", r.expectedTargetType());
                rn.put("induced", r.induced());
                if (r.induced()) {
                    rn.put("supportCount", r.supportCount());
                    rn.put("populationCount", r.populationCount());
                }
                rn.put("description", r.describe());
            }
            ArrayNode anomArr = root.putArray("anomalies");
            for (Anomaly a : anomalies) {
                ObjectNode an = anomArr.addObject();
                an.put("entityId", a.entityId());
                an.put("entityLabel", a.entityLabel());
                an.put("entityType", a.entityType());
                an.put("ruleKind", a.rule().kind().name());
                an.put("relationType", a.rule().relationType());
                an.put("observedValue", a.observedValue());
                an.put("explanation", a.explanation());
            }
            ArrayNode polyArr = root.putArray("polysemyFindings");
            for (PolysemyFinding pf : polysemyFindings) {
                ObjectNode pn = polyArr.addObject();
                pn.put("entityId", pf.entityId());
                pn.put("entityLabel", pf.entityLabel());
                pn.put("entityType", pf.entityType());
                pn.put("clusterCount", pf.clusterCount());
                ArrayNode clustersNode = pn.putArray("contextClusters");
                for (List<String> cluster : pf.contextClusters()) {
                    ArrayNode cn = clustersNode.addArray();
                    cluster.forEach(cn::add);
                }
                pn.put("explanation", pf.explanation());
            }
            ArrayNode relArr = root.putArray("relationReliability");
            for (RelationReliabilityMetric rel : relationReliability) {
                ObjectNode rn = relArr.addObject();
                rn.put("relationType", rel.relationType());
                rn.put("edgeCount", rel.edgeCount());
                rn.put("meanConfidence", round3(rel.meanConfidence()));
                rn.put("localEvidenceRate", round3(rel.localEvidenceRate()));
                rn.put("protagonistEdgeShare", round3(rel.protagonistEdgeShare()));
                rn.put("supportingEdgeCount", rel.supportingEdgeCount());
                rn.put("priorityReviewScore", round3(rel.priorityReviewScore()));
                rn.put("recommendation", rel.recommendation());
            }
            return root;
        }
    }

    /**
     * Automatically induce readable structural, functional-cardinality, and target-type rules
     * from {@code graph} without any LLM call, then audit all entities against the induced rule book.
     */
    public static AuditReport induceAndAudit(UnifiedGraph graph) {
        if (graph == null) {
            return new AuditReport(0, 0, List.of(), List.of());
        }
        List<RuleSpec> induced = induceRules(
                graph,
                DEFAULT_MIN_POPULATION,
                DEFAULT_REQUIRED_RELATION_SUPPORT,
                DEFAULT_FUNCTIONAL_CARDINALITY_SUPPORT,
                DEFAULT_TARGET_TYPE_SUPPORT);
        return audit(graph, induced);
    }

    public static List<RuleSpec> induceRules(
            UnifiedGraph graph,
            int minPopulation,
            double requiredRelationSupport,
            double functionalCardinalitySupport,
            double targetTypeSupport) {
        if (graph == null) {
            return List.of();
        }
        Map<String, List<GraphEntity>> byType = groupAuditableEntities(graph);
        List<RuleSpec> rules = new ArrayList<>();

        for (Map.Entry<String, List<GraphEntity>> entry : byType.entrySet()) {
            String entityType = entry.getKey();
            List<GraphEntity> members = entry.getValue();
            int pop = members.size();
            if (pop < Math.max(2, minPopulation)) {
                continue;
            }

            Map<String, Integer> entitiesWithRelation = new LinkedHashMap<>();
            Map<String, Integer> entitiesWithFunctionalCount = new LinkedHashMap<>();
            Map<String, Map<String, Integer>> relationTargetTypeCounts = new LinkedHashMap<>();
            Map<String, Integer> relationTotalTypedEdges = new LinkedHashMap<>();

            for (GraphEntity entity : members) {
                Map<String, Integer> relCountsForEntity = new LinkedHashMap<>();
                for (GraphRelation rel : graph.outgoing(entity.id())) {
                    String relType = safeTrim(rel.type());
                    if (relType.isEmpty() || rel.strength() <= 0.0) {
                        continue;
                    }
                    relCountsForEntity.merge(relType, 1, Integer::sum);
                    GraphEntity target = graph.entity(rel.targetId()).orElse(null);
                    String targetType = target == null ? "" : safeTrim(target.type());
                    if (!isIgnoredType(targetType)) {
                        relationTotalTypedEdges.merge(relType, 1, Integer::sum);
                        relationTargetTypeCounts
                                .computeIfAbsent(relType, k -> new LinkedHashMap<>())
                                .merge(targetType, 1, Integer::sum);
                    }
                }
                for (Map.Entry<String, Integer> rc : relCountsForEntity.entrySet()) {
                    entitiesWithRelation.merge(rc.getKey(), 1, Integer::sum);
                    if (rc.getValue() == 1) {
                        entitiesWithFunctionalCount.merge(rc.getKey(), 1, Integer::sum);
                    }
                }
            }

            List<String> sortedRelTypes = new ArrayList<>(entitiesWithRelation.keySet());
            Collections.sort(sortedRelTypes);

            for (String relType : sortedRelTypes) {
                int withRel = entitiesWithRelation.getOrDefault(relType, 0);
                // 1. Required relation rule: >= 80% of entities carry it, and at least 1 deviates or all obey
                if ((double) withRel / pop >= requiredRelationSupport) {
                    rules.add(new RuleSpec(
                            RuleKind.REQUIRED_RELATION, entityType, relType, 0, "", withRel, pop, true));
                }
                // 2. Functional max-cardinality=1 rule: among entities having this relation, >=85% have count==1
                if (withRel >= Math.max(2, minPopulation)) {
                    int singleCount = entitiesWithFunctionalCount.getOrDefault(relType, 0);
                    if ((double) singleCount / withRel >= functionalCardinalitySupport) {
                        rules.add(new RuleSpec(
                                RuleKind.MAX_CARDINALITY, entityType, relType, 1, "", singleCount, withRel, true));
                    }
                }
                // 3. Expected target-type rule: >=85% of typed outgoing edges point to one dominant target type
                int totalTyped = relationTotalTypedEdges.getOrDefault(relType, 0);
                if (totalTyped >= Math.max(2, minPopulation)) {
                    Map<String, Integer> typeHistogram = relationTargetTypeCounts.getOrDefault(relType, Map.of());
                    Map.Entry<String, Integer> dominant = typeHistogram.entrySet().stream()
                            .max(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                                    .thenComparing(Map.Entry::getKey))
                            .orElse(null);
                    if (dominant != null && (double) dominant.getValue() / totalTyped >= targetTypeSupport) {
                        rules.add(new RuleSpec(
                                RuleKind.EXPECTED_TARGET_TYPE, entityType, relType, 0,
                                dominant.getKey(), dominant.getValue(), totalTyped, true));
                    }
                }
            }
        }
        return rules;
    }

    /** Audit {@code graph} against an explicit or induced list of readable {@link RuleSpec}s. */
    public static AuditReport audit(UnifiedGraph graph, List<RuleSpec> rules) {
        if (graph == null) {
            return new AuditReport(0, 0, List.of(), List.of());
        }
        List<RuleSpec> safeRules = rules == null ? List.of() : List.copyOf(rules);
        Map<String, List<GraphEntity>> byType = groupAuditableEntities(graph);
        List<Anomaly> anomalies = new ArrayList<>();

        for (RuleSpec rule : safeRules) {
            List<GraphEntity> members = byType.getOrDefault(rule.entityType(), List.of());
            for (GraphEntity entity : members) {
                List<GraphRelation> matchingRels = graph.outgoing(entity.id()).stream()
                        .filter(r -> r.strength() > 0.0 && rule.relationType().equals(safeTrim(r.type())))
                        .toList();
                String label = displayLabel(entity);

                switch (rule.kind()) {
                    case REQUIRED_RELATION -> {
                        if (matchingRels.isEmpty()) {
                            String explanation = String.format(Locale.ROOT,
                                    "Entity '%s' (%s) violates rule '%s': missing required outgoing relation '%s'.",
                                    label, rule.entityType(), rule.describe(), rule.relationType());
                            anomalies.add(new Anomaly(
                                    entity.id(), label, rule.entityType(), rule, "0 occurrences", explanation));
                        }
                    }
                    case MAX_CARDINALITY -> {
                        if (matchingRels.size() > rule.maxCardinality()) {
                            String explanation = String.format(Locale.ROOT,
                                    "Entity '%s' (%s) violates rule '%s': found %d '%s' relations (expected <= %d).",
                                    label, rule.entityType(), rule.describe(),
                                    matchingRels.size(), rule.relationType(), rule.maxCardinality());
                            anomalies.add(new Anomaly(
                                    entity.id(), label, rule.entityType(), rule,
                                    matchingRels.size() + " occurrences", explanation));
                        }
                    }
                    case EXPECTED_TARGET_TYPE -> {
                        Set<String> unexpectedTargets = new LinkedHashSet<>();
                        for (GraphRelation rel : matchingRels) {
                            GraphEntity target = graph.entity(rel.targetId()).orElse(null);
                            String actualType = target == null ? "" : safeTrim(target.type());
                            if (!isIgnoredType(actualType) && !rule.expectedTargetType().equals(actualType)) {
                                unexpectedTargets.add(displayLabel(target) + ":" + actualType);
                            }
                        }
                        if (!unexpectedTargets.isEmpty()) {
                            String observed = String.join(", ", unexpectedTargets);
                            String explanation = String.format(Locale.ROOT,
                                    "Entity '%s' (%s) violates rule '%s': relation '%s' points to unexpected target(s) [%s].",
                                    label, rule.entityType(), rule.describe(), rule.relationType(), observed);
                            anomalies.add(new Anomaly(
                                    entity.id(), label, rule.entityType(), rule, observed, explanation));
                        }
                    }
                }
            }
        }

        List<PolysemyFinding> polysemy = detectPolysemyConflation(graph);
        List<RelationReliabilityMetric> reliability = auditRelationReliability(graph);
        return new AuditReport(
                graph.entities().size(), graph.relations().size(),
                safeRules, anomalies, polysemy, reliability);
    }

    // ── DeNoM Polysemy / Node-Conflation Detection (arXiv:2612.48147) ────────

    private static final List<String> CONTEXT_ATTR_KEYS = List.of(
            "communityId", "domain", "documentId", "source", "namespace");

    private static final List<String> LOCAL_EVIDENCE_ATTR_KEYS = List.of(
            "evidence", "evidenceText", "span", "sourceSentence", "quote",
            "chunkId", "sourceChunk", "textUnit", "provenance");

    /**
     * Detect entity nodes that bridge two or more disjoint neighbor-context clusters
     * (distinct neighbor types/contexts with zero direct cross-links), indicating
     * potential same-surface-name polysemy conflation (DeNoM, arXiv:2612.48147).
     */
    public static List<PolysemyFinding> detectPolysemyConflation(UnifiedGraph graph) {
        if (graph == null) {
            return List.of();
        }
        // Build undirected semantic adjacency between non-ignored entities
        Map<String, Set<String>> neighbors = new LinkedHashMap<>();
        Map<String, Map<String, Set<String>>> edgePredsBetween = new LinkedHashMap<>();
        for (GraphRelation rel : graph.relations()) {
            if (rel.strength() <= 0.0) continue;
            String src = rel.sourceId();
            String dst = rel.targetId();
            if (src == null || dst == null || src.equals(dst)) continue;
            GraphEntity srcE = graph.entity(src).orElse(null);
            GraphEntity dstE = graph.entity(dst).orElse(null);
            if (srcE == null || dstE == null) continue;
            if (isIgnoredType(srcE.type()) || isIgnoredType(dstE.type())) continue;
            neighbors.computeIfAbsent(src, k -> new LinkedHashSet<>()).add(dst);
            neighbors.computeIfAbsent(dst, k -> new LinkedHashSet<>()).add(src);
            String pred = safeTrim(rel.type());
            edgePredsBetween.computeIfAbsent(src, k -> new LinkedHashMap<>())
                    .computeIfAbsent(dst, k -> new LinkedHashSet<>()).add(pred);
            edgePredsBetween.computeIfAbsent(dst, k -> new LinkedHashMap<>())
                    .computeIfAbsent(src, k -> new LinkedHashSet<>()).add(pred);
        }

        List<PolysemyFinding> findings = new ArrayList<>();
        List<GraphEntity> sorted = new ArrayList<>(graph.entities());
        sorted.sort(Comparator.comparing(GraphEntity::id));

        for (GraphEntity center : sorted) {
            if (isIgnoredType(center.type())) continue;
            Set<String> nbrSet = neighbors.get(center.id());
            if (nbrSet == null || nbrSet.size() < 2) continue;

            List<String> nbrList = new ArrayList<>(nbrSet);
            int n = nbrList.size();
            int[] parent = new int[n];
            for (int i = 0; i < n; i++) parent[i] = i;

            for (int i = 0; i < n; i++) {
                GraphEntity ei = graph.entity(nbrList.get(i)).orElse(null);
                if (ei == null) continue;
                for (int j = i + 1; j < n; j++) {
                    GraphEntity ej = graph.entity(nbrList.get(j)).orElse(null);
                    if (ej == null) continue;
                    boolean linked = false;
                    // Same neighbor entity type
                    if (!safeTrim(ei.type()).isEmpty()
                            && safeTrim(ei.type()).equalsIgnoreCase(safeTrim(ej.type()))) {
                        linked = true;
                    }
                    // Direct semantic edge between the two neighbors
                    if (!linked && neighbors.getOrDefault(ei.id(), Set.of()).contains(ej.id())) {
                        linked = true;
                    }
                    // Shared context attribute (communityId/domain/documentId/source)
                    if (!linked && sharesContextAttribute(ei, ej)) {
                        linked = true;
                    }
                    // Shared incident relation type with center (e.g. two targets of worksFor)
                    if (!linked) {
                        Set<String> pi = edgePredsBetween.getOrDefault(center.id(), Map.of())
                                .getOrDefault(ei.id(), Set.of());
                        Set<String> pj = edgePredsBetween.getOrDefault(center.id(), Map.of())
                                .getOrDefault(ej.id(), Set.of());
                        for (String p : pi) {
                            if (!p.isEmpty() && pj.contains(p)) {
                                linked = true;
                                break;
                            }
                        }
                    }
                    if (linked) {
                        ufUnion(parent, i, j);
                    }
                }
            }

            Map<Integer, List<GraphEntity>> components = new LinkedHashMap<>();
            for (int i = 0; i < n; i++) {
                GraphEntity e = graph.entity(nbrList.get(i)).orElse(null);
                if (e != null) {
                    components.computeIfAbsent(ufFind(parent, i), k -> new ArrayList<>()).add(e);
                }
            }
            if (components.size() < 2) continue;

            // Require at least two components with distinct type signatures so normal multi-slot
            // entities (e.g., Person -> Company + City inside one connected context) only trigger
            // when each cluster has >= 2 neighbors or explicit disjoint domain/context tags.
            List<List<String>> clusterLabels = new ArrayList<>();
            int substantiveClusters = 0;
            for (List<GraphEntity> comp : components.values()) {
                boolean hasContextTag = comp.stream().anyMatch(GraphRuleBookAuditor::hasContextAttribute);
                if (comp.size() >= 2 || hasContextTag) {
                    substantiveClusters++;
                }
                List<String> labels = new ArrayList<>();
                for (GraphEntity member : comp) {
                    labels.add(displayLabel(member) + ":" + safeTrim(member.type()));
                }
                clusterLabels.add(labels);
            }
            if (substantiveClusters < 2) continue;

            String centerLabel = displayLabel(center);
            String centerType = safeTrim(center.type());
            List<String> clusterStrings = clusterLabels.stream()
                    .map(c -> "[" + String.join(", ", c) + "]")
                    .toList();
            String explanation = String.format(Locale.ROOT,
                    "Entity '%s' (%s) bridges %d disjoint neighbor-context clusters (%s) with zero cross-links; "
                            + "consider DeNoM context-scoped node decoupling to prevent polysemy noise.",
                    centerLabel, centerType, clusterLabels.size(), String.join(" vs ", clusterStrings));
            findings.add(new PolysemyFinding(
                    center.id(), centerLabel, centerType, clusterLabels.size(), clusterLabels, explanation));
        }
        return findings;
    }

    // ── Per-Relation & Protagonist-Bias Reliability Audit (arXiv:2612.48295, 2612.47326) ─

    /**
     * Profile per-relation extraction reliability, local-evidence grounding rate, and
     * protagonist-hub dominance across {@code graph}, sorted with highest review priority
     * (weakest / least-grounded relations) first.
     */
    public static List<RelationReliabilityMetric> auditRelationReliability(UnifiedGraph graph) {
        if (graph == null) {
            return List.of();
        }
        // Compute semantic node degrees to identify document/graph "protagonist" hubs
        Map<String, Integer> degree = new LinkedHashMap<>();
        List<GraphRelation> activeRels = new ArrayList<>();
        for (GraphRelation rel : graph.relations()) {
            if (rel.strength() <= 0.0) continue;
            String relType = safeTrim(rel.type());
            if (relType.isEmpty() || "MENTIONED_IN".equalsIgnoreCase(relType)) continue;
            activeRels.add(rel);
            if (rel.sourceId() != null) degree.merge(rel.sourceId(), 1, Integer::sum);
            if (rel.targetId() != null) degree.merge(rel.targetId(), 1, Integer::sum);
        }
        if (activeRels.isEmpty()) {
            return List.of();
        }

        // Top 10% highest-degree entities (when max degree >= 3) act as protagonists
        Set<String> protagonists = new LinkedHashSet<>();
        int maxDeg = degree.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        if (degree.size() >= 3 && maxDeg >= 3) {
            int hubCount = Math.max(1, (int) Math.ceil(degree.size() * 0.10));
            degree.entrySet().stream()
                    .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                            .thenComparing(Map.Entry.comparingByKey()))
                    .limit(hubCount)
                    .forEach(e -> protagonists.add(e.getKey()));
        }

        Map<String, List<GraphRelation>> byRelType = new LinkedHashMap<>();
        for (GraphRelation rel : activeRels) {
            byRelType.computeIfAbsent(safeTrim(rel.type()), k -> new ArrayList<>()).add(rel);
        }

        List<RelationReliabilityMetric> metrics = new ArrayList<>();
        for (Map.Entry<String, List<GraphRelation>> entry : byRelType.entrySet()) {
            String relType = entry.getKey();
            List<GraphRelation> edges = entry.getValue();
            int count = edges.size();
            double confSum = 0.0;
            int localEvCount = 0;
            int protagonistEdges = 0;
            int supportingEdges = 0;

            for (GraphRelation rel : edges) {
                double conf = clamp01(rel.strength());
                confSum += conf;
                if (hasLocalEvidence(rel)) {
                    localEvCount++;
                }
                boolean touchesProtagonist = protagonists.contains(rel.sourceId())
                        || protagonists.contains(rel.targetId());
                if (touchesProtagonist) {
                    protagonistEdges++;
                } else {
                    supportingEdges++;
                }
            }

            double meanConf = confSum / count;
            double localEvRate = (double) localEvCount / count;
            double protagonistShare = (double) protagonistEdges / count;
            double supportingRate = (double) supportingEdges / count;

            // Prioritize relations with low confidence, missing local-span provenance, and
            // either heavy non-protagonist supporting-entity exposure or extreme protagonist bias.
            double biasRisk = Math.abs(protagonistShare - 0.5) * 2.0; // 1.0 when 100% hub or 100% supporting
            double priority = clamp01(
                    0.45 * (1.0 - meanConf)
                            + 0.35 * (1.0 - localEvRate)
                            + 0.20 * Math.max(supportingRate, biasRisk * 0.5));

            String recommendation;
            if (localEvRate < 0.5 && meanConf < 0.70) {
                recommendation = "High audit priority: low mean confidence and missing local span evidence; verify edges against source sentences.";
            } else if (supportingEdges > 0 && localEvRate < 0.5) {
                recommendation = "Supporting-entity edges lack local evidence provenance (protagonist-bias risk); re-verify non-hub triples.";
            } else if (protagonistShare >= 0.85 && count >= 3) {
                recommendation = "Heavily skewed toward hub/protagonist nodes; check for missed supporting-entity relations.";
            } else if (meanConf < 0.70) {
                recommendation = "Below-threshold mean confidence; prioritize for targeted predicate review.";
            } else {
                recommendation = "Well-grounded relation profile.";
            }

            metrics.add(new RelationReliabilityMetric(
                    relType, count, meanConf, localEvRate, protagonistShare,
                    supportingEdges, priority, recommendation));
        }

        metrics.sort(Comparator.comparingDouble(RelationReliabilityMetric::priorityReviewScore).reversed()
                .thenComparing(RelationReliabilityMetric::relationType));
        return metrics;
    }

    private static boolean sharesContextAttribute(GraphEntity a, GraphEntity b) {
        if (a.attributes() == null || b.attributes() == null) return false;
        for (String key : CONTEXT_ATTR_KEYS) {
            Object va = a.attributes().get(key);
            Object vb = b.attributes().get(key);
            if (va != null && vb != null && !String.valueOf(va).isBlank()
                    && String.valueOf(va).equalsIgnoreCase(String.valueOf(vb))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasContextAttribute(GraphEntity e) {
        if (e.attributes() == null || e.attributes().isEmpty()) return false;
        for (String key : CONTEXT_ATTR_KEYS) {
            Object v = e.attributes().get(key);
            if (v != null && !String.valueOf(v).isBlank()) return true;
        }
        return false;
    }

    private static boolean hasLocalEvidence(GraphRelation rel) {
        if (rel.attributes() == null || rel.attributes().isEmpty()) return false;
        for (String key : LOCAL_EVIDENCE_ATTR_KEYS) {
            Object v = rel.attributes().get(key);
            if (v != null && !String.valueOf(v).isBlank()) return true;
        }
        return false;
    }

    private static int ufFind(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    private static void ufUnion(int[] parent, int a, int b) {
        int ra = ufFind(parent, a);
        int rb = ufFind(parent, b);
        if (ra != rb) parent[ra] = rb;
    }

    private static Map<String, List<GraphEntity>> groupAuditableEntities(UnifiedGraph graph) {
        Map<String, List<GraphEntity>> byType = new LinkedHashMap<>();
        List<GraphEntity> sorted = new ArrayList<>(graph.entities());
        sorted.sort(Comparator.comparing(GraphEntity::id));
        for (GraphEntity entity : sorted) {
            String type = safeTrim(entity.type());
            if (isIgnoredType(type)) {
                continue;
            }
            byType.computeIfAbsent(type, k -> new ArrayList<>()).add(entity);
        }
        return byType;
    }

    private static boolean isIgnoredType(String type) {
        return type == null || IGNORED_ENTITY_TYPES.contains(type.trim().toLowerCase(Locale.ROOT));
    }

    private static String displayLabel(GraphEntity entity) {
        if (entity == null) return "<unknown>";
        String label = entity.label();
        return (label != null && !label.isBlank()) ? label : entity.id();
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static double clamp01(double v) {
        if (Double.isNaN(v)) return 0.0;
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
