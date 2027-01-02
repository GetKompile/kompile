/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Side-by-side comparison helper for Kompile benchmark {@code *-compare.json} reports
 * (e.g., comparing two quants such as {@code Q4_K_M} vs {@code Q8_0}, or two models across
 * all 9 persona suites and serving telemetry).
 */
public final class CompareReportDiff {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private CompareReportDiff() {}

    /**
     * Attempts to resolve a user argument as an existing {@code *-compare.json} report file.
     * Accepts a direct file path, a path without the {@code -compare.json} suffix, or a job ID
     * under {@code ~/.kompile/evals/runs[/persona]}.
     */
    public static Path resolveCompareReportPath(String ref) {
        if (ref == null || ref.isBlank()) {
            return null;
        }
        String trimmed = ref.trim();
        Path direct = Path.of(trimmed);
        if (Files.isRegularFile(direct)) {
            return direct.toAbsolutePath().normalize();
        }
        if (!trimmed.endsWith(".json")) {
            Path withSuffix = Path.of(trimmed + "-compare.json");
            if (Files.isRegularFile(withSuffix)) {
                return withSuffix.toAbsolutePath().normalize();
            }
        }
        Path runsRoot = KompileHome.homeDirectory().toPath().resolve("evals").resolve("runs");
        String fileName = trimmed.endsWith(".json") ? trimmed : trimmed + "-compare.json";
        Path[] candidates = new Path[] {
                runsRoot.resolve("persona").resolve(fileName),
                runsRoot.resolve(fileName),
                runsRoot.resolve("persona").resolve(trimmed),
                runsRoot.resolve(trimmed)
        };
        for (Path c : candidates) {
            if (Files.isRegularFile(c)) {
                return c.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    public static ObjectNode compareToJson(Path reportA, Path reportB, String preferredArm) throws IOException {
        JsonNode rootA = MAPPER.readTree(Files.readString(reportA, StandardCharsets.UTF_8));
        JsonNode rootB = MAPPER.readTree(Files.readString(reportB, StandardCharsets.UTF_8));

        String labelA = reportLabel(rootA, reportA);
        String labelB = reportLabel(rootB, reportB);
        JsonNode armA = selectArm(rootA.path("arms"), preferredArm);
        JsonNode armB = selectArm(rootB.path("arms"), preferredArm);
        if (armA == null || armB == null) {
            throw new IllegalArgumentException("Both compare reports must contain at least one arm in 'arms[]'.");
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("baselineLabel", labelA);
        out.put("candidateLabel", labelB);
        out.put("baselinePath", reportA.toString());
        out.put("candidatePath", reportB.toString());
        out.put("baselineArm", armA.path("arm").asText(""));
        out.put("candidateArm", armB.path("arm").asText(""));
        out.put("trackA", rootA.path("track").asText(""));
        out.put("trackB", rootB.path("track").asText(""));

        ObjectNode overall = out.putObject("overall");
        putDeltaPct(overall, "composite", armA.path("primaryScore").asDouble(0.0), armB.path("primaryScore").asDouble(0.0));
        putDeltaRaw(overall, "personaGymScore5", armA.path("personaGymScore5").asDouble(0.0), armB.path("personaGymScore5").asDouble(0.0));
        putDeltaPct(overall, "voiceCapture", armA.path("voiceCapture").asDouble(0.0), armB.path("voiceCapture").asDouble(0.0));
        putDeltaPct(overall, "persistence", armA.path("persistence").asDouble(0.0), armB.path("persistence").asDouble(0.0));
        putDeltaPct(overall, "styleIntensity", armA.path("styleIntensity").asDouble(0.0), armB.path("styleIntensity").asDouble(0.0));
        putDeltaPct(overall, "oocFreeTurnRate", armA.path("oocFreeTurnRate").asDouble(0.0), armB.path("oocFreeTurnRate").asDouble(0.0));
        putDeltaRaw(overall, "oocBreaks", armA.path("totalAtomicOocBreaks").asInt(0), armB.path("totalAtomicOocBreaks").asInt(0));
        putDeltaPct(overall, "providerValidRate", armA.path("providerValidRate").asDouble(0.0), armB.path("providerValidRate").asDouble(0.0));
        putDeltaRaw(overall, "ttftP50Ms", metric(armA, "ttft_p50_ms"), metric(armB, "ttft_p50_ms"));
        putDeltaRaw(overall, "decodeTokPerSec", metric(armA, "decode_tok_per_sec"), metric(armB, "decode_tok_per_sec"));

        Map<String, JsonNode> suitesA = indexSuiteBreakdown(rootA, armA.path("arm").asText(""));
        Map<String, JsonNode> suitesB = indexSuiteBreakdown(rootB, armB.path("arm").asText(""));
        Set<String> allSuites = new LinkedHashSet<>();
        allSuites.addAll(suitesA.keySet());
        allSuites.addAll(suitesB.keySet());

        ArrayNode suiteDiffs = out.putArray("suites");
        for (String suite : allSuites) {
            JsonNode sa = suitesA.get(suite);
            JsonNode sb = suitesB.get(suite);
            ObjectNode row = MAPPER.createObjectNode();
            row.put("suite", suite);
            if (sa != null) {
                row.put("baselineScore", sa.path("primaryScore").asDouble(0.0));
                row.put("baselinePg5", sa.path("personaGymScore5").asDouble(0.0));
                row.put("baselineOocBreaks", sa.path("totalAtomicOocBreaks").asInt(0));
            }
            if (sb != null) {
                row.put("candidateScore", sb.path("primaryScore").asDouble(0.0));
                row.put("candidatePg5", sb.path("personaGymScore5").asDouble(0.0));
                row.put("candidateOocBreaks", sb.path("totalAtomicOocBreaks").asInt(0));
            }
            if (sa != null && sb != null) {
                row.put("deltaPp", (sb.path("primaryScore").asDouble(0.0) - sa.path("primaryScore").asDouble(0.0)) * 100.0);
                row.put("deltaOocBreaks", sb.path("totalAtomicOocBreaks").asInt(0) - sa.path("totalAtomicOocBreaks").asInt(0));
            }
            suiteDiffs.add(row);
        }
        return out;
    }

    public static String renderMarkdown(ObjectNode diff) {
        String labelA = diff.path("baselineLabel").asText("Baseline");
        String labelB = diff.path("candidateLabel").asText("Candidate");
        String armA = diff.path("baselineArm").asText("steered");
        String armB = diff.path("candidateArm").asText("steered");
        JsonNode ov = diff.path("overall");

        StringBuilder md = new StringBuilder();
        md.append("## Side-by-Side Comparison: `").append(labelB).append("` vs `").append(labelA).append("`\n\n");
        md.append(String.format(Locale.ROOT, "Arm compared: `%s` vs `%s`\n\n", armB, armA));

        md.append("| Metric | `").append(labelA).append("` | `").append(labelB).append("` | Delta (B - A) |\n");
        md.append("|---|---:|---:|---:|\n");
        appendPctRow(md, "Composite", ov.path("composite"));
        appendRawRow(md, "PersonaGym (/5)", ov.path("personaGymScore5"), "%.2f", "%+.2f");
        appendPctRow(md, "Voice Capture", ov.path("voiceCapture"));
        appendPctRow(md, "Persistence", ov.path("persistence"));
        appendPctRow(md, "Style Intensity (CLR)", ov.path("styleIntensity"));
        appendPctRow(md, "OOC-Free Turns", ov.path("oocFreeTurnRate"));
        appendRawRow(md, "Atomic OOC Breaks", ov.path("oocBreaks"), "%.0f", "%+.0f");
        appendPctRow(md, "Provider Valid", ov.path("providerValidRate"));
        if (ov.path("ttftP50Ms").path("baseline").asDouble(0.0) > 0.0
                || ov.path("ttftP50Ms").path("candidate").asDouble(0.0) > 0.0) {
            appendRawRow(md, "TTFT p50 (ms)", ov.path("ttftP50Ms"), "%.1f", "%+.1f");
        }
        if (ov.path("decodeTokPerSec").path("baseline").asDouble(0.0) > 0.0
                || ov.path("decodeTokPerSec").path("candidate").asDouble(0.0) > 0.0) {
            appendRawRow(md, "Decode tok/s", ov.path("decodeTokPerSec"), "%.2f", "%+.2f");
        }
        md.append("\n");

        JsonNode suites = diff.path("suites");
        if (suites.isArray() && !suites.isEmpty()) {
            md.append("### Per-Suite Breakdown\n\n");
            md.append("| Suite | `").append(labelA).append("` | `").append(labelB).append("` | Delta | OOC Breaks (A -> B) |\n");
            md.append("|---|---:|---:|---:|---:|\n");
            double sumA = 0.0, sumB = 0.0;
            int bothCount = 0;
            int oocA = 0, oocB = 0;
            for (JsonNode row : suites) {
                String suite = row.path("suite").asText();
                String sA = row.has("baselineScore")
                        ? String.format(Locale.ROOT, "%.1f%% (%.2f)", row.path("baselineScore").asDouble() * 100.0, row.path("baselinePg5").asDouble())
                        : "—";
                String sB = row.has("candidateScore")
                        ? String.format(Locale.ROOT, "%.1f%% (%.2f)", row.path("candidateScore").asDouble() * 100.0, row.path("candidatePg5").asDouble())
                        : "—";
                String delta = row.has("deltaPp")
                        ? String.format(Locale.ROOT, "%+.1f pp", row.path("deltaPp").asDouble())
                        : "—";
                String ooc = (row.has("baselineOocBreaks") ? row.path("baselineOocBreaks").asInt() : "-")
                        + " -> "
                        + (row.has("candidateOocBreaks") ? row.path("candidateOocBreaks").asInt() : "-");
                md.append(String.format(Locale.ROOT, "| `%s` | %s | %s | **%s** | %s |\n", suite, sA, sB, delta, ooc));
                if (row.has("baselineScore") && row.has("candidateScore")) {
                    sumA += row.path("baselineScore").asDouble();
                    sumB += row.path("candidateScore").asDouble();
                    oocA += row.path("baselineOocBreaks").asInt(0);
                    oocB += row.path("candidateOocBreaks").asInt(0);
                    bothCount++;
                }
            }
            if (bothCount > 1) {
                double meanA = (sumA / bothCount) * 100.0;
                double meanB = (sumB / bothCount) * 100.0;
                md.append(String.format(Locale.ROOT,
                        "| **%d-Suite Mean** | **%.1f%%** | **%.1f%%** | **%+.1f pp** | **%d -> %d** |\n",
                        bothCount, meanA, meanB, meanB - meanA, oocA, oocB));
            }
            md.append("\n");
        }
        return md.toString();
    }

    private static String reportLabel(JsonNode root, Path path) {
        String job = root.path("jobName").asText("");
        if (!job.isBlank()) {
            return job;
        }
        String fn = path.getFileName().toString();
        return fn.endsWith("-compare.json") ? fn.substring(0, fn.length() - "-compare.json".length()) : fn;
    }

    private static JsonNode selectArm(JsonNode arms, String preferredArm) {
        if (arms == null || !arms.isArray() || arms.isEmpty()) {
            return null;
        }
        if (preferredArm != null && !preferredArm.isBlank()) {
            for (JsonNode a : arms) {
                if (preferredArm.equalsIgnoreCase(a.path("arm").asText(""))) {
                    return a;
                }
            }
        }
        for (JsonNode a : arms) {
            if ("steered".equalsIgnoreCase(a.path("arm").asText(""))) {
                return a;
            }
        }
        for (JsonNode a : arms) {
            String name = a.path("arm").asText("").toLowerCase(Locale.ROOT);
            if (!name.startsWith("reference-oracle") && !name.startsWith("unprompted") && !name.startsWith("ooc-drift")) {
                return a;
            }
        }
        return arms.get(arms.size() - 1);
    }

    private static Map<String, JsonNode> indexSuiteBreakdown(JsonNode root, String armName) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        JsonNode bd = root.path("suiteBreakdown");
        if (bd.isArray()) {
            for (JsonNode s : bd) {
                String suite = s.path("suite").asText("");
                if (suite.isBlank()) continue;
                JsonNode match = selectArm(s.path("arms"), armName);
                if (match != null) {
                    out.put(suite, match);
                }
            }
        }
        return out;
    }

    private static double metric(JsonNode arm, String key) {
        return arm.path("metrics").path(key).asDouble(0.0);
    }

    private static void putDeltaPct(ObjectNode parent, String name, double a, double b) {
        ObjectNode n = parent.putObject(name);
        n.put("baseline", a * 100.0);
        n.put("candidate", b * 100.0);
        n.put("deltaPp", (b - a) * 100.0);
    }

    private static void putDeltaRaw(ObjectNode parent, String name, double a, double b) {
        ObjectNode n = parent.putObject(name);
        n.put("baseline", a);
        n.put("candidate", b);
        n.put("delta", b - a);
    }

    private static void appendPctRow(StringBuilder md, String label, JsonNode node) {
        md.append(String.format(Locale.ROOT, "| %s | %.1f%% | %.1f%% | **%+.1f pp** |\n",
                label, node.path("baseline").asDouble(), node.path("candidate").asDouble(), node.path("deltaPp").asDouble()));
    }

    private static void appendRawRow(StringBuilder md, String label, JsonNode node, String valFmt, String deltaFmt) {
        md.append(String.format(Locale.ROOT, "| %s | " + valFmt + " | " + valFmt + " | **" + deltaFmt + "** |\n",
                label, node.path("baseline").asDouble(), node.path("candidate").asDouble(), node.path("delta").asDouble()));
    }
}
