/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.crawl.graph;

import ai.kompile.core.graphrag.model.schema.GraphSchema;
import ai.kompile.core.graphrag.model.schema.NodeType;
import ai.kompile.core.graphrag.model.schema.PropertyType;
import ai.kompile.core.graphrag.model.schema.RelationshipType;
import ai.kompile.graph.reasoning.mebn.type.TypeHierarchy;
import ai.kompile.graph.reasoning.mebn.type.TypeRegistry;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlRlResult;
import ai.kompile.graph.reasoning.mebn.type.owl.TableMemberOntologyBridge;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphSchemaOntologyBridgeTest {

    @Test
    void bridgesCanonicalGraphSchemaArtifactToOwlAndTypeRegistry() {
        GraphSchema schema = new GraphSchema(
                List.of(
                        new NodeType("PERSON", "A human", List.of(new PropertyType("name", "STRING")), null),
                        new NodeType("FOUNDER", "Company founder", List.of(), "PERSON"),
                        new NodeType("ORGANIZATION", "Formal organization", List.of(), null)),
                List.of(
                        new RelationshipType("FOUNDED", "Founded an org", List.of(), List.of(), "ATTRIBUTION"),
                        new RelationshipType("PART_OF", "Component of whole", List.of(), List.of(), "PART_WHOLE")),
                List.of("(FOUNDER)-[:FOUNDED]->(ORGANIZATION)"));

        UnifiedGraph graph = new UnifiedGraph().graphId("schema-bridge-test");
        graph.addEntity(GraphEntity.builder("alice").type("FOUNDER").label("Alice").build());
        graph.addEntity(GraphEntity.builder("acme").type("ORGANIZATION").label("Acme").build());
        graph.addEntity(GraphEntity.builder("unit").type("ORGANIZATION").label("Unit").build());
        graph.addEntity(GraphEntity.builder("holding").type("ORGANIZATION").label("Holding").build());
        graph.addRelation(GraphRelation.builder("r1", "alice", "acme").type("FOUNDED").build());
        graph.addRelation(GraphRelation.builder("r2", "unit", "acme").type("PART_OF").build());
        graph.addRelation(GraphRelation.builder("r3", "acme", "holding").type("PART_OF").build());
        graph.putArtifact(CanonicalGraphSchemaArtifact.ARTIFACT_NAME, CanonicalGraphSchemaArtifact.encode(schema));

        OwlOntology ontology = GraphSchemaOntologyBridge.fromGraphArtifact(graph, null).orElseThrow();
        OwlRlResult result = TableMemberOntologyBridge.materializeInferredTypes(graph, ontology);

        assertTrue(graph.entity("alice").orElseThrow().hasTypeMembership("PERSON"),
                "FOUNDER should inherit PERSON via GraphSchema parentType");
        assertTrue(result.inferredRelations().stream()
                .anyMatch(r -> "unit".equals(r.sourceId()) && "holding".equals(r.targetId())
                        && "PART_OF".equalsIgnoreCase(r.type())),
                "PART_OF should entail transitive closure");

        TypeRegistry registry = GraphSchemaOntologyBridge.typeRegistryFromGraphArtifact(graph, null).orElseThrow();
        TypeHierarchy hierarchy = registry.buildFor(graph);
        assertTrue(hierarchy.isA("FOUNDER", "PERSON"));
        assertTrue(hierarchy.entitiesOfType("PERSON", true).contains("alice"));
    }
}
