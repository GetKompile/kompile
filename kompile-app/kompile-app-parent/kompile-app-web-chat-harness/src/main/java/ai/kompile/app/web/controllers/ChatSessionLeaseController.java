/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.ChatSessionLeaseRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * REST endpoints for multi-client per-chat control leases: acquire/renew without disrupting an
 * active controller, transfer control seamlessly while work continues, release on close, and
 * inspect read-only lease state.
 */
@RestController
@RequestMapping("/api/agents/chat/lease")
@CrossOrigin(origins = "*")
public class ChatSessionLeaseController {

    private final ChatSessionLeaseRegistry leaseRegistry;
    private final ObjectMapper mapper;

    public ChatSessionLeaseController(ChatSessionLeaseRegistry leaseRegistry, ObjectMapper mapper) {
        this.leaseRegistry = leaseRegistry;
        this.mapper = mapper;
    }

    public record LeaseRequest(String sessionId, String workingDirectory, String clientId, String clientLabel) { }

    @GetMapping
    public ChatSessionLeaseRegistry.LeaseView inspect(
            @RequestParam String sessionId,
            @RequestParam(required = false) String workingDirectory,
            @RequestParam(required = false) String clientId) {
        return leaseRegistry.inspect(workingDirectory, sessionId, clientId);
    }

    @PostMapping("/acquire")
    public ChatSessionLeaseRegistry.LeaseView acquire(
            @RequestBody LeaseRequest request,
            @RequestHeader(value = ChatSessionLeaseRegistry.CLIENT_ID_HEADER, required = false) String headerClientId,
            @RequestHeader(value = ChatSessionLeaseRegistry.CLIENT_LABEL_HEADER, required = false) String headerLabel) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Lease request is required");
        }
        String clientId = firstNonBlank(request.clientId(), headerClientId);
        String clientLabel = firstNonBlank(request.clientLabel(), headerLabel);
        try {
            return leaseRegistry.acquire(request.workingDirectory(), request.sessionId(), clientId, clientLabel);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    @PostMapping("/transfer")
    public ChatSessionLeaseRegistry.LeaseView transfer(
            @RequestBody LeaseRequest request,
            @RequestHeader(value = ChatSessionLeaseRegistry.CLIENT_ID_HEADER, required = false) String headerClientId,
            @RequestHeader(value = ChatSessionLeaseRegistry.CLIENT_LABEL_HEADER, required = false) String headerLabel) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Transfer request is required");
        }
        String clientId = firstNonBlank(request.clientId(), headerClientId);
        String clientLabel = firstNonBlank(request.clientLabel(), headerLabel);
        try {
            return leaseRegistry.transfer(request.workingDirectory(), request.sessionId(), clientId, clientLabel);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        }
    }

    /**
     * Releases a held lease if the requester owns it. Accepts both {@code application/json} and
     * {@code text/plain} payloads so browser {@code navigator.sendBeacon} calls on tab unload work
     * without CORS preflight.
     */
    @PostMapping(value = "/release", consumes = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_PLAIN_VALUE, MediaType.ALL_VALUE})
    public ResponseEntity<Map<String, Object>> release(
            @RequestBody(required = false) String rawBody,
            @RequestHeader(value = ChatSessionLeaseRegistry.CLIENT_ID_HEADER, required = false) String headerClientId) {
        String sessionId = null;
        String workingDirectory = null;
        String clientId = headerClientId;
        if (rawBody != null && !rawBody.isBlank()) {
            try {
                JsonNode node = mapper.readTree(rawBody);
                if (node != null && node.isObject()) {
                    sessionId = node.path("sessionId").isTextual() ? node.path("sessionId").asText(null) : null;
                    workingDirectory = node.path("workingDirectory").isTextual() ? node.path("workingDirectory").asText(null) : null;
                    if (node.path("clientId").isTextual()) {
                        clientId = firstNonBlank(node.path("clientId").asText(null), clientId);
                    }
                }
            } catch (Exception ignored) {
                return ResponseEntity.badRequest().body(Map.of("released", false, "error", "Invalid release payload"));
            }
        }
        boolean released = leaseRegistry.release(workingDirectory, sessionId, clientId);
        return ResponseEntity.ok(Map.of("released", released));
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        return fallback != null && !fallback.isBlank() ? fallback : null;
    }
}
