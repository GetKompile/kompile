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
import ai.kompile.staging.execution.batch.OfflineBatchService;
import ai.kompile.staging.execution.media.MediaGenerationManifest;
import ai.kompile.staging.execution.media.MediaGenerationService;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerationRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * OpenAI-compatible HTTP routes for image generation ({@code /v1/images/generations}),
 * audio speech synthesis ({@code /v1/audio/speech}), video generation
 * ({@code /v1/videos/generations}), and offline batch processing ({@code /v1/batches}).
 */
@ConditionalOnClass(name = "ai.kompile.staging.catalog.CatalogService")
@ConditionalOnProperty(name = "kompile.staging.app.enabled", havingValue = "true")
@RestController
@RequestMapping("/v1")
public class OpenAiMediaAndBatchController {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final AudioSynthesisService audioSynthesisService;
    private final MediaGenerationService mediaGenerationService;
    private final OfflineBatchService offlineBatchService;

    public OpenAiMediaAndBatchController(AudioSynthesisService audioSynthesisService,
                                         MediaGenerationService mediaGenerationService,
                                         OfflineBatchService offlineBatchService) {
        this.audioSynthesisService = audioSynthesisService;
        this.mediaGenerationService = mediaGenerationService;
        this.offlineBatchService = offlineBatchService;
    }

    @PostMapping("/images/generations")
    public ResponseEntity<?> generateImages(@RequestBody OpenAiImageRequest request) {
        try {
            Integer[] dims = parseSize(request.size(), request.width(), request.height());
            MediaGenerationRequest modelReq = MediaGenerationRequest.builder()
                    .runId(UUID.randomUUID())
                    .prompt(request.prompt())
                    .negativePrompt(request.negativePrompt())
                    .width(dims[0])
                    .height(dims[1])
                    .numInferenceSteps(request.steps())
                    .guidanceScale(request.guidanceScale())
                    .seed(request.seed())
                    .outputFormat(request.format())
                    .build();
            MediaGenerationManifest manifest = mediaGenerationService.generateImage(modelReq);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("artifact_reference", manifest.artifactReference());
            item.put("url", "/api/staging/media/artifacts/" + manifest.artifactReference());
            item.put("media_type", manifest.mediaType());
            if ("b64_json".equalsIgnoreCase(request.responseFormat())) {
                MediaGenerationService.ArtifactContent content =
                        mediaGenerationService.openArtifact(manifest.runId());
                item.put("b64_json", Base64.getEncoder().encodeToString(Files.readAllBytes(content.contentPath())));
            }
            return ResponseEntity.ok(Map.of(
                    "created", Instant.now().getEpochSecond(),
                    "data", List.of(item)));
        } catch (MediaGenerationService.ModelUnavailableException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", Map.of("message", e.getMessage(), "type", "service_unavailable")));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", Map.of("message", e.getMessage(), "type", "invalid_request_error")));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", Map.of("message", String.valueOf(e.getMessage()), "type", "server_error")));
        }
    }

    @PostMapping("/audio/speech")
    public void synthesizeSpeech(@RequestBody OpenAiSpeechRequest request,
                                 HttpServletResponse response) throws IOException {
        try {
            if (request == null || request.input() == null || request.input().isBlank()) {
                throw new IllegalArgumentException("input must not be blank");
            }
            Map<String, Object> cfg = new LinkedHashMap<>();
            if (request.speed() != null) {
                cfg.put("speed", request.speed());
            }
            if (request.isPhonemes() != null) {
                cfg.put("isPhonemes", request.isPhonemes());
            }
            if (request.lengthScale() != null) {
                cfg.put("lengthScale", request.lengthScale());
            }
            if (request.noiseScale() != null) {
                cfg.put("noiseScale", request.noiseScale());
            }
            if (request.noiseW() != null) {
                cfg.put("noiseW", request.noiseW());
            }

            UUID runId = UUID.randomUUID();
            String requestedModel = request.model() == null ? null : request.model().trim();
            if (requestedModel != null && requestedModel.isEmpty()) {
                requestedModel = null;
            }
            AudioSynthesisService.SynthesisCommand command = new AudioSynthesisService.SynthesisCommand(
                    runId,
                    request.input(),
                    request.voice(),
                    request.language(),
                    cfg,
                    requestedModel);

            String responseFormat = request.responseFormat() == null ? "" : request.responseFormat().trim().toLowerCase();
            String streamFormat = request.streamFormat() == null ? "" : request.streamFormat().trim().toLowerCase();

            if ("sse".equals(streamFormat)) {
                AudioSynthesisService.StreamSpec spec = requestedModel != null
                        ? audioSynthesisService.prepareStream(requestedModel, request.sampleRate())
                        : audioSynthesisService.prepareStream(request.sampleRate());
                response.setStatus(HttpStatus.OK.value());
                response.setContentType("text/event-stream; charset=UTF-8");
                response.setHeader("Cache-Control", "no-cache");
                response.setHeader("X-Accel-Buffering", "no");
                response.setHeader("X-Audio-Sample-Rate", Integer.toString(spec.sampleRateHz()));
                response.setHeader("X-Audio-Channels", "1");
                response.setHeader("X-Audio-Format", "pcm_s16le");
                response.setHeader("X-Model-Id", spec.modelId());

                OutputStream out = response.getOutputStream();
                AtomicBoolean cancelled = new AtomicBoolean(false);
                AtomicLong totalSamples = new AtomicLong(0L);
                audioSynthesisService.stream(command, request.sampleRate(), cancelled::get, chunk -> {
                    byte[] pcm = chunk.toPcm16Le();
                    totalSamples.addAndGet(chunk.getSampleCount());
                    Map<String, Object> delta = new LinkedHashMap<>();
                    delta.put("type", "speech.audio.delta");
                    delta.put("audio", Base64.getEncoder().encodeToString(pcm));
                    delta.put("sample_rate", chunk.getSampleRateHz());
                    delta.put("chunk_index", chunk.getChunkIndex());
                    delta.put("total_chunks", chunk.getTotalChunks());
                    writeOpenAiSseEvent(out, response, "speech.audio.delta", delta, cancelled);
                });
                long samples = totalSamples.get();
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("type", "speech.audio.done");
                done.put("sample_rate", spec.sampleRateHz());
                done.put("total_samples", samples);
                done.put("duration_ms", Math.round((samples * 1000.0d) / spec.sampleRateHz()));
                writeOpenAiSseEvent(out, response, "speech.audio.done", done, cancelled);
                return;
            }

            boolean streamRawPcm = Boolean.TRUE.equals(request.stream())
                    || "pcm".equals(responseFormat)
                    || "audio".equals(streamFormat);
            if (streamRawPcm) {
                AudioSynthesisService.StreamSpec spec = requestedModel != null
                        ? audioSynthesisService.prepareStream(requestedModel, request.sampleRate())
                        : audioSynthesisService.prepareStream(request.sampleRate());
                response.setStatus(HttpStatus.OK.value());
                response.setContentType("audio/pcm; rate=" + spec.sampleRateHz() + "; channels=1; format=s16le");
                response.setHeader("Cache-Control", "no-cache");
                response.setHeader("X-Accel-Buffering", "no");
                response.setHeader("X-Audio-Sample-Rate", Integer.toString(spec.sampleRateHz()));
                response.setHeader("X-Audio-Channels", "1");
                response.setHeader("X-Audio-Format", "pcm_s16le");
                response.setHeader("X-Model-Id", spec.modelId());

                OutputStream out = response.getOutputStream();
                AtomicBoolean cancelled = new AtomicBoolean(false);
                audioSynthesisService.stream(command, request.sampleRate(), cancelled::get, chunk -> {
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
                return;
            }

            AudioSynthesisManifest manifest = audioSynthesisService.synthesize(command);
            AudioSynthesisService.ArtifactContent content =
                    audioSynthesisService.openArtifact(manifest.runId());
            response.setStatus(HttpStatus.OK.value());
            response.setContentType(manifest.mediaType());
            response.setContentLengthLong(manifest.byteLength());
            response.setHeader("X-Artifact-Reference", manifest.artifactReference());
            Files.copy(content.path(), response.getOutputStream());
            response.flushBuffer();
        } catch (AudioSynthesisService.ModelUnavailableException e) {
            if (!response.isCommitted()) {
                writeOpenAiError(response, HttpStatus.SERVICE_UNAVAILABLE, e.getMessage(), "service_unavailable");
            }
        } catch (IllegalArgumentException e) {
            if (!response.isCommitted()) {
                writeOpenAiError(response, HttpStatus.BAD_REQUEST, e.getMessage(), "invalid_request_error");
            }
        } catch (IOException disconnected) {
            // Client disconnected mid-stream
        } catch (Exception e) {
            if (!response.isCommitted()) {
                writeOpenAiError(response, HttpStatus.INTERNAL_SERVER_ERROR, String.valueOf(e.getMessage()), "server_error");
            }
        }
    }

    private static void writeOpenAiSseEvent(OutputStream out,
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

    private static void writeOpenAiError(HttpServletResponse response,
                                         HttpStatus status,
                                         String message,
                                         String type) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getOutputStream().write(JSON.writeValueAsBytes(
                Map.of("error", Map.of("message", message == null ? type : message, "type", type))));
        response.flushBuffer();
    }

    @PostMapping("/videos/generations")
    public ResponseEntity<?> generateVideo(@RequestBody OpenAiVideoRequest request) {
        try {
            Integer[] dims = parseSize(request.size(), request.width(), request.height());
            MediaGenerationRequest modelReq = MediaGenerationRequest.builder()
                    .runId(UUID.randomUUID())
                    .prompt(request.prompt())
                    .negativePrompt(request.negativePrompt())
                    .width(dims[0])
                    .height(dims[1])
                    .numFrames(request.numFrames())
                    .fps(request.fps())
                    .numInferenceSteps(request.steps())
                    .guidanceScale(request.guidanceScale())
                    .seed(request.seed())
                    .outputFormat(request.format())
                    .build();
            MediaGenerationManifest manifest = mediaGenerationService.generateVideo(modelReq);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("artifact_reference", manifest.artifactReference());
            item.put("url", "/api/staging/media/artifacts/" + manifest.artifactReference());
            item.put("media_type", manifest.mediaType());
            item.put("metadata", manifest.metadata());
            return ResponseEntity.ok(Map.of(
                    "created", Instant.now().getEpochSecond(),
                    "data", List.of(item)));
        } catch (MediaGenerationService.ModelUnavailableException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", Map.of("message", e.getMessage(), "type", "service_unavailable")));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", Map.of("message", e.getMessage(), "type", "invalid_request_error")));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", Map.of("message", String.valueOf(e.getMessage()), "type", "server_error")));
        }
    }

    @PostMapping("/batches")
    public ResponseEntity<?> createBatch(@RequestBody CreateBatchRequest request) {
        try {
            List<OfflineBatchService.BatchItemInput> items = request.requests() == null
                    ? null
                    : request.requests().stream()
                    .map(r -> new OfflineBatchService.BatchItemInput(r.customId(), r.body()))
                    .toList();
            OfflineBatchService.BatchJobRecord record = offlineBatchService.submit(
                    new OfflineBatchService.SubmitBatchRequest(
                            request.endpoint(),
                            request.inputFilePath(),
                            items,
                            request.metadata()));
            return ResponseEntity.ok(record);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", Map.of("message", e.getMessage(), "type", "invalid_request_error")));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", Map.of("message", String.valueOf(e.getMessage()), "type", "server_error")));
        }
    }

    @GetMapping("/batches")
    public ResponseEntity<?> listBatches() throws Exception {
        return ResponseEntity.ok(Map.of("object", "list", "data", offlineBatchService.list()));
    }

    @GetMapping("/batches/{batchId}")
    public ResponseEntity<?> getBatch(@PathVariable String batchId) throws Exception {
        return offlineBatchService.get(batchId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Map.of("error", Map.of("message", "Batch not found: " + batchId))));
    }

    @PostMapping("/batches/{batchId}/cancel")
    public ResponseEntity<?> cancelBatch(@PathVariable String batchId) throws Exception {
        return offlineBatchService.cancel(batchId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Map.of("error", Map.of("message", "Batch not found: " + batchId))));
    }

    @GetMapping("/batches/{batchId}/output")
    public ResponseEntity<?> batchOutput(@PathVariable String batchId) {
        Path file = offlineBatchService.outputFile(batchId);
        if (!Files.isRegularFile(file)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/x-ndjson"))
                .body(new FileSystemResource(file));
    }

    @GetMapping("/batches/{batchId}/errors")
    public ResponseEntity<?> batchErrors(@PathVariable String batchId) {
        Path file = offlineBatchService.errorFile(batchId);
        if (!Files.isRegularFile(file)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/x-ndjson"))
                .body(new FileSystemResource(file));
    }

    private static Integer[] parseSize(String size, Integer explicitWidth, Integer explicitHeight) {
        if (explicitWidth != null || explicitHeight != null) {
            return new Integer[]{explicitWidth, explicitHeight};
        }
        if (size != null && size.contains("x")) {
            String[] parts = size.toLowerCase().split("x");
            if (parts.length == 2) {
                return new Integer[]{Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
            }
        }
        return new Integer[]{null, null};
    }

    public record OpenAiImageRequest(
            String model,
            String prompt,
            @JsonProperty("negative_prompt") String negativePrompt,
            String size,
            Integer width,
            Integer height,
            Integer steps,
            @JsonProperty("guidance_scale") Double guidanceScale,
            Long seed,
            String format,
            @JsonProperty("response_format") String responseFormat
    ) { }

    public record OpenAiSpeechRequest(
            String model,
            String input,
            String voice,
            String language,
            Double speed,
            @JsonProperty("response_format") String responseFormat,
            Boolean stream,
            @JsonProperty("stream_format") String streamFormat,
            @JsonProperty("sample_rate") Integer sampleRate,
            @JsonProperty("is_phonemes") Boolean isPhonemes,
            @JsonProperty("length_scale") Double lengthScale,
            @JsonProperty("noise_scale") Double noiseScale,
            @JsonProperty("noise_w") Double noiseW
    ) { }

    public record OpenAiVideoRequest(
            String model,
            String prompt,
            @JsonProperty("negative_prompt") String negativePrompt,
            String size,
            Integer width,
            Integer height,
            @JsonProperty("num_frames") Integer numFrames,
            Double fps,
            Integer steps,
            @JsonProperty("guidance_scale") Double guidanceScale,
            Long seed,
            String format
    ) { }

    public record BatchItemDto(
            @JsonProperty("custom_id") String customId,
            Map<String, Object> body
    ) { }

    public record CreateBatchRequest(
            String endpoint,
            @JsonProperty("input_file_path") String inputFilePath,
            List<BatchItemDto> requests,
            Map<String, Object> metadata
    ) { }
}
