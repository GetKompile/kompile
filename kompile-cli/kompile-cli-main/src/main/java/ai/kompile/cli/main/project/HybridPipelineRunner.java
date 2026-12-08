/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.project;

import ai.kompile.pipeline.serving.definition.PipelineDefinitionValidator;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Orchestrates multi-stage hybrid pipelines that chain local artifact-backed
 * {@code UNIFIED_PIPELINE} stages (e.g. local OCR/VLM extraction) with remote native
 * {@code CHAT_MODEL} stages (e.g. structured JSON post-processing or translation).
 */
public final class HybridPipelineRunner {

    /** Immutable stage descriptor for hybrid local + remote execution. */
    public record Stage(String name, UnifiedPipelineDefinition definition) {
        public Stage {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("Stage name is required");
            Objects.requireNonNull(definition, "Stage definition is required");
        }

        public boolean isChatStage() {
            return PipelineDefinitionValidator.isChatModel(definition);
        }
    }

    @FunctionalInterface
    public interface LocalStageExecutor {
        Map<String, Object> execute(UnifiedPipelineDefinition definition,
                                    Map<String, Object> input,
                                    Duration timeout) throws Exception;
    }

    @FunctionalInterface
    public interface ChatStageExecutor {
        String execute(Path root,
                       UnifiedPipelineDefinition definition,
                       Map<String, Object> input,
                       Consumer<Map<String, Object>> progress,
                       Consumer<String> chunks,
                       NativeChatModels.CallObserver callObserver) throws Exception;
    }

    private final LocalStageExecutor localExecutor;
    private final ChatStageExecutor chatExecutor;

    public HybridPipelineRunner() {
        this(HybridPipelineRunner::runLocalViaSupervisor, ChatModelPipelineRunner::executeDefinition);
    }

    public HybridPipelineRunner(LocalStageExecutor localExecutor, ChatStageExecutor chatExecutor) {
        this.localExecutor = Objects.requireNonNull(localExecutor, "localExecutor is required");
        this.chatExecutor = Objects.requireNonNull(chatExecutor, "chatExecutor is required");
    }

    /**
     * Executes each stage in order, passing the previous stage's text output forward to the next
     * stage while preserving progress callbacks, streamed chunks, token usage, and performance
     * telemetry.
     */
    public Map<String, Object> execute(
            Path root,
            List<Stage> stages,
            Map<String, Object> initialInput,
            Duration perStageTimeout,
            Consumer<Map<String, Object>> progress,
            Consumer<String> chunkConsumer,
            NativeChatModels.CallObserver callObserver) throws Exception {
        if (stages == null || stages.isEmpty()) {
            throw new IllegalArgumentException("HybridPipelineRunner requires at least one stage");
        }
        Duration effectiveTimeout = perStageTimeout == null || perStageTimeout.isZero() || perStageTimeout.isNegative()
                ? Duration.ofMinutes(30) : perStageTimeout;
        Path normalizedRoot = root.toAbsolutePath().normalize();

        Map<String, Object> currentInput = new LinkedHashMap<>(initialInput == null ? Map.of() : initialInput);
        List<Map<String, Object>> stageSummaries = new ArrayList<>(stages.size());
        Map<String, Object> finalOutput = Map.of();

        for (int i = 0; i < stages.size(); i++) {
            Stage stage = stages.get(i);
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Hybrid pipeline cancelled before stage " + stage.name());
            }
            var validation = PipelineDefinitionValidator.validate(stage.definition());
            if (!validation.valid()) {
                throw new IllegalArgumentException("Invalid hybrid stage '" + stage.name() + "': "
                        + String.join("; ", validation.errors()));
            }
            if (progress != null) {
                progress.accept(Map.of(
                        "phase", stage.isChatStage() ? "HYBRID_CHAT_STAGE" : "HYBRID_LOCAL_STAGE",
                        "stage", stage.name(),
                        "stageIndex", i,
                        "stageCount", stages.size(),
                        "progressPercent", Math.round((i * 100.0f) / stages.size())));
            }

            if (stage.isChatStage()) {
                String text = chatExecutor.execute(
                        normalizedRoot, stage.definition(), Map.copyOf(currentInput),
                        event -> {
                            if (progress != null) {
                                Map<String, Object> tagged = new LinkedHashMap<>(event);
                                tagged.put("stage", stage.name());
                                progress.accept(Map.copyOf(tagged));
                            }
                        },
                        chunkConsumer,
                        callObserver);
                if (text == null || text.isBlank()) {
                    throw new IOException("Hybrid chat stage '" + stage.name() + "' returned empty output");
                }
                finalOutput = Map.of("text", text, "execution", "CHAT_MODEL", "stage", stage.name());
                stageSummaries.add(Map.of(
                        "stage", stage.name(),
                        "execution", "CHAT_MODEL",
                        "outputChars", text.length()));
                currentInput = nextTextInput(currentInput, text);
            } else {
                Map<String, Object> localResult = localExecutor.execute(
                        stage.definition(), Map.copyOf(currentInput), effectiveTimeout);
                String extractedText = extractStageText(localResult);
                finalOutput = localResult == null ? Map.of() : Map.copyOf(localResult);
                stageSummaries.add(Map.of(
                        "stage", stage.name(),
                        "execution", "UNIFIED_PIPELINE",
                        "outputChars", extractedText == null ? 0 : extractedText.length()));
                if (extractedText != null && !extractedText.isBlank()) {
                    currentInput = nextTextInput(currentInput, extractedText);
                }
            }
        }

        Map<String, Object> envelope = new LinkedHashMap<>(finalOutput);
        envelope.put("execution", "HYBRID");
        envelope.put("stages", List.copyOf(stageSummaries));
        return Map.copyOf(envelope);
    }

    private static Map<String, Object> nextTextInput(Map<String, Object> previous, String text) {
        Map<String, Object> next = new LinkedHashMap<>();
        next.put("text", text);
        // Preserve per-run routing/cache controls across stages while replacing the payload.
        for (String key : List.of("promptCacheKey", "promptCacheRetention", "credentialName")) {
            if (previous.containsKey(key)) next.put(key, previous.get(key));
        }
        return next;
    }

    private static String extractStageText(Map<String, Object> result) {
        if (result == null || result.isEmpty()) return null;
        for (String key : List.of("text", "markdown", "output", "content")) {
            Object val = result.get(key);
            if (val instanceof String s && !s.isBlank()) return s;
        }
        return null;
    }

    private static Map<String, Object> runLocalViaSupervisor(
            UnifiedPipelineDefinition definition, Map<String, Object> input, Duration timeout) throws Exception {
        try (PipelineRuntimeSupervisor.Lease lease = PipelineRuntimeSupervisor.acquire(definition, timeout)) {
            PipelineRuntimeSupervisor.RunningExecution execution = lease.start(input);
            return execution.await(timeout);
        }
    }
}
