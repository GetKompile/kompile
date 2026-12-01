/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.KompileToolGuidance;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.graph.reasoning.community.GraphCommunitySummary;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class ProjectGraphInventoryTest {

    @TempDir
    Path tempDir;

    @Test
    void emptyWorkspaceProducesNoInventoryAndKeepsBaseGuidanceUnchanged() {
        assertEquals("", ProjectGraphInventory.renderSummary(tempDir));
        assertTrue(ProjectGraphInventory.discover(tempDir).isEmpty());

        ProjectChatContext context = ProjectChatContext.load(tempDir, SkillRegistry.empty());
        assertEquals(KompileToolGuidance.PROMPT, context.renderSystemPrompt());
        assertEquals(KompileToolGuidance.PROMPT, context.renderSystemPrompt(true));
        assertFalse(context.renderSystemPrompt(true).contains("Project Knowledge Graphs"));
    }

    @Test
    void populatedLocalKgraphIsDiscoveredAndSurfacedInProjectChatContext() throws Exception {
        Path crawlDir = tempDir.resolve("data").resolve("crawls").resolve("research-kb");
        Files.createDirectories(crawlDir);
        Path kgraphPath = crawlDir.resolve("graph.kgraph");

        UnifiedGraph graph = new UnifiedGraph().graphId("research-kb");
        graph.addEntity(GraphEntity.builder("alice")
                .type("PERSON")
                .label("Alice")
                .embedding(new double[]{1.0, 0.0, 0.0, 0.0})
                .build());
        graph.addEntity(GraphEntity.builder("acme")
                .type("ORGANIZATION")
                .label("Acme Corp")
                .embedding(new double[]{0.9, 0.1, 0.0, 0.0})
                .build());
        graph.addEntity(GraphEntity.builder("boston")
                .type("LOCATION")
                .label("Boston")
                .build());
        graph.addRelation(GraphRelation.builder("r1", "alice", "acme")
                .type("WORKS_AT").weight(0.95).confidence(0.95).directed(true).build());
        graph.addRelation(GraphRelation.builder("r2", "acme", "boston")
                .type("LOCATED_IN").weight(0.9).confidence(0.9).directed(true).build());
        graph.putArtifactText("datalog_rules",
                "[{\"head\":\"BASED_IN\",\"headArgs\":[\"?X\",\"?C\"],\"body\":["
                        + "{\"pred\":\"WORKS_AT\",\"args\":[\"?X\",\"?O\"]},"
                        + "{\"pred\":\"LOCATED_IN\",\"args\":[\"?O\",\"?C\"]}]}]");
        GraphCommunitySummary.computeAndAttach(graph);
        graph.save(kgraphPath);

        List<ProjectGraphInventory.GraphEntry> entries = ProjectGraphInventory.discover(tempDir);
        assertEquals(1, entries.size());
        ProjectGraphInventory.GraphEntry entry = entries.get(0);
        assertEquals("research-kb", entry.knowledgeBase());
        assertEquals(3, entry.entityCount());
        assertEquals(2, entry.relationCount());
        assertTrue(entry.hasPrimaryEmbeddings(), "expected dense embeddings flag");
        assertTrue(entry.communityCount() >= 1, "expected communities count");

        String rendered = ProjectGraphInventory.renderSummary(tempDir);
        assertTrue(rendered.contains("research-kb"), rendered);
        assertTrue(rendered.contains("3 entities"), rendered);
        assertTrue(rendered.contains("2 relations"), rendered);
        assertTrue(rendered.contains("embeddings"), rendered);
        assertTrue(rendered.contains("communities"), rendered);
        assertTrue(rendered.contains("graph_query"), rendered);

        ProjectChatContext context = ProjectChatContext.load(tempDir, SkillRegistry.empty());
        String systemPrompt = context.renderSystemPrompt(true);
        assertTrue(systemPrompt.contains("Project Knowledge Graphs"), systemPrompt);
        assertTrue(systemPrompt.contains("research-kb"), systemPrompt);
        // Frozen product context (workspaceInstructions=false) omits project graph inventory
        ProjectChatContext productContext = ProjectChatContext.forProduct(tempDir);
        assertFalse(productContext.renderSystemPrompt().contains("Project Knowledge Graphs"));
    }
}
