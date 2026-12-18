/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Parity tests for {@link OfficeQaScorer} against Databricks OfficeQA {@code reward.py} semantics. */
class OfficeQaScorerTest {

    @Test
    void extractsFinalAnswerXmlAndMatchesNumbersWithUnitsAndTolerance() {
        String pred = "Step 1: subtract 66,145 from 62,128 = -4,017.\n<FINAL_ANSWER>($4,017) million</FINAL_ANSWER>";
        assertEquals(1.0, OfficeQaScorer.scoreAnswer("-4017 million", pred, 0.00), 1e-6);

        // Relative tolerance check (1% vs 0%)
        assertEquals(0.0, OfficeQaScorer.scoreAnswer("-8.56%", "<FINAL_ANSWER>-8.60%</FINAL_ANSWER>", 0.00), 1e-6);
        assertEquals(1.0, OfficeQaScorer.scoreAnswer("-8.56%", "<FINAL_ANSWER>-8.60%</FINAL_ANSWER>", 0.01), 1e-6);

        // Explicit unit mismatch must fail
        assertEquals(0.0, OfficeQaScorer.scoreAnswer("543 million", "<FINAL_ANSWER>543 billion</FINAL_ANSWER>", 0.05), 1e-6);
        // Unitless prediction matching unit-annotated GT passes (reward.py behavior)
        assertEquals(1.0, OfficeQaScorer.scoreAnswer("543 million", "<FINAL_ANSWER>543</FINAL_ANSWER>", 0.00), 1e-6);
    }

    @Test
    void handlesHybridDateTextAndParentheticalAcronyms() {
        assertEquals(1.0, OfficeQaScorer.scoreAnswer("March 1953", "<FINAL_ANSWER>March 1953</FINAL_ANSWER>", 0.00), 1e-6);
        assertEquals(0.0, OfficeQaScorer.scoreAnswer("March 1953", "<FINAL_ANSWER>April 1953</FINAL_ANSWER>", 0.00), 1e-6);
        assertEquals(0.0, OfficeQaScorer.scoreAnswer("March 1953", "<FINAL_ANSWER>1953</FINAL_ANSWER>", 0.00), 1e-6);

        assertEquals(1.0, OfficeQaScorer.scoreAnswer(
                "Federal Old-Age and Survivors Insurance (OASI) Trust Fund",
                "<FINAL_ANSWER>Federal Old-Age and Survivors Insurance Trust Fund</FINAL_ANSWER>", 0.00), 1e-6);
    }

    @Test
    void handlesBracketedNumericListsAndDirectAnswerGuard() {
        assertEquals(1.0, OfficeQaScorer.scoreAnswer("[43848, 40626]", "<FINAL_ANSWER>[43,848, 40,626]</FINAL_ANSWER>", 0.00), 1e-6);
        assertEquals(0.0, OfficeQaScorer.scoreAnswer("[43848, 40626]", "<FINAL_ANSWER>[40626, 43848]</FINAL_ANSWER>", 0.00), 1e-6);
        // Segmentation edge case from reward.py docstring: [8,152,260] matches [8, 152260]
        assertEquals(1.0, OfficeQaScorer.scoreAnswer("[8, 152260]", "<FINAL_ANSWER>[8,152,260]</FINAL_ANSWER>", 0.00), 1e-6);

        // Direct answer guard rejects multi-line prose without FINAL_ANSWER tags
        assertEquals(0.0, OfficeQaScorer.scoreAnswer("62128 million", "Line 1\n62128 million", 0.00), 1e-6);
        // Unicode minus sign normalized
        assertEquals(1.0, OfficeQaScorer.scoreAnswer("-20763 million", "<FINAL_ANSWER>\u221220,763 million</FINAL_ANSWER>", 0.00), 1e-6);
        // Leading-dot decimals (e.g. FinQA ground truth ".2" vs "0.2%")
        assertEquals(1.0, OfficeQaScorer.scoreAnswer(".2", "<FINAL_ANSWER>0.2%</FINAL_ANSWER>", 0.00), 1e-6);
        // Explicit percent vs bare decimal ratio equivalence (e.g. ConvFinQA exe_ans -0.2105 vs -21.05%)
        assertEquals(1.0, OfficeQaScorer.scoreAnswer("-0.2105", "<FINAL_ANSWER>-21.05%</FINAL_ANSWER>", 0.01), 1e-6);
        assertEquals(1.0, OfficeQaScorer.scoreAnswer("0.1257", "<FINAL_ANSWER>12.57%</FINAL_ANSWER>", 0.01), 1e-6);
        assertEquals(1.0, OfficeQaScorer.scoreAnswer("12.57%", "<FINAL_ANSWER>0.1257</FINAL_ANSWER>", 0.01), 1e-6);
        // Smart typography (curly apostrophe) and trailing sentence period (e.g. TAT-QA verbatim SEC spans)
        assertEquals(1.0, OfficeQaScorer.scoreAnswer(
                "By comparison against country specific AA corporate indices, adjusted for duration of the obligation.",
                "<FINAL_ANSWER>By comparison against country specific AA corporate indices, adjusted for duration of the obligation</FINAL_ANSWER>",
                0.00), 1e-6);
        assertEquals(1.0, OfficeQaScorer.scoreAnswer(
                "depending on the contract\u2019s fee arrangement.",
                "<FINAL_ANSWER>depending on the contract's fee arrangement</FINAL_ANSWER>",
                0.00), 1e-6);
    }
}
