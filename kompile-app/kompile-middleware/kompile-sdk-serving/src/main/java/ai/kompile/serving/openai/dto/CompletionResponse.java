package ai.kompile.serving.openai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** OpenAI-compatible {@code POST /v1/completions} response DTO. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CompletionResponse {

    private String id;
    private String object;
    private long created;
    private String model;
    private List<Choice> choices;
    private ChatCompletionResponse.Usage usage;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Choice {
        private int index;
        private String text;
        private ChatCompletionResponse.Logprobs logprobs;

        @JsonProperty("finish_reason")
        private String finishReason;
    }
}
