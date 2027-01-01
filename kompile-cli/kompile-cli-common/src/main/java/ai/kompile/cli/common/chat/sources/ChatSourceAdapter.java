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

package ai.kompile.cli.common.chat.sources;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Adapter for reading chat/transcript data from a single external agent CLI.
 * Implementations are discovered via {@link java.util.ServiceLoader}; the unified
 * identifier string (e.g. {@code claude-code}, {@code cursor}) is used everywhere
 * the source needs to be named in APIs, logs, and storage metadata.
 */
public interface ChatSourceAdapter {

    String id();

    String displayName();

    SourceInfo discover();

    List<ChatSessionSummary> list() throws IOException;

    default List<ChatSessionSummary> list(int limit) throws IOException {
        List<ChatSessionSummary> sessions = list();
        if (limit < 0 || sessions.size() <= limit) {
            return sessions;
        }
        return sessions.subList(0, limit);
    }

    /**
     * List sessions relevant to a working directory. Implementations with a native
     * project index should override this so callers do not enumerate every project
     * and discard unrelated sessions afterwards.
     *
     * <p>The default deliberately returns the unfiltered list; callers still apply
     * their normal path check, preserving adapters that cannot filter efficiently.</p>
     */
    default List<ChatSessionSummary> list(Path workingDirectory) throws IOException {
        return list();
    }

    /**
     * List up to {@code limit} sessions relevant to a working directory (newest first).
     * Negative {@code limit} means unbounded. Adapters with large stores should override this
     * to stop scanning as soon as {@code limit} matching sessions have been collected.
     */
    default List<ChatSessionSummary> list(Path workingDirectory, int limit) throws IOException {
        if (limit == 0) {
            return List.of();
        }
        List<ChatSessionSummary> sessions = list(workingDirectory);
        if (limit < 0 || sessions.size() <= limit) {
            return sessions;
        }
        return sessions.subList(0, limit);
    }

    /**
     * Whether {@link #list(Path)} already applies the provider's native local scope.
     *
     * <p>Most adapters still rely on the caller's exact-directory safety filter. Providers
     * such as OpenCode define "local" as the containing VCS project, so their filtered
     * result must remain authoritative even when individual sessions were started in a
     * nested directory.</p>
     */
    default boolean isWorkingDirectoryScopeAuthoritative() {
        return false;
    }

    List<ChatTurn> readTurns(String sessionId) throws IOException;

    default Optional<Path> resolveWorkingDirectory(String sessionId) throws IOException {
        return Optional.empty();
    }

    default String resolveTitle(String sessionId) throws IOException {
        return sessionId;
    }

    /** Cheap version token + last-modified timestamp for polling a live transcript without reparsing it. */
    record SessionFingerprint(String token, long lastModifiedMillis) { }

    /**
     * Format a raw tool identifier into the same human-readable English display name used by the CLI
     * ({@code TerminalRenderer.prettifyToolName}): strips vendor/MCP prefixes and converts
     * {@code snake_case} / {@code kebab-case} identifiers to Title Case while preserving
     * already-formatted English or CamelCase names.
     */
    static String prettifyToolName(String rawName) {
        if (rawName == null || rawName.isBlank()) return "Tool";
        String name = rawName.trim();
        if (name.startsWith("default_api:")) {
            name = name.substring("default_api:".length());
        }
        if (name.startsWith("functions.") || name.startsWith("functions:")) {
            name = name.substring("functions.".length());
        }
        if (name.startsWith("mcp__")) {
            int lastSep = name.lastIndexOf("__");
            if (lastSep > 4) {
                name = name.substring(lastSep + 2);
            }
        }
        if (name.startsWith("mcp_kompile_")) {
            name = name.substring("mcp_kompile_".length());
        }
        if (name.startsWith("kompile_") || name.startsWith("kompile:")) {
            name = name.substring("kompile_".length());
        }
        if (name.isEmpty()) return "Tool";

        if (name.contains(" ")) {
            return Character.toUpperCase(name.charAt(0)) + name.substring(1);
        }
        if (name.length() > 1) {
            for (int i = 1; i < name.length(); i++) {
                if (Character.isUpperCase(name.charAt(i))) {
                    return Character.toUpperCase(name.charAt(0)) + name.substring(1);
                }
            }
        }
        if (name.indexOf('_') >= 0 || name.indexOf('-') >= 0) {
            String[] parts = name.split("[_-]+");
            StringBuilder sb = new StringBuilder();
            for (String part : parts) {
                if (part.isEmpty()) continue;
                if (sb.length() > 0) sb.append(' ');
                sb.append(Character.toUpperCase(part.charAt(0)));
                if (part.length() > 1) sb.append(part.substring(1));
            }
            if (sb.length() > 0) return sb.toString();
        }
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    /** Generous character bounds for rich tool-call inspection (preserves diffs/edits while staying well below mTLS frame limits). */
    int MAX_RICH_TOOL_INPUT_CHARS = 8_000;
    int MAX_RICH_TOOL_OUTPUT_CHARS = 12_000;

    /** Truncates multi-line tool text while preserving newlines and indentation. */
    static String truncateToolText(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (normalized.isEmpty()) {
            return "";
        }
        if (maxChars <= 0 || normalized.length() <= maxChars) {
            return normalized;
        }
        return normalized.substring(0, maxChars).stripTrailing() + "\n… [truncated]";
    }

    /** Formats a JSON tool input/output node cleanly for UI inspection without collapsing newlines. */
    static String formatToolPayload(com.fasterxml.jackson.databind.JsonNode node, int maxChars) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        String raw;
        if (node.isTextual()) {
            raw = node.asText("");
            String trimmed = raw.trim();
            if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                    || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
                try {
                    com.fasterxml.jackson.databind.JsonNode parsed = ChatAdapterSupport.MAPPER.readTree(trimmed);
                    raw = ChatAdapterSupport.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(parsed);
                } catch (Exception ignored) {
                    // Keep raw text when not valid JSON.
                }
            }
        } else if (node.isArray()) {
            StringBuilder sb = new StringBuilder();
            boolean extractedText = false;
            for (com.fasterxml.jackson.databind.JsonNode item : node) {
                String t = item.isTextual() ? item.asText("") : item.path("text").asText("");
                if (!t.isBlank()) {
                    if (!sb.isEmpty()) sb.append('\n');
                    sb.append(t);
                    extractedText = true;
                }
            }
            if (extractedText) {
                raw = sb.toString();
            } else {
                try {
                    raw = ChatAdapterSupport.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
                } catch (Exception ignored) {
                    raw = node.toString();
                }
            }
        } else {
            try {
                raw = ChatAdapterSupport.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
            } catch (Exception ignored) {
                raw = node.toString();
            }
        }
        return truncateToolText(raw, maxChars);
    }

    /** Structured detail payload matching frontend ToolCallDetail for expandable tool cards. */
    record ToolCallDetailView(String displayName, String preview, String error) { }

    /** Structured tool call matching frontend ToolUseEvent so polled/live chats render native tool cards. */
    record ToolCallView(
            String callId,
            String tool,
            String toolName,
            String input,
            String status,
            Boolean ok,
            Integer textOffset,
            ToolCallDetailView detail) {

        public static ToolCallView started(String callId, String tool, String input, int textOffset) {
            String safeTool = tool == null || tool.isBlank() ? "tool" : tool;
            return new ToolCallView(callId, safeTool, safeTool, input == null ? "" : input,
                    "started", null, textOffset, new ToolCallDetailView(prettifyToolName(safeTool), null, null));
        }

        public static ToolCallView completed(String callId, String tool, String input, boolean ok,
                                             int textOffset, String preview, String error) {
            String safeTool = tool == null || tool.isBlank() ? "tool" : tool;
            return new ToolCallView(callId, safeTool, safeTool, input == null ? "" : input,
                    "completed", ok, textOffset, new ToolCallDetailView(prettifyToolName(safeTool), preview, error));
        }
    }

    /** Rich turn projection carrying thinking, inline tool calls, and live streaming state. */
    record RichTurn(
            String role,
            String content,
            String thinking,
            List<ToolCallView> toolUses,
            Instant timestamp,
            boolean streaming) {

        public static RichTurn fromChatTurn(ChatTurn turn) {
            return new RichTurn(
                    turn.role(),
                    turn.content() == null ? "" : turn.content(),
                    null,
                    List.of(),
                    turn.timestamp(),
                    false);
        }
    }

    /** Per-vendor live session state combining an O(1) change fingerprint with active-session detection. */
    record SessionLiveState(String token, long lastModifiedMillis, boolean active, String activeReason) { }

    /**
     * Per-conversation vendor metadata (active model, provider, thinking/reasoning effort, git branch).
     * All fields are optional and null when unavailable in the underlying vendor store.
     */
    record SessionMetadata(String model, String provider, String thinkingLevel, String gitBranch) {
        public static final SessionMetadata EMPTY = new SessionMetadata(null, null, null, null);

        public SessionMetadata(String model, String provider, String thinkingLevel) {
            this(model, provider, thinkingLevel, null);
        }

        public boolean isEmpty() {
            return (model == null || model.isBlank())
                    && (provider == null || provider.isBlank())
                    && (thinkingLevel == null || thinkingLevel.isBlank())
                    && (gitBranch == null || gitBranch.isBlank());
        }
    }

    /**
     * Read conversation-level metadata (model, provider, thinking effort, git branch) for a single session.
     * Implementations should prefer fast tail/header scans and return empty when no metadata is recorded.
     */
    default Optional<SessionMetadata> readMetadata(String sessionId) throws IOException {
        return Optional.empty();
    }

    /**
     * Lightweight O(1) change fingerprint for a single session (typically file mtime + byte size).
     * Returns empty when an adapter does not have a fast stat path.
     */
    default Optional<SessionFingerprint> sessionFingerprint(String sessionId) throws IOException {
        return Optional.empty();
    }

    /**
     * Vendor-specific live session state (e.g. live PID session file, open in-progress turn).
     * A session is only marked {@code active} when a real process or turn is running; recency
     * alone is surfaced via {@code lastModifiedMillis} without marking the session active.
     */
    default Optional<SessionLiveState> sessionLiveState(String sessionId) throws IOException {
        Optional<SessionFingerprint> fp = sessionFingerprint(sessionId);
        if (fp.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new SessionLiveState(
                fp.get().token(),
                fp.get().lastModifiedMillis(),
                false,
                null));
    }

    /**
     * Read turns including thinking blocks, tool call cards, and live streaming status where supported.
     * Defaults to wrapping {@link #readTurns(String)}.
     */
    default List<RichTurn> readRichTurns(String sessionId) throws IOException {
        return readTurns(sessionId).stream().map(RichTurn::fromChatTurn).toList();
    }
}
