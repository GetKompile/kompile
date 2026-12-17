/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Pure-Java byte-level download progress event for HuggingFace model acquisition.
 * Unknown totals are represented as {@code -1} and omitted from serialized JSON rather than fabricated.
 */
public record LocalModelDownloadProgress(
        String phase,
        String fileName,
        long fileBytesDownloaded,
        long fileTotalBytes,
        long bytesDownloaded,
        long totalBytes,
        int fileIndex,
        int totalFiles,
        String message) {

    /**
     * Serializes this progress event as a single-line JSON progress payload for NDJSON streaming.
     *
     * @param mapper          Jackson mapper
     * @param repository      HuggingFace repo id (owner/model)
     * @param startedAtNanos  monotonic start timestamp ({@link System#nanoTime()}) for measured rate calculation
     */
    public ObjectNode toJsonEvent(ObjectMapper mapper, String repository, long startedAtNanos) {
        ObjectNode node = mapper.createObjectNode();
        node.put("type", "progress");
        if (repository != null && !repository.isBlank()) {
            node.put("repository", repository);
        }
        node.put("phase", phase != null && !phase.isBlank() ? phase : "downloading");
        if (fileName != null && !fileName.isBlank()) {
            node.put("fileName", fileName);
        }
        if (fileBytesDownloaded >= 0L) {
            node.put("fileBytesDownloaded", fileBytesDownloaded);
        }
        if (fileTotalBytes > 0L) {
            node.put("fileTotalBytes", fileTotalBytes);
        }
        if (bytesDownloaded >= 0L) {
            node.put("bytesDownloaded", bytesDownloaded);
        }
        if (totalBytes > 0L) {
            node.put("totalBytes", totalBytes);
            double pct = Math.min(100.0, Math.max(0.0, (bytesDownloaded * 100.0) / totalBytes));
            node.put("percent", Math.round(pct * 10.0) / 10.0);
        } else if (fileTotalBytes > 0L && totalFiles <= 1) {
            double pct = Math.min(100.0, Math.max(0.0, (fileBytesDownloaded * 100.0) / fileTotalBytes));
            node.put("percent", Math.round(pct * 10.0) / 10.0);
        }
        if (fileIndex > 0) {
            node.put("fileIndex", fileIndex);
        }
        if (totalFiles > 0) {
            node.put("totalFiles", totalFiles);
        }
        if (startedAtNanos > 0L && bytesDownloaded > 0L) {
            long elapsedNanos = System.nanoTime() - startedAtNanos;
            if (elapsedNanos >= 100_000_000L) { // at least 100ms elapsed for stable measured throughput
                long bps = (long) (bytesDownloaded / (elapsedNanos / 1_000_000_000.0));
                if (bps > 0L) {
                    node.put("bytesPerSecond", bps);
                }
            }
        }
        if (message != null && !message.isBlank()) {
            node.put("message", message);
        }
        return node;
    }
}
