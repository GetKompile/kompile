/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import java.util.ArrayList;
import java.util.List;

/**
 * Functional interface for NLI cross-encoder scoring ({@code premise -> hypothesis}).
 * Implemented natively on SameDiff by {@link SameDiffNliScorer}.
 */
@FunctionalInterface
public interface NliScorer {

    /** Predicted NLI label distribution for a {@code (premise, hypothesis)} pair. */
    record NliVerdict(double entailment, double neutral, double contradiction) {
        public String label() {
            if (entailment >= contradiction && entailment >= neutral) {
                return "ENTAILMENT";
            }
            if (contradiction >= entailment && contradiction >= neutral) {
                return "CONTRADICTION";
            }
            return "NEUTRAL";
        }
    }

    NliVerdict score(String premise, String hypothesis);

    default List<NliVerdict> scoreBatch(String premise, List<String> hypotheses) {
        List<NliVerdict> out = new ArrayList<>(hypotheses.size());
        for (String h : hypotheses) {
            out.add(score(premise, h));
        }
        return out;
    }
}
