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
import org.eclipse.deeplearning4j.pipeline.diffusion.NoiseScheduler;
import org.eclipse.deeplearning4j.pipeline.diffusion.NoiseSchedulerFactory;
import org.eclipse.deeplearning4j.pipeline.diffusion.PromptEncoder;
import org.eclipse.deeplearning4j.pipeline.diffusion.SameDiffImageGenerator;
import org.eclipse.deeplearning4j.pipeline.media.GeneratedMediaArtifact;
import org.eclipse.deeplearning4j.pipeline.media.ImageFileWriter;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerationRequest;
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
 * Pipeline step runner for image generation using SameDiff single-shot or
 * multi-component diffusion / flow-matching models.
 */
public class ImageGenerationStepRunner implements PipelineStepRunner {

    private SameDiffImageGenerator generator;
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
                "unet/model.sdz", "transformer/model.sdz", "denoiser/model.sdz", "model.sdz",
                "unet/model.fb", "transformer/model.fb", "model.fb");
        if (denoiserPath == null || !Files.isRegularFile(denoiserPath)) {
            throw new IOException("IMAGE_GENERATION requires an existing model file via modelPath/modelDir/denoiserPath");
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
                scheduler = schedulerType != null
                        ? NoiseSchedulerFactory.create(schedulerType, schedulerConfig)
                        : NoiseSchedulerFactory.create(schedulerConfig);
            }

            SameDiffImageGenerator.Builder builder = SameDiffImageGenerator.builder()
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
                    .defaultWidth(MediaStepSupport.intParam(params, "width", 512))
                    .defaultHeight(MediaStepSupport.intParam(params, "height", 512))
                    .latentChannels(MediaStepSupport.intParam(params, "latentChannels", 4))
                    .vaeScaleFactor(MediaStepSupport.intParam(params, "vaeScaleFactor", 8))
                    .vaeScalingFactor((float) MediaStepSupport.doubleParam(params, "vaeScalingFactor", 0.18215d))
                    .vaeShiftFactor((float) MediaStepSupport.doubleParam(params, "vaeShiftFactor", 0.0d))
                    .defaultSteps(MediaStepSupport.intParam(params, "steps", 20))
                    .defaultGuidanceScale(MediaStepSupport.doubleParam(params, "guidanceScale", 7.5d))
                    .defaultFormat(ImageFileWriter.Format.fromString(
                            MediaStepSupport.stringParam(params, "format", "png")))
                    .modelId(MediaStepSupport.stringParam(params, "modelId", denoiserPath.getFileName().toString()))
                    .modelVersion(MediaStepSupport.stringParam(params, "modelVersion", "1"))
                    .configurationVersion(MediaStepSupport.stringParam(params, "configurationVersion", "v1"));

            this.generator = builder.build();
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
            throw new IllegalStateException("ImageGenerationStepRunner is not initialized");
        }
        String prompt = MediaStepSupport.stringFromData(input, "prompt", "text");
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("IMAGE_GENERATION requires 'prompt' or 'text' in input data");
        }
        String runIdStr = MediaStepSupport.stringFromData(input, "runId", "run_id");
        UUID runId = runIdStr != null ? UUID.fromString(runIdStr) : UUID.randomUUID();
        Path outputDir = MediaStepSupport.resolveOutputDirectory(input, configuredOutputDir, "img");

        MediaGenerationRequest request = MediaGenerationRequest.builder()
                .runId(runId)
                .prompt(prompt)
                .negativePrompt(MediaStepSupport.stringFromData(input, "negative_prompt", "negativePrompt"))
                .width(MediaStepSupport.intFromData(input, "width"))
                .height(MediaStepSupport.intFromData(input, "height"))
                .numInferenceSteps(MediaStepSupport.intFromData(input, "steps", "num_inference_steps"))
                .guidanceScale(MediaStepSupport.doubleFromData(input, "guidance_scale", "guidanceScale"))
                .seed(MediaStepSupport.longFromData(input, "seed"))
                .outputFormat(MediaStepSupport.stringFromData(input, "format", "output_format"))
                .build();

        GeneratedMediaArtifact artifact = generator.generate(request, outputDir);

        Data out = Data.empty();
        out.put("image_path", artifact.getCompletedFile().toString());
        out.put("artifact_path", artifact.getCompletedFile().toString());
        out.put("media_type", artifact.getMediaType());
        out.put("modality", artifact.getModality().id());
        out.put("model_id", artifact.getModelId());
        Object w = artifact.getMetadata().get("width");
        Object h = artifact.getMetadata().get("height");
        Object s = artifact.getMetadata().get("seed");
        if (w instanceof Number n) out.put("width", n.longValue());
        if (h instanceof Number n) out.put("height", n.longValue());
        if (s instanceof Number n) out.put("seed", n.longValue());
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
