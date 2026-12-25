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
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LongContextEconomicsBenchmarkTest {

    private static final ObjectMapper OM = new ObjectMapper();
    private static final Pattern PASSKEY_PATTERN = Pattern.compile("The verified passkey for (VAULT_[A-Z]_\\d+) is ([0-9]{6}-[A-Z]{2})");
    private static final Pattern CALIBRATION_PATTERN = Pattern.compile("Primary cluster calibration token is (ALPHA-[0-9]{4})");

    @Test
    void taskGeneratorBuildsDeterministicScalesAndScoresAccurately() {
        Random rng = new Random(42L);
        LongContextTaskGenerator.EvalCase niah = LongContextTaskGenerator.buildRulerNiah(4096, 0, rng);
        assertEquals("ruler-niah", niah.taskType());
        assertEquals(3, niah.expectedNeedles().size());
        assertTrue(niah.estimatedPromptTokens() >= 3500);

        String perfectAnswer = String.join("\n", niah.expectedNeedles());
        LongContextTaskGenerator.ScoreResult perfect = LongContextTaskGenerator.score(niah, perfectAnswer);
        assertEquals(1.0, perfect.score(), 1e-6);
        assertTrue(perfect.valid());

        LongContextTaskGenerator.ScoreResult partial = LongContextTaskGenerator.score(niah, niah.expectedNeedles().get(0));
        assertEquals(1.0 / 3.0, partial.score(), 1e-6);
        assertFalse(partial.valid());

        LongContextTaskGenerator.EvalCase vt = LongContextTaskGenerator.buildRulerVariableTracking(4096, 0, new Random(7L));
        assertEquals(1.0, LongContextTaskGenerator.score(vt, vt.referenceAnswer()).score(), 1e-6);

        LongContextTaskGenerator.EvalCase mrcr = LongContextTaskGenerator.buildSyntheticMrcr(4096, 0, new Random(9L));
        assertEquals(1.0, LongContextTaskGenerator.score(mrcr, mrcr.referenceAnswer()).score(), 1e-6);

        LongContextTaskGenerator.EvalCase lb = LongContextTaskGenerator.buildSyntheticLongBenchChoice(4096, 0, new Random(11L));
        assertEquals(1.0, LongContextTaskGenerator.score(lb, lb.referenceAnswer()).score(), 1e-6);
    }

    @Test
    void unitEconomicsModelCapturesKvChassisDragQualityFloorAndPareto() {
        LongContextEconomicsModel.TcoConfig lowPower = LongContextEconomicsModel.presetOrDefault("b300-8x-kv100-lowpower", false);
        LongContextEconomicsModel.TcoConfig highColo = LongContextEconomicsModel.presetOrDefault("b300-8x-kv100-highcolo", false);
        assertTrue(highColo.totalHourlyCostUsd() > lowPower.totalHourlyCostUsd());
        assertTrue(highColo.kvChassisDragPerHourUsd() > lowPower.kvChassisDragPerHourUsd());

        LongContextEconomicsModel.UnitEconomicsResult passing = LongContextEconomicsModel.computeUnitEconomics(
                lowPower, 12000.0, 0L, 0L, 0L, 0L, 0.99, 1.0);
        assertTrue(passing.meetsQualityFloor());
        assertTrue(passing.costPer1MValidSlaTokensUsd() > 0.0 && passing.costPer1MValidSlaTokensUsd() < 1.0);
        assertEquals(lowPower.premiumSellPricePer1M(), passing.realizedSellPricePer1MUsd(), 1e-6);
        assertTrue(passing.grossMarginPct() > 50.0);

        // Quality below 98% floor drops to degraded sell price tier
        LongContextEconomicsModel.UnitEconomicsResult degraded = LongContextEconomicsModel.computeUnitEconomics(
                lowPower, 12000.0, 0L, 0L, 0L, 0L, 0.85, 1.0);
        assertFalse(degraded.meetsQualityFloor());
        assertEquals(lowPower.degradedSellPricePer1M(), degraded.realizedSellPricePer1MUsd(), 1e-6);

        // KL divergence & perplexity drift
        List<LongContextEconomicsModel.TokenLogprob> ref = List.of(
                new LongContextEconomicsModel.TokenLogprob("A", -0.1, Map.of("A", -0.1, "B", -2.3)),
                new LongContextEconomicsModel.TokenLogprob("B", -0.2, Map.of("B", -0.2, "A", -1.7)));
        List<LongContextEconomicsModel.TokenLogprob> drifted = List.of(
                new LongContextEconomicsModel.TokenLogprob("A", -0.5, Map.of("A", -0.5, "B", -0.9)),
                new LongContextEconomicsModel.TokenLogprob("A", -0.6, Map.of("B", -0.8, "A", -0.6)));
        LongContextEconomicsModel.LogprobDriftMetrics same = LongContextEconomicsModel.computeLogprobDrift(ref, ref);
        assertEquals(0.0, same.meanKlDivergence(), 1e-6);
        assertEquals(0.0, same.perplexityDriftPct(), 1e-6);
        assertEquals(1.0, same.top1AgreementRate(), 1e-6);

        LongContextEconomicsModel.LogprobDriftMetrics diff = LongContextEconomicsModel.computeLogprobDrift(ref, drifted);
        assertTrue(diff.available());
        assertTrue(diff.meanKlDivergence() > 0.05);
        assertTrue(diff.perplexityDriftPct() > 10.0);
        assertEquals(0.5, diff.top1AgreementRate(), 1e-6);

        // Pareto frontier
        List<LongContextEconomicsModel.ParetoPoint> pts = LongContextEconomicsModel.computeQualityCostPareto(List.of(
                new LongContextEconomicsModel.ParetoPoint("p1", "a", 4096, 1, 0.90, 40.0, 0.50, true, false),
                new LongContextEconomicsModel.ParetoPoint("p2", "b", 4096, 2, 0.85, 50.0, 0.80, false, false), // dominated
                new LongContextEconomicsModel.ParetoPoint("p3", "c", 4096, 4, 0.99, 60.0, 1.00, true, false)
        ));
        assertTrue(pts.stream().filter(p -> p.id().equals("p1")).findFirst().orElseThrow().paretoOptimal());
        assertFalse(pts.stream().filter(p -> p.id().equals("p2")).findFirst().orElseThrow().paretoOptimal());
        assertTrue(pts.stream().filter(p -> p.id().equals("p3")).findFirst().orElseThrow().paretoOptimal());
    }

    @Test
    void endToEndServingSweepCapturesTelemetryLogprobDriftAndWritesReports(@TempDir Path tempDir) throws Exception {
        HttpServer bf16Server = startMockKompileServing("NONE", false, 0.42, false);
        HttpServer int4Server = startMockKompileServing("INT4", true, 0.18, true);
        try {
            String bf16Base = "http://127.0.0.1:" + bf16Server.getAddress().getPort() + "/v1";
            String int4Base = "http://127.0.0.1:" + int4Server.getAddress().getPort() + "/v1";

            LongContextEconomicsModel.TcoConfig tco = LongContextEconomicsModel.presetOrDefault("workstation-1x-gpu", false);
            LongContextEconomicsBenchmarkRunner.Config cfg = new LongContextEconomicsBenchmarkRunner.Config(
                    "long-context-economics",
                    List.of(1024, 2048),
                    List.of(1, 2),
                    List.of("ruler-niah", "kl-probe"),
                    1,
                    2,
                    5,
                    5000.0,
                    200.0,
                    0.0,
                    12345L,
                    false,
                    "qwen2.5-7b-local",
                    "kompile-serving",
                    "kompile-serving",
                    tco,
                    null,
                    null);

            // Verify budget plan works without sending requests
            LongContextEconomicsBenchmarkRunner.BudgetPlan plan = LongContextEconomicsBenchmarkRunner.planBudget(cfg, 2);
            assertTrue(plan.estimatedInputTokensAllArms() > 0);
            assertTrue(plan.renderText(cfg).contains("Dry Run"));

            Map<String, Supplier<LongContextEconomicsBenchmarkRunner.LongContextClient>> arms = new LinkedHashMap<>();
            arms.put("bf16-baseline", () -> LongContextEconomicsBenchmarkRunner.openAiServingClient(
                    bf16Base, "", "qwen2.5-7b-local", Duration.ofSeconds(15)));
            arms.put("int4-kv", () -> LongContextEconomicsBenchmarkRunner.openAiServingClient(
                    int4Base, "", "qwen2.5-7b-local", Duration.ofSeconds(15)));

            LongContextEconomicsBenchmarkRunner.RunResult result = LongContextEconomicsBenchmarkRunner.run(
                    cfg, arms, "bf16-baseline", tempDir, "lc-smoke");

            assertTrue(Files.isRegularFile(result.compareJsonPath()));
            assertTrue(Files.isRegularFile(result.compareMdPath()));
            assertTrue(Files.isRegularFile(result.economicsJsonPath()));

            JsonNode econJson = OM.readTree(result.economicsJsonPath().toFile());
            assertEquals(LongContextEconomicsBenchmarkRunner.ECONOMICS_SCHEMA, econJson.path("schema").asText());
            assertEquals(2, econJson.path("armEconomics").size());

            LongContextEconomicsBenchmarkRunner.ArmEconomicsSummary bf16 = result.economics().armEconomics().get(0);
            LongContextEconomicsBenchmarkRunner.ArmEconomicsSummary int4 = result.economics().armEconomics().get(1);
            assertEquals("NONE", bf16.kvCacheQuantFormat());
            assertEquals("INT4", int4.kvCacheQuantFormat());
            assertTrue(int4.hostSwapEnabled());
            assertTrue(bf16.meetsQualityFloorAtMaxContext());
            assertEquals(0.0, bf16.meanKlDivergence(), 1e-6);
            assertTrue(int4.meanKlDivergence() > 0.05, "Expected measurable KL drift on drifted INT4 arm");
            assertFalse(result.economics().paretoQualityCost().isEmpty());
            assertFalse(result.economics().paretoInteractivityCost().isEmpty());

            String md = Files.readString(result.compareMdPath(), StandardCharsets.UTF_8);
            assertTrue(md.contains("Long-Context Economics & Unit Margin Summary"));
            assertTrue(md.contains("Quality Degradation vs. Context Length"));
            assertTrue(md.contains("Serving Goodput & SLA Collapse Matrix"));
        } finally {
            bf16Server.stop(0);
            int4Server.stop(0);
        }
    }

    private static HttpServer startMockKompileServing(
            String kvQuantFormat, boolean hostSwap, double kvUtil, boolean simulateDrift) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/serving/stats", exchange -> {
            String json = String.format(Locale.US,
                    "{\"status\":\"ok\",\"servingEngine\":\"kompile-sdk-serving\",\"kvCacheQuantFormat\":\"%s\","
                            + "\"activeKvQuantFormat\":\"%s\",\"enableKvHostSwap\":%s,\"kvPoolUtilization\":%.2f,"
                            + "\"activeKvMemoryBytes\":1048576,\"kvCompressionRatio\":%.1f,"
                            + "\"batchStats\":{\"activeStreams\":1,\"queuedStreams\":0,\"preemptionsExecuted\":0}}",
                    kvQuantFormat, kvQuantFormat, hostSwap, kvUtil, "INT4".equals(kvQuantFormat) ? 4.0 : 1.0);
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = OM.readTree(body);
            String prompt = "";
            for (JsonNode m : req.path("messages")) {
                prompt += m.path("content").asText("") + "\n";
            }
            boolean wantLogprobs = req.path("logprobs").asBoolean(false);
            StringBuilder answer = new StringBuilder();
            Matcher pm = PASSKEY_PATTERN.matcher(prompt);
            int found = 0;
            while (pm.find()) {
                if (simulateDrift && found == 0 && prompt.length() > 6000) {
                    answer.append(pm.group(1)).append("=CORRUPTED\n");
                } else {
                    answer.append(pm.group(1)).append('=').append(pm.group(2)).append('\n');
                }
                found++;
            }
            if (found == 0) {
                Matcher cm = CALIBRATION_PATTERN.matcher(prompt);
                String code = cm.find() ? cm.group(1) : "ALPHA-0000";
                answer.append("Token ").append(code).append(" with 50 ms TPOT and 98.0% floor.");
            }
            String text = answer.toString().trim();
            String lpJson = "null";
            if (wantLogprobs) {
                if (simulateDrift) {
                    lpJson = "{\"content\":[{\"token\":\"Token\",\"logprob\":-0.75,\"top_logprobs\":[{\"token\":\"Token\",\"logprob\":-0.75},{\"token\":\"Key\",\"logprob\":-0.65}]}]}";
                } else {
                    lpJson = "{\"content\":[{\"token\":\"Token\",\"logprob\":-0.05,\"top_logprobs\":[{\"token\":\"Token\",\"logprob\":-0.05},{\"token\":\"Key\",\"logprob\":-3.10}]}]}";
                }
            }
            String chunk1 = "data: {\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":"
                    + OM.writeValueAsString(text) + "}}]}\n\n";
            String chunk2 = "data: {\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"logprobs\":"
                    + lpJson + ",\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1024,\"completion_tokens\":24,\"total_tokens\":1048}}\n\n";
            String done = "data: [DONE]\n\n";
            byte[] sse = (chunk1 + chunk2 + done).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, sse.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(sse);
            }
        });
        server.start();
        return server;
    }
}
