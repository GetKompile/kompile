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

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * First-class native CLI subcommand {@code kompile eval long-context} running standardized
 * long-context quality degradation (RULER/NIAH/VT, MRCR, LongBench v2, KL/perplexity drift),
 * SLA-compliant goodput sweeps, and cost-per-valid-token / gross margin Pareto analysis directly
 * inside Kompile without any external shell script or Maven invocation.
 */
@CommandLine.Command(
        name = "long-context",
        description = "Run built-in long-context quality, SLA goodput, KV-quant drift & cost-per-valid-token evals (remote & local Kompile serving).",
        mixinStandardHelpOptions = true
)
public class LongContextEvalCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    @CommandLine.Option(names = "--suite", defaultValue = "long-context-economics",
            description = "Suite: long-context-economics | long-context-quality | long-context-goodput | kv-quant-drift")
    String suite = "long-context-economics";

    @CommandLine.Option(names = "--arms", description = "Comma-separated arms (e.g. bf16-baseline,fp8-kv,int4-kv or kompile-serving)")
    String arms;

    @CommandLine.Option(names = "--baseline", description = "Baseline arm name for quality floor and KL drift")
    String baseline;

    @CommandLine.Option(names = "--provider", description = "Provider (kompile-serving, kompile-local, anthropic, openai, gemini, openrouter, deepseek, groq, xai)")
    String provider;

    @CommandLine.Option(names = "--runner", description = "Direct runner override (kompile-serving, direct-api, openai-compat)")
    String runner;

    @CommandLine.Option(names = "--model", description = "Target model ID (remote or local)")
    String model;

    @CommandLine.Option(names = "--auth", description = "Authentication mode (oauth, api-key)")
    String auth;

    @CommandLine.Option(names = "--credential", description = "Saved credential alias")
    String credential;

    @CommandLine.Option(names = "--effort", description = "Reasoning effort")
    String effort;

    @CommandLine.Option(names = "--api-base", description = "Kompile serving or OpenAI-compatible base URL")
    String apiBase;

    @CommandLine.Option(names = "--arm-api-base", description = "Per-arm base URL map: arm1=http://...,arm2=http://...")
    String armApiBase;

    @CommandLine.Option(names = "--arm-model", description = "Per-arm model map: arm1=modelA,arm2=modelB")
    String armModel;

    @CommandLine.Option(names = "--context-buckets", description = "Comma-separated context token buckets (e.g. 4K,16K,32K or 32K,128K,256K,512K)")
    String contextBuckets;

    @CommandLine.Option(names = "--concurrency", description = "Comma-separated concurrency levels (e.g. 1,2,4,8)")
    String concurrency;

    @CommandLine.Option(names = "--tasks", description = "Comma-separated tasks: ruler-niah,ruler-vt,mrcr,longbench-v2,kl-probe")
    String tasks;

    @CommandLine.Option(names = {"--cases-per-bucket", "--limit"}, description = "Cases per context bucket per task")
    Integer casesPerBucket;

    @CommandLine.Option(names = "--goodput-requests", description = "Requests per (context x concurrency) cell")
    Integer goodputRequests;

    @CommandLine.Option(names = "--top-logprobs", defaultValue = "5", description = "Top-K logprobs for KL divergence & perplexity drift")
    int topLogprobs = 5;

    @CommandLine.Option(names = "--slo-ttft-ms", description = "TTFT SLA threshold in ms (default 2500)")
    Double sloTtftMs;

    @CommandLine.Option(names = "--slo-tpot-ms", description = "TPOT SLA threshold in ms (default 50)")
    Double sloTpotMs;

    @CommandLine.Option(names = "--quality-floor", description = "Quality floor ratio or percent of baseline (e.g. 0.98 or 98)")
    String qualityFloor;

    @CommandLine.Option(names = "--tco-preset", description = "TCO preset: workstation-1x-gpu | b300-8x-hbm | b300-8x-kv100-lowpower | b300-8x-kv100-highcolo | 6000d-kv10 | remote-api")
    String tcoPreset;

    @CommandLine.Option(names = "--gpu-capex", description = "Override GPU server CapEx ($)")
    Double gpuCapex;

    @CommandLine.Option(names = "--kv-capex", description = "Override KV offload chassis CapEx ($)")
    Double kvCapex;

    @CommandLine.Option(names = "--amort-months", description = "Override amortization months")
    Integer amortMonths;

    @CommandLine.Option(names = "--gpu-power-kw", description = "Override GPU server power (kW)")
    Double gpuPowerKw;

    @CommandLine.Option(names = "--kv-power-kw", description = "Override KV chassis power drag (kW)")
    Double kvPowerKw;

    @CommandLine.Option(names = "--pue", description = "Override datacenter PUE")
    Double pue;

    @CommandLine.Option(names = "--electricity-kwh", description = "Override electricity rate ($/kWh)")
    Double electricityKwh;

    @CommandLine.Option(names = "--gpu-rack-u", description = "Override GPU server rack space (U)")
    Integer gpuRackU;

    @CommandLine.Option(names = "--kv-rack-u", description = "Override KV offload rack space (U)")
    Integer kvRackU;

    @CommandLine.Option(names = "--colo-u-month", description = "Override colocation cost ($/U-month)")
    Double coloUMonth;

    @CommandLine.Option(names = "--utilization", description = "Override cluster utilization factor (0.1..1.0)")
    Double utilization;

    @CommandLine.Option(names = "--sell-price-per-1m", description = "Sell price ($/1M tokens) when meeting quality floor")
    Double sellPricePer1M;

    @CommandLine.Option(names = "--degraded-sell-price-per-1m", description = "Sell price ($/1M tokens) when below quality floor")
    Double degradedSellPricePer1M;

    @CommandLine.Option(names = "--input-price-per-1m", description = "Remote API input price ($/1M tokens)")
    Double inputPricePer1M;

    @CommandLine.Option(names = "--output-price-per-1m", description = "Remote API output price ($/1M tokens)")
    Double outputPricePer1M;

    @CommandLine.Option(names = "--cache-read-price-per-1m", description = "Remote API cache-read input price ($/1M tokens)")
    Double cacheReadPricePer1M;

    @CommandLine.Option(names = "--max-cost-usd", description = "Hard USD spend circuit breaker")
    Double maxCostUsd;

    @CommandLine.Option(names = "--plan-only", arity = "0..1", fallbackValue = "true",
            description = "Compute dry-run token & TCO/API budget plan without sending requests")
    boolean planOnly;

    @CommandLine.Option(names = "--seed", defaultValue = "20261222", description = "Deterministic PRNG seed")
    long seed = 20261222L;

    @CommandLine.Option(names = "--timeout-seconds", defaultValue = "300", description = "Per-request HTTP timeout seconds")
    int timeoutSeconds = 300;

    @CommandLine.Option(names = "--longbench-dataset", description = "Optional path to local LongBench v2 JSON file")
    String longBenchDataset;

    @CommandLine.Option(names = "--mrcr-dataset", description = "Optional path to local MRCR JSONL file")
    String mrcrDataset;

    @CommandLine.Option(names = "--runs-dir", description = "Output directory for compare/economics reports")
    String runsDir;

    @CommandLine.Option(names = "--job", description = "Report job ID prefix")
    String jobName;

    @CommandLine.Option(names = "--api-key-env", description = "Optional env var holding Bearer token for direct HTTP serving")
    String apiKeyEnv;

    @CommandLine.Option(names = "--json", description = "Emit JSON summary to stdout")
    boolean json;

    @Override
    public Integer call() {
        try {
            return execute();
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            return 1;
        }
    }

    public int execute() throws IOException {
        String normSuite = LongContextEconomicsRunner.normalizeSuite(suite);
        boolean local = isLocalTarget(provider, runner, apiBase);
        LongContextEconomicsRunner.Config defaults = LongContextEconomicsRunner.Config.defaults(normSuite, !local);

        List<Integer> buckets = parseTokenSizeCsv(contextBuckets, defaults.contextBuckets());
        List<Integer> conc = parseIntCsv(concurrency, defaults.concurrencyLevels());
        List<String> taskList = parseStringCsv(tasks, defaults.qualityTasks());

        LongContextEconomicsModel.TcoConfig baseTco = LongContextEconomicsModel.presetOrDefault(tcoPreset, !local);
        double floor = parseQualityFloor(qualityFloor, baseTco.qualityFloorRatio());
        LongContextEconomicsModel.TcoConfig tco = new LongContextEconomicsModel.TcoConfig(
                baseTco.presetId(),
                baseTco.label(),
                baseTco.remoteApiMode(),
                gpuCapex != null ? gpuCapex : baseTco.gpuServerCapexUsd(),
                kvCapex != null ? kvCapex : baseTco.kvOffloadCapexUsd(),
                amortMonths != null ? amortMonths : baseTco.amortizationMonths(),
                gpuPowerKw != null ? gpuPowerKw : baseTco.gpuPowerKw(),
                kvPowerKw != null ? kvPowerKw : baseTco.kvOffloadPowerKw(),
                pue != null ? pue : baseTco.pue(),
                electricityKwh != null ? electricityKwh : baseTco.electricityUsdPerKwh(),
                gpuRackU != null ? gpuRackU : baseTco.gpuRackU(),
                kvRackU != null ? kvRackU : baseTco.kvOffloadRackU(),
                coloUMonth != null ? coloUMonth : baseTco.coloUsdPerUMonth(),
                utilization != null ? utilization : baseTco.utilization(),
                floor,
                sellPricePer1M != null ? sellPricePer1M : baseTco.premiumSellPricePer1M(),
                degradedSellPricePer1M != null ? degradedSellPricePer1M : baseTco.degradedSellPricePer1M(),
                inputPricePer1M != null ? inputPricePer1M : baseTco.inputPricePer1M(),
                outputPricePer1M != null ? outputPricePer1M : baseTco.outputPricePer1M(),
                cacheReadPricePer1M != null ? cacheReadPricePer1M : baseTco.cacheReadPricePer1M());

        LongContextEconomicsRunner.Config cfg = new LongContextEconomicsRunner.Config(
                normSuite,
                buckets,
                conc,
                taskList,
                casesPerBucket != null ? Math.max(1, casesPerBucket) : defaults.casesPerBucket(),
                goodputRequests != null ? Math.max(1, goodputRequests) : defaults.goodputRequestsPerCell(),
                Math.max(0, topLogprobs),
                sloTtftMs != null ? sloTtftMs : defaults.sloTtftMs(),
                sloTpotMs != null ? sloTpotMs : defaults.sloTpotMs(),
                maxCostUsd != null ? maxCostUsd : defaults.maxCostUsd(),
                seed,
                planOnly,
                model == null ? "" : model.trim(),
                provider == null ? "" : provider.trim(),
                runner == null ? "" : runner.trim(),
                tco,
                (longBenchDataset != null && !longBenchDataset.isBlank()) ? Path.of(longBenchDataset.trim()) : null,
                (mrcrDataset != null && !mrcrDataset.isBlank()) ? Path.of(mrcrDataset.trim()) : null);

        String defaultArms = "kv-quant-drift".equals(normSuite) ? "bf16-baseline,fp8-kv,int4-kv"
                : (local ? "kompile-serving" : "kompile-chat");
        String effectiveArms = (arms != null && !arms.isBlank()) ? arms : defaultArms;
        Map<String, String> armBaseMap = parseKeyValueCsv(armApiBase);
        Map<String, String> armModelMap = parseKeyValueCsv(armModel);

        Map<String, Supplier<LongContextEconomicsRunner.LongContextClient>> factories = new LinkedHashMap<>();
        for (String raw : effectiveArms.split(",")) {
            String arm = raw.trim();
            if (arm.isEmpty()) {
                continue;
            }
            String armBase = armBaseMap.getOrDefault(arm, apiBase);
            String armMod = armModelMap.getOrDefault(arm, model);
            String lower = arm.toLowerCase(Locale.ROOT);
            boolean useDirectHttp = "kompile-serving".equals(lower)
                    || "direct-api".equals(lower)
                    || "openai-compat".equals(lower)
                    || (armBase != null && !armBase.isBlank())
                    || "kompile-serving".equalsIgnoreCase(runner)
                    || "samediff-llm".equalsIgnoreCase(runner)
                    || "openai-compat".equalsIgnoreCase(runner);
            if (useDirectHttp && !"kompile-chat".equals(lower)) {
                String resolvedBase = (armBase != null && !armBase.isBlank()) ? armBase : "http://127.0.0.1:8080/v1";
                String apiKey = (apiKeyEnv != null && !apiKeyEnv.isBlank() && System.getenv(apiKeyEnv) != null)
                        ? System.getenv(apiKeyEnv).trim() : "";
                factories.put(arm, () -> LongContextEconomicsRunner.openAiServingClient(
                        resolvedBase, apiKey, armMod, Duration.ofSeconds(Math.max(30, timeoutSeconds))));
            } else {
                factories.put(arm, () -> LongContextEconomicsRunner.directLlmClient(
                        provider, armMod, auth, credential, effort, armBase));
            }
        }
        if (factories.isEmpty()) {
            throw new IllegalArgumentException("At least one arm is required via --arms");
        }

        if (planOnly) {
            LongContextEconomicsRunner.BudgetPlan plan = LongContextEconomicsRunner.planBudget(cfg, factories.size());
            if (json) {
                System.out.println(MAPPER.writeValueAsString(plan));
            } else {
                System.out.println(plan.renderText(cfg));
            }
            return 0;
        }

        Path outDir = (runsDir != null && !runsDir.isBlank())
                ? Path.of(runsDir.trim()).toAbsolutePath().normalize()
                : LongContextEconomicsRunner.defaultRunsDirectory();
        String job = (jobName != null && !jobName.isBlank())
                ? jobName.trim()
                : normSuite + "-" + TS.format(Instant.now());

        LongContextEconomicsRunner.RunResult result =
                LongContextEconomicsRunner.run(cfg, factories, baseline, outDir, job);
        if (json) {
            System.out.println(MAPPER.writeValueAsString(result.economics()));
        } else {
            System.out.println(LongContextEconomicsRunner.renderMarkdown(List.of(), result.economics()));
            System.out.println("Reports written to: " + result.compareJsonPath() + " and " + result.economicsJsonPath());
        }
        return 0;
    }

    static boolean isLocalTarget(String provider, String runner, String apiBase) {
        String p = provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
        String r = runner == null ? "" : runner.trim().toLowerCase(Locale.ROOT);
        if (p.equals("kompile-local") || p.equals("local") || p.equals("kompile-serving")
                || p.equals("samediff-llm") || p.equals("ollama") || p.equals("lmstudio")
                || r.equals("kompile-serving") || r.equals("samediff-llm") || r.equals("kompile-local")) {
            return true;
        }
        if (apiBase != null) {
            String b = apiBase.toLowerCase(Locale.ROOT);
            return b.contains("localhost") || b.contains("127.0.0.1") || b.contains("::1");
        }
        return false;
    }

    static List<Integer> parseTokenSizeCsv(String raw, List<Integer> defaults) {
        if (raw == null || raw.isBlank()) {
            return defaults;
        }
        List<Integer> out = new ArrayList<>();
        for (String tok : raw.split(",")) {
            String t = tok.trim().toLowerCase(Locale.ROOT);
            if (t.isEmpty()) {
                continue;
            }
            if (t.endsWith("m")) {
                out.add((int) Math.round(Double.parseDouble(t.substring(0, t.length() - 1)) * 1_048_576.0));
            } else if (t.endsWith("k")) {
                out.add((int) Math.round(Double.parseDouble(t.substring(0, t.length() - 1)) * 1024.0));
            } else {
                out.add(Integer.parseInt(t));
            }
        }
        return out.isEmpty() ? defaults : out;
    }

    static List<Integer> parseIntCsv(String raw, List<Integer> defaults) {
        if (raw == null || raw.isBlank()) {
            return defaults;
        }
        List<Integer> out = new ArrayList<>();
        for (String tok : raw.split(",")) {
            String t = tok.trim();
            if (!t.isEmpty()) {
                out.add(Integer.parseInt(t));
            }
        }
        return out.isEmpty() ? defaults : out;
    }

    static List<String> parseStringCsv(String raw, List<String> defaults) {
        if (raw == null || raw.isBlank()) {
            return defaults;
        }
        List<String> out = new ArrayList<>();
        for (String tok : raw.split(",")) {
            String t = tok.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out.isEmpty() ? defaults : out;
    }

    static Map<String, String> parseKeyValueCsv(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String pair : raw.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && eq < pair.length() - 1) {
                map.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
            }
        }
        return map;
    }

    static double parseQualityFloor(String raw, double fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        double v = Double.parseDouble(raw.trim());
        return v > 1.0 ? (v / 100.0) : v;
    }
}
