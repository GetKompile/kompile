/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GraphRuleBookAuditorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void calibratedUncertaintyFlagsBorderlineVerdict() {
        GraphRuleBookAuditor.UncertaintySummary summary = GraphRuleBookAuditor.assess(
                "SUPPORTED", 0.54, 0.54, 0.50, 0.42, 0.14, 0.44);

        assertTrue(summary.borderline(), "margin +0.04 and u=0.44 must be marked borderline");
        assertEquals(0.04, summary.marginToThreshold(), 1e-6);
        assertEquals(0.44, summary.epistemicUncertainty(), 1e-6);
        assertTrue(summary.formatBlock().contains("BORDERLINE"));
        assertTrue(summary.recommendation().contains("preserve probabilistic uncertainty"));
    }

    @Test
    void calibratedUncertaintyMarksDecisiveVerdictClearly() {
        GraphRuleBookAuditor.UncertaintySummary summary = GraphRuleBookAuditor.assess(
                "SUPPORTED", 0.94, 0.94, 0.50, 0.88, 0.02, 0.10);

        assertFalse(summary.borderline(), "margin +0.44 and u=0.10 must be decisive");
        assertEquals(0.44, summary.marginToThreshold(), 1e-6);
        assertTrue(summary.formatBlock().contains("DECISIVE"));
    }

    @Test
    void fusedUncertaintyElevatesOnCrossModalityDisagreement() {
        GraphRuleBookAuditor.UncertaintySummary conflicted =
                GraphRuleBookAuditor.assessFused(0.72, List.of(0.95, 0.20), 0.50);

        assertTrue(conflicted.borderline(), "0.75 spread across modalities must flag borderline");
        assertEquals(0.75, conflicted.epistemicUncertainty(), 1e-6);
    }

    @Test
    void induceAndAuditFindsMissingRelationCardinalityAndTargetTypeAnomalies() {
        UnifiedGraph graph = new UnifiedGraph().graphId("catalog-test");

        // 9 normal SKU products + 1 anomalous SKU missing hasPrice, plus 1 with duplicate hasPrice
        // and 1 pointing to a Supplier instead of a Price node.
        graph.addEntity(GraphEntity.builder("sup-1").type("Supplier").label("Acme Supply").build());

        for (int i = 1; i <= 10; i++) {
            String skuId = "sku-" + i;
            String priceId = "price-" + i;
            graph.addEntity(GraphEntity.builder(skuId).type("Product").label("Widget-" + i).build());
            graph.addEntity(GraphEntity.builder(priceId).type("Price").label("$" + (10 * i)).build());

            if (i != 10) {
                graph.addRelation(GraphRelation.builder("rel-p-" + i, skuId, priceId)
                        .type("hasPrice").weight(1.0).build());
            }
            if (i == 9) {
                // Cardinality violation (>1 hasPrice) + target type violation (points to Supplier)
                graph.addRelation(GraphRelation.builder("rel-p-bad-9", skuId, "sup-1")
                        .type("hasPrice").weight(1.0).build());
            }
        }

        GraphRuleBookAuditor.AuditReport report = GraphRuleBookAuditor.induceAndAudit(graph);

        assertTrue(report.hasAnomalies());
        assertTrue(report.rules().stream().anyMatch(
                r -> r.kind() == GraphRuleBookAuditor.RuleKind.REQUIRED_RELATION
                        && "Product".equals(r.entityType()) && "hasPrice".equals(r.relationType())));
        assertTrue(report.rules().stream().anyMatch(
                r -> r.kind() == GraphRuleBookAuditor.RuleKind.MAX_CARDINALITY
                        && "Product".equals(r.entityType()) && "hasPrice".equals(r.relationType())));
        assertTrue(report.rules().stream().anyMatch(
                r -> r.kind() == GraphRuleBookAuditor.RuleKind.EXPECTED_TARGET_TYPE
                        && "Product".equals(r.entityType()) && "Price".equals(r.expectedTargetType())));

        // sku-10 missing hasPrice
        assertTrue(report.anomalies().stream().anyMatch(
                a -> "sku-10".equals(a.entityId())
                        && a.rule().kind() == GraphRuleBookAuditor.RuleKind.REQUIRED_RELATION
                        && a.explanation().contains("missing required outgoing relation 'hasPrice'")));

        // sku-9 has 2 hasPrice relations and points to Supplier
        assertTrue(report.anomalies().stream().anyMatch(
                a -> "sku-9".equals(a.entityId())
                        && a.rule().kind() == GraphRuleBookAuditor.RuleKind.MAX_CARDINALITY
                        && a.explanation().contains("found 2 'hasPrice' relations")));
        assertTrue(report.anomalies().stream().anyMatch(
                a -> "sku-9".equals(a.entityId())
                        && a.rule().kind() == GraphRuleBookAuditor.RuleKind.EXPECTED_TARGET_TYPE
                        && a.explanation().contains("Acme Supply:Supplier")));

        ObjectNode json = report.toJson(MAPPER);
        assertEquals(report.anomalies().size(), json.path("anomalyCount").asInt());
        assertTrue(report.formatMarkdown().contains("Rule-book anomaly audit"));
    }

    @Test
    void explicitRuleBookAuditsCleanGraphWithZeroAnomalies() {
        UnifiedGraph graph = new UnifiedGraph().graphId("clean-test");
        graph.addEntity(GraphEntity.builder("p1").type("Person").label("Alice").build());
        graph.addEntity(GraphEntity.builder("c1").type("Company").label("Kompile").build());
        graph.addRelation(GraphRelation.builder("r1", "p1", "c1").type("worksFor").weight(1.0).build());

        List<GraphRuleBookAuditor.RuleSpec> rules = List.of(
                GraphRuleBookAuditor.RuleSpec.requiredRelation("Person", "worksFor"),
                GraphRuleBookAuditor.RuleSpec.maxCardinality("Person", "worksFor", 1),
                GraphRuleBookAuditor.RuleSpec.expectedTargetType("Person", "worksFor", "Company"));

        GraphRuleBookAuditor.AuditReport report = GraphRuleBookAuditor.audit(graph, rules);
        assertFalse(report.hasAnomalies());
        assertEquals(3, report.rules().size());
        assertEquals(0, report.anomalies().size());
    }
}
