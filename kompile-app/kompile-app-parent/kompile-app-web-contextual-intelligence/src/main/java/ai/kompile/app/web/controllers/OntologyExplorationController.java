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

import ai.kompile.app.ontology.OntologySemanticExplorationService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Curated semantic-layer exploration, readiness, path discovery, and answerability pre-flight
 * endpoints under {@code /api/graph-ontology}.
 */
@RestController
@RequestMapping("/api/graph-ontology")
public class OntologyExplorationController {

    private final OntologySemanticExplorationService explorationService;

    public OntologyExplorationController(OntologySemanticExplorationService explorationService) {
        this.explorationService = explorationService;
    }

    public record AnswerableRequest(Long factSheetId, String question) {}

    @GetMapping("/readiness")
    public ResponseEntity<OntologySemanticExplorationService.ReadinessReport> readiness(
            @RequestParam long factSheetId) {
        return ResponseEntity.ok(explorationService.checkReadiness(factSheetId));
    }

    @GetMapping("/terms")
    public ResponseEntity<?> searchTerms(@RequestParam long factSheetId,
                                         @RequestParam(required = false) String query,
                                         @RequestParam(defaultValue = "50") int limit) {
        try {
            return ResponseEntity.ok(explorationService.searchTerms(factSheetId, query, limit));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/terms/{termName}")
    public ResponseEntity<?> getTerm(@PathVariable String termName,
                                     @RequestParam long factSheetId) {
        try {
            return ResponseEntity.ok(explorationService.getTermDetail(factSheetId, termName));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/terms/{fromTerm}/path/{toTerm}")
    public ResponseEntity<?> findPath(@PathVariable String fromTerm,
                                      @PathVariable String toTerm,
                                      @RequestParam long factSheetId) {
        try {
            return ResponseEntity.ok(explorationService.findConceptPath(factSheetId, fromTerm, toTerm));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/answerable")
    public ResponseEntity<?> checkAnswerable(@RequestBody AnswerableRequest request) {
        if (request == null || request.factSheetId() == null || request.question() == null || request.question().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "factSheetId and question are required"));
        }
        try {
            return ResponseEntity.ok(explorationService.checkAnswerable(request.factSheetId(), request.question()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }
}
