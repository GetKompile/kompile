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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Shared discovery and safe removal logic for managed Kompile companion component overlays
 * ({@code local-runtime}, {@code contextual-intelligence}, {@code coding-tools},
 * {@code crawl-manager}, {@code model-staging}, {@code pipeline-serving}).
 */
public final class CompanionOverlayManager {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    public record ComponentSpec(
            String id,
            String description,
            String infoFileName,
            List<String> fallbackFiles,
            List<String> fallbackDirs,
            List<String> distInfoComponentKeys,
            String componentRegistryId) {
    }

    public record BaseDistributionInfo(
            Path installRoot,
            boolean present,
            String version,
            String variant,
            String platform,
            String backendProfile,
            String distributionClassifier) {
    }

    public record InstalledComponentInfo(
            String id,
            String description,
            boolean installed,
            String source,
            String version,
            String platform,
            String backendProfile,
            String distributionClassifier,
            int managedFileCount,
            long estimatedBytes) {
    }

    public record InstallSummary(
            BaseDistributionInfo base,
            List<InstalledComponentInfo> components) {
    }

    public record UninstallResult(
            String componentId,
            boolean dryRun,
            List<String> removedPaths,
            List<String> preservedSharedPaths,
            boolean baseMetadataUpdated) {
    }

    private static final List<ComponentSpec> SPECS = List.of(
            new ComponentSpec(
                    "local-runtime",
                    "Local ML, ND4J backend, dense embeddings, graph reasoning, and local serving",
                    ".local-runtime-info.json",
                    List.of(
                            "lib/kompile-local-runtime.jar",
                            "lib/kompile-model-serving.jar",
                            "lib/kompile-pipeline-serving.jar"),
                    List.of("lib/backends"),
                    List.of("local-runtime", "localRuntime", "kompile-local-runtime"),
                    "kompile-local-runtime"),
            new ComponentSpec(
                    "contextual-intelligence",
                    "Standalone Graphs, Ontologies, Reasoning & QA app (:8083)",
                    ".contextual-intelligence-info.json",
                    List.of(
                            "lib/kompile-contextual-intelligence.jar",
                            "bin/kompile-contextual-intelligence",
                            "bin/kompile-contextual-intelligence.cmd"),
                    List.of(),
                    List.of("contextual-intelligence", "contextualIntelligence", "kompile-contextual-intelligence"),
                    "kompile-app-contextual-intelligence"),
            new ComponentSpec(
                    "coding-tools",
                    "Standalone PR/Diff/Draft Reviewer & Code Explorer app (:8084)",
                    ".coding-tools-info.json",
                    List.of(
                            "lib/kompile-coding-tools.jar",
                            "bin/kompile-coding-tools",
                            "bin/kompile-coding-tools.cmd"),
                    List.of(),
                    List.of("coding-tools", "codingTools", "kompile-coding-tools"),
                    "kompile-app-coding-tools"),
            new ComponentSpec(
                    "kourier",
                    "Standalone Kourier multi-peer scheduling, calendar & shared inbox app (:8085)",
                    ".kourier-info.json",
                    List.of(
                            "lib/kompile-kourier.jar",
                            "bin/kompile-kourier",
                            "bin/kompile-kourier.cmd"),
                    List.of(),
                    List.of("kourier", "kompile-kourier"),
                    "kompile-app-kourier"),
            new ComponentSpec(
                    "crawl-manager",
                    "Standalone Crawl Manager app (:8082)",
                    ".crawl-manager-info.json",
                    List.of(
                            "lib/kompile-crawl-manager.jar",
                            "bin/kompile-crawl-manager",
                            "bin/kompile-crawl-manager.cmd"),
                    List.of(),
                    List.of("crawl-manager", "crawlManager", "kompile-crawl-manager"),
                    "kompile-app-crawl-manager"),
            new ComponentSpec(
                    "model-staging",
                    "Standalone Model Staging service (:8090)",
                    ".model-staging-info.json",
                    List.of(
                            "lib/kompile-model-staging.jar",
                            "bin/kompile-model-staging",
                            "bin/kompile-model-staging.cmd"),
                    List.of(),
                    List.of("model-staging", "modelStaging", "kompile-model-staging"),
                    "kompile-model-staging"),
            new ComponentSpec(
                    "pipeline-serving",
                    "Standalone Pipeline Serving worker",
                    ".pipeline-serving-info.json",
                    List.of(
                            "lib/kompile-pipeline-serving.jar",
                            "bin/kompile-pipeline-serving",
                            "bin/kompile-pipeline-serving.cmd"),
                    List.of(),
                    List.of("pipeline-serving", "pipelineServing", "kompile-pipeline-serving"),
                    "kompile-pipeline-serving")
    );

    private static final Map<String, ComponentSpec> SPECS_BY_ID;
    static {
        Map<String, ComponentSpec> byId = new LinkedHashMap<>();
        for (ComponentSpec spec : SPECS) {
            byId.put(spec.id(), spec);
        }
        SPECS_BY_ID = Map.copyOf(byId);
    }

    private static final Set<String> BASE_METADATA_PATHS = Set.of(
            ".version", ".variant", ".dist-info.json", "manifest.sha256");

    private CompanionOverlayManager() {
    }

    public static List<ComponentSpec> allSpecs() {
        return SPECS;
    }

    public static List<String> supportedIds() {
        return SPECS.stream().map(ComponentSpec::id).toList();
    }

    public static String normalizeComponentId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Component name must not be blank.");
        }
        String token = raw.trim().toLowerCase(Locale.ROOT);
        if (token.startsWith("kompile-app-")) {
            token = token.substring("kompile-app-".length());
        } else if (token.startsWith("kompile-")) {
            token = token.substring("kompile-".length());
        }
        if ("staging".equals(token)) {
            token = "model-staging";
        } else if ("code-review".equals(token)) {
            token = "coding-tools";
        } else if ("schedule-inbox".equals(token) || "inbox".equals(token)) {
            token = "kourier";
        }
        if (!SPECS_BY_ID.containsKey(token)) {
            throw new IllegalArgumentException("Unknown component '" + raw.trim()
                    + "' (supported: " + String.join(", ", supportedIds()) + ").");
        }
        return token;
    }

    public static Path defaultInstallRoot() {
        return KompileHome.installDirectory().toPath().toAbsolutePath().normalize();
    }

    public static InstallSummary inspect(Path installRoot) throws IOException {
        Path root = installRoot.toAbsolutePath().normalize();
        BaseDistributionInfo base = readBaseInfo(root);
        Set<String> baseManagedPaths = readManifestPaths(root.resolve("manifest.sha256"));
        Map<String, Set<String>> overlayManifests = readAllOverlayManifests(root);
        List<InstalledComponentInfo> components = new ArrayList<>();
        for (ComponentSpec spec : SPECS) {
            components.add(inspectComponent(root, spec, baseManagedPaths,
                    otherOverlayPaths(overlayManifests, spec.id())));
        }
        return new InstallSummary(base, List.copyOf(components));
    }

    public static UninstallResult uninstall(Path installRoot, String rawComponentName, boolean dryRun)
            throws IOException {
        String id = normalizeComponentId(rawComponentName);
        ComponentSpec spec = SPECS_BY_ID.get(id);
        Path root = installRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("Installation directory does not exist: " + root);
        }
        Path realRoot = root.toRealPath();
        Set<String> baseManagedPaths = readManifestPaths(realRoot.resolve("manifest.sha256"));
        Map<String, Set<String>> overlayManifests = readAllOverlayManifests(realRoot);
        Set<String> otherOverlayPaths = otherOverlayPaths(overlayManifests, id);

        InstalledComponentInfo current = inspectComponent(realRoot, spec, baseManagedPaths, otherOverlayPaths);
        if (!current.installed()) {
            throw new IllegalStateException("Component '" + id + "' is not installed in " + realRoot + ".");
        }

        // Collect paths protected by the base install or by any other installed overlay.
        Set<String> protectedPaths = new LinkedHashSet<>(baseManagedPaths);
        protectedPaths.addAll(otherOverlayPaths);

        Path overlayManifest = realRoot.resolve("." + id + "-manifest.sha256");
        Path overlayDistInfo = realRoot.resolve("." + id + "-dist-info.json");
        Path overlayInfo = realRoot.resolve(spec.infoFileName());

        Set<String> candidates = new LinkedHashSet<>();
        if (Files.isRegularFile(overlayManifest)) {
            candidates.addAll(readManifestPaths(overlayManifest));
        }
        for (String fallbackFile : spec.fallbackFiles()) {
            Path target = resolveSafeRelative(realRoot, fallbackFile);
            if (target != null && (Files.exists(target) || Files.isSymbolicLink(target))) {
                candidates.add(fallbackFile);
            }
        }
        for (String fallbackDir : spec.fallbackDirs()) {
            Path dir = resolveSafeRelative(realRoot, fallbackDir);
            if (dir != null && Files.isDirectory(dir)) {
                try (Stream<Path> walk = Files.walk(dir)) {
                    walk.filter(p -> !Files.isDirectory(p))
                            .map(p -> realRoot.relativize(p).toString().replace('\\', '/'))
                            .sorted()
                            .forEach(candidates::add);
                }
            }
        }

        List<String> toRemove = new ArrayList<>();
        List<String> preservedShared = new ArrayList<>();
        for (String rel : candidates) {
            if (BASE_METADATA_PATHS.contains(rel) || isStateOwnedPath(rel)) {
                continue;
            }
            Path target = resolveSafeRelative(realRoot, rel);
            if (target == null || (!Files.exists(target) && !Files.isSymbolicLink(target))) {
                continue;
            }
            if (protectedPaths.contains(rel)) {
                preservedShared.add(rel);
                continue;
            }
            toRemove.add(rel);
        }

        // Also remove component-only registry directory if present under components/<registryId>.
        Path registryDir = realRoot.resolve("components").resolve(spec.componentRegistryId());
        if (Files.isDirectory(registryDir)) {
            toRemove.add("components/" + spec.componentRegistryId());
        }

        // Overlay metadata files owned exclusively by this overlay.
        if (Files.isRegularFile(overlayManifest)) {
            toRemove.add("." + id + "-manifest.sha256");
        }
        if (Files.isRegularFile(overlayDistInfo)) {
            toRemove.add("." + id + "-dist-info.json");
        }
        if (Files.isRegularFile(overlayInfo)) {
            toRemove.add(spec.infoFileName());
        }

        boolean baseMetadataUpdated = false;
        if (!dryRun) {
            for (String rel : toRemove) {
                Path target = resolveSafeRelative(realRoot, rel);
                if (target == null) {
                    continue;
                }
                if (Files.isDirectory(target) && !Files.isSymbolicLink(target)) {
                    deleteRecursively(target);
                } else {
                    Files.deleteIfExists(target);
                }
            }
            pruneEmptyDirs(realRoot.resolve("lib").resolve("backends"), realRoot.resolve("lib"));
            clearBootInfExtracted(realRoot);
            baseMetadataUpdated = cleanupBaseDistInfo(realRoot, spec);
        } else {
            baseMetadataUpdated = Files.isRegularFile(realRoot.resolve(".dist-info.json"));
        }

        return new UninstallResult(
                id,
                dryRun,
                List.copyOf(toRemove),
                List.copyOf(preservedShared),
                baseMetadataUpdated);
    }

    private static BaseDistributionInfo readBaseInfo(Path root) {
        Path distInfo = root.resolve(".dist-info.json");
        if (!Files.isRegularFile(distInfo)) {
            return new BaseDistributionInfo(root, false, null, null, null, null, null);
        }
        try {
            JsonNode json = MAPPER.readTree(distInfo.toFile());
            String version = textOrNull(json, "version");
            String variant = textOrNull(json, "variant");
            String platform = textOrNull(json, "platform");
            String backend = textOrNull(json, "backendProfile");
            String classifier = textOrNull(json, "distributionClassifier");
            return new BaseDistributionInfo(root, true, version, variant, platform,
                    backend == null ? "none" : backend, classifier);
        } catch (IOException ignored) {
            return new BaseDistributionInfo(root, false, null, null, null, null, null);
        }
    }

    private static Map<String, Set<String>> readAllOverlayManifests(Path root) throws IOException {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        for (ComponentSpec spec : SPECS) {
            Path manifest = root.resolve("." + spec.id() + "-manifest.sha256");
            if (Files.isRegularFile(manifest)) {
                result.put(spec.id(), readManifestPaths(manifest));
            }
        }
        return result;
    }

    private static Set<String> otherOverlayPaths(Map<String, Set<String>> overlayManifests, String selfId) {
        Set<String> paths = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : overlayManifests.entrySet()) {
            if (!entry.getKey().equals(selfId)) {
                paths.addAll(entry.getValue());
            }
        }
        return paths;
    }

    private static InstalledComponentInfo inspectComponent(
            Path root,
            ComponentSpec spec,
            Set<String> baseManagedPaths,
            Set<String> otherOverlayPaths) throws IOException {
        Path overlayDistInfo = root.resolve("." + spec.id() + "-dist-info.json");
        Path overlayManifest = root.resolve("." + spec.id() + "-manifest.sha256");
        Path overlayInfo = root.resolve(spec.infoFileName());

        if (Files.isRegularFile(overlayDistInfo)) {
            JsonNode json = MAPPER.readTree(overlayDistInfo.toFile());
            Set<String> manifestPaths = readManifestPaths(overlayManifest);
            int fileCount = 0;
            long bytes = 0L;
            for (String rel : manifestPaths) {
                if (BASE_METADATA_PATHS.contains(rel) || isStateOwnedPath(rel)) {
                    continue;
                }
                Path p = resolveSafeRelative(root, rel);
                if (p != null && Files.isRegularFile(p)) {
                    fileCount++;
                    bytes += Files.size(p);
                }
            }
            return new InstalledComponentInfo(
                    spec.id(),
                    spec.description(),
                    true,
                    "overlay",
                    textOrNull(json, "version"),
                    textOrNull(json, "platform"),
                    firstNonBlank(textOrNull(json, "backendProfile"), "none"),
                    textOrNull(json, "distributionClassifier"),
                    fileCount,
                    bytes);
        }

        // Fallback: local/manual overlay install (e.g. `kompile install local-runtime --local`)
        // or component-only install under lib/ or components/<id>/.
        int presentFiles = 0;
        long bytes = 0L;
        for (String rel : spec.fallbackFiles()) {
            if (baseManagedPaths.contains(rel) || otherOverlayPaths.contains(rel)) {
                continue;
            }
            Path p = resolveSafeRelative(root, rel);
            if (p != null && Files.isRegularFile(p)) {
                presentFiles++;
                bytes += Files.size(p);
            }
        }
        for (String dirRel : spec.fallbackDirs()) {
            Path dir = resolveSafeRelative(root, dirRel);
            if (dir != null && Files.isDirectory(dir)) {
                try (Stream<Path> walk = Files.walk(dir)) {
                    for (Path p : walk.filter(Files::isRegularFile).toList()) {
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        if (!baseManagedPaths.contains(rel) && !otherOverlayPaths.contains(rel)) {
                            presentFiles++;
                            bytes += Files.size(p);
                        }
                    }
                }
            }
        }
        Path registryDir = root.resolve("components").resolve(spec.componentRegistryId());
        if (Files.isDirectory(registryDir)) {
            try (Stream<Path> walk = Files.walk(registryDir)) {
                for (Path p : walk.filter(Files::isRegularFile).toList()) {
                    presentFiles++;
                    bytes += Files.size(p);
                }
            }
        }

        boolean hasInfoFile = Files.isRegularFile(overlayInfo);
        if (presentFiles > 0 || hasInfoFile) {
            String platform = null;
            String backend = "none";
            if (hasInfoFile) {
                try {
                    JsonNode info = MAPPER.readTree(overlayInfo.toFile());
                    platform = textOrNull(info, "platform");
                    backend = firstNonBlank(textOrNull(info, "backendProfile"), "none");
                } catch (IOException ignored) {
                    // Ignore malformed info file.
                }
            }
            return new InstalledComponentInfo(
                    spec.id(),
                    spec.description(),
                    true,
                    hasInfoFile ? "local" : "component",
                    null,
                    platform,
                    backend,
                    null,
                    presentFiles,
                    bytes);
        }

        return new InstalledComponentInfo(
                spec.id(),
                spec.description(),
                false,
                null,
                null,
                null,
                null,
                null,
                0,
                0L);
    }

    private static boolean cleanupBaseDistInfo(Path root, ComponentSpec spec) throws IOException {
        Path distInfoPath = root.resolve(".dist-info.json");
        if (!Files.isRegularFile(distInfoPath)) {
            return false;
        }
        JsonNode parsed = MAPPER.readTree(distInfoPath.toFile());
        if (!(parsed instanceof ObjectNode distObj)) {
            return false;
        }
        boolean modified = false;
        if ("local-runtime".equals(spec.id())) {
            if (distObj.has("localRuntimeBackendProfile")) {
                distObj.remove("localRuntimeBackendProfile");
                modified = true;
            }
            String variant = textOrNull(distObj, "variant");
            String classifier = textOrNull(distObj, "distributionClassifier");
            String backend = textOrNull(distObj, "backendProfile");
            if ("cli-harness".equals(variant) && backend != null && !"none".equals(backend)
                    && (classifier == null || !classifier.contains("-" + backend))) {
                distObj.put("backendProfile", "none");
                modified = true;
            }
        }
        JsonNode compsNode = distObj.get("components");
        if (compsNode instanceof ObjectNode compsObj) {
            for (String key : spec.distInfoComponentKeys()) {
                if (compsObj.has(key)) {
                    compsObj.remove(key);
                    modified = true;
                }
            }
        }
        if (!modified) {
            return false;
        }
        Path tmp = Files.createTempFile(root, ".dist-info-", ".tmp");
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), distObj);
            Files.move(tmp, distInfoPath, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
        refreshBaseManifestChecksum(root, ".dist-info.json", distInfoPath);
        return true;
    }

    private static void refreshBaseManifestChecksum(Path root, String relativePath, Path file) throws IOException {
        Path manifestPath = root.resolve("manifest.sha256");
        if (!Files.isRegularFile(manifestPath) || !Files.isRegularFile(file)) {
            return;
        }
        String digest = sha256(file);
        List<String> lines = Files.readAllLines(manifestPath, StandardCharsets.UTF_8);
        List<String> updated = new ArrayList<>(lines.size());
        boolean changed = false;
        for (String line : lines) {
            int sep = line.indexOf("  ");
            if (sep > 0 && relativePath.equals(line.substring(sep + 2))) {
                updated.add(digest + "  " + relativePath);
                changed = true;
            } else {
                updated.add(line);
            }
        }
        if (!changed) {
            return;
        }
        Path tmp = Files.createTempFile(root, ".manifest-", ".tmp");
        try {
            Files.write(tmp, updated, StandardCharsets.UTF_8);
            Files.move(tmp, manifestPath, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Set<String> readManifestPaths(Path manifestFile) throws IOException {
        Set<String> paths = new LinkedHashSet<>();
        if (!Files.isRegularFile(manifestFile)) {
            return paths;
        }
        for (String line : Files.readAllLines(manifestFile, StandardCharsets.UTF_8)) {
            int sep = line.indexOf("  ");
            if (sep <= 0) {
                continue;
            }
            String rel = line.substring(sep + 2).trim();
            if (!rel.isEmpty() && isSafeRelativePath(rel)) {
                paths.add(rel);
            }
        }
        return paths;
    }

    private static boolean isSafeRelativePath(String path) {
        if (path == null || path.isEmpty() || path.equals(".") || path.startsWith("/") || path.startsWith("./")
                || path.contains("\\") || path.contains("//")) {
            return false;
        }
        if (path.length() >= 2 && Character.isLetter(path.charAt(0)) && path.charAt(1) == ':') {
            return false;
        }
        for (String segment : path.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isStateOwnedPath(String path) {
        return path.equals("config") || path.startsWith("config/")
                || path.equals("data") || path.startsWith("data/")
                || path.equals("models") || path.startsWith("models/")
                || path.equals("components") || path.startsWith("components/")
                || path.equals("fact-sheets") || path.startsWith("fact-sheets/")
                || path.equals("archives") || path.startsWith("archives/")
                || path.equals("anserini") || path.startsWith("anserini/");
    }

    private static Path resolveSafeRelative(Path realRoot, String rel) {
        if (!isSafeRelativePath(rel)) {
            return null;
        }
        Path resolved = realRoot.resolve(rel).normalize();
        if (!resolved.startsWith(realRoot) || resolved.equals(realRoot)) {
            return null;
        }
        return resolved;
    }

    private static void deleteRecursively(Path target) throws IOException {
        try (Stream<Path> walk = Files.walk(target)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static void pruneEmptyDirs(Path dir, Path stopAt) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isDirectory).sorted(Comparator.reverseOrder()).toList()) {
                if (p.equals(stopAt)) {
                    continue;
                }
                try (Stream<Path> children = Files.list(p)) {
                    if (children.findAny().isEmpty()) {
                        Files.deleteIfExists(p);
                    }
                } catch (IOException ignored) {
                    // Best-effort empty directory cleanup.
                }
            }
        } catch (IOException ignored) {
            // Best-effort cleanup.
        }
    }

    private static void clearBootInfExtracted(Path installRoot) {
        Path extracted = installRoot.resolve("lib").resolve(".boot-inf-extracted");
        if (Files.exists(extracted)) {
            try {
                deleteRecursively(extracted);
            } catch (IOException ignored) {
                // Best-effort cache cleanup.
            }
        }
    }

    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[8192];
                int read;
                while ((read = in.read(buf)) >= 0) {
                    if (read > 0) {
                        digest.update(buf, 0, read);
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual()) {
            return null;
        }
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }

    private static String firstNonBlank(String first, String fallback) {
        return first != null && !first.isBlank() ? first : fallback;
    }
}
