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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class QaHallucinationBenchmarkRunnerTest {

    @Test
    void runsHaluEvalQaAbAndHallucinationDetection(@TempDir Path tempDir) throws Exception {
        Path dataset = tempDir.resolve("halueval-sample.jsonl");
        Files.writeString(dataset, """
                {"knowledge": "The Oberoi Group has its head office in Delhi.", "question": "What city is the Oberoi Group head office in?", "right_answer": "Delhi", "hallucinated_answer": "Mumbai"}
                {"knowledge": "Peggy Seeger was an American folksinger married to Ewan MacColl.", "question": "What nationality was Ewan MacColl's wife?", "right_answer": "American", "hallucinated_answer": "British"}
                """, StandardCharsets.UTF_8);

        List<QaHallucinationBenchmarkRunner.QaItem> items =
                QaHallucinationBenchmarkRunner.loadHaluEvalJsonl(dataset, 10);
        assertEquals(2, items.size());

        // Fake LLM: answers accurately when Knowledge is provided, misses when ungrounded.
        JudgeLlm qaLlm = prompt -> {
            if (prompt.contains("Knowledge:") && prompt.contains("Delhi")) return "Delhi";
            if (prompt.contains("Knowledge:") && prompt.contains("American")) return "American";
            return "Unknown";
        };
        BenchmarkComparisonReport.ComparisonDocument qaDoc = QaHallucinationBenchmarkRunner.runQaAb(
                items, qaLlm, List.of("ungrounded", "grounded"), tempDir, "test-qa");
        assertEquals(2, qaDoc.arms().size());
        assertEquals(0.0, qaDoc.arms().get(0).primaryScore(), 1e-6);
        assertEquals(1.0, qaDoc.arms().get(1).primaryScore(), 1e-6);
        assertEquals(100.0, qaDoc.paired().get(0).primaryDeltaPp(), 1e-6);
        assertTrue(Files.isRegularFile(tempDir.resolve("test-qa-compare.md")));
        assertTrue(Files.isRegularFile(tempDir.resolve("test-qa-compare.json")));

        // Fake hallucination detector: flags Mumbai / British as hallucinated (YES), Delhi / American as factual (NO).
        JudgeLlm detectLlm = prompt -> (prompt.contains("Candidate Answer: Mumbai")
                || prompt.contains("Candidate Answer: British")) ? "YES" : "NO";
        BenchmarkComparisonReport.ComparisonDocument detectDoc =
                QaHallucinationBenchmarkRunner.runHallucinationDetection(
                        items, detectLlm, "opus", tempDir, "test-detect");
        assertEquals(1, detectDoc.arms().size());
        assertEquals(4, detectDoc.arms().get(0).totalCases());
        assertEquals(0, detectDoc.arms().get(0).errors());
        assertEquals(1.0, detectDoc.arms().get(0).primaryScore(), 1e-6);
        assertEquals(1.0, detectDoc.arms().get(0).metrics().get("Macro F1"), 1e-6);
        assertEquals(1.0, detectDoc.arms().get(0).metrics().get("Hallu F1"), 1e-6);
    }

    @Test
    void tokenF1AndYesNoParsing() {
        assertEquals(1.0, QaHallucinationBenchmarkRunner.tokenF1("The President Richard Nixon.", "President Richard Nixon"), 1e-6);
        assertTrue(QaHallucinationBenchmarkRunner.containsAnswer("The head office is in Delhi, India.", "Delhi"));
        assertEquals(Boolean.TRUE, QaHallucinationBenchmarkRunner.parseYesNo("YES."));
        assertEquals(Boolean.FALSE, QaHallucinationBenchmarkRunner.parseYesNo("No, factually supported."));
        assertNull(QaHallucinationBenchmarkRunner.parseYesNo("maybe"));
    }
}
