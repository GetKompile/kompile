/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.coordination;

import java.util.ArrayList;
import java.util.List;

/**
 * Budget arithmetic for weighted admission (docs/design/weighted-resource-admission.md, 3.2).
 * Pure: callers supply the holders, the budget and the measured MemAvailable.
 *
 * <ol>
 *   <li>Declared sum: the holders' declared weights plus the candidate's fit the budget, per
 *       dimension. A candidate larger than the whole budget still runs when nothing else holds
 *       weight, so an over-declared job is serialized rather than refused forever.</li>
 *   <li>Measured: MemAvailable minus the part of each holder's declared RAM it has not yet
 *       materialized (declared minus tree RSS, floored at 0) covers the candidate's RAM.</li>
 * </ol>
 */
public final class WeightedAdmission {

    private static final double EPSILON = 1e-9;

    /** Capacity already taken: an admitted job, or a waiter whose reservation is honoured. */
    public record Holder(String owner, List<String> lanes, ResourceWeights weights, long rssMb) {
        public Holder {
            lanes = lanes == null ? List.of("*") : List.copyOf(lanes);
            weights = weights == null ? ResourceWeights.NONE : weights;
        }
    }

    /** {@code placed} carries the concrete GPU device chosen for an {@code "any"} declaration. */
    public record Verdict(boolean admitted, ResourceWeights placed, String reason) {
        static Verdict yes(ResourceWeights placed) {
            return new Verdict(true, placed, "fits the budget");
        }

        static Verdict no(String reason) {
            return new Verdict(false, null, reason);
        }
    }

    private WeightedAdmission() {
    }

    public static Verdict fits(List<Holder> holders, ResourceWeights want, ResourceBudget budget,
                               long availableRamMb) {
        ResourceWeights candidate = want == null ? ResourceWeights.NONE : want;
        if (budget == null || candidate.isNone()) return Verdict.yes(candidate);
        double usedCores = 0;
        double usedRam = 0;
        boolean anyWeight = false;
        for (Holder holder : holders) {
            usedCores += holder.weights().cores();
            usedRam += holder.weights().ramGb();
            anyWeight |= !holder.weights().isNone();
        }
        if (candidate.cores() > 0 && anyWeight && usedCores + candidate.cores() > budget.cores() + EPSILON) {
            return Verdict.no("cores: needs " + ResourceWeights.trim(candidate.cores()) + ", "
                    + ResourceWeights.trim(Math.max(0, budget.cores() - usedCores)) + " of "
                    + ResourceWeights.trim(budget.cores()) + " free under budget");
        }
        if (candidate.ramGb() > 0 && anyWeight && usedRam + candidate.ramGb() > budget.ramGb() + EPSILON) {
            return Verdict.no("ram: needs " + ResourceWeights.trim(candidate.ramGb()) + " GB, "
                    + ResourceWeights.trim(Math.max(0, budget.ramGb() - usedRam)) + " GB of "
                    + ResourceWeights.trim(budget.ramGb()) + " GB free under budget");
        }
        ResourceWeights placed = candidate;
        if (candidate.usesGpu() && !budget.gpus().isEmpty()) {
            Verdict gpu = placeGpu(holders, candidate, budget);
            if (!gpu.admitted()) return gpu;
            placed = gpu.placed();
        }
        if (candidate.ramGb() > 0 && availableRamMb >= 0) {
            long pendingMb = 0;
            for (Holder holder : holders) {
                long declaredMb = Math.round(holder.weights().ramGb() * 1024);
                pendingMb += Math.max(0, declaredMb - Math.max(0, holder.rssMb()));
            }
            long freeMb = availableRamMb - pendingMb;
            long wantMb = Math.round(candidate.ramGb() * 1024);
            if (freeMb < wantMb) {
                return Verdict.no("ram: needs " + ResourceWeights.trim(candidate.ramGb()) + " GB, "
                        + ResourceWeights.trim(Math.max(0, freeMb) / 1024.0)
                        + " GB available once admitted jobs reach their declarations");
            }
        }
        return Verdict.yes(placed);
    }

    private static Verdict placeGpu(List<Holder> holders, ResourceWeights candidate, ResourceBudget budget) {
        List<ResourceBudget.Gpu> devices = new ArrayList<>();
        if (ResourceWeights.ANY_DEVICE.equals(candidate.gpuDevice())) {
            devices.addAll(budget.gpus());
        } else {
            ResourceBudget.Gpu named = budget.gpu(candidate.gpuDevice());
            if (named == null) {
                return Verdict.no("gpu: device " + candidate.gpuDevice() + " is not in the budget ("
                        + budget.gpus().stream().map(ResourceBudget.Gpu::device).toList() + ")");
            }
            devices.add(named);
        }
        String last = "gpu: no device";
        for (ResourceBudget.Gpu device : devices) {
            double used = 0;
            boolean occupied = false;
            boolean exclusive = false;
            for (Holder holder : holders) {
                if (!device.device().equals(holder.weights().gpuDevice())) continue;
                occupied = true;
                exclusive |= holder.weights().gpuExclusive();
                used += holder.weights().gpuMemGb();
            }
            if (candidate.gpuExclusive() ? !occupied
                    : !exclusive && (!occupied || used + candidate.gpuMemGb() <= device.memGb() + EPSILON)) {
                return Verdict.yes(candidate.onDevice(device.device()));
            }
            last = exclusive || candidate.gpuExclusive()
                    ? "gpu " + device.device() + ": held exclusively or in use"
                    : "gpu " + device.device() + ": needs " + ResourceWeights.trim(candidate.gpuMemGb()) + " GB, "
                      + ResourceWeights.trim(Math.max(0, device.memGb() - used)) + " GB free under budget";
        }
        return Verdict.no(last);
    }
}
