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

import ai.kompile.app.services.coding.CodeReviewStore;
import ai.kompile.app.services.coding.CodeReviewStore.CodeReview;
import ai.kompile.app.services.coding.CodeReviewStore.CommentInput;
import ai.kompile.app.services.coding.CodeReviewStore.CommentUpdateInput;
import ai.kompile.app.services.diffindex.DiffIndexService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * REST API for GitHub-PR-style code review workflows over conversation sessions, drafts,
 * and individual diff entries: submit decisions, mark files viewed, and manage inline
 * line-level comment threads.
 *
 * <p>Every endpoint requires {@code projectDirectory} (query parameter, or the request body's
 * field where the body has one): reviews are stored in {@code <project>/.kompile/code-reviews}.
 * A missing, relative, or non-directory project answers 400; nothing falls back to
 * {@code ~/.kompile}.</p>
 */
@RestController
@RequestMapping("/api/code-reviews")
@CrossOrigin(origins = "*")
public class CodeReviewController {

    private final CodeReviewStore store;
    private final DiffIndexService diffIndexService;

    public CodeReviewController(CodeReviewStore store) {
        this(store, null);
    }

    @Autowired
    public CodeReviewController(CodeReviewStore store,
                                @Autowired(required = false) DiffIndexService diffIndexService) {
        this.store = store;
        this.diffIndexService = diffIndexService;
    }

    @GetMapping
    public ResponseEntity<?> list(
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String query) {
        List<CodeReview> reviews;
        try {
            reviews = store.list(projectDirectory, targetType, status);
        } catch (IllegalArgumentException e) {
            return badRequest(e);
        }
        String sessionNeedle = sessionId != null && !sessionId.isBlank()
                ? sessionId.trim().toLowerCase(Locale.ROOT) : null;
        String queryNeedle = query != null && !query.isBlank()
                ? query.trim().toLowerCase(Locale.ROOT) : null;
        if (sessionNeedle == null && queryNeedle == null) {
            return ResponseEntity.ok(reviews);
        }
        if (diffIndexService != null) {
            diffIndexService.titleResolver().summaries(true);
        }
        List<CodeReview> filtered = reviews.stream()
                .filter(r -> matchesReviewFilter(r, sessionNeedle, queryNeedle))
                .toList();
        return ResponseEntity.ok(filtered);
    }

    private boolean matchesReviewFilter(CodeReview r, String sessionNeedle, String queryNeedle) {
        String convTitle = null;
        if ("session".equals(r.targetType) && diffIndexService != null && r.targetId != null) {
            convTitle = diffIndexService.titleResolver().resolveTitle(r.targetId, List.of(), true);
        }
        if (sessionNeedle != null) {
            boolean matchesId = r.targetId != null && r.targetId.toLowerCase(Locale.ROOT).contains(sessionNeedle);
            boolean matchesTitle = convTitle != null && convTitle.toLowerCase(Locale.ROOT).contains(sessionNeedle);
            if (!matchesId && !matchesTitle) {
                return false;
            }
        }
        if (queryNeedle != null) {
            if (r.targetId != null && r.targetId.toLowerCase(Locale.ROOT).contains(queryNeedle)) return true;
            if (convTitle != null && convTitle.toLowerCase(Locale.ROOT).contains(queryNeedle)) return true;
            if (r.summary != null && r.summary.toLowerCase(Locale.ROOT).contains(queryNeedle)) return true;
            if (r.reviewer != null && r.reviewer.toLowerCase(Locale.ROOT).contains(queryNeedle)) return true;
            return false;
        }
        return true;
    }

    @GetMapping("/{targetType}/{targetId}")
    public ResponseEntity<?> get(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @RequestParam(required = false) String projectDirectory) {
        try {
            return ResponseEntity.ok(store.getOrEmpty(projectDirectory, targetType, targetId));
        } catch (IllegalArgumentException e) {
            return badRequest(e);
        }
    }

    @PutMapping("/{targetType}/{targetId}/decision")
    public ResponseEntity<?> submitDecision(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @RequestParam(required = false) String projectDirectory,
            @RequestBody DecisionRequest request) {
        try {
            CodeReview updated = store.submitDecision(
                    project(projectDirectory, request.projectDirectory()), targetType, targetId,
                    request.status(), request.summary(), request.reviewer());
            return ResponseEntity.ok(updated);
        } catch (IllegalArgumentException e) {
            return badRequest(e);
        }
    }

    @PutMapping("/{targetType}/{targetId}/files/viewed")
    public ResponseEntity<?> setFileViewed(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @RequestParam(required = false) String projectDirectory,
            @RequestBody ViewedFileRequest request) {
        try {
            CodeReview updated = store.setFileViewed(
                    project(projectDirectory, request.projectDirectory()), targetType, targetId,
                    request.filePath(), request.viewed());
            return ResponseEntity.ok(updated);
        } catch (IllegalArgumentException e) {
            return badRequest(e);
        }
    }

    @PostMapping("/{targetType}/{targetId}/comments")
    public ResponseEntity<?> addComment(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @RequestParam(required = false) String projectDirectory,
            @RequestBody CommentInput request) {
        try {
            CodeReview updated = store.addComment(
                    project(projectDirectory, request.projectDirectory), targetType, targetId, request);
            return ResponseEntity.ok(updated);
        } catch (IllegalArgumentException e) {
            return badRequest(e);
        }
    }

    @PatchMapping("/{targetType}/{targetId}/comments/{commentId}")
    public ResponseEntity<?> updateComment(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @PathVariable String commentId,
            @RequestParam(required = false) String projectDirectory,
            @RequestBody CommentUpdateInput request) {
        try {
            CodeReview updated = store.updateComment(
                    project(projectDirectory, request.projectDirectory), targetType, targetId, commentId, request);
            return ResponseEntity.ok(updated);
        } catch (IllegalArgumentException e) {
            return badRequest(e);
        }
    }

    @DeleteMapping("/{targetType}/{targetId}/comments/{commentId}")
    public ResponseEntity<?> deleteComment(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @PathVariable String commentId,
            @RequestParam(required = false) String projectDirectory) {
        try {
            return ResponseEntity.ok(store.deleteComment(projectDirectory, targetType, targetId, commentId));
        } catch (IllegalArgumentException e) {
            return badRequest(e);
        }
    }

    /** The query parameter wins; the body's field covers callers that only send it there. */
    private static String project(String query, String body) {
        return query != null && !query.isBlank() ? query : body;
    }

    private static ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    public record DecisionRequest(String status, String summary, String reviewer, String projectDirectory) {}

    public record ViewedFileRequest(String filePath, boolean viewed, String projectDirectory) {}
}
