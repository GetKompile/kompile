/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.staging.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Response DTO for LLM model status.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmModelStatusResponse {
    private String modelId;
    private boolean loaded;
    private long memoryUsageMb;
    private String kvCacheType;
    private String message;
    private String decoderPath;
    private int maxContextLength;
    /**
     * Effective KV-cache / position bucket chosen at load time via
     * {@link ai.kompile.utils.inference.InferenceBatchPlanner#bucketFor}.
     * Requests whose (prompt + maxNewTokens) exceed this bucket will be
     * rounded up to the next bucket or clamped to the model context window.
     * 0 = not yet set (model not loaded or bucketing not applicable).
     */
    private int kvBucket;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer maxOutputTokens;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean supportsImageInput;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<String> thinkingVariants;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Map<String, String> thinkingLabels;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String defaultThinking;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String thinkingToggleArgument;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String thinkingEffortArgument;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer declaredContextLength;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer maxPrefillLength;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer maxKvCacheLength;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer prefillChunkSize;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String sizingMode;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String runtimeSizingSummary;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long estimatedMemoryBytes;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long availableMemoryBytes;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Map<String, Object> prefixCacheStats;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Map<String, Object> admissionReceipt;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer decodePipelineDepth;
}
