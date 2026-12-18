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
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Durable status and provenance manifest for an offline batch pipeline job.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BatchJobManifest {

    public enum Status {
        PENDING,
        RUNNING,
        COMPLETED,
        PARTIAL_FAILURE,
        FAILED,
        CANCELLED
    }

    private String batchId;
    private String pipelineId;
    private long definitionVersion;
    private Status status;
    private String inputPath;
    private String outputPath;
    private String errorPath;
    private int totalItems;
    private int completedItems;
    private int failedItems;
    private int skippedItems;
    private int chunkSize;
    private boolean continueOnError;
    private int maxRetries;
    private String createdAt;
    private String startedAt;
    private String updatedAt;
    private String completedAt;
    private String lastError;

    public boolean isTerminal() {
        return status == Status.COMPLETED
                || status == Status.PARTIAL_FAILURE
                || status == Status.FAILED
                || status == Status.CANCELLED;
    }
}
