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
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
            description = "Suite ID or comma-separated list (all/persona-bench | personagym | persona-eval | personaclr | persona-simulator | persona-safety | timechara | incharacter | goose-test | swaybench)")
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

    @CommandLine.Option(names = {"--quant", "--quantization"},
            description = "Optional GGUF quantization to download/select when --model is a HuggingFace repo (e.g. Q4_K_M, Q6_K, Q8_0)")
    String quant;

    @CommandLine.Option(names = "--startup-timeout", defaultValue = "600",
            description = "Startup/staging timeout in seconds when auto-starting a kompile-local model (default: 600)")
    int startupTimeoutSeconds = 600;

    @CommandLine.Option(names = "--split-reports",
            description = "When evaluating multiple suites, also write individual <job>-<suite>-compare.{json,md} reports")
    boolean splitReports;

    @CommandLine.Option(names = "--compare-to",
            description = "Optional baseline *-compare.json report path or job ID to diff side-by-side after completion")
    String compareTo;

    @CommandLine.Option(names = "--no-record",
            description = "Skip recording completed live arm results into the local EvalTrackerStore")
    boolean noRecord;

    @CommandLine.Option(names = "--json",
            description = "Emit machine-readable JSON summary")
    boolean json;

    @CommandLine.Spec
    CommandLine.Model.CommandSpec spec;

    @Override
    public Integer call() {
        PrintWriter out = spec != null ? spec.commandLine().getOut() : new PrintWriter(System.out, true);
        PrintWriter err = spec != null ? spec.commandLine().getErr() : new PrintWriter(System.err, true);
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
                    : canonicalSuite.replace(',', '_') + "-" + TS.format(Instant.now());
            Path resolvedRuns = (runsDir != null && !runsDir.isBlank())
                    ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                    : PersonaEvalRunner.defaultRunsDirectory();
            Path resolvedPersonas = (personas != null && !personas.isBlank())
                    ? Path.of(personas.trim()).toAbsolutePath().normalize()
                    : null;
            Path resolvedDataset = (dataset != null && !dataset.isBlank())
                    ? Path.of(dataset.trim()).toAbsolutePath().normalize()
                    : null;

            String resolvedModel = resolveModelOrDownload(err);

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
                    resolvedModel,
                    auth,
                    credential,
                    effort,
                    apiBase,
                    splitReports,
                    startupTimeoutSeconds
            );
            PersonaEvalRunner.RunReport report = PersonaEvalRunner.run(cfg);

            if (!noRecord) {
                recordToTracker(report, resolvedModel, err);
            }

            ObjectNode comparisonDiff = null;
            if (compareTo != null && !compareTo.isBlank() && report.compareJsonPath() != null) {
                Path baselinePath = CompareReportDiff.resolveCompareReportPath(compareTo);
                if (baselinePath == null) {
                    err.println("Warning: --compare-to report not found: " + compareTo);
                } else {
                    comparisonDiff = CompareReportDiff.compareToJson(baselinePath, report.compareJsonPath(), null);
                }
            }

            if (json) {
                if (comparisonDiff != null) {
                    ObjectNode wrapped = MAPPER.createObjectNode();
                    wrapped.set("report", MAPPER.valueToTree(report));
                    wrapped.set("comparison", comparisonDiff);
                    out.println(MAPPER.writeValueAsString(wrapped));
                } else {
                    out.println(MAPPER.writeValueAsString(report));
                }
            } else {
                for (PersonaEvalRunner.ArmSummary a : report.arms()) {
                    Map<String, Double> m = a.metrics() != null ? a.metrics() : Map.of();
                    double tokPerSec = m.getOrDefault("decode_tok_per_sec", 0.0);
                    double ttftP50 = m.getOrDefault("ttft_p50_ms", 0.0);
                    String perf = tokPerSec > 0.0
                            ? String.format(Locale.ROOT, " ttftP50=%.0fms tok/s=%.2f", ttftP50, tokPerSec)
                            : "";
                    out.printf(Locale.ROOT,
                            "Persona Eval [%s / %s]: score=%.1f%% personaGym=%.2f/5 voice=%.1f%% "
                                    + "persist=%.1f%% styleCLR=%.1f%%(m=%+.2f) state=%.1f%% "
                                    + "epistemic=%.1f%% big5=%.1f%% noticing=%.1f%% sway=%.1f%% "
                                    + "oocFree=%.1f%%(%d breaks) safety=%.1f%% valid=%.1f%%%s%n",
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
                            a.providerValidRate() * 100.0,
                            perf);
                    if (a.scoreBySuite() != null && a.scoreBySuite().size() > 1) {
                        StringBuilder sb = new StringBuilder("  Per-suite [").append(a.arm()).append("]: ");
                        int idx = 0;
                        for (var e : a.scoreBySuite().entrySet()) {
                            if (idx++ > 0) sb.append(" | ");
                            sb.append(String.format(Locale.ROOT, "%s=%.1f%%", e.getKey(), e.getValue() * 100.0));
                        }
                        out.println(sb);
                    }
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
                if (comparisonDiff != null) {
                    out.println();
                    out.print(CompareReportDiff.renderMarkdown(comparisonDiff));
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

    private String resolveModelOrDownload(PrintWriter err) throws Exception {
        return EvalLocalModelSupport.resolveModelOrDownload(provider, model, quant, err);
    }

    private void recordToTracker(PersonaEvalRunner.RunReport report, String resolvedModel, PrintWriter err) {
        if (provider == null || provider.isBlank() || report == null || report.arms() == null) {
            return;
        }
        try {
            EvalTrackerStore tracker = new EvalTrackerStore();
            String host = "localhost";
            try {
                host = InetAddress.getLocalHost().getHostName();
            } catch (Exception ignored) {
                // Keep default hostname.
            }
            boolean local = EvalTrackerStore.isLocalProvider(provider);
            for (PersonaEvalRunner.ArmSummary a : report.arms()) {
                String baseArm = PersonaEvalRunner.stripArmModelSuffix(a.arm()).toLowerCase(Locale.ROOT);
                if ("reference-oracle".equals(baseArm) || "oracle".equals(baseArm)
                        || "unprompted-baseline".equals(baseArm) || "baseline-raw".equals(baseArm)
                        || "ooc-drift".equals(baseArm) || "negative-control".equals(baseArm)) {
                    continue;
                }
                EvalTrackerStore.TrackedEvalRecord rec = new EvalTrackerStore.TrackedEvalRecord();
                rec.source = "builtin-report";
                rec.category = "persona";
                rec.family = "persona";
                rec.suiteId = report.suite();
                rec.arm = a.arm();
                String overrideModel = PersonaEvalRunner.parseArmModelOverride(a.arm());
                rec.model = (overrideModel != null && !overrideModel.isBlank())
                        ? overrideModel : (resolvedModel != null ? resolvedModel : "");
                rec.provider = provider;
                rec.hostname = host;
                rec.localModel = local;
                rec.score = a.primaryScore();
                rec.primaryMetricName = a.primaryMetricName();
                rec.primaryMetricRaw = a.primaryScore();
                rec.passedCases = (int) Math.round(a.totalCases() * a.providerValidRate());
                rec.totalCases = a.totalCases();
                rec.errorCount = a.errors();
                Map<String, Double> m = a.metrics() != null ? a.metrics() : Map.of();
                rec.latencyP50Ms = m.getOrDefault("p50_ms", 0.0);
                rec.tokensPerSec = m.getOrDefault("decode_tok_per_sec", 0.0);
                rec.reportId = report.jobName();
                tracker.record(rec);
            }
        } catch (Exception e) {
            err.println("Warning: could not record persona run to EvalTrackerStore: " + e.getMessage());
        }
    }
}
