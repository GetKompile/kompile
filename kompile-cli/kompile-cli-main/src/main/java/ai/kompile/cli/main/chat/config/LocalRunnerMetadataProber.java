/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.http.KompileHttpClient;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.utils.LocalModelMetadata;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Reconciles live metadata (thinking/reasoning controls and context window) from loopback
 * local model runners: Kompile serving/staging ({@code /api/llm/status}), Ollama
 * ({@code /api/tags}, {@code /api/show}), LM Studio ({@code /api/v0/models}), and
 * llama.cpp ({@code /props}).
 *
 * <p>Only ever probes loopback origins ({@link ModelContextResolver#isLocalEndpoint}) with tight
 * bounded timeouts so remote providers and unreachable local ports are never slowed down.</p>
 */
public final class LocalRunnerMetadataProber {

    private static final Duration PROBE_TIMEOUT = Duration.ofMillis(1_500);
    private static final int MAX_OLLAMA_SHOW_PROBES = 12;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @FunctionalInterface
    interface HttpFetcher {
        Optional<JsonNode> fetch(String method, URI uri, String jsonBody);
    }

    /** Live status metadata reported by Kompile serving or staging ({@code /api/llm/status}). */
    public record KompileStatusMetadata(
            String modelId,
            int maxContextLength,
            int maxOutputTokens,
            Boolean supportsImageInput,
            List<String> thinkingVariants,
            Map<String, String> thinkingLabels,
            String defaultThinking,
            String thinkingToggleArgument,
            String thinkingEffortArgument,
            int declaredContextLength,
            int maxPrefillLength,
            int maxKvCacheLength,
            int prefillChunkSize,
            String sizingMode,
            String runtimeSizingSummary,
            long estimatedMemoryBytes,
            long availableMemoryBytes,
            boolean continuousBatching,
            int maxStreams,
            int activeStreams,
            int queuedStreams,
            int inFlightRequests,
            long idleShutdownMs,
            long idleRemainingMs,
            String activeDecodeMode,
            String activeSpeculativeDrafter,
            String configuredSpeculativeDrafter,
            String configuredDecodeStrategy,
            int maxSpeculativeTokens,
            Boolean bundledMtpDetected,
            Boolean bundledMtpActive,
            String bundledMtpDisabledReason,
            Boolean speculativeSupported,
            String speculativeDisabledReason,
            Boolean draftModelLoaded,
            String draftModelPath,
            long speculativeProposedTokens,
            long speculativeAcceptedTokens,
            long speculativeSteps,
            double speculativeAcceptanceRate,
            double meanTokensPerStep,
            String mtpHeadSource,
            String mtpHeadFormat,
            String mtpHeadPath) {
        public KompileStatusMetadata(
                String modelId,
                int maxContextLength,
                int maxOutputTokens,
                Boolean supportsImageInput,
                List<String> thinkingVariants,
                Map<String, String> thinkingLabels,
                String defaultThinking,
                String thinkingToggleArgument,
                String thinkingEffortArgument,
                int declaredContextLength,
                int maxPrefillLength,
                int maxKvCacheLength,
                int prefillChunkSize,
                String sizingMode,
                String runtimeSizingSummary,
                long estimatedMemoryBytes,
                long availableMemoryBytes,
                boolean continuousBatching,
                int maxStreams,
                int activeStreams,
                int queuedStreams,
                int inFlightRequests,
                long idleShutdownMs,
                long idleRemainingMs,
                String activeDecodeMode,
                String activeSpeculativeDrafter,
                String configuredSpeculativeDrafter,
                String configuredDecodeStrategy,
                int maxSpeculativeTokens,
                Boolean bundledMtpDetected,
                Boolean bundledMtpActive,
                String bundledMtpDisabledReason,
                Boolean speculativeSupported,
                String speculativeDisabledReason,
                Boolean draftModelLoaded,
                String draftModelPath,
                long speculativeProposedTokens,
                long speculativeAcceptedTokens,
                long speculativeSteps,
                double speculativeAcceptanceRate,
                double meanTokensPerStep) {
            this(modelId, maxContextLength, maxOutputTokens, supportsImageInput,
                    thinkingVariants, thinkingLabels, defaultThinking,
                    thinkingToggleArgument, thinkingEffortArgument,
                    declaredContextLength, maxPrefillLength, maxKvCacheLength, prefillChunkSize,
                    sizingMode, runtimeSizingSummary, estimatedMemoryBytes, availableMemoryBytes,
                    continuousBatching, maxStreams, activeStreams, queuedStreams,
                    inFlightRequests, idleShutdownMs, idleRemainingMs,
                    activeDecodeMode, activeSpeculativeDrafter, configuredSpeculativeDrafter,
                    configuredDecodeStrategy, maxSpeculativeTokens,
                    bundledMtpDetected, bundledMtpActive, bundledMtpDisabledReason,
                    speculativeSupported, speculativeDisabledReason,
                    draftModelLoaded, draftModelPath,
                    speculativeProposedTokens, speculativeAcceptedTokens, speculativeSteps,
                    speculativeAcceptanceRate, meanTokensPerStep, "", "", "");
        }
        public KompileStatusMetadata(
                String modelId,
                int maxContextLength,
                int maxOutputTokens,
                Boolean supportsImageInput,
                List<String> thinkingVariants,
                Map<String, String> thinkingLabels,
                String defaultThinking,
                String thinkingToggleArgument,
                String thinkingEffortArgument) {
            this(modelId, maxContextLength, maxOutputTokens, supportsImageInput,
                    thinkingVariants, thinkingLabels, defaultThinking,
                    thinkingToggleArgument, thinkingEffortArgument,
                    0, 0, 0, 0, "", "", 0L, 0L,
                    false, 1, 0, 0, 0, 0L, 0L,
                    "", "", "", "", 0, null, null, "", null, "", null, "",
                    0L, 0L, 0L, 0.0, 1.0);
        }

        public KompileStatusMetadata(
                String modelId,
                int maxContextLength,
                int maxOutputTokens,
                Boolean supportsImageInput,
                List<String> thinkingVariants,
                Map<String, String> thinkingLabels,
                String defaultThinking,
                String thinkingToggleArgument,
                String thinkingEffortArgument,
                int declaredContextLength,
                int maxPrefillLength,
                int maxKvCacheLength,
                int prefillChunkSize,
                String sizingMode,
                String runtimeSizingSummary,
                long estimatedMemoryBytes,
                long availableMemoryBytes) {
            this(modelId, maxContextLength, maxOutputTokens, supportsImageInput,
                    thinkingVariants, thinkingLabels, defaultThinking,
                    thinkingToggleArgument, thinkingEffortArgument,
                    declaredContextLength, maxPrefillLength, maxKvCacheLength, prefillChunkSize,
                    sizingMode, runtimeSizingSummary, estimatedMemoryBytes, availableMemoryBytes,
                    false, 1, 0, 0, 0, 0L, 0L,
                    "", "", "", "", 0, null, null, "", null, "", null, "",
                    0L, 0L, 0L, 0.0, 1.0);
        }

        public KompileStatusMetadata(
                String modelId,
                int maxContextLength,
                int maxOutputTokens,
                Boolean supportsImageInput,
                List<String> thinkingVariants,
                Map<String, String> thinkingLabels,
                String defaultThinking,
                String thinkingToggleArgument,
                String thinkingEffortArgument,
                int declaredContextLength,
                int maxPrefillLength,
                int maxKvCacheLength,
                int prefillChunkSize,
                String sizingMode,
                String runtimeSizingSummary,
                long estimatedMemoryBytes,
                long availableMemoryBytes,
                boolean continuousBatching,
                int maxStreams,
                int activeStreams,
                int queuedStreams,
                int inFlightRequests,
                long idleShutdownMs,
                long idleRemainingMs) {
            this(modelId, maxContextLength, maxOutputTokens, supportsImageInput,
                    thinkingVariants, thinkingLabels, defaultThinking,
                    thinkingToggleArgument, thinkingEffortArgument,
                    declaredContextLength, maxPrefillLength, maxKvCacheLength, prefillChunkSize,
                    sizingMode, runtimeSizingSummary, estimatedMemoryBytes, availableMemoryBytes,
                    continuousBatching, maxStreams, activeStreams, queuedStreams,
                    inFlightRequests, idleShutdownMs, idleRemainingMs,
                    "", "", "", "", 0, null, null, "", null, "", null, "",
                    0L, 0L, 0L, 0.0, 1.0);
        }

        public KompileStatusMetadata {
            thinkingVariants = thinkingVariants == null ? List.of() : List.copyOf(thinkingVariants);
            thinkingLabels = thinkingLabels == null ? Map.of() : Map.copyOf(thinkingLabels);
            defaultThinking = defaultThinking == null ? "" : defaultThinking.trim();
            sizingMode = sizingMode == null ? "" : sizingMode.trim();
            runtimeSizingSummary = runtimeSizingSummary == null ? "" : runtimeSizingSummary.trim();
            declaredContextLength = Math.max(0, declaredContextLength);
            maxPrefillLength = Math.max(0, maxPrefillLength);
            maxKvCacheLength = Math.max(0, maxKvCacheLength);
            prefillChunkSize = Math.max(0, prefillChunkSize);
            estimatedMemoryBytes = Math.max(0L, estimatedMemoryBytes);
            availableMemoryBytes = Math.max(0L, availableMemoryBytes);
            maxStreams = Math.max(1, maxStreams);
            activeStreams = Math.max(0, activeStreams);
            queuedStreams = Math.max(0, queuedStreams);
            inFlightRequests = Math.max(0, inFlightRequests);
            idleShutdownMs = Math.max(0L, idleShutdownMs);
            idleRemainingMs = Math.max(0L, idleRemainingMs);
            activeDecodeMode = activeDecodeMode == null ? "" : activeDecodeMode.trim();
            activeSpeculativeDrafter = activeSpeculativeDrafter == null ? "" : activeSpeculativeDrafter.trim();
            configuredSpeculativeDrafter = configuredSpeculativeDrafter == null ? "" : configuredSpeculativeDrafter.trim();
            configuredDecodeStrategy = configuredDecodeStrategy == null ? "" : configuredDecodeStrategy.trim();
            maxSpeculativeTokens = Math.max(0, maxSpeculativeTokens);
            bundledMtpDisabledReason = bundledMtpDisabledReason == null ? "" : bundledMtpDisabledReason.trim();
            speculativeDisabledReason = speculativeDisabledReason == null ? "" : speculativeDisabledReason.trim();
            draftModelPath = draftModelPath == null ? "" : draftModelPath.trim();
            speculativeProposedTokens = Math.max(0L, speculativeProposedTokens);
            speculativeAcceptedTokens = Math.max(0L, speculativeAcceptedTokens);
            speculativeSteps = Math.max(0L, speculativeSteps);
            mtpHeadSource = mtpHeadSource == null ? "" : mtpHeadSource.trim();
            mtpHeadFormat = mtpHeadFormat == null ? "" : mtpHeadFormat.trim();
            mtpHeadPath = mtpHeadPath == null ? "" : mtpHeadPath.trim();
        }

        /**
         * Effective prompt input ceiling enforced by the running server.
         * Never exceeds {@code maxPrefillLength} when fixed-buffer prefill is active.
         */
        public int effectiveInputCeiling() {
            if (maxPrefillLength > 0) {
                return maxContextLength > 0
                        ? Math.min(maxContextLength, maxPrefillLength)
                        : maxPrefillLength;
            }
            if (maxContextLength > 0) {
                return maxContextLength;
            }
            if (maxKvCacheLength > 1) {
                return maxKvCacheLength - 1;
            }
            return declaredContextLength;
        }
    }

    private LocalRunnerMetadataProber() {
    }

    /** Enrich a discovery result when {@code baseUrl} points to a loopback local runner. */
    static ModelDiscovery.Result enrichIfLocal(
            String provider, String baseUrl, ModelDiscovery.Result result) {
        return enrichIfLocal(provider, baseUrl, result, defaultFetcher());
    }

    static ModelDiscovery.Result enrichIfLocal(
            String provider, String baseUrl, ModelDiscovery.Result result, HttpFetcher fetcher) {
        if (result == null || !ModelContextResolver.isLocalEndpoint(baseUrl)) {
            return result;
        }
        String origin = ModelContextResolver.originOf(baseUrl);
        if (origin.isBlank()) {
            return result;
        }

        List<LiveModelDiscovery.Model> baseModels = new ArrayList<>(result.models());
        List<String> endpoints = new ArrayList<>(result.attemptedEndpoints());

        // 1. Kompile staging / serving (/api/llm/status)
        Optional<KompileStatusMetadata> kompileStatus = probeKompileStatus(origin, fetcher);
        if (kompileStatus.isPresent() && baseModels.isEmpty()
                && kompileStatus.get().modelId() != null && !kompileStatus.get().modelId().isBlank()) {
            endpoints.add(origin + "/api/llm/status");
            baseModels.add(toLiveModel(kompileStatus.get()));
        }

        // 2. Ollama (/api/tags + /api/show)
        boolean ollamaDetected = isOllamaHint(provider, origin);
        JsonNode ollamaTags = fetcher.fetch("GET", URI.create(origin + "/api/tags"), null).orElse(null);
        if (ollamaTags != null && ollamaTags.path("models").isArray()) {
            ollamaDetected = true;
            if (baseModels.isEmpty()) {
                endpoints.add(origin + "/api/tags");
                for (JsonNode entry : ollamaTags.path("models")) {
                    String name = entry.path("name").asText(entry.path("model").asText("")).trim();
                    if (!name.isEmpty()) {
                        baseModels.add(new LiveModelDiscovery.Model(name, List.of()));
                    }
                }
            }
        }

        if (baseModels.isEmpty()) {
            return result;
        }

        // 3. LM Studio (/api/v0/models) and llama.cpp (/props) — skip if already confirmed Kompile/Ollama
        Map<String, LiveModelDiscovery.Model> lmStudioById = Map.of();
        LlamaCppProps llamaProps = null;
        if (kompileStatus.isEmpty() && !ollamaDetected) {
            lmStudioById = probeLmStudioModels(origin, fetcher);
            if (lmStudioById.isEmpty()) {
                llamaProps = probeLlamaCppProps(origin, fetcher).orElse(null);
            }
        }

        List<LiveModelDiscovery.Model> enriched = new ArrayList<>(baseModels.size());
        int ollamaShowCount = 0;
        for (LiveModelDiscovery.Model model : baseModels) {
            LiveModelDiscovery.Model current = model;
            if (kompileStatus.isPresent()
                    && kompileStatus.get().modelId() != null
                    && kompileStatus.get().modelId().equalsIgnoreCase(current.id())) {
                current = merge(current, toLiveModel(kompileStatus.get()));
            }
            if (ollamaDetected && ollamaShowCount < MAX_OLLAMA_SHOW_PROBES
                    && (current.variants().isEmpty() || current.contextWindow() <= 0)) {
                ollamaShowCount++;
                Optional<LiveModelDiscovery.Model> shown = probeOllamaShow(origin, current.id(), fetcher);
                if (shown.isPresent()) {
                    current = merge(current, shown.get());
                }
            }
            LiveModelDiscovery.Model lms = lmStudioById.get(current.id().toLowerCase(Locale.ROOT));
            if (lms != null) {
                current = merge(current, lms);
            }
            if (llamaProps != null) {
                current = merge(current, llamaProps.toModel(current.id()));
            }
            enriched.add(current);
        }

        if (result.isUsable()) {
            return ModelDiscovery.Result.success(enriched, endpoints);
        }
        return ModelDiscovery.Result.success(enriched, endpoints);
    }

    /** Probe a running Kompile serving or staging server's {@code /api/llm/status}. */
    public static Optional<KompileStatusMetadata> probeKompileStatus(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return Optional.empty();
        return probeKompileStatus(ModelContextResolver.originOf(baseUrl), defaultFetcher());
    }

    static Optional<KompileStatusMetadata> probeKompileStatus(String origin, HttpFetcher fetcher) {
        JsonNode root = fetcher.fetch("GET", URI.create(origin + "/api/llm/status"), null).orElse(null);
        if (root == null || !root.isObject() || !root.path("loaded").asBoolean(false)) {
            return Optional.empty();
        }
        String modelId = root.path("modelId").asText("").trim();
        if (modelId.isEmpty()) return Optional.empty();
        int maxContext = Math.max(0, root.path("maxContextLength").asInt(0));
        int maxOutput = Math.max(0, root.path("maxOutputTokens").asInt(root.path("maxOutputLength").asInt(0)));
        Boolean supportsImage = root.path("supportsImageInput").isBoolean()
                ? root.path("supportsImageInput").booleanValue() : null;
        List<String> variants = new ArrayList<>();
        if (root.path("thinkingVariants").isArray()) {
            for (JsonNode v : root.path("thinkingVariants")) {
                String text = v.asText("").trim();
                if (!text.isEmpty()) variants.add(text);
            }
        }
        Map<String, String> labels = new LinkedHashMap<>();
        if (root.path("thinkingLabels").isObject()) {
            root.path("thinkingLabels").fields().forEachRemaining(entry -> {
                if (entry.getValue().isTextual()) {
                    labels.put(entry.getKey(), entry.getValue().asText());
                }
            });
        }
        String defaultThinking = root.path("defaultThinking").asText("").trim();
        String toggleArg = root.path("thinkingToggleArgument").isTextual()
                ? root.path("thinkingToggleArgument").asText() : null;
        String effortArg = root.path("thinkingEffortArgument").isTextual()
                ? root.path("thinkingEffortArgument").asText() : null;
        int declaredContext = Math.max(0, root.path("declaredContextLength").asInt(0));
        int maxPrefill = Math.max(0, root.path("maxPrefillLength").asInt(0));
        int maxKv = Math.max(0, root.path("maxKvCacheLength").asInt(0));
        int prefillChunk = Math.max(0, root.path("prefillChunkSize").asInt(0));
        String sizingMode = root.path("sizingMode").asText("").trim();
        String sizingSummary = root.path("runtimeSizingSummary").asText("").trim();
        long estMem = Math.max(0L, root.path("estimatedMemoryBytes").asLong(0L));
        long availMem = Math.max(0L, root.path("availableMemoryBytes").asLong(0L));
        JsonNode cb = root.path("continuousBatchStats");
        boolean continuousBatching = root.path("continuousBatching").asBoolean(
                cb.isObject() && cb.path("enabled").asBoolean(false));
        int maxStreams = Math.max(1, cb.isObject() ? cb.path("maxStreams").asInt(1) : 1);
        int inFlight = Math.max(0, root.path("inFlightRequests").asInt(
                root.path("inflightGenerations").asInt(0)));
        int activeStreams = cb.isObject() && cb.has("activeStreams")
                ? Math.max(0, cb.path("activeStreams").asInt(0))
                : inFlight;
        int queuedStreams = Math.max(
                cb.isObject() ? Math.max(0, cb.path("queuedStreams").asInt(0)) : 0,
                Math.max(0, root.path("queuedRequests").asInt(0)));
        long idleShutdownMs = Math.max(0L, root.path("idleShutdownMs").asLong(0L));
        long idleRemainingMs = Math.max(0L, root.path("idleRemainingMs").asLong(0L));
        JsonNode decoding = root.path("decoding");
        String activeDecodeMode = textField(root, decoding, "activeDecodeMode");
        String activeSpeculativeDrafter = textField(root, decoding, "activeSpeculativeDrafter");
        String configuredSpeculativeDrafter = textField(root, decoding, "configuredSpeculativeDrafter");
        String configuredDecodeStrategy = textField(root, decoding, "configuredDecodeStrategy");
        int maxSpeculativeTokens = Math.max(0, intField(root, decoding, "maxSpeculativeTokens", 0));
        Boolean bundledMtpDetected = nullableBoolField(root, decoding, "bundledMtpDetected");
        Boolean bundledMtpActive = nullableBoolField(root, decoding, "bundledMtpActive");
        String bundledMtpDisabledReason = textField(root, decoding, "bundledMtpDisabledReason");
        Boolean speculativeSupported = nullableBoolField(root, decoding, "speculativeSupported");
        String speculativeDisabledReason = textField(root, decoding, "speculativeDisabledReason");
        Boolean draftModelLoaded = nullableBoolField(root, decoding, "draftModelLoaded");
        String draftModelPath = textField(root, decoding, "draftModelPath");
        long specProposed = Math.max(0L, longField(root, decoding, "speculativeProposedTokens", 0L));
        long specAccepted = Math.max(0L, longField(root, decoding, "speculativeAcceptedTokens", 0L));
        long specSteps = Math.max(0L, longField(root, decoding, "speculativeSteps", 0L));
        double specAccRate = doubleField(root, decoding, "speculativeAcceptanceRate", 0.0);
        double meanTokPerStep = doubleField(root, decoding, "meanTokensPerStep", 1.0);
        String mtpHeadSource = textField(root, decoding, "mtpHeadSource");
        String mtpHeadFormat = textField(root, decoding, "mtpHeadFormat");
        String mtpHeadPath = textField(root, decoding, "mtpHeadPath");
        return Optional.of(new KompileStatusMetadata(
                modelId, maxContext, maxOutput, supportsImage,
                variants, labels, defaultThinking, toggleArg, effortArg,
                declaredContext, maxPrefill, maxKv, prefillChunk,
                sizingMode, sizingSummary, estMem, availMem,
                continuousBatching, maxStreams, activeStreams, queuedStreams,
                inFlight, idleShutdownMs, idleRemainingMs,
                activeDecodeMode, activeSpeculativeDrafter, configuredSpeculativeDrafter,
                configuredDecodeStrategy, maxSpeculativeTokens,
                bundledMtpDetected, bundledMtpActive, bundledMtpDisabledReason,
                speculativeSupported, speculativeDisabledReason,
                draftModelLoaded, draftModelPath,
                specProposed, specAccepted, specSteps, specAccRate, meanTokPerStep,
                mtpHeadSource, mtpHeadFormat, mtpHeadPath));
    }

    private static String textField(JsonNode root, JsonNode nested, String key) {
        if (root.has(key) && root.get(key).isTextual()) return root.get(key).asText("").trim();
        if (nested != null && nested.isObject() && nested.has(key) && nested.get(key).isTextual()) {
            return nested.get(key).asText("").trim();
        }
        return "";
    }

    private static int intField(JsonNode root, JsonNode nested, String key, int def) {
        if (root.has(key) && root.get(key).isNumber()) return root.get(key).asInt(def);
        if (nested != null && nested.isObject() && nested.has(key) && nested.get(key).isNumber()) {
            return nested.get(key).asInt(def);
        }
        return def;
    }

    private static long longField(JsonNode root, JsonNode nested, String key, long def) {
        if (root.has(key) && root.get(key).isNumber()) return root.get(key).asLong(def);
        if (nested != null && nested.isObject() && nested.has(key) && nested.get(key).isNumber()) {
            return nested.get(key).asLong(def);
        }
        return def;
    }

    private static double doubleField(JsonNode root, JsonNode nested, String key, double def) {
        if (root.has(key) && root.get(key).isNumber()) return root.get(key).asDouble(def);
        if (nested != null && nested.isObject() && nested.has(key) && nested.get(key).isNumber()) {
            return nested.get(key).asDouble(def);
        }
        return def;
    }

    private static Boolean nullableBoolField(JsonNode root, JsonNode nested, String key) {
        if (root.has(key) && root.get(key).isBoolean()) return root.get(key).asBoolean();
        if (nested != null && nested.isObject() && nested.has(key) && nested.get(key).isBoolean()) {
            return nested.get(key).asBoolean();
        }
        return null;
    }

    static LiveModelDiscovery.Model toLiveModel(KompileStatusMetadata status) {
        return new LiveModelDiscovery.Model(
                status.modelId(),
                status.thinkingVariants(),
                status.thinkingLabels(),
                status.defaultThinking(),
                false,
                status.thinkingVariants().isEmpty() ? "" : "local:kompile-status",
                status.effectiveInputCeiling(),
                status.maxOutputTokens());
    }

    private static Optional<LiveModelDiscovery.Model> probeOllamaShow(
            String origin, String modelId, HttpFetcher fetcher) {
        try {
            String body = MAPPER.writeValueAsString(Map.of("name", modelId));
            JsonNode root = fetcher.fetch("POST", URI.create(origin + "/api/show"), body).orElse(null);
            if (root == null || !root.isObject()) return Optional.empty();

            int contextWindow = extractOllamaContextLength(root);
            List<String> variants = List.of();
            Map<String, String> labels = Map.of();
            String defaultVariant = "";
            String source = "";

            String template = root.path("template").asText("");
            if (!template.isBlank()) {
                LocalModelMetadata.ThinkingControls parsed = LocalModelMetadata.parseChatTemplate(template);
                if (parsed.supported()) {
                    variants = parsed.values();
                    labels = parsed.labels();
                    defaultVariant = parsed.defaultValue();
                    source = "local:ollama-template";
                }
            }
            if (variants.isEmpty() && hasCapability(root.path("capabilities"), "thinking", "reasoning")) {
                variants = List.of(LocalModelMetadata.ENABLED, LocalModelMetadata.DISABLED);
                labels = Map.of(
                        LocalModelMetadata.ENABLED, "Thinking on",
                        LocalModelMetadata.DISABLED, "Thinking off");
                source = "local:ollama-show";
            }
            if (variants.isEmpty() && contextWindow <= 0) {
                return Optional.empty();
            }
            return Optional.of(new LiveModelDiscovery.Model(
                    modelId, variants, labels, defaultVariant, false, source, contextWindow, 0));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private static int extractOllamaContextLength(JsonNode root) {
        JsonNode modelInfo = root.path("model_info");
        if (modelInfo.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = modelInfo.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if (entry.getKey().endsWith(".context_length") && entry.getValue().canConvertToInt()) {
                    int val = entry.getValue().intValue();
                    if (val > 0) return val;
                }
            }
        }
        return 0;
    }

    private static Map<String, LiveModelDiscovery.Model> probeLmStudioModels(
            String origin, HttpFetcher fetcher) {
        JsonNode root = fetcher.fetch("GET", URI.create(origin + "/api/v0/models"), null).orElse(null);
        if (root == null || !root.path("data").isArray()) return Map.of();
        Map<String, LiveModelDiscovery.Model> byId = new LinkedHashMap<>();
        for (JsonNode item : root.path("data")) {
            String id = item.path("id").asText("").trim();
            if (id.isEmpty()) continue;
            int ctx = item.path("loaded_context_length").asInt(0);
            if (ctx <= 0) ctx = item.path("max_context_length").asInt(0);
            List<String> variants = List.of();
            Map<String, String> labels = Map.of();
            String source = "";
            if (hasCapability(item.path("capabilities"), "thinking", "reasoning")) {
                variants = List.of(LocalModelMetadata.ENABLED, LocalModelMetadata.DISABLED);
                labels = Map.of(
                        LocalModelMetadata.ENABLED, "Thinking on",
                        LocalModelMetadata.DISABLED, "Thinking off");
                source = "local:lmstudio";
            }
            if (ctx > 0 || !variants.isEmpty()) {
                byId.put(id.toLowerCase(Locale.ROOT), new LiveModelDiscovery.Model(
                        id, variants, labels, "", false, source, ctx, 0));
            }
        }
        return byId;
    }

    private record LlamaCppProps(int contextWindow, LocalModelMetadata.ThinkingControls thinking) {
        LiveModelDiscovery.Model toModel(String modelId) {
            return new LiveModelDiscovery.Model(
                    modelId,
                    thinking.values(),
                    thinking.labels(),
                    thinking.defaultValue(),
                    false,
                    thinking.supported() ? "local:llamacpp-props" : "",
                    contextWindow,
                    0);
        }
    }

    private static Optional<LlamaCppProps> probeLlamaCppProps(String origin, HttpFetcher fetcher) {
        JsonNode root = fetcher.fetch("GET", URI.create(origin + "/props"), null).orElse(null);
        if (root == null || !root.isObject()) return Optional.empty();
        int nCtx = root.path("default_generation_settings").path("n_ctx").asInt(0);
        if (nCtx <= 0) nCtx = root.path("n_ctx").asInt(0);
        String template = root.path("chat_template").asText("");
        LocalModelMetadata.ThinkingControls controls = LocalModelMetadata.parseChatTemplate(template);
        if (nCtx <= 0 && !controls.supported()) {
            return Optional.empty();
        }
        return Optional.of(new LlamaCppProps(nCtx, controls));
    }

    private static boolean hasCapability(JsonNode node, String... targets) {
        if (node == null || node.isMissingNode() || node.isNull()) return false;
        if (node.isArray()) {
            for (JsonNode element : node) {
                String value = element.asText("").trim().toLowerCase(Locale.ROOT);
                for (String target : targets) {
                    if (target.equals(value)) return true;
                }
            }
        } else if (node.isObject()) {
            for (String target : targets) {
                if (node.path(target).asBoolean(false)) return true;
            }
        }
        return false;
    }

    private static LiveModelDiscovery.Model merge(
            LiveModelDiscovery.Model primary, LiveModelDiscovery.Model supplement) {
        List<String> variants = !primary.variants().isEmpty() ? primary.variants() : supplement.variants();
        Map<String, String> labels = !primary.variants().isEmpty()
                ? primary.variantLabels() : supplement.variantLabels();
        String defaultVariant = !primary.defaultVariant().isBlank()
                ? primary.defaultVariant() : supplement.defaultVariant();
        String source = !primary.variants().isEmpty()
                ? primary.capabilitySource() : supplement.capabilitySource();
        int ctx = primary.contextWindow() > 0 ? primary.contextWindow() : supplement.contextWindow();
        int out = primary.maxOutputTokens() > 0 ? primary.maxOutputTokens() : supplement.maxOutputTokens();
        return new LiveModelDiscovery.Model(
                primary.id(), variants, labels, defaultVariant,
                primary.reasoningMandatory() || supplement.reasoningMandatory(),
                source, ctx, out);
    }

    static boolean isOllamaHint(String provider, String origin) {
        if ("ollama".equalsIgnoreCase(provider)) return true;
        if (origin == null) return false;
        try {
            return URI.create(origin).getPort() == 11434;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static HttpFetcher defaultFetcher() {
        HttpClient client = KompileHttpClient.sharedHttpClient(PROBE_TIMEOUT);
        return (method, uri, jsonBody) -> {
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                        .timeout(PROBE_TIMEOUT)
                        .header("Accept", "application/json");
                if ("POST".equalsIgnoreCase(method)) {
                    builder.header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "{}" : jsonBody));
                } else {
                    builder.GET();
                }
                CompletableFuture<HttpResponse<byte[]>> future = client.sendAsync(
                        builder.build(), HttpResponse.BodyHandlers.ofByteArray());
                HttpResponse<byte[]> resp;
                try {
                    resp = future.get(PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    future.cancel(true);
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                } catch (Exception failed) {
                    future.cancel(true);
                    return Optional.empty();
                }
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    return Optional.empty();
                }
                return Optional.ofNullable(MAPPER.readTree(resp.body()));
            } catch (Exception ignored) {
                return Optional.empty();
            }
        };
    }
}
