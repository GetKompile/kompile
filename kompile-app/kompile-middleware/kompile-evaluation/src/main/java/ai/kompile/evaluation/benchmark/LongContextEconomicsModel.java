/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Economics, SLA-goodput cost modeling, KL-divergence / perplexity-drift math, and
 * Pareto-frontier computation for long-context serving evaluations.
 *
 * <p>Implements the exact unit-economics model for self-hosted / hybrid KV-offload clusters
 * as well as remote API pricing:</p>
 * <pre>
 *   Cost per 1M Valid SLA Tokens =
 *       (CapEx Amortization $/hr + Power &amp; Colo OpEx $/hr)
 *     / (Sustained Valid Goodput Tokens/hr * Utilization)
 * </pre>
 */
public final class LongContextEconomicsModel {

    private static final double HOURS_PER_MONTH = 730.0;
    private static final double PROB_EPSILON = 1e-7;

    private LongContextEconomicsModel() {
    }

    /** Hardware, power, colocation, KV-offload chassis drag, and pricing parameters. */
    public record TcoConfig(
            String presetId,
            String label,
            boolean remoteApiMode,
            double gpuServerCapexUsd,
            double kvOffloadCapexUsd,
            int amortizationMonths,
            double gpuPowerKw,
            double kvOffloadPowerKw,
            double pue,
            double electricityUsdPerKwh,
            int gpuRackU,
            int kvOffloadRackU,
            double coloUsdPerUMonth,
            double utilization,
            double qualityFloorRatio,
            double premiumSellPricePer1M,
            double degradedSellPricePer1M,
            double inputPricePer1M,
            double outputPricePer1M,
            double cacheReadPricePer1M) {

        public double capexPerHourUsd() {
            if (remoteApiMode || amortizationMonths <= 0) {
                return 0.0;
            }
            return (Math.max(0.0, gpuServerCapexUsd) + Math.max(0.0, kvOffloadCapexUsd))
                    / (amortizationMonths * HOURS_PER_MONTH);
        }

        public double gpuCapexPerHourUsd() {
            if (remoteApiMode || amortizationMonths <= 0) {
                return 0.0;
            }
            return Math.max(0.0, gpuServerCapexUsd) / (amortizationMonths * HOURS_PER_MONTH);
        }

        public double kvOffloadCapexPerHourUsd() {
            if (remoteApiMode || amortizationMonths <= 0) {
                return 0.0;
            }
            return Math.max(0.0, kvOffloadCapexUsd) / (amortizationMonths * HOURS_PER_MONTH);
        }

        public double powerOpexPerHourUsd() {
            if (remoteApiMode) {
                return 0.0;
            }
            return (Math.max(0.0, gpuPowerKw) + Math.max(0.0, kvOffloadPowerKw))
                    * Math.max(1.0, pue)
                    * Math.max(0.0, electricityUsdPerKwh);
        }

        public double coloOpexPerHourUsd() {
            if (remoteApiMode) {
                return 0.0;
            }
            return ((Math.max(0, gpuRackU) + Math.max(0, kvOffloadRackU)) * Math.max(0.0, coloUsdPerUMonth))
                    / HOURS_PER_MONTH;
        }

        public double kvChassisDragPerHourUsd() {
            if (remoteApiMode) {
                return 0.0;
            }
            double kvPower = Math.max(0.0, kvOffloadPowerKw) * Math.max(1.0, pue) * Math.max(0.0, electricityUsdPerKwh);
            double kvColo = (Math.max(0, kvOffloadRackU) * Math.max(0.0, coloUsdPerUMonth)) / HOURS_PER_MONTH;
            return kvOffloadCapexPerHourUsd() + kvPower + kvColo;
        }

        public double totalHourlyCostUsd() {
            return capexPerHourUsd() + powerOpexPerHourUsd() + coloOpexPerHourUsd();
        }
    }

    public record TokenLogprob(
            String token,
            double logprob,
            Map<String, Double> topLogprobs) {
    }

    public record LogprobDriftMetrics(
            boolean available,
            int alignedPositions,
            double referencePerplexity,
            double candidatePerplexity,
            double perplexityDriftPct,
            double meanKlDivergence,
            double p95KlDivergence,
            double top1AgreementRate) {

        public static LogprobDriftMetrics unavailable() {
            return new LogprobDriftMetrics(false, 0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        }
    }

    public record UnitEconomicsResult(
            double capexPerHourUsd,
            double powerOpexPerHourUsd,
            double coloOpexPerHourUsd,
            double kvChassisDragPerHourUsd,
            double totalHourlyCostUsd,
            double sustainedValidGoodputTokPerSec,
            double effectiveValidTokensPerHour,
            double costPer1MValidSlaTokensUsd,
            boolean meetsQualityFloor,
            double realizedSellPricePer1MUsd,
            double grossMarginUsdPer1M,
            double grossMarginPct) {
    }

    public record ParetoPoint(
            String id,
            String arm,
            int contextTokens,
            int concurrency,
            double qualityScore,
            double interactivityTokPerSec,
            double costPer1MValidSlaTokensUsd,
            boolean meetsQualityFloor,
            boolean paretoOptimal) {
    }

    public static Map<String, TcoConfig> builtInPresets() {
        Map<String, TcoConfig> presets = new LinkedHashMap<>();
        presets.put("workstation-1x-gpu", new TcoConfig(
                "workstation-1x-gpu", "Workstation 1x GPU (Local)", false,
                4_000.0, 0.0, 36,
                0.45, 0.0, 1.15, 0.14,
                0, 0, 0.0,
                0.70, 0.98, 2.50, 0.60,
                0.0, 0.0, 0.0));
        presets.put("b300-8x-hbm", new TcoConfig(
                "b300-8x-hbm", "8x B300 (HBM-Only, Standard Colo)", false,
                320_000.0, 0.0, 36,
                12.0, 0.0, 1.30, 0.12,
                8, 0, 120.0,
                0.70, 0.98, 3.00, 0.80,
                0.0, 0.0, 0.0));
        presets.put("b300-8x-kv100-lowpower", new TcoConfig(
                "b300-8x-kv100-lowpower", "8x B300 + 4x KV100 (4.8TB Offload, Low-Power Hub)", false,
                320_000.0, 96_000.0, 36,
                12.0, 2.4, 1.25, 0.08,
                8, 8, 90.0,
                0.70, 0.98, 3.00, 0.80,
                0.0, 0.0, 0.0));
        presets.put("b300-8x-kv100-highcolo", new TcoConfig(
                "b300-8x-kv100-highcolo", "8x B300 + 4x KV100 (4.8TB Offload, High-Cost Colo)", false,
                320_000.0, 96_000.0, 36,
                12.0, 2.4, 1.45, 0.24,
                8, 8, 250.0,
                0.70, 0.98, 3.00, 0.80,
                0.0, 0.0, 0.0));
        presets.put("6000d-kv10", new TcoConfig(
                "6000d-kv10", "6000D + KV10 Offload (Edge / Mid-Tier Colo)", false,
                48_000.0, 14_000.0, 36,
                3.2, 0.6, 1.30, 0.14,
                4, 2, 120.0,
                0.70, 0.98, 2.50, 0.70,
                0.0, 0.0, 0.0));
        presets.put("remote-api", new TcoConfig(
                "remote-api", "Remote API Token Pricing", true,
                0.0, 0.0, 36,
                0.0, 0.0, 1.0, 0.0,
                0, 0, 0.0,
                1.0, 0.98, 3.00, 0.80,
                1.00, 3.00, 0.25));
        return presets;
    }

    public static TcoConfig presetOrDefault(String presetId, boolean remoteHint) {
        Map<String, TcoConfig> all = builtInPresets();
        if (presetId != null && !presetId.isBlank()) {
            TcoConfig exact = all.get(presetId.trim().toLowerCase(Locale.ROOT));
            if (exact != null) {
                return exact;
            }
        }
        return remoteHint ? all.get("remote-api") : all.get("workstation-1x-gpu");
    }

    /**
     * Computes unit cost per 1M valid SLA-compliant tokens and gross margin under either
     * hardware TCO or remote API billing.
     */
    public static UnitEconomicsResult computeUnitEconomics(
            TcoConfig cfg,
            double sustainedValidGoodputTokPerSec,
            long totalInputTokens,
            long totalOutputTokens,
            long totalCacheReadTokens,
            long totalValidSlaOutputTokens,
            double qualityScore,
            double baselineQualityScore) {
        double floorThreshold = baselineQualityScore > 0.0
                ? cfg.qualityFloorRatio() * baselineQualityScore
                : cfg.qualityFloorRatio();
        boolean meetsFloor = qualityScore + 1e-9 >= floorThreshold;

        double costPer1M;
        double effectiveValidTokensPerHr = Math.max(0.0, sustainedValidGoodputTokPerSec) * 3600.0
                * Math.max(0.01, Math.min(1.0, cfg.utilization()));

        if (cfg.remoteApiMode()) {
            long uncachedInput = Math.max(0L, totalInputTokens - totalCacheReadTokens);
            double observedCostUsd = (uncachedInput / 1_000_000.0) * Math.max(0.0, cfg.inputPricePer1M())
                    + (Math.max(0L, totalCacheReadTokens) / 1_000_000.0) * Math.max(0.0, cfg.cacheReadPricePer1M())
                    + (Math.max(0L, totalOutputTokens) / 1_000_000.0) * Math.max(0.0, cfg.outputPricePer1M());
            costPer1M = totalValidSlaOutputTokens > 0
                    ? observedCostUsd / (totalValidSlaOutputTokens / 1_000_000.0)
                    : Double.POSITIVE_INFINITY;
        } else {
            double hourlyCost = cfg.totalHourlyCostUsd();
            costPer1M = effectiveValidTokensPerHr > 0.0
                    ? (hourlyCost / effectiveValidTokensPerHr) * 1_000_000.0
                    : Double.POSITIVE_INFINITY;
        }

        double sellPrice = meetsFloor ? cfg.premiumSellPricePer1M() : cfg.degradedSellPricePer1M();
        double grossMarginUsd = Double.isFinite(costPer1M) ? (sellPrice - costPer1M) : Double.NEGATIVE_INFINITY;
        double grossMarginPct = (sellPrice > 0.0 && Double.isFinite(grossMarginUsd))
                ? (grossMarginUsd / sellPrice) * 100.0
                : Double.NEGATIVE_INFINITY;

        return new UnitEconomicsResult(
                cfg.capexPerHourUsd(),
                cfg.powerOpexPerHourUsd(),
                cfg.coloOpexPerHourUsd(),
                cfg.kvChassisDragPerHourUsd(),
                cfg.totalHourlyCostUsd(),
                sustainedValidGoodputTokPerSec,
                effectiveValidTokensPerHr,
                costPer1M,
                meetsFloor,
                sellPrice,
                grossMarginUsd,
                grossMarginPct);
    }

    /**
     * Computes perplexity drift, top-1 token agreement, and truncated top-K KL divergence
     * {@code D_KL(P_ref || P_cand)} between two aligned token-logprob streams.
     */
    public static LogprobDriftMetrics computeLogprobDrift(
            List<TokenLogprob> reference,
            List<TokenLogprob> candidate) {
        if (reference == null || candidate == null || reference.isEmpty() || candidate.isEmpty()) {
            return LogprobDriftMetrics.unavailable();
        }
        int aligned = Math.min(reference.size(), candidate.size());
        double refNegLogSum = 0.0;
        double candNegLogSum = 0.0;
        int top1Matches = 0;
        List<Double> kls = new ArrayList<>(aligned);

        for (int i = 0; i < aligned; i++) {
            TokenLogprob r = reference.get(i);
            TokenLogprob c = candidate.get(i);
            refNegLogSum += -Math.min(0.0, r.logprob());
            candNegLogSum += -Math.min(0.0, c.logprob());
            if (r.token() != null && r.token().equals(c.token())) {
                top1Matches++;
            }
            kls.add(stepKlDivergence(r, c));
        }

        double refPpl = Math.exp(refNegLogSum / aligned);
        double candPpl = Math.exp(candNegLogSum / aligned);
        double pplDriftPct = refPpl > 0.0 ? ((candPpl - refPpl) / refPpl) * 100.0 : 0.0;
        double meanKl = kls.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double p95Kl = percentile(kls, 95.0);
        double top1Rate = (double) top1Matches / aligned;
        return new LogprobDriftMetrics(true, aligned, refPpl, candPpl, pplDriftPct, meanKl, p95Kl, top1Rate);
    }

    private static double stepKlDivergence(TokenLogprob ref, TokenLogprob cand) {
        Map<String, Double> refDist = normalizedProbs(ref);
        Map<String, Double> candDist = normalizedProbs(cand);
        if (refDist.isEmpty()) {
            return 0.0;
        }
        double kl = 0.0;
        for (Map.Entry<String, Double> e : refDist.entrySet()) {
            double p = Math.max(PROB_EPSILON, e.getValue());
            double q = Math.max(PROB_EPSILON, candDist.getOrDefault(e.getKey(), PROB_EPSILON));
            kl += p * Math.log(p / q);
        }
        return Math.max(0.0, kl);
    }

    private static Map<String, Double> normalizedProbs(TokenLogprob tl) {
        Map<String, Double> raw = new LinkedHashMap<>();
        if (tl.topLogprobs() != null && !tl.topLogprobs().isEmpty()) {
            for (Map.Entry<String, Double> e : tl.topLogprobs().entrySet()) {
                if (e.getKey() != null && e.getValue() != null && Double.isFinite(e.getValue())) {
                    raw.put(e.getKey(), Math.exp(Math.min(0.0, e.getValue())));
                }
            }
        }
        if (raw.isEmpty() && tl.token() != null && Double.isFinite(tl.logprob())) {
            raw.put(tl.token(), Math.exp(Math.min(0.0, tl.logprob())));
        }
        double sum = raw.values().stream().mapToDouble(Double::doubleValue).sum();
        if (sum <= 0.0) {
            return Map.of();
        }
        Map<String, Double> norm = new LinkedHashMap<>();
        for (Map.Entry<String, Double> e : raw.entrySet()) {
            norm.put(e.getKey(), e.getValue() / sum);
        }
        return norm;
    }

    /**
     * Marks Pareto-optimal frontier points maximizing {@code qualityScore} while minimizing
     * {@code costPer1MValidSlaTokensUsd} (Artificial Analysis intelligence-vs-cost frontier).
     */
    public static List<ParetoPoint> computeQualityCostPareto(List<ParetoPoint> rawPoints) {
        return computeFrontier(rawPoints, true);
    }

    /**
     * Marks Pareto-optimal frontier points maximizing {@code interactivityTokPerSec} while minimizing
     * {@code costPer1MValidSlaTokensUsd} (InferenceX interactivity-vs-cost frontier).
     */
    public static List<ParetoPoint> computeInteractivityCostPareto(List<ParetoPoint> rawPoints) {
        return computeFrontier(rawPoints, false);
    }

    private static List<ParetoPoint> computeFrontier(List<ParetoPoint> rawPoints, boolean useQualityAxis) {
        if (rawPoints == null || rawPoints.isEmpty()) {
            return List.of();
        }
        List<ParetoPoint> finite = new ArrayList<>();
        for (ParetoPoint p : rawPoints) {
            if (Double.isFinite(p.costPer1MValidSlaTokensUsd()) && p.costPer1MValidSlaTokensUsd() >= 0.0) {
                finite.add(p);
            }
        }
        finite.sort(Comparator.comparingDouble(ParetoPoint::costPer1MValidSlaTokensUsd)
                .thenComparing(Comparator.comparingDouble((ParetoPoint p) ->
                        useQualityAxis ? p.qualityScore() : p.interactivityTokPerSec()).reversed()));

        double bestY = Double.NEGATIVE_INFINITY;
        List<ParetoPoint> out = new ArrayList<>(finite.size());
        for (ParetoPoint p : finite) {
            double y = useQualityAxis ? p.qualityScore() : p.interactivityTokPerSec();
            boolean optimal = y > bestY + 1e-9;
            if (optimal) {
                bestY = y;
            }
            out.add(new ParetoPoint(
                    p.id(), p.arm(), p.contextTokens(), p.concurrency(),
                    p.qualityScore(), p.interactivityTokPerSec(),
                    p.costPer1MValidSlaTokensUsd(), p.meetsQualityFloor(), optimal));
        }
        return out;
    }

    public static double percentile(List<Double> values, double pct) {
        if (values == null || values.isEmpty()) {
            return 0.0;
        }
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        if (sorted.size() == 1) {
            return sorted.get(0);
        }
        double rank = (pct / 100.0) * (sorted.size() - 1);
        int lo = (int) Math.floor(rank);
        int hi = Math.min(sorted.size() - 1, (int) Math.ceil(rank));
        if (lo == hi) {
            return sorted.get(lo);
        }
        double frac = rank - lo;
        return sorted.get(lo) + frac * (sorted.get(hi) - sorted.get(lo));
    }
}
