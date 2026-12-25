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

package ai.kompile.cli.main.chat.tools;

import java.util.List;
import java.util.Map;

/**
 * Result returned by an {@link ai.kompile.cli.plugin.api.tools.ExtensionTool} execution.
 */
public class ToolResult {
    /** Metadata flag indicating that the output body was already emitted live. */
    public static final String OUTPUT_STREAMED_METADATA = "outputStreamed";
    /** Metadata key for a chart description that the web tool card draws; the terminal skips it. */
    public static final String CHART_METADATA = "chart";

    /**
     * Inline image returned by a tool (e.g. browser/desktop screenshot or MCP image block).
     * {@code width} and {@code height} report the encoded pixel dimensions sent to the model
     * ({@code 0} when unknown).
     */
    public record ImageContent(String mimeType, String base64Data, String path, int width, int height) {
        public ImageContent(String mimeType, String base64Data, String path) {
            this(mimeType, base64Data, path, 0, 0);
        }
    }

    private final String title;
    private final String output;
    private final Map<String, Object> metadata;
    private final boolean error;
    private final List<ImageContent> images;

    public ToolResult(String title, String output, Map<String, Object> metadata) {
        this(title, output, metadata, false, List.of());
    }

    public ToolResult(String title, String output, Map<String, Object> metadata, boolean error) {
        this(title, output, metadata, error, List.of());
    }

    public ToolResult(String title, String output, Map<String, Object> metadata, boolean error,
                      List<ImageContent> images) {
        this.title = title;
        this.output = output;
        this.metadata = metadata != null ? metadata : Map.of();
        this.error = error;
        this.images = images != null && !images.isEmpty() ? List.copyOf(images) : List.of();
    }

    public static ToolResult success(String output) {
        return new ToolResult("", output, Map.of());
    }

    public static ToolResult success(String title, String output) {
        return new ToolResult(title, output, Map.of());
    }

    public static ToolResult success(String title, String output, Map<String, Object> metadata) {
        return new ToolResult(title, output, metadata);
    }

    public static ToolResult error(String message) {
        return new ToolResult("error", message, Map.of(), true);
    }

    /** Return a copy of this result with inline image attachments for multimodal tool turns. */
    public ToolResult withImages(List<ImageContent> images) {
        if (images == null || images.isEmpty()) {
            return this;
        }
        return new ToolResult(this.title, this.output, this.metadata, this.error, images);
    }

    public String getTitle() { return title; }
    public String getOutput() { return output; }
    public Map<String, Object> getMetadata() { return metadata; }
    public boolean isError() { return error; }
    public List<ImageContent> getImages() { return images; }
    public boolean hasImages() { return !images.isEmpty(); }

    public boolean isOutputStreamed() {
        Object value = metadata.get(OUTPUT_STREAMED_METADATA);
        return Boolean.TRUE.equals(value)
                || (value instanceof String text && Boolean.parseBoolean(text));
    }

    @Override
    public String toString() {
        if (title != null && !title.isEmpty()) {
            return title + ": " + output;
        }
        return output;
    }
}
