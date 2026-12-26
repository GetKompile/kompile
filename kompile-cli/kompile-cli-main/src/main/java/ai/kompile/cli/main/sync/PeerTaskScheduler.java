/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.harness.eval.EvalCategory;
import ai.kompile.cli.main.chat.harness.eval.EvalTrackerStore;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Peer-based task scheduler that selects the best {@code (peer, model, provider)} placement for a
 * requested task type by combining:
 * <ol>
 *   <li>Federated evaluation scores in the target {@link EvalCategory} (with confidence adjustment
 *       and general-category fallback)</li>
 *   <li>Live peer resource availability (free GPU VRAM, free RAM, CPU headroom, and active workloads)</li>
 *   <li>Observed throughput/latency and warm-model residency bonus when a model is already loaded</li>
 * </ol>
 */
public final class PeerTaskScheduler {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final double DEFAULT_WEIGHT_QUALITY = 0.55;
    private static final double DEFAULT_WEIGHT_AVAILABILITY = 0.30;
    private static final double DEFAULT_WEIGHT_PERFORMANCE = 0.15;
    private static final double WARM_MODEL_BONUS = 0.15;
    private static final double GENERAL_FALLBACK_DISCOUNT = 0.85;
    private static final double UNBENCHMARKED_QUALITY_PRIOR = 0.50;

    private PeerTaskScheduler() { }

    public record ScheduleRequest(
            String taskType,
            boolean localOnly,
            String preferredModel,
            String requiredProvider,
            List<String> allowedPeers,
            List<String> excludedPeers,
            Double minQualityScore,
            Long minFreeVramMb,
            Long minFreeRamMb,
            Double maxCpuLoad,
            Double weightQuality,
            Double weightAvailability,
            Double weightPerformance,
            int maxCandidates
    ) {
        public static ScheduleRequest forTask(String taskType) {
            return new ScheduleRequest(taskType, false, null, null, List.of(), List.of(),
                    null, null, null, null, null, null, null, 10);
        }
    }

    public record CandidateScore(
            String peer,
            String hostname,
            String model,
            String provider,
            boolean localModel,
            boolean warmModel,
            String dispatchTarget,
            double compositeScore,
            double qualityScore,
            double availabilityScore,
            double performanceScore,
            String evidenceSource, // category-eval | general-eval | unbenchmarked
            int evalSampleCount,
            double evalMeanScore,
            double avgLatencyMs,
            double avgTokensPerSec,
            String peerStatus,
            long peerFreeVramMb,
            long peerFreeRamMb,
            double peerCpuLoad,
            String reason
    ) { }

    public record RejectedCandidate(
            String peer,
            String model,
            String provider,
            String reason
    ) { }

    public record ScheduleDecision(
            EvalCategory category,
            CandidateScore recommended,
            List<CandidateScore> rankedCandidates,
            List<RejectedCandidate> rejectedCandidates,
            List<PeerResourceSnapshot.Snapshot> peerResources,
            List<String> peerErrors
    ) { }

    /** Live federated scheduling across local + all paired TLS peers. */
    public static ScheduleDecision schedule(
            Path kompileHome,
            Path workDir,
            CoordinationStateManager coordination,
            ScheduleRequest req) {

        ScheduleRequest r = req == null ? ScheduleRequest.forTask("general") : req;
        String peerScope = (r.allowedPeers() != null && r.allowedPeers().size() == 1)
                ? r.allowedPeers().get(0) : "all";

        PeerEvalClient.FederatedRecordsResult recordsRes =
                PeerEvalClient.collectRecords(kompileHome, workDir, peerScope, null);
        PeerEvalClient.FederatedResourcesResult resourcesRes =
                PeerEvalClient.probeAllResources(kompileHome, workDir, coordination, peerScope);

        Set<String> allErrors = new LinkedHashSet<>(recordsRes.peerErrors());
        allErrors.addAll(resourcesRes.peerErrors());

        return scheduleWithEvidence(r, recordsRes.records(), resourcesRes.peers(), new ArrayList<>(allErrors));
    }

    /**
     * Pure deterministic scheduling engine over supplied eval records and live peer resource snapshots.
     * Used both by {@link #schedule} and by deterministic unit tests.
     */
    public static ScheduleDecision scheduleWithEvidence(
            ScheduleRequest req,
            List<EvalTrackerStore.TrackedEvalRecord> allRecords,
            List<PeerResourceSnapshot.Snapshot> peerResources,
            List<String> peerErrors) {

        ScheduleRequest r = req == null ? ScheduleRequest.forTask("general") : req;
        EvalCategory category = EvalCategory.resolve(r.taskType());

        double wQ = r.weightQuality() != null && r.weightQuality() >= 0 ? r.weightQuality() : DEFAULT_WEIGHT_QUALITY;
        double wA = r.weightAvailability() != null && r.weightAvailability() >= 0 ? r.weightAvailability() : DEFAULT_WEIGHT_AVAILABILITY;
        double wP = r.weightPerformance() != null && r.weightPerformance() >= 0 ? r.weightPerformance() : DEFAULT_WEIGHT_PERFORMANCE;
        double wSum = wQ + wA + wP;
        if (wSum <= 0.0) {
            wQ = DEFAULT_WEIGHT_QUALITY;
            wA = DEFAULT_WEIGHT_AVAILABILITY;
            wP = DEFAULT_WEIGHT_PERFORMANCE;
            wSum = 1.0;
        }
        wQ /= wSum;
        wA /= wSum;
        wP /= wSum;

        // Index peer resources
        Map<String, PeerResourceSnapshot.Snapshot> peersByName = new LinkedHashMap<>();
        if (peerResources != null) {
            for (PeerResourceSnapshot.Snapshot snap : peerResources) {
                peersByName.put(snap.peer(), snap);
            }
        }

        // Index eval rankings: (category, model, peer) and (model) cross-peer quality evidence
        List<EvalTrackerStore.CategoryModelRanking> categoryRankings =
                EvalTrackerStore.computeLeaderboard(allRecords == null ? List.of() : allRecords, category.id(), 0);
        List<EvalTrackerStore.CategoryModelRanking> allCategoryRankings =
                EvalTrackerStore.computeLeaderboard(allRecords == null ? List.of() : allRecords, null, 0);

        Map<String, EvalTrackerStore.CategoryModelRanking> exactCatByPeerModel = new LinkedHashMap<>();
        Map<String, EvalTrackerStore.CategoryModelRanking> bestCatByModel = new LinkedHashMap<>();
        for (EvalTrackerStore.CategoryModelRanking rk : categoryRankings) {
            exactCatByPeerModel.put(key(rk.peer(), rk.model()), rk);
            bestCatByModel.merge(norm(rk.model()), rk, (a, b) ->
                    a.confidenceAdjustedScore() >= b.confidenceAdjustedScore() ? a : b);
        }
        Map<String, EvalTrackerStore.CategoryModelRanking> bestAnyByModel = new LinkedHashMap<>();
        for (EvalTrackerStore.CategoryModelRanking rk : allCategoryRankings) {
            bestAnyByModel.merge(norm(rk.model()), rk, (a, b) ->
                    a.confidenceAdjustedScore() >= b.confidenceAdjustedScore() ? a : b);
        }

        // Build candidate universe:
        // 1. Every (peer, model) actively hosted or installed on an online peer
        // 2. Every (peer, model) present in eval rankings (including cloud models evaluated on a peer)
        record CandidateKey(String peer, String model, String provider, boolean localModel) { }
        Map<String, CandidateKey> universe = new LinkedHashMap<>();

        for (PeerResourceSnapshot.Snapshot snap : peersByName.values()) {
            for (String m : snap.runningModels()) {
                String k = key(snap.peer(), m);
                universe.putIfAbsent(k, new CandidateKey(snap.peer(), m, "kompile-serving", true));
            }
            for (String m : snap.installedModels()) {
                String k = key(snap.peer(), m);
                universe.putIfAbsent(k, new CandidateKey(snap.peer(), m, "kompile-local", true));
            }
        }
        for (EvalTrackerStore.CategoryModelRanking rk : categoryRankings) {
            String k = key(rk.peer(), rk.model());
            universe.putIfAbsent(k, new CandidateKey(rk.peer(), rk.model(), rk.provider(), rk.localModel()));
        }
        if (universe.isEmpty()) {
            for (EvalTrackerStore.CategoryModelRanking rk : allCategoryRankings) {
                String k = key(rk.peer(), rk.model());
                universe.putIfAbsent(k, new CandidateKey(rk.peer(), rk.model(), rk.provider(), rk.localModel()));
            }
        }

        Set<String> allowedSet = normalizeSet(r.allowedPeers());
        Set<String> excludedSet = normalizeSet(r.excludedPeers());
        String prefModel = norm(r.preferredModel());
        String reqProvider = norm(r.requiredProvider());

        List<CandidateScore> viable = new ArrayList<>();
        List<RejectedCandidate> rejected = new ArrayList<>();

        for (CandidateKey cand : universe.values()) {
            String peer = cand.peer();
            String peerNorm = norm(peer);
            PeerResourceSnapshot.Snapshot snap = peersByName.get(peer);

            if (!allowedSet.isEmpty() && !allowedSet.contains(peerNorm)) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        "Peer not in allowedPeers filter"));
                continue;
            }
            if (excludedSet.contains(peerNorm)) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        "Peer excluded by excludedPeers filter"));
                continue;
            }
            if (r.localOnly() && !cand.localModel()) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        "Remote/cloud provider model excluded by localOnly=true"));
                continue;
            }
            if (!reqProvider.isEmpty() && !norm(cand.provider()).equals(reqProvider)) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        "Provider '" + cand.provider() + "' does not match requiredProvider '" + r.requiredProvider() + "'"));
                continue;
            }
            if (!prefModel.isEmpty() && !norm(cand.model()).contains(prefModel)) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        "Model does not match preferredModel '" + r.preferredModel() + "'"));
                continue;
            }
            if (snap == null || !snap.online()) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        "Peer is offline or unreachable"));
                continue;
            }
            // Remote local-model serving requires allowModels=true on that peer
            if (!"local".equalsIgnoreCase(peer) && cand.localModel() && !snap.allowModels()) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        "Remote peer has model serving disabled (--allow-models not enabled)"));
                continue;
            }
            if (r.minFreeVramMb() != null && r.minFreeVramMb() > 0 && snap.freeVramMb() < r.minFreeVramMb()) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        "Free VRAM " + snap.freeVramMb() + " MB < required " + r.minFreeVramMb() + " MB"));
                continue;
            }
            if (r.minFreeRamMb() != null && r.minFreeRamMb() > 0 && snap.ramFreeMb() < r.minFreeRamMb()) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        "Free RAM " + snap.ramFreeMb() + " MB < required " + r.minFreeRamMb() + " MB"));
                continue;
            }
            if (r.maxCpuLoad() != null && r.maxCpuLoad() > 0 && snap.cpuLoad() >= 0.0 && snap.cpuLoad() > r.maxCpuLoad()) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        String.format(Locale.ROOT, "CPU load %.0f%% > max %.0f%%", snap.cpuLoad() * 100.0, r.maxCpuLoad() * 100.0)));
                continue;
            }

            // Quality evidence resolution:
            // 1) Exact (peer, model) ranking in target category
            // 2) Same model evaluated in target category on another peer (transferable model quality)
            // 3) Same model evaluated in another/general category (discounted)
            // 4) Neutral unbenchmarked prior
            EvalTrackerStore.CategoryModelRanking rk = exactCatByPeerModel.get(key(peer, cand.model()));
            String evidenceSource;
            double qualityScore;
            double evalMean = 0.0;
            int samples = 0;
            double avgLatency = 0.0;
            double avgTokS = 0.0;

            if (rk != null) {
                evidenceSource = "category-eval";
                qualityScore = rk.confidenceAdjustedScore();
                evalMean = rk.meanScore();
                samples = rk.sampleCount();
                avgLatency = rk.avgLatencyMs();
                avgTokS = rk.avgTokensPerSec();
            } else {
                EvalTrackerStore.CategoryModelRanking crossPeerCat = bestCatByModel.get(norm(cand.model()));
                if (crossPeerCat != null) {
                    evidenceSource = "category-eval";
                    qualityScore = crossPeerCat.confidenceAdjustedScore();
                    evalMean = crossPeerCat.meanScore();
                    samples = crossPeerCat.sampleCount();
                    avgLatency = crossPeerCat.avgLatencyMs();
                    avgTokS = crossPeerCat.avgTokensPerSec();
                } else {
                    EvalTrackerStore.CategoryModelRanking generalRk = bestAnyByModel.get(norm(cand.model()));
                    if (generalRk != null) {
                        evidenceSource = "general-eval";
                        qualityScore = generalRk.confidenceAdjustedScore() * GENERAL_FALLBACK_DISCOUNT;
                        evalMean = generalRk.meanScore();
                        samples = generalRk.sampleCount();
                        avgLatency = generalRk.avgLatencyMs();
                        avgTokS = generalRk.avgTokensPerSec();
                    } else {
                        evidenceSource = "unbenchmarked";
                        qualityScore = UNBENCHMARKED_QUALITY_PRIOR;
                    }
                }
            }

            if (r.minQualityScore() != null && qualityScore < r.minQualityScore()) {
                rejected.add(new RejectedCandidate(peer, cand.model(), cand.provider(),
                        String.format(Locale.ROOT, "Quality score %.2f < required %.2f (%s)",
                                qualityScore, r.minQualityScore(), evidenceSource)));
                continue;
            }

            boolean warm = cand.localModel() && snap.isModelWarm(cand.model());
            double availabilityScore = snap.availabilityScore();
            double performanceScore = computePerformanceScore(avgTokS, avgLatency, warm);
            double composite = wQ * qualityScore + wA * availabilityScore + wP * performanceScore;

            String dispatchTarget = buildDispatchTarget(peer, cand.model(), cand.provider(), cand.localModel());
            String reason = buildReason(category, qualityScore, evidenceSource, samples, availabilityScore, snap, warm, avgTokS);

            viable.add(new CandidateScore(
                    peer, snap.hostname(), cand.model(), cand.provider(), cand.localModel(), warm,
                    dispatchTarget, round4(composite), round4(qualityScore), round4(availabilityScore),
                    round4(performanceScore), evidenceSource, samples, round4(evalMean),
                    round2(avgLatency), round2(avgTokS), snap.status(),
                    snap.freeVramMb(), snap.ramFreeMb(), snap.cpuLoad(), reason));
        }

        viable.sort(Comparator.comparingDouble(CandidateScore::compositeScore).reversed()
                .thenComparingDouble(CandidateScore::qualityScore).reversed()
                .thenComparingDouble(CandidateScore::availabilityScore).reversed()
                .thenComparing(CandidateScore::peer)
                .thenComparing(CandidateScore::model));

        int cap = r.maxCandidates() > 0 ? Math.min(r.maxCandidates(), 100) : 10;
        List<CandidateScore> trimmed = viable.size() > cap ? new ArrayList<>(viable.subList(0, cap)) : viable;
        CandidateScore recommended = trimmed.isEmpty() ? null : trimmed.get(0);

        return new ScheduleDecision(
                category,
                recommended,
                trimmed,
                rejected,
                peerResources == null ? List.of() : peerResources,
                peerErrors == null ? List.of() : peerErrors);
    }

    public static ObjectNode toJson(ScheduleDecision d) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.set("category", d.category().toJson(MAPPER));
        out.put("hasRecommendation", d.recommended() != null);
        if (d.recommended() != null) {
            out.set("recommended", candidateToJson(d.recommended()));
        }
        out.put("candidateCount", d.rankedCandidates().size());
        ArrayNode ranked = out.putArray("rankedCandidates");
        for (CandidateScore c : d.rankedCandidates()) {
            ranked.add(candidateToJson(c));
        }
        ArrayNode rej = out.putArray("rejectedCandidates");
        for (RejectedCandidate rc : d.rejectedCandidates()) {
            ObjectNode rn = rej.addObject();
            rn.put("peer", rc.peer());
            rn.put("model", rc.model());
            rn.put("provider", rc.provider());
            rn.put("reason", rc.reason());
        }
        ArrayNode peers = out.putArray("peerResources");
        for (PeerResourceSnapshot.Snapshot s : d.peerResources()) {
            peers.add(PeerResourceSnapshot.toJson(s, MAPPER));
        }
        if (!d.peerErrors().isEmpty()) {
            ArrayNode errs = out.putArray("peerErrors");
            d.peerErrors().forEach(errs::add);
        }
        return out;
    }

    private static ObjectNode candidateToJson(CandidateScore c) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("peer", c.peer());
        n.put("hostname", c.hostname());
        n.put("model", c.model());
        n.put("provider", c.provider());
        n.put("localModel", c.localModel());
        n.put("warmModel", c.warmModel());
        n.put("dispatchTarget", c.dispatchTarget());
        n.put("compositeScore", c.compositeScore());
        n.put("qualityScore", c.qualityScore());
        n.put("availabilityScore", c.availabilityScore());
        n.put("performanceScore", c.performanceScore());
        n.put("evidenceSource", c.evidenceSource());
        n.put("evalSampleCount", c.evalSampleCount());
        n.put("evalMeanScore", c.evalMeanScore());
        if (c.avgLatencyMs() > 0) n.put("avgLatencyMs", c.avgLatencyMs());
        if (c.avgTokensPerSec() > 0) n.put("avgTokensPerSec", c.avgTokensPerSec());
        n.put("peerStatus", c.peerStatus());
        n.put("peerFreeVramMb", c.peerFreeVramMb());
        n.put("peerFreeRamMb", c.peerFreeRamMb());
        n.put("peerCpuLoad", c.peerCpuLoad());
        n.put("reason", c.reason());
        return n;
    }

    private static double computePerformanceScore(double avgTokS, double avgLatencyMs, boolean warmModel) {
        double score = 0.50;
        if (avgTokS > 0.0) {
            // Saturating curve: 50 tok/s -> ~0.71, 100 tok/s -> ~0.83, 200 tok/s -> ~0.91
            score = avgTokS / (avgTokS + 20.0);
        } else if (avgLatencyMs > 0.0) {
            // Lower latency is better: 500ms -> 0.80, 2000ms -> 0.50, 8000ms -> 0.20
            score = 2000.0 / (avgLatencyMs + 2000.0);
        }
        if (warmModel) {
            score = Math.min(1.0, score + WARM_MODEL_BONUS);
        }
        return Math.max(0.0, Math.min(1.0, score));
    }

    private static String buildDispatchTarget(String peer, String model, String provider, boolean localModel) {
        if (localModel && !"local".equalsIgnoreCase(peer)) {
            return "peer://" + peer + "/" + model;
        }
        if (provider != null && !provider.isBlank()) {
            return provider + "/" + model;
        }
        return model;
    }

    private static String buildReason(
            EvalCategory category,
            double qualityScore,
            String evidenceSource,
            int samples,
            double availabilityScore,
            PeerResourceSnapshot.Snapshot snap,
            boolean warmModel,
            double avgTokS) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "%s quality %.0f%% (%s",
                category.id(), qualityScore * 100.0, evidenceSource));
        if (samples > 0) {
            sb.append(", n=").append(samples);
        }
        sb.append(")");
        sb.append(String.format(Locale.ROOT, ", peer %s (%s, avail %.0f%%",
                snap.peer(), snap.status(), availabilityScore * 100.0));
        if (snap.totalVramMb() > 0) {
            sb.append(", VRAM ").append(snap.freeVramMb()).append("/").append(snap.totalVramMb()).append("MB free");
        } else if (snap.ramTotalMb() > 0) {
            sb.append(", RAM ").append(snap.ramFreeMb()).append("/").append(snap.ramTotalMb()).append("MB free");
        }
        sb.append(")");
        if (warmModel) {
            sb.append(", model already warm");
        }
        if (avgTokS > 0.0) {
            sb.append(String.format(Locale.ROOT, ", %.1f tok/s", avgTokS));
        }
        return sb.toString();
    }

    private static Set<String> normalizeSet(List<String> list) {
        Set<String> out = new LinkedHashSet<>();
        if (list != null) {
            for (String s : list) {
                if (s != null && !s.isBlank()) out.add(norm(s));
            }
        }
        return out;
    }

    private static String key(String peer, String model) {
        return norm(peer) + "::" + norm(model);
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
