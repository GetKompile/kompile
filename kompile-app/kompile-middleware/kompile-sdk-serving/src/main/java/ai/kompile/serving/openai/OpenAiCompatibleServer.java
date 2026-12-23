package ai.kompile.serving.openai;

import ai.kompile.utils.NativeLibraryResolver;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import org.eclipse.deeplearning4j.llm.config.TokenizerConfig;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipelineConfig;
import org.eclipse.deeplearning4j.llm.generation.SameDiffMemoryUtils;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchConfig;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchEngine;
import org.eclipse.deeplearning4j.llm.generation.kvcache.KvCacheStrategy;
import org.eclipse.deeplearning4j.llm.generation.kvcache.QuantizedPagedKVCache;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.eclipse.deeplearning4j.llm.tokenizer.ChatTemplate;
import org.eclipse.deeplearning4j.llm.tokenizer.HuggingFaceTokenizer;
import org.eclipse.deeplearning4j.pipeline.AutoModel;
import org.eclipse.deeplearning4j.pipeline.GenerationConfig;
import org.nd4j.autodiff.samediff.SameDiff;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;

import java.io.File;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone OpenAI-compatible server entry point.
 * Can be run directly via java -jar or launched from the CLI.
 */
@CommandLine.Command(name = "kompile-sdk-serve",
        description = "Launch an OpenAI-compatible API server for local LLM inference",
        mixinStandardHelpOptions = true)
public class OpenAiCompatibleServer implements Callable<Integer> {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleServer.class);

    @CommandLine.Option(names = {"--model-path"}, required = true,
            description = "Path to HuggingFace-format model directory")
    private String modelPath;

    @CommandLine.Option(names = {"--port"}, defaultValue = "8080",
            description = "Server port (default: ${DEFAULT-VALUE})")
    private int port;

    @CommandLine.Option(names = {"--host"}, defaultValue = "0.0.0.0",
            description = "Server bind host (default: ${DEFAULT-VALUE})")
    private String host;

    @CommandLine.Option(names = {"--temperature"}, defaultValue = "0.7",
            description = "Default temperature (default: ${DEFAULT-VALUE})")
    private double temperature;

    @CommandLine.Option(names = {"--max-tokens"}, defaultValue = "256",
            description = "Default max tokens (default: ${DEFAULT-VALUE})")
    private int maxTokens;

    @CommandLine.Option(names = {"--chat-template"},
            description = "Chat template type: auto, chatml, llama2, vicuna, alpaca (default: auto)")
    private String chatTemplateType = "auto";

    @CommandLine.Option(names = {"--model-id"},
            description = "Model identifier returned in API responses (default: directory name)")
    private String modelId;

    @CommandLine.Option(names = {"--max-streams"}, defaultValue = "1",
            description = "Maximum concurrent generation streams (>1 selects PAGED KV strategy, default: ${DEFAULT-VALUE})")
    private int maxStreams = 1;

    @CommandLine.Option(names = {"--paged-kv-block-size"}, defaultValue = "64",
            description = "Tokens per physical KV block when paged KV is active (default: ${DEFAULT-VALUE})")
    private int pagedKvBlockSize = 64;

    @CommandLine.Option(names = {"--max-kv-cache-length"}, defaultValue = "0",
            description = "Maximum KV cache length in tokens (0 = auto-size, default: ${DEFAULT-VALUE})")
    private int maxKvCacheLength = 0;

    @CommandLine.Option(names = {"--max-prefill-length"}, defaultValue = "0",
            description = "Maximum prefill length in tokens (0 = auto-size, default: ${DEFAULT-VALUE})")
    private int maxPrefillLength = 0;

    @CommandLine.Option(names = {"--prefill-chunk-size"}, defaultValue = "0",
            description = "Prefill chunk size in tokens (0 = auto-size, default: ${DEFAULT-VALUE})")
    private int prefillChunkSize = 0;

    @CommandLine.Option(names = {"--auto-size"}, defaultValue = "true",
            description = "Enable hardware/model-aware runtime envelope auto-sizing (default: ${DEFAULT-VALUE})")
    private boolean autoSizeRuntimeEnvelope = true;

    @CommandLine.Option(names = {"--fail-closed-admission"}, defaultValue = "false",
            description = "Fail closed before KV allocation if AutoFitAdmissionPlanner rejects the budget (default: ${DEFAULT-VALUE})")
    private boolean failClosedMemoryAdmission = false;

    @CommandLine.Option(names = {"--decode-pipeline-depth"}, defaultValue = "1",
            description = "Pipelined decode feedback depth (1 = synchronous, >1 = pipelined, default: ${DEFAULT-VALUE})")
    private int decodePipelineDepth = 1;

    @CommandLine.Option(names = {"--prefix-cache"}, defaultValue = "true",
            description = "Enable cross-request KV prefix caching (default: ${DEFAULT-VALUE})")
    private boolean prefixCacheEnabled = true;

    @CommandLine.Option(names = {"--max-queue-depth"}, defaultValue = "0",
            description = "Maximum waiting queue depth before returning HTTP 429 (0 = unbounded, default: ${DEFAULT-VALUE})")
    private int maxQueueDepth = 0;

    @CommandLine.Option(names = {"--speculative-ngram"}, defaultValue = "false",
            description = "Enable zero-VRAM N-gram speculative drafting in continuous batching (default: ${DEFAULT-VALUE})")
    private boolean speculativeNgram = false;

    @CommandLine.Option(names = {"--kv-preemption"}, defaultValue = "true",
            description = "Enable KV-pressure preemption in continuous batching (default: ${DEFAULT-VALUE})")
    private boolean kvPreemption = true;

    @CommandLine.Option(names = {"--kv-host-swap"}, defaultValue = "true",
            description = "Swap preempted KV blocks to host RAM instead of recomputing (default: ${DEFAULT-VALUE})")
    private boolean kvHostSwap = true;

    @CommandLine.Option(names = {"--kv-cache-quant-format"}, defaultValue = "",
            description = "Cold KV prefix quantization format: INT8, FP8, INT4, or empty for unquantized")
    private String kvCacheQuantFormat = "";

    @CommandLine.Option(names = {"--active-kv-quant-format"}, defaultValue = "",
            description = "Active paged KV pool quantization format: INT8, FP8, INT4, or empty for unquantized")
    private String activeKvQuantFormat = "";

    @CommandLine.Option(names = {"--async-detokenization"}, defaultValue = "true",
            description = "Decouple UTF-8 detokenization and SSE delivery onto a background thread (default: ${DEFAULT-VALUE})")
    private boolean asyncDetokenization = true;

    @Override
    public Integer call() throws Exception {
        File modelDir = new File(modelPath);
        if (!modelDir.exists() || !modelDir.isDirectory()) {
            log.error("Model path does not exist or is not a directory: {}", modelPath);
            return 1;
        }

        if (modelId == null) {
            modelId = modelDir.getName();
        }

        log.info("Loading model from: {}", modelPath);

        // Load model
        SameDiff model = AutoModel.fromPretrained(modelDir);
        log.info("Model loaded successfully");

        // Load tokenizer
        HuggingFaceTokenizer tokenizer = HuggingFaceTokenizer.fromDirectory(modelDir);
        log.info("Tokenizer loaded successfully");

        // Load generation config if available
        SamplingConfig.SamplingConfigBuilder samplingBuilder = SamplingConfig.builder()
                .temperature(temperature)
                .maxNewTokens(maxTokens)
                .doSample(temperature > 0)
                .topP(0.9)
                .topK(50)
                .eosTokenId(tokenizer.getEosTokenId())
                .padTokenId(tokenizer.getPadTokenId());

        Optional<GenerationConfig> genConfig = GenerationConfig.loadIfExists(modelDir);
        if (genConfig.isPresent()) {
            GenerationConfig gc = genConfig.get();
            log.info("Loaded generation_config.json");
            if (gc.getTemperature() != null && chatTemplateType.equals("auto")) {
                samplingBuilder.temperature(gc.getEffectiveTemperature());
            }
            if (gc.getTopP() != null) {
                samplingBuilder.topP(gc.getEffectiveTopP());
            }
            if (gc.getTopK() != null) {
                samplingBuilder.topK(gc.getEffectiveTopK());
            }
            if (gc.getMaxNewTokens() != null) {
                samplingBuilder.maxNewTokens(gc.getMaxNewTokens());
            }
            if (gc.getEosTokenId() != null) {
                samplingBuilder.eosTokenId(gc.getEosTokenId());
            }
        }

        SamplingConfig defaultConfig = samplingBuilder.build();

        // Build GenerationPipeline
        KvCacheStrategy kvStrategy = maxStreams > 1 ? KvCacheStrategy.PAGED : KvCacheStrategy.STATIC;
        boolean prefixCacheDiskEnabled = prefixCacheEnabled
                && !"false".equalsIgnoreCase(System.getProperty("kompile.llm.prefixCacheDiskEnabled", "true"));
        java.nio.file.Path prefixCacheDiskDir = null;
        if (prefixCacheDiskEnabled) {
            String configuredDiskDir = System.getProperty("kompile.llm.prefixCacheDiskDir");
            if (configuredDiskDir != null && !configuredDiskDir.isBlank()) {
                prefixCacheDiskDir = java.nio.file.Path.of(configuredDiskDir.trim());
            } else {
                String kompileHome = System.getProperty("kompile.home");
                if (kompileHome == null || kompileHome.isBlank()) {
                    kompileHome = System.getenv("KOMPILE_HOME");
                }
                prefixCacheDiskDir = (kompileHome != null && !kompileHome.isBlank())
                        ? java.nio.file.Path.of(kompileHome.trim(), "cache", "kv")
                        : java.nio.file.Path.of(System.getProperty("user.home", "."), ".kompile", "cache", "kv");
            }
        }
        GenerationPipelineConfig pipelineConfig = GenerationPipelineConfig.builder()
                .decoder(model)
                .tokenizer(tokenizer)
                .samplingConfig(defaultConfig)
                .kvCacheStrategy(kvStrategy)
                .maxKvCacheLength(maxKvCacheLength)
                .maxPrefillLength(maxPrefillLength)
                .prefillChunkSize(prefillChunkSize)
                .autoSizeRuntimeEnvelope(autoSizeRuntimeEnvelope)
                .failClosedMemoryAdmission(failClosedMemoryAdmission)
                .decodePipelineDepth(Math.max(1, decodePipelineDepth))
                .prefixCacheEnabled(prefixCacheEnabled)
                .prefixCacheBlockSize(Math.max(0, pagedKvBlockSize))
                .prefixCacheDiskEnabled(prefixCacheDiskEnabled)
                .prefixCacheDiskDir(prefixCacheDiskDir)
                .prefixCacheDiskMaxBytes(Math.max(0L, Long.getLong(
                        "kompile.llm.prefixCacheDiskMaxBytes", 16L * 1024L * 1024L * 1024L)))
                .prefixCacheDiskMinTokens(Math.max(0, Integer.getInteger(
                        "kompile.llm.prefixCacheDiskMinTokens", 1024)))
                .prefixCacheModelFingerprint("model=" + modelId + "|dir=" + modelDir.getAbsolutePath())
                .prefillLastPositionLogitsEnabled(true)
                .build();
        GenerationPipeline pipeline = GenerationPipeline.create(pipelineConfig);
        log.info("GenerationPipeline initialized (kvStrategy={}, maxStreams={}, autoSize={}, "
                        + "failClosedAdmission={}, decodePipelineDepth={})",
                kvStrategy, maxStreams, autoSizeRuntimeEnvelope,
                failClosedMemoryAdmission, Math.max(1, decodePipelineDepth));

        // Load chat template
        ChatTemplate chatTemplate = loadChatTemplate(modelDir);
        if (chatTemplate != null) {
            log.info("Chat template loaded");
        } else {
            log.warn("No chat template found, using fallback formatting");
        }

        // Create bridge (with real ContinuousBatchEngine when --max-streams > 1) and routes
        ContinuousBatchEngine batchEngine = null;
        if (maxStreams > 1) {
            int effectiveCtx = pipeline.getEffectiveMaxKvCacheLength() > 0
                    ? pipeline.getEffectiveMaxKvCacheLength()
                    : (maxKvCacheLength > 0 ? maxKvCacheLength : 4096);
            int effectiveChunk = pipeline.getEffectivePrefillChunkSize() > 0
                    ? pipeline.getEffectivePrefillChunkSize()
                    : (prefillChunkSize > 0 ? prefillChunkSize : 512);
            QuantizedPagedKVCache.QuantFormat coldKvQuant = parseQuantFormat(kvCacheQuantFormat);
            QuantizedPagedKVCache.QuantFormat activeKvQuant = parseQuantFormat(activeKvQuantFormat);
            ContinuousBatchConfig batchConfig = ContinuousBatchConfig.builder()
                    .maxStreams(maxStreams)
                    .maxContextLength(effectiveCtx)
                    .blockSize(Math.max(1, pagedKvBlockSize))
                    .prefillChunkSize(effectiveChunk)
                    .maxQueueDepth(Math.max(0, maxQueueDepth))
                    .decodePipelineDepth(Math.max(1, decodePipelineDepth))
                    .enablePrefixSharing(prefixCacheEnabled)
                    .enablePersistentPrefixCache(prefixCacheEnabled)
                    .kvCacheQuantFormat(coldKvQuant)
                    .activeKvQuantFormat(activeKvQuant)
                    .enableAsyncDetokenization(asyncDetokenization)
                    .enableKvPreemption(kvPreemption)
                    .enableKvHostSwap(kvHostSwap)
                    .enableNgramSpeculation(speculativeNgram)
                    .failClosedMemoryAdmission(failClosedMemoryAdmission)
                    .build();
            batchEngine = pipeline.createUniversalContinuousBatchEngine(batchConfig);
            log.info("ContinuousBatchEngine enabled for OpenAI server (maxStreams={}, maxQueueDepth={}, "
                            + "speculativeNgram={}, coldKvQuant={}, activeKvQuant={}, asyncDetok={})",
                    maxStreams, maxQueueDepth, speculativeNgram, coldKvQuant, activeKvQuant, asyncDetokenization);
        }
        ModelBridge bridge = new ModelBridge(pipeline, chatTemplate, modelId, batchEngine, tokenizer);
        OpenAiRoutes routes = new OpenAiRoutes(bridge, defaultConfig);

        // Start server
        Vertx vertx = Vertx.vertx();
        Router router = Router.router(vertx);
        routes.register(router);

        CountDownLatch latch = new CountDownLatch(1);
        HttpServer server = vertx.createHttpServer();
        server.requestHandler(router)
                .listen(port, host, ar -> {
                    if (ar.succeeded()) {
                        log.info("OpenAI-compatible server listening on {}:{}", host, port);
                        log.info("Model: {}", modelId);
                        log.info("Endpoints:");
                        log.info("  GET  http://{}:{}/health", host, port);
                        log.info("  GET  http://{}:{}/v1/models", host, port);
                        log.info("  POST http://{}:{}/v1/chat/completions", host, port);
                    } else {
                        log.error("Failed to start server", ar.cause());
                        latch.countDown();
                    }
                });

        // The pipeline does not own the pre-loaded SameDiff model or tokenizer,
        // so the server must close all three in dependency order. Guard the sequence
        // because both bind failure and the JVM shutdown hook can reach it.
        AtomicBoolean resourcesClosed = new AtomicBoolean(false);
        Runnable closeResources = () -> {
            if (!resourcesClosed.compareAndSet(false, true)) {
                return;
            }
            log.info("Shutting down server...");
            try {
                server.close().toCompletionStage().toCompletableFuture().join();
            } catch (Exception e) {
                log.warn("Error closing HTTP server: {}", e.getMessage());
            }
            try {
                vertx.close().toCompletionStage().toCompletableFuture().join();
            } catch (Exception e) {
                log.warn("Error closing Vert.x: {}", e.getMessage());
            }
            try {
                bridge.close();
            } catch (Exception e) {
                log.warn("Error closing model bridge: {}", e.getMessage());
            }
            try {
                pipeline.close();
            } catch (Exception e) {
                log.warn("Error closing generation pipeline: {}", e.getMessage());
            }
            try {
                model.close();
                SameDiffMemoryUtils.freeModelArrays(model);
            } catch (Exception e) {
                log.warn("Error closing model: {}", e.getMessage());
            }
            try {
                tokenizer.close();
            } catch (Exception e) {
                log.warn("Error closing tokenizer: {}", e.getMessage());
            } finally {
                latch.countDown();
            }
        };

        Thread shutdownHook = new Thread(closeResources, "kompile-sdk-serving-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        try {
            latch.await();
        } finally {
            closeResources.run();
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // The JVM is already executing shutdown hooks.
            }
        }
        return 0;
    }

    private ChatTemplate loadChatTemplate(File modelDir) {
        if (chatTemplateType != null && !chatTemplateType.equals("auto")) {
            switch (chatTemplateType.toLowerCase()) {
                case "chatml":
                    return ChatTemplate.chatML();
                case "llama2":
                case "llama":
                    return ChatTemplate.llama2();
                case "vicuna":
                    return ChatTemplate.vicuna();
                case "alpaca":
                    return ChatTemplate.alpaca();
                default:
                    log.warn("Unknown chat template type: {}, falling back to auto-detection", chatTemplateType);
            }
        }

        // Auto-detect from tokenizer_config.json
        try {
            File tokenizerConfigFile = new File(modelDir, "tokenizer_config.json");
            if (tokenizerConfigFile.exists()) {
                TokenizerConfig config = TokenizerConfig.fromFile(tokenizerConfigFile);
                if (config.hasChatTemplate()) {
                    return ChatTemplate.fromConfig(config);
                }
            }
        } catch (Exception e) {
            log.warn("Failed to load chat template from tokenizer_config.json: {}", e.getMessage());
        }

        return null;
    }

    static QuantizedPagedKVCache.QuantFormat parseQuantFormat(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("NONE".equals(normalized) || "OFF".equals(normalized) || "AUTO".equals(normalized)
                || "FP16".equals(normalized) || "FP32".equals(normalized) || "BF16".equals(normalized)) {
            return null;
        }
        try {
            return QuantizedPagedKVCache.QuantFormat.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            log.warn("Ignoring unsupported KV quantization format '{}'; keeping unquantized", raw);
            return null;
        }
    }

    public static void main(String[] args) {
        NativeLibraryResolver.bootstrapOrThrow();
        int exitCode = new CommandLine(new OpenAiCompatibleServer()).execute(args);
        System.exit(exitCode);
    }
}
