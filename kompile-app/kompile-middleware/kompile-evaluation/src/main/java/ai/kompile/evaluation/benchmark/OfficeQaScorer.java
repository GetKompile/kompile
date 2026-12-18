/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Pure-Java port of Databricks OfficeQA reward.py (Apache-2.0):
 * https://github.com/databricks/officeqa/blob/main/reward.py
 */
package ai.kompile.evaluation.benchmark;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java implementation of the official Databricks OfficeQA {@code reward.py} scorer.
 *
 * <p>Supports XML {@code <FINAL_ANSWER>...</FINAL_ANSWER>} extraction, direct-answer-only guards,
 * accounting negative parentheses {@code ($4,017)}, currency symbols, thousands-separated numbers,
 * scale units ({@code thousand}/{@code million}/{@code billion}/{@code trillion}),
 * year-filtering, hybrid date/text+number answers, ordered bracketed numeric lists,
 * multi-number answers, and relative error tolerance sweeps (0%, 1%, 5%).</p>
 */
public final class OfficeQaScorer {

    public record NumberWithContext(double value, String context, boolean hasPercent, boolean negative) { }

    public record ExtractedFinalAnswer(String finalAnswer, String reasoningBefore) { }

    public record MatchOutcome(boolean correct, String rationale) { }

    public record ScoreResult(double score, boolean correct, String extractedAnswer, String rationale) { }

    private static final String CURRENCY_SYMBOLS = "$£€¥₹¢₩₽";
    private static final String NUMBER_BODY = "\\d{1,3}(?:,\\d{3})*(?:\\.\\d+)?|\\d+(?:\\.\\d+)?|\\.\\d+";
    private static final Pattern ACCOUNTING_NEG_RE = Pattern.compile(
            "\\(\\s*([" + Pattern.quote(CURRENCY_SYMBOLS) + "])?\\s*(" + NUMBER_BODY + ")\\s*\\)");
    private static final Pattern CURRENCY_STRIP_RE = Pattern.compile("[" + Pattern.quote(CURRENCY_SYMBOLS) + "]");
    private static final Pattern VALID_THOUSANDS_RE = Pattern.compile(
            "(?<![\\d.])\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?(?!\\d)");
    private static final Pattern NUMBER_TOKEN_RE = Pattern.compile("-?(?:\\d+\\.?\\d*|\\.\\d+)%?");
    private static final Pattern LIST_NUMBER_RE = Pattern.compile(
            "-?(?:\\d{1,3}(?:,\\d{3})+|\\d+|\\.\\d+)(?:\\.\\d+)?%?");
    private static final Pattern BRACKETED_LIST_RE = Pattern.compile("\\[([^\\[\\]]+)]");
    private static final Pattern COMMA_SPACE_RE = Pattern.compile("\\s,|,\s");
    private static final Pattern DIGIT_RE = Pattern.compile("\\d");
    private static final Pattern INLINE_MARKUP_RE = Pattern.compile("<[^>]*>");
    private static final Pattern PARENS_RE = Pattern.compile("\\([^)]*\\)");
    private static final Pattern NON_WORD_SPACE_RE = Pattern.compile("[^\\p{L}\\p{N}_\\s]");
    private static final Pattern WHITESPACE_RE = Pattern.compile("\\s+");
    private static final Pattern FINAL_ANSWER_XML_RE = Pattern.compile(
            "<FINAL_ANSWER>\\s*(.*?)\\s*</FINAL_ANSWER>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    private static final Pattern TRILLION_RE = Pattern.compile("\\btrillions?\\b");
    private static final Pattern BILLION_RE = Pattern.compile("\\bbillions?\\b|\\bb\\b");
    private static final Pattern MILLION_RE = Pattern.compile("\\bmillions?\\b|\\bm\\b");
    private static final Pattern THOUSAND_RE = Pattern.compile("\\bthousands?\\b|\\bk\\b");

    private static final List<Pattern> UNIT_WORD_PATTERNS = List.of(
            Pattern.compile("\\btrillion\\b"), Pattern.compile("\\btrillions\\b"),
            Pattern.compile("\\bbillion\\b"), Pattern.compile("\\bbillions\\b"),
            Pattern.compile("\\bmillion\\b"), Pattern.compile("\\bmillions\\b"),
            Pattern.compile("\\bthousand\\b"), Pattern.compile("\\bthousands\\b"),
            Pattern.compile("\\bhundred\\b"), Pattern.compile("\\bhundreds\\b"),
            Pattern.compile("\\bpercent\\b"), Pattern.compile("\\bpercentage\\b"));

    private OfficeQaScorer() { }

    /** Score a model output against OfficeQA ground truth (1.0 if correct within tolerance, else 0.0). */
    public static double scoreAnswer(String groundTruth, String predicted, double tolerance) {
        return scoreDetailed(groundTruth, predicted, tolerance).score();
    }

    /** Detailed scoring result matching Databricks {@code reward.py:score_answer}. */
    public static ScoreResult scoreDetailed(String groundTruth, String predicted, double tolerance) {
        if (groundTruth == null || groundTruth.isBlank()) {
            return new ScoreResult(0.0, false, "", "Ground truth is empty");
        }
        String extracted;
        try {
            extracted = extractFinalAnswerFromXml(predicted).finalAnswer();
        } catch (RuntimeException e) {
            return new ScoreResult(0.0, false, "", "XML extraction error: " + e.getMessage());
        }
        try {
            MatchOutcome direct = isDirectAnswerOnly(groundTruth, extracted);
            if (!direct.correct()) {
                return new ScoreResult(0.0, false, extracted, direct.rationale());
            }
            MatchOutcome match = fuzzyMatchAnswer(groundTruth, extracted, tolerance);
            return new ScoreResult(match.correct() ? 1.0 : 0.0, match.correct(), extracted, match.rationale());
        } catch (RuntimeException e) {
            return new ScoreResult(0.0, false, extracted, "Scoring error: " + e.getMessage());
        }
    }

    public static String normalizeText(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("Cannot normalize empty or null text");
        }
        String normalized = text.replace('\u2212', '-');
        return WHITESPACE_RE.matcher(normalized).replaceAll(" ").trim();
    }

    static String normalizeNumericFormatting(String text) {
        Matcher m = ACCOUNTING_NEG_RE.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String currency = m.group(1);
            String number = m.group(2);
            double parsed = Double.parseDouble(number.replace(",", ""));
            if (currency == null && isLikelyYear(parsed)) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement("-" + number));
            }
        }
        m.appendTail(sb);
        return CURRENCY_STRIP_RE.matcher(sb.toString()).replaceAll("");
    }

    public static List<NumberWithContext> extractNumbersWithContext(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("Cannot extract numbers from empty text");
        }
        String norm = normalizeNumericFormatting(normalizeText(text));
        Matcher km = VALID_THOUSANDS_RE.matcher(norm);
        StringBuffer noCommasBuf = new StringBuffer();
        while (km.find()) {
            km.appendReplacement(noCommasBuf, Matcher.quoteReplacement(km.group().replace(",", "")));
        }
        km.appendTail(noCommasBuf);
        String noCommas = noCommasBuf.toString();

        List<NumberWithContext> out = new ArrayList<>();
        Matcher nm = NUMBER_TOKEN_RE.matcher(noCommas);
        while (nm.find()) {
            String matched = nm.group();
            if (matched.isEmpty() || "-".equals(matched)) continue;
            boolean hasPercent = matched.endsWith("%");
            String numText = hasPercent ? matched.substring(0, matched.length() - 1) : matched;
            boolean isNeg = numText.startsWith("-");
            double num = Double.parseDouble(numText);
            int start = Math.max(0, nm.start() - 20);
            int end = Math.min(noCommas.length(), nm.end() + 20);
            String ctx = noCommas.substring(start, end).toLowerCase(Locale.ROOT);
            out.add(new NumberWithContext(num, ctx, hasPercent, isNeg));
        }
        return out;
    }

    public static ExtractedFinalAnswer extractFinalAnswerFromXml(String text) {
        if (text == null || text.isEmpty()) {
            return new ExtractedFinalAnswer("", null);
        }
        Matcher m = FINAL_ANSWER_XML_RE.matcher(text);
        int lastStart = -1;
        String lastBody = null;
        while (m.find()) {
            lastStart = m.start();
            lastBody = m.group(1).trim();
        }
        if (lastBody != null) {
            String before = text.substring(0, lastStart).trim();
            return new ExtractedFinalAnswer(lastBody, before.isEmpty() ? null : before);
        }
        return new ExtractedFinalAnswer(text, null);
    }

    public static String detectUnitInContext(String context) {
        if (context == null || context.isEmpty()) return null;
        String lower = context.toLowerCase(Locale.ROOT);
        if (TRILLION_RE.matcher(lower).find()) return "trillion";
        if (BILLION_RE.matcher(lower).find()) return "billion";
        if (MILLION_RE.matcher(lower).find()) return "million";
        if (THOUSAND_RE.matcher(lower).find()) return "thousand";
        return null;
    }

    static boolean unitsCompatible(String gtUnit, String predUnit) {
        return gtUnit == null || predUnit == null || gtUnit.equals(predUnit);
    }

    private static boolean isPercentContext(String context) {
        if (context == null || context.isEmpty()) return false;
        String lower = context.toLowerCase(Locale.ROOT);
        return lower.contains("%") || lower.contains("percent");
    }

    static boolean isLikelyYear(double num) {
        return num >= 1900.0 && num <= 2100.0 && num == Math.rint(num);
    }

    private record TextCheck(boolean hasText, String cleaned) { }

    private static TextCheck hasSignificantText(String text) {
        if (text == null || text.isEmpty()) {
            return new TextCheck(false, "");
        }
        String cleaned = normalizeText(text).toLowerCase(Locale.ROOT);
        cleaned = NUMBER_TOKEN_RE.matcher(cleaned).replaceAll("");
        cleaned = cleaned.replace(",", "").replace("%", "");
        for (Pattern p : UNIT_WORD_PATTERNS) {
            cleaned = p.matcher(cleaned).replaceAll("");
        }
        cleaned = NON_WORD_SPACE_RE.matcher(cleaned).replaceAll(" ");
        cleaned = WHITESPACE_RE.matcher(cleaned).replaceAll(" ").trim();
        return new TextCheck(cleaned.length() >= 2, cleaned);
    }

    private static MatchOutcome checkTextOverlap(String gtText, String predText) {
        if (gtText == null || gtText.isEmpty() || predText == null || predText.isEmpty()) {
            return new MatchOutcome(false, "Empty text in comparison");
        }
        TextCheck gt = hasSignificantText(gtText);
        TextCheck pred = hasSignificantText(predText);
        if (!gt.hasText()) {
            return new MatchOutcome(true, "GT is purely numeric, text check not required");
        }
        if (!pred.hasText()) {
            return new MatchOutcome(false, "GT has text '" + gt.cleaned() + "' but prediction is purely numeric");
        }
        if (pred.cleaned().contains(gt.cleaned())) {
            return new MatchOutcome(true, "Text overlap: '" + gt.cleaned() + "' found in prediction");
        }
        if (gt.cleaned().contains(pred.cleaned())) {
            return new MatchOutcome(true, "Text overlap: prediction text '" + pred.cleaned() + "' matches GT");
        }
        return new MatchOutcome(false, "Text mismatch: GT='" + gt.cleaned() + "', Pred='" + pred.cleaned() + "'");
    }

    private static String singleBracketedListBody(String text) {
        String stripped = normalizeText(text);
        Matcher m = BRACKETED_LIST_RE.matcher(stripped);
        int count = 0;
        int start = -1;
        int end = -1;
        String body = null;
        while (m.find()) {
            count++;
            start = m.start();
            end = m.end();
            body = m.group(1);
        }
        if (count != 1) return null;
        String outside = (stripped.substring(0, start) + stripped.substring(end)).trim();
        if (DIGIT_RE.matcher(outside).find()) return null;
        return body;
    }

    private static Double parseNumericListItem(String rawItem) {
        String item = rawItem.trim();
        if (item.isEmpty()) return null;
        if (item.contains(",") && COMMA_SPACE_RE.matcher(item).find()) return null;
        item = normalizeNumericFormatting(normalizeText(item));
        if (!LIST_NUMBER_RE.matcher(item).matches()) return null;
        String cleaned = item.endsWith("%") ? item.substring(0, item.length() - 1) : item;
        return Double.parseDouble(cleaned.replace(",", ""));
    }

    private static List<List<Double>> segmentNumericListValues(String text, int expectedLen) {
        if (expectedLen < 2) return List.of();
        String body = singleBracketedListBody(text);
        if (body == null) body = normalizeText(text);

        List<int[]> spans = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < body.length(); i++) {
            if (body.charAt(i) == ',') {
                spans.add(new int[]{start, i});
                start = i + 1;
            }
        }
        spans.add(new int[]{start, body.length()});
        if (spans.size() < expectedLen) return List.of();

        Map<Long, List<List<Double>>> memo = new HashMap<>();
        List<List<Double>> raw = dfsSegment(body, spans, 0, expectedLen, memo);
        Set<List<Double>> dedup = new LinkedHashSet<>(raw);
        return new ArrayList<>(dedup);
    }

    private static List<List<Double>> dfsSegment(
            String body, List<int[]> spans, int chunkIndex, int remaining, Map<Long, List<List<Double>>> memo) {
        long key = (((long) chunkIndex) << 32) | (remaining & 0xffffffffL);
        List<List<Double>> cached = memo.get(key);
        if (cached != null) return cached;

        if (remaining == 0) {
            return chunkIndex == spans.size() ? List.of(List.of()) : List.of();
        }
        List<List<Double>> results = new ArrayList<>();
        int maxEnd = spans.size() - remaining + 1;
        for (int endIndex = chunkIndex + 1; endIndex <= maxEnd; endIndex++) {
            int s = spans.get(chunkIndex)[0];
            int e = spans.get(endIndex - 1)[1];
            Double val = parseNumericListItem(body.substring(s, e));
            if (val == null) continue;
            for (List<Double> tail : dfsSegment(body, spans, endIndex, remaining - 1, memo)) {
                List<Double> combined = new ArrayList<>(1 + tail.size());
                combined.add(val);
                combined.addAll(tail);
                results.add(combined);
            }
        }
        memo.put(key, results);
        return results;
    }

    private static List<NumberWithContext> groundTruthBracketedNumericList(
            String groundTruth, List<NumberWithContext> gtNumbers) {
        String body = singleBracketedListBody(groundTruth);
        if (body == null || gtNumbers.size() < 2) return null;
        List<List<Double>> candidates = segmentNumericListValues(body, gtNumbers.size());
        List<Double> gtValues = gtNumbers.stream().map(NumberWithContext::value).toList();
        for (List<Double> cand : candidates) {
            if (cand.equals(gtValues)) {
                return gtNumbers;
            }
        }
        return null;
    }

    private static boolean orderedNumbersMatch(
            List<NumberWithContext> gtNums, List<NumberWithContext> predNums, double tolerance) {
        if (gtNums.size() != predNums.size()) return false;
        for (int i = 0; i < gtNums.size(); i++) {
            NumberWithContext g = gtNums.get(i);
            NumberWithContext p = predNums.get(i);
            String gtUnit = detectUnitInContext(g.context());
            String predUnit = detectUnitInContext(p.context());
            if (!unitsCompatible(gtUnit, predUnit)) return false;
            if (g.value() == 0.0) {
                if (p.value() != 0.0) return false;
                continue;
            }
            if (Math.abs(g.value() - p.value()) / Math.abs(g.value()) > tolerance) {
                return false;
            }
        }
        return true;
    }

    private static List<NumberWithContext> filterContextYearsForDirectAnswer(
            List<NumberWithContext> gtNums, List<NumberWithContext> predNums, String groundTruth) {
        if (gtNums.isEmpty()) return predNums;
        boolean shouldFilter;
        if (gtNums.size() == 1) {
            shouldFilter = !(isLikelyYear(gtNums.get(0).value()) || hasSignificantText(groundTruth).hasText());
        } else {
            shouldFilter = gtNums.stream().noneMatch(g -> isLikelyYear(g.value()));
        }
        if (!shouldFilter) return predNums;
        return predNums.stream().filter(p -> !isLikelyYear(p.value())).toList();
    }

    private static MatchOutcome matchBracketedNumericList(
            String groundTruth,
            String predicted,
            List<NumberWithContext> gtNumbers,
            List<NumberWithContext> predNumbers,
            double tolerance) {
        List<NumberWithContext> gtList = groundTruthBracketedNumericList(groundTruth, gtNumbers);
        if (gtList == null) return null;

        List<List<Double>> segmented = segmentNumericListValues(predicted, gtList.size());
        for (List<Double> values : segmented) {
            List<NumberWithContext> cand = values.stream()
                    .map(v -> new NumberWithContext(v, "", false, v < 0))
                    .toList();
            if (orderedNumbersMatch(gtList, cand, tolerance)) {
                return new MatchOutcome(true, "Ordered list match: segmented prediction into " + values.size() + " numbers");
            }
        }
        List<NumberWithContext> filteredPred = filterContextYearsForDirectAnswer(gtList, predNumbers, groundTruth);
        if (orderedNumbersMatch(gtList, filteredPred, tolerance)) {
            return new MatchOutcome(true, "Ordered list match: All " + gtList.size() + " numbers matched in order");
        }
        return new MatchOutcome(false, "Ordered list mismatch: expected " + gtList.stream().map(NumberWithContext::value).toList());
    }

    static MatchOutcome isDirectAnswerOnly(String groundTruth, String predicted) {
        if (predicted == null || predicted.trim().isEmpty()) {
            return new MatchOutcome(false, "Predicted answer is empty");
        }
        String trimmed = predicted.trim();
        long nonEmptyLines = trimmed.lines().filter(l -> !l.trim().isEmpty()).count();
        if (nonEmptyLines > 1) {
            return new MatchOutcome(false, "Predicted answer spans multiple non-empty lines");
        }
        if (trimmed.length() > 250) {
            return new MatchOutcome(false, "Predicted answer is too long to be a direct answer");
        }
        List<NumberWithContext> gtNums = extractNumbersWithContext(groundTruth);
        List<NumberWithContext> predNums = extractNumbersWithContext(trimmed);
        if (!gtNums.isEmpty()) {
            List<NumberWithContext> filteredPred = filterContextYearsForDirectAnswer(gtNums, predNums, groundTruth);
            if (filteredPred.size() != gtNums.size()) {
                List<NumberWithContext> gtList = groundTruthBracketedNumericList(groundTruth, gtNums);
                boolean listArityOk = gtList != null && !segmentNumericListValues(trimmed, gtList.size()).isEmpty();
                if (!listArityOk) {
                    return new MatchOutcome(false, "Predicted answer must contain exactly the expected answer numbers");
                }
            }
            if (INLINE_MARKUP_RE.matcher(trimmed).find()) {
                return new MatchOutcome(false, "Predicted answer contains markup outside the answer value");
            }
            return new MatchOutcome(true, "Direct answer only");
        }
        if (!predNums.isEmpty()) {
            return new MatchOutcome(false, "Prediction contains numbers but ground truth is text-only");
        }
        if (!normalizeDirectTextAnswer(groundTruth).equals(normalizeDirectTextAnswer(trimmed))) {
            return new MatchOutcome(false, "Text answer must match the expected answer text exactly");
        }
        return new MatchOutcome(true, "Direct answer only");
    }

    private static String normalizeDirectTextAnswer(String text) {
        String cleaned = text.trim()
                .replace('\u2019', '\'')
                .replace('\u2018', '\'')
                .replace('\u201c', '"')
                .replace('\u201d', '"')
                .replace('\u2013', '-')
                .replace('\u2014', '-')
                .toLowerCase(Locale.ROOT);
        cleaned = stripQuotes(cleaned);
        cleaned = PARENS_RE.matcher(cleaned).replaceAll("").trim();
        while (cleaned.endsWith(".") || cleaned.endsWith(";")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        return WHITESPACE_RE.matcher(cleaned).replaceAll(" ");
    }

    private static String stripQuotes(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && (s.charAt(start) == '"' || s.charAt(start) == '\'')) start++;
        while (end > start && (s.charAt(end - 1) == '"' || s.charAt(end - 1) == '\'')) end--;
        return s.substring(start, end);
    }

    public static MatchOutcome fuzzyMatchAnswer(String groundTruth, String predicted, double tolerance) {
        if (groundTruth == null || groundTruth.isEmpty()) {
            throw new IllegalArgumentException("Ground truth cannot be empty");
        }
        if (predicted == null || predicted.isEmpty()) {
            return new MatchOutcome(false, "Predicted answer is empty");
        }
        if (tolerance < 0.0 || tolerance > 1.0) {
            throw new IllegalArgumentException("Tolerance must be in [0, 1], got " + tolerance);
        }
        if (predicted.toLowerCase(Locale.ROOT).contains("unable to determine")) {
            return new MatchOutcome(false, "Answer contains 'Unable to determine'");
        }

        List<NumberWithContext> gtNums = extractNumbersWithContext(groundTruth);
        List<NumberWithContext> predNums = extractNumbersWithContext(predicted);

        if (!gtNums.isEmpty() && !predNums.isEmpty()) {
            MatchOutcome ordered = matchBracketedNumericList(groundTruth, predicted, gtNums, predNums, tolerance);
            if (ordered != null) return ordered;

            if (gtNums.size() > 1) {
                boolean gtHasYear = gtNums.stream().anyMatch(g -> isLikelyYear(g.value()));
                List<NumberWithContext> predNonYears = predNums.stream()
                        .filter(p -> !isLikelyYear(p.value()) || gtHasYear)
                        .toList();
                int matched = 0;
                for (NumberWithContext g : gtNums) {
                    String gtUnit = detectUnitInContext(g.context());
                    boolean found = false;
                    for (NumberWithContext p : predNonYears) {
                        String predUnit = detectUnitInContext(p.context());
                        if (!unitsCompatible(gtUnit, predUnit)) continue;
                        boolean numOk = g.value() == 0.0
                                ? p.value() == 0.0
                                : Math.abs(g.value() - p.value()) / Math.abs(g.value()) <= tolerance;
                        if (numOk && checkTextOverlap(groundTruth, predicted).correct()) {
                            found = true;
                            break;
                        }
                    }
                    if (found) matched++;
                }
                if (matched == gtNums.size()) {
                    return new MatchOutcome(true, "List match: All " + gtNums.size() + " numbers found");
                }
                return new MatchOutcome(false, "List mismatch: Found " + matched + "/" + gtNums.size() + " numbers");
            } else {
                NumberWithContext g = gtNums.get(0);
                String gtUnit = detectUnitInContext(g.context());
                boolean shouldFilterYears = !(isLikelyYear(g.value()) || hasSignificantText(groundTruth).hasText());
                double bestDiff = Double.POSITIVE_INFINITY;
                Double bestMatch = null;
                boolean sawUnitMismatch = false;

                for (NumberWithContext p : predNums) {
                    if (shouldFilterYears && isLikelyYear(p.value())) continue;
                    String predUnit = detectUnitInContext(p.context());
                    if (!unitsCompatible(gtUnit, predUnit)) {
                        sawUnitMismatch = true;
                        continue;
                    }
                    if (g.value() == 0.0) {
                        if (p.value() == 0.0) {
                            MatchOutcome txt = checkTextOverlap(groundTruth, predicted);
                            if (txt.correct()) {
                                return new MatchOutcome(true, "Exact match: 0. " + txt.rationale());
                            }
                        }
                        continue;
                    }
                    double diff = Math.abs(g.value() - p.value()) / Math.abs(g.value());
                    // Mathematical equivalence between explicit percentages and bare decimal ratios
                    // (e.g. ConvFinQA/FinQA exe_ans -0.2105 vs predicted -21.05%, or vice versa).
                    boolean gtPercent = isPercentContext(g.context());
                    boolean predPercent = isPercentContext(p.context());
                    if (diff > tolerance && predPercent && !gtPercent && gtUnit == null) {
                        double ratioDiff = Math.abs(g.value() - (p.value() / 100.0)) / Math.abs(g.value());
                        if (ratioDiff < diff) {
                            diff = ratioDiff;
                        }
                    } else if (diff > tolerance && gtPercent && !predPercent && predUnit == null) {
                        double pctDiff = Math.abs(g.value() - (p.value() * 100.0)) / Math.abs(g.value());
                        if (pctDiff < diff) {
                            diff = pctDiff;
                        }
                    }
                    if (diff < bestDiff) {
                        bestDiff = diff;
                        bestMatch = p.value();
                    }
                    if (diff <= tolerance) {
                        MatchOutcome txt = checkTextOverlap(groundTruth, predicted);
                        if (!txt.correct()) continue;
                        return new MatchOutcome(true, String.format(Locale.ROOT,
                                "Numerical match: GT=%s (%s), Pred=%s (%s), Diff=%.2f%%",
                                g.value(), gtUnit == null ? "no unit" : gtUnit,
                                p.value(), predUnit == null ? "no unit" : predUnit,
                                diff * 100.0));
                    }
                }
                if (bestMatch != null) {
                    return new MatchOutcome(false, String.format(Locale.ROOT,
                            "No match: GT=%s, Closest=%s, Diff=%.2f%%", g.value(), bestMatch, bestDiff * 100.0));
                }
                if (sawUnitMismatch) {
                    return new MatchOutcome(false, "No match: explicit unit mismatch");
                }
                return new MatchOutcome(false, "No valid numbers found in prediction");
            }
        }

        String gtClean = normalizeDirectTextAnswer(groundTruth);
        String predClean = normalizeDirectTextAnswer(predicted);
        if (predClean.contains(gtClean) || gtClean.equals(predClean)) {
            return new MatchOutcome(true, "Text match");
        }
        return new MatchOutcome(false, "No match found");
    }
}
