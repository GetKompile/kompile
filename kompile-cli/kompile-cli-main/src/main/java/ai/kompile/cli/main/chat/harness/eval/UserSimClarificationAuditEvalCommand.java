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
 * First-class native CLI subcommand {@code kompile eval user-sim-clarification-audit}
 * (aliases {@code asking-or-confirming}, {@code menu-exit-sim}, {@code user-sim-calibration}).
 */
@CommandLine.Command(
        name = "user-sim-clarification-audit",
        aliases = {"asking-or-confirming", "menu-exit-sim", "user-sim-calibration"},
        description = "Run native Asking-or-Confirming menu-exit calibration & NormGenesis scope-gated profile transfer audit.",
        mixinStandardHelpOptions = true
)
public class UserSimClarificationAuditEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "user-sim-clarification-audit",
            description = "Suite ID: user-sim-clarification-audit | asking-or-confirming | menu-exit-sim | user-sim-calibration")
    String suite = "user-sim-clarification-audit";

    @CommandLine.Option(names = {"--arms", "--arm"},
            defaultValue = "two-stage-calibrated,naive-menu-sim,first-option-baseline,fixed-rate-baseline",
            description = "Comma-separated arms: two-stage-calibrated | naive-menu-sim | first-option-baseline | fixed-rate-baseline | kompile-chat | live")
    String arms = "two-stage-calibrated,naive-menu-sim,first-option-baseline,fixed-rate-baseline";

    @CommandLine.Option(names = "--limit", defaultValue = "18",
            description = "Maximum number of scenarios to evaluate")
    int limit = 18;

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
                            (arms == null ? "two-stage-calibrated,naive-menu-sim,first-option-baseline,fixed-rate-baseline" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) {
                parsedArms = List.of("two-stage-calibrated", "naive-menu-sim", "first-option-baseline", "fixed-rate-baseline");
            }
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : suite + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : UserSimClarificationAuditRunner.defaultRunsDirectory();
            Path resolvedDataset = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            UserSimClarificationAuditRunner.Config cfg = new UserSimClarificationAuditRunner.Config(
                    suite, resolvedRuns, resolvedJob, limit, parsedArms, resolvedDataset,
                    judgeModel, provider, model, auth, credential, effort, apiBase);
            UserSimClarificationAuditRunner.RunReport report = UserSimClarificationAuditRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else {
                for (UserSimClarificationAuditRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "User-Sim Clarification Audit [%s / %s]: score=%.1f%% exitGap=%.1fpp "
                                    + "firstSurplus=%+.1fpp batchCoh=%.1f%% recall@75=%.1f%% overtransfer=%.1f%% valid=%.1f%%%n",
                            report.suite(), a.arm(),
                            a.primaryScore() * 100.0,
                            a.menuExitCalibrationGap() * 100.0,
                            a.firstOptionSurplusPp(),
                            a.batchCoherenceRate() * 100.0,
                            a.interruptionRecallAt75() * 100.0,
                            a.crossDomainOvertransferRate() * 100.0,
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
