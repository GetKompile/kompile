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
    public ResponseEntity<List<CodeReview>> list(
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String query) {
        List<CodeReview> reviews = store.list(targetType, status, projectDirectory);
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
    public ResponseEntity<CodeReview> get(
            @PathVariable String targetType,
            @PathVariable String targetId) {
        return ResponseEntity.ok(store.getOrEmpty(targetType, targetId));
    }

    @PutMapping("/{targetType}/{targetId}/decision")
    public ResponseEntity<?> submitDecision(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @RequestBody DecisionRequest request) {
        try {
            CodeReview updated = store.submitDecision(
                    targetType, targetId, request.status(), request.summary(),
                    request.reviewer(), request.projectDirectory());
            return ResponseEntity.ok(updated);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/{targetType}/{targetId}/files/viewed")
    public ResponseEntity<?> setFileViewed(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @RequestBody ViewedFileRequest request) {
        try {
            CodeReview updated = store.setFileViewed(
                    targetType, targetId, request.filePath(), request.viewed(), request.projectDirectory());
            return ResponseEntity.ok(updated);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/{targetType}/{targetId}/comments")
    public ResponseEntity<?> addComment(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @RequestBody CommentInput request) {
        try {
            CodeReview updated = store.addComment(targetType, targetId, request);
            return ResponseEntity.ok(updated);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PatchMapping("/{targetType}/{targetId}/comments/{commentId}")
    public ResponseEntity<?> updateComment(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @PathVariable String commentId,
            @RequestBody CommentUpdateInput request) {
        try {
            CodeReview updated = store.updateComment(targetType, targetId, commentId, request);
            return ResponseEntity.ok(updated);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/{targetType}/{targetId}/comments/{commentId}")
    public ResponseEntity<CodeReview> deleteComment(
            @PathVariable String targetType,
            @PathVariable String targetId,
            @PathVariable String commentId) {
        return ResponseEntity.ok(store.deleteComment(targetType, targetId, commentId));
    }

    public record DecisionRequest(String status, String summary, String reviewer, String projectDirectory) {}

    public record ViewedFileRequest(String filePath, boolean viewed, String projectDirectory) {}
}
