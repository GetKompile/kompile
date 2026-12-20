/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.staging.execution.audio;

import ai.kompile.modelmanager.registry.AudioSynthesisConfig;
import ai.kompile.modelmanager.registry.ModelEntry;
import ai.kompile.modelmanager.registry.ModelMetadata;
import ai.kompile.modelmanager.registry.ModelType;
import ai.kompile.modelmanager.registry.RegistryService;
import ai.kompile.staging.execution.batch.OfflineBatchService;
import ai.kompile.staging.execution.media.MediaGenerationService;
import ai.kompile.staging.web.OpenAiMediaAndBatchController;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.deeplearning4j.audio.synthesis.AudioChunk;
import org.eclipse.deeplearning4j.audio.synthesis.AudioChunkConsumer;
import org.eclipse.deeplearning4j.audio.synthesis.AudioSynthesisRequest;
import org.eclipse.deeplearning4j.audio.synthesis.GeneratedAudioFile;
import org.eclipse.deeplearning4j.audio.synthesis.StreamingAudioGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RealTimeAudioStreamingTest {

    @TempDir
    Path tempDir;

    @Test
    void streamsChunksWithResamplingAndCancellationWithoutDiskArtifacts() throws Exception {
        Path modelsDir = tempDir.resolve("models");
        Path modelSubDir = modelsDir.resolve("piper-test");
        Files.createDirectories(modelSubDir);
        Path modelFile = modelSubDir.resolve("voice.onnx");
        byte[] content = "dummy-model".getBytes(StandardCharsets.UTF_8);
        Files.write(modelFile, content);
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));

        ModelEntry entry = new ModelEntry();
        entry.setModelId("piper-en");
        entry.setType(ModelType.AUDIO_SYNTHESIS);
        entry.setPath("piper-test");
        entry.setModelFile("voice.onnx");
        entry.setMetadata(ModelMetadata.builder().version("1").build());
        entry.setChecksum("sha256:" + sha256);
        entry.setAudioSynthesis(AudioSynthesisConfig.builder()
                .backend(AudioSynthesisConfig.PIPER_TTS_BACKEND)
                .sampleRateHz(16_000)
                .build());

        RegistryService registry = mock(RegistryService.class);
        when(registry.getActiveModelByType(ModelType.AUDIO_SYNTHESIS)).thenReturn(Optional.of(entry));
        when(registry.getModelsDir()).thenReturn(modelsDir);

        StreamingAudioGenerator stubGenerator = new StreamingAudioGenerator() {
            @Override
            public int getSampleRateHz() {
                return 16_000;
            }

            @Override
            public void synthesizeStreaming(AudioSynthesisRequest request,
                                            BooleanSupplier cancelled,
                                            AudioChunkConsumer consumer) throws Exception {
                float[] chunk0 = new float[160];
                float[] chunk1 = new float[160];
                for (int i = 0; i < 160; i++) {
                    chunk0[i] = (float) Math.sin(2.0 * Math.PI * 440.0 * i / 16_000.0);
                    chunk1[i] = (float) Math.sin(2.0 * Math.PI * 440.0 * (i + 160) / 16_000.0);
                }
                if (cancelled.getAsBoolean()) {
                    throw new IOException("cancelled");
                }
                consumer.accept(new AudioChunk(chunk0, 16_000, 0, 2, "chunk0"));
                if (cancelled.getAsBoolean()) {
                    throw new IOException("cancelled");
                }
                consumer.accept(new AudioChunk(chunk1, 16_000, 1, 2, "chunk1"));
            }

            @Override
            public GeneratedAudioFile generate(AudioSynthesisRequest request, Path outputDirectory) {
                throw new AssertionError("Real-time streaming should not call file-based generate()");
            }
        };

        AudioSynthesisBackend backend = new AudioSynthesisBackend() {
            @Override
            public boolean supports(ModelEntry model) {
                return true;
            }

            @Override
            public StreamingAudioGenerator load(ModelEntry model, Path modelDirectory) {
                return stubGenerator;
            }
        };

        Path artifactRoot = tempDir.resolve("artifacts");
        AudioSynthesisService service = new AudioSynthesisService(
                registry, List.of(backend), new ObjectMapper(), artifactRoot);

        // Prepare stream & verify resampling from 16k -> 24k
        AudioSynthesisService.StreamSpec spec = service.prepareStream(24_000);
        assertEquals(24_000, spec.sampleRateHz());
        assertEquals("piper-en", spec.modelId());

        List<AudioChunk> received = new ArrayList<>();
        service.stream(
                new AudioSynthesisService.SynthesisCommand(
                        UUID.randomUUID(), "hello", "", "en-us", Map.of()),
                24_000,
                () -> false,
                received::add);
        assertEquals(2, received.size());
        assertEquals(24_000, received.get(0).getSampleRateHz());
        assertEquals(240, received.get(0).getSampleCount());
        assertEquals(240, received.get(1).getSampleCount());

        // Cooperative cancellation stops before second chunk
        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<AudioChunk> partial = new ArrayList<>();
        assertThrows(IOException.class, () -> service.stream(
                new AudioSynthesisService.SynthesisCommand(
                        UUID.randomUUID(), "hello", "", "en-us", Map.of()),
                null,
                cancelled::get,
                chunk -> {
                    partial.add(chunk);
                    cancelled.set(true);
                }));
        assertEquals(1, partial.size());

        // OpenAI /v1/audio/speech raw PCM and SSE streaming
        OpenAiMediaAndBatchController controller = new OpenAiMediaAndBatchController(
                service, mock(MediaGenerationService.class), mock(OfflineBatchService.class));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        MvcResult pcmResult = mvc.perform(post("/v1/audio/speech")
                        .contentType("application/json")
                        .content("{\"model\":\"piper-en\",\"input\":\"hello\",\"response_format\":\"pcm\",\"sample_rate\":24000}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Audio-Sample-Rate", "24000"))
                .andExpect(header().string("X-Audio-Format", "pcm_s16le"))
                .andReturn();
        assertEquals((240 + 240) * 2, pcmResult.getResponse().getContentAsByteArray().length);

        mvc.perform(post("/v1/audio/speech")
                        .contentType("application/json")
                        .content("{\"model\":\"piper-en\",\"input\":\"hello\",\"stream_format\":\"sse\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Audio-Sample-Rate", "16000"))
                .andExpect(content().string(containsString("event:speech.audio.delta")))
                .andExpect(content().string(containsString("event:speech.audio.done")));

        // Verify PiperAudioSynthesisBackend.supports() matches piper_tts
        PiperAudioSynthesisBackend piperBackend = new PiperAudioSynthesisBackend();
        assertTrue(piperBackend.supports(entry));
    }

    @Test
    void selectsExplicitPiperOrKokoroModelAndRejectsUnknownModel() throws Exception {
        Path modelsDir = tempDir.resolve("models-multi");
        Path kokoroDir = modelsDir.resolve("kokoro");
        Path piperDir = modelsDir.resolve("piper");
        Files.createDirectories(kokoroDir);
        Files.createDirectories(piperDir);

        byte[] kokoroBytes = "kokoro-dummy".getBytes(StandardCharsets.UTF_8);
        byte[] piperBytes = "piper-dummy".getBytes(StandardCharsets.UTF_8);
        Files.write(kokoroDir.resolve("model_quantized.onnx"), kokoroBytes);
        Files.write(piperDir.resolve("en_US-lessac-medium.onnx"), piperBytes);
        String kokoroSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(kokoroBytes));
        String piperSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(piperBytes));

        ModelEntry kokoroEntry = new ModelEntry();
        kokoroEntry.setModelId("kokoro-82m-v1.0-int8");
        kokoroEntry.setType(ModelType.AUDIO_SYNTHESIS);
        kokoroEntry.setPath("kokoro");
        kokoroEntry.setModelFile("model_quantized.onnx");
        kokoroEntry.setMetadata(ModelMetadata.builder().version("1").build());
        kokoroEntry.setChecksum("sha256:" + kokoroSha);
        kokoroEntry.setAudioSynthesis(AudioSynthesisConfig.builder()
                .backend(AudioSynthesisConfig.KOKORO_TTS_BACKEND)
                .sampleRateHz(24_000)
                .build());

        ModelEntry piperEntry = new ModelEntry();
        piperEntry.setModelId("piper-en-us-lessac-medium");
        piperEntry.setType(ModelType.AUDIO_SYNTHESIS);
        piperEntry.setPath("piper");
        piperEntry.setModelFile("en_US-lessac-medium.onnx");
        piperEntry.setMetadata(ModelMetadata.builder().version("1").build());
        piperEntry.setChecksum("sha256:" + piperSha);
        piperEntry.setAudioSynthesis(AudioSynthesisConfig.builder()
                .backend(AudioSynthesisConfig.PIPER_TTS_BACKEND)
                .sampleRateHz(22_050)
                .build());

        RegistryService registry = mock(RegistryService.class);
        when(registry.getActiveModelByType(ModelType.AUDIO_SYNTHESIS)).thenReturn(Optional.of(kokoroEntry));
        when(registry.getModel("kokoro-82m-v1.0-int8")).thenReturn(Optional.of(kokoroEntry));
        when(registry.getModel("piper-en-us-lessac-medium")).thenReturn(Optional.of(piperEntry));
        when(registry.getModel("missing-tts-model")).thenReturn(Optional.empty());
        when(registry.getModelsDir()).thenReturn(modelsDir);

        AudioSynthesisBackend backend = new AudioSynthesisBackend() {
            @Override
            public boolean supports(ModelEntry model) {
                return true;
            }

            @Override
            public StreamingAudioGenerator load(ModelEntry model, Path modelDirectory) {
                int sr = model.getAudioSynthesis().getSampleRateHz();
                return new StreamingAudioGenerator() {
                    @Override
                    public int getSampleRateHz() {
                        return sr;
                    }

                    @Override
                    public void synthesizeStreaming(AudioSynthesisRequest request,
                                                    BooleanSupplier cancelled,
                                                    AudioChunkConsumer consumer) throws Exception {
                        consumer.accept(new AudioChunk(new float[100], sr, 0, 1, request.getText()));
                    }

                    @Override
                    public GeneratedAudioFile generate(AudioSynthesisRequest request, Path outputDirectory) {
                        throw new AssertionError("Should use streaming");
                    }
                };
            }
        };

        AudioSynthesisService service = new AudioSynthesisService(
                registry, List.of(backend), new ObjectMapper(), tempDir.resolve("artifacts-multi"));
        OpenAiMediaAndBatchController controller = new OpenAiMediaAndBatchController(
                service, mock(MediaGenerationService.class), mock(OfflineBatchService.class));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        // Explicit Piper model overrides active Kokoro model
        mvc.perform(post("/v1/audio/speech")
                        .contentType("application/json")
                        .content("{\"model\":\"piper-en-us-lessac-medium\",\"input\":\"Hello from Piper\",\"response_format\":\"pcm\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Model-Id", "piper-en-us-lessac-medium"))
                .andExpect(header().string("X-Audio-Sample-Rate", "22050"));

        // Explicit Kokoro model selects Kokoro
        mvc.perform(post("/v1/audio/speech")
                        .contentType("application/json")
                        .content("{\"model\":\"kokoro-82m-v1.0-int8\",\"input\":\"Hello from Kokoro\",\"response_format\":\"pcm\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Model-Id", "kokoro-82m-v1.0-int8"))
                .andExpect(header().string("X-Audio-Sample-Rate", "24000"));

        // Unknown model ID fails cleanly with 503
        mvc.perform(post("/v1/audio/speech")
                        .contentType("application/json")
                        .content("{\"model\":\"missing-tts-model\",\"input\":\"Hello\",\"response_format\":\"pcm\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(containsString("missing-tts-model")));
    }
}
