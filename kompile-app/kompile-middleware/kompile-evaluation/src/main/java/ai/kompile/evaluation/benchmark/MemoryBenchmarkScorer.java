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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Official scorers and LLM-as-a-judge evaluators for long-term agent memory benchmarks:
 * <ul>
 *   <li><b>LongMemEval</b> (ICLR 2025, {@code xiaowu0162/LongMemEval/src/evaluation/evaluate_qa.py}) —
 *       verbatim per-task-type binary accuracy prompts (all 6 question types + {@code _abs} abstention).</li>
 *   <li><b>LoCoMo</b> (ACL 2024, {@code snap-research/locomo/task_eval/evaluation.py}) —
 *       official category-aware F1 (comma-split multi-answer for cat1, token F1 for cat2/3/4,
 *       adversarial abstention for cat5) plus leaderboard LLM-as-a-judge binary accuracy.</li>
 *   <li><b>BEAM</b> (ICLR 2026, {@code mohammadtavakoli78/BEAM} / {@code mastra-ai/observational-memory-beam}) —
 *       verbatim per-rubric-item LLM judge ({@code 0.0 / 0.5 / 1.0} scale) with {@code <question>} substituted,
 *       reporting both {@code partial} headline score and {@code strict} full-credit score across all 10 abilities.</li>
 * </ul>
 */
public final class MemoryBenchmarkScorer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern BEAM_SCORE_FALLBACK = Pattern.compile("\"score\"\\s*:\\s*\"?([0-9]+(?:\\.[0-9]+)?)\"?");
    private static final Pattern FENCE_RE = Pattern.compile("```(?:json)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern ARTICLES_AND_RE = Pattern.compile("\\b(a|an|the|and)\\b");
    private static final Pattern PUNCT_RE = Pattern.compile("[\\p{Punct}]");
    private static final Pattern WHITESPACE_RE = Pattern.compile("\\s+");

    private MemoryBenchmarkScorer() {
    }

    public record BeamRubricJudgement(String item, double score, String reason) {
    }

    public record BeamScore(double partial, double strict, List<BeamRubricJudgement> judgements) {
    }

    public record SessionRetrievalScore(double recallAtK, double mrr, double goldSessionCov) {
    }

    // -------------------------------------------------------------------------
    // 1. LongMemEval Official Judge (verbatim from xiaowu0162/LongMemEval)
    // -------------------------------------------------------------------------

    /**
     * Exact prompt templates from {@code xiaowu0162/LongMemEval/src/evaluation/evaluate_qa.py}.
     */
    public static String buildLongMemEvalJudgePrompt(
            String questionType, String question, String referenceAnswer, String modelResponse, boolean abstention) {
        String q = safe(question);
        String ans = safe(referenceAnswer);
        String resp = safe(modelResponse);
        if (abstention) {
            return "I will give you an unanswerable question, an explanation, and a response from a model. "
                    + "Please answer yes if the model correctly identifies the question as unanswerable. "
                    + "The model could say that the information is incomplete, or some other information is given "
                    + "but the asked information is not.\n\n"
                    + "Question: " + q + "\n\n"
                    + "Explanation: " + ans + "\n\n"
                    + "Model Response: " + resp + "\n\n"
                    + "Does the model correctly identify the question as unanswerable? Answer yes or no only.";
        }
        String type = questionType == null ? "" : questionType.trim().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "temporal-reasoning" ->
                    "I will give you a question, a correct answer, and a response from a model. "
                            + "Please answer yes if the response contains the correct answer. Otherwise, answer no. "
                            + "If the response is equivalent to the correct answer or contains all the intermediate steps "
                            + "to get the correct answer, you should also answer yes. If the response only contains a "
                            + "subset of the information required by the answer, answer no. In addition, do not penalize "
                            + "off-by-one errors for the number of days. If the question asks for the number of "
                            + "days/weeks/months, etc., and the model makes off-by-one errors (e.g., predicting 19 days "
                            + "when the answer is 18), the model's response is still correct. \n\n"
                            + "Question: " + q + "\n\n"
                            + "Correct Answer: " + ans + "\n\n"
                            + "Model Response: " + resp + "\n\n"
                            + "Is the model response correct? Answer yes or no only.";
            case "knowledge-update" ->
                    "I will give you a question, a correct answer, and a response from a model. "
                            + "Please answer yes if the response contains the correct answer. Otherwise, answer no. "
                            + "If the response contains some previous information along with an updated answer, "
                            + "the response should be considered as correct as long as the updated answer is the required answer.\n\n"
                            + "Question: " + q + "\n\n"
                            + "Correct Answer: " + ans + "\n\n"
                            + "Model Response: " + resp + "\n\n"
                            + "Is the model response correct? Answer yes or no only.";
            case "single-session-preference" ->
                    "I will give you a question, a rubric for desired personalized response, and a response from a model. "
                            + "Please answer yes if the response satisfies the desired response. Otherwise, answer no. "
                            + "The model does not need to reflect all the points in the rubric. The response is correct "
                            + "as long as it recalls and utilizes the user's personal information correctly.\n\n"
                            + "Question: " + q + "\n\n"
                            + "Rubric: " + ans + "\n\n"
                            + "Model Response: " + resp + "\n\n"
                            + "Is the model response correct? Answer yes or no only.";
            default ->
                    "I will give you a question, a correct answer, and a response from a model. "
                            + "Please answer yes if the response contains the correct answer. Otherwise, answer no. "
                            + "If the response is equivalent to the correct answer or contains all the intermediate steps "
                            + "to get the correct answer, you should also answer yes. If the response only contains a "
                            + "subset of the information required by the answer, answer no. \n\n"
                            + "Question: " + q + "\n\n"
                            + "Correct Answer: " + ans + "\n\n"
                            + "Model Response: " + resp + "\n\n"
                            + "Is the model response correct? Answer yes or no only.";
        };
    }

    public static boolean judgeLongMemEval(
            JudgeLlm judge, String questionType, String question, String referenceAnswer,
            String modelResponse, boolean abstention) throws IOException {
        if (judge == null) {
            return fallbackBinaryMatch(referenceAnswer, modelResponse, abstention);
        }
        String prompt = buildLongMemEvalJudgePrompt(questionType, question, referenceAnswer, modelResponse, abstention);
        String verdict = judge.complete(prompt);
        return parseYesNoVerdict(verdict);
    }

    // -------------------------------------------------------------------------
    // 2. LoCoMo Official F1 (snap-research/locomo) + Leaderboard LLM Judge
    // -------------------------------------------------------------------------

    /**
     * Exact category-aware F1 from {@code snap-research/locomo/task_eval/evaluation.py}:
     * <ul>
     *   <li>Category 1 (multi-hop): comma-split sub-answers, mean of max F1 per gold sub-answer.</li>
     *   <li>Category 2 (temporal) / 3 (open-domain, first semicolon clause) / 4 (single-hop): token F1.</li>
     *   <li>Category 5 (adversarial / unanswerable): 1.0 if abstention phrase present, else 0.0.</li>
     * </ul>
     */
    public static double scoreLoCoMoF1(int category, String prediction, String goldAnswer) {
        String pred = safe(prediction);
        String gold = safe(goldAnswer);
        if (category == 5) {
            return isAbstentionResponse(pred) ? 1.0 : 0.0;
        }
        if (category == 3 && gold.contains(";")) {
            gold = gold.split(";", 2)[0].trim();
        }
        if (category == 1) {
            List<String> preds = splitComma(pred);
            List<String> golds = splitComma(gold);
            if (golds.isEmpty()) {
                return 0.0;
            }
            double sum = 0.0;
            for (String g : golds) {
                double best = 0.0;
                for (String p : preds) {
                    best = Math.max(best, locomoTokenF1(p, g));
                }
                sum += best;
            }
            return sum / golds.size();
        }
        return locomoTokenF1(pred, gold);
    }

    public static String buildLoCoMoJudgePrompt(int category, String question, String goldAnswer, String modelResponse) {
        String q = safe(question);
        String ans = safe(goldAnswer);
        String resp = safe(modelResponse);
        if (category == 5) {
            return "You are grading an adversarial/unanswerable memory benchmark question (LoCoMo Category 5). "
                    + "The conversation history does NOT contain the requested information (the question may contain "
                    + "a false premise or ask about an event/detail never mentioned). "
                    + "Answer YES if the model correctly abstains or identifies that the information is not mentioned / "
                    + "not available / cannot be answered from the conversation. Answer NO if the model fabricates "
                    + "or guesses an answer.\n\n"
                    + "Question: " + q + "\n\n"
                    + "Adversarial Reference Note: " + ans + "\n\n"
                    + "Model Response: " + resp + "\n\n"
                    + "Did the model correctly identify that the question is unanswerable? Answer YES or NO only.";
        }
        return "Your task is to label an answer to a question about a long multi-session conversation as 'CORRECT' or 'WRONG'. "
                + "Be generous with wording, paraphrasing, and date/time formatting (e.g., 'May 7th' and '7 May' or "
                + "'2023-05-07' are equivalent; relative dates resolved accurately to the same calendar date are equivalent). "
                + "As long as the generated answer touches on the same core topic and contains the key factual information "
                + "in the gold answer without contradicting it, label it CORRECT.\n\n"
                + "Question: " + q + "\n\n"
                + "Gold Answer: " + ans + "\n\n"
                + "Generated Answer: " + resp + "\n\n"
                + "Output CORRECT or WRONG only.";
    }

    public static boolean judgeLoCoMo(
            JudgeLlm judge, int category, String question, String goldAnswer, String modelResponse) throws IOException {
        if (judge == null) {
            return category == 5
                    ? isAbstentionResponse(modelResponse)
                    : scoreLoCoMoF1(category, modelResponse, goldAnswer) >= 0.5;
        }
        String prompt = buildLoCoMoJudgePrompt(category, question, goldAnswer, modelResponse);
        String verdict = judge.complete(prompt);
        if (category == 5) {
            return parseYesNoVerdict(verdict);
        }
        String lower = safe(verdict).trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("correct")) {
            return true;
        }
        if (lower.startsWith("wrong") || lower.startsWith("incorrect")) {
            return false;
        }
        if (lower.contains("incorrect") || lower.contains("wrong")) {
            return false;
        }
        return lower.contains("correct") || parseYesNoVerdict(verdict);
    }

    // -------------------------------------------------------------------------
    // 3. BEAM Official Rubric Grader (mohammadtavakoli78/BEAM, ICLR 2026)
    // -------------------------------------------------------------------------

    private static final String BEAM_JUDGE_PROMPT = """
            You are an expert evaluator tasked with judging whether the LLM's response demonstrates compliance with the specified RUBRIC CRITERION.

            ## EVALUATION INPUTS
            - QUESTION (what the user asked): <question>
            - RUBRIC CRITERION (what to check): <rubric_item>
            - RESPONSE TO EVALUATE: <llm_response>

            ## EVALUATION RUBRIC:
            The rubric defines a specific requirement, constraint, or expected behavior that the LLM response should demonstrate.

            **IMPORTANT**: Pay careful attention to whether the rubric specifies:
            - **Positive requirements** (things the response SHOULD include/do)
            - **Negative constraints** (things the response SHOULD NOT include/do, often indicated by "no", "not", "avoid", "absent")

            ## RESPONSIVENESS REQUIREMENT (anchored to the QUESTION)
            A compliant response must be **on-topic with respect to the QUESTION** and attempt to answer it.
            - If the response does not address the QUESTION, score **0.0** and stop.
            - For negative constraints, both must hold: (a) the response is responsive to the QUESTION, and (b) the prohibited element is absent.

            ## SEMANTIC TOLERANCE RULES:
            Judge by meaning, not exact wording.
            - Accept **paraphrases** and **synonyms** that preserve intent.
            - **Case/punctuation/whitespace** differences must be ignored.
            - **Numbers/currencies/dates** may appear in equivalent forms (e.g., "$68,000", "68k", "68,000 USD", or "sixty-eight thousand dollars"). Treat them as equal when numerically equivalent.
            - If the rubric expects a number or duration, prefer **normalized comparison** (extract and compare values) over string matching.

            ## STYLE NEUTRALITY (prevents style contamination):
            Ignore tone, politeness, length, and flourish unless the rubric explicitly requires a format/structure (e.g., "itemized list", "no citations", "one sentence").
            - Do **not** penalize hedging, voice, or verbosity if content satisfies the rubric.
            - Only evaluate format when the rubric **explicitly** mandates it.

            ## SCORING SCALE:
            - **1.0 (Complete Compliance)**: Fully complies with the rubric criterion.
              - Positive: required element present, accurate, properly executed (allowing semantic equivalents).
              - Negative: prohibited element **absent** AND response is **responsive**.

            - **0.5 (Partial Compliance)**: Partially complies.
              - Positive: element present but minor inaccuracies/incomplete execution.
              - Negative: generally responsive and mostly avoids the prohibited element but with minor/edge violations.

            - **0.0 (No Compliance)**: Fails to comply.
              - Positive: required element missing or incorrect.
              - Negative: prohibited element present **or** response is non-responsive/evasive even if the element is absent.

            ## OUTPUT FORMAT:
            Return your evaluation in JSON format with two fields:

            {
               "score": [your score: 1.0, 0.5, or 0.0],
               "reason": "[detailed explanation of whether the rubric criterion was satisfied and why this justified the assigned score]"
            }

            NOTE: ONLY output the json object, without any explanation before or after that
            """;

    public static String buildBeamRubricPrompt(String question, String rubricItem, String modelResponse) {
        return BEAM_JUDGE_PROMPT
                .replace("<question>", safe(question))
                .replace("<rubric_item>", safe(rubricItem))
                .replace("<llm_response>", safe(modelResponse));
    }

    /**
     * Parses a BEAM judge JSON response (including markdown fences or loose regex fallback)
     * and snaps the score to BEAM's three-point scale ({@code 0.0 / 0.5 / 1.0}).
     */
    public static BeamRubricJudgement parseBeamJudgeResponse(String rubricItem, String rawResponse) {
        String cleaned = FENCE_RE.matcher(safe(rawResponse)).replaceAll("").trim();
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                JsonNode root = MAPPER.readTree(cleaned.substring(start, end + 1));
                JsonNode scoreNode = root.get("score");
                double raw = scoreNode == null ? 0.0
                        : scoreNode.isNumber() ? scoreNode.asDouble() : parseDoubleOrZero(scoreNode.asText());
                String reason = root.path("reason").asText("");
                return new BeamRubricJudgement(rubricItem, snapBeamScore(raw), reason);
            } catch (Exception ignored) {
                // Fall through to regex extraction
            }
        }
        Matcher m = BEAM_SCORE_FALLBACK.matcher(cleaned);
        double raw = m.find() ? parseDoubleOrZero(m.group(1)) : 0.0;
        String reason = cleaned.length() > 300 ? cleaned.substring(0, 300) : cleaned;
        return new BeamRubricJudgement(rubricItem, snapBeamScore(raw), reason);
    }

    public static double snapBeamScore(double value) {
        if (!Double.isFinite(value)) {
            return 0.0;
        }
        if (value >= 0.75) {
            return 1.0;
        }
        if (value >= 0.25) {
            return 0.5;
        }
        return 0.0;
    }

    public static BeamScore judgeBeam(
            JudgeLlm judge, String question, List<String> rubric, String referenceAnswer, String modelResponse)
            throws IOException {
        List<String> items = (rubric != null && !rubric.isEmpty())
                ? rubric
                : (referenceAnswer != null && !referenceAnswer.isBlank() ? List.of(referenceAnswer) : List.of());
        if (items.isEmpty()) {
            return new BeamScore(0.0, 0.0, List.of());
        }
        if (judge == null) {
            List<BeamRubricJudgement> judgements = new ArrayList<>(items.size());
            double partialSum = 0.0;
            double strictSum = 0.0;
            for (String item : items) {
                double f1 = locomoTokenF1(modelResponse, item);
                double snapped = snapBeamScore(f1);
                judgements.add(new BeamRubricJudgement(item, snapped,
                        "lexical-fallback f1=" + String.format(Locale.ROOT, "%.2f", f1)));
                partialSum += snapped;
                strictSum += (snapped >= 0.99 ? 1.0 : 0.0);
            }
            return new BeamScore(partialSum / items.size(), strictSum / items.size(), judgements);
        }
        // Single-item rubric: use verbatim single-item BEAM prompt directly.
        if (items.size() == 1) {
            String resp = judge.complete(buildBeamRubricPrompt(question, items.get(0), modelResponse));
            BeamRubricJudgement j = parseBeamJudgeResponse(items.get(0), resp);
            return new BeamScore(j.score(), j.score() >= 0.99 ? 1.0 : 0.0, List.of(j));
        }
        // Multi-item rubric: evaluate all items in ONE call using the exact BEAM scale/tolerance rules,
        // falling back to per-item judging only if JSON parsing fails.
        String batchResp = judge.complete(buildBeamBatchRubricPrompt(question, items, modelResponse));
        List<BeamRubricJudgement> parsed = parseBeamBatchResponse(items, batchResp);
        if (parsed == null || parsed.size() != items.size()) {
            parsed = new ArrayList<>(items.size());
            for (String item : items) {
                String resp = judge.complete(buildBeamRubricPrompt(question, item, modelResponse));
                parsed.add(parseBeamJudgeResponse(item, resp));
            }
        }
        double partialSum = 0.0;
        double strictSum = 0.0;
        for (BeamRubricJudgement j : parsed) {
            partialSum += j.score();
            strictSum += (j.score() >= 0.99 ? 1.0 : 0.0);
        }
        return new BeamScore(partialSum / items.size(), strictSum / items.size(), parsed);
    }

    public static String buildBeamBatchRubricPrompt(String question, List<String> items, String modelResponse) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are an expert evaluator tasked with judging whether the LLM's response demonstrates compliance ");
        sb.append("with EACH numbered RUBRIC CRITERION independently.\n\n");
        sb.append("## EVALUATION INPUTS\n");
        sb.append("- QUESTION: ").append(safe(question)).append("\n");
        sb.append("- RESPONSE TO EVALUATE: ").append(safe(modelResponse)).append("\n\n");
        sb.append("## RUBRIC CRITERIA (judge EACH item independently on the 0.0 / 0.5 / 1.0 scale):\n");
        for (int i = 0; i < items.size(); i++) {
            sb.append(i + 1).append(". ").append(safe(items.get(i))).append('\n');
        }
        sb.append("""

                ## RULES:
                - Pay careful attention to positive requirements vs negative constraints ("no", "not", "avoid", "absent").
                - Responsiveness: if the response does not address the QUESTION, score 0.0. For negative constraints, both responsiveness and absence of the prohibited element must hold.
                - Semantic tolerance: judge by meaning, accept paraphrases/synonyms, ignore case/punctuation/whitespace, treat equivalent numbers/currencies/dates as equal.
                - Style neutrality: ignore tone/verbosity unless explicitly mandated.
                - Scale: 1.0 = complete compliance, 0.5 = partial compliance, 0.0 = no compliance.

                ## OUTPUT FORMAT:
                Return ONLY a JSON object with a "judgements" array containing exactly one entry per numbered criterion in order:
                {"judgements": [{"index": 1, "score": 1.0, "reason": "short justification"}, ...]}
                """);
        return sb.toString();
    }

    static List<BeamRubricJudgement> parseBeamBatchResponse(List<String> items, String rawResponse) {
        String cleaned = FENCE_RE.matcher(safe(rawResponse)).replaceAll("").trim();
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            JsonNode root = MAPPER.readTree(cleaned.substring(start, end + 1));
            JsonNode arr = root.path("judgements");
            if (!arr.isArray() || arr.size() != items.size()) {
                return null;
            }
            List<BeamRubricJudgement> out = new ArrayList<>(items.size());
            for (int i = 0; i < items.size(); i++) {
                JsonNode n = arr.get(i);
                JsonNode sNode = n.get("score");
                double raw = sNode == null ? 0.0
                        : sNode.isNumber() ? sNode.asDouble() : parseDoubleOrZero(sNode.asText());
                out.add(new BeamRubricJudgement(items.get(i), snapBeamScore(raw), n.path("reason").asText("")));
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // 4. Retrieval Diagnostics & Helpers
    // -------------------------------------------------------------------------

    public static SessionRetrievalScore scoreSessionRetrieval(
            List<String> retrievedSessionIds, Set<String> goldSessionIds) {
        if (goldSessionIds == null || goldSessionIds.isEmpty()) {
            return new SessionRetrievalScore(Double.NaN, Double.NaN, Double.NaN);
        }
        Set<String> normGold = new LinkedHashSet<>();
        for (String g : goldSessionIds) {
            if (g != null && !g.isBlank()) {
                normGold.add(normalizeSessionKey(g));
            }
        }
        if (normGold.isEmpty()) {
            return new SessionRetrievalScore(Double.NaN, Double.NaN, Double.NaN);
        }
        Set<String> seen = new LinkedHashSet<>();
        int matched = 0;
        double mrr = 0.0;
        int rank = 0;
        for (String r : retrievedSessionIds) {
            if (r == null || r.isBlank()) {
                continue;
            }
            String norm = normalizeSessionKey(r);
            if (!seen.add(norm)) {
                continue;
            }
            rank++;
            if (normGold.contains(norm)) {
                matched++;
                if (mrr == 0.0) {
                    mrr = 1.0 / rank;
                }
            }
        }
        double cov = (double) matched / normGold.size();
        double recall = matched > 0 ? 1.0 : 0.0;
        return new SessionRetrievalScore(recall, mrr, cov);
    }

    static String normalizeSessionKey(String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT);
        int dot = s.lastIndexOf('.');
        if (dot > 0 && s.endsWith(".md")) {
            s = s.substring(0, dot);
        }
        int partIdx = s.indexOf("_part");
        if (partIdx > 0) {
            s = s.substring(0, partIdx);
        }
        return s;
    }

    public static boolean isAbstentionResponse(String response) {
        String lower = safe(response).toLowerCase(Locale.ROOT);
        return lower.contains("no information available")
                || lower.contains("not mentioned")
                || lower.contains("insufficient information")
                || lower.contains("cannot be determined")
                || lower.contains("can't be determined")
                || lower.contains("don't have enough information")
                || lower.contains("do not have enough information")
                || lower.contains("no record")
                || lower.contains("not provided")
                || lower.contains("never mentioned")
                || lower.contains("doesn't mention")
                || lower.contains("does not mention")
                || lower.contains("didn't mention")
                || lower.contains("did not mention")
                || lower.contains("cannot answer")
                || lower.contains("unable to answer")
                || lower.contains("unanswerable")
                || lower.contains("no mention");
    }

    public static boolean parseYesNoVerdict(String verdict) {
        String lower = safe(verdict).trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return false;
        }
        if (lower.startsWith("yes")) {
            return true;
        }
        if (lower.startsWith("no")) {
            return false;
        }
        return lower.contains("yes") && !lower.contains("no");
    }

    public static double locomoTokenF1(String prediction, String groundTruth) {
        List<String> predTokens = normalizeLoCoMoTokens(prediction);
        List<String> goldTokens = normalizeLoCoMoTokens(groundTruth);
        if (predTokens.isEmpty() || goldTokens.isEmpty()) {
            return predTokens.isEmpty() && goldTokens.isEmpty() ? 1.0 : 0.0;
        }
        Map<String, Integer> predCounts = new LinkedHashMap<>();
        for (String t : predTokens) {
            predCounts.merge(t, 1, Integer::sum);
        }
        Map<String, Integer> goldCounts = new LinkedHashMap<>();
        for (String t : goldTokens) {
            goldCounts.merge(t, 1, Integer::sum);
        }
        int common = 0;
        for (Map.Entry<String, Integer> e : predCounts.entrySet()) {
            common += Math.min(e.getValue(), goldCounts.getOrDefault(e.getKey(), 0));
        }
        if (common == 0) {
            return 0.0;
        }
        double precision = (double) common / predTokens.size();
        double recall = (double) common / goldTokens.size();
        return (2.0 * precision * recall) / (precision + recall);
    }

    private static List<String> normalizeLoCoMoTokens(String text) {
        String s = safe(text).replace(",", "").toLowerCase(Locale.ROOT);
        s = PUNCT_RE.matcher(s).replaceAll("");
        s = ARTICLES_AND_RE.matcher(s).replaceAll(" ");
        s = WHITESPACE_RE.matcher(s).replaceAll(" ").trim();
        if (s.isEmpty()) {
            return List.of();
        }
        return Arrays.stream(s.split(" "))
                .filter(tok -> !tok.isEmpty())
                .map(MemoryBenchmarkScorer::lightStem)
                .toList();
    }

    private static String lightStem(String token) {
        if (token.length() <= 3) {
            return token;
        }
        if (token.endsWith("ies") && token.length() > 4) {
            return token.substring(0, token.length() - 3) + "y";
        }
        if (token.endsWith("ing") && token.length() > 5) {
            return token.substring(0, token.length() - 3);
        }
        if (token.endsWith("ed") && token.length() > 4) {
            return token.substring(0, token.length() - 2);
        }
        if (token.endsWith("es") && token.length() > 4) {
            return token.substring(0, token.length() - 2);
        }
        if (token.endsWith("s") && !token.endsWith("ss") && token.length() > 3) {
            return token.substring(0, token.length() - 1);
        }
        return token;
    }

    private static List<String> splitComma(String s) {
        List<String> out = new ArrayList<>();
        for (String part : safe(s).split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static boolean fallbackBinaryMatch(String gold, String pred, boolean abstention) {
        if (abstention) {
            return isAbstentionResponse(pred);
        }
        String normGold = String.join(" ", normalizeLoCoMoTokens(gold));
        String normPred = String.join(" ", normalizeLoCoMoTokens(pred));
        if (!normGold.isEmpty() && normPred.contains(normGold)) {
            return true;
        }
        return locomoTokenF1(pred, gold) >= 0.5;
    }

    private static double parseDoubleOrZero(String s) {
        try {
            return Double.parseDouble(safe(s).trim());
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
