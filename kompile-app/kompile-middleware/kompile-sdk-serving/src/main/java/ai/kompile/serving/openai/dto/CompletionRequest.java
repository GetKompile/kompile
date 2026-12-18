package ai.kompile.serving.openai.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/** OpenAI-compatible {@code POST /v1/completions} request DTO. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
public class CompletionRequest {

    private String model;
    /** String or List&lt;String&gt; prompts. */
    private Object prompt;

    @JsonProperty("max_tokens")
    private Integer maxTokens;

    private Double temperature;

    @JsonProperty("top_p")
    private Double topP;

    private Integer n;
    private Boolean stream;
    private Integer logprobs;
    private List<String> stop;

    @JsonProperty("frequency_penalty")
    private Double frequencyPenalty;

    @JsonProperty("presence_penalty")
    private Double presencePenalty;

    private Long seed;

    @JsonProperty("logit_bias")
    private Map<String, Double> logitBias;

    private Integer priority;

    @JsonProperty("timeout_ms")
    private Long timeoutMs;

    @JsonProperty("adapter_id")
    private String adapterId;
}
