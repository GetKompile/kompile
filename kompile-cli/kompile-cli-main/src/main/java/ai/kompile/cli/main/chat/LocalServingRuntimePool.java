/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ProviderPromptCacheCapabilities;
import ai.kompile.cli.main.coordination.ReusableResourcePool;
import ai.kompile.cli.main.models.LocalModelDiagnosticsConfig;
import ai.kompile.cli.main.models.LocalModelRuntimeConfig;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * Shared lease pool for Kompile's folder-local model-serving subprocesses.
 *
 * <p>Chat, MCP crawl, and JVM harness callers acquire a compatible runtime instead of owning a
 * process directly. The default capacity is one resident model runtime per CLI JVM, preventing
 * independent local callers from loading duplicate GPU models. The limit and keep-warm window
 * are configurable through {@code kompile.model.pool.maxRuntimes} and
 * {@code kompile.model.pool.idleMs}.</p>
 */
public final class LocalServingRuntimePool {
    static final String IDLE_MILLIS_PROPERTY = "kompile.model.pool.idleMs";
    static final String MAX_RUNTIMES_PROPERTY = "kompile.model.pool.maxRuntimes";
    public static final String MAX_PREFILL_LENGTH_PROPERTY = "kompile.local.serving.maxPrefillLength";
    public static final String MAX_KV_CACHE_LENGTH_PROPERTY = "kompile.local.serving.maxKvCacheLength";
    public static final String PREFILL_CHUNK_SIZE_PROPERTY = "kompile.local.serving.prefillChunkSize";
    public static final String AUTO_SIZE_PROPERTY = "kompile.local.serving.autoSize";
    public static final String MAX_STREAMS_PROPERTY = "kompile.local.serving.maxStreams";
    public static final String PAGED_KV_BLOCK_SIZE_PROPERTY = "kompile.local.serving.pagedKvBlockSize";
    public static final String FAIL_CLOSED_MEMORY_ADMISSION_PROPERTY =
            "kompile.local.serving.failClosedMemoryAdmission";
    public static final String DECODE_PIPELINE_DEPTH_PROPERTY = "kompile.local.serving.decodePipelineDepth";
    public static final String PAGED_KV_ATTENTION_PROPERTY = "kompile.local.serving.pagedKvAttention";
    public static final String MAX_QUEUE_DEPTH_PROPERTY = "kompile.local.serving.maxQueueDepth";
    public static final String NGRAM_SPECULATION_PROPERTY = "kompile.local.serving.speculativeNgram";
    public static final String KV_PREEMPTION_PROPERTY = "kompile.local.serving.kvPreemption";
    public static final String KV_HOST_SWAP_PROPERTY = "kompile.local.serving.kvHostSwap";
    public static final String PERSISTENT_PREFIX_CACHE_PROPERTY = "kompile.local.serving.persistentPrefixCache";
    public static final String KV_CACHE_QUANT_FORMAT_PROPERTY = "kompile.local.serving.kvCacheQuantFormat";
    public static final String ACTIVE_KV_QUANT_FORMAT_PROPERTY = "kompile.local.serving.activeKvQuantFormat";
    public static final String ASYNC_DETOKENIZATION_PROPERTY = "kompile.local.serving.enableAsyncDetokenization";
    public static final String RUNTIME_LORA_HOOKS_PROPERTY = "kompile.local.serving.enableRuntimeLoraHooks";
    public static final String MAX_NEW_TOKENS_PROPERTY = "kompile.local.serving.maxNewTokens";
    public static final String SPECULATIVE_DRAFTER_PROPERTY = "kompile.local.serving.speculativeDrafter";
    public static final String MAX_SPECULATIVE_TOKENS_PROPERTY = "kompile.local.serving.maxSpeculativeTokens";
    public static final String DRAFT_MODEL_PATH_PROPERTY = "kompile.local.serving.draftModelPath";
    public static final String MTP_HEAD_PATH_PROPERTY = "kompile.local.serving.mtpHeadPath";
    public static final String DECODE_STRATEGY_PROPERTY = "kompile.local.serving.decodeStrategy";

    private static final long DEFAULT_IDLE_MILLIS = 120_000L;
    private static final int DEFAULT_MAX_RUNTIMES = 1;
    public static final long STANDARD_CHAT_PREFIX_CACHE_MAX_BYTES = 128L * 1024L * 1024L;

    @FunctionalInterface
    interface RuntimeStarter {
        KompileLocalServingBootstrap.StartupResult start(RuntimeRequest request)
                throws KompileLocalServingBootstrap.BootstrapException;
    }

    record ArtifactIdentity(Path path, long size, long modifiedMillis) {
    }

    record RuntimeKey(
            String modelId,
            ArtifactIdentity model,
            ArtifactIdentity tokenizer,
            String runtimeOptions,
            String processConfiguration) {
    }

    record RuntimeRequest(
            String modelId,
            Path modelPath,
            Path tokenizerPath,
            Map<String, Object> runtimeOptions,
            int timeoutSeconds,
            RuntimeKey key) {
    }

    /**
     * Reconnectable launch configuration, not a resident-process lease. Long-lived chat/crawl
     * sessions retain this binding and acquire a lease only while exchanging a model request.
     */
    public static final class Binding implements ai.kompile.cli.main.chat.config.LocalServingHandle {
        private final RuntimeRequest request;

        private Binding(RuntimeRequest request) {
            this.request = request;
        }

        @Override
        public LocalServingRuntimePool.Lease acquire() throws KompileLocalServingBootstrap.BootstrapException {
            // Recheck artifact/configuration identity in case it changed while the model slept.
            return LocalServingRuntimePool.acquire(request(
                    request.modelId(), request.modelPath(), request.tokenizerPath(),
                    request.runtimeOptions(), request.timeoutSeconds()));
        }

        /** Preserve explicit artifacts for the same model; resolve overrides independently. */
        @Override
        public Binding forChatConfig(ChatConfig config) {
            return request.modelId().equals(normalizeModelId(config.getModel()))
                    ? this : new Binding(chatRequest(config, request.timeoutSeconds()));
        }
    }

    /** A request-scoped reference to a shared serving subprocess. */
    public static final class Lease implements ai.kompile.cli.main.chat.config.LocalServingHandle.Lease {
        private final ReusableResourcePool.Lease<KompileLocalServingBootstrap.StartupResult>
                delegate;
        private final Binding binding;

        private Lease(
                ReusableResourcePool.Lease<KompileLocalServingBootstrap.StartupResult> delegate,
                RuntimeRequest request) {
            this.delegate = delegate;
            this.binding = new Binding(request);
        }

        public Binding binding() {
            return binding;
        }

        public String modelId() {
            return runtime().modelId();
        }

        public Path modelPath() {
            return runtime().modelPath();
        }

        public Path tokenizerPath() {
            return runtime().tokenizerPath();
        }

        public URI baseUrl() {
            return runtime().baseUrl();
        }

        public KompileLocalServingBootstrap.LauncherArtifact launcher() {
            return runtime().launcher();
        }

        public Process process() {
            return runtime().process();
        }

        public String subprocessRunId() {
            return runtime().subprocessRunId();
        }

        public Path logFile() {
            return runtime().logFile();
        }

        public boolean isAlive() {
            return delegate.isHealthy();
        }

        /** Shared monitor for callers that must serialize a complete request/response exchange. */
        public Object coordinationLock() {
            return runtime();
        }

        public void applyTo(ChatConfig config) {
            runtime().applyTo(config);
            config.setLocalServingBinding(binding);
        }

        @Override
        public void close() {
            delegate.close();
        }

        private KompileLocalServingBootstrap.StartupResult runtime() {
            return delegate.resource();
        }
    }

    private static final RuntimeStarter DEFAULT_STARTER = request -> {
        ChatConfig config = new ChatConfig("kompile-local", null, request.modelId(), null);
        if (request.modelPath() == null) {
            return KompileLocalServingBootstrap.ensureReady(
                    config, request.timeoutSeconds(), request.runtimeOptions());
        }
        return KompileLocalServingBootstrap.ensureReady(
                config,
                request.timeoutSeconds(),
                request.modelId(),
                request.modelPath(),
                request.tokenizerPath(),
                request.runtimeOptions());
    };

    private static volatile RuntimeStarter starter = DEFAULT_STARTER;
    private static volatile Long idleMillisOverride;
    private static volatile Integer maxRuntimesOverride;

    private static final ReusableResourcePool<
            RuntimeKey, KompileLocalServingBootstrap.StartupResult> POOL =
            new ReusableResourcePool<>(
                    "local-model-runtime-pool",
                    LocalServingRuntimePool::idleMillis,
                    LocalServingRuntimePool::maxRuntimes,
                    LocalServingRuntimePool::isAlive,
                    KompileLocalServingBootstrap.StartupResult::close);

    static {
        SessionRestartLauncher.registerRestartCleanup(POOL::close);
        Runtime.getRuntime().addShutdownHook(new Thread(
                POOL::close, "local-model-runtime-pool-shutdown"));
    }

    private LocalServingRuntimePool() {
    }

    /** Existing resident children only; monitoring must never launch or keep a model warm. */
    static List<KompileLocalServingBootstrap.StartupResult> residentRuntimes() {
        return POOL.resourcesSnapshot();
    }

    public static Lease acquire(ChatConfig config, int timeoutSeconds)
            throws KompileLocalServingBootstrap.BootstrapException {
        return acquire(config, timeoutSeconds, null);
    }

    public static Lease acquire(
            ChatConfig config,
            int timeoutSeconds,
            java.util.function.Consumer<KompileLocalServingBootstrap.StartupProgress> progress)
            throws KompileLocalServingBootstrap.BootstrapException {
        return acquire(chatRequest(config, timeoutSeconds, progress));
    }

    /** A binding that starts nothing now; the runtime launches on the first request. */
    public static Binding bindingFor(ChatConfig config, int timeoutSeconds) {
        return new Binding(chatRequest(config, timeoutSeconds, null));
    }

    private static RuntimeRequest chatRequest(ChatConfig config, int timeoutSeconds) {
        return chatRequest(config, timeoutSeconds, null);
    }

    private static RuntimeRequest chatRequest(
            ChatConfig config,
            int timeoutSeconds,
            java.util.function.Consumer<KompileLocalServingBootstrap.StartupProgress> progress) {
        Objects.requireNonNull(config, "config");
        String requestedModel = normalizeModelId(config.getModel());
        boolean prefixCacheEnabled = config.promptCacheRetention()
                != ProviderPromptCacheCapabilities.Retention.NONE;
        Map<String, Object> cacheOptions = new LinkedHashMap<>();
        cacheOptions.put("prefixCacheEnabled", prefixCacheEnabled);
        applyStandardFixedBufferOptions(cacheOptions, requestedModel, KompileHome.homeDirectory().toPath());
        // When autoSizeRuntimeEnvelope is active, leave prefixCacheMaxBytes unset so
        // GenerationPipeline scales the prefix block pool from real device headroom and model KV
        // geometry (up to 4 GiB) instead of starving full-attention models at a flat 128 MiB cap.
        if (prefixCacheEnabled
                && !Boolean.TRUE.equals(cacheOptions.get("autoSizeRuntimeEnvelope"))
                && !cacheOptions.containsKey("prefixCacheMaxBytes")) {
            cacheOptions.put("prefixCacheMaxBytes", STANDARD_CHAT_PREFIX_CACHE_MAX_BYTES);
        }
        if (progress != null) {
            cacheOptions.put(KompileLocalServingBootstrap.PROGRESS_LISTENER_OPTION, progress);
        }
        return request(requestedModel, null, null, cacheOptions, timeoutSeconds);
    }

    /**
     * Populate hardware- and model-aware runtime sizing options (auto-sizing + persisted
     * overrides from {@code ~/.kompile/local-models/config.json} + system property overrides)
     * on a local serving options map so {@code GenerationPipeline} uses chunked fixed-buffer
     * prefill with zero DSP recompilation across turns without imposing a hardcoded 4096 wall.
     */
    public static void applyStandardFixedBufferOptions(Map<String, Object> options) {
        applyStandardFixedBufferOptions(options, null, KompileHome.homeDirectory().toPath());
    }

    /**
     * Model- and home-scoped overload of {@link #applyStandardFixedBufferOptions(Map)}.
     *
     * <p>Precedence (highest to lowest): explicit entries already in {@code options} &gt;
     * system properties &gt; persisted per-model override &gt; persisted global default &gt;
     * automatic hardware+model sizing ({@code autoSizeRuntimeEnvelope=true}).
     * Setting {@code maxPrefillLength=0} explicitly opts out to variable-shape mode.</p>
     */
    public static void applyStandardFixedBufferOptions(
            Map<String, Object> options, String modelId, Path kompileHome) {
        if (options == null) {
            return;
        }
        LocalModelRuntimeConfig.RuntimeOverrides effective =
                resolveEffectiveOverrides(options, modelId, kompileHome);

        Integer maxPrefill = effective.maxPrefillLength();
        Integer maxKv = effective.maxKvCacheLength();
        Integer prefillChunk = effective.prefillChunkSize();

        // Explicit maxPrefillLength=0 opts out of fixed-buffer & auto-sizing.
        boolean explicitOptOut = maxPrefill != null && maxPrefill == 0;
        boolean autoSize = resolveAutoSizeFlag(options, !explicitOptOut);

        options.put("autoSizeRuntimeEnvelope", autoSize);
        if (explicitOptOut) {
            options.remove("maxPrefillLength");
            if (maxKv != null && maxKv > 0) {
                options.put("maxKvCacheLength", maxKv);
            } else {
                options.remove("maxKvCacheLength");
            }
            options.remove("prefillChunkSize");
            return;
        }

        if (maxPrefill != null && maxPrefill > 0) {
            options.put("maxPrefillLength", maxPrefill);
            if (maxKv != null && maxKv > 0) {
                int effectiveKv = maxKv > maxPrefill
                        ? maxKv
                        : maxPrefill + Math.max(1024, maxPrefill / 2);
                options.put("maxKvCacheLength", effectiveKv);
            }
        } else if (maxKv != null && maxKv > 0) {
            options.put("maxKvCacheLength", maxKv);
        }

        if (prefillChunk != null) {
            options.put("prefillChunkSize", prefillChunk);
        }

        if (effective.maxStreams() != null) {
            options.put("maxStreams", effective.maxStreams());
        }
        if (effective.pagedKvBlockSize() != null) {
            options.put("pagedKvBlockSize", effective.pagedKvBlockSize());
        }
        if (effective.failClosedMemoryAdmission() != null) {
            options.put("failClosedMemoryAdmission", effective.failClosedMemoryAdmission());
        }
        if (effective.decodePipelineDepth() != null) {
            options.put("decodePipelineDepth", effective.decodePipelineDepth());
        }
        if (effective.pagedKvAttention() != null) {
            options.put("pagedKvAttention", effective.pagedKvAttention());
        }
        if (effective.maxQueueDepth() != null) {
            options.put("maxQueueDepth", effective.maxQueueDepth());
        }
        if (effective.enableNgramSpeculation() != null) {
            options.put("enableNgramSpeculation", effective.enableNgramSpeculation());
        }
        if (effective.enableKvPreemption() != null) {
            options.put("enableKvPreemption", effective.enableKvPreemption());
        }
        if (effective.enableKvHostSwap() != null) {
            options.put("enableKvHostSwap", effective.enableKvHostSwap());
        }
        if (effective.enablePersistentPrefixCache() != null) {
            options.put("enablePersistentPrefixCache", effective.enablePersistentPrefixCache());
        }
        if (effective.kvCacheQuantFormat() != null) {
            options.put("kvCacheQuantFormat", effective.kvCacheQuantFormat());
        }
        if (effective.activeKvQuantFormat() != null) {
            options.put("activeKvQuantFormat", effective.activeKvQuantFormat());
        }
        if (effective.enableAsyncDetokenization() != null) {
            options.put("enableAsyncDetokenization", effective.enableAsyncDetokenization());
        }
        if (effective.enableRuntimeLoraHooks() != null) {
            options.put("enableRuntimeLoraHooks", effective.enableRuntimeLoraHooks());
        }
        if (effective.maxNewTokens() != null) {
            options.put("maxNewTokens", effective.maxNewTokens());
        }
        if (effective.speculativeDrafter() != null) {
            options.put("speculativeDrafter", effective.speculativeDrafter());
        }
        if (effective.maxSpeculativeTokens() != null) {
            options.put("maxSpeculativeTokens", effective.maxSpeculativeTokens());
        }
        if (effective.draftModelPath() != null) {
            options.put("draftModelPath", effective.draftModelPath());
        }
        if (effective.mtpHeadPath() != null) {
            options.put("mtpHeadPath", effective.mtpHeadPath());
        }
        if (effective.decodeStrategy() != null) {
            options.put("decodeStrategy", effective.decodeStrategy());
        }
    }

    /**
     * Resolve effective sizing overrides (explicit map > sysprop > persisted per-model > persisted global).
     * Used by both runtime option injection and warm-server compatibility checks.
     */
    public static LocalModelRuntimeConfig.RuntimeOverrides resolveEffectiveOverrides(
            Map<String, Object> options, String modelId, Path kompileHome) {
        LocalModelRuntimeConfig.RuntimeOverrides persisted =
                LocalModelRuntimeConfig.resolveForModel(kompileHome, modelId);

        Integer maxPrefill = resolveNullableNonNegativeInt(
                options, "maxPrefillLength", MAX_PREFILL_LENGTH_PROPERTY, persisted.maxPrefillLength());
        Integer maxKv = resolveNullableNonNegativeInt(
                options, "maxKvCacheLength", MAX_KV_CACHE_LENGTH_PROPERTY, persisted.maxKvCacheLength());
        Integer prefillChunk = resolveNullableNonNegativeInt(
                options, "prefillChunkSize", PREFILL_CHUNK_SIZE_PROPERTY, persisted.prefillChunkSize());
        Integer maxStreams = resolveNullablePositiveInt(
                options, "maxStreams", MAX_STREAMS_PROPERTY, persisted.maxStreams());
        Integer pagedKvBlockSize = resolveNullablePositiveInt(
                options, "pagedKvBlockSize", PAGED_KV_BLOCK_SIZE_PROPERTY, persisted.pagedKvBlockSize());
        Boolean failClosed = resolveNullableBoolean(
                options, "failClosedMemoryAdmission", FAIL_CLOSED_MEMORY_ADMISSION_PROPERTY,
                persisted.failClosedMemoryAdmission());
        Integer decodePipelineDepth = resolveNullablePositiveInt(
                options, "decodePipelineDepth", DECODE_PIPELINE_DEPTH_PROPERTY,
                persisted.decodePipelineDepth());
        Boolean pagedKvAttention = resolveNullableBoolean(
                options, "pagedKvAttention", PAGED_KV_ATTENTION_PROPERTY,
                persisted.pagedKvAttention());
        Integer maxQueueDepth = resolveNullableNonNegativeInt(
                options, "maxQueueDepth", MAX_QUEUE_DEPTH_PROPERTY, persisted.maxQueueDepth());
        Boolean enableNgramSpeculation = resolveNullableBoolean(
                options, "enableNgramSpeculation", NGRAM_SPECULATION_PROPERTY,
                persisted.enableNgramSpeculation());
        Boolean enableKvPreemption = resolveNullableBoolean(
                options, "enableKvPreemption", KV_PREEMPTION_PROPERTY,
                persisted.enableKvPreemption());
        Boolean enableKvHostSwap = resolveNullableBoolean(
                options, "enableKvHostSwap", KV_HOST_SWAP_PROPERTY,
                persisted.enableKvHostSwap());
        Boolean enablePersistentPrefixCache = resolveNullableBoolean(
                options, "enablePersistentPrefixCache", PERSISTENT_PREFIX_CACHE_PROPERTY,
                persisted.enablePersistentPrefixCache());
        String kvCacheQuantFormat = resolveNullableKvQuantFormat(
                options, "kvCacheQuantFormat", KV_CACHE_QUANT_FORMAT_PROPERTY,
                persisted.kvCacheQuantFormat());
        String activeKvQuantFormat = resolveNullableKvQuantFormat(
                options, "activeKvQuantFormat", ACTIVE_KV_QUANT_FORMAT_PROPERTY,
                persisted.activeKvQuantFormat());
        Boolean enableAsyncDetokenization = resolveNullableBoolean(
                options, "enableAsyncDetokenization", ASYNC_DETOKENIZATION_PROPERTY,
                persisted.enableAsyncDetokenization());
        Boolean enableRuntimeLoraHooks = resolveNullableBoolean(
                options, "enableRuntimeLoraHooks", RUNTIME_LORA_HOOKS_PROPERTY,
                persisted.enableRuntimeLoraHooks());
        Integer maxNewTokens = resolveNullablePositiveInt(
                options, "maxNewTokens", MAX_NEW_TOKENS_PROPERTY,
                persisted.maxNewTokens());
        String speculativeDrafter = resolveNullableParsedString(
                options, "speculativeDrafter", SPECULATIVE_DRAFTER_PROPERTY,
                persisted.speculativeDrafter(), LocalModelRuntimeConfig::parseSpeculativeDrafterSetting);
        Integer maxSpeculativeTokens = resolveNullableNonNegativeInt(
                options, "maxSpeculativeTokens", MAX_SPECULATIVE_TOKENS_PROPERTY,
                persisted.maxSpeculativeTokens());
        String draftModelPath = resolveNullableParsedString(
                options, "draftModelPath", DRAFT_MODEL_PATH_PROPERTY,
                persisted.draftModelPath(), LocalModelRuntimeConfig::parseDraftModelPathSetting);
        String mtpHeadPath = resolveNullableParsedString(
                options, "mtpHeadPath", MTP_HEAD_PATH_PROPERTY,
                persisted.mtpHeadPath(), LocalModelRuntimeConfig::parseDraftModelPathSetting);
        String decodeStrategy = resolveNullableParsedString(
                options, "decodeStrategy", DECODE_STRATEGY_PROPERTY,
                persisted.decodeStrategy(), LocalModelRuntimeConfig::parseDecodeStrategySetting);
        return new LocalModelRuntimeConfig.RuntimeOverrides(
                maxPrefill, maxKv, prefillChunk,
                maxStreams, pagedKvBlockSize, failClosed, decodePipelineDepth, pagedKvAttention,
                maxQueueDepth, enableNgramSpeculation, enableKvPreemption, enableKvHostSwap,
                enablePersistentPrefixCache,
                kvCacheQuantFormat, activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                null, null, maxNewTokens,
                speculativeDrafter, maxSpeculativeTokens, draftModelPath, decodeStrategy, mtpHeadPath);
    }

    /** Deterministic signature of effective sizing + diagnostics overrides for warm-server reuse matching. */
    public static String runtimeSizingSignature(Path kompileHome, String modelId) {
        return runtimeSizingSignature(Map.of(), kompileHome, modelId);
    }

    /**
     * Deterministic signature computed from the exact effective runtime options + persisted config
     * + diagnostics overrides. Used by both explicit {@code startServer} and auto {@code ensureWarmServer}
     * so manually started servers always match warm reuse probes.
     */
    public static String runtimeSizingSignature(
            Map<String, Object> options, Path kompileHome, String modelId) {
        LocalModelRuntimeConfig.RuntimeOverrides eff =
                resolveEffectiveOverrides(options == null ? Map.of() : options, modelId, kompileHome);
        boolean autoSize = resolveAutoSizeFlag(
                options == null ? Map.of() : options,
                !(eff.maxPrefillLength() != null && eff.maxPrefillLength() == 0));
        LocalModelDiagnosticsConfig diag = LocalModelDiagnosticsConfig.load(kompileHome);
        return eff.signature() + ",auto=" + autoSize + ";" + diag.signature();
    }

    /** Evict all resident pooled runtimes (e.g. after runtime sizing config changes). */
    public static void evictResidentRuntimes() {
        POOL.close();
    }

    private static boolean resolveAutoSizeFlag(Map<String, Object> options, boolean defaultValue) {
        if (options != null && options.containsKey("autoSizeRuntimeEnvelope")
                && options.get("autoSizeRuntimeEnvelope") != null) {
            Object raw = options.get("autoSizeRuntimeEnvelope");
            if (raw instanceof Boolean b) {
                return b;
            }
            return Boolean.parseBoolean(raw.toString().trim());
        }
        String prop = System.getProperty(AUTO_SIZE_PROPERTY);
        if (prop != null && !prop.isBlank()) {
            return Boolean.parseBoolean(prop.trim());
        }
        return defaultValue;
    }

    private static Integer resolveNullableNonNegativeInt(
            Map<String, Object> options, String key, String sysProp, Integer persistedDefault) {
        if (options != null && options.containsKey(key)) {
            Object raw = options.get(key);
            if (raw == null) {
                return null;
            }
            return parseNullableNonNegativeInt(raw, persistedDefault);
        }
        String prop = System.getProperty(sysProp);
        if (prop != null) {
            if (prop.isBlank() || "auto".equalsIgnoreCase(prop.trim())) {
                return null;
            }
            return parseNullableNonNegativeInt(prop, persistedDefault);
        }
        return persistedDefault;
    }

    private static Integer resolveNullablePositiveInt(
            Map<String, Object> options, String key, String sysProp, Integer persistedDefault) {
        Integer value = resolveNullableNonNegativeInt(options, key, sysProp, persistedDefault);
        return (value != null && value > 0) ? value : null;
    }

    private static Boolean resolveNullableBoolean(
            Map<String, Object> options, String key, String sysProp, Boolean persistedDefault) {
        if (options != null && options.containsKey(key)) {
            Object raw = options.get(key);
            if (raw == null) {
                return null;
            }
            if (raw instanceof Boolean b) {
                return b;
            }
            return Boolean.parseBoolean(raw.toString().trim());
        }
        String prop = System.getProperty(sysProp);
        if (prop != null && !prop.isBlank()) {
            if ("auto".equalsIgnoreCase(prop.trim())) {
                return null;
            }
            return Boolean.parseBoolean(prop.trim());
        }
        return persistedDefault;
    }

    private static String resolveNullableParsedString(
            Map<String, Object> options,
            String key,
            String sysProp,
            String persistedDefault,
            java.util.function.Function<String, String> parser) {
        if (options != null && options.containsKey(key)) {
            Object raw = options.get(key);
            if (raw == null) {
                return null;
            }
            try {
                return parser.apply(raw.toString());
            } catch (IllegalArgumentException ignored) {
                return persistedDefault;
            }
        }
        String prop = System.getProperty(sysProp);
        if (prop != null && !prop.isBlank()) {
            try {
                return parser.apply(prop);
            } catch (IllegalArgumentException ignored) {
                return persistedDefault;
            }
        }
        return persistedDefault;
    }

    private static String resolveNullableKvQuantFormat(
            Map<String, Object> options, String key, String sysProp, String persistedDefault) {
        if (options != null && options.containsKey(key)) {
            Object raw = options.get(key);
            if (raw == null) {
                return null;
            }
            try {
                return LocalModelRuntimeConfig.parseKvQuantFormatSetting(raw.toString(), key);
            } catch (IllegalArgumentException ignored) {
                return persistedDefault;
            }
        }
        String prop = System.getProperty(sysProp);
        if (prop != null && !prop.isBlank()) {
            try {
                return LocalModelRuntimeConfig.parseKvQuantFormatSetting(prop, key);
            } catch (IllegalArgumentException ignored) {
                return persistedDefault;
            }
        }
        return persistedDefault;
    }

    private static Integer parseNullableNonNegativeInt(Object raw, Integer fallback) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            int value = number.intValue();
            return value >= 0 ? value : fallback;
        }
        String text = raw.toString().trim();
        if (text.isEmpty() || "auto".equalsIgnoreCase(text)) {
            return null;
        }
        try {
            return LocalModelRuntimeConfig.parseTokenSetting(text);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    public static Lease acquire(
            String modelId,
            Path modelPath,
            Path tokenizerPath,
            Map<String, Object> runtimeOptions,
            int timeoutSeconds) throws KompileLocalServingBootstrap.BootstrapException {
        return acquire(request(
                normalizeModelId(modelId), modelPath, tokenizerPath,
                runtimeOptions, timeoutSeconds));
    }

    private static Lease acquire(RuntimeRequest request)
            throws KompileLocalServingBootstrap.BootstrapException {
        try {
            long waitMillis = TimeUnit.SECONDS.toMillis(Math.max(1, request.timeoutSeconds()));
            return new Lease(POOL.acquire(
                    request.key(),
                    () -> starter.start(request),
                    waitMillis), request);
        } catch (KompileLocalServingBootstrap.BootstrapException failure) {
            throw failure;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new KompileLocalServingBootstrap.BootstrapException(
                    "Interrupted while waiting for a local model runtime lease", failure);
        } catch (Exception failure) {
            throw new KompileLocalServingBootstrap.BootstrapException(
                    "Could not acquire a local model runtime lease: " + failure.getMessage(),
                    failure);
        }
    }

    private static RuntimeRequest request(
            String modelId,
            Path modelPath,
            Path tokenizerPath,
            Map<String, Object> runtimeOptions,
            int timeoutSeconds) {
        Path normalizedModel = normalize(modelPath);
        Path normalizedTokenizer = normalize(tokenizerPath);
        Map<String, Object> options = runtimeOptions == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(runtimeOptions));
        RuntimeKey key = new RuntimeKey(
                modelId,
                artifact(normalizedModel),
                artifact(normalizedTokenizer),
                canonical(runtimeIdentityOptions(options)),
                processConfiguration());
        return new RuntimeRequest(
                modelId, normalizedModel, normalizedTokenizer,
                options, Math.max(1, timeoutSeconds), key);
    }

    private static Map<String, Object> runtimeIdentityOptions(Map<String, Object> options) {
        if (options == null || options.isEmpty()) return Map.of();
        Map<String, Object> identity = new LinkedHashMap<>(options);
        // Correlation and progress callbacks change per lease/request and must never force a duplicate resident model.
        identity.remove("crawlJobId");
        identity.remove("knowledgeBaseId");
        identity.remove("projectRoot");
        identity.remove(KompileLocalServingBootstrap.PROGRESS_LISTENER_OPTION);
        return identity;
    }

    private static boolean isAlive(KompileLocalServingBootstrap.StartupResult runtime) {
        return runtime != null && runtime.process() != null && runtime.process().isAlive();
    }

    private static String normalizeModelId(String modelId) {
        return modelId == null || modelId.isBlank()
                ? "" : modelId.trim();
    }

    private static Path normalize(Path path) {
        return path == null ? null : path.toAbsolutePath().normalize();
    }

    private static ArtifactIdentity artifact(Path path) {
        if (path == null) {
            return null;
        }
        try {
            return new ArtifactIdentity(
                    path,
                    Files.isRegularFile(path) ? Files.size(path) : -1L,
                    Files.exists(path) ? Files.getLastModifiedTime(path).toMillis() : -1L);
        } catch (Exception ignored) {
            return new ArtifactIdentity(path, -1L, -1L);
        }
    }

    private static String processConfiguration() {
        TreeMap<String, String> values = new TreeMap<>();
        Properties properties = System.getProperties();
        for (String property : List.of(
                KompileLocalServingBootstrap.SERVING_EXECUTABLE_PROPERTY,
                KompileLocalServingBootstrap.SERVING_JAR_PROPERTY,
                KompileLocalServingBootstrap.JAVA_EXECUTABLE_PROPERTY,
                KompileLocalServingBootstrap.HEAP_PROPERTY,
                KompileLocalServingBootstrap.PORT_PROPERTY,
                "kompile.home",
                "user.home")) {
            values.put("property:" + property, properties.getProperty(property, ""));
        }
        Map<String, String> environment = System.getenv();
        for (String variable : List.of(
                KompileLocalServingBootstrap.SERVING_EXECUTABLE_ENV,
                KompileLocalServingBootstrap.SERVING_JAR_ENV,
                KompileLocalServingBootstrap.MODEL_ENV,
                KompileLocalServingBootstrap.TOKENIZER_ENV,
                "KOMPILE_HOME",
                "JAVA_HOME",
                "PATH")) {
            values.put("environment:" + variable, environment.getOrDefault(variable, ""));
        }
        return canonical(values);
    }

    private static String canonical(Object value) {
        StringBuilder out = new StringBuilder();
        appendCanonical(out, value);
        return out.toString();
    }

    private static void appendCanonical(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Path path) {
            appendScalar(out, "path", path.toAbsolutePath().normalize().toString());
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
            entries.sort(Comparator.comparing(entry -> String.valueOf(entry.getKey())));
            for (Map.Entry<?, ?> entry : entries) {
                appendScalar(out, "key", String.valueOf(entry.getKey()));
                appendCanonical(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof Iterable<?> values) {
            out.append('[');
            for (Object item : values) {
                appendCanonical(out, item);
            }
            out.append(']');
        } else if (value.getClass().isArray()) {
            out.append('[');
            int length = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < length; i++) {
                appendCanonical(out, java.lang.reflect.Array.get(value, i));
            }
            out.append(']');
        } else {
            appendScalar(out, value.getClass().getName(), String.valueOf(value));
        }
    }

    private static void appendScalar(StringBuilder out, String type, String value) {
        out.append(type.length()).append(':').append(type)
                .append(value.length()).append(':').append(value);
    }

    private static long idleMillis() {
        Long override = idleMillisOverride;
        return override != null
                ? override : Long.getLong(IDLE_MILLIS_PROPERTY, DEFAULT_IDLE_MILLIS);
    }

    private static int maxRuntimes() {
        Integer override = maxRuntimesOverride;
        return override != null
                ? override : Integer.getInteger(MAX_RUNTIMES_PROPERTY, DEFAULT_MAX_RUNTIMES);
    }

    static void resetForTests() {
        POOL.clear();
        starter = DEFAULT_STARTER;
        idleMillisOverride = null;
        maxRuntimesOverride = null;
    }

    static int pooledCount() {
        return POOL.pooledCount();
    }

    static void setIdleMillisForTests(long millis) {
        idleMillisOverride = millis;
    }

    static void setMaxRuntimesForTests(int maximum) {
        maxRuntimesOverride = maximum;
    }

    static void setStarterForTests(RuntimeStarter testStarter) {
        starter = Objects.requireNonNull(testStarter, "testStarter");
    }

    /** True when a test has replaced the default runtime starter seam. */
    public static boolean isUsingCustomTestStarter() {
        return starter != DEFAULT_STARTER;
    }
}
