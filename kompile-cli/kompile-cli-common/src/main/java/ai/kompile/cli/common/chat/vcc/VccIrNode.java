/*
 *   Copyright 2026 Kompile Inc.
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

package ai.kompile.cli.common.chat.vcc;

import java.util.List;
import java.util.Objects;

/**
 * Typed Intermediate Representation (IR) node for VCC (arXiv:2603.29678).
 * <p>
 * Line numbers ({@link #startLine()} and {@link #endLine()}, 1-based inclusive) are assigned
 * once before view lowering from the canonical full-view walk. Lowering passes may only select,
 * truncate, or annotate nodes — never reorder or renumber — guaranteeing that every cross-view
 * pointer resolves accurately into the full view.
 */
public final class VccIrNode {

    public enum NodeType {
        META,
        META_HEADER,
        SYSTEM,
        USER,
        ASSISTANT,
        THINKING,
        REDACTED_THINKING,
        TOOL_CALL,
        TOOL_RESULT,
        TOOL_ERROR,
        ATTACHMENT
    }

    private final NodeType type;
    private final List<String> content;
    private final boolean searchable;
    private final int sectionIndex;
    private final int blockIndex;
    private final String toolSummary;
    private final String toolName;
    private final String shortToolId;

    private int startLine = -1;
    private int endLine = -1;

    VccIrNode(NodeType type,
              List<String> content,
              boolean searchable,
              int sectionIndex,
              int blockIndex,
              String toolSummary,
              String toolName,
              String shortToolId) {
        this.type = Objects.requireNonNull(type, "type");
        this.content = content == null ? List.of() : List.copyOf(content);
        this.searchable = searchable;
        this.sectionIndex = sectionIndex;
        this.blockIndex = blockIndex;
        this.toolSummary = toolSummary;
        this.toolName = toolName;
        this.shortToolId = shortToolId;
    }

    public NodeType type() { return type; }
    public List<String> content() { return content; }
    public boolean searchable() { return searchable; }
    public int sectionIndex() { return sectionIndex; }
    public int blockIndex() { return blockIndex; }
    public String toolSummary() { return toolSummary; }
    public String toolName() { return toolName; }
    public String shortToolId() { return shortToolId; }

    /** 1-based inclusive start line in the full view, or {@code -1} if unemitted. */
    public int startLine() { return startLine; }

    /** 1-based inclusive end line in the full view, or {@code -1} if unemitted. */
    public int endLine() { return endLine; }

    void assignLines(int startLine, int endLine) {
        this.startLine = startLine;
        this.endLine = endLine;
    }

    public boolean isThinking() {
        return type == NodeType.THINKING || type == NodeType.REDACTED_THINKING;
    }

    public boolean isTruncatable() {
        return switch (type) {
            case META, META_HEADER, THINKING, REDACTED_THINKING, ATTACHMENT -> false;
            default -> true;
        };
    }

    public boolean isToolSummaryMeta() {
        return toolSummary != null;
    }

    /** Semantic role tag emitted in the transposed index-oriented adaptive view. */
    public String roleTag() {
        return switch (type) {
            case USER -> "user";
            case ASSISTANT -> "assistant";
            case THINKING -> "thinking";
            case REDACTED_THINKING -> "redacted_thinking";
            case TOOL_CALL -> "tool_call";
            case TOOL_RESULT -> "tool_result";
            case TOOL_ERROR -> "tool_error";
            case SYSTEM -> "system";
            case ATTACHMENT -> "attachment";
            case META, META_HEADER -> "meta";
        };
    }
}
