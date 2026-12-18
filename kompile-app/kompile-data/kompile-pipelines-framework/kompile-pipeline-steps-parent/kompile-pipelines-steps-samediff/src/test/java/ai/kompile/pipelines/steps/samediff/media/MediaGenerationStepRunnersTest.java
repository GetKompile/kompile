/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.pipelines.steps.samediff.media;

import ai.kompile.pipelines.framework.api.PipelineStepRunnerFactory;
import ai.kompile.pipelines.framework.api.context.PipelineCancellationToken;
import ai.kompile.pipelines.framework.api.context.PipelineStreamChunk;
import ai.kompile.pipelines.framework.api.context.PipelineStreamListener;
import ai.kompile.pipelines.framework.api.data.Data;
import ai.kompile.pipelines.framework.core.config.GenericStepConfig;
import ai.kompile.pipelines.framework.core.context.DefaultContext;
import org.eclipse.deeplearning4j.audio.synthesis.AudioChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.serde.SDZSerializer;
import org.nd4j.linalg.api.buffer.DataType;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MediaGenerationStepRunnersTest {

    @TempDir
    Path tempDir;

    @Test
    void serviceLoaderDiscoversAllThreeMediaStepFactories() {
        Set<String> found = new HashSet<>();
        for (PipelineStepRunnerFactory factory : ServiceLoader.load(PipelineStepRunnerFactory.class)) {
            found.add(factory.stepTypeName());
        }
        assertTrue(found.contains(ImageGenerationStepRunnerFactory.STEP_TYPE_NAME));
        assertTrue(found.contains(AudioGenerationStepRunnerFactory.STEP_TYPE_NAME));
        assertTrue(found.contains(PronunciationReplacementStepRunnerFactory.STEP_TYPE_NAME));
        assertTrue(found.contains(VideoGenerationStepRunnerFactory.STEP_TYPE_NAME));
    }

    @Test
    void pronunciationReplacementStepComposesWithPiperAudioPipeline() throws Exception {
        Path dictFile = tempDir.resolve("pronunciations.tsv");
        Files.writeString(dictFile, "# domain dictionary\nSQL\tsequel\nKompile\t/kəmˈpaɪl/\nAPI\tA P I\n");

        Map<String, Object> pronParams = new HashMap<>();
        pronParams.put("dictionaryPath", dictFile.toString());
        pronParams.put("replacements", Map.of("DL4J", "deep learning for java"));
        pronParams.put("preserveOriginalText", true);

        GenericStepConfig pronCfg = new GenericStepConfig(
                PronunciationReplacementStepRunner.class.getName(), Data.fromMap(pronParams));

        try (PronunciationReplacementStepRunner pronStep = new PronunciationReplacementStepRunner()) {
            pronStep.init(pronCfg, new DefaultContext(Data.empty()));
            Data in = Data.fromMap(Map.of(
                    "text", "Kompile runs rapid SQL on DL4J, preserving [[həloʊ]]!",
                    "voice", "42",
                    "stream", true,
                    "targetSampleRateHz", 24000.0,
                    "pronunciation_replacements", Map.of("CUDA", "/ˈkuːdə/")));

            Data rewritten = pronStep.exec(in, new DefaultContext(in));
            String outText = rewritten.getString("text");
            assertEquals("[[kəmˈpaɪl]] runs rapid sequel on deep learning for java, preserving [[həloʊ]]!", outText);
            assertEquals("Kompile runs rapid SQL on DL4J, preserving [[həloʊ]]!", rewritten.getString("original_text"));
            // Downstream AUDIO_GENERATION streaming fields survive untouched
            assertEquals("42", rewritten.getString("voice"));
            assertTrue(rewritten.getBoolean("stream", false));
            assertEquals(24000.0, rewritten.getDouble("targetSampleRateHz"), 1e-6);

            // Per-request override passed via Data.fromMap (matching PipelineServingSubprocessMain)
            Data reqIn = Data.fromMap(Map.of(
                    "text", "Kompile with CUDA and API",
                    "pronunciation_replacements", Map.of("CUDA", "/ˈkuːdə/")));
            Data reqOut = pronStep.exec(reqIn, new DefaultContext(reqIn));
            assertEquals("[[kəmˈpaɪl]] with [[ˈkuːdə]] and A P I", reqOut.getString("text"));
        }
    }

    @Test
    void imageGenerationStepRunnerGeneratesPngFromSdz() throws Exception {
        Path modelDir = tempDir.resolve("img-model");
        Files.createDirectories(modelDir.resolve("unet"));
        Files.createDirectories(modelDir.resolve("vae_decoder"));

        SameDiff unet = SameDiff.create();
        SDVariable sample = unet.placeHolder("sample", DataType.FLOAT, -1, 3, 8, 8);
        SDVariable timestep = unet.placeHolder("timestep", DataType.FLOAT, 1);
        unet.math.mul(sample, 0.25).add(timestep.mul(0.0)).rename("out_sample");
        SDZSerializer.save(unet, modelDir.resolve("unet/model.sdz").toFile(), false, null);
        unet.close();

        SameDiff vae = SameDiff.create();
        SDVariable latent = vae.placeHolder("latent_sample", DataType.FLOAT, -1, 3, 8, 8);
        vae.math.tanh(latent).rename("sample");
        SDZSerializer.save(vae, modelDir.resolve("vae_decoder/model.sdz").toFile(), false, null);
        vae.close();

        Path outDir = tempDir.resolve("img-out");
        Map<String, Object> params = new HashMap<>();
        params.put("modelDir", modelDir.toString());
        params.put("schedulerType", "flow_match_euler");
        params.put("width", 8);
        params.put("height", 8);
        params.put("latentChannels", 3);
        params.put("vaeScaleFactor", 1);
        params.put("vaeScalingFactor", 1.0);
        params.put("steps", 2);
        params.put("guidanceScale", 1.0);
        params.put("outputDir", outDir.toString());

        GenericStepConfig cfg = new GenericStepConfig(
                ImageGenerationStepRunner.class.getName(), Data.fromMap(params));

        try (ImageGenerationStepRunner runner = new ImageGenerationStepRunner()) {
            runner.init(cfg, new DefaultContext(Data.empty()));
            assertTrue(runner.isInitialized());
            Data input = Data.empty();
            input.put("prompt", "a glowing lantern");
            input.put("seed", 123L);
            Data output = runner.exec(input, new DefaultContext(input));

            Path generated = Path.of(output.getString("image_path"));
            assertTrue(Files.isRegularFile(generated));
            assertEquals("image/png", output.getString("media_type"));
            BufferedImage img = ImageIO.read(generated.toFile());
            assertNotNull(img);
            assertEquals(8, img.getWidth());
            assertEquals(8, img.getHeight());
        }
    }

    @Test
    void audioGenerationStepRunnerGeneratesWavFromSdz() throws Exception {
        Path modelFile = tempDir.resolve("tts.sdz");
        SameDiff sd = SameDiff.create();
        SDVariable ids = sd.placeHolder("input_ids", DataType.INT32, 1, -1);
        SDVariable floats = ids.castTo(DataType.FLOAT);
        sd.math.mul(sd.math.tanh(floats), 0.25).rename("waveform");
        SDZSerializer.save(sd, modelFile.toFile(), false, null);
        sd.close();

        Path outDir = tempDir.resolve("audio-out");
        Map<String, Object> params = new HashMap<>();
        params.put("modelPath", modelFile.toString());
        params.put("backend", "samediff_waveform");
        params.put("tokenizerType", "utf8_bytes");
        params.put("sampleRateHz", 16000);
        params.put("outputDir", outDir.toString());

        GenericStepConfig cfg = new GenericStepConfig(
                AudioGenerationStepRunner.class.getName(), Data.fromMap(params));

        try (AudioGenerationStepRunner runner = new AudioGenerationStepRunner()) {
            runner.init(cfg, new DefaultContext(Data.empty()));
            Data input = Data.empty();
            input.put("text", "Hello from Kompile audio pipeline");
            Data output = runner.exec(input, new DefaultContext(input));

            Path wav = Path.of(output.getString("audio_path"));
            assertTrue(Files.isRegularFile(wav));
            assertEquals("audio/wav", output.getString("media_type"));
            assertEquals(16000L, output.getInt64("sample_rate_hz"));

            // Real-time streaming and in-memory PCM mode with resampling 16k -> 24k
            List<AudioChunk> chunks = new ArrayList<>();
            Data streamInput = Data.empty();
            streamInput.put("text", "Hello from Kompile audio pipeline");
            streamInput.put("targetSampleRateHz", 24000.0);
            runner.streamAudio(streamInput, () -> false, chunks::add);
            assertEquals(1, chunks.size());
            assertEquals(24000, chunks.get(0).getSampleRateHz());
            assertTrue(chunks.get(0).getSampleCount() > 0);

            Data pcmInput = Data.empty();
            pcmInput.put("text", "Hello from Kompile audio pipeline");
            pcmInput.put("outputMode", "pcm");
            pcmInput.put("targetSampleRateHz", 24000.0);
            Data pcmOut = runner.exec(pcmInput, new DefaultContext(pcmInput));
            assertEquals("audio/pcm", pcmOut.getString("media_type"));
            assertEquals(24000L, pcmOut.getInt64("sample_rate_hz"));
            byte[] pcmBytes = Base64.getDecoder().decode(pcmOut.getString("pcm_base64"));
            assertEquals(pcmOut.getInt64("output_samples") * 2L, pcmBytes.length);

            // Real-time streaming through PipelineStreamListener + cooperative cancellation + describe
            List<PipelineStreamChunk> emittedChunks = new ArrayList<>();
            Data liveInput = Data.empty();
            liveInput.put("text", "Hello streaming context");
            liveInput.put("stream", true);
            liveInput.put("targetSampleRateHz", 24000.0);
            DefaultContext liveCtx = new DefaultContext(liveInput);
            liveCtx.put(PipelineStreamListener.CONTEXT_KEY, (PipelineStreamListener) emittedChunks::add);
            liveCtx.put(PipelineCancellationToken.CONTEXT_KEY, (PipelineCancellationToken) () -> false);
            Data liveOut = runner.exec(liveInput, liveCtx);
            assertTrue(liveOut.getBoolean("streamed", false));
            assertFalse(liveOut.getBoolean("cancelled", true));
            assertEquals(1, emittedChunks.size());
            assertEquals("audio", emittedChunks.get(0).streamType());
            assertEquals("audio/pcm", emittedChunks.get(0).mediaType());
            assertEquals(24000, emittedChunks.get(0).metadata().get("sampleRateHz"));
            assertTrue(Base64.getDecoder().decode(emittedChunks.get(0).data()).length > 0);

            // Cooperative cancel before first chunk prevents emission and sets cancelled=true
            List<PipelineStreamChunk> cancelledChunks = new ArrayList<>();
            DefaultContext cancelCtx = new DefaultContext(liveInput);
            cancelCtx.put(PipelineStreamListener.CONTEXT_KEY, (PipelineStreamListener) cancelledChunks::add);
            cancelCtx.put(PipelineCancellationToken.CONTEXT_KEY, (PipelineCancellationToken) () -> true);
            Data cancelOut = runner.exec(liveInput, cancelCtx);
            assertTrue(cancelOut.getBoolean("cancelled", false));
            assertTrue(cancelledChunks.isEmpty());

            // Capability introspection via action=describe
            Data descIn = Data.empty();
            descIn.put("action", "describe");
            Data descOut = runner.exec(descIn, new DefaultContext(descIn));
            assertEquals("samediff_waveform", descOut.getString("backend"));
            assertTrue(descOut.getBoolean("streamingSupported", false));
            assertTrue(descOut.getBoolean("supportsTimingManifest", false));
            assertEquals(16000L, descOut.getInt64("nativeSampleRateHz"));

            // Multi-paragraph chunk streaming with cumulative timing_manifest
            List<PipelineStreamChunk> paraChunks = new ArrayList<>();
            Data paraIn = Data.fromMap(Map.of(
                    "stream", true,
                    "chunks", List.of(
                            Map.of("chunkId", "p-0", "paragraphIndex", 0, "text", "First paragraph"),
                            Map.of("chunkId", "p-1", "paragraphIndex", 1, "text", "Second paragraph here"))));
            DefaultContext paraCtx = new DefaultContext(paraIn);
            paraCtx.put(PipelineStreamListener.CONTEXT_KEY, (PipelineStreamListener) paraChunks::add);
            Data paraOut = runner.exec(paraIn, paraCtx);
            assertEquals(2, paraChunks.size());
            assertEquals("p-0", paraChunks.get(0).metadata().get("chunkId"));
            assertEquals("p-1", paraChunks.get(1).metadata().get("chunkId"));
            assertEquals(0, paraChunks.get(0).metadata().get("paragraphIndex"));
            assertEquals(1, paraChunks.get(1).metadata().get("paragraphIndex"));
            assertTrue(paraChunks.get(1).finalChunk());
            Object manifestObj = paraOut.toMap().get("timing_manifest");
            assertInstanceOf(List.class, manifestObj);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> manifest = (List<Map<String, Object>>) manifestObj;
            assertEquals(2, manifest.size());
            assertEquals("p-0", manifest.get(0).get("chunkId"));
            assertEquals("p-1", manifest.get(1).get("chunkId"));
            assertTrue(((Number) manifest.get(1).get("startMs")).longValue()
                    >= ((Number) manifest.get(0).get("endMs")).longValue());
        }
    }

    @Test
    void videoGenerationStepRunnerGeneratesAviFromSdz() throws Exception {
        Path modelDir = tempDir.resolve("vid-model");
        Files.createDirectories(modelDir.resolve("transformer"));
        Files.createDirectories(modelDir.resolve("vae_decoder"));

        SameDiff transformer = SameDiff.create();
        SDVariable sample = transformer.placeHolder("sample", DataType.FLOAT, 1, 3, 4, 8, 8);
        SDVariable timestep = transformer.placeHolder("timestep", DataType.FLOAT, 1);
        transformer.math.mul(sample, 0.3).add(timestep.mul(0.0)).rename("out_sample");
        SDZSerializer.save(transformer, modelDir.resolve("transformer/model.sdz").toFile(), false, null);
        transformer.close();

        SameDiff vae = SameDiff.create();
        SDVariable latent = vae.placeHolder("latent_sample", DataType.FLOAT, 1, 3, 4, 8, 8);
        vae.math.tanh(latent).rename("sample");
        SDZSerializer.save(vae, modelDir.resolve("vae_decoder/model.sdz").toFile(), false, null);
        vae.close();

        Path outDir = tempDir.resolve("vid-out");
        Map<String, Object> params = new HashMap<>();
        params.put("modelDir", modelDir.toString());
        params.put("schedulerType", "flow_match_euler");
        params.put("width", 8);
        params.put("height", 8);
        params.put("numFrames", 4);
        params.put("fps", 8.0);
        params.put("latentChannels", 3);
        params.put("spatialScaleFactor", 1);
        params.put("temporalScaleFactor", 1);
        params.put("vaeScalingFactor", 1.0);
        params.put("steps", 2);
        params.put("guidanceScale", 1.0);
        params.put("outputDir", outDir.toString());

        GenericStepConfig cfg = new GenericStepConfig(
                VideoGenerationStepRunner.class.getName(), Data.fromMap(params));

        try (VideoGenerationStepRunner runner = new VideoGenerationStepRunner()) {
            runner.init(cfg, new DefaultContext(Data.empty()));
            Data input = Data.empty();
            input.put("prompt", "clouds drifting over mountains");
            input.put("seed", 99L);
            Data output = runner.exec(input, new DefaultContext(input));

            Path avi = Path.of(output.getString("video_path"));
            assertTrue(Files.isRegularFile(avi));
            assertEquals("video/x-msvideo", output.getString("media_type"));
            assertEquals(4L, output.getInt64("num_frames"));
        }
    }
}
