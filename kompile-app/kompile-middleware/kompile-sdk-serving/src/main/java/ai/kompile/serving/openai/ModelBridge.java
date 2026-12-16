package ai.kompile.serving.openai;

import ai.kompile.serving.openai.dto.ChatCompletionRequest;
import ai.kompile.serving.openai.dto.ChatCompletionResponse;
import ai.kompile.serving.openai.dto.ChatCompletionChunk;
import io.vertx.core.json.JsonObject;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.eclipse.deeplearning4j.llm.generation.GenerationResult;
import org.eclipse.deeplearning4j.llm.generation.ToolCallParser;
import org.eclipse.deeplearning4j.llm.generation.batch.BatchRequestOptions;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchEngine;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchScheduler;
import org.eclipse.deeplearning4j.llm.generation.batch.StreamingStopFilter;
import org.eclipse.deeplearning4j.llm.generation.constraint.JsonObjectConstraint;
import org.eclipse.deeplearning4j.llm.generation.constraint.TextConstraint;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.eclipse.deeplearning4j.llm.tokenizer.ChatTemplate;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.nd4j.autodiff.samediff.execution.AutoFitAdmissionPlanner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Bridges between OpenAI-compatible request/response DTOs and the DL4J GenerationPipeline /
 * ContinuousBatchEngine APIs.
 */
public class ModelBridge implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ModelBridge.class);

    private static final class PendingBatchRequest {
        final String prompt;
        final int maxTokens;
        final SamplingConfig sampling;
        final BatchRequestOptions batchOptions;
        final Consumer<String> deltaCallback;
        final AtomicBoolean clientCancelled;
        final CompletableFuture<GenerationResult> future = new CompletableFuture<>();
        volatile int engineRequestId = -1;

        PendingBatchRequest(
                String prompt,
                int maxTokens,
                SamplingConfig sampling,
                BatchRequestOptions batchOptions,
                Consumer<String> deltaCallback,
                AtomicBoolean clientCancelled) {
            this.prompt = prompt;
            this.maxTokens = maxTokens;
            this.sampling = sampling;
            this.batchOptions = batchOptions != null ? batchOptions : BatchRequestOptions.DEFAULT;
            this.deltaCallback = deltaCallback;
            this.clientCancelled = clientCancelled;
        }
    }

    private final GenerationPipeline pipeline;
    private final ChatTemplate chatTemplate;
    private final String modelId;
    private final ContinuousBatchEngine batchEngine;
    private final Tokenizer tokenizer;
    private final Object singleStreamLock = new Object();
    private final ConcurrentLinkedQueue<PendingBatchRequest> pendingBatchQueue = new ConcurrentLinkedQueue<>();
    private final ReentrantLock wakeLock = new ReentrantLock();
    private final Condition wakeCondition = wakeLock.newCondition();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger nextExpectedRequestId = new AtomicInteger(1);
    private final Thread batchLoopThread;

    public ModelBridge(GenerationPipeline pipeline, ChatTemplate chatTemplate, String modelId) {
        this(pipeline, chatTemplate, modelId, null, null);
    }

    public ModelBridge(
            GenerationPipeline pipeline,
            ChatTemplate chatTemplate,
            String modelId,
            ContinuousBatchEngine batchEngine,
            Tokenizer tokenizer) {
        this.pipeline = pipeline;
        this.chatTemplate = chatTemplate;
        this.modelId = modelId;
        this.batchEngine = batchEngine;
        this.tokenizer = tokenizer;
        if (batchEngine != null) {
            this.batchLoopThread = new Thread(this::runBatchLoop, "kompile-openai-continuous-batch");
            this.batchLoopThread.setDaemon(true);
            this.batchLoopThread.start();
        } else {
            this.batchLoopThread = null;
        }
    }

    /**
     * Converts OpenAI chat messages to a prompt string using the ChatTemplate.
     */
    public String buildPrompt(List<ChatCompletionRequest.Message> messages) {
        if (chatTemplate != null) {
            List<ChatTemplate.Message> templateMessages = messages.stream()
                    .map(m -> new ChatTemplate.Message(m.getRole(), m.getContent()))
                    .collect(Collectors.toList());
            return chatTemplate.apply(templateMessages, true);
        }

        // Fallback: simple concatenation if no chat template
        StringBuilder sb = new StringBuilder();
        for (ChatCompletionRequest.Message msg : messages) {
            String role = msg.getRole();
            if ("system".equals(role)) {
                sb.append("System: ").append(msg.getContent()).append("\n\n");
            } else if ("user".equals(role)) {
                sb.append("User: ").append(msg.getContent()).append("\n\n");
            } else if ("assistant".equals(role)) {
                sb.append("Assistant: ").append(msg.getContent()).append("\n\n");
            }
        }
        sb.append("Assistant: ");
        return sb.toString();
    }

    /**
     * Creates a per-request SamplingConfig while retaining tokenizer-specific and
     * pipeline-level defaults that the OpenAI request does not override.
     */
    public SamplingConfig buildSamplingConfig(
            ChatCompletionRequest request,
            SamplingConfig defaults) {
        SamplingConfig base = defaults != null ? defaults : SamplingConfig.defaultConfig();
        double temperature = request.getTemperature() != null
                ? request.getTemperature() : base.getTemperature();
        boolean doSample = request.getTemperature() != null
                ? temperature > 0.0
                : base.isDoSample() && temperature > 0.0;

        return base.toBuilder()
                .temperature(temperature)
                .doSample(doSample)
                .topP(request.getTopP() != null ? request.getTopP() : base.getTopP())
                .maxNewTokens(request.getMaxTokens() != null
                        ? request.getMaxTokens() : base.getMaxNewTokens())
                .seed(request.getSeed() != null ? request.getSeed() : base.getSeed())
                .frequencyPenalty(request.getFrequencyPenalty() != null
                        ? request.getFrequencyPenalty() : base.getFrequencyPenalty())
                .presencePenalty(request.getPresencePenalty() != null
                        ? request.getPresencePenalty() : base.getPresencePenalty())
                .build();
    }

    /**
     * Performs non-streaming generation and returns an OpenAI-compatible response.
     * Runs concurrently through {@link ContinuousBatchEngine} when configured; otherwise
     * serializes onto the single-stream {@link GenerationPipeline}.
     */
    public ChatCompletionResponse generate(
            ChatCompletionRequest request,
            SamplingConfig defaults) {
        String prompt = buildPrompt(request.getMessages());
        int maxTokens = request.getMaxTokens() != null ? request.getMaxTokens() : defaults.getMaxNewTokens();

        log.debug("Generating with prompt length={}, maxTokens={}", prompt.length(), maxTokens);

        SamplingConfig requestSampling = buildSamplingConfig(request, defaults);
        BatchRequestOptions batchOptions = buildBatchRequestOptions(request);
        if (batchEngine != null) {
            GenerationResult result = submitToBatchEngine(
                    prompt, maxTokens, requestSampling, batchOptions, null, new AtomicBoolean(false));
            return toResponse(result, request);
        }
        synchronized (singleStreamLock) {
            GenerationResult result = pipeline.generate(prompt, maxTokens, requestSampling);
            return toResponse(result, request);
        }
    }

    /**
     * Performs streaming generation, calling the chunk callback for each token.
     */
    public void generateStreaming(
            ChatCompletionRequest request,
            SamplingConfig defaults,
            Consumer<ChatCompletionChunk> chunkCallback,
            Runnable doneCallback) {
        generateStreaming(request, defaults, chunkCallback, doneCallback, new AtomicBoolean(false));
    }

    /**
     * Performs streaming generation with independent per-stream cancellation when the client disconnects,
     * sliding suffix stop-sequence holdback, and optional {@code stream_options.include_usage}.
     */
    public void generateStreaming(
            ChatCompletionRequest request,
            SamplingConfig defaults,
            Consumer<ChatCompletionChunk> chunkCallback,
            Runnable doneCallback,
            AtomicBoolean clientCancelled) {
        AtomicBoolean cancelFlag = clientCancelled != null ? clientCancelled : new AtomicBoolean(false);
        String prompt = buildPrompt(request.getMessages());
        int maxTokens = request.getMaxTokens() != null ? request.getMaxTokens() : defaults.getMaxNewTokens();
        String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        long created = System.currentTimeMillis() / 1000;
        String model = request.getModel() != null ? request.getModel() : modelId;

        // Send initial chunk with role
        ChatCompletionChunk roleChunk = ChatCompletionChunk.builder()
                .id(completionId)
                .object("chat.completion.chunk")
                .created(created)
                .model(model)
                .choices(Collections.singletonList(
                        ChatCompletionChunk.Choice.builder()
                                .index(0)
                                .delta(ChatCompletionChunk.Delta.builder()
                                        .role("assistant")
                                        .build())
                                .build()))
                .build();
        chunkCallback.accept(roleChunk);

        SamplingConfig requestSampling = buildSamplingConfig(request, defaults);
        BatchRequestOptions batchOptions = buildBatchRequestOptions(request);
        StreamingStopFilter stopFilter = new StreamingStopFilter(batchOptions.getStopSequences());
        Consumer<String> emitSafeToken = token -> {
            if (cancelFlag.get() || stopFilter.isStopped()) {
                return;
            }
            String safe = stopFilter.push(token);
            if (!safe.isEmpty()) {
                ChatCompletionChunk chunk = ChatCompletionChunk.builder()
                        .id(completionId)
                        .object("chat.completion.chunk")
                        .created(created)
                        .model(model)
                        .choices(Collections.singletonList(
                                ChatCompletionChunk.Choice.builder()
                                        .index(0)
                                        .delta(ChatCompletionChunk.Delta.builder()
                                                .content(safe)
                                                .build())
                                        .build()))
                        .build();
                chunkCallback.accept(chunk);
            }
        };

        String finishReason = "stop";
        GenerationResult finalResult = null;
        if (batchEngine != null) {
            finalResult = submitToBatchEngine(
                    prompt, maxTokens, requestSampling, batchOptions, emitSafeToken, cancelFlag);
            finishReason = mapFinishReason(finalResult.getFinishReason());
        } else {
            synchronized (singleStreamLock) {
                SamplingConfig previousSampling = pipeline.getSamplingConfig();
                pipeline.setSamplingConfig(requestSampling);
                try {
                    pipeline.generateStream(prompt, maxTokens, token -> {
                        if (cancelFlag.get() || stopFilter.isStopped()) {
                            pipeline.cancelActiveGeneration();
                            return;
                        }
                        emitSafeToken.accept(token);
                        if (stopFilter.isStopped()) {
                            pipeline.cancelActiveGeneration();
                        }
                    });
                } finally {
                    pipeline.setSamplingConfig(previousSampling);
                }
            }
        }

        if (!cancelFlag.get()) {
            String trailing = stopFilter.flush();
            if (!trailing.isEmpty()) {
                chunkCallback.accept(ChatCompletionChunk.builder()
                        .id(completionId)
                        .object("chat.completion.chunk")
                        .created(created)
                        .model(model)
                        .choices(Collections.singletonList(
                                ChatCompletionChunk.Choice.builder()
                                        .index(0)
                                        .delta(ChatCompletionChunk.Delta.builder()
                                                .content(trailing)
                                                .build())
                                        .build()))
                        .build());
            }

            boolean includeUsage = request.getStreamOptions() != null
                    && Boolean.TRUE.equals(request.getStreamOptions().getIncludeUsage());
            ChatCompletionResponse.Usage usage = (includeUsage && finalResult != null)
                    ? ChatCompletionResponse.Usage.builder()
                            .promptTokens(finalResult.getPromptTokenCount())
                            .completionTokens(finalResult.getGeneratedTokenCount())
                            .totalTokens(finalResult.getTotalTokenCount())
                            .build()
                    : null;

            // Send final chunk with finish_reason (and optional usage when stream_options.include_usage=true)
            ChatCompletionChunk finalChunk = ChatCompletionChunk.builder()
                    .id(completionId)
                    .object("chat.completion.chunk")
                    .created(created)
                    .model(model)
                    .choices(Collections.singletonList(
                            ChatCompletionChunk.Choice.builder()
                                    .index(0)
                                    .delta(ChatCompletionChunk.Delta.builder().build())
                                    .finishReason(finishReason)
                                    .build()))
                    .usage(usage)
                    .build();
            chunkCallback.accept(finalChunk);
            doneCallback.run();
        }
    }

    private BatchRequestOptions buildBatchRequestOptions(ChatCompletionRequest request) {
        if (request == null) {
            return BatchRequestOptions.DEFAULT;
        }
        int priority = request.getPriority() != null ? request.getPriority() : 0;
        long deadline = (request.getTimeoutMs() != null && request.getTimeoutMs() > 0L)
                ? System.currentTimeMillis() + request.getTimeoutMs()
                : 0L;
        String adapterId = request.getAdapterId();
        List<String> stops = request.getStop() != null ? request.getStop() : Collections.emptyList();
        TextConstraint constraint = null;
        if (request.getResponseFormat() != null && request.getResponseFormat().getType() != null) {
            String fmt = request.getResponseFormat().getType();
            if ("json_object".equalsIgnoreCase(fmt) || "json_schema".equalsIgnoreCase(fmt)) {
                constraint = new JsonObjectConstraint();
            }
        }
        if (priority == 0 && deadline == 0L && adapterId == null && stops.isEmpty() && constraint == null) {
            return BatchRequestOptions.DEFAULT;
        }
        return BatchRequestOptions.builder()
                .priority(priority)
                .deadlineEpochMs(deadline)
                .adapterId(adapterId)
                .stopSequences(stops)
                .textConstraint(constraint)
                .build();
    }

    /**
     * Converts a GenerationResult to an OpenAI-compatible response (including parsed tool_calls when tools are requested).
     */
    private ChatCompletionResponse toResponse(GenerationResult result, ChatCompletionRequest request) {
        String requestModel = request != null ? request.getModel() : null;
        String model = requestModel != null ? requestModel : modelId;
        String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        String text = result.getText();
        List<ChatCompletionResponse.ToolCall> toolCalls = null;
        String finishReason = mapFinishReason(result.getFinishReason());
        if (request != null && request.getTools() != null && !request.getTools().isEmpty()
                && text != null && !text.isBlank()) {
            String normalizedText = chatTemplate != null
                    ? chatTemplate.parseAssistantOutput(text).getContent()
                    : text;
            ToolCallParser.ParseResult parsed = ToolCallParser.parse(normalizedText);
            if (parsed.hasToolCalls()) {
                toolCalls = new ArrayList<>();
                int idx = 0;
                for (ChatTemplate.ToolCall tc : parsed.getToolCalls()) {
                    String argsJson = tc.getArguments() != null
                            ? new JsonObject(tc.getArguments()).encode()
                            : "{}";
                    toolCalls.add(ChatCompletionResponse.ToolCall.builder()
                            .index(idx++)
                            .id(tc.getId() != null ? tc.getId() : "call_" + idx)
                            .type("function")
                            .function(ChatCompletionResponse.ToolFunction.builder()
                                    .name(tc.getName())
                                    .arguments(argsJson)
                                    .build())
                            .build());
                }
                text = parsed.getContent();
                finishReason = "tool_calls";
            }
        }

        return ChatCompletionResponse.builder()
                .id(completionId)
                .object("chat.completion")
                .created(System.currentTimeMillis() / 1000)
                .model(model)
                .choices(Collections.singletonList(
                        ChatCompletionResponse.Choice.builder()
                                .index(0)
                                .message(ChatCompletionResponse.Message.builder()
                                        .role("assistant")
                                        .content(text)
                                        .toolCalls(toolCalls)
                                        .build())
                                .finishReason(finishReason)
                                .build()))
                .usage(ChatCompletionResponse.Usage.builder()
                        .promptTokens(result.getPromptTokenCount())
                        .completionTokens(result.getGeneratedTokenCount())
                        .totalTokens(result.getTotalTokenCount())
                        .build())
                .build();
    }

    /**
     * Maps DL4J FinishReason enum to OpenAI finish_reason string.
     */
    private String mapFinishReason(GenerationResult.FinishReason reason) {
        if (reason == null) {
            return "stop";
        }
        switch (reason) {
            case EOS:
            case STOP_SEQUENCE:
                return "stop";
            case MAX_TOKENS:
                return "length";
            case CANCELLED:
            case ERROR:
            default:
                return "stop";
        }
    }

    public String getModelId() {
        return modelId;
    }

    /** Health & telemetry payload for GET /health. */
    public Map<String, Object> getHealthStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("status", "ok");
        status.put("modelId", modelId);
        status.put("continuousBatching", batchEngine != null);
        AutoFitAdmissionPlanner.AdmissionReceipt receipt = batchEngine != null
                ? batchEngine.getAdmissionReceipt()
                : (pipeline != null ? pipeline.getAdmissionReceipt() : null);
        if (receipt != null) {
            Map<String, Object> receiptMap = new LinkedHashMap<>();
            receiptMap.put("admitted", receipt.isAdmitted());
            if (receipt.getRefusalReason() != null && !receipt.getRefusalReason().isBlank()) {
                receiptMap.put("refusalReason", receipt.getRefusalReason());
            }
            receiptMap.put("contextTokens", receipt.getContextTokens());
            receiptMap.put("parallelStreams", receipt.getParallelStreams());
            receiptMap.put("totalRequiredBytes", receipt.getTotalRequiredBytes());
            receiptMap.put("availableDeviceBytes", receipt.getAvailableDeviceBytes());
            receiptMap.put("headroomBytes", receipt.getHeadroomBytes());
            status.put("admissionReceipt", receiptMap);
        }
        if (batchEngine != null) {
            ContinuousBatchEngine.EngineStats stats = batchEngine.getStats();
            Map<String, Object> batchStats = new LinkedHashMap<>();
            batchStats.put("maxStreams", batchEngine.getConfig().getMaxStreams());
            batchStats.put("activeStreams", batchEngine.getScheduler().getActiveCount());
            batchStats.put("queuedStreams", batchEngine.getScheduler().getWaitingCount() + pendingBatchQueue.size());
            batchStats.put("requestsSubmitted", stats.getRequestsSubmitted());
            batchStats.put("requestsCompleted", stats.getRequestsCompleted());
            batchStats.put("requestsCancelled", stats.getRequestsCancelled());
            batchStats.put("averageDecodeBatchSize", stats.averageDecodeBatchSize());
            batchStats.put("prefixBlocksShared", stats.getPrefixBlocksShared());
            batchStats.put("prefixTokensSkipped", stats.getPrefixTokensSkipped());
            batchStats.put("persistentPrefixHits", stats.getPersistentPrefixHits());
            batchStats.put("kvPoolUtilization", batchEngine.getKvPoolUtilization());
            batchStats.put("preemptionsExecuted", stats.getPreemptionsExecuted());
            batchStats.put("requestsExpired", stats.getRequestsExpired());
            batchStats.put("speculativeTokensAccepted", stats.getSpeculativeTokensAccepted());
            batchStats.put("ttftP50Ms", stats.getTtftP50Ms());
            batchStats.put("ttftP95Ms", stats.getTtftP95Ms());
            batchStats.put("itlP50Ms", stats.getItlP50Ms());
            batchStats.put("itlP95Ms", stats.getItlP95Ms());
            batchStats.put("queueWaitP50Ms", stats.getQueueWaitP50Ms());
            batchStats.put("queueWaitP95Ms", stats.getQueueWaitP95Ms());
            status.put("batchStats", batchStats);
        }
        return status;
    }

    /** Prometheus exposition metrics for GET /metrics. */
    public String getPrometheusMetrics() {
        String label = modelId == null ? "unknown" : modelId.replace("\"", "\\\"");
        if (batchEngine == null) {
            return "# HELP kompile_openai_continuous_batching Whether continuous batching is active\n"
                    + "# TYPE kompile_openai_continuous_batching gauge\n"
                    + "kompile_openai_continuous_batching{model=\"" + label + "\"} 0\n";
        }
        ContinuousBatchEngine.EngineStats stats = batchEngine.getStats();
        return "# HELP kompile_openai_active_streams Active concurrent streams\n"
                + "# TYPE kompile_openai_active_streams gauge\n"
                + "kompile_openai_active_streams{model=\"" + label + "\"} "
                + batchEngine.getScheduler().getActiveCount() + "\n"
                + "# HELP kompile_openai_queued_streams Queued waiting requests\n"
                + "# TYPE kompile_openai_queued_streams gauge\n"
                + "kompile_openai_queued_streams{model=\"" + label + "\"} "
                + (batchEngine.getScheduler().getWaitingCount() + pendingBatchQueue.size()) + "\n"
                + "# HELP kompile_openai_kv_pool_utilization Active paged KV pool utilization (0..1)\n"
                + "# TYPE kompile_openai_kv_pool_utilization gauge\n"
                + "kompile_openai_kv_pool_utilization{model=\"" + label + "\"} "
                + batchEngine.getKvPoolUtilization() + "\n"
                + "# HELP kompile_openai_ttft_ms Time-to-first-token latency quantiles in ms\n"
                + "# TYPE kompile_openai_ttft_ms summary\n"
                + "kompile_openai_ttft_ms{model=\"" + label + "\",quantile=\"0.5\"} " + stats.getTtftP50Ms() + "\n"
                + "kompile_openai_ttft_ms{model=\"" + label + "\",quantile=\"0.95\"} " + stats.getTtftP95Ms() + "\n"
                + "kompile_openai_ttft_ms{model=\"" + label + "\",quantile=\"0.99\"} " + stats.getTtftP99Ms() + "\n"
                + "# HELP kompile_openai_itl_ms Inter-token latency quantiles in ms\n"
                + "# TYPE kompile_openai_itl_ms summary\n"
                + "kompile_openai_itl_ms{model=\"" + label + "\",quantile=\"0.5\"} " + stats.getItlP50Ms() + "\n"
                + "kompile_openai_itl_ms{model=\"" + label + "\",quantile=\"0.95\"} " + stats.getItlP95Ms() + "\n"
                + "kompile_openai_itl_ms{model=\"" + label + "\",quantile=\"0.99\"} " + stats.getItlP99Ms() + "\n";
    }

    private GenerationResult submitToBatchEngine(
            String prompt,
            int maxTokens,
            SamplingConfig sampling,
            BatchRequestOptions batchOptions,
            Consumer<String> deltaCallback,
            AtomicBoolean clientCancelled) {
        if (closed.get()) {
            throw new IllegalStateException("ModelBridge is closed");
        }
        int maxQueue = batchEngine.getConfig().getMaxQueueDepth();
        if (maxQueue > 0) {
            int depth = batchEngine.getScheduler().getWaitingCount() + pendingBatchQueue.size();
            if (depth >= maxQueue) {
                throw new ContinuousBatchScheduler.QueueFullException(depth, maxQueue, 1);
            }
        }
        PendingBatchRequest pending = new PendingBatchRequest(
                prompt, maxTokens, sampling, batchOptions, deltaCallback, clientCancelled);
        pendingBatchQueue.add(pending);
        signalBatchLoop();
        try {
            return pending.future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelPendingRequest(pending);
            throw new IllegalStateException("Interrupted waiting for batched generation", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Batched generation failed", cause);
        }
    }

    private void cancelPendingRequest(PendingBatchRequest pending) {
        pending.clientCancelled.set(true);
        int reqId = pending.engineRequestId;
        if (reqId > 0 && batchEngine != null) {
            batchEngine.cancel(reqId);
            signalBatchLoop();
        }
    }

    private void runBatchLoop() {
        List<PendingBatchRequest> inFlight = new ArrayList<>();
        while (!closed.get()) {
            wakeLock.lock();
            try {
                while (!closed.get() && pendingBatchQueue.isEmpty() && !batchEngine.getScheduler().hasWork()) {
                    wakeCondition.awaitUninterruptibly();
                }
            } finally {
                wakeLock.unlock();
            }
            if (closed.get()) {
                break;
            }
            try {
                while (!closed.get()) {
                    PendingBatchRequest pending;
                    while ((pending = pendingBatchQueue.poll()) != null) {
                        if (pending.clientCancelled.get()) {
                            pending.future.complete(GenerationResult.builder()
                                    .text("")
                                    .finishReason(GenerationResult.FinishReason.CANCELLED)
                                    .build());
                            continue;
                        }
                        int reqId = nextExpectedRequestId.getAndIncrement();
                        pending.engineRequestId = reqId;
                        Consumer<Integer> tokenConsumer = buildTokenDeltaConsumer(pending);
                        inFlight.add(pending);
                        PendingBatchRequest ref = pending;
                        CompletableFuture<GenerationResult> engineFuture = batchEngine.submit(
                                pending.prompt, pending.maxTokens, pending.sampling, tokenConsumer, pending.batchOptions);
                        engineFuture.whenComplete((res, err) -> {
                            if (err != null) {
                                ref.future.completeExceptionally(err);
                            } else {
                                ref.future.complete(res);
                            }
                        });
                    }
                    inFlight.removeIf(req -> {
                        if (req.future.isDone()) {
                            return true;
                        }
                        if (req.clientCancelled.get() && req.engineRequestId > 0) {
                            batchEngine.cancel(req.engineRequestId);
                        }
                        return false;
                    });
                    if (!batchEngine.getScheduler().hasWork()) {
                        break;
                    }
                    batchEngine.step();
                }
            } catch (Throwable t) {
                log.error("ContinuousBatchEngine loop failure", t);
                for (PendingBatchRequest req : inFlight) {
                    req.future.completeExceptionally(t);
                }
                inFlight.clear();
            }
        }
    }

    private Consumer<Integer> buildTokenDeltaConsumer(PendingBatchRequest req) {
        if (req.deltaCallback == null || tokenizer == null) {
            return null;
        }
        List<Integer> emitted = new ArrayList<>();
        String[] prevText = new String[]{""};
        return tokenId -> {
            if (req.clientCancelled.get()) {
                if (req.engineRequestId > 0) {
                    batchEngine.cancel(req.engineRequestId);
                }
                return;
            }
            emitted.add(tokenId);
            int[] ids = new int[emitted.size()];
            for (int i = 0; i < ids.length; i++) {
                ids[i] = emitted.get(i);
            }
            String decoded = tokenizer.decode(ids, true);
            if (decoded != null && decoded.length() > prevText[0].length()
                    && decoded.startsWith(prevText[0])) {
                String delta = decoded.substring(prevText[0].length());
                prevText[0] = decoded;
                if (!delta.isEmpty()) {
                    req.deltaCallback.accept(delta);
                }
            }
        };
    }

    private void signalBatchLoop() {
        wakeLock.lock();
        try {
            wakeCondition.signalAll();
        } finally {
            wakeLock.unlock();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        signalBatchLoop();
        if (batchLoopThread != null) {
            try {
                batchLoopThread.join(5_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (batchEngine != null) {
            batchEngine.close();
        }
    }
}
