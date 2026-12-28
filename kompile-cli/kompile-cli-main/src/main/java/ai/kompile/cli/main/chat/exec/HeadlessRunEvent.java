/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Ordered, transport-neutral events emitted by a headless agent run.
 *
 * <p>The sequence is assigned by the publisher, not by the producer. This is
 * important when model streaming and tool callbacks are delivered on different
 * threads: consumers can render the exact order in which Kompile observed them.</p>
 */
public record HeadlessRunEvent(
        long sequence,
        Type type,
        String sessionId,
        String callId,
        String toolName,
        String rawInput,
        String text,
        boolean ok,
        long durationMs,
        int exitCode,
        String message,
        Map<String, String> metadata,
        JsonNode data) {

    public enum Type {
        RUN_STARTED,
        BACKEND_STARTED,
        SESSION_TITLE,
        SOURCES,
        REASONING_TRACE,
        STATS,
        ASSISTANT_DELTA,
        THINKING_DELTA,
        TOOL_STARTED,
        TOOL_OUTPUT,
        TOOL_COMPLETED,
        TOKEN_USAGE,
        COMMAND_OUTCOME,
        CONTROL,
        ACTIVITY,
        STATUS,
        PROMPT_CONTEXT,
        COMPACTION,
        TURN_STARTED,
        TURN_COMPLETE,
        SESSION_READY,
        SESSION_IDLE,
        SESSION_CLOSED,
        SESSION_CLEANUP,
        PROTOCOL_ERROR,
        CAPABILITY_RESULT,
        CONTENT_APPROVALS,
        CONTENT_APPROVAL,
        TURN_COMPLETED,
        RUN_COMPLETED,
        RUN_FAILED,
        RUN_DETACHED
    }

    public HeadlessRunEvent {
        type = type == null ? Type.RUN_FAILED : type;
        sessionId = sessionId == null ? "" : sessionId;
        callId = callId == null ? "" : callId;
        toolName = toolName == null ? "" : toolName;
        rawInput = rawInput == null ? "" : rawInput;
        text = text == null ? "" : text;
        message = message == null ? "" : message;
        metadata = metadata == null ? Map.of()
                : Map.copyOf(new LinkedHashMap<>(metadata));
    }

    /** Compatibility constructor for callers compiled against the original event shape. */
    public HeadlessRunEvent(long sequence, Type type, String sessionId, String callId,
                            String toolName, String rawInput, String text, boolean ok,
                            long durationMs, int exitCode, String message) {
        this(sequence, type, sessionId, callId, toolName, rawInput, text, ok,
                durationMs, exitCode, message, Map.of());
    }

    public HeadlessRunEvent(long sequence, Type type, String sessionId, String callId,
                            String toolName, String rawInput, String text, boolean ok,
                            long durationMs, int exitCode, String message,
                            Map<String, String> metadata) {
        this(sequence, type, sessionId, callId, toolName, rawInput, text, ok,
                durationMs, exitCode, message, metadata, null);
    }

    public HeadlessRunEvent withSequence(long value) {
        return new HeadlessRunEvent(value, type, sessionId, callId, toolName, rawInput,
                text, ok, durationMs, exitCode, message, metadata, data);
    }

    /** Structured payload accessor for command outcomes (e.g. /model menu or state). */
    public JsonNode data() {
        return data;
    }

    public static HeadlessRunEvent started(String sessionId, String model, String cwd) {
        return started(sessionId, model, cwd, Map.of());
    }

    public static HeadlessRunEvent started(String sessionId, String model, String cwd,
                                           Map<String, String> configuration) {
        return new HeadlessRunEvent(0, Type.RUN_STARTED, sessionId, "", model, cwd,
                "", true, 0, 0, "", configuration);
    }

    public static HeadlessRunEvent sessionTitle(String sessionId, String title) {
        return new HeadlessRunEvent(0, Type.SESSION_TITLE, sessionId, "", "", "",
                title, true, 0, 0, "", Map.of());
    }

    public static HeadlessRunEvent assistantDelta(String sessionId, String text) {
        return new HeadlessRunEvent(0, Type.ASSISTANT_DELTA, sessionId, "", "", "",
                text, true, 0, 0, "", Map.of());
    }

    /** Display-only model reasoning delta. Never part of the answer text. */
    public static HeadlessRunEvent thinkingDelta(String sessionId, String text) {
        return new HeadlessRunEvent(0, Type.THINKING_DELTA, sessionId, "", "", "",
                text, true, 0, 0, "", Map.of());
    }

    public static HeadlessRunEvent backendStarted(
            String sessionId, String agent, String processId) {
        return new HeadlessRunEvent(0, Type.BACKEND_STARTED, sessionId, processId,
                agent, "", "", true, 0, 0, "", Map.of());
    }

    public static HeadlessRunEvent sources(String sessionId, String json) {
        return new HeadlessRunEvent(0, Type.SOURCES, sessionId, "", "", "",
                json, true, 0, 0, "", Map.of());
    }

    public static HeadlessRunEvent reasoningTrace(String sessionId, String callId,
                                                  String toolName, JsonNode trail) {
        return new HeadlessRunEvent(0, Type.REASONING_TRACE, sessionId, callId, toolName,
                "", "", true, 0, 0, "", Map.of(), trail);
    }

    public static HeadlessRunEvent stats(String sessionId, String json) {
        return new HeadlessRunEvent(0, Type.STATS, sessionId, "", "", "",
                json, true, 0, 0, "", Map.of());
    }

    public static HeadlessRunEvent toolStarted(String sessionId, String callId,
                                               String toolName, String rawInput) {
        return toolStarted(sessionId, callId, toolName, rawInput, null);
    }

    public static HeadlessRunEvent toolStarted(String sessionId, String callId,
                                               String toolName, String rawInput, JsonNode detail) {
        return new HeadlessRunEvent(0, Type.TOOL_STARTED, sessionId, callId, toolName,
                rawInput, "", true, 0, 0, "", Map.of(), detail);
    }

    /** A bounded, cumulative display snapshot for a tool which is still running. */
    public static HeadlessRunEvent toolOutput(String sessionId, String callId, String toolName, JsonNode detail) {
        return new HeadlessRunEvent(0, Type.TOOL_OUTPUT, sessionId, callId, toolName,
                "", "", true, 0, 0, "", Map.of(), detail);
    }

    public static HeadlessRunEvent toolCompleted(String sessionId, String callId,
                                                 String toolName, String rawInput,
                                                 boolean ok, long durationMs) {
        return toolCompleted(sessionId, callId, toolName, rawInput, ok, durationMs, null);
    }

    /** A completed tool with its presentation ({@link ToolCallJson}); {@code detail} may be null. */
    public static HeadlessRunEvent toolCompleted(String sessionId, String callId,
                                                 String toolName, String rawInput,
                                                 boolean ok, long durationMs,
                                                 JsonNode detail) {
        return new HeadlessRunEvent(0, Type.TOOL_COMPLETED, sessionId, callId, toolName,
                rawInput, "", ok, durationMs, 0, "", Map.of(), detail);
    }

    public static HeadlessRunEvent tokenUsage(String sessionId, long input, long output,
                                              long cacheRead, long cacheCreation) {
        return new HeadlessRunEvent(0, Type.TOKEN_USAGE, sessionId, "", "", "",
                "", true, 0, 0, "", Map.of(
                "input_tokens", Long.toString(Math.max(0, input)),
                "output_tokens", Long.toString(Math.max(0, output)),
                "cache_read_tokens", Long.toString(Math.max(0, cacheRead)),
                "cache_creation_tokens", Long.toString(Math.max(0, cacheCreation))));
    }

    public static HeadlessRunEvent commandOutcome(String sessionId, WebCommandResolver.Resolution result) {
        return new HeadlessRunEvent(0, Type.COMMAND_OUTCOME, sessionId, "", "", "",
                result.text(), result.exitCode() == 0, 0, result.exitCode(), "", Map.of(
                "command", result.command(), "status", result.status().name(),
                "protocol_version", Integer.toString(WebChatInput.VERSION)), result.data());
    }

    public static HeadlessRunEvent status(String sessionId, String phase, String message,
                                          String model, String detail, long elapsedMs) {
        return status(sessionId, phase, message, model, detail, elapsedMs, -1L, -1L, 0, 0);
    }

    public static HeadlessRunEvent status(String sessionId, String phase, String message,
                                          String model, String detail, long elapsedMs,
                                          long bytesDownloaded, long totalBytes,
                                          int fileIndex, int totalFiles) {
        ObjectNode payload = JsonUtils.standardMapper().createObjectNode();
        payload.put("phase", phase == null ? "" : phase);
        payload.put("message", message == null ? "" : message);
        if (model != null && !model.isBlank()) {
            payload.put("model", model);
        }
        if (detail != null && !detail.isBlank()) {
            payload.put("detail", detail);
        }
        if (elapsedMs > 0) {
            payload.put("elapsedMs", elapsedMs);
        }
        if (bytesDownloaded >= 0L) {
            payload.put("bytesDownloaded", bytesDownloaded);
        }
        if (totalBytes > 0L) {
            payload.put("totalBytes", totalBytes);
            int percent = (int) Math.min(100L, Math.max(0L, Math.round(100.0 * Math.max(0L, bytesDownloaded) / totalBytes)));
            payload.put("percent", percent);
        }
        if (totalFiles > 0) {
            payload.put("fileIndex", Math.max(0, fileIndex));
            payload.put("totalFiles", totalFiles);
        }
        return new HeadlessRunEvent(0, Type.STATUS, sessionId, "", "", "",
                "", true, Math.max(0L, elapsedMs), 0, "", Map.of(), payload);
    }

    /** Persistent per-turn prompt-injection & detected model-capacity notice for CLI/web chat. */
    public static HeadlessRunEvent promptContext(String sessionId, ObjectNode payload) {
        return new HeadlessRunEvent(0, Type.PROMPT_CONTEXT, sessionId, "", "", "",
                "", true, 0, 0, "", Map.of(), payload);
    }

    /** Structured compaction event emitted when auto, overflow, or manual compaction commits. */
    public static HeadlessRunEvent compaction(String sessionId, ObjectNode payload) {
        return new HeadlessRunEvent(0, Type.COMPACTION, sessionId, "", "", "",
                "", true, 0, 0, "", Map.of(), payload);
    }

    public static HeadlessRunEvent completed(String sessionId, String text,
                                             int exitCode, int tools) {
        return completed(sessionId, text, exitCode, tools, false);
    }

    public static HeadlessRunEvent completed(String sessionId, String text,
                                             int exitCode, int tools, boolean hasMoreOutput) {
        Map<String, String> meta = hasMoreOutput ? Map.of("hasMoreOutput", "true") : Map.of();
        return new HeadlessRunEvent(0, Type.RUN_COMPLETED, sessionId, "", "", "",
                text, exitCode == 0, 0, exitCode, Integer.toString(tools), meta);
    }

    public static HeadlessRunEvent failed(String sessionId, String message, int exitCode) {
        return failed(sessionId, message, exitCode, null);
    }

    public static HeadlessRunEvent failed(String sessionId, String message, int exitCode, JsonNode diagnostics) {
        return new HeadlessRunEvent(0, Type.RUN_FAILED, sessionId, "", "", "",
                "", false, 0, exitCode, message, Map.of(), diagnostics);
    }

    public static HeadlessRunEvent detached(String sessionId, String message) {
        return new HeadlessRunEvent(0, Type.RUN_DETACHED, sessionId, "", "", "",
                "", true, 0, 0, message, Map.of());
    }
}
