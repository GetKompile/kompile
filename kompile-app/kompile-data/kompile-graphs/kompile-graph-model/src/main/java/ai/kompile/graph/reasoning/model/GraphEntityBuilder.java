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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Fluent builder for a {@link GraphEntity} (produces an immutable {@link SimpleGraphEntity}).
 * Obtain one via {@link GraphEntity#builder(String)}. Every property is optional except the id;
 * unset weight/confidence default to {@code 1.0}.
 */
public final class GraphEntityBuilder {

    private final String id;
    private String type = "";
    private String label = "";
    private double weight = 1.0;
    private double confidence = 1.0;
    private final Set<String> tags = new LinkedHashSet<>();
    private double[] embedding;
    private Instant timestamp;
    private final Map<String, Object> attributes = new LinkedHashMap<>();

    GraphEntityBuilder(String id) {
        this.id = Objects.requireNonNull(id, "id");
    }

    public GraphEntityBuilder type(String type) { this.type = type; return this; }
    public GraphEntityBuilder label(String label) { this.label = label; return this; }
    public GraphEntityBuilder weight(double weight) { this.weight = weight; return this; }
    public GraphEntityBuilder confidence(double confidence) { this.confidence = confidence; return this; }
    public GraphEntityBuilder tag(String tag) { if (tag != null) this.tags.add(tag); return this; }
    public GraphEntityBuilder tags(Collection<String> tags) { if (tags != null) this.tags.addAll(tags); return this; }
    public GraphEntityBuilder embedding(double[] embedding) { this.embedding = embedding; return this; }
    public GraphEntityBuilder timestamp(Instant timestamp) { this.timestamp = timestamp; return this; }
    public GraphEntityBuilder attribute(String key, Object value) { this.attributes.put(key, value); return this; }
    public GraphEntityBuilder attributes(Map<String, Object> attrs) { if (attrs != null) this.attributes.putAll(attrs); return this; }

    /** Add an additional crisp type membership ({@code additionalTypes} attribute). */
    public GraphEntityBuilder additionalType(String additionalType) {
        if (additionalType == null || additionalType.isBlank()) return this;
        LinkedHashSet<String> types = new LinkedHashSet<>();
        Object existing = this.attributes.get("additionalTypes");
        if (existing instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    types.add(String.valueOf(item).trim());
                }
            }
        }
        types.add(additionalType.trim());
        this.attributes.put("additionalTypes", List.copyOf(types));
        return this;
    }

    /** Add multiple additional crisp type memberships ({@code additionalTypes} attribute). */
    public GraphEntityBuilder additionalTypes(Collection<String> additionalTypes) {
        if (additionalTypes != null) {
            for (String additionalType : additionalTypes) {
                additionalType(additionalType);
            }
        }
        return this;
    }

    /** Attach a fuzzy/graded type membership ({@code ontology.typeCandidates} attribute). */
    public GraphEntityBuilder fuzzyType(String type, double degree) {
        return fuzzyType(FuzzyTypeMembership.of(type, degree));
    }

    /** Attach a fuzzy/graded type membership with provenance source. */
    public GraphEntityBuilder fuzzyType(String type, double degree, String source) {
        return fuzzyType(FuzzyTypeMembership.of(type, degree, source));
    }

    /** Attach a {@link FuzzyTypeMembership} entry ({@code ontology.typeCandidates} attribute). */
    public GraphEntityBuilder fuzzyType(FuzzyTypeMembership membership) {
        Objects.requireNonNull(membership, "membership");
        List<Object> list = new ArrayList<>();
        Object existing = this.attributes.get("ontology.typeCandidates");
        if (existing instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item != null) list.add(item);
            }
        }
        list.add(membership.toMap());
        this.attributes.put("ontology.typeCandidates", List.copyOf(list));
        return this;
    }

    /** Attach multiple {@link FuzzyTypeMembership} entries. */
    public GraphEntityBuilder fuzzyTypes(Collection<FuzzyTypeMembership> memberships) {
        if (memberships != null) {
            for (FuzzyTypeMembership membership : memberships) {
                if (membership != null) fuzzyType(membership);
            }
        }
        return this;
    }

    public SimpleGraphEntity build() {
        return new SimpleGraphEntity(id, type, label, weight, confidence, tags, embedding, timestamp, attributes);
    }
}
