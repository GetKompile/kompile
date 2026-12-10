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

import ai.kompile.app.services.coding.ScriptRunsWebService;
import ai.kompile.app.services.coding.ScriptRunsWebService.RegisteredScriptView;
import ai.kompile.app.services.coding.ScriptRunsWebService.ScriptRunDetailView;
import ai.kompile.app.services.coding.ScriptRunsWebService.ScriptRunListResponse;
import ai.kompile.app.services.coding.ScriptRunsWebService.ScriptRunView;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * REST controller exposing the Coding Tools Script Run Browser ({@code /api/coding/scripts}),
 * serving script executions aligned with conversations as well as registered script definitions.
 */
@RestController
@RequestMapping("/api/coding/scripts")
@CrossOrigin(origins = "*")
public class CodingScriptRunsController {

    private final ScriptRunsWebService service;

    @Autowired
    public CodingScriptRunsController(ScriptRunsWebService service) {
        this.service = service;
    }

    @GetMapping("/runs")
    public ResponseEntity<ScriptRunListResponse> listRuns(
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String scriptName,
            @RequestParam(required = false) String interpreter,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Boolean cached,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDir,
            @RequestParam(required = false) Integer limit) {
        return ResponseEntity.ok(service.listRuns(
                projectDirectory, sessionId, scriptName, interpreter, status,
                cached, source, query, sortBy, sortDir, limit));
    }

    @GetMapping("/runs/{id}")
    public ResponseEntity<ScriptRunDetailView> runDetail(
            @PathVariable String id,
            @RequestParam(required = false) String projectDirectory) {
        ScriptRunDetailView detail = service.getRunDetail(id, projectDirectory);
        if (detail == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(detail);
    }

    @GetMapping("/registry")
    public ResponseEntity<List<RegisteredScriptView>> registry(
            @RequestParam(required = false) String projectDirectory) {
        return ResponseEntity.ok(service.listRegisteredScripts(projectDirectory));
    }

    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<List<ScriptRunView>> bySession(@PathVariable String sessionId) {
        return ResponseEntity.ok(service.listRunsForSession(sessionId));
    }
}
