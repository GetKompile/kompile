package ai.kompile.serving.openai;

import ai.kompile.serving.openai.dto.ChatCompletionChunk;
import ai.kompile.serving.openai.dto.ChatCompletionRequest;
import ai.kompile.serving.openai.dto.ChatCompletionResponse;
import ai.kompile.serving.openai.dto.CompletionRequest;
import ai.kompile.serving.openai.dto.CompletionResponse;
import ai.kompile.serving.openai.dto.EmbeddingRequest;
import ai.kompile.serving.openai.dto.EmbeddingResponse;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.eclipse.deeplearning4j.llm.generation.GenerationResult;
import org.eclipse.deeplearning4j.llm.generation.batch.BatchRequestOptions;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchConfig;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchEngine;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchScheduler;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.eclipse.deeplearning4j.llm.tokenizer.Encoding;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.junit.jupiter.api.Test;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.execution.AutoFitAdmissionPlanner;
import org.nd4j.linalg.api.ndarray.INDArray;

import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ModelBridgeContinuousBatchTest {

    @Test
    void servesConcurrentOpenAiRequestsAndReportsHealthTelemetry() throws Exception {
        Tokenizer tokenizer = mock(Tokenizer.class);
        when(tokenizer.decode(any(int[].class), anyBoolean())).thenAnswer(inv -> {
            int[] ids = inv.getArgument(0);
            StringBuilder sb = new StringBuilder();
            for (int id : ids) {
                sb.append("tok").append(id).append(' ');
            }
            return sb.toString();
        });

        ContinuousBatchEngine engine = mock(ContinuousBatchEngine.class);
        ContinuousBatchScheduler scheduler = mock(ContinuousBatchScheduler.class);
        ContinuousBatchConfig cfg = ContinuousBatchConfig.builder().maxStreams(4).build();
        ContinuousBatchEngine.EngineStats stats = new ContinuousBatchEngine.EngineStats();
        AutoFitAdmissionPlanner.AdmissionReceipt receipt = mock(AutoFitAdmissionPlanner.AdmissionReceipt.class);
        when(receipt.isAdmitted()).thenReturn(true);
        when(receipt.getContextTokens()).thenReturn(4096);
        when(receipt.getParallelStreams()).thenReturn(4);
        when(receipt.getAvailableDeviceBytes()).thenReturn(8L * 1024L * 1024L * 1024L);
        when(receipt.getTotalRequiredBytes()).thenReturn(2L * 1024L * 1024L * 1024L);
        when(receipt.getHeadroomBytes()).thenReturn(6L * 1024L * 1024L * 1024L);

        Queue<Runnable> pendingCompletions = new ConcurrentLinkedQueue<>();
        CountDownLatch twoSubmitted = new CountDownLatch(2);
        AtomicInteger activeCount = new AtomicInteger(0);

        when(engine.getConfig()).thenReturn(cfg);
        when(engine.getScheduler()).thenReturn(scheduler);
        when(engine.getStats()).thenReturn(stats);
        when(engine.getAdmissionReceipt()).thenReturn(receipt);
        when(scheduler.hasWork()).thenAnswer(inv -> !pendingCompletions.isEmpty());
        when(scheduler.getActiveCount()).thenAnswer(inv -> activeCount.get());
        when(scheduler.getWaitingCount()).thenReturn(0);

        when(engine.submit(anyString(), anyInt(), any(SamplingConfig.class), any(), any()))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    Consumer<Integer> callback = (Consumer<Integer>) inv.getArgument(3);
                    CompletableFuture<GenerationResult> future = new CompletableFuture<>();
                    activeCount.incrementAndGet();
                    pendingCompletions.add(() -> {
                        if (callback != null) {
                            callback.accept(3);
                            callback.accept(4);
                        }
                        activeCount.decrementAndGet();
                        future.complete(GenerationResult.builder()
                                .text("tok3 tok4 ")
                                .promptTokenCount(4)
                                .generatedTokenCount(2)
                                .totalTokenCount(6)
                                .finishReason(GenerationResult.FinishReason.EOS)
                                .build());
                    });
                    twoSubmitted.countDown();
                    return future;
                });

        when(engine.step()).thenAnswer(inv -> {
            twoSubmitted.await(2, TimeUnit.SECONDS);
            int ran = 0;
            Runnable task;
            while ((task = pendingCompletions.poll()) != null) {
                task.run();
                ran++;
            }
            return ran;
        });

        GenerationPipeline pipeline = mock(GenerationPipeline.class);
        SamplingConfig defaults = SamplingConfig.greedy().toBuilder().maxNewTokens(3).build();

        try (ModelBridge bridge = new ModelBridge(pipeline, null, "test-model", engine, tokenizer)) {
            ChatCompletionRequest req = new ChatCompletionRequest();
            ChatCompletionRequest.Message msg = new ChatCompletionRequest.Message();
            msg.setRole("user");
            msg.setContent("hello");
            req.setMessages(List.of(msg));
            req.setMaxTokens(3);
            req.setStreamOptions(ChatCompletionRequest.StreamOptions.builder().includeUsage(true).build());

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<ChatCompletionChunk> streamedChunks = new CopyOnWriteArrayList<>();
                AtomicBoolean done = new AtomicBoolean(false);

                Future<ChatCompletionResponse> f1 = pool.submit(() -> bridge.generate(req, defaults));
                Future<?> f2 = pool.submit(() -> bridge.generateStreaming(
                        req, defaults, streamedChunks::add, () -> done.set(true), new AtomicBoolean(false)));

                ChatCompletionResponse r1 = f1.get(10, TimeUnit.SECONDS);
                f2.get(10, TimeUnit.SECONDS);

                assertNotNull(r1);
                assertFalse(r1.getChoices().isEmpty());
                assertEquals("tok3 tok4 ", r1.getChoices().get(0).getMessage().getContent());
                assertTrue(done.get(), "streaming completion should finish");
                assertTrue(streamedChunks.size() >= 3, "streaming should emit role + token + finish chunks");
                ChatCompletionChunk lastChunk = streamedChunks.get(streamedChunks.size() - 1);
                assertNotNull(lastChunk.getUsage(), "stream_options.include_usage=true must populate final chunk usage");
                assertEquals(6, lastChunk.getUsage().getTotalTokens());

                Map<String, Object> health = bridge.getHealthStatus();
                assertEquals("ok", health.get("status"));
                assertEquals(true, health.get("continuousBatching"));
                assertNotNull(health.get("admissionReceipt"));
                assertNotNull(health.get("batchStats"));
                String prom = bridge.getPrometheusMetrics();
                assertTrue(prom.contains("kompile_openai_ttft_ms"));
                assertTrue(prom.contains("kompile_openai_kv_pool_utilization"));
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void supportsParallelNChoicesLogprobsStreamingToolCallsCompletionsAndEmbeddings() throws Exception {
        Tokenizer tokenizer = mock(Tokenizer.class);
        Encoding enc = mock(Encoding.class);
        when(enc.getIds()).thenReturn(new int[]{1, 2});
        when(tokenizer.encode(anyString(), anyBoolean())).thenReturn(enc);

        GenerationPipeline pipeline = mock(GenerationPipeline.class);
        double[][] embedRows = new double[][]{
                {1.0, 0.0, 0.0, 0.0},
                {0.0, 3.0, 4.0, 0.0},
                {0.0, 0.0, 0.0, 2.0}
        };
        INDArray embedArr = mock(INDArray.class);
        when(embedArr.rank()).thenReturn(2);
        when(embedArr.size(0)).thenReturn(3L);
        when(embedArr.size(1)).thenReturn(4L);
        when(embedArr.getDouble(anyLong(), anyLong())).thenAnswer(inv -> {
            long r = inv.getArgument(0);
            long c = inv.getArgument(1);
            return embedRows[(int) r][(int) c];
        });
        SameDiff sd = mock(SameDiff.class);
        when(sd.hasVariable("token_embd.weight")).thenReturn(true);
        when(sd.getArrForVarName("token_embd.weight")).thenReturn(embedArr);
        when(pipeline.getDecoder()).thenReturn(sd);

        GenerationResult logprobResult = GenerationResult.builder()
                .text("ok")
                .promptTokenCount(3)
                .generatedTokenCount(1)
                .totalTokenCount(4)
                .finishReason(GenerationResult.FinishReason.EOS)
                .tokenLogprobs(List.of(GenerationResult.TokenLogprob.builder()
                        .token("ok").tokenId(1).logprob(-0.05)
                        .topLogprobs(List.of(GenerationResult.TopLogprob.builder()
                                .token("ok").tokenId(1).logprob(-0.05).build()))
                        .build()))
                .build();
        when(pipeline.generate(anyString(), anyInt(), any(SamplingConfig.class))).thenReturn(logprobResult);

        SamplingConfig defaults = SamplingConfig.greedy().toBuilder().maxNewTokens(4).build();
        try (ModelBridge bridge = new ModelBridge(pipeline, null, "test-model", null, tokenizer)) {
            // 1. n=2 parallel choices + logprobs + max_completion_tokens
            ChatCompletionRequest chatReq = ChatCompletionRequest.builder()
                    .messages(List.of(ChatCompletionRequest.Message.builder().role("user").content("hi").build()))
                    .n(2)
                    .maxCompletionTokens(4)
                    .logprobs(true)
                    .topLogprobs(1)
                    .logitBias(Map.of("1", 5.0))
                    .build();
            ChatCompletionResponse chatResp = bridge.generate(chatReq, defaults);
            assertEquals(2, chatResp.getChoices().size());
            assertEquals(0, chatResp.getChoices().get(0).getIndex());
            assertEquals(1, chatResp.getChoices().get(1).getIndex());
            assertNotNull(chatResp.getChoices().get(0).getLogprobs());
            assertEquals("ok", chatResp.getChoices().get(0).getLogprobs().getContent().get(0).getToken());

            // 2. Streaming tool_calls delta emission
            ChatCompletionRequest toolReq = ChatCompletionRequest.builder()
                    .messages(List.of(ChatCompletionRequest.Message.builder().role("user").content("weather?").build()))
                    .tools(List.of(ChatCompletionRequest.Tool.builder()
                            .type("function")
                            .function(ChatCompletionRequest.FunctionSpec.builder().name("get_weather").build())
                            .build()))
                    .build();
            doAnswer(inv -> {
                @SuppressWarnings("unchecked")
                Consumer<String> cb = (Consumer<String>) inv.getArgument(2);
                cb.accept("{\"name\":\"get_weather\",");
                cb.accept("\"arguments\":{\"city\":\"Tokyo\"}}");
                return null;
            }).when(pipeline).generateStream(anyString(), anyInt(), any());

            List<ChatCompletionChunk> toolChunks = new CopyOnWriteArrayList<>();
            AtomicBoolean toolDone = new AtomicBoolean(false);
            bridge.generateStreaming(toolReq, defaults, toolChunks::add, () -> toolDone.set(true), new AtomicBoolean(false));
            assertTrue(toolDone.get());
            assertTrue(toolChunks.stream().anyMatch(c -> c.getChoices() != null
                    && !c.getChoices().isEmpty()
                    && c.getChoices().get(0).getDelta() != null
                    && c.getChoices().get(0).getDelta().getToolCalls() != null
                    && !c.getChoices().get(0).getDelta().getToolCalls().isEmpty()),
                    "Streaming with tools must emit delta.tool_calls chunk");
            ChatCompletionChunk finalToolChunk = toolChunks.get(toolChunks.size() - 1);
            assertEquals("tool_calls", finalToolChunk.getChoices().get(0).getFinishReason());

            // 3. Legacy POST /v1/completions with batched prompts
            CompletionResponse cmplResp = bridge.generateCompletion(
                    CompletionRequest.builder().prompt(List.of("p1", "p2")).maxTokens(4).build(), defaults);
            assertEquals("text_completion", cmplResp.getObject());
            assertEquals(2, cmplResp.getChoices().size());

            // 4. Batched POST /v1/embeddings with Matryoshka dimension truncation
            EmbeddingResponse embResp = bridge.createEmbeddings(
                    EmbeddingRequest.builder().input(List.of("hello", "world")).dimensions(3).build());
            assertEquals("list", embResp.getObject());
            assertEquals(2, embResp.getData().size());
            assertEquals(3, embResp.getData().get(0).getEmbedding().size());
            double normSq = embResp.getData().get(0).getEmbedding().stream().mapToDouble(v -> v * v).sum();
            assertEquals(1.0, normSq, 1e-4, "Embeddings must be L2-normalized");

            // 5. Colon model:adapter syntax resolves adapterId without breaking bare base model or explicit adapter_id
            assertEquals("finance-lora", bridge.resolveAdapterId(null, "test-model:finance-lora"));
            assertEquals("explicit-lora", bridge.resolveAdapterId("explicit-lora", "test-model:finance-lora"));
            assertNull(bridge.resolveAdapterId(null, "test-model"));
            assertNull(bridge.resolveAdapterId(null, "other-model:unregistered-tag"));

            // 6. Streaming legacy POST /v1/completions emits incremental text chunks + final finish_reason
            doAnswer(inv -> {
                @SuppressWarnings("unchecked")
                Consumer<String> cb = (Consumer<String>) inv.getArgument(2);
                cb.accept("Hello ");
                cb.accept("world!");
                return null;
            }).when(pipeline).generateStream(anyString(), anyInt(), any());
            List<CompletionResponse> streamCmplChunks = new CopyOnWriteArrayList<>();
            AtomicBoolean streamCmplDone = new AtomicBoolean(false);
            bridge.generateCompletionStreaming(
                    CompletionRequest.builder().prompt("hi").maxTokens(4).stream(true).build(),
                    defaults, streamCmplChunks::add, () -> streamCmplDone.set(true), new AtomicBoolean(false));
            assertTrue(streamCmplDone.get());
            assertTrue(streamCmplChunks.size() >= 2);
            String joined = streamCmplChunks.stream()
                    .map(c -> c.getChoices().get(0).getText())
                    .reduce("", String::concat);
            assertEquals("Hello world!", joined);
            assertEquals("stop", streamCmplChunks.get(streamCmplChunks.size() - 1).getChoices().get(0).getFinishReason());
        }
    }
}
