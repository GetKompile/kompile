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

import ai.kompile.app.services.coding.DraftsWebService;
import ai.kompile.app.services.coding.DraftsWebService.DraftCard;
import ai.kompile.app.services.coding.DraftsWebService.DraftDetail;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * REST controller for browsing, reviewing, applying, rebasing, reverting, and discarding
 * version-controlled {@code .kompile/drafts.git} drafts.
 */
@RestController
@RequestMapping("/api/drafts")
@CrossOrigin(origins = "*")
public class DraftsController {

    private final DraftsWebService draftsService;

    public DraftsController(DraftsWebService draftsService) {
        this.draftsService = draftsService;
    }

    @GetMapping
    public ResponseEntity<List<DraftCard>> list(
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String agent,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDir,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        return ResponseEntity.ok(draftsService.listDrafts(
                projectDirectory, status, sessionId, agent, model, query, sortBy, sortDir, limit, offset));
    }

    @GetMapping("/projects")
    public ResponseEntity<List<String>> projects() {
        return ResponseEntity.ok(draftsService.discoverDraftProjects(null).stream()
                .map(Object::toString)
                .toList());
    }

    @GetMapping("/{draftId}")
    public ResponseEntity<?> detail(
            @PathVariable String draftId,
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String commitId,
            @RequestParam(required = false, defaultValue = "false") boolean includeFullFiles) {
        try {
            DraftDetail detail = draftsService.getDraft(draftId, projectDirectory, commitId, includeFullFiles);
            if (detail == null) {
                return ResponseEntity.notFound().build();
            }
            return ResponseEntity.ok(detail);
        } catch (DraftException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{draftId}/apply")
    public ResponseEntity<?> apply(
            @PathVariable String draftId,
            @RequestBody(required = false) DraftActionRequest request) {
        try {
            DraftActionRequest req = request != null ? request : new DraftActionRequest(null, null, null, null, null, null);
            return ResponseEntity.ok(draftsService.applyDraft(
                    draftId, req.projectDirectory(), req.commitId(), req.actor(), req.sessionId()));
        } catch (DraftException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{draftId}/revert")
    public ResponseEntity<?> revert(
            @PathVariable String draftId,
            @RequestBody DraftActionRequest request) {
        if (request == null || request.applyId() == null || request.applyId().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "applyId is required"));
        }
        try {
            return ResponseEntity.ok(draftsService.revertApply(
                    draftId, request.applyId(), request.projectDirectory(),
                    request.note(), request.actor(), request.sessionId()));
        } catch (DraftException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{draftId}/rebase")
    public ResponseEntity<?> rebase(
            @PathVariable String draftId,
            @RequestBody(required = false) DraftActionRequest request) {
        try {
            DraftActionRequest req = request != null ? request : new DraftActionRequest(null, null, null, null, null, null);
            return ResponseEntity.ok(draftsService.rebaseDraft(
                    draftId, req.projectDirectory(), req.note(), req.actor(), req.sessionId()));
        } catch (DraftException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{draftId}/discard")
    public ResponseEntity<?> discard(
            @PathVariable String draftId,
            @RequestBody(required = false) DraftActionRequest request) {
        try {
            DraftActionRequest req = request != null ? request : new DraftActionRequest(null, null, null, null, null, null);
            return ResponseEntity.ok(draftsService.discardDraft(
                    draftId, req.projectDirectory(), req.note(), req.actor(), req.sessionId()));
        } catch (DraftException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    public record DraftActionRequest(
            String projectDirectory,
            String commitId,
            String applyId,
            String note,
            String actor,
            String sessionId
    ) {}
}
