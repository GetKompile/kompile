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

import ai.kompile.app.services.coding.BuildProvenanceWebService;
import ai.kompile.app.services.coding.BuildProvenanceWebService.BuildDetailView;
import ai.kompile.app.services.coding.BuildProvenanceWebService.BuildListResponse;
import ai.kompile.app.services.coding.BuildProvenanceWebService.BuildRecordView;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * REST controller exposing the Coding Tools Build Browser ({@code /api/coding/builds}),
 * aligning build provenance records with conversations and lazy build-output inspection.
 */
@RestController
@RequestMapping("/api/coding/builds")
@CrossOrigin(origins = "*")
public class CodingBuildsController {

    private final BuildProvenanceWebService service;

    @Autowired
    public CodingBuildsController(BuildProvenanceWebService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<BuildListResponse> list(
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String buildTool,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String branch,
            @RequestParam(required = false) String commit,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDir,
            @RequestParam(required = false) Integer limit) {
        return ResponseEntity.ok(service.listBuilds(
                projectDirectory, sessionId, buildTool, status, branch, commit,
                query, sortBy, sortDir, limit));
    }

    @GetMapping("/{id}")
    public ResponseEntity<BuildDetailView> detail(
            @PathVariable String id,
            @RequestParam(required = false) String projectDirectory) {
        BuildDetailView detail = service.getBuildDetail(id, projectDirectory);
        if (detail == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(detail);
    }

    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<List<BuildRecordView>> bySession(@PathVariable String sessionId) {
        return ResponseEntity.ok(service.listBuildsForSession(sessionId));
    }
}
