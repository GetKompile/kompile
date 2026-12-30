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
import ai.kompile.app.services.agent.ChatSessionLeaseRegistry;
import ai.kompile.app.services.agent.ProductChatSessionService;
import ai.kompile.app.web.dto.AgentChatRequest;
import ai.kompile.app.web.security.ProductChatHttpFilter;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

/**
 * Slim {@code /api/agents/chat} controller forwarding directly to {@link ChatHarnessClient}
 * (or {@link ProductChatSessionService} when a vertical product profile is active).
 *
 * <p>Mirrors the browser harness endpoints of {@code AgentChatController} without requiring
 * {@code kompile-app-agent}, Hibernate/JPA, RAG, or graph backends.</p>
 */
@RestController
@RequestMapping("/api/agents/chat")
@CrossOrigin(origins = "*")
public class HarnessAgentChatController {

    /** No server-side SSE timeout: HarnessReplayBuffer's 15s heartbeat detects dead sockets. */
    private static final long MAX_HARNESS_SSE_TIMEOUT = -1L;

    private final ChatHarnessClient harnessClient;
    private ProductChatSessionService productService;
    private ChatSessionLeaseRegistry leaseRegistry;

    public HarnessAgentChatController(ChatHarnessClient harnessClient) {
        this.harnessClient = harnessClient;
    }

    @Autowired(required = false)
    public void setProductChatSessionService(ProductChatSessionService productService) {
        this.productService = productService;
    }

    @Autowired(required = false)
    public void setChatSessionLeaseRegistry(ChatSessionLeaseRegistry leaseRegistry) {
        this.leaseRegistry = leaseRegistry;
    }

    @ExceptionHandler(ChatSessionLeaseRegistry.LeaseConflictException.class)
    public ResponseEntity<Map<String, Object>> handleLeaseConflict(
            ChatSessionLeaseRegistry.LeaseConflictException conflict) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.APPLICATION_JSON)
                .body(conflict.responseBody());
    }

    private static HttpServletRequest currentServletRequest(HttpServletRequest explicit) {
        if (explicit != null) return explicit;
        var attrs = RequestContextHolder.getRequestAttributes();
        return attrs instanceof ServletRequestAttributes sra ? sra.getRequest() : null;
    }

    private static String requestClientId(HttpServletRequest explicit) {
        HttpServletRequest req = currentServletRequest(explicit);
        if (req == null) return null;
        String header = req.getHeader(ChatSessionLeaseRegistry.CLIENT_ID_HEADER);
        if (header != null && !header.isBlank()) return header.trim();
        String param = req.getParameter("clientId");
        return param != null && !param.isBlank() ? param.trim() : null;
    }

    private static String requestClientLabel(HttpServletRequest explicit) {
        HttpServletRequest req = currentServletRequest(explicit);
        if (req == null) return null;
        String header = req.getHeader(ChatSessionLeaseRegistry.CLIENT_LABEL_HEADER);
        return header != null && !header.isBlank() ? header.trim() : null;
    }

    private void enforceWriteLease(String workingDirectory, String sessionId, HttpServletRequest explicit) {
        if (leaseRegistry == null || sessionId == null || sessionId.isBlank()) return;
        String clientId = requestClientId(explicit);
        if (clientId == null) return;
        leaseRegistry.assertWriteAllowed(workingDirectory, sessionId, clientId, requestClientLabel(explicit));
    }

    private void enforceRunWriteLease(String processId, HttpServletRequest explicit) {
        if (leaseRegistry == null) return;
        String clientId = requestClientId(explicit);
        if (clientId == null) return;
        harnessClient.resolveRunSession(processId).ifPresent(target ->
                leaseRegistry.assertWriteAllowed(target.workingDirectory(), target.sessionId(),
                        clientId, requestClientLabel(explicit)));
    }

    private boolean productMode() {
        return productService != null && productService.enabled();
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChat(@RequestBody AgentChatRequest request, HttpServletRequest servletRequest) {
        if (productMode()) {
            if (servletRequest != null && Boolean.TRUE.equals(
                    servletRequest.getAttribute(ProductChatHttpFilter.VALIDATED_TURN_ATTRIBUTE))) {
                request.setSkipPermissions(false);
            }
            return productService.stream(request);
        }
        String clientId = requestClientId(servletRequest);
        if (request != null) {
            enforceWriteLease(request.getWorkingDirectory(), request.getSessionId(), servletRequest);
        }
        SseEmitter emitter = new SseEmitter(MAX_HARNESS_SSE_TIMEOUT);
        try {
            if (clientId == null) {
                harnessClient.executeChat(request, emitter);
            } else {
                harnessClient.executeChat(request, emitter, clientId);
            }
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        } catch (IllegalStateException busy) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, busy.getMessage(), busy);
        }
        return emitter;
    }

    @PostMapping("/cancel/{processId}")
    public ResponseEntity<Map<String, Object>> cancelChat(@PathVariable String processId) {
        if (productMode()) {
            return ResponseEntity.ok(productService.cancel(processId));
        }
        enforceRunWriteLease(processId, null);
        boolean cancelled = harnessClient.cancel(processId);
        return ResponseEntity.ok(Map.of(
                "processId", processId,
                "cancelled", cancelled));
    }

    @GetMapping("/active-run")
    public Map<String, Object> activeRun(
            @RequestParam String sessionId,
            @RequestParam(required = false) String workingDirectory) {
        if (productMode()) {
            return productService.activeRun(sessionId, workingDirectory);
        }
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
        if (productMode()) {
            return productService.reconnect(processId, after);
        }
        SseEmitter emitter = new SseEmitter(MAX_HARNESS_SSE_TIMEOUT);
        String clientId = requestClientId(null);
        try {
            if (clientId == null) {
                harnessClient.reconnect(processId, after, emitter);
            } else {
                harnessClient.reconnect(processId, after, emitter, clientId);
            }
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
        if (productMode()) {
            Map<String, Object> result = productService.control(processId, frame);
            return ResponseEntity.status(Boolean.TRUE.equals(result.get("accepted"))
                    ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT).body(result);
        }
        enforceRunWriteLease(processId, null);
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
        if (productMode()) {
            return ResponseEntity.ok(Map.of(
                    "status", "ok",
                    "service", "product-chat",
                    "engine", "kompile-cli-main"));
        }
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
        if ("update".equals(action)) {
            enforceWriteLease(request.workingDirectory(), request.sessionId(), null);
        }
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
        String clientId = requestClientId(null);
        try {
            if (clientId == null) {
                harnessClient.followTimeline(sessionId, workingDirectory, emitter);
            } else {
                harnessClient.followTimeline(sessionId, workingDirectory, emitter, clientId);
            }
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
        enforceWriteLease(request.workingDirectory(), request.sessionId(), null);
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
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false, defaultValue = "false") boolean refresh) {
        return ResponseEntity.ok(sessionId == null || sessionId.isBlank()
                ? harnessClient.contextBudget(agentName, workingDirectory, null, refresh)
                : harnessClient.contextBudget(agentName, workingDirectory, sessionId, refresh));
    }

    @PostMapping("/context-settings")
    public ResponseEntity<Map<String, Object>> updateContextSettings(
            @RequestBody(required = false) com.fasterxml.jackson.databind.JsonNode body) {
        if (body == null || !body.isObject()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "Settings payload is required"));
        }
        String sessionId = body.path("sessionId").isTextual() ? body.path("sessionId").asText(null) : null;
        String workingDirectory = body.path("workingDirectory").isTextual() ? body.path("workingDirectory").asText(null) : null;
        enforceWriteLease(workingDirectory, sessionId, null);
        try {
            return ResponseEntity.ok(harnessClient.updateContextSettings(sessionId, workingDirectory, body));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false,
                    "error", invalid.getMessage() == null ? "Invalid context settings" : invalid.getMessage()));
        }
    }

    @PostMapping("/compact")
    public ResponseEntity<Map<String, Object>> compact(@RequestBody(required = false) Map<String, Object> request) {
        String sessionId = request != null && request.get("sessionId") instanceof String s ? s : null;
        String workingDirectory = request != null && request.get("workingDirectory") instanceof String s ? s : null;
        String focusInstruction = request != null && request.get("focusInstruction") instanceof String s ? s : null;
        enforceWriteLease(workingDirectory, sessionId, null);
        return ResponseEntity.ok(harnessClient.compact(sessionId, workingDirectory, focusInstruction));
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
