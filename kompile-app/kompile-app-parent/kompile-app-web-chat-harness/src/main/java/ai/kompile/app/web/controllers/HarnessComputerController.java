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

import ai.kompile.app.services.agent.HarnessComputerWebService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;

/**
 * Web harness REST surface for inspecting desktop/sandbox status, taking live screenshots,
 * streaming live MJPEG video, browsing/playing saved session replays, and sending confirmed
 * pointer/keyboard actions locally or to a remote mTLS peer.
 */
@RestController
@RequestMapping("/api/agents/chat/computer")
public class HarnessComputerController {

    private static final Logger log = LoggerFactory.getLogger(HarnessComputerController.class);
    private static final MediaType MJPEG_MEDIA_TYPE = MediaType.parseMediaType(
            "multipart/x-mixed-replace; boundary=" + HarnessComputerWebService.MJPEG_BOUNDARY);

    public record ScreenshotRequest(String peer, String record) { }

    private final HarnessComputerWebService service;

    public HarnessComputerController(HarnessComputerWebService service) {
        this.service = service;
    }

    @GetMapping("/status")
    public ObjectNode status(@RequestParam(required = false) String peer) {
        return invoke(() -> service.status(peer));
    }

    @GetMapping("/permission")
    public ObjectNode getPermission(
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String workspace) {
        return invoke(() -> service.getComputerPermission(sessionId, workspace));
    }

    @PostMapping("/permission")
    public ObjectNode setPermission(@RequestBody HarnessComputerWebService.PermissionRequest request) {
        return invoke(() -> service.setComputerPermission(request));
    }

    @PostMapping("/screenshot")
    public ObjectNode screenshot(@RequestBody(required = false) ScreenshotRequest request) {
        return invoke(() -> service.screenshot(
                request == null ? null : request.peer(),
                request == null ? null : request.record()));
    }

    @PostMapping("/action")
    public ObjectNode action(@RequestBody HarnessComputerWebService.ActionRequest request) {
        return invoke(() -> service.action(request));
    }

    @GetMapping("/stream")
    public ResponseEntity<StreamingResponseBody> stream(
            @RequestParam(defaultValue = "4") int fps,
            @RequestParam(required = false) String peer,
            @RequestParam(required = false) String record) {
        int clampedFps = Math.max(1, Math.min(10, fps));
        StreamingResponseBody body = outputStream -> service.streamMjpeg(outputStream, clampedFps, peer, record);
        return ResponseEntity.ok()
                .contentType(MJPEG_MEDIA_TYPE)
                .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate")
                .header("Pragma", "no-cache")
                .header("X-Accel-Buffering", "no")
                .body(body);
    }

    public ObjectNode listReplays() {
        return listReplays(null);
    }

    @GetMapping("/replays")
    public ObjectNode listReplays(@RequestParam(required = false) String surface) {
        return invoke(() -> service.listReplays(surface));
    }

    @GetMapping("/replays/{recordingId}")
    public ObjectNode getReplay(@PathVariable String recordingId) {
        return invoke(() -> service.getReplay(recordingId));
    }

    @GetMapping("/replays/{recordingId}/export")
    public ObjectNode exportReplay(
            @PathVariable String recordingId,
            @RequestParam(defaultValue = "jsonl") String format) {
        return invoke(() -> service.exportReplay(recordingId, format));
    }

    @DeleteMapping("/replays/{recordingId}")
    public ObjectNode deleteReplay(@PathVariable String recordingId) {
        return invoke(() -> service.deleteReplay(recordingId));
    }

    @GetMapping("/replays/{recordingId}/frames/{frameFile}")
    public ResponseEntity<StreamingResponseBody> getReplayFrame(
            @PathVariable String recordingId,
            @PathVariable String frameFile) {
        try {
            HarnessComputerWebService.ReplayFrame frame = service.resolveReplayFrame(recordingId, frameFile);
            StreamingResponseBody body = out -> Files.copy(frame.path(), out);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(frame.mimeType()))
                    .contentLength(frame.length())
                    .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                    .header("X-Content-Type-Options", "nosniff")
                    .body(body);
        } catch (IllegalArgumentException badReq) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, badReq.getMessage(), badReq);
        } catch (NoSuchFileException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage(), missing);
        } catch (IOException io) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, io.getMessage(), io);
        }
    }

    @FunctionalInterface
    private interface ActionSupplier {
        ObjectNode get() throws IOException;
    }

    private ObjectNode invoke(ActionSupplier supplier) {
        try {
            return supplier.get();
        } catch (IllegalArgumentException badReq) {
            log.warn("Harness computer validation error (400): {}", badReq.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, badReq.getMessage(), badReq);
        } catch (IOException io) {
            log.warn("Harness computer execution error (502): {}", io.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, io.getMessage(), io);
        }
    }
}
