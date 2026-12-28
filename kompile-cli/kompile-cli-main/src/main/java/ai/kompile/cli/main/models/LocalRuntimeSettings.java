/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.KompileLocalModels;
import ai.kompile.cli.main.chat.config.LocalRunnerMetadataProber;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Shared {@code /local-runtime} grammar and status formatter used by both the terminal chat
 * router and the web chat maintenance commands.
 */
public final class LocalRuntimeSettings {

    public static final String USAGE = """
            Usage: /local-runtime [status]
                   /local-runtime prefill <tokens|auto|0> [global]
                   /local-runtime kv <tokens|auto|0> [global]
                   /local-runtime chunk <tokens|auto|0> [global]
                   /local-runtime streams <count|auto> [global]
                   /local-runtime paged-block <tokens|auto> [global]
                   /local-runtime fail-closed <on|off|auto> [global]
                   /local-runtime decode-depth <depth|auto> [global]
                   /local-runtime paged-kv <on|off|auto> [global]
                   /local-runtime max-queue <depth|auto|0> [global]
                   /local-runtime ngram-spec <on|off|auto> [global]
                   /local-runtime kv-preemption <on|off|auto> [global]
                   /local-runtime kv-host-swap <on|off|auto> [global]
                   /local-runtime persistent-prefix <on|off|auto> [global]
                   /local-runtime kv-quant <INT8|FP8|INT4|off|auto> [global]
                   /local-runtime active-kv-quant <INT8|FP8|INT4|off|auto> [global]
                   /local-runtime async-detok <on|off|auto> [global]
                   /local-runtime lora-hooks <on|off|auto> [global]
                   /local-runtime spec-drafter <AUTO|MTP_AUTO|MTP|DRAFT|NGRAM|NONE|default> [global]
                   /local-runtime spec-tokens <0..16|auto> [global]
                   /local-runtime draft-model <model-id|path|none> [global]
                   /local-runtime mtp-head <model-id|path|none> [global]
                   /local-runtime decode-strategy <AUTO|GREEDY|SAMPLE|SPECULATIVE|default> [global]
                   /local-runtime reset [global]""";

    public record Outcome(boolean ok, boolean changed, String message, int recycledServers) { }

    private LocalRuntimeSettings() {
    }

    public static boolean isStatus(String arguments) {
        String trimmed = arguments == null ? "" : arguments.strip();
        return trimmed.isEmpty() || "status".equalsIgnoreCase(trimmed);
    }

    /**
     * Execute a {@code /local-runtime} command against {@code kompileHome}.
     *
     * @param kompileHome   Kompile home directory holding {@code local-models/config.json}
     * @param config        active chat config (may be null)
     * @param arguments     arguments after {@code /local-runtime}
     * @param allowMutate   whether mutations are permitted (web management permission)
     */
    public static Outcome execute(
            Path kompileHome, ChatConfig config, String arguments, boolean allowMutate) {
        String modelId = activeLocalModel(config);
        String baseUrl = activeLocalBaseUrl(kompileHome, config, modelId);

        if (isStatus(arguments)) {
            return new Outcome(true, false, formatStatus(kompileHome, modelId, baseUrl, config), 0);
        }
        if (!allowMutate) {
            return new Outcome(false, false,
                    "Changing local runtime sizing needs management permission in this chat; "
                            + "bare /local-runtime shows the active limits. Nothing was changed.", 0);
        }

        String[] parts = arguments.strip().split("\\s+");
        String verb = parts[0].toLowerCase(Locale.ROOT);
        try {
            if ("reset".equals(verb)) {
                boolean isGlobal = parts.length > 1 && "global".equalsIgnoreCase(parts[1]);
                String targetModel = (isGlobal || modelId == null || modelId.isBlank()) ? null : modelId;
                LocalModelRuntimeConfig.reset(kompileHome, targetModel);
                int recycled = LocalModelManagerService.recycleServersForConfigChange(kompileHome, targetModel);
                String scope = targetModel == null ? "global defaults" : "model '" + targetModel + "'";
                String note = "Reset local runtime sizing for " + scope + " to auto."
                        + (recycled > 0 ? " Recycled " + recycled + " running local server(s); next turn will start with auto-sizing." : "");
                return new Outcome(true, true, note + "\n\n" + formatStatus(kompileHome, modelId, null, config), recycled);
            }

            if (parts.length < 2) {
                return new Outcome(false, false, USAGE, 0);
            }
            boolean isGlobal = (parts.length >= 3 && "global".equalsIgnoreCase(parts[2]))
                    || modelId == null || modelId.isBlank();
            String targetModel = isGlobal ? null : modelId;

            String valueLabel;
            switch (verb) {
                case "prefill", "max-prefill" -> {
                    Integer parsed = LocalModelRuntimeConfig.parseTokenSetting(parts[1]);
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    parsed, true, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false));
                    valueLabel = formatTokenSetting(parsed);
                }
                case "kv", "max-kv", "max-kv-cache" -> {
                    Integer parsed = LocalModelRuntimeConfig.parseTokenSetting(parts[1]);
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, parsed, true, null, false,
                                    null, false, null, false, null, false, null, false, null, false));
                    valueLabel = formatTokenSetting(parsed);
                }
                case "chunk", "prefill-chunk" -> {
                    Integer parsed = LocalModelRuntimeConfig.parseTokenSetting(parts[1]);
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, parsed, true,
                                    null, false, null, false, null, false, null, false, null, false));
                    valueLabel = formatTokenSetting(parsed);
                }
                case "streams", "max-streams" -> {
                    Integer parsed = LocalModelRuntimeConfig.parsePositiveIntSetting(parts[1], "maxStreams");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    parsed, true, null, false, null, false, null, false, null, false));
                    valueLabel = parsed == null ? "auto" : String.valueOf(parsed);
                }
                case "paged-block", "paged-kv-block-size" -> {
                    Integer parsed = LocalModelRuntimeConfig.parsePositiveIntSetting(parts[1], "pagedKvBlockSize");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, parsed, true, null, false, null, false, null, false));
                    valueLabel = parsed == null ? "auto" : String.valueOf(parsed);
                }
                case "fail-closed", "fail-closed-admission" -> {
                    Boolean parsed = LocalModelRuntimeConfig.parseBooleanSetting(parts[1], "failClosedMemoryAdmission");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, parsed, true, null, false, null, false));
                    valueLabel = formatBooleanSetting(parsed);
                }
                case "decode-depth", "decode-pipeline-depth" -> {
                    Integer parsed = LocalModelRuntimeConfig.parsePositiveIntSetting(parts[1], "decodePipelineDepth");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, parsed, true, null, false));
                    valueLabel = parsed == null ? "auto" : String.valueOf(parsed);
                }
                case "paged-kv", "paged-kv-attention" -> {
                    Boolean parsed = LocalModelRuntimeConfig.parseBooleanSetting(parts[1], "pagedKvAttention");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, parsed, true));
                    valueLabel = formatBooleanSetting(parsed);
                }
                case "max-queue", "max-queue-depth" -> {
                    Integer parsed = LocalModelRuntimeConfig.parseTokenSetting(parts[1]);
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    parsed, true, null, false, null, false, null, false, null, false));
                    valueLabel = formatTokenSetting(parsed);
                }
                case "ngram-spec", "ngram-speculation", "speculative-ngram" -> {
                    Boolean parsed = LocalModelRuntimeConfig.parseBooleanSetting(parts[1], "enableNgramSpeculation");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, parsed, true, null, false, null, false, null, false));
                    valueLabel = formatBooleanSetting(parsed);
                }
                case "kv-preemption" -> {
                    Boolean parsed = LocalModelRuntimeConfig.parseBooleanSetting(parts[1], "enableKvPreemption");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, parsed, true, null, false, null, false));
                    valueLabel = formatBooleanSetting(parsed);
                }
                case "kv-host-swap" -> {
                    Boolean parsed = LocalModelRuntimeConfig.parseBooleanSetting(parts[1], "enableKvHostSwap");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, parsed, true, null, false));
                    valueLabel = formatBooleanSetting(parsed);
                }
                case "persistent-prefix", "persistent-prefix-cache" -> {
                    Boolean parsed = LocalModelRuntimeConfig.parseBooleanSetting(parts[1], "enablePersistentPrefixCache");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, parsed, true));
                    valueLabel = formatBooleanSetting(parsed);
                }
                case "kv-quant", "kv-cache-quant", "cold-kv-quant" -> {
                    String parsed = LocalModelRuntimeConfig.parseKvQuantFormatSetting(parts[1], "kvCacheQuantFormat");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    parsed, true, null, false, null, false, null, false));
                    valueLabel = parsed == null ? "auto" : parsed;
                }
                case "active-kv-quant" -> {
                    String parsed = LocalModelRuntimeConfig.parseKvQuantFormatSetting(parts[1], "activeKvQuantFormat");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, parsed, true, null, false, null, false));
                    valueLabel = parsed == null ? "auto" : parsed;
                }
                case "async-detok", "async-detokenization" -> {
                    Boolean parsed = LocalModelRuntimeConfig.parseBooleanSetting(parts[1], "enableAsyncDetokenization");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, parsed, true, null, false));
                    valueLabel = formatBooleanSetting(parsed);
                }
                case "lora-hooks", "runtime-lora-hooks" -> {
                    Boolean parsed = LocalModelRuntimeConfig.parseBooleanSetting(parts[1], "enableRuntimeLoraHooks");
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, parsed, true));
                    valueLabel = formatBooleanSetting(parsed);
                }
                case "speculative", "speculative-drafter", "spec-drafter", "drafter" -> {
                    String parsed = LocalModelRuntimeConfig.parseSpeculativeDrafterSetting(parts[1]);
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false,
                                    parsed, true, null, false, null, false, null, false));
                    valueLabel = parsed == null ? "default (MTP_AUTO)" : parsed;
                }
                case "spec-tokens", "max-spec-tokens", "max-speculative-tokens" -> {
                    Integer parsed = LocalModelRuntimeConfig.parseMaxSpeculativeTokensSetting(parts[1]);
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false,
                                    null, false, parsed, true, null, false, null, false));
                    valueLabel = formatTokenSetting(parsed);
                }
                case "draft-model", "draft-model-path" -> {
                    String parsed = LocalModelRuntimeConfig.parseDraftModelPathSetting(parts[1]);
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false,
                                    null, false, null, false, parsed, true, null, false, null, false));
                    valueLabel = parsed == null ? "none" : parsed;
                }
                case "mtp-head", "mtp-head-path" -> {
                    String parsed = LocalModelRuntimeConfig.parseDraftModelPathSetting(parts[1]);
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, parsed, true));
                    valueLabel = parsed == null ? "none" : parsed;
                }
                case "decode-strategy", "decode" -> {
                    String parsed = LocalModelRuntimeConfig.parseDecodeStrategySetting(parts[1]);
                    LocalModelRuntimeConfig.applyPatch(kompileHome, targetModel,
                            new LocalModelRuntimeConfig.RuntimePatch(
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false, null, false,
                                    null, false, null, false, null, false,
                                    null, false, null, false, null, false, parsed, true));
                    valueLabel = parsed == null ? "default" : parsed;
                }
                default -> {
                    return new Outcome(false, false, USAGE, 0);
                }
            }
            int recycled = LocalModelManagerService.recycleServersForConfigChange(kompileHome, targetModel);
            String scope = targetModel == null ? "global defaults" : "model '" + targetModel + "'";
            String note = "Updated local runtime " + verb + "=" + valueLabel + " for " + scope + "."
                    + (recycled > 0 ? " Recycled " + recycled + " running local server(s); next turn will start with the updated limits." : "");
            return new Outcome(true, true, note + "\n\n" + formatStatus(kompileHome, modelId, null, config), recycled);
        } catch (IllegalArgumentException | IOException e) {
            return new Outcome(false, false, "Could not update local runtime settings: " + e.getMessage() + "\n" + USAGE, 0);
        }
    }

    public static String formatStatus(Path kompileHome, String modelId, String baseUrl, ChatConfig config) {
        LocalModelRuntimeConfig persisted = LocalModelRuntimeConfig.load(kompileHome);
        LocalModelRuntimeConfig.RuntimeOverrides effective = persisted.resolveForModel(modelId);
        Optional<LocalRunnerMetadataProber.KompileStatusMetadata> live =
                (baseUrl != null && !baseUrl.isBlank())
                        ? LocalRunnerMetadataProber.probeKompileStatus(baseUrl)
                        : Optional.empty();
        int declaredCtx = live.map(LocalRunnerMetadataProber.KompileStatusMetadata::declaredContextLength).orElse(0);
        if (declaredCtx <= 0 && modelId != null && !modelId.isBlank()) {
            declaredCtx = KompileLocalModels.localContextLength(modelId);
        }

        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Active model", modelId == null || modelId.isBlank() ? "(none — global defaults)" : modelId);
        rows.put("Declared context", declaredCtx > 0 ? String.format(Locale.ROOT, "%,d tokens", declaredCtx) : "unknown");
        if (live.isPresent()) {
            LocalRunnerMetadataProber.KompileStatusMetadata st = live.get();
            rows.put("Serving status", "running @ " + baseUrl + (st.sizingMode().isBlank() ? "" : " (" + st.sizingMode() + ")"));
            rows.put("Active max prefill", st.maxPrefillLength() > 0 ? String.format(Locale.ROOT, "%,d tokens", st.maxPrefillLength()) : "variable");
            rows.put("Active max KV cache", st.maxKvCacheLength() > 0 ? String.format(Locale.ROOT, "%,d tokens", st.maxKvCacheLength()) : "variable");
            rows.put("Active prefill chunk", st.prefillChunkSize() > 0 ? String.format(Locale.ROOT, "%,d tokens", st.prefillChunkSize()) : "monolithic");
            if (!st.runtimeSizingSummary().isBlank()) {
                rows.put("Sizing summary", st.runtimeSizingSummary());
            }
            if (!st.activeDecodeMode().isBlank()) {
                StringBuilder dec = new StringBuilder(st.activeDecodeMode());
                if (!st.activeSpeculativeDrafter().isBlank() && !"NONE".equalsIgnoreCase(st.activeSpeculativeDrafter())) {
                    dec.append(" (drafter=").append(st.activeSpeculativeDrafter());
                    if (st.maxSpeculativeTokens() > 0) dec.append(", K=").append(st.maxSpeculativeTokens());
                    if (st.speculativeProposedTokens() > 0L) {
                        dec.append(String.format(Locale.ROOT, ", acc=%.0f%%, %.2f tok/step",
                                st.speculativeAcceptanceRate() * 100.0, st.meanTokensPerStep()));
                    }
                    dec.append(")");
                }
                if ("EXTERNAL".equalsIgnoreCase(st.mtpHeadSource())) {
                    String fmt = st.mtpHeadFormat().isBlank() ? "" : " " + st.mtpHeadFormat();
                    dec.append(" [external MTP").append(fmt);
                    if (!st.mtpHeadPath().isBlank()) {
                        dec.append(": ").append(st.mtpHeadPath());
                    }
                    dec.append("]");
                } else if (Boolean.TRUE.equals(st.bundledMtpDetected())) {
                    dec.append(Boolean.TRUE.equals(st.bundledMtpActive())
                            ? " [MTP active]"
                            : " [MTP detected" + (st.bundledMtpDisabledReason().isBlank() ? "" : ": " + st.bundledMtpDisabledReason()) + "]");
                }
                rows.put("Active decoder", dec.toString());
            }
        } else {
            rows.put("Serving status", "not currently running (will auto-size on next local turn)");
        }
        rows.put("Configured overrides",
                "prefill=" + formatTokenSetting(effective.maxPrefillLength())
                        + ", kv=" + formatTokenSetting(effective.maxKvCacheLength())
                        + ", chunk=" + formatTokenSetting(effective.prefillChunkSize())
                        + ", streams=" + (effective.maxStreams() == null ? "auto" : effective.maxStreams())
                        + ", pagedBlock=" + (effective.pagedKvBlockSize() == null ? "auto" : effective.pagedKvBlockSize())
                        + ", failClosed=" + formatBooleanSetting(effective.failClosedMemoryAdmission())
                        + ", decodeDepth=" + (effective.decodePipelineDepth() == null ? "auto" : effective.decodePipelineDepth())
                        + ", pagedKv=" + formatBooleanSetting(effective.pagedKvAttention())
                        + ", maxQueue=" + formatTokenSetting(effective.maxQueueDepth())
                        + ", ngramSpec=" + formatBooleanSetting(effective.enableNgramSpeculation())
                        + ", specDrafter=" + (effective.speculativeDrafter() == null ? "default (MTP_AUTO)" : effective.speculativeDrafter())
                        + ", specK=" + formatTokenSetting(effective.maxSpeculativeTokens())
                        + ", draftModel=" + (effective.draftModelPath() == null ? "none" : effective.draftModelPath())
                        + ", mtpHead=" + (effective.mtpHeadPath() == null ? "none" : effective.mtpHeadPath())
                        + ", decodeStrategy=" + (effective.decodeStrategy() == null ? "default" : effective.decodeStrategy())
                        + ", kvPreempt=" + formatBooleanSetting(effective.enableKvPreemption())
                        + ", kvHostSwap=" + formatBooleanSetting(effective.enableKvHostSwap())
                        + ", persistPrefix=" + formatBooleanSetting(effective.enablePersistentPrefixCache())
                        + ", coldKvQuant=" + (effective.kvCacheQuantFormat() == null ? "auto" : effective.kvCacheQuantFormat())
                        + ", activeKvQuant=" + (effective.activeKvQuantFormat() == null ? "auto" : effective.activeKvQuantFormat())
                        + ", asyncDetok=" + formatBooleanSetting(effective.enableAsyncDetokenization())
                        + ", loraHooks=" + formatBooleanSetting(effective.enableRuntimeLoraHooks()));
        if (config != null) {
            rows.put("Local compaction", config.getLocalCompactionMode()
                    + " (change with /auto-compact local-mode tiered|fast)");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Local Runtime Sizing:\n");
        for (Map.Entry<String, String> entry : rows.entrySet()) {
            sb.append(String.format(Locale.ROOT, "  %-20s %s%n", entry.getKey() + ":", entry.getValue()));
        }
        sb.append("  Config file:         ").append(LocalModelRuntimeConfig.configFile(kompileHome));
        return sb.toString();
    }

    public static String formatTokenSetting(Integer value) {
        if (value == null) return "auto";
        if (value == 0) return "0 (disabled)";
        return String.format(Locale.ROOT, "%,d", value);
    }

    public static String formatBooleanSetting(Boolean value) {
        if (value == null) return "auto";
        return value ? "on" : "off";
    }

    private static String activeLocalModel(ChatConfig config) {
        if (config == null) return null;
        if ("kompile-local".equalsIgnoreCase(config.routeProvider())) {
            return config.getModel();
        }
        return null;
    }

    private static String activeLocalBaseUrl(Path kompileHome, ChatConfig config, String modelId) {
        if (config != null && "kompile-local".equalsIgnoreCase(config.routeProvider())) {
            String base = config.resolveBaseUrl();
            if (base != null && !base.isBlank()) {
                return base;
            }
        }
        if (kompileHome != null) {
            List<LocalModelManagerService.RunningServer> servers =
                    LocalModelManagerService.activeRunningServers(kompileHome);
            for (LocalModelManagerService.RunningServer srv : servers) {
                if (modelId == null || modelId.isBlank() || LocalModelManagerService.modelMatches(srv, modelId)) {
                    return srv.baseUrl();
                }
            }
        }
        return null;
    }
}
