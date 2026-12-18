/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.project.LocalCorpusPublication;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.unified.UnifiedGraphArchive;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import ai.kompile.graph.reasoning.unified.UnifiedGraphArchiveQueryEngine;
import ai.kompile.graph.reasoning.query.GraphQueryEngine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Hybrid semantic/lexical search over crawl artifacts from exactly one project directory. */
final class LocalProjectRagSearch {
    private static final int INDEX_VERSION = 1;
    private static final int EMBEDDING_BATCH_SIZE = 32;
    private static final String INDEX_FILE = "semantic-index.jsonl";
    private static final double BM25_K1 = 0.9;
    private static final double BM25_B = 0.75;
    private static final double BM25_MIN_IDF = 0.08;
    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "the", "and", "or", "but", "in", "on", "at", "to", "for", "of", "with",
            "by", "from", "as", "is", "was", "are", "were", "be", "been", "being", "have", "has",
            "had", "do", "does", "did", "will", "would", "shall", "should", "can", "could", "may",
            "might", "must", "not", "no", "nor", "so", "if", "it", "its", "this", "that", "these",
            "those", "there", "their", "they", "them", "we", "our", "us", "you", "your", "he",
            "she", "his", "her", "who", "whom", "whose", "which", "what", "when", "where", "why",
            "how", "than", "then", "into", "over", "under", "about", "between", "through",
            "during", "before", "after", "above", "below", "up", "down", "out", "off", "all",
            "any", "both", "each", "few", "more", "most", "other", "some", "such", "only", "own",
            "same", "very");

    interface EmbeddingRuntime extends AutoCloseable {
        String modelId();

        String fingerprint();

        List<float[]> embedBatch(List<String> texts) throws Exception;

        @Override
        void close();
    }

    @FunctionalInterface
    interface RuntimeFactory {
        EmbeddingRuntime open(Path projectRoot, ObjectMapper mapper) throws Exception;
    }

    private final ObjectMapper mapper;
    private final RuntimeFactory runtimeFactory;

    LocalProjectRagSearch(ObjectMapper mapper) {
        this(mapper, LocalEmbeddingRuntime::open);
    }

    LocalProjectRagSearch(ObjectMapper mapper, RuntimeFactory runtimeFactory) {
        this.mapper = mapper;
        this.runtimeFactory = runtimeFactory;
    }

    synchronized ToolResult search(Path projectRoot, List<Path> knowledgeBases, String query,
                                   String topic, int limit) {
        return search(projectRoot, knowledgeBases, query, topic, limit, false);
    }

    /** Product authority permits persisted lexical evidence, not automatic encoder execution. */
    synchronized ToolResult searchLexical(Path projectRoot, List<Path> knowledgeBases, String query,
                                          String topic, int limit) {
        return search(projectRoot, knowledgeBases, query, topic, limit, true);
    }

    private ToolResult search(Path projectRoot, List<Path> knowledgeBases, String query,
                              String topic, int limit, boolean lexicalOnly) {
        final Path root;
        final List<Path> localKnowledgeBases = new ArrayList<>();
        try {
            root = projectRoot.toRealPath();
            Path configuredCrawlRoot = root.resolve("data/crawls");
            if (Files.isSymbolicLink(configuredCrawlRoot)) {
                return ToolResult.error("Local RAG refused a symbolic-link crawl directory: "
                        + configuredCrawlRoot);
            }
            Path crawlRoot = configuredCrawlRoot.toRealPath();
            if (!crawlRoot.startsWith(root)) {
                return ToolResult.error("Local RAG refused a crawl directory outside the current folder: "
                        + configuredCrawlRoot);
            }
            for (Path knowledgeBase : knowledgeBases) {
                if (Files.isSymbolicLink(knowledgeBase)) {
                    return ToolResult.error("Local RAG refused a symbolic-link knowledge base: "
                            + knowledgeBase);
                }
                Path local = knowledgeBase.toRealPath();
                if (!local.startsWith(crawlRoot)) {
                    return ToolResult.error("Local RAG refused a knowledge base outside the current folder: "
                            + knowledgeBase);
                }
                localKnowledgeBases.add(local);
            }
        } catch (IOException e) {
            return ToolResult.error("Local RAG could not validate the current folder: "
                    + conciseMessage(e));
        }
        for (Path knowledgeBase : localKnowledgeBases) {
            if (!knowledgeBase.startsWith(root)) {
                return ToolResult.error("Local RAG refused a knowledge base outside the current folder: "
                        + knowledgeBase);
            }
        }

        ToolResult chunks = searchChunks(root, localKnowledgeBases, query, topic, limit, lexicalOnly);
        if (chunks.isError() || lexicalOnly) return chunks;
        return withGraphEvidence(localKnowledgeBases, query, chunks);
    }

    private ToolResult searchChunks(Path root, List<Path> localKnowledgeBases,
                                    String query, String topic, int limit, boolean lexicalOnly) {
        try {
            List<Chunk> chunks = loadChunks(root, localKnowledgeBases, lexicalOnly);
            if (chunks.isEmpty()) {
                return emptyResult(query, localKnowledgeBases.size(), lexicalOnly ? "lexical-only" : "hybrid", null);
            }
            String effectiveQuery = topic == null || topic.isBlank()
                    ? query : query + "\nTopic: " + topic.strip();
            if (lexicalOnly) return format(query, topic, localKnowledgeBases,
                    lexicalHits(chunks, effectiveQuery, limit), "lexical-only", null, null);
            try (EmbeddingRuntime embedding = runtimeFactory.open(root, mapper)) {
                Map<String, VectorEntry> vectors = ensureVectors(chunks, localKnowledgeBases, embedding);
                float[] queryVector = singleEmbedding(embedding.embedBatch(List.of(effectiveQuery)));
                return format(query, topic, localKnowledgeBases, hybridHits(chunks, vectors, queryVector,
                        effectiveQuery, limit), "hybrid", embedding.modelId(), null);
            } catch (Exception semanticFailure) {
                List<Hit> lexical = lexicalHits(chunks, effectiveQuery, limit);
                return format(query, topic, localKnowledgeBases, lexical, "lexical-fallback", null,
                        conciseMessage(semanticFailure));
            }
        } catch (Exception e) {
            return ToolResult.error("Project-local knowledge search failed: " + conciseMessage(e));
        }
    }

    private ToolResult withGraphEvidence(List<Path> knowledgeBases, String query, ToolResult chunks) {
        List<ObjectNode> evidence = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        UnifiedGraphArchiveQueryEngine engine = new UnifiedGraphArchiveQueryEngine();
        // Bound retained evidence and archive fan-out; archive SEARCH streams entities, not a full graph load.
        for (Path directory : knowledgeBases.stream().limit(8).toList()) {
            ObjectNode item = mapper.createObjectNode();
            item.put("knowledgeBase", directory.getFileName().toString());
            try {
                Path path = containedRegularFile(directory, "graph.kgraph");
                if (path == null) continue;
                try (UnifiedGraphArchive archive = UnifiedGraphArchive.open(path)) {
                    if (!archive.hasCompactTopology()) {
                        warnings.add(directory.getFileName() + ": graph evidence requires compact KGraph v3");
                        continue;
                    }
                    var result = engine.query(archive, new GraphQueryEngine.Query(
                            GraphQueryEngine.Intent.SEARCH, null, null, GraphQueryEngine.Direction.BOTH,
                            List.of(), 1, 5, null, null, query));
                    var entities = item.putArray("entities");
                    var relations = item.putArray("relations");
                    java.util.Set<String> seen = new LinkedHashSet<>();
                    for (var entity : result.entities()) {
                        ObjectNode entityEvidence = entities.addObject().put("id", entity.id()).put("label", entity.label())
                                .put("type", entity.type()).put("retrievalScore", entity.score());
                        Map<String, Object> provenance = new LinkedHashMap<>();
                        for (String key : List.of("source", "relativePath", "filePath", "documentId", "chunkId",
                                "pages", "startLine", "endLine", "codeProjectId", "_kompileProjectionOwner")) {
                            if (entity.attributes().containsKey(key)) provenance.put(key, entity.attributes().get(key));
                        }
                        entityEvidence.set("provenance", mapper.valueToTree(provenance));
                        var links = archive.incidentLinks(entity.id(), GraphQueryEngine.Direction.BOTH, 11);
                        if (links.size() > 10) item.put("relationsTruncated", true);
                        for (var link : links.stream().limit(10).toList()) {
                            if (seen.add(link.id())) {
                                ObjectNode relation = relations.addObject().put("id", link.id())
                                        .put("sourceId", link.sourceId()).put("targetId", link.targetId())
                                        .put("type", link.type()).put("recordedConfidence", link.confidence());
                                relation.set("attributes", mapper.valueToTree(link.attributes()));
                            }
                        }
                    }
                    item.put("status", result.status().name());
                    item.put("verificationPerformed", false);
                    item.put("entityLimit", 5);
                    item.put("relationLimitPerEntity", 10);
                }
                // Publish only after the archive's unchanged-generation check succeeds on close.
                evidence.add(item);
            } catch (Exception failure) {
                warnings.add(directory.getFileName() + ": " + conciseMessage(failure));
            }
        }
        if (knowledgeBases.size() > 8) warnings.add("Graph evidence limited to eight selected knowledge bases.");
        Map<String, Object> metadata = new LinkedHashMap<>(chunks.getMetadata());
        metadata.put("graphEvidence", evidence);
        metadata.put("graphEvidenceWarnings", warnings);
        StringBuilder output = new StringBuilder(chunks.getOutput());
        if (!evidence.isEmpty()) {
            output.append("\n\nRecorded graph evidence (retrieval only, not verified claims). ")
                    .append("Use entity IDs and the same knowledgeBase with graph_reasoning_query (VERIFY/WHY) to assess a claim.\n");
            evidence.forEach(item -> output.append(item).append('\n'));
        }
        if (!warnings.isEmpty()) output.append("\nGraph evidence incomplete: ").append(String.join("; ", warnings));
        return ToolResult.success("knowledge_search: " + query, output.toString(), metadata);
    }

    private List<Chunk> loadChunks(Path root, List<Path> knowledgeBases, boolean strictLexical) throws IOException {
        List<Chunk> chunks = new ArrayList<>();
        for (Path directoryValue : knowledgeBases) {
            Path directory = directoryValue.toRealPath();
            int chunksBeforeDirectory = chunks.size();
            String knowledgeBase = directory.getFileName().toString();
            Path corpusDirectory = LocalCorpusPublication.resolveReadDirectory(root, knowledgeBase);
            if (!directory.equals(root.resolve("data/crawls").resolve(knowledgeBase))) {
                throw new IOException("Local RAG requires a direct folder-local knowledge base");
            }
            int expectedChunks = -1;
            if (strictLexical) {
                Path summaryPath = containedRegularFile(corpusDirectory, "crawl-result.json");
                if (summaryPath == null) throw new IOException("Pinned corpus summary is missing");
                JsonNode summary = mapper.readTree(summaryPath.toFile());
                if (summary == null || !"COMPLETED".equals(summary.path("status").asText())
                        || !summary.path("chunkCount").isIntegralNumber() || !summary.path("chunkCount").canConvertToInt()
                        || summary.path("chunkCount").intValue() < 0) throw new IOException("Invalid pinned corpus summary");
                expectedChunks = summary.path("chunkCount").intValue();
            }
            Path documentsPath = containedRegularFile(corpusDirectory, "documents.jsonl");
            Map<String, String> sources = documentsPath == null
                    ? Map.of() : documentSources(documentsPath);
            Path chunksPath = containedRegularFile(corpusDirectory, "chunks.jsonl");
            if (strictLexical && chunksPath == null) throw new IOException("Pinned lexical corpus is missing");
            if (chunksPath != null) {
                try (Stream<String> lines = Files.lines(chunksPath, StandardCharsets.UTF_8)) {
                    lines.filter(line -> !line.isBlank()).forEach(line -> {
                        try {
                            JsonNode chunk = mapper.readTree(line);
                            String content = chunk.path("text").asText("");
                            if (content.isBlank()) {
                                if (strictLexical) throw new IllegalArgumentException("Malformed pinned lexical chunk");
                                return;
                            }
                            String documentId = chunk.path("documentId").asText("");
                            String chunkId = chunk.path("chunkId").asText("");
                            if (strictLexical && (documentId.isBlank() || chunkId.isBlank()))
                                throw new IllegalArgumentException("Pinned chunk identity is missing");
                            chunks.add(new Chunk(directory, knowledgeBase,
                                    sources.getOrDefault(documentId, documentId), documentId,
                                    chunkId, documentId + "\u0000" + chunkId,
                                    content, sha256(content), pages(chunk.path("pages")),
                                    sourceMetadata(chunk.path("sourceMetadata"))));
                        } catch (Exception ignored) {
                            if (strictLexical) throw new IllegalArgumentException("Unreadable pinned lexical corpus", ignored);
                            // Keep healthy chunks searchable when one JSONL row is malformed.
                        }
                    });
                }
            }
            if (strictLexical && chunks.size() - chunksBeforeDirectory != expectedChunks)
                throw new IOException("Pinned lexical corpus row count does not match its summary");
            // Recheck immutable integrity after materializing rows. Never fall back to mutable
            // projections or an older graph when a published lexical generation is damaged.
            if (!corpusDirectory.equals(LocalCorpusPublication.resolveReadDirectory(root, knowledgeBase))) {
                throw new IOException("Corpus generation changed during knowledge search; retry");
            }
            if (!strictLexical && directory.equals(corpusDirectory) && chunks.size() == chunksBeforeDirectory) {
                try {
                    loadGraphChunks(directory, knowledgeBase, chunks);
                } catch (IOException e) {
                    if (isContainmentViolation(e)) throw e;
                    // A portable graph is an optional fallback. Keep other knowledge bases
                    // searchable when one archive is malformed or from an unsupported version.
                } catch (RuntimeException ignored) {
                    // Unsupported optional graph artifacts do not discard healthy KB results.
                }
            }
        }
        LinkedHashMap<String, Chunk> unique = new LinkedHashMap<>();
        for (Chunk chunk : chunks) {
            unique.putIfAbsent(chunk.directory() + "\u0000" + chunk.key(), chunk);
        }
        return new ArrayList<>(unique.values());
    }

    /**
     * Recover searchable chunks directly from a portable graph when a graph import does not have
     * the original crawl JSONL companions. Local crawls store full chunk text and document
     * provenance on CHUNK/DOCUMENT entities, so this keeps an imported .kgraph useful for RAG
     * without synthesizing a second persistent corpus.
     */
    private void loadGraphChunks(Path directory, String knowledgeBase, List<Chunk> chunks)
            throws IOException {
        Path graphPath = containedRegularFile(directory, "graph.kgraph");
        if (graphPath == null) return;

        Map<String, GraphEntity> documents = new HashMap<>();
        Map<String, String> documentByChunk = new HashMap<>();
        List<GraphEntity> textEntities = new ArrayList<>();
        // Do not materialize an entire coding graph just to discover that it has no text chunks.
        try (UnifiedGraphArchive archive = UnifiedGraphArchive.open(graphPath)) {
          if (!archive.hasCompactTopology()) {
            // Preserve imported legacy archives; only compact v3 exposes streaming topology cursors.
            UnifiedGraph legacy = UnifiedGraph.load(graphPath);
            for (GraphEntity entity : legacy.entities()) {
                if ("DOCUMENT".equalsIgnoreCase(entity.type())) documents.put(entity.id(), entity);
                if ("CHUNK".equalsIgnoreCase(entity.type()) || "SNIPPET".equalsIgnoreCase(entity.type())) {
                    textEntities.add(entity);
                }
            }
            legacy.relations().stream().filter(link -> "HAS_CHUNK".equalsIgnoreCase(link.type()))
                    .forEach(link -> documentByChunk.put(link.targetId(), link.sourceId()));
          } else {
            try (var cursor = archive.openEntities()) {
                GraphEntity entity;
                while ((entity = cursor.next()) != null) {
                    if ("DOCUMENT".equalsIgnoreCase(entity.type())) documents.put(entity.id(), entity);
                    if ("CHUNK".equalsIgnoreCase(entity.type()) || "SNIPPET".equalsIgnoreCase(entity.type())) {
                        textEntities.add(entity);
                    }
                }
            }
            if (!textEntities.isEmpty()) {
                try (var cursor = archive.openLinks()) {
                    UnifiedGraphArchive.Link link;
                    while ((link = cursor.next()) != null) {
                        if ("HAS_CHUNK".equalsIgnoreCase(link.type())) {
                            documentByChunk.put(link.targetId(), link.sourceId());
                        }
                    }
                }
            }
          }
        }

        for (GraphEntity entity : textEntities) {
            if (!"CHUNK".equalsIgnoreCase(entity.type())
                    && !"SNIPPET".equalsIgnoreCase(entity.type())) continue;
            String content = attribute(entity, "content", "text", "contentPreview", "description");
            if (content == null || content.isBlank()) continue;

            String parentId = firstNonBlank(documentByChunk.get(entity.id()), attribute(entity, "parentId"));
            GraphEntity document = documents.get(parentId);
            String documentId = firstNonBlank(attribute(entity, "documentId", "sourceDocumentId"),
                    attribute(document, "documentId"), document != null ? document.id() : null,
                    "graph-document");
            String chunkId = firstNonBlank(attribute(entity, "chunkId", "externalId", "nodeId"), entity.id());
            String source = firstNonBlank(attribute(document, "relativePath", "source", "path", "pathOrUrl"),
                    attribute(entity, "relativePath", "source", "path", "pathOrUrl"),
                    document != null ? document.label() : null, documentId, "Unknown");
            chunks.add(new Chunk(directory, knowledgeBase, source, documentId, chunkId,
                    documentId + "\u0000" + chunkId, content, sha256(content),
                    pages(mapper.valueToTree(entity.attributes().get("pages"))),
                    asMetadataMap(entity.attributes().get("sourceMetadata"))));
        }
    }

    private Map<String, VectorEntry> ensureVectors(List<Chunk> chunks, List<Path> knowledgeBases,
                                                   EmbeddingRuntime embedding) throws Exception {
        Map<Path, List<Chunk>> byDirectory = new LinkedHashMap<>();
        for (Chunk chunk : chunks) {
            byDirectory.computeIfAbsent(chunk.directory(), ignored -> new ArrayList<>()).add(chunk);
        }
        Map<String, VectorEntry> all = new HashMap<>();
        for (Path directory : knowledgeBases) {
            List<Chunk> localChunks = byDirectory.getOrDefault(
                    directory.toAbsolutePath().normalize(), List.of());
            if (localChunks.isEmpty()) {
                continue;
            }
            Map<String, VectorEntry> cached = readIndex(directory.resolve(INDEX_FILE),
                    embedding.modelId(), embedding.fingerprint());
            List<Chunk> missing = localChunks.stream()
                    .filter(chunk -> {
                        VectorEntry vector = cached.get(chunk.key());
                        return vector == null || !chunk.contentHash().equals(vector.contentHash());
                    }).toList();
            for (int from = 0; from < missing.size(); from += EMBEDDING_BATCH_SIZE) {
                int to = Math.min(missing.size(), from + EMBEDDING_BATCH_SIZE);
                List<Chunk> batch = missing.subList(from, to);
                List<float[]> embedded = embedding.embedBatch(
                        batch.stream().map(Chunk::content).toList());
                if (embedded.size() != batch.size()) {
                    throw new IOException("Embedding subprocess returned " + embedded.size()
                            + " vectors for " + batch.size() + " chunks");
                }
                for (int i = 0; i < batch.size(); i++) {
                    float[] vector = embedded.get(i);
                    validateVector(vector);
                    Chunk chunk = batch.get(i);
                    cached.put(chunk.key(), new VectorEntry(chunk.key(), chunk.contentHash(), vector));
                }
            }
            LinkedHashMap<String, VectorEntry> current = new LinkedHashMap<>();
            for (Chunk chunk : localChunks) {
                VectorEntry vector = cached.get(chunk.key());
                if (vector != null && chunk.contentHash().equals(vector.contentHash())) {
                    current.put(chunk.key(), vector);
                    all.put(chunk.knowledgeBase() + "\u0000" + chunk.key(), vector);
                }
            }
            if (!missing.isEmpty() || cached.size() != current.size()) {
                try {
                    writeIndex(directory.resolve(INDEX_FILE), embedding.modelId(),
                            embedding.fingerprint(), current.values());
                } catch (IOException ignored) {
                    // The semantic index is a cache. Keep the computed result when persistence is
                    // unavailable; a later writable search can rebuild it.
                }
            }
        }
        return all;
    }

    private Map<String, VectorEntry> readIndex(Path path, String modelId, String fingerprint) {
        Map<String, VectorEntry> result = new HashMap<>();
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return result;
        }
        try (Stream<String> lines = Files.lines(path, StandardCharsets.UTF_8)) {
            lines.filter(line -> !line.isBlank()).forEach(line -> {
                try {
                    JsonNode node = mapper.readTree(line);
                    if (node.path("version").asInt() != INDEX_VERSION
                            || !modelId.equals(node.path("modelId").asText())
                            || !fingerprint.equals(node.path("modelFingerprint").asText())) {
                        return;
                    }
                    ArrayNode values = (ArrayNode) node.path("vector");
                    float[] vector = new float[values.size()];
                    for (int i = 0; i < vector.length; i++) {
                        vector[i] = (float) values.get(i).asDouble();
                    }
                    validateVector(vector);
                    String key = node.path("key").asText();
                    result.put(key, new VectorEntry(key,
                            node.path("contentHash").asText(), vector));
                } catch (Exception ignored) {
                    // A stale/corrupt row is recomputed from the current chunk.
                }
            });
        } catch (IOException ignored) {
            // The index is a cache; unreadable caches are rebuilt.
        }
        return result;
    }

    private void writeIndex(Path path, String modelId, String fingerprint,
                            Iterable<VectorEntry> entries)
            throws IOException {
        Files.createDirectories(path.getParent());
        if (Files.isSymbolicLink(path)) {
            throw new IOException("Refusing to replace a symbolic-link semantic index: " + path);
        }
        Path temporary = Files.createTempFile(path.getParent(), ".semantic-index-", ".tmp");
        try {
            try (BufferedWriter writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                for (VectorEntry entry : entries) {
                    ObjectNode row = mapper.createObjectNode();
                    row.put("version", INDEX_VERSION);
                    row.put("modelId", modelId);
                    row.put("modelFingerprint", fingerprint);
                    row.put("key", entry.key());
                    row.put("contentHash", entry.contentHash());
                    ArrayNode vector = row.putArray("vector");
                    for (float value : entry.vector()) {
                        vector.add(value);
                    }
                    writer.write(mapper.writeValueAsString(row));
                    writer.newLine();
                }
            }
            try {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private List<Hit> hybridHits(List<Chunk> chunks, Map<String, VectorEntry> vectors,
                                 float[] queryVector, String query, int limit) {
        double[] lexicalScores = bm25Scores(chunks, query);
        double maxLexical = 0.0;
        for (double score : lexicalScores) {
            maxLexical = Math.max(maxLexical, score);
        }
        List<Hit> hits = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            Chunk chunk = chunks.get(i);
            VectorEntry vector = vectors.get(chunk.knowledgeBase() + "\u0000" + chunk.key());
            if (vector == null) {
                continue;
            }
            double lexical = lexicalScores[i];
            double semantic = Math.max(0.0, cosine(queryVector, vector.vector()));
            double lexicalNormalized = maxLexical <= 0.0 ? 0.0 : lexical / maxLexical;
            hits.add(new Hit(chunk, 0.85 * semantic + 0.15 * lexicalNormalized,
                    semantic, lexical));
        }
        return limit(hits, limit);
    }

    private List<Hit> lexicalHits(List<Chunk> chunks, String query, int limit) {
        double[] lexicalScores = bm25Scores(chunks, query);
        List<Hit> hits = new ArrayList<>();
        double max = 0.0;
        for (int i = 0; i < chunks.size(); i++) {
            double lexical = lexicalScores[i];
            if (lexical > 0.0) {
                max = Math.max(max, lexical);
                hits.add(new Hit(chunks.get(i), lexical, 0.0, lexical));
            }
        }
        double denominator = max <= 0.0 ? 1.0 : max;
        List<Hit> normalized = hits.stream()
                .map(hit -> new Hit(hit.chunk(), hit.lexicalScore() / denominator,
                        0.0, hit.lexicalScore()))
                .toList();
        return limit(normalized, limit);
    }

    private List<Hit> limit(List<Hit> hits, int requestedLimit) {
        hits = new ArrayList<>(hits);
        hits.sort(Comparator.comparingDouble(Hit::score).reversed()
                .thenComparing(hit -> hit.chunk().source())
                .thenComparing(hit -> hit.chunk().chunkId()));
        int bounded = Math.min(50, Math.max(1, requestedLimit));
        return hits.size() > bounded ? new ArrayList<>(hits.subList(0, bounded)) : hits;
    }

    private ToolResult format(String query, String topic, List<Path> knowledgeBases,
                              List<Hit> hits, String mode, String modelId, String degradedReason) {
        if (hits.isEmpty()) {
            return emptyResult(query, knowledgeBases.size(), mode, degradedReason);
        }
        StringBuilder output = new StringBuilder("Project-local ")
                .append("hybrid".equals(mode) ? "hybrid RAG" : "lexical RAG fallback")
                .append(" results\n\n");
        int index = 0;
        for (Hit hit : hits) {
            index++;
            Chunk chunk = hit.chunk();
            output.append("### ").append(index).append(". ").append(chunk.source())
                    .append(" [").append(chunk.knowledgeBase()).append("] (")
                    .append(String.format(Locale.ROOT, "%.2f", hit.score())).append(")\n")
                    .append("Document: ").append(chunk.documentId())
                    .append(" | Chunk: ").append(chunk.chunkId())
                    .append(chunk.pages().isEmpty() ? "" : " | Pages: " + chunk.pages()).append("\n")
                    .append(chunk.content().strip()).append("\n\n");
        }
        Map<String, Object> metadata = metadata(query, topic, knowledgeBases, hits.size(), mode,
                modelId, degradedReason);
        metadata.put("evidence", hits.stream().map(hit -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("knowledgeBase", hit.chunk().knowledgeBase());
            item.put("source", hit.chunk().source());
            item.put("documentId", hit.chunk().documentId());
            item.put("chunkId", hit.chunk().chunkId());
            item.put("pages", hit.chunk().pages());
            item.put("score", hit.score());
            if (hit.chunk().sourceMetadata() != null) {
                item.put("sourceMetadata", hit.chunk().sourceMetadata());
            }
            return item;
        }).toList());
        return ToolResult.success("knowledge_search: " + query, output.toString().strip(), metadata);
    }

    private ToolResult emptyResult(String query, int baseCount, String mode, String degradedReason) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("query", query);
        metadata.put("resultCount", 0);
        metadata.put("backend", "project-local");
        metadata.put("retrievalMode", mode);
        metadata.put("knowledgeBaseCount", baseCount);
        if (degradedReason != null) {
            metadata.put("degradedReason", degradedReason);
        }
        return ToolResult.success("knowledge_search: " + query,
                "No project-local chunks matched. Knowledge bases searched: " + baseCount + ".",
                metadata);
    }

    private Map<String, Object> metadata(String query, String topic, List<Path> knowledgeBases,
                                         int resultCount, String mode, String modelId,
                                         String degradedReason) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("query", query);
        metadata.put("resultCount", resultCount);
        metadata.put("backend", "project-local");
        metadata.put("retrievalMode", mode);
        metadata.put("knowledgeBases", knowledgeBases.stream()
                .map(path -> path.getFileName().toString()).toList());
        if (topic != null && !topic.isBlank()) metadata.put("topic", topic);
        if (modelId != null) metadata.put("embeddingModel", modelId);
        if (degradedReason != null) metadata.put("degradedReason", degradedReason);
        return metadata;
    }

    private Map<String, String> documentSources(Path path) throws IOException {
        Map<String, String> result = new HashMap<>();
        if (!Files.isRegularFile(path)) return result;
        try (Stream<String> lines = Files.lines(path, StandardCharsets.UTF_8)) {
            lines.filter(line -> !line.isBlank()).forEach(line -> {
                try {
                    JsonNode document = mapper.readTree(line);
                    String id = document.path("documentId").asText("");
                    String source = firstNonBlank(document.path("relativePath").asText(null),
                            document.path("source").asText(null), id, "Unknown");
                    result.put(id, source);
                } catch (Exception ignored) {
                }
            });
        }
        return result;
    }

    private double[] bm25Scores(List<Chunk> chunks, String query) {
        double[] scores = new double[chunks.size()];
        if (chunks.isEmpty()) {
            return scores;
        }
        List<String> terms = queryTerms(query);
        String phrase = query.toLowerCase(Locale.ROOT).strip();
        if (terms.isEmpty() && phrase.length() <= 2) {
            return scores;
        }

        int n = chunks.size();
        List<Map<String, Integer>> docTermFreqs = new ArrayList<>(n);
        String[] normalizedDocs = new String[n];
        int[] docLengths = new int[n];
        long totalLength = 0L;
        for (int i = 0; i < n; i++) {
            String rawContent = chunks.get(i).content();
            String normalized = rawContent.toLowerCase(Locale.ROOT);
            normalizedDocs[i] = normalized;
            Map<String, Integer> tf = new HashMap<>();
            int len = 0;
            for (String token : GraphQueryEngine.tokenizeUnicodeLexical(rawContent)) {
                if (token.isEmpty()) continue;
                len++;
                tf.merge(token, 1, Integer::sum);
            }
            docTermFreqs.add(tf);
            docLengths[i] = len;
            totalLength += len;
        }
        double avgDocLen = totalLength == 0L ? 1.0 : (double) totalLength / n;

        Map<String, Double> idfByTerm = new HashMap<>(terms.size());
        for (String term : terms) {
            int df = 0;
            for (int i = 0; i < n; i++) {
                if (docTermFreqs.get(i).containsKey(term)
                        || (term.length() >= 4 && normalizedDocs[i].contains(term))) {
                    df++;
                }
            }
            // Robertson-Sparck Jones BM25 IDF with a small positive floor so terms appearing in
            // >50% of chunks (e.g. generic "year"/"amount") never drown out rare discriminative
            // terms even on small corpora (N = 2..10), while still allowing all-common queries to match.
            double idf = Math.max(BM25_MIN_IDF, Math.log((n - df + 1.0) / (df + 0.5)));
            idfByTerm.put(term, idf);
        }

        for (int i = 0; i < n; i++) {
            Map<String, Integer> tfMap = docTermFreqs.get(i);
            double normFactor = BM25_K1 * (1.0 - BM25_B + BM25_B * (docLengths[i] / avgDocLen));
            double score = 0.0;
            for (String term : terms) {
                double idf = idfByTerm.getOrDefault(term, 0.0);
                int exactTf = tfMap.getOrDefault(term, 0);
                if (exactTf > 0) {
                    score += idf * ((exactTf * (BM25_K1 + 1.0)) / (exactTf + normFactor));
                } else if (term.length() >= 4 && normalizedDocs[i].contains(term)) {
                    // Mild partial credit for morphological variants or identifier substrings (e.g. CamelCase)
                    score += 0.35 * idf * ((1.0 * (BM25_K1 + 1.0)) / (1.0 + normFactor));
                }
            }
            if (phrase.length() > 2 && normalizedDocs[i].contains(phrase)) {
                score += 2.0;
            }
            scores[i] = score;
        }
        return scores;
    }

    private List<String> queryTerms(String query) {
        LinkedHashSet<String> all = new LinkedHashSet<>();
        LinkedHashSet<String> filtered = new LinkedHashSet<>();
        for (String term : GraphQueryEngine.tokenizeUnicodeLexical(query)) {
            if (term.length() > 1) {
                all.add(term);
                if (!STOPWORDS.contains(term)) {
                    filtered.add(term);
                }
            }
        }
        return new ArrayList<>(filtered.isEmpty() ? all : filtered);
    }

    private static float[] singleEmbedding(List<float[]> embeddings) throws IOException {
        if (embeddings.size() != 1) {
            throw new IOException("Embedding subprocess did not return one query vector");
        }
        float[] vector = embeddings.get(0);
        validateVector(vector);
        return vector;
    }

    private static void validateVector(float[] vector) throws IOException {
        if (vector == null || vector.length == 0) throw new IOException("Empty embedding vector");
        for (float value : vector) {
            if (!Float.isFinite(value)) throw new IOException("Non-finite embedding vector");
        }
    }

    private static double cosine(float[] left, float[] right) {
        if (left.length != right.length) return 0.0;
        double dot = 0.0;
        double leftNorm = 0.0;
        double rightNorm = 0.0;
        for (int i = 0; i < left.length; i++) {
            dot += left[i] * right[i];
            leftNorm += left[i] * left[i];
            rightNorm += right[i] * right[i];
        }
        return leftNorm == 0.0 || rightNorm == 0.0
                ? 0.0 : dot / Math.sqrt(leftNorm * rightNorm);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private static String attribute(GraphEntity entity, String... keys) {
        if (entity == null || entity.attributes() == null) return null;
        String direct = attribute(entity.attributes(), keys);
        if (direct != null) return direct;
        Object storeValue = entity.attributes().get("kompile.store");
        if (storeValue instanceof Map<?, ?> store) {
            String stored = attribute(store, keys);
            if (stored != null) return stored;
            Object metadataValue = store.get("metadata");
            if (metadataValue instanceof Map<?, ?> metadata) {
                return attribute(metadata, keys);
            }
        }
        return null;
    }

    private static String attribute(Map<?, ?> attributes, String... keys) {
        for (String key : keys) {
            Object value = attributes.get(key);
            if (value != null && !String.valueOf(value).isBlank()) return String.valueOf(value);
        }
        return null;
    }

    private static boolean isContainmentViolation(IOException error) {
        String message = error.getMessage();
        return message != null && (message.contains("symbolic-link crawl artifact")
                || message.contains("Crawl artifact escapes its knowledge base"));
    }

    private static String conciseMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }

    private static Path containedRegularFile(Path directory, String fileName) throws IOException {
        Path candidate = directory.resolve(fileName);
        if (Files.isSymbolicLink(candidate)) {
            throw new IOException("Refusing symbolic-link crawl artifact: " + candidate);
        }
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) return null;
        Path real = candidate.toRealPath();
        if (!real.startsWith(directory)) {
            throw new IOException("Crawl artifact escapes its knowledge base: " + candidate);
        }
        return real;
    }

    private static List<Integer> pages(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        List<Integer> result = new ArrayList<>();
        node.forEach(page -> {
            if (page.isIntegralNumber() && page.canConvertToInt() && page.asInt() > 0
                    && !result.contains(page.asInt())) result.add(page.asInt());
        });
        return List.copyOf(result);
    }

    /**
     * Converts a {@code sourceMetadata} JSON object (as written on a chunks.jsonl row by the
     * connector-aware crawl pipeline) into a plain map. Returns null when the field is absent,
     * null, or not an object, so callers can treat "no metadata" and "empty metadata" the same
     * way older knowledge bases (crawled before this field existed) already are.
     */
    private Map<String, Object> sourceMetadata(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isObject()) return null;
        Map<String, Object> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            if (!entry.getValue().isNull()) {
                result.put(entry.getKey(), mapper.convertValue(entry.getValue(), Object.class));
            }
        });
        return result.isEmpty() ? null : result;
    }

    /**
     * Recovers a {@code sourceMetadata} map from a portable graph's CHUNK/SNIPPET entity
     * attributes (see {@link #loadGraphChunks}). Attribute values round-trip as {@code Map} once
     * read back from a {@code .kgraph} archive, so no JSON parsing is needed here.
     */
    private Map<String, Object> asMetadataMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) return null;
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private record Chunk(Path directory, String knowledgeBase, String source, String documentId,
                         String chunkId, String key, String content, String contentHash, List<Integer> pages,
                         Map<String, Object> sourceMetadata) {
    }

    private record VectorEntry(String key, String contentHash, float[] vector) {
    }

    private record Hit(Chunk chunk, double score, double semanticScore, double lexicalScore) {
    }
}
