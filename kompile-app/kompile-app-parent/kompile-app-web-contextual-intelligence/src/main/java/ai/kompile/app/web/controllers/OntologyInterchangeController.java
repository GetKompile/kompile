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

import ai.kompile.app.ontology.OntologyInterchangeService;
import ai.kompile.process.ontology.OntologyInterchangeCodec;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Portable ontology model interchange endpoints under {@code /api/process/ontology}:
 * export and import Apache Ossie YAML, NVIDIA Auto-Ontology YAML, OWL 2 Turtle, and Kompile JSON
 * with structured HTTP 409 conflict detection.
 */
@RestController
@RequestMapping("/api/process/ontology")
public class OntologyInterchangeController {

    private final OntologyInterchangeService interchangeService;

    public OntologyInterchangeController(OntologyInterchangeService interchangeService) {
        this.interchangeService = interchangeService;
    }

    public record ExportRequest(String ontologyId, Integer version, String format) {}

    public record ImportRequest(
            String content,
            String format,
            String targetOntologyId,
            Boolean replace,
            Boolean dryRun,
            Boolean allowCertifiedOverwrite
    ) {}

    @PostMapping("/export")
    public ResponseEntity<?> exportOntology(@RequestBody ExportRequest request) {
        if (request == null || request.ontologyId() == null || request.ontologyId().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "ontologyId is required"));
        }
        try {
            OntologyInterchangeCodec.InterchangeFormat format =
                    OntologyInterchangeCodec.InterchangeFormat.parse(request.format());
            OntologyInterchangeService.ExportResult result =
                    interchangeService.exportOntology(request.ontologyId(), request.version(), format);
            return ResponseEntity.ok(result);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Ontology export failed: " + e.getMessage()));
        }
    }

    @PostMapping("/import")
    public ResponseEntity<?> importOntology(@RequestBody ImportRequest request) {
        if (request == null || request.content() == null || request.content().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "content is required"));
        }
        try {
            OntologyInterchangeCodec.InterchangeFormat format =
                    OntologyInterchangeCodec.InterchangeFormat.parse(request.format());
            boolean replace = Boolean.TRUE.equals(request.replace());
            boolean dryRun = Boolean.TRUE.equals(request.dryRun());
            boolean allowCertified = Boolean.TRUE.equals(request.allowCertifiedOverwrite());
            OntologyInterchangeService.ImportResult result = interchangeService.importOntology(
                    request.content(), format, request.targetOntologyId(), replace, dryRun, allowCertified);
            return ResponseEntity.ok(result);
        } catch (OntologyInterchangeService.ImportConflictException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("detail", e.getReport()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                    .body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Ontology import failed: " + e.getMessage()));
        }
    }
}
