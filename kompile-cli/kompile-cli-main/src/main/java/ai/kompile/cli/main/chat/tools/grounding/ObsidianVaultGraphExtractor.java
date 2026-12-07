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
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.cli.main.project.ObsidianVaultContentSanitizer;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, zero-LLM graph extractor for Obsidian vaults crawled into a local {@code graph.kgraph}.
 *
 * <p>Extracts first-class entities and relations from:
 * <ul>
 *   <li>YAML frontmatter ({@code type:}, {@code tags:}, {@code aliases:}, scalar properties, and
 *       typed {@code [[Wikilink]]} relationships such as the Obsidian Relations plugin style).</li>
 *   <li>Markdown body {@code [[Wikilinks]]} (including {@code [[Target|Alias]]} and
 *       {@code [[Target#Heading]]}) outside fenced code blocks, skipping binary/image embeds.</li>
 *   <li>Dataview inline fields ({@code [key:: value]} and {@code key:: value}), emitting typed
 *       edges when the value contains {@code [[Wikilinks]]} and storing scalar attributes otherwise.</li>
 *   <li>JSON Canvas ({@code .canvas}) boards, mapping file/text/group/link nodes and labeled edges
 *       directly into {@link UnifiedGraph}.</li>
 * </ul>
 */
public final class ObsidianVaultGraphExtractor {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern WIKILINK = Pattern.compile("(!?)\\[\\[([^\\]\\n]+)\\]\\]");
    private static final Pattern BRACKET_INLINE_FIELD = Pattern.compile(
            "\\[([A-Za-z][A-Za-z0-9 _-]{0,40})::\\s*((?:\\[\\[[^\\]\\n]+\\]\\]|[^\\[\\]\\n])+)\\]");
    private static final Pattern LINE_INLINE_FIELD = Pattern.compile(
            "(?m)^(?:[-*]\\s+)?([A-Za-z][A-Za-z0-9 _-]{0,40})::\\s*(.+)$");
    private static final Set<String> NON_NOTE_EXTENSIONS = Set.of(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".bmp", ".tif", ".tiff",
            ".pdf", ".mp3", ".wav", ".ogg", ".mp4", ".mov", ".webm", ".zip", ".csv", ".tsv");
    private static final Set<String> FRONTMATTER_META_KEYS = Set.of(
            "type", "tags", "tag", "aliases", "alias", "cssclass", "cssclasses", "title", "name");

    private ObsidianVaultGraphExtractor() {
    }

    /**
     * Describes one crawled document row for Obsidian vault graph extraction.
     */
    public record CrawledDocument(String documentId, String documentNodeId, JsonNode row) {
    }

    /**
     * Summary of Obsidian vault graph elements added during one local crawl pass.
     */
    public record ExtractionSummary(int notesExtracted, int canvasesExtracted, int relationsAdded) {
    }

    /**
     * Enriches {@code graph} with deterministic Obsidian note, wikilink, typed frontmatter,
     * Dataview inline-field, and JSON Canvas triples.
     */
    public static ExtractionSummary enrichGraph(
            UnifiedGraph graph,
            Path projectRoot,
            String knowledgeBaseId,
            List<CrawledDocument> documents) {
        if (graph == null || documents == null || documents.isEmpty()) {
            return new ExtractionSummary(0, 0, 0);
        }

        // First pass: load candidate Markdown notes & Canvas files and index aliases/stems so
        // wikilinks resolve cleanly to canonical note IDs regardless of document order.
        List<LoadedNote> notes = new ArrayList<>();
        List<LoadedCanvas> canvases = new ArrayList<>();
        Map<String, String> aliasToCanonicalKey = new LinkedHashMap<>();

        for (CrawledDocument doc : documents) {
            if (doc == null || doc.row() == null) {
                continue;
            }
            String relativePath = firstNonBlank(
                    doc.row().path("relativePath").asText(""),
                    doc.row().path("title").asText(""));
            String sourceValue = doc.row().path("source").asText("");
            String lowerName = firstNonBlank(relativePath, sourceValue).toLowerCase(Locale.ROOT);

            if (ObsidianVaultContentSanitizer.isCanvasFile(lowerName)) {
                String rawJson = readSourceOrMarkdown(projectRoot, doc.row(), true);
                if (rawJson != null && !rawJson.isBlank()) {
                    canvases.add(new LoadedCanvas(doc, relativePath, rawJson));
                }
                continue;
            }

            boolean isMarkdown = lowerName.endsWith(".md") || lowerName.endsWith(".markdown");
            boolean isObsidianConnector = "OBSIDIAN".equalsIgnoreCase(
                    doc.row().path("loaderOutputs").path(0).path("metadata").path("externalSourceType").asText(""));
            if (!isMarkdown && !isObsidianConnector) {
                continue;
            }

            String rawMarkdown = readSourceOrMarkdown(projectRoot, doc.row(), false);
            if (rawMarkdown == null || rawMarkdown.isBlank()) {
                continue;
            }
            ParsedMarkdown parsed = parseMarkdown(rawMarkdown);
            boolean looksObsidian = isObsidianConnector
                    || !parsed.frontmatter().isEmpty()
                    || !parsed.bodyWikilinks().isEmpty()
                    || !parsed.inlineFields().isEmpty()
                    || ObsidianVaultContentSanitizer.isExcalidrawFile(lowerName);
            if (!looksObsidian) {
                continue;
            }

            String stem = noteStem(firstNonBlank(relativePath, doc.row().path("title").asText(""), doc.documentId()));
            String canonicalKey = normalizeKey(stem);
            if (canonicalKey.isEmpty()) {
                continue;
            }
            String displayName = firstNonBlank(
                    scalarFrontmatter(parsed.frontmatter(), "name"),
                    scalarFrontmatter(parsed.frontmatter(), "title"),
                    stem);
            aliasToCanonicalKey.putIfAbsent(canonicalKey, canonicalKey);
            aliasToCanonicalKey.putIfAbsent(normalizeKey(displayName), canonicalKey);
            for (String alias : listFrontmatter(parsed.frontmatter(), "aliases")) {
                String aliasKey = normalizeKey(alias);
                if (!aliasKey.isEmpty()) {
                    aliasToCanonicalKey.putIfAbsent(aliasKey, canonicalKey);
                }
            }
            for (String alias : listFrontmatter(parsed.frontmatter(), "alias")) {
                String aliasKey = normalizeKey(alias);
                if (!aliasKey.isEmpty()) {
                    aliasToCanonicalKey.putIfAbsent(aliasKey, canonicalKey);
                }
            }

            notes.add(new LoadedNote(doc, relativePath, stem, canonicalKey, displayName, parsed));
        }

        if (notes.isEmpty() && canvases.isEmpty()) {
            return new ExtractionSummary(0, 0, 0);
        }

        int relationsAdded = 0;
        Set<String> resolvedNoteKeys = new LinkedHashSet<>();

        // Second pass: emit canonical entities for every crawled Obsidian note.
        for (LoadedNote note : notes) {
            resolvedNoteKeys.add(note.canonicalKey());
            String entityId = noteEntityId(knowledgeBaseId, note.canonicalKey());
            String entityType = normalizeEntityType(scalarFrontmatter(note.parsed().frontmatter(), "type"));

            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("noteKey", note.canonicalKey());
            attributes.put("noteStem", note.stem());
            if (!note.relativePath().isBlank()) {
                attributes.put("relativePath", note.relativePath());
            }
            attributes.put("knowledgeBaseId", knowledgeBaseId);
            attributes.put("provenance", "local-crawl:obsidian-vault");

            for (Map.Entry<String, List<String>> entry : note.parsed().frontmatter().entrySet()) {
                String key = entry.getKey();
                if (FRONTMATTER_META_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                List<String> values = entry.getValue();
                if (values.size() == 1 && !containsWikilink(values.get(0))) {
                    attributes.put("fm_" + sanitizeAttributeKey(key), values.get(0));
                } else if (values.size() > 1 && values.stream().noneMatch(ObsidianVaultGraphExtractor::containsWikilink)) {
                    attributes.put("fm_" + sanitizeAttributeKey(key), List.copyOf(values));
                }
            }
            for (Map.Entry<String, List<String>> entry : note.parsed().inlineFields().entrySet()) {
                List<String> scalarValues = entry.getValue().stream()
                        .filter(value -> !containsWikilink(value))
                        .toList();
                if (scalarValues.size() == 1) {
                    attributes.put("field_" + sanitizeAttributeKey(entry.getKey()), scalarValues.get(0));
                } else if (scalarValues.size() > 1) {
                    attributes.put("field_" + sanitizeAttributeKey(entry.getKey()), scalarValues);
                }
            }

            var builder = GraphEntity.builder(entityId)
                    .type(entityType)
                    .label(note.displayName())
                    .weight(1.0)
                    .confidence(1.0)
                    .tag("obsidian")
                    .attributes(attributes);

            for (String tag : listFrontmatter(note.parsed().frontmatter(), "tags")) {
                String cleanTag = cleanTag(tag);
                if (!cleanTag.isEmpty()) {
                    builder.tag(cleanTag);
                }
            }
            for (String tag : listFrontmatter(note.parsed().frontmatter(), "tag")) {
                String cleanTag = cleanTag(tag);
                if (!cleanTag.isEmpty()) {
                    builder.tag(cleanTag);
                }
            }
            graph.addEntity(builder.build());

            if (addRelation(graph, entityId, note.doc().documentNodeId(), "REPRESENTS_DOCUMENT",
                    Map.of("provenance", "local-crawl:obsidian-vault"))) {
                relationsAdded++;
            }
            if (addRelation(graph, note.doc().documentNodeId(), entityId, "CONTAINS_ENTITY",
                    Map.of("provenance", "local-crawl:obsidian-vault"))) {
                relationsAdded++;
            }
        }

        // Third pass: emit typed frontmatter relations, Dataview inline wikilink relations,
        // and body wikilinks.
        for (LoadedNote note : notes) {
            String sourceEntityId = noteEntityId(knowledgeBaseId, note.canonicalKey());

            // 1. Typed YAML frontmatter links (Obsidian Properties / Relations plugin)
            for (Map.Entry<String, List<String>> entry : note.parsed().frontmatter().entrySet()) {
                String key = entry.getKey();
                if (FRONTMATTER_META_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                String relationType = normalizeRelationType(key, "LINKS_TO");
                for (String value : entry.getValue()) {
                    for (WikilinkRef ref : extractWikilinks(value)) {
                        String targetId = ensureTargetNoteEntity(
                                graph, knowledgeBaseId, ref, aliasToCanonicalKey, resolvedNoteKeys);
                        if (targetId != null && !targetId.equals(sourceEntityId)) {
                            Map<String, Object> relAttrs = new LinkedHashMap<>();
                            relAttrs.put("property", key);
                            relAttrs.put("provenance", "local-crawl:obsidian-frontmatter");
                            if (!ref.alias().isEmpty()) {
                                relAttrs.put("alias", ref.alias());
                            }
                            if (addRelation(graph, sourceEntityId, targetId, relationType, relAttrs)) {
                                relationsAdded++;
                            }
                        }
                    }
                }
            }

            // 2. Dataview inline field links ([employer:: [[Dockmasters Guild]]] or allies:: [[Tobin]])
            for (Map.Entry<String, List<String>> entry : note.parsed().inlineFields().entrySet()) {
                String relationType = normalizeRelationType(entry.getKey(), "LINKS_TO");
                for (String value : entry.getValue()) {
                    for (WikilinkRef ref : extractWikilinks(value)) {
                        String targetId = ensureTargetNoteEntity(
                                graph, knowledgeBaseId, ref, aliasToCanonicalKey, resolvedNoteKeys);
                        if (targetId != null && !targetId.equals(sourceEntityId)) {
                            Map<String, Object> relAttrs = new LinkedHashMap<>();
                            relAttrs.put("inlineField", entry.getKey());
                            relAttrs.put("provenance", "local-crawl:obsidian-dataview-inline");
                            if (addRelation(graph, sourceEntityId, targetId, relationType, relAttrs)) {
                                relationsAdded++;
                            }
                        }
                    }
                }
            }

            // 3. Body [[Wikilinks]]
            for (WikilinkRef ref : note.parsed().bodyWikilinks()) {
                String targetId = ensureTargetNoteEntity(
                        graph, knowledgeBaseId, ref, aliasToCanonicalKey, resolvedNoteKeys);
                if (targetId != null && !targetId.equals(sourceEntityId)) {
                    String relationType = ref.embedded() ? "EMBEDS" : "LINKS_TO";
                    Map<String, Object> relAttrs = new LinkedHashMap<>();
                    relAttrs.put("provenance", "local-crawl:obsidian-wikilink");
                    if (!ref.alias().isEmpty()) {
                        relAttrs.put("alias", ref.alias());
                    }
                    if (!ref.subpath().isEmpty()) {
                        relAttrs.put("subpath", ref.subpath());
                    }
                    if (addRelation(graph, sourceEntityId, targetId, relationType, relAttrs)) {
                        relationsAdded++;
                    }
                }
            }
        }

        // Fourth pass: emit JSON Canvas (.canvas) nodes and labeled edges.
        int canvasesExtracted = 0;
        for (LoadedCanvas canvas : canvases) {
            int added = extractCanvas(graph, knowledgeBaseId, canvas, aliasToCanonicalKey, resolvedNoteKeys);
            if (added >= 0) {
                canvasesExtracted++;
                relationsAdded += added;
            }
        }

        return new ExtractionSummary(notes.size(), canvasesExtracted, relationsAdded);
    }

    private static int extractCanvas(
            UnifiedGraph graph,
            String knowledgeBaseId,
            LoadedCanvas canvas,
            Map<String, String> aliasToCanonicalKey,
            Set<String> resolvedNoteKeys) {
        try {
            JsonNode root = JSON.readTree(canvas.rawJson());
            if (!root.isObject() || (!root.has("nodes") && !root.has("edges"))) {
                return -1;
            }
            int relationsAdded = 0;
            String canvasStem = noteStem(firstNonBlank(canvas.relativePath(), canvas.doc().documentId()));
            String canvasId = "obsidian-canvas:" + stableId(knowledgeBaseId + "\n" + normalizeKey(canvasStem));

            Map<String, Object> canvasAttrs = new LinkedHashMap<>();
            canvasAttrs.put("relativePath", canvas.relativePath());
            canvasAttrs.put("knowledgeBaseId", knowledgeBaseId);
            canvasAttrs.put("provenance", "local-crawl:obsidian-canvas");

            graph.addEntity(GraphEntity.builder(canvasId)
                    .type("CANVAS")
                    .label(canvasStem)
                    .weight(1.0)
                    .confidence(1.0)
                    .tag("obsidian")
                    .tag("canvas")
                    .attributes(canvasAttrs)
                    .build());

            if (addRelation(graph, canvasId, canvas.doc().documentNodeId(), "REPRESENTS_DOCUMENT",
                    Map.of("provenance", "local-crawl:obsidian-canvas"))) {
                relationsAdded++;
            }

            Map<String, String> canvasNodeEntityIds = new LinkedHashMap<>();
            JsonNode nodes = root.path("nodes");
            if (nodes.isArray()) {
                for (JsonNode node : nodes) {
                    String rawNodeId = node.path("id").asText("").trim();
                    if (rawNodeId.isEmpty()) {
                        continue;
                    }
                    String nodeType = node.path("type").asText("text").trim().toLowerCase(Locale.ROOT);
                    String targetEntityId;
                    if ("file".equals(nodeType)) {
                        String filePath = node.path("file").asText("").trim();
                        if (filePath.isEmpty() || isNonNoteTarget(filePath)) {
                            continue;
                        }
                        String stem = noteStem(filePath);
                        WikilinkRef ref = new WikilinkRef(stem, "", node.path("subpath").asText(""), false);
                        targetEntityId = ensureTargetNoteEntity(
                                graph, knowledgeBaseId, ref, aliasToCanonicalKey, resolvedNoteKeys);
                    } else {
                        String label;
                        String entityType;
                        Map<String, Object> nodeAttrs = new LinkedHashMap<>();
                        nodeAttrs.put("canvas", canvasStem);
                        nodeAttrs.put("canvasNodeId", rawNodeId);
                        nodeAttrs.put("canvasNodeType", nodeType);
                        nodeAttrs.put("provenance", "local-crawl:obsidian-canvas");
                        if ("group".equals(nodeType)) {
                            label = firstNonBlank(node.path("label").asText(""), rawNodeId);
                            entityType = "CANVAS_GROUP";
                        } else if ("link".equals(nodeType)) {
                            String url = node.path("url").asText("").trim();
                            label = firstNonBlank(url, rawNodeId);
                            entityType = "CANVAS_LINK";
                            if (!url.isEmpty()) {
                                nodeAttrs.put("url", url);
                            }
                        } else {
                            String text = node.path("text").asText("").trim();
                            label = abbreviateLine(text, rawNodeId);
                            entityType = "CANVAS_NODE";
                            if (!text.isEmpty()) {
                                nodeAttrs.put("text", text);
                            }
                        }
                        targetEntityId = "obsidian-canvas-node:"
                                + stableId(knowledgeBaseId + "\n" + canvasStem + "\n" + rawNodeId);
                        graph.addEntity(GraphEntity.builder(targetEntityId)
                                .type(entityType)
                                .label(label)
                                .weight(1.0)
                                .confidence(1.0)
                                .tag("obsidian")
                                .tag("canvas")
                                .attributes(nodeAttrs)
                                .build());
                    }

                    if (targetEntityId != null) {
                        canvasNodeEntityIds.put(rawNodeId, targetEntityId);
                        if (addRelation(graph, canvasId, targetEntityId, "CONTAINS_NODE",
                                Map.of("canvasNodeId", rawNodeId, "provenance", "local-crawl:obsidian-canvas"))) {
                            relationsAdded++;
                        }
                    }
                }
            }

            JsonNode edges = root.path("edges");
            if (edges.isArray()) {
                for (JsonNode edge : edges) {
                    String fromRaw = edge.path("fromNode").asText("").trim();
                    String toRaw = edge.path("toNode").asText("").trim();
                    String fromEntityId = canvasNodeEntityIds.get(fromRaw);
                    String toEntityId = canvasNodeEntityIds.get(toRaw);
                    if (fromEntityId == null || toEntityId == null || fromEntityId.equals(toEntityId)) {
                        continue;
                    }
                    String rawLabel = edge.path("label").asText("").trim();
                    String relType = normalizeRelationType(rawLabel, "CANVAS_LINK");
                    Map<String, Object> edgeAttrs = new LinkedHashMap<>();
                    edgeAttrs.put("canvas", canvasStem);
                    edgeAttrs.put("provenance", "local-crawl:obsidian-canvas");
                    if (!rawLabel.isEmpty()) {
                        edgeAttrs.put("label", rawLabel);
                    }
                    if (addRelation(graph, fromEntityId, toEntityId, relType, edgeAttrs)) {
                        relationsAdded++;
                    }
                }
            }
            return relationsAdded;
        } catch (Exception ignored) {
            return -1;
        }
    }

    private static String ensureTargetNoteEntity(
            UnifiedGraph graph,
            String knowledgeBaseId,
            WikilinkRef ref,
            Map<String, String> aliasToCanonicalKey,
            Set<String> resolvedNoteKeys) {
        if (ref == null || ref.target().isBlank() || isNonNoteTarget(ref.target())) {
            return null;
        }
        String stem = noteStem(ref.target());
        String lookupKey = normalizeKey(stem);
        if (lookupKey.isEmpty()) {
            return null;
        }
        String canonicalKey = aliasToCanonicalKey.getOrDefault(lookupKey, lookupKey);
        String entityId = noteEntityId(knowledgeBaseId, canonicalKey);
        if (!resolvedNoteKeys.contains(canonicalKey) && graph.entity(entityId).isEmpty()) {
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("noteKey", canonicalKey);
            attrs.put("unresolved", true);
            attrs.put("knowledgeBaseId", knowledgeBaseId);
            attrs.put("provenance", "local-crawl:obsidian-wikilink-target");
            graph.addEntity(GraphEntity.builder(entityId)
                    .type("OBSIDIAN_NOTE")
                    .label(stem)
                    .weight(0.75)
                    .confidence(0.85)
                    .tag("obsidian")
                    .attributes(attrs)
                    .build());
        }
        return entityId;
    }

    static ParsedMarkdown parseMarkdown(String raw) {
        String normalized = raw == null ? "" : raw.replace("\r\n", "\n");
        String[] lines = normalized.split("\n", -1);

        Map<String, List<String>> frontmatter = new LinkedHashMap<>();
        int bodyStartLine = 0;

        // Skip leading HTML comments (such as kompile-source-type/metadata headers).
        int probe = 0;
        while (probe < lines.length && (lines[probe].isBlank()
                || (lines[probe].trim().startsWith("<!--") && lines[probe].trim().endsWith("-->")))) {
            probe++;
        }

        // Parse YAML frontmatter block if present.
        if (probe < lines.length && lines[probe].trim().equals("---")) {
            int endIdx = -1;
            for (int i = probe + 1; i < lines.length; i++) {
                String trimmed = lines[i].trim();
                if (trimmed.equals("---") || trimmed.equals("...")) {
                    endIdx = i;
                    break;
                }
            }
            if (endIdx > probe) {
                parseFrontmatterLines(lines, probe + 1, endIdx, frontmatter);
                bodyStartLine = endIdx + 1;
            }
        }

        // Scan body outside fenced code blocks and %% ... %% Obsidian comments.
        StringBuilder scannableBody = new StringBuilder();
        boolean inFence = false;
        boolean inComment = false;
        for (int i = bodyStartLine; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence) {
                continue;
            }
            if (trimmed.equals("%%")) {
                inComment = !inComment;
                continue;
            }
            if (inComment) {
                continue;
            }
            scannableBody.append(line).append('\n');
        }
        String bodyText = scannableBody.toString();

        // Extract Dataview inline fields ([key:: value] and standalone key:: value lines).
        Map<String, List<String>> inlineFields = new LinkedHashMap<>();
        Matcher bracketMatcher = BRACKET_INLINE_FIELD.matcher(bodyText);
        while (bracketMatcher.find()) {
            String key = bracketMatcher.group(1).trim();
            String val = bracketMatcher.group(2).trim();
            if (!key.isEmpty() && !val.isEmpty()) {
                inlineFields.computeIfAbsent(key, ignored -> new ArrayList<>()).add(val);
            }
        }
        Matcher lineMatcher = LINE_INLINE_FIELD.matcher(bodyText);
        while (lineMatcher.find()) {
            String key = lineMatcher.group(1).trim();
            String val = lineMatcher.group(2).trim();
            if (!key.isEmpty() && !val.isEmpty()) {
                List<String> existing = inlineFields.computeIfAbsent(key, ignored -> new ArrayList<>());
                if (!existing.contains(val)) {
                    existing.add(val);
                }
            }
        }

        // Extract body wikilinks.
        List<WikilinkRef> bodyWikilinks = extractWikilinks(bodyText);
        return new ParsedMarkdown(frontmatter, inlineFields, bodyWikilinks);
    }

    private static void parseFrontmatterLines(
            String[] lines, int start, int end, Map<String, List<String>> out) {
        String currentKey = null;
        for (int i = start; i < end; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("- ") && currentKey != null) {
                String item = unquote(trimmed.substring(2).trim());
                if (!item.isEmpty()) {
                    out.computeIfAbsent(currentKey, ignored -> new ArrayList<>()).add(item);
                }
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0 || Character.isWhitespace(line.charAt(0))) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (key.isEmpty()) {
                continue;
            }
            currentKey = key;
            if (value.isEmpty()) {
                out.computeIfAbsent(key, ignored -> new ArrayList<>());
            } else if (value.startsWith("[") && value.endsWith("]")) {
                String inner = value.substring(1, value.length() - 1).trim();
                List<String> list = out.computeIfAbsent(key, ignored -> new ArrayList<>());
                if (!inner.isEmpty()) {
                    for (String part : splitInlineYamlList(inner)) {
                        String cleaned = unquote(part.trim());
                        if (!cleaned.isEmpty()) {
                            list.add(cleaned);
                        }
                    }
                }
            } else {
                String cleaned = unquote(value);
                if (!cleaned.isEmpty()) {
                    out.computeIfAbsent(key, ignored -> new ArrayList<>()).add(cleaned);
                }
            }
        }
    }

    private static List<String> splitInlineYamlList(String inner) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        int bracketDepth = 0;
        for (int i = 0; i < inner.length(); i++) {
            char ch = inner.charAt(i);
            if (ch == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (ch == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (!inSingle && !inDouble) {
                if (ch == '[') {
                    bracketDepth++;
                } else if (ch == ']' && bracketDepth > 0) {
                    bracketDepth--;
                } else if (ch == ',' && bracketDepth == 0) {
                    parts.add(current.toString());
                    current.setLength(0);
                    continue;
                }
            }
            current.append(ch);
        }
        if (current.length() > 0) {
            parts.add(current.toString());
        }
        return parts;
    }

    static List<WikilinkRef> extractWikilinks(String text) {
        if (text == null || !text.contains("[[")) {
            return List.of();
        }
        List<WikilinkRef> refs = new ArrayList<>();
        Matcher matcher = WIKILINK.matcher(text);
        while (matcher.find()) {
            boolean embedded = "!".equals(matcher.group(1));
            String rawTarget = matcher.group(2).trim();
            if (rawTarget.isEmpty()) {
                continue;
            }
            String alias = "";
            int pipe = rawTarget.indexOf('|');
            if (pipe >= 0) {
                alias = rawTarget.substring(pipe + 1).trim();
                rawTarget = rawTarget.substring(0, pipe).trim();
            }
            String subpath = "";
            int hash = rawTarget.indexOf('#');
            if (hash >= 0) {
                subpath = rawTarget.substring(hash).trim();
                rawTarget = rawTarget.substring(0, hash).trim();
            }
            if (rawTarget.isEmpty() || isNonNoteTarget(rawTarget)) {
                continue;
            }
            refs.add(new WikilinkRef(rawTarget, alias, subpath, embedded));
        }
        return refs;
    }

    private static String readSourceOrMarkdown(Path projectRoot, JsonNode row, boolean preferOriginalSource) {
        String sourceValue = row.path("source").asText("").trim();
        String markdownValue = row.path("markdownPath").asText("").trim();
        List<String> candidates = preferOriginalSource
                ? List.of(sourceValue, markdownValue)
                : List.of(sourceValue, markdownValue);
        for (String candidate : candidates) {
            if (candidate.isBlank()) {
                continue;
            }
            try {
                Path path = Path.of(candidate);
                if (!path.isAbsolute() && projectRoot != null) {
                    path = projectRoot.resolve(path);
                }
                path = path.normalize();
                if (Files.isRegularFile(path)) {
                    String content = Files.readString(path, StandardCharsets.UTF_8);
                    // Strip Kompile's crawl header ("# Title\n\n- Source: ...\n\n") if reading
                    // a generated markdown artifact rather than the original source file.
                    if (!candidate.equals(sourceValue)) {
                        content = stripCrawlMarkdownHeader(content);
                    }
                    return content;
                }
            } catch (IOException | RuntimeException ignored) {
                // Fall back to next candidate path.
            }
        }
        return null;
    }

    private static String stripCrawlMarkdownHeader(String content) {
        if (content == null || !content.startsWith("# ")) {
            return content;
        }
        int marker = content.indexOf("\n- Loader:");
        if (marker < 0 || marker > 600) {
            return content;
        }
        int blankAfterHeader = content.indexOf("\n\n", marker);
        return blankAfterHeader >= 0 ? content.substring(blankAfterHeader + 2) : content;
    }

    private static boolean addRelation(
            UnifiedGraph graph,
            String source,
            String target,
            String type,
            Map<String, Object> attributes) {
        String id = "relation:" + stableId(source + "\n" + type + "\n" + target);
        if (graph.relation(id).isPresent()) {
            return false;
        }
        graph.addRelation(GraphRelation.builder(id, source, target)
                .type(type)
                .weight(1.0)
                .confidence(1.0)
                .directed(true)
                .attributes(attributes)
                .build());
        return true;
    }

    private static String noteEntityId(String knowledgeBaseId, String canonicalKey) {
        return "obsidian-note:" + stableId(knowledgeBaseId + "\n" + canonicalKey);
    }

    private static boolean containsWikilink(String value) {
        return value != null && value.contains("[[") && value.contains("]]");
    }

    private static boolean isNonNoteTarget(String target) {
        String lower = target.toLowerCase(Locale.ROOT).trim();
        for (String ext : NON_NOTE_EXTENSIONS) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    private static String noteStem(String rawPathOrName) {
        if (rawPathOrName == null) {
            return "";
        }
        String normalized = rawPathOrName.replace('\\', '/').trim();
        int slash = normalized.lastIndexOf('/');
        String base = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        String lower = base.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".excalidraw.md")) {
            return base.substring(0, base.length() - ".excalidraw.md".length()).trim();
        }
        if (lower.endsWith(".markdown")) {
            return base.substring(0, base.length() - ".markdown".length()).trim();
        }
        if (lower.endsWith(".md")) {
            return base.substring(0, base.length() - ".md".length()).trim();
        }
        if (lower.endsWith(".canvas")) {
            return base.substring(0, base.length() - ".canvas".length()).trim();
        }
        return base.trim();
    }

    private static String normalizeKey(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static String normalizeEntityType(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return "OBSIDIAN_NOTE";
        }
        String cleaned = rawType.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        return cleaned.isEmpty() ? "OBSIDIAN_NOTE" : cleaned;
    }

    private static String normalizeRelationType(String rawLabel, String fallback) {
        if (rawLabel == null || rawLabel.isBlank()) {
            return fallback;
        }
        String cleaned = rawLabel.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private static String sanitizeAttributeKey(String rawKey) {
        return rawKey.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
    }

    private static String cleanTag(String rawTag) {
        if (rawTag == null) {
            return "";
        }
        return rawTag.trim().replaceFirst("^#+", "");
    }

    private static String scalarFrontmatter(Map<String, List<String>> frontmatter, String key) {
        for (Map.Entry<String, List<String>> entry : frontmatter.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key) && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return "";
    }

    private static List<String> listFrontmatter(Map<String, List<String>> frontmatter, String key) {
        for (Map.Entry<String, List<String>> entry : frontmatter.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return List.of();
    }

    private static String unquote(String value) {
        if (value == null || value.length() < 2) {
            return value == null ? "" : value;
        }
        if ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    private static String abbreviateLine(String text, String fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        for (String line : text.replace("\r\n", "\n").split("\n")) {
            String trimmed = line.trim().replaceFirst("^#+\\s*", "");
            if (!trimmed.isEmpty()) {
                return trimmed.length() > 96 ? trimmed.substring(0, 93) + "..." : trimmed;
            }
        }
        return fallback;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static String stableId(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", bytes[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    record WikilinkRef(String target, String alias, String subpath, boolean embedded) {
    }

    record ParsedMarkdown(
            Map<String, List<String>> frontmatter,
            Map<String, List<String>> inlineFields,
            List<WikilinkRef> bodyWikilinks) {
    }

    private record LoadedNote(
            CrawledDocument doc,
            String relativePath,
            String stem,
            String canonicalKey,
            String displayName,
            ParsedMarkdown parsed) {
    }

    private record LoadedCanvas(
            CrawledDocument doc,
            String relativePath,
            String rawJson) {
    }
}
