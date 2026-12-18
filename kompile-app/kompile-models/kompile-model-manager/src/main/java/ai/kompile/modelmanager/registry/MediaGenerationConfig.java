/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.modelmanager.registry;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Typed serving ABI for registered image and video generation models.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class MediaGenerationConfig {

    public static final String SAMEDIFF_IMAGE_DIFFUSION_BACKEND = "samediff_image_diffusion";
    public static final String SAMEDIFF_IMAGE_SINGLE_BACKEND = "samediff_image_single";
    public static final String SAMEDIFF_VIDEO_DIFFUSION_BACKEND = "samediff_video_diffusion";
    public static final String SAMEDIFF_VIDEO_SINGLE_BACKEND = "samediff_video_single";

    @Builder.Default
    private String backend = SAMEDIFF_IMAGE_DIFFUSION_BACKEND;

    @JsonProperty("denoiser_file")
    private String denoiserFile;

    @JsonProperty("text_encoder_file")
    private String textEncoderFile;

    @JsonProperty("vae_decoder_file")
    private String vaeDecoderFile;

    @JsonProperty("tokenizer_file")
    private String tokenizerFile;

    @JsonProperty("scheduler_type")
    private String schedulerType;

    @JsonProperty("default_width")
    @Builder.Default
    private int defaultWidth = 512;

    @JsonProperty("default_height")
    @Builder.Default
    private int defaultHeight = 512;

    @JsonProperty("default_num_frames")
    @Builder.Default
    private int defaultNumFrames = 16;

    @JsonProperty("default_fps")
    @Builder.Default
    private double defaultFps = 8.0d;

    @JsonProperty("latent_channels")
    @Builder.Default
    private int latentChannels = 4;

    @JsonProperty("spatial_scale_factor")
    @Builder.Default
    private int spatialScaleFactor = 8;

    @JsonProperty("temporal_scale_factor")
    @Builder.Default
    private int temporalScaleFactor = 4;

    @JsonProperty("vae_scaling_factor")
    @Builder.Default
    private float vaeScalingFactor = 0.18215f;

    @JsonProperty("vae_shift_factor")
    @Builder.Default
    private float vaeShiftFactor = 0.0f;

    @JsonProperty("default_steps")
    @Builder.Default
    private int defaultSteps = 20;

    @JsonProperty("default_guidance_scale")
    @Builder.Default
    private double defaultGuidanceScale = 7.5d;

    @JsonProperty("output_format")
    private String outputFormat;

    @JsonProperty("default_confidence")
    @Builder.Default
    private double defaultConfidence = 1.0d;
}
