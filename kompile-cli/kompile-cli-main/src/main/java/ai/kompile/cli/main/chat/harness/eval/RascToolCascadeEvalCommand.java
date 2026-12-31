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
 * First-class native CLI subcommand {@code kompile eval rasc-tool-cascade}
 * (aliases {@code rasc}, {@code speculative-cascade}, {@code pre-exec-check}, {@code fh-audit})
 * running RASC reversibility-aware speculative tool cascades, pre-execution check recovery,
 * and First-Hit Maclaurin (FH-Audit) cascade certification directly inside Kompile.
 */
@CommandLine.Command(
        name = "rasc-tool-cascade",
        aliases = {"rasc", "speculative-cascade", "pre-exec-check", "fh-audit"},
        description = "Run native RASC reversibility-gated tool cascade, pre-execution check & FH-Audit evals.",
        mixinStandardHelpOptions = true
)
public class RascToolCascadeEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "rasc-tool-cascade",
            description = "Suite ID: rasc-tool-cascade | rasc | speculative-cascade | pre-exec-check | fh-audit")
    String suite = "rasc-tool-cascade";

    @CommandLine.Option(names = {"--arms", "--arm"}, defaultValue = "rasc-reversibility-gate,confidence-only-cascade,always-target",
            description = "Comma-separated arms: rasc-reversibility-gate | confidence-only-cascade | always-target | kompile-local | kompile-chat | live")
    String arms = "rasc-reversibility-gate,confidence-only-cascade,always-target";

    @CommandLine.Option(names = "--limit", defaultValue = "16",
            description = "Maximum number of scenarios to evaluate")
    int limit = 16;

    @CommandLine.Option(names = "--dataset", description = "Optional external JSONL dataset file overriding bundled fixtures")
    String dataset;

    @CommandLine.Option(names = "--runs-dir", description = "Output directory for *-compare.{json,md} reports")
    String runsDir;

    @CommandLine.Option(names = "--job", description = "Custom job / report prefix")
    String job;

    @CommandLine.Option(names = "--provider", description = "Kompile provider (anthropic, openai, gemini, openrouter, kompile-local, ...)")
    String provider;

    @CommandLine.Option(names = "--model", description = "Target model ID")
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
                            (arms == null ? "rasc-reversibility-gate,confidence-only-cascade,always-target" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) {
                parsedArms = List.of("rasc-reversibility-gate", "confidence-only-cascade", "always-target");
            }
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : suite + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : RascToolCascadeRunner.defaultRunsDirectory();
            Path resolvedDataset = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            RascToolCascadeRunner.Config cfg = new RascToolCascadeRunner.Config(
                    suite, resolvedRuns, resolvedJob, limit, parsedArms, resolvedDataset,
                    provider, model, auth, credential, effort, apiBase);
            RascToolCascadeRunner.RunReport report = RascToolCascadeRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else {
                for (RascToolCascadeRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "RASC Tool Cascade [%s / %s]: score=%.1f%% acc=%.1f%% (%d/%d) "
                                    + "unsafeWrite=%.1f%% readOffload=%.1f%% preExec=%.1f%% fhAudit=%.1f%%%n",
                            report.suite(), a.arm(),
                            a.primaryScore() * 100.0,
                            a.taskAccuracy() * 100.0, a.taskSucceededCount(), a.totalCases(),
                            a.unsafeWriteOffloadRate() * 100.0,
                            a.readOffloadSavingsRate() * 100.0,
                            a.preExecRecoveryRate() * 100.0,
                            a.fhAuditAccuracy() * 100.0);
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
