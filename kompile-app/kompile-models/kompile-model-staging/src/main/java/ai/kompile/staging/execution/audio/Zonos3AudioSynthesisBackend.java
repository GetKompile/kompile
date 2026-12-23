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
import org.eclipse.deeplearning4j.audio.synthesis.AudioFileGenerator;
import org.eclipse.deeplearning4j.audio.zonos3.Zonos3SmallModel;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Registry and filesystem-policy adapter for {@link Zonos3SmallModel} TTS synthesis.
 */
@Component
public final class Zonos3AudioSynthesisBackend implements AudioSynthesisBackend {

    @Override
    public boolean supports(ModelEntry model) {
        AudioSynthesisConfig config = model == null ? null : model.getAudioSynthesis();
        return model != null
                && model.getType() == ModelType.AUDIO_SYNTHESIS
                && config != null
                && AudioSynthesisConfig.ZONOS3_TTS_BACKEND.equals(config.getBackend());
    }

    @Override
    public AudioFileGenerator load(ModelEntry model, Path modelDirectory) throws Exception {
        Objects.requireNonNull(model, "model");
        Path dir = Objects.requireNonNull(modelDirectory, "modelDirectory").toAbsolutePath().normalize();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("ZONOS3 model directory does not exist: " + dir);
        }
        return Zonos3SmallModel.fromDirectory(dir.toRealPath(LinkOption.NOFOLLOW_LINKS));
    }
}
