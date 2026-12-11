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

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Physical join and semantic foreign-key verification evidence for a
 * {@link RelationshipTypeDefinition}. Records how the link was discovered and whether live data
 * confirmed it.
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class JoinEvidence {

    public enum JoinDiscoveryMethod {
        DECLARED,
        VALUE_CONFIRMED,
        VALUE_MATCH,
        LLM_PICK,
        MEANING_JUDGED,
        MANUAL
    }

    private JoinDiscoveryMethod method;
    /** Physical or logical source column, e.g., "orders.customer_id". */
    private String sourceColumn;
    /** Physical or logical target column, e.g., "customers.id". */
    private String targetColumn;
    /** True when executing a bounded join against source data returned at least one row. */
    private Boolean joinVerified;
    /** Fraction of source non-null values contained in the target key column (0.0 to 1.0). */
    private Double containment;
    /** Optional embedding distance between source and target concepts/columns. */
    private Double vectorDistance;
    /** Whether semantic path / join resolution should prefer this edge. Defaults to true when null. */
    private Boolean useInJoinPaths;
    /** True if this relationship traverses a junction/bridge table. */
    private Boolean junctionTable;
    private String rationale;
}
