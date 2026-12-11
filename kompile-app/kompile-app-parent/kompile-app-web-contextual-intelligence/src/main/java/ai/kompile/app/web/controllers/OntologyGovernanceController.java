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
import ai.kompile.process.ontology.MetricDefinition;
import ai.kompile.process.ontology.OntologySchema;
import ai.kompile.process.ontology.OntologySqlValidator;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Governance endpoints under {@code /api/process/ontology}: expert certification, governed
 * derived metrics, and ontology-grounded SQL validation.
 */
@RestController
@RequestMapping("/api/process/ontology")
public class OntologyGovernanceController {

    private final OntologyGovernanceService governanceService;

    public OntologyGovernanceController(OntologyGovernanceService governanceService) {
        this.governanceService = governanceService;
    }

    public record SqlValidateRequest(String sql, Boolean requireSelectQuery) {}

    @PatchMapping("/{id}/certify")
    public ResponseEntity<?> certify(@PathVariable String id,
                                     @RequestBody OntologyGovernanceService.CertifyRequest request) {
        try {
            OntologySchema updated = governanceService.certify(id, request);
            return ResponseEntity.ok(updated);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/{id}/metrics")
    public ResponseEntity<?> listMetrics(@PathVariable String id) {
        try {
            List<MetricDefinition> metrics = governanceService.listMetrics(id);
            return ResponseEntity.ok(metrics);
        } catch (NoSuchElementException | IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{id}/metrics/validate")
    public ResponseEntity<?> validateMetric(@PathVariable String id, @RequestBody MetricDefinition metric) {
        try {
            OntologySqlValidator.SqlValidationResult result = governanceService.validateMetric(id, metric);
            if (result.syntaxError()) {
                return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(result);
            }
            return ResponseEntity.ok(result);
        } catch (NoSuchElementException | IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{id}/sql/validate")
    public ResponseEntity<?> validateSql(@PathVariable String id, @RequestBody SqlValidateRequest request) {
        if (request == null || request.sql() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "sql is required"));
        }
        try {
            boolean requireSelect = request.requireSelectQuery() == null || request.requireSelectQuery();
            OntologySqlValidator.SqlValidationResult result =
                    governanceService.validateSql(id, request.sql(), requireSelect);
            if (result.syntaxError()) {
                return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(result);
            }
            return ResponseEntity.ok(result);
        } catch (NoSuchElementException | IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{id}/metrics")
    public ResponseEntity<?> addMetric(@PathVariable String id,
                                       @RequestBody MetricDefinition metric,
                                       @RequestParam(defaultValue = "true") boolean validate) {
        try {
            OntologySchema updated = governanceService.addMetric(id, metric, validate);
            return ResponseEntity.status(HttpStatus.CREATED).body(updated);
        } catch (OntologyGovernanceService.MetricValidationException e) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(e.getValidationResult());
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/{id}/metrics/{metricId}")
    public ResponseEntity<?> updateMetric(@PathVariable String id,
                                          @PathVariable String metricId,
                                          @RequestBody MetricDefinition metric,
                                          @RequestParam(defaultValue = "true") boolean validate) {
        try {
            OntologySchema updated = governanceService.updateMetric(id, metricId, metric, validate);
            return ResponseEntity.ok(updated);
        } catch (OntologyGovernanceService.MetricValidationException e) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(e.getValidationResult());
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/{id}/metrics/{metricId}")
    public ResponseEntity<?> deleteMetric(@PathVariable String id, @PathVariable String metricId) {
        try {
            OntologySchema updated = governanceService.deleteMetric(id, metricId);
            return ResponseEntity.ok(updated);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }
}
