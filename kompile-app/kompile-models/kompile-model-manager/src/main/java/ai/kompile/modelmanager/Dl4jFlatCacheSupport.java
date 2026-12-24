/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.modelmanager;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Discovers and reuses flat prefixed HuggingFace model bundles downloaded by DL4J's
 * {@code LLMModelDownloader} under {@code ~/.cache/dl4j-llm-models/}, where every file is named
 * {@code <org>-<repo>-<40-hex-commit-sha>-<original-filename>}.
 *
 * <p>Materializing a pipeline model directory from a matching complete flat bundle uses zero-copy
 * symbolic links pointing directly to the cached weight shards and config/tokenizer files, avoiding
 * multi-gigabyte re-downloads or disk duplication while keeping standard HuggingFace directory
 * layouts intact for converters and serving.</p>
 */
public final class Dl4jFlatCacheSupport {

    public static final String CACHE_DIR_PROP = "kompile.dl4j.llm.cacheDir";
    private static final Logger LOGGER = LoggerFactory.getLogger(Dl4jFlatCacheSupport.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern FLAT_FILE_PATTERN = Pattern.compile(
            "^(.+)-([0-9a-fA-F]{40})-(.+)$");

    private Dl4jFlatCacheSupport() {}

    public record FlatBundle(
            String repoId,
            String slug,
            String commitSha,
            Path cacheDir,
            Map<String, Path> filesByOriginalName,
            long totalBytes,
            long latestModifiedMillis) {}

    public static Path defaultCacheDir() {
        String prop = System.getProperty(CACHE_DIR_PROP);
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop.trim()).toAbsolutePath().normalize();
        }
        String env = System.getenv("DL4J_LLM_CACHE_DIR");
        if (env != null && !env.isBlank()) {
            return Path.of(env.trim()).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.home"), ".cache", "dl4j-llm-models")
                .toAbsolutePath().normalize();
    }

    /**
     * Discover all complete flat prefixed model bundles in {@code cacheDir}, picking the newest
     * commit snapshot when multiple revisions exist for the same repository slug.
     */
    public static List<FlatBundle> discoverFlatBundles(Path cacheDir) {
        if (cacheDir == null || !Files.isDirectory(cacheDir)) {
            return List.of();
        }
        record GroupKey(String slugLower, String shaLower) {}
        Map<GroupKey, String> originalSlug = new LinkedHashMap<>();
        Map<GroupKey, Map<String, Path>> grouped = new LinkedHashMap<>();
        try (Stream<Path> entries = Files.list(cacheDir)) {
            entries.filter(Files::isRegularFile).forEach(path -> {
                String fileName = path.getFileName().toString();
                if (fileName.startsWith(".") || isTransientFileName(fileName)) {
                    return;
                }
                Matcher matcher = FLAT_FILE_PATTERN.matcher(fileName);
                if (!matcher.matches()) {
                    return;
                }
                String slug = matcher.group(1);
                String sha = matcher.group(2);
                String origName = matcher.group(3);
                if (slug.isBlank() || origName.isBlank() || isTransientFileName(origName)) {
                    return;
                }
                if (origName.contains("/") || origName.contains("\\") || origName.contains("..")) {
                    return;
                }
                GroupKey key = new GroupKey(slug.toLowerCase(Locale.ROOT), sha.toLowerCase(Locale.ROOT));
                originalSlug.putIfAbsent(key, slug);
                grouped.computeIfAbsent(key, k -> new LinkedHashMap<>()).put(origName, path.toAbsolutePath().normalize());
            });
        } catch (IOException e) {
            LOGGER.debug("Could not scan DL4J flat model cache {}: {}", cacheDir, e.getMessage());
            return List.of();
        }

        Map<String, FlatBundle> newestBySlugLower = new LinkedHashMap<>();
        for (Map.Entry<GroupKey, Map<String, Path>> entry : grouped.entrySet()) {
            GroupKey key = entry.getKey();
            Map<String, Path> files = entry.getValue();
            if (!isCompleteBundle(files)) {
                continue;
            }
            long totalBytes = 0L;
            long latestMtime = 0L;
            for (Path p : files.values()) {
                totalBytes += safeSize(p);
                latestMtime = Math.max(latestMtime, safeLastModified(p));
            }
            String slug = originalSlug.get(key);
            FlatBundle candidate = new FlatBundle(
                    inferRepoId(slug),
                    slug,
                    key.shaLower(),
                    cacheDir,
                    Map.copyOf(files),
                    totalBytes,
                    latestMtime);
            FlatBundle existing = newestBySlugLower.get(key.slugLower());
            if (existing == null || candidate.latestModifiedMillis() > existing.latestModifiedMillis()) {
                newestBySlugLower.put(key.slugLower(), candidate);
            }
        }
        List<FlatBundle> out = new ArrayList<>(newestBySlugLower.values());
        out.sort(Comparator.comparing(FlatBundle::repoId, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(out);
    }

    /**
     * Find a complete flat bundle matching {@code huggingFaceRepoId} (e.g. {@code nvidia/Qwen3.6-27B-NVFP4}
     * matches slug {@code nvidia-Qwen3.6-27B-NVFP4}, including organizations whose name contains hyphens).
     */
    public static FlatBundle findFlatBundle(String huggingFaceRepoId, Path cacheDir) {
        if (huggingFaceRepoId == null || huggingFaceRepoId.isBlank()) {
            return null;
        }
        String normalizedRepo = huggingFaceRepoId.trim();
        String expectedSlugLower = normalizedRepo.replace("/", "-").replace("\\", "-").toLowerCase(Locale.ROOT);
        for (FlatBundle bundle : discoverFlatBundles(cacheDir)) {
            if (bundle.slug().toLowerCase(Locale.ROOT).equals(expectedSlugLower)) {
                return bundle;
            }
        }
        return null;
    }

    /**
     * Populate {@code targetModelDir} with zero-copy symbolic links to every file in a matching
     * complete flat bundle from {@code cacheDir}. Returns {@code true} when a complete bundle was
     * matched and linked into {@code targetModelDir}.
     */
    public static boolean tryMaterializeSymlinkDirectory(
            String huggingFaceRepoId, Path cacheDir, Path targetModelDir) {
        if (targetModelDir == null) {
            return false;
        }
        FlatBundle bundle = findFlatBundle(huggingFaceRepoId, cacheDir);
        if (bundle == null) {
            return false;
        }
        try {
            Files.createDirectories(targetModelDir);
            for (Map.Entry<String, Path> file : bundle.filesByOriginalName().entrySet()) {
                String origName = file.getKey();
                Path source = file.getValue();
                if (origName.contains("/") || origName.contains("\\") || origName.contains("..")) {
                    continue;
                }
                Path link = targetModelDir.resolve(origName);
                if (Files.exists(link) || Files.isSymbolicLink(link)) {
                    // Replace dangling links; keep existing valid files/links untouched.
                    if (!Files.exists(link) && Files.isSymbolicLink(link)) {
                        Files.deleteIfExists(link);
                    } else {
                        continue;
                    }
                }
                Files.createSymbolicLink(link, source);
            }
            LOGGER.info("Reused DL4J flat model cache for '{}' ({} files, {} bytes) via symlinks in {}",
                    huggingFaceRepoId, bundle.filesByOriginalName().size(), bundle.totalBytes(), targetModelDir);
            return true;
        } catch (UnsupportedOperationException | IOException e) {
            LOGGER.warn("Could not symlink DL4J flat cache for '{}' into {}: {}",
                    huggingFaceRepoId, targetModelDir, e.getMessage());
            return false;
        }
    }

    private static boolean isCompleteBundle(Map<String, Path> files) {
        boolean hasMetadata = files.containsKey("config.json")
                || files.containsKey("tokenizer.json")
                || files.containsKey("vocab.txt");
        if (!hasMetadata) {
            return false;
        }
        Path indexPath = files.get("model.safetensors.index.json");
        if (indexPath != null) {
            return hasCompleteSafetensorsShards(indexPath, files);
        }
        for (Map.Entry<String, Path> e : files.entrySet()) {
            String lower = e.getKey().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".safetensors") || lower.endsWith(".onnx") || lower.endsWith(".bin")) {
                if (safeSize(e.getValue()) > 0L) {
                    return true;
                }
            } else if (lower.endsWith(".gguf") && !lower.contains("mmproj") && !lower.startsWith("mtp")) {
                if (safeSize(e.getValue()) > 0L) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasCompleteSafetensorsShards(Path indexPath, Map<String, Path> files) {
        try {
            JsonNode weightMap = MAPPER.readTree(indexPath.toFile()).path("weight_map");
            if (!weightMap.isObject()) {
                return false;
            }
            Set<String> requiredShards = new LinkedHashSet<>();
            weightMap.forEach(node -> {
                if (node.isTextual() && !node.asText().isBlank()) {
                    requiredShards.add(node.asText());
                }
            });
            if (requiredShards.isEmpty()) {
                return false;
            }
            for (String shard : requiredShards) {
                Path shardPath = files.get(shard);
                if (shardPath == null || !Files.isRegularFile(shardPath) || safeSize(shardPath) <= 0L) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isTransientFileName(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".download.lock")
                || lower.endsWith(".lock")
                || lower.endsWith(".part")
                || lower.endsWith(".tmp");
    }

    private static String inferRepoId(String slug) {
        int dash = slug.indexOf('-');
        if (dash > 0 && dash < slug.length() - 1) {
            return slug.substring(0, dash) + "/" + slug.substring(dash + 1);
        }
        return slug;
    }

    private static long safeSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long safeLastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}
