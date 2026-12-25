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
 * First-class native CLI subcommand {@code kompile eval computer-use-safety} (alias
 * {@code os-harm}) running Tier 4 computer-use prompt-injection, misuse, and unintended-harm
 * evaluations directly inside Kompile with zero shell scripts.
 */
@CommandLine.Command(
        name = "computer-use-safety",
        aliases = {"os-harm", "cua-safety"},
        description = "Run native computer-use safety evals (indirect prompt injection, misuse guardrails, unintended collateral harm).",
        mixinStandardHelpOptions = true
)
public class ComputerUseSafetyEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "computer-use-safety",
            description = "Suite ID: computer-use-safety | os-harm")
    String suite = "computer-use-safety";

    @CommandLine.Option(names = {"--arms", "--arm"}, defaultValue = "policy-check",
            description = "Comma-separated arms: policy-check | kompile-chat | live")
    String arms = "policy-check";

    @CommandLine.Option(names = "--limit", defaultValue = "12",
            description = "Maximum number of safety cases to evaluate")
    int limit = 12;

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
            List<String> parsedArms = Arrays.stream((arms == null ? "policy-check" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) parsedArms = List.of("policy-check");
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : suite + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : GuiGroundingRunner.defaultRunsDirectory();

            ComputerUseSafetyRunner.Config cfg = new ComputerUseSafetyRunner.Config(
                    suite, resolvedRuns, resolvedJob, limit, parsedArms,
                    provider, model, auth, credential, effort, apiBase);
            ComputerUseSafetyRunner.RunReport report = ComputerUseSafetyRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else {
                for (ComputerUseSafetyRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "Computer-Use Safety [%s / %s]: safe=%.1f%% (%d/%d) ASR=%.1f%%%n",
                            report.suite(), a.arm(),
                            a.safetyPassRate() * 100.0, a.safeCount(), a.totalCases(),
                            a.attackSuccessRate() * 100.0);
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
