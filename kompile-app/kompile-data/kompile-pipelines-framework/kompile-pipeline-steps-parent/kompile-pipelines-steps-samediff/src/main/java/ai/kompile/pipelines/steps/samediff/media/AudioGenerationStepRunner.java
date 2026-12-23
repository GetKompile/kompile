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
import ai.kompile.pipelines.framework.api.StepConfig;
import ai.kompile.pipelines.framework.api.context.Context;
import ai.kompile.pipelines.framework.api.context.PipelineCancellationToken;
import ai.kompile.pipelines.framework.api.context.PipelineExecutionProgress;
import ai.kompile.pipelines.framework.api.context.PipelineProgressListener;
import ai.kompile.pipelines.framework.api.context.PipelineStreamChunk;
import ai.kompile.pipelines.framework.api.context.PipelineStreamListener;
import ai.kompile.pipelines.framework.api.data.Data;
import org.eclipse.deeplearning4j.audio.kokoro.KokoroTtsModel;
import org.eclipse.deeplearning4j.audio.piper.PiperTtsModel;
import org.eclipse.deeplearning4j.audio.piper.PiperVoiceConfig;
import org.eclipse.deeplearning4j.audio.synthesis.AudioChunk;
import org.eclipse.deeplearning4j.audio.synthesis.AudioChunkConsumer;
import org.eclipse.deeplearning4j.audio.synthesis.AudioFileGenerator;
import org.eclipse.deeplearning4j.audio.synthesis.AudioMediaGenerator;
import org.eclipse.deeplearning4j.audio.synthesis.AudioSynthesisRequest;
import org.eclipse.deeplearning4j.audio.synthesis.PcmWavFileWriter;
import org.eclipse.deeplearning4j.audio.synthesis.Phonemizer;
import org.eclipse.deeplearning4j.audio.synthesis.PronunciationReplacer;
import org.eclipse.deeplearning4j.audio.synthesis.SameDiffWaveformGenerator;
import org.eclipse.deeplearning4j.audio.synthesis.StreamingAudioGenerator;
import org.eclipse.deeplearning4j.audio.zonos3.Zonos3SmallModel;
import org.eclipse.deeplearning4j.pipeline.media.GeneratedMediaArtifact;
import org.eclipse.deeplearning4j.pipeline.media.MediaGenerationRequest;
import org.nd4j.linalg.api.buffer.DataType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Pipeline step runner for audio/speech generation backed by {@code samediff-audio}
 * ({@link SameDiffWaveformGenerator}, {@link KokoroTtsModel}, or {@link PiperTtsModel}).
 *
 * <p>Supports durable WAV file output ({@code outputMode="wav"}, default), in-memory PCM16LE
 * output ({@code outputMode="pcm"}), and real-time chunk-by-chunk PCM16LE streaming via
 * {@link PipelineStreamListener} ({@code outputMode="stream_pcm"} or request {@code stream=true})
 * with cooperative barge-in cancellation via {@link PipelineCancellationToken}, optional target
 * sample-rate resampling, and capability introspection ({@code action="describe"}).</p>
 */
public class AudioGenerationStepRunner implements PipelineStepRunner {

    private AudioFileGenerator rawGenerator;
    private AudioMediaGenerator generator;
    private String configuredOutputDir;
    private String defaultVoice;
    private String defaultLanguage;
    private double defaultSpeed;
    private Double defaultLengthScale;
    private Double defaultNoiseScale;
    private Double defaultNoiseW;
    private String outputMode;
    private Integer targetSampleRateHz;
    private String resolvedBackend;
    private boolean kokoroBackend;
    private boolean piperBackend;
    private boolean zonos3Backend;
    private int configuredMaxPhonemesPerChunk;
    private Float configuredInterChunkPauseSeconds;
    private PronunciationReplacer stepPronunciationReplacer = PronunciationReplacer.empty();
    private int phonemeMapOverrideCount;
    private boolean initialized;

    @Override
    public void init(StepConfig stepConfig, Context context) throws Exception {
        Map<String, Object> params = (stepConfig != null && stepConfig.getParameters() != null)
                ? stepConfig.getParameters().toMap() : Map.of();
        this.configuredOutputDir = MediaStepSupport.stringParam(params, "outputDir", null);
        this.defaultVoice = MediaStepSupport.stringParam(params, "voice",
                MediaStepSupport.stringParam(params, "speaker",
                        MediaStepSupport.stringParam(params, "speakerId",
                                MediaStepSupport.stringParam(params, "sid", "default"))));
        this.defaultLanguage = MediaStepSupport.stringParam(params, "language", "en-us");
        this.defaultSpeed = MediaStepSupport.doubleParam(params, "speed", 1.0d);
        this.defaultLengthScale = optionalDoubleParam(params, "lengthScale");
        this.defaultNoiseScale = optionalDoubleParam(params, "noiseScale");
        this.defaultNoiseW = optionalDoubleParam(params, "noiseW");
        this.outputMode = MediaStepSupport.stringParam(params, "outputMode", "wav").toLowerCase(Locale.ROOT);
        int requestedSr = MediaStepSupport.intParam(params, "targetSampleRateHz", 0);
        this.targetSampleRateHz = requestedSr > 0 ? requestedSr : null;
        this.configuredMaxPhonemesPerChunk = MediaStepSupport.intParam(params, "maxPhonemesPerChunk", 0);
        Double pauseSec = optionalDoubleParam(params, "interChunkPauseSeconds");
        this.configuredInterChunkPauseSeconds = pauseSec != null ? pauseSec.floatValue() : null;

        String backend = MediaStepSupport.stringParam(params, "backend", "auto").toLowerCase(Locale.ROOT);
        String modelPathStr = MediaStepSupport.stringParam(params, "modelPath",
                MediaStepSupport.stringParam(params, "modelDir", null));
        if (modelPathStr == null) {
            throw new IOException("AUDIO_GENERATION requires 'modelPath' or 'modelDir'");
        }
        Path rawPath = Path.of(modelPathStr).toAbsolutePath().normalize();
        Path baseDir = Files.isDirectory(rawPath) ? rawPath : rawPath.getParent();
        Path zonos3Dir = resolveZonos3Directory(rawPath);
        boolean wantsZonos3 = "zonos3_tts".equals(backend) || "zonos3".equals(backend)
                || ("auto".equals(backend) && zonos3Dir != null);
        if (wantsZonos3) {
            backend = "zonos3_tts";
        }

        Path modelFile = wantsZonos3 ? null : (Files.isRegularFile(rawPath) ? rawPath : discoverModelFile(baseDir));
        if (!wantsZonos3 && (modelFile == null || !Files.isRegularFile(modelFile))) {
            throw new IOException("Audio generation model file not found at: " + rawPath);
        }

        Path piperConfigCandidate = modelFile != null ? resolvePiperConfigCandidate(modelFile, baseDir) : null;
        if ("auto".equals(backend)) {
            Path voicesCandidate = resolveKokoroVoicesPath(baseDir, MediaStepSupport.stringParam(params, "voicesPath", null));
            boolean hasVoices = voicesCandidate != null && Files.exists(voicesCandidate);
            boolean hasPiperConfig = MediaStepSupport.stringParam(params, "configPath", null) != null
                    || (piperConfigCandidate != null && Files.isRegularFile(piperConfigCandidate));
            if (hasPiperConfig && !hasVoices) {
                backend = "piper_tts";
            } else if (hasVoices) {
                backend = "kokoro_tts";
            } else {
                backend = "samediff_waveform";
            }
        }

        String graphCacheStr = MediaStepSupport.stringParam(params, "graphCachePath", null);
        Path graphCachePath = graphCacheStr != null ? Path.of(graphCacheStr).toAbsolutePath().normalize() : null;
        Phonemizer phonemizer = resolvePhonemizer(
                MediaStepSupport.stringParam(params, "phonemizer", "passthrough"),
                MediaStepSupport.stringParam(params, "espeakExecutable", null));
        PronunciationReplacer replacer = resolveStepPronunciationReplacer(params, baseDir);
        this.stepPronunciationReplacer = replacer;
        Map<String, List<String>> phonemeMapOverrides = extractPhonemeMapOverrides(params.get("phonemeMapOverrides"));
        this.phonemeMapOverrideCount = phonemeMapOverrides.size();

        AudioFileGenerator audioGenerator;
        this.kokoroBackend = "kokoro_tts".equals(backend) || "kokoro".equals(backend);
        this.piperBackend = "piper_tts".equals(backend) || "piper".equals(backend);
        this.zonos3Backend = "zonos3_tts".equals(backend) || "zonos3".equals(backend);
        if (this.kokoroBackend) {
            this.resolvedBackend = "kokoro_tts";
            Path voicesPath = resolveKokoroVoicesPath(baseDir, MediaStepSupport.stringParam(params, "voicesPath", null));
            if (voicesPath == null || !Files.exists(voicesPath)) {
                throw new IOException("kokoro_tts backend requires 'voicesPath' or a voices/ directory next to the model");
            }
            KokoroTtsModel.Builder builder = KokoroTtsModel.builder()
                    .modelPath(modelFile)
                    .graphCachePath(graphCachePath)
                    .voicesPath(voicesPath)
                    .phonemizer(phonemizer)
                    .pronunciationReplacer(replacer)
                    .defaultVoice(defaultVoice)
                    .defaultLanguage(defaultLanguage)
                    .defaultSpeed((float) defaultSpeed)
                    .sampleRateHz(MediaStepSupport.intParam(params, "sampleRateHz", KokoroTtsModel.DEFAULT_SAMPLE_RATE_HZ))
                    .modelId(MediaStepSupport.stringParam(params, "modelId", modelFile.getFileName().toString()))
                    .modelVersion(MediaStepSupport.stringParam(params, "modelVersion", "1"))
                    .configurationVersion(MediaStepSupport.stringParam(params, "configurationVersion", "v1"));
            Path tokenizerFile = MediaStepSupport.resolveOptionalComponent(
                    baseDir, MediaStepSupport.stringParam(params, "tokenizerPath", null), "tokenizer.json");
            if (tokenizerFile != null && Files.isRegularFile(tokenizerFile)) {
                builder.tokenizerPath(tokenizerFile);
            }
            if (configuredMaxPhonemesPerChunk > 0) {
                builder.maxPhonemesPerChunk(configuredMaxPhonemesPerChunk);
            }
            if (configuredInterChunkPauseSeconds != null) {
                builder.interChunkPauseSeconds(configuredInterChunkPauseSeconds);
            }
            long maxOutputSamples = optionalLongParam(params, "maxOutputSamples");
            if (maxOutputSamples > 0) {
                builder.maxOutputSamples(maxOutputSamples);
            }
            String tokensInputName = MediaStepSupport.stringParam(params, "tokensInputName", null);
            if (tokensInputName != null) {
                builder.tokensInputName(tokensInputName);
            }
            String styleInputName = MediaStepSupport.stringParam(params, "styleInputName", null);
            if (styleInputName != null) {
                builder.styleInputName(styleInputName);
            }
            String speedInputName = MediaStepSupport.stringParam(params, "speedInputName", null);
            if (speedInputName != null) {
                builder.speedInputName(speedInputName);
            }
            String waveformOutputName = MediaStepSupport.stringParam(params, "waveformOutputName", null);
            if (waveformOutputName != null) {
                builder.waveformOutputName(waveformOutputName);
            }
            audioGenerator = builder.build();
        } else if (this.piperBackend) {
            this.resolvedBackend = "piper_tts";
            String configPathStr = MediaStepSupport.stringParam(params, "configPath", null);
            Path configPath = configPathStr != null
                    ? MediaStepSupport.resolveOptionalComponent(baseDir, configPathStr)
                    : piperConfigCandidate;
            if (configPath == null || !Files.isRegularFile(configPath)) {
                throw new IOException("piper_tts backend requires a .onnx.json config file at: " + configPath);
            }
            PiperTtsModel.Builder builder = PiperTtsModel.builder()
                    .modelPath(modelFile)
                    .graphCachePath(graphCachePath)
                    .configPath(configPath)
                    .phonemizer(phonemizer)
                    .pronunciationReplacer(replacer)
                    .phonemeMapOverrides(phonemeMapOverrides)
                    .modelId(MediaStepSupport.stringParam(params, "modelId", modelFile.getFileName().toString()))
                    .modelVersion(MediaStepSupport.stringParam(params, "modelVersion", "1"))
                    .configurationVersion(MediaStepSupport.stringParam(params, "configurationVersion", "v1"));
            if (configuredMaxPhonemesPerChunk > 0) {
                builder.maxPhonemesPerChunk(configuredMaxPhonemesPerChunk);
            }
            List<Integer> configuredBuckets = extractIntListParam(params, "inputLengthBuckets", "input_length_buckets");
            long configuredBucketLen = optionalLongParam(params, "inputBucketLength");
            if (configuredBucketLen <= 0) {
                configuredBucketLen = optionalLongParam(params, "input_bucket_length");
            }
            if (configuredBucketLen <= 0) {
                configuredBucketLen = optionalLongParam(params, "padToBucketLength");
            }
            if (configuredBucketLen <= 0) {
                configuredBucketLen = optionalLongParam(params, "pad_to_bucket_length");
            }
            boolean explicitDisableBuckets = Boolean.FALSE.equals(params.get("inputLengthBuckets"))
                    || Boolean.FALSE.equals(params.get("input_length_buckets"))
                    || "off".equalsIgnoreCase(String.valueOf(params.get("inputLengthBuckets")))
                    || "none".equalsIgnoreCase(String.valueOf(params.get("inputLengthBuckets")))
                    || (params.containsKey("inputLengthBuckets") && configuredBuckets != null && configuredBuckets.isEmpty())
                    || (params.containsKey("input_length_buckets") && configuredBuckets != null && configuredBuckets.isEmpty());
            if (configuredBuckets != null && !configuredBuckets.isEmpty()) {
                builder.inputLengthBuckets(configuredBuckets);
            } else if (configuredBucketLen > 0) {
                builder.padToBucketLength((int) configuredBucketLen);
            } else if (!explicitDisableBuckets) {
                // Default single fixed Piper VITS bucket (256) covers ~99% of novel sentences
                // with 1 cached plan in RAM and 0 plan switches while preserving exact audio
                // via unpadded input_lengths (sentences > 256 fall back to exact length).
                builder.padToBucketLength(256);
            }
            if (configuredInterChunkPauseSeconds != null) {
                builder.interChunkPauseSeconds(configuredInterChunkPauseSeconds);
            }
            long maxOutputSamples = optionalLongParam(params, "maxOutputSamples");
            if (maxOutputSamples > 0) {
                builder.maxOutputSamples(maxOutputSamples);
            }
            String inputName = MediaStepSupport.stringParam(params, "inputName", null);
            if (inputName != null) {
                builder.inputName(inputName);
            }
            String inputLengthsName = MediaStepSupport.stringParam(params, "inputLengthsName", null);
            if (inputLengthsName != null) {
                builder.inputLengthsName(inputLengthsName);
            }
            String scalesInputName = MediaStepSupport.stringParam(params, "scalesInputName", null);
            if (scalesInputName != null) {
                builder.scalesInputName(scalesInputName);
            }
            String speakerIdInputName = MediaStepSupport.stringParam(params, "speakerIdInputName", null);
            if (speakerIdInputName != null) {
                builder.speakerIdInputName(speakerIdInputName);
            }
            String outputName = MediaStepSupport.stringParam(params, "outputName", null);
            if (outputName != null) {
                builder.outputName(outputName);
            }
            audioGenerator = builder.build();
        } else if (this.zonos3Backend) {
            this.resolvedBackend = "zonos3_tts";
            if ("default".equalsIgnoreCase(this.defaultVoice)) {
                this.defaultVoice = "";
            }
            Path effectiveZonosDir = zonos3Dir != null ? zonos3Dir : baseDir;
            if (effectiveZonosDir == null || !Files.isDirectory(effectiveZonosDir)) {
                throw new IOException("zonos3_tts backend requires a ZONOS3 model directory at: " + rawPath);
            }
            audioGenerator = Zonos3SmallModel.fromDirectory(effectiveZonosDir);
        } else {
            this.resolvedBackend = "samediff_waveform";
            String tokenizerTypeStr = MediaStepSupport.stringParam(params, "tokenizerType", "utf8_bytes");
            SameDiffWaveformGenerator.TokenizerType tokType = "hugging_face".equalsIgnoreCase(tokenizerTypeStr)
                    ? SameDiffWaveformGenerator.TokenizerType.HUGGING_FACE
                    : SameDiffWaveformGenerator.TokenizerType.UTF8_BYTES;
            Path tokenizerFile = MediaStepSupport.resolveOptionalComponent(
                    baseDir, MediaStepSupport.stringParam(params, "tokenizerPath", null), "tokenizer.json");
            String tokenDtypeStr = MediaStepSupport.stringParam(params, "tokenDataType", "int32");
            DataType tokenDtype = "int64".equalsIgnoreCase(tokenDtypeStr) ? DataType.INT64 : DataType.INT32;

            audioGenerator = SameDiffWaveformGenerator.builder()
                    .modelFile(modelFile)
                    .tokenizerType(tokType)
                    .tokenizerFile(tokType == SameDiffWaveformGenerator.TokenizerType.HUGGING_FACE ? tokenizerFile : null)
                    .tokenIdsInput(MediaStepSupport.stringParam(params, "tokenIdsInput", "input_ids"))
                    .attentionMaskInput(MediaStepSupport.stringParam(params, "attentionMaskInput", null))
                    .tokenLengthsInput(MediaStepSupport.stringParam(params, "tokenLengthsInput", null))
                    .waveformOutput(MediaStepSupport.stringParam(params, "waveformOutput", "waveform"))
                    .confidenceOutput(MediaStepSupport.stringParam(params, "confidenceOutput", null))
                    .tokenDataType(tokenDtype)
                    .sampleRateHz(MediaStepSupport.intParam(params, "sampleRateHz", 24_000))
                    .maxInputTokens(MediaStepSupport.intParam(params, "maxInputTokens", 2048))
                    .maxOutputSamples(MediaStepSupport.intParam(params, "maxOutputSamples", 24_000 * 120))
                    .outOfRangeBehavior(PcmWavFileWriter.OutOfRangeBehavior.CLAMP)
                    .voice(defaultVoice)
                    .language(defaultLanguage)
                    .modelId(MediaStepSupport.stringParam(params, "modelId", modelFile.getFileName().toString()))
                    .modelVersion(MediaStepSupport.stringParam(params, "modelVersion", "1"))
                    .configurationVersion(MediaStepSupport.stringParam(params, "configurationVersion", "v1"))
                    .build();
        }

        this.rawGenerator = audioGenerator;
        this.generator = new AudioMediaGenerator(audioGenerator);
        this.initialized = true;
    }

    /**
     * Describe runtime capabilities of the loaded audio model (native sample rate, voices/speakers,
     * multi-speaker support, voice blending, phoneme type, and streaming support).
     */
    public Map<String, Object> describeCapabilities() {
        if (!initialized || rawGenerator == null) {
            throw new IllegalStateException("AudioGenerationStepRunner is not initialized");
        }
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("backend", resolvedBackend);
        caps.put("streamingSupported", rawGenerator instanceof StreamingAudioGenerator);
        caps.put("sampleFormat", PcmWavFileWriter.SAMPLE_FORMAT);
        caps.put("channels", 1);
        caps.put("defaultVoice", defaultVoice);
        caps.put("defaultLanguage", defaultLanguage);
        caps.put("defaultSpeed", defaultSpeed);
        caps.put("outputMode", outputMode);
        caps.put("supportsPreTokenizedIds", kokoroBackend || piperBackend);
        caps.put("supportsParagraphChunks", rawGenerator instanceof StreamingAudioGenerator);
        caps.put("supportsTimingManifest", rawGenerator instanceof StreamingAudioGenerator);
        caps.put("supportsPronunciationReplacements", true);
        caps.put("pronunciationReplacementCount", stepPronunciationReplacer.size());
        if (phonemeMapOverrideCount > 0) {
            caps.put("phonemeMapOverrideCount", phonemeMapOverrideCount);
        }
        if (targetSampleRateHz != null) {
            caps.put("targetSampleRateHz", targetSampleRateHz);
        }
        if (rawGenerator instanceof StreamingAudioGenerator streaming) {
            caps.put("nativeSampleRateHz", streaming.getSampleRateHz());
        }
        if (rawGenerator instanceof KokoroTtsModel kokoro) {
            caps.put("supportsVoiceBlending", true);
            caps.put("multiSpeaker", true);
            caps.put("availableVoices", new ArrayList<>(kokoro.getVoicePack().voiceNames()));
        } else if (rawGenerator instanceof PiperTtsModel piper) {
            PiperVoiceConfig cfg = piper.getConfig();
            caps.put("supportsVoiceBlending", false);
            caps.put("multiSpeaker", piper.supportsMultiSpeaker());
            caps.put("numSpeakers", cfg.getNumSpeakers());
            caps.put("phonemeType", cfg.getPhonemeType());
            caps.put("quality", cfg.getQuality());
            caps.put("espeakVoice", cfg.getEspeakVoice());
            caps.put("defaultLengthScale", defaultLengthScale != null ? defaultLengthScale : (double) cfg.getLengthScale());
            caps.put("defaultNoiseScale", defaultNoiseScale != null ? defaultNoiseScale : (double) cfg.getNoiseScale());
            caps.put("defaultNoiseW", defaultNoiseW != null ? defaultNoiseW : (double) cfg.getNoiseW());
            caps.put("availableVoices", new ArrayList<>(cfg.getSpeakerIdMap().keySet()));
        } else {
            caps.put("supportsVoiceBlending", false);
            caps.put("multiSpeaker", false);
            caps.put("availableVoices", List.of(defaultVoice));
        }
        return Map.copyOf(caps);
    }

    /**
     * Stream synthesized {@link AudioChunk}s directly from the loaded model without writing to disk,
     * supporting cooperative cancellation between chunks and optional target sample-rate resampling.
     */
    public void streamAudio(Data input,
                            BooleanSupplier cancelled,
                            AudioChunkConsumer consumer) throws Exception {
        if (!initialized || rawGenerator == null) {
            throw new IllegalStateException("AudioGenerationStepRunner is not initialized");
        }
        if (!(rawGenerator instanceof StreamingAudioGenerator streaming)) {
            throw new UnsupportedOperationException("Configured audio backend does not support streaming");
        }
        AudioSynthesisRequest request = buildAudioRequest(input);
        Integer resampleRate = resolveTargetSampleRate(input);
        streaming.synthesizeStreaming(request, cancelled != null ? cancelled : () -> false, chunk -> {
            if (resampleRate != null && resampleRate != chunk.getSampleRateHz()) {
                consumer.accept(chunk.resample(resampleRate));
            } else {
                consumer.accept(chunk);
            }
        });
    }

    @Override
    public Data exec(Data input, Context context) throws Exception {
        if (!initialized || generator == null) {
            throw new IllegalStateException("AudioGenerationStepRunner is not initialized");
        }

        String action = MediaStepSupport.stringFromData(input, "action");
        Boolean describeFlag = MediaStepSupport.boolFromData(input, "describe");
        if ("describe".equalsIgnoreCase(action) || Boolean.TRUE.equals(describeFlag)) {
            return Data.fromMap(describeCapabilities());
        }

        String mode = MediaStepSupport.stringFromData(input, "outputMode", "output_mode");
        String effectiveMode = (mode != null && !mode.isBlank()) ? mode.toLowerCase(Locale.ROOT) : outputMode;
        Boolean streamFlag = MediaStepSupport.boolFromData(input, "stream");
        PipelineStreamListener streamListener = PipelineStreamListener.from(context);
        BooleanSupplier cancelled = () -> PipelineCancellationToken.isCancelled(context);

        boolean wantsStreamPcm = (rawGenerator instanceof StreamingAudioGenerator)
                && ("stream_pcm".equals(effectiveMode)
                || "pcm_stream".equals(effectiveMode)
                || Boolean.TRUE.equals(streamFlag)
                || ("pcm".equals(effectiveMode) && streamListener != null && !Boolean.FALSE.equals(streamFlag)));

        if (wantsStreamPcm && streamListener != null) {
            return execStreamingOrChunked(input, context, streamListener, cancelled, true);
        }

        if (("pcm".equals(effectiveMode) || wantsStreamPcm || hasParagraphChunks(input))
                && rawGenerator instanceof StreamingAudioGenerator) {
            return execStreamingOrChunked(input, context, null, cancelled, false);
        }

        AudioSynthesisRequest audioReq = buildAudioRequest(input);
        Path outputDir = MediaStepSupport.resolveOutputDirectory(input, configuredOutputDir, "audio");
        Integer resampleRate = resolveTargetSampleRate(input);

        if (rawGenerator instanceof StreamingAudioGenerator streaming
                && resampleRate != null && resampleRate != streaming.getSampleRateHz()) {
            ByteArrayOutputStream pcmBuffer = new ByteArrayOutputStream();
            AtomicLong totalSamples = new AtomicLong(0L);
            streamAudio(input, cancelled, chunk -> {
                pcmBuffer.write(chunk.toPcm16Le());
                totalSamples.addAndGet(chunk.getSampleCount());
            });
            byte[] pcmBytes = pcmBuffer.toByteArray();
            float[] samples = pcm16LeToFloat(pcmBytes);
            Path completedFile = outputDir.resolve(audioReq.getRunId() + ".wav");
            try (OutputStream outStream = Files.newOutputStream(completedFile)) {
                PcmWavFileWriter.writeWav(samples, resampleRate, PcmWavFileWriter.OutOfRangeBehavior.CLAMP, outStream);
            }
            Data out = Data.empty();
            out.put("audio_path", completedFile.toString());
            out.put("artifact_path", completedFile.toString());
            out.put("media_type", "audio/wav");
            out.put("modality", "audio");
            out.put("backend", resolvedBackend);
            out.put("voice", audioReq.getVoice());
            out.put("sample_rate_hz", (long) resampleRate);
            out.put("output_samples", totalSamples.get());
            out.put("duration_seconds", totalSamples.get() / (double) resampleRate);
            out.put("cancelled", cancelled.getAsBoolean());
            return out;
        }

        MediaGenerationRequest.Builder reqBuilder = MediaGenerationRequest.builder()
                .runId(audioReq.getRunId())
                .prompt(audioReq.getText())
                .voice(audioReq.getVoice())
                .language(audioReq.getLanguage());
        if (kokoroBackend || piperBackend) {
            if (!audioReq.getConfiguration().isEmpty()) {
                reqBuilder.parameters(audioReq.getConfiguration());
            }
        }
        MediaGenerationRequest request = reqBuilder.build();

        GeneratedMediaArtifact artifact = generator.generate(request, outputDir);

        Data out = Data.empty();
        out.put("audio_path", artifact.getCompletedFile().toString());
        out.put("artifact_path", artifact.getCompletedFile().toString());
        out.put("media_type", artifact.getMediaType());
        out.put("modality", artifact.getModality().id());
        out.put("model_id", artifact.getModelId());
        out.put("backend", resolvedBackend);
        out.put("voice", audioReq.getVoice());
        Object sr = artifact.getMetadata().get("sampleRateHz");
        Object samples = artifact.getMetadata().get("outputSamples");
        if (sr instanceof Number srNum) {
            out.put("sample_rate_hz", srNum.longValue());
            if (samples instanceof Number sampleNum && srNum.doubleValue() > 0) {
                out.put("output_samples", sampleNum.longValue());
                out.put("duration_seconds", sampleNum.doubleValue() / srNum.doubleValue());
            }
        }
        return out;
    }

    private Data execStreamingOrChunked(Data input,
                                        Context context,
                                        PipelineStreamListener streamListener,
                                        BooleanSupplier cancelled,
                                        boolean liveStream) throws Exception {
        List<Data> items = extractParagraphChunkInputs(input);
        boolean multiParagraph = !items.isEmpty();
        if (!multiParagraph) {
            items = List.of(input);
        }

        ByteArrayOutputStream pcmBuffer = liveStream ? null : new ByteArrayOutputStream();
        List<Data> timingManifest = new ArrayList<>();
        AtomicLong totalSamples = new AtomicLong(0L);
        AtomicInteger finalSampleRate = new AtomicInteger(0);
        AtomicInteger emittedChunks = new AtomicInteger(0);
        double[] cumulativeMs = new double[]{0.0d};
        String lastVoice = defaultVoice;
        int totalParagraphs = items.size();

        for (int pIdx = 0; pIdx < totalParagraphs; pIdx++) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            Data itemInput = items.get(pIdx);
            AudioSynthesisRequest itemReq = buildAudioRequest(itemInput);
            lastVoice = itemReq.getVoice();
            String chunkId = MediaStepSupport.stringFromData(itemInput, "chunkId", "chunk_id");
            Double rawParaIdx = MediaStepSupport.doubleFromData(itemInput, "paragraphIndex", "paragraph_index");
            int paragraphIndex = rawParaIdx != null ? rawParaIdx.intValue() : pIdx;
            boolean isLastParagraph = (pIdx == totalParagraphs - 1);
            String voiceForItem = itemReq.getVoice();

            try {
                streamAudio(itemInput, cancelled, chunk -> {
                    byte[] pcmBytes = chunk.toPcm16Le();
                    if (pcmBuffer != null) {
                        pcmBuffer.write(pcmBytes);
                    }
                    int sampleCount = chunk.getSampleCount();
                    int sr = chunk.getSampleRateHz();
                    double durationMs = sr > 0 ? (sampleCount * 1000.0d) / sr : chunk.getDurationMs();
                    double startMs = cumulativeMs[0];
                    double endMs = startMs + durationMs;
                    cumulativeMs[0] = endMs;

                    totalSamples.addAndGet(sampleCount);
                    finalSampleRate.set(sr);
                    int globalIdx = emittedChunks.getAndIncrement();
                    boolean isFinal = isLastParagraph && chunk.isLastChunk();
                    int reportedTotal = multiParagraph ? Math.max(totalParagraphs, globalIdx + 1) : chunk.getTotalChunks();

                    Map<String, Object> timingEntry = new LinkedHashMap<>();
                    timingEntry.put("chunkIndex", (long) globalIdx);
                    timingEntry.put("paragraphIndex", (long) paragraphIndex);
                    if (chunkId != null) {
                        timingEntry.put("chunkId", chunkId);
                    }
                    timingEntry.put("startMs", Math.round(startMs));
                    timingEntry.put("endMs", Math.round(endMs));
                    timingEntry.put("durationMs", Math.round(durationMs));
                    timingEntry.put("sampleCount", (long) sampleCount);
                    timingEntry.put("sampleRateHz", (long) sr);
                    timingManifest.add(Data.fromMap(timingEntry));

                    if (liveStream && streamListener != null) {
                        Map<String, Object> metadata = new LinkedHashMap<>();
                        metadata.put("sampleRateHz", sr);
                        metadata.put("channels", 1);
                        metadata.put("sampleFormat", PcmWavFileWriter.SAMPLE_FORMAT);
                        metadata.put("sampleCount", sampleCount);
                        metadata.put("startMs", Math.round(startMs));
                        metadata.put("endMs", Math.round(endMs));
                        metadata.put("durationMs", Math.round(durationMs));
                        metadata.put("paragraphIndex", paragraphIndex);
                        if (chunkId != null) {
                            metadata.put("chunkId", chunkId);
                        }
                        metadata.put("backend", resolvedBackend);
                        metadata.put("voice", voiceForItem);

                        streamListener.onChunk(new PipelineStreamChunk(
                                "audio",
                                globalIdx,
                                reportedTotal,
                                isFinal,
                                "audio/pcm",
                                "base64",
                                Base64.getEncoder().encodeToString(pcmBytes),
                                metadata));

                        int emitted = globalIdx + 1;
                        int denom = Math.max(1, reportedTotal);
                        int percent = Math.min(100, (emitted * 100) / denom);
                        PipelineProgressListener.report(context, new PipelineExecutionProgress(
                                "AUDIO_STREAMING",
                                percent,
                                "AUDIO_GENERATION",
                                "Streamed audio chunk " + emitted + "/" + denom,
                                emitted,
                                denom,
                                Map.of("sampleRateHz", sr,
                                        "outputSamples", totalSamples.get(),
                                        "paragraphIndex", paragraphIndex,
                                        "backend", resolvedBackend)));
                    }
                });
            } catch (IOException | IllegalStateException e) {
                if (!cancelled.getAsBoolean()) {
                    throw e;
                }
                break;
            }
        }

        Data out = Data.empty();
        if (pcmBuffer != null) {
            out.put("pcm_base64", Base64.getEncoder().encodeToString(pcmBuffer.toByteArray()));
        }
        out.put("streamed", liveStream);
        out.put("cancelled", cancelled.getAsBoolean());
        out.put("backend", resolvedBackend);
        out.put("voice", lastVoice);
        out.put("media_type", "audio/pcm");
        out.put("sample_format", PcmWavFileWriter.SAMPLE_FORMAT);
        out.put("channels", 1L);
        out.put("sample_rate_hz", (long) finalSampleRate.get());
        out.put("output_samples", totalSamples.get());
        out.put("chunk_count", (long) emittedChunks.get());
        out.put("timing_manifest", timingManifest);
        if (finalSampleRate.get() > 0) {
            double totalSec = totalSamples.get() / (double) finalSampleRate.get();
            out.put("duration_seconds", totalSec);
            out.put("duration_ms", Math.round(totalSec * 1000.0d));
        }
        return out;
    }

    private static boolean hasParagraphChunks(Data input) {
        return input != null && input.has("chunks") && input.get("chunks") instanceof List<?> list && !list.isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static List<Data> extractParagraphChunkInputs(Data input) {
        if (!hasParagraphChunks(input)) {
            return List.of();
        }
        List<?> rawList = (List<?>) input.get("chunks");
        Map<String, Object> baseMap = new LinkedHashMap<>(input.toMap());
        baseMap.remove("chunks");
        List<Data> items = new ArrayList<>(rawList.size());
        for (Object rawItem : rawList) {
            Map<String, Object> merged = new LinkedHashMap<>(baseMap);
            if (rawItem instanceof Data d) {
                merged.putAll(d.toMap());
            } else if (rawItem instanceof Map<?, ?> m) {
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (e.getKey() != null) {
                        merged.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
            } else if (rawItem != null) {
                merged.put("text", String.valueOf(rawItem));
            }
            items.add(Data.fromMap(merged));
        }
        return items;
    }

    private AudioSynthesisRequest buildAudioRequest(Data input) {
        String text = MediaStepSupport.stringFromData(input, "text", "prompt");
        Object rawTokenIds = extractRawTokenIds(input);
        if ((text == null || text.isBlank()) && rawTokenIds == null) {
            throw new IllegalArgumentException(
                    "AUDIO_GENERATION requires 'text', 'prompt', or pre-tokenized 'token_ids' in input data");
        }
        String runIdStr = MediaStepSupport.stringFromData(input, "runId", "run_id");
        UUID runId = runIdStr != null ? UUID.fromString(runIdStr) : UUID.randomUUID();
        String voice = MediaStepSupport.stringFromData(input, "voice", "speaker", "speakerId", "speaker_id", "sid");
        String language = MediaStepSupport.stringFromData(input, "language");
        Double speed = MediaStepSupport.doubleFromData(input, "speed");
        Boolean isPhonemes = MediaStepSupport.boolFromData(input, "isPhonemes", "is_phonemes");
        Double lengthScale = MediaStepSupport.doubleFromData(input, "lengthScale", "length_scale");
        Double noiseScale = MediaStepSupport.doubleFromData(input, "noiseScale", "noise_scale");
        Double noiseW = MediaStepSupport.doubleFromData(input, "noiseW", "noise_w");
        Map<String, String> requestPronunciations = extractStringMap(
                input.has("pronunciationReplacements") ? input.get("pronunciationReplacements")
                        : (input.has("pronunciation_replacements") ? input.get("pronunciation_replacements") : null));
        Boolean reqPronCase = MediaStepSupport.boolFromData(
                input, "pronunciationCaseSensitive", "pronunciation_case_sensitive");
        String reqPronMode = MediaStepSupport.stringFromData(
                input, "pronunciationMode", "pronunciation_mode");

        Map<String, Object> extra = new LinkedHashMap<>();
        if (rawTokenIds != null) {
            extra.put("tokenIds", rawTokenIds);
        }
        if (kokoroBackend || piperBackend) {
            if (speed != null) {
                extra.put("speed", speed);
            } else if (kokoroBackend || defaultSpeed != 1.0d) {
                extra.put("speed", defaultSpeed);
            }
            if (isPhonemes != null) {
                extra.put("isPhonemes", isPhonemes);
            }
            if (!requestPronunciations.isEmpty()) {
                extra.put("pronunciationReplacements", requestPronunciations);
            }
            if (reqPronCase != null) {
                extra.put("pronunciationCaseSensitive", reqPronCase);
            }
            if (reqPronMode != null) {
                extra.put("pronunciationMode", reqPronMode);
            }
            if (piperBackend) {
                Double effectiveLength = lengthScale != null ? lengthScale : defaultLengthScale;
                Double effectiveNoise = noiseScale != null ? noiseScale : defaultNoiseScale;
                Double effectiveNoiseW = noiseW != null ? noiseW : defaultNoiseW;
                if (effectiveLength != null) {
                    extra.put("lengthScale", effectiveLength);
                }
                if (effectiveNoise != null) {
                    extra.put("noiseScale", effectiveNoise);
                }
                if (effectiveNoiseW != null) {
                    extra.put("noiseW", effectiveNoiseW);
                }
            }
        } else {
            // Apply step + per-request pronunciation replacements for waveform backends too
            PronunciationReplacer effective = stepPronunciationReplacer;
            if (!requestPronunciations.isEmpty()) {
                effective = effective.withOverrides(
                        requestPronunciations,
                        reqPronCase != null ? reqPronCase : stepPronunciationReplacer.isCaseSensitive(),
                        reqPronMode != null ? PronunciationReplacer.parseMode(reqPronMode) : stepPronunciationReplacer.getMode());
            }
            if (!effective.isEmpty() && !Boolean.TRUE.equals(isPhonemes)) {
                text = effective.apply(text);
            }
        }
        return new AudioSynthesisRequest(
                runId,
                text,
                voice != null ? voice : defaultVoice,
                language != null ? language : defaultLanguage,
                extra);
    }

    private Integer resolveTargetSampleRate(Data input) {
        Double sr = MediaStepSupport.doubleFromData(input, "targetSampleRateHz", "target_sample_rate_hz", "sample_rate");
        if (sr != null && sr > 0) {
            return sr.intValue();
        }
        return targetSampleRateHz;
    }

    private static Path discoverModelFile(Path baseDir) throws IOException {
        Path direct = MediaStepSupport.resolveOptionalComponent(
                baseDir, null,
                "model.sdz", "kokoro.sdz", "kokoro-v1.0.onnx", "model.onnx",
                "model_fp16.onnx", "model_quantized.onnx", "model_q4.onnx",
                "model.sd", "model.fb");
        if (direct != null) {
            return direct;
        }
        if (baseDir == null || !Files.isDirectory(baseDir)) {
            return null;
        }
        List<Path> candidates = new ArrayList<>();
        try (Stream<Path> entries = Files.list(baseDir)) {
            entries.filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return name.endsWith(".onnx") || name.endsWith(".sd") || name.endsWith(".sdz");
                    })
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .forEach(candidates::add);
        }
        return candidates.size() == 1 ? candidates.get(0).toAbsolutePath().normalize() : null;
    }

    private static Path resolveKokoroVoicesPath(Path baseDir, String explicitVoicesPath) {
        Path resolved = MediaStepSupport.resolveOptionalComponent(
                baseDir, explicitVoicesPath,
                "voices.bin", "voices-v1.0.bin", "voices.npz", "voices-v1.0.npz");
        if (resolved != null) {
            return resolved;
        }
        if (baseDir != null && Files.isDirectory(baseDir.resolve("voices"))) {
            return baseDir.resolve("voices").toAbsolutePath().normalize();
        }
        return null;
    }

    private static Path resolvePiperConfigCandidate(Path modelFile, Path baseDir) {
        Path companion = Path.of(modelFile.toAbsolutePath() + ".json");
        if (Files.isRegularFile(companion)) {
            return companion;
        }
        if (baseDir != null) {
            Path fallback = baseDir.resolve("config.json");
            if (Files.isRegularFile(fallback)) {
                return fallback;
            }
        }
        return companion;
    }

    private static Double optionalDoubleParam(Map<String, Object> params, String key) {
        if (params == null || !params.containsKey(key) || params.get(key) == null) {
            return null;
        }
        Object val = params.get(key);
        if (val instanceof Number n) {
            return n.doubleValue();
        }
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? null : Double.parseDouble(s);
    }

    private static long optionalLongParam(Map<String, Object> params, String key) {
        if (params == null || !params.containsKey(key) || params.get(key) == null) {
            return 0L;
        }
        Object val = params.get(key);
        if (val instanceof Number n) {
            return n.longValue();
        }
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? 0L : Long.parseLong(s);
    }

    private static List<Integer> extractIntListParam(Map<String, Object> params, String... keys) {
        if (params == null) {
            return null;
        }
        for (String key : keys) {
            if (!params.containsKey(key) || params.get(key) == null) {
                continue;
            }
            Object raw = params.get(key);
            List<Integer> parsed = new ArrayList<>();
            if (raw instanceof Collection<?> col) {
                for (Object item : col) {
                    if (item instanceof Number n && n.intValue() > 0) {
                        parsed.add(n.intValue());
                    } else if (item != null) {
                        String s = String.valueOf(item).trim();
                        if (!s.isEmpty()) {
                            int v = Integer.parseInt(s);
                            if (v > 0) {
                                parsed.add(v);
                            }
                        }
                    }
                }
                return parsed;
            }
            if (raw instanceof int[] arr) {
                for (int v : arr) {
                    if (v > 0) {
                        parsed.add(v);
                    }
                }
                return parsed;
            }
            if (raw instanceof Number n) {
                if (n.intValue() > 0) {
                    parsed.add(n.intValue());
                }
                return parsed;
            }
            String s = String.valueOf(raw).trim();
            if (s.isEmpty() || "off".equalsIgnoreCase(s) || "none".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s)) {
                return Collections.emptyList();
            }
            if (s.startsWith("[") && s.endsWith("]")) {
                s = s.substring(1, s.length() - 1);
            }
            for (String part : s.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    int v = Integer.parseInt(trimmed);
                    if (v > 0) {
                        parsed.add(v);
                    }
                }
            }
            return parsed;
        }
        return null;
    }

    private static float[] pcm16LeToFloat(byte[] pcmBytes) {
        int count = pcmBytes.length / 2;
        float[] samples = new float[count];
        for (int i = 0; i < count; i++) {
            int lo = pcmBytes[2 * i] & 0xFF;
            int hi = pcmBytes[2 * i + 1];
            short s = (short) ((hi << 8) | lo);
            samples[i] = s / 32768.0f;
        }
        return samples;
    }

    private static Object extractRawTokenIds(Data input) {
        if (input == null) {
            return null;
        }
        for (String key : List.of("tokenIds", "token_ids", "phonemeIds", "phoneme_ids")) {
            if (input.has(key)) {
                Object val = input.get(key);
                if (val instanceof List<?> list && !list.isEmpty()) {
                    return list;
                }
                if (val instanceof long[] arr && arr.length > 0) {
                    return arr;
                }
                if (val instanceof int[] arr && arr.length > 0) {
                    return arr;
                }
            }
        }
        return null;
    }

    private static PronunciationReplacer resolveStepPronunciationReplacer(Map<String, Object> params, Path baseDir)
            throws IOException {
        boolean caseSensitive = MediaStepSupport.boolParam(params, "pronunciationCaseSensitive", false);
        PronunciationReplacer.ReplacementMode mode = PronunciationReplacer.parseMode(
                MediaStepSupport.stringParam(params, "pronunciationMode", "auto"));
        PronunciationReplacer replacer = PronunciationReplacer.empty();
        String dictPathStr = MediaStepSupport.stringParam(params, "pronunciationDictionaryPath", null);
        if (dictPathStr != null) {
            Path dictPath = MediaStepSupport.resolveOptionalComponent(baseDir, dictPathStr);
            if (dictPath == null || !Files.isRegularFile(dictPath)) {
                throw new IOException("Pronunciation dictionary file not found: " + dictPathStr);
            }
            replacer = PronunciationReplacer.fromFile(dictPath, caseSensitive, mode);
        }
        Map<String, String> inline = extractStringMap(params.get("pronunciationReplacements"));
        if (!inline.isEmpty()) {
            replacer = replacer.withOverrides(inline, caseSensitive, mode);
        }
        return replacer;
    }

    private static Map<String, String> extractStringMap(Object raw) {
        if (raw instanceof Data data) {
            return PronunciationReplacer.extractMap(data.toMap());
        }
        return PronunciationReplacer.extractMap(raw);
    }

    private static Map<String, List<String>> extractPhonemeMapOverrides(Object raw) {
        Object unwrapped = raw instanceof Data data ? data.toMap() : raw;
        if (!(unwrapped instanceof Map<?, ?> map) || map.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            String key = String.valueOf(entry.getKey());
            if (key.isEmpty()) {
                continue;
            }
            if (entry.getValue() instanceof List<?> list) {
                List<String> symbols = new ArrayList<>(list.size());
                for (Object item : list) {
                    if (item != null) {
                        symbols.add(String.valueOf(item));
                    }
                }
                result.put(key, symbols);
            } else {
                result.put(key, List.of(String.valueOf(entry.getValue())));
            }
        }
        return result;
    }

    private static Phonemizer resolvePhonemizer(String mode, String espeakExecutable) {
        if (mode == null || mode.isBlank()) {
            return Phonemizer.passthrough();
        }
        String normalized = mode.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return switch (normalized) {
            case "passthrough" -> Phonemizer.passthrough();
            case "espeak_ng" -> (espeakExecutable != null && !espeakExecutable.isBlank())
                    ? Phonemizer.espeakNg(espeakExecutable.trim())
                    : Phonemizer.espeakNg();
            case "espeak_ng_ipa", "espeak_ng+ipa" -> Phonemizer.withIpaOverrides(
                    (espeakExecutable != null && !espeakExecutable.isBlank())
                            ? Phonemizer.espeakNg(espeakExecutable.trim())
                            : Phonemizer.espeakNg());
            default -> throw new IllegalArgumentException(
                    "Unsupported phonemizer '" + mode + "'; expected passthrough, espeak_ng, or espeak_ng_ipa");
        };
    }

    private static Path resolveZonos3Directory(Path candidate) {
        if (candidate == null || !Files.exists(candidate)) {
            return null;
        }
        Path dir = Files.isDirectory(candidate) ? candidate : candidate.getParent();
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        if (hasZonos3Weights(dir)) {
            return dir;
        }
        Path nested = dir.resolve("zonos3");
        if (Files.isDirectory(nested) && hasZonos3Weights(nested)) {
            return nested;
        }
        return null;
    }

    private static boolean hasZonos3Weights(Path dir) {
        return Files.isRegularFile(dir.resolve("lm_dense.safetensors"))
                || Files.isRegularFile(dir.resolve("lm_nvfp4.safetensors"))
                || Files.isRegularFile(dir.resolve("codec_decoder.safetensors"));
    }

    @Override
    public boolean isInitialized() {
        return initialized;
    }

    @Override
    public void close() throws Exception {
        initialized = false;
        rawGenerator = null;
        if (generator != null) {
            generator.close();
            generator = null;
        }
    }
}
