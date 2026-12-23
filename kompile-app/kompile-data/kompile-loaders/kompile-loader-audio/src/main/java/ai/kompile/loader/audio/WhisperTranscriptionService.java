/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.loader.audio;

import org.eclipse.deeplearning4j.audio.transcription.SpeechTranscriberLoader;
import org.eclipse.deeplearning4j.audio.transcription.StreamingSpeechTranscriber;
import org.eclipse.deeplearning4j.audio.transcription.TranscriptionRequest;
import org.eclipse.deeplearning4j.audio.transcription.TranscriptionResult;
import org.eclipse.deeplearning4j.audio.whisper.WhisperConfig;
import org.eclipse.deeplearning4j.audio.whisper.WhisperDecoderResult;
import org.eclipse.deeplearning4j.audio.whisper.WhisperModel;
import org.eclipse.deeplearning4j.audio.whisper.WhisperModelDownloader;
import org.eclipse.deeplearning4j.audio.whisper.WhisperModelDownloader.WhisperModelFormat;
import org.eclipse.deeplearning4j.audio.whisper.WhisperModelDownloader.WhisperModelSize;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Wraps samediff-audio's {@link WhisperModel} to provide audio transcription
 * for the kompile document ingest pipeline.
 * <p>
 * Supports loading Whisper models from:
 * <ul>
 *   <li>Local GGUF files (via {@code fromGgml})</li>
 *   <li>Local ONNX model directories (via {@code fromOnnx})</li>
 *   <li>Auto-download from HuggingFace (via {@code fromDownload})</li>
 * </ul>
 */
public class WhisperTranscriptionService implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(WhisperTranscriptionService.class);

    private WhisperModel model;
    private StreamingSpeechTranscriber transcriber;

    private WhisperTranscriptionService(WhisperModel model) {
        this.model = model;
        this.transcriber = model;
    }

    private WhisperTranscriptionService(StreamingSpeechTranscriber transcriber) {
        this.model = (transcriber instanceof WhisperModel wm) ? wm : null;
        this.transcriber = transcriber;
    }

    /**
     * Load any supported local STT model (Whisper ONNX/GGML, Parakeet TDT/RNN-T,
     * Conformer/Wav2Vec2/HuBERT CTC, Moonshine, ZONOS3) from a file or directory.
     */
    public static WhisperTranscriptionService fromLocalFile(Path modelPath) throws IOException {
        log.info("Loading local STT model from {}", modelPath);
        StreamingSpeechTranscriber loaded = SpeechTranscriberLoader.load(modelPath);
        return new WhisperTranscriptionService(loaded);
    }

    /**
     * Create from a local GGUF model file.
     */
    public static WhisperTranscriptionService fromGguf(File ggufFile) throws IOException {
        return fromGguf(ggufFile, null);
    }

    /**
     * Create from a local GGUF model file with explicit config.
     */
    public static WhisperTranscriptionService fromGguf(File ggufFile, WhisperConfig config) throws IOException {
        log.info("Loading Whisper model from GGUF: {}", ggufFile);
        WhisperModel model = WhisperModel.fromGgml(ggufFile, config);
        return new WhisperTranscriptionService(model);
    }

    /**
     * Create from a local ONNX model directory.
     */
    public static WhisperTranscriptionService fromOnnx(File modelDir) throws IOException {
        return fromOnnx(modelDir, null);
    }

    /**
     * Create from a local ONNX model directory with explicit config.
     */
    public static WhisperTranscriptionService fromOnnx(File modelDir, WhisperConfig config) throws IOException {
        log.info("Loading Whisper model from ONNX dir: {}", modelDir);
        WhisperModel model = WhisperModel.fromOnnx(modelDir, config);
        return new WhisperTranscriptionService(model);
    }

    /**
     * Download and load a Whisper model.
     * Uses ~/.cache/dl4j-whisper-models for caching.
     */
    public static WhisperTranscriptionService fromDownload(WhisperModelSize size,
                                                            WhisperModelFormat format) throws IOException {
        log.info("Downloading Whisper model: size={}, format={}", size, format);
        WhisperModel model = WhisperModel.fromDownload(size, format);
        return new WhisperTranscriptionService(model);
    }

    /**
     * Transcribe an audio file via the unified {@link StreamingSpeechTranscriber} SPI
     * (handles >30s chunking, Whisper, Parakeet TDT, Conformer/Wav2Vec2 CTC, Moonshine).
     */
    public TranscriptionResult transcribe(Path audioFile) throws IOException {
        return transcribe(audioFile, null);
    }

    public TranscriptionResult transcribe(Path audioFile, String language) throws IOException {
        if (transcriber == null) {
            throw new IllegalStateException("Transcription service is closed");
        }
        try {
            TranscriptionRequest request = TranscriptionRequest.builder()
                    .audioFile(audioFile)
                    .language(language)
                    .timestamps(true)
                    .build();
            return transcriber.transcribe(request);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Transcription failed for " + audioFile, e);
        }
    }

    /**
     * Transcribe an audio file with timestamped segments.
     *
     * @param audioFile the audio file to transcribe (WAV, MP3, FLAC, etc.)
     * @param language  language code (e.g. "en") or null for auto-detect
     * @return transcription result with text and timestamped segments
     */
    public WhisperDecoderResult transcribe(File audioFile, String language) throws IOException {
        if (!audioFile.exists()) {
            throw new IOException("Audio file not found: " + audioFile);
        }
        if (model != null) {
            String lang = language != null ? language : "en";
            log.debug("Transcribing {} (language={})", audioFile.getName(), lang);
            return model.transcribe(audioFile, lang, "transcribe", true);
        }
        TranscriptionResult res = transcribe(audioFile.toPath(), language);
        java.util.List<WhisperDecoderResult.Segment> segs = new java.util.ArrayList<>();
        if (res.getSegments() != null) {
            for (var s : res.getSegments()) {
                segs.add(WhisperDecoderResult.Segment.builder()
                        .start(s.getStartSeconds())
                        .end(s.getEndSeconds())
                        .text(s.getText())
                        .tokens(s.getTokens())
                        .build());
            }
        }
        return WhisperDecoderResult.builder()
                .text(res.getText())
                .language(res.getLanguage())
                .segments(segs)
                .build();
    }

    /**
     * Transcribe an audio file with default language (English) and timestamps.
     */
    public WhisperDecoderResult transcribe(File audioFile) throws IOException {
        return transcribe(audioFile, null);
    }

    /**
     * Check if the model is loaded and ready.
     */
    public boolean isReady() {
        return transcriber != null && (model == null || model.getEncoder() != null);
    }

    @Override
    public void close() throws IOException {
        if (transcriber != null) {
            try {
                transcriber.close();
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("Error closing transcriber", e);
            } finally {
                transcriber = null;
                model = null;
            }
        }
    }
}
