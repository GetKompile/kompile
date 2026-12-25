/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.project.LocalCorpusPublication;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalProjectRagSearchTest {
    private final ObjectMapper mapper = JsonUtils.standardMapper();

    @TempDir
    Path projectRoot;

    @Test
    void semanticSearchFindsMeaningWithoutLexicalOverlapAndReusesPersistedVectors()
            throws Exception {
        Path knowledgeBase = writeKnowledgeBase();
        FakeEmbeddingRuntime embedding = new FakeEmbeddingRuntime();
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> {
                    assertEquals(projectRoot.toAbsolutePath().normalize(), root);
                    return embedding;
                });

        ToolResult first = search.search(projectRoot, List.of(knowledgeBase),
                "automobile upkeep", null, 1);

        assertFalse(first.isError(), first.getOutput());
        assertEquals("hybrid", first.getMetadata().get("retrievalMode"));
        assertEquals("test-encoder", first.getMetadata().get("embeddingModel"));
        assertTrue(first.getOutput().contains("Vehicle maintenance schedule"), first.getOutput());
        assertFalse(first.getOutput().contains("Bread baking guide"), first.getOutput());
        assertTrue(Files.isRegularFile(knowledgeBase.resolve("semantic-index.jsonl")));
        assertEquals(3, embedding.embeddedTexts.size(), "two chunks plus one query");

        ToolResult second = search.search(projectRoot, List.of(knowledgeBase),
                "automobile upkeep", null, 1);

        assertFalse(second.isError(), second.getOutput());
        assertEquals(4, embedding.embeddedTexts.size(),
                "the second search should embed only the query, not cached chunks");
    }

    @Test
    void unavailableLocalEncoderDegradesToLexicalSearchWithoutLeavingTheFolder()
            throws Exception {
        Path knowledgeBase = writeKnowledgeBase();
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> {
                    throw new IllegalStateException("local encoder is not materialized");
                });

        ToolResult result = search.search(projectRoot, List.of(knowledgeBase),
                "bread", null, 5);

        assertFalse(result.isError(), result.getOutput());
        assertEquals("lexical-fallback", result.getMetadata().get("retrievalMode"));
        assertEquals("local encoder is not materialized",
                result.getMetadata().get("degradedReason"));
        assertTrue(result.getOutput().contains("Bread baking guide"), result.getOutput());
        assertFalse(Files.exists(knowledgeBase.resolve("semantic-index.jsonl")));
    }

    @Test
    void importedKgraphChunksRemainSearchableWithoutCrawlJsonlCompanions() throws Exception {
        Path directory = Files.createDirectories(projectRoot.resolve("data/crawls/imported-kb"));
        UnifiedGraph graph = new UnifiedGraph().graphId("imported");
        graph.addEntity(GraphEntity.builder("document:service")
                .type("DOCUMENT")
                .label("ImportedService.java")
                .attribute("documentId", "service")
                .attribute("relativePath", "src/ImportedService.java")
                .build());
        graph.addEntity(GraphEntity.builder("chunk:service-1")
                .type("CHUNK")
                .label("portable graph search")
                .attribute("documentId", "service")
                .attribute("chunkId", "service-1")
                .attribute("pages", List.of(2, 4))
                .attribute("content", "Imported service exposes portable graph search")
                .build());
        graph.addRelation("has-chunk", "document:service", "chunk:service-1", "HAS_CHUNK", 1.0);
        graph.save(directory.resolve("graph.kgraph"));

        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> {
                    throw new IllegalStateException("local encoder is not materialized");
                });
        ToolResult result = search.search(projectRoot, List.of(directory),
                "portable graph", null, 5);

        assertFalse(result.isError(), result.getOutput());
        assertEquals("lexical-fallback", result.getMetadata().get("retrievalMode"));
        assertTrue(result.getOutput().contains("src/ImportedService.java"), result.getOutput());
        assertTrue(result.getOutput().contains("Document: service | Chunk: service-1"));
        JsonNode citations = mapper.valueToTree(result.getMetadata().get("evidence"));
        assertEquals("service-1", citations.get(0).path("chunkId").asText());
        assertEquals("src/ImportedService.java", citations.get(0).path("source").asText());
        assertEquals("imported-kb", citations.get(0).path("knowledgeBase").asText());
        assertEquals(mapper.readTree("[2,4]"), citations.get(0).path("pages"));
        assertTrue(result.getOutput().contains("Pages: [2, 4]"));
        assertTrue(result.getOutput().contains("Imported service exposes portable graph search"),
                result.getOutput());
    }

    @Test
    void graphOnlyEvidenceIsScopedAndReflectsRemovedRelations() throws Exception {
        Path selected = Files.createDirectories(projectRoot.resolve("data/crawls/selected"));
        Path other = Files.createDirectories(projectRoot.resolve("data/crawls/other"));
        UnifiedGraph graph = new UnifiedGraph().graphId("selected");
        graph.addEntity(GraphEntity.builder("service").type("CLASS").label("AuthService").build());
        graph.addEntity(GraphEntity.builder("cache").type("CLASS").label("TokenCache").build());
        graph.addRelation("dependency", "service", "cache", "DEPENDS_ON", 0.8);
        graph.saveCompact(selected.resolve("graph.kgraph"));
        new UnifiedGraph().graphId("other").addEntity("secret", "CLASS", "AuthService secret")
                .saveCompact(other.resolve("graph.kgraph"));
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> { throw new IllegalStateException("no encoder needed"); });
        ToolResult first = search.search(projectRoot, List.of(selected), "AuthService", null, 5);
        assertFalse(first.isError(), first.getOutput());
        JsonNode evidence = mapper.valueToTree(first.getMetadata().get("graphEvidence"));
        assertEquals(1, evidence.size());
        assertEquals("selected", evidence.get(0).path("knowledgeBase").asText());
        assertEquals("DEPENDS_ON", evidence.get(0).path("relations").get(0).path("type").asText());
        assertFalse(evidence.get(0).path("verificationPerformed").asBoolean());
        assertFalse(first.getOutput().contains("secret"));
        Files.writeString(selected.resolve("chunks.jsonl"), """
                {"documentId":"manual","chunkId":"manual-1","text":"AuthService manual passage","pages":[3]}
                """);
        ToolResult combined = search.search(projectRoot, List.of(selected), "AuthService", null, 5);
        assertTrue(combined.getOutput().contains("AuthService manual passage"));
        assertTrue(combined.getOutput().contains("DEPENDS_ON"));
        JsonNode chunkEvidence = mapper.valueToTree(combined.getMetadata().get("evidence"));
        assertEquals(3, chunkEvidence.get(0).path("pages").get(0).asInt());
        graph.removeRelationById("dependency");
        graph.saveCompact(selected.resolve("graph.kgraph"));
        ToolResult second = search.search(projectRoot, List.of(selected), "AuthService", null, 5);
        JsonNode updated = mapper.valueToTree(second.getMetadata().get("graphEvidence"));
        assertTrue(updated.get(0).path("relations").isEmpty());
    }

    @Test
    void corruptOptionalKgraphDoesNotDiscardHealthyKnowledgeBaseResults() throws Exception {
        Path healthy = writeKnowledgeBase();
        Path corrupt = Files.createDirectories(projectRoot.resolve("data/crawls/corrupt-kb"));
        Files.writeString(corrupt.resolve("graph.kgraph"), "not a graph", StandardCharsets.UTF_8);
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> {
                    throw new IllegalStateException("local encoder is not materialized");
                });

        ToolResult result = search.search(projectRoot, List.of(healthy, corrupt), "bread", null, 5);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("Bread baking guide"), result.getOutput());
    }

    @Test
    void rejectsKnowledgeBasesOutsideTheCurrentProjectDirectory() throws Exception {
        Files.createDirectories(projectRoot.resolve("data/crawls"));
        Path outside = Files.createTempDirectory(projectRoot.getParent(), "foreign-kb-");
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> new FakeEmbeddingRuntime());

        ToolResult result = search.search(projectRoot, List.of(outside), "anything", null, 5);

        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("outside the current folder"), result.getOutput());
    }

    @Test
    void topicIsAddedOnlyToTheFolderLocalQueryEmbedding() throws Exception {
        Path knowledgeBase = writeKnowledgeBase();
        FakeEmbeddingRuntime embedding = new FakeEmbeddingRuntime();
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> embedding);

        ToolResult result = search.search(projectRoot, List.of(knowledgeBase),
                "maintenance", "fleet operations", 1);

        assertFalse(result.isError(), result.getOutput());
        assertEquals("fleet operations", result.getMetadata().get("topic"));
        assertTrue(embedding.embeddedTexts.get(embedding.embeddedTexts.size() - 1)
                .contains("Topic: fleet operations"));
    }

    @Test
    void encoderFingerprintChangeInvalidatesPersistedChunkVectors() throws Exception {
        Path knowledgeBase = writeKnowledgeBase();
        FakeEmbeddingRuntime firstEmbedding = new FakeEmbeddingRuntime("fingerprint-a");
        LocalProjectRagSearch firstSearch = new LocalProjectRagSearch(mapper,
                (root, ignored) -> firstEmbedding);
        assertFalse(firstSearch.search(projectRoot, List.of(knowledgeBase),
                "automobile upkeep", null, 1).isError());

        FakeEmbeddingRuntime replacement = new FakeEmbeddingRuntime("fingerprint-b");
        LocalProjectRagSearch secondSearch = new LocalProjectRagSearch(mapper,
                (root, ignored) -> replacement);
        ToolResult result = secondSearch.search(projectRoot, List.of(knowledgeBase),
                "automobile upkeep", null, 1);

        assertFalse(result.isError(), result.getOutput());
        assertEquals(3, replacement.embeddedTexts.size(),
                "changed model artifacts must re-embed two chunks plus the query");
    }

    @Test
    void rejectsSymbolicLinkKnowledgeBaseInsideTheCrawlDirectory() throws Exception {
        Path crawlRoot = Files.createDirectories(projectRoot.resolve("data/crawls"));
        Path foreign = Files.createDirectories(projectRoot.resolve("foreign-kb"));
        Path link = crawlRoot.resolve("linked-kb");
        Files.createSymbolicLink(link, foreign);
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> new FakeEmbeddingRuntime());

        ToolResult result = search.search(projectRoot, List.of(link), "anything", null, 5);

        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("symbolic-link knowledge base"), result.getOutput());
    }

    @Test
    void rejectsSymbolicLinkKgraphFallbackArtifact() throws Exception {
        Path directory = Files.createDirectories(projectRoot.resolve("data/crawls/linked-graph-kb"));
        Path outsideGraph = projectRoot.resolve("outside.kgraph");
        new UnifiedGraph().graphId("outside").save(outsideGraph);
        Files.createSymbolicLink(directory.resolve("graph.kgraph"), outsideGraph);
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> new FakeEmbeddingRuntime());

        ToolResult result = search.search(projectRoot, List.of(directory), "anything", null, 5);

        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("symbolic-link crawl artifact"), result.getOutput());
    }

    @Test
    void searchesImmutableGenerationInsteadOfPartiallyReplacedProjections() throws Exception {
        Path knowledgeBase = writeKnowledgeBase();
        Path generation = writeSyntheticGeneration(knowledgeBase);
        Files.writeString(knowledgeBase.resolve("chunks.jsonl"), "partial compatibility write");
        Files.delete(knowledgeBase.resolve("documents.jsonl"));
        FakeEmbeddingRuntime embedding = new FakeEmbeddingRuntime();
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper, (root, ignored) -> embedding);
        ToolResult result = search.search(projectRoot, List.of(knowledgeBase), "bread", null, 1);
        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("Bread baking guide"), result.getOutput());
        assertTrue(Files.isRegularFile(knowledgeBase.resolve("semantic-index.jsonl")));
        assertFalse(Files.exists(generation.resolve("semantic-index.jsonl")), "immutable generation must not be mutated by vector caching");
    }

    @Test
    void damagedGenerationFailsClosedWithoutEncoderOrProjectionFallback() throws Exception {
        Path knowledgeBase = writeKnowledgeBase();
        Path generation = writeSyntheticGeneration(knowledgeBase);
        Files.writeString(generation.resolve("chunks.jsonl"), "tampered");
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper, (root, ignored) -> {
            throw new AssertionError("encoder must not open for invalid generation");
        });
        ToolResult result = search.search(projectRoot, List.of(knowledgeBase), "bread", null, 5);
        assertTrue(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("Immutable corpus artifact hash mismatch"), result.getOutput());
    }

    @Test
    void damagedReceiptFailsClosedEvenWithHealthyLegacyCorpus() throws Exception {
        Path knowledgeBase = writeKnowledgeBase();
        Path generation = writeSyntheticGeneration(knowledgeBase);
        Files.writeString(generation.resolve("corpus-receipt.json"), "{}");
        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper, (root, ignored) -> new FakeEmbeddingRuntime());
        ToolResult result = search.search(projectRoot, List.of(knowledgeBase), "bread", null, 5);
        assertTrue(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("Corpus receipt hash mismatch"), result.getOutput());
    }

    /** Hand-authored disk fixtures only: does not submit or run a crawl. */
    private Path writeSyntheticGeneration(Path knowledgeBase) throws Exception {
        String id = "gen-" + UUID.randomUUID();
        Path generation = Files.createDirectories(knowledgeBase.resolve("corpus-generations/" + id));
        Files.createDirectory(generation.resolve("markdown"));
        Files.copy(knowledgeBase.resolve("documents.jsonl"), generation.resolve("documents.jsonl"));
        Files.copy(knowledgeBase.resolve("chunks.jsonl"), generation.resolve("chunks.jsonl"));
        Files.writeString(generation.resolve("crawl-result.json"), "{}");
        Files.writeString(generation.resolve("analysis.json"), "{}");
        ObjectNode request = mapper.createObjectNode();
        request.put("corpusUpdate", LocalCorpusPublication.UPDATE);
        request.put("strictSteps", true); request.put("deriveOntology", false);
        request.putObject("reasoningLearning").put("enabled", false);
        request.putObject("embeddingTraining").put("enabled", false);
        request.putArray("steps").add("LOADING").add("MARKDOWN_EXTRACTION").add("CHUNKING").add("LEXICAL_INDEX");
        ObjectNode document = request.putArray("documents").addObject();
        document.put("path", projectRoot.toRealPath().resolve("inputs").toString());
        document.put("sourceType", "DIRECTORY"); document.put("pipelineId", "standard-text");
        document.putArray("includePatterns").add("bread.md");
        ObjectNode receipt = mapper.createObjectNode();
        receipt.put("schema", "kompile-local-corpus-receipt/v1");
        receipt.put("corpusUpdate", LocalCorpusPublication.UPDATE); receipt.put("status", "CORPUS_COMMITTED");
        receipt.put("scope", "LEXICAL_ONLY"); receipt.put("jobId", "synthetic-job");
        receipt.put("projectRoot", projectRoot.toRealPath().toString()); receipt.put("knowledgeBaseId", "local-kb");
        receipt.put("generationId", id);
        receipt.set("submittedRequest", request.deepCopy()); receipt.set("effectiveRequest", request.deepCopy());
        receipt.put("submittedRequestSha256", LocalCorpusPublication.requestDigest(request));
        receipt.put("effectiveRequestSha256", LocalCorpusPublication.requestDigest(request));
        ObjectNode artifacts = receipt.putObject("artifacts");
        for (String name : List.of("documents.jsonl", "chunks.jsonl", "crawl-result.json", "analysis.json")) {
            Path artifact = generation.resolve(name);
            artifacts.put(projectRoot.relativize(artifact).toString(), sha256(Files.readAllBytes(artifact)));
        }
        byte[] bytes = mapper.writeValueAsBytes(receipt);
        Files.write(generation.resolve("corpus-receipt.json"), bytes);
        ObjectNode marker = mapper.createObjectNode();
        marker.put("schema", "kompile-local-corpus-pointer/v1"); marker.put("generationId", id);
        marker.put("jobId", "synthetic-job");
        marker.put("receiptPath", projectRoot.relativize(generation.resolve("corpus-receipt.json")).toString());
        marker.put("receiptSha256", sha256(bytes));
        Files.write(knowledgeBase.resolve("corpus-current.json"), mapper.writeValueAsBytes(marker));
        return generation;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void bm25RanksCompactRareTermTableAboveLongStopwordRichChunks() throws Exception {
        Path directory = Files.createDirectories(projectRoot.resolve("data/crawls/financial-kb"));
        // Long distractor chunks packed with words containing substring stopwords ("in", "the", "for", "was")
        // and generic financial words ("year", "amount") that previously drowned out rare table terms.
        String longPension = ("Defined benefit pension plan obligations in the financial year including "
                + "inflation assumptions, contributions, principal income, information for the other "
                + "regions, remaining amount and indexation within the pension fund. ").repeat(12);
        String compactTable = "| Segment | 2019 | 2018 | 2017 |\n| Sensors | 914 | 918 | 814 |\n| Appliances | 680 | 774 | 676 |";
        Files.writeString(directory.resolve("documents.jsonl"), """
                {"documentId":"pension-1","relativePath":"pension-1.txt"}
                {"documentId":"pension-2","relativePath":"pension-2.txt"}
                {"documentId":"segments","relativePath":"segments.txt"}
                """, StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("chunks.jsonl"),
                mapper.writeValueAsString(mapper.createObjectNode()
                        .put("documentId", "pension-1").put("chunkId", "pension-1#0").put("text", longPension)) + "\n"
                + mapper.writeValueAsString(mapper.createObjectNode()
                        .put("documentId", "pension-2").put("chunkId", "pension-2#0").put("text", longPension)) + "\n"
                + mapper.writeValueAsString(mapper.createObjectNode()
                        .put("documentId", "segments").put("chunkId", "segments#0").put("text", compactTable)) + "\n",
                StandardCharsets.UTF_8);

        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> {
                    throw new IllegalStateException("local encoder is not materialized");
                });

        ToolResult sensors = search.search(projectRoot, List.of(directory),
                "In which year was the amount for Sensors the largest?", null, 1);
        assertFalse(sensors.isError(), sensors.getOutput());
        JsonNode sensorsEvidence = mapper.valueToTree(sensors.getMetadata().get("evidence"));
        assertEquals("segments#0", sensorsEvidence.get(0).path("chunkId").asText(),
                "Rare term 'Sensors' must rank compact table chunk #1 over long stopword-heavy distractors");

        ToolResult appliances = search.search(projectRoot, List.of(directory),
                "What was the change in the amount for Appliances in 2019 from 2018?", null, 1);
        assertFalse(appliances.isError(), appliances.getOutput());
        JsonNode appliancesEvidence = mapper.valueToTree(appliances.getMetadata().get("evidence"));
        assertEquals("segments#0", appliancesEvidence.get(0).path("chunkId").asText(),
                "Rare term 'Appliances' + years must rank compact table chunk #1");
    }

    @Test
    void bm25RetrievesNonLatinMultilingualChunksAcrossArabicThaiJapaneseRussianKorean() throws Exception {
        Path directory = Files.createDirectories(projectRoot.resolve("data/crawls/multilingual-kb"));
        Files.writeString(directory.resolve("documents.jsonl"), """
                {"documentId":"th","relativePath":"th.txt"}
                {"documentId":"ar","relativePath":"ar.txt"}
                {"documentId":"ja","relativePath":"ja.txt"}
                {"documentId":"ru","relativePath":"ru.txt"}
                {"documentId":"ko","relativePath":"ko.txt"}
                """, StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("chunks.jsonl"),
                mapper.writeValueAsString(mapper.createObjectNode()
                        .put("documentId", "th").put("chunkId", "th#0")
                        .put("text", "ปัจจุบันจังหวัดพระนครศรีอยุธยาประกอบด้วย 16 อำเภอ")) + "\n"
                + mapper.writeValueAsString(mapper.createObjectNode()
                        .put("documentId", "ar").put("chunkId", "ar#0")
                        .put("text", "توج منتخب الأوروغواي ببطولة كأس العالم لكرة القدم بطولتين")) + "\n"
                + mapper.writeValueAsString(mapper.createObjectNode()
                        .put("documentId", "ja").put("chunkId", "ja#0")
                        .put("text", "パリはフランス共和国の首都であり最大の都市である")) + "\n"
                + mapper.writeValueAsString(mapper.createObjectNode()
                        .put("documentId", "ru").put("chunkId", "ru#0")
                        .put("text", "Египетский мост в Санкт-Петербурге был построен в 1825—1826 годах")) + "\n"
                + mapper.writeValueAsString(mapper.createObjectNode()
                        .put("documentId", "ko").put("chunkId", "ko#0")
                        .put("text", "이순신 장군은 조선 시대의 위대한 군사령관이었다")) + "\n",
                StandardCharsets.UTF_8);

        LocalProjectRagSearch search = new LocalProjectRagSearch(mapper,
                (root, ignored) -> {
                    throw new IllegalStateException("local encoder is not materialized");
                });

        assertEquals("th#0", mapper.valueToTree(search.search(projectRoot, List.of(directory),
                "อยุธยามีกี่อำเภอ ?", null, 1).getMetadata().get("evidence")).get(0).path("chunkId").asText());
        assertEquals("ar#0", mapper.valueToTree(search.search(projectRoot, List.of(directory),
                "كم عدد مرات فوز الأوروغواي ببطولة كأس العالم؟", null, 1).getMetadata().get("evidence")).get(0).path("chunkId").asText());
        assertEquals("ja#0", mapper.valueToTree(search.search(projectRoot, List.of(directory),
                "フランス共和国の首都はどこですか", null, 1).getMetadata().get("evidence")).get(0).path("chunkId").asText());
        assertEquals("ru#0", mapper.valueToTree(search.search(projectRoot, List.of(directory),
                "Когда был построен Египетский мост?", null, 1).getMetadata().get("evidence")).get(0).path("chunkId").asText());
        assertEquals("ko#0", mapper.valueToTree(search.search(projectRoot, List.of(directory),
                "이순신의 직책은 무엇이었는가?", null, 1).getMetadata().get("evidence")).get(0).path("chunkId").asText());
    }

    private Path writeKnowledgeBase() throws Exception {
        Path directory = Files.createDirectories(projectRoot.resolve("data/crawls/local-kb"));
        Files.writeString(directory.resolve("documents.jsonl"), """
                {"documentId":"vehicle","relativePath":"vehicle.md"}
                {"documentId":"bread","relativePath":"bread.md"}
                """, StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("chunks.jsonl"), """
                {"documentId":"vehicle","chunkId":"vehicle-1","text":"Vehicle maintenance schedule"}
                {"documentId":"bread","chunkId":"bread-1","text":"Bread baking guide"}
                """, StandardCharsets.UTF_8);
        return directory;
    }

    private static final class FakeEmbeddingRuntime
            implements LocalProjectRagSearch.EmbeddingRuntime {
        private final List<String> embeddedTexts = new ArrayList<>();
        private final String fingerprint;

        private FakeEmbeddingRuntime() {
            this("test-fingerprint");
        }

        private FakeEmbeddingRuntime(String fingerprint) {
            this.fingerprint = fingerprint;
        }

        @Override
        public String modelId() {
            return "test-encoder";
        }

        @Override
        public String fingerprint() {
            return fingerprint;
        }

        @Override
        public List<float[]> embedBatch(List<String> texts) {
            embeddedTexts.addAll(texts);
            return texts.stream().map(FakeEmbeddingRuntime::vector).toList();
        }

        private static float[] vector(String text) {
            String normalized = text.toLowerCase();
            if (normalized.contains("automobile") || normalized.contains("vehicle")
                    || normalized.contains("maintenance") || normalized.contains("fleet")) {
                return new float[]{1.0f, 0.0f};
            }
            return new float[]{0.0f, 1.0f};
        }

        @Override
        public void close() {
        }
    }
}
