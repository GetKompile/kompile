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

import ai.kompile.process.ontology.CertificationMetadata;
import ai.kompile.process.ontology.EntityTypeDefinition;
import ai.kompile.process.ontology.FieldDefinition;
import ai.kompile.process.ontology.FieldType;
import ai.kompile.process.ontology.OntologyInterchangeCodec;
import ai.kompile.process.ontology.OntologySchema;
import ai.kompile.process.service.ProcessEngineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OntologyInterchangeServiceTest {

    private ProcessEngineService processEngineService;
    private OntologyInterchangeService service;
    private OntologySchema stored;

    @BeforeEach
    void setUp() {
        processEngineService = mock(ProcessEngineService.class);
        service = new OntologyInterchangeService(processEngineService);

        stored = OntologySchema.builder()
                .id("ont-1")
                .name("Finance")
                .version(1)
                .entityTypes(List.of(
                        EntityTypeDefinition.builder()
                                .name("Invoice")
                                .physicalTableRef("fin.invoices")
                                .description("Approved invoice")
                                .certification(CertificationMetadata.certified("alice", "Locked"))
                                .fields(List.of(FieldDefinition.builder().name("id").type(FieldType.INTEGER).primaryKey(true).build()))
                                .build()))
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
    void exportAndDryRunImportOssieYamlSucceeds() throws Exception {
        OntologyInterchangeService.ExportResult exported =
                service.exportOntology("ont-1", 1, OntologyInterchangeCodec.InterchangeFormat.OSSIE);

        assertThat(exported.contentType()).isEqualTo("application/x-yaml");
        assertThat(exported.content()).contains("Invoice");

        OntologyInterchangeService.ImportResult dryRun = service.importOntology(
                exported.content(), OntologyInterchangeCodec.InterchangeFormat.OSSIE,
                "ont-1", true, true, false);
        assertThat(dryRun.dryRun()).isTrue();
        assertThat(dryRun.conflictReport().hasConflicts()).isFalse();
    }

    @Test
    void importRejectsCertifiedOverwriteUnlessExplicitlyAllowed() {
        String incomingYaml = """
                version: "1.0"
                id: ont-1
                name: Finance
                datasets:
                  - name: Invoice
                    source: fin.invoices
                    description: Unreviewed draft overwrite
                    fields:
                      - name: id
                        type: INTEGER
                """;

        assertThatThrownBy(() -> service.importOntology(
                incomingYaml, OntologyInterchangeCodec.InterchangeFormat.OSSIE,
                "ont-1", true, false, false))
                .isInstanceOf(OntologyInterchangeService.ImportConflictException.class);
    }
}
