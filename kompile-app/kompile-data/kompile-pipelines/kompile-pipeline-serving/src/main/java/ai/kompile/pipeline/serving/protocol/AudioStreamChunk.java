/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.pipeline.serving.protocol;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Typed real-time audio chunk decoded from a {@link PipelineRuntimeProtocol#STREAM_CHUNK}
 * protocol message emitted by Piper, Kokoro, or SameDiff audio pipeline steps.
 */
public record AudioStreamChunk(
        int chunkIndex,
        int totalChunks,
        boolean finalChunk,
        int sampleRateHz,
        int channels,
        String sampleFormat,
        String mediaType,
        int sampleCount,
        double durationMs,
        byte[] pcm16Le,
        String voice,
        String backend,
        Map<String, Object> metadata) {

    public AudioStreamChunk {
        chunkIndex = Math.max(0, chunkIndex);
        totalChunks = Math.max(0, totalChunks);
        channels = channels > 0 ? channels : 1;
        sampleFormat = sampleFormat == null || sampleFormat.isBlank() ? "pcm_s16le" : sampleFormat;
        mediaType = mediaType == null || mediaType.isBlank() ? "audio/pcm" : mediaType;
        pcm16Le = pcm16Le == null ? new byte[0] : pcm16Le.clone();
        sampleCount = sampleCount > 0 ? sampleCount : (pcm16Le.length / 2);
        if (durationMs <= 0.0 && sampleRateHz > 0 && sampleCount > 0) {
            durationMs = (sampleCount * 1000.0) / sampleRateHz;
        }
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    /** Defensive copy of the PCM16LE mono audio bytes for this chunk. */
    @Override
    public byte[] pcm16Le() {
        return pcm16Le.clone();
    }

    /** Check whether a protocol message carries an audio {@code STREAM_CHUNK}. */
    public static boolean isAudioChunk(PipelineRuntimeProtocol.Message message) {
        if (message == null || !PipelineRuntimeProtocol.STREAM_CHUNK.equals(message.type())) {
            return false;
        }
        Object streamType = message.payload().get("streamType");
        return streamType == null || "audio".equalsIgnoreCase(String.valueOf(streamType));
    }

    /** Decode a {@link PipelineRuntimeProtocol#STREAM_CHUNK} message into an {@link AudioStreamChunk}. */
    @SuppressWarnings("unchecked")
    public static AudioStreamChunk fromMessage(PipelineRuntimeProtocol.Message message) {
        if (message == null) {
            throw new IllegalArgumentException("message is required");
        }
        Map<String, Object> payload = message.payload();
        Map<String, Object> meta = payload.get("metadata") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();

        int chunkIndex = intValue(payload.get("chunkIndex"), intValue(meta.get("chunkIndex"), 0));
        int totalChunks = intValue(payload.get("totalChunks"), intValue(meta.get("totalChunks"), 0));
        boolean finalChunk = Boolean.TRUE.equals(payload.get("finalChunk"))
                || Boolean.TRUE.equals(meta.get("finalChunk"));
        int sampleRateHz = intValue(meta.get("sampleRateHz"), intValue(payload.get("sampleRateHz"), 0));
        int channels = intValue(meta.get("channels"), intValue(payload.get("channels"), 1));
        String sampleFormat = stringValue(meta.get("sampleFormat"),
                stringValue(payload.get("sampleFormat"), "pcm_s16le"));
        String mediaType = stringValue(payload.get("mediaType"), "audio/pcm");
        String data = stringValue(payload.get("data"), "");
        byte[] pcmBytes = data.isEmpty() ? new byte[0] : Base64.getDecoder().decode(data);
        int sampleCount = intValue(meta.get("sampleCount"), pcmBytes.length / 2);
        double durationMs = doubleValue(meta.get("durationMs"),
                sampleRateHz > 0 ? (sampleCount * 1000.0) / sampleRateHz : 0.0);
        String voice = stringValue(meta.get("voice"), null);
        String backend = stringValue(meta.get("backend"), null);

        return new AudioStreamChunk(
                chunkIndex,
                totalChunks,
                finalChunk,
                sampleRateHz,
                channels,
                sampleFormat,
                mediaType,
                sampleCount,
                durationMs,
                pcmBytes,
                voice,
                backend,
                meta);
    }

    /** Encode this chunk as a {@link PipelineRuntimeProtocol#STREAM_CHUNK} payload map. */
    public Map<String, Object> toProtocolPayload() {
        Map<String, Object> meta = new LinkedHashMap<>(metadata);
        if (sampleRateHz > 0) meta.put("sampleRateHz", sampleRateHz);
        meta.put("channels", channels);
        meta.put("sampleFormat", sampleFormat);
        meta.put("sampleCount", sampleCount);
        meta.put("durationMs", durationMs);
        if (voice != null && !voice.isBlank()) meta.put("voice", voice);
        if (backend != null && !backend.isBlank()) meta.put("backend", backend);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("streamType", "audio");
        payload.put("chunkIndex", chunkIndex);
        payload.put("totalChunks", totalChunks);
        payload.put("finalChunk", finalChunk);
        payload.put("mediaType", mediaType);
        payload.put("encoding", "base64");
        payload.put("data", Base64.getEncoder().encodeToString(pcm16Le));
        payload.put("metadata", Map.copyOf(meta));
        return Map.copyOf(payload);
    }

    private static int intValue(Object value, int defaultValue) {
        if (value instanceof Number n) return n.intValue();
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private static double doubleValue(Object value, double defaultValue) {
        if (value instanceof Number n) return n.doubleValue();
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private static String stringValue(Object value, String defaultValue) {
        if (value == null) return defaultValue;
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? defaultValue : s;
    }
}
