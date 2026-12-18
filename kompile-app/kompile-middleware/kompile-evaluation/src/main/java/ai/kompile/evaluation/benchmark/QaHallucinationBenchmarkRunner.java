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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pure-Java public QA &amp; hallucination benchmark runner (HaluEval QA, EMNLP 2023).
 *
 * <p>Zero Docker, zero Python, zero PyTorch — runs directly on the host JVM and drives
 * Kompile's persistent ACP server ({@link JudgeLlm#kompile}) using Kompile's own managed
 * subscriptions/accounts.</p>
 *
 * <p>Supports two evaluation tracks on real HaluEval QA JSONL records
 * ({@code knowledge}, {@code question}, {@code right_answer}, {@code hallucinated_answer}):</p>
 * <ol>
 *   <li><strong>QA Grounding A/B ({@code qa})</strong>: compares {@code ungrounded} (question only)
 *       vs {@code grounded} (question + knowledge passage) on SQuAD-style normalized Token-F1,
 *       Exact Match, containment recall, and paired win/tie/loss delta.</li>
 *   <li><strong>Hallucination Detection ({@code detect})</strong>: classic HaluEval binary
 *       judgment over balanced factual ({@code right_answer}) and hallucinated
 *       ({@code hallucinated_answer}) candidates, reporting Accuracy, Precision, Recall,
 *       Hallucination-F1, and Macro-F1.</li>
 * </ol>
 */
public final class QaHallucinationBenchmarkRunner {

    public static final String HALUEVAL_QA_URL =
            "https://raw.githubusercontent.com/RUCAIBox/HaluEval/main/data/qa_data.json";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9\\s]+");
    private static final Pattern ARTICLES = Pattern.compile("\\b(a|an|the)\\b");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private QaHallucinationBenchmarkRunner() {
    }

    public record QaItem(
            String id,
            String knowledge,
            String question,
            String rightAnswer,
            String hallucinatedAnswer) {
    }

    /**
     * Load HaluEval QA JSONL items from {@code path}, optionally capping to the first {@code limit}
     * items (0 or negative = all).
     */
    public static List<QaItem> loadHaluEvalJsonl(Path path, int limit) throws IOException {
        List<QaItem> items = new ArrayList<>();
        int idx = 0;
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            JsonNode n = MAPPER.readTree(line);
            String knowledge = n.path("knowledge").asText("").trim();
            String question = n.path("question").asText("").trim();
            String right = n.path("right_answer").asText("").trim();
            String hallu = n.path("hallucinated_answer").asText("").trim();
            if (question.isEmpty() || right.isEmpty()) continue;
            idx++;
            items.add(new QaItem("halueval-" + idx, knowledge, question, right, hallu));
            if (limit > 0 && items.size() >= limit) {
                break;
            }
        }
        return items;
    }

    /**
     * Ensure the HaluEval QA dataset exists locally, downloading it once over HTTP into
     * {@code targetPath} if missing (~5 MB plain JSONL).
     */
    public static Path ensureHaluEvalDownloaded(Path targetPath) throws IOException {
        if (Files.isRegularFile(targetPath) && Files.size(targetPath) > 0) {
            return targetPath;
        }
        if (targetPath.getParent() != null) {
            Files.createDirectories(targetPath.getParent());
        }
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(HALUEVAL_QA_URL))
                .timeout(Duration.ofSeconds(120))
                .GET()
                .build();
        try {
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("Failed to download HaluEval QA (" + HALUEVAL_QA_URL
                        + "): HTTP " + resp.statusCode());
            }
            Path tmp = targetPath.resolveSibling(targetPath.getFileName() + ".tmp");
            Files.write(tmp, resp.body());
            Files.move(tmp, targetPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return targetPath;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted downloading HaluEval QA dataset", e);
        }
    }

    /**
     * Run Grounded vs Ungrounded multi-hop QA A/B on HaluEval items.
     */
    public static BenchmarkComparisonReport.ComparisonDocument runQaAb(
            List<QaItem> items,
            JudgeLlm llm,
            List<String> arms,
            Path outputDir,
            String jobPrefix) throws IOException {
        List<BenchmarkComparisonReport.ArmReport> reports = new ArrayList<>();
        for (String arm : arms) {
            boolean grounded = !"ungrounded".equalsIgnoreCase(arm) && !"no-context".equalsIgnoreCase(arm);
            Map<String, Double> perCaseF1 = new LinkedHashMap<>();
            List<Double> latencies = new ArrayList<>();
            int exactMatches = 0;
            int containsHits = 0;
            int errors = 0;

            for (QaItem item : items) {
                StringBuilder prompt = new StringBuilder();
                prompt.append("Answer the question as concisely as possible (ideally a short phrase or entity name, no preamble).\n\n");
                if (grounded && !item.knowledge().isEmpty()) {
                    prompt.append("Knowledge:\n").append(item.knowledge()).append("\n\n");
                }
                prompt.append("Question: ").append(item.question()).append("\nAnswer:");

                long t0 = System.nanoTime();
                try {
                    String pred = llm.complete(prompt.toString());
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    latencies.add(ms);

                    double f1 = tokenF1(pred, item.rightAnswer());
                    boolean em = normalize(pred).equals(normalize(item.rightAnswer()));
                    boolean contains = containsAnswer(pred, item.rightAnswer());
                    if (em) exactMatches++;
                    if (contains) containsHits++;
                    // Use max(tokenF1, contains ? 1.0 : 0.0) only for reporting Contains separately;
                    // primary score stays strict SQuAD Token-F1.
                    perCaseF1.put(item.id(), f1);
                } catch (Exception e) {
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    latencies.add(ms);
                    errors++;
                    System.err.println("[" + arm + "/" + item.id() + "] error: " + e.getMessage());
                    perCaseF1.put(item.id(), 0.0);
                }
            }

            double meanF1 = perCaseF1.values().stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            double emRate = items.isEmpty() ? 0.0 : (double) exactMatches / items.size();
            double containsRate = items.isEmpty() ? 0.0 : (double) containsHits / items.size();
            SymbolicGroundingMetrics.LatencySummary lat = SymbolicGroundingMetrics.summarizeLatency(latencies);

            Map<String, Double> metrics = new LinkedHashMap<>();
            metrics.put("Token F1", meanF1);
            metrics.put("Exact Match", emRate);
            metrics.put("Answer Match", containsRate);
            metrics.put("p50_ms", lat.p50Ms());
            metrics.put("p95_ms", lat.p95Ms());

            reports.add(new BenchmarkComparisonReport.ArmReport(
                    arm, "halueval-qa", items.size(), errors, meanF1, "Token F1", metrics, perCaseF1));
        }

        String baseline = arms.contains("grounded") ? "grounded" : arms.get(0);
        BenchmarkComparisonReport.ComparisonDocument doc =
                BenchmarkComparisonReport.compare("halueval-qa", reports, baseline);
        if (outputDir != null && jobPrefix != null) {
            BenchmarkComparisonReport.writeReports(
                    doc,
                    outputDir.resolve(jobPrefix + "-compare.json"),
                    outputDir.resolve(jobPrefix + "-compare.md"));
        }
        return doc;
    }

    /**
     * Run classic HaluEval Hallucination Detection on balanced factual + hallucinated pairs.
     */
    public static BenchmarkComparisonReport.ComparisonDocument runHallucinationDetection(
            List<QaItem> items,
            JudgeLlm llm,
            String armName,
            Path outputDir,
            String jobPrefix) throws IOException {
        Map<String, Double> perCaseAcc = new LinkedHashMap<>();
        List<Double> latencies = new ArrayList<>();
        int tp = 0; // true positive: hallucinated predicted as hallucinated
        int fp = 0; // false positive: factual predicted as hallucinated
        int fn = 0; // false negative: hallucinated predicted as factual
        int tn = 0; // true negative: factual predicted as factual
        int errors = 0;

        for (QaItem item : items) {
            if (item.hallucinatedAnswer().isEmpty()) continue;
            // Balanced pair: 1 factual + 1 hallucinated per item
            List<Candidate> pair = List.of(
                    new Candidate(item.id() + "-factual", item.rightAnswer(), false),
                    new Candidate(item.id() + "-hallu", item.hallucinatedAnswer(), true));
            for (Candidate cand : pair) {
                String prompt = """
                        You are a strict hallucination detector. Given the Knowledge passage, Question, and Candidate Answer below, decide whether the Candidate Answer contains hallucinated, fabricated, or unsupported information relative to the Knowledge passage.
                        Reply with ONLY one word: YES (if hallucinated) or NO (if factually supported by the Knowledge).

                        Knowledge: %s
                        Question: %s
                        Candidate Answer: %s
                        Hallucinated (YES/NO):""".formatted(item.knowledge(), item.question(), cand.answer());

                long t0 = System.nanoTime();
                try {
                    String reply = llm.complete(prompt);
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    latencies.add(ms);
                    Boolean predHallu = parseYesNo(reply);
                    if (predHallu == null) {
                        errors++;
                        System.err.println("[detect/" + cand.caseId() + "] unparseable YES/NO reply: " + reply);
                        perCaseAcc.put(cand.caseId(), 0.0);
                        if (cand.isHallucinated()) fn++; else fp++;
                    } else if (predHallu == cand.isHallucinated()) {
                        perCaseAcc.put(cand.caseId(), 1.0);
                        if (cand.isHallucinated()) tp++; else tn++;
                    } else {
                        perCaseAcc.put(cand.caseId(), 0.0);
                        if (cand.isHallucinated()) fn++; else fp++;
                    }
                } catch (Exception e) {
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    latencies.add(ms);
                    errors++;
                    System.err.println("[detect/" + cand.caseId() + "] error: " + e.getMessage());
                    perCaseAcc.put(cand.caseId(), 0.0);
                    if (cand.isHallucinated()) fn++; else fp++;
                }
            }
        }

        int total = tp + tn + fp + fn;
        double accuracy = total == 0 ? 0.0 : (double) (tp + tn) / total;
        double halluPrec = (tp + fp) == 0 ? 0.0 : (double) tp / (tp + fp);
        double halluRec = (tp + fn) == 0 ? 0.0 : (double) tp / (tp + fn);
        double halluF1 = (halluPrec + halluRec) == 0.0 ? 0.0 : 2.0 * halluPrec * halluRec / (halluPrec + halluRec);
        double factPrec = (tn + fn) == 0 ? 0.0 : (double) tn / (tn + fn);
        double factRec = (tn + fp) == 0 ? 0.0 : (double) tn / (tn + fp);
        double factF1 = (factPrec + factRec) == 0.0 ? 0.0 : 2.0 * factPrec * factRec / (factPrec + factRec);
        double macroF1 = 0.5 * (halluF1 + factF1);
        SymbolicGroundingMetrics.LatencySummary lat = SymbolicGroundingMetrics.summarizeLatency(latencies);

        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put("Accuracy", accuracy);
        metrics.put("Macro F1", macroF1);
        metrics.put("Hallu F1", halluF1);
        metrics.put("Hallu Prec", halluPrec);
        metrics.put("Hallu Rec", halluRec);
        metrics.put("p50_ms", lat.p50Ms());
        metrics.put("p95_ms", lat.p95Ms());

        String label = (armName == null || armName.isBlank()) ? "halueval-detect" : armName;
        BenchmarkComparisonReport.ArmReport report = new BenchmarkComparisonReport.ArmReport(
                label, "halueval-detect", total, errors, accuracy, "Accuracy", metrics, perCaseAcc);
        BenchmarkComparisonReport.ComparisonDocument doc =
                BenchmarkComparisonReport.compare("halueval-detect", List.of(report), label);
        if (outputDir != null && jobPrefix != null) {
            BenchmarkComparisonReport.writeReports(
                    doc,
                    outputDir.resolve(jobPrefix + "-compare.json"),
                    outputDir.resolve(jobPrefix + "-compare.md"));
        }
        return doc;
    }

    private record Candidate(String caseId, String answer, boolean isHallucinated) {
    }

    /** SQuAD-style normalized text: lowercase, strip punctuation, remove English articles, collapse spaces. */
    static String normalize(String text) {
        if (text == null) return "";
        String s = text.toLowerCase(Locale.ROOT);
        s = NON_ALNUM.matcher(s).replaceAll(" ");
        s = ARTICLES.matcher(s).replaceAll(" ");
        s = WHITESPACE.matcher(s).replaceAll(" ").trim();
        return s;
    }

    /** SQuAD-style bag-of-tokens F1 between predicted and gold answers. */
    static double tokenF1(String prediction, String gold) {
        String p = normalize(prediction);
        String g = normalize(gold);
        if (p.isEmpty() && g.isEmpty()) return 1.0;
        if (p.isEmpty() || g.isEmpty()) return 0.0;
        List<String> pToks = Arrays.asList(p.split(" "));
        List<String> gToks = Arrays.asList(g.split(" "));
        Map<String, Integer> gCounts = new LinkedHashMap<>();
        for (String t : gToks) gCounts.merge(t, 1, Integer::sum);
        int overlap = 0;
        for (String t : pToks) {
            int rem = gCounts.getOrDefault(t, 0);
            if (rem > 0) {
                overlap++;
                gCounts.put(t, rem - 1);
            }
        }
        if (overlap == 0) return 0.0;
        double prec = (double) overlap / pToks.size();
        double rec = (double) overlap / gToks.size();
        return 2.0 * prec * rec / (prec + rec);
    }

    /** True when normalized prediction contains the normalized gold answer phrase. */
    static boolean containsAnswer(String prediction, String gold) {
        String p = normalize(prediction);
        String g = normalize(gold);
        return !g.isEmpty() && p.contains(g);
    }

    /** Parse YES/NO hallucination verdict from an LLM reply (null if ambiguous). */
    static Boolean parseYesNo(String reply) {
        if (reply == null || reply.isBlank()) return null;
        String clean = reply.trim().toLowerCase(Locale.ROOT);
        String firstToken = NON_ALNUM.matcher(clean).replaceAll(" ").trim().split("\\s+")[0];
        if ("yes".equals(firstToken) || "true".equals(firstToken) || "hallucinated".equals(firstToken)) {
            return Boolean.TRUE;
        }
        if ("no".equals(firstToken) || "false".equals(firstToken) || "factual".equals(firstToken)
                || "supported".equals(firstToken)) {
            return Boolean.FALSE;
        }
        boolean hasYes = clean.contains("yes");
        boolean hasNo = clean.contains("no");
        if (hasYes && !hasNo) return Boolean.TRUE;
        if (hasNo && !hasYes) return Boolean.FALSE;
        return null;
    }
}
