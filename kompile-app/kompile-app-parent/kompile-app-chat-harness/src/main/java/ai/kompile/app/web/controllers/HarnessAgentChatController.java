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

import ai.kompile.app.services.agent.ChatHarnessClient;
import ai.kompile.app.web.dto.AgentChatRequest;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

/**
 * Slim {@code /api/agents/chat} controller forwarding directly to {@link ChatHarnessClient}.
 *
 * <p>Mirrors the browser harness endpoints of {@code AgentChatController} without requiring
 * {@code kompile-app-agent}, Hibernate/JPA, RAG, or graph backends.</p>
 */
@RestController
@RequestMapping("/api/agents/chat")
@CrossOrigin(origins = "*")
public class HarnessAgentChatController {

    private static final long MAX_HARNESS_SSE_TIMEOUT = 1_815_000L;

    private final ChatHarnessClient harnessClient;

    public HarnessAgentChatController(ChatHarnessClient harnessClient) {
        this.harnessClient = harnessClient;
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChat(@RequestBody AgentChatRequest request) {
        SseEmitter emitter = new SseEmitter(MAX_HARNESS_SSE_TIMEOUT);
        try {
            harnessClient.executeChat(request, emitter);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        } catch (IllegalStateException busy) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, busy.getMessage(), busy);
        }
        return emitter;
    }

    @PostMapping("/cancel/{processId}")
    public ResponseEntity<Map<String, Object>> cancelChat(@PathVariable String processId) {
        boolean cancelled = harnessClient.cancel(processId);
        return ResponseEntity.ok(Map.of(
                "processId", processId,
                "cancelled", cancelled));
    }

    @GetMapping("/active-run")
    public Map<String, Object> activeRun(
            @RequestParam String sessionId,
            @RequestParam(required = false) String workingDirectory) {
        try {
            return harnessClient.activeRun(sessionId, workingDirectory);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    @GetMapping(value = "/events/{processId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter reconnectChat(
            @PathVariable String processId,
            @RequestParam(defaultValue = "0") long after) {
        SseEmitter emitter = new SseEmitter(MAX_HARNESS_SSE_TIMEOUT);
        try {
            harnessClient.reconnect(processId, after, emitter);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        } catch (IllegalStateException expired) {
            throw new ResponseStatusException(HttpStatus.GONE, expired.getMessage(), expired);
        }
        return emitter;
    }

    @PostMapping("/control/{processId}")
    public ResponseEntity<Map<String, Object>> controlChat(
            @PathVariable String processId,
            @RequestBody JsonNode frame) {
        try {
            Map<String, Object> result = harnessClient.control(processId, frame);
            return ResponseEntity.status(Boolean.TRUE.equals(result.get("accepted"))
                    ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT).body(result);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("accepted", false, "message", invalid.getMessage()));
        }
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        return ResponseEntity.ok(Map.of(
                "status", "ok",
                "service", "agent-chat",
                "mode", "harness",
                "engine", "kompile-cli-main"));
    }

    @GetMapping("/capabilities")
    public ResponseEntity<JsonNode> capabilities(
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(defaultValue = "false") boolean refresh,
            @RequestParam(required = false) String sessionId) {
        return ResponseEntity.ok(sessionId == null || sessionId.isBlank()
                ? harnessClient.capabilities(workingDirectory, refresh)
                : harnessClient.capabilities(workingDirectory, refresh, sessionId));
    }

    @GetMapping("/session-config")
    public ResponseEntity<JsonNode> sessionConfig(
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String modelVendor) {
        return ResponseEntity.ok(
                harnessClient.configSnapshot(sessionId, workingDirectory, modelVendor));
    }

    @PostMapping("/session-setup")
    public ResponseEntity<JsonNode> sessionSetup(@RequestBody SessionSetupRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a chat to configure");
        }
        String action = request.action() == null || request.action().isBlank() ? "catalog" : request.action();
        try {
            JsonNode result = harnessClient.setupSession(
                    request.sessionId(), request.workingDirectory(), action, request.selection());
            if ("update".equals(action) && !result.path("ok").asBoolean(false)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        result.path("status").asText("Session setup failed; the chat was not changed"));
            }
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    public record SessionSetupRequest(String sessionId, String workingDirectory, String action, JsonNode selection) {
    }

    @GetMapping("/session-insights")
    public ResponseEntity<JsonNode> sessionInsights(
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String workingDirectory) {
        try {
            return ResponseEntity.ok(harnessClient.insightsSnapshot(sessionId, workingDirectory));
        } catch (IllegalStateException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage(), unavailable);
        }
    }

    @GetMapping(value = "/timeline/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamTimeline(
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String workingDirectory) {
        SseEmitter emitter = new SseEmitter(0L);
        try {
            harnessClient.followTimeline(sessionId, workingDirectory, emitter);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        } catch (IllegalStateException busy) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, busy.getMessage(), busy);
        }
        return emitter;
    }

    @PostMapping("/workflow/approve")
    public ResponseEntity<Map<String, Object>> approveWorkflowGate(
            @RequestBody WorkflowApproveRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        try {
            return ResponseEntity.ok(harnessClient.approveWorkflowGate(
                    request.sessionId(), request.workingDirectory(), request.gate()));
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        } catch (IllegalStateException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage(), unavailable);
        }
    }

    public record WorkflowApproveRequest(String sessionId, String workingDirectory, String gate) {
    }

    @GetMapping("/context-budget")
    public ResponseEntity<Map<String, Object>> contextBudget(
            @RequestParam(required = false, defaultValue = "coder") String agentName,
            @RequestParam(required = false) String workingDirectory) {
        return ResponseEntity.ok(harnessClient.contextBudget(agentName, workingDirectory));
    }

    @PostMapping("/compact")
    public ResponseEntity<Map<String, Object>> compact(@RequestBody(required = false) Map<String, Object> request) {
        return ResponseEntity.ok(Map.of(
                "compacted", false,
                "managedBy", "kompile-cli-main",
                "reason", "The CLI harness owns transcript compaction automatically"));
    }

    @PutMapping("/agents/{name}/skip-permissions")
    public ResponseEntity<Map<String, Object>> updateSkipPermissions(
            @PathVariable String name,
            @RequestBody(required = false) Map<String, Boolean> body) {
        boolean skip = body == null || body.getOrDefault("skipPermissions", true);
        return ResponseEntity.ok(Map.of(
                "agent", name,
                "skipPermissions", skip,
                "scope", "request"));
    }
}
