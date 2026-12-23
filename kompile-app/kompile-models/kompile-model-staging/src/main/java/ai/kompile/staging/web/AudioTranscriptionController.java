/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.staging.web;

import ai.kompile.staging.execution.audio.AudioTranscriptionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Speech-to-Text REST controller exposing both Kompile's {@code /api/audio/transcribe}
 * and OpenAI-compatible {@code /v1/audio/transcriptions} endpoints.
 */
@RestController
public class AudioTranscriptionController {

    private static final Logger LOG = LoggerFactory.getLogger(AudioTranscriptionController.class);

    private final AudioTranscriptionService service;
    private final String transferToken;

    public AudioTranscriptionController(
            AudioTranscriptionService service,
            @Value("${kompile.staging.artifact-transfer-token:}") String transferToken) {
        this.service = service;
        this.transferToken = transferToken == null ? "" : transferToken;
    }

    @PostMapping(value = {"/api/audio/transcribe", "/v1/audio/transcriptions"},
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> transcribe(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "model", required = false) String model,
            @RequestParam(value = "language", required = false) String language,
            @RequestParam(value = "task", required = false, defaultValue = "transcribe") String task,
            @RequestParam(value = "prompt", required = false) String prompt,
            @RequestParam(value = "response_format", required = false, defaultValue = "verbose_json") String responseFormat,
            @RequestParam(value = "beam_size", required = false, defaultValue = "1") int beamSize) {
        if (!authenticated(authorization)) {
            return error(HttpStatus.UNAUTHORIZED, "AUDIO_TRANSFER_UNAUTHORIZED",
                    "A valid staging artifact bearer token is required");
        }
        if (file == null || file.isEmpty()) {
            return error(HttpStatus.BAD_REQUEST, "AUDIO_REQUEST_INVALID", "Audio file upload must not be empty");
        }

        Path tempAudio = null;
        try {
            String suffix = extractSuffix(file.getOriginalFilename());
            tempAudio = Files.createTempFile("kompile-stt-", suffix);
            file.transferTo(tempAudio);

            AudioTranscriptionService.TranscribeResponse res = service.transcribe(
                    new AudioTranscriptionService.TranscribeCommand(
                            tempAudio, model, language, task, true, prompt, beamSize));

            String fmt = responseFormat == null ? "verbose_json" : responseFormat.trim().toLowerCase();
            if ("text".equals(fmt)) {
                return ResponseEntity.ok()
                        .contentType(MediaType.TEXT_PLAIN)
                        .body(res.text());
            }
            if ("json".equals(fmt)) {
                return ResponseEntity.ok(Map.of("text", res.text()));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("task", task);
            body.put("language", res.language());
            body.put("duration", res.durationSeconds());
            body.put("text", res.text());
            body.put("model", res.modelId());
            body.put("architecture", res.architecture());
            body.put("segments", res.segments());
            return ResponseEntity.ok(body);
        } catch (AudioTranscriptionService.ModelUnavailableException unavailable) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "AUDIO_MODEL_UNAVAILABLE", unavailable.getMessage());
        } catch (IllegalArgumentException invalid) {
            return error(HttpStatus.BAD_REQUEST, "AUDIO_REQUEST_INVALID", invalid.getMessage());
        } catch (Exception failure) {
            LOG.error("Audio transcription failed", failure);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "AUDIO_TRANSCRIPTION_FAILED",
                    "Audio transcription failed: " + failure.getMessage());
        } finally {
            if (tempAudio != null) {
                try { Files.deleteIfExists(tempAudio); } catch (Exception ignored) { }
            }
        }
    }

    @PostMapping("/api/audio/transcribe/unload")
    public ResponseEntity<?> unload(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        if (!authenticated(authorization)) {
            return error(HttpStatus.UNAUTHORIZED, "AUDIO_TRANSFER_UNAUTHORIZED",
                    "A valid staging artifact bearer token is required");
        }
        boolean unloaded = service.unloadActiveModel();
        return ResponseEntity.ok(Map.of("unloaded", unloaded, "loaded", service.isModelLoaded()));
    }

    private boolean authenticated(String authorization) {
        if (transferToken.isBlank()) {
            return true;
        }
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return false;
        }
        byte[] expected = transferToken.getBytes(StandardCharsets.UTF_8);
        byte[] actual = authorization.substring("Bearer ".length()).trim().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    private static String extractSuffix(String originalFilename) {
        if (originalFilename == null) return ".wav";
        int dot = originalFilename.lastIndexOf('.');
        if (dot >= 0 && dot < originalFilename.length() - 1) {
            String ext = originalFilename.substring(dot).replaceAll("[^a-zA-Z0-9.]", "");
            if (ext.length() >= 2 && ext.length() <= 8) return ext;
        }
        return ".wav";
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of(
                "status", status.value(),
                "code", code,
                "message", message == null ? code : message));
    }
}
