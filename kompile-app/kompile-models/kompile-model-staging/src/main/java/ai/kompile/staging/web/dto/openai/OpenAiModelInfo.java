package ai.kompile.staging.web.dto.openai;

import com.fasterxml.jackson.annotation.JsonInclude;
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
@JsonInclude(JsonInclude.Include.NON_NULL)
public class OpenAiModelInfo {
    private String id;
    @Builder.Default
    private String object = "model";
    private long created;
    @JsonProperty("owned_by")
    @Builder.Default
    private String ownedBy = "kompile-local";
    @JsonProperty("context_length")
    private Integer contextLength;
    @JsonProperty("supports_image_input")
    private Boolean supportsImageInput;
    @JsonProperty("thinking_variants")
    private List<String> thinkingVariants;
    @JsonProperty("thinking_labels")
    private Map<String, String> thinkingLabels;
    @JsonProperty("default_thinking")
    private String defaultThinking;
}
