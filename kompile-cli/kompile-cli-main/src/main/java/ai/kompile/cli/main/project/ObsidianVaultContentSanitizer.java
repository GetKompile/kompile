/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.project;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic sanitizer and renderer for Obsidian vault files during local crawl ingestion.
 *
 * <p>Handles three real-world Obsidian formats that otherwise pollute or bypass local RAG indexing:
 * <ul>
 *   <li>JSON Canvas ({@code .canvas}) files are rendered into readable structured Markdown listing
 *       groups, nodes (with {@code [[Note]]} links for file nodes), and labeled edges.</li>
 *   <li>Excalidraw ({@code .excalidraw.md}) notes have their compressed JSON drawing payloads
 *       stripped while preserving {@code # Text Elements} and frontmatter.</li>
 *   <li>Unexecuted {@code ```dataview} and {@code ```dataviewjs} query blocks are removed so
 *       query boilerplate does not dilute chunk embeddings, while prose and inline
 *       {@code key:: value} fields remain intact.</li>
 * </ul>
 */
public final class ObsidianVaultContentSanitizer {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern DATAVIEW_FENCE = Pattern.compile(
            "(?is)^[ \\t]*```[ \\t]*dataview(?:js)?\\b[^\\n]*\\R.*?^[ \\t]*```[ \\t]*(?:\\R|$)",
            Pattern.MULTILINE);
    private static final Pattern EXCALIDRAW_BLOCK_ID = Pattern.compile("\\s+\\^[A-Za-z0-9_-]{6,}\\s*$");
    private static final Pattern EXCALIDRAW_COMMENT_DRAWING = Pattern.compile(
            "(?s)%%\\s*\\R\\s*#\\s*Drawing\\b.*?%%",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EXCALIDRAW_COMPRESSED_FENCE = Pattern.compile(
            "(?is)^[ \\t]*```[ \\t]*compressed-json\\b[^\\n]*\\R.*?^[ \\t]*```[ \\t]*(?:\\R|$)",
            Pattern.MULTILINE);
    private static final Pattern EXCESS_BLANK_LINES = Pattern.compile("\\n{3,}");

    private ObsidianVaultContentSanitizer() {
    }

    public static boolean isCanvasFile(String fileName) {
        return fileName != null && fileName.toLowerCase(Locale.ROOT).endsWith(".canvas");
    }

    public static boolean isExcalidrawFile(String fileName) {
        return fileName != null && fileName.toLowerCase(Locale.ROOT).endsWith(".excalidraw.md");
    }

    public static boolean isMarkdownOrCanvasFile(String fileName) {
        if (fileName == null) {
            return false;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".canvas");
    }

    /**
     * Converts an Obsidian JSON Canvas ({@code .canvas}) payload into clean Markdown for RAG
     * chunking. Falls back to the raw payload if the JSON cannot be parsed.
     */
    public static String renderCanvasToMarkdown(String rawJson, String fallbackTitle) {
        if (rawJson == null || rawJson.isBlank()) {
            return "";
        }
        String title = stripCanvasExtension(fallbackTitle == null || fallbackTitle.isBlank()
                ? "Obsidian Canvas"
                : fallbackTitle);
        try {
            JsonNode root = JSON.readTree(rawJson);
            if (!root.isObject() || (!root.has("nodes") && !root.has("edges"))) {
                return rawJson;
            }
            JsonNode nodes = root.path("nodes");
            JsonNode edges = root.path("edges");

            Map<String, String> labelsById = new LinkedHashMap<>();
            List<String> groups = new ArrayList<>();
            List<String> nodeEntries = new ArrayList<>();

            if (nodes.isArray()) {
                for (JsonNode node : nodes) {
                    String id = node.path("id").asText("").trim();
                    String type = node.path("type").asText("text").trim().toLowerCase(Locale.ROOT);
                    switch (type) {
                        case "group" -> {
                            String label = firstNonBlank(node.path("label").asText(""), id);
                            if (!id.isEmpty()) {
                                labelsById.put(id, label);
                            }
                            groups.add("- **" + label + "**");
                        }
                        case "file" -> {
                            String filePath = node.path("file").asText("").trim();
                            String subpath = node.path("subpath").asText("").trim();
                            String noteStem = noteStemFromPath(filePath);
                            String wikiRef = "[[" + noteStem + subpath + "]]";
                            if (!id.isEmpty()) {
                                labelsById.put(id, wikiRef);
                            }
                            nodeEntries.add("- File: " + wikiRef
                                    + (filePath.isEmpty() ? "" : " (`" + filePath + "`)"));
                        }
                        case "link" -> {
                            String url = node.path("url").asText("").trim();
                            String display = firstNonBlank(url, id);
                            if (!id.isEmpty()) {
                                labelsById.put(id, display);
                            }
                            nodeEntries.add("- Link: " + display);
                        }
                        default -> {
                            String text = node.path("text").asText("").trim();
                            String display = firstLine(text, id);
                            if (!id.isEmpty()) {
                                labelsById.put(id, display);
                            }
                            if (!text.isEmpty()) {
                                nodeEntries.add("- Note: " + text.replace("\r\n", "\n").replace("\n", " / "));
                            }
                        }
                    }
                }
            }

            List<String> connectionEntries = new ArrayList<>();
            if (edges.isArray()) {
                for (JsonNode edge : edges) {
                    String fromId = edge.path("fromNode").asText("").trim();
                    String toId = edge.path("toNode").asText("").trim();
                    if (fromId.isEmpty() || toId.isEmpty()) {
                        continue;
                    }
                    String fromLabel = labelsById.getOrDefault(fromId, fromId);
                    String toLabel = labelsById.getOrDefault(toId, toId);
                    String edgeLabel = edge.path("label").asText("").trim();
                    if (edgeLabel.isEmpty()) {
                        connectionEntries.add("- " + fromLabel + " --> " + toLabel);
                    } else {
                        connectionEntries.add("- " + fromLabel + " --[" + edgeLabel + "]--> " + toLabel);
                    }
                }
            }

            StringBuilder md = new StringBuilder();
            md.append("# ").append(title).append("\n\n");
            md.append("Obsidian Canvas board.\n");
            if (!groups.isEmpty()) {
                md.append("\n## Groups\n\n");
                for (String group : groups) {
                    md.append(group).append('\n');
                }
            }
            if (!nodeEntries.isEmpty()) {
                md.append("\n## Nodes\n\n");
                for (String entry : nodeEntries) {
                    md.append(entry).append('\n');
                }
            }
            if (!connectionEntries.isEmpty()) {
                md.append("\n## Connections\n\n");
                for (String connection : connectionEntries) {
                    md.append(connection).append('\n');
                }
            }
            return md.toString();
        } catch (Exception ignored) {
            return rawJson;
        }
    }

    /**
     * Strips Excalidraw compressed-JSON drawing payloads and unexecuted Dataview query fences
     * from Obsidian Markdown notes while leaving prose, frontmatter, statblocks, Markdown tables,
     * and Dataview inline fields intact.
     */
    public static String sanitizeObsidianMarkdown(String raw, String fileName) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String normalized = raw.replace("\r\n", "\n");
        boolean excalidraw = isExcalidrawFile(fileName)
                || normalized.contains("excalidraw-plugin:")
                || normalized.contains("```compressed-json");
        boolean hasDataview = normalized.toLowerCase(Locale.ROOT).contains("```dataview");

        if (!excalidraw && !hasDataview) {
            return raw;
        }

        String cleaned = normalized;
        if (excalidraw) {
            cleaned = stripExcalidrawPayload(cleaned);
        }
        if (hasDataview) {
            cleaned = DATAVIEW_FENCE.matcher(cleaned).replaceAll("");
        }
        cleaned = EXCESS_BLANK_LINES.matcher(cleaned).replaceAll("\n\n").trim();
        return cleaned.isEmpty() ? "" : cleaned + "\n";
    }

    private static String stripExcalidrawPayload(String text) {
        String cleaned = EXCALIDRAW_COMMENT_DRAWING.matcher(text).replaceAll("");
        cleaned = EXCALIDRAW_COMPRESSED_FENCE.matcher(cleaned).replaceAll("");

        // Remove any trailing standalone "# Drawing" / "## Drawing" section left outside comments.
        int drawingIdx = findHeading(cleaned, "Drawing");
        if (drawingIdx >= 0) {
            cleaned = cleaned.substring(0, drawingIdx);
        }

        // Remove the standard Excalidraw warning header and trailing "^blockId" suffixes on text elements.
        String[] lines = cleaned.split("\n", -1);
        StringBuilder out = new StringBuilder();
        boolean inTextElements = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.equals("==⚠  Switch to EXCALIDRAW VIEW in the MORE OPTIONS menu of this document. ⚠==")) {
                continue;
            }
            if (trimmed.equals("%%")) {
                continue;
            }
            if (trimmed.equalsIgnoreCase("# Text Elements") || trimmed.equalsIgnoreCase("## Text Elements")) {
                inTextElements = true;
                out.append(line).append('\n');
                continue;
            }
            if (trimmed.startsWith("#")) {
                inTextElements = false;
            }
            if (inTextElements) {
                String withoutId = EXCALIDRAW_BLOCK_ID.matcher(line).replaceAll("");
                out.append(withoutId).append('\n');
            } else {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static int findHeading(String text, String headingName) {
        Pattern headingPattern = Pattern.compile(
                "(?im)^#{1,3}\\s+" + Pattern.quote(headingName) + "\\s*$");
        Matcher matcher = headingPattern.matcher(text);
        return matcher.find() ? matcher.start() : -1;
    }

    static String noteStemFromPath(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        String normalized = path.replace('\\', '/').trim();
        int slash = normalized.lastIndexOf('/');
        String base = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        String lower = base.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".excalidraw.md")) {
            return base.substring(0, base.length() - ".excalidraw.md".length());
        }
        if (lower.endsWith(".markdown")) {
            return base.substring(0, base.length() - ".markdown".length());
        }
        if (lower.endsWith(".md")) {
            return base.substring(0, base.length() - ".md".length());
        }
        if (lower.endsWith(".canvas")) {
            return base.substring(0, base.length() - ".canvas".length());
        }
        return base;
    }

    private static String stripCanvasExtension(String title) {
        String lower = title.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".canvas")) {
            return title.substring(0, title.length() - ".canvas".length());
        }
        return title;
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary.trim();
        }
        return fallback == null ? "" : fallback.trim();
    }

    private static String firstLine(String text, String fallback) {
        if (text == null || text.isBlank()) {
            return fallback == null ? "" : fallback.trim();
        }
        String[] lines = text.replace("\r\n", "\n").split("\n");
        for (String line : lines) {
            String trimmed = line.trim().replaceFirst("^#+\\s*", "");
            if (!trimmed.isEmpty()) {
                return trimmed.length() > 96 ? trimmed.substring(0, 93) + "..." : trimmed;
            }
        }
        return fallback == null ? "" : fallback.trim();
    }
}
