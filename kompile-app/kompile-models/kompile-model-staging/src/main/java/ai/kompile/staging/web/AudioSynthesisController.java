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

import ai.kompile.staging.execution.audio.AudioSynthesisManifest;
import ai.kompile.staging.execution.audio.AudioSynthesisService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Standard same-origin pull contract for completed model-generated audio files.
 */
@RestController
@RequestMapping("/api/audio")
public class AudioSynthesisController {

    private static final Logger LOG = LoggerFactory.getLogger(AudioSynthesisController.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AudioSynthesisService service;
    private final String transferToken;

    public AudioSynthesisController(
            AudioSynthesisService service,
            @Value("${kompile.staging.artifact-transfer-token:}") String transferToken) {
        this.service = service;
        this.transferToken = transferToken == null ? "" : transferToken;
    }

    @PostMapping("/synthesize")
    public ResponseEntity<?> synthesize(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @Valid @RequestBody SynthesisRequest request) {
        if (!authenticated(authorization)) {
            return error(HttpStatus.UNAUTHORIZED, "AUDIO_TRANSFER_UNAUTHORIZED",
                    "A valid staging artifact bearer token is required");
        }
        try {
            AudioSynthesisManifest manifest = service.synthesize(
                    new AudioSynthesisService.SynthesisCommand(request.runId(), request.text(),
                            request.voice(), request.language(), request.configuration()));
            return ResponseEntity.ok(manifest);
        } catch (AudioSynthesisService.IdempotencyConflictException conflict) {
            return error(HttpStatus.CONFLICT, "AUDIO_RUN_CONFLICT", conflict.getMessage());
        } catch (AudioSynthesisService.ModelUnavailableException unavailable) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "AUDIO_MODEL_UNAVAILABLE",
                    unavailable.getMessage());
        } catch (AudioSynthesisService.InvalidGeneratedFileException invalid) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "AUDIO_GENERATION_INVALID",
                    invalid.getMessage());
        } catch (IllegalArgumentException invalid) {
            return error(HttpStatus.BAD_REQUEST, "AUDIO_REQUEST_INVALID", invalid.getMessage());
        } catch (Exception failure) {
            LOG.error("Audio synthesis failed for run {}", request.runId(), failure);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "AUDIO_SYNTHESIS_FAILED",
                    "Audio synthesis failed");
        }
    }

    /**
     * Real-time chunk-by-chunk audio synthesis endpoint.
     *
     * <p>Streams raw 16-bit signed little-endian mono PCM ({@code audio/pcm}) by default,
     * flushing every synthesized chunk immediately for low time-to-first-audio. When
     * {@code format="sse"} is requested, emits {@code audio.chunk} (base64 PCM16LE) and
     * {@code audio.done} Server-Sent Events.</p>
     */
    @PostMapping("/stream")
    public void stream(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @Valid @RequestBody StreamSynthesisRequest request,
            HttpServletResponse response) throws IOException {
        if (!authenticated(authorization)) {
            writeJsonError(response, HttpStatus.UNAUTHORIZED, "AUDIO_TRANSFER_UNAUTHORIZED",
                    "A valid staging artifact bearer token is required");
            return;
        }
        String format = (request.format() == null || request.format().isBlank())
                ? "pcm" : request.format().trim().toLowerCase();
        if (!"pcm".equals(format) && !"sse".equals(format)) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, "AUDIO_REQUEST_INVALID",
                    "format must be 'pcm' or 'sse'");
            return;
        }
        UUID runId = request.runId() != null ? request.runId() : UUID.randomUUID();
        try {
            AudioSynthesisService.SynthesisCommand command = new AudioSynthesisService.SynthesisCommand(
                    runId, request.text(), request.voice(), request.language(), request.configuration());
            AudioSynthesisService.StreamSpec spec = service.prepareStream(request.sampleRate());

            response.setStatus(HttpStatus.OK.value());
            response.setHeader("X-Audio-Sample-Rate", Integer.toString(spec.sampleRateHz()));
            response.setHeader("X-Audio-Channels", "1");
            response.setHeader("X-Audio-Format", "pcm_s16le");
            response.setHeader("X-Model-Id", spec.modelId());
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Cache-Control", "no-cache");
            response.setHeader("X-Accel-Buffering", "no");

            AtomicBoolean cancelled = new AtomicBoolean(false);
            if ("sse".equals(format)) {
                response.setContentType("text/event-stream; charset=UTF-8");
                OutputStream out = response.getOutputStream();
                AtomicLong totalSamples = new AtomicLong(0L);
                service.stream(command, request.sampleRate(), cancelled::get, chunk -> {
                    byte[] pcm = chunk.toPcm16Le();
                    totalSamples.addAndGet(chunk.getSampleCount());
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("type", "audio.chunk");
                    payload.put("audio", Base64.getEncoder().encodeToString(pcm));
                    payload.put("sampleRateHz", chunk.getSampleRateHz());
                    payload.put("channels", 1);
                    payload.put("sampleFormat", "pcm_s16le");
                    payload.put("chunkIndex", chunk.getChunkIndex());
                    payload.put("totalChunks", chunk.getTotalChunks());
                    payload.put("durationMs", chunk.getDurationMs());
                    writeSseEvent(out, response, "audio.chunk", payload, cancelled);
                });
                long samples = totalSamples.get();
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("type", "audio.done");
                done.put("sampleRateHz", spec.sampleRateHz());
                done.put("totalSamples", samples);
                done.put("durationMs", Math.round((samples * 1000.0d) / spec.sampleRateHz()));
                done.put("modelId", spec.modelId());
                writeSseEvent(out, response, "audio.done", done, cancelled);
                return;
            }

            response.setContentType("audio/pcm; rate=" + spec.sampleRateHz() + "; channels=1; format=s16le");
            OutputStream out = response.getOutputStream();
            service.stream(command, request.sampleRate(), cancelled::get, chunk -> {
                byte[] pcm = chunk.toPcm16Le();
                try {
                    out.write(pcm);
                    out.flush();
                    response.flushBuffer();
                } catch (IOException disconnected) {
                    cancelled.set(true);
                    throw disconnected;
                }
            });
        } catch (AudioSynthesisService.ModelUnavailableException unavailable) {
            if (!response.isCommitted()) {
                writeJsonError(response, HttpStatus.SERVICE_UNAVAILABLE, "AUDIO_MODEL_UNAVAILABLE",
                        unavailable.getMessage());
            }
        } catch (IllegalArgumentException invalid) {
            if (!response.isCommitted()) {
                writeJsonError(response, HttpStatus.BAD_REQUEST, "AUDIO_REQUEST_INVALID",
                        invalid.getMessage());
            }
        } catch (IOException disconnected) {
            LOG.debug("Audio stream client disconnected for run {}: {}", runId, disconnected.getMessage());
        } catch (Exception failure) {
            LOG.error("Audio stream synthesis failed for run {}", runId, failure);
            if (!response.isCommitted()) {
                writeJsonError(response, HttpStatus.INTERNAL_SERVER_ERROR, "AUDIO_SYNTHESIS_FAILED",
                        "Audio synthesis failed");
            }
        }
    }

    private static void writeSseEvent(OutputStream out,
                                      HttpServletResponse response,
                                      String eventName,
                                      Map<String, Object> payload,
                                      AtomicBoolean cancelled) throws IOException {
        try {
            String frame = "event:" + eventName + "\ndata:" + JSON.writeValueAsString(payload) + "\n\n";
            out.write(frame.getBytes(StandardCharsets.UTF_8));
            out.flush();
            response.flushBuffer();
        } catch (IOException disconnected) {
            cancelled.set(true);
            throw disconnected;
        }
    }

    private static void writeJsonError(HttpServletResponse response,
                                       HttpStatus status,
                                       String code,
                                       String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getOutputStream().write(JSON.writeValueAsBytes(Map.of(
                "status", status.value(),
                "code", code,
                "message", message == null ? code : message)));
        response.flushBuffer();
    }

    /**
     * Explicitly evict the warm resident audio model so native/off-heap RAM returns to the OS
     * immediately (for constrained hosts such as Raspberry Pi 4 sharing RAM with OCR/LLM jobs).
     */
    @PostMapping("/unload")
    public ResponseEntity<?> unload(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        if (!authenticated(authorization)) {
            return error(HttpStatus.UNAUTHORIZED, "AUDIO_TRANSFER_UNAUTHORIZED",
                    "A valid staging artifact bearer token is required");
        }
        try {
            boolean unloaded = service.unloadActiveModel();
            return ResponseEntity.ok(Map.of("unloaded", unloaded, "loaded", service.isModelLoaded()));
        } catch (Exception failure) {
            LOG.error("Audio model unload failed", failure);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "AUDIO_UNLOAD_FAILED",
                    "Audio model unload failed");
        }
    }

    @GetMapping("/artifacts/{artifactReference}/content")
    public ResponseEntity<?> content(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID artifactReference) {
        if (!authenticated(authorization)) {
            return error(HttpStatus.UNAUTHORIZED, "AUDIO_TRANSFER_UNAUTHORIZED",
                    "A valid staging artifact bearer token is required");
        }
        try {
            AudioSynthesisService.ArtifactContent content = service.openArtifact(artifactReference);
            Resource resource = new FileSystemResource(content.path());
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(content.manifest().mediaType()))
                    .contentLength(content.manifest().byteLength())
                    .cacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePrivate().immutable())
                    .header("X-Content-Type-Options", "nosniff")
                    .eTag('"' + content.manifest().contentHash() + '"')
                    .body(resource);
        } catch (AudioSynthesisService.ArtifactNotFoundException missing) {
            return error(HttpStatus.NOT_FOUND, "AUDIO_ARTIFACT_NOT_FOUND", missing.getMessage());
        } catch (AudioSynthesisService.ArtifactGoneException gone) {
            return error(HttpStatus.GONE, "AUDIO_ARTIFACT_GONE", gone.getMessage());
        } catch (Exception failure) {
            LOG.error("Audio artifact transfer failed for {}", artifactReference, failure);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "AUDIO_TRANSFER_FAILED",
                    "Audio artifact transfer failed");
        }
    }

    @RequestMapping(value = "/artifacts/{artifactReference}/content",
            method = org.springframework.web.bind.annotation.RequestMethod.HEAD)
    public ResponseEntity<?> head(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable UUID artifactReference) {
        if (!authenticated(authorization)) {
            return error(HttpStatus.UNAUTHORIZED, "AUDIO_TRANSFER_UNAUTHORIZED",
                    "A valid staging artifact bearer token is required");
        }
        try {
            AudioSynthesisService.ArtifactContent content = service.openArtifact(artifactReference);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(content.manifest().mediaType()))
                    .contentLength(content.manifest().byteLength())
                    .cacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePrivate().immutable())
                    .header("X-Content-Type-Options", "nosniff")
                    .eTag('"' + content.manifest().contentHash() + '"')
                    .build();
        } catch (AudioSynthesisService.ArtifactNotFoundException missing) {
            return error(HttpStatus.NOT_FOUND, "AUDIO_ARTIFACT_NOT_FOUND", missing.getMessage());
        } catch (AudioSynthesisService.ArtifactGoneException gone) {
            return error(HttpStatus.GONE, "AUDIO_ARTIFACT_GONE", gone.getMessage());
        } catch (Exception failure) {
            LOG.error("Audio artifact HEAD failed for {}", artifactReference, failure);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "AUDIO_TRANSFER_FAILED",
                    "Audio artifact transfer failed");
        }
    }

    private boolean authenticated(String authorization) {
        if (transferToken.isBlank() || authorization == null
                || !authorization.startsWith("Bearer ")) {
            return false;
        }
        byte[] expected = transferToken.getBytes(StandardCharsets.UTF_8);
        byte[] actual = authorization.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code,
                                                              String message) {
        return ResponseEntity.status(status).body(Map.of(
                "status", status.value(),
                "code", code,
                "message", message == null ? code : message));
    }

    public record SynthesisRequest(@NotNull UUID runId, String text,
                                   String voice, String language,
                                   Map<String, Object> configuration) {
    }

    public record StreamSynthesisRequest(UUID runId, String text,
                                         String voice, String language,
                                         Integer sampleRate, String format,
                                         Map<String, Object> configuration) {
    }
}
