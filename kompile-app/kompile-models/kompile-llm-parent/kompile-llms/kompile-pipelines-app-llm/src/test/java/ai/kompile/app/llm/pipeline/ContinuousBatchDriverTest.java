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
import org.eclipse.deeplearning4j.llm.generation.kvcache.PagedKVCache;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.eclipse.deeplearning4j.llm.tokenizer.Encoding;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.junit.jupiter.api.Test;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ContinuousBatchDriverTest {

    private static final int VOCAB = 16;

    @Test
    void runsConcurrentStreamsAndCancelsSingleStreamIndependently() throws Exception {
        Tokenizer tokenizer = mock(Tokenizer.class);
        when(tokenizer.getEosTokenId()).thenReturn(15);
        when(tokenizer.decode(any(int[].class), anyBoolean())).thenAnswer(inv -> {
            int[] ids = inv.getArgument(0);
            StringBuilder sb = new StringBuilder();
            for (int id : ids) {
                sb.append('t').append(id).append(' ');
            }
            return sb.toString();
        });

        AtomicInteger maxObservedBatch = new AtomicInteger(0);
        ContinuousBatchEngine.BatchStepBackend stepBackend = new ContinuousBatchEngine.BatchStepBackend() {
            @Override
            public INDArray prefillChunk(
                    int slotIdx, int[] chunkTokenIds, int startPosition, PagedKVCache[] layerCaches) {
                INDArray k = Nd4j.zeros(DataType.FLOAT, chunkTokenIds.length, 1, 4);
                INDArray v = Nd4j.zeros(DataType.FLOAT, chunkTokenIds.length, 1, 4);
                try {
                    layerCaches[0].append(slotIdx, k, v);
                } finally {
                    k.close();
                    v.close();
                }
                INDArray logits = Nd4j.zeros(DataType.FLOAT, VOCAB);
                logits.putScalar(2 + (slotIdx % 4), 10.0f);
                return logits;
            }

            @Override
            public INDArray decodeBatch(
                    int[] activeSlots, int[] inputTokenIds, int[] positions,
                    int bucketBatchSize, PagedKVCache[] layerCaches) {
                maxObservedBatch.accumulateAndGet(activeSlots.length, Math::max);
                INDArray k = Nd4j.zeros(DataType.FLOAT, activeSlots.length, 1, 1, 4);
                INDArray v = Nd4j.zeros(DataType.FLOAT, activeSlots.length, 1, 1, 4);
                try {
                    layerCaches[0].appendBatch(activeSlots, k, v);
                } finally {
                    k.close();
                    v.close();
                }
                INDArray logits = Nd4j.zeros(DataType.FLOAT, activeSlots.length, VOCAB);
                for (int i = 0; i < activeSlots.length; i++) {
                    int next = (inputTokenIds[i] + 1) % 10;
                    logits.putScalar(new int[]{i, next}, 10.0f);
                }
                return logits;
            }
        };

        ContinuousBatchConfig cfg = ContinuousBatchConfig.builder()
                .maxStreams(4)
                .maxContextLength(64)
                .blockSize(8)
                .prefillChunkSize(8)
                .availableMemoryBytesOverride(4L * 1024L * 1024L * 1024L)
                .enablePrefixSharing(true)
                .build();
        ContinuousBatchEngine engine = new ContinuousBatchEngine(
                cfg,
                stepBackend,
                tokenizer,
                GenerationPipeline.ModelMetadata.empty().withGeometry(64, 1, 1, 4, 4, VOCAB, 0L, 0),
                1,
                1,
                4,
                DataType.FLOAT,
                Set.of(15));

        List<String> streamADeltas = new CopyOnWriteArrayList<>();
        try (ContinuousBatchDriver driver = new ContinuousBatchDriver(
                engine, tokenizer, null, null, "test-continuous-batch")) {
            ContinuousBatchDriver.BatchSubmission subA = driver.submitTokenIds(
                    "req-a", new int[]{1, 2, 3, 4}, 4, SamplingConfig.greedy(), streamADeltas::add);
            ContinuousBatchDriver.BatchSubmission subB = driver.submitTokenIds(
                    "req-b", new int[]{1, 2, 3, 4}, 4, SamplingConfig.greedy(), null);
            ContinuousBatchDriver.BatchSubmission subC = driver.submitTokenIds(
                    "req-c", new int[]{5, 6, 7, 8}, 20, SamplingConfig.greedy(), null);

            // Cancel only req-c; req-a and req-b must complete normally.
            assertTrue(driver.cancel("req-c"));

            GenerationResult resA = subA.future().get(10, TimeUnit.SECONDS);
            GenerationResult resB = subB.future().get(10, TimeUnit.SECONDS);
            GenerationResult resC = subC.future().get(10, TimeUnit.SECONDS);

            assertEquals(GenerationResult.FinishReason.MAX_TOKENS, resA.getFinishReason());
            assertEquals(GenerationResult.FinishReason.MAX_TOKENS, resB.getFinishReason());
            assertEquals(GenerationResult.FinishReason.CANCELLED, resC.getFinishReason());
            assertFalse(streamADeltas.isEmpty(), "streaming callback must receive incremental deltas");

            Map<String, Object> stats = driver.toStatsMap();
            assertEquals(true, stats.get("enabled"));
            assertEquals(4, stats.get("maxStreams"));
            assertTrue(((Number) stats.get("requestsCompleted")).longValue() >= 2L);
            assertTrue(((Number) stats.get("requestsCancelled")).longValue() >= 1L);
            assertNotNull(stats.get("coBatchedSteps"));
            assertNotNull(stats.get("coBatchedPrefillTokens"));
            assertNotNull(stats.get("adapterRoutedTokens"));
            assertNotNull(stats.get("quantizedPrefixBlocks"));
            assertNotNull(stats.get("multimodalRequestsSubmitted"));
            assertEquals(0, stats.get("registeredAdapters"));
            assertTrue(((Number) stats.get("activeKvMemoryBytes")).longValue() > 0L);
            assertTrue(((Number) stats.get("kvCompressionRatio")).doubleValue() >= 1.0);
            assertEquals("NONE", stats.get("speculativeDrafter"));

            Map<String, Object> receipt = ContinuousBatchDriver.toAdmissionReceiptMap(engine.getAdmissionReceipt());
            assertNotNull(receipt.get("admitted"));
            assertEquals(true, receipt.get("admitted"));

            String prom = driver.toPrometheusMetrics("test-model");
            assertTrue(prom.contains("kompile_llm_kv_pool_utilization"), prom);
            assertTrue(prom.contains("kompile_llm_ttft_ms{model=\"test-model\",quantile=\"0.95\"}"), prom);
            assertTrue(prom.contains("kompile_llm_itl_ms{model=\"test-model\",quantile=\"0.95\"}"), prom);
            assertTrue(prom.contains("kompile_llm_resident_prefix_blocks{model=\"test-model\"}"), prom);
            assertTrue(prom.contains("kompile_llm_cobatched_steps_total{model=\"test-model\"}"), prom);
            assertTrue(prom.contains("kompile_llm_adapter_routed_tokens_total{model=\"test-model\"}"), prom);
            assertTrue(prom.contains("kompile_llm_quantized_prefix_blocks{model=\"test-model\"}"), prom);
            assertTrue(prom.contains("kompile_llm_kv_compression_ratio{model=\"test-model\"}"), prom);
            assertTrue(prom.contains("kompile_llm_active_kv_bytes{model=\"test-model\"}"), prom);
        }
    }

    @Test
    void supportsSelfManagedHybridBackendWithoutPagedKvPools() throws Exception {
        Tokenizer tokenizer = mock(Tokenizer.class);
        when(tokenizer.getEosTokenId()).thenReturn(15);
        when(tokenizer.decode(any(int[].class), anyBoolean())).thenAnswer(inv -> {
            int[] ids = inv.getArgument(0);
            StringBuilder sb = new StringBuilder();
            for (int id : ids) {
                sb.append('h').append(id).append(' ');
            }
            return sb.toString();
        });

        AtomicInteger releasedSlots = new AtomicInteger();
        AtomicInteger backendClosed = new AtomicInteger();
        long fakeManagedBytes = 128L * 1024L * 1024L;
        ContinuousBatchEngine.BatchStepBackend hybridMock = new ContinuousBatchEngine.BatchStepBackend() {
            @Override
            public boolean managesOwnKvState() {
                return true;
            }

            @Override
            public long getManagedStateMemoryBytes() {
                return backendClosed.get() > 0 ? 0L : fakeManagedBytes;
            }

            @Override
            public long estimateStateMemoryBytesPerSlot(int maxContextLength) {
                return 32L * 1024L * 1024L;
            }

            @Override
            public void onSlotReleased(int slotIdx) {
                releasedSlots.incrementAndGet();
            }

            @Override
            public void closeBackend() {
                backendClosed.incrementAndGet();
            }

            @Override
            public INDArray prefillChunk(int slotIdx, int[] chunkTokenIds, int startPosition,
                                         PagedKVCache[] layerCaches) {
                assertEquals(0, layerCaches.length);
                INDArray logits = Nd4j.zeros(DataType.FLOAT, VOCAB);
                logits.putScalar((chunkTokenIds[chunkTokenIds.length - 1] + 1) % (VOCAB - 1), 10.0f);
                return logits;
            }

            @Override
            public INDArray decodeBatch(int[] activeSlots, int[] inputTokenIds, int[] positions,
                                        int bucketBatchSize, PagedKVCache[] layerCaches) {
                assertEquals(0, layerCaches.length);
                INDArray logits = Nd4j.zeros(DataType.FLOAT, activeSlots.length, VOCAB);
                for (int i = 0; i < activeSlots.length; i++) {
                    logits.putScalar(new int[]{i, (inputTokenIds[i] + 1) % (VOCAB - 1)}, 10.0f);
                }
                return logits;
            }
        };

        ContinuousBatchConfig cfg = ContinuousBatchConfig.builder()
                .maxStreams(4)
                .maxContextLength(64)
                .blockSize(8)
                .prefillChunkSize(8)
                .availableMemoryBytesOverride(4L * 1024L * 1024L * 1024L)
                .failClosedMemoryAdmission(true)
                .build();
        ContinuousBatchEngine engine = new ContinuousBatchEngine(
                cfg,
                hybridMock,
                tokenizer,
                GenerationPipeline.ModelMetadata.empty().withGeometry(64, 4, 2, 2, 8, VOCAB, 0L, 0),
                4,
                2,
                8,
                DataType.FLOAT,
                Set.of(15));
        assertEquals(0, engine.getLayerKvCacheCount());

        try (ContinuousBatchDriver driver = new ContinuousBatchDriver(
                engine, tokenizer, null, null, "test-hybrid-continuous-batch")) {
            ContinuousBatchDriver.BatchSubmission s1 = driver.submitTokenIds(
                    "hyb-1", new int[]{1, 2, 3}, 4, SamplingConfig.greedy(), null);
            ContinuousBatchDriver.BatchSubmission s2 = driver.submitTokenIds(
                    "hyb-2", new int[]{4, 5, 6}, 4, SamplingConfig.greedy(), null);

            GenerationResult r1 = s1.future().get(10, TimeUnit.SECONDS);
            GenerationResult r2 = s2.future().get(10, TimeUnit.SECONDS);
            assertEquals(GenerationResult.FinishReason.MAX_TOKENS, r1.getFinishReason());
            assertEquals(GenerationResult.FinishReason.MAX_TOKENS, r2.getFinishReason());
            assertEquals(4, r1.getGeneratedTokenCount());
            assertEquals(4, r2.getGeneratedTokenCount());
            assertEquals(2, releasedSlots.get());
            assertEquals(fakeManagedBytes, ((Number) driver.toStatsMap().get("activeKvMemoryBytes")).longValue());
        }
        assertEquals(1, backendClosed.get());
    }

    @Test
    void submitPromptAppliesModelMetadataBosParity() throws Exception {
        final int bosId = 2;
        final int eosId = 15;
        Tokenizer tokenizer = mock(Tokenizer.class);
        when(tokenizer.getBosTokenId()).thenReturn(bosId);
        when(tokenizer.getEosTokenId()).thenReturn(eosId);
        when(tokenizer.encode("What is 2+2?", true)).thenReturn(
                Encoding.builder().ids(new int[]{4, 5, 6}).build());
        when(tokenizer.ensureLeadingBos(any(), anyInt(), anyBoolean())).thenCallRealMethod();
        when(tokenizer.resolveAddBos(any())).thenCallRealMethod();
        when(tokenizer.addsLeadingBos()).thenReturn(false);
        when(tokenizer.decode(any(int[].class), anyBoolean())).thenReturn("4");

        AtomicReference<int[]> captured = new AtomicReference<>();
        ContinuousBatchEngine.BatchStepBackend backend = new ContinuousBatchEngine.BatchStepBackend() {
            @Override
            public boolean managesOwnKvState() {
                return true;
            }

            @Override
            public INDArray prefillChunk(int slotIdx, int[] chunkTokenIds, int startPosition, PagedKVCache[] layerCaches) {
                captured.set(chunkTokenIds.clone());
                INDArray logits = Nd4j.zeros(DataType.FLOAT, VOCAB);
                logits.putScalar(7, 10.0f);
                return logits;
            }

            @Override
            public INDArray decodeBatch(int[] activeSlots, int[] inputTokenIds, int[] positions,
                                        int bucketBatchSize, PagedKVCache[] layerCaches) {
                INDArray logits = Nd4j.zeros(DataType.FLOAT, activeSlots.length, VOCAB);
                for (int i = 0; i < activeSlots.length; i++) {
                    logits.putScalar(new int[]{i, eosId}, 10.0f);
                }
                return logits;
            }
        };

        GenerationPipeline.ModelMetadata meta = GenerationPipeline.ModelMetadata.of(
                        bosId, eosId, 0, Boolean.TRUE, null, Set.of(eosId), Set.of(bosId, eosId))
                .withGeometry(64, 1, 1, 16, 1, 8, 0L, 2);
        ContinuousBatchConfig cfg = ContinuousBatchConfig.builder()
                .maxStreams(2)
                .maxContextLength(64)
                .blockSize(8)
                .prefillChunkSize(16)
                .availableMemoryBytesOverride(4L * 1024L * 1024L * 1024L)
                .build();
        ContinuousBatchEngine engine = new ContinuousBatchEngine(
                cfg, backend, tokenizer, meta, 1, 1, 8, DataType.FLOAT, Set.of(eosId));

        try (ContinuousBatchDriver driver = new ContinuousBatchDriver(
                engine, tokenizer, null, null, "test-bos-parity")) {
            ContinuousBatchDriver.BatchSubmission sub = driver.submit(
                    "bos-1", "What is 2+2?", 4, SamplingConfig.greedy(), null);
            GenerationResult res = sub.future().get(10, TimeUnit.SECONDS);
            assertEquals(GenerationResult.FinishReason.EOS, res.getFinishReason());
            assertArrayEquals(
                    new int[]{bosId, 4, 5, 6}, captured.get(),
                    "ContinuousBatchDriver.submitPrompt must prepend BOS when metadata declares addBosToken=true");
        }
    }

    @Test
    void tripsFatalCircuitBreakerOnPoisonedCudaContextWithoutSpinning() throws Exception {
        final int eosId = 15;
        Tokenizer tokenizer = mock(Tokenizer.class);
        when(tokenizer.getEosTokenId()).thenReturn(eosId);
        when(tokenizer.getGenerationStopTokenIds()).thenReturn(Set.of(eosId));

        AtomicInteger prefillCalls = new AtomicInteger(0);
        ContinuousBatchEngine.BatchStepBackend failingBackend = new ContinuousBatchEngine.BatchStepBackend() {
            @Override
            public INDArray prefillChunk(int slotIdx, int[] chunkTokenIds, int startPosition, PagedKVCache[] layerCaches) {
                prefillCalls.incrementAndGet();
                throw new RuntimeException(
                        "ND4J_STATUS_KERNEL_FAILURE: an illegal memory access was encountered (CUDA error 700)");
            }

            @Override
            public INDArray decodeBatch(int[] activeSlots, int[] inputTokenIds, int[] positions,
                                        int bucketBatchSize, PagedKVCache[] layerCaches) {
                throw new AssertionError("Should not reach decode after prefill IMA");
            }
        };

        GenerationPipeline.ModelMetadata meta = GenerationPipeline.ModelMetadata.of(
                        1, eosId, 0, null, Set.of(eosId), Set.of(1, eosId))
                .withGeometry(64, 1, 1, 16, 1, 8, 0L, 2);
        ContinuousBatchConfig cfg = ContinuousBatchConfig.builder()
                .maxStreams(2)
                .maxContextLength(64)
                .blockSize(8)
                .prefillChunkSize(16)
                .availableMemoryBytesOverride(4L * 1024L * 1024L * 1024L)
                .build();
        ContinuousBatchEngine engine = new ContinuousBatchEngine(
                cfg, failingBackend, tokenizer, meta, 1, 1, 8, DataType.FLOAT, Set.of(eosId));

        try (ContinuousBatchDriver driver = new ContinuousBatchDriver(
                engine, tokenizer, null, null, "test-fatal-cuda")) {
            ContinuousBatchDriver.BatchSubmission sub = driver.submitTokenIds(
                    "ima-1", new int[]{2, 3, 4}, 4, SamplingConfig.greedy(), null);
            ExecutionException ex = assertThrows(
                    ExecutionException.class, () -> sub.future().get(5, TimeUnit.SECONDS));
            assertTrue(ex.getCause().getMessage().contains("illegal memory access"));

            Thread.sleep(100L);
            assertEquals(1, prefillCalls.get(),
                    "Fatal CUDA IMA must trip the circuit breaker immediately without spinning");
            assertTrue(driver.isFaulted());
            assertFalse(engine.getScheduler().hasWork(),
                    "Scheduler must be drained so runLoop never re-executes failed requests");
            assertEquals(true, driver.toStatsMap().get("faulted"));
            assertThrows(IllegalStateException.class, () -> driver.submitTokenIds(
                    "ima-2", new int[]{2, 3}, 4, SamplingConfig.greedy(), null));
        }
    }

    @Test
    void stopsOnMultiEosAndPerRequestChatStopTokenIds() throws Exception {
        final int eosId = 1;
        final int eotId = 10;
        final int chatStopId = 12;
        Tokenizer tokenizer = mock(Tokenizer.class);
        when(tokenizer.getEosTokenId()).thenReturn(eosId);
        when(tokenizer.getGenerationStopTokenIds()).thenReturn(Set.of(eosId, eotId));
        when(tokenizer.decode(any(int[].class), anyBoolean())).thenReturn("ok");

        AtomicInteger decodeStep = new AtomicInteger(0);
        ContinuousBatchEngine.BatchStepBackend backend = new ContinuousBatchEngine.BatchStepBackend() {
            @Override
            public INDArray prefillChunk(int slotIdx, int[] chunkTokenIds, int startPosition, PagedKVCache[] layerCaches) {
                INDArray logits = Nd4j.zeros(DataType.FLOAT, VOCAB);
                logits.putScalar(5, 10.0f);
                return logits;
            }

            @Override
            public INDArray decodeBatch(int[] activeSlots, int[] inputTokenIds, int[] positions,
                                        int bucketBatchSize, PagedKVCache[] layerCaches) {
                int step = decodeStep.getAndIncrement();
                INDArray logits = Nd4j.zeros(DataType.FLOAT, activeSlots.length, VOCAB);
                int tokenToEmit = step == 0 ? eotId : chatStopId;
                for (int i = 0; i < activeSlots.length; i++) {
                    logits.putScalar(new int[]{i, tokenToEmit}, 10.0f);
                }
                return logits;
            }
        };

        GenerationPipeline.ModelMetadata meta = GenerationPipeline.ModelMetadata.of(
                        2, eosId, 0, null, Set.of(eosId), Set.of(eosId, eotId, chatStopId))
                .withGeometry(64, 1, 1, 16, 1, 8, 0L, 2);
        ContinuousBatchConfig cfg = ContinuousBatchConfig.builder()
                .maxStreams(2)
                .maxContextLength(64)
                .blockSize(8)
                .prefillChunkSize(16)
                .availableMemoryBytesOverride(4L * 1024L * 1024L * 1024L)
                .build();
        ContinuousBatchEngine engine = new ContinuousBatchEngine(
                cfg, backend, tokenizer, meta, 1, 1, 8, DataType.FLOAT, Set.of(eosId));

        try (ContinuousBatchDriver driver = new ContinuousBatchDriver(
                engine, tokenizer, null, null, "test-multi-eos")) {
            assertEquals(64, driver.maxContextLength());

            ContinuousBatchDriver.BatchSubmission sub1 = driver.submitTokenIds(
                    "eot-1", new int[]{3, 4}, 16, SamplingConfig.greedy(), null);
            GenerationResult res1 = sub1.future().get(5, TimeUnit.SECONDS);
            assertEquals(GenerationResult.FinishReason.EOS, res1.getFinishReason());
            assertTrue(res1.getGeneratedTokenCount() <= 2,
                    "Must stop on tokenizer generation stop token ID (e.g. Gemma-4 <turn|>) instead of maxTokens");

            ContinuousBatchDriver.BatchSubmission sub2 = driver.submitTokenIds(
                    "chat-stop-2", new int[]{3, 4}, 16, SamplingConfig.greedy(),
                    BatchRequestOptions.builder().stopTokenIds(Set.of(chatStopId)).build(), null);
            GenerationResult res2 = sub2.future().get(5, TimeUnit.SECONDS);
            assertEquals(GenerationResult.FinishReason.EOS, res2.getFinishReason());
            assertTrue(res2.getGeneratedTokenCount() <= 2,
                    "Must stop on per-request chat stop token ID");
        }
    }
}
