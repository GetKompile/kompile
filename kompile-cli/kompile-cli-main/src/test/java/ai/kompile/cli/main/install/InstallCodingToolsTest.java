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

import ai.kompile.cli.common.routing.CompanionModuleDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.*;

class InstallCodingToolsTest {

    @TempDir
    Path tempDir;

    @Test
    void installsExecJarLauncherAndMetadataAndIsDetected() throws Exception {
        Path fakeJar = tempDir.resolve("kompile-app-coding-tools-0.1.0-SNAPSHOT-exec.jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Main-Class", "ai.kompile.app.codingtools.CodingToolsApplication");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(fakeJar), manifest)) {
            jos.putNextEntry(new JarEntry("BOOT-INF/classes/marker.txt"));
            jos.write("ok".getBytes());
            jos.closeEntry();
        }

        Path installRoot = tempDir.resolve("install");
        int count = InstallCodingTools.installLocalArtifact(fakeJar, installRoot);
        assertEquals(2, count);
        assertTrue(Files.isRegularFile(installRoot.resolve("lib").resolve(InstallCodingTools.JAR_NAME)));
        assertTrue(Files.isRegularFile(installRoot.resolve("bin").resolve(InstallCodingTools.LAUNCHER_NAME)));
        assertTrue(Files.isRegularFile(installRoot.resolve(InstallCodingTools.INFO_FILE)));
        assertTrue(CompanionModuleDetector.isCodingToolsInstalled(List.of(installRoot)));
    }
}
