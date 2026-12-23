/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.pipeline.serving;

import ai.kompile.pipeline.serving.definition.AudioPipelineDefinitionSupport;
import ai.kompile.pipeline.serving.definition.PipelineDefinitionValidator;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AudioPipelineServingTest {

    @Test
    void kokoroStreamingDefinitionPassesValidationWithRealLibraryParameters() {
        UnifiedPipelineDefinition def = AudioPipelineDefinitionSupport.kokoroStreaming(
                "kokoro-rt",
                "/models/kokoro/kokoro-v1.0.onnx",
                "/models/kokoro/voices-v1.0.bin",
                Map.of(
                        "voice", "af_heart*0.6+af_bella*0.4",
                        "language", "en-us",
                        "speed", 1.15,
                        "phonemizer", "espeak_ng_ipa",
                        "maxPhonemesPerChunk", 400,
                        "targetSampleRateHz", 16000,
                        "graphCachePath", "/cache/kokoro.sd"));

        PipelineDefinitionValidator.Validation result = PipelineDefinitionValidator.validate(def);
        assertTrue(result.valid(), "Expected valid Kokoro definition, errors=" + result.errors());
        assertTrue(result.warnings().isEmpty(), "Unexpected warnings: " + result.warnings());
    }

    @Test
    void piperStreamingDefinitionPassesValidationWithRealLibraryParameters() {
        UnifiedPipelineDefinition def = AudioPipelineDefinitionSupport.piperStreaming(
                "piper-rt",
                "/models/piper/en_US-libritts_r-medium.onnx",
                "/models/piper/en_US-libritts_r-medium.onnx.json",
                Map.of(
                        "voice", "42",
                        "phonemizer", "espeak_ng_ipa",
                        "lengthScale", 1.0,
                        "noiseScale", 0.667,
                        "noiseW", 0.8,
                        "targetSampleRateHz", 24000,
                        "graphCachePath", "/cache/piper.sd"));

        PipelineDefinitionValidator.Validation result = PipelineDefinitionValidator.validate(def);
        assertTrue(result.valid(), "Expected valid Piper definition, errors=" + result.errors());
        assertTrue(result.warnings().isEmpty(), "Unexpected warnings: " + result.warnings());
    }

    @Test
    void zonos3StreamingDefinitionPassesValidation() {
        UnifiedPipelineDefinition def = AudioPipelineDefinitionSupport.zonos3Streaming(
                "zonos3-rt",
                "/models/audio-synthesis/Zyphra_ZONOS3-Small/zonos3",
                Map.of());

        PipelineDefinitionValidator.Validation result = PipelineDefinitionValidator.validate(def);
        assertTrue(result.valid(), "Expected valid ZONOS3 definition, errors=" + result.errors());
        assertTrue(result.warnings().isEmpty(), "Unexpected warnings: " + result.warnings());
    }

    @Test
    void kokoroRejectsOutOfRangeSpeedAndOver510PhonemeChunkLimit() {
        UnifiedPipelineDefinition def = AudioPipelineDefinitionSupport.kokoroStreaming(
                "kokoro-invalid",
                "/models/kokoro/model.onnx",
                "/models/kokoro/voices.bin",
                Map.of(
                        "speed", 3.5,
                        "maxPhonemesPerChunk", 600,
                        "lengthScale", 1.2));

        PipelineDefinitionValidator.Validation result = PipelineDefinitionValidator.validate(def);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("Kokoro speed")),
                "Errors: " + result.errors());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("510")),
                "Errors: " + result.errors());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("Piper VITS")),
                "Warnings: " + result.warnings());
    }

    @Test
    void piperRejectsInvalidScalePhonemizerAndOutputMode() {
        UnifiedPipelineDefinition def = AudioPipelineDefinitionSupport.piperStreaming(
                "piper-invalid",
                "/models/piper/voice.onnx",
                "/models/piper/voice.onnx.json",
                Map.of(
                        "lengthScale", -0.5,
                        "phonemizer", "unknown_phonemizer",
                        "outputMode", "mp3",
                        "voicesPath", "/models/kokoro/voices.bin"));

        PipelineDefinitionValidator.Validation result = PipelineDefinitionValidator.validate(def);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("lengthScale")),
                "Errors: " + result.errors());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("phonemizer")),
                "Errors: " + result.errors());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("outputMode")),
                "Errors: " + result.errors());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("voicesPath")),
                "Warnings: " + result.warnings());
    }

    @Test
    void piperTwoStagePronunciationStreamingPipelinePassesValidation() {
        UnifiedPipelineDefinition def = AudioPipelineDefinitionSupport.piperWithPronunciationStreaming(
                "piper-pronunciation-rt",
                "/models/piper/en_US-lessac-medium.onnx",
                "/models/piper/en_US-lessac-medium.onnx.json",
                Map.of("Kompile", "/kəmˈpaɪl/", "SQL", "sequel"),
                Map.of(
                        "phonemeMapOverrides", Map.of("r", List.of("ɹ")),
                        "targetSampleRateHz", 24000));

        PipelineDefinitionValidator.Validation result = PipelineDefinitionValidator.validate(def);
        assertTrue(result.valid(), "Expected valid two-stage Piper pronunciation pipeline, errors=" + result.errors());
        assertTrue(result.warnings().isEmpty(), "Unexpected warnings: " + result.warnings());
    }

    @Test
    void rejectsInvalidPronunciationModeAndWarnsOnKokoroPhonemeMapOverrides() {
        UnifiedPipelineDefinition def = AudioPipelineDefinitionSupport.kokoroStreaming(
                "kokoro-pron-check",
                "/models/kokoro/model.onnx",
                "/models/kokoro/voices.bin",
                Map.of(
                        "pronunciationMode", "invalid_mode",
                        "phonemeMapOverrides", Map.of("r", List.of("ɹ"))));

        PipelineDefinitionValidator.Validation result = PipelineDefinitionValidator.validate(def);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("pronunciationMode")),
                "Errors: " + result.errors());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("phonemeMapOverrides")),
                "Warnings: " + result.warnings());
    }

    @Test
    void pi4InteractiveAndAudiobookPresetsEnforceResourceCoexistenceBudgets() {
        UnifiedPipelineDefinition piperPi4 = AudioPipelineDefinitionSupport.piperInteractivePi4(
                "piper-pi4",
                "/models/piper/en_US-lessac-medium.onnx",
                "/models/piper/en_US-lessac-medium.onnx.json",
                Map.of("Seoyoon", "/sʌ.juːn/", "Murim", "/mu.ɾim/"),
                Map.of());
        assertTrue(PipelineDefinitionValidator.validate(piperPi4).valid());
        assertEquals(2, piperPi4.getServing().getMaxCpuThreads());
        assertEquals("512m", piperPi4.getServing().getHeapSize());
        assertEquals(300L, piperPi4.getServing().getIdleUnloadSeconds());

        UnifiedPipelineDefinition kokoroPi4 = AudioPipelineDefinitionSupport.kokoroAudiobookPi4(
                "kokoro-pi4",
                "/models/kokoro/model_quantized.onnx",
                "/models/kokoro/voices",
                Map.of("voice", "af_heart"));
        assertTrue(PipelineDefinitionValidator.validate(kokoroPi4).valid());
        assertEquals(2, kokoroPi4.getServing().getMaxCpuThreads());
        assertEquals(19, kokoroPi4.getServing().getProcessNice());
        assertEquals("1g", kokoroPi4.getServing().getHeapSize());
        assertEquals(300L, kokoroPi4.getServing().getIdleUnloadSeconds());
    }
}
