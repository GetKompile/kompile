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
import ai.kompile.pipelines.framework.api.PipelineStepRunnerFactory;
import ai.kompile.pipelines.framework.api.configschema.ParameterSchema;
import ai.kompile.pipelines.framework.api.configschema.StepSchema;
import ai.kompile.pipelines.framework.api.configschema.StepSchemaProvider;
import ai.kompile.pipelines.framework.api.data.ValueType;

import java.util.List;
import java.util.Optional;

public class ImageGenerationStepRunnerFactory implements PipelineStepRunnerFactory, StepSchemaProvider {

    public static final String STEP_TYPE_NAME = "IMAGE_GENERATION";

    @Override
    public PipelineStepRunner create() {
        return new ImageGenerationStepRunner();
    }

    @Override
    public String stepTypeName() {
        return STEP_TYPE_NAME;
    }

    @Override
    public String getRunnerType() {
        return STEP_TYPE_NAME;
    }

    @Override
    public StepSchema getSchema() {
        return StepSchema.builder()
                .name(STEP_TYPE_NAME)
                .description("Generates images via SameDiff single-shot or multi-component diffusion/flow-matching models.")
                .parameters(List.of(
                        ParameterSchema.builder().name("modelDir").type(ValueType.STRING).description("Directory containing model components (unet/transformer, text_encoder, vae_decoder, scheduler_config.json) or single model path.").required(false).build(),
                        ParameterSchema.builder().name("modelPath").type(ValueType.STRING).description("Direct path to a SameDiff image model (.sdz/.fb).").required(false).build(),
                        ParameterSchema.builder().name("denoiserPath").type(ValueType.STRING).description("Explicit path to denoiser/UNet/DiT SameDiff model.").required(false).build(),
                        ParameterSchema.builder().name("textEncoderPath").type(ValueType.STRING).description("Optional path to text encoder SameDiff model.").required(false).build(),
                        ParameterSchema.builder().name("vaeDecoderPath").type(ValueType.STRING).description("Optional path to VAE decoder SameDiff model.").required(false).build(),
                        ParameterSchema.builder().name("tokenizerPath").type(ValueType.STRING).description("Optional path to HuggingFace tokenizer.json.").required(false).build(),
                        ParameterSchema.builder().name("schedulerType").type(ValueType.STRING).description("Noise scheduler: ddim, euler, or flow_match_euler.").defaultValue("ddim").required(false).build(),
                        ParameterSchema.builder().name("singleShot").type(ValueType.BOOLEAN).description("Run as single-step direct image model without iterative diffusion.").defaultValue(false).required(false).build(),
                        ParameterSchema.builder().name("width").type(ValueType.INT64).description("Default output image width in pixels.").defaultValue(512).required(false).build(),
                        ParameterSchema.builder().name("height").type(ValueType.INT64).description("Default output image height in pixels.").defaultValue(512).required(false).build(),
                        ParameterSchema.builder().name("steps").type(ValueType.INT64).description("Default inference steps.").defaultValue(20).required(false).build(),
                        ParameterSchema.builder().name("guidanceScale").type(ValueType.DOUBLE).description("Classifier-Free Guidance scale.").defaultValue(7.5).required(false).build(),
                        ParameterSchema.builder().name("format").type(ValueType.STRING).description("Output image format: png or jpeg.").defaultValue("png").required(false).build(),
                        ParameterSchema.builder().name("outputDir").type(ValueType.STRING).description("Directory for materialized output image files.").required(false).build()
                ))
                .inputs(List.of(
                        ParameterSchema.builder().name("prompt").type(ValueType.STRING).description("Text prompt describing the image to generate.").required(true).build(),
                        ParameterSchema.builder().name("negative_prompt").type(ValueType.STRING).description("Optional negative prompt for CFG.").required(false).build(),
                        ParameterSchema.builder().name("width").type(ValueType.INT64).description("Optional per-request width override.").required(false).build(),
                        ParameterSchema.builder().name("height").type(ValueType.INT64).description("Optional per-request height override.").required(false).build(),
                        ParameterSchema.builder().name("steps").type(ValueType.INT64).description("Optional per-request step count override.").required(false).build(),
                        ParameterSchema.builder().name("seed").type(ValueType.INT64).description("Optional RNG seed for reproducibility.").required(false).build()
                ))
                .outputs(List.of(
                        ParameterSchema.builder().name("image_path").type(ValueType.STRING).description("Absolute path to the generated image file.").required(true).build(),
                        ParameterSchema.builder().name("media_type").type(ValueType.STRING).description("MIME type (image/png or image/jpeg).").required(true).build(),
                        ParameterSchema.builder().name("width").type(ValueType.INT64).description("Generated image width.").required(false).build(),
                        ParameterSchema.builder().name("height").type(ValueType.INT64).description("Generated image height.").required(false).build()
                ))
                .build();
    }

    @Override
    public Optional<StepSchema> getSchema(String runnerClassName) {
        if (ImageGenerationStepRunner.class.getName().equals(runnerClassName)) {
            return Optional.of(getSchema());
        }
        return Optional.empty();
    }
}
