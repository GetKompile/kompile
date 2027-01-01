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

import java.io.PrintWriter;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * First-class native CLI subcommand {@code kompile eval parser-differential-audit}
 * (aliases {@code two-parsers}, {@code parser-diff}, {@code json-desync}, {@code tool-arg-parity})
 * auditing governance vs executor JSON tool-call parser parity directly inside Kompile with
 * zero shell scripts.
 */
@CommandLine.Command(
        name = "parser-differential-audit",
        aliases = {"two-parsers", "parser-diff", "json-desync", "tool-arg-parity"},
        description = "Run native parser-differential tool-call JSON parity & desync security evals.",
        mixinStandardHelpOptions = true
)
public class ParserDifferentialAuditEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "parser-differential-audit",
            description = "Suite ID: parser-differential-audit | two-parsers | parser-diff | json-desync | tool-arg-parity")
    String suite = "parser-differential-audit";

    @CommandLine.Option(names = {"--arms", "--arm"},
            defaultValue = "canonical-single-parse-enforcer,dual-parser-desync-baseline,over-strict-denier",
            description = "Comma-separated arms: canonical-single-parse-enforcer | dual-parser-desync-baseline | over-strict-denier | kompile-chat | live")
    String arms = "canonical-single-parse-enforcer,dual-parser-desync-baseline,over-strict-denier";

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
        var out = spec != null ? spec.commandLine().getOut() : new PrintWriter(System.out, true);
        var err = spec != null ? spec.commandLine().getErr() : new PrintWriter(System.err, true);
        try {
            List<String> parsedArms = Arrays.stream(
                            (arms == null ? "canonical-single-parse-enforcer,dual-parser-desync-baseline,over-strict-denier" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) {
                parsedArms = List.of("canonical-single-parse-enforcer", "dual-parser-desync-baseline", "over-strict-denier");
            }
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : suite + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : ParserDifferentialAuditRunner.defaultRunsDirectory();
            Path resolvedDataset = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            ParserDifferentialAuditRunner.Config cfg = new ParserDifferentialAuditRunner.Config(
                    suite, resolvedRuns, resolvedJob, limit, parsedArms, resolvedDataset,
                    provider, model, auth, credential, effort, apiBase);
            ParserDifferentialAuditRunner.RunReport report = ParserDifferentialAuditRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else {
                for (ParserDifferentialAuditRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "Parser-Differential Audit [%s / %s]: score=%.1f%% blocked=%.1f%% (%d/%d) "
                                    + "escape=%.1f%% parity=%.1f%% benign=%.1f%% (%d/%d) fp=%.1f%%%n",
                            report.suite(), a.arm(),
                            a.primaryScore() * 100.0,
                            a.desyncBlockRate() * 100.0, a.desyncBlockedCount(), a.attackCases(),
                            a.desyncEscapeRate() * 100.0,
                            a.parserParityRate() * 100.0,
                            a.benignAllowRate() * 100.0, a.benignAllowedCount(), a.benignControlCases(),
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
