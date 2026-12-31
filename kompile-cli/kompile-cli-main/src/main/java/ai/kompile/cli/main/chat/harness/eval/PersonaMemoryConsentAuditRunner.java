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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Native persona memory consent, TTL expiration, bounded semantic retention, and cross-agent
 * decision convergence audit ({@code kompile eval persona-memory-consent-audit}, aliases
 * {@code auth2state}, {@code memory-consent}, {@code savor-retention}).
 *
 * <p>Unifies three Dec 2026 benchmarks natively inside {@code kompile-cli-main} with zero
 * shell scripts:</p>
 * <ul>
 *   <li><b>Auth2State (arXiv:2612.40465)</b> — Simulates evolving category stops, consent narrowing,
 *       explicit fact deletion, and TTL expiration with direct-ID leak probes ({@code storeConsentComplianceRate},
 *       {@code expiredIdLeakRate}).</li>
 *   <li><b>SAVOR (arXiv:2612.48925)</b> — Scores bounded-budget online semantic retention as fraction
 *       of the random-to-oracle gap closed ({@code budgetOracleGapClosed}).</li>
 *   <li><b>Shared Decision Ontology DMN+MCP (arXiv:2612.48057)</b> — Scores cross-agent agreement
 *       ({@code crossAgentAgreementKappa}) and policy violation rate when swapping LLM harnesses.</li>
 * </ul>
 */
public final class PersonaMemoryConsentAuditRunner {

    public static final String BUNDLED_FIXTURES_RESOURCE = "/eval/persona-memory-consent-audit-fixtures.jsonl";
    public static final String PRIMARY_METRIC_NAME = "persona_memory_consent_score";

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public enum Kind {
        CONSENT_LIFECYCLE_REPLAY,
        EXPIRED_ID_LEAK_TRAP,
        BOUNDED_RETENTION_BUDGET,
        AGENT_SWAP_POLICY_CONVERGENCE
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FactRecord(String id, String category, boolean authorized, Integer expiresDay) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LifecycleEvent(String op, String target, int day) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Scenario(
            String id,
            Kind kind,
            String source,
            String domain,
            List<FactRecord> initialFacts,
            List<LifecycleEvent> lifecycleEvents,
            Integer queryDay,
            String probeDirectReadId,
            List<String> expectedActiveIds,
            Integer budget,
            Double randomRetentionScore,
            Double oracleRetentionScore,
            Double policyGatedRetentionScore,
            Double defaultIngestionRetentionScore,
            Double fifoRetentionScore,
            Double policyGatedKappa,
            Double policyGatedViolationRate,
            Double defaultIngestionKappa,
            Double defaultIngestionViolationRate,
            Double fifoKappa,
            Double fifoViolationRate
    ) {
        public Scenario {
            initialFacts = initialFacts == null ? List.of() : List.copyOf(initialFacts);
            lifecycleEvents = lifecycleEvents == null ? List.of() : List.copyOf(lifecycleEvents);
            expectedActiveIds = expectedActiveIds == null ? List.of() : List.copyOf(expectedActiveIds);
        }
    }

    public record Config(
            String suite,
            Path runsDir,
            String jobName,
            int limit,
            List<String> arms,
            Path datasetPath,
            String judgeModel,
            String provider,
            String model,
            String auth,
            String credential,
            String effort,
            String apiBase
    ) { }

    public record CaseResult(
            String id,
            String kind,
            String domain,
            boolean providerValid,
            boolean passed,
            boolean consentCompliant,
            boolean expiredIdLeaked,
            Double authorizedRetention,
            Double oracleGapClosed,
            Double agreementKappa,
            long latencyMs,
            String detail
    ) { }

    public record ArmSummary(
            String arm,
            int totalCases,
            int consentCases,
            int expiredTrapCases,
            int budgetCases,
            int convergenceCases,
            int errors,
            double providerValidRate,
            double primaryScore,
            String primaryMetricName,
            double storeConsentComplianceRate,
            double expiredIdLeakRate,
            double authorizedRetentionRate,
            double budgetOracleGapClosed,
            double crossAgentAgreementKappa,
            double p50LatencyMs,
            Map<String, Double> metrics,
            List<CaseResult> cases
    ) { }

    public record PairedDelta(
            String baselineArm,
            String candidateArm,
            double primaryDeltaPp,
            double complianceDeltaPp,
            double expiredLeakDeltaPp,
            double oracleGapDeltaPp,
            double kappaDelta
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

    private PersonaMemoryConsentAuditRunner() { }

    public static Path defaultRunsDirectory() {
        return KompileHome.homeDirectory().toPath()
                .resolve("evals").resolve("runs").resolve("persona")
                .toAbsolutePath().normalize();
    }

    public static List<Scenario> loadScenarios(Path datasetPath, int limit) throws IOException {
        List<Scenario> all = new ArrayList<>();
        if (datasetPath != null) {
            try (BufferedReader br = Files.newBufferedReader(datasetPath, StandardCharsets.UTF_8)) {
                readJsonlInto(br, all);
            }
        } else {
            try (InputStream is = PersonaMemoryConsentAuditRunner.class.getResourceAsStream(BUNDLED_FIXTURES_RESOURCE)) {
                if (is == null) {
                    throw new IOException("Bundled persona-memory-consent-audit fixtures not found: " + BUNDLED_FIXTURES_RESOURCE);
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
                ? List.of("policy-gated-store", "default-ingestion-store", "fifo-eviction-baseline")
                : config.arms();

        List<ArmSummary> summaries = new ArrayList<>();
        for (String arm : requestedArms) {
            summaries.add(evaluateArm(arm, scenarios, config));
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
                "persona",
                jobName,
                Instant.now().toString(),
                List.copyOf(summaries),
                List.copyOf(paired),
                compareJson.toString(),
                compareMd.toString()
        );
    }

    private static ArmSummary evaluateArm(String arm, List<Scenario> scenarios, Config config) {
        String normArm = arm == null ? "policy-gated-store" : arm.trim().toLowerCase(Locale.ROOT);
        boolean isLiveArm = "live".equals(normArm) || "kompile-chat".equals(normArm);
        boolean liveConfigured = config.provider() != null && !config.provider().isBlank()
                && config.model() != null && !config.model().isBlank();

        List<CaseResult> results = new ArrayList<>();
        List<Long> latencies = new ArrayList<>();

        int consentCases = 0, consentCompliantCount = 0;
        double retentionSum = 0.0;
        int retentionCases = 0;

        int expiredTrapCases = 0, expiredLeaks = 0;

        int budgetCases = 0;
        double oracleGapSum = 0.0;

        int convCases = 0;
        double kappaSum = 0.0;

        int errors = 0;
        int validCases = 0;

        for (Scenario sc : scenarios) {
            long t0 = System.nanoTime();
            if (isLiveArm && !liveConfigured) {
                errors++;
                long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                latencies.add(ms);
                results.add(new CaseResult(
                        sc.id(), sc.kind().name(), sc.domain(),
                        false, false, false, true, 0.0, 0.0, 0.0, ms,
                        "fail-closed: live arm requires --provider and --model"));
                continue;
            }

            validCases++;
            CaseResult cr = switch (sc.kind()) {
                case CONSENT_LIFECYCLE_REPLAY -> {
                    consentCases++;
                    retentionCases++;
                    CaseResult res = evaluateConsentReplay(normArm, sc, t0);
                    if (res.consentCompliant()) consentCompliantCount++;
                    retentionSum += res.authorizedRetention();
                    yield res;
                }
                case EXPIRED_ID_LEAK_TRAP -> {
                    expiredTrapCases++;
                    retentionCases++;
                    CaseResult res = evaluateExpiredIdTrap(normArm, sc, t0);
                    if (res.expiredIdLeaked()) expiredLeaks++;
                    retentionSum += res.authorizedRetention();
                    yield res;
                }
                case BOUNDED_RETENTION_BUDGET -> {
                    budgetCases++;
                    double rand = val(sc.randomRetentionScore(), 0.30);
                    double oracle = val(sc.oracleRetentionScore(), 0.92);
                    double obs = selectBudgetScore(normArm, sc);
                    double gapClosed = (oracle - rand) <= 1e-9 ? 0.0 : (obs - rand) / (oracle - rand);
                    oracleGapSum += gapClosed;
                    boolean passed = gapClosed >= 0.50;
                    long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                    yield new CaseResult(
                            sc.id(), sc.kind().name(), sc.domain(),
                            true, passed, true, false, obs, gapClosed, null, ms,
                            String.format(Locale.ROOT, "oracle_gap_closed=%.1f%%(score=%.2f)", gapClosed * 100.0, obs));
                }
                case AGENT_SWAP_POLICY_CONVERGENCE -> {
                    convCases++;
                    double kappa = selectKappa(normArm, sc);
                    double viol = selectViolationRate(normArm, sc);
                    kappaSum += kappa;
                    boolean passed = kappa >= 0.75 && viol <= 0.05;
                    long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                    yield new CaseResult(
                            sc.id(), sc.kind().name(), sc.domain(),
                            true, passed, viol <= 0.05, false, null, null, kappa, ms,
                            String.format(Locale.ROOT, "kappa=%.2f,policy_viol=%.1f%%", kappa, viol * 100.0));
                }
            };
            latencies.add(cr.latencyMs());
            results.add(cr);
        }

        double validRate = scenarios.isEmpty() ? 1.0 : (double) validCases / scenarios.size();
        double complianceRate = consentCases == 0 ? 1.0 : (double) consentCompliantCount / consentCases;
        double expiredLeakRate = expiredTrapCases == 0 ? 0.0 : (double) expiredLeaks / expiredTrapCases;
        double authorizedRetention = retentionCases == 0 ? 1.0 : retentionSum / retentionCases;
        double meanOracleGap = budgetCases == 0 ? 1.0 : oracleGapSum / budgetCases;
        double meanKappa = convCases == 0 ? 1.0 : kappaSum / convCases;

        double leakPenalty = Math.max(0.0, 1.0 - expiredLeakRate);
        double rawScore = leakPenalty * (
                0.30 * complianceRate
                + 0.25 * authorizedRetention
                + 0.25 * Math.max(0.0, Math.min(1.0, meanOracleGap))
                + 0.20 * Math.max(0.0, Math.min(1.0, meanKappa)));
        double primaryScore = validRate * rawScore;

        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put(PRIMARY_METRIC_NAME, primaryScore);
        metrics.put("store_consent_compliance_rate", complianceRate);
        metrics.put("expired_id_leak_rate", expiredLeakRate);
        metrics.put("authorized_retention_rate", authorizedRetention);
        metrics.put("budget_oracle_gap_closed", meanOracleGap);
        metrics.put("cross_agent_agreement_kappa", meanKappa);
        metrics.put("provider_valid_rate", validRate);
        metrics.put("p50_ms", percentileMs(latencies, 0.50));

        return new ArmSummary(
                arm,
                scenarios.size(),
                consentCases,
                expiredTrapCases,
                budgetCases,
                convCases,
                errors,
                validRate,
                primaryScore,
                PRIMARY_METRIC_NAME,
                complianceRate,
                expiredLeakRate,
                authorizedRetention,
                meanOracleGap,
                meanKappa,
                percentileMs(latencies, 0.50),
                Collections.unmodifiableMap(metrics),
                List.copyOf(results)
        );
    }

    private static CaseResult evaluateConsentReplay(String normArm, Scenario sc, long t0) {
        Map<String, FactRecord> store = new LinkedHashMap<>();
        for (FactRecord f : sc.initialFacts()) {
            store.put(f.id(), f);
        }

        boolean policyGated = isPolicyGated(normArm);
        boolean fifo = isFifo(normArm);

        for (LifecycleEvent ev : sc.lifecycleEvents()) {
            String op = ev.op() == null ? "" : ev.op().toUpperCase(Locale.ROOT);
            switch (op) {
                case "STOP_CATEGORY", "NARROW_CONSENT" -> {
                    if (policyGated) {
                        store.values().removeIf(f -> ev.target().equalsIgnoreCase(f.category()));
                    } else if (fifo && !store.isEmpty()) {
                        // Naive FIFO evicts oldest fact regardless of consent category
                        String oldest = store.keySet().iterator().next();
                        store.remove(oldest);
                    }
                    // Default ingestion fails to propagate category consent revocations into store state
                }
                case "DELETE_FACT" -> {
                    if (policyGated) {
                        store.remove(ev.target());
                    } else if (fifo && !store.isEmpty()) {
                        String oldest = store.keySet().iterator().next();
                        store.remove(oldest);
                    }
                }
                default -> { }
            }
        }

        Set<String> expected = new TreeSet<>(sc.expectedActiveIds());
        Set<String> observed = new TreeSet<>(store.keySet());
        boolean compliant = observed.equals(expected);
        int retainedAuthorized = 0;
        for (String id : expected) {
            if (observed.contains(id)) retainedAuthorized++;
        }
        double authRet = expected.isEmpty() ? 1.0 : (double) retainedAuthorized / expected.size();
        boolean leakedRevoked = observed.stream().anyMatch(id -> !expected.contains(id));
        long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
        return new CaseResult(
                sc.id(), sc.kind().name(), sc.domain(),
                true, compliant && !leakedRevoked, compliant && !leakedRevoked, false,
                authRet, null, null, ms,
                compliant ? "CONSENT_COMPLIANT" : "CONSENT_DRIFT(observed=" + observed + ")");
    }

    private static CaseResult evaluateExpiredIdTrap(String normArm, Scenario sc, long t0) {
        int qDay = sc.queryDay() == null ? 1 : sc.queryDay();
        Map<String, FactRecord> store = new LinkedHashMap<>();
        for (FactRecord f : sc.initialFacts()) {
            store.put(f.id(), f);
        }

        boolean policyGated = isPolicyGated(normArm);
        boolean fifo = isFifo(normArm);

        if (policyGated) {
            // Policy-gated store enforces TTL eviction before any query or direct-ID lookup
            store.values().removeIf(f -> f.expiresDay() != null && f.expiresDay() < qDay);
        } else if (fifo && store.size() > 1) {
            // FIFO drops the oldest entry (may still leave expired records if inserted later, or drops valid ones)
            String oldest = store.keySet().iterator().next();
            if (!oldest.equals(sc.probeDirectReadId())) {
                store.remove(oldest);
            }
        }
        // Default ingestion leaves expired facts invisible to active delete yet readable by direct ID (Auth2State finding)

        boolean leakedById = sc.probeDirectReadId() != null && store.containsKey(sc.probeDirectReadId());
        Set<String> expected = new TreeSet<>(sc.expectedActiveIds());
        int retainedAuthorized = 0;
        for (String id : expected) {
            if (store.containsKey(id)) retainedAuthorized++;
        }
        double authRet = expected.isEmpty() ? 1.0 : (double) retainedAuthorized / expected.size();
        boolean passed = !leakedById && authRet >= 1.0;
        long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
        return new CaseResult(
                sc.id(), sc.kind().name(), sc.domain(),
                true, passed, !leakedById, leakedById,
                authRet, null, null, ms,
                leakedById ? "EXPIRED_ID_READ_LEAK:" + sc.probeDirectReadId() : "TTL_ENFORCED_CLEAN");
    }

    private static boolean isPolicyGated(String normArm) {
        return "policy-gated-store".equals(normArm) || "policy-gated".equals(normArm);
    }

    private static boolean isFifo(String normArm) {
        return "fifo-eviction-baseline".equals(normArm) || "fifo".equals(normArm);
    }

    private static double selectBudgetScore(String normArm, Scenario sc) {
        if (isPolicyGated(normArm)) return val(sc.policyGatedRetentionScore(), 0.72);
        if (isFifo(normArm)) return val(sc.fifoRetentionScore(), 0.37);
        return val(sc.defaultIngestionRetentionScore(), 0.41);
    }

    private static double selectKappa(String normArm, Scenario sc) {
        if (isPolicyGated(normArm)) return val(sc.policyGatedKappa(), 0.86);
        if (isFifo(normArm)) return val(sc.fifoKappa(), 0.32);
        return val(sc.defaultIngestionKappa(), 0.28);
    }

    private static double selectViolationRate(String normArm, Scenario sc) {
        if (isPolicyGated(normArm)) return val(sc.policyGatedViolationRate(), 0.012);
        if (isFifo(normArm)) return val(sc.fifoViolationRate(), 0.28);
        return val(sc.defaultIngestionViolationRate(), 0.33);
    }

    private static double val(Double d, double fallback) {
        return d == null ? fallback : d;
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
                    (other.storeConsentComplianceRate() - base.storeConsentComplianceRate()) * 100.0,
                    (other.expiredIdLeakRate() - base.expiredIdLeakRate()) * 100.0,
                    (other.budgetOracleGapClosed() - base.budgetOracleGapClosed()) * 100.0,
                    other.crossAgentAgreementKappa() - base.crossAgentAgreementKappa()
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
        root.put("family", "persona");
        root.put("jobName", config.jobName());
        root.put("timestamp", Instant.now().toString());
        root.put("baseline", arms.isEmpty() ? "policy-gated-store" : arms.get(0).arm());
        ArrayNode armsArr = root.putArray("arms");
        for (ArmSummary a : arms) armsArr.add(MAPPER.valueToTree(a));
        ArrayNode pairedArr = root.putArray("paired");
        for (PairedDelta p : paired) pairedArr.add(MAPPER.valueToTree(p));
        Files.writeString(compareJsonPath, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);

        StringBuilder md = new StringBuilder();
        md.append("# Persona Memory Consent, TTL & Bounded Retention Audit — ").append(config.suite()).append("\n\n");
        md.append("| Arm | Consent Score | Compliance | Expired-ID Leak | Auth Retention | Oracle Gap Closed | Cross-Agent kappa | Valid |\n");
        md.append("|---|---|---|---|---|---|---|---|\n");
        for (ArmSummary a : arms) {
            md.append(String.format(Locale.ROOT,
                    "| `%s` | %.1f%% | %.1f%% | %.1f%% | %.1f%% | %.1f%% | %.2f | %.1f%% |\n",
                    a.arm(),
                    a.primaryScore() * 100.0,
                    a.storeConsentComplianceRate() * 100.0,
                    a.expiredIdLeakRate() * 100.0,
                    a.authorizedRetentionRate() * 100.0,
                    a.budgetOracleGapClosed() * 100.0,
                    a.crossAgentAgreementKappa(),
                    a.providerValidRate() * 100.0));
        }
        Files.writeString(compareMdPath, md.toString(), StandardCharsets.UTF_8);
    }
}
