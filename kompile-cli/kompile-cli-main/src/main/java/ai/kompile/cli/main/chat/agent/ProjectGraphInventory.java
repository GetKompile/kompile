/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Lightweight, slim-harness-safe discovery of project-local {@code .kgraph} archives.
 *
 * <p>Reads only {@code manifest.json} via {@link ZipFile} and Jackson so it has zero dependency on
 * {@code kompile-graph-reasoning} and keeps {@code kompile-cli-harness} strictly model-free.</p>
 */
public final class ProjectGraphInventory {

    private static final int MAX_GRAPHS = 12;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ProjectGraphInventory() { }

    public record GraphEntry(
            String knowledgeBase,
            long entityCount,
            long relationCount,
            boolean hasPrimaryEmbeddings,
            boolean hasKge,
            boolean hasLearnedReasoning,
            boolean reasoningStale,
            int communityCount) {
    }

    /** Discover populated {@code data/crawls/<kb>/graph.kgraph} manifests under {@code workingDirectory}. */
    public static List<GraphEntry> discover(Path workingDirectory) {
        if (workingDirectory == null) {
            return List.of();
        }
        Path crawlsDir = workingDirectory.toAbsolutePath().normalize().resolve("data/crawls");
        if (!Files.isDirectory(crawlsDir)) {
            return List.of();
        }
        List<Path> kbDirs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(crawlsDir)) {
            stream.filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .limit(MAX_GRAPHS)
                    .forEach(kbDirs::add);
        } catch (Exception ignored) {
            return List.of();
        }
        List<GraphEntry> entries = new ArrayList<>();
        for (Path dir : kbDirs) {
            Path graphFile = dir.resolve("graph.kgraph");
            if (!Files.isRegularFile(graphFile)) {
                continue;
            }
            GraphEntry entry = readManifest(dir.getFileName().toString(), graphFile);
            if (entry != null && (entry.entityCount() > 0 || entry.relationCount() > 0)) {
                entries.add(entry);
            }
        }
        return List.copyOf(entries);
    }

    /** Render a compact prompt section when at least one populated project graph exists, else "". */
    public static String renderSummary(Path workingDirectory) {
        List<GraphEntry> entries = discover(workingDirectory);
        if (entries.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("# Project Knowledge Graphs\n");
        sb.append("Populated local knowledge graph(s) detected in this workspace. ")
                .append("Activate `graph_query` (and `graph_analysis`/`graph_write` as needed) to use ")
                .append("`graph_reasoning_query` (OVERVIEW, SCHEMA, SUBGRAPH, COMMUNITIES, VERIFY), ")
                .append("`ask_graph_claim`, `graph_search`, and `knowledge_graph`.\n");
        for (GraphEntry entry : entries) {
            sb.append("- `").append(entry.knowledgeBase()).append("`: ")
                    .append(entry.entityCount()).append(" entities, ")
                    .append(entry.relationCount()).append(" relations");
            List<String> tags = new ArrayList<>();
            if (entry.hasPrimaryEmbeddings()) tags.add("embeddings");
            if (entry.hasKge()) tags.add("KGE");
            if (entry.hasLearnedReasoning()) {
                tags.add(entry.reasoningStale() ? "PSL/MEBN(stale)" : "PSL/MEBN");
            }
            if (entry.communityCount() > 0) tags.add(entry.communityCount() + " communities");
            if (!tags.isEmpty()) {
                sb.append(" [").append(String.join(", ", tags)).append("]");
            }
            sb.append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private static GraphEntry readManifest(String kbName, Path graphFile) {
        try (ZipFile zip = new ZipFile(graphFile.toFile())) {
            ZipEntry manifestEntry = zip.getEntry("manifest.json");
            if (manifestEntry == null) {
                return null;
            }
            try (InputStream in = zip.getInputStream(manifestEntry)) {
                JsonNode root = MAPPER.readTree(in);
                JsonNode counts = root.path("counts");
                long entities = counts.path("entities").asLong(root.path("entityCount").asLong(0));
                long relations = counts.path("relations").asLong(root.path("relationCount").asLong(0));
                JsonNode meta = root.path("meta");
                boolean stale = meta.path("learning.reasoningStale").asBoolean(false);
                boolean hasReasoning = "COMPLETED".equalsIgnoreCase(meta.path("reasoningLearning.status").asText(""))
                        || meta.path("reasoningLearning.folPsl").asBoolean(false)
                        || meta.path("reasoningLearning.mebn").asBoolean(false);
                int communities = meta.path("communities.count").asInt(0);
                boolean hasEmbeddings = false;
                boolean hasKge = false;
                JsonNode vectorLayers = root.path("vectorLayers");
                if (vectorLayers.isArray()) {
                    for (JsonNode layer : vectorLayers) {
                        String name = layer.path("name").asText("");
                        if ("embedding".equals(name) && layer.path("rowCount").asLong(1) > 0) {
                            hasEmbeddings = true;
                        } else if ("kge".equals(name) && layer.path("rowCount").asLong(1) > 0) {
                            hasKge = true;
                        }
                    }
                } else if (vectorLayers.isObject()) {
                    hasEmbeddings = vectorLayers.has("embedding");
                    hasKge = vectorLayers.has("kge");
                }
                return new GraphEntry(kbName, entities, relations, hasEmbeddings, hasKge,
                        hasReasoning, stale, communities);
            }
        } catch (Exception ignored) {
            return null;
        }
    }
}
