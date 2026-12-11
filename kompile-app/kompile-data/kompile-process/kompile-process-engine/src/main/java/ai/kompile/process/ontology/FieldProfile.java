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

/**
 * Statistical data profile, PII sensitivity tag, and physical column lineage attached to a
 * {@link FieldDefinition}. Populated by relational/tabular catalog profiling or import.
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class FieldProfile {

    /** Ratio of distinct non-null values to sampled non-null rows (0.0 to 1.0). */
    private Double distinctRatio;
    /** Ratio of NULL values to sampled rows (0.0 to 1.0). */
    private Double nullRatio;
    /** True when distinctRatio >= 0.95 or column is a declared unique/primary key. */
    private Boolean unique;
    /** True when every inspected row holds NULL for this field. */
    private Boolean allNull;
    /** Representative non-PII sample values (typed JSON values so integers stay integers). */
    private List<Object> sampleValues;
    /** Detected date/timestamp format string (e.g., "yyyy-MM-dd", "ISO-8601"). */
    private String detectedDateFormat;
    /** True when this field carries personally identifiable information (excluded from sample matching). */
    private Boolean pii;
    /** Optional PII category such as EMAIL, PHONE, SSN, CREDIT_CARD, IP_ADDRESS, NAME. */
    private String piiCategory;
    /** Physical lineage pointer, e.g., "sales.invoices.customer_id" or "db.schema.table.column". */
    private String physicalColumnRef;
}
