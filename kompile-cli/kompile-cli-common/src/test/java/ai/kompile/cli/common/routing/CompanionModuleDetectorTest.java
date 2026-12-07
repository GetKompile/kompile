/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.cli.common.routing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CompanionModuleDetectorTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsInstalledContextualIntelligenceFromLibJarOrInfoFile() throws Exception {
        Path emptyRoot = tempDir.resolve("empty");
        Files.createDirectories(emptyRoot);
        assertFalse(CompanionModuleDetector.isContextualIntelligenceInstalled(List.of(emptyRoot)));

        Path jarRoot = tempDir.resolve("with-jar");
        Files.createDirectories(jarRoot.resolve("lib"));
        Files.writeString(jarRoot.resolve("lib").resolve(CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_JAR), "stub");
        assertTrue(CompanionModuleDetector.isContextualIntelligenceInstalled(List.of(jarRoot)));

        Path infoRoot = tempDir.resolve("with-info");
        Files.createDirectories(infoRoot);
        Files.writeString(infoRoot.resolve(CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_INFO_FILE), "{}");
        assertTrue(CompanionModuleDetector.isContextualIntelligenceInstalled(List.of(infoRoot)));

        Path compRoot = tempDir.resolve("with-component");
        Path verDir = compRoot.resolve("components")
                .resolve(CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_COMPONENT_ID)
                .resolve("0.1.0");
        Files.createDirectories(verDir);
        Files.writeString(verDir.resolve("kompile-app-contextual-intelligence-0.1.0.jar"), "stub");
        assertTrue(CompanionModuleDetector.isContextualIntelligenceInstalled(List.of(compRoot)));
    }

    @Test
    void detectsInstalledLocalRuntimeFromLibJarOrClasspath() throws Exception {
        Path emptyRoot = tempDir.resolve("lr-empty");
        Files.createDirectories(emptyRoot);
        assertFalse(CompanionModuleDetector.isLocalRuntimeInstalled(List.of(emptyRoot), false));
        assertTrue(CompanionModuleDetector.isLocalRuntimeInstalled(List.of(emptyRoot), true));

        Path jarRoot = tempDir.resolve("lr-jar");
        Files.createDirectories(jarRoot.resolve("lib"));
        Files.writeString(jarRoot.resolve("lib").resolve(CompanionModuleDetector.LOCAL_RUNTIME_JAR), "stub");
        assertTrue(CompanionModuleDetector.isLocalRuntimeInstalled(List.of(jarRoot), false));
    }

    @Test
    void resolutionPrecedencePrefersSystemPropertyThenEnvThenConfigThenRegistryThenProbe() {
        var fromProp = CompanionModuleDetector.detect(
                false, false,
                "http://127.0.0.1:9883/",
                "http://127.0.0.1:8883",
                "http://127.0.0.1:7883",
                "http://127.0.0.1:6883",
                () -> true);
        assertTrue(fromProp.contextualIntelligenceRunning());
        assertEquals("http://127.0.0.1:9883", fromProp.activeContextualIntelligenceUrl());
        assertEquals(CompanionModuleDetector.Source.SYSTEM_PROPERTY, fromProp.contextualIntelligenceSource());

        var fromEnv = CompanionModuleDetector.detect(
                false, false, null, "http://127.0.0.1:8883/", "http://127.0.0.1:7883", "http://127.0.0.1:6883", () -> true);
        assertEquals("http://127.0.0.1:8883", fromEnv.activeContextualIntelligenceUrl());
        assertEquals(CompanionModuleDetector.Source.ENVIRONMENT, fromEnv.contextualIntelligenceSource());

        var fromConfig = CompanionModuleDetector.detect(
                false, false, null, null, "http://127.0.0.1:7883/", "http://127.0.0.1:6883", () -> true);
        assertEquals("http://127.0.0.1:7883", fromConfig.activeContextualIntelligenceUrl());
        assertEquals(CompanionModuleDetector.Source.MANAGED_CONFIG, fromConfig.contextualIntelligenceSource());

        var fromRegistry = CompanionModuleDetector.detect(
                false, false, null, null, null, "http://127.0.0.1:6883/", () -> true);
        assertEquals("http://127.0.0.1:6883", fromRegistry.activeContextualIntelligenceUrl());
        assertEquals(CompanionModuleDetector.Source.MANAGED_INSTANCE, fromRegistry.contextualIntelligenceSource());

        var fromProbe = CompanionModuleDetector.detect(
                true, true, null, null, null, null, () -> true);
        assertTrue(fromProbe.contextualIntelligenceRunning());
        assertEquals(CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_DEFAULT_URL, fromProbe.activeContextualIntelligenceUrl());
        assertEquals(CompanionModuleDetector.Source.LOCAL_PROBE, fromProbe.contextualIntelligenceSource());

        // Probe is skipped when module is not installed
        var notInstalled = CompanionModuleDetector.detect(
                false, false, null, null, null, null, () -> true);
        assertFalse(notInstalled.contextualIntelligenceRunning());
        assertNull(notInstalled.activeContextualIntelligenceUrl());
        assertEquals(CompanionModuleDetector.Source.NONE, notInstalled.contextualIntelligenceSource());
        assertTrue(notInstalled.contextualIntelligenceRoutes().isEmpty());
    }

    @Test
    void buildsRouteTableAndInstalledModulesMapWhenRunning() {
        var status = CompanionModuleDetector.detect(
                true, true, null, null, null, "http://localhost:8083", () -> false);
        Map<String, Boolean> modules = status.installedModules();
        assertEquals(Boolean.TRUE, modules.get("contextual-intelligence"));
        assertEquals(Boolean.TRUE, modules.get("local-runtime"));

        Map<String, String> routes = status.contextualIntelligenceRoutes();
        assertEquals("contextual-intelligence", routes.get("/api/graph"));
        assertEquals("contextual-intelligence", routes.get("/api/graph-rag"));
        assertEquals("contextual-intelligence", routes.get("/api/graph-extraction"));
        assertEquals("contextual-intelligence", routes.get("/api/graph-ontology"));
        assertEquals("contextual-intelligence", routes.get("/api/explain"));
        assertEquals("contextual-intelligence", routes.get("/api/kb-grounding"));
        assertEquals("contextual-intelligence", routes.get("/api/fact-sheets"));
        assertEquals("contextual-intelligence", routes.get("/api/attribution"));
        assertEquals("contextual-intelligence", routes.get("/api/entity-resolution"));
        assertEquals("contextual-intelligence", routes.get("/api/events/observation"));
    }

    @Test
    void detectsCrawlManagerAndRespectsLocalVsJobPoolCrawlAuthority() throws Exception {
        Path emptyRoot = tempDir.resolve("cm-empty");
        Files.createDirectories(emptyRoot);
        assertFalse(CompanionModuleDetector.isCrawlManagerInstalled(List.of(emptyRoot)));

        Path jarRoot = tempDir.resolve("cm-jar");
        Files.createDirectories(jarRoot.resolve("lib"));
        Files.writeString(jarRoot.resolve("lib").resolve(CompanionModuleDetector.CRAWL_MANAGER_JAR), "stub");
        assertTrue(CompanionModuleDetector.isCrawlManagerInstalled(List.of(jarRoot)));

        var fromRegistry = CompanionModuleDetector.detect(
                false, false, null, null, null, null, () -> false,
                true, null, null, null, "http://localhost:8082/", () -> false);
        assertTrue(fromRegistry.crawlManagerRunning());
        assertEquals("http://localhost:8082", fromRegistry.activeCrawlManagerUrl());
        assertEquals("crawl", fromRegistry.crawlManagerRoutes().get("/api/unified-crawl"));
        assertEquals("crawl", fromRegistry.companionRoutes().get("/api/crawlers"));

        // Slim harness (no local-runtime): auto-detected Crawl Manager activates job-pool crawl tools
        assertEquals("http://localhost:8082",
                CompanionModuleDetector.resolveCrawlManagerForCli(null, false, fromRegistry));

        // Folder-local crawl (local-runtime present): background Crawl Manager does NOT hijack local crawl
        assertNull(CompanionModuleDetector.resolveCrawlManagerForCli(null, true, fromRegistry));

        // Explicit env/property override DOES route to job-pool Crawl Manager even with local-runtime
        var fromEnv = CompanionModuleDetector.detect(
                false, true, null, null, null, null, () -> false,
                true, null, "http://127.0.0.1:9082/", null, null, () -> false);
        assertEquals("http://127.0.0.1:9082",
                CompanionModuleDetector.resolveCrawlManagerForCli(null, true, fromEnv));

        // Explicit --url always wins over companion auto-detection
        assertNull(CompanionModuleDetector.resolveCrawlManagerForCli("http://localhost:8080", false, fromEnv));
    }
}
