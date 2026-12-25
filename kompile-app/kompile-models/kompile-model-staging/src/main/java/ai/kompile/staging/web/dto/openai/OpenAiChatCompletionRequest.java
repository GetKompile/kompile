package ai.kompile.staging.web.dto.openai;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class OpenAiChatCompletionRequest {
    private String model;
    private List<OpenAiMessage> messages;
    @Builder.Default
    private boolean stream = false;
    @Builder.Default
    private double temperature = 1.0;
    @JsonProperty("max_tokens")
    @Builder.Default
    private int maxTokens = 256;
    @JsonProperty("top_p")
    @Builder.Default
    private double topP = 1.0;
    private List<String> stop;
    @JsonProperty("reasoning_effort")
    private String reasoningEffort;
    @JsonProperty("enable_thinking")
    private Boolean enableThinking;
    private Object think;
    @JsonProperty("chat_template_kwargs")
    private Map<String, Object> chatTemplateKwargs;
    private List<Map<String, Object>> tools;
    @JsonProperty("tool_choice")
    private Object toolChoice;
}
