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

import ai.kompile.app.services.coding.CodingToolsLiveEventsService;
import ai.kompile.app.services.coding.CodingToolsLiveEventsService.LiveDiffEvent;
import ai.kompile.app.services.coding.ConversationDiffsService;
import ai.kompile.app.services.coding.ConversationDiffsService.ConversationFileDiff;
import ai.kompile.app.services.coding.ConversationDiffsService.ConversationReviewDetail;
import ai.kompile.app.services.coding.ConversationDiffsService.ConversationReviewSummary;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

/**
 * REST controller exposing GitHub-PR-like conversation review threads aggregating
 * Diff Index entries, JGit drafts, transcript turns, persisted code review state,
 * and a real-time SSE stream for newly indexed diffs.
 */
@RestController
@RequestMapping("/api/coding/conversations")
@CrossOrigin(origins = "*")
public class ConversationDiffsController {

    private final ConversationDiffsService service;
    private final CodingToolsLiveEventsService liveEventsService;

    @Autowired
    public ConversationDiffsController(ConversationDiffsService service,
                                       @Autowired(required = false) CodingToolsLiveEventsService liveEventsService) {
        this.service = service;
        this.liveEventsService = liveEventsService;
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events() {
        if (liveEventsService == null) {
            SseEmitter empty = new SseEmitter(1_000L);
            empty.complete();
            return empty;
        }
        return liveEventsService.subscribe();
    }

    @GetMapping("/live-state")
    public ResponseEntity<LiveDiffEvent> liveState(
            @RequestParam(required = false, defaultValue = "true") boolean sync) {
        if (liveEventsService == null) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok(liveEventsService.currentSnapshot(sync));
    }

    @GetMapping
    public ResponseEntity<List<ConversationReviewSummary>> list(
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String agent,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) String reviewStatus,
            @RequestParam(required = false) Boolean hasDrafts,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDir,
            @RequestParam(required = false) Integer limit) {
        return ResponseEntity.ok(service.listConversations(
                projectDirectory, agent, source, model, reviewStatus, hasDrafts,
                query, sessionId, sortBy, sortDir, limit));
    }

    @GetMapping("/{sessionId}")
    public ResponseEntity<ConversationReviewDetail> detail(
            @PathVariable String sessionId,
            @RequestParam(required = false, defaultValue = "true") boolean includeContent,
            @RequestParam(required = false, defaultValue = "false") boolean compact) {
        ConversationReviewDetail detail = service.getConversation(sessionId, includeContent, compact);
        if (detail == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(detail);
    }

    @GetMapping("/{sessionId}/file-diff")
    public ResponseEntity<ConversationFileDiff> fileDiff(
            @PathVariable String sessionId,
            @RequestParam String filePath,
            @RequestParam(required = false, defaultValue = "true") boolean includeEntryDiffs) {
        ConversationFileDiff diff = service.getConversationFileDiff(sessionId, filePath, includeEntryDiffs);
        if (diff == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(diff);
    }
}
