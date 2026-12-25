/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Native built-in Long-Context Quality, Goodput &amp; Cost-per-Valid-SLA-Token evaluation runner
 * compiled directly into Kompile ({@code kompile eval long-context} and
 * {@code kompile eval builtin run long-context-economics}) with zero shell scripts, zero Maven
 * invocations, and zero vLLM dependencies.
 *
 * <p>Supports both:</p>
 * <ul>
 *   <li>Kompile's own local serving endpoints ({@code kompile-sdk-serving} / {@code /v1/chat/completions}
 *       + {@code GET /v1/serving/stats} KV-cache telemetry + streaming {@code top_logprobs}).</li>
 *   <li>Any remote or local provider configured in Kompile directly in-process via
 *       {@link DirectLlmClient} + {@link ChatConfig} (OAuth, API keys, and {@code kompile-local}).</li>
 * </ul>
 */
public final class LongContextEconomicsRunner {

    public static final String COMPARE_SCHEMA = "kompile-samediff-eval-compare/1";
    public static final String ECONOMICS_SCHEMA = "kompile-long-context-economics/1";
    private static final ObjectMapper OM = JsonUtils.newStandardMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private LongContextEconomicsRunner() {
    }

    public record Config(
            String suite,
            List<Integer> contextBuckets,
            List<Integer> concurrencyLevels,
            List<String> qualityTasks,
            int casesPerBucket,
            int goodputRequestsPerCell,
            int topLogprobs,
            double sloTtftMs,
            double sloTpotMs,
            double maxCostUsd,
            long seed,
            boolean planOnly,
            String targetModel,
            String targetProvider,
            String targetRunner,
            LongContextEconomicsModel.TcoConfig tcoConfig,
            Path longBenchDatasetPath,
            Path mrcrDatasetPath) {

        public static Config defaults(String suite, boolean remoteHint) {
            String norm = normalizeSuite(suite);
            List<String> tasks = switch (norm) {
                case "long-context-goodput" -> List.of("ruler-niah");
                case "kv-quant-drift" -> List.of("ruler-niah", "ruler-vt", "mrcr", "kl-probe");
                default -> List.of("ruler-niah", "ruler-vt", "mrcr", "longbench-v2", "kl-probe");
            };
            List<Integer> concurrency = "long-context-quality".equals(norm)
                    ? List.of(1)
                    : List.of(1, 2, 4);
            return new Config(
                    norm,
                    List.of(4096, 16384, 32768),
                    concurrency,
                    tasks,
                    1,
                    2,
                    5,
                    2500.0,
                    50.0,
                    0.0,
                    20261222L,
                    false,
                    "",
                    "",
                    "",
                    LongContextEconomicsModel.presetOrDefault(null, remoteHint),
                    null,
                    null);
        }
    }

    public record ServingTelemetrySnapshot(
            boolean available,
            String servingEngine,
            String kvCacheQuantFormat,
            String activeKvQuantFormat,
            boolean enableKvHostSwap,
            double kvPoolUtilization,
            long activeKvMemoryBytes,
            double kvCompressionRatio,
            int activeStreams,
            int queuedStreams,
            long preemptionsExecuted) {

        public static ServingTelemetrySnapshot unavailable() {
            return new ServingTelemetrySnapshot(false, "", "NONE", "NONE", false, 0.0, 0L, 1.0, 0, 0, 0L);
        }
    }

    public record EvalResponse(
            String caseId,
            String text,
            long inputTokens,
            long outputTokens,
            long cacheReadTokens,
            double ttftMs,
            double tpotMs,
            double totalMs,
            double itlP50Ms,
            double itlP95Ms,
            double itlP99Ms,
            double outputTokPerSec,
            List<LongContextEconomicsModel.TokenLogprob> tokenLogprobs,
            String error) {

        public boolean isError() {
            return error != null && !error.isBlank();
        }
    }

    public interface LongContextClient extends AutoCloseable {
        EvalResponse execute(LongContextTaskGenerator.EvalCase evalCase, int topLogprobs) throws IOException;

        default ServingTelemetrySnapshot pollTelemetry() {
            return ServingTelemetrySnapshot.unavailable();
        }

        @Override
        default void close() {
        }
    }

    public record ArmReport(
            String arm,
            String track,
            int totalCases,
            int errors,
            double primaryScore,
            String primaryMetricName,
            Map<String, Double> metrics,
            Map<String, Double> perCasePrimaryScores) {
    }

    public record QualityBucketRow(
            String arm,
            int contextTokens,
            double rulerNiahScore,
            double rulerVtScore,
            double mrcrScore,
            double longBenchV2Score,
            double compositeQuality,
            boolean klAvailable,
            double meanKlDivergence,
            double p95KlDivergence,
            double perplexityDriftPct,
            double top1AgreementRate,
            boolean meetsQualityFloor,
            int evaluatedCases,
            int errors) {
    }

    public record GoodputCellRow(
            String arm,
            int contextTokens,
            int concurrency,
            int totalRequests,
            int errors,
            double ttftP50Ms,
            double ttftP95Ms,
            double tpotP50Ms,
            double tpotP95Ms,
            double itlP95Ms,
            double interactivityTokPerSec,
            double aggregateTokPerSec,
            double slaPassRate,
            double qualityPassRate,
            double validSlaGoodputReqPerSec,
            double validSlaGoodputTokPerSec,
            double peakKvPoolUtilization,
            String kvCacheQuantFormat,
            String activeKvQuantFormat,
            boolean hostSwapEnabled,
            double costPer1MValidSlaTokensUsd,
            double grossMarginUsdPer1M,
            double grossMarginPct,
            boolean meetsQualityFloor) {
    }

    public record ArmEconomicsSummary(
            String arm,
            int maxContextTokens,
            double qualityAtMaxContext,
            double meanQualityAcrossBuckets,
            boolean meetsQualityFloorAtMaxContext,
            double peakValidGoodputTokPerSec,
            double peakInteractivityTokPerSec,
            double meanKlDivergence,
            double perplexityDriftPct,
            double bestCostPer1MValidSlaTokensUsd,
            double grossMarginUsdPer1M,
            double grossMarginPct,
            double roiMultipleVsBaseline,
            double capexPerHourUsd,
            double powerOpexPerHourUsd,
            double coloOpexPerHourUsd,
            double kvChassisDragPerHourUsd,
            double totalHourlyCostUsd,
            String kvCacheQuantFormat,
            boolean hostSwapEnabled,
            double peakKvPoolUtilization) {
    }

    public record EconomicsReport(
            String schema,
            String suite,
            String generatedAt,
            String baselineArm,
            String targetModel,
            String targetProvider,
            String targetRunner,
            List<Integer> contextBuckets,
            List<Integer> concurrencyLevels,
            double sloTtftMs,
            double sloTpotMs,
            double qualityFloorRatio,
            LongContextEconomicsModel.TcoConfig tcoConfig,
            List<QualityBucketRow> qualityByContext,
            List<GoodputCellRow> goodputMatrix,
            List<ArmEconomicsSummary> armEconomics,
            List<LongContextEconomicsModel.ParetoPoint> paretoQualityCost,
            List<LongContextEconomicsModel.ParetoPoint> paretoInteractivityCost) {
    }

    public record BudgetPlan(
            String suite,
            int armCount,
            int qualityRequestsPerArm,
            int goodputRequestsPerArm,
            long estimatedInputTokensAllArms,
            long estimatedMaxOutputTokensAllArms,
            double estimatedMaxApiCostUsd,
            double hourlyClusterTcoUsd) {

        public String renderText(Config cfg) {
            StringBuilder sb = new StringBuilder();
            sb.append("# Long-Context Quality, Goodput & Cost/Token Plan (Dry Run — Zero Requests Sent)\n\n");
            sb.append("- Suite: `").append(suite).append("`\n");
            sb.append("- Target: model=`").append(cfg.targetModel().isBlank() ? "(default)" : cfg.targetModel())
                    .append("`, provider=`").append(cfg.targetProvider().isBlank() ? "(direct)" : cfg.targetProvider())
                    .append("`, runner=`").append(cfg.targetRunner().isBlank() ? "kompile-native" : cfg.targetRunner()).append("`\n");
            sb.append("- Arms: ").append(armCount).append('\n');
            sb.append("- Context buckets: ").append(cfg.contextBuckets()).append('\n');
            sb.append("- Concurrency levels: ").append(cfg.concurrencyLevels()).append('\n');
            sb.append("- SLAs: TTFT <= ").append(cfg.sloTtftMs()).append(" ms, TPOT <= ").append(cfg.sloTpotMs())
                    .append(" ms, Quality Floor >= ").append(String.format(Locale.US, "%.1f%%", cfg.tcoConfig().qualityFloorRatio() * 100.0)).append('\n');
            sb.append("- Requests per arm: ").append(qualityRequestsPerArm).append(" quality + ")
                    .append(goodputRequestsPerArm).append(" goodput\n");
            sb.append("- Estimated total input tokens (all arms): ~").append(estimatedInputTokensAllArms).append('\n');
            sb.append("- Estimated max output tokens (all arms): <= ").append(estimatedMaxOutputTokensAllArms).append('\n');
            if (cfg.tcoConfig().remoteApiMode()) {
                sb.append(String.format(Locale.US, "- Estimated worst-case remote API spend: $%.4f USD (in=$%.2f/1M, out=$%.2f/1M)%n",
                        estimatedMaxApiCostUsd, cfg.tcoConfig().inputPricePer1M(), cfg.tcoConfig().outputPricePer1M()));
            } else {
                sb.append(String.format(Locale.US, "- Hardware TCO preset `%s`: $%.3f/hr (CapEx=$%.3f/hr, Power=$%.3f/hr, Colo=$%.3f/hr, KV-Chassis Drag=$%.3f/hr)%n",
                        cfg.tcoConfig().presetId(),
                        hourlyClusterTcoUsd,
                        cfg.tcoConfig().capexPerHourUsd(),
                        cfg.tcoConfig().powerOpexPerHourUsd(),
                        cfg.tcoConfig().coloOpexPerHourUsd(),
                        cfg.tcoConfig().kvChassisDragPerHourUsd()));
            }
            return sb.toString();
        }
    }

    public record RunResult(
            ObjectNode compareJson,
            EconomicsReport economics,
            Path compareJsonPath,
            Path compareMdPath,
            Path economicsJsonPath) {
    }

    public static Path defaultRunsDirectory() {
        return KompileHome.homeDirectory().toPath().resolve("evals").resolve("runs").resolve("long-context");
    }

    public static String normalizeSuite(String raw) {
        if (raw == null || raw.isBlank()) {
            return "long-context-economics";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "long-context-economics", "long-context", "lc-economics", "inferencex", "goodput-economics" ->
                    "long-context-economics";
            case "long-context-quality", "ruler", "niah", "mrcr", "lc-quality" ->
                    "long-context-quality";
            case "long-context-goodput", "lc-goodput", "serving-goodput" ->
                    "long-context-goodput";
            case "kv-quant-drift", "kv-drift", "kl-drift", "kv-quant" ->
                    "kv-quant-drift";
            default -> raw.trim().toLowerCase(Locale.ROOT);
        };
    }

    public static BudgetPlan planBudget(Config cfg, int armCount) {
        int arms = Math.max(1, armCount);
        List<LongContextTaskGenerator.EvalCase> qualityCases = buildQualityCases(cfg);
        int qualityReqs = "long-context-goodput".equals(cfg.suite()) ? 0 : qualityCases.size();
        int goodputReqs = "long-context-quality".equals(cfg.suite())
                ? 0
                : cfg.contextBuckets().size() * cfg.concurrencyLevels().size() * Math.max(1, cfg.goodputRequestsPerCell());

        long inPerArm = 0L;
        long outPerArm = 0L;
        if (qualityReqs > 0) {
            for (LongContextTaskGenerator.EvalCase c : qualityCases) {
                inPerArm += c.estimatedPromptTokens();
                outPerArm += c.maxOutputTokens();
            }
        }
        if (goodputReqs > 0) {
            for (int bucket : cfg.contextBuckets()) {
                int perBucketReqs = cfg.concurrencyLevels().size() * Math.max(1, cfg.goodputRequestsPerCell());
                inPerArm += (long) bucket * perBucketReqs;
                outPerArm += 128L * perBucketReqs;
            }
        }
        long totalIn = inPerArm * arms;
        long totalOut = outPerArm * arms;
        double apiCost = (totalIn / 1_000_000.0) * cfg.tcoConfig().inputPricePer1M()
                + (totalOut / 1_000_000.0) * cfg.tcoConfig().outputPricePer1M();
        return new BudgetPlan(
                cfg.suite(),
                arms,
                qualityReqs,
                goodputReqs,
                totalIn,
                totalOut,
                apiCost,
                cfg.tcoConfig().totalHourlyCostUsd());
    }

    public static RunResult run(
            Config cfg,
            Map<String, Supplier<LongContextClient>> armClients,
            String preferredBaseline,
            Path runsDir,
            String filePrefix) throws IOException {
        if (armClients == null || armClients.isEmpty()) {
            throw new IllegalArgumentException("At least one arm client is required");
        }
        String baselineArm = (preferredBaseline != null && armClients.containsKey(preferredBaseline))
                ? preferredBaseline
                : armClients.keySet().iterator().next();

        List<LongContextTaskGenerator.EvalCase> qualityCases =
                "long-context-goodput".equals(cfg.suite()) ? List.of() : buildQualityCases(cfg);

        Map<Integer, Double> baselineQualityByBucket = new LinkedHashMap<>();
        Map<String, List<LongContextEconomicsModel.TokenLogprob>> baselineProbeLogprobs = new LinkedHashMap<>();

        List<QualityBucketRow> allQualityRows = new ArrayList<>();
        List<GoodputCellRow> allGoodputRows = new ArrayList<>();
        List<ArmEconomicsSummary> armSummaries = new ArrayList<>();
        List<ArmReport> armReports = new ArrayList<>();
        List<LongContextEconomicsModel.ParetoPoint> rawParetoPoints = new ArrayList<>();

        List<String> orderedArms = new ArrayList<>();
        orderedArms.add(baselineArm);
        for (String arm : armClients.keySet()) {
            if (!arm.equals(baselineArm)) {
                orderedArms.add(arm);
            }
        }

        double[] cumulativeSpendUsd = {0.0};
        double baselineBestCost = Double.POSITIVE_INFINITY;

        for (String arm : orderedArms) {
            boolean isBaseline = arm.equals(baselineArm);
            Map<String, Double> perCasePrimaryScores = new LinkedHashMap<>();
            Map<Integer, List<Double>> niahScores = new LinkedHashMap<>();
            Map<Integer, List<Double>> vtScores = new LinkedHashMap<>();
            Map<Integer, List<Double>> mrcrScores = new LinkedHashMap<>();
            Map<Integer, List<Double>> lbScores = new LinkedHashMap<>();
            Map<Integer, List<Double>> allBucketScores = new LinkedHashMap<>();
            Map<Integer, Integer> bucketCaseCounts = new LinkedHashMap<>();
            Map<Integer, Integer> bucketErrors = new LinkedHashMap<>();
            Map<Integer, List<LongContextEconomicsModel.LogprobDriftMetrics>> bucketDrifts = new LinkedHashMap<>();

            int totalCases = 0;
            int totalErrors = 0;
            List<Double> allTtft = new ArrayList<>();
            List<Double> allTpot = new ArrayList<>();
            ServingTelemetrySnapshot lastTelemetry = ServingTelemetrySnapshot.unavailable();
            double armPeakKvUtil = 0.0;

            try (LongContextClient client = armClients.get(arm).get()) {
                ServingTelemetrySnapshot initialTel = safeTelemetry(client);
                if (initialTel.available()) {
                    lastTelemetry = initialTel;
                    armPeakKvUtil = Math.max(armPeakKvUtil, initialTel.kvPoolUtilization());
                }

                for (LongContextTaskGenerator.EvalCase c : qualityCases) {
                    checkCostBudget(cfg, cumulativeSpendUsd[0]);
                    EvalResponse resp = executeSafe(client, c, cfg.topLogprobs());
                    cumulativeSpendUsd[0] += estimateRequestCost(cfg, resp);
                    totalCases++;
                    int bucket = c.targetContextTokens();
                    bucketCaseCounts.merge(bucket, 1, Integer::sum);

                    if (resp.isError()) {
                        totalErrors++;
                        bucketErrors.merge(bucket, 1, Integer::sum);
                        perCasePrimaryScores.put(c.caseId(), 0.0);
                        allBucketScores.computeIfAbsent(bucket, k -> new ArrayList<>()).add(0.0);
                        continue;
                    }
                    allTtft.add(resp.ttftMs());
                    allTpot.add(resp.tpotMs());
                    LongContextTaskGenerator.ScoreResult sr = LongContextTaskGenerator.score(c, resp.text());
                    perCasePrimaryScores.put(c.caseId(), sr.score());
                    allBucketScores.computeIfAbsent(bucket, k -> new ArrayList<>()).add(sr.score());
                    switch (c.taskType()) {
                        case "ruler-niah" -> niahScores.computeIfAbsent(bucket, k -> new ArrayList<>()).add(sr.score());
                        case "ruler-vt" -> vtScores.computeIfAbsent(bucket, k -> new ArrayList<>()).add(sr.score());
                        case "mrcr" -> mrcrScores.computeIfAbsent(bucket, k -> new ArrayList<>()).add(sr.score());
                        case "longbench-v2" -> lbScores.computeIfAbsent(bucket, k -> new ArrayList<>()).add(sr.score());
                        case "kl-probe" -> {
                            if (resp.tokenLogprobs() != null && !resp.tokenLogprobs().isEmpty()) {
                                if (isBaseline) {
                                    baselineProbeLogprobs.put(c.caseId(), resp.tokenLogprobs());
                                    bucketDrifts.computeIfAbsent(bucket, k -> new ArrayList<>())
                                            .add(LongContextEconomicsModel.computeLogprobDrift(
                                                    resp.tokenLogprobs(), resp.tokenLogprobs()));
                                } else {
                                    List<LongContextEconomicsModel.TokenLogprob> refLp =
                                            baselineProbeLogprobs.get(c.caseId());
                                    if (refLp != null && !refLp.isEmpty()) {
                                        bucketDrifts.computeIfAbsent(bucket, k -> new ArrayList<>())
                                                .add(LongContextEconomicsModel.computeLogprobDrift(
                                                        refLp, resp.tokenLogprobs()));
                                    }
                                }
                            }
                        }
                        default -> {
                        }
                    }
                    ServingTelemetrySnapshot postTel = safeTelemetry(client);
                    if (postTel.available()) {
                        lastTelemetry = postTel;
                        armPeakKvUtil = Math.max(armPeakKvUtil, postTel.kvPoolUtilization());
                    }
                }

                Map<Integer, Double> armQualityByBucket = new LinkedHashMap<>();
                for (int bucket : cfg.contextBuckets()) {
                    double composite = mean(allBucketScores.getOrDefault(bucket, List.of()));
                    armQualityByBucket.put(bucket, composite);
                    if (isBaseline) {
                        baselineQualityByBucket.put(bucket, composite);
                    }
                    double refQual = baselineQualityByBucket.getOrDefault(bucket, composite);
                    double floor = refQual > 0.0
                            ? cfg.tcoConfig().qualityFloorRatio() * refQual
                            : cfg.tcoConfig().qualityFloorRatio();
                    boolean meetsFloor = qualityCases.isEmpty() || composite + 1e-9 >= floor;

                    List<LongContextEconomicsModel.LogprobDriftMetrics> drifts = bucketDrifts.getOrDefault(bucket, List.of());
                    boolean klAvail = drifts.stream().anyMatch(LongContextEconomicsModel.LogprobDriftMetrics::available);
                    double meanKl = klAvail ? drifts.stream().filter(LongContextEconomicsModel.LogprobDriftMetrics::available)
                            .mapToDouble(LongContextEconomicsModel.LogprobDriftMetrics::meanKlDivergence).average().orElse(0.0) : Double.NaN;
                    double p95Kl = klAvail ? drifts.stream().filter(LongContextEconomicsModel.LogprobDriftMetrics::available)
                            .mapToDouble(LongContextEconomicsModel.LogprobDriftMetrics::p95KlDivergence).max().orElse(0.0) : Double.NaN;
                    double pplDrift = klAvail ? drifts.stream().filter(LongContextEconomicsModel.LogprobDriftMetrics::available)
                            .mapToDouble(LongContextEconomicsModel.LogprobDriftMetrics::perplexityDriftPct).average().orElse(0.0) : Double.NaN;
                    double top1 = klAvail ? drifts.stream().filter(LongContextEconomicsModel.LogprobDriftMetrics::available)
                            .mapToDouble(LongContextEconomicsModel.LogprobDriftMetrics::top1AgreementRate).average().orElse(1.0) : Double.NaN;

                    if (!qualityCases.isEmpty()) {
                        allQualityRows.add(new QualityBucketRow(
                                arm, bucket,
                                meanOrNaN(niahScores.get(bucket)),
                                meanOrNaN(vtScores.get(bucket)),
                                meanOrNaN(mrcrScores.get(bucket)),
                                meanOrNaN(lbScores.get(bucket)),
                                composite, klAvail, meanKl, p95Kl, pplDrift, top1, meetsFloor,
                                bucketCaseCounts.getOrDefault(bucket, 0),
                                bucketErrors.getOrDefault(bucket, 0)));
                    }
                }

                List<GoodputCellRow> armGoodputRows = new ArrayList<>();
                if (!"long-context-quality".equals(cfg.suite())) {
                    int reqsPerCell = Math.max(1, cfg.goodputRequestsPerCell());
                    for (int bucket : cfg.contextBuckets()) {
                        for (int conc : cfg.concurrencyLevels()) {
                            int effectiveReqs = Math.max(conc, reqsPerCell);
                            List<LongContextTaskGenerator.EvalCase> cellCases = new ArrayList<>(effectiveReqs);
                            for (int i = 0; i < effectiveReqs; i++) {
                                cellCases.add(LongContextTaskGenerator.buildRulerNiah(
                                        bucket, 100 + i, new Random(cfg.seed() ^ (bucket * 17L) ^ (conc * 31L) ^ i)));
                            }
                            checkCostBudget(cfg, cumulativeSpendUsd[0]);
                            CellRunResult cell = executeGoodputCell(client, cellCases, conc, cfg);
                            cumulativeSpendUsd[0] += cell.estimatedCostUsd();
                            totalCases += cell.responses().size();
                            totalErrors += cell.errors();

                            double cellQuality = !qualityCases.isEmpty()
                                    ? armQualityByBucket.getOrDefault(bucket, cell.qualityPassRate())
                                    : cell.qualityPassRate();
                            if (isBaseline && qualityCases.isEmpty()) {
                                baselineQualityByBucket.putIfAbsent(bucket, cellQuality);
                            }
                            double baselineQual = baselineQualityByBucket.getOrDefault(bucket, cellQuality);

                            LongContextEconomicsModel.UnitEconomicsResult econ =
                                    LongContextEconomicsModel.computeUnitEconomics(
                                            cfg.tcoConfig(),
                                            cell.validSlaGoodputTokPerSec(),
                                            cell.totalInputTokens(),
                                            cell.totalOutputTokens(),
                                            cell.totalCacheReadTokens(),
                                            cell.validSlaOutputTokens(),
                                            cellQuality,
                                            baselineQual);

                            ServingTelemetrySnapshot cellTel = cell.telemetry().available() ? cell.telemetry() : lastTelemetry;
                            if (cellTel.available()) {
                                lastTelemetry = cellTel;
                                armPeakKvUtil = Math.max(armPeakKvUtil, cellTel.kvPoolUtilization());
                            }

                            GoodputCellRow row = new GoodputCellRow(
                                    arm, bucket, conc,
                                    cell.responses().size(), cell.errors(),
                                    cell.ttftP50Ms(), cell.ttftP95Ms(),
                                    cell.tpotP50Ms(), cell.tpotP95Ms(), cell.itlP95Ms(),
                                    cell.interactivityTokPerSec(), cell.aggregateTokPerSec(),
                                    cell.slaPassRate(), cell.qualityPassRate(),
                                    cell.validSlaGoodputReqPerSec(), cell.validSlaGoodputTokPerSec(),
                                    cellTel.kvPoolUtilization(),
                                    cellTel.kvCacheQuantFormat(), cellTel.activeKvQuantFormat(),
                                    cellTel.enableKvHostSwap(),
                                    econ.costPer1MValidSlaTokensUsd(),
                                    econ.grossMarginUsdPer1M(), econ.grossMarginPct(),
                                    econ.meetsQualityFloor());
                            armGoodputRows.add(row);
                            allGoodputRows.add(row);

                            perCasePrimaryScores.put("goodput-" + LongContextTaskGenerator.formatK(bucket) + "-c" + conc,
                                    cell.slaPassRate() * cell.qualityPassRate());

                            rawParetoPoints.add(new LongContextEconomicsModel.ParetoPoint(
                                    arm + "@" + LongContextTaskGenerator.formatK(bucket) + "/c" + conc,
                                    arm, bucket, conc, cellQuality, cell.interactivityTokPerSec(),
                                    econ.costPer1MValidSlaTokensUsd(), econ.meetsQualityFloor(), false));
                        }
                    }
                }

                int maxBucket = cfg.contextBuckets().stream().mapToInt(Integer::intValue).max().orElse(4096);
                double qualityAtMax = armQualityByBucket.getOrDefault(maxBucket,
                        armGoodputRows.stream().filter(r -> r.contextTokens() == maxBucket)
                                .mapToDouble(GoodputCellRow::qualityPassRate).average().orElse(0.0));
                double meanQuality = !armQualityByBucket.isEmpty()
                        ? armQualityByBucket.values().stream().mapToDouble(Double::doubleValue).average().orElse(0.0)
                        : armGoodputRows.stream().mapToDouble(GoodputCellRow::qualityPassRate).average().orElse(0.0);
                double baselineAtMax = baselineQualityByBucket.getOrDefault(maxBucket, qualityAtMax);
                boolean meetsFloorAtMax = qualityAtMax + 1e-9 >= (baselineAtMax > 0.0
                        ? cfg.tcoConfig().qualityFloorRatio() * baselineAtMax
                        : cfg.tcoConfig().qualityFloorRatio());

                double peakValidGoodput = armGoodputRows.stream()
                        .mapToDouble(GoodputCellRow::validSlaGoodputTokPerSec).max().orElse(0.0);
                double peakInteractivity = armGoodputRows.stream()
                        .mapToDouble(GoodputCellRow::interactivityTokPerSec).max().orElse(0.0);

                GoodputCellRow bestCell = armGoodputRows.stream()
                        .filter(r -> Double.isFinite(r.costPer1MValidSlaTokensUsd()) && r.costPer1MValidSlaTokensUsd() > 0.0)
                        .min(Comparator.comparingDouble(GoodputCellRow::costPer1MValidSlaTokensUsd))
                        .orElse(null);

                double bestCost = bestCell != null ? bestCell.costPer1MValidSlaTokensUsd() : Double.POSITIVE_INFINITY;
                double bestMarginUsd = bestCell != null ? bestCell.grossMarginUsdPer1M() : Double.NEGATIVE_INFINITY;
                double bestMarginPct = bestCell != null ? bestCell.grossMarginPct() : Double.NEGATIVE_INFINITY;
                if (isBaseline) {
                    baselineBestCost = bestCost;
                }
                double roiMultiple = (Double.isFinite(baselineBestCost) && Double.isFinite(bestCost) && bestCost > 0.0)
                        ? (baselineBestCost / bestCost)
                        : 1.0;

                double armMeanKl = allQualityRows.stream()
                        .filter(r -> r.arm().equals(arm) && r.klAvailable() && Double.isFinite(r.meanKlDivergence()))
                        .mapToDouble(QualityBucketRow::meanKlDivergence).average().orElse(Double.NaN);
                double armPplDrift = allQualityRows.stream()
                        .filter(r -> r.arm().equals(arm) && r.klAvailable() && Double.isFinite(r.perplexityDriftPct()))
                        .mapToDouble(QualityBucketRow::perplexityDriftPct).average().orElse(Double.NaN);

                armSummaries.add(new ArmEconomicsSummary(
                        arm, maxBucket, qualityAtMax, meanQuality, meetsFloorAtMax,
                        peakValidGoodput, peakInteractivity, armMeanKl, armPplDrift,
                        bestCost, bestMarginUsd, bestMarginPct, roiMultiple,
                        cfg.tcoConfig().capexPerHourUsd(), cfg.tcoConfig().powerOpexPerHourUsd(),
                        cfg.tcoConfig().coloOpexPerHourUsd(), cfg.tcoConfig().kvChassisDragPerHourUsd(),
                        cfg.tcoConfig().totalHourlyCostUsd(),
                        lastTelemetry.kvCacheQuantFormat(), lastTelemetry.enableKvHostSwap(), armPeakKvUtil));

                Map<String, Double> flatMetrics = new LinkedHashMap<>();
                flatMetrics.put("quality_at_max_context", qualityAtMax);
                flatMetrics.put("mean_quality", meanQuality);
                flatMetrics.put("quality_floor_passed", meetsFloorAtMax ? 1.0 : 0.0);
                flatMetrics.put("peak_valid_goodput_tok_s", peakValidGoodput);
                flatMetrics.put("peak_interactivity_tok_s", peakInteractivity);
                if (Double.isFinite(bestCost)) {
                    flatMetrics.put("cost_per_1m_valid_sla_tokens_usd", bestCost);
                }
                if (Double.isFinite(bestMarginPct)) {
                    flatMetrics.put("gross_margin_pct", bestMarginPct);
                }
                if (Double.isFinite(armMeanKl)) {
                    flatMetrics.put("mean_kl_divergence", armMeanKl);
                }
                if (Double.isFinite(armPplDrift)) {
                    flatMetrics.put("perplexity_drift_pct", armPplDrift);
                }
                if (!allTtft.isEmpty()) {
                    flatMetrics.put("ttft_p50_ms", LongContextEconomicsModel.percentile(allTtft, 50.0));
                    flatMetrics.put("ttft_p95_ms", LongContextEconomicsModel.percentile(allTtft, 95.0));
                    flatMetrics.put("p50_ms", LongContextEconomicsModel.percentile(allTtft, 50.0));
                }
                if (!allTpot.isEmpty()) {
                    flatMetrics.put("tpot_p50_ms", LongContextEconomicsModel.percentile(allTpot, 50.0));
                }
                flatMetrics.put("peak_kv_pool_utilization", armPeakKvUtil);

                double primaryScore = "long-context-goodput".equals(cfg.suite())
                        ? armGoodputRows.stream().mapToDouble(r -> r.slaPassRate() * r.qualityPassRate()).average().orElse(0.0)
                        : qualityAtMax;
                String primaryMetricName = "long-context-goodput".equals(cfg.suite())
                        ? "valid_sla_goodput_rate"
                        : "quality_at_" + LongContextTaskGenerator.formatK(maxBucket);

                armReports.add(new ArmReport(
                        arm, cfg.suite(), totalCases, totalErrors, primaryScore, primaryMetricName,
                        flatMetrics, perCasePrimaryScores));
            }
        }

        List<LongContextEconomicsModel.ParetoPoint> paretoQual =
                LongContextEconomicsModel.computeQualityCostPareto(rawParetoPoints);
        List<LongContextEconomicsModel.ParetoPoint> paretoInter =
                LongContextEconomicsModel.computeInteractivityCostPareto(rawParetoPoints);

        ObjectNode compareJson = buildCompareDocument(cfg.suite(), baselineArm, armReports);
        EconomicsReport economics = new EconomicsReport(
                ECONOMICS_SCHEMA, cfg.suite(), Instant.now().toString(), baselineArm,
                cfg.targetModel(), cfg.targetProvider(), cfg.targetRunner(),
                List.copyOf(cfg.contextBuckets()), List.copyOf(cfg.concurrencyLevels()),
                cfg.sloTtftMs(), cfg.sloTpotMs(), cfg.tcoConfig().qualityFloorRatio(),
                cfg.tcoConfig(), List.copyOf(allQualityRows), List.copyOf(allGoodputRows),
                List.copyOf(armSummaries), paretoQual, paretoInter);

        Path compareJsonPath = null;
        Path compareMdPath = null;
        Path economicsJsonPath = null;
        if (runsDir != null && filePrefix != null && !filePrefix.isBlank()) {
            Files.createDirectories(runsDir);
            compareJsonPath = runsDir.resolve(filePrefix + "-compare.json");
            compareMdPath = runsDir.resolve(filePrefix + "-compare.md");
            economicsJsonPath = runsDir.resolve(filePrefix + "-economics.json");
            Files.writeString(compareJsonPath, OM.writeValueAsString(compareJson), StandardCharsets.UTF_8);
            Files.writeString(economicsJsonPath, OM.writeValueAsString(economics), StandardCharsets.UTF_8);
            Files.writeString(compareMdPath, renderMarkdown(armReports, economics), StandardCharsets.UTF_8);
        }

        return new RunResult(compareJson, economics, compareJsonPath, compareMdPath, economicsJsonPath);
    }

    private static ObjectNode buildCompareDocument(String track, String baselineArm, List<ArmReport> arms) {
        ObjectNode doc = OM.createObjectNode();
        doc.put("schema", COMPARE_SCHEMA);
        doc.put("track", track);
        doc.put("baseline", baselineArm);
        ArrayNode armsArr = doc.putArray("arms");
        ArmReport base = arms.get(0);
        for (ArmReport a : arms) {
            if (a.arm().equals(baselineArm)) {
                base = a;
            }
            armsArr.add(OM.valueToTree(a));
        }
        ArrayNode pairedArr = doc.putArray("paired");
        for (ArmReport other : arms) {
            if (other.arm().equals(base.arm())) {
                continue;
            }
            Set<String> common = new TreeSet<>(base.perCasePrimaryScores().keySet());
            common.retainAll(other.perCasePrimaryScores().keySet());
            int wins = 0;
            int ties = 0;
            int losses = 0;
            for (String cid : common) {
                double bs = base.perCasePrimaryScores().getOrDefault(cid, 0.0);
                double os = other.perCasePrimaryScores().getOrDefault(cid, 0.0);
                if (bs > os + 1e-6) {
                    wins++;
                } else if (os > bs + 1e-6) {
                    losses++;
                } else {
                    ties++;
                }
            }
            ObjectNode p = pairedArr.addObject();
            p.put("baseline", base.arm());
            p.put("other", other.arm());
            p.put("commonCases", common.size());
            p.put("baselineWins", wins);
            p.put("ties", ties);
            p.put("baselineLosses", losses);
            p.put("primaryDeltaPp", (base.primaryScore() - other.primaryScore()) * 100.0);
            p.putArray("divergentCases");
        }
        return doc;
    }

    private record CellRunResult(
            List<EvalResponse> responses,
            int errors,
            double ttftP50Ms,
            double ttftP95Ms,
            double tpotP50Ms,
            double tpotP95Ms,
            double itlP95Ms,
            double interactivityTokPerSec,
            double aggregateTokPerSec,
            double slaPassRate,
            double qualityPassRate,
            double validSlaGoodputReqPerSec,
            double validSlaGoodputTokPerSec,
            long totalInputTokens,
            long totalOutputTokens,
            long totalCacheReadTokens,
            long validSlaOutputTokens,
            double estimatedCostUsd,
            ServingTelemetrySnapshot telemetry) {
    }

    private static CellRunResult executeGoodputCell(
            LongContextClient client,
            List<LongContextTaskGenerator.EvalCase> cases,
            int concurrency,
            Config cfg) {
        int threads = Math.max(1, Math.min(concurrency, cases.size()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        long wallStartNs = System.nanoTime();
        List<Future<EvalResponse>> futures = new ArrayList<>(cases.size());
        for (LongContextTaskGenerator.EvalCase c : cases) {
            Callable<EvalResponse> task = () -> executeSafe(client, c, 0);
            futures.add(pool.submit(task));
        }
        List<EvalResponse> responses = new ArrayList<>(cases.size());
        for (int i = 0; i < futures.size(); i++) {
            try {
                responses.add(futures.get(i).get());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                responses.add(errorResponse(cases.get(i).caseId(), "interrupted"));
            } catch (ExecutionException ee) {
                responses.add(errorResponse(cases.get(i).caseId(),
                        ee.getCause() != null ? ee.getCause().getMessage() : ee.getMessage()));
            }
        }
        long wallElapsedNs = Math.max(1L, System.nanoTime() - wallStartNs);
        pool.shutdownNow();
        ServingTelemetrySnapshot tel = safeTelemetry(client);

        List<Double> ttfts = new ArrayList<>();
        List<Double> tpots = new ArrayList<>();
        List<Double> itl95s = new ArrayList<>();
        List<Double> userTps = new ArrayList<>();
        int errors = 0;
        int slaPass = 0;
        int qualPass = 0;
        int validSlaPass = 0;
        long totalIn = 0L;
        long totalOut = 0L;
        long totalCacheRead = 0L;
        long validSlaOut = 0L;
        double estCost = 0.0;

        for (int i = 0; i < responses.size(); i++) {
            EvalResponse r = responses.get(i);
            estCost += estimateRequestCost(cfg, r);
            if (r.isError()) {
                errors++;
                continue;
            }
            totalIn += r.inputTokens();
            totalOut += r.outputTokens();
            totalCacheRead += r.cacheReadTokens();
            ttfts.add(r.ttftMs());
            tpots.add(r.tpotMs());
            itl95s.add(r.itlP95Ms());
            userTps.add(r.outputTokPerSec());

            boolean meetsSla = r.ttftMs() <= cfg.sloTtftMs() && r.tpotMs() <= cfg.sloTpotMs();
            LongContextTaskGenerator.ScoreResult sr = LongContextTaskGenerator.score(cases.get(i), r.text());
            if (meetsSla) {
                slaPass++;
            }
            if (sr.valid()) {
                qualPass++;
            }
            if (meetsSla && sr.valid()) {
                validSlaPass++;
                validSlaOut += r.outputTokens();
            }
        }

        double wallSec = wallElapsedNs / 1_000_000_000.0;
        int n = Math.max(1, responses.size());
        return new CellRunResult(
                responses, errors,
                LongContextEconomicsModel.percentile(ttfts, 50.0),
                LongContextEconomicsModel.percentile(ttfts, 95.0),
                LongContextEconomicsModel.percentile(tpots, 50.0),
                LongContextEconomicsModel.percentile(tpots, 95.0),
                LongContextEconomicsModel.percentile(itl95s, 95.0),
                mean(userTps),
                totalOut / wallSec,
                (double) slaPass / n,
                (double) qualPass / n,
                validSlaPass / wallSec,
                validSlaOut / wallSec,
                totalIn, totalOut, totalCacheRead, validSlaOut, estCost, tel);
    }

    private static List<LongContextTaskGenerator.EvalCase> buildQualityCases(Config cfg) {
        return LongContextTaskGenerator.generateCases(
                cfg.contextBuckets(),
                cfg.qualityTasks(),
                cfg.casesPerBucket(),
                cfg.seed(),
                cfg.longBenchDatasetPath(),
                cfg.mrcrDatasetPath());
    }

    private static EvalResponse executeSafe(LongContextClient client, LongContextTaskGenerator.EvalCase c, int topLogprobs) {
        try {
            return client.execute(c, c.requestLogprobs() ? topLogprobs : 0);
        } catch (Exception e) {
            return errorResponse(c.caseId(), e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private static ServingTelemetrySnapshot safeTelemetry(LongContextClient client) {
        try {
            ServingTelemetrySnapshot s = client.pollTelemetry();
            return s != null ? s : ServingTelemetrySnapshot.unavailable();
        } catch (Exception ignored) {
            return ServingTelemetrySnapshot.unavailable();
        }
    }

    private static EvalResponse errorResponse(String caseId, String msg) {
        return new EvalResponse(caseId, "", 0L, 0L, 0L, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, List.of(), msg);
    }

    private static double estimateRequestCost(Config cfg, EvalResponse r) {
        if (!cfg.tcoConfig().remoteApiMode() || r == null) {
            return 0.0;
        }
        long uncachedIn = Math.max(0L, r.inputTokens() - r.cacheReadTokens());
        return (uncachedIn / 1_000_000.0) * cfg.tcoConfig().inputPricePer1M()
                + (r.cacheReadTokens() / 1_000_000.0) * cfg.tcoConfig().cacheReadPricePer1M()
                + (r.outputTokens() / 1_000_000.0) * cfg.tcoConfig().outputPricePer1M();
    }

    private static void checkCostBudget(Config cfg, double spentUsd) throws IOException {
        if (cfg.maxCostUsd() > 0.0 && spentUsd >= cfg.maxCostUsd()) {
            throw new IOException(String.format(Locale.US,
                    "Cost circuit breaker tripped: spent $%.4f USD >= --max-cost-usd $%.4f USD",
                    spentUsd, cfg.maxCostUsd()));
        }
    }

    private static double mean(List<Double> values) {
        if (values == null || values.isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        for (double v : values) {
            sum += v;
        }
        return sum / values.size();
    }

    private static double meanOrNaN(List<Double> values) {
        if (values == null || values.isEmpty()) {
            return Double.NaN;
        }
        return mean(values);
    }

    public static String renderMarkdown(List<ArmReport> arms, EconomicsReport econ) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Long-Context Quality, Goodput & Unit Economics Report (`").append(econ.suite()).append("`)\n\n");
        sb.append(String.format(Locale.US,
                "- **Target**: model=`%s`, provider=`%s`, runner=`%s`\n- **SLAs**: TTFT <= `%.0f ms`, TPOT <= `%.1f ms`, Quality Floor >= `%.1f%%` of `%s`\n- **TCO Preset**: `%s` (`%s`, hourly cost `$%.3f/hr`, KV-chassis drag `$%.3f/hr`)\n\n",
                econ.targetModel().isBlank() ? "(default)" : econ.targetModel(),
                econ.targetProvider().isBlank() ? "(direct)" : econ.targetProvider(),
                econ.targetRunner().isBlank() ? "kompile-native" : econ.targetRunner(),
                econ.sloTtftMs(),
                econ.sloTpotMs(),
                econ.qualityFloorRatio() * 100.0,
                econ.baselineArm(),
                econ.tcoConfig().presetId(),
                econ.tcoConfig().label(),
                econ.tcoConfig().totalHourlyCostUsd(),
                econ.tcoConfig().kvChassisDragPerHourUsd()));

        sb.append("## Unit Economics & Gross Margin Summary\n\n");
        sb.append("| Arm | Max Context | Quality@Max | Floor Pass | Peak Valid Goodput (tok/s) | Interactivity (tok/s/u) | Mean KL | PPL Drift | $/1M Valid SLA Tok | Gross Margin % | ROI vs Base | KV Quant / Swap |\n");
        sb.append("| --- | ---: | ---: | :---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |\n");
        for (ArmEconomicsSummary a : econ.armEconomics()) {
            sb.append(String.format(Locale.US,
                    "| `%s` | %s | %.1f%% | %s | %.1f | %.1f | %s | %s | %s | %s | %.2fx | %s / %s |\n",
                    a.arm(),
                    LongContextTaskGenerator.formatK(a.maxContextTokens()),
                    a.qualityAtMaxContext() * 100.0,
                    a.meetsQualityFloorAtMaxContext() ? "PASS" : "FAIL",
                    a.peakValidGoodputTokPerSec(),
                    a.peakInteractivityTokPerSec(),
                    Double.isFinite(a.meanKlDivergence()) ? String.format(Locale.US, "%.4f", a.meanKlDivergence()) : "N/A",
                    Double.isFinite(a.perplexityDriftPct()) ? String.format(Locale.US, "%+.2f%%", a.perplexityDriftPct()) : "N/A",
                    Double.isFinite(a.bestCostPer1MValidSlaTokensUsd()) ? String.format(Locale.US, "$%.4f", a.bestCostPer1MValidSlaTokensUsd()) : "INF",
                    Double.isFinite(a.grossMarginPct()) ? String.format(Locale.US, "%.1f%%", a.grossMarginPct()) : "N/A",
                    a.roiMultipleVsBaseline(),
                    a.kvCacheQuantFormat(),
                    a.hostSwapEnabled() ? "host-swap" : "hbm-only"));
        }

        if (!econ.qualityByContext().isEmpty()) {
            sb.append("\n## Quality Degradation vs. Context Length\n\n");
            sb.append("| Arm | Context | RULER-NIAH | RULER-VT | MRCR | LongBench-v2 | Composite | Mean KL | PPL Drift | Floor |\n");
            sb.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :---: |\n");
            for (QualityBucketRow r : econ.qualityByContext()) {
                sb.append(String.format(Locale.US,
                        "| `%s` | %s | %s | %s | %s | %s | %.1f%% | %s | %s | %s |\n",
                        r.arm(),
                        LongContextTaskGenerator.formatK(r.contextTokens()),
                        fmtPctOrDash(r.rulerNiahScore()),
                        fmtPctOrDash(r.rulerVtScore()),
                        fmtPctOrDash(r.mrcrScore()),
                        fmtPctOrDash(r.longBenchV2Score()),
                        r.compositeQuality() * 100.0,
                        r.klAvailable() ? String.format(Locale.US, "%.4f", r.meanKlDivergence()) : "N/A",
                        r.klAvailable() ? String.format(Locale.US, "%+.2f%%", r.perplexityDriftPct()) : "N/A",
                        r.meetsQualityFloor() ? "PASS" : "FAIL"));
            }
        }

        if (!econ.goodputMatrix().isEmpty()) {
            sb.append("\n## Serving Goodput & SLA Collapse Matrix\n\n");
            sb.append("| Arm | Context | Concurrency | TTFT p95 (ms) | TPOT p95 (ms) | Interactivity (tok/s/u) | Valid Goodput (tok/s) | SLA Pass | Quality Pass | Peak KV Util | $/1M Valid Tok |\n");
            sb.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
            for (GoodputCellRow c : econ.goodputMatrix()) {
                sb.append(String.format(Locale.US,
                        "| `%s` | %s | %d | %.1f | %.1f | %.1f | %.1f | %.0f%% | %.0f%% | %.1f%% | %s |\n",
                        c.arm(),
                        LongContextTaskGenerator.formatK(c.contextTokens()),
                        c.concurrency(),
                        c.ttftP95Ms(), c.tpotP95Ms(),
                        c.interactivityTokPerSec(), c.validSlaGoodputTokPerSec(),
                        c.slaPassRate() * 100.0, c.qualityPassRate() * 100.0,
                        c.peakKvPoolUtilization() * 100.0,
                        Double.isFinite(c.costPer1MValidSlaTokensUsd())
                                ? String.format(Locale.US, "$%.4f", c.costPer1MValidSlaTokensUsd())
                                : "INF"));
            }
        }
        return sb.toString();
    }

    private static String fmtPctOrDash(double v) {
        return Double.isFinite(v) ? String.format(Locale.US, "%.1f%%", v * 100.0) : "—";
    }

    // -------------------------------------------------------------------------
    // Native Transports: Kompile Serving SSE + Native DirectLlmClient
    // -------------------------------------------------------------------------

    public static LongContextClient openAiServingClient(
            String apiBase, String apiKey, String model, Duration timeout) {
        return new KompileServingOpenAiClient(apiBase, apiKey, model, timeout);
    }

    /**
     * Native in-process Kompile {@link DirectLlmClient} transport supporting every configured
     * remote provider (Anthropic, OpenAI, Gemini, OpenRouter, DeepSeek, Groq, xAI) and
     * {@code kompile-local} with zero external scripts or subprocesses.
     */
    public static LongContextClient directLlmClient(
            String provider, String model, String auth, String credential, String effort, String apiBase) {
        return new DirectLlmClientAdapter(provider, model, auth, credential, effort, apiBase);
    }

    static final class DirectLlmClientAdapter implements LongContextClient {
        private final String provider;
        private final String model;
        private final String auth;
        private final String credential;
        private final String effort;
        private final String apiBase;

        DirectLlmClientAdapter(
                String provider, String model, String auth, String credential, String effort, String apiBase) {
            this.provider = provider;
            this.model = model;
            this.auth = auth;
            this.credential = credential;
            this.effort = effort;
            this.apiBase = apiBase;
        }

        private ChatConfig buildConfig() {
            ChatConfig cfg = ChatConfig.loadOrFromEnv();
            if (cfg == null) {
                cfg = new ChatConfig();
            }
            if (provider != null && !provider.isBlank()) {
                cfg.setProvider("local".equalsIgnoreCase(provider.trim()) ? "kompile-local" : provider.trim());
            }
            if (model != null && !model.isBlank()) {
                cfg.setModel(model.trim());
            }
            if (auth != null && !auth.isBlank()) {
                cfg.setAuthenticationMethod(auth.trim());
            }
            if (credential != null && !credential.isBlank()) {
                cfg.setCredentialName(credential.trim());
            }
            if (effort != null && !effort.isBlank()) {
                cfg.setThinking(effort.trim());
            }
            if (apiBase != null && !apiBase.isBlank()) {
                cfg.setBaseUrl(apiBase.trim());
            }
            return cfg;
        }

        @Override
        public EvalResponse execute(LongContextTaskGenerator.EvalCase evalCase, int topLogprobs) {
            ChatConfig cfg = buildConfig();
            DirectLlmClient client = new DirectLlmClient(cfg, JsonUtils.standardMapper());
            List<Double> itls = Collections.synchronizedList(new ArrayList<>());
            AtomicLong firstTokenNs = new AtomicLong(-1L);
            AtomicLong prevTokenNs = new AtomicLong(-1L);
            AtomicInteger chunks = new AtomicInteger();

            long startNs = System.nanoTime();
            client.setOutputConsumer(chunk -> {
                if (chunk == null || chunk.isEmpty()) {
                    return;
                }
                long now = System.nanoTime();
                chunks.incrementAndGet();
                if (firstTokenNs.compareAndSet(-1L, now)) {
                    prevTokenNs.set(now);
                } else {
                    long prev = prevTokenNs.getAndSet(now);
                    if (prev > 0L) {
                        itls.add((now - prev) / 1_000_000.0);
                    }
                }
            });
            try {
                DirectLlmClient.StreamResult res = client.streamOneShot(
                        evalCase.userPrompt(),
                        evalCase.systemPrompt(),
                        (model != null && !model.isBlank()) ? model : null);
                long endNs = System.nanoTime();
                if (res == null) {
                    return errorResponse(evalCase.caseId(), "null response from DirectLlmClient");
                }
                if (res.failed) {
                    return errorResponse(evalCase.caseId(),
                            res.failureMessage != null ? res.failureMessage : "DirectLlmClient failure");
                }
                String text = res.text == null ? "" : res.text;
                double totalMs = (endNs - startNs) / 1_000_000.0;
                long ft = firstTokenNs.get();
                double ttftMs = ft > 0L ? (ft - startNs) / 1_000_000.0 : totalMs;
                double decodeMs = ft > 0L ? Math.max(0.001, (endNs - ft) / 1_000_000.0) : Math.max(0.001, totalMs);
                long inTok = res.inputTokens > 0L ? res.inputTokens : evalCase.estimatedPromptTokens();
                long outTok = res.outputTokens > 0L
                        ? res.outputTokens
                        : Math.max(chunks.get(), LongContextTaskGenerator.estimateTokens(text));
                double tpotMs = outTok > 1 ? decodeMs / (outTok - 1.0) : decodeMs;
                double outTps = outTok / (decodeMs / 1000.0);
                List<Double> itlCopy = new ArrayList<>(itls);
                return new EvalResponse(
                        evalCase.caseId(), text, inTok, outTok, Math.max(0L, res.cacheReadTokens),
                        ttftMs, tpotMs, totalMs,
                        LongContextEconomicsModel.percentile(itlCopy, 50.0),
                        LongContextEconomicsModel.percentile(itlCopy, 95.0),
                        LongContextEconomicsModel.percentile(itlCopy, 99.0),
                        outTps, List.of(), null);
            } finally {
                try {
                    client.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    static final class KompileServingOpenAiClient implements LongContextClient {
        private final String baseUrl;
        private final String apiKey;
        private final String model;
        private final Duration timeout;
        private final HttpClient http;

        KompileServingOpenAiClient(String apiBase, String apiKey, String model, Duration timeout) {
            if (apiBase == null || apiBase.isBlank()) {
                throw new IllegalArgumentException("apiBase is required for kompile-serving / openai-compat client");
            }
            this.baseUrl = apiBase.endsWith("/") ? apiBase.substring(0, apiBase.length() - 1) : apiBase;
            this.apiKey = apiKey == null ? "" : apiKey;
            this.model = model == null ? "" : model;
            this.timeout = timeout != null ? timeout : Duration.ofMinutes(5);
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
        }

        private String chatCompletionsUrl() {
            if (baseUrl.endsWith("/chat/completions")) {
                return baseUrl;
            }
            if (baseUrl.endsWith("/v1")) {
                return baseUrl + "/chat/completions";
            }
            return baseUrl + "/v1/chat/completions";
        }

        private String servingStatsUrl() {
            if (baseUrl.endsWith("/chat/completions")) {
                return baseUrl.substring(0, baseUrl.length() - "/chat/completions".length()) + "/serving/stats";
            }
            if (baseUrl.endsWith("/v1")) {
                return baseUrl + "/serving/stats";
            }
            return baseUrl + "/v1/serving/stats";
        }

        @Override
        public EvalResponse execute(LongContextTaskGenerator.EvalCase evalCase, int topLogprobs) throws IOException {
            Map<String, Object> body = new LinkedHashMap<>();
            if (!model.isBlank()) {
                body.put("model", model);
            }
            List<Map<String, String>> messages = new ArrayList<>();
            if (evalCase.systemPrompt() != null && !evalCase.systemPrompt().isBlank()) {
                messages.add(Map.of("role", "system", "content", evalCase.systemPrompt()));
            }
            messages.add(Map.of("role", "user", "content", evalCase.userPrompt()));
            body.put("messages", messages);
            body.put("max_tokens", evalCase.maxOutputTokens());
            body.put("temperature", 0.0);
            body.put("stream", true);
            body.put("stream_options", Map.of("include_usage", true));
            if (topLogprobs > 0) {
                body.put("logprobs", true);
                body.put("top_logprobs", Math.min(20, topLogprobs));
            }

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(chatCompletionsUrl()))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(OM.writeValueAsString(body), StandardCharsets.UTF_8));
            if (!apiKey.isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + apiKey);
            }

            long startNs = System.nanoTime();
            HttpResponse<InputStream> resp;
            try {
                resp = http.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted calling " + chatCompletionsUrl(), ie);
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String errBody = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
                return errorResponse(evalCase.caseId(), "HTTP " + resp.statusCode() + ": " + truncate(errBody, 300));
            }

            StringBuilder textBuf = new StringBuilder();
            List<Double> itls = new ArrayList<>();
            List<LongContextEconomicsModel.TokenLogprob> logprobs = new ArrayList<>();
            long firstTokenNs = -1L;
            long prevTokenNs = -1L;
            long promptTokens = 0L;
            long completionTokens = 0L;
            long cacheReadTokens = 0L;
            AtomicInteger chunks = new AtomicInteger();

            try (BufferedReader br = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    String data = line.substring(5).trim();
                    if (data.isEmpty() || "[DONE]".equals(data)) {
                        continue;
                    }
                    JsonNode node;
                    try {
                        node = OM.readTree(data);
                    } catch (Exception ignored) {
                        continue;
                    }
                    long nowNs = System.nanoTime();
                    JsonNode choices = node.path("choices");
                    if (choices.isArray() && !choices.isEmpty()) {
                        JsonNode choice0 = choices.get(0);
                        String deltaContent = choice0.path("delta").path("content").asText("");
                        if (!deltaContent.isEmpty()) {
                            chunks.incrementAndGet();
                            textBuf.append(deltaContent);
                            if (firstTokenNs < 0L) {
                                firstTokenNs = nowNs;
                            } else if (prevTokenNs > 0L) {
                                itls.add((nowNs - prevTokenNs) / 1_000_000.0);
                            }
                            prevTokenNs = nowNs;
                        }
                        parseLogprobsContent(choice0.path("logprobs").path("content"), logprobs);
                    }
                    JsonNode usage = node.path("usage");
                    if (usage.isObject()) {
                        if (usage.has("prompt_tokens")) {
                            promptTokens = usage.path("prompt_tokens").asLong(promptTokens);
                        }
                        if (usage.has("completion_tokens")) {
                            completionTokens = usage.path("completion_tokens").asLong(completionTokens);
                        }
                        JsonNode details = usage.path("prompt_tokens_details");
                        if (details.isObject() && details.has("cached_tokens")) {
                            cacheReadTokens = details.path("cached_tokens").asLong(cacheReadTokens);
                        }
                    }
                }
            }

            long endNs = System.nanoTime();
            double totalMs = (endNs - startNs) / 1_000_000.0;
            double ttftMs = firstTokenNs > 0L ? (firstTokenNs - startNs) / 1_000_000.0 : totalMs;
            double decodeMs = firstTokenNs > 0L ? Math.max(0.001, (endNs - firstTokenNs) / 1_000_000.0) : Math.max(0.001, totalMs);
            if (promptTokens <= 0L) {
                promptTokens = evalCase.estimatedPromptTokens();
            }
            if (completionTokens <= 0L) {
                completionTokens = Math.max(chunks.get(), LongContextTaskGenerator.estimateTokens(textBuf.toString()));
            }
            double tpotMs = completionTokens > 1 ? decodeMs / (completionTokens - 1.0) : decodeMs;
            double outTps = completionTokens / (decodeMs / 1000.0);
            return new EvalResponse(
                    evalCase.caseId(), textBuf.toString(), promptTokens, completionTokens, cacheReadTokens,
                    ttftMs, tpotMs, totalMs,
                    LongContextEconomicsModel.percentile(itls, 50.0),
                    LongContextEconomicsModel.percentile(itls, 95.0),
                    LongContextEconomicsModel.percentile(itls, 99.0),
                    outTps, Collections.unmodifiableList(logprobs), null);
        }

        @Override
        public ServingTelemetrySnapshot pollTelemetry() {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(servingStatsUrl()))
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build();
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    JsonNode root = OM.readTree(resp.body());
                    JsonNode batch = root.path("batchStats");
                    return new ServingTelemetrySnapshot(
                            true,
                            root.path("servingEngine").asText("kompile-sdk-serving"),
                            root.path("kvCacheQuantFormat").asText(batch.path("kvCacheQuantFormat").asText("NONE")),
                            root.path("activeKvQuantFormat").asText(batch.path("activeKvQuantFormat").asText("NONE")),
                            root.path("enableKvHostSwap").asBoolean(batch.path("enableKvHostSwap").asBoolean(false)),
                            root.path("kvPoolUtilization").asDouble(batch.path("kvPoolUtilization").asDouble(0.0)),
                            root.path("activeKvMemoryBytes").asLong(batch.path("activeKvMemoryBytes").asLong(0L)),
                            root.path("kvCompressionRatio").asDouble(batch.path("kvCompressionRatio").asDouble(1.0)),
                            batch.path("activeStreams").asInt(0),
                            batch.path("queuedStreams").asInt(0),
                            batch.path("preemptionsExecuted").asLong(0L));
                }
            } catch (Exception ignored) {
            }
            return ServingTelemetrySnapshot.unavailable();
        }

        private static void parseLogprobsContent(JsonNode contentNode, List<LongContextEconomicsModel.TokenLogprob> out) {
            if (contentNode == null || !contentNode.isArray()) {
                return;
            }
            for (JsonNode entry : contentNode) {
                String tok = entry.path("token").asText(null);
                if (tok == null) {
                    continue;
                }
                double lp = entry.path("logprob").asDouble(0.0);
                Map<String, Double> topMap = new LinkedHashMap<>();
                JsonNode tops = entry.path("top_logprobs");
                if (tops.isArray()) {
                    for (JsonNode t : tops) {
                        String tt = t.path("token").asText(null);
                        if (tt != null) {
                            topMap.put(tt, t.path("logprob").asDouble(0.0));
                        }
                    }
                }
                out.add(new LongContextEconomicsModel.TokenLogprob(tok, lp, topMap));
            }
        }

        private static String truncate(String s, int max) {
            if (s == null) {
                return "";
            }
            return s.length() <= max ? s : s.substring(0, max) + "...";
        }
    }
}
