/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.graph.reasoning.model;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class GraphEntityTypeMembershipTest {

    @Test
    void typeMemberships_includeDeclaredAndDeterministicTypesButExcludeNeuralCandidates() {
        GraphEntity entity = GraphEntity.builder("n1")
                .type("Account")
                .attribute("additionalTypes", List.of("Customer"))
                .attribute("owlInferredTypes", List.of("AuditableEntity"))
                .attribute("ontology.typeCandidates", List.of(
                        Map.of("type", "NeuralGuess", "confidence", 0.99d, "source", "samediff"),
                        Map.of("type", "DeclaredCandidate", "declared", true),
                        Map.of("type", "OwlCandidate", "confidence", 1.0d, "source", "owl-rl")))
                .build();

        List<String> memberships = new ArrayList<>(entity.typeMemberships());

        assertEquals(List.of(
                "Account",
                "Customer",
                "AuditableEntity",
                "DeclaredCandidate",
                "OwlCandidate"), memberships);
        assertFalse(memberships.contains("NeuralGuess"),
                "SameDiff/neural scores must stay candidates, not crisp OWL ABox assertions");
    }

    @Test
    void typeMemberships_includeCrawlerEntityTypeAliases() {
        GraphEntity snakeCase = GraphEntity.builder("email")
                .type("ENTITY")
                .attribute("entity_type", "EMAIL_MESSAGE")
                .build();
        GraphEntity camelCase = GraphEntity.builder("workbook")
                .type("ENTITY")
                .attribute("entityType", "SPREADSHEET")
                .build();

        assertEquals(List.of("ENTITY", "EMAIL_MESSAGE"), new ArrayList<>(snakeCase.typeMemberships()));
        assertEquals(List.of("ENTITY", "SPREADSHEET"), new ArrayList<>(camelCase.typeMemberships()));
    }

    @Test
    void typeMemberships_ignoreBareProbabilisticCandidateMaps() {
        GraphEntity entity = GraphEntity.builder("n1")
                .type("Account")
                .attribute("ontology.typeCandidates", Map.of(
                        "Customer", 0.8d,
                        "Supplier", Map.of("confidence", 0.9d, "source", "llm")))
                .build();

        assertEquals(List.of("Account"), new ArrayList<>(entity.typeMemberships()));
    }

    @Test
    void typeMemberships_includeSchemaParentAndAncestorsAndCategoryKeys() {
        GraphEntity entity = GraphEntity.builder("e1")
                .type("FOUNDER")
                .attribute("schema.parentType", "PERSON")
                .attribute("schema.typeAncestors", List.of("PERSON", "AGENT"))
                .attribute("entity_category", "ACTOR")
                .build();

        List<String> memberships = new ArrayList<>(entity.typeMemberships());
        assertEquals(List.of("FOUNDER", "PERSON", "AGENT", "ACTOR"), memberships);
    }

    @Test
    void fuzzyTypeMemberships_preserveGradedDegreesWithoutPollutingCrispMemberships() {
        GraphEntity entity = GraphEntity.builder("n1")
                .type("Account")
                .additionalType("Customer")
                .fuzzyType("HighValueCustomer", 0.82, "samediff")
                .fuzzyType("Supplier", 0.35, "llm")
                .fuzzyType("Account", 0.40, "llm") // crisp 1.0 must win over lower fuzzy score
                .build();

        assertEquals(List.of("Account", "Customer"), new ArrayList<>(entity.typeMemberships()));
        assertEquals(1.0, entity.typeMembershipDegree("Account"), 1e-9);
        assertEquals(1.0, entity.typeMembershipDegree("Customer"), 1e-9);
        assertEquals(0.82, entity.typeMembershipDegree("highvaluecustomer"), 1e-9);
        assertEquals(0.35, entity.typeMembershipDegree("Supplier"), 1e-9);
        assertEquals(0.0, entity.typeMembershipDegree("UnknownType"), 1e-9);
        assertEquals(true, entity.hasFuzzyTypeMembership("HighValueCustomer", 0.8));
        assertFalse(entity.hasFuzzyTypeMembership("Supplier", 0.5));
        assertEquals(4, entity.fuzzyTypeMemberships().size());
    }

    @Test
    void fuzzyTypeMemberships_readLegacyBareProbabilisticMaps() {
        GraphEntity entity = GraphEntity.builder("n2")
                .type("Account")
                .attribute("ontology.typeCandidates", Map.of(
                        "Customer", 0.8d,
                        "Supplier", Map.of("confidence", 0.65d, "source", "llm")))
                .build();

        assertEquals(List.of("Account"), new ArrayList<>(entity.typeMemberships()));
        assertEquals(0.8d, entity.typeMembershipDegree("Customer"), 1e-9);
        assertEquals(0.65d, entity.typeMembershipDegree("Supplier"), 1e-9);
    }
}
