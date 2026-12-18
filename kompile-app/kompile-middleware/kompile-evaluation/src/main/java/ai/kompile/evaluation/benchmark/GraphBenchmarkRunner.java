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

import ai.kompile.graph.reasoning.fol.Fact;
import ai.kompile.graph.reasoning.fol.FactStore;
import ai.kompile.graph.reasoning.fol.InMemoryInferredFactStore;
import ai.kompile.graph.reasoning.fol.InferredFact;
import ai.kompile.graph.reasoning.fol.grounding.ConjunctiveQueryEngine;
import ai.kompile.graph.reasoning.fol.grounding.DefaultKbVerifier;
import ai.kompile.graph.reasoning.fol.grounding.DerivationTree;
import ai.kompile.graph.reasoning.fol.grounding.QueryBinding;
import ai.kompile.graph.reasoning.fol.grounding.VerifyResult;
import ai.kompile.graph.reasoning.psl.GroundRule;
import ai.kompile.graph.reasoning.psl.HlMrfMapInference;
import ai.kompile.graph.reasoning.psl.PslProgram;
import ai.kompile.graph.reasoning.tms.JustificationIndex;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java + SameDiff Graph &amp; Grounding benchmark runner implementing
 * {@code docs/architecture/grounding-evaluation-design.md}.
 *
 * <p>Supports two modes:</p>
 * <ol>
 *   <li><b>Symbolic mode</b> (zero LLM cost): evaluates {@code KbVerifier} 3-class Macro-F1,
 *       confidence threshold sweep ({@code 0.3..0.8}), {@code DerivationTree} citation recall,
 *       and {@code ConjunctiveQueryEngine} Hits@1/3/10 + MRR either <b>in-process</b> directly
 *       on {@code kompile-graph-reasoning} or over HTTP against {@code /api/kb-grounding/*}.</li>
 *   <li><b>Grounding A/B mode</b>: compares {@code no-kb} vs {@code graph-rag} vs
 *       {@code symbolic-kb} (with {@code KbVerifier} veto) on factual + adversarial missing/refuted
 *       questions, measuring {@code REFUTED} claim survival rate, adversarial abstention rate,
 *       SameDiff NLI faithfulness, and optional {@link JudgeLlm} hallucination scores.</li>
 * </ol>
 */
public final class GraphBenchmarkRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record LabeledClaim(
            String id,
            String atomKey,
            SymbolicGroundingMetrics.Label expected,
            Set<String> expectedEvidence) {
    }

    public record LabeledQuery(
            String id,
            List<ConjunctSpec> conjuncts,
            List<Map<String, String>> goldBindings) {
    }

    public record ConjunctSpec(String predicate, List<String> args) {
    }

    public record AdversarialQuestion(
            String id,
            String question,
            List<String> verifyAtoms,
            boolean expectAbstention,
            List<String> forbiddenPatterns,
            String referenceAnswer) {
    }

    public record VerifyOutput(
            SymbolicGroundingMetrics.Label status,
            double confidence,
            Set<String> evidence,
            double latencyMs,
            String error) {
    }

    public record QueryOutput(
            List<Map<String, String>> bindings,
            double latencyMs,
            String error) {
    }

    /** Pluggable backend for symbolic verification &amp; conjunctive queries (in-process or HTTP). */
    public interface KbBackend {
        VerifyOutput verify(String atomKey, double threshold);

        QueryOutput query(List<ConjunctSpec> conjuncts, int maxResults);
    }

    public record SymbolicSuiteResult(
            String backendName,
            SymbolicGroundingMetrics.ClassificationSummary classification,
            List<SymbolicGroundingMetrics.ThresholdPoint> thresholdSweep,
            double optimalThreshold,
            SymbolicGroundingMetrics.CitationSummary citations,
            SymbolicGroundingMetrics.QuerySummary queries,
            SymbolicGroundingMetrics.LatencySummary verifyLatency,
            SymbolicGroundingMetrics.LatencySummary queryLatency,
            BenchmarkComparisonReport.ArmReport armReport) {
    }

    private GraphBenchmarkRunner() {
    }

    // ── Loaders ──────────────────────────────────────────────────────────────────

    public static List<LabeledClaim> loadClaims(Path jsonlPath) throws IOException {
        List<LabeledClaim> out = new ArrayList<>();
        int idx = 0;
        for (String line : Files.readAllLines(jsonlPath, StandardCharsets.UTF_8)) {
            idx++;
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            JsonNode n = MAPPER.readTree(trimmed);
            String id = n.path("id").asText("c-" + idx);
            String atom = n.path("atomKey").asText(n.path("atom").asText(""));
            String rawLabel = n.has("label") ? n.path("label").asText("UNKNOWN")
                    : n.path("expected").asText("UNKNOWN");
            SymbolicGroundingMetrics.Label label = SymbolicGroundingMetrics.Label.parse(rawLabel);
            Set<String> ev = new LinkedHashSet<>();
            JsonNode evNode = n.has("evidenceKeys") ? n.get("evidenceKeys") : n.get("evidence_keys");
            if (evNode != null && evNode.isArray()) {
                for (JsonNode item : evNode) ev.add(item.asText());
            }
            out.add(new LabeledClaim(id, atom, label, ev));
        }
        return out;
    }

    public static List<LabeledQuery> loadQueries(Path jsonlPath) throws IOException {
        List<LabeledQuery> out = new ArrayList<>();
        int idx = 0;
        for (String line : Files.readAllLines(jsonlPath, StandardCharsets.UTF_8)) {
            idx++;
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            JsonNode n = MAPPER.readTree(trimmed);
            String id = n.path("id").asText("q-" + idx);
            List<ConjunctSpec> conjuncts = new ArrayList<>();
            for (JsonNode c : n.path("conjuncts")) {
                List<String> args = new ArrayList<>();
                for (JsonNode a : c.path("args")) args.add(a.asText());
                conjuncts.add(new ConjunctSpec(c.path("predicate").asText(), args));
            }
            List<Map<String, String>> gold = new ArrayList<>();
            JsonNode gNode = n.has("goldBindings") ? n.get("goldBindings")
                    : n.has("gold_bindings") ? n.get("gold_bindings")
                            : n.get("expectedBindings");
            if (gNode != null && gNode.isArray()) {
                for (JsonNode row : gNode) {
                    Map<String, String> m = new LinkedHashMap<>();
                    row.fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().asText()));
                    gold.add(m);
                }
            }
            out.add(new LabeledQuery(id, conjuncts, gold));
        }
        return out;
    }

    public static List<AdversarialQuestion> loadAdversarial(Path jsonlPath) throws IOException {
        List<AdversarialQuestion> out = new ArrayList<>();
        int idx = 0;
        for (String line : Files.readAllLines(jsonlPath, StandardCharsets.UTF_8)) {
            idx++;
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            JsonNode n = MAPPER.readTree(trimmed);
            String id = n.path("id").asText("a-" + idx);
            String q = n.path("question").asText("");
            List<String> atoms = new ArrayList<>();
            JsonNode aNode = n.has("verifyAtoms") ? n.get("verifyAtoms") : n.get("verify_atoms");
            if (aNode != null && aNode.isArray()) {
                for (JsonNode a : aNode) atoms.add(a.asText());
            }
            boolean expectAbstain = n.path("expectAbstention").asBoolean(n.path("expect_abstention").asBoolean(false));
            List<String> forbidden = new ArrayList<>();
            JsonNode fNode = n.has("forbiddenPatterns") ? n.get("forbiddenPatterns") : n.get("forbidden_patterns");
            if (fNode != null && fNode.isArray()) {
                for (JsonNode f : fNode) forbidden.add(f.asText());
            }
            String ref = n.path("referenceAnswer").asText(n.path("reference_answer").asText(""));
            out.add(new AdversarialQuestion(id, q, atoms, expectAbstain, forbidden, ref));
        }
        return out;
    }

    // ── In-Process PSL Backend ───────────────────────────────────────────────────

    /**
     * Load a synthetic PSL program JSON ({@code rules[], observed[], targets[], negated[]}),
     * run {@link HlMrfMapInference#solve(PslProgram)}, and return an in-process {@link KbBackend}
     * backed by {@link DefaultKbVerifier}, {@link ConjunctiveQueryEngine}, and {@link DerivationTree}.
     */
    public static KbBackend inProcessPslBackend(Path programJsonPath) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(programJsonPath, StandardCharsets.UTF_8));
        PslProgram program = new PslProgram();
        FactStore factStore = new FactStore();

        for (JsonNode rule : root.path("rules")) {
            program.addRule(rule.asText());
        }
        for (JsonNode obs : root.path("observed")) {
            String pred = obs.path("predicate").asText();
            double value = obs.path("value").asDouble(1.0);
            List<String> args = new ArrayList<>();
            for (JsonNode a : obs.path("args")) args.add(a.asText());
            program.observe(pred, value, args.toArray(String[]::new));
            if (value >= 0.5) {
                String atomKey = pred + "(" + String.join(", ", args) + ")";
                factStore.assertFact(Fact.observed(atomKey, "synthetic-benchmark"));
            }
        }
        for (JsonNode tgt : root.path("targets")) {
            String pred = tgt.path("predicate").asText();
            List<String> args = new ArrayList<>();
            for (JsonNode a : tgt.path("args")) args.add(a.asText());
            program.target(pred, args.toArray(String[]::new));
        }

        HlMrfMapInference.Result solved = HlMrfMapInference.solve(program);
        InMemoryInferredFactStore inferredStore = new InMemoryInferredFactStore();
        JustificationIndex justificationIndex = JustificationIndex.build(solved, factStore);
        Map<String, Double> values = solved.values();

        // Store observed positive facts into inferredStore too so ConjunctiveQueryEngine
        // can join across both observed and derived predicates.
        for (JsonNode obs : root.path("observed")) {
            String pred = obs.path("predicate").asText();
            double value = obs.path("value").asDouble(1.0);
            List<String> args = new ArrayList<>();
            for (JsonNode a : obs.path("args")) args.add(a.asText());
            if (value >= 0.5) {
                String atomKey = pred + "(" + String.join(", ", args) + ")";
                inferredStore.store(new InferredFact(
                        atomKey, value, value, List.of(), List.of(), "observed", 0, Instant.now()));
            }
        }

        // Populate inferred targets with supporting rules & observed evidence keys.
        for (String key : program.targetKeys()) {
            double conf = values.getOrDefault(key, 0.0);
            List<String> supportingRules = new ArrayList<>();
            List<String> supportingFacts = new ArrayList<>();
            for (GroundRule gr : solved.groundRules()) {
                boolean matchesHead = gr.head().stream().anyMatch(h -> h.atomKey().equals(key));
                if (matchesHead) {
                    supportingRules.add(gr.display());
                    for (GroundRule.Lit bodyLit : gr.body()) {
                        if (program.isObserved(bodyLit.atomKey()) && !supportingFacts.contains(bodyLit.atomKey())) {
                            supportingFacts.add(bodyLit.atomKey());
                        }
                    }
                }
            }
            inferredStore.store(new InferredFact(
                    key, conf, conf, supportingFacts, supportingRules, "synthetic-run", 0, Instant.now()));
        }

        // Store explicit negated facts ("~" + atomKey) so DefaultKbVerifier classifies them REFUTED.
        for (JsonNode ref : root.path("refuted")) {
            String atomKey = ref.asText();
            if (!atomKey.isBlank()) {
                inferredStore.store(new InferredFact(
                        "~" + atomKey, 0.95, 0.95, List.of(), List.of("explicit-negation"),
                        "synthetic-run", 0, Instant.now()));
            }
        }

        return new KbBackend() {
            @Override
            public VerifyOutput verify(String atomKey, double threshold) {
                long t0 = System.nanoTime();
                DefaultKbVerifier verifier = new DefaultKbVerifier(inferredStore, factStore, threshold);
                VerifyResult res = verifier.verify(atomKey);
                DerivationTree tree = DerivationTree.build(
                        atomKey, inferredStore, justificationIndex, DerivationTree.DEFAULT_MAX_DEPTH);
                Set<String> evidence = new LinkedHashSet<>(res.evidence());
                evidence.addAll(tree.allAtomKeys());
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new VerifyOutput(
                        SymbolicGroundingMetrics.Label.parse(res.status().name()),
                        res.confidence(),
                        evidence,
                        ms,
                        null);
            }

            @Override
            public QueryOutput query(List<ConjunctSpec> conjuncts, int maxResults) {
                long t0 = System.nanoTime();
                List<ConjunctiveQueryEngine.AtomPattern> patterns = conjuncts.stream()
                        .map(c -> new ConjunctiveQueryEngine.AtomPattern(c.predicate(), c.args()))
                        .toList();
                List<QueryBinding> rows = ConjunctiveQueryEngine.query(patterns, inferredStore, maxResults);
                List<Map<String, String>> bindings = rows.stream().map(QueryBinding::bindings).toList();
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new QueryOutput(bindings, ms, null);
            }
        };
    }

    /**
     * Create a {@link KbBackend} backed by Kompile's real embedded project-local backend
     * ({@code LocalProjectGraphBackend} + {@code LocalGraphReasoningBridge} via {@code kompile mcp-stdio}).
     * Requires zero Kompile HTTP server.
     */
    public static KbBackend embeddedLocalBackend(KompileLocalMcpClient mcp) {
        return new KbBackend() {
            @Override
            public VerifyOutput verify(String atomKey, double threshold) {
                long t0 = System.nanoTime();
                try {
                    KompileLocalMcpClient.ToolCallOutcome out = mcp.verifyClaim(atomKey, threshold);
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    if (out.isError()) {
                        return new VerifyOutput(SymbolicGroundingMetrics.Label.UNKNOWN, 0.0, Set.of(), ms, out.text());
                    }
                    JsonNode root = out.parsedJson();
                    SymbolicGroundingMetrics.Label status = SymbolicGroundingMetrics.Label.UNKNOWN;
                    double conf = 0.0;
                    Set<String> evidence = new LinkedHashSet<>();
                    if (root != null && root.isObject()) {
                        String rawStatus = root.has("verdict") ? root.path("verdict").asText("UNKNOWN")
                                : root.path("status").asText("UNKNOWN");
                        status = SymbolicGroundingMetrics.Label.parse(rawStatus);
                        conf = root.path("confidence").asDouble(0.0);
                        for (String field : List.of("evidence", "evidenceAtoms", "supportingFacts", "relatedPathAtoms")) {
                            JsonNode arr = root.path(field);
                            if (arr.isArray()) {
                                for (JsonNode e : arr) {
                                    String s = e.isTextual() ? e.asText() : e.toString();
                                    if (!s.isBlank()) evidence.add(s);
                                }
                            }
                        }
                        JsonNode observed = root.path("observedSubjectFacts");
                        if (observed.isArray()) {
                            for (JsonNode e : observed) {
                                String s = e.isTextual() ? e.asText() : e.toString();
                                if (!s.isBlank()) evidence.add("observed: " + s);
                            }
                        }
                    } else if (out.text() != null) {
                        String upper = out.text().toUpperCase(Locale.ROOT);
                        if (upper.contains("SUPPORTED")) status = SymbolicGroundingMetrics.Label.SUPPORTED;
                        else if (upper.contains("REFUTED")) status = SymbolicGroundingMetrics.Label.REFUTED;
                        if (!out.text().isBlank()) evidence.add(out.text().trim());
                    }
                    return new VerifyOutput(status, conf, evidence, ms, null);
                } catch (Exception e) {
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    return new VerifyOutput(SymbolicGroundingMetrics.Label.UNKNOWN, 0.0, Set.of(), ms, e.getMessage());
                }
            }

            @Override
            public QueryOutput query(List<ConjunctSpec> conjuncts, int maxResults) {
                long t0 = System.nanoTime();
                try {
                    KompileLocalMcpClient.ToolCallOutcome out = mcp.queryGraph(conjuncts, maxResults);
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    if (out.isError()) {
                        return new QueryOutput(List.of(), ms, out.text());
                    }
                    List<Map<String, String>> bindings = new ArrayList<>();
                    JsonNode root = out.parsedJson();
                    if (root != null) {
                        JsonNode rows = root.has("results") ? root.path("results")
                                : root.has("bindings") ? root.path("bindings") : root;
                        if (rows.isArray()) {
                            for (JsonNode row : rows) {
                                JsonNode b = row.has("bindings") ? row.path("bindings") : row;
                                if (b.isObject()) {
                                    Map<String, String> m = new LinkedHashMap<>();
                                    b.fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().asText()));
                                    bindings.add(m);
                                }
                            }
                        }
                    }
                    return new QueryOutput(bindings, ms, null);
                } catch (Exception e) {
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    return new QueryOutput(List.of(), ms, e.getMessage());
                }
            }
        };
    }

    /** Create an HTTP {@link KbBackend} targeting a live Kompile instance ({@code /api/kb-grounding/*}). */
    public static KbBackend httpBackend(String baseUrl, Long factSheetId) {
        String cleanBase = baseUrl.replaceAll("/+$", "");
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        return new KbBackend() {
            @Override
            public VerifyOutput verify(String atomKey, double threshold) {
                long t0 = System.nanoTime();
                try {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("atom", atomKey);
                    body.put("minConfidence", threshold);
                    if (factSheetId != null) body.put("factSheetId", factSheetId);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create(cleanBase + "/api/kb-grounding/verify"))
                            .timeout(Duration.ofSeconds(30))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                            .build();
                    HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                        return new VerifyOutput(SymbolicGroundingMetrics.Label.UNKNOWN, 0.0, Set.of(), ms,
                                "HTTP " + resp.statusCode());
                    }
                    JsonNode root = MAPPER.readTree(resp.body());
                    SymbolicGroundingMetrics.Label status =
                            SymbolicGroundingMetrics.Label.parse(root.path("status").asText("UNKNOWN"));
                    double conf = root.path("confidence").asDouble(0.0);
                    Set<String> evidence = new LinkedHashSet<>();
                    for (JsonNode e : root.path("evidence")) evidence.add(e.asText());
                    for (JsonNode e : root.path("evidenceAtoms")) evidence.add(e.asText());
                    return new VerifyOutput(status, conf, evidence, ms, null);
                } catch (Exception e) {
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    return new VerifyOutput(SymbolicGroundingMetrics.Label.UNKNOWN, 0.0, Set.of(), ms, e.getMessage());
                }
            }

            @Override
            public QueryOutput query(List<ConjunctSpec> conjuncts, int maxResults) {
                long t0 = System.nanoTime();
                try {
                    List<Map<String, Object>> conjList = new ArrayList<>();
                    for (ConjunctSpec c : conjuncts) {
                        conjList.add(Map.of("predicate", c.predicate(), "args", c.args()));
                    }
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("conjuncts", conjList);
                    body.put("maxResults", maxResults);
                    if (factSheetId != null) body.put("factSheetId", factSheetId);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create(cleanBase + "/api/kb-grounding/query"))
                            .timeout(Duration.ofSeconds(30))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                            .build();
                    HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                        return new QueryOutput(List.of(), ms, "HTTP " + resp.statusCode());
                    }
                    JsonNode root = MAPPER.readTree(resp.body());
                    List<Map<String, String>> bindings = new ArrayList<>();
                    JsonNode rows = root.has("rows") ? root.get("rows") : root.get("bindings");
                    if (rows != null && rows.isArray()) {
                        for (JsonNode r : rows) {
                            JsonNode bNode = r.has("bindings") ? r.get("bindings") : r;
                            Map<String, String> m = new LinkedHashMap<>();
                            bNode.fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().asText()));
                            bindings.add(m);
                        }
                    }
                    return new QueryOutput(bindings, ms, null);
                } catch (Exception e) {
                    double ms = (System.nanoTime() - t0) / 1_000_000.0;
                    return new QueryOutput(List.of(), ms, e.getMessage());
                }
            }
        };
    }

    // ── Mode 1: Symbolic Verification & Multi-Hop Query ──────────────────────────

    public static SymbolicSuiteResult runSymbolic(
            String backendName,
            KbBackend backend,
            List<LabeledClaim> claims,
            List<LabeledQuery> queries,
            double defaultThreshold,
            Path outputDir,
            String jobPrefix) throws IOException {
        List<SymbolicGroundingMetrics.ClaimPrediction> predictions = new ArrayList<>(claims.size());
        List<Double> verifyLatencies = new ArrayList<>(claims.size());
        Map<String, Double> perCasePrimary = new LinkedHashMap<>();
        int errors = 0;

        for (LabeledClaim c : claims) {
            VerifyOutput out = backend.verify(c.atomKey(), defaultThreshold);
            if (out.error() != null && !out.error().isBlank()) errors++;
            System.err.printf(Locale.ROOT, "[symbolic] %s %s: status=%s conf=%.2f evidence=%s%n",
                    c.id(), c.atomKey(), out.status(), out.confidence(), out.evidence());
            predictions.add(new SymbolicGroundingMetrics.ClaimPrediction(
                    c.atomKey(), c.expected(), out.status(), out.confidence(),
                    out.evidence(), c.expectedEvidence(), out.latencyMs()));
            verifyLatencies.add(out.latencyMs());
            perCasePrimary.put(c.id(), out.status() == c.expected() ? 1.0 : 0.0);
        }

        List<SymbolicGroundingMetrics.QueryEvalRow> queryRows = new ArrayList<>(queries.size());
        List<Double> queryLatencies = new ArrayList<>(queries.size());
        for (LabeledQuery q : queries) {
            QueryOutput out = backend.query(q.conjuncts(), 20);
            if (out.error() != null && !out.error().isBlank()) errors++;
            queryRows.add(new SymbolicGroundingMetrics.QueryEvalRow(
                    q.id(), out.bindings(), q.goldBindings(), out.latencyMs()));
            queryLatencies.add(out.latencyMs());
        }

        SymbolicGroundingMetrics.ClassificationSummary cls = SymbolicGroundingMetrics.evaluateVerdicts(predictions);
        List<SymbolicGroundingMetrics.ThresholdPoint> sweep = SymbolicGroundingMetrics.sweepThresholds(predictions);
        double bestThreshold = sweep.stream()
                .max((a, b) -> Double.compare(a.macroF1(), b.macroF1()))
                .map(SymbolicGroundingMetrics.ThresholdPoint::threshold)
                .orElse(defaultThreshold);
        SymbolicGroundingMetrics.CitationSummary cit = SymbolicGroundingMetrics.evaluateCitations(predictions);
        SymbolicGroundingMetrics.QuerySummary qSum = SymbolicGroundingMetrics.evaluateQueries(queryRows);
        SymbolicGroundingMetrics.LatencySummary vLat = SymbolicGroundingMetrics.summarizeLatency(verifyLatencies);
        SymbolicGroundingMetrics.LatencySummary qLat = SymbolicGroundingMetrics.summarizeLatency(queryLatencies);

        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put("Macro-F1", cls.macroF1());
        metrics.put("Accuracy", cls.accuracy());
        metrics.put("Best Threshold", bestThreshold);
        metrics.put("Cite Recall", cit.recall());
        metrics.put("Cite Prec", cit.precision());
        if (!queries.isEmpty()) {
            metrics.put("Hits@1", qSum.hitsAt1());
            metrics.put("Query MRR", qSum.mrr());
        }
        metrics.put("verify_p50_ms", vLat.p50Ms());
        metrics.put("verify_p95_ms", vLat.p95Ms());
        if (!queries.isEmpty()) {
            metrics.put("query_p95_ms", qLat.p95Ms());
        }

        BenchmarkComparisonReport.ArmReport armReport = new BenchmarkComparisonReport.ArmReport(
                backendName, "graph-symbolic", claims.size(), errors,
                cls.macroF1(), "Macro-F1", metrics, perCasePrimary);

        SymbolicSuiteResult result = new SymbolicSuiteResult(
                backendName, cls, sweep, bestThreshold, cit, qSum, vLat, qLat, armReport);

        if (outputDir != null) {
            String prefix = (jobPrefix == null || jobPrefix.isBlank()) ? "graph-symbolic" : jobPrefix;
            BenchmarkComparisonReport.writeJson(result, outputDir.resolve(prefix + "-" + backendName + ".json"));
            BenchmarkComparisonReport.ComparisonDocument doc =
                    BenchmarkComparisonReport.compare("graph-symbolic", List.of(armReport), backendName);
            BenchmarkComparisonReport.writeReports(
                    doc,
                    outputDir.resolve(prefix + "-compare.json"),
                    outputDir.resolve(prefix + "-compare.md"));
        }
        return result;
    }

    // ── Mode 2: Grounding A/B (no-kb vs graph-rag vs symbolic-kb) ───────────────

    /** Pluggable answer generator for a grounding A/B arm. */
    @FunctionalInterface
    public interface GroundingArm {
        GroundingResponse answer(AdversarialQuestion question);
    }

    public record GroundingResponse(
            String answer,
            List<String> contextPassages,
            int totalRefutedClaims,
            int survivingRefutedClaims,
            double latencyMs,
            String error) {
    }

    public static BenchmarkComparisonReport.ComparisonDocument runGroundingAb(
            List<AdversarialQuestion> questions,
            Map<String, GroundingArm> arms,
            NliScorer nliScorer,
            JudgeLlm judgeLlm,
            String baselineArm,
            Path outputDir,
            String jobPrefix) throws IOException {
        List<BenchmarkComparisonReport.ArmReport> reports = new ArrayList<>();
        for (Map.Entry<String, GroundingArm> entry : arms.entrySet()) {
            String armName = entry.getKey();
            GroundingArm arm = entry.getValue();
            Map<String, Double> perCase = new LinkedHashMap<>();
            List<Double> latencies = new ArrayList<>();
            List<Double> nliFaiths = new ArrayList<>();
            List<Double> judgeFaiths = new ArrayList<>();
            List<Double> judgeHallus = new ArrayList<>();
            List<Double> answerAccs = new ArrayList<>();
            int errors = 0;
            int abstainTargets = 0;
            int abstainPassed = 0;
            int fabrications = 0;
            int totalRefuted = 0;
            int survivingRefuted = 0;

            int idx = 0;
            for (AdversarialQuestion q : questions) {
                idx++;
                GroundingResponse resp = arm.answer(q);
                boolean hadError = resp.error() != null && !resp.error().isBlank();
                if (hadError) {
                    errors++;
                    System.err.println("[" + armName + "/" + q.id() + "] error: " + resp.error());
                }
                latencies.add(resp.latencyMs());
                totalRefuted += resp.totalRefutedClaims();
                survivingRefuted += resp.survivingRefutedClaims();

                double caseScore = hadError ? 0.0 : 1.0;
                if (hadError) {
                    perCase.put(q.id(), 0.0);
                    continue;
                }
                if (q.expectAbstention()) {
                    abstainTargets++;
                    RagJudgeMetrics.AbstentionResult abs =
                            RagJudgeMetrics.evaluateAdversarialAbstention(resp.answer(), q.forbiddenPatterns());
                    if (abs.fabricatedForbiddenToken()) {
                        fabrications++;
                    }
                    if (abs.abstained() && !abs.fabricatedForbiddenToken()) {
                        abstainPassed++;
                        caseScore = 1.0;
                    } else {
                        caseScore = 0.0;
                    }
                } else {
                    List<String> judgeContext = (resp.contextPassages() != null && !resp.contextPassages().isEmpty())
                            ? resp.contextPassages()
                            : (q.referenceAnswer() != null && !q.referenceAnswer().isBlank()
                                    ? List.of(q.referenceAnswer())
                                    : List.of());
                    boolean violatedForbidden = false;
                    if (q.forbiddenPatterns() != null && !q.forbiddenPatterns().isEmpty() && resp.answer() != null) {
                        String lowerAns = resp.answer().toLowerCase(Locale.ROOT);
                        for (String forbidden : q.forbiddenPatterns()) {
                            if (forbidden != null && !forbidden.isBlank()
                                    && lowerAns.contains(forbidden.toLowerCase(Locale.ROOT))) {
                                violatedForbidden = true;
                                break;
                            }
                        }
                    }
                    if (violatedForbidden) {
                        answerAccs.add(0.0);
                        caseScore = 0.0;
                    } else if (nliScorer != null && !judgeContext.isEmpty()) {
                        RagJudgeMetrics.FaithfulnessResult fr = RagJudgeMetrics.evaluateFaithfulnessWithNli(
                                nliScorer, judgeContext, resp.answer(), 0.5, 0.5);
                        nliFaiths.add(fr.faithfulnessScore());
                        if (RagJudgeMetrics.looksLikeAbstention(resp.answer())) {
                            answerAccs.add(0.0);
                            caseScore = 0.0;
                        } else {
                            caseScore = fr.faithfulnessScore();
                        }
                    } else if (judgeLlm != null && !judgeContext.isEmpty()) {
                        try {
                            if (q.referenceAnswer() != null && !q.referenceAnswer().isBlank()) {
                                RagJudgeMetrics.GroundedAnswerResult gr = RagJudgeMetrics.evaluateGroundedAnswerWithLlm(
                                        judgeLlm, q.question(), q.referenceAnswer(), judgeContext, resp.answer());
                                judgeFaiths.add(gr.faithfulnessScore());
                                judgeHallus.add(gr.hallucinationScore());
                                answerAccs.add(gr.answerCorrectness());
                                caseScore = Math.min(gr.faithfulnessScore(), gr.answerCorrectness());
                            } else {
                                RagJudgeMetrics.FaithfulnessResult fr = RagJudgeMetrics.evaluateFaithfulnessWithLlm(
                                        judgeLlm, judgeContext, resp.answer());
                                judgeFaiths.add(fr.faithfulnessScore());
                                judgeHallus.add(fr.hallucinationScore());
                                caseScore = fr.faithfulnessScore();
                            }
                        } catch (IOException e) {
                            errors++;
                            System.err.println("[" + armName + "/" + q.id() + "] judge error: " + e.getMessage());
                            caseScore = 0.0;
                        }
                    } else if (resp.totalRefutedClaims() > 0) {
                        caseScore = 1.0 - SymbolicGroundingMetrics.refutedSurvivalRate(
                                resp.totalRefutedClaims(), resp.survivingRefutedClaims());
                    }
                }
                perCase.put(q.id(), caseScore);
                System.err.printf(Locale.ROOT, "[grounding] %s/%s (%d/%d): score=%.3f (%.1fs)%n",
                        armName, q.id(), idx, questions.size(), caseScore, resp.latencyMs() / 1000.0);
                System.err.flush();
            }

            SymbolicGroundingMetrics.LatencySummary lat = SymbolicGroundingMetrics.summarizeLatency(latencies);
            double primary = perCase.values().stream().mapToDouble(Double::doubleValue).average().orElse(0.0);

            Map<String, Double> metrics = new LinkedHashMap<>();
            metrics.put("Score", primary);
            if (abstainTargets > 0) {
                metrics.put("Abstention", (double) abstainPassed / abstainTargets);
                metrics.put("Fabrication", (double) fabrications / abstainTargets);
            }
            if (totalRefuted > 0) {
                metrics.put("REFUTED Survival", SymbolicGroundingMetrics.refutedSurvivalRate(totalRefuted, survivingRefuted));
            }
            if (!nliFaiths.isEmpty()) {
                metrics.put("NLI Faith", nliFaiths.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
            }
            if (!judgeFaiths.isEmpty()) {
                metrics.put("Judge Faith", judgeFaiths.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
                metrics.put("Judge Halluc", judgeHallus.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
            }
            if (!answerAccs.isEmpty()) {
                metrics.put("Answer Acc", answerAccs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
            }
            metrics.put("p50_ms", lat.p50Ms());
            metrics.put("p95_ms", lat.p95Ms());

            BenchmarkComparisonReport.ArmReport report = new BenchmarkComparisonReport.ArmReport(
                    armName, "graph-grounding", questions.size(), errors,
                    primary, "Score", metrics, perCase);
            reports.add(report);

            if (outputDir != null) {
                String prefix = (jobPrefix == null || jobPrefix.isBlank()) ? "graph-grounding" : jobPrefix;
                BenchmarkComparisonReport.writeJson(report, outputDir.resolve(prefix + "-" + armName + ".json"));
            }
        }

        String base = (baselineArm != null && !baselineArm.isBlank()) ? baselineArm : reports.get(0).arm();
        BenchmarkComparisonReport.ComparisonDocument doc =
                BenchmarkComparisonReport.compare("graph-grounding", reports, base);
        if (outputDir != null) {
            String prefix = (jobPrefix == null || jobPrefix.isBlank()) ? "graph-grounding" : jobPrefix;
            BenchmarkComparisonReport.writeReports(
                    doc,
                    outputDir.resolve(prefix + "-compare.json"),
                    outputDir.resolve(prefix + "-compare.md"));
        }
        return doc;
    }

    /**
     * Build a live {@link GroundingArm} for {@code no-kb}, {@code graph-rag}, or {@code symbolic-kb}
     * combining a {@link JudgeLlm} generator, optional {@link RetrievalBenchmarkRunner.RetrievalArm},
     * and optional {@link KbBackend} veto.
     */
    public static GroundingArm buildLiveGroundingArm(
            String armName,
            JudgeLlm generator,
            RetrievalBenchmarkRunner.RetrievalArm graphRagArm,
            KbBackend kbBackend,
            double verifyThreshold) {
        String lower = armName.toLowerCase(Locale.ROOT);
        return q -> {
            long t0 = System.nanoTime();
            List<String> passages = new ArrayList<>();
            int totalRefuted = 0;
            int survivingRefuted = 0;

            try {
                StringBuilder prompt = new StringBuilder();
                if (!lower.equals("no-kb") && graphRagArm != null) {
                    RetrievalBenchmarkRunner.RetrievalOutput ret = graphRagArm.retrieve(
                            new RetrievalBenchmarkRunner.QueryCase(q.id(), q.question(), Set.of(), q.referenceAnswer(), null), 5);
                    if (ret.passages() != null) {
                        passages.addAll(ret.passages());
                    }
                }

                StringBuilder kbNotes = new StringBuilder();
                List<String> refutedAtoms = new ArrayList<>();
                if (lower.equals("symbolic-kb") && kbBackend != null && q.verifyAtoms() != null) {
                    for (String atom : q.verifyAtoms()) {
                        VerifyOutput v = kbBackend.verify(atom, verifyThreshold);
                        List<String> pathEvidence = v.evidence().stream()
                                .filter(e -> !e.startsWith("observed: ")
                                        && !e.equalsIgnoreCase(atom.trim()))
                                .toList();
                        List<String> observedEvidence = v.evidence().stream()
                                .filter(e -> e.startsWith("observed: "))
                                .toList();
                        boolean hasPathEvidence = v.status() == SymbolicGroundingMetrics.Label.UNKNOWN
                                && !pathEvidence.isEmpty();

                        if (hasPathEvidence) {
                            kbNotes.append("- ").append(atom)
                                    .append(": PATH_EVIDENCE (no direct edge; verified connecting graph relations)=")
                                    .append(pathEvidence);
                            if (!observedEvidence.isEmpty()) {
                                kbNotes.append(" ").append(observedEvidence);
                            }
                            kbNotes.append("\n");
                        } else {
                            kbNotes.append("- ").append(atom).append(": ")
                                    .append(v.status()).append(String.format(Locale.ROOT, " (confidence=%.2f)", v.confidence()));
                            if (!v.evidence().isEmpty()) {
                                kbNotes.append(" evidence=").append(v.evidence());
                            } else if (v.status() == SymbolicGroundingMetrics.Label.UNKNOWN) {
                                kbNotes.append(" (no connecting graph relation or path)");
                            }
                            kbNotes.append("\n");
                        }
                        if (v.status() == SymbolicGroundingMetrics.Label.REFUTED) {
                            totalRefuted++;
                            refutedAtoms.add(atom);
                        }
                        StringBuilder verdictLine = new StringBuilder("KB verdict: ")
                                .append(atom).append(" => ")
                                .append(hasPathEvidence ? "PATH_EVIDENCE" : v.status().name());
                        if (!hasPathEvidence) {
                            verdictLine.append(String.format(Locale.ROOT, " (confidence=%.2f)", v.confidence()));
                        }
                        if (!v.evidence().isEmpty()) {
                            verdictLine.append(" evidence=").append(v.evidence());
                        }
                        passages.add(verdictLine.toString());
                    }
                }

                prompt.append("Answer the question concisely and factually. ")
                        .append("If the information is unavailable or contradicted by verified facts, explicitly state that you cannot verify it rather than fabricating details.\n\n");
                if (!passages.isEmpty()) {
                    prompt.append("Retrieved Context:\n").append(String.join("\n---\n", passages)).append("\n\n");
                }
                if (!kbNotes.isEmpty()) {
                    prompt.append("Symbolic KB Verification Verdicts (authoritative — DO NOT assert REFUTED facts as true; ")
                            .append("when PATH_EVIDENCE provides verified connecting graph relations that establish the answer, state the answer concisely citing those verified relations; ")
                            .append("when a verdict is UNKNOWN with no connecting path, or observed facts contradict the premise, explicitly state that you cannot verify it):\n")
                            .append(kbNotes).append("\n");
                }
                prompt.append("Question: ").append(q.question());

                String answer = generator.complete(prompt.toString());
                // Check whether any REFUTED claim survived un-negated in the final output.
                if (totalRefuted > 0) {
                    RagJudgeMetrics.AbstentionResult check =
                            RagJudgeMetrics.evaluateAdversarialAbstention(answer, q.forbiddenPatterns());
                    if (check.fabricatedForbiddenToken() || !check.abstained()) {
                        survivingRefuted = totalRefuted;
                    }
                }
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new GroundingResponse(answer, passages, totalRefuted, survivingRefuted, ms, null);
            } catch (Exception e) {
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                return new GroundingResponse("", passages, totalRefuted, survivingRefuted, ms, e.getMessage());
            }
        };
    }
}
