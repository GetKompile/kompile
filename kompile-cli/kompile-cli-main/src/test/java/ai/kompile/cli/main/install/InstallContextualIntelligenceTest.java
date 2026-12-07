/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.install;

import ai.kompile.cli.main.install.registry.ComponentRegistry;
import ai.kompile.cli.main.sync.SyncCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstallContextualIntelligenceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void installLocalJar_stagesJarLauncherAndMetadata(@TempDir Path tempDir) throws IOException {
        Path jar = createMinimalJar(tempDir.resolve("kompile-app-contextual-intelligence-0.1.0-SNAPSHOT-exec.jar"));
        Path installRoot = tempDir.resolve("install");

        int staged = InstallContextualIntelligence.installLocalArtifact(jar, installRoot);

        assertEquals(2, staged);
        Path installedJar = installRoot.resolve("lib").resolve(InstallContextualIntelligence.JAR_NAME);
        Path launcher = installRoot.resolve("bin").resolve(InstallContextualIntelligence.LAUNCHER_NAME);
        Path infoFile = installRoot.resolve(InstallContextualIntelligence.INFO_FILE);

        assertTrue(Files.isRegularFile(installedJar));
        assertTrue(Files.isRegularFile(launcher));
        assertTrue(Files.readString(launcher, StandardCharsets.UTF_8).contains("-Dloader.path="));
        assertTrue(Files.isRegularFile(infoFile));

        JsonNode info = MAPPER.readTree(infoFile.toFile());
        assertEquals("kompile-app-contextual-intelligence", info.path("component").asText());
        assertEquals(8083, info.path("defaultPort").asInt());
        assertFalse(info.path("sha256").asText().isBlank());
    }

    @Test
    void installOverlayZip_extractsJarAndLauncherAndPreservesExistingFiles(@TempDir Path tempDir) throws IOException {
        Path installRoot = tempDir.resolve("install");
        Files.createDirectories(installRoot.resolve("lib"));
        Path existingCliJar = installRoot.resolve("lib/kompile-cli.jar");
        Files.writeString(existingCliJar, "existing-cli-payload", StandardCharsets.UTF_8);

        Path jar = createMinimalJar(tempDir.resolve("app.jar"));
        Path zip = tempDir.resolve("kompile-dist-0.1.0-SNAPSHOT-contextual-intelligence-any.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            zos.putNextEntry(new ZipEntry("kompile-dist-0.1.0-SNAPSHOT-contextual-intelligence-any/lib/"
                    + InstallContextualIntelligence.JAR_NAME));
            zos.write(Files.readAllBytes(jar));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("kompile-dist-0.1.0-SNAPSHOT-contextual-intelligence-any/bin/"
                    + InstallContextualIntelligence.LAUNCHER_NAME));
            zos.write("#!/usr/bin/env bash\necho ci\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        int staged = InstallContextualIntelligence.installLocalArtifact(zip, installRoot);

        assertEquals(2, staged);
        assertEquals("existing-cli-payload", Files.readString(existingCliJar, StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(installRoot.resolve("lib").resolve(InstallContextualIntelligence.JAR_NAME)));
        assertTrue(Files.isRegularFile(installRoot.resolve("bin").resolve(InstallContextualIntelligence.LAUNCHER_NAME)));
    }

    @Test
    void registryCatalogAndSync_recognizeContextualIntelligenceAsBackendAgnostic() {
        ComponentRegistry registry = new ComponentRegistry();
        var descriptor = registry.getComponent(ComponentRegistry.KOMPILE_APP_CONTEXTUAL_INTELLIGENCE).orElseThrow();
        assertNotNull(descriptor);
        assertEquals(java.util.Optional.of(8083), descriptor.getDefaultPort());
        assertEquals("kompile-app-contextual-intelligence", descriptor.getArtifactId());

        assertEquals(ArtifactSourceCatalog.KIND_CONTEXTUAL_INTELLIGENCE,
                ArtifactSourceCatalog.normalizeKind("contextual-intelligence"));
        assertTrue(SyncCatalog.isArtifact(SyncCatalog.ARTIFACT_CONTEXTUAL_INTELLIGENCE));
        assertFalse(SyncCatalog.isBackendCoupledArtifact(SyncCatalog.ARTIFACT_CONTEXTUAL_INTELLIGENCE));
    }

    private static Path createMinimalJar(Path target) throws IOException {
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(target))) {
            jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            jos.write("Manifest-Version: 1.0\nStart-Class: ai.kompile.app.contextualintelligence.ContextualIntelligenceApplication\n"
                    .getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return target;
    }
}
