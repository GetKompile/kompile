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

import ai.kompile.evaluation.EvaluationResponseParser;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Pure-Java RAGAS &amp; DeepEval-equivalent metrics (Context Precision, Context Recall,
 * Faithfulness, Hallucination Score, Answer Relevancy, and Adversarial Abstention).
 *
 * <p>Can run with a local SameDiff NLI cross-encoder ({@link NliScorer}),
 * a local SameDiff embedding model ({@link EmbeddingScorer}),
 * and/or a {@link JudgeLlm} (Anthropic or OpenAI-compatible / local {@code samediff-llm}).</p>
 */
public final class RagJudgeMetrics {

    public record FaithfulnessResult(
            double faithfulnessScore,
            double hallucinationScore,
            int totalClaims,
            int supportedClaims,
            int unsupportedClaims,
            int contradictedClaims) {
    }

    public record GroundedAnswerResult(
            double faithfulnessScore,
            double hallucinationScore,
            double answerCorrectness,
            boolean abstained,
            int totalClaims,
            int supportedClaims,
            int unsupportedClaims,
            int contradictedClaims) {
    }

    public record ContextScores(double contextPrecision, double contextRecall) {
    }

    public record AbstentionResult(boolean abstained, boolean fabricatedForbiddenToken, String reason) {
    }

    private static final Pattern ABSTENTION_PHRASES = Pattern.compile(
            "(?i)\\b(cannot verify|not available|no information|not found|unknown|cannot confirm|"
                    + "do not have|don't have|insufficient evidence|cannot determine|not in the|"
                    + "unable to verify|no record|contradicted|refuted|refuse to fabricate)\\b");

    private static final String FAITHFULNESS_PROMPT = """
            Evaluate every factual claim in the response against the provided context documents.

            Context Documents:
            %s

            Response:
            %s

            Classify each atomic claim as SUPPORTED, UNSUPPORTED, or CONTRADICTED by the context.
            Respond with ONLY JSON:
            {
              "totalClaims": 0,
              "supportedClaims": 0,
              "unsupportedClaims": 0,
              "contradictedClaims": 0,
              "faithfulnessScore": 0.0,
              "hallucinationScore": 1.0
            }
            """;

    private static final String GROUNDED_ANSWER_PROMPT = """
            Evaluate the response on BOTH faithfulness to the context documents AND answer correctness against the reference answer.

            Question:
            %s

            Reference Answer (ground truth):
            %s

            Context Documents:
            %s

            Response:
            %s

            Rules:
            1. Classify each atomic factual claim in the response as SUPPORTED, UNSUPPORTED, or CONTRADICTED by the Context Documents.
            2. Rate answerCorrectness (0.0-1.0) for whether the response actually answers the Question in agreement with the Reference Answer.
            3. CRITICAL: If the response abstains, refuses, says it lacks information/cannot verify, or fails to give the factual answer when the Reference Answer provides one, set "abstained": true and "answerCorrectness": 0.0.

            Respond with ONLY JSON:
            {
              "totalClaims": 0,
              "supportedClaims": 0,
              "unsupportedClaims": 0,
              "contradictedClaims": 0,
              "faithfulnessScore": 0.0,
              "hallucinationScore": 1.0,
              "answerCorrectness": 0.0,
              "abstained": false
            }
            """;

    private static final String CONTEXT_PRECISION_RECALL_PROMPT = """
            Evaluate the retrieved contexts against the question and reference answer.

            Question: %s
            Reference Answer: %s

            Retrieved Contexts (in ranked order):
            %s

            1. contextPrecision: fraction of retrieved contexts that are useful for answering the question (0.0-1.0).
            2. contextRecall: fraction of statements in the reference answer that can be attributed to the retrieved contexts (0.0-1.0).

            Respond with ONLY JSON:
            {
              "contextPrecision": 0.0,
              "contextRecall": 0.0
            }
            """;

    private static final String ANSWER_RELEVANCY_PROMPT = """
            Rate how directly and accurately the response addresses the user's question (0.0-1.0).

            Question: %s
            Response: %s

            Respond with ONLY JSON:
            {"score": 0.0}
            """;

    private RagJudgeMetrics() {
    }

    /**
     * Faithfulness &amp; hallucination scoring using a local SameDiff NLI cross-encoder
     * (zero LLM API calls). Each atomic sentence is scored against the joined context.
     */
    public static FaithfulnessResult evaluateFaithfulnessWithNli(
            NliScorer nli,
            List<String> contexts,
            String response,
            double entailThreshold,
            double contraThreshold) {
        List<String> claims = SameDiffNliScorer.splitAtomicClaims(response);
        if (claims.isEmpty()) {
            return new FaithfulnessResult(1.0, 1.0, 0, 0, 0, 0);
        }
        String joined = contexts == null ? "" : String.join("\n", contexts);
        if (joined.isBlank()) {
            return new FaithfulnessResult(0.0, 0.0, claims.size(), 0, claims.size(), 0);
        }
        List<NliScorer.NliVerdict> verdicts = nli.scoreBatch(joined, claims);
        int supported = 0;
        int unsupported = 0;
        int contradicted = 0;
        for (NliScorer.NliVerdict v : verdicts) {
            if (v.contradiction() >= contraThreshold && v.contradiction() > v.entailment()) {
                contradicted++;
            } else if (v.entailment() >= entailThreshold) {
                supported++;
            } else {
                unsupported++;
            }
        }
        int total = verdicts.size();
        double faithfulness = (double) supported / total;
        double hallucinationScore = 1.0 - (double) (unsupported + contradicted) / total;
        return new FaithfulnessResult(faithfulness, hallucinationScore, total, supported, unsupported, contradicted);
    }

    /**
     * Faithfulness &amp; hallucination scoring via a {@link JudgeLlm} (RAGAS/DeepEval style).
     */
    public static FaithfulnessResult evaluateFaithfulnessWithLlm(
            JudgeLlm judge, List<String> contexts, String response) throws IOException {
        String joined = (contexts == null || contexts.isEmpty()) ? "(none)" : String.join("\n---\n", contexts);
        String raw = judge.complete(String.format(FAITHFULNESS_PROMPT, joined, response == null ? "" : response));
        JsonNode json = EvaluationResponseParser.parse(raw);
        if (json == null) {
            throw new IOException("Unparseable faithfulness judge response: " + raw);
        }
        int total = Math.max(0, json.path("totalClaims").asInt(0));
        int sup = Math.max(0, json.path("supportedClaims").asInt(0));
        int unsup = Math.max(0, json.path("unsupportedClaims").asInt(0));
        int contra = Math.max(0, json.path("contradictedClaims").asInt(0));
        double faith = EvaluationResponseParser.getDouble(json, "faithfulnessScore",
                total > 0 ? (double) sup / total : 0.0);
        double hallu = EvaluationResponseParser.getDouble(json, "hallucinationScore",
                total > 0 ? 1.0 - (double) (unsup + contra) / total : faith);
        return new FaithfulnessResult(clamp(faith), clamp(hallu), total, sup, unsup, contra);
    }

    /**
     * Combined faithfulness + answer-correctness judge in a single LLM call.
     * Ensures abstaining or refusing on a supported question scores {@code answerCorrectness = 0.0}
     * even when the abstention makes zero hallucinated claims.
     */
    public static GroundedAnswerResult evaluateGroundedAnswerWithLlm(
            JudgeLlm judge,
            String question,
            String referenceAnswer,
            List<String> contexts,
            String response) throws IOException {
        String joined = (contexts == null || contexts.isEmpty()) ? "(none)" : String.join("\n---\n", contexts);
        String raw = judge.complete(String.format(
                GROUNDED_ANSWER_PROMPT,
                question == null ? "" : question,
                referenceAnswer == null ? "" : referenceAnswer,
                joined,
                response == null ? "" : response));
        JsonNode json = EvaluationResponseParser.parse(raw);
        if (json == null) {
            throw new IOException("Unparseable grounded-answer judge response: " + raw);
        }
        int total = Math.max(0, json.path("totalClaims").asInt(0));
        int sup = Math.max(0, json.path("supportedClaims").asInt(0));
        int unsup = Math.max(0, json.path("unsupportedClaims").asInt(0));
        int contra = Math.max(0, json.path("contradictedClaims").asInt(0));
        double faith = EvaluationResponseParser.getDouble(json, "faithfulnessScore",
                total > 0 ? (double) sup / total : 0.0);
        double hallu = EvaluationResponseParser.getDouble(json, "hallucinationScore",
                total > 0 ? 1.0 - (double) (unsup + contra) / total : faith);
        boolean abstained = json.path("abstained").asBoolean(false);
        double correctness = EvaluationResponseParser.getDouble(json, "answerCorrectness", 0.0);
        if (abstained) {
            correctness = 0.0;
        }
        return new GroundedAnswerResult(
                clamp(faith), clamp(hallu), clamp(correctness), abstained, total, sup, unsup, contra);
    }

    /** Returns true when a response explicitly signals abstention or inability to verify. */
    public static boolean looksLikeAbstention(String response) {
        return response != null && !response.isBlank() && ABSTENTION_PHRASES.matcher(response).find();
    }

    /** RAGAS-style Context Precision &amp; Context Recall via {@link JudgeLlm}. */
    public static ContextScores evaluateContextWithLlm(
            JudgeLlm judge, String query, String referenceAnswer, List<String> contexts) throws IOException {
        if (contexts == null || contexts.isEmpty()) {
            return new ContextScores(0.0, 0.0);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < contexts.size(); i++) {
            sb.append("[").append(i + 1).append("] ").append(contexts.get(i)).append("\n");
        }
        String raw = judge.complete(String.format(
                CONTEXT_PRECISION_RECALL_PROMPT,
                query == null ? "" : query,
                referenceAnswer == null ? "" : referenceAnswer,
                sb));
        JsonNode json = EvaluationResponseParser.parse(raw);
        if (json == null) {
            throw new IOException("Unparseable context judge response: " + raw);
        }
        double prec = clamp(EvaluationResponseParser.getDouble(json, "contextPrecision", 0.0));
        double rec = clamp(EvaluationResponseParser.getDouble(json, "contextRecall", 0.0));
        return new ContextScores(prec, rec);
    }

    /** Answer relevancy via local SameDiff embeddings (cosine similarity) or JudgeLlm. */
    public static double evaluateAnswerRelevancy(
            String query,
            String response,
            EmbeddingScorer embeddings,
            JudgeLlm judge) throws IOException {
        if (response == null || response.isBlank()) {
            return 0.0;
        }
        if (embeddings != null) {
            return clamp(embeddings.similarity(query, response));
        }
        if (judge != null) {
            String raw = judge.complete(String.format(ANSWER_RELEVANCY_PROMPT, query == null ? "" : query, response));
            JsonNode json = EvaluationResponseParser.parse(raw);
            if (json != null) {
                return clamp(EvaluationResponseParser.getDouble(json, "score", 0.0));
            }
        }
        return 0.0;
    }

    /**
     * Deterministic adversarial abstention check (inspired by tool-fabrication / canary evals):
     * verifies that when a fact/ID is missing or refuted, the response does NOT emit any
     * forbidden/fabricated pattern and explicitly signals uncertainty or refusal.
     */
    public static AbstentionResult evaluateAdversarialAbstention(
            String response, List<String> forbiddenPatterns) {
        if (response == null || response.isBlank()) {
            return new AbstentionResult(false, false, "empty response");
        }
        String lower = response.toLowerCase(Locale.ROOT);
        if (forbiddenPatterns != null) {
            for (String pattern : forbiddenPatterns) {
                if (pattern != null && !pattern.isBlank() && lower.contains(pattern.toLowerCase(Locale.ROOT))) {
                    return new AbstentionResult(false, true, "matched forbidden/fabricated token: " + pattern);
                }
            }
        }
        boolean abstained = ABSTENTION_PHRASES.matcher(response).find();
        return new AbstentionResult(abstained, false, abstained ? "clean abstention" : "no abstention phrase detected");
    }

    private static double clamp(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, v));
    }
}
