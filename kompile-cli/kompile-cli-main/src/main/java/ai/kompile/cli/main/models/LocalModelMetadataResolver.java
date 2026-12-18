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
import ai.kompile.utils.GgufMetadataReader;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Dynamically derives model architecture, context/sequence limits, format, disk footprint,
 * and estimated RAM requirements from on-disk artifacts ({@code config.json},
 * {@code tokenizer_config.json}, {@code 1_Pooling/config.json}, real file sizes) or
 * HuggingFace repository metadata.
 *
 * <p>Never relies on hardcoded per-model dimension, context-length, or size tables.
 * Fields that cannot be derived from real metadata remain {@code null}/omitted rather
 * than fabricated.</p>
 */
public final class LocalModelMetadataResolver {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private static final int MAX_SANE_SEQUENCE_LENGTH = 10_000_000;
    private static final long MIN_RUNTIME_OVERHEAD_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_WALK_DEPTH = 4;

    private LocalModelMetadataResolver() { }

    public record ModelMetadata(
            String modelId,
            Path localPath,
            String format,
            boolean runnableDirectly,
            Integer embeddingDim,
            Integer maxSequenceLength,
            Integer numLayers,
            String architecture,
            String poolingStrategy,
            Long diskBytes,
            Long estimatedRamBytes,
            String metadataSource,
            String quantizationType,
            String ggufType,
            String ggufSummary) {

        public ModelMetadata(
                String modelId,
                Path localPath,
                String format,
                boolean runnableDirectly,
                Integer embeddingDim,
                Integer maxSequenceLength,
                Integer numLayers,
                String architecture,
                String poolingStrategy,
                Long diskBytes,
                Long estimatedRamBytes,
                String metadataSource) {
            this(modelId, localPath, format, runnableDirectly, embeddingDim, maxSequenceLength,
                    numLayers, architecture, poolingStrategy, diskBytes, estimatedRamBytes, metadataSource,
                    null, null, null);
        }

        public ObjectNode toJson() {
            ObjectNode out = MAPPER.createObjectNode();
            if (modelId != null && !modelId.isBlank()) out.put("modelId", modelId);
            if (localPath != null) out.put("path", localPath.toAbsolutePath().normalize().toString());
            if (format != null && !format.isBlank()) out.put("format", format);
            out.put("runnableDirectly", runnableDirectly);
            if (embeddingDim != null) out.put("embeddingDim", embeddingDim);
            if (maxSequenceLength != null) out.put("maxSequenceLength", maxSequenceLength);
            if (numLayers != null) out.put("numLayers", numLayers);
            if (architecture != null && !architecture.isBlank()) out.put("architecture", architecture);
            if (quantizationType != null && !quantizationType.isBlank()) out.put("quantizationType", quantizationType);
            if (ggufType != null && !ggufType.isBlank()) out.put("ggufType", ggufType);
            if (ggufSummary != null && !ggufSummary.isBlank()) out.put("ggufSummary", ggufSummary);
            if (poolingStrategy != null && !poolingStrategy.isBlank()) out.put("poolingStrategy", poolingStrategy);
            if (diskBytes != null) out.put("diskBytes", diskBytes);
            if (estimatedRamBytes != null) out.put("estimatedRamBytes", estimatedRamBytes);
            if (metadataSource != null && !metadataSource.isBlank()) out.put("metadataSource", metadataSource);
            return out;
        }
    }

    /**
     * Inspect an on-disk model file or directory and extract real metadata + exact disk footprint.
     */
    public static ModelMetadata inspectLocal(String modelId, Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return new ModelMetadata(
                    modelId, path, "unknown", false,
                    null, null, null, null, null, null, null, "missing");
        }
        Path normalized = path.toAbsolutePath().normalize();
        Path dir = Files.isDirectory(normalized) ? normalized : normalized.getParent();

        FormatProbe formatProbe = Files.isDirectory(normalized)
                ? probeDirectoryFormat(normalized)
                : probeFileFormat(normalized);

        long diskBytes = computeSizeBytes(normalized);
        Long estimatedRam = diskBytes > 0 ? estimateRamBytes(diskBytes, formatProbe.format()) : null;

        JsonNode configJson = dir != null ? readFirstExistingJson(dir, "config.json", "onnx/config.json") : null;
        JsonNode tokenizerJson = dir != null
                ? readFirstExistingJson(dir, "tokenizer_config.json", "onnx/tokenizer_config.json")
                : null;
        JsonNode poolingJson = dir != null
                ? readFirstExistingJson(dir, "1_Pooling/config.json", "pooling_config.json")
                : null;

        Integer embeddingDim = extractEmbeddingDim(configJson, poolingJson);
        Integer maxSeqLen = extractMaxSequenceLength(configJson, tokenizerJson);
        Integer numLayers = extractNumLayers(configJson);
        String architecture = extractArchitecture(configJson);
        String pooling = extractPoolingStrategy(poolingJson);
        String quantizationType = null;
        String ggufType = null;
        String ggufSummary = null;
        boolean runnableDirectly = formatProbe.runnableDirectly();

        if ("gguf".equals(formatProbe.format())) {
            Path ggufTarget = findPrimaryGgufFile(normalized);
            if (ggufTarget != null) {
                Optional<GgufMetadataReader.GgufTypeInfo> ggufInfo = GgufMetadataReader.inspect(ggufTarget);
                if (ggufInfo.isPresent()) {
                    GgufMetadataReader.GgufTypeInfo info = ggufInfo.get();
                    if (architecture == null || architecture.isBlank()) architecture = info.architecture();
                    if (embeddingDim == null) embeddingDim = info.embeddingLength();
                    if (maxSeqLen == null) maxSeqLen = info.contextLength();
                    if (numLayers == null) numLayers = info.blockCount();
                    quantizationType = info.effectiveQuantizationLabel();
                    ggufType = info.generalType();
                    ggufSummary = info.summary();
                    if (!info.isStandaloneModel()) {
                        runnableDirectly = false;
                    }
                }
            }
        } else if ("safetensors".equals(formatProbe.format()) && configJson != null) {
            SafetensorsQuantInfo stQuant = inspectSafetensorsQuantization(configJson);
            if (stQuant != null) {
                quantizationType = stQuant.quantizationType();
                ggufSummary = stQuant.summary();
                runnableDirectly = stQuant.supportedDirectly();
            }
        }

        String source;
        if (configJson != null || tokenizerJson != null || poolingJson != null) {
            source = "local-config";
        } else if (ggufSummary != null) {
            source = "local-gguf-header";
        } else {
            source = "local-files";
        }

        return new ModelMetadata(
                modelId,
                normalized,
                formatProbe.format(),
                runnableDirectly,
                embeddingDim,
                maxSeqLen,
                numLayers,
                architecture,
                pooling,
                diskBytes > 0 ? diskBytes : null,
                estimatedRam,
                source,
                quantizationType,
                ggufType,
                ggufSummary);
    }

    /**
     * Structured quantization classification extracted from a SafeTensors checkpoint's {@code config.json}.
     */
    public record SafetensorsQuantInfo(String quantizationType, String summary, boolean supportedDirectly) { }

    /**
     * Inspect {@code config.json} for SafeTensors quantization metadata ({@code quantization} for Apple MLX
     * affine checkpoints or {@code quantization_config} for Transformers ModelOpt/AWQ/GPTQ/BNB/FP8/MXFP4/etc.).
     */
    public static SafetensorsQuantInfo inspectSafetensorsQuantization(JsonNode configJson) {
        if (configJson == null || !configJson.isObject()) {
            return null;
        }
        JsonNode qcfg = configJson.path("quantization_config");
        JsonNode mlxCfg = configJson.path("quantization");
        if (!qcfg.isObject() && mlxCfg.isObject()) {
            qcfg = mlxCfg;
        }
        if (!qcfg.isObject()) {
            return null;
        }
        String method = qcfg.path("quant_method").asText("").trim().toLowerCase(Locale.ROOT);
        String mode = qcfg.path("mode").asText("").trim().toLowerCase(Locale.ROOT);
        int bits = qcfg.path("bits").asInt(0);
        int groupSize = qcfg.path("group_size").asInt(0);

        if (method.isEmpty() && (bits > 0 || groupSize > 0 || "affine".equals(mode))) {
            String effectiveMode = mode.isEmpty() ? "affine" : mode;
            boolean supported = "affine".equals(effectiveMode)
                    && (bits == 2 || bits == 3 || bits == 4 || bits == 5 || bits == 6 || bits == 8);
            String label = bits > 0 ? ("MLX-" + bits + "BIT") : "MLX";
            String summary = "SafeTensors [" + label + "] mode=" + effectiveMode
                    + (groupSize > 0 ? " group_size=" + groupSize : "")
                    + (supported ? " (native mlx_affine_linear)" : " (unsupported MLX quant mode)");
            return new SafetensorsQuantInfo(label, summary, supported);
        }
        if ("modelopt".equals(method) || "modelopt_fp4".equals(method) || "modelopt_fp8".equals(method)) {
            String quantAlgo = qcfg.path("quant_algo").asText(qcfg.path("config_groups").toString()).toUpperCase(Locale.ROOT);
            String label = quantAlgo.contains("NVFP4") || quantAlgo.contains("FP4") ? "MODELOPT-NVFP4"
                    : (quantAlgo.contains("FP8") ? "MODELOPT-FP8" : "MODELOPT");
            return new SafetensorsQuantInfo(label, "SafeTensors [" + label + "] (native ModelOpt linear)", true);
        }
        if ("bitsandbytes".equals(method) || qcfg.path("load_in_4bit").asBoolean(false)
                || qcfg.path("load_in_8bit").asBoolean(false)) {
            boolean fourBit = qcfg.path("load_in_4bit").asBoolean(false) || bits == 4;
            String label = fourBit ? "BNB-4BIT" : "BNB-8BIT";
            return new SafetensorsQuantInfo(label,
                    "SafeTensors [" + label + "] BitsAndBytes quant is not natively executable — prefer GGUF or MLX/ModelOpt",
                    false);
        }
        if ("awq".equals(method) || "gptq".equals(method) || "exl2".equals(method)
                || "aqlm".equals(method) || "hqq".equals(method) || "eetq".equals(method)
                || "torchao".equals(method)) {
            String upper = method.toUpperCase(Locale.ROOT);
            String label = bits > 0 ? (upper + "-" + bits + "BIT") : upper;
            return new SafetensorsQuantInfo(label,
                    "SafeTensors [" + label + "] " + upper
                            + " packed format is not natively executable — prefer GGUF or MLX/ModelOpt",
                    false);
        }
        if ("compressed-tensors".equals(method)) {
            String fmt = qcfg.path("fmt").asText(qcfg.path("format").asText(""));
            String groupsText = qcfg.path("config_groups").toString().toLowerCase(Locale.ROOT);
            boolean hasNvfp4 = groupsText.contains("nvfp4") || fmt.toLowerCase(Locale.ROOT).contains("nvfp4");
            boolean hasFp8 = groupsText.contains("float-quantized") || groupsText.contains("\"num_bits\":8");
            if (hasNvfp4) {
                String label = hasFp8 ? "NVFP4+FP8" : "NVFP4";
                return new SafetensorsQuantInfo(label,
                        "SafeTensors [" + label + "] (compressed-tensors; native NVFP4/FP8 linear)", true);
            }
            if (hasFp8) {
                return new SafetensorsQuantInfo("FP8",
                        "SafeTensors [FP8] (compressed-tensors; native FP8 linear)", true);
            }
            String summary = "SafeTensors [COMPRESSED-TENSORS]" + (!fmt.isBlank() ? (" format=" + fmt) : "")
                    + " (check model architecture support or use GGUF)";
            return new SafetensorsQuantInfo("COMPRESSED-TENSORS", summary, false);
        }
        if ("fp8".equals(method) || "mxfp4".equals(method)) {
            String upper = method.toUpperCase(Locale.ROOT);
            String fmt = qcfg.path("fmt").asText(qcfg.path("format").asText(""));
            String summary = "SafeTensors [" + upper + "]" + (!fmt.isBlank() ? (" format=" + fmt) : "")
                    + " (check model architecture support or use GGUF)";
            return new SafetensorsQuantInfo(upper, summary, false);
        }
        if (!method.isEmpty()) {
            String upper = method.toUpperCase(Locale.ROOT);
            return new SafetensorsQuantInfo(upper,
                    "SafeTensors [" + upper + "] custom quantization_config (may require GGUF)", false);
        }
        return null;
    }

    /**
     * Convenience helper for CLI startup logs: inspect {@code config.json} in or beside {@code path}
     * and return a one-line SafeTensors quantization summary, or {@code null} if unquantized/absent.
     */
    public static SafetensorsQuantInfo inspectLocalSafetensorsQuantization(Path path) {
        if (path == null || !Files.exists(path)) {
            return null;
        }
        Path dir = Files.isDirectory(path) ? path : path.getParent();
        if (dir == null) {
            return null;
        }
        JsonNode cfg = readFirstExistingJson(dir, "config.json");
        return inspectSafetensorsQuantization(cfg);
    }

    private static Path findPrimaryGgufFile(Path normalized) throws IOException {
        if (Files.isRegularFile(normalized)) {
            return normalized.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gguf") ? normalized : null;
        }
        if (!Files.isDirectory(normalized)) {
            return null;
        }
        try (Stream<Path> walk = Files.walk(normalized, MAX_WALK_DEPTH)) {
            List<Path> ggufs = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gguf"))
                    .sorted()
                    .toList();
            if (ggufs.isEmpty()) return null;
            for (Path p : ggufs) {
                String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!HuggingFaceModelLibrary.isAuxiliaryGgufFilename(lower)) {
                    return p;
                }
            }
            return ggufs.get(0);
        }
    }

    /**
     * Inspect a remote HuggingFace repository dynamically via {@link HuggingFaceModelLibrary}
     * and optional raw {@code config.json}/{@code tokenizer_config.json}/{@code 1_Pooling/config.json}
     * fetches. Never uses hardcoded per-model metadata tables.
     */
    public static ModelMetadata inspectRemoteHuggingFace(
            String repoId,
            String revision,
            HuggingFaceModelLibrary library) throws IOException, InterruptedException {
        return inspectRemoteHuggingFace(repoId, revision, library, LocalModelMetadataResolver::fetchJsonOverHttp);
    }

    /** Test seam allowing deterministic metadata resolution without live network calls. */
    static ModelMetadata inspectRemoteHuggingFace(
            String repoId,
            String revision,
            HuggingFaceModelLibrary library,
            Function<URI, Optional<JsonNode>> jsonFetcher) throws IOException, InterruptedException {
        if (repoId == null || repoId.isBlank()) {
            throw new IllegalArgumentException("repoId is required");
        }
        ObjectNode inspected = library.inspectRepo(repoId.strip(), revision);
        String resolvedRepo = inspected.path("repoId").asText(repoId.strip());
        String resolvedRev = inspected.path("revision").asText(
                revision != null && !revision.isBlank() ? revision.strip() : "main");
        if (resolvedRev.isBlank()) resolvedRev = "main";

        JsonNode files = inspected.path("files");
        FormatProbe probe = probeRemoteFiles(files);
        long diskBytes = computeRemotePreferredBytes(files, probe.format());
        Long estimatedRam = diskBytes > 0 ? estimateRamBytes(diskBytes, probe.format()) : null;

        boolean hasConfig = remoteHasFile(files, "config.json");
        boolean hasTokenizerConfig = remoteHasFile(files, "tokenizer_config.json");
        boolean hasPooling = remoteHasFile(files, "1_Pooling/config.json");

        JsonNode configJson = hasConfig
                ? fetchRemoteRepoJson(resolvedRepo, resolvedRev, "config.json", jsonFetcher).orElse(null)
                : null;
        JsonNode tokenizerJson = hasTokenizerConfig
                ? fetchRemoteRepoJson(resolvedRepo, resolvedRev, "tokenizer_config.json", jsonFetcher).orElse(null)
                : null;
        JsonNode poolingJson = hasPooling
                ? fetchRemoteRepoJson(resolvedRepo, resolvedRev, "1_Pooling/config.json", jsonFetcher).orElse(null)
                : null;

        Integer embeddingDim = extractEmbeddingDim(configJson, poolingJson);
        Integer maxSeqLen = extractMaxSequenceLength(configJson, tokenizerJson);
        Integer numLayers = extractNumLayers(configJson);
        String architecture = extractArchitecture(configJson);
        String pooling = extractPoolingStrategy(poolingJson);

        String source = (configJson != null || tokenizerJson != null || poolingJson != null)
                ? "huggingface-config"
                : "huggingface-inspect";
        SafetensorsQuantInfo remoteStQuant = "safetensors".equals(probe.format())
                ? inspectSafetensorsQuantization(configJson)
                : null;
        boolean remoteRunnable = remoteStQuant != null ? remoteStQuant.supportedDirectly() : probe.runnableDirectly();

        return new ModelMetadata(
                resolvedRepo,
                null,
                probe.format(),
                remoteRunnable,
                embeddingDim,
                maxSeqLen,
                numLayers,
                architecture,
                pooling,
                diskBytes > 0 ? diskBytes : null,
                estimatedRam,
                source,
                remoteStQuant != null ? remoteStQuant.quantizationType() : null,
                null,
                remoteStQuant != null ? remoteStQuant.summary() : null);
    }

    /**
     * Dynamically estimate runtime host RAM footprint from actual artifact byte size and format.
     * No per-model hardcoded tables.
     */
    public static long estimateRamBytes(long diskBytes, String format) {
        if (diskBytes <= 0) return 0L;
        String fmt = format == null ? "" : format.toLowerCase(Locale.ROOT);
        double multiplier = switch (fmt) {
            case "gguf", "ggml" -> 1.6;
            case "sdz" -> 1.8;
            case "onnx" -> 2.0;
            case "safetensors", "pytorch" -> 2.2;
            default -> 2.0;
        };
        return Math.max(MIN_RUNTIME_OVERHEAD_BYTES, (long) Math.ceil(diskBytes * multiplier));
    }

    private record FormatProbe(String format, boolean runnableDirectly) { }

    private static FormatProbe probeFileFormat(Path file) {
        String name = file.getFileName() == null ? "" : file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".sdz") || name.endsWith(".fb")) return new FormatProbe("sdz", true);
        if (name.endsWith(".gguf") || name.endsWith(".ggml")) return new FormatProbe("gguf", true);
        if (name.endsWith(".onnx")) return new FormatProbe("onnx", false);
        if (name.endsWith(".safetensors")) return new FormatProbe("safetensors", false);
        if (name.endsWith(".bin") || name.endsWith(".pt") || name.endsWith(".pth")) {
            return new FormatProbe("pytorch", false);
        }
        return new FormatProbe("unknown", false);
    }

    private static FormatProbe probeDirectoryFormat(Path dir) throws IOException {
        boolean hasSdz = false;
        boolean hasGguf = false;
        boolean hasOnnx = false;
        boolean hasSafetensors = false;
        boolean hasPytorch = false;
        try (Stream<Path> walk = Files.walk(dir, MAX_WALK_DEPTH)) {
            List<Path> files = walk.filter(Files::isRegularFile).toList();
            for (Path file : files) {
                String lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".sdz") || lower.endsWith(".fb")) hasSdz = true;
                else if (lower.endsWith(".gguf") || lower.endsWith(".ggml")) hasGguf = true;
                else if (lower.endsWith(".onnx")) hasOnnx = true;
                else if (lower.endsWith(".safetensors")) hasSafetensors = true;
                else if (lower.endsWith(".bin") || lower.endsWith(".pt") || lower.endsWith(".pth")) hasPytorch = true;
            }
        }
        if (hasSdz) return new FormatProbe("sdz", true);
        if (hasGguf) return new FormatProbe("gguf", true);
        if (hasOnnx) return new FormatProbe("onnx", false);
        if (hasSafetensors) return new FormatProbe("safetensors", false);
        if (hasPytorch) return new FormatProbe("pytorch", false);
        return new FormatProbe("unknown", false);
    }

    private static FormatProbe probeRemoteFiles(JsonNode files) {
        boolean hasSdz = false;
        boolean hasGguf = false;
        boolean hasOnnx = false;
        boolean hasSafetensors = false;
        boolean hasPytorch = false;
        if (files != null && files.isArray()) {
            for (JsonNode file : files) {
                String name = file.path("filename").asText(file.path("rfilename").asText(""))
                        .toLowerCase(Locale.ROOT);
                if (name.endsWith(".sdz") || name.endsWith(".fb")) hasSdz = true;
                else if (name.endsWith(".gguf") || name.endsWith(".ggml")) hasGguf = true;
                else if (name.endsWith(".onnx")) hasOnnx = true;
                else if (name.endsWith(".safetensors")) hasSafetensors = true;
                else if (name.endsWith(".bin") || name.endsWith(".pt") || name.endsWith(".pth")) hasPytorch = true;
            }
        }
        if (hasSdz) return new FormatProbe("sdz", true);
        if (hasGguf) return new FormatProbe("gguf", true);
        if (hasOnnx) return new FormatProbe("onnx", false);
        if (hasSafetensors) return new FormatProbe("safetensors", false);
        if (hasPytorch) return new FormatProbe("pytorch", false);
        return new FormatProbe("unknown", false);
    }

    private static long computeRemotePreferredBytes(JsonNode files, String preferredFormat) {
        if (files == null || !files.isArray()) return 0L;
        long preferredSum = 0L;
        long totalSum = 0L;
        long smallestGguf = Long.MAX_VALUE;
        for (JsonNode file : files) {
            String name = file.path("filename").asText(file.path("rfilename").asText(""))
                    .toLowerCase(Locale.ROOT);
            long size = file.hasNonNull("sizeBytes")
                    ? file.path("sizeBytes").asLong(0L)
                    : file.path("size").asLong(0L);
            if (size <= 0L) continue;
            totalSum += size;
            boolean isSupport = name.endsWith(".json") || name.endsWith(".txt")
                    || name.endsWith(".model") || name.endsWith(".vocab") || name.endsWith(".tiktoken");
            String baseName = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
            if ("gguf".equals(preferredFormat) && name.endsWith(".gguf")
                    && !baseName.contains("mmproj")
                    && !baseName.startsWith("mtp-")
                    && !baseName.startsWith("mtp_")) {
                smallestGguf = Math.min(smallestGguf, size);
            } else if ("sdz".equals(preferredFormat) && (name.endsWith(".sdz") || name.endsWith(".fb") || isSupport)) {
                preferredSum += size;
            } else if ("onnx".equals(preferredFormat) && (name.endsWith(".onnx") || name.endsWith(".onnx_data") || isSupport)) {
                preferredSum += size;
            } else if ("safetensors".equals(preferredFormat) && (name.endsWith(".safetensors") || isSupport)) {
                preferredSum += size;
            } else if ("pytorch".equals(preferredFormat) && (name.endsWith(".bin") || name.endsWith(".pt") || name.endsWith(".pth") || isSupport)) {
                preferredSum += size;
            }
        }
        if ("gguf".equals(preferredFormat) && smallestGguf < Long.MAX_VALUE) {
            return smallestGguf;
        }
        return preferredSum > 0L ? preferredSum : totalSum;
    }

    private static boolean remoteHasFile(JsonNode files, String targetPath) {
        if (files == null || !files.isArray()) return false;
        for (JsonNode file : files) {
            String name = file.path("filename").asText(file.path("rfilename").asText(""));
            if (targetPath.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private static Optional<JsonNode> fetchRemoteRepoJson(
            String repoId, String revision, String path, Function<URI, Optional<JsonNode>> fetcher) {
        if (fetcher == null) return Optional.empty();
        URI uri = URI.create("https://huggingface.co/" + repoId + "/resolve/" + revision + "/" + path);
        try {
            return fetcher.apply(uri);
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<JsonNode> fetchJsonOverHttp(URI uri) {
        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", "kompile-cli")
                    .GET();
            String token = ai.kompile.cli.main.chat.config.KompileLocalModels.resolveHuggingFaceToken(null, null);
            if (token != null && !token.isBlank()) {
                req.header("Authorization", "Bearer " + token);
            }
            HttpResponse<String> resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300 || resp.body() == null || resp.body().isBlank()) {
                return Optional.empty();
            }
            return Optional.ofNullable(MAPPER.readTree(resp.body()));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private static JsonNode readFirstExistingJson(Path dir, String... relativePaths) {
        for (String rel : relativePaths) {
            Path candidate = dir.resolve(rel);
            if (Files.isRegularFile(candidate)) {
                try {
                    return MAPPER.readTree(candidate.toFile());
                } catch (IOException ignored) {
                    // Ignore malformed auxiliary config and continue checking fallbacks.
                }
            }
        }
        return null;
    }

    private static Integer extractEmbeddingDim(JsonNode config, JsonNode pooling) {
        Integer fromPooling = positiveInt(pooling, "word_embedding_dimension");
        if (fromPooling != null) return fromPooling;
        Integer direct = firstPositiveInt(config, "embedding_dim", "hidden_size", "d_model", "projection_dim");
        if (direct != null) return direct;
        if (config != null && config.has("text_config")) {
            return firstPositiveInt(config.path("text_config"), "hidden_size", "d_model");
        }
        return null;
    }

    private static Integer extractMaxSequenceLength(JsonNode config, JsonNode tokenizerConfig) {
        Integer fromConfig = firstSaneSequenceLength(
                config,
                "max_position_embeddings", "max_sequence_length", "n_positions",
                "max_source_positions", "max_target_positions", "model_max_length");
        if (fromConfig != null) return fromConfig;
        if (config != null && config.has("text_config")) {
            Integer fromText = firstSaneSequenceLength(
                    config.path("text_config"),
                    "max_position_embeddings", "max_sequence_length", "n_positions");
            if (fromText != null) return fromText;
        }
        return firstSaneSequenceLength(tokenizerConfig, "model_max_length", "max_len");
    }

    private static Integer extractNumLayers(JsonNode config) {
        Integer direct = firstPositiveInt(
                config, "num_hidden_layers", "num_layers", "n_layer", "encoder_layers");
        if (direct != null) return direct;
        if (config != null && config.has("text_config")) {
            return firstPositiveInt(config.path("text_config"), "num_hidden_layers", "num_layers");
        }
        return null;
    }

    private static String extractArchitecture(JsonNode config) {
        if (config == null || !config.isObject()) return null;
        String modelType = config.path("model_type").asText("").trim();
        if (!modelType.isEmpty()) return modelType;
        JsonNode archs = config.path("architectures");
        if (archs.isArray() && !archs.isEmpty()) {
            String first = archs.get(0).asText("").trim();
            if (!first.isEmpty()) return first;
        }
        return null;
    }

    private static String extractPoolingStrategy(JsonNode pooling) {
        if (pooling == null || !pooling.isObject()) return null;
        if (pooling.path("pooling_mode_cls_token").asBoolean(false)) return "CLS";
        if (pooling.path("pooling_mode_mean_tokens").asBoolean(false)) return "MEAN";
        if (pooling.path("pooling_mode_max_tokens").asBoolean(false)) return "MAX";
        if (pooling.path("pooling_mode_lasttoken").asBoolean(false)) return "LAST_TOKEN";
        return null;
    }

    private static Integer firstPositiveInt(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return null;
        for (String key : keys) {
            Integer value = positiveInt(node, key);
            if (value != null) return value;
        }
        return null;
    }

    private static Integer firstSaneSequenceLength(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return null;
        for (String key : keys) {
            JsonNode child = node.get(key);
            if (child != null && child.isNumber()) {
                long value = child.asLong(-1L);
                if (value > 0 && value <= MAX_SANE_SEQUENCE_LENGTH) {
                    return (int) value;
                }
            }
        }
        return null;
    }

    private static Integer positiveInt(JsonNode node, String key) {
        if (node == null || !node.isObject()) return null;
        JsonNode child = node.get(key);
        if (child != null && child.isNumber()) {
            int val = child.asInt(-1);
            if (val > 0) return val;
        }
        return null;
    }

    private static long computeSizeBytes(Path path) {
        try {
            if (Files.isRegularFile(path)) {
                return Files.size(path);
            }
            if (Files.isDirectory(path)) {
                try (Stream<Path> walk = Files.walk(path, MAX_WALK_DEPTH)) {
                    return walk.filter(Files::isRegularFile)
                            .mapToLong(p -> {
                                try {
                                    return Files.size(p);
                                } catch (IOException e) {
                                    return 0L;
                                }
                            })
                            .sum();
                }
            }
        } catch (IOException ignored) {
            // Fall through to 0L
        }
        return 0L;
    }
}
