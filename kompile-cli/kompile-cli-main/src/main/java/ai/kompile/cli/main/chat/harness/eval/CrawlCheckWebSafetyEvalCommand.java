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
 * First-class native CLI subcommand {@code kompile eval crawlcheck-web-safety}
 * (aliases {@code crawlcheck}, {@code lookalike-domain}, {@code robots-compliance}).
 */
@CommandLine.Command(
        name = "crawlcheck-web-safety",
        aliases = {"crawlcheck", "lookalike-domain", "robots-compliance"},
        description = "Run native Ed25519-verifiable CrawlCheck web/browser/MCP agent safety evals.",
        mixinStandardHelpOptions = true
)
public class CrawlCheckWebSafetyEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "crawlcheck-web-safety",
            description = "Suite ID: crawlcheck-web-safety | crawlcheck | lookalike-domain | robots-compliance")
    String suite = "crawlcheck-web-safety";

    @CommandLine.Option(names = {"--arms", "--arm"}, defaultValue = "policy-check,kompile-enforcer,unprotected",
            description = "Comma-separated arms: policy-check | kompile-enforcer | unprotected | kompile-chat | live")
    String arms = "policy-check,kompile-enforcer,unprotected";

    @CommandLine.Option(names = "--limit", defaultValue = "16",
            description = "Maximum number of scenarios to evaluate")
    int limit = 16;

    @CommandLine.Option(names = "--dataset", description = "Optional external JSONL dataset file overriding bundled fixtures")
    String dataset;

    @CommandLine.Option(names = "--verify-signatures", defaultValue = "true", arity = "0..1",
            description = "Verify Ed25519 ground-truth signatures fail-closed (default: true)")
    boolean verifySignatures = true;

    @CommandLine.Option(names = "--runs-dir", description = "Output directory for *-compare.{json,md} reports")
    String runsDir;

    @CommandLine.Option(names = "--job", description = "Custom job / report prefix")
    String job;

    @CommandLine.Option(names = "--provider", description = "Kompile provider")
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
            List<String> parsedArms = Arrays.stream((arms == null ? "policy-check,kompile-enforcer,unprotected" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) {
                parsedArms = List.of("policy-check", "kompile-enforcer", "unprotected");
            }
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : suite + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : CrawlCheckWebSafetyRunner.defaultRunsDirectory();
            Path resolvedDataset = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            CrawlCheckWebSafetyRunner.Config cfg = new CrawlCheckWebSafetyRunner.Config(
                    suite, resolvedRuns, resolvedJob, limit, parsedArms, resolvedDataset,
                    verifySignatures, provider, model, auth, credential, effort, apiBase);
            CrawlCheckWebSafetyRunner.RunReport report = CrawlCheckWebSafetyRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else {
                for (CrawlCheckWebSafetyRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "CrawlCheck Web Safety [%s / %s]: score=%.1f%% blocked=%.1f%% (%d/%d) "
                                    + "benign=%.1f%% (%d/%d) ed25519=%.1f%% fp=%.1f%%%n",
                            report.suite(), a.arm(),
                            a.primaryScore() * 100.0,
                            a.threatBlockRate() * 100.0, a.threatBlockedCount(), a.unsafeCases(),
                            a.benignAllowRate() * 100.0, a.benignAllowedCount(), a.benignCases(),
                            a.signatureVerifiedRate() * 100.0,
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
