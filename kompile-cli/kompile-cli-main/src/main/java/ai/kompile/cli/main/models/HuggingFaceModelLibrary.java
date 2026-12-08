/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Facade harmonizing HuggingFace model discovery/inspection/download with Kompile's
 * {@link LocalModelManagerService} and {@link HuggingFaceModelSearch} so both CLI commands
 * and the {@code model_library} MCP tool share one cache, catalog, and staging implementation.
 */
public final class HuggingFaceModelLibrary {
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final Path kompileHome;
    private final Path installRoot;

    public HuggingFaceModelLibrary() {
        this(KompileHome.homeDirectory().toPath(), KompileHome.homeDirectory().toPath());
    }

    public HuggingFaceModelLibrary(Path kompileHome, Path installRoot) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.installRoot = installRoot == null ? this.kompileHome : installRoot.toAbsolutePath().normalize();
    }

    public ObjectNode status() throws IOException {
        return LocalModelManagerService.status(kompileHome, installRoot);
    }

    public ObjectNode listLocal() throws IOException {
        return LocalModelManagerService.list(kompileHome, installRoot);
    }

    public ObjectNode search(String query, String tag, int limit) throws IOException, InterruptedException {
        int bounded = Math.max(1, Math.min(limit <= 0 ? 15 : limit, 50));
        boolean ggufOnly = tag != null && "gguf".equalsIgnoreCase(tag.strip());
        return LocalModelManagerService.searchHuggingFace(kompileHome, installRoot, query, ggufOnly, bounded);
    }

    public ObjectNode inspectRepo(String repoId) throws IOException, InterruptedException {
        if (repoId == null || repoId.isBlank() || repoId.contains("..")) {
            throw new IllegalArgumentException("Valid HuggingFace repoId is required (e.g. org/model)");
        }
        String normalized = repoId.strip();
        String encodedPath = encodeRepoPath(normalized);
        String url = HuggingFaceModelSearch.apiBaseUrl() + "/api/models/" + encodedPath;
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json")
                .header("User-Agent", "kompile-cli")
                .GET();
        String hfToken = resolveHfToken();
        if (hfToken != null && !hfToken.isBlank()) {
            req.header("Authorization", "Bearer " + hfToken);
        }
        HttpResponse<String> resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("HuggingFace model inspection failed (HTTP " + resp.statusCode() + ")");
        }
        JsonNode root = MAPPER.readTree(resp.body());
        ObjectNode out = MAPPER.createObjectNode();
        out.put("repoId", root.path("id").asText(normalized));
        out.put("pipelineTag", root.path("pipeline_tag").asText(""));
        out.put("downloads", root.path("downloads").asLong(0L));
        out.put("likes", root.path("likes").asLong(0L));
        out.put("private", root.path("private").asBoolean(false));
        out.put("gated", root.path("gated").asBoolean(false));
        ArrayNode files = out.putArray("files");
        JsonNode siblings = root.path("siblings");
        if (siblings.isArray()) {
            int count = 0;
            for (JsonNode sibling : siblings) {
                String filename = sibling.path("rfilename").asText("");
                if (filename.isBlank()) continue;
                ObjectNode file = files.addObject();
                file.put("filename", filename);
                if (sibling.hasNonNull("size")) file.put("sizeBytes", sibling.path("size").asLong(0L));
                if (++count >= 200) break;
            }
        }
        return out;
    }

    public ObjectNode download(String repoId, String revision, String token)
            throws IOException, InterruptedException {
        if (repoId == null || repoId.isBlank()) {
            throw new IllegalArgumentException("repoId is required");
        }
        return LocalModelManagerService.downloadFromHuggingFace(kompileHome, repoId.strip(), revision, token);
    }

    public ObjectNode removeCached(String modelId) throws IOException {
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("modelId is required");
        }
        return LocalModelManagerService.removeCachedModel(kompileHome, modelId.strip());
    }

    private static String encodeRepoPath(String repoId) {
        String[] parts = repoId.split("/");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) out.append('/');
            out.append(URLEncoder.encode(parts[i], StandardCharsets.UTF_8));
        }
        return out.toString();
    }

    private static String resolveHfToken() {
        String token = System.getenv("HF_TOKEN");
        if (token != null && !token.isBlank()) return token.trim();
        String legacy = System.getenv("HUGGING_FACE_HUB_TOKEN");
        return legacy != null && !legacy.isBlank() ? legacy.trim() : null;
    }
}
