/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java HuggingFace Hub model discovery and GGUF/tokenizer direct-download fallback.
 *
 * <p>Has zero ND4J/ML runtime dependencies so users starting from the minimal
 * {@code cli-harness} can search and pre-fetch HuggingFace models from both CLI and Web UI.</p>
 */
public final class HuggingFaceModelSearch {

    public static final String HF_API_BASE_PROP = "kompile.huggingface.api.baseUrl";
    private static final String DEFAULT_HF_BASE = "https://huggingface.co";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private HuggingFaceModelSearch() { }

    public static String apiBaseUrl() {
        String override = System.getProperty(HF_API_BASE_PROP);
        String base = (override != null && !override.isBlank()) ? override.trim() : DEFAULT_HF_BASE;
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    /**
     * Searches HuggingFace Hub models sorted by popularity (downloads desc).
     */
    public static ObjectNode search(String query,
                                    boolean ggufOnly,
                                    int limit,
                                    String token,
                                    Set<String> cachedRepoIdsLower) throws IOException, InterruptedException {
        String cleanQuery = query == null ? "" : query.trim();
        int clampedLimit = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 50));
        StringBuilder url = new StringBuilder(apiBaseUrl())
                .append("/api/models?sort=downloads&direction=-1&limit=").append(clampedLimit);
        if (!cleanQuery.isEmpty()) {
            url.append("&search=").append(URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8));
        }
        if (ggufOnly) {
            url.append("&filter=gguf");
        }

        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url.toString()))
                .header("Accept", "application/json")
                .header("User-Agent", "kompile-cli")
                .timeout(Duration.ofSeconds(20))
                .GET();
        if (token != null && !token.isBlank()) {
            req.header("Authorization", "Bearer " + token.trim());
        }

        HttpResponse<String> resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("HuggingFace search failed (HTTP " + resp.statusCode() + ")");
        }

        JsonNode root = MAPPER.readTree(resp.body());
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("query", cleanQuery);
        out.put("ggufOnly", ggufOnly);
        ArrayNode models = out.putArray("models");
        if (root.isArray()) {
            for (JsonNode item : root) {
                String id = item.path("id").asText(item.path("modelId").asText("")).trim();
                if (id.isEmpty()) {
                    continue;
                }
                boolean ggufReady = id.toLowerCase(Locale.ROOT).contains("gguf");
                ArrayNode tagsNode = MAPPER.createArrayNode();
                JsonNode rawTags = item.path("tags");
                if (rawTags.isArray()) {
                    for (JsonNode t : rawTags) {
                        String tag = t.asText("");
                        if (!tag.isBlank()) {
                            tagsNode.add(tag);
                            if ("gguf".equalsIgnoreCase(tag)) {
                                ggufReady = true;
                            }
                        }
                    }
                }
                ObjectNode entry = models.addObject();
                entry.put("id", id);
                entry.put("downloads", item.path("downloads").asLong(0L));
                entry.put("likes", item.path("likes").asLong(0L));
                entry.put("pipelineTag", item.path("pipeline_tag").asText(""));
                boolean gated = item.path("gated").isBoolean()
                        ? item.path("gated").asBoolean(false)
                        : !item.path("gated").asText("").isBlank() && !"false".equalsIgnoreCase(item.path("gated").asText(""));
                entry.put("gated", gated);
                entry.put("privateRepo", item.path("private").asBoolean(false));
                entry.put("ggufReady", ggufReady);
                entry.put("lastModified", item.path("lastModified").asText(""));
                entry.put("cachedLocally", cachedRepoIdsLower != null
                        && cachedRepoIdsLower.contains(id.toLowerCase(Locale.ROOT)));
                entry.set("tags", tagsNode);
            }
        }
        out.put("count", models.size());
        return out;
    }

    /**
     * Pure-Java fallback downloader for GGUF + tokenizer/config files when {@code KompileModelManager}
     * (local-runtime) is not yet on the classpath. Stores into the exact pipeline cache layout
     * {@code <pipelinesRoot>/<owner>__<repo>/} so {@code KompileLocalServingBootstrap} picks it up immediately.
     */
    public static Path downloadDirectFallback(String repoId,
                                              String revision,
                                              String token,
                                              Path pipelinesRoot) throws IOException, InterruptedException {
        String rev = (revision == null || revision.isBlank()) ? "main" : revision.trim();
        String treeUrl = apiBaseUrl() + "/api/models/" + repoId + "/tree/"
                + URLEncoder.encode(rev, StandardCharsets.UTF_8);
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(treeUrl))
                .header("Accept", "application/json")
                .header("User-Agent", "kompile-cli")
                .timeout(Duration.ofSeconds(20))
                .GET();
        if (token != null && !token.isBlank()) {
            req.header("Authorization", "Bearer " + token.trim());
        }
        HttpResponse<String> resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("Could not list HuggingFace repository '" + repoId + "' (HTTP " + resp.statusCode() + ")");
        }

        JsonNode tree = MAPPER.readTree(resp.body());
        if (!tree.isArray()) {
            throw new IOException("Unexpected HuggingFace tree response for " + repoId);
        }

        record RepoFile(String path, long size) { }
        List<RepoFile> ggufs = new ArrayList<>();
        List<RepoFile> mmprojFiles = new ArrayList<>();
        List<RepoFile> sdzs = new ArrayList<>();
        List<RepoFile> supportFiles = new ArrayList<>();
        List<String> subdirs = new ArrayList<>();
        for (JsonNode entry : tree) {
            String type = entry.path("type").asText("");
            String filePath = entry.path("path").asText("").trim();
            if (filePath.isEmpty() || filePath.contains("..")) {
                continue;
            }
            if ("directory".equalsIgnoreCase(type)) {
                subdirs.add(filePath);
                continue;
            }
            if (!"file".equalsIgnoreCase(type)) {
                continue;
            }
            long size = entry.path("size").asLong(0L);
            String lower = filePath.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".gguf")) {
                if (isMmprojGguf(lower)) {
                    mmprojFiles.add(new RepoFile(filePath, size));
                } else if (!isAuxiliaryGgufSidecar(lower)) {
                    ggufs.add(new RepoFile(filePath, size));
                }
            } else if (lower.endsWith(".sdz")) {
                sdzs.add(new RepoFile(filePath, size));
            } else if (isSupportFile(lower)) {
                supportFiles.add(new RepoFile(filePath, size));
            }
        }

        if (ggufs.isEmpty() && sdzs.isEmpty() && !subdirs.isEmpty()) {
            List<String> quantDirs = new ArrayList<>();
            for (String dir : subdirs) {
                if (ggufQuantizationRank(dir) < UNKNOWN_GGUF_QUANT_RANK) {
                    quantDirs.add(dir);
                }
            }
            quantDirs.sort(Comparator
                    .comparingInt(HuggingFaceModelSearch::ggufQuantizationRank)
                    .thenComparing(String::compareTo));
            for (String dir : quantDirs) {
                JsonNode subTree = fetchTreeJson(repoId, rev, dir, token);
                if (subTree == null || !subTree.isArray()) {
                    continue;
                }
                for (JsonNode entry : subTree) {
                    if (!"file".equalsIgnoreCase(entry.path("type").asText(""))) {
                        continue;
                    }
                    String filePath = entry.path("path").asText("").trim();
                    if (filePath.isEmpty() || filePath.contains("..")) {
                        continue;
                    }
                    long size = entry.path("size").asLong(0L);
                    String lower = filePath.toLowerCase(Locale.ROOT);
                    if (lower.endsWith(".gguf")) {
                        if (isMmprojGguf(lower)) {
                            mmprojFiles.add(new RepoFile(filePath, size));
                        } else if (!isAuxiliaryGgufSidecar(lower)) {
                            ggufs.add(new RepoFile(filePath, size));
                        }
                    } else if (isSupportFile(lower)) {
                        supportFiles.add(new RepoFile(filePath, size));
                    }
                }
                if (!ggufs.isEmpty()) {
                    break;
                }
            }
        }

        List<RepoFile> toDownload = new ArrayList<>();
        if (!sdzs.isEmpty()) {
            toDownload.add(sdzs.get(0));
        } else if (!ggufs.isEmpty()) {
            Map<String, List<RepoFile>> groups = new LinkedHashMap<>();
            for (RepoFile f : ggufs) {
                String key = splitGgufGroupKey(f.path());
                groups.computeIfAbsent(key != null ? key : f.path(), ignored -> new ArrayList<>()).add(f);
            }
            List<RepoFile> preferredGroup = groups.entrySet().stream()
                    .min(Comparator.comparingInt((Map.Entry<String, List<RepoFile>> e) ->
                                    ggufQuantizationRank(e.getKey()))
                            .thenComparingLong(e -> {
                                long sum = 0L;
                                for (RepoFile item : e.getValue()) {
                                    if (item.size() <= 0L) return Long.MAX_VALUE;
                                    sum += item.size();
                                }
                                return sum;
                            })
                            .thenComparing(Map.Entry::getKey))
                    .orElseThrow()
                    .getValue();
            preferredGroup.sort(Comparator
                    .comparingInt((RepoFile f) -> splitGgufShardIndex(f.path()))
                    .thenComparing(RepoFile::path));
            toDownload.addAll(preferredGroup);
            if (!mmprojFiles.isEmpty()) {
                mmprojFiles.stream()
                        .min(Comparator.comparingInt((RepoFile f) -> ggufQuantizationRank(f.path()))
                                .thenComparingLong(f -> f.size() > 0L ? f.size() : Long.MAX_VALUE)
                                .thenComparing(RepoFile::path))
                        .ifPresent(toDownload::add);
            }
        } else {
            throw new IOException("No .gguf or .sdz model weights found in HuggingFace repo '" + repoId
                    + "'. Install local-runtime for full safetensors/pipeline downloads, or choose a GGUF repo.");
        }
        toDownload.addAll(supportFiles);

        String dirName = repoId.replace('/', '_');
        Path targetDir = pipelinesRoot.resolve(dirName).normalize();
        if (!targetDir.startsWith(pipelinesRoot)) {
            throw new IOException("Unsafe model cache path for " + repoId);
        }
        Files.createDirectories(targetDir);

        for (RepoFile file : toDownload) {
            String localName = localFileName(file.path());
            Path dest = targetDir.resolve(localName).normalize();
            if (!dest.startsWith(targetDir)) {
                throw new IOException("Unsafe file path in repo: " + file.path());
            }
            Files.createDirectories(dest.getParent());
            String fileUrl = apiBaseUrl() + "/" + repoId + "/resolve/"
                    + URLEncoder.encode(rev, StandardCharsets.UTF_8) + "/" + encodePathSegments(file.path());
            HttpRequest.Builder fileReq = HttpRequest.newBuilder(URI.create(fileUrl))
                    .header("User-Agent", "kompile-cli")
                    .timeout(Duration.ofMinutes(30))
                    .GET();
            if (token != null && !token.isBlank()) {
                fileReq.header("Authorization", "Bearer " + token.trim());
            }
            Path tmp = Files.createTempFile(dest.getParent(), ".hf-download-", ".tmp");
            try {
                HttpResponse<InputStream> fileResp = HTTP.send(fileReq.build(), HttpResponse.BodyHandlers.ofInputStream());
                if (fileResp.statusCode() < 200 || fileResp.statusCode() >= 300) {
                    throw new IOException("Failed to download " + file.path() + " from " + repoId
                            + " (HTTP " + fileResp.statusCode() + ")");
                }
                try (InputStream in = fileResp.body()) {
                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                }
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        if (!Files.isRegularFile(targetDir.resolve("tokenizer.json"))) {
            downloadCompanionTokenizerFiles(repoId, rev, token, targetDir);
        }
        return targetDir;
    }

    private static final Pattern SPLIT_GGUF_PATTERN =
            Pattern.compile("^(.*)-([0-9]{5})-of-([0-9]{5})\\.gguf$", Pattern.CASE_INSENSITIVE);
    private static final int UNKNOWN_GGUF_QUANT_RANK = 100;

    private static JsonNode fetchTreeJson(String repoId, String rev, String subpath, String token)
            throws IOException, InterruptedException {
        String url = apiBaseUrl() + "/api/models/" + repoId + "/tree/"
                + URLEncoder.encode(rev, StandardCharsets.UTF_8)
                + "/" + encodePathSegments(subpath);
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .header("Accept", "application/json")
                .header("User-Agent", "kompile-cli")
                .timeout(Duration.ofSeconds(20))
                .GET();
        if (token != null && !token.isBlank()) {
            req.header("Authorization", "Bearer " + token.trim());
        }
        HttpResponse<String> resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            return null;
        }
        return MAPPER.readTree(resp.body());
    }

    private static void downloadCompanionTokenizerFiles(String repoId, String rev, String token, Path targetDir)
            throws IOException, InterruptedException {
        String companionRepo = stripGgufSuffix(repoId);
        if (companionRepo == null) {
            return;
        }
        String[] files = {
            "tokenizer.json",
            "tokenizer_config.json",
            "special_tokens_map.json",
            "added_tokens.json",
            "chat_template.jinja",
            "generation_config.json"
        };
        for (String name : files) {
            Path dest = targetDir.resolve(name);
            if (Files.isRegularFile(dest)) {
                continue;
            }
            String url = apiBaseUrl() + "/" + companionRepo + "/resolve/"
                    + URLEncoder.encode(rev, StandardCharsets.UTF_8) + "/" + name;
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", "kompile-cli")
                    .timeout(Duration.ofSeconds(30))
                    .GET();
            if (token != null && !token.isBlank()) {
                req.header("Authorization", "Bearer " + token.trim());
            }
            HttpResponse<InputStream> resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                try (InputStream ignored = resp.body()) {
                    // Companion sidecar is optional.
                }
                continue;
            }
            Path tmp = Files.createTempFile(targetDir, ".hf-tok-", ".tmp");
            try (InputStream in = resp.body()) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
    }

    private static String stripGgufSuffix(String repoId) {
        if (repoId == null) return null;
        String lower = repoId.toLowerCase(Locale.ROOT);
        if (lower.endsWith("-gguf") || lower.endsWith("_gguf")) {
            String stripped = repoId.substring(0, repoId.length() - 5);
            return stripped.contains("/") && !stripped.endsWith("/") ? stripped : null;
        }
        return null;
    }

    private static String localFileName(String repoPath) {
        int slash = repoPath.lastIndexOf('/');
        return slash >= 0 ? repoPath.substring(slash + 1) : repoPath;
    }

    private static boolean isSupportFile(String lowerPath) {
        String name = localFileName(lowerPath);
        return name.equals("config.json") || name.equals("tokenizer.json")
                || name.equals("tokenizer_config.json") || name.equals("generation_config.json")
                || name.equals("special_tokens_map.json") || name.equals("chat_template.jinja")
                || name.equals("added_tokens.json");
    }

    private static boolean isMmprojGguf(String lowerPath) {
        return localFileName(lowerPath).contains("mmproj");
    }

    private static boolean isAuxiliaryGgufSidecar(String lowerPath) {
        String name = localFileName(lowerPath);
        return name.contains("mmproj") || name.startsWith("mtp-") || name.startsWith("mtp_");
    }

    private static String splitGgufGroupKey(String path) {
        if (path == null) return null;
        Matcher matcher = SPLIT_GGUF_PATTERN.matcher(path);
        if (!matcher.matches()) return null;
        int total = Integer.parseInt(matcher.group(3));
        return total > 1 ? matcher.group(1) + "::" + matcher.group(3) : null;
    }

    private static int splitGgufShardIndex(String path) {
        if (path == null) return 0;
        Matcher matcher = SPLIT_GGUF_PATTERN.matcher(path);
        if (!matcher.matches()) return 0;
        int total = Integer.parseInt(matcher.group(3));
        return total > 1 ? Integer.parseInt(matcher.group(2)) : 0;
    }

    private static int ggufQuantizationRank(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.contains("q4_k_m")) return 0;
        if (lower.contains("ud-q4_k_xl") || lower.contains("q4_k_xl")) return 1;
        if (lower.contains("q4_k_s")) return 2;
        if (lower.contains("q4_k")) return 3;
        if (lower.contains("q5_k_m")) return 4;
        if (lower.contains("q5_k_s") || lower.contains("q5_k")) return 5;
        if (lower.contains("q6_k")) return 6;
        if (lower.contains("q8_0") || lower.contains("q8_k")) return 7;
        if (lower.contains("q4_0") || lower.contains("q4_1")) return 8;
        if (lower.contains("ud-q3_k_xl") || lower.contains("q3_k")) return 9;
        if (lower.contains("iq4_")) return 10;
        if (lower.contains("ud-q2_k_xl") || lower.contains("q2_k")) return 11;
        if (lower.contains("iq3_")) return 12;
        if (lower.contains("iq2_")) return 13;
        if (lower.contains("iq1_")) return 14;
        if (lower.contains("f16") || lower.contains("fp16")) return 15;
        if (lower.contains("bf16")) return 16;
        if (lower.contains("f32") || lower.contains("fp32")) return 17;
        return UNKNOWN_GGUF_QUANT_RANK;
    }

    private static String encodePathSegments(String path) {
        String[] parts = path.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(URLEncoder.encode(parts[i], StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return sb.toString();
    }
}
