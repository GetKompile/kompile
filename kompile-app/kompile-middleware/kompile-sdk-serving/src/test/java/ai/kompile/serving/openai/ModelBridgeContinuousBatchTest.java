package ai.kompile.serving.openai;

import ai.kompile.serving.openai.dto.ChatCompletionChunk;
import ai.kompile.serving.openai.dto.ChatCompletionRequest;
import ai.kompile.serving.openai.dto.ChatCompletionResponse;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.eclipse.deeplearning4j.llm.generation.GenerationResult;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchConfig;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchEngine;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchScheduler;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.junit.jupiter.api.Test;
import org.nd4j.autodiff.samediff.execution.AutoFitAdmissionPlanner;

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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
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
}
