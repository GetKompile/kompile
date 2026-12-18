/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.pipelines.steps.samediff.media;

import ai.kompile.pipelines.framework.api.PipelineStepRunner;
import ai.kompile.pipelines.framework.api.PipelineStepRunnerFactory;
import ai.kompile.pipelines.framework.api.configschema.ParameterSchema;
import ai.kompile.pipelines.framework.api.configschema.StepSchema;
import ai.kompile.pipelines.framework.api.configschema.StepSchemaProvider;
import ai.kompile.pipelines.framework.api.data.ValueType;

import java.util.List;
import java.util.Optional;

public class AudioGenerationStepRunnerFactory implements PipelineStepRunnerFactory, StepSchemaProvider {

    public static final String STEP_TYPE_NAME = "AUDIO_GENERATION";

    @Override
    public PipelineStepRunner create() {
        return new AudioGenerationStepRunner();
    }

    @Override
    public String stepTypeName() {
        return STEP_TYPE_NAME;
    }

    @Override
    public String getRunnerType() {
        return STEP_TYPE_NAME;
    }

    @Override
    public StepSchema getSchema() {
        return StepSchema.builder()
                .name(STEP_TYPE_NAME)
                .description("Generates WAV or real-time streaming PCM16LE audio/speech via Piper VITS, Kokoro-82M TTS, or SameDiff waveform models.")
                .parameters(List.of(
                        ParameterSchema.builder().name("modelPath").type(ValueType.STRING).description("Path to SameDiff/ONNX audio model file or directory.").required(true).build(),
                        ParameterSchema.builder().name("backend").type(ValueType.STRING).description("Audio backend: auto, piper_tts, kokoro_tts, or samediff_waveform.").defaultValue("auto").required(false).build(),
                        ParameterSchema.builder().name("configPath").type(ValueType.STRING).description("Path to Piper companion .onnx.json voice configuration file.").required(false).build(),
                        ParameterSchema.builder().name("voicesPath").type(ValueType.STRING).description("Path to Kokoro voice pack (.bin, .npz, or directory of .bin/.npy voice files).").required(false).build(),
                        ParameterSchema.builder().name("graphCachePath").type(ValueType.STRING).description("Optional path to cache the imported SameDiff .sd graph for instant warm restarts.").required(false).build(),
                        ParameterSchema.builder().name("phonemizer").type(ValueType.STRING).description("Phonemizer mode: passthrough, espeak_ng, or espeak_ng_ipa.").defaultValue("passthrough").required(false).build(),
                        ParameterSchema.builder().name("espeakExecutable").type(ValueType.STRING).description("Optional path to espeak-ng binary when phonemizer is espeak_ng or espeak_ng_ipa.").required(false).build(),
                        ParameterSchema.builder().name("pronunciationReplacements").type(ValueType.OBJECT).description("Optional map of term -> spoken text or Piper IPA override ('[[IPA]]' or '/IPA/').").required(false).build(),
                        ParameterSchema.builder().name("pronunciationDictionaryPath").type(ValueType.STRING).description("Optional JSON or TSV pronunciation dictionary file path.").required(false).build(),
                        ParameterSchema.builder().name("pronunciationCaseSensitive").type(ValueType.BOOLEAN).description("Whether pronunciation replacement term matching is case-sensitive (default false).").defaultValue(false).required(false).build(),
                        ParameterSchema.builder().name("pronunciationMode").type(ValueType.STRING).description("How replacement values are interpreted: auto (default), ipa, or text.").defaultValue("auto").required(false).build(),
                        ParameterSchema.builder().name("phonemeMapOverrides").type(ValueType.OBJECT).description("Optional Piper .onnx.json phoneme_map symbol-to-symbol overrides (symbol -> list of target IPA symbols).").required(false).build(),
                        ParameterSchema.builder().name("outputMode").type(ValueType.STRING).description("Output mode: wav (durable file), pcm (in-memory pcm_s16le), or stream_pcm (real-time chunk streaming).").defaultValue("wav").required(false).build(),
                        ParameterSchema.builder().name("tokenizerType").type(ValueType.STRING).description("Tokenizer type for samediff_waveform: utf8_bytes or hugging_face.").defaultValue("utf8_bytes").required(false).build(),
                        ParameterSchema.builder().name("tokenizerPath").type(ValueType.STRING).description("Optional HuggingFace or Kokoro vocab tokenizer.json path.").required(false).build(),
                        ParameterSchema.builder().name("voice").type(ValueType.STRING).description("Default voice name, Kokoro weighted blend (e.g. 'af_heart*0.6+af_bella*0.4'), or Piper speaker name/ID.").defaultValue("default").required(false).build(),
                        ParameterSchema.builder().name("language").type(ValueType.STRING).description("Default BCP-47 language code (e.g. en-us).").defaultValue("en-us").required(false).build(),
                        ParameterSchema.builder().name("speed").type(ValueType.DOUBLE).description("Default speech speed multiplier (Kokoro 0.5-2.0; Piper divides lengthScale).").defaultValue(1.0).required(false).build(),
                        ParameterSchema.builder().name("lengthScale").type(ValueType.DOUBLE).description("Default Piper VITS length_scale duration multiplier (overrides speed when set).").required(false).build(),
                        ParameterSchema.builder().name("noiseScale").type(ValueType.DOUBLE).description("Default Piper VITS noise_scale expressiveness parameter.").required(false).build(),
                        ParameterSchema.builder().name("noiseW").type(ValueType.DOUBLE).description("Default Piper VITS noise_w phoneme duration width noise.").required(false).build(),
                        ParameterSchema.builder().name("sampleRateHz").type(ValueType.INT64).description("Native sample rate in Hz for Kokoro/waveform models (Piper reads sample rate from .onnx.json).").defaultValue(24000).required(false).build(),
                        ParameterSchema.builder().name("targetSampleRateHz").type(ValueType.INT64).description("Optional target output sample rate in Hz for high-quality sinc resampling.").required(false).build(),
                        ParameterSchema.builder().name("maxPhonemesPerChunk").type(ValueType.INT64).description("Maximum phonemes per real-time synthesis chunk (Kokoro <= 510).").required(false).build(),
                        ParameterSchema.builder().name("interChunkPauseSeconds").type(ValueType.DOUBLE).description("Silence duration in seconds inserted between synthesized chunks (0.0 for minimal latency).").required(false).build(),
                        ParameterSchema.builder().name("maxOutputSamples").type(ValueType.INT64).description("Upper bound on synthesized samples per request.").required(false).build(),
                        ParameterSchema.builder().name("outputDir").type(ValueType.STRING).description("Directory for materialized WAV files when outputMode=wav.").required(false).build()
                ))
                .inputs(List.of(
                        ParameterSchema.builder().name("text").type(ValueType.STRING).description("Text (or IPA phonemes when is_phonemes=true) to synthesize (or 'prompt'). Optional when token_ids or chunks are supplied.").required(false).build(),
                        ParameterSchema.builder().name("token_ids").type(ValueType.LIST).description("Optional pre-tokenized int64[] Piper/Kokoro phoneme token IDs for pure tensor inference without espeak-ng (aliases: tokenIds, phoneme_ids).").required(false).build(),
                        ParameterSchema.builder().name("chunks").type(ValueType.LIST).description("Optional array of pre-split paragraph chunks ({chunkId, paragraphIndex, text or token_ids, voice, speed}) producing a cumulative timing_manifest.").required(false).build(),
                        ParameterSchema.builder().name("voice").type(ValueType.STRING).description("Optional per-request voice name, Kokoro blend expression, or Piper speaker name/ID (aliases: speaker, speaker_id, sid).").required(false).build(),
                        ParameterSchema.builder().name("language").type(ValueType.STRING).description("Optional per-request language override.").required(false).build(),
                        ParameterSchema.builder().name("speed").type(ValueType.DOUBLE).description("Optional per-request speech speed override.").required(false).build(),
                        ParameterSchema.builder().name("is_phonemes").type(ValueType.BOOLEAN).description("When true, bypass phonemizer and treat text as pre-phonemized IPA.").required(false).build(),
                        ParameterSchema.builder().name("pronunciation_replacements").type(ValueType.OBJECT).description("Optional per-request pronunciation replacements map (term -> spoken text or [[IPA]] / /IPA/).").required(false).build(),
                        ParameterSchema.builder().name("length_scale").type(ValueType.DOUBLE).description("Optional per-request Piper length_scale override.").required(false).build(),
                        ParameterSchema.builder().name("noise_scale").type(ValueType.DOUBLE).description("Optional per-request Piper noise_scale override.").required(false).build(),
                        ParameterSchema.builder().name("noise_w").type(ValueType.DOUBLE).description("Optional per-request Piper noise_w override.").required(false).build(),
                        ParameterSchema.builder().name("target_sample_rate_hz").type(ValueType.INT64).description("Optional per-request output sample rate for resampling.").required(false).build(),
                        ParameterSchema.builder().name("output_mode").type(ValueType.STRING).description("Optional per-request output mode override (wav, pcm, stream_pcm).").required(false).build(),
                        ParameterSchema.builder().name("stream").type(ValueType.BOOLEAN).description("When true, stream pcm_s16le chunks incrementally over PipelineStreamListener.").required(false).build(),
                        ParameterSchema.builder().name("action").type(ValueType.STRING).description("Optional 'describe' action to return loaded model capabilities without synthesizing audio.").required(false).build()
                ))
                .outputs(List.of(
                        ParameterSchema.builder().name("audio_path").type(ValueType.STRING).description("Absolute path to the generated WAV file (when outputMode=wav).").required(false).build(),
                        ParameterSchema.builder().name("pcm_base64").type(ValueType.STRING).description("Base64-encoded PCM16LE bytes (when outputMode=pcm without a stream listener).").required(false).build(),
                        ParameterSchema.builder().name("streamed").type(ValueType.BOOLEAN).description("True when audio chunks were emitted incrementally via PipelineStreamListener.").required(false).build(),
                        ParameterSchema.builder().name("cancelled").type(ValueType.BOOLEAN).description("True if synthesis stopped early due to cooperative cancellation.").required(false).build(),
                        ParameterSchema.builder().name("media_type").type(ValueType.STRING).description("MIME type (audio/wav or audio/pcm).").required(true).build(),
                        ParameterSchema.builder().name("sample_format").type(ValueType.STRING).description("Sample format (pcm_s16le for PCM/streaming).").required(false).build(),
                        ParameterSchema.builder().name("sample_rate_hz").type(ValueType.INT64).description("Audio sample rate in Hz.").required(false).build(),
                        ParameterSchema.builder().name("output_samples").type(ValueType.INT64).description("Total synthesized audio samples.").required(false).build(),
                        ParameterSchema.builder().name("chunk_count").type(ValueType.INT64).description("Number of streamed audio chunks emitted.").required(false).build(),
                        ParameterSchema.builder().name("duration_seconds").type(ValueType.DOUBLE).description("Audio duration in seconds.").required(false).build(),
                        ParameterSchema.builder().name("backend").type(ValueType.STRING).description("Resolved audio backend (piper_tts, kokoro_tts, samediff_waveform).").required(false).build(),
                        ParameterSchema.builder().name("voice").type(ValueType.STRING).description("Resolved voice/speaker used for synthesis.").required(false).build()
                ))
                .build();
    }

    @Override
    public Optional<StepSchema> getSchema(String runnerClassName) {
        if (AudioGenerationStepRunner.class.getName().equals(runnerClassName)) {
            return Optional.of(getSchema());
        }
        return Optional.empty();
    }
}
