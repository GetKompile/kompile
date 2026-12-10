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

import ai.kompile.app.services.coding.TestMilestonesWebService;
import ai.kompile.app.services.coding.TestMilestonesWebService.MilestoneListResponse;
import ai.kompile.app.services.coding.TestMilestonesWebService.TestMilestoneDetailView;
import ai.kompile.app.services.coding.TestMilestonesWebService.TestMilestoneView;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * REST controller exposing the Coding Tools Test Milestones Browser ({@code /api/coding/milestones}),
 * aligning recorded test milestones with conversations, commits, and execution logs.
 */
@RestController
@RequestMapping("/api/coding/milestones")
@CrossOrigin(origins = "*")
public class CodingMilestonesController {

    private final TestMilestonesWebService service;

    @Autowired
    public CodingMilestonesController(TestMilestonesWebService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<MilestoneListResponse> list(
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String outcome,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String framework,
            @RequestParam(required = false) String branch,
            @RequestParam(required = false) String commit,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDir,
            @RequestParam(required = false) Integer limit) {
        return ResponseEntity.ok(service.listMilestones(
                projectDirectory, sessionId, module, outcome, source, framework,
                branch, commit, kind, tag, query, sortBy, sortDir, limit));
    }

    @GetMapping("/{id}")
    public ResponseEntity<TestMilestoneDetailView> detail(
            @PathVariable String id,
            @RequestParam(required = false) String projectDirectory) {
        TestMilestoneDetailView detail = service.getMilestoneDetail(id, projectDirectory);
        if (detail == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(detail);
    }

    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<List<TestMilestoneView>> bySession(@PathVariable String sessionId) {
        return ResponseEntity.ok(service.listMilestonesForSession(sessionId));
    }
}
