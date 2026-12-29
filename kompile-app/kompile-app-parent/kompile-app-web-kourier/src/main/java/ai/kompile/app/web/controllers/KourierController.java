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

import ai.kompile.app.services.kourier.KourierAggregationService;
import ai.kompile.app.services.kourier.KourierLiveEventsService;
import ai.kompile.app.services.kourier.KourierScheduleDispatcher;
import ai.kompile.cli.common.kourier.KourierModels.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * REST and SSE API for Kompile Kourier (:8085): multi-peer agent event cards (blocked &amp; concluded),
 * shared inbox triage &amp; replies, calendar timeline, and recurring task / reminder management.
 */
@RestController
@RequestMapping("/api/kourier")
@CrossOrigin(origins = "*")
public class KourierController {

    private final KourierAggregationService aggregation;
    private final KourierScheduleDispatcher dispatcher;
    private final KourierLiveEventsService liveEvents;

    @Autowired
    public KourierController(
            KourierAggregationService aggregation,
            KourierScheduleDispatcher dispatcher,
            KourierLiveEventsService liveEvents) {
        this.aggregation = aggregation;
        this.dispatcher = dispatcher;
        this.liveEvents = liveEvents;
    }

    public record TriageRequest(
            String itemId,
            String peer,
            String messageId,
            TriageState state,
            long snoozeUntilMs
    ) { }

    public record ReplyRequest(
            String peer,
            String sessionId,
            String targetSessionId,
            String replyToMessageId,
            String message
    ) { }

    public record ScheduleActionRequest(
            String peer,
            String action
    ) { }

    @GetMapping("/overview")
    public ResponseEntity<OverviewSnapshot> overview(
            @RequestParam(value = "peers", required = false) String peers,
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        return ResponseEntity.ok(aggregation.overview(parsePeerSet(peers), refresh));
    }

    @GetMapping("/peers")
    public ResponseEntity<List<PeerHealthSummary>> peers(
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        return ResponseEntity.ok(aggregation.listPeers(refresh));
    }

    @GetMapping("/events")
    public ResponseEntity<List<AgentEvent>> events(
            @RequestParam(value = "peers", required = false) String peers,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", defaultValue = "150") int limit) {
        return ResponseEntity.ok(aggregation.listEvents(parsePeerSet(peers), status, limit));
    }

    @GetMapping("/chats")
    public ResponseEntity<List<ChatPickerOption>> chats(
            @RequestParam(value = "peers", required = false) String peers) {
        return ResponseEntity.ok(aggregation.listChatPickerOptions(parsePeerSet(peers)));
    }

    @GetMapping(value = "/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        return liveEvents.subscribe();
    }

    @GetMapping("/sessions/tail")
    public ResponseEntity<?> tailSession(
            @RequestParam(value = "peer", defaultValue = "local") String peer,
            @RequestParam(value = "source", defaultValue = "kompile") String source,
            @RequestParam("sessionId") String sessionId,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        try {
            return ResponseEntity.ok(aggregation.tailSession(peer, source, sessionId, limit));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", e.getMessage()));
        }
    }

    @GetMapping(value = "/sessions/tail/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamSessionTail(
            @RequestParam(value = "peer", defaultValue = "local") String peer,
            @RequestParam(value = "source", defaultValue = "kompile") String source,
            @RequestParam("sessionId") String sessionId,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        return liveEvents.subscribeSessionTail(peer, source, sessionId, limit);
    }

    @GetMapping("/inbox")
    public ResponseEntity<List<InboxItem>> inbox(
            @RequestParam(value = "peers", required = false) String peers,
            @RequestParam(value = "kind", required = false) String kind,
            @RequestParam(value = "includeArchived", defaultValue = "false") boolean includeArchived,
            @RequestParam(value = "q", required = false) String query) {
        return ResponseEntity.ok(aggregation.listInbox(parsePeerSet(peers), kind, includeArchived, query));
    }

    @PostMapping("/inbox/triage")
    public ResponseEntity<?> triage(@RequestBody TriageRequest request) {
        if (request == null || request.itemId() == null || request.itemId().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "itemId is required"));
        }
        try {
            TriageRecord rec = aggregation.triageInbox(
                    request.itemId(), request.peer(), request.messageId(), request.state(), request.snoozeUntilMs());
            liveEvents.notifyChanged();
            return ResponseEntity.ok(Map.of("ok", true, "triage", rec));
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("ok", false, "error", e.getMessage()));
        }
    }

    @PostMapping("/inbox/reply")
    public ResponseEntity<?> reply(@RequestBody ReplyRequest request) {
        if (request == null || request.message() == null || request.message().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "message is required"));
        }
        try {
            Map<String, Object> result = aggregation.replyInbox(
                    request.peer(), request.sessionId(), request.targetSessionId(),
                    request.replyToMessageId(), request.message());
            liveEvents.notifyChanged();
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("ok", false, "error", e.getMessage()));
        }
    }

    @GetMapping("/calendar")
    public ResponseEntity<List<CalendarEntry>> calendar(
            @RequestParam(value = "from", defaultValue = "0") long fromMs,
            @RequestParam(value = "to", defaultValue = "0") long toMs,
            @RequestParam(value = "peers", required = false) String peers) {
        return ResponseEntity.ok(aggregation.listCalendar(fromMs, toMs, parsePeerSet(peers)));
    }

    @GetMapping("/models")
    public ResponseEntity<ModelCatalogResponse> models() {
        return ResponseEntity.ok(aggregation.listModelCatalog());
    }

    @GetMapping("/schedules")
    public ResponseEntity<List<ScheduleItem>> schedules(
            @RequestParam(value = "peers", required = false) String peers) {
        return ResponseEntity.ok(aggregation.listSchedules(parsePeerSet(peers)));
    }

    @PostMapping("/schedules")
    public ResponseEntity<?> upsertSchedule(
            @RequestBody ScheduleItem item,
            @RequestParam(value = "previousPeer", required = false) String previousPeer) {
        try {
            ScheduleItem saved = aggregation.upsertSchedule(item, previousPeer);
            liveEvents.notifyChanged();
            return ResponseEntity.ok(saved);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("ok", false, "error", e.getMessage()));
        }
    }

    @PostMapping("/schedules/{id}/action")
    public ResponseEntity<?> scheduleAction(
            @PathVariable("id") String id,
            @RequestBody ScheduleActionRequest request) {
        if (request == null || request.action() == null || request.action().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "action is required"));
        }
        try {
            String norm = request.action().trim().toLowerCase();
            if ("run-now".equals(norm) || "run_now".equals(norm)) {
                boolean isLocal = request.peer() == null || request.peer().isBlank()
                        || "local".equalsIgnoreCase(request.peer().trim());
                Optional<ScheduleItem> ran = isLocal
                        ? dispatcher.runNow(id)
                        : aggregation.scheduleAction(request.peer(), id, "run-now");
                liveEvents.notifyChanged();
                return ran.<ResponseEntity<?>>map(ResponseEntity::ok)
                        .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                                .body(Map.of("ok", false, "error", "Schedule not found: " + id)));
            }
            Optional<ScheduleItem> updated = aggregation.scheduleAction(request.peer(), id, norm);
            liveEvents.notifyChanged();
            return ResponseEntity.ok(Map.of(
                    "ok", true,
                    "deleted", "delete".equals(norm) || "remove".equals(norm),
                    "schedule", updated.orElse(null) != null ? updated.get() : Map.of()
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("ok", false, "error", e.getMessage()));
        }
    }

    @DeleteMapping("/schedules/{id}")
    public ResponseEntity<?> deleteSchedule(
            @PathVariable("id") String id,
            @RequestParam(value = "peer", required = false) String peer) {
        try {
            aggregation.scheduleAction(peer, id, "delete");
            liveEvents.notifyChanged();
            return ResponseEntity.ok(Map.of("ok", true, "deleted", true));
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("ok", false, "error", e.getMessage()));
        }
    }

    @GetMapping("/schedules/runs")
    public ResponseEntity<List<ScheduleRunRecord>> runs(
            @RequestParam(value = "peers", required = false) String peers,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        return ResponseEntity.ok(aggregation.listRuns(parsePeerSet(peers), limit));
    }

    private static Set<String> parsePeerSet(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        for (String token : raw.split(",")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) out.add(trimmed);
        }
        return out;
    }
}
