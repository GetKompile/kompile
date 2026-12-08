/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.project;

import ai.kompile.cli.main.chat.config.DirectLlmClient;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Aggregated provider token-usage observation for a native {@code CHAT_MODEL} pipeline run,
 * preserving cached input tokens, cache writes, and reported reasoning tokens without
 * double-counting breakdowns into totals.
 */
public final class PipelineTokenUsage {
    private long inputTokens;
    private long outputTokens;
    private long cacheReadTokens;
    private long cacheCreationTokens;
    private long reasoningTokens;
    private int calls;
    private int callsWithUsage;
    private boolean usageTruncated;

    public synchronized void record(DirectLlmClient.StreamResult result) {
        calls++;
        if (result == null) {
            usageTruncated = true;
            return;
        }
        long in = Math.max(0L, result.inputTokens);
        long out = Math.max(0L, result.outputTokens);
        long cacheRead = Math.max(0L, result.cacheReadTokens);
        long cacheWrite = Math.max(0L, result.cacheCreationTokens);
        long reasoning = Math.max(0L, result.reasoningTokens);
        boolean hasAny = in > 0L || out > 0L || cacheRead > 0L || cacheWrite > 0L || reasoning > 0L;
        if (hasAny) {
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

    public synchronized void recordMissingUsage() {
        calls++;
        usageTruncated = true;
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
