/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.subprocess;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubprocessClasspathBuilderTest {

    @TempDir
    Path tempDir;

    @Test
    void expandsLoaderPathFilesAndBackendDirectories() throws Exception {
        Path runtimeJar = Files.writeString(tempDir.resolve("kompile-local-runtime.jar"), "stub");
        Path backendsDir = Files.createDirectories(tempDir.resolve("backends"));
        Path cudaJar = Files.writeString(backendsDir.resolve("nd4j-cuda-12.9.jar"), "stub");
        Path readme = Files.writeString(backendsDir.resolve("README.txt"), "ignore");

        Set<String> entries = new LinkedHashSet<>();
        SubprocessClasspathBuilder.appendLoaderPathEntries(
                "file:" + runtimeJar + "," + backendsDir,
                entries);

        assertTrue(entries.contains(runtimeJar.toAbsolutePath().normalize().toString()));
        assertTrue(entries.contains(backendsDir.toAbsolutePath().normalize().toString()));
        assertTrue(entries.contains(cudaJar.toAbsolutePath().normalize().toString()));
        assertFalse(entries.contains(readme.toAbsolutePath().normalize().toString()));
    }
}
