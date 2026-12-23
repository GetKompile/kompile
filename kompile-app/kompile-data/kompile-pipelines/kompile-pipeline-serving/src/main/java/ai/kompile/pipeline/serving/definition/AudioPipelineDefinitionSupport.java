/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.pipeline.serving.definition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Validation and canonical definition helpers for real-time audio generation pipelines backed
 * by Piper VITS ({@code piper_tts}), Kokoro-82M ({@code kokoro_tts}), and SameDiff waveform
 * models ({@code samediff_waveform}).
 */
public final class AudioPipelineDefinitionSupport {

    public static final String AUDIO_RUNNER_CLASS =
            "ai.kompile.pipelines.steps.samediff.media.AudioGenerationStepRunner";
    public static final String AUDIO_STEP_TYPE = "AUDIO_GENERATION";
    public static final String PRONUNCIATION_RUNNER_CLASS =
            "ai.kompile.pipelines.steps.samediff.media.PronunciationReplacementStepRunner";
    public static final String PRONUNCIATION_STEP_TYPE = "PRONUNCIATION_REPLACEMENT";

    public static final double KOKORO_MIN_SPEED = 0.5d;
    public static final double KOKORO_MAX_SPEED = 2.0d;
    public static final int KOKORO_MAX_PHONEMES_PER_CHUNK = 510;
    public static final int KOKORO_DEFAULT_SAMPLE_RATE_HZ = 24_000;
    public static final int ZONOS3_DEFAULT_SAMPLE_RATE_HZ = 44_100;

    private static final Set<String> SUPPORTED_BACKENDS = Set.of(
            "auto", "piper_tts", "piper", "kokoro_tts", "kokoro", "zonos3_tts", "zonos3", "samediff_waveform");
    private static final Set<String> SUPPORTED_PHONEMIZERS = Set.of(
            "passthrough", "espeak_ng", "espeak_ng_ipa", "espeak_ng+ipa");
    private static final Set<String> SUPPORTED_OUTPUT_MODES = Set.of(
            "wav", "pcm", "stream_pcm", "pcm_stream");
    private static final Set<String> SUPPORTED_PRONUNCIATION_MODES = Set.of(
            "auto", "ipa", "phonemes", "text", "spoken");

    private AudioPipelineDefinitionSupport() {
    }

    /**
     * Build a canonical real-time streaming Kokoro-82M TTS pipeline definition.
     */
    public static UnifiedPipelineDefinition kokoroStreaming(String pipelineId,
                                                            String modelPath,
                                                            String voicesPath,
                                                            Map<String, Object> extraParams) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("backend", "kokoro_tts");
        params.put("modelPath", modelPath);
        if (voicesPath != null && !voicesPath.isBlank()) {
            params.put("voicesPath", voicesPath);
        }
        params.put("outputMode", "stream_pcm");
        params.put("sampleRateHz", KOKORO_DEFAULT_SAMPLE_RATE_HZ);
        params.put("interChunkPauseSeconds", 0.0d);
        if (extraParams != null) {
            params.putAll(extraParams);
        }
        return buildAudioDefinition(pipelineId, "Kokoro Real-Time Audio Pipeline", params);
    }

    /**
     * Build a canonical real-time streaming Piper VITS TTS pipeline definition.
     */
    public static UnifiedPipelineDefinition piperStreaming(String pipelineId,
                                                           String modelPath,
                                                           String configPath,
                                                           Map<String, Object> extraParams) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("backend", "piper_tts");
        params.put("modelPath", modelPath);
        if (configPath != null && !configPath.isBlank()) {
            params.put("configPath", configPath);
        }
        params.put("outputMode", "stream_pcm");
        params.put("interChunkPauseSeconds", 0.0d);
        if (extraParams != null) {
            params.putAll(extraParams);
        }
        return buildAudioDefinition(pipelineId, "Piper Real-Time Audio Pipeline", params);
    }

    /**
     * Build a canonical real-time streaming ZONOS3-Small TTS pipeline definition (44.1 kHz).
     */
    public static UnifiedPipelineDefinition zonos3Streaming(String pipelineId,
                                                            String modelDir,
                                                            Map<String, Object> extraParams) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("backend", "zonos3_tts");
        params.put("modelPath", modelDir);
        params.put("outputMode", "stream_pcm");
        params.put("sampleRateHz", ZONOS3_DEFAULT_SAMPLE_RATE_HZ);
        params.put("interChunkPauseSeconds", 0.0d);
        if (extraParams != null) {
            params.putAll(extraParams);
        }
        UnifiedPipelineDefinition def = buildAudioDefinition(
                pipelineId, "ZONOS3-Small Real-Time Audio Pipeline", params);
        def.setServing(UnifiedPipelineDefinition.ServingConfig.builder()
                .heapSize("6g")
                .idleUnloadSeconds(300L)
                .build());
        return def;
    }

    /**
     * Build a full two-stage real-time streaming Piper pipeline:
     * {@code PRONUNCIATION_REPLACEMENT -> AUDIO_GENERATION (piper_tts, stream_pcm)}.
     */
    public static UnifiedPipelineDefinition piperWithPronunciationStreaming(
            String pipelineId,
            String modelPath,
            String configPath,
            Map<String, String> pronunciationReplacements,
            Map<String, Object> extraAudioParams) {
        Map<String, Object> pronParams = new LinkedHashMap<>();
        if (pronunciationReplacements != null && !pronunciationReplacements.isEmpty()) {
            pronParams.put("replacements", new LinkedHashMap<>(pronunciationReplacements));
        }
        pronParams.put("replacementMode", "auto");

        Map<String, Object> pronStep = new LinkedHashMap<>();
        pronStep.put("@class", "ai.kompile.pipelines.framework.core.config.GenericStepConfig");
        pronStep.put("runnerClassName", PRONUNCIATION_RUNNER_CLASS);
        pronStep.put("parameters", pronParams);

        Map<String, Object> audioParams = new LinkedHashMap<>();
        audioParams.put("backend", "piper_tts");
        audioParams.put("modelPath", modelPath);
        if (configPath != null && !configPath.isBlank()) {
            audioParams.put("configPath", configPath);
        }
        audioParams.put("phonemizer", "espeak_ng_ipa");
        audioParams.put("outputMode", "stream_pcm");
        audioParams.put("interChunkPauseSeconds", 0.0d);
        if (extraAudioParams != null) {
            audioParams.putAll(extraAudioParams);
        }

        Map<String, Object> audioStep = new LinkedHashMap<>();
        audioStep.put("@class", "ai.kompile.pipelines.framework.core.config.GenericStepConfig");
        audioStep.put("runnerClassName", AUDIO_RUNNER_CLASS);
        audioStep.put("parameters", audioParams);

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("@class", "ai.kompile.pipelines.framework.runtime.pipeline.SequencePipeline");
        spec.put("id", pipelineId);
        spec.put("steps", List.of(pronStep, audioStep));

        return UnifiedPipelineDefinition.builder()
                .pipelineId(pipelineId)
                .displayName("Piper Real-Time Audio Pipeline (With Pronunciation Replacements)")
                .kind(UnifiedPipelineDefinition.PipelineKind.AUDIO_GENERATION)
                .topology(UnifiedPipelineDefinition.ExecutionTopology.SEQUENCE)
                .pipelineSpec(spec)
                .build();
    }

    /**
     * Build a Raspberry Pi 4 / constrained ARM64 interactive Piper real-time streaming pipeline
     * ({@code maxCpuThreads=2}, {@code heapSize="512m"}, {@code idleUnloadSeconds=300}).
     */
    public static UnifiedPipelineDefinition piperInteractivePi4(
            String pipelineId,
            String modelPath,
            String configPath,
            Map<String, String> pronunciationReplacements,
            Map<String, Object> extraAudioParams) {
        UnifiedPipelineDefinition def = (pronunciationReplacements != null && !pronunciationReplacements.isEmpty())
                ? piperWithPronunciationStreaming(pipelineId, modelPath, configPath, pronunciationReplacements, extraAudioParams)
                : piperStreaming(pipelineId, modelPath, configPath, extraAudioParams);
        def.setServing(UnifiedPipelineDefinition.ServingConfig.builder()
                .heapSize("512m")
                .maxCpuThreads(2)
                .idleUnloadSeconds(300L)
                .build());
        return def;
    }

    /**
     * Build a Raspberry Pi 4 / constrained ARM64 background audiobook Kokoro-82M INT8 pipeline
     * ({@code maxCpuThreads=2}, {@code processNice=19}, {@code heapSize="1g"}, {@code idleUnloadSeconds=300}).
     */
    public static UnifiedPipelineDefinition kokoroAudiobookPi4(
            String pipelineId,
            String modelPath,
            String voicesPath,
            Map<String, Object> extraAudioParams) {
        UnifiedPipelineDefinition def = kokoroStreaming(pipelineId, modelPath, voicesPath, extraAudioParams);
        def.setServing(UnifiedPipelineDefinition.ServingConfig.builder()
                .heapSize("1g")
                .maxCpuThreads(2)
                .processNice(19)
                .idleUnloadSeconds(300L)
                .build());
        return def;
    }

    private static UnifiedPipelineDefinition buildAudioDefinition(String pipelineId,
                                                                  String displayName,
                                                                  Map<String, Object> params) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("@class", "ai.kompile.pipelines.framework.core.config.GenericStepConfig");
        step.put("runnerClassName", AUDIO_RUNNER_CLASS);
        step.put("parameters", new LinkedHashMap<>(params));

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("@class", "ai.kompile.pipelines.framework.runtime.pipeline.SequencePipeline");
        spec.put("id", pipelineId);
        spec.put("steps", List.of(step));

        return UnifiedPipelineDefinition.builder()
                .pipelineId(pipelineId)
                .displayName(displayName)
                .kind(UnifiedPipelineDefinition.PipelineKind.AUDIO_GENERATION)
                .topology(UnifiedPipelineDefinition.ExecutionTopology.SEQUENCE)
                .pipelineSpec(spec)
                .build();
    }

    /**
     * Inspect any {@code AUDIO_GENERATION} steps inside {@code definition.pipelineSpec} and
     * validate backend-specific constraints matching Piper and Kokoro library contracts.
     */
    public static void validateAudioSteps(UnifiedPipelineDefinition definition,
                                          List<String> errors,
                                          List<String> warnings) {
        if (definition == null || definition.getPipelineSpec() == null) {
            return;
        }
        Map<String, Object> spec = definition.getPipelineSpec();
        Object stepsObj = spec.get("steps");
        if (stepsObj instanceof List<?> steps) {
            for (int i = 0; i < steps.size(); i++) {
                if (steps.get(i) instanceof Map<?, ?> stepMap) {
                    inspectStep(stepMap, "steps[" + i + "]", errors, warnings);
                }
            }
        }
        Object nodesObj = spec.get("graphNodes");
        if (nodesObj instanceof Map<?, ?> nodes) {
            for (Map.Entry<?, ?> entry : nodes.entrySet()) {
                if (entry.getValue() instanceof Map<?, ?> nodeMap
                        && nodeMap.get("stepConfig") instanceof Map<?, ?> stepMap) {
                    inspectStep(stepMap, "graphNodes." + entry.getKey(), errors, warnings);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void inspectStep(Map<?, ?> stepMap,
                                    String location,
                                    List<String> errors,
                                    List<String> warnings) {
        Object runnerObj = stepMap.get("runnerClassName");
        String runner = runnerObj == null ? "" : String.valueOf(runnerObj).trim();
        boolean isAudioStep = AUDIO_RUNNER_CLASS.equals(runner) || AUDIO_STEP_TYPE.equalsIgnoreCase(runner);
        boolean isPronStep = PRONUNCIATION_RUNNER_CLASS.equals(runner) || PRONUNCIATION_STEP_TYPE.equalsIgnoreCase(runner);
        if (!isAudioStep && !isPronStep) {
            return;
        }
        Object rawParams = stepMap.get("parameters");
        Map<String, Object> params;
        if (rawParams instanceof Map<?, ?> map) {
            Object nestedData = map.get("data");
            params = nestedData instanceof Map<?, ?> nested
                    ? (Map<String, Object>) nested
                    : (Map<String, Object>) map;
        } else {
            params = Map.of();
        }
        if (isAudioStep) {
            validateAudioStepParameters(location, params, errors, warnings);
        } else {
            validatePronunciationStepParameters(location, params, errors);
        }
    }

    public static void validatePronunciationStepParameters(String location,
                                                           Map<String, Object> params,
                                                           List<String> errors) {
        String prefix = "PRONUNCIATION_REPLACEMENT (" + location + ") ";
        String mode = stringParam(params, "replacementMode",
                stringParam(params, "pronunciationMode", "auto")).toLowerCase(Locale.ROOT);
        if (!SUPPORTED_PRONUNCIATION_MODES.contains(mode)) {
            errors.add(prefix + "unsupported replacementMode '" + mode + "'; expected auto, ipa, or text");
        }
        if (params.containsKey("replacements") && params.get("replacements") != null) {
            validateReplacementMap(params.get("replacements"), prefix + "replacements", errors);
        }
        if (params.containsKey("pronunciationReplacements") && params.get("pronunciationReplacements") != null) {
            validateReplacementMap(params.get("pronunciationReplacements"), prefix + "pronunciationReplacements", errors);
        }
    }

    public static void validateAudioStepParameters(String location,
                                                   Map<String, Object> params,
                                                   List<String> errors,
                                                   List<String> warnings) {
        String prefix = "AUDIO_GENERATION (" + location + ") ";
        String backend = stringParam(params, "backend", "auto").toLowerCase(Locale.ROOT);
        if (!SUPPORTED_BACKENDS.contains(backend)) {
            errors.add(prefix + "unsupported backend '" + backend + "'; expected one of " + SUPPORTED_BACKENDS);
        }
        boolean isKokoro = "kokoro_tts".equals(backend) || "kokoro".equals(backend);
        boolean isPiper = "piper_tts".equals(backend) || "piper".equals(backend);

        String phonemizer = stringParam(params, "phonemizer", "passthrough")
                .toLowerCase(Locale.ROOT).replace('-', '_');
        if (!SUPPORTED_PHONEMIZERS.contains(phonemizer)) {
            errors.add(prefix + "unsupported phonemizer '" + phonemizer
                    + "'; expected passthrough, espeak_ng, or espeak_ng_ipa");
        }

        String outputMode = stringParam(params, "outputMode", "wav").toLowerCase(Locale.ROOT);
        if (!SUPPORTED_OUTPUT_MODES.contains(outputMode)) {
            errors.add(prefix + "unsupported outputMode '" + outputMode
                    + "'; expected wav, pcm, or stream_pcm");
        }

        Double speed = parseOptionalDouble(params, "speed", prefix, errors);
        if (speed != null) {
            if (!Double.isFinite(speed) || speed <= 0.0d) {
                errors.add(prefix + "speed must be finite and positive");
            } else if (isKokoro && (speed < KOKORO_MIN_SPEED || speed > KOKORO_MAX_SPEED)) {
                errors.add(prefix + "Kokoro speed must be between "
                        + KOKORO_MIN_SPEED + " and " + KOKORO_MAX_SPEED + ", got " + speed);
            }
        }

        Double lengthScale = parseOptionalDouble(params, "lengthScale", prefix, errors);
        if (lengthScale != null && (!Double.isFinite(lengthScale) || lengthScale <= 0.0d)) {
            errors.add(prefix + "lengthScale must be finite and positive");
        }
        Double noiseScale = parseOptionalDouble(params, "noiseScale", prefix, errors);
        if (noiseScale != null && (!Double.isFinite(noiseScale) || noiseScale < 0.0d)) {
            errors.add(prefix + "noiseScale must be finite and non-negative");
        }
        Double noiseW = parseOptionalDouble(params, "noiseW", prefix, errors);
        if (noiseW != null && (!Double.isFinite(noiseW) || noiseW < 0.0d)) {
            errors.add(prefix + "noiseW must be finite and non-negative");
        }

        Long sampleRateHz = parseOptionalLong(params, "sampleRateHz", prefix, errors);
        if (sampleRateHz != null && sampleRateHz <= 0L) {
            errors.add(prefix + "sampleRateHz must be positive");
        }
        Long targetSampleRateHz = parseOptionalLong(params, "targetSampleRateHz", prefix, errors);
        if (targetSampleRateHz != null && targetSampleRateHz <= 0L) {
            errors.add(prefix + "targetSampleRateHz must be positive");
        }

        Long maxPhonemes = parseOptionalLong(params, "maxPhonemesPerChunk", prefix, errors);
        if (maxPhonemes != null) {
            if (maxPhonemes <= 0L) {
                errors.add(prefix + "maxPhonemesPerChunk must be positive");
            } else if (isKokoro && maxPhonemes > KOKORO_MAX_PHONEMES_PER_CHUNK) {
                errors.add(prefix + "Kokoro maxPhonemesPerChunk must be <= "
                        + KOKORO_MAX_PHONEMES_PER_CHUNK + ", got " + maxPhonemes);
            }
        }

        Double pauseSeconds = parseOptionalDouble(params, "interChunkPauseSeconds", prefix, errors);
        if (pauseSeconds != null && (!Double.isFinite(pauseSeconds) || pauseSeconds < 0.0d)) {
            errors.add(prefix + "interChunkPauseSeconds must be finite and non-negative");
        }

        Long maxOutputSamples = parseOptionalLong(params, "maxOutputSamples", prefix, errors);
        if (maxOutputSamples != null && maxOutputSamples <= 0L) {
            errors.add(prefix + "maxOutputSamples must be positive");
        }

        if (isKokoro && (lengthScale != null || noiseScale != null || noiseW != null)) {
            warnings.add(prefix + "Piper VITS parameters (lengthScale/noiseScale/noiseW) are ignored by kokoro_tts");
        }
        if (isPiper && params.get("voicesPath") != null && !String.valueOf(params.get("voicesPath")).isBlank()) {
            warnings.add(prefix + "Kokoro voicesPath is ignored by piper_tts; speakers come from .onnx.json");
        }
        if (params.containsKey("pronunciationMode") && params.get("pronunciationMode") != null) {
            String pMode = stringParam(params, "pronunciationMode", "auto").toLowerCase(Locale.ROOT);
            if (!SUPPORTED_PRONUNCIATION_MODES.contains(pMode)) {
                errors.add(prefix + "unsupported pronunciationMode '" + pMode + "'; expected auto, ipa, or text");
            }
        }
        if (params.containsKey("pronunciationReplacements") && params.get("pronunciationReplacements") != null) {
            validateReplacementMap(params.get("pronunciationReplacements"), prefix + "pronunciationReplacements", errors);
        }
        if (params.containsKey("phonemeMapOverrides") && params.get("phonemeMapOverrides") != null) {
            Object rawOverrides = params.get("phonemeMapOverrides");
            if (!(rawOverrides instanceof Map<?, ?> overrideMap)) {
                errors.add(prefix + "phonemeMapOverrides must be a map of phoneme symbol -> target symbol list");
            } else {
                for (Map.Entry<?, ?> entry : overrideMap.entrySet()) {
                    if (entry.getKey() == null || String.valueOf(entry.getKey()).isEmpty() || entry.getValue() == null) {
                        errors.add(prefix + "phonemeMapOverrides entries must have non-empty symbol keys and non-null values");
                        break;
                    }
                }
            }
            if (isKokoro) {
                warnings.add(prefix + "Piper phonemeMapOverrides is ignored by kokoro_tts");
            }
        }
    }

    private static void validateReplacementMap(Object raw, String fieldLabel, List<String> errors) {
        if (!(raw instanceof Map<?, ?> map)) {
            errors.add(fieldLabel + " must be a map of term -> replacement");
            return;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() == null || String.valueOf(entry.getKey()).isBlank()
                    || entry.getValue() == null || String.valueOf(entry.getValue()).isBlank()) {
                errors.add(fieldLabel + " entries must map non-empty terms to non-empty replacements");
                return;
            }
        }
    }

    private static String stringParam(Map<String, Object> params, String key, String defaultValue) {
        Object val = params.get(key);
        if (val == null) return defaultValue;
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? defaultValue : s;
    }

    private static Double parseOptionalDouble(Map<String, Object> params,
                                              String key,
                                              String prefix,
                                              List<String> errors) {
        if (!params.containsKey(key) || params.get(key) == null) return null;
        Object val = params.get(key);
        if (val instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(val).trim());
        } catch (NumberFormatException e) {
            errors.add(prefix + key + " must be a valid number");
            return null;
        }
    }

    private static Long parseOptionalLong(Map<String, Object> params,
                                          String key,
                                          String prefix,
                                          List<String> errors) {
        if (!params.containsKey(key) || params.get(key) == null) return null;
        Object val = params.get(key);
        if (val instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(val).trim());
        } catch (NumberFormatException e) {
            errors.add(prefix + key + " must be a valid integer");
            return null;
        }
    }
}
