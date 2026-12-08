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
 * Structured v1 performance telemetry for native {@code CHAT_MODEL} pipeline execution.
 *
 * <p>Each {@link RequestTracker} is attached to a {@link DirectLlmClient} (and propagated into
 * the isolated client created inside {@link DirectLlmClient#streamOneShotJson}) so strict-JSON
 * calls record the same transport, TTFT, throughput, and cache-control metrics as {@code streamChat}.</p>
 */
public final class NativePipelinePerformanceV1 {
    public static final int SCHEMA_VERSION = 1;
    private static final int MAX_RECORDED_CALLS = 64;

    private final long runStartedAtMillis = System.currentTimeMillis();
    private final long runStartNanos = System.nanoTime();
    private final List<Map<String, Object>> calls = new ArrayList<>();
    private String lastProvider;
    private String lastModel;
    private String lastProtocol;
    private String lastOutcome;
    private int lastHttpStatus;
    private long totalCallDurationMs;
    private long totalStreamedChars;
    private long totalStreamedChunks;
    private Long firstTtftMs;
    private boolean jsonSchemaUsed;
    private boolean promptCacheKeyUsed;
    private String promptCacheRetention;
    private int totalCallCount;

    /**
     * Per-request mutable telemetry handle attached to {@link DirectLlmClient}.
     * Propagated across {@link DirectLlmClient#streamOneShotJson}'s isolated client.
     */
    public static final class RequestTracker {
        private final String provider;
        private final String model;
        private final String protocol;
        private final boolean jsonSchema;
        private final boolean promptCacheKeyUsed;
        private final String promptCacheRetention;
        private final long startedAtMillis = System.currentTimeMillis();
        private final long startNanos = System.nanoTime();
        private volatile long firstTokenNanos;
        private volatile long endNanos;
        private volatile long streamedChars;
        private volatile long streamedChunks;
        private volatile int httpStatus;
        private volatile String outcome = "IN_FLIGHT";
        private volatile boolean wireRequestBuilt;
        private volatile boolean responseFormatSent;
        private volatile boolean promptCacheKeySent;
        private volatile String promptCacheRetentionSent;
        private volatile long inputTokens;
        private volatile long outputTokens;
        private volatile long cacheReadTokens;
        private volatile long reasoningTokens;

        public RequestTracker(String provider, String model, String protocol,
                              boolean jsonSchema, boolean promptCacheKeyUsed,
                              String promptCacheRetention) {
            this.provider = provider;
            this.model = model;
            this.protocol = protocol;
            this.jsonSchema = jsonSchema;
            this.promptCacheKeyUsed = promptCacheKeyUsed;
            this.promptCacheRetention = promptCacheRetention;
        }

        public void recordWireRequest(boolean responseFormatSent, boolean promptCacheKeySent,
                                      String promptCacheRetentionSent) {
            this.wireRequestBuilt = true;
            this.responseFormatSent = responseFormatSent;
            this.promptCacheKeySent = promptCacheKeySent;
            this.promptCacheRetentionSent = promptCacheRetentionSent;
        }

        public void recordHttpStatus(int status) {
            if (status > 0) {
                this.httpStatus = status;
            }
        }

        public void recordChunk(String chunk) {
            if (chunk == null || chunk.isEmpty()) return;
            if (firstTokenNanos == 0L) {
                firstTokenNanos = System.nanoTime();
            }
            streamedChunks++;
            streamedChars += chunk.length();
        }

        public void complete(DirectLlmClient.StreamResult result, String outcomeLabel) {
            this.endNanos = System.nanoTime();
            this.outcome = outcomeLabel != null ? outcomeLabel : "COMPLETED";
            if (result != null) {
                if (result.failureStatusCode > 0) {
                    this.httpStatus = result.failureStatusCode;
                } else if (!result.failed && this.httpStatus == 0) {
                    this.httpStatus = 200;
                }
                this.inputTokens = Math.max(0L, result.inputTokens);
                this.outputTokens = Math.max(0L, result.outputTokens);
                this.cacheReadTokens = Math.max(0L, result.cacheReadTokens);
                this.reasoningTokens = Math.max(0L, result.reasoningTokens);
            }
        }

        public boolean wireRequestBuilt() { return wireRequestBuilt; }
        public boolean responseFormatSent() { return responseFormatSent; }
        public boolean promptCacheKeySent() { return promptCacheKeySent; }
        public String promptCacheRetentionSent() { return promptCacheRetentionSent; }
        public long streamedChars() { return streamedChars; }
        public long streamedChunks() { return streamedChunks; }
        public int httpStatus() { return httpStatus; }
        public String outcome() { return outcome; }

        public long durationMs() {
            long end = endNanos > 0L ? endNanos : System.nanoTime();
            return Math.max(0L, (end - startNanos) / 1_000_000L);
        }

        public Long ttftMs() {
            return firstTokenNanos > 0L ? Math.max(0L, (firstTokenNanos - startNanos) / 1_000_000L) : null;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            if (provider != null) map.put("provider", provider);
            if (model != null) map.put("model", model);
            if (protocol != null) map.put("protocol", protocol);
            map.put("startedAt", startedAtMillis);
            map.put("durationMs", durationMs());
            Long ttft = ttftMs();
            if (ttft != null) map.put("ttftMs", ttft);
            map.put("streamedChars", streamedChars);
            map.put("streamedChunks", streamedChunks);
            map.put("jsonSchema", jsonSchema);
            map.put("wireRequestBuilt", wireRequestBuilt);
            map.put("responseFormatSent", responseFormatSent);
            map.put("promptCacheKeyUsed", promptCacheKeyUsed);
            map.put("promptCacheKeySent", promptCacheKeySent);
            if (promptCacheRetention != null) map.put("promptCacheRetention", promptCacheRetention);
            if (promptCacheRetentionSent != null) map.put("promptCacheRetentionSent", promptCacheRetentionSent);
            if (httpStatus > 0) map.put("httpStatus", httpStatus);
            map.put("outcome", outcome);
            map.put("inputTokens", inputTokens);
            map.put("outputTokens", outputTokens);
            map.put("cacheReadTokens", cacheReadTokens);
            map.put("reasoningTokens", reasoningTokens);
            return Map.copyOf(map);
        }
    }

    public synchronized void record(RequestTracker tracker) {
        if (tracker == null) return;
        totalCallCount++;
        lastProvider = tracker.provider;
        lastModel = tracker.model;
        lastProtocol = tracker.protocol;
        lastOutcome = tracker.outcome;
        if (tracker.httpStatus > 0) lastHttpStatus = tracker.httpStatus;
        long duration = tracker.durationMs();
        totalCallDurationMs += duration;
        totalStreamedChars += tracker.streamedChars;
        totalStreamedChunks += tracker.streamedChunks;
        Long ttft = tracker.ttftMs();
        if (firstTtftMs == null && ttft != null) {
            firstTtftMs = ttft;
        }
        jsonSchemaUsed |= tracker.jsonSchema;
        promptCacheKeyUsed |= tracker.promptCacheKeyUsed;
        if (tracker.promptCacheRetention != null) {
            promptCacheRetention = tracker.promptCacheRetention;
        }
        if (calls.size() < MAX_RECORDED_CALLS) {
            calls.add(tracker.toMap());
        }
    }

    public synchronized boolean hasObservations() {
        return totalCallCount > 0;
    }

    public synchronized Map<String, Object> toMap() {
        long elapsedMs = Math.max(0L, (System.nanoTime() - runStartNanos) / 1_000_000L);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("schemaVersion", SCHEMA_VERSION);
        map.put("startedAt", runStartedAtMillis);
        map.put("elapsedMs", elapsedMs);
        map.put("callCount", totalCallCount);
        map.put("totalCallDurationMs", totalCallDurationMs);
        if (firstTtftMs != null) map.put("ttftMs", firstTtftMs);
        map.put("streamedChars", totalStreamedChars);
        map.put("streamedChunks", totalStreamedChunks);
        double charsPerSec = totalCallDurationMs > 0L
                ? Math.round((totalStreamedChars * 1000.0 / totalCallDurationMs) * 10.0) / 10.0
                : 0.0;
        map.put("charsPerSecond", charsPerSec);
        map.put("jsonSchema", jsonSchemaUsed);
        map.put("promptCacheKeyUsed", promptCacheKeyUsed);
        if (promptCacheRetention != null) map.put("promptCacheRetention", promptCacheRetention);
        if (lastProvider != null) map.put("provider", lastProvider);
        if (lastModel != null) map.put("model", lastModel);
        if (lastProtocol != null) map.put("protocol", lastProtocol);
        if (lastHttpStatus > 0) map.put("lastHttpStatus", lastHttpStatus);
        if (lastOutcome != null) map.put("lastOutcome", lastOutcome);
        if (!calls.isEmpty()) map.put("calls", List.copyOf(calls));
        return Map.copyOf(map);
    }
}
