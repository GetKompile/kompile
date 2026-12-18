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

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.extensions.OptionalToolAvailability;
import ai.kompile.cli.main.models.LocalModelBootstrapService;
import ai.kompile.cli.main.models.LocalModelMetadataResolver;
import ai.kompile.utils.StringUtils;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Semantic memory engine that integrates with kompile's SameDiff embedding
 * infrastructure for high-quality dense vector retrieval.
 *
 * <p>When the anserini module is on the classpath (provides
 * {@code GenericDenseSameDiffEncoder}), the engine dynamically resolves the
 * configured dense embedding model from {@code kompile.memory.dense.model} /
 * {@code KOMPILE_MEMORY_DENSE_MODEL} or the workspace/shared {@code embedding}
 * slot selection via {@link LocalModelBootstrapService}. Dimensions and sequence
 * limits come dynamically from the model's metadata — no hardcoded model constants.</p>
 *
 * <p>When native ML libraries are not available (e.g., lightweight CLI
 * deployments), the engine falls back to TF-IDF bag-of-words vectors
 * with cosine similarity. Set {@code kompile.memory.dense.enabled=false} or
 * {@code KOMPILE_MEMORY_DENSE_ENABLED=false} to use TF-IDF without starting the
 * dense encoder loader. The system property takes precedence over the environment
 * variable; the setting is captured when the engine is constructed.
 *
 * <p>The engine watches the active project's {@code .kompile/memory/}, global
 * {@code ~/.kompile/memory/}, and that project's Claude auto-memory directory.
 * It refreshes the index every 60 seconds.
 */
public class SemanticMemoryEngine {

    private static final int DEFAULT_TOP_K = 5;
    private static final double DEFAULT_SIMILARITY_THRESHOLD = 0.15;
    private static final int MAX_MEMORY_CONTENT_LENGTH = 2000;
    static final String DENSE_MODEL_PROPERTY = "kompile.memory.dense.model";
    static final String DENSE_MODEL_ENV = "KOMPILE_MEMORY_DENSE_MODEL";

    private final Map<String, MemoryEntry> memories = new ConcurrentHashMap<>();
    private final Map<String, float[]> denseVectors = new ConcurrentHashMap<>();
    // Publish entries, document frequencies and sparse vectors together for lock-free queries.
    private volatile TfidfIndex tfidfIndex = new TfidfIndex(List.of(), Map.of(), Map.of(), 0);
    // Corpus mutations and rebuilds are serialized on this engine.
    private boolean tfidfDirty;
    private final List<Path> watchDirs = new CopyOnWriteArrayList<>();
    private final Path projectDirectory;
    private final boolean denseEnabled;
    /** When false (default) the ND4J/CUDA-backed dense encoder only starts on explicit request. */
    private final boolean denseAutostart;
    private final AtomicBoolean initialized = new AtomicBoolean(false);
    private final AtomicBoolean shutdownCalled = new AtomicBoolean(false);
    /** Completes once the first directory scan after {@link #initialize()} has published its index. */
    private final CompletableFuture<Void> initialScan = new CompletableFuture<>();
    private volatile ScheduledExecutorService refreshExecutor;
    private volatile long lastRefreshTime = 0;
    private static final long REFRESH_INTERVAL_MS = 60_000; // Re-scan every 60s

    // Dense encoder — loaded via reflection to avoid hard dependency on anserini/ND4J
    private volatile Object encoder; // GenericDenseSameDiffEncoder (or null if unavailable)
    private volatile java.lang.reflect.Method encodeMethod; // encode(String) -> float[]
    private volatile boolean useDenseEmbeddings = false;
    private volatile boolean denseStartRequested = false;
    private volatile String encoderMode = "uninitialized";

    public SemanticMemoryEngine() {
        this(Paths.get(System.getProperty("user.dir")));
    }

    public SemanticMemoryEngine(Path projectDirectory) {
        this(projectDirectory, resolveDenseEnabled(
                System.getProperty("kompile.memory.dense.enabled"),
                System.getenv("KOMPILE_MEMORY_DENSE_ENABLED")),
                resolveDenseAutostart(
                        System.getProperty("kompile.memory.dense.autostart"),
                        System.getenv("KOMPILE_MEMORY_DENSE_AUTOSTART")));
    }

    // Explicit policy seam keeps lexical-only tests independent of process configuration.
    SemanticMemoryEngine(Path projectDirectory, boolean denseEnabled) {
        this(projectDirectory, denseEnabled, false);
    }

    SemanticMemoryEngine(Path projectDirectory, boolean denseEnabled, boolean denseAutostart) {
        this.projectDirectory = projectDirectory.toAbsolutePath().normalize();
        this.denseEnabled = denseEnabled;
        this.denseAutostart = denseAutostart;
    }

    /** Only an explicit true opts in; explicit false wins over the environment. */
    static boolean resolveDenseAutostart(String propertyValue, String environmentValue) {
        String value = propertyValue != null ? propertyValue : environmentValue;
        return "true".equalsIgnoreCase(value == null ? "" : value.trim());
    }

    /** Only an explicit false opts out; an explicitly set property wins over the environment. */
    static boolean resolveDenseEnabled(String propertyValue, String environmentValue) {
        String value = propertyValue != null ? propertyValue : environmentValue;
        return value == null || !"false".equalsIgnoreCase(value.trim());
    }

    /**
     * Initialize the engine by optionally attempting to load the SameDiff encoder,
     * scanning memory directories, and building the index.
     * Idempotent — safe to call multiple times.
     */
    public void initialize() {
        if (shutdownCalled.get() || initialized.getAndSet(true)) return;

        // Keep the active project in scope so semantic retrieval is useful for
        // the session that requested it. Do not recursively mix every Claude
        // project on the machine into this index.
        addWatchDir(projectDirectory.resolve(".kompile").resolve("memory"));
        Path home = Paths.get(System.getProperty("user.home"));
        addWatchDir(home.resolve(".kompile").resolve("memory"));
        for (Path externalDir : new ExternalHarnessMemoryDiscovery().semanticWatchDirs(projectDirectory)) {
            addWatchDir(externalDir);
        }

        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "semantic-memory-refresh");
            t.setDaemon(true);
            return t;
        });
        this.refreshExecutor = executor;
        if (shutdownCalled.get()) {
            executor.shutdownNow();
            initialScan.complete(null);
            return;
        }

        // The first scan reads every memory file. It runs on the refresh thread so the
        // caller (an MCP server answering tools/list for a freshly launched subagent)
        // does not wait for it; readers wait for it instead (awaitInitialScan).
        executor.execute(() -> {
            try {
                refreshIndex();
            } finally {
                initialScan.complete(null);
            }
        });

        // Schedule periodic refresh
        executor.scheduleAtFixedRate(this::refreshIndex,
                REFRESH_INTERVAL_MS, REFRESH_INTERVAL_MS, TimeUnit.MILLISECONDS);

        // Do not even start the loader when disabled: class initialization can load
        // native libraries and model weights independently of an MCP tool request.
        if (!denseEnabled) {
            encoderMode = "tfidf (dense disabled)";
            return;
        }

        if (!isDenseRuntimeAvailable()) {
            encoderMode = "tfidf-only (local embeddings runtime not installed — run '"
                    + OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT + "')";
            return;
        }

        // Opt-in autostart: by default the ND4J (and therefore CUDA) backend must
        // not initialize at boot. The encoder starts through startDenseEncoder() —
        // the semantic_memory load_encoder action — or an explicit opt-in here.
        if (denseAutostart) {
            startDenseEncoder();
        } else {
            encoderMode = "tfidf (dense encoder not started — semantic_memory action=load_encoder)";
        }
    }

    /**
     * Passive check whether the dense SameDiff encoder runtime is installed without
     * initializing any ML classes or native backends.
     */
    public static boolean isDenseRuntimeInstalled() {
        if (!InstalledCliExtensions.isLocalRuntimePresent()) {
            return false;
        }
        ClassLoader cl = SemanticMemoryEngine.class.getClassLoader();
        return cl != null && cl.getResource(
                "io/anserini/encoder/samediff/GenericDenseSameDiffEncoder.class") != null;
    }

    /**
     * Passive check whether the dense SameDiff encoder runtime is available for this
     * engine instance without initializing any ML classes or native backends.
     */
    public boolean isDenseRuntimeAvailable() {
        return denseEnabled && isDenseRuntimeInstalled();
    }

    /**
     * Start the dense (SameDiff/ND4J-backed) encoder on demand and re-index
     * existing memories once it is ready. Idempotent: TF-IDF retrieval keeps
     * working before and while the encoder loads.
     */
    public synchronized void startDenseEncoder() {
        if (!denseEnabled) {
            encoderMode = "tfidf (dense disabled)";
            return;
        }
        if (!isDenseRuntimeAvailable()) {
            encoderMode = "tfidf-only (local embeddings runtime not installed — run '"
                    + OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT + "')";
            return;
        }
        if (useDenseEmbeddings || denseStartRequested) return;
        denseStartRequested = true;
        Thread encoderLoader = new Thread(() -> {
            initializeDenseEncoder();
            if (useDenseEmbeddings) {
                // Re-index existing memories with dense vectors now that encoder is available
                reindexWithDenseEncoder();
            }
        }, "semantic-encoder-loader");
        encoderLoader.setDaemon(true);
        encoderLoader.start();
    }

    /**
     * Dynamically resolve the configured dense embedding model id from explicit config
     * ({@code kompile.memory.dense.model} / {@code KOMPILE_MEMORY_DENSE_MODEL}) or the
     * active workspace/shared {@code embedding} slot selection. Never uses a hardcoded model id.
     */
    public String resolveConfiguredEmbeddingModelId() {
        String explicit = System.getProperty(DENSE_MODEL_PROPERTY);
        if (explicit == null || explicit.isBlank()) {
            explicit = System.getenv(DENSE_MODEL_ENV);
        }
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        return new LocalModelBootstrapService()
                .resolveActiveSlot(projectDirectory, "embedding", "embeddingEnglish", "embeddingMultilingual")
                .map(LocalModelBootstrapService.ResolvedSlot::selectedRef)
                .filter(ref -> ref != null && !ref.isBlank())
                .orElse(null);
    }

    /**
     * Attempt to load GenericDenseSameDiffEncoder via reflection.
     * Falls back to TF-IDF if anserini/ND4J not on classpath or no embedding model is configured.
     */
    /** Package-private so startup-policy tests can stub loading without native/model side effects. */
    void initializeDenseEncoder() {
        String configuredModelId = resolveConfiguredEmbeddingModelId();
        if (configuredModelId == null || configuredModelId.isBlank()) {
            encoderMode = "tfidf (no local embedding model configured — run 'kompile local-models select embedding <owner/model>' and 'kompile local-models bootstrap --slot embedding')";
            return;
        }
        try {
            Class<?> encoderClass = Class.forName(
                    "io.anserini.encoder.samediff.GenericDenseSameDiffEncoder");
            var constructor = encoderClass.getConstructor(String.class);
            encoder = constructor.newInstance(configuredModelId);
            encodeMethod = encoderClass.getMethod("encode", String.class);
            useDenseEmbeddings = true;
            encoderMode = "samediff:" + configuredModelId;
            System.err.println("[SemanticMemory] Initialized with SameDiff encoder: " + configuredModelId);
        } catch (ClassNotFoundException e) {
            encoderMode = "tfidf (anserini not on classpath)";
            System.err.println("[SemanticMemory] Anserini encoder not available, using TF-IDF fallback");
        } catch (Exception e) {
            encoderMode = "tfidf (encoder init failed: " + e.getMessage() + ")";
            System.err.println("[SemanticMemory] Failed to initialize SameDiff encoder: "
                    + e.getMessage() + " — using TF-IDF fallback");
        }
    }

    /**
     * Re-index all existing memory entries with the dense encoder after it
     * becomes available. Entries that were initially indexed with TF-IDF
     * get a dense vector added so subsequent queries use dense similarity.
     */
    private void reindexWithDenseEncoder() {
        // Entries the first scan adds before the encoder was ready must be covered too.
        awaitInitialScan();
        int reindexed = 0;
        for (MemoryEntry entry : memories.values()) {
            if (denseVectors.containsKey(entry.id)) continue;
            float[] vec = denseEncode(entry.content);
            if (vec != null) {
                synchronized (this) {
                    // Encoding runs outside the mutation lock. A replaced/deleted
                    // entry must not acquire the old snapshot's vector afterward.
                    if (memories.get(entry.id) == entry && denseVectors.putIfAbsent(entry.id, vec) == null) {
                        reindexed++;
                    }
                }
            }
        }
        if (reindexed > 0) {
            System.err.println("[SemanticMemory] Re-indexed " + reindexed
                    + " memories with dense encoder");
        }
    }

    /**
     * Add a directory to the watch list.
     * Missing directories are retained so a memory directory created after
     * startup is picked up by the next refresh.
     */
    public void addWatchDir(Path dir) {
        if (dir == null) return;
        Path normalized = dir.toAbsolutePath().normalize();
        if (!watchDirs.contains(normalized)) watchDirs.add(normalized);
    }

    /**
     * Query for relevant memories given a turn/message text.
     * Returns the top-K most similar memories above the threshold.
     */
    public List<RetrievedMemory> query(String text) {
        return query(text, DEFAULT_TOP_K, DEFAULT_SIMILARITY_THRESHOLD);
    }

    /**
     * Query for relevant memories with explicit top-K and similarity threshold.
     *
     * @param text      the query text to embed and compare
     * @param topK      maximum number of results to return
     * @param threshold minimum cosine similarity required (0–1)
     * @return ranked list of retrieved memories, most similar first
     */
    public List<RetrievedMemory> query(String text, int topK, double threshold) {
        awaitInitialScan();
        if (text == null || text.isBlank()
                || (useDenseEmbeddings ? memories.isEmpty() : tfidfIndex.entries.isEmpty())) {
            return Collections.emptyList();
        }

        List<RetrievedMemory> results;
        if (useDenseEmbeddings) {
            results = queryDense(text, threshold);
        } else {
            results = queryTfidf(text, threshold);
        }

        results.sort((a, b) -> Double.compare(b.similarity, a.similarity));
        return results.subList(0, Math.min(topK, results.size()));
    }

    private List<RetrievedMemory> queryDense(String text, double threshold) {
        float[] queryVec = denseEncode(text);
        if (queryVec == null) return Collections.emptyList();

        List<RetrievedMemory> results = new ArrayList<>();
        for (MemoryEntry entry : memories.values()) {
            float[] memVec = denseVectors.get(entry.id);
            if (memVec == null) continue;

            double sim = cosineSimilarityFloat(queryVec, memVec);
            if (sim >= threshold) {
                results.add(new RetrievedMemory(entry, sim));
            }
        }
        return results;
    }

    private List<RetrievedMemory> queryTfidf(String text, double threshold) {
        TfidfIndex index = tfidfIndex;
        SparseVector queryVec = tfidfVector(tokenize(text), index.documentFrequency, index.entries.size());

        List<RetrievedMemory> results = new ArrayList<>();
        for (MemoryEntry entry : index.entries) {
            SparseVector memVec = index.vectors.get(entry.id);
            if (memVec == null) continue;

            double sim = cosineSimilaritySparse(queryVec, memVec);
            if (sim >= threshold) {
                results.add(new RetrievedMemory(entry, sim));
            }
        }
        return results;
    }

    /**
     * Index a conversation turn for future retrieval within the session.
     */
    public void indexTurn(String sessionId, int turnNumber, String role, String content) {
        String id = "turn:" + sessionId + ":" + turnNumber;
        String text = role + ": " + content;
        MemoryEntry entry = new MemoryEntry(id, "session_turn", text,
                StringUtils.truncate(text, MAX_MEMORY_CONTENT_LENGTH), null, System.currentTimeMillis());
        addEntry(entry);
    }

    /** Return the total number of indexed memory entries. */
    public int size() {
        awaitInitialScan();
        return memories.size();
    }

    /** Return a human-readable summary of index statistics. */
    public String stats() {
        awaitInitialScan();
        Map<String, Long> typeCounts = memories.values().stream()
                .collect(Collectors.groupingBy(m -> m.type, Collectors.counting()));
        if (useDenseEmbeddings) {
            return String.format("Indexed: %d memories, encoder: %s, types: %s",
                    memories.size(), encoderMode, typeCounts);
        } else {
            return String.format("Indexed: %d memories, mode: %s, vocab: %d terms, types: %s",
                    memories.size(), encoderMode, tfidfIndex.documentFrequency.size(), typeCounts);
        }
    }

    /** Return the current encoder mode ("samediff:bge-base-en-v1.5" or "tfidf"). */
    public String getEncoderMode() {
        return encoderMode;
    }

    /** Return whether dense embeddings are active. */
    public boolean isDenseMode() {
        return useDenseEmbeddings;
    }

    /**
     * Shut down the background refresh executor and close the encoder.
     */
    public void shutdown() {
        shutdownCalled.set(true);
        ScheduledExecutorService executor = refreshExecutor;
        if (executor != null) {
            executor.shutdownNow();
        }
        // shutdownNow drops a first scan that never started; nothing may wait on it after this.
        initialScan.complete(null);
        if (encoder != null) {
            try {
                // GenericDenseSameDiffEncoder implements AutoCloseable
                if (encoder instanceof AutoCloseable) {
                    ((AutoCloseable) encoder).close();
                }
            } catch (Exception e) {
                // ignore
            }
        }
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    /** Wait for the first scan {@link #initialize()} started; returns at once before initialize. */
    private void awaitInitialScan() {
        if (!initialized.get() || initialScan.isDone()) return;
        try {
            initialScan.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            // refreshIndex reports its own failures; readers use whatever index was published.
        }
    }

    private synchronized void refreshIndex() {
        long now = System.currentTimeMillis();
        if (now - lastRefreshTime < REFRESH_INTERVAL_MS / 2) return;
        lastRefreshTime = now;

        for (Path dir : watchDirs) {
            try {
                scanDirectory(dir);
            } catch (Exception e) {
                System.err.println("[SemanticMemory] Error scanning " + dir + ": " + e.getMessage());
            }
        }
        if (tfidfDirty) rebuildTfidfIndex();
    }

    private void scanDirectory(Path dir) throws IOException {
        Set<String> seenIds = new HashSet<>();
        if (Files.isDirectory(dir)) {
            try (var stream = Files.walk(dir, 5)) {
                stream.filter(p -> p.toString().endsWith(".md"))
                      .filter(Files::isRegularFile)
                      .forEach(file -> {
                          Path normalized = file.toAbsolutePath().normalize();
                          seenIds.add("file:" + normalized);
                          indexMemoryFile(normalized, false);
                      });
            }
        } else if (!Files.notExists(dir)) {
            // Do not treat an inaccessible directory as a confirmed deletion.
            return;
        }

        Path normalizedDir = dir.toAbsolutePath().normalize();
        Set<String> removedIds = memories.values().stream()
                .filter(entry -> entry.sourcePath != null
                        && entry.sourcePath.toAbsolutePath().normalize().startsWith(normalizedDir)
                        && !seenIds.contains(entry.id))
                .map(entry -> entry.id)
                .collect(Collectors.toSet());
        if (!removedIds.isEmpty()) {
            tfidfDirty = true;
            removedIds.forEach(id -> {
                memories.remove(id);
                denseVectors.remove(id);
            });
        }
    }

    private void indexMemoryFile(Path file) {
        indexMemoryFile(file, true);
    }

    private synchronized void indexMemoryFile(Path file, boolean rebuildTfidf) {
        Path normalizedFile = file.toAbsolutePath().normalize();
        String id = "file:" + normalizedFile;
        try {
            long lastModified = Files.getLastModifiedTime(file).toMillis();
            // O(1) lookup: skip if already indexed and file hasn't changed.
            MemoryEntry existing = memories.get(id);
            if (existing != null && existing.indexedAt == lastModified) {
                return;
            }

            String content = Files.readString(file);
            if (content.isBlank()) {
                if (memories.remove(id) != null) {
                    denseVectors.remove(id);
                    tfidfDirty = true;
                    if (rebuildTfidf) rebuildTfidfIndex();
                }
                return;
            }

            // Parse YAML frontmatter if present
            String type = "unknown";
            String name = normalizedFile.getFileName().toString();
            String description = "";
            if (content.startsWith("---")) {
                int endIdx = content.indexOf("---", 3);
                if (endIdx > 0) {
                    String frontmatter = content.substring(3, endIdx);
                    for (String line : frontmatter.split("\n")) {
                        line = line.trim();
                        if (line.startsWith("type:")) {
                            type = line.substring(5).trim();
                        } else if (line.startsWith("name:")) {
                            name = line.substring(5).trim();
                        } else if (line.startsWith("description:")) {
                            description = line.substring(12).trim();
                        }
                    }
                    content = content.substring(endIdx + 3).trim();
                }
            }

            String searchableContent = name + "\n" + description + "\n" + content;
            MemoryEntry entry = new MemoryEntry(id, type, name,
                    StringUtils.truncate(searchableContent, MAX_MEMORY_CONTENT_LENGTH),
                    normalizedFile, lastModified);
            addEntry(entry, rebuildTfidf);

        } catch (IOException e) {
            // Skip unreadable files silently
        }
    }

    private void addEntry(MemoryEntry entry) {
        addEntry(entry, true);
    }

    private synchronized void addEntry(MemoryEntry entry, boolean rebuildTfidf) {
        tfidfDirty = true;
        denseVectors.remove(entry.id);
        if (useDenseEmbeddings) {
            float[] vec = denseEncode(entry.content);
            if (vec != null) {
                denseVectors.put(entry.id, vec);
            }
        }

        memories.put(entry.id, entry);
        if (rebuildTfidf) rebuildTfidfIndex();
    }

    /** Publish one complete lexical snapshot, only after the corpus changes. */
    private synchronized void rebuildTfidfIndex() {
        List<MemoryEntry> entries = List.copyOf(memories.values());
        Map<String, Integer> documentFrequency = new HashMap<>();
        Map<String, SparseVector> vectors = new HashMap<>();

        for (MemoryEntry entry : entries) {
            Set<String> uniqueTokens = new HashSet<>(tokenize(entry.content));
            for (String token : uniqueTokens) {
                documentFrequency.merge(token, 1, Integer::sum);
            }
        }

        for (MemoryEntry entry : entries) {
            vectors.put(entry.id, tfidfVector(tokenize(entry.content), documentFrequency, entries.size()));
        }
        tfidfIndex = new TfidfIndex(entries, Map.copyOf(documentFrequency), Map.copyOf(vectors),
                tfidfIndex.generation + 1);
        tfidfDirty = false;
    }

    // ── Dense encoding via SameDiff ───────────────────────────────────────────

    /**
     * Encode text using the SameDiff encoder (bge-base-en-v1.5).
     * Returns null if encoding fails or encoder is not available.
     */
    private float[] denseEncode(String text) {
        if (encoder == null || encodeMethod == null) return null;
        try {
            Object result = encodeMethod.invoke(encoder, text);
            if (result instanceof float[]) {
                return (float[]) result;
            }
        } catch (Exception e) {
            // Log first failure, then suppress
            System.err.println("[SemanticMemory] Dense encode failed: " + e.getMessage());
        }
        return null;
    }

    private static double cosineSimilarityFloat(float[] a, float[] b) {
        if (a.length != b.length) return 0;
        double dot = 0, normA = 0, normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA == 0 || normB == 0) return 0;
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    // ── TF-IDF fallback ──────────────────────────────────────────────────────

    private List<String> tokenize(String text) {
        if (text == null) return Collections.emptyList();
        return Arrays.stream(text.toLowerCase().split("[\\s\\p{Punct}]+"))
                .filter(t -> t.length() >= 2)
                .filter(t -> !STOP_WORDS.contains(t))
                .collect(Collectors.toList());
    }

    private SparseVector tfidfVector(List<String> tokens, Map<String, Integer> documentFrequency,
                                     int documentCount) {
        Map<String, Integer> termFreq = new HashMap<>();
        for (String token : tokens) {
            // Match the old vocabulary projection: unknown query terms have no weight or norm.
            if (documentFrequency.containsKey(token)) termFreq.merge(token, 1, Integer::sum);
        }

        String[] terms = termFreq.keySet().toArray(String[]::new);
        Arrays.sort(terms);
        double[] weights = new double[terms.length];
        int totalDocs = Math.max(1, documentCount);
        double normSquared = 0;

        for (int i = 0; i < terms.length; i++) {
            String term = terms[i];
            int tf = termFreq.get(term);
            int df = documentFrequency.get(term);
            weights[i] = tf * Math.log((double) totalDocs / df + 1);
            normSquared += weights[i] * weights[i];
        }
        return new SparseVector(terms, weights, Math.sqrt(normSquared));
    }

    private static double cosineSimilaritySparse(SparseVector a, SparseVector b) {
        if (a.norm == 0 || b.norm == 0) return 0;
        double dot = 0;
        int i = 0, j = 0;
        while (i < a.terms.length && j < b.terms.length) {
            int comparison = a.terms[i].compareTo(b.terms[j]);
            if (comparison == 0) {
                dot += a.weights[i++] * b.weights[j++];
            } else if (comparison < 0) {
                i++;
            } else {
                j++;
            }
        }
        return dot / (a.norm * b.norm);
    }

    // ── Data Types ────────────────────────────────────────────────────────────

    private record SparseVector(String[] terms, double[] weights, double norm) {}

    private record TfidfIndex(List<MemoryEntry> entries, Map<String, Integer> documentFrequency,
                              Map<String, SparseVector> vectors, long generation) {}

    /** A single indexed memory item. */
    public static class MemoryEntry {
        public final String id;
        public final String type;
        public final String name;
        public final String content;
        public final Path sourcePath;
        public final long indexedAt;

        public MemoryEntry(String id, String type, String name, String content,
                           Path sourcePath, long indexedAt) {
            this.id = id;
            this.type = type;
            this.name = name;
            this.content = content;
            this.sourcePath = sourcePath;
            this.indexedAt = indexedAt;
        }
    }

    /** A memory entry paired with its cosine-similarity score for a given query. */
    public static class RetrievedMemory {
        public final MemoryEntry entry;
        public final double similarity;

        public RetrievedMemory(MemoryEntry entry, double similarity) {
            this.entry = entry;
            this.similarity = similarity;
        }

        @Override
        public String toString() {
            return String.format("[%.2f] %s: %s", similarity, entry.name,
                    StringUtils.truncate(entry.content, 100));
        }
    }

    // ── English stop-word list ─────────────────────────────────────────────────

    private static final Set<String> STOP_WORDS = Set.of(
            "the", "is", "at", "which", "on", "a", "an", "and", "or", "but",
            "in", "with", "to", "for", "of", "not", "no", "can", "had", "have",
            "was", "were", "be", "been", "being", "do", "does", "did", "will",
            "would", "could", "should", "may", "might", "shall", "this", "that",
            "these", "those", "it", "its", "my", "your", "our", "their", "his",
            "her", "he", "she", "we", "they", "me", "him", "us", "them", "if",
            "then", "else", "when", "where", "how", "what", "who", "whom",
            "from", "by", "as", "so", "just", "also", "than", "more", "very"
    );
}
