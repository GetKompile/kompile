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

import java.util.List;
import java.util.Map;

/**
 * A reusable, governed business metric or derived attribute (analogous to a SQL attribute /
 * measure contract) attached to an {@link OntologySchema}.
 *
 * <p>Captures the exact calculation expression, physical unit, grain, numerator/denominator
 * semantics, source lineage bindings, and expert certification status so agents reuse consistent
 * metric definitions instead of inventing ad-hoc arithmetic.</p>
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class MetricDefinition {

    public enum MetricDialect {
        SQL,
        CYPHER,
        CEL
    }

    public enum MetricSource {
        MANUAL,
        TABLE,
        HISTORY,
        BRIDGE
    }

    private String id;
    private String name;
    /** Owning entity type / business concept name (e.g., "Order", "InvoiceLine"). */
    private String entityType;
    private String description;
    /** Executable calculation or filter query/expression (e.g., "SELECT SUM(extended_price) FROM invoice_lines"). */
    private String expression;
    private MetricDialect dialect;
    /** Physical or business unit (e.g., "USD", "percent", "count", "seconds"). */
    private String unit;
    /** Row or aggregation grain (e.g., "invoice_line", "customer_day", "order"). */
    private String grain;
    /** Optional numerator expression for ratio/rate metrics (prevents averaging ratios). */
    private String numerator;
    /** Optional denominator expression for ratio/rate metrics. */
    private String denominator;
    /** Physical columns or graph predicates referenced by this metric. */
    private List<String> sourceBindings;
    private MetricSource source;
    private CertificationMetadata certification;
    private List<ProvenanceCitation> provenance;
    private Map<String, Object> metadata;
}
