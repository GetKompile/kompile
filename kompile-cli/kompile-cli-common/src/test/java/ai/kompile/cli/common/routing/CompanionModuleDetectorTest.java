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
        assertEquals("contextual-intelligence", routes.get("/api/graph-ontology"));
        assertEquals("contextual-intelligence", routes.get("/api/explain"));
        assertEquals("contextual-intelligence", routes.get("/api/kb-grounding"));
        assertEquals("contextual-intelligence", routes.get("/api/fact-sheets"));
    }
}
