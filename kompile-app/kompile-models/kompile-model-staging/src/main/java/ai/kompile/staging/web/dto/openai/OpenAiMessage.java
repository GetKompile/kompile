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
public class OpenAiMessage {
    private String role;
    private String content;
    @JsonProperty("reasoning_content")
    private String reasoningContent;
    @JsonProperty("tool_calls")
    private List<Map<String, Object>> toolCalls;
    @JsonProperty("tool_call_id")
    private String toolCallId;
    private String name;
}
