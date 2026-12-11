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

import ai.kompile.process.ontology.EntityTypeDefinition;
import ai.kompile.process.ontology.FieldDefinition;
import ai.kompile.process.ontology.FieldType;
import ai.kompile.process.ontology.MetricDefinition;
import ai.kompile.process.ontology.OntologySchema;
import ai.kompile.process.service.ProcessEngineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OntologyGovernanceServiceTest {

    private ProcessEngineService processEngineService;
    private OntologyGovernanceService governanceService;
    private OntologySchema stored;

    @BeforeEach
    void setUp() {
        processEngineService = mock(ProcessEngineService.class);
        governanceService = new OntologyGovernanceService(processEngineService);

        stored = OntologySchema.builder()
                .id("ont-1")
                .name("Sales")
                .version(1)
                .entityTypes(new ArrayList<>(List.of(
                        EntityTypeDefinition.builder()
                                .name("Order")
                                .physicalTableRef("sales.orders")
                                .description("Customer order")
                                .fields(new ArrayList<>(List.of(
                                        FieldDefinition.builder().name("order_id").type(FieldType.INTEGER).primaryKey(true).build(),
                                        FieldDefinition.builder().name("amount").type(FieldType.DECIMAL).build()
                                )))
                                .build()
                )))
                .build();

        when(processEngineService.listOntologies()).thenAnswer(inv -> List.of(stored));
        when(processEngineService.getOntology(eq("ont-1"), eq(1))).thenAnswer(inv -> stored);
        when(processEngineService.updateOntology(eq("ont-1"), any())).thenAnswer(inv -> {
            OntologySchema next = inv.getArgument(1);
            next.setVersion(stored.getVersion() + 1);
            stored = next;
            return next;
        });
    }

    @Test
    void certifyEntityAndFieldUpdatesMetadataAndAuditTrail() {
        OntologySchema afterEntity = governanceService.certify("ont-1",
                new OntologyGovernanceService.CertifyRequest(
                        OntologyGovernanceService.TargetKind.ENTITY_TYPE,
                        "Order", null, true, true, true, "alice", "finance", "Reviewed"));

        assertThat(afterEntity.getVersion()).isEqualTo(2);
        EntityTypeDefinition order = afterEntity.getEntityTypes().get(0);
        assertThat(order.getCertification().isFullyCertified()).isTrue();
        assertThat(order.getCertification().getCertifiedBy()).isEqualTo("alice");
        assertThat(order.getChangeHistory()).hasSize(1);
        assertThat(order.getChangeHistory().get(0).getChangeType()).isEqualTo("certification_updated");

        when(processEngineService.getOntology(eq("ont-1"), eq(2))).thenAnswer(inv -> stored);
        OntologySchema afterField = governanceService.certify("ont-1",
                new OntologyGovernanceService.CertifyRequest(
                        OntologyGovernanceService.TargetKind.FIELD,
                        "Order", "amount", true, null, null, "bob", null, "Verified USD"));

        assertThat(afterField.getEntityTypes().get(0).getFields().get(1).getCertification().isCertified()).isTrue();
    }

    @Test
    void addMetricValidatesSqlAndRejectsBareExpression() {
        MetricDefinition bad = MetricDefinition.builder()
                .name("Bad Revenue")
                .entityType("Order")
                .expression("SUM(amount)")
                .build();

        assertThatThrownBy(() -> governanceService.addMetric("ont-1", bad, true))
                .isInstanceOf(OntologyGovernanceService.MetricValidationException.class);

        MetricDefinition good = MetricDefinition.builder()
                .name("Total Revenue")
                .entityType("Order")
                .expression("SELECT SUM(o.amount) FROM sales.orders o")
                .unit("USD")
                .grain("order")
                .build();

        OntologySchema updated = governanceService.addMetric("ont-1", good, true);
        assertThat(updated.getMetrics()).hasSize(1);
        assertThat(updated.getMetrics().get(0).getId()).isNotBlank();
        assertThat(updated.getMetrics().get(0).getUnit()).isEqualTo("USD");
    }
}
