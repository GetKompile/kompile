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

import java.util.HashMap;
import java.util.Map;

/**
 * Computes Newman-Girvan modularity Q for a given partition stored as a community-label array.
 *
 * <p>Uses the exact O(V + E) algebraic identity:
 * {@code Q = (1 / 2W) * sum_c [ sumIn(c) - sumTot(c)^2 / (2W) ]}, which is mathematically
 * identical to {@code (1/2W) * sum_{i,j}[ A_{ij} - k_i*k_j/(2W) ] * delta(c_i, c_j)} without
 * O(V^2) scanning.</p>
 *
 * <p>Package-private utility; both implementations use it.</p>
 */
final class ModularityCalculator {

    private ModularityCalculator() {}

    /**
     * Compute modularity for a partition represented as {@code labels[nodeIndex] = communityId}.
     *
     * @param view   the precomputed sparse undirected adjacency view
     * @param labels community id per node index; length must equal {@code view.nodes.size()}
     * @return Newman-Girvan modularity Q
     */
    static double compute(GraphUndirectedView view, int[] labels) {
        int n = view.nodes.size();
        double twoW = 2.0 * view.totalWeight;
        if (twoW == 0.0) {
            // Edgeless graph — modularity undefined; return 0.0 by convention
            return 0.0;
        }
        Map<Integer, Double> sumTot = new HashMap<>();
        Map<Integer, Double> sumIn = new HashMap<>();
        for (int i = 0; i < n; i++) {
            int ci = labels[i];
            sumTot.merge(ci, view.degree[i], Double::sum);
            int[] nbrs = view.neighborIds[i];
            double[] weights = view.neighborWeights[i];
            double internal = 0.0;
            for (int k = 0; k < nbrs.length; k++) {
                if (labels[nbrs[k]] == ci) {
                    internal += weights[k];
                }
            }
            if (internal != 0.0) {
                sumIn.merge(ci, internal, Double::sum);
            }
        }
        double q = 0.0;
        for (Map.Entry<Integer, Double> e : sumTot.entrySet()) {
            double tot = e.getValue();
            double in = sumIn.getOrDefault(e.getKey(), 0.0);
            q += in - (tot * tot) / twoW;
        }
        return q / twoW;
    }
}
