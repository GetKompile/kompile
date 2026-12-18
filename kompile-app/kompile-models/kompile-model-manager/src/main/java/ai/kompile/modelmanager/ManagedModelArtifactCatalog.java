/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.modelmanager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Provider-neutral manifests for models whose source artifacts are managed directly by Kompile.
 * Both folder-local model_runtime and scale-out staging consume these exact component definitions.
 */
public final class ManagedModelArtifactCatalog {

    public record Component(
            String key,
            String remotePath,
            String localFileName,
            String sha256,
            long expectedBytes,
            boolean required) {
    }

    public record Definition(
            String modelId,
            String source,
            String repository,
            String revision,
            String format,
            String modelType,
            String role,
            String primaryComponentKey,
            String tokenizerComponentKey,
            List<Component> components,
            Map<String, String> metadata) {
        public Definition {
            components = List.copyOf(components);
            metadata = Map.copyOf(metadata);
        }

        public Optional<Component> component(String key) {
            return components.stream().filter(component -> component.key().equals(key)).findFirst();
        }
    }

    private static final Map<String, Definition> DEFINITIONS = definitions();

    private ManagedModelArtifactCatalog() {
    }

    public static Optional<Definition> find(String modelId) {
        return Optional.ofNullable(modelId == null ? null : DEFINITIONS.get(modelId));
    }

    public static Map<String, Definition> all() {
        return DEFINITIONS;
    }

    private static Map<String, Definition> definitions() {
        Map<String, Definition> definitions = new LinkedHashMap<>();
        definitions.put("multilingual-e5-small", new Definition(
                "multilingual-e5-small",
                "HUGGINGFACE",
                "intfloat/multilingual-e5-small",
                "614241f622f53c4eeff9890bdc4f31cfecc418b3",
                "ONNX",
                "dense_encoder",
                "ENCODER",
                "model",
                "tokenizer",
                List.of(
                        new Component(
                                "model", "onnx/model.onnx", "model.onnx",
                                "ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665",
                                470_268_510L, true),
                        new Component(
                                "tokenizer", "onnx/tokenizer.json", "tokenizer.json",
                                "0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39",
                                17_082_730L, true),
                        new Component(
                                "tokenizer_config", "onnx/tokenizer_config.json",
                                "tokenizer_config.json",
                                "a1d6bc8734a6f635dc158508bef000f8e2e5a759c7d92f984b2c86e5ff53425b",
                                443L, true),
                        new Component(
                                "pooling_config", "1_Pooling/config.json",
                                "pooling_config.json",
                                "987f7a67a38fa564c849bb5d277c52ab9088a84368fc0be31a354125aebb12a0",
                                200L, true)),
                Map.ofEntries(
                        Map.entry("embedding_dim", "384"),
                        Map.entry("max_sequence_length", "512"),
                        Map.entry("encoder_type", "GENERIC_DENSE"),
                        Map.entry("pooling_strategy", "MEAN"),
                        Map.entry("normalize_output", "true"),
                        Map.entry("input_prefix", "query: "),
                        Map.entry("supported_languages", "multilingual"),
                        Map.entry("license", "MIT"))));

        // Baked-in real-time TTS models (Kokoro-82M v1.0 & Piper VITS) — 100% SameDiff-native
        List<Component> kokoroVoices = List.of(
                new Component("config", "config.json", "config.json", "", 0L, false),
                new Component("tokenizer", "tokenizer.json", "tokenizer.json", "", 0L, false),
                new Component("voice_af_heart", "voices/af_heart.bin", "voices/af_heart.bin", "", 0L, true),
                new Component("voice_af_bella", "voices/af_bella.bin", "voices/af_bella.bin", "", 0L, false),
                new Component("voice_am_adam", "voices/am_adam.bin", "voices/am_adam.bin", "", 0L, false),
                new Component("voice_am_michael", "voices/am_michael.bin", "voices/am_michael.bin", "", 0L, false),
                new Component("voice_bf_emma", "voices/bf_emma.bin", "voices/bf_emma.bin", "", 0L, false),
                new Component("voice_bm_george", "voices/bm_george.bin", "voices/bm_george.bin", "", 0L, false));

        definitions.put("kokoro-82m-v1.0-int8", kokoroDefinition(
                "kokoro-82m-v1.0-int8", "onnx/model_quantized.onnx", "model_quantized.onnx",
                "int8", "kokoro-82m-v1.0-int8.sd", kokoroVoices));
        definitions.put("kokoro-82m-v1.0-fp32", kokoroDefinition(
                "kokoro-82m-v1.0-fp32", "onnx/model.onnx", "model.onnx",
                "fp32", "kokoro-82m-v1.0-fp32.sd", kokoroVoices));
        definitions.put("kokoro-82m-v1.0-fp16", kokoroDefinition(
                "kokoro-82m-v1.0-fp16", "onnx/model_fp16.onnx", "model_fp16.onnx",
                "fp16", "kokoro-82m-v1.0-fp16.sd", kokoroVoices));

        definitions.put("piper-en-us-lessac-medium", piperDefinition(
                "piper-en-us-lessac-medium",
                "en/en_US/lessac/medium/en_US-lessac-medium.onnx",
                "en_US-lessac-medium.onnx",
                "en-us", "medium", 22_050, false));
        definitions.put("piper-en-us-amy-low", piperDefinition(
                "piper-en-us-amy-low",
                "en/en_US/amy/low/en_US-amy-low.onnx",
                "en_US-amy-low.onnx",
                "en-us", "low", 16_000, false));
        definitions.put("piper-en-us-libritts-r-medium", piperDefinition(
                "piper-en-us-libritts-r-medium",
                "en/en_US/libritts_r/medium/en_US-libritts_r-medium.onnx",
                "en_US-libritts_r-medium.onnx",
                "en-us", "medium", 22_050, true));

        return Map.copyOf(definitions);
    }

    private static Definition kokoroDefinition(String modelId,
                                               String remoteOnnxPath,
                                               String localOnnxName,
                                               String quantization,
                                               String graphCacheFile,
                                               List<Component> sharedComponents) {
        List<Component> components = new ArrayList<>();
        components.add(new Component("model", remoteOnnxPath, localOnnxName, "", 0L, true));
        components.addAll(sharedComponents);
        return new Definition(
                modelId,
                "HUGGINGFACE",
                "onnx-community/Kokoro-82M-v1.0-ONNX",
                "main",
                "ONNX",
                "audio_synthesis",
                "AUDIO_SYNTHESIS",
                "model",
                "tokenizer",
                components,
                Map.ofEntries(
                        Map.entry("audio_backend", "kokoro_tts"),
                        Map.entry("quantization", quantization),
                        Map.entry("sample_rate_hz", "24000"),
                        Map.entry("default_voice", "af_heart"),
                        Map.entry("voices_dir", "voices"),
                        Map.entry("phonemizer", "espeak_ng_ipa"),
                        Map.entry("graph_cache_file", graphCacheFile),
                        Map.entry("max_phonemes_per_chunk", "510"),
                        Map.entry("supports_streaming", "true"),
                        Map.entry("supports_voice_blending", "true"),
                        Map.entry("supports_pretokenized_ids", "true"),
                        Map.entry("supports_pronunciation_replacements", "true"),
                        Map.entry("license", "Apache-2.0")));
    }

    private static Definition piperDefinition(String modelId,
                                              String remoteOnnxPath,
                                              String localOnnxName,
                                              String language,
                                              String quality,
                                              int sampleRateHz,
                                              boolean multiSpeaker) {
        String configName = localOnnxName + ".json";
        return new Definition(
                modelId,
                "HUGGINGFACE",
                "rhasspy/piper-voices",
                "main",
                "ONNX",
                "audio_synthesis",
                "AUDIO_SYNTHESIS",
                "model",
                "config",
                List.of(
                        new Component("model", remoteOnnxPath, localOnnxName, "", 0L, true),
                        new Component("config", remoteOnnxPath + ".json", configName, "", 0L, true)),
                Map.ofEntries(
                        Map.entry("audio_backend", "piper_tts"),
                        Map.entry("language", language),
                        Map.entry("quality", quality),
                        Map.entry("sample_rate_hz", Integer.toString(sampleRateHz)),
                        Map.entry("config_file", configName),
                        Map.entry("phonemizer", "espeak_ng_ipa"),
                        Map.entry("graph_cache_file", modelId + ".sd"),
                        Map.entry("multi_speaker", Boolean.toString(multiSpeaker)),
                        Map.entry("supports_streaming", "true"),
                        Map.entry("supports_pretokenized_ids", "true"),
                        Map.entry("supports_pronunciation_replacements", "true"),
                        Map.entry("license", "MIT")));
    }
}
