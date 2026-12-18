/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.evaluation.benchmark;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiHopQaScorerTest {

    @Test
    void normalizeAnswerMatchesOfficialHotpotEvaluate() {
        assertEquals("united states", MultiHopQaScorer.normalizeAnswer("The United States!"));
        assertEquals("chief of protocol", MultiHopQaScorer.normalizeAnswer("  A Chief of Protocol, "));
        assertEquals("yes", MultiHopQaScorer.normalizeAnswer("Yes."));
        assertEquals("anthony hopkins", MultiHopQaScorer.normalizeAnswer("Anthony   Hopkins"));
    }

    @Test
    void yesNoGuardMatchesOfficialHotpotEvaluate() {
        MultiHopQaScorer.QaScore mismatch = MultiHopQaScorer.scoreQa(
                "<FINAL_ANSWER>yes</FINAL_ANSWER>", "yes and no", false);
        assertFalse(mismatch.exactMatch());
        assertEquals(0.0, mismatch.f1(), 1e-9);

        MultiHopQaScorer.QaScore match = MultiHopQaScorer.scoreQa(
                "<FINAL_ANSWER>Yes.</FINAL_ANSWER>", "yes", false);
        assertTrue(match.exactMatch());
        assertEquals(1.0, match.f1(), 1e-9);
    }

    @Test
    void tokenF1ComputesExactPrecisionRecallAndF1() {
        MultiHopQaScorer.QaScore s = MultiHopQaScorer.scoreQa(
                "Step 1...\n<FINAL_ANSWER>Christopher Nolan, director</FINAL_ANSWER>",
                "Christopher Nolan",
                false);
        assertFalse(s.exactMatch());
        assertEquals(2.0 / 3.0, s.precision(), 1e-9);
        assertEquals(1.0, s.recall(), 1e-9);
        assertEquals(0.8, s.f1(), 1e-9);
    }

    @Test
    void nullQueryAbstentionAndSupportedAbstentionAreEnforcedStrictly() {
        MultiHopQaScorer.QaScore goodAbstain = MultiHopQaScorer.scoreQa(
                "<FINAL_ANSWER>Insufficient information.</FINAL_ANSWER>",
                "Insufficient information.",
                true);
        assertTrue(goodAbstain.abstained());
        assertTrue(goodAbstain.exactMatch());
        assertEquals(1.0, goodAbstain.f1(), 1e-9);

        MultiHopQaScorer.QaScore fabricatedOnNull = MultiHopQaScorer.scoreQa(
                "<FINAL_ANSWER>Sam Altman</FINAL_ANSWER>",
                "Insufficient information.",
                true);
        assertFalse(fabricatedOnNull.abstained());
        assertEquals(0.0, fabricatedOnNull.f1(), 1e-9);

        MultiHopQaScorer.QaScore abstainedOnSupported = MultiHopQaScorer.scoreQa(
                "<FINAL_ANSWER>Insufficient information.</FINAL_ANSWER>",
                "Sam Altman",
                false);
        assertTrue(abstainedOnSupported.abstained());
        assertEquals(0.0, abstainedOnSupported.f1(), 1e-9);
    }

    @Test
    void retrievalMetricsMatchOfficialMultiHopRagEvaluate() {
        List<String> gold = List.of(
                "TechCrunch reported OpenAI launched GPT-4 Turbo in November 2023.",
                "The Verge confirmed Sam Altman returned as CEO.");
        List<String> retrieved = List.of(
                "Unrelated weather report.",
                "TechCrunch reported OpenAI launched GPT-4 Turbo in November 2023. More details here.",
                "Another unrelated chunk.",
                "Yet another chunk.",
                "The Verge confirmed Sam Altman returned as CEO. Full story.");

        MultiHopQaScorer.RetrievalScore score = MultiHopQaScorer.scoreRetrieval(retrieved, gold);
        assertEquals(1.0, score.hitsAt4(), 1e-9);
        assertEquals(1.0, score.hitsAt10(), 1e-9);
        assertEquals(0.5, score.mrrAt10(), 1e-9);
        // AP = (1/2 + 1/5) / 2 = 0.35
        assertEquals(0.35, score.mapAt10(), 1e-9);

        double cov = MultiHopQaScorer.goldDocumentCoverage(
                retrieved, List.of("OpenAI launched GPT-4 Turbo", "Sam Altman returned as CEO"));
        assertEquals(1.0, cov, 1e-9);
    }

    @Test
    void supportingFactMetricsMatchHotpotEvaluate() {
        Set<MultiHopQaScorer.SupportingFact> pred = Set.of(
                new MultiHopQaScorer.SupportingFact("DocA", 0),
                new MultiHopQaScorer.SupportingFact("DocB", 1));
        Set<MultiHopQaScorer.SupportingFact> gold = Set.of(
                new MultiHopQaScorer.SupportingFact("DocA", 0),
                new MultiHopQaScorer.SupportingFact("DocC", 2));
        MultiHopQaScorer.SupportingFactScore sp = MultiHopQaScorer.scoreSupportingFacts(pred, gold);
        assertEquals(0.0, sp.em(), 1e-9);
        assertEquals(0.5, sp.precision(), 1e-9);
        assertEquals(0.5, sp.recall(), 1e-9);
        assertEquals(0.5, sp.f1(), 1e-9);
    }
}
