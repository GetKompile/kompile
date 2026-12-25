/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.staging.execution;

import ai.kompile.staging.web.dto.ChatMessage;
import ai.kompile.staging.web.dto.DecoderConfigRequest;
import ai.kompile.staging.web.dto.LlmGenerateRequest;
import org.eclipse.deeplearning4j.llm.generation.kvcache.KvCacheStrategy;
import org.eclipse.deeplearning4j.llm.generation.sampling.ModelSamplingDefaults.GenerationMode;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LlmExecutionServiceTest {

    @Test
    void requestSamplingHonorsGreedyExtractionAndPreservesTokenizerDefaults() {
        SamplingConfig defaults = SamplingConfig.builder()
                .temperature(0.8)
                .doSample(true)
                .eosTokenId(151645)
                .padTokenId(151643)
                .seed(77L)
                .build();
        LlmGenerateRequest request = LlmGenerateRequest.builder()
                .maxTokens(1024)
                .temperature(0.0)
                .doSample(true)
                .topK(12)
                .topP(0.75)
                .repetitionPenalty(1.1)
                .frequencyPenalty(0.2)
                .presencePenalty(0.3)
                .minTokens(8)
                .seed(42L)
                .build();

        SamplingConfig actual =
                LlmExecutionService.buildSamplingConfig(request, defaults);

        assertEquals(0.0, actual.getTemperature());
        assertFalse(actual.isDoSample(), "temperature zero must force deterministic decoding");
        assertEquals(1024, actual.getMaxNewTokens());
        assertEquals(8, actual.getMinNewTokens());
        assertEquals(12, actual.getTopK());
        assertEquals(0.75, actual.getTopP());
        assertEquals(1.1, actual.getRepetitionPenalty());
        assertEquals(0.2, actual.getFrequencyPenalty());
        assertEquals(0.3, actual.getPresencePenalty());
        assertEquals(42L, actual.getSeed());
        assertEquals(151645, actual.getEosTokenId());
        assertEquals(151643, actual.getPadTokenId());
    }

    @Test
    void greedyPresetRetainsPipelineTokenIds() {
        SamplingConfig defaults = SamplingConfig.builder()
                .eosTokenId(2)
                .padTokenId(0)
                .build();
        LlmGenerateRequest request = LlmGenerateRequest.builder()
                .presetName("greedy")
                .maxTokens(64)
                .build();

        SamplingConfig actual =
                LlmExecutionService.buildSamplingConfig(request, defaults);

        assertFalse(actual.isDoSample());
        assertEquals(0.0, actual.getTemperature());
        assertEquals(2, actual.getEosTokenId());
        assertEquals(0, actual.getPadTokenId());
    }

    @Test
    void executableContextNeverExceedsAnyActiveCeiling() {
        assertEquals(4096,
                LlmExecutionService.effectiveExecutionContext(0, 131072, 4096));
        assertEquals(2048,
                LlmExecutionService.effectiveExecutionContext(2048, 131072, 4096));
        assertEquals(1024,
                LlmExecutionService.effectiveExecutionContext(8192, 1024, 4096));
        assertEquals(0,
                LlmExecutionService.effectiveExecutionContext(0, 0, 0));
    }

    @Test
    void memoryClampUsesFloorBucket() {
        int[] buckets = {256, 512, 1024, 2048, 4096};

        assertEquals(2048, LlmExecutionService.floorBucketFor(3000, buckets));
        assertEquals(128, LlmExecutionService.floorBucketFor(128, buckets));
        assertThrows(IllegalArgumentException.class,
                () -> LlmExecutionService.floorBucketFor(0, buckets));
    }

    @Test
    void fixedBufferMaxPrefillLengthLeavesDecodeHeadroomAndHonorsOverride() {
        String previous = System.getProperty(LlmExecutionService.MAX_PREFILL_LENGTH_PROP);
        try {
            System.clearProperty(LlmExecutionService.MAX_PREFILL_LENGTH_PROP);
            assertEquals(0, LlmExecutionService.resolveMaxPrefillLength(256));
            assertEquals(256, LlmExecutionService.resolveMaxPrefillLength(512));
            assertEquals(1536, LlmExecutionService.resolveMaxPrefillLength(2048));
            assertEquals(3072, LlmExecutionService.resolveMaxPrefillLength(4096));
            assertEquals(6144, LlmExecutionService.resolveMaxPrefillLength(8192));

            System.setProperty(LlmExecutionService.MAX_PREFILL_LENGTH_PROP, "4096");
            assertEquals(4095, LlmExecutionService.resolveMaxPrefillLength(4096));
            assertEquals(4096, LlmExecutionService.resolveMaxPrefillLength(8192));

            System.setProperty(LlmExecutionService.MAX_PREFILL_LENGTH_PROP, "0");
            assertEquals(0, LlmExecutionService.resolveMaxPrefillLength(4096));
        } finally {
            if (previous == null) {
                System.clearProperty(LlmExecutionService.MAX_PREFILL_LENGTH_PROP);
            } else {
                System.setProperty(LlmExecutionService.MAX_PREFILL_LENGTH_PROP, previous);
            }
        }
    }

    @Test
    void continuationChunkIsBoundedByTotalRequestCapacity() {
        assertEquals(384,
                LlmExecutionService.validateContinuationChunkTokens(384, 768));
        assertEquals(128,
                LlmExecutionService.validateContinuationChunkTokens(384, 128));
        assertThrows(IllegalArgumentException.class,
                () -> LlmExecutionService.validateContinuationChunkTokens(0, 128));
        assertThrows(IllegalArgumentException.class,
                () -> LlmExecutionService.validateContinuationChunkTokens(64, 0));
    }

    @Test
    void effectiveSnapshotResolvesPresetAndDecoderStopFallbackReadOnly() {
        LlmExecutionService service = new LlmExecutionService();
        service.updateDecoderConfig(DecoderConfigRequest.builder()
                .maxContextLength(1536)
                .stopSequences(List.of("<FIRST>"))
                .eosTokenId(2)
                .numHeads(8)
                .headDim(64)
                .numKvLayers(12)
                .build());
        LlmGenerateRequest request = LlmGenerateRequest.builder()
                .maxTokens(128)
                .minTokens(7)
                .frequencyPenalty(0.2)
                .presencePenalty(0.3)
                .presetName("precise")
                .build();

        LlmExecutionService.ExecutionConfigurationSnapshot first =
                service.snapshotExecutionConfiguration(request);
        service.updateDecoderConfig(DecoderConfigRequest.builder()
                .maxContextLength(1536)
                .stopSequences(List.of("<SECOND>"))
                .eosTokenId(2)
                .numHeads(8)
                .headDim(64)
                .numKvLayers(12)
                .build());
        LlmExecutionService.ExecutionConfigurationSnapshot second =
                service.snapshotExecutionConfiguration(request);

        assertEquals(0.3, first.resolvedSamplingConfig().get("temperature"));
        assertEquals(0.85, first.resolvedSamplingConfig().get("topP"));
        assertEquals(128, first.requestedSettings().get("maxTokens"));
        assertEquals(7, first.requestedSettings().get("minTokens"));
        assertEquals(0.2, first.requestedSettings().get("frequencyPenalty"));
        assertEquals(0.3, first.requestedSettings().get("presencePenalty"));
        assertEquals(List.of("<FIRST>"), first.effectiveStopSequences());
        assertEquals(List.of("<SECOND>"), second.effectiveStopSequences());
        assertNotEquals(first, second);
        assertThrows(UnsupportedOperationException.class,
                () -> first.effectiveStopSequences().add("mutable"));
        assertThrows(UnsupportedOperationException.class,
                () -> first.requestedSettings().put("maxTokens", 1));
    }

    @Test
    void decoderConfigFallbacksApplyWhenRequestOmitsValues() {
        DecoderConfigRequest decoder = DecoderConfigRequest.builder()
                .eosTokenId(151645)
                .minNewTokens(12)
                .seed(99L)
                .frequencyPenalty(0.4)
                .presencePenalty(0.25)
                .build();
        LlmGenerateRequest request = LlmGenerateRequest.builder()
                .maxTokens(256)
                .build();

        SamplingConfig resolved = LlmExecutionService.buildSamplingConfig(request, null, decoder);

        assertEquals(151645, resolved.getEosTokenId());
        assertEquals(12, resolved.getMinNewTokens());
        assertEquals(99L, resolved.getSeed());
        assertEquals(0.4, resolved.getFrequencyPenalty(), 1e-6);
        assertEquals(0.25, resolved.getPresencePenalty(), 1e-6);
    }

    @Test
    void advertisedSamplingPresetsMatchAppliedSamplingConfig() {
        LlmExecutionService service = new LlmExecutionService();
        for (var preset : service.getSamplingPresets()) {
            String name = String.valueOf(preset.get("name"));
            SamplingConfig applied = LlmExecutionService.buildSamplingConfig(
                    LlmGenerateRequest.builder().presetName(name).maxTokens(64).build(),
                    null);
            assertEquals(((Number) preset.get("temperature")).doubleValue(), applied.getTemperature(), 1e-6,
                    "temperature mismatch for preset " + name);
            assertEquals(((Number) preset.get("topP")).doubleValue(), applied.getTopP(), 1e-6,
                    "topP mismatch for preset " + name);
            assertEquals((Boolean) preset.get("doSample"), applied.isDoSample(),
                    "doSample mismatch for preset " + name);
        }
    }

    @Test
    void chatTemplateServiceHandlesNullAndBlankRolesSafely() {
        ChatTemplateService svc = new ChatTemplateService();
        List<ChatMessage> messages = List.of(
                ChatMessage.builder().role(null).content("hello").build(),
                ChatMessage.builder().role(" ").content("world").build());
        for (String template : List.of("chatml", "llama2", "vicuna", "alpaca", "simple")) {
            String formatted = svc.format(messages, template);
            assertFalse(formatted.isBlank(), "template " + template + " produced blank output");
        }
    }

    @Test
    void autoSizeRuntimeEnvelopeEnabledByDefaultAndDisabledByExplicitOverrides() {
        String prevAuto = System.getProperty(LlmExecutionService.AUTO_SIZE_PROP);
        String prevBuckets = System.getProperty("kompile.llm.seqBuckets");
        String prevPrefill = System.getProperty(LlmExecutionService.MAX_PREFILL_LENGTH_PROP);
        try {
            System.clearProperty(LlmExecutionService.AUTO_SIZE_PROP);
            System.clearProperty("kompile.llm.seqBuckets");
            System.clearProperty(LlmExecutionService.MAX_PREFILL_LENGTH_PROP);

            DecoderConfigRequest defaultDecoder = DecoderConfigRequest.builder().build();
            assertTrue(LlmExecutionService.shouldAutoSizeRuntimeEnvelope(KvCacheStrategy.STATIC, defaultDecoder));
            assertFalse(LlmExecutionService.shouldAutoSizeRuntimeEnvelope(KvCacheStrategy.PAGED, defaultDecoder));

            DecoderConfigRequest cappedDecoder = DecoderConfigRequest.builder().maxContextLength(4096).build();
            assertFalse(LlmExecutionService.shouldAutoSizeRuntimeEnvelope(KvCacheStrategy.STATIC, cappedDecoder));

            System.setProperty(LlmExecutionService.AUTO_SIZE_PROP, "false");
            assertFalse(LlmExecutionService.shouldAutoSizeRuntimeEnvelope(KvCacheStrategy.STATIC, defaultDecoder));

            System.setProperty(LlmExecutionService.AUTO_SIZE_PROP, "true");
            assertTrue(LlmExecutionService.shouldAutoSizeRuntimeEnvelope(KvCacheStrategy.STATIC, cappedDecoder));
        } finally {
            if (prevAuto == null) System.clearProperty(LlmExecutionService.AUTO_SIZE_PROP);
            else System.setProperty(LlmExecutionService.AUTO_SIZE_PROP, prevAuto);
            if (prevBuckets == null) System.clearProperty("kompile.llm.seqBuckets");
            else System.setProperty("kompile.llm.seqBuckets", prevBuckets);
            if (prevPrefill == null) System.clearProperty(LlmExecutionService.MAX_PREFILL_LENGTH_PROP);
            else System.setProperty(LlmExecutionService.MAX_PREFILL_LENGTH_PROP, prevPrefill);
        }
    }

    @Test
    void modelSamplingDefaultsResolveThinkingAndNonThinkingModes() {
        SamplingConfig nonThinking = LlmExecutionService.modelSamplingDefaults(
                "qwen3-8b", "qwen3", "Qwen3-8B-Q4_K_M.gguf", GenerationMode.NON_THINKING_TEXT);
        SamplingConfig thinking = LlmExecutionService.modelSamplingDefaults(
                "qwen3-8b", "qwen3", "Qwen3-8B-Q4_K_M.gguf", GenerationMode.THINKING_TEXT);
        assertNotNull(nonThinking);
        assertNotNull(thinking);
        assertTrue(thinking.isDoSample());
    }

    @Test
    void modelExecutionLaneRestoresDriftedDeviceAffinityAndCancelSetsFlag() throws Exception {
        AtomicInteger currentDevice = new AtomicInteger(0);
        AtomicInteger switches = new AtomicInteger(0);
        LlmExecutionService.ModelDeviceContext fakeContext = new LlmExecutionService.ModelDeviceContext() {
            @Override
            public int selectDeviceForModel(long requiredBytes) {
                return 2;
            }

            @Override
            public int currentDevice() {
                return currentDevice.get();
            }

            @Override
            public void switchTo(int deviceId, String reason) {
                currentDevice.set(deviceId);
                switches.incrementAndGet();
            }
        };

        LlmExecutionService svc = new LlmExecutionService(fakeContext);
        try {
            svc.setModelExecutionDeviceForTest(2);
            String laneThread = svc.executeOnModelLane(() -> {
                assertEquals(2, currentDevice.get(), "device must be restored before operation");
                currentDevice.set(1); // simulate internal drift
                return Thread.currentThread().getName();
            });
            assertEquals("staging-llm-execution-lane", laneThread);
            assertEquals(2, currentDevice.get(), "device must be restored after operation");
            assertEquals(2, switches.get());

            assertFalse(svc.isCancelRequested());
            svc.cancelGeneration();
            assertTrue(svc.isCancelRequested());
        } finally {
            svc.shutdown();
        }
    }
}
