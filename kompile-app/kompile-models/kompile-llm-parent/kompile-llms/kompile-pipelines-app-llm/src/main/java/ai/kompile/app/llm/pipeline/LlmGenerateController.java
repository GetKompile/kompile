/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.app.llm.pipeline;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.core.llm.StructuredChatLanguageModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.deeplearning4j.llm.generation.batch.BatchRequestOptions;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchScheduler;
import org.eclipse.deeplearning4j.llm.generation.constraint.JsonObjectConstraint;
import org.eclipse.deeplearning4j.llm.generation.constraint.JsonSchemaConstraint;
import org.eclipse.deeplearning4j.llm.generation.constraint.TextConstraint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Serving subprocess endpoint for synchronous text generation.
 *
 * <p>{@code POST /api/llm/generate} — body: {@code { "prompt": "..." }}
 * Response: {@code { "generatedText": "...", "finishReason": "completed",
 *   "totalTimeMs": 123, "tokensPerSecond": 0.0, "firstTokenLatencyMs": 0, "totalTokens": 0 }}</p>
 *
 * <p>On error (no model loaded, or generation failure) the endpoint returns HTTP&nbsp;200 with
 * {@code finishReason} set to {@code "error: <message>"}, matching the contract expected by
 * {@code ServingSubprocessBackend} in app-main which calls
 * {@code finishReason.toLowerCase().startsWith("error")} to detect failures and propagates an
 * {@code IOException} to the {@code CrawlLlmDispatcher} for fallback routing to other lanes.
 * Returning 200 rather than a 4xx/5xx is intentional: {@code postJson()} in
 * {@code ServingSubprocessLauncher} throws an {@code IOException} on any non-2xx, which would
 * surface as a transport error rather than a clean generation-level error to the dispatcher.</p>
 *
 * <p>Wire-compat note: {@code ServingSubprocessLauncher.generate()} sends only
 * {@code {"prompt":"..."}}; requests without maxTokens use the generation budget baked
 * into the model at load time. This endpoint honors an optional positive maxTokens (capped at 4096) and
 * ignores other extra fields so it stays forward-compatible with callers that
 * send a richer payload (e.g. {@code LocalStagingLlmService}).</p>
 *
 * <p>This controller is gated by the same {@code @ConditionalOnProperty} as
 * {@link LlmModelController} so both activate together inside the serving subprocess
 * ({@code kompile.llm.direct-serving.enabled=true}) and are inactive in app-main.</p>
 */
@RestController
@RequestMapping("/api/llm")
@CrossOrigin(origins = "*")
@ConditionalOnProperty(name = "kompile.llm.direct-serving.enabled", havingValue = "true", matchIfMissing = false)
public class LlmGenerateController {

    private static final Logger logger = LoggerFactory.getLogger(LlmGenerateController.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    static final int MAX_REQUEST_MAX_TOKENS = 32768;

    private final SameDiffLanguageModelImpl languageModel;

    @Autowired
    public LlmGenerateController(SameDiffLanguageModelImpl languageModel) {
        this.languageModel = languageModel;
    }

    /**
     * Synchronous text generation against the currently loaded SameDiff model.
     *
     * <p>When no model is loaded, returns HTTP 200 with
     * {@code finishReason: "error: no model loaded"} — not a 4xx/5xx — so the
     * caller's {@code postJson()} does not throw on a non-2xx, and
     * {@code ServingSubprocessBackend} cleanly propagates an {@code IOException}
     * that the dispatcher uses to fall back to other extraction lanes.</p>
     *
     * @param request JSON request body; {@code "prompt"} is the only required key.
     * @return HTTP 200 with {@code generatedText} + {@code finishReason} on both
     *         success ({@code "completed"}) and failure ({@code "error: …"}).
     */
    @PostMapping("/generate")
    public ResponseEntity<Map<String, Object>> generate(@RequestBody Map<String, Object> request) {
        if (request == null || !request.containsKey("prompt")) {
            return ResponseEntity.ok(errorResponse("prompt field is required"));
        }
        Object rawPrompt = request.get("prompt");
        String prompt = rawPrompt instanceof String s ? s : String.valueOf(rawPrompt);
        if (prompt.isBlank()) {
            return ResponseEntity.ok(errorResponse("prompt must not be blank"));
        }

        Integer maxTokens;
        SameDiffLanguageModelImpl.SamplingOverrides overrides;
        try {
            Object rawMax = request.get("maxTokens");
            if (rawMax == null) rawMax = request.get("maxOutputTokens");
            if (rawMax == null) rawMax = request.get("max_tokens");
            maxTokens = requestedMaxTokens(rawMax, effectiveMaxTokensCeiling());
            overrides = parseSamplingOverrides(request);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(errorResponse(e.getMessage()));
        }

        if (!languageModel.isLoaded()) {
            logger.warn("POST /api/llm/generate called but no model is loaded; returning error response");
            return ResponseEntity.ok(errorResponse("no model loaded; POST /api/llm/load first"));
        }

        long startMs = System.currentTimeMillis();
        String requestId = optionalString(request, "requestId", "request_id");
        BatchRequestOptions batchOptions = parseBatchRequestOptions(request, overrides);
        try {
            String generatedText;
            if (batchOptions != BatchRequestOptions.DEFAULT) {
                int budget = maxTokens != null ? maxTokens
                        : Math.max(256, languageModel.getMaxOutputTokens());
                generatedText = languageModel.generateResponse(
                        prompt, List.of(), budget, overrides.isEmpty() ? null : overrides, requestId, batchOptions);
            } else if (requestId != null) {
                int budget = maxTokens != null ? maxTokens
                        : Math.max(256, languageModel.getMaxOutputTokens());
                generatedText = languageModel.generateResponse(
                        prompt, List.of(), budget, overrides.isEmpty() ? null : overrides, requestId);
            } else if (!overrides.isEmpty()) {
                int budget = maxTokens != null ? maxTokens
                        : Math.max(256, languageModel.getMaxOutputTokens());
                generatedText = languageModel.generateResponse(prompt, List.of(), budget, overrides);
            } else {
                generatedText = maxTokens != null
                        ? languageModel.generateResponse(prompt, List.of(), maxTokens)
                        : languageModel.generateResponse(prompt, List.of());
            }
            long totalTimeMs = System.currentTimeMillis() - startMs;
            logger.debug("POST /api/llm/generate: generated {} chars in {} ms",
                    generatedText.length(), totalTimeMs);
            return ResponseEntity.ok(successResponse(
                    generatedText, totalTimeMs, languageModel.getLastGenerationMetrics()));
        } catch (ContinuousBatchScheduler.QueueFullException qfe) {
            return queueFullResponse(qfe);
        } catch (StructuredChatLanguageModel.ContextLengthExceededException contextExceeded) {
            Map<String, Object> body = errorResponse(contextExceeded.getMessage());
            body.put("errorKind", "CONTEXT_LENGTH_EXCEEDED");
            body.put("promptTokens", contextExceeded.promptTokens());
            body.put("maxContextLength", contextExceeded.maxContextLength());
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            logger.error("POST /api/llm/generate: generation failed for model '{}'",
                    languageModel.getLoadedModelId(), e);
            return ResponseEntity.ok(errorResponse(e.getMessage()));
        }
    }

    /**
     * Structured chat endpoint used by graph extraction and local CLI chat. Messages and function
     * schemas reach the SameDiff chat template unchanged, and the parsed native calls are returned
     * as structured data.
     */
    @PostMapping("/chat")
    public ResponseEntity<Map<String, Object>> chat(@RequestBody Map<String, Object> request) {
        return chatInternal(request, null);
    }

    /**
     * Streaming structured chat helper driven by the serving subprocess HTTP adapter. Invokes
     * {@code deltaConsumer} with each incrementally decoded text chunk as it is produced, then
     * returns the same final structured response envelope as {@link #chat(Map)}.
     */
    public ResponseEntity<Map<String, Object>> chatStream(
            Map<String, Object> request,
            Consumer<String> deltaConsumer) {
        return chatInternal(request, deltaConsumer);
    }

    /**
     * Cooperatively cancel any active streaming/session generation on the loaded model, or a
     * single stream when {@code requestId} is provided.
     */
    @PostMapping("/cancel")
    public ResponseEntity<Map<String, Object>> cancel() {
        return cancel((String) null);
    }

    public ResponseEntity<Map<String, Object>> cancel(String requestId) {
        boolean hadActive = (requestId != null && !requestId.isBlank())
                ? languageModel.cancelActiveGeneration(requestId)
                : languageModel.cancelActiveGeneration();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("cancelled", hadActive);
        if (requestId != null && !requestId.isBlank()) {
            body.put("requestId", requestId);
        }
        return ResponseEntity.ok(body);
    }

    /** List currently loaded runtime LoRA adapters without interrupting active generation. */
    @GetMapping("/adapters")
    public ResponseEntity<Map<String, Object>> listAdapters() {
        List<Map<String, Object>> adapters = languageModel.listRuntimeAdapters();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("count", adapters.size());
        body.put("adapters", adapters);
        return ResponseEntity.ok(body);
    }

    /** Hot-load a PEFT SafeTensors LoRA adapter from disk onto the active base model. */
    @PostMapping("/adapters")
    public ResponseEntity<Map<String, Object>> loadAdapter(@RequestBody Map<String, Object> request) {
        if (request == null) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "error", "request body is required"));
        }
        String adapterId = optionalString(request, "adapterId", "adapter_id");
        String path = optionalString(request, "path", "adapterPath");
        if (adapterId == null || adapterId.isBlank() || path == null || path.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "error", "adapterId and path fields are required"));
        }
        try {
            Map<String, Object> loaded = languageModel.loadRuntimeAdapter(adapterId, path);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("adapter", loaded);
            return ResponseEntity.ok(body);
        } catch (IllegalStateException | UnsupportedOperationException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("success", false, "error", e.getMessage()));
        } catch (IOException | IllegalArgumentException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("success", false, "error", e.getMessage()));
        }
    }

    /** Hot-unload and close a registered runtime LoRA adapter by ID. */
    @DeleteMapping("/adapters/{adapterId}")
    public ResponseEntity<Map<String, Object>> deleteAdapter(@PathVariable("adapterId") String adapterId) {
        if (adapterId == null || adapterId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "error", "adapterId is required"));
        }
        boolean removed = languageModel.unregisterRuntimeAdapter(adapterId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("adapterId", adapterId);
        body.put("removed", removed);
        return ResponseEntity.ok(body);
    }

    private ResponseEntity<Map<String, Object>> chatInternal(
            Map<String, Object> request,
            Consumer<String> deltaConsumer) {
        if (request == null || request.get("request") == null) {
            return ResponseEntity.ok(structuredErrorResponse("request field is required"));
        }
        Integer maxTokens;
        SameDiffLanguageModelImpl.SamplingOverrides overrides;
        try {
            Object rawMax = request.get("maxTokens");
            if (rawMax == null) rawMax = request.get("maxOutputTokens");
            if (rawMax == null) rawMax = request.get("max_tokens");
            maxTokens = requestedMaxTokens(rawMax, effectiveMaxTokensCeiling());
            overrides = parseSamplingOverrides(request);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(structuredErrorResponse(e.getMessage()));
        }
        if (maxTokens == null) {
            return ResponseEntity.ok(structuredErrorResponse("maxTokens field is required"));
        }
        if (!languageModel.isLoaded()) {
            return ResponseEntity.ok(structuredErrorResponse(
                    "no model loaded; POST /api/llm/load first"));
        }
        long startMs = System.currentTimeMillis();
        String requestId = optionalString(request, "requestId", "request_id");
        BatchRequestOptions batchOptions = parseBatchRequestOptions(request, overrides);
        try {
            StructuredChatLanguageModel.Request chatRequest = MAPPER.convertValue(
                    request.get("request"), StructuredChatLanguageModel.Request.class);
            StructuredChatLanguageModel.Response response;
            if (deltaConsumer != null) {
                if (batchOptions != BatchRequestOptions.DEFAULT) {
                    response = languageModel.generateChatStreaming(
                            chatRequest, maxTokens, overrides.isEmpty() ? null : overrides,
                            requestId, batchOptions, deltaConsumer);
                } else if (requestId != null) {
                    response = languageModel.generateChatStreaming(
                            chatRequest, maxTokens, overrides.isEmpty() ? null : overrides,
                            requestId, deltaConsumer);
                } else {
                    response = languageModel.generateChatStreaming(
                            chatRequest, maxTokens, overrides.isEmpty() ? null : overrides, deltaConsumer);
                }
            } else if (batchOptions != BatchRequestOptions.DEFAULT) {
                response = languageModel.generateChat(
                        chatRequest, maxTokens, overrides.isEmpty() ? null : overrides, requestId, batchOptions);
            } else if (requestId != null) {
                response = languageModel.generateChat(
                        chatRequest, maxTokens, overrides.isEmpty() ? null : overrides, requestId);
            } else if (!overrides.isEmpty()) {
                response = languageModel.generateChat(chatRequest, maxTokens, overrides);
            } else {
                response = languageModel.generateChat(chatRequest, maxTokens);
            }
            SameDiffLanguageModelImpl.LastGenerationMetrics metrics =
                    languageModel.getLastGenerationMetrics();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("rawText", response.rawText());
            body.put("content", response.content());
            body.put("reasoningContent", response.reasoningContent());
            body.put("outputBlocks", response.outputBlocks());
            body.put("toolCalls", response.toolCalls());
            body.put("parseErrors", response.parseErrors());
            body.put("finishReason", metrics != null && metrics.finishReason() != null
                    ? metrics.finishReason() : "completed");
            body.put("totalTimeMs", System.currentTimeMillis() - startMs);
            if (metrics != null) {
                body.put("promptTokens", metrics.promptTokens());
                body.put("completionTokens", metrics.completionTokens());
                body.put("totalTokens", metrics.totalTokens());
                body.put("tokensPerSecond", metrics.tokensPerSecond());
                body.put("firstTokenLatencyMs", metrics.firstTokenLatencyMs());
            }
            if (request.get("correlation") != null) {
                body.put("correlation", request.get("correlation"));
            }
            return ResponseEntity.ok(body);
        } catch (ContinuousBatchScheduler.QueueFullException qfe) {
            return queueFullResponse(qfe);
        } catch (StructuredChatLanguageModel.ImageInputUnsupportedException imageUnsupported) {
            // Structured capability error so CLI/web clients react to a real vision
            // boundary instead of a generic parse failure. Only the dedicated type maps
            // here: any other UnsupportedOperationException is a backend failure.
            Map<String, Object> body = structuredErrorResponse(imageUnsupported.getMessage());
            body.put("errorKind", "IMAGE_INPUT_UNSUPPORTED");
            if (request.get("correlation") != null) {
                body.put("correlation", request.get("correlation"));
            }
            return ResponseEntity.ok(body);
        } catch (StructuredChatLanguageModel.ContextLengthExceededException contextExceeded) {
            Map<String, Object> body = structuredErrorResponse(contextExceeded.getMessage());
            body.put("errorKind", "CONTEXT_LENGTH_EXCEEDED");
            body.put("promptTokens", contextExceeded.promptTokens());
            body.put("maxContextLength", contextExceeded.maxContextLength());
            if (request.get("correlation") != null) {
                body.put("correlation", request.get("correlation"));
            }
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            logger.error("POST /api/llm/chat: structured generation failed for model '{}'",
                    languageModel.getLoadedModelId(), e);
            Map<String, Object> body = structuredErrorResponse(e.getMessage());
            if (request.get("correlation") != null) {
                body.put("correlation", request.get("correlation"));
            }
            return ResponseEntity.ok(body);
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private int effectiveMaxTokensCeiling() {
        return Math.max(MAX_REQUEST_MAX_TOKENS, languageModel.getMaxOutputTokens());
    }

    private static Integer requestedMaxTokens(Object rawMaxTokens, int safetyCeiling) {
        if (rawMaxTokens == null) {
            return null;
        }

        BigInteger parsed;
        try {
            if (rawMaxTokens instanceof Number number) {
                parsed = new BigDecimal(number.toString()).toBigIntegerExact();
            } else {
                parsed = BigInteger.valueOf(Long.parseLong(String.valueOf(rawMaxTokens).trim()));
            }
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("maxTokens must be a positive integer");
        }

        if (parsed.signum() <= 0) {
            throw new IllegalArgumentException("maxTokens must be a positive integer");
        }
        int limit = Math.max(MAX_REQUEST_MAX_TOKENS, safetyCeiling);
        BigInteger safetyLimit = BigInteger.valueOf(limit);
        return parsed.compareTo(safetyLimit) > 0 ? limit : parsed.intValueExact();
    }

    static SameDiffLanguageModelImpl.SamplingOverrides parseSamplingOverrides(Map<String, Object> request) {
        if (request == null || request.isEmpty()) {
            return SameDiffLanguageModelImpl.SamplingOverrides.EMPTY;
        }
        Double temperature = optionalDouble(request, "temperature");
        Integer topK = optionalInt(request, "topK", "top_k");
        Double topP = optionalDouble(request, "topP", "top_p");
        Double minP = optionalDouble(request, "minP", "min_p");
        Double repetitionPenalty = optionalDouble(request, "repetitionPenalty", "repetition_penalty");
        Double frequencyPenalty = optionalDouble(request, "frequencyPenalty", "frequency_penalty");
        Double presencePenalty = optionalDouble(request, "presencePenalty", "presence_penalty");
        Long seed = optionalLong(request, "seed");
        Boolean doSample = optionalBoolean(request, "doSample", "do_sample");
        List<String> stops = optionalStringList(request, "stopSequences", "stop");
        return new SameDiffLanguageModelImpl.SamplingOverrides(
                temperature, topK, topP, minP, repetitionPenalty, frequencyPenalty,
                presencePenalty, seed, doSample, stops);
    }

    private static ResponseEntity<Map<String, Object>> queueFullResponse(
            ContinuousBatchScheduler.QueueFullException qfe) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "serving queue full; retry later");
        body.put("finishReason", "error: queue full");
        body.put("queueDepth", qfe.getQueueDepth());
        body.put("maxQueueDepth", qfe.getMaxQueueDepth());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(qfe.getRetryAfterSeconds()))
                .body(body);
    }

    private static BatchRequestOptions parseBatchRequestOptions(
            Map<String, Object> request,
            SameDiffLanguageModelImpl.SamplingOverrides overrides) {
        if (request == null) {
            return BatchRequestOptions.DEFAULT;
        }
        Integer priority = optionalInt(request, "priority");
        Long timeoutMs = optionalLong(request, "timeoutMs");
        Long deadlineEpochMs = optionalLong(request, "deadlineEpochMs");
        long resolvedDeadline = 0L;
        if (deadlineEpochMs != null && deadlineEpochMs > 0L) {
            resolvedDeadline = deadlineEpochMs;
        } else if (timeoutMs != null && timeoutMs > 0L) {
            resolvedDeadline = System.currentTimeMillis() + timeoutMs;
        }
        String adapterId = optionalString(request, "adapterId", "adapter_id", "loraAdapter");
        TextConstraint constraint = null;
        Object rawJsonSchema = request.get("jsonSchema") != null ? request.get("jsonSchema") : request.get("json_schema");
        Object rawRespFmt = request.get("responseFormat") != null ? request.get("responseFormat") : request.get("response_format");
        if (rawRespFmt instanceof Map<?, ?> fmtMap) {
            Object nestedSchema = fmtMap.get("json_schema") != null ? fmtMap.get("json_schema") : fmtMap.get("jsonSchema");
            if (nestedSchema instanceof Map<?, ?> schemaMap && !schemaMap.isEmpty()) {
                // Unwrap OpenAI-style envelope: {"type":"json_schema","json_schema":{"name":"...","strict":true,"schema":{...}}}
                Map<?, ?> effectiveSchema = schemaMap;
                Object wrappedSchema = schemaMap.get("schema");
                if (wrappedSchema instanceof Map<?, ?> innerSchema && !innerSchema.isEmpty()
                        && !schemaMap.containsKey("properties") && !schemaMap.containsKey("type")) {
                    effectiveSchema = innerSchema;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) effectiveSchema;
                constraint = new JsonSchemaConstraint(typed);
            } else {
                Object fmtType = fmtMap.get("type");
                String typeStr = fmtType != null ? String.valueOf(fmtType) : "";
                if ("json_object".equalsIgnoreCase(typeStr) || "json_schema".equalsIgnoreCase(typeStr)) {
                    constraint = new JsonObjectConstraint();
                }
            }
        } else if (rawJsonSchema instanceof Map<?, ?> schemaMap && !schemaMap.isEmpty()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) schemaMap;
            constraint = new JsonSchemaConstraint(typed);
        } else {
            String responseFormat = optionalString(request, "responseFormat", "response_format");
            if (responseFormat != null
                    && (responseFormat.equalsIgnoreCase("json_object") || responseFormat.equalsIgnoreCase("json_schema"))) {
                constraint = new JsonObjectConstraint();
            }
        }
        if (priority == null && resolvedDeadline == 0L && adapterId == null && constraint == null) {
            return BatchRequestOptions.DEFAULT;
        }
        List<String> stops = (overrides != null && overrides.hasStopSequences())
                ? overrides.stopSequences()
                : List.of();
        return BatchRequestOptions.builder()
                .priority(priority != null ? priority : 0)
                .deadlineEpochMs(resolvedDeadline)
                .adapterId(adapterId)
                .textConstraint(constraint)
                .stopSequences(stops)
                .build();
    }

    private static String optionalString(Map<String, Object> map, String... keys) {
        if (map == null) {
            return null;
        }
        for (String key : keys) {
            Object raw = map.get(key);
            if (raw != null) {
                String s = String.valueOf(raw).trim();
                if (!s.isEmpty()) {
                    return s;
                }
            }
        }
        return null;
    }

    private static Double optionalDouble(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object raw = map.get(key);
            if (raw == null) continue;
            if (raw instanceof Number n) return n.doubleValue();
            try {
                return Double.parseDouble(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(key + " must be a number");
            }
        }
        return null;
    }

    private static Integer optionalInt(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object raw = map.get(key);
            if (raw == null) continue;
            if (raw instanceof Number n) return n.intValue();
            try {
                return Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(key + " must be an integer");
            }
        }
        return null;
    }

    private static Long optionalLong(Map<String, Object> map, String key) {
        Object raw = map.get(key);
        if (raw == null) return null;
        if (raw instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be an integer");
        }
    }

    private static Boolean optionalBoolean(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object raw = map.get(key);
            if (raw == null) continue;
            if (raw instanceof Boolean b) return b;
            String s = String.valueOf(raw).trim();
            if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
            throw new IllegalArgumentException(key + " must be a boolean");
        }
        return null;
    }

    private static List<String> optionalStringList(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object raw = map.get(key);
            if (raw == null) continue;
            if (raw instanceof String s) {
                return s.isEmpty() ? List.of() : List.of(s);
            }
            if (raw instanceof Iterable<?> items) {
                List<String> out = new ArrayList<>();
                for (Object item : items) {
                    if (item != null) {
                        String str = String.valueOf(item);
                        if (!str.isEmpty()) out.add(str);
                    }
                }
                return out;
            }
        }
        return List.of();
    }

    private static Map<String, Object> successResponse(
            String text,
            long totalTimeMs,
            SameDiffLanguageModelImpl.LastGenerationMetrics metrics) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("generatedText", text);
        resp.put("finishReason", metrics != null && metrics.finishReason() != null
                ? metrics.finishReason() : "completed");
        resp.put("totalTimeMs", totalTimeMs);
        resp.put("tokensPerSecond", metrics != null ? metrics.tokensPerSecond() : 0.0);
        resp.put("firstTokenLatencyMs", metrics != null ? metrics.firstTokenLatencyMs() : 0L);
        resp.put("promptTokens", metrics != null ? metrics.promptTokens() : 0);
        resp.put("completionTokens", metrics != null ? metrics.completionTokens() : 0);
        resp.put("totalTokens", metrics != null ? metrics.totalTokens() : 0);
        return resp;
    }

    private static Map<String, Object> errorResponse(String message) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("generatedText", "");
        resp.put("finishReason", "error: " + message);
        resp.put("totalTimeMs", 0);
        resp.put("tokensPerSecond", 0.0);
        resp.put("firstTokenLatencyMs", 0);
        resp.put("totalTokens", 0);
        return resp;
    }

    private static Map<String, Object> structuredErrorResponse(String message) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("rawText", "");
        resp.put("content", "");
        resp.put("reasoningContent", "");
        resp.put("toolCalls", List.of());
        resp.put("parseErrors", List.of(message == null ? "structured generation failed" : message));
        resp.put("finishReason", "error: " + message);
        resp.put("totalTimeMs", 0);
        return resp;
    }
}
