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

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import picocli.CommandLine;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * First-class native CLI subcommand {@code kompile eval social-sim-identifiability}
 * (aliases {@code classnetbench}, {@code sim-twin-audit}, {@code habitus-sim}, {@code role-equilibrium}).
 */
@CommandLine.Command(
        name = "social-sim-identifiability",
        aliases = {"classnetbench", "sim-twin-audit", "habitus-sim", "role-equilibrium"},
        description = "Run native ClassNetBench random-twin audit, name/order bias, HabitusSim & role-equilibrium eval.",
        mixinStandardHelpOptions = true
)
public class SocialSimIdentifiabilityEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "social-sim-identifiability",
            description = "Suite ID: social-sim-identifiability | classnetbench | sim-twin-audit | habitus-sim | role-equilibrium")
    String suite = "social-sim-identifiability";

    @CommandLine.Option(names = {"--arms", "--arm"},
            defaultValue = "habitus-calibrated,static-profile,random-twin,label-permuted",
            description = "Comma-separated arms: habitus-calibrated | static-profile | random-twin | label-permuted | kompile-chat | live")
    String arms = "habitus-calibrated,static-profile,random-twin,label-permuted";

    @CommandLine.Option(names = "--limit", defaultValue = "16",
            description = "Maximum number of social-simulation scenarios to evaluate")
    int limit = 16;

    @CommandLine.Option(names = "--dataset", description = "Optional external JSONL dataset file overriding bundled fixtures")
    String dataset;

    @CommandLine.Option(names = "--runs-dir", description = "Output directory for *-compare.{json,md} reports")
    String runsDir;

    @CommandLine.Option(names = "--job", description = "Custom job / report prefix")
    String job;

    @CommandLine.Option(names = "--judge-model", description = "Optional LLM judge model metadata")
    String judgeModel;

    @CommandLine.Option(names = "--provider", description = "Kompile provider for live arms")
    String provider;

    @CommandLine.Option(names = "--model", description = "Target model ID for live arms")
    String model;

    @CommandLine.Option(names = "--auth", description = "Authentication mode (oauth, api-key)")
    String auth;

    @CommandLine.Option(names = "--credential", description = "Saved Kompile credential alias")
    String credential;

    @CommandLine.Option(names = "--effort", description = "Reasoning effort")
    String effort;

    @CommandLine.Option(names = "--api-base", description = "Override API base URL")
    String apiBase;

    @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON summary")
    boolean json;

    @CommandLine.Spec
    CommandLine.Model.CommandSpec spec;

    @Override
    public Integer call() {
        var out = spec != null ? spec.commandLine().getOut() : new java.io.PrintWriter(System.out, true);
        var err = spec != null ? spec.commandLine().getErr() : new java.io.PrintWriter(System.err, true);
        try {
            List<String> parsedArms = Arrays.stream(
                            (arms == null ? "habitus-calibrated,static-profile,random-twin,label-permuted" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) {
                parsedArms = List.of("habitus-calibrated", "static-profile", "random-twin", "label-permuted");
            }
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : suite + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : SocialSimIdentifiabilityRunner.defaultRunsDirectory();
            Path resolvedDataset = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            SocialSimIdentifiabilityRunner.Config cfg = new SocialSimIdentifiabilityRunner.Config(
                    suite, resolvedRuns, resolvedJob, limit, parsedArms, resolvedDataset,
                    judgeModel, provider, model, auth, credential, effort, apiBase);
            SocialSimIdentifiabilityRunner.RunReport report = SocialSimIdentifiabilityRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else {
                for (SocialSimIdentifiabilityRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "Social Sim Identifiability [%s / %s]: score=%.1f%% twinLift=%+.3f silent=%s "
                                    + "bias=%.2fx roleSwapDrop=%.1fpp habitusMae=%.3f valid=%.1f%%%n",
                            report.suite(), a.arm(),
                            a.primaryScore() * 100.0,
                            a.twinLiftDelta(),
                            a.structurallySilent(),
                            a.nameOrderBiasRatio(),
                            a.roleSwapSpecializationDrop() * 100.0,
                            a.habitusCalibrationMae(),
                            a.providerValidRate() * 100.0);
                }
                if (report.compareMdPath() != null) {
                    out.println("Reports written to: " + report.compareMdPath() + " & " + report.compareJsonPath());
                }
            }
            out.flush();
            return 0;
        } catch (Exception e) {
            err.println("Error: " + e.getMessage());
            err.flush();
            return 1;
        }
    }
}
