package ai.kompile.cli.main.extensions.tools;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.Objects;

/** Only construction dependencies shared by the built-in tool families. No execution/session state. */
public record ToolExtensionContext(ObjectMapper objectMapper, String baseUrl, String graphBaseUrl,
                                   String crawlBaseUrl, String contextualIntelligenceUrl,
                                   Path workingDirectory, Surface surface) {
    public enum Surface { CHAT, MCP }

    public ToolExtensionContext(ObjectMapper objectMapper, String baseUrl, String graphBaseUrl,
                                String crawlBaseUrl, Path workingDirectory, Surface surface) {
        this(objectMapper, baseUrl, graphBaseUrl, crawlBaseUrl, null, workingDirectory, surface);
    }

    public ToolExtensionContext {
        Objects.requireNonNull(objectMapper, "objectMapper");
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        Objects.requireNonNull(surface, "surface");
    }

    /** First non-blank URL for graph/grounding/reasoning HTTP contracts. */
    public String effectiveGraphAppBaseUrl() {
        if (baseUrl != null && !baseUrl.isBlank()) return baseUrl;
        if (contextualIntelligenceUrl != null && !contextualIntelligenceUrl.isBlank()) return contextualIntelligenceUrl;
        return null;
    }

    /** First non-blank URL for graph-service import/export/query contracts. */
    public String effectiveGraphServiceBaseUrl() {
        if (graphBaseUrl != null && !graphBaseUrl.isBlank()) return graphBaseUrl;
        if (contextualIntelligenceUrl != null && !contextualIntelligenceUrl.isBlank()) return contextualIntelligenceUrl;
        return null;
    }
}
