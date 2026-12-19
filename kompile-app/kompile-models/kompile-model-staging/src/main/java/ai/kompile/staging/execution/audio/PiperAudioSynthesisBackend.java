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
import ai.kompile.modelmanager.registry.ModelType;
import org.eclipse.deeplearning4j.audio.piper.PiperTtsModel;
import org.eclipse.deeplearning4j.audio.synthesis.AudioFileGenerator;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Registry and filesystem-policy adapter for {@link PiperTtsModel} (VITS) audio synthesis.
 */
@Component
public final class PiperAudioSynthesisBackend implements AudioSynthesisBackend {

    @Override
    public boolean supports(ModelEntry model) {
        AudioSynthesisConfig config = model == null ? null : model.getAudioSynthesis();
        return model != null
                && model.getType() == ModelType.AUDIO_SYNTHESIS
                && config != null
                && AudioSynthesisConfig.PIPER_TTS_BACKEND.equals(config.getBackend());
    }

    @Override
    public AudioFileGenerator load(ModelEntry model, Path modelDirectory) throws Exception {
        Objects.requireNonNull(model, "model");
        AudioSynthesisConfig config = Objects.requireNonNull(
                model.getAudioSynthesis(), "audio_synthesis configuration is required");
        Path dir = Objects.requireNonNull(modelDirectory, "modelDirectory").toAbsolutePath().normalize();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Model directory does not exist: " + dir);
        }
        Path realDir = dir.toRealPath(LinkOption.NOFOLLOW_LINKS);
        Path modelFile = AudioBackendSupport.containedExisting(realDir, model.getModelFile(), "model file");

        String configRelative = (config.getConfigFile() != null && !config.getConfigFile().isBlank())
                ? config.getConfigFile()
                : model.getModelFile() + ".json";
        Path configPath = AudioBackendSupport.containedExisting(realDir, configRelative, "piper config file");
        Path cachePath = AudioBackendSupport.containedOptionalCache(realDir, config.getGraphCacheFile());

        String version = model.getEffectiveVersion() != null ? model.getEffectiveVersion() : "1";
        PiperTtsModel.Builder builder = PiperTtsModel.builder()
                .modelPath(modelFile)
                .graphCachePath(cachePath)
                .configPath(configPath)
                .phonemizer(AudioBackendSupport.resolvePhonemizer(config))
                .pronunciationReplacer(AudioBackendSupport.resolvePronunciationReplacer(config, realDir))
                .modelId(model.getModelId())
                .modelVersion(version)
                .configurationVersion("piper:" + model.getModelId() + ":" + version);
        if (config.getPhonemeMapOverrides() != null && !config.getPhonemeMapOverrides().isEmpty()) {
            builder.phonemeMapOverrides(config.getPhonemeMapOverrides());
        }
        if (config.getMaxPhonemesPerChunk() != null && config.getMaxPhonemesPerChunk() > 0) {
            builder.maxPhonemesPerChunk(config.getMaxPhonemesPerChunk());
        }
        if (config.getInterChunkPauseSeconds() != null && config.getInterChunkPauseSeconds() >= 0.0f) {
            builder.interChunkPauseSeconds(config.getInterChunkPauseSeconds());
        }
        if (config.getMaxOutputSamples() > 0L) {
            builder.maxOutputSamples(config.getMaxOutputSamples());
        }
        builder.padToBucketLength(256);
        return builder.build();
    }
}
