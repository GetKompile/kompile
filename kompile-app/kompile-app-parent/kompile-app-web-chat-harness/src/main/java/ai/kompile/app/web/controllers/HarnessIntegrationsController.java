/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessIntegrationsWebService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;

/**
 * Browser-facing REST controller for CLI-backed NoteSync / Obsidian integration controls
 * inside the Web Chat Harness ({@code kompile auth source sync-config|list|test|pull|sync}).
 */
@RestController
@RequestMapping("/api/agents/chat/integrations")
public class HarnessIntegrationsController {

    public record SyncConfigUpdateRequest(
            Boolean obsidianEnabled,
            Boolean obsidianFileWatchEnabled,
            Boolean notionEnabled,
            Boolean schedulerEnabled,
            Long schedulerCheckIntervalMs) { }

    private final HarnessIntegrationsWebService service;

    public HarnessIntegrationsController(HarnessIntegrationsWebService service) {
        this.service = service;
    }

    @GetMapping("/sync-config")
    public ObjectNode getSyncConfig() {
        return invoke(service::getSyncConfig);
    }

    @PutMapping("/sync-config")
    public ObjectNode updateSyncConfig(@RequestBody SyncConfigUpdateRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required");
        }
        return invoke(() -> service.updateSyncConfig(
                request.obsidianEnabled(),
                request.obsidianFileWatchEnabled(),
                request.notionEnabled(),
                request.schedulerEnabled(),
                request.schedulerCheckIntervalMs()));
    }

    @GetMapping("/sync-connections")
    public ObjectNode listSyncConnections(@RequestParam long factSheetId) {
        return invoke(() -> service.listSyncConnections(factSheetId));
    }

    @PostMapping("/sync-connections/{id}/test")
    public ObjectNode testSyncConnection(@PathVariable long id) {
        return invoke(() -> service.testSyncConnection(id));
    }

    @PostMapping("/sync-connections/{id}/pull")
    public ObjectNode pullSyncConnection(@PathVariable long id) {
        return invoke(() -> service.pullSyncConnection(id));
    }

    @PostMapping("/sync-connections/{id}/sync")
    public ObjectNode triggerSyncConnection(@PathVariable long id) {
        return invoke(() -> service.triggerSyncConnection(id));
    }

    @FunctionalInterface
    private interface Action {
        ObjectNode run() throws IOException;
    }

    private static ObjectNode invoke(Action action) {
        try {
            return action.run();
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage(), invalid);
        } catch (IOException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage(), unavailable);
        }
    }
}
