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
import ai.kompile.pipelines.framework.api.data.Data;
import org.eclipse.deeplearning4j.audio.synthesis.PronunciationReplacer;

import java.nio.file.Path;
import java.util.Map;

/**
 * Composable pipeline step that applies Piper / Kokoro pronunciation replacements (both
 * spoken-form text expansions and explicit Piper {@code [[IPA]]} / {@code /IPA/} phoneme
 * overrides) ahead of {@link AudioGenerationStepRunner} in a {@code SequencePipeline} or
 * {@code GraphPipeline}.
 *
 * <p>Preserves all non-text fields in the incoming {@link Data} (such as {@code voice},
 * {@code speaker}, {@code sid}, {@code speed}, {@code length_scale}, {@code stream}, and
 * {@code target_sample_rate_hz}) so downstream {@code AUDIO_GENERATION} steps stream seamlessly.</p>
 */
public class PronunciationReplacementStepRunner implements PipelineStepRunner {

    private PronunciationReplacer baseReplacer = PronunciationReplacer.empty();
    private String inputField = "text";
    private String outputField = "text";
    private boolean preserveOriginalField = false;
    private boolean initialized;

    @Override
    public void init(StepConfig stepConfig, Context context) throws Exception {
        Map<String, Object> params = (stepConfig != null && stepConfig.getParameters() != null)
                ? stepConfig.getParameters().toMap() : Map.of();
        this.inputField = MediaStepSupport.stringParam(params, "inputField", "text");
        this.outputField = MediaStepSupport.stringParam(params, "outputField", this.inputField);
        this.preserveOriginalField = MediaStepSupport.boolParam(params, "preserveOriginalText", false);

        boolean caseSensitive = MediaStepSupport.boolParam(params, "caseSensitive",
                MediaStepSupport.boolParam(params, "pronunciationCaseSensitive", false));
        PronunciationReplacer.ReplacementMode mode = PronunciationReplacer.parseMode(
                MediaStepSupport.stringParam(params, "replacementMode",
                        MediaStepSupport.stringParam(params, "pronunciationMode", "auto")));

        PronunciationReplacer replacer = PronunciationReplacer.empty();
        String dictPathStr = MediaStepSupport.stringParam(params, "dictionaryPath",
                MediaStepSupport.stringParam(params, "pronunciationDictionaryPath", null));
        if (dictPathStr != null) {
            replacer = PronunciationReplacer.fromFile(Path.of(dictPathStr).toAbsolutePath().normalize(),
                    caseSensitive, mode);
        }
        Object rawMap = params.containsKey("replacements")
                ? params.get("replacements")
                : params.get("pronunciationReplacements");
        Map<String, String> inline = extractStringMap(rawMap);
        if (!inline.isEmpty()) {
            replacer = replacer.withOverrides(inline, caseSensitive, mode);
        }
        this.baseReplacer = replacer;
        this.initialized = true;
    }

    @Override
    public Data exec(Data input, Context context) {
        if (!initialized) {
            throw new IllegalStateException("PronunciationReplacementStepRunner is not initialized");
        }
        Data out = input != null ? input.dup() : Data.empty();
        if (input != null && "describe".equalsIgnoreCase(MediaStepSupport.stringFromData(input, "action"))) {
            return out;
        }
        String text = MediaStepSupport.stringFromData(input, inputField, "text", "prompt", "generated_text");
        if (text == null) {
            return out;
        }
        if (preserveOriginalField) {
            out.put("original_text", text);
        }

        PronunciationReplacer effective = baseReplacer;
        if (input != null) {
            Object rawOverrides = input.has("pronunciationReplacements")
                    ? input.get("pronunciationReplacements")
                    : (input.has("pronunciation_replacements")
                            ? input.get("pronunciation_replacements")
                            : (input.has("glossary") ? input.get("glossary") : null));
            Map<String, String> overrides = extractStringMap(rawOverrides);
            if (!overrides.isEmpty()) {
                Boolean reqCase = MediaStepSupport.boolFromData(
                        input, "pronunciationCaseSensitive", "pronunciation_case_sensitive", "caseSensitive");
                String reqModeStr = MediaStepSupport.stringFromData(
                        input, "pronunciationMode", "pronunciation_mode", "replacementMode");
                boolean cs = reqCase != null ? reqCase : baseReplacer.isCaseSensitive();
                PronunciationReplacer.ReplacementMode mode = reqModeStr != null
                        ? PronunciationReplacer.parseMode(reqModeStr)
                        : baseReplacer.getMode();
                effective = baseReplacer.withOverrides(overrides, cs, mode);
            }
        }

        String replaced = effective.apply(text);
        out.put(outputField, replaced);
        if (!"text".equals(outputField) && !out.has("text")) {
            out.put("text", replaced);
        }
        return out;
    }

    private static Map<String, String> extractStringMap(Object raw) {
        if (raw instanceof Data data) {
            return PronunciationReplacer.extractMap(data.toMap());
        }
        return PronunciationReplacer.extractMap(raw);
    }

    @Override
    public boolean isInitialized() {
        return initialized;
    }

    @Override
    public void close() {
        initialized = false;
    }
}
