/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.project;

import ai.kompile.cli.main.chat.config.DirectLlmClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-call and aggregated provider token-usage observation for a native {@code CHAT_MODEL}
 * pipeline run, preserving cached input tokens, cache writes, reported reasoning tokens,
 * and optional vendor cost without double-counting breakdowns into totals.
 */
public final class PipelineTokenUsage {
    private static final int MAX_CALL_ENTRIES = 512;

    private final String runId;
    private final List<Map<String, Object>> callEntries = new ArrayList<>();
    private long inputTokens;
    private long outputTokens;
    private long cacheReadTokens;
    private long cacheCreationTokens;
    private long reasoningTokens;
    private int calls;
    private int callsWithUsage;
    private boolean usageTruncated;

    public PipelineTokenUsage() {
        this(null);
    }

    public PipelineTokenUsage(String runId) {
        this.runId = runId == null || runId.isBlank() ? null : runId.strip();
    }

    public synchronized void record(DirectLlmClient.StreamResult result) {
        record(result, null, null, null, null);
    }

    public synchronized void record(DirectLlmClient.StreamResult result,
                                    String provider,
                                    String model,
                                    String stage,
                                    String modality) {
        calls++;
        String callId = (runId != null ? runId + "-" : "") + "call-" + calls;
        long observedAt = System.currentTimeMillis();
        String safeProvider = provider != null && !provider.isBlank() ? provider.strip() : "unknown";
        String safeModel = model != null && !model.isBlank() ? model.strip() : "unknown";
        String safeStage = stage != null && !stage.isBlank() ? stage.strip() : "chat";
        String safeModality = "image".equalsIgnoreCase(modality) ? "image" : "text";

        long in = 0L;
        long out = 0L;
        long cacheRead = 0L;
        long cacheWrite = 0L;
        long reasoning = 0L;
        boolean reported = false;
        double vendorCostUsd = -1.0;

        if (result == null) {
            usageTruncated = true;
        } else {
            in = Math.max(0L, result.inputTokens);
            out = Math.max(0L, result.outputTokens);
            cacheRead = Math.max(0L, result.cacheReadTokens);
            cacheWrite = Math.max(0L, result.cacheCreationTokens);
            reasoning = Math.max(0L, result.reasoningTokens);
            vendorCostUsd = result.vendorCostUsd;
            reported = in > 0L || out > 0L || cacheRead > 0L || cacheWrite > 0L || reasoning > 0L;
            if (reported) {
                callsWithUsage++;
                inputTokens = saturatingAdd(inputTokens, in);
                outputTokens = saturatingAdd(outputTokens, out);
                cacheReadTokens = saturatingAdd(cacheReadTokens, cacheRead);
                cacheCreationTokens = saturatingAdd(cacheCreationTokens, cacheWrite);
                reasoningTokens = saturatingAdd(reasoningTokens, reasoning);
            } else {
                usageTruncated = true;
            }
            if (result.isTruncatedDetected() || !result.isTerminalEventSeen()) {
                usageTruncated = true;
            }
        }

        if (callEntries.size() < MAX_CALL_ENTRIES) {
            long callTotalInput = saturatingAdd(saturatingAdd(in, cacheRead), cacheWrite);
            long callTotal = saturatingAdd(callTotalInput, out);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("callId", callId);
            entry.put("provider", safeProvider);
            entry.put("model", safeModel);
            entry.put("stage", safeStage);
            entry.put("modality", safeModality);
            entry.put("observedAt", observedAt);
            entry.put("reported", reported);
            entry.put("inputTokens", in);
            entry.put("outputTokens", out);
            entry.put("cacheReadTokens", cacheRead);
            entry.put("cacheCreationTokens", cacheWrite);
            entry.put("totalTokens", callTotal);
            if (reasoning > 0L) {
                entry.put("reasoningTokens", reasoning);
            }
            if (vendorCostUsd >= 0.0 && Double.isFinite(vendorCostUsd)) {
                entry.put("cost", vendorCostUsd);
                entry.put("costUSD", vendorCostUsd);
            }
            callEntries.add(Map.copyOf(entry));
        } else {
            usageTruncated = true;
        }
    }

    public synchronized void recordMissingUsage() {
        record(null, null, null, null, null);
    }

    public synchronized void markUsageTruncated() {
        usageTruncated = true;
    }

    public synchronized boolean hasObservations() {
        return calls > 0;
    }

    public synchronized long inputTokens() {
        return inputTokens;
    }

    public synchronized long outputTokens() {
        return outputTokens;
    }

    public synchronized long cacheReadTokens() {
        return cacheReadTokens;
    }

    public synchronized long cacheCreationTokens() {
        return cacheCreationTokens;
    }

    public synchronized long reasoningTokens() {
        return reasoningTokens;
    }

    public synchronized long totalInputTokens() {
        return saturatingAdd(saturatingAdd(inputTokens, cacheReadTokens), cacheCreationTokens);
    }

    public synchronized long totalTokens() {
        return saturatingAdd(totalInputTokens(), outputTokens);
    }

    public synchronized int calls() {
        return calls;
    }

    public synchronized int callsWithUsage() {
        return callsWithUsage;
    }

    public synchronized boolean usageTruncated() {
        return usageTruncated;
    }

    /** Per-call token-usage measurements suitable for deduplication by {@code callId}. */
    public synchronized List<Map<String, Object>> toCallsList() {
        return List.copyOf(callEntries);
    }

    /** Aggregated token-usage totals across all observed calls in the run. */
    public synchronized Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("inputTokens", inputTokens);
        map.put("outputTokens", outputTokens);
        map.put("cacheReadTokens", cacheReadTokens);
        map.put("cachedTokens", cacheReadTokens);
        map.put("cacheCreationTokens", cacheCreationTokens);
        map.put("reasoningTokens", reasoningTokens);
        map.put("totalInputTokens", totalInputTokens());
        map.put("totalTokens", totalTokens());
        map.put("calls", calls);
        map.put("callsWithUsage", callsWithUsage);
        map.put("usageTruncated", usageTruncated);
        return Map.copyOf(map);
    }

    private static long saturatingAdd(long a, long b) {
        return Long.MAX_VALUE - a < b ? Long.MAX_VALUE : a + b;
    }
}
