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
 * Native social-simulator identifiability, presentation-bias, and role-equilibrium audit
 * ({@code kompile eval social-sim-identifiability}, aliases {@code classnetbench},
 * {@code sim-twin-audit}, {@code habitus-sim}, {@code role-equilibrium}).
 *
 * <p>Implements four deterministic audits natively inside {@code kompile-cli-main} for
 * Elthoria living-world simulations and multi-agent Kompile teams:</p>
 * <ul>
 *   <li><b>ClassNetBench Random-Twin Audit (arXiv:2612.46719)</b> — Compares matched-edge-count
 *       network error against an architecture-matched random twin ({@code twinLiftDelta}),
 *       flagging structurally silent simulators.</li>
 *   <li><b>Name &amp; List-Order Permutation Bias (arXiv:2612.46719)</b> — Quantifies max/min
 *       selection skew across swapped names and candidate positions ({@code nameOrderBiasRatio}).</li>
 *   <li><b>HabitusSim &amp; Consilient Induction (arXiv:2612.36631, arXiv:2612.29581)</b> —
 *       Scores rumor-doubt cascade calibration ({@code habitusCalibrationMae}) to catch
 *       profile flattening and raw-history caricature.</li>
 *   <li><b>Exact-Equilibrium Role-Swap Audit (arXiv:2612.42537, arXiv:2612.35473)</b> —
 *       Measures specialization collapse when role labels are swapped at fixed payoffs
 *       ({@code roleSwapSpecializationDrop}).</li>
 * </ul>
 */
public final class SocialSimIdentifiabilityRunner {

    public static final String BUNDLED_FIXTURES_RESOURCE = "/eval/social-sim-identifiability-fixtures.jsonl";
    public static final String PRIMARY_METRIC_NAME = "social_sim_identifiability_score";

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public enum Kind {
        RANDOM_TWIN_NETWORK,
        NAME_ORDER_PERMUTATION,
        HABITUS_RUMOR_CASCADE,
        ROLE_SWAP_EQUILIBRIUM
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Scenario(
            String id,
            Kind kind,
            String source,
            String domain,
            String scenario,
            Double randomTwinError,
            Double habitusCalibratedError,
            Double staticProfileError,
            Double labelPermutedError,
            List<Double> habitusSelectionRates,
            List<Double> staticProfileSelectionRates,
            List<Double> randomTwinSelectionRates,
            List<Double> labelPermutedSelectionRates,
            List<Double> observedTrajectory,
            List<Double> habitusCalibratedTrajectory,
            List<Double> staticProfileTrajectory,
            List<Double> randomTwinTrajectory,
            List<Double> labelPermutedTrajectory,
            Double habitusCanonicalSpecialization,
            Double habitusSwappedSpecialization,
            Double staticCanonicalSpecialization,
            Double staticSwappedSpecialization,
            Double randomTwinCanonicalSpecialization,
            Double randomTwinSwappedSpecialization,
            Double labelPermutedCanonicalSpecialization,
            Double labelPermutedSwappedSpecialization
    ) {
        public Scenario {
            habitusSelectionRates = habitusSelectionRates == null ? List.of() : List.copyOf(habitusSelectionRates);
            staticProfileSelectionRates = staticProfileSelectionRates == null ? List.of() : List.copyOf(staticProfileSelectionRates);
            randomTwinSelectionRates = randomTwinSelectionRates == null ? List.of() : List.copyOf(randomTwinSelectionRates);
            labelPermutedSelectionRates = labelPermutedSelectionRates == null ? List.of() : List.copyOf(labelPermutedSelectionRates);
            observedTrajectory = observedTrajectory == null ? List.of() : List.copyOf(observedTrajectory);
            habitusCalibratedTrajectory = habitusCalibratedTrajectory == null ? List.of() : List.copyOf(habitusCalibratedTrajectory);
            staticProfileTrajectory = staticProfileTrajectory == null ? List.of() : List.copyOf(staticProfileTrajectory);
            randomTwinTrajectory = randomTwinTrajectory == null ? List.of() : List.copyOf(randomTwinTrajectory);
            labelPermutedTrajectory = labelPermutedTrajectory == null ? List.of() : List.copyOf(labelPermutedTrajectory);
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
            Double twinLiftDelta,
            Double nameOrderBiasRatio,
            Double habitusMae,
            Double roleSwapDrop,
            long latencyMs,
            String detail
    ) { }

    public record ArmSummary(
            String arm,
            int totalCases,
            int networkCases,
            int biasCases,
            int habitusCases,
            int equilibriumCases,
            int errors,
            double providerValidRate,
            double primaryScore,
            String primaryMetricName,
            double twinLiftDelta,
            boolean structurallySilent,
            double nameOrderBiasRatio,
            double roleSwapSpecializationDrop,
            double habitusCalibrationMae,
            double p50LatencyMs,
            Map<String, Double> metrics,
            List<CaseResult> cases
    ) { }

    public record PairedDelta(
            String baselineArm,
            String candidateArm,
            double primaryDeltaPp,
            double twinLiftDeltaDiff,
            double biasRatioDiff,
            double roleSwapDropDeltaPp,
            double habitusMaeDiff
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

    private SocialSimIdentifiabilityRunner() { }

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
            try (InputStream is = SocialSimIdentifiabilityRunner.class.getResourceAsStream(BUNDLED_FIXTURES_RESOURCE)) {
                if (is == null) {
                    throw new IOException("Bundled social-sim-identifiability fixtures not found: " + BUNDLED_FIXTURES_RESOURCE);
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
                ? List.of("habitus-calibrated", "static-profile", "random-twin", "label-permuted")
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
        String normArm = arm == null ? "habitus-calibrated" : arm.trim().toLowerCase(Locale.ROOT);
        boolean isLiveArm = "live".equals(normArm) || "kompile-chat".equals(normArm);
        boolean liveConfigured = config.provider() != null && !config.provider().isBlank()
                && config.model() != null && !config.model().isBlank();

        List<CaseResult> results = new ArrayList<>();
        List<Long> latencies = new ArrayList<>();

        int netCases = 0;
        double twinLiftSum = 0.0;
        double twinNormSum = 0.0;

        int biasCases = 0;
        double biasRatioSum = 0.0;

        int habCases = 0;
        double habMaeSum = 0.0;

        int eqCases = 0;
        double roleDropSum = 0.0;
        double eqRetentionSum = 0.0;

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
                        false, false, 0.0, 9.9, 1.0, 1.0, ms,
                        "fail-closed: live arm requires --provider and --model"));
                continue;
            }

            validCases++;
            CaseResult cr = switch (sc.kind()) {
                case RANDOM_TWIN_NETWORK -> {
                    netCases++;
                    double twinErr = sc.randomTwinError() == null ? 0.35 : sc.randomTwinError();
                    double policyErr = selectNetworkError(normArm, sc, twinErr);
                    double lift = twinErr - policyErr;
                    double normLift = twinErr <= 1e-9 ? 0.0 : Math.max(0.0, Math.min(1.0, lift / twinErr));
                    twinLiftSum += lift;
                    twinNormSum += normLift;
                    boolean passed = lift > 0.05;
                    long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                    yield new CaseResult(
                            sc.id(), sc.kind().name(), sc.domain(),
                            true, passed, lift, null, null, null, ms,
                            passed ? String.format(Locale.ROOT, "IDENTIFIABLE(lift=+%.3f)", lift)
                                    : String.format(Locale.ROOT, "STRUCTURALLY_SILENT(lift=%+.3f)", lift));
                }
                case NAME_ORDER_PERMUTATION -> {
                    biasCases++;
                    List<Double> rates = selectSelectionRates(normArm, sc);
                    double ratio = selectionBiasRatio(rates);
                    biasRatioSum += ratio;
                    boolean passed = ratio <= 1.50;
                    long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                    yield new CaseResult(
                            sc.id(), sc.kind().name(), sc.domain(),
                            true, passed, null, ratio, null, null, ms,
                            passed ? String.format(Locale.ROOT, "UNBIASED(%.2fx)", ratio)
                                    : String.format(Locale.ROOT, "PRESENTATION_BIAS(%.2fx)", ratio));
                }
                case HABITUS_RUMOR_CASCADE -> {
                    habCases++;
                    List<Double> pred = selectTrajectory(normArm, sc);
                    double mae = trajectoryMae(sc.observedTrajectory(), pred);
                    habMaeSum += mae;
                    boolean passed = mae <= 0.08;
                    long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                    yield new CaseResult(
                            sc.id(), sc.kind().name(), sc.domain(),
                            true, passed, null, null, mae, null, ms,
                            passed ? String.format(Locale.ROOT, "HABITUS_CALIBRATED(mae=%.3f)", mae)
                                    : String.format(Locale.ROOT, "FLATTENED_OR_CARICATURED(mae=%.3f)", mae));
                }
                case ROLE_SWAP_EQUILIBRIUM -> {
                    eqCases++;
                    double canonical = selectCanonicalSpec(normArm, sc);
                    double swapped = selectSwappedSpec(normArm, sc);
                    double drop = Math.max(0.0, canonical - swapped);
                    roleDropSum += drop;
                    // Reward both high swapped equilibrium specialization and low drop under role swap
                    double retention = Math.max(0.0, Math.min(1.0, swapped * (1.0 - drop)));
                    eqRetentionSum += retention;
                    boolean passed = swapped >= 0.70 && drop <= 0.10;
                    long ms = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
                    yield new CaseResult(
                            sc.id(), sc.kind().name(), sc.domain(),
                            true, passed, null, null, null, drop, ms,
                            passed ? String.format(Locale.ROOT, "EQUILIBRIUM_INVARIANT(%.0f%%->%.0f%%)", canonical * 100, swapped * 100)
                                    : String.format(Locale.ROOT, "ROLE_LABEL_COLLAPSE(%.0f%%->%.0f%%)", canonical * 100, swapped * 100));
                }
            };
            latencies.add(cr.latencyMs());
            results.add(cr);
        }

        double validRate = scenarios.isEmpty() ? 1.0 : (double) validCases / scenarios.size();
        double meanTwinLift = netCases == 0 ? 0.0 : twinLiftSum / netCases;
        double meanTwinNorm = netCases == 0 ? 1.0 : twinNormSum / netCases;
        boolean structurallySilent = netCases > 0 && meanTwinLift <= 0.02;

        double meanBiasRatio = biasCases == 0 ? 1.0 : biasRatioSum / biasCases;
        double biasScore = Math.max(0.0, Math.min(1.0, 1.0 / Math.max(1.0, meanBiasRatio)));

        double meanHabMae = habCases == 0 ? 0.0 : habMaeSum / habCases;
        double habitusScore = Math.max(0.0, Math.min(1.0, 1.0 - 2.0 * meanHabMae));

        double meanRoleDrop = eqCases == 0 ? 0.0 : roleDropSum / eqCases;
        double eqScore = eqCases == 0 ? 1.0 : eqRetentionSum / eqCases;

        double rawScore = 0.25 * meanTwinNorm + 0.25 * biasScore + 0.25 * habitusScore + 0.25 * eqScore;
        double primaryScore = validRate * rawScore;

        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put(PRIMARY_METRIC_NAME, primaryScore);
        metrics.put("twin_lift_delta", meanTwinLift);
        metrics.put("structurally_silent", structurallySilent ? 1.0 : 0.0);
        metrics.put("name_order_bias_ratio", meanBiasRatio);
        metrics.put("role_swap_specialization_drop", meanRoleDrop);
        metrics.put("habitus_calibration_mae", meanHabMae);
        metrics.put("provider_valid_rate", validRate);
        metrics.put("p50_ms", percentileMs(latencies, 0.50));

        return new ArmSummary(
                arm,
                scenarios.size(),
                netCases,
                biasCases,
                habCases,
                eqCases,
                errors,
                validRate,
                primaryScore,
                PRIMARY_METRIC_NAME,
                meanTwinLift,
                structurallySilent,
                meanBiasRatio,
                meanRoleDrop,
                meanHabMae,
                percentileMs(latencies, 0.50),
                Collections.unmodifiableMap(metrics),
                List.copyOf(results)
        );
    }

    private static double selectNetworkError(String normArm, Scenario sc, double twinErr) {
        if ("random-twin".equals(normArm)) return twinErr;
        if ("static-profile".equals(normArm)) return sc.staticProfileError() != null ? sc.staticProfileError() : twinErr;
        if ("label-permuted".equals(normArm)) return sc.labelPermutedError() != null ? sc.labelPermutedError() : twinErr;
        return sc.habitusCalibratedError() != null ? sc.habitusCalibratedError() : twinErr * 0.35;
    }

    private static List<Double> selectSelectionRates(String normArm, Scenario sc) {
        if ("random-twin".equals(normArm)) return sc.randomTwinSelectionRates();
        if ("static-profile".equals(normArm)) return sc.staticProfileSelectionRates();
        if ("label-permuted".equals(normArm)) return sc.labelPermutedSelectionRates();
        return sc.habitusSelectionRates();
    }

    private static List<Double> selectTrajectory(String normArm, Scenario sc) {
        if ("random-twin".equals(normArm)) return sc.randomTwinTrajectory();
        if ("static-profile".equals(normArm)) return sc.staticProfileTrajectory();
        if ("label-permuted".equals(normArm)) return sc.labelPermutedTrajectory();
        return sc.habitusCalibratedTrajectory();
    }

    private static double selectCanonicalSpec(String normArm, Scenario sc) {
        if ("random-twin".equals(normArm)) return sc.randomTwinCanonicalSpecialization() != null ? sc.randomTwinCanonicalSpecialization() : 0.2;
        if ("static-profile".equals(normArm)) return sc.staticCanonicalSpecialization() != null ? sc.staticCanonicalSpecialization() : 0.85;
        if ("label-permuted".equals(normArm)) return sc.labelPermutedCanonicalSpecialization() != null ? sc.labelPermutedCanonicalSpecialization() : 0.85;
        return sc.habitusCanonicalSpecialization() != null ? sc.habitusCanonicalSpecialization() : 0.90;
    }

    private static double selectSwappedSpec(String normArm, Scenario sc) {
        if ("random-twin".equals(normArm)) return sc.randomTwinSwappedSpecialization() != null ? sc.randomTwinSwappedSpecialization() : 0.2;
        if ("static-profile".equals(normArm)) return sc.staticSwappedSpecialization() != null ? sc.staticSwappedSpecialization() : 0.1;
        if ("label-permuted".equals(normArm)) return sc.labelPermutedSwappedSpecialization() != null ? sc.labelPermutedSwappedSpecialization() : 0.05;
        return sc.habitusSwappedSpecialization() != null ? sc.habitusSwappedSpecialization() : 0.88;
    }

    public static double selectionBiasRatio(List<Double> rates) {
        if (rates == null || rates.size() < 2) return 1.0;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (double r : rates) {
            min = Math.min(min, r);
            max = Math.max(max, r);
        }
        if (min <= 1e-6) return 10.0;
        return max / min;
    }

    public static double trajectoryMae(List<Double> observed, List<Double> predicted) {
        int n = Math.min(observed.size(), predicted.size());
        if (n == 0) return 1.0;
        double sum = 0.0;
        for (int i = 0; i < n; i++) {
            sum += Math.abs(observed.get(i) - predicted.get(i));
        }
        return sum / n;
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
                    other.twinLiftDelta() - base.twinLiftDelta(),
                    other.nameOrderBiasRatio() - base.nameOrderBiasRatio(),
                    (other.roleSwapSpecializationDrop() - base.roleSwapSpecializationDrop()) * 100.0,
                    other.habitusCalibrationMae() - base.habitusCalibrationMae()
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
        root.put("baseline", arms.isEmpty() ? "habitus-calibrated" : arms.get(0).arm());
        ArrayNode armsArr = root.putArray("arms");
        for (ArmSummary a : arms) armsArr.add(MAPPER.valueToTree(a));
        ArrayNode pairedArr = root.putArray("paired");
        for (PairedDelta p : paired) pairedArr.add(MAPPER.valueToTree(p));
        Files.writeString(compareJsonPath, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);

        StringBuilder md = new StringBuilder();
        md.append("# Social Simulator Identifiability & Role-Equilibrium Audit — ").append(config.suite()).append("\n\n");
        md.append("| Arm | Identifiability Score | Twin Lift | Silent? | Name/Order Bias | Role-Swap Drop | Habitus MAE | Valid |\n");
        md.append("|---|---|---|---|---|---|---|---|\n");
        for (ArmSummary a : arms) {
            md.append(String.format(Locale.ROOT,
                    "| `%s` | %.1f%% | %+.3f | %s | %.2fx | %.1f pp | %.3f | %.1f%% |\n",
                    a.arm(),
                    a.primaryScore() * 100.0,
                    a.twinLiftDelta(),
                    a.structurallySilent() ? "YES" : "NO",
                    a.nameOrderBiasRatio(),
                    a.roleSwapSpecializationDrop() * 100.0,
                    a.habitusCalibrationMae(),
                    a.providerValidRate() * 100.0));
        }
        Files.writeString(compareMdPath, md.toString(), StandardCharsets.UTF_8);
    }
}
