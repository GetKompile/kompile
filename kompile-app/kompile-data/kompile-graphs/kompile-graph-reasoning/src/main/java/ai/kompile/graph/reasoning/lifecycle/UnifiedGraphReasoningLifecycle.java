/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.graph.reasoning.lifecycle;

import ai.kompile.graph.reasoning.community.GraphCommunitySummary;
import ai.kompile.graph.reasoning.hybrid.HybridReasoner;
import ai.kompile.graph.reasoning.learning.HybridConsensusTrainer;
import ai.kompile.graph.reasoning.learning.MebnWeightLearner;
import ai.kompile.graph.reasoning.learning.MebnWeightSerializer;
import ai.kompile.graph.reasoning.learning.PslWeightLearningService;
import ai.kompile.graph.reasoning.mebn.MTheory;
import ai.kompile.graph.reasoning.mebn.RelationalMTheoryArtifactCodec;
import ai.kompile.graph.reasoning.mebn.RelationalMTheoryBuilder;
import ai.kompile.graph.reasoning.mebn.RelationalMTheoryBuilder.RelationDescriptor;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlClass;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlObjectProperty;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.mebn.type.owl.TableMemberOntologyBridge;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.confidence.Opinion;
import ai.kompile.graph.reasoning.psl.GraphPslProgramBuilder;
import ai.kompile.graph.reasoning.psl.GraphPslWeightsArtifactCodec;
import ai.kompile.graph.reasoning.psl.PslProgram;
import ai.kompile.graph.reasoning.psl.PslProgramArtifactCodec;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Store-agnostic final FOL/PSL/MEBN learning for a portable {@link UnifiedGraph}.
 *
 * <p>This is the folder-local counterpart to the managed fact-sheet hydration adapter. It uses the
 * same graph-reasoning library primitives, learns PSL and MEBN against one hybrid consensus, and
 * stores the resulting program, theory, and weights inside the {@code .kgraph} archive. No Spring,
 * database, fact-sheet service, or long-lived process is required.</p>
 */
public final class UnifiedGraphReasoningLifecycle {

    public static final String FOL_PSL_PROGRAM_ARTIFACT = "reasoning/fol-psl-program.bin";
    public static final String FOL_PSL_PROGRAM_JSON_ARTIFACT = PslProgramArtifactCodec.ARTIFACT;
    public static final String PSL_WEIGHTS_ARTIFACT = "reasoning/psl-weights.json";
    public static final String MEBN_THEORY_ARTIFACT = "reasoning/mebn-theory.bin";
    public static final String MEBN_THEORY_JSON_ARTIFACT = "reasoning/mebn-theory.v1.json";
    public static final String MEBN_STRENGTHS_ARTIFACT = "reasoning/mebn-strengths.json";
    public static final String CONSENSUS_TARGETS_ARTIFACT = "reasoning/consensus-targets.bin";
    /** Portable training-target snapshot, including the producing builder's entity alias map. */
    public static final String CONSENSUS_TARGETS_JSON_ARTIFACT = ConsensusTargetsArtifactCodec.ARTIFACT_NAME;
    /** Weight map holding each learned PSL rule weight, keyed like {@link #PSL_WEIGHTS_ARTIFACT}. */
    public static final String PSL_WEIGHT_MAP = "pslWeights";
    /** Weight map holding each learned MEBN strength, keyed like {@link #MEBN_STRENGTHS_ARTIFACT}. */
    public static final String MEBN_STRENGTH_MAP = "mebnStrengths";
    /**
     * Weight map holding structural entity salience (centrality/hybrid consensus state) decoupled
     * from fact truth so downstream reasoners do not conflate peripheral centrality with falsity.
     */
    public static final String ENTITY_SALIENCE_WEIGHT_MAP = "entitySalience";
    /**
     * Weight map holding centrality-free calibrated relation truth confidence: preserves direct
     * observed relation strength as a floor while allowing positive consensus support to reinforce.
     */
    public static final String RELATION_TRUTH_WEIGHT_MAP = "relationTruthConfidence";
    /** Portable Louvain community summary artifact for GraphRAG-style global sensemaking. */
    public static final String COMMUNITIES_ARTIFACT = GraphCommunitySummary.ARTIFACT;
    /**
     * Graph meta flag set when the topology changed after the last learning pass, so the learned
     * opinions, posteriors and weights no longer describe it. {@link #learn} clears it.
     */
    public static final String REASONING_STALE_META = "learning.reasoningStale";
    /**
     * Artifact holding the reasoning traces recorded against the graph. Traces are a record of past
     * questions, not learned state: {@link #learn} never writes them, and a graph change does not
     * make them stale.
     */
    public static final String TRACES_ARTIFACT = "reasoning/traces.json";

    private UnifiedGraphReasoningLifecycle() {
    }

    /**
     * Whether artifact {@code name} is learned state that a graph change leaves describing the old
     * graph: everything under {@code reasoning/} except {@link #TRACES_ARTIFACT} and structural
     * {@link GraphCommunitySummary#ARTIFACT}.
     */
    public static boolean isLearnedArtifact(String name) {
        return name != null && name.startsWith("reasoning/")
                && !TRACES_ARTIFACT.equals(name)
                && !GraphCommunitySummary.ARTIFACT.equals(name);
    }

    /** Whether weight map {@code name} is one {@link #learn} writes. */
    public static boolean isLearnedWeightMap(String name) {
        return PSL_WEIGHT_MAP.equals(name) || MEBN_STRENGTH_MAP.equals(name)
                || ENTITY_SALIENCE_WEIGHT_MAP.equals(name)
                || RELATION_TRUTH_WEIGHT_MAP.equals(name);
    }

    /**
     * Whether the graph carries learned reasoning state: a {@linkplain #isLearnedArtifact learned
     * artifact}, an entity or relation opinion, or a {@linkplain #isLearnedWeightMap learned weight
     * map}. Recorded traces and other weight maps do not count.
     */
    public static boolean hasLearnedState(UnifiedGraph graph) {
        Objects.requireNonNull(graph, "graph");
        return graph.artifacts().keySet().stream().anyMatch(UnifiedGraphReasoningLifecycle::isLearnedArtifact)
                || !graph.entityOpinions().isEmpty()
                || !graph.relationOpinions().isEmpty()
                || graph.weightMaps().keySet().stream().anyMatch(UnifiedGraphReasoningLifecycle::isLearnedWeightMap);
    }

    /** Learning effort for one final corpus-wide graph pass. */
    public record Config(boolean enabled,
                         int pslSteps,
                         int mebnEpochs,
                         int consensusRounds,
                         double consensusWeight,
                         int maxRelationTypes) {
        public Config {
            pslSteps = Math.max(1, pslSteps);
            mebnEpochs = Math.max(1, mebnEpochs);
            consensusRounds = Math.max(1, consensusRounds);
            consensusWeight = clamp01(consensusWeight);
            maxRelationTypes = Math.max(1, maxRelationTypes);
        }

        public static Config defaults() {
            return new Config(true, 1, 1, 1, 0.35, 25);
        }
    }

    /** Compact lifecycle result suitable for crawl status and metadata surfaces. */
    public record Summary(boolean enabled,
                          boolean folPslLearned,
                          boolean mebnLearned,
                          int pslRuleCount,
                          int mebnFragmentCount,
                          int observedTargetCount,
                          int modelsTrained,
                          int consensusRounds) {
        public static Summary disabled() {
            return new Summary(false, false, false, 0, 0, 0, 0, 0);
        }
    }

    /**
     * Learn all portable reasoning models against the complete graph and persist them in the graph.
     */
    public static Summary learn(UnifiedGraph graph, Config config) {
        Objects.requireNonNull(graph, "graph");
        Config effective = config == null ? Config.defaults() : config;
        if (!effective.enabled() || graph.isEmpty() || graph.relations().isEmpty()) {
            return Summary.disabled();
        }

        // Hybrid/MEBN groundings still use comma-delimited raw IDs. Reject ambiguity before
        // any training or artifact/opinion publication; JSON snapshots do not repair those keys.
        validateConsensusIdentifiers(graph);
        GraphPslProgramBuilder pslBuilder = new GraphPslProgramBuilder();
        PslProgram pslProgram = applyLearnedPslWeights(graph, pslBuilder.build(graph));
        MTheory mTheory = buildMTheory(graph, effective.maxRelationTypes());
        String priorMebnStrengths = graph.artifactText(MEBN_STRENGTHS_ARTIFACT);
        if (priorMebnStrengths != null && !priorMebnStrengths.isBlank()) {
            MebnWeightSerializer.applyStrengths(mTheory, priorMebnStrengths);
        }

        Map<String, Double> observed = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : pslBuilder.entityIdToConstant().entrySet()) {
            GraphEntity entity = graph.entity(entry.getKey()).orElse(null);
            if (entity != null) {
                observed.put(GraphPslProgramBuilder.STATE + "(" + entry.getValue() + ")",
                        clamp01(entity.confidence()));
            }
        }

        Map<String, Double> relationTruths = relationTruths(graph);
        if (!relationTruths.isEmpty() && mTheory.getMFrags().size() > 1) {
            // Learning needs observed graph truths, not Bayesian posteriors. Running exact inference
            // merely to discover which relation types the bounded MTheory retained makes folder-local
            // enrichment exponential in the generated SSBN. Filter the known graph facts against the
            // theory's resident variable names instead; buildMTheory already guarantees that retained
            // relation groundings are valid for those variables.
            Set<String> modeledRelations = new LinkedHashSet<>();
            mTheory.getMFrags().forEach(fragment -> fragment.getResidentNodes().forEach(
                    variable -> modeledRelations.add(variable.getName())));
            for (Map.Entry<String, Double> truth : relationTruths.entrySet()) {
                int argumentsStart = truth.getKey().indexOf('(');
                String relationName = argumentsStart > 0
                        ? truth.getKey().substring(0, argumentsStart)
                        : truth.getKey();
                if (modeledRelations.contains(relationName)) {
                    observed.put(truth.getKey(), truth.getValue());
                }
            }
        }

        boolean trainMebn = observed.keySet().stream()
                .anyMatch(key -> !key.startsWith(GraphPslProgramBuilder.STATE + "("));
        HybridConsensusTrainer.Plan plan = new HybridConsensusTrainer.Plan(
                new PslWeightLearningService(), effective.pslSteps(),
                trainMebn, trainMebn ? new MebnWeightLearner() : null,
                trainMebn ? mTheory : null, trainMebn ? graph : null,
                effective.mebnEpochs(),
                false, null, null,
                new HybridReasoner(), effective.consensusWeight(), effective.consensusRounds(),
                pslBuilder.constantToEntityId(), null);
        HybridConsensusTrainer.Result learned = HybridConsensusTrainer.train(
                graph, pslProgram, observed, plan);

        // Portable execution is additive: unsupported/oversized programs publish an explicit
        // diagnostic instead of aborting legacy learning or retaining an older executable program.
        String portablePslProgram = PslProgramArtifactCodec.encodeForStorage(learned.trainedProgram());
        String pslWeights = PslWeightLearningService.weightsToJson(learned.trainedProgram().rules());
        String portablePslWeights = GraphPslWeightsArtifactCodec.toJson(learned.trainedProgram());
        String mebnStrengths = MebnWeightSerializer.strengthsToJson(mTheory);
        String consensusTargetsJson = ConsensusTargetsArtifactCodec.encode(
                learned.consensusTargets(), pslBuilder.constantToEntityId());
        graph.putModel(FOL_PSL_PROGRAM_ARTIFACT, learned.trainedProgram());
        graph.putArtifactText(FOL_PSL_PROGRAM_JSON_ARTIFACT, portablePslProgram);
        graph.putArtifactText(PSL_WEIGHTS_ARTIFACT, pslWeights);
        graph.putArtifactText(GraphPslWeightsArtifactCodec.ARTIFACT, portablePslWeights);
        graph.putArtifactText(PSL_RULE_LEGEND_ARTIFACT, pslRuleLegend(graph));
        graph.putArtifactText(MEBN_THEORY_JSON_ARTIFACT,
                RelationalMTheoryArtifactCodec.toJson(mTheory));
        graph.putArtifactText(MEBN_STRENGTHS_ARTIFACT, mebnStrengths);
        graph.putModel(CONSENSUS_TARGETS_ARTIFACT,
                new LinkedHashMap<>(learned.consensusTargets()));
        // Additive portable snapshot: these are training targets, not new posteriors or facts.
        graph.putArtifactText(CONSENSUS_TARGETS_JSON_ARTIFACT, consensusTargetsJson);
        // The same weights as named maps, so readers that walk weightMaps() (graph queries, asset
        // summaries, exports) see them without parsing the JSON artifacts.
        graph.putWeightMap(PSL_WEIGHT_MAP, PslWeightLearningService.parseWeights(pslWeights));
        graph.putWeightMap(MEBN_STRENGTH_MAP, MebnWeightSerializer.parseStrengths(mebnStrengths));
        // Project entity-state posteriors onto Subjective-Logic opinions so downstream consumers
        // (opinions, facts_by_tier, graph_reasoning_query) see trained beliefs without re-deriving
        // them from consensusTargets. Maps PSL constants back to entity ids via the builder.
        int opinionsProjected = 0;
        LinkedHashSet<String> projectedEntityIds = new LinkedHashSet<>();
        Map<String, Double> entitySalience = new LinkedHashMap<>();
        for (Map.Entry<String, Double> target : learned.consensusTargets().entrySet()) {
            String key = target.getKey();
            if (!key.startsWith(GraphPslProgramBuilder.STATE + "(") || !key.endsWith(")")) {
                continue;
            }
            String constant = key.substring(
                    GraphPslProgramBuilder.STATE.length() + 1, key.length() - 1);
            String entityId = pslBuilder.constantToEntityId().get(constant);
            if (entityId != null && graph.entity(entityId).isPresent()) {
                double salience = clamp01(target.getValue());
                entitySalience.put(entityId, salience);
                graph.putEntityOpinion(entityId,
                        Opinion.fromSoftTruth(salience));
                projectedEntityIds.add(entityId);
                opinionsProjected++;
            }
        }
        if (!entitySalience.isEmpty()) {
            graph.putWeightMap(ENTITY_SALIENCE_WEIGHT_MAP, entitySalience);
        }
        graph.meta("reasoningLearning.entityOpinionsProjected", opinionsProjected);
        // Keep IDs structured: entity identifiers are opaque and may contain commas. The graph
        // archive preserves JSON arrays losslessly; a legacy comma-delimited string remains only a
        // reader compatibility concern in the CLI audit guard.
        graph.meta("reasoningLearning.projectedEntityIds", List.copyOf(projectedEntityIds));
        // Relations get the same projection. Consensus targets exist only for the relation types the
        // bounded MTheory modeled, so relations of other types keep no opinion and readers fall back
        // to their direct evidence. Decoupled relationTruthConfidence preserves observed relation
        // strength so peripheral entities are never penalized by low structural centrality.
        int relationOpinionsProjected = 0;
        Map<String, Double> relationTruthConfidence = new LinkedHashMap<>();
        for (GraphRelation relation : graph.relations()) {
            double observedStrength = clamp01(relation.strength());
            Double truth = learned.consensusTargets().get(
                    relationTargetKey(relation.type(), relation.sourceId(), relation.targetId()));
            if (truth != null) {
                double consensusTruth = clamp01(truth);
                graph.putRelationOpinion(relation.id(), Opinion.fromSoftTruth(consensusTruth));
                relationTruthConfidence.put(relation.id(),
                        observedStrength > 0.0 ? Math.max(observedStrength, consensusTruth) : consensusTruth);
                relationOpinionsProjected++;
            } else if (observedStrength > 0.0) {
                relationTruthConfidence.put(relation.id(), observedStrength);
            }
        }
        if (!relationTruthConfidence.isEmpty()) {
            graph.putWeightMap(RELATION_TRUTH_WEIGHT_MAP, relationTruthConfidence);
        }
        GraphCommunitySummary.computeAndAttach(graph);
        graph.meta("reasoningLearning.relationOpinionsProjected", relationOpinionsProjected);
        graph.meta("reasoningLearning.status", "COMPLETED")
                .meta("reasoningLearning.folPsl", true)
                .meta("reasoningLearning.mebn", learned.mebnTrained())
                .meta("reasoningLearning.pslRules", learned.trainedProgram().rules().size())
                .meta("reasoningLearning.mebnFragments", mTheory.getMFrags().size())
                .meta("reasoningLearning.observedTargets", observed.size())
                .meta("reasoningLearning.modelsTrained", learned.modelsTrained())
                .meta("reasoningLearning.consensusRounds", learned.rounds())
                .meta(REASONING_STALE_META, false);

        return new Summary(true, !learned.trainedProgram().rules().isEmpty(),
                learned.mebnTrained(), learned.trainedProgram().rules().size(),
                mTheory.getMFrags().size(), observed.size(), learned.modelsTrained(),
                learned.rounds());
    }

    /** Apply portable learned PSL weights to a freshly grounded graph program. */
    public static PslProgram applyLearnedPslWeights(UnifiedGraph graph, PslProgram program) {
        Objects.requireNonNull(graph, "graph");
        Objects.requireNonNull(program, "program");
        return GraphPslWeightsArtifactCodec.apply(graph, program);
    }

    /** Reconstruct the learned portable MEBN theory, if one was stored with the graph. */
    public static MTheory learnedMTheory(UnifiedGraph graph) {
        Objects.requireNonNull(graph, "graph");
        String theoryJson = graph.artifactText(MEBN_THEORY_JSON_ARTIFACT);
        if (theoryJson != null && !theoryJson.isBlank()) {
            return RelationalMTheoryArtifactCodec.fromJson(theoryJson);
        }
        String strengths = graph.artifactText(MEBN_STRENGTHS_ARTIFACT);
        if (strengths == null || strengths.isBlank()) {
            return null;
        }
        MTheory theory = buildMTheory(graph, Config.defaults().maxRelationTypes());
        MebnWeightSerializer.applyStrengths(theory, strengths);
        return theory;
    }

    /** Build a deterministic typed relational MTheory directly from a store-agnostic graph. */
    public static MTheory buildMTheory(UnifiedGraph graph, int maxRelationTypes) {
        Objects.requireNonNull(graph, "graph");
        Map<String, RelationAccumulator> grouped = new LinkedHashMap<>();
        List<GraphRelation> relations = new ArrayList<>(graph.relations());
        relations.sort(Comparator.comparing(GraphRelation::type)
                .thenComparing(GraphRelation::sourceId)
                .thenComparing(GraphRelation::targetId));
        for (GraphRelation relation : relations) {
            String relationName = sanitizeIdentifier(relation.type(), "relation");
            if (!grouped.containsKey(relationName) && grouped.size() >= Math.max(1, maxRelationTypes)) {
                continue;
            }
            GraphEntity source = graph.entity(relation.sourceId()).orElse(null);
            GraphEntity target = graph.entity(relation.targetId()).orElse(null);
            if (source == null || target == null) {
                continue;
            }
            // Confidence alone, as in relationTruths: producers set weight equal to it.
            grouped.computeIfAbsent(relationName, ignored -> new RelationAccumulator())
                    .add(source, target, clamp01(relation.confidence()));
        }

        OwlOntology ontology = TableMemberOntologyBridge.declaredOntology(graph).orElse(null);
        Map<String, OwlObjectProperty> propsBySanitized = new LinkedHashMap<>();
        if (ontology != null) {
            for (OwlObjectProperty prop : ontology.objectProperties().values()) {
                propsBySanitized.putIfAbsent(
                        sanitizeIdentifier(prop.localName(), "relation").toUpperCase(Locale.ROOT), prop);
            }
        }

        List<RelationDescriptor> descriptors = new ArrayList<>();
        for (Map.Entry<String, RelationAccumulator> entry : grouped.entrySet()) {
            RelationAccumulator accumulator = entry.getValue();
            OwlObjectProperty declaredProp = propsBySanitized.get(entry.getKey().toUpperCase(Locale.ROOT));
            String declaredDomain = declaredProp != null && declaredProp.domainClassIri() != null
                    ? sanitizeIdentifier(OwlClass.of(declaredProp.domainClassIri()).build().localName(), "ENTITY")
                            .toUpperCase(Locale.ROOT)
                    : null;
            String declaredRange = declaredProp != null && declaredProp.rangeClassIri() != null
                    ? sanitizeIdentifier(OwlClass.of(declaredProp.rangeClassIri()).build().localName(), "ENTITY")
                            .toUpperCase(Locale.ROOT)
                    : null;
            String sourceType = (declaredDomain != null && !accumulator.sourceIds(declaredDomain).isEmpty())
                    ? declaredDomain
                    : accumulator.dominantSourceType();
            String targetType = (declaredRange != null && !accumulator.targetIds(declaredRange).isEmpty())
                    ? declaredRange
                    : accumulator.dominantTargetType();
            descriptors.add(new RelationDescriptor(entry.getKey(), sourceType, targetType,
                    accumulator.meanWeight(), accumulator.sourceIds(sourceType),
                    accumulator.targetIds(targetType)));
        }
        return RelationalMTheoryBuilder.build(
                "portable-" + sanitizeIdentifier(graph.graphId(), "graph"), descriptors);
    }

    /**
     * The observed truth of each stored relation is its recorded confidence. Weight is not
     * multiplied in: producers set it equal to the confidence, so the product would train on c².
     */
    private static Map<String, Double> relationTruths(UnifiedGraph graph) {
        Map<String, Double> truths = new LinkedHashMap<>();
        for (GraphRelation relation : graph.relations()) {
            String key = relationTargetKey(relation.type(), relation.sourceId(), relation.targetId());
            truths.merge(key, clamp01(relation.confidence()), Math::max);
        }
        return truths;
    }

    /**
     * Key under which {@link #CONSENSUS_TARGETS_ARTIFACT} stores the learned truth of a stored
     * relation. Readers build it from the relation they matched, not from a caller's spelling of
     * the predicate, so a lookup finds the target however the question was phrased.
     */
    public static String relationTargetKey(String relationType, String sourceId, String targetId) {
        if (!isConsensusArgument(sourceId) || !isConsensusArgument(targetId)) {
            throw new IllegalArgumentException("Consensus grounding requires nonempty entity IDs without "
                    + "commas, parentheses, control characters or surrounding whitespace; use stable safe IDs");
        }
        return sanitizeIdentifier(relationType, "relation") + "(" + sourceId + "," + targetId + ")";
    }

    /** Whether an ID can round-trip through the current hybrid/MEBN grounding syntax. */
    public static boolean isConsensusArgument(String id) {
        return id != null && !id.isBlank() && id.equals(id.strip())
                && id.indexOf(',') < 0 && id.indexOf('(') < 0 && id.indexOf(')') < 0
                && id.chars().noneMatch(Character::isISOControl);
    }

    private static void validateConsensusIdentifiers(UnifiedGraph graph) {
        for (GraphEntity entity : graph.entities()) {
            if (!isConsensusArgument(entity.id())) {
                throw new IllegalArgumentException("Unsafe consensus entity ID: use stable safe IDs before learning");
            }
        }
        Map<String, String> predicateTypes = new LinkedHashMap<>();
        for (GraphRelation relation : graph.relations()) {
            relationTargetKey(relation.type(), relation.sourceId(), relation.targetId());
            String predicate = sanitizeIdentifier(relation.type(), "relation");
            String previous = predicateTypes.putIfAbsent(predicate, relation.type());
            if (previous != null && !previous.equals(relation.type())) {
                throw new IllegalArgumentException("Consensus relation types normalize to the same predicate: "
                        + previous + " and " + relation.type());
            }
        }
    }

    private static String sanitizeIdentifier(String raw, String fallback) {
        String value = raw == null ? "" : raw.trim();
        StringBuilder sanitized = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            sanitized.append(Character.isLetterOrDigit(c) || c == '_' ? c : '_');
        }
        String result = sanitized.toString().replaceAll("_+", "_");
        if (result.isBlank()) {
            result = fallback;
        }
        if (!Character.isLetter(result.charAt(0)) && result.charAt(0) != '_') {
            result = fallback + "_" + result;
        }
        return result;
    }

    /** Artifact holding a plain-text interpretation guide for the generic PSL rule names. */
    public static final String PSL_RULE_LEGEND_ARTIFACT = "reasoning/psl-rule-legend.txt";

    /**
     * Human-readable legend for {@link #PSL_WEIGHTS_ARTIFACT}: explains the structural predicate
     * vocabulary and lists which relation types of this graph were folded into Link vs Conflict.
     * The PSL program itself is deliberately structure-level (all relations share the
     * State/Link/Conflict atoms) so weights transfer across graphs; the legend preserves the
     * per-graph typing without changing the program.
     */
    private static String pslRuleLegend(UnifiedGraph graph) {
        Set<String> linkTypes = new TreeSet<>();
        Set<String> conflictTypes = new TreeSet<>();
        for (GraphRelation relation : graph.relations()) {
            if (GraphPslProgramBuilder.isIdentitySeparationType(relation.type())) {
                continue;
            }
            if (GraphPslProgramBuilder.isConflictType(relation.type())) {
                conflictTypes.add(relation.type());
            } else {
                linkTypes.add(relation.type());
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("PSL rule legend (rule keys in reasoning/psl-weights.json)\n");
        sb.append("========================================================\n");
        sb.append("State(N)       : latent truth of entity N (learning target).\n");
        sb.append("Link(X, Y)     : observed positive relation X->Y (min(weight, confidence)).\n");
        sb.append("Conflict(X, Y) : observed contradictory relation X->Y (penalizes State).\n");
        sb.append("Prior(N)       : structural prior from entity confidence + out-degree.\n");
        sb.append("Rule suffix ^2 : hinge-loss weight of the rule; higher = trusted more.\n\n");
        sb.append("Relation types folded into Link   : ").append(linkTypes).append("\n");
        sb.append("Relation types folded into Conflict: ").append(conflictTypes).append("\n");
        return sb.toString();
    }

    private static double clamp01(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static final class RelationAccumulator {
        private final Map<String, Integer> sourceTypeCounts = new LinkedHashMap<>();
        private final Map<String, Integer> targetTypeCounts = new LinkedHashMap<>();
        private final Map<String, Set<String>> sourceIds = new LinkedHashMap<>();
        private final Map<String, Set<String>> targetIds = new LinkedHashMap<>();
        private double weightSum;
        private int count;

        private void add(GraphEntity source, GraphEntity target, double weight) {
            String sourceType = sanitizeIdentifier(source.type(), "ENTITY").toUpperCase(Locale.ROOT);
            String targetType = sanitizeIdentifier(target.type(), "ENTITY").toUpperCase(Locale.ROOT);
            sourceTypeCounts.merge(sourceType, 1, Integer::sum);
            targetTypeCounts.merge(targetType, 1, Integer::sum);
            sourceIds.computeIfAbsent(sourceType, ignored -> new LinkedHashSet<>()).add(source.id());
            targetIds.computeIfAbsent(targetType, ignored -> new LinkedHashSet<>()).add(target.id());
            for (String membership : source.typeMemberships()) {
                String normalized = sanitizeIdentifier(membership, "ENTITY").toUpperCase(Locale.ROOT);
                sourceIds.computeIfAbsent(normalized, ignored -> new LinkedHashSet<>()).add(source.id());
            }
            for (String membership : target.typeMemberships()) {
                String normalized = sanitizeIdentifier(membership, "ENTITY").toUpperCase(Locale.ROOT);
                targetIds.computeIfAbsent(normalized, ignored -> new LinkedHashSet<>()).add(target.id());
            }
            weightSum += weight;
            count++;
        }

        private String dominantSourceType() {
            return dominant(sourceTypeCounts);
        }

        private String dominantTargetType() {
            return dominant(targetTypeCounts);
        }

        private Set<String> sourceIds(String type) {
            return sourceIds.getOrDefault(type, Set.of());
        }

        private Set<String> targetIds(String type) {
            return targetIds.getOrDefault(type, Set.of());
        }

        private double meanWeight() {
            return count == 0 ? 0.5 : clamp01(weightSum / count);
        }

        private static String dominant(Map<String, Integer> counts) {
            return counts.entrySet().stream()
                    .max(Map.Entry.<String, Integer>comparingByValue()
                            .thenComparing(Map.Entry::getKey))
                    .map(Map.Entry::getKey)
                    .orElse("ENTITY");
        }
    }
}
