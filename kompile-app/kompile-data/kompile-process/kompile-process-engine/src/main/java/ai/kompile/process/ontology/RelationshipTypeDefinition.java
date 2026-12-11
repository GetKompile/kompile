/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.process.ontology;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Defines a directed relationship type between two entity types in the ontology.
 * Examples: "FEEDS_INTO", "APPROVED_BY", "DERIVES_FROM".
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class RelationshipTypeDefinition {

    /** Relationship label, e.g., "FEEDS_INTO", "APPROVED_BY", "DERIVES_FROM". */
    private String type;
    private String sourceEntityType;
    private String targetEntityType;
    private String description;
    private Cardinality cardinality;
    /** Canonical relation label emitted when observed aliases or inverse directions are normalized. */
    private String canonicalType;
    /** Relation labels observed in crawls that should normalize to {@link #canonicalType}. */
    private List<String> observedTypes;
    /** Inverse relation labels observed in crawls that should normalize to {@link #canonicalType}. */
    private List<String> inverseTypes;
    /** Generic action categories carried by this relationship, e.g. APPROVAL, ESCALATION, ROUTING. */
    private List<String> actionCategories;
    /** Generic control signatures carried by this relationship, e.g. SOX_C04 or variance_threshold_gate. */
    private List<String> controlSignatures;
    /** Process-policy metadata exposed to discovery without hardcoding domain-specific labels. */
    private Map<String, Object> policyMetadata;
    /** Whether an observed edge with source/target types reversed should be emitted in canonical direction. */
    private Boolean flipWhenSwapped;
    /** Whether already-canonical edges should still be re-emitted with normalization provenance. */
    private Boolean emitAlreadyCanonical;
    private Map<String, Object> metadata;

    /**
     * Marks this relationship as transitive (OWL {@code owl:TransitiveProperty}):
     * {@code P(a,b) ∧ P(b,c) → P(a,c)}. Set for part-of / composition / chain relations so the
     * OWL-RL reasoner computes their transitive closure — the basis for has-a navigation.
     */
    private boolean transitive;
    /** Governance and expert-certification metadata for this relationship. */
    private CertificationMetadata certification;
    /** Physical join / semantic foreign-key verification evidence. */
    private JoinEvidence joinEvidence;
}
