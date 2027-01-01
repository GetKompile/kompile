package ai.kompile.staging.web;

import ai.kompile.staging.execution.ChatTemplateService;
import ai.kompile.staging.execution.LlmExecutionService;
import ai.kompile.staging.web.dto.*;
import ai.kompile.staging.web.dto.openai.*;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.routing.ServiceEndpointsConfigManager;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.utils.LocalModelMetadata;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * OpenAI-compatible API controller for the staging module.
 * Exposes /v1/models and /v1/chat/completions so that the loaded
 * kompile model can be used as a standard API agent via ApiAgentChatExecutor.
 */
@ConditionalOnClass(name = "ai.kompile.staging.catalog.CatalogService")
@ConditionalOnProperty(name = "kompile.staging.app.enabled", havingValue = "true")
@RestController
@RequestMapping("/v1")
public class OpenAiCompatController {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatController.class);
    private static final int SERVING_CONNECT_TIMEOUT_MS = 5_000;
    private static final int SERVING_READ_TIMEOUT_MS = 600_000;
    private final ObjectMapper objectMapper = JsonUtils.standardMapper();

    private final LlmExecutionService executionService;
    private final ChatTemplateService chatTemplateService;
    private final ServiceEndpointsConfigManager endpointConfigManager;

    @Autowired
    public OpenAiCompatController(LlmExecutionService executionService,
                                  ChatTemplateService chatTemplateService) {
        this(executionService, chatTemplateService,
                ServiceEndpointsConfigManager.forProjectDirectory(
                        KompileHome.resolvedProjectDirectory().toPath()));
    }

    OpenAiCompatController(LlmExecutionService executionService,
                           ChatTemplateService chatTemplateService,
                           ServiceEndpointsConfigManager endpointConfigManager) {
        this.executionService = executionService;
        this.chatTemplateService = chatTemplateService;
        this.endpointConfigManager = endpointConfigManager;
    }

    /**
     * List loaded models (OpenAI GET /v1/models compatible).
     */
    @GetMapping("/models")
    public ResponseEntity<OpenAiModelsResponse> listModels() {
        List<OpenAiModelInfo> models = new ArrayList<>();
        availableModel().ifPresent(available -> {
            OpenAiModelInfo.OpenAiModelInfoBuilder info = OpenAiModelInfo.builder()
                    .id(available.modelId())
                    .created(System.currentTimeMillis() / 1000)
                    .ownedBy("kompile-local");
            if (available.contextLength() > 0) {
                info.contextLength(available.contextLength());
            }
            if (available.supportsImageInput() != null) {
                info.supportsImageInput(available.supportsImageInput());
            }
            if (!available.thinkingVariants().isEmpty()) {
                info.thinkingVariants(available.thinkingVariants());
                if (!available.thinkingLabels().isEmpty()) {
                    info.thinkingLabels(available.thinkingLabels());
                }
                if (available.defaultThinking() != null && !available.defaultThinking().isBlank()) {
                    info.defaultThinking(available.defaultThinking());
                }
            }
            models.add(info.build());
        });

        return ResponseEntity.ok(OpenAiModelsResponse.builder()
                .data(models)
                .build());
    }

    /**
     * Chat completions endpoint (OpenAI POST /v1/chat/completions compatible).
     * Supports both streaming (SSE) and non-streaming modes.
     */
    @PostMapping("/chat/completions")
    public void chatCompletions(@RequestBody OpenAiChatCompletionRequest request,
                                HttpServletResponse response) {
        try {
            LlmModelStatusResponse status = executionService.getStatus();
            if (status.isLoaded() && status.getModelId() != null) {
                ServingStatus localMeta = toLocalServingStatus(status);
                Map<String, Object> templateArgs = resolveTemplateArguments(request, localMeta);
                boolean hasTools = request.getTools() != null && !request.getTools().isEmpty();
                if (request.isStream() && !hasTools) {
                    handleLocalStructuredStreaming(request, status.getModelId(), templateArgs, response);
                } else {
                    ChatResponse structured = executionService.chatStructured(
                            toChatMessages(request.getMessages()),
                            request.getTools(),
                            extractToolChoice(request.getToolChoice()),
                            templateArgs,
                            toGenerateRequest(request),
                            chatTemplateService);
                    if (request.isStream()) {
                        handleBufferedLocalStream(status.getModelId(), structured, response);
                    } else {
                        handleStructuredNonStreaming(status.getModelId(), structured, response);
                    }
                }
                return;
            }

            Optional<ServingStatus> serving = servingStatus();
            if (serving.isEmpty() || !serving.get().loaded() || serving.get().modelId() == null) {
                response.setStatus(503);
                response.setContentType("application/json");
                response.getWriter().write(objectMapper.writeValueAsString(
                        Map.of("error", Map.of("message", "No model loaded", "type", "server_error"))));
                return;
            }

            boolean hasTools = request.getTools() != null && !request.getTools().isEmpty();
            if (request.isStream() && !hasTools) {
                String servingUrl = endpointConfigManager.current().effectiveServingUrl();
                if (tryStreamThroughServing(servingUrl, request, serving.get(), response)) {
                    return;
                }
            }

            ServingGeneration generation = generateThroughServing(request, serving.get());
            if (request.isStream()) {
                handleBufferedServingStream(serving.get().modelId(), generation, response);
            } else {
                handleServingNonStreaming(serving.get().modelId(), generation, response);
            }
        } catch (Exception e) {
            log.error("Chat completions error", e);
            try {
                response.setStatus(500);
                response.setContentType("application/json");
                String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                response.getWriter().write(objectMapper.writeValueAsString(
                        Map.of("error", Map.of("message", message, "type", "server_error"))));
            } catch (Exception writeEx) {
                log.debug("Could not write error response to client (connection likely closed): {}", writeEx.getMessage());
            }
        }
    }

    private Optional<AvailableModel> availableModel() {
        LlmModelStatusResponse local = executionService.getStatus();
        if (local.isLoaded() && local.getModelId() != null) {
            LocalModelMetadata.ModelInfo inspected = local.getDecoderPath() != null && !local.getDecoderPath().isBlank()
                    ? LocalModelMetadata.inspectLocation(Path.of(local.getDecoderPath()))
                    : LocalModelMetadata.ModelInfo.EMPTY;
            int ctx = local.getMaxContextLength() > 0 ? local.getMaxContextLength() : inspected.contextLength();
            Boolean supportsImage = local.getSupportsImageInput() != null
                    ? local.getSupportsImageInput() : inspected.supportsImageInput();
            List<String> variants = local.getThinkingVariants() != null && !local.getThinkingVariants().isEmpty()
                    ? local.getThinkingVariants() : inspected.thinking().values();
            Map<String, String> labels = local.getThinkingLabels() != null && !local.getThinkingLabels().isEmpty()
                    ? local.getThinkingLabels() : inspected.thinking().labels();
            String defaultThinking = local.getDefaultThinking() != null && !local.getDefaultThinking().isBlank()
                    ? local.getDefaultThinking() : inspected.thinking().defaultValue();
            return Optional.of(new AvailableModel(
                    local.getModelId(),
                    ctx,
                    supportsImage,
                    variants,
                    labels,
                    defaultThinking));
        }
        return servingStatus()
                .filter(ServingStatus::loaded)
                .filter(s -> s.modelId() != null)
                .map(s -> new AvailableModel(
                        s.modelId(),
                        s.maxContextLength(),
                        s.supportsImageInput(),
                        s.thinkingVariants(),
                        s.thinkingLabels(),
                        s.defaultThinking()));
    }

    private Optional<ServingStatus> servingStatus() {
        HttpURLConnection connection = null;
        String servingUrl = endpointConfigManager.current().effectiveServingUrl();
        try {
            connection = openServingConnection(servingUrl + "/api/llm/status", "GET");
            int responseCode = connection.getResponseCode();
            if (responseCode != 200) {
                log.debug("Managed serving status returned HTTP {} from {}", responseCode, servingUrl);
                return Optional.empty();
            }
            JsonNode root = objectMapper.readTree(connection.getInputStream());
            List<String> variants = new ArrayList<>();
            if (root.path("thinkingVariants").isArray()) {
                for (JsonNode v : root.path("thinkingVariants")) {
                    String s = v.asText("").trim();
                    if (!s.isEmpty()) variants.add(s);
                }
            }
            Map<String, String> labels = new LinkedHashMap<>();
            if (root.path("thinkingLabels").isObject()) {
                root.path("thinkingLabels").fields().forEachRemaining(e -> {
                    if (e.getValue().isTextual()) labels.put(e.getKey(), e.getValue().asText());
                });
            }
            return Optional.of(new ServingStatus(
                    root.path("loaded").asBoolean(false),
                    root.path("modelId").isTextual() ? root.path("modelId").asText() : null,
                    root.path("maxContextLength").asInt(0),
                    root.path("supportsImageInput").isBoolean() ? root.path("supportsImageInput").booleanValue() : null,
                    List.copyOf(variants),
                    Map.copyOf(labels),
                    root.path("defaultThinking").asText(""),
                    root.path("thinkingToggleArgument").isTextual() ? root.path("thinkingToggleArgument").asText() : null,
                    root.path("thinkingEffortArgument").isTextual() ? root.path("thinkingEffortArgument").asText() : null));
        } catch (Exception e) {
            log.debug("Managed serving endpoint {} is unavailable: {}", servingUrl, e.getMessage());
            return Optional.empty();
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private ServingGeneration generateThroughServing(OpenAiChatCompletionRequest request, ServingStatus serving) throws IOException {
        String servingUrl = endpointConfigManager.current().effectiveServingUrl();
        // Prefer structured /api/llm/chat so the model's real chat template, templateArguments
        // (enable_thinking / reasoning_effort), and reasoningContent extraction all work.
        Optional<ServingGeneration> structured = tryStructuredServingChat(servingUrl, request, serving);
        if (structured.isPresent()) {
            return structured.get();
        }
        HttpURLConnection connection = openServingConnection(servingUrl + "/api/llm/generate", "POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("prompt", formatMessagesForServing(request.getMessages()));
        if (request.getMaxTokens() > 0) {
            payload.put("maxTokens", request.getMaxTokens());
        }
        payload.put("temperature", request.getTemperature());

        try {
            byte[] body = objectMapper.writeValueAsBytes(payload);
            connection.setFixedLengthStreamingMode(body.length);
            connection.getOutputStream().write(body);

            int responseCode = connection.getResponseCode();
            byte[] responseBody = readResponseBytes(connection, responseCode);
            if (responseCode < 200 || responseCode >= 300) {
                throw new IOException("Managed serving returned HTTP " + responseCode + ": "
                        + new String(responseBody, StandardCharsets.UTF_8));
            }

            JsonNode root = objectMapper.readTree(responseBody);
            String finishReason = root.path("finishReason").asText("completed");
            if (finishReason.toLowerCase(Locale.ROOT).startsWith("error")) {
                throw new IOException(finishReason);
            }
            int promptTokens = Math.max(0, root.path("promptTokens").asInt(0));
            int completionTokens = Math.max(0, root.path("completionTokens").asInt(0));
            int totalTokens = root.path("totalTokens").asInt(promptTokens + completionTokens);
            if (completionTokens == 0 && promptTokens == 0 && totalTokens > 0) {
                completionTokens = totalTokens;
            }
            return new ServingGeneration(
                    root.path("generatedText").asText(""),
                    "",
                    List.of(),
                    finishReason,
                    root.path("totalTimeMs").asLong(0),
                    promptTokens,
                    completionTokens,
                    totalTokens);
        } finally {
            connection.disconnect();
        }
    }

    private Optional<ServingGeneration> tryStructuredServingChat(
            String servingUrl,
            OpenAiChatCompletionRequest request,
            ServingStatus serving) throws IOException {
        Map<String, Object> payload = buildServingChatPayload(request, serving);

        HttpURLConnection connection = openServingConnection(servingUrl + "/api/llm/chat", "POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        try {
            byte[] body = objectMapper.writeValueAsBytes(payload);
            connection.setFixedLengthStreamingMode(body.length);
            connection.getOutputStream().write(body);
            int responseCode = connection.getResponseCode();
            if (responseCode == 404 || responseCode == 405) {
                return Optional.empty();
            }
            byte[] responseBody = readResponseBytes(connection, responseCode);
            if (responseCode < 200 || responseCode >= 300) {
                throw new IOException("Managed serving returned HTTP " + responseCode + ": "
                        + new String(responseBody, StandardCharsets.UTF_8));
            }
            JsonNode root = objectMapper.readTree(responseBody);
            String finishReason = root.path("finishReason").asText("completed");
            if (finishReason.toLowerCase(Locale.ROOT).startsWith("error")) {
                throw new IOException(finishReason);
            }
            List<Map<String, Object>> toolCalls = parseServingToolCalls(root.path("toolCalls"));
            String content = root.path("content").asText("");
            String reasoning = root.path("reasoningContent").asText("");
            if (content.isBlank() && reasoning.isBlank() && toolCalls.isEmpty()) {
                content = root.path("rawText").asText("");
            }
            if (!toolCalls.isEmpty()) {
                finishReason = "tool_calls";
            }
            int promptTokens = Math.max(0, root.path("promptTokens").asInt(0));
            int completionTokens = Math.max(0, root.path("completionTokens").asInt(0));
            int totalTokens = root.path("totalTokens").asInt(promptTokens + completionTokens);
            if (completionTokens == 0 && promptTokens == 0 && totalTokens > 0) {
                completionTokens = totalTokens;
            }
            return Optional.of(new ServingGeneration(
                    content,
                    reasoning,
                    toolCalls,
                    finishReason,
                    root.path("totalTimeMs").asLong(0),
                    promptTokens,
                    completionTokens,
                    totalTokens));
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Stream live SSE token deltas from {@code POST <servingUrl>/api/llm/chat/stream} and translate
     * them into OpenAI {@code chat.completion.chunk} SSE frames. Returns {@code false} if the
     * serving endpoint does not implement {@code /api/llm/chat/stream} (HTTP 404/405) so the caller
     * can transparently fall back to {@link #generateThroughServing}.
     */
    private boolean tryStreamThroughServing(
            String servingUrl,
            OpenAiChatCompletionRequest request,
            ServingStatus serving,
            HttpServletResponse httpResponse) throws IOException {
        Map<String, Object> payload = buildServingChatPayload(request, serving);
        HttpURLConnection connection = openServingConnection(servingUrl + "/api/llm/chat/stream", "POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Accept", "text/event-stream");
        try {
            byte[] body = objectMapper.writeValueAsBytes(payload);
            connection.setFixedLengthStreamingMode(body.length);
            connection.getOutputStream().write(body);
            int responseCode = connection.getResponseCode();
            if (responseCode == 404 || responseCode == 405) {
                return false;
            }
            if (responseCode < 200 || responseCode >= 300) {
                byte[] errBytes = readResponseBytes(connection, responseCode);
                throw new IOException("Managed serving stream returned HTTP " + responseCode + ": "
                        + new String(errBytes, StandardCharsets.UTF_8));
            }
            String contentType = connection.getContentType();
            if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("text/event-stream")) {
                return false;
            }

            String id = completionId();
            String modelId = serving.modelId();
            AtomicBoolean streamStarted = new AtomicBoolean(false);
            PrintWriter[] writerRef = new PrintWriter[1];
            Runnable ensureStreamStarted = () -> {
                if (streamStarted.compareAndSet(false, true)) {
                    try {
                        prepareSseResponse(httpResponse);
                        writerRef[0] = httpResponse.getWriter();
                        writeSseChunk(writerRef[0], buildChunkJson(id, modelId, Map.of("role", "assistant"), null));
                    } catch (IOException e) {
                        throw new IllegalStateException("Failed initializing OpenAI SSE stream", e);
                    }
                }
            };

            AtomicBoolean anyDeltaSent = new AtomicBoolean(false);
            OpenAiThinkStreamRouter thinkRouter = new OpenAiThinkStreamRouter((field, text) -> {
                if (text == null || text.isEmpty()) return;
                ensureStreamStarted.run();
                anyDeltaSent.set(true);
                try {
                    writeSseChunk(writerRef[0], buildChunkJson(id, modelId, Map.of(field, text), null));
                } catch (IOException e) {
                    throw new IllegalStateException("Failed writing OpenAI SSE chunk", e);
                }
            });

            JsonNode doneNode = null;
            String streamErrorMessage = null;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                String currentEvent = null;
                StringBuilder dataBuf = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) {
                        if (dataBuf.length() > 0) {
                            String rawData = dataBuf.toString();
                            JsonNode eventNode = parseSsePayload(rawData);
                            if ("delta".equals(currentEvent) && eventNode != null) {
                                String deltaText = eventNode.path("text").asText("");
                                if (!deltaText.isEmpty()) {
                                    thinkRouter.accept(deltaText);
                                }
                            } else if ("done".equals(currentEvent) && eventNode != null) {
                                doneNode = eventNode;
                            } else if ("error".equals(currentEvent)) {
                                streamErrorMessage = extractServingStreamError(eventNode, rawData);
                            }
                            dataBuf.setLength(0);
                        }
                        currentEvent = null;
                        if (streamErrorMessage != null) {
                            break;
                        }
                    } else if (line.startsWith("event:")) {
                        currentEvent = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        if (dataBuf.length() > 0) dataBuf.append('\n');
                        dataBuf.append(line.substring(5).trim());
                    }
                }
                if (streamErrorMessage == null && dataBuf.length() > 0) {
                    String rawData = dataBuf.toString();
                    JsonNode eventNode = parseSsePayload(rawData);
                    if ("done".equals(currentEvent) && eventNode != null) {
                        doneNode = eventNode;
                    } else if ("error".equals(currentEvent)) {
                        streamErrorMessage = extractServingStreamError(eventNode, rawData);
                    }
                }
            }
            if (streamErrorMessage != null) {
                if (!streamStarted.get()) {
                    throw new IOException(streamErrorMessage);
                }
                writeSseChunk(writerRef[0], Map.of(
                        "error", Map.of("message", streamErrorMessage, "type", "server_error")));
                return true;
            }
            thinkRouter.flush();

            if (doneNode == null && !anyDeltaSent.get()) {
                throw new IOException("Managed serving stream closed without completion event");
            }
            if (doneNode != null) {
                String doneFinish = doneNode.path("finishReason").asText("completed");
                if (doneFinish.toLowerCase(Locale.ROOT).startsWith("error")) {
                    if (!streamStarted.get()) {
                        throw new IOException(doneFinish);
                    }
                    writeSseChunk(writerRef[0], Map.of(
                            "error", Map.of("message", doneFinish, "type", "server_error")));
                    return true;
                }
            }

            ensureStreamStarted.run();
            PrintWriter writer = writerRef[0];

            String finishReason = "completed";
            int promptTokens = 0;
            int completionTokens = 0;
            int totalTokens = 0;
            if (doneNode != null) {
                finishReason = doneNode.path("finishReason").asText("completed");
                List<Map<String, Object>> toolCalls = serializeOpenAiToolCalls(
                        parseServingToolCalls(doneNode.path("toolCalls")));
                if (!anyDeltaSent.get()) {
                    String reasoning = doneNode.path("reasoningContent").asText("");
                    String content = doneNode.path("content").asText("");
                    if (content.isBlank() && reasoning.isBlank() && toolCalls.isEmpty()) {
                        content = doneNode.path("rawText").asText("");
                    }
                    if (!reasoning.isEmpty()) {
                        writeSseChunk(writer, buildChunkJson(id, modelId, Map.of("reasoning_content", reasoning), null));
                    }
                    if (!content.isEmpty()) {
                        writeSseChunk(writer, buildChunkJson(id, modelId, Map.of("content", content), null));
                    }
                }
                if (!toolCalls.isEmpty()) {
                    finishReason = "tool_calls";
                    List<Map<String, Object>> indexed = new ArrayList<>(toolCalls.size());
                    for (int i = 0; i < toolCalls.size(); i++) {
                        Map<String, Object> deltaCall = new LinkedHashMap<>(toolCalls.get(i));
                        deltaCall.put("index", i);
                        indexed.add(deltaCall);
                    }
                    writeSseChunk(writer, buildChunkJson(id, modelId, Map.of("tool_calls", indexed), null));
                }
                promptTokens = Math.max(0, doneNode.path("promptTokens").asInt(0));
                completionTokens = Math.max(0, doneNode.path("completionTokens").asInt(0));
                totalTokens = doneNode.path("totalTokens").asInt(promptTokens + completionTokens);
                if (completionTokens == 0 && promptTokens == 0 && totalTokens > 0) {
                    completionTokens = totalTokens;
                }
            }

            Map<String, Object> finalChunk = buildChunkJson(
                    id, modelId, Collections.emptyMap(), mapFinishReason(finishReason));
            finalChunk.put("usage", Map.of(
                    "prompt_tokens", promptTokens,
                    "completion_tokens", completionTokens,
                    "total_tokens", totalTokens));
            writeSseChunk(writer, finalChunk);
            writer.write("data: [DONE]\n\n");
            writer.flush();
            return true;
        } finally {
            connection.disconnect();
        }
    }

    private static String extractServingStreamError(JsonNode eventNode, String rawData) {
        if (eventNode != null) {
            String err = eventNode.path("error").asText("");
            if (!err.isBlank()) {
                return err;
            }
            String msg = eventNode.path("message").asText("");
            if (!msg.isBlank()) {
                return msg;
            }
        }
        if (rawData != null && !rawData.isBlank()) {
            return rawData.trim();
        }
        return "Managed serving stream reported an error";
    }

    Map<String, Object> buildServingChatPayload(OpenAiChatCompletionRequest request, ServingStatus serving) {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (request.getMessages() != null) {
            for (OpenAiMessage message : request.getMessages()) {
                if (message == null) continue;
                String content = message.getContent();
                if (content == null && (message.getToolCalls() == null || message.getToolCalls().isEmpty())) {
                    continue;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("role", message.getRole() == null || message.getRole().isBlank()
                        ? "user" : message.getRole().trim().toLowerCase(Locale.ROOT));
                entry.put("content", content == null ? "" : content);
                messages.add(entry);
            }
        }
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("messages must contain text content");
        }
        List<Map<String, Object>> servingTools = convertOpenAiToolsForServing(request.getTools());
        String servingToolChoice = resolveServingToolChoice(request.getToolChoice(), !servingTools.isEmpty());

        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("messages", messages);
        structured.put("tools", servingTools);
        structured.put("addGenerationPrompt", true);
        structured.put("toolDefinitionFormat", "STANDARD");
        structured.put("toolCallFormat", "NATIVE");
        structured.put("toolChoice", servingToolChoice);
        Map<String, Object> templateArgs = resolveTemplateArguments(request, serving);
        if (!templateArgs.isEmpty()) {
            structured.put("templateArguments", templateArgs);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("request", structured);
        payload.put("maxTokens", request.getMaxTokens() > 0 ? request.getMaxTokens() : 256);
        payload.put("temperature", request.getTemperature());
        payload.put("topP", request.getTopP());
        payload.put("doSample", request.getTemperature() > 0);
        if (request.getStop() != null && !request.getStop().isEmpty()) {
            payload.put("stop", request.getStop());
        }
        return payload;
    }

    private JsonNode parseSsePayload(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            log.debug("Ignoring malformed serving SSE payload: {}", e.getMessage());
            return null;
        }
    }

    static Map<String, Object> resolveTemplateArguments(
            OpenAiChatCompletionRequest request, ServingStatus serving) {
        Map<String, Object> args = new LinkedHashMap<>();
        if (request == null) return args;
        if (request.getChatTemplateKwargs() != null) {
            args.putAll(request.getChatTemplateKwargs());
        }
        String toggleKey = serving != null && serving.thinkingToggleArgument() != null
                ? serving.thinkingToggleArgument() : "enable_thinking";
        String effortKey = serving != null && serving.thinkingEffortArgument() != null
                ? serving.thinkingEffortArgument() : "reasoning_effort";
        if (request.getEnableThinking() != null) {
            args.put(toggleKey, request.getEnableThinking());
        }
        if (request.getThink() instanceof Boolean thinkBool) {
            args.put(toggleKey, thinkBool);
        } else if (request.getThink() instanceof String thinkStr && !thinkStr.isBlank()) {
            String t = thinkStr.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(t) || "enabled".equals(t) || "on".equals(t)) {
                args.put(toggleKey, true);
            } else if ("false".equals(t) || "disabled".equals(t) || "off".equals(t)) {
                args.put(toggleKey, false);
            } else {
                args.put(effortKey, t);
            }
        }
        if (request.getReasoningEffort() != null && !request.getReasoningEffort().isBlank()) {
            String eff = request.getReasoningEffort().trim().toLowerCase(Locale.ROOT);
            if ("enabled".equals(eff) || "on".equals(eff) || "true".equals(eff)) {
                args.put(toggleKey, true);
            } else if ("disabled".equals(eff) || "off".equals(eff) || "none".equals(eff) || "false".equals(eff)) {
                args.put(toggleKey, false);
            } else {
                if (serving != null && serving.thinkingToggleArgument() != null) {
                    args.put(toggleKey, true);
                }
                args.put(effortKey, eff);
            }
        }
        return args;
    }

    private HttpURLConnection openServingConnection(String url, String method) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(SERVING_CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(SERVING_READ_TIMEOUT_MS);
        return connection;
    }

    String formatMessagesForServing(List<OpenAiMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("messages must not be empty");
        }
        List<ChatMessage> chatMessages = messages.stream()
                .filter(Objects::nonNull)
                .filter(message -> message.getContent() != null && !message.getContent().isBlank())
                .map(message -> ChatMessage.builder()
                        .role(message.getRole() == null || message.getRole().isBlank()
                                ? "user" : message.getRole().trim().toLowerCase(Locale.ROOT))
                        .content(message.getContent())
                        .build())
                .toList();
        if (chatMessages.isEmpty()) {
            throw new IllegalArgumentException("messages must contain text content");
        }
        return chatTemplateService.format(chatMessages, "chatml");
    }

    private void handleServingNonStreaming(String modelId,
                                           ServingGeneration generation,
                                           HttpServletResponse response) throws IOException {
        List<Map<String, Object>> serializedTools = serializeOpenAiToolCalls(generation.toolCalls());
        OpenAiChatCompletionResponse openAiResponse = OpenAiChatCompletionResponse.builder()
                .id(completionId())
                .object("chat.completion")
                .created(System.currentTimeMillis() / 1000)
                .model(modelId)
                .choices(List.of(OpenAiChoice.builder()
                        .index(0)
                        .message(OpenAiMessage.builder()
                                .role("assistant")
                                .content(generation.generatedText())
                                .reasoningContent(generation.reasoningContent() == null || generation.reasoningContent().isEmpty()
                                        ? null : generation.reasoningContent())
                                .toolCalls(serializedTools.isEmpty() ? null : serializedTools)
                                .build())
                        .finishReason(mapFinishReason(generation.finishReason()))
                        .build()))
                .usage(OpenAiUsage.builder()
                        .promptTokens(generation.promptTokens())
                        .completionTokens(generation.completionTokens())
                        .totalTokens(generation.totalTokens())
                        .build())
                .build();
        response.setContentType("application/json");
        response.getWriter().write(objectMapper.writeValueAsString(openAiResponse));
    }

    private void handleBufferedServingStream(String modelId,
                                             ServingGeneration generation,
                                             HttpServletResponse response) throws IOException {
        writeBufferedSseStream(
                modelId,
                generation.generatedText(),
                generation.reasoningContent(),
                serializeOpenAiToolCalls(generation.toolCalls()),
                generation.finishReason(),
                generation.promptTokens(),
                generation.completionTokens(),
                generation.totalTokens(),
                response);
    }

    private void handleStructuredNonStreaming(String modelId,
                                              ChatResponse chatResponse,
                                              HttpServletResponse response) throws IOException {
        int promptTokens = Math.max(0, chatResponse.getPromptTokens());
        int completionTokens = Math.max(0, chatResponse.getCompletionTokens());
        int totalTokens = chatResponse.getTotalTokens() > 0
                ? chatResponse.getTotalTokens() : promptTokens + completionTokens;
        if (completionTokens == 0 && promptTokens == 0 && totalTokens > 0) {
            completionTokens = totalTokens;
        }
        List<Map<String, Object>> serializedTools = serializeOpenAiToolCalls(chatResponse.getToolCalls());
        OpenAiChatCompletionResponse openAiResponse = OpenAiChatCompletionResponse.builder()
                .id(completionId())
                .object("chat.completion")
                .created(System.currentTimeMillis() / 1000)
                .model(modelId)
                .choices(List.of(OpenAiChoice.builder()
                        .index(0)
                        .message(OpenAiMessage.builder()
                                .role("assistant")
                                .content(chatResponse.getAssistantMessage())
                                .reasoningContent(chatResponse.getReasoningContent() == null || chatResponse.getReasoningContent().isEmpty()
                                        ? null : chatResponse.getReasoningContent())
                                .toolCalls(serializedTools.isEmpty() ? null : serializedTools)
                                .build())
                        .finishReason(mapFinishReason(chatResponse.getFinishReason()))
                        .build()))
                .usage(OpenAiUsage.builder()
                        .promptTokens(promptTokens)
                        .completionTokens(completionTokens)
                        .totalTokens(totalTokens)
                        .build())
                .build();
        response.setContentType("application/json");
        response.getWriter().write(objectMapper.writeValueAsString(openAiResponse));
    }

    private void handleBufferedLocalStream(String modelId,
                                           ChatResponse chatResponse,
                                           HttpServletResponse response) throws IOException {
        int promptTokens = Math.max(0, chatResponse.getPromptTokens());
        int completionTokens = Math.max(0, chatResponse.getCompletionTokens());
        int totalTokens = chatResponse.getTotalTokens() > 0
                ? chatResponse.getTotalTokens() : promptTokens + completionTokens;
        if (completionTokens == 0 && promptTokens == 0 && totalTokens > 0) {
            completionTokens = totalTokens;
        }
        writeBufferedSseStream(
                modelId,
                chatResponse.getAssistantMessage() == null ? "" : chatResponse.getAssistantMessage(),
                chatResponse.getReasoningContent(),
                serializeOpenAiToolCalls(chatResponse.getToolCalls()),
                chatResponse.getFinishReason(),
                promptTokens,
                completionTokens,
                totalTokens,
                response);
    }

    private void writeBufferedSseStream(String modelId,
                                        String content,
                                        String reasoningContent,
                                        List<Map<String, Object>> toolCalls,
                                        String finishReason,
                                        int promptTokens,
                                        int completionTokens,
                                        int totalTokens,
                                        HttpServletResponse response) throws IOException {
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("Connection", "keep-alive");
        response.setHeader("X-Accel-Buffering", "no");

        PrintWriter writer = response.getWriter();
        String id = completionId();
        writer.write("data: " + objectMapper.writeValueAsString(
                buildChunkJson(id, modelId, Map.of("role", "assistant"), null)) + "\n\n");
        if (reasoningContent != null && !reasoningContent.isEmpty()) {
            writer.write("data: " + objectMapper.writeValueAsString(
                    buildChunkJson(id, modelId, Map.of("reasoning_content", reasoningContent), null)) + "\n\n");
        }
        if (content != null && !content.isEmpty()) {
            writer.write("data: " + objectMapper.writeValueAsString(
                    buildChunkJson(id, modelId, Map.of("content", content), null)) + "\n\n");
        }
        if (toolCalls != null && !toolCalls.isEmpty()) {
            List<Map<String, Object>> indexed = new ArrayList<>(toolCalls.size());
            for (int i = 0; i < toolCalls.size(); i++) {
                Map<String, Object> deltaCall = new LinkedHashMap<>(toolCalls.get(i));
                deltaCall.put("index", i);
                indexed.add(deltaCall);
            }
            writer.write("data: " + objectMapper.writeValueAsString(
                    buildChunkJson(id, modelId, Map.of("tool_calls", indexed), null)) + "\n\n");
        }
        Map<String, Object> finalChunk = buildChunkJson(
                id, modelId, Collections.emptyMap(), mapFinishReason(finishReason));
        finalChunk.put("usage", Map.of(
                "prompt_tokens", Math.max(0, promptTokens),
                "completion_tokens", Math.max(0, completionTokens),
                "total_tokens", Math.max(0, totalTokens)));
        writer.write("data: " + objectMapper.writeValueAsString(finalChunk) + "\n\n");
        writer.write("data: [DONE]\n\n");
        writer.flush();
    }

    private String completionId() {
        return "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    private static byte[] readResponseBytes(HttpURLConnection connection, int responseCode) throws IOException {
        InputStream stream = responseCode >= 200 && responseCode < 300
                ? connection.getInputStream()
                : connection.getErrorStream();
        if (stream == null) {
            return new byte[0];
        }
        try (InputStream in = stream) {
            return in.readAllBytes();
        }
    }

    private static ServingStatus toLocalServingStatus(LlmModelStatusResponse status) {
        return new ServingStatus(
                status.isLoaded(),
                status.getModelId(),
                status.getMaxContextLength(),
                status.getSupportsImageInput(),
                status.getThinkingVariants() != null ? status.getThinkingVariants() : List.of(),
                status.getThinkingLabels() != null ? status.getThinkingLabels() : Map.of(),
                status.getDefaultThinking() != null ? status.getDefaultThinking() : "",
                status.getThinkingToggleArgument(),
                status.getThinkingEffortArgument());
    }

    private static List<ChatMessage> toChatMessages(List<OpenAiMessage> messages) {
        List<ChatMessage> out = new ArrayList<>();
        if (messages != null) {
            for (OpenAiMessage msg : messages) {
                if (msg == null) continue;
                out.add(ChatMessage.builder()
                        .role(msg.getRole())
                        .content(msg.getContent())
                        .build());
            }
        }
        return out;
    }

    private static LlmGenerateRequest toGenerateRequest(OpenAiChatCompletionRequest request) {
        return LlmGenerateRequest.builder()
                .maxTokens(request.getMaxTokens() > 0 ? request.getMaxTokens() : 256)
                .temperature(request.getTemperature())
                .topP(request.getTopP())
                .stopSequences(request.getStop())
                .doSample(request.getTemperature() > 0)
                .build();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> convertOpenAiToolsForServing(List<Map<String, Object>> tools) {
        if (tools == null || tools.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(tools.size());
        for (Map<String, Object> raw : tools) {
            if (raw == null) continue;
            Map<String, Object> fn = raw.get("function") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : raw;
            Object rawName = fn.get("name");
            if (rawName == null || String.valueOf(rawName).isBlank()) continue;
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", String.valueOf(rawName).trim());
            entry.put("description", fn.get("description") != null ? String.valueOf(fn.get("description")) : "");
            entry.put("parameters", fn.get("parameters") instanceof Map<?, ?> p
                    ? p : Map.of("type", "object", "properties", Map.of()));
            out.add(entry);
        }
        return out;
    }

    static String extractToolChoice(Object rawToolChoice) {
        if (rawToolChoice instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        if (rawToolChoice instanceof Map<?, ?>) {
            return "REQUIRED";
        }
        return null;
    }

    static String resolveServingToolChoice(Object rawToolChoice, boolean hasTools) {
        if (!hasTools) {
            return "NONE";
        }
        String choice = extractToolChoice(rawToolChoice);
        if (choice == null) {
            return "AUTO";
        }
        String normalized = choice.toUpperCase(Locale.ROOT);
        if ("NONE".equals(normalized)) return "NONE";
        if ("REQUIRED".equals(normalized) || "ANY".equals(normalized)) return "REQUIRED";
        return "AUTO";
    }

    private List<Map<String, Object>> parseServingToolCalls(JsonNode callsNode) {
        if (callsNode == null || !callsNode.isArray() || callsNode.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(callsNode.size());
        int index = 0;
        for (JsonNode call : callsNode) {
            String name = call.path("name").asText("").trim();
            if (name.isEmpty()) continue;
            String id = call.path("id").asText("").trim();
            if (id.isEmpty()) {
                id = "call_" + index;
            }
            JsonNode argsNode = call.path("arguments");
            String argsJson = argsNode.isTextual()
                    ? argsNode.asText()
                    : (argsNode.isMissingNode() || argsNode.isNull() ? "{}" : argsNode.toString());
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", name);
            fn.put("arguments", argsJson);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", id);
            entry.put("type", "function");
            entry.put("function", fn);
            out.add(entry);
            index++;
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> serializeOpenAiToolCalls(List<Map<String, Object>> toolCalls) throws IOException {
        if (toolCalls == null || toolCalls.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(toolCalls.size());
        for (int i = 0; i < toolCalls.size(); i++) {
            Map<String, Object> call = toolCalls.get(i);
            if (call == null) continue;
            Map<String, Object> entry = new LinkedHashMap<>(call);
            if (entry.get("function") instanceof Map<?, ?> rawFn) {
                Map<String, Object> fn = new LinkedHashMap<>((Map<String, Object>) rawFn);
                Object args = fn.get("arguments");
                if (args != null && !(args instanceof String)) {
                    fn.put("arguments", objectMapper.writeValueAsString(args));
                } else if (args == null) {
                    fn.put("arguments", "{}");
                }
                entry.put("function", fn);
            }
            out.add(entry);
        }
        return out;
    }

    private record AvailableModel(String modelId,
                                  int contextLength,
                                  Boolean supportsImageInput,
                                  List<String> thinkingVariants,
                                  Map<String, String> thinkingLabels,
                                  String defaultThinking) {}

    record ServingStatus(boolean loaded,
                         String modelId,
                         int maxContextLength,
                         Boolean supportsImageInput,
                         List<String> thinkingVariants,
                         Map<String, String> thinkingLabels,
                         String defaultThinking,
                         String thinkingToggleArgument,
                         String thinkingEffortArgument) {}

    private record ServingGeneration(String generatedText,
                                     String reasoningContent,
                                     List<Map<String, Object>> toolCalls,
                                     String finishReason,
                                     long totalTimeMs,
                                     int promptTokens,
                                     int completionTokens,
                                     int totalTokens) {}

    private void handleLocalStructuredStreaming(OpenAiChatCompletionRequest request,
                                                String modelId,
                                                Map<String, Object> templateArgs,
                                                HttpServletResponse httpResponse) throws Exception {
        prepareSseResponse(httpResponse);
        PrintWriter writer = httpResponse.getWriter();
        String completionId = completionId();
        AtomicInteger chunkCount = new AtomicInteger(0);
        AtomicBoolean anyDeltaSent = new AtomicBoolean(false);

        writeSseChunk(writer, buildChunkJson(completionId, modelId, Map.of("role", "assistant"), null));

        OpenAiThinkStreamRouter thinkRouter = new OpenAiThinkStreamRouter((field, text) -> {
            if (text == null || text.isEmpty()) return;
            anyDeltaSent.set(true);
            chunkCount.incrementAndGet();
            try {
                writeSseChunk(writer, buildChunkJson(completionId, modelId, Map.of(field, text), null));
            } catch (IOException e) {
                log.warn("Failed to write OpenAI SSE chunk", e);
                executionService.cancelGeneration();
            }
        });

        ChatResponse chatResponse = executionService.chatStructuredStreaming(
                toChatMessages(request.getMessages()),
                request.getTools(),
                extractToolChoice(request.getToolChoice()),
                templateArgs,
                toGenerateRequest(request),
                chatTemplateService,
                thinkRouter::accept);
        thinkRouter.flush();

        if (!anyDeltaSent.get()) {
            if (chatResponse.getReasoningContent() != null && !chatResponse.getReasoningContent().isEmpty()) {
                writeSseChunk(writer, buildChunkJson(completionId, modelId,
                        Map.of("reasoning_content", chatResponse.getReasoningContent()), null));
            }
            if (chatResponse.getAssistantMessage() != null && !chatResponse.getAssistantMessage().isEmpty()) {
                writeSseChunk(writer, buildChunkJson(completionId, modelId,
                        Map.of("content", chatResponse.getAssistantMessage()), null));
            }
        }

        Map<String, Object> finalChunk = buildChunkJson(completionId, modelId,
                Collections.emptyMap(), mapFinishReason(chatResponse.getFinishReason()));
        int promptTokens = Math.max(0, chatResponse.getPromptTokens());
        int completionTokens = chatResponse.getCompletionTokens() > 0
                ? chatResponse.getCompletionTokens() : chunkCount.get();
        int totalTokens = chatResponse.getTotalTokens() > 0
                ? chatResponse.getTotalTokens() : promptTokens + completionTokens;
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", promptTokens);
        usage.put("completion_tokens", completionTokens);
        usage.put("total_tokens", totalTokens);
        finalChunk.put("usage", usage);

        writeSseChunk(writer, finalChunk);
        writer.write("data: [DONE]\n\n");
        writer.flush();
    }

    private void prepareSseResponse(HttpServletResponse response) {
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("Connection", "keep-alive");
        response.setHeader("X-Accel-Buffering", "no");
    }

    private void writeSseChunk(PrintWriter writer, Map<String, Object> chunk) throws IOException {
        writer.write("data: " + objectMapper.writeValueAsString(chunk) + "\n\n");
        writer.flush();
    }

    /**
     * Incrementally splits streamed text into {@code reasoning_content} (inside {@code <think>...</think>})
     * and {@code content} deltas while holding back partial tag prefixes across chunk boundaries.
     */
    static final class OpenAiThinkStreamRouter {
        private static final String THINK_OPEN = "<think>";
        private static final String THINK_CLOSE = "</think>";
        private final BiConsumer<String, String> sink;
        private final StringBuilder pending = new StringBuilder();
        private boolean inThinking = false;

        OpenAiThinkStreamRouter(BiConsumer<String, String> sink) {
            this.sink = sink;
        }

        void accept(String delta) {
            if (delta == null || delta.isEmpty()) return;
            pending.append(delta);
            drain(false);
        }

        void flush() {
            drain(true);
        }

        private void drain(boolean eof) {
            while (pending.length() > 0) {
                String buf = pending.toString();
                if (inThinking) {
                    int closeIdx = buf.indexOf(THINK_CLOSE);
                    if (closeIdx >= 0) {
                        if (closeIdx > 0) {
                            sink.accept("reasoning_content", buf.substring(0, closeIdx));
                        }
                        pending.delete(0, closeIdx + THINK_CLOSE.length());
                        inThinking = false;
                        continue;
                    }
                    int hold = eof ? 0 : partialSuffixLength(buf, THINK_CLOSE);
                    int emitLen = buf.length() - hold;
                    if (emitLen > 0) {
                        sink.accept("reasoning_content", buf.substring(0, emitLen));
                        pending.delete(0, emitLen);
                    }
                    break;
                } else {
                    int openIdx = buf.indexOf(THINK_OPEN);
                    if (openIdx >= 0) {
                        if (openIdx > 0) {
                            sink.accept("content", buf.substring(0, openIdx));
                        }
                        pending.delete(0, openIdx + THINK_OPEN.length());
                        inThinking = true;
                        continue;
                    }
                    int hold = eof ? 0 : partialSuffixLength(buf, THINK_OPEN);
                    int emitLen = buf.length() - hold;
                    if (emitLen > 0) {
                        sink.accept("content", buf.substring(0, emitLen));
                        pending.delete(0, emitLen);
                    }
                    break;
                }
            }
        }

        private static int partialSuffixLength(String text, String tag) {
            int max = Math.min(text.length(), tag.length() - 1);
            for (int len = max; len > 0; len--) {
                if (text.regionMatches(text.length() - len, tag, 0, len)) {
                    return len;
                }
            }
            return 0;
        }
    }

    private Map<String, Object> buildChunkJson(String id, String model,
                                                Map<String, Object> deltaFields,
                                                String finishReason) {
        Map<String, Object> chunk = new LinkedHashMap<>();
        chunk.put("id", id);
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", System.currentTimeMillis() / 1000);
        chunk.put("model", model);

        Map<String, Object> delta = new LinkedHashMap<>(deltaFields);

        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finishReason);

        chunk.put("choices", List.of(choice));
        return chunk;
    }

    static String mapFinishReason(String internalReason) {
        if (internalReason == null) return "stop";
        String normalized = internalReason.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("error")) return "stop";
        if ("tool_calls".equals(normalized)) return "tool_calls";
        if (normalized.contains("length") || normalized.contains("max_tokens")) return "length";
        if (normalized.contains("stop")) return "stop";
        return "stop";
    }
}
