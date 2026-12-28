/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.graph.reasoning.community;

import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.model.ReasoningGraph;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A precomputed, undirected, weighted adjacency view of a {@link ReasoningGraph} for use
 * by community-detection algorithms.
 *
 * <p>Each directed relation {@code (u, v, weight)} contributes to {@code adj[u][v]} AND
 * {@code adj[v][u]} symmetrically. Multiple relations between the same pair of nodes are
 * aggregated by summing their effective weights.</p>
 *
 * <p>Effective weight of a single relation is its {@link GraphRelation#strength() strength},
 * {@code min(weight, confidence)}; for unit-confidence graphs this reduces to bare {@code weight}. For graphs where no explicit
 * weight is set ({@code weight == 0.0}), a unit weight {@code 1.0} is substituted so that
 * presence of a relation always contributes positive affinity.</p>
 *
 * <p>Package-private: only community-detection implementations within this package use it.</p>
 */
final class GraphUndirectedView {

    /** Stable list of node ids (insertion-order of ReasoningGraph.entities()). */
    final List<String> nodes;

    /** Index: node id → position in {@link #nodes}. */
    final Map<String, Integer> index;

    /**
     * Sparse symmetric adjacency lists: {@code neighborIds[u][k]} is the {@code k}-th neighbor
     * index of node {@code u} and {@code neighborWeights[u][k]} is its aggregated positive edge
     * weight. Scales O(V + E) in memory and iteration time (no O(V^2) dense matrix).
     */
    final int[][] neighborIds;
    final double[][] neighborWeights;

    /** Total weight of all edges (each undirected edge counted once: W = sum_{u,v} w(u,v) / 2). */
    final double totalWeight;

    /** Per-node weighted degree (sum of all edge weights incident to node i). */
    final double[] degree;

    /**
     * Build the undirected view from a {@link ReasoningGraph}.
     *
     * @param graph the source graph; must be non-null
     */
    GraphUndirectedView(ReasoningGraph graph) {
        int n = graph.entityCount();
        this.nodes = new ArrayList<>(n);
        this.index = new LinkedHashMap<>(n * 2);
        int idx = 0;
        for (var entity : graph.entities()) {
            this.nodes.add(entity.id());
            this.index.put(entity.id(), idx++);
        }

        List<Map<Integer, Double>> sparse = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            sparse.add(new LinkedHashMap<>(4));
        }

        for (GraphRelation rel : graph.relations()) {
            Integer srcIdx = this.index.get(rel.sourceId());
            Integer tgtIdx = this.index.get(rel.targetId());
            if (srcIdx == null || tgtIdx == null) {
                // Dangling endpoint — skip
                continue;
            }
            if (srcIdx.equals(tgtIdx)) {
                // Self-loop — not counted in the null model
                continue;
            }
            // Effective weight: the relation's strength; substitute 1.0 when weight is zero
            double w = rel.weight();
            if (w <= 0.0) w = 1.0;
            double eff = GraphRelation.strength(w, rel.confidence());
            if (eff <= 0.0) eff = 1.0;

            sparse.get(srcIdx).merge(tgtIdx, eff, Double::sum);
            sparse.get(tgtIdx).merge(srcIdx, eff, Double::sum);
        }

        this.neighborIds = new int[n][];
        this.neighborWeights = new double[n][];
        this.degree = new double[n];
        this.totalWeight = packSparseAdjacency(sparse);
    }

    /**
     * Build the undirected view directly from precomputed sparse adjacency maps.
     * Used internally by {@link LouvainDetector} for the phase-2 super-node graph.
     */
    GraphUndirectedView(List<String> nodeIds, List<Map<Integer, Double>> sparseAdj) {
        int n = nodeIds.size();
        this.nodes = new ArrayList<>(nodeIds);
        this.index = new LinkedHashMap<>(n * 2);
        for (int i = 0; i < n; i++) {
            this.index.put(nodeIds.get(i), i);
        }

        this.neighborIds = new int[n][];
        this.neighborWeights = new double[n][];
        this.degree = new double[n];
        this.totalWeight = packSparseAdjacency(sparseAdj);
    }

    private double packSparseAdjacency(List<Map<Integer, Double>> sparse) {
        int n = sparse.size();
        double degSum = 0.0;
        for (int u = 0; u < n; u++) {
            Map<Integer, Double> row = sparse.get(u);
            int deg = 0;
            for (double w : row.values()) {
                if (w > 0.0) deg++;
            }
            int[] ids = new int[deg];
            double[] weights = new double[deg];
            int k = 0;
            double d = 0.0;
            for (Map.Entry<Integer, Double> e : row.entrySet()) {
                double w = e.getValue();
                if (w > 0.0) {
                    ids[k] = e.getKey();
                    weights[k] = w;
                    k++;
                    d += w;
                }
            }
            this.neighborIds[u] = ids;
            this.neighborWeights[u] = weights;
            this.degree[u] = d;
            degSum += d;
        }
        return degSum / 2.0;
    }

    /** Returns the list of neighbour indices (with non-zero weight) of node {@code u}. */
    List<Integer> neighbours(int u) {
        int[] ids = neighborIds[u];
        List<Integer> nbrs = new ArrayList<>(ids.length);
        for (int id : ids) {
            nbrs.add(id);
        }
        return Collections.unmodifiableList(nbrs);
    }
}
