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

package ai.kompile.modelmanager;

import ai.kompile.cli.common.models.Dl4jFlatCacheSupport;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.modelmanager.xet.XetCasClient;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import ai.kompile.utils.HashUtils;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

/**
 * Manages the download, caching, and retrieval of ML/NLP models.
 *
 * Model Loading Priority:
 * 1. First checks local registry.json at ~/.kompile/models/registry.json
 * 2. Falls back to ModelConstants for hard-coded model descriptors
 *
 * This allows optimized models (staged via kompile-model-staging) to be loaded
 * instead of downloading fresh copies from remote URLs.
 */
public class KompileModelManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(KompileModelManager.class);
    private static final String SDX_MANIFEST_CHECKSUM_NAME = SdxSdkManifest.FILE_NAME + ".sha256";
    private static final long MAX_SDX_MANIFEST_BYTES = 16L * 1024L * 1024L;
    private static final long MAX_SDX_CHECKSUM_BYTES = 512L;
    private static final Duration SDX_DOWNLOAD_TIMEOUT = Duration.ofMinutes(30);
    private static final Pattern SDX_MANIFEST_CHECKSUM = Pattern.compile(
            "^([0-9a-fA-F]{64})[ \\t]+\\*?" + Pattern.quote(SdxSdkManifest.FILE_NAME) + "\\s*$");
    private static final HttpClient SDX_HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    // Shared HTTP/1.1 client for HuggingFace model downloads so parallel byte-range workers open
    // independent TCP connections (no HTTP/2 single-stream head-of-line/window bottleneck) and
    // reuse keep-alive sockets & TLS sessions across shards without leaking selector threads.
    private static final HttpClient HF_DOWNLOAD_HTTP_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NEVER)
            .executor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "kompile-hf-http");
                t.setDaemon(true);
                return t;
            }))
            .build();
    private static final int DEFAULT_HF_DOWNLOAD_CONCURRENCY = 12;
    private static final int HUGE_FILE_HF_DOWNLOAD_CONCURRENCY = 16;
    private static final long HUGE_FILE_CONCURRENCY_THRESHOLD_BYTES = 4L * 1024L * 1024L * 1024L;
    private static final int MAX_HF_DOWNLOAD_CONCURRENCY = 64;
    private static final long DEFAULT_HF_DOWNLOAD_CHUNK_BYTES = 16L * 1024L * 1024L;
    private static final long MEDIUM_HF_DOWNLOAD_CHUNK_BYTES = 16L * 1024L * 1024L;
    private static final long LARGE_HF_DOWNLOAD_CHUNK_BYTES = 32L * 1024L * 1024L;
    private static final long MEDIUM_FILE_CHUNK_THRESHOLD_BYTES = 256L * 1024L * 1024L;
    private static final long LARGE_FILE_CHUNK_THRESHOLD_BYTES = 2L * 1024L * 1024L * 1024L;
    private static final long MAX_HF_DOWNLOAD_CHUNK_BYTES = 128L * 1024L * 1024L;
    private static final long DEFAULT_HF_PARALLEL_MIN_BYTES = 16L * 1024L * 1024L;
    private static final int HF_DOWNLOAD_BUFFER_BYTES = 256 * 1024;
    private static final int HF_WRITE_BATCH_BYTES = 2 * 1024 * 1024;
    private static final long HF_WRITE_BATCH_MAX_AGE_NANOS = 250_000_000L;
    private static final long DEFAULT_HF_STALL_TIMEOUT_MS = 20_000L;
    private static final long HF_MIN_THROUGHPUT_GRACE_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final long HF_MIN_THROUGHPUT_BYTES_PER_SEC = 64L * 1024L;
    private static final long DEFAULT_HF_HEDGE_MIN_AGE_MS = 3_000L;
    private static final long HF_HEDGE_MIN_REMAINING_BYTES = 2L * 1024L * 1024L;
    private static final int DEFAULT_CONCURRENT_SHARDS = 2;
    private static final int CONCURRENT_SHARD_CONNECTIONS = 8;
    private static final long HF_META_FLUSH_INTERVAL_NANOS = 2_000_000_000L;
    private static final int HF_META_FLUSH_CHUNK_STRIDE = 8;
    private static final long HF_PROGRESS_EMIT_INTERVAL_MS = 200L;
    private static final Pattern CONTENT_RANGE_PATTERN =
            Pattern.compile("^[Bb][Yy][Tt][Ee][Ss]\\s+([0-9]+)-([0-9]+)/([0-9]+)$");

    // Environment variable to specify the model cache directory at runtime
    public static final String ENV_KOMPILE_MODEL_CACHE_DIR = "KOMPILE_MODEL_CACHE_DIR";
    public static final String DEFAULT_KOMPILE_MODEL_CACHE_SUBDIR = ".kompile" + File.separator + "models";
    private static final String REGISTRY_FILENAME = "registry.json";

    private final Path baseCachePath;
    private final ObjectMapper objectMapper;
    private volatile String huggingFaceBaseUrl = "https://huggingface.co";

    // Cached registry
    private volatile JsonNode cachedRegistry;
    private volatile long registryLastModified = -1;

    /**
     * Initializes the model manager with a specific base cache path.
     * If the KOMPILE_MODEL_CACHE_DIR environment variable is set, it's used.
     * Otherwise, defaults to ~/.kompile/models.
     */
    public KompileModelManager() {
        this(ModelConstants.resolveBaseModelCacheDir());
    }

    /**
     * Constructor with custom cache path.
     */
    public KompileModelManager(Path customCachePath) {
        this.baseCachePath = customCachePath;
        this.objectMapper = JsonUtils.standardMapper();
        try {
            Files.createDirectories(this.baseCachePath);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create base model cache directory: " + this.baseCachePath, e);
        }
        LOGGER.info("KompileModelManager initialized with custom cache path: {}", this.baseCachePath.toAbsolutePath());
    }

    public Path getBaseCachePath() {
        return baseCachePath;
    }

    /**
     * Get the path to the registry file.
     */
    public Path getRegistryPath() {
        return baseCachePath.resolve(REGISTRY_FILENAME);
    }

    /**
     * Load the local registry.json if it exists.
     * Returns cached version if file hasn't changed.
     */
    private JsonNode loadLocalRegistry() {
        Path registryPath = getRegistryPath();
        if (!Files.exists(registryPath)) {
            return null;
        }

        try {
            long currentModified = Files.getLastModifiedTime(registryPath).toMillis();
            if (cachedRegistry != null && currentModified == registryLastModified) {
                return cachedRegistry;
            }

            synchronized (this) {
                // Double-check after acquiring lock
                currentModified = Files.getLastModifiedTime(registryPath).toMillis();
                if (cachedRegistry != null && currentModified == registryLastModified) {
                    return cachedRegistry;
                }

                cachedRegistry = objectMapper.readTree(registryPath.toFile());
                registryLastModified = currentModified;
                LOGGER.debug("Loaded registry from {}", registryPath);
                return cachedRegistry;
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to load registry from {}: {}", registryPath, e.getMessage());
            return null;
        }
    }

    /**
     * Look up an ACTIVE encoder model in the local registry.
     * Returns empty if not found or not active.
     */
    private Optional<RegistryModelEntry> findActiveEncoderInRegistry(String modelId) {
        JsonNode registry = loadLocalRegistry();
        if (registry == null) {
            return Optional.empty();
        }

        JsonNode models = registry.get("models");
        if (models == null || !models.has(modelId)) {
            return Optional.empty();
        }

        JsonNode model = models.get(modelId);
        String status = model.has("status") ? model.get("status").asText() : "";
        String type = model.has("type") ? model.get("type").asText() : "";

        // Only use active models, and only encoder types (not cross_encoder)
        if (!"active".equalsIgnoreCase(status)) {
            LOGGER.debug("Model {} found in registry but status is '{}', not 'active'", modelId, status);
            return Optional.empty();
        }

        // Check for encoder types (dense_encoder, sparse_encoder, or legacy 'encoder')
        if (!type.contains("encoder") || type.contains("cross")) {
            LOGGER.debug("Model {} found in registry but type is '{}', not an encoder type", modelId, type);
            return Optional.empty();
        }

        return Optional.of(parseModelEntry(modelId, model));
    }

    /**
     * Look up an ACTIVE cross-encoder model in the local registry.
     * Returns empty if not found or not active.
     */
    private Optional<RegistryModelEntry> findActiveCrossEncoderInRegistry(String modelId) {
        JsonNode registry = loadLocalRegistry();
        if (registry == null) {
            return Optional.empty();
        }

        JsonNode models = registry.get("models");
        if (models == null || !models.has(modelId)) {
            return Optional.empty();
        }

        JsonNode model = models.get(modelId);
        String status = model.has("status") ? model.get("status").asText() : "";
        String type = model.has("type") ? model.get("type").asText() : "";

        // Only use active models
        if (!"active".equalsIgnoreCase(status)) {
            LOGGER.debug("Cross-encoder {} found in registry but status is '{}', not 'active'", modelId, status);
            return Optional.empty();
        }

        // Check for cross_encoder type (or legacy 'reranker')
        if (!type.contains("cross_encoder") && !type.contains("reranker")) {
            LOGGER.debug("Cross-encoder {} found in registry but type is '{}', not a cross-encoder type", modelId, type);
            return Optional.empty();
        }

        return Optional.of(parseModelEntry(modelId, model));
    }

    /**
     * Parse a model entry from the registry JSON.
     */
    private RegistryModelEntry parseModelEntry(String modelId, JsonNode model) {
        RegistryModelEntry entry = new RegistryModelEntry();
        entry.modelId = modelId;
        entry.type = model.has("type") ? model.get("type").asText() : null;
        entry.path = model.has("path") ? model.get("path").asText() : null;
        entry.modelFile = model.has("model_file") ? model.get("model_file").asText() : "model.sdz";
        entry.vocabFile = model.has("vocab_file") ? model.get("vocab_file").asText() : "vocab.txt";
        entry.checksum = model.hasNonNull("checksum") ? model.get("checksum").asText() : null;
        entry.status = model.has("status") ? model.get("status").asText() : null;

        // Parse metadata
        JsonNode metadata = model.get("metadata");
        if (metadata != null) {
            entry.embeddingDim = metadata.has("embedding_dim") ? metadata.get("embedding_dim").asInt() : null;
            entry.hiddenSize = metadata.has("hidden_size") ? metadata.get("hidden_size").asInt() : null;
            entry.numLayers = metadata.has("num_layers") ? metadata.get("num_layers").asInt() : null;
            entry.maxSequenceLength = metadata.has("max_sequence_length") ? metadata.get("max_sequence_length").asInt() : 512;
            entry.encoderType = metadata.has("encoder_type") ? metadata.get("encoder_type").asText() : null;
            entry.poolingStrategy = metadata.has("pooling_strategy")
                    ? metadata.get("pooling_strategy").asText() : null;
            entry.inputPrefix = metadata.has("input_prefix")
                    ? metadata.get("input_prefix").asText() : null;
            entry.normalizeOutput = !metadata.has("normalize_output")
                    || metadata.get("normalize_output").asBoolean(true);
            entry.supportedLanguages = readStringList(metadata.get("supported_languages"));
            entry.optimized = metadata.has("optimized") && metadata.get("optimized").asBoolean(false);
        }

        // Parse tokenizer config
        JsonNode tokenizer = model.get("tokenizer");
        if (tokenizer != null) {
            entry.doLowerCase = !tokenizer.has("do_lower_case") || tokenizer.get("do_lower_case").asBoolean(true);
            entry.addSpecialTokens = !tokenizer.has("add_special_tokens") || tokenizer.get("add_special_tokens").asBoolean(true);
            entry.stripAccents = !tokenizer.has("strip_accents") || tokenizer.get("strip_accents").asBoolean(true);
            entry.tokenizerMaxLength = tokenizer.has("max_length") ? tokenizer.get("max_length").asInt() : 512;
        }

        return entry;
    }

    private static List<String> readStringList(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (node.isArray()) {
            ArrayList<String> values = new ArrayList<>();
            for (JsonNode element : node) {
                String value = element.asText(null);
                if (value != null && !value.isBlank()) {
                    values.add(value.trim());
                }
            }
            return List.copyOf(values);
        }
        String value = node.asText(null);
        if (value == null || value.isBlank()) {
            return List.of();
        }
        ArrayList<String> values = new ArrayList<>();
        for (String part : value.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return List.copyOf(values);
    }

    /**
     * Build a ModelBundle from a registry entry.
     */
    private ModelBundle buildBundleFromRegistry(RegistryModelEntry entry) throws IOException {
        // Resolve paths - registry uses relative paths from the model cache directory
        Path cacheRoot = baseCachePath.toAbsolutePath().normalize();
        Path modelDir = cacheRoot.resolve(entry.path).normalize();
        Path modelPath = modelDir.resolve(entry.modelFile).normalize();
        Path vocabPath = modelDir.resolve(entry.vocabFile).normalize();
        if (!modelDir.startsWith(cacheRoot)
                || !modelPath.startsWith(modelDir)
                || !vocabPath.startsWith(modelDir)) {
            throw new IOException("Registry model path escapes the configured model cache: "
                    + entry.modelId);
        }

        // Verify files exist
        if (!Files.isRegularFile(modelPath)) {
            throw new IOException("Model file not found at registry path: " + modelPath);
        }
        if (!Files.isRegularFile(vocabPath)) {
            throw new IOException("Vocabulary file not found at registry path: " + vocabPath);
        }
        if (entry.checksum != null && !entry.checksum.isBlank()) {
            String expected = entry.checksum.startsWith("sha256:")
                    ? entry.checksum.substring("sha256:".length())
                    : entry.checksum;
            String actual = calculateSha256(modelPath);
            if (!expected.equalsIgnoreCase(actual)) {
                throw new IOException("Registry checksum mismatch for " + entry.modelId
                        + ": expected " + expected + ", got " + actual);
            }
        }

        // Build metadata map
        Map<String, Object> metadata = new HashMap<>();
        if (entry.embeddingDim != null) metadata.put("embedding_dim", entry.embeddingDim);
        if (entry.encoderType != null) metadata.put("encoder_type", entry.encoderType);
        if (entry.poolingStrategy != null) metadata.put("pooling_strategy", entry.poolingStrategy);
        if (entry.inputPrefix != null) metadata.put("input_prefix", entry.inputPrefix);
        metadata.put("normalize_output", entry.normalizeOutput);
        if (entry.supportedLanguages != null && !entry.supportedLanguages.isEmpty()) {
            metadata.put("supported_languages", List.copyOf(entry.supportedLanguages));
        }
        metadata.put("optimized", entry.optimized);
        metadata.put("tokenizer_do_lower_case", entry.doLowerCase);
        metadata.put("tokenizer_add_special_tokens", entry.addSpecialTokens);
        metadata.put("tokenizer_strip_accents", entry.stripAccents);
        metadata.put("tokenizer_max_sequence_length", entry.tokenizerMaxLength);

        TokenizerConfig tokenizerConfig = TokenizerConfig.builder()
                .doLowerCase(entry.doLowerCase)
                .addSpecialTokens(entry.addSpecialTokens)
                .stripAccents(entry.stripAccents)
                .maxSequenceLength(entry.tokenizerMaxLength)
                .build();

        LOGGER.info("Loading model {} from registry path: {} (optimized: {})",
                entry.modelId, modelPath, entry.optimized);

        return new ModelBundle(entry.modelId, modelPath, vocabPath, metadata, tokenizerConfig);
    }

    /**
     * Build a CrossEncoderBundle from a registry entry.
     */
    private CrossEncoderBundle buildCrossEncoderBundleFromRegistry(RegistryModelEntry entry) throws IOException {
        // Resolve paths - registry uses relative paths from the model cache directory
        Path cacheRoot = baseCachePath.toAbsolutePath().normalize();
        Path modelDir = cacheRoot.resolve(entry.path).normalize();
        Path modelPath = modelDir.resolve(entry.modelFile).normalize();
        Path vocabPath = modelDir.resolve(entry.vocabFile).normalize();
        if (!modelDir.startsWith(cacheRoot)
                || !modelPath.startsWith(modelDir)
                || !vocabPath.startsWith(modelDir)) {
            throw new IOException("Registry cross-encoder path escapes the model cache: "
                    + entry.modelId);
        }

        // Verify files exist
        if (!Files.isRegularFile(modelPath)) {
            throw new IOException("Cross-encoder model file not found at registry path: " + modelPath);
        }
        if (!Files.isRegularFile(vocabPath)) {
            throw new IOException("Cross-encoder vocabulary file not found at registry path: " + vocabPath);
        }
        if (entry.checksum != null && !entry.checksum.isBlank()) {
            String expected = entry.checksum.startsWith("sha256:")
                    ? entry.checksum.substring("sha256:".length())
                    : entry.checksum;
            String actual = calculateSha256(modelPath);
            if (!expected.equalsIgnoreCase(actual)) {
                throw new IOException("Registry checksum mismatch for " + entry.modelId
                        + ": expected " + expected + ", got " + actual);
            }
        }

        // Build metadata map
        Map<String, Object> metadata = new HashMap<>();
        if (entry.hiddenSize != null) metadata.put("hidden_size", entry.hiddenSize);
        if (entry.numLayers != null) metadata.put("num_layers", entry.numLayers);
        if (entry.supportedLanguages != null && !entry.supportedLanguages.isEmpty()) {
            metadata.put("supported_languages", List.copyOf(entry.supportedLanguages));
        }
        metadata.put("max_sequence_length", entry.maxSequenceLength);
        metadata.put("optimized", entry.optimized);
        metadata.put("tokenizer_do_lower_case", entry.doLowerCase);
        metadata.put("tokenizer_add_special_tokens", entry.addSpecialTokens);
        metadata.put("tokenizer_strip_accents", entry.stripAccents);
        metadata.put("tokenizer_max_sequence_length", entry.tokenizerMaxLength);

        TokenizerConfig tokenizerConfig = TokenizerConfig.builder()
                .doLowerCase(entry.doLowerCase)
                .addSpecialTokens(entry.addSpecialTokens)
                .stripAccents(entry.stripAccents)
                .maxSequenceLength(entry.tokenizerMaxLength)
                .build();

        LOGGER.info("Loading cross-encoder {} from registry path: {} (optimized: {})",
                entry.modelId, modelPath, entry.optimized);

        return new CrossEncoderBundle(entry.modelId, modelPath, vocabPath, metadata, tokenizerConfig);
    }

    /**
     * Clear the cached registry (useful for testing or forcing a reload).
     */
    public void clearRegistryCache() {
        synchronized (this) {
            cachedRegistry = null;
            registryLastModified = -1;
        }
    }

    /**
     * Check if a model is registered in the local registry (regardless of type or status).
     *
     * @param modelId The model identifier
     * @return true if the model exists in the registry
     */
    public boolean isModelInRegistry(String modelId) {
        JsonNode registry = loadLocalRegistry();
        if (registry == null) {
            return false;
        }
        JsonNode models = registry.get("models");
        return models != null && models.has(modelId);
    }

    /**
     * Check if a model is active in the registry (for encoder or cross-encoder).
     *
     * @param modelId The model identifier
     * @return true if the model is active in the registry
     */
    public boolean isModelActiveInRegistry(String modelId) {
        return findActiveEncoderInRegistry(modelId).isPresent()
                || findActiveCrossEncoderInRegistry(modelId).isPresent();
    }

    /**
     * Get the source of where a model will be loaded from.
     *
     * @param modelId The model identifier
     * @return "registry" if from local registry, "model_constants" if from hardcoded descriptors, or null if not found
     */
    public String getModelSource(String modelId) {
        if (findActiveEncoderInRegistry(modelId).isPresent() || findActiveCrossEncoderInRegistry(modelId).isPresent()) {
            return "registry";
        }
        if (ModelConstants.getAnseriniEncoderModelDescriptor(modelId) != null
                || ModelConstants.getCrossEncoderModelDescriptor(modelId) != null) {
            return "model_constants";
        }
        return null;
    }

    /**
     * Internal class representing a model entry from the registry.
     */
    private static class RegistryModelEntry {
        String modelId;
        String type;
        String path;
        String modelFile;
        String vocabFile;
        String checksum;
        String status;
        Integer embeddingDim;
        Integer hiddenSize;
        Integer numLayers;
        int maxSequenceLength = 512;
        String encoderType;
        String poolingStrategy;
        String inputPrefix;
        boolean normalizeOutput = true;
        List<String> supportedLanguages;
        boolean optimized;
        boolean doLowerCase = true;
        boolean addSpecialTokens = true;
        boolean stripAccents = true;
        int tokenizerMaxLength = 512;
    }

    /**
     * Ensures both model and vocabulary files are available for an encoder model.
     * This method first checks the local registry for the model (supports optimized models),
     * then falls back to downloading from ModelConstants if not found.
     *
     * @param modelId The model identifier (e.g., "bge-base-en-v1.5")
     * @return ModelBundle containing paths to both model and vocabulary files
     * @throws IOException if download or caching fails
     */
    public ModelBundle ensureEncoderModelBundle(String modelId) throws IOException {
        // FIRST: Check the local registry for an active model
        Optional<RegistryModelEntry> registryEntry = findActiveEncoderInRegistry(modelId);
        if (registryEntry.isPresent()) {
            try {
                return buildBundleFromRegistry(registryEntry.get());
            } catch (IOException e) {
                LOGGER.warn("Model {} found in registry but failed to load: {}. Falling back to ModelConstants.",
                        modelId, e.getMessage());
                // Fall through to ModelConstants
            }
        }

        // FALLBACK: Use ModelConstants for hard-coded model descriptors
        LOGGER.debug("Model {} not found in registry or failed to load, using ModelConstants", modelId);
        ModelDescriptor modelDescriptor = ModelConstants.getAnseriniEncoderModelDescriptor(modelId);
        ModelDescriptor vocabDescriptor = ModelConstants.getAnseriniEncoderVocabDescriptor(modelId);

        if (modelDescriptor == null) {
            throw new IOException("No model descriptor found for model ID: " + modelId);
        }
        if (vocabDescriptor == null) {
            throw new IOException("No vocabulary descriptor found for model ID: " + modelId);
        }

        // Ensure both model and vocabulary are downloaded
        Path modelPath = ensureModelAvailable(modelDescriptor);
        Path vocabPath = ensureModelAvailable(vocabDescriptor);
        TokenizerConfig tokenizerConfig = TokenizerConfig.fromMetadata(modelDescriptor.getMetadata());
        LOGGER.info("Model bundle ready for {}: model={}, vocab={}", modelId, modelPath, vocabPath);

        return new ModelBundle(modelId, modelPath, vocabPath, modelDescriptor.getMetadata(), tokenizerConfig);
    }

    /**
     * Ensures a model is available in the cache, downloading it if necessary.
     *
     * @param descriptor The descriptor of the model to ensure.
     * @return The path to the cached model artifact or directory.
     * @throws IOException if an I/O error occurs during download or caching.
     */
    public Path ensureModelAvailable(ModelDescriptor descriptor) throws IOException {
        Path modelPathInCache = baseCachePath.resolve(descriptor.getExpectedCacheSubpath());

        // A simple check: if a directory is expected, check if it exists and is not empty.
        // If a file is expected, check if it exists.
        // More sophisticated versioning/update checks could be added here.
        boolean needsDownload = true;
        if (Files.exists(modelPathInCache)) {
            if (descriptor.getDownloadUrl().endsWith(".tar.gz")) { // Assuming tar.gz implies a directory after extraction
                if (Files.isDirectory(modelPathInCache) && modelPathInCache.toFile().list().length > 0) {
                    LOGGER.info("Model directory {} already exists in cache and is not empty: {}", descriptor.getModelId(), modelPathInCache);
                    needsDownload = false;
                } else {
                    LOGGER.info("Model directory {} exists but is empty or not a directory. Re-downloading.", descriptor.getModelId());
                }
            } else { // Assuming it's a single file
                LOGGER.info("Model file {} already exists in cache: {}", descriptor.getModelId(), modelPathInCache);
                needsDownload = false;
            }
        }

        if (needsDownload) {
            LOGGER.info("Downloading model {} from {} to {}", descriptor.getModelId(), descriptor.getDownloadUrl(), modelPathInCache.getParent());
            Files.createDirectories(modelPathInCache.getParent()); // Ensure parent directory exists

            Path tempDownloadPath = Files.createTempFile(baseCachePath, descriptor.getModelId() + "_download", ".tmp");
            try {
                String dlUrl = descriptor.getDownloadUrl();
                if (dlUrl != null && (dlUrl.startsWith("http://") || dlUrl.startsWith("https://"))) {
                    downloadSingleFile(dlUrl, tempDownloadPath, HF_DOWNLOAD_HTTP_CLIENT, null, null,
                            -1L, 0L, -1L, 1, 1, null, true);
                } else {
                    URL url = new URL(dlUrl);
                    try (InputStream in = url.openStream();
                         ReadableByteChannel rbc = Channels.newChannel(in);
                         FileOutputStream fos = new FileOutputStream(tempDownloadPath.toFile())) {
                        fos.getChannel().transferFrom(rbc, 0, Long.MAX_VALUE);
                    }
                }

                LOGGER.info("Successfully downloaded {} to temporary location: {}", descriptor.getModelId(), tempDownloadPath);

                if (descriptor.getChecksum() != null && !descriptor.getChecksum().trim().isEmpty()) {
                    String fileChecksum = calculateSha256(tempDownloadPath);
                    if (!descriptor.getChecksum().equalsIgnoreCase(fileChecksum)) {
                        Files.deleteIfExists(tempDownloadPath);
                        throw new IOException("Checksum mismatch for model " + descriptor.getModelId() + ". Expected " +
                                descriptor.getChecksum() + ", but got " + fileChecksum);
                    }
                    LOGGER.info("Checksum verified for model {}", descriptor.getModelId());
                }

                if (descriptor.getDownloadUrl().endsWith(".tar.gz")) {
                    LOGGER.info("Extracting {} to {}", tempDownloadPath, modelPathInCache.getParent());
                    // Ensure the target modelPathInCache directory is clean or created
                    if(Files.exists(modelPathInCache) && Files.isDirectory(modelPathInCache)) {
                        // Simple cleanup, for robust solution use more careful deletion
                        try (var walkStream = Files.walk(modelPathInCache)) {
                            walkStream.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
                        }
                    }
                    Files.createDirectories(modelPathInCache);
                    extractTarGz(tempDownloadPath, modelPathInCache.getParent()); // Extract into parent, then rename/move if structure differs
                    LOGGER.info("Successfully extracted {} to {}", descriptor.getModelId(), modelPathInCache.getParent());
                } else {
                    Files.move(tempDownloadPath, modelPathInCache, StandardCopyOption.REPLACE_EXISTING);
                    LOGGER.info("Moved {} to {}", descriptor.getModelId(), modelPathInCache);
                }

            } finally {
                Files.deleteIfExists(tempDownloadPath); // Clean up temp file
            }
        }
        return modelPathInCache;
    }

    /**
     * Ensures a cross-encoder reranking model is available in the cache.
     * Downloads both the model (.sdz) and vocabulary files if not present.
     *
     * @param modelId The cross-encoder model identifier (e.g., "ms-marco-MiniLM-L-6-v2")
     * @return CrossEncoderBundle containing paths to model and vocabulary, plus metadata
     * @throws IOException if download or caching fails
     */
    public CrossEncoderBundle ensureCrossEncoderModelAvailable(String modelId) throws IOException {
        // FIRST: Check the local registry for an active cross-encoder model
        Optional<RegistryModelEntry> registryEntry = findActiveCrossEncoderInRegistry(modelId);
        if (registryEntry.isPresent()) {
            try {
                return buildCrossEncoderBundleFromRegistry(registryEntry.get());
            } catch (IOException e) {
                LOGGER.warn("Cross-encoder {} found in registry but failed to load: {}. Falling back to ModelConstants.",
                        modelId, e.getMessage());
                // Fall through to ModelConstants
            }
        }

        // FALLBACK: Use ModelConstants for hard-coded model descriptors
        LOGGER.debug("Cross-encoder {} not found in registry or failed to load, using ModelConstants", modelId);
        ModelDescriptor modelDescriptor = ModelConstants.getCrossEncoderModelDescriptor(modelId);
        ModelDescriptor vocabDescriptor = ModelConstants.getCrossEncoderVocabDescriptor(modelId);

        if (modelDescriptor == null) {
            throw new IOException("No cross-encoder model descriptor found for model ID: " + modelId);
        }
        if (vocabDescriptor == null) {
            throw new IOException("No cross-encoder vocabulary descriptor found for model ID: " + modelId);
        }

        // Ensure both model and vocabulary are downloaded
        Path modelPath = ensureModelAvailable(modelDescriptor);
        Path vocabPath = ensureModelAvailable(vocabDescriptor);
        TokenizerConfig tokenizerConfig = TokenizerConfig.fromMetadata(modelDescriptor.getMetadata());

        LOGGER.info("Cross-encoder model bundle ready for {}: model={}, vocab={}", modelId, modelPath, vocabPath);

        return new CrossEncoderBundle(modelId, modelPath, vocabPath, modelDescriptor.getMetadata(), tokenizerConfig);
    }

    /**
     * Checks if a cross-encoder model is cached locally.
     *
     * @param modelId The cross-encoder model identifier
     * @return true if the model is already cached
     */
    public boolean isCrossEncoderModelCached(String modelId) {
        // First check registry
        Optional<RegistryModelEntry> registryEntry = findActiveCrossEncoderInRegistry(modelId);
        if (registryEntry.isPresent()) {
            Path modelDir = baseCachePath.resolve(registryEntry.get().path);
            Path modelPath = modelDir.resolve(registryEntry.get().modelFile);
            return Files.exists(modelPath);
        }

        // Fall back to ModelConstants
        ModelDescriptor descriptor = ModelConstants.getCrossEncoderModelDescriptor(modelId);
        if (descriptor == null) {
            return false;
        }
        Path modelPathInCache = baseCachePath.resolve(descriptor.getExpectedCacheSubpath());
        return Files.exists(modelPathInCache);
    }

    /**
     * Gets the cached path for a cross-encoder model without downloading.
     *
     * @param modelId The cross-encoder model identifier
     * @return The path to the cached model, or null if not cached
     */
    public Path getCrossEncoderModelPath(String modelId) {
        // First check registry
        Optional<RegistryModelEntry> registryEntry = findActiveCrossEncoderInRegistry(modelId);
        if (registryEntry.isPresent()) {
            Path modelDir = baseCachePath.resolve(registryEntry.get().path);
            Path modelPath = modelDir.resolve(registryEntry.get().modelFile);
            return Files.exists(modelPath) ? modelPath : null;
        }

        // Fall back to ModelConstants
        ModelDescriptor descriptor = ModelConstants.getCrossEncoderModelDescriptor(modelId);
        if (descriptor == null) {
            return null;
        }
        Path modelPathInCache = baseCachePath.resolve(descriptor.getExpectedCacheSubpath());
        return Files.exists(modelPathInCache) ? modelPathInCache : null;
    }

    // ==================== OCR Model Support ====================

    /**
     * Look up an ACTIVE OCR model in the local registry.
     * Returns empty if not found or not active.
     *
     * @param modelId The OCR model identifier
     * @param expectedType Optional expected type (e.g., "ocr_detection")
     */
    private Optional<RegistryModelEntry> findActiveOcrModelInRegistry(String modelId, String expectedType) {
        JsonNode registry = loadLocalRegistry();
        if (registry == null) {
            return Optional.empty();
        }

        JsonNode models = registry.get("models");
        if (models == null || !models.has(modelId)) {
            return Optional.empty();
        }

        JsonNode model = models.get(modelId);
        String status = model.has("status") ? model.get("status").asText() : "";
        String type = model.has("type") ? model.get("type").asText() : "";

        if (!"active".equalsIgnoreCase(status)) {
            LOGGER.debug("OCR model {} found in registry but status is '{}', not 'active'", modelId, status);
            return Optional.empty();
        }

        // Check for OCR type
        if (expectedType != null && !type.equals(expectedType)) {
            LOGGER.debug("OCR model {} found in registry but type is '{}', expected '{}'", modelId, type, expectedType);
            return Optional.empty();
        }

        // Check if it's an OCR type
        if (!type.startsWith("ocr_") && !type.equals("layout_model") && !type.equals("document_classifier")) {
            return Optional.empty();
        }

        return Optional.of(parseModelEntry(modelId, model));
    }

    /**
     * Gets a model file for OCR models. First checks registry, then ModelConstants.
     *
     * @param modelId The OCR model identifier
     * @return The path to the model file
     * @throws IOException if model is not found or not accessible
     */
    public File getModelFile(String modelId) throws IOException {
        // Check registry first
        Optional<RegistryModelEntry> registryEntry = findActiveOcrModelInRegistry(modelId, null);
        if (registryEntry.isPresent()) {
            Path modelDir = baseCachePath.resolve(registryEntry.get().path);
            Path modelPath = modelDir.resolve(registryEntry.get().modelFile);
            if (Files.exists(modelPath)) {
                LOGGER.info("Using OCR model {} from registry: {}", modelId, modelPath);
                return modelPath.toFile();
            }
        }

        // Fall back to ModelConstants (if OCR descriptors are defined)
        ModelDescriptor descriptor = ModelConstants.getOcrModelDescriptor(modelId);
        if (descriptor != null) {
            Path modelPath = ensureModelAvailable(descriptor);
            return modelPath.toFile();
        }

        throw new IOException("No OCR model found for ID: " + modelId);
    }

    /**
     * Gets a vocabulary file for OCR models. First checks registry, then ModelConstants.
     *
     * @param modelId The OCR model identifier
     * @return The vocabulary file, or null if not found
     */
    public File getVocabularyFile(String modelId) {
        try {
            // Check registry first
            Optional<RegistryModelEntry> registryEntry = findActiveOcrModelInRegistry(modelId, null);
            if (registryEntry.isPresent() && registryEntry.get().vocabFile != null) {
                Path modelDir = baseCachePath.resolve(registryEntry.get().path);
                Path vocabPath = modelDir.resolve(registryEntry.get().vocabFile);
                if (Files.exists(vocabPath)) {
                    LOGGER.info("Using OCR vocabulary {} from registry: {}", modelId, vocabPath);
                    return vocabPath.toFile();
                }
            }

            // Fall back to ModelConstants
            ModelDescriptor vocabDescriptor = ModelConstants.getOcrVocabDescriptor(modelId);
            if (vocabDescriptor != null) {
                Path vocabPath = ensureModelAvailable(vocabDescriptor);
                return vocabPath.toFile();
            }
        } catch (IOException e) {
            LOGGER.warn("Could not retrieve vocabulary file for {}: {}", modelId, e.getMessage());
        }

        return null;
    }

    /**
     * Ensures an OCR model is available.
     * Checks registry first, then falls back to ModelConstants.
     *
     * @param modelId The OCR model identifier
     * @param modelType Optional expected model type (e.g., "ocr_detection")
     * @return OcrModelBundle containing paths and metadata
     * @throws IOException if model cannot be found or loaded
     */
    public OcrModelBundle ensureOcrModelAvailable(String modelId, String modelType) throws IOException {
        // FIRST: Check the local registry
        Optional<RegistryModelEntry> registryEntry = findActiveOcrModelInRegistry(modelId, modelType);
        if (registryEntry.isPresent()) {
            try {
                return buildOcrBundleFromRegistry(registryEntry.get());
            } catch (IOException e) {
                LOGGER.warn("OCR model {} found in registry but failed to load: {}. Falling back.",
                        modelId, e.getMessage());
            }
        }

        // FALLBACK: Use ModelConstants for hard-coded descriptors
        LOGGER.debug("OCR model {} not found in registry, checking ModelConstants", modelId);
        ModelDescriptor descriptor = ModelConstants.getOcrModelDescriptor(modelId);
        if (descriptor == null) {
            throw new IOException("No OCR model descriptor found for: " + modelId);
        }

        Path modelPath = ensureModelAvailable(descriptor);
        Path vocabPath = null;
        ModelDescriptor vocabDescriptor = ModelConstants.getOcrVocabDescriptor(modelId);
        if (vocabDescriptor != null) {
            vocabPath = ensureModelAvailable(vocabDescriptor);
        }

        return new OcrModelBundle(modelId, modelPath, vocabPath, descriptor.getMetadata());
    }

    /**
     * Build an OcrModelBundle from a registry entry.
     */
    private OcrModelBundle buildOcrBundleFromRegistry(RegistryModelEntry entry) throws IOException {
        Path modelDir = baseCachePath.resolve(entry.path);
        Path modelPath = modelDir.resolve(entry.modelFile);
        Path vocabPath = entry.vocabFile != null ? modelDir.resolve(entry.vocabFile) : null;

        if (!Files.exists(modelPath)) {
            throw new IOException("OCR model file not found: " + modelPath);
        }

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("model_type", entry.type);
        if (entry.embeddingDim != null) metadata.put("embedding_dim", entry.embeddingDim);
        if (entry.supportedLanguages != null && !entry.supportedLanguages.isEmpty()) {
            metadata.put("supported_languages", List.copyOf(entry.supportedLanguages));
        }
        metadata.put("optimized", entry.optimized);

        LOGGER.info("Loading OCR model {} from registry: {}", entry.modelId, modelPath);

        return new OcrModelBundle(entry.modelId, modelPath, vocabPath, metadata);
    }

    /**
     * Container for OCR model bundle.
     */
    public static class OcrModelBundle {
        private final String modelId;
        private final Path modelPath;
        private final Path vocabularyPath;
        private final Map<String, Object> metadata;

        public OcrModelBundle(String modelId, Path modelPath, Path vocabularyPath,
                              Map<String, Object> metadata) {
            this.modelId = modelId;
            this.modelPath = modelPath;
            this.vocabularyPath = vocabularyPath;
            this.metadata = metadata;
        }

        public String getModelId() { return modelId; }
        public Path getModelPath() { return modelPath; }
        public Path getVocabularyPath() { return vocabularyPath; }
        public Map<String, Object> getMetadata() { return metadata; }

        public String getModelType() {
            return metadata != null ? (String) metadata.get("model_type") : null;
        }

        public Boolean isOptimized() {
            Object val = metadata != null ? metadata.get("optimized") : null;
            return val instanceof Boolean ? (Boolean) val : false;
        }

        @Override
        public String toString() {
            return "OcrModelBundle{" +
                    "modelId='" + modelId + '\'' +
                    ", modelPath=" + modelPath +
                    ", vocabularyPath=" + vocabularyPath +
                    ", modelType=" + getModelType() +
                    '}';
        }
    }

    /**
     * Container for cross-encoder model bundle (SameDiff format with vocabulary)
     */
    public static class CrossEncoderBundle {
        private final String modelId;
        private final Path modelPath;
        private final Path vocabularyPath;
        private final Map<String, Object> metadata;
        private final TokenizerConfig tokenizerConfig;

        public CrossEncoderBundle(String modelId, Path modelPath, Path vocabularyPath, Map<String, Object> metadata, TokenizerConfig tokenizerConfig) {
            this.modelId = modelId;
            this.modelPath = modelPath;
            this.vocabularyPath = vocabularyPath;
            this.metadata = metadata;
            this.tokenizerConfig = tokenizerConfig;
        }

        public String getModelId() { return modelId; }
        public Path getModelPath() { return modelPath; }
        public Path getVocabularyPath() { return vocabularyPath; }
        public Map<String, Object> getMetadata() { return metadata; }
        public TokenizerConfig getTokenizerConfig() { return tokenizerConfig; }

        public String getDescription() {
            return metadata != null ? (String) metadata.get("description") : null;
        }

        public Integer getHiddenSize() {
            Object val = metadata != null ? metadata.get("hidden_size") : null;
            return val instanceof Integer ? (Integer) val : null;
        }

        public Integer getNumLayers() {
            Object val = metadata != null ? metadata.get("num_layers") : null;
            return val instanceof Integer ? (Integer) val : null;
        }

        public Integer getMaxSequenceLength() {
            Object val = metadata != null ? metadata.get("max_sequence_length") : null;
            return val instanceof Integer ? (Integer) val : null;
        }

        public String getFramework() {
            return metadata != null ? (String) metadata.get("framework") : null;
        }

        public String getHuggingFaceSource() {
            return metadata != null ? (String) metadata.get("huggingface_source") : null;
        }

        public String getInputFormat() {
            return metadata != null ? (String) metadata.get("input_format") : null;
        }

        public String getOutputType() {
            return metadata != null ? (String) metadata.get("output_type") : null;
        }

        @Override
        public String toString() {
            return "CrossEncoderBundle{" +
                    "modelId='" + modelId + '\'' +
                    ", modelPath=" + modelPath +
                    ", vocabularyPath=" + vocabularyPath +
                    ", framework=" + getFramework() +
                    ", hiddenSize=" + getHiddenSize() +
                    ", numLayers=" + getNumLayers() +
                    '}';
        }
    }

    /**
     * Container for model bundle containing model and vocabulary paths
     */
    public static class ModelBundle {
        private final String modelId;
        private final Path modelPath;
        private final Path vocabularyPath;
        private final Map<String, Object> metadata;
        private TokenizerConfig tokenizerConfig;

        public ModelBundle(String modelId, Path modelPath, Path vocabularyPath, Map<String, Object> metadata,TokenizerConfig tokenizerConfig) {
            this.modelId = modelId;
            this.modelPath = modelPath;
            this.vocabularyPath = vocabularyPath;
            this.metadata = metadata;
            this.tokenizerConfig = tokenizerConfig;
        }
        
        public String getModelId() { return modelId; }
        public Path getModelPath() { return modelPath; }
        public Path getVocabularyPath() { return vocabularyPath; }
        public Map<String, Object> getMetadata() { return metadata; }

        public TokenizerConfig getTokenizerConfig() {
            return tokenizerConfig;
        }

        @Override
        public String toString() {
            return "ModelBundle{" +
                    "modelId='" + modelId + '\'' +
                    ", modelPath=" + modelPath +
                    ", vocabularyPath=" + vocabularyPath +
                    ", metadata=" + metadata +
                    '}';
        }
    }

    private String calculateSha256(Path path) throws IOException {
        return HashUtils.sha256Hex(path);
    }

    private void extractTarGz(Path tarGzPath, Path destinationDir) throws IOException {
        LOGGER.info("Extracting TAR.GZ file: {} to {}", tarGzPath, destinationDir);
        try (InputStream fi = Files.newInputStream(tarGzPath);
             BufferedInputStream bi = new BufferedInputStream(fi);
             GzipCompressorInputStream gzi = new GzipCompressorInputStream(bi);
             TarArchiveInputStream ti = new TarArchiveInputStream(gzi)) {

            TarArchiveEntry entry;
            while ((entry = ti.getNextTarEntry()) != null) {
                Path newPath = destinationDir.resolve(entry.getName());
                if (entry.isDirectory()) {
                    Files.createDirectories(newPath);
                } else {
                    Files.createDirectories(newPath.getParent()); // Ensure parent dir exists
                    Files.copy(ti, newPath, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        LOGGER.info("Finished extracting TAR.GZ file: {}", tarGzPath);
    }

    // ==================== VLM Model Support ====================

    /**
     * Look up an ACTIVE VLM model in the local registry.
     * Returns empty if not found or not active.
     *
     * @param modelId The VLM model identifier
     */
    private Optional<RegistryModelEntry> findActiveVlmModelInRegistry(String modelId) {
        JsonNode registry = loadLocalRegistry();
        if (registry == null) {
            return Optional.empty();
        }

        JsonNode models = registry.get("models");
        if (models == null) {
            return Optional.empty();
        }

        // Try exact match first, then with -pipeline suffix
        JsonNode model = models.get(modelId);
        String matchedId = modelId;
        if (model == null) {
            model = models.get(modelId + "-pipeline");
            matchedId = modelId + "-pipeline";
        }
        if (model == null) {
            // Scan all models for a VLM type matching the base model ID
            var fields = models.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                String entryType = val.has("type") ? val.get("type").asText() : "";
                if (isVlmType(entryType) && (key.equals(modelId) || key.startsWith(modelId))) {
                    model = val;
                    matchedId = key;
                    break;
                }
            }
        }
        if (model == null) {
            return Optional.empty();
        }

        String status = model.has("status") ? model.get("status").asText() : "";
        String type = model.has("type") ? model.get("type").asText() : "";

        if (!"active".equalsIgnoreCase(status)) {
            LOGGER.debug("VLM model {} found in registry but status is '{}', not 'active'", matchedId, status);
            return Optional.empty();
        }

        if (!isVlmType(type)) {
            LOGGER.debug("VLM model {} found in registry but type is '{}', not a VLM type", matchedId, type);
            return Optional.empty();
        }

        return Optional.of(parseModelEntry(matchedId, model));
    }

    private static boolean isVlmType(String type) {
        return type.equals("vlm_pipeline") || type.equals("vlm_model") || type.equals("vlm")
                || type.contains("vision_language");
    }

    /**
     * Ensures a VLM model is available in the cache.
     * First checks the local registry, then falls back to ModelConstants.
     *
     * VLM models must be in SameDiff (.sdz) format. They should be imported
     * from HuggingFace ONNX models using samediff-import-onnx.
     *
     * @param modelId The VLM model identifier (e.g., "smoldocling-256m")
     * @return VlmModelBundle containing the model directory path and metadata
     * @throws IOException if the model cannot be found or loaded
     */
    public VlmModelBundle ensureVlmModelAvailable(String modelId) throws IOException {
        // Normalize model ID
        String normalizedId = modelId.toLowerCase().replace("_", "-");

        // FIRST: Check the local registry for an active VLM model
        Optional<RegistryModelEntry> registryEntry = findActiveVlmModelInRegistry(normalizedId);
        if (registryEntry.isPresent()) {
            try {
                return buildVlmBundleFromRegistry(registryEntry.get());
            } catch (IOException e) {
                LOGGER.warn("VLM model {} found in registry but failed to load: {}. Falling back.",
                        modelId, e.getMessage());
            }
        }

        // FALLBACK: Use ModelConstants for VLM model descriptors
        LOGGER.debug("VLM model {} not found in registry, checking ModelConstants", modelId);
        ModelConstants.VlmModelDescriptor descriptor = ModelConstants.getVlmModelDescriptor(normalizedId);
        if (descriptor == null) {
            throw new IOException("No VLM model descriptor found for: " + modelId +
                    ". Available models: " + ModelConstants.getAvailableVlmModelIds());
        }

        // Get the model directory path
        Path modelDir = baseCachePath.resolve(descriptor.getCacheSubpath());

        // Check if model is already downloaded (SDZ format)
        if (!isVlmModelCached(normalizedId)) {
            LOGGER.info("VLM model {} not cached. Model needs to be imported to SDZ format.", modelId);
            LOGGER.info("Source: {} - Import using samediff-import-onnx to: {}",
                    descriptor.getHuggingFaceUrl(), modelDir.resolve(descriptor.getModelFile()));
        }

        return new VlmModelBundle(
                normalizedId,
                descriptor.getDisplayName(),
                modelDir,
                descriptor.getMetadata()
        );
    }

    /**
     * Build a VlmModelBundle from a registry entry.
     */
    private VlmModelBundle buildVlmBundleFromRegistry(RegistryModelEntry entry) throws IOException {
        Path modelDir = baseCachePath.resolve(entry.path);

        if (!Files.exists(modelDir)) {
            throw new IOException("VLM model directory not found: " + modelDir);
        }

        Map<String, Object> metadata = new HashMap<>();
        if (entry.embeddingDim != null) metadata.put("hidden_size", entry.embeddingDim);
        metadata.put("optimized", entry.optimized);
        metadata.put("model_file", entry.modelFile);

        LOGGER.info("Loading VLM model {} from registry: {}", entry.modelId, modelDir);

        return new VlmModelBundle(entry.modelId, entry.modelId, modelDir, metadata);
    }

    /**
     * Checks if a VLM model is cached locally (SDZ format).
     *
     * @param modelId The VLM model identifier
     * @return true if the model SDZ file is cached
     */
    public boolean isVlmModelCached(String modelId) {
        String normalizedId = modelId.toLowerCase().replace("_", "-");

        // Check registry first
        Optional<RegistryModelEntry> registryEntry = findActiveVlmModelInRegistry(normalizedId);
        if (registryEntry.isPresent()) {
            Path modelDir = baseCachePath.resolve(registryEntry.get().path);
            Path modelFile = modelDir.resolve(registryEntry.get().modelFile);
            return Files.exists(modelFile);
        }

        // Check ModelConstants
        ModelConstants.VlmModelDescriptor descriptor = ModelConstants.getVlmModelDescriptor(normalizedId);
        if (descriptor == null) {
            return false;
        }

        Path modelDir = baseCachePath.resolve(descriptor.getCacheSubpath());
        if (!Files.exists(modelDir)) {
            return false;
        }

        // Check for SDZ model file
        Path modelFile = modelDir.resolve(descriptor.getModelFile());
        return Files.exists(modelFile);
    }

    /**
     * Gets the cached path for a VLM model without downloading.
     *
     * @param modelId The VLM model identifier
     * @return The path to the cached model directory, or null if not cached
     */
    public Path getVlmModelPath(String modelId) {
        String normalizedId = modelId.toLowerCase().replace("_", "-");

        // Check registry first
        Optional<RegistryModelEntry> registryEntry = findActiveVlmModelInRegistry(normalizedId);
        if (registryEntry.isPresent()) {
            Path modelDir = baseCachePath.resolve(registryEntry.get().path);
            return Files.exists(modelDir) ? modelDir : null;
        }

        // Check ModelConstants
        ModelConstants.VlmModelDescriptor descriptor = ModelConstants.getVlmModelDescriptor(normalizedId);
        if (descriptor == null) {
            return null;
        }

        Path modelDir = baseCachePath.resolve(descriptor.getCacheSubpath());
        return Files.exists(modelDir) ? modelDir : null;
    }

    /**
     * Container for VLM model bundle.
     * VLM models must be in SameDiff (.sdz) format. Use samediff-import-onnx
     * to convert HuggingFace ONNX models to SDZ format.
     */
    public static class VlmModelBundle {
        private final String modelId;
        private final String displayName;
        private final Path modelDirectory;
        private final Map<String, Object> metadata;

        public VlmModelBundle(String modelId, String displayName, Path modelDirectory,
                              Map<String, Object> metadata) {
            this.modelId = modelId;
            this.displayName = displayName;
            this.modelDirectory = modelDirectory;
            this.metadata = metadata != null ? metadata : new HashMap<>();
        }

        public String getModelId() { return modelId; }
        public String getDisplayName() { return displayName; }
        public Path getModelDirectory() { return modelDirectory; }
        public Map<String, Object> getMetadata() { return metadata; }

        /**
         * Gets the SDZ model file name.
         */
        public String getModelFile() {
            return (String) metadata.getOrDefault("model_file", modelId + ".sdz");
        }

        /**
         * Gets the path to the SDZ model file.
         */
        public Path getModelFilePath() {
            return modelDirectory.resolve(getModelFile());
        }

        /**
         * Gets the File reference for the model directory.
         */
        public File getModelDirectoryFile() {
            return modelDirectory.toFile();
        }

        /**
         * Gets the File reference for the SDZ model file.
         */
        public File getModelFileFile() {
            return getModelFilePath().toFile();
        }

        /**
         * Check if the model directory exists.
         */
        public boolean exists() {
            return Files.exists(modelDirectory) && Files.isDirectory(modelDirectory);
        }

        /**
         * Check if the SDZ model file exists.
         */
        public boolean modelFileExists() {
            return Files.exists(getModelFilePath());
        }

        public String getDescription() {
            return (String) metadata.get("description");
        }

        public Integer getMaxNewTokens() {
            Object val = metadata.get("max_new_tokens");
            return val instanceof Integer ? (Integer) val : 4096;
        }

        public Integer getMaxImageSize() {
            Object val = metadata.get("max_image_size");
            return val instanceof Integer ? (Integer) val : 1024;
        }

        public String getFramework() {
            return (String) metadata.getOrDefault("framework", "samediff");
        }

        public String getVocabFile() {
            return (String) metadata.getOrDefault("vocab_file", "vocab.txt");
        }

        public Path getVocabFilePath() {
            return modelDirectory.resolve(getVocabFile());
        }

        public String getTokenizerConfigFile() {
            return (String) metadata.getOrDefault("tokenizer_config", "tokenizer_config.json");
        }

        public Path getTokenizerConfigPath() {
            return modelDirectory.resolve(getTokenizerConfigFile());
        }

        @Override
        public String toString() {
            return "VlmModelBundle{" +
                    "modelId='" + modelId + '\'' +
                    ", displayName='" + displayName + '\'' +
                    ", modelDirectory=" + modelDirectory +
                    ", modelFile='" + getModelFile() + '\'' +
                    ", exists=" + modelFileExists() +
                    '}';
        }
    }

    // ==================== Pipeline Model Support ====================

    /**
     * Container for pipeline-based model bundle.
     * Supports models loaded via samediff-pipeline from HuggingFace formats
     * (SafeTensors, GGUF, ONNX).
     */
    public static class PipelineModelBundle {
        private final String modelId;
        private final String displayName;
        private final Path modelDirectory;
        private final Map<String, Object> metadata;
        private final String format;

        public PipelineModelBundle(String modelId, String displayName, Path modelDirectory,
                                   Map<String, Object> metadata, String format) {
            this.modelId = modelId;
            this.displayName = displayName;
            this.modelDirectory = modelDirectory;
            this.metadata = metadata != null ? metadata : new HashMap<>();
            this.format = format;
        }

        public String getModelId() { return modelId; }
        public String getDisplayName() { return displayName; }
        public Path getModelDirectory() { return modelDirectory; }
        public Map<String, Object> getMetadata() { return metadata; }
        public String getFormat() { return format; }

        public File getModelDirectoryFile() {
            return modelDirectory.toFile();
        }

        public boolean exists() {
            return Files.exists(modelDirectory) && Files.isDirectory(modelDirectory);
        }

        public boolean hasConfigJson() {
            return Files.exists(modelDirectory.resolve("config.json"));
        }

        public boolean hasTokenizerJson() {
            return Files.exists(modelDirectory.resolve("tokenizer.json")) ||
                   Files.exists(modelDirectory.resolve("tokenizer_config.json"));
        }

        public String getArchitecture() {
            return (String) metadata.get("architecture");
        }

        public boolean isSharded() {
            Object val = metadata.get("sharded");
            return val instanceof Boolean && (Boolean) val;
        }

        @Override
        public String toString() {
            return "PipelineModelBundle{" +
                    "modelId='" + modelId + '\'' +
                    ", displayName='" + displayName + '\'' +
                    ", modelDirectory=" + modelDirectory +
                    ", format='" + format + '\'' +
                    ", exists=" + exists() +
                    '}';
        }
    }

    /**
     * Download a pipeline model from HuggingFace Hub.
     * Downloads all model files (config.json, tokenizer, weights) into the local cache directory.
     *
     * @param huggingFaceRepoId The HuggingFace repository ID (e.g., "Qwen/Qwen3-0.6B")
     * @param revision           Git revision or branch name (null/empty for "main")
     * @param hfToken            HuggingFace API token for private models (may be null)
     * @param progressConsumer   Receives progress messages during download (may be null)
     * @return Path to the downloaded model directory
     * @throws IOException if the download fails
     */
    void setHuggingFaceBaseUrlForTest(String baseUrl) {
        this.huggingFaceBaseUrl = baseUrl == null || baseUrl.isBlank()
                ? "https://huggingface.co"
                : baseUrl.replaceAll("/+$", "");
    }

    /**
     * Structured byte-level download progress event emitted during HuggingFace downloads.
     * Unknown totals are encoded as {@code -1} (never fabricated as {@code 0}).
     */
    public record DownloadProgress(
            String phase,
            String fileName,
            long fileBytesDownloaded,
            long fileTotalBytes,
            long bytesDownloaded,
            long totalBytes,
            int fileIndex,
            int totalFiles,
            String message) {
    }

    public Path downloadPipelineModel(String huggingFaceRepoId, String revision, String hfToken,
                                      Consumer<String> progressConsumer)
            throws IOException {
        return downloadPipelineModel(huggingFaceRepoId, revision, hfToken, progressConsumer, null);
    }

    public Path downloadPipelineModel(String huggingFaceRepoId, String revision, String hfToken,
                                      Consumer<String> progressConsumer,
                                      Consumer<DownloadProgress> structuredProgress)
            throws IOException {
        return downloadPipelineModel(huggingFaceRepoId, revision, hfToken, progressConsumer, structuredProgress, null);
    }

    public Path downloadPipelineModel(String huggingFaceRepoId, String revision, String hfToken,
                                      Consumer<String> progressConsumer,
                                      Consumer<DownloadProgress> structuredProgress,
                                      String preferredQuant)
            throws IOException {
        String effectiveRevision = (revision != null && !revision.isBlank()) ? revision : "main";
        String requestedQuant = (preferredQuant != null && !preferredQuant.isBlank()) ? preferredQuant.trim() : null;
        Path modelDir = getPipelineModelDirectory(huggingFaceRepoId);
        Files.createDirectories(modelDir);
        if (!hasCachedWeightFile(modelDir)) {
            Dl4jFlatCacheSupport.tryMaterializeSymlinkDirectory(
                    huggingFaceRepoId, Dl4jFlatCacheSupport.defaultCacheDir(), modelDir);
        }

        emitProgress(structuredProgress, new DownloadProgress(
                "resolving", null, 0L, -1L, 0L, -1L, 0, 0,
                "Resolving files for " + huggingFaceRepoId + "…"));

        // Build the HuggingFace Hub URL base
        String origin = huggingFaceBaseUrl.replaceAll("/+$", "");
        String baseUrl = origin + "/" + huggingFaceRepoId + "/resolve/" + effectiveRevision;

        // Files to try downloading (standard HuggingFace repo layout)
        String[] candidateFiles = {
            "config.json",
            "tokenizer.json",
            "tokenizer_config.json",
            "special_tokens_map.json",
            "added_tokens.json",
            "chat_template.jinja",
            "generation_config.json",
            "vocab.txt",
            "model.safetensors",
            "model.safetensors.index.json",
            "pytorch_model.bin",
            "model.gguf",
            "model.onnx"
        };

        boolean anyDownloaded = false;
        long cumulativeBytes = 0L;
        HttpClient httpClient = HF_DOWNLOAD_HTTP_CLIENT;

        // Fetch the root tree once upfront so we skip 8-12 blind sequential 404 probes on
        // GGUF/sharded/ONNX repos and reuse exact file sizes across candidate & shard downloads.
        List<HfTreeEntry> prefetchedRootTree = listHuggingFaceTree(
                origin, huggingFaceRepoId, effectiveRevision, "", httpClient, hfToken);
        Map<String, Long> rootFileSizes = null;
        boolean treeHasSafetensors = false;
        if (!prefetchedRootTree.isEmpty()) {
            rootFileSizes = new HashMap<>();
            for (HfTreeEntry entry : prefetchedRootTree) {
                if ("file".equalsIgnoreCase(entry.type())) {
                    rootFileSizes.put(entry.path(), entry.size());
                    if (entry.path().endsWith(".safetensors")) {
                        treeHasSafetensors = true;
                    }
                }
            }
        }

        for (String fileName : candidateFiles) {
            if (rootFileSizes != null
                    && !rootFileSizes.containsKey(fileName)
                    && !(treeHasSafetensors && "model.safetensors.index.json".equals(fileName))
                    && prefetchedRootTree.size() < 1000) {
                continue;
            }
            String fileUrl = baseUrl + "/" + fileName;
            Path destPath = modelDir.resolve(fileName);
            boolean singleWeightCandidate = isSingleFileWeightCandidate(fileName);
            int candidateIdx = singleWeightCandidate ? 1 : 0;
            int candidateTotal = singleWeightCandidate ? 1 : 0;

            if (Files.isRegularFile(destPath)) {
                long existing = safeFileSize(destPath);
                cumulativeBytes += existing;
                if (progressConsumer != null) progressConsumer.accept("Cached: " + fileName);
                emitProgress(structuredProgress, new DownloadProgress(
                        "cached", fileName, existing, existing,
                        cumulativeBytes, singleWeightCandidate ? cumulativeBytes : -1L,
                        candidateIdx, candidateTotal,
                        "Cached: " + fileName));
                anyDownloaded = true;
                continue;
            }
            long knownSize = rootFileSizes != null ? rootFileSizes.getOrDefault(fileName, -1L) : -1L;
            long written = downloadSingleFile(
                    fileUrl, destPath, httpClient, hfToken, progressConsumer,
                    knownSize, cumulativeBytes, -1L, candidateIdx, candidateTotal, structuredProgress);
            if (written >= 0L) {
                cumulativeBytes += written;
                anyDownloaded = true;
            }
        }

        // Sharded safetensors repositories split weights across
        // model-XXXXX-of-XXXXX.safetensors files listed in the index shard map.
        // The fixed candidate list cannot name those files, so resolve them from
        // the downloaded index; a repo without the index is untouched.
        long shardBytes = downloadShardedWeights(
                origin, huggingFaceRepoId, effectiveRevision,
                modelDir.resolve("model.safetensors.index.json"),
                baseUrl, modelDir, httpClient, hfToken, progressConsumer,
                cumulativeBytes, structuredProgress, prefetchedRootTree);
        if (shardBytes >= 0L) {
            cumulativeBytes += shardBytes;
            anyDownloaded = true;
        }

        // Real HuggingFace GGUF repos (e.g., Qwen/Qwen2.5-0.5B-Instruct-GGUF) name files by
        // quantization (qwen2.5-0.5b-instruct-q4_k_m.gguf) and ONNX repos often place weights
        // under onnx/model.onnx. When fixed candidate probing did not find a weight file, discover
        // actual repository files through the HuggingFace Hub tree API.
        if (requestedQuant != null || !hasCachedWeightFile(modelDir)) {
            long discoveredBytes = downloadDiscoveredHuggingFaceWeights(
                    origin, huggingFaceRepoId, effectiveRevision, baseUrl, modelDir,
                    httpClient, hfToken, progressConsumer, cumulativeBytes, structuredProgress,
                    requestedQuant, prefetchedRootTree);
            if (discoveredBytes >= 0L) {
                cumulativeBytes += discoveredBytes;
                anyDownloaded = true;
            }
        }

        // GGUF-only repositories (e.g. unsloth/Qwen3.8-Flash-Next-GGUF) frequently omit
        // tokenizer.json because GGUF embeds vocab metadata while Kompile's serving path
        // loads a tokenizer.json sidecar. When missing, probe the companion base repo
        // (repoId without its -GGUF suffix) for small tokenizer/chat-template sidecars.
        if (!Files.isRegularFile(modelDir.resolve("tokenizer.json"))) {
            long companionBytes = downloadCompanionTokenizerFiles(
                    origin, huggingFaceRepoId, effectiveRevision, modelDir,
                    httpClient, hfToken, progressConsumer, cumulativeBytes, structuredProgress);
            if (companionBytes > 0L) {
                cumulativeBytes += companionBytes;
            }
        }

        if (!anyDownloaded || !hasCachedWeightFile(modelDir)) {
            throw new IOException("Could not download model weights for: " + huggingFaceRepoId
                    + ". Check the model ID and ensure the model exists on HuggingFace Hub"
                    + (hfToken == null || hfToken.isBlank()
                    ? " (set HF_TOKEN or configure huggingface auth for gated repositories)." : "."));
        }

        if (progressConsumer != null) {
            progressConsumer.accept("Model saved to: " + modelDir);
        }
        emitProgress(structuredProgress, new DownloadProgress(
                "completed", null, 0L, -1L, cumulativeBytes, cumulativeBytes > 0L ? cumulativeBytes : -1L,
                0, 0, "Model saved to: " + modelDir));
        return modelDir;
    }

    private long downloadCompanionTokenizerFiles(
            String origin,
            String huggingFaceRepoId,
            String revision,
            Path modelDir,
            HttpClient httpClient,
            String hfToken,
            Consumer<String> progressConsumer,
            long priorBytes,
            Consumer<DownloadProgress> structuredProgress) throws IOException {
        String companionRepo = stripGgufSuffix(huggingFaceRepoId);
        if (companionRepo == null) {
            return 0L;
        }
        String companionBaseUrl = origin + "/" + companionRepo + "/resolve/" + revision;
        String[] tokenizerFiles = {
            "tokenizer.json",
            "tokenizer_config.json",
            "special_tokens_map.json",
            "added_tokens.json",
            "chat_template.jinja",
            "generation_config.json"
        };
        long bytes = 0L;
        for (String fileName : tokenizerFiles) {
            Path destPath = modelDir.resolve(fileName);
            if (Files.isRegularFile(destPath)) {
                continue;
            }
            long written = downloadSingleFile(
                    companionBaseUrl + "/" + fileName, destPath, httpClient, hfToken, progressConsumer,
                    -1L, priorBytes + bytes, -1L, 0, 0, structuredProgress, false);
            if (written > 0L) {
                bytes += written;
            }
        }
        return bytes;
    }

    private static String stripGgufSuffix(String repoId) {
        if (repoId == null) return null;
        String lower = repoId.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith("-gguf") || lower.endsWith("_gguf")) {
            String stripped = repoId.substring(0, repoId.length() - 5);
            return stripped.contains("/") && !stripped.endsWith("/") ? stripped : null;
        }
        return null;
    }

    private long downloadDiscoveredHuggingFaceWeights(
            String origin,
            String huggingFaceRepoId,
            String revision,
            String resolveBaseUrl,
            Path modelDir,
            HttpClient httpClient,
            String hfToken,
            Consumer<String> progressConsumer,
            long priorBytes,
            Consumer<DownloadProgress> structuredProgress,
            String requestedQuant,
            List<HfTreeEntry> prefetchedRootTree) throws IOException {
        emitProgress(structuredProgress, new DownloadProgress(
                "resolving", null, 0L, -1L, priorBytes, -1L, 0, 0,
                "Inspecting repository tree for " + huggingFaceRepoId + "…"));
        List<HfTreeEntry> rootEntries = (prefetchedRootTree != null && !prefetchedRootTree.isEmpty())
                ? prefetchedRootTree
                : listHuggingFaceTree(origin, huggingFaceRepoId, revision, "", httpClient, hfToken);
        if (rootEntries.isEmpty()) {
            return -1L;
        }
        List<HfTreeEntry> ggufMain = new ArrayList<>();
        List<HfTreeEntry> ggufMmproj = new ArrayList<>();
        List<HfTreeEntry> sdzFiles = new ArrayList<>();
        List<HfTreeEntry> onnxFiles = new ArrayList<>();
        List<HfTreeEntry> auxiliaryFiles = new ArrayList<>();
        List<HfTreeEntry> subdirs = new ArrayList<>();
        java.util.Map<String, Long> sizeByPath = new java.util.HashMap<>();
        boolean hasOnnxSubdir = false;
        boolean hasVoicesSubdir = false;
        for (HfTreeEntry entry : rootEntries) {
            if ("directory".equalsIgnoreCase(entry.type())) {
                if ("onnx".equalsIgnoreCase(entry.path())) {
                    hasOnnxSubdir = true;
                } else if ("voices".equalsIgnoreCase(entry.path())) {
                    hasVoicesSubdir = true;
                } else {
                    subdirs.add(entry);
                }
                continue;
            }
            if (entry.size() >= 0L) {
                sizeByPath.put(entry.path(), entry.size());
            }
            String lower = entry.path().toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(".gguf")) {
                if (isMmprojGguf(lower)) {
                    ggufMmproj.add(entry);
                } else if (!isAuxiliaryGgufSidecar(lower)) {
                    ggufMain.add(entry);
                }
            } else if (lower.endsWith(".sdz")) {
                sdzFiles.add(entry);
            } else if (lower.endsWith(".onnx")) {
                onnxFiles.add(entry);
            } else if (isAuxiliaryModelFile(lower)) {
                auxiliaryFiles.add(entry);
            }
        }

        // Unsloth and other large-model GGUF repositories organize quantizations into
        // per-quant subdirectories (e.g. UD-Q4_K_XL/, Q4_K_M/, Q8_0/) and often split
        // each quantization into multi-part shards (*-00001-of-0000N.gguf). When no
        // main GGUF exists at the repo root, probe quant-named subdirectories in
        // quantization preference order.
        if (ggufMain.isEmpty() && sdzFiles.isEmpty() && !subdirs.isEmpty()) {
            List<HfTreeEntry> quantDirs = new ArrayList<>();
            for (HfTreeEntry dir : subdirs) {
                if (ggufQuantizationRank(dir.path()) < UNKNOWN_GGUF_QUANT_RANK
                        || (requestedQuant != null && matchesRequestedQuant(dir.path(), requestedQuant))) {
                    quantDirs.add(dir);
                }
            }
            quantDirs.sort(Comparator
                    .comparingInt((HfTreeEntry e) -> requestedQuant != null && matchesRequestedQuant(e.path(), requestedQuant) ? 0 : 1)
                    .thenComparingInt(e -> ggufQuantizationRank(e.path()))
                    .thenComparing(HfTreeEntry::path));
            for (HfTreeEntry dir : quantDirs) {
                if (requestedQuant != null && !matchesRequestedQuant(dir.path(), requestedQuant)) {
                    // Only probe non-matching subdirs if no subdir matched by name
                    boolean anyMatchingDir = quantDirs.stream()
                            .anyMatch(d -> matchesRequestedQuant(d.path(), requestedQuant));
                    if (anyMatchingDir) {
                        continue;
                    }
                }
                List<HfTreeEntry> dirEntries = listHuggingFaceTree(
                        origin, huggingFaceRepoId, revision, dir.path(), httpClient, hfToken);
                for (HfTreeEntry entry : dirEntries) {
                    if (!"file".equalsIgnoreCase(entry.type())) continue;
                    if (entry.size() >= 0L) {
                        sizeByPath.put(entry.path(), entry.size());
                    }
                    String lower = entry.path().toLowerCase(java.util.Locale.ROOT);
                    if (lower.endsWith(".gguf")) {
                        if (isMmprojGguf(lower)) {
                            ggufMmproj.add(entry);
                        } else if (!isAuxiliaryGgufSidecar(lower)) {
                            ggufMain.add(entry);
                        }
                    } else if (isAuxiliaryModelFile(lower)) {
                        auxiliaryFiles.add(entry);
                    }
                }
                if (!ggufMain.isEmpty() && (requestedQuant == null
                        || ggufMain.stream().anyMatch(e -> matchesRequestedQuant(e.path(), requestedQuant)))) {
                    break;
                }
            }
        }

        List<String> selectedPaths = new ArrayList<>();
        if (!ggufMain.isEmpty()) {
            for (HfTreeEntry part : selectPreferredGgufGroup(ggufMain, requestedQuant, huggingFaceRepoId)) {
                selectedPaths.add(part.path());
            }
            if (!ggufMmproj.isEmpty()) {
                selectedPaths.add(selectPreferredGguf(ggufMmproj).path());
            }
        } else if (!sdzFiles.isEmpty()) {
            for (HfTreeEntry entry : sdzFiles) {
                selectedPaths.add(entry.path());
            }
        } else {
            if (onnxFiles.isEmpty() && hasOnnxSubdir) {
                List<HfTreeEntry> onnxDirEntries = listHuggingFaceTree(
                        origin, huggingFaceRepoId, revision, "onnx", httpClient, hfToken);
                for (HfTreeEntry entry : onnxDirEntries) {
                    if (!"file".equalsIgnoreCase(entry.type())) continue;
                    if (entry.size() >= 0L) {
                        sizeByPath.put(entry.path(), entry.size());
                    }
                    String lower = entry.path().toLowerCase(java.util.Locale.ROOT);
                    if (lower.endsWith(".onnx")) {
                        onnxFiles.add(entry);
                    } else if (isAuxiliaryModelFile(lower)) {
                        auxiliaryFiles.add(entry);
                    }
                }
            }
            if (!onnxFiles.isEmpty()) {
                HfTreeEntry chosenOnnx = selectPreferredOnnx(onnxFiles, requestedQuant);
                selectedPaths.add(chosenOnnx.path());
                // Include companion Piper .onnx.json if present alongside the selected ONNX file
                String companionJson = chosenOnnx.path() + ".json";
                for (HfTreeEntry aux : auxiliaryFiles) {
                    if (aux.path().equalsIgnoreCase(companionJson)) {
                        selectedPaths.add(aux.path());
                    }
                }
            }
            if (hasVoicesSubdir && !onnxFiles.isEmpty()) {
                List<HfTreeEntry> voiceEntries = listHuggingFaceTree(
                        origin, huggingFaceRepoId, revision, "voices", httpClient, hfToken);
                for (HfTreeEntry entry : voiceEntries) {
                    if (!"file".equalsIgnoreCase(entry.type())) continue;
                    String lower = entry.path().toLowerCase(java.util.Locale.ROOT);
                    if (lower.endsWith(".bin") || lower.endsWith(".npy") || lower.endsWith(".npz")) {
                        if (entry.size() >= 0L) {
                            sizeByPath.put(entry.path(), entry.size());
                        }
                        auxiliaryFiles.add(entry);
                    }
                }
            }
        }
        if (selectedPaths.isEmpty()) {
            return -1L;
        }
        for (HfTreeEntry aux : auxiliaryFiles) {
            selectedPaths.add(aux.path());
        }

        List<String> safePaths = new ArrayList<>();
        Path normalizedDir = modelDir.toAbsolutePath().normalize();
        for (String repoPath : new java.util.LinkedHashSet<>(selectedPaths)) {
            if (!isSafeRepoRelativePath(repoPath)) {
                LOGGER.warn("Skipping unsafe HuggingFace tree path: {}", repoPath);
                continue;
            }
            String localRel = localRelativeTargetPath(repoPath);
            Path destPath = normalizedDir.resolve(localRel).normalize();
            if (!destPath.startsWith(normalizedDir)) {
                continue;
            }
            safePaths.add(repoPath);
        }
        if (safePaths.isEmpty()) {
            return -1L;
        }

        long knownBatchTotal = priorBytes;
        boolean allWeightSizesKnown = true;
        for (String repoPath : safePaths) {
            String localRel = localRelativeTargetPath(repoPath);
            boolean auxiliary = isAuxiliaryModelFile(localRel.toLowerCase(java.util.Locale.ROOT));
            Path destPath = normalizedDir.resolve(localRel).normalize();
            if (Files.isRegularFile(destPath)) {
                // Support/probing files were already counted in priorBytes; only cached weight shards
                // need to be added to both numerator and denominator for consistent resume progress.
                if (!auxiliary) {
                    knownBatchTotal += safeFileSize(destPath);
                }
                continue;
            }
            Long sz = sizeByPath.get(repoPath);
            if (sz != null && sz >= 0L) {
                knownBatchTotal += sz;
            } else if (!auxiliary) {
                allWeightSizesKnown = false;
            }
        }
        long batchTotalBytes = allWeightSizesKnown && knownBatchTotal > 0L ? knownBatchTotal : -1L;

        boolean downloadedAny = false;
        long batchBytesWritten = 0L;
        int totalFiles = safePaths.size();
        record PendingDiscoveredFile(int index, String repoPath, String localRel, Path destPath, long knownSize, boolean required) { }
        List<PendingDiscoveredFile> toFetch = new ArrayList<>();
        int fileIndex = 0;
        for (String repoPath : safePaths) {
            fileIndex++;
            String localRel = localRelativeTargetPath(repoPath);
            Path destPath = normalizedDir.resolve(localRel).normalize();
            if (destPath.getParent() != null) {
                Files.createDirectories(destPath.getParent());
            }
            long knownFileSize = sizeByPath.getOrDefault(repoPath, -1L);
            if (Files.isRegularFile(destPath)) {
                long existing = safeFileSize(destPath);
                if (!isAuxiliaryModelFile(localRel.toLowerCase(java.util.Locale.ROOT))) {
                    batchBytesWritten += existing;
                }
                if (progressConsumer != null) progressConsumer.accept("Cached: " + localRel);
                emitProgress(structuredProgress, new DownloadProgress(
                        "cached", localRel, existing, existing,
                        priorBytes + batchBytesWritten, batchTotalBytes,
                        fileIndex, totalFiles, "Cached: " + localRel));
                downloadedAny = true;
                continue;
            }
            boolean required = !isAuxiliaryModelFile(localRel.toLowerCase(java.util.Locale.ROOT));
            toFetch.add(new PendingDiscoveredFile(fileIndex, repoPath, localRel, destPath, knownFileSize, required));
        }

        if (toFetch.size() <= 1) {
            for (PendingDiscoveredFile item : toFetch) {
                String encodedPath = encodeRepoPath(item.repoPath());
                long written = downloadSingleFile(
                        resolveBaseUrl + "/" + encodedPath, item.destPath(), httpClient, hfToken, progressConsumer,
                        item.knownSize(), priorBytes + batchBytesWritten, batchTotalBytes,
                        item.index(), totalFiles, structuredProgress, item.required(), -1);
                if (written >= 0L) {
                    batchBytesWritten += written;
                    downloadedAny = true;
                }
            }
        } else {
            int fileWorkers = Math.min(DEFAULT_CONCURRENT_SHARDS, toFetch.size());
            AtomicLong sharedBatchWritten = new AtomicLong(batchBytesWritten);
            AtomicBoolean anyOk = new AtomicBoolean(downloadedAny);
            ExecutorService shardPool = Executors.newFixedThreadPool(fileWorkers, r -> {
                Thread t = new Thread(r, "kompile-hf-file-dl");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Future<?>> futures = new ArrayList<>(toFetch.size());
                for (PendingDiscoveredFile item : toFetch) {
                    futures.add(shardPool.submit(() -> {
                        String encodedPath = encodeRepoPath(item.repoPath());
                        long written = downloadSingleFile(
                                resolveBaseUrl + "/" + encodedPath, item.destPath(), httpClient, hfToken, progressConsumer,
                                item.knownSize(), priorBytes + sharedBatchWritten.get(), batchTotalBytes,
                                item.index(), totalFiles, structuredProgress, item.required(), CONCURRENT_SHARD_CONNECTIONS);
                        if (written >= 0L) {
                            sharedBatchWritten.addAndGet(written);
                            anyOk.set(true);
                        }
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Download interrupted", ie);
                    } catch (ExecutionException ee) {
                        Throwable cause = ee.getCause();
                        if (cause instanceof IOException io) throw io;
                        throw new IOException("Failed downloading repository file: " + cause.getMessage(), cause);
                    }
                }
            } finally {
                shardPool.shutdownNow();
            }
            batchBytesWritten = sharedBatchWritten.get();
            downloadedAny = anyOk.get();
        }
        return downloadedAny ? batchBytesWritten : -1L;
    }

    private record HfTreeEntry(String type, String path, long size) { }

    private List<HfTreeEntry> listHuggingFaceTree(
            String origin,
            String repoId,
            String revision,
            String subpath,
            HttpClient httpClient,
            String hfToken) throws IOException {
        String apiUrl = origin + "/api/models/" + repoId + "/tree/" + revision
                + (subpath == null || subpath.isBlank() ? "" : "/" + encodeRepoPath(subpath));
        try {
            URI initialUri = URI.create(apiUrl);
            URI currentUri = initialUri;
            HttpResponse<String> response = null;
            for (int redirect = 0; redirect <= 5; redirect++) {
                var requestBuilder = HttpRequest.newBuilder()
                        .uri(currentUri)
                        .timeout(Duration.ofSeconds(30))
                        .header("Accept", "application/json")
                        .header("User-Agent", "Kompile-ModelManager/1.0")
                        .GET();
                if (hfToken != null && !hfToken.isBlank() && sameAuthOrigin(initialUri, currentUri)) {
                    requestBuilder.header("Authorization", "Bearer " + hfToken.trim());
                }
                response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = response.headers().firstValue("Location").orElse(null);
                    if (location == null || location.isBlank()) {
                        return List.of();
                    }
                    currentUri = currentUri.resolve(location);
                    continue;
                }
                break;
            }
            if (response == null || response.statusCode() != 200) {
                LOGGER.debug("HuggingFace tree API returned HTTP {} for {}",
                        response != null ? response.statusCode() : -1, apiUrl);
                return List.of();
            }
            JsonNode tree = objectMapper.readTree(response.body());
            if (!tree.isArray()) {
                return List.of();
            }
            List<HfTreeEntry> entries = new ArrayList<>();
            for (JsonNode item : tree) {
                String type = item.path("type").asText("");
                String path = item.path("path").asText("");
                long size = item.has("size") ? item.path("size").asLong(-1L) : -1L;
                long lfsSize = item.path("lfs").path("size").asLong(-1L);
                if (lfsSize > size) {
                    size = lfsSize;
                }
                if (!path.isBlank()) {
                    entries.add(new HfTreeEntry(type, path, size));
                }
            }
            return entries;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while listing HuggingFace repository " + repoId, e);
        } catch (Exception e) {
            LOGGER.debug("Could not list HuggingFace tree {}: {}", apiUrl, e.getMessage());
            return List.of();
        }
    }

    private static boolean isSingleFileWeightCandidate(String fileName) {
        if (fileName == null) return false;
        return switch (fileName.toLowerCase(java.util.Locale.ROOT)) {
            case "model.safetensors", "pytorch_model.bin", "model.gguf", "model.onnx" -> true;
            default -> false;
        };
    }

    private static final java.util.regex.Pattern SPLIT_GGUF_PATTERN =
            java.util.regex.Pattern.compile("^(.*)-([0-9]{5})-of-([0-9]{5})\\.gguf$",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final int UNKNOWN_GGUF_QUANT_RANK = 100;

    static String selectPreferredGgufPath(List<String> paths) {
        List<HfTreeEntry> entries = paths.stream().map(p -> new HfTreeEntry("file", p, 0L)).toList();
        return selectPreferredGguf(entries).path();
    }

    private static List<HfTreeEntry> selectPreferredGgufGroup(
            List<HfTreeEntry> candidates, String requestedQuant, String repoId) throws IOException {
        java.util.Map<String, List<HfTreeEntry>> groups = new java.util.LinkedHashMap<>();
        for (HfTreeEntry entry : candidates) {
            String key = splitGgufGroupKey(entry.path());
            groups.computeIfAbsent(key != null ? key : entry.path(), ignored -> new ArrayList<>())
                    .add(entry);
        }
        java.util.stream.Stream<java.util.Map.Entry<String, List<HfTreeEntry>>> eligible = groups.entrySet().stream();
        if (requestedQuant != null && !requestedQuant.isBlank()) {
            List<java.util.Map.Entry<String, List<HfTreeEntry>>> matched = groups.entrySet().stream()
                    .filter(e -> matchesRequestedQuant(e.getKey(), requestedQuant)
                            || e.getValue().stream().anyMatch(item -> matchesRequestedQuant(item.path(), requestedQuant)))
                    .toList();
            if (matched.isEmpty()) {
                throw new IOException("Requested quantization '" + requestedQuant + "' was not found in "
                        + repoId + " (available: " + String.join(", ", groups.keySet()) + ")");
            }
            eligible = matched.stream();
        }
        List<HfTreeEntry> chosen = eligible
                .min(Comparator.comparingInt((java.util.Map.Entry<String, List<HfTreeEntry>> e) ->
                                ggufQuantizationRank(e.getKey()))
                        .thenComparingLong(e -> {
                            long sum = 0L;
                            for (HfTreeEntry item : e.getValue()) {
                                if (item.size() <= 0L) return Long.MAX_VALUE;
                                sum += item.size();
                            }
                            return sum;
                        })
                        .thenComparing(java.util.Map.Entry::getKey))
                .orElseThrow()
                .getValue();
        chosen.sort(Comparator
                .comparingInt((HfTreeEntry e) -> splitGgufShardIndex(e.path()))
                .thenComparing(HfTreeEntry::path));
        return chosen;
    }

    private static boolean matchesRequestedQuant(String pathOrDir, String requestedQuant) {
        if (pathOrDir == null || requestedQuant == null || requestedQuant.isBlank()) {
            return false;
        }
        String target = requestedQuant.trim().toLowerCase(java.util.Locale.ROOT);
        String candidate = pathOrDir.trim().toLowerCase(java.util.Locale.ROOT);
        if (candidate.equals(target) || candidate.contains(target)) {
            return true;
        }
        // Normalize separator differences (e.g. UD_Q2_K_XL vs UD-Q2_K_XL)
        String normTarget = target.replace('_', '-');
        String normCandidate = candidate.replace('_', '-');
        return normCandidate.contains(normTarget);
    }

    private static String splitGgufGroupKey(String path) {
        if (path == null) return null;
        java.util.regex.Matcher matcher = SPLIT_GGUF_PATTERN.matcher(path);
        if (!matcher.matches()) return null;
        int total = Integer.parseInt(matcher.group(3));
        return total > 1 ? matcher.group(1) + "::" + matcher.group(3) : null;
    }

    private static int splitGgufShardIndex(String path) {
        if (path == null) return 0;
        java.util.regex.Matcher matcher = SPLIT_GGUF_PATTERN.matcher(path);
        if (!matcher.matches()) return 0;
        int total = Integer.parseInt(matcher.group(3));
        return total > 1 ? Integer.parseInt(matcher.group(2)) : 0;
    }

    private static boolean isMmprojGguf(String lowerPath) {
        String name = lowerPath.contains("/")
                ? lowerPath.substring(lowerPath.lastIndexOf('/') + 1)
                : lowerPath;
        return name.contains("mmproj");
    }

    private static boolean isAuxiliaryGgufSidecar(String lowerPath) {
        String name = lowerPath.contains("/")
                ? lowerPath.substring(lowerPath.lastIndexOf('/') + 1)
                : lowerPath;
        return name.contains("mmproj") || name.startsWith("mtp-") || name.startsWith("mtp_");
    }

    private static HfTreeEntry selectPreferredGguf(List<HfTreeEntry> candidates) {
        return candidates.stream()
                .min(Comparator.comparingInt((HfTreeEntry e) -> ggufQuantizationRank(e.path()))
                        .thenComparingLong(e -> e.size() > 0 ? e.size() : Long.MAX_VALUE)
                        .thenComparing(HfTreeEntry::path))
                .orElseThrow();
    }

    private static int ggufQuantizationRank(String path) {
        String lower = path.toLowerCase(java.util.Locale.ROOT);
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

    private static String localRelativeTargetPath(String repoPath) {
        if (repoPath == null) {
            return "";
        }
        String lower = repoPath.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("voices/")) {
            return repoPath;
        }
        return repoPath.contains("/")
                ? repoPath.substring(repoPath.lastIndexOf('/') + 1)
                : repoPath;
    }

    private static HfTreeEntry selectPreferredOnnx(List<HfTreeEntry> candidates, String requestedQuant) {
        if (requestedQuant != null && !requestedQuant.isBlank()) {
            String q = requestedQuant.trim().toLowerCase(java.util.Locale.ROOT);
            List<HfTreeEntry> matched = candidates.stream()
                    .filter(e -> {
                        String name = e.path().toLowerCase(java.util.Locale.ROOT);
                        if ("int8".equals(q) || "quantized".equals(q) || "q8".equals(q)) {
                            return name.contains("quantized") || name.contains("int8") || name.contains("q8");
                        }
                        if ("fp32".equals(q) || "f32".equals(q)) {
                            return name.equals("model.onnx") || name.endsWith("/model.onnx")
                                    || name.contains("fp32")
                                    || (!name.contains("quantized") && !name.contains("int8")
                                            && !name.contains("uint8") && !name.contains("fp16") && !name.contains("q4"));
                        }
                        return matchesRequestedQuant(name, q);
                    })
                    .toList();
            if (!matched.isEmpty()) {
                return matched.stream()
                        .min(Comparator.comparing(HfTreeEntry::path))
                        .orElseThrow();
            }
        }
        return candidates.stream()
                .min(Comparator.comparingInt((HfTreeEntry e) -> {
                            String name = e.path().toLowerCase(java.util.Locale.ROOT);
                            if (name.equals("model.onnx") || name.endsWith("/model.onnx")) return 0;
                            if (!name.contains("quantized") && !name.contains("int8") && !name.contains("q4")) return 1;
                            return 2;
                        })
                        .thenComparing(HfTreeEntry::path))
                .orElseThrow();
    }

    private static boolean isAuxiliaryModelFile(String lowerPath) {
        if (lowerPath.startsWith("voices/")
                && (lowerPath.endsWith(".bin") || lowerPath.endsWith(".npy") || lowerPath.endsWith(".npz"))) {
            return true;
        }
        String name = lowerPath.contains("/")
                ? lowerPath.substring(lowerPath.lastIndexOf('/') + 1)
                : lowerPath;
        return name.equals("tokenizer.json")
                || name.equals("tokenizer_config.json")
                || name.equals("special_tokens_map.json")
                || name.equals("added_tokens.json")
                || name.equals("chat_template.jinja")
                || name.equals("generation_config.json")
                || name.equals("config.json")
                || name.equals("vocab.txt")
                || name.endsWith(".onnx.json")
                || (name.startsWith("voices") && (name.endsWith(".bin") || name.endsWith(".npz")));
    }

    private static boolean isSafeRepoRelativePath(String path) {
        if (path == null || path.isBlank() || path.startsWith("/") || path.contains("\\")) {
            return false;
        }
        for (String segment : path.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                return false;
            }
        }
        return true;
    }

    private static String encodeRepoPath(String repoPath) {
        String[] parts = repoPath.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(java.net.URLEncoder.encode(parts[i], java.nio.charset.StandardCharsets.UTF_8)
                    .replace("+", "%20"));
        }
        return sb.toString();
    }

    private boolean hasCompleteSafetensorsShards(Path modelDir) {
        Path indexPath = modelDir.resolve("model.safetensors.index.json");
        if (!Files.isRegularFile(indexPath)) {
            return true;
        }
        try {
            JsonNode weightMap = objectMapper.readTree(indexPath.toFile()).path("weight_map");
            if (!weightMap.isObject()) {
                return false;
            }
            java.util.Set<String> shards = new java.util.LinkedHashSet<>();
            weightMap.forEach(node -> {
                if (node.isTextual() && !node.asText().isBlank()) {
                    shards.add(node.asText());
                }
            });
            if (shards.isEmpty()) {
                return false;
            }
            for (String shard : shards) {
                if (shard.contains("/") || shard.contains("\\") || shard.contains("..")) {
                    return false;
                }
                if (!Files.isRegularFile(modelDir.resolve(shard))) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean hasCompleteSplitGguf(Path ggufPath) {
        String fileName = ggufPath.getFileName().toString();
        java.util.regex.Matcher matcher = SPLIT_GGUF_PATTERN.matcher(fileName);
        if (!matcher.matches()) {
            return true;
        }
        int total = Integer.parseInt(matcher.group(3));
        if (total <= 1) {
            return true;
        }
        Path parent = ggufPath.getParent();
        if (parent == null) {
            return false;
        }
        String prefix = matcher.group(1);
        for (int i = 1; i <= total; i++) {
            String shardName = String.format("%s-%05d-of-%05d.gguf", prefix, i, total);
            if (!Files.isRegularFile(parent.resolve(shardName))) {
                return false;
            }
        }
        return true;
    }

    private boolean hasCachedWeightFile(Path modelDir) {
        if (!Files.isDirectory(modelDir)) {
            return false;
        }
        boolean safetensorsIndexPresent = Files.isRegularFile(modelDir.resolve("model.safetensors.index.json"));
        boolean safetensorsComplete = !safetensorsIndexPresent || hasCompleteSafetensorsShards(modelDir);
        try (var modelFiles = Files.walk(modelDir, 2)) {
            return modelFiles
                    .filter(Files::isRegularFile)
                    .anyMatch(p -> {
                        String name = p.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                        if (name.endsWith(".part")) {
                            return false;
                        }
                        if (name.endsWith(".sdz") || name.endsWith(".onnx") || name.endsWith(".bin")) {
                            return true;
                        }
                        if (name.endsWith(".gguf")) {
                            return !isAuxiliaryGgufSidecar(name) && hasCompleteSplitGguf(p);
                        }
                        if (name.endsWith(".safetensors")) {
                            return safetensorsComplete;
                        }
                        return false;
                    });
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Download every unique shard named in a safetensors index weight map.
     * Fails closed with {@link IOException} if any referenced shard fails to download
     * or is missing after the loop.
     */
    private long downloadShardedWeights(
            String origin,
            String huggingFaceRepoId,
            String revision,
            Path indexPath,
            String baseUrl,
            Path modelDir,
            HttpClient httpClient,
            String hfToken,
            Consumer<String> progressConsumer,
            long priorBytes,
            Consumer<DownloadProgress> structuredProgress,
            List<HfTreeEntry> prefetchedRootTree) throws IOException {
        if (!Files.isRegularFile(indexPath)) {
            return -1L;
        }
        java.util.Set<String> shards;
        long metadataTotalSize = -1L;
        try {
            JsonNode indexRoot = objectMapper.readTree(indexPath.toFile());
            metadataTotalSize = indexRoot.path("metadata").path("total_size").asLong(-1L);
            JsonNode weightMap = indexRoot.path("weight_map");
            if (!weightMap.isObject()) {
                LOGGER.warn("Safetensors index {} has no weight_map; skipping shard download",
                        indexPath);
                return -1L;
            }
            shards = new java.util.LinkedHashSet<>();
            weightMap.forEach(node -> {
                if (node.isTextual() && !node.asText().isBlank()) {
                    shards.add(node.asText());
                }
            });
        } catch (IOException e) {
            throw new IOException("Could not parse safetensors index " + indexPath
                    + ": " + e.getMessage(), e);
        }
        if (shards.isEmpty()) {
            return -1L;
        }
        List<String> orderedShards = new ArrayList<>(shards);
        orderedShards.sort(String::compareTo);

        // Resolve exact per-shard sizes from the HuggingFace tree API so multi-shard progress bars
        // report real totalBytes across ALL shards before shard 1 starts downloading.
        java.util.Map<String, Long> shardSizeByName = new java.util.HashMap<>();
        try {
            List<HfTreeEntry> treeEntries = (prefetchedRootTree != null && !prefetchedRootTree.isEmpty())
                    ? prefetchedRootTree
                    : listHuggingFaceTree(origin, huggingFaceRepoId, revision, "", httpClient, hfToken);
            for (HfTreeEntry entry : treeEntries) {
                if ("file".equalsIgnoreCase(entry.type()) && entry.size() > 0L) {
                    shardSizeByName.put(entry.path(), entry.size());
                }
            }
        } catch (Exception ignored) {
            // Best-effort size discovery; fallback to index metadata.total_size below.
        }
        long knownShardTotal = 0L;
        boolean allShardSizesKnown = true;
        for (String shard : orderedShards) {
            Path destination = modelDir.resolve(shard);
            if (Files.isRegularFile(destination)) {
                long existing = safeFileSize(destination);
                if (existing > 0L) {
                    shardSizeByName.putIfAbsent(shard, existing);
                    knownShardTotal += existing;
                    continue;
                }
            }
            Long sz = shardSizeByName.get(shard);
            if (sz != null && sz > 0L) {
                knownShardTotal += sz;
            } else {
                allShardSizesKnown = false;
            }
        }
        long batchTotalBytes = allShardSizesKnown && knownShardTotal > 0L
                ? priorBytes + knownShardTotal
                : (metadataTotalSize > 0L ? priorBytes + metadataTotalSize : -1L);

        if (progressConsumer != null) {
            progressConsumer.accept("Fetching " + orderedShards.size() + " sharded weight file(s)…");
        }
        long shardBytes = 0L;
        int totalShards = orderedShards.size();
        record PendingShard(int index, String name, Path destination, long knownSize) { }
        List<PendingShard> toFetch = new ArrayList<>();
        int shardIdx = 0;
        for (String shard : orderedShards) {
            shardIdx++;
            // Shard names come from the trusted index file; reject anything that
            // is not a plain file name so ../ traversal cannot escape modelDir.
            if (shard.contains("/") || shard.contains("\\") || shard.contains("..")) {
                throw new IOException("Safetensors index names an unsafe shard path: " + shard);
            }
            Path destination = modelDir.resolve(shard);
            long knownFileSize = shardSizeByName.getOrDefault(shard, -1L);
            if (Files.isRegularFile(destination)) {
                long existing = safeFileSize(destination);
                shardBytes += existing;
                if (progressConsumer != null) progressConsumer.accept("Cached: " + shard);
                emitProgress(structuredProgress, new DownloadProgress(
                        "cached", shard, existing, existing,
                        priorBytes + shardBytes, batchTotalBytes, shardIdx, totalShards, "Cached: " + shard));
                continue;
            }
            toFetch.add(new PendingShard(shardIdx, shard, destination, knownFileSize));
        }

        if (toFetch.size() <= 1) {
            for (PendingShard item : toFetch) {
                long written = downloadSingleFile(
                        baseUrl + "/" + item.name(), item.destination(), httpClient, hfToken, progressConsumer,
                        item.knownSize(), priorBytes + shardBytes, batchTotalBytes, item.index(), totalShards,
                        structuredProgress, true, -1);
                if (written < 0L || !Files.isRegularFile(item.destination())) {
                    throw new IOException("Failed to download SafeTensors shard " + item.index()
                            + " of " + totalShards + ": " + item.name());
                }
                shardBytes += written;
            }
        } else {
            int fileWorkers = Math.min(DEFAULT_CONCURRENT_SHARDS, toFetch.size());
            final long baseBytes = priorBytes + shardBytes;
            ConcurrentShardProgressAggregator shardProgress = new ConcurrentShardProgressAggregator(
                    baseBytes, batchTotalBytes, structuredProgress);
            AtomicLong sharedShardBytes = new AtomicLong(shardBytes);
            ExecutorService shardPool = Executors.newFixedThreadPool(fileWorkers, r -> {
                Thread t = new Thread(r, "kompile-hf-shard-dl");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Future<?>> futures = new ArrayList<>(toFetch.size());
                for (PendingShard item : toFetch) {
                    futures.add(shardPool.submit(() -> {
                        Consumer<DownloadProgress> shardCallback = shardProgress.forShard(item.name());
                        long written = downloadSingleFile(
                                baseUrl + "/" + item.name(), item.destination(), httpClient, hfToken, progressConsumer,
                                item.knownSize(), 0L, batchTotalBytes,
                                item.index(), totalShards, shardCallback, true, CONCURRENT_SHARD_CONNECTIONS);
                        if (written < 0L || !Files.isRegularFile(item.destination())) {
                            throw new IOException("Failed to download SafeTensors shard " + item.index()
                                    + " of " + totalShards + ": " + item.name());
                        }
                        shardProgress.recordCompleted(item.name(), written);
                        sharedShardBytes.addAndGet(written);
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Download interrupted", ie);
                    } catch (ExecutionException ee) {
                        Throwable cause = ee.getCause();
                        if (cause instanceof IOException io) throw io;
                        throw new IOException("Failed to download SafeTensors shard: " + cause.getMessage(), cause);
                    }
                }
            } finally {
                shardPool.shutdownNow();
            }
            shardBytes = sharedShardBytes.get();
        }
        List<String> missing = new ArrayList<>();
        for (String shard : orderedShards) {
            if (!Files.isRegularFile(modelDir.resolve(shard))) {
                missing.add(shard);
            }
        }
        if (!missing.isEmpty()) {
            throw new IOException("Incomplete sharded SafeTensors download: missing "
                    + missing.size() + " of " + totalShards + " shard(s) (first missing: "
                    + missing.get(0) + ")");
        }
        return shardBytes;
    }

    /**
     * Download one URL to one destination file; returns bytes written, or {@code -1} when the
     * server says an optional candidate file does not exist.
     */
    private long downloadSingleFile(
            String fileUrl,
            Path destPath,
            HttpClient httpClient,
            String hfToken,
            Consumer<String> progressConsumer,
            long knownFileSize,
            long priorBytes,
            long batchTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<DownloadProgress> structuredProgress) throws IOException {
        return downloadSingleFile(fileUrl, destPath, httpClient, hfToken, progressConsumer,
                knownFileSize, priorBytes, batchTotalBytes, fileIndex, totalFiles,
                structuredProgress, false);
    }

    private long downloadSingleFile(
            String fileUrl,
            Path destPath,
            HttpClient httpClient,
            String hfToken,
            Consumer<String> progressConsumer,
            long knownFileSize,
            long priorBytes,
            long batchTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<DownloadProgress> structuredProgress,
            boolean required) throws IOException {
        return downloadSingleFile(fileUrl, destPath, httpClient, hfToken, progressConsumer,
                knownFileSize, priorBytes, batchTotalBytes, fileIndex, totalFiles,
                structuredProgress, required, -1);
    }

    private long downloadSingleFile(
            String fileUrl,
            Path destPath,
            HttpClient httpClient,
            String hfToken,
            Consumer<String> progressConsumer,
            long knownFileSize,
            long priorBytes,
            long batchTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<DownloadProgress> structuredProgress,
            boolean required,
            int maxConcurrencyCap) throws IOException {
        String fileName = destPath.getFileName().toString();
        final int maxAttempts = 3;
        final int configuredConcurrency = hfDownloadConcurrencyExplicit();
        final int probeConcurrency = configuredConcurrency > 0
                ? configuredConcurrency
                : (maxConcurrencyCap > 0 ? Math.min(maxConcurrencyCap, DEFAULT_HF_DOWNLOAD_CONCURRENCY) : DEFAULT_HF_DOWNLOAD_CONCURRENCY);
        final long configuredChunkBytes = hfDownloadChunkBytesExplicit();
        final long probeChunkBytes = configuredChunkBytes > 0L ? configuredChunkBytes : DEFAULT_HF_DOWNLOAD_CHUNK_BYTES;
        final long parallelMinBytes = hfParallelMinBytes();
        final boolean allowRangeProbe = probeConcurrency > 1
                && (knownFileSize <= 0L || knownFileSize >= parallelMinBytes);
        boolean disableRangeForFile = false;
        boolean rangeFallbackUsed = false;
        boolean disableXetForFile = false;
        int lastStatus = -1;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                URI initialUri = URI.create(fileUrl);
                String initialRange = (allowRangeProbe && !disableRangeForFile)
                        ? ("bytes=0-" + (probeChunkBytes - 1L))
                        : null;
                boolean allowXetHop0 = !disableXetForFile
                        && XetCasClient.isEnabled()
                        && (knownFileSize <= 0L || knownFileSize >= XetCasClient.minBytes())
                        && XetCasClient.parseResolveUri(initialUri) != null;
                ResolvedHttpResponse resolved = sendFollowingRedirects(
                        httpClient, initialUri, hfToken, initialRange, allowXetHop0);
                if (resolved.xetProbe() != null) {
                    XetCasClient.HeaderProbe xetProbe = resolved.xetProbe();
                    long xetTotal = xetProbe.totalSize() > 0L ? xetProbe.totalSize() : knownFileSize;
                    long effectiveXetTotal = batchTotalBytes > 0L
                            ? Math.max(batchTotalBytes, xetTotal > 0L ? priorBytes + xetTotal : batchTotalBytes)
                            : (totalFiles == 1 && xetTotal > 0L ? priorBytes + xetTotal : -1L);
                    if (progressConsumer != null) progressConsumer.accept("Downloading (Xet): " + fileName);
                    emitProgress(structuredProgress, new DownloadProgress(
                            "downloading", fileName, 0L, xetTotal, priorBytes, effectiveXetTotal,
                            fileIndex, totalFiles, "Downloading: " + fileName));
                    try {
                        XetCasClient.DownloadOutcome outcome = XetCasClient.shared().downloadFromHeaderProbe(
                                initialUri, xetProbe, destPath, hfToken, knownFileSize, -1L,
                                configuredConcurrency > 0 ? configuredConcurrency : maxConcurrencyCap,
                                false, null,
                                (written, total) -> emitProgress(structuredProgress, new DownloadProgress(
                                        "downloading", fileName, written, total > 0L ? total : xetTotal,
                                        priorBytes + written, effectiveXetTotal,
                                        fileIndex, totalFiles, "Downloading: " + fileName)));
                        if (outcome.usedXet()) {
                            if (progressConsumer != null) progressConsumer.accept("Downloaded: " + fileName);
                            emitProgress(structuredProgress, new DownloadProgress(
                                    "downloading", fileName, outcome.bytesWritten(),
                                    xetTotal > 0L ? xetTotal : outcome.bytesWritten(),
                                    priorBytes + outcome.bytesWritten(), effectiveXetTotal,
                                    fileIndex, totalFiles, "Downloaded: " + fileName));
                            return outcome.bytesWritten();
                        }
                    } catch (IOException xetErr) {
                        LOGGER.warn("Xet CAS download failed for {} ({}); falling back to parallel HTTP range",
                                fileName, xetErr.getMessage());
                    }
                    disableXetForFile = true;
                    attempt--;
                    continue;
                }
                if (resolved.missingRedirectLocation()) {
                    if (required) {
                        throw new IOException("Redirect without Location header downloading "
                                + fileName + " from " + fileUrl);
                    }
                    return -1L;
                }
                HttpResponse<InputStream> response = resolved.response();
                lastStatus = response != null ? response.statusCode() : -1;
                if (lastStatus == 416 && initialRange != null) {
                    closeQuietly(response.body());
                    disableRangeForFile = true;
                    resolved = sendFollowingRedirects(httpClient, initialUri, hfToken, null);
                    if (resolved.missingRedirectLocation()) {
                        if (required) {
                            throw new IOException("Redirect without Location header downloading "
                                    + fileName + " from " + fileUrl);
                        }
                        return -1L;
                    }
                    response = resolved.response();
                    lastStatus = response != null ? response.statusCode() : -1;
                }
                if (response == null || (lastStatus != 200 && lastStatus != 206)) {
                    long retryAfterMs = 0L;
                    if (response != null) {
                        retryAfterMs = parseRetryAfterMs(response.headers().firstValue("Retry-After").orElse(null));
                        closeQuietly(response.body());
                    }
                    if (isTransientHttpStatus(lastStatus) && attempt < maxAttempts) {
                        long sleepMs = retryAfterMs > 0L ? retryAfterMs : Math.min(5000L, attempt * 250L);
                        LOGGER.warn("Transient HTTP {} downloading {} (attempt {}/{}); retrying in {}ms",
                                lastStatus, fileName, attempt, maxAttempts, sleepMs);
                        Thread.sleep(sleepMs);
                        continue;
                    }
                    if (required) {
                        throw new IOException("Failed to download " + fileName + " from " + fileUrl
                                + " (HTTP " + lastStatus + ")");
                    }
                    return -1L;
                }

                ParsedContentRange cr = lastStatus == 206
                        ? parseContentRange(response.headers().firstValue("Content-Range").orElse(null))
                        : null;
                if (lastStatus == 206 && (cr == null || cr.start() != 0L)) {
                    closeQuietly(response.body());
                    if (!rangeFallbackUsed) {
                        disableRangeForFile = true;
                        rangeFallbackUsed = true;
                        attempt--;
                        continue;
                    }
                    throw new IOException("Invalid Content-Range header downloading " + fileName + " from " + fileUrl);
                }

                long contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
                long fileTotal = (cr != null && cr.totalLength() > 0L)
                        ? cr.totalLength()
                        : (contentLength > 0L ? contentLength : (knownFileSize > 0L ? knownFileSize : -1L));
                long effectiveTotalBytes = batchTotalBytes > 0L
                        ? Math.max(batchTotalBytes, fileTotal > 0L ? priorBytes + fileTotal : batchTotalBytes)
                        : (totalFiles == 1 && fileTotal > 0L ? priorBytes + fileTotal : -1L);
                boolean useParallel = lastStatus == 206
                        && cr != null
                        && cr.totalLength() > cr.end() + 1L
                        && cr.totalLength() >= parallelMinBytes;

                if (progressConsumer != null) progressConsumer.accept("Downloading: " + fileName);
                emitProgress(structuredProgress, new DownloadProgress(
                        "downloading", fileName, 0L, fileTotal, priorBytes, effectiveTotalBytes,
                        fileIndex, totalFiles, "Downloading: " + fileName));

                Files.createDirectories(destPath.getParent());
                Path partPath = destPath.resolveSibling("." + fileName + ".kompile.part");
                Path metaPath = destPath.resolveSibling("." + fileName + ".kompile.part.meta");
                long fileDownloaded;
                boolean deletePartOnError = !useParallel;
                boolean moved = false;
                try {
                    if (useParallel) {
                        int effectiveConcurrency = configuredConcurrency > 0
                                ? configuredConcurrency
                                : adaptiveHfConcurrency(cr.totalLength());
                        if (configuredConcurrency <= 0 && maxConcurrencyCap > 0) {
                            effectiveConcurrency = Math.min(effectiveConcurrency, maxConcurrencyCap);
                        }
                        long effectiveChunkBytes = configuredChunkBytes > 0L
                                ? configuredChunkBytes
                                : adaptiveHfChunkBytes(cr.totalLength());
                        String etag = response.headers().firstValue("ETag").map(String::trim).orElse("");
                        try {
                            fileDownloaded = downloadParallelRangeFile(
                                    httpClient, initialUri, resolved.finalUri(), response, cr, etag,
                                    hfToken, partPath, metaPath, effectiveConcurrency, effectiveChunkBytes,
                                    fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                    fileIndex, totalFiles, structuredProgress);
                        } catch (RangeUnsupportedException unsupported) {
                            Files.deleteIfExists(metaPath);
                            Files.deleteIfExists(partPath);
                            if (!rangeFallbackUsed) {
                                LOGGER.debug("Server rejected parallel Range request for {}; falling back to single stream",
                                        fileName);
                                disableRangeForFile = true;
                                rangeFallbackUsed = true;
                                attempt--;
                                continue;
                            }
                            throw new IOException("Range download failed for " + fileName, unsupported);
                        }
                    } else {
                        Files.deleteIfExists(metaPath);
                        long expectedLen = cr != null ? (cr.end() - cr.start() + 1L) : contentLength;
                        fileDownloaded = streamSingleResponseToFile(
                                response, partPath, expectedLen, fileName, fileTotal,
                                priorBytes, effectiveTotalBytes, fileIndex, totalFiles, structuredProgress);
                        if (cr != null && fileDownloaded != cr.totalLength()) {
                            throw new IOException("Truncated partial download for " + fileName
                                    + ": expected " + cr.totalLength() + " bytes, received " + fileDownloaded);
                        }
                    }
                    try {
                        Files.move(partPath, destPath, StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE);
                    } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                        Files.move(partPath, destPath, StandardCopyOption.REPLACE_EXISTING);
                    }
                    moved = true;
                    Files.deleteIfExists(metaPath);
                } finally {
                    if (moved) {
                        Files.deleteIfExists(partPath);
                        Files.deleteIfExists(metaPath);
                    } else if (deletePartOnError) {
                        Files.deleteIfExists(partPath);
                    }
                }
                if (progressConsumer != null) progressConsumer.accept("Downloaded: " + fileName);
                emitProgress(structuredProgress, new DownloadProgress(
                        "downloading", fileName, fileDownloaded,
                        fileTotal > 0L ? fileTotal : fileDownloaded,
                        priorBytes + fileDownloaded, effectiveTotalBytes,
                        fileIndex, totalFiles, "Downloaded: " + fileName));
                return fileDownloaded;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Download interrupted", e);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                if (required) {
                    throw new IOException("Failed to download " + fileName + " from " + fileUrl
                            + ": " + e.getMessage(), e);
                }
                LOGGER.debug("Could not download {}: {}", fileUrl, e.getMessage());
                return -1L;
            }
        }
        if (required) {
            throw new IOException("Failed to download " + fileName + " from " + fileUrl
                    + " after " + maxAttempts + " attempts (last HTTP " + lastStatus + ")");
        }
        return -1L;
    }

    private record ResolvedHttpResponse(
            URI finalUri,
            HttpResponse<InputStream> response,
            boolean missingRedirectLocation,
            XetCasClient.HeaderProbe xetProbe) {
        ResolvedHttpResponse(URI finalUri, HttpResponse<InputStream> response, boolean missingRedirectLocation) {
            this(finalUri, response, missingRedirectLocation, null);
        }
    }
    private record ParsedContentRange(long start, long end, long totalLength) { }
    private record ByteRange(long start, long end) {
        long length() { return end - start + 1L; }
    }
    private static final class RangeUnsupportedException extends IOException {
        RangeUnsupportedException(String message) { super(message); }
    }

    private static final class AttemptHandle {
        final long startedNanos;
        volatile long lastActivityNanos;
        volatile long bytesReceived;
        final AtomicReference<InputStream> streamRef = new AtomicReference<>();
        final AtomicBoolean stalled = new AtomicBoolean(false);

        AttemptHandle(long nowNanos) {
            this.startedNanos = nowNanos;
            this.lastActivityNanos = nowNanos;
        }

        void touch(long nowNanos) {
            this.lastActivityNanos = nowNanos;
        }

        void recordBytes(long nowNanos, int count) {
            this.lastActivityNanos = nowNanos;
            this.bytesReceived += count;
        }

        void abortStalled() {
            if (stalled.compareAndSet(false, true)) {
                closeQuietly(streamRef.get());
            }
        }
    }

    private static final class ChunkState {
        final int index;
        final ByteRange range;
        final long startedNanos;
        final AtomicLong maxBytesReported = new AtomicLong(0L);
        final AtomicLong committedBytes = new AtomicLong(0L);
        final AtomicBoolean completed = new AtomicBoolean(false);
        final AtomicBoolean hedged = new AtomicBoolean(false);
        final ConcurrentLinkedQueue<AttemptHandle> activeAttempts = new ConcurrentLinkedQueue<>();

        ChunkState(int index, ByteRange range, long startedNanos) {
            this.index = index;
            this.range = range;
            this.startedNanos = startedNanos;
        }

        void closeAllStreams() {
            for (AttemptHandle handle : activeAttempts) {
                closeQuietly(handle.streamRef.get());
            }
        }
    }

    private ResolvedHttpResponse sendFollowingRedirects(
            HttpClient httpClient,
            URI initialUri,
            String hfToken,
            String rangeHeader) throws IOException, InterruptedException {
        return sendFollowingRedirects(httpClient, initialUri, hfToken, rangeHeader, false);
    }

    private ResolvedHttpResponse sendFollowingRedirects(
            HttpClient httpClient,
            URI initialUri,
            String hfToken,
            String rangeHeader,
            boolean interceptXetOnHop0) throws IOException, InterruptedException {
        URI currentUri = initialUri;
        HttpResponse<InputStream> response = null;
        for (int redirect = 0; redirect <= 8; redirect++) {
            var requestBuilder = HttpRequest.newBuilder()
                    .uri(currentUri)
                    .header("User-Agent", "Kompile-ModelManager/1.0")
                    .header("Accept-Encoding", "identity")
                    .GET();
            if (rangeHeader != null && !rangeHeader.isBlank()) {
                requestBuilder.header("Range", rangeHeader);
            }
            if (hfToken != null && !hfToken.isBlank()
                    && sameAuthOrigin(initialUri, currentUri)) {
                requestBuilder.header("Authorization", "Bearer " + hfToken.trim());
            }
            response = httpClient.send(requestBuilder.build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (redirect == 0 && interceptXetOnHop0) {
                XetCasClient.HeaderProbe xetProbe = XetCasClient.inspectResponseHeaders(response);
                if (xetProbe != null && (xetProbe.totalSize() <= 0L || xetProbe.totalSize() >= XetCasClient.minBytes())) {
                    closeQuietly(response.body());
                    return new ResolvedHttpResponse(currentUri, null, false, xetProbe);
                }
            }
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

    private long streamSingleResponseToFile(
            HttpResponse<InputStream> response,
            Path tempPart,
            long expectedLength,
            String fileName,
            long fileTotal,
            long priorBytes,
            long effectiveTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<DownloadProgress> structuredProgress) throws IOException {
        long fileDownloaded = 0L;
        byte[] buffer = new byte[HF_DOWNLOAD_BUFFER_BYTES];
        long lastEmitMs = System.currentTimeMillis();
        try (var in = response.body();
             var out = Files.newOutputStream(tempPart)) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
                fileDownloaded += n;
                if (structuredProgress != null) {
                    long now = System.currentTimeMillis();
                    if (now - lastEmitMs >= HF_PROGRESS_EMIT_INTERVAL_MS) {
                        lastEmitMs = now;
                        emitProgress(structuredProgress, new DownloadProgress(
                                "downloading", fileName, fileDownloaded, fileTotal,
                                priorBytes + fileDownloaded, effectiveTotalBytes,
                                fileIndex, totalFiles, "Downloading: " + fileName));
                    }
                }
            }
        }
        if (expectedLength > 0L && fileDownloaded != expectedLength) {
            throw new IOException("Truncated download for " + fileName
                    + ": expected " + expectedLength + " bytes, received " + fileDownloaded);
        }
        return fileDownloaded;
    }

    private long downloadParallelRangeFile(
            HttpClient httpClient,
            URI initialUri,
            URI resolvedUri,
            HttpResponse<InputStream> initialResponse,
            ParsedContentRange firstRange,
            String etag,
            String hfToken,
            Path partPath,
            Path metaPath,
            int concurrency,
            long chunkBytes,
            String fileName,
            long fileTotal,
            long priorBytes,
            long effectiveTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<DownloadProgress> structuredProgress) throws IOException, InterruptedException {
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
        int totalChunks = allChunks.size();

        // Attempt crash-resume from deterministic .part + .part.meta sidecar.
        byte[] completedBits = loadResumeBitsetIfValid(
                partPath, metaPath, totalLength, firstEnd, perWorkerChunk, totalChunks, etag);
        boolean resumed = completedBits != null;
        if (completedBits == null) {
            completedBits = new byte[(totalChunks + 7) / 8];
            try (RandomAccessFile raf = new RandomAccessFile(partPath.toFile(), "rw")) {
                raf.setLength(totalLength);
            }
        }

        long alreadyCompletedBytes = 0L;
        ConcurrentLinkedQueue<Integer> pendingQueue = new ConcurrentLinkedQueue<>();
        for (int i = 0; i < totalChunks; i++) {
            if (isBitSet(completedBits, i)) {
                alreadyCompletedBytes += allChunks.get(i).length();
            } else if (i > 0) {
                pendingQueue.add(i);
            }
        }
        final boolean chunk0AlreadyDone = isBitSet(completedBits, 0);
        if (chunk0AlreadyDone) {
            closeQuietly(initialResponse.body());
        }
        if (resumed && alreadyCompletedBytes > 0L) {
            LOGGER.info("Resuming {} from {}/{} bytes ({} remaining chunk(s))",
                    fileName, alreadyCompletedBytes, totalLength,
                    pendingQueue.size() + (chunk0AlreadyDone ? 0 : 1));
        }

        final byte[] bitset = completedBits;
        final Object metaLock = new Object();
        final AtomicInteger dirtyChunks = new AtomicInteger(0);
        final AtomicLong lastMetaFlushNanos = new AtomicLong(System.nanoTime());

        AtomicLong fileDownloaded = new AtomicLong(alreadyCompletedBytes);
        AtomicLong lastEmitMs = new AtomicLong(System.currentTimeMillis());
        Object progressLock = new Object();
        Object uriRefreshLock = new Object();
        AtomicReference<URI> activeUri = new AtomicReference<>(resolvedUri);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean rangeUnsupported = new AtomicBoolean(false);
        ConcurrentHashMap<Integer, ChunkState> inFlightChunks = new ConcurrentHashMap<>();

        if (alreadyCompletedBytes > 0L && structuredProgress != null) {
            emitProgress(structuredProgress, new DownloadProgress(
                    "downloading", fileName, alreadyCompletedBytes, fileTotal,
                    priorBytes + alreadyCompletedBytes, effectiveTotalBytes,
                    fileIndex, totalFiles, "Resuming: " + fileName));
        }

        final long stallTimeoutMs = hfStallTimeoutMs();
        final long stallTimeoutNanos = stallTimeoutMs > 0L ? TimeUnit.MILLISECONDS.toNanos(stallTimeoutMs) : 0L;
        final long hedgeMinAgeMs = hfHedgeMinAgeMs();
        final long hedgeMinAgeNanos = hedgeMinAgeMs > 0L ? TimeUnit.MILLISECONDS.toNanos(hedgeMinAgeMs) : 0L;

        int pendingCount = pendingQueue.size() + (chunk0AlreadyDone ? 0 : 1);
        int bgWorkers = Math.min(Math.max(0, concurrency - 1), Math.max(0, pendingCount));
        AtomicInteger threadNum = new AtomicInteger(1);
        ExecutorService pool = bgWorkers > 0
                ? Executors.newFixedThreadPool(bgWorkers, r -> {
                    Thread t = new Thread(r, "kompile-hf-dl-" + threadNum.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                })
                : null;

        ScheduledExecutorService watchdog = stallTimeoutNanos > 0L
                ? Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "kompile-hf-watchdog");
                    t.setDaemon(true);
                    return t;
                })
                : null;
        if (watchdog != null) {
            long checkIntervalMs = Math.max(200L, Math.min(2000L, stallTimeoutMs / 4L));
            watchdog.scheduleAtFixedRate(() -> {
                long now = System.nanoTime();
                for (ChunkState state : inFlightChunks.values()) {
                    if (state.completed.get()) {
                        continue;
                    }
                    for (AttemptHandle attempt : state.activeAttempts) {
                        long idleNanos = now - attempt.lastActivityNanos;
                        long ageNanos = now - attempt.startedNanos;
                        boolean idleStalled = idleNanos >= stallTimeoutNanos;
                        boolean slowDrip = !idleStalled && ageNanos >= HF_MIN_THROUGHPUT_GRACE_NANOS
                                && (attempt.bytesReceived * 1_000_000_000L) / Math.max(1L, ageNanos)
                                        < HF_MIN_THROUGHPUT_BYTES_PER_SEC;
                        if (idleStalled || slowDrip) {
                            LOGGER.warn("Aborting {} chunk {}-{} of {} (idle={}ms, avg={} KiB/s)",
                                    idleStalled ? "stalled" : "slow-drip",
                                    state.range.start(), state.range.end(), fileName,
                                    TimeUnit.NANOSECONDS.toMillis(idleNanos),
                                    (attempt.bytesReceived * 1_000_000_000L) / Math.max(1L, ageNanos) / 1024L);
                            attempt.abortStalled();
                        }
                    }
                }
            }, checkIntervalMs, checkIntervalMs, TimeUnit.MILLISECONDS);
        }

        List<Future<?>> futures = new ArrayList<>(bgWorkers);
        Throwable failure = null;
        try (FileChannel channel = FileChannel.open(partPath, StandardOpenOption.WRITE)) {
            Runnable workerLoop = () -> {
                byte[] readBuf = new byte[HF_DOWNLOAD_BUFFER_BYTES];
                ByteBuffer directWriteBuf = ByteBuffer.allocateDirect(HF_WRITE_BATCH_BYTES);
                try {
                    while (!cancelled.get()) {
                        Integer idx = pendingQueue.poll();
                        if (idx == null) {
                            if (hedgeMinAgeNanos > 0L && tryHedgeStraggler(
                                    httpClient, initialUri, activeUri, uriRefreshLock, hfToken,
                                    inFlightChunks, channel, readBuf, directWriteBuf,
                                    fileDownloaded, lastEmitMs, progressLock,
                                    fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                    fileIndex, totalFiles, structuredProgress,
                                    cancelled, rangeUnsupported,
                                    metaPath, metaLock, bitset, dirtyChunks, lastMetaFlushNanos,
                                    totalLength, firstEnd, perWorkerChunk, totalChunks, etag,
                                    hedgeMinAgeNanos)) {
                                continue;
                            }
                            return;
                        }
                        ByteRange range = allChunks.get(idx);
                        ChunkState state = new ChunkState(idx, range, System.nanoTime());
                        inFlightChunks.put(idx, state);
                        try {
                            downloadRangeChunk(
                                    httpClient, initialUri, activeUri, uriRefreshLock, hfToken,
                                    state, channel, readBuf, directWriteBuf,
                                    fileDownloaded, lastEmitMs, progressLock,
                                    fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                    fileIndex, totalFiles, structuredProgress,
                                    cancelled, rangeUnsupported, false);
                            markChunkCompleted(
                                    state, metaPath, metaLock, bitset, dirtyChunks, lastMetaFlushNanos,
                                    totalLength, firstEnd, perWorkerChunk, totalChunks, etag,
                                    fileDownloaded, lastEmitMs, progressLock,
                                    fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                    fileIndex, totalFiles, structuredProgress);
                        } finally {
                            inFlightChunks.remove(idx, state);
                            state.closeAllStreams();
                        }
                    }
                } catch (RangeUnsupportedException unsupported) {
                    rangeUnsupported.set(true);
                    cancelled.set(true);
                    throw new RuntimeException(unsupported);
                } catch (Exception e) {
                    if (!cancelled.get()) {
                        cancelled.set(true);
                    }
                    throw new RuntimeException(e);
                }
            };

            if (pool != null) {
                for (int i = 0; i < bgWorkers; i++) {
                    futures.add(pool.submit(workerLoop));
                }
            }

            try {
                byte[] mainReadBuf = new byte[HF_DOWNLOAD_BUFFER_BYTES];
                ByteBuffer mainDirectWriteBuf = ByteBuffer.allocateDirect(HF_WRITE_BATCH_BYTES);
                if (!chunk0AlreadyDone) {
                    ByteRange chunk0 = allChunks.get(0);
                    ChunkState state0 = new ChunkState(0, chunk0, System.nanoTime());
                    inFlightChunks.put(0, state0);
                    try {
                        AttemptHandle handle0 = new AttemptHandle(System.nanoTime());
                        handle0.streamRef.set(initialResponse.body());
                        state0.activeAttempts.add(handle0);
                        try {
                            streamChunkToChannel(
                                    initialResponse.body(), state0, chunk0, 0L, handle0, channel,
                                    mainReadBuf, mainDirectWriteBuf,
                                    fileDownloaded, lastEmitMs, progressLock,
                                    fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                    fileIndex, totalFiles, structuredProgress, cancelled);
                        } catch (IOException chunk0Error) {
                            state0.activeAttempts.remove(handle0);
                            if (state0.completed.get()) {
                                // Hedge already completed chunk 0.
                            } else if (cancelled.get()) {
                                throw chunk0Error;
                            } else {
                                rollbackChunkProgressIfIdle(state0, fileDownloaded);
                                LOGGER.warn("Retrying initial chunk 0-{} of {} after transient error: {}",
                                        firstEnd, fileName, chunk0Error.getMessage());
                                downloadRangeChunk(
                                        httpClient, initialUri, activeUri, uriRefreshLock, hfToken,
                                        state0, channel, mainReadBuf, mainDirectWriteBuf,
                                        fileDownloaded, lastEmitMs, progressLock,
                                        fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                        fileIndex, totalFiles, structuredProgress,
                                        cancelled, rangeUnsupported, false);
                            }
                        } finally {
                            state0.activeAttempts.remove(handle0);
                        }
                        markChunkCompleted(
                                state0, metaPath, metaLock, bitset, dirtyChunks, lastMetaFlushNanos,
                                totalLength, firstEnd, perWorkerChunk, totalChunks, etag,
                                fileDownloaded, lastEmitMs, progressLock,
                                fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                fileIndex, totalFiles, structuredProgress);
                    } finally {
                        inFlightChunks.remove(0, state0);
                        state0.closeAllStreams();
                    }
                }
                while (!cancelled.get()) {
                    Integer idx = pendingQueue.poll();
                    if (idx == null) {
                        if (hedgeMinAgeNanos > 0L && tryHedgeStraggler(
                                httpClient, initialUri, activeUri, uriRefreshLock, hfToken,
                                inFlightChunks, channel, mainReadBuf, mainDirectWriteBuf,
                                fileDownloaded, lastEmitMs, progressLock,
                                fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                fileIndex, totalFiles, structuredProgress,
                                cancelled, rangeUnsupported,
                                metaPath, metaLock, bitset, dirtyChunks, lastMetaFlushNanos,
                                totalLength, firstEnd, perWorkerChunk, totalChunks, etag,
                                hedgeMinAgeNanos)) {
                            continue;
                        }
                        break;
                    }
                    ByteRange range = allChunks.get(idx);
                    ChunkState state = new ChunkState(idx, range, System.nanoTime());
                    inFlightChunks.put(idx, state);
                    try {
                        downloadRangeChunk(
                                httpClient, initialUri, activeUri, uriRefreshLock, hfToken,
                                state, channel, mainReadBuf, mainDirectWriteBuf,
                                fileDownloaded, lastEmitMs, progressLock,
                                fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                fileIndex, totalFiles, structuredProgress,
                                cancelled, rangeUnsupported, false);
                        markChunkCompleted(
                                state, metaPath, metaLock, bitset, dirtyChunks, lastMetaFlushNanos,
                                totalLength, firstEnd, perWorkerChunk, totalChunks, etag,
                                fileDownloaded, lastEmitMs, progressLock,
                                fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                fileIndex, totalFiles, structuredProgress);
                    } finally {
                        inFlightChunks.remove(idx, state);
                        state.closeAllStreams();
                    }
                }
            } catch (Throwable t) {
                cancelled.set(true);
                failure = t;
            } finally {
                if (watchdog != null) {
                    watchdog.shutdownNow();
                }
                if (failure != null || cancelled.get()) {
                    for (ChunkState state : inFlightChunks.values()) {
                        state.closeAllStreams();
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
                if ((failure != null || cancelled.get()) && !rangeUnsupported.get()) {
                    flushResumeMetaQuietly(
                            metaPath, metaLock, bitset, totalLength, firstEnd, perWorkerChunk, totalChunks, etag);
                }
            }
        }

        if (rangeUnsupported.get()) {
            throw new RangeUnsupportedException("Server did not honor byte range for " + fileName);
        }
        if (failure != null) {
            if (failure instanceof IOException io) throw io;
            if (failure instanceof InterruptedException ie) throw ie;
            if (failure instanceof RuntimeException re && re.getCause() instanceof IOException io) throw io;
            throw new IOException("Parallel download failed for " + fileName + ": " + failure.getMessage(), failure);
        }
        long totalWritten = fileDownloaded.get();
        if (totalWritten != totalLength) {
            throw new IOException("Truncated parallel download for " + fileName
                    + ": expected " + totalLength + " bytes, received " + totalWritten);
        }
        return totalWritten;
    }

    private boolean tryHedgeStraggler(
            HttpClient httpClient,
            URI initialUri,
            AtomicReference<URI> activeUri,
            Object uriRefreshLock,
            String hfToken,
            ConcurrentHashMap<Integer, ChunkState> inFlightChunks,
            FileChannel channel,
            byte[] readBuf,
            ByteBuffer directWriteBuf,
            AtomicLong fileDownloaded,
            AtomicLong lastEmitMs,
            Object progressLock,
            String fileName,
            long fileTotal,
            long priorBytes,
            long effectiveTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<DownloadProgress> structuredProgress,
            AtomicBoolean cancelled,
            AtomicBoolean rangeUnsupported,
            Path metaPath,
            Object metaLock,
            byte[] bitset,
            AtomicInteger dirtyChunks,
            AtomicLong lastMetaFlushNanos,
            long totalLength,
            long firstEnd,
            long perWorkerChunk,
            int totalChunks,
            String etag,
            long hedgeMinAgeNanos) throws InterruptedException {
        while (!cancelled.get()) {
            long now = System.nanoTime();
            ChunkState oldestCandidate = null;
            long earliestUnhedgedWaitNanos = Long.MAX_VALUE;
            for (ChunkState state : inFlightChunks.values()) {
                if (state.completed.get() || state.hedged.get()) {
                    continue;
                }
                long remainingBytes = state.range.length() - state.maxBytesReported.get();
                if (remainingBytes < HF_HEDGE_MIN_REMAINING_BYTES
                        && remainingBytes * 4L < state.range.length()) {
                    continue;
                }
                long ageNanos = now - state.startedNanos;
                if (ageNanos >= hedgeMinAgeNanos) {
                    if (oldestCandidate == null || state.startedNanos < oldestCandidate.startedNanos) {
                        oldestCandidate = state;
                    }
                } else {
                    long wait = hedgeMinAgeNanos - ageNanos;
                    if (wait < earliestUnhedgedWaitNanos) {
                        earliestUnhedgedWaitNanos = wait;
                    }
                }
            }
            if (oldestCandidate != null) {
                if (oldestCandidate.hedged.compareAndSet(false, true)) {
                    LOGGER.debug("Hedging slow tail chunk {}-{} of {}",
                            oldestCandidate.range.start(), oldestCandidate.range.end(), fileName);
                    try {
                        downloadRangeChunk(
                                httpClient, initialUri, activeUri, uriRefreshLock, hfToken,
                                oldestCandidate, channel, readBuf, directWriteBuf,
                                fileDownloaded, lastEmitMs, progressLock,
                                fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                fileIndex, totalFiles, structuredProgress,
                                cancelled, rangeUnsupported, true);
                        markChunkCompleted(
                                oldestCandidate, metaPath, metaLock, bitset, dirtyChunks, lastMetaFlushNanos,
                                totalLength, firstEnd, perWorkerChunk, totalChunks, etag,
                                fileDownloaded, lastEmitMs, progressLock,
                                fileName, fileTotal, priorBytes, effectiveTotalBytes,
                                fileIndex, totalFiles, structuredProgress);
                        oldestCandidate.closeAllStreams();
                    } catch (InterruptedException ie) {
                        throw ie;
                    } catch (Exception hedgeFailure) {
                        if (!oldestCandidate.completed.get()) {
                            oldestCandidate.hedged.set(false);
                        }
                    }
                    return true;
                }
                continue;
            }
            if (earliestUnhedgedWaitNanos == Long.MAX_VALUE) {
                return false;
            }
            long sleepMs = Math.max(25L, Math.min(250L, TimeUnit.NANOSECONDS.toMillis(earliestUnhedgedWaitNanos) + 1L));
            Thread.sleep(sleepMs);
        }
        return false;
    }

    private void downloadRangeChunk(
            HttpClient httpClient,
            URI initialUri,
            AtomicReference<URI> activeUri,
            Object uriRefreshLock,
            String hfToken,
            ChunkState chunkState,
            FileChannel channel,
            byte[] readBuf,
            ByteBuffer directWriteBuf,
            AtomicLong fileDownloaded,
            AtomicLong lastEmitMs,
            Object progressLock,
            String fileName,
            long fileTotal,
            long priorBytes,
            long effectiveTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<DownloadProgress> structuredProgress,
            AtomicBoolean cancelled,
            AtomicBoolean rangeUnsupported,
            boolean isHedge) throws IOException, InterruptedException {
        ByteRange fullRange = chunkState.range;
        long prefixCommitted = isHedge
                ? Math.max(0L, Math.min(chunkState.committedBytes.get(), fullRange.length()))
                : 0L;
        ByteRange range = (prefixCommitted > 0L && prefixCommitted < fullRange.length())
                ? new ByteRange(fullRange.start() + prefixCommitted, fullRange.end())
                : fullRange;
        long baseOffsetInChunk = range.start() - fullRange.start();
        final int maxChunkAttempts = isHedge ? 2 : 5;
        final String rangeHeader = "bytes=" + range.start() + "-" + range.end();
        IOException lastError = null;
        for (int attempt = 1; attempt <= maxChunkAttempts; attempt++) {
            if (chunkState.completed.get()) {
                return;
            }
            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Download cancelled");
            }
            AttemptHandle attemptHandle = new AttemptHandle(System.nanoTime());
            chunkState.activeAttempts.add(attemptHandle);
            HttpResponse<InputStream> response = null;
            try {
                URI target = activeUri.get();
                var reqBuilder = HttpRequest.newBuilder()
                        .uri(target)
                        .header("User-Agent", "Kompile-ModelManager/1.0")
                        .header("Accept-Encoding", "identity")
                        .header("Range", rangeHeader)
                        .GET();
                if (hfToken != null && !hfToken.isBlank() && sameAuthOrigin(initialUri, target)) {
                    reqBuilder.header("Authorization", "Bearer " + hfToken.trim());
                }
                response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
                attemptHandle.touch(System.nanoTime());
                int status = response.statusCode();

                // Signed CDN URLs can expire or redirect mid-download: coordinate refresh via initialUri.
                if ((status == 301 || status == 302 || status == 303 || status == 307 || status == 308
                        || status == 401 || status == 403 || status == 410)
                        && !target.equals(initialUri)) {
                    closeQuietly(response.body());
                    URI currentActive = activeUri.get();
                    if (!currentActive.equals(target)) {
                        // Another worker already refreshed the signed URI; retry with it directly.
                        response = null;
                        attempt--;
                        continue;
                    }
                    synchronized (uriRefreshLock) {
                        if (activeUri.get().equals(target)) {
                            ResolvedHttpResponse refreshed = sendFollowingRedirects(
                                    httpClient, initialUri, hfToken, rangeHeader);
                            if (refreshed.missingRedirectLocation() || refreshed.response() == null) {
                                throw new IOException("Failed to refresh signed URL for " + fileName);
                            }
                            activeUri.set(refreshed.finalUri());
                            response = refreshed.response();
                            status = response.statusCode();
                        } else {
                            response = null;
                            attempt--;
                            continue;
                        }
                    }
                    attemptHandle.touch(System.nanoTime());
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
                        LOGGER.warn("Transient HTTP {} downloading chunk {}-{} of {} (attempt {}/{}); retrying in {}ms",
                                status, range.start(), range.end(), fileName, attempt, maxChunkAttempts, sleepMs);
                        Thread.sleep(sleepMs);
                        continue;
                    }
                    throw new IOException("HTTP " + status + " downloading chunk "
                            + range.start() + "-" + range.end() + " of " + fileName);
                }

                InputStream body = response.body();
                attemptHandle.streamRef.set(body);
                if (chunkState.completed.get()) {
                    closeQuietly(body);
                    return;
                }
                streamChunkToChannel(
                        body, chunkState, range, baseOffsetInChunk, attemptHandle, channel,
                        readBuf, directWriteBuf,
                        fileDownloaded, lastEmitMs, progressLock,
                        fileName, fileTotal, priorBytes, effectiveTotalBytes,
                        fileIndex, totalFiles, structuredProgress, cancelled);
                return;
            } catch (RangeUnsupportedException unsupported) {
                throw unsupported;
            } catch (InterruptedException ie) {
                throw ie;
            } catch (IOException io) {
                if (chunkState.completed.get()) {
                    return;
                }
                lastError = io;
                if (cancelled.get() || attempt >= maxChunkAttempts) {
                    throw io;
                }
                chunkState.activeAttempts.remove(attemptHandle);
                rollbackChunkProgressIfIdle(chunkState, fileDownloaded);
                long sleepMs = attemptHandle.stalled.get()
                        ? 100L
                        : Math.min(5000L, 250L << Math.min(4, attempt - 1));
                LOGGER.warn("Retrying chunk {}-{} of {} after {} (attempt {}/{}): {}",
                        range.start(), range.end(), fileName,
                        attemptHandle.stalled.get() ? "stall timeout" : "I/O error",
                        attempt, maxChunkAttempts, io.getMessage());
                Thread.sleep(sleepMs);
            } finally {
                chunkState.activeAttempts.remove(attemptHandle);
            }
        }
        throw lastError != null ? lastError
                : new IOException("Failed to download chunk " + range.start() + "-" + range.end() + " of " + fileName);
    }

    private void streamChunkToChannel(
            InputStream body,
            ChunkState chunkState,
            ByteRange range,
            long baseOffsetInChunk,
            AttemptHandle attemptHandle,
            FileChannel channel,
            byte[] readBuf,
            ByteBuffer directWriteBuf,
            AtomicLong fileDownloaded,
            AtomicLong lastEmitMs,
            Object progressLock,
            String fileName,
            long fileTotal,
            long priorBytes,
            long effectiveTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<DownloadProgress> structuredProgress,
            AtomicBoolean cancelled) throws IOException {
        long chunkWritten = 0L;
        long expectedLen = range.length();
        long batchStartOffset = range.start();
        long lastFlushNanos = System.nanoTime();
        directWriteBuf.clear();
        try (InputStream in = body) {
            while (true) {
                if (chunkState.completed.get()) {
                    return;
                }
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
                attemptHandle.recordBytes(nowNanos, n);
                directWriteBuf.put(readBuf, 0, n);
                int batchFill = directWriteBuf.position();
                long attemptTotal = chunkWritten + batchFill;
                if (attemptTotal > expectedLen) {
                    throw new IOException("Chunk overflow for " + fileName
                            + " range " + range.start() + "-" + range.end());
                }
                boolean shouldFlush = !directWriteBuf.hasRemaining()
                        || attemptTotal == expectedLen
                        || (nowNanos - lastFlushNanos) >= HF_WRITE_BATCH_MAX_AGE_NANOS;
                if (shouldFlush) {
                    if (chunkState.completed.get()) {
                        return;
                    }
                    directWriteBuf.flip();
                    writeFullyDirectAt(channel, directWriteBuf, batchStartOffset);
                    directWriteBuf.clear();
                    chunkWritten += batchFill;
                    batchStartOffset += batchFill;
                    lastFlushNanos = nowNanos;
                    if (baseOffsetInChunk == 0L) {
                        chunkState.committedBytes.accumulateAndGet(chunkWritten, Math::max);
                    }
                    advanceChunkProgress(
                            chunkState, baseOffsetInChunk + chunkWritten, fileDownloaded, lastEmitMs, progressLock,
                            fileName, fileTotal, priorBytes, effectiveTotalBytes,
                            fileIndex, totalFiles, structuredProgress);
                }
            }
            if (chunkState.completed.get()) {
                return;
            }
            int remainingFill = directWriteBuf.position();
            if (remainingFill > 0) {
                directWriteBuf.flip();
                writeFullyDirectAt(channel, directWriteBuf, batchStartOffset);
                directWriteBuf.clear();
                chunkWritten += remainingFill;
                if (baseOffsetInChunk == 0L) {
                    chunkState.committedBytes.accumulateAndGet(chunkWritten, Math::max);
                }
                advanceChunkProgress(
                        chunkState, baseOffsetInChunk + chunkWritten, fileDownloaded, lastEmitMs, progressLock,
                        fileName, fileTotal, priorBytes, effectiveTotalBytes,
                        fileIndex, totalFiles, structuredProgress);
            }
            if (chunkWritten != expectedLen) {
                throw new IOException("Truncated chunk " + range.start() + "-" + range.end()
                        + " for " + fileName + ": expected " + expectedLen + " bytes, received " + chunkWritten);
            }
        }
    }

    private static void writeFullyDirectAt(FileChannel channel, ByteBuffer bb, long position) throws IOException {
        long pos = position;
        while (bb.hasRemaining()) {
            pos += channel.write(bb, pos);
        }
    }

    private void advanceChunkProgress(
            ChunkState chunkState,
            long attemptBytes,
            AtomicLong fileDownloaded,
            AtomicLong lastEmitMs,
            Object progressLock,
            String fileName,
            long fileTotal,
            long priorBytes,
            long effectiveTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<DownloadProgress> structuredProgress) {
        long prev = chunkState.maxBytesReported.get();
        while (attemptBytes > prev) {
            if (chunkState.maxBytesReported.compareAndSet(prev, attemptBytes)) {
                long delta = attemptBytes - prev;
                long totalFileBytes = fileDownloaded.addAndGet(delta);
                if (structuredProgress != null) {
                    long now = System.currentTimeMillis();
                    long prevEmit = lastEmitMs.get();
                    if (now - prevEmit >= HF_PROGRESS_EMIT_INTERVAL_MS && lastEmitMs.compareAndSet(prevEmit, now)) {
                        synchronized (progressLock) {
                            emitProgress(structuredProgress, new DownloadProgress(
                                    "downloading", fileName, totalFileBytes, fileTotal,
                                    priorBytes + totalFileBytes, effectiveTotalBytes,
                                    fileIndex, totalFiles, "Downloading: " + fileName));
                        }
                    }
                }
                return;
            }
            prev = chunkState.maxBytesReported.get();
        }
    }

    private static void rollbackChunkProgressIfIdle(ChunkState chunkState, AtomicLong fileDownloaded) {
        if (!chunkState.completed.get() && chunkState.activeAttempts.isEmpty()) {
            long rolled = chunkState.maxBytesReported.getAndSet(0L);
            if (rolled > 0L) {
                fileDownloaded.addAndGet(-rolled);
            }
        }
    }

    private void markChunkCompleted(
            ChunkState chunkState,
            Path metaPath,
            Object metaLock,
            byte[] bitset,
            AtomicInteger dirtyChunks,
            AtomicLong lastMetaFlushNanos,
            long totalLength,
            long firstEnd,
            long perWorkerChunk,
            int totalChunks,
            String etag,
            AtomicLong fileDownloaded,
            AtomicLong lastEmitMs,
            Object progressLock,
            String fileName,
            long fileTotal,
            long priorBytes,
            long effectiveTotalBytes,
            int fileIndex,
            int totalFiles,
            Consumer<DownloadProgress> structuredProgress) {
        if (!chunkState.completed.compareAndSet(false, true)) {
            return;
        }
        advanceChunkProgress(
                chunkState, chunkState.range.length(), fileDownloaded, lastEmitMs, progressLock,
                fileName, fileTotal, priorBytes, effectiveTotalBytes,
                fileIndex, totalFiles, structuredProgress);
        boolean shouldFlush;
        synchronized (metaLock) {
            setBit(bitset, chunkState.index);
            int dirty = dirtyChunks.incrementAndGet();
            long now = System.nanoTime();
            shouldFlush = dirty >= HF_META_FLUSH_CHUNK_STRIDE
                    || (now - lastMetaFlushNanos.get()) >= HF_META_FLUSH_INTERVAL_NANOS;
            if (shouldFlush) {
                dirtyChunks.set(0);
                lastMetaFlushNanos.set(now);
            }
        }
        if (shouldFlush) {
            flushResumeMetaQuietly(
                    metaPath, metaLock, bitset, totalLength, firstEnd, perWorkerChunk, totalChunks, etag);
        }
    }

    private static boolean isBitSet(byte[] bitset, int index) {
        return (bitset[index >>> 3] & (1 << (index & 7))) != 0;
    }

    private static void setBit(byte[] bitset, int index) {
        bitset[index >>> 3] |= (byte) (1 << (index & 7));
    }

    private static byte[] loadResumeBitsetIfValid(
            Path partPath,
            Path metaPath,
            long totalLength,
            long firstEnd,
            long perWorkerChunk,
            int totalChunks,
            String etag) {
        if (!Files.isRegularFile(partPath) || !Files.isRegularFile(metaPath)) {
            return null;
        }
        if (safeFileSize(partPath) != totalLength) {
            return null;
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(metaPath)) {
            props.load(in);
        } catch (IOException ignored) {
            return null;
        }
        if (!"1".equals(props.getProperty("version"))) {
            return null;
        }
        try {
            if (Long.parseLong(props.getProperty("totalLength", "-1")) != totalLength
                    || Long.parseLong(props.getProperty("firstEnd", "-1")) != firstEnd
                    || Long.parseLong(props.getProperty("chunkBytes", "-1")) != perWorkerChunk
                    || Integer.parseInt(props.getProperty("totalChunks", "-1")) != totalChunks) {
                return null;
            }
        } catch (NumberFormatException ignored) {
            return null;
        }
        String savedEtag = props.getProperty("etag", "");
        if (!etag.isEmpty() && !savedEtag.isEmpty() && !etag.equals(savedEtag)) {
            return null;
        }
        String hex = props.getProperty("completed", "");
        int expectedBytes = (totalChunks + 7) / 8;
        if (hex.length() != expectedBytes * 2) {
            return null;
        }
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static void flushResumeMetaQuietly(
            Path metaPath,
            Object metaLock,
            byte[] bitset,
            long totalLength,
            long firstEnd,
            long perWorkerChunk,
            int totalChunks,
            String etag) {
        String hex;
        synchronized (metaLock) {
            hex = HexFormat.of().formatHex(bitset);
        }
        Properties props = new Properties();
        props.setProperty("version", "1");
        props.setProperty("totalLength", Long.toString(totalLength));
        props.setProperty("firstEnd", Long.toString(firstEnd));
        props.setProperty("chunkBytes", Long.toString(perWorkerChunk));
        props.setProperty("totalChunks", Integer.toString(totalChunks));
        props.setProperty("etag", etag == null ? "" : etag);
        props.setProperty("completed", hex);
        Path tmp = metaPath.resolveSibling(metaPath.getFileName() + ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(tmp)) {
                props.store(out, null);
            }
            try {
                Files.move(tmp, metaPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(tmp, metaPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored2) {
                // Best-effort cleanup.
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

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // Best-effort close.
            }
        }
    }

    private static int hfDownloadConcurrencyExplicit() {
        String raw = System.getProperty("kompile.hf.download.concurrency");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_HF_DOWNLOAD_CONCURRENCY");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                int parsed = Integer.parseInt(raw.trim());
                return Math.max(1, Math.min(MAX_HF_DOWNLOAD_CONCURRENCY, parsed));
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return -1;
    }

    private static int adaptiveHfConcurrency(long totalLength) {
        return totalLength >= HUGE_FILE_CONCURRENCY_THRESHOLD_BYTES
                ? HUGE_FILE_HF_DOWNLOAD_CONCURRENCY
                : DEFAULT_HF_DOWNLOAD_CONCURRENCY;
    }

    private static long hfDownloadChunkBytesExplicit() {
        String raw = System.getProperty("kompile.hf.download.chunkBytes");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_HF_DOWNLOAD_CHUNK_BYTES");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                return Math.max(4096L, Math.min(MAX_HF_DOWNLOAD_CHUNK_BYTES, parsed));
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return -1L;
    }

    private static long adaptiveHfChunkBytes(long totalLength) {
        if (totalLength >= LARGE_FILE_CHUNK_THRESHOLD_BYTES) {
            return LARGE_HF_DOWNLOAD_CHUNK_BYTES;
        }
        if (totalLength >= MEDIUM_FILE_CHUNK_THRESHOLD_BYTES) {
            return MEDIUM_HF_DOWNLOAD_CHUNK_BYTES;
        }
        return DEFAULT_HF_DOWNLOAD_CHUNK_BYTES;
    }

    private static long hfStallTimeoutMs() {
        String raw = System.getProperty("kompile.hf.download.stallTimeoutMs");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_HF_DOWNLOAD_STALL_TIMEOUT_MS");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                return Math.max(0L, Long.parseLong(raw.trim()));
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return DEFAULT_HF_STALL_TIMEOUT_MS;
    }

    private static long hfHedgeMinAgeMs() {
        String raw = System.getProperty("kompile.hf.download.hedgeMinAgeMs");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_HF_DOWNLOAD_HEDGE_MIN_AGE_MS");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                return Math.max(0L, Long.parseLong(raw.trim()));
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return DEFAULT_HF_HEDGE_MIN_AGE_MS;
    }

    private static long hfParallelMinBytes() {
        String raw = System.getProperty("kompile.hf.download.parallelMinBytes");
        if (raw == null || raw.isBlank()) {
            raw = System.getenv("KOMPILE_HF_DOWNLOAD_PARALLEL_MIN_BYTES");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                return Math.max(4096L, parsed);
            } catch (NumberFormatException ignored) {
                // Fall back to default.
            }
        }
        return DEFAULT_HF_PARALLEL_MIN_BYTES;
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

    private static void emitProgress(Consumer<DownloadProgress> consumer, DownloadProgress progress) {
        if (consumer != null && progress != null) {
            consumer.accept(progress);
        }
    }

    private static long safeFileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0L;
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
        String lower = currentHost.toLowerCase(java.util.Locale.ROOT);
        return lower.equals("huggingface.co") || lower.equals("hf.co");
    }

    /**
     * Get the directory path for a HuggingFace model.
     * This is where downloaded model files will be stored.
     *
     * @param huggingFaceRepoId The HuggingFace repository ID (e.g., "BAAI/bge-base-en-v1.5")
     * @return Path to the model directory
     */
    public Path getPipelineModelDirectory(String huggingFaceRepoId) {
        String safeName = huggingFaceRepoId.replace("/", "_").replace("\\", "_");
        return baseCachePath.resolve("pipelines").resolve(safeName);
    }

    /**
     * Thread-safe progress aggregator for concurrent multi-shard downloads: tracks the high-water
     * byte count of each shard independently and reports the monotonically non-decreasing sum
     * across all active and completed shards so concurrent workers never overwrite each other's
     * progress backwards.
     */
    static final class ConcurrentShardProgressAggregator {
        private final long baseBytes;
        private final long batchTotalBytes;
        private final Consumer<DownloadProgress> delegate;
        private final ConcurrentHashMap<String, Long> perShardBytes = new ConcurrentHashMap<>();
        private final AtomicLong highWaterBytes;

        ConcurrentShardProgressAggregator(
                long baseBytes, long batchTotalBytes, Consumer<DownloadProgress> delegate) {
            this.baseBytes = Math.max(0L, baseBytes);
            this.batchTotalBytes = batchTotalBytes;
            this.delegate = delegate;
            this.highWaterBytes = new AtomicLong(this.baseBytes);
        }

        Consumer<DownloadProgress> forShard(String shardName) {
            if (delegate == null) {
                return null;
            }
            return progress -> {
                if (progress == null) {
                    return;
                }
                String key = (progress.fileName() != null && !progress.fileName().isBlank())
                        ? progress.fileName() : shardName;
                long fileBytes = Math.max(0L, progress.fileBytesDownloaded());
                if (key != null && !key.isBlank()) {
                    perShardBytes.merge(key, fileBytes, Math::max);
                }
                long aggregate = currentAggregateBytes();
                long reported = highWaterBytes.accumulateAndGet(aggregate, Math::max);
                long effectiveTotal = batchTotalBytes > 0L
                        ? Math.max(batchTotalBytes, reported)
                        : progress.totalBytes();
                emitProgress(delegate, new DownloadProgress(
                        progress.phase(),
                        progress.fileName(),
                        progress.fileBytesDownloaded(),
                        progress.fileTotalBytes(),
                        reported,
                        effectiveTotal,
                        progress.fileIndex(),
                        progress.totalFiles(),
                        progress.message()));
            };
        }

        void recordCompleted(String shardName, long bytesWritten) {
            if (shardName != null && !shardName.isBlank() && bytesWritten > 0L) {
                perShardBytes.merge(shardName, bytesWritten, Math::max);
                highWaterBytes.accumulateAndGet(currentAggregateBytes(), Math::max);
            }
        }

        private long currentAggregateBytes() {
            long sum = baseBytes;
            for (Long v : perShardBytes.values()) {
                if (v != null && v > 0L) {
                    sum += v;
                }
            }
            return sum;
        }
    }

    /**
     * Check if a pipeline model is cached locally.
     *
     * @param huggingFaceRepoId The HuggingFace repository ID
     * @return true if the model directory exists and contains runnable/convertible weights
     */
    public boolean isPipelineModelCached(String huggingFaceRepoId) {
        Path modelDir = getPipelineModelDirectory(huggingFaceRepoId);
        if (isPipelineModelDirectoryPopulated(modelDir)) {
            return true;
        }
        // Reuse DL4J's flat ~/.cache/dl4j-llm-models/<org>-<repo>-<sha>-* cache via zero-copy
        // symlinks so already-downloaded safetensors/GGUF models are never re-downloaded.
        if (Dl4jFlatCacheSupport.tryMaterializeSymlinkDirectory(
                huggingFaceRepoId, Dl4jFlatCacheSupport.defaultCacheDir(), modelDir)) {
            return isPipelineModelDirectoryPopulated(modelDir);
        }
        return false;
    }

    private boolean isPipelineModelDirectoryPopulated(Path modelDir) {
        if (!Files.exists(modelDir) || !Files.isDirectory(modelDir)) {
            return false;
        }

        boolean hasSelfContained = false;
        boolean hasOtherWeights = false;
        boolean safetensorsIndexPresent = Files.isRegularFile(modelDir.resolve("model.safetensors.index.json"));
        boolean safetensorsComplete = !safetensorsIndexPresent || hasCompleteSafetensorsShards(modelDir);
        boolean hasMetadata = Files.isRegularFile(modelDir.resolve("config.json"))
                || Files.isRegularFile(modelDir.resolve("tokenizer.json"))
                || Files.isRegularFile(modelDir.resolve("vocab.txt"));
        try (var modelFiles = Files.walk(modelDir, 2)) {
            for (Path p : (Iterable<Path>) modelFiles.filter(Files::isRegularFile)::iterator) {
                String name = p.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                if (name.endsWith(".part")) {
                    continue;
                }
                if (name.endsWith(".sdz")) {
                    hasSelfContained = true;
                    break;
                }
                if (name.endsWith(".gguf")) {
                    if (!isAuxiliaryGgufSidecar(name) && hasCompleteSplitGguf(p)) {
                        hasSelfContained = true;
                        break;
                    }
                    continue;
                }
                if (name.endsWith(".safetensors")) {
                    if (safetensorsComplete) {
                        hasOtherWeights = true;
                    }
                } else if (name.endsWith(".onnx") || name.endsWith(".bin")) {
                    hasOtherWeights = true;
                }
            }
        } catch (IOException e) {
            return false;
        }
        return hasSelfContained || (hasOtherWeights && hasMetadata);
    }

    /**
     * Get a cached pipeline model bundle without downloading.
     *
     * @param huggingFaceRepoId The HuggingFace repository ID
     * @return PipelineModelBundle if cached, null otherwise
     */
    public PipelineModelBundle getCachedPipelineModel(String huggingFaceRepoId) {
        Path modelDir = getPipelineModelDirectory(huggingFaceRepoId);
        if (!isPipelineModelCached(huggingFaceRepoId)) {
            return null;
        }

        // Detect format from files present
        String format = detectCachedModelFormat(modelDir);

        Map<String, Object> metadata = loadModelMetadata(modelDir);

        return new PipelineModelBundle(
                huggingFaceRepoId,
                huggingFaceRepoId,
                modelDir,
                metadata,
                format
        );
    }

    /**
     * Detect the model format from cached files.
     */
    private String detectCachedModelFormat(Path modelDir) {
        try (var dirFiles = Files.list(modelDir)) {
            for (Path p : (Iterable<Path>) dirFiles::iterator) {
                String name = p.getFileName().toString().toLowerCase();
                if (name.endsWith(".safetensors")) return "SAFETENSORS";
                if (name.endsWith(".gguf")) return "GGUF";
                if (name.endsWith(".onnx")) return "ONNX";
                if (name.endsWith(".sdz")) return "SAMEDIFF";
                if (name.endsWith(".bin")) return "PYTORCH";
            }
        } catch (IOException e) {
            LOGGER.debug("Error detecting model format: {}", e.getMessage());
        }
        return "UNKNOWN";
    }

    /**
     * Load model metadata from config.json if present.
     */
    private Map<String, Object> loadModelMetadata(Path modelDir) {
        Map<String, Object> metadata = new HashMap<>();
        Path configPath = modelDir.resolve("config.json");
        if (Files.exists(configPath)) {
            try {
                JsonNode config = objectMapper.readTree(configPath.toFile());

                if (config.has("model_type")) {
                    metadata.put("model_type", config.get("model_type").asText());
                }
                if (config.has("architectures") && config.get("architectures").isArray()) {
                    metadata.put("architecture", config.get("architectures").get(0).asText());
                }
                if (config.has("hidden_size")) {
                    metadata.put("hidden_size", config.get("hidden_size").asInt());
                }
                if (config.has("num_hidden_layers")) {
                    metadata.put("num_layers", config.get("num_hidden_layers").asInt());
                }
                if (config.has("max_position_embeddings")) {
                    metadata.put("max_sequence_length", config.get("max_position_embeddings").asInt());
                }

                // Check if sharded
                Path indexPath = modelDir.resolve("model.safetensors.index.json");
                if (Files.exists(indexPath)) {
                    metadata.put("sharded", true);
                }
            } catch (IOException e) {
                LOGGER.debug("Error reading config.json: {}", e.getMessage());
            }
        }
        return metadata;
    }

    /**
     * List all cached pipeline models.
     *
     * @return List of model IDs that are cached
     */
    public List<String> listCachedPipelineModels() {
        List<String> models = new ArrayList<>();
        Path pipelinesDir = baseCachePath.resolve("pipelines");
        if (!Files.exists(pipelinesDir)) {
            return models;
        }

        try (Stream<Path> stream = Files.list(pipelinesDir)) {
            stream.filter(Files::isDirectory)
                  .filter(p -> isPipelineModelCached(p.getFileName().toString().replace("_", "/")))
                  .forEach(p -> models.add(p.getFileName().toString().replace("_", "/")));
        } catch (IOException e) {
            LOGGER.warn("Error listing cached pipeline models: {}", e.getMessage());
        }

        return models;
    }

    /**
     * Delete a cached pipeline model.
     *
     * @param huggingFaceRepoId The HuggingFace repository ID
     * @return true if deleted, false if not found
     */
    public boolean deleteCachedPipelineModel(String huggingFaceRepoId) {
        Path modelDir = getPipelineModelDirectory(huggingFaceRepoId);
        if (!Files.exists(modelDir)) {
            return false;
        }

        try (var walkStream = Files.walk(modelDir)) {
            walkStream
                 .sorted(Comparator.reverseOrder())
                 .forEach(path -> {
                     try {
                         Files.delete(path);
                     } catch (IOException e) {
                         LOGGER.warn("Failed to delete: {}", path);
                     }
                 });
            return true;
        } catch (IOException e) {
            LOGGER.error("Error deleting cached model {}: {}", huggingFaceRepoId, e.getMessage());
            return false;
        }
    }

    // ==================== SDK Support ====================

    /**
     * Downloads an SDX SDK artifact for a specific platform classifier.
     * Downloaded to ~/.kompile/models/sdx-sdk/{sdkId}/{version}/{platform}/{variant}/
     *
     * @param sdkDescriptor The SDK descriptor
     * @param platformClassifier The platform classifier (e.g., "ios-arm64", "android-arm64-nnapi")
     * @return Path to the downloaded artifact
     * @throws IOException if download fails
     */
    public Path downloadSdk(SdkDescriptor sdkDescriptor, String platformClassifier) throws IOException {
        if ("sdx-runtime".equals(sdkDescriptor.getSdkId()) && sdkDescriptor.getPlatformArtifacts().isEmpty()) {
            SdxSdkManifest manifest = loadSdxManifest(sdkDescriptor.getVersion(), sdkDescriptor.getBaseDownloadUrl());
            return downloadManifestArtifact(sdkDescriptor.getSdkId(), manifest,
                    manifest.selectClassifier("runtime", "platform-sdk", platformClassifier),
                    releaseBaseUrl(sdkDescriptor.getVersion(), sdkDescriptor.getBaseDownloadUrl()));
        }
        SdkDescriptor.PlatformArtifact artifact = sdkDescriptor.getArtifact(platformClassifier);
        if (artifact == null) {
            throw new IOException("No SDK artifact found for platform: " + platformClassifier +
                    ". Available platforms: " + sdkDescriptor.getPlatformArtifacts().keySet());
        }

        requireSafeCacheSegment(sdkDescriptor.getSdkId(), "sdkId");
        requireSafeCacheSegment(sdkDescriptor.getVersion(), "version");
        requireSafeCacheSegment(platformClassifier, "platformClassifier");
        Path sdkDir = baseCachePath.resolve("sdx-sdk")
                .resolve(sdkDescriptor.getSdkId())
                .resolve(sdkDescriptor.getVersion())
                .resolve(platformClassifier);
        Path artifactPath = sdkDir.resolve(artifact.getArtifactFileName());

        if (Files.exists(artifactPath)) {
            LOGGER.info("SDK artifact already cached: {}", artifactPath);
            return artifactPath;
        }

        Files.createDirectories(sdkDir);
        LOGGER.info("Downloading SDK artifact {} from {}", artifact.getArtifactFileName(), artifact.getDownloadUrl());

        Path tempPath = Files.createTempFile(sdkDir, "sdk-download-", ".tmp");
        try {
            String sdkUrl = artifact.getDownloadUrl();
            if (sdkUrl != null && (sdkUrl.startsWith("http://") || sdkUrl.startsWith("https://"))) {
                downloadSingleFile(sdkUrl, tempPath, HF_DOWNLOAD_HTTP_CLIENT, null, null,
                        -1L, 0L, -1L, 1, 1, null, true);
            } else {
                URL url = new URL(sdkUrl);
                try (InputStream in = url.openStream();
                     ReadableByteChannel rbc = Channels.newChannel(in);
                     FileOutputStream fos = new FileOutputStream(tempPath.toFile())) {
                    fos.getChannel().transferFrom(rbc, 0, Long.MAX_VALUE);
                }
            }

            if (artifact.getChecksum() != null && !artifact.getChecksum().isEmpty()) {
                String actualChecksum = calculateSha256(tempPath);
                String expectedChecksum = artifact.getChecksum().startsWith("sha256:")
                        ? artifact.getChecksum().substring(7) : artifact.getChecksum();
                if (!expectedChecksum.equalsIgnoreCase(actualChecksum)) {
                    Files.deleteIfExists(tempPath);
                    throw new IOException("Checksum mismatch for SDK artifact " + artifact.getArtifactFileName() +
                            ". Expected " + expectedChecksum + ", got " + actualChecksum);
                }
                LOGGER.info("Checksum verified for SDK artifact {}", artifact.getArtifactFileName());
            }

            Files.move(tempPath, artifactPath, StandardCopyOption.REPLACE_EXISTING);
            LOGGER.info("SDK artifact downloaded to: {}", artifactPath);
        } finally {
            Files.deleteIfExists(tempPath);
        }

        return artifactPath;
    }

    /**
     * Resolves and downloads one canonical SDX SDK artifact from the release manifest.
     * The manifest, not the consumer, owns the artifact filename.
     */
    public record ResolvedSdxSdkArtifact(Path path, SdxSdkManifest.Artifact artifact) {}

    public Path downloadSdxSdk(String version, String component, String packageRole,
                               String platform, String variant, String baseUrl) throws IOException {
        return resolveAndDownloadSdxSdk(version, component, packageRole, platform, variant, baseUrl).path();
    }

    /** Resolves the exact manifest entry and returns it with the verified cached artifact. */
    public ResolvedSdxSdkArtifact resolveAndDownloadSdxSdk(String version, String component, String packageRole,
                                                           String platform, String variant, String baseUrl)
            throws IOException {
        if (version == null) version = SdkConstants.DEFAULT_SDX_SDK_VERSION;
        if (baseUrl == null) baseUrl = SdkConstants.resolveBaseUrl();
        String versionUrl = releaseBaseUrl(version, baseUrl);
        SdxSdkManifest manifest = loadSdxManifest(version, versionUrl);
        if (variant == null || variant.isBlank()) {
            variant = SdxSdkManifest.defaultVariant(manifest, component, packageRole, platform);
        }
        SdxSdkManifest.Artifact artifact = manifest.select(component, packageRole, platform, variant);
        Path path = downloadManifestArtifact(manifestSdkId(artifact.component()), manifest, artifact, versionUrl);
        return new ResolvedSdxSdkArtifact(path, artifact);
    }

    public SdxSdkManifest loadSdxManifest(String version, String baseUrl) throws IOException {
        requireSafeCacheSegment(version, "version");
        String versionUrl = releaseBaseUrl(version, baseUrl == null ? SdkConstants.resolveBaseUrl() : baseUrl);
        Path manifestDir = getSdxManifestCachePath(version, versionUrl).getParent();
        Path manifestPath = manifestDir.resolve(SdxSdkManifest.FILE_NAME);
        Path checksumPath = manifestDir.resolve(SDX_MANIFEST_CHECKSUM_NAME);
        boolean hasManifest = Files.exists(manifestPath);
        boolean hasChecksum = Files.exists(checksumPath);
        if (hasManifest != hasChecksum) {
            throw new IOException("Incomplete cached SDX manifest at " + manifestDir
                    + ": both manifest and checksum sidecar are required");
        }
        if (!hasManifest) {
            Files.createDirectories(manifestDir);
            Path tempManifest = Files.createTempFile(manifestDir, "manifest-download-", ".tmp");
            Path tempChecksum = Files.createTempFile(manifestDir, "manifest-checksum-download-", ".tmp");
            try {
                URI releaseUri = URI.create(versionUrl);
                downloadUrl(releaseUri.resolve(SDX_MANIFEST_CHECKSUM_NAME), tempChecksum,
                        MAX_SDX_CHECKSUM_BYTES);
                downloadUrl(releaseUri.resolve(SdxSdkManifest.FILE_NAME), tempManifest,
                        MAX_SDX_MANIFEST_BYTES);
                parseAndVerifyManifest(version, tempManifest, tempChecksum);
                Files.move(tempChecksum, checksumPath, StandardCopyOption.REPLACE_EXISTING);
                Files.move(tempManifest, manifestPath, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tempManifest);
                Files.deleteIfExists(tempChecksum);
            }
        }
        return parseAndVerifyManifest(version, manifestPath, checksumPath);
    }

    /** Returns the source-qualified manifest cache path used for a release URL. */
    Path getSdxManifestCachePath(String version, String baseUrl) throws IOException {
        requireSafeCacheSegment(version, "version");
        String versionUrl = releaseBaseUrl(version, baseUrl == null ? SdkConstants.resolveBaseUrl() : baseUrl);
        return baseCachePath.resolve("sdx-sdk").resolve("sdx-runtime").resolve(version)
                .resolve("origins").resolve(sourceCacheKey(versionUrl)).resolve(SdxSdkManifest.FILE_NAME);
    }

    private SdxSdkManifest parseAndVerifyManifest(String version, Path manifestPath, Path checksumPath)
            throws IOException {
        if (!Files.isRegularFile(manifestPath) || Files.size(manifestPath) > MAX_SDX_MANIFEST_BYTES) {
            throw new IOException("Cached " + SdxSdkManifest.FILE_NAME + " is missing or exceeds the size limit");
        }
        if (!Files.isRegularFile(checksumPath) || Files.size(checksumPath) > MAX_SDX_CHECKSUM_BYTES) {
            throw new IOException("Cached " + SDX_MANIFEST_CHECKSUM_NAME + " is missing or exceeds the size limit");
        }
        String expected = readManifestChecksum(checksumPath);
        String actual = calculateSha256(manifestPath);
        if (!expected.equalsIgnoreCase(actual)) {
            throw new IOException("Checksum mismatch for " + SdxSdkManifest.FILE_NAME
                    + ": expected " + expected + ", got " + actual);
        }
        try (InputStream input = Files.newInputStream(manifestPath)) {
            return SdxSdkManifest.parse(objectMapper, input, version);
        }
    }

    private static String readManifestChecksum(Path checksumPath) throws IOException {
        String sidecar = Files.readString(checksumPath);
        Matcher matcher = SDX_MANIFEST_CHECKSUM.matcher(sidecar);
        if (!matcher.matches()) {
            throw new IOException("Invalid " + SDX_MANIFEST_CHECKSUM_NAME
                    + ": expected '<64 hex>  " + SdxSdkManifest.FILE_NAME + "'");
        }
        return matcher.group(1).toLowerCase();
    }

    private Path downloadManifestArtifact(String sdkId, SdxSdkManifest manifest,
                                          SdxSdkManifest.Artifact artifact, String versionUrl) throws IOException {
        Path qualifiedDir = baseCachePath.resolve("sdx-sdk").resolve(sdkId)
                .resolve(manifest.releaseVersion()).resolve("origins").resolve(sourceCacheKey(versionUrl))
                .resolve(artifact.platform()).resolve(artifact.variant());
        Path qualifiedPath = qualifiedDir.resolve(artifact.fileName());
        if (validArtifact(qualifiedPath, artifact)) return qualifiedPath;
        Files.deleteIfExists(qualifiedPath);

        Files.createDirectories(qualifiedDir);
        Path temp = Files.createTempFile(qualifiedDir, "sdk-download-", ".tmp");
        try {
            downloadUrl(URI.create(versionUrl).resolve(artifact.fileName()), temp, artifact.size());
            verifyArtifact(temp, artifact);
            Files.move(temp, qualifiedPath, StandardCopyOption.REPLACE_EXISTING);
            return qualifiedPath;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private boolean validArtifact(Path path, SdxSdkManifest.Artifact artifact) throws IOException {
        if (!Files.isRegularFile(path)) return false;
        try {
            verifyArtifact(path, artifact);
            return true;
        } catch (IOException invalid) {
            LOGGER.warn("Ignoring invalid cached SDK artifact {}: {}", path, invalid.getMessage());
            return false;
        }
    }

    private void verifyArtifact(Path path, SdxSdkManifest.Artifact artifact) throws IOException {
        long actualSize = Files.size(path);
        if (actualSize != artifact.size()) {
            throw new IOException("Size mismatch for SDK artifact " + artifact.fileName() +
                    ": expected " + artifact.size() + ", got " + actualSize);
        }
        String actual = calculateSha256(path);
        if (!artifact.sha256().equalsIgnoreCase(actual)) {
            throw new IOException("Checksum mismatch for SDK artifact " + artifact.fileName() +
                    ": expected " + artifact.sha256() + ", got " + actual);
        }
    }

    private static String releaseBaseUrl(String version, String baseUrl) throws IOException {
        requireSafeCacheSegment(version, "version");
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IOException("SDX SDK base URL must not be blank");
        }
        String value = baseUrl.trim();
        String tag = "sdk-v" + version;
        String suffix = "/" + tag + "/";
        if (value.endsWith("/" + tag)) {
            value += "/";
        } else if (!value.endsWith(suffix)) {
            value = (value.endsWith("/") ? value : value + "/") + tag + "/";
        }
        final URI uri;
        try {
            uri = URI.create(value).normalize();
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid SDX SDK base URL", invalid);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http")
                || scheme.equalsIgnoreCase("file")) || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IOException("SDX SDK base URL must be an absolute http, https, or file URL without query/fragment");
        }
        return uri.toString();
    }

    private static String sourceCacheKey(String versionUrl) {
        return HashUtils.sha256HexShort(versionUrl, 16);
    }

    private static String manifestSdkId(String component) throws IOException {
        return switch (component) {
            case "runtime" -> "sdx-runtime";
            case "aot" -> "sdx-aot";
            case "java" -> "sdx-java";
            default -> throw new IOException("Unsupported SDX manifest component: " + component);
        };
    }

    private static void requireSafeCacheSegment(String value, String name) throws IOException {
        if (value == null || value.isBlank() || value.equals(".") || value.equals("..") ||
                value.indexOf('/') >= 0 || value.indexOf('\\') >= 0 || value.indexOf('\0') >= 0) {
            throw new IOException(name + " is not a safe cache path segment");
        }
    }

    private static void downloadUrl(URI source, Path destination, long maxBytes) throws IOException {
        if (maxBytes <= 0) {
            throw new IOException("Download size limit must be positive");
        }
        String scheme = source.getScheme();
        if (scheme == null) {
            throw new IOException("Download URI has no scheme: " + source);
        }
        if (scheme.equalsIgnoreCase("file")) {
            try (InputStream input = Files.newInputStream(Paths.get(source))) {
                copyBounded(input, destination, maxBytes);
            }
            return;
        }
        if (!scheme.equalsIgnoreCase("https") && !scheme.equalsIgnoreCase("http")) {
            throw new IOException("Unsupported SDK download URI scheme: " + scheme);
        }
        HttpRequest request = HttpRequest.newBuilder(source)
                .timeout(SDX_DOWNLOAD_TIMEOUT)
                .GET()
                .build();
        final HttpResponse<InputStream> response;
        try {
            response = SDX_HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("SDK download interrupted: " + source, interrupted);
        }
        try (InputStream input = response.body()) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IOException("SDK download failed with HTTP " + response.statusCode() + ": " + source);
            }
            Optional<String> contentLength = response.headers().firstValue("Content-Length");
            if (contentLength.isPresent()) {
                try {
                    if (Long.parseLong(contentLength.get()) > maxBytes) {
                        throw new IOException("SDK download exceeds size limit of " + maxBytes + " bytes: " + source);
                    }
                } catch (NumberFormatException invalidLength) {
                    throw new IOException("Invalid Content-Length for SDK download: " + source, invalidLength);
                }
            }
            copyBounded(input, destination, maxBytes);
        }
    }

    private static void copyBounded(InputStream input, Path destination, long maxBytes) throws IOException {
        try (OutputStream output = new java.io.BufferedOutputStream(
                Files.newOutputStream(destination), HF_DOWNLOAD_BUFFER_BYTES)) {
            byte[] buffer = new byte[HF_DOWNLOAD_BUFFER_BYTES];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (read > maxBytes - total) {
                    throw new IOException("SDK download exceeds size limit of " + maxBytes + " bytes");
                }
                output.write(buffer, 0, read);
                total += read;
            }
        }
    }

    /**
     * Downloads an SDZ model bundle.
     * Downloaded to ~/.kompile/models/sdz-bundles/{modelId}/
     *
     * @param descriptor The model descriptor for the SDZ bundle
     * @return Path to the downloaded SDZ file
     * @throws IOException if download fails
     */
    public Path downloadSdzBundle(ModelDescriptor descriptor) throws IOException {
        if (descriptor.getModelType() != ModelType.SDX_MODEL_BUNDLE) {
            throw new IllegalArgumentException("Descriptor must be of type SDX_MODEL_BUNDLE, got: " + descriptor.getModelType());
        }
        return ensureModelAvailable(descriptor);
    }

    /**
     * Lists available SDKs by merging hardcoded SdkConstants with registry.json "sdks" section.
     */
    public List<SdkDescriptor> listAvailableSdks() {
        List<SdkDescriptor> sdks = new ArrayList<>();

        // Add hardcoded SDKs
        sdks.add(SdkConstants.createSdxRuntimeDescriptor(null, null));
        sdks.add(SdkConstants.createKompileReasoningDescriptor(null, null));
        sdks.add(SdkConstants.createKompileLocalSdkDescriptor(null, null));

        // Merge from registry
        JsonNode registry = loadLocalRegistry();
        if (registry != null && registry.has("sdks")) {
            JsonNode sdksNode = registry.get("sdks");
            sdksNode.fieldNames().forEachRemaining(sdkId -> {
                JsonNode sdkNode = sdksNode.get(sdkId);
                try {
                    String version = sdkNode.has("version") ? sdkNode.get("version").asText() : SdkConstants.DEFAULT_SDX_SDK_VERSION;
                    String baseUrl = sdkNode.has("base_url") ? sdkNode.get("base_url").asText() : SdkConstants.resolveBaseUrl();

                    Map<String, SdkDescriptor.PlatformArtifact> artifacts = new LinkedHashMap<>();
                    if (sdkNode.has("platforms")) {
                        JsonNode platforms = sdkNode.get("platforms");
                        platforms.fieldNames().forEachRemaining(platform -> {
                            JsonNode pa = platforms.get(platform);
                            String artifactFile = pa.has("artifact") ? pa.get("artifact").asText() : "";
                            String packaging = pa.has("packaging") ? pa.get("packaging").asText() : SdkConstants.getPackagingForPlatform(platform);
                            String downloadUrl = baseUrl + artifactFile;
                            String checksum = pa.has("checksum") ? pa.get("checksum").asText() : null;
                            artifacts.put(platform, new SdkDescriptor.PlatformArtifact(
                                    platform, artifactFile, packaging, downloadUrl, checksum));
                        });
                    }

                    sdks.add(new SdkDescriptor(sdkId, version, baseUrl, artifacts));
                } catch (Exception e) {
                    LOGGER.warn("Failed to parse SDK entry {}: {}", sdkId, e.getMessage());
                }
            });
        }

        return sdks;
    }

    /**
     * Lists available SDZ model bundles by merging hardcoded constants with registry.json "sdz_bundles" section.
     */
    public List<ModelDescriptor> listAvailableSdzBundles() {
        List<ModelDescriptor> bundles = new ArrayList<>();

        // Add hardcoded bundles
        ModelDescriptor smollm = SdkConstants.getSdzBundleDescriptor("smollm-135m");
        if (smollm != null) {
            bundles.add(smollm);
        }

        // Merge from registry
        JsonNode registry = loadLocalRegistry();
        if (registry != null && registry.has("sdz_bundles")) {
            JsonNode bundlesNode = registry.get("sdz_bundles");
            bundlesNode.fieldNames().forEachRemaining(modelId -> {
                JsonNode bundleNode = bundlesNode.get(modelId);
                try {
                    String version = bundleNode.has("version") ? bundleNode.get("version").asText() : "1.0";
                    String url = bundleNode.has("url") ? bundleNode.get("url").asText() : "";
                    String checksum = bundleNode.has("checksum") ? bundleNode.get("checksum").asText() : null;

                    Map<String, Object> metadata = new HashMap<>();
                    if (bundleNode.has("metadata")) {
                        JsonNode meta = bundleNode.get("metadata");
                        meta.fieldNames().forEachRemaining(key -> {
                            JsonNode val = meta.get(key);
                            if (val.isInt()) metadata.put(key, val.asInt());
                            else metadata.put(key, val.asText());
                        });
                    }

                    bundles.add(new ModelDescriptor(
                            modelId, ModelType.SDX_MODEL_BUNDLE,
                            url, "sdz-bundles/" + modelId + "/" + modelId + ".sdz",
                            version, checksum, metadata));
                } catch (Exception e) {
                    LOGGER.warn("Failed to parse SDZ bundle entry {}: {}", modelId, e.getMessage());
                }
            });
        }

        return bundles;
    }

    /**
     * Checks if an SDK artifact is cached for the given platform.
     */
    public boolean isSdkCached(String sdkVersion, String platformClassifier) {
        return isSdkCached("sdx-runtime", sdkVersion, platformClassifier);
    }

    public boolean isSdkCached(String sdkId, String sdkVersion, String platformClassifier) {
        return findSdkArtifactPath(sdkId, sdkVersion, platformClassifier) != null;
    }

    /**
     * Gets the cached SDK artifact path, or null if not cached.
     */
    public Path getSdkArtifactPath(String sdkVersion, String platformClassifier) {
        return getSdkArtifactPath("sdx-runtime", sdkVersion, platformClassifier);
    }

    public Path getSdkArtifactPath(String sdkId, String sdkVersion, String platformClassifier) {
        return findSdkArtifactPath(sdkId, sdkVersion, platformClassifier);
    }

    private Path findSdkArtifactPath(String sdkId, String sdkVersion, String platformClassifier) {
        if (sdkId == null || sdkVersion == null || platformClassifier == null) return null;
        String canonicalClassifier = platformClassifier.startsWith("macosx-")
                ? "macos-" + platformClassifier.substring("macosx-".length()) : platformClassifier;
        Path versionDir = baseCachePath.resolve("sdx-sdk").resolve(sdkId).resolve(sdkVersion);
        Path legacyDir = versionDir.resolve(platformClassifier);
        if (Files.isDirectory(legacyDir)) {
            try (Stream<Path> files = Files.list(legacyDir)) {
                Optional<Path> legacy = files.filter(Files::isRegularFile).sorted().findFirst();
                if (legacy.isPresent()) return legacy.get();
            } catch (IOException ignored) {
                return null;
            }
        }
        Path origins = versionDir.resolve("origins");
        if (!Files.isDirectory(origins)) return null;
        try (Stream<Path> paths = Files.walk(origins, 4)) {
            return paths.filter(Files::isRegularFile)
                    .filter(path -> {
                        Path relative = origins.relativize(path);
                        return relative.getNameCount() == 4
                                && (relative.getName(1) + "-" + relative.getName(2)).equals(canonicalClassifier);
                    })
                    .sorted()
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }
}
