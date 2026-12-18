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

import ai.kompile.pipelines.framework.api.PipelineStepRunner;
import ai.kompile.pipelines.framework.api.StepConfig;
import ai.kompile.pipelines.framework.api.context.Context;
import ai.kompile.pipelines.framework.api.data.Data;
import org.eclipse.deeplearning4j.llm.tokenizer.HuggingFaceTokenizer;
import org.eclipse.deeplearning4j.pipeline.SchedulerConfig;
import org.eclipse.deeplearning4j.pipeline.diffusion.FlowMatchEulerScheduler;
import org.eclipse.deeplearning4j.pipeline.diffusion.NoiseScheduler;
import org.eclipse.deeplearning4j.pipeline.diffusion.NoiseSchedulerFactory;
import org.eclipse.deeplearning4j.pipeline.diffusion.PromptEncoder;
import org.eclipse.deeplearning4j.pipeline.diffusion.SameDiffVideoGenerator;
import org.eclipse.deeplearning4j.pipeline.media.GeneratedMediaArtifact;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerationRequest;
import org.eclipse.deeplearning4j.pipeline.media.VideoFileWriter;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/**
 * Pipeline step runner for video generation backed by SameDiff single-shot or
 * multi-component spatio-temporal diffusion / flow-matching models.
 */
public class VideoGenerationStepRunner implements PipelineStepRunner {

    private SameDiffVideoGenerator generator;
    private HuggingFaceTokenizer hfTokenizer;
    private String configuredOutputDir;
    private boolean initialized;

    @Override
    public void init(StepConfig stepConfig, Context context) throws Exception {
        Map<String, Object> params = (stepConfig != null && stepConfig.getParameters() != null)
                ? stepConfig.getParameters().toMap() : Map.of();
        this.configuredOutputDir = MediaStepSupport.stringParam(params, "outputDir", null);

        String modelDirStr = MediaStepSupport.stringParam(params, "modelDir",
                MediaStepSupport.stringParam(params, "modelPath", null));
        Path baseDir = null;
        Path explicitModelFile = null;
        if (modelDirStr != null) {
            Path p = Path.of(modelDirStr).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) {
                baseDir = p;
            } else {
                explicitModelFile = p;
                baseDir = p.getParent();
            }
        }

        Path denoiserPath = MediaStepSupport.resolveOptionalComponent(
                baseDir,
                MediaStepSupport.stringParam(params, "denoiserPath",
                        explicitModelFile != null ? explicitModelFile.toString() : null),
                "transformer/model.sdz", "unet/model.sdz", "denoiser/model.sdz", "model.sdz",
                "transformer/model.fb", "unet/model.fb", "model.fb");
        if (denoiserPath == null || !Files.isRegularFile(denoiserPath)) {
            throw new IOException("VIDEO_GENERATION requires an existing model file via modelPath/modelDir/denoiserPath");
        }

        Path textEncoderPath = MediaStepSupport.resolveOptionalComponent(
                baseDir,
                MediaStepSupport.stringParam(params, "textEncoderPath", null),
                "text_encoder/model.sdz", "text_encoder/model.fb");
        Path vaeDecoderPath = MediaStepSupport.resolveOptionalComponent(
                baseDir,
                MediaStepSupport.stringParam(params, "vaeDecoderPath", null),
                "vae_decoder/model.sdz", "vae/model.sdz", "vae_decoder/model.fb", "vae/model.fb");
        Path tokenizerPath = MediaStepSupport.resolveOptionalComponent(
                baseDir,
                MediaStepSupport.stringParam(params, "tokenizerPath", null),
                "tokenizer/tokenizer.json", "tokenizer.json");

        SameDiff denoiser = null;
        SameDiff textEncoder = null;
        SameDiff vaeDecoder = null;
        try {
            denoiser = MediaStepSupport.loadSameDiff(denoiserPath);
            if (textEncoderPath != null && Files.isRegularFile(textEncoderPath)) {
                textEncoder = MediaStepSupport.loadSameDiff(textEncoderPath);
            }
            if (vaeDecoderPath != null && Files.isRegularFile(vaeDecoderPath)) {
                vaeDecoder = MediaStepSupport.loadSameDiff(vaeDecoderPath);
            }

            int maxPromptTokens = MediaStepSupport.intParam(params, "maxPromptTokens", 77);
            DataType tokenDtype = "int32".equalsIgnoreCase(MediaStepSupport.stringParam(params, "tokenDataType", "int64"))
                    ? DataType.INT32 : DataType.INT64;
            PromptEncoder promptEncoder = buildPromptEncoder(tokenizerPath, maxPromptTokens, tokenDtype);

            boolean singleShot = MediaStepSupport.boolParam(params, "singleShot", false);
            NoiseScheduler scheduler = null;
            if (!singleShot) {
                SchedulerConfig schedulerConfig = baseDir != null
                        ? SchedulerConfig.loadIfExists(baseDir.toFile()).orElse(null)
                        : null;
                String schedulerType = MediaStepSupport.stringParam(params, "schedulerType", null);
                if (schedulerType != null) {
                    scheduler = NoiseSchedulerFactory.create(schedulerType, schedulerConfig);
                } else if (schedulerConfig != null) {
                    scheduler = NoiseSchedulerFactory.create(schedulerConfig);
                } else {
                    scheduler = new FlowMatchEulerScheduler(null);
                }
            }

            this.generator = SameDiffVideoGenerator.builder()
                    .denoiser(denoiser)
                    .textEncoder(textEncoder)
                    .vaeDecoder(vaeDecoder)
                    .scheduler(scheduler)
                    .promptEncoder(promptEncoder)
                    .singleShotMode(singleShot)
                    .textEncoderInputName(MediaStepSupport.stringParam(params, "textEncoderInputName", "input_ids"))
                    .textEncoderOutputName(MediaStepSupport.stringParam(params, "textEncoderOutputName", "last_hidden_state"))
                    .latentInputName(MediaStepSupport.stringParam(params, "latentInputName", "sample"))
                    .timestepInputName(MediaStepSupport.stringParam(params, "timestepInputName", "timestep"))
                    .conditioningInputName(MediaStepSupport.stringParam(params, "conditioningInputName", "encoder_hidden_states"))
                    .denoiserOutputName(MediaStepSupport.stringParam(params, "denoiserOutputName", "out_sample"))
                    .vaeInputName(MediaStepSupport.stringParam(params, "vaeInputName", "latent_sample"))
                    .vaeOutputName(MediaStepSupport.stringParam(params, "vaeOutputName", "sample"))
                    .defaultWidth(MediaStepSupport.intParam(params, "width", 256))
                    .defaultHeight(MediaStepSupport.intParam(params, "height", 256))
                    .defaultNumFrames(MediaStepSupport.intParam(params, "numFrames", 16))
                    .defaultFps(MediaStepSupport.doubleParam(params, "fps", 8.0d))
                    .latentChannels(MediaStepSupport.intParam(params, "latentChannels", 4))
                    .spatialScaleFactor(MediaStepSupport.intParam(params, "spatialScaleFactor", 8))
                    .temporalScaleFactor(MediaStepSupport.intParam(params, "temporalScaleFactor", 4))
                    .channelsFirstLatent(MediaStepSupport.boolParam(params, "channelsFirstLatent", true))
                    .vaeScalingFactor((float) MediaStepSupport.doubleParam(params, "vaeScalingFactor", 0.18215d))
                    .vaeShiftFactor((float) MediaStepSupport.doubleParam(params, "vaeShiftFactor", 0.0d))
                    .defaultSteps(MediaStepSupport.intParam(params, "steps", 20))
                    .defaultGuidanceScale(MediaStepSupport.doubleParam(params, "guidanceScale", 6.0d))
                    .defaultFormat(VideoFileWriter.Format.fromString(
                            MediaStepSupport.stringParam(params, "format", "avi")))
                    .modelId(MediaStepSupport.stringParam(params, "modelId", denoiserPath.getFileName().toString()))
                    .modelVersion(MediaStepSupport.stringParam(params, "modelVersion", "1"))
                    .configurationVersion(MediaStepSupport.stringParam(params, "configurationVersion", "v1"))
                    .build();
            this.initialized = true;
        } catch (Exception | Error failure) {
            if (denoiser != null) denoiser.close();
            if (textEncoder != null) textEncoder.close();
            if (vaeDecoder != null) vaeDecoder.close();
            if (hfTokenizer != null) {
                try { hfTokenizer.close(); } catch (Exception ignored) { }
            }
            throw failure;
        }
    }

    private PromptEncoder buildPromptEncoder(Path tokenizerPath, int maxTokens, DataType tokenDtype) throws Exception {
        if (tokenizerPath != null && Files.isRegularFile(tokenizerPath)) {
            this.hfTokenizer = HuggingFaceTokenizer.fromFile(tokenizerPath.toFile());
            return prompt -> {
                int[] ids = hfTokenizer.encode(prompt == null ? "" : prompt, true).getIds();
                long[] padded = new long[maxTokens];
                int len = Math.min(ids.length, maxTokens);
                for (int i = 0; i < len; i++) {
                    padded[i] = ids[i];
                }
                INDArray arr = Nd4j.createFromArray(padded).reshape(1, maxTokens);
                if (arr.dataType() != tokenDtype) {
                    INDArray cast = arr.castTo(tokenDtype);
                    arr.close();
                    return cast;
                }
                return arr;
            };
        }
        return PromptEncoder.utf8Bytes(maxTokens, tokenDtype);
    }

    @Override
    public Data exec(Data input, Context context) throws Exception {
        if (!initialized || generator == null) {
            throw new IllegalStateException("VideoGenerationStepRunner is not initialized");
        }
        String prompt = MediaStepSupport.stringFromData(input, "prompt", "text");
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("VIDEO_GENERATION requires 'prompt' or 'text' in input data");
        }
        String runIdStr = MediaStepSupport.stringFromData(input, "runId", "run_id");
        UUID runId = runIdStr != null ? UUID.fromString(runIdStr) : UUID.randomUUID();
        Path outputDir = MediaStepSupport.resolveOutputDirectory(input, configuredOutputDir, "video");

        MediaGenerationRequest request = MediaGenerationRequest.builder()
                .runId(runId)
                .prompt(prompt)
                .negativePrompt(MediaStepSupport.stringFromData(input, "negative_prompt", "negativePrompt"))
                .width(MediaStepSupport.intFromData(input, "width"))
                .height(MediaStepSupport.intFromData(input, "height"))
                .numFrames(MediaStepSupport.intFromData(input, "num_frames", "numFrames"))
                .fps(MediaStepSupport.doubleFromData(input, "fps"))
                .numInferenceSteps(MediaStepSupport.intFromData(input, "steps", "num_inference_steps"))
                .guidanceScale(MediaStepSupport.doubleFromData(input, "guidance_scale", "guidanceScale"))
                .seed(MediaStepSupport.longFromData(input, "seed"))
                .outputFormat(MediaStepSupport.stringFromData(input, "format", "output_format"))
                .build();

        GeneratedMediaArtifact artifact = generator.generate(request, outputDir);

        Data out = Data.empty();
        out.put("video_path", artifact.getCompletedFile().toString());
        out.put("artifact_path", artifact.getCompletedFile().toString());
        out.put("media_type", artifact.getMediaType());
        out.put("modality", artifact.getModality().id());
        out.put("model_id", artifact.getModelId());
        Object w = artifact.getMetadata().get("width");
        Object h = artifact.getMetadata().get("height");
        Object frames = artifact.getMetadata().get("numFrames");
        Object fps = artifact.getMetadata().get("fps");
        Object duration = artifact.getMetadata().get("durationSeconds");
        if (w instanceof Number n) out.put("width", n.longValue());
        if (h instanceof Number n) out.put("height", n.longValue());
        if (frames instanceof Number n) out.put("num_frames", n.longValue());
        if (fps instanceof Number n) out.put("fps", n.doubleValue());
        if (duration instanceof Number n) out.put("duration_seconds", n.doubleValue());
        return out;
    }

    @Override
    public boolean isInitialized() {
        return initialized;
    }

    @Override
    public void close() throws Exception {
        initialized = false;
        if (generator != null) {
            generator.close();
            generator = null;
        }
        if (hfTokenizer != null) {
            hfTokenizer.close();
            hfTokenizer = null;
        }
    }
}
