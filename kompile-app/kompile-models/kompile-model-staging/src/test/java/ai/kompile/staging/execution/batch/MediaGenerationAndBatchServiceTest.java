/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.staging.execution.batch;

import ai.kompile.modelmanager.registry.MediaGenerationConfig;
import ai.kompile.modelmanager.registry.ModelEntry;
import ai.kompile.modelmanager.registry.ModelMetadata;
import ai.kompile.modelmanager.registry.ModelType;
import ai.kompile.modelmanager.registry.RegistryService;
import ai.kompile.staging.execution.media.MediaGenerationBackend;
import ai.kompile.staging.execution.media.MediaGenerationManifest;
import ai.kompile.staging.execution.media.MediaGenerationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.deeplearning4j.pipeline.media.GeneratedMediaArtifact;
import org.eclipse.deeplearning4j.pipeline.media.ImageFileWriter;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerationRequest;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerator;
import org.eclipse.deeplearning4j.pipeline.media.MediaModality;
import org.eclipse.deeplearning4j.pipeline.media.VideoFileWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MediaGenerationAndBatchServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void offlineBatchExecutesImageAndVideoGenerationRequestsDurably() throws Exception {
        RegistryService registry = mock(RegistryService.class);
        Path imgDir = tempDir.resolve("models/img");
        Path vidDir = tempDir.resolve("models/vid");
        Files.createDirectories(imgDir);
        Files.createDirectories(vidDir);

        ModelEntry imgEntry = ModelEntry.builder()
                .modelId("test-img")
                .type(ModelType.IMAGE_GENERATION)
                .path("img")
                .metadata(ModelMetadata.builder().version("1.0").build())
                .mediaGeneration(MediaGenerationConfig.builder().defaultWidth(8).defaultHeight(8).build())
                .build();
        ModelEntry vidEntry = ModelEntry.builder()
                .modelId("test-vid")
                .type(ModelType.VIDEO_GENERATION)
                .path("vid")
                .metadata(ModelMetadata.builder().version("1.0").build())
                .mediaGeneration(MediaGenerationConfig.builder().defaultWidth(8).defaultHeight(8).defaultNumFrames(3).build())
                .build();

        when(registry.getActiveModelByType(ModelType.IMAGE_GENERATION)).thenReturn(Optional.of(imgEntry));
        when(registry.getActiveModelByType(ModelType.VIDEO_GENERATION)).thenReturn(Optional.of(vidEntry));
        when(registry.getModelsDir()).thenReturn(tempDir.resolve("models"));

        MediaGenerationBackend stubBackend = new MediaGenerationBackend() {
            @Override
            public boolean supports(ModelEntry model) {
                return true;
            }

            @Override
            public MediaGenerator load(ModelEntry model, Path modelDirectory) {
                if (model.getType() == ModelType.VIDEO_GENERATION) {
                    return new MediaGenerator() {
                        @Override
                        public MediaModality modality() { return MediaModality.VIDEO; }

                        @Override
                        public GeneratedMediaArtifact generate(MediaGenerationRequest req, Path outDir) throws Exception {
                            try (INDArray frames = Nd4j.zeros(DataType.FLOAT, 3, 3, 8, 8)) {
                                Path avi = new VideoFileWriter(VideoFileWriter.Format.AVI_MJPEG, 8.0)
                                        .write(frames, outDir, req.getRunId() + ".avi");
                                return new GeneratedMediaArtifact(avi, MediaModality.VIDEO, "video/x-msvideo",
                                        "test-vid", "1.0", "v1", 1.0, Map.of("numFrames", 3));
                            }
                        }
                    };
                }
                return new MediaGenerator() {
                    @Override
                    public MediaModality modality() { return MediaModality.IMAGE; }

                    @Override
                    public GeneratedMediaArtifact generate(MediaGenerationRequest req, Path outDir) throws Exception {
                        try (INDArray img = Nd4j.zeros(DataType.FLOAT, 3, 8, 8)) {
                            Path png = new ImageFileWriter().write(img, outDir, req.getRunId() + ".png");
                            return new GeneratedMediaArtifact(png, MediaModality.IMAGE, "image/png",
                                    "test-img", "1.0", "v1", 1.0, Map.of("width", 8, "height", 8));
                        }
                    }
                };
            }
        };

        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        MediaGenerationService mediaService = new MediaGenerationService(
                registry, List.of(stubBackend), mapper, tempDir.resolve("generated-media").toString());

        // Direct image + idempotent replay
        UUID runId = UUID.randomUUID();
        MediaGenerationManifest img1 = mediaService.generateImage(
                MediaGenerationRequest.builder().runId(runId).prompt("mountain lake").build());
        MediaGenerationManifest img2 = mediaService.generateImage(
                MediaGenerationRequest.builder().runId(runId).prompt("mountain lake").build());
        assertEquals(img1.contentHash(), img2.contentHash());
        assertEquals("image/png", img1.mediaType());
        assertTrue(Files.isRegularFile(mediaService.openArtifact(runId).contentPath()));

        // Offline batch over /v1/videos/generations
        OfflineBatchService batchService = new OfflineBatchService(
                null, null, mediaService, mapper, tempDir.resolve("batches"));
        try {
            OfflineBatchService.BatchJobRecord job = batchService.submit(
                    new OfflineBatchService.SubmitBatchRequest(
                            OfflineBatchService.ENDPOINT_VIDEOS,
                            null,
                            List.of(
                                    new OfflineBatchService.BatchItemInput("v1", Map.of("prompt", "ocean waves")),
                                    new OfflineBatchService.BatchItemInput("v2", Map.of("prompt", "city skyline"))),
                            Map.of("suite", "test")));

            OfflineBatchService.BatchJobRecord current = job;
            long deadline = System.currentTimeMillis() + 15_000;
            while ("in_progress".equals(current.status()) && System.currentTimeMillis() < deadline) {
                Thread.sleep(25);
                current = batchService.get(job.id()).orElseThrow();
            }
            assertEquals("completed", current.status());
            assertEquals(2, current.totalRequests());
            assertEquals(2, current.completedRequests());
            assertEquals(0, current.failedRequests());
            List<String> lines = Files.readAllLines(batchService.outputFile(job.id()));
            assertEquals(2, lines.size());
        } finally {
            batchService.shutdown();
            mediaService.shutdown();
        }
    }
}
