/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.cli.main.extensions;

import ai.kompile.cli.common.routing.CompanionModuleDetector;
import ai.kompile.cli.main.extensions.tools.ToolExtensionContext;
import ai.kompile.cli.main.extensions.tools.ToolExtensionLoader;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ContextualIntelligenceModuleDetectionTest {

    @TempDir
    Path tempDir;

    @Test
    void remoteOnlyHarnessActivatesBuiltinGraphToolsWhenContextualIntelligenceIsDetected() {
        String prevRemoteOnly = System.getProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY);
        try {
            System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, "true");
            assertFalse(InstalledCliExtensions.isLocalRuntimePresent());

            // Without contextual-intelligence URL, builtin.graph stays inactive in slim harness mode
            ToolExtensionContext withoutCi = new ToolExtensionContext(
                    new ObjectMapper(), null, null, null, null,
                    tempDir, ToolExtensionContext.Surface.MCP);
            ToolExtensionLoader loaderWithoutCi = ToolExtensionLoader.builtins(withoutCi);
            assertTrue(loaderWithoutCi.contributionIfPresent("ask_graph_explain").isEmpty());
            assertTrue(loaderWithoutCi.contributionIfPresent("graph_reason").isEmpty());

            // With detected contextual-intelligence URL, builtin.graph activates over pure-JDK HTTP
            ToolExtensionContext withCi = new ToolExtensionContext(
                    new ObjectMapper(), null, null, null, "http://localhost:8083",
                    tempDir, ToolExtensionContext.Surface.MCP);
            assertEquals("http://localhost:8083", withCi.effectiveGraphAppBaseUrl());
            assertEquals("http://localhost:8083", withCi.effectiveGraphServiceBaseUrl());

            ToolExtensionLoader loaderWithCi = ToolExtensionLoader.builtins(withCi);
            assertTrue(loaderWithCi.contributionIfPresent("ask_graph_explain").isPresent());
            assertTrue(loaderWithCi.contributionIfPresent("ask_graph_explain_fused").isPresent());
            assertTrue(loaderWithCi.contributionIfPresent("ask_graph_verify").isPresent());
            assertTrue(loaderWithCi.contributionIfPresent("graph_reason").isPresent());
            assertTrue(loaderWithCi.contributionIfPresent("knowledge_graph").isPresent());
            // Remote HTTP graph_psl is now available against Contextual Intelligence
            assertTrue(loaderWithCi.contributionIfPresent("graph_psl").isPresent());
            assertTrue(loaderWithCi.contributionIfPresent("graph_extraction").isPresent());
            assertTrue(loaderWithCi.contributionIfPresent("graph_search").isPresent());
            assertTrue(loaderWithCi.contributionIfPresent("ask_graph_mebn").isPresent());
            assertTrue(loaderWithCi.contributionIfPresent("graph_bayes").isPresent());
            // Local-only ND4J/graph-reasoning tool and full-app-only RAG tools stay omitted without local-runtime/baseUrl
            assertTrue(loaderWithCi.contributionIfPresent("graph_reasoning_query").isEmpty());
            assertTrue(loaderWithCi.contributionIfPresent("rag_search").isEmpty());
            assertTrue(loaderWithCi.contributionIfPresent("knowledge_search").isEmpty());
        } finally {
            if (prevRemoteOnly == null) System.clearProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY);
            else System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, prevRemoteOnly);
        }
    }

    @Test
    void cliResolutionPolicyRespectsExplicitUrlAndLocalRuntimeAuthority() {
        var fromRegistry = new CompanionModuleDetector.Status(
                true, true, "http://localhost:8083", CompanionModuleDetector.Source.MANAGED_INSTANCE, false);
        var fromProp = new CompanionModuleDetector.Status(
                true, true, "http://127.0.0.1:9083", CompanionModuleDetector.Source.SYSTEM_PROPERTY, true);

        // Slim harness (no local-runtime): auto-detected running instance activates immediately
        assertEquals("http://localhost:8083",
                CompanionModuleDetector.resolveContextualIntelligenceForCli(null, false, fromRegistry));

        // Explicit --url always wins over companion auto-detection
        assertNull(CompanionModuleDetector.resolveContextualIntelligenceForCli(
                "http://localhost:8080", false, fromRegistry));

        // Full local-runtime: discovered managed instance does not hijack project-local graph
        assertNull(CompanionModuleDetector.resolveContextualIntelligenceForCli(null, true, fromRegistry));

        // Full local-runtime: explicit system property / env / managed config DOES override
        assertEquals("http://127.0.0.1:9083",
                CompanionModuleDetector.resolveContextualIntelligenceForCli(null, true, fromProp));
    }

    @Test
    void optionalToolAvailabilityMentionsContextualIntelligenceForGraphTools() {
        String msg = OptionalToolAvailability.unavailableMessage("ask_graph_explain").orElseThrow();
        assertTrue(msg.toLowerCase().contains("contextual intelligence")
                || msg.toLowerCase().contains("contextual-intelligence"),
                "Expected actionable Contextual Intelligence guidance in: " + msg);
    }

    @Test
    void contextualIntelligenceGuidanceEmitsOnlyWhenLogicToolsAreActive() {
        assertEquals("",
                ai.kompile.cli.main.chat.agent.ContextualIntelligenceGuidance.forActiveTools(
                        java.util.List.of("read", "write", "grep"), "http://localhost:8083"));

        String guidance = ai.kompile.cli.main.chat.agent.ContextualIntelligenceGuidance.forActiveTools(
                java.util.List.of("read", "graph_search", "ask_graph_verify", "graph_psl"),
                "http://localhost:8083");
        assertTrue(guidance.contains("graph_search"), guidance);
        assertTrue(guidance.contains("ask_graph_verify"), guidance);
        assertTrue(guidance.contains("graph_psl"), guidance);
        assertTrue(guidance.contains("http://localhost:8083"), guidance);
    }

    @Test
    void remoteOnlyHarnessActivatesJobPoolCrawlToolsWhenCrawlManagerIsDetected() {
        String prevRemoteOnly = System.getProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY);
        try {
            System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, "true");
            assertFalse(InstalledCliExtensions.isLocalRuntimePresent());

            ToolExtensionContext withCrawl = new ToolExtensionContext(
                    new ObjectMapper(), null, null, "http://localhost:8082", null,
                    tempDir, ToolExtensionContext.Surface.MCP);
            ToolExtensionLoader loader = ToolExtensionLoader.builtins(withCrawl);
            assertTrue(loader.contributionIfPresent("crawl_source").isPresent());
            assertTrue(loader.contributionIfPresent("crawl_documents").isPresent());
            assertTrue(loader.contributionIfPresent("crawl_discover").isPresent());
            assertTrue(loader.contributionIfPresent("crawl_control").isPresent());
            assertTrue(loader.contributionIfPresent("crawl_result").isPresent());
            // Without CI URL, graph tools remain inactive
            assertTrue(loader.contributionIfPresent("ask_graph_verify").isEmpty());

            String crawlHint = OptionalToolAvailability.unavailableMessage("crawl_source").orElseThrow();
            assertTrue(crawlHint.contains("folder-local crawl"), crawlHint);
            assertTrue(crawlHint.contains("Crawl Manager"), crawlHint);
        } finally {
            if (prevRemoteOnly == null) System.clearProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY);
            else System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, prevRemoteOnly);
        }
    }
}
