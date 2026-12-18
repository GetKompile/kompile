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

import ai.kompile.evaluation.RetrievalMetrics;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java + SameDiff retrieval benchmark runner.
 *
 * <p>Evaluates one or more retrieval arms (e.g. {@code knowledge}, {@code graph-local},
 * {@code graph-global}, {@code graph-hybrid}, {@code graph-compact}, or custom arms)
 * against a JSONL query dataset. Always computes deterministic IR metrics
 * ({@link RetrievalMetrics}: Recall@1/5/10, Precision@5, MRR, nDCG@10, p50/p95 latency)
 * with zero LLM cost, and optionally layers SameDiff NLI faithfulness, SameDiff
 * embedding relevancy, and/or RAGAS-equivalent {@link JudgeLlm} scoring.</p>
 */
public final class RetrievalBenchmarkRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record QueryCase(
            String id,
            String query,
            Set<String> relevantDocIds,
            String referenceAnswer,
            String topic) {
    }

    public record RetrievalOutput(
            List<String> docIds,
            List<String> passages,
            String answer,
            double latencyMs,
            String error) {
    }

    @FunctionalInterface
    public interface RetrievalArm {
        RetrievalOutput retrieve(QueryCase queryCase, int topK);
    }

    public record RunOptions(
            int topK,
            NliScorer nliScorer,
            EmbeddingScorer embeddingScorer,
            JudgeLlm judgeLlm,
            String baselineArm,
            Path outputDir,
            String jobPrefix) {
    }

    public record CaseResult(
            String id,
            double recallAt1,
            double recallAt5,
            double recallAt10,
            double precisionAt5,
            double reciprocalRank,
            double ndcgAt10,
            double latencyMs,
            Double nliFaithfulness,
            Double embedRelevancy,
            Double judgeContextPrecision,
            Double judgeContextRecall,
            Double judgeFaithfulness,
            String error) {
    }

    private RetrievalBenchmarkRunner() {
    }

    public static List<QueryCase> loadDataset(Path jsonlPath) throws IOException {
        List<QueryCase> cases = new ArrayList<>();
        int lineNum = 0;
        for (String line : Files.readAllLines(jsonlPath, StandardCharsets.UTF_8)) {
            lineNum++;
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            JsonNode node = MAPPER.readTree(trimmed);
            String id = node.path("id").asText("q-" + lineNum);
            String query = node.path("query").asText("");
            Set<String> rel = new LinkedHashSet<>();
            JsonNode relNode = node.has("relevantDocIds") ? node.get("relevantDocIds") : node.get("relevant_doc_ids");
            if (relNode != null && relNode.isArray()) {
                for (JsonNode r : relNode) {
                    rel.add(r.asText());
                }
            }
            String ref = node.has("referenceAnswer")
                    ? node.path("referenceAnswer").asText("")
                    : node.path("reference_answer").asText("");
            String topic = node.has("topic") && !node.get("topic").isNull() ? node.get("topic").asText() : null;
            cases.add(new QueryCase(id, query, rel, ref, topic));
        }
        return cases;
    }

    public static BenchmarkComparisonReport.ComparisonDocument run(
            List<QueryCase> dataset,
            Map<String, RetrievalArm> arms,
            RunOptions options) throws IOException {
        List<BenchmarkComparisonReport.ArmReport> reports = new ArrayList<>();
        for (Map.Entry<String, RetrievalArm> entry : arms.entrySet()) {
            String armName = entry.getKey();
            RetrievalArm arm = entry.getValue();
            BenchmarkComparisonReport.ArmReport report = runArm(armName, dataset, arm, options);
            reports.add(report);
        }
        String baseline = (options.baselineArm() != null && !options.baselineArm().isBlank())
                ? options.baselineArm()
                : reports.get(0).arm();
        BenchmarkComparisonReport.ComparisonDocument comparison =
                BenchmarkComparisonReport.compare("retrieval", reports, baseline);

        if (options.outputDir() != null) {
            String prefix = (options.jobPrefix() == null || options.jobPrefix().isBlank())
                    ? "retrieval"
                    : options.jobPrefix();
            BenchmarkComparisonReport.writeReports(
                    comparison,
                    options.outputDir().resolve(prefix + "-compare.json"),
                    options.outputDir().resolve(prefix + "-compare.md"));
        }
        return comparison;
    }

    private static BenchmarkComparisonReport.ArmReport runArm(
            String armName,
            List<QueryCase> dataset,
            RetrievalArm arm,
            RunOptions options) throws IOException {
        int topK = Math.max(1, options.topK());
        List<CaseResult> caseResults = new ArrayList<>(dataset.size());
        Map<String, Double> perCasePrimary = new LinkedHashMap<>();
        List<Double> latencies = new ArrayList<>(dataset.size());
        List<Double> nliFaiths = new ArrayList<>();
        List<Double> embedRels = new ArrayList<>();
        List<Double> judgePrecs = new ArrayList<>();
        List<Double> judgeRecs = new ArrayList<>();
        List<Double> judgeFaiths = new ArrayList<>();

        int errors = 0;
        double sumR1 = 0, sumR5 = 0, sumR10 = 0, sumP5 = 0, sumMrr = 0, sumNdcg10 = 0;

        for (QueryCase qc : dataset) {
            RetrievalOutput out = arm.retrieve(qc, topK);
            if (out.error() != null && !out.error().isBlank()) {
                errors++;
            }
            List<String> ids = out.docIds() == null ? List.of() : out.docIds();
            double r1 = RetrievalMetrics.recallAtK(ids, qc.relevantDocIds(), 1);
            double r5 = RetrievalMetrics.recallAtK(ids, qc.relevantDocIds(), 5);
            double r10 = RetrievalMetrics.recallAtK(ids, qc.relevantDocIds(), 10);
            double p5 = RetrievalMetrics.precisionAtK(ids, qc.relevantDocIds(), 5);
            double rr = RetrievalMetrics.reciprocalRank(ids, qc.relevantDocIds());
            double ndcg10 = RetrievalMetrics.ndcgAtK(ids, qc.relevantDocIds(), 10);

            sumR1 += r1;
            sumR5 += r5;
            sumR10 += r10;
            sumP5 += p5;
            sumMrr += rr;
            sumNdcg10 += ndcg10;
            latencies.add(out.latencyMs());
            perCasePrimary.put(qc.id(), ndcg10);

            String answerOrTop = (out.answer() != null && !out.answer().isBlank())
                    ? out.answer()
                    : (out.passages() != null && !out.passages().isEmpty() ? out.passages().get(0) : "");

            Double nliFaith = null;
            if (options.nliScorer() != null && !answerOrTop.isBlank() && out.passages() != null && !out.passages().isEmpty()) {
                RagJudgeMetrics.FaithfulnessResult fr = RagJudgeMetrics.evaluateFaithfulnessWithNli(
                        options.nliScorer(), out.passages(), answerOrTop, 0.5, 0.5);
                nliFaith = fr.faithfulnessScore();
                nliFaiths.add(nliFaith);
            }

            Double embedRel = null;
            if (options.embeddingScorer() != null && !answerOrTop.isBlank()) {
                embedRel = RagJudgeMetrics.evaluateAnswerRelevancy(qc.query(), answerOrTop, options.embeddingScorer(), null);
                embedRels.add(embedRel);
            }

            Double jPrec = null;
            Double jRec = null;
            Double jFaith = null;
            if (options.judgeLlm() != null && out.passages() != null && !out.passages().isEmpty()) {
                try {
                    RagJudgeMetrics.ContextScores cs = RagJudgeMetrics.evaluateContextWithLlm(
                            options.judgeLlm(), qc.query(), qc.referenceAnswer(), out.passages());
                    jPrec = cs.contextPrecision();
                    jRec = cs.contextRecall();
                    judgePrecs.add(jPrec);
                    judgeRecs.add(jRec);
                    if (!answerOrTop.isBlank()) {
                        RagJudgeMetrics.FaithfulnessResult fr = RagJudgeMetrics.evaluateFaithfulnessWithLlm(
                                options.judgeLlm(), out.passages(), answerOrTop);
                        jFaith = fr.faithfulnessScore();
                        judgeFaiths.add(jFaith);
                    }
                } catch (IOException ignored) {
                    errors++;
                }
            }

            caseResults.add(new CaseResult(
                    qc.id(), r1, r5, r10, p5, rr, ndcg10, out.latencyMs(),
                    nliFaith, embedRel, jPrec, jRec, jFaith, out.error()));
        }

        int n = Math.max(1, dataset.size());
        SymbolicGroundingMetrics.LatencySummary lat = SymbolicGroundingMetrics.summarizeLatency(latencies);

        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put("nDCG@10", sumNdcg10 / n);
        metrics.put("MRR", sumMrr / n);
        metrics.put("Recall@1", sumR1 / n);
        metrics.put("Recall@5", sumR5 / n);
        metrics.put("Recall@10", sumR10 / n);
        metrics.put("Prec@5", sumP5 / n);
        if (!nliFaiths.isEmpty()) {
            metrics.put("NLI Faith", mean(nliFaiths));
        }
        if (!embedRels.isEmpty()) {
            metrics.put("Embed Rel", mean(embedRels));
        }
        if (!judgePrecs.isEmpty()) {
            metrics.put("Ctx Prec", mean(judgePrecs));
            metrics.put("Ctx Rec", mean(judgeRecs));
        }
        if (!judgeFaiths.isEmpty()) {
            metrics.put("Judge Faith", mean(judgeFaiths));
        }
        metrics.put("p50_ms", lat.p50Ms());
        metrics.put("p95_ms", lat.p95Ms());

        if (options.outputDir() != null) {
            String prefix = (options.jobPrefix() == null || options.jobPrefix().isBlank())
                    ? "retrieval"
                    : options.jobPrefix();
            Map<String, Object> armPayload = new LinkedHashMap<>();
            armPayload.put("schema", "kompile-retrieval-eval/1");
            armPayload.put("arm", armName);
            armPayload.put("metrics", metrics);
            armPayload.put("cases", caseResults);
            BenchmarkComparisonReport.writeJson(
                    armPayload, options.outputDir().resolve(prefix + "-" + armName + ".json"));
        }

        return new BenchmarkComparisonReport.ArmReport(
                armName, "retrieval", dataset.size(), errors,
                sumNdcg10 / n, "nDCG@10", metrics, perCasePrimary);
    }

    /**
     * Create an embedded project-local {@link RetrievalArm} backed by {@code kompile mcp-stdio}
     * ({@code LocalProjectRagSearch} + {@code LocalProjectGraphBackend} — zero HTTP server).
     */
    public static RetrievalArm embeddedLocalArm(String armName, KompileLocalMcpClient mcp) {
        String lower = armName.toLowerCase(Locale.ROOT);
        return (qc, topK) -> {
            long t0 = System.nanoTime();
            try {
                KompileLocalMcpClient.ToolCallOutcome out;
                if (lower.startsWith("graph")) {
                    out = mcp.graphSearch(qc.query(), topK);
                } else if (lower.equals("knowledge") || lower.equals("hybrid")) {
                    out = mcp.knowledgeSearch(qc.query(), topK);
                } else {
                    out = mcp.ragSearch(qc.query(), topK);
                }
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                if (out.isError()) {
                    return new RetrievalOutput(List.of(), List.of(), "", ms, out.text());
                }
                List<String> ids = new ArrayList<>();
                List<String> passages = new ArrayList<>();
                JsonNode root = out.parsedJson();
                if (root != null) {
                    extractDocs(root.path("results"), ids, passages);
                    extractDocs(root.path("documents"), ids, passages);
                    extractDocs(root.path("chunks"), ids, passages);
                    extractDocs(root.path("entities"), ids, passages);
                }
                if (passages.isEmpty() && out.text() != null && !out.text().isBlank()) {
                    passages.add(out.text().trim());
                }
                return new RetrievalOutput(ids, passages, "", ms, null);
            } catch (Exception e) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new RetrievalOutput(List.of(), List.of(), "", ms, e.getMessage());
            }
        };
    }

    /** Create an HTTP {@link RetrievalArm} targeting a live Kompile instance. */
    public static RetrievalArm httpArm(String armName, String baseUrl, Long factSheetId) {
        String cleanBase = baseUrl.replaceAll("/+$", "");
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        String lower = armName.toLowerCase(Locale.ROOT);

        if (lower.equals("knowledge") || lower.equals("dense") || lower.equals("bm25") || lower.equals("hybrid")) {
            return (qc, topK) -> callKnowledgeSearch(client, cleanBase, qc, topK);
        }
        String searchType = switch (lower) {
            case "graph-global" -> "GLOBAL";
            case "graph-hybrid", "graph-compact" -> "HYBRID";
            default -> "LOCAL";
        };
        String contextMode = lower.equals("graph-compact") ? "COMPACT_GRAPH" : "LEGACY_TEXT";
        return (qc, topK) -> callGraphRagSearch(client, cleanBase, qc, topK, searchType, contextMode, factSheetId);
    }

    private static RetrievalOutput callKnowledgeSearch(
            HttpClient client, String baseUrl, QueryCase qc, int topK) {
        long t0 = System.nanoTime();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("query", qc.query());
            body.put("maxResults", topK);
            if (qc.topic() != null) {
                body.put("topic", qc.topic());
            }
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/knowledge/search"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return new RetrievalOutput(List.of(), List.of(), "", ms, "HTTP " + resp.statusCode());
            }
            JsonNode root = MAPPER.readTree(resp.body());
            List<String> ids = new ArrayList<>();
            List<String> passages = new ArrayList<>();
            extractDocs(root.path("results"), ids, passages);
            extractDocs(root.path("documents"), ids, passages);
            extractDocs(root.path("chunks"), ids, passages);
            String answer = root.path("answer").asText("");
            return new RetrievalOutput(ids, passages, answer, ms, null);
        } catch (Exception e) {
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            return new RetrievalOutput(List.of(), List.of(), "", ms, e.getMessage());
        }
    }

    private static RetrievalOutput callGraphRagSearch(
            HttpClient client,
            String baseUrl,
            QueryCase qc,
            int topK,
            String searchType,
            String contextMode,
            Long factSheetId) {
        long t0 = System.nanoTime();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("query", qc.query());
            body.put("searchType", searchType);
            body.put("maxResults", topK);
            body.put("contextMode", contextMode);
            if (factSheetId != null) {
                body.put("factSheetId", factSheetId);
            }
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/graph-rag/search"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return new RetrievalOutput(List.of(), List.of(), "", ms, "HTTP " + resp.statusCode());
            }
            JsonNode root = MAPPER.readTree(resp.body());
            List<String> ids = new ArrayList<>();
            List<String> passages = new ArrayList<>();
            extractDocs(root.path("sourceChunks"), ids, passages);
            extractDocs(root.path("entities"), ids, passages);
            String context = root.path("context").asText("");
            if (passages.isEmpty() && !context.isBlank()) {
                passages.add(context);
            }
            String answer = root.path("answer").asText("");
            return new RetrievalOutput(ids, passages, answer, ms, null);
        } catch (Exception e) {
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            return new RetrievalOutput(List.of(), List.of(), "", ms, e.getMessage());
        }
    }

    private static void extractDocs(JsonNode array, List<String> ids, List<String> passages) {
        if (array == null || !array.isArray()) {
            return;
        }
        for (JsonNode item : array) {
            String id = firstNonBlank(
                    item.path("docId").asText(""),
                    item.path("documentId").asText(""),
                    item.path("id").asText(""),
                    item.path("name").asText(""),
                    item.path("title").asText(""));
            if (!id.isBlank() && !ids.contains(id)) {
                ids.add(id);
            }
            String text = firstNonBlank(
                    item.path("text").asText(""),
                    item.path("content").asText(""),
                    item.path("snippet").asText(""),
                    item.path("description").asText(""));
            if (!text.isBlank()) {
                passages.add(text);
            }
        }
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return "";
    }

    private static double mean(List<Double> values) {
        double s = 0.0;
        for (double v : values) {
            s += v;
        }
        return values.isEmpty() ? 0.0 : s / values.size();
    }
}
