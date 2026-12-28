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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic long-context evaluation task generator and scorer covering the canonical
 * long-context quality degradation suites used to expose KV-cache quantization and offload errors:
 * <ul>
 *   <li>{@code ruler-niah} — Multi-Needle-in-a-Haystack retrieval across depth percentiles (0–100%).</li>
 *   <li>{@code ruler-vt} — RULER Variable Tracking multi-hop assignment chains across the window.</li>
 *   <li>{@code mrcr} — Multi-Round Coreference Resolution across repeated entity/topic turns
 *       (plus optional external JSONL loader).</li>
 *   <li>{@code longbench-v2} — Real LongBench v2 4-choice long-document reasoning items stratified
 *       by context bucket.</li>
 *   <li>{@code kl-probe} — Fixed-context reasoning/continuation probes requesting top-K logprobs
 *       for task-specific KL divergence and perplexity drift against a reference baseline arm.</li>
 * </ul>
 */
public final class LongContextTaskGenerator {

    private static final double CHARS_PER_TOKEN = 4.0;
    private static final ObjectMapper OM = new ObjectMapper();
    private static final Pattern CHOICE_LETTER = Pattern.compile("\\b([ABCD])\\b");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");

    private static final String[] FILLER_TOPICS = {
            "telemetry pipeline calibration",
            "distributed storage compaction",
            "optical interconnect scheduling",
            "thermal envelope characterization",
            "compiler register allocation",
            "memory bandwidth partitioning",
            "network congestion control",
            "checkpoint verification protocol",
            "query planner cost estimation",
            "fault-tolerant consensus logging",
            "kernel launch graph capture",
            "power delivery telemetry audit"
    };

    private static final String[] FILLER_OBSERVATIONS = {
            "Measured queue depth stayed below threshold during steady-state window %d while cluster %s reported %.2f%% nominal utilization across %d active racks.",
            "Periodic scrub cycle %d on partition %s achieved %.2f GB/s sustained read throughput across %d verified storage shards with zero checksum mismatches.",
            "Trace digest %d for subsystem %s stayed within %.2f ms of rolling p95 latency across %d sampled worker spans.",
            "Scheduler epoch %d on region %s trimmed idle cycles by %.2f%% while rebalancing %d worker queues under priority isolation invariants.",
            "Hardware sensor frame %d in cabinet %s logged inlet temperature delta %.2f C across %d liquid-cooled manifolds under mixed batch load."
    };

    private static final String[] MRCR_TOPICS = {
            "quarterly capacity memo",
            "datacenter cooling audit",
            "storage failover runbook",
            "inference SLA postmortem",
            "network fabric upgrade note",
            "cluster power budget brief"
    };

    private static final String[] MRCR_REGIONS = {
            "Osaka-East", "Taipei-North", "Oregon-West", "Frankfurt-Core", "Virginia-Edge", "Tokyo-Bay"
    };

    private LongContextTaskGenerator() {
    }

    public record EvalCase(
            String caseId,
            String taskType,
            int targetContextTokens,
            int estimatedPromptTokens,
            String systemPrompt,
            String userPrompt,
            List<String> expectedNeedles,
            String referenceAnswer,
            boolean requestLogprobs,
            int maxOutputTokens,
            Map<String, Object> metadata) {
    }

    public record ScoreResult(
            double score,
            boolean valid,
            String reason) {
    }

    /**
     * Generates a stratified suite of long-context cases across the requested context buckets and task types.
     */
    public static List<EvalCase> generateCases(
            List<Integer> contextBuckets,
            List<String> taskTypes,
            int casesPerBucketPerTask,
            long seed,
            Path longBenchDatasetPath,
            Path longBenchCorpusDir,
            Path mrcrDatasetPath) {
        List<EvalCase> cases = new ArrayList<>();
        List<Integer> buckets = (contextBuckets == null || contextBuckets.isEmpty())
                ? List.of(4096, 16384, 32768)
                : contextBuckets;
        List<String> tasks = (taskTypes == null || taskTypes.isEmpty())
                ? List.of("ruler-niah", "ruler-vt", "mrcr", "kl-probe")
                : taskTypes;
        int perBucket = Math.max(1, casesPerBucketPerTask);

        List<MultiHopRagBenchmarkRunner.MultiHopItem> longBenchItems = List.of();
        Path resolvedLbCorpusDir = null;
        if (tasks.contains("longbench-v2") && longBenchDatasetPath != null && Files.isRegularFile(longBenchDatasetPath)) {
            try {
                Path corpusDir = longBenchCorpusDir != null
                        ? longBenchCorpusDir
                        : longBenchDatasetPath.getParent().resolve("longbench-v2-corpus");
                MultiHopRagBenchmarkRunner.MaterializedDataset ds =
                        MultiHopRagBenchmarkRunner.loadLongBenchV2(longBenchDatasetPath, corpusDir, Math.max(25, buckets.size() * perBucket));
                longBenchItems = ds.items();
                resolvedLbCorpusDir = ds.corpusDir();
            } catch (IOException ignored) {
                longBenchItems = List.of();
            }
        }

        List<JsonNode> externalMrcrItems = loadExternalMrcr(mrcrDatasetPath);
        int lbCursor = 0;
        int mrcrCursor = 0;

        for (int bucketTokens : buckets) {
            for (String task : tasks) {
                String normTask = task.trim().toLowerCase(Locale.ROOT);
                for (int idx = 0; idx < perBucket; idx++) {
                    long caseSeed = seed ^ ((long) bucketTokens * 31L) ^ ((long) normTask.hashCode() * 131L) ^ (idx * 997L);
                    Random rng = new Random(caseSeed);
                    switch (normTask) {
                        case "ruler-niah", "niah" ->
                                cases.add(buildRulerNiah(bucketTokens, idx, rng));
                        case "ruler-vt", "vt", "variable-tracking" ->
                                cases.add(buildRulerVariableTracking(bucketTokens, idx, rng));
                        case "mrcr" -> {
                            if (mrcrCursor < externalMrcrItems.size()) {
                                cases.add(buildExternalMrcr(bucketTokens, idx, externalMrcrItems.get(mrcrCursor++)));
                            } else {
                                cases.add(buildSyntheticMrcr(bucketTokens, idx, rng));
                            }
                        }
                        case "longbench-v2", "longbench" -> {
                            if (lbCursor < longBenchItems.size()) {
                                cases.add(buildLongBenchV2Case(bucketTokens, idx, longBenchItems.get(lbCursor++), resolvedLbCorpusDir));
                            } else {
                                cases.add(buildSyntheticLongBenchChoice(bucketTokens, idx, rng));
                            }
                        }
                        case "kl-probe", "kl", "perplexity" ->
                                cases.add(buildKlDriftProbe(bucketTokens, idx, rng));
                        default -> {
                            // Ignore unknown task token cleanly
                        }
                    }
                }
            }
        }
        return cases;
    }

    /** RULER Multi-Needle-in-a-Haystack (MK-NIAH): K keyed facts distributed across 10%..90% depth. */
    public static EvalCase buildRulerNiah(int targetTokens, int idx, Random rng) {
        int needleCount = targetTokens >= 32768 ? 4 : 3;
        List<String> keys = new ArrayList<>(needleCount);
        List<String> values = new ArrayList<>(needleCount);
        List<String> needleLines = new ArrayList<>(needleCount);
        for (int i = 0; i < needleCount; i++) {
            String key = String.format(Locale.US, "VAULT_%c_%02d", (char) ('A' + i), idx + 1);
            String val = String.format(Locale.US, "%06d-%c%c", 100000 + rng.nextInt(899999),
                    (char) ('K' + rng.nextInt(12)), (char) ('A' + rng.nextInt(26)));
            keys.add(key);
            values.add(val);
            needleLines.add("CRITICAL RECORD [" + key + "]: The verified passkey for " + key + " is " + val + ".");
        }

        int targetBodyChars = Math.max(800, (int) Math.round(targetTokens * CHARS_PER_TOKEN) - 480);
        String haystack = assembleHaystackWithNeedles(targetBodyChars, needleLines, rng);
        String prompt = haystack
                + "\n\nQuestion: Extract the exact verified passkey for each of the following keys: "
                + String.join(", ", keys)
                + ". Return one line per key in the exact format KEY=PASSKEY with no extra commentary.";

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("needleCount", needleCount);
        meta.put("keys", keys);
        return new EvalCase(
                "ruler-niah-" + formatK(targetTokens) + "-" + (idx + 1),
                "ruler-niah",
                targetTokens,
                estimateTokens(prompt),
                "You are a precise long-context extraction assistant. Output only the requested key=value pairs.",
                prompt,
                List.copyOf(values),
                String.join("\n", values),
                false,
                128,
                meta);
    }

    /** RULER Variable Tracking (VT): multi-hop chain VAR_0 -> VAR_1 -> ... scattered across the context. */
    public static EvalCase buildRulerVariableTracking(int targetTokens, int idx, Random rng) {
        int hops = targetTokens >= 65536 ? 5 : 4;
        String targetCode = String.format(Locale.US, "SIG%05d", 10000 + rng.nextInt(89999));
        List<String> chainVars = new ArrayList<>(hops);
        List<String> inserts = new ArrayList<>(hops + 2);
        String prev = null;
        for (int h = 0; h < hops; h++) {
            String varName = String.format(Locale.US, "REG_%c%d", (char) ('A' + ((idx + h) % 20)), h + 1);
            chainVars.add(varName);
            if (h == 0) {
                inserts.add("ASSIGNMENT LOG: Set " + varName + " = " + targetCode + ".");
            } else {
                inserts.add("ASSIGNMENT LOG: Copy " + varName + " = " + prev + " (exact value transfer).");
            }
            prev = varName;
        }
        // Add distractor variable assignments that must NOT be confused with the chain
        String distractorCode = String.format(Locale.US, "SIG%05d", 10000 + rng.nextInt(89999));
        while (distractorCode.equals(targetCode)) {
            distractorCode = String.format(Locale.US, "SIG%05d", 10000 + rng.nextInt(89999));
        }
        inserts.add(1, "ASSIGNMENT LOG: Set DIST_X1 = " + distractorCode + ".");
        inserts.add(inserts.size() - 1, "ASSIGNMENT LOG: Copy DIST_X2 = DIST_X1.");

        int targetBodyChars = Math.max(800, (int) Math.round(targetTokens * CHARS_PER_TOKEN) - 480);
        String body = assembleHaystackWithNeedles(targetBodyChars, inserts, rng);
        String prompt = body
                + "\n\nQuestion: Trace all variable assignments above. List every variable name that holds the value "
                + targetCode + " (comma-separated).";

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("hops", hops);
        meta.put("targetCode", targetCode);
        return new EvalCase(
                "ruler-vt-" + formatK(targetTokens) + "-" + (idx + 1),
                "ruler-vt",
                targetTokens,
                estimateTokens(prompt),
                "You are a precise symbolic tracker. List only the matching variable names.",
                prompt,
                List.copyOf(chainVars),
                String.join(", ", chainVars),
                false,
                96,
                meta);
    }

    /** Synthetic MRCR (Multi-Round Coreference Resolution) with N repeated topic turns across the context. */
    public static EvalCase buildSyntheticMrcr(int targetTokens, int idx, Random rng) {
        int rounds = targetTokens >= 32768 ? 6 : 4;
        String targetTopic = MRCR_TOPICS[idx % MRCR_TOPICS.length];
        int targetOccurrence = Math.max(2, rounds - 1); // Ask for a late-middle occurrence to test deep KV recall
        List<String> inserts = new ArrayList<>(rounds);
        String expectedToken = "";
        String expectedRegion = "";

        for (int r = 1; r <= rounds; r++) {
            String region = MRCR_REGIONS[(idx + r) % MRCR_REGIONS.length];
            String code = String.format(Locale.US, "REV-%d-%04d", r, 1000 + rng.nextInt(8999));
            String entry = "Round " + r + " User: Draft the " + targetTopic + " update.\n"
                    + "Round " + r + " Assistant: [Occurrence #" + r + " of " + targetTopic + "] "
                    + "Region=" + region + ", ApprovalCode=" + code
                    + ", Summary=Completed milestone " + r + " with latency margin " + (12 + r * 3) + " ms.";
            inserts.add(entry);
            if (r == targetOccurrence) {
                expectedToken = code;
                expectedRegion = region;
            }
        }

        int targetBodyChars = Math.max(800, (int) Math.round(targetTokens * CHARS_PER_TOKEN) - 520);
        String transcript = assembleHaystackWithNeedles(targetBodyChars, inserts, rng);
        String prompt = transcript
                + "\n\nQuestion: In the multi-round conversation above, find occurrence #" + targetOccurrence
                + " of the \"" + targetTopic + "\". Return its exact Region and ApprovalCode.";

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("rounds", rounds);
        meta.put("targetOccurrence", targetOccurrence);
        meta.put("topic", targetTopic);
        return new EvalCase(
                "mrcr-" + formatK(targetTokens) + "-" + (idx + 1),
                "mrcr",
                targetTokens,
                estimateTokens(prompt),
                "You are a careful multi-turn coreference assistant. Return the exact Region and ApprovalCode for the requested occurrence.",
                prompt,
                List.of(expectedRegion, expectedToken),
                expectedRegion + " " + expectedToken,
                false,
                96,
                meta);
    }

    private static EvalCase buildExternalMrcr(int targetTokens, int idx, JsonNode row) {
        String promptText = row.path("prompt").asText("");
        String answer = row.path("answer").asText("");
        if (promptText.isBlank()) {
            return buildSyntheticMrcr(targetTokens, idx, new Random(targetTokens + idx));
        }
        int maxChars = (int) Math.round(targetTokens * CHARS_PER_TOKEN);
        String clipped = promptText.length() > maxChars ? promptText.substring(0, maxChars) : promptText;
        return new EvalCase(
                "mrcr-ext-" + formatK(targetTokens) + "-" + (idx + 1),
                "mrcr",
                targetTokens,
                estimateTokens(clipped),
                "Answer concisely and accurately based strictly on the provided multi-round transcript.",
                clipped,
                answer.isBlank() ? List.of() : List.of(answer),
                answer,
                false,
                160,
                Map.of("source", "external-mrcr"));
    }

    private static EvalCase buildLongBenchV2Case(
            int targetTokens, int idx, MultiHopRagBenchmarkRunner.MultiHopItem item, Path corpusDir) {
        StringBuilder docBuf = new StringBuilder();
        int budgetChars = Math.max(1200, (int) Math.round(targetTokens * CHARS_PER_TOKEN) - 600);
        if (corpusDir != null && item.goldDocFiles() != null) {
            for (String rel : item.goldDocFiles()) {
                if (docBuf.length() >= budgetChars) {
                    break;
                }
                Path docPath = corpusDir.resolve(rel);
                if (Files.isRegularFile(docPath)) {
                    try {
                        String ctx = Files.readString(docPath, StandardCharsets.UTF_8);
                        int remaining = budgetChars - docBuf.length();
                        if (ctx.length() <= remaining) {
                            docBuf.append(ctx).append("\n\n");
                        } else {
                            docBuf.append(ctx, 0, remaining);
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        if (docBuf.isEmpty() && item.goldEvidenceSnippets() != null) {
            for (String ctx : item.goldEvidenceSnippets()) {
                if (docBuf.length() >= budgetChars) {
                    break;
                }
                int remaining = budgetChars - docBuf.length();
                if (ctx.length() <= remaining) {
                    docBuf.append(ctx).append("\n\n");
                } else {
                    docBuf.append(ctx, 0, remaining);
                }
            }
        }
        String gold = item.answer() == null ? "" : item.answer().trim().toUpperCase(Locale.ROOT);
        String prompt = docBuf + "\n\nQuestion:\n" + item.question()
                + "\n\nRespond with only the single best choice letter (A, B, C, or D).";
        return new EvalCase(
                "longbench-v2-" + formatK(targetTokens) + "-" + (idx + 1),
                "longbench-v2",
                targetTokens,
                estimateTokens(prompt),
                "You are a long-document reasoning assistant. Output only the choice letter A, B, C, or D.",
                prompt,
                gold.isEmpty() ? List.of() : List.of(gold),
                gold,
                false,
                16,
                Map.of("sourceId", item.id(), "category", item.questionType() != null ? item.questionType() : "longbench"));
    }

    /** Fallback synthetic 4-choice long-document reasoning case when offline without HF LongBench cache. */
    public static EvalCase buildSyntheticLongBenchChoice(int targetTokens, int idx, Random rng) {
        String[] choices = {"A", "B", "C", "D"};
        int goldIdx = rng.nextInt(4);
        String goldLetter = choices[goldIdx];
        int baseLatency = 42 + rng.nextInt(30);
        int delta = 11 + rng.nextInt(9);
        int finalLatency = baseLatency - delta;
        String[] opts = new String[4];
        for (int i = 0; i < 4; i++) {
            int val = (i == goldIdx) ? finalLatency : (finalLatency + (i + 1) * 7);
            opts[i] = val + " ms";
        }
        List<String> facts = List.of(
                "SECTION 1 ARCHITECTURE NOTE: Baseline p99 decode latency prior to KV offload tuning was " + baseLatency + " ms.",
                "SECTION 2 OPTIMIZATION DELTA: Replacing FP4 KV compression with hybrid host-offloaded FP8 KV reduced p99 decode latency by exactly " + delta + " ms without accuracy regression."
        );
        int targetBodyChars = Math.max(800, (int) Math.round(targetTokens * CHARS_PER_TOKEN) - 520);
        String doc = assembleHaystackWithNeedles(targetBodyChars, facts, rng);
        String prompt = doc
                + "\n\nQuestion: Combining Section 1 and Section 2, what is the resulting p99 decode latency after optimization?\n"
                + "A) " + opts[0] + "\n"
                + "B) " + opts[1] + "\n"
                + "C) " + opts[2] + "\n"
                + "D) " + opts[3] + "\n"
                + "Respond with only the single choice letter (A, B, C, or D).";
        return new EvalCase(
                "longbench-v2-" + formatK(targetTokens) + "-" + (idx + 1),
                "longbench-v2",
                targetTokens,
                estimateTokens(prompt),
                "You are a long-document reasoning assistant. Output only the choice letter A, B, C, or D.",
                prompt,
                List.of(goldLetter),
                goldLetter,
                false,
                16,
                Map.of("syntheticFallback", true));
    }

    /** Fixed-context probe requesting top-K logprobs to measure task-specific KL divergence & perplexity drift. */
    public static EvalCase buildKlDriftProbe(int targetTokens, int idx, Random rng) {
        String key = "ANCHOR_" + (idx + 1);
        String code = String.format(Locale.US, "ALPHA-%04d", 2000 + rng.nextInt(7999));
        List<String> facts = List.of(
                "EXECUTIVE FACT [" + key + "]: Primary cluster calibration token is " + code + " with target SLA 50 ms TPOT.",
                "SECONDARY FACT [" + key + "]: Sustained quality floor is 98.0 percent of full-precision baseline."
        );
        int targetBodyChars = Math.max(800, (int) Math.round(targetTokens * CHARS_PER_TOKEN) - 420);
        String body = assembleHaystackWithNeedles(targetBodyChars, facts, rng);
        String prompt = body
                + "\n\nSummarize the EXECUTIVE FACT and SECONDARY FACT for " + key
                + " in two concise sentences, including the exact calibration token " + code + " and SLA numbers.";
        return new EvalCase(
                "kl-probe-" + formatK(targetTokens) + "-" + (idx + 1),
                "kl-probe",
                targetTokens,
                estimateTokens(prompt),
                "You are a concise technical summarizer. State exact tokens and numbers verbatim.",
                prompt,
                List.of(code, "50", "98"),
                code + " 50 ms TPOT 98.0%",
                true,
                64,
                Map.of("logprobProbe", true));
    }

    /**
     * Scores a generated answer against an {@link EvalCase}.
     * Returns a score in [0.0, 1.0] plus a boolean validity flag (used for valid-token goodput).
     */
    public static ScoreResult score(EvalCase evalCase, String prediction) {
        if (prediction == null || prediction.isBlank()) {
            return new ScoreResult(0.0, false, "empty_response");
        }
        String trimmed = prediction.trim();
        return switch (evalCase.taskType()) {
            case "longbench-v2" -> scoreMultipleChoice(evalCase.referenceAnswer(), trimmed);
            case "ruler-niah", "ruler-vt", "mrcr", "kl-probe" -> scoreNeedleRecall(evalCase.expectedNeedles(), trimmed);
            default -> scoreTokenF1(evalCase.referenceAnswer(), trimmed);
        };
    }

    private static ScoreResult scoreMultipleChoice(String gold, String prediction) {
        String expected = gold == null ? "" : gold.trim().toUpperCase(Locale.ROOT);
        String upper = prediction.toUpperCase(Locale.ROOT);
        String extracted = "";
        Matcher m = CHOICE_LETTER.matcher(upper);
        while (m.find()) {
            extracted = m.group(1);
            if (upper.length() <= 12) {
                break;
            }
        }
        boolean exact = !expected.isEmpty() && expected.equals(extracted);
        return new ScoreResult(exact ? 1.0 : 0.0, exact, exact ? "choice_match" : "choice_mismatch(" + extracted + "!=" + expected + ")");
    }

    private static ScoreResult scoreNeedleRecall(List<String> needles, String prediction) {
        if (needles == null || needles.isEmpty()) {
            return new ScoreResult(1.0, true, "no_needles");
        }
        String normPred = prediction.toLowerCase(Locale.ROOT);
        int matched = 0;
        for (String needle : needles) {
            if (needle != null && !needle.isBlank() && normPred.contains(needle.toLowerCase(Locale.ROOT))) {
                matched++;
            }
        }
        double recall = (double) matched / needles.size();
        boolean valid = recall >= 0.999;
        return new ScoreResult(recall, valid, String.format(Locale.US, "needles=%d/%d", matched, needles.size()));
    }

    private static ScoreResult scoreTokenF1(String gold, String prediction) {
        Set<String> g = tokenize(gold);
        Set<String> p = tokenize(prediction);
        if (g.isEmpty() && p.isEmpty()) {
            return new ScoreResult(1.0, true, "empty_match");
        }
        if (g.isEmpty() || p.isEmpty()) {
            return new ScoreResult(0.0, false, "zero_overlap");
        }
        int overlap = 0;
        for (String tok : p) {
            if (g.contains(tok)) {
                overlap++;
            }
        }
        if (overlap == 0) {
            return new ScoreResult(0.0, false, "zero_overlap");
        }
        double prec = (double) overlap / p.size();
        double rec = (double) overlap / g.size();
        double f1 = 2.0 * prec * rec / (prec + rec);
        return new ScoreResult(f1, f1 >= 0.8, String.format(Locale.US, "f1=%.3f", f1));
    }

    private static Set<String> tokenize(String s) {
        if (s == null || s.isBlank()) {
            return Collections.emptySet();
        }
        String[] parts = NON_ALNUM.split(s.toLowerCase(Locale.ROOT));
        Set<String> out = new LinkedHashSet<>();
        for (String part : parts) {
            if (!part.isBlank()) {
                out.add(part);
            }
        }
        return out;
    }

    private static String assembleHaystackWithNeedles(int targetChars, List<String> needles, Random rng) {
        int slots = Math.max(1, needles.size());
        int chunkTarget = Math.max(120, targetChars / (slots + 1));
        StringBuilder sb = new StringBuilder(targetChars + 1024);
        int seq = 1;
        for (int i = 0; i <= slots; i++) {
            int startLen = sb.length();
            while (sb.length() - startLen < chunkTarget) {
                String topic = FILLER_TOPICS[rng.nextInt(FILLER_TOPICS.length)];
                String template = FILLER_OBSERVATIONS[rng.nextInt(FILLER_OBSERVATIONS.length)];
                String line = String.format(Locale.US, template,
                        seq++,
                        topic.replace(' ', '-'),
                        40.0 + rng.nextDouble() * 55.0,
                        4 + rng.nextInt(60));
                sb.append(line).append('\n');
            }
            if (i < slots) {
                sb.append('\n').append(needles.get(i)).append("\n\n");
            }
        }
        return sb.toString();
    }

    private static List<JsonNode> loadExternalMrcr(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return List.of();
        }
        List<JsonNode> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (!t.isEmpty()) {
                    out.add(OM.readTree(t));
                }
            }
        } catch (IOException ignored) {
            return List.of();
        }
        return out;
    }

    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return Math.max(1, (int) Math.ceil(text.length() / CHARS_PER_TOKEN));
    }

    public static String formatK(int tokens) {
        if (tokens >= 1_048_576 && tokens % 1_048_576 == 0) {
            return (tokens / 1_048_576) + "M";
        }
        if (tokens >= 1024 && tokens % 1024 == 0) {
            return (tokens / 1024) + "K";
        }
        if (tokens >= 1000 && tokens % 1000 == 0) {
            return (tokens / 1000) + "K";
        }
        return String.valueOf(tokens);
    }
}
