/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.common.gc;

import ai.kompile.cli.common.KompileHome;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Shared catalog of Kompile-managed caches (both under {@code ~/.kompile/cache} and external
 * runtime sibling caches such as {@code ~/.nd4j}, {@code ~/.cache/nd4j}, {@code ~/.javacpp/cache},
 * {@code ~/.cache/huggingface}, and project-local {@code .kompile/javacpp}) plus known Kompile
 * subprocess temp leftovers in {@code java.io.tmpdir}.
 *
 * <p>Used by {@link ManagedCachesGcTarget}, {@link ExternalCachesGcTarget}, {@code DiskInsights},
 * and {@code HarnessStorageWebService} so CLI and web storage surfaces never drift.
 */
public final class ManagedCacheCatalog {

    public static final String SCOPE_KOMPILE_CACHE = "kompile-cache";
    public static final String SCOPE_EXTERNAL = "external";
    public static final String SCOPE_PROJECT = "project";

    /** Known Kompile/subprocess temp prefixes created in {@code java.io.tmpdir}. */
    public static final List<String> SYSTEM_TMP_PREFIXES = List.of(
            "embedding-subprocess-javacpp-",
            "serving-subprocess-javacpp-",
            "serving-subprocess-args-",
            "ingest-args-",
            "vector-pop-args-",
            "training-args-",
            "model-init-args-",
            "kompile-restart-shell-"
    );

    public record CacheSpec(
            String id,
            String scope,
            String name,
            String label,
            String description,
            Path path,
            boolean cleanable,
            boolean regenerable) { }

    public record ClearOutcome(long reclaimedBytes, int itemsRemoved, List<String> failures) { }

    public record SystemTmpEntry(String name, Path path, boolean isDir, long sizeBytes, long lastModifiedMillis) { }

    private record KnownCacheMeta(String label, String description) { }

    private static final Map<String, KnownCacheMeta> KNOWN_KOMPILE_CACHES = new LinkedHashMap<>();

    static {
        KNOWN_KOMPILE_CACHES.put("vulkan", new KnownCacheMeta(
                "Vulkan Shader & Pipeline Cache",
                "Compiled Vulkan SPIR-V and pipeline caches (pipeline_cache, spirv_cache). Rebuilt on demand."));
        KNOWN_KOMPILE_CACHES.put("triton", new KnownCacheMeta(
                "Triton JIT Kernel Cache",
                "Compiled Triton GPU kernels and MLIR/PTX artifacts. Rebuilt on next GPU run."));
        KNOWN_KOMPILE_CACHES.put("dsp", new KnownCacheMeta(
                "DSP Plan Disk Cache",
                "Pre-compiled ND4J DynamicShapePlan graphs (dsp_plan_cache). Rebuilt during warmup."));
        KNOWN_KOMPILE_CACHES.put("pi-mcp-adapter", new KnownCacheMeta(
                "MCP Adapter Cache",
                "Cached MCP adapter runtime files."));
        KNOWN_KOMPILE_CACHES.put("lsp-check", new KnownCacheMeta(
                "LSP Check Cache",
                "Cached clangd / language-server diagnostic check overlays."));
        KNOWN_KOMPILE_CACHES.put("cds", new KnownCacheMeta(
                "JVM AppCDS Archives",
                "Class Data Sharing (.jsa) archives and recording directories."));
        KNOWN_KOMPILE_CACHES.put("pipeline-outputs", new KnownCacheMeta(
                "Pipeline Output Cache",
                "Cached intermediate outputs from Kompile pipelines."));
    }

    private ManagedCacheCatalog() {
    }

    /**
     * Resolves the effective OS user home for scanning sibling external caches ({@code ~/.nd4j},
     * {@code ~/.javacpp/cache}, {@code ~/.cache/nd4j}, {@code ~/.cache/huggingface}).
     *
     * <p>When {@code explicitUserHome} is supplied, it is always used. Otherwise, sibling user-home
     * caches are only scanned when {@code kompileHome} is the default {@link KompileHome#homeDirectory()}
     * so isolated test homes never leak or delete host user caches.
     */
    public static Path resolveUserHome(Path kompileHome, Path explicitUserHome) {
        if (explicitUserHome != null) {
            return explicitUserHome.toAbsolutePath().normalize();
        }
        if (kompileHome == null) {
            return null;
        }
        Path defaultKompileHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        Path normalized = kompileHome.toAbsolutePath().normalize();
        if (normalized.equals(defaultKompileHome)) {
            String raw = System.getProperty("user.home");
            if (raw != null && !raw.isBlank()) {
                return Path.of(raw).toAbsolutePath().normalize();
            }
        }
        return null;
    }

    /** Discovers all existing managed caches under {@code <kompileHome>/cache}. */
    public static List<CacheSpec> discoverKompileCaches(Path kompileHome) {
        if (kompileHome == null) return List.of();
        Path cacheRoot = kompileHome.toAbsolutePath().normalize().resolve("cache");
        if (!Files.isDirectory(cacheRoot, NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<CacheSpec> specs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(cacheRoot)) {
            for (Path child : stream.toList()) {
                if (Files.isSymbolicLink(child)) continue;
                String name = child.getFileName().toString();
                if (name.endsWith(".lock")) continue;
                KnownCacheMeta meta = KNOWN_KOMPILE_CACHES.get(name);
                String label = meta != null ? meta.label() : "Cache: " + name;
                String desc = meta != null
                        ? meta.description()
                        : "Managed cache entry under ~/.kompile/cache/" + name;
                specs.add(new CacheSpec(
                        "cache:" + name,
                        SCOPE_KOMPILE_CACHE,
                        name,
                        label,
                        desc,
                        child.toAbsolutePath().normalize(),
                        true,
                        true));
            }
        } catch (IOException ignored) {
            // Best effort
        }
        return specs;
    }

    /** Discovers external runtime caches under {@code userHome} and project-local caches under {@code workingDir}. */
    public static List<CacheSpec> discoverExternalCaches(Path userHome, Path workingDirectory) {
        List<CacheSpec> specs = new ArrayList<>();
        if (userHome != null) {
            Path u = userHome.toAbsolutePath().normalize();
            addIfExists(specs, new CacheSpec(
                    "ext:nd4j",
                    SCOPE_EXTERNAL,
                    ".nd4j",
                    "ND4J / OpenVINO Cache (~/.nd4j)",
                    "ND4J runtime caches including OpenVINO compiled blobs (openvino_cache) and legacy Triton cache.",
                    u.resolve(".nd4j"),
                    true,
                    true));
            addIfExists(specs, new CacheSpec(
                    "ext:nd4j-xdg",
                    SCOPE_EXTERNAL,
                    ".cache/nd4j",
                    "ND4J XDG Cache (~/.cache/nd4j)",
                    "ND4J kernel/runtime cache stored under ~/.cache/nd4j.",
                    u.resolve(".cache").resolve("nd4j"),
                    true,
                    true));
            addIfExists(specs, new CacheSpec(
                    "ext:javacpp",
                    SCOPE_EXTERNAL,
                    ".javacpp/cache",
                    "JavaCPP Native Cache (~/.javacpp/cache)",
                    "Extracted JNI native libraries cached by JavaCPP. Re-extracted automatically on next launch.",
                    u.resolve(".javacpp").resolve("cache"),
                    true,
                    true));
            addIfExists(specs, new CacheSpec(
                    "ext:huggingface",
                    SCOPE_EXTERNAL,
                    ".cache/huggingface",
                    "HuggingFace Hub Cache (~/.cache/huggingface)",
                    "Downloaded HuggingFace model and tokenizer snapshots. Re-downloaded on demand if cleared.",
                    u.resolve(".cache").resolve("huggingface"),
                    true,
                    true));
        }
        if (workingDirectory != null) {
            Path projectJavaCpp = workingDirectory.toAbsolutePath().normalize()
                    .resolve(".kompile").resolve("javacpp");
            addIfExists(specs, new CacheSpec(
                    "proj:javacpp",
                    SCOPE_PROJECT,
                    ".kompile/javacpp",
                    "Project JavaCPP Cache",
                    "Project-local JavaCPP native extraction cache under <project>/.kompile/javacpp.",
                    projectJavaCpp,
                    true,
                    true));
        }
        return specs;
    }

    /** Discovers all existing Kompile, external, and project-local managed caches. */
    public static List<CacheSpec> discoverAll(Path kompileHome, Path userHome, Path workingDirectory) {
        List<CacheSpec> all = new ArrayList<>(discoverKompileCaches(kompileHome));
        all.addAll(discoverExternalCaches(userHome, workingDirectory));
        return all;
    }

    /** Looks up a cache spec by id across Kompile-home, external, and project caches. */
    public static Optional<CacheSpec> findById(String cacheId, Path kompileHome, Path userHome, Path workingDirectory) {
        if (cacheId == null || cacheId.isBlank()) {
            return Optional.empty();
        }
        String needle = cacheId.trim();
        for (CacheSpec spec : discoverAll(kompileHome, userHome, workingDirectory)) {
            if (spec.id().equals(needle)) {
                return Optional.of(spec);
            }
        }
        return Optional.empty();
    }

    /**
     * Deletes contents of a managed cache (or a validated relative subpath inside it).
     * Never follows symlinks and skips {@code *.lock} files.
     */
    public static ClearOutcome clearCache(CacheSpec spec, String relativeSubpath, boolean dryRun) throws IOException {
        if (spec == null || !spec.cleanable()) {
            throw new IllegalArgumentException("Cache is not cleanable");
        }
        Path root = spec.path().toAbsolutePath().normalize();
        if (!Files.exists(root, NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) {
            return new ClearOutcome(0L, 0, List.of());
        }

        String normSub = normalizeRelativeSubpath(relativeSubpath);
        if (!normSub.isEmpty()) {
            Path target = root.resolve(normSub).normalize();
            if (!target.startsWith(root) || target.equals(root)) {
                throw new IllegalArgumentException("Subpath escapes cache root: " + relativeSubpath);
            }
            if (Files.isSymbolicLink(target)) {
                throw new IllegalArgumentException("Refusing to delete symbolic link: " + relativeSubpath);
            }
            if (!Files.exists(target, NOFOLLOW_LINKS)) {
                return new ClearOutcome(0L, 0, List.of());
            }
            long bytes = GcFiles.size(target);
            if (!dryRun) {
                GcFiles.delete(target);
            }
            return new ClearOutcome(bytes, 1, List.of());
        }

        if (Files.isRegularFile(root, NOFOLLOW_LINKS)) {
            long bytes = Files.size(root);
            if (!dryRun) {
                Files.deleteIfExists(root);
            }
            return new ClearOutcome(bytes, 1, List.of());
        }

        long reclaimed = 0L;
        int removed = 0;
        List<String> failures = new ArrayList<>();
        List<Path> children;
        try (Stream<Path> stream = Files.list(root)) {
            children = stream.toList();
        }
        for (Path child : children) {
            if (Files.isSymbolicLink(child)) continue;
            String name = child.getFileName().toString();
            if (name.endsWith(".lock")) continue;
            long bytes = GcFiles.size(child);
            if (!dryRun) {
                try {
                    GcFiles.delete(child);
                } catch (IOException failure) {
                    failures.add(name + ": " + failure.getMessage());
                    continue;
                }
            }
            reclaimed += bytes;
            removed++;
        }
        return new ClearOutcome(reclaimed, removed, failures);
    }

    /** Lists Kompile/subprocess leftover entries in {@code osTmpDir} matching {@link #SYSTEM_TMP_PREFIXES}. */
    public static List<SystemTmpEntry> listSystemTmpEntries(Path osTmpDir) {
        if (osTmpDir == null || !Files.isDirectory(osTmpDir, NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<SystemTmpEntry> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(osTmpDir)) {
            for (Path entry : stream.toList()) {
                if (Files.isSymbolicLink(entry)) continue;
                String name = entry.getFileName().toString();
                if (!matchesSystemTmpPrefix(name)) continue;
                try {
                    long[] st = GcFiles.stats(entry);
                    entries.add(new SystemTmpEntry(
                            name,
                            entry.toAbsolutePath().normalize(),
                            Files.isDirectory(entry, NOFOLLOW_LINKS),
                            st[0],
                            st[1]));
                } catch (IOException ignored) {
                    // Vanished or unreadable entry
                }
            }
        } catch (IOException ignored) {
            return List.of();
        }
        entries.sort(Comparator.comparingLong(SystemTmpEntry::sizeBytes).reversed()
                .thenComparing(SystemTmpEntry::name));
        return entries;
    }

    /** Deletes Kompile/subprocess leftover entries in {@code osTmpDir} older than {@code minAge}. */
    public static ClearOutcome clearSystemTmpEntries(Path osTmpDir, Duration minAge, boolean dryRun) {
        long cutoff = minAge == null || minAge.isZero() || minAge.isNegative()
                ? Long.MAX_VALUE
                : Instant.now().minus(minAge).toEpochMilli();
        long reclaimed = 0L;
        int removed = 0;
        List<String> failures = new ArrayList<>();
        for (SystemTmpEntry entry : listSystemTmpEntries(osTmpDir)) {
            if (entry.lastModifiedMillis() >= cutoff) continue;
            if (!dryRun) {
                try {
                    GcFiles.delete(entry.path());
                } catch (IOException failure) {
                    failures.add(entry.name() + ": " + failure.getMessage());
                    continue;
                }
            }
            reclaimed += entry.sizeBytes();
            removed++;
        }
        return new ClearOutcome(reclaimed, removed, failures);
    }

    public static boolean matchesSystemTmpPrefix(String name) {
        if (name == null) return false;
        for (String prefix : SYSTEM_TMP_PREFIXES) {
            if (name.startsWith(prefix)) return true;
        }
        return false;
    }

    private static void addIfExists(List<CacheSpec> out, CacheSpec spec) {
        if (Files.exists(spec.path(), NOFOLLOW_LINKS) && !Files.isSymbolicLink(spec.path())) {
            out.add(spec);
        }
    }

    private static String normalizeRelativeSubpath(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String norm = raw.trim().replace('\\', '/');
        while (norm.startsWith("/")) norm = norm.substring(1);
        while (norm.endsWith("/")) norm = norm.substring(0, norm.length() - 1);
        for (String seg : norm.split("/")) {
            if ("..".equals(seg)) {
                throw new IllegalArgumentException("Parent path segments are not allowed: " + raw);
            }
        }
        return norm;
    }
}
