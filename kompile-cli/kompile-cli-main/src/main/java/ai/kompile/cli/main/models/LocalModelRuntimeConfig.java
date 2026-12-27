/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Persistent global and per-model runtime sizing overrides for local LLM serving
 * ({@code ~/.kompile/local-models/config.json}).
 *
 * <p>Each sizing knob ({@code maxPrefillLength}, {@code maxKvCacheLength}, {@code prefillChunkSize})
 * is three-state:</p>
 * <ul>
 *   <li>{@code null} — {@code auto} (sized automatically from model geometry and hardware memory).</li>
 *   <li>{@code 0} — explicitly disabled (e.g. {@code maxPrefillLength=0} opts out of fixed-buffer
 *       prefill; {@code prefillChunkSize=0} forces monolithic prefill).</li>
 *   <li>{@code > 0} — explicit manual token limit.</li>
 * </ul>
 */
public final class LocalModelRuntimeConfig {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Object IO_LOCK = new Object();

    /**
     * Sizing overrides for either global defaults or one specific model.
     */
    public record RuntimeOverrides(
            Integer maxPrefillLength,
            Integer maxKvCacheLength,
            Integer prefillChunkSize,
            Integer maxStreams,
            Integer pagedKvBlockSize,
            Boolean failClosedMemoryAdmission,
            Integer decodePipelineDepth,
            Boolean pagedKvAttention,
            Integer maxQueueDepth,
            Boolean enableNgramSpeculation,
            Boolean enableKvPreemption,
            Boolean enableKvHostSwap,
            Boolean enablePersistentPrefixCache,
            String kvCacheQuantFormat,
            String activeKvQuantFormat,
            Boolean enableAsyncDetokenization,
            Boolean enableRuntimeLoraHooks,
            Integer idleUnloadMinutes,
            Integer maxResidentServers,
            Integer maxNewTokens,
            String speculativeDrafter,
            Integer maxSpeculativeTokens,
            String draftModelPath,
            String decodeStrategy,
            String mtpHeadPath) {

        public static final RuntimeOverrides AUTO = new RuntimeOverrides(
                null, null, null, null, null, null, null, null,
                null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null);

        public RuntimeOverrides(
                Integer maxPrefillLength,
                Integer maxKvCacheLength,
                Integer prefillChunkSize,
                Integer maxStreams,
                Integer pagedKvBlockSize,
                Boolean failClosedMemoryAdmission,
                Integer decodePipelineDepth,
                Boolean pagedKvAttention,
                Integer maxQueueDepth,
                Boolean enableNgramSpeculation,
                Boolean enableKvPreemption,
                Boolean enableKvHostSwap,
                Boolean enablePersistentPrefixCache,
                String kvCacheQuantFormat,
                String activeKvQuantFormat,
                Boolean enableAsyncDetokenization,
                Boolean enableRuntimeLoraHooks,
                Integer idleUnloadMinutes,
                Integer maxResidentServers,
                Integer maxNewTokens,
                String speculativeDrafter,
                Integer maxSpeculativeTokens,
                String draftModelPath,
                String decodeStrategy) {
            this(maxPrefillLength, maxKvCacheLength, prefillChunkSize,
                    maxStreams, pagedKvBlockSize, failClosedMemoryAdmission,
                    decodePipelineDepth, pagedKvAttention,
                    maxQueueDepth, enableNgramSpeculation, enableKvPreemption, enableKvHostSwap,
                    enablePersistentPrefixCache,
                    kvCacheQuantFormat, activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                    idleUnloadMinutes, maxResidentServers, maxNewTokens,
                    speculativeDrafter, maxSpeculativeTokens, draftModelPath, decodeStrategy, null);
        }

        public RuntimeOverrides(
                Integer maxPrefillLength,
                Integer maxKvCacheLength,
                Integer prefillChunkSize) {
            this(maxPrefillLength, maxKvCacheLength, prefillChunkSize,
                    null, null, null, null, null,
                    null, null, null, null, null,
                    null, null, null, null, null, null, null,
                    null, null, null, null);
        }

        public RuntimeOverrides(
                Integer maxPrefillLength,
                Integer maxKvCacheLength,
                Integer prefillChunkSize,
                Integer maxStreams,
                Integer pagedKvBlockSize,
                Boolean failClosedMemoryAdmission,
                Integer decodePipelineDepth,
                Boolean pagedKvAttention) {
            this(maxPrefillLength, maxKvCacheLength, prefillChunkSize,
                    maxStreams, pagedKvBlockSize, failClosedMemoryAdmission,
                    decodePipelineDepth, pagedKvAttention,
                    null, null, null, null, null,
                    null, null, null, null, null, null, null,
                    null, null, null, null);
        }

        public RuntimeOverrides(
                Integer maxPrefillLength,
                Integer maxKvCacheLength,
                Integer prefillChunkSize,
                Integer maxStreams,
                Integer pagedKvBlockSize,
                Boolean failClosedMemoryAdmission,
                Integer decodePipelineDepth,
                Boolean pagedKvAttention,
                Integer maxQueueDepth,
                Boolean enableNgramSpeculation,
                Boolean enableKvPreemption,
                Boolean enableKvHostSwap,
                Boolean enablePersistentPrefixCache) {
            this(maxPrefillLength, maxKvCacheLength, prefillChunkSize,
                    maxStreams, pagedKvBlockSize, failClosedMemoryAdmission,
                    decodePipelineDepth, pagedKvAttention,
                    maxQueueDepth, enableNgramSpeculation, enableKvPreemption, enableKvHostSwap,
                    enablePersistentPrefixCache,
                    null, null, null, null, null, null, null,
                    null, null, null, null);
        }

        public RuntimeOverrides(
                Integer maxPrefillLength,
                Integer maxKvCacheLength,
                Integer prefillChunkSize,
                Integer maxStreams,
                Integer pagedKvBlockSize,
                Boolean failClosedMemoryAdmission,
                Integer decodePipelineDepth,
                Boolean pagedKvAttention,
                Integer maxQueueDepth,
                Boolean enableNgramSpeculation,
                Boolean enableKvPreemption,
                Boolean enableKvHostSwap,
                Boolean enablePersistentPrefixCache,
                String kvCacheQuantFormat,
                String activeKvQuantFormat,
                Boolean enableAsyncDetokenization,
                Boolean enableRuntimeLoraHooks) {
            this(maxPrefillLength, maxKvCacheLength, prefillChunkSize,
                    maxStreams, pagedKvBlockSize, failClosedMemoryAdmission,
                    decodePipelineDepth, pagedKvAttention,
                    maxQueueDepth, enableNgramSpeculation, enableKvPreemption, enableKvHostSwap,
                    enablePersistentPrefixCache,
                    kvCacheQuantFormat, activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                    null, null, null,
                    null, null, null, null);
        }

        public RuntimeOverrides(
                Integer maxPrefillLength,
                Integer maxKvCacheLength,
                Integer prefillChunkSize,
                Integer maxStreams,
                Integer pagedKvBlockSize,
                Boolean failClosedMemoryAdmission,
                Integer decodePipelineDepth,
                Boolean pagedKvAttention,
                Integer maxQueueDepth,
                Boolean enableNgramSpeculation,
                Boolean enableKvPreemption,
                Boolean enableKvHostSwap,
                Boolean enablePersistentPrefixCache,
                String kvCacheQuantFormat,
                String activeKvQuantFormat,
                Boolean enableAsyncDetokenization,
                Boolean enableRuntimeLoraHooks,
                Integer idleUnloadMinutes,
                Integer maxResidentServers) {
            this(maxPrefillLength, maxKvCacheLength, prefillChunkSize,
                    maxStreams, pagedKvBlockSize, failClosedMemoryAdmission,
                    decodePipelineDepth, pagedKvAttention,
                    maxQueueDepth, enableNgramSpeculation, enableKvPreemption, enableKvHostSwap,
                    enablePersistentPrefixCache,
                    kvCacheQuantFormat, activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                    idleUnloadMinutes, maxResidentServers, null,
                    null, null, null, null);
        }

        public RuntimeOverrides(
                Integer maxPrefillLength,
                Integer maxKvCacheLength,
                Integer prefillChunkSize,
                Integer maxStreams,
                Integer pagedKvBlockSize,
                Boolean failClosedMemoryAdmission,
                Integer decodePipelineDepth,
                Boolean pagedKvAttention,
                Integer maxQueueDepth,
                Boolean enableNgramSpeculation,
                Boolean enableKvPreemption,
                Boolean enableKvHostSwap,
                Boolean enablePersistentPrefixCache,
                String kvCacheQuantFormat,
                String activeKvQuantFormat,
                Boolean enableAsyncDetokenization,
                Boolean enableRuntimeLoraHooks,
                Integer idleUnloadMinutes,
                Integer maxResidentServers,
                Integer maxNewTokens) {
            this(maxPrefillLength, maxKvCacheLength, prefillChunkSize,
                    maxStreams, pagedKvBlockSize, failClosedMemoryAdmission,
                    decodePipelineDepth, pagedKvAttention,
                    maxQueueDepth, enableNgramSpeculation, enableKvPreemption, enableKvHostSwap,
                    enablePersistentPrefixCache,
                    kvCacheQuantFormat, activeKvQuantFormat, enableAsyncDetokenization, enableRuntimeLoraHooks,
                    idleUnloadMinutes, maxResidentServers, maxNewTokens,
                    null, null, null, null);
        }

        public RuntimeOverrides {
            maxPrefillLength = sanitize(maxPrefillLength);
            maxKvCacheLength = sanitize(maxKvCacheLength);
            prefillChunkSize = sanitize(prefillChunkSize);
            maxStreams = sanitizePositive(maxStreams, "maxStreams");
            pagedKvBlockSize = sanitizePositive(pagedKvBlockSize, "pagedKvBlockSize");
            decodePipelineDepth = sanitizePositive(decodePipelineDepth, "decodePipelineDepth");
            maxQueueDepth = sanitize(maxQueueDepth);
            kvCacheQuantFormat = sanitizeKvQuantFormat(kvCacheQuantFormat, "kvCacheQuantFormat");
            activeKvQuantFormat = sanitizeKvQuantFormat(activeKvQuantFormat, "activeKvQuantFormat");
            idleUnloadMinutes = sanitize(idleUnloadMinutes);
            maxResidentServers = sanitizePositive(maxResidentServers, "maxResidentServers");
            maxNewTokens = sanitizePositive(maxNewTokens, "maxNewTokens");
            speculativeDrafter = parseSpeculativeDrafterSetting(speculativeDrafter);
            maxSpeculativeTokens = sanitize(maxSpeculativeTokens);
            draftModelPath = parseDraftModelPathSetting(draftModelPath);
            decodeStrategy = parseDecodeStrategySetting(decodeStrategy);
            mtpHeadPath = parseDraftModelPathSetting(mtpHeadPath);
        }

        private static Integer sanitize(Integer value) {
            if (value == null) {
                return null;
            }
            if (value < 0) {
                throw new IllegalArgumentException("Runtime sizing override must be >= 0, got " + value);
            }
            return value;
        }

        private static Integer sanitizePositive(Integer value, String name) {
            if (value == null) {
                return null;
            }
            if (value <= 0) {
                throw new IllegalArgumentException(name + " must be > 0, got " + value);
            }
            return value;
        }

        private static String sanitizeKvQuantFormat(String value, String name) {
            return parseKvQuantFormatSetting(value, name);
        }

        public boolean isAllAuto() {
            return maxPrefillLength == null
                    && maxKvCacheLength == null
                    && prefillChunkSize == null
                    && maxStreams == null
                    && pagedKvBlockSize == null
                    && failClosedMemoryAdmission == null
                    && decodePipelineDepth == null
                    && pagedKvAttention == null
                    && maxQueueDepth == null
                    && enableNgramSpeculation == null
                    && enableKvPreemption == null
                    && enableKvHostSwap == null
                    && enablePersistentPrefixCache == null
                    && kvCacheQuantFormat == null
                    && activeKvQuantFormat == null
                    && enableAsyncDetokenization == null
                    && enableRuntimeLoraHooks == null
                    && idleUnloadMinutes == null
                    && maxResidentServers == null
                    && maxNewTokens == null
                    && speculativeDrafter == null
                    && maxSpeculativeTokens == null
                    && draftModelPath == null
                    && decodeStrategy == null
                    && mtpHeadPath == null;
        }

        /** Merge non-null fields from {@code this} over {@code fallback}. */
        public RuntimeOverrides mergeOver(RuntimeOverrides fallback) {
            if (fallback == null || fallback.isAllAuto()) {
                return this;
            }
            return new RuntimeOverrides(
                    maxPrefillLength != null ? maxPrefillLength : fallback.maxPrefillLength,
                    maxKvCacheLength != null ? maxKvCacheLength : fallback.maxKvCacheLength,
                    prefillChunkSize != null ? prefillChunkSize : fallback.prefillChunkSize,
                    maxStreams != null ? maxStreams : fallback.maxStreams,
                    pagedKvBlockSize != null ? pagedKvBlockSize : fallback.pagedKvBlockSize,
                    failClosedMemoryAdmission != null ? failClosedMemoryAdmission : fallback.failClosedMemoryAdmission,
                    decodePipelineDepth != null ? decodePipelineDepth : fallback.decodePipelineDepth,
                    pagedKvAttention != null ? pagedKvAttention : fallback.pagedKvAttention,
                    maxQueueDepth != null ? maxQueueDepth : fallback.maxQueueDepth,
                    enableNgramSpeculation != null ? enableNgramSpeculation : fallback.enableNgramSpeculation,
                    enableKvPreemption != null ? enableKvPreemption : fallback.enableKvPreemption,
                    enableKvHostSwap != null ? enableKvHostSwap : fallback.enableKvHostSwap,
                    enablePersistentPrefixCache != null ? enablePersistentPrefixCache : fallback.enablePersistentPrefixCache,
                    kvCacheQuantFormat != null ? kvCacheQuantFormat : fallback.kvCacheQuantFormat,
                    activeKvQuantFormat != null ? activeKvQuantFormat : fallback.activeKvQuantFormat,
                    enableAsyncDetokenization != null ? enableAsyncDetokenization : fallback.enableAsyncDetokenization,
                    enableRuntimeLoraHooks != null ? enableRuntimeLoraHooks : fallback.enableRuntimeLoraHooks,
                    idleUnloadMinutes != null ? idleUnloadMinutes : fallback.idleUnloadMinutes,
                    maxResidentServers != null ? maxResidentServers : fallback.maxResidentServers,
                    maxNewTokens != null ? maxNewTokens : fallback.maxNewTokens,
                    speculativeDrafter != null ? speculativeDrafter : fallback.speculativeDrafter,
                    maxSpeculativeTokens != null ? maxSpeculativeTokens : fallback.maxSpeculativeTokens,
                    draftModelPath != null ? draftModelPath : fallback.draftModelPath,
                    decodeStrategy != null ? decodeStrategy : fallback.decodeStrategy,
                    mtpHeadPath != null ? mtpHeadPath : fallback.mtpHeadPath);
        }

        public ObjectNode toJson() {
            ObjectNode node = MAPPER.createObjectNode();
            putNullableInt(node, "maxPrefillLength", maxPrefillLength);
            putNullableInt(node, "maxKvCacheLength", maxKvCacheLength);
            putNullableInt(node, "prefillChunkSize", prefillChunkSize);
            putNullableInt(node, "maxStreams", maxStreams);
            putNullableInt(node, "pagedKvBlockSize", pagedKvBlockSize);
            putNullableBoolean(node, "failClosedMemoryAdmission", failClosedMemoryAdmission);
            putNullableInt(node, "decodePipelineDepth", decodePipelineDepth);
            putNullableBoolean(node, "pagedKvAttention", pagedKvAttention);
            putNullableInt(node, "maxQueueDepth", maxQueueDepth);
            putNullableBoolean(node, "enableNgramSpeculation", enableNgramSpeculation);
            putNullableBoolean(node, "enableKvPreemption", enableKvPreemption);
            putNullableBoolean(node, "enableKvHostSwap", enableKvHostSwap);
            putNullableBoolean(node, "enablePersistentPrefixCache", enablePersistentPrefixCache);
            putNullableString(node, "kvCacheQuantFormat", kvCacheQuantFormat);
            putNullableString(node, "activeKvQuantFormat", activeKvQuantFormat);
            putNullableBoolean(node, "enableAsyncDetokenization", enableAsyncDetokenization);
            putNullableBoolean(node, "enableRuntimeLoraHooks", enableRuntimeLoraHooks);
            putNullableInt(node, "idleUnloadMinutes", idleUnloadMinutes);
            putNullableInt(node, "maxResidentServers", maxResidentServers);
            putNullableInt(node, "maxNewTokens", maxNewTokens);
            putNullableString(node, "speculativeDrafter", speculativeDrafter);
            putNullableInt(node, "maxSpeculativeTokens", maxSpeculativeTokens);
            putNullableString(node, "draftModelPath", draftModelPath);
            putNullableString(node, "decodeStrategy", decodeStrategy);
            putNullableString(node, "mtpHeadPath", mtpHeadPath);
            return node;
        }

        public static RuntimeOverrides fromJson(JsonNode node) {
            if (node == null || !node.isObject()) {
                return AUTO;
            }
            return new RuntimeOverrides(
                    readNullableNonNegativeInt(node, "maxPrefillLength"),
                    readNullableNonNegativeInt(node, "maxKvCacheLength"),
                    readNullableNonNegativeInt(node, "prefillChunkSize"),
                    readNullablePositiveInt(node, "maxStreams"),
                    readNullablePositiveInt(node, "pagedKvBlockSize"),
                    readNullableBoolean(node, "failClosedMemoryAdmission"),
                    readNullablePositiveInt(node, "decodePipelineDepth"),
                    readNullableBoolean(node, "pagedKvAttention"),
                    readNullableNonNegativeInt(node, "maxQueueDepth"),
                    readNullableBoolean(node, "enableNgramSpeculation"),
                    readNullableBoolean(node, "enableKvPreemption"),
                    readNullableBoolean(node, "enableKvHostSwap"),
                    readNullableBoolean(node, "enablePersistentPrefixCache"),
                    readNullableKvQuantFormat(node, "kvCacheQuantFormat"),
                    readNullableKvQuantFormat(node, "activeKvQuantFormat"),
                    readNullableBoolean(node, "enableAsyncDetokenization"),
                    readNullableBoolean(node, "enableRuntimeLoraHooks"),
                    readNullableNonNegativeInt(node, "idleUnloadMinutes"),
                    readNullablePositiveInt(node, "maxResidentServers"),
                    readNullablePositiveInt(node, "maxNewTokens"),
                    readNullableSpeculativeDrafter(node, "speculativeDrafter"),
                    readNullableNonNegativeInt(node, "maxSpeculativeTokens"),
                    readNullableDraftModelPath(node, "draftModelPath"),
                    readNullableDecodeStrategy(node, "decodeStrategy"),
                    readNullableDraftModelPath(node, "mtpHeadPath"));
        }

        public String signature() {
            StringBuilder sb = new StringBuilder();
            sb.append("p=").append(maxPrefillLength == null ? "auto" : maxPrefillLength)
                    .append(",k=").append(maxKvCacheLength == null ? "auto" : maxKvCacheLength)
                    .append(",c=").append(prefillChunkSize == null ? "auto" : prefillChunkSize);
            if (maxStreams != null) sb.append(",streams=").append(maxStreams);
            if (pagedKvBlockSize != null) sb.append(",pagedBlock=").append(pagedKvBlockSize);
            if (failClosedMemoryAdmission != null) sb.append(",failClosed=").append(failClosedMemoryAdmission);
            if (decodePipelineDepth != null) sb.append(",decodeDepth=").append(decodePipelineDepth);
            if (pagedKvAttention != null) sb.append(",pagedAttn=").append(pagedKvAttention);
            if (maxQueueDepth != null) sb.append(",maxQueue=").append(maxQueueDepth);
            if (enableNgramSpeculation != null) sb.append(",ngramSpec=").append(enableNgramSpeculation);
            if (enableKvPreemption != null) sb.append(",kvPreempt=").append(enableKvPreemption);
            if (enableKvHostSwap != null) sb.append(",kvHostSwap=").append(enableKvHostSwap);
            if (enablePersistentPrefixCache != null) sb.append(",persistPrefix=").append(enablePersistentPrefixCache);
            if (kvCacheQuantFormat != null) sb.append(",coldKvQuant=").append(kvCacheQuantFormat);
            if (activeKvQuantFormat != null) sb.append(",activeKvQuant=").append(activeKvQuantFormat);
            if (enableAsyncDetokenization != null) sb.append(",asyncDetok=").append(enableAsyncDetokenization);
            if (enableRuntimeLoraHooks != null) sb.append(",loraHooks=").append(enableRuntimeLoraHooks);
            if (maxNewTokens != null) sb.append(",out=").append(maxNewTokens);
            if (speculativeDrafter != null) sb.append(",specDrafter=").append(speculativeDrafter);
            if (maxSpeculativeTokens != null) sb.append(",specK=").append(maxSpeculativeTokens);
            if (draftModelPath != null) sb.append(",draft=").append(draftModelPath);
            if (decodeStrategy != null) sb.append(",decode=").append(decodeStrategy);
            if (mtpHeadPath != null) sb.append(",mtpHead=").append(mtpHeadPath);
            return sb.toString();
        }
    }

    /** Field-selective update patch for {@link #applyPatch(Path, String, RuntimePatch)}. */
    public record RuntimePatch(
            Integer maxPrefillLength, boolean setMaxPrefillLength,
            Integer maxKvCacheLength, boolean setMaxKvCacheLength,
            Integer prefillChunkSize, boolean setPrefillChunkSize,
            Integer maxStreams, boolean setMaxStreams,
            Integer pagedKvBlockSize, boolean setPagedKvBlockSize,
            Boolean failClosedMemoryAdmission, boolean setFailClosedMemoryAdmission,
            Integer decodePipelineDepth, boolean setDecodePipelineDepth,
            Boolean pagedKvAttention, boolean setPagedKvAttention,
            Integer maxQueueDepth, boolean setMaxQueueDepth,
            Boolean enableNgramSpeculation, boolean setEnableNgramSpeculation,
            Boolean enableKvPreemption, boolean setEnableKvPreemption,
            Boolean enableKvHostSwap, boolean setEnableKvHostSwap,
            Boolean enablePersistentPrefixCache, boolean setEnablePersistentPrefixCache,
            String kvCacheQuantFormat, boolean setKvCacheQuantFormat,
            String activeKvQuantFormat, boolean setActiveKvQuantFormat,
            Boolean enableAsyncDetokenization, boolean setEnableAsyncDetokenization,
            Boolean enableRuntimeLoraHooks, boolean setEnableRuntimeLoraHooks,
            Integer idleUnloadMinutes, boolean setIdleUnloadMinutes,
            Integer maxResidentServers, boolean setMaxResidentServers,
            Integer maxNewTokens, boolean setMaxNewTokens,
            String speculativeDrafter, boolean setSpeculativeDrafter,
            Integer maxSpeculativeTokens, boolean setMaxSpeculativeTokens,
            String draftModelPath, boolean setDraftModelPath,
            String decodeStrategy, boolean setDecodeStrategy,
            String mtpHeadPath, boolean setMtpHeadPath) {

        public RuntimePatch(
                Integer maxPrefillLength, boolean setMaxPrefillLength,
                Integer maxKvCacheLength, boolean setMaxKvCacheLength,
                Integer prefillChunkSize, boolean setPrefillChunkSize,
                Integer maxStreams, boolean setMaxStreams,
                Integer pagedKvBlockSize, boolean setPagedKvBlockSize,
                Boolean failClosedMemoryAdmission, boolean setFailClosedMemoryAdmission,
                Integer decodePipelineDepth, boolean setDecodePipelineDepth,
                Boolean pagedKvAttention, boolean setPagedKvAttention,
                Integer maxQueueDepth, boolean setMaxQueueDepth,
                Boolean enableNgramSpeculation, boolean setEnableNgramSpeculation,
                Boolean enableKvPreemption, boolean setEnableKvPreemption,
                Boolean enableKvHostSwap, boolean setEnableKvHostSwap,
                Boolean enablePersistentPrefixCache, boolean setEnablePersistentPrefixCache,
                String kvCacheQuantFormat, boolean setKvCacheQuantFormat,
                String activeKvQuantFormat, boolean setActiveKvQuantFormat,
                Boolean enableAsyncDetokenization, boolean setEnableAsyncDetokenization,
                Boolean enableRuntimeLoraHooks, boolean setEnableRuntimeLoraHooks,
                Integer idleUnloadMinutes, boolean setIdleUnloadMinutes,
                Integer maxResidentServers, boolean setMaxResidentServers,
                Integer maxNewTokens, boolean setMaxNewTokens,
                String speculativeDrafter, boolean setSpeculativeDrafter,
                Integer maxSpeculativeTokens, boolean setMaxSpeculativeTokens,
                String draftModelPath, boolean setDraftModelPath,
                String decodeStrategy, boolean setDecodeStrategy) {
            this(maxPrefillLength, setMaxPrefillLength, maxKvCacheLength, setMaxKvCacheLength,
                    prefillChunkSize, setPrefillChunkSize, maxStreams, setMaxStreams,
                    pagedKvBlockSize, setPagedKvBlockSize, failClosedMemoryAdmission, setFailClosedMemoryAdmission,
                    decodePipelineDepth, setDecodePipelineDepth, pagedKvAttention, setPagedKvAttention,
                    maxQueueDepth, setMaxQueueDepth, enableNgramSpeculation, setEnableNgramSpeculation,
                    enableKvPreemption, setEnableKvPreemption, enableKvHostSwap, setEnableKvHostSwap,
                    enablePersistentPrefixCache, setEnablePersistentPrefixCache,
                    kvCacheQuantFormat, setKvCacheQuantFormat, activeKvQuantFormat, setActiveKvQuantFormat,
                    enableAsyncDetokenization, setEnableAsyncDetokenization, enableRuntimeLoraHooks, setEnableRuntimeLoraHooks,
                    idleUnloadMinutes, setIdleUnloadMinutes, maxResidentServers, setMaxResidentServers,
                    maxNewTokens, setMaxNewTokens,
                    speculativeDrafter, setSpeculativeDrafter, maxSpeculativeTokens, setMaxSpeculativeTokens,
                    draftModelPath, setDraftModelPath, decodeStrategy, setDecodeStrategy,
                    null, false);
        }

        public RuntimePatch(
                Integer maxPrefillLength, boolean setMaxPrefillLength,
                Integer maxKvCacheLength, boolean setMaxKvCacheLength,
                Integer prefillChunkSize, boolean setPrefillChunkSize,
                Integer maxStreams, boolean setMaxStreams,
                Integer pagedKvBlockSize, boolean setPagedKvBlockSize,
                Boolean failClosedMemoryAdmission, boolean setFailClosedMemoryAdmission,
                Integer decodePipelineDepth, boolean setDecodePipelineDepth,
                Boolean pagedKvAttention, boolean setPagedKvAttention) {
            this(maxPrefillLength, setMaxPrefillLength, maxKvCacheLength, setMaxKvCacheLength,
                    prefillChunkSize, setPrefillChunkSize, maxStreams, setMaxStreams,
                    pagedKvBlockSize, setPagedKvBlockSize, failClosedMemoryAdmission, setFailClosedMemoryAdmission,
                    decodePipelineDepth, setDecodePipelineDepth, pagedKvAttention, setPagedKvAttention,
                    null, false, null, false, null, false, null, false, null, false,
                    null, false, null, false, null, false, null, false,
                    null, false, null, false, null, false,
                    null, false, null, false, null, false, null, false);
        }

        public RuntimePatch(
                Integer maxPrefillLength, boolean setMaxPrefillLength,
                Integer maxKvCacheLength, boolean setMaxKvCacheLength,
                Integer prefillChunkSize, boolean setPrefillChunkSize,
                Integer maxStreams, boolean setMaxStreams,
                Integer pagedKvBlockSize, boolean setPagedKvBlockSize,
                Boolean failClosedMemoryAdmission, boolean setFailClosedMemoryAdmission,
                Integer decodePipelineDepth, boolean setDecodePipelineDepth,
                Boolean pagedKvAttention, boolean setPagedKvAttention,
                Integer maxQueueDepth, boolean setMaxQueueDepth,
                Boolean enableNgramSpeculation, boolean setEnableNgramSpeculation,
                Boolean enableKvPreemption, boolean setEnableKvPreemption,
                Boolean enableKvHostSwap, boolean setEnableKvHostSwap,
                Boolean enablePersistentPrefixCache, boolean setEnablePersistentPrefixCache) {
            this(maxPrefillLength, setMaxPrefillLength, maxKvCacheLength, setMaxKvCacheLength,
                    prefillChunkSize, setPrefillChunkSize, maxStreams, setMaxStreams,
                    pagedKvBlockSize, setPagedKvBlockSize, failClosedMemoryAdmission, setFailClosedMemoryAdmission,
                    decodePipelineDepth, setDecodePipelineDepth, pagedKvAttention, setPagedKvAttention,
                    maxQueueDepth, setMaxQueueDepth, enableNgramSpeculation, setEnableNgramSpeculation,
                    enableKvPreemption, setEnableKvPreemption, enableKvHostSwap, setEnableKvHostSwap,
                    enablePersistentPrefixCache, setEnablePersistentPrefixCache,
                    null, false, null, false, null, false, null, false,
                    null, false, null, false, null, false,
                    null, false, null, false, null, false, null, false);
        }

        public RuntimePatch(
                Integer maxPrefillLength, boolean setMaxPrefillLength,
                Integer maxKvCacheLength, boolean setMaxKvCacheLength,
                Integer prefillChunkSize, boolean setPrefillChunkSize,
                Integer maxStreams, boolean setMaxStreams,
                Integer pagedKvBlockSize, boolean setPagedKvBlockSize,
                Boolean failClosedMemoryAdmission, boolean setFailClosedMemoryAdmission,
                Integer decodePipelineDepth, boolean setDecodePipelineDepth,
                Boolean pagedKvAttention, boolean setPagedKvAttention,
                Integer maxQueueDepth, boolean setMaxQueueDepth,
                Boolean enableNgramSpeculation, boolean setEnableNgramSpeculation,
                Boolean enableKvPreemption, boolean setEnableKvPreemption,
                Boolean enableKvHostSwap, boolean setEnableKvHostSwap,
                Boolean enablePersistentPrefixCache, boolean setEnablePersistentPrefixCache,
                String kvCacheQuantFormat, boolean setKvCacheQuantFormat,
                String activeKvQuantFormat, boolean setActiveKvQuantFormat,
                Boolean enableAsyncDetokenization, boolean setEnableAsyncDetokenization,
                Boolean enableRuntimeLoraHooks, boolean setEnableRuntimeLoraHooks) {
            this(maxPrefillLength, setMaxPrefillLength, maxKvCacheLength, setMaxKvCacheLength,
                    prefillChunkSize, setPrefillChunkSize, maxStreams, setMaxStreams,
                    pagedKvBlockSize, setPagedKvBlockSize, failClosedMemoryAdmission, setFailClosedMemoryAdmission,
                    decodePipelineDepth, setDecodePipelineDepth, pagedKvAttention, setPagedKvAttention,
                    maxQueueDepth, setMaxQueueDepth, enableNgramSpeculation, setEnableNgramSpeculation,
                    enableKvPreemption, setEnableKvPreemption, enableKvHostSwap, setEnableKvHostSwap,
                    enablePersistentPrefixCache, setEnablePersistentPrefixCache,
                    kvCacheQuantFormat, setKvCacheQuantFormat, activeKvQuantFormat, setActiveKvQuantFormat,
                    enableAsyncDetokenization, setEnableAsyncDetokenization, enableRuntimeLoraHooks, setEnableRuntimeLoraHooks,
                    null, false, null, false, null, false,
                    null, false, null, false, null, false, null, false);
        }

        public RuntimePatch(
                Integer maxPrefillLength, boolean setMaxPrefillLength,
                Integer maxKvCacheLength, boolean setMaxKvCacheLength,
                Integer prefillChunkSize, boolean setPrefillChunkSize,
                Integer maxStreams, boolean setMaxStreams,
                Integer pagedKvBlockSize, boolean setPagedKvBlockSize,
                Boolean failClosedMemoryAdmission, boolean setFailClosedMemoryAdmission,
                Integer decodePipelineDepth, boolean setDecodePipelineDepth,
                Boolean pagedKvAttention, boolean setPagedKvAttention,
                Integer maxQueueDepth, boolean setMaxQueueDepth,
                Boolean enableNgramSpeculation, boolean setEnableNgramSpeculation,
                Boolean enableKvPreemption, boolean setEnableKvPreemption,
                Boolean enableKvHostSwap, boolean setEnableKvHostSwap,
                Boolean enablePersistentPrefixCache, boolean setEnablePersistentPrefixCache,
                String kvCacheQuantFormat, boolean setKvCacheQuantFormat,
                String activeKvQuantFormat, boolean setActiveKvQuantFormat,
                Boolean enableAsyncDetokenization, boolean setEnableAsyncDetokenization,
                Boolean enableRuntimeLoraHooks, boolean setEnableRuntimeLoraHooks,
                Integer idleUnloadMinutes, boolean setIdleUnloadMinutes,
                Integer maxResidentServers, boolean setMaxResidentServers) {
            this(maxPrefillLength, setMaxPrefillLength, maxKvCacheLength, setMaxKvCacheLength,
                    prefillChunkSize, setPrefillChunkSize, maxStreams, setMaxStreams,
                    pagedKvBlockSize, setPagedKvBlockSize, failClosedMemoryAdmission, setFailClosedMemoryAdmission,
                    decodePipelineDepth, setDecodePipelineDepth, pagedKvAttention, setPagedKvAttention,
                    maxQueueDepth, setMaxQueueDepth, enableNgramSpeculation, setEnableNgramSpeculation,
                    enableKvPreemption, setEnableKvPreemption, enableKvHostSwap, setEnableKvHostSwap,
                    enablePersistentPrefixCache, setEnablePersistentPrefixCache,
                    kvCacheQuantFormat, setKvCacheQuantFormat, activeKvQuantFormat, setActiveKvQuantFormat,
                    enableAsyncDetokenization, setEnableAsyncDetokenization, enableRuntimeLoraHooks, setEnableRuntimeLoraHooks,
                    idleUnloadMinutes, setIdleUnloadMinutes, maxResidentServers, setMaxResidentServers,
                    null, false,
                    null, false, null, false, null, false, null, false);
        }

        public RuntimePatch(
                Integer maxPrefillLength, boolean setMaxPrefillLength,
                Integer maxKvCacheLength, boolean setMaxKvCacheLength,
                Integer prefillChunkSize, boolean setPrefillChunkSize,
                Integer maxStreams, boolean setMaxStreams,
                Integer pagedKvBlockSize, boolean setPagedKvBlockSize,
                Boolean failClosedMemoryAdmission, boolean setFailClosedMemoryAdmission,
                Integer decodePipelineDepth, boolean setDecodePipelineDepth,
                Boolean pagedKvAttention, boolean setPagedKvAttention,
                Integer maxQueueDepth, boolean setMaxQueueDepth,
                Boolean enableNgramSpeculation, boolean setEnableNgramSpeculation,
                Boolean enableKvPreemption, boolean setEnableKvPreemption,
                Boolean enableKvHostSwap, boolean setEnableKvHostSwap,
                Boolean enablePersistentPrefixCache, boolean setEnablePersistentPrefixCache,
                String kvCacheQuantFormat, boolean setKvCacheQuantFormat,
                String activeKvQuantFormat, boolean setActiveKvQuantFormat,
                Boolean enableAsyncDetokenization, boolean setEnableAsyncDetokenization,
                Boolean enableRuntimeLoraHooks, boolean setEnableRuntimeLoraHooks,
                Integer idleUnloadMinutes, boolean setIdleUnloadMinutes,
                Integer maxResidentServers, boolean setMaxResidentServers,
                Integer maxNewTokens, boolean setMaxNewTokens) {
            this(maxPrefillLength, setMaxPrefillLength, maxKvCacheLength, setMaxKvCacheLength,
                    prefillChunkSize, setPrefillChunkSize, maxStreams, setMaxStreams,
                    pagedKvBlockSize, setPagedKvBlockSize, failClosedMemoryAdmission, setFailClosedMemoryAdmission,
                    decodePipelineDepth, setDecodePipelineDepth, pagedKvAttention, setPagedKvAttention,
                    maxQueueDepth, setMaxQueueDepth, enableNgramSpeculation, setEnableNgramSpeculation,
                    enableKvPreemption, setEnableKvPreemption, enableKvHostSwap, setEnableKvHostSwap,
                    enablePersistentPrefixCache, setEnablePersistentPrefixCache,
                    kvCacheQuantFormat, setKvCacheQuantFormat, activeKvQuantFormat, setActiveKvQuantFormat,
                    enableAsyncDetokenization, setEnableAsyncDetokenization, enableRuntimeLoraHooks, setEnableRuntimeLoraHooks,
                    idleUnloadMinutes, setIdleUnloadMinutes, maxResidentServers, setMaxResidentServers,
                    maxNewTokens, setMaxNewTokens,
                    null, false, null, false, null, false, null, false);
        }

        public RuntimeOverrides applyTo(RuntimeOverrides existing) {
            RuntimeOverrides base = existing == null ? RuntimeOverrides.AUTO : existing;
            return new RuntimeOverrides(
                    setMaxPrefillLength ? maxPrefillLength : base.maxPrefillLength(),
                    setMaxKvCacheLength ? maxKvCacheLength : base.maxKvCacheLength(),
                    setPrefillChunkSize ? prefillChunkSize : base.prefillChunkSize(),
                    setMaxStreams ? maxStreams : base.maxStreams(),
                    setPagedKvBlockSize ? pagedKvBlockSize : base.pagedKvBlockSize(),
                    setFailClosedMemoryAdmission ? failClosedMemoryAdmission : base.failClosedMemoryAdmission(),
                    setDecodePipelineDepth ? decodePipelineDepth : base.decodePipelineDepth(),
                    setPagedKvAttention ? pagedKvAttention : base.pagedKvAttention(),
                    setMaxQueueDepth ? maxQueueDepth : base.maxQueueDepth(),
                    setEnableNgramSpeculation ? enableNgramSpeculation : base.enableNgramSpeculation(),
                    setEnableKvPreemption ? enableKvPreemption : base.enableKvPreemption(),
                    setEnableKvHostSwap ? enableKvHostSwap : base.enableKvHostSwap(),
                    setEnablePersistentPrefixCache ? enablePersistentPrefixCache : base.enablePersistentPrefixCache(),
                    setKvCacheQuantFormat ? kvCacheQuantFormat : base.kvCacheQuantFormat(),
                    setActiveKvQuantFormat ? activeKvQuantFormat : base.activeKvQuantFormat(),
                    setEnableAsyncDetokenization ? enableAsyncDetokenization : base.enableAsyncDetokenization(),
                    setEnableRuntimeLoraHooks ? enableRuntimeLoraHooks : base.enableRuntimeLoraHooks(),
                    setIdleUnloadMinutes ? idleUnloadMinutes : base.idleUnloadMinutes(),
                    setMaxResidentServers ? maxResidentServers : base.maxResidentServers(),
                    setMaxNewTokens ? maxNewTokens : base.maxNewTokens(),
                    setSpeculativeDrafter ? speculativeDrafter : base.speculativeDrafter(),
                    setMaxSpeculativeTokens ? maxSpeculativeTokens : base.maxSpeculativeTokens(),
                    setDraftModelPath ? draftModelPath : base.draftModelPath(),
                    setDecodeStrategy ? decodeStrategy : base.decodeStrategy(),
                    setMtpHeadPath ? mtpHeadPath : base.mtpHeadPath());
        }
    }

    private final RuntimeOverrides defaults;
    private final Map<String, RuntimeOverrides> models;

    public LocalModelRuntimeConfig(RuntimeOverrides defaults, Map<String, RuntimeOverrides> models) {
        this.defaults = defaults == null ? RuntimeOverrides.AUTO : defaults;
        Map<String, RuntimeOverrides> copy = new LinkedHashMap<>();
        if (models != null) {
            for (Map.Entry<String, RuntimeOverrides> entry : models.entrySet()) {
                String key = normalizeModelKey(entry.getKey());
                RuntimeOverrides value = entry.getValue();
                if (!key.isEmpty() && value != null && !value.isAllAuto()) {
                    copy.put(key, value);
                }
            }
        }
        this.models = Collections.unmodifiableMap(copy);
    }

    public static LocalModelRuntimeConfig empty() {
        return new LocalModelRuntimeConfig(RuntimeOverrides.AUTO, Map.of());
    }

    public RuntimeOverrides defaults() {
        return defaults;
    }

    public Map<String, RuntimeOverrides> models() {
        return models;
    }

    /** Effective overrides for {@code modelId} (per-model override merged over global defaults). */
    public RuntimeOverrides resolveForModel(String modelId) {
        String key = normalizeModelKey(modelId);
        if (key.isEmpty()) {
            return defaults;
        }
        RuntimeOverrides specific = models.get(key);
        if (specific == null) {
            // Also match short tail name (e.g. "qwen3.5-9b" for "Qwen/Qwen3.5-9B")
            int slash = key.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < key.length()) {
                specific = models.get(key.substring(slash + 1));
            }
        }
        return specific == null ? defaults : specific.mergeOver(defaults);
    }

    public static Path configFile(Path kompileHome) {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        return normHome.resolve("local-models").resolve("config.json");
    }

    public static LocalModelRuntimeConfig load(Path kompileHome) {
        if (kompileHome == null) {
            return empty();
        }
        Path file = configFile(kompileHome);
        if (!Files.isRegularFile(file)) {
            return empty();
        }
        synchronized (IO_LOCK) {
            try {
                JsonNode root = MAPPER.readTree(file.toFile());
                if (root == null || !root.isObject()) {
                    return empty();
                }
                RuntimeOverrides defs = RuntimeOverrides.fromJson(root.get("defaults"));
                Map<String, RuntimeOverrides> perModel = new LinkedHashMap<>();
                JsonNode modelsNode = root.get("models");
                if (modelsNode != null && modelsNode.isObject()) {
                    modelsNode.fields().forEachRemaining(e -> {
                        RuntimeOverrides ov = RuntimeOverrides.fromJson(e.getValue());
                        if (!ov.isAllAuto()) {
                            perModel.put(normalizeModelKey(e.getKey()), ov);
                        }
                    });
                }
                return new LocalModelRuntimeConfig(defs, perModel);
            } catch (Exception ignored) {
                return empty();
            }
        }
    }

    public static RuntimeOverrides resolveForModel(Path kompileHome, String modelId) {
        return load(kompileHome).resolveForModel(modelId);
    }

    public static LocalModelRuntimeConfig updateGlobal(
            Path kompileHome,
            Integer maxPrefill, boolean setPrefill,
            Integer maxKv, boolean setKv,
            Integer prefillChunk, boolean setChunk) throws IOException {
        return applyPatch(kompileHome, null, new RuntimePatch(
                maxPrefill, setPrefill, maxKv, setKv, prefillChunk, setChunk,
                null, false, null, false, null, false, null, false, null, false));
    }

    public static LocalModelRuntimeConfig updateModel(
            Path kompileHome,
            String modelId,
            Integer maxPrefill, boolean setPrefill,
            Integer maxKv, boolean setKv,
            Integer prefillChunk, boolean setChunk) throws IOException {
        return applyPatch(kompileHome, modelId, new RuntimePatch(
                maxPrefill, setPrefill, maxKv, setKv, prefillChunk, setChunk,
                null, false, null, false, null, false, null, false, null, false));
    }

    /** Apply a field-selective patch to global defaults (when {@code modelId} is null/blank) or one model. */
    public static LocalModelRuntimeConfig applyPatch(
            Path kompileHome, String modelId, RuntimePatch patch) throws IOException {
        Objects.requireNonNull(patch, "patch");
        String key = normalizeModelKey(modelId);
        synchronized (IO_LOCK) {
            LocalModelRuntimeConfig current = load(kompileHome);
            LocalModelRuntimeConfig next;
            if (key.isEmpty()) {
                RuntimeOverrides updatedDefaults = patch.applyTo(current.defaults());
                next = new LocalModelRuntimeConfig(updatedDefaults, current.models());
            } else {
                Map<String, RuntimeOverrides> nextModels = new LinkedHashMap<>(current.models());
                RuntimeOverrides existing = nextModels.getOrDefault(key, RuntimeOverrides.AUTO);
                RuntimeOverrides updated = patch.applyTo(existing);
                if (updated.isAllAuto()) {
                    nextModels.remove(key);
                } else {
                    nextModels.put(key, updated);
                }
                next = new LocalModelRuntimeConfig(current.defaults(), nextModels);
            }
            save(kompileHome, next);
            return next;
        }
    }

    public static LocalModelRuntimeConfig reset(Path kompileHome, String modelId) throws IOException {
        synchronized (IO_LOCK) {
            LocalModelRuntimeConfig current = load(kompileHome);
            String key = normalizeModelKey(modelId);
            LocalModelRuntimeConfig next;
            if (key.isEmpty()) {
                next = new LocalModelRuntimeConfig(RuntimeOverrides.AUTO, current.models());
            } else {
                Map<String, RuntimeOverrides> nextModels = new LinkedHashMap<>(current.models());
                nextModels.remove(key);
                next = new LocalModelRuntimeConfig(current.defaults(), nextModels);
            }
            save(kompileHome, next);
            return next;
        }
    }

    public static void save(Path kompileHome, LocalModelRuntimeConfig config) throws IOException {
        Objects.requireNonNull(kompileHome, "kompileHome");
        Path file = configFile(kompileHome);
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling("config.json.tmp");
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), config.toJson());
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public ObjectNode toJson() {
        ObjectNode root = MAPPER.createObjectNode();
        root.set("defaults", defaults.toJson());
        ObjectNode modelsNode = root.putObject("models");
        for (Map.Entry<String, RuntimeOverrides> entry : models.entrySet()) {
            modelsNode.set(entry.getKey(), entry.getValue().toJson());
        }
        return root;
    }

    /**
     * Parse a CLI/chat token-count argument:
     * {@code "auto"} / {@code "default"} / blank -> {@code null};
     * {@code "off"} / {@code "none"} / {@code "0"} -> {@code 0};
     * {@code "16k"} / {@code "16K"} -> {@code 16384};
     * positive integer -> exact value.
     */
    public static Integer parseTokenSetting(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || "auto".equals(trimmed) || "default".equals(trimmed)) {
            return null;
        }
        if ("0".equals(trimmed) || "off".equals(trimmed) || "none".equals(trimmed) || "disabled".equals(trimmed)) {
            return 0;
        }
        int multiplier = 1;
        if (trimmed.endsWith("k")) {
            multiplier = 1024;
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            if (parsed < 0) {
                throw new IllegalArgumentException("Token count must be >= 0 (or 'auto'): " + raw);
            }
            long scaled = (long) parsed * multiplier;
            if (scaled > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Token count too large: " + raw);
            }
            return (int) scaled;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid token setting '" + raw + "' — expected a positive integer (e.g. 8192, 16k), 0, or 'auto'.",
                    e);
        }
    }

    /**
     * Parse a CLI/chat positive-integer argument: {@code "auto"} / {@code "default"} / blank -> {@code null};
     * positive integer -> exact value.
     */
    public static Integer parsePositiveIntSetting(String raw, String name) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || "auto".equals(trimmed) || "default".equals(trimmed)) {
            return null;
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            if (parsed <= 0) {
                throw new IllegalArgumentException(name + " must be > 0 (or 'auto'): " + raw);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid " + name + " '" + raw + "' — expected a positive integer or 'auto'.", e);
        }
    }

    /**
     * Parse a CLI/chat three-state boolean argument: {@code "auto"} / {@code "default"} / blank -> {@code null};
     * {@code "true"} / {@code "on"} / {@code "yes"} / {@code "1"} -> {@code Boolean.TRUE};
     * {@code "false"} / {@code "off"} / {@code "no"} / {@code "0"} -> {@code Boolean.FALSE}.
     */
    public static Boolean parseBooleanSetting(String raw, String name) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || "auto".equals(trimmed) || "default".equals(trimmed)) {
            return null;
        }
        if ("true".equals(trimmed) || "on".equals(trimmed) || "yes".equals(trimmed) || "1".equals(trimmed)) {
            return Boolean.TRUE;
        }
        if ("false".equals(trimmed) || "off".equals(trimmed) || "no".equals(trimmed) || "0".equals(trimmed)) {
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException(
                "Invalid " + name + " '" + raw + "' — expected true/false, on/off, or 'auto'.");
    }

    /**
     * Parse a KV quantization format argument: {@code "auto"} / {@code "default"} / {@code "none"} /
     * {@code "off"} / {@code "fp16"} / {@code "bf16"} / {@code "fp32"} / blank -> {@code null};
     * {@code "INT8"} / {@code "FP8"} / {@code "INT4"} -> canonical uppercase string.
     */
    public static String parseKvQuantFormatSetting(String raw, String name) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toUpperCase(Locale.ROOT);
        if (trimmed.isEmpty() || "AUTO".equals(trimmed) || "DEFAULT".equals(trimmed)
                || "NONE".equals(trimmed) || "OFF".equals(trimmed)
                || "FP16".equals(trimmed) || "BF16".equals(trimmed) || "FP32".equals(trimmed)) {
            return null;
        }
        if ("INT8".equals(trimmed) || "FP8".equals(trimmed) || "INT4".equals(trimmed)) {
            return trimmed;
        }
        throw new IllegalArgumentException(
                "Invalid " + name + " '" + raw + "' — expected INT8, FP8, INT4, off, or 'auto'.");
    }

    /**
     * Parse a speculative drafter setting: {@code "default"} / blank -> {@code null} (engine default {@code MTP_AUTO});
     * {@code "AUTO"} / {@code "MTP_AUTO"} / {@code "MTP"} / {@code "NGRAM"} / {@code "DRAFT"} / {@code "NONE"} (or {@code "OFF"}).
     */
    public static String parseSpeculativeDrafterSetting(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toUpperCase(Locale.ROOT);
        if (trimmed.isEmpty() || "DEFAULT".equals(trimmed)) {
            return null;
        }
        if ("OFF".equals(trimmed) || "DISABLED".equals(trimmed)) {
            return "NONE";
        }
        if ("AUTO".equals(trimmed) || "MTP_AUTO".equals(trimmed) || "MTP".equals(trimmed)
                || "NGRAM".equals(trimmed) || "DRAFT".equals(trimmed) || "NONE".equals(trimmed)) {
            return trimmed;
        }
        throw new IllegalArgumentException(
                "Invalid speculativeDrafter '" + raw + "' — expected AUTO, MTP_AUTO, MTP, NGRAM, DRAFT, NONE, or 'default'.");
    }

    /**
     * Parse a maxSpeculativeTokens setting (0..16, or 'auto'/'default' -> null, 'off'/'none'/'0' -> 0).
     */
    public static Integer parseMaxSpeculativeTokensSetting(String raw) {
        Integer parsed = parseTokenSetting(raw);
        if (parsed != null && parsed > 16) {
            throw new IllegalArgumentException("maxSpeculativeTokens must be between 0 and 16, got " + parsed);
        }
        return parsed;
    }

    /**
     * Parse a draftModelPath / local model ID setting: blank / 'none' / 'off' / 'auto' / 'default' -> {@code null}.
     */
    public static String parseDraftModelPathSetting(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()
                || "none".equalsIgnoreCase(trimmed)
                || "off".equalsIgnoreCase(trimmed)
                || "auto".equalsIgnoreCase(trimmed)
                || "default".equalsIgnoreCase(trimmed)) {
            return null;
        }
        return trimmed;
    }

    /**
     * Parse a decodeStrategy setting: blank / 'default' -> {@code null};
     * {@code "AUTO"} / {@code "GREEDY"} / {@code "SAMPLE"} / {@code "SPECULATIVE"}.
     */
    public static String parseDecodeStrategySetting(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toUpperCase(Locale.ROOT);
        if (trimmed.isEmpty() || "DEFAULT".equals(trimmed)) {
            return null;
        }
        if ("AUTO".equals(trimmed) || "GREEDY".equals(trimmed)
                || "SAMPLE".equals(trimmed) || "SPECULATIVE".equals(trimmed)) {
            return trimmed;
        }
        throw new IllegalArgumentException(
                "Invalid decodeStrategy '" + raw + "' — expected AUTO, GREEDY, SAMPLE, SPECULATIVE, or 'default'.");
    }

    public static String normalizeModelKey(String modelId) {
        if (modelId == null) {
            return "";
        }
        String trimmed = modelId.trim();
        if (trimmed.startsWith("local:") || trimmed.startsWith("Local:")) {
            trimmed = trimmed.substring(6).trim();
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static void putNullableInt(ObjectNode node, String field, Integer value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static void putNullableBoolean(ObjectNode node, String field, Boolean value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static void putNullableString(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static String readNullableKvQuantFormat(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull() || !child.isTextual()) {
            return null;
        }
        try {
            return parseKvQuantFormatSetting(child.asText(), field);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String readNullableSpeculativeDrafter(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull() || !child.isTextual()) {
            return null;
        }
        try {
            return parseSpeculativeDrafterSetting(child.asText());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String readNullableDraftModelPath(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull() || !child.isTextual()) {
            return null;
        }
        return parseDraftModelPathSetting(child.asText());
    }

    private static String readNullableDecodeStrategy(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull() || !child.isTextual()) {
            return null;
        }
        try {
            return parseDecodeStrategySetting(child.asText());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static Integer readNullablePositiveInt(JsonNode node, String field) {
        Integer value = readNullableNonNegativeInt(node, field);
        return (value != null && value > 0) ? value : null;
    }

    private static Boolean readNullableBoolean(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            return null;
        }
        if (child.isBoolean()) {
            return child.asBoolean();
        }
        if (child.isTextual()) {
            try {
                return parseBooleanSetting(child.asText(), field);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Integer readNullableNonNegativeInt(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            return null;
        }
        if (child.isIntegralNumber()) {
            int v = child.asInt(-1);
            return v >= 0 ? v : null;
        }
        if (child.isTextual()) {
            try {
                return parseTokenSetting(child.asText());
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }
}
