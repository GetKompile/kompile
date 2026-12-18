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
import org.eclipse.deeplearning4j.audio.kokoro.KokoroTtsModel;
import org.eclipse.deeplearning4j.audio.synthesis.AudioFileGenerator;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Registry and filesystem-policy adapter for {@link KokoroTtsModel} audio synthesis.
 */
@Component
public final class KokoroAudioSynthesisBackend implements AudioSynthesisBackend {

    @Override
    public boolean supports(ModelEntry model) {
        AudioSynthesisConfig config = model == null ? null : model.getAudioSynthesis();
        return model != null
                && model.getType() == ModelType.AUDIO_SYNTHESIS
                && config != null
                && AudioSynthesisConfig.KOKORO_TTS_BACKEND.equals(config.getBackend());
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

        Path voicesPath;
        if (config.getVoicesFile() != null && !config.getVoicesFile().isBlank()) {
            voicesPath = AudioBackendSupport.containedExisting(realDir, config.getVoicesFile(), "voices file");
        } else if (Files.isDirectory(realDir.resolve("voices"), LinkOption.NOFOLLOW_LINKS)) {
            voicesPath = realDir.resolve("voices").toRealPath(LinkOption.NOFOLLOW_LINKS);
        } else {
            voicesPath = AudioBackendSupport.containedExisting(realDir, "voices.bin", "voices file");
        }
        Path cachePath = AudioBackendSupport.containedOptionalCache(realDir, config.getGraphCacheFile());

        String version = model.getEffectiveVersion() != null ? model.getEffectiveVersion() : "1";
        KokoroTtsModel.Builder builder = KokoroTtsModel.builder()
                .modelPath(modelFile)
                .graphCachePath(cachePath)
                .voicesPath(voicesPath)
                .phonemizer(AudioBackendSupport.resolvePhonemizer(config))
                .pronunciationReplacer(AudioBackendSupport.resolvePronunciationReplacer(config, realDir))
                .sampleRateHz(config.getSampleRateHz() > 0 ? config.getSampleRateHz() : KokoroTtsModel.DEFAULT_SAMPLE_RATE_HZ)
                .defaultSpeed(config.getDefaultSpeed() > 0 ? config.getDefaultSpeed() : 1.0f)
                .modelId(model.getModelId())
                .modelVersion(version)
                .configurationVersion("kokoro:" + model.getModelId() + ":" + version);
        if (config.getVoice() != null && !config.getVoice().isBlank()) {
            builder.defaultVoice(config.getVoice());
        }
        if (config.getLanguage() != null && !config.getLanguage().isBlank()) {
            builder.defaultLanguage(config.getLanguage());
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
        return builder.build();
    }
}
