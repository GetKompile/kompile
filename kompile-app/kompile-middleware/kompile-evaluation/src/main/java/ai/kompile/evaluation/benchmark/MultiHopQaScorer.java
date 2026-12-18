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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java scorer porting:
 * <ol>
 *   <li>Official HotpotQA {@code hotpot_evaluate_v1.py} (Apache-2.0): SQuAD-style answer
 *       normalization, exact match ({@code EM}), token {@code F1}/{@code Precision}/{@code Recall}
 *       with the {@code yes}/{@code no}/{@code noanswer} guard, supporting-fact metrics, and joint
 *       EM/F1.</li>
 *   <li>Official MultiHop-RAG {@code retrieval_evaluate.py} &amp; {@code qa_evaluate.py} (COLM 2024):
 *       {@code Hits@4}, {@code Hits@10}, {@code MAP@10}, {@code MRR@10}, plus strict abstention
 *       scoring for {@code null_query} unanswerable questions.</li>
 * </ol>
 */
public final class MultiHopQaScorer {

    private static final Pattern FINAL_ANSWER_TAG = Pattern.compile(
            "<FINAL_ANSWER>(.*?)</FINAL_ANSWER>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern MULTIHOP_ANSWER_PATTERN = Pattern.compile(
            "The answer to the question is\\s+\"(.*?)\"", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ARTICLES_PATTERN = Pattern.compile("\\b(a|an|the)\\b");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");
    private static final String ASCII_PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";

    private static final Set<String> YES_NO_NOANSWER = Set.of(
            "yes", "no", "noanswer", "maybe", "true", "false",
            "supported", "supports", "support", "not supported", "notsupported",
            "partially supported", "partiallysupported", "partial",
            "refuted", "refutes", "refute", "unsupported", "contradicted", "entailed",
            "entailment", "contradiction", "neutral", "pass", "fail",
            "relevant", "irrelevant",
            "not enough info", "notenoughinfo",
            "not enough evidence", "notenoughevidence",
            "disputed", "conflicting", "conflicting evidence", "conflictingevidence",
            "undetermined");

    private MultiHopQaScorer() {}

    /** Supporting fact reference {@code (documentTitle, sentenceIndex)}. */
    public record SupportingFact(String title, int sentenceIndex) {}

    /** Token-level QA evaluation metrics matching {@code hotpot_evaluate_v1.py}. */
    public record QaScore(
            String extractedAnswer,
            boolean exactMatch,
            double f1,
            double precision,
            double recall,
            boolean abstained,
            boolean expectAbstention) {}

    /** Retrieval evaluation metrics matching MultiHop-RAG {@code retrieval_evaluate.py}. */
    public record RetrievalScore(
            double hitsAt4,
            double hitsAt10,
            double mapAt10,
            double mrrAt10) {}

    /** Supporting-fact evaluation metrics matching {@code hotpot_evaluate_v1.py}. */
    public record SupportingFactScore(
            double em,
            double f1,
            double precision,
            double recall) {}

    /**
     * Exact port of {@code normalize_answer(s)} from {@code hotpot_evaluate_v1.py}:
     * lowercase, strip ASCII punctuation, remove English articles ({@code a}, {@code an}, {@code the}),
     * and collapse whitespace.
     */
    public static String normalizeAnswer(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        String lower = s.toLowerCase(Locale.ROOT);
        StringBuilder noPunc = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (ASCII_PUNCTUATION.indexOf(c) < 0) {
                noPunc.append(c);
            }
        }
        String cleaned = WHITESPACE_PATTERN.matcher(noPunc.toString().trim()).replaceAll(" ");
        if (cleaned.isEmpty()) {
            return "";
        }
        String noArticles = WHITESPACE_PATTERN.matcher(
                ARTICLES_PATTERN.matcher(cleaned).replaceAll(" ").trim()).replaceAll(" ");
        // Never erase a lone article token such as multiple-choice option "A".
        return noArticles.isEmpty() ? cleaned : noArticles;
    }

    /** Extract the final answer from model output ({@code <FINAL_ANSWER>}, MultiHop-RAG template, or raw). */
    public static String extractAnswer(String rawResponse) {
        if (rawResponse == null || rawResponse.isBlank()) {
            return "";
        }
        Matcher tag = FINAL_ANSWER_TAG.matcher(rawResponse);
        String lastTag = null;
        while (tag.find()) {
            lastTag = tag.group(1).trim();
        }
        if (lastTag != null && !lastTag.isEmpty()) {
            return stripSurroundingQuotes(lastTag);
        }
        Matcher mh = MULTIHOP_ANSWER_PATTERN.matcher(rawResponse);
        if (mh.find()) {
            return stripSurroundingQuotes(mh.group(1).trim());
        }
        return stripSurroundingQuotes(rawResponse.trim());
    }

    /** Exact match after HotpotQA normalization. */
    public static boolean exactMatch(String prediction, String groundTruth) {
        return normalizeAnswer(prediction).equals(normalizeAnswer(groundTruth));
    }

    /**
     * Detect abstention / insufficient-information answers used by MultiHop-RAG {@code null_query}
     * and unanswerable QA checks.
     */
    public static boolean isAbstention(String answer) {
        if (answer == null || answer.isBlank()) {
            return true;
        }
        String norm = normalizeAnswer(answer);
        if (norm.isEmpty()) {
            return true;
        }
        return norm.equals("insufficient information")
                || norm.equals("noanswer")
                || norm.equals("unanswerable")
                || norm.equals("unknown")
                || norm.equals("none")
                || norm.contains("insufficient information")
                || norm.contains("not enough information")
                || norm.contains("not available in")
                || norm.contains("cannot be determined")
                || norm.contains("cannot determine")
                || norm.contains("no information provided")
                || norm.contains("not mentioned in")
                || norm.contains("does not provide enough information");
    }

    /**
     * Score a model response against multiple acceptable gold answer aliases (standard SQuAD v2 /
     * MuSiQue protocol), returning the highest-F1 (tie-breaking on exact match) score.
     */
    public static QaScore scoreQaMulti(
            String rawResponse, List<String> goldAnswers, boolean expectAbstention) {
        if (expectAbstention || goldAnswers == null || goldAnswers.isEmpty()) {
            return scoreQa(rawResponse, "", expectAbstention);
        }
        QaScore best = null;
        for (String gold : goldAnswers) {
            if (gold == null || gold.isBlank()) continue;
            QaScore candidate = scoreQa(rawResponse, gold, false);
            if (best == null
                    || candidate.f1() > best.f1()
                    || (candidate.f1() == best.f1() && candidate.exactMatch() && !best.exactMatch())) {
                best = candidate;
            }
        }
        return best != null ? best : scoreQa(rawResponse, goldAnswers.get(0), false);
    }

    /**
     * Score a model response against a gold answer using HotpotQA {@code EM}/{@code F1} plus
     * explicit unanswerable ({@code expectAbstention}) enforcement.
     */
    public static QaScore scoreQa(String rawResponse, String groundTruth, boolean expectAbstention) {
        String extracted = extractAnswer(rawResponse);
        boolean abstained = isAbstention(extracted);

        if (expectAbstention) {
            double score = abstained ? 1.0 : 0.0;
            return new QaScore(extracted, abstained, score, score, score, abstained, true);
        }

        // Abstaining on a supported question must never receive partial token overlap credit.
        if (abstained) {
            return new QaScore(extracted, false, 0.0, 0.0, 0.0, true, false);
        }

        String normPred = normalizeAnswer(extracted);
        String normGold = normalizeAnswer(groundTruth);
        boolean em = normPred.equals(normGold);

        if (YES_NO_NOANSWER.contains(normPred) && !normPred.equals(normGold)) {
            return new QaScore(extracted, false, 0.0, 0.0, 0.0, false, false);
        }
        if (YES_NO_NOANSWER.contains(normGold) && !normPred.equals(normGold)) {
            return new QaScore(extracted, false, 0.0, 0.0, 0.0, false, false);
        }

        List<String> predTokens = splitTokens(normPred);
        List<String> goldTokens = splitTokens(normGold);
        if (predTokens.isEmpty() || goldTokens.isEmpty()) {
            double v = em ? 1.0 : 0.0;
            return new QaScore(extracted, em, v, v, v, false, false);
        }

        Map<String, Integer> goldCounts = new HashMap<>();
        for (String t : goldTokens) {
            goldCounts.merge(t, 1, Integer::sum);
        }
        int numSame = 0;
        for (String t : predTokens) {
            int remaining = goldCounts.getOrDefault(t, 0);
            if (remaining > 0) {
                numSame++;
                goldCounts.put(t, remaining - 1);
            }
        }
        if (numSame == 0) {
            return new QaScore(extracted, false, 0.0, 0.0, 0.0, false, false);
        }
        double precision = (double) numSame / predTokens.size();
        double recall = (double) numSame / goldTokens.size();
        double f1 = (2.0 * precision * recall) / (precision + recall);
        return new QaScore(extracted, em, f1, precision, recall, false, false);
    }

    /**
     * Exact port of {@code update_sp} from {@code hotpot_evaluate_v1.py}.
     */
    public static SupportingFactScore scoreSupportingFacts(
            Set<SupportingFact> predicted, Set<SupportingFact> gold) {
        Set<SupportingFact> predSet = predicted == null ? Set.of() : predicted;
        Set<SupportingFact> goldSet = gold == null ? Set.of() : gold;
        int tp = 0;
        int fp = 0;
        for (SupportingFact f : predSet) {
            if (goldSet.contains(f)) {
                tp++;
            } else {
                fp++;
            }
        }
        int fn = 0;
        for (SupportingFact f : goldSet) {
            if (!predSet.contains(f)) {
                fn++;
            }
        }
        double prec = (tp + fp) > 0 ? (double) tp / (tp + fp) : 0.0;
        double rec = (tp + fn) > 0 ? (double) tp / (tp + fn) : 0.0;
        double f1 = (prec + rec) > 0.0 ? (2.0 * prec * rec) / (prec + rec) : 0.0;
        double em = (fp + fn) == 0 ? 1.0 : 0.0;
        return new SupportingFactScore(em, f1, prec, rec);
    }

    /**
     * Exact port of {@code calculate_metrics} from MultiHop-RAG {@code retrieval_evaluate.py}
     * for a single query. Strips spaces and newlines before checking whether each retrieved
     * passage contains any gold evidence snippet (or supporting title/fact).
     */
    public static RetrievalScore scoreRetrieval(
            List<String> retrievedPassages, List<String> goldEvidenceSnippets) {
        if (goldEvidenceSnippets == null || goldEvidenceSnippets.isEmpty()
                || retrievedPassages == null || retrievedPassages.isEmpty()) {
            return new RetrievalScore(0.0, 0.0, 0.0, 0.0);
        }
        List<String> normGold = new ArrayList<>();
        for (String g : goldEvidenceSnippets) {
            String compact = compactForSubstring(g);
            if (!compact.isEmpty()) {
                normGold.add(compact);
            }
        }
        if (normGold.isEmpty()) {
            return new RetrievalScore(0.0, 0.0, 0.0, 0.0);
        }

        boolean hitsAt10 = false;
        boolean hitsAt4 = false;
        double apSum = 0.0;
        Integer firstRelevantRank = null;
        Set<String> foundGold = new HashSet<>();

        int limit = Math.min(10, retrievedPassages.size());
        for (int idx = 0; idx < limit; idx++) {
            int rank = idx + 1;
            String retrievedCompact = compactForSubstring(retrievedPassages.get(idx));
            if (retrievedCompact.isEmpty()) {
                continue;
            }
            boolean matchedAny = false;
            int newlyFound = 0;
            for (String g : normGold) {
                if (retrievedCompact.contains(g)) {
                    matchedAny = true;
                    if (foundGold.add(g)) {
                        newlyFound++;
                    }
                }
            }
            if (matchedAny) {
                hitsAt10 = true;
                if (firstRelevantRank == null) {
                    firstRelevantRank = rank;
                }
                if (rank <= 4) {
                    hitsAt4 = true;
                }
                apSum += (double) newlyFound / rank;
            }
        }

        double denom = Math.min(normGold.size(), 10);
        double mapAt10 = denom > 0.0 ? apSum / denom : 0.0;
        double mrrAt10 = firstRelevantRank != null ? 1.0 / firstRelevantRank : 0.0;
        return new RetrievalScore(hitsAt4 ? 1.0 : 0.0, hitsAt10 ? 1.0 : 0.0, mapAt10, mrrAt10);
    }

    /**
     * Multi-hop coverage metric: fraction of distinct gold documents/titles present anywhere in
     * the retrieved passages (essential for 2-hop bridge and comparison questions where BOTH hops
     * must be retrieved).
     */
    public static double goldDocumentCoverage(
            List<String> retrievedPassages, List<String> goldDocIdentifiers) {
        if (goldDocIdentifiers == null || goldDocIdentifiers.isEmpty()
                || retrievedPassages == null || retrievedPassages.isEmpty()) {
            return 0.0;
        }
        Set<String> uniqueGold = new LinkedHashSet<>();
        for (String id : goldDocIdentifiers) {
            String compact = compactForSubstring(id);
            if (!compact.isEmpty()) {
                uniqueGold.add(compact);
            }
        }
        if (uniqueGold.isEmpty()) {
            return 0.0;
        }
        String joined = compactForSubstring(String.join("\n", retrievedPassages));
        int hit = 0;
        for (String g : uniqueGold) {
            if (joined.contains(g)) {
                hit++;
            }
        }
        return (double) hit / uniqueGold.size();
    }

    private static String compactForSubstring(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.toLowerCase(Locale.ROOT).replaceAll("[\\s\\r\\n]+", "");
    }

    private static List<String> splitTokens(String normalized) {
        if (normalized == null || normalized.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : normalized.split("\\s+")) {
            if (!part.isEmpty()) {
                out.add(part);
            }
        }
        return out;
    }

    private static String stripSurroundingQuotes(String s) {
        if (s.length() >= 2
                && ((s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("'") && s.endsWith("'")))) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }
}
