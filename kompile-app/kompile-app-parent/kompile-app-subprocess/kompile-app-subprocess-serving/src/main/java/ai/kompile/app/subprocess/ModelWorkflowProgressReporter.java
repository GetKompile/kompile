/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.subprocess;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.PrintStream;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Emits structured JSONL progress, log, metric, and completion events on stdout
 * (one JSON object per line) for consumption by CLI {@code --progress-jsonl}
 * and Web harness SSE streaming.
 */
public final class ModelWorkflowProgressReporter {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final String jobId;
    private final String workflowType;
    private final PrintStream out;

    public ModelWorkflowProgressReporter(String jobId, String workflowType, PrintStream out) {
        this.jobId = jobId;
        this.workflowType = workflowType;
        this.out = out != null ? out : System.out;
    }

    public synchronized void phase(String phase, double progressPercent, String message) {
        Map<String, Object> event = baseEvent("phase");
        event.put("phase", phase);
        event.put("progress", clamp(progressPercent));
        if (message != null && !message.isBlank()) {
            event.put("message", message);
        }
        emit(event);
    }

    public synchronized void log(String level, String message) {
        Map<String, Object> event = baseEvent("log");
        event.put("level", level == null ? "INFO" : level);
        event.put("message", message == null ? "" : message);
        emit(event);
    }

    public synchronized void metrics(int epoch, int totalEpochs, long step, long totalSteps,
                                     Double loss, Double learningRate, double progressPercent,
                                     Map<String, Object> extra) {
        Map<String, Object> event = baseEvent("metrics");
        event.put("epoch", epoch);
        event.put("totalEpochs", totalEpochs);
        event.put("step", step);
        event.put("totalSteps", totalSteps);
        if (loss != null && Double.isFinite(loss)) {
            event.put("loss", loss);
        }
        if (learningRate != null && Double.isFinite(learningRate)) {
            event.put("learningRate", learningRate);
        }
        event.put("progress", clamp(progressPercent));
        if (extra != null && !extra.isEmpty()) {
            event.put("metrics", extra);
        }
        emit(event);
    }

    public synchronized void complete(Map<String, Object> result) {
        Map<String, Object> event = baseEvent("complete");
        event.put("progress", 100.0);
        if (result != null) {
            event.putAll(result);
        }
        emit(event);
    }

    public synchronized void error(String message, Throwable cause) {
        Map<String, Object> event = baseEvent("error");
        event.put("error", message != null ? message : (cause != null ? cause.getMessage() : "Unknown workflow error"));
        if (cause != null) {
            event.put("errorType", cause.getClass().getSimpleName());
        }
        emit(event);
    }

    private Map<String, Object> baseEvent(String type) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", type);
        map.put("jobId", jobId);
        map.put("workflowType", workflowType);
        map.put("timestamp", Instant.now().toString());
        return map;
    }

    private void emit(Map<String, Object> event) {
        try {
            out.println(MAPPER.writeValueAsString(event));
            out.flush();
        } catch (Exception ignored) {
            // Best-effort JSONL reporting.
        }
    }

    private static double clamp(double pct) {
        if (!Double.isFinite(pct)) return 0.0;
        return Math.max(0.0, Math.min(100.0, pct));
    }
}
