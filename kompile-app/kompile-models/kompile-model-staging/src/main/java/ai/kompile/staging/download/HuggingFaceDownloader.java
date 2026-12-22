/*
 *   Copyright 2025 Kompile Inc.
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
 * limitations under the License.
 */

package ai.kompile.staging.download;

import ai.kompile.modelmanager.xet.XetCasClient;
import ai.kompile.staging.config.StagingAssetLimits;
import ai.kompile.staging.http.SafeHttpTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.*;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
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
 * Download service for HuggingFace models.
 * Downloads ONNX models and associated vocabulary files.
 */
@Component
public class HuggingFaceDownloader implements DownloadService {

    private static final Logger log = LoggerFactory.getLogger(HuggingFaceDownloader.class);
    private static final URI DEFAULT_BASE_URI = URI.create("https://huggingface.co/");
    private static final Pattern REPOSITORY_ID = Pattern.compile(
            "[A-Za-z0-9][A-Za-z0-9._-]{0,95}/[A-Za-z0-9][A-Za-z0-9._-]{0,95}");
    private static final Pattern SAFE_REVISION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/-]{0,255}");
    private static final Pattern IMMUTABLE_REVISION = Pattern.compile("(?i)[0-9a-f]{40,64}");
    private static final Pattern QUANTIZATION_HINT = Pattern.compile(
            "(?i)(IQ[1-4](?:_[A-Z0-9]+)+|Q[2-8](?:_[A-Z0-9]+)*|BF16|FP16|F16|INT8)");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final int BUFFER_SIZE = 256 * 1024;
    private static final int WRITE_BATCH_BYTES = 2 * 1024 * 1024;
    private static final long WRITE_BATCH_MAX_AGE_NANOS = 250_000_000L;
    private static final int SHA256_BUFFER_SIZE = 1024 * 1024;
    private static final int DEFAULT_CONCURRENCY = 12;
    private static final int HUGE_FILE_CONCURRENCY = 16;
    private static final long HUGE_FILE_THRESHOLD_BYTES = 4L * 1024L * 1024L * 1024L;
    private static final int MAX_CONCURRENCY = 64;
    private static final long DEFAULT_CHUNK_BYTES = 16L * 1024L * 1024L;
    private static final long MEDIUM_CHUNK_BYTES = 16L * 1024L * 1024L;
    private static final long LARGE_CHUNK_BYTES = 32L * 1024L * 1024L;
    private static final long MEDIUM_FILE_THRESHOLD_BYTES = 256L * 1024L * 1024L;
    private static final long LARGE_FILE_THRESHOLD_BYTES = 2L * 1024L * 1024L * 1024L;
    private static final long MAX_CHUNK_BYTES = 128L * 1024L * 1024L;
    private static final long DEFAULT_PARALLEL_MIN_BYTES = 16L * 1024L * 1024L;
    private static final long STALL_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(20);
    private static final long MIN_THROUGHPUT_GRACE_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final long MIN_THROUGHPUT_BYTES_PER_SEC = 64L * 1024L;
    private static final Pattern CONTENT_RANGE_PATTERN =
            Pattern.compile("^[Bb][Yy][Tt][Ee][Ss]\\s+([0-9]+)-([0-9]+)/([0-9]+)$");
    private static final int CONNECTION_TIMEOUT = 30000;
    private static final int READ_TIMEOUT = 600000; // 10 minutes — large model files (e.g. 2.3GB model.onnx_data)

    private final URI baseUri;
    private final StagingAssetLimits limits;
    private final boolean allowHttpLoopback;
    private final SafeHttpTransport httpTransport;

    public HuggingFaceDownloader() {
        this(new StagingAssetLimits(), new SafeHttpTransport());
    }

    public HuggingFaceDownloader(StagingAssetLimits limits) {
        this(limits, new SafeHttpTransport());
    }

    @Autowired
    public HuggingFaceDownloader(
            StagingAssetLimits limits, SafeHttpTransport httpTransport) {
        this(DEFAULT_BASE_URI, limits, false, httpTransport);
    }

    HuggingFaceDownloader(URI baseUri, StagingAssetLimits limits, boolean allowHttpLoopback) {
        this(
                baseUri,
                limits,
                allowHttpLoopback,
                allowHttpLoopback
                        ? SafeHttpTransport.loopbackForTests()
                        : new SafeHttpTransport());
    }

    private HuggingFaceDownloader(
            URI baseUri,
            StagingAssetLimits limits,
            boolean allowHttpLoopback,
            SafeHttpTransport httpTransport) {
        this.baseUri = requireBaseUri(baseUri, allowHttpLoopback);
        this.limits = limits == null ? new StagingAssetLimits() : limits;
        this.allowHttpLoopback = allowHttpLoopback;
        this.httpTransport = java.util.Objects.requireNonNull(
                httpTransport, "httpTransport");
    }

    @Override
    public String getSourceName() {
        return "huggingface";
    }

    @Override
    public boolean canHandle(String source) {
        return "huggingface".equalsIgnoreCase(source) || "hf".equalsIgnoreCase(source);
    }

    @Override
    public DownloadResult download(DownloadRequest request, Path destination) {
        return download(request, destination, progress -> {});
    }

    @Override
    public DownloadResult download(DownloadRequest request, Path destination,
                                   Consumer<DownloadProgress> progressCallback) {
        return download(request, destination, progressCallback, StagingCancellation.NONE);
    }

    @Override
    public DownloadResult download(
            DownloadRequest request,
            Path destination,
            Consumer<DownloadProgress> progressCallback,
            StagingCancellation cancellation) {
        StagingCancellation signal = cancellation == null
                ? StagingCancellation.NONE
                : cancellation;
        long startTime = System.currentTimeMillis();
        Map<String, Path> downloadedFiles = new LinkedHashMap<>();
        long totalBytes = 0;

        try {
            signal.checkpoint();
            boolean componentSource = ComponentUrlDownloader.isComponentSource(
                    request == null ? null : request.getSource());
            String repositoryId = null;
            if (componentSource) {
                prepareComponentRequest(request);
                progressCallback.accept(DownloadProgress.initializing(
                        "Preparing complete public HTTPS component bundle"));
            } else {
                prepareResolvedRequest(request);
                repositoryId = requireRepositoryId(
                        request == null ? null : request.getRepository());
                progressCallback.accept(DownloadProgress.initializing(
                        "Preparing pinned Hugging Face download: " + repositoryId
                                + "@" + request.getRevision()));
            }

            // Create destination directory
            Files.createDirectories(destination);

            // Determine files to download. URL assets are typed separately and
            // override discovery without creating another model format.
            Map<String, String> files = new LinkedHashMap<>(filesForRequest(request));
            Map<String, String> urlOverrides = request.getTextAssetUrls() == null
                    ? Map.of()
                    : request.getTextAssetUrls().toUrlMap();
            for (String key : urlOverrides.keySet()) {
                files.putIfAbsent(key, canonicalAssetFileName(key, request.getFormat(), urlOverrides.get(key)));
            }

            // Download each file
            Map<String, String> computedChecksums = new HashMap<>();
            for (Map.Entry<String, String> entry : files.entrySet()) {
                String fileKey = entry.getKey();
                String filePath = entry.getValue();

                signal.checkpoint();
                String explicitUrl = urlOverrides.get(fileKey);
                URI uri;
                if (explicitUrl != null) {
                    uri = requirePublicComponentUri(explicitUrl);
                } else if (componentSource) {
                    throw new IOException(
                            "HTTPS component bundle omitted a URL for " + fileKey);
                } else {
                    uri = buildDownloadUri(repositoryId, filePath, request.getRevision());
                }
                String fileName = canonicalAssetFileName(fileKey, request.getFormat(), filePath);
                Path targetPath = destination.toAbsolutePath().normalize()
                        .resolve(fileName).normalize();
                if (!targetPath.startsWith(destination.toAbsolutePath().normalize())) {
                    throw new IOException("Hugging Face asset escapes the destination");
                }

                progressCallback.accept(DownloadProgress.initializing(
                        "Downloading " + fileName + " from the pinned source"));

                String expectedChecksum = request.getExpectedChecksums() == null
                        ? null : request.getExpectedChecksums().get(fileKey);
                boolean needChecksum = "model".equals(fileKey)
                        || (expectedChecksum != null && !expectedChecksum.isBlank());

                DownloadedAsset asset;
                try {
                    long remainingTotal = limits.getTotalBytes() - totalBytes;
                    if (remainingTotal <= 0L) {
                        throw new IOException("Hugging Face bundle exceeds the total-byte limit");
                    }
                    // Repository-defined component keys (for example a VLM vision encoder)
                    // are not limited to the text-model key vocabulary. Classify the
                    // actual source file so every weight-bearing ONNX/safetensors asset
                    // receives the model limit while tokenizer/config sidecars retain
                    // their narrower limits.
                    asset = downloadFile(
                            uri,
                            targetPath,
                            componentSource ? null : request.getAuthToken(),
                            Math.min(limits.maxBytesForFileName(filePath), remainingTotal),
                            needChecksum,
                            signal,
                            progressCallback);
                } catch (IOException e) {
                    if (isOptionalAuxiliaryFile(request, fileKey)) {
                        log.warn("Optional {} file '{}' was not available for {}: {}",
                                fileKey, filePath, request.getModelId(), e.getMessage());
                        continue;
                    }
                    throw e;
                }

                long fileBytes = asset.bytes();
                downloadedFiles.put(fileKey, targetPath);
                if (asset.sha256() != null) {
                    computedChecksums.put(fileKey, asset.sha256());
                }
                totalBytes += fileBytes;

                Long expectedSize = request.getExpectedSizes() == null
                        ? null : request.getExpectedSizes().get(fileKey);
                if (expectedSize != null && expectedSize > 0 && fileBytes != expectedSize) {
                    throw new IOException("Size mismatch for " + fileKey + ": expected "
                            + expectedSize + " bytes but got " + fileBytes);
                }
                if (expectedChecksum != null && !expectedChecksum.isBlank()) {
                    String actualChecksum = asset.sha256() != null
                            ? asset.sha256() : calculateSha256(targetPath);
                    if (!expectedChecksum.equalsIgnoreCase(actualChecksum)) {
                        throw new IOException("SHA-256 mismatch for " + fileKey + ": expected "
                                + expectedChecksum + " but got " + actualChecksum);
                    }
                }

                log.info("Downloaded {} ({} bytes)", fileName, fileBytes);
            }

            if (requiresCompleteTextModel(request)
                    && !downloadedFiles.containsKey(TextModelAssetMap.TOKENIZER_CONFIG)
                    && !downloadedFiles.containsKey(TextModelAssetMap.CHAT_TEMPLATE)) {
                throw new IOException("Runnable chat staging requires tokenizer_config.json or chat_template.jinja");
            }
            signal.checkpoint();

            // Reuse inline/pipelined checksum of model file (lazily compute only if absent;
            // never use Map.getOrDefault which eagerly re-reads 30-50GB from disk).
            Path modelPath = downloadedFiles.get("model");
            String checksum = null;
            if (modelPath != null) {
                checksum = computedChecksums.get("model");
                if (checksum == null) {
                    checksum = calculateSha256(modelPath);
                }
            }

            progressCallback.accept(DownloadProgress.completed(
                    "Downloaded " + downloadedFiles.size() + " files from "
                            + (componentSource
                                    ? "the public HTTPS component bundle"
                                    : request.getRepository())));

            long duration = System.currentTimeMillis() - startTime;

            return DownloadResult.builder()
                    .success(true)
                    .modelPath(downloadedFiles.get("model"))
                    .vocabPath(downloadedFiles.get("vocab"))
                    .tokenizerConfigPath(downloadedFiles.get("tokenizer_config"))
                    .downloadedFiles(downloadedFiles)
                    .checksum(checksum)
                    .totalBytes(totalBytes)
                    .durationMs(duration)
                    .build();

        } catch (CancellationException cancelled) {
            cleanupDownloadedFiles(downloadedFiles);
            throw cancelled;
        } catch (Exception e) {
            cleanupDownloadedFiles(downloadedFiles);
            String source = request != null ? request.getSourceReference() : null;
            log.error("Failed to download staged text-model source {} ({})",
                    source, e.getClass().getSimpleName());
            log.debug("Text-model download failure details for {}", source, e);
            progressCallback.accept(DownloadProgress.failed(e.getMessage()));
            return DownloadResult.failure("Download failed: " + e.getMessage());
        }
    }

    @Override
    public boolean isAvailable(DownloadRequest request) {
        try {
            URI uri;
            if (ComponentUrlDownloader.isComponentSource(
                    request == null ? null : request.getSource())) {
                TextModelAssetUrlMap urls = request.getTextAssetUrls();
                uri = requirePublicComponentUri(urls == null ? null : urls.getModel());
            } else {
                uri = buildDownloadUri(
                        requireRepositoryId(request == null ? null : request.getRepository()),
                        TextModelAssetMap.MODEL_CONFIG_FILE,
                        request == null ? null : request.getRevision());
            }
            try (SafeHttpTransport.Response response =
                         openFollowingRedirects(uri, null, "HEAD")) {
                return response.statusCode() == 200;
            }
        } catch (Exception e) {
            log.debug("Hugging Face model is not available: {}",
                    request != null ? request.getRepository() : null);
            return false;
        }
    }

    /**
     * Resolve a pasted repository/tree/blob/resolve reference through the Hugging
     * Face API. The returned revision is always an immutable commit and no model
     * candidate is silently selected when the repository contains more than one.
     */
    public HuggingFaceDiscovery discover(
            String reference,
            String revision,
            String authToken) throws IOException {
        HuggingFaceReference parsed = HuggingFaceReference.parse(reference, revision);
        URI apiUri = baseUri.resolve(
                "api/models/" + parsed.repository() + "/revision/"
                        + encodePathSegment(parsed.requestedRevision()));
        JsonNode model = fetchJson(apiUri, authToken);
        String resolvedRevision = model.path("sha").asText("").trim();
        if (!IMMUTABLE_REVISION.matcher(resolvedRevision).matches()) {
            throw new IOException("Hugging Face API did not return an immutable commit SHA");
        }

        JsonNode siblings = model.path("siblings");
        if (!siblings.isArray()) {
            throw new IOException("Hugging Face API response omitted repository files");
        }
        List<RepositoryFile> repositoryFiles = new ArrayList<>();
        for (JsonNode sibling : siblings) {
            String path = sibling.path("rfilename").asText("").trim();
            if (path.isEmpty()) {
                continue;
            }
            requireRepositoryRelativePath(path, "repository file");
            long size = sibling.path("size").asLong(-1L);
            if (size < 0L) {
                size = sibling.path("lfs").path("size").asLong(-1L);
            }
            repositoryFiles.add(new RepositoryFile(path, size));
            if (repositoryFiles.size() > 100_000) {
                throw new IOException("Hugging Face repository file list is unreasonably large");
            }
        }

        String scope = parsed.kind() == HuggingFaceReference.Kind.TREE
                ? parsed.requestedPath()
                : null;
        List<HuggingFaceDiscovery.ModelCandidate> candidates = repositoryFiles.stream()
                .filter(file -> withinScope(file.path(), scope))
                .filter(file -> isGgufOrGgml(file.path()))
                .map(file -> HuggingFaceDiscovery.ModelCandidate.builder()
                        .path(file.path())
                        .size(file.size())
                        .format(formatFor(file.path()))
                        .quantizationHint(quantizationHint(file.path()))
                        .build())
                .sorted(Comparator.comparing(HuggingFaceDiscovery.ModelCandidate::getPath))
                .toList();

        String selectedModel = null;
        if (parsed.requestedPathIsModel()) {
            selectedModel = parsed.requestedPath();
            String expected = selectedModel;
            if (repositoryFiles.stream().noneMatch(file -> file.path().equals(expected))) {
                throw new IOException("Hugging Face URL model path is absent at the resolved commit");
            }
        } else if (candidates.size() == 1) {
            selectedModel = candidates.get(0).getPath();
        }

        TextModelAssetMap assets = TextModelAssetMap.builder()
                .model(selectedModel)
                .tokenizer(findUnique(repositoryFiles, TextModelAssetMap.TOKENIZER_FILE))
                .tokenizerConfig(findUnique(repositoryFiles, TextModelAssetMap.TOKENIZER_CONFIG_FILE))
                .specialTokensMap(findUnique(repositoryFiles, TextModelAssetMap.SPECIAL_TOKENS_MAP_FILE))
                .addedTokens(findUnique(repositoryFiles, TextModelAssetMap.ADDED_TOKENS_FILE))
                .chatTemplate(findUnique(repositoryFiles, TextModelAssetMap.CHAT_TEMPLATE_FILE))
                .generationConfig(findUnique(repositoryFiles, TextModelAssetMap.GENERATION_CONFIG_FILE))
                .modelConfig(findUnique(repositoryFiles, TextModelAssetMap.MODEL_CONFIG_FILE))
                .textGeneration(findUnique(repositoryFiles, TextModelAssetMap.TEXT_GENERATION_FILE))
                .build();

        return HuggingFaceDiscovery.builder()
                .repository(parsed.repository())
                .requestedRevision(parsed.requestedRevision())
                .resolvedRevision(resolvedRevision)
                .requestedPath(parsed.requestedPath())
                .referenceType(parsed.kind().name().toLowerCase(Locale.ROOT))
                .discoveredAssets(assets)
                .modelCandidates(candidates)
                .requiresModelSelection(selectedModel == null && candidates.size() > 1)
                .build();
    }

    private void prepareResolvedRequest(DownloadRequest request) throws IOException {
        if (request == null) {
            throw new IllegalArgumentException("Hugging Face download request is required");
        }
        String input = request.getRepository();
        boolean resolve = requiresCompleteTextModel(request)
                || (input != null && input.contains("://"))
                || (request.getRevision() != null && !request.getRevision().isBlank());
        if (!resolve) {
            request.setRepository(requireRepositoryId(input));
            return;
        }

        HuggingFaceReference parsed = HuggingFaceReference.parse(input, request.getRevision());
        HuggingFaceDiscovery discovery = discover(input, request.getRevision(), request.getAuthToken());
        Map<String, String> resolvedAssets =
                new LinkedHashMap<>(discovery.getDiscoveredAssets().toFileMap());
        resolvedAssets.putAll(request.effectiveTextAssets().toFileMap());

        Map<String, String> urlOverrides = request.getTextAssetUrls() == null
                ? Map.of()
                : request.getTextAssetUrls().toUrlMap();
        for (Map.Entry<String, String> override : urlOverrides.entrySet()) {
            requirePublicComponentUri(override.getValue());
            resolvedAssets.put(
                    override.getKey(),
                    canonicalAssetFileName(
                            override.getKey(), request.getFormat(), override.getValue()));
        }

        TextModelAssetMap assets = TextModelAssetMap.fromFileMap(resolvedAssets);
        if (requiresCompleteTextModel(request)) {
            if (assets.getModel() == null && discovery.isRequiresModelSelection()) {
                throw new IllegalArgumentException(
                        "Hugging Face repository contains multiple GGUF/GGML models. "
                                + "Discover the repository and select one exact model path.");
            }
            List<String> missing = assets.missingRunnableChatAssets();
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException(
                        "Runnable Hugging Face text staging is missing: "
                                + String.join(", ", missing)
                                + ". Use discovery or provide explicit component URLs.");
            }
        }

        request.setRepository(discovery.getRepository());
        request.setRequestedRevision(discovery.getRequestedRevision());
        request.setRevision(discovery.getResolvedRevision());
        request.setSourceReference(
                "https://huggingface.co/" + discovery.getRepository()
                        + "/tree/" + discovery.getResolvedRevision());
        request.setTextAssets(assets);
        if (assets.getModel() != null) {
            request.setFormat(formatFor(assets.getModel()));
        }

        Map<String, String> provenance = new LinkedHashMap<>();
        for (Map.Entry<String, String> asset : assets.toFileMap().entrySet()) {
            String explicit = urlOverrides.get(asset.getKey());
            provenance.put(
                    asset.getKey(),
                    explicit == null
                            ? "hf://" + discovery.getRepository() + "@"
                                    + discovery.getResolvedRevision() + "/" + asset.getValue()
                            : sanitizedPublicUri(explicit));
        }
        request.setSourceAssetProvenance(provenance);
    }

    private void prepareComponentRequest(DownloadRequest request) throws IOException {
        if (request == null) {
            throw new IllegalArgumentException("HTTPS component download request is required");
        }
        if (!ComponentUrlDownloader.isComponentSource(request.getSource())) {
            throw new IllegalArgumentException("Invalid HTTPS component source");
        }
        if (request.getRepository() != null && !request.getRepository().isBlank()) {
            throw new IllegalArgumentException(
                    "HTTPS component staging is repository-free; do not provide repository");
        }
        if ((request.getRevision() != null && !request.getRevision().isBlank())
                || (request.getRequestedRevision() != null
                    && !request.getRequestedRevision().isBlank())) {
            throw new IllegalArgumentException(
                    "HTTPS component staging does not accept a repository revision");
        }
        if (request.getAuthToken() != null && !request.getAuthToken().isBlank()) {
            throw new IllegalArgumentException(
                    "HTTPS component staging accepts only public URLs and no auth token");
        }
        if (!request.effectiveFiles().isEmpty()) {
            throw new IllegalArgumentException(
                    "HTTPS component staging accepts URLs only, not repository-relative paths");
        }

        TextModelAssetUrlMap urls = request.getTextAssetUrls();
        if (urls == null) {
            throw new IllegalArgumentException(
                    "HTTPS component staging requires a complete textAssetUrls bundle");
        }
        List<String> missing = urls.missingRunnableChatAssets();
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(
                    "Runnable HTTPS component staging is missing: "
                            + String.join(", ", missing) + ".");
        }

        Map<String, String> provenance = new LinkedHashMap<>();
        Map<String, String> pinnedUrls = new LinkedHashMap<>();
        Map<String, String> pinnedRevisions = new LinkedHashMap<>();
        for (Map.Entry<String, String> asset : urls.toUrlMap().entrySet()) {
            URI uri = requirePublicComponentUri(asset.getValue());
            URI pinned = pinHuggingFaceComponentUri(uri, pinnedRevisions);
            String sanitized = sanitizedPublicUri(pinned.toString());
            pinnedUrls.put(asset.getKey(), sanitized);
            provenance.put(asset.getKey(), sanitized);
        }
        TextModelAssetUrlMap resolvedUrls = TextModelAssetUrlMap.fromUrlMap(pinnedUrls);
        URI modelUri = requirePublicComponentUri(resolvedUrls.getModel());
        if (!isGgufOrGgml(modelUri.getPath())) {
            throw new IllegalArgumentException(
                    "HTTPS component model URL must end in .gguf or .ggml");
        }

        request.setFormat(formatFor(modelUri.getPath()));
        request.setTextAssetUrls(resolvedUrls);
        request.setSourceReference(ComponentUrlDownloader.SOURCE);
        request.setSourceAssetProvenance(provenance);
    }

    private URI pinHuggingFaceComponentUri(
            URI uri,
            Map<String, String> pinnedRevisions) throws IOException {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!"huggingface.co".equals(host) && !"www.huggingface.co".equals(host)) {
            return uri;
        }

        HuggingFaceReference reference;
        try {
            reference = HuggingFaceReference.parse(uri.toString(), null);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid canonical Hugging Face component URL", invalid);
        }
        if (reference.requestedPath() == null
                || (reference.kind() != HuggingFaceReference.Kind.BLOB
                    && reference.kind() != HuggingFaceReference.Kind.RESOLVE)) {
            throw new IOException(
                    "Hugging Face component URLs must identify an exact blob/resolve file");
        }

        String revisionKey = reference.repository() + "@" + reference.requestedRevision();
        String pinnedRevision = pinnedRevisions.get(revisionKey);
        if (pinnedRevision == null) {
            if (IMMUTABLE_REVISION.matcher(reference.requestedRevision()).matches()) {
                pinnedRevision = reference.requestedRevision();
            } else {
                pinnedRevision = discover(
                        reference.canonicalReference(), null, null).getResolvedRevision();
            }
            pinnedRevisions.put(revisionKey, pinnedRevision);
        }
        return buildDownloadUri(
                reference.repository(), reference.requestedPath(), pinnedRevision);
    }

    private JsonNode fetchJson(URI uri, String authToken) throws IOException {
        try (SafeHttpTransport.Response response =
                     openFollowingRedirects(uri, authToken, "GET")) {
            int responseCode = response.statusCode();
            if (responseCode != 200) {
                throw new IOException("Hugging Face API returned HTTP " + responseCode);
            }
            long maximumBytes = limits.getConfigBytes();
            long declared = response.contentLength();
            if (declared > maximumBytes) {
                throw new IOException("Hugging Face API response exceeds the configured byte limit");
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (InputStream input = new BufferedInputStream(response.body())) {
                byte[] buffer = new byte[BUFFER_SIZE];
                long total = 0L;
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    total = Math.addExact(total, read);
                    if (total > maximumBytes) {
                        throw new IOException(
                                "Hugging Face API response exceeded the configured byte limit");
                    }
                    output.write(buffer, 0, read);
                }
            } catch (ArithmeticException overflow) {
                throw new IOException("Hugging Face API response byte count overflowed", overflow);
            }
            return OBJECT_MAPPER.readTree(output.toByteArray());
        }
    }

    private static String findUnique(List<RepositoryFile> files, String basename)
            throws IOException {
        List<String> matches = files.stream()
                .map(RepositoryFile::path)
                .filter(path -> path.equals(basename) || path.endsWith("/" + basename))
                .sorted()
                .toList();
        if (matches.contains(basename)) {
            return basename;
        }
        if (matches.size() > 1) {
            throw new IOException(
                    "Hugging Face repository contains ambiguous " + basename + " files: "
                            + String.join(", ", matches));
        }
        return matches.isEmpty() ? null : matches.get(0);
    }

    private static boolean withinScope(String path, String scope) {
        return scope == null || scope.isBlank()
                || path.equals(scope)
                || path.startsWith(scope.endsWith("/") ? scope : scope + "/");
    }

    private static boolean isGgufOrGgml(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".gguf") || lower.endsWith(".ggml");
    }

    private static String formatFor(String path) {
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".gguf")) {
            return "gguf";
        }
        if (lower.endsWith(".ggml")) {
            return "ggml";
        }
        if (lower.endsWith(".sdz")) {
            return "samediff";
        }
        if (lower.endsWith(".onnx")) {
            return "onnx";
        }
        return "gguf";
    }

    private static String quantizationHint(String path) {
        Matcher matcher = QUANTIZATION_HINT.matcher(getFileName(path));
        return matcher.find() ? matcher.group(1).toUpperCase(Locale.ROOT) : null;
    }

    private static String encodePathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private URI requirePublicComponentUri(String value) throws IOException {
        if (value == null || value.isBlank()) {
            throw new IOException("Text-model component URL is blank");
        }
        URI uri;
        try {
            uri = URI.create(value.trim());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid text-model component URL", invalid);
        }
        if (uri.getQuery() != null) {
            throw new IOException(
                    "Text-model component URLs cannot contain query parameters; use the Hugging Face token field for authentication");
        }
        return validateRemoteUri(uri);
    }

    private static String sanitizedPublicUri(String value) {
        URI uri = URI.create(value.trim());
        try {
            return new URI(
                    uri.getScheme(),
                    null,
                    uri.getHost(),
                    uri.getPort(),
                    uri.getPath(),
                    null,
                    null).toString();
        } catch (URISyntaxException impossible) {
            throw new IllegalArgumentException("Invalid component URL", impossible);
        }
    }

    private static String canonicalAssetFileName(String key, String format, String source) {
        if (TextModelAssetMap.MODEL.equals(key)) {
            String sourceName = getFileName(source == null ? "" : source);
            String lower = sourceName.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".gguf") || lower.endsWith(".ggml")
                    || lower.endsWith(".sdz") || lower.endsWith(".onnx")) {
                return sourceName;
            }
            return "model." + ("ggml".equalsIgnoreCase(format) ? "ggml"
                    : "samediff".equalsIgnoreCase(format) ? "sdz"
                    : "onnx".equalsIgnoreCase(format) ? "onnx" : "gguf");
        }
        return switch (key) {
            case TextModelAssetMap.TOKENIZER -> TextModelAssetMap.TOKENIZER_FILE;
            case TextModelAssetMap.TOKENIZER_CONFIG -> TextModelAssetMap.TOKENIZER_CONFIG_FILE;
            case TextModelAssetMap.SPECIAL_TOKENS_MAP -> TextModelAssetMap.SPECIAL_TOKENS_MAP_FILE;
            case TextModelAssetMap.ADDED_TOKENS -> TextModelAssetMap.ADDED_TOKENS_FILE;
            case TextModelAssetMap.CHAT_TEMPLATE -> TextModelAssetMap.CHAT_TEMPLATE_FILE;
            case TextModelAssetMap.GENERATION_CONFIG -> TextModelAssetMap.GENERATION_CONFIG_FILE;
            case TextModelAssetMap.MODEL_CONFIG -> TextModelAssetMap.MODEL_CONFIG_FILE;
            case TextModelAssetMap.TEXT_GENERATION -> TextModelAssetMap.TEXT_GENERATION_FILE;
            default -> getFileName(source);
        };
    }

    private record RepositoryFile(String path, long size) {
    }

    private URI buildDownloadUri(String repo, String filePath, String revision) {
        String repositoryId = requireRepositoryId(repo);
        String safePath = requireRepositoryRelativePath(filePath, "asset path");
        String rev = revision == null || revision.isBlank() ? "main" : revision.trim();
        if (!SAFE_REVISION.matcher(rev).matches()
                || rev.contains("//")
                || hasDotSegment(rev)) {
            throw new IllegalArgumentException("Invalid Hugging Face revision");
        }
        return baseUri.resolve(repositoryId + "/resolve/" + rev + "/" + safePath);
    }

    /**
     * Resolve the complete Hugging Face file set for a request. Offline chat projects need
     * more than graph weights: the native tokenizer, its chat template, and the model metadata
     * used to derive the strict SDX text-generation graph contract all travel through staging.
     */
    static Map<String, String> filesForRequest(DownloadRequest request) {
        if (request == null) {
            return Map.of();
        }
        if (ComponentUrlDownloader.isComponentSource(request.getSource())) {
            TextModelAssetUrlMap urls = request.getTextAssetUrls();
            if (urls == null) {
                throw new IllegalArgumentException(
                        "HTTPS component staging requires textAssetUrls");
            }
            List<String> missing = urls.missingRunnableChatAssets();
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException(
                        "Runnable HTTPS component staging is missing: "
                                + String.join(", ", missing) + ".");
            }
            Map<String, String> files = new LinkedHashMap<>();
            for (Map.Entry<String, String> asset : urls.toUrlMap().entrySet()) {
                files.put(
                        asset.getKey(),
                        canonicalAssetFileName(
                                asset.getKey(), request.getFormat(), asset.getValue()));
            }
            return files;
        }
        Map<String, String> files = new LinkedHashMap<>(request.effectiveFiles());
        if (requiresCompleteTextModel(request)) {
            TextModelAssetMap assets = request.effectiveTextAssets().withHuggingFaceDefaults();
            List<String> missing = assets.missingRunnableChatAssets();
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException(
                        "Runnable Hugging Face text staging is missing: "
                                + String.join(", ", missing)
                                + ". Select the exact model file and complete tokenizer/config assets.");
            }
            files.putAll(assets.toFileMap());
            return files;
        }
        if (files.isEmpty()) {
            files.put(TextModelAssetMap.MODEL, "onnx/model.onnx");
            files.put("vocab", "vocab.txt");
            files.put(TextModelAssetMap.TOKENIZER_CONFIG, TextModelAssetMap.TOKENIZER_CONFIG_FILE);
        }
        return files;
    }

    private static boolean requiresCompleteTextModel(DownloadRequest request) {
        if (request == null) {
            return false;
        }
        boolean projectOutput = "kproject".equalsIgnoreCase(request.getOutputFormat());
        boolean llm = request.getModelType() != null && request.getModelType().isLlm();
        return projectOutput || llm;
    }

    static boolean isOptionalAuxiliaryFile(DownloadRequest request, String fileKey) {
        if (request == null || fileKey == null) {
            return false;
        }
        if (TextModelAssetMap.GENERATION_CONFIG.equals(fileKey)
                || TextModelAssetMap.SPECIAL_TOKENS_MAP.equals(fileKey)
                || TextModelAssetMap.ADDED_TOKENS.equals(fileKey)
                || TextModelAssetMap.CHAT_TEMPLATE.equals(fileKey)) {
            return true;
        }
        if (requiresCompleteTextModel(request)) {
            return TextModelAssetMap.TOKENIZER_CONFIG.equals(fileKey);
        }
        String format = request.getFormat() != null ? request.getFormat().trim().toLowerCase() : "";
        if (!"gguf".equals(format) && !"ggml".equals(format)) {
            return false;
        }
        return "vocab".equals(fileKey)
                || "tokenizer".equals(fileKey)
                || "tokenizer_config".equals(fileKey);
    }

    private static String getFileName(String path) {
        int lastSlash = path.lastIndexOf('/');
        return lastSlash >= 0 ? path.substring(lastSlash + 1) : path;
    }

    private record DownloadedAsset(long bytes, String sha256) { }
    private record ParsedContentRange(long start, long end, long totalLength) { }
    private record ByteRange(long start, long end) {
        long length() { return end - start + 1L; }
    }
    private static final class RangeUnsupportedException extends IOException {
        RangeUnsupportedException(String message) { super(message); }
    }

    private DownloadedAsset downloadFile(
            URI uri,
            Path destination,
            String authToken,
            long maximumBytes,
            boolean computeChecksum,
            StagingCancellation cancellation,
            Consumer<DownloadProgress> progressCallback) throws IOException {
        cancellation.checkpoint();
        final int explicitConcurrency = stagingDownloadConcurrencyExplicit();
        final int probeConcurrency = explicitConcurrency > 0 ? explicitConcurrency : DEFAULT_CONCURRENCY;
        final long explicitChunkBytes = stagingDownloadChunkBytesExplicit();
        final long probeChunkBytes = explicitChunkBytes > 0L ? explicitChunkBytes : DEFAULT_CHUNK_BYTES;
        final long parallelMinBytes = stagingParallelMinBytes();

        // Try native Xet CAS/XORB protocol first for large HuggingFace model assets (bypassing
        // uncompressed cas-bridge proxy and enabling cross-model chunk deduplication).
        if (computeChecksum
                && XetCasClient.isEnabled()
                && maximumBytes >= XetCasClient.minBytes()
                && XetCasClient.parseResolveUri(uri) != null) {
            try {
                String xetFileName = destination.getFileName().toString();
                AtomicLong xetLastMs = new AtomicLong(System.currentTimeMillis());
                AtomicLong xetLastBytes = new AtomicLong(0L);
                XetCasClient.DownloadOutcome outcome = XetCasClient.shared().tryDownload(
                        uri, destination, authToken, -1L, maximumBytes,
                        explicitConcurrency > 0 ? explicitConcurrency : -1,
                        true,
                        candidate -> validateRemoteUri(candidate),
                        (written, total) -> {
                            cancellation.checkpoint();
                            long now = System.currentTimeMillis();
                            long prevMs = xetLastMs.get();
                            if (now - prevMs >= 500L && xetLastMs.compareAndSet(prevMs, now)) {
                                long prevBytes = xetLastBytes.getAndSet(written);
                                long elapsed = now - prevMs;
                                long bps = elapsed > 0 ? ((written - prevBytes) * 1000L) / elapsed : 0L;
                                progressCallback.accept(DownloadProgress.downloading(
                                        xetFileName, written, total, bps));
                            }
                        });
                if (outcome.usedXet()) {
                    String sha = outcome.sha256Hex() != null ? "sha256:" + outcome.sha256Hex() : null;
                    return new DownloadedAsset(outcome.bytesWritten(), sha);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Hugging Face Xet download interrupted", ie);
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (IOException xetErr) {
                log.warn("Xet CAS download failed for {} ({}); falling back to parallel HTTP range",
                        destination.getFileName(), xetErr.getMessage());
            }
        }

        boolean allowRangeProbe = probeConcurrency > 1 && maximumBytes >= parallelMinBytes;
        boolean disableRangeForFile = false;
        boolean rangeFallbackUsed = false;

        Path pending = destination.resolveSibling(
                "." + destination.getFileName() + ".part-" + UUID.randomUUID());
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                cancellation.checkpoint();
                String initialRange = (allowRangeProbe && !disableRangeForFile)
                        ? ("bytes=0-" + (probeChunkBytes - 1L))
                        : null;
                try (SafeHttpTransport.Response response =
                             openFollowingRedirects(uri, authToken, "GET", initialRange)) {
                    int responseCode = response.statusCode();
                    if (responseCode == 416 && initialRange != null) {
                        disableRangeForFile = true;
                        continue;
                    }
                    if (responseCode != 200 && responseCode != 206) {
                        throw new IOException("Hugging Face returned HTTP " + responseCode);
                    }
                    ParsedContentRange cr = responseCode == 206
                            ? parseContentRange(response.header("Content-Range"))
                            : null;
                    if (responseCode == 206 && (cr == null || cr.start() != 0L)) {
                        if (!rangeFallbackUsed) {
                            disableRangeForFile = true;
                            rangeFallbackUsed = true;
                            continue;
                        }
                        throw new IOException("Hugging Face returned invalid Content-Range header");
                    }

                    long contentLength = response.contentLength();
                    long totalLength = (cr != null && cr.totalLength() > 0L) ? cr.totalLength() : contentLength;
                    if (totalLength > maximumBytes) {
                        throw new IOException("Hugging Face asset exceeds its configured byte limit");
                    }

                    Files.createDirectories(destination.getParent());
                    String fileName = destination.getFileName().toString();
                    boolean useParallel = responseCode == 206
                            && cr != null
                            && cr.totalLength() > cr.end() + 1L
                            && cr.totalLength() >= parallelMinBytes;

                    DownloadedAsset asset;
                    if (useParallel) {
                        int effectiveConcurrency = explicitConcurrency > 0
                                ? explicitConcurrency
                                : (cr.totalLength() >= HUGE_FILE_THRESHOLD_BYTES
                                        ? HUGE_FILE_CONCURRENCY : DEFAULT_CONCURRENCY);
                        long effectiveChunkBytes = explicitChunkBytes > 0L
                                ? explicitChunkBytes
                                : adaptiveChunkBytes(cr.totalLength());
                        try {
                            asset = downloadFileParallel(
                                    uri, response.uri(), response, cr, authToken, pending,
                                    fileName, effectiveConcurrency, effectiveChunkBytes,
                                    computeChecksum, cancellation, progressCallback);
                        } catch (RangeUnsupportedException unsupported) {
                            Files.deleteIfExists(pending);
                            if (!rangeFallbackUsed) {
                                disableRangeForFile = true;
                                rangeFallbackUsed = true;
                                continue;
                            }
                            throw new IOException("Range download failed for " + fileName, unsupported);
                        }
                    } else {
                        asset = downloadFileSingleStream(
                                response, pending, fileName, totalLength, maximumBytes,
                                computeChecksum, cancellation, progressCallback);
                        if (cr != null && asset.bytes() != cr.totalLength()) {
                            throw new IOException("Truncated partial Hugging Face download for " + fileName);
                        }
                    }

                    cancellation.checkpoint();
                    try {
                        Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(pending, destination, StandardCopyOption.REPLACE_EXISTING);
                    }
                    return asset;
                }
            }
            throw new IOException("Failed to download Hugging Face asset " + destination.getFileName());
        } catch (ArithmeticException overflow) {
            throw new IOException("Hugging Face asset byte count overflowed", overflow);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private DownloadedAsset downloadFileSingleStream(
            SafeHttpTransport.Response response,
            Path pending,
            String fileName,
            long contentLength,
            long maximumBytes,
            boolean computeChecksum,
            StagingCancellation cancellation,
            Consumer<DownloadProgress> progressCallback) throws IOException {
        MessageDigest digest = computeChecksum ? newSha256Digest() : null;
        long bytesDownloaded = 0L;
        long lastProgressUpdate = System.currentTimeMillis();
        long bytesAtLastUpdate = 0L;
        try (InputStream input = new BufferedInputStream(response.body(), BUFFER_SIZE);
             OutputStream output = new BufferedOutputStream(Files.newOutputStream(pending), BUFFER_SIZE)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int bytesRead;
            while ((bytesRead = input.read(buffer)) != -1) {
                cancellation.checkpoint();
                bytesDownloaded = Math.addExact(bytesDownloaded, bytesRead);
                if (bytesDownloaded > maximumBytes) {
                    throw new IOException("Hugging Face asset exceeded its configured byte limit");
                }
                output.write(buffer, 0, bytesRead);
                if (digest != null) {
                    digest.update(buffer, 0, bytesRead);
                }

                long now = System.currentTimeMillis();
                if (now - lastProgressUpdate >= 500L) {
                    long elapsed = now - lastProgressUpdate;
                    long bytesDelta = bytesDownloaded - bytesAtLastUpdate;
                    long bytesPerSecond = elapsed > 0L
                            ? (bytesDelta * 1000L) / elapsed
                            : 0L;
                    progressCallback.accept(DownloadProgress.downloading(
                            fileName,
                            bytesDownloaded,
                            contentLength,
                            bytesPerSecond));
                    lastProgressUpdate = now;
                    bytesAtLastUpdate = bytesDownloaded;
                }
            }
        }
        return new DownloadedAsset(bytesDownloaded, digest != null ? formatSha256(digest.digest()) : null);
    }

    private DownloadedAsset downloadFileParallel(
            URI initialUri,
            URI resolvedUri,
            SafeHttpTransport.Response initialResponse,
            ParsedContentRange firstRange,
            String authToken,
            Path pending,
            String fileName,
            int concurrency,
            long chunkBytes,
            boolean computeChecksum,
            StagingCancellation cancellation,
            Consumer<DownloadProgress> progressCallback) throws IOException {
        long totalLength = firstRange.totalLength();
        long firstEnd = firstRange.end();
        long remaining = totalLength - (firstEnd + 1L);
        long minDynamicChunk = Math.min(chunkBytes, 4L * 1024L * 1024L);
        long perWorkerChunk = Math.min(chunkBytes,
                Math.max(minDynamicChunk, (remaining + concurrency - 1L) / concurrency));

        List<ByteRange> allChunks = new ArrayList<>();
        allChunks.add(new ByteRange(0L, firstEnd));
        for (long pos = firstEnd + 1L; pos < totalLength; pos += perWorkerChunk) {
            long end = Math.min(totalLength - 1L, pos + perWorkerChunk - 1L);
            allChunks.add(new ByteRange(pos, end));
        }

        // Pre-allocate target file once to eliminate kernel inode-size lock contention across workers.
        try (RandomAccessFile raf = new RandomAccessFile(pending.toFile(), "rw")) {
            raf.setLength(totalLength);
        }

        int totalChunks = allChunks.size();
        boolean[] completedChunkFlags = new boolean[totalChunks];
        Object hasherMonitor = new Object();
        AtomicBoolean allChunksReady = new AtomicBoolean(false);
        AtomicBoolean hasherStop = new AtomicBoolean(false);

        // Pipelined sequential frontier SHA-256 hasher reads chunks [0..N-1] in order while hot in page cache.
        ExecutorService hasherExec = computeChecksum
                ? Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "kompile-staging-sha256");
                    t.setDaemon(true);
                    return t;
                })
                : null;
        Future<String> hashFuture = hasherExec != null
                ? hasherExec.submit(() -> hashChunksSequentially(
                        pending, allChunks, completedChunkFlags, hasherMonitor, allChunksReady, hasherStop))
                : null;

        ConcurrentLinkedQueue<Integer> pendingQueue = new ConcurrentLinkedQueue<>();
        for (int i = 1; i < totalChunks; i++) {
            pendingQueue.add(i);
        }

        AtomicLong fileDownloaded = new AtomicLong(0L);
        AtomicLong lastProgressUpdate = new AtomicLong(System.currentTimeMillis());
        AtomicLong bytesAtLastUpdate = new AtomicLong(0L);
        Object progressLock = new Object();
        Object uriRefreshLock = new Object();
        AtomicReference<URI> activeUri = new AtomicReference<>(resolvedUri);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean rangeUnsupported = new AtomicBoolean(false);

        int bgWorkers = Math.min(Math.max(0, concurrency - 1), pendingQueue.size());
        AtomicInteger threadNum = new AtomicInteger(1);
        ExecutorService pool = bgWorkers > 0
                ? Executors.newFixedThreadPool(bgWorkers, r -> {
                    Thread t = new Thread(r, "kompile-staging-dl-" + threadNum.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                })
                : null;

        List<Future<?>> futures = new ArrayList<>(bgWorkers);
        java.util.Set<StagingStreamTracker> activeStreams = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.concurrent.ScheduledExecutorService watchdog =
                Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "kompile-staging-dl-watchdog");
                    t.setDaemon(true);
                    return t;
                });
        watchdog.scheduleAtFixedRate(() -> {
            long now = System.nanoTime();
            for (StagingStreamTracker tracker : activeStreams) {
                long idleNanos = now - tracker.lastActivityNanos;
                long ageNanos = now - tracker.startedNanos;
                boolean stalled = idleNanos >= STALL_TIMEOUT_NANOS;
                boolean slowDrip = !stalled && ageNanos >= MIN_THROUGHPUT_GRACE_NANOS
                        && (tracker.bytesReceived * 1_000_000_000L) / Math.max(1L, ageNanos)
                                < MIN_THROUGHPUT_BYTES_PER_SEC;
                if (stalled || slowDrip) {
                    tracker.abort();
                }
            }
        }, 2000L, 2000L, TimeUnit.MILLISECONDS);
        Throwable failure = null;
        try (FileChannel channel = FileChannel.open(pending, StandardOpenOption.WRITE)) {
            Runnable workerTask = () -> {
                byte[] readBuf = new byte[BUFFER_SIZE];
                ByteBuffer directWriteBuf = ByteBuffer.allocateDirect(WRITE_BATCH_BYTES);
                try {
                    while (!cancelled.get()) {
                        cancellation.checkpoint();
                        Integer idx = pendingQueue.poll();
                        if (idx == null) {
                            return;
                        }
                        downloadStagingRangeChunk(
                                initialUri, activeUri, uriRefreshLock, authToken,
                                allChunks.get(idx), channel, readBuf, directWriteBuf, activeStreams,
                                fileDownloaded, lastProgressUpdate, bytesAtLastUpdate, progressLock,
                                fileName, totalLength, cancellation, progressCallback,
                                cancelled, rangeUnsupported);
                        signalChunkReady(completedChunkFlags, idx, hasherMonitor);
                    }
                } catch (RangeUnsupportedException unsupported) {
                    rangeUnsupported.set(true);
                    cancelled.set(true);
                    throw new RuntimeException(unsupported);
                } catch (CancellationException ce) {
                    cancelled.set(true);
                    throw ce;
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
                byte[] mainReadBuf = new byte[BUFFER_SIZE];
                ByteBuffer mainDirectWriteBuf = ByteBuffer.allocateDirect(WRITE_BATCH_BYTES);
                ByteRange chunk0 = allChunks.get(0);
                try {
                    streamStagingChunkToChannel(
                            initialResponse.body(), chunk0, channel, mainReadBuf, mainDirectWriteBuf, activeStreams,
                            fileDownloaded, lastProgressUpdate, bytesAtLastUpdate, progressLock,
                            fileName, totalLength, cancellation, progressCallback, cancelled);
                } catch (IOException chunk0Error) {
                    if (cancelled.get()) {
                        throw chunk0Error;
                    }
                    downloadStagingRangeChunk(
                            initialUri, activeUri, uriRefreshLock, authToken,
                            chunk0, channel, mainReadBuf, mainDirectWriteBuf, activeStreams,
                            fileDownloaded, lastProgressUpdate, bytesAtLastUpdate, progressLock,
                            fileName, totalLength, cancellation, progressCallback,
                            cancelled, rangeUnsupported);
                }
                signalChunkReady(completedChunkFlags, 0, hasherMonitor);

                while (!cancelled.get()) {
                    cancellation.checkpoint();
                    Integer idx = pendingQueue.poll();
                    if (idx == null) {
                        break;
                    }
                    downloadStagingRangeChunk(
                            initialUri, activeUri, uriRefreshLock, authToken,
                            allChunks.get(idx), channel, mainReadBuf, mainDirectWriteBuf, activeStreams,
                            fileDownloaded, lastProgressUpdate, bytesAtLastUpdate, progressLock,
                            fileName, totalLength, cancellation, progressCallback,
                            cancelled, rangeUnsupported);
                    signalChunkReady(completedChunkFlags, idx, hasherMonitor);
                }
            } catch (Throwable t) {
                cancelled.set(true);
                failure = t;
            } finally {
                watchdog.shutdownNow();
                if (failure != null || cancelled.get()) {
                    for (StagingStreamTracker tracker : activeStreams) {
                        tracker.abort();
                    }
                }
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
                if (hasherExec != null) {
                    if (failure != null || cancelled.get()) {
                        hasherStop.set(true);
                        synchronized (hasherMonitor) {
                            hasherMonitor.notifyAll();
                        }
                        hasherExec.shutdownNow();
                    } else {
                        allChunksReady.set(true);
                        synchronized (hasherMonitor) {
                            hasherMonitor.notifyAll();
                        }
                        hasherExec.shutdown();
                    }
                }
            }
        }

        if (rangeUnsupported.get()) {
            throw new RangeUnsupportedException("Server did not honor byte range for " + fileName);
        }
        if (failure != null) {
            if (failure instanceof CancellationException ce) throw ce;
            if (failure instanceof IOException io) throw io;
            if (failure instanceof RuntimeException re && re.getCause() instanceof IOException io) throw io;
            throw new IOException("Parallel Hugging Face download failed for " + fileName + ": " + failure.getMessage(), failure);
        }
        long totalWritten = fileDownloaded.get();
        if (totalWritten != totalLength) {
            throw new IOException("Truncated parallel Hugging Face download for " + fileName
                    + ": expected " + totalLength + " bytes, received " + totalWritten);
        }
        String sha256 = null;
        if (hashFuture != null) {
            try {
                sha256 = hashFuture.get();
            } catch (ExecutionException ee) {
                if (ee.getCause() instanceof IOException io) throw io;
                throw new IOException("Failed computing SHA-256 for " + fileName, ee.getCause());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted computing SHA-256 for " + fileName, ie);
            }
        }
        return new DownloadedAsset(totalWritten, sha256);
    }

    private static final class StagingStreamTracker {
        final long startedNanos;
        volatile long lastActivityNanos;
        volatile long bytesReceived;
        final InputStream stream;

        StagingStreamTracker(InputStream stream, long nowNanos) {
            this.stream = stream;
            this.startedNanos = nowNanos;
            this.lastActivityNanos = nowNanos;
        }

        void abort() {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void downloadStagingRangeChunk(
            URI initialUri,
            AtomicReference<URI> activeUri,
            Object uriRefreshLock,
            String authToken,
            ByteRange range,
            FileChannel channel,
            byte[] readBuf,
            ByteBuffer directWriteBuf,
            java.util.Set<StagingStreamTracker> activeStreams,
            AtomicLong fileDownloaded,
            AtomicLong lastProgressUpdate,
            AtomicLong bytesAtLastUpdate,
            Object progressLock,
            String fileName,
            long totalLength,
            StagingCancellation cancellation,
            Consumer<DownloadProgress> progressCallback,
            AtomicBoolean cancelled,
            AtomicBoolean rangeUnsupported) throws IOException {
        final int maxChunkAttempts = 5;
        final String rangeHeader = "bytes=" + range.start() + "-" + range.end();
        IOException lastError = null;
        for (int attempt = 1; attempt <= maxChunkAttempts; attempt++) {
            cancellation.checkpoint();
            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                throw new IOException("Download cancelled");
            }
            URI target = activeUri.get();
            try (SafeHttpTransport.Response response =
                         openFollowingRedirects(target, authToken, "GET", rangeHeader)) {
                int status = response.statusCode();
                if ((status == 401 || status == 403 || status == 410) && !target.equals(initialUri)) {
                    synchronized (uriRefreshLock) {
                        if (activeUri.get().equals(target)) {
                            try (SafeHttpTransport.Response refreshed =
                                         openFollowingRedirects(initialUri, authToken, "GET", rangeHeader)) {
                                int rStatus = refreshed.statusCode();
                                if (rStatus == 206 || (rStatus == 200 && range.start() == 0L)) {
                                    activeUri.set(refreshed.uri());
                                    streamStagingChunkToChannel(
                                            refreshed.body(), range, channel, readBuf, directWriteBuf, activeStreams,
                                            fileDownloaded, lastProgressUpdate, bytesAtLastUpdate, progressLock,
                                            fileName, totalLength, cancellation, progressCallback, cancelled);
                                    return;
                                }
                                status = rStatus;
                            }
                        } else {
                            attempt--;
                            continue;
                        }
                    }
                }
                if (status == 200 && range.start() > 0L) {
                    rangeUnsupported.set(true);
                    cancelled.set(true);
                    throw new RangeUnsupportedException("Server returned HTTP 200 instead of 206 for " + rangeHeader);
                }
                if (status != 206 && !(status == 200 && range.start() == 0L)) {
                    if ((status == 429 || status == 500 || status == 502 || status == 503 || status == 504)
                            && attempt < maxChunkAttempts) {
                        sleepBackoff(attempt);
                        continue;
                    }
                    throw new IOException("Hugging Face returned HTTP " + status + " for range " + rangeHeader);
                }
                streamStagingChunkToChannel(
                        response.body(), range, channel, readBuf, directWriteBuf, activeStreams,
                        fileDownloaded, lastProgressUpdate, bytesAtLastUpdate, progressLock,
                        fileName, totalLength, cancellation, progressCallback, cancelled);
                return;
            } catch (RangeUnsupportedException | CancellationException fatal) {
                throw fatal;
            } catch (IOException io) {
                lastError = io;
                if (cancelled.get() || attempt >= maxChunkAttempts) {
                    throw io;
                }
                sleepBackoff(attempt);
            }
        }
        throw lastError != null ? lastError
                : new IOException("Failed downloading chunk " + rangeHeader + " of " + fileName);
    }

    private void streamStagingChunkToChannel(
            InputStream body,
            ByteRange range,
            FileChannel channel,
            byte[] readBuf,
            ByteBuffer directWriteBuf,
            java.util.Set<StagingStreamTracker> activeStreams,
            AtomicLong fileDownloaded,
            AtomicLong lastProgressUpdate,
            AtomicLong bytesAtLastUpdate,
            Object progressLock,
            String fileName,
            long totalLength,
            StagingCancellation cancellation,
            Consumer<DownloadProgress> progressCallback,
            AtomicBoolean cancelled) throws IOException {
        long chunkWritten = 0L;
        long expectedLen = range.length();
        long batchStartOffset = range.start();
        long lastFlushNanos = System.nanoTime();
        boolean completed = false;
        directWriteBuf.clear();
        StagingStreamTracker tracker = new StagingStreamTracker(body, lastFlushNanos);
        activeStreams.add(tracker);
        try (InputStream in = body) {
            while (true) {
                cancellation.checkpoint();
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    throw new IOException("Download cancelled");
                }
                int maxRead = (int) Math.min(directWriteBuf.remaining(),
                        Math.min(readBuf.length, expectedLen - (chunkWritten + directWriteBuf.position()) + 1L));
                if (maxRead <= 0) {
                    maxRead = Math.min(readBuf.length, directWriteBuf.remaining());
                }
                int n = in.read(readBuf, 0, maxRead);
                if (n == -1) {
                    break;
                }
                if (n == 0) {
                    continue;
                }
                long nowNanos = System.nanoTime();
                tracker.lastActivityNanos = nowNanos;
                tracker.bytesReceived += n;
                directWriteBuf.put(readBuf, 0, n);
                int batchFill = directWriteBuf.position();
                if (chunkWritten + batchFill > expectedLen) {
                    throw new IOException("Chunk overflow for " + fileName);
                }
                if (!directWriteBuf.hasRemaining()
                        || chunkWritten + batchFill == expectedLen
                        || (nowNanos - lastFlushNanos) >= WRITE_BATCH_MAX_AGE_NANOS) {
                    directWriteBuf.flip();
                    writeFullyDirectAt(channel, directWriteBuf, batchStartOffset);
                    directWriteBuf.clear();
                    chunkWritten += batchFill;
                    batchStartOffset += batchFill;
                    long totalNow = fileDownloaded.addAndGet(batchFill);
                    lastFlushNanos = nowNanos;
                    maybeEmitStagingProgress(
                            totalNow, totalLength, fileName,
                            lastProgressUpdate, bytesAtLastUpdate, progressLock, progressCallback);
                }
            }
            int remainingFill = directWriteBuf.position();
            if (remainingFill > 0) {
                directWriteBuf.flip();
                writeFullyDirectAt(channel, directWriteBuf, batchStartOffset);
                directWriteBuf.clear();
                chunkWritten += remainingFill;
                long totalNow = fileDownloaded.addAndGet(remainingFill);
                maybeEmitStagingProgress(
                        totalNow, totalLength, fileName,
                        lastProgressUpdate, bytesAtLastUpdate, progressLock, progressCallback);
            }
            if (chunkWritten != expectedLen) {
                throw new IOException("Truncated chunk for " + fileName
                        + ": expected " + expectedLen + " bytes, received " + chunkWritten);
            }
            completed = true;
        } finally {
            activeStreams.remove(tracker);
            if (!completed && chunkWritten > 0L) {
                fileDownloaded.addAndGet(-chunkWritten);
            }
        }
    }

    private static void writeFullyDirectAt(FileChannel channel, ByteBuffer bb, long position) throws IOException {
        long pos = position;
        while (bb.hasRemaining()) {
            pos += channel.write(bb, pos);
        }
    }

    private static void maybeEmitStagingProgress(
            long totalNow,
            long totalLength,
            String fileName,
            AtomicLong lastProgressUpdate,
            AtomicLong bytesAtLastUpdate,
            Object progressLock,
            Consumer<DownloadProgress> progressCallback) {
        if (progressCallback == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long prev = lastProgressUpdate.get();
        if (now - prev >= 500L && lastProgressUpdate.compareAndSet(prev, now)) {
            synchronized (progressLock) {
                long elapsed = now - prev;
                long bytesDelta = totalNow - bytesAtLastUpdate.getAndSet(totalNow);
                long bytesPerSecond = elapsed > 0L ? Math.max(0L, (bytesDelta * 1000L) / elapsed) : 0L;
                progressCallback.accept(DownloadProgress.downloading(
                        fileName, totalNow, totalLength, bytesPerSecond));
            }
        }
    }

    private static void signalChunkReady(boolean[] flags, int index, Object monitor) {
        synchronized (monitor) {
            flags[index] = true;
            monitor.notifyAll();
        }
    }

    private static String hashChunksSequentially(
            Path file,
            List<ByteRange> chunks,
            boolean[] completedFlags,
            Object monitor,
            AtomicBoolean allDone,
            AtomicBoolean stop) throws IOException {
        MessageDigest digest = newSha256Digest();
        byte[] buf = new byte[SHA256_BUFFER_SIZE];
        ByteBuffer bb = ByteBuffer.wrap(buf);
        try (FileChannel readChannel = FileChannel.open(file, StandardOpenOption.READ)) {
            int nextIdx = 0;
            while (nextIdx < chunks.size()) {
                synchronized (monitor) {
                    while (!completedFlags[nextIdx] && !stop.get()) {
                        if (allDone.get() && !completedFlags[nextIdx]) {
                            throw new IOException("Chunk " + nextIdx + " missing during frontier SHA-256");
                        }
                        try {
                            monitor.wait(250L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Interrupted during frontier SHA-256", ie);
                        }
                    }
                    if (stop.get()) {
                        return null;
                    }
                }
                ByteRange range = chunks.get(nextIdx);
                long pos = range.start();
                long remaining = range.length();
                while (remaining > 0L) {
                    bb.clear();
                    int toRead = (int) Math.min(buf.length, remaining);
                    bb.limit(toRead);
                    int n = readChannel.read(bb, pos);
                    if (n <= 0) {
                        throw new IOException("Unexpected EOF hashing chunk " + nextIdx);
                    }
                    digest.update(buf, 0, n);
                    pos += n;
                    remaining -= n;
                }
                nextIdx++;
            }
        }
        return formatSha256(digest.digest());
    }

    private static void sleepBackoff(int attempt) throws IOException {
        try {
            Thread.sleep(Math.min(5000L, 250L << Math.min(4, attempt - 1)));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting to retry chunk", ie);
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

    private static int stagingDownloadConcurrencyExplicit() {
        String raw = System.getProperty("kompile.hf.download.concurrency");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_HF_DOWNLOAD_CONCURRENCY");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                return Math.max(1, Math.min(MAX_CONCURRENCY, Integer.parseInt(raw.trim())));
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return -1;
    }

    private static long stagingDownloadChunkBytesExplicit() {
        String raw = System.getProperty("kompile.hf.download.chunkBytes");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_HF_DOWNLOAD_CHUNK_BYTES");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                return Math.max(4096L, Math.min(MAX_CHUNK_BYTES, Long.parseLong(raw.trim())));
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return -1L;
    }

    private static long stagingParallelMinBytes() {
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

    private static long adaptiveChunkBytes(long totalLength) {
        if (totalLength >= LARGE_FILE_THRESHOLD_BYTES) {
            return LARGE_CHUNK_BYTES;
        }
        if (totalLength >= MEDIUM_FILE_THRESHOLD_BYTES) {
            return MEDIUM_CHUNK_BYTES;
        }
        return DEFAULT_CHUNK_BYTES;
    }

    private SafeHttpTransport.Response openFollowingRedirects(
            URI initial,
            String authToken,
            String requestMethod) throws IOException {
        return openFollowingRedirects(initial, authToken, requestMethod, null);
    }

    private SafeHttpTransport.Response openFollowingRedirects(
            URI initial,
            String authToken,
            String requestMethod,
            String rangeHeader) throws IOException {
        URI current = validateRemoteUri(initial);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", "Kompile-Model-Staging/1.0");
        headers.put("Accept-Encoding", "identity");
        if (rangeHeader != null && !rangeHeader.isBlank()) {
            headers.put("Range", rangeHeader);
        }
        if (authToken != null && !authToken.isBlank()
                && SafeHttpTransport.sameOrigin(baseUri, current)) {
            headers.put("Authorization", "Bearer " + authToken);
        }
        return httpTransport.execute(
                current,
                requestMethod,
                headers,
                CONNECTION_TIMEOUT,
                READ_TIMEOUT,
                limits.getMaxRedirects());
    }

    private URI validateRemoteUri(URI uri) throws IOException {
        final URI normalized;
        try {
            normalized = SafeHttpTransport.validateRemoteUri(uri);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid Hugging Face download URI", invalid);
        }
        String scheme = normalized.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme)
                && !(allowHttpLoopback
                    && "http".equals(scheme)
                    && isLoopbackHost(normalized.getHost()))) {
            throw new IOException("Hugging Face downloads require HTTPS");
        }
        return normalized;
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return "localhost".equals(normalized)
                || "127.0.0.1".equals(normalized)
                || "::1".equals(normalized)
                || "0:0:0:0:0:0:0:1".equals(normalized);
    }

    public static String requireRepositoryId(String repository) {
        if (repository == null || !REPOSITORY_ID.matcher(repository).matches()) {
            throw new IllegalArgumentException(
                    "Hugging Face repository must be an owner/repository identifier");
        }
        return repository;
    }

    private static String requireRepositoryRelativePath(String value, String label) {
        if (value == null || value.isBlank() || value.indexOf('\\') >= 0
                || value.indexOf('?') >= 0 || value.indexOf('#') >= 0
                || value.indexOf('%') >= 0) {
            throw new IllegalArgumentException("Invalid Hugging Face " + label);
        }
        Path path = Paths.get(value);
        if (path.isAbsolute() || hasDotSegment(value)) {
            throw new IllegalArgumentException(
                    "Hugging Face " + label + " must be repository-relative");
        }
        return value;
    }

    private static boolean hasDotSegment(String value) {
        for (String segment : value.split("/", -1)) {
            if (segment.isBlank() || ".".equals(segment) || "..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    private static URI requireBaseUri(URI baseUri, boolean allowHttpLoopback) {
        URI normalized = baseUri == null ? DEFAULT_BASE_URI : baseUri.normalize();
        String scheme = normalized.getScheme();
        if (normalized.getHost() == null
                || normalized.getUserInfo() != null
                || normalized.getQuery() != null
                || normalized.getFragment() != null
                || !(("https".equalsIgnoreCase(scheme))
                    || (allowHttpLoopback && "http".equalsIgnoreCase(scheme)
                        && isLoopbackHost(normalized.getHost())))) {
            throw new IllegalArgumentException("Invalid Hugging Face base URI");
        }
        String text = normalized.toString();
        return URI.create(text.endsWith("/") ? text : text + "/");
    }

    private void cleanupDownloadedFiles(Map<String, Path> downloadedFiles) {
        for (Path path : downloadedFiles.values()) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException cleanupFailure) {
                log.warn("Could not remove partial Hugging Face asset {}", path.getFileName());
            }
        }
        downloadedFiles.clear();
    }

    private static MessageDigest newSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String formatSha256(byte[] hashBytes) {
        return "sha256:" + HexFormat.of().formatHex(hashBytes);
    }

    private String calculateSha256(Path file) throws IOException {
        MessageDigest digest = newSha256Digest();
        try (InputStream is = new BufferedInputStream(Files.newInputStream(file), SHA256_BUFFER_SIZE)) {
            byte[] buffer = new byte[SHA256_BUFFER_SIZE];
            int bytesRead;
            while ((bytesRead = is.read(buffer)) != -1) {
                digest.update(buffer, 0, bytesRead);
            }
        }
        return formatSha256(digest.digest());
    }
}
