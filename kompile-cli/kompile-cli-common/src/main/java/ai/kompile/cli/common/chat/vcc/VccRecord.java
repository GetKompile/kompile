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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Format-agnostic input record for the View-oriented Conversation Compiler (VCC, arXiv:2603.29678).
 * <p>
 * Frontend lexers (Kompile conversation ledger, web chat history, or Claude Code JSONL transcripts)
 * lower source traces into a sequence of {@link VccRecord} values; the compiler IR, single-pass
 * line assignment, and three views ({@code full}, {@code ui}, {@code adaptive/transposed}) are
 * completely shared across all frontends.
 */
public record VccRecord(
        Kind kind,
        String messageId,
        String text,
        String toolName,
        String toolCallId,
        String argumentsJson,
        List<String> attachments,
        boolean compactSummary) {

    public enum Kind {
        SYSTEM,
        USER,
        ASSISTANT,
        THINKING,
        REDACTED_THINKING,
        TOOL_CALL,
        TOOL_RESULT,
        TOOL_ERROR,
        COMPACT_BOUNDARY
    }

    private static final Set<String> CLAUDE_DISCARD_TYPES = Set.of(
            "queue-operation", "file-history-snapshot", "last-prompt", "progress");

    private static final Set<String> CLAUDE_DISCARD_SYSTEM_SUBTYPES = Set.of(
            "stop_hook_summary", "api_error", "bridge_status", "informational", "local_command");

    public VccRecord {
        Objects.requireNonNull(kind, "kind");
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }

    public static VccRecord system(String text) {
        return new VccRecord(Kind.SYSTEM, null, text, null, null, null, List.of(), false);
    }

    public static VccRecord user(String text) {
        return new VccRecord(Kind.USER, null, text, null, null, null, List.of(), false);
    }

    public static VccRecord user(String text, List<String> attachments) {
        return new VccRecord(Kind.USER, null, text, null, null, null, attachments, false);
    }

    public static VccRecord compactSummary(String text) {
        return new VccRecord(Kind.USER, null, text, null, null, null, List.of(), true);
    }

    public static VccRecord assistant(String text) {
        return assistant(null, text);
    }

    public static VccRecord assistant(String messageId, String text) {
        return new VccRecord(Kind.ASSISTANT, messageId, text, null, null, null, List.of(), false);
    }

    public static VccRecord thinking(String messageId, String text) {
        return new VccRecord(Kind.THINKING, messageId, text, null, null, null, List.of(), false);
    }

    public static VccRecord redactedThinking(String messageId) {
        return new VccRecord(Kind.REDACTED_THINKING, messageId, "[content redacted by model provider]",
                null, null, null, List.of(), false);
    }

    public static VccRecord toolCall(String messageId, String toolName, String toolCallId,
                                     String argumentsJson, String fallbackText) {
        return new VccRecord(Kind.TOOL_CALL, messageId, fallbackText, toolName, toolCallId,
                argumentsJson, List.of(), false);
    }

    public static VccRecord toolResult(String toolName, String toolCallId, String text, boolean error) {
        return new VccRecord(error ? Kind.TOOL_ERROR : Kind.TOOL_RESULT, null, text,
                toolName, toolCallId, null, List.of(), false);
    }

    public static VccRecord compactBoundary() {
        return new VccRecord(Kind.COMPACT_BOUNDARY, null, null, null, null, null, List.of(), false);
    }

    /**
     * Lex a Claude Code JSONL transcript into {@link VccRecord}s, dropping zero-content
     * records (queue-operation, progress, file-history-snapshot, api_error, etc.) and preserving
     * {@code compact_boundary} markers and assistant {@code message.id} values for chunk merging.
     */
    public static List<VccRecord> lexClaudeJsonl(List<String> jsonlLines, ObjectMapper mapper) {
        if (jsonlLines == null || jsonlLines.isEmpty()) {
            return List.of();
        }
        ObjectMapper effectiveMapper = mapper != null ? mapper : new ObjectMapper();
        List<VccRecord> out = new ArrayList<>();
        for (String line : jsonlLines) {
            if (line == null || line.isBlank()) {
                continue;
            }
            JsonNode root;
            try {
                root = effectiveMapper.readTree(line);
            } catch (Exception ignored) {
                continue;
            }
            if (root == null || !root.isObject()) {
                continue;
            }
            String type = root.path("type").asText("");
            if (CLAUDE_DISCARD_TYPES.contains(type)) {
                continue;
            }
            if ("system".equals(type)) {
                String subtype = root.path("subtype").asText("");
                if (CLAUDE_DISCARD_SYSTEM_SUBTYPES.contains(subtype)) {
                    continue;
                }
                if ("compact_boundary".equals(subtype)) {
                    out.add(compactBoundary());
                    continue;
                }
                String content = root.path("content").asText("");
                if (content.isEmpty()) {
                    content = extractText(root.path("message").path("content"));
                }
                if (!content.isEmpty()) {
                    out.add(system(content));
                }
            } else if ("user".equals(type)) {
                JsonNode msg = root.path("message");
                JsonNode content = msg.path("content");
                if (root.path("isCompactSummary").asBoolean(false)) {
                    out.add(compactSummary(extractText(content)));
                    continue;
                }
                if (content.isTextual()) {
                    String text = content.asText("");
                    if (!text.isEmpty()) {
                        out.add(user(text));
                    }
                } else if (content.isArray()) {
                    StringBuilder userText = new StringBuilder();
                    List<String> userAttachments = new ArrayList<>();
                    List<JsonNode> toolResults = new ArrayList<>();
                    for (JsonNode block : content) {
                        String bt = block.path("type").asText("");
                        if ("tool_result".equals(bt)) {
                            toolResults.add(block);
                        } else if ("text".equals(bt)) {
                            String t = block.path("text").asText("");
                            if (!t.isEmpty()) {
                                if (!userText.isEmpty()) userText.append('\n');
                                userText.append(t);
                            }
                        } else if ("image".equals(bt)) {
                            userAttachments.add("[image]");
                        } else if ("document".equals(bt)) {
                            userAttachments.add("[document]");
                        }
                    }
                    if (!userText.isEmpty() || !userAttachments.isEmpty()) {
                        out.add(user(userText.toString(), userAttachments));
                    }
                    for (JsonNode tr : toolResults) {
                        String toolUseId = tr.path("tool_use_id").asText("");
                        boolean isError = tr.path("is_error").asBoolean(false);
                        String body = extractToolResultText(tr.path("content"));
                        out.add(toolResult(null, toolUseId, body, isError));
                    }
                }
            } else if ("assistant".equals(type)) {
                JsonNode msg = root.path("message");
                String messageId = msg.path("id").asText(null);
                JsonNode content = msg.path("content");
                if (content.isTextual()) {
                    String text = content.asText("");
                    if (!text.isEmpty()) {
                        out.add(assistant(messageId, text));
                    }
                } else if (content.isArray()) {
                    for (JsonNode block : content) {
                        String bt = block.path("type").asText("");
                        switch (bt) {
                            case "thinking" -> {
                                String thinking = block.path("thinking").asText("");
                                if (!thinking.isEmpty()) {
                                    out.add(thinking(messageId, thinking));
                                }
                            }
                            case "redacted_thinking" -> out.add(redactedThinking(messageId));
                            case "text" -> {
                                String text = block.path("text").asText("");
                                if (!text.isEmpty()) {
                                    out.add(assistant(messageId, text));
                                }
                            }
                            case "tool_use" -> {
                                String name = block.path("name").asText("unknown");
                                String id = block.path("id").asText("");
                                JsonNode input = block.path("input");
                                String argsJson = input.isMissingNode() || input.isNull()
                                        ? null : input.toString();
                                out.add(toolCall(messageId, name, id, argsJson, null));
                            }
                            case "image" -> out.add(assistant(messageId, "[image]"));
                            case "document" -> out.add(assistant(messageId, "[document]"));
                            default -> { }
                        }
                    }
                }
            }
        }
        return out;
    }

    private static String extractText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText("");
        }
        if (node.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : node) {
                if ("text".equals(item.path("type").asText(""))) {
                    String t = item.path("text").asText("");
                    if (!t.isEmpty()) {
                        if (!sb.isEmpty()) sb.append('\n');
                        sb.append(t);
                    }
                }
            }
            return sb.toString();
        }
        return "";
    }

    private static String extractToolResultText(JsonNode content) {
        if (content == null || content.isMissingNode() || content.isNull()) {
            return "";
        }
        if (content.isTextual()) {
            return content.asText("");
        }
        if (content.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode item : content) {
                String bt = item.path("type").asText("");
                if ("text".equals(bt)) {
                    parts.add(item.path("text").asText(""));
                } else if ("image".equals(bt)) {
                    parts.add("[image]");
                } else if ("document".equals(bt)) {
                    parts.add("[document]");
                }
            }
            return String.join("\n\n", parts);
        }
        return content.toString();
    }
}
