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
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java deterministic metrics for symbolic KB grounding and multi-hop graph QA
 * as specified in {@code docs/architecture/grounding-evaluation-design.md}.
 *
 * <ul>
 *   <li>3-class {@code SUPPORTED / REFUTED / UNKNOWN} precision, recall, F1, Macro-F1, and accuracy</li>
 *   <li>Confidence threshold sweep over {@code {0.3, 0.4, 0.5, 0.6, 0.7, 0.8}}</li>
 *   <li>{@code DerivationTree} citation precision and recall</li>
 *   <li>Conjunctive query {@code Hits@1/3/10} and {@code MRR}</li>
 *   <li>{@code REFUTED} claim survival rate and latency percentiles ({@code p50/p95/p99})</li>
 * </ul>
 */
public final class SymbolicGroundingMetrics {

    public enum Label {
        SUPPORTED,
        REFUTED,
        UNKNOWN;

        public static Label parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return UNKNOWN;
            }
            return switch (raw.trim().toUpperCase()) {
                case "SUPPORTED", "SUPPORTS" -> SUPPORTED;
                case "REFUTED", "REFUTES", "CONTRADICTED" -> REFUTED;
                default -> UNKNOWN;
            };
        }
    }

    public record ClaimPrediction(
            String atomKey,
            Label expected,
            Label predicted,
            double confidence,
            Set<String> predictedEvidence,
            Set<String> expectedEvidence,
            double latencyMs) {
    }

    public record ClassMetrics(double precision, double recall, double f1, int tp, int fp, int fn) {
    }

    public record ClassificationSummary(
            double accuracy,
            double macroF1,
            Map<Label, ClassMetrics> perClass,
            int total) {
    }

    public record ThresholdPoint(double threshold, double macroF1, double supportedF1, double refutedF1, double accuracy) {
    }

    public record CitationSummary(double precision, double recall, int evaluatedClaims) {
    }

    public record QueryEvalRow(
            String id,
            List<Map<String, String>> predictedBindings,
            List<Map<String, String>> goldBindings,
            double latencyMs) {
    }

    public record QuerySummary(double hitsAt1, double hitsAt3, double hitsAt10, double mrr, int total) {
    }

    public record LatencySummary(double p50Ms, double p95Ms, double p99Ms, double meanMs) {
    }

    private SymbolicGroundingMetrics() {
    }

    public static ClassificationSummary evaluateVerdicts(List<ClaimPrediction> predictions) {
        if (predictions == null || predictions.isEmpty()) {
            return new ClassificationSummary(0.0, 0.0, Map.of(), 0);
        }
        Map<Label, Integer> tp = new EnumMap<>(Label.class);
        Map<Label, Integer> fp = new EnumMap<>(Label.class);
        Map<Label, Integer> fn = new EnumMap<>(Label.class);
        for (Label l : Label.values()) {
            tp.put(l, 0);
            fp.put(l, 0);
            fn.put(l, 0);
        }

        int correct = 0;
        for (ClaimPrediction p : predictions) {
            if (p.predicted() == p.expected()) {
                correct++;
                tp.merge(p.expected(), 1, Integer::sum);
            } else {
                fp.merge(p.predicted(), 1, Integer::sum);
                fn.merge(p.expected(), 1, Integer::sum);
            }
        }

        Map<Label, ClassMetrics> perClass = new LinkedHashMap<>();
        double f1Sum = 0.0;
        for (Label l : Label.values()) {
            int cTp = tp.get(l);
            int cFp = fp.get(l);
            int cFn = fn.get(l);
            double prec = (cTp + cFp) == 0 ? 0.0 : (double) cTp / (cTp + cFp);
            double rec = (cTp + cFn) == 0 ? 0.0 : (double) cTp / (cTp + cFn);
            double f1 = (prec + rec) == 0.0 ? 0.0 : 2.0 * prec * rec / (prec + rec);
            perClass.put(l, new ClassMetrics(prec, rec, f1, cTp, cFp, cFn));
            f1Sum += f1;
        }
        double accuracy = (double) correct / predictions.size();
        return new ClassificationSummary(accuracy, f1Sum / Label.values().length, perClass, predictions.size());
    }

    /**
     * Sweep confidence thresholds to calibrate {@code DefaultKbVerifier}: predictions
     * with {@code predicted == SUPPORTED} and {@code confidence < threshold} are demoted
     * to {@code UNKNOWN} (and similarly for {@code REFUTED} if confidence is below threshold).
     */
    public static List<ThresholdPoint> sweepThresholds(
            List<ClaimPrediction> predictions, double... thresholds) {
        double[] grid = (thresholds == null || thresholds.length == 0)
                ? new double[]{0.3, 0.4, 0.5, 0.6, 0.7, 0.8}
                : thresholds;
        List<ThresholdPoint> points = new ArrayList<>(grid.length);
        for (double t : grid) {
            List<ClaimPrediction> adjusted = new ArrayList<>(predictions.size());
            for (ClaimPrediction p : predictions) {
                Label label = p.predicted();
                if (label == Label.SUPPORTED && p.confidence() < t) {
                    label = Label.UNKNOWN;
                }
                adjusted.add(new ClaimPrediction(
                        p.atomKey(), p.expected(), label, p.confidence(),
                        p.predictedEvidence(), p.expectedEvidence(), p.latencyMs()));
            }
            ClassificationSummary summary = evaluateVerdicts(adjusted);
            double supF1 = summary.perClass().get(Label.SUPPORTED).f1();
            double refF1 = summary.perClass().get(Label.REFUTED).f1();
            points.add(new ThresholdPoint(t, summary.macroF1(), supF1, refF1, summary.accuracy()));
        }
        return points;
    }

    /** ALCE-style citation precision/recall on SUPPORTED claims with gold evidence keys. */
    public static CitationSummary evaluateCitations(List<ClaimPrediction> predictions) {
        int supportedWithGold = 0;
        int fullPrecisionHits = 0;
        int totalGoldFacts = 0;
        int matchedGoldFacts = 0;

        for (ClaimPrediction p : predictions) {
            if (p.expectedEvidence() == null || p.expectedEvidence().isEmpty()) {
                continue;
            }
            Set<String> predEv = p.predictedEvidence() == null ? Set.of() : p.predictedEvidence();
            totalGoldFacts += p.expectedEvidence().size();
            for (String gold : p.expectedEvidence()) {
                if (predEv.contains(gold)) {
                    matchedGoldFacts++;
                }
            }
            if (p.predicted() == Label.SUPPORTED) {
                supportedWithGold++;
                if (predEv.containsAll(p.expectedEvidence())) {
                    fullPrecisionHits++;
                }
            }
        }
        double precision = supportedWithGold == 0 ? 0.0 : (double) fullPrecisionHits / supportedWithGold;
        double recall = totalGoldFacts == 0 ? 0.0 : (double) matchedGoldFacts / totalGoldFacts;
        return new CitationSummary(precision, recall, supportedWithGold);
    }

    /** KGQA evaluation over ranked binding rows: Hits@1, Hits@3, Hits@10, MRR. */
    public static QuerySummary evaluateQueries(List<QueryEvalRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return new QuerySummary(0.0, 0.0, 0.0, 0.0, 0);
        }
        int h1 = 0;
        int h3 = 0;
        int h10 = 0;
        double rrSum = 0.0;
        for (QueryEvalRow row : rows) {
            List<Map<String, String>> gold = row.goldBindings() == null ? List.of() : row.goldBindings();
            List<Map<String, String>> pred = row.predictedBindings() == null ? List.of() : row.predictedBindings();
            int firstRank = -1;
            for (int i = 0; i < pred.size(); i++) {
                if (matchesAny(pred.get(i), gold)) {
                    firstRank = i + 1;
                    break;
                }
            }
            if (firstRank > 0) {
                rrSum += 1.0 / firstRank;
                if (firstRank <= 1) h1++;
                if (firstRank <= 3) h3++;
                if (firstRank <= 10) h10++;
            }
        }
        int n = rows.size();
        return new QuerySummary((double) h1 / n, (double) h3 / n, (double) h10 / n, rrSum / n, n);
    }

    /** Fraction of REFUTED claims that survived into final emitted output. Lower is better. */
    public static double refutedSurvivalRate(int totalRefutedClaims, int survivingRefutedClaims) {
        if (totalRefutedClaims <= 0) {
            return 0.0;
        }
        return Math.min(1.0, Math.max(0.0, (double) survivingRefutedClaims / totalRefutedClaims));
    }

    public static LatencySummary summarizeLatency(Collection<Double> latenciesMs) {
        if (latenciesMs == null || latenciesMs.isEmpty()) {
            return new LatencySummary(0.0, 0.0, 0.0, 0.0);
        }
        double[] sorted = latenciesMs.stream().mapToDouble(Double::doubleValue).toArray();
        Arrays.sort(sorted);
        double sum = 0.0;
        for (double v : sorted) {
            sum += v;
        }
        return new LatencySummary(
                percentile(sorted, 50.0),
                percentile(sorted, 95.0),
                percentile(sorted, 99.0),
                sum / sorted.length);
    }

    private static double percentile(double[] sorted, double p) {
        if (sorted.length == 1) {
            return sorted[0];
        }
        double idx = (p / 100.0) * (sorted.length - 1);
        int lo = (int) Math.floor(idx);
        int hi = (int) Math.ceil(idx);
        if (lo == hi) {
            return sorted[lo];
        }
        return sorted[lo] + (idx - lo) * (sorted[hi] - sorted[lo]);
    }

    private static boolean matchesAny(Map<String, String> candidate, List<Map<String, String>> golds) {
        Map<String, String> normCand = normalizeBindingKeys(candidate);
        for (Map<String, String> g : golds) {
            Map<String, String> normGold = normalizeBindingKeys(g);
            if (normGold.equals(normCand)) {
                return true;
            }
            // Also allow candidate to be a superset of gold bindings (extra aux vars).
            if (!normGold.isEmpty() && normCand.entrySet().containsAll(normGold.entrySet())) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, String> normalizeBindingKeys(Map<String, String> raw) {
        Map<String, String> norm = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<String, String> e : raw.entrySet()) {
                String k = e.getKey();
                if (k != null && k.startsWith("?")) {
                    k = k.substring(1);
                }
                norm.put(k, e.getValue());
            }
        }
        return norm;
    }
}
