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
package ai.kompile.app.web.dto.ontology;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Value;

import java.util.List;

/**
 * Response DTO for {@code GET /api/graph-ontology/owl?factSheetId={id}}.
 *
 * <p>When no ontology is bound to the fact sheet, {@link #isOntologyBound()} is {@code false}
 * and all counts are zero; {@link #isReasonerActive()} is {@code false} and no error is raised.</p>
 *
 * <p>JSON field contract (a frontend agent codes against this shape):</p>
 * <pre>
 * {
 *   "factSheetId":            number,
 *   "ontologyBound":          boolean,
 *   "ontologyName":           string | null,
 *   "classCount":             number,
 *   "objectPropertyCount":    number,
 *   "dataPropertyCount":      number,
 *   "axiomCount":             number,
 *   "entailmentsMaterialized": number,
 *   "inferredTypeCount":      number,
 *   "inferredRelationCount":  number,
 *   "consistent":             boolean,
 *   "inconsistencies":        [{ "description": string }],
 *   "sampleEntailments":      [string],
 *   "reasonerActive":         boolean
 * }
 * </pre>
 */
@Value
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class OwlReasoningResponse {

    /** The fact sheet that was queried. */
    long factSheetId;

    /** Whether this fact sheet has a bound {@link ai.kompile.process.ontology.OntologySchema}. */
    boolean ontologyBound;

    /** Display name of the bound ontology, or {@code null} when none is bound. */
    String ontologyName;

    /** Number of OWL classes mapped from entity type definitions. */
    int classCount;

    /** Number of OWL object properties mapped from relationship type definitions. */
    int objectPropertyCount;

    /** Number of OWL data properties mapped from field definitions. */
    int dataPropertyCount;

    /**
     * Total structural axiom count: classCount + objectPropertyCount + dataPropertyCount +
     * subClassOf arcs derived from the OWL RL pass.
     */
    int axiomCount;

    /**
     * Number of new relations/types materialized by the OWL RL forward-chaining pass
     * (transitive closure edges + inferred type assertions).
     */
    int entailmentsMaterialized;

    /** Number of instance-level inferred type assertions (is-a) from the OWL RL pass. */
    int inferredTypeCount;

    /** Number of graded (fuzzy, degree &lt; 1.0) inferred type memberships from the OWL RL pass. */
    int inferredFuzzyTypeCount;

    /** Number of inferred transitive-closure relations (has-a) from the OWL RL pass. */
    int inferredRelationCount;

    /** {@code true} if the OWL RL reasoner found no inconsistencies. */
    boolean consistent;

    /** Detected inconsistencies (empty when {@link #isConsistent()} is {@code true}). */
    List<InconsistencyEntry> inconsistencies;

    /**
     * A short sample of human-readable inferred axioms produced by the OWL RL pass,
     * e.g. {@code "Manager ⊑ Employee"}.  At most 10 entries; empty when nothing was inferred.
     */
    List<String> sampleEntailments;

    /**
     * Structured schema summary of the bound ontology's TBox (classes, hierarchy, disjoints,
     * object properties with domain/range/characteristics, and data properties).
     */
    SchemaSummary schema;

    /**
     * Structured entailment decisions with step-by-step reasoning traces (rule fired, premises,
     * conclusion, degree, and participating entities). Bounded for UI responsiveness.
     */
    List<EntailmentDecision> entailmentTraces;

    /**
     * {@code true} when the reasoner actually ran (i.e. an ontology was bound).
     * {@code false} means the response is a no-op default (no ontology bound).
     */
    boolean reasonerActive;

    // ── Nested types ─────────────────────────────────────────────────────────────

    /**
     * A single inconsistency detected by the OWL RL reasoner.
     */
    @Value
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class InconsistencyEntry {
        /** Human-readable description of the violation. */
        String description;
        /** OWL RL rule identifier that triggered this violation (e.g. {@code "cax-dw"}). */
        String ruleId;
        /** Entity ID involved in the violation, when applicable. */
        String entityId;
        /** Display label of the entity involved in the violation. */
        String entityLabel;
        /** Severity / soft-truth violation degree in [0, 1]. */
        Double violationDegree;
        /** Conflicting premises that triggered the inconsistency. */
        List<String> premises;
    }

    /** Structured TBox schema summary for the ontology explorer. */
    @Value
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class SchemaSummary {
        List<ClassSummary> classes;
        List<ObjectPropertySummary> objectProperties;
        List<DataPropertySummary> dataProperties;
    }

    /** An OWL class in the bound schema with hierarchy, equivalence, disjoints, and graph count. */
    @Value
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ClassSummary {
        String name;
        String iri;
        List<String> superClasses;
        List<String> equivalentClasses;
        List<String> disjointWith;
        List<String> restrictions;
        int entityCount;
    }

    /** An OWL object property with domain/range and logical characteristics. */
    @Value
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ObjectPropertySummary {
        String name;
        String iri;
        String domain;
        String range;
        List<String> characteristics;
        String inverseOf;
        List<String> subProperties;
    }

    /** An OWL data property with domain class and XSD range datatype. */
    @Value
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class DataPropertySummary {
        String name;
        String iri;
        String domain;
        String datatype;
        boolean functional;
    }

    /**
     * One entailment decision produced by OWL RL reasoning, paired with the rule that fired and
     * the exact premises that explain how the decision was reached.
     */
    @Value
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class EntailmentDecision {
        /** Decision category: {@code INFERRED_TYPE}, {@code FUZZY_TYPE}, {@code INFERRED_RELATION}, or {@code INCONSISTENCY}. */
        String kind;
        /** OWL RL rule ID (e.g. {@code cax-sco}, {@code cls-oo}, {@code prp-dom}, {@code prp-rng}, {@code prp-trp}, {@code cax-dw}). */
        String ruleId;
        /** Human-readable name of the rule/mechanism that fired. */
        String ruleLabel;
        /** Subject entity ID (for click-to-focus on the canvas). */
        String subjectId;
        /** Subject display label. */
        String subjectLabel;
        /** Predicate or relation name (e.g. {@code rdf:type}, {@code CONTAINS}). */
        String predicate;
        /** Object entity ID (when the conclusion is a relation between two entities). */
        String objectId;
        /** Object class or target entity label. */
        String objectLabel;
        /** Plain-English summary of the entailed decision. */
        String conclusion;
        /** Confidence / fuzzy membership degree in (0, 1]. */
        double degree;
        /** Ordered premise steps (asserted facts + TBox axioms) showing how the conclusion follows. */
        List<String> premises;
    }
}
