/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class KompileLocalServingSpinIsolationTest {
    @TempDir Path tempDir;

    @Test
    void spinIsolatedModeIgnoresHostModelsAndResolvesBundledSpinRuntimeModels() throws Exception {
        Path spinInstall = Files.createDirectories(tempDir.resolve("spin-runtime"));
        Path hostKompileHome = Files.createDirectories(tempDir.resolve("host-kompile"));
        Path hostModelDir = Files.createDirectories(hostKompileHome.resolve("models/chat"));
        Files.writeString(hostModelDir.resolve("host-only-model.sdz"), "host");
        Files.writeString(hostModelDir.resolve("tokenizer.json"), "{}");

        // Outside spin isolation, the host kompileHome model is discovered.
        var hostResolved = KompileLocalServingBootstrap.resolveModel(
                "host-only-model", spinInstall, hostKompileHome, Map.of());
        assertEquals(hostModelDir.resolve("host-only-model.sdz"), hostResolved.modelPath());

        // Inside spin isolation, host kompileHome models are ignored and resolution fails closed.
        assertThrows(IOException.class, () -> KompileLocalServingBootstrap.resolveModel(
                "host-only-model", spinInstall, hostKompileHome, Map.of("KOMPILE_SPIN_ISOLATED", "true")));

        // A model bundled inside the spin runtime installHome still resolves cleanly.
        Path spinModelDir = Files.createDirectories(spinInstall.resolve("models/chat"));
        Path spinModel = Files.writeString(spinModelDir.resolve("spin-bundled.sdz"), "spin");
        Files.writeString(spinModelDir.resolve("tokenizer.json"), "{}");
        var spinResolved = KompileLocalServingBootstrap.resolveModel(
                "spin-bundled", spinInstall, hostKompileHome, Map.of("KOMPILE_SPIN_ISOLATED", "true"));
        assertEquals(spinModel, spinResolved.modelPath());
    }

    @Test
    void explicitProjectModelWinsOverModelEnvOverride() throws Exception {
        String originalDir = System.getProperty("user.dir");
        Path project = Files.createDirectories(tempDir.resolve("spin-project"));
        Path modelDir = Files.createDirectories(project.resolve("data/models"));
        Path projectModel = Files.writeString(modelDir.resolve("curated.sdz"), "curated");
        Files.writeString(modelDir.resolve("tokenizer.json"), "{}");
        Path envModelDir = Files.createDirectories(tempDir.resolve("env-model"));
        Path envModel = Files.writeString(envModelDir.resolve("override.sdz"), "override");
        Files.writeString(envModelDir.resolve("tokenizer.json"), "{}");
        Files.writeString(project.resolve("kompile.project.json"), """
                {
                  "schemaVersion": 1,
                  "name": "Spin Test Project",
                  "models": [
                    {
                      "id": "curated-chat",
                      "path": "data/models/curated.sdz",
                      "metadata": {
                        "tokenizer.path": "data/models/tokenizer.json"
                      }
                    }
                  ]
                }
                """);
        System.setProperty("user.dir", project.toString());
        try {
            // Explicit project model id wins over KOMPILE_CHAT_MODEL_PATH.
            var explicitResolved = KompileLocalServingBootstrap.resolveModel(
                    "curated-chat", tempDir.resolve("empty-install"), tempDir.resolve("empty-home"),
                    Map.of(KompileLocalServingBootstrap.MODEL_ENV, envModel.toString(),
                            "KOMPILE_SPIN_ISOLATED", "true"));
            assertEquals(projectModel.toRealPath(), explicitResolved.modelPath().toRealPath());

            // Blank/default selection still falls back to KOMPILE_CHAT_MODEL_PATH when set.
            var defaultResolved = KompileLocalServingBootstrap.resolveModel(
                    "", tempDir.resolve("empty-install"), tempDir.resolve("empty-home"),
                    Map.of(KompileLocalServingBootstrap.MODEL_ENV, envModel.toString()));
            assertEquals(envModel.toRealPath(), defaultResolved.modelPath().toRealPath());
        } finally {
            System.setProperty("user.dir", originalDir);
        }
    }
}
