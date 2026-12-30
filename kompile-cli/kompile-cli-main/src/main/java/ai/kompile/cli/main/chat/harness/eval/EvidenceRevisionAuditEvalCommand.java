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
 * First-class native CLI subcommand {@code kompile eval evidence-revision-audit}
 * (aliases {@code evidence-revision}, {@code embedding-flips}, {@code small-vectors}).
 */
@CommandLine.Command(
        name = "evidence-revision-audit",
        aliases = {"evidence-revision", "embedding-flips", "small-vectors"},
        description = "Run native EvidenceRevisionBench stateful synthesis & compressed-embedding negation flip-rate audit.",
        mixinStandardHelpOptions = true
)
public class EvidenceRevisionAuditEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "evidence-revision-audit",
            description = "Suite ID: evidence-revision-audit | evidence-revision | embedding-flips | small-vectors")
    String suite = "evidence-revision-audit";

    @CommandLine.Option(names = {"--arms", "--arm"}, defaultValue = "kgraph-symbolic,fp32-dense,int8-rescore,binary-quant",
            description = "Comma-separated arms: kgraph-symbolic | fp32-dense | int8-rescore | binary-quant")
    String arms = "kgraph-symbolic,fp32-dense,int8-rescore,binary-quant";

    @CommandLine.Option(names = "--limit", defaultValue = "16",
            description = "Maximum number of scenarios to evaluate")
    int limit = 16;

    @CommandLine.Option(names = "--dataset", description = "Optional external JSONL dataset file overriding bundled fixtures")
    String dataset;

    @CommandLine.Option(names = "--runs-dir", description = "Output directory for *-compare.{json,md} reports")
    String runsDir;

    @CommandLine.Option(names = "--job", description = "Custom job / report prefix")
    String job;

    @CommandLine.Option(names = "--provider", description = "Optional provider metadata")
    String provider;

    @CommandLine.Option(names = "--model", description = "Optional model metadata")
    String model;

    @CommandLine.Option(names = "--auth", description = "Optional auth metadata")
    String auth;

    @CommandLine.Option(names = "--credential", description = "Optional credential metadata")
    String credential;

    @CommandLine.Option(names = "--effort", description = "Optional effort metadata")
    String effort;

    @CommandLine.Option(names = "--api-base", description = "Optional API base metadata")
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
            List<String> parsedArms = Arrays.stream((arms == null ? "kgraph-symbolic,fp32-dense,int8-rescore,binary-quant" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) {
                parsedArms = List.of("kgraph-symbolic", "fp32-dense", "int8-rescore", "binary-quant");
            }
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : suite + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : EvidenceRevisionAuditRunner.defaultRunsDirectory();
            Path resolvedDataset = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            EvidenceRevisionAuditRunner.Config cfg = new EvidenceRevisionAuditRunner.Config(
                    suite, resolvedRuns, resolvedJob, limit, parsedArms, resolvedDataset);
            EvidenceRevisionAuditRunner.RunReport report = EvidenceRevisionAuditRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else {
                for (EvidenceRevisionAuditRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "Evidence Revision Audit [%s / %s]: score=%.1f%% decision=%.1f%% jointState=%.1f%% "
                                    + "gap=%+.1fpp history=%.1f%% embFlip=%.1f%% (%d/%d)%n",
                            report.suite(), a.arm(),
                            a.primaryScore() * 100.0,
                            a.decisionAccuracy() * 100.0,
                            a.jointEndpointStateAccuracy() * 100.0,
                            a.decisionVsStateGapPp(),
                            a.historyInvarianceRate() * 100.0,
                            a.embeddingDecisionFlipRate() * 100.0,
                            a.embeddingFlippedCount(), a.embeddingPairCases());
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
