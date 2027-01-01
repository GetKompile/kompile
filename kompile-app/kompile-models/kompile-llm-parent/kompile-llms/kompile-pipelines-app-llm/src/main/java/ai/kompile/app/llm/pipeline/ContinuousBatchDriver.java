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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package ai.kompile.app.llm.pipeline;

import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.eclipse.deeplearning4j.llm.generation.GenerationResult;
import org.eclipse.deeplearning4j.llm.generation.batch.BatchRequestOptions;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchConfig;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchEngine;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchScheduler;
import org.eclipse.deeplearning4j.llm.generation.batch.MultiLoraAdapterRegistry;
import org.eclipse.deeplearning4j.llm.generation.batch.StreamingStopFilter;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.execution.AutoFitAdmissionPlanner;
import org.nd4j.ggml.architecture.ArchitectureConfig;
import org.nd4j.ggml.architecture.ArchitectureRegistry;
import org.nd4j.ggml.architecture.ModelArchitecture;
import org.nd4j.ggml.convert.ConversionOptions;
import org.nd4j.ggml.format.GGMLMetadata;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Thread-safe concurrent serving driver around DL4J's {@link ContinuousBatchEngine}.
 *
 * <p>Multiple HTTP/SSE request threads submit prompts concurrently without serializing on a
 * global lock. A single dedicated engine thread (optionally bound to the model's GPU device)
 * drains pending submissions, executes interleaved chunked prefill and batched paged decode
 * ticks, delivers incremental UTF-8 token deltas, and reclaims individually cancelled slots
 * without disturbing other active streams.</p>
 */
public final class ContinuousBatchDriver implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(ContinuousBatchDriver.class);

    /** Handle returned per submitted stream, supporting independent per-request cancellation. */
    public static final class BatchSubmission {
        private final String submissionId;
        private final CompletableFuture<GenerationResult> future;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final ContinuousBatchDriver owner;
        private volatile int engineRequestId = -1;

        BatchSubmission(String submissionId, ContinuousBatchDriver owner) {
            this.submissionId = submissionId;
            this.owner = owner;
            this.future = new CompletableFuture<>();
        }

        public String submissionId() {
            return submissionId;
        }

        public CompletableFuture<GenerationResult> future() {
            return future;
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        /** Cancel only this stream without affecting other concurrent streams. */
        public boolean cancel() {
            boolean newlyCancelled = cancelled.compareAndSet(false, true);
            int reqId = engineRequestId;
            if (reqId > 0) {
                owner.engine.cancel(reqId);
                owner.signalLoop();
            } else if (newlyCancelled) {
                owner.signalLoop();
            }
            return newlyCancelled || reqId > 0;
        }
    }

    private static final class PendingSubmission {
        final BatchSubmission handle;
        final String prompt;
        final int[] promptTokenIds;
        final int maxNewTokens;
        final SamplingConfig sampling;
        final BatchRequestOptions options;
        final Consumer<String> deltaCallback;

        PendingSubmission(
                BatchSubmission handle,
                String prompt,
                int[] promptTokenIds,
                int maxNewTokens,
                SamplingConfig sampling,
                BatchRequestOptions options,
                Consumer<String> deltaCallback) {
            this.handle = handle;
            this.prompt = prompt;
            this.promptTokenIds = promptTokenIds;
            this.maxNewTokens = maxNewTokens;
            this.sampling = sampling;
            this.options = options != null ? options : BatchRequestOptions.DEFAULT;
            this.deltaCallback = deltaCallback;
        }
    }

    private final ContinuousBatchEngine engine;
    private final Tokenizer tokenizer;
    private final Runnable deviceBinder;
    private final Runnable postDrainHook;
    private final ConcurrentLinkedQueue<PendingSubmission> pendingQueue = new ConcurrentLinkedQueue<>();
    private final Map<String, BatchSubmission> activeSubmissions = new ConcurrentHashMap<>();
    private final ReentrantLock wakeLock = new ReentrantLock();
    private final Condition wakeCondition = wakeLock.newCondition();
    private static final int MAX_CONSECUTIVE_TICK_FAILURES = 16;
    private static final long INITIAL_FAILURE_BACKOFF_MS = 10L;
    private static final long MAX_FAILURE_BACKOFF_MS = 1_000L;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<Throwable> fatalFailure = new AtomicReference<>();
    private final AtomicInteger expectedEngineRequestId = new AtomicInteger(1);
    private final AtomicLong preDispatchCancelled = new AtomicLong(0L);
    private final long idleCoalesceNanos;
    private final Thread loopThread;

    public ContinuousBatchDriver(
            ContinuousBatchEngine engine,
            Tokenizer tokenizer,
            Runnable deviceBinder,
            Runnable postDrainHook,
            String threadName) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.tokenizer = tokenizer;
        this.deviceBinder = deviceBinder;
        this.postDrainHook = postDrainHook;
        this.idleCoalesceNanos = resolveIdleCoalesceNanos(engine);
        this.loopThread = new Thread(this::runLoop, threadName == null ? "kompile-continuous-batch" : threadName);
        this.loopThread.setDaemon(true);
        this.loopThread.start();
    }

    private static long resolveIdleCoalesceNanos(ContinuousBatchEngine engine) {
        String prop = System.getProperty("kompile.local.serving.batchCoalesceMs");
        if (prop != null && !prop.isBlank()) {
            try {
                long ms = Long.parseLong(prop.trim());
                return ms > 0L ? TimeUnit.MILLISECONDS.toNanos(ms) : 0L;
            } catch (NumberFormatException ignored) {
                // Fall back to backend-aware default below.
            }
        }
        // On self-managed hybrid slab backends (no paged KV pools) with maxStreams > 1, a brief
        // 5 ms coalesce window on idle->active wakeups lets concurrently arriving HTTP/SSE bursts
        // enter Tick 1 together at lane 0 instead of staggering into mismatched decode positions.
        if (engine.getConfig().getMaxStreams() > 1 && engine.getLayerKvCacheCount() == 0) {
            return TimeUnit.MILLISECONDS.toNanos(5L);
        }
        return 0L;
    }

    public ContinuousBatchEngine engine() {
        return engine;
    }

    public int maxStreams() {
        return engine.getConfig().getMaxStreams();
    }

    public int maxContextLength() {
        return engine.getConfig().getMaxContextLength();
    }

    public boolean isFaulted() {
        return fatalFailure.get() != null;
    }

    public Throwable getFatalFailure() {
        return fatalFailure.get();
    }

    public int activeSubmissionCount() {
        return activeSubmissions.size();
    }

    /** Submit a text prompt for concurrent batched generation. */
    public BatchSubmission submit(
            String requestId,
            String prompt,
            int maxNewTokens,
            SamplingConfig sampling,
            Consumer<String> deltaCallback) {
        return submit(requestId, prompt, maxNewTokens, sampling, BatchRequestOptions.DEFAULT, deltaCallback);
    }

    /** Submit a text prompt with priority, deadline, adapterId, stop sequences, and grammar constraint. */
    public BatchSubmission submit(
            String requestId,
            String prompt,
            int maxNewTokens,
            SamplingConfig sampling,
            BatchRequestOptions options,
            Consumer<String> deltaCallback) {
        requireOpen();
        enforceQueueDepth();
        String id = (requestId == null || requestId.isBlank()) ? UUID.randomUUID().toString() : requestId;
        BatchSubmission handle = new BatchSubmission(id, this);
        activeSubmissions.put(id, handle);
        pendingQueue.add(new PendingSubmission(
                handle, prompt, null, maxNewTokens, sampling, options, deltaCallback));
        signalLoop();
        return handle;
    }

    /** Submit pre-tokenized prompt IDs for concurrent batched generation. */
    public BatchSubmission submitTokenIds(
            String requestId,
            int[] promptTokenIds,
            int maxNewTokens,
            SamplingConfig sampling,
            Consumer<String> deltaCallback) {
        return submitTokenIds(requestId, promptTokenIds, maxNewTokens, sampling,
                BatchRequestOptions.DEFAULT, deltaCallback);
    }

    /** Submit pre-tokenized prompt IDs with priority, deadline, adapterId, stops, and constraint. */
    public BatchSubmission submitTokenIds(
            String requestId,
            int[] promptTokenIds,
            int maxNewTokens,
            SamplingConfig sampling,
            BatchRequestOptions options,
            Consumer<String> deltaCallback) {
        requireOpen();
        enforceQueueDepth();
        String id = (requestId == null || requestId.isBlank()) ? UUID.randomUUID().toString() : requestId;
        BatchSubmission handle = new BatchSubmission(id, this);
        activeSubmissions.put(id, handle);
        pendingQueue.add(new PendingSubmission(
                handle, null, promptTokenIds.clone(), maxNewTokens, sampling, options, deltaCallback));
        signalLoop();
        return handle;
    }

    private void enforceQueueDepth() {
        int maxQueue = engine.getConfig().getMaxQueueDepth();
        if (maxQueue > 0) {
            int depth = engine.getScheduler().getWaitingCount() + pendingQueue.size();
            if (depth >= maxQueue) {
                throw new ContinuousBatchScheduler.QueueFullException(depth, maxQueue, 1);
            }
        }
    }

    /** Cancel a specific active or queued stream by caller-visible submission ID. */
    public boolean cancel(String submissionId) {
        if (submissionId == null || submissionId.isBlank()) {
            return false;
        }
        BatchSubmission handle = activeSubmissions.get(submissionId);
        return handle != null && handle.cancel();
    }

    /** Cancel every currently active or queued stream. */
    public boolean cancelAll() {
        boolean any = false;
        for (BatchSubmission handle : activeSubmissions.values()) {
            if (handle.cancel()) {
                any = true;
            }
        }
        return any;
    }

    /** Runtime multi-LoRA adapter registry backing this engine (nullable if unsupported). */
    public MultiLoraAdapterRegistry getAdapterRegistry() {
        return engine.getAdapterRegistry();
    }

    /** Unmodifiable snapshot of currently registered runtime LoRA adapter IDs. */
    public Set<String> listAdapters() {
        MultiLoraAdapterRegistry registry = engine.getAdapterRegistry();
        return registry == null ? Collections.emptySet() : registry.listAdapterIds();
    }

    /** Unregister and close a runtime LoRA adapter by ID. */
    public boolean unregisterAdapter(String adapterId) {
        MultiLoraAdapterRegistry registry = engine.getAdapterRegistry();
        return registry != null && adapterId != null && registry.unregister(adapterId);
    }

    /** Load and register a HuggingFace PEFT LoRA adapter from disk without reloading the base model. */
    public MultiLoraAdapterRegistry.LoraAdapter loadAdapterFromPath(String adapterId, Path path) throws IOException {
        MultiLoraAdapterRegistry registry = engine.getAdapterRegistry();
        if (registry == null) {
            throw new IllegalStateException("Runtime LoRA adapter registry is unavailable on this engine");
        }
        return registry.loadFromDirectory(adapterId, path);
    }

    /** Structured descriptors of all registered runtime LoRA adapters. */
    public List<Map<String, Object>> describeAdapters() {
        MultiLoraAdapterRegistry registry = engine.getAdapterRegistry();
        return registry == null ? Collections.emptyList() : registry.describeAdapters();
    }

    /** Live continuous-batching telemetry map for status/health endpoints. */
    public Map<String, Object> toStatsMap() {
        ContinuousBatchEngine.EngineStats stats = engine.getStats();
        ContinuousBatchScheduler scheduler = engine.getScheduler();
        MultiLoraAdapterRegistry adapterRegistry = engine.getAdapterRegistry();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", true);
        map.put("faulted", isFaulted());
        Throwable fatal = fatalFailure.get();
        if (fatal != null) {
            map.put("fatalError", rootCauseMessage(fatal));
        }
        map.put("maxStreams", engine.getConfig().getMaxStreams());
        map.put("maxContextLength", engine.getConfig().getMaxContextLength());
        map.put("blockSize", engine.getConfig().getBlockSize());
        map.put("prefillChunkSize", engine.getConfig().getPrefillChunkSize());
        map.put("prefixSharingEnabled", engine.getConfig().isEnablePrefixSharing());
        map.put("decodePipelineDepth", engine.getConfig().getDecodePipelineDepth());
        map.put("asyncDetokenizationEnabled", engine.getConfig().isEnableAsyncDetokenization());
        if (engine.getConfig().getKvCacheQuantFormat() != null) {
            map.put("kvCacheQuantFormat", engine.getConfig().getKvCacheQuantFormat().name());
        }
        if (engine.getConfig().getActiveKvQuantFormat() != null) {
            map.put("activeKvQuantFormat", engine.getConfig().getActiveKvQuantFormat().name());
        }
        map.put("activeKvMemoryBytes", engine.getActiveKvMemoryBytes());
        map.put("kvCompressionRatio", engine.getKvMemoryCompressionRatio());
        map.put("speculativeDrafter", engine.getSpeculativeDrafterName());
        map.put("activeStreams", scheduler.getActiveCount());
        map.put("queuedStreams", scheduler.getWaitingCount() + pendingQueue.size());
        long preCancelled = preDispatchCancelled.get();
        map.put("requestsSubmitted", stats.getRequestsSubmitted() + preCancelled);
        map.put("requestsCompleted", stats.getRequestsCompleted());
        map.put("requestsCancelled", stats.getRequestsCancelled() + preCancelled);
        map.put("prefillChunksExecuted", stats.getPrefillChunksExecuted());
        map.put("batchedDecodeSteps", stats.getBatchedDecodeSteps());
        map.put("coBatchedSteps", stats.getCoBatchedSteps());
        map.put("coBatchedPrefillTokens", stats.getCoBatchedPrefillTokens());
        map.put("totalDecodeTokens", stats.getTotalDecodeTokens());
        map.put("averageDecodeBatchSize", stats.averageDecodeBatchSize());
        map.put("adapterRoutedTokens", stats.getAdapterRoutedTokens());
        map.put("registeredAdapters", adapterRegistry == null ? 0 : adapterRegistry.size());
        map.put("multimodalRequestsSubmitted", stats.getMultimodalRequestsSubmitted());
        map.put("prefixBlocksShared", stats.getPrefixBlocksShared());
        map.put("prefixTokensSkipped", stats.getPrefixTokensSkipped());
        map.put("persistentPrefixHits", stats.getPersistentPrefixHits());
        map.put("residentPrefixBlocks", engine.getResidentPrefixBlockCount());
        map.put("evictablePrefixBlocks", engine.getEvictablePrefixBlockCount());
        map.put("quantizedPrefixBlocks", engine.getQuantizedPrefixBlockCount());
        map.put("quantizedBlockCompressions", engine.getQuantizedBlockCompressions());
        map.put("quantizedBlockDecompressions", engine.getQuantizedBlockDecompressions());
        map.put("kvPoolUtilization", engine.getKvPoolUtilization());
        map.put("preemptionsExecuted", stats.getPreemptionsExecuted());
        map.put("kvSwapOuts", stats.getKvSwapOuts());
        map.put("kvSwapIns", stats.getKvSwapIns());
        map.put("kvBlocksSwappedOut", stats.getKvBlocksSwappedOut());
        map.put("kvBlocksSwappedIn", stats.getKvBlocksSwappedIn());
        map.put("requestsExpired", stats.getRequestsExpired());
        map.put("speculativeTokensProposed", stats.getSpeculativeTokensProposed());
        map.put("speculativeTokensAccepted", stats.getSpeculativeTokensAccepted());
        map.put("speculativeAcceptanceRate", stats.speculativeAcceptanceRate());
        map.put("ttftP50Ms", stats.getTtftP50Ms());
        map.put("ttftP95Ms", stats.getTtftP95Ms());
        map.put("ttftP99Ms", stats.getTtftP99Ms());
        map.put("itlP50Ms", stats.getItlP50Ms());
        map.put("itlP95Ms", stats.getItlP95Ms());
        map.put("itlP99Ms", stats.getItlP99Ms());
        map.put("queueWaitP50Ms", stats.getQueueWaitP50Ms());
        map.put("queueWaitP95Ms", stats.getQueueWaitP95Ms());
        map.put("queueWaitP99Ms", stats.getQueueWaitP99Ms());
        return map;
    }

    /** Render live continuous-batching and latency SLO metrics in Prometheus text exposition format. */
    public String toPrometheusMetrics(String modelId) {
        String label = modelId == null ? "unknown" : modelId.replace("\"", "\\\"");
        ContinuousBatchEngine.EngineStats stats = engine.getStats();
        ContinuousBatchScheduler scheduler = engine.getScheduler();
        StringBuilder sb = new StringBuilder(1024);
        sb.append("# HELP kompile_llm_active_streams Currently active generation streams\n");
        sb.append("# TYPE kompile_llm_active_streams gauge\n");
        sb.append("kompile_llm_active_streams{model=\"").append(label).append("\"} ")
                .append(scheduler.getActiveCount()).append('\n');
        sb.append("# HELP kompile_llm_queued_streams Requests currently waiting in queue\n");
        sb.append("# TYPE kompile_llm_queued_streams gauge\n");
        sb.append("kompile_llm_queued_streams{model=\"").append(label).append("\"} ")
                .append(scheduler.getWaitingCount() + pendingQueue.size()).append('\n');
        sb.append("# HELP kompile_llm_kv_pool_utilization Active paged KV block pool utilization (0..1)\n");
        sb.append("# TYPE kompile_llm_kv_pool_utilization gauge\n");
        sb.append("kompile_llm_kv_pool_utilization{model=\"").append(label).append("\"} ")
                .append(engine.getKvPoolUtilization()).append('\n');
        sb.append("# HELP kompile_llm_resident_prefix_blocks Resident persistent LRU prefix blocks\n");
        sb.append("# TYPE kompile_llm_resident_prefix_blocks gauge\n");
        sb.append("kompile_llm_resident_prefix_blocks{model=\"").append(label).append("\"} ")
                .append(engine.getResidentPrefixBlockCount()).append('\n');
        sb.append("# HELP kompile_llm_ttft_ms Time-to-first-token latency quantiles in milliseconds\n");
        sb.append("# TYPE kompile_llm_ttft_ms summary\n");
        sb.append("kompile_llm_ttft_ms{model=\"").append(label).append("\",quantile=\"0.5\"} ")
                .append(stats.getTtftP50Ms()).append('\n');
        sb.append("kompile_llm_ttft_ms{model=\"").append(label).append("\",quantile=\"0.95\"} ")
                .append(stats.getTtftP95Ms()).append('\n');
        sb.append("kompile_llm_ttft_ms{model=\"").append(label).append("\",quantile=\"0.99\"} ")
                .append(stats.getTtftP99Ms()).append('\n');
        sb.append("# HELP kompile_llm_itl_ms Inter-token latency quantiles in milliseconds\n");
        sb.append("# TYPE kompile_llm_itl_ms summary\n");
        sb.append("kompile_llm_itl_ms{model=\"").append(label).append("\",quantile=\"0.5\"} ")
                .append(stats.getItlP50Ms()).append('\n');
        sb.append("kompile_llm_itl_ms{model=\"").append(label).append("\",quantile=\"0.95\"} ")
                .append(stats.getItlP95Ms()).append('\n');
        sb.append("kompile_llm_itl_ms{model=\"").append(label).append("\",quantile=\"0.99\"} ")
                .append(stats.getItlP99Ms()).append('\n');
        sb.append("# HELP kompile_llm_queue_wait_ms Queue wait latency quantiles in milliseconds\n");
        sb.append("# TYPE kompile_llm_queue_wait_ms summary\n");
        sb.append("kompile_llm_queue_wait_ms{model=\"").append(label).append("\",quantile=\"0.5\"} ")
                .append(stats.getQueueWaitP50Ms()).append('\n');
        sb.append("kompile_llm_queue_wait_ms{model=\"").append(label).append("\",quantile=\"0.95\"} ")
                .append(stats.getQueueWaitP95Ms()).append('\n');
        sb.append("kompile_llm_queue_wait_ms{model=\"").append(label).append("\",quantile=\"0.99\"} ")
                .append(stats.getQueueWaitP99Ms()).append('\n');
        sb.append("# HELP kompile_llm_preemptions_total Total KV-pressure preemptions executed\n");
        sb.append("# TYPE kompile_llm_preemptions_total counter\n");
        sb.append("kompile_llm_preemptions_total{model=\"").append(label).append("\"} ")
                .append(stats.getPreemptionsExecuted()).append('\n');
        sb.append("# HELP kompile_llm_kv_swap_outs_total Total KV-pressure host RAM swap-outs\n");
        sb.append("# TYPE kompile_llm_kv_swap_outs_total counter\n");
        sb.append("kompile_llm_kv_swap_outs_total{model=\"").append(label).append("\"} ")
                .append(stats.getKvSwapOuts()).append('\n');
        sb.append("# HELP kompile_llm_kv_swap_ins_total Total host RAM swap-ins (zero-recompute resumes)\n");
        sb.append("# TYPE kompile_llm_kv_swap_ins_total counter\n");
        sb.append("kompile_llm_kv_swap_ins_total{model=\"").append(label).append("\"} ")
                .append(stats.getKvSwapIns()).append('\n');
        sb.append("# HELP kompile_llm_requests_expired_total Total requests evicted due to deadline expiration\n");
        sb.append("# TYPE kompile_llm_requests_expired_total counter\n");
        sb.append("kompile_llm_requests_expired_total{model=\"").append(label).append("\"} ")
                .append(stats.getRequestsExpired()).append('\n');
        sb.append("# HELP kompile_llm_speculative_tokens_accepted_total Speculative draft tokens accepted\n");
        sb.append("# TYPE kompile_llm_speculative_tokens_accepted_total counter\n");
        sb.append("kompile_llm_speculative_tokens_accepted_total{model=\"").append(label).append("\"} ")
                .append(stats.getSpeculativeTokensAccepted()).append('\n');
        sb.append("# HELP kompile_llm_prefix_tokens_skipped_total Prompt tokens skipped via zero-copy prefix sharing\n");
        sb.append("# TYPE kompile_llm_prefix_tokens_skipped_total counter\n");
        sb.append("kompile_llm_prefix_tokens_skipped_total{model=\"").append(label).append("\"} ")
                .append(stats.getPrefixTokensSkipped()).append('\n');
        sb.append("# HELP kompile_llm_cobatched_steps_total Forward steps co-batching prefill and decode lanes\n");
        sb.append("# TYPE kompile_llm_cobatched_steps_total counter\n");
        sb.append("kompile_llm_cobatched_steps_total{model=\"").append(label).append("\"} ")
                .append(stats.getCoBatchedSteps()).append('\n');
        sb.append("# HELP kompile_llm_cobatched_prefill_tokens_total Prefill tokens executed in co-batched steps\n");
        sb.append("# TYPE kompile_llm_cobatched_prefill_tokens_total counter\n");
        sb.append("kompile_llm_cobatched_prefill_tokens_total{model=\"").append(label).append("\"} ")
                .append(stats.getCoBatchedPrefillTokens()).append('\n');
        sb.append("# HELP kompile_llm_adapter_routed_tokens_total Decode tokens routed through active LoRA adapters\n");
        sb.append("# TYPE kompile_llm_adapter_routed_tokens_total counter\n");
        sb.append("kompile_llm_adapter_routed_tokens_total{model=\"").append(label).append("\"} ")
                .append(stats.getAdapterRoutedTokens()).append('\n');
        sb.append("# HELP kompile_llm_quantized_prefix_blocks Cold prefix KV blocks held in quantized tier\n");
        sb.append("# TYPE kompile_llm_quantized_prefix_blocks gauge\n");
        sb.append("kompile_llm_quantized_prefix_blocks{model=\"").append(label).append("\"} ")
                .append(engine.getQuantizedPrefixBlockCount()).append('\n');
        MultiLoraAdapterRegistry adapterRegistry = engine.getAdapterRegistry();
        sb.append("# HELP kompile_llm_registered_adapters Currently registered runtime LoRA adapters\n");
        sb.append("# TYPE kompile_llm_registered_adapters gauge\n");
        sb.append("kompile_llm_registered_adapters{model=\"").append(label).append("\"} ")
                .append(adapterRegistry == null ? 0 : adapterRegistry.size()).append('\n');
        sb.append("# HELP kompile_llm_kv_compression_ratio Active KV pool compression ratio (>1 when active-quantized)\n");
        sb.append("# TYPE kompile_llm_kv_compression_ratio gauge\n");
        sb.append("kompile_llm_kv_compression_ratio{model=\"").append(label).append("\"} ")
                .append(engine.getKvMemoryCompressionRatio()).append('\n');
        sb.append("# HELP kompile_llm_active_kv_bytes Active KV pool footprint in bytes\n");
        sb.append("# TYPE kompile_llm_active_kv_bytes gauge\n");
        sb.append("kompile_llm_active_kv_bytes{model=\"").append(label).append("\"} ")
                .append(engine.getActiveKvMemoryBytes()).append('\n');
        return sb.toString();
    }

    /** Format a DL4J {@link AutoFitAdmissionPlanner.AdmissionReceipt} for REST status/health responses. */
    public static Map<String, Object> toAdmissionReceiptMap(AutoFitAdmissionPlanner.AdmissionReceipt receipt) {
        if (receipt == null) {
            return Collections.emptyMap();
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("admitted", receipt.isAdmitted());
        if (receipt.getRefusalReason() != null && !receipt.getRefusalReason().isBlank()) {
            map.put("refusalReason", receipt.getRefusalReason());
        }
        map.put("contextTokens", receipt.getContextTokens());
        map.put("parallelStreams", receipt.getParallelStreams());
        map.put("promptCacheBytes", receipt.getPromptCacheBytes());
        map.put("totalRequiredBytes", receipt.getTotalRequiredBytes());
        map.put("availableDeviceBytes", receipt.getAvailableDeviceBytes());
        map.put("headroomBytes", receipt.getHeadroomBytes());
        return map;
    }

    /**
     * Build a zero-copy paged decode graph sharing weight {@link INDArray}s from {@code pipeline.getDecoder()}
     * and construct a {@link ContinuousBatchEngine} backed by {@link ContinuousBatchEngine.PagedSameDiffStepBackend}.
     *
     * <p>Returns {@code null} when the loaded model is not a LLaMA-compatible paged-attention GGUF
     * (for example, a hybrid linear-attention model or a serialized graph missing GGUF metadata),
     * allowing callers to fall back cleanly to single-stream {@link GenerationPipeline}.</p>
     */
    public static ContinuousBatchEngine tryCreatePagedEngine(
            GenerationPipeline pipeline,
            GGMLMetadata ggmlMetadata,
            ContinuousBatchConfig batchConfig,
            int pagedKvBlockSize) {
        return tryCreatePagedEngine(pipeline, ggmlMetadata, batchConfig, pagedKvBlockSize, false);
    }

    public static ContinuousBatchEngine tryCreatePagedEngine(
            GenerationPipeline pipeline,
            GGMLMetadata ggmlMetadata,
            ContinuousBatchConfig batchConfig,
            int pagedKvBlockSize,
            boolean enableRuntimeLoraHooks) {
        if (pipeline == null || ggmlMetadata == null || batchConfig == null) {
            return null;
        }
        SameDiff decoder = pipeline.getDecoder();
        if (decoder == null) {
            return null;
        }
        try {
            ModelArchitecture arch = ArchitectureRegistry.detectArchitecture(ggmlMetadata);
            if (arch == null || !arch.supportsPagedDecodeGraph(ggmlMetadata)) {
                logger.info("Architecture '{}' does not advertise native paged decode graph support; "
                                + "using universal continuous batching engine",
                        ggmlMetadata.getArchitecture());
                return null;
            }
            ArchitectureConfig archConfig = arch.getConfig(ggmlMetadata);
            int kvHeads = arch.pagedKvHeads(ggmlMetadata);
            int headDim = arch.pagedKvHeadDim(ggmlMetadata);
            if (archConfig.getNumLayers() <= 0 || kvHeads <= 0 || headDim <= 0) {
                return null;
            }

            Map<String, INDArray> sharedWeights = extractSharedGgufWeights(decoder, archConfig.getNumLayers());
            boolean hasStandardQkv = sharedWeights.containsKey("blk.0.attn_q.weight")
                    || sharedWeights.containsKey("blk.0.attn_qkv.weight")
                    || sharedWeights.containsKey("blk.0.attn_kv_a_mqa.weight");
            if (!sharedWeights.containsKey("token_embd.weight") || !hasStandardQkv) {
                logger.info("Skipping ContinuousBatchEngine paged graph for '{}': decoder weights do not expose "
                        + "standard paged-attention QKV/MLA projections", arch.getName());
                return null;
            }

            DataType targetDtype = inferComputeDtype(decoder);
            int effectiveBlockSize = pagedKvBlockSize > 0 ? pagedKvBlockSize : batchConfig.getBlockSize();
            ConversionOptions pagedOpts = ConversionOptions.builder()
                    .targetDataType(targetDtype)
                    .pagedKvAttention(true)
                    .pagedKvBlockSize(effectiveBlockSize)
                    .enableRuntimeLoraHooks(enableRuntimeLoraHooks)
                    .build();

            SameDiff pagedDecodeGraph = arch.buildPagedDecodeGraph(ggmlMetadata, sharedWeights, pagedOpts);
            if (pagedDecodeGraph == null) {
                return null;
            }
            ContinuousBatchConfig resolvedConfig = batchConfig.toBuilder()
                    .blockSize(effectiveBlockSize)
                    .ropeFreqBase(archConfig.getRopeFreqBase() > 0.0 ? archConfig.getRopeFreqBase() : 10000.0)
                    .ropeRotaryDims(archConfig.getRopeDimensionCount())
                    .build();

            return pipeline.createPagedContinuousBatchEngine(
                    resolvedConfig,
                    pagedDecodeGraph,
                    archConfig.getNumLayers(),
                    kvHeads,
                    headDim,
                    targetDtype);
        } catch (UnsupportedOperationException unsupported) {
            logger.info("Model architecture does not support paged continuous batching ({}); "
                    + "using single-stream GenerationPipeline", unsupported.getMessage());
            return null;
        } catch (IllegalStateException admissionOrBuildError) {
            if (batchConfig.isFailClosedMemoryAdmission()
                    && admissionOrBuildError.getMessage() != null
                    && admissionOrBuildError.getMessage().contains("fail-closed memory admission refused")) {
                throw admissionOrBuildError;
            }
            logger.warn("Unable to initialize ContinuousBatchEngine paged decode graph ({}); "
                    + "falling back to single-stream GenerationPipeline", admissionOrBuildError.getMessage());
            return null;
        } catch (Exception e) {
            logger.warn("Unable to initialize ContinuousBatchEngine paged decode graph ({}); "
                    + "falling back to single-stream GenerationPipeline", e.getMessage());
            return null;
        }
    }

    /**
     * Map already-loaded SameDiff weight variables back to GGUF tensor keys without copying
     * weight memory (including {@code .__q__} packed-quantization metadata companions).
     */
    static Map<String, INDArray> extractSharedGgufWeights(SameDiff decoder, int numLayers) {
        Map<String, INDArray> weights = new HashMap<>();
        mapVar(decoder, "model.embed_tokens.weight", "token_embd.weight", weights);
        mapVar(decoder, "lm_head.weight", "output.weight", weights);
        mapVar(decoder, "model.norm.weight", "output_norm.weight", weights);
        for (int layer = 0; layer < numLayers; layer++) {
            String sdLayer = "model.layers." + layer + ".";
            String ggufLayer = "blk." + layer + ".";
            mapVar(decoder, sdLayer + "input_layernorm.weight", ggufLayer + "attn_norm.weight", weights);
            mapVar(decoder, sdLayer + "post_attention_layernorm.weight", ggufLayer + "ffn_norm.weight", weights);
            mapVar(decoder, sdLayer + "post_attention_norm.weight", ggufLayer + "post_attention_norm.weight", weights);
            mapVar(decoder, sdLayer + "post_feedforward_layernorm.weight", ggufLayer + "post_ffw_norm.weight", weights);
            mapVar(decoder, sdLayer + "ple.weight", ggufLayer + "ple.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.q_proj.weight", ggufLayer + "attn_q.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.k_proj.weight", ggufLayer + "attn_k.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.v_proj.weight", ggufLayer + "attn_v.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.qkv_proj.weight", ggufLayer + "attn_qkv.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.qkv_proj.bias", ggufLayer + "attn_qkv.bias", weights);
            mapVar(decoder, sdLayer + "self_attn.o_proj.weight", ggufLayer + "attn_output.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.q_proj.bias", ggufLayer + "attn_q.bias", weights);
            mapVar(decoder, sdLayer + "self_attn.k_proj.bias", ggufLayer + "attn_k.bias", weights);
            mapVar(decoder, sdLayer + "self_attn.v_proj.bias", ggufLayer + "attn_v.bias", weights);
            mapVar(decoder, sdLayer + "self_attn.q_norm.weight", ggufLayer + "attn_q_norm.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.k_norm.weight", ggufLayer + "attn_k_norm.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.q_norm_" + layer + ".weight", ggufLayer + "attn_q_norm.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.k_norm_" + layer + ".weight", ggufLayer + "attn_k_norm.weight", weights);
            // DeepSeek-V2/V3 MLA absorbed projections
            mapVar(decoder, sdLayer + "self_attn.q_a_proj.weight", ggufLayer + "attn_q_a.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.q_a_layernorm.weight", ggufLayer + "attn_q_a_norm.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.q_b_proj.weight", ggufLayer + "attn_q_b.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.kv_a_proj_with_mqa.weight", ggufLayer + "attn_kv_a_mqa.weight", weights);
            mapVar(decoder, sdLayer + "self_attn.kv_a_layernorm.weight", ggufLayer + "attn_kv_a_norm.weight", weights);
            mapVar(decoder, sdLayer + "mlp.gate_proj.weight", ggufLayer + "ffn_gate.weight", weights);
            mapVar(decoder, sdLayer + "mlp.up_proj.weight", ggufLayer + "ffn_up.weight", weights);
            mapVar(decoder, sdLayer + "mlp.down_proj.weight", ggufLayer + "ffn_down.weight", weights);
        }
        return weights;
    }

    private static void mapVar(SameDiff sd, String sdName, String ggufKey, Map<String, INDArray> target) {
        SDVariable var = sd.getVariable(sdName);
        if (var != null && var.getArr() != null) {
            target.put(ggufKey, var.getArr());
        }
        SDVariable qMeta = sd.getVariable(sdName + ".__q__");
        if (qMeta != null && qMeta.getArr() != null) {
            target.put(ggufKey + ".__q__", qMeta.getArr());
        }
    }

    private static DataType inferComputeDtype(SameDiff decoder) {
        SDVariable normVar = decoder.getVariable("model.norm.weight");
        if (normVar != null && normVar.dataType() != null && normVar.dataType().isFPType()) {
            return normVar.dataType();
        }
        return DataType.FLOAT;
    }

    private void runLoop() {
        int consecutiveFailures = 0;
        while (!closed.get() && fatalFailure.get() == null) {
            waitForWork();
            if (closed.get() || fatalFailure.get() != null) {
                break;
            }
            if (deviceBinder != null) {
                try {
                    deviceBinder.run();
                } catch (RuntimeException e) {
                    logger.warn("Device bind failed on continuous batch thread: {}", e.getMessage());
                }
            }
            boolean ranWork = false;
            try {
                while (!closed.get() && fatalFailure.get() == null) {
                    drainPendingSubmissions();
                    if (!engine.getScheduler().hasWork()) {
                        break;
                    }
                    ranWork = true;
                    engine.step();
                    consecutiveFailures = 0;
                }
            } catch (Throwable failure) {
                consecutiveFailures++;
                boolean fatal = isFatalDeviceFailure(failure)
                        || consecutiveFailures >= MAX_CONSECUTIVE_TICK_FAILURES;
                if (fatal) {
                    fatalFailure.compareAndSet(null, failure);
                    logger.error(
                            "ContinuousBatchEngine hit unrecoverable backend failure (consecutive={}); "
                                    + "tripping circuit breaker and stopping batch loop",
                            consecutiveFailures, failure);
                } else {
                    logger.error("ContinuousBatchEngine tick failed (consecutive={})",
                            consecutiveFailures, failure);
                }
                failActiveSubmissions(failure);
                if (fatal) {
                    break;
                }
                long backoffMs = Math.min(
                        MAX_FAILURE_BACKOFF_MS,
                        INITIAL_FAILURE_BACKOFF_MS << Math.min(consecutiveFailures - 1, 8));
                sleepBackoff(backoffMs);
            } finally {
                if (ranWork && postDrainHook != null && fatalFailure.get() == null) {
                    try {
                        postDrainHook.run();
                    } catch (Exception ignored) {
                        // Best-effort pool trim after batch drain.
                    }
                }
            }
        }
    }

    private void drainPendingSubmissions() {
        PendingSubmission pending;
        while ((pending = pendingQueue.poll()) != null) {
            BatchSubmission handle = pending.handle;
            if (handle.isCancelled()) {
                preDispatchCancelled.incrementAndGet();
                activeSubmissions.remove(handle.submissionId());
                handle.future().complete(GenerationResult.builder()
                        .text("")
                        .finishReason(GenerationResult.FinishReason.CANCELLED)
                        .build());
                continue;
            }
            StreamingStopFilter streamStopFilter = new StreamingStopFilter(pending.options.getStopSequences());
            Consumer<Integer> tokenIdConsumer = buildTokenDeltaBridge(
                    pending.deltaCallback, streamStopFilter, handle);
            try {
                int assignedId = expectedEngineRequestId.getAndIncrement();
                CompletableFuture<GenerationResult> engineFuture = pending.promptTokenIds != null
                        ? engine.submitTokenIds(pending.promptTokenIds, pending.maxNewTokens,
                                pending.sampling, tokenIdConsumer, pending.options)
                        : engine.submit(pending.prompt, pending.maxNewTokens,
                                pending.sampling, tokenIdConsumer, pending.options);
                handle.engineRequestId = assignedId;
                if (handle.isCancelled()) {
                    engine.cancel(assignedId);
                }
                Consumer<String> finalDeltaCallback = pending.deltaCallback;
                engineFuture.whenComplete((result, err) -> {
                    activeSubmissions.remove(handle.submissionId());
                    if (err != null) {
                        handle.future().completeExceptionally(err);
                    } else {
                        if (finalDeltaCallback != null && !handle.isCancelled()) {
                            String remaining = streamStopFilter.flush();
                            if (!remaining.isEmpty()) {
                                finalDeltaCallback.accept(remaining);
                            }
                        }
                        handle.future().complete(result);
                    }
                });
            } catch (Throwable submitFailure) {
                activeSubmissions.remove(handle.submissionId());
                handle.future().completeExceptionally(submitFailure);
            }
        }
    }

    private Consumer<Integer> buildTokenDeltaBridge(
            Consumer<String> deltaCallback,
            StreamingStopFilter stopFilter,
            BatchSubmission handle) {
        if (deltaCallback == null || tokenizer == null) {
            return null;
        }
        List<Integer> emittedIds = new ArrayList<>();
        String[] previousText = new String[]{""};
        return tokenId -> {
            if (handle.isCancelled() || stopFilter.isStopped()) {
                return;
            }
            emittedIds.add(tokenId);
            int[] ids = new int[emittedIds.size()];
            for (int i = 0; i < ids.length; i++) {
                ids[i] = emittedIds.get(i);
            }
            String decoded = tokenizer.decode(ids, true);
            if (decoded != null && decoded.length() > previousText[0].length()
                    && decoded.startsWith(previousText[0])) {
                String delta = decoded.substring(previousText[0].length());
                previousText[0] = decoded;
                String safeDelta = stopFilter.push(delta);
                if (!safeDelta.isEmpty()) {
                    deltaCallback.accept(safeDelta);
                }
            }
        };
    }

    private void waitForWork() {
        wakeLock.lock();
        try {
            while (!closed.get() && pendingQueue.isEmpty() && !engine.getScheduler().hasWork()) {
                wakeCondition.awaitUninterruptibly();
            }
            if (!closed.get() && idleCoalesceNanos > 0L && !engine.getScheduler().hasWork()) {
                int targetBatch = Math.max(2, engine.getConfig().getMaxStreams());
                long remaining = idleCoalesceNanos;
                while (!closed.get() && remaining > 0L && pendingQueue.size() < targetBatch) {
                    try {
                        remaining = wakeCondition.awaitNanos(remaining);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            wakeLock.unlock();
        }
    }

    private void signalLoop() {
        wakeLock.lock();
        try {
            wakeCondition.signalAll();
        } finally {
            wakeLock.unlock();
        }
    }

    private void failActiveSubmissions(Throwable failure) {
        try {
            engine.abortAllPendingAndActive(failure);
        } catch (Throwable ignored) {
            // Best-effort scheduler/KV drain when backend is already faulted.
        }
        PendingSubmission pending;
        while ((pending = pendingQueue.poll()) != null) {
            activeSubmissions.remove(pending.handle.submissionId());
            pending.handle.future().completeExceptionally(failure);
        }
        for (Map.Entry<String, BatchSubmission> entry : activeSubmissions.entrySet()) {
            entry.getValue().future().completeExceptionally(failure);
        }
        activeSubmissions.clear();
    }

    static boolean isFatalDeviceFailure(Throwable failure) {
        Throwable cursor = failure;
        int depth = 0;
        while (cursor != null && depth < 16) {
            String msg = cursor.getMessage();
            if (msg != null && !msg.isBlank()) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("illegal memory access")
                        || lower.contains("cuda context is unusable")
                        || lower.contains("nd4j_status_kernel_failure")
                        || lower.contains("device-side assert")
                        || lower.contains("uncorrectable ecc")
                        || lower.contains("unspecified launch failure")
                        || lower.contains("cudaerrorillegaladdress")
                        || lower.contains("cudaerrorlaunchfailure")
                        || lower.contains("cudaerrorcontextisdestroyed")) {
                    return true;
                }
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    private static String rootCauseMessage(Throwable failure) {
        Throwable cursor = failure;
        int depth = 0;
        while (cursor.getCause() != null && cursor.getCause() != cursor && depth < 16) {
            cursor = cursor.getCause();
            depth++;
        }
        return cursor.getMessage() != null && !cursor.getMessage().isBlank()
                ? cursor.getMessage()
                : cursor.getClass().getSimpleName();
    }

    private void sleepBackoff(long backoffMs) {
        if (backoffMs <= 0L || closed.get()) {
            return;
        }
        wakeLock.lock();
        try {
            if (!closed.get()) {
                wakeCondition.await(backoffMs, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            wakeLock.unlock();
        }
    }

    private void requireOpen() {
        if (closed.get()) {
            throw new IllegalStateException("ContinuousBatchDriver is closed");
        }
        Throwable fatal = fatalFailure.get();
        if (fatal != null) {
            throw new IllegalStateException(
                    "ContinuousBatchDriver is faulted after an unrecoverable backend error: "
                            + rootCauseMessage(fatal),
                    fatal);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        cancelAll();
        signalLoop();
        try {
            loopThread.join(5_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        failActiveSubmissions(new IllegalStateException("ContinuousBatchDriver closed"));
        engine.close();
    }
}
