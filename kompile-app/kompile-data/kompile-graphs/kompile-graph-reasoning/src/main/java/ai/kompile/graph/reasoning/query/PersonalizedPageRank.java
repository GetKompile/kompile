/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.graph.reasoning.query;

import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.model.ReasoningGraph;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic weighted Personalized PageRank (PPR) over any {@link ReasoningGraph}.
 *
 * <p>Inspired by HippoRAG / HippoRAG 2 (Gutiérrez et al., NeurIPS 2024 / ICML 2025), PPR diffuses
 * relevance from seed entities (and/or passage nodes) across undirected relation strength, surfacing
 * multi-hop associative evidence in a single deterministic pass without external dependencies.</p>
 */
public final class PersonalizedPageRank {

    public static final double DEFAULT_DAMPING = 0.85;
    public static final int DEFAULT_MAX_ITERATIONS = 30;
    public static final double DEFAULT_TOLERANCE = 1.0e-6;

    private PersonalizedPageRank() { }

    /**
     * Compute Personalized PageRank scores over {@code graph} seeded by {@code seedWeights}.
     *
     * @param graph       source reasoning graph
     * @param seedWeights entityId -> non-negative seed weight (normalized internally)
     * @return map of entityId -> PPR score, sorted descending by score
     */
    public static Map<String, Double> compute(ReasoningGraph graph, Map<String, Double> seedWeights) {
        return compute(graph, seedWeights, DEFAULT_DAMPING, DEFAULT_MAX_ITERATIONS, DEFAULT_TOLERANCE);
    }

    /**
     * Compute Personalized PageRank scores with explicit damping, iteration cap, and tolerance.
     */
    public static Map<String, Double> compute(
            ReasoningGraph graph,
            Map<String, Double> seedWeights,
            double damping,
            int maxIterations,
            double tolerance) {
        Objects.requireNonNull(graph, "graph");
        if (graph.isEmpty() || seedWeights == null || seedWeights.isEmpty()) {
            return Map.of();
        }
        double alpha = Math.max(0.05, Math.min(0.99, damping));
        int iterations = Math.max(1, Math.min(200, maxIterations));
        double tol = Math.max(1.0e-12, tolerance);

        List<String> nodeIds = new ArrayList<>(graph.entityCount());
        Map<String, Integer> indexOf = new HashMap<>(graph.entityCount() * 2);
        for (GraphEntity entity : graph.entities()) {
            indexOf.put(entity.id(), nodeIds.size());
            nodeIds.add(entity.id());
        }
        int n = nodeIds.size();
        if (n == 0) {
            return Map.of();
        }

        double[] personalization = new double[n];
        double seedSum = 0.0;
        for (Map.Entry<String, Double> entry : seedWeights.entrySet()) {
            Integer idx = indexOf.get(entry.getKey());
            double w = entry.getValue() == null ? 0.0 : entry.getValue();
            if (idx != null && Double.isFinite(w) && w > 0.0) {
                personalization[idx] += w;
                seedSum += w;
            }
        }
        if (seedSum <= 0.0) {
            return Map.of();
        }
        for (int i = 0; i < n; i++) {
            personalization[i] /= seedSum;
        }

        // Build undirected weighted adjacency lists
        @SuppressWarnings("unchecked")
        List<int[]>[] adjTargets = new List[n];
        @SuppressWarnings("unchecked")
        List<Double>[] adjWeights = new List[n];
        double[] degreeSum = new double[n];
        for (int i = 0; i < n; i++) {
            adjTargets[i] = new ArrayList<>();
            adjWeights[i] = new ArrayList<>();
        }
        for (GraphRelation relation : graph.relations()) {
            Integer u = indexOf.get(relation.sourceId());
            Integer v = indexOf.get(relation.targetId());
            if (u == null || v == null || u.equals(v)) {
                continue;
            }
            double w = relation.strength();
            if (!Double.isFinite(w) || w <= 0.0) {
                w = 0.25;
            }
            adjTargets[u].add(new int[]{v});
            adjWeights[u].add(w);
            degreeSum[u] += w;
            adjTargets[v].add(new int[]{u});
            adjWeights[v].add(w);
            degreeSum[v] += w;
        }

        double[] rank = personalization.clone();
        double[] next = new double[n];
        for (int iter = 0; iter < iterations; iter++) {
            for (int i = 0; i < n; i++) {
                next[i] = (1.0 - alpha) * personalization[i];
            }
            double dangling = 0.0;
            for (int u = 0; u < n; u++) {
                double ru = rank[u];
                if (ru <= 0.0) {
                    continue;
                }
                if (degreeSum[u] <= 0.0) {
                    dangling += ru;
                    continue;
                }
                double scale = alpha * ru / degreeSum[u];
                List<int[]> targets = adjTargets[u];
                List<Double> weights = adjWeights[u];
                for (int k = 0; k < targets.size(); k++) {
                    next[targets.get(k)[0]] += scale * weights.get(k);
                }
            }
            if (dangling > 0.0) {
                double distributed = alpha * dangling;
                for (int i = 0; i < n; i++) {
                    next[i] += distributed * personalization[i];
                }
            }
            double diff = 0.0;
            for (int i = 0; i < n; i++) {
                diff += Math.abs(next[i] - rank[i]);
                rank[i] = next[i];
            }
            if (diff < tol) {
                break;
            }
        }

        List<Map.Entry<String, Double>> sorted = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (rank[i] > 0.0) {
                sorted.add(Map.entry(nodeIds.get(i), rank[i]));
            }
        }
        sorted.sort(Comparator.comparingDouble((Map.Entry<String, Double> e) -> e.getValue()).reversed()
                .thenComparing(Map.Entry::getKey));

        Map<String, Double> result = new LinkedHashMap<>(sorted.size());
        for (Map.Entry<String, Double> entry : sorted) {
            result.put(entry.getKey(), entry.getValue());
        }
        return result;
    }
}
