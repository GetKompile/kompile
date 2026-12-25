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

import ai.kompile.cli.common.agent.acp.AcpClientHandlers;
import ai.kompile.cli.common.agent.acp.AcpClientSession;
import ai.kompile.cli.common.agent.acp.AcpEvent;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Pure-Java chat tokens-per-second (tok/s) and serving-latency benchmark suite covering
 * Kompile chat itself ({@code kompile acp}) across every remote and local provider as well as
 * direct streaming SSE provider APIs ({@code direct-api}) for harness-overhead A/B measurement.
 *
 * <p>Implements four canonical serving workloads with strict cost/token guardrails
 * ({@code --plan-only}, {@code --max-tokens}, {@code --max-cost-usd}):</p>
 * <ol>
 *   <li>{@code chat-speed} — interactive decode tok/s, TTFT, TTFAT (first non-thought token),
 *       TPOT, and ITL p50/p95/p99 jitter across 5 representative chat prompt archetypes.</li>
 *   <li>{@code chat-prefill} — prompt-length prefill TTFT and effective prefill tok/s sweep
 *       (e.g. 512, 2048, 8192 tokens).</li>
 *   <li>{@code chat-cache} — multi-turn shared-prefix prompt-cache hit ratio and cold-vs-warm
 *       TTFT speedup within a single session.</li>
 *   <li>{@code chat-concurrency} — parallel session throughput, per-user tok/s, and interactive
 *       SLO goodput across configurable concurrency levels.</li>
 * </ol>
 */
public final class ChatThroughputBenchmarkRunner {

    private static final ObjectMapper OM = new ObjectMapper();
    private static final double CHARS_PER_TOKEN_ESTIMATE = 4.0;

    private ChatThroughputBenchmarkRunner() { }

    public record ChatMessage(String role, String content) { }

    public record StreamRequest(
            String caseId,
            String category,
            List<ChatMessage> messages,
            String systemPrompt,
            boolean cacheSystemPrompt,
            int maxTokens,
            boolean preserveSession) { }

    public record StreamSample(
            String caseId,
            String category,
            int concurrency,
            long promptChars,
            long inputTokens,
            long outputTokens,
            long thoughtTokens,
            long cacheReadTokens,
            long cacheWriteTokens,
            boolean tokenCountsEstimated,
            double ttftMs,
            double ttfatMs,
            double totalMs,
            double decodeMs,
            double outputTokPerSec,
            double prefillTokPerSec,
            double tpotMs,
            double itlP50Ms,
            double itlP95Ms,
            double itlP99Ms,
            int chunks,
            String text,
            String error) {

        public boolean isError() {
            return error != null && !error.isBlank();
        }
    }

    /** Streaming client abstraction supporting Kompile chat (ACP) and direct remote/local SSE APIs. */
    public interface StreamingChatClient extends AutoCloseable {
        StreamSample stream(StreamRequest request) throws IOException;

        @Override
        default void close() { }
    }

    public record Config(
            String suite,
            int limit,
            int warmup,
            int maxTokens,
            List<Integer> promptTokenBuckets,
            List<Integer> concurrencyLevels,
            int cacheWarmTurns,
            double sloTtftMs,
            double sloTpotMs,
            double maxCostUsd,
            double inputPricePer1M,
            double outputPricePer1M,
            boolean planOnly) {

        public static Config defaults(String suite) {
            String norm = normalizeSuite(suite);
            return new Config(
                    norm,
                    "chat-speed".equals(norm) ? 5 : 0,
                    1,
                    "chat-prefill".equals(norm) ? 64
                            : ("chat-concurrency".equals(norm) ? 128 : 256),
                    List.of(512, 2048, 8192),
                    List.of(1, 2, 4),
                    3,
                    2000.0,
                    50.0,
                    0.0,
                    0.0,
                    0.0,
                    false);
        }
    }

    public record BudgetPlan(
            String suite,
            int armCount,
            int requestsPerArm,
            int warmupPerArm,
            long estimatedInputTokensPerArm,
            long maxOutputTokensPerArm,
            long totalEstimatedInputTokens,
            long totalMaxOutputTokens,
            Double estimatedMaxCostUsd) {

        public String renderText() {
            StringBuilder sb = new StringBuilder();
            sb.append("# Chat Throughput Benchmark Plan (Dry Run — Zero Requests Sent)\n\n");
            sb.append("- Suite: `").append(suite).append("`\n");
            sb.append("- Arms: ").append(armCount).append('\n');
            sb.append("- Requests per arm: ").append(requestsPerArm)
                    .append(" (+ ").append(warmupPerArm).append(" warmup)\n");
            sb.append("- Estimated input tokens per arm: ~").append(estimatedInputTokensPerArm).append('\n');
            sb.append("- Max output tokens per arm: <= ").append(maxOutputTokensPerArm).append('\n');
            sb.append("- Total estimated input tokens (all arms): ~").append(totalEstimatedInputTokens).append('\n');
            sb.append("- Total max output tokens (all arms): <= ").append(totalMaxOutputTokens).append('\n');
            if (estimatedMaxCostUsd != null) {
                sb.append(String.format(Locale.US, "- Estimated worst-case cost ceiling: $%.4f USD%n",
                        estimatedMaxCostUsd));
            } else {
                sb.append("- Estimated worst-case cost ceiling: (pass --input-price-per-1m and --output-price-per-1m to compute USD)\n");
            }
            return sb.toString();
        }
    }

    public static String normalizeSuite(String raw) {
        if (raw == null || raw.isBlank()) return "chat-speed";
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "chat-speed", "tok-s", "tps", "throughput", "chat-tps" -> "chat-speed";
            case "chat-prefill", "prefill", "pp" -> "chat-prefill";
            case "chat-cache", "prompt-cache", "kv-cache" -> "chat-cache";
            case "chat-concurrency", "concurrency", "goodput" -> "chat-concurrency";
            default -> raw.trim().toLowerCase(Locale.ROOT);
        };
    }

    // ── Prompt Builders (Deterministic, Zero External Downloads) ───────────

    public static List<StreamRequest> buildRequests(Config cfg) {
        String suite = normalizeSuite(cfg.suite());
        int maxTok = Math.max(16, cfg.maxTokens());
        return switch (suite) {
            case "chat-prefill" -> buildPrefillRequests(cfg.promptTokenBuckets(), maxTok);
            case "chat-cache" -> buildCacheRequests(Math.max(1, cfg.cacheWarmTurns()), maxTok);
            case "chat-concurrency" -> buildConcurrencyRequests(maxTok);
            default -> buildSpeedRequests(cfg.limit() > 0 ? cfg.limit() : 5, maxTok);
        };
    }

    private static List<StreamRequest> buildSpeedRequests(int limit, int maxTokens) {
        List<StreamRequest> all = List.of(
                new StreamRequest("speed_short_qa", "short_qa",
                        List.of(new ChatMessage("user",
                                "Explain the difference between TTFT, TPOT, and inter-token latency (ITL) in LLM serving in 5 concise bullet points.")),
                        null, false, maxTokens, false),
                new StreamRequest("speed_java_code", "code_gen",
                        List.of(new ChatMessage("user",
                                "Write a thread-safe Java 17 bounded ring buffer supporting offer(T), poll(), and size() without external libraries.")),
                        null, false, maxTokens, false),
                new StreamRequest("speed_json_schema", "structured_json",
                        List.of(new ChatMessage("user",
                                "Output a valid JSON array of 6 synthetic warehouse SKU records with keys sku, region, on_hand, safety_min, and unit_cost_usd. JSON only.")),
                        null, false, maxTokens, false),
                new StreamRequest("speed_architecture", "explanation",
                        List.of(new ChatMessage("user",
                                "Compare B-tree indexes vs LSM-tree storage engines for write-heavy telemetry workloads across write amplification, read latency, and compaction.")),
                        null, false, maxTokens, false),
                new StreamRequest("speed_debug_plan", "reasoning",
                        List.of(new ChatMessage("user",
                                "A streaming HTTP client shows 90 tok/s average throughput but p99 inter-token latency of 1,400ms. List the 4 most likely causes and how to isolate each.")),
                        null, false, maxTokens, false)
        );
        return all.subList(0, Math.min(all.size(), Math.max(1, limit)));
    }

    private static List<StreamRequest> buildPrefillRequests(List<Integer> buckets, int maxTokens) {
        List<Integer> effective = (buckets == null || buckets.isEmpty()) ? List.of(512, 2048, 8192) : buckets;
        List<StreamRequest> out = new ArrayList<>();
        for (int targetTokens : effective) {
            int clamped = Math.max(128, targetTokens);
            String filler = buildDeterministicContext(clamped);
            String prompt = filler + "\n\nQuestion: State the exact verification code listed in the final section and summarize the primary latency metric in two sentences.";
            out.add(new StreamRequest("prefill_" + clamped + "t", "prefill_" + clamped,
                    List.of(new ChatMessage("user", prompt)),
                    null, false, maxTokens, false));
        }
        return out;
    }

    private static List<StreamRequest> buildCacheRequests(int warmTurns, int maxTokens) {
        String sharedSystem = "You are a concise systems architect referencing the technical specification below.\n\n"
                + buildDeterministicContext(2048);
        List<String> turnPrompts = List.of(
                "Turn 1 (cold): What is the verification code in the final section and what port does shard-04 use?",
                "Turn 2 (warm): List the retention policy and replication factor described in section 3.",
                "Turn 3 (warm): Compare the retry backoff parameters between section 1 and section 2.",
                "Turn 4 (warm): Summarize all operational SLO thresholds in a single 3-bullet checklist.",
                "Turn 5 (warm): Which shard handles failover routing according to the specification?"
        );
        int totalTurns = Math.min(turnPrompts.size(), 1 + Math.max(1, warmTurns));
        List<StreamRequest> out = new ArrayList<>(totalTurns);
        for (int i = 0; i < totalTurns; i++) {
            String cat = (i == 0) ? "cache_cold" : "cache_warm";
            out.add(new StreamRequest("cache_turn_" + (i + 1), cat,
                    List.of(new ChatMessage("user", turnPrompts.get(i))),
                    sharedSystem, true, maxTokens, true));
        }
        return out;
    }

    private static List<StreamRequest> buildConcurrencyRequests(int maxTokens) {
        return List.of(new StreamRequest("conc_interactive_chat", "concurrency",
                List.of(new ChatMessage("user",
                        "Provide a concise 4-point checklist for debugging high p95 latency in an HTTP streaming chat proxy.")),
                null, false, maxTokens, false));
    }

    static String buildDeterministicContext(int targetTokens) {
        int targetChars = (int) Math.round(targetTokens * CHARS_PER_TOKEN_ESTIMATE);
        StringBuilder sb = new StringBuilder(targetChars + 256);
        int section = 1;
        while (sb.length() < targetChars - 160) {
            sb.append("## Section ").append(section).append(" — Service Shard-")
                    .append(String.format(Locale.ROOT, "%02d", section % 16))
                    .append("\nPort: ").append(8100 + (section % 16))
                    .append(" | ReplicationFactor: 3 | RetentionDays: ").append(14 + (section % 30))
                    .append(" | RetryBackoffMs: ").append(50 * ((section % 4) + 1))
                    .append(" | PrimaryMetric: TTFT_p95_ms <= 2000, TPOT_p95_ms <= 50.\n")
                    .append("Operational notes: Stream SSE chunks immediately without line buffering, ")
                    .append("track input/output/cache_read tokens per turn, and keep prefix bytes deterministic ")
                    .append("so downstream KV caches achieve high prefix hit ratios across turns.\n\n");
            section++;
        }
        sb.append("## Final Section — Verification\nVerificationCode: KOMPILE-TOK-BENCH-")
                .append(targetTokens).append("\n");
        return sb.toString();
    }

    // ── Budget Planner (Zero-Call Cost Estimator) ──────────────────────────

    public static BudgetPlan planBudget(Config cfg, int armCount) {
        List<StreamRequest> reqs = buildRequests(cfg);
        int arms = Math.max(1, armCount);
        String suite = normalizeSuite(cfg.suite());
        int warmup = "chat-cache".equals(suite) ? 0 : Math.max(0, cfg.warmup());

        int reqsPerArm;
        long estInputPerArm = 0L;
        long maxOutPerArm = 0L;
        if ("chat-concurrency".equals(suite)) {
            List<Integer> levels = (cfg.concurrencyLevels() == null || cfg.concurrencyLevels().isEmpty())
                    ? List.of(1, 2, 4) : cfg.concurrencyLevels();
            int totalParallelReqs = levels.stream().mapToInt(c -> Math.max(1, c)).sum();
            reqsPerArm = totalParallelReqs;
            StreamRequest template = reqs.get(0);
            long oneIn = estimateRequestInputTokens(template);
            estInputPerArm = oneIn * (totalParallelReqs + warmup);
            maxOutPerArm = (long) template.maxTokens() * (totalParallelReqs + warmup);
        } else {
            reqsPerArm = reqs.size();
            long runningHistoryTokens = 0L;
            for (StreamRequest r : reqs) {
                long turnIn = estimateRequestInputTokens(r) + (r.preserveSession() ? runningHistoryTokens : 0L);
                estInputPerArm += turnIn;
                maxOutPerArm += r.maxTokens();
                if (r.preserveSession()) {
                    runningHistoryTokens += estimateMessagesTokens(r.messages()) + r.maxTokens();
                }
            }
            if (warmup > 0 && !reqs.isEmpty()) {
                estInputPerArm += estimateRequestInputTokens(reqs.get(0)) * warmup;
                maxOutPerArm += (long) reqs.get(0).maxTokens() * warmup;
            }
        }

        long totalIn = estInputPerArm * arms;
        long totalOut = maxOutPerArm * arms;
        Double estCost = null;
        if (cfg.inputPricePer1M() > 0.0 || cfg.outputPricePer1M() > 0.0) {
            estCost = (totalIn / 1_000_000.0) * Math.max(0.0, cfg.inputPricePer1M())
                    + (totalOut / 1_000_000.0) * Math.max(0.0, cfg.outputPricePer1M());
        }
        return new BudgetPlan(suite, arms, reqsPerArm, warmup,
                estInputPerArm, maxOutPerArm, totalIn, totalOut, estCost);
    }

    private static long estimateRequestInputTokens(StreamRequest r) {
        long chars = r.systemPrompt() == null ? 0 : r.systemPrompt().length();
        for (ChatMessage m : r.messages()) {
            if (m.content() != null) chars += m.content().length();
        }
        return Math.max(1L, Math.round(chars / CHARS_PER_TOKEN_ESTIMATE));
    }

    private static long estimateMessagesTokens(List<ChatMessage> msgs) {
        long chars = 0;
        for (ChatMessage m : msgs) {
            if (m.content() != null) chars += m.content().length();
        }
        return Math.max(1L, Math.round(chars / CHARS_PER_TOKEN_ESTIMATE));
    }

    // ── Execution Engine ───────────────────────────────────────────────────

    public static BenchmarkComparisonReport.ComparisonDocument run(
            Config cfg,
            Map<String, Supplier<StreamingChatClient>> armFactories,
            String preferredBaseline,
            Path outDir,
            String jobName) throws IOException {
        if (armFactories == null || armFactories.isEmpty()) {
            throw new IllegalArgumentException("At least one chat arm is required");
        }
        String suite = normalizeSuite(cfg.suite());
        if (cfg.planOnly()) {
            BudgetPlan plan = planBudget(cfg, armFactories.size());
            System.out.println(plan.renderText());
            List<BenchmarkComparisonReport.ArmReport> emptyReports = new ArrayList<>();
            for (String arm : armFactories.keySet()) {
                emptyReports.add(new BenchmarkComparisonReport.ArmReport(
                        arm, suite, 0, 0, 0.0, "output_tok_per_s",
                        Map.of("planned_requests", (double) plan.requestsPerArm()), Map.of()));
            }
            return BenchmarkComparisonReport.compare(suite, emptyReports, preferredBaseline);
        }

        Files.createDirectories(outDir);
        List<StreamRequest> requests = buildRequests(cfg);
        Map<String, List<StreamSample>> samplesByArm = new LinkedHashMap<>();
        List<BenchmarkComparisonReport.ArmReport> armReports = new ArrayList<>();
        double cumulativeCostUsd = 0.0;
        boolean budgetExhausted = false;

        for (var entry : armFactories.entrySet()) {
            String armName = entry.getKey();
            Supplier<StreamingChatClient> factory = entry.getValue();
            List<StreamSample> armSamples = new ArrayList<>();
            double armWallClockSec = 0.0;

            if ("chat-concurrency".equals(suite)) {
                List<Integer> levels = (cfg.concurrencyLevels() == null || cfg.concurrencyLevels().isEmpty())
                        ? List.of(1, 2, 4) : cfg.concurrencyLevels();
                StreamRequest template = requests.get(0);
                // Warmup single request
                if (cfg.warmup() > 0 && !budgetExhausted) {
                    try (StreamingChatClient warm = factory.get()) {
                        StreamSample w = safeStream(warm, template, 1);
                        cumulativeCostUsd += sampleCostUsd(w, cfg);
                    }
                }
                for (int c : levels) {
                    int conc = Math.max(1, c);
                    if (cfg.maxCostUsd() > 0.0 && cumulativeCostUsd >= cfg.maxCostUsd()) {
                        budgetExhausted = true;
                        break;
                    }
                    long batchStart = System.nanoTime();
                    List<StreamSample> levelSamples = runConcurrentLevel(factory, template, conc);
                    armWallClockSec += (System.nanoTime() - batchStart) / 1_000_000_000.0;
                    for (StreamSample s : levelSamples) {
                        armSamples.add(s);
                        cumulativeCostUsd += sampleCostUsd(s, cfg);
                    }
                }
            } else {
                try (StreamingChatClient client = factory.get()) {
                    int warmupCount = "chat-cache".equals(suite) ? 0 : Math.max(0, cfg.warmup());
                    for (int w = 0; w < warmupCount && !requests.isEmpty(); w++) {
                        if (cfg.maxCostUsd() > 0.0 && cumulativeCostUsd >= cfg.maxCostUsd()) {
                            budgetExhausted = true;
                            break;
                        }
                        StreamSample ws = safeStream(client, requests.get(0), 1);
                        cumulativeCostUsd += sampleCostUsd(ws, cfg);
                    }
                    long batchStart = System.nanoTime();
                    for (StreamRequest req : requests) {
                        if (cfg.maxCostUsd() > 0.0 && cumulativeCostUsd >= cfg.maxCostUsd()) {
                            budgetExhausted = true;
                            break;
                        }
                        StreamSample s = safeStream(client, req, 1);
                        armSamples.add(s);
                        cumulativeCostUsd += sampleCostUsd(s, cfg);
                    }
                    armWallClockSec = (System.nanoTime() - batchStart) / 1_000_000_000.0;
                }
            }

            samplesByArm.put(armName, armSamples);
            armReports.add(summarizeArm(armName, suite, armSamples, armWallClockSec, cfg));
        }

        String baseline = (preferredBaseline != null && armFactories.containsKey(preferredBaseline))
                ? preferredBaseline : armFactories.keySet().iterator().next();
        BenchmarkComparisonReport.ComparisonDocument doc = BenchmarkComparisonReport.compare(
                suite, armReports, baseline);

        String md = BenchmarkComparisonReport.renderMarkdown(doc)
                + renderTelemetryMarkdown(samplesByArm, budgetExhausted, cumulativeCostUsd);
        Files.writeString(outDir.resolve(jobName + "-compare.md"), md, StandardCharsets.UTF_8);
        Files.writeString(outDir.resolve(jobName + "-compare.json"),
                OM.writerWithDefaultPrettyPrinter().writeValueAsString(doc), StandardCharsets.UTF_8);
        return doc;
    }

    private static List<StreamSample> runConcurrentLevel(
            Supplier<StreamingChatClient> factory, StreamRequest template, int concurrency) {
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        List<Callable<StreamSample>> tasks = new ArrayList<>(concurrency);
        for (int i = 0; i < concurrency; i++) {
            int workerIdx = i + 1;
            StreamRequest req = new StreamRequest(
                    "c" + concurrency + "_w" + workerIdx,
                    "concurrency_" + concurrency,
                    template.messages(),
                    template.systemPrompt(),
                    template.cacheSystemPrompt(),
                    template.maxTokens(),
                    false);
            tasks.add(() -> {
                try (StreamingChatClient client = factory.get()) {
                    return safeStream(client, req, concurrency);
                }
            });
        }
        List<StreamSample> out = new ArrayList<>(concurrency);
        try {
            List<Future<StreamSample>> futs = pool.invokeAll(tasks);
            for (Future<StreamSample> f : futs) {
                try {
                    out.add(f.get());
                } catch (ExecutionException e) {
                    out.add(errorSample(template.caseId(), "concurrency_" + concurrency, concurrency,
                            template, e.getCause() == null ? e.getMessage() : e.getCause().getMessage()));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            out.add(errorSample(template.caseId(), "concurrency_" + concurrency, concurrency,
                    template, "Interrupted during concurrency batch"));
        } finally {
            pool.shutdownNow();
        }
        return out;
    }

    private static StreamSample safeStream(StreamingChatClient client, StreamRequest req, int concurrency) {
        try {
            StreamSample s = client.stream(req);
            return new StreamSample(
                    req.caseId(), req.category(), concurrency, s.promptChars(),
                    s.inputTokens(), s.outputTokens(), s.thoughtTokens(),
                    s.cacheReadTokens(), s.cacheWriteTokens(), s.tokenCountsEstimated(),
                    s.ttftMs(), s.ttfatMs(), s.totalMs(), s.decodeMs(),
                    s.outputTokPerSec(), s.prefillTokPerSec(), s.tpotMs(),
                    s.itlP50Ms(), s.itlP95Ms(), s.itlP99Ms(),
                    s.chunks(), s.text(), s.error());
        } catch (Exception e) {
            return errorSample(req.caseId(), req.category(), concurrency, req, e.getMessage());
        }
    }

    private static StreamSample errorSample(String id, String cat, int conc, StreamRequest req, String err) {
        long chars = estimateRequestInputTokens(req) * 4L;
        return new StreamSample(id, cat, conc, chars, 0, 0, 0, 0, 0, true,
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, "", err == null ? "unknown error" : err);
    }

    private static double sampleCostUsd(StreamSample s, Config cfg) {
        if (s == null || (cfg.inputPricePer1M() <= 0.0 && cfg.outputPricePer1M() <= 0.0)) return 0.0;
        return (s.inputTokens() / 1_000_000.0) * Math.max(0.0, cfg.inputPricePer1M())
                + (s.outputTokens() / 1_000_000.0) * Math.max(0.0, cfg.outputPricePer1M());
    }

    private static BenchmarkComparisonReport.ArmReport summarizeArm(
            String armName,
            String suite,
            List<StreamSample> samples,
            double wallClockSec,
            Config cfg) {
        int errors = 0;
        long totalOutTokens = 0L;
        long totalInTokens = 0L;
        long totalCacheRead = 0L;
        int sloPass = 0;

        List<Double> tokPerSecList = new ArrayList<>();
        List<Double> ttftList = new ArrayList<>();
        List<Double> ttfatList = new ArrayList<>();
        List<Double> tpotList = new ArrayList<>();
        List<Double> itlP50List = new ArrayList<>();
        List<Double> itlP95List = new ArrayList<>();
        List<Double> itlP99List = new ArrayList<>();
        List<Double> e2eList = new ArrayList<>();
        List<Double> prefillList = new ArrayList<>();
        List<Double> warmTtftList = new ArrayList<>();
        double coldTtft = 0.0;

        Map<String, Double> perCase = new LinkedHashMap<>();
        for (StreamSample s : samples) {
            if (s.isError()) {
                errors++;
                perCase.put(s.caseId(), 0.0);
                continue;
            }
            totalOutTokens += s.outputTokens();
            totalInTokens += s.inputTokens() + s.cacheReadTokens();
            totalCacheRead += s.cacheReadTokens();
            tokPerSecList.add(s.outputTokPerSec());
            ttftList.add(s.ttftMs());
            ttfatList.add(s.ttfatMs());
            tpotList.add(s.tpotMs());
            itlP50List.add(s.itlP50Ms());
            itlP95List.add(s.itlP95Ms());
            itlP99List.add(s.itlP99Ms());
            e2eList.add(s.totalMs());
            prefillList.add(s.prefillTokPerSec());
            if ("cache_cold".equals(s.category())) {
                coldTtft = s.ttftMs();
            } else if ("cache_warm".equals(s.category())) {
                warmTtftList.add(s.ttftMs());
            }
            if (s.ttftMs() <= cfg.sloTtftMs() && s.tpotMs() <= cfg.sloTpotMs()) {
                sloPass++;
            }
            double casePrimary = "chat-prefill".equals(suite) ? s.prefillTokPerSec() : s.outputTokPerSec();
            perCase.put(s.caseId(), casePrimary);
        }

        double meanTokPerSec = mean(tokPerSecList);
        double systemTokPerSec = wallClockSec > 0.0 ? (totalOutTokens / wallClockSec) : meanTokPerSec;
        double goodputRate = samples.isEmpty() ? 0.0 : ((double) sloPass / samples.size());
        double cacheReadRatio = totalInTokens > 0 ? ((double) totalCacheRead / totalInTokens) : 0.0;
        double warmTtftP50 = percentile(warmTtftList, 50);
        double cacheSpeedupX = (coldTtft > 0.0 && warmTtftP50 > 0.0) ? (coldTtft / warmTtftP50) : 0.0;

        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put("output_tok_per_s", meanTokPerSec);
        metrics.put("system_output_tok_per_s", systemTokPerSec);
        metrics.put("prefill_tok_per_s", mean(prefillList));
        metrics.put("ttft_p50_ms", percentile(ttftList, 50));
        metrics.put("ttft_p95_ms", percentile(ttftList, 95));
        metrics.put("ttfat_p50_ms", percentile(ttfatList, 50));
        metrics.put("tpot_p50_ms", percentile(tpotList, 50));
        metrics.put("itl_p50_ms", percentile(itlP50List, 50));
        metrics.put("itl_p95_ms", percentile(itlP95List, 95));
        metrics.put("itl_p99_ms", percentile(itlP99List, 99));
        metrics.put("e2e_p50_ms", percentile(e2eList, 50));
        if ("chat-cache".equals(suite)) {
            metrics.put("cache_read_ratio", cacheReadRatio);
            metrics.put("cold_ttft_ms", coldTtft);
            metrics.put("warm_ttft_p50_ms", warmTtftP50);
            metrics.put("ttft_speedup_x", cacheSpeedupX);
        }
        if ("chat-concurrency".equals(suite)) {
            metrics.put("goodput_rate", goodputRate);
        }

        String primaryName;
        double primaryValue;
        switch (suite) {
            case "chat-prefill" -> {
                primaryName = "prefill_tok_per_s";
                primaryValue = metrics.get("prefill_tok_per_s");
            }
            case "chat-concurrency" -> {
                primaryName = "system_output_tok_per_s";
                primaryValue = systemTokPerSec;
            }
            default -> {
                primaryName = "output_tok_per_s";
                primaryValue = meanTokPerSec;
            }
        }
        return new BenchmarkComparisonReport.ArmReport(
                armName, suite, samples.size(), errors, primaryValue, primaryName, metrics, perCase);
    }

    private static String renderTelemetryMarkdown(
            Map<String, List<StreamSample>> samplesByArm, boolean budgetExhausted, double costUsd) {
        StringBuilder sb = new StringBuilder("\n## Per-Request Streaming Telemetry\n\n");
        if (budgetExhausted) {
            sb.append(String.format(Locale.US,
                    "> **Budget circuit breaker triggered:** halted remaining requests at ~$%.4f USD.%n%n", costUsd));
        }
        sb.append("| Arm | Case | Conc | In Tok | CacheRead | Out Tok | Thought | TTFT (ms) | TTFAT (ms) | Decode (tok/s) | Prefill (tok/s) | TPOT (ms) | ITL p95 (ms) | Est? |\n");
        sb.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|\n");
        for (var e : samplesByArm.entrySet()) {
            for (StreamSample s : e.getValue()) {
                sb.append(String.format(Locale.US,
                        "| `%s` | `%s` | %d | %d | %d | %d | %d | %.1f | %.1f | %.1f | %.1f | %.1f | %.1f | %s |%n",
                        e.getKey(), s.caseId(), s.concurrency(),
                        s.inputTokens(), s.cacheReadTokens(), s.outputTokens(), s.thoughtTokens(),
                        s.ttftMs(), s.ttfatMs(), s.outputTokPerSec(), s.prefillTokPerSec(),
                        s.tpotMs(), s.itlP95Ms(), s.tokenCountsEstimated() ? "yes" : "no"));
            }
        }
        return sb.toString();
    }

    // ── Streaming Math Helper ──────────────────────────────────────────────

    static StreamSample finalizeSample(
            StreamRequest req,
            long startNanos,
            long firstAnyTokenNanos,
            long firstAnswerTokenNanos,
            long lastTokenNanos,
            long endNanos,
            List<Double> interChunkLatenciesMs,
            int chunks,
            long reportedInputTokens,
            long reportedOutputTokens,
            long reportedThoughtTokens,
            long reportedCacheReadTokens,
            long reportedCacheWriteTokens,
            String text,
            String error) {
        long promptChars = req.systemPrompt() == null ? 0L : req.systemPrompt().length();
        for (ChatMessage m : req.messages()) {
            if (m.content() != null) promptChars += m.content().length();
        }
        long effectiveEnd = Math.max(endNanos, startNanos + 1_000L);
        double totalMs = (effectiveEnd - startNanos) / 1_000_000.0;
        long firstAny = firstAnyTokenNanos > 0 ? firstAnyTokenNanos : effectiveEnd;
        long firstAns = firstAnswerTokenNanos > 0 ? firstAnswerTokenNanos : firstAny;
        long lastTok = lastTokenNanos >= firstAny ? lastTokenNanos : effectiveEnd;

        double ttftMs = Math.max(0.01, (firstAny - startNanos) / 1_000_000.0);
        double ttfatMs = Math.max(ttftMs, (firstAns - startNanos) / 1_000_000.0);
        double decodeMs = Math.max(0.01, (lastTok - firstAny) / 1_000_000.0);

        boolean estimated = false;
        long inTok = reportedInputTokens;
        if (inTok <= 0L) {
            inTok = Math.max(1L, Math.round(promptChars / CHARS_PER_TOKEN_ESTIMATE));
            estimated = true;
        }
        long outTok = reportedOutputTokens;
        if (outTok <= 0L) {
            int textLen = text == null ? 0 : text.length();
            outTok = textLen > 0 ? Math.max(1L, Math.round(textLen / CHARS_PER_TOKEN_ESTIMATE)) : 0L;
            estimated = true;
        }

        // Standard serving definitions:
        // - outputTokPerSec = outputTokens / decodeSeconds (fallback to totalSeconds if single chunk)
        // - TPOT = decodeMs / max(1, outputTokens - 1) when >1 output token
        // - prefillTokPerSec = (inputTokens + cacheReadTokens) / (ttftMs / 1000)
        double denomSec = (chunks > 1 && decodeMs >= 1.0) ? (decodeMs / 1000.0) : (totalMs / 1000.0);
        double outputTokPerSec = (outTok > 0 && denomSec > 0.0) ? (outTok / denomSec) : 0.0;
        double tpotMs = outTok > 1 ? (decodeMs / (outTok - 1)) : (outTok == 1 ? ttftMs : 0.0);
        double prefillTokPerSec = (inTok + reportedCacheReadTokens) / (ttftMs / 1000.0);

        return new StreamSample(
                req.caseId(), req.category(), 1, promptChars,
                inTok, outTok, Math.max(0L, reportedThoughtTokens),
                Math.max(0L, reportedCacheReadTokens), Math.max(0L, reportedCacheWriteTokens),
                estimated, ttftMs, ttfatMs, totalMs, decodeMs,
                outputTokPerSec, prefillTokPerSec, tpotMs,
                percentile(interChunkLatenciesMs, 50),
                percentile(interChunkLatenciesMs, 95),
                percentile(interChunkLatenciesMs, 99),
                chunks, text == null ? "" : text, error);
    }

    static double mean(List<Double> values) {
        if (values == null || values.isEmpty()) return 0.0;
        double sum = 0.0;
        for (double v : values) sum += v;
        return sum / values.size();
    }

    static double percentile(List<Double> values, double pct) {
        if (values == null || values.isEmpty()) return 0.0;
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = (int) Math.ceil((pct / 100.0) * sorted.size()) - 1;
        idx = Math.max(0, Math.min(sorted.size() - 1, idx));
        return sorted.get(idx);
    }

    // ── Client 1: Kompile Chat via ACP v1 (`kompile acp`) ──────────────────

    public static StreamingChatClient kompileAcpClient(
            String kompileBin, String provider, String model, String auth,
            String credential, String effort, String apiBase, String agentName,
            boolean allowTools) {
        return new KompileAcpStreamingClient(
                kompileBin, provider, model, auth, credential, effort, apiBase, agentName, allowTools);
    }

    static final class KompileAcpStreamingClient implements StreamingChatClient {
        private final String kompileBin;
        private final String provider;
        private final String model;
        private final String auth;
        private final String credential;
        private final String effort;
        private final String apiBase;
        private final String agentName;
        private final boolean allowTools;
        private final AcpClientSession session = new AcpClientSession();
        private Path tempWorkDir;
        private String activeSessionId;

        KompileAcpStreamingClient(String kompileBin, String provider, String model, String auth,
                                  String credential, String effort, String apiBase, String agentName,
                                  boolean allowTools) {
            this.kompileBin = (kompileBin == null || kompileBin.isBlank()) ? "kompile" : kompileBin;
            this.provider = provider;
            this.model = model;
            this.auth = auth;
            this.credential = credential;
            this.effort = effort;
            this.apiBase = apiBase;
            this.agentName = agentName;
            this.allowTools = allowTools;
        }

        private List<String> buildAcpArgs() {
            List<String> args = new ArrayList<>();
            args.add("acp");
            if (agentName != null && !agentName.isBlank()) { args.add("--agent"); args.add(agentName.trim()); }
            if (provider != null && !provider.isBlank()) {
                String p = "local".equalsIgnoreCase(provider.trim()) ? "kompile-local" : provider.trim();
                args.add("--provider");
                args.add(p);
            }
            if (auth != null && !auth.isBlank()) { args.add("--auth"); args.add(auth.trim()); }
            if (credential != null && !credential.isBlank()) { args.add("--credential"); args.add(credential.trim()); }
            if (apiBase != null && !apiBase.isBlank()) { args.add("--base-url"); args.add(apiBase.trim()); }
            if (model != null && !model.isBlank()) { args.add("--model"); args.add(model.trim()); }
            if (effort != null && !effort.isBlank()) { args.add("--effort"); args.add(effort.trim()); }
            args.add(allowTools ? "--dangerously-skip-permissions" : "--no-tools");
            args.add("--no-client-fs");
            args.add("--no-client-terminal");
            return args;
        }

        @Override
        public synchronized StreamSample stream(StreamRequest req) throws IOException {
            if (tempWorkDir == null) {
                tempWorkDir = Files.createTempDirectory("kompile-tps-acp-");
            }
            AcpClientSession.Launch launch = new AcpClientSession.Launch(
                    kompileBin, buildAcpArgs(), tempWorkDir, Map.of(), List.of(),
                    new AcpProtocol.ClientCapabilities(false, false, false),
                    new AcpProtocol.ImplementationInfo("kompile-tps-eval", "Kompile Chat Throughput Eval", "1.0.0"),
                    AcpClientHandlers.policyPermissionHandler(allowTools),
                    null, null, null);

            StringBuilder prompt = new StringBuilder();
            if (!req.preserveSession() || activeSessionId == null) {
                if (req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
                    prompt.append(req.systemPrompt()).append("\n\n");
                }
            }
            for (ChatMessage m : req.messages()) {
                if (m.content() != null && !m.content().isBlank()) {
                    prompt.append(m.content()).append('\n');
                }
            }
            if (req.maxTokens() > 0) {
                prompt.append("\nKeep your response under roughly ").append(req.maxTokens()).append(" tokens.");
            }

            long t0 = System.nanoTime();
            AtomicLong firstAny = new AtomicLong(0L);
            AtomicLong firstAns = new AtomicLong(0L);
            AtomicLong lastChunk = new AtomicLong(0L);
            AtomicInteger chunks = new AtomicInteger(0);
            List<Double> itls = new ArrayList<>();
            StringBuilder acc = new StringBuilder();

            try {
                if (!req.preserveSession() || activeSessionId == null) {
                    activeSessionId = session.open(launch, null);
                }
                AcpClientSession.TurnResult tr = session.prompt(
                        prompt.toString().trim(),
                        List.of(),
                        ev -> {
                            long now = System.nanoTime();
                            if (ev instanceof AcpEvent.Text t && t.text() != null && !t.text().isEmpty()) {
                                firstAny.compareAndSet(0L, now);
                                firstAns.compareAndSet(0L, now);
                                long prev = lastChunk.getAndSet(now);
                                if (prev > 0L) itls.add((now - prev) / 1_000_000.0);
                                chunks.incrementAndGet();
                                acc.append(t.text());
                            } else if (ev instanceof AcpEvent.Thought th && th.text() != null && !th.text().isEmpty()) {
                                firstAny.compareAndSet(0L, now);
                                long prev = lastChunk.getAndSet(now);
                                if (prev > 0L) itls.add((now - prev) / 1_000_000.0);
                                chunks.incrementAndGet();
                            }
                        },
                        null, null, 0L);
                long end = System.nanoTime();
                String finalText = acc.length() > 0 ? acc.toString() : (tr.text() == null ? "" : tr.text());
                return finalizeSample(req, t0, firstAny.get(), firstAns.get(), lastChunk.get(), end,
                        itls, chunks.get(),
                        tr.inputTokens(), tr.outputTokens(), tr.thoughtTokens(),
                        tr.cacheReadTokens(), tr.cacheWriteTokens(), finalText, null);
            } catch (AcpClientSession.NotStartedException | AcpClientSession.TurnFailedException e) {
                throw new IOException("kompile acp stream failed: " + e.getMessage(), e);
            } finally {
                if (!req.preserveSession()) {
                    activeSessionId = null;
                    try {
                        session.closeSession();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (IOException | TimeoutException ignored) {
                        session.forgetSession();
                    }
                }
            }
        }

        @Override
        public synchronized void close() {
            session.close();
            activeSessionId = null;
            if (tempWorkDir != null) {
                try { Files.deleteIfExists(tempWorkDir); } catch (IOException ignored) { }
                tempWorkDir = null;
            }
        }
    }

    // ── Client 2: Direct OpenAI-Compatible Streaming SSE ───────────────────

    public static StreamingChatClient openAiStreamingClient(
            String apiKey, String model, String apiBase, int timeoutSeconds) {
        return new OpenAiStreamingClient(apiKey, model, apiBase, timeoutSeconds);
    }

    static final class OpenAiStreamingClient implements StreamingChatClient {
        private final String apiKey;
        private final String model;
        private final String endpoint;
        private final int timeoutSeconds;
        private final HttpClient http;
        private final List<Map<String, String>> sessionHistory = new ArrayList<>();

        OpenAiStreamingClient(String apiKey, String model, String apiBase, int timeoutSeconds) {
            this.apiKey = apiKey == null ? "" : apiKey.trim();
            this.model = (model == null || model.isBlank()) ? "gpt-4o-mini" : model.trim();
            String base = (apiBase == null || apiBase.isBlank())
                    ? "https://api.openai.com/v1" : apiBase.replaceAll("/+$", "");
            this.endpoint = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
            this.timeoutSeconds = Math.max(10, timeoutSeconds);
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
        }

        @Override
        public synchronized StreamSample stream(StreamRequest req) throws IOException {
            List<Map<String, String>> messages = new ArrayList<>();
            if (req.preserveSession()) {
                if (sessionHistory.isEmpty() && req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
                    sessionHistory.add(Map.of("role", "system", "content", req.systemPrompt()));
                }
                messages.addAll(sessionHistory);
            } else if (req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
                messages.add(Map.of("role", "system", "content", req.systemPrompt()));
            }
            for (ChatMessage m : req.messages()) {
                messages.add(Map.of("role", m.role(), "content", m.content()));
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("messages", messages);
            body.put("stream", true);
            body.put("stream_options", Map.of("include_usage", true));
            body.put("temperature", 0.0);
            if (req.maxTokens() > 0) {
                body.put("max_tokens", req.maxTokens());
            }

            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(OM.writeValueAsString(body)));
            if (!apiKey.isEmpty()) {
                rb.header("Authorization", "Bearer " + apiKey);
            }

            long t0 = System.nanoTime();
            long firstAny = 0L;
            long firstAns = 0L;
            long lastTok = 0L;
            int chunks = 0;
            List<Double> itls = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            long inTok = 0L;
            long outTok = 0L;
            long thoughtTok = 0L;
            long cacheRead = 0L;

            try {
                HttpResponse<Stream<String>> resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofLines());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    String errBody = resp.body().limit(40).reduce("", (a, b) -> a + "\n" + b);
                    throw new IOException("OpenAI SSE HTTP " + resp.statusCode() + ": " + errBody.trim());
                }
                try (Stream<String> lines = resp.body()) {
                    var iter = lines.iterator();
                    while (iter.hasNext()) {
                        String line = iter.next().trim();
                        if (!line.startsWith("data:")) continue;
                        String payload = line.substring(5).trim();
                        if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
                        JsonNode root = OM.readTree(payload);
                        JsonNode usage = root.path("usage");
                        if (usage.isObject()) {
                            inTok = usage.path("prompt_tokens").asLong(inTok);
                            outTok = usage.path("completion_tokens").asLong(outTok);
                            cacheRead = usage.path("prompt_tokens_details").path("cached_tokens").asLong(cacheRead);
                            thoughtTok = usage.path("completion_tokens_details").path("reasoning_tokens").asLong(thoughtTok);
                        }
                        JsonNode choices = root.path("choices");
                        if (choices.isArray() && !choices.isEmpty()) {
                            JsonNode delta = choices.get(0).path("delta");
                            String reasoning = delta.path("reasoning_content").asText(
                                    delta.path("reasoning").asText(""));
                            String content = delta.path("content").asText("");
                            long now = System.nanoTime();
                            if (!reasoning.isEmpty()) {
                                if (firstAny == 0L) firstAny = now;
                                if (lastTok > 0L) itls.add((now - lastTok) / 1_000_000.0);
                                lastTok = now;
                                chunks++;
                            }
                            if (!content.isEmpty()) {
                                if (firstAny == 0L) firstAny = now;
                                if (firstAns == 0L) firstAns = now;
                                if (lastTok > 0L) itls.add((now - lastTok) / 1_000_000.0);
                                lastTok = now;
                                chunks++;
                                text.append(content);
                            }
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted during OpenAI SSE stream", e);
            }

            long end = System.nanoTime();
            if (req.preserveSession()) {
                for (ChatMessage m : req.messages()) {
                    sessionHistory.add(Map.of("role", m.role(), "content", m.content()));
                }
                sessionHistory.add(Map.of("role", "assistant", "content", text.toString()));
            }
            return finalizeSample(req, t0, firstAny, firstAns, lastTok, end, itls, chunks,
                    inTok, outTok, thoughtTok, cacheRead, 0L, text.toString(), null);
        }
    }

    // ── Client 3: Direct Anthropic Streaming SSE (`/v1/messages`) ──────────

    public static StreamingChatClient anthropicStreamingClient(
            String apiKey, String model, String apiBase, int timeoutSeconds) {
        return new AnthropicStreamingClient(apiKey, model, apiBase, timeoutSeconds);
    }

    static final class AnthropicStreamingClient implements StreamingChatClient {
        private final String apiKey;
        private final String model;
        private final String endpoint;
        private final int timeoutSeconds;
        private final HttpClient http;
        private final List<Map<String, String>> sessionHistory = new ArrayList<>();

        AnthropicStreamingClient(String apiKey, String model, String apiBase, int timeoutSeconds) {
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalArgumentException("Anthropic API key is required for direct-api arm");
            }
            this.apiKey = apiKey.trim();
            this.model = (model == null || model.isBlank()) ? "claude-sonnet-4-6" : model.trim();
            String base = (apiBase == null || apiBase.isBlank())
                    ? "https://api.anthropic.com" : apiBase.replaceAll("/+$", "");
            this.endpoint = base.endsWith("/v1/messages") ? base : base + "/v1/messages";
            this.timeoutSeconds = Math.max(10, timeoutSeconds);
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
        }

        @Override
        public synchronized StreamSample stream(StreamRequest req) throws IOException {
            List<Map<String, String>> messages = new ArrayList<>();
            if (req.preserveSession()) {
                messages.addAll(sessionHistory);
            }
            for (ChatMessage m : req.messages()) {
                messages.add(Map.of("role", m.role(), "content", m.content()));
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("max_tokens", req.maxTokens() > 0 ? req.maxTokens() : 256);
            body.put("stream", true);
            body.put("messages", messages);
            if (req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
                if (req.cacheSystemPrompt()) {
                    body.put("system", List.of(Map.of(
                            "type", "text",
                            "text", req.systemPrompt(),
                            "cache_control", Map.of("type", "ephemeral"))));
                } else {
                    body.put("system", req.systemPrompt());
                }
            }

            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", "2023-06-01")
                    .POST(HttpRequest.BodyPublishers.ofString(OM.writeValueAsString(body)))
                    .build();

            long t0 = System.nanoTime();
            long firstAny = 0L;
            long firstAns = 0L;
            long lastTok = 0L;
            int chunks = 0;
            List<Double> itls = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            long inTok = 0L;
            long outTok = 0L;
            long cacheRead = 0L;
            long cacheWrite = 0L;

            try {
                HttpResponse<Stream<String>> resp = http.send(httpReq, HttpResponse.BodyHandlers.ofLines());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    String errBody = resp.body().limit(40).reduce("", (a, b) -> a + "\n" + b);
                    throw new IOException("Anthropic SSE HTTP " + resp.statusCode() + ": " + errBody.trim());
                }
                try (Stream<String> lines = resp.body()) {
                    var iter = lines.iterator();
                    while (iter.hasNext()) {
                        String line = iter.next().trim();
                        if (!line.startsWith("data:")) continue;
                        String payload = line.substring(5).trim();
                        if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
                        JsonNode root = OM.readTree(payload);
                        String type = root.path("type").asText("");
                        if ("message_start".equals(type)) {
                            JsonNode u = root.path("message").path("usage");
                            inTok = u.path("input_tokens").asLong(inTok);
                            cacheRead = u.path("cache_read_input_tokens").asLong(cacheRead);
                            cacheWrite = u.path("cache_creation_input_tokens").asLong(cacheWrite);
                        } else if ("content_block_delta".equals(type)) {
                            JsonNode delta = root.path("delta");
                            String dt = delta.path("type").asText("");
                            long now = System.nanoTime();
                            if ("thinking_delta".equals(dt)) {
                                String th = delta.path("thinking").asText("");
                                if (!th.isEmpty()) {
                                    if (firstAny == 0L) firstAny = now;
                                    if (lastTok > 0L) itls.add((now - lastTok) / 1_000_000.0);
                                    lastTok = now;
                                    chunks++;
                                }
                            } else if ("text_delta".equals(dt)) {
                                String tx = delta.path("text").asText("");
                                if (!tx.isEmpty()) {
                                    if (firstAny == 0L) firstAny = now;
                                    if (firstAns == 0L) firstAns = now;
                                    if (lastTok > 0L) itls.add((now - lastTok) / 1_000_000.0);
                                    lastTok = now;
                                    chunks++;
                                    text.append(tx);
                                }
                            }
                        } else if ("message_delta".equals(type)) {
                            JsonNode u = root.path("usage");
                            outTok = u.path("output_tokens").asLong(outTok);
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted during Anthropic SSE stream", e);
            }

            long end = System.nanoTime();
            if (req.preserveSession()) {
                for (ChatMessage m : req.messages()) {
                    sessionHistory.add(Map.of("role", m.role(), "content", m.content()));
                }
                sessionHistory.add(Map.of("role", "assistant", "content", text.toString()));
            }
            return finalizeSample(req, t0, firstAny, firstAns, lastTok, end, itls, chunks,
                    inTok, outTok, 0L, cacheRead, cacheWrite, text.toString(), null);
        }
    }

    // ── Client 4: Stock Claude Code Streaming (`claude -p`) ────────────────

    public static StreamingChatClient claudeCodeStreamingClient(String claudeBin, String model, String effort) {
        return new ClaudeCodeStreamingClient(claudeBin, model, effort);
    }

    static final class ClaudeCodeStreamingClient implements StreamingChatClient {
        private final String claudeBin;
        private final String model;
        private final String effort;
        private Path tempWorkDir;

        ClaudeCodeStreamingClient(String claudeBin, String model, String effort) {
            this.claudeBin = (claudeBin == null || claudeBin.isBlank()) ? "claude" : claudeBin;
            this.model = model;
            this.effort = effort;
        }

        @Override
        public synchronized StreamSample stream(StreamRequest req) throws IOException {
            if (tempWorkDir == null) {
                tempWorkDir = Files.createTempDirectory("kompile-tps-claude-");
            }
            List<String> cmd = new ArrayList<>();
            cmd.add(claudeBin);
            cmd.add("-p");
            cmd.add("--output-format");
            cmd.add("stream-json");
            cmd.add("--verbose");
            cmd.add("--include-partial-messages");
            cmd.add("--no-session-persistence");
            cmd.add("--strict-mcp-config");
            cmd.add("--setting-sources");
            cmd.add("");
            cmd.add("--tools");
            cmd.add("");
            if (model != null && !model.isBlank()) { cmd.add("--model"); cmd.add(model.trim()); }
            if (effort != null && !effort.isBlank()) { cmd.add("--effort"); cmd.add(effort.trim()); }

            StringBuilder prompt = new StringBuilder();
            if (req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
                prompt.append(req.systemPrompt()).append("\n\n");
            }
            for (ChatMessage m : req.messages()) {
                prompt.append(m.content()).append('\n');
            }

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(tempWorkDir.toFile());
            pb.environment().remove("CLAUDECODE");
            pb.environment().remove("MAX_THINKING_TOKENS");
            pb.environment().remove("CLAUDE_CODE_EFFORT_LEVEL");

            long t0 = System.nanoTime();
            long firstAny = 0L;
            long firstAns = 0L;
            long lastTok = 0L;
            int chunks = 0;
            List<Double> itls = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            long inTok = 0L;
            long outTok = 0L;
            long cacheRead = 0L;
            long cacheWrite = 0L;

            Process proc = pb.start();
            try (OutputStream os = proc.getOutputStream()) {
                os.write(prompt.toString().getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("{")) continue;
                    try {
                        JsonNode root = OM.readTree(trimmed);
                        String type = root.path("type").asText("");
                        if ("stream_event".equals(type)) {
                            JsonNode delta = root.path("event").path("delta");
                            String dt = delta.path("type").asText("");
                            long now = System.nanoTime();
                            if ("text_delta".equals(dt) && !delta.path("text").asText("").isEmpty()) {
                                if (firstAny == 0L) firstAny = now;
                                if (firstAns == 0L) firstAns = now;
                                if (lastTok > 0L) itls.add((now - lastTok) / 1_000_000.0);
                                lastTok = now;
                                chunks++;
                                text.append(delta.path("text").asText(""));
                            } else if ("thinking_delta".equals(dt) && !delta.path("thinking").asText("").isEmpty()) {
                                if (firstAny == 0L) firstAny = now;
                                if (lastTok > 0L) itls.add((now - lastTok) / 1_000_000.0);
                                lastTok = now;
                                chunks++;
                            }
                        } else if ("result".equals(type)) {
                            JsonNode u = root.path("usage");
                            inTok = u.path("input_tokens").asLong(inTok);
                            outTok = u.path("output_tokens").asLong(outTok);
                            cacheRead = u.path("cache_read_input_tokens").asLong(cacheRead);
                            cacheWrite = u.path("cache_creation_input_tokens").asLong(cacheWrite);
                            if (text.length() == 0 && root.has("result") && root.get("result").isTextual()) {
                                text.append(root.get("result").asText());
                            }
                        }
                    } catch (Exception ignored) { }
                }
            }
            try {
                if (!proc.waitFor(120, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                    throw new IOException("claude -p timed out");
                }
            } catch (InterruptedException e) {
                proc.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for claude -p", e);
            }
            long end = System.nanoTime();
            return finalizeSample(req, t0, firstAny, firstAns, lastTok, end, itls, chunks,
                    inTok, outTok, 0L, cacheRead, cacheWrite, text.toString(), null);
        }

        @Override
        public synchronized void close() {
            if (tempWorkDir != null) {
                try { Files.deleteIfExists(tempWorkDir); } catch (IOException ignored) { }
                tempWorkDir = null;
            }
        }
    }
}
