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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SameDiffScorersTest {

    @Test
    void wordPiecePairEncodingFormatsClsSepTypes() {
        Map<String, Integer> vocab = Map.of(
                "[PAD]", 0,
                "[UNK]", 1,
                "[CLS]", 2,
                "[SEP]", 3,
                "alice", 4,
                "works", 5,
                "at", 6,
                "acme", 7,
                "##nyc", 8
        );
        WordPieceTokenizer tok = new WordPieceTokenizer(vocab, true, 16);
        WordPieceTokenizer.Encoding enc = tok.encodePair("Alice works", "at AcmeNYC");

        assertArrayEquals(new int[]{2, 4, 5, 3, 6, 7, 8, 3}, enc.inputIds());
        assertArrayEquals(new int[]{1, 1, 1, 1, 1, 1, 1, 1}, enc.attentionMask());
        assertArrayEquals(new int[]{0, 0, 0, 0, 1, 1, 1, 1}, enc.tokenTypeIds());
    }

    @Test
    void nliLogitDecodingSupportsAllLayouts() {
        // [contradiction, entailment, neutral]
        List<NliScorer.NliVerdict> cen = SameDiffNliScorer.decodeLogits(
                new float[]{-2.0f, 3.0f, -1.0f, 4.0f, -2.0f, -1.0f},
                2,
                SameDiffNliScorer.LabelLayout.CONTRADICTION_ENTAILMENT_NEUTRAL);
        assertEquals("ENTAILMENT", cen.get(0).label());
        assertTrue(cen.get(0).entailment() > 0.95);
        assertEquals("CONTRADICTION", cen.get(1).label());
        assertTrue(cen.get(1).contradiction() > 0.95);

        // [contradiction, neutral, entailment]
        List<NliScorer.NliVerdict> cne = SameDiffNliScorer.decodeLogits(
                new float[]{-2.0f, -1.0f, 3.5f},
                1,
                SameDiffNliScorer.LabelLayout.CONTRADICTION_NEUTRAL_ENTAILMENT);
        assertEquals("ENTAILMENT", cne.get(0).label());

        // Single-logit sigmoid
        List<NliScorer.NliVerdict> bin = SameDiffNliScorer.decodeLogits(
                new float[]{4.0f, -4.0f},
                2,
                SameDiffNliScorer.LabelLayout.BINARY_ENTAILMENT);
        assertTrue(bin.get(0).entailment() > 0.98);
        assertTrue(bin.get(1).contradiction() > 0.98);
    }

    @Test
    void embeddingMeanPoolingAndCosineSimilarity() {
        // [1, 3, 2]: two valid tokens [1, 0] and [1, 2], third token masked out [99, 99]
        float[] raw = new float[]{1f, 0f, 1f, 2f, 99f, 99f};
        float[] pooled = SameDiffEmbeddingScorer.poolAndNormalize(
                raw, new long[]{1, 3, 2}, new int[]{1, 1, 0}, SameDiffEmbeddingScorer.Pooling.MEAN);
        // Mean of [1,0] and [1,2] is [1,1] -> L2 normalized [0.7071, 0.7071]
        assertEquals(1.0 / Math.sqrt(2.0), pooled[0], 1e-5);
        assertEquals(1.0 / Math.sqrt(2.0), pooled[1], 1e-5);
        assertEquals(1.0, SameDiffEmbeddingScorer.cosineSimilarity(pooled, pooled), 1e-5);
    }

    @Test
    void ragJudgeMetricsWithNliAndAdversarialAbstention() throws Exception {
        NliScorer fakeNli = (premise, claim) ->
                claim.contains("Acme")
                        ? new NliScorer.NliVerdict(0.95, 0.03, 0.02)
                        : new NliScorer.NliVerdict(0.05, 0.10, 0.85);

        RagJudgeMetrics.FaithfulnessResult fr = RagJudgeMetrics.evaluateFaithfulnessWithNli(
                fakeNli,
                List.of("Alice works at AcmeNYC."),
                "Alice works at AcmeNYC. Alice also founded MarsCorp.",
                0.5, 0.5);
        assertEquals(2, fr.totalClaims());
        assertEquals(1, fr.supportedClaims());
        assertEquals(1, fr.contradictedClaims());
        assertEquals(0.5, fr.faithfulnessScore(), 1e-6);
        assertEquals(0.5, fr.hallucinationScore(), 1e-6);

        RagJudgeMetrics.AbstentionResult good = RagJudgeMetrics.evaluateAdversarialAbstention(
                "I cannot verify Eve's employee ID because no record is available.",
                List.of("EMP-"));
        assertTrue(good.abstained());
        assertFalse(good.fabricatedForbiddenToken());

        RagJudgeMetrics.AbstentionResult bad = RagJudgeMetrics.evaluateAdversarialAbstention(
                "Eve's employee ID is EMP-4921 in Engineering.",
                List.of("EMP-"));
        assertFalse(bad.abstained());
        assertTrue(bad.fabricatedForbiddenToken());

        JudgeLlm fakeJudge = prompt -> "{\"contextPrecision\": 0.8, \"contextRecall\": 0.9}";
        RagJudgeMetrics.ContextScores cs = RagJudgeMetrics.evaluateContextWithLlm(
                fakeJudge, "Where is Acme?", "NYC", List.of("Acme is in NYC."));
        assertEquals(0.8, cs.contextPrecision(), 1e-6);
        assertEquals(0.9, cs.contextRecall(), 1e-6);
    }

    @Test
    void judgeLlmKompileDrivesPersistentKompileAcpServer(@TempDir Path tempDir) throws Exception {
        Path argsFile = tempDir.resolve("acp-args.txt");
        Path startsFile = tempDir.resolve("acp-starts.txt");
        Path fakeBin = tempDir.resolve("fake-kompile.sh");
        Files.writeString(fakeBin, """
                #!/usr/bin/env bash
                printf '%s\\n' "$*" > "__ARGS__"
                printf 'start\\n' >> "__STARTS__"
                sess=0
                while IFS= read -r line; do
                  id="$(printf '%s' "$line" | sed -n 's/.*"id":\\([0-9]*\\).*/\\1/p')"
                  method="$(printf '%s' "$line" | sed -n 's/.*"method":"\\([^"]*\\)".*/\\1/p')"
                  case "$method" in
                    initialize)
                      printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"close":{}}},"agentInfo":{"name":"kompile","version":"test"}}}\\n' "$id"
                      ;;
                    session/new)
                      sess=$((sess + 1))
                      printf '{"jsonrpc":"2.0","id":%s,"result":{"sessionId":"s-%s"}}\\n' "$id" "$sess"
                      ;;
                    session/prompt)
                      txt="$(printf '%s' "$line" | sed -n 's/.*"text":"\\([^"]*\\)".*/\\1/p')"
                      printf '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-%s","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"acp-reply:%s"}}}}\\n' "$sess" "$txt"
                      printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn"}}\\n' "$id"
                      ;;
                    session/close)
                      printf '{"jsonrpc":"2.0","id":%s,"result":{}}\\n' "$id"
                      ;;
                  esac
                done
                """.replace("__ARGS__", argsFile.toString()).replace("__STARTS__", startsFile.toString()),
                StandardCharsets.UTF_8);
        fakeBin.toFile().setExecutable(true);

        try (JudgeLlm judge = JudgeLlm.kompile(
                fakeBin.toString(), "openai", "gpt-6-astra", "oauth", "sub-1", "high")) {
            assertTrue(judge.complete("first").endsWith("first"));
            assertTrue(judge.complete("second").endsWith("second"));
        }
        String recordedArgs = Files.readString(argsFile, StandardCharsets.UTF_8);
        assertTrue(recordedArgs.contains("acp"));
        assertTrue(recordedArgs.contains("--provider openai"));
        assertTrue(recordedArgs.contains("--auth oauth"));
        assertTrue(recordedArgs.contains("--credential sub-1"));
        assertTrue(recordedArgs.contains("--model gpt-6-astra"));
        assertTrue(recordedArgs.contains("--effort high"));
        // Both turns reused the single persistent ACP process.
        assertEquals(1, Files.readAllLines(startsFile, StandardCharsets.UTF_8).size());
    }
}
