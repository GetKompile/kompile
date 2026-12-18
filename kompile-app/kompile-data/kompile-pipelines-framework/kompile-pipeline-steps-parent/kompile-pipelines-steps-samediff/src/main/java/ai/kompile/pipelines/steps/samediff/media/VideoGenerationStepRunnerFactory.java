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

public class VideoGenerationStepRunnerFactory implements PipelineStepRunnerFactory, StepSchemaProvider {

    public static final String STEP_TYPE_NAME = "VIDEO_GENERATION";

    @Override
    public PipelineStepRunner create() {
        return new VideoGenerationStepRunner();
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
                .description("Generates videos (.avi MJPEG or .mp4) via SameDiff single-shot or multi-component diffusion/flow-matching models.")
                .parameters(List.of(
                        ParameterSchema.builder().name("modelDir").type(ValueType.STRING).description("Directory containing video model components (transformer/unet, text_encoder, vae_decoder, scheduler_config.json) or single model path.").required(false).build(),
                        ParameterSchema.builder().name("modelPath").type(ValueType.STRING).description("Direct path to a SameDiff video model (.sdz/.fb).").required(false).build(),
                        ParameterSchema.builder().name("denoiserPath").type(ValueType.STRING).description("Explicit path to video denoiser SameDiff model.").required(false).build(),
                        ParameterSchema.builder().name("textEncoderPath").type(ValueType.STRING).description("Optional path to text encoder SameDiff model.").required(false).build(),
                        ParameterSchema.builder().name("vaeDecoderPath").type(ValueType.STRING).description("Optional path to 3D VAE decoder SameDiff model.").required(false).build(),
                        ParameterSchema.builder().name("schedulerType").type(ValueType.STRING).description("Noise scheduler: flow_match_euler, ddim, or euler.").defaultValue("flow_match_euler").required(false).build(),
                        ParameterSchema.builder().name("singleShot").type(ValueType.BOOLEAN).description("Run as single-step video model without iterative denoising.").defaultValue(false).required(false).build(),
                        ParameterSchema.builder().name("width").type(ValueType.INT64).description("Default video frame width in pixels.").defaultValue(256).required(false).build(),
                        ParameterSchema.builder().name("height").type(ValueType.INT64).description("Default video frame height in pixels.").defaultValue(256).required(false).build(),
                        ParameterSchema.builder().name("numFrames").type(ValueType.INT64).description("Default number of video frames.").defaultValue(16).required(false).build(),
                        ParameterSchema.builder().name("fps").type(ValueType.DOUBLE).description("Default playback frame rate.").defaultValue(8.0).required(false).build(),
                        ParameterSchema.builder().name("steps").type(ValueType.INT64).description("Default inference steps.").defaultValue(20).required(false).build(),
                        ParameterSchema.builder().name("guidanceScale").type(ValueType.DOUBLE).description("Classifier-Free Guidance scale.").defaultValue(6.0).required(false).build(),
                        ParameterSchema.builder().name("format").type(ValueType.STRING).description("Output video format: avi (pure-Java MJPEG) or mp4 (requires ffmpeg).").defaultValue("avi").required(false).build(),
                        ParameterSchema.builder().name("outputDir").type(ValueType.STRING).description("Directory for materialized output video files.").required(false).build()
                ))
                .inputs(List.of(
                        ParameterSchema.builder().name("prompt").type(ValueType.STRING).description("Text prompt describing the video to generate.").required(true).build(),
                        ParameterSchema.builder().name("negative_prompt").type(ValueType.STRING).description("Optional negative prompt for CFG.").required(false).build(),
                        ParameterSchema.builder().name("num_frames").type(ValueType.INT64).description("Optional per-request frame count override.").required(false).build(),
                        ParameterSchema.builder().name("fps").type(ValueType.DOUBLE).description("Optional per-request FPS override.").required(false).build(),
                        ParameterSchema.builder().name("seed").type(ValueType.INT64).description("Optional RNG seed.").required(false).build()
                ))
                .outputs(List.of(
                        ParameterSchema.builder().name("video_path").type(ValueType.STRING).description("Absolute path to the generated video file.").required(true).build(),
                        ParameterSchema.builder().name("media_type").type(ValueType.STRING).description("MIME type (video/x-msvideo or video/mp4).").required(true).build(),
                        ParameterSchema.builder().name("num_frames").type(ValueType.INT64).description("Number of generated frames.").required(false).build(),
                        ParameterSchema.builder().name("fps").type(ValueType.DOUBLE).description("Frame rate.").required(false).build(),
                        ParameterSchema.builder().name("duration_seconds").type(ValueType.DOUBLE).description("Video duration in seconds.").required(false).build()
                ))
                .build();
    }

    @Override
    public Optional<StepSchema> getSchema(String runnerClassName) {
        if (VideoGenerationStepRunner.class.getName().equals(runnerClassName)) {
            return Optional.of(getSchema());
        }
        return Optional.empty();
    }
}
