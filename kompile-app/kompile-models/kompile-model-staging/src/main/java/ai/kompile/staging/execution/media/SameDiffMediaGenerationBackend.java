/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.staging.execution.media;

import ai.kompile.modelmanager.registry.MediaGenerationConfig;
import ai.kompile.modelmanager.registry.ModelEntry;
import ai.kompile.modelmanager.registry.ModelType;
import org.eclipse.deeplearning4j.llm.tokenizer.HuggingFaceTokenizer;
import org.eclipse.deeplearning4j.pipeline.SchedulerConfig;
import org.eclipse.deeplearning4j.pipeline.diffusion.FlowMatchEulerScheduler;
import org.eclipse.deeplearning4j.pipeline.diffusion.NoiseScheduler;
import org.eclipse.deeplearning4j.pipeline.diffusion.NoiseSchedulerFactory;
import org.eclipse.deeplearning4j.pipeline.diffusion.PromptEncoder;
import org.eclipse.deeplearning4j.pipeline.diffusion.SameDiffImageGenerator;
import org.eclipse.deeplearning4j.pipeline.diffusion.SameDiffVideoGenerator;
import org.eclipse.deeplearning4j.pipeline.media.ImageFileWriter;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerator;
import org.eclipse.deeplearning4j.pipeline.media.VideoFileWriter;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.serde.SDZSerializer;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

/**
 * Registry and filesystem-policy adapter for {@link SameDiffImageGenerator} and
 * {@link SameDiffVideoGenerator}.
 */
@Component
public final class SameDiffMediaGenerationBackend implements MediaGenerationBackend {

    @Override
    public boolean supports(ModelEntry model) {
        return model != null
                && (model.getType() == ModelType.IMAGE_GENERATION || model.getType() == ModelType.VIDEO_GENERATION);
    }

    @Override
    public MediaGenerator load(ModelEntry model, Path modelDirectory) throws Exception {
        Objects.requireNonNull(model, "model");
        Path dir = Objects.requireNonNull(modelDirectory, "modelDirectory").toAbsolutePath().normalize();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Model directory does not exist: " + dir);
        }
        Path realDir = dir.toRealPath(LinkOption.NOFOLLOW_LINKS);
        MediaGenerationConfig cfg = model.getMediaGeneration() != null
                ? model.getMediaGeneration()
                : new MediaGenerationConfig();

        String version = model.getEffectiveVersion() != null ? model.getEffectiveVersion() : "1";
        String configVersion = (cfg.getBackend() != null ? cfg.getBackend() : "samediff")
                + ":" + model.getModelId() + ":" + version;

        Path denoiserPath = resolveComponent(realDir, cfg.getDenoiserFile(),
                model.getModelFile(), "unet/model.sdz", "transformer/model.sdz", "model.sdz", "model.fb");
        if (denoiserPath == null) {
            throw new IOException("No denoiser/model file found in " + realDir);
        }
        Path textEncoderPath = resolveComponent(realDir, cfg.getTextEncoderFile(),
                "text_encoder/model.sdz", "text_encoder/model.fb");
        Path vaeDecoderPath = resolveComponent(realDir, cfg.getVaeDecoderFile(),
                "vae_decoder/model.sdz", "vae/model.sdz", "vae_decoder/model.fb");
        Path tokenizerPath = resolveComponent(realDir, cfg.getTokenizerFile(),
                "tokenizer/tokenizer.json", "tokenizer.json");

        SameDiff denoiser = loadGraph(denoiserPath);
        SameDiff textEncoder = textEncoderPath != null ? loadGraph(textEncoderPath) : null;
        SameDiff vaeDecoder = vaeDecoderPath != null ? loadGraph(vaeDecoderPath) : null;
        PromptEncoder promptEncoder = buildPromptEncoder(tokenizerPath);

        SchedulerConfig schedulerConfig = SchedulerConfig.loadIfExists(realDir.toFile()).orElse(null);

        if (model.getType() == ModelType.VIDEO_GENERATION) {
            boolean singleShot = MediaGenerationConfig.SAMEDIFF_VIDEO_SINGLE_BACKEND.equalsIgnoreCase(cfg.getBackend());
            NoiseScheduler scheduler = singleShot ? null
                    : (cfg.getSchedulerType() != null && !cfg.getSchedulerType().isBlank()
                            ? NoiseSchedulerFactory.create(cfg.getSchedulerType(), schedulerConfig)
                            : (schedulerConfig != null ? NoiseSchedulerFactory.create(schedulerConfig)
                                    : new FlowMatchEulerScheduler(null)));
            return SameDiffVideoGenerator.builder()
                    .denoiser(denoiser)
                    .textEncoder(textEncoder)
                    .vaeDecoder(vaeDecoder)
                    .scheduler(scheduler)
                    .promptEncoder(promptEncoder)
                    .singleShotMode(singleShot)
                    .defaultWidth(cfg.getDefaultWidth())
                    .defaultHeight(cfg.getDefaultHeight())
                    .defaultNumFrames(cfg.getDefaultNumFrames())
                    .defaultFps(cfg.getDefaultFps())
                    .latentChannels(cfg.getLatentChannels())
                    .spatialScaleFactor(cfg.getSpatialScaleFactor())
                    .temporalScaleFactor(cfg.getTemporalScaleFactor())
                    .vaeScalingFactor(cfg.getVaeScalingFactor())
                    .vaeShiftFactor(cfg.getVaeShiftFactor())
                    .defaultSteps(cfg.getDefaultSteps())
                    .defaultGuidanceScale(cfg.getDefaultGuidanceScale())
                    .defaultFormat(VideoFileWriter.Format.fromString(cfg.getOutputFormat()))
                    .modelId(model.getModelId())
                    .modelVersion(version)
                    .configurationVersion(configVersion)
                    .defaultConfidence(cfg.getDefaultConfidence())
                    .build();
        }

        boolean singleShot = MediaGenerationConfig.SAMEDIFF_IMAGE_SINGLE_BACKEND.equalsIgnoreCase(cfg.getBackend());
        NoiseScheduler scheduler = singleShot ? null
                : (cfg.getSchedulerType() != null && !cfg.getSchedulerType().isBlank()
                        ? NoiseSchedulerFactory.create(cfg.getSchedulerType(), schedulerConfig)
                        : NoiseSchedulerFactory.create(schedulerConfig));
        return SameDiffImageGenerator.builder()
                .denoiser(denoiser)
                .textEncoder(textEncoder)
                .vaeDecoder(vaeDecoder)
                .scheduler(scheduler)
                .promptEncoder(promptEncoder)
                .singleShotMode(singleShot)
                .defaultWidth(cfg.getDefaultWidth())
                .defaultHeight(cfg.getDefaultHeight())
                .latentChannels(cfg.getLatentChannels())
                .vaeScaleFactor(cfg.getSpatialScaleFactor())
                .vaeScalingFactor(cfg.getVaeScalingFactor())
                .vaeShiftFactor(cfg.getVaeShiftFactor())
                .defaultSteps(cfg.getDefaultSteps())
                .defaultGuidanceScale(cfg.getDefaultGuidanceScale())
                .defaultFormat(ImageFileWriter.Format.fromString(cfg.getOutputFormat()))
                .modelId(model.getModelId())
                .modelVersion(version)
                .configurationVersion(configVersion)
                .defaultConfidence(cfg.getDefaultConfidence())
                .build();
    }

    private static PromptEncoder buildPromptEncoder(Path tokenizerPath) throws Exception {
        if (tokenizerPath != null && Files.isRegularFile(tokenizerPath)) {
            HuggingFaceTokenizer tokenizer = HuggingFaceTokenizer.fromFile(tokenizerPath.toFile());
            return prompt -> {
                int[] ids = tokenizer.encode(prompt == null ? "" : prompt, true).getIds();
                int maxTokens = 77;
                long[] padded = new long[maxTokens];
                int len = Math.min(ids.length, maxTokens);
                for (int i = 0; i < len; i++) {
                    padded[i] = ids[i];
                }
                return Nd4j.createFromArray(padded).reshape(1, maxTokens);
            };
        }
        return PromptEncoder.utf8Bytes(77, DataType.INT64);
    }

    private static SameDiff loadGraph(Path file) throws IOException {
        String lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sdz")) {
            return SDZSerializer.load(file.toFile(), false);
        }
        return SameDiff.load(file.toFile(), false);
    }

    private static Path resolveComponent(Path realRoot, String explicit, String... candidates) throws IOException {
        if (explicit != null && !explicit.isBlank()) {
            Path p = realRoot.resolve(explicit).normalize();
            if (p.startsWith(realRoot) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                Path real = p.toRealPath(LinkOption.NOFOLLOW_LINKS);
                if (real.startsWith(realRoot)) {
                    return real;
                }
            }
        }
        for (String candidate : candidates) {
            if (candidate == null || candidate.isBlank()) continue;
            Path p = realRoot.resolve(candidate).normalize();
            if (p.startsWith(realRoot) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                Path real = p.toRealPath(LinkOption.NOFOLLOW_LINKS);
                if (real.startsWith(realRoot)) {
                    return real;
                }
            }
        }
        return null;
    }
}
