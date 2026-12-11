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

class OntologyInterchangeCodecTest {

    private OntologySchema buildRichSchema() {
        EntityTypeDefinition customer = EntityTypeDefinition.builder()
                .name("Customer")
                .description("B2B or retail purchasing account")
                .physicalTableRef("sales.customers")
                .aliases(List.of("Client", "Account"))
                .certification(CertificationMetadata.certified("alice", "Reviewed with finance"))
                .fields(List.of(
                        FieldDefinition.builder().name("customer_id").type(FieldType.INTEGER).primaryKey(true)
                                .profile(FieldProfile.builder().unique(true).distinctRatio(1.0)
                                        .physicalColumnRef("sales.customers.customer_id").build())
                                .build(),
                        FieldDefinition.builder().name("email").type(FieldType.STRING)
                                .profile(FieldProfile.builder().pii(true).piiCategory("EMAIL")
                                        .physicalColumnRef("sales.customers.email").build())
                                .build()
                ))
                .build();

        EntityTypeDefinition order = EntityTypeDefinition.builder()
                .name("Order")
                .description("Customer sales order")
                .physicalTableRef("sales.orders")
                .fields(List.of(
                        FieldDefinition.builder().name("order_id").type(FieldType.INTEGER).primaryKey(true).build(),
                        FieldDefinition.builder().name("customer_id").type(FieldType.INTEGER).build(),
                        FieldDefinition.builder().name("amount").type(FieldType.DECIMAL)
                                .profile(FieldProfile.builder().sampleValues(List.of(100.5, 250.0)).build()).build()
                ))
                .build();

        RelationshipTypeDefinition placedBy = RelationshipTypeDefinition.builder()
                .type("PLACED_BY")
                .sourceEntityType("Order")
                .targetEntityType("Customer")
                .cardinality(Cardinality.MANY_TO_ONE)
                .joinEvidence(JoinEvidence.builder()
                        .method(JoinEvidence.JoinDiscoveryMethod.DECLARED)
                        .sourceColumn("sales.orders.customer_id")
                        .targetColumn("sales.customers.customer_id")
                        .joinVerified(true)
                        .containment(1.0)
                        .useInJoinPaths(true)
                        .build())
                .build();

        MetricDefinition revenue = MetricDefinition.builder()
                .id("m-revenue")
                .name("Net Revenue")
                .entityType("Order")
                .description("Total booked order amount")
                .expression("SELECT SUM(o.amount) FROM sales.orders o")
                .dialect(MetricDefinition.MetricDialect.SQL)
                .unit("USD")
                .grain("order")
                .source(MetricDefinition.MetricSource.MANUAL)
                .certification(CertificationMetadata.certified("bob", "Finance KPI"))
                .build();

        return OntologySchema.builder()
                .id("commerce-v1")
                .name("Commerce Ontology")
                .entityTypes(List.of(customer, order))
                .relationshipTypes(List.of(placedBy))
                .metrics(List.of(revenue))
                .build();
    }

    @Test
    void ossieYamlRoundTripPreservesGovernanceProfilesAndMetrics() throws Exception {
        OntologySchema original = buildRichSchema();
        String yaml = OntologyInterchangeCodec.exportSchema(original, OntologyInterchangeCodec.InterchangeFormat.OSSIE);

        assertThat(yaml).contains("datasets:");
        assertThat(yaml).contains("metrics:");
        assertThat(OntologyInterchangeCodec.detectFormat(yaml))
                .isEqualTo(OntologyInterchangeCodec.InterchangeFormat.OSSIE);

        OntologySchema restored = OntologyInterchangeCodec.importSchema(yaml, null);
        assertThat(restored.getName()).isEqualTo("Commerce Ontology");
        assertThat(restored.getEntityTypes()).hasSize(2);
        EntityTypeDefinition restoredCustomer = restored.getEntityTypes().get(0);
        assertThat(restoredCustomer.getCertification().isCertified()).isTrue();
        assertThat(restoredCustomer.getFields().get(1).getProfile().getPii()).isTrue();
        assertThat(restoredCustomer.getFields().get(1).getProfile().getPiiCategory()).isEqualTo("EMAIL");
        assertThat(restored.getRelationshipTypes()).hasSize(1);
        assertThat(restored.getRelationshipTypes().get(0).getJoinEvidence().getJoinVerified()).isTrue();
        assertThat(restored.getMetrics()).hasSize(1);
        assertThat(restored.getMetrics().get(0).getUnit()).isEqualTo("USD");
    }

    @Test
    void autoOntologyYamlRoundTripWorks() throws Exception {
        OntologySchema original = buildRichSchema();
        String yaml = OntologyInterchangeCodec.exportSchema(
                original, OntologyInterchangeCodec.InterchangeFormat.AUTO_ONTOLOGY);

        assertThat(yaml).contains("data_layer:");
        assertThat(yaml).contains("semantic_layer:");
        assertThat(OntologyInterchangeCodec.detectFormat(yaml))
                .isEqualTo(OntologyInterchangeCodec.InterchangeFormat.AUTO_ONTOLOGY);

        OntologySchema restored = OntologyInterchangeCodec.importSchema(yaml, null);
        assertThat(restored.getEntityTypes()).hasSize(2);
        assertThat(restored.getMetrics()).hasSize(1);
        assertThat(restored.getMetrics().get(0).getName()).isEqualTo("Net Revenue");
    }

    @Test
    void owlTurtleRoundTripPreservesClassesAliasesAndObjectProperties() throws Exception {
        OntologySchema original = buildRichSchema();
        String ttl = OntologyInterchangeCodec.exportSchema(
                original, OntologyInterchangeCodec.InterchangeFormat.OWL_TURTLE);

        assertThat(ttl).contains("a owl:Class");
        assertThat(ttl).contains("skos:altLabel \"Client\"");
        assertThat(ttl).contains("a owl:ObjectProperty");

        OntologySchema restored = OntologyInterchangeCodec.importSchema(ttl, null);
        assertThat(restored.getEntityTypes()).extracting(EntityTypeDefinition::getName)
                .contains("Customer", "Order");
        assertThat(restored.getRelationshipTypes()).extracting(RelationshipTypeDefinition::getType)
                .contains("PLACED_BY");
    }

    @Test
    void conflictDetectionFlagsCertifiedOverwriteAndPathMismatch() {
        OntologySchema existing = buildRichSchema();
        EntityTypeDefinition mutatedCustomer = EntityTypeDefinition.builder()
                .name("Customer")
                .description("Changed description without permission")
                .physicalTableRef("crm.accounts")
                .build();
        OntologySchema incoming = OntologySchema.builder()
                .id("commerce-v1")
                .name("Commerce Ontology")
                .entityTypes(List.of(mutatedCustomer))
                .build();

        OntologyInterchangeCodec.ImportConflictReport report =
                OntologyInterchangeCodec.detectConflicts(existing, incoming, false, false);

        assertThat(report.hasConflicts()).isTrue();
        assertThat(report.conflicts()).extracting(OntologyInterchangeCodec.ImportConflict::kind)
                .contains(
                        OntologyInterchangeCodec.ConflictKind.IDENTITY_PATH_MISMATCH,
                        OntologyInterchangeCodec.ConflictKind.CERTIFIED_OVERWRITE);
    }
}
