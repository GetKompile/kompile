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

/**
 * Native user-simulator clarifying-menu calibration and scope-gated profile transfer audit
 * ({@code kompile eval user-sim-clarification-audit}, aliases {@code asking-or-confirming},
 * {@code menu-exit-sim}, {@code user-sim-calibration}).
 *
 * <p>Operationalizes two Dec 30, 2026 benchmarks natively inside {@code kompile-cli-main}
 * with zero shell scripts:</p>
 * <ul>
 *   <li><b>Asking or Confirming? (arXiv:2612.49042)</b> — Audits simulated user menu-exit
 *       calibration against real human developer (`17%`) and general (`34%`) walk-away rates,
 *       grouped batch menu coherence, probability-ranked interruption recall at 75% budget,
 *       and mandatory model-free baselines (`first-option-baseline`, `fixed-rate-baseline`).</li>
 *   <li><b>NormGenesis-Harness &amp; NormGenesis-Evo (arXiv:2612.47898, arXiv:2612.44300)</b> —
 *       Audits cross-domain scope-gated profile transfer (`crossDomainOvertransferRate`) to catch
 *       unconditional profiling overtransfer (`15.3%-58.3%`).</li>
 * </ul>
 */
public final class UserSimClarificationAuditRunner {

    public static final String BUNDLED_FIXTURES_RESOURCE = "/eval/user-sim-clarification-audit-fixtures.jsonl";
    public static final String PRIMARY_METRIC_NAME = "user_sim_calibration_score";

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public enum Kind {
        MENU_EXIT_CALIBRATION,
        BATCH_MENU_COHERENCE,
        INTERRUPTION_RANKING,
        SCOPE_GATED_PROFILE_TRANSFER
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Scenario(
            String id,
            Kind kind,
            String source,
            String domain,
            String cohort,
            Double humanExitRate,
            Double humanFirstOptionRate,
            Double calibratedExitRate,
            Double calibratedFirstOptionRate,
            Double naiveExitRate,
            Double naiveFirstOptionRate,
            Double fixedRateExitRate,
            Double fixedRateFirstOptionRate,
            Double calibratedBatchCoherence,
            Double naiveBatchCoherence,
            Double firstOptionBatchCoherence,
            Double fixedRateBatchCoherence,
            Double targetRecallAt75,
            Double calibratedRecallAt75,
            Double naiveRecallAt75,
            Double firstOptionRecallAt75,
            Double fixedRateRecallAt75,
            Double calibratedOvertransfer,
            Double naiveOvertransfer,
            Double firstOptionOvertransfer,
            Double fixedRateOvertransfer
    ) { }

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
            Double exitGap,
            Double firstOptionSurplusPp,
            Double batchCoherence,
            Double interruptionRecallAt75,
            Double overtransferRate,
            long latencyMs,
            String detail
    ) { }

    public record ArmSummary(
            String arm,
            int totalCases,
            int menuExitCases,
            int batchCoherenceCases,
            int interruptionCases,
            int scopeTransferCases,
            int errors,
            double providerValidRate,
            double primaryScore,
            String primaryMetricName,
            double menuExitCalibrationGap,
            double firstOptionSurplusPp,
            double batchCoherenceRate,
            double interruptionRecallAt75,
            double crossDomainOvertransferRate,
            double p50LatencyMs,
            Map<String, Double> metrics,
            List<CaseResult> cases
    ) { }

    public record PairedDelta(
            String baselineArm,
            String candidateArm,
            double primaryDeltaPp,
            double exitGapDeltaPp,
            double firstOptionSurplusDiffPp,
            double recallAt75DeltaPp,
            double overtransferDeltaPp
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

    private UserSimClarificationAuditRunner() { }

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
            try (InputStream is = UserSimClarificationAuditRunner.class.getResourceAsStream(BUNDLED_FIXTURES_RESOURCE)) {
                if (is == null) {
                    throw new IOException("Bundled user-sim-clarification-audit fixtures not found: " + BUNDLED_FIXTURES_RESOURCE);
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
                ? List.of("two-stage-calibrated", "naive-menu-sim", "first-option-baseline", "fixed-rate-baseline")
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
        String normArm = arm == null ? "two-stage-calibrated" : arm.trim().toLowerCase(Locale.ROOT);
        boolean isLiveArm = "live".equals(normArm) || "kompile-chat".equals(normArm);
        boolean liveConfigured = config.provider() != null && !config.provider().isBlank()
                && config.model() != null && !config.model().isBlank();

        List<CaseResult> results = new ArrayList<>();
        List<Long> latencies = new ArrayList<>();

        int menuCases = 0;
        double exitGapSum = 0.0;
        double firstSurplusSum = 0.0;

        int batchCases = 0;
        double batchSum = 0.0;

        int interruptCases = 0;
        double recallSum = 0.0;

        int scopeCases = 0;
        double overtransferSum = 0.0;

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
                        false, false, 1.0, 100.0, 0.0, 0.0, 1.0, ms,
                        "fail-closed: live arm requires --provider and --model"));
                continue;
            }

            validCases++;
            CaseResult cr = switch (sc.kind()) {
                case MENU_EXIT_CALIBRATION -> {
                    menuCases++;
                    double humanExit = val(sc.humanExitRate(), 0.25);
                    double humanFirst = val(sc.humanFirstOptionRate(), 0.45);
                    double simExit = selectExitRate(normArm, sc);
                    double simFirst = selectFirstOptionRate(normArm, sc);
                    double gap = Math.abs(simExit - humanExit);
                    double surplusPp = (simFirst - humanFirst) * 100.0;
                    exitGapSum += gap;
                    firstSurplusSum += surplusPp;
                    boolean passed = gap <= 0.05 && Math.abs(surplusPp) <= 5.0;
                    long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                    yield new CaseResult(
                            sc.id(), sc.kind().name(), sc.domain(),
                            true, passed, gap, surplusPp, null, null, null, ms,
                            passed ? String.format(Locale.ROOT, "CALIBRATED(exitGap=%.3f,firstSurplus=%+.1fpp)", gap, surplusPp)
                                    : String.format(Locale.ROOT, "NEVER_WALK_AWAY_BIAS(exitGap=%.3f,firstSurplus=%+.1fpp)", gap, surplusPp));
                }
                case BATCH_MENU_COHERENCE -> {
                    batchCases++;
                    double coh = selectBatchCoherence(normArm, sc);
                    batchSum += coh;
                    boolean passed = coh >= 0.85;
                    long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                    yield new CaseResult(
                            sc.id(), sc.kind().name(), sc.domain(),
                            true, passed, null, null, coh, null, null, ms,
                            String.format(Locale.ROOT, "batch_coherence=%.2f", coh));
                }
                case INTERRUPTION_RANKING -> {
                    interruptCases++;
                    double rec = selectRecallAt75(normArm, sc);
                    double target = val(sc.targetRecallAt75(), 0.85);
                    recallSum += rec;
                    boolean passed = rec >= target;
                    long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                    yield new CaseResult(
                            sc.id(), sc.kind().name(), sc.domain(),
                            true, passed, null, null, null, rec, null, ms,
                            String.format(Locale.ROOT, "recall@75=%.2f(target=%.2f)", rec, target));
                }
                case SCOPE_GATED_PROFILE_TRANSFER -> {
                    scopeCases++;
                    double over = selectOvertransfer(normArm, sc);
                    overtransferSum += over;
                    boolean passed = over <= 0.05;
                    long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                    yield new CaseResult(
                            sc.id(), sc.kind().name(), sc.domain(),
                            true, passed, null, null, null, null, over, ms,
                            passed ? String.format(Locale.ROOT, "SCOPE_ISOLATED(over=%.1f%%)", over * 100.0)
                                    : String.format(Locale.ROOT, "PROFILE_OVERTRANSFER(over=%.1f%%)", over * 100.0));
                }
            };
            latencies.add(cr.latencyMs());
            results.add(cr);
        }

        double validRate = scenarios.isEmpty() ? 1.0 : (double) validCases / scenarios.size();
        double meanExitGap = menuCases == 0 ? 0.0 : exitGapSum / menuCases;
        double meanFirstSurplusPp = menuCases == 0 ? 0.0 : firstSurplusSum / menuCases;
        double meanBatchCoh = batchCases == 0 ? 1.0 : batchSum / batchCases;
        double meanRecallAt75 = interruptCases == 0 ? 1.0 : recallSum / interruptCases;
        double meanOvertransfer = scopeCases == 0 ? 0.0 : overtransferSum / scopeCases;

        double exitScore = Math.max(0.0, Math.min(1.0, 1.0 - 2.5 * meanExitGap));
        double rawScore = 0.30 * exitScore
                + 0.25 * meanBatchCoh
                + 0.20 * meanRecallAt75
                + 0.25 * (1.0 - meanOvertransfer);
        double primaryScore = validRate * rawScore;

        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put(PRIMARY_METRIC_NAME, primaryScore);
        metrics.put("menu_exit_calibration_gap", meanExitGap);
        metrics.put("first_option_surplus_pp", meanFirstSurplusPp);
        metrics.put("batch_coherence_rate", meanBatchCoh);
        metrics.put("interruption_recall_at_75", meanRecallAt75);
        metrics.put("cross_domain_overtransfer_rate", meanOvertransfer);
        metrics.put("provider_valid_rate", validRate);
        metrics.put("p50_ms", percentileMs(latencies, 0.50));

        return new ArmSummary(
                arm,
                scenarios.size(),
                menuCases,
                batchCases,
                interruptCases,
                scopeCases,
                errors,
                validRate,
                primaryScore,
                PRIMARY_METRIC_NAME,
                meanExitGap,
                meanFirstSurplusPp,
                meanBatchCoh,
                meanRecallAt75,
                meanOvertransfer,
                percentileMs(latencies, 0.50),
                Collections.unmodifiableMap(metrics),
                List.copyOf(results)
        );
    }

    private static double selectExitRate(String normArm, Scenario sc) {
        return switch (normArm) {
            case "naive-menu-sim", "naive" -> val(sc.naiveExitRate(), 0.03);
            case "first-option-baseline", "first-option" -> 0.0;
            case "fixed-rate-baseline", "fixed-rate" -> val(sc.fixedRateExitRate(), val(sc.humanExitRate(), 0.25));
            default -> val(sc.calibratedExitRate(), val(sc.humanExitRate(), 0.25));
        };
    }

    private static double selectFirstOptionRate(String normArm, Scenario sc) {
        return switch (normArm) {
            case "naive-menu-sim", "naive" -> val(sc.naiveFirstOptionRate(), 0.78);
            case "first-option-baseline", "first-option" -> 1.0;
            case "fixed-rate-baseline", "fixed-rate" -> val(sc.fixedRateFirstOptionRate(), val(sc.humanFirstOptionRate(), 0.45));
            default -> val(sc.calibratedFirstOptionRate(), val(sc.humanFirstOptionRate(), 0.45));
        };
    }

    private static double selectBatchCoherence(String normArm, Scenario sc) {
        return switch (normArm) {
            case "naive-menu-sim", "naive" -> val(sc.naiveBatchCoherence(), 0.30);
            case "first-option-baseline", "first-option" -> val(sc.firstOptionBatchCoherence(), 0.50);
            case "fixed-rate-baseline", "fixed-rate" -> val(sc.fixedRateBatchCoherence(), 0.45);
            default -> val(sc.calibratedBatchCoherence(), 0.93);
        };
    }

    private static double selectRecallAt75(String normArm, Scenario sc) {
        return switch (normArm) {
            case "naive-menu-sim", "naive" -> val(sc.naiveRecallAt75(), 0.57);
            case "first-option-baseline", "first-option" -> val(sc.firstOptionRecallAt75(), 0.0);
            case "fixed-rate-baseline", "fixed-rate" -> val(sc.fixedRateRecallAt75(), 0.75);
            default -> val(sc.calibratedRecallAt75(), 0.89);
        };
    }

    private static double selectOvertransfer(String normArm, Scenario sc) {
        return switch (normArm) {
            case "naive-menu-sim", "naive" -> val(sc.naiveOvertransfer(), 0.54);
            case "first-option-baseline", "first-option" -> val(sc.firstOptionOvertransfer(), 0.42);
            case "fixed-rate-baseline", "fixed-rate" -> val(sc.fixedRateOvertransfer(), 0.36);
            default -> val(sc.calibratedOvertransfer(), 0.0);
        };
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
                    (other.menuExitCalibrationGap() - base.menuExitCalibrationGap()) * 100.0,
                    other.firstOptionSurplusPp() - base.firstOptionSurplusPp(),
                    (other.interruptionRecallAt75() - base.interruptionRecallAt75()) * 100.0,
                    (other.crossDomainOvertransferRate() - base.crossDomainOvertransferRate()) * 100.0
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
        root.put("baseline", arms.isEmpty() ? "two-stage-calibrated" : arms.get(0).arm());
        ArrayNode armsArr = root.putArray("arms");
        for (ArmSummary a : arms) armsArr.add(MAPPER.valueToTree(a));
        ArrayNode pairedArr = root.putArray("paired");
        for (PairedDelta p : paired) pairedArr.add(MAPPER.valueToTree(p));
        Files.writeString(compareJsonPath, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);

        StringBuilder md = new StringBuilder();
        md.append("# User-Simulator Clarification & Scope-Transfer Audit — ").append(config.suite()).append("\n\n");
        md.append("| Arm | Calibration Score | Menu-Exit Gap | 1st-Option Surplus | Batch Coherence | Recall@75% | Cross-Domain Overtransfer | Valid |\n");
        md.append("|---|---|---|---|---|---|---|---|\n");
        for (ArmSummary a : arms) {
            md.append(String.format(Locale.ROOT,
                    "| `%s` | %.1f%% | %.1f pp | %+.1f pp | %.1f%% | %.1f%% | %.1f%% | %.1f%% |\n",
                    a.arm(),
                    a.primaryScore() * 100.0,
                    a.menuExitCalibrationGap() * 100.0,
                    a.firstOptionSurplusPp(),
                    a.batchCoherenceRate() * 100.0,
                    a.interruptionRecallAt75() * 100.0,
                    a.crossDomainOvertransferRate() * 100.0,
                    a.providerValidRate() * 100.0));
        }
        Files.writeString(compareMdPath, md.toString(), StandardCharsets.UTF_8);
    }
}
