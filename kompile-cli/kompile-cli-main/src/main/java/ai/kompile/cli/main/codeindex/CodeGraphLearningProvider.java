/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.codeindex;

import ai.kompile.cli.main.extensions.InstalledCliExtensions;

import java.nio.file.Path;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Runtime-optional SPI for running hybrid graph learning (KGE + FOL/PSL/MEBN)
 * over a projected code graph.
 *
 * <p>When the heavy local runtime companion is absent (or when
 * {@link InstalledCliExtensions#isRemoteOnlyMode()} is active), {@link #load()}
 * returns {@link Optional#empty()} so structural {@code code_graph} actions keep
 * working while {@code learn} reports an explicit {@code UNAVAILABLE} status
 * rather than failing to link or pretending learning is disabled.</p>
 */
public interface CodeGraphLearningProvider {

    record LearningSummary(
            String status,
            int entities,
            int relations,
            boolean kge,
            boolean folPsl,
            boolean mebn,
            int pslRules,
            int mebnFragments,
            int modelsTrained,
            int consensusRounds) {
    }

    LearningSummary run(Path graphPath, CodeGraphReasoningConfig config) throws Exception;

    LearningSummary runAutomatic(
            Path graphPath, CodeGraphReasoningConfig config, String provenanceTrigger) throws Exception;

    /**
     * Resolve the installed learning provider, or {@link Optional#empty()} when
     * running in remote-only harness mode or without the local runtime companion.
     */
    static Optional<CodeGraphLearningProvider> load() {
        if (!InstalledCliExtensions.isLocalRuntimePresent()) {
            return Optional.empty();
        }
        return ServiceLoader.load(CodeGraphLearningProvider.class).findFirst();
    }
}
