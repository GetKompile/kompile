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

import ai.kompile.modelmanager.registry.AudioSynthesisConfig;
import org.eclipse.deeplearning4j.audio.synthesis.Phonemizer;
import org.eclipse.deeplearning4j.audio.synthesis.PronunciationReplacer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * Shared phonemizer and cache-path resolution for Kokoro and Piper audio synthesis backends.
 */
final class AudioBackendSupport {

    private AudioBackendSupport() {
    }

    static Phonemizer resolvePhonemizer(AudioSynthesisConfig config) {
        String mode = config == null ? null : config.getPhonemizer();
        if (mode == null || mode.isBlank()) {
            return Phonemizer.passthrough();
        }
        String normalized = mode.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        String espeakBin = config.getEspeakExecutable();
        return switch (normalized) {
            case AudioSynthesisConfig.PHONEMIZER_PASSTHROUGH -> Phonemizer.passthrough();
            case AudioSynthesisConfig.PHONEMIZER_ESPEAK_NG ->
                    (espeakBin != null && !espeakBin.isBlank())
                            ? Phonemizer.espeakNg(espeakBin.trim())
                            : Phonemizer.espeakNg();
            case AudioSynthesisConfig.PHONEMIZER_ESPEAK_NG_IPA, "espeak_ng+ipa" ->
                    Phonemizer.withIpaOverrides((espeakBin != null && !espeakBin.isBlank())
                            ? Phonemizer.espeakNg(espeakBin.trim())
                            : Phonemizer.espeakNg());
            default -> throw new IllegalArgumentException(
                    "Unsupported audio_synthesis phonemizer '" + mode + "'; expected passthrough, espeak_ng, or espeak_ng_ipa");
        };
    }

    static PronunciationReplacer resolvePronunciationReplacer(AudioSynthesisConfig config, Path modelRoot) throws IOException {
        if (config == null) {
            return PronunciationReplacer.empty();
        }
        boolean caseSensitive = Boolean.TRUE.equals(config.getPronunciationCaseSensitive());
        PronunciationReplacer.ReplacementMode mode = PronunciationReplacer.parseMode(config.getPronunciationMode());
        PronunciationReplacer replacer = PronunciationReplacer.empty();
        String dictRel = config.getPronunciationDictionaryFile();
        if (dictRel != null && !dictRel.isBlank()) {
            Path dictPath = containedExisting(modelRoot, dictRel, "pronunciation dictionary file");
            replacer = PronunciationReplacer.fromFile(dictPath, caseSensitive, mode);
        }
        Map<String, String> inline = config.getPronunciationReplacements();
        if (inline != null && !inline.isEmpty()) {
            replacer = replacer.withOverrides(inline, caseSensitive, mode);
        }
        return replacer;
    }

    static Path containedExisting(Path root, String relative, String label) throws IOException {
        if (relative == null || relative.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        Path candidate = root.resolve(relative).normalize();
        if (!candidate.startsWith(root) || !Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(label + " does not exist inside model directory: " + relative);
        }
        Path real = candidate.toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!real.startsWith(root)) {
            throw new IOException(label + " escaped model directory");
        }
        return real;
    }

    static Path containedOptionalCache(Path root, String relative) throws IOException {
        if (relative == null || relative.isBlank()) {
            return null;
        }
        Path candidate = root.resolve(relative).normalize();
        if (!candidate.startsWith(root) || Files.isSymbolicLink(candidate)) {
            throw new IOException("graph_cache_file escaped model directory: " + relative);
        }
        Path parent = candidate.getParent();
        if (parent != null && Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
            Path realParent = parent.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!realParent.startsWith(root)) {
                throw new IOException("graph_cache_file parent escaped model directory: " + relative);
            }
        }
        return candidate;
    }
}
