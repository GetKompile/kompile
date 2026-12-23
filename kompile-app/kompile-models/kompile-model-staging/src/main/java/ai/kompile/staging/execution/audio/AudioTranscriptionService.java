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

import ai.kompile.modelmanager.registry.ModelEntry;
import ai.kompile.modelmanager.registry.ModelType;
import ai.kompile.modelmanager.registry.RegistryService;
import jakarta.annotation.PreDestroy;
import org.eclipse.deeplearning4j.audio.transcription.SpeechTranscriberLoader;
import org.eclipse.deeplearning4j.audio.transcription.StreamingSpeechTranscriber;
import org.eclipse.deeplearning4j.audio.transcription.TranscriptionRequest;
import org.eclipse.deeplearning4j.audio.transcription.TranscriptionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Owns Speech-to-Text (STT) model selection, warm caching, idle unloading, and
 * thread-safe transcription across all {@code samediff-audio} backends
 * (Whisper ONNX/GGML, NVIDIA Parakeet TDT/RNN-T, Conformer/Wav2Vec2/HuBERT CTC,
 * Moonshine, and ZONOS3-Small).
 */
@Service
public class AudioTranscriptionService {

    private static final Logger LOG = LoggerFactory.getLogger(AudioTranscriptionService.class);

    public record TranscribeCommand(
            Path audioFile,
            String modelId,
            String language,
            String task,
            boolean timestamps,
            String prompt,
            int beamSize
    ) { }

    public record TranscribeResponse(
            String text,
            String language,
            double durationSeconds,
            String modelId,
            String architecture,
            List<SegmentDto> segments
    ) { }

    public record SegmentDto(double start, double end, String text) { }

    public static final class ModelUnavailableException extends RuntimeException {
        public ModelUnavailableException(String message) {
            super(message);
        }
    }

    private record LoadedTranscriber(String cacheKey, String modelId, String architecture,
                                     StreamingSpeechTranscriber transcriber) { }

    private final RegistryService registryService;
    private final Path modelsRoot;
    private final long idleUnloadMillis;
    private final Object executionLock = new Object();
    private final ScheduledExecutorService idleUnloadScheduler;
    private ScheduledFuture<?> pendingIdleUnload;
    private volatile LoadedTranscriber loaded;

    @Autowired
    public AudioTranscriptionService(
            RegistryService registryService,
            @Value("${kompile.staging.models-dir:#{systemProperties['user.home'] + '/.kompile/models'}}")
            String modelsRoot,
            @Value("${kompile.staging.audio.idle-unload-seconds:300}")
            long idleUnloadSeconds) {
        this(registryService, Path.of(modelsRoot), Math.max(0L, idleUnloadSeconds) * 1_000L);
    }

    AudioTranscriptionService(RegistryService registryService, Path modelsRoot, long idleUnloadMillis) {
        this.registryService = registryService;
        this.modelsRoot = Objects.requireNonNull(modelsRoot, "modelsRoot").toAbsolutePath().normalize();
        this.idleUnloadMillis = Math.max(0L, idleUnloadMillis);
        this.idleUnloadScheduler = this.idleUnloadMillis > 0L
                ? Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "audio-transcription-idle-unload");
                    t.setDaemon(true);
                    return t;
                })
                : null;
    }

    public TranscribeResponse transcribe(TranscribeCommand command) throws Exception {
        Objects.requireNonNull(command, "command");
        if (command.audioFile() == null || !Files.isRegularFile(command.audioFile())) {
            throw new IllegalArgumentException("Audio file does not exist: " + command.audioFile());
        }

        synchronized (executionLock) {
            cancelScheduledIdleUnload();
            LoadedTranscriber active = resolveAndLoad(command.modelId());
            try {
                TranscriptionRequest req = TranscriptionRequest.builder()
                        .audioFile(command.audioFile())
                        .language(command.language() != null && !command.language().isBlank() ? command.language().trim() : null)
                        .task(command.task() != null && !command.task().isBlank() ? command.task().trim() : "transcribe")
                        .timestamps(command.timestamps())
                        .prompt(command.prompt())
                        .beamSize(Math.max(1, command.beamSize()))
                        .build();

                TranscriptionResult result = active.transcriber().transcribe(req);
                List<SegmentDto> segs = result.getSegments() == null
                        ? List.of()
                        : result.getSegments().stream()
                                .map(s -> new SegmentDto(s.getStartSeconds(), s.getEndSeconds(), s.getText()))
                                .toList();
                return new TranscribeResponse(
                        result.getText() == null ? "" : result.getText(),
                        result.getLanguage(),
                        result.getDurationSeconds(),
                        active.modelId(),
                        active.architecture(),
                        segs);
            } finally {
                scheduleIdleUnload();
            }
        }
    }

    public boolean unloadActiveModel() {
        synchronized (executionLock) {
            cancelScheduledIdleUnload();
            return closeLoaded();
        }
    }

    public boolean isModelLoaded() {
        return loaded != null;
    }

    @PreDestroy
    public void shutdown() {
        synchronized (executionLock) {
            cancelScheduledIdleUnload();
            closeLoaded();
            if (idleUnloadScheduler != null) {
                idleUnloadScheduler.shutdownNow();
            }
        }
    }

    private LoadedTranscriber resolveAndLoad(String requestedModelId) throws IOException {
        ResolvedTarget target = resolveModelPath(requestedModelId);
        String cacheKey = target.path().toAbsolutePath().normalize().toString();
        LoadedTranscriber current = this.loaded;
        if (current != null && current.cacheKey().equals(cacheKey)) {
            return current;
        }
        closeLoaded();
        String arch = SpeechTranscriberLoader.detectArchitecture(target.path());
        LOG.info("Loading STT model {} (architecture={}) from {}", target.modelId(), arch, target.path());
        StreamingSpeechTranscriber transcriber = SpeechTranscriberLoader.load(target.path());
        LoadedTranscriber next = new LoadedTranscriber(cacheKey, target.modelId(), arch, transcriber);
        this.loaded = next;
        return next;
    }

    private record ResolvedTarget(String modelId, Path path) { }

    private ResolvedTarget resolveModelPath(String requestedModelId) {
        // 1. Check active/registered AUDIO_TRANSCRIPTION model in RegistryService
        if (registryService != null) {
            try {
                List<ModelEntry> registered = registryService.getModelsByType(ModelType.AUDIO_TRANSCRIPTION);
                if (registered != null && !registered.isEmpty()) {
                    ModelEntry chosen = null;
                    if (requestedModelId != null && !requestedModelId.isBlank()) {
                        for (ModelEntry e : registered) {
                            if (requestedModelId.equalsIgnoreCase(e.getModelId())) {
                                chosen = e;
                                break;
                            }
                        }
                    }
                    if (chosen == null) {
                        chosen = registered.stream().filter(ModelEntry::isActive).findFirst().orElse(registered.get(0));
                    }
                    if (chosen != null) {
                        Path dir = resolveContainedModelDir(chosen);
                        if (dir != null && Files.exists(dir)) {
                            return new ResolvedTarget(chosen.getModelId(), dir);
                        }
                    }
                }
            } catch (Exception e) {
                LOG.debug("Registry lookup for AUDIO_TRANSCRIPTION failed: {}", e.getMessage());
            }
        }

        // 2. Look inside ~/.kompile/models/audio-transcription/<requestedModelId> or pipelines/<requestedModelId>
        if (requestedModelId != null && !requestedModelId.isBlank()) {
            String safeId = requestedModelId.trim().replace('/', '_');
            if (!safeId.contains("..")) {
                List<Path> candidates = List.of(
                        modelsRoot.resolve("audio-transcription").resolve(safeId),
                        modelsRoot.resolve("stt").resolve(safeId),
                        modelsRoot.resolve("pipelines").resolve(safeId),
                        modelsRoot.resolve("audio").resolve(safeId)
                );
                for (Path c : candidates) {
                    Path norm = c.toAbsolutePath().normalize();
                    if (norm.startsWith(modelsRoot) && Files.exists(norm)) {
                        return new ResolvedTarget(requestedModelId.trim(), norm);
                    }
                }
            }
        }

        // 3. Fall back to first available model directory under ~/.kompile/models/audio-transcription/
        Path defaultDir = modelsRoot.resolve("audio-transcription");
        if (Files.isDirectory(defaultDir)) {
            try (var stream = Files.list(defaultDir)) {
                Path first = stream.filter(p -> !SpeechTranscriberLoader.detectArchitecture(p).equals("unknown"))
                        .findFirst()
                        .orElse(null);
                if (first != null) {
                    return new ResolvedTarget(first.getFileName().toString(), first);
                }
            } catch (IOException ignored) {
                // Fall through to unavailable
            }
        }

        throw new ModelUnavailableException(
                "No speech-to-text model is active or installed"
                        + (requestedModelId != null && !requestedModelId.isBlank() ? " for model '" + requestedModelId + "'" : "")
                        + ". Install a Whisper, Parakeet TDT, Conformer CTC, Moonshine, or ZONOS3 model under "
                        + modelsRoot.resolve("audio-transcription"));
    }

    private Path resolveContainedModelDir(ModelEntry entry) {
        Path root = (registryService != null && registryService.getModelsDir() != null)
                ? registryService.getModelsDir().toAbsolutePath().normalize()
                : modelsRoot;
        if (entry.getPath() != null && !entry.getPath().isBlank()) {
            Path p = root.resolve(entry.getPath()).toAbsolutePath().normalize();
            if (p.startsWith(root)) {
                return p;
            }
        }
        if (entry.getModelId() != null && !entry.getModelId().isBlank()) {
            Path p = root.resolve(ModelType.AUDIO_TRANSCRIPTION.getDirectoryName())
                    .resolve(entry.getModelId().replace('/', '_'))
                    .toAbsolutePath().normalize();
            if (p.startsWith(root)) {
                return p;
            }
        }
        return null;
    }

    private boolean closeLoaded() {
        LoadedTranscriber existing = this.loaded;
        this.loaded = null;
        if (existing != null) {
            try {
                existing.transcriber().close();
            } catch (Exception e) {
                LOG.warn("Error closing STT model {}: {}", existing.modelId(), e.getMessage());
            }
            return true;
        }
        return false;
    }

    private void cancelScheduledIdleUnload() {
        if (pendingIdleUnload != null) {
            pendingIdleUnload.cancel(false);
            pendingIdleUnload = null;
        }
    }

    private void scheduleIdleUnload() {
        if (idleUnloadScheduler == null || idleUnloadMillis <= 0L) {
            return;
        }
        cancelScheduledIdleUnload();
        pendingIdleUnload = idleUnloadScheduler.schedule(this::unloadActiveModel, idleUnloadMillis, TimeUnit.MILLISECONDS);
    }
}
