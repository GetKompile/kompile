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
package ai.kompile.graph.reasoning.model;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A graded (fuzzy) type membership for a {@link GraphEntity}, recording a type name together
 * with its membership degree in {@code [0.0, 1.0]}, provenance source, and whether it is a crisp
 * asserted/deterministic membership or a soft/probabilistic candidate.
 *
 * <p>Crisp memberships ({@code asserted == true}, {@code degree == 1.0}) participate in OWL ABox
 * reasoning and {@link GraphEntity#typeMemberships()}. Soft/fuzzy memberships
 * ({@code asserted == false}, {@code 0.0 < degree <= 1.0}) remain distinct from crisp ABox
 * assertions while being queryable through {@link GraphEntity#fuzzyTypeMemberships()},
 * {@link GraphEntity#typeMembershipDegree(String)}, and graded reasoning/search APIs.</p>
 */
public record FuzzyTypeMembership(
        String type,
        double degree,
        String source,
        boolean asserted) implements Serializable {

    public FuzzyTypeMembership {
        Objects.requireNonNull(type, "type");
        type = type.trim();
        if (type.isEmpty()) {
            throw new IllegalArgumentException("type must not be blank");
        }
        if (!Double.isFinite(degree) || degree < 0.0 || degree > 1.0) {
            throw new IllegalArgumentException("degree must be finite and in [0.0, 1.0], got " + degree);
        }
        source = source == null ? "" : source.trim();
    }

    /** Crisp asserted membership with degree {@code 1.0}. */
    public static FuzzyTypeMembership crisp(String type, String source) {
        return new FuzzyTypeMembership(type, 1.0, source, true);
    }

    /** Soft/fuzzy membership with an explicit source (e.g. {@code "llm"}, {@code "samediff"}, {@code "owl-fuzzy"}). */
    public static FuzzyTypeMembership of(String type, double degree, String source) {
        return new FuzzyTypeMembership(type, degree, source, false);
    }

    /** Soft/fuzzy membership without an explicit source. */
    public static FuzzyTypeMembership of(String type, double degree) {
        return new FuzzyTypeMembership(type, degree, "", false);
    }

    /** Return a copy with a new clamped degree in {@code [0.0, 1.0]} and updated source. */
    public FuzzyTypeMembership withDegree(double newDegree, String newSource) {
        double clamped = Double.isFinite(newDegree) ? Math.max(0.0, Math.min(1.0, newDegree)) : 0.0;
        return new FuzzyTypeMembership(type, clamped, newSource == null ? source : newSource, asserted);
    }

    /**
     * Convert to a portable JSON-compatible map matching the established
     * {@code ontology.typeCandidates} attribute schema.
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", type);
        map.put("degree", degree);
        map.put("confidence", degree);
        if (!source.isEmpty()) {
            map.put("source", source);
        }
        if (asserted) {
            map.put("asserted", true);
        }
        return Map.copyOf(map);
    }
}
