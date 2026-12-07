/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.graph.reasoning.local;

import ai.kompile.graph.reasoning.fol.Fact;
import ai.kompile.graph.reasoning.fol.FactStore;
import ai.kompile.graph.reasoning.fol.InMemoryInferredFactStore;
import ai.kompile.graph.reasoning.fol.InferredFact;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine.DatalogRule;
import ai.kompile.graph.reasoning.fol.materialization.ForwardChainingMaterializer;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlRlReasoner;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlRlResult;
import ai.kompile.graph.reasoning.mebn.type.owl.TableMemberOntologyBridge;
import ai.kompile.graph.reasoning.model.FuzzyTypeMembership;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.tms.JustificationIndex;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Infra-free analogue of {@code KbGroundingService.FactSheetKbState} for local (no-Spring) use.
 *
 * <p>Holds the grounding stores that make verify/query/explain return meaningful results
 * after a graph is loaded:</p>
 * <ul>
 *   <li>{@link #factStore()} — observed facts projected from graph entities and relations
 *       (mirrors {@code GraphToFactStoreProjector.project()}).</li>
 *   <li>{@link #inferredFactStore()} — MAP-derived inferred facts. Populated at load time
 *       when the graph contains a {@value DatalogRulesBundle#ARTIFACT_KEY} artifact with
 *       bundled Datalog rules (bounded synchronous materialization). Also populated by
 *       inference handlers after a PSL MAP solve.</li>
 *   <li>{@link #justificationIndex()} — derivation lineage built after a MAP solve;
 *       {@code null} until the first PSL inference run completes.</li>
 * </ul>
 *
 * <h3>Rule-bundle materialization</h3>
 * <p>If the loaded {@link UnifiedGraph} carries a {@value DatalogRulesBundle#ARTIFACT_KEY}
 * artifact (a JSON array of Datalog rules produced by
 * {@link DatalogRulesBundle#toJson(List)}), this class runs bounded synchronous Datalog
 * materialization via {@link RecursiveQueryEngine} and stores the derived facts into the
 * inferred fact store. Failures are logged at WARN and reported by {@link #rulesActivation()};
 * {@code open()} still permits observed-only queries.</p>
 */
public final class LocalKbState {

    private static final Logger log = LoggerFactory.getLogger(LocalKbState.class);

    private final FactStore factStore;
    private InMemoryInferredFactStore inferredFactStore;
    private Map<String, Object> rulesActivation = Map.of("status", "ABSENT");
    /** Null until the first MAP solve runs and builds the index via {@link JustificationIndex#build}. */
    private volatile JustificationIndex justificationIndex;
    /** Declared ontology resolved from the graph's {@code ontology.ttl} artifact, or {@code null}. */
    private volatile OwlOntology ontology;

    private LocalKbState(FactStore factStore,
                         InMemoryInferredFactStore inferredFactStore) {
        this.factStore = factStore;
        this.inferredFactStore = inferredFactStore;
        this.justificationIndex = null;
        this.ontology = null;
    }

    public FactStore factStore() { return factStore; }
    public InMemoryInferredFactStore inferredFactStore() { return inferredFactStore; }
    public Map<String, Object> rulesActivation() { return rulesActivation; }
    public OwlOntology ontology() { return ontology; }

    /**
     * The current justification index, or {@code null} if no MAP solve has been run yet.
     * Set by inference handlers after a successful PSL MAP inference.
     */
    public JustificationIndex justificationIndex() { return justificationIndex; }

    /**
     * Called by inference handlers after a MAP solve to install the fresh index.
     * Subsequent verify/explain queries will use it.
     */
    public void setJustificationIndex(JustificationIndex index) {
        this.justificationIndex = index;
    }

    /**
     * Create a fresh {@link LocalKbState} for {@code graph}, pre-populated with observed facts
     * projected from the graph's entities (unary type atoms) and relations (binary predicate atoms).
     *
     * <p>This is the same projection logic as {@code GraphToFactStoreProjector} on the server side,
     * reproduced here without Spring or the live store. Unlike the crisp training projection
     * {@link UnifiedGraph#facts()}, this consumer preserves stored weights/confidence and provenance
     * on {@code predicate(source, target)} and {@code Type(id)} atoms.</p>
     *
     * <p>If the graph carries a {@value DatalogRulesBundle#ARTIFACT_KEY} artifact, bounded
     * synchronous Datalog materialization is also run and derived facts are placed in the
     * inferred fact store. Materialization failures are explicitly reported in the activation inventory.</p>
     */
    public static LocalKbState primeFromGraph(UnifiedGraph graph) {
        FactStore fs = new FactStore();
        InMemoryInferredFactStore ifs = new InMemoryInferredFactStore();

        LocalKbState state = new LocalKbState(fs, ifs);
        state.reprimeFromGraph(graph);
        return state;
    }

    /**
     * Re-project facts from a (possibly mutated) graph, clearing the observed fact store first.
     * Clears prior inferred facts and lineage too: an old inference epoch must never support a
     * claim after its premises have been removed.
     *
     * <p>Also re-runs bounded Datalog materialization from any bundled rules so that derived
     * facts remain consistent with the updated observed fact base.</p>
     */
    public void reprimeFromGraph(UnifiedGraph graph) {
        factStore.clear();
        inferredFactStore = new InMemoryInferredFactStore();
        justificationIndex = null;
        for (var relation : graph.relations()) {
            String type = relation.type();
            boolean negative = type.startsWith("NOT_") && type.length() > 4;
            String atom = (negative ? type.substring(4) : type)
                    + "(" + relation.sourceId() + ", " + relation.targetId() + ")";
            double value = bounded(Math.min(relation.weight(), relation.confidence()));
            Instant timestamp = relation.timestamp() == null ? Instant.now() : relation.timestamp();
            if (negative) {
                inferredFactStore.store(new InferredFact("~" + atom, value, value,
                        List.of("graph-relation:" + relation.id()), List.of(), "local:projection", 0, timestamp));
            } else {
                factStore.assertFact(new Fact(atom, value, relation.id(), timestamp, true));
            }
        }
        Instant now = Instant.now();
        for (var entity : graph.entities()) {
            double entityStrength = bounded(Math.min(entity.weight(), entity.confidence()));
            Set<String> crispLower = new LinkedHashSet<>();
            for (String type : entity.typeMemberships()) {
                factStore.assertFact(new Fact(type + "(" + entity.id() + ")",
                        entityStrength, entity.id(), now, true));
                crispLower.add(type.toLowerCase(Locale.ROOT));
            }
            for (FuzzyTypeMembership fuzzy : entity.fuzzyTypeMemberships()) {
                if (fuzzy.type() == null || fuzzy.type().isBlank() || fuzzy.degree() <= 0.0) continue;
                if (crispLower.contains(fuzzy.type().toLowerCase(Locale.ROOT))) continue;
                double degree = bounded(fuzzy.degree());
                String atom = fuzzy.type() + "(" + entity.id() + ")";
                factStore.assertFact(new Fact(atom, degree, "fuzzy:" + entity.id(), now, false));
                inferredFactStore.store(new InferredFact(atom, degree, degree,
                        List.of("fuzzy-type:" + entity.id()), List.of(), "local:fuzzy-type", 0, now));
            }
        }
        ontology = TableMemberOntologyBridge.declaredOntology(graph).orElse(null);
        if (ontology != null) {
            materializeOwlEntailments(graph, ontology, inferredFactStore, now);
        }
        rulesActivation = materializeBundledRules(graph, factStore, inferredFactStore);
    }

    private static void materializeOwlEntailments(UnifiedGraph graph,
                                                  OwlOntology ontology,
                                                  InMemoryInferredFactStore ifs,
                                                  Instant now) {
        try {
            OwlRlResult owlResult = new OwlRlReasoner().reason(graph, ontology);
            long version = 0L;
            for (Map.Entry<String, String> entry : owlResult.inferredTypes().entrySet()) {
                String entityId = entry.getKey();
                String inferredType = entry.getValue();
                if (inferredType == null || inferredType.isBlank()) continue;
                String atom = inferredType + "(" + entityId + ")";
                if (ifs.latest(atom).isEmpty()) {
                    ifs.store(new InferredFact(atom, 1.0, 1.0,
                            List.of("owl-rl:entity:" + entityId),
                            List.of("OWL_RL/DEDUCTIVE"),
                            "local:owl-rl", version++, now));
                }
            }
            for (Map.Entry<String, List<String>> entry : owlResult.inferredTypeCandidates().entrySet()) {
                String entityId = entry.getKey();
                for (String inferredType : entry.getValue()) {
                    if (inferredType == null || inferredType.isBlank()) continue;
                    String atom = inferredType + "(" + entityId + ")";
                    if (ifs.latest(atom).isEmpty()) {
                        ifs.store(new InferredFact(atom, 1.0, 1.0,
                                List.of("owl-rl:entity:" + entityId),
                                List.of("OWL_RL/DEDUCTIVE"),
                                "local:owl-rl", version++, now));
                    }
                }
            }
            for (Map.Entry<String, Map<String, Double>> entry : owlResult.inferredFuzzyTypes().entrySet()) {
                String entityId = entry.getKey();
                for (Map.Entry<String, Double> typeDeg : entry.getValue().entrySet()) {
                    double deg = bounded(typeDeg.getValue());
                    if (deg <= 0.0) continue;
                    String atom = typeDeg.getKey() + "(" + entityId + ")";
                    if (ifs.latest(atom).map(InferredFact::confidence).orElse(0.0) < deg) {
                        ifs.store(new InferredFact(atom, deg, deg,
                                List.of("owl-rl:fuzzy:" + entityId),
                                List.of("OWL_RL/FUZZY"),
                                "local:owl-rl", version++, now));
                    }
                }
            }
            for (GraphRelation rel : owlResult.inferredRelations()) {
                String atom = rel.type() + "(" + rel.sourceId() + ", " + rel.targetId() + ")";
                double val = bounded(Math.min(rel.weight(), rel.confidence()));
                if (ifs.latest(atom).map(InferredFact::confidence).orElse(0.0) < val) {
                    ifs.store(new InferredFact(atom, val, val,
                            List.of("owl-rl:relation:" + rel.id()),
                            List.of("OWL_RL/DEDUCTIVE"),
                            "local:owl-rl", version++, now));
                }
            }
        } catch (Exception e) {
            log.warn("LocalKbState: OWL RL materialization failed (continuing with observed KB): {}",
                    e.getMessage());
        }
    }

    private static double bounded(double value) {
        return Double.isFinite(value) ? Math.max(0.0, Math.min(1.0, value)) : 0.0;
    }

    /**
     * Run bounded synchronous Datalog materialization if the graph carries a
     * {@value DatalogRulesBundle#ARTIFACT_KEY} artifact. Uses {@link ForwardChainingMaterializer}
     * with Viterbi soft-truth propagation so fuzzy and graded observed facts flow through rules.
     */
    private static Map<String, Object> materializeBundledRules(UnifiedGraph graph,
                                                FactStore fs,
                                                InMemoryInferredFactStore ifs) {
        byte[] rulesBytes = graph.artifact(DatalogRulesBundle.ARTIFACT_KEY);
        if (rulesBytes == null) return Map.of("status", "ABSENT");

        try {
            List<DatalogRule> rules = DatalogRulesBundle.fromJsonStrict(new String(rulesBytes, StandardCharsets.UTF_8));
            ForwardChainingMaterializer materializer = new ForwardChainingMaterializer(
                    RecursiveQueryEngine.DEFAULT_MAX_ROUNDS,
                    RecursiveQueryEngine.DEFAULT_MAX_DERIVED_FACTS);
            ForwardChainingMaterializer.MaterializationResult result =
                    materializer.materializeSoft(fs, rules, ifs);

            log.debug("LocalKbState: materialized {} derived facts from {} bundled rules",
                    result.derivedFactCount(), rules.size());
            return Map.of("status", "ACTIVE", "ruleCount", rules.size(),
                    "derivedFactCount", result.derivedFactCount(),
                    "complete", result.reachedFixpoint(),
                    "terminationReason", result.terminationReason(),
                    "semantics", "Viterbi soft-truth Datalog; positive observed facts propagate");
        } catch (Exception e) {
            log.warn("LocalKbState: Datalog materialization failed (falling back to observed-only): {}",
                    e.getMessage());
            return Map.of("status", "INVALID", "reason", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }
}
