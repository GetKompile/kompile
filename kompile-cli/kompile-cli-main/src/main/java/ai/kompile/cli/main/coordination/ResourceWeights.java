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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Locale;

/**
 * Declared cost of one admitted job, from the matching resource-policy rule's {@code weights}.
 *
 * <p>{@code gpuDevice} is null when the job uses no GPU, {@code "any"} when any device that fits
 * will do, or a device index/uuid. A reservation stores the device it was actually placed on, so
 * {@code "any"} never appears in an admitted record.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ResourceWeights(@JsonProperty("cores") double cores,
                              @JsonProperty("ramGb") double ramGb,
                              @JsonProperty("gpuDevice") String gpuDevice,
                              @JsonProperty("gpuMemGb") double gpuMemGb,
                              @JsonProperty("gpuExclusive") boolean gpuExclusive) {

    public static final String ANY_DEVICE = "any";
    public static final ResourceWeights NONE = new ResourceWeights(0, 0, null, 0, false);

    public ResourceWeights {
        if (!(cores >= 0) || !(ramGb >= 0) || !(gpuMemGb >= 0)) {
            throw new IllegalArgumentException("resource weights must be finite and non-negative");
        }
        gpuDevice = gpuDevice == null || gpuDevice.isBlank() ? null : gpuDevice.trim();
        if (gpuDevice == null) {
            gpuMemGb = 0;
            gpuExclusive = false;
        }
    }

    @JsonIgnore
    public boolean usesGpu() {
        return gpuDevice != null;
    }

    @JsonIgnore
    public boolean isNone() {
        return cores == 0 && ramGb == 0 && gpuDevice == null;
    }

    /** The same declaration placed on a concrete device. */
    public ResourceWeights onDevice(String device) {
        return new ResourceWeights(cores, ramGb, device, gpuMemGb, gpuExclusive);
    }

    /** Short human form, e.g. {@code cores 4, ram 8 GB, gpu any 12 GB}. */
    public String describe() {
        if (isNone()) return "no declared weights";
        StringBuilder out = new StringBuilder();
        if (cores > 0) out.append("cores ").append(trim(cores));
        if (ramGb > 0) out.append(out.isEmpty() ? "" : ", ").append("ram ").append(trim(ramGb)).append(" GB");
        if (usesGpu()) {
            out.append(out.isEmpty() ? "" : ", ").append("gpu ").append(gpuDevice)
                    .append(gpuExclusive ? " exclusive" : " " + trim(gpuMemGb) + " GB");
        }
        return out.toString();
    }

    static String trim(double value) {
        return value == Math.rint(value) ? Long.toString((long) value) : String.format(Locale.ROOT, "%.1f", value);
    }
}
