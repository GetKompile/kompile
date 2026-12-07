/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.app.subprocess;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class SpinTargetBackendResolverTest {
    @TempDir Path temp;

    @Test
    void overlaysPinnedTargetClosureAndStripsConflictingBackendJars() throws Exception {
        Path existingNative = createJar(temp.resolve("base/nd4j-native-1.0.0.jar"), "org/nd4j/native/Cpu.class");
        Path existingApi = createJar(temp.resolve("base/nd4j-api-1.0.0.jar"), "org/nd4j/linalg/api/ndarray/INDArray.class");
        Path appJar = createJar(temp.resolve("base/app.jar"), "ai/kompile/Main.class");

        Path targetDir = temp.resolve("targets/linux-x64-vulkan");
        Path targetVulkan = createJar(targetDir.resolve("nd4j-vulkan-1.0.0.jar"), "org/nd4j/vulkan/Vk.class");
        Path targetNatives = createJar(targetDir.resolve("nd4j-vulkan-linux-x86_64.jar"), "lib/libnd4jvulkan.so");

        Set<String> cp = new LinkedHashSet<>(List.of(
                existingNative.toString(), existingApi.toString(), appJar.toString()));

        var result = SpinTargetBackendResolver.applyPinnedTargetClosure(cp, Map.of(
                SpinTargetBackendResolver.ENV_TARGET, "linux-x64-vulkan",
                SpinTargetBackendResolver.ENV_TARGET_BACKEND, "nd4j-vulkan",
                SpinTargetBackendResolver.ENV_TARGET_DIR, targetDir.toString()
        ));

        assertTrue(result.applied());
        assertEquals("linux-x64-vulkan", result.targetId());
        assertEquals("nd4j-vulkan", result.backend());
        assertFalse(cp.contains(existingNative.toString()), "Conflicting backend JAR should be removed");
        assertTrue(cp.contains(existingApi.toString()), "Shared ND4J API JAR must be preserved");
        assertTrue(cp.contains(appJar.toString()));
        assertTrue(cp.contains(targetVulkan.toString()));
        assertTrue(cp.contains(targetNatives.toString()));
    }

    @Test
    void failsClosedWhenTargetDirectoryMissingOrEmpty() throws Exception {
        Set<String> cp = new LinkedHashSet<>();
        assertThrows(IllegalStateException.class, () ->
                SpinTargetBackendResolver.applyPinnedTargetClosure(cp, Map.of(
                        SpinTargetBackendResolver.ENV_TARGET, "missing",
                        SpinTargetBackendResolver.ENV_TARGET_DIR, temp.resolve("does-not-exist").toString()
                )));

        Path emptyDir = Files.createDirectory(temp.resolve("empty-target"));
        assertThrows(IllegalStateException.class, () ->
                SpinTargetBackendResolver.applyPinnedTargetClosure(cp, Map.of(
                        SpinTargetBackendResolver.ENV_TARGET, "empty",
                        SpinTargetBackendResolver.ENV_TARGET_DIR, emptyDir.toString()
                )));
    }

    private static Path createJar(Path path, String entry) throws IOException {
        Files.createDirectories(path.getParent());
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(path))) {
            out.putNextEntry(new JarEntry(entry));
            out.write(1);
            out.closeEntry();
        }
        return path;
    }
}
