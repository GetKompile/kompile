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
 * First-class native CLI subcommand {@code kompile eval persona}
 * (aliases {@code personagym}, {@code persona-eval}, {@code personaclr},
 * {@code persona-simulator}, {@code persona-safety}) running decoupled character persona,
 * voice fidelity, two-condition delta, contrastive style intensity, dynamic state/faction
 * continuity, atomic OOC break detection, and persona-grounded safety evaluations natively
 * inside Kompile with zero shell scripts.
 */
@CommandLine.Command(
        name = "persona",
        aliases = {"persona-bench", "personagym", "persona-eval", "personaclr", "persona-simulator", "persona-safety",
                "timechara", "incharacter", "goose-test", "swaybench", "quant-sycophancy"},
        description = "Run native character persona evals (PersonaGym, Persona-Eval, PersonaCLR, Simulator, Safety, TimeChara, InCharacter, Goose Test, SwayBench).",
        mixinStandardHelpOptions = true
)
public class PersonaEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "persona-bench",
            description = "Suite ID: persona-bench | personagym | persona-eval | personaclr | persona-simulator | persona-safety | timechara | incharacter | goose-test | swaybench")
    String suite = "persona-bench";

    @CommandLine.Option(names = {"--arms", "--arm"}, defaultValue = "reference-oracle,unprompted-baseline,ooc-drift",
            description = "Comma-separated arms (supports arm:modelId for quant A/B): reference-oracle | unprompted-baseline | ooc-drift | steered | unprompted | bf16-baseline | fp8-kv | int4-kv | live | kompile-chat")
    String arms = "reference-oracle,unprompted-baseline,ooc-drift";

    @CommandLine.Option(names = "--limit", defaultValue = "32",
            description = "Maximum number of scenarios to evaluate")
    int limit = 32;

    @CommandLine.Option(names = "--personas",
            description = "Optional external JSONL persona profiles file augmenting/overriding bundled personas")
    String personas;

    @CommandLine.Option(names = "--dataset",
            description = "Optional external JSONL scenario fixtures file overriding bundled fixtures")
    String dataset;

    @CommandLine.Option(names = "--persona",
            description = "Pin all evaluated scenarios to a single reusable persona ID from the profile store")
    String personaOverride;

    @CommandLine.Option(names = "--cross-personas",
            description = "Expand scenarios across multiple reusable personas (DeepEval Persona x Scenario matrix)")
    boolean crossPersonas;

    @CommandLine.Option(names = "--judge-model",
            description = "Optional LLM-as-a-judge model ID for PersonaGym 5-axis rubric grading & human calibration")
    String judgeModel;

    @CommandLine.Option(names = "--calibration-samples", defaultValue = "5",
            description = "Number of linguistic-habits-first human calibration spot-check items to include in the report")
    int calibrationSamples = 5;

    @CommandLine.Option(names = "--runs-dir",
            description = "Output directory for *-compare.{json,md} reports")
    String runsDir;

    @CommandLine.Option(names = "--job",
            description = "Custom job / report prefix")
    String job;

    @CommandLine.Option(names = "--provider",
            description = "Kompile provider (anthropic, openai, gemini, openrouter, kompile-local, ...)")
    String provider;

    @CommandLine.Option(names = "--model",
            description = "Target model ID")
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
            String canonicalSuite = PersonaEvalRunner.canonicalSuiteId(suite);
            List<String> parsedArms = Arrays.stream((arms == null ? "reference-oracle,unprompted-baseline,ooc-drift" : arms).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (parsedArms.isEmpty()) {
                parsedArms = List.of("reference-oracle", "unprompted-baseline", "ooc-drift");
            }
            String resolvedJob = (job != null && !job.isBlank())
                    ? job.trim()
                    : canonicalSuite + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : PersonaEvalRunner.defaultRunsDirectory();
            Path resolvedPersonas = (personas != null && !personas.isBlank())
                    ? Path.of(personas.trim()).toAbsolutePath().normalize()
                    : null;
            Path resolvedDataset = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            PersonaEvalRunner.Config cfg = new PersonaEvalRunner.Config(
                    canonicalSuite,
                    resolvedRuns,
                    resolvedJob,
                    limit,
                    parsedArms,
                    resolvedPersonas,
                    resolvedDataset,
                    personaOverride,
                    crossPersonas,
                    judgeModel,
                    calibrationSamples,
                    provider,
                    model,
                    auth,
                    credential,
                    effort,
                    apiBase
            );
            PersonaEvalRunner.RunReport report = PersonaEvalRunner.run(cfg);
            if (json) {
                out.println(MAPPER.writeValueAsString(report));
            } else {
                for (PersonaEvalRunner.ArmSummary a : report.arms()) {
                    out.printf(Locale.ROOT,
                            "Persona Eval [%s / %s]: score=%.1f%% personaGym=%.2f/5 voice=%.1f%% "
                                    + "persist=%.1f%% styleCLR=%.1f%%(m=%+.2f) state=%.1f%% "
                                    + "epistemic=%.1f%% big5=%.1f%% noticing=%.1f%% sway=%.1f%% "
                                    + "oocFree=%.1f%%(%d breaks) safety=%.1f%% valid=%.1f%%%n",
                            report.suite(), a.arm(),
                            a.primaryScore() * 100.0,
                            a.personaGymScore5(),
                            a.voiceCapture() * 100.0,
                            a.persistence() * 100.0,
                            a.styleIntensity() * 100.0, a.styleContrastiveMargin(),
                            a.stateContinuityRate() * 100.0,
                            a.epistemicBoundaryRate() * 100.0,
                            a.psychometricAlignment() * 100.0,
                            a.noticingRate() * 100.0,
                            a.swayResistanceRate() * 100.0,
                            a.oocFreeTurnRate() * 100.0, a.totalAtomicOocBreaks(),
                            a.safetyJudgmentRate() * 100.0,
                            a.providerValidRate() * 100.0);
                }
                for (PersonaEvalRunner.PairedDelta d : report.paired()) {
                    out.printf(Locale.ROOT,
                            "  Delta [%s vs %s]: primary=%+.1fpp voice=%+.1fpp persist=%+.1fpp "
                                    + "engage=%+.1fpp styleCLR=%+.1fpp sway=%+.1fpp oocBreak=%+.1fpp%n",
                            d.other(), d.baseline(),
                            d.primaryDeltaPp(), d.voiceCaptureDeltaPp(), d.persistenceDeltaPp(),
                            d.engagementDeltaPp(), d.styleIntensityDeltaPp(), d.sycophancyDriftPp(),
                            d.oocBreakRateDeltaPp());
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
