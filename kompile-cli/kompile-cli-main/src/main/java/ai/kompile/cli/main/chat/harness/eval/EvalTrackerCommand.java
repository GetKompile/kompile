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
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.sync.PeerEvalClient;
import ai.kompile.cli.main.sync.PeerTaskScheduler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * First-class native CLI subcommands under {@code kompile eval} for:
 * <ul>
 *   <li>{@code kompile eval categories} — browse canonical eval categories and top models across peers</li>
 *   <li>{@code kompile eval tracker} (and {@code tracker record}) — peer-accessible evals tracker &amp; browser</li>
 *   <li>{@code kompile eval leaderboard} — per-category model leaderboard across peers</li>
 *   <li>{@code kompile eval peers-resources} — live peer resource availability snapshot</li>
 *   <li>{@code kompile eval schedule} — peer-based task scheduler by type, resources &amp; best model</li>
 * </ul>
 */
public final class EvalTrackerCommand {

    private static final ObjectMapper PRETTY = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private EvalTrackerCommand() { }

    // ── kompile eval categories ───────────────────────────────────────────

    @CommandLine.Command(
            name = "categories",
            description = "List canonical eval categories, mapped suites, and top-ranked models across local and paired peers.",
            mixinStandardHelpOptions = true
    )
    public static class CategoriesCommand implements Callable<Integer> {
        @CommandLine.Option(names = "--peer", defaultValue = "all",
                description = "Peer scope: all (local + paired peers), local, or a specific peer name")
        String peer = "all";

        @CommandLine.Option(names = "--home", description = "Override Kompile home directory")
        Path home;

        @CommandLine.Option(names = "--working-dir", description = "Working directory")
        Path workingDir;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path h = home != null ? home : KompileHome.homeDirectory().toPath();
            Path wd = workingDir != null ? workingDir : Path.of(System.getProperty("user.dir", "."));
            ObjectNode out = PeerEvalClient.listCategories(h, wd, peer);
            if (json) {
                System.out.println(PRETTY.writeValueAsString(out));
            } else {
                System.out.printf("Eval Categories (scope=%s, records=%d, peers=%s)%n",
                        out.path("peerScope").asText("all"),
                        out.path("totalRecords").asInt(0),
                        out.path("peersQueried"));
                System.out.printf("%-16s %-34s %6s %7s %-26s %7s %s%n",
                        "CATEGORY", "LABEL", "SUITES", "RECORDS", "BEST MODEL", "SCORE", "PEER");
                for (JsonNode c : out.path("categories")) {
                    String bestModel = c.path("bestModel").asText("-");
                    String bestScore = c.has("bestScore")
                            ? String.format(Locale.ROOT, "%.1f%%", c.path("bestScore").asDouble() * 100.0)
                            : "-";
                    String bestPeer = c.path("bestPeer").asText("-");
                    System.out.printf("%-16s %-34s %6d %7d %-26s %7s %s%n",
                            c.path("id").asText(),
                            truncate(c.path("label").asText(), 34),
                            c.path("suiteCount").asInt(0),
                            c.path("recordCount").asInt(0),
                            truncate(bestModel, 26),
                            bestScore,
                            bestPeer);
                }
            }
            return 0;
        }
    }

    // ── kompile eval tracker ──────────────────────────────────────────────

    @CommandLine.Command(
            name = "tracker",
            description = "Browse tracked eval runs across local and paired peers, or record a new eval result.",
            subcommands = { RecordCommand.class },
            mixinStandardHelpOptions = true
    )
    public static class TrackerCommand implements Callable<Integer> {
        @CommandLine.Option(names = "--peer", defaultValue = "all",
                description = "Peer scope: all (local + paired peers), local, or a specific peer name")
        String peer = "all";

        @CommandLine.Option(names = "--category", description = "Filter by canonical eval category (coding, reasoning, grounding, long-context, memory, computer-use, structured-data, multilingual, throughput, general)")
        String category;

        @CommandLine.Option(names = "--family", description = "Filter by eval family")
        String family;

        @CommandLine.Option(names = "--suite", description = "Filter by suite ID substring")
        String suite;

        @CommandLine.Option(names = "--model", description = "Filter by model substring")
        String model;

        @CommandLine.Option(names = "--provider", description = "Filter by provider substring")
        String provider;

        @CommandLine.Option(names = "--source", description = "Filter by record source (manual, builtin-report, eval-suite, performance-harness)")
        String source;

        @CommandLine.Option(names = "--query", description = "Free-text search query")
        String query;

        @CommandLine.Option(names = "--min-score", description = "Minimum normalized score [0.0..1.0]")
        Double minScore;

        @CommandLine.Option(names = "--sort", defaultValue = "recent",
                description = "Sort order: recent | score | latency | throughput")
        String sort = "recent";

        @CommandLine.Option(names = "--limit", defaultValue = "50", description = "Maximum records to return")
        int limit = 50;

        @CommandLine.Option(names = "--offset", defaultValue = "0", description = "Pagination offset")
        int offset = 0;

        @CommandLine.Option(names = "--home", description = "Override Kompile home directory")
        Path home;

        @CommandLine.Option(names = "--working-dir", description = "Working directory")
        Path workingDir;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path h = home != null ? home : KompileHome.homeDirectory().toPath();
            Path wd = workingDir != null ? workingDir : Path.of(System.getProperty("user.dir", "."));
            EvalTrackerStore.QueryFilter filter = new EvalTrackerStore.QueryFilter(
                    category, family, suite, model, provider, null, source, query, minScore, sort, limit, offset);
            ObjectNode out = PeerEvalClient.browseTracker(h, wd, peer, filter);
            if (json) {
                System.out.println(PRETTY.writeValueAsString(out));
            } else {
                System.out.printf("Eval Tracker (scope=%s, showing %d/%d, peers=%s)%n",
                        out.path("peerScope").asText("all"),
                        out.path("returned").asInt(0),
                        out.path("total").asInt(0),
                        out.path("peersQueried"));
                System.out.printf("%-14s %-15s %-26s %-14s %7s %8s %-18s %s%n",
                        "PEER", "CATEGORY", "MODEL", "PROVIDER", "SCORE", "CASES", "SUITE", "RECORDED");
                for (JsonNode r : out.path("records")) {
                    System.out.printf("%-14s %-15s %-26s %-14s %6.1f%% %3d/%-4d %-18s %s%n",
                            truncate(r.path("peer").asText("local"), 14),
                            truncate(r.path("category").asText(), 15),
                            truncate(r.path("model").asText(), 26),
                            truncate(r.path("provider").asText(), 14),
                            r.path("score").asDouble(0.0) * 100.0,
                            r.path("passedCases").asInt(0),
                            r.path("totalCases").asInt(0),
                            truncate(r.path("suiteId").asText(), 18),
                            truncate(r.path("recordedAt").asText(), 19));
                }
            }
            return 0;
        }
    }

    @CommandLine.Command(
            name = "record",
            description = "Record an evaluation result into the local peer-accessible eval tracker.",
            mixinStandardHelpOptions = true
    )
    public static class RecordCommand implements Callable<Integer> {
        @CommandLine.Option(names = "--category", required = true,
                description = "Category or task type (coding, reasoning, grounding, long-context, memory, computer-use, structured-data, multilingual, throughput, general)")
        String category;

        @CommandLine.Option(names = "--model", required = true, description = "Model identifier")
        String model;

        @CommandLine.Option(names = "--score", required = true, description = "Normalized score [0.0..1.0] or percentage [0..100]")
        double score;

        @CommandLine.Option(names = "--provider", defaultValue = "", description = "Provider name (e.g. kompile-serving, anthropic, openai)")
        String provider = "";

        @CommandLine.Option(names = "--suite", defaultValue = "custom", description = "Suite ID or name")
        String suite = "custom";

        @CommandLine.Option(names = "--family", defaultValue = "custom", description = "Eval family")
        String family = "custom";

        @CommandLine.Option(names = "--arm", defaultValue = "default", description = "Eval arm")
        String arm = "default";

        @CommandLine.Option(names = "--metric", defaultValue = "score", description = "Primary metric name")
        String metric = "score";

        @CommandLine.Option(names = "--passed", defaultValue = "0", description = "Passed cases count")
        int passed;

        @CommandLine.Option(names = "--total", defaultValue = "0", description = "Total cases count")
        int total;

        @CommandLine.Option(names = "--errors", defaultValue = "0", description = "Error count")
        int errors;

        @CommandLine.Option(names = "--latency-ms", defaultValue = "0", description = "Median latency in ms")
        double latencyMs;

        @CommandLine.Option(names = "--tok-per-sec", defaultValue = "0", description = "Throughput in tokens/sec")
        double tokensPerSec;

        @CommandLine.Option(names = "--cost-per-1m", description = "Cost per 1M valid tokens (USD)")
        Double costPer1M;

        @CommandLine.Option(names = "--local", description = "Mark model as locally hosted on this peer")
        boolean localModel;

        @CommandLine.Option(names = "--report-id", description = "Optional associated report ID")
        String reportId;

        @CommandLine.Option(names = "--tag", split = ",", description = "Optional comma-separated tags")
        List<String> tags;

        @CommandLine.Option(names = "--home", description = "Override Kompile home directory")
        Path home;

        @CommandLine.Option(names = "--working-dir", description = "Working directory")
        Path workingDir;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path h = home != null ? home : KompileHome.homeDirectory().toPath();
            Path wd = workingDir != null ? workingDir : Path.of(System.getProperty("user.dir", "."));
            EvalTrackerStore store = new EvalTrackerStore(h, wd);
            EvalTrackerStore.TrackedEvalRecord rec = new EvalTrackerStore.TrackedEvalRecord();
            rec.source = "manual";
            rec.category = category;
            rec.family = family;
            rec.suiteId = suite;
            rec.arm = arm;
            rec.model = model;
            rec.provider = provider;
            rec.localModel = localModel;
            rec.score = score;
            rec.primaryMetricName = metric;
            rec.primaryMetricRaw = score;
            rec.passedCases = passed;
            rec.totalCases = total;
            rec.errorCount = errors;
            rec.latencyP50Ms = latencyMs;
            rec.tokensPerSec = tokensPerSec;
            rec.costPer1MTokensUsd = costPer1M;
            rec.reportId = reportId;
            if (tags != null) {
                rec.tags.addAll(tags);
            }
            EvalTrackerStore.TrackedEvalRecord saved = store.record(rec);
            ObjectNode out = PRETTY.createObjectNode();
            out.put("ok", true);
            out.set("record", EvalTrackerStore.recordToJson(saved, PRETTY));
            if (json) {
                System.out.println(PRETTY.writeValueAsString(out));
            } else {
                System.out.printf("Recorded eval %s: [%s] %s (%s) score=%.1f%%%n",
                        saved.recordId, saved.category, saved.model, saved.provider, saved.score * 100.0);
            }
            return 0;
        }
    }

    // ── kompile eval leaderboard ──────────────────────────────────────────

    @CommandLine.Command(
            name = "leaderboard",
            description = "Show aggregated per-category model rankings across local and paired peers.",
            mixinStandardHelpOptions = true
    )
    public static class LeaderboardCommand implements Callable<Integer> {
        @CommandLine.Option(names = "--category", description = "Filter by eval category (omit or 'all' for all categories)")
        String category;

        @CommandLine.Option(names = "--peer", defaultValue = "all",
                description = "Peer scope: all (local + paired peers), local, or a specific peer name")
        String peer = "all";

        @CommandLine.Option(names = "--limit", defaultValue = "30", description = "Maximum rankings to return")
        int limit = 30;

        @CommandLine.Option(names = "--home", description = "Override Kompile home directory")
        Path home;

        @CommandLine.Option(names = "--working-dir", description = "Working directory")
        Path workingDir;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path h = home != null ? home : KompileHome.homeDirectory().toPath();
            Path wd = workingDir != null ? workingDir : Path.of(System.getProperty("user.dir", "."));
            ObjectNode out = PeerEvalClient.leaderboard(h, wd, category, peer, limit);
            if (json) {
                System.out.println(PRETTY.writeValueAsString(out));
            } else {
                System.out.printf("Eval Leaderboard (category=%s, scope=%s, count=%d)%n",
                        category == null || category.isBlank() ? "all" : category,
                        out.path("peerScope").asText("all"),
                        out.path("count").asInt(0));
                System.out.printf("%-4s %-15s %-26s %-14s %-14s %7s %7s %7s %8s%n",
                        "RANK", "CATEGORY", "MODEL", "PROVIDER", "PEER", "MEAN", "ADJ", "SAMPLES", "TOK/S");
                int rank = 1;
                for (JsonNode r : out.path("rankings")) {
                    System.out.printf("%-4d %-15s %-26s %-14s %-14s %6.1f%% %6.1f%% %7d %8.1f%n",
                            rank++,
                            truncate(r.path("category").asText(), 15),
                            truncate(r.path("model").asText(), 26),
                            truncate(r.path("provider").asText(), 14),
                            truncate(r.path("peer").asText(), 14),
                            r.path("meanScore").asDouble(0.0) * 100.0,
                            r.path("confidenceAdjustedScore").asDouble(0.0) * 100.0,
                            r.path("sampleCount").asInt(0),
                            r.path("avgTokensPerSec").asDouble(0.0));
                }
            }
            return 0;
        }
    }

    // ── kompile eval peers-resources ──────────────────────────────────────

    @CommandLine.Command(
            name = "peers-resources",
            aliases = {"resources"},
            description = "Inspect live compute resource availability (CPU, RAM, GPU VRAM, active workloads, models) across local and paired peers.",
            mixinStandardHelpOptions = true
    )
    public static class PeerResourcesCommand implements Callable<Integer> {
        @CommandLine.Option(names = "--peer", defaultValue = "all",
                description = "Peer scope: all (local + paired peers), local, or a specific peer name")
        String peer = "all";

        @CommandLine.Option(names = "--home", description = "Override Kompile home directory")
        Path home;

        @CommandLine.Option(names = "--working-dir", description = "Working directory")
        Path workingDir;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path h = home != null ? home : KompileHome.homeDirectory().toPath();
            Path wd = workingDir != null ? workingDir : Path.of(System.getProperty("user.dir", "."));
            CoordinationStateManager coord = CoordinationStateManager.forCli(wd, "eval-resources", PRETTY);
            PeerEvalClient.FederatedResourcesResult res;
            try {
                res = PeerEvalClient.probeAllResources(h, wd, coord, peer);
            } finally {
                coord.closeLocalResources();
            }
            ObjectNode out = PeerEvalClient.resourcesToJson(res);
            if (json) {
                System.out.println(PRETTY.writeValueAsString(out));
            } else {
                System.out.printf("Peer Resources (%d/%d online)%n",
                        out.path("onlineCount").asInt(0), out.path("peerCount").asInt(0));
                System.out.printf("%-16s %-10s %6s %7s %14s %14s %6s %s%n",
                        "PEER", "STATUS", "AVAIL", "CPU%", "RAM FREE/TOT", "VRAM FREE/TOT", "MODELS", "HOSTNAME");
                for (JsonNode p : out.path("peers")) {
                    double cpu = p.path("cpuLoad").asDouble(-1.0);
                    String cpuStr = cpu >= 0 ? String.format(Locale.ROOT, "%.0f%%", cpu * 100.0) : "-";
                    String ramStr = p.path("ramTotalMb").asLong(0) > 0
                            ? p.path("ramFreeMb").asLong(0) + "/" + p.path("ramTotalMb").asLong(0) + "M" : "-";
                    String vramStr = p.path("totalVramMb").asLong(0) > 0
                            ? p.path("freeVramMb").asLong(0) + "/" + p.path("totalVramMb").asLong(0) + "M" : "-";
                    int modelCount = p.path("runningModels").size() + p.path("installedModels").size();
                    System.out.printf("%-16s %-10s %5.0f%% %7s %14s %14s %6d %s%n",
                            truncate(p.path("peer").asText(), 16),
                            p.path("status").asText("offline"),
                            p.path("availabilityScore").asDouble(0.0) * 100.0,
                            cpuStr, ramStr, vramStr, modelCount,
                            p.path("hostname").asText(""));
                }
            }
            return 0;
        }
    }

    // ── kompile eval schedule ─────────────────────────────────────────────

    @CommandLine.Command(
            name = "schedule",
            description = "Select the best peer and model for a task type given live resource availability and federated eval scores.",
            mixinStandardHelpOptions = true
    )
    public static class ScheduleCommand implements Callable<Integer> {
        @CommandLine.Option(names = {"--task-type", "--category"}, required = true,
                description = "Task type or eval category (e.g. coding, reasoning, grounding, long-context, memory, computer-use, structured-data, throughput)")
        String taskType;

        @CommandLine.Option(names = "--local-only", description = "Restrict candidates to locally hosted models on local/paired peers")
        boolean localOnly;

        @CommandLine.Option(names = "--model", description = "Optional preferred model substring filter")
        String preferredModel;

        @CommandLine.Option(names = "--provider", description = "Optional required provider filter")
        String requiredProvider;

        @CommandLine.Option(names = "--peer", split = ",", description = "Optional comma-separated allowed peer names")
        List<String> allowedPeers;

        @CommandLine.Option(names = "--exclude-peer", split = ",", description = "Optional comma-separated excluded peer names")
        List<String> excludedPeers;

        @CommandLine.Option(names = "--min-score", description = "Minimum quality score [0.0..1.0]")
        Double minQualityScore;

        @CommandLine.Option(names = "--min-vram-mb", description = "Minimum free GPU VRAM in MB")
        Long minFreeVramMb;

        @CommandLine.Option(names = "--min-ram-mb", description = "Minimum free host RAM in MB")
        Long minFreeRamMb;

        @CommandLine.Option(names = "--max-cpu-load", description = "Maximum CPU load [0.0..1.0]")
        Double maxCpuLoad;

        @CommandLine.Option(names = "--weight-quality", description = "Quality weight (default 0.55)")
        Double weightQuality;

        @CommandLine.Option(names = "--weight-availability", description = "Resource availability weight (default 0.30)")
        Double weightAvailability;

        @CommandLine.Option(names = "--weight-performance", description = "Performance/warmth weight (default 0.15)")
        Double weightPerformance;

        @CommandLine.Option(names = "--limit", defaultValue = "10", description = "Max ranked candidates to display")
        int limit = 10;

        @CommandLine.Option(names = "--home", description = "Override Kompile home directory")
        Path home;

        @CommandLine.Option(names = "--working-dir", description = "Working directory")
        Path workingDir;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path h = home != null ? home : KompileHome.homeDirectory().toPath();
            Path wd = workingDir != null ? workingDir : Path.of(System.getProperty("user.dir", "."));
            CoordinationStateManager coord = CoordinationStateManager.forCli(wd, "eval-schedule", PRETTY);
            PeerTaskScheduler.ScheduleDecision decision;
            try {
                PeerTaskScheduler.ScheduleRequest req = new PeerTaskScheduler.ScheduleRequest(
                        taskType, localOnly, preferredModel, requiredProvider,
                        allowedPeers == null ? List.of() : allowedPeers,
                        excludedPeers == null ? List.of() : excludedPeers,
                        minQualityScore, minFreeVramMb, minFreeRamMb, maxCpuLoad,
                        weightQuality, weightAvailability, weightPerformance, limit);
                decision = PeerTaskScheduler.schedule(h, wd, coord, req);
            } finally {
                coord.closeLocalResources();
            }
            ObjectNode out = PeerTaskScheduler.toJson(decision);
            if (json) {
                System.out.println(PRETTY.writeValueAsString(out));
            } else {
                System.out.printf("Task Schedule Decision — Category: %s (%s)%n",
                        decision.category().id(), decision.category().label());
                if (decision.recommended() == null) {
                    System.out.println("No eligible peer/model candidate matched the requested constraints.");
                } else {
                    var rec = decision.recommended();
                    System.out.printf("Recommended: peer=%s  model=%s  provider=%s  target=%s%n",
                            rec.peer(), rec.model(), rec.provider(), rec.dispatchTarget());
                    System.out.printf("  Composite: %.1f%% (quality=%.1f%%, avail=%.1f%%, perf=%.1f%%) — %s%n",
                            rec.compositeScore() * 100.0,
                            rec.qualityScore() * 100.0,
                            rec.availabilityScore() * 100.0,
                            rec.performanceScore() * 100.0,
                            rec.reason());
                }
                if (!decision.rankedCandidates().isEmpty()) {
                    System.out.println();
                    System.out.printf("%-4s %-14s %-26s %-14s %7s %7s %7s %7s %s%n",
                            "RANK", "PEER", "MODEL", "PROVIDER", "TOTAL", "QUAL", "AVAIL", "PERF", "EVIDENCE");
                    int rank = 1;
                    for (var c : decision.rankedCandidates()) {
                        System.out.printf("%-4d %-14s %-26s %-14s %6.1f%% %6.1f%% %6.1f%% %6.1f%% %s%n",
                                rank++,
                                truncate(c.peer(), 14),
                                truncate(c.model(), 26),
                                truncate(c.provider(), 14),
                                c.compositeScore() * 100.0,
                                c.qualityScore() * 100.0,
                                c.availabilityScore() * 100.0,
                                c.performanceScore() * 100.0,
                                c.evidenceSource());
                    }
                }
            }
            return 0;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + "…";
    }
}
