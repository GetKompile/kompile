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

import ai.kompile.graph.reasoning.argument.AdjudicatedVerdict;
import ai.kompile.graph.reasoning.argument.AdjudicatorConfig;
import ai.kompile.graph.reasoning.argument.DossierAdjudicator;
import ai.kompile.graph.reasoning.argument.EvidenceItem;
import ai.kompile.graph.reasoning.attribution.shapley.ClaimShapley;
import ai.kompile.graph.reasoning.bayesian.BayesianNetwork;
import ai.kompile.graph.reasoning.bayesian.MostRelevantExplanation;
import ai.kompile.graph.reasoning.bayesian.WeightOfEvidence;
import ai.kompile.graph.reasoning.claims.ClaimDossier;
import ai.kompile.graph.reasoning.claims.DossierBuilder;
import ai.kompile.graph.reasoning.claims.DossierItem;
import ai.kompile.graph.reasoning.community.GraphCommunitySummary;
import ai.kompile.graph.reasoning.confidence.Opinion;
import ai.kompile.graph.reasoning.confidence.ds.HighConflictFusion;
import ai.kompile.graph.reasoning.embedding.Embeddings;
import ai.kompile.graph.reasoning.embedding.kge.KgeTripleScorer;
import ai.kompile.graph.reasoning.explain.ProvSerializer;
import ai.kompile.graph.reasoning.explain.ReasoningTrace;
import ai.kompile.graph.reasoning.fol.Fact;
import ai.kompile.graph.reasoning.fol.FactStore;
import ai.kompile.graph.reasoning.fol.InMemoryInferredFactStore;
import ai.kompile.graph.reasoning.fol.InferredFact;
import ai.kompile.graph.reasoning.fol.grounding.DeepWhyNot;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine.DatalogRule;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine.FixpointResult;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine.RuleAtom;
import ai.kompile.graph.reasoning.fol.grounding.VerdictFragility;
import ai.kompile.graph.reasoning.fol.grounding.WhyNotExplainer;
import ai.kompile.graph.reasoning.fol.grounding.calibration.ConformalVerdict;
import ai.kompile.graph.reasoning.fol.materialization.FolDatalogAdapter;
import ai.kompile.crawl.graph.GraphSchemaOntologyBridge;
import ai.kompile.graph.reasoning.lifecycle.UnifiedGraphKgeLifecycle;
import ai.kompile.graph.reasoning.lifecycle.UnifiedGraphReasoningLifecycle;
import ai.kompile.graph.reasoning.mebn.type.TypeHierarchy;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.mebn.type.owl.TableMemberOntologyBridge;
import ai.kompile.graph.reasoning.model.FuzzyTypeMembership;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.model.MutableReasoningGraph;
import ai.kompile.graph.reasoning.psl.AdmmHlMrfInference;
import ai.kompile.graph.reasoning.psl.PslAtom;
import ai.kompile.graph.reasoning.psl.PslProgram;
import ai.kompile.graph.reasoning.psl.PslProgramArtifactCodec;
import ai.kompile.graph.reasoning.query.PersonalizedPageRank;
import ai.kompile.graph.reasoning.query.PredicateNames;
import ai.kompile.graph.reasoning.subgraph.SubgraphMaterializer;
import ai.kompile.graph.reasoning.subgraph.SubgraphSpec;
import ai.kompile.graph.reasoning.synthesis.AnswerSynthesizer;
import ai.kompile.graph.reasoning.synthesis.AnswerSynthesizer.Candidate;
import ai.kompile.graph.reasoning.synthesis.AnswerSynthesizer.CandidateSignal;
import ai.kompile.graph.reasoning.synthesis.AnswerSynthesizer.SignalGroup;
import ai.kompile.graph.reasoning.synthesis.AnswerSynthesizer.SynthesizedAnswer;
import ai.kompile.graph.reasoning.tms.JustificationIndex;
import ai.kompile.graph.reasoning.tms.atms.Atms;
import ai.kompile.graph.reasoning.tms.atms.AtmsBuilder;
import ai.kompile.graph.reasoning.tms.inconsistency.ClaimNeighborhoodInconsistency;
import ai.kompile.graph.reasoning.tms.inconsistency.InconsistencyReport;
import ai.kompile.graph.reasoning.uncertainty.InformationGainEstimator;
import ai.kompile.graph.reasoning.unified.MiniJson;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import ai.kompile.graph.reasoning.unified.VectorLayer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Modular neuro-symbolic reasoning bridge connecting {@link LocalProjectGraphBackend} to the full
 * pure-Java engine suite in {@code kompile-graph-reasoning}:
 *
 * <ul>
 *   <li>Datalog/FOL materialization + {@link DeepWhyNot} + {@link VerdictFragility}</li>
 *   <li>5-channel {@link DossierBuilder} + QBAF {@link DossierAdjudicator} (DF-QuAD / QE)</li>
 *   <li>{@link HighConflictFusion} (PCR5 + TBM open-world signaling + Subjective Logic)</li>
 *   <li>{@link AnswerSynthesizer} (multi-signal opinion synthesis with operator trees)</li>
 *   <li>{@link ClaimNeighborhoodInconsistency} (Belnap 4-valued logic + Hunter-Konieczny blame)</li>
 *   <li>{@link Atms} + {@link JustificationIndex} retraction impact and revision</li>
 *   <li>{@link ClaimShapley} source attribution &amp; {@link ProvSerializer} W3C PROV export</li>
 *   <li>{@link MostRelevantExplanation}, {@link WeightOfEvidence}, {@link InformationGainEstimator}</li>
 *   <li>Bounded Java ADMM execution of archived {@link PslProgramArtifactCodec} programs</li>
 *   <li>{@link GraphCommunitySummary} (Louvain) &amp; {@link PersonalizedPageRank} (HippoRAG 2)</li>
 * </ul>
 */
final class LocalGraphReasoningBridge {

    static final String DATALOG_RULES_ARTIFACT = "datalog_rules";
    static final String CONFORMAL_ARTIFACT = "reasoning/conformal.v1.json";
    static final int MAX_PSL_ITERATIONS = 2_000;
    static final PslProgram.GroundingLimits PSL_LIMITS =
            new PslProgram.GroundingLimits(2_000, 10_000, 100_000, 200_000);
    private static final double HARD_TOLERANCE = 1e-4;
    private static final int MAX_KB_RELATIONS = 25_000;
    private static final int MAX_PATH_EXPANSIONS = 2_000;
    private static final Set<String> STRUCTURAL_CONTAINER_RELATIONS = Set.of(
            "containsentity", "containsdocument", "haschunk", "hasknowledgebase",
            "mentionedin", "hasdocument", "belongstocommunity", "hasfile");
    private static final Set<String> STRUCTURAL_CONTAINER_ENTITY_TYPES = Set.of(
            "DOCUMENT", "CHUNK", "KNOWLEDGE_BASE", "KOMPILE_PROJECT");

    record SemanticPath(
            int hops,
            double minConfidence,
            List<String> formattedAtoms,
            String pathSummary) {
    }

    // Keep as a regular class rather than a Java record: GraalVM native-image's
    // ReflectionDataBuilder invokes Class.getRecordComponents() on any reachable record hub,
    // which aborts slim-classpath (kompile-cli-harness) builds when GraphRelation is excluded.
    private static final class PathStep {
        private final GraphRelation edge;
        private final boolean forward;

        private PathStep(GraphRelation edge, boolean forward) {
            this.edge = edge;
            this.forward = forward;
        }

        private GraphRelation edge() {
            return edge;
        }

        private boolean forward() {
            return forward;
        }
    }

    private record PathState(String nodeId, List<PathStep> steps, Set<String> visited) { }

    private LocalGraphReasoningBridge() { }

    record LocalKb(
            FactStore factStore,
            InMemoryInferredFactStore inferredStore,
            JustificationIndex justificationIndex,
            List<DatalogRule> rules,
            FixpointResult fixpoint,
            Atms atms,
            List<Fact> allFacts) {
    }

    /** Build a bounded in-memory KB from a UnifiedGraph, materializing any bundled datalog_rules. */
    static LocalKb buildLocalKb(UnifiedGraph graph, boolean excludeHeuristicCodeCalls) {
        FactStore factStore = new FactStore();
        InMemoryInferredFactStore inferredStore = new InMemoryInferredFactStore();
        JustificationIndex justificationIndex = null;
        List<Fact> allFacts = new ArrayList<>();
        Set<String> edbKeys = new LinkedHashSet<>();

        int count = 0;
        for (GraphRelation relation : graph.relations()) {
            if (++count > MAX_KB_RELATIONS) {
                break;
            }
            if (excludeHeuristicCodeCalls && isHeuristicCodeCall(relation)) {
                continue;
            }
            double strength = clamp01(relation.strength());
            String atomKey = relation.type() + "(" + relation.sourceId() + ", " + relation.targetId() + ")";
            String source = relation.attributes().get("provenance") != null
                    ? String.valueOf(relation.attributes().get("provenance"))
                    : relation.id();
            Fact fact = Fact.soft(atomKey, strength, source);
            factStore.assertFact(fact);
            allFacts.add(fact);
            edbKeys.add(atomKey);
        }

        // Also assert unary entity-type facts (crisp + fuzzy) so local Datalog rules can match types.
        int entityCount = 0;
        for (GraphEntity entity : graph.entities()) {
            if (++entityCount > MAX_KB_RELATIONS) {
                break;
            }
            for (FuzzyTypeMembership membership : entity.fuzzyTypeMemberships()) {
                double degree = membership.asserted()
                        ? clamp01(Math.min(entity.weight(), entity.confidence()))
                        : clamp01(membership.degree());
                if (degree <= 0.0) continue;
                String atomKey = membership.type() + "(" + entity.id() + ")";
                String source = membership.source().isEmpty() ? entity.id() : membership.source();
                Fact fact = Fact.soft(atomKey, degree, source);
                factStore.assertFact(fact);
                allFacts.add(fact);
                edbKeys.add(atomKey);
            }
        }

        List<DatalogRule> rules = loadDatalogRules(graph);
        FixpointResult fixpoint = null;
        Atms atms = null;
        if (!rules.isEmpty() && !allFacts.isEmpty()) {
            try {
                fixpoint = RecursiveQueryEngine.evaluate(
                        rules, FolDatalogAdapter.factStoreEdb(factStore, 0.5),
                        10_000, 20, RecursiveQueryEngine.DEFAULT_MAX_DERIVATIONS_PER_ATOM);
                for (InferredFact inf : fixpoint.toInferredFacts("local-datalog")) {
                    if (inf.value() <= 0.0) continue;
                    inferredStore.store(inf);
                    String ruleStr = inf.supportingRuleIds().isEmpty() ? "datalog" : inf.supportingRuleIds().get(0);
                    allFacts.add(Fact.soft(inf.atomKey(), clamp01(inf.value()), "datalog:" + ruleStr));
                }
                atms = AtmsBuilder.fromFixpoint(fixpoint, edbKeys);
            } catch (RuntimeException ignored) {
                // Keep observed facts even if rule evaluation hits a safety cap.
            }
        }
        return new LocalKb(factStore, inferredStore, justificationIndex, rules, fixpoint, atms, allFacts);
    }

    /** Decode optional {@code datalog_rules} JSON artifact bundled inside {@code .kgraph}. */
    static List<DatalogRule> loadDatalogRules(UnifiedGraph graph) {
        String raw = graph.artifactText(DATALOG_RULES_ARTIFACT);
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            Object parsed = MiniJson.parse(raw);
            if (!(parsed instanceof List<?> list)) {
                return List.of();
            }
            List<DatalogRule> rules = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) continue;
                String head = asString(map.get("head"));
                List<String> headArgs = asStringList(map.get("headArgs"));
                List<RuleAtom> body = new ArrayList<>();
                if (map.get("body") instanceof List<?> bodyList) {
                    for (Object b : bodyList) {
                        if (!(b instanceof Map<?, ?> bm)) continue;
                        String pred = asString(bm.get("pred"));
                        List<String> args = asStringList(bm.get("args"));
                        boolean neg = Boolean.TRUE.equals(bm.get("neg"));
                        if (pred != null && !pred.isBlank() && !args.isEmpty()) {
                            body.add(new RuleAtom(pred, args, neg));
                        }
                    }
                }
                if (head != null && !head.isBlank() && !headArgs.isEmpty() && !body.isEmpty()) {
                    rules.add(new DatalogRule(head, headArgs, body));
                }
            }
            return List.copyOf(rules);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    /** Enrich a local verification result with Datalog derivations, DeepWhyNot, fragility, Belnap inconsistency, and conformal verdict. */
    static void enrichVerification(
            UnifiedGraph graph,
            LocalKb kb,
            String canonicalAtomKey,
            String verdict,
            double confidence,
            ObjectNode result,
            ObjectMapper mapper) {
        // 1. Belnap 4-valued neighborhood inconsistency & Hunter-Konieczny blame
        if (!kb.allFacts().isEmpty()) {
            InconsistencyReport report = ClaimNeighborhoodInconsistency.assess(canonicalAtomKey, kb.allFacts(), 1);
            ObjectNode inc = result.putObject("inconsistency");
            inc.put("belnapConflictCount", report.bCount());
            inc.put("contension", report.contension());
            inc.put("claimBlame", report.blameOfClaim());
            ArrayNode conflicts = inc.putArray("conflicts");
            report.conflictPairDescriptions().stream().limit(10).forEach(conflicts::add);
            ArrayNode repairs = inc.putArray("minRepair");
            report.minRepair().stream().limit(10).forEach(repairs::add);
        }

        // 2. Fragility on SUPPORTED derived facts
        if ("SUPPORTED".equals(verdict)) {
            VerdictFragility.FragilityReport fragility =
                    VerdictFragility.assess(canonicalAtomKey, kb.inferredStore(), kb.factStore(), kb.justificationIndex());
            if (fragility != null) {
                ObjectNode frag = result.putObject("fragility");
                frag.put("robustness", fragility.robustness());
                frag.put("isFragile", !fragility.wouldFlipIf().isEmpty());
                ArrayNode flips = frag.putArray("wouldFlipIf");
                fragility.wouldFlipIf().stream().limit(10).forEach(flips::add);
            }
        }

        // 3. Multi-hop DeepWhyNot on UNKNOWN when rules exist
        if ("UNKNOWN".equals(verdict) && !kb.rules().isEmpty()) {
            try {
                List<WhyNotExplainer.RuleNf> ruleNfs = kb.rules().stream()
                        .map(WhyNotExplainer::fromDatalogRule)
                        .toList();
                DeepWhyNot whyNot = new DeepWhyNot(ruleNfs, kb.inferredStore(), kb.factStore());
                DeepWhyNot.DeepWhyNotReport report = whyNot.explainDeep(canonicalAtomKey, 2);
                if (report != null && !report.completionSets().isEmpty()) {
                    ObjectNode dwn = result.putObject("deepWhyNot");
                    dwn.put("nodesExplored", report.nodesExplored());
                    dwn.put("budgetExhausted", report.budgetExhausted());
                    dwn.put("completionCount", report.completionSets().size());
                    ArrayNode sets = dwn.putArray("completionSets");
                    for (DeepWhyNot.CompletionSet cs : report.completionSets().stream().limit(5).toList()) {
                        ObjectNode setNode = sets.addObject();
                        setNode.put("missingCount", cs.facts().size());
                        setNode.put("totalDepth", cs.totalDepth());
                        ArrayNode missing = setNode.putArray("missingFacts");
                        cs.facts().forEach(missing::add);
                    }
                    if (!report.flatSuggestions().isEmpty()) {
                        ArrayNode suggestions = dwn.putArray("suggestions");
                        report.flatSuggestions().stream().limit(5).forEach(suggestions::add);
                    }
                }
            } catch (RuntimeException ignored) {
                // Skip DeepWhyNot when rule syntax is incompatible with the atom shape.
            }
        }

        // 4. Optional conformal abstention decision when calibration artifact exists
        Optional<ConformalVerdict> conformal = loadConformalVerdict(graph);
        if (conformal.isPresent()) {
            double pSup = "SUPPORTED".equals(verdict) ? clamp01(confidence) : 0.0;
            double pRef = "REFUTED".equals(verdict) ? clamp01(confidence) : 0.0;
            double pUnk = Math.max(0.0, 1.0 - pSup - pRef);
            ConformalVerdict.ConformalDecision decision =
                    conformal.get().predictSet(new double[]{pSup, pRef, pUnk});
            result.put("conformalDecision", decision.name());
        }
    }

    /**
     * Multi-channel claim assessment: DossierBuilder (direct, inferred, Knowledge Linker paths,
     * fresh KGE plausibility, rules) + QBAF gradual argumentation (DF-QuAD or QE) + Belnap conflict check.
     */
    static ObjectNode assessClaim(
            UnifiedGraph graph,
            LocalKb kb,
            String subjectId,
            String predicate,
            String objectId,
            boolean kgeFresh,
            String semanticsMode,
            ObjectMapper mapper) {
        // Build an authoritative-only subgraph around subject & object so heuristic code calls never
        // enter DossierBuilder as verified direct edges.
        MutableReasoningGraph cleanSubgraph = buildAuthoritativeNeighborhood(graph, subjectId, objectId, 3, 250);
        KgeTripleScorer kgeScorer = kgeFresh ? buildKgeScorer(graph) : null;

        ClaimDossier dossier = new DossierBuilder().assess(
                cleanSubgraph, subjectId, predicate, objectId,
                kb.factStore(), kb.inferredStore(), null, kgeScorer);

        // Also check explicit NOT_<predicate> refutations in the neighborhood
        List<DossierItem> extraRefuting = new ArrayList<>();
        String negatedKey = PredicateNames.key("NOT_" + predicate);
        for (GraphRelation rel : cleanSubgraph.outgoing(subjectId)) {
            if (objectId.equals(rel.targetId()) && PredicateNames.key(rel.type()).equals(negatedKey)) {
                double p = clamp01(rel.strength());
                if (p > 0.0) {
                    extraRefuting.add(new DossierItem(
                            DossierItem.Kind.DIRECT_EDGE,
                            "Explicit counter-evidence: " + subjectId + " -[" + rel.type() + "]-> " + objectId,
                            p, List.of(rel.id())));
                }
            }
        }
        if (!extraRefuting.isEmpty()) {
            List<DossierItem> mergedRefuting = new ArrayList<>(dossier.refuting());
            mergedRefuting.addAll(extraRefuting);
            double refMax = extraRefuting.stream().mapToDouble(DossierItem::probability).max().orElse(0.0);
            double adjustedScore = Math.max(0.0, dossier.fusedScore() * (1.0 - refMax));
            dossier = new ClaimDossier(
                    dossier.claimAtom(), dossier.subject(), dossier.predicate(), dossier.object(),
                    dossier.supporting(), mergedRefuting, clamp01(adjustedScore));
        }

        // QBAF gradual argumentation adjudication (DF-QuAD default, QE opt-in)
        boolean useQe = "QE".equalsIgnoreCase(semanticsMode);
        AdjudicatedVerdict qbaf;
        if (useQe) {
            List<EvidenceItem> evidenceItems = new ArrayList<>(dossier.supporting().size() + dossier.refuting().size());
            for (DossierItem it : dossier.supporting()) {
                evidenceItems.add(EvidenceItem.pro(it.description(), clamp01(it.probability()),
                        it.kind().name().toLowerCase(Locale.ROOT).replace('_', '-'), it.provenance()));
            }
            for (DossierItem it : dossier.refuting()) {
                evidenceItems.add(EvidenceItem.con(it.description(), clamp01(it.probability()),
                        it.kind().name().toLowerCase(Locale.ROOT).replace('_', '-'), it.provenance()));
            }
            qbaf = AdjudicatorConfig.qe().adjudicate(dossier.claimAtom(), 0.5, evidenceItems);
        } else {
            qbaf = new DossierAdjudicator().adjudicate(dossier, 0.5);
        }

        // Belnap neighborhood inconsistency
        InconsistencyReport inconsistency =
                ClaimNeighborhoodInconsistency.assess(dossier.claimAtom(), kb.allFacts(), 1);

        // Check decoupled truth weight map for direct matching relation if fresh
        Map<String, Double> decoupledTruth = graph.weightMap(UnifiedGraphReasoningLifecycle.RELATION_TRUTH_WEIGHT_MAP);

        ObjectNode out = mapper.createObjectNode();
        out.put("claimAtom", dossier.claimAtom());
        out.put("subject", subjectId);
        out.put("predicate", predicate);
        out.put("object", objectId);
        out.put("fusionPerformed", true);
        out.put("fusedScore", dossier.fusedScore());
        out.put("qbafSemantics", useQe ? "QE" : "DF_QUAD");
        out.put("qbafStrength", qbaf.strength());
        out.put("qbafVerdict", qbaf.status().name());
        out.put("kgeSignalUsed", kgeScorer != null);
        out.put("supportingCount", dossier.supporting().size());
        out.put("refutingCount", dossier.refuting().size());

        ArrayNode supporting = out.putArray("supporting");
        for (DossierItem item : dossier.supporting()) {
            ObjectNode n = supporting.addObject();
            n.put("kind", item.kind().name());
            n.put("description", item.description());
            n.put("probability", item.probability());
            ArrayNode prov = n.putArray("provenance");
            item.provenance().forEach(prov::add);
        }
        ArrayNode refuting = out.putArray("refuting");
        for (DossierItem item : dossier.refuting()) {
            ObjectNode n = refuting.addObject();
            n.put("kind", item.kind().name());
            n.put("description", item.description());
            n.put("probability", item.probability());
            ArrayNode prov = n.putArray("provenance");
            item.provenance().forEach(prov::add);
        }

        ObjectNode inc = out.putObject("inconsistency");
        inc.put("belnapConflictCount", inconsistency.bCount());
        inc.put("contension", inconsistency.contension());
        inc.put("claimBlame", inconsistency.blameOfClaim());
        ArrayNode conflicts = inc.putArray("conflicts");
        inconsistency.conflictPairDescriptions().stream().limit(10).forEach(conflicts::add);

        if (decoupledTruth != null && !decoupledTruth.isEmpty()) {
            cleanSubgraph.outgoing(subjectId).stream()
                    .filter(r -> objectId.equals(r.targetId())
                            && PredicateNames.key(r.type()).equals(PredicateNames.key(predicate)))
                    .map(r -> decoupledTruth.get(r.id()))
                    .filter(v -> v != null && Double.isFinite(v))
                    .max(Double::compareTo)
                    .ifPresent(v -> out.put("decoupledTruthConfidence", clamp01(v)));
        }

        String verdict = !dossier.refuting().isEmpty() && dossier.supporting().isEmpty()
                ? "REFUTED"
                : qbaf.status().name();
        out.put("verdict", verdict);
        out.put("confidence", dossier.supporting().isEmpty() && dossier.refuting().isEmpty()
                ? 0.0 : clamp01(qbaf.strength()));
        return out;
    }

    /**
     * Multi-modality evidence fusion via {@link HighConflictFusion} (PCR5 + TBM under high conflict,
     * Subjective Logic averaging/cumulative fusion otherwise).
     */
    static ObjectNode explainFused(
            UnifiedGraph graph,
            LocalKb kb,
            String target,
            boolean kgeFresh,
            boolean reasoningFresh,
            ObjectMapper mapper) {
        List<Opinion> opinions = new ArrayList<>();
        ArrayNode modalities = mapper.createArrayNode();

        int open = target.indexOf('(');
        int close = target.lastIndexOf(')');
        boolean isAtom = open > 0 && close > open;

        if (isAtom) {
            String pred = target.substring(0, open).trim();
            String[] parts = target.substring(open + 1, close).split(",");
            if (parts.length == 2) {
                String subj = resolveEntityId(graph, parts[0].trim());
                String obj = resolveEntityId(graph, parts[1].trim());
                if (subj != null && obj != null) {
                    // Modality 1: Direct / authoritative edge evidence
                    double posConf = 0.0;
                    double negConf = 0.0;
                    String predKey = PredicateNames.key(pred);
                    String negKey = PredicateNames.key("NOT_" + pred);
                    for (GraphRelation rel : graph.outgoing(subj)) {
                        if (isHeuristicCodeCall(rel) || !obj.equals(rel.targetId())) continue;
                        String rk = PredicateNames.key(rel.type());
                        if (rk.equals(predKey)) posConf = Math.max(posConf, clamp01(rel.strength()));
                        if (rk.equals(negKey)) negConf = Math.max(negConf, clamp01(rel.strength()));
                    }
                    if (posConf > 0.0) {
                        Opinion op = opinionFromConfidence(posConf, 0.85);
                        opinions.add(op);
                        addModality(modalities, "DIRECT_GRAPH", op, "Authoritative relation support=" + fmt(posConf));
                    }
                    if (negConf > 0.0) {
                        Opinion op = opinionFromConfidence(1.0 - negConf, 0.85);
                        opinions.add(op);
                        addModality(modalities, "COUNTER_EVIDENCE", op, "Explicit NOT_ counter-relation=" + fmt(negConf));
                    }

                    // Modality 2: Datalog / inferred fact store
                    InferredFact inf = kb.inferredStore().latest(pred + "(" + subj + ", " + obj + ")").orElse(null);
                    if (inf != null && inf.value() > 0.0) {
                        Opinion op = opinionFromConfidence(clamp01(inf.value()), 0.75);
                        opinions.add(op);
                        addModality(modalities, "DATALOG_INFERENCE", op, "Derived fact truth=" + fmt(inf.value()));
                    }

                    // Modality 3: Multi-hop Knowledge Linker path dossier
                    MutableReasoningGraph sub = buildAuthoritativeNeighborhood(graph, subj, obj, 3, 200);
                    ClaimDossier dossier = new DossierBuilder().assess(
                            sub, subj, pred, obj, kb.factStore(), kb.inferredStore(), null, null);
                    double pathMax = dossier.supporting().stream()
                            .filter(it -> it.kind() == DossierItem.Kind.PATH)
                            .mapToDouble(DossierItem::probability).max().orElse(0.0);
                    if (pathMax > 0.0) {
                        Opinion op = opinionFromConfidence(clamp01(pathMax), 0.6);
                        opinions.add(op);
                        addModality(modalities, "PATH_EVIDENCE", op, "Knowledge Linker path score=" + fmt(pathMax));
                    }

                    // Modality 4: Fresh KGE link plausibility
                    if (kgeFresh) {
                        KgeTripleScorer scorer = buildKgeScorer(graph);
                        if (scorer != null && scorer.knows(subj, pred, obj)) {
                            double kgeScore = clamp01(scorer.scoreTriple(subj, pred, obj));
                            Opinion op = opinionFromConfidence(kgeScore, 0.55);
                            opinions.add(op);
                            addModality(modalities, "KGE_LINK_PLAUSIBILITY", op, "Trained KGE score=" + fmt(kgeScore));
                        }
                    }

                    // Modality 5: Decoupled learned truth confidence (if fresh)
                    if (reasoningFresh) {
                        Map<String, Double> truthMap =
                                graph.weightMap(UnifiedGraphReasoningLifecycle.RELATION_TRUTH_WEIGHT_MAP);
                        if (truthMap != null && !truthMap.isEmpty()) {
                            graph.outgoing(subj).stream()
                                    .filter(r -> obj.equals(r.targetId()) && PredicateNames.key(r.type()).equals(predKey))
                                    .map(r -> truthMap.get(r.id()))
                                    .filter(v -> v != null && Double.isFinite(v))
                                    .max(Double::compareTo)
                                    .ifPresent(v -> {
                                        Opinion op = Opinion.fromSoftTruth(clamp01(v));
                                        opinions.add(op);
                                        addModality(modalities, "LEARNED_PSL_MEBN", op,
                                                "Decoupled learned truth=" + fmt(v));
                                    });
                        }
                    }
                }
            }
        } else {
            // Entity-level fusion: combine stored entity confidence, salience/opinion, and neighborhood PPR
            String entityId = resolveEntityId(graph, target);
            if (entityId != null) {
                GraphEntity entity = graph.entity(entityId).orElse(null);
                if (entity != null) {
                    Opinion directOp = opinionFromConfidence(clamp01(entity.confidence()), 0.7);
                    opinions.add(directOp);
                    addModality(modalities, "ENTITY_RECORD", directOp,
                            "Recorded entity confidence=" + fmt(entity.confidence()));
                    Opinion storedOp = reasoningFresh ? graph.entityOpinion(entityId) : null;
                    if (storedOp != null) {
                        opinions.add(storedOp);
                        addModality(modalities, "LEARNED_OPINION", storedOp,
                                "Stored PSL/MEBN entity opinion E=" + fmt(storedOp.expectation()));
                    }
                    int incident = graph.relationsOf(entityId).size();
                    if (incident > 0) {
                        double connectivity = 1.0 - Math.exp(-incident / 5.0);
                        Opinion structOp = opinionFromConfidence(connectivity, 0.5);
                        opinions.add(structOp);
                        addModality(modalities, "STRUCTURAL_CONNECTIVITY", structOp,
                                incident + " incident relation(s)");
                    }
                }
            }
        }

        ObjectNode result = mapper.createObjectNode();
        result.put("backend", "project-local");
        result.put("target", target);
        result.set("modalities", modalities);
        result.put("modalityCount", opinions.size());
        result.put("activeModalityCount", opinions.size());

        if (opinions.isEmpty()) {
            result.put("status", "NO_EVIDENCE");
            result.putNull("fusedConfidence");
            result.put("fusionMethod", "NONE");
            result.put("naturalLanguageAnswer", "No local graph modalities had evidence for '" + target + "'.");
            return result;
        }

        HighConflictFusion.Result fused = HighConflictFusion.fuse(opinions, 0.45, Opinion.FusionMode.AVERAGING);
        result.put("status", fused.pcr5Applied() ? "HIGH_CONFLICT_FUSED" : "FUSED");
        result.put("fusedConfidence", fused.fused().expectation());
        result.put("fusionMethod", fused.pcr5Applied() ? "PCR5_HIGH_CONFLICT" : "SUBJECTIVE_LOGIC_AVERAGING");
        result.put("maxPairwiseConflictK", fused.maxPairwiseK());
        result.put("openWorldEmptyMass", fused.emptyMass());
        ObjectNode opNode = result.putObject("fusedOpinion");
        opNode.put("belief", fused.fused().belief());
        opNode.put("disbelief", fused.fused().disbelief());
        opNode.put("uncertainty", fused.fused().uncertainty());
        opNode.put("baseRate", fused.fused().baseRate());
        opNode.put("expectation", fused.fused().expectation());
        String summary = String.format(Locale.ROOT,
                "Fused %d modality(s) for '%s' via %s: expectation=%.3f (belief=%.3f, disbelief=%.3f, uncertainty=%.3f, conflictK=%.3f%s).",
                opinions.size(), target,
                fused.pcr5Applied() ? "PCR5 high-conflict redistribution" : "Subjective Logic averaging",
                fused.fused().expectation(), fused.fused().belief(), fused.fused().disbelief(),
                fused.fused().uncertainty(), fused.maxPairwiseK(),
                fused.pcr5Applied() ? String.format(Locale.ROOT, ", openWorldMass=%.3f", fused.emptyMass()) : "");
        result.put("naturalLanguageAnswer", summary);
        return result;
    }

    /** Multi-signal {@link AnswerSynthesizer} combining lexical match, dense vectors, PPR, type match, and opinions. */
    static ObjectNode synthesizeAnswers(
            UnifiedGraph graph,
            String query,
            String expectedType,
            int maxCandidates,
            boolean reasoningFresh,
            ObjectMapper mapper) {
        Set<String> terms = new LinkedHashSet<>(List.of(query.toLowerCase(Locale.ROOT).split("[^a-z0-9_]+")));
        terms.removeIf(String::isBlank);
        TypeHierarchy typeHierarchy = (expectedType != null && !expectedType.isBlank())
                ? resolveTypeHierarchy(graph, mapper) : null;

        Map<String, Double> lexicalSeeds = new LinkedHashMap<>();
        for (GraphEntity entity : graph.entities()) {
            if (expectedType != null && !expectedType.isBlank()
                    && effectiveTypeDegree(entity, expectedType, typeHierarchy) <= 0.0) {
                continue;
            }
            double lex = lexicalOverlap(entityText(entity), terms);
            if (lex > 0.0) {
                lexicalSeeds.put(entity.id(), lex);
            }
        }

        // Diffuse lexical seeds via Personalized PageRank to surface multi-hop associative candidates
        Map<String, Double> ppr = lexicalSeeds.isEmpty()
                ? Map.of()
                : PersonalizedPageRank.compute(graph, lexicalSeeds);
        double maxPpr = ppr.values().stream().mapToDouble(Double::doubleValue).max().orElse(0.0);

        // Compute query centroid vector from embedded lexical seeds (when primary embeddings exist)
        double[] queryCentroid = buildQueryCentroid(graph, lexicalSeeds);

        Set<String> candidateIds = new LinkedHashSet<>(lexicalSeeds.keySet());
        ppr.entrySet().stream()
                .limit(Math.max(maxCandidates * 3, 30))
                .forEach(e -> {
                    GraphEntity ent = graph.entity(e.getKey()).orElse(null);
                    if (ent != null && (expectedType == null || expectedType.isBlank()
                            || effectiveTypeDegree(ent, expectedType, typeHierarchy) > 0.0)) {
                        candidateIds.add(e.getKey());
                    }
                });

        List<Candidate> synthCandidates = new ArrayList<>();
        Map<String, Double> lexicalById = new HashMap<>(lexicalSeeds);
        for (String id : candidateIds) {
            GraphEntity entity = graph.entity(id).orElse(null);
            if (entity == null) continue;
            List<CandidateSignal> signals = new ArrayList<>();
            double lex = lexicalById.getOrDefault(id, 0.0);
            if (lex > 0.0) {
                signals.add(CandidateSignal.of(SignalGroup.RETRIEVAL, "lexical",
                        opinionFromConfidence(clamp01(lex), 0.7)));
            }
            if (queryCentroid != null && entity.hasEmbedding()) {
                double cos = Math.max(0.0, Embeddings.cosine(entity.embedding(), queryCentroid));
                if (Double.isFinite(cos) && cos > 0.0) {
                    signals.add(CandidateSignal.of(SignalGroup.RETRIEVAL, "dense_embedding",
                            opinionFromConfidence(clamp01(cos), 0.75)));
                }
            }
            if (maxPpr > 0.0 && ppr.containsKey(id)) {
                double normPpr = clamp01(ppr.get(id) / maxPpr);
                signals.add(CandidateSignal.of(SignalGroup.ENGINE, "ppr_structural",
                        opinionFromConfidence(normPpr, 0.6)));
            }
            Opinion storedOp = reasoningFresh ? graph.entityOpinion(id) : null;
            if (storedOp != null) {
                signals.add(CandidateSignal.of(SignalGroup.ENGINE, "learned_opinion", storedOp));
            } else {
                signals.add(CandidateSignal.of(SignalGroup.CONSISTENCY, "entity_confidence",
                        opinionFromConfidence(clamp01(entity.confidence()), 0.5)));
            }
            if (expectedType != null && !expectedType.isBlank()) {
                double typeDegree = effectiveTypeDegree(entity, expectedType, typeHierarchy);
                double certainty = typeDegree >= 0.999 ? 0.9 : Math.max(0.4, typeDegree * 0.85);
                signals.add(CandidateSignal.of(SignalGroup.TYPE, "type_match",
                        opinionFromConfidence(typeDegree > 0.0 ? clamp01(typeDegree) : 0.1, certainty)));
            }
            if (!signals.isEmpty()) {
                synthCandidates.add(new Candidate(id, signals));
            }
        }

        List<SynthesizedAnswer> synthesized = AnswerSynthesizer.synthesize(synthCandidates);
        ArrayNode answers = mapper.createArrayNode();
        for (SynthesizedAnswer ans : synthesized.stream().limit(maxCandidates).toList()) {
            GraphEntity entity = graph.entity(ans.entityId()).orElse(null);
            ObjectNode row = answers.addObject();
            row.put("answer", entity != null && entity.label() != null && !entity.label().isBlank()
                    ? entity.label() : ans.entityId());
            row.put("entityId", ans.entityId());
            row.put("likelihood", ans.likelihood());
            row.put("retrievalScore", lexicalById.getOrDefault(ans.entityId(), 0.0));
            row.put("pprScore", ppr.getOrDefault(ans.entityId(), 0.0));
            row.put("recordedConfidence", entity != null ? entity.confidence() : 0.0);
            if (entity != null && expectedType != null && !expectedType.isBlank()) {
                row.put("typeMembershipDegree", effectiveTypeDegree(entity, expectedType, typeHierarchy));
            }
            ObjectNode op = row.putObject("opinion");
            op.put("belief", ans.opinion().belief());
            op.put("disbelief", ans.opinion().disbelief());
            op.put("uncertainty", ans.opinion().uncertainty());
            op.put("baseRate", ans.opinion().baseRate());
            op.put("expectation", ans.opinion().expectation());
        }

        ObjectNode out = mapper.createObjectNode();
        out.set("answers", answers);
        out.put("answerCount", answers.size());
        out.put("synthesisPerformed", !answers.isEmpty());
        out.put("status", answers.isEmpty() ? "NO_CANDIDATES" : "SYNTHESIZED");
        out.put("synthesisMethod", "AnswerSynthesizer(SubjectiveLogic + PPR"
                + (queryCentroid != null ? " + DenseEmbedding" : "") + ")");
        out.put("verificationPerformed", false);
        return out;
    }

    static TypeHierarchy resolveTypeHierarchy(UnifiedGraph graph, ObjectMapper mapper) {
        OwlOntology declared = TableMemberOntologyBridge.declaredOntology(graph)
                .orElseGet(() -> GraphSchemaOntologyBridge.fromGraphArtifact(graph, mapper).orElse(null));
        OwlOntology effective = TableMemberOntologyBridge.ontologyFromTableMembers(graph, declared);
        return effective.toTypeRegistry().buildFor(graph);
    }

    static double effectiveTypeDegree(GraphEntity entity, String expectedType, TypeHierarchy hierarchy) {
        if (entity == null || expectedType == null || expectedType.isBlank()) return 0.0;
        double best = entity.typeMembershipDegree(expectedType);
        if (best >= 1.0 || hierarchy == null) return best;
        best = Math.max(best, hierarchy.membershipDegree(entity.id(), expectedType));
        for (FuzzyTypeMembership fuzzy : entity.fuzzyTypeMemberships()) {
            if (hierarchy.isA(fuzzy.type(), expectedType)) {
                best = Math.max(best, fuzzy.degree());
            }
        }
        return best;
    }

    /** Compute ATMS + JustificationIndex retraction dependency impact (for dryRun preview or live revision). */
    static ObjectNode analyzeRetractionImpact(
            LocalKb kb,
            List<String> retractedAtomKeys,
            ObjectMapper mapper) {
        Set<String> unsupported = new LinkedHashSet<>();
        Set<String> weakened = new LinkedHashSet<>();
        Set<String> atmsImpact = new LinkedHashSet<>();

        for (String key : retractedAtomKeys) {
            if (kb.justificationIndex() != null) {
                Set<String> sole = kb.justificationIndex().solelyDependentOn(key);
                unsupported.addAll(sole);
                for (String dep : kb.justificationIndex().atomsDependingOnFact(key)) {
                    if (!sole.contains(dep)) {
                        weakened.add(dep);
                    }
                }
            }
            if (kb.atms() != null) {
                atmsImpact.addAll(kb.atms().retractionImpact(key));
            }
        }
        unsupported.addAll(atmsImpact);
        weakened.removeAll(unsupported);

        ObjectNode out = mapper.createObjectNode();
        out.put("dependencyAnalysisPerformed", true);
        out.put("atmsAvailable", kb.atms() != null);
        ArrayNode unsupArr = out.putArray("dependentAtomsUnsupported");
        unsupported.forEach(unsupArr::add);
        ArrayNode weakArr = out.putArray("dependentAtomsWeakened");
        weakened.forEach(weakArr::add);
        ArrayNode atmsArr = out.putArray("atmsRetractionImpact");
        atmsImpact.forEach(atmsArr::add);
        return out;
    }

    /** Optional W3C PROV serialization, Shapley source attribution, and Belnap inconsistency on explain. */
    static ObjectNode explainExtras(
            LocalKb kb,
            String canonicalAtomKey,
            ReasoningTrace trace,
            JsonNode params,
            ObjectMapper mapper) {
        ObjectNode extras = mapper.createObjectNode();
        String format = params.path("format").asText("").trim().toLowerCase(Locale.ROOT);
        if ("prov-n".equals(format) && trace != null) {
            extras.put("format", "prov-n");
            extras.put("provDocument", ProvSerializer.toProvN(trace));
        } else if ("prov-json".equals(format) && trace != null) {
            extras.put("format", "prov-json");
            extras.put("provDocument", ProvSerializer.toProvJson(trace));
        }

        String attribution = params.path("attribution").asText("").trim().toLowerCase(Locale.ROOT);
        if ("shapley".equals(attribution) && !kb.rules().isEmpty()) {
            try {
                int samples = Math.max(50, Math.min(2_000, params.path("samples").asInt(400)));
                ClaimShapley.AttributionResult shapley = ClaimShapley.INSTANCE.attribute(
                        canonicalAtomKey, kb.rules(), kb.factStore(), samples, 42L);
                ObjectNode sNode = extras.putObject("shapleyAttribution");
                sNode.put("samples", samples);
                sNode.put("truncated", shapley.truncated());
                ObjectNode byFact = sNode.putObject("byFact");
                shapley.report().shapley().forEach(byFact::put);
                ObjectNode bySource = sNode.putObject("bySource");
                shapley.report().bySource().forEach(bySource::put);
            } catch (RuntimeException e) {
                extras.put("shapleyError", String.valueOf(e.getMessage()));
            }
        }

        if (params.path("inconsistency").asBoolean(false) && !kb.allFacts().isEmpty()) {
            InconsistencyReport report = ClaimNeighborhoodInconsistency.assess(canonicalAtomKey, kb.allFacts(), 1);
            ObjectNode inc = extras.putObject("inconsistency");
            inc.put("belnapConflictCount", report.bCount());
            inc.put("contension", report.contension());
            inc.put("claimBlame", report.blameOfClaim());
            ArrayNode conflicts = inc.putArray("conflicts");
            report.conflictPairDescriptions().stream().limit(10).forEach(conflicts::add);
            ArrayNode repairs = inc.putArray("minRepair");
            report.minRepair().stream().limit(10).forEach(repairs::add);
        }
        return extras;
    }

    /** Bounded Java ADMM inference over archived {@code reasoning/fol-psl-program.v1.json}. */
    static ObjectNode inferPortablePsl(
            UnifiedGraph graph,
            JsonNode params,
            boolean reasoningFresh,
            ObjectMapper mapper) {
        if (!reasoningFresh) {
            throw new IllegalStateException(
                    "Stored PSL program is stale (learning.reasoningStale=true). Run knowledge_graph action=learn first.");
        }
        String json = graph.artifactText(PslProgramArtifactCodec.ARTIFACT);
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException(
                    "No portable PSL program (" + PslProgramArtifactCodec.ARTIFACT + ") stored in this graph. "
                            + "Run knowledge_graph action=learn or crawl_documents with reasoningLearning.enabled=true.");
        }
        int iterations = Math.max(1, Math.min(MAX_PSL_ITERATIONS, params.path("maxIterations").asInt(MAX_PSL_ITERATIONS)));
        PslProgram program = PslProgramArtifactCodec.decode(json);

        Map<String, Double> appliedEvidence = new LinkedHashMap<>();
        JsonNode evNode = params.get("evidence");
        if (evNode != null && evNode.isObject()) {
            Map<String, PslAtom> targetAtoms = new LinkedHashMap<>();
            for (PslAtom atom : program.atomsSnapshot()) {
                if (!program.isObserved(atom.key())) {
                    targetAtoms.put(atom.key(), atom);
                }
            }
            var fields = evNode.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                PslAtom atom = targetAtoms.get(entry.getKey());
                if (atom == null) {
                    throw new IllegalArgumentException(
                            "Evidence must name an archived target atom, not observed/unknown: " + entry.getKey());
                }
                double val = entry.getValue().asDouble(Double.NaN);
                if (!Double.isFinite(val) || val < 0.0 || val > 1.0) {
                    throw new IllegalArgumentException("Evidence truth must be in [0,1] for " + entry.getKey());
                }
                program.observe(atom, val);
                appliedEvidence.put(entry.getKey(), val);
            }
        }

        var grounded = program.groundAll(PSL_LIMITS);
        var solved = new AdmmHlMrfInference().solve(
                program, grounded.logicalRules(), grounded.arithmeticRules(), iterations, 1e-6, 1e6);
        double maxHardViolation = 0.0;
        for (var rule : grounded.logicalRules()) {
            if (rule.hard()) maxHardViolation = Math.max(maxHardViolation, rule.distanceToSatisfaction(solved.values()));
        }
        for (var rule : grounded.arithmeticRules()) {
            if (rule.hard()) maxHardViolation = Math.max(maxHardViolation, rule.distanceToSatisfaction(solved.values()));
        }
        boolean satisfied = maxHardViolation <= HARD_TOLERANCE;

        ObjectNode result = mapper.createObjectNode();
        result.put("status", solved.converged() && satisfied ? "OK" : "PARTIAL");
        result.put("solver", "ADMM_JAVA");
        result.put("artifact", PslProgramArtifactCodec.ARTIFACT);
        result.put("converged", solved.converged());
        result.put("hardConstraintsSatisfied", satisfied);
        result.put("maxHardViolation", maxHardViolation);
        result.put("iterations", solved.iterations());
        result.put("objective", solved.objective());
        result.put("logicalRuleCount", grounded.logicalRules().size());
        result.put("arithmeticRuleCount", grounded.arithmeticRules().size());
        result.put("groundingWork", grounded.work());

        ObjectNode targetsNode = result.putObject("targets");
        for (String key : program.targetKeys()) {
            Double v = solved.values().get(key);
            if (v != null && Double.isFinite(v)) {
                targetsNode.put(key, v);
            }
        }
        ObjectNode evOut = result.putObject("evidence");
        appliedEvidence.forEach(evOut::put);
        return result;
    }

    /** Most Relevant Explanation (Yuan, Lu &amp; Druzdzel, JAIR 2011) on a scoped BayesianNetwork. */
    static void populateMre(
            BayesianNetwork network,
            Map<String, Integer> evidence,
            Map<String, String> variableToEntity,
            JsonNode params,
            ObjectNode result) {
        int maxK = Math.max(1, Math.min(8, params.path("top_k").asInt(MostRelevantExplanation.DEFAULT_MAX_K)));
        MostRelevantExplanation.MreResult mre = MostRelevantExplanation.explain(
                network, evidence, null, maxK, MostRelevantExplanation.DEFAULT_MIN_GAIN);
        result.put("generalizedBayesFactor", mre.gbf());
        ObjectNode assignment = result.putObject("mreAssignment");
        ObjectNode namedAssignment = result.putObject("mreEntityAssignment");
        mre.assignment().forEach((var, state) -> {
            assignment.put(var, state);
            namedAssignment.put(variableToEntity.getOrDefault(var, var), state);
        });
        ArrayNode narrative = result.putArray("narrative");
        mre.narrative().forEach(narrative::add);
    }

    /** Good's Weight of Evidence decomposition (Biometrika 1985) on a scoped BayesianNetwork. */
    static void populateWoe(
            BayesianNetwork network,
            String targetVar,
            String targetEntityId,
            Map<String, Integer> evidence,
            Map<String, String> variableToEntity,
            ObjectNode result) {
        List<WeightOfEvidence.FindingWeight> weights = WeightOfEvidence.decompose(network, targetVar, 1, evidence);
        result.put("hypothesisNodeId", targetEntityId);
        result.put("hypothesisVariable", targetVar);
        ArrayNode findings = result.putArray("findingWeights");
        for (WeightOfEvidence.FindingWeight fw : weights) {
            ObjectNode row = findings.addObject();
            row.put("variable", fw.findingVar());
            row.put("entityId", variableToEntity.getOrDefault(fw.findingVar(), fw.findingVar()));
            row.put("observedState", fw.findingState());
            row.put("weightNats", fw.weightNats());
            row.put("posteriorWithout", fw.posteriorWithout());
            row.put("posteriorWith", fw.posteriorWith());
        }
    }

    /** Active questioning via Expected Information Gain (mutual information in bits). */
    static void populateNextEvidence(
            BayesianNetwork network,
            String targetVar,
            String targetEntityId,
            Map<String, Integer> evidence,
            Map<String, String> variableToEntity,
            int topK,
            ObjectNode result) {
        List<Map.Entry<String, Double>> ranked =
                InformationGainEstimator.rankCandidatesByEIG(network, evidence, targetVar);
        result.put("targetNodeId", targetEntityId);
        result.put("targetVariable", targetVar);
        ArrayNode candidates = result.putArray("nextEvidenceCandidates");
        ranked.stream().limit(topK).forEach(entry -> {
            ObjectNode row = candidates.addObject();
            row.put("variable", entry.getKey());
            row.put("entityId", variableToEntity.getOrDefault(entry.getKey(), entry.getKey()));
            row.put("expectedInformationGainBits", entry.getValue());
        });
    }

    /** Louvain / Label-Propagation community detection &amp; deterministic summaries. */
    static ObjectNode communities(UnifiedGraph graph, JsonNode params, ObjectMapper mapper) {
        String algorithm = params.path("method").asText(params.path("algorithm").asText("LOUVAIN"));
        double resolution = params.path("resolution").asDouble(1.0);
        int limit = Math.max(1, Math.min(50, params.path("limit").asInt(params.path("max_results").asInt(20))));
        String query = params.path("query").asText(null);
        GraphCommunitySummary.Report report = GraphCommunitySummary.analyze(graph, algorithm, resolution);
        List<GraphCommunitySummary.CommunityEntry> matched =
                GraphCommunitySummary.matchQuery(report, query, limit);

        ObjectNode out = mapper.createObjectNode();
        out.put("algorithm", report.algorithm());
        out.put("modularity", report.modularity());
        out.put("communityCount", report.communityCount());
        out.put("entityCount", report.entityCount());
        ArrayNode arr = out.putArray("communities");
        for (GraphCommunitySummary.CommunityEntry c : matched) {
            ObjectNode item = arr.addObject();
            item.put("communityId", c.communityId());
            item.put("memberCount", c.memberCount());
            item.put("internalRelationCount", c.internalRelationCount());
            item.put("summary", c.summary());
            ArrayNode ids = item.putArray("topEntityIds");
            c.topEntityIds().forEach(ids::add);
            ArrayNode labels = item.putArray("topEntityLabels");
            c.topEntityLabels().forEach(labels::add);
            ObjectNode types = item.putObject("topEntityTypes");
            c.topEntityTypes().forEach(types::put);
            ObjectNode rels = item.putObject("topRelationTypes");
            c.topRelationTypes().forEach(rels::put);
        }
        return out;
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    static boolean isHeuristicCodeCall(GraphRelation relation) {
        return "CALLS".equals(relation.type())
                && "local-code-index".equals(relation.attributes().get("_kompileProjectionOwner"));
    }

    private static MutableReasoningGraph buildAuthoritativeNeighborhood(
            UnifiedGraph graph, String seedA, String seedB, int radius, int maxNodes) {
        SubgraphSpec spec = SubgraphSpec.builder()
                .seedId(seedA)
                .seedId(seedB)
                .radius(radius)
                .maxNodes(maxNodes)
                .build();
        MutableReasoningGraph raw = SubgraphMaterializer.INSTANCE.materialize(graph, spec).graph();
        MutableReasoningGraph clean = new MutableReasoningGraph();
        raw.entities().forEach(clean::addEntity);
        for (GraphRelation rel : raw.relations()) {
            if (!isHeuristicCodeCall(rel)) {
                clean.addRelation(rel);
            }
        }
        return clean;
    }

    /** Build a KgeTripleScorer directly from the portable KGE vector layers + models/kge.json. */
    static KgeTripleScorer buildKgeScorer(UnifiedGraph graph) {
        VectorLayer entityLayer = graph.vectorLayer(UnifiedGraphKgeLifecycle.ENTITY_LAYER);
        VectorLayer relLayer = graph.vectorLayer(UnifiedGraphKgeLifecycle.RELATION_LAYER);
        String modelJson = graph.artifactText(UnifiedGraphKgeLifecycle.MODEL_ARTIFACT);
        if (entityLayer == null || relLayer == null || entityLayer.isEmpty() || relLayer.isEmpty()) {
            return null;
        }
        boolean isRotate = modelJson != null && modelJson.toUpperCase(Locale.ROOT).contains("\"ROTATE\"");
        return new KgeTripleScorer() {
            private double[] lookupRelation(String relation) {
                double[] r = relLayer.get(relation);
                if (r != null) return r;
                String targetKey = PredicateNames.key(relation);
                for (String k : relLayer.ids()) {
                    if (PredicateNames.key(k).equals(targetKey)) {
                        return relLayer.get(k);
                    }
                }
                return null;
            }

            @Override
            public boolean knows(String head, String relation, String tail) {
                return entityLayer.get(head) != null
                        && entityLayer.get(tail) != null
                        && lookupRelation(relation) != null;
            }

            @Override
            public double scoreTriple(String head, String relation, String tail) {
                double[] h = entityLayer.get(head);
                double[] t = entityLayer.get(tail);
                double[] r = lookupRelation(relation);
                if (h == null || t == null || r == null) {
                    return 0.5;
                }
                double dist;
                if (isRotate && h.length == t.length && r.length * 2 == h.length) {
                    double sumSq = 0.0;
                    for (int i = 0; i < r.length; i++) {
                        double hr = h[2 * i];
                        double hi = h[2 * i + 1];
                        double tr = t[2 * i];
                        double ti = t[2 * i + 1];
                        double c = Math.cos(r[i]);
                        double s = Math.sin(r[i]);
                        double dr = (hr * c - hi * s) - tr;
                        double di = (hr * s + hi * c) - ti;
                        sumSq += dr * dr + di * di;
                    }
                    dist = Math.sqrt(sumSq);
                } else {
                    int dim = Math.min(h.length, Math.min(t.length, r.length));
                    double sumSq = 0.0;
                    for (int i = 0; i < dim; i++) {
                        double d = (h[i] + r[i]) - t[i];
                        sumSq += d * d;
                    }
                    dist = Math.sqrt(sumSq);
                }
                return 1.0 / (1.0 + Math.exp(dist - 1.5));
            }
        };
    }

    private static Opinion opinionFromConfidence(double confidence, double certainty) {
        double c = clamp01(confidence);
        double w = clamp01(certainty);
        double u = Math.max(0.0, 1.0 - w);
        double b = c * w;
        double d = (1.0 - c) * w;
        return new Opinion(b, d, u, 0.5);
    }

    private static Optional<ConformalVerdict> loadConformalVerdict(UnifiedGraph graph) {
        String raw = graph.artifactText(CONFORMAL_ARTIFACT);
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            Object parsed = MiniJson.parse(raw);
            if (!(parsed instanceof Map<?, ?> map)) return Optional.empty();
            Object scoresObj = map.get("calibrationSamples");
            double alpha = map.get("alpha") instanceof Number n ? n.doubleValue() : 0.1;
            if (!(scoresObj instanceof List<?> samples) || samples.isEmpty()) return Optional.empty();
            ConformalVerdict.Calibrator cal = new ConformalVerdict.Calibrator();
            for (Object s : samples) {
                if (!(s instanceof Map<?, ?> sm)) continue;
                int trueClass = sm.get("trueClass") instanceof Number n ? n.intValue() : -1;
                if (trueClass < 0 || trueClass > 2) continue;
                if (sm.get("probs") instanceof List<?> pl && pl.size() == 3) {
                    double[] p = new double[3];
                    for (int i = 0; i < 3; i++) {
                        p[i] = pl.get(i) instanceof Number pn ? pn.doubleValue() : 0.0;
                    }
                    cal.addCalibrationExample(p, trueClass);
                }
            }
            return Optional.of(cal.fit(alpha));
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private static double[] buildQueryCentroid(UnifiedGraph graph, Map<String, Double> seedWeights) {
        double[] sum = null;
        double total = 0.0;
        for (Map.Entry<String, Double> e : seedWeights.entrySet()) {
            GraphEntity ent = graph.entity(e.getKey()).orElse(null);
            if (ent == null || !ent.hasEmbedding()) continue;
            double[] vec = ent.embedding();
            if (sum == null) {
                sum = new double[vec.length];
            } else if (vec.length != sum.length) {
                continue;
            }
            double w = Math.max(0.01, e.getValue());
            for (int i = 0; i < vec.length; i++) {
                sum[i] += vec[i] * w;
            }
            total += w;
        }
        if (sum == null || total <= 0.0) return null;
        return Embeddings.normalize(sum);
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
        return null;
    }

    private static void addModality(ArrayNode modalities, String name, Opinion op, String detail) {
        ObjectNode m = modalities.addObject();
        m.put("modality", name);
        m.put("expectation", op.expectation());
        m.put("belief", op.belief());
        m.put("disbelief", op.disbelief());
        m.put("uncertainty", op.uncertainty());
        m.put("detail", detail);
    }

    private static String entityText(GraphEntity entity) {
        StringBuilder sb = new StringBuilder();
        if (entity.id() != null) sb.append(entity.id()).append(' ');
        if (entity.label() != null) sb.append(entity.label()).append(' ');
        if (entity.type() != null) sb.append(entity.type()).append(' ');
        Object desc = entity.attributes().get("description");
        if (desc != null) sb.append(desc).append(' ');
        Object content = entity.attributes().get("content");
        if (content != null) sb.append(content);
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static double lexicalOverlap(String text, Set<String> terms) {
        if (terms.isEmpty() || text.isEmpty()) return 0.0;
        long hits = terms.stream().filter(text::contains).count();
        return (double) hits / terms.size();
    }

    private static String asString(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static List<String> asStringList(Object o) {
        if (!(o instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null) out.add(String.valueOf(item));
        }
        return out;
    }

    private static double clamp01(double v) {
        if (!Double.isFinite(v)) return 0.0;
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.3f", v);
    }

    /**
     * Find shortest authoritative multi-hop semantic relational paths connecting {@code sourceId}
     * to {@code targetId} (bounded by {@code maxHops}), excluding structural container edges/nodes,
     * heuristic code calls, negated edges, and same-predicate opposite-direction V-pivots
     * ({@code X --R--> Z <--R-- Y}) that would conflate co-members/siblings.
     */
    static List<SemanticPath> findSemanticRelationalPaths(
            UnifiedGraph graph,
            String sourceId,
            String targetId,
            double minConfidence,
            int maxHops,
            int maxPaths) {
        if (graph == null || sourceId == null || targetId == null || sourceId.equals(targetId)) {
            return List.of();
        }
        int hopLimit = Math.max(1, Math.min(4, maxHops));
        int pathLimit = Math.max(1, Math.min(5, maxPaths));
        double threshold = Math.max(0.0, minConfidence);

        List<SemanticPath> found = new ArrayList<>();
        Set<String> seenSignatures = new LinkedHashSet<>();
        Deque<PathState> queue = new ArrayDeque<>();
        queue.addLast(new PathState(sourceId, List.of(), Set.of(sourceId)));

        int shortestDepth = Integer.MAX_VALUE;
        int expansions = 0;

        while (!queue.isEmpty() && expansions < MAX_PATH_EXPANSIONS && found.size() < pathLimit) {
            PathState current = queue.removeFirst();
            int depth = current.steps().size();
            if (depth > shortestDepth || depth >= hopLimit) {
                continue;
            }
            expansions++;

            List<GraphRelation> incident = graph.relationsOf(current.nodeId()).stream()
                    .sorted(Comparator.comparing(GraphRelation::id))
                    .toList();
            for (GraphRelation rel : incident) {
                if (!isAuthoritativeSemanticRelation(rel, threshold)) {
                    continue;
                }
                boolean forward;
                String nextId;
                if (current.nodeId().equals(rel.sourceId())) {
                    forward = true;
                    nextId = rel.targetId();
                } else if (current.nodeId().equals(rel.targetId())) {
                    forward = false;
                    nextId = rel.sourceId();
                } else {
                    continue;
                }
                if (nextId == null || nextId.equals(current.nodeId()) || current.visited().contains(nextId)) {
                    continue;
                }
                if (!nextId.equals(targetId) && isContainerEntity(graph, nextId)) {
                    continue;
                }
                // Guard against same-predicate V-pivots (X --R--> Z <--R-- Y or X <--R-- Z --R--> Y)
                if (!current.steps().isEmpty()) {
                    PathStep prev = current.steps().get(current.steps().size() - 1);
                    if (PredicateNames.key(prev.edge().type()).equals(PredicateNames.key(rel.type()))
                            && prev.forward() != forward) {
                        continue;
                    }
                }

                List<PathStep> nextSteps = new ArrayList<>(depth + 1);
                nextSteps.addAll(current.steps());
                nextSteps.add(new PathStep(rel, forward));

                if (nextId.equals(targetId)) {
                    int hops = nextSteps.size();
                    if (hops > shortestDepth) {
                        continue;
                    }
                    shortestDepth = hops;
                    List<String> atoms = nextSteps.stream()
                            .map(s -> formatReadableAtom(graph, s.edge()))
                            .toList();
                    String sig = String.join(" | ", atoms);
                    if (seenSignatures.add(sig)) {
                        double minConf = nextSteps.stream()
                                .mapToDouble(s -> clamp01(s.edge().confidence()))
                                .min().orElse(0.0);
                        StringBuilder summary = new StringBuilder();
                        for (int i = 0; i < nextSteps.size(); i++) {
                            if (i > 0) {
                                summary.append(nextSteps.get(i).forward() ? " -> " : " <- ");
                            }
                            summary.append(atoms.get(i));
                        }
                        found.add(new SemanticPath(hops, minConf, atoms, summary.toString()));
                        if (found.size() >= pathLimit) {
                            break;
                        }
                    }
                } else if (depth + 1 < hopLimit && depth + 1 < shortestDepth) {
                    Set<String> nextVisited = new LinkedHashSet<>(current.visited());
                    nextVisited.add(nextId);
                    queue.addLast(new PathState(nextId, nextSteps, nextVisited));
                }
            }
        }
        return found;
    }

    /**
     * Find authoritative outgoing relations from {@code subjectId} matching the normalized
     * {@code predicate} (e.g. surfacing {@code HEADQUARTERED_IN(Acme, NYC)} when verifying
     * {@code headquarteredIn(Acme, London)}).
     */
    static List<String> findObservedSubjectFacts(
            UnifiedGraph graph,
            String subjectId,
            String predicate,
            double minConfidence,
            int limit) {
        if (graph == null || subjectId == null || predicate == null || predicate.isBlank()) {
            return List.of();
        }
        String targetKey = PredicateNames.key(predicate);
        if (targetKey.isEmpty() || STRUCTURAL_CONTAINER_RELATIONS.contains(targetKey)) {
            return List.of();
        }
        double threshold = Math.max(0.0, minConfidence);
        return graph.outgoing(subjectId).stream()
                .filter(rel -> isAuthoritativeSemanticRelation(rel, threshold))
                .filter(rel -> PredicateNames.key(rel.type()).equals(targetKey))
                .sorted(Comparator.comparingDouble(GraphRelation::confidence).reversed()
                        .thenComparing(GraphRelation::id))
                .map(rel -> formatReadableAtom(graph, rel))
                .distinct()
                .limit(Math.max(1, limit))
                .toList();
    }

    static String formatReadableAtom(UnifiedGraph graph, GraphRelation rel) {
        return rel.type() + "(" + displayEntityLabel(graph, rel.sourceId())
                + ", " + displayEntityLabel(graph, rel.targetId()) + ")";
    }

    static String displayEntityLabel(UnifiedGraph graph, String entityId) {
        if (entityId == null) return "";
        GraphEntity entity = graph.entity(entityId).orElse(null);
        if (entity != null && entity.label() != null && !entity.label().isBlank()) {
            return entity.label().trim();
        }
        return entityId;
    }

    private static final Set<String> ORG_ENTITY_SUFFIXES = Set.of(
            "corporation", "corp", "incorporated", "inc", "limited", "ltd",
            "llc", "llp", "group", "holdings", "company", "co", "gmbh", "plc", "ag");

    static String normalizeEntityIdentifier(String value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    /**
     * Strip trailing generic legal/organizational suffixes (e.g. "Acme Corporation" -> "acme",
     * "Helios Group" -> "helios") for unique fallback entity resolution on open-schema crawled graphs.
     */
    static String normalizeEntityStem(String value) {
        if (value == null || value.isBlank()) return "";
        String[] rawTokens = value.trim().split("[^A-Za-z0-9]+");
        List<String> tokens = new ArrayList<>();
        for (String t : rawTokens) {
            if (!t.isBlank()) {
                tokens.add(t.toLowerCase(Locale.ROOT));
            }
        }
        while (tokens.size() > 1 && ORG_ENTITY_SUFFIXES.contains(tokens.get(tokens.size() - 1))) {
            tokens.remove(tokens.size() - 1);
        }
        return String.join("", tokens);
    }

    private static boolean isAuthoritativeSemanticRelation(GraphRelation rel, double minConfidence) {
        if (rel == null || rel.type() == null || rel.type().isBlank()) return false;
        if (isHeuristicCodeCall(rel)) return false;
        if (!Double.isFinite(rel.confidence()) || rel.confidence() < minConfidence) return false;
        String upper = rel.type().trim().toUpperCase(Locale.ROOT);
        if (upper.startsWith("NOT_")) return false;
        String key = PredicateNames.key(rel.type());
        return !STRUCTURAL_CONTAINER_RELATIONS.contains(key);
    }

    private static boolean isContainerEntity(UnifiedGraph graph, String entityId) {
        GraphEntity entity = graph.entity(entityId).orElse(null);
        if (entity == null || entity.type() == null) return false;
        return STRUCTURAL_CONTAINER_ENTITY_TYPES.contains(entity.type().trim().toUpperCase(Locale.ROOT));
    }
}
