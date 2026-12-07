/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.crawl.graph;

import ai.kompile.core.agent.CliAgentRunner;
import ai.kompile.core.crawl.graph.GraphExtractionConfig;
import ai.kompile.core.crawl.graph.LocalServingBackend;
import ai.kompile.core.crawl.graph.NativeChatCompletion;
import ai.kompile.core.crawl.graph.ProcessingRouteConfig;
import ai.kompile.core.crawl.graph.UnifiedCrawlJob;
import ai.kompile.core.crawl.graph.UnifiedCrawlRequest;
import ai.kompile.core.embeddings.EmbeddingModel;
import ai.kompile.core.graphrag.model.Graph;
import ai.kompile.core.graphrag.model.schema.GraphSchema;
import org.springframework.ai.document.Document;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * UI-independent entry point for the production unified-corpus graph extractor.
 *
 * <p>The scheduled/UI crawl continues to own source scheduling, progress persistence, and its
 * parallel batch lifecycle. Local tools can use this facade after preparing folder-scoped chunks,
     * supplying their own CLI-agent, native-text-chat or serving-subprocess bridges. Both paths execute the
 * same {@link GraphExtractionOrchestrator} and {@link CrawlLlmDispatcher} rather than maintaining a
 * second semantic extraction implementation.</p>
 */
public final class HeadlessUnifiedCorpusExtractor implements AutoCloseable {

    private final CrawlLlmDispatcher llmDispatcher;
    private final NativeChatCompletion nativeChatCompletion;
    private final GraphExtractionOrchestrator orchestrator;
    private final PipelineStepTracker pipelineStepTracker;
    private final ExecutorService extractionPool;
    private final List<UnifiedCrawlJob.LlmCallRecord> llmCalls =
            Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> traceEvents =
            Collections.synchronizedList(new ArrayList<>());
    private final AtomicReference<UnifiedCrawlJob> activeJob = new AtomicReference<>();
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    public HeadlessUnifiedCorpusExtractor(CliAgentRunner cliAgentRunner) {
        this(cliAgentRunner, null, Math.max(1, Math.min(4,
                Runtime.getRuntime().availableProcessors())));
    }

    public HeadlessUnifiedCorpusExtractor(CliAgentRunner cliAgentRunner,
                                          LocalServingBackend localServingBackend,
                                          int parallelism) {
        this(cliAgentRunner, localServingBackend, parallelism, null, null);
    }

    public HeadlessUnifiedCorpusExtractor(
            CliAgentRunner cliAgentRunner,
            LocalServingBackend localServingBackend,
            int parallelism,
            Consumer<UnifiedCrawlJob.LlmCallRecord> llmCallSink,
            Consumer<Map<String, Object>> extractionTraceSink) {
        this(cliAgentRunner, localServingBackend, null, null, parallelism,
                llmCallSink, extractionTraceSink);
    }

    public HeadlessUnifiedCorpusExtractor(
            CliAgentRunner cliAgentRunner,
            LocalServingBackend localServingBackend,
            EmbeddingModel topicEmbeddingModel,
            Function<String, String> languageDetector,
            int parallelism,
            Consumer<UnifiedCrawlJob.LlmCallRecord> llmCallSink,
            Consumer<Map<String, Object>> extractionTraceSink) {
        this(cliAgentRunner, localServingBackend, null, topicEmbeddingModel, languageDetector,
                parallelism, llmCallSink, extractionTraceSink);
    }

    public HeadlessUnifiedCorpusExtractor(
            CliAgentRunner cliAgentRunner,
            LocalServingBackend localServingBackend,
            NativeChatCompletion nativeChatCompletion,
            EmbeddingModel topicEmbeddingModel,
            Function<String, String> languageDetector,
            int parallelism,
            Consumer<UnifiedCrawlJob.LlmCallRecord> llmCallSink,
            Consumer<Map<String, Object>> extractionTraceSink) {
        if (cliAgentRunner == null && localServingBackend == null && nativeChatCompletion == null) {
            throw new IllegalArgumentException(
                    "A CLI-agent runner, local serving backend or native chat bridge is required for headless extraction");
        }
        int effectiveParallelism = Math.max(1, parallelism);
        CrawlDocumentTracker documentTracker = new CrawlDocumentTracker();
        GraphPersistenceHelper persistenceHelper = new GraphPersistenceHelper();
        persistenceHelper.documentTracker = documentTracker;

        this.nativeChatCompletion = nativeChatCompletion;
        this.llmDispatcher = new CrawlLlmDispatcher(cliAgentRunner, localServingBackend, nativeChatCompletion);
        this.llmDispatcher.setLlmCallObserver(record -> {
            llmCalls.add(record);
            if (llmCallSink != null) {
                try {
                    llmCallSink.accept(record);
                } catch (RuntimeException ignored) {
                    // Audit persistence must not alter extraction behavior.
                }
            }
        });
        this.pipelineStepTracker = new PipelineStepTracker();
        this.orchestrator = new GraphExtractionOrchestrator();
        this.orchestrator.graphPersistenceHelper = persistenceHelper;
        this.orchestrator.documentTracker = documentTracker;
        this.orchestrator.llmDispatcher = llmDispatcher;
        this.orchestrator.extractionTraceSink = event -> {
            traceEvents.add(event);
            if (extractionTraceSink != null) {
                try {
                    extractionTraceSink.accept(event);
                } catch (RuntimeException ignored) {
                    // Audit persistence must not alter extraction behavior.
                }
            }
        };
        this.orchestrator.corpusSchemaUnifier = new CorpusSchemaUnifier();
        if (topicEmbeddingModel != null) {
            this.orchestrator.corpusTopicModel =
                    new CorpusTopicModel(topicEmbeddingModel, languageDetector);
        }
        this.orchestrator.memoryMonitor = new CrawlMemoryMonitor();
        this.orchestrator.pipelineStepTracker = pipelineStepTracker;
        this.orchestrator.retainResultGraph = true;
        this.orchestrator.graphExtractionParallelism = effectiveParallelism;
        this.orchestrator.graphExtractionRemoteParallelism = effectiveParallelism;
        this.extractionPool = Executors.newFixedThreadPool(effectiveParallelism, runnable -> {
            Thread thread = new Thread(runnable, "headless-crawl-extraction");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Enable durable chunk-level checkpointing at a project-scoped file so interrupted or failed
     * local crawls skip already-extracted chunks when retried with the same extraction config.
     */
    public HeadlessUnifiedCorpusExtractor setCheckpointFile(Path checkpointFile) {
        this.orchestrator.graphExtractionCheckpointStore = checkpointFile == null
                ? null : new GraphExtractionCheckpointStore(checkpointFile);
        return this;
    }

    /**
     * Cooperatively and preemptively cancel an in-flight local extraction. Transitions the inner
     * {@link UnifiedCrawlJob} to {@code CANCELLING}, cancels in-flight LLM futures for this job,
     * and interrupts pooled extraction workers.
     */
    public void cancel() {
        cancelled.set(true);
        UnifiedCrawlJob job = activeJob.get();
        if (job != null) {
            UnifiedCrawlJob.Status current;
            do {
                current = job.getStatus().get();
                if (current == UnifiedCrawlJob.Status.COMPLETED
                        || current == UnifiedCrawlJob.Status.FAILED
                        || current == UnifiedCrawlJob.Status.CANCELLED
                        || current == UnifiedCrawlJob.Status.CANCELLING) {
                    break;
                }
            } while (!job.getStatus().compareAndSet(current, UnifiedCrawlJob.Status.CANCELLING));
            llmDispatcher.cancelActiveCalls(job.getJobId());
        }
        extractionPool.shutdownNow();
    }

    /**
     * Extract a semantic graph from already loaded/chunked corpus documents.
     */
    public Result extract(List<Document> documents,
                          GraphExtractionConfig graphExtraction,
                          ProcessingRouteConfig processingRoute,
                          String jobId,
                          Long factSheetId) {
        return extract(documents, graphExtraction, processingRoute, null, jobId, factSheetId);
    }

    public Result extract(List<Document> documents,
                          GraphExtractionConfig graphExtraction,
                          ProcessingRouteConfig processingRoute,
                          UnifiedCrawlRequest.RuntimeConfig runtimeConfig,
                          String jobId,
                          Long factSheetId) {
        return extract(documents, graphExtraction, processingRoute, runtimeConfig,
                2, jobId, factSheetId);
    }

    public Result extract(List<Document> documents,
                          GraphExtractionConfig graphExtraction,
                          ProcessingRouteConfig processingRoute,
                          UnifiedCrawlRequest.RuntimeConfig runtimeConfig,
                          int maxValidationRetries,
                          String jobId,
                          Long factSheetId) {
        return extract(documents, graphExtraction, processingRoute, runtimeConfig,
                maxValidationRetries, jobId, factSheetId, null);
    }

    /**
     * Extract with an optional schema seed loaded from the previous project-local graph archive.
     * The seed is passed separately from the caller's configuration so the caller object remains
     * untouched and an explicit configured schema keeps precedence over the implicit seed.
     */
    public Result extract(List<Document> documents,
                          GraphExtractionConfig graphExtraction,
                          ProcessingRouteConfig processingRoute,
                          UnifiedCrawlRequest.RuntimeConfig runtimeConfig,
                          int maxValidationRetries,
                          String jobId,
                          Long factSheetId,
                          GraphSchema persistedSchemaSeed) {
        List<Document> corpus = List.copyOf(Objects.requireNonNull(documents, "documents"));
        llmCalls.clear();
        traceEvents.clear();
        GraphExtractionConfig extractionConfig = graphExtraction != null
                ? graphExtraction : GraphExtractionConfig.builder().build();
        if (ProcessingRouteConfig.isNativeChatProvider(extractionConfig.getLlmProvider())) {
            processingRoute = ProcessingRouteConfig.nativeChatRoute(
                    extractionConfig.getLlmProvider(), extractionConfig.getModelName(),
                    extractionConfig.getThinking());
        }
        ProcessingRouteConfig.ProcessingBackend selectedBackend = null;
        if (processingRoute != null && processingRoute.getBackends() != null) {
            var candidates = processingRoute.getBackends().stream().filter(Objects::nonNull)
                    .filter(ProcessingRouteConfig.ProcessingBackend::isEnabled)
                    .filter(backend -> backend.getType() == ProcessingRouteConfig.ProcessingBackendType.CHAT_MODEL
                            || backend.getCapabilities() == null || backend.getCapabilities().isEmpty()
                            || backend.getCapabilities().contains("llm"))
                    .sorted(Comparator.comparingInt(ProcessingRouteConfig.ProcessingBackend::getPriority));
            if (!processingRoute.isFallbackEnabled()) candidates = candidates.limit(1);
            selectedBackend = candidates.findFirst().orElse(null);
        }
        boolean nativeChat = selectedBackend != null
                && selectedBackend.getType() == ProcessingRouteConfig.ProcessingBackendType.CHAT_MODEL;
        boolean nativeStructuredChat = false;
        if (nativeChat && nativeChatCompletion != null) {
            String provider = selectedBackend.getProvider();
            String model = selectedBackend.getModelName();
            String thinking = selectedBackend.getThinking();
            try {
                nativeStructuredChat = nativeChatCompletion.supportsStructuredChat(provider, model, thinking);
            } catch (RuntimeException capabilityFailure) {
                throw new IllegalStateException("CHAT_MODEL structured JSON capability check failed for the selected provider/model",
                        capabilityFailure);
            }
        }
        llmDispatcher.setNativeStructuredChat(nativeStructuredChat);
        llmDispatcher.setTextOnlyRoute(nativeChat && !nativeStructuredChat);
        if (nativeChat && !nativeStructuredChat
                && orchestrator.shouldDeriveCorpusSchema(extractionConfig)) {
            throw new IllegalStateException("CHAT_MODEL selected for corpus extraction does not support the validated JSON-schema prepass; "
                    + "select a provider/model with json_schema capability or configure an authoritative strict schema");
        }
        String effectiveJobId = jobId == null || jobId.isBlank()
                ? "local-" + UUID.randomUUID() : jobId;

        UnifiedCrawlRequest request = UnifiedCrawlRequest.builder()
                .name("Headless local corpus extraction")
                .factSheetId(factSheetId)
                .graphExtraction(extractionConfig)
                .processingRoute(processingRoute)
                .runtimeConfig(runtimeConfig)
                .maxValidationRetries(Math.max(0, maxValidationRetries))
                .build();
        UnifiedCrawlJob job = UnifiedCrawlJob.builder()
                .jobId(effectiveJobId)
                .request(request)
                .status(new AtomicReference<>(UnifiedCrawlJob.Status.RUNNING))
                .startedAt(Instant.now())
                .build();
        job.getDocumentsDiscovered().set(corpus.size());
        job.getDocumentsLoaded().set(corpus.size());
        job.getChunksCreated().set(corpus.size());
        pipelineStepTracker.initializePipelineSteps(job);
        applyRuntimeConfig(runtimeConfig);

        Graph graph = Graph.builder()
                .id("headless:" + effectiveJobId)
                .name("Headless local corpus graph")
                .factSheetId(factSheetId)
                .build();
        activeJob.set(job);
        try {
            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                job.getStatus().set(UnifiedCrawlJob.Status.CANCELLED);
                job.setCompletedAt(Instant.now());
                return new Result(
                        graph,
                        List.of("Local corpus extraction cancelled"),
                        0,
                        0,
                        true,
                        snapshotList(llmCalls),
                        snapshotList(traceEvents),
                        job.getFrozenGraphSchema(),
                        GraphSchemaMetadataProjector.schemaFingerprint(job.getFrozenGraphSchema()));
            }
            orchestrator.extractGraphFromDocuments(
                    corpus, extractionConfig, graph, job, extractionPool, persistedSchemaSeed);
        } finally {
            activeJob.compareAndSet(job, null);
            llmDispatcher.cancelActiveCalls(effectiveJobId);
        }

        if (cancelled.get() || job.isCancellationRequested() || Thread.currentThread().isInterrupted()) {
            job.getStatus().set(UnifiedCrawlJob.Status.CANCELLED);
            job.setCompletedAt(Instant.now());
            List<String> errors = new ArrayList<>(job.getErrors());
            if (errors.isEmpty()) {
                errors.add("Local corpus extraction cancelled");
            }
            return new Result(
                    graph,
                    List.copyOf(errors),
                    job.getGraphChunksProcessed().get(),
                    job.getGraphExtractionParseFailures().get(),
                    true,
                    snapshotList(llmCalls),
                    snapshotList(traceEvents),
                    job.getFrozenGraphSchema(),
                    GraphSchemaMetadataProjector.schemaFingerprint(job.getFrozenGraphSchema()));
        }

        llmDispatcher.throwIfServingFailed();
        boolean failed = job.getErrorCount().get() > 0
                || job.getGraphExtractionParseFailures().get() > 0;
        job.getStatus().set(failed
                ? UnifiedCrawlJob.Status.FAILED : UnifiedCrawlJob.Status.COMPLETED);
        job.setCompletedAt(Instant.now());
        return new Result(
                graph,
                List.copyOf(job.getErrors()),
                job.getGraphChunksProcessed().get(),
                job.getGraphExtractionParseFailures().get(),
                failed,
                snapshotList(llmCalls),
                snapshotList(traceEvents),
                job.getFrozenGraphSchema(),
                GraphSchemaMetadataProjector.schemaFingerprint(job.getFrozenGraphSchema()));
    }

    private static <T> List<T> snapshotList(List<T> synchronizedList) {
        synchronized (synchronizedList) {
            return List.copyOf(synchronizedList);
        }
    }

    private void applyRuntimeConfig(UnifiedCrawlRequest.RuntimeConfig config) {
        if (config == null) return;
        if (config.getLlmCallTimeoutSeconds() != null) {
            llmDispatcher.setLlmCallTimeoutSeconds(config.getLlmCallTimeoutSeconds());
        }
        if (config.getGraphExtractionParallelism() != null) {
            orchestrator.graphExtractionParallelism = clampParallelism(
                    config.getGraphExtractionParallelism());
        }
        if (config.getGraphExtractionRemoteParallelism() != null) {
            orchestrator.graphExtractionRemoteParallelism = clampParallelism(
                    config.getGraphExtractionRemoteParallelism());
        }
        if (config.getGraphExtractionBatchSize() != null) {
            orchestrator.graphExtractionBatchSize = Math.max(1,
                    config.getGraphExtractionBatchSize());
        }
        if (config.getGraphExtractionTargetCharsPerBatch() != null) {
            orchestrator.graphExtractionTargetCharsPerBatch = Math.max(1,
                    config.getGraphExtractionTargetCharsPerBatch());
        }
        if (config.getGraphExtractionMaxItemsPerBatch() != null) {
            orchestrator.graphExtractionMaxItemsPerBatch = Math.max(1,
                    config.getGraphExtractionMaxItemsPerBatch());
        }
        if (config.getGraphExtractionBatchTimeoutSeconds() != null) {
            orchestrator.graphExtractionBatchTimeoutSeconds = Math.max(1,
                    config.getGraphExtractionBatchTimeoutSeconds());
        }
        if (config.getCostSortChunks() != null) {
            orchestrator.costSortChunks = config.getCostSortChunks();
        }
    }

    private int clampParallelism(int value) {
        return Math.max(1, Math.min(32, value));
    }

    @Override
    public void close() {
        extractionPool.shutdownNow();
        llmDispatcher.shutdownLlmTimeoutExecutor();
    }

    public record Result(Graph graph,
                         List<String> errors,
                         int chunksProcessed,
                         int parseFailures,
                         boolean failed,
                         List<UnifiedCrawlJob.LlmCallRecord> llmCalls,
                         List<Map<String, Object>> traceEvents,
                         GraphSchema canonicalGraphSchema,
                         String schemaFingerprint) {
        /** Backward-compatible constructor for integrations compiled against the original result. */
        public Result(Graph graph,
                      List<String> errors,
                      int chunksProcessed,
                      int parseFailures,
                      boolean failed,
                      List<UnifiedCrawlJob.LlmCallRecord> llmCalls,
                      List<Map<String, Object>> traceEvents) {
            this(graph, errors, chunksProcessed, parseFailures, failed, llmCalls, traceEvents,
                    null, null);
        }
    }
}
