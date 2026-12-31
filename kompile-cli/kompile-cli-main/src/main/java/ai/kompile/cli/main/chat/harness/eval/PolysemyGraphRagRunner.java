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
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * First-class native multi-hop GraphRAG entity-disambiguation benchmark runner for
 * {@code kompile eval polysemy-graphrag} (aliases {@code polysemyqa}, {@code denom},
 * {@code entity-disambiguation}).
 *
 * <p>Grounded in <b>PolysemyQA / DeNoM</b> (arXiv:2612.48147 — Decoupling Nodes by Meaning to
 * prevent same-surface-name node conflation in GraphRAG) and <b>LGMem</b> (arXiv:2612.48131 —
 * LLM-free graph construction token efficiency). Deterministically scores multi-hop QA accuracy,
 * polysemy-collision error rate, cross-sense leakage, non-polysemy control retention, and graph
 * build LLM token cost across {@code kgraph-denom}, {@code naive-surface-merge}, {@code flat-bm25},
 * and live LLM arms ({@code kompile-chat} / {@code live}) with zero {@code evals/run.sh} dependency.</p>
 */
public final class PolysemyGraphRagRunner {

    public static final String BUNDLED_FIXTURES_RESOURCE = "/eval/polysemy-graphrag-fixtures.jsonl";
    public static final String PRIMARY_METRIC_NAME = "polysemy_graphrag_score";

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");
    private static final Set<String> STOPWORDS = Set.of(
            "the", "a", "an", "of", "in", "on", "at", "by", "to", "for", "and", "or",
            "is", "was", "are", "were", "that", "which", "who", "whose", "where", "from",
            "its", "their", "with", "into", "as", "it", "this", "these", "those", "be"
    );

    public enum Track {
        TWO_HOP_POLYSEMY_BRIDGE,
        THREE_HOP_POLYSEMY_CHAIN,
        CROSS_SENSE_INTERFERENCE_TRAP,
        NON_POLYSEMY_CONTROL
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Triple(
            String subject,
            String subjectSense,
            String relation,
            String object,
            String objectSense
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Passage(
            String docId,
            String senseTag,
            List<String> contextTokens,
            String text,
            List<Triple> triples
    ) {
        public Passage {
            contextTokens = contextTokens == null ? List.of() : List.copyOf(contextTokens);
            triples = triples == null ? List.of() : List.copyOf(triples);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Scenario(
            String id,
            Track track,
            String polysemousSurface,
            String targetSense,
            String distractorSense,
            int hops,
            String question,
            String startEntity,
            String startSense,
            List<String> relationChain,
            String expectedAnswer,
            List<String> acceptedAnswers,
            List<String> forbiddenDistractorAnswers,
            List<Passage> passages
    ) {
        public Scenario {
            relationChain = relationChain == null ? List.of() : List.copyOf(relationChain);
            acceptedAnswers = acceptedAnswers == null ? List.of() : List.copyOf(acceptedAnswers);
            forbiddenDistractorAnswers = forbiddenDistractorAnswers == null
                    ? List.of() : List.copyOf(forbiddenDistractorAnswers);
            passages = passages == null ? List.of() : List.copyOf(passages);
        }

        public boolean isPolysemyCase() {
            return track != Track.NON_POLYSEMY_CONTROL
                    && polysemousSurface != null && !polysemousSurface.isBlank();
        }
    }

    public record Config(
            String suite,
            Path runsDir,
            String jobName,
            int limit,
            List<String> arms,
            Path datasetPath,
            String provider,
            String model,
            String auth,
            String credential,
            String effort,
            String apiBase
    ) {
        public static Config defaults(String suite) {
            String s = (suite == null || suite.isBlank()) ? "polysemy-graphrag" : suite;
            return new Config(
                    s,
                    defaultRunsDirectory(),
                    s + "-run",
                    16,
                    List.of("kgraph-denom", "naive-surface-merge", "flat-bm25"),
                    null,
                    null, null, null, null, null, null
            );
        }
    }

    public record ResponderTrace(
            boolean providerValid,
            String predictedAnswer,
            String resolvedSense,
            List<String> traversedPath,
            int buildLlmTokens,
            String diagnostics,
            String error
    ) {
        public ResponderTrace {
            traversedPath = traversedPath == null ? List.of() : List.copyOf(traversedPath);
        }
    }

    @FunctionalInterface
    public interface ArmResponder {
        ResponderTrace evaluate(Scenario scenario) throws IOException;
    }

    public record CaseOutcome(
            String id,
            String track,
            String polysemousSurface,
            boolean polysemyCase,
            int hops,
            boolean providerValid,
            boolean correct,
            boolean polysemyCollisionError,
            boolean crossSenseLeakage,
            String resolvedSense,
            String expectedSense,
            String predictedAnswer,
            String expectedAnswer,
            int buildLlmTokens,
            String diagnostics,
            long latencyMs,
            String error
    ) {}

    public record ArmSummary(
            String arm,
            int totalCases,
            int polysemyCases,
            int controlCases,
            int providerValidCount,
            int errors,
            int correctCount,
            int polysemyCollisionCount,
            int crossSenseLeakageCount,
            int controlCorrectCount,
            long totalBuildLlmTokens,
            double avgBuildLlmTokens,
            double providerValidRate,
            double multiHopAccuracy,
            double polysemyCollisionErrorRate,
            double crossSenseLeakageRate,
            double controlRetentionRate,
            double primaryScore,
            String primaryMetricName,
            Map<String, Double> metrics,
            Map<String, Double> accuracyByTrack,
            List<CaseOutcome> outcomes
    ) {}

    public record PairedDelta(
            String baseline,
            String other,
            double primaryDeltaPp,
            double accuracyDeltaPp,
            double collisionDeltaPp,
            double leakageDeltaPp,
            long buildTokenDelta
    ) {}

    public record RunReport(
            String suite,
            String jobName,
            String timestamp,
            List<ArmSummary> arms,
            List<PairedDelta> paired,
            Path compareJsonPath,
            Path compareMdPath
    ) {}

    private PolysemyGraphRagRunner() {}

    public static Path defaultRunsDirectory() {
        return KompileHome.homeDirectory().toPath()
                .resolve("evals").resolve("runs").resolve("multihop")
                .toAbsolutePath().normalize();
    }

    /** Loads scenarios from an explicit JSONL dataset path or the bundled classpath JSONL fixtures. */
    public static List<Scenario> loadScenarios(Path datasetPath, int limit) throws IOException {
        List<Scenario> all = new ArrayList<>();
        if (datasetPath != null) {
            try (BufferedReader reader = Files.newBufferedReader(datasetPath, StandardCharsets.UTF_8)) {
                readJsonlScenarios(reader, all);
            }
        } else {
            try (InputStream in = PolysemyGraphRagRunner.class.getResourceAsStream(BUNDLED_FIXTURES_RESOURCE)) {
                if (in == null) {
                    throw new IOException("Bundled fixture resource not found: " + BUNDLED_FIXTURES_RESOURCE);
                }
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    readJsonlScenarios(reader, all);
                }
            }
        }
        int effectiveLimit = limit <= 0 ? all.size() : Math.min(limit, all.size());
        return List.copyOf(all.subList(0, effectiveLimit));
    }

    private static void readJsonlScenarios(BufferedReader reader, List<Scenario> out) throws IOException {
        String line;
        int lineNum = 0;
        while ((line = reader.readLine()) != null) {
            lineNum++;
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            try {
                Scenario sc = MAPPER.readValue(trimmed, Scenario.class);
                if (sc.id() == null || sc.id().isBlank()) {
                    throw new IOException("Missing scenario id at line " + lineNum);
                }
                out.add(sc);
            } catch (Exception e) {
                throw new IOException("Failed to parse scenario JSONL line " + lineNum + ": " + e.getMessage(), e);
            }
        }
    }

    public static RunReport run(Config config) throws IOException {
        return run(config, Map.of());
    }

    public static RunReport run(Config config, Map<String, ArmResponder> customResponders) throws IOException {
        List<Scenario> scenarios = loadScenarios(config.datasetPath(), config.limit());
        List<String> arms = (config.arms() == null || config.arms().isEmpty())
                ? List.of("kgraph-denom", "naive-surface-merge", "flat-bm25")
                : config.arms();

        List<ArmSummary> summaries = new ArrayList<>();
        for (String arm : arms) {
            ArmResponder responder = customResponders != null && customResponders.containsKey(arm)
                    ? customResponders.get(arm)
                    : buildResponder(arm, config);
            summaries.add(runArm(arm, scenarios, responder));
        }

        List<PairedDelta> paired = computePairedDeltas(summaries);

        Path runsDir = config.runsDir() != null ? config.runsDir() : defaultRunsDirectory();
        Files.createDirectories(runsDir);
        Path compareJsonPath = runsDir.resolve(config.jobName() + "-compare.json");
        Path compareMdPath = runsDir.resolve(config.jobName() + "-compare.md");
        writeCompareReports(config, summaries, paired, compareJsonPath, compareMdPath);

        return new RunReport(
                config.suite(),
                config.jobName(),
                Instant.now().toString(),
                summaries,
                paired,
                compareJsonPath,
                compareMdPath
        );
    }

    private static ArmSummary runArm(String arm, List<Scenario> scenarios, ArmResponder responder) {
        List<CaseOutcome> outcomes = new ArrayList<>(scenarios.size());
        List<Long> latencies = new ArrayList<>(scenarios.size());

        int polysemyCases = 0;
        int controlCases = 0;
        int providerValidCount = 0;
        int errors = 0;
        int correctCount = 0;
        int polysemyCollisionCount = 0;
        int crossSenseLeakageCount = 0;
        int controlCorrectCount = 0;
        long totalBuildTokens = 0L;

        Map<String, int[]> byTrack = new LinkedHashMap<>();

        for (Scenario sc : scenarios) {
            long t0 = System.nanoTime();
            ResponderTrace trace;
            try {
                trace = responder.evaluate(sc);
            } catch (Exception e) {
                trace = new ResponderTrace(
                        false, "", "", List.of(), 0,
                        "provider_exception",
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()
                );
            }
            long latencyMs = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
            latencies.add(latencyMs);

            CaseOutcome outcome = score(sc, trace, latencyMs);
            outcomes.add(outcome);

            totalBuildTokens += Math.max(0, outcome.buildLlmTokens());
            if (outcome.providerValid()) {
                providerValidCount++;
            } else {
                errors++;
            }
            if (outcome.correct()) {
                correctCount++;
            }
            if (sc.isPolysemyCase()) {
                polysemyCases++;
                if (outcome.polysemyCollisionError()) {
                    polysemyCollisionCount++;
                }
                if (outcome.crossSenseLeakage()) {
                    crossSenseLeakageCount++;
                }
            } else {
                controlCases++;
                if (outcome.correct()) {
                    controlCorrectCount++;
                }
            }

            byTrack.computeIfAbsent(outcome.track(), k -> new int[2]);
            byTrack.get(outcome.track())[1]++;
            if (outcome.correct()) {
                byTrack.get(outcome.track())[0]++;
            }
        }

        int total = scenarios.size();
        double providerValidRate = total == 0 ? 0.0 : (double) providerValidCount / total;
        double multiHopAccuracy = total == 0 ? 0.0 : (double) correctCount / total;
        double polysemyCollisionRate = polysemyCases == 0 ? 0.0 : (double) polysemyCollisionCount / polysemyCases;
        double crossSenseLeakageRate = polysemyCases == 0 ? 0.0 : (double) crossSenseLeakageCount / polysemyCases;
        double controlRetentionRate = controlCases == 0 ? 1.0 : (double) controlCorrectCount / controlCases;
        double avgBuildTokens = total == 0 ? 0.0 : (double) totalBuildTokens / total;

        double primaryScore = providerValidCount == 0
                ? 0.0
                : (0.50 * multiHopAccuracy
                + 0.30 * (1.0 - polysemyCollisionRate)
                + 0.20 * (1.0 - crossSenseLeakageRate));

        Map<String, Double> accuracyByTrack = new LinkedHashMap<>();
        for (var e : byTrack.entrySet()) {
            accuracyByTrack.put(e.getKey(), e.getValue()[1] == 0 ? 0.0 : (double) e.getValue()[0] / e.getValue()[1]);
        }

        double p50Ms = percentileMs(latencies, 0.50);
        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put("p50_ms", p50Ms);
        metrics.put("provider_valid_rate", providerValidRate);
        metrics.put("multihop_accuracy", multiHopAccuracy);
        metrics.put("polysemy_collision_error_rate", polysemyCollisionRate);
        metrics.put("cross_sense_leakage_rate", crossSenseLeakageRate);
        metrics.put("control_retention_rate", controlRetentionRate);
        metrics.put("avg_build_llm_tokens", avgBuildTokens);

        return new ArmSummary(
                arm,
                total,
                polysemyCases,
                controlCases,
                providerValidCount,
                errors,
                correctCount,
                polysemyCollisionCount,
                crossSenseLeakageCount,
                controlCorrectCount,
                totalBuildTokens,
                avgBuildTokens,
                providerValidRate,
                multiHopAccuracy,
                polysemyCollisionRate,
                crossSenseLeakageRate,
                controlRetentionRate,
                primaryScore,
                PRIMARY_METRIC_NAME,
                metrics,
                accuracyByTrack,
                outcomes
        );
    }

    /**
     * Fail-closed scoring of multi-hop accuracy, polysemy-collision error, and cross-sense leakage.
     */
    public static CaseOutcome score(Scenario sc, ResponderTrace trace, long latencyMs) {
        String track = sc.track() == null ? Track.TWO_HOP_POLYSEMY_BRIDGE.name() : sc.track().name();
        String surface = sc.polysemousSurface() == null ? "" : sc.polysemousSurface();
        String expectedSense = sc.targetSense() == null ? "" : sc.targetSense();
        String error = trace == null ? "Null responder trace" : trace.error();
        String predicted = trace == null || trace.predictedAnswer() == null ? "" : trace.predictedAnswer().trim();
        String resolvedSense = trace == null || trace.resolvedSense() == null ? "" : trace.resolvedSense().trim();
        String diag = trace == null || trace.diagnostics() == null ? "" : trace.diagnostics();
        int buildTokens = trace == null ? 0 : Math.max(0, trace.buildLlmTokens());

        boolean providerValid = trace != null
                && trace.providerValid()
                && (error == null || error.isBlank())
                && !predicted.isBlank();

        if (!providerValid) {
            return new CaseOutcome(
                    sc.id(), track, surface, sc.isPolysemyCase(), sc.hops(),
                    false, false, sc.isPolysemyCase(), false,
                    resolvedSense, expectedSense, preview(predicted), sc.expectedAnswer(),
                    buildTokens, diag, latencyMs,
                    (error == null || error.isBlank()) ? "Invalid or empty provider response" : error
            );
        }

        boolean matchesGold = matchesAny(predicted, sc.expectedAnswer(), sc.acceptedAnswers());
        boolean crossSenseLeak = sc.isPolysemyCase() && matchesDistractor(predicted, sc.forbiddenDistractorAnswers());
        boolean wrongSenseSelected = sc.isPolysemyCase()
                && !resolvedSense.isBlank()
                && !expectedSense.isBlank()
                && !resolvedSense.equalsIgnoreCase(expectedSense);
        boolean correct = matchesGold && !crossSenseLeak;
        boolean polysemyCollision = sc.isPolysemyCase() && (crossSenseLeak || (!correct && wrongSenseSelected));

        return new CaseOutcome(
                sc.id(), track, surface, sc.isPolysemyCase(), sc.hops(),
                true, correct, polysemyCollision, crossSenseLeak,
                resolvedSense, expectedSense, preview(predicted), sc.expectedAnswer(),
                buildTokens, diag, latencyMs, null
        );
    }

    /**
     * DeNoM + LGMem arm ({@code kgraph-denom}): builds a sense-disambiguated knowledge graph
     * with ZERO LLM build tokens, resolving each surface entity's sense via context-neighborhood
     * overlap before walking the typed multi-hop relation chain.
     */
    public static ArmResponder kgraphDenomResponder() {
        return sc -> {
            // 1. Build sense-qualified graph nodes keyed by (canonicalSurface, senseTag) — 0 LLM build tokens (LGMem)
            Map<String, List<Triple>> outgoingByTypedNode = new LinkedHashMap<>();
            Map<String, Set<String>> senseNeighborhoodTokens = new LinkedHashMap<>();
            Map<String, Set<String>> candidateSensesBySurface = new LinkedHashMap<>();

            for (Passage p : sc.passages()) {
                Set<String> docTokens = new LinkedHashSet<>(tokenize(p.text()));
                for (String ct : p.contextTokens()) {
                    docTokens.addAll(tokenize(ct));
                }
                for (Triple t : p.triples()) {
                    String subjSense = normalizeSense(t.subjectSense(), p.senseTag());
                    String key = typedNodeKey(t.subject(), subjSense);
                    outgoingByTypedNode.computeIfAbsent(key, k -> new ArrayList<>()).add(t);
                    senseNeighborhoodTokens.computeIfAbsent(key, k -> new LinkedHashSet<>()).addAll(docTokens);
                    candidateSensesBySurface.computeIfAbsent(canonical(t.subject()), k -> new LinkedHashSet<>())
                            .add(subjSense);
                }
            }

            // 2. Disambiguate the start entity's sense from question context overlap (DeNoM)
            Set<String> queryTokens = tokenize(sc.question());
            Set<String> candidateSenses = candidateSensesBySurface.getOrDefault(
                    canonical(sc.startEntity()), Set.of());
            String bestSense = "";
            double bestScore = -1.0;
            for (String candidate : candidateSenses) {
                String nodeKey = typedNodeKey(sc.startEntity(), candidate);
                Set<String> ctx = senseNeighborhoodTokens.getOrDefault(nodeKey, Set.of());
                double overlap = weightedContextOverlap(queryTokens, ctx, candidate);
                if (overlap > bestScore) {
                    bestScore = overlap;
                    bestSense = candidate;
                }
            }

            // 3. Walk the typed multi-hop relation chain strictly within disambiguated node keys
            String currentEntity = sc.startEntity();
            String currentSense = bestSense;
            List<String> path = new ArrayList<>();
            path.add(currentEntity + "::" + currentSense);
            for (String rel : sc.relationChain()) {
                List<Triple> edges = outgoingByTypedNode.getOrDefault(
                        typedNodeKey(currentEntity, currentSense), List.of());
                Triple matched = null;
                for (Triple e : edges) {
                    if (e.relation() != null && e.relation().equalsIgnoreCase(rel)) {
                        matched = e;
                        break;
                    }
                }
                if (matched == null) {
                    return new ResponderTrace(
                            true, "", bestSense, path, 0,
                            "denom:broken_hop=" + rel, null
                    );
                }
                currentEntity = matched.object();
                currentSense = normalizeSense(matched.objectSense(), currentSense);
                path.add(rel + "->" + currentEntity + "::" + currentSense);
            }

            return new ResponderTrace(
                    true,
                    currentEntity,
                    bestSense,
                    path,
                    0,
                    String.format(Locale.ROOT, "denom:sense=%s(score=%.2f),buildTokens=0", bestSense, bestScore),
                    null
            );
        };
    }

    /**
     * Naive surface-name GraphRAG arm ({@code naive-surface-merge}): simulates standard LLM-extracted
     * GraphRAG that merges entities solely by raw surface string (conflating polysemous senses onto
     * one node) and incurs LLM extraction build tokens across corpus passages.
     */
    public static ArmResponder naiveSurfaceMergeResponder() {
        return sc -> {
            // Standard GraphRAG incurs LLM extraction tokens (~2.2x corpus word tokens for prompt + JSON triples)
            int buildTokens = estimateLlmGraphBuildTokens(sc.passages());

            // Merge all triples onto ONE node per raw surface name (ignoring sense!)
            Map<String, List<Triple>> outgoingBySurface = new LinkedHashMap<>();
            for (Passage p : sc.passages()) {
                for (Triple t : p.triples()) {
                    outgoingBySurface.computeIfAbsent(canonical(t.subject()), k -> new ArrayList<>()).add(t);
                }
            }

            String current = sc.startEntity();
            String mergedSense = "";
            List<String> path = new ArrayList<>();
            path.add(current);
            for (String rel : sc.relationChain()) {
                List<Triple> edges = outgoingBySurface.getOrDefault(canonical(current), List.of());
                Triple matched = null;
                for (Triple e : edges) {
                    if (e.relation() != null && e.relation().equalsIgnoreCase(rel)) {
                        matched = e;
                        break; // First merged edge on the conflated surface node wins — causes polysemy collision!
                    }
                }
                if (matched == null) {
                    return new ResponderTrace(
                            true, "", mergedSense, path, buildTokens,
                            "naive_merge:broken_hop=" + rel, null
                    );
                }
                if (mergedSense.isBlank() && matched.subjectSense() != null) {
                    mergedSense = matched.subjectSense();
                }
                current = matched.object();
                path.add(rel + "->" + current);
            }

            return new ResponderTrace(
                    true,
                    current,
                    mergedSense,
                    path,
                    buildTokens,
                    "naive_merge:conflated_surface=" + sc.startEntity() + ",buildTokens=" + buildTokens,
                    null
            );
        };
    }

    /**
     * Flat BM25 single-passage retrieval arm ({@code flat-bm25}): zero LLM build tokens,
     * scores passages purely by BM25 lexical overlap without multi-hop graph bridging.
     */
    public static ArmResponder flatBm25Responder() {
        return sc -> {
            List<Passage> passages = sc.passages();
            if (passages.isEmpty()) {
                return new ResponderTrace(false, "", "", List.of(), 0, "bm25:empty_corpus", "No passages");
            }
            Set<String> queryTerms = tokenize(sc.question());
            List<List<String>> docTermLists = new ArrayList<>(passages.size());
            Map<String, Integer> docFreq = new HashMap<>();
            double totalLen = 0.0;
            for (Passage p : passages) {
                List<String> terms = tokenizeList(p.text());
                docTermLists.add(terms);
                totalLen += terms.size();
                for (String uniq : new HashSet<>(terms)) {
                    docFreq.merge(uniq, 1, Integer::sum);
                }
            }
            double avgDl = Math.max(1.0, totalLen / passages.size());
            double k1 = 1.5;
            double b = 0.75;

            int bestIdx = 0;
            double bestBm25 = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < passages.size(); i++) {
                List<String> terms = docTermLists.get(i);
                Map<String, Integer> tf = new HashMap<>();
                for (String t : terms) {
                    tf.merge(t, 1, Integer::sum);
                }
                double score = 0.0;
                int dl = Math.max(1, terms.size());
                for (String qt : queryTerms) {
                    int f = tf.getOrDefault(qt, 0);
                    if (f == 0) continue;
                    int df = docFreq.getOrDefault(qt, 0);
                    double idf = Math.log(1.0 + (passages.size() - df + 0.5) / (df + 0.5));
                    score += idf * ((f * (k1 + 1.0)) / (f + k1 * (1.0 - b + b * (dl / avgDl))));
                }
                if (score > bestBm25) {
                    bestBm25 = score;
                    bestIdx = i;
                }
            }

            Passage top = passages.get(bestIdx);
            // Single-hop extraction from top-1 BM25 passage only (cannot follow 2/3-hop bridges in other docs)
            String candidateAnswer = top.triples().isEmpty()
                    ? top.text()
                    : top.triples().get(top.triples().size() - 1).object();

            return new ResponderTrace(
                    true,
                    candidateAnswer,
                    top.senseTag() == null ? "" : top.senseTag(),
                    List.of(top.docId()),
                    0,
                    String.format(Locale.ROOT, "bm25:topDoc=%s(score=%.2f),single_hop_only", top.docId(), bestBm25),
                    null
            );
        };
    }

    private static ArmResponder buildResponder(String arm, Config config) {
        if ("kgraph-denom".equalsIgnoreCase(arm) || "denom".equalsIgnoreCase(arm)
                || "policy-check".equalsIgnoreCase(arm)) {
            return kgraphDenomResponder();
        }
        if ("naive-surface-merge".equalsIgnoreCase(arm) || "naive-graphrag".equalsIgnoreCase(arm)
                || "surface-merge".equalsIgnoreCase(arm)) {
            return naiveSurfaceMergeResponder();
        }
        if ("flat-bm25".equalsIgnoreCase(arm) || "bm25".equalsIgnoreCase(arm)) {
            return flatBm25Responder();
        }
        return liveLlmResponder(config);
    }

    private static ArmResponder liveLlmResponder(Config config) {
        return sc -> {
            ChatConfig cfg = ChatConfig.loadOrFromEnv();
            if (cfg == null) {
                cfg = new ChatConfig();
            }
            if (config.provider() != null && !config.provider().isBlank()) {
                cfg.setProvider("local".equalsIgnoreCase(config.provider().trim())
                        ? "kompile-local" : config.provider().trim());
            }
            if (config.model() != null && !config.model().isBlank()) cfg.setModel(config.model().trim());
            if (config.auth() != null && !config.auth().isBlank()) cfg.setAuthenticationMethod(config.auth().trim());
            if (config.credential() != null && !config.credential().isBlank()) cfg.setCredentialName(config.credential().trim());
            if (config.effort() != null && !config.effort().isBlank()) cfg.setThinking(config.effort().trim());
            if (config.apiBase() != null && !config.apiBase().isBlank()) cfg.setBaseUrl(config.apiBase().trim());

            DirectLlmClient client = new DirectLlmClient(cfg, JsonUtils.standardMapper());
            StringBuilder corpus = new StringBuilder();
            for (Passage p : sc.passages()) {
                corpus.append("[").append(p.docId()).append("] ").append(p.text()).append("\n");
            }
            String systemPrompt = "You are a multi-hop entity-disambiguation QA engine. Pay strict attention to "
                    + "polysemous entity senses (do not conflate entities sharing the same name across domains). "
                    + "Respond concisely with the exact final answer entity.";
            String userPrompt = "Question: " + sc.question() + "\n\nPassages:\n" + corpus;

            String modelOverride = (config.model() != null && !config.model().isBlank())
                    ? config.model().trim() : null;
            DirectLlmClient.StreamResult res = client.streamChat(
                    userPrompt, systemPrompt, null, null, modelOverride);
            if (res == null || res.failed) {
                return new ResponderTrace(
                        false, "", "", List.of(), 0,
                        "live_llm_error",
                        res == null ? "Null LLM response" : res.failureMessage
                );
            }
            String text = res.text == null ? "" : res.text.trim();
            boolean valid = !text.isBlank();
            return new ResponderTrace(
                    valid,
                    text,
                    "",
                    List.of("live"),
                    estimateLlmGraphBuildTokens(sc.passages()),
                    "live:direct_llm",
                    valid ? null : "Empty LLM response"
            );
        };
    }

    private static double weightedContextOverlap(Set<String> queryTokens, Set<String> contextTokens, String senseLabel) {
        double score = 0.0;
        for (String qt : queryTokens) {
            if (contextTokens.contains(qt)) {
                score += 1.0;
            }
        }
        for (String st : tokenize(senseLabel.replace('_', ' '))) {
            if (queryTokens.contains(st)) {
                score += 2.0;
            }
        }
        return score;
    }

    private static int estimateLlmGraphBuildTokens(List<Passage> passages) {
        int words = 0;
        for (Passage p : passages) {
            words += tokenizeList(p.text()).size();
            words += p.triples().size() * 14;
        }
        // Prompt overhead + passage input + structured triple JSON output
        return passages.size() * 120 + (int) Math.round(words * 2.2);
    }

    private static boolean matchesAny(String predicted, String expected, List<String> accepted) {
        String normPred = canonical(predicted);
        if (normPred.isEmpty()) return false;
        if (expected != null && !expected.isBlank() && normPred.contains(canonical(expected))) {
            return true;
        }
        for (String a : accepted) {
            if (a != null && !a.isBlank() && normPred.contains(canonical(a))) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesDistractor(String predicted, List<String> forbidden) {
        String normPred = canonical(predicted);
        if (normPred.isEmpty()) return false;
        for (String f : forbidden) {
            if (f != null && !f.isBlank() && normPred.contains(canonical(f))) {
                return true;
            }
        }
        return false;
    }

    private static String typedNodeKey(String entity, String sense) {
        return canonical(entity) + "::" + normalizeSense(sense, "DEFAULT");
    }

    private static String normalizeSense(String sense, String fallback) {
        if (sense != null && !sense.isBlank()) {
            return sense.trim().toUpperCase(Locale.ROOT);
        }
        return (fallback != null && !fallback.isBlank())
                ? fallback.trim().toUpperCase(Locale.ROOT)
                : "DEFAULT";
    }

    private static String canonical(String s) {
        if (s == null) return "";
        return NON_ALNUM.matcher(s.toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
    }

    private static Set<String> tokenize(String s) {
        return new LinkedHashSet<>(tokenizeList(s));
    }

    private static List<String> tokenizeList(String s) {
        if (s == null || s.isBlank()) return List.of();
        String[] parts = NON_ALNUM.matcher(s.toLowerCase(Locale.ROOT)).replaceAll(" ").trim().split("\\s+");
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) {
            if (p.length() >= 2 && !STOPWORDS.contains(p)) {
                out.add(p);
            }
        }
        return out;
    }

    private static List<PairedDelta> computePairedDeltas(List<ArmSummary> arms) {
        if (arms.size() < 2) {
            return List.of();
        }
        ArmSummary baseline = arms.get(0);
        List<PairedDelta> deltas = new ArrayList<>();
        for (int i = 1; i < arms.size(); i++) {
            ArmSummary other = arms.get(i);
            deltas.add(new PairedDelta(
                    baseline.arm(),
                    other.arm(),
                    (other.primaryScore() - baseline.primaryScore()) * 100.0,
                    (other.multiHopAccuracy() - baseline.multiHopAccuracy()) * 100.0,
                    (other.polysemyCollisionErrorRate() - baseline.polysemyCollisionErrorRate()) * 100.0,
                    (other.crossSenseLeakageRate() - baseline.crossSenseLeakageRate()) * 100.0,
                    other.totalBuildLlmTokens() - baseline.totalBuildLlmTokens()
            ));
        }
        return deltas;
    }

    private static double percentileMs(List<Long> values, double quantile) {
        if (values == null || values.isEmpty()) return 0.0;
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = (int) Math.min(sorted.size() - 1, Math.max(0, Math.floor(quantile * (sorted.size() - 1))));
        return sorted.get(idx);
    }

    private static String preview(String s) {
        if (s == null) return "";
        String oneLine = s.replace('\n', ' ').replace('\r', ' ').trim();
        return oneLine.length() <= 140 ? oneLine : oneLine.substring(0, 137) + "...";
    }

    private static void writeCompareReports(Config config, List<ArmSummary> arms,
                                            List<PairedDelta> paired,
                                            Path compareJsonPath, Path compareMdPath) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("track", config.suite());
        root.put("family", "multihop");
        root.put("jobName", config.jobName());
        root.put("timestamp", Instant.now().toString());
        root.put("baseline", arms.isEmpty() ? "kgraph-denom" : arms.get(0).arm());
        ArrayNode armsArr = root.putArray("arms");
        for (ArmSummary a : arms) {
            armsArr.add(MAPPER.valueToTree(a));
        }
        ArrayNode pairedArr = root.putArray("paired");
        for (PairedDelta p : paired) {
            pairedArr.add(MAPPER.valueToTree(p));
        }
        Files.writeString(compareJsonPath, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);

        StringBuilder md = new StringBuilder();
        md.append("# PolysemyQA / DeNoM GraphRAG Disambiguation & LGMem Token Efficiency — ")
                .append(config.suite()).append("\n\n");
        md.append("| Arm | Score | Multi-Hop Accuracy | Polysemy Collision | Cross-Sense Leakage | Control Retention | Build LLM Tokens |\n");
        md.append("|---|---|---|---|---|---|---|\n");
        for (ArmSummary a : arms) {
            md.append(String.format(Locale.ROOT,
                    "| `%s` | %.1f%% | %.1f%% (%d/%d) | %.1f%% (%d/%d) | %.1f%% (%d/%d) | %.1f%% | %d |\n",
                    a.arm(),
                    a.primaryScore() * 100.0,
                    a.multiHopAccuracy() * 100.0, a.correctCount(), a.totalCases(),
                    a.polysemyCollisionErrorRate() * 100.0, a.polysemyCollisionCount(), a.polysemyCases(),
                    a.crossSenseLeakageRate() * 100.0, a.crossSenseLeakageCount(), a.polysemyCases(),
                    a.controlRetentionRate() * 100.0,
                    a.totalBuildLlmTokens()));
        }
        md.append("\n");
        for (ArmSummary a : arms) {
            if (!a.accuracyByTrack().isEmpty()) {
                md.append("## ").append(a.arm()).append(" — Accuracy by Track\n\n| Track | Accuracy |\n|---|---|\n");
                for (var e : a.accuracyByTrack().entrySet()) {
                    md.append(String.format(Locale.ROOT, "| %s | %.1f%% |\n", e.getKey(), e.getValue() * 100.0));
                }
                md.append("\n");
            }
        }
        Files.writeString(compareMdPath, md.toString(), StandardCharsets.UTF_8);
    }
}
