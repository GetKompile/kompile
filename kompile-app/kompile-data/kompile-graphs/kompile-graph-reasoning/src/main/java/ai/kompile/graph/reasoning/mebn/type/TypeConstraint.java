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
package ai.kompile.graph.reasoning.mebn.type;

import java.io.Serializable;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.model.ReasoningGraph;

import java.util.Objects;

/**
 * A structural constraint on a {@link TypeNode}, capturing the type-level rules that instances
 * and their relations must satisfy.
 *
 * <p>{@code TypeConstraint} is a sealed interface with three concrete implementations:</p>
 * <ul>
 *   <li>{@link RelationConstraint} — declares the allowed domain and range types for a relation
 *       label (equivalent to {@code OntologySchema.RelationshipTypeDefinition}).</li>
 *   <li>{@link CardinalityConstraint} — declares a cardinality restriction on a relation label
 *       (ONE_TO_ONE, ONE_TO_MANY, MANY_TO_ONE, MANY_TO_MANY).</li>
 *   <li>{@link AttributeRequiredConstraint} — declares that a named attribute must be present
 *       on every entity of the owning type (redundant with {@link AttributeDefinition#isRequired()}
 *       but usable independently when a full schema is not available).</li>
 * </ul>
 *
 * <p>Constraints are stored on {@link TypeNode#getConstraints()} and feed two consumers:
 * (a) {@code OntologicalConstraintBuilder} can be automatically populated from a
 * {@link TypeHierarchy}'s constraints (Phase 1b), and (b) a conformance checker can evaluate
 * them against a {@link ReasoningGraph} at validation time (Phase 2).</p>
 *
 * <p>This is an infra-free, pure-Java sealed interface — no Spring, no JPA.</p>
 */
public sealed interface TypeConstraint
        permits TypeConstraint.RelationConstraint,
                TypeConstraint.CardinalityConstraint,
                TypeConstraint.AttributeRequiredConstraint {

    /**
     * Evaluate this constraint against a {@link ReasoningGraph}.
     *
     * <p>Returns {@code true} when the constraint is satisfied by the graph as a whole
     * ({@link RelationConstraint} and {@link CardinalityConstraint}) or when it cannot be
     * evaluated in the absence of specific entity context ({@link AttributeRequiredConstraint}
     * — that check is entity-scoped and always returns {@code true} here; use
     * {@link AttributeRequiredConstraint#isSatisfiedBy(GraphEntity)} for per-entity checks).</p>
     *
     * @param graph the graph to validate
     * @return {@code true} if the constraint is satisfied (or not applicable at graph level)
     */
    boolean isSatisfiedBy(ReasoningGraph graph);

    // ─── Cardinality enum ────────────────────────────────────────────────────────

    /**
     * Multiplicity on a directed relation from source type A to target type B.
     */
    enum Cardinality {
        /** Each A has at most one B, and each B has at most one A. */
        ONE_TO_ONE,
        /** Each A may have many B values; each B has at most one A. */
        ONE_TO_MANY,
        /** Each A has at most one B; each B may have many A values. */
        MANY_TO_ONE,
        /** Each A may have many B values, and each B may have many A values. */
        MANY_TO_MANY
    }

    // ─── RelationConstraint ──────────────────────────────────────────────────────

    /**
     * Declares that a relation with the given label must connect a source entity of
     * {@link #domainType()} to a target entity of {@link #rangeType()}.
     *
     * <p>Satisfiability check: every relation in the graph whose {@code type()} equals
     * {@link #relationLabel()} must have its source entity's {@link GraphEntity#type()}
     * matching {@link #domainType()} and its target entity's {@link GraphEntity#type()}
     * matching {@link #rangeType()} (case-insensitive on both ends).</p>
     */
    record RelationConstraint(
            String relationLabel,
            String domainType,
            String rangeType
    ) implements TypeConstraint, Serializable {

        public RelationConstraint {
            Objects.requireNonNull(relationLabel, "relationLabel");
            Objects.requireNonNull(domainType,    "domainType");
            Objects.requireNonNull(rangeType,     "rangeType");
        }

        /**
         * {@inheritDoc}
         *
         * <p>Scans every relation in {@code graph} whose type equals {@link #relationLabel()}
         * and checks that its source entity has type {@link #domainType()} and its target entity
         * has type {@link #rangeType()} (both case-insensitive). Returns {@code false} as soon
         * as any violating relation is found.</p>
         */
        @Override
        public boolean isSatisfiedBy(ReasoningGraph graph) {
            return isSatisfiedBy(graph, null);
        }

        /**
         * Hierarchy-aware satisfiability check: accepts any crisp membership of {@code e} that
         * matches {@link #domainType()}/{@link #rangeType()} directly or via {@link TypeHierarchy#isA}.
         */
        public boolean isSatisfiedBy(ReasoningGraph graph, TypeHierarchy hierarchy) {
            for (GraphRelation rel : graph.relations()) {
                if (!relationLabel.equalsIgnoreCase(rel.type())) continue;
                boolean domainOk = graph.entity(rel.sourceId())
                        .map(e -> matchesCrispType(e, domainType, hierarchy))
                        .orElse(true);
                boolean rangeOk = graph.entity(rel.targetId())
                        .map(e -> matchesCrispType(e, rangeType, hierarchy))
                        .orElse(true);
                if (!domainOk || !rangeOk) return false;
            }
            return true;
        }

        /**
         * Graded (fuzzy) satisfaction degree in {@code [0.0, 1.0]} across all matching relations
         * in {@code graph}, using the Gödel t-norm ({@code min}) over domain and range membership
         * degrees (propagated upward via {@code hierarchy} when provided). Returns {@code 1.0}
         * when no relations of {@link #relationLabel()} are present.
         */
        public double satisfactionDegree(ReasoningGraph graph, TypeHierarchy hierarchy) {
            double minDegree = 1.0;
            for (GraphRelation rel : graph.relations()) {
                if (!relationLabel.equalsIgnoreCase(rel.type())) continue;
                double domainDeg = graph.entity(rel.sourceId())
                        .map(e -> effectiveDegree(e, domainType, hierarchy))
                        .orElse(1.0);
                double rangeDeg = graph.entity(rel.targetId())
                        .map(e -> effectiveDegree(e, rangeType, hierarchy))
                        .orElse(1.0);
                minDegree = Math.min(minDegree, Math.min(domainDeg, rangeDeg));
                if (minDegree <= 0.0) return 0.0;
            }
            return minDegree;
        }

        private static boolean matchesCrispType(GraphEntity entity, String expectedType, TypeHierarchy hierarchy) {
            if (entity.hasTypeMembership(expectedType)) return true;
            if (hierarchy == null) return false;
            for (String membership : entity.typeMemberships()) {
                if (hierarchy.isA(membership, expectedType)) return true;
            }
            return false;
        }

        private static double effectiveDegree(GraphEntity entity, String expectedType, TypeHierarchy hierarchy) {
            double best = entity.typeMembershipDegree(expectedType);
            if (best >= 1.0 || hierarchy == null) return best;
            best = Math.max(best, hierarchy.membershipDegree(entity.id(), expectedType));
            for (var fuzzy : entity.fuzzyTypeMemberships()) {
                if (hierarchy.isA(fuzzy.type(), expectedType)) {
                    best = Math.max(best, fuzzy.degree());
                }
            }
            return best;
        }
    }

    // ─── CardinalityConstraint ───────────────────────────────────────────────────

    /**
     * Declares a cardinality restriction on a named relation label.
     *
     * <p>Satisfiability check (graph-level): enforces the cardinality on outgoing/incoming
     * counts. {@link Cardinality#ONE_TO_ONE} and {@link Cardinality#MANY_TO_ONE} cap the number
     * of outgoing relation values for a source entity; {@link Cardinality#ONE_TO_ONE} and
     * {@link Cardinality#ONE_TO_MANY} cap the number of incoming source entities for a target.</p>
     */
    record CardinalityConstraint(
            String relationLabel,
            Cardinality cardinality
    ) implements TypeConstraint, Serializable {

        public CardinalityConstraint {
            Objects.requireNonNull(relationLabel, "relationLabel");
            Objects.requireNonNull(cardinality,   "cardinality");
        }

        /**
         * {@inheritDoc}
         *
         * <p>For {@link Cardinality#MANY_TO_MANY} always returns {@code true} (no structural
         * restriction). For the other three, checks whether the source-fan-out (ONE_TO_ONE,
         * MANY_TO_ONE) or target-fan-in (ONE_TO_ONE, ONE_TO_MANY) exceeds one for any entity.</p>
         */
        @Override
        public boolean isSatisfiedBy(ReasoningGraph graph) {
            if (cardinality == Cardinality.MANY_TO_MANY) return true;
            boolean checkFanOut = (cardinality == Cardinality.ONE_TO_ONE || cardinality == Cardinality.MANY_TO_ONE);
            boolean checkFanIn  = (cardinality == Cardinality.ONE_TO_ONE || cardinality == Cardinality.ONE_TO_MANY);
            for (GraphEntity entity : graph.entities()) {
                if (checkFanOut) {
                    long outCount = graph.outgoing(entity.id()).stream()
                            .filter(r -> relationLabel.equalsIgnoreCase(r.type()))
                            .count();
                    if (outCount > 1) return false;
                }
                if (checkFanIn) {
                    long inCount = graph.incoming(entity.id()).stream()
                            .filter(r -> relationLabel.equalsIgnoreCase(r.type()))
                            .count();
                    if (inCount > 1) return false;
                }
            }
            return true;
        }
    }

    // ─── AttributeRequiredConstraint ─────────────────────────────────────────────

    /**
     * Declares that a named attribute must be present on every entity of the owning type.
     *
     * <p>Graph-level satisfiability cannot be evaluated without knowing which entities belong
     * to the constrained type; {@link #isSatisfiedBy(ReasoningGraph)} always returns {@code true}.
     * Use {@link #isSatisfiedBy(GraphEntity)} for per-entity checks.</p>
     */
    record AttributeRequiredConstraint(String attributeName) implements TypeConstraint, Serializable {

        public AttributeRequiredConstraint {
            Objects.requireNonNull(attributeName, "attributeName");
        }

        /**
         * Always {@code true} at the graph level — this constraint is only meaningful per entity.
         * Use {@link #isSatisfiedBy(GraphEntity)} instead.
         */
        @Override
        public boolean isSatisfiedBy(ReasoningGraph graph) {
            return true;
        }

        /**
         * Check whether the required attribute is present on {@code entity}.
         *
         * @param entity the entity to validate
         * @return {@code true} if {@code entity.attributes()} contains {@link #attributeName()}
         *         with a non-null value
         */
        public boolean isSatisfiedBy(GraphEntity entity) {
            Object val = entity.attributes().get(attributeName);
            return val != null;
        }
    }
}
