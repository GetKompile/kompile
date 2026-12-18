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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

/**
 * JSON-serialized arguments passed from the slim CLI / Web harness to
 * {@link ModelWorkflowSubprocessMain}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ModelWorkflowSubprocessArgs(
        String jobId,
        String workflowType,
        String baseModelId,
        String baseModelPath,
        String baseModelDir,
        String tokenizerPath,
        String teacherModelId,
        String teacherModelPath,
        String rewardModelId,
        String rewardModelPath,
        String datasetPath,
        String datasetFormat,
        String outputModelId,
        String outputDir,
        String saveFormat,
        Boolean mergeAdapter,
        String peftType,
        Map<String, Object> peftConfig,
        Map<String, Object> abliterationConfig,
        Map<String, Object> alignmentConfig,
        Map<String, Object> distillationConfig,
        Map<String, Object> optimizationConfig,
        Map<String, Object> evaluationConfig,
        Map<String, Object> trainingConfig,
        List<String> harmfulPrompts,
        List<String> harmlessPrompts,
        String harmfulPromptsFile,
        String harmlessPromptsFile,
        Map<String, Object> options
) {
    public String effectiveSaveFormat() {
        if (saveFormat == null || saveFormat.isBlank()) {
            return "sdz";
        }
        String norm = saveFormat.trim().toLowerCase(java.util.Locale.ROOT);
        return ("fb".equals(norm) || ".fb".equals(norm)) ? "fb" : "sdz";
    }

    public boolean effectiveMergeAdapter() {
        return mergeAdapter == null || mergeAdapter;
    }
}
