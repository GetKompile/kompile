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

package ai.kompile.staging.execution;

import ai.kompile.modelmanager.llm.LlmModelSet;
import ai.kompile.staging.conversion.ggml.GgmlImporter;
import ai.kompile.staging.conversion.ggml.GgmlModelInfo;
import ai.kompile.staging.web.dto.*;
import ai.kompile.utils.LocalModelMetadata;
import ai.kompile.utils.SameDiffMetadataReader;
import ai.kompile.utils.inference.InferenceBatchPlanner;
import jakarta.annotation.PreDestroy;
import org.eclipse.deeplearning4j.llm.data.LLMModelDownloader.ModelFamily;
import org.eclipse.deeplearning4j.llm.generation.ChatGenerationResult;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipelineConfig;
import org.eclipse.deeplearning4j.llm.generation.GenerationResult;
import org.eclipse.deeplearning4j.llm.generation.GenerationRuntimeBudget;
import org.eclipse.deeplearning4j.llm.generation.ModelIOConfig;
import org.eclipse.deeplearning4j.llm.generation.kvcache.KvCacheStrategy;
import org.eclipse.deeplearning4j.llm.generation.sampling.ModelSamplingDefaults;
import org.eclipse.deeplearning4j.llm.generation.sampling.ModelSamplingDefaults.GenerationMode;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.eclipse.deeplearning4j.llm.tokenizer.ChatTemplate;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.execution.AutoFitAdmissionPlanner;
import org.nd4j.autodiff.samediff.serde.ModelSizeInfo;
import org.nd4j.common.config.ND4JSystemProperties;
import org.nd4j.ggml.GGMLModelImport;
import org.nd4j.ggml.convert.ConversionOptions;
import org.nd4j.ggml.convert.GGMLToSameDiffConverter;
import org.nd4j.ggml.format.GGMLMetadata;
import org.nd4j.ggml.format.GGUFReader;
import org.nd4j.linalg.api.device.DeviceMemoryManager;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import ai.kompile.staging.web.dto.ChatRequest;
import ai.kompile.staging.web.dto.ChatResponse;
import ai.kompile.staging.web.dto.BatchGenerateRequest;
import ai.kompile.staging.web.dto.BatchGenerateResponse;
import ai.kompile.staging.web.dto.ChatMessage;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Service managing LLM model loading, unloading, and text generation
 * using the samediff-llm GenerationPipeline API.
 *
 * <p>Thread-safe model state management. Only one model can be loaded at a time.</p>
 */
@Service
public class LlmExecutionService {

    private static final Logger log = LoggerFactory.getLogger(LlmExecutionService.class);

    // Current model state
    private final AtomicReference<String> currentModelId = new AtomicReference<>(null);
    private final AtomicReference<GenerationPipeline> currentPipeline = new AtomicReference<>(null);
    private final AtomicReference<SamplingConfig> currentSamplingConfig = new AtomicReference<>(null);
    private final AtomicReference<SamplingConfig> currentThinkingSamplingConfig = new AtomicReference<>(null);
    private final AtomicBoolean modelLoading = new AtomicBoolean(false);
    private final AtomicBoolean generating = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);

    // Dedicated single-thread device-bound execution lane (prevents CUDA device-affinity drift across Tomcat workers)
    private final ExecutorService modelExecutionLane;
    private final ModelDeviceContext modelDeviceContext;
    private volatile Thread modelExecutionThread;
    private volatile Integer modelExecutionDevice;

    public LlmExecutionService() {
        this(new Nd4jModelDeviceContext());
    }

    LlmExecutionService(ModelDeviceContext modelDeviceContext) {
        this.modelDeviceContext = Objects.requireNonNull(modelDeviceContext, "modelDeviceContext");
        this.modelExecutionLane = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(() -> {
                this.modelExecutionThread = Thread.currentThread();
                runnable.run();
            }, "staging-llm-execution-lane");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        try {
            unloadModel();
        } finally {
            modelExecutionLane.shutdownNow();
            try {
                modelExecutionLane.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // Speculative decoding config
    private volatile SpeculativeDecodingConfig speculativeConfig = SpeculativeDecodingConfig.builder().build();

    // Decoder config
    private volatile DecoderConfigRequest decoderConfig = DecoderConfigRequest.builder().build();

    // KV cache type for the loaded model
    private volatile String kvCacheType = "STATIC";

    // Path used to load the current model
    private volatile String currentDecoderPath = null;

    // KV-bucket / DSP-plan shape chosen at load time via InferenceBatchPlanner.
    // 0 means no model loaded or bucketing not computed yet.
    private volatile int currentKvBucket = 0;

    // Model context window (max_position_embeddings) for the loaded model.
    private volatile int currentModelContextWindow = 0;

    // Hidden size for the loaded model (used for memory-ceiling estimation).
    private volatile int currentHiddenSize = 0;

    // Inspected local metadata (context length, thinking controls, vision support) and chat template.
    private volatile LocalModelMetadata.ModelInfo currentModelInfo = LocalModelMetadata.ModelInfo.EMPTY;
    private volatile String currentChatTemplate = null;

    // Prefix cache configuration for STATIC KV cache reuse across multi-turn chat calls.
    static final String PREFIX_CACHE_ENABLED_PROP = "kompile.llm.prefixCacheEnabled";
    static final String AUTO_SIZE_PROP = "kompile.llm.autoSize";
    private static final long PREFIX_CACHE_MAX_BYTES_DEFAULT = 128L * 1024L * 1024L;

    // Default sequence buckets for KV-cache / position plan reuse.
    // Configurable via system property: kompile.llm.seqBuckets (comma-separated ints).
    private static final String SEQ_BUCKETS_PROP = "kompile.llm.seqBuckets";
    private static final String SEQ_BUCKETS_DEFAULT = "256,512,1024,2048,4096";

    // Fixed-buffer prefill envelope for DSP plan reuse across calls of varying prompt length.
    // Unset derives a headroom-preserving value from kvBucket; 0 opts out to variable-shape.
    static final String MAX_PREFILL_LENGTH_PROP = "kompile.llm.maxPrefillLength";
    private static final int MIN_FIXED_BUFFER_KV_BUCKET = 512;

    // Decode chunk size for retained-KV continuation on in-graph-KV GGUF models.
    // maxTokens remains the total per-request output ceiling.
    static final String CONTINUATION_CHUNK_TOKENS_PROP =
            "kompile.llm.continuationChunkTokens";
    private static final int CONTINUATION_CHUNK_TOKENS_DEFAULT = 384;

    // Safety fraction for native-memory ceiling estimate.
    // Configurable via system property: kompile.llm.memorySafetyFraction
    private static final String SAFETY_FRACTION_PROP = "kompile.llm.memorySafetyFraction";
    private static final double SAFETY_FRACTION_DEFAULT = 0.5;

    // Activation factor for native-memory ceiling estimate.
    // Configurable via system property: kompile.llm.activationFactor
    private static final String ACTIVATION_FACTOR_PROP = "kompile.llm.activationFactor";
    private static final double ACTIVATION_FACTOR_DEFAULT = 16.0;

    // ==================== Model Management ====================

    /**
     * Load a model for inference.
     *
     * @param modelId     the model identifier from the registry
     * @param modelPath   the file path to the model
     * @param kvCacheType the KV cache type to use (STATIC, PAGED, QUANTIZED)
     * @return status response
     */
    public synchronized LlmModelStatusResponse loadModel(String modelId, String modelPath, String kvCacheType) {
        if (modelLoading.get()) {
            return LlmModelStatusResponse.builder()
                    .modelId(modelId)
                    .loaded(false)
                    .message("Another model is currently being loaded")
                    .build();
        }

        modelLoading.set(true);
        try {
            return executeOnModelLane(() -> {
                // Unload current model if any
                unloadModelInternal();

                log.info("Loading LLM model: {} from {}", modelId, modelPath);

                File modelFile = new File(modelPath);
                if (!modelFile.exists()) {
                    return LlmModelStatusResponse.builder()
                            .modelId(modelId)
                            .loaded(false)
                            .message("Model file not found: " + modelPath)
                            .build();
                }

                // Resolve KV cache strategy
                KvCacheStrategy cacheStrategy = resolveKvCacheStrategy(kvCacheType);
                Path decoderPathObj = Path.of(modelPath);
                boolean directGguf = isDirectGgufDecoder(decoderPathObj);

                // Select and pin the execution device for this model on the dedicated lane
                long requiredLoadBytes = estimateModelLoadPeakBytes(decoderPathObj);
                int executionDevice = modelDeviceContext.selectDeviceForModel(requiredLoadBytes);
                this.modelExecutionDevice = executionDevice;
                modelDeviceContext.switchTo(executionDevice, "model-load-start");

                // Resolve model context window, hidden size, thinking controls, architecture, and chat template.
                LocalModelMetadata.ModelInfo inspected = LocalModelMetadata.inspectLocation(decoderPathObj);
                String resolvedChatTemplate = LocalModelMetadata.readChatTemplate(decoderPathObj);
                if (resolvedChatTemplate != null && resolvedChatTemplate.isBlank()) {
                    resolvedChatTemplate = null;
                }
                String architecture = null;
                int probedHiddenSize = 0;
                String artifactName = decoderPathObj.getFileName() != null
                        ? decoderPathObj.getFileName().toString() : "";
                if (directGguf) {
                    try (GGUFReader reader = new GGUFReader(decoderPathObj.toFile())) {
                        architecture = reader.getHeader().getArchitecture();
                        probedHiddenSize = reader.getHeader().getEmbeddingLength();
                        String declaredName = reader.getHeader().getModelName();
                        if (declaredName != null && !declaredName.isBlank()) {
                            artifactName = artifactName + " " + declaredName;
                        }
                    } catch (Exception e) {
                        log.debug("Could not read GGUF header metadata from '{}': {}", decoderPathObj, e.getMessage());
                    }
                } else {
                    Map<String, String> sdMeta = SameDiffMetadataReader.readMetadata(decoderPathObj);
                    if (!sdMeta.isEmpty()) {
                        architecture = SameDiffMetadataReader.extractArchitecture(sdMeta).orElse(null);
                        probedHiddenSize = SameDiffMetadataReader.extractHiddenSize(sdMeta).orElse(0);
                        String declaredName = SameDiffMetadataReader.extractModelName(sdMeta).orElse(null);
                        if (declaredName != null && !declaredName.isBlank()) {
                            artifactName = artifactName + " " + declaredName;
                        }
                    }
                }

                LlmModelSet modelSet = LlmModelSet.getModelSet(modelId);
                int[] dims = resolveModelContextAndHiddenSize(
                        inspected.contextLength(), probedHiddenSize, modelSet, decoderConfig.getMaxContextLength());
                int modelContextWindow = dims[0];
                int hiddenSize = dims[1];

                // Choose between hardware/model-aware auto-sizing (GenerationRuntimeBudget) and
                // explicit bucket/context ceilings when configured by operator properties or decoderConfig.
                boolean autoSize = shouldAutoSizeRuntimeEnvelope(cacheStrategy, this.decoderConfig);
                int kvBucket;
                int maxPrefillLength;
                int prefillChunkSize;
                if (autoSize) {
                    kvBucket = 0;
                    maxPrefillLength = 0;
                    prefillChunkSize = 0;
                } else {
                    kvBucket = computeKvBucket(modelContextWindow, hiddenSize);
                    maxPrefillLength = resolveMaxPrefillLength(kvBucket);
                    prefillChunkSize = (cacheStrategy == KvCacheStrategy.STATIC && kvBucket >= 8192 && maxPrefillLength > 2048)
                            ? 2048
                            : (cacheStrategy == KvCacheStrategy.STATIC && kvBucket >= 4096 && maxPrefillLength > 1024 ? 1024 : 0);
                }

                // Resolve model-family sampling defaults (non-thinking and thinking modes) and merge decoder overrides.
                SamplingConfig.SamplingConfigBuilder defaultBuilder = modelSamplingDefaults(
                        modelId, architecture, artifactName, GenerationMode.NON_THINKING_TEXT).toBuilder();
                SamplingConfig.SamplingConfigBuilder thinkingBuilder = modelSamplingDefaults(
                        modelId, architecture, artifactName, GenerationMode.THINKING_TEXT).toBuilder();
                if (decoderConfig.getEosTokenId() >= 0) {
                    defaultBuilder.eosTokenId(decoderConfig.getEosTokenId());
                    thinkingBuilder.eosTokenId(decoderConfig.getEosTokenId());
                }
                if (decoderConfig.getSeed() >= 0) {
                    defaultBuilder.seed(decoderConfig.getSeed());
                    thinkingBuilder.seed(decoderConfig.getSeed());
                }
                SamplingConfig defaultConfig = defaultBuilder.build();
                SamplingConfig thinkingConfig = thinkingBuilder.build();

                boolean prefixCacheEnabled = (cacheStrategy == KvCacheStrategy.STATIC
                        || cacheStrategy == KvCacheStrategy.PAGED) && isPrefixCacheEnabled();
                boolean prefixCacheDiskEnabled = prefixCacheEnabled && isPrefixCacheDiskEnabled();
                Path prefixCacheDiskDir = prefixCacheDiskEnabled ? resolvePrefixCacheDiskDir() : null;
                long prefixCacheDiskMaxBytes = Math.max(0L, Long.getLong(
                        "kompile.llm.prefixCacheDiskMaxBytes", 16L * 1024L * 1024L * 1024L));
                int prefixCacheDiskMinTokens = Math.max(0, Integer.getInteger(
                        "kompile.llm.prefixCacheDiskMinTokens", 1024));
                boolean failClosedMemoryAdmission = Boolean.getBoolean("kompile.llm.failClosedMemoryAdmission");
                int decodePipelineDepth = Math.max(1, Integer.getInteger("kompile.llm.decodePipelineDepth", 1));
                boolean pagedKvAttention = cacheStrategy == KvCacheStrategy.PAGED
                        || Boolean.getBoolean("kompile.llm.pagedKvAttention");
                int pagedKvBlockSize = Math.max(1, Integer.getInteger("kompile.llm.pagedKvBlockSize", 64));
                long fileBytesHint = 0L;
                long fileMtimeHint = 0L;
                try {
                    if (Files.isRegularFile(decoderPathObj)) {
                        fileBytesHint = Files.size(decoderPathObj);
                        fileMtimeHint = Files.getLastModifiedTime(decoderPathObj).toMillis();
                    }
                } catch (IOException ignored) {
                    // best effort
                }
                String prefixCacheModelFingerprint = "model=" + (modelId == null ? "" : modelId)
                        + "|file=" + decoderPathObj.toAbsolutePath().normalize()
                        + "|size=" + fileBytesHint + "|mtime=" + fileMtimeHint;
                GenerationPipelineConfig.GenerationPipelineConfigBuilder configBuilder = GenerationPipelineConfig.builder()
                        .decoderPath(modelPath)
                        .samplingConfig(defaultConfig)
                        .kvCacheStrategy(cacheStrategy)
                        .maxKvCacheLength(kvBucket)
                        .maxPrefillLength(maxPrefillLength)
                        .prefillChunkSize(prefillChunkSize)
                        .prefixCacheEnabled(prefixCacheEnabled)
                        .prefixCacheMaxBytes(prefixCacheEnabled ? PREFIX_CACHE_MAX_BYTES_DEFAULT : 0L)
                        .prefixCacheBlockSize(pagedKvBlockSize)
                        .prefixCacheDiskEnabled(prefixCacheDiskEnabled)
                        .prefixCacheDiskDir(prefixCacheDiskDir)
                        .prefixCacheDiskMaxBytes(prefixCacheDiskMaxBytes)
                        .prefixCacheDiskMinTokens(prefixCacheDiskMinTokens)
                        .prefixCacheModelFingerprint(prefixCacheModelFingerprint)
                        .autoSizeRuntimeEnvelope(autoSize)
                        .failClosedMemoryAdmission(failClosedMemoryAdmission)
                        .decodePipelineDepth(decodePipelineDepth)
                        .prefillLastPositionLogitsEnabled(true);
                if (directGguf) {
                    configBuilder.modelLoader(directGgufModelLoader(
                            decoderPathObj, executionDevice, pagedKvAttention, pagedKvBlockSize));
                }
                if (resolvedChatTemplate != null) {
                    configBuilder.chatTemplate(resolvedChatTemplate);
                }
                if (modelContextWindow > 0 || fileBytesHint > 0) {
                    configBuilder.modelMetadata(GenerationPipeline.ModelMetadata.empty().withGeometry(
                            modelContextWindow, 0, 0, hiddenSize, 0, 0, fileBytesHint, 0));
                }
                GenerationPipelineConfig config = configBuilder.build();

                GenerationPipeline pipeline = GenerationPipeline.create(config);
                GenerationRuntimeBudget.RuntimeEnvelope envelope = pipeline.getRuntimeEnvelope();
                int resolvedContextWindow = modelContextWindow;
                int resolvedKvBucket = kvBucket;
                if (envelope != null) {
                    if (envelope.getDeclaredContextLength() > 0) {
                        resolvedContextWindow = envelope.getDeclaredContextLength();
                    }
                    if (envelope.getMaxKvCacheLength() > 0) {
                        resolvedKvBucket = envelope.getMaxKvCacheLength();
                    }
                }

                currentPipeline.set(pipeline);
                currentModelId.set(modelId);
                currentSamplingConfig.set(defaultConfig);
                currentThinkingSamplingConfig.set(thinkingConfig);
                this.kvCacheType = kvCacheType != null ? kvCacheType : "STATIC";
                this.currentDecoderPath = modelPath;
                this.currentKvBucket = resolvedKvBucket;
                this.currentModelContextWindow = resolvedContextWindow;
                this.currentHiddenSize = hiddenSize;
                this.currentModelInfo = inspected;
                this.currentChatTemplate = resolvedChatTemplate;

                long memoryUsage = estimateMemoryUsageMb(null);

                log.info("LLM model loaded successfully: {} (device={}, memory ~{}MB, autoSize={}, kvBucket={}, maxPrefillLength={}, contextWindow={}, prefixCache={}, chatTemplate={})",
                        modelId, executionDevice, memoryUsage, autoSize, resolvedKvBucket,
                        envelope != null ? envelope.getMaxPrefillLength() : maxPrefillLength,
                        resolvedContextWindow, prefixCacheEnabled, resolvedChatTemplate != null);

                return buildStatusResponse(modelId, pipeline, true, "Model loaded successfully");
            });
        } catch (Exception e) {
            if (currentPipeline.get() == null) {
                this.modelExecutionDevice = null;
            }
            log.error("Failed to load LLM model: {}", modelId, e);
            return LlmModelStatusResponse.builder()
                    .modelId(modelId)
                    .loaded(false)
                    .message("Failed to load model: " + e.getMessage())
                    .build();
        } finally {
            modelLoading.set(false);
        }
    }

    /**
     * Unload the currently loaded model and free resources.
     */
    public synchronized LlmModelStatusResponse unloadModel() {
        String modelId = currentModelId.get();
        unloadModelInternal();
        return LlmModelStatusResponse.builder()
                .modelId(modelId)
                .loaded(false)
                .memoryUsageMb(0)
                .message(modelId != null ? "Model unloaded: " + modelId : "No model was loaded")
                .build();
    }

    private void unloadModelInternal() {
        GenerationPipeline pipeline = currentPipeline.getAndSet(null);
        String modelId = currentModelId.getAndSet(null);
        currentSamplingConfig.set(null);
        currentThinkingSamplingConfig.set(null);
        cancelRequested.set(false);
        currentDecoderPath = null;
        currentKvBucket = 0;
        currentModelContextWindow = 0;
        currentHiddenSize = 0;
        currentModelInfo = LocalModelMetadata.ModelInfo.EMPTY;
        currentChatTemplate = null;
        if (pipeline != null) {
            try {
                executeOnModelLane(() -> {
                    pipeline.close();
                    trimGpuMemoryPoolsAfterOperation();
                    return null;
                });
            } catch (Exception e) {
                log.warn("Failed to close LLM pipeline cleanly on execution lane: {}", e.getMessage());
                try {
                    pipeline.close();
                } catch (Exception ignored) {
                    // best effort
                }
            }
            log.info("Unloaded LLM model: {}", modelId);
        }
        this.modelExecutionDevice = null;
    }

    /**
     * Get the current model status.
     */
    public synchronized LlmModelStatusResponse getStatus() {
        String modelId = currentModelId.get();
        GenerationPipeline pipeline = currentPipeline.get();
        boolean loaded = pipeline != null && modelId != null;
        return buildStatusResponse(modelId, pipeline, loaded, loaded ? "Model ready" : "No model loaded");
    }

    private LlmModelStatusResponse buildStatusResponse(
            String modelId,
            GenerationPipeline pipeline,
            boolean loaded,
            String message) {
        int effectiveMaxContext = loaded
                ? effectiveExecutionContext(
                        decoderConfig.getMaxContextLength(),
                        currentModelContextWindow,
                        currentKvBucket)
                : 0;

        LlmModelStatusResponse.LlmModelStatusResponseBuilder builder = LlmModelStatusResponse.builder()
                .modelId(modelId)
                .loaded(loaded)
                .memoryUsageMb(loaded ? estimateMemoryUsageMb(null) : 0)
                .kvCacheType(loaded ? this.kvCacheType : null)
                .decoderPath(loaded ? this.currentDecoderPath : null)
                .maxContextLength(effectiveMaxContext)
                .kvBucket(loaded ? this.currentKvBucket : 0)
                .message(message);

        if (loaded) {
            LocalModelMetadata.ModelInfo info = this.currentModelInfo != null
                    ? this.currentModelInfo : LocalModelMetadata.ModelInfo.EMPTY;
            if (info.supportsImageInput() != null) {
                builder.supportsImageInput(info.supportsImageInput());
            } else {
                builder.supportsImageInput(false);
            }
            LocalModelMetadata.ThinkingControls thinking = info.thinking();
            if (thinking != null && thinking.supported()) {
                builder.thinkingVariants(thinking.values());
                if (!thinking.labels().isEmpty()) {
                    builder.thinkingLabels(thinking.labels());
                }
                if (!thinking.defaultValue().isBlank()) {
                    builder.defaultThinking(thinking.defaultValue());
                }
                if (thinking.toggleArgument() != null) {
                    builder.thinkingToggleArgument(thinking.toggleArgument());
                }
                if (thinking.effortArgument() != null) {
                    builder.thinkingEffortArgument(thinking.effortArgument());
                }
            }
            if (this.currentModelContextWindow > 0) {
                builder.declaredContextLength(this.currentModelContextWindow);
            }
            if (pipeline != null) {
                GenerationRuntimeBudget.RuntimeEnvelope envelope = pipeline.getRuntimeEnvelope();
                if (envelope != null) {
                    if (envelope.getDeclaredContextLength() > 0) {
                        builder.declaredContextLength(envelope.getDeclaredContextLength());
                    }
                    if (envelope.getMaxPrefillLength() > 0) {
                        builder.maxPrefillLength(envelope.getMaxPrefillLength());
                    }
                    if (envelope.getMaxKvCacheLength() > 0) {
                        builder.maxKvCacheLength(envelope.getMaxKvCacheLength());
                    }
                    if (envelope.getPrefillChunkSize() > 0) {
                        builder.prefillChunkSize(envelope.getPrefillChunkSize());
                    }
                    if (envelope.getSizingMode() != null) {
                        builder.sizingMode(envelope.getSizingMode().name().toLowerCase(Locale.ROOT));
                    }
                    if (envelope.getSummary() != null && !envelope.getSummary().isBlank()) {
                        builder.runtimeSizingSummary(envelope.getSummary());
                    }
                    if (envelope.estimatedTotalMemoryBytes() > 0) {
                        builder.estimatedMemoryBytes(envelope.estimatedTotalMemoryBytes());
                    }
                    if (envelope.getAvailableMemoryBytes() > 0) {
                        builder.availableMemoryBytes(envelope.getAvailableMemoryBytes());
                    }
                } else {
                    int maxPrefill = pipeline.getEffectiveMaxPrefillLength();
                    int maxKv = pipeline.getEffectiveMaxKvCacheLength();
                    int prefillChunk = pipeline.getEffectivePrefillChunkSize();
                    if (maxPrefill > 0) builder.maxPrefillLength(maxPrefill);
                    if (maxKv > 0) builder.maxKvCacheLength(maxKv);
                    if (prefillChunk > 0) builder.prefillChunkSize(prefillChunk);
                }
                var pool = pipeline.getPrefixBlockPool();
                builder.prefixCacheStats(pool != null ? pool.toStatsMap() : Map.of("enabled", false));
                AutoFitAdmissionPlanner.AdmissionReceipt receipt = pipeline.getAdmissionReceipt();
                if (receipt != null) {
                    Map<String, Object> receiptMap = new LinkedHashMap<>();
                    receiptMap.put("admitted", receipt.isAdmitted());
                    if (receipt.getRefusalReason() != null && !receipt.getRefusalReason().isBlank()) {
                        receiptMap.put("refusalReason", receipt.getRefusalReason());
                    }
                    receiptMap.put("contextTokens", receipt.getContextTokens());
                    receiptMap.put("parallelStreams", receipt.getParallelStreams());
                    receiptMap.put("promptCacheBytes", receipt.getPromptCacheBytes());
                    receiptMap.put("totalRequiredBytes", receipt.getTotalRequiredBytes());
                    receiptMap.put("availableDeviceBytes", receipt.getAvailableDeviceBytes());
                    receiptMap.put("headroomBytes", receipt.getHeadroomBytes());
                    builder.admissionReceipt(receiptMap);
                }
                builder.decodePipelineDepth(Math.max(1, Integer.getInteger("kompile.llm.decodePipelineDepth", 1)));
            }
            SamplingConfig sc = currentSamplingConfig.get();
            if (sc != null && sc.getMaxNewTokens() > 0) {
                builder.maxOutputTokens(sc.getMaxNewTokens());
            }
        }
        return builder.build();
    }

    /**
     * Capture the effective, read-only execution configuration for one request. This uses
     * the same preset/default resolution and stop-sequence fallback as generation itself,
     * while the service monitor prevents a concurrent load or configuration update from
     * producing a torn snapshot.
     */
    public synchronized ExecutionConfigurationSnapshot snapshotExecutionConfiguration(
            LlmGenerateRequest request) {
        SamplingConfig sampling = buildSamplingConfig(request, currentSamplingConfig.get(), this.decoderConfig);

        Map<String, Object> resolvedSampling = new LinkedHashMap<>();
        resolvedSampling.put("temperature", sampling.getTemperature());
        resolvedSampling.put("topK", sampling.getTopK());
        resolvedSampling.put("topP", sampling.getTopP());
        resolvedSampling.put("repetitionPenalty", sampling.getRepetitionPenalty());
        resolvedSampling.put("doSample", sampling.isDoSample());
        resolvedSampling.put("maxNewTokens", sampling.getMaxNewTokens());
        resolvedSampling.put("minNewTokens", sampling.getMinNewTokens());
        resolvedSampling.put("frequencyPenalty", sampling.getFrequencyPenalty());
        resolvedSampling.put("presencePenalty", sampling.getPresencePenalty());
        resolvedSampling.put("seed", sampling.getSeed());
        resolvedSampling.put("eosTokenId", sampling.getEosTokenId());
        resolvedSampling.put("padTokenId", sampling.getPadTokenId());

        DecoderConfigRequest decoder = this.decoderConfig;
        Map<String, Object> decoderSnapshot = new LinkedHashMap<>();
        decoderSnapshot.put("eosTokenId", decoder.getEosTokenId());
        decoderSnapshot.put("maxContextLength", decoder.getMaxContextLength());
        decoderSnapshot.put("minNewTokens", decoder.getMinNewTokens());
        decoderSnapshot.put("stopSequences", immutableList(decoder.getStopSequences()));
        decoderSnapshot.put("seed", decoder.getSeed());
        decoderSnapshot.put("frequencyPenalty", decoder.getFrequencyPenalty());
        decoderSnapshot.put("presencePenalty", decoder.getPresencePenalty());
        decoderSnapshot.put("numHeads", decoder.getNumHeads());
        decoderSnapshot.put("headDim", decoder.getHeadDim());
        decoderSnapshot.put("numKvLayers", decoder.getNumKvLayers());

        Map<String, Object> requested = new LinkedHashMap<>();
        requested.put("maxTokens", request.getMaxTokens());
        requested.put("minTokens", request.getMinTokens());
        requested.put("frequencyPenalty", request.getFrequencyPenalty());
        requested.put("presencePenalty", request.getPresencePenalty());
        requested.put("temperature", request.getTemperature());
        requested.put("topK", request.getTopK());
        requested.put("topP", request.getTopP());
        requested.put("repetitionPenalty", request.getRepetitionPenalty());
        requested.put("doSample", request.isDoSample());
        requested.put("presetName", request.getPresetName());
        requested.put("seed", request.getSeed());
        requested.put("stopSequences", immutableList(request.getStopSequences()));

        SpeculativeDecodingConfig speculative = this.speculativeConfig;
        Map<String, Object> speculativeSnapshot = new LinkedHashMap<>();
        speculativeSnapshot.put("enabled", speculative.isEnabled());
        speculativeSnapshot.put("ngramSize", speculative.getNgramSize());
        speculativeSnapshot.put("maxSpeculativeTokens", speculative.getMaxSpeculativeTokens());
        speculativeSnapshot.put("useDraftModel", speculative.isUseDraftModel());
        speculativeSnapshot.put("draftModelId", speculative.getDraftModelId());

        return new ExecutionConfigurationSnapshot(
                currentModelId.get(), currentDecoderPath,
                resolvedSampling, effectiveStopSequences(request),
                kvCacheType, currentKvBucket,
                effectiveExecutionContext(decoder.getMaxContextLength(),
                        currentModelContextWindow, currentKvBucket),
                currentModelContextWindow, currentHiddenSize, decoderSnapshot,
                requested, speculativeSnapshot);
    }

    // ==================== Text Generation ====================

    /**
     * Generate text synchronously.
     *
     * @param request generation parameters
     * @return generation response with metrics
     */
    public synchronized LlmGenerateResponse generate(LlmGenerateRequest request) {
        GenerationPipeline pipeline = currentPipeline.get();
        if (pipeline == null) {
            return LlmGenerateResponse.builder()
                    .generatedText("")
                    .finishReason("error")
                    .build();
        }

        if (generating.getAndSet(true)) {
            return LlmGenerateResponse.builder()
                    .generatedText("")
                    .finishReason("error")
                    .build();
        }
        cancelRequested.set(false);

        try {
            int maxTokens = request.getMaxTokens();
            long startTime = System.currentTimeMillis();
            SamplingConfig requestSampling = buildSamplingConfig(
                    request, currentSamplingConfig.get(), this.decoderConfig);

            GenerationResult result = executeOnModelLane(() -> generateWithOptionalContinuation(
                    pipeline, request.getPrompt(), maxTokens, requestSampling));

            long totalTime = System.currentTimeMillis() - startTime;
            String generatedText = result.getText();

            // Apply stop sequences if configured
            List<String> stopSequences = effectiveStopSequences(request);
            if (stopSequences != null && !stopSequences.isEmpty() && generatedText != null) {
                generatedText = applyStopSequences(generatedText, stopSequences);
            }

            int promptTokens = Math.max(0, result.getPromptTokenCount());
            int completionTokens = Math.max(0, result.getGeneratedTokenCount());
            int totalTokens = result.getTotalTokenCount() > 0
                    ? result.getTotalTokenCount()
                    : promptTokens + completionTokens;

            String finishReason = cancelRequested.get()
                    ? "cancelled"
                    : (result.getFinishReason() != null ? result.getFinishReason().name() : "completed");

            return LlmGenerateResponse.builder()
                    .generatedText(generatedText)
                    .tokensPerSecond(result.getTokensPerSecond())
                    .firstTokenLatencyMs(result.getFirstTokenLatencyMs())
                    .promptTokens(promptTokens)
                    .completionTokens(completionTokens)
                    .totalTokens(totalTokens)
                    .finishReason(finishReason)
                    .totalTimeMs(totalTime)
                    .build();

        } catch (Exception e) {
            log.error("Text generation failed", e);
            return LlmGenerateResponse.builder()
                    .generatedText("")
                    .finishReason("error: " + e.getMessage())
                    .build();
        } finally {
            generating.set(false);
            trimGpuMemoryPoolsOnLane();
        }
    }

    /**
     * Generate text with streaming via callback. Each token is sent to the callback
     * as it is generated.
     *
     * @param request      generation parameters
     * @param tokenCallback callback invoked for each generated token
     * @return final generation response with metrics
     */
    public synchronized LlmGenerateResponse generateStreaming(LlmGenerateRequest request, Consumer<String> tokenCallback) {
        GenerationPipeline pipeline = currentPipeline.get();
        if (pipeline == null) {
            return LlmGenerateResponse.builder()
                    .generatedText("")
                    .finishReason("error: no model loaded")
                    .build();
        }

        if (generating.getAndSet(true)) {
            return LlmGenerateResponse.builder()
                    .generatedText("")
                    .finishReason("error: generation already in progress")
                    .build();
        }
        cancelRequested.set(false);

        try {
            int maxTokens = request.getMaxTokens();
            long startTime = System.currentTimeMillis();
            StringBuilder fullText = new StringBuilder();
            AtomicInteger tokenCount = new AtomicInteger(0);
            AtomicLong firstTokenLatencyMs = new AtomicLong(0L);
            AtomicBoolean stoppedBySequence = new AtomicBoolean(false);
            List<String> stopSequences = effectiveStopSequences(request);
            SamplingConfig requestSampling = buildSamplingConfig(
                    request, currentSamplingConfig.get(), this.decoderConfig);

            executeOnModelLane(() -> {
                SamplingConfig previousSampling = pipeline.getSamplingConfig();
                pipeline.setSamplingConfig(requestSampling);
                try {
                    pipeline.generateStream(
                            request.getPrompt(),
                            maxTokens,
                            token -> {
                                if (token == null || stoppedBySequence.get() || cancelRequested.get()) {
                                    return;
                                }
                                if (tokenCount.incrementAndGet() == 1) {
                                    firstTokenLatencyMs.set(System.currentTimeMillis() - startTime);
                                }
                                int beforeLen = fullText.length();
                                fullText.append(token);
                                if (stopSequences != null && !stopSequences.isEmpty()) {
                                    String truncated = applyStopSequences(fullText.toString(), stopSequences);
                                    if (truncated.length() < fullText.length()) {
                                        stoppedBySequence.set(true);
                                        fullText.setLength(truncated.length());
                                        if (truncated.length() > beforeLen && tokenCallback != null) {
                                            tokenCallback.accept(truncated.substring(beforeLen));
                                        }
                                        pipeline.cancelActiveGeneration();
                                        return;
                                    }
                                }
                                if (tokenCallback != null) {
                                    tokenCallback.accept(token);
                                }
                            }
                    );
                } finally {
                    pipeline.setSamplingConfig(previousSampling);
                }
                return null;
            });

            long totalTime = System.currentTimeMillis() - startTime;
            int generatedTokens = tokenCount.get();
            double tps = totalTime > 0 ? generatedTokens * 1000.0 / totalTime : 0.0;
            String finishReason;
            if (cancelRequested.get() && !stoppedBySequence.get()) {
                finishReason = "cancelled";
            } else if (stoppedBySequence.get()) {
                finishReason = "stop";
            } else if (maxTokens > 0 && generatedTokens >= maxTokens) {
                finishReason = "length";
            } else {
                finishReason = "completed";
            }

            return LlmGenerateResponse.builder()
                    .generatedText(fullText.toString())
                    .tokensPerSecond(tps)
                    .firstTokenLatencyMs(firstTokenLatencyMs.get())
                    .completionTokens(generatedTokens)
                    .totalTokens(generatedTokens)
                    .totalTimeMs(totalTime)
                    .finishReason(finishReason)
                    .build();

        } catch (Exception e) {
            log.error("Streaming text generation failed", e);
            return LlmGenerateResponse.builder()
                    .generatedText("")
                    .finishReason("error: " + e.getMessage())
                    .build();
        } finally {
            generating.set(false);
            trimGpuMemoryPoolsOnLane();
        }
    }

    /**
     * Structured chat using the loaded model's native Jinja chat template, supporting
     * templateArguments (thinking/reasoning controls), reasoningContent splitting, and native
     * tool calls. Falls back to {@link #chat(ChatRequest, ChatTemplateService)} when the loaded
     * model declares no chat template.
     */
    public synchronized ChatResponse chatStructured(
            List<ChatMessage> messages,
            List<Map<String, Object>> tools,
            String toolChoice,
            Map<String, Object> templateArguments,
            LlmGenerateRequest samplingRequest,
            ChatTemplateService fallbackTemplateService) {
        return chatStructuredInternal(
                messages, tools, toolChoice, templateArguments, samplingRequest, fallbackTemplateService, null);
    }

    /**
     * Structured chat with live incremental token streaming through the loaded model's native
     * Jinja chat template. Falls back to {@link #chatStreaming(ChatRequest, ChatTemplateService, Consumer)}
     * when the loaded model declares no chat template.
     */
    public synchronized ChatResponse chatStructuredStreaming(
            List<ChatMessage> messages,
            List<Map<String, Object>> tools,
            String toolChoice,
            Map<String, Object> templateArguments,
            LlmGenerateRequest samplingRequest,
            ChatTemplateService fallbackTemplateService,
            Consumer<String> deltaCallback) {
        return chatStructuredInternal(
                messages, tools, toolChoice, templateArguments, samplingRequest, fallbackTemplateService, deltaCallback);
    }

    private ChatResponse chatStructuredInternal(
            List<ChatMessage> messages,
            List<Map<String, Object>> tools,
            String toolChoice,
            Map<String, Object> templateArguments,
            LlmGenerateRequest samplingRequest,
            ChatTemplateService fallbackTemplateService,
            Consumer<String> deltaCallback) {
        if (messages == null || messages.isEmpty()) {
            return ChatResponse.builder()
                    .assistantMessage("")
                    .finishReason("error: no messages provided")
                    .build();
        }
        GenerationPipeline pipeline = currentPipeline.get();
        if (pipeline == null) {
            return ChatResponse.builder()
                    .assistantMessage("")
                    .finishReason("error: no model loaded")
                    .build();
        }
        if (currentChatTemplate == null || currentChatTemplate.isBlank()) {
            ChatRequest fallback = ChatRequest.builder()
                    .messages(messages)
                    .maxTokens(samplingRequest.getMaxTokens())
                    .temperature(samplingRequest.getTemperature())
                    .topK(samplingRequest.getTopK())
                    .topP(samplingRequest.getTopP())
                    .repetitionPenalty(samplingRequest.getRepetitionPenalty())
                    .doSample(samplingRequest.isDoSample())
                    .presetName(samplingRequest.getPresetName())
                    .stopSequences(samplingRequest.getStopSequences())
                    .build();
            return deltaCallback != null
                    ? chatStreaming(fallback, fallbackTemplateService, deltaCallback)
                    : chat(fallback, fallbackTemplateService);
        }
        if (generating.getAndSet(true)) {
            return ChatResponse.builder()
                    .assistantMessage("")
                    .finishReason("error: generation already in progress")
                    .build();
        }
        cancelRequested.set(false);
        try {
            long startTime = System.currentTimeMillis();
            int maxTokens = samplingRequest.getMaxTokens() > 0 ? samplingRequest.getMaxTokens() : 256;
            SamplingConfig modeDefaults = selectModeSamplingDefaults(templateArguments);
            SamplingConfig requestSampling = buildSamplingConfig(
                    samplingRequest, modeDefaults, this.decoderConfig);

            List<ChatTemplate.Message> nativeMessages = new ArrayList<>(messages.size());
            for (ChatMessage msg : messages) {
                if (msg == null) continue;
                String role = msg.getRole() == null || msg.getRole().isBlank()
                        ? "user" : msg.getRole().trim().toLowerCase(Locale.ROOT);
                nativeMessages.add(new ChatTemplate.Message(role, msg.getContent() == null ? "" : msg.getContent()));
            }
            List<ChatTemplate.Tool> nativeTools = toNativeTools(tools);
            ChatTemplate.ToolChoice nativeToolChoice = parseToolChoice(toolChoice, !nativeTools.isEmpty());

            ChatTemplate.Request nativeRequest = ChatTemplate.Request.builder()
                    .messages(nativeMessages)
                    .tools(nativeTools)
                    .addGenerationPrompt(true)
                    .toolDefinitionFormat(ChatTemplate.ToolDefinitionFormat.STANDARD)
                    .toolCallFormat(ChatTemplate.ToolCallFormat.NATIVE)
                    .toolChoice(nativeToolChoice)
                    .templateArguments(templateArguments == null ? Map.of() : templateArguments)
                    .build();

            List<String> stopSequences = effectiveStopSequences(samplingRequest);
            AtomicBoolean stoppedBySequence = new AtomicBoolean(false);
            ChatGenerationResult result = executeOnModelLane(() -> {
                if (deltaCallback == null) {
                    return pipeline.generateChat(nativeRequest, maxTokens, requestSampling);
                }
                StringBuilder streamedRaw = new StringBuilder();
                return pipeline.generateChatStream(
                        nativeRequest,
                        maxTokens,
                        requestSampling,
                        delta -> {
                            if (delta == null || delta.isEmpty() || stoppedBySequence.get() || cancelRequested.get()) {
                                return;
                            }
                            int beforeLen = streamedRaw.length();
                            streamedRaw.append(delta);
                            if (stopSequences != null && !stopSequences.isEmpty()) {
                                String truncated = applyStopSequences(streamedRaw.toString(), stopSequences);
                                if (truncated.length() < streamedRaw.length()) {
                                    stoppedBySequence.set(true);
                                    streamedRaw.setLength(truncated.length());
                                    if (truncated.length() > beforeLen) {
                                        deltaCallback.accept(truncated.substring(beforeLen));
                                    }
                                    pipeline.cancelActiveGeneration();
                                    return;
                                }
                            }
                            deltaCallback.accept(delta);
                        },
                        () -> cancelRequested.get() || stoppedBySequence.get());
            });
            long totalTime = System.currentTimeMillis() - startTime;

            String content = result.getContent() != null ? result.getContent() : "";
            String reasoning = result.getReasoningContent() != null ? result.getReasoningContent() : "";
            List<Map<String, Object>> parsedToolCalls = toOpenAiToolCalls(result.getToolCalls());
            if (content.isBlank() && reasoning.isBlank() && parsedToolCalls.isEmpty() && result.getRawText() != null) {
                content = result.getRawText();
            }

            if (stopSequences != null && !stopSequences.isEmpty() && !content.isEmpty()) {
                content = applyStopSequences(content, stopSequences);
            }

            GenerationResult gen = result.getGeneration();
            int promptTokens = gen != null ? Math.max(0, gen.getPromptTokenCount()) : 0;
            int completionTokens = gen != null ? Math.max(0, gen.getGeneratedTokenCount()) : 0;
            int totalTokens = gen != null && gen.getTotalTokenCount() > 0
                    ? gen.getTotalTokenCount() : promptTokens + completionTokens;
            double tps = gen != null ? gen.getTokensPerSecond() : 0.0;
            String finishReason;
            if (cancelRequested.get() && !stoppedBySequence.get()) {
                finishReason = "cancelled";
            } else if (stoppedBySequence.get()) {
                finishReason = "stop";
            } else if (!parsedToolCalls.isEmpty()) {
                finishReason = "tool_calls";
            } else if (gen != null && gen.getFinishReason() != null) {
                finishReason = gen.getFinishReason().name();
            } else {
                finishReason = "completed";
            }

            return ChatResponse.builder()
                    .assistantMessage(content)
                    .reasoningContent(reasoning.isEmpty() ? null : reasoning)
                    .toolCalls(parsedToolCalls.isEmpty() ? null : parsedToolCalls)
                    .tokensPerSecond(tps)
                    .promptTokens(promptTokens)
                    .completionTokens(completionTokens)
                    .totalTokens(totalTokens)
                    .finishReason(finishReason)
                    .totalTimeMs(totalTime)
                    .build();
        } catch (Exception e) {
            log.error("Structured chat generation failed", e);
            return ChatResponse.builder()
                    .assistantMessage("")
                    .finishReason("error: " + e.getMessage())
                    .build();
        } finally {
            generating.set(false);
            trimGpuMemoryPoolsOnLane();
        }
    }

    /**
     * Chat: format messages using a chat template, then generate a response.
     */
    public ChatResponse chat(ChatRequest request, ChatTemplateService chatTemplateService) {
        if (request.getMessages() == null || request.getMessages().isEmpty()) {
            return ChatResponse.builder()
                    .assistantMessage("")
                    .finishReason("error: no messages provided")
                    .build();
        }

        String formattedPrompt = chatTemplateService.format(request.getMessages(), request.getChatTemplate());

        LlmGenerateRequest genRequest = LlmGenerateRequest.builder()
                .prompt(formattedPrompt)
                .maxTokens(request.getMaxTokens())
                .temperature(request.getTemperature())
                .topK(request.getTopK())
                .topP(request.getTopP())
                .repetitionPenalty(request.getRepetitionPenalty())
                .doSample(request.isDoSample())
                .presetName(request.getPresetName())
                .stopSequences(request.getStopSequences())
                .build();

        LlmGenerateResponse response = generate(genRequest);

        return ChatResponse.builder()
                .assistantMessage(response.getGeneratedText())
                .formattedPrompt(formattedPrompt)
                .tokensPerSecond(response.getTokensPerSecond())
                .promptTokens(response.getPromptTokens())
                .completionTokens(response.getCompletionTokens())
                .totalTokens(response.getTotalTokens())
                .finishReason(response.getFinishReason())
                .totalTimeMs(response.getTotalTimeMs())
                .build();
    }

    /**
     * Chat with streaming: format messages using a chat template, then stream tokens.
     */
    public ChatResponse chatStreaming(ChatRequest request, ChatTemplateService chatTemplateService, Consumer<String> tokenCallback) {
        if (request.getMessages() == null || request.getMessages().isEmpty()) {
            return ChatResponse.builder()
                    .assistantMessage("")
                    .finishReason("error: no messages provided")
                    .build();
        }

        String formattedPrompt = chatTemplateService.format(request.getMessages(), request.getChatTemplate());

        LlmGenerateRequest genRequest = LlmGenerateRequest.builder()
                .prompt(formattedPrompt)
                .maxTokens(request.getMaxTokens())
                .temperature(request.getTemperature())
                .topK(request.getTopK())
                .topP(request.getTopP())
                .repetitionPenalty(request.getRepetitionPenalty())
                .doSample(request.isDoSample())
                .presetName(request.getPresetName())
                .stopSequences(request.getStopSequences())
                .build();

        LlmGenerateResponse response = generateStreaming(genRequest, tokenCallback);

        return ChatResponse.builder()
                .assistantMessage(response.getGeneratedText())
                .formattedPrompt(formattedPrompt)
                .tokensPerSecond(response.getTokensPerSecond())
                .promptTokens(response.getPromptTokens())
                .completionTokens(response.getCompletionTokens())
                .totalTokens(response.getTotalTokens())
                .finishReason(response.getFinishReason())
                .totalTimeMs(response.getTotalTimeMs())
                .build();
    }

    /**
     * Generate text for multiple prompts sequentially.
     */
    public BatchGenerateResponse generateBatch(BatchGenerateRequest request) {
        long startTime = System.currentTimeMillis();
        List<LlmGenerateResponse> results = new ArrayList<>();
        int successCount = 0;
        int errorCount = 0;

        for (String prompt : request.getPrompts()) {
            LlmGenerateRequest genRequest = LlmGenerateRequest.builder()
                    .prompt(prompt)
                    .maxTokens(request.getMaxTokens())
                    .temperature(request.getTemperature())
                    .topK(request.getTopK())
                    .topP(request.getTopP())
                    .repetitionPenalty(request.getRepetitionPenalty())
                    .doSample(request.isDoSample())
                    .presetName(request.getPresetName())
                    .build();

            LlmGenerateResponse response = generate(genRequest);
            results.add(response);

            if (response.getFinishReason() != null && response.getFinishReason().startsWith("error")) {
                errorCount++;
            } else {
                successCount++;
            }
        }

        long totalTime = System.currentTimeMillis() - startTime;

        return BatchGenerateResponse.builder()
                .results(results)
                .totalTimeMs(totalTime)
                .successCount(successCount)
                .errorCount(errorCount)
                .build();
    }

    /**
     * Cooperatively cancel any ongoing generation.
     *
     * <p>Sets the cancellation flag and notifies the active {@link GenerationPipeline} without
     * prematurely clearing {@link #isGenerating()}; the in-flight generation clears
     * {@code generating} once its execution unwinds.</p>
     */
    public void cancelGeneration() {
        cancelRequested.set(true);
        GenerationPipeline pipeline = currentPipeline.get();
        if (pipeline != null) {
            pipeline.cancelActiveGeneration();
        }
    }

    /**
     * Whether cooperative cancellation has been requested for the active generation.
     */
    public boolean isCancelRequested() {
        return cancelRequested.get();
    }

    /**
     * Check if generation is currently in progress.
     */
    public boolean isGenerating() {
        return generating.get();
    }

    // ==================== Decoder Configuration ====================

    /**
     * Update decoder configuration.
     */
    public synchronized DecoderConfigRequest updateDecoderConfig(DecoderConfigRequest config) {
        this.decoderConfig = config;
        log.info("Updated decoder config: eosTokenId={}, maxContextLength={}, seed={}, " +
                        "frequencyPenalty={}, presencePenalty={}, minNewTokens={}, stopSequences={}",
                config.getEosTokenId(), config.getMaxContextLength(), config.getSeed(),
                config.getFrequencyPenalty(), config.getPresencePenalty(),
                config.getMinNewTokens(),
                config.getStopSequences() != null ? config.getStopSequences().size() : 0);
        return this.decoderConfig;
    }

    /**
     * Get the current decoder configuration.
     */
    public synchronized DecoderConfigRequest getDecoderConfig() {
        return this.decoderConfig;
    }

    // ==================== Pipeline Info ====================

    /**
     * Get detailed pipeline information for the currently loaded model.
     */
    public PipelineInfoResponse getPipelineInfo() {
        String modelId = currentModelId.get();
        GenerationPipeline pipeline = currentPipeline.get();
        boolean loaded = pipeline != null && modelId != null;

        PipelineInfoResponse.PipelineInfoResponseBuilder builder = PipelineInfoResponse.builder()
                .loaded(loaded)
                .modelId(modelId)
                .decoderPath(currentDecoderPath)
                .kvCacheStrategy(this.kvCacheType)
                .memoryUsageMb(loaded ? estimateMemoryUsageMb(null) : 0)
                .decoderConfig(this.decoderConfig)
                .speculativeConfig(this.speculativeConfig);

        if (loaded) {
            ModelIOConfig ioConfig = pipeline.getIoConfig();
            if (ioConfig != null) {
                builder.logitsOutputName(ioConfig.getLogitsOutputName());
                if (ioConfig.getKvCacheNames() != null) {
                    builder.kvCacheKeyNames(ioConfig.getKvCacheNames().keyNames);
                    builder.kvCacheValueNames(ioConfig.getKvCacheNames().valueNames);
                }
            }
            SameDiff decoder = pipeline.getDecoder();
            if (decoder != null) {
                builder.inputNames(decoder.inputs() != null ? new ArrayList<>(decoder.inputs()) : List.of());
                builder.outputNames(decoder.outputs() != null ? new ArrayList<>(decoder.outputs()) : List.of());
            }

            // Build current sampling config snapshot
            SamplingConfig sc = currentSamplingConfig.get();
            if (sc != null) {
                Map<String, Object> samplingSnapshot = new LinkedHashMap<>();
                samplingSnapshot.put("temperature", sc.getTemperature());
                samplingSnapshot.put("topK", sc.getTopK());
                samplingSnapshot.put("topP", sc.getTopP());
                samplingSnapshot.put("repetitionPenalty", sc.getRepetitionPenalty());
                samplingSnapshot.put("doSample", sc.isDoSample());
                samplingSnapshot.put("maxNewTokens", sc.getMaxNewTokens());
                builder.currentSamplingConfig(samplingSnapshot);
            }

            builder.message("Pipeline active");
        } else {
            builder.message("No pipeline loaded");
        }

        return builder.build();
    }

    // ==================== Speculative Decoding ====================

    /**
     * Update speculative decoding configuration.
     */
    public synchronized SpeculativeDecodingConfig updateSpeculativeConfig(SpeculativeDecodingConfig config) {
        this.speculativeConfig = config;

        // Apply speculative decoding system properties
        if (config.isEnabled()) {
            System.setProperty("samediff.llm.speculative.enabled", "true");
            System.setProperty("samediff.llm.speculative.ngram.size", String.valueOf(config.getNgramSize()));
            System.setProperty("samediff.llm.speculative.max.tokens", String.valueOf(config.getMaxSpeculativeTokens()));
        } else {
            System.setProperty("samediff.llm.speculative.enabled", "false");
        }

        log.info("Updated speculative decoding config: enabled={}, ngramSize={}, maxTokens={}",
                config.isEnabled(), config.getNgramSize(), config.getMaxSpeculativeTokens());

        return this.speculativeConfig;
    }

    /**
     * Get current speculative decoding configuration.
     */
    public synchronized SpeculativeDecodingConfig getSpeculativeConfig() {
        return this.speculativeConfig;
    }

    // ==================== Sampling Presets ====================

    /**
     * Get available sampling presets.
     */
    public List<Map<String, Object>> getSamplingPresets() {
        List<Map<String, Object>> presets = new ArrayList<>();

        Map<String, Object> greedy = new LinkedHashMap<>();
        greedy.put("name", "greedy");
        greedy.put("displayName", "Greedy");
        greedy.put("description", "Deterministic, always picks most likely token. Best for factual/structured output.");
        greedy.put("temperature", 0.0);
        greedy.put("topK", 0);
        greedy.put("topP", 1.0);
        greedy.put("repetitionPenalty", 1.0);
        greedy.put("doSample", false);
        presets.add(greedy);

        Map<String, Object> defaultPreset = new LinkedHashMap<>();
        defaultPreset.put("name", "default");
        defaultPreset.put("displayName", "Default");
        defaultPreset.put("description", "Balanced sampling with moderate randomness.");
        defaultPreset.put("temperature", 0.7);
        defaultPreset.put("topK", 50);
        defaultPreset.put("topP", 0.9);
        defaultPreset.put("repetitionPenalty", 1.1);
        defaultPreset.put("doSample", true);
        presets.add(defaultPreset);

        Map<String, Object> creative = new LinkedHashMap<>();
        creative.put("name", "creative");
        creative.put("displayName", "Creative");
        creative.put("description", "High randomness for creative/imaginative text generation.");
        creative.put("temperature", 0.9);
        creative.put("topK", 50);
        creative.put("topP", 0.95);
        creative.put("repetitionPenalty", 1.0);
        creative.put("doSample", true);
        presets.add(creative);

        Map<String, Object> precise = new LinkedHashMap<>();
        precise.put("name", "precise");
        precise.put("displayName", "Precise");
        precise.put("description", "Low randomness for accurate, focused output.");
        precise.put("temperature", 0.3);
        precise.put("topK", 0);
        precise.put("topP", 0.85);
        precise.put("repetitionPenalty", 1.0);
        precise.put("doSample", true);
        presets.add(precise);

        return presets;
    }

    // ==================== Internal Helpers ====================

    /**
     * Generate through retained in-graph KV when the requested output is larger than one
     * bounded decode chunk. The session owns the total output ceiling; continuation calls
     * only divide that ceiling and never re-prefill or silently increase it.
     */
    private GenerationResult generateWithOptionalContinuation(
            GenerationPipeline pipeline,
            String prompt,
            int maxTokens,
            SamplingConfig requestSampling) {
        int chunkTokens = continuationChunkTokens(maxTokens);
        boolean supportsContinuation = currentDecoderPath != null
                && currentDecoderPath.toLowerCase(Locale.ROOT).endsWith(".gguf");
        if (!supportsContinuation || maxTokens <= chunkTokens) {
            return pipeline.generate(prompt, maxTokens, requestSampling);
        }

        SamplingConfig previousSampling = pipeline.getSamplingConfig();
        pipeline.setSamplingConfig(requestSampling);
        long startedAt = System.currentTimeMillis();
        try (GenerationPipeline.GenerationSession session =
                     pipeline.startSession(prompt, maxTokens)) {
            int firstBudget = Math.min(chunkTokens, session.getRemainingCapacity());
            GenerationResult first = session.generate(firstBudget);
            GenerationResult last = first;
            int chunks = 1;

            while (last.isTruncated()
                    && !session.isEosReached()
                    && session.getRemainingCapacity() > 0
                    && !cancelRequested.get()) {
                int nextBudget = Math.min(chunkTokens, session.getRemainingCapacity());
                last = session.continueGeneration(nextBudget);
                chunks++;
            }
            if (cancelRequested.get()) {
                session.cancel();
            }

            int[] allTokens = session.getAllTokens();
            long elapsedMs = System.currentTimeMillis() - startedAt;
            GenerationResult.FinishReason finishReason = cancelRequested.get()
                    ? GenerationResult.FinishReason.CANCELLED
                    : last.getFinishReason();
            log.info("Completed retained-KV generation in {} chunk(s): generated={}, finishReason={}, "
                            + "remainingCapacity={}",
                    chunks, allTokens.length, finishReason, session.getRemainingCapacity());
            return GenerationResult.builder()
                    .text(session.getFullText())
                    .tokenIds(allTokens)
                    .generatedTokenCount(allTokens.length)
                    .promptTokenCount(first.getPromptTokenCount())
                    .totalTokenCount(first.getPromptTokenCount() + allTokens.length)
                    .finishReason(finishReason)
                    .firstTokenLatencyMs(first.getFirstTokenLatencyMs())
                    .generationTimeMs(elapsedMs)
                    .tokensPerSecond(elapsedMs > 0 ? allTokens.length * 1000.0 / elapsedMs : 0.0)
                    .decodeTokensPerSecond(last.getDecodeTokensPerSecond())
                    .steadyStateTokensPerSecond(last.getSteadyStateTokensPerSecond())
                    .lateSteadyStateTokensPerSecond(last.getLateSteadyStateTokensPerSecond())
                    .sessionId(session.getSessionId())
                    .build();
        } finally {
            pipeline.setSamplingConfig(previousSampling);
        }
    }

    static int continuationChunkTokens(int maxTokens) {
        String raw = System.getProperty(CONTINUATION_CHUNK_TOKENS_PROP);
        int configured = CONTINUATION_CHUNK_TOKENS_DEFAULT;
        if (raw != null && !raw.isBlank()) {
            try {
                configured = Integer.parseInt(raw.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        CONTINUATION_CHUNK_TOKENS_PROP + " must be a positive integer: " + raw, e);
            }
        }
        return validateContinuationChunkTokens(configured, maxTokens);
    }

    static int validateContinuationChunkTokens(int configured, int maxTokens) {
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("maxTokens must be positive: " + maxTokens);
        }
        if (configured <= 0) {
            throw new IllegalArgumentException(
                    CONTINUATION_CHUNK_TOKENS_PROP + " must be positive: " + configured);
        }
        return Math.min(configured, maxTokens);
    }

    /**
     * Build SamplingConfig from a generate request, respecting presets while retaining
     * tokenizer-specific EOS/pad IDs and other pipeline defaults.
     */
    static SamplingConfig buildSamplingConfig(
            LlmGenerateRequest request,
            SamplingConfig defaults) {
        return buildSamplingConfig(request, defaults, null);
    }

    static SamplingConfig buildSamplingConfig(
            LlmGenerateRequest request,
            SamplingConfig defaults,
            DecoderConfigRequest decoder) {
        Objects.requireNonNull(request, "request");
        SamplingConfig base = defaults != null ? defaults : SamplingConfig.defaultConfig();
        int maxTokens = request.getMaxTokens();
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("maxTokens must be positive: " + maxTokens);
        }

        int effectiveMinTokens = request.getMinTokens() > 0
                ? request.getMinTokens()
                : (decoder != null && decoder.getMinNewTokens() > 0 ? decoder.getMinNewTokens() : 0);
        double effectiveFreqPenalty = request.getFrequencyPenalty() != 0.0
                ? request.getFrequencyPenalty()
                : (decoder != null ? decoder.getFrequencyPenalty() : 0.0);
        double effectivePresPenalty = request.getPresencePenalty() != 0.0
                ? request.getPresencePenalty()
                : (decoder != null ? decoder.getPresencePenalty() : 0.0);
        Long requestSeed = request.getSeed() >= 0
                ? Long.valueOf(request.getSeed())
                : (decoder != null && decoder.getSeed() >= 0
                        ? Long.valueOf(decoder.getSeed())
                        : base.getSeed());
        SamplingConfig.SamplingConfigBuilder builder = base.toBuilder()
                .maxNewTokens(maxTokens)
                .minNewTokens(Math.min(Math.max(0, effectiveMinTokens), maxTokens))
                .frequencyPenalty(effectiveFreqPenalty)
                .presencePenalty(effectivePresPenalty)
                .repetitionPenalty(request.getRepetitionPenalty())
                .seed(requestSeed);
        if (decoder != null && decoder.getEosTokenId() >= 0) {
            builder.eosTokenId(decoder.getEosTokenId());
        }

        if (request.getPresetName() != null) {
            switch (request.getPresetName().toLowerCase(Locale.ROOT)) {
                case "greedy":
                    return builder.doSample(false).temperature(0.0).topK(0).topP(1.0).build();
                case "default":
                    return builder.temperature(0.7).topK(50).topP(0.9).doSample(true).build();
                case "creative":
                    return builder.temperature(0.9).topK(50).topP(0.95).doSample(true).build();
                case "precise":
                    return builder.temperature(0.3).topK(0).topP(0.85).doSample(true).build();
                case "model":
                case "auto":
                    return builder.build();
                default:
                    log.warn("Unknown sampling preset '{}', using explicit parameters",
                            request.getPresetName());
                    break;
            }
        }

        return builder
                .temperature(request.getTemperature())
                .topK(request.getTopK())
                .topP(request.getTopP())
                .doSample(request.isDoSample() && request.getTemperature() > 0.0)
                .build();
    }

    static boolean isPrefixCacheEnabled() {
        String raw = System.getProperty(PREFIX_CACHE_ENABLED_PROP);
        if (raw == null || raw.isBlank()) {
            return true;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    static boolean isPrefixCacheDiskEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("kompile.llm.prefixCacheDiskEnabled", "true"));
    }

    static Path resolvePrefixCacheDiskDir() {
        String configured = System.getProperty("kompile.llm.prefixCacheDiskDir");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.trim());
        }
        String kompileHome = System.getProperty("kompile.home");
        if (kompileHome == null || kompileHome.isBlank()) {
            kompileHome = System.getenv("KOMPILE_HOME");
        }
        if (kompileHome != null && !kompileHome.isBlank()) {
            return Path.of(kompileHome.trim(), "cache", "kv");
        }
        return Path.of(System.getProperty("user.home", "."), ".kompile", "cache", "kv");
    }

    private static void trimGpuMemoryPoolsAfterOperation() {
        try {
            var nativeOps = Nd4j.getNativeOps();
            if (nativeOps == null) return;
            var affinity = Nd4j.getAffinityManager();
            if (affinity == null) return;
            int numDevices = affinity.getNumberOfDevices();
            for (int device = 0; device < numDevices; device++) {
                nativeOps.trimMemoryPool(device);
            }
        } catch (Throwable ignore) {
            // best-effort: CPU backends or unit tests without native init safely no-op
        }
    }

    private void trimGpuMemoryPoolsOnLane() {
        if (modelExecutionLane.isShutdown()) {
            trimGpuMemoryPoolsAfterOperation();
            return;
        }
        try {
            executeOnModelLane(() -> {
                trimGpuMemoryPoolsAfterOperation();
                return null;
            });
        } catch (Exception ignore) {
            // best-effort
        }
    }

    private SamplingConfig selectModeSamplingDefaults(Map<String, Object> templateArguments) {
        LocalModelMetadata.ModelInfo info = this.currentModelInfo;
        boolean defaultThinking = info != null && info.thinking() != null && info.thinking().defaultThinkingEnabled();
        boolean thinkingEnabled = LocalModelMetadata.ThinkingControls.isThinkingEnabled(
                templateArguments, defaultThinking);
        SamplingConfig thinking = currentThinkingSamplingConfig.get();
        SamplingConfig nonThinking = currentSamplingConfig.get();
        return thinkingEnabled && thinking != null ? thinking : nonThinking;
    }

    /**
     * Decide whether to delegate KV/prefill runtime sizing to {@link GenerationRuntimeBudget}
     * (matching {@code SameDiffLanguageModelImpl}) vs. applying explicit operator buckets/ceilings.
     */
    static boolean shouldAutoSizeRuntimeEnvelope(
            KvCacheStrategy cacheStrategy,
            DecoderConfigRequest decoder) {
        if (cacheStrategy != KvCacheStrategy.STATIC) {
            return false;
        }
        String explicitAutoSize = System.getProperty(AUTO_SIZE_PROP);
        if (explicitAutoSize != null && !explicitAutoSize.isBlank()) {
            return Boolean.parseBoolean(explicitAutoSize.trim());
        }
        if (decoder != null && decoder.getMaxContextLength() > 0) {
            return false;
        }
        String seqBucketsOverride = System.getProperty(SEQ_BUCKETS_PROP);
        if (seqBucketsOverride != null && !seqBucketsOverride.isBlank()) {
            return false;
        }
        String maxPrefillOverride = System.getProperty(MAX_PREFILL_LENGTH_PROP);
        if (maxPrefillOverride != null && !maxPrefillOverride.isBlank()) {
            return false;
        }
        return true;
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
            String normalizedIdentity = identity.toLowerCase(Locale.ROOT)
                    .replaceAll("[^a-z0-9]", "");
            family = Arrays.stream(ModelFamily.values())
                    .filter(candidate -> normalizedIdentity.contains(
                            candidate.getFamilyId().toLowerCase(Locale.ROOT)
                                    .replaceAll("[^a-z0-9]", "")))
                    .findFirst();
        }
        return family
                .flatMap(candidate -> ModelSamplingDefaults.forModel(candidate, identity, mode))
                .orElseGet(() -> SamplingConfig.defaultConfig());
    }

    private static boolean isDirectGgufDecoder(Path modelFile) {
        if (modelFile == null || modelFile.getFileName() == null) {
            return false;
        }
        return modelFile.getFileName().toString()
                .toLowerCase(Locale.ROOT)
                .endsWith(".gguf");
    }

    static long estimateModelLoadPeakBytes(Path modelFile) {
        if (!isDirectGgufDecoder(modelFile) || !Files.isRegularFile(modelFile)) {
            return 0L;
        }
        try {
            ConversionOptions conversionOptions = ConversionOptions.forInference();
            ModelSizeInfo modelSize = new GGMLToSameDiffConverter(conversionOptions)
                    .estimateModelSize(modelFile.toFile());
            long residentBytes = modelSize.getTotalBytes();
            return residentBytes > 0 ? Math.multiplyExact(residentBytes, 2L) : 0L;
        } catch (Throwable e) {
            log.debug("Could not estimate GGUF load peak bytes for '{}': {}", modelFile, e.getMessage());
            return 0L;
        }
    }

    private static GenerationPipeline.ModelLoader directGgufModelLoader(
            Path modelFile, int executionDevice) {
        return directGgufModelLoader(modelFile, executionDevice, false, 64);
    }

    private static GenerationPipeline.ModelLoader directGgufModelLoader(
            Path modelFile, int executionDevice, boolean pagedKvAttention, int pagedKvBlockSize) {
        if (!isDirectGgufDecoder(modelFile)) {
            return null;
        }
        Map<String, GenerationPipeline.ModelMetadata> metadataByPath = new ConcurrentHashMap<>();
        return new GenerationPipeline.ModelLoader() {
            @Override
            public SameDiff load(String path) throws IOException {
                try {
                    ConversionOptions base = ConversionOptions.forInference();
                    ConversionOptions options = ConversionOptions.builder()
                            .quantizationMode(base.getQuantizationMode())
                            .targetDataType(base.getTargetDataType())
                            .embeddingDataType(base.getEmbeddingDataType())
                            .preserveTokenizerInfo(base.isPreserveTokenizerInfo())
                            .useMemoryMapping(base.isUseMemoryMapping())
                            .pagedKvAttention(pagedKvAttention)
                            .pagedKvBlockSize(pagedKvBlockSize > 0 ? pagedKvBlockSize : 64)
                            .build();
                    GGMLModelImport.ImportedModel imported =
                            GGMLModelImport.importModelWithMetadata(
                                    Path.of(path).toFile(),
                                    options,
                                    Nd4j.getAffinityManager().getDeviceDescriptor(executionDevice));
                    long modelBytes = 0L;
                    try {
                        modelBytes = Files.size(Path.of(path));
                    } catch (IOException ignored) {
                        // optional size metadata
                    }
                    metadataByPath.put(path, generationMetadata(imported.getMetadata(), modelBytes));
                    return imported.getModel();
                } catch (Exception failure) {
                    throw new IOException("Failed to import GGUF decoder: " + path, failure);
                }
            }

            @Override
            public GenerationPipeline.ModelMetadata getModelMetadata(String path) {
                return metadataByPath.getOrDefault(path, GenerationPipeline.ModelMetadata.empty());
            }
        };
    }

    static GenerationPipeline.ModelMetadata generationMetadata(
            GGMLMetadata.TokenizerInfo tokenizerInfo) {
        if (tokenizerInfo == null) {
            return GenerationPipeline.ModelMetadata.empty();
        }
        int eosTokenId = tokenizerInfo.getEosTokenId();
        Set<Integer> stopTokenIds = eosTokenId >= 0 ? Set.of(eosTokenId) : Set.of();
        return GenerationPipeline.ModelMetadata.of(
                tokenizerInfo.getBosTokenId(),
                eosTokenId,
                tokenizerInfo.getPadTokenId(),
                tokenizerInfo.getChatTemplate(),
                stopTokenIds,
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
                if (t != null && t.toLowerCase(Locale.ROOT).contains("full_attention")) {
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

    <T> T executeOnModelLane(Callable<T> operation) throws Exception {
        Callable<T> deviceBoundOperation = () -> executeOnBoundModelDevice(operation);
        if (Thread.currentThread() == modelExecutionThread) {
            return deviceBoundOperation.call();
        }
        try {
            return modelExecutionLane.submit(deviceBoundOperation).get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for staging LLM execution", interrupted);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Staging LLM execution failed", cause);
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
        if (unexpectedAtBoundary) {
            log.warn("Restored staging model execution device from {} to {} at {}",
                    currentDevice, expectedDevice, reason);
        } else {
            log.debug("Restored staging model execution device from {} to {} after internal execution",
                    currentDevice, expectedDevice);
        }
    }

    void setModelExecutionDeviceForTest(Integer deviceId) {
        this.modelExecutionDevice = deviceId;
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
                    deviceId, LlmExecutionService.class.getName(), reason);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<ChatTemplate.Tool> toNativeTools(List<Map<String, Object>> tools) {
        if (tools == null || tools.isEmpty()) {
            return List.of();
        }
        List<ChatTemplate.Tool> out = new ArrayList<>(tools.size());
        for (Map<String, Object> raw : tools) {
            if (raw == null) continue;
            Map<String, Object> fn = raw.get("function") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : raw;
            Object rawName = fn.get("name");
            if (rawName == null || String.valueOf(rawName).isBlank()) continue;
            String name = String.valueOf(rawName).trim();
            String description = fn.get("description") != null ? String.valueOf(fn.get("description")) : "";
            Map<String, Object> params = fn.get("parameters") instanceof Map<?, ?> p
                    ? (Map<String, Object>) p : Map.of("type", "object", "properties", Map.of());
            out.add(ChatTemplate.Tool.function(name, description, params));
        }
        return out;
    }

    private static ChatTemplate.ToolChoice parseToolChoice(String toolChoice, boolean hasTools) {
        if (!hasTools) {
            return ChatTemplate.ToolChoice.NONE;
        }
        if (toolChoice == null || toolChoice.isBlank()) {
            return ChatTemplate.ToolChoice.AUTO;
        }
        String normalized = toolChoice.trim().toUpperCase(Locale.ROOT);
        if ("NONE".equals(normalized)) {
            return ChatTemplate.ToolChoice.NONE;
        }
        if ("REQUIRED".equals(normalized) || "ANY".equals(normalized)) {
            return ChatTemplate.ToolChoice.REQUIRED;
        }
        return ChatTemplate.ToolChoice.AUTO;
    }

    private static List<Map<String, Object>> toOpenAiToolCalls(List<ChatTemplate.ToolCall> calls) {
        if (calls == null || calls.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(calls.size());
        for (int i = 0; i < calls.size(); i++) {
            ChatTemplate.ToolCall call = calls.get(i);
            if (call == null || call.getName() == null || call.getName().isBlank()) continue;
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", call.getId() != null && !call.getId().isBlank() ? call.getId() : "call_" + i);
            entry.put("type", "function");
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", call.getName());
            fn.put("arguments", call.getArguments() != null ? call.getArguments() : Map.of());
            entry.put("function", fn);
            out.add(entry);
        }
        return out;
    }

    /**
     * Resolve KvCacheStrategy from string name.
     */
    private KvCacheStrategy resolveKvCacheStrategy(String kvCacheType) {
        if (kvCacheType == null) return KvCacheStrategy.STATIC;
        switch (kvCacheType.toUpperCase()) {
            case "PAGED": return KvCacheStrategy.PAGED;
            case "QUANTIZED": return KvCacheStrategy.QUANTIZED;
            case "STATIC":
            default: return KvCacheStrategy.STATIC;
        }
    }

    /**
     * Apply stop sequences to generated text, truncating at the first match.
     */
    private String applyStopSequences(String text, List<String> stopSequences) {
        if (text == null || stopSequences == null) return text;
        int earliestStop = text.length();
        for (String seq : stopSequences) {
            if (seq != null && !seq.isEmpty()) {
                int idx = text.indexOf(seq);
                if (idx >= 0 && idx < earliestStop) {
                    earliestStop = idx;
                }
            }
        }
        return earliestStop < text.length() ? text.substring(0, earliestStop) : text;
    }

    private List<String> effectiveStopSequences(LlmGenerateRequest request) {
        List<String> stopSequences = request.getStopSequences();
        if (stopSequences == null || stopSequences.isEmpty()) {
            stopSequences = decoderConfig.getStopSequences();
        }
        return immutableList(stopSequences);
    }

    private static <T> List<T> immutableList(List<T> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        return Collections.unmodifiableList(new ArrayList<>(values));
    }

    private static Map<String, Object> immutableMap(Map<String, Object> values) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    /**
     * Resolve effective model context window and hidden size, preferring metadata probed directly
     * from the model artifact ({@code .sdz}/{@code .sdnb} FlatGraph metadata, GGUF header, or
     * sibling {@code config.json}) over static {@link LlmModelSet} fallbacks.
     */
    public static int[] resolveModelContextAndHiddenSize(
            int probedContextLength,
            int probedHiddenSize,
            LlmModelSet modelSet,
            int decoderMaxContextLength) {
        int modelContextWindow;
        if (probedContextLength > 0) {
            modelContextWindow = probedContextLength;
        } else if (modelSet != null && modelSet.getMaxPositionEmbeddings() > 0) {
            modelContextWindow = modelSet.getMaxPositionEmbeddings();
        } else {
            modelContextWindow = decoderMaxContextLength > 0 ? decoderMaxContextLength : 2048;
        }
        if (decoderMaxContextLength > 0) {
            modelContextWindow = Math.min(modelContextWindow, decoderMaxContextLength);
        }
        int hiddenSize;
        if (probedHiddenSize > 0) {
            hiddenSize = probedHiddenSize;
        } else if (modelSet != null && modelSet.getHiddenSize() > 0) {
            hiddenSize = modelSet.getHiddenSize();
        } else {
            hiddenSize = 0;
        }
        return new int[]{modelContextWindow, hiddenSize};
    }

    /**
     * Return the context window this loaded lane can actually execute. A declared model
     * window or caller override is never allowed to exceed the allocated KV ceiling.
     */
    static int effectiveExecutionContext(
            int configuredContext,
            int modelContext,
            int kvBucket) {
        int effective = Integer.MAX_VALUE;
        if (configuredContext > 0) {
            effective = Math.min(effective, configuredContext);
        }
        if (modelContext > 0) {
            effective = Math.min(effective, modelContext);
        }
        if (kvBucket > 0) {
            effective = Math.min(effective, kvBucket);
        }
        return effective == Integer.MAX_VALUE ? 0 : Math.max(1, effective);
    }

    /**
     * Largest configured bucket that does not exceed a hard resource cap.
     */
    static int floorBucketFor(int hardCap, int[] sortedBuckets) {
        if (hardCap <= 0) {
            throw new IllegalArgumentException("hardCap must be positive: " + hardCap);
        }
        int selected = 0;
        if (sortedBuckets != null) {
            for (int bucket : sortedBuckets) {
                if (bucket > 0 && bucket <= hardCap) {
                    selected = Math.max(selected, bucket);
                }
            }
        }
        return selected > 0 ? selected : hardCap;
    }

    /**
     * Parse the comma-separated sequence-bucket system property into a sorted int array.
     * Falls back to {@link #SEQ_BUCKETS_DEFAULT} when the property is absent or unparseable.
     */
    private static int[] parseSeqBuckets() {
        String raw = System.getProperty(SEQ_BUCKETS_PROP, SEQ_BUCKETS_DEFAULT);
        String[] parts = raw.split(",");
        List<Integer> list = new ArrayList<>();
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                try {
                    int v = Integer.parseInt(trimmed);
                    if (v > 0) {
                        list.add(v);
                    }
                } catch (NumberFormatException ignored) {
                    log.warn("Ignoring invalid seq bucket value '{}' in system property {}", trimmed, SEQ_BUCKETS_PROP);
                }
            }
        }
        if (list.isEmpty()) {
            // Absolute fallback if the property was set to something unusable
            return new int[]{256, 512, 1024, 2048, 4096};
        }
        Collections.sort(list);
        int[] result = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            result[i] = list.get(i);
        }
        return result;
    }

    /**
     * Compute the KV-cache / DSP-plan position bucket for this model using
     * {@link InferenceBatchPlanner#bucketFor} and then clamp it by an upper bound
     * derived from the native-memory ceiling via
     * {@link InferenceBatchPlanner#estimateMaxBatchTokens}.
     *
     * <p>The bucket determines the {@code maxKvCacheLength} passed to
     * {@link GenerationPipelineConfig}, which (when STATIC KV cache is used)
     * pre-allocates the KV buffer at exactly that length. Using a small set of
     * buckets rather than an arbitrary per-request value means ND4J's
     * DynamicShapePlanExecutor reuses a single execution plan per bucket
     * instead of building a new one for every request length.</p>
     *
     * @param modelContextWindow the model's max_position_embeddings (hard cap)
     * @param hiddenSize         the model's hidden size; 0 if unknown (skips memory estimate)
     * @return the effective KV bucket to pass as maxKvCacheLength
     */
    private int computeKvBucket(int modelContextWindow, int hiddenSize) {
        int[] seqBuckets = parseSeqBuckets();
        double safetyFraction = parseDoubleProperty(SAFETY_FRACTION_PROP, SAFETY_FRACTION_DEFAULT);
        double activationFactor = parseDoubleProperty(ACTIVATION_FACTOR_PROP, ACTIVATION_FACTOR_DEFAULT);

        // The largest configured bucket is an explicit executable-context ceiling.
        // A model may declare 128k, but advertising or allocating that much is unsafe when this
        // lane was configured only for 4k. Operators can opt into larger contexts by extending
        // kompile.llm.seqBuckets.
        int configuredCeiling = seqBuckets[seqBuckets.length - 1];
        int executionHardCap = Math.max(1, Math.min(modelContextWindow, configuredCeiling));
        int bucketedContext = InferenceBatchPlanner.bucketFor(
                executionHardCap, seqBuckets, executionHardCap);

        // Clamp by native-memory ceiling if both hiddenSize > 0 and the
        // org.bytedeco.javacpp.maxphysicalbytes property is set. Use a floor bucket:
        // rounding upward would violate the memory cap it is meant to enforce.
        int memoryClamped = bucketedContext;
        if (hiddenSize > 0) {
            String maxPhysicalProp = System.getProperty(ND4JSystemProperties.JAVACPP_MEMORY_MAX_PHYSICAL_BYTES);
            long maxPhysicalBytes = InferenceBatchPlanner.parseByteSize(maxPhysicalProp);
            if (maxPhysicalBytes > 0) {
                long memTokenBudget = InferenceBatchPlanner.estimateMaxBatchTokens(
                        maxPhysicalBytes, hiddenSize, 4, safetyFraction, activationFactor, executionHardCap);
                int memCapContext = (int) Math.max(
                        1L, Math.min(memTokenBudget, executionHardCap));
                int memCappedBucket = floorBucketFor(memCapContext, seqBuckets);
                memoryClamped = Math.min(bucketedContext, memCappedBucket);
                if (memoryClamped < bucketedContext) {
                    log.info("LLM KV bucket memory-clamped: {} → {} (maxphysicalbytes={}, hiddenSize={}, safety={}, activationFactor={})",
                            bucketedContext, memoryClamped, maxPhysicalBytes, hiddenSize, safetyFraction, activationFactor);
                }
            } else if (maxPhysicalProp != null && !maxPhysicalProp.isBlank()) {
                log.warn("Could not parse org.bytedeco.javacpp.maxphysicalbytes='{}', skipping memory clamp", maxPhysicalProp);
            }
        }

        log.info("LLM KV bucket selected: {} (declaredContext={}, configuredCeiling={}, hiddenSize={}, seqBuckets={})",
                memoryClamped, modelContextWindow, configuredCeiling, hiddenSize, Arrays.toString(seqBuckets));
        return memoryClamped;
    }

    /**
     * Derive the fixed-buffer {@code maxPrefillLength} for a loaded KV bucket so DSP prefill+decode
     * plans freeze once and reuse in place across varying prompt lengths.
     *
     * <p>Always returns a value strictly smaller than {@code kvBucket} (leaving decode headroom)
     * or {@code 0} when explicitly disabled via {@code -Dkompile.llm.maxPrefillLength=0} or when
     * the bucket is smaller than {@link #MIN_FIXED_BUFFER_KV_BUCKET}.</p>
     */
    static int resolveMaxPrefillLength(int kvBucket) {
        if (kvBucket <= 1) {
            return 0;
        }
        String override = System.getProperty(MAX_PREFILL_LENGTH_PROP);
        if (override != null && !override.isBlank()) {
            try {
                int parsed = Integer.parseInt(override.trim());
                if (parsed <= 0) {
                    return 0;
                }
                return Math.min(parsed, kvBucket - 1);
            } catch (NumberFormatException ignored) {
                log.warn("Invalid {}='{}', falling back to derived fixed-buffer prefill length",
                        MAX_PREFILL_LENGTH_PROP, override);
            }
        }
        if (kvBucket < MIN_FIXED_BUFFER_KV_BUCKET) {
            return 0;
        }
        int decodeReserve = Math.min(2048, Math.max(256, kvBucket / 4));
        return Math.max(1, kvBucket - decodeReserve);
    }

    /**
     * Parse a double system property, returning the default value on parse failure or absence.
     */
    private static double parseDoubleProperty(String key, double defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("Could not parse system property {}='{}', using default {}", key, raw, defaultValue);
            return defaultValue;
        }
    }

    /**
     * Estimate memory usage in MB for the loaded model.
     */
    private long estimateMemoryUsageMb(SameDiff sameDiff) {
        try {
            Runtime runtime = Runtime.getRuntime();
            long usedMemory = runtime.totalMemory() - runtime.freeMemory();
            return usedMemory / (1024 * 1024);
        } catch (Exception e) {
            return -1;
        }
    }

    /** Immutable provenance view of the settings that can affect one generation. */
    public record ExecutionConfigurationSnapshot(
            String loadedModelId,
            String loadedDecoderPath,
            Map<String, Object> resolvedSamplingConfig,
            List<String> effectiveStopSequences,
            String kvCacheType,
            int kvBucket,
            int effectiveContextLength,
            int modelContextWindow,
            int hiddenSize,
            Map<String, Object> decoderConfiguration,
            Map<String, Object> requestedSettings,
            Map<String, Object> speculativeConfiguration) {

        public ExecutionConfigurationSnapshot {
            resolvedSamplingConfig = immutableMap(resolvedSamplingConfig);
            effectiveStopSequences = immutableList(effectiveStopSequences);
            decoderConfiguration = immutableMap(decoderConfiguration);
            requestedSettings = immutableMap(requestedSettings);
            speculativeConfiguration = immutableMap(speculativeConfiguration);
        }

        public Map<String, Object> asEvidence() {
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("loadedModelId", loadedModelId);
            // Do not expose an absolute host path; durable generation verifies it separately
            // against the registry artifact before and after execution.
            evidence.put("resolvedSamplingConfig", resolvedSamplingConfig);
            evidence.put("effectiveStopSequences", effectiveStopSequences);
            evidence.put("kvCacheType", kvCacheType);
            evidence.put("kvBucket", kvBucket);
            evidence.put("effectiveContextLength", effectiveContextLength);
            evidence.put("modelContextWindow", modelContextWindow);
            evidence.put("hiddenSize", hiddenSize);
            evidence.put("decoderConfiguration", decoderConfiguration);
            evidence.put("requestedSettings", requestedSettings);
            evidence.put("speculativeConfiguration", speculativeConfiguration);
            return immutableMap(evidence);
        }
    }
}
