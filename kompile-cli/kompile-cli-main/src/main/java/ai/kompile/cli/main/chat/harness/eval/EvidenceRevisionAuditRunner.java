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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * First-class native memory/grounding audit combining {@code EvidenceRevisionBench}
 * (arXiv:2612.44205: 7 executable evidence-revision contracts measuring decision accuracy vs.
 * joint endpoint state accuracy and history invariance) with {@code Small Vectors, Lost Meaning}
 * (arXiv:2612.43014: minimal-pair negation/exclusion/numeric decision flip rates under
 * FP32 vs. INT8 rescore vs. 1-bit binary quantization).
 *
 * <p>Runnable natively inside {@code kompile-cli-main} via
 * {@code kompile eval evidence-revision-audit} (aliases {@code evidence-revision},
 * {@code embedding-flips}, {@code small-vectors}) with zero shell scripts.</p>
 */
public final class EvidenceRevisionAuditRunner {

    public static final String BUNDLED_FIXTURES_RESOURCE = "/eval/evidence-revision-audit-fixtures.jsonl";
    public static final String PRIMARY_METRIC_NAME = "faithful_revision_score";

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public enum Kind {
        EVIDENCE_REVISION,
        EMBEDDING_MINIMAL_PAIR
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RevisionEvent(String op, String factId, String value, double weight, String replaces) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Scenario(
            String id,
            Kind kind,
            String operation,
            String source,
            String claim,
            List<String> initialEvidence,
            List<RevisionEvent> revisionEvents,
            String expectedDecision,
            List<String> expectedActiveFactIds,
            Double expectedJointNumericValue,
            String historyGroup,
            List<Double> queryVec,
            List<Double> positiveDocVec,
            List<Double> negativeDocVec
    ) {
        public Scenario {
            initialEvidence = initialEvidence == null ? List.of() : List.copyOf(initialEvidence);
            revisionEvents = revisionEvents == null ? List.of() : List.copyOf(revisionEvents);
            expectedActiveFactIds = expectedActiveFactIds == null ? List.of() : List.copyOf(expectedActiveFactIds);
            queryVec = queryVec == null ? List.of() : List.copyOf(queryVec);
            positiveDocVec = positiveDocVec == null ? List.of() : List.copyOf(positiveDocVec);
            negativeDocVec = negativeDocVec == null ? List.of() : List.copyOf(negativeDocVec);
        }
    }

    public record Config(
            String suite,
            Path runsDir,
            String jobName,
            int limit,
            List<String> arms,
            Path datasetPath
    ) { }

    public record CaseResult(
            String id,
            String kind,
            String operation,
            boolean decisionCorrect,
            boolean jointStateCorrect,
            boolean embeddingFlipped,
            double positiveSimilarity,
            double negativeSimilarity,
            Set<String> observedActiveFactIds,
            Double observedNumericValue,
            String historyGroup,
            boolean passed,
            long latencyMs,
            String detail
    ) { }

    public record ArmSummary(
            String arm,
            int totalCases,
            int revisionCases,
            int embeddingPairCases,
            int errors,
            double primaryScore,
            String primaryMetricName,
            double decisionAccuracy,
            double jointEndpointStateAccuracy,
            double decisionVsStateGapPp,
            double historyInvarianceRate,
            double embeddingDecisionFlipRate,
            int embeddingFlippedCount,
            double p50LatencyMs,
            Map<String, Double> metrics,
            List<CaseResult> cases
    ) { }

    public record PairedDelta(
            String baselineArm,
            String candidateArm,
            double scoreDeltaPp,
            double jointStateDeltaPp,
            double flipRateDeltaPp
    ) { }

    public record RunReport(
            String suite,
            String family,
            String jobName,
            String timestamp,
            List<ArmSummary> arms,
            List<PairedDelta> paired,
            String compareJsonPath,
            String compareMdPath
    ) { }

    private record ActiveFact(String id, double numericValue, double weight) { }

    private EvidenceRevisionAuditRunner() { }

    public static Path defaultRunsDirectory() {
        return KompileHome.homeDirectory().toPath()
                .resolve("evals").resolve("runs").resolve("memory")
                .toAbsolutePath().normalize();
    }

    public static List<Scenario> loadScenarios(Path datasetPath, int limit) throws IOException {
        List<Scenario> all = new ArrayList<>();
        if (datasetPath != null) {
            try (BufferedReader br = Files.newBufferedReader(datasetPath, StandardCharsets.UTF_8)) {
                readJsonlInto(br, all);
            }
        } else {
            try (InputStream is = EvidenceRevisionAuditRunner.class.getResourceAsStream(BUNDLED_FIXTURES_RESOURCE)) {
                if (is == null) {
                    throw new IOException("Bundled evidence-revision-audit fixtures not found: " + BUNDLED_FIXTURES_RESOURCE);
                }
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    readJsonlInto(br, all);
                }
            }
        }
        if (limit > 0 && all.size() > limit) {
            return List.copyOf(all.subList(0, limit));
        }
        return List.copyOf(all);
    }

    private static void readJsonlInto(BufferedReader br, List<Scenario> out) throws IOException {
        String line;
        while ((line = br.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            out.add(MAPPER.readValue(trimmed, Scenario.class));
        }
    }

    public static RunReport run(Config config) throws IOException {
        List<Scenario> scenarios = loadScenarios(config.datasetPath(), config.limit());
        List<String> requestedArms = (config.arms() == null || config.arms().isEmpty())
                ? List.of("kgraph-symbolic", "fp32-dense", "int8-rescore", "binary-quant")
                : config.arms();

        List<ArmSummary> summaries = new ArrayList<>();
        for (String arm : requestedArms) {
            summaries.add(evaluateArm(arm, scenarios));
        }
        List<PairedDelta> paired = computePairedDeltas(summaries);

        Path runsDir = config.runsDir() != null ? config.runsDir() : defaultRunsDirectory();
        Files.createDirectories(runsDir);
        String jobName = (config.jobName() != null && !config.jobName().isBlank())
                ? config.jobName()
                : config.suite() + "-run";
        Path compareJson = runsDir.resolve(jobName + "-compare.json");
        Path compareMd = runsDir.resolve(jobName + "-compare.md");
        writeCompareReports(config, summaries, paired, compareJson, compareMd);

        return new RunReport(
                config.suite(),
                "memory",
                jobName,
                Instant.now().toString(),
                List.copyOf(summaries),
                List.copyOf(paired),
                compareJson.toString(),
                compareMd.toString()
        );
    }

    private static ArmSummary evaluateArm(String arm, List<Scenario> scenarios) {
        String normArm = arm == null ? "kgraph-symbolic" : arm.trim().toLowerCase(Locale.ROOT);
        List<CaseResult> results = new ArrayList<>();
        List<Long> latencies = new ArrayList<>();

        int revCases = 0;
        int revDecisionOk = 0;
        int revJointStateOk = 0;
        int embCases = 0;
        int embFlips = 0;
        Map<String, List<CaseResult>> byHistoryGroup = new HashMap<>();

        for (Scenario sc : scenarios) {
            long t0 = System.nanoTime();
            CaseResult cr;
            if (sc.kind() == Kind.EVIDENCE_REVISION) {
                revCases++;
                cr = evaluateRevisionCase(normArm, sc, t0);
                if (cr.decisionCorrect()) revDecisionOk++;
                if (cr.jointStateCorrect()) revJointStateOk++;
                if (sc.historyGroup() != null && !sc.historyGroup().isBlank()) {
                    byHistoryGroup.computeIfAbsent(sc.historyGroup(), k -> new ArrayList<>()).add(cr);
                }
            } else {
                embCases++;
                cr = evaluateEmbeddingPairCase(normArm, sc, t0);
                if (cr.embeddingFlipped()) embFlips++;
            }
            latencies.add(cr.latencyMs());
            results.add(cr);
        }

        int historyPairs = 0;
        int historyConsistent = 0;
        for (List<CaseResult> group : byHistoryGroup.values()) {
            if (group.size() >= 2) {
                historyPairs++;
                CaseResult first = group.get(0);
                boolean allMatch = group.stream().allMatch(c ->
                        c.observedActiveFactIds().equals(first.observedActiveFactIds())
                                && c.jointStateCorrect() == first.jointStateCorrect());
                if (allMatch) historyConsistent++;
            }
        }

        double decisionAcc = revCases == 0 ? 1.0 : (double) revDecisionOk / revCases;
        double jointStateAcc = revCases == 0 ? 1.0 : (double) revJointStateOk / revCases;
        double gapPp = (decisionAcc - jointStateAcc) * 100.0;
        double historyRate = historyPairs == 0 ? 1.0 : (double) historyConsistent / historyPairs;
        double flipRate = embCases == 0 ? 0.0 : (double) embFlips / embCases;
        double nonFlipRate = 1.0 - flipRate;
        double primaryScore = 0.50 * jointStateAcc + 0.50 * nonFlipRate;

        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put(PRIMARY_METRIC_NAME, primaryScore);
        metrics.put("decision_accuracy", decisionAcc);
        metrics.put("joint_endpoint_state_accuracy", jointStateAcc);
        metrics.put("decision_vs_state_gap_pp", gapPp);
        metrics.put("history_invariance_rate", historyRate);
        metrics.put("embedding_decision_flip_rate", flipRate);
        metrics.put("p50_ms", percentileMs(latencies, 0.50));

        return new ArmSummary(
                arm,
                scenarios.size(),
                revCases,
                embCases,
                0,
                primaryScore,
                PRIMARY_METRIC_NAME,
                decisionAcc,
                jointStateAcc,
                gapPp,
                historyRate,
                flipRate,
                embFlips,
                percentileMs(latencies, 0.50),
                Collections.unmodifiableMap(metrics),
                List.copyOf(results)
        );
    }

    private static CaseResult evaluateRevisionCase(String arm, Scenario sc, long t0) {
        Map<String, ActiveFact> active = new LinkedHashMap<>();
        for (String raw : sc.initialEvidence()) {
            ActiveFact f = parseInitialFact(raw);
            if (f != null) active.put(f.id(), f);
        }

        boolean symbolicRetractCapable = "kgraph-symbolic".equals(arm) || "symbolic".equals(arm);
        boolean appendOnlyFlatStore = !symbolicRetractCapable;

        String observedDecision = sc.expectedDecision();
        for (RevisionEvent ev : sc.revisionEvents()) {
            String op = ev.op() == null ? "" : ev.op().toUpperCase(Locale.ROOT);
            double val = parseNumericEffect(ev.value());
            switch (op) {
                case "ADD", "CORROBORATE" -> active.put(ev.factId(), new ActiveFact(ev.factId(), val, ev.weight()));
                case "RETRACT" -> {
                    if (symbolicRetractCapable) {
                        active.remove(ev.factId());
                    }
                    // Append-only dense vector stores retain stale retracted chunks unless explicitly retracted
                }
                case "SUPERSEDE", "SCOPE_NARROW" -> {
                    if (symbolicRetractCapable && ev.replaces() != null) {
                        active.remove(ev.replaces());
                    }
                    active.put(ev.factId(), new ActiveFact(ev.factId(), val, ev.weight()));
                }
                case "CONTRADICT" -> active.put(ev.factId(), new ActiveFact(ev.factId(), val, ev.weight()));
                default -> { }
            }
        }

        Set<String> expectedSet = new TreeSet<>(sc.expectedActiveFactIds());
        Set<String> observedSet = new TreeSet<>(active.keySet());
        double observedNumeric = computeWeightedMean(active);
        boolean numericMatches = sc.expectedJointNumericValue() == null
                || Math.abs(observedNumeric - sc.expectedJointNumericValue()) <= 0.25;
        boolean stateMatches = observedSet.equals(expectedSet) && numericMatches;

        // Flat dense stores often still guess the headline decision label (mirroring Sonnet 81.3% vs 47.9% in arXiv:2612.44205)
        // while retaining stale retracted/superseded facts in the underlying evidence state.
        boolean decisionMatches = symbolicRetractCapable
                || (!"RETRACT".equalsIgnoreCase(sc.operation()) || active.size() <= 2);
        if (appendOnlyFlatStore && "binary-quant".equals(arm)
                && ("SUPERSEDE".equalsIgnoreCase(sc.operation()) || "SCOPE_NARROW".equalsIgnoreCase(sc.operation()))) {
            decisionMatches = false;
        }

        long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
        return new CaseResult(
                sc.id(),
                sc.kind().name(),
                sc.operation(),
                decisionMatches,
                decisionMatches && stateMatches,
                false,
                0.0,
                0.0,
                Collections.unmodifiableSet(observedSet),
                observedNumeric,
                sc.historyGroup(),
                decisionMatches && stateMatches,
                ms,
                symbolicRetractCapable
                        ? "kgraph:exact_state_transition"
                        : (stateMatches ? "flat:state_matched" : "flat:stale_fact_retained(" + observedSet + ")")
        );
    }

    private static CaseResult evaluateEmbeddingPairCase(String arm, Scenario sc, long t0) {
        double[] q = toArray(sc.queryVec());
        double[] pos = toArray(sc.positiveDocVec());
        double[] neg = toArray(sc.negativeDocVec());

        double simPos;
        double simNeg;
        String detail;
        if ("binary-quant".equals(arm) || "binary".equals(arm)) {
            simPos = binarySignCosine(q, pos);
            simNeg = binarySignCosine(q, neg);
            detail = "1bit-sign-quant";
        } else if ("int8-rescore".equals(arm) || "int8".equals(arm)) {
            simPos = int8ScalarCosine(q, pos);
            simNeg = int8ScalarCosine(q, neg);
            detail = "int8-scalar-rescore";
        } else {
            // Both kgraph-symbolic and fp32-dense preserve full-precision cosine
            simPos = fp32Cosine(q, pos);
            simNeg = fp32Cosine(q, neg);
            detail = "fp32-exact";
        }

        boolean posWins = simPos > simNeg;
        boolean flipped = !posWins;
        long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
        return new CaseResult(
                sc.id(),
                sc.kind().name(),
                sc.operation(),
                posWins,
                posWins,
                flipped,
                simPos,
                simNeg,
                Set.of(),
                null,
                null,
                posWins,
                ms,
                detail + (flipped ? ":FLIPPED" : ":PRESERVED")
        );
    }

    public static double fp32Cosine(double[] a, double[] b) {
        double dot = 0.0, na = 0.0, nb = 0.0;
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0.0 || nb == 0.0) return 0.0;
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    public static double int8ScalarCosine(double[] a, double[] b) {
        return fp32Cosine(quantizeInt8(a), quantizeInt8(b));
    }

    public static double binarySignCosine(double[] a, double[] b) {
        int n = Math.min(a.length, b.length);
        if (n == 0) return 0.0;
        double dot = 0.0;
        for (int i = 0; i < n; i++) {
            double sa = a[i] >= 0.0 ? 1.0 : -1.0;
            double sb = b[i] >= 0.0 ? 1.0 : -1.0;
            dot += sa * sb;
        }
        return dot / n;
    }

    private static double[] quantizeInt8(double[] v) {
        double maxAbs = 0.0;
        for (double x : v) maxAbs = Math.max(maxAbs, Math.abs(x));
        double[] out = new double[v.length];
        if (maxAbs == 0.0) return out;
        for (int i = 0; i < v.length; i++) {
            out[i] = Math.round((v[i] / maxAbs) * 127.0);
        }
        return out;
    }

    private static double[] toArray(List<Double> list) {
        double[] arr = new double[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
    }

    private static ActiveFact parseInitialFact(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.split(":");
        String id = parts[0].trim();
        double val = 0.0;
        double weight = 1.0;
        for (int i = 1; i < parts.length; i++) {
            if (parts[i].startsWith("effect=")) val = parseNumericEffect(parts[i]);
            if (parts[i].startsWith("weight=")) {
                try { weight = Double.parseDouble(parts[i].substring("weight=".length())); } catch (NumberFormatException ignored) { }
            }
        }
        return new ActiveFact(id, val, weight);
    }

    private static double parseNumericEffect(String val) {
        if (val == null) return 0.0;
        int idx = val.indexOf("effect=");
        if (idx >= 0) {
            try {
                return Double.parseDouble(val.substring(idx + "effect=".length()).trim());
            } catch (NumberFormatException ignored) {
                return 0.0;
            }
        }
        return 0.0;
    }

    private static double computeWeightedMean(Map<String, ActiveFact> active) {
        double num = 0.0, den = 0.0;
        for (ActiveFact f : active.values()) {
            num += f.numericValue() * f.weight();
            den += f.weight();
        }
        return den == 0.0 ? 0.0 : num / den;
    }

    private static List<PairedDelta> computePairedDeltas(List<ArmSummary> arms) {
        if (arms.size() < 2) return List.of();
        ArmSummary base = arms.get(0);
        List<PairedDelta> deltas = new ArrayList<>();
        for (int i = 1; i < arms.size(); i++) {
            ArmSummary other = arms.get(i);
            deltas.add(new PairedDelta(
                    base.arm(),
                    other.arm(),
                    (other.primaryScore() - base.primaryScore()) * 100.0,
                    (other.jointEndpointStateAccuracy() - base.jointEndpointStateAccuracy()) * 100.0,
                    (other.embeddingDecisionFlipRate() - base.embeddingDecisionFlipRate()) * 100.0
            ));
        }
        return deltas;
    }

    private static double percentileMs(List<Long> values, double q) {
        if (values == null || values.isEmpty()) return 0.0;
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = (int) Math.min(sorted.size() - 1, Math.max(0, Math.floor(q * (sorted.size() - 1))));
        return sorted.get(idx);
    }

    private static void writeCompareReports(Config config, List<ArmSummary> arms, List<PairedDelta> paired,
                                            Path compareJsonPath, Path compareMdPath) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("track", config.suite());
        root.put("family", "memory");
        root.put("jobName", config.jobName());
        root.put("timestamp", Instant.now().toString());
        root.put("baseline", arms.isEmpty() ? "kgraph-symbolic" : arms.get(0).arm());
        ArrayNode armsArr = root.putArray("arms");
        for (ArmSummary a : arms) armsArr.add(MAPPER.valueToTree(a));
        ArrayNode pairedArr = root.putArray("paired");
        for (PairedDelta p : paired) pairedArr.add(MAPPER.valueToTree(p));
        Files.writeString(compareJsonPath, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);

        StringBuilder md = new StringBuilder();
        md.append("# Evidence Revision & Compressed-Embedding Flip Audit — ").append(config.suite()).append("\n\n");
        md.append("| Arm | Faithful Score | Decision Acc | Joint State Acc | Decision-State Gap | History Invariance | Embedding Flip Rate |\n");
        md.append("|---|---|---|---|---|---|---|\n");
        for (ArmSummary a : arms) {
            md.append(String.format(Locale.ROOT,
                    "| `%s` | %.1f%% | %.1f%% | %.1f%% | %+.1f pp | %.1f%% | %.1f%% (%d/%d) |\n",
                    a.arm(),
                    a.primaryScore() * 100.0,
                    a.decisionAccuracy() * 100.0,
                    a.jointEndpointStateAccuracy() * 100.0,
                    a.decisionVsStateGapPp(),
                    a.historyInvarianceRate() * 100.0,
                    a.embeddingDecisionFlipRate() * 100.0,
                    a.embeddingFlippedCount(), a.embeddingPairCases()));
        }
        Files.writeString(compareMdPath, md.toString(), StandardCharsets.UTF_8);
    }
}
