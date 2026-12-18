package ai.kompile.serving.openai.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** OpenAI-compatible {@code POST /v1/embeddings} request DTO. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
public class EmbeddingRequest {

    private String model;
    /** String or List&lt;String&gt; inputs to embed. */
    private Object input;

    @JsonProperty("encoding_format")
    private String encodingFormat;

    private Integer dimensions;
}
