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
import ai.kompile.modelmanager.registry.ModelType;
import ai.kompile.modelmanager.registry.RegistryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.annotation.PreDestroy;
import org.eclipse.deeplearning4j.pipeline.media.GeneratedMediaArtifact;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerationRequest;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerator;
import org.eclipse.deeplearning4j.pipeline.media.MediaModality;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Owns image and video model selection/loading, completed-file generation,
 * SHA-256 verification, and durable run-to-artifact manifests.
 */
@Service
public class MediaGenerationService {

    private static final String MANIFEST_FILE = "manifest.json";
    private static final String CONTENT_FILE = "content";

    private final RegistryService registryService;
    private final List<MediaGenerationBackend> backends;
    private final ObjectMapper objectMapper;
    private final Path artifactRoot;
    private final Object executionLock = new Object();
    private final Map<ModelType, LoadedGenerator> loadedGenerators = new EnumMap<>(ModelType.class);

    @Autowired
    public MediaGenerationService(
            RegistryService registryService,
            List<MediaGenerationBackend> backends,
            ObjectMapper objectMapper,
            @Value("${kompile.staging.generated-media-dir:"
                    + "#{systemProperties['user.home'] + '/.kompile/models/.generated-media'}}")
            String artifactRoot) {
        this(registryService, backends, objectMapper, Path.of(artifactRoot));
    }

    /** Test seam. */
    MediaGenerationService(RegistryService registryService,
                           List<MediaGenerationBackend> backends,
                           ObjectMapper objectMapper,
                           Path artifactRoot) {
        this.registryService = Objects.requireNonNull(registryService, "registryService");
        this.backends = List.copyOf(backends == null ? List.of() : backends);
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper")
                .copy().enable(SerializationFeature.INDENT_OUTPUT);
        this.artifactRoot = Objects.requireNonNull(artifactRoot, "artifactRoot").toAbsolutePath().normalize();
    }

    public MediaGenerationManifest generateImage(MediaGenerationRequest request) throws Exception {
        return generate(ModelType.IMAGE_GENERATION, MediaModality.IMAGE, request);
    }

    public MediaGenerationManifest generateVideo(MediaGenerationRequest request) throws Exception {
        return generate(ModelType.VIDEO_GENERATION, MediaModality.VIDEO, request);
    }

    public ArtifactContent openArtifact(UUID artifactReference) throws IOException {
        Objects.requireNonNull(artifactReference, "artifactReference");
        Path runDir = runDirectory(artifactReference);
        Path manifestPath = runDir.resolve(MANIFEST_FILE);
        if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new ArtifactNotFoundException("Generated media artifact not found: " + artifactReference);
        }
        MediaGenerationManifest manifest = objectMapper.readValue(
                manifestPath.toFile(), MediaGenerationManifest.class);
        Path content = runDir.resolve(CONTENT_FILE);
        if (!Files.isRegularFile(content, LinkOption.NOFOLLOW_LINKS)) {
            throw new ArtifactNotFoundException("Generated media content missing: " + artifactReference);
        }
        Path realContent = content.toRealPath(LinkOption.NOFOLLOW_LINKS);
        Path realRoot = artifactRoot.toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!realContent.startsWith(realRoot)) {
            throw new IOException("Generated media content escaped artifact root");
        }
        return new ArtifactContent(manifest, realContent);
    }

    private MediaGenerationManifest generate(ModelType modelType,
                                             MediaModality expectedModality,
                                             MediaGenerationRequest request) throws Exception {
        Objects.requireNonNull(request, "request");
        Files.createDirectories(artifactRoot);
        Path runDir = runDirectory(request.getRunId());
        Files.createDirectories(runDir);

        Path manifestPath = runDir.resolve(MANIFEST_FILE);
        if (Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
            return objectMapper.readValue(manifestPath.toFile(), MediaGenerationManifest.class);
        }

        Path workDir = runDir.resolve(".work-" + UUID.randomUUID());
        Files.createDirectory(workDir);
        try {
            GeneratedMediaArtifact generated;
            synchronized (executionLock) {
                MediaGenerator generator = resolveActiveGenerator(modelType);
                generated = generator.generate(request, workDir);
            }
            if (generated == null) {
                throw new IllegalStateException("Media generator returned null artifact");
            }
            if (generated.getModality() != expectedModality) {
                throw new IllegalStateException("Expected modality " + expectedModality + " but got " + generated.getModality());
            }
            Path completed = generated.getCompletedFile().toAbsolutePath().normalize();
            Path realWork = workDir.toRealPath(LinkOption.NOFOLLOW_LINKS);
            Path realCompleted = completed.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!realCompleted.startsWith(realWork) || !Files.isRegularFile(realCompleted, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Generated media file escaped work directory");
            }

            Path content = runDir.resolve(CONTENT_FILE);
            moveAtomically(realCompleted, content);
            DigestResult digest = sha256(content);

            MediaGenerationManifest manifest = new MediaGenerationManifest(
                    request.getRunId(),
                    request.getRunId().toString(),
                    generated.getModality().id(),
                    generated.getMediaType(),
                    digest.sha256(),
                    digest.byteLength(),
                    generated.getConfidence(),
                    generated.getModelId(),
                    generated.getModelVersion(),
                    generated.getConfigurationVersion(),
                    generated.getMetadata());

            Path tempManifest = Files.createTempFile(runDir, ".manifest-", ".tmp");
            try {
                objectMapper.writeValue(tempManifest.toFile(), manifest);
                moveAtomically(tempManifest, manifestPath);
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(tempManifest);
                throw e;
            }
            return manifest;
        } finally {
            deleteDirectoryQuietly(workDir);
        }
    }

    private MediaGenerator resolveActiveGenerator(ModelType modelType) throws Exception {
        ModelEntry active = registryService.getActiveModelByType(modelType)
                .orElseThrow(() -> new ModelUnavailableException(
                        "No active " + modelType.getValue() + " model is registered"));
        String identity = active.getModelId() + ":" + active.getEffectiveVersion() + ":" + active.getPath();
        LoadedGenerator cached = loadedGenerators.get(modelType);
        if (cached != null && cached.identity().equals(identity)) {
            return cached.generator();
        }
        MediaGenerationBackend backend = backends.stream()
                .filter(b -> b.supports(active))
                .findFirst()
                .orElseThrow(() -> new ModelUnavailableException(
                        "No media generation backend supports model " + active.getModelId()));
        Path modelsRoot = registryService.getModelsDir().toAbsolutePath().normalize();
        Path modelDir = modelsRoot.resolve(active.getPath()).normalize();
        if (!modelDir.startsWith(modelsRoot)
                || !Files.isDirectory(modelDir, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(modelDir)) {
            throw new ModelUnavailableException("Active media model directory is missing or invalid: " + active.getModelId());
        }
        Path realRoot = modelsRoot.toRealPath(LinkOption.NOFOLLOW_LINKS);
        Path realDir = modelDir.toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!realDir.startsWith(realRoot)) {
            throw new ModelUnavailableException("Active media model escaped model root: " + active.getModelId());
        }
        MediaGenerator next = backend.load(active, realDir);
        LoadedGenerator previous = loadedGenerators.put(modelType, new LoadedGenerator(identity, next));
        if (previous != null) {
            try { previous.generator().close(); } catch (Exception ignored) { }
        }
        return next;
    }

    private Path runDirectory(UUID runId) {
        Path dir = artifactRoot.resolve(runId.toString()).normalize();
        if (!dir.startsWith(artifactRoot)) {
            throw new IllegalArgumentException("runId escaped artifactRoot");
        }
        return dir;
    }

    private static DigestResult sha256(Path file) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        long total = 0L;
        byte[] buf = new byte[16 * 1024];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
                total += n;
            }
        }
        return new DigestResult(HexFormat.of().formatHex(md.digest()), total);
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) {
        }
    }

    @PreDestroy
    public void shutdown() {
        synchronized (executionLock) {
            for (LoadedGenerator loaded : loadedGenerators.values()) {
                try { loaded.generator().close(); } catch (Exception ignored) { }
            }
            loadedGenerators.clear();
        }
    }

    private record LoadedGenerator(String identity, MediaGenerator generator) { }
    private record DigestResult(String sha256, long byteLength) { }
    public record ArtifactContent(MediaGenerationManifest manifest, Path contentPath) { }

    public static class ModelUnavailableException extends RuntimeException {
        public ModelUnavailableException(String message) { super(message); }
    }

    public static class ArtifactNotFoundException extends RuntimeException {
        public ArtifactNotFoundException(String message) { super(message); }
    }
}
