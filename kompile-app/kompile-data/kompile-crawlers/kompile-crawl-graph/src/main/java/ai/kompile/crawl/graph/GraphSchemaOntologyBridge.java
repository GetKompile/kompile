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
package ai.kompile.crawl.graph;

import ai.kompile.core.graphrag.model.schema.GraphSchema;
import ai.kompile.core.graphrag.model.schema.NodeType;
import ai.kompile.core.graphrag.model.schema.PropertyType;
import ai.kompile.core.graphrag.model.schema.RelationshipType;
import ai.kompile.core.graphrag.model.schema.SchemaHierarchyVocabulary;
import ai.kompile.graph.reasoning.mebn.type.AttributeDefinition;
import ai.kompile.graph.reasoning.mebn.type.AttributeValueType;
import ai.kompile.graph.reasoning.mebn.type.TypeAttributeSchema;
import ai.kompile.graph.reasoning.mebn.type.TypeConstraint;
import ai.kompile.graph.reasoning.mebn.type.TypeRegistry;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlClass;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlDataProperty;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlIri;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlObjectProperty;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bridges a crawl-derived {@link GraphSchema} (stored in {@link UnifiedGraph} as
 * {@value CanonicalGraphSchemaArtifact#ARTIFACT_NAME}) into the reasoning library's
 * {@link OwlOntology} TBox and MEBN {@link TypeRegistry}.
 *
 * <p>This closes the disconnect between the crawl schema prepass and local OWL-RL / MEBN /
 * query-time type reasoning without requiring Spring or the process-engine ontology store.</p>
 */
public final class GraphSchemaOntologyBridge {

    public static final String DEFAULT_ONTOLOGY_IRI = "urn:kompile:schema";

    private static final Pattern ENDPOINT_PATTERN = Pattern.compile(
            "\\(\\s*([A-Za-z0-9_]+)\\s*\\)\\s*-\\s*\\[\\s*:?\\s*([A-Za-z0-9_]+)\\s*\\]\\s*->\\s*\\(\\s*([A-Za-z0-9_]+)\\s*\\)");

    private static final Set<String> TRANSITIVE_PREDICATES = Set.of(
            "PART_OF", "IS_PART_OF", "COMPONENT_OF", "MEMBER_OF", "CONTAINS",
            "SUBCLASS_OF", "LOCATED_IN", "ANCESTOR_OF", "PARENT_OF");

    private GraphSchemaOntologyBridge() {}

    /** Convert a {@link GraphSchema} into an {@link OwlOntology} TBox. */
    public static OwlOntology toOwlOntology(GraphSchema schema) {
        return toOwlOntology(schema, DEFAULT_ONTOLOGY_IRI);
    }

    /** Convert a {@link GraphSchema} into an {@link OwlOntology} TBox with a custom ontology IRI. */
    public static OwlOntology toOwlOntology(GraphSchema schema, String ontologyIri) {
        Objects.requireNonNull(schema, "schema");
        String baseIri = (ontologyIri == null || ontologyIri.isBlank()) ? DEFAULT_ONTOLOGY_IRI : ontologyIri.trim();
        OwlOntology.Builder builder = OwlOntology.of(baseIri);

        Map<String, String> classIriByCanonical = new LinkedHashMap<>();
        Map<String, NodeType> nodeByCanonical = new LinkedHashMap<>();
        if (schema.getNodeTypes() != null) {
            for (NodeType nodeType : schema.getNodeTypes()) {
                if (nodeType == null || isBlank(nodeType.getLabel())) continue;
                String label = canonical(nodeType.getLabel());
                nodeByCanonical.put(label, nodeType);
                classIriByCanonical.put(label, classIri(baseIri, label));
            }
        }
        // Ensure referenced parents (and baseline ancestors) also exist as OWL classes.
        for (NodeType nodeType : List.copyOf(nodeByCanonical.values())) {
            String parent = resolveParent(nodeType);
            while (!isBlank(parent)) {
                String canonicalParent = canonical(parent);
                if (!classIriByCanonical.containsKey(canonicalParent)) {
                    classIriByCanonical.put(canonicalParent, classIri(baseIri, canonicalParent));
                }
                NodeType parentNode = nodeByCanonical.get(canonicalParent);
                String next = parentNode != null ? resolveParent(parentNode)
                        : SchemaHierarchyVocabulary.baselineParent(canonicalParent);
                if (next != null && canonical(next).equals(canonicalParent)) break;
                parent = next;
            }
        }

        // Emit OWL classes with rdfs:subClassOf axioms + data properties.
        for (Map.Entry<String, String> entry : classIriByCanonical.entrySet()) {
            String label = entry.getKey();
            String iri = entry.getValue();
            NodeType nodeType = nodeByCanonical.get(label);
            OwlClass.Builder cb = OwlClass.of(iri);
            String parent = nodeType != null ? resolveParent(nodeType)
                    : SchemaHierarchyVocabulary.baselineParent(label);
            if (!isBlank(parent)) {
                String parentCanonical = canonical(parent);
                String parentIri = classIriByCanonical.get(parentCanonical);
                if (parentIri != null && !parentIri.equals(iri)) {
                    cb.subClassOf(parentIri);
                }
            }
            builder.addClass(cb.build());

            if (nodeType != null && nodeType.getProperties() != null) {
                for (PropertyType prop : nodeType.getProperties()) {
                    if (prop == null || isBlank(prop.getName())) continue;
                    String propIri = baseIri + "#" + label + "_" + prop.getName().trim();
                    OwlDataProperty.Builder dp = OwlDataProperty.of(propIri)
                            .domain(iri)
                            .range(xsdRangeFor(prop.getType()));
                    builder.addDataProperty(dp.build());
                }
            }
        }

        // Parse unambiguous domain/range endpoint signatures from schema patterns.
        Map<String, Set<String>> domainsByPred = new LinkedHashMap<>();
        Map<String, Set<String>> rangesByPred = new LinkedHashMap<>();
        parsePatternEndpoints(schema.getPatterns(), domainsByPred, rangesByPred, classIriByCanonical, baseIri, builder);

        Set<String> emittedProps = new LinkedHashSet<>();
        if (schema.getRelationshipTypes() != null) {
            for (RelationshipType relType : schema.getRelationshipTypes()) {
                if (relType == null || isBlank(relType.getType())) continue;
                String pred = canonical(relType.getType());
                emittedProps.add(pred);
                builder.addObjectProperty(buildObjectProperty(
                        baseIri, pred, relType.getConnectionFamily(),
                        domainsByPred.get(pred), rangesByPred.get(pred), classIriByCanonical));
            }
        }
        // Also emit properties that appeared only in patterns.
        for (String pred : domainsByPred.keySet()) {
            if (emittedProps.contains(pred)) continue;
            builder.addObjectProperty(buildObjectProperty(
                    baseIri, pred, null,
                    domainsByPred.get(pred), rangesByPred.get(pred), classIriByCanonical));
        }

        return builder.build();
    }

    /** Convert a {@link GraphSchema} into a MEBN {@link TypeRegistry}. */
    public static TypeRegistry toTypeRegistry(GraphSchema schema) {
        Objects.requireNonNull(schema, "schema");
        TypeRegistry registry = new TypeRegistry();
        Map<String, NodeType> nodeByCanonical = new LinkedHashMap<>();
        if (schema.getNodeTypes() != null) {
            for (NodeType nodeType : schema.getNodeTypes()) {
                if (nodeType == null || isBlank(nodeType.getLabel())) continue;
                String label = canonical(nodeType.getLabel());
                nodeByCanonical.put(label, nodeType);
                registry.declare(label);
            }
        }
        for (NodeType nodeType : nodeByCanonical.values()) {
            String label = canonical(nodeType.getLabel());
            String parent = resolveParent(nodeType);
            if (!isBlank(parent)) {
                String canonicalParent = canonical(parent);
                if (!canonicalParent.equals(label)) {
                    registry.declare(canonicalParent);
                    registry.subtype(label, canonicalParent);
                }
            }
            if (nodeType.getProperties() != null && !nodeType.getProperties().isEmpty()) {
                TypeAttributeSchema.Builder schemaBuilder = TypeAttributeSchema.builder();
                for (PropertyType prop : nodeType.getProperties()) {
                    if (prop == null || isBlank(prop.getName())) continue;
                    schemaBuilder.add(AttributeDefinition.of(
                            prop.getName().trim(), attributeValueTypeFor(prop.getType())).build());
                }
                registry.declare(label, schemaBuilder.build());
            }
        }
        Map<String, Set<String>> domainsByPred = new LinkedHashMap<>();
        Map<String, Set<String>> rangesByPred = new LinkedHashMap<>();
        parsePatternEndpoints(schema.getPatterns(), domainsByPred, rangesByPred, null, null, null);
        for (Map.Entry<String, Set<String>> entry : domainsByPred.entrySet()) {
            String pred = entry.getKey();
            Set<String> domains = entry.getValue();
            Set<String> ranges = rangesByPred.getOrDefault(pred, Set.of());
            if (domains.size() == 1 && ranges.size() == 1) {
                String domain = domains.iterator().next();
                String range = ranges.iterator().next();
                registry.declare(domain);
                registry.declare(range);
                registry.constraint(domain, new TypeConstraint.RelationConstraint(pred, domain, range));
            }
        }
        return registry;
    }

    /** Decode {@value CanonicalGraphSchemaArtifact#ARTIFACT_NAME} from {@code graph} if present. */
    public static Optional<GraphSchema> decodeGraphSchema(UnifiedGraph graph, ObjectMapper mapper) {
        Objects.requireNonNull(graph, "graph");
        byte[] bytes = graph.artifact(CanonicalGraphSchemaArtifact.ARTIFACT_NAME);
        if (bytes == null || bytes.length == 0) {
            return Optional.empty();
        }
        CanonicalGraphSchemaArtifact.Value decoded = mapper != null
                ? CanonicalGraphSchemaArtifact.decode(mapper, bytes)
                : CanonicalGraphSchemaArtifact.decode(bytes);
        return Optional.of(decoded.schema());
    }

    /** Build an {@link OwlOntology} from a graph's persisted canonical schema artifact, if present. */
    public static Optional<OwlOntology> fromGraphArtifact(UnifiedGraph graph, ObjectMapper mapper) {
        return decodeGraphSchema(graph, mapper).map(schema -> toOwlOntology(schema, DEFAULT_ONTOLOGY_IRI));
    }

    /** Build a {@link TypeRegistry} from a graph's persisted canonical schema artifact, if present. */
    public static Optional<TypeRegistry> typeRegistryFromGraphArtifact(UnifiedGraph graph, ObjectMapper mapper) {
        return decodeGraphSchema(graph, mapper).map(GraphSchemaOntologyBridge::toTypeRegistry);
    }

    private static OwlObjectProperty buildObjectProperty(
            String baseIri,
            String predicate,
            String connectionFamily,
            Set<String> domains,
            Set<String> ranges,
            Map<String, String> classIriByCanonical) {
        OwlObjectProperty.Builder pb = OwlObjectProperty.of(baseIri + "#" + predicate);
        if (domains != null && domains.size() == 1) {
            String domain = domains.iterator().next();
            String domainIri = classIriByCanonical.get(domain);
            if (domainIri != null) pb.domain(domainIri);
        }
        if (ranges != null && ranges.size() == 1) {
            String range = ranges.iterator().next();
            String rangeIri = classIriByCanonical.get(range);
            if (rangeIri != null) pb.range(rangeIri);
        }
        if (TRANSITIVE_PREDICATES.contains(predicate)
                || ("PART_WHOLE".equalsIgnoreCase(connectionFamily) && predicate.contains("PART"))) {
            pb.transitive(true);
        }
        return pb.build();
    }

    private static void parsePatternEndpoints(
            List<String> patterns,
            Map<String, Set<String>> domainsByPred,
            Map<String, Set<String>> rangesByPred,
            Map<String, String> classIriByCanonical,
            String baseIri,
            OwlOntology.Builder builder) {
        if (patterns == null) return;
        for (String pattern : patterns) {
            if (isBlank(pattern)) continue;
            Matcher m = ENDPOINT_PATTERN.matcher(pattern);
            if (!m.find()) continue;
            String domain = canonical(m.group(1));
            String pred = canonical(m.group(2));
            String range = canonical(m.group(3));
            domainsByPred.computeIfAbsent(pred, ignored -> new LinkedHashSet<>()).add(domain);
            rangesByPred.computeIfAbsent(pred, ignored -> new LinkedHashSet<>()).add(range);
            if (classIriByCanonical != null && builder != null) {
                if (!classIriByCanonical.containsKey(domain)) {
                    String iri = classIri(baseIri, domain);
                    classIriByCanonical.put(domain, iri);
                    builder.addClass(OwlClass.of(iri).build());
                }
                if (!classIriByCanonical.containsKey(range)) {
                    String iri = classIri(baseIri, range);
                    classIriByCanonical.put(range, iri);
                    builder.addClass(OwlClass.of(iri).build());
                }
            }
        }
    }

    private static String resolveParent(NodeType nodeType) {
        if (nodeType == null) return null;
        if (!isBlank(nodeType.getParentType())) return nodeType.getParentType();
        return SchemaHierarchyVocabulary.baselineParent(nodeType.getLabel());
    }

    private static String classIri(String baseIri, String canonicalLabel) {
        return baseIri + "#" + canonicalLabel;
    }

    private static String xsdRangeFor(String rawType) {
        if (isBlank(rawType)) return OwlIri.XSD_STRING;
        String upper = rawType.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "INTEGER", "INT", "LONG" -> OwlIri.XSD_INTEGER;
            case "DOUBLE", "FLOAT", "NUMBER", "DECIMAL" -> OwlIri.XSD_DOUBLE;
            case "BOOLEAN", "BOOL" -> OwlIri.XSD_BOOLEAN;
            case "DATE", "DATETIME", "TIMESTAMP" -> OwlIri.XSD_DATETIME;
            default -> OwlIri.XSD_STRING;
        };
    }

    private static AttributeValueType attributeValueTypeFor(String rawType) {
        if (isBlank(rawType)) return AttributeValueType.STRING;
        String upper = rawType.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "INTEGER", "INT", "LONG", "DOUBLE", "FLOAT", "NUMBER", "DECIMAL" -> AttributeValueType.NUMBER;
            case "BOOLEAN", "BOOL" -> AttributeValueType.BOOLEAN;
            case "ENUM" -> AttributeValueType.ENUM;
            case "REFERENCE", "REF" -> AttributeValueType.REFERENCE;
            default -> AttributeValueType.STRING;
        };
    }

    private static String canonical(String value) {
        return value.trim().toUpperCase(Locale.ROOT);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
