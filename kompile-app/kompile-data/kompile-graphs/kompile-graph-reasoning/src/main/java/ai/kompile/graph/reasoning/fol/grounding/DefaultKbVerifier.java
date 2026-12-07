/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.graph.reasoning.fol.grounding;

import ai.kompile.graph.reasoning.fol.Fact;
import ai.kompile.graph.reasoning.fol.FactStore;
import ai.kompile.graph.reasoning.fol.InferredFact;
import ai.kompile.graph.reasoning.fol.InferredFactStore;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlClass;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.query.PredicateNames;
import ai.kompile.graph.reasoning.tms.ContradictionDetector;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Default infra-free implementation of {@link KbVerifier}.
 *
 * <p>Atom lookups are O(1) against the materialized {@link InferredFactStore} and the
 * directly-observed {@link FactStore}; only the E5 functional-conflict check, which runs for
 * functional predicates alone, scans both stores. No MAP re-inference is triggered here; targeted
 * inference escalation belongs in the Spring-side {@code KbGroundingService} layer.</p>
 *
 * <h3>Lookup order</h3>
 * <ol>
 *   <li>{@link InferredFactStore#latest(String)} for {@code atomKey} — if present and
 *       {@code confidence ≥ threshold} → {@link VerifyResult.Status#SUPPORTED}.</li>
 *   <li>{@link InferredFactStore#latest(String)} for {@code "~" + atomKey} (negated form) — if
 *       present with high confidence → {@link VerifyResult.Status#REFUTED}.</li>
 *   <li>{@link FactStore#factFor(String)} for {@code atomKey} — directly observed hard facts
 *       are treated as SUPPORTED (confidence = the fact's value).</li>
 *   <li>E5: if status would be UNKNOWN and the predicate is functional (a default or configured
 *       functional predicate, in any spelling), scan {@link InferredFactStore#allLatest()} and
 *       {@link FactStore} for a competing high-confidence fact {@code p(sameSubject, differentObject)}
 *       → REFUTED with basis description. {@code p} matches in any spelling
 *       ({@code HEADQUARTERED_IN} competes with {@code headquarteredIn}); a respelling of the claim
 *       itself does not compete, and negated claims and facts never do.</li>
 *   <li>Otherwise → {@link VerifyResult.Status#UNKNOWN}.</li>
 * </ol>
 *
 * <p>E4 counter-evidence: for SUPPORTED results, any negated-atom entry or functional
 * competitor found in the stores is attached as {@link VerifyResult#counterEvidence()} without
 * changing the verdict, so callers can expose tension to users.</p>
 *
 * <p>This class is immutable and thread-safe provided the supplied stores are only
 * mutated before construction or under external synchronization.</p>
 */
public final class DefaultKbVerifier implements KbVerifier {

    /**
     * Minimum confidence of a competing fact required to trigger E5 functional-conflict
     * refutation. Default: 0.7.
     */
    public static final double DEFAULT_FUNCTIONAL_CONFLICT_THRESHOLD = 0.7;

    private final InferredFactStore inferredFactStore;
    private final FactStore factStore;
    private final double threshold;
    private final Set<String> functionalPredicates;
    private final double functionalConflictThreshold;

    /**
     * E9: optional rule normal forms for why-not / near-miss explanation.
     * When non-null and non-empty, a {@link WhyNotExplainer} is run on UNKNOWN verdicts
     * to produce {@link VerifyResult#nearMissSuggestions()}.
     */
    private final List<WhyNotExplainer.RuleNf> whyNotRules;
    private final OwlOntology ontology;
    private final Map<String, Set<String>> disjointClassMap;
    private final Map<String, Set<String>> subclassMap;

    // ── Constructors (all chain through the full 6-arg canonical form) ───────────

    /**
     * Create a verifier backed by the given stores, using the default confidence threshold
     * and the default functional-predicate set from {@link ContradictionDetector#defaultFunctionalPredicates()}.
     *
     * @param inferredFactStore the materialized inference result store (must not be null)
     * @param factStore         the directly-observed fact store (must not be null)
     */
    public DefaultKbVerifier(InferredFactStore inferredFactStore, FactStore factStore) {
        this(inferredFactStore, factStore, DEFAULT_THRESHOLD,
                ContradictionDetector.defaultFunctionalPredicates(),
                DEFAULT_FUNCTIONAL_CONFLICT_THRESHOLD, null);
    }

    /**
     * Create a verifier with a custom confidence threshold. Uses the default functional-predicate
     * set from {@link ContradictionDetector#defaultFunctionalPredicates()}.
     *
     * @param inferredFactStore the materialized inference result store (must not be null)
     * @param factStore         the directly-observed fact store (must not be null)
     * @param threshold         minimum confidence in [0, 1] to report SUPPORTED
     */
    public DefaultKbVerifier(InferredFactStore inferredFactStore, FactStore factStore, double threshold) {
        this(inferredFactStore, factStore, threshold,
                ContradictionDetector.defaultFunctionalPredicates(),
                DEFAULT_FUNCTIONAL_CONFLICT_THRESHOLD, null);
    }

    /**
     * Full constructor: custom threshold, custom functional-predicate set, and custom
     * functional-conflict threshold for E5 refutation.
     *
     * @param inferredFactStore             the materialized inference result store
     * @param factStore                     the directly-observed fact store
     * @param threshold                     minimum confidence to report SUPPORTED
     * @param functionalPredicates          single-valued predicates (E5), added to the defaults; any spelling
     * @param functionalConflictThreshold   min confidence of a competing fact to trigger refutation
     */
    public DefaultKbVerifier(InferredFactStore inferredFactStore, FactStore factStore,
                              double threshold, Set<String> functionalPredicates,
                              double functionalConflictThreshold) {
        this(inferredFactStore, factStore, threshold, functionalPredicates,
                functionalConflictThreshold, null);
    }

    /**
     * E9-enabled constructor: adds optional rule normal forms for why-not near-miss explanation.
     * On UNKNOWN verdicts, {@link WhyNotExplainer} is run (bounded by default knobs) and the
     * completing-fact suggestions are attached to {@link VerifyResult#nearMissSuggestions()}.
     *
     * @param inferredFactStore             the materialized inference result store
     * @param factStore                     the directly-observed fact store
     * @param threshold                     minimum confidence to report SUPPORTED
     * @param functionalPredicates          single-valued predicates (E5), added to the defaults; any spelling
     * @param functionalConflictThreshold   min confidence of a competing fact to trigger refutation
     * @param whyNotRules                   rule normal forms for E9 near-miss; null or empty disables E9
     */
    public DefaultKbVerifier(InferredFactStore inferredFactStore, FactStore factStore,
                              double threshold, Set<String> functionalPredicates,
                              double functionalConflictThreshold,
                              List<WhyNotExplainer.RuleNf> whyNotRules) {
        this(inferredFactStore, factStore, threshold, functionalPredicates,
                functionalConflictThreshold, whyNotRules, null);
    }

    /**
     * Full ontology-aware constructor: harvests functional properties, class subsumption
     * ({@code subClassOf}/{@code equivalentClass}), and class disjointness ({@code disjointWith})
     * from {@code ontology} when non-null.
     */
    public DefaultKbVerifier(InferredFactStore inferredFactStore, FactStore factStore,
                              double threshold, Set<String> functionalPredicates,
                              double functionalConflictThreshold,
                              List<WhyNotExplainer.RuleNf> whyNotRules,
                              OwlOntology ontology) {
        this.inferredFactStore = Objects.requireNonNull(inferredFactStore, "inferredFactStore must not be null");
        this.factStore = Objects.requireNonNull(factStore, "factStore must not be null");
        if (threshold < 0.0 || threshold > 1.0) {
            throw new IllegalArgumentException("threshold must be in [0,1], got: " + threshold);
        }
        if (functionalConflictThreshold < 0.0 || functionalConflictThreshold > 1.0) {
            throw new IllegalArgumentException(
                    "functionalConflictThreshold must be in [0,1], got: " + functionalConflictThreshold);
        }
        this.threshold = threshold;
        Set<String> effectiveFunctional = new LinkedHashSet<>();
        if (functionalPredicates == null || functionalPredicates.isEmpty()) {
            effectiveFunctional.addAll(ContradictionDetector.defaultFunctionalPredicates());
        } else {
            effectiveFunctional.addAll(functionalPredicates);
        }
        if (ontology != null) {
            effectiveFunctional.addAll(ContradictionDetector.functionalPredicates(ontology));
        }
        this.functionalPredicates = Set.copyOf(effectiveFunctional);
        this.functionalConflictThreshold = functionalConflictThreshold;
        this.whyNotRules = (whyNotRules == null || whyNotRules.isEmpty()) ? null : whyNotRules;
        this.ontology = ontology;
        this.disjointClassMap = (ontology == null) ? Map.of() : ContradictionDetector.disjointClassKeys(ontology);
        this.subclassMap = (ontology == null) ? Map.of() : buildSubclassMap(ontology);
    }

    /** Return a new verifier sharing these stores and thresholds, augmented with {@code ontology}. */
    public DefaultKbVerifier withOntology(OwlOntology ontology) {
        return new DefaultKbVerifier(inferredFactStore, factStore, threshold,
                functionalPredicates, functionalConflictThreshold, whyNotRules, ontology);
    }

    @Override
    public VerifyResult verify(String atomKey) {
        Objects.requireNonNull(atomKey, "atomKey must not be null");
        String trimmed = atomKey.trim();

        // Step 1: Check InferredFactStore for the positive atom
        Optional<InferredFact> inferredOpt = inferredFactStore.latest(trimmed);
        if (inferredOpt.isPresent()) {
            InferredFact inferred = inferredOpt.get();
            double confidence = inferred.confidence();
            if (confidence >= threshold) {
                // Build evidence: supporting fact keys + supporting rule ids
                List<String> evidence = buildEvidence(inferred);
                // E4: look for counter-evidence (negated atom or functional competitors)
                List<String> counterEvidence = findCounterEvidence(trimmed);
                String basis = counterEvidence.isEmpty() ? null : describeBasis(trimmed, counterEvidence);
                return VerifyResult.supported(confidence, evidence, counterEvidence, basis);
            }
            // confidence below threshold — not strongly supported; continue checking for refutation
        }

        // Step 2: Check for the negated atom in InferredFactStore (~atomKey)
        String negatedKey = buildNegatedKey(trimmed);
        Optional<InferredFact> negatedOpt = inferredFactStore.latest(negatedKey);
        if (negatedOpt.isPresent()) {
            InferredFact negated = negatedOpt.get();
            double negConfidence = negated.confidence();
            if (negConfidence >= threshold) {
                List<String> evidence = buildEvidence(negated);
                List<String> counterEvidence = List.of(negatedKey);
                return VerifyResult.refuted(negConfidence, evidence, counterEvidence, "negated-atom");
            }
        }

        // Step 3: Check FactStore for a directly observed fact
        var factOpt = factStore.factFor(trimmed);
        if (factOpt.isPresent()) {
            var fact = factOpt.get();
            double factValue = fact.value();
            if (fact.hard() && factValue >= threshold) {
                // Hard-observed fact is authoritative
                List<String> evidence = List.of("observed:" + fact.sourceId());
                // E4: still look for counter-evidence
                List<String> counterEvidence = findCounterEvidence(trimmed);
                String basis = counterEvidence.isEmpty() ? null : describeBasis(trimmed, counterEvidence);
                return VerifyResult.supported(factValue, evidence, counterEvidence, basis);
            }
            if (fact.hard() && factValue <= (1.0 - threshold)) {
                // Hard-observed fact with near-0 value: the atom is refuted
                List<String> evidence = List.of("observed-false:" + fact.sourceId());
                List<String> counterEvidence = List.of(trimmed + " (value=" + factValue + ")");
                return VerifyResult.refuted(1.0 - factValue, evidence, counterEvidence, "hard-false-fact");
            }
        }

        // Step 3.5: Ontology subsumption support for unary type atoms (SubType(x) entails SuperType(x))
        if (!subclassMap.isEmpty()) {
            SubsumptionMatch match = findSubsumptionSupport(trimmed);
            if (match != null) {
                List<String> evidence = List.of(match.subAtomKey, "owl:subClassOf:" + match.subAtomKey + "->" + trimmed);
                List<String> counterEvidence = findCounterEvidence(trimmed);
                String basis = counterEvidence.isEmpty() ? null : describeBasis(trimmed, counterEvidence);
                return VerifyResult.supported(match.confidence, evidence, counterEvidence, basis);
            }
        }

        // Step 4: E5 — functional-constraint refutation for UNKNOWN atoms
        FunctionalConflict fc = findFunctionalConflict(trimmed);
        if (fc != null) {
            List<String> counterEvidence = List.of(fc.competingAtom);
            String basis = "functional-conflict: " + fc.competingAtom
                    + " @" + String.format(Locale.ROOT, "%.2f", fc.confidence);
            return VerifyResult.refuted(fc.confidence, List.of(), counterEvidence, basis);
        }

        // Step 4.5: OWL disjoint-class refutation for unary type atoms
        if (!disjointClassMap.isEmpty()) {
            FunctionalConflict disjoint = findDisjointTypeConflict(trimmed);
            if (disjoint != null) {
                List<String> counterEvidence = List.of(disjoint.competingAtom);
                String basis = "owl-disjoint-type: " + disjoint.competingAtom
                        + " @" + String.format(Locale.ROOT, "%.2f", disjoint.confidence);
                return VerifyResult.refuted(disjoint.confidence, List.of(), counterEvidence, basis);
            }
        }

        // Step 5: Not derivable from current KB state.
        // E9: run WhyNotExplainer if rules are available to find near-miss derivations.
        if (whyNotRules != null) {
            WhyNotExplainer explainer = new WhyNotExplainer(whyNotRules, inferredFactStore, factStore);
            WhyNotExplainer.WhyNotReport report = explainer.explain(trimmed);
            if (!report.suggestions().isEmpty()) {
                return VerifyResult.unknownWithSuggestions(report.suggestions());
            }
        }
        return VerifyResult.unknown();
    }

    // ─── E4: counter-evidence for SUPPORTED results ──────────────────────────────

    /**
     * Collect counter-evidence for an atom that passed the SUPPORTED test: look for a negated
     * form in the inferred store and any functional competitors in both stores.
     */
    private List<String> findCounterEvidence(String atomKey) {
        List<String> result = new ArrayList<>();

        // (a) Negated atom in the inferred store
        String negKey = buildNegatedKey(atomKey);
        inferredFactStore.latest(negKey).ifPresent(neg -> {
            if (neg.confidence() >= threshold) {
                result.add(negKey + " (confidence=" + String.format(Locale.ROOT, "%.2f", neg.confidence()) + ")");
            }
        });

        // (b) A functional competitor (only if the predicate is functional)
        FunctionalConflict fc = findFunctionalConflict(atomKey);
        if (fc != null) {
            result.add(fc.competingAtom + " @" + String.format(Locale.ROOT, "%.2f", fc.confidence));
        }

        // (c) An OWL disjoint-class competitor for unary type atoms
        if (!disjointClassMap.isEmpty()) {
            FunctionalConflict disjoint = findDisjointTypeConflict(atomKey);
            if (disjoint != null) {
                result.add("owl-disjoint:" + disjoint.competingAtom
                        + " @" + String.format(Locale.ROOT, "%.2f", disjoint.confidence));
            }
        }

        return result;
    }

    /** Produce a short basis string describing the counter-evidence source. */
    private static String describeBasis(String atomKey, List<String> counterEvidence) {
        if (counterEvidence.isEmpty()) return null;
        String first = counterEvidence.get(0);
        // Distinguish between negated-atom, disjoint-type, and functional-conflict
        String negKey = buildNegatedKey(atomKey);
        if (first.startsWith(negKey)) return "negated-atom";
        if (first.startsWith("owl-disjoint:")) return "owl-disjoint-type";
        return "functional-conflict";
    }

    // ─── E5: functional-conflict refutation ──────────────────────────────────────

    /**
     * Scan both the inferred store and the fact store for the strongest high-confidence fact that
     * {@linkplain #competes competes} with {@code atomKey} under a functional predicate.
     *
     * @return a {@link FunctionalConflict} describing the winner, or null if the predicate is not
     *         functional, the claim is negated or has no subject, or nothing competes
     */
    private FunctionalConflict findFunctionalConflict(String atomKey) {
        ContradictionDetector.ParsedAtom claim = ContradictionDetector.ParsedAtom.parse(atomKey);
        if (claim.negated() || claim.args().isEmpty()
                || !ContradictionDetector.isFunctionalPredicate(claim.predicate(), functionalPredicates)) {
            return null;
        }
        FunctionalConflict best = null;

        // Scan inferred store
        for (InferredFact candidate : inferredFactStore.allLatest()) {
            if (candidate.confidence() < functionalConflictThreshold) continue;
            if (!competes(claim, candidate.atomKey())) continue;
            if (best == null || candidate.confidence() > best.confidence) {
                best = new FunctionalConflict(candidate.atomKey(), candidate.confidence());
            }
        }

        // Scan fact store
        for (Fact candidate : factStore.allFacts()) {
            if (!candidate.hard() || candidate.value() < functionalConflictThreshold) continue;
            if (!competes(claim, candidate.atomKey())) continue;
            if (best == null || candidate.value() > best.confidence) {
                best = new FunctionalConflict(candidate.atomKey(), candidate.value());
            }
        }

        return best;
    }

    /**
     * Whether {@code candidateKey} gives the claim's functional predicate another value: a positive
     * atom of the same predicate in any spelling ({@code HEADQUARTERED_IN} for
     * {@code headquarteredIn}), about the same subject, over different arguments. Arguments compare
     * ignoring case, so a respelling of the claim itself never competes.
     */
    private static boolean competes(ContradictionDetector.ParsedAtom claim, String candidateKey) {
        String subject = claim.args().get(0);
        // Most stored facts are about other subjects: rule those out before the full parse.
        String candidateSubject = firstArg(candidateKey);
        if (candidateSubject != null && !candidateSubject.equalsIgnoreCase(subject)) return false;
        ContradictionDetector.ParsedAtom candidate = ContradictionDetector.ParsedAtom.parse(candidateKey);
        return !candidate.negated()
                && !candidate.args().isEmpty()
                && candidate.args().get(0).equalsIgnoreCase(subject)
                && candidate.predicateKey().equals(claim.predicateKey())
                && !sameArgsIgnoringCase(candidate.args(), claim.args());
    }

    // ─── Helpers ────────────────────────────────────────────────────────────────

    /**
     * Build the evidence list from an {@link InferredFact}: supporting fact keys first,
     * then activated rule display strings.
     */
    private static List<String> buildEvidence(InferredFact fact) {
        List<String> evidence = new ArrayList<>(
                fact.supportingFactKeys().size() + fact.supportingRuleIds().size());
        evidence.addAll(fact.supportingFactKeys());
        evidence.addAll(fact.supportingRuleIds());
        return evidence;
    }

    /**
     * Build the negated atom key: strips a leading {@code "~"} if already negated
     * (double-negation = positive), otherwise prepends {@code "~"}.
     */
    static String buildNegatedKey(String atomKey) {
        if (atomKey.startsWith("~")) {
            return atomKey.substring(1).trim();
        }
        return "~" + atomKey;
    }

    /**
     * First argument of an atom key, trimmed, read without a full parse; null when it cannot be
     * read that cheaply (no argument list, or a blank first argument).
     */
    private static String firstArg(String atomKey) {
        if (atomKey == null) return null;
        int lp = atomKey.indexOf('(');
        int rp = atomKey.lastIndexOf(')');
        if (lp < 0 || rp <= lp) return null;
        int comma = atomKey.indexOf(',', lp + 1);
        int end = (comma >= 0 && comma < rp) ? comma : rp;
        String arg = atomKey.substring(lp + 1, end).trim();
        return arg.isEmpty() ? null : arg;
    }

    private static boolean sameArgsIgnoringCase(List<String> left, List<String> right) {
        if (left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) {
            if (!left.get(i).equalsIgnoreCase(right.get(i))) return false;
        }
        return true;
    }

    // ─── Ontology subsumption & disjointness helpers ─────────────────────────────

    private SubsumptionMatch findSubsumptionSupport(String atomKey) {
        ContradictionDetector.ParsedAtom claim = ContradictionDetector.ParsedAtom.parse(atomKey);
        if (claim.negated() || claim.args().size() != 1) return null;
        String claimTypeKey = resolveOntologyClassKey(claim, subclassMap);
        if (claimTypeKey == null) return null;
        Set<String> validSubtypes = subclassMap.getOrDefault(claimTypeKey, Set.of());
        if (validSubtypes.isEmpty()) return null;
        String subject = claim.args().get(0);
        SubsumptionMatch best = null;

        for (InferredFact candidate : inferredFactStore.allLatest()) {
            if (candidate.confidence() < threshold) continue;
            if (matchesUnarySubtype(candidate.atomKey(), subject, validSubtypes)) {
                if (best == null || candidate.confidence() > best.confidence) {
                    best = new SubsumptionMatch(candidate.atomKey(), candidate.confidence());
                }
            }
        }
        for (Fact candidate : factStore.allFacts()) {
            if (candidate.value() < threshold) continue;
            if (matchesUnarySubtype(candidate.atomKey(), subject, validSubtypes)) {
                if (best == null || candidate.value() > best.confidence) {
                    best = new SubsumptionMatch(candidate.atomKey(), candidate.value());
                }
            }
        }
        return best;
    }

    private FunctionalConflict findDisjointTypeConflict(String atomKey) {
        ContradictionDetector.ParsedAtom claim = ContradictionDetector.ParsedAtom.parse(atomKey);
        if (claim.negated() || claim.args().size() != 1) return null;
        String claimTypeKey = resolveOntologyClassKey(claim, disjointClassMap);
        if (claimTypeKey == null) return null;
        Set<String> disjointTypes = disjointClassMap.getOrDefault(claimTypeKey, Set.of());
        if (disjointTypes.isEmpty()) return null;
        String subject = claim.args().get(0);
        FunctionalConflict best = null;

        for (InferredFact candidate : inferredFactStore.allLatest()) {
            if (candidate.confidence() < functionalConflictThreshold) continue;
            if (matchesUnarySubtype(candidate.atomKey(), subject, disjointTypes)) {
                if (best == null || candidate.confidence() > best.confidence) {
                    best = new FunctionalConflict(candidate.atomKey(), candidate.confidence());
                }
            }
        }
        for (Fact candidate : factStore.allFacts()) {
            if (candidate.value() < functionalConflictThreshold) continue;
            if (matchesUnarySubtype(candidate.atomKey(), subject, disjointTypes)) {
                if (best == null || candidate.value() > best.confidence) {
                    best = new FunctionalConflict(candidate.atomKey(), candidate.value());
                }
            }
        }
        return best;
    }

    private static boolean matchesUnarySubtype(String candidateKey, String subject, Set<String> targetTypeKeys) {
        String candidateSubject = firstArg(candidateKey);
        if (candidateSubject == null || !candidateSubject.equalsIgnoreCase(subject)) return false;
        ContradictionDetector.ParsedAtom candidate = ContradictionDetector.ParsedAtom.parse(candidateKey);
        if (candidate.negated() || candidate.args().size() != 1) return false;
        if (!candidate.args().get(0).equalsIgnoreCase(subject)) return false;
        if (targetTypeKeys.contains(candidate.predicateKey())) return true;
        String canonical = candidate.predicate();
        if (canonical != null && canonical.startsWith("TYPE_") && canonical.length() > 5) {
            return targetTypeKeys.contains(PredicateNames.key(canonical.substring(5)));
        }
        return false;
    }

    private static String resolveOntologyClassKey(ContradictionDetector.ParsedAtom claim,
                                                  Map<String, Set<String>> classMap) {
        if (classMap.containsKey(claim.predicateKey())) return claim.predicateKey();
        String canonical = claim.predicate();
        if (canonical != null && canonical.startsWith("TYPE_") && canonical.length() > 5) {
            String stripped = PredicateNames.key(canonical.substring(5));
            if (classMap.containsKey(stripped)) return stripped;
        }
        return null;
    }

    private static Map<String, Set<String>> buildSubclassMap(OwlOntology ontology) {
        Map<String, Set<String>> directChildren = new HashMap<>();
        for (OwlClass cls : ontology.classes().values()) {
            String name = cls.localName();
            if (name == null || name.isBlank()) continue;
            String childKey = PredicateNames.key(name);
            for (String parentIri : cls.subClassOfIris()) {
                OwlClass parent = ontology.classes().get(parentIri);
                String parentName = parent != null ? parent.localName() : OwlClass.of(parentIri).build().localName();
                if (parentName != null && !parentName.isBlank()) {
                    directChildren.computeIfAbsent(PredicateNames.key(parentName), k -> new LinkedHashSet<>())
                            .add(childKey);
                }
            }
            for (String eqIri : cls.equivalentClassIris()) {
                OwlClass eq = ontology.classes().get(eqIri);
                String eqName = eq != null ? eq.localName() : OwlClass.of(eqIri).build().localName();
                if (eqName != null && !eqName.isBlank()) {
                    String eqKey = PredicateNames.key(eqName);
                    directChildren.computeIfAbsent(childKey, k -> new LinkedHashSet<>()).add(eqKey);
                    directChildren.computeIfAbsent(eqKey, k -> new LinkedHashSet<>()).add(childKey);
                }
            }
        }
        Map<String, Set<String>> transitive = new HashMap<>();
        for (String parentKey : directChildren.keySet()) {
            Set<String> descendants = new LinkedHashSet<>();
            ArrayDeque<String> queue = new ArrayDeque<>(directChildren.getOrDefault(parentKey, Set.of()));
            while (!queue.isEmpty()) {
                String cur = queue.poll();
                if (!cur.equals(parentKey) && descendants.add(cur)) {
                    queue.addAll(directChildren.getOrDefault(cur, Set.of()));
                }
            }
            if (!descendants.isEmpty()) {
                transitive.put(parentKey, Set.copyOf(descendants));
            }
        }
        return transitive;
    }

    // ─── Inner types ─────────────────────────────────────────────────────────────

    /** Describes a detected functional competitor. */
    private record FunctionalConflict(String competingAtom, double confidence) {}

    /** Describes an ontology-subsumed unary type match. */
    private record SubsumptionMatch(String subAtomKey, double confidence) {}
}
