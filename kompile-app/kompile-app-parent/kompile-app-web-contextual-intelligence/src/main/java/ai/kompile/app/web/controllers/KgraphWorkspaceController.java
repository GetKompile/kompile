/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.contextualintelligence.KgraphWorkspaceService;
import ai.kompile.app.services.contextualintelligence.KgraphWorkspaceService.ActiveKgraphState;
import ai.kompile.app.services.contextualintelligence.KgraphWorkspaceService.ArtifactPreview;
import ai.kompile.app.services.contextualintelligence.KgraphWorkspaceService.KgraphActivationResult;
import ai.kompile.app.services.contextualintelligence.KgraphWorkspaceService.KgraphArchiveSummary;
import ai.kompile.app.services.contextualintelligence.KgraphWorkspaceService.KgraphInspectResponse;
import ai.kompile.app.services.contextualintelligence.KgraphWorkspaceService.LiveGraphEvent;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REST + SSE surface for portable {@code .kgraph} archive inspection, fuzzy-type &amp; opinion
 * analytics, and live graph change notifications under {@code /api/graph-ontology}.
 */
@RestController
@RequestMapping("/api/graph-ontology")
@CrossOrigin(origins = "*")
public class KgraphWorkspaceController {

    private final KgraphWorkspaceService service;

    public KgraphWorkspaceController(KgraphWorkspaceService service) {
        this.service = service;
    }

    @GetMapping("/kgraph/archives")
    public ResponseEntity<List<KgraphArchiveSummary>> listArchives(
            @RequestParam(required = false) String projectDirectory) {
        return ResponseEntity.ok(service.listArchives(projectDirectory));
    }

    @GetMapping("/kgraph/inspect")
    public ResponseEntity<?> inspectArchive(
            @RequestParam String path,
            @RequestParam(required = false, defaultValue = "250") int maxEntities,
            @RequestParam(required = false, defaultValue = "500") int maxRelations) {
        try {
            KgraphInspectResponse response = service.inspectArchive(path, maxEntities, maxRelations);
            return ResponseEntity.ok(response);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/kgraph/artifact")
    public ResponseEntity<?> readArtifact(
            @RequestParam String path,
            @RequestParam String name) {
        try {
            ArtifactPreview preview = service.readArtifact(path, name);
            return ResponseEntity.ok(preview);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping(value = "/kgraph/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events() {
        return service.subscribe();
    }

    @GetMapping("/kgraph/live-state")
    public ResponseEntity<LiveGraphEvent> liveState() {
        return ResponseEntity.ok(service.currentSnapshot());
    }

    @GetMapping("/kgraph/active")
    public ResponseEntity<Map<String, Object>> activeArchive() {
        ActiveKgraphState active = service.getActiveArchive();
        Map<String, Object> body = new LinkedHashMap<>();
        if (active == null) {
            body.put("active", false);
            return ResponseEntity.ok(body);
        }
        body.put("active", true);
        body.put("path", active.path());
        body.put("name", active.name());
        body.put("factSheetId", active.factSheetId());
        body.put("factSheetName", active.factSheetName());
        body.put("lastModified", active.lastModified());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/kgraph/activate")
    public ResponseEntity<?> activateArchive(@RequestBody(required = false) ActivateKgraphRequest request) {
        if (request == null || request.path() == null || request.path().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "path is required"));
        }
        try {
            KgraphActivationResult result = service.activateArchive(
                    request.path(),
                    request.factSheetId(),
                    Boolean.TRUE.equals(request.reload()));
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(503).body(Map.of("error", e.getMessage()));
        }
    }

    public record ActivateKgraphRequest(String path, Long factSheetId, Boolean reload) {}
}
