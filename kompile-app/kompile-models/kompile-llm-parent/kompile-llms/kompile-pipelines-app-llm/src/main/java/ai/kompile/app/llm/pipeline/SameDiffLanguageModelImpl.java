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

import ai.kompile.core.llm.LanguageModel;
import ai.kompile.core.llm.StructuredChatLanguageModel;
import ai.kompile.pipelines.framework.api.context.Context;
import ai.kompile.pipelines.framework.api.context.Metrics;
import ai.kompile.pipelines.framework.api.context.Profiler;
import ai.kompile.pipelines.framework.api.data.Data;
import ai.kompile.pipelines.framework.api.llm.LLMStepConfig;
import ai.kompile.pipelines.framework.core.context.DefaultContext;
import ai.kompile.pipelines.framework.core.context.NoOpProfiler;
import ai.kompile.pipelines.steps.samediff.llm.SameDiffLanguageModelStepRunner;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.utils.GgufMetadataReader;
import ai.kompile.utils.LocalModelMetadata;
import ai.kompile.utils.SameDiffMetadataReader;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.deeplearning4j.llm.generation.ChatGenerationResult;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipelineConfig;
import org.eclipse.deeplearning4j.llm.generation.GenerationResult;
import org.eclipse.deeplearning4j.llm.generation.GenerationRuntimeBudget;
import org.eclipse.deeplearning4j.llm.generation.SpeculativeDrafter;
import org.eclipse.deeplearning4j.llm.generation.batch.BatchRequestOptions;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchConfig;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchEngine;
import org.eclipse.deeplearning4j.llm.generation.batch.MultiLoraAdapterRegistry;
import org.eclipse.deeplearning4j.llm.generation.batch.StreamingStopFilter;
import org.eclipse.deeplearning4j.llm.generation.kvcache.KvCacheStrategy;
import org.eclipse.deeplearning4j.llm.generation.kvcache.QuantizedPagedKVCache;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.execution.AutoFitAdmissionPlanner;
import org.nd4j.ggml.format.GGMLMetadata;
import org.eclipse.deeplearning4j.llm.generation.sampling.ModelSamplingDefaults;
import org.eclipse.deeplearning4j.llm.generation.sampling.ModelSamplingDefaults.GenerationMode;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.eclipse.deeplearning4j.llm.data.LLMModelDownloader.ModelFamily;
import org.eclipse.deeplearning4j.llm.tokenizer.ChatTemplate;
import org.eclipse.deeplearning4j.llm.tokenizer.HuggingFaceTokenizer;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.eclipse.deeplearning4j.vlm.model.VisionLanguageModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import jakarta.annotation.PreDestroy;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.file.DirectoryStream;
import java.util.Base64;
import java.util.Collections;
import java.util.Locale;
import javax.imageio.ImageIO;
import org.nd4j.autodiff.samediff.serde.ModelSizeInfo;
import org.nd4j.linalg.factory.Nd4j;
import org.nd4j.ggml.GGMLModelImport;
import org.nd4j.ggml.convert.ConversionOptions;
import org.nd4j.ggml.convert.GGMLToSameDiffConverter;
import org.nd4j.ggml.format.GGUFReader;
import org.nd4j.linalg.api.device.DeviceMemoryManager;
import org.nd4j.linalg.factory.Nd4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * In-process SameDiff-backed {@link LanguageModel} and {@link ChatModel} implementation.
 *
 * <p>Runs Hugging Face-tokenized models through DL4J's lifecycle-aware
 * {@link GenerationPipeline}. The pipeline owns the SameDiff model, KV cache,
 * recurrent state, and DSP plan. Legacy WordPiece configurations retain the
 * pipeline-step runner for compatibility. This class is used <b>only in the
 * serving subprocess</b> (port 8091) where the actual model is loaded. It is
 * never used in app-main or model-staging.</p>
 *
 * <p>Model lifecycle (load/unload) and observability (DSP phase, Triton stats) are
 * exposed as public methods consumed by {@link LlmObservabilityService} and
 * {@link LlmModelController} in the subprocess context.</p>
 *
 * <p>Implements {@link ChatModel} so that Spring AI consumers can call
 * {@link #call(Prompt)} directly.</p>
 */
@Service
@ConditionalOnProperty(name = "kompile.llm.direct-serving.enabled", havingValue = "true", matchIfMissing = false)
public class SameDiffLanguageModelImpl implements LanguageModel, StructuredChatLanguageModel, ChatModel {

    private static final Logger logger = LoggerFactory.getLogger(SameDiffLanguageModelImpl.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int CONTINUATION_CHUNK_TOKENS_DEFAULT = 384;

    private final Object loadLock = new Object();
    private final ExecutorService modelExecutionLane;
    private final ModelDeviceContext modelDeviceContext;
    private volatile Thread modelExecutionThread;
    private volatile Integer modelExecutionDevice;
    private volatile long modelDeviceRestorations;
    volatile LoadedModel loaded; // null until first successful load
    private volatile boolean loading;
    private volatile String loadingModelId;
    private volatile long loadStartedAtMs = -1;
    private volatile String loadingPhase;
    private volatile String dspPlanPhase;
    private volatile java.util.concurrent.atomic.AtomicInteger inflightGenerationCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile int dspFrozenCount = -1;
    private volatile String dspPlanReport;
    private volatile Map<String, Object> dspCompilationStats;
    private final Metrics metrics;
    private final Profiler profiler;

    @Autowired
    public SameDiffLanguageModelImpl(
            Optional<Metrics> metricsOpt,
            Optional<Profiler> profilerOpt) {
        this(metricsOpt, profilerOpt, new Nd4jModelDeviceContext());
    }

    SameDiffLanguageModelImpl(
            Optional<Metrics> metricsOpt,
            Optional<Profiler> profilerOpt,
            ModelDeviceContext modelDeviceContext) {
        this.metrics = metricsOpt.orElse(null);
        this.profiler = profilerOpt.orElse(NoOpProfiler.INSTANCE);
        this.modelDeviceContext = Objects.requireNonNull(modelDeviceContext, "modelDeviceContext");
        this.modelExecutionLane = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "samediff-model-execution");
            thread.setDaemon(true);
            this.modelExecutionThread = thread;
            return thread;
        });
        logger.info("SameDiffLanguageModelImpl initialized (direct mode). " +
                "Use POST /api/llm/load to load a model.");
    }

    // ==================== ChatModel impl ====================

    @Override
    public ChatResponse call(Prompt prompt) {
        String composedPrompt = extractPromptText(prompt);
        return executeModelOperation(() ->
                execDirect(requireLoadedModel(), composedPrompt));
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.just(call(prompt));
    }

    // ==================== LanguageModel impl ====================

    @Override
    public String generateResponse(String userQuery, List<String> context) {
        return textualResponse(generateResponseWithPotentialToolCalls(userQuery, context));
    }

    /**
     * Generate with a request-scoped output-token budget without reloading or replacing the model.
     */
    public String generateResponse(String userQuery, List<String> context, int maxNewTokens) {
        return generateResponse(userQuery, context, maxNewTokens, null);
    }

    /**
     * Generate with a request-scoped output-token budget and optional per-request sampling
     * overrides without reloading or replacing the model.
     */
    public String generateResponse(
            String userQuery,
            List<String> context,
            int maxNewTokens,
            SamplingOverrides overrides) {
        return generateResponse(userQuery, context, maxNewTokens, overrides, null);
    }

    /**
     * Generate with a request-scoped output-token budget, optional per-request sampling
     * overrides, and optional {@code requestId} for independent per-stream cancellation when
     * multi-stream continuous batching is active.
     */
    public String generateResponse(
            String userQuery,
            List<String> context,
            int maxNewTokens,
            SamplingOverrides overrides,
            String requestId) {
        return generateResponse(userQuery, context, maxNewTokens, overrides, requestId, BatchRequestOptions.DEFAULT);
    }

    /**
     * Generate with request-scoped output budget, sampling overrides, requestId, and real-time
     * {@link BatchRequestOptions} (priority, deadline, LoRA adapterId, stop sequences, constraint).
     */
    public String generateResponse(
            String userQuery,
            List<String> context,
            int maxNewTokens,
            SamplingOverrides overrides,
            String requestId,
            BatchRequestOptions batchOptions) {
        if (maxNewTokens <= 0) {
            throw new IllegalArgumentException("maxNewTokens must be positive");
        }
        String prompt = composePrompt(userQuery, context);
        LoadedModel current = requireLoadedModel();
        if (current.backend instanceof GenerationPipelineBackend pb && pb.hasContinuousBatchDriver()) {
            this.inflightGenerationCount.incrementAndGet();
            try {
                String generated = pb.generateConcurrent(
                        requestId, prompt, maxNewTokens, overrides, batchOptions, null);
                if (generated != null && !generated.isBlank()) {
                    return generated;
                }
                throw new IllegalStateException("SameDiff language model did not produce a textual response");
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IllegalStateException("SameDiff model execution failed", failure);
            } finally {
                this.inflightGenerationCount.decrementAndGet();
            }
        }
        return textualResponse(executeModelOperation(() ->
                execDirect(requireLoadedModel(), prompt, maxNewTokens, overrides)));
    }

    private static String textualResponse(ChatResponse response) {
        if (response != null && response.getResult() != null
                && response.getResult().getOutput() != null) {
            String text = response.getResult().getOutput().getText();
            if (text != null && !text.isBlank()) {
                return text;
            }
        }
        throw new IllegalStateException("SameDiff language model did not produce a textual response");
    }

    @Override
    public ChatResponse generateResponseWithPotentialToolCalls(String userQuery, List<String> context) {
        String prompt = composePrompt(userQuery, context);
        return executeModelOperation(() ->
                execDirect(requireLoadedModel(), prompt));
    }

    /**
     * Generate through the model-owned chat template with role-preserving
     * history and native structured tool-call parsing.
     */
    public ChatGenerationResult generateChat(ChatTemplate.Request request) {
        return executeModelOperation(() ->
                generateChat(requireLoadedModel(), request, null));
    }

    public ChatGenerationResult generateChat(ChatTemplate.Request request, int maxNewTokens) {
        if (maxNewTokens <= 0) {
            throw new IllegalArgumentException("maxNewTokens must be positive");
        }
        return executeModelOperation(() ->
                generateChat(requireLoadedModel(), request, maxNewTokens));
    }

    /**
     * Portable crawl/serving adapter for the SameDiff model-owned chat template. No prompt
     * serialization or raw-text tool parsing occurs outside samediff-llm.
     *
     * <p>A served vision-language package takes every turn, with or without images, through its
     * own chat template. A text model rejects images with
     * {@link StructuredChatLanguageModel.ImageInputUnsupportedException} instead of dropping
     * them.</p>
     */
    @Override
    public StructuredChatLanguageModel.Response generateChat(
            StructuredChatLanguageModel.Request request, int maxNewTokens) {
        return generateChat(request, maxNewTokens, null);
    }

    /**
     * Structured chat with optional per-request sampling overrides.
     */
    public StructuredChatLanguageModel.Response generateChat(
            StructuredChatLanguageModel.Request request,
            int maxNewTokens,
            SamplingOverrides overrides) {
        return generateChatInternal(request, maxNewTokens, overrides, null, BatchRequestOptions.DEFAULT, null);
    }

    /**
     * Structured chat with optional per-request sampling overrides and caller-visible requestId.
     */
    public StructuredChatLanguageModel.Response generateChat(
            StructuredChatLanguageModel.Request request,
            int maxNewTokens,
            SamplingOverrides overrides,
            String requestId) {
        return generateChatInternal(request, maxNewTokens, overrides, requestId, BatchRequestOptions.DEFAULT, null);
    }

    public StructuredChatLanguageModel.Response generateChat(
            StructuredChatLanguageModel.Request request,
            int maxNewTokens,
            SamplingOverrides overrides,
            String requestId,
            BatchRequestOptions batchOptions) {
        return generateChatInternal(request, maxNewTokens, overrides, requestId, batchOptions, null);
    }

    /**
     * Structured chat with incremental token-chunk streaming and optional per-request sampling
     * overrides. Each decoded chunk is passed to {@code deltaCallback} as soon as its retained-KV
     * decode step completes, and {@link #cancelActiveGeneration()} stops decoding at the next chunk
     * boundary.
     */
    public StructuredChatLanguageModel.Response generateChatStreaming(
            StructuredChatLanguageModel.Request request,
            int maxNewTokens,
            SamplingOverrides overrides,
            Consumer<String> deltaCallback) {
        return generateChatInternal(request, maxNewTokens, overrides, null, BatchRequestOptions.DEFAULT, deltaCallback);
    }

    /**
     * Structured chat streaming with an explicit {@code requestId} so individual streams can be
     * cancelled independently without disturbing concurrent streams in a continuous batch.
     */
    public StructuredChatLanguageModel.Response generateChatStreaming(
            StructuredChatLanguageModel.Request request,
            int maxNewTokens,
            SamplingOverrides overrides,
            String requestId,
            Consumer<String> deltaCallback) {
        return generateChatInternal(request, maxNewTokens, overrides, requestId, BatchRequestOptions.DEFAULT, deltaCallback);
    }

    /**
     * Structured chat streaming with requestId and full {@link BatchRequestOptions}
     * (priority, deadline, LoRA adapterId, streaming stop holdback, and grammar constraint).
     */
    public StructuredChatLanguageModel.Response generateChatStreaming(
            StructuredChatLanguageModel.Request request,
            int maxNewTokens,
            SamplingOverrides overrides,
            String requestId,
            BatchRequestOptions batchOptions,
            Consumer<String> deltaCallback) {
        return generateChatInternal(request, maxNewTokens, overrides, requestId, batchOptions, deltaCallback);
    }

    /**
     * Cooperatively cancel any active streaming/session generation on the loaded backend. Safe to
     * invoke from any HTTP thread while a generation is running on the model lane.
     */
    public boolean cancelActiveGeneration() {
        return cancelActiveGeneration(null);
    }

    /**
     * Cooperatively cancel either a single stream identified by {@code requestId} (when
     * continuous batching is active) or all active generations when {@code requestId} is null/blank.
     */
    public boolean cancelActiveGeneration(String requestId) {
        LoadedModel current = this.loaded;
        if (current == null) {
            return false;
        }
        if (requestId != null && !requestId.isBlank()
                && current.backend instanceof GenerationPipelineBackend pb
                && pb.hasContinuousBatchDriver()) {
            return pb.cancelRequest(requestId);
        }
        current.backend.cancelGeneration();
        return this.inflightGenerationCount.get() > 0;
    }

    private StructuredChatLanguageModel.Response generateChatInternal(
            StructuredChatLanguageModel.Request request,
            int maxNewTokens,
            SamplingOverrides overrides,
            String requestId,
            BatchRequestOptions batchOptions,
            Consumer<String> deltaCallback) {
        Objects.requireNonNull(request, "request");
        if (maxNewTokens <= 0) {
            throw new IllegalArgumentException("maxNewTokens must be positive");
        }
        LoadedModel snapshot = this.loaded;
        if (snapshot != null && !request.hasImages()
                && snapshot.backend instanceof GenerationPipelineBackend pb
                && pb.hasContinuousBatchDriver()) {
            this.inflightGenerationCount.incrementAndGet();
            try {
                return generateTextChatConcurrent(
                        snapshot, pb, request, maxNewTokens, overrides, requestId, batchOptions, deltaCallback);
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IllegalStateException("SameDiff model execution failed", failure);
            } finally {
                this.inflightGenerationCount.decrementAndGet();
            }
        }
        // Apply sliding stop-sequence holdback on single-stream SSE callbacks too so partial stops never leak.
        Consumer<String> effectiveDeltaCallback = deltaCallback;
        StreamingStopFilter singleStreamStopFilter = null;
        if (deltaCallback != null && overrides != null && overrides.hasStopSequences()) {
            singleStreamStopFilter = new StreamingStopFilter(overrides.stopSequences());
            StreamingStopFilter filterRef = singleStreamStopFilter;
            effectiveDeltaCallback = delta -> {
                if (filterRef.isStopped()) {
                    return;
                }
                String safe = filterRef.push(delta);
                if (!safe.isEmpty()) {
                    deltaCallback.accept(safe);
                }
                if (filterRef.isStopped()) {
                    cancelActiveGeneration();
                }
            };
        }
        Consumer<String> finalDeltaCallback = effectiveDeltaCallback;
        StreamingStopFilter finalStopFilter = singleStreamStopFilter;
        StructuredChatLanguageModel.Response result = executeModelOperation(() -> {
            LoadedModel current = requireLoadedModel();
            if (current.backend instanceof VisionLanguageBackend vision) {
                StructuredChatLanguageModel.Response response =
                        generateVisionChat(current, vision, request, maxNewTokens);
                if (finalDeltaCallback != null && !response.content().isEmpty()) {
                    finalDeltaCallback.accept(response.content());
                }
                return response;
            }
            if (request.hasImages()) {
                throw new StructuredChatLanguageModel.ImageInputUnsupportedException(
                        "Loaded local model '" + current.modelId + "' is text-only. Serve a"
                                + " vision-language model package (vision encoder, decoder and"
                                + " tokenizer.json in one directory, e.g. SmolVLM) or switch to a"
                                + " vision-capable provider (/model). Images are rejected, not dropped.");
            }
            return generateTextChat(current, request, maxNewTokens, overrides, finalDeltaCallback);
        });
        if (finalStopFilter != null && deltaCallback != null && !finalStopFilter.isStopped()) {
            String tail = finalStopFilter.flush();
            if (!tail.isEmpty()) {
                deltaCallback.accept(tail);
            }
        }
        return result;
    }

    private StructuredChatLanguageModel.Response generateTextChatConcurrent(
            LoadedModel current,
            GenerationPipelineBackend pb,
            StructuredChatLanguageModel.Request request,
            int maxNewTokens,
            SamplingOverrides overrides,
            String requestId,
            BatchRequestOptions batchOptions,
            Consumer<String> deltaCallback) throws Exception {
        ChatTemplate.Request nativeRequest = toNativeChatRequest(request);
        ChatGenerationResult result = pb.generateChatConcurrent(
                requestId, nativeRequest, maxNewTokens, overrides, batchOptions, deltaCallback);
        return toStructuredChatResponse(result, overrides);
    }

    private static List<ChatTemplate.Message> toNativeMessages(
            List<StructuredChatLanguageModel.Message> source) {
        List<ChatTemplate.Message> messages = new ArrayList<>(source.size());
        for (StructuredChatLanguageModel.Message message : source) {
            List<ChatTemplate.ToolCall> nativeCalls = List.of();
            if (message.toolCalls() != null && !message.toolCalls().isEmpty()) {
                nativeCalls = new ArrayList<>(message.toolCalls().size());
                for (StructuredChatLanguageModel.ToolCall call : message.toolCalls()) {
                    nativeCalls.add(new ChatTemplate.ToolCall(
                            call.id(), call.name(), call.arguments()));
                }
            }
            messages.add(new ChatTemplate.Message(
                    message.role(),
                    message.content(),
                    null,
                    nativeCalls,
                    message.toolCallId(),
                    message.name(),
                    message.reasoningContent()));
        }
        return messages;
    }

    private ChatTemplate.Request toNativeChatRequest(StructuredChatLanguageModel.Request request) {
        List<ChatTemplate.Message> messages = toNativeMessages(request.messages());
        List<ChatTemplate.Tool> tools = new ArrayList<>();
        for (StructuredChatLanguageModel.Tool tool : request.tools()) {
            tools.add(ChatTemplate.Tool.function(
                    tool.name(), tool.description(), tool.parameters()));
        }
        return ChatTemplate.Request.builder()
                .messages(messages)
                .tools(tools)
                .addGenerationPrompt(request.addGenerationPrompt())
                .toolDefinitionFormat(resolveToolDefinitionFormat(request))
                .toolCallFormat(switch (request.toolCallFormat()) {
                    case MODEL -> null;
                    case NATIVE -> ChatTemplate.ToolCallFormat.NATIVE;
                    case JSON -> ChatTemplate.ToolCallFormat.JSON;
                })
                .toolChoice(request.toolChoice()
                        == StructuredChatLanguageModel.ToolChoice.REQUIRED
                        ? ChatTemplate.ToolChoice.REQUIRED
                        : request.toolChoice() == StructuredChatLanguageModel.ToolChoice.NONE
                        ? ChatTemplate.ToolChoice.NONE
                        : ChatTemplate.ToolChoice.AUTO)
                .templateArguments(request.templateArguments())
                .build();
    }

    private static StructuredChatLanguageModel.Response toStructuredChatResponse(
            ChatGenerationResult result, SamplingOverrides overrides) {
        List<StructuredChatLanguageModel.ToolCall> calls = new ArrayList<>();
        for (ChatTemplate.ToolCall call : result.getToolCalls()) {
            calls.add(new StructuredChatLanguageModel.ToolCall(
                    call.getId(), call.getName(), call.getArguments()));
        }
        List<StructuredChatLanguageModel.OutputBlock> outputBlocks = new ArrayList<>();
        for (ChatTemplate.OutputBlock block : result.getOutputBlocks()) {
            outputBlocks.add(new StructuredChatLanguageModel.OutputBlock(
                    block.getType(), block.getContent()));
        }
        String rawText = result.getRawText();
        String content = result.getContent();
        if (overrides != null && overrides.hasStopSequences()) {
            content = overrides.applyStopSequences(content);
            rawText = overrides.applyStopSequences(rawText);
        }
        return new StructuredChatLanguageModel.Response(
                rawText, content, result.getReasoningContent(), outputBlocks, calls, result.getParseErrors());
    }

    private StructuredChatLanguageModel.Response generateTextChat(
            LoadedModel current,
            StructuredChatLanguageModel.Request request,
            int maxNewTokens,
            SamplingOverrides overrides,
            Consumer<String> deltaCallback) {
        ChatTemplate.Request nativeRequest = toNativeChatRequest(request);
        // Already on the model lane: call the lane-local generator, not the public entry point.
        ChatGenerationResult result = generateChat(current, nativeRequest, maxNewTokens, overrides, deltaCallback);
        List<StructuredChatLanguageModel.ToolCall> calls = new ArrayList<>();
        for (ChatTemplate.ToolCall call : result.getToolCalls()) {
            calls.add(new StructuredChatLanguageModel.ToolCall(
                    call.getId(), call.getName(), call.getArguments()));
        }
        List<StructuredChatLanguageModel.OutputBlock> outputBlocks = new ArrayList<>();
        for (ChatTemplate.OutputBlock block : result.getOutputBlocks()) {
            outputBlocks.add(new StructuredChatLanguageModel.OutputBlock(
                    block.getType(), block.getContent()));
        }
        String rawText = result.getRawText();
        String content = result.getContent();
        if (overrides != null && overrides.hasStopSequences()) {
            content = overrides.applyStopSequences(content);
            rawText = overrides.applyStopSequences(rawText);
        }
        return new StructuredChatLanguageModel.Response(
                rawText,
                content,
                result.getReasoningContent(),
                outputBlocks,
                calls,
                result.getParseErrors());
    }

    /**
     * True when the served model is a vision-language package, so chat turns may carry inline
     * images. Surfaces as {@code supportsImageInput} in /api/llm/status.
     */
    public boolean supportsImageInput() {
        LoadedModel current = this.loaded;
        return current != null && current.backend instanceof VisionLanguageBackend;
    }

    /**
     * The loaded model's context window in tokens, or 0 when nothing is loaded or its backend
     * doesn't know it. Surfaces as {@code maxContextLength} in /api/llm/status, which chat
     * clients size their prompts and compaction against.
     */
    public int getMaxContextLength() {
        LoadedModel current = this.loaded;
        return current == null ? 0 : current.backend.contextWindow();
    }

    /**
     * Default per-request output token ceiling configured for the loaded model, or 0 when unknown.
     * Surfaces as {@code maxOutputTokens} in /api/llm/status.
     */
    public int getMaxOutputTokens() {
        LoadedModel current = this.loaded;
        return current == null ? 0 : current.backend.maxOutputTokens();
    }

    /**
     * Token-usage, latency, and finish-reason snapshot from the most recent generation on the
     * loaded model, or {@code null} when no generation has completed or the backend does not
     * report metrics.
     */
    public LastGenerationMetrics getLastGenerationMetrics() {
        LoadedModel current = this.loaded;
        return current == null ? null : current.backend.lastGenerationMetrics();
    }

    /** Token counts, latency, and finish reason captured from one local generation call. */
    public record LastGenerationMetrics(
            int promptTokens,
            int completionTokens,
            int totalTokens,
            double tokensPerSecond,
            long firstTokenLatencyMs,
            String finishReason) {
        static LastGenerationMetrics from(GenerationResult result) {
            if (result == null) {
                return null;
            }
            int prompt = Math.max(0, result.getPromptTokenCount());
            int completion = Math.max(0, result.getGeneratedTokenCount());
            int total = result.getTotalTokenCount() > 0 ? result.getTotalTokenCount() : prompt + completion;
            String finish = result.getFinishReason() == GenerationResult.FinishReason.MAX_TOKENS
                    ? "length"
                    : result.getFinishReason() == GenerationResult.FinishReason.CANCELLED
                    ? "cancelled"
                    : "completed";
            return new LastGenerationMetrics(
                    prompt,
                    completion,
                    total,
                    Math.max(0.0, result.getTokensPerSecond()),
                    Math.max(0L, result.getFirstTokenLatencyMs()),
                    finish);
        }
    }

    /** Optional per-request sampling overrides applied without reloading the model. */
    public record SamplingOverrides(
            Double temperature,
            Integer topK,
            Double topP,
            Double minP,
            Double repetitionPenalty,
            Double frequencyPenalty,
            Double presencePenalty,
            Long seed,
            Boolean doSample,
            List<String> stopSequences) {
        public static final SamplingOverrides EMPTY = new SamplingOverrides(
                null, null, null, null, null, null, null, null, null, List.of());

        public SamplingOverrides {
            stopSequences = stopSequences == null ? List.of() : List.copyOf(stopSequences);
        }

        public boolean isEmpty() {
            return temperature == null && topK == null && topP == null && minP == null
                    && repetitionPenalty == null && frequencyPenalty == null && presencePenalty == null
                    && seed == null && doSample == null && stopSequences.isEmpty();
        }

        public boolean hasSamplingOverrides() {
            return temperature != null || topK != null || topP != null || minP != null
                    || repetitionPenalty != null || frequencyPenalty != null || presencePenalty != null
                    || seed != null || doSample != null;
        }

        public boolean hasStopSequences() {
            return !stopSequences.isEmpty();
        }

        public SamplingConfig applyTo(SamplingConfig base, int maxNewTokens) {
            SamplingConfig source = base != null ? base : SamplingConfig.defaultConfig();
            SamplingConfig.SamplingConfigBuilder builder = source.toBuilder()
                    .maxNewTokens(maxNewTokens);
            double effectiveTemp = temperature != null ? temperature : source.getTemperature();
            int effectiveTopK = topK != null ? topK : source.getTopK();
            if (temperature != null) builder.temperature(effectiveTemp);
            if (topK != null) builder.topK(effectiveTopK);
            if (topP != null) builder.topP(topP);
            if (minP != null) builder.minP(minP);
            if (repetitionPenalty != null) builder.repetitionPenalty(repetitionPenalty);
            if (frequencyPenalty != null) builder.frequencyPenalty(frequencyPenalty);
            if (presencePenalty != null) builder.presencePenalty(presencePenalty);
            if (seed != null) builder.seed(seed);
            boolean effectiveDoSample;
            if (doSample != null) {
                effectiveDoSample = doSample && effectiveTemp > 0.0d;
                builder.doSample(effectiveDoSample);
            } else if (temperature != null || topK != null) {
                effectiveDoSample = effectiveTemp > 0.0d && effectiveTopK != 1;
                builder.doSample(effectiveDoSample);
            } else {
                effectiveDoSample = source.isDoSample();
            }
            SamplingConfig.DecodeStrategy sourceStrategy = source.getDecodeStrategy();
            if (!effectiveDoSample && sourceStrategy == SamplingConfig.DecodeStrategy.SAMPLE) {
                // Route greedy requests to AUTO (not explicit GREEDY) so lossless greedy speculative
                // decoding (MTP / DRAFT / NGRAM) activates whenever configured on the pipeline.
                builder.decodeStrategy(SamplingConfig.DecodeStrategy.AUTO);
            } else if (effectiveDoSample && sourceStrategy == SamplingConfig.DecodeStrategy.GREEDY) {
                builder.decodeStrategy(SamplingConfig.DecodeStrategy.SAMPLE);
            }
            return builder.build();
        }

        public String applyStopSequences(String text) {
            if (text == null || stopSequences.isEmpty()) {
                return text;
            }
            int earliest = text.length();
            for (String seq : stopSequences) {
                if (seq != null && !seq.isEmpty()) {
                    int idx = text.indexOf(seq);
                    if (idx >= 0 && idx < earliest) {
                        earliest = idx;
                    }
                }
            }
            return earliest < text.length() ? text.substring(0, earliest) : text;
        }
    }

    /**
     * Resolved hardware- and model-aware runtime sizing envelope for the loaded model, or
     * {@code null} when nothing is loaded or the backend does not expose an envelope.
     */
    public GenerationRuntimeBudget.RuntimeEnvelope getRuntimeEnvelope() {
        LoadedModel current = this.loaded;
        return current == null ? null : current.backend.runtimeEnvelope();
    }

    /**
     * Live chunked-prefill progress snapshot while a chunked prefill is executing, or
     * {@code null} when idle or decoding.
     */
    public GenerationPipeline.PrefillProgress getActivePrefillProgress() {
        LoadedModel current = this.loaded;
        return current == null ? null : current.backend.activePrefillProgress();
    }

    /**
     * Thinking/reasoning controls declared by the loaded model's chat template, or
     * {@link LocalModelMetadata.ThinkingControls#NONE} when none are declared.
     * Surfaces in {@code /api/llm/status} so chat harnesses and OpenAI facades can reconcile
     * live capabilities without re-reading artifacts from disk.
     */
    public LocalModelMetadata.ThinkingControls getThinkingControls() {
        LoadedModel current = this.loaded;
        return current == null ? LocalModelMetadata.ThinkingControls.NONE : current.backend.thinkingControls();
    }

    /**
     * Run a conversation through the served vision-language package. Each image renders as an
     * image part ahead of its message's text, in conversation order, so an image stays in the
     * turn that sent it; request-level images (the older wire shape) belong to the last user
     * message. Tools are not offered: the package decodes with its plain-text protocol.
     */
    private StructuredChatLanguageModel.Response generateVisionChat(
            LoadedModel current,
            VisionLanguageBackend vision,
            StructuredChatLanguageModel.Request request,
            int maxNewTokens) {
        int imageCount = request.imageCount();
        if (imageCount > StructuredChatLanguageModel.MAX_INLINE_IMAGES_PER_REQUEST) {
            throw new IllegalArgumentException("Local vision chat accepts at most "
                    + StructuredChatLanguageModel.MAX_INLINE_IMAGES_PER_REQUEST
                    + " images per request; got " + imageCount);
        }
        List<StructuredChatLanguageModel.Message> requestMessages = request.messages();
        int lastUser = -1;
        for (int i = requestMessages.size() - 1; i >= 0 && lastUser < 0; i--) {
            if ("user".equalsIgnoreCase(requestMessages.get(i).role())) {
                lastUser = i;
            }
        }
        if (!request.images().isEmpty() && lastUser < 0) {
            throw new IllegalArgumentException("Request images need a user message to attach to");
        }
        List<ChatTemplate.Message> messages = new ArrayList<>(requestMessages.size());
        List<BufferedImage> images = new ArrayList<>(imageCount);
        for (int i = 0; i < requestMessages.size(); i++) {
            StructuredChatLanguageModel.Message message = requestMessages.get(i);
            List<StructuredChatLanguageModel.InlineImage> messageImages =
                    new ArrayList<>(message.images());
            if (i == lastUser) {
                messageImages.addAll(request.images());
            }
            if (messageImages.isEmpty()) {
                messages.add(new ChatTemplate.Message(message.role(), message.content()));
                continue;
            }
            List<ChatTemplate.ContentPart> parts = new ArrayList<>(messageImages.size() + 1);
            for (StructuredChatLanguageModel.InlineImage image : messageImages) {
                images.add(decodeChatImage(image));
                parts.add(ChatTemplate.ContentPart.image());
            }
            if (!message.content().isEmpty()) {
                parts.add(ChatTemplate.ContentPart.text(message.content()));
            }
            messages.add(new ChatTemplate.Message(message.role(), message.content(), parts));
        }
        this.inflightGenerationCount.incrementAndGet();
        try {
            GenerationResult result = vision.generateChat(messages, images, maxNewTokens);
            String text = result.getText() == null ? "" : result.getText();
            return new StructuredChatLanguageModel.Response(
                    text, text, "", List.of(), List.of(), List.of());
        } catch (RuntimeException e) {
            logger.error("Vision chat generation failed for modelId='{}'", current.modelId, e);
            throw e;
        } finally {
            this.inflightGenerationCount.decrementAndGet();
        }
    }

    /**
     * Decode one inline chat image; one over the per-image byte limit, or in a format ImageIO
     * cannot read, is rejected by name.
     */
    static BufferedImage decodeChatImage(StructuredChatLanguageModel.InlineImage image) {
        byte[] bytes;
        try {
            // MIME decoder: tolerates the line breaks some clients wrap base64 at.
            bytes = Base64.getMimeDecoder().decode(image.base64Data());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Chat image (" + image.mimeType() + ") is not valid base64", e);
        }
        if (bytes.length > StructuredChatLanguageModel.MAX_INLINE_IMAGE_BYTES) {
            throw new IllegalArgumentException("Chat image (" + image.mimeType() + ") is "
                    + bytes.length + " bytes; local vision chat accepts at most "
                    + StructuredChatLanguageModel.MAX_INLINE_IMAGE_BYTES + " bytes per image");
        }
        try {
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(bytes));
            if (decoded == null) {
                // Chat clients attach PNG, JPEG, GIF or WebP; ImageIO has no WebP reader.
                throw new IllegalArgumentException("Local vision chat cannot decode "
                        + image.mimeType() + " images; send PNG, JPEG or GIF");
            }
            return decoded;
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not decode chat image ("
                    + image.mimeType() + "): " + e.getMessage(), e);
        }
    }

    /**
     * The loaded pipeline's model-owned tool definition format wins over the per-request
     * wire hint. The model's chat template is the only consumer of the rendered tool
     * definitions, so it must decide the shape (see Gemma's wrapped-function declarations,
     * which fail to render flat definitions with "undefined value").
     */
    private ChatTemplate.ToolDefinitionFormat resolveToolDefinitionFormat(
            StructuredChatLanguageModel.Request request) {
        LoadedModel current = this.loaded;
        if (current != null
                && current.backend instanceof GenerationPipelineBackend pipelineBackend
                && pipelineBackend.modelToolDefinitionFormat != null) {
            return pipelineBackend.modelToolDefinitionFormat;
        }
        return request.toolDefinitionFormat()
                == StructuredChatLanguageModel.ToolDefinitionFormat.FLAT
                ? ChatTemplate.ToolDefinitionFormat.FLAT
                : ChatTemplate.ToolDefinitionFormat.STANDARD;
    }

    private ChatGenerationResult generateChat(LoadedModel current,
                                              ChatTemplate.Request request,
                                              Integer maxNewTokens) {
        return generateChat(current, request, maxNewTokens, null, null);
    }

    private ChatGenerationResult generateChat(LoadedModel current,
                                              ChatTemplate.Request request,
                                              Integer maxNewTokens,
                                              SamplingOverrides overrides,
                                              Consumer<String> deltaCallback) {
        if (request == null) {
            throw new IllegalArgumentException("Chat request must not be null");
        }
        // Count in-flight generations so /api/llm/status keeps polling live DSP
        // phase during the first (lazy-warmup) call instead of going stale.
        this.inflightGenerationCount.incrementAndGet();
        try {
            if (!(current.backend instanceof StructuredChatInferenceBackend)) {
                throw new UnsupportedOperationException(
                        "Loaded inference backend does not support structured chat generation");
            }
            StructuredChatInferenceBackend backend =
                    (StructuredChatInferenceBackend) current.backend;
            if (deltaCallback != null) {
                int budget = maxNewTokens != null ? maxNewTokens : Math.max(1, backend.maxOutputTokens());
                return backend.generateChatStream(request, budget, overrides, deltaCallback);
            }
            if (overrides != null && overrides.hasSamplingOverrides()) {
                int budget = maxNewTokens != null ? maxNewTokens : Math.max(1, backend.maxOutputTokens());
                return backend.generateChat(request, budget, overrides);
            }
            return maxNewTokens == null
                    ? backend.generateChat(request)
                    : backend.generateChat(request, maxNewTokens);
        } catch (RuntimeException e) {
            logger.error("Chat generation failed for modelId='{}'", current.modelId, e);
            throw e;
        } catch (Exception e) {
            logger.error("Chat generation failed for modelId='{}'", current.modelId, e);
            throw new IllegalStateException(
                    "SameDiff LLM chat generation failed for modelId='" + current.modelId + "'", e);
        } finally {
            this.inflightGenerationCount.decrementAndGet();
        }
    }

    // ==================== Direct inference ====================

    private ChatResponse execDirect(LoadedModel current, String prompt) {
        return execDirect(current, prompt, null, null);
    }

    private ChatResponse execDirect(LoadedModel current, String prompt, Integer maxNewTokens) {
        return execDirect(current, prompt, maxNewTokens, null);
    }

    private ChatResponse execDirect(LoadedModel current, String prompt, Integer maxNewTokens,
                                    SamplingOverrides overrides) {
        // Same in-flight counter as structured chat: every live generation keeps
        // the DSP status poll meaningful during lazy warmup.
        this.inflightGenerationCount.incrementAndGet();
        try {
            String text;
            if (overrides != null && overrides.hasSamplingOverrides()) {
                int budget = maxNewTokens != null ? maxNewTokens : Math.max(1, current.backend.maxOutputTokens());
                text = current.backend.generate(prompt, budget, overrides);
            } else {
                text = maxNewTokens != null
                        ? current.backend.generate(prompt, maxNewTokens)
                        : current.backend.generate(prompt);
            }
            if (overrides != null && overrides.hasStopSequences()) {
                text = overrides.applyStopSequences(text);
            }
            if (text == null || text.isBlank()) {
                throw new IllegalStateException("SameDiff LLM did not produce textual output");
            }
            AssistantMessage assistant = new AssistantMessage(text);
            return new ChatResponse(List.of(
                    new Generation(assistant, ChatGenerationMetadata.NULL)));
        } catch (RuntimeException e) {
            logger.error("Generation failed for modelId='{}'", current.modelId, e);
            throw e;
        } catch (Exception e) {
            logger.error("Generation failed for modelId='{}'", current.modelId, e);
            throw new IllegalStateException("SameDiff LLM generation failed for modelId='" + current.modelId + "'", e);
        } finally {
            this.inflightGenerationCount.decrementAndGet();
        }
    }

    // ==================== Model lifecycle ====================

    public int countPromptTokens(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException(
                    "Prompt cannot be null or blank"
            );
        }

        return executeModelOperation(() -> {
            LoadedModel current = requireLoadedModel();
            try {
                return current.backend.countPromptTokens(prompt);
            } catch (RuntimeException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IllegalStateException(
                        "Failed to count prompt tokens for model '"
                                + current.modelId
                                + "'",
                        failure
                );
            }
        });
    }

    /**
     * Load (or reload) a SameDiff LLM, replacing any previously loaded model.
     */
    public void loadModel(String modelId, Path modelFile, Path tokenizerFile,
                          Map<String, Object> configOpts) throws Exception {
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(modelFile, "modelFile");
        Objects.requireNonNull(tokenizerFile, "tokenizerFile");

        if (!Files.exists(modelFile) && !hasShardFiles(modelFile)) {
            throw new IOException("SameDiff model file does not exist: " + modelFile);
        }
        if (!Files.exists(tokenizerFile)) {
            throw new IOException("Tokenizer file/directory does not exist: " + tokenizerFile);
        }

        Map<String, Object> opts = configOpts != null
                ? new HashMap<>(configOpts)
                : new HashMap<>();
        executeOnModelLane(() -> {
            loadModelOnExecutionLane(modelId, modelFile, tokenizerFile, opts);
            return null;
        });
    }

    private void loadModelOnExecutionLane(String modelId, Path modelFile, Path tokenizerFile,
                                          Map<String, Object> opts) throws Exception {
        long start = System.currentTimeMillis();
        this.loadingModelId = modelId;
        this.loadStartedAtMs = start;
        this.loading = true;
        this.loadingPhase = "Selecting execution device and estimating model footprint";
        this.dspPlanPhase = null;
        this.dspFrozenCount = -1;
        this.dspPlanReport = null;
        this.dspCompilationStats = null;

        int executionDevice = -1;
        ScheduledExecutorService dspPoller = null;
        InferenceBackend backend = null;
        try {
            long requiredLoadBytes = estimateModelLoadPeakBytes(modelFile, opts);
            Integer existingExecutionDevice = this.modelExecutionDevice;
            executionDevice = existingExecutionDevice != null
                    ? existingExecutionDevice
                    : modelDeviceContext.selectDeviceForModel(requiredLoadBytes);
            modelDeviceContext.switchTo(executionDevice, "model-load-start");

            String tokenizerType = stringOpt(opts, "tokenizerType", "huggingface");
            int maxNewTokens = intOpt(opts, "maxNewTokens", 256);
            int maxPrefillLength = intOpt(opts, "maxPrefillLength", 0);
            String chatTemplate = stringOpt(opts, "chatTemplate", null);
            String inputIdsName = stringOpt(opts, "inputIdsPlaceholderName", "input_ids");
            String attentionMaskName = stringOpt(opts, "attentionMaskPlaceholderName", "attention_mask");
            String logitsName = stringOpt(opts, "logitsOutputName", "logits");

            dspPoller = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "dsp-phase-poller");
                t.setDaemon(true);
                return t;
            });
            dspPoller.scheduleAtFixedRate(this::pollDspPhase, 3, 5, TimeUnit.SECONDS);

            Optional<VisionLanguagePackage> visionPackage = VisionLanguagePackage.detect(modelFile);
            if (visionPackage.isPresent()) {
                // A vision-language package IS the chat model: one load, every turn goes
                // through its own template, tiling and decoder.
                this.loadingPhase = "Loading vision-language model package "
                        + visionPackage.get().directory();
                VisionLanguageModel model = visionPackage.get().load();
                backend = new VisionLanguageBackend(
                        model, maxNewTokens, resolveEosTokenId(model.getTokenizer(), opts));
                logger.info("Serving vision-language package '{}' from {} (image chat enabled)",
                        modelId, visionPackage.get().directory());
            } else {
                this.loadingPhase = "Loading tokenizer and lifecycle-managed SameDiff generation pipeline";
                backend = createInferenceBackend(
                        modelId, modelFile, tokenizerFile, opts, tokenizerType,
                        maxNewTokens, maxPrefillLength, chatTemplate,
                        inputIdsName, attentionMaskName, logitsName, executionDevice);
            }
            this.loadingPhase = "Model and generation pipeline loaded";
        } catch (Exception e) {
            this.loading = false;
            this.loadingModelId = null;
            this.loadStartedAtMs = -1;
            this.loadingPhase = null;
            this.dspPlanPhase = null;
            this.dspFrozenCount = -1;
            this.dspPlanReport = null;
            this.dspCompilationStats = null;
            if (executionDevice >= 0) {
                try {
                    modelDeviceContext.switchTo(executionDevice, "failed-model-load-cleanup");
                } catch (RuntimeException deviceFailure) {
                    e.addSuppressed(deviceFailure);
                }
            }
            closeBackendQuietly(backend, "partially loaded model '" + modelId + "'");
            throw e;
        } finally {
            if (dspPoller != null) {
                dspPoller.shutdownNow();
            }
        }

        modelDeviceContext.switchTo(executionDevice, "model-load-complete");
        long durationMs = System.currentTimeMillis() - start;
        synchronized (loadLock) {
            LoadedModel previous = this.loaded;
            this.modelExecutionDevice = executionDevice;
            this.loaded = new LoadedModel(modelId, backend, durationMs);
            this.loading = false;
            this.loadingModelId = null;
            this.loadStartedAtMs = -1;
            this.loadingPhase = null;
            this.dspPlanPhase = null;
            this.dspFrozenCount = -1;
            this.dspPlanReport = null;
            this.dspCompilationStats = null;
            if (previous != null) {
                logger.info("Replaced previously loaded model '{}' with '{}'",
                        previous.modelId, modelId);
                closeBackendQuietly(previous.backend, "previous model '" + previous.modelId + "'");
            } else {
                logger.info("Loaded model '{}' in {} ms", modelId, durationMs);
            }
        }
    }

    public void unloadModel() {
        // Cancel any in-flight decode / continuous-batch streams first so unloading does not
        // block behind a long or stalled generation on the model execution lane.
        try {
            cancelActiveGeneration();
        } catch (RuntimeException ignored) {
            // Best-effort abort before acquiring the model lane.
        }
        executeModelOperation(() -> {
            synchronized (loadLock) {
                LoadedModel current = this.loaded;
                this.loaded = null;
                if (current != null) {
                    closeBackendQuietly(current.backend, "model '" + current.modelId + "'");
                    logger.info("Unloaded model '{}'", current.modelId);
                }
                this.modelExecutionDevice = null;
            }
            return null;
        });
    }

    @PreDestroy
    public void shutdown() {
        if (modelExecutionLane.isShutdown()) {
            return;
        }
        try {
            unloadModel();
        } finally {
            modelExecutionLane.shutdownNow();
        }
    }

    private LoadedModel requireLoadedModel() {
        LoadedModel current = this.loaded;
        if (current == null) {
            throw new IllegalStateException(
                    "No SameDiff language model loaded. POST /api/llm/load first.");
        }
        return current;
    }

    private <T> T executeModelOperation(Callable<T> operation) {
        try {
            T result = executeOnModelLane(operation);
            trimGpuMemoryPoolsAfterOperation();
            return result;
        } catch (RuntimeException | Error failure) {
            trimGpuMemoryPoolsAfterOperation();
            throw failure;
        } catch (Exception failure) {
            trimGpuMemoryPoolsAfterOperation();
            throw new IllegalStateException("SameDiff model execution failed", failure);
        }
    }

    /**
     * Trim CUDA memory pools after each model operation. Plan-owned buffers from a finished
     * generation stay reserved in the CUDA pool; without a trim the reserved footprint
     * ratchets upward across requests on the same serving child until the card is exhausted
     * (observed: 11.7 GB → 22.4 GB over six generations on one child). The trim releases
     * reserved-but-unused pool blocks only — live plan buffers and weights are untouched.
     */
    private static void trimGpuMemoryPoolsAfterOperation() {
        try {
            var nativeOps = Nd4j.getNativeOps();
            int numDevices = Nd4j.getAffinityManager().getNumberOfDevices();
            for (int device = 0; device < numDevices; device++) {
                nativeOps.trimMemoryPool(device);
            }
        } catch (Exception ignore) {
            // best-effort: trimming is an optimization, never fail the operation for it
        }
    }

    private <T> T executeOnModelLane(Callable<T> operation) throws Exception {
        Callable<T> deviceBoundOperation = () -> executeOnBoundModelDevice(operation);
        if (Thread.currentThread() == modelExecutionThread) {
            return deviceBoundOperation.call();
        }
        try {
            return modelExecutionLane.submit(deviceBoundOperation).get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted while waiting for SameDiff model execution", interrupted);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("SameDiff model execution failed", cause);
        }
    }

    private <T> T executeOnBoundModelDevice(Callable<T> operation) throws Exception {
        restoreModelExecutionDevice("operation-start", true);
        Throwable operationFailure = null;
        try {
            return operation.call();
        } catch (Exception | Error failure) {
            operationFailure = failure;
            throw failure;
        } finally {
            try {
                restoreModelExecutionDevice("operation-complete", false);
            } catch (RuntimeException restoreFailure) {
                if (operationFailure != null) {
                    operationFailure.addSuppressed(restoreFailure);
                } else {
                    throw restoreFailure;
                }
            }
        }
    }

    private void restoreModelExecutionDevice(String reason, boolean unexpectedAtBoundary) {
        Integer expectedDevice = this.modelExecutionDevice;
        if (expectedDevice == null) {
            return;
        }
        int currentDevice = modelDeviceContext.currentDevice();
        if (currentDevice == expectedDevice) {
            return;
        }

        modelDeviceContext.switchTo(expectedDevice, reason);
        this.modelDeviceRestorations++;
        if (unexpectedAtBoundary) {
            logger.warn(
                    "Restored pooled model execution device from {} to {} at {}",
                    currentDevice, expectedDevice, reason);
        } else {
            logger.debug(
                    "Restored pooled model execution device from {} to {} after internal execution",
                    currentDevice, expectedDevice);
        }
    }

    // ==================== Status getters ====================

    public boolean isLoaded() { return this.loaded != null; }

    public String getLoadedModelId() {
        LoadedModel current = this.loaded;
        return current != null ? current.modelId : null;
    }

    public long getLoadDurationMs() {
        LoadedModel current = this.loaded;
        return current != null ? current.loadDurationMs : -1L;
    }

    public boolean isLoading() { return this.loading; }
    public String getLoadingModelId() { return this.loadingModelId; }

    public long getLoadElapsedMs() {
        long started = this.loadStartedAtMs;
        return started > 0 ? System.currentTimeMillis() - started : -1L;
    }

    public String getLoadingPhase() { return this.loadingPhase; }

    /** Number of generations currently executing on the model lane. */
    public int getInflightGenerationCount() { return this.inflightGenerationCount.get(); }

    /**
     * One synchronous DSP poll, safe to call from any thread. Used by the status
     * endpoint during in-flight generations so warmup progress is visible.
     */
    public void pollDspPhaseNow() { pollDspPhase(); }

    /**
     * Live DSP phase during an in-flight generation. Extracted so the status
     * poller and callers share one truth source; the phase is derived from the
     * CURRENT native diagnostic report, never from a cached file or an old poll.
     */
    public String inferLiveDspPhase() {
        try {
            LoadedModel current = this.loaded;
            if (current != null && current.backend instanceof GenerationPipelineBackend pipelineBackend) {
                String livePhase = pipelineBackend.dspPlanPhase();
                if (livePhase != null && !livePhase.isBlank()) {
                    return livePhase;
                }
            }
            String report = org.nd4j.autodiff.samediff.diagnostics.DspDiagnostics.getPlanReport();
            if (report == null || report.isBlank()) return null;
            if (report.contains("REPLAYING")) return "REPLAYING";
            if (report.contains("SHAPES_FROZEN")) return "SHAPES_FROZEN";
            if (report.contains("SLOT_BY_SLOT")) return "SLOT_BY_SLOT";
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }
    public Integer getModelExecutionDevice() { return this.modelExecutionDevice; }
    public long getModelDeviceRestorations() { return this.modelDeviceRestorations; }
    public String getDspPlanPhase() {
        LoadedModel current = this.loaded;
        if (current != null) {
            String livePhase = current.backend.dspPlanPhase();
            if (livePhase != null && !livePhase.isBlank()) {
                this.dspPlanPhase = livePhase;
                return livePhase;
            }
        }
        return this.dspPlanPhase;
    }

    public int getDspFrozenCount() {
        LoadedModel current = this.loaded;
        if (current != null) {
            int liveFrozenCount = current.backend.dspFrozenExecutionCount();
            if (liveFrozenCount >= 0) {
                this.dspFrozenCount = liveFrozenCount;
                return liveFrozenCount;
            }
        }
        return this.dspFrozenCount;
    }
    public String getDspPlanReport() { return this.dspPlanReport; }
    public Map<String, Object> getDspCompilationStats() { return this.dspCompilationStats; }

    /**
     * Cross-request KV prefix-cache observability snapshot for the loaded model.
     *
     * <p>Returns counters from the live {@code KvPrefixBlockPool} (blockSize,
     * residentBlocks, currentBytes, totalLookups, totalHits, hitRate,
     * totalHitTokens, totalStoredTokens) when the loaded backend owns a prefix
     * pool, {@code {"enabled": false}} when the model loaded without prefix
     * caching, and {@code null} when no model is loaded. Consumed by the serving
     * {@code /api/llm/status} endpoint and {@link LlmObservabilityService} for
     * cache hit-rate monitoring.</p>
     */
    public Map<String, Object> getPrefixCacheStats() {
        LoadedModel current = this.loaded;
        if (current == null) return null;
        if (current.backend instanceof GenerationPipelineBackend pipelineBackend) {
            return pipelineBackend.prefixCacheStats();
        }
        return Map.of("enabled", false);
    }

    /** Pre-allocation memory admission receipt from AutoFitAdmissionPlanner, or null if unavailable. */
    public Map<String, Object> getAdmissionReceipt() {
        LoadedModel current = this.loaded;
        if (current == null) return null;
        if (current.backend instanceof GenerationPipelineBackend pipelineBackend) {
            Map<String, Object> receipt = pipelineBackend.admissionReceiptMap();
            return receipt.isEmpty() ? null : receipt;
        }
        return null;
    }

    /** Live multi-stream continuous batching telemetry snapshot, or {"enabled": false} when single-stream. */
    public Map<String, Object> getContinuousBatchStats() {
        LoadedModel current = this.loaded;
        if (current == null) return null;
        if (current.backend instanceof GenerationPipelineBackend pipelineBackend) {
            return pipelineBackend.continuousBatchStats();
        }
        return Map.of("enabled", false, "maxStreams", 1);
    }

    /** True when the currently loaded model is backed by a multi-stream ContinuousBatchDriver. */
    public boolean isContinuousBatchingEnabled() {
        LoadedModel current = this.loaded;
        return current != null
                && current.backend instanceof GenerationPipelineBackend pipelineBackend
                && pipelineBackend.hasContinuousBatchDriver();
    }

    /** List descriptors of currently registered runtime LoRA adapters on the active continuous batch engine. */
    public List<Map<String, Object>> listRuntimeAdapters() {
        LoadedModel current = this.loaded;
        if (current != null && current.backend instanceof GenerationPipelineBackend pipelineBackend) {
            return pipelineBackend.describeAdapters();
        }
        return Collections.emptyList();
    }

    /** Hot-load a PEFT SafeTensors LoRA adapter from disk without reloading the base model. */
    public Map<String, Object> loadRuntimeAdapter(String adapterId, String path) throws IOException {
        LoadedModel current = this.loaded;
        if (current == null) {
            throw new IllegalStateException("No model loaded; POST /api/llm/load first");
        }
        if (!(current.backend instanceof GenerationPipelineBackend pipelineBackend)
                || !pipelineBackend.hasContinuousBatchDriver()) {
            throw new UnsupportedOperationException(
                    "Runtime multi-LoRA adapters require continuous batching (maxStreams > 1)");
        }
        return pipelineBackend.loadAdapter(adapterId, path);
    }

    /** Hot-unload and close a registered runtime LoRA adapter by ID. */
    public boolean unregisterRuntimeAdapter(String adapterId) {
        LoadedModel current = this.loaded;
        if (current != null && current.backend instanceof GenerationPipelineBackend pipelineBackend) {
            return pipelineBackend.unregisterAdapter(adapterId);
        }
        return false;
    }

    /** Prometheus exposition metrics for GET /metrics. */
    public String getPrometheusMetrics() {
        LoadedModel current = this.loaded;
        if (current != null && current.backend instanceof GenerationPipelineBackend pb && pb.hasContinuousBatchDriver()) {
            return pb.prometheusMetrics(current.modelId);
        }
        String label = (current != null && current.modelId != null ? current.modelId : "none").replace("\"", "\\\"");
        return "# HELP kompile_llm_active_streams Currently active generation streams\n"
                + "# TYPE kompile_llm_active_streams gauge\n"
                + "kompile_llm_active_streams{model=\"" + label + "\"} " + this.inflightGenerationCount.get() + "\n";
    }

    /** Configured pipelined decode feedback depth (1 = synchronous, > 1 = pipelined). */
    public int getDecodePipelineDepth() {
        LoadedModel current = this.loaded;
        if (current != null && current.backend instanceof GenerationPipelineBackend pipelineBackend) {
            return pipelineBackend.decodePipelineDepth();
        }
        return 1;
    }

    /** Live decoding strategy, MTP/draft capability, and cumulative speculative acceptance diagnostics. */
    public Map<String, Object> getDecodingDiagnostics() {
        LoadedModel current = this.loaded;
        if (current != null && current.backend instanceof GenerationPipelineBackend pipelineBackend) {
            return pipelineBackend.decodingDiagnostics();
        }
        return Collections.emptyMap();
    }

    // ==================== DSP diagnostics polling ====================

    private void pollDspPhase() {
        try {
            LoadedModel current = this.loaded;
            String livePhase = null;
            int liveFrozenCount = -1;
            if (current != null && current.backend instanceof GenerationPipelineBackend pipelineBackend) {
                livePhase = pipelineBackend.dspPlanPhase();
                liveFrozenCount = pipelineBackend.dspFrozenExecutionCount();
            }
            if (livePhase != null && !livePhase.isBlank()) {
                this.dspPlanPhase = livePhase;
            }
            if (liveFrozenCount >= 0) {
                this.dspFrozenCount = liveFrozenCount;
            }

            String report = org.nd4j.autodiff.samediff.diagnostics.DspDiagnostics.getPlanReport();
            if (report != null && !report.isBlank()) {
                this.dspPlanReport = report.length() > 4096
                        ? report.substring(0, 4096) + "..." : report;

                if (livePhase == null) {
                    if (report.contains("REPLAYING") || report.contains("replay")) {
                        this.dspPlanPhase = "REPLAYING";
                    } else if (report.contains("SHAPES_FROZEN") || report.contains("frozen")) {
                        this.dspPlanPhase = "SHAPES_FROZEN";
                    } else if (report.contains("SLOT_BY_SLOT") || report.contains("slot-by-slot")) {
                        this.dspPlanPhase = "SLOT_BY_SLOT";
                    }
                }
            }
            // Warmup is lazy: Triton JIT + CUDA-graph capture happen on the FIRST
            // generation, after the load-time poller shut down. A live in-flight
            // generation therefore runs an untimed status poll so /api/llm/status
            // reports the current phase/compile stats instead of stale load-time data.
            if (this.inflightGenerationCount.get() > 0 && livePhase == null) {
                this.dspPlanPhase = inferLiveDspPhase();
            }

            String json = org.nd4j.autodiff.samediff.diagnostics.DspDiagnostics.getJsonReport();
            if (json != null && !json.isBlank()) {
                try {
                    JsonNode node = MAPPER.readTree(json);
                    if (liveFrozenCount < 0 && node.has("frozenExecutionCount")) {
                        this.dspFrozenCount = node.get("frozenExecutionCount").asInt(-1);
                    }

                    Map<String, Object> stats = new java.util.LinkedHashMap<>();

                    JsonNode planInfo = node.get("planInfo");
                    if (planInfo != null) {
                        stats.put("numSlots", planInfo.path("numSlots").asInt(0));
                        stats.put("numSegments", planInfo.path("numSegments").asInt(0));
                        stats.put("stepsExecuted", planInfo.path("stepsExecuted").asInt(0));
                        stats.put("totalTimeMs", planInfo.path("totalTimeMs").asDouble(0));
                    }

                    JsonNode catStats = node.get("categoryStats");
                    if (catStats != null) {
                        JsonNode compile = catStats.get("COMPILE");
                        if (compile != null) {
                            stats.put("compileEvents", compile.path("events").asInt(0));
                            if (compile.has("totalTimeUs")) {
                                stats.put("compileTotalMs", compile.path("totalTimeUs").asLong(0) / 1000.0);
                                stats.put("compileMaxMs", compile.path("maxTimeUs").asLong(0) / 1000.0);
                            }
                        }
                        JsonNode jit = catStats.get("JIT");
                        if (jit != null) {
                            stats.put("jitEvents", jit.path("events").asInt(0));
                            if (jit.has("totalTimeUs")) {
                                stats.put("jitTotalMs", jit.path("totalTimeUs").asLong(0) / 1000.0);
                            }
                        }
                        JsonNode segment = catStats.get("SEGMENT");
                        if (segment != null) {
                            stats.put("segmentEvents", segment.path("events").asInt(0));
                        }
                        JsonNode timing = catStats.get("TIMING");
                        if (timing != null) {
                            stats.put("timingEvents", timing.path("events").asInt(0));
                        }
                    }

                    JsonNode events = node.get("events");
                    int cacheHits = 0, cacheStored = 0, cacheMisses = 0, cacheStale = 0;
                    String currentKernel = null;
                    List<String> recentCompilations = new ArrayList<>();
                    if (events != null && events.isArray()) {
                        for (JsonNode ev : events) {
                            String msg = ev.path("message").asText("");
                            if (msg.contains("cache HIT")) {
                                cacheHits++;
                            } else if (msg.contains("cache STORED")) {
                                cacheStored++;
                                currentKernel = extractSubSegmentRange(msg);
                                if (currentKernel != null) recentCompilations.add(currentKernel);
                            } else if (msg.contains("cache MISS") || msg.contains("cache miss")) {
                                cacheMisses++;
                            } else if (msg.contains("stale")) {
                                cacheStale++;
                            }
                        }
                    }

                    Map<String, Object> tritonInfo = new java.util.LinkedHashMap<>();
                    tritonInfo.put("cacheHits", cacheHits);
                    tritonInfo.put("newCompilations", cacheStored);
                    tritonInfo.put("cacheMisses", cacheMisses);
                    tritonInfo.put("cacheStale", cacheStale);
                    boolean isTritonCompiling = cacheStored > 0;
                    tritonInfo.put("isCompiling", isTritonCompiling);
                    if (currentKernel != null) tritonInfo.put("currentKernel", currentKernel);
                    if (!recentCompilations.isEmpty()) {
                        int fromIdx = Math.max(0, recentCompilations.size() - 10);
                        tritonInfo.put("recentCompilations",
                                recentCompilations.subList(fromIdx, recentCompilations.size()));
                    }
                    String cacheDir = System.getProperty("nd4j.triton.cacheDir");
                    if (cacheDir == null) cacheDir = System.getenv("ND4J_TRITON_CACHE_DIR");
                    if (cacheDir == null) cacheDir = System.getProperty("user.home")
                            + "/.kompile/cache/triton/triton_cache";
                    tritonInfo.put("cacheDir", cacheDir);
                    stats.put("tritonCompilation", tritonInfo);

                    if ("SHAPES_FROZEN".equals(this.dspPlanPhase)) {
                        if (isTritonCompiling) {
                            this.loadingPhase = String.format(
                                    "Triton kernel compilation: %d compiled, %d from cache%s",
                                    cacheStored, cacheHits,
                                    currentKernel != null ? " (current: " + currentKernel + ")" : "");
                        } else if (cacheHits > 0 && cacheStored == 0) {
                            this.loadingPhase = String.format(
                                    "DSP warmup: loading %d cached Triton kernels", cacheHits);
                        } else {
                            this.loadingPhase = "DSP: shapes frozen, compiling kernels";
                        }
                    } else if ("REPLAYING".equals(this.dspPlanPhase)) {
                        this.loadingPhase = "DSP: replaying compiled plan";
                    } else if ("SLOT_BY_SLOT".equals(this.dspPlanPhase)) {
                        this.loadingPhase = "DSP: slot-by-slot warmup";
                    }

                    this.dspCompilationStats = stats;
                } catch (Exception e) {
                    logger.trace("Failed to parse DSP compilation stats from status: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            logger.trace("DSP phase poll skipped: {}", e.getMessage());
        }
    }

    private static String extractSubSegmentRange(String message) {
        int bracketStart = message.indexOf('[');
        int bracketEnd = message.indexOf(']', bracketStart);
        if (bracketStart >= 0 && bracketEnd > bracketStart) {
            return "segment " + message.substring(bracketStart + 1, bracketEnd);
        }
        int hashIdx = message.indexOf("hash ");
        if (hashIdx >= 0) {
            String rest = message.substring(hashIdx + 5).trim();
            int spaceIdx = rest.indexOf(' ');
            if (spaceIdx > 0) return "hash " + rest.substring(0, Math.min(spaceIdx, 12));
            return "hash " + rest.substring(0, Math.min(rest.length(), 12));
        }
        return null;
    }

    // ==================== Helpers ====================

    private static String extractPromptText(Prompt prompt) {
        if (prompt == null || prompt.getInstructions() == null
                || prompt.getInstructions().isEmpty()) {
            throw new IllegalArgumentException("SameDiff language model prompt must contain at least one instruction");
        }
        StringBuilder sb = new StringBuilder();
        String userText = null;
        List<String> systemParts = new ArrayList<>();

        for (org.springframework.ai.chat.messages.Message message : prompt.getInstructions()) {
            if (message instanceof SystemMessage) systemParts.add(message.getText());
            else if (message instanceof UserMessage) userText = message.getText();
        }
        if (!systemParts.isEmpty()) {
            sb.append("System:\n");
            for (String sys : systemParts) sb.append(sys).append("\n");
            sb.append("\n");
        }
        if (userText != null) sb.append(userText);
        String text = sb.toString().trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("SameDiff language model prompt did not contain textual content");
        }
        return text;
    }

    private static String composePrompt(String userQuery, List<String> context) {
        if (userQuery == null || userQuery.isBlank()) {
            throw new IllegalArgumentException("SameDiff language model user query cannot be empty");
        }
        if (context == null || context.isEmpty()) return userQuery;
        StringBuilder sb = new StringBuilder("Context:\n");
        List<String> filtered = new ArrayList<>();
        for (String c : context) { if (c != null && !c.isBlank()) filtered.add(c); }
        for (int i = 0; i < filtered.size(); i++) {
            sb.append("[").append(i + 1).append("] ").append(filtered.get(i)).append("\n");
        }
        sb.append("\nUser: ").append(userQuery);
        return sb.toString();
    }

    private static String stringOpt(Map<String, Object> opts, String key, String defaultValue) {
        Object v = opts.get(key);
        return v != null ? String.valueOf(v) : defaultValue;
    }

    private static int intOpt(Map<String, Object> opts, String key, int defaultValue) {
        Object v = opts.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt((String) v); } catch (NumberFormatException e) {
                logger.debug("Option '{}' has non-integer value '{}', using default {}: {}", key, v, defaultValue, e.getMessage());
            }
        }
        return defaultValue;
    }

    private static double doubleOpt(Map<String, Object> opts, String key, double defaultValue) {
        Object v = opts.get(key);
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            try { return Double.parseDouble((String) v); } catch (NumberFormatException e) {
                logger.debug("Option '{}' has non-double value '{}', using default {}: {}", key, v, defaultValue, e.getMessage());
            }
        }
        return defaultValue;
    }

    private static Long nullableLongOpt(Map<String, Object> opts, String key) {
        Object value = opts.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String stringValue) {
            try {
                return Long.parseLong(stringValue);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "Option '" + key + "' must be a long integer: " + value, e);
            }
        }
        throw new IllegalArgumentException(
                "Option '" + key + "' must be a long integer: " + value);
    }

    private static boolean hasShardFiles(Path modelFile) {
        Path parent = modelFile.toAbsolutePath().getParent();
        if (parent == null || !Files.isDirectory(parent)) return false;
        String baseName = modelFile.getFileName().toString();
        int dotIdx = baseName.lastIndexOf('.');
        if (dotIdx > 0) baseName = baseName.substring(0, dotIdx);
        String prefix = baseName + ".shard0-of-";
        try (java.util.stream.Stream<Path> entries = Files.list(parent)) {
            return entries.anyMatch(p -> {
                String n = p.getFileName().toString();
                return n.startsWith(prefix) && n.endsWith(".sdnb");
            });
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Retained-KV continuation is implicit only when the decoder being executed is GGUF.
     *
     * <p>A staged SDNB commonly sits beside the GGUF it was converted from. That sibling is useful
     * provenance (and may supply the chat template), but it does not change the decoder path or
     * prove that the converted graph supports {@link GenerationPipeline.GenerationSession}. This
     * intentionally matches model staging's execution contract, which checks the decoder path
     * itself before selecting continuation.</p>
     */
    static boolean isDirectGgufDecoder(Path modelFile) {
        if (modelFile == null || modelFile.getFileName() == null) {
            return false;
        }
        return modelFile.getFileName().toString()
                .toLowerCase(java.util.Locale.ROOT)
                .endsWith(".gguf");
    }

    static long estimateModelLoadPeakBytes(Path modelFile, Map<String, Object> opts) {
        if (!isDirectGgufDecoder(modelFile)) {
            return 0;
        }
        ConversionOptions conversionOptions = ConversionOptions.forInference();
        ModelSizeInfo modelSize = new GGMLToSameDiffConverter(conversionOptions)
                .estimateModelSize(modelFile.toFile());
        long residentBytes = modelSize.getTotalBytes();
        boolean optimizerEnabled = booleanOpt(opts, "graphOptimizerEnabled", true);
        return modelLoadPeakBytes(residentBytes, optimizerEnabled);
    }

    static long modelLoadPeakBytes(long residentBytes, boolean optimizerEnabled) {
        if (residentBytes < 0) {
            throw new IllegalArgumentException("residentBytes must not be negative");
        }
        return optimizerEnabled ? Math.multiplyExact(residentBytes, 2L) : residentBytes;
    }

    static String formatModelFileSize(long bytes) {
        if (bytes <= 0L) {
            return "";
        }
        double mb = bytes / (1024.0 * 1024.0);
        if (mb < 1024.0) {
            return String.format(java.util.Locale.ROOT, " (%.1f MB)", mb);
        }
        return String.format(java.util.Locale.ROOT, " (%.2f GB)", mb / 1024.0);
    }

    private static GenerationPipeline.ModelLoader directGgufModelLoader(
            Path modelFile, int executionDevice) {
        return directGgufModelLoader(modelFile, executionDevice, false, 0, null);
    }

    private static GenerationPipeline.ModelLoader directGgufModelLoader(
            Path modelFile,
            int executionDevice,
            boolean pagedKvAttention,
            int pagedKvBlockSize,
            AtomicReference<GGMLMetadata> capturedMetadata) {
        return directGgufModelLoader(modelFile, null, executionDevice, pagedKvAttention, pagedKvBlockSize, capturedMetadata);
    }

    private static GenerationPipeline.ModelLoader directGgufModelLoader(
            Path modelFile,
            Path draftModelFile,
            int executionDevice,
            boolean pagedKvAttention,
            int pagedKvBlockSize,
            AtomicReference<GGMLMetadata> capturedMetadata) {
        if (!isDirectGgufDecoder(modelFile) && !isDirectGgufDecoder(draftModelFile)) {
            return null;
        }
        Path normalizedTarget = modelFile != null ? modelFile.toAbsolutePath().normalize() : null;
        Map<String, GenerationPipeline.ModelMetadata> metadataByPath =
                new ConcurrentHashMap<>();
        return new GenerationPipeline.ModelLoader() {
            @Override
            public SameDiff load(String path) throws IOException {
                try {
                    Path loadPath = Path.of(path).toAbsolutePath().normalize();
                    if (!isDirectGgufDecoder(loadPath)) {
                        return SameDiff.load(loadPath.toFile(), false);
                    }
                    boolean isTargetModel = normalizedTarget != null && normalizedTarget.equals(loadPath);
                    boolean usePagedKv = isTargetModel && pagedKvAttention;
                    ConversionOptions base = ConversionOptions.forInference();
                    org.nd4j.linalg.api.buffer.DataType targetDtype = base.getTargetDataType();
                    if (base.isRuntimeQuantizedMatmul()
                            && !"fp16".equalsIgnoreCase(System.getProperty("kompile.gguf.workingDtype", "bf16"))) {
                        targetDtype = org.nd4j.linalg.api.buffer.DataType.BFLOAT16;
                    }
                    ConversionOptions options = ConversionOptions.builder()
                            .quantizationMode(base.getQuantizationMode())
                            .targetDataType(targetDtype)
                            .embeddingDataType(base.getEmbeddingDataType())
                            .preserveTokenizerInfo(base.isPreserveTokenizerInfo())
                            .useMemoryMapping(base.isUseMemoryMapping())
                            .pagedKvAttention(usePagedKv)
                            .pagedKvBlockSize(pagedKvBlockSize > 0 ? pagedKvBlockSize : 64)
                            .build();
                    GGMLModelImport.ImportedModel imported =
                            GGMLModelImport.importModelWithMetadata(
                                    loadPath.toFile(),
                                    options,
                                    Nd4j.getAffinityManager().getDeviceDescriptor(executionDevice));
                    if (isTargetModel && capturedMetadata != null) {
                        capturedMetadata.set(imported.getMetadata());
                    }
                    long modelBytes = 0L;
                    try {
                        modelBytes = Files.size(loadPath);
                    } catch (IOException ignored) {
                        // optional size metadata
                    }
                    metadataByPath.put(path, generationMetadata(
                            imported.getMetadata(), modelBytes));
                    return imported.getModel();
                } catch (Exception failure) {
                    throw new IOException("Failed to import GGUF decoder: " + path, failure);
                }
            }

            @Override
            public GenerationPipeline.ModelMetadata getModelMetadata(String path) {
                return metadataByPath.getOrDefault(
                        path, GenerationPipeline.ModelMetadata.empty());
            }
        };
    }

    static GenerationPipeline.ModelMetadata generationMetadata(
            GGMLMetadata.TokenizerInfo tokenizerInfo) {
        if (tokenizerInfo == null) {
            return GenerationPipeline.ModelMetadata.empty();
        }
        int eosTokenId = tokenizerInfo.getEosTokenId();
        int eotTokenId = tokenizerInfo.getEotTokenId();
        Set<Integer> stopTokenIds = new LinkedHashSet<>();
        if (eosTokenId >= 0) {
            stopTokenIds.add(eosTokenId);
        }
        if (eotTokenId >= 0) {
            stopTokenIds.add(eotTokenId);
        }
        return GenerationPipeline.ModelMetadata.of(
                tokenizerInfo.getBosTokenId(),
                eosTokenId,
                tokenizerInfo.getPadTokenId(),
                tokenizerInfo.getChatTemplate(),
                stopTokenIds.isEmpty() ? Set.of() : Set.copyOf(stopTokenIds),
                Set.of());
    }

    static GenerationPipeline.ModelMetadata generationMetadata(
            GGMLMetadata metadata, long modelBytes) {
        if (metadata == null) {
            return GenerationPipeline.ModelMetadata.empty();
        }
        GenerationPipeline.ModelMetadata base = generationMetadata(metadata.getTokenizerInfo());
        int headDim = metadata.getAttentionKeyLength() > 0
                ? metadata.getAttentionKeyLength()
                : (metadata.getAttentionValueLength() > 0
                        ? metadata.getAttentionValueLength()
                        : (metadata.getNumAttentionHeads() > 0 && metadata.getHiddenSize() > 0
                                ? metadata.getHiddenSize() / metadata.getNumAttentionHeads()
                                : 0));
        int attentionLayers = countAttentionLayers(metadata);
        return base.withGeometry(
                metadata.getContextLength(),
                metadata.getNumLayers(),
                attentionLayers,
                metadata.getHiddenSize(),
                metadata.getNumKVHeads(),
                headDim,
                modelBytes,
                0);
    }

    private static int countAttentionLayers(GGMLMetadata metadata) {
        if (metadata == null) {
            return 0;
        }
        List<Integer> kvPerLayer = metadata.getKvHeadsPerLayer();
        if (kvPerLayer != null && !kvPerLayer.isEmpty()) {
            int count = 0;
            for (Integer h : kvPerLayer) {
                if (h != null && h > 0) count++;
            }
            if (count > 0) return count;
        }
        List<String> layerTypes = metadata.getLayerTypes();
        if (layerTypes != null && !layerTypes.isEmpty()) {
            int count = 0;
            for (String t : layerTypes) {
                if (t != null && t.toLowerCase(java.util.Locale.ROOT).contains("full_attention")) {
                    count++;
                }
            }
            if (count > 0) return count;
        }
        if (metadata.getFullAttentionInterval() > 1 && metadata.getNumLayers() > 0) {
            return Math.max(1, metadata.getNumLayers() / metadata.getFullAttentionInterval());
        }
        return metadata.getNumLayers();
    }

    static int validateContinuationChunkTokens(int chunkTokens) {
        if (chunkTokens <= 0) {
            throw new IllegalArgumentException(
                    "continuationChunkTokens must be positive: " + chunkTokens);
        }
        return chunkTokens;
    }

    private InferenceBackend createInferenceBackend(
            String modelId,
            Path modelFile,
            Path tokenizerFile,
            Map<String, Object> opts,
            String tokenizerType,
            int maxNewTokens,
            int maxPrefillLength,
            String chatTemplate,
            String inputIdsName,
            String attentionMaskName,
            String logitsName,
            int executionDevice) throws Exception {
        SamplingConfig resolvedSampling = configuredSampling(
                opts, maxNewTokens,
                modelSamplingDefaults(modelId, modelFile, GenerationMode.NON_THINKING_TEXT));
        SamplingConfig thinkingSampling = configuredSampling(
                opts, maxNewTokens,
                modelSamplingDefaults(modelId, modelFile, GenerationMode.THINKING_TEXT));
        if (usesGenerationPipeline(tokenizerType, opts)) {
            this.loadingPhase = "Loading tokenizer (" + tokenizerFile.getFileName() + ")";
            Tokenizer tokenizer = Files.isDirectory(tokenizerFile)
                    ? HuggingFaceTokenizer.fromDirectory(tokenizerFile.toFile())
                    : HuggingFaceTokenizer.fromFile(tokenizerFile.toFile());
            try {
                String effectiveChatTemplate = resolveChatTemplate(tokenizer, chatTemplate, modelFile);
                SamplingConfig.SamplingConfigBuilder samplingBuilder =
                        resolvedSampling.toBuilder();
                int eosTokenId = resolveEosTokenId(tokenizer, opts);
                if (eosTokenId >= 0) {
                    samplingBuilder.eosTokenId(eosTokenId);
                }
                int padTokenId = resolvePadTokenId(tokenizer, opts);
                if (padTokenId >= 0) {
                    samplingBuilder.padTokenId(padTokenId);
                }
                boolean continuationEnabled = booleanOpt(
                        opts, "continuationEnabled", isDirectGgufDecoder(modelFile));
                int continuationChunkTokens = validateContinuationChunkTokens(
                        intOpt(opts, "continuationChunkTokens",
                                CONTINUATION_CHUNK_TOKENS_DEFAULT));
                KvCacheStrategy kvCacheStrategy = kvCacheStrategyOpt(opts);
                QuantizedPagedKVCache.QuantFormat singleStreamActiveKvQuant = parseKvCacheQuantFormat(
                        stringOpt(opts, "activeKvQuantFormat",
                                System.getProperty("kompile.local.serving.activeKvQuantFormat", "")));
                int kvQuantFormatCode = mapActiveKvQuantFormatCode(singleStreamActiveKvQuant);
                boolean autoPromotedQuantized = kvQuantFormatCode > 0 && kvCacheStrategy == KvCacheStrategy.STATIC;
                if (autoPromotedQuantized) {
                    kvCacheStrategy = KvCacheStrategy.QUANTIZED;
                }
                PrefixCacheOptions prefixCache = autoPromotedQuantized
                        ? new PrefixCacheOptions(false, 0L, 0, false, null,
                                DEFAULT_PREFIX_CACHE_DISK_MAX_BYTES, DEFAULT_PREFIX_CACHE_DISK_MIN_TOKENS)
                        : prefixCacheOptions(opts, kvCacheStrategy);
                int maxKvCacheLength = intOpt(opts, "maxKvCacheLength", 0);
                int prefillChunkSize = intOpt(opts, "prefillChunkSize", 0);
                boolean autoSizeRuntimeEnvelope = booleanOpt(
                        opts, "autoSizeRuntimeEnvelope", false);
                boolean failClosedMemoryAdmission = booleanOpt(
                        opts, "failClosedMemoryAdmission", false);
                int decodePipelineDepth = Math.max(1, intOpt(opts, "decodePipelineDepth", 1));
                boolean explicitMaxStreams = opts != null && opts.get("maxStreams") != null;
                int defaultAutoMaxStreams = Math.max(1, Integer.getInteger("kompile.local.serving.maxStreams", 4));
                int maxStreams = Math.max(1, intOpt(opts, "maxStreams", defaultAutoMaxStreams));
                int pagedKvBlockSize = Math.max(0, intOpt(opts, "pagedKvBlockSize", 0));
                boolean pagedKvAttention = booleanOpt(
                        opts, "pagedKvAttention",
                        maxStreams > 1 || kvCacheStrategy == KvCacheStrategy.PAGED);
                AtomicReference<GGMLMetadata> capturedGgmlMetadata = new AtomicReference<>();
                int declaredContextHint = LocalModelMetadata.readContextLength(modelFile);
                long fileBytesHint = 0L;
                try {
                    if (Files.isRegularFile(modelFile)) {
                        fileBytesHint = Files.size(modelFile);
                    }
                } catch (IOException ignored) {
                    // best effort
                }
                String rawSpeculativeDrafter = stringOpt(opts, "speculativeDrafter",
                        System.getProperty("kompile.local.serving.speculativeDrafter", ""));
                boolean enableNgramSpeculationOpt = booleanOpt(opts, "enableNgramSpeculation",
                        Boolean.getBoolean("kompile.local.serving.speculativeNgram"));
                String rawDraftModelPath = stringOpt(opts, "draftModelPath",
                        System.getProperty("kompile.local.serving.draftModelPath", ""));
                String rawMtpHeadPath = stringOpt(opts, "mtpHeadPath",
                        System.getProperty("kompile.local.serving.mtpHeadPath", ""));
                String rawDecodeStrategy = stringOpt(opts, "decodeStrategy",
                        System.getProperty("kompile.local.serving.decodeStrategy", ""));
                SamplingConfig.DecodeStrategy explicitDecodeStrategy = parseDecodeStrategy(rawDecodeStrategy);
                if (explicitDecodeStrategy != null) {
                    samplingBuilder.decodeStrategy(explicitDecodeStrategy);
                }
                int defaultMaxSpecK = defaultMaxSpeculativeTokens(modelId, modelFile);
                int maxSpeculativeTokens = Math.max(0, intOpt(opts, "maxSpeculativeTokens",
                        Integer.getInteger("kompile.local.serving.maxSpeculativeTokens", defaultMaxSpecK)));
                boolean speculationExplicitlyDisabled = "NONE".equalsIgnoreCase(rawSpeculativeDrafter.trim())
                        || "OFF".equalsIgnoreCase(rawSpeculativeDrafter.trim());
                Path resolvedDraftFile = (!speculationExplicitlyDisabled && !rawDraftModelPath.isBlank())
                        ? resolveDraftModelFile(rawDraftModelPath) : null;
                Path resolvedMtpHeadPath = (!speculationExplicitlyDisabled && !rawMtpHeadPath.isBlank())
                        ? resolveMtpHeadPath(rawMtpHeadPath) : null;
                SpeculativeDrafter speculativeDrafter;
                if (speculationExplicitlyDisabled) {
                    maxSpeculativeTokens = 0;
                    speculativeDrafter = SpeculativeDrafter.MTP_AUTO;
                } else if (resolvedDraftFile != null) {
                    if (rawSpeculativeDrafter.isBlank() || "MTP_AUTO".equalsIgnoreCase(rawSpeculativeDrafter.trim())) {
                        speculativeDrafter = SpeculativeDrafter.DRAFT;
                    } else {
                        speculativeDrafter = parseSpeculativeDrafter(rawSpeculativeDrafter);
                    }
                    if (maxSpeculativeTokens <= 0) {
                        maxSpeculativeTokens = defaultMaxSpecK;
                    }
                } else if (resolvedMtpHeadPath != null) {
                    speculativeDrafter = rawSpeculativeDrafter.isBlank()
                            ? SpeculativeDrafter.MTP_AUTO
                            : parseSpeculativeDrafter(rawSpeculativeDrafter);
                    if (maxSpeculativeTokens <= 0) {
                        maxSpeculativeTokens = defaultMaxSpecK;
                    }
                } else if (rawSpeculativeDrafter.isBlank() && enableNgramSpeculationOpt) {
                    speculativeDrafter = SpeculativeDrafter.AUTO;
                    if (maxSpeculativeTokens <= 0) {
                        maxSpeculativeTokens = defaultMaxSpecK;
                    }
                } else {
                    speculativeDrafter = parseSpeculativeDrafter(rawSpeculativeDrafter);
                }
                boolean draftSpeculationRequested = resolvedDraftFile != null
                        && maxSpeculativeTokens > 0
                        && (speculativeDrafter == SpeculativeDrafter.DRAFT
                        || speculativeDrafter == SpeculativeDrafter.AUTO);
                boolean mtpHeadSpeculationRequested = resolvedMtpHeadPath != null
                        && maxSpeculativeTokens > 0
                        && speculativeDrafter != SpeculativeDrafter.DRAFT
                        && speculativeDrafter != SpeculativeDrafter.NGRAM;
                boolean targetPagedKvAttention = pagedKvAttention
                        && !((draftSpeculationRequested || mtpHeadSpeculationRequested) && !explicitMaxStreams);
                GenerationPipelineConfig.GenerationPipelineConfigBuilder pipelineConfigBuilder =
                        GenerationPipelineConfig.builder()
                                .decoderPath(modelFile.toString())
                                .tokenizer(tokenizer)
                                .samplingConfig(samplingBuilder.build())
                                .additionalStopTokenIds(additionalStopTokenIdsOpt(opts))
                                .maxNewTokens(maxNewTokens)
                                .maxPrefillLength(maxPrefillLength)
                                .maxKvCacheLength(maxKvCacheLength)
                                .prefillChunkSize(prefillChunkSize)
                                .autoSizeRuntimeEnvelope(autoSizeRuntimeEnvelope)
                                .failClosedMemoryAdmission(failClosedMemoryAdmission)
                                .decodePipelineDepth(decodePipelineDepth)
                                .maxSpeculativeTokens(maxSpeculativeTokens)
                                .speculativeDrafter(speculativeDrafter)
                                .kvCacheStrategy(kvCacheStrategy)
                                .kvQuantFormat(kvQuantFormatCode)
                                .prefixCacheEnabled(prefixCache.enabled())
                                .prefixCacheMaxBytes(prefixCache.maxBytes())
                                .prefixCacheBlockSize(prefixCache.blockSize())
                                .prefixCacheDiskEnabled(prefixCache.diskEnabled())
                                .prefixCacheDiskDir(prefixCache.diskDir())
                                .prefixCacheDiskMaxBytes(prefixCache.diskMaxBytes())
                                .prefixCacheDiskMinTokens(prefixCache.diskMinTokens())
                                .prefixCacheModelFingerprint(buildPrefixCacheModelFingerprint(modelId, modelFile))
                                .graphOptimizerEnabled(booleanOpt(opts, "graphOptimizerEnabled", true))
                                .dspEnabled(booleanOpt(opts, "dspEnabled", true))
                                .prefillLastPositionLogitsEnabled(prefillLastPositionLogitsEnabled(opts))
                                .modelLoader(directGgufModelLoader(
                                        modelFile, resolvedDraftFile, executionDevice, targetPagedKvAttention,
                                        pagedKvBlockSize, capturedGgmlMetadata))
                                .chatTemplate(effectiveChatTemplate)
                                .toolDefinitionFormat(toolDefinitionFormatOpt(opts))
                                .toolCallFormat(toolCallFormatOpt(opts));
                if (draftSpeculationRequested) {
                    pipelineConfigBuilder.draftModelPath(resolvedDraftFile.toString());
                    logger.info("Configured draft speculative decoder for '{}': draftPath={}, drafter={}, K={}",
                            modelId, resolvedDraftFile, speculativeDrafter, maxSpeculativeTokens);
                }
                if (mtpHeadSpeculationRequested) {
                    pipelineConfigBuilder.mtpHeadPath(resolvedMtpHeadPath.toString());
                    logger.info("Configured external MTP/EAGLE predictor head for '{}': mtpHeadPath={}, drafter={}, K={}",
                            modelId, resolvedMtpHeadPath, speculativeDrafter, maxSpeculativeTokens);
                }
                if (declaredContextHint > 0 || fileBytesHint > 0) {
                    pipelineConfigBuilder.modelMetadata(
                            GenerationPipeline.ModelMetadata.empty().withGeometry(
                                    declaredContextHint, 0, 0, 0L, 0, 0, fileBytesHint, 0));
                }
                GenerationPipelineConfig pipelineConfig = pipelineConfigBuilder.build();
                String sizeLabel = formatModelFileSize(fileBytesHint);
                this.loadingPhase = isDirectGgufDecoder(modelFile)
                        ? "Importing GGUF weights from disk: " + modelFile.getFileName() + sizeLabel
                        : "Loading model weights from disk: " + modelFile.getFileName() + sizeLabel;
                GenerationPipeline pipeline = GenerationPipeline.create(pipelineConfig);
                this.loadingPhase = "Configuring inference runtime and KV cache envelope";
                GenerationRuntimeBudget.RuntimeEnvelope resolvedEnvelope = pipeline.getRuntimeEnvelope();
                int effectiveMaxPrefill = pipeline.getEffectiveMaxPrefillLength();
                int effectiveMaxKv = pipeline.getEffectiveMaxKvCacheLength();
                int effectivePrefillChunk = pipeline.getEffectivePrefillChunkSize();
                logger.info(
                        "Loaded model '{}' with GenerationPipeline "
                                + "(KV={}, DSP={}, maxNewTokens={}, chatTemplate={}, "
                                + "toolDefinitionFormat={}, toolCallFormat={}, "
                                + "doSample={}, temperature={}, topK={}, topP={}, "
                                + "repetitionPenalty={}, seed={}, eosTokenId={}, "
                                + "maxOutputBlockTokens={}, structuredOutputTokenReserve={}, "
                                + "continuation={}, continuationChunkTokens={}, prefixCache={}, "
                                + "prefixCacheMaxBytes={}, prefixCacheBlockSize={})",
                        modelId, pipelineConfig.getKvCacheStrategy(),
                        pipelineConfig.isDspEnabled(), maxNewTokens,
                        effectiveChatTemplate == null ? "none" : "configured",
                        pipelineConfig.getToolDefinitionFormat(),
                        pipelineConfig.getToolCallFormat(),
                        pipelineConfig.getSamplingConfig().isDoSample(),
                        pipelineConfig.getSamplingConfig().getTemperature(),
                        pipelineConfig.getSamplingConfig().getTopK(),
                        pipelineConfig.getSamplingConfig().getTopP(),
                        pipelineConfig.getSamplingConfig().getRepetitionPenalty(),
                        pipelineConfig.getSamplingConfig().getSeed(),
                        eosTokenId,
                        pipelineConfig.getSamplingConfig().getMaxOutputBlockTokens(),
                        pipelineConfig.getSamplingConfig().getStructuredOutputTokenReserve(),
                        continuationEnabled, continuationChunkTokens,
                        prefixCache.enabled(), prefixCache.maxBytes(), prefixCache.blockSize());
                logger.info(
                        "Thinking-mode sampling for '{}': doSample={}, temperature={}, topK={}, topP={}, "
                                + "presencePenalty={}, repetitionPenalty={}",
                        modelId, thinkingSampling.isDoSample(), thinkingSampling.getTemperature(),
                        thinkingSampling.getTopK(), thinkingSampling.getTopP(),
                        thinkingSampling.getPresencePenalty(), thinkingSampling.getRepetitionPenalty());
                // Plan-reuse posture: make the per-call rebuild cost explicit at load time.
                // maxPrefillLength=0 selects the variable-shape path — every generation with a
                // different prompt length tears down and rebuilds/warms the DSP prefill+decode
                // plans. maxPrefillLength>0 selects the fixed-buffer path: one prefill plan and
                // one decode plan, frozen at the configured length and reused in place (LRU-of-one
                // in cachedFixedBufferState). Multi-call harnesses and serving loops almost always
                // want the latter.
                if (effectiveMaxPrefill > 0) {
                    logger.info("Plan reuse for '{}': {}FIXED-BUFFER path active (maxPrefillLength={}, "
                                    + "maxKvLen={}, prefillChunkSize={}, envelope={})",
                            modelId,
                            effectivePrefillChunk > 0 ? "CHUNKED " : "",
                            effectiveMaxPrefill,
                            effectiveMaxKv,
                            effectivePrefillChunk,
                            resolvedEnvelope != null ? resolvedEnvelope.getSummary() : "n/a");
                } else {
                    logger.warn("Plan reuse for '{}': DISABLED (maxPrefillLength=0) — every call with a "
                                    + "different prompt length tears down and rebuilds/re-warms the DSP "
                                    + "prefill+decode plans (seconds of overhead per call). If this model "
                                    + "serves more than one generation per load, set maxPrefillLength to "
                                    + "the longest expected prompt length to freeze and reuse the plans.",
                            modelId);
                }
                if (!prefixCache.enabled()) {
                    logger.info("Prefix cache for '{}': DISABLED — repeated/extended prompts (e.g. "
                                    + "multi-round tool loops) will re-prefill from scratch each call",
                            modelId);
                }
                ContinuousBatchDriver continuousBatchDriver = null;
                if (maxStreams > 1) {
                    int batchContextLen = effectiveMaxKv > 0
                            ? effectiveMaxKv
                            : (declaredContextHint > 0 ? Math.min(declaredContextHint, 8192) : 4096);
                    int batchBlockSize = pagedKvBlockSize > 0
                            ? pagedKvBlockSize
                            : (prefixCache.blockSize() > 0 ? prefixCache.blockSize() : 64);
                    int batchPrefillChunk = effectivePrefillChunk > 0 ? effectivePrefillChunk : 512;
                    int maxQueueDepth = Math.max(0, intOpt(opts, "maxQueueDepth",
                            Integer.getInteger("kompile.local.serving.maxQueueDepth", 0)));
                    boolean enableNgramSpeculation = enableNgramSpeculationOpt
                            || (maxSpeculativeTokens > 0
                            && (speculativeDrafter == SpeculativeDrafter.NGRAM
                            || speculativeDrafter == SpeculativeDrafter.AUTO));
                    int speculativeNgramSize = Math.max(1, intOpt(opts, "speculativeNgramSize", 3));
                    int speculativeDraftTokens = Math.max(1, intOpt(opts, "speculativeDraftTokens",
                            maxSpeculativeTokens > 0 ? maxSpeculativeTokens : 4));
                    boolean enableKvPreemption = booleanOpt(opts, "enableKvPreemption", true);
                    boolean enableKvHostSwap = booleanOpt(opts, "enableKvHostSwap", true);
                    boolean enablePersistentPrefixCache = booleanOpt(opts, "enablePersistentPrefixCache", true);
                    boolean enableAsyncDetokenization = booleanOpt(opts, "enableAsyncDetokenization", true);
                    QuantizedPagedKVCache.QuantFormat kvCacheQuantFormat = parseKvCacheQuantFormat(
                            stringOpt(opts, "kvCacheQuantFormat",
                                    System.getProperty("kompile.local.serving.kvCacheQuantFormat", "")));
                    QuantizedPagedKVCache.QuantFormat activeKvQuantFormat = parseKvCacheQuantFormat(
                            stringOpt(opts, "activeKvQuantFormat",
                                    System.getProperty("kompile.local.serving.activeKvQuantFormat", "")));
                    boolean prefixSharingRequested = booleanOpt(opts, "prefixCacheEnabled", false);
                    ContinuousBatchConfig batchConfig = ContinuousBatchConfig.builder()
                            .maxStreams(maxStreams)
                            .maxContextLength(batchContextLen)
                            .blockSize(batchBlockSize)
                            .prefillChunkSize(batchPrefillChunk)
                            .maxQueueDepth(maxQueueDepth)
                            .decodePipelineDepth(decodePipelineDepth)
                            .enablePrefixSharing(prefixCache.enabled() || prefixSharingRequested
                                    || enablePersistentPrefixCache || kvCacheStrategy == KvCacheStrategy.PAGED)
                            .enablePersistentPrefixCache(enablePersistentPrefixCache)
                            .kvCacheQuantFormat(kvCacheQuantFormat)
                            .activeKvQuantFormat(activeKvQuantFormat)
                            .enableAsyncDetokenization(enableAsyncDetokenization)
                            .enableKvPreemption(enableKvPreemption)
                            .enableKvHostSwap(enableKvHostSwap)
                            .enableNgramSpeculation(enableNgramSpeculation)
                            .speculativeNgramSize(speculativeNgramSize)
                            .speculativeDraftTokens(speculativeDraftTokens)
                            .failClosedMemoryAdmission(failClosedMemoryAdmission || !explicitMaxStreams)
                            .build();
                    boolean enableRuntimeLoraHooks = booleanOpt(opts, "enableRuntimeLoraHooks",
                            Boolean.getBoolean("kompile.local.serving.enableRuntimeLoraHooks"));
                    boolean singleStreamSpeculationPreferred = !explicitMaxStreams
                            && (pipeline.hasDraftDecoder()
                            || (pipeline.hasBundledMtpPredictor()
                                    && maxSpeculativeTokens > 0
                                    && speculativeDrafter != SpeculativeDrafter.NGRAM));
                    try {
                        ContinuousBatchEngine batchEngine = (targetPagedKvAttention && !singleStreamSpeculationPreferred)
                                ? ContinuousBatchDriver.tryCreatePagedEngine(
                                        pipeline, capturedGgmlMetadata.get(), batchConfig, batchBlockSize,
                                        enableRuntimeLoraHooks)
                                : null;
                        if (singleStreamSpeculationPreferred) {
                            logger.info("Auto-enabled continuous batching skipped for '{}': active speculative drafter {} "
                                            + "runs on single-stream native speculative loop (K={})",
                                    modelId, pipeline.getActiveSpeculativeDrafterName(), maxSpeculativeTokens);
                        } else if (batchEngine == null && pipeline.supportsHybridContinuousBatching()) {
                            batchEngine = pipeline.createHybridContinuousBatchEngine(batchConfig);
                            logger.info("Using HybridStatefulStepBackend continuous batching for '{}' (maxStreams={}, maxContext={})",
                                    modelId, maxStreams, batchContextLen);
                        } else if (batchEngine == null && explicitMaxStreams) {
                            batchEngine = pipeline.createUniversalContinuousBatchEngine(batchConfig);
                        } else if (batchEngine == null) {
                            logger.info("Auto-enabled continuous batching (maxStreams={}) skipped for '{}': "
                                            + "model has no native paged-decode or hybrid stateful graph — using fair single-stream serving",
                                    maxStreams, modelId);
                        }
                        if (batchEngine != null) {
                            continuousBatchDriver = new ContinuousBatchDriver(
                                    batchEngine,
                                    tokenizer,
                                    () -> restoreModelExecutionDevice("continuous-batch-tick", false),
                                    SameDiffLanguageModelImpl::trimGpuMemoryPoolsAfterOperation,
                                    "kompile-continuous-batch-" + modelId);
                            logger.info("Continuous batching ENABLED for '{}': maxStreams={}, maxContext={}, "
                                            + "blockSize={}, prefillChunk={}, maxQueueDepth={}, prefixSharing={}, "
                                            + "persistentPrefix={}, ngramSpeculation={}, decodePipelineDepth={}",
                                    modelId, maxStreams, batchContextLen, batchBlockSize, batchPrefillChunk,
                                    maxQueueDepth, batchConfig.isEnablePrefixSharing(), enablePersistentPrefixCache,
                                    enableNgramSpeculation, decodePipelineDepth);
                        }
                    } catch (RuntimeException batchInitError) {
                        if (explicitMaxStreams) {
                            throw batchInitError;
                        }
                        trimGpuMemoryPoolsAfterOperation();
                        logger.warn("Auto-enabled continuous batching (maxStreams={}) unavailable for '{}': {} — "
                                + "falling back to fair single-stream serving",
                                maxStreams, modelId, batchInitError.getMessage());
                        continuousBatchDriver = null;
                    }
                }
                return new GenerationPipelineBackend(
                        pipeline, tokenizer, effectiveChatTemplate, maxNewTokens,
                        continuationEnabled, continuationChunkTokens, thinkingSampling,
                        toolDefinitionFormatOpt(opts), continuousBatchDriver, decodePipelineDepth);
            } catch (Exception e) {
                try {
                    tokenizer.close();
                } catch (Exception closeException) {
                    e.addSuppressed(closeException);
                }
                throw e;
            }
        }

        logger.warn(
                "Tokenizer type '{}' is not supported by GenerationPipeline; "
                        + "using the legacy SameDiff runner for model '{}'",
                tokenizerType, modelId);
        LLMStepConfig.LLMStepConfigBuilder builder = LLMStepConfig.builder()
                .name("samediff-llm-" + modelId)
                .type("SAMEDIFF_LANGUAGE_MODEL")
                .runnerClassName(SameDiffLanguageModelStepRunner.class.getName())
                .modelUri(modelFile.toUri().toString())
                .tokenizerUri(tokenizerFile.toUri().toString())
                .tokenizerType(tokenizerType)
                .promptInputName("prompt")
                .responseOutputName("llm_response")
                .conversationContextName("llm_conversation_context")
                .toolChoice(LLMStepConfig.ToolChoiceMode.NONE)
                .generationParameterEntry("maxNewTokens", maxNewTokens)
                .generationParameterEntry("temperature", (float) resolvedSampling.getTemperature())
                .generationParameterEntry("topK", resolvedSampling.getTopK())
                .generationParameterEntry("topP", (float) resolvedSampling.getTopP())
                .generationParameterEntry("doSample", resolvedSampling.isDoSample())
                .generationParameterEntry(
                        "repetitionPenalty", (float) resolvedSampling.getRepetitionPenalty())
                .generationParameterEntry("maxPrefillLength", maxPrefillLength)
                .generationParameterEntry("dspEnabled", booleanOpt(opts, "dspEnabled", true))
                .generationParameterEntry("inputIdsPlaceholderName", inputIdsName)
                .generationParameterEntry("attentionMaskPlaceholderName", attentionMaskName)
                .generationParameterEntry("logitsOutputName", logitsName);
        if (resolvedSampling.getSeed() != null) {
            builder.generationParameterEntry("seed", resolvedSampling.getSeed());
        }
        if (chatTemplate != null) {
            builder.generationParameterEntry("chatTemplate", chatTemplate);
        }
        for (String tokenKey : new String[]{
                "padTokenId", "eosTokenId", "bosTokenId", "unkTokenId",
                "clsTokenId", "sepTokenId", "maskTokenId"}) {
            if (opts.containsKey(tokenKey) && opts.get(tokenKey) != null) {
                builder.tokenizerConfigEntry(tokenKey, String.valueOf(opts.get(tokenKey)));
            }
        }

        LLMStepConfig config = builder.build();
        SameDiffLanguageModelStepRunner runner = new SameDiffLanguageModelStepRunner();
        Context initContext = new DefaultContext(
                Data.empty(), "init-" + modelId, "ctx-llm-init-" + modelId,
                null, this.metrics, this.profiler);
        try {
            runner.init(config, initContext);
            return new LegacyRunnerBackend(runner, config, this.metrics, this.profiler);
        } catch (Exception e) {
            try {
                runner.close();
            } catch (Exception closeException) {
                e.addSuppressed(closeException);
            }
            throw e;
        }
    }

    static boolean usesGenerationPipeline(String tokenizerType) {
        return usesGenerationPipeline(tokenizerType, Map.of());
    }

    static boolean usesGenerationPipeline(String tokenizerType, Map<String, Object> opts) {
        if (booleanOpt(opts, "legacyGeneration", false)) {
            return false;
        }
        String normalized = tokenizerType == null
                ? "huggingface"
                : tokenizerType.trim().toLowerCase(java.util.Locale.ROOT);
        return normalized.equals("huggingface")
                || normalized.equals("hf")
                || normalized.equals("bpe");
    }

    /**
     * Resolves the template that frames every prompt, most specific source first.
     *
     * <p>Order matters, because a model served with no template is fed its prompt verbatim — no
     * turn markers, no generation prompt — and answers as a base completion model: on an
     * instruction that ends in a directive the likeliest continuation is the end of the document,
     * so it emits end-of-sequence and says nothing. Serving a model with the <em>wrong</em>
     * template is subtler and worse: it answers, plausibly, in a frame its training never used.
     *
     * <ol>
     *   <li>the configured template — an explicit operator choice outranks anything inferred;</li>
     *   <li>the tokenizer's own, from {@code tokenizer_config.json} beside {@code tokenizer.json};
     *   </li>
     *   <li>{@code chat_template.jinja} beside the model — the Hugging Face convention staging
     *       downloads for modern models. Staging persists this file even when it does not carry a
     *       {@code tokenizer_config.json}, so it is the model's real template on disk.</li>
     *   <li>the GGUF the graph was converted from, which declares {@code tokenizer.chat_template}
     *       in its metadata. A model staged before staging carried that file forward has this and
     *       nothing else, and it is the model's real template.</li>
     * </ol>
     * No marker-based template is invented when model metadata is absent.
     */
    static String resolveChatTemplate(Tokenizer tokenizer, String configuredTemplate, Path modelFile) {
        if (configuredTemplate != null && !configuredTemplate.isBlank()) {
            return configuredTemplate;
        }

        try {
            String tokenizerTemplate = tokenizer.getChatTemplate();
            if (tokenizerTemplate != null && !tokenizerTemplate.isBlank()) {
                return tokenizerTemplate;
            }
        } catch (RuntimeException e) {
            logger.debug("Tokenizer chat-template metadata was unavailable: {}", e.getMessage());
        }

        String jinjaTemplate = chatTemplateFromJinja(modelFile);
        if (jinjaTemplate != null) {
            logger.info(
                    "Tokenizer metadata omits a chat template; using the chat_template.jinja "
                            + "staged beside '{}' ({} chars)", modelFile, jinjaTemplate.length());
            return jinjaTemplate;
        }

        String ggufTemplate = chatTemplateFromGguf(modelFile);
        if (ggufTemplate != null) {
            logger.info(
                    "Tokenizer metadata omits a chat template; using the one declared by the "
                            + "source GGUF beside '{}' ({} chars)", modelFile, ggufTemplate.length());
            return ggufTemplate;
        }

        return null;
    }

    /**
     * The chat template staged by Hugging Face convention as {@code chat_template.jinja} beside
     * the model, or null if there is no such file. Staging downloads it even when the model ships
     * no {@code tokenizer_config.json}, so it is the model's real template on disk.
     */
    static String chatTemplateFromJinja(Path modelFile) {
        Path parent = modelFile == null ? null : modelFile.toAbsolutePath().getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return null;
        }
        Path jinja = parent.resolve("chat_template.jinja");
        if (!Files.isRegularFile(jinja)) {
            return null;
        }
        try {
            String template = Files.readString(jinja);
            return template.isBlank() ? null : template;
        } catch (IOException e) {
            logger.debug("Could not read a chat template from '{}': {}", jinja, e.getMessage());
            return null;
        }
    }

    /**
     * The chat template declared by the GGUF the staged graph was converted from, or null if there
     * is no GGUF beside the model or it declares none.
     */
    static String chatTemplateFromGguf(Path modelFile) {
        if (modelFile == null) {
            return null;
        }
        Path gguf = ggufBeside(modelFile);
        if (gguf == null) {
            return null;
        }
        try (GGUFReader reader = new GGUFReader(gguf.toFile())) {
            String template = reader.getHeader().getChatTemplate();
            return template == null || template.isBlank() ? null : template;
        } catch (Exception e) {
            logger.debug("Could not read a chat template from '{}': {}", gguf, e.getMessage());
            return null;
        }
    }

    private static Path ggufBeside(Path modelFile) {
        if (modelFile.getFileName().toString()
                .toLowerCase(java.util.Locale.ROOT).endsWith(".gguf")) {
            return Files.isRegularFile(modelFile) ? modelFile : null;
        }
        Path parent = modelFile.toAbsolutePath().getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return null;
        }
        try (java.util.stream.Stream<Path> entries = Files.list(parent)) {
            return entries.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString()
                            .toLowerCase(java.util.Locale.ROOT).endsWith(".gguf"))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            logger.debug("Could not list '{}' for a source GGUF: {}", parent, e.getMessage());
            return null;
        }
    }

    static int resolveEosTokenId(
            Tokenizer tokenizer,
            Map<String, Object> opts) {
        if (opts.containsKey("eosTokenId")) {
            return intOpt(opts, "eosTokenId", -1);
        }

        try {
            return tokenizer.getEosTokenId();
        } catch (RuntimeException e) {
            logger.debug("Tokenizer EOS metadata was unavailable: {}", e.getMessage());
            return -1;
        }
    }

    static int resolvePadTokenId(Tokenizer tokenizer, Map<String, Object> opts) {
        if (opts.containsKey("padTokenId")) {
            return intOpt(opts, "padTokenId", -1);
        }
        try {
            return tokenizer.getPadTokenId();
        } catch (RuntimeException e) {
            logger.debug("Tokenizer PAD metadata was unavailable: {}", e.getMessage());
            return -1;
        }
    }

    static SamplingConfig configuredSampling(
            Map<String, Object> opts,
            int maxNewTokens,
            SamplingConfig defaults) {
        double temperature = doubleOpt(opts, "temperature", defaults.getTemperature());
        int topK = intOpt(opts, "topK", defaults.getTopK());
        double topP = doubleOpt(opts, "topP", defaults.getTopP());
        boolean doSample;
        if (opts.containsKey("doSample")) {
            doSample = booleanOpt(opts, "doSample", defaults.isDoSample()) && temperature > 0.0d;
        } else if (opts.containsKey("temperature") || opts.containsKey("topK")) {
            doSample = temperature > 0.0d && topK != 1;
        } else {
            doSample = defaults.isDoSample();
        }
        SamplingConfig base = doSample
                ? SamplingConfig.sample(temperature, topK, topP)
                : SamplingConfig.greedy();
        SamplingConfig.SamplingConfigBuilder builder = base.toBuilder()
                .temperature(temperature)
                .topK(topK)
                .topP(topP)
                .minP(doubleOpt(opts, "minP", defaults.getMinP()))
                .doSample(doSample)
                .maxNewTokens(maxNewTokens)
                .maxOutputBlockTokens(intOpt(
                        opts, "maxOutputBlockTokens", defaults.getMaxOutputBlockTokens()))
                .structuredOutputTokenReserve(intOpt(
                        opts, "structuredOutputTokenReserve",
                        defaults.getStructuredOutputTokenReserve()))
                .repetitionPenalty(doubleOpt(
                        opts, "repetitionPenalty", defaults.getRepetitionPenalty()))
                .frequencyPenalty(doubleOpt(
                        opts, "frequencyPenalty", defaults.getFrequencyPenalty()))
                .presencePenalty(doubleOpt(
                        opts, "presencePenalty", defaults.getPresencePenalty()));
        Long seed = nullableLongOpt(opts, "seed");
        if (seed != null) {
            builder.seed(seed);
        }
        return builder.build();
    }

    static SamplingConfig modelSamplingDefaults(String modelId, Path modelFile) {
        return modelSamplingDefaults(modelId, modelFile, GenerationMode.NON_THINKING_TEXT);
    }

    static SamplingConfig modelSamplingDefaults(
            String modelId,
            Path modelFile,
            GenerationMode mode) {
        String architecture = null;
        String artifactName = null;
        Path gguf = modelFile == null ? null : ggufBeside(modelFile);
        if (gguf != null) {
            artifactName = gguf.getFileName().toString();
            try (GGUFReader reader = new GGUFReader(gguf.toFile())) {
                architecture = reader.getHeader().getArchitecture();
                String declaredName = reader.getHeader().getModelName();
                if (declaredName != null && !declaredName.isBlank()) {
                    artifactName = artifactName + " " + declaredName;
                }
            } catch (Exception e) {
                logger.debug("Could not read model-family metadata from '{}': {}", gguf, e.getMessage());
            }
        }
        return modelSamplingDefaults(modelId, architecture, artifactName, mode);
    }

    static SamplingConfig modelSamplingDefaults(
            String modelId,
            String architecture,
            String artifactName) {
        return modelSamplingDefaults(
                modelId, architecture, artifactName, GenerationMode.NON_THINKING_TEXT);
    }

    static SamplingConfig modelSamplingDefaults(
            String modelId,
            String architecture,
            String artifactName,
            GenerationMode mode) {
        String identity = String.join(" ",
                modelId == null ? "" : modelId,
                artifactName == null ? "" : artifactName);
        String normalizedArchitecture = architecture == null ? "" : architecture.trim();
        Optional<ModelFamily> family = Arrays.stream(ModelFamily.values())
                .filter(candidate -> candidate.getFamilyId().equalsIgnoreCase(normalizedArchitecture))
                .findFirst();
        if (family.isEmpty() && !identity.isBlank()) {
            String normalizedIdentity = identity.toLowerCase(java.util.Locale.ROOT)
                    .replaceAll("[^a-z0-9]", "");
            family = Arrays.stream(ModelFamily.values())
                    .filter(candidate -> normalizedIdentity.contains(
                            candidate.getFamilyId().toLowerCase(java.util.Locale.ROOT)
                                    .replaceAll("[^a-z0-9]", "")))
                    .findFirst();
        }
        return family
                .flatMap(candidate -> ModelSamplingDefaults.forModel(candidate, identity, mode))
                .orElseGet(() -> SamplingConfig.sample(0.7d, 0, 1.0d));
    }

    static Set<Integer> additionalStopTokenIdsOpt(Map<String, Object> opts) {
        Object configured = opts.get("additionalStopTokenIds");
        if (configured == null) {
            return Set.of();
        }
        if (!(configured instanceof Iterable<?> values)) {
            throw new IllegalArgumentException(
                    "additionalStopTokenIds must be an iterable of non-negative integers");
        }

        Set<Integer> tokenIds = new LinkedHashSet<>();
        for (Object value : values) {
            if (!(value instanceof Number number)) {
                throw new IllegalArgumentException(
                        "additionalStopTokenIds contains a non-numeric value: " + value);
            }
            int tokenId = number.intValue();
            if (tokenId < 0 || number.doubleValue() != tokenId) {
                throw new IllegalArgumentException(
                        "additionalStopTokenIds contains an invalid token ID: " + value);
            }
            tokenIds.add(tokenId);
        }
        return Set.copyOf(tokenIds);
    }

    static ChatTemplate.ToolDefinitionFormat toolDefinitionFormatOpt(
            Map<String, Object> opts) {
        String configured = stringOpt(opts, "toolDefinitionFormat", "STANDARD");
        String normalized = configured.trim()
                .replace('-', '_')
                .toUpperCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "STANDARD", "OPENAI", "OPENAI_FUNCTION" ->
                    ChatTemplate.ToolDefinitionFormat.STANDARD;
            case "FLAT", "FLAT_FUNCTION" ->
                    ChatTemplate.ToolDefinitionFormat.FLAT;
            default -> throw new IllegalArgumentException(
                    "Unsupported toolDefinitionFormat '" + configured
                            + "'. Expected STANDARD or FLAT");
        };
    }

    static ChatTemplate.ToolCallFormat toolCallFormatOpt(Map<String, Object> opts) {
        String configured = stringOpt(opts, "toolCallFormat", "MODEL");
        String normalized = configured.trim()
                .replace('-', '_')
                .toUpperCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "MODEL", "AUTO" -> null;
            case "NATIVE", "MODEL_NATIVE" ->
                    ChatTemplate.ToolCallFormat.NATIVE;
            case "XML" ->
                    ChatTemplate.ToolCallFormat.XML;
            case "GEMMA" ->
                    ChatTemplate.ToolCallFormat.GEMMA;
            case "ATEM", "MUSE", "MUSE_GLIMMER" ->
                    ChatTemplate.ToolCallFormat.ATEM;
            case "JSON", "JSON_MARKERS", "OPENAI_JSON" ->
                    ChatTemplate.ToolCallFormat.JSON;
            default -> throw new IllegalArgumentException(
                    "Unsupported toolCallFormat '" + configured
                            + "'. Expected MODEL, NATIVE, XML, GEMMA, ATEM, or JSON");
        };
    }

    private static KvCacheStrategy kvCacheStrategyOpt(Map<String, Object> opts) {
        String configured = stringOpt(opts, "kvCacheType", "STATIC");
        try {
            return KvCacheStrategy.valueOf(configured.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Unsupported kvCacheType '" + configured + "'. Expected one of "
                            + java.util.Arrays.toString(KvCacheStrategy.values()),
                    e);
        }
    }

    /**
     * Architecture-aware default speculative draft length ({@code K}) when neither per-model config nor
     * {@code kompile.local.serving.maxSpeculativeTokens} is explicitly set.
     *
     * <p>Qwen4 bundled MTP models use a 248K-vocab LM head whose extra 4th sequential draft step costs a full
     * LM-head pass for marginal acceptance; {@code K=3} delivers ~+21% higher steady-state tok/s than {@code K=4}
     * (63.8 vs 52.7 tok/s on DGX Spark GB10), while other MTP models (e.g. Qwen3.6) keep {@code K=4}.</p>
     */
    static int defaultMaxSpeculativeTokens(String modelId, Path modelFile) {
        if (modelFile != null && Files.isRegularFile(modelFile)) {
            if (SameDiffMetadataReader.isSameDiffArtifact(modelFile)) {
                String arch = SameDiffMetadataReader.readArchitecture(modelFile).orElse("");
                if (isQwen4Hint(arch)) {
                    return 3;
                }
            } else if (modelFile.getFileName() != null
                    && modelFile.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gguf")) {
                String arch = GgufMetadataReader.readString(modelFile, "general.architecture").orElse("");
                if (isQwen4Hint(arch)) {
                    return 3;
                }
            }
        }
        if (isQwen4Hint(modelId)) {
            return 3;
        }
        if (modelFile != null && modelFile.getFileName() != null
                && isQwen4Hint(modelFile.getFileName().toString())) {
            return 3;
        }
        return 4;
    }

    private static boolean isQwen4Hint(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.contains("qwen4") || lower.contains("qwen-4") || lower.contains("qwen_4");
    }

    private static SpeculativeDrafter parseSpeculativeDrafter(String raw) {
        if (raw == null || raw.isBlank()) {
            return SpeculativeDrafter.MTP_AUTO;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("NONE".equals(normalized) || "OFF".equals(normalized)) {
            return SpeculativeDrafter.MTP_AUTO;
        }
        try {
            return SpeculativeDrafter.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            logger.warn("Ignoring unsupported speculativeDrafter '{}'; defaulting to MTP_AUTO", raw);
            return SpeculativeDrafter.MTP_AUTO;
        }
    }

    private static SamplingConfig.DecodeStrategy parseDecodeStrategy(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("DEFAULT".equals(normalized)) {
            return null;
        }
        try {
            return SamplingConfig.DecodeStrategy.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            logger.warn("Ignoring unsupported decodeStrategy '{}'; keeping model default", raw);
            return null;
        }
    }

    private static Path expandHomePrefix(String trimmed, Path userHome) {
        if (userHome != null && (trimmed.equals("~") || trimmed.startsWith("~/") || trimmed.startsWith("~\\"))) {
            String rest = trimmed.length() <= 2 ? "" : trimmed.substring(2);
            return rest.isEmpty() ? userHome : userHome.resolve(rest);
        }
        return Path.of(trimmed);
    }

    private static Path defaultPipelinesCacheDir() {
        String prop = System.getProperty("kompile.models.cache.dir");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop.trim()).toAbsolutePath().normalize();
        }
        return ai.kompile.cli.common.KompileHome.userHomeDirectory()
                .resolve(".cache").resolve("kompile").resolve("models").resolve("pipelines");
    }

    /**
     * Resolves {@code draftModelPath} from an explicit model file path, a directory containing
     * a GGUF/SDZ decoder, or a local installed pipeline model ID under
     * {@code ~/.cache/kompile/models/pipelines/<id>} or {@code ~/.kompile/models/pipelines/<id>}.
     */
    static Path resolveDraftModelFile(String rawDraftPath) {
        return resolveDraftModelFile(
                rawDraftPath,
                ai.kompile.cli.common.KompileHome.modelsDirectory().toPath(),
                defaultPipelinesCacheDir(),
                ai.kompile.cli.common.KompileHome.userHomeDirectory());
    }

    static Path resolveDraftModelFile(String rawDraftPath, Path modelsRoot, Path pipelinesCacheDir, Path userHome) {
        if (rawDraftPath == null || rawDraftPath.isBlank()) {
            return null;
        }
        String trimmed = rawDraftPath.trim();
        Path direct = expandHomePrefix(trimmed, userHome);
        if (Files.isRegularFile(direct)) {
            return direct.toAbsolutePath().normalize();
        }
        Path candidateDir = null;
        if (Files.isDirectory(direct)) {
            candidateDir = direct;
        } else {
            String doubleUnder = trimmed.replace('/', '_').replace("_", "__");
            String repoDoubleUnder = trimmed.replace("/", "__");
            String singleUnder = trimmed.replace('/', '_');
            List<Path> searchRoots = new ArrayList<>();
            if (pipelinesCacheDir != null) searchRoots.add(pipelinesCacheDir);
            if (modelsRoot != null) {
                searchRoots.add(modelsRoot.resolve("pipelines"));
                searchRoots.add(modelsRoot.resolve("huggingface"));
                searchRoots.add(modelsRoot);
            }
            outer:
            for (Path root : searchRoots) {
                for (String name : List.of(trimmed, repoDoubleUnder, singleUnder, doubleUnder)) {
                    Path p = root.resolve(name);
                    if (Files.isDirectory(p)) {
                        candidateDir = p;
                        break outer;
                    }
                }
            }
        }
        if (candidateDir == null || !Files.isDirectory(candidateDir)) {
            logger.warn("Draft model '{}' does not exist as a file or local pipeline model directory",
                    trimmed);
            return null;
        }
        try (java.util.stream.Stream<Path> entries = Files.list(candidateDir)) {
            List<Path> files = entries.filter(Files::isRegularFile).sorted().toList();
            for (Path f : files) {
                String lower = f.getFileName().toString().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".sdz") || lower.endsWith(".sdnb")) {
                    return f.toAbsolutePath().normalize();
                }
            }
            for (Path f : files) {
                String lower = f.getFileName().toString().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".gguf") && !lower.contains("mmproj") && !lower.startsWith("mtp")) {
                    return f.toAbsolutePath().normalize();
                }
            }
        } catch (IOException e) {
            logger.warn("Failed to inspect draft model directory '{}': {}", candidateDir, e.getMessage());
        }
        return null;
    }

    /**
     * Resolves {@code mtpHeadPath} from an explicit SafeTensors directory, single
     * {@code .safetensors}/{@code .gguf} head file, or a local staged model ID under
     * {@code ~/.cache/kompile/models/pipelines/<id>}, {@code ~/.kompile/models/pipelines/<id>},
     * {@code ~/.kompile/models/huggingface/<id>}, {@code ~/.kompile/models/mtp-heads/<id>},
     * or {@code ~/.kompile/models/<id>}.
     */
    static Path resolveMtpHeadPath(String rawMtpHeadPath) {
        return resolveMtpHeadPath(
                rawMtpHeadPath,
                ai.kompile.cli.common.KompileHome.modelsDirectory().toPath(),
                defaultPipelinesCacheDir(),
                ai.kompile.cli.common.KompileHome.userHomeDirectory());
    }

    static Path resolveMtpHeadPath(String rawMtpHeadPath, Path modelsRoot, Path pipelinesCacheDir, Path userHome) {
        if (rawMtpHeadPath == null || rawMtpHeadPath.isBlank()) {
            return null;
        }
        String trimmed = rawMtpHeadPath.trim();
        Path direct = expandHomePrefix(trimmed, userHome);
        if (Files.isRegularFile(direct)) {
            return direct.toAbsolutePath().normalize();
        }
        if (Files.isDirectory(direct)) {
            return selectMtpArtifactInDirectory(direct);
        }
        String repoDoubleUnder = trimmed.replace("/", "__");
        String singleUnder = trimmed.replace('/', '_');
        List<Path> searchRoots = new ArrayList<>();
        if (pipelinesCacheDir != null) searchRoots.add(pipelinesCacheDir);
        if (modelsRoot != null) {
            searchRoots.add(modelsRoot.resolve("pipelines"));
            searchRoots.add(modelsRoot.resolve("huggingface"));
            searchRoots.add(modelsRoot.resolve("mtp-heads"));
            searchRoots.add(modelsRoot);
        }
        for (Path root : searchRoots) {
            for (String name : List.of(trimmed, repoDoubleUnder, singleUnder)) {
                Path cand = root.resolve(name);
                if (Files.isDirectory(cand)) {
                    return selectMtpArtifactInDirectory(cand);
                } else if (Files.isRegularFile(cand)) {
                    return cand.toAbsolutePath().normalize();
                }
            }
        }
        logger.warn("External MTP head '{}' does not exist as a file/directory or local model ID", trimmed);
        return null;
    }

    private static Path selectMtpArtifactInDirectory(Path dir) {
        try (java.util.stream.Stream<Path> entries = Files.list(dir)) {
            List<Path> files = entries.filter(Files::isRegularFile).sorted().toList();
            boolean hasSafeTensors = files.stream().anyMatch(
                    f -> f.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".safetensors"));
            if (hasSafeTensors) {
                return dir.toAbsolutePath().normalize();
            }
            Path firstGguf = null;
            for (Path f : files) {
                String lower = f.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".gguf") || lower.contains("mmproj")) {
                    continue;
                }
                if (lower.contains("mtp") || lower.contains("eagle")) {
                    return f.toAbsolutePath().normalize();
                }
                if (firstGguf == null) {
                    firstGguf = f;
                }
            }
            if (firstGguf != null) {
                return firstGguf.toAbsolutePath().normalize();
            }
        } catch (IOException ignored) {
        }
        return dir.toAbsolutePath().normalize();
    }

    private static QuantizedPagedKVCache.QuantFormat parseKvCacheQuantFormat(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("NONE".equals(normalized) || "OFF".equals(normalized) || "FP16".equals(normalized)
                || "FP32".equals(normalized) || "BF16".equals(normalized)) {
            return null;
        }
        try {
            return QuantizedPagedKVCache.QuantFormat.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            logger.warn("Ignoring unsupported kvCacheQuantFormat '{}'; keeping unquantized cold prefix tier", raw);
            return null;
        }
    }

    private static int mapActiveKvQuantFormatCode(QuantizedPagedKVCache.QuantFormat format) {
        if (format == null) {
            return 0;
        }
        return switch (format) {
            case INT8 -> 1;
            case FP8_E4M3 -> 2;
            case FP8_E5M2 -> 3;
            case INT4 -> 4;
        };
    }

    static final long DEFAULT_PREFIX_CACHE_DISK_MAX_BYTES = 16L * 1024L * 1024L * 1024L;
    static final int DEFAULT_PREFIX_CACHE_DISK_MIN_TOKENS = 1024;

    record PrefixCacheOptions(boolean enabled,
                              long maxBytes,
                              int blockSize,
                              boolean diskEnabled,
                              Path diskDir,
                              long diskMaxBytes,
                              int diskMinTokens) {
        PrefixCacheOptions(boolean enabled, long maxBytes, int blockSize) {
            this(enabled, maxBytes, blockSize, enabled,
                    enabled ? defaultPrefixCacheDiskDir() : null,
                    DEFAULT_PREFIX_CACHE_DISK_MAX_BYTES,
                    DEFAULT_PREFIX_CACHE_DISK_MIN_TOKENS);
        }
    }

    static Path defaultPrefixCacheDiskDir() {
        String configured = System.getProperty("kompile.llm.prefixCacheDiskDir");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.trim());
        }
        String kompileHome = System.getProperty("kompile.home");
        if (kompileHome == null || kompileHome.isBlank()) {
            kompileHome = System.getenv("KOMPILE_HOME");
        }
        Path base = (kompileHome != null && !kompileHome.isBlank())
                ? Path.of(kompileHome.trim())
                : Path.of(System.getProperty("user.home", "."), ".kompile");
        return base.resolve("cache").resolve("kv");
    }

    private static String buildPrefixCacheModelFingerprint(String modelId, Path modelFile) {
        StringBuilder sb = new StringBuilder();
        sb.append("model=").append(modelId == null ? "" : modelId);
        if (modelFile != null) {
            Path abs = modelFile.toAbsolutePath().normalize();
            sb.append("|file=").append(abs);
            try {
                if (Files.exists(abs)) {
                    sb.append("|size=").append(Files.size(abs))
                            .append("|mtime=").append(Files.getLastModifiedTime(abs).toMillis());
                }
            } catch (IOException ignore) {
                // best effort
            }
        }
        return sb.toString();
    }

    static PrefixCacheOptions prefixCacheOptions(
            Map<String, Object> opts, KvCacheStrategy kvCacheStrategy) {
        boolean enabled = booleanOpt(opts, "prefixCacheEnabled", false);
        Long configuredMaxBytes = nullableLongOpt(opts, "prefixCacheMaxBytes");
        long maxBytes = configuredMaxBytes == null ? 0L : configuredMaxBytes;
        int blockSize = intOpt(opts, "prefixCacheBlockSize", 0);
        if (maxBytes < 0L) {
            throw new IllegalArgumentException("prefixCacheMaxBytes must be >= 0: " + maxBytes);
        }
        if (blockSize < 0) {
            throw new IllegalArgumentException("prefixCacheBlockSize must be >= 0: " + blockSize);
        }
        if (enabled && kvCacheStrategy != KvCacheStrategy.STATIC && kvCacheStrategy != KvCacheStrategy.PAGED) {
            throw new IllegalArgumentException(
                    "prefixCacheEnabled requires kvCacheType=STATIC or PAGED, got " + kvCacheStrategy);
        }
        boolean defaultDiskEnabled = enabled && !"false".equalsIgnoreCase(
                System.getProperty("kompile.llm.prefixCacheDiskEnabled", "true"));
        boolean diskEnabled = booleanOpt(opts, "prefixCacheDiskEnabled", defaultDiskEnabled) && enabled;
        String configuredDiskDir = stringOpt(opts, "prefixCacheDiskDir", "");
        Path diskDir = null;
        if (diskEnabled) {
            diskDir = !configuredDiskDir.isBlank()
                    ? Path.of(configuredDiskDir.trim())
                    : defaultPrefixCacheDiskDir();
        }
        long defaultDiskMaxBytes = Long.getLong(
                "kompile.llm.prefixCacheDiskMaxBytes", DEFAULT_PREFIX_CACHE_DISK_MAX_BYTES);
        Long configuredDiskMaxBytes = nullableLongOpt(opts, "prefixCacheDiskMaxBytes");
        long diskMaxBytes = configuredDiskMaxBytes != null ? configuredDiskMaxBytes : defaultDiskMaxBytes;
        if (diskMaxBytes < 0L) {
            throw new IllegalArgumentException("prefixCacheDiskMaxBytes must be >= 0: " + diskMaxBytes);
        }
        int defaultDiskMinTokens = Integer.getInteger(
                "kompile.llm.prefixCacheDiskMinTokens", DEFAULT_PREFIX_CACHE_DISK_MIN_TOKENS);
        int diskMinTokens = intOpt(opts, "prefixCacheDiskMinTokens", defaultDiskMinTokens);
        if (diskMinTokens < 0) {
            throw new IllegalArgumentException("prefixCacheDiskMinTokens must be >= 0: " + diskMinTokens);
        }
        return new PrefixCacheOptions(
                enabled, maxBytes, blockSize, diskEnabled, diskDir, diskMaxBytes, diskMinTokens);
    }

    static boolean prefillLastPositionLogitsEnabled(Map<String, Object> opts) {
        return booleanOpt(opts, "prefillLastPositionLogitsEnabled", true);
    }

    static boolean thinkingEnabled(ChatTemplate.Request request) {
        return thinkingEnabled(request, false);
    }

    static boolean thinkingEnabled(ChatTemplate.Request request, boolean defaultEnabled) {
        return LocalModelMetadata.ThinkingControls.isThinkingEnabled(
                request == null ? null : request.getTemplateArguments(),
                defaultEnabled);
    }

    private static boolean booleanOpt(Map<String, Object> opts, String key, boolean defaultValue) {
        Object value = opts.get(key);
        if (value instanceof Boolean booleanValue) return booleanValue;
        if (value instanceof String stringValue) {
            if ("true".equalsIgnoreCase(stringValue)) return true;
            if ("false".equalsIgnoreCase(stringValue)) return false;
        }
        return defaultValue;
    }

    private static void closeBackendQuietly(InferenceBackend backend, String description) {
        if (backend == null) return;
        try {
            backend.close();
        } catch (Exception e) {
            logger.warn("Failed to close {}: {}", description, e.getMessage());
        }
    }

    interface ModelDeviceContext {
        int selectDeviceForModel(long requiredBytes);

        int currentDevice();

        void switchTo(int deviceId, String reason);
    }

    private static final class Nd4jModelDeviceContext implements ModelDeviceContext {
        @Override
        public int selectDeviceForModel(long requiredBytes) {
            if (requiredBytes <= 0 || !Nd4j.getBackendDeviceType().isGpu()) {
                return Nd4j.getAffinityManager().getDeviceForCurrentThread();
            }
            List<Integer> candidates = Nd4j.getAffinityManager().getAvailableDeviceIds();
            DeviceMemoryManager memoryManager = DeviceMemoryManager.getInstance();
            int selected = memoryManager.selectBestGpuForAllocation(requiredBytes, candidates);
            if (selected == DeviceMemoryManager.NO_DEVICE_AVAILABLE) {
                StringBuilder available = new StringBuilder();
                for (int candidate : candidates) {
                    if (available.length() > 0) available.append(", ");
                    available.append("cuda:").append(candidate).append('=')
                            .append(memoryManager.getPoolAwareFreeMemory(candidate) / (1024 * 1024))
                            .append(" MB");
                }
                throw new IllegalStateException("No eligible GPU can admit the planned model-load peak of "
                        + requiredBytes / (1024 * 1024) + " MB (pool-aware available: " + available + ")");
            }
            return selected;
        }

        @Override
        public int currentDevice() {
            return DeviceMemoryManager.getInstance().getCurrentDeviceId();
        }

        @Override
        public void switchTo(int deviceId, String reason) {
            DeviceMemoryManager.getInstance().switchDevice(
                    deviceId, SameDiffLanguageModelImpl.class.getName(), reason);
        }
    }

    interface InferenceBackend {
        String generate(String prompt) throws Exception;

        default String generate(String prompt, int maxNewTokens) throws Exception {
            return generate(prompt);
        }

        default String generate(String prompt, int maxNewTokens, SamplingOverrides overrides) throws Exception {
            return generate(prompt, maxNewTokens);
        }

        /** Cooperatively cancel any active generation on this backend; lock-free. */
        default void cancelGeneration() {
        }

        default int countPromptTokens(String prompt) {
            throw new UnsupportedOperationException(
                    "Loaded inference backend does not expose prompt token counting"
            );
        }

        default LocalModelMetadata.ThinkingControls thinkingControls() {
            return LocalModelMetadata.ThinkingControls.NONE;
        }

        /** The context window generation enforces, in tokens; 0 when the backend doesn't know it. */
        default int contextWindow() {
            return 0;
        }

        /** Default per-request output token budget; 0 when unknown. */
        default int maxOutputTokens() {
            return 0;
        }

        /** Metrics from the most recent generation on this backend, or null when unavailable. */
        default LastGenerationMetrics lastGenerationMetrics() {
            return null;
        }

        /** Resolved hardware- and model-aware runtime sizing envelope, or null if unsupported. */
        default GenerationRuntimeBudget.RuntimeEnvelope runtimeEnvelope() {
            return null;
        }

        /** Live chunked-prefill progress snapshot, or null when not prefilling. */
        default GenerationPipeline.PrefillProgress activePrefillProgress() {
            return null;
        }

        /** Live DSP execution phase of the active decode/prefill plan, or null if unavailable. */
        default String dspPlanPhase() {
            return null;
        }

        /** Live frozen execution count of the active decode/prefill plan, or -1 if unavailable. */
        default int dspFrozenExecutionCount() {
            return -1;
        }

        void close() throws Exception;
    }

    interface StructuredChatInferenceBackend extends InferenceBackend {
        ChatGenerationResult generateChat(ChatTemplate.Request request) throws Exception;

        default ChatGenerationResult generateChat(
                ChatTemplate.Request request, int maxNewTokens) throws Exception {
            return generateChat(request);
        }

        default ChatGenerationResult generateChat(
                ChatTemplate.Request request, int maxNewTokens, SamplingOverrides overrides) throws Exception {
            return generateChat(request, maxNewTokens);
        }

        default ChatGenerationResult generateChatStream(
                ChatTemplate.Request request,
                int maxNewTokens,
                SamplingOverrides overrides,
                Consumer<String> deltaCallback) throws Exception {
            ChatGenerationResult result = generateChat(request, maxNewTokens, overrides);
            if (deltaCallback != null && result != null && result.getRawText() != null && !result.getRawText().isEmpty()) {
                deltaCallback.accept(result.getRawText());
            }
            return result;
        }
    }

    static final class GenerationPipelineBackend
            implements StructuredChatInferenceBackend {
        private final GenerationPipeline pipeline;
        private final Tokenizer tokenizer;
        private final String chatTemplate;
        private final int maxNewTokens;
        private final boolean continuationEnabled;
        /**
         * Snapshot of the cross-request prefix-cache pool counters ("enabled": false
         * when the pipeline was created without prefix caching). Refreshed on each
         * call so status polling always reports live values.
         */
        Map<String, Object> prefixCacheStats() {
            var pool = pipeline != null ? pipeline.getPrefixBlockPool() : null;
            return pool != null ? pool.toStatsMap() : Map.of("enabled", false);
        }

        @Override
        public String dspPlanPhase() {
            return pipeline != null ? pipeline.getDecoderPlanPhase() : null;
        }

        @Override
        public int dspFrozenExecutionCount() {
            return pipeline != null ? pipeline.getDecoderFrozenExecutionCount() : -1;
        }

        @Override
        public int contextWindow() {
            if (pipeline == null) {
                return 0;
            }
            GenerationRuntimeBudget.RuntimeEnvelope env = pipeline.getRuntimeEnvelope();
            int base = (env != null && env.effectiveInputCeiling() > 0)
                    ? env.effectiveInputCeiling()
                    : pipeline.getDeclaredContextLength();
            if (continuousBatchDriver != null) {
                int batchMax = continuousBatchDriver.maxContextLength();
                if (batchMax > 0) {
                    base = base > 0 ? Math.min(base, batchMax) : batchMax;
                }
            }
            return base;
        }

        @Override
        public GenerationRuntimeBudget.RuntimeEnvelope runtimeEnvelope() {
            return pipeline == null ? null : pipeline.getRuntimeEnvelope();
        }

        @Override
        public GenerationPipeline.PrefillProgress activePrefillProgress() {
            return pipeline == null ? null : pipeline.getActivePrefillProgress();
        }

        @Override
        public int maxOutputTokens() {
            return maxNewTokens;
        }

        @Override
        public LastGenerationMetrics lastGenerationMetrics() {
            return lastMetrics;
        }
        private final int continuationChunkTokens;
        private final SamplingConfig thinkingSampling;
        private final LocalModelMetadata.ThinkingControls thinkingControls;
        /**
         * Model-owned tool definition shape resolved at load time (model opts, default STANDARD).
         * Takes precedence over any per-request wire hint: the loaded pipeline's chat template is
         * the authority on which tool shape it can render (Gemma requires the wrapped STANDARD
         * shape; flat templates tolerate both because they just dump the JSON).
         */
        private final ChatTemplate.ToolDefinitionFormat modelToolDefinitionFormat;
        private final ContinuousBatchDriver continuousBatchDriver;
        private final int decodePipelineDepth;
        private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
        private volatile LastGenerationMetrics lastMetrics;
        private boolean closed;

        private GenerationPipelineBackend(
                GenerationPipeline pipeline,
                Tokenizer tokenizer,
                String chatTemplate,
                int maxNewTokens,
                boolean continuationEnabled,
                int continuationChunkTokens,
                SamplingConfig thinkingSampling,
                ChatTemplate.ToolDefinitionFormat modelToolDefinitionFormat,
                ContinuousBatchDriver continuousBatchDriver,
                int decodePipelineDepth) {
            this.pipeline = pipeline;
            this.tokenizer = tokenizer;
            this.chatTemplate = chatTemplate;
            this.maxNewTokens = maxNewTokens;
            this.continuationEnabled = continuationEnabled;
            this.continuationChunkTokens =
                    validateContinuationChunkTokens(continuationChunkTokens);
            this.thinkingSampling = Objects.requireNonNull(
                    thinkingSampling, "thinkingSampling");
            this.thinkingControls = LocalModelMetadata.parseChatTemplate(chatTemplate);
            this.modelToolDefinitionFormat = modelToolDefinitionFormat;
            this.continuousBatchDriver = continuousBatchDriver;
            this.decodePipelineDepth = Math.max(1, decodePipelineDepth);
        }

        boolean hasContinuousBatchDriver() {
            return continuousBatchDriver != null;
        }

        int decodePipelineDepth() {
            return decodePipelineDepth;
        }

        Map<String, Object> admissionReceiptMap() {
            AutoFitAdmissionPlanner.AdmissionReceipt receipt = continuousBatchDriver != null
                    ? continuousBatchDriver.engine().getAdmissionReceipt()
                    : (pipeline != null ? pipeline.getAdmissionReceipt() : null);
            return ContinuousBatchDriver.toAdmissionReceiptMap(receipt);
        }

        Map<String, Object> continuousBatchStats() {
            if (continuousBatchDriver != null) {
                return continuousBatchDriver.toStatsMap();
            }
            return Map.of("enabled", false, "maxStreams", 1);
        }

        Map<String, Object> decodingDiagnostics() {
            Map<String, Object> diag = new LinkedHashMap<>();
            if (pipeline != null) {
                diag.putAll(pipeline.getDecodingDiagnostics());
            }
            if (continuousBatchDriver != null) {
                diag.put("continuousBatchActive", true);
                Map<String, Object> batchStats = continuousBatchDriver.toStatsMap();
                Object batchNgram = batchStats.get("ngramSpeculationEnabled");
                if (Boolean.TRUE.equals(batchNgram)) {
                    diag.put("activeSpeculativeDrafter", "NGRAM");
                    diag.put("activeDecodeMode", "SPECULATIVE_NGRAM");
                }
            } else {
                diag.put("continuousBatchActive", false);
            }
            return diag;
        }

        boolean cancelRequest(String requestId) {
            return continuousBatchDriver != null && continuousBatchDriver.cancel(requestId);
        }

        List<Map<String, Object>> describeAdapters() {
            return continuousBatchDriver != null ? continuousBatchDriver.describeAdapters() : Collections.emptyList();
        }

        Map<String, Object> loadAdapter(String adapterId, String path) throws IOException {
            if (continuousBatchDriver == null) {
                throw new UnsupportedOperationException("Continuous batch driver is not enabled");
            }
            MultiLoraAdapterRegistry.LoraAdapter adapter =
                    continuousBatchDriver.loadAdapterFromPath(adapterId, Path.of(path));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("adapterId", adapter.getAdapterId());
            row.put("rank", adapter.getRank());
            row.put("alpha", adapter.getAlpha());
            row.put("hasLmHead", adapter.getLmHeadAdapter() != null);
            row.put("hasLogits", adapter.getLogitAdapter() != null);
            row.put("projectionTargets", new ArrayList<>(adapter.getProjectionAdapters().keySet()));
            return row;
        }

        boolean unregisterAdapter(String adapterId) {
            return continuousBatchDriver != null && continuousBatchDriver.unregisterAdapter(adapterId);
        }

        String prometheusMetrics(String modelId) {
            return continuousBatchDriver != null ? continuousBatchDriver.toPrometheusMetrics(modelId) : "";
        }

        String generateConcurrent(
                String requestId,
                String prompt,
                int requestedMaxNewTokens,
                SamplingOverrides overrides,
                BatchRequestOptions batchOptions,
                Consumer<String> deltaCallback) throws Exception {
            requireOpen();
            int[] promptIds = pipeline.encodePromptToIds(prompt);
            int effectiveMaxNewTokens = enforceContextBudget(promptIds.length, contextWindow(), requestedMaxNewTokens);
            SamplingConfig baseSampling = pipeline.getSamplingConfig();
            SamplingConfig effectiveSampling = overrides != null && overrides.hasSamplingOverrides()
                    ? overrides.applyTo(baseSampling, effectiveMaxNewTokens)
                    : baseSampling;
            BatchRequestOptions effectiveOpts = mergeStopSequences(batchOptions, overrides);
            ContinuousBatchDriver.BatchSubmission submission = continuousBatchDriver.submitTokenIds(
                    requestId, promptIds, effectiveMaxNewTokens, effectiveSampling, effectiveOpts, deltaCallback);
            GenerationResult result = submission.future().get();
            validateGenerationResult(result);
            this.lastMetrics = LastGenerationMetrics.from(result);
            String text = result.getText();
            if (overrides != null && overrides.hasStopSequences() && text != null) {
                text = overrides.applyStopSequences(text);
            }
            return text;
        }

        ChatGenerationResult generateChatConcurrent(
                String requestId,
                ChatTemplate.Request request,
                int requestedMaxNewTokens,
                SamplingOverrides overrides,
                BatchRequestOptions batchOptions,
                Consumer<String> deltaCallback) throws Exception {
            requireOpen();
            String rendered = tokenizer.applyChatTemplate(request, chatTemplate);
            int[] promptIds = pipeline.encodeFormattedChatToIds(rendered);
            int effectiveMaxNewTokens = enforceContextBudget(promptIds.length, contextWindow(), requestedMaxNewTokens);
            SamplingConfig baseSampling = thinkingEnabled(request, thinkingControls.defaultThinkingEnabled())
                    ? thinkingSampling : pipeline.getSamplingConfig();
            SamplingConfig effectiveSampling = overrides != null && overrides.hasSamplingOverrides()
                    ? overrides.applyTo(baseSampling, effectiveMaxNewTokens)
                    : baseSampling;
            BatchRequestOptions effectiveOpts = mergeStopSequences(batchOptions, overrides);
            Set<Integer> chatStopIds = tokenizer != null && chatTemplate != null && !chatTemplate.isBlank()
                    ? tokenizer.getChatTemplateStopTokenIds(chatTemplate)
                    : Set.of();
            if (!chatStopIds.isEmpty()) {
                Set<Integer> mergedStops = new LinkedHashSet<>(effectiveOpts.getStopTokenIds());
                mergedStops.addAll(chatStopIds);
                effectiveOpts = effectiveOpts.toBuilder()
                        .stopTokenIds(Collections.unmodifiableSet(mergedStops))
                        .build();
            }
            ContinuousBatchDriver.BatchSubmission submission = continuousBatchDriver.submitTokenIds(
                    requestId, promptIds, effectiveMaxNewTokens, effectiveSampling, effectiveOpts, deltaCallback);
            GenerationResult result = submission.future().get();
            validateGenerationResult(result);
            this.lastMetrics = LastGenerationMetrics.from(result);
            String rawText = result.getText() == null ? "" : result.getText();
            return pipeline.parseChatOutput(request, rawText);
        }

        private int validateAndClampChatRequest(ChatTemplate.Request request, int requestedMaxNewTokens) {
            int maxContext = contextWindow();
            if (maxContext <= 0 || tokenizer == null || request == null) {
                return requestedMaxNewTokens;
            }
            String rendered = tokenizer.applyChatTemplate(request, chatTemplate);
            return validateAndClampEncodedPrompt(rendered, requestedMaxNewTokens);
        }

        private int validateAndClampRawPrompt(String prompt, int requestedMaxNewTokens) {
            int maxContext = contextWindow();
            if (maxContext <= 0 || tokenizer == null || prompt == null || prompt.isBlank()) {
                return requestedMaxNewTokens;
            }
            int[] tokenIds = tokenizer.encodePrompt(prompt, chatTemplate).getIds();
            int promptTokens = tokenIds == null ? 0 : tokenIds.length;
            return enforceContextBudget(promptTokens, maxContext, requestedMaxNewTokens);
        }

        private int validateAndClampEncodedPrompt(String renderedPrompt, int requestedMaxNewTokens) {
            int maxContext = contextWindow();
            if (maxContext <= 0 || tokenizer == null || renderedPrompt == null || renderedPrompt.isEmpty()) {
                return requestedMaxNewTokens;
            }
            int[] tokenIds = tokenizer.encode(renderedPrompt, true).getIds();
            int promptTokens = tokenIds == null ? 0 : tokenIds.length;
            return enforceContextBudget(promptTokens, maxContext, requestedMaxNewTokens);
        }

        static int enforceContextBudget(int promptTokens, int maxContext, int requestedMaxNewTokens) {
            if (maxContext <= 0) {
                return requestedMaxNewTokens;
            }
            if (promptTokens >= maxContext) {
                throw new StructuredChatLanguageModel.ContextLengthExceededException(
                        null, promptTokens, maxContext);
            }
            int remaining = maxContext - promptTokens;
            return Math.min(requestedMaxNewTokens, Math.max(1, remaining));
        }

        private static BatchRequestOptions mergeStopSequences(
                BatchRequestOptions base, SamplingOverrides overrides) {
            BatchRequestOptions effective = base != null ? base : BatchRequestOptions.DEFAULT;
            if (overrides != null && overrides.hasStopSequences()
                    && (effective.getStopSequences() == null || effective.getStopSequences().isEmpty())) {
                return effective.toBuilder().stopSequences(overrides.stopSequences()).build();
            }
            return effective;
        }

        @Override
        public LocalModelMetadata.ThinkingControls thinkingControls() {
            return thinkingControls;
        }

        @Override
        public synchronized int countPromptTokens(String prompt) {
            requireOpen();

            if (prompt == null || prompt.isBlank()) {
                throw new IllegalArgumentException(
                        "Prompt cannot be null or blank"
                );
            }

            int[] tokenIds =
                    tokenizer
                            .encodePrompt(
                                    prompt,
                                    chatTemplate
                            )
                            .getIds();

            return tokenIds == null
                    ? 0
                    : tokenIds.length;
        }

        @Override
        public synchronized String generate(String prompt) {
            return generate(prompt, maxNewTokens);
        }

        @Override
        public void cancelGeneration() {
            cancelRequested.set(true);
            if (continuousBatchDriver != null) {
                continuousBatchDriver.cancelAll();
            }
            if (pipeline != null) {
                pipeline.cancelActiveGeneration();
            }
        }

        @Override
        public synchronized String generate(String prompt, int requestedMaxNewTokens) {
            return generate(prompt, requestedMaxNewTokens, null);
        }

        @Override
        public synchronized String generate(
                String prompt, int requestedMaxNewTokens, SamplingOverrides overrides) {
            requireOpen();
            if (requestedMaxNewTokens <= 0) {
                throw new IllegalArgumentException(
                        "requestedMaxNewTokens must be positive: " + requestedMaxNewTokens);
            }
            int effectiveMaxNewTokens = validateAndClampRawPrompt(prompt, requestedMaxNewTokens);
            cancelRequested.set(false);
            SamplingConfig previousSampling = pipeline.getSamplingConfig();
            boolean overridden = overrides != null && overrides.hasSamplingOverrides();
            SamplingConfig effectiveSampling = overridden
                    ? overrides.applyTo(previousSampling, effectiveMaxNewTokens)
                    : previousSampling;
            if (overridden) {
                pipeline.setSamplingConfig(effectiveSampling);
            }
            try {
                if (continuationEnabled
                        && effectiveMaxNewTokens > continuationChunkTokens) {
                    return generateWithContinuation(prompt, effectiveMaxNewTokens);
                }

                GenerationResult result = overridden
                        ? pipeline.generate(prompt, effectiveMaxNewTokens, effectiveSampling)
                        : pipeline.generate(prompt, effectiveMaxNewTokens);
                validateGenerationResult(result);
                this.lastMetrics = LastGenerationMetrics.from(result);
                return result.getText();
            } finally {
                if (overridden) {
                    pipeline.setSamplingConfig(previousSampling);
                }
                cancelRequested.set(false);
            }
        }

        @Override
        public synchronized ChatGenerationResult generateChat(ChatTemplate.Request request) {
            return generateChat(request, maxNewTokens, null);
        }

        @Override
        public synchronized ChatGenerationResult generateChat(
                ChatTemplate.Request request, int requestedMaxNewTokens) {
            return generateChat(request, requestedMaxNewTokens, null);
        }

        @Override
        public synchronized ChatGenerationResult generateChat(
                ChatTemplate.Request request,
                int requestedMaxNewTokens,
                SamplingOverrides overrides) {
            requireOpen();
            if (requestedMaxNewTokens <= 0) {
                throw new IllegalArgumentException(
                        "requestedMaxNewTokens must be positive: " + requestedMaxNewTokens);
            }
            int effectiveMaxNewTokens = validateAndClampChatRequest(request, requestedMaxNewTokens);
            cancelRequested.set(false);
            try {
                SamplingConfig baseSampling = thinkingEnabled(request, thinkingControls.defaultThinkingEnabled())
                        ? thinkingSampling : pipeline.getSamplingConfig();
                SamplingConfig requestSampling = overrides != null && overrides.hasSamplingOverrides()
                        ? overrides.applyTo(baseSampling, effectiveMaxNewTokens)
                        : baseSampling;
                ChatGenerationResult result = pipeline.generateChat(
                        request, effectiveMaxNewTokens, requestSampling);
                this.lastMetrics = result == null ? null : LastGenerationMetrics.from(result.getGeneration());
                return result;
            } finally {
                cancelRequested.set(false);
            }
        }

        @Override
        public synchronized ChatGenerationResult generateChatStream(
                ChatTemplate.Request request,
                int requestedMaxNewTokens,
                SamplingOverrides overrides,
                Consumer<String> deltaCallback) {
            requireOpen();
            if (requestedMaxNewTokens <= 0) {
                throw new IllegalArgumentException(
                        "requestedMaxNewTokens must be positive: " + requestedMaxNewTokens);
            }
            int effectiveMaxNewTokens = validateAndClampChatRequest(request, requestedMaxNewTokens);
            cancelRequested.set(false);
            try {
                SamplingConfig baseSampling = thinkingEnabled(request, thinkingControls.defaultThinkingEnabled())
                        ? thinkingSampling : pipeline.getSamplingConfig();
                SamplingConfig requestSampling = overrides != null && overrides.hasSamplingOverrides()
                        ? overrides.applyTo(baseSampling, effectiveMaxNewTokens)
                        : baseSampling;
                BooleanSupplier cancelled = cancelRequested::get;
                ChatGenerationResult result = pipeline.generateChatStream(
                        request, effectiveMaxNewTokens, requestSampling, deltaCallback, cancelled);
                this.lastMetrics = result == null ? null : LastGenerationMetrics.from(result.getGeneration());
                return result;
            } finally {
                cancelRequested.set(false);
            }
        }

        private String generateWithContinuation(
                String prompt,
                int requestedMaxNewTokens) {
            long startedAt = System.currentTimeMillis();
            try (GenerationPipeline.GenerationSession session =
                         pipeline.startSession(prompt, requestedMaxNewTokens)) {
                int firstBudget = Math.min(
                        continuationChunkTokens, session.getRemainingCapacity());
                GenerationResult first = session.generate(firstBudget);
                GenerationResult result = first;
                int chunks = 1;
                while (result.isTruncated()
                        && !session.isEosReached()
                        && !cancelRequested.get()
                        && session.getRemainingCapacity() > 0) {
                    int nextBudget = Math.min(
                            continuationChunkTokens,
                            session.getRemainingCapacity());
                    result = session.continueGeneration(nextBudget);
                    chunks++;
                }
                validateGenerationResult(result);
                int generatedCount = session.getAllTokens().length;
                int promptCount = Math.max(0, first.getPromptTokenCount());
                long elapsedMs = System.currentTimeMillis() - startedAt;
                double tps = elapsedMs > 0 ? generatedCount * 1000.0 / elapsedMs : 0.0;
                String finish = cancelRequested.get()
                        ? "cancelled"
                        : result.getFinishReason() == GenerationResult.FinishReason.MAX_TOKENS
                        ? "length" : "completed";
                this.lastMetrics = new LastGenerationMetrics(
                        promptCount,
                        generatedCount,
                        promptCount + generatedCount,
                        tps,
                        Math.max(0L, first.getFirstTokenLatencyMs()),
                        finish);
                logger.info(
                        "Retained-KV generation completed in {} chunk(s): "
                                + "generatedTokens={}, finishReason={}, remainingCapacity={}",
                        chunks, generatedCount,
                        result.getFinishReason(), session.getRemainingCapacity());
                return session.getFullText();
            }
        }

        private static void validateGenerationResult(GenerationResult result) {
            if (result == null) {
                throw new IllegalStateException("GenerationPipeline returned no result");
            }
            if (result.getFinishReason() == GenerationResult.FinishReason.ERROR) {
                throw new IllegalStateException("GenerationPipeline reported an error");
            }
        }

        @Override
        public synchronized void close() throws Exception {
            if (closed) return;
            closed = true;
            Exception failure = null;
            if (continuousBatchDriver != null) {
                try {
                    continuousBatchDriver.close();
                } catch (Exception e) {
                    failure = e;
                }
            }
            try {
                pipeline.close();
            } catch (Exception e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
            try {
                tokenizer.close();
            } catch (Exception e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
            if (failure != null) throw failure;
        }

        private void requireOpen() {
            if (closed) {
                throw new IllegalStateException("GenerationPipeline backend is closed");
            }
        }
    }

    private static final class LegacyRunnerBackend implements InferenceBackend {
        private final SameDiffLanguageModelStepRunner runner;
        private final LLMStepConfig config;
        private final Metrics metrics;
        private final Profiler profiler;
        private boolean closed;

        private LegacyRunnerBackend(
                SameDiffLanguageModelStepRunner runner,
                LLMStepConfig config,
                Metrics metrics,
                Profiler profiler) {
            this.runner = runner;
            this.config = config;
            this.metrics = metrics;
            this.profiler = profiler;
        }

        @Override
        public synchronized String generate(String prompt) throws Exception {
            if (closed) {
                throw new IllegalStateException("Legacy SameDiff runner is closed");
            }
            String executionId = UUID.randomUUID().toString();
            Data input = Data.empty();
            input.put(config.getPromptInputName(), prompt);
            Context context = new DefaultContext(
                    Data.empty(), executionId, "ctx-llm-" + executionId,
                    null, metrics, profiler);
            Data output = runner.exec(input, context);
            return output.getString(config.getResponseOutputName(), "");
        }

        @Override
        public synchronized void close() throws Exception {
            if (closed) return;
            closed = true;
            runner.close();
        }
    }

    /**
     * Serves a vision-language package as the chat model. Every turn, with or without images,
     * goes through the package's own chat template, image tiling and decoder. Tools are not
     * offered because the package decodes with its plain-text output protocol.
     */
    static final class VisionLanguageBackend implements StructuredChatInferenceBackend {
        private final VisionLanguageModel model;
        private final int maxNewTokens;
        private final int eosTokenId;
        private volatile LastGenerationMetrics lastMetrics;
        private boolean closed;

        VisionLanguageBackend(VisionLanguageModel model, int maxNewTokens, int eosTokenId) {
            this.model = Objects.requireNonNull(model, "model");
            this.maxNewTokens = maxNewTokens;
            this.eosTokenId = eosTokenId;
        }

        synchronized GenerationResult generateChat(List<ChatTemplate.Message> messages,
                                                   List<BufferedImage> images,
                                                   int maxNewTokens) {
            requireOpen();
            int effectiveMaxNewTokens = maxNewTokens;
            int maxContext = contextWindow();
            if (maxContext > 0 && messages != null && model.getTokenizer() != null) {
                StringBuilder combined = new StringBuilder();
                for (ChatTemplate.Message msg : messages) {
                    if (msg != null && msg.getContent() != null && !msg.getContent().isEmpty()) {
                        if (combined.length() > 0) combined.append('\n');
                        combined.append(msg.getContent());
                    }
                }
                if (combined.length() > 0) {
                    int[] ids = model.getTokenizer().encodePrompt(combined.toString()).getIds();
                    int textTokens = ids == null ? 0 : ids.length;
                    effectiveMaxNewTokens = GenerationPipelineBackend.enforceContextBudget(
                            textTokens, maxContext, maxNewTokens);
                }
            }
            GenerationResult result = model.generateChat(messages, images, sampling(effectiveMaxNewTokens));
            this.lastMetrics = LastGenerationMetrics.from(result);
            return result;
        }

        @Override
        public int maxOutputTokens() {
            return maxNewTokens;
        }

        @Override
        public LastGenerationMetrics lastGenerationMetrics() {
            return lastMetrics;
        }

        /** Greedy decoding. The package's config EOS ids end generation ahead of this one. */
        private SamplingConfig sampling(int maxNewTokens) {
            SamplingConfig.SamplingConfigBuilder builder =
                    SamplingConfig.greedy().toBuilder().maxNewTokens(maxNewTokens);
            if (eosTokenId >= 0) {
                builder.eosTokenId(eosTokenId);
            }
            return builder.build();
        }

        @Override
        public String generate(String prompt) {
            return generate(prompt, maxNewTokens);
        }

        @Override
        public String generate(String prompt, int maxNewTokens) {
            GenerationResult result = generateChat(
                    List.of(ChatTemplate.Message.user(prompt)), List.of(), maxNewTokens);
            return result.getText() == null ? "" : result.getText();
        }

        @Override
        public ChatGenerationResult generateChat(ChatTemplate.Request request) {
            return generateChat(request, maxNewTokens);
        }

        @Override
        public ChatGenerationResult generateChat(ChatTemplate.Request request, int maxNewTokens) {
            GenerationResult result = generateChat(request.getMessages(), List.of(), maxNewTokens);
            String text = result.getText() == null ? "" : result.getText();
            return new ChatGenerationResult(text, text, List.of(), List.of());
        }

        @Override
        public synchronized int countPromptTokens(String prompt) {
            requireOpen();
            if (prompt == null || prompt.isBlank()) {
                throw new IllegalArgumentException("Prompt cannot be null or blank");
            }
            int[] tokenIds = model.getTokenizer().encodePrompt(prompt).getIds();
            return tokenIds == null ? 0 : tokenIds.length;
        }

        @Override
        public int contextWindow() {
            return model.resolveContextWindow();
        }

        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            model.close();
        }

        private void requireOpen() {
            if (closed) {
                throw new IllegalStateException("Vision-language backend is closed");
            }
        }
    }

    static final class LoadedModel {
        final String modelId;
        final InferenceBackend backend;
        final long loadDurationMs;

        LoadedModel(String modelId, InferenceBackend backend, long loadDurationMs) {
            this.modelId = modelId;
            this.backend = backend;
            this.loadDurationMs = loadDurationMs;
        }
    }
}
