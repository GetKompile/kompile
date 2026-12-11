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

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OntologySqlValidatorTest {

    private OntologySchema sampleSchema() {
        EntityTypeDefinition orders = EntityTypeDefinition.builder()
                .name("Order")
                .physicalTableRef("sales.orders")
                .fields(List.of(
                        FieldDefinition.builder().name("order_id").type(FieldType.INTEGER).primaryKey(true).build(),
                        FieldDefinition.builder().name("customer_id").type(FieldType.INTEGER)
                                .profile(FieldProfile.builder().unique(false).distinctRatio(0.25).build()).build(),
                        FieldDefinition.builder().name("total_amount").type(FieldType.DECIMAL).build()
                ))
                .build();

        EntityTypeDefinition shipments = EntityTypeDefinition.builder()
                .name("Shipment")
                .physicalTableRef("sales.shipments")
                .fields(List.of(
                        FieldDefinition.builder().name("shipment_id").type(FieldType.INTEGER).primaryKey(true).build(),
                        FieldDefinition.builder().name("customer_id").type(FieldType.INTEGER)
                                .profile(FieldProfile.builder().unique(false).distinctRatio(0.30).build()).build()
                ))
                .build();

        return OntologySchema.builder()
                .id("sales-ont")
                .name("Sales Ontology")
                .entityTypes(List.of(orders, shipments))
                .build();
    }

    @Test
    void validSelectQueryPasses() {
        OntologySqlValidator.SqlValidationResult result = OntologySqlValidator.validate(
                sampleSchema(),
                "SELECT SUM(o.total_amount) AS revenue FROM sales.orders o");

        assertThat(result.valid()).isTrue();
        assertThat(result.syntaxError()).isFalse();
        assertThat(result.referencedTables()).containsExactly("sales.orders");
        assertThat(result.issues()).isEmpty();
    }

    @Test
    void bareExpressionRejectedAsSyntaxError() {
        OntologySqlValidator.SqlValidationResult result = OntologySqlValidator.validate(
                sampleSchema(),
                "SUM(total_amount) / COUNT(*)");

        assertThat(result.valid()).isFalse();
        assertThat(result.syntaxError()).isTrue();
        assertThat(result.issues()).anyMatch(i -> i.code() == OntologySqlValidator.IssueCode.SYNTAX_ERROR);
    }

    @Test
    void mutatingSqlIsRejected() {
        OntologySqlValidator.SqlValidationResult result = OntologySqlValidator.validate(
                sampleSchema(),
                "DELETE FROM sales.orders WHERE order_id = 1");

        assertThat(result.valid()).isFalse();
        assertThat(result.syntaxError()).isTrue();
        assertThat(result.issues()).anyMatch(i -> i.code() == OntologySqlValidator.IssueCode.MUTATION_NOT_ALLOWED);
    }

    @Test
    void unknownTableAndColumnProduceSuggestions() {
        OntologySqlValidator.SqlValidationResult result = OntologySqlValidator.validate(
                sampleSchema(),
                "SELECT o.total_amnt FROM sales.ordrs o");

        assertThat(result.valid()).isFalse();
        assertThat(result.issues()).anyMatch(i ->
                i.code() == OntologySqlValidator.IssueCode.UNKNOWN_TABLE
                        && i.suggestion() != null && i.suggestion().contains("orders"));

        OntologySqlValidator.SqlValidationResult colResult = OntologySqlValidator.validate(
                sampleSchema(),
                "SELECT o.total_amnt FROM sales.orders o");

        assertThat(colResult.valid()).isFalse();
        assertThat(colResult.issues()).anyMatch(i ->
                i.code() == OntologySqlValidator.IssueCode.UNKNOWN_COLUMN
                        && "total_amount".equals(i.suggestion()));
    }

    @Test
    void aggregateJoinOnNonUniqueKeysFlagsFanoutWarning() {
        OntologySqlValidator.SqlValidationResult result = OntologySqlValidator.validate(
                sampleSchema(),
                "SELECT SUM(o.total_amount) FROM sales.orders o JOIN sales.shipments s ON o.customer_id = s.customer_id");

        assertThat(result.valid()).isTrue();
        assertThat(result.issues()).anyMatch(i ->
                i.code() == OntologySqlValidator.IssueCode.FANOUT_RISK
                        && i.severity() == OntologySqlValidator.IssueSeverity.WARNING);
    }
}
