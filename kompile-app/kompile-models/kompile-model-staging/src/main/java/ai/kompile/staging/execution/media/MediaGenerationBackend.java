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

import ai.kompile.modelmanager.registry.ModelEntry;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerator;

import java.nio.file.Path;

/**
 * Staging-owned loader bridge for registered image and video generation models.
 */
public interface MediaGenerationBackend {

    boolean supports(ModelEntry model);

    MediaGenerator load(ModelEntry model, Path modelDirectory) throws Exception;
}
