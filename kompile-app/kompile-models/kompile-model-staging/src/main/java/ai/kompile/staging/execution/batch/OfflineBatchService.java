/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.staging.execution.batch;

import ai.kompile.staging.execution.LlmExecutionService;
import ai.kompile.staging.execution.audio.AudioSynthesisManifest;
import ai.kompile.staging.execution.audio.AudioSynthesisService;
import ai.kompile.staging.execution.media.MediaGenerationManifest;
import ai.kompile.staging.execution.media.MediaGenerationService;
import ai.kompile.staging.web.dto.LlmGenerateRequest;
import ai.kompile.staging.web.dto.LlmGenerateResponse;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.annotation.PreDestroy;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerationRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Durable offline batch processor for the staging HTTP serving layer.
 * Supports OpenAI-compatible {@code /v1/batches} across text chat/completions,
 * audio speech synthesis, image generation, and video generation endpoints.
 */
@Service
public class OfflineBatchService {

    public static final String ENDPOINT_CHAT = "/v1/chat/completions";
    public static final String ENDPOINT_AUDIO = "/v1/audio/speech";
    public static final String ENDPOINT_IMAGES = "/v1/images/generations";
    public static final String ENDPOINT_VIDEOS = "/v1/videos/generations";

    private static final String MANIFEST_FILE = "manifest.json";
    private static final String OUTPUT_FILE = "output.jsonl";
    private static final String ERROR_FILE = "errors.jsonl";

    private final LlmExecutionService llmExecutionService;
    private final AudioSynthesisService audioSynthesisService;
    private final MediaGenerationService mediaGenerationService;
    private final ObjectMapper mapper;
    private final ObjectMapper lineMapper;
    private final Path batchRoot;
    private final ExecutorService executor;
    private final ConcurrentHashMap<String, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();

    @Autowired
    public OfflineBatchService(
            LlmExecutionService llmExecutionService,
            AudioSynthesisService audioSynthesisService,
            MediaGenerationService mediaGenerationService,
            ObjectMapper objectMapper,
            @Value("${kompile.staging.batches-dir:"
                    + "#{systemProperties['user.home'] + '/.kompile/models/.batches'}}")
            String batchRoot) {
        this(llmExecutionService, audioSynthesisService, mediaGenerationService,
                objectMapper, Path.of(batchRoot));
    }

    /** Test seam. */
    OfflineBatchService(LlmExecutionService llmExecutionService,
                        AudioSynthesisService audioSynthesisService,
                        MediaGenerationService mediaGenerationService,
                        ObjectMapper objectMapper,
                        Path batchRoot) {
        this.llmExecutionService = llmExecutionService;
        this.audioSynthesisService = audioSynthesisService;
        this.mediaGenerationService = mediaGenerationService;
        this.mapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy().enable(SerializationFeature.INDENT_OUTPUT);
        this.lineMapper = objectMapper.copy();
        this.batchRoot = Objects.requireNonNull(batchRoot, "batchRoot").toAbsolutePath().normalize();
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "kompile-offline-batch");
            t.setDaemon(true);
            return t;
        });
    }

    public BatchJobRecord submit(SubmitBatchRequest request) throws IOException {
        Objects.requireNonNull(request, "request");
        String endpoint = normalizeEndpoint(request.endpoint());
        List<BatchItemInput> items = resolveItems(request);
        if (items.isEmpty()) {
            throw new IllegalArgumentException("Batch must contain at least one request item");
        }

        String batchId = "batch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        long nowEpoch = Instant.now().getEpochSecond();
        Path dir = batchDir(batchId);
        Files.createDirectories(dir);

        BatchJobRecord initial = new BatchJobRecord(
                batchId,
                "batch",
                endpoint,
                "in_progress",
                nowEpoch,
                null,
                null,
                items.size(),
                0,
                0,
                dir.resolve(OUTPUT_FILE).toString(),
                dir.resolve(ERROR_FILE).toString(),
                request.metadata() == null ? Map.of() : Map.copyOf(request.metadata()));
        saveManifest(initial);

        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        cancelFlags.put(batchId, cancelFlag);
        executor.submit(() -> executeBatch(initial, items, cancelFlag));
        return initial;
    }

    public Optional<BatchJobRecord> get(String batchId) throws IOException {
        Path mf = batchDir(batchId).resolve(MANIFEST_FILE);
        if (!Files.isRegularFile(mf)) {
            return Optional.empty();
        }
        return Optional.of(mapper.readValue(mf.toFile(), BatchJobRecord.class));
    }

    public List<BatchJobRecord> list() throws IOException {
        if (!Files.isDirectory(batchRoot)) {
            return List.of();
        }
        List<BatchJobRecord> jobs = new ArrayList<>();
        try (var stream = Files.list(batchRoot)) {
            for (Path child : stream.toList()) {
                Path mf = child.resolve(MANIFEST_FILE);
                if (Files.isRegularFile(mf)) {
                    try {
                        jobs.add(mapper.readValue(mf.toFile(), BatchJobRecord.class));
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        jobs.sort(Comparator.comparingLong(BatchJobRecord::createdAt).reversed());
        return jobs;
    }

    public Optional<BatchJobRecord> cancel(String batchId) throws IOException {
        AtomicBoolean flag = cancelFlags.get(batchId);
        if (flag != null) {
            flag.set(true);
        }
        Optional<BatchJobRecord> existing = get(batchId);
        if (existing.isPresent() && "in_progress".equals(existing.get().status())) {
            BatchJobRecord curr = existing.get();
            BatchJobRecord cancelling = new BatchJobRecord(
                    curr.id(), curr.object(), curr.endpoint(), "cancelling",
                    curr.createdAt(), curr.completedAt(), curr.cancelledAt(),
                    curr.totalRequests(), curr.completedRequests(), curr.failedRequests(),
                    curr.outputFile(), curr.errorFile(), curr.metadata());
            saveManifest(cancelling);
            return Optional.of(cancelling);
        }
        return existing;
    }

    public Path outputFile(String batchId) {
        return batchDir(batchId).resolve(OUTPUT_FILE);
    }

    public Path errorFile(String batchId) {
        return batchDir(batchId).resolve(ERROR_FILE);
    }

    private void executeBatch(BatchJobRecord job, List<BatchItemInput> items, AtomicBoolean cancelFlag) {
        int completed = 0;
        int failed = 0;
        Path outPath = outputFile(job.id());
        Path errPath = errorFile(job.id());

        try {
            try (BufferedWriter outWriter = Files.newBufferedWriter(outPath, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                 BufferedWriter errWriter = Files.newBufferedWriter(errPath, StandardCharsets.UTF_8,
                         StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                for (BatchItemInput item : items) {
                    if (cancelFlag.get() || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    try {
                        Map<String, Object> body = dispatchItem(job.endpoint(), item);
                        Map<String, Object> envelope = new LinkedHashMap<>();
                        envelope.put("id", "batch_req_" + UUID.randomUUID());
                        envelope.put("custom_id", item.customId());
                        envelope.put("response", Map.of("status_code", 200, "body", body));
                        envelope.put("error", null);
                        outWriter.write(lineMapper.writeValueAsString(envelope));
                        outWriter.newLine();
                        outWriter.flush();
                        completed++;
                    } catch (Throwable failure) {
                        Map<String, Object> errEnvelope = new LinkedHashMap<>();
                        errEnvelope.put("id", "batch_req_" + UUID.randomUUID());
                        errEnvelope.put("custom_id", item.customId());
                        errEnvelope.put("response", null);
                        errEnvelope.put("error", Map.of(
                                "code", "batch_item_error",
                                "message", failure.getMessage() != null
                                        ? failure.getMessage() : failure.getClass().getSimpleName()));
                        errWriter.write(lineMapper.writeValueAsString(errEnvelope));
                        errWriter.newLine();
                        errWriter.flush();
                        failed++;
                    }
                    saveManifest(new BatchJobRecord(
                            job.id(), job.object(), job.endpoint(), "in_progress",
                            job.createdAt(), null, null,
                            items.size(), completed, failed,
                            job.outputFile(), job.errorFile(), job.metadata()));
                }
            }

            long finishedAt = Instant.now().getEpochSecond();
            boolean cancelled = cancelFlag.get();
            String terminalStatus = cancelled ? "cancelled"
                    : (failed == items.size() ? "failed" : "completed");
            saveManifest(new BatchJobRecord(
                    job.id(), job.object(), job.endpoint(), terminalStatus,
                    job.createdAt(),
                    cancelled ? null : finishedAt,
                    cancelled ? finishedAt : null,
                    items.size(), completed, failed,
                    job.outputFile(), job.errorFile(), job.metadata()));
        } catch (IOException ignored) {
            // Manifest update best-effort
        } finally {
            cancelFlags.remove(job.id(), cancelFlag);
        }
    }

    private Map<String, Object> dispatchItem(String endpoint, BatchItemInput item) throws Exception {
        Map<String, Object> body = item.body();
        return switch (endpoint) {
            case ENDPOINT_CHAT -> executeChatItem(body);
            case ENDPOINT_AUDIO -> executeAudioItem(body);
            case ENDPOINT_IMAGES -> executeImageItem(body);
            case ENDPOINT_VIDEOS -> executeVideoItem(body);
            default -> throw new IllegalArgumentException("Unsupported batch endpoint: " + endpoint);
        };
    }

    private Map<String, Object> executeChatItem(Map<String, Object> body) {
        if (llmExecutionService == null) {
            throw new IllegalStateException("LlmExecutionService is unavailable");
        }
        String prompt = extractPromptFromChatBody(body);
        LlmGenerateRequest req = LlmGenerateRequest.builder()
                .prompt(prompt)
                .maxTokens(intOrDefault(body.get("max_tokens"), 256))
                .temperature(doubleOrDefault(body.get("temperature"), 0.7))
                .build();
        LlmGenerateResponse resp = llmExecutionService.generate(req);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", "chatcmpl-" + UUID.randomUUID());
        out.put("object", "chat.completion");
        out.put("choices", List.of(Map.of(
                "index", 0,
                "message", Map.of("role", "assistant", "content", resp.getGeneratedText() != null ? resp.getGeneratedText() : ""),
                "finish_reason", resp.getFinishReason() != null ? resp.getFinishReason() : "stop")));
        out.put("usage", Map.of("completion_tokens", resp.getTotalTokens()));
        return out;
    }

    private Map<String, Object> executeAudioItem(Map<String, Object> body) throws Exception {
        if (audioSynthesisService == null) {
            throw new IllegalStateException("AudioSynthesisService is unavailable");
        }
        String text = stringField(body, "input", "text", "prompt");
        String voice = stringField(body, "voice");
        String language = stringField(body, "language");
        UUID runId = UUID.randomUUID();
        AudioSynthesisManifest manifest = audioSynthesisService.synthesize(
                new AudioSynthesisService.SynthesisCommand(
                        runId, text, voice, language, Map.of()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", manifest.runId().toString());
        out.put("artifact_reference", manifest.artifactReference());
        out.put("media_type", manifest.mediaType());
        out.put("content_hash", manifest.contentHash());
        out.put("byte_length", manifest.byteLength());
        out.put("model_id", manifest.modelId());
        return out;
    }

    private Map<String, Object> executeImageItem(Map<String, Object> body) throws Exception {
        if (mediaGenerationService == null) {
            throw new IllegalStateException("MediaGenerationService is unavailable");
        }
        MediaGenerationRequest req = MediaGenerationRequest.builder()
                .runId(UUID.randomUUID())
                .prompt(stringField(body, "prompt", "text"))
                .negativePrompt(stringField(body, "negative_prompt"))
                .width(nullableInt(body.get("width")))
                .height(nullableInt(body.get("height")))
                .numInferenceSteps(nullableInt(body.get("steps")))
                .guidanceScale(nullableDouble(body.get("guidance_scale")))
                .seed(nullableLong(body.get("seed")))
                .outputFormat(stringField(body, "format", "output_format"))
                .build();
        MediaGenerationManifest manifest = mediaGenerationService.generateImage(req);
        return manifestToMap(manifest);
    }

    private Map<String, Object> executeVideoItem(Map<String, Object> body) throws Exception {
        if (mediaGenerationService == null) {
            throw new IllegalStateException("MediaGenerationService is unavailable");
        }
        MediaGenerationRequest req = MediaGenerationRequest.builder()
                .runId(UUID.randomUUID())
                .prompt(stringField(body, "prompt", "text"))
                .negativePrompt(stringField(body, "negative_prompt"))
                .width(nullableInt(body.get("width")))
                .height(nullableInt(body.get("height")))
                .numFrames(nullableInt(body.get("num_frames")))
                .fps(nullableDouble(body.get("fps")))
                .numInferenceSteps(nullableInt(body.get("steps")))
                .guidanceScale(nullableDouble(body.get("guidance_scale")))
                .seed(nullableLong(body.get("seed")))
                .outputFormat(stringField(body, "format", "output_format"))
                .build();
        MediaGenerationManifest manifest = mediaGenerationService.generateVideo(req);
        return manifestToMap(manifest);
    }

    private static Map<String, Object> manifestToMap(MediaGenerationManifest manifest) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", manifest.runId().toString());
        out.put("artifact_reference", manifest.artifactReference());
        out.put("modality", manifest.modality());
        out.put("media_type", manifest.mediaType());
        out.put("content_hash", manifest.contentHash());
        out.put("byte_length", manifest.byteLength());
        out.put("model_id", manifest.modelId());
        out.put("metadata", manifest.metadata());
        return out;
    }

    private List<BatchItemInput> resolveItems(SubmitBatchRequest request) throws IOException {
        if (request.requests() != null && !request.requests().isEmpty()) {
            return request.requests();
        }
        if (request.inputFilePath() == null || request.inputFilePath().isBlank()) {
            throw new IllegalArgumentException("Either 'requests' or 'input_file_path' must be provided");
        }
        Path file = Path.of(request.inputFilePath()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(file)) {
            throw new IOException("Batch input file not found: " + file);
        }
        List<BatchItemInput> parsed = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            int idx = 0;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                idx++;
                JsonNode node = lineMapper.readTree(line);
                String customId = node.hasNonNull("custom_id")
                        ? node.get("custom_id").asText()
                        : (node.hasNonNull("customId") ? node.get("customId").asText() : "req-" + idx);
                @SuppressWarnings("unchecked")
                Map<String, Object> body = node.has("body") && node.get("body").isObject()
                        ? lineMapper.convertValue(node.get("body"), LinkedHashMap.class)
                        : lineMapper.convertValue(node, LinkedHashMap.class);
                parsed.add(new BatchItemInput(customId, body));
            }
        }
        return parsed;
    }

    private void saveManifest(BatchJobRecord record) throws IOException {
        Path dir = batchDir(record.id());
        Files.createDirectories(dir);
        Path target = dir.resolve(MANIFEST_FILE);
        Path temp = Files.createTempFile(dir, ".manifest-", ".tmp");
        try {
            mapper.writeValue(temp.toFile(), record);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
    }

    private Path batchDir(String batchId) {
        if (batchId == null || batchId.isBlank() || !batchId.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("Invalid batchId: " + batchId);
        }
        Path dir = batchRoot.resolve(batchId).normalize();
        if (!dir.startsWith(batchRoot)) {
            throw new IllegalArgumentException("batchId escaped batch root");
        }
        return dir;
    }

    private static String normalizeEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("endpoint is required");
        }
        String normalized = endpoint.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case ENDPOINT_CHAT, "chat", "chat/completions" -> ENDPOINT_CHAT;
            case ENDPOINT_AUDIO, "audio", "audio/speech" -> ENDPOINT_AUDIO;
            case ENDPOINT_IMAGES, "images", "images/generations" -> ENDPOINT_IMAGES;
            case ENDPOINT_VIDEOS, "videos", "videos/generations" -> ENDPOINT_VIDEOS;
            default -> throw new IllegalArgumentException("Unsupported offline batch endpoint: " + endpoint);
        };
    }

    private static String extractPromptFromChatBody(Map<String, Object> body) {
        Object messages = body.get("messages");
        if (messages instanceof List<?> list && !list.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> m) {
                    Object role = m.get("role");
                    Object content = m.get("content");
                    if (content != null) {
                        if (sb.length() > 0) sb.append('\n');
                        if (role != null) sb.append(role).append(": ");
                        sb.append(content);
                    }
                }
            }
            if (sb.length() > 0) return sb.toString();
        }
        String prompt = stringField(body, "prompt", "text");
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Chat batch item requires 'messages' or 'prompt'");
        }
        return prompt;
    }

    private static String stringField(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object val = map.get(key);
            if (val != null) {
                String s = String.valueOf(val).trim();
                if (!s.isEmpty()) return s;
            }
        }
        return null;
    }

    private static int intOrDefault(Object v, int def) {
        Integer parsed = nullableInt(v);
        return parsed != null ? parsed : def;
    }

    private static double doubleOrDefault(Object v, double def) {
        Double parsed = nullableDouble(v);
        return parsed != null ? parsed : def;
    }

    private static Integer nullableInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s && !s.isBlank()) return Integer.parseInt(s.trim());
        return null;
    }

    private static Long nullableLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s && !s.isBlank()) return Long.parseLong(s.trim());
        return null;
    }

    private static Double nullableDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s && !s.isBlank()) return Double.parseDouble(s.trim());
        return null;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BatchItemInput(String customId, Map<String, Object> body) {
        public BatchItemInput {
            customId = (customId == null || customId.isBlank()) ? "req-" + UUID.randomUUID() : customId;
            body = body == null ? Map.of() : Map.copyOf(body);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SubmitBatchRequest(
            String endpoint,
            String inputFilePath,
            List<BatchItemInput> requests,
            Map<String, Object> metadata
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BatchJobRecord(
            String id,
            String object,
            String endpoint,
            String status,
            long createdAt,
            Long completedAt,
            Long cancelledAt,
            int totalRequests,
            int completedRequests,
            int failedRequests,
            String outputFile,
            String errorFile,
            Map<String, Object> metadata
    ) { }
}
