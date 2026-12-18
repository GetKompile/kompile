/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.KompileLocalModels;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Facade harmonizing HuggingFace model discovery/inspection/resolution/download with Kompile's
 * {@link LocalModelManagerService} and {@link HuggingFaceModelSearch} so both CLI commands
 * and the {@code model_library} MCP tool share one cache, catalog, and staging implementation.
 */
public final class HuggingFaceModelLibrary {
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private static final Pattern SHARD_PATTERN = Pattern.compile(
            "(?i)(.+)-(\\d{4,6})-of-(\\d{4,6})(\\.(?:gguf|safetensors|bin|pt|pth|onnx))$");
    private static final Pattern QUANT_PATTERN = Pattern.compile(
            "(?i)(?:^|[-_./])((?:UD-)?(?:IQ\\d_(?:XXS|XS|NL|S|M|L|[A-Z0-9]+)|Q\\d_(?:K_(?:XXS|XS|XL|S|M|L)|K|[01](?:_XL|_L|_M|_S)?|F16|BF16)|TQ[12]_0)|MLX[-_](?:AD[-_])?[234568]BIT|BNB[-_][48]BIT|[234568]BIT|MXFP4(?:_MOE)?|NVFP4|FP4|FP8|FP16|BF16|F16|F32|INT8|INT4|W4A16|W8A8|EXL2|AWQ|GPTQ|AQLM|HQQ|EETQ)(?:$|[-_./])");

    @FunctionalInterface
    public interface RepoInspector {
        ObjectNode inspect(String repoId, String revision) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    public interface ModelDownloader {
        ObjectNode download(Path kompileHome, String repoId, String revision, String token)
                throws IOException, InterruptedException;
    }

    private final Path kompileHome;
    private final Path installRoot;
    private final RepoInspector repoInspector;
    private final boolean customRepoInspector;
    private final ModelDownloader modelDownloader;

    public HuggingFaceModelLibrary() {
        this(KompileHome.homeDirectory().toPath(), KompileHome.homeDirectory().toPath());
    }

    public HuggingFaceModelLibrary(Path kompileHome, Path installRoot) {
        this(kompileHome, installRoot, null, null);
    }

    public HuggingFaceModelLibrary(Path kompileHome, Path installRoot,
                                   RepoInspector repoInspector, ModelDownloader modelDownloader) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.installRoot = installRoot == null ? this.kompileHome : installRoot.toAbsolutePath().normalize();
        this.customRepoInspector = repoInspector != null;
        this.repoInspector = repoInspector != null ? repoInspector : this::fetchRepoMetadata;
        this.modelDownloader = modelDownloader != null ? modelDownloader : LocalModelManagerService::downloadFromHuggingFace;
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
        return inspectRepo(repoId, null);
    }

    public ObjectNode inspectRepo(String repoId, String revision) throws IOException, InterruptedException {
        if (repoId == null || repoId.isBlank() || repoId.contains("..")) {
            throw new IllegalArgumentException("Valid HuggingFace repoId is required (e.g. org/model)");
        }
        String normalizedRev = revision == null || revision.isBlank() ? null : revision.strip();
        return repoInspector.inspect(repoId.strip(), normalizedRev);
    }

    /**
     * Resolve a model reference (e.g. {@code org/model} or {@code org/model@rev}) into structured
     * downloadable candidates with deterministic {@code candidateId}s.
     */
    public ObjectNode resolveReference(String reference) throws IOException, InterruptedException {
        ParsedReference parsed = parseReference(reference);
        ObjectNode inspected = inspectRepo(parsed.repository(), parsed.revision());
        String repository = inspected.path("repoId").asText(parsed.repository());
        String revision = inspected.path("revision").asText(
                parsed.revision() != null ? parsed.revision() : "main");
        if (revision.isBlank()) revision = "main";

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("reference", reference.strip());
        out.put("repository", repository);
        out.put("revision", revision);
        if (inspected.has("downloads")) out.put("downloads", inspected.path("downloads").asLong(0L));
        if (inspected.has("likes")) out.put("likes", inspected.path("likes").asLong(0L));
        if (inspected.has("pipelineTag")) out.put("pipelineTag", inspected.path("pipelineTag").asText(""));
        if (inspected.has("gated")) out.put("gated", inspected.path("gated").asBoolean(false));
        if (inspected.has("private")) out.put("private", inspected.path("private").asBoolean(false));
        ArrayNode candidates = buildCandidates(repository, revision, inspected.path("files"));
        out.put("candidateCount", candidates.size());
        out.set("candidates", candidates);
        boolean hasGguf = false;
        for (JsonNode c : candidates) {
            if ("gguf".equalsIgnoreCase(c.path("format").asText(""))) {
                hasGguf = true;
                break;
            }
        }
        if (!hasGguf && !customRepoInspector) {
            String companion = probeCompanionGgufRepo(repository);
            if (companion != null) {
                out.put("companionGgufRepo", companion);
            }
        }
        return out;
    }

    public ObjectNode download(String repoId, String revision, String token)
            throws IOException, InterruptedException {
        if (repoId == null || repoId.isBlank()) {
            throw new IllegalArgumentException("repoId is required");
        }
        return modelDownloader.download(kompileHome, repoId.strip(), revision, token);
    }

    public ObjectNode removeCached(String modelId) throws IOException {
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("modelId is required");
        }
        return LocalModelManagerService.removeCachedModel(kompileHome, modelId.strip());
    }

    /**
     * Validate and prepare a locally cached model for serving/inference, returning readiness metadata.
     */
    public ObjectNode prepareModel(String modelId, JsonNode preparation) throws IOException {
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("modelId is required");
        }
        String target = modelId.strip();
        ObjectNode localInventory = listLocal();
        JsonNode matched = findLocalModel(localInventory, target);
        if (matched == null) {
            throw new IllegalArgumentException("Local model not found in model library cache: " + target);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("modelId", target);
        out.put("prepared", true);
        out.put("ready", true);
        out.put("status", "READY");
        String path = firstNonBlankText(matched, "path", "directory", "localPath", "cachePath");
        if (path != null) out.put("path", path);
        if (preparation != null && preparation.isObject()) {
            out.set("preparation", preparation.deepCopy());
        } else {
            out.putObject("preparation");
        }
        out.set("model", matched.deepCopy());
        return out;
    }

    public record ParsedReference(String repository, String revision) { }

    public static ParsedReference parseReference(String rawReference) {
        if (rawReference == null || rawReference.isBlank()) {
            throw new IllegalArgumentException("reference is required (e.g. org/model or org/model@main)");
        }
        String cleaned = rawReference.strip();
        if (cleaned.startsWith("hf://")) {
            cleaned = cleaned.substring("hf://".length());
        } else if (cleaned.startsWith("https://huggingface.co/")) {
            cleaned = cleaned.substring("https://huggingface.co/".length());
        } else if (cleaned.startsWith("http://huggingface.co/")) {
            cleaned = cleaned.substring("http://huggingface.co/".length());
        }
        while (cleaned.startsWith("/")) cleaned = cleaned.substring(1);
        while (cleaned.endsWith("/")) cleaned = cleaned.substring(0, cleaned.length() - 1);

        String revision = null;
        int atIdx = cleaned.indexOf('@');
        if (atIdx > 0) {
            revision = cleaned.substring(atIdx + 1).strip();
            cleaned = cleaned.substring(0, atIdx).strip();
            if (revision.isEmpty()) revision = null;
        }
        if (cleaned.isBlank() || cleaned.contains("..")) {
            throw new IllegalArgumentException("Invalid model reference: " + rawReference);
        }
        return new ParsedReference(cleaned, revision);
    }

    static ArrayNode buildCandidates(String repository, String revision, JsonNode filesNode) {
        ArrayNode candidates = MAPPER.createArrayNode();
        List<FileEntry> allFiles = new ArrayList<>();
        if (filesNode != null && filesNode.isArray()) {
            for (JsonNode file : filesNode) {
                String filename = file.path("filename").asText(file.path("rfilename").asText("")).strip();
                if (filename.isBlank()) continue;
                long size = file.hasNonNull("sizeBytes")
                        ? file.path("sizeBytes").asLong(0L)
                        : file.path("size").asLong(0L);
                allFiles.add(new FileEntry(filename, Math.max(0L, size)));
            }
        }

        List<FileEntry> ggufModels = new ArrayList<>();
        List<FileEntry> mmprojFiles = new ArrayList<>();
        List<FileEntry> safetensors = new ArrayList<>();
        List<FileEntry> onnxFiles = new ArrayList<>();
        List<FileEntry> pytorchFiles = new ArrayList<>();
        List<FileEntry> supportFiles = new ArrayList<>();

        for (FileEntry entry : allFiles) {
            String lower = entry.path().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".gguf")) {
                String base = lower.contains("/") ? lower.substring(lower.lastIndexOf('/') + 1) : lower;
                if (base.contains("mmproj")) {
                    mmprojFiles.add(entry);
                } else if (!isAuxiliaryGgufFilename(base)) {
                    ggufModels.add(entry);
                }
            } else if (lower.endsWith(".safetensors")) {
                safetensors.add(entry);
            } else if (lower.endsWith(".onnx") || lower.endsWith(".onnx_data")) {
                onnxFiles.add(entry);
            } else if (lower.endsWith(".bin") || lower.endsWith(".pt") || lower.endsWith(".pth")) {
                pytorchFiles.add(entry);
            } else if (lower.endsWith(".json") || lower.endsWith(".model") || lower.endsWith(".txt")
                    || lower.endsWith(".tiktoken") || lower.endsWith(".vocab")) {
                supportFiles.add(entry);
            }
        }

        // 1. GGUF candidates (grouped by shard stem if sharded; companion mmproj attached)
        Map<String, List<FileEntry>> ggufGroups = groupShardedFiles(ggufModels);
        FileEntry preferredMmproj = mmprojFiles.stream()
                .min(Comparator.comparingInt((FileEntry f) -> HuggingFaceModelSearch.ggufQuantizationRank(f.path()))
                        .thenComparingLong(f -> f.size() > 0L ? f.size() : Long.MAX_VALUE)
                        .thenComparing(FileEntry::path))
                .orElse(null);

        record GgufGroupSummary(String key, List<FileEntry> shards, long weightsSize, long totalSize, int rank) { }
        List<GgufGroupSummary> summaries = new ArrayList<>();
        for (var entry : ggufGroups.entrySet()) {
            List<FileEntry> group = sortShards(entry.getValue());
            long weightsSize = 0L;
            for (FileEntry f : group) {
                weightsSize += f.size();
            }
            long totalSize = weightsSize + (preferredMmproj != null ? preferredMmproj.size() : 0L);
            summaries.add(new GgufGroupSummary(
                    entry.getKey(),
                    group,
                    weightsSize,
                    totalSize,
                    HuggingFaceModelSearch.ggufQuantizationRank(entry.getKey())));
        }
        String recommendedKey = summaries.stream()
                .min(Comparator.comparingInt(GgufGroupSummary::rank)
                        .thenComparingLong(s -> s.totalSize() > 0L ? s.totalSize() : Long.MAX_VALUE)
                        .thenComparing(GgufGroupSummary::key))
                .map(GgufGroupSummary::key)
                .orElse(null);
        summaries.sort(Comparator
                .comparingLong((GgufGroupSummary s) -> s.totalSize() > 0L ? s.totalSize() : Long.MAX_VALUE)
                .thenComparingInt(GgufGroupSummary::rank)
                .thenComparing(GgufGroupSummary::key));

        for (GgufGroupSummary summary : summaries) {
            List<FileEntry> group = summary.shards();
            String primaryPath = group.get(0).path();
            List<String> assets = new ArrayList<>();
            for (FileEntry f : group) {
                assets.add(f.path());
            }
            if (preferredMmproj != null) {
                assets.add(preferredMmproj.path());
            }
            addCandidate(candidates, repository, revision, primaryPath, summary.totalSize(), summary.weightsSize(),
                    "gguf", inferQuantization(summary.key()), group,
                    summary.key().equals(recommendedKey), assets);
        }

        // 2. Safetensors candidates (grouped by shard stem / subdirectory so sharded sets and multi-variant repos parse cleanly)
        if (!safetensors.isEmpty()) {
            addShardedFormatCandidates(candidates, repository, revision, safetensors, supportFiles, "safetensors");
        }

        // 3. ONNX candidates
        if (!onnxFiles.isEmpty()) {
            addShardedFormatCandidates(candidates, repository, revision, onnxFiles, supportFiles, "onnx");
        }

        // 4. PyTorch candidates
        if (!pytorchFiles.isEmpty()) {
            addShardedFormatCandidates(candidates, repository, revision, pytorchFiles, supportFiles, "pytorch");
        }

        // 5. Fallback if no standard weight format was detected
        if (candidates.isEmpty() && !allFiles.isEmpty()) {
            long total = 0L;
            List<String> assets = new ArrayList<>();
            for (FileEntry f : allFiles) {
                total += f.size();
                assets.add(f.path());
            }
            addCandidate(candidates, repository, revision, allFiles.get(0).path(), total, total, "files",
                    "unknown", allFiles, true, assets);
        }
        return candidates;
    }

    private static Map<String, List<FileEntry>> groupShardedFiles(List<FileEntry> files) {
        Map<String, List<FileEntry>> groups = new LinkedHashMap<>();
        for (FileEntry f : files) {
            Matcher shard = SHARD_PATTERN.matcher(f.path());
            String groupKey = shard.matches()
                    ? shard.group(1) + shard.group(4)
                    : f.path();
            groups.computeIfAbsent(groupKey, ignored -> new ArrayList<>()).add(f);
        }
        return groups;
    }

    private static List<FileEntry> sortShards(List<FileEntry> files) {
        List<FileEntry> sorted = new ArrayList<>(files);
        sorted.sort(Comparator
                .comparingInt((FileEntry f) -> parseShardIndex(f.path()))
                .thenComparing(FileEntry::path));
        return sorted;
    }

    private static int parseShardIndex(String path) {
        Matcher m = SHARD_PATTERN.matcher(path);
        if (!m.matches()) return 0;
        try {
            return Integer.parseInt(m.group(2));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static int parseShardTotal(String path) {
        Matcher m = SHARD_PATTERN.matcher(path);
        if (!m.matches()) return 0;
        try {
            return Integer.parseInt(m.group(3));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static void addShardedFormatCandidates(ArrayNode candidates, String repository, String revision,
                                                   List<FileEntry> weights, List<FileEntry> supportFiles,
                                                   String format) {
        Map<String, List<FileEntry>> groups = groupShardedFiles(weights);
        long supportBytes = 0L;
        for (FileEntry s : supportFiles) {
            supportBytes += s.size();
        }
        List<List<FileEntry>> ordered = new ArrayList<>();
        for (List<FileEntry> group : groups.values()) {
            ordered.add(sortShards(group));
        }
        ordered.sort(Comparator
                .comparingLong((List<FileEntry> g) -> {
                    long sum = 0L;
                    for (FileEntry f : g) sum += f.size();
                    return sum > 0L ? sum : Long.MAX_VALUE;
                })
                .thenComparing(g -> g.get(0).path()));

        boolean markFirstRecommended = candidates.isEmpty() && ordered.size() == 1;
        for (int i = 0; i < ordered.size(); i++) {
            List<FileEntry> group = ordered.get(i);
            long weightsSize = 0L;
            List<String> assets = new ArrayList<>();
            for (FileEntry f : group) {
                weightsSize += f.size();
                assets.add(f.path());
            }
            for (FileEntry s : supportFiles) {
                assets.add(s.path());
            }
            long totalSize = weightsSize + supportBytes;
            String primaryPath = group.get(0).path();
            String quant = inferQuantization(repository + "/" + primaryPath);
            boolean isMlxRepo = repository.toLowerCase(Locale.ROOT).contains("mlx");
            if (isMlxRepo && quant != null && !quant.startsWith("MLX")) {
                quant = "MLX-" + quant;
            } else if (isMlxRepo && quant == null) {
                quant = "MLX";
            }
            addCandidate(candidates, repository, revision, primaryPath, totalSize, weightsSize, format,
                    quant != null ? quant : "unquantized", group, markFirstRecommended && i == 0, assets);
        }
    }

    private static void addCandidate(ArrayNode candidates, String repository, String revision,
                                     String path, long size, long weightsSize, String format, String quantization,
                                     List<FileEntry> shardEntries, boolean recommended, List<String> assets) {
        ObjectNode node = candidates.addObject();
        int shardCount = Math.max(1, shardEntries.size());
        int declaredTotal = 0;
        for (FileEntry entry : shardEntries) {
            int t = parseShardTotal(entry.path());
            if (t > declaredTotal) declaredTotal = t;
        }
        String displayPath = shardEntries.size() > 1
                ? shardEntries.get(0).path() + " … " + shardEntries.get(shardEntries.size() - 1).path()
                : path;

        node.put("candidateId", repository + "@" + revision + "::" + path);
        node.put("path", path);
        node.put("displayPath", displayPath);
        node.put("size", size);
        node.put("weightsSize", weightsSize);
        node.put("format", format);
        node.put("quantization", quantization != null ? quantization : "unknown");
        node.put("shardCount", shardCount);
        if (declaredTotal > 1) {
            node.put("declaredShardTotal", declaredTotal);
        }
        node.put("recommended", recommended);
        ArrayNode shardsArr = node.putArray("shards");
        for (int i = 0; i < shardEntries.size(); i++) {
            FileEntry entry = shardEntries.get(i);
            int parsedIdx = parseShardIndex(entry.path());
            int parsedTotal = parseShardTotal(entry.path());
            ObjectNode shardNode = shardsArr.addObject();
            shardNode.put("index", parsedIdx > 0 ? parsedIdx : (i + 1));
            shardNode.put("total", parsedTotal > 0 ? parsedTotal : shardCount);
            shardNode.put("path", entry.path());
            shardNode.put("size", entry.size());
        }
        ArrayNode assetsArr = node.putArray("assets");
        for (String asset : assets) {
            assetsArr.add(asset);
        }
    }

    static boolean isAuxiliaryGgufFilename(String lowerBaseName) {
        if (lowerBaseName == null || lowerBaseName.isEmpty()) {
            return false;
        }
        return lowerBaseName.contains("mmproj")
                || lowerBaseName.startsWith("mtp-")
                || lowerBaseName.startsWith("mtp_")
                || lowerBaseName.contains("imatrix")
                || lowerBaseName.contains("control_vector")
                || lowerBaseName.contains("control-vector")
                || lowerBaseName.contains("-lora")
                || lowerBaseName.contains("_lora")
                || lowerBaseName.startsWith("lora-")
                || lowerBaseName.startsWith("lora_")
                || lowerBaseName.contains("-adapter")
                || lowerBaseName.contains("_adapter")
                || lowerBaseName.startsWith("adapter-")
                || lowerBaseName.startsWith("adapter_");
    }

    static String inferQuantization(String filename) {
        if (filename == null || filename.isBlank()) return null;
        Matcher m = QUANT_PATTERN.matcher(filename);
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : null;
    }

    private static JsonNode findLocalModel(ObjectNode inventory, String target) {
        if (inventory == null) return null;
        for (String arrayKey : List.of("models", "cachedModels", "installed", "entries", "items")) {
            JsonNode arr = inventory.path(arrayKey);
            if (!arr.isArray()) continue;
            for (JsonNode entry : arr) {
                for (String idField : List.of("id", "modelId", "repoId", "name", "cacheKey")) {
                    String val = entry.path(idField).asText("");
                    if (!val.isBlank() && val.equalsIgnoreCase(target)) {
                        return entry;
                    }
                }
                String path = firstNonBlankText(entry, "path", "directory", "localPath", "cachePath");
                if (path != null) {
                    Path p = Path.of(path);
                    if (p.getFileName() != null && p.getFileName().toString().equalsIgnoreCase(target)) {
                        return entry;
                    }
                }
            }
        }
        return null;
    }

    private static String firstNonBlankText(JsonNode node, String... fields) {
        for (String field : fields) {
            String v = node.path(field).asText(null);
            if (v != null && !v.isBlank()) return v.strip();
        }
        return null;
    }

    private record FileEntry(String path, long size) { }

    private ObjectNode fetchRepoMetadata(String normalizedRepo, String revision)
            throws IOException, InterruptedException {
        String encodedPath = encodeRepoPath(normalizedRepo);
        String url = HuggingFaceModelSearch.apiBaseUrl() + "/api/models/" + encodedPath
                + (revision != null ? "/revision/" + URLEncoder.encode(revision, StandardCharsets.UTF_8) : "")
                + "?blobs=true";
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
        out.put("repoId", root.path("id").asText(normalizedRepo));
        String resolvedRev = root.path("sha").asText(revision != null ? revision : "main");
        out.put("revision", resolvedRev.isBlank() ? "main" : resolvedRev);
        out.put("pipelineTag", root.path("pipeline_tag").asText(""));
        out.put("downloads", root.path("downloads").asLong(0L));
        out.put("likes", root.path("likes").asLong(0L));
        out.put("private", root.path("private").asBoolean(false));
        boolean gated = root.path("gated").isBoolean()
                ? root.path("gated").asBoolean(false)
                : !root.path("gated").asText("").isBlank() && !"false".equalsIgnoreCase(root.path("gated").asText(""));
        out.put("gated", gated);
        ArrayNode files = out.putArray("files");
        JsonNode siblings = root.path("siblings");
        if (siblings.isArray()) {
            int count = 0;
            for (JsonNode sibling : siblings) {
                String filename = sibling.path("rfilename").asText("");
                if (filename.isBlank()) continue;
                ObjectNode file = files.addObject();
                file.put("filename", filename);
                long sizeBytes = sibling.hasNonNull("size")
                        ? sibling.path("size").asLong(0L)
                        : sibling.path("lfs").path("size").asLong(0L);
                if (sizeBytes > 0L) {
                    file.put("sizeBytes", sizeBytes);
                }
                if (++count >= 2000) break;
            }
        }
        return out;
    }

    private String probeCompanionGgufRepo(String repository) {
        if (repository == null || repository.isBlank()) return null;
        String lower = repository.toLowerCase(Locale.ROOT);
        if (lower.endsWith("-gguf") || lower.endsWith("_gguf")) {
            return null;
        }
        String candidate = repository + "-GGUF";
        try {
            String url = HuggingFaceModelSearch.apiBaseUrl() + "/api/models/" + encodeRepoPath(candidate);
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(4))
                    .header("Accept", "application/json")
                    .header("User-Agent", "kompile-cli")
                    .GET();
            String hfToken = resolveHfToken();
            if (hfToken != null && !hfToken.isBlank()) {
                req.header("Authorization", "Bearer " + hfToken);
            }
            HttpResponse<Void> resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                return candidate;
            }
        } catch (Exception ignored) {
            // Optional best-effort probe for companion -GGUF repo.
        }
        return null;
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
        String resolved = KompileLocalModels.resolveHuggingFaceToken(null, null);
        if (resolved != null && !resolved.isBlank()) return resolved.trim();
        String token = System.getenv("HF_TOKEN");
        if (token != null && !token.isBlank()) return token.trim();
        String legacy = System.getenv("HUGGING_FACE_HUB_TOKEN");
        return legacy != null && !legacy.isBlank() ? legacy.trim() : null;
    }
}
