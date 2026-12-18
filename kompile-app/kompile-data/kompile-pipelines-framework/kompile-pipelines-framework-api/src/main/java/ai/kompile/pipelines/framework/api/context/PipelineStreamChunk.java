/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.pipelines.framework.api.context;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A single incremental payload emitted by a running pipeline step during real-time streaming
 * (for example, a chunk of {@code pcm_s16le} audio from Piper or Kokoro TTS).
 */
public record PipelineStreamChunk(
        String streamType,
        int chunkIndex,
        int totalChunks,
        boolean finalChunk,
        String mediaType,
        String encoding,
        String data,
        Map<String, Object> metadata) {

    public PipelineStreamChunk {
        streamType = streamType == null || streamType.isBlank() ? "audio" : streamType.trim();
        chunkIndex = Math.max(0, chunkIndex);
        totalChunks = Math.max(0, totalChunks);
        mediaType = mediaType == null || mediaType.isBlank() ? "application/octet-stream" : mediaType.trim();
        encoding = encoding == null || encoding.isBlank() ? "base64" : encoding.trim();
        data = data == null ? "" : data;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    /** Convert to the extensible v1 pipeline-runtime STREAM_CHUNK payload. */
    public Map<String, Object> toMap() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("streamType", streamType);
        payload.put("chunkIndex", chunkIndex);
        payload.put("totalChunks", totalChunks);
        payload.put("finalChunk", finalChunk);
        payload.put("mediaType", mediaType);
        payload.put("encoding", encoding);
        payload.put("data", data);
        if (!metadata.isEmpty()) {
            payload.put("metadata", metadata);
        }
        return Map.copyOf(payload);
    }
}
