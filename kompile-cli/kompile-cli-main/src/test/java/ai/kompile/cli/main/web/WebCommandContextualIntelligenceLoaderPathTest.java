/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebCommandContextualIntelligenceLoaderPathTest {

    @TempDir
    Path tempDir;

    @Test
    void prefersInstalledLocalRuntimeWithoutCallingFallback() throws Exception {
        Path libDir = Files.createDirectories(tempDir.resolve("lib"));
        Path localRuntime = Files.writeString(libDir.resolve("kompile-local-runtime.jar"), "stub");
        Path backendsDir = Files.createDirectories(libDir.resolve("backends"));

        AtomicBoolean fallbackCalled = new AtomicBoolean(false);
        String loaderPath = WebCommand.resolveContextualIntelligenceLoaderPath(
                tempDir.toFile(),
                preferCuda -> {
                    fallbackCalled.set(true);
                    return List.of(Path.of("/should/not/be/used.jar"));
                });

        assertFalse(fallbackCalled.get(), "Installed local-runtime/backends must win without mixing roots");
        assertEquals(
                localRuntime.toAbsolutePath() + "," + backendsDir.toAbsolutePath(),
                loaderPath);
    }

    @Test
    void fallsBackToStandaloneBackendResolverUsingDistInfoPreference() throws Exception {
        Files.createDirectories(tempDir.resolve("lib"));
        Files.writeString(tempDir.resolve(".dist-info.json"), """
                {
                  "backendProfile": "cuda-12.9",
                  "backend": "nd4j-cuda-12.9"
                }
                """);

        Path jar1 = tempDir.resolve("nd4j-cuda-12.9.jar");
        Path jar2 = tempDir.resolve("nd4j-cuda-12.9-linux-x86_64.jar");
        AtomicReference<Boolean> seenPreferCuda = new AtomicReference<>();

        String loaderPath = WebCommand.resolveContextualIntelligenceLoaderPath(
                tempDir.toFile(),
                preferCuda -> {
                    seenPreferCuda.set(preferCuda);
                    return List.of(jar1, jar2);
                });

        assertEquals(Boolean.TRUE, seenPreferCuda.get());
        assertEquals(jar1.toAbsolutePath() + "," + jar2.toAbsolutePath(), loaderPath);
    }

    @Test
    void detectsCpuPreferenceFromDistInfo() throws Exception {
        Files.writeString(tempDir.resolve(".dist-info.json"), """
                {
                  "backendProfile": "cpu",
                  "backend": "nd4j-native"
                }
                """);

        assertFalse(WebCommand.prefersCudaBackend(tempDir.toFile()));
        assertTrue(WebCommand.prefersCudaBackend(tempDir.resolve("missing").toFile()));
    }
}
