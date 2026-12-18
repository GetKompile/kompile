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

public class PronunciationReplacementStepRunnerFactory implements PipelineStepRunnerFactory, StepSchemaProvider {

    public static final String STEP_TYPE_NAME = "PRONUNCIATION_REPLACEMENT";

    @Override
    public PipelineStepRunner create() {
        return new PronunciationReplacementStepRunner();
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
                .description("Applies Piper/Kokoro pronunciation replacements (spoken-form text and inline [[IPA]] / /IPA/ overrides) before AUDIO_GENERATION.")
                .parameters(List.of(
                        ParameterSchema.builder().name("replacements").type(ValueType.OBJECT).description("Map of term -> spoken text or IPA override ('[[IPA]]' or '/IPA/'). Alias: pronunciationReplacements.").required(false).build(),
                        ParameterSchema.builder().name("dictionaryPath").type(ValueType.STRING).description("Optional JSON or TSV pronunciation dictionary file path. Alias: pronunciationDictionaryPath.").required(false).build(),
                        ParameterSchema.builder().name("caseSensitive").type(ValueType.BOOLEAN).description("Whether term matching is case-sensitive (default false).").defaultValue(false).required(false).build(),
                        ParameterSchema.builder().name("replacementMode").type(ValueType.STRING).description("How replacement values are interpreted: auto (default), ipa (always wrap as [[IPA]]), or text.").defaultValue("auto").required(false).build(),
                        ParameterSchema.builder().name("inputField").type(ValueType.STRING).description("Input Data field containing source text (default 'text').").defaultValue("text").required(false).build(),
                        ParameterSchema.builder().name("outputField").type(ValueType.STRING).description("Output Data field receiving rewritten text (default matches inputField).").defaultValue("text").required(false).build(),
                        ParameterSchema.builder().name("preserveOriginalText").type(ValueType.BOOLEAN).description("When true, stores pre-replacement text under 'original_text'.").defaultValue(false).required(false).build()
                ))
                .inputs(List.of(
                        ParameterSchema.builder().name("text").type(ValueType.STRING).description("Text to apply pronunciation replacements to (aliases: prompt, generated_text).").required(true).build(),
                        ParameterSchema.builder().name("pronunciation_replacements").type(ValueType.OBJECT).description("Optional per-request pronunciation replacement overrides (aliases: pronunciationReplacements, glossary).").required(false).build()
                ))
                .outputs(List.of(
                        ParameterSchema.builder().name("text").type(ValueType.STRING).description("Rewritten text with pronunciation replacements and Piper [[IPA]] overrides applied.").required(true).build()
                ))
                .build();
    }

    @Override
    public Optional<StepSchema> getSchema(String runnerClassName) {
        if (PronunciationReplacementStepRunner.class.getName().equals(runnerClassName)) {
            return Optional.of(getSchema());
        }
        return Optional.empty();
    }
}
