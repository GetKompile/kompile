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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Side-by-side benchmark comparison report generator (JSON + Markdown) matching the
 * structure of {@code evals/harbor/kompile_harbor/compare.py}: per-arm summary table
 * plus paired per-item wins/ties/losses and divergent cases.
 */
public final class BenchmarkComparisonReport {

    public static final String SCHEMA = "kompile-samediff-eval-compare/1";
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public record ArmReport(
            String arm,
            String track,
            int totalCases,
            int errors,
            double primaryScore,
            String primaryMetricName,
            Map<String, Double> metrics,
            Map<String, Double> perCasePrimaryScores) {
    }

    public record DivergentCase(String caseId, double baselineScore, double otherScore, double delta) {
    }

    public record PairedDelta(
            String baseline,
            String other,
            int commonCases,
            int baselineWins,
            int ties,
            int baselineLosses,
            double primaryDeltaPp,
            List<DivergentCase> divergentCases) {
    }

    public record ComparisonDocument(
            String schema,
            String track,
            String baseline,
            List<ArmReport> arms,
            List<PairedDelta> paired) {
    }

    private BenchmarkComparisonReport() {
    }

    public static ComparisonDocument compare(String track, List<ArmReport> arms, String preferredBaseline) {
        if (arms == null || arms.isEmpty()) {
            throw new IllegalArgumentException("At least one ArmReport is required");
        }
        ArmReport baseline = arms.stream()
                .filter(a -> a.arm().equals(preferredBaseline))
                .findFirst()
                .orElse(arms.get(0));

        List<PairedDelta> paired = new ArrayList<>();
        for (ArmReport other : arms) {
            if (other.arm().equals(baseline.arm())) {
                continue;
            }
            paired.add(comparePair(baseline, other));
        }
        return new ComparisonDocument(SCHEMA, track, baseline.arm(), List.copyOf(arms), List.copyOf(paired));
    }

    private static PairedDelta comparePair(ArmReport baseline, ArmReport other) {
        Set<String> common = new TreeSet<>(baseline.perCasePrimaryScores().keySet());
        common.retainAll(other.perCasePrimaryScores().keySet());
        int wins = 0;
        int ties = 0;
        int losses = 0;
        double baseSum = 0.0;
        double otherSum = 0.0;
        List<DivergentCase> divergent = new ArrayList<>();

        for (String id : common) {
            double b = baseline.perCasePrimaryScores().getOrDefault(id, 0.0);
            double o = other.perCasePrimaryScores().getOrDefault(id, 0.0);
            baseSum += b;
            otherSum += o;
            if (b > o + 1e-9) {
                wins++;
                divergent.add(new DivergentCase(id, b, o, b - o));
            } else if (o > b + 1e-9) {
                losses++;
                divergent.add(new DivergentCase(id, b, o, b - o));
            } else {
                ties++;
            }
        }
        divergent.sort(Comparator.comparingDouble((DivergentCase d) -> -Math.abs(d.delta()))
                .thenComparing(DivergentCase::caseId));
        double deltaPp = common.isEmpty() ? 0.0 : ((baseSum - otherSum) / common.size()) * 100.0;
        return new PairedDelta(baseline.arm(), other.arm(), common.size(), wins, ties, losses, deltaPp, divergent);
    }

    public static String renderMarkdown(ComparisonDocument doc) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Kompile SameDiff Eval Comparison — ").append(doc.track()).append("\n\n");

        // Collect all metric keys in encounter order.
        List<String> metricKeys = new ArrayList<>();
        for (ArmReport arm : doc.arms()) {
            for (String key : arm.metrics().keySet()) {
                if (!metricKeys.contains(key)) {
                    metricKeys.add(key);
                }
            }
        }

        sb.append("| Arm | Cases | Errors |");
        for (String k : metricKeys) {
            sb.append(" ").append(k).append(" |");
        }
        sb.append("\n|---|---:|---:|");
        for (int i = 0; i < metricKeys.size(); i++) {
            sb.append("---:|");
        }
        sb.append("\n");

        for (ArmReport arm : doc.arms()) {
            sb.append("| ").append(arm.arm())
                    .append(" | ").append(arm.totalCases())
                    .append(" | ").append(arm.errors())
                    .append(" |");
            for (String k : metricKeys) {
                Double v = arm.metrics().get(k);
                sb.append(" ").append(formatMetric(k, v)).append(" |");
            }
            sb.append("\n");
        }

        if (!doc.paired().isEmpty()) {
            sb.append("\n## Paired Comparison (baseline: `").append(doc.baseline()).append("`)\n\n");
            sb.append("| Vs. Arm | Common | Wins / Ties / Losses | Primary Δ (pp) |\n");
            sb.append("|---|---:|---:|---:|\n");
            for (PairedDelta p : doc.paired()) {
                sb.append(String.format(Locale.ROOT, "| %s | %d | %d / %d / %d | %+.1f |\n",
                        p.other(), p.commonCases(), p.baselineWins(), p.ties(), p.baselineLosses(),
                        p.primaryDeltaPp()));
            }
            for (PairedDelta p : doc.paired()) {
                if (p.divergentCases().isEmpty()) {
                    continue;
                }
                sb.append("\n### Divergent cases: `").append(p.baseline())
                        .append("` vs `").append(p.other()).append("`\n\n");
                sb.append("| Case | ").append(p.baseline()).append(" | ").append(p.other()).append(" | Δ |\n");
                sb.append("|---|---:|---:|---:|\n");
                int limit = Math.min(25, p.divergentCases().size());
                for (int i = 0; i < limit; i++) {
                    DivergentCase d = p.divergentCases().get(i);
                    sb.append(String.format(Locale.ROOT, "| %s | %.3f | %.3f | %+.3f |\n",
                            d.caseId(), d.baselineScore(), d.otherScore(), d.delta()));
                }
            }
        }
        return sb.toString();
    }

    public static void writeReports(ComparisonDocument doc, Path outJson, Path outMd) throws IOException {
        if (outJson != null) {
            if (outJson.getParent() != null) {
                Files.createDirectories(outJson.getParent());
            }
            Files.writeString(outJson, MAPPER.writeValueAsString(doc) + "\n", StandardCharsets.UTF_8);
        }
        if (outMd != null) {
            if (outMd.getParent() != null) {
                Files.createDirectories(outMd.getParent());
            }
            Files.writeString(outMd, renderMarkdown(doc), StandardCharsets.UTF_8);
        }
    }

    public static void writeJson(Object obj, Path path) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.writeString(path, MAPPER.writeValueAsString(obj) + "\n", StandardCharsets.UTF_8);
    }

    private static String formatMetric(String key, Double val) {
        if (val == null || Double.isNaN(val)) {
            return "—";
        }
        String lower = key.toLowerCase(Locale.ROOT);
        if (lower.endsWith("_ms") || lower.contains("ms)")) {
            return String.format(Locale.ROOT, "%.1fms", val);
        }
        if (lower.contains("threshold")) {
            return String.format(Locale.ROOT, "%.2f", val);
        }
        return String.format(Locale.ROOT, "%.3f", val);
    }
}
