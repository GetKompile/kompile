/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.graph.reasoning.mebn.logic;

import ai.kompile.graph.reasoning.model.AllenRelation;
import ai.kompile.graph.reasoning.model.TemporalInterval;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Factory and implementations for first-order logical constraints used in MEBN
 * context nodes.
 *
 * <p>Provides a fluent API for building constraints:</p>
 * <pre>
 * // Edge exists between two bound entities
 * Constraints.edgeExists("x", "y")
 *
 * // Entity has a specific type
 * Constraints.hasType("x", "ENTITY")
 *
 * // Conjunction: both must hold
 * Constraints.and(
 *     Constraints.edgeExists("x", "y"),
 *     Constraints.hasType("x", "ENTITY")
 * )
 *
 * // Universal: for all entities of type, constraint holds
 * Constraints.forAll("z", "Event", Constraints.edgeExists("x", "z"))
 *
 * // Implication: if A then B
 * Constraints.implies(
 *     Constraints.edgeExists("x", "y"),
 *     Constraints.weightAbove("x", "y", 0.5)
 * )
 * </pre>
 */
public final class Constraints {

    private Constraints() {}

    // ═══════════════════════════════════════════════════════════════════════════
    // ATOMIC PREDICATES
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Check that an entity exists in the KG.
     */
    public static LogicalConstraint entityExists(String varName) {
        return new AtomicConstraint("entityExists(" + varName + ")",
                Set.of(varName),
                (kb, bindings) -> kb.entityExists(bindings.get(varName)));
    }

    /**
     * Check that a directed edge exists between two entities.
     */
    public static LogicalConstraint edgeExists(String sourceVar, String targetVar) {
        return new AtomicConstraint("edgeExists(" + sourceVar + ", " + targetVar + ")",
                Set.of(sourceVar, targetVar),
                (kb, bindings) -> kb.edgeExists(bindings.get(sourceVar), bindings.get(targetVar)));
    }

    /**
     * Check that an edge of a specific type exists.
     */
    public static LogicalConstraint edgeOfType(String sourceVar, String targetVar, String edgeType) {
        return new AtomicConstraint(
                "edgeOfType(" + sourceVar + ", " + targetVar + ", " + edgeType + ")",
                Set.of(sourceVar, targetVar),
                (kb, bindings) -> kb.edgeExistsOfType(
                        bindings.get(sourceVar), bindings.get(targetVar), edgeType));
    }

    /**
     * Check that an entity is of a specific type.
     */
    public static LogicalConstraint hasType(String varName, String typeName) {
        return new AtomicConstraint("hasType(" + varName + ", " + typeName + ")",
                Set.of(varName),
                (kb, bindings) -> {
                    String entityId = bindings.get(varName);
                    if (entityId == null) return false;
                    if (kb.getEntitiesOfType(typeName).contains(entityId)) return true;
                    Optional<String> type = kb.getEntityType(entityId);
                    return type.isPresent() && type.get().equalsIgnoreCase(typeName);
                },
                (kb, bindings) -> {
                    String entityId = bindings.get(varName);
                    if (entityId == null) return 0.0;
                    return clamp01(kb.getEntityTypeDegree(entityId, typeName));
                });
    }

    /**
     * Check that an entity has a crisp or fuzzy membership in {@code typeName} of at least
     * {@code minDegree} (in {@code [0.0, 1.0]}). {@link LogicalConstraint#evaluateDegree}
     * returns the entity's actual membership degree in {@code typeName}.
     */
    public static LogicalConstraint hasFuzzyType(String varName, String typeName, double minDegree) {
        double threshold = clamp01(minDegree);
        return new AtomicConstraint("hasFuzzyType(" + varName + ", " + typeName + " >= " + threshold + ")",
                Set.of(varName),
                (kb, bindings) -> {
                    String entityId = bindings.get(varName);
                    if (entityId == null) return false;
                    return kb.getEntityTypeDegree(entityId, typeName) >= threshold;
                },
                (kb, bindings) -> {
                    String entityId = bindings.get(varName);
                    if (entityId == null) return 0.0;
                    return clamp01(kb.getEntityTypeDegree(entityId, typeName));
                });
    }

    /**
     * Check that a metadata field equals a specific value.
     */
    public static LogicalConstraint metadataEquals(String varName, String key, String value) {
        return new AtomicConstraint(
                "metadata(" + varName + ", " + key + ") = " + value,
                Set.of(varName),
                (kb, bindings) -> {
                    Optional<String> val = kb.getMetadata(bindings.get(varName), key);
                    return val.isPresent() && val.get().equals(value);
                });
    }

    /**
     * Check that a metadata field is present on an entity.
     */
    public static LogicalConstraint metadataExists(String varName, String key) {
        return new AtomicConstraint(
                "metadataExists(" + varName + ", " + key + ")",
                Set.of(varName),
                (kb, bindings) -> kb.getMetadata(bindings.get(varName), key).isPresent());
    }

    /**
     * Check that the edge weight between two entities is above a threshold.
     */
    public static LogicalConstraint weightAbove(String sourceVar, String targetVar, double threshold) {
        return new AtomicConstraint(
                "weight(" + sourceVar + ", " + targetVar + ") > " + threshold,
                Set.of(sourceVar, targetVar),
                (kb, bindings) -> {
                    Optional<Double> w = kb.getEdgeWeight(
                            bindings.get(sourceVar), bindings.get(targetVar));
                    return w.isPresent() && w.get() > threshold;
                });
    }

    /**
     * Check that two entities are different (inequality).
     */
    public static LogicalConstraint notEqual(String var1, String var2) {
        return new AtomicConstraint("(" + var1 + " != " + var2 + ")",
                Set.of(var1, var2),
                (kb, bindings) -> !bindings.get(var1).equals(bindings.get(var2)));
    }

    /**
     * Check that two entities share a specific property value.
     */
    public static LogicalConstraint shareProperty(String var1, String var2, String propertyKey) {
        return new AtomicConstraint(
                "shareProperty(" + var1 + ", " + var2 + ", " + propertyKey + ")",
                Set.of(var1, var2),
                (kb, bindings) -> kb.shareProperty(
                        bindings.get(var1), bindings.get(var2), propertyKey));
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // LOGICAL CONNECTIVES
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Logical conjunction: all sub-constraints must hold.
     */
    public static LogicalConstraint and(LogicalConstraint... constraints) {
        return new ConnectiveConstraint("AND", List.of(constraints), true);
    }

    /**
     * Logical disjunction: at least one sub-constraint must hold.
     */
    public static LogicalConstraint or(LogicalConstraint... constraints) {
        return new ConnectiveConstraint("OR", List.of(constraints), false);
    }

    /**
     * Logical negation.
     */
    public static LogicalConstraint not(LogicalConstraint constraint) {
        return new LogicalConstraint() {
            @Override
            public boolean evaluate(KnowledgeBase kb, Map<String, String> bindings) {
                return !constraint.evaluate(kb, bindings);
            }

            @Override
            public double evaluateDegree(KnowledgeBase kb, Map<String, String> bindings) {
                return clamp01(1.0 - constraint.evaluateDegree(kb, bindings));
            }

            @Override
            public Set<String> getFreeVariables() {
                return constraint.getFreeVariables();
            }

            @Override
            public String describe() {
                return "NOT(" + constraint.describe() + ")";
            }
        };
    }

    /**
     * Logical implication: if antecedent then consequent.
     * Equivalent to OR(NOT(antecedent), consequent).
     */
    public static LogicalConstraint implies(LogicalConstraint antecedent,
                                             LogicalConstraint consequent) {
        return new LogicalConstraint() {
            @Override
            public boolean evaluate(KnowledgeBase kb, Map<String, String> bindings) {
                return !antecedent.evaluate(kb, bindings) || consequent.evaluate(kb, bindings);
            }

            @Override
            public double evaluateDegree(KnowledgeBase kb, Map<String, String> bindings) {
                double ante = clamp01(antecedent.evaluateDegree(kb, bindings));
                double cons = clamp01(consequent.evaluateDegree(kb, bindings));
                return clamp01(1.0 - ante + cons);
            }

            @Override
            public Set<String> getFreeVariables() {
                Set<String> vars = new HashSet<>(antecedent.getFreeVariables());
                vars.addAll(consequent.getFreeVariables());
                return vars;
            }

            @Override
            public String describe() {
                return "(" + antecedent.describe() + " => " + consequent.describe() + ")";
            }
        };
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // QUANTIFIERS
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Universal quantifier: for all entities of the given type, the constraint holds.
     *
     * @param boundVar   variable name to bind to each entity
     * @param entityType entity type name to iterate over
     * @param body       constraint to evaluate for each binding
     */
    public static LogicalConstraint forAll(String boundVar, String entityType,
                                            LogicalConstraint body) {
        return new QuantifiedConstraint("FORALL", boundVar, entityType, body, true);
    }

    /**
     * Existential quantifier: there exists an entity of the given type
     * for which the constraint holds.
     */
    public static LogicalConstraint exists(String boundVar, String entityType,
                                            LogicalConstraint body) {
        return new QuantifiedConstraint("EXISTS", boundVar, entityType, body, false);
    }

    /**
     * Constant TRUE constraint (always satisfied).
     */
    public static LogicalConstraint alwaysTrue() {
        return new AtomicConstraint("TRUE", Set.of(), (kb, bindings) -> true);
    }

    /**
     * Constant FALSE constraint (never satisfied).
     *
     * <p>Used by the OWL 2 RL reasoner (Phase O2) as the consequent of consistency-checking
     * rules such as {@code cax-dw} (disjoint-class). When a grounding satisfies the antecedent
     * and the consequent is {@code falsehood()}, the {@link ai.kompile.graph.reasoning.fol.FolRule}
     * is violated and the OWL reasoner records an {@link ai.kompile.graph.reasoning.mebn.type.owl.OwlInconsistency}.
     * </p>
     *
     * <p>This is an additive factory method; it does not modify any existing constraint behaviour.</p>
     *
     * @return a {@link LogicalConstraint} that always evaluates to {@code false}
     */
    public static LogicalConstraint falsehood() {
        return new AtomicConstraint("FALSE", Set.of(), (kb, bindings) -> false);
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // TEMPORAL PREDICATES (Phase T2)
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * True when the entity bound to {@code xVar} has a {@link ai.kompile.graph.reasoning.model.GraphEntity#timestamp()}
     * that is strictly before the timestamp of the entity bound to {@code yVar}.
     *
     * <p>Resolution rules (mirrors the spec's section 5a precedence filter):
     * <ul>
     *   <li>Both timestamped → {@code x.timestamp.isBefore(y.timestamp)}.</li>
     *   <li>Either timestamp absent → returns {@code false} (cannot establish precedence).</li>
     * </ul>
     *
     * @param xVar variable name for the (candidate) earlier entity
     * @param yVar variable name for the (candidate) later entity
     * @return a {@link LogicalConstraint} that is true iff {@code x} temporally precedes {@code y}
     */
    public static LogicalConstraint precedes(String xVar, String yVar) {
        return new AtomicConstraint(
                "precedes(" + xVar + ", " + yVar + ")",
                Set.of(xVar, yVar),
                (kb, bindings) -> {
                    Optional<Instant> tx = kb.getTimestamp(bindings.get(xVar));
                    Optional<Instant> ty = kb.getTimestamp(bindings.get(yVar));
                    if (tx.isEmpty() || ty.isEmpty()) return false;
                    return tx.get().isBefore(ty.get());
                });
    }

    /**
     * True when the absolute duration between the timestamps of the entities bound to
     * {@code xVar} and {@code yVar} is at most {@code window}.
     *
     * <p>If either entity has no timestamp the constraint returns {@code false}.</p>
     *
     * @param xVar   variable name for the first entity
     * @param yVar   variable name for the second entity
     * @param window maximum allowed gap (inclusive); must not be {@code null}
     * @return a {@link LogicalConstraint} that is true iff {@code |time(x) − time(y)| ≤ window}
     */
    public static LogicalConstraint withinWindow(String xVar, String yVar, Duration window) {
        Objects.requireNonNull(window, "window");
        return new AtomicConstraint(
                "withinWindow(" + xVar + ", " + yVar + ", " + window + ")",
                Set.of(xVar, yVar),
                (kb, bindings) -> {
                    Optional<Instant> tx = kb.getTimestamp(bindings.get(xVar));
                    Optional<Instant> ty = kb.getTimestamp(bindings.get(yVar));
                    if (tx.isEmpty() || ty.isEmpty()) return false;
                    long diffMs = Math.abs(Duration.between(tx.get(), ty.get()).toMillis());
                    return diffMs <= window.toMillis();
                });
    }

    /**
     * True when the Allen interval relation between the valid-time intervals of the entities
     * bound to {@code xVar} and {@code yVar} is exactly {@code rel}.
     *
     * <p>Resolution rules:
     * <ul>
     *   <li>Both entities carry a {@link TemporalInterval} (via
     *       {@link ai.kompile.graph.reasoning.model.GraphEntity#validTime()}) → compute
     *       {@link AllenRelation#compute(TemporalInterval, TemporalInterval)} and compare.</li>
     *   <li>Either interval absent but a {@link ai.kompile.graph.reasoning.model.GraphEntity#timestamp()}
     *       is present → the point timestamp is wrapped as
     *       {@link TemporalInterval#point(Instant)} and used in its place.</li>
     *   <li>No temporal information available → returns {@code false}.</li>
     * </ul>
     *
     * @param xVar variable name for the first entity
     * @param yVar variable name for the second entity
     * @param rel  the required Allen relation
     * @return a {@link LogicalConstraint} that is true iff the entities' intervals satisfy {@code rel}
     */
    public static LogicalConstraint allenRelation(String xVar, String yVar, AllenRelation rel) {
        Objects.requireNonNull(rel, "rel");
        return new AtomicConstraint(
                "allenRelation(" + xVar + ", " + yVar + ", " + rel + ")",
                Set.of(xVar, yVar),
                (kb, bindings) -> {
                    TemporalInterval ix = resolveInterval(kb, bindings.get(xVar));
                    TemporalInterval iy = resolveInterval(kb, bindings.get(yVar));
                    if (ix == null || iy == null) return false;
                    return AllenRelation.compute(ix, iy) == rel;
                });
    }

    /**
     * Resolve a {@link TemporalInterval} for an entity from the knowledge base.
     * Tries {@code getValidTime()} first; falls back to wrapping {@code getTimestamp()} as a
     * point interval.
     *
     * @param kb       the knowledge base
     * @param entityId the entity id to look up
     * @return the interval, or {@code null} when no temporal information is available
     */
    private static TemporalInterval resolveInterval(KnowledgeBase kb, String entityId) {
        if (entityId == null) return null;
        Optional<TemporalInterval> vt = kb.getValidTime(entityId);
        if (vt.isPresent()) return vt.get();
        Optional<Instant> ts = kb.getTimestamp(entityId);
        return ts.map(TemporalInterval::point).orElse(null);
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // IMPLEMENTATION CLASSES
    // ═══════════════════════════════════════════════════════════════════════════

    private static double clamp01(double v) {
        if (!Double.isFinite(v)) return 0.0;
        return Math.max(0.0, Math.min(1.0, v));
    }

    /**
     * An atomic predicate over the knowledge base.
     */
    private static class AtomicConstraint implements LogicalConstraint {
        private final String description;
        private final Set<String> freeVariables;
        private final java.util.function.BiFunction<KnowledgeBase, Map<String, String>, Boolean> predicate;
        private final java.util.function.BiFunction<KnowledgeBase, Map<String, String>, Double> degreeEvaluator;

        AtomicConstraint(String description, Set<String> freeVariables,
                         java.util.function.BiFunction<KnowledgeBase, Map<String, String>, Boolean> predicate) {
            this(description, freeVariables, predicate, null);
        }

        AtomicConstraint(String description, Set<String> freeVariables,
                         java.util.function.BiFunction<KnowledgeBase, Map<String, String>, Boolean> predicate,
                         java.util.function.BiFunction<KnowledgeBase, Map<String, String>, Double> degreeEvaluator) {
            this.description = description;
            this.freeVariables = freeVariables;
            this.predicate = predicate;
            this.degreeEvaluator = degreeEvaluator;
        }

        @Override
        public boolean evaluate(KnowledgeBase kb, Map<String, String> bindings) {
            return predicate.apply(kb, bindings);
        }

        @Override
        public double evaluateDegree(KnowledgeBase kb, Map<String, String> bindings) {
            if (degreeEvaluator != null) {
                return clamp01(degreeEvaluator.apply(kb, bindings));
            }
            return evaluate(kb, bindings) ? 1.0 : 0.0;
        }

        @Override
        public Set<String> getFreeVariables() {
            return freeVariables;
        }

        @Override
        public String describe() {
            return description;
        }
    }

    /**
     * AND / OR connective over sub-constraints.
     */
    private static class ConnectiveConstraint implements LogicalConstraint {
        private final String operator;
        private final List<LogicalConstraint> children;
        private final boolean isAnd;

        ConnectiveConstraint(String operator, List<LogicalConstraint> children, boolean isAnd) {
            this.operator = operator;
            this.children = children;
            this.isAnd = isAnd;
        }

        @Override
        public boolean evaluate(KnowledgeBase kb, Map<String, String> bindings) {
            for (LogicalConstraint child : children) {
                boolean result = child.evaluate(kb, bindings);
                if (isAnd && !result) return false;  // Short-circuit AND
                if (!isAnd && result) return true;    // Short-circuit OR
            }
            return isAnd; // AND: all passed; OR: none passed
        }

        @Override
        public double evaluateDegree(KnowledgeBase kb, Map<String, String> bindings) {
            if (children.isEmpty()) return isAnd ? 1.0 : 0.0;
            double acc = isAnd ? 1.0 : 0.0;
            for (LogicalConstraint child : children) {
                double d = clamp01(child.evaluateDegree(kb, bindings));
                acc = isAnd ? Math.min(acc, d) : Math.max(acc, d);
            }
            return acc;
        }

        @Override
        public Set<String> getFreeVariables() {
            Set<String> vars = new HashSet<>();
            for (LogicalConstraint child : children) {
                vars.addAll(child.getFreeVariables());
            }
            return vars;
        }

        @Override
        public String describe() {
            return "(" + String.join(" " + operator + " ",
                    children.stream().map(LogicalConstraint::describe).toList()) + ")";
        }
    }

    /**
     * FOR ALL / EXISTS quantifier over entities of a type.
     */
    private static class QuantifiedConstraint implements LogicalConstraint {
        private final String quantifier;
        private final String boundVar;
        private final String entityType;
        private final LogicalConstraint body;
        private final boolean isUniversal;

        QuantifiedConstraint(String quantifier, String boundVar, String entityType,
                             LogicalConstraint body, boolean isUniversal) {
            this.quantifier = quantifier;
            this.boundVar = boundVar;
            this.entityType = entityType;
            this.body = body;
            this.isUniversal = isUniversal;
        }

        @Override
        public boolean evaluate(KnowledgeBase kb, Map<String, String> bindings) {
            Set<String> entities = kb.getEntitiesOfType(entityType);
            if (entities.isEmpty()) return isUniversal; // Vacuous truth for FORALL

            for (String entityId : entities) {
                Map<String, String> extendedBindings = new HashMap<>(bindings);
                extendedBindings.put(boundVar, entityId);
                boolean result = body.evaluate(kb, extendedBindings);
                if (isUniversal && !result) return false;
                if (!isUniversal && result) return true;
            }
            return isUniversal;
        }

        @Override
        public Set<String> getFreeVariables() {
            Set<String> vars = new HashSet<>(body.getFreeVariables());
            vars.remove(boundVar); // Bound by this quantifier
            return vars;
        }

        @Override
        public String describe() {
            return quantifier + " " + boundVar + " in " + entityType +
                    ": " + body.describe();
        }
    }
}
