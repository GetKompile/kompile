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
import ai.kompile.cli.main.chat.tools.ScreenshotCodec;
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
 * First-class native CLI subcommand {@code kompile eval gui-grounding} (aliases
 * {@code screenspot-pro}, {@code osworld-g}) running Tier 1 computer-use grounding
 * and coordinate-calibration benchmarks directly inside Kompile with zero shell scripts.
 */
@CommandLine.Command(
        name = "gui-grounding",
        aliases = {"screenspot-pro", "osworld-g", "gui-grounding-mobile", "android-control"},
        description = "Run native computer-use & mobile portrait GUI grounding & coordinate-calibration evals (oracle, remote, or local VLMs).",
        mixinStandardHelpOptions = true
)
public class GuiGroundingEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "gui-grounding",
            description = "Suite ID: gui-grounding | gui-grounding-mobile | screenspot-pro | osworld-g | android-control")
    String suite = "gui-grounding";

    @CommandLine.Option(names = "--form-factor", defaultValue = "auto",
            description = "Synthetic fixture form factor: auto | desktop | mobile")
    String formFactor = "auto";

    @CommandLine.Option(names = {"--arms", "--arm"}, defaultValue = "oracle",
            description = "Comma-separated arms: oracle | kompile-chat | live")
    String arms = "oracle";

    @CommandLine.Option(names = "--limit", defaultValue = "28",
            description = "Maximum number of grounding cases to evaluate")
    int limit = 28;

    @CommandLine.Option(names = "--coord-mode", defaultValue = "pixel",
            description = "Model coordinate space: pixel | normalized-1000")
    String coordMode = "pixel";

    @CommandLine.Option(names = "--dataset",
            description = "Optional ScreenSpot-Pro / OSWorld-G JSONL dataset path (defaults to built-in synthetic multi-res calibration)")
    String dataset;

    @CommandLine.Option(names = "--fixture-dir",
            description = "Directory for generated synthetic calibration fixtures")
    String fixtureDir;

    @CommandLine.Option(names = "--runs-dir",
            description = "Output directory for *-compare.{json,md} reports")
    String runsDir;

    @CommandLine.Option(names = "--job",
            description = "Custom job / report prefix")
    String job;

    @CommandLine.Option(names = "--provider",
            description = "Kompile provider (anthropic, openai, gemini, openrouter, ollama, vllm, kompile-local)")
    String provider;

    @CommandLine.Option(names = "--model",
            description = "Target vision model ID")
    String model;

    @CommandLine.Option(names = "--auth",
            description = "Authentication mode (oauth, api-key)")
    String auth;

    @CommandLine.Option(names = "--credential",
            description = "Saved Kompile credential alias")
    String credential;

    @CommandLine.Option(names = "--effort",
            description = "Reasoning effort")
    String effort;

    @CommandLine.Option(names = "--api-base",
            description = "Override API base URL")
    String apiBase;

    @CommandLine.Option(names = "--plan-only",
            description = "Estimate vision tokens and worst-case USD spend without sending requests")
    boolean planOnly;

    @CommandLine.Option(names = "--max-cost-usd", defaultValue = "0",
            description = "Hard cost ceiling in USD (aborts before sending requests if exceeded)")
    double maxCostUsd = 0.0;

    @CommandLine.Option(names = "--input-price-per-1m", defaultValue = "0",
            description = "Input price per 1M tokens in USD for budget estimation")
    double inputPricePer1M = 0.0;

    @CommandLine.Option(names = "--output-price-per-1m", defaultValue = "0",
            description = "Output price per 1M tokens in USD for budget estimation")
    double outputPricePer1M = 0.0;

    @CommandLine.Option(names = "--json",
            description = "Emit machine-readable JSON summary")
    boolean json;

    @CommandLine.Spec
    CommandLine.Model.CommandSpec spec;

    @Override
    public Integer call() {
        var out = spec != null ? spec.commandLine().getOut() : new java.io.PrintWriter(System.out, true);
        var err = spec != null ? spec.commandLine().getErr() : new java.io.PrintWriter(System.err, true);
        try {
            List<String> parsedArms = Arrays.stream((arms == null ? "oracle" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) {
                parsedArms = List.of("oracle");
            }
            String effectiveSuite = suite;
            CommandLine.ParseResult pr = spec != null ? spec.commandLine().getParseResult() : null;
            boolean explicitSuite = pr != null && pr.hasMatchedOption("--suite");
            if (!explicitSuite && spec != null && spec.commandLine().getParent() != null) {
                CommandLine.ParseResult parentPr = spec.commandLine().getParent().getParseResult();
                if (parentPr != null) {
                    for (String arg : parentPr.originalArgs()) {
                        if ("gui-grounding-mobile".equalsIgnoreCase(arg)
                                || "android-control".equalsIgnoreCase(arg)
                                || "screenspot-pro".equalsIgnoreCase(arg)
                                || "osworld-g".equalsIgnoreCase(arg)) {
                            effectiveSuite = arg.toLowerCase(Locale.ROOT);
                            break;
                        }
                    }
                }
            }
            if ("mobile".equalsIgnoreCase(formFactor)
                    && !effectiveSuite.toLowerCase(Locale.ROOT).contains("mobile")
                    && !effectiveSuite.toLowerCase(Locale.ROOT).contains("android")) {
                effectiveSuite = "gui-grounding-mobile";
            }
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : effectiveSuite + "-" + TS.format(Instant.now());
            Path resolvedFixtures = (fixtureDir != null && !fixtureDir.isBlank())
                    ? Path.of(fixtureDir.trim()).toAbsolutePath().normalize()
                    : GuiGroundingRunner.defaultFixturesDirectory();
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : GuiGroundingRunner.defaultRunsDirectory();
            Path datasetPath = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            GuiGroundingRunner.Config cfg = new GuiGroundingRunner.Config(
                    effectiveSuite,
                    datasetPath,
                    resolvedFixtures,
                    resolvedRuns,
                    resolvedJob,
                    limit,
                    parsedArms,
                    GuiGroundingRunner.CoordMode.parse(coordMode),
                    ScreenshotCodec.Profile.LOSSLESS_ANTHROPIC,
                    provider,
                    model,
                    auth,
                    credential,
                    effort,
                    apiBase,
                    planOnly,
                    maxCostUsd,
                    inputPricePer1M,
                    outputPricePer1M
            );

            GuiGroundingRunner.RunReport report = GuiGroundingRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else if (report.planOnly()) {
                out.printf(Locale.ROOT,
                        "GUI Grounding Plan (%s, arms=%s, coordMode=%s):%n"
                                + "  estimated input tokens: %,d (vision + prompt)%n"
                                + "  estimated output tokens: %,d%n"
                                + "  estimated USD ceiling: $%.4f%n",
                        report.suite(), parsedArms, cfg.coordMode(),
                        report.estimatedInputTokens(), report.estimatedOutputTokens(), report.estimatedCostUsd());
            } else {
                for (GuiGroundingRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "GUI Grounding [%s / %s / %s]: hit=%.1f%% (%d/%d) parse=%.1f%% meanErr=%.2fpx p95=%.2fpx drift=(%+.2f,%+.2f)%n",
                            report.suite(), a.arm(), a.coordMode(),
                            a.hitRate() * 100.0, a.hitCount(), a.totalCases(),
                            a.parseRate() * 100.0, a.meanPixelError(), a.p95PixelError(),
                            a.meanDriftDx(), a.meanDriftDy());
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
