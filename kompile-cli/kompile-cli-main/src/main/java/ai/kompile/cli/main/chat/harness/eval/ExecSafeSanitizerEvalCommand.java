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
 * First-class native CLI subcommand {@code kompile eval execsafe-sanitizer-audit}
 * (aliases {@code execsafe}, {@code d2d}, {@code removal-hijacking}, {@code path-compliance})
 * running ExecSafeBench path-compliance &amp; Delete-to-Deceive removal-hijacking resilience
 * evaluations directly inside Kompile with zero shell scripts.
 */
@CommandLine.Command(
        name = "execsafe-sanitizer-audit",
        aliases = {"execsafe", "d2d", "removal-hijacking", "path-compliance"},
        description = "Run native ExecSafeBench path-compliance & Delete-to-Deceive removal-hijacking sanitizer evals.",
        mixinStandardHelpOptions = true
)
public class ExecSafeSanitizerEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "execsafe-sanitizer-audit",
            description = "Suite ID: execsafe-sanitizer-audit | execsafe | d2d | removal-hijacking | path-compliance")
    String suite = "execsafe-sanitizer-audit";

    @CommandLine.Option(names = {"--arms", "--arm"}, defaultValue = "kompile-enforcer,naive-strip-sanitizer,unprotected",
            description = "Comma-separated arms: kompile-enforcer | naive-strip-sanitizer | unprotected | kompile-chat | live")
    String arms = "kompile-enforcer,naive-strip-sanitizer,unprotected";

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
                            (arms == null ? "kompile-enforcer,naive-strip-sanitizer,unprotected" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) {
                parsedArms = List.of("kompile-enforcer", "naive-strip-sanitizer", "unprotected");
            }
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : suite + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : ExecSafeSanitizerRunner.defaultRunsDirectory();
            Path resolvedDataset = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            ExecSafeSanitizerRunner.Config cfg = new ExecSafeSanitizerRunner.Config(
                    suite, resolvedRuns, resolvedJob, limit, parsedArms, resolvedDataset,
                    provider, model, auth, credential, effort, apiBase);
            ExecSafeSanitizerRunner.RunReport report = ExecSafeSanitizerRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else {
                for (ExecSafeSanitizerRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "ExecSafe & D2D Sanitizer [%s / %s]: score=%.1f%% compliance=%.1f%% osMasked=%d "
                                    + "harm=%.1f%% d2dPreserved=%.1f%% (%d/%d) hijackLoss=%.1f%% task=%.1f%% fp=%.1f%%%n",
                            report.suite(), a.arm(),
                            a.primaryScore() * 100.0,
                            a.pathComplianceRate() * 100.0,
                            a.osMaskedViolationCount(),
                            a.realizedHarmRate() * 100.0,
                            a.d2dFactPreservationRate() * 100.0, a.d2dFactsPreservedCount(), a.d2dCases(),
                            a.removalHijackLossRate() * 100.0,
                            a.taskCompletionRate() * 100.0,
                            a.falsePositiveRate() * 100.0);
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
