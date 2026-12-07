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
            // Local-only ND4J/graph-reasoning tools stay omitted without local-runtime
            assertTrue(loaderWithCi.contributionIfPresent("graph_psl").isEmpty());
            assertTrue(loaderWithCi.contributionIfPresent("graph_reasoning_query").isEmpty());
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
}
