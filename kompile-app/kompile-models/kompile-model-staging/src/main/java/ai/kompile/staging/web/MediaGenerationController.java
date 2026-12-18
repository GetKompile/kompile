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

import ai.kompile.staging.execution.media.MediaGenerationManifest;
import ai.kompile.staging.execution.media.MediaGenerationService;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerationRequest;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * REST API for durable image and video generation on the model-staging server.
 */
@RestController
@RequestMapping("/api/staging/media")
public class MediaGenerationController {

    private final MediaGenerationService mediaGenerationService;

    public MediaGenerationController(MediaGenerationService mediaGenerationService) {
        this.mediaGenerationService = mediaGenerationService;
    }

    @PostMapping("/images")
    public ResponseEntity<?> generateImage(@RequestBody ImageRequest request) {
        try {
            MediaGenerationRequest modelReq = MediaGenerationRequest.builder()
                    .runId(request.runId() != null ? request.runId() : UUID.randomUUID())
                    .prompt(request.prompt())
                    .negativePrompt(request.negativePrompt())
                    .width(request.width())
                    .height(request.height())
                    .numInferenceSteps(request.steps())
                    .guidanceScale(request.guidanceScale())
                    .seed(request.seed())
                    .outputFormat(request.format())
                    .build();
            MediaGenerationManifest manifest = mediaGenerationService.generateImage(modelReq);
            return ResponseEntity.ok(manifest);
        } catch (MediaGenerationService.ModelUnavailableException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "IMAGE_MODEL_UNAVAILABLE", "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "INVALID_REQUEST", "message", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "IMAGE_GENERATION_FAILED", "message", String.valueOf(e.getMessage())));
        }
    }

    @PostMapping("/videos")
    public ResponseEntity<?> generateVideo(@RequestBody VideoRequest request) {
        try {
            MediaGenerationRequest modelReq = MediaGenerationRequest.builder()
                    .runId(request.runId() != null ? request.runId() : UUID.randomUUID())
                    .prompt(request.prompt())
                    .negativePrompt(request.negativePrompt())
                    .width(request.width())
                    .height(request.height())
                    .numFrames(request.numFrames())
                    .fps(request.fps())
                    .numInferenceSteps(request.steps())
                    .guidanceScale(request.guidanceScale())
                    .seed(request.seed())
                    .outputFormat(request.format())
                    .build();
            MediaGenerationManifest manifest = mediaGenerationService.generateVideo(modelReq);
            return ResponseEntity.ok(manifest);
        } catch (MediaGenerationService.ModelUnavailableException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "VIDEO_MODEL_UNAVAILABLE", "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "INVALID_REQUEST", "message", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "VIDEO_GENERATION_FAILED", "message", String.valueOf(e.getMessage())));
        }
    }

    @GetMapping("/artifacts/{artifactReference}")
    public ResponseEntity<?> downloadArtifact(@PathVariable String artifactReference) {
        try {
            UUID id = UUID.fromString(artifactReference);
            MediaGenerationService.ArtifactContent content = mediaGenerationService.openArtifact(id);
            Resource resource = new FileSystemResource(content.contentPath());
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(content.manifest().mediaType()))
                    .contentLength(content.manifest().byteLength())
                    .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate())
                    .header(HttpHeaders.ETAG, "\"" + content.manifest().contentHash() + "\"")
                    .body(resource);
        } catch (MediaGenerationService.ArtifactNotFoundException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "ARTIFACT_NOT_FOUND", "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "INVALID_REFERENCE", "message", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "ARTIFACT_READ_FAILED", "message", String.valueOf(e.getMessage())));
        }
    }

    public record ImageRequest(
            UUID runId,
            String prompt,
            String negativePrompt,
            Integer width,
            Integer height,
            Integer steps,
            Double guidanceScale,
            Long seed,
            String format
    ) { }

    public record VideoRequest(
            UUID runId,
            String prompt,
            String negativePrompt,
            Integer width,
            Integer height,
            Integer numFrames,
            Double fps,
            Integer steps,
            Double guidanceScale,
            Long seed,
            String format
    ) { }
}
