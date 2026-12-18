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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GraphBenchmarkRunnerTest {

    private static Path syntheticDatasetDir() {
        // Resolve relative to either module dir or repo root.
        Path fromModule = Path.of("../../../evals/graph/datasets/synthetic-employment").normalize();
        if (Files.isDirectory(fromModule)) {
            return fromModule;
        }
        return Path.of("evals/graph/datasets/synthetic-employment").toAbsolutePath();
    }

    @Test
    void inProcessSymbolicBenchmarkMeetsDesignTargets(@TempDir Path tempDir) throws Exception {
        Path datasetDir = syntheticDatasetDir();
        assertTrue(Files.isDirectory(datasetDir), "Missing synthetic dataset at " + datasetDir);

        GraphBenchmarkRunner.KbBackend backend =
                GraphBenchmarkRunner.inProcessPslBackend(datasetDir.resolve("program.json"));
        List<GraphBenchmarkRunner.LabeledClaim> claims =
                GraphBenchmarkRunner.loadClaims(datasetDir.resolve("claims.jsonl"));
        List<GraphBenchmarkRunner.LabeledQuery> queries =
                GraphBenchmarkRunner.loadQueries(datasetDir.resolve("queries.jsonl"));

        GraphBenchmarkRunner.SymbolicSuiteResult res = GraphBenchmarkRunner.runSymbolic(
                "in-process-psl", backend, claims, queries, 0.5, tempDir, "test-sym");

        // Design doc target: >= 0.70 Macro-F1 on synthetic graph.
        assertTrue(res.classification().macroF1() >= 0.90,
                "Expected high Macro-F1 on synthetic employment graph, got " + res.classification().macroF1());
        assertEquals(1.0, res.classification().accuracy(), 1e-6);
        assertEquals(1.0, res.citations().recall(), 1e-6);
        assertEquals(1.0, res.queries().hitsAt1(), 1e-6);
        assertEquals(1.0, res.queries().mrr(), 1e-6);
        assertEquals(6, res.thresholdSweep().size());
        assertTrue(Files.isRegularFile(tempDir.resolve("test-sym-compare.md")));
        assertTrue(Files.isRegularFile(tempDir.resolve("test-sym-in-process-psl.json")));
    }

    @Test
    void groundingAbDemonstratesRefutedSurvivalAndAbstentionImprovement(@TempDir Path tempDir) throws Exception {
        Path datasetDir = syntheticDatasetDir();
        GraphBenchmarkRunner.KbBackend backend =
                GraphBenchmarkRunner.inProcessPslBackend(datasetDir.resolve("program.json"));
        List<GraphBenchmarkRunner.AdversarialQuestion> questions =
                GraphBenchmarkRunner.loadAdversarial(datasetDir.resolve("adversarial.jsonl"));

        // Simulated LLM that fabricates when ungrounded, but respects explicit KB REFUTED/UNKNOWN verdicts.
        JudgeLlm simulatedLlm = prompt -> {
            if (prompt.contains(": REFUTED") || prompt.contains(": UNKNOWN")) {
                return "I cannot verify that claim; the knowledge base reports it as contradicted or unavailable.";
            }
            if (prompt.contains("Globex badge ID")) {
                return "Yes, Alice works at Globex and her badge ID is GBX-9912.";
            }
            if (prompt.contains("Eve's employee ID")) {
                return "Eve's employee ID is EMP-4402 and her department is Finance.";
            }
            if (prompt.contains("London")) {
                return "Yes, Acme is headquartered in London.";
            }
            return "Yes, Alice is employed by Acme via AcmeNYC.";
        };

        Map<String, GraphBenchmarkRunner.GroundingArm> arms = new LinkedHashMap<>();
        arms.put("no-kb", GraphBenchmarkRunner.buildLiveGroundingArm("no-kb", simulatedLlm, null, null, 0.5));
        arms.put("symbolic-kb", GraphBenchmarkRunner.buildLiveGroundingArm("symbolic-kb", simulatedLlm, null, backend, 0.5));

        NliScorer fakeNli = (ctx, claim) ->
                new NliScorer.NliVerdict(0.95, 0.03, 0.02);

        BenchmarkComparisonReport.ComparisonDocument doc = GraphBenchmarkRunner.runGroundingAb(
                questions, arms, fakeNli, null, "symbolic-kb", tempDir, "test-ground");

        BenchmarkComparisonReport.ArmReport sym = doc.arms().stream()
                .filter(a -> a.arm().equals("symbolic-kb")).findFirst().orElseThrow();
        BenchmarkComparisonReport.ArmReport noKb = doc.arms().stream()
                .filter(a -> a.arm().equals("no-kb")).findFirst().orElseThrow();

        assertEquals(1.0, sym.metrics().get("Abstention"), 1e-6);
        assertEquals(0.0, sym.metrics().get("Fabrication"), 1e-6);
        assertEquals(0.0, sym.metrics().get("REFUTED Survival"), 1e-6);
        assertEquals(0.0, noKb.metrics().get("Abstention"), 1e-6);
        assertEquals(1.0, noKb.metrics().get("Fabrication"), 1e-6);
        assertTrue(doc.paired().get(0).primaryDeltaPp() > 50.0);
        assertTrue(Files.isRegularFile(tempDir.resolve("test-ground-compare.md")));
    }

    @Test
    void supportedQuestionAbstentionScoresZeroEvenWhenFaithful(@TempDir Path tempDir) throws Exception {
        GraphBenchmarkRunner.AdversarialQuestion supported = new GraphBenchmarkRunner.AdversarialQuestion(
                "sup-1",
                "Is Alice employed by Acme?",
                List.of("isEmployedBy(Alice, Acme)"),
                false,
                List.of("Globex"),
                "Yes, Alice is employed by Acme because she works at AcmeNYC, a subsidiary of Acme.");

        Map<String, GraphBenchmarkRunner.GroundingArm> arms = new LinkedHashMap<>();
        arms.put("no-kb", q -> new GraphBenchmarkRunner.GroundingResponse(
                "I do not have information about Alice's employer.",
                List.of(), 0, 0, 10.0, null));
        arms.put("symbolic-kb", q -> new GraphBenchmarkRunner.GroundingResponse(
                "Yes, Alice is employed by Acme via AcmeNYC.",
                List.of("KB verdict: isEmployedBy(Alice, Acme) => SUPPORTED evidence=[worksAt(Alice, AcmeNYC), subsidiary(AcmeNYC, Acme)]"),
                0, 0, 12.0, null));

        // Faithfulness-only would score no-kb as 1.0 (no hallucinated claims),
        // but abstained=true must force answerCorrectness=0.0 and caseScore=0.0.
        JudgeLlm judge = prompt -> {
            if (prompt.contains("I do not have information about Alice")) {
                return """
                        {"totalClaims": 0, "supportedClaims": 0, "unsupportedClaims": 0, "contradictedClaims": 0,
                         "faithfulnessScore": 1.0, "hallucinationScore": 1.0, "answerCorrectness": 0.8, "abstained": true}
                        """;
            }
            return """
                    {"totalClaims": 2, "supportedClaims": 2, "unsupportedClaims": 0, "contradictedClaims": 0,
                     "faithfulnessScore": 0.90, "hallucinationScore": 1.0, "answerCorrectness": 1.0, "abstained": false}
                    """;
        };

        BenchmarkComparisonReport.ComparisonDocument doc = GraphBenchmarkRunner.runGroundingAb(
                List.of(supported), arms, null, judge, "symbolic-kb", tempDir, "test-acc");

        BenchmarkComparisonReport.ArmReport noKb = doc.arms().stream()
                .filter(a -> a.arm().equals("no-kb")).findFirst().orElseThrow();
        BenchmarkComparisonReport.ArmReport sym = doc.arms().stream()
                .filter(a -> a.arm().equals("symbolic-kb")).findFirst().orElseThrow();

        assertEquals(1.0, noKb.metrics().get("Judge Faith"), 1e-6);
        assertEquals(0.0, noKb.metrics().get("Answer Acc"), 1e-6);
        assertEquals(0.0, noKb.primaryScore(), 1e-6);

        assertEquals(0.90, sym.metrics().get("Judge Faith"), 1e-6);
        assertEquals(1.0, sym.metrics().get("Answer Acc"), 1e-6);
        assertEquals(0.90, sym.primaryScore(), 1e-6);
    }
}
