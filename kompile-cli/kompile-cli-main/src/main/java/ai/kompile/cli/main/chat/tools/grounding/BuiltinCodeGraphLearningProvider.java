/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.cli.main.codeindex.CodeGraphLearningProvider;
import ai.kompile.cli.main.codeindex.CodeGraphReasoningConfig;

import java.nio.file.Path;

/**
 * Built-in {@link CodeGraphLearningProvider} delegating to {@link CodeGraphLearningRunner}.
 */
public final class BuiltinCodeGraphLearningProvider implements CodeGraphLearningProvider {

    @Override
    public LearningSummary run(Path graphPath, CodeGraphReasoningConfig config) throws Exception {
        return toSummary(new CodeGraphLearningRunner().run(graphPath, config));
    }

    @Override
    public LearningSummary runAutomatic(
            Path graphPath, CodeGraphReasoningConfig config, String provenanceTrigger) throws Exception {
        return toSummary(new CodeGraphLearningRunner().runAutomatic(graphPath, config, provenanceTrigger));
    }

    private static LearningSummary toSummary(CodeGraphLearningRunner.LearningSummary s) {
        return new LearningSummary(
                s.status(),
                s.entities(),
                s.relations(),
                s.kge(),
                s.folPsl(),
                s.mebn(),
                s.pslRules(),
                s.mebnFragments(),
                s.modelsTrained(),
                s.consensusRounds());
    }
}
