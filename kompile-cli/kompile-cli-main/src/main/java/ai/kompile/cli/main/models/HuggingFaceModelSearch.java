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
import java.util.List;
import java.util.Locale;
import java.util.Set;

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
        List<RepoFile> sdzs = new ArrayList<>();
        List<RepoFile> supportFiles = new ArrayList<>();
        for (JsonNode entry : tree) {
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
                ggufs.add(new RepoFile(filePath, size));
            } else if (lower.endsWith(".sdz")) {
                sdzs.add(new RepoFile(filePath, size));
            } else if (lower.equals("config.json") || lower.equals("tokenizer.json")
                    || lower.equals("tokenizer_config.json") || lower.equals("generation_config.json")
                    || lower.equals("special_tokens_map.json")) {
                supportFiles.add(new RepoFile(filePath, size));
            }
        }

        List<RepoFile> toDownload = new ArrayList<>();
        if (!sdzs.isEmpty()) {
            toDownload.add(sdzs.get(0));
        } else if (!ggufs.isEmpty()) {
            // Prefer Q4_K_M quantization for balanced quality/size, otherwise smallest GGUF.
            RepoFile preferred = ggufs.stream()
                    .filter(f -> f.path().toLowerCase(Locale.ROOT).contains("q4_k_m"))
                    .min(Comparator.comparingLong(RepoFile::size))
                    .orElseGet(() -> ggufs.stream()
                            .min(Comparator.comparingLong(RepoFile::size))
                            .orElseThrow());
            toDownload.add(preferred);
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
            Path dest = targetDir.resolve(file.path()).normalize();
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
        return targetDir;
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
