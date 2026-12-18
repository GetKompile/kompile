/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.staging.execution.media;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Durable public envelope for one completed generated image or video artifact.
 */
public record MediaGenerationManifest(
        UUID runId,
        String artifactReference,
        String modality,
        String mediaType,
        String contentHash,
        long byteLength,
        double confidence,
        String modelId,
        String modelVersion,
        String configurationVersion,
        Map<String, Object> metadata
) {
    public MediaGenerationManifest {
        Objects.requireNonNull(runId, "runId");
        artifactReference = requireNonBlank(artifactReference, "artifactReference");
        modality = requireNonBlank(modality, "modality");
        mediaType = requireNonBlank(mediaType, "mediaType");
        contentHash = requireNonBlank(contentHash, "contentHash");
        if (byteLength < 1) {
            throw new IllegalArgumentException("byteLength must be positive");
        }
        if (!Double.isFinite(confidence) || confidence < 0.0 || confidence > 1.0) {
            throw new IllegalArgumentException("confidence must be between 0 and 1");
        }
        modelId = requireNonBlank(modelId, "modelId");
        modelVersion = requireNonBlank(modelVersion, "modelVersion");
        configurationVersion = requireNonBlank(configurationVersion, "configurationVersion");
        metadata = metadata == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(metadata));
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}
