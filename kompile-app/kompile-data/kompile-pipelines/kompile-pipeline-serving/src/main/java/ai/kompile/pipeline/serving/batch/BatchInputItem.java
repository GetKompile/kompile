/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.pipeline.serving.batch;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Single input record for an offline batch pipeline run.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BatchInputItem(
        String customId,
        Map<String, Object> input
) {
    public BatchInputItem {
        if (customId == null || customId.isBlank()) {
            throw new IllegalArgumentException("customId must not be blank");
        }
        input = input == null ? Map.of() : new LinkedHashMap<>(input);
    }
}
