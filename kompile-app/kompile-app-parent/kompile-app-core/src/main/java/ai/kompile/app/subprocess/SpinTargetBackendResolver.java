/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.app.subprocess;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;

/**
 * Target-closure backend classpath overlay for curated Kompile spins.
 *
 * <p>When a spin selects a pinned target closure ({@code KOMPILE_SPIN_TARGET_DIR} +
 * {@code KOMPILE_SPIN_TARGET_BACKEND}), this resolver overlays ONLY that target's
 * bundled JARs and strips conflicting ND4J backend JARs without ever falling back to
 * a host Maven repository.</p>
 */
public final class SpinTargetBackendResolver {
    private static final Logger logger = LoggerFactory.getLogger(SpinTargetBackendResolver.class);

    public static final String ENV_TARGET = "KOMPILE_SPIN_TARGET";
    public static final String ENV_TARGET_BACKEND = "KOMPILE_SPIN_TARGET_BACKEND";
    public static final String ENV_TARGET_DIR = "KOMPILE_SPIN_TARGET_DIR";
    public static final String ENV_SPIN_ISOLATED = "KOMPILE_SPIN_ISOLATED";

    private static final String NDARRAY_API_CLASS = "org/nd4j/linalg/api/ndarray/INDArray.class";

    public record TargetOverlayResult(
            boolean applied,
            String targetId,
            String backend,
            Path targetDirectory,
            List<String> addedJars,
            List<String> removedEntries,
            String reason
    ) { }

    private SpinTargetBackendResolver() { }

    /**
     * Apply a pinned spin target closure to {@code classpathEntries} when {@code KOMPILE_SPIN_TARGET_DIR}
     * is present in {@code environment}. Returns an unapplied no-op result when no target directory is configured.
     */
    public static TargetOverlayResult applyPinnedTargetClosure(Set<String> classpathEntries,
                                                               Map<String, String> environment) {
        if (classpathEntries == null || environment == null) {
            return new TargetOverlayResult(false, null, null, null, List.of(), List.of(), "No environment");
        }
        String targetDirValue = environment.get(ENV_TARGET_DIR);
        if (targetDirValue == null || targetDirValue.isBlank()) {
            return new TargetOverlayResult(false, environment.get(ENV_TARGET),
                    environment.get(ENV_TARGET_BACKEND), null, List.of(), List.of(),
                    "No KOMPILE_SPIN_TARGET_DIR configured");
        }
        String targetId = environment.getOrDefault(ENV_TARGET, "pinned-target");
        String backend = environment.getOrDefault(ENV_TARGET_BACKEND, "custom");
        Path targetDir = Path.of(targetDirValue).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(targetDir) || !Files.isDirectory(targetDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Spin target closure directory is missing or invalid: " + targetDir);
        }

        List<Path> targetJars = collectTargetJars(targetDir);
        if (targetJars.isEmpty()) {
            throw new IllegalStateException("Spin target closure '" + targetId + "' (" + backend
                    + ") contains no JARs under " + targetDir + "; refusing silent fallback");
        }

        List<String> removed = new ArrayList<>();
        Iterator<String> it = classpathEntries.iterator();
        while (it.hasNext()) {
            String entry = it.next();
            if (!entry.endsWith(".jar")) continue;
            Path jarPath = Path.of(entry);
            if (isConflictingBackendJar(jarPath)) {
                removed.add(entry);
                it.remove();
            }
        }

        // Put target closure JARs ahead of remaining classpath entries so pinned target classes win.
        Set<String> reordered = new LinkedHashSet<>();
        List<String> added = new ArrayList<>();
        for (Path jar : targetJars) {
            String normalized = jar.toString();
            reordered.add(normalized);
            added.add(jar.getFileName().toString());
        }
        reordered.addAll(classpathEntries);
        classpathEntries.clear();
        classpathEntries.addAll(reordered);

        logger.info("[SPIN-TARGET] Applied pinned target '{}' (backend={}) from {}: +{} jar(s), -{} conflicting backend jar(s)",
                targetId, backend, targetDir, added.size(), removed.size());
        return new TargetOverlayResult(true, targetId, backend, targetDir,
                List.copyOf(added), List.copyOf(removed),
                "Pinned spin target closure applied");
    }

    private static List<Path> collectTargetJars(Path targetDir) {
        List<Path> jars = new ArrayList<>();
        try (var stream = Files.walk(targetDir, 3)) {
            stream.filter(path -> !Files.isSymbolicLink(path)
                            && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                            && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted()
                    .forEach(jars::add);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to scan spin target closure " + targetDir + ": " + e.getMessage(), e);
        }
        return jars;
    }

    private static boolean isConflictingBackendJar(Path jarPath) {
        String name = jarPath.getFileName().toString().toLowerCase(Locale.ROOT);
        boolean looksLikeBackend = name.startsWith("nd4j-native")
                || name.startsWith("nd4j-cuda")
                || name.startsWith("nd4j-vulkan")
                || name.startsWith("nd4j-zluda")
                || name.startsWith("nd4j-hexagon")
                || name.startsWith("nd4j-metal")
                || name.startsWith("nd4j-tpu");
        if (!looksLikeBackend) return false;
        // Never strip a fat/shared application JAR carrying ND4J API classes.
        return !jarContainsEntry(jarPath, NDARRAY_API_CLASS);
    }

    private static boolean jarContainsEntry(Path jarPath, String entryName) {
        if (!Files.isRegularFile(jarPath)) return false;
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            return jar.getJarEntry(entryName) != null;
        } catch (IOException e) {
            return false;
        }
    }
}
