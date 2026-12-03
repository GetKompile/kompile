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
 * What the machine may run at once under weighted admission: cores, RAM and per-GPU memory.
 * An empty {@code gpus} list means no GPU was found, so GPU declarations are not budgeted.
 */
public record ResourceBudget(double cores, double ramGb, List<Gpu> gpus) {

    public record Gpu(String device, double memGb) {
        public Gpu {
            if (device == null || device.isBlank()) throw new IllegalArgumentException("gpu budget needs a device");
            if (!(memGb >= 0)) throw new IllegalArgumentException("gpu budget memGb must be non-negative");
            device = device.trim();
        }
    }

    public ResourceBudget {
        if (!(cores >= 0) || !(ramGb >= 0)) throw new IllegalArgumentException("budget must be non-negative");
        gpus = gpus == null ? List.of() : List.copyOf(gpus);
    }

    /** Per-dimension minimum: a narrower scope (the project) may lower the machine budget, never raise it. */
    public ResourceBudget lowerTo(ResourceBudget other) {
        if (other == null) return this;
        List<Gpu> merged = new ArrayList<>();
        for (Gpu gpu : gpus) {
            Gpu lowered = gpu;
            for (Gpu candidate : other.gpus) {
                if (candidate.device().equals(gpu.device())) {
                    lowered = new Gpu(gpu.device(), Math.min(gpu.memGb(), candidate.memGb()));
                }
            }
            merged.add(lowered);
        }
        return new ResourceBudget(Math.min(cores, other.cores), Math.min(ramGb, other.ramGb), merged);
    }

    public Gpu gpu(String device) {
        for (Gpu gpu : gpus) if (gpu.device().equals(device)) return gpu;
        return null;
    }
}
