package ai.kompile.serving.openai;

import ai.kompile.serving.openai.dto.ChatCompletionRequest;
import ai.kompile.serving.openai.dto.ChatCompletionResponse;
import ai.kompile.serving.openai.dto.ChatCompletionChunk;
import ai.kompile.serving.openai.dto.CompletionRequest;
import ai.kompile.serving.openai.dto.CompletionResponse;
import ai.kompile.serving.openai.dto.EmbeddingRequest;
import ai.kompile.serving.openai.dto.EmbeddingResponse;
import io.vertx.core.json.JsonObject;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.eclipse.deeplearning4j.llm.generation.GenerationResult;
import org.eclipse.deeplearning4j.llm.generation.ToolCallParser;
import org.eclipse.deeplearning4j.llm.generation.batch.BatchRequestOptions;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchEngine;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchScheduler;
import org.eclipse.deeplearning4j.llm.generation.batch.MultiLoraAdapterRegistry;
import org.eclipse.deeplearning4j.llm.generation.batch.StreamingStopFilter;
import org.eclipse.deeplearning4j.llm.generation.constraint.JsonObjectConstraint;
import org.eclipse.deeplearning4j.llm.generation.constraint.JsonSchemaConstraint;
import org.eclipse.deeplearning4j.llm.generation.constraint.TextConstraint;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.eclipse.deeplearning4j.llm.tokenizer.ChatTemplate;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.execution.AutoFitAdmissionPlanner;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

        int resolvedMaxTokens = request.getMaxCompletionTokens() != null
                ? request.getMaxCompletionTokens()
                : (request.getMaxTokens() != null ? request.getMaxTokens() : base.getMaxNewTokens());

        return base.toBuilder()
                .temperature(temperature)
                .doSample(doSample)
                .topP(request.getTopP() != null ? request.getTopP() : base.getTopP())
                .maxNewTokens(resolvedMaxTokens)
                .seed(request.getSeed() != null ? request.getSeed() : base.getSeed())
                .frequencyPenalty(request.getFrequencyPenalty() != null
                        ? request.getFrequencyPenalty() : base.getFrequencyPenalty())
                .presencePenalty(request.getPresencePenalty() != null
                        ? request.getPresencePenalty() : base.getPresencePenalty())
                .build();
    }

    /**
     * Performs non-streaming generation and returns an OpenAI-compatible response.
     * Supports {@code n > 1} parallel completions sharing one prompt prefix via {@link ContinuousBatchEngine}
     * when configured; otherwise serializes onto the single-stream {@link GenerationPipeline}.
     */
    public ChatCompletionResponse generate(
            ChatCompletionRequest request,
            SamplingConfig defaults) {
        String prompt = buildPrompt(request.getMessages());
        int maxTokens = request.getMaxCompletionTokens() != null
                ? request.getMaxCompletionTokens()
                : (request.getMaxTokens() != null ? request.getMaxTokens() : defaults.getMaxNewTokens());
        int n = request.getN() != null ? Math.max(1, request.getN()) : 1;

        log.debug("Generating with prompt length={}, maxTokens={}, n={}", prompt.length(), maxTokens, n);

        SamplingConfig requestSampling = buildSamplingConfig(request, defaults);
        BatchRequestOptions batchOptions = buildBatchRequestOptions(request);
        if (batchEngine != null) {
            if (n == 1) {
                GenerationResult result = submitToBatchEngine(
                        prompt, maxTokens, requestSampling, batchOptions, null, new AtomicBoolean(false));
                return toResponse(Collections.singletonList(result), request);
            }
            List<PendingBatchRequest> pendingList = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                SamplingConfig laneSampling = (requestSampling.getSeed() != null && requestSampling.getSeed() >= 0L)
                        ? requestSampling.toBuilder().seed(requestSampling.getSeed() + i).build()
                        : requestSampling;
                pendingList.add(enqueueBatchRequest(
                        prompt, maxTokens, laneSampling, batchOptions, null, new AtomicBoolean(false)));
            }
            List<GenerationResult> results = awaitBatchRequests(pendingList);
            return toResponse(results, request);
        }
        List<GenerationResult> results = new ArrayList<>(n);
        synchronized (singleStreamLock) {
            for (int i = 0; i < n; i++) {
                SamplingConfig laneSampling = (requestSampling.getSeed() != null && requestSampling.getSeed() >= 0L)
                        ? requestSampling.toBuilder().seed(requestSampling.getSeed() + i).build()
                        : requestSampling;
                results.add(pipeline.generate(prompt, maxTokens, laneSampling));
            }
        }
        return toResponse(results, request);
    }

    /** OpenAI legacy {@code POST /v1/completions} supporting single or batched prompts and {@code n >= 1}. */
    public CompletionResponse generateCompletion(
            CompletionRequest request,
            SamplingConfig defaults) {
        List<String> prompts = extractStringList(request.getPrompt());
        if (prompts.isEmpty()) {
            throw new IllegalArgumentException("prompt must not be empty");
        }
        SamplingConfig base = defaults != null ? defaults : SamplingConfig.defaultConfig();
        int maxTokens = request.getMaxTokens() != null ? request.getMaxTokens() : base.getMaxNewTokens();
        int n = request.getN() != null ? Math.max(1, request.getN()) : 1;
        double temperature = request.getTemperature() != null ? request.getTemperature() : base.getTemperature();
        boolean doSample = request.getTemperature() != null ? temperature > 0.0 : base.isDoSample() && temperature > 0.0;
        SamplingConfig sampling = base.toBuilder()
                .temperature(temperature)
                .doSample(doSample)
                .topP(request.getTopP() != null ? request.getTopP() : base.getTopP())
                .maxNewTokens(maxTokens)
                .seed(request.getSeed() != null ? request.getSeed() : base.getSeed())
                .frequencyPenalty(request.getFrequencyPenalty() != null
                        ? request.getFrequencyPenalty() : base.getFrequencyPenalty())
                .presencePenalty(request.getPresencePenalty() != null
                        ? request.getPresencePenalty() : base.getPresencePenalty())
                .build();

        String resolvedAdapterId = resolveAdapterId(request.getAdapterId(), request.getModel());
        BatchRequestOptions.BatchRequestOptionsBuilder optsBuilder = BatchRequestOptions.builder()
                .priority(request.getPriority() != null ? request.getPriority() : 0)
                .deadlineEpochMs(request.getTimeoutMs() != null && request.getTimeoutMs() > 0L
                        ? System.currentTimeMillis() + request.getTimeoutMs() : 0L)
                .adapterId(resolvedAdapterId)
                .stopSequences(request.getStop() != null ? request.getStop() : Collections.emptyList())
                .logitBias(parseLogitBias(request.getLogitBias()));
        if (request.getLogprobs() != null && request.getLogprobs() > 0) {
            optsBuilder.includeLogprobs(true).topLogprobs(Math.min(20, request.getLogprobs()));
        }
        BatchRequestOptions batchOptions = optsBuilder.build();

        List<GenerationResult> allResults;
        if (batchEngine != null) {
            List<PendingBatchRequest> pending = new ArrayList<>(prompts.size() * n);
            for (String p : prompts) {
                for (int i = 0; i < n; i++) {
                    SamplingConfig laneSampling = (sampling.getSeed() != null && sampling.getSeed() >= 0L)
                            ? sampling.toBuilder().seed(sampling.getSeed() + i).build()
                            : sampling;
                    pending.add(enqueueBatchRequest(
                            p, maxTokens, laneSampling, batchOptions, null, new AtomicBoolean(false)));
                }
            }
            allResults = awaitBatchRequests(pending);
        } else {
            allResults = new ArrayList<>(prompts.size() * n);
            synchronized (singleStreamLock) {
                for (String p : prompts) {
                    for (int i = 0; i < n; i++) {
                        allResults.add(pipeline.generate(p, maxTokens, sampling));
                    }
                }
            }
        }

        List<CompletionResponse.Choice> choices = new ArrayList<>(allResults.size());
        int promptTokens = 0;
        int completionTokens = 0;
        for (int i = 0; i < allResults.size(); i++) {
            GenerationResult r = allResults.get(i);
            promptTokens += r.getPromptTokenCount();
            completionTokens += r.getGeneratedTokenCount();
            choices.add(CompletionResponse.Choice.builder()
                    .index(i)
                    .text(r.getText())
                    .logprobs(toOpenAiLogprobs(r))
                    .finishReason(mapFinishReason(r.getFinishReason()))
                    .build());
        }
        String model = request.getModel() != null ? request.getModel() : modelId;
        return CompletionResponse.builder()
                .id("cmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24))
                .object("text_completion")
                .created(System.currentTimeMillis() / 1000)
                .model(model)
                .choices(choices)
                .usage(ChatCompletionResponse.Usage.builder()
                        .promptTokens(promptTokens)
                        .completionTokens(completionTokens)
                        .totalTokens(promptTokens + completionTokens)
                        .build())
                .build();
    }

    /**
     * Streaming OpenAI-compatible {@code POST /v1/completions} SSE support with per-request
     * stop-sequence filtering, colon {@code model:adapter} routing, and disconnect cancellation.
     */
    public void generateCompletionStreaming(
            CompletionRequest request,
            SamplingConfig defaults,
            Consumer<CompletionResponse> chunkCallback,
            Runnable doneCallback,
            AtomicBoolean clientCancelled) {
        List<String> prompts = extractStringList(request.getPrompt());
        if (prompts.isEmpty()) {
            throw new IllegalArgumentException("prompt must not be empty");
        }
        AtomicBoolean cancelFlag = clientCancelled != null ? clientCancelled : new AtomicBoolean(false);
        String prompt = prompts.get(0);
        String model = request.getModel() != null ? request.getModel() : modelId;
        String completionId = "cmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        long created = System.currentTimeMillis() / 1000;

        SamplingConfig base = defaults != null ? defaults : SamplingConfig.defaultConfig();
        double temp = request.getTemperature() != null ? request.getTemperature() : base.getTemperature();
        boolean doSample = request.getTemperature() != null ? temp > 0.0 : base.isDoSample() && temp > 0.0;
        int maxTokens = request.getMaxTokens() != null ? request.getMaxTokens() : base.getMaxNewTokens();
        SamplingConfig sampling = base.toBuilder()
                .temperature(temp)
                .doSample(doSample)
                .topP(request.getTopP() != null ? request.getTopP() : base.getTopP())
                .maxNewTokens(maxTokens)
                .seed(request.getSeed() != null ? request.getSeed() : base.getSeed())
                .frequencyPenalty(request.getFrequencyPenalty() != null
                        ? request.getFrequencyPenalty() : base.getFrequencyPenalty())
                .presencePenalty(request.getPresencePenalty() != null
                        ? request.getPresencePenalty() : base.getPresencePenalty())
                .build();

        String resolvedAdapterId = resolveAdapterId(request.getAdapterId(), request.getModel());
        List<String> stops = request.getStop() != null ? request.getStop() : Collections.emptyList();
        BatchRequestOptions batchOptions = BatchRequestOptions.builder()
                .priority(request.getPriority() != null ? request.getPriority() : 0)
                .deadlineEpochMs(request.getTimeoutMs() != null && request.getTimeoutMs() > 0L
                        ? System.currentTimeMillis() + request.getTimeoutMs() : 0L)
                .adapterId(resolvedAdapterId)
                .stopSequences(stops)
                .logitBias(parseLogitBias(request.getLogitBias()))
                .build();

        StreamingStopFilter stopFilter = new StreamingStopFilter(stops);
        Consumer<String> emitSafe = token -> {
            if (cancelFlag.get() || stopFilter.isStopped()) {
                return;
            }
            String safe = stopFilter.push(token);
            if (!safe.isEmpty()) {
                chunkCallback.accept(CompletionResponse.builder()
                        .id(completionId)
                        .object("text_completion")
                        .created(created)
                        .model(model)
                        .choices(Collections.singletonList(CompletionResponse.Choice.builder()
                                .index(0)
                                .text(safe)
                                .finishReason(null)
                                .build()))
                        .build());
            }
        };

        String finishReason = "stop";
        if (batchEngine != null) {
            GenerationResult res = submitToBatchEngine(
                    prompt, maxTokens, sampling, batchOptions, emitSafe, cancelFlag);
            finishReason = mapFinishReason(res.getFinishReason());
        } else {
            synchronized (singleStreamLock) {
                SamplingConfig prev = pipeline.getSamplingConfig();
                pipeline.setSamplingConfig(sampling);
                try {
                    pipeline.generateStream(prompt, maxTokens, token -> {
                        if (cancelFlag.get() || stopFilter.isStopped()) {
                            pipeline.cancelActiveGeneration();
                            return;
                        }
                        emitSafe.accept(token);
                        if (stopFilter.isStopped()) {
                            pipeline.cancelActiveGeneration();
                        }
                    });
                } finally {
                    pipeline.setSamplingConfig(prev);
                }
            }
        }

        if (!cancelFlag.get()) {
            String trailing = stopFilter.flush();
            if (!trailing.isEmpty()) {
                chunkCallback.accept(CompletionResponse.builder()
                        .id(completionId)
                        .object("text_completion")
                        .created(created)
                        .model(model)
                        .choices(Collections.singletonList(CompletionResponse.Choice.builder()
                                .index(0)
                                .text(trailing)
                                .finishReason(null)
                                .build()))
                        .build());
            }
            chunkCallback.accept(CompletionResponse.builder()
                    .id(completionId)
                    .object("text_completion")
                    .created(created)
                    .model(model)
                    .choices(Collections.singletonList(CompletionResponse.Choice.builder()
                            .index(0)
                            .text("")
                            .finishReason(finishReason)
                            .build()))
                    .build());
            doneCallback.run();
        }
    }

    /**
     * OpenAI-compatible batched {@code POST /v1/embeddings} endpoint using the loaded decoder's
     * token embedding table (mean-pooled + L2-normalized, with optional Matryoshka dimension truncation).
     */
    public EmbeddingResponse createEmbeddings(EmbeddingRequest request) {
        List<String> inputs = extractStringList(request.getInput());
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("input must not be empty");
        }
        Tokenizer activeTok = tokenizer;
        INDArray embedWeight = findEmbeddingTable();
        if (activeTok == null || embedWeight == null) {
            throw new UnsupportedOperationException(
                    "Loaded model does not expose a tokenizer and token embedding table for /v1/embeddings");
        }
        int totalTokens = 0;
        List<EmbeddingResponse.EmbeddingData> data = new ArrayList<>(inputs.size());
        int hiddenSize = (int) embedWeight.size(1);
        int dims = request.getDimensions() != null && request.getDimensions() > 0
                ? Math.min(request.getDimensions(), hiddenSize) : hiddenSize;
        long vocabSize = embedWeight.size(0);
        for (int idx = 0; idx < inputs.size(); idx++) {
            int[] ids = activeTok.encode(inputs.get(idx), true).getIds();
            if (ids == null || ids.length == 0) {
                ids = new int[]{0};
            }
            totalTokens += ids.length;
            double[] vec = new double[dims];
            for (int rawId : ids) {
                long clampedId = Math.max(0L, Math.min(vocabSize - 1L, rawId));
                for (int d = 0; d < dims; d++) {
                    vec[d] += embedWeight.getDouble(clampedId, d);
                }
            }
            double invCount = 1.0 / ids.length;
            double normSq = 0.0;
            for (int d = 0; d < dims; d++) {
                vec[d] *= invCount;
                normSq += vec[d] * vec[d];
            }
            double invNorm = normSq > 1e-12 ? 1.0 / Math.sqrt(normSq) : 1.0;
            List<Double> outVec = new ArrayList<>(dims);
            for (int d = 0; d < dims; d++) {
                outVec.add(vec[d] * invNorm);
            }
            data.add(EmbeddingResponse.EmbeddingData.builder()
                    .object("embedding")
                    .index(idx)
                    .embedding(outVec)
                    .build());
        }
        String model = request.getModel() != null ? request.getModel() : modelId;
        return EmbeddingResponse.builder()
                .object("list")
                .data(data)
                .model(model)
                .usage(EmbeddingResponse.Usage.builder()
                        .promptTokens(totalTokens)
                        .totalTokens(totalTokens)
                        .build())
                .build();
    }

    private INDArray findEmbeddingTable() {
        if (pipeline == null || pipeline.getDecoder() == null) {
            return null;
        }
        SameDiff decoder = pipeline.getDecoder();
        String[] candidates = new String[]{
                "token_embd.weight", "model.embed_tokens.weight", "embed_tokens.weight",
                "transformer.wte.weight", "wte.weight", "embeddings.word_embeddings.weight"
        };
        for (String name : candidates) {
            if (decoder.hasVariable(name)) {
                INDArray arr = decoder.getArrForVarName(name);
                if (arr != null && arr.rank() == 2) {
                    return arr;
                }
            }
        }
        for (SDVariable var : decoder.variables()) {
            String n = var.name();
            if (n != null && (n.contains("embed_tokens") || n.contains("token_embd") || n.endsWith("wte.weight"))) {
                INDArray arr = var.getArr();
                if (arr != null && arr.rank() == 2) {
                    return arr;
                }
            }
        }
        return null;
    }

    private static List<String> extractStringList(Object raw) {
        if (raw == null) {
            return Collections.emptyList();
        }
        if (raw instanceof String s) {
            return Collections.singletonList(s);
        }
        if (raw instanceof Iterable<?> it) {
            List<String> out = new ArrayList<>();
            for (Object item : it) {
                if (item != null) {
                    out.add(String.valueOf(item));
                }
            }
            return out;
        }
        return Collections.singletonList(String.valueOf(raw));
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
        boolean toolsRequested = request.getTools() != null && !request.getTools().isEmpty();
        StringBuilder rawToolStreamBuf = toolsRequested ? new StringBuilder() : null;
        AtomicBoolean holdingToolEnvelope = new AtomicBoolean(false);
        Consumer<String> emitSafeToken = token -> {
            if (cancelFlag.get() || stopFilter.isStopped()) {
                return;
            }
            String safe = stopFilter.push(token);
            if (!safe.isEmpty()) {
                if (toolsRequested) {
                    rawToolStreamBuf.append(safe);
                    String trimmed = rawToolStreamBuf.toString().stripLeading();
                    if (trimmed.startsWith("<tool_call>") || trimmed.startsWith("{")
                            || "<tool_call>".startsWith(trimmed)) {
                        holdingToolEnvelope.set(true);
                        return;
                    }
                    if (holdingToolEnvelope.get()) {
                        return;
                    }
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
                if (toolsRequested) {
                    rawToolStreamBuf.append(trailing);
                }
                if (!holdingToolEnvelope.get()) {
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
            }

            if (toolsRequested) {
                String rawToolText = rawToolStreamBuf.toString();
                if (rawToolText.isEmpty() && finalResult != null && finalResult.getText() != null) {
                    rawToolText = finalResult.getText();
                }
                List<ChatCompletionResponse.ToolCall> parsedToolCalls = parseToolCalls(rawToolText, request.getTools());
                if (parsedToolCalls != null && !parsedToolCalls.isEmpty()) {
                    chunkCallback.accept(ChatCompletionChunk.builder()
                            .id(completionId)
                            .object("chat.completion.chunk")
                            .created(created)
                            .model(model)
                            .choices(Collections.singletonList(
                                    ChatCompletionChunk.Choice.builder()
                                            .index(0)
                                            .delta(ChatCompletionChunk.Delta.builder()
                                                    .toolCalls(parsedToolCalls)
                                                    .build())
                                            .build()))
                            .build());
                    finishReason = "tool_calls";
                } else if (holdingToolEnvelope.get() && !rawToolText.isEmpty()) {
                    // Looked like a tool prefix initially but wasn't a valid tool call: flush as normal content.
                    chunkCallback.accept(ChatCompletionChunk.builder()
                            .id(completionId)
                            .object("chat.completion.chunk")
                            .created(created)
                            .model(model)
                            .choices(Collections.singletonList(
                                    ChatCompletionChunk.Choice.builder()
                                            .index(0)
                                            .delta(ChatCompletionChunk.Delta.builder()
                                                    .content(rawToolText)
                                                    .build())
                                            .build()))
                            .build());
                }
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

            ChatCompletionResponse.Logprobs streamLogprobs = (Boolean.TRUE.equals(request.getLogprobs()) && finalResult != null)
                    ? toOpenAiLogprobs(finalResult)
                    : null;

            // Send final chunk with finish_reason (and optional usage/logprobs when requested)
            ChatCompletionChunk finalChunk = ChatCompletionChunk.builder()
                    .id(completionId)
                    .object("chat.completion.chunk")
                    .created(created)
                    .model(model)
                    .choices(Collections.singletonList(
                            ChatCompletionChunk.Choice.builder()
                                    .index(0)
                                    .delta(ChatCompletionChunk.Delta.builder().build())
                                    .logprobs(streamLogprobs)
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
        String adapterId = resolveAdapterId(request.getAdapterId(), request.getModel());
        List<String> stops = request.getStop() != null ? request.getStop() : Collections.emptyList();
        TextConstraint constraint = null;
        if (request.getResponseFormat() != null && request.getResponseFormat().getType() != null) {
            String fmt = request.getResponseFormat().getType();
            if ("json_schema".equalsIgnoreCase(fmt)
                    && request.getResponseFormat().getJsonSchema() != null
                    && !request.getResponseFormat().getJsonSchema().isEmpty()) {
                constraint = new JsonSchemaConstraint(request.getResponseFormat().getJsonSchema());
            } else if ("json_object".equalsIgnoreCase(fmt) || "json_schema".equalsIgnoreCase(fmt)) {
                constraint = new JsonObjectConstraint();
            }
        }
        Map<Integer, Float> logitBias = parseLogitBias(request.getLogitBias());
        boolean includeLogprobs = Boolean.TRUE.equals(request.getLogprobs());
        int topLogprobs = request.getTopLogprobs() != null ? Math.max(0, Math.min(20, request.getTopLogprobs())) : 0;
        if (priority == 0 && deadline == 0L && adapterId == null && stops.isEmpty()
                && constraint == null && logitBias.isEmpty() && !includeLogprobs && topLogprobs == 0) {
            return BatchRequestOptions.DEFAULT;
        }
        return BatchRequestOptions.builder()
                .priority(priority)
                .deadlineEpochMs(deadline)
                .adapterId(adapterId)
                .stopSequences(stops)
                .textConstraint(constraint)
                .logitBias(logitBias)
                .includeLogprobs(includeLogprobs)
                .topLogprobs(topLogprobs)
                .build();
    }

    private static Map<Integer, Float> parseLogitBias(Map<String, Double> raw) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Integer, Float> parsed = new LinkedHashMap<>();
        for (Map.Entry<String, Double> e : raw.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            try {
                int tokId = Integer.parseInt(e.getKey().trim());
                if (tokId >= 0) {
                    parsed.put(tokId, e.getValue().floatValue());
                }
            } catch (NumberFormatException ignored) {
                // Ignore non-integer token keys
            }
        }
        return parsed;
    }

    private static List<ChatTemplate.Tool> toDeclaredTools(List<ChatCompletionRequest.Tool> requestedTools) {
        if (requestedTools == null || requestedTools.isEmpty()) {
            return Collections.emptyList();
        }
        List<ChatTemplate.Tool> declared = new ArrayList<>(requestedTools.size());
        for (ChatCompletionRequest.Tool t : requestedTools) {
            if (t != null && t.getFunction() != null && t.getFunction().getName() != null
                    && !t.getFunction().getName().isBlank()) {
                ChatCompletionRequest.FunctionSpec fn = t.getFunction();
                declared.add(ChatTemplate.Tool.function(fn.getName(), fn.getDescription(), fn.getParameters()));
            }
        }
        return declared;
    }

    private ToolCallParser.ParseResult parseToolCallResult(
            String rawText, List<ChatCompletionRequest.Tool> requestedTools) {
        String normalizedText = chatTemplate != null
                ? chatTemplate.parseAssistantOutput(rawText).getContent()
                : rawText;
        List<ChatTemplate.Tool> declared = toDeclaredTools(requestedTools);
        ToolCallParser.Protocol protocol = normalizedText.contains("<tool_call>")
                ? ToolCallParser.Protocol.XML
                : ToolCallParser.Protocol.JSON;
        return ToolCallParser.parse(normalizedText, declared, protocol);
    }

    private List<ChatCompletionResponse.ToolCall> parseToolCalls(
            String rawText, List<ChatCompletionRequest.Tool> requestedTools) {
        if (rawText == null || rawText.isBlank()) {
            return null;
        }
        ToolCallParser.ParseResult parsed = parseToolCallResult(rawText, requestedTools);
        if (!parsed.hasToolCalls()) {
            return null;
        }
        List<ChatCompletionResponse.ToolCall> toolCalls = new ArrayList<>();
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
        return toolCalls;
    }

    private static ChatCompletionResponse.Logprobs toOpenAiLogprobs(GenerationResult result) {
        if (result == null || result.getTokenLogprobs() == null || result.getTokenLogprobs().isEmpty()) {
            return null;
        }
        List<ChatCompletionResponse.TokenLogprob> content = new ArrayList<>(result.getTokenLogprobs().size());
        for (GenerationResult.TokenLogprob tlp : result.getTokenLogprobs()) {
            List<ChatCompletionResponse.TopLogprob> tops = null;
            if (tlp.getTopLogprobs() != null && !tlp.getTopLogprobs().isEmpty()) {
                tops = new ArrayList<>(tlp.getTopLogprobs().size());
                for (GenerationResult.TopLogprob top : tlp.getTopLogprobs()) {
                    tops.add(ChatCompletionResponse.TopLogprob.builder()
                            .token(top.getToken())
                            .logprob(top.getLogprob())
                            .build());
                }
            }
            content.add(ChatCompletionResponse.TokenLogprob.builder()
                    .token(tlp.getToken())
                    .logprob(tlp.getLogprob())
                    .topLogprobs(tops)
                    .build());
        }
        return ChatCompletionResponse.Logprobs.builder().content(content).build();
    }

    /**
     * Converts one or more GenerationResults ({@code n >= 1}) to an OpenAI-compatible response
     * including parsed {@code tool_calls} and optional {@code logprobs}.
     */
    private ChatCompletionResponse toResponse(List<GenerationResult> results, ChatCompletionRequest request) {
        String requestModel = request != null ? request.getModel() : null;
        String model = requestModel != null ? requestModel : modelId;
        String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        boolean toolsRequested = request != null && request.getTools() != null && !request.getTools().isEmpty();

        List<ChatCompletionResponse.Choice> choices = new ArrayList<>(results.size());
        int promptTokens = 0;
        int completionTokens = 0;
        for (int i = 0; i < results.size(); i++) {
            GenerationResult result = results.get(i);
            if (i == 0) {
                promptTokens = result.getPromptTokenCount();
            }
            completionTokens += result.getGeneratedTokenCount();
            String text = result.getText();
            List<ChatCompletionResponse.ToolCall> toolCalls = null;
            String finishReason = mapFinishReason(result.getFinishReason());
            if (toolsRequested && text != null && !text.isBlank()) {
                ToolCallParser.ParseResult parsed = parseToolCallResult(text, request.getTools());
                if (parsed.hasToolCalls()) {
                    toolCalls = parseToolCalls(text, request.getTools());
                    text = parsed.getContent();
                    finishReason = "tool_calls";
                }
            }
            choices.add(ChatCompletionResponse.Choice.builder()
                    .index(i)
                    .message(ChatCompletionResponse.Message.builder()
                            .role("assistant")
                            .content(text)
                            .toolCalls(toolCalls)
                            .build())
                    .logprobs(toOpenAiLogprobs(result))
                    .finishReason(finishReason)
                    .build());
        }

        return ChatCompletionResponse.builder()
                .id(completionId)
                .object("chat.completion")
                .created(System.currentTimeMillis() / 1000)
                .model(model)
                .choices(choices)
                .usage(ChatCompletionResponse.Usage.builder()
                        .promptTokens(promptTokens)
                        .completionTokens(completionTokens)
                        .totalTokens(promptTokens + completionTokens)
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

    /**
     * Resolve effective runtime LoRA adapter ID from explicit {@code adapter_id} or OpenAI
     * {@code model="base:adapterId"} syntax (e.g. {@code llama3:finance-lora}).
     */
    public String resolveAdapterId(String explicitAdapterId, String requestedModel) {
        if (explicitAdapterId != null && !explicitAdapterId.isBlank()) {
            return explicitAdapterId.trim();
        }
        if (requestedModel == null || requestedModel.isBlank()) {
            return null;
        }
        String trimmed = requestedModel.trim();
        if (modelId != null && !modelId.isBlank() && trimmed.startsWith(modelId + ":")) {
            String suffix = trimmed.substring(modelId.length() + 1).trim();
            return suffix.isEmpty() ? null : suffix;
        }
        int lastColon = trimmed.lastIndexOf(':');
        if (lastColon > 0 && lastColon + 1 < trimmed.length()) {
            String candidate = trimmed.substring(lastColon + 1).trim();
            MultiLoraAdapterRegistry reg = getAdapterRegistry();
            if (reg != null && !candidate.isEmpty() && reg.get(candidate) != null) {
                return candidate;
            }
        }
        return null;
    }

    /** Runtime multi-LoRA adapter registry backing this bridge (nullable when batching is disabled). */
    public MultiLoraAdapterRegistry getAdapterRegistry() {
        return batchEngine != null ? batchEngine.getAdapterRegistry() : null;
    }

    /** Snapshot of registered runtime LoRA adapter IDs. */
    public Set<String> listAdapterIds() {
        MultiLoraAdapterRegistry reg = getAdapterRegistry();
        return reg != null ? reg.listAdapterIds() : Collections.emptySet();
    }

    /** Structured descriptors of registered runtime LoRA adapters for {@code GET /v1/adapters}. */
    public List<Map<String, Object>> describeAdapters() {
        MultiLoraAdapterRegistry reg = getAdapterRegistry();
        return reg != null ? reg.describeAdapters() : Collections.emptyList();
    }

    /** Hot-load a HuggingFace PEFT LoRA adapter from disk without reloading the base model. */
    public Map<String, Object> loadAdapter(String adapterId, Path path) throws IOException {
        MultiLoraAdapterRegistry reg = getAdapterRegistry();
        if (reg == null) {
            throw new IllegalStateException("Runtime LoRA adapter registry requires continuous batching (--max-streams > 1)");
        }
        MultiLoraAdapterRegistry.LoraAdapter loaded = reg.loadFromDirectory(adapterId, path);
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("adapterId", loaded.getAdapterId());
        info.put("modelId", modelId + ":" + loaded.getAdapterId());
        info.put("rank", loaded.getRank());
        info.put("alpha", loaded.getAlpha());
        info.put("hasLmHead", loaded.getLmHeadAdapter() != null);
        info.put("projectionCount", loaded.getProjectionAdapters().size());
        return info;
    }

    /** Unregister and close a runtime LoRA adapter by ID. */
    public boolean unregisterAdapter(String adapterId) {
        MultiLoraAdapterRegistry reg = getAdapterRegistry();
        return reg != null && adapterId != null && reg.unregister(adapterId);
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
            MultiLoraAdapterRegistry adapterRegistry = batchEngine.getAdapterRegistry();
            Map<String, Object> batchStats = new LinkedHashMap<>();
            batchStats.put("maxStreams", batchEngine.getConfig().getMaxStreams());
            batchStats.put("activeStreams", batchEngine.getScheduler().getActiveCount());
            batchStats.put("queuedStreams", batchEngine.getScheduler().getWaitingCount() + pendingBatchQueue.size());
            batchStats.put("requestsSubmitted", stats.getRequestsSubmitted());
            batchStats.put("requestsCompleted", stats.getRequestsCompleted());
            batchStats.put("requestsCancelled", stats.getRequestsCancelled());
            batchStats.put("averageDecodeBatchSize", stats.averageDecodeBatchSize());
            batchStats.put("coBatchedSteps", stats.getCoBatchedSteps());
            batchStats.put("coBatchedPrefillTokens", stats.getCoBatchedPrefillTokens());
            batchStats.put("prefixBlocksShared", stats.getPrefixBlocksShared());
            batchStats.put("prefixTokensSkipped", stats.getPrefixTokensSkipped());
            batchStats.put("persistentPrefixHits", stats.getPersistentPrefixHits());
            batchStats.put("kvPoolUtilization", batchEngine.getKvPoolUtilization());
            if (batchEngine.getConfig().getKvCacheQuantFormat() != null) {
                batchStats.put("kvCacheQuantFormat", batchEngine.getConfig().getKvCacheQuantFormat().name());
            }
            if (batchEngine.getConfig().getActiveKvQuantFormat() != null) {
                batchStats.put("activeKvQuantFormat", batchEngine.getConfig().getActiveKvQuantFormat().name());
            }
            batchStats.put("activeKvMemoryBytes", batchEngine.getActiveKvMemoryBytes());
            batchStats.put("kvCompressionRatio", batchEngine.getKvMemoryCompressionRatio());
            batchStats.put("enableKvHostSwap", batchEngine.getConfig().isEnableKvHostSwap());
            batchStats.put("enableKvPreemption", batchEngine.getConfig().isEnableKvPreemption());
            batchStats.put("asyncDetokenizationEnabled", batchEngine.getConfig().isEnableAsyncDetokenization());
            batchStats.put("speculativeDrafter", batchEngine.getSpeculativeDrafterName());
            batchStats.put("preemptionsExecuted", stats.getPreemptionsExecuted());
            batchStats.put("requestsExpired", stats.getRequestsExpired());
            batchStats.put("speculativeTokensAccepted", stats.getSpeculativeTokensAccepted());
            batchStats.put("adapterRoutedTokens", stats.getAdapterRoutedTokens());
            batchStats.put("registeredAdapters", adapterRegistry == null ? 0 : adapterRegistry.size());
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

    /**
     * Structured JSON serving telemetry for {@code GET /v1/serving/stats}, consumed by
     * Kompile's standardized long-context goodput and KV-quantization economics evals.
     */
    public Map<String, Object> getServingStats() {
        Map<String, Object> out = new LinkedHashMap<>(getHealthStatus());
        out.put("timestampEpochMs", System.currentTimeMillis());
        out.put("servingEngine", "kompile-sdk-serving");
        if (batchEngine != null) {
            out.put("kvCacheQuantFormat", batchEngine.getConfig().getKvCacheQuantFormat() != null
                    ? batchEngine.getConfig().getKvCacheQuantFormat().name()
                    : "NONE");
            out.put("activeKvQuantFormat", batchEngine.getConfig().getActiveKvQuantFormat() != null
                    ? batchEngine.getConfig().getActiveKvQuantFormat().name()
                    : "NONE");
            out.put("enableKvHostSwap", batchEngine.getConfig().isEnableKvHostSwap());
            out.put("kvPoolUtilization", batchEngine.getKvPoolUtilization());
            out.put("activeKvMemoryBytes", batchEngine.getActiveKvMemoryBytes());
            out.put("kvCompressionRatio", batchEngine.getKvMemoryCompressionRatio());
        } else {
            out.put("kvCacheQuantFormat", "NONE");
            out.put("activeKvQuantFormat", "NONE");
            out.put("enableKvHostSwap", false);
            out.put("kvPoolUtilization", 0.0);
            out.put("activeKvMemoryBytes", 0L);
            out.put("kvCompressionRatio", 1.0);
        }
        return out;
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
        MultiLoraAdapterRegistry adapterReg = batchEngine.getAdapterRegistry();
        int registeredAdapters = adapterReg == null ? 0 : adapterReg.size();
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
                + "# HELP kompile_openai_active_kv_memory_bytes Active paged KV block memory footprint in bytes\n"
                + "# TYPE kompile_openai_active_kv_memory_bytes gauge\n"
                + "kompile_openai_active_kv_memory_bytes{model=\"" + label + "\"} "
                + batchEngine.getActiveKvMemoryBytes() + "\n"
                + "# HELP kompile_openai_kv_compression_ratio Effective active KV compression ratio vs FP16/FP32\n"
                + "# TYPE kompile_openai_kv_compression_ratio gauge\n"
                + "kompile_openai_kv_compression_ratio{model=\"" + label + "\"} "
                + batchEngine.getKvMemoryCompressionRatio() + "\n"
                + "# HELP kompile_openai_co_batched_steps_total Co-batched ragged prefill+decode steps\n"
                + "# TYPE kompile_openai_co_batched_steps_total counter\n"
                + "kompile_openai_co_batched_steps_total{model=\"" + label + "\"} "
                + stats.getCoBatchedSteps() + "\n"
                + "# HELP kompile_openai_adapter_routed_tokens_total Tokens decoded through runtime LoRA adapters\n"
                + "# TYPE kompile_openai_adapter_routed_tokens_total counter\n"
                + "kompile_openai_adapter_routed_tokens_total{model=\"" + label + "\"} "
                + stats.getAdapterRoutedTokens() + "\n"
                + "# HELP kompile_openai_registered_adapters Currently loaded runtime LoRA adapters\n"
                + "# TYPE kompile_openai_registered_adapters gauge\n"
                + "kompile_openai_registered_adapters{model=\"" + label + "\"} "
                + registeredAdapters + "\n"
                + "# HELP kompile_openai_speculative_tokens_accepted_total Speculative draft tokens accepted\n"
                + "# TYPE kompile_openai_speculative_tokens_accepted_total counter\n"
                + "kompile_openai_speculative_tokens_accepted_total{model=\"" + label + "\"} "
                + stats.getSpeculativeTokensAccepted() + "\n"
                + "# HELP kompile_openai_preemptions_total KV-pressure preemptions executed\n"
                + "# TYPE kompile_openai_preemptions_total counter\n"
                + "kompile_openai_preemptions_total{model=\"" + label + "\"} "
                + stats.getPreemptionsExecuted() + "\n"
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

    private PendingBatchRequest enqueueBatchRequest(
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
        return pending;
    }

    private List<GenerationResult> awaitBatchRequests(List<PendingBatchRequest> pendingList) {
        List<GenerationResult> out = new ArrayList<>(pendingList.size());
        for (PendingBatchRequest pending : pendingList) {
            try {
                out.add(pending.future.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                for (PendingBatchRequest rem : pendingList) {
                    cancelPendingRequest(rem);
                }
                throw new IllegalStateException("Interrupted waiting for batched generation", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException("Batched generation failed", cause);
            }
        }
        return out;
    }

    private GenerationResult submitToBatchEngine(
            String prompt,
            int maxTokens,
            SamplingConfig sampling,
            BatchRequestOptions batchOptions,
            Consumer<String> deltaCallback,
            AtomicBoolean clientCancelled) {
        PendingBatchRequest pending = enqueueBatchRequest(
                prompt, maxTokens, sampling, batchOptions, deltaCallback, clientCancelled);
        return awaitBatchRequests(Collections.singletonList(pending)).get(0);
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
