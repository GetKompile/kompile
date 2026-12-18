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
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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
    private static final HttpClient DOWNLOAD_HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    private static final int DEFAULT_DOWNLOAD_CONCURRENCY = 8;
    private static final int MAX_DOWNLOAD_CONCURRENCY = 32;
    private static final long DEFAULT_DOWNLOAD_CHUNK_BYTES = 16L * 1024L * 1024L;
    private static final long MAX_DOWNLOAD_CHUNK_BYTES = 128L * 1024L * 1024L;
    private static final long DEFAULT_PARALLEL_MIN_BYTES = 16L * 1024L * 1024L;
    private static final int DOWNLOAD_BUFFER_BYTES = 256 * 1024;
    private static final long PROGRESS_EMIT_INTERVAL_MS = 200L;
    private static final Pattern CONTENT_RANGE_PATTERN =
            Pattern.compile("^[Bb][Yy][Tt][Ee][Ss]\\s+([0-9]+)-([0-9]+)/([0-9]+)$");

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
        return downloadDirectFallback(repoId, revision, token, pipelinesRoot, null);
    }

    public static Path downloadDirectFallback(String repoId,
                                              String revision,
                                              String token,
                                              Path pipelinesRoot,
                                              Consumer<LocalModelDownloadProgress> progress) throws IOException, InterruptedException {
        return downloadDirectFallback(repoId, revision, token, pipelinesRoot, progress, null);
    }

    public static Path downloadDirectFallback(String repoId,
                                              String revision,
                                              String token,
                                              Path pipelinesRoot,
                                              Consumer<LocalModelDownloadProgress> progress,
                                              String preferredQuant) throws IOException, InterruptedException {
        String rev = (revision == null || revision.isBlank()) ? "main" : revision.trim();
        String requestedQuant = (preferredQuant == null || preferredQuant.isBlank()) ? null : preferredQuant.trim();
        if (progress != null) {
            progress.accept(new LocalModelDownloadProgress(
                    "resolving", null, 0L, -1L, 0L, -1L, 0, 0,
                    "Resolving repository files for " + repoId
                            + (requestedQuant != null ? " (" + requestedQuant + ")" : "") + "…"));
        }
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
            long size = entry.has("size") ? entry.path("size").asLong(-1L) : -1L;
            long lfsSize = entry.path("lfs").path("size").asLong(-1L);
            if (lfsSize > size) {
                size = lfsSize;
            }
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
                if (requestedQuant != null && matchesRequestedQuant(dir, requestedQuant)) {
                    quantDirs.add(dir);
                } else if (requestedQuant == null && ggufQuantizationRank(dir) < UNKNOWN_GGUF_QUANT_RANK) {
                    quantDirs.add(dir);
                }
            }
            if (requestedQuant != null && quantDirs.isEmpty()) {
                for (String dir : subdirs) {
                    if (ggufQuantizationRank(dir) < UNKNOWN_GGUF_QUANT_RANK) {
                        quantDirs.add(dir);
                    }
                }
            }
            quantDirs.sort(Comparator
                    .comparingInt((String dir) -> requestedQuant != null && matchesRequestedQuant(dir, requestedQuant) ? 0 : 1)
                    .thenComparingInt(HuggingFaceModelSearch::ggufQuantizationRank)
                    .thenComparing(String::compareTo));
            for (String dir : quantDirs) {
                JsonNode subTree = fetchTreeJson(repoId, rev, dir, token);
                if (subTree == null || !subTree.isArray()) {
                    continue;
                }
                List<RepoFile> dirGgufs = new ArrayList<>();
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
                            dirGgufs.add(new RepoFile(filePath, size));
                        }
                    } else if (isSupportFile(lower)) {
                        supportFiles.add(new RepoFile(filePath, size));
                    }
                }
                if (requestedQuant == null) {
                    if (!dirGgufs.isEmpty()) {
                        ggufs.addAll(dirGgufs);
                        break;
                    }
                } else {
                    boolean matchedDir = dirGgufs.stream().anyMatch(f -> matchesRequestedQuant(f.path(), requestedQuant));
                    ggufs.addAll(dirGgufs);
                    if (matchedDir) {
                        break;
                    }
                }
            }
        }

        List<RepoFile> toDownload = new ArrayList<>();
        if (!sdzs.isEmpty() && requestedQuant == null) {
            toDownload.add(sdzs.get(0));
        } else if (!ggufs.isEmpty()) {
            Map<String, List<RepoFile>> groups = new LinkedHashMap<>();
            for (RepoFile f : ggufs) {
                String key = splitGgufGroupKey(f.path());
                groups.computeIfAbsent(key != null ? key : f.path(), ignored -> new ArrayList<>()).add(f);
            }
            Map<String, List<RepoFile>> candidateGroups = groups;
            if (requestedQuant != null) {
                Map<String, List<RepoFile>> matched = new LinkedHashMap<>();
                for (Map.Entry<String, List<RepoFile>> e : groups.entrySet()) {
                    boolean hit = matchesRequestedQuant(e.getKey(), requestedQuant)
                            || e.getValue().stream().anyMatch(f -> matchesRequestedQuant(f.path(), requestedQuant));
                    if (hit) {
                        matched.put(e.getKey(), e.getValue());
                    }
                }
                if (matched.isEmpty()) {
                    String available = String.join(", ", groups.keySet());
                    throw new IOException("Requested quantization '" + requestedQuant + "' was not found in "
                            + repoId + ". Available GGUF candidates: " + available);
                }
                candidateGroups = matched;
            }
            List<RepoFile> preferredGroup = candidateGroups.entrySet().stream()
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

        long knownTotal = 0L;
        boolean allWeightSizesKnown = !toDownload.isEmpty();
        for (RepoFile file : toDownload) {
            if (file.size() >= 0L) {
                knownTotal += file.size();
            } else if (!isSupportFile(file.path().toLowerCase(Locale.ROOT))) {
                allWeightSizesKnown = false;
            }
        }
        long overallTotalBytes = allWeightSizesKnown && knownTotal > 0L ? knownTotal : -1L;
        long overallDownloaded = 0L;
        int totalFiles = toDownload.size();
        int fileIndex = 0;

        for (RepoFile file : toDownload) {
            fileIndex++;
            String localName = localFileName(file.path());
            Path dest = targetDir.resolve(localName).normalize();
            if (!dest.startsWith(targetDir)) {
                throw new IOException("Unsafe file path in repo: " + file.path());
            }
            Files.createDirectories(dest.getParent());
            String fileUrl = apiBaseUrl() + "/" + repoId + "/resolve/"
                    + URLEncoder.encode(rev, StandardCharsets.UTF_8) + "/" + encodePathSegments(file.path());
            long fileDownloaded = downloadFileParallelOrSingle(
                    fileUrl, repoId, file.path(), dest, token,
                    file.size(), overallDownloaded, overallTotalBytes,
                    fileIndex, totalFiles, progress);
            overallDownloaded += fileDownloaded;
        }
        if (!Files.isRegularFile(targetDir.resolve("tokenizer.json"))) {
            downloadCompanionTokenizerFiles(repoId, rev, token, targetDir);
        }
        if (progress != null) {
            progress.accept(new LocalModelDownloadProgress(
                    "completed", null, 0L, -1L, overallDownloaded,
                    overallDownloaded > 0L ? overallDownloaded : overallTotalBytes,
                    totalFiles, totalFiles, "Downloaded " + repoId));
        }
        return targetDir;
    }

    private record ResolvedHttpResponse(URI finalUri, HttpResponse<InputStream> response, boolean missingRedirectLocation) { }
    private record ParsedContentRange(long start, long end, long totalLength) { }
    private record ByteRange(long start, long end) {
        long length() { return end - start + 1L; }
    }
    private static final class RangeUnsupportedException extends IOException {
        RangeUnsupportedException(String message) { super(message); }
    }

    private static long downloadFileParallelOrSingle(
            String fileUrl,
            String repoId,
            String displayPath,
            Path dest,
            String token,
            long knownFileSize,
            long overallDownloadedBefore,
            long overallTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<LocalModelDownloadProgress> progress) throws IOException, InterruptedException {
        final int concurrency = downloadConcurrency();
        final long chunkBytes = downloadChunkBytes();
        final long parallelMinBytes = parallelMinBytes();
        final boolean allowRangeProbe = concurrency > 1
                && (knownFileSize <= 0L || knownFileSize >= parallelMinBytes);
        boolean disableRangeForFile = false;
        boolean rangeFallbackUsed = false;
        final int maxAttempts = 3;
        int lastStatus = -1;
        URI initialUri = URI.create(fileUrl);

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String initialRange = (allowRangeProbe && !disableRangeForFile)
                    ? ("bytes=0-" + (chunkBytes - 1L))
                    : null;
            ResolvedHttpResponse resolved = sendFollowingRedirects(initialUri, token, initialRange);
            if (resolved.missingRedirectLocation() || resolved.response() == null) {
                throw new IOException("Failed to download " + displayPath + " from " + repoId
                        + " (redirect without Location)");
            }
            HttpResponse<InputStream> fileResp = resolved.response();
            lastStatus = fileResp.statusCode();
            if (lastStatus == 416 && initialRange != null) {
                closeQuietly(fileResp.body());
                disableRangeForFile = true;
                resolved = sendFollowingRedirects(initialUri, token, null);
                if (resolved.missingRedirectLocation() || resolved.response() == null) {
                    throw new IOException("Failed to download " + displayPath + " from " + repoId);
                }
                fileResp = resolved.response();
                lastStatus = fileResp.statusCode();
            }
            if (lastStatus != 200 && lastStatus != 206) {
                long retryAfterMs = parseRetryAfterMs(fileResp.headers().firstValue("Retry-After").orElse(null));
                closeQuietly(fileResp.body());
                if (isTransientHttpStatus(lastStatus) && attempt < maxAttempts) {
                    long sleepMs = retryAfterMs > 0L ? retryAfterMs : Math.min(5000L, attempt * 250L);
                    Thread.sleep(sleepMs);
                    continue;
                }
                throw new IOException("Failed to download " + displayPath + " from " + repoId
                        + " (HTTP " + lastStatus + ")");
            }

            ParsedContentRange cr = lastStatus == 206
                    ? parseContentRange(fileResp.headers().firstValue("Content-Range").orElse(null))
                    : null;
            if (lastStatus == 206 && (cr == null || cr.start() != 0L)) {
                closeQuietly(fileResp.body());
                if (!rangeFallbackUsed) {
                    disableRangeForFile = true;
                    rangeFallbackUsed = true;
                    attempt--;
                    continue;
                }
                throw new IOException("Invalid Content-Range header downloading " + displayPath + " from " + repoId);
            }

            long headerLen = fileResp.headers().firstValueAsLong("Content-Length").orElse(-1L);
            long fileTotal = (cr != null && cr.totalLength() > 0L)
                    ? cr.totalLength()
                    : (headerLen > 0L ? headerLen : (knownFileSize > 0L ? knownFileSize : -1L));
            long effectiveTotal = overallTotalBytes > 0L
                    ? Math.max(overallTotalBytes, fileTotal > 0L ? overallDownloadedBefore + fileTotal : overallTotalBytes)
                    : (totalFiles == 1 && fileTotal > 0L ? overallDownloadedBefore + fileTotal : -1L);
            boolean useParallel = lastStatus == 206
                    && cr != null
                    && cr.totalLength() > cr.end() + 1L
                    && cr.totalLength() >= parallelMinBytes;

            if (progress != null) {
                progress.accept(new LocalModelDownloadProgress(
                        "downloading", displayPath, 0L, fileTotal,
                        overallDownloadedBefore, effectiveTotal, fileIndex, totalFiles,
                        "Downloading " + displayPath));
            }

            Path tmp = Files.createTempFile(dest.getParent(), ".hf-download-", ".tmp");
            long fileDownloaded;
            try {
                if (useParallel) {
                    try {
                        fileDownloaded = downloadParallelRangeFile(
                                initialUri, resolved.finalUri(), fileResp, cr, token,
                                tmp, concurrency, chunkBytes, displayPath,
                                fileTotal, overallDownloadedBefore, effectiveTotal,
                                fileIndex, totalFiles, progress);
                    } catch (RangeUnsupportedException unsupported) {
                        if (!rangeFallbackUsed) {
                            disableRangeForFile = true;
                            rangeFallbackUsed = true;
                            attempt--;
                            continue;
                        }
                        throw new IOException("Range download failed for " + displayPath, unsupported);
                    }
                } else {
                    long expectedLen = cr != null ? (cr.end() - cr.start() + 1L) : headerLen;
                    fileDownloaded = streamSingleResponseToFile(
                            fileResp, tmp, expectedLen, displayPath, fileTotal,
                            overallDownloadedBefore, effectiveTotal, fileIndex, totalFiles, progress);
                    if (cr != null && fileDownloaded != cr.totalLength()) {
                        throw new IOException("Truncated partial download for " + displayPath
                                + ": expected " + cr.totalLength() + " bytes, received " + fileDownloaded);
                    }
                }
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }

            if (progress != null) {
                progress.accept(new LocalModelDownloadProgress(
                        "downloading", displayPath, fileDownloaded,
                        fileTotal > 0L ? fileTotal : fileDownloaded,
                        overallDownloadedBefore + fileDownloaded, effectiveTotal,
                        fileIndex, totalFiles, "Downloaded " + displayPath));
            }
            return fileDownloaded;
        }
        throw new IOException("Failed to download " + displayPath + " from " + repoId
                + " after " + maxAttempts + " attempts (last HTTP " + lastStatus + ")");
    }

    private static ResolvedHttpResponse sendFollowingRedirects(
            URI initialUri,
            String token,
            String rangeHeader) throws IOException, InterruptedException {
        URI currentUri = initialUri;
        HttpResponse<InputStream> response = null;
        for (int redirect = 0; redirect <= 8; redirect++) {
            HttpRequest.Builder req = HttpRequest.newBuilder(currentUri)
                    .header("User-Agent", "kompile-cli")
                    .GET();
            if (rangeHeader != null && !rangeHeader.isBlank()) {
                req.header("Range", rangeHeader);
            }
            if (token != null && !token.isBlank() && sameAuthOrigin(initialUri, currentUri)) {
                req.header("Authorization", "Bearer " + token.trim());
            }
            response = DOWNLOAD_HTTP.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                closeQuietly(response.body());
                String location = response.headers().firstValue("Location").orElse(null);
                if (location == null || location.isBlank()) {
                    return new ResolvedHttpResponse(currentUri, response, true);
                }
                currentUri = currentUri.resolve(location);
                continue;
            }
            break;
        }
        return new ResolvedHttpResponse(currentUri, response, false);
    }

    private static long streamSingleResponseToFile(
            HttpResponse<InputStream> fileResp,
            Path tmp,
            long expectedLen,
            String displayPath,
            long fileTotal,
            long overallDownloadedBefore,
            long effectiveTotal,
            int fileIndex,
            int totalFiles,
            Consumer<LocalModelDownloadProgress> progress) throws IOException {
        long fileDownloaded = 0L;
        long lastEmitMs = System.currentTimeMillis();
        byte[] buffer = new byte[DOWNLOAD_BUFFER_BYTES];
        try (InputStream in = fileResp.body();
             OutputStream out = Files.newOutputStream(tmp)) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
                fileDownloaded += n;
                if (progress != null) {
                    long now = System.currentTimeMillis();
                    if (now - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                        lastEmitMs = now;
                        progress.accept(new LocalModelDownloadProgress(
                                "downloading", displayPath, fileDownloaded, fileTotal,
                                overallDownloadedBefore + fileDownloaded, effectiveTotal,
                                fileIndex, totalFiles, "Downloading " + displayPath));
                    }
                }
            }
        }
        if (expectedLen > 0L && fileDownloaded != expectedLen) {
            throw new IOException("Truncated download for " + displayPath
                    + ": expected " + expectedLen + " bytes, received " + fileDownloaded);
        }
        return fileDownloaded;
    }

    private static long downloadParallelRangeFile(
            URI initialUri,
            URI resolvedUri,
            HttpResponse<InputStream> initialResponse,
            ParsedContentRange firstRange,
            String token,
            Path tmp,
            int concurrency,
            long chunkBytes,
            String displayPath,
            long fileTotal,
            long overallDownloadedBefore,
            long effectiveTotal,
            int fileIndex,
            int totalFiles,
            Consumer<LocalModelDownloadProgress> progress) throws IOException, InterruptedException {
        long totalLength = firstRange.totalLength();
        long firstEnd = firstRange.end();
        long remaining = totalLength - (firstEnd + 1L);
        long minDynamicChunk = Math.min(chunkBytes, 4L * 1024L * 1024L);
        long perWorkerChunk = Math.min(chunkBytes,
                Math.max(minDynamicChunk, (remaining + concurrency - 1L) / concurrency));
        List<ByteRange> remainingRanges = new ArrayList<>();
        for (long pos = firstEnd + 1L; pos < totalLength; pos += perWorkerChunk) {
            long end = Math.min(totalLength - 1L, pos + perWorkerChunk - 1L);
            remainingRanges.add(new ByteRange(pos, end));
        }

        AtomicLong fileDownloaded = new AtomicLong(0L);
        AtomicLong lastEmitMs = new AtomicLong(System.currentTimeMillis());
        Object progressLock = new Object();
        AtomicReference<URI> activeUri = new AtomicReference<>(resolvedUri);
        AtomicInteger nextChunkIdx = new AtomicInteger(0);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean rangeUnsupported = new AtomicBoolean(false);

        int bgWorkers = Math.min(Math.max(0, concurrency - 1), remainingRanges.size());
        AtomicInteger threadNum = new AtomicInteger(1);
        ExecutorService pool = bgWorkers > 0
                ? Executors.newFixedThreadPool(bgWorkers, r -> {
                    Thread t = new Thread(r, "kompile-hf-fallback-dl-" + threadNum.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                })
                : null;

        List<Future<?>> futures = new ArrayList<>(bgWorkers);
        Throwable failure = null;
        try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
            Runnable workerTask = () -> {
                try {
                    while (!cancelled.get()) {
                        int idx = nextChunkIdx.getAndIncrement();
                        if (idx >= remainingRanges.size()) {
                            return;
                        }
                        downloadRangeChunk(
                                initialUri, activeUri, token, remainingRanges.get(idx),
                                channel, fileDownloaded, lastEmitMs, progressLock,
                                displayPath, fileTotal, overallDownloadedBefore, effectiveTotal,
                                fileIndex, totalFiles, progress, cancelled, rangeUnsupported);
                    }
                } catch (RangeUnsupportedException unsupported) {
                    rangeUnsupported.set(true);
                    cancelled.set(true);
                    throw new RuntimeException(unsupported);
                } catch (Exception e) {
                    cancelled.set(true);
                    throw new RuntimeException(e);
                }
            };

            if (pool != null) {
                for (int i = 0; i < bgWorkers; i++) {
                    futures.add(pool.submit(workerTask));
                }
            }

            try {
                ByteRange chunk0 = new ByteRange(0L, firstEnd);
                try {
                    streamChunkToChannel(
                            initialResponse.body(), chunk0, channel,
                            fileDownloaded, lastEmitMs, progressLock,
                            displayPath, fileTotal, overallDownloadedBefore, effectiveTotal,
                            fileIndex, totalFiles, progress, cancelled);
                } catch (IOException chunk0Error) {
                    if (cancelled.get()) {
                        throw chunk0Error;
                    }
                    downloadRangeChunk(
                            initialUri, activeUri, token, chunk0,
                            channel, fileDownloaded, lastEmitMs, progressLock,
                            displayPath, fileTotal, overallDownloadedBefore, effectiveTotal,
                            fileIndex, totalFiles, progress, cancelled, rangeUnsupported);
                }
                while (!cancelled.get()) {
                    int idx = nextChunkIdx.getAndIncrement();
                    if (idx >= remainingRanges.size()) {
                        break;
                    }
                    downloadRangeChunk(
                            initialUri, activeUri, token, remainingRanges.get(idx),
                            channel, fileDownloaded, lastEmitMs, progressLock,
                            displayPath, fileTotal, overallDownloadedBefore, effectiveTotal,
                            fileIndex, totalFiles, progress, cancelled, rangeUnsupported);
                }
            } catch (Throwable t) {
                cancelled.set(true);
                failure = t;
            } finally {
                if (pool != null) {
                    if (failure != null || cancelled.get()) {
                        pool.shutdownNow();
                    } else {
                        pool.shutdown();
                    }
                    for (Future<?> f : futures) {
                        try {
                            f.get();
                        } catch (ExecutionException ee) {
                            Throwable cause = ee.getCause();
                            if (cause instanceof RuntimeException && cause.getCause() != null) {
                                cause = cause.getCause();
                            }
                            if (failure == null) {
                                failure = cause;
                            }
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            if (failure == null) {
                                failure = ie;
                            }
                        } catch (Exception other) {
                            if (failure == null) {
                                failure = other;
                            }
                        }
                    }
                    try {
                        pool.awaitTermination(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        if (rangeUnsupported.get()) {
            throw new RangeUnsupportedException("Server did not honor byte range for " + displayPath);
        }
        if (failure != null) {
            if (failure instanceof IOException io) throw io;
            if (failure instanceof InterruptedException ie) throw ie;
            if (failure instanceof RuntimeException re && re.getCause() instanceof IOException io) throw io;
            throw new IOException("Parallel download failed for " + displayPath + ": " + failure.getMessage(), failure);
        }
        long totalWritten = fileDownloaded.get();
        if (totalWritten != totalLength) {
            throw new IOException("Truncated parallel download for " + displayPath
                    + ": expected " + totalLength + " bytes, received " + totalWritten);
        }
        return totalWritten;
    }

    private static void downloadRangeChunk(
            URI initialUri,
            AtomicReference<URI> activeUri,
            String token,
            ByteRange range,
            FileChannel channel,
            AtomicLong fileDownloaded,
            AtomicLong lastEmitMs,
            Object progressLock,
            String displayPath,
            long fileTotal,
            long overallDownloadedBefore,
            long effectiveTotal,
            int fileIndex,
            int totalFiles,
            Consumer<LocalModelDownloadProgress> progress,
            AtomicBoolean cancelled,
            AtomicBoolean rangeUnsupported) throws IOException, InterruptedException {
        final int maxChunkAttempts = 5;
        final String rangeHeader = "bytes=" + range.start() + "-" + range.end();
        IOException lastError = null;
        for (int attempt = 1; attempt <= maxChunkAttempts; attempt++) {
            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Download cancelled");
            }
            try {
                URI target = activeUri.get();
                HttpRequest.Builder req = HttpRequest.newBuilder(target)
                        .header("User-Agent", "kompile-cli")
                        .header("Range", rangeHeader)
                        .GET();
                if (token != null && !token.isBlank() && sameAuthOrigin(initialUri, target)) {
                    req.header("Authorization", "Bearer " + token.trim());
                }
                HttpResponse<InputStream> response = DOWNLOAD_HTTP.send(
                        req.build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();

                if ((status == 301 || status == 302 || status == 303 || status == 307 || status == 308
                        || status == 401 || status == 403 || status == 410)
                        && !target.equals(initialUri)) {
                    closeQuietly(response.body());
                    ResolvedHttpResponse refreshed = sendFollowingRedirects(initialUri, token, rangeHeader);
                    if (refreshed.missingRedirectLocation() || refreshed.response() == null) {
                        throw new IOException("Failed to refresh signed URL for " + displayPath);
                    }
                    activeUri.set(refreshed.finalUri());
                    response = refreshed.response();
                    status = response.statusCode();
                }

                if (status == 200 && range.start() > 0L) {
                    closeQuietly(response.body());
                    rangeUnsupported.set(true);
                    cancelled.set(true);
                    throw new RangeUnsupportedException("Server returned HTTP 200 instead of 206 for " + rangeHeader);
                }
                if (status != 206 && !(status == 200 && range.start() == 0L)) {
                    long retryAfterMs = parseRetryAfterMs(response.headers().firstValue("Retry-After").orElse(null));
                    closeQuietly(response.body());
                    if (isTransientHttpStatus(status) && attempt < maxChunkAttempts) {
                        long sleepMs = retryAfterMs > 0L
                                ? retryAfterMs
                                : Math.min(5000L, 250L << Math.min(4, attempt - 1));
                        Thread.sleep(sleepMs);
                        continue;
                    }
                    throw new IOException("HTTP " + status + " downloading chunk "
                            + range.start() + "-" + range.end() + " of " + displayPath);
                }

                streamChunkToChannel(
                        response.body(), range, channel,
                        fileDownloaded, lastEmitMs, progressLock,
                        displayPath, fileTotal, overallDownloadedBefore, effectiveTotal,
                        fileIndex, totalFiles, progress, cancelled);
                return;
            } catch (RangeUnsupportedException unsupported) {
                throw unsupported;
            } catch (InterruptedException ie) {
                throw ie;
            } catch (IOException io) {
                lastError = io;
                if (cancelled.get() || attempt >= maxChunkAttempts) {
                    throw io;
                }
                long sleepMs = Math.min(5000L, 250L << Math.min(4, attempt - 1));
                Thread.sleep(sleepMs);
            }
        }
        throw lastError != null ? lastError
                : new IOException("Failed to download chunk " + range.start() + "-" + range.end() + " of " + displayPath);
    }

    private static void streamChunkToChannel(
            InputStream body,
            ByteRange range,
            FileChannel channel,
            AtomicLong fileDownloaded,
            AtomicLong lastEmitMs,
            Object progressLock,
            String displayPath,
            long fileTotal,
            long overallDownloadedBefore,
            long effectiveTotal,
            int fileIndex,
            int totalFiles,
            Consumer<LocalModelDownloadProgress> progress,
            AtomicBoolean cancelled) throws IOException {
        byte[] buffer = new byte[DOWNLOAD_BUFFER_BYTES];
        long chunkWritten = 0L;
        long expectedLen = range.length();
        boolean completed = false;
        try (InputStream in = body) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    throw new IOException("Download cancelled");
                }
                long writePos = range.start() + chunkWritten;
                if (chunkWritten + n > expectedLen) {
                    throw new IOException("Chunk overflow for " + displayPath
                            + " range " + range.start() + "-" + range.end());
                }
                ByteBuffer bb = ByteBuffer.wrap(buffer, 0, n);
                while (bb.hasRemaining()) {
                    writePos += channel.write(bb, writePos);
                }
                chunkWritten += n;
                long totalFileBytes = fileDownloaded.addAndGet(n);
                if (progress != null) {
                    long now = System.currentTimeMillis();
                    long prev = lastEmitMs.get();
                    if (now - prev >= PROGRESS_EMIT_INTERVAL_MS && lastEmitMs.compareAndSet(prev, now)) {
                        synchronized (progressLock) {
                            progress.accept(new LocalModelDownloadProgress(
                                    "downloading", displayPath, totalFileBytes, fileTotal,
                                    overallDownloadedBefore + totalFileBytes, effectiveTotal,
                                    fileIndex, totalFiles, "Downloading " + displayPath));
                        }
                    }
                }
            }
            if (chunkWritten != expectedLen) {
                throw new IOException("Truncated chunk " + range.start() + "-" + range.end()
                        + " for " + displayPath + ": expected " + expectedLen + " bytes, received " + chunkWritten);
            }
            completed = true;
        } finally {
            if (!completed && chunkWritten > 0L) {
                fileDownloaded.addAndGet(-chunkWritten);
            }
        }
    }

    private static ParsedContentRange parseContentRange(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        Matcher m = CONTENT_RANGE_PATTERN.matcher(header.trim());
        if (!m.matches()) {
            return null;
        }
        try {
            long start = Long.parseLong(m.group(1));
            long end = Long.parseLong(m.group(2));
            long total = Long.parseLong(m.group(3));
            if (start < 0L || end < start || total <= end) {
                return null;
            }
            return new ParsedContentRange(start, end, total);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean sameAuthOrigin(URI initialUri, URI currentUri) {
        if (initialUri == null || currentUri == null) return false;
        String initialHost = initialUri.getHost();
        String currentHost = currentUri.getHost();
        if (initialHost == null || currentHost == null) return false;
        if (initialHost.equalsIgnoreCase(currentHost) && initialUri.getPort() == currentUri.getPort()) {
            return true;
        }
        String lower = currentHost.toLowerCase(Locale.ROOT);
        return lower.equals("huggingface.co") || lower.equals("hf.co");
    }

    private static boolean isTransientHttpStatus(int status) {
        return status == 429 || status == 500 || status == 502 || status == 503 || status == 504;
    }

    private static long parseRetryAfterMs(String header) {
        if (header == null || header.isBlank()) return 0L;
        try {
            long seconds = Long.parseLong(header.trim());
            return Math.min(5000L, Math.max(0L, seconds * 1000L));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // Best-effort close.
            }
        }
    }

    private static int downloadConcurrency() {
        String raw = System.getProperty("kompile.hf.download.concurrency");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_HF_DOWNLOAD_CONCURRENCY");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                return Math.max(1, Math.min(MAX_DOWNLOAD_CONCURRENCY, Integer.parseInt(raw.trim())));
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return DEFAULT_DOWNLOAD_CONCURRENCY;
    }

    private static long downloadChunkBytes() {
        String raw = System.getProperty("kompile.hf.download.chunkBytes");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_HF_DOWNLOAD_CHUNK_BYTES");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                return Math.max(4096L, Math.min(MAX_DOWNLOAD_CHUNK_BYTES, Long.parseLong(raw.trim())));
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return DEFAULT_DOWNLOAD_CHUNK_BYTES;
    }

    private static long parallelMinBytes() {
        String raw = System.getProperty("kompile.hf.download.parallelMinBytes");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_HF_DOWNLOAD_PARALLEL_MIN_BYTES");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                return Math.max(4096L, Long.parseLong(raw.trim()));
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return DEFAULT_PARALLEL_MIN_BYTES;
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

    static int ggufQuantizationRank(String path) {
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

    static boolean matchesRequestedQuant(String pathOrDir, String requestedQuant) {
        if (pathOrDir == null || requestedQuant == null) {
            return false;
        }
        String needle = requestedQuant.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return false;
        }
        String candidate = pathOrDir.trim().toLowerCase(Locale.ROOT);
        if (candidate.equals(needle) || candidate.endsWith("/" + needle)) {
            return true;
        }
        int idx = candidate.indexOf(needle);
        while (idx >= 0) {
            boolean leftBoundary = idx == 0 || !Character.isLetterOrDigit(candidate.charAt(idx - 1));
            int end = idx + needle.length();
            boolean rightBoundary = end == candidate.length() || !Character.isLetterOrDigit(candidate.charAt(end));
            if (leftBoundary && rightBoundary) {
                return true;
            }
            idx = candidate.indexOf(needle, idx + 1);
        }
        return false;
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
