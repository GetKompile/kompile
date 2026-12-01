/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.graph.reasoning.community;

import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.model.ReasoningGraph;
import ai.kompile.graph.reasoning.unified.MiniJson;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Pure-Java Louvain / Label-Propagation community detection and deterministic summarization
 * for portable {@link UnifiedGraph} / {@link ReasoningGraph} archives.
 *
 * <p>Follows the GraphRAG global sensemaking pattern (Edge et al., arXiv:2404.16130) using the
 * library's own {@link LouvainDetector} (Blondel et al., 2008) so global graph queries can rank
 * and summarize thematic communities without requiring a remote server or LLM pass.</p>
 */
public final class GraphCommunitySummary {

    public static final String ARTIFACT = "reasoning/communities.v1.json";
    public static final String CONTRACT = "kompile-graph-communities";
    public static final int VERSION = 1;
    private static final long DEFAULT_SEED = 42L;

    private GraphCommunitySummary() { }

    public record CommunityEntry(
            int communityId,
            int memberCount,
            int internalRelationCount,
            List<String> topEntityIds,
            List<String> topEntityLabels,
            Map<String, Integer> topEntityTypes,
            Map<String, Integer> topRelationTypes,
            String summary) {
    }

    public record Report(
            String algorithm,
            double modularity,
            int communityCount,
            int entityCount,
            List<CommunityEntry> communities,
            Map<String, Integer> entityToCommunity) {
    }

    /** Run Louvain (or Label Propagation) and summarize each community deterministically. */
    public static Report analyze(ReasoningGraph graph, String algorithm, double resolution) {
        Objects.requireNonNull(graph, "graph");
        if (graph.isEmpty()) {
            return new Report("LOUVAIN", 0.0, 0, 0, List.of(), Map.of());
        }
        String normalized = algorithm == null || algorithm.isBlank()
                ? "LOUVAIN" : algorithm.trim().toUpperCase(Locale.ROOT);
        double gamma = Double.isFinite(resolution) && resolution > 0.0 ? resolution : LouvainDetector.DEFAULT_RESOLUTION;

        CommunityDetector detector = "LABEL_PROPAGATION".equals(normalized) || "LPA".equals(normalized)
                ? new LabelPropagationDetector()
                : new LouvainDetector(gamma, LouvainDetector.DEFAULT_MAX_ITERATIONS, true);
        String effectiveAlgorithm = detector instanceof LabelPropagationDetector ? "LABEL_PROPAGATION" : "LOUVAIN";

        CommunityAssignment assignment = detector.detect(graph, DEFAULT_SEED);
        Map<Integer, List<GraphEntity>> grouped = new LinkedHashMap<>();
        for (GraphEntity entity : graph.entities()) {
            int cid = assignment.communityOf(entity.id());
            if (cid >= 0) {
                grouped.computeIfAbsent(cid, ignored -> new ArrayList<>()).add(entity);
            }
        }

        // Precompute degrees for ranking representative entities
        Map<String, Integer> degree = new HashMap<>(graph.entityCount() * 2);
        Map<Integer, Map<String, Integer>> relTypesByCommunity = new HashMap<>();
        Map<Integer, Integer> internalEdgesByCommunity = new HashMap<>();
        for (GraphRelation relation : graph.relations()) {
            degree.merge(relation.sourceId(), 1, Integer::sum);
            degree.merge(relation.targetId(), 1, Integer::sum);
            int srcC = assignment.communityOf(relation.sourceId());
            int tgtC = assignment.communityOf(relation.targetId());
            if (srcC >= 0 && srcC == tgtC) {
                internalEdgesByCommunity.merge(srcC, 1, Integer::sum);
                relTypesByCommunity.computeIfAbsent(srcC, ignored -> new HashMap<>())
                        .merge(relation.type(), 1, Integer::sum);
            }
        }

        List<CommunityEntry> entries = new ArrayList<>(grouped.size());
        for (Map.Entry<Integer, List<GraphEntity>> group : grouped.entrySet()) {
            int cid = group.getKey();
            List<GraphEntity> members = group.getValue();
            members.sort(Comparator
                    .comparingInt((GraphEntity e) -> degree.getOrDefault(e.id(), 0)).reversed()
                    .thenComparing(Comparator.comparingDouble(GraphEntity::confidence).reversed())
                    .thenComparing(GraphEntity::id));

            List<String> topIds = members.stream().limit(8).map(GraphEntity::id).toList();
            List<String> topLabels = members.stream().limit(8)
                    .map(e -> e.label() != null && !e.label().isBlank() ? e.label() : e.id())
                    .toList();

            Map<String, Integer> typeCounts = new HashMap<>();
            for (GraphEntity e : members) {
                String t = e.type() == null || e.type().isBlank() ? "ENTITY" : e.type();
                typeCounts.merge(t, 1, Integer::sum);
            }
            Map<String, Integer> topTypes = topEntries(typeCounts, 5);
            Map<String, Integer> topRels = topEntries(relTypesByCommunity.getOrDefault(cid, Map.of()), 5);
            int internalEdges = internalEdgesByCommunity.getOrDefault(cid, 0);

            String summary = buildSummary(cid, members.size(), internalEdges, topLabels, topTypes, topRels);
            entries.add(new CommunityEntry(
                    cid, members.size(), internalEdges, topIds, topLabels, topTypes, topRels, summary));
        }

        entries.sort(Comparator.comparingInt(CommunityEntry::memberCount).reversed()
                .thenComparingInt(CommunityEntry::internalRelationCount).reversed()
                .thenComparingInt(CommunityEntry::communityId));

        return new Report(
                effectiveAlgorithm,
                assignment.modularity(),
                entries.size(),
                graph.entityCount(),
                List.copyOf(entries),
                assignment.assignments());
    }

    /** Compute communities and persist the JSON summary artifact into {@code graph}. */
    public static Report computeAndAttach(UnifiedGraph graph) {
        Report report = analyze(graph, "LOUVAIN", LouvainDetector.DEFAULT_RESOLUTION);
        graph.putArtifactText(ARTIFACT, toJson(report));
        graph.meta("communities.algorithm", report.algorithm())
                .meta("communities.count", report.communityCount())
                .meta("communities.modularity", report.modularity());
        return report;
    }

    /** Serialize a report to deterministic JSON via {@link MiniJson}. */
    public static String toJson(Report report) {
        Objects.requireNonNull(report, "report");
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("contract", CONTRACT);
        root.put("version", VERSION);
        root.put("algorithm", report.algorithm());
        root.put("modularity", report.modularity());
        root.put("communityCount", report.communityCount());
        root.put("entityCount", report.entityCount());
        List<Object> list = new ArrayList<>(report.communities().size());
        for (CommunityEntry entry : report.communities()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("communityId", entry.communityId());
            item.put("memberCount", entry.memberCount());
            item.put("internalRelationCount", entry.internalRelationCount());
            item.put("topEntityIds", entry.topEntityIds());
            item.put("topEntityLabels", entry.topEntityLabels());
            item.put("topEntityTypes", entry.topEntityTypes());
            item.put("topRelationTypes", entry.topRelationTypes());
            item.put("summary", entry.summary());
            list.add(item);
        }
        root.put("communities", list);
        return MiniJson.write(root);
    }

    /** Rank communities against query terms for GraphRAG-style global retrieval. */
    public static List<CommunityEntry> matchQuery(Report report, String queryText, int limit) {
        if (report == null || report.communities().isEmpty()) {
            return List.of();
        }
        int cap = Math.max(1, Math.min(50, limit));
        if (queryText == null || queryText.isBlank()) {
            return report.communities().stream().limit(cap).toList();
        }
        Set<String> terms = List.of(queryText.toLowerCase(Locale.ROOT).split("[^a-z0-9_]+")).stream()
                .filter(t -> t.length() >= 2)
                .collect(Collectors.toSet());
        if (terms.isEmpty()) {
            return report.communities().stream().limit(cap).toList();
        }
        List<Map.Entry<CommunityEntry, Double>> scored = new ArrayList<>();
        for (CommunityEntry entry : report.communities()) {
            String haystack = (entry.summary() + " " + String.join(" ", entry.topEntityLabels())
                    + " " + String.join(" ", entry.topEntityIds())
                    + " " + String.join(" ", entry.topRelationTypes().keySet())).toLowerCase(Locale.ROOT);
            long hits = terms.stream().filter(haystack::contains).count();
            double score = (double) hits / terms.size();
            if (hits > 0) {
                scored.add(Map.entry(entry, score + Math.log1p(entry.memberCount()) * 0.02));
            }
        }
        if (scored.isEmpty()) {
            return report.communities().stream().limit(cap).toList();
        }
        scored.sort(Comparator.comparingDouble((Map.Entry<CommunityEntry, Double> e) -> e.getValue()).reversed()
                .thenComparingInt(e -> e.getKey().communityId()));
        return scored.stream().limit(cap).map(Map.Entry::getKey).toList();
    }

    private static Map<String, Integer> topEntries(Map<String, Integer> counts, int limit) {
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                        .thenComparing(Map.Entry::getKey))
                .limit(limit)
                .collect(Collectors.toMap(
                        Map.Entry::getKey, Map.Entry::getValue,
                        (a, b) -> a, LinkedHashMap::new));
    }

    private static String buildSummary(
            int cid,
            int memberCount,
            int internalEdges,
            List<String> topLabels,
            Map<String, Integer> topTypes,
            Map<String, Integer> topRels) {
        String types = topTypes.entrySet().stream()
                .map(e -> e.getKey() + "(" + e.getValue() + ")")
                .collect(Collectors.joining(", "));
        String hubs = topLabels.stream().limit(5).collect(Collectors.joining(", "));
        String rels = topRels.isEmpty()
                ? "no internal relations"
                : "relations: " + topRels.entrySet().stream()
                        .map(e -> e.getKey() + "(" + e.getValue() + ")")
                        .collect(Collectors.joining(", "));
        return "Community " + cid + " (" + memberCount + " entities, " + internalEdges
                + " internal links; types: " + types + "; key entities: " + hubs + "; " + rels + ")";
    }
}
