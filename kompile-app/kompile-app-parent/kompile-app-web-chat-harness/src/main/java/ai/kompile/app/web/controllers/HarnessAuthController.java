/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessAuthWebService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.NoSuchElementException;

/**
 * Browser-facing REST controller for CLI-backed provider authentication
 * ({@code kompile auth}). All credential storage and OAuth/native CLI login flows remain
 * owned by {@code kompile-cli-main}.
 */
@RestController
@RequestMapping("/api/agents/chat/auth")
public class HarnessAuthController {

    public record ApiKeyRequest(String provider, String credentialName, String apiKey, Boolean activate) { }
    public record SwitchRequest(String provider, String credentialName) { }
    public record LogoutRequest(String provider, String credentialName) { }
    public record LoginStartRequest(
            String provider,
            String method,
            String credentialName,
            Boolean manual,
            String enterpriseDomain,
            String gateway) { }
    public record LoginReplyRequest(String promptId, String value) { }

    private final HarnessAuthWebService service;

    public HarnessAuthController(HarnessAuthWebService service) {
        this.service = service;
    }

    @GetMapping("/status")
    public ObjectNode status() {
        return invoke(service::status);
    }

    @PostMapping("/api-key")
    public ObjectNode saveApiKey(@RequestBody ApiKeyRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.saveApiKey(
                request.provider(),
                request.credentialName(),
                request.apiKey(),
                request.activate() == null || request.activate()));
    }

    @PostMapping("/switch")
    public ObjectNode switchCredential(@RequestBody SwitchRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.switchCredential(request.provider(), request.credentialName()));
    }

    @PostMapping("/logout")
    public ObjectNode logout(@RequestBody LogoutRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.logout(request.provider(), request.credentialName()));
    }

    @PostMapping("/login/start")
    public ObjectNode startLogin(@RequestBody LoginStartRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.startLogin(
                request.provider(),
                request.method(),
                request.credentialName(),
                request.manual(),
                request.enterpriseDomain(),
                request.gateway()));
    }

    @GetMapping("/login/{flowId}")
    public ObjectNode pollLogin(@PathVariable String flowId) {
        return invoke(() -> service.pollLogin(flowId));
    }

    @PostMapping("/login/{flowId}/reply")
    public ObjectNode replyLogin(@PathVariable String flowId, @RequestBody LoginReplyRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Reply body is required");
        }
        return invoke(() -> service.replyLogin(flowId, request.promptId(), request.value()));
    }

    @PostMapping("/login/{flowId}/cancel")
    public ObjectNode cancelLogin(@PathVariable String flowId) {
        return invoke(() -> service.cancelLogin(flowId));
    }

    @FunctionalInterface
    private interface Action {
        ObjectNode run() throws IOException;
    }

    private static ObjectNode invoke(Action action) {
        try {
            return action.run();
        } catch (NoSuchElementException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage(), missing);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        } catch (IllegalStateException busy) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, busy.getMessage(), busy);
        } catch (IOException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage(), unavailable);
        }
    }
}
