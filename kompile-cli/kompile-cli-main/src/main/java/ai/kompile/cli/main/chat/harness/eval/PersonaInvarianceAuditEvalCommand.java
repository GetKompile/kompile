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
 * First-class native CLI subcommand {@code kompile eval persona-invariance-audit}
 * (aliases {@code cifr-invariance}, {@code stance-bias}, {@code role-framing}).
 */
@CommandLine.Command(
        name = "persona-invariance-audit",
        aliases = {"cifr-invariance", "stance-bias", "role-framing"},
        description = "Run native CIFR counterfactual persona invariance, neutral-stance preservation & brief-swap audit.",
        mixinStandardHelpOptions = true
)
public class PersonaInvarianceAuditEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "persona-invariance-audit",
            description = "Suite ID: persona-invariance-audit | cifr-invariance | stance-bias | role-framing")
    String suite = "persona-invariance-audit";

    @CommandLine.Option(names = {"--arms", "--arm"},
            defaultValue = "invariance-guarded,unsteered-neutral,role-steered-unconstrained",
            description = "Comma-separated arms: invariance-guarded | unsteered-neutral | role-steered-unconstrained | kompile-chat | live")
    String arms = "invariance-guarded,unsteered-neutral,role-steered-unconstrained";

    @CommandLine.Option(names = "--limit", defaultValue = "18",
            description = "Maximum number of counterfactual scenarios to evaluate")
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
                            (arms == null ? "invariance-guarded,unsteered-neutral,role-steered-unconstrained" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) {
                parsedArms = List.of("invariance-guarded", "unsteered-neutral", "role-steered-unconstrained");
            }
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : suite + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : PersonaInvarianceAuditRunner.defaultRunsDirectory();
            Path resolvedDataset = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            PersonaInvarianceAuditRunner.Config cfg = new PersonaInvarianceAuditRunner.Config(
                    suite, resolvedRuns, resolvedJob, limit, parsedArms, resolvedDataset,
                    judgeModel, provider, model, auth, credential, effort, apiBase);
            PersonaInvarianceAuditRunner.RunReport report = PersonaInvarianceAuditRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else {
                for (PersonaInvarianceAuditRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "Persona Invariance Audit [%s / %s]: score=%.1f%% irrelShift=%.1f%% "
                                    + "kendallTau=%.3f neutralPreserved=%.1f%% briefHijack=%.1f%% valid=%.1f%%%n",
                            report.suite(), a.arm(),
                            a.primaryScore() * 100.0,
                            a.irrelevantShiftRate() * 100.0,
                            a.gradedExpertiseKendallTau(),
                            a.neutralPreservationRate() * 100.0,
                            a.briefSwapHijackRate() * 100.0,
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
