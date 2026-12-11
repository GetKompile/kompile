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

package ai.kompile.app.web.controllers;

import ai.kompile.app.ontology.OntologyGovernanceService;
import ai.kompile.app.ontology.OntologyInterchangeService;
import ai.kompile.app.ontology.OntologySemanticExplorationService;
import ai.kompile.process.ontology.OntologyInterchangeCodec;
import ai.kompile.process.ontology.OntologySchema;
import ai.kompile.process.ontology.OntologySqlValidator;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OntologyControllersTest {

    @Test
    void governanceInterchangeAndExplorationControllersReturnExpectedStatuses() throws Exception {
        OntologyGovernanceService gov = mock(OntologyGovernanceService.class);
        OntologyInterchangeService interchange = mock(OntologyInterchangeService.class);
        OntologySemanticExplorationService exploration = mock(OntologySemanticExplorationService.class);

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(
                new OntologyGovernanceController(gov),
                new OntologyInterchangeController(interchange),
                new OntologyExplorationController(exploration)).build();

        when(gov.certify(eq("ont-1"), any())).thenReturn(OntologySchema.builder().id("ont-1").version(2).build());
        mockMvc.perform(patch("/api/process/ontology/ont-1/certify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetKind\":\"ENTITY_TYPE\",\"targetName\":\"Order\",\"certified\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));

        when(gov.validateSql(eq("ont-1"), any(), eq(true))).thenReturn(
                new OntologySqlValidator.SqlValidationResult(false, true, List.of(), List.of(),
                        List.of(new OntologySqlValidator.ValidationIssue(
                                OntologySqlValidator.IssueCode.SYNTAX_ERROR,
                                OntologySqlValidator.IssueSeverity.ERROR,
                                "Bare expression rejected", null, null))));
        mockMvc.perform(post("/api/process/ontology/ont-1/sql/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sql\":\"SUM(x)\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.syntaxError").value(true));

        OntologyInterchangeCodec.ImportConflictReport conflict = new OntologyInterchangeCodec.ImportConflictReport(
                "model_import_conflict",
                List.of(new OntologyInterchangeCodec.ImportConflict(
                        OntologyInterchangeCodec.ConflictKind.CERTIFIED_OVERWRITE,
                        "EntityType", "Order", List.of("Order"), List.of("entityTypes", "Order"),
                        "Certified entity cannot be overwritten")),
                "Confirm overwrite",
                new OntologyInterchangeCodec.ImportDiffSummary(0, 1, 0, 0, 0));
        when(interchange.importOntology(any(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean()))
                .thenThrow(new OntologyInterchangeService.ImportConflictException(conflict));
        mockMvc.perform(post("/api/process/ontology/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"datasets: []\",\"format\":\"ossie\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail.code").value("model_import_conflict"));

        when(exploration.checkReadiness(1L)).thenReturn(
                new OntologySemanticExplorationService.ReadinessReport(
                        1L, true, true, "ont-1", "Sales", 2, 3, 2, 1, 10,
                        true, 0, 2, 1, 0.75, List.of(), List.of()));
        mockMvc.perform(get("/api/graph-ontology/readiness").param("factSheetId", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ready").value(true))
                .andExpect(jsonPath("$.certificationRatio").value(0.75));
    }
}
