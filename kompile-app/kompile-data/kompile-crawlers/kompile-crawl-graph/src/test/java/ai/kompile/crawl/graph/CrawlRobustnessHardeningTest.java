/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.crawl.graph;

import ai.kompile.core.crawl.graph.ExtractionMode;
import ai.kompile.core.crawl.graph.GraphExtractionConfig;
import ai.kompile.core.crawl.graph.LocalServingBackend;
import ai.kompile.core.crawl.graph.ProcessingRouteConfig;
import ai.kompile.core.crawl.graph.UnifiedCrawlJob;
import ai.kompile.core.crawl.graph.UnifiedCrawlRequest;
import ai.kompile.core.graphrag.GraphConstants;
import ai.kompile.core.graphrag.model.schema.GraphSchema;
import ai.kompile.core.graphrag.model.schema.NodeType;
import ai.kompile.core.graphrag.model.schema.RelationshipType;
import ai.kompile.core.graphrag.model.schema.SchemaEnforcementMode;
import ai.kompile.core.llm.StructuredChatLanguageModel;
import ai.kompile.core.llm.chat.LLMChat;
import ai.kompile.core.retrievers.RetrievedDoc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests verifying crawl robustness hardening: preemptive cancellation of in-flight LLM calls,
 * project-scoped chunk checkpointing in {@link HeadlessUnifiedCorpusExtractor}, and custom
 * checkpoint file isolation in {@link GraphExtractionCheckpointStore}.
 */
class CrawlRobustnessHardeningTest {

    @TempDir
    Path tempDir;

    @Test
    void cancelActiveCalls_preemptsInFlightLlmFuturePromptlyWithoutTrippingBreaker() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);

        LLMChat llmChat = mock(LLMChat.class);
        LLMChat.ChatClientRequestSpec requestSpec = mock(LLMChat.ChatClientRequestSpec.class);
        LLMChat.CallResponseSpec responseSpec = mock(LLMChat.CallResponseSpec.class);
        when(llmChat.prompt(anyString())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(responseSpec);
        when(responseSpec.content()).thenAnswer(invocation -> {
            entered.countDown();
            try {
                Thread.sleep(30_000L);
            } catch (InterruptedException e) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return "late-response";
        });

        List<UnifiedCrawlJob.LlmCallRecord> recordedCalls = Collections.synchronizedList(new ArrayList<>());
        CrawlLlmDispatcher dispatcher = new CrawlLlmDispatcher(null, null, null);
        dispatcher.llmCallTimeoutSeconds = 30;
        dispatcher.setLlmCallObserver(recordedCalls::add);
        var field = CrawlLlmDispatcher.class.getDeclaredField("llmChat");
        field.setAccessible(true);
        field.set(dispatcher, llmChat);

        ProcessingRouteConfig route = ProcessingRouteConfig.builder()
                .fallbackEnabled(false)
                .backends(List.of(ProcessingRouteConfig.ProcessingBackend.builder()
                        .id("local-chat")
                        .type(ProcessingRouteConfig.ProcessingBackendType.LOCAL_MODEL)
                        .enabled(true)
                        .capabilities(List.of("llm"))
                        .build()))
                .build();
        UnifiedCrawlJob job = UnifiedCrawlJob.builder()
                .jobId("job-cancel-preempt")
                .request(UnifiedCrawlRequest.builder()
                        .name("cancel-preempt")
                        .processingRoute(route)
                        .build())
                .status(new AtomicReference<>(UnifiedCrawlJob.Status.RUNNING))
                .createdAt(Instant.now())
                .build();

        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            long startMs = System.currentTimeMillis();
            Future<String> callFuture = caller.submit(
                    () -> dispatcher.promptWithCapacityFallback("extract", "llm", job));

            assertTrue(entered.await(5, TimeUnit.SECONDS), "LLM call should have entered mock");
            job.getStatus().set(UnifiedCrawlJob.Status.CANCELLING);
            dispatcher.cancelActiveCalls(job.getJobId());

            String response = callFuture.get(5, TimeUnit.SECONDS);
            long elapsedMs = System.currentTimeMillis() - startMs;

            assertNull(response, "Cancelled LLM call must return null");
            assertTrue(elapsedMs < 5_000L, "Cancellation must unwind promptly, took " + elapsedMs + "ms");
            assertTrue(interrupted.await(2, TimeUnit.SECONDS), "In-flight worker thread should be interrupted");
            assertFalse(dispatcher.isBackendOpen("local-chat"),
                    "Cancellation must not open the backend circuit breaker");
            assertTrue(recordedCalls.stream().anyMatch(c -> "CANCELLED".equals(c.getErrorCategory())),
                    "Cancellation must be recorded with CANCELLED error category");
        } finally {
            caller.shutdownNow();
            dispatcher.shutdownLlmTimeoutExecutor();
        }
    }

    @Test
    void checkpointStore_explicitFileIsolatesProjectCheckpoints() {
        Path projectCheckpoint = tempDir.resolve("kb-a/graph-extraction-checkpoints.json");
        GraphExtractionCheckpointStore store = new GraphExtractionCheckpointStore(projectCheckpoint);

        GraphExtractionConfig cfg1 = GraphExtractionConfig.builder()
                .modelName("model-v1")
                .entityTypes(List.of("PERSON"))
                .build();
        GraphExtractionConfig cfg2 = GraphExtractionConfig.builder()
                .modelName("model-v2")
                .entityTypes(List.of("PERSON"))
                .build();
        RetrievedDoc doc1 = RetrievedDoc.builder()
                .id("chunk-1")
                .text("Alice works at Acme.")
                .metadata(Map.of(GraphConstants.META_SOURCE_PATH, "notes.txt", "chunk_id", "chunk-1"))
                .build();
        RetrievedDoc doc2 = RetrievedDoc.builder()
                .id("chunk-2")
                .text("Bob works at Beta.")
                .metadata(Map.of(GraphConstants.META_SOURCE_PATH, "notes.txt", "chunk_id", "chunk-2"))
                .build();

        store.recordCompletedBatch(null, cfg1, List.of(doc1, doc2), "run-1", 2, 1);

        assertTrue(Files.exists(projectCheckpoint), "Checkpoint file should be created at explicit project path");
        assertEquals(Set.of(store.chunkKey(doc1), store.chunkKey(doc2)),
                store.completedChunkKeys(null, cfg1));
        assertEquals(Set.of(), store.completedChunkKeys(null, cfg2),
                "Different config fingerprint must not match old checkpoints");

        store.clearFactSheet(null);
        assertFalse(Files.exists(projectCheckpoint), "Clearing checkpoints must delete the explicit project file");
    }

    @Test
    void headlessExtractor_checkpointFileSkipsCompletedChunksOnRetry() {
        Path checkpointFile = tempDir.resolve("project-kb/graph-extraction-checkpoints.json");
        AtomicInteger calls = new AtomicInteger();

        LocalServingBackend serving = new LocalServingBackend() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public boolean matchesModel(String modelId) {
                return "ckpt-model".equals(modelId);
            }

            @Override
            public boolean supportsStructuredChat() {
                return true;
            }

            @Override
            public StructuredChatLanguageModel.Response generateChat(
                    StructuredChatLanguageModel.Request request, int maxNewTokens) {
                calls.incrementAndGet();
                String tool = request.tools().get(0).name();
                if ("submit_typed_entities".equals(tool)) {
                    return toolResponse(tool, Map.of(
                            "entities", List.of(
                                    Map.of("name", "Alice", "type", "PERSON"),
                                    Map.of("name", "Acme", "type", "COMPANY"))));
                }
                return toolResponse(tool, Map.of(
                        "relations", List.of(
                                Map.of("source", 0, "target", 1, "type", "WORKS_AT"))));
            }

            @Override
            public String generate(String prompt) {
                throw new AssertionError("decomposed extraction must preserve structured chat");
            }
        };

        GraphSchema strictSchema = new GraphSchema(
                List.of(
                        new NodeType("PERSON", "A person.", null),
                        new NodeType("COMPANY", "A company.", null)),
                List.of(new RelationshipType("WORKS_AT", "Employment.", null)),
                List.of("(PERSON)-[:WORKS_AT]->(COMPANY)"));
        GraphExtractionConfig extraction = GraphExtractionConfig.builder()
                .llmProvider("serving")
                .modelName("ckpt-model")
                .standardizedSchema(strictSchema)
                .entityTypes(List.of("PERSON", "COMPANY"))
                .relationshipTypes(List.of("WORKS_AT"))
                .schemaMode(SchemaEnforcementMode.STRICT)
                .extractionMode(ExtractionMode.DECOMPOSED)
                .decomposedPromptTier(GraphExtractionConfig.DecomposedPromptTier.COMPACT)
                .decomposedPassStrategy(
                        GraphExtractionConfig.DecomposedPassStrategy.ENTITIES_THEN_RELATIONS)
                .decomposedBoundNativeProposalArrays(true)
                .entityResolution(false)
                .build();
        ProcessingRouteConfig route = ProcessingRouteConfig.builder()
                .fallbackEnabled(false)
                .servingLaneEnabled(true)
                .backends(List.of(ProcessingRouteConfig.ProcessingBackend.builder()
                        .id("local-serving")
                        .type(ProcessingRouteConfig.ProcessingBackendType.LOCAL_MODEL)
                        .agentName("serving")
                        .modelName("ckpt-model")
                        .capabilities(List.of("llm"))
                        .build()))
                .build();
        List<Document> docs = List.of(new Document(
                "chunk-1",
                "Alice is a person. Acme is a company. Alice works at Acme.",
                Map.of(GraphConstants.META_SOURCE_PATH, "notes.txt")));

        try (HeadlessUnifiedCorpusExtractor first = new HeadlessUnifiedCorpusExtractor(null, serving, 1)
                .setCheckpointFile(checkpointFile)) {
            HeadlessUnifiedCorpusExtractor.Result firstResult = first.extract(
                    docs, extraction, route, "local-ckpt-1", 7L);
            assertFalse(firstResult.failed(), "First run should succeed: " + firstResult.errors());
            assertTrue(calls.get() > 0, "First run should invoke the model");
            assertTrue(Files.exists(checkpointFile), "Checkpoint file should be persisted");
        }

        int callsAfterFirst = calls.get();
        try (HeadlessUnifiedCorpusExtractor retry = new HeadlessUnifiedCorpusExtractor(null, serving, 1)
                .setCheckpointFile(checkpointFile)) {
            HeadlessUnifiedCorpusExtractor.Result retryResult = retry.extract(
                    docs, extraction, route, "local-ckpt-2", 7L);
            assertFalse(retryResult.failed(), "Retry run should succeed: " + retryResult.errors());
            assertEquals(callsAfterFirst, calls.get(),
                    "Retry with identical config and checkpoint file must skip already-extracted chunks");
        }
    }

    @Test
    void headlessExtractor_cancelPreemptsBlockedServingCall() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        LocalServingBackend blockingServing = new LocalServingBackend() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public boolean matchesModel(String modelId) {
                return "block-model".equals(modelId);
            }

            @Override
            public boolean supportsStructuredChat() {
                return true;
            }

            @Override
            public StructuredChatLanguageModel.Response generateChat(
                    StructuredChatLanguageModel.Request request, int maxNewTokens) {
                entered.countDown();
                try {
                    Thread.sleep(30_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return toolResponse(request.tools().get(0).name(), Map.of("entities", List.of()));
            }

            @Override
            public String generate(String prompt) {
                throw new AssertionError("decomposed extraction must preserve structured chat");
            }
        };

        GraphSchema strictSchema = new GraphSchema(
                List.of(new NodeType("PERSON", "A person.", null)),
                List.of(),
                List.of());
        GraphExtractionConfig extraction = GraphExtractionConfig.builder()
                .llmProvider("serving")
                .modelName("block-model")
                .standardizedSchema(strictSchema)
                .entityTypes(List.of("PERSON"))
                .relationshipTypes(List.of())
                .schemaMode(SchemaEnforcementMode.STRICT)
                .extractionMode(ExtractionMode.DECOMPOSED)
                .decomposedPromptTier(GraphExtractionConfig.DecomposedPromptTier.COMPACT)
                .decomposedPassStrategy(
                        GraphExtractionConfig.DecomposedPassStrategy.ENTITIES_THEN_RELATIONS)
                .decomposedBoundNativeProposalArrays(true)
                .entityResolution(false)
                .build();
        ProcessingRouteConfig route = ProcessingRouteConfig.builder()
                .fallbackEnabled(false)
                .servingLaneEnabled(true)
                .backends(List.of(ProcessingRouteConfig.ProcessingBackend.builder()
                        .id("local-serving")
                        .type(ProcessingRouteConfig.ProcessingBackendType.LOCAL_MODEL)
                        .agentName("serving")
                        .modelName("block-model")
                        .capabilities(List.of("llm"))
                        .build()))
                .build();
        List<Document> docs = List.of(new Document(
                "chunk-block",
                "Alice is a person.",
                Map.of(GraphConstants.META_SOURCE_PATH, "notes.txt")));

        ExecutorService runner = Executors.newSingleThreadExecutor();
        try (HeadlessUnifiedCorpusExtractor extractor = new HeadlessUnifiedCorpusExtractor(
                null, blockingServing, 1)) {
            long startMs = System.currentTimeMillis();
            Future<HeadlessUnifiedCorpusExtractor.Result> future = runner.submit(() ->
                    extractor.extract(docs, extraction, route, "local-cancel-test", 9L));

            assertTrue(entered.await(5, TimeUnit.SECONDS), "Extraction should enter serving call");
            extractor.cancel();

            HeadlessUnifiedCorpusExtractor.Result result = future.get(5, TimeUnit.SECONDS);
            long elapsedMs = System.currentTimeMillis() - startMs;

            assertTrue(result.failed(), "Cancelled extraction must be marked failed/cancelled");
            assertTrue(elapsedMs < 5_000L, "Cancel must unwind promptly, took " + elapsedMs + "ms");
        } finally {
            runner.shutdownNow();
        }
    }

    private static StructuredChatLanguageModel.Response toolResponse(
            String tool, Map<String, Object> arguments) {
        return new StructuredChatLanguageModel.Response(
                "<tool_call>", "", "", List.of(),
                List.of(new StructuredChatLanguageModel.ToolCall("call-" + tool, tool, arguments)),
                List.of());
    }
}
