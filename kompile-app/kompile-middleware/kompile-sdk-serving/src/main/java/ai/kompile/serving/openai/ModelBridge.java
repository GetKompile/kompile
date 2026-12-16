package ai.kompile.serving.openai;

import ai.kompile.serving.openai.dto.ChatCompletionRequest;
import ai.kompile.serving.openai.dto.ChatCompletionResponse;
import ai.kompile.serving.openai.dto.ChatCompletionChunk;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.eclipse.deeplearning4j.llm.generation.GenerationResult;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchEngine;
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
        final Consumer<String> deltaCallback;
        final AtomicBoolean clientCancelled;
        final CompletableFuture<GenerationResult> future = new CompletableFuture<>();
        volatile int engineRequestId = -1;

        PendingBatchRequest(
                String prompt,
                int maxTokens,
                SamplingConfig sampling,
                Consumer<String> deltaCallback,
                AtomicBoolean clientCancelled) {
            this.prompt = prompt;
            this.maxTokens = maxTokens;
            this.sampling = sampling;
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
        if (batchEngine != null) {
            GenerationResult result = submitToBatchEngine(
                    prompt, maxTokens, requestSampling, null, new AtomicBoolean(false));
            return toResponse(result, request.getModel());
        }
        synchronized (singleStreamLock) {
            GenerationResult result = pipeline.generate(prompt, maxTokens, requestSampling);
            return toResponse(result, request.getModel());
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
     * Performs streaming generation with independent per-stream cancellation when the client disconnects.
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
        Consumer<String> emitTokenChunk = token -> {
            if (cancelFlag.get()) {
                return;
            }
            ChatCompletionChunk chunk = ChatCompletionChunk.builder()
                    .id(completionId)
                    .object("chat.completion.chunk")
                    .created(created)
                    .model(model)
                    .choices(Collections.singletonList(
                            ChatCompletionChunk.Choice.builder()
                                    .index(0)
                                    .delta(ChatCompletionChunk.Delta.builder()
                                            .content(token)
                                            .build())
                                    .build()))
                    .build();
            chunkCallback.accept(chunk);
        };

        String finishReason = "stop";
        if (batchEngine != null) {
            GenerationResult result = submitToBatchEngine(
                    prompt, maxTokens, requestSampling, emitTokenChunk, cancelFlag);
            finishReason = mapFinishReason(result.getFinishReason());
        } else {
            synchronized (singleStreamLock) {
                SamplingConfig previousSampling = pipeline.getSamplingConfig();
                pipeline.setSamplingConfig(requestSampling);
                try {
                    pipeline.generateStream(prompt, maxTokens, token -> {
                        if (cancelFlag.get()) {
                            pipeline.cancelActiveGeneration();
                            return;
                        }
                        emitTokenChunk.accept(token);
                    });
                } finally {
                    pipeline.setSamplingConfig(previousSampling);
                }
            }
        }

        if (!cancelFlag.get()) {
            // Send final chunk with finish_reason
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
                    .build();
            chunkCallback.accept(finalChunk);
            doneCallback.run();
        }
    }

    /**
     * Converts a GenerationResult to an OpenAI-compatible response.
     */
    private ChatCompletionResponse toResponse(GenerationResult result, String requestModel) {
        String model = requestModel != null ? requestModel : modelId;
        String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);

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
                                        .content(result.getText())
                                        .build())
                                .finishReason(mapFinishReason(result.getFinishReason()))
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
            status.put("batchStats", batchStats);
        }
        return status;
    }

    private GenerationResult submitToBatchEngine(
            String prompt,
            int maxTokens,
            SamplingConfig sampling,
            Consumer<String> deltaCallback,
            AtomicBoolean clientCancelled) {
        if (closed.get()) {
            throw new IllegalStateException("ModelBridge is closed");
        }
        PendingBatchRequest pending = new PendingBatchRequest(
                prompt, maxTokens, sampling, deltaCallback, clientCancelled);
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
                                pending.prompt, pending.maxTokens, pending.sampling, tokenConsumer);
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
