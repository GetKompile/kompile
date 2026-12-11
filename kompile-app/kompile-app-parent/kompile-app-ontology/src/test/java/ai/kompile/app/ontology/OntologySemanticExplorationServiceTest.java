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

package ai.kompile.app.ontology;

import ai.kompile.knowledgegraph.domain.GraphNode;
import ai.kompile.knowledgegraph.domain.NodeLevel;
import ai.kompile.knowledgegraph.service.KnowledgeGraphService;
import ai.kompile.process.ontology.Cardinality;
import ai.kompile.process.ontology.CertificationMetadata;
import ai.kompile.process.ontology.EntityTypeDefinition;
import ai.kompile.process.ontology.FieldDefinition;
import ai.kompile.process.ontology.FieldProfile;
import ai.kompile.process.ontology.FieldType;
import ai.kompile.process.ontology.JoinEvidence;
import ai.kompile.process.ontology.MetricDefinition;
import ai.kompile.process.ontology.OntologySchema;
import ai.kompile.process.ontology.RelationshipTypeDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OntologySemanticExplorationServiceTest {

    private GraphOntologyBindingService bindingService;
    private KnowledgeGraphService knowledgeGraphService;
    private OntologySemanticExplorationService service;

    @BeforeEach
    void setUp() {
        bindingService = mock(GraphOntologyBindingService.class);
        knowledgeGraphService = mock(KnowledgeGraphService.class);
        service = new OntologySemanticExplorationService(bindingService, knowledgeGraphService, null);

        EntityTypeDefinition order = EntityTypeDefinition.builder()
                .name("Order")
                .description("Sales order placed by a customer")
                .physicalTableRef("sales.orders")
                .certification(CertificationMetadata.certified("alice", "Verified"))
                .fields(List.of(
                        FieldDefinition.builder().name("order_id").type(FieldType.INTEGER).primaryKey(true).build(),
                        FieldDefinition.builder().name("status").type(FieldType.ENUM)
                                .enumValues(List.of("OPEN", "SHIPPED", "CANCELLED")).build()))
                .build();

        EntityTypeDefinition customer = EntityTypeDefinition.builder()
                .name("Customer")
                .description("Purchasing account")
                .aliases(List.of("Buyer", "Client"))
                .physicalTableRef("sales.customers")
                .fields(List.of(
                        FieldDefinition.builder().name("customer_id").type(FieldType.INTEGER).primaryKey(true).build(),
                        FieldDefinition.builder().name("email").type(FieldType.STRING)
                                .profile(FieldProfile.builder()
                                        .pii(true).piiCategory("EMAIL")
                                        .sampleValues(List.of("secret@example.com")).build())
                                .build()))
                .build();

        EntityTypeDefinition region = EntityTypeDefinition.builder()
                .name("Region")
                .description("Sales territory")
                .physicalTableRef("sales.regions")
                .fields(List.of(
                        FieldDefinition.builder().name("region_name").type(FieldType.STRING)
                                .profile(FieldProfile.builder().sampleValues(List.of("Pennsylvania", "Texas")).build())
                                .build()))
                .build();

        OntologySchema schema = OntologySchema.builder()
                .id("sales-v1")
                .name("Sales Ontology")
                .version(1)
                .entityTypes(List.of(order, customer, region))
                .relationshipTypes(List.of(
                        RelationshipTypeDefinition.builder()
                                .type("PLACED_BY")
                                .sourceEntityType("Order")
                                .targetEntityType("Customer")
                                .cardinality(Cardinality.MANY_TO_ONE)
                                .joinEvidence(JoinEvidence.builder()
                                        .method(JoinEvidence.JoinDiscoveryMethod.DECLARED)
                                        .joinVerified(true)
                                        .useInJoinPaths(true).build())
                                .build(),
                        RelationshipTypeDefinition.builder()
                                .type("IN_REGION")
                                .sourceEntityType("Customer")
                                .targetEntityType("Region")
                                .cardinality(Cardinality.MANY_TO_ONE)
                                .joinEvidence(JoinEvidence.builder()
                                        .method(JoinEvidence.JoinDiscoveryMethod.VALUE_CONFIRMED)
                                        .joinVerified(true)
                                        .useInJoinPaths(true).build())
                                .build()))
                .metrics(List.of(
                        MetricDefinition.builder()
                                .id("m-rev")
                                .name("Revenue")
                                .entityType("Order")
                                .description("Total order revenue")
                                .expression("SELECT SUM(o.amount) FROM sales.orders o")
                                .unit("USD")
                                .certification(CertificationMetadata.certified("alice", "Finance KPI"))
                                .build()))
                .build();

        when(bindingService.resolveActiveOntology(1L)).thenReturn(Optional.of(schema));
        GraphNode entityNode = new GraphNode();
        entityNode.setNodeId("n1");
        entityNode.setTitle("Acme Corp");
        when(knowledgeGraphService.getNodesByTypeInFactSheet(1L, NodeLevel.ENTITY)).thenReturn(List.of(entityNode));
    }

    @Test
    void readinessReportsReadyAndCertificationRatio() {
        OntologySemanticExplorationService.ReadinessReport report = service.checkReadiness(1L);
        assertThat(report.ready()).isTrue();
        assertThat(report.ontologyBound()).isTrue();
        assertThat(report.entityTypeCount()).isEqualTo(3);
        assertThat(report.certifiedEntityCount()).isEqualTo(1);
        assertThat(report.certifiedMetricCount()).isEqualTo(1);
        assertThat(report.certificationRatio()).isEqualTo(0.5);
    }

    @Test
    void getTermDetailRedactsPiiSampleValues() {
        OntologySemanticExplorationService.TermDetail detail = service.getTermDetail(1L, "Client");
        assertThat(detail.name()).isEqualTo("Customer");
        assertThat(detail.fields()).hasSize(2);
        assertThat(detail.fields().get(1).pii()).isTrue();
        assertThat(detail.fields().get(1).sampleValues()).isEmpty();
    }

    @Test
    void findConceptPathDiscoversMultiHopJoinChain() {
        OntologySemanticExplorationService.ConceptPathResult path = service.findConceptPath(1L, "Order", "Region");
        assertThat(path.found()).isTrue();
        assertThat(path.hopCount()).isEqualTo(2);
        assertThat(path.hops().get(0).relationshipType()).isEqualTo("PLACED_BY");
        assertThat(path.hops().get(1).relationshipType()).isEqualTo("IN_REGION");
    }

    @Test
    void checkAnswerableGradesCoveredAndUncoveredQuestionsAndIgnoresPii() {
        OntologySemanticExplorationService.AnswerabilityReport covered =
                service.checkAnswerable(1L, "What is revenue for orders by customer in Pennsylvania?");
        assertThat(covered.verdict()).isEqualTo("ANSWERABLE");
        assertThat(covered.matchedMetrics()).contains("Revenue");
        assertThat(covered.matchedTerms()).contains("Order", "Customer", "Region");

        OntologySemanticExplorationService.AnswerabilityReport uncovered =
                service.checkAnswerable(1L, "What was adspend and impression clickthrough?");
        assertThat(uncovered.verdict()).isEqualTo("UNANSWERABLE");
        assertThat(uncovered.uncoveredConcepts()).contains("adspend", "impression", "clickthrough");

        // PII sample value must not match
        OntologySemanticExplorationService.AnswerabilityReport piiAttempt =
                service.checkAnswerable(1L, "Lookup 'secret@example.com'");
        assertThat(piiAttempt.matches()).noneMatch(m -> "SAMPLE_VALUE".equals(m.matchedKind()));
    }
}
