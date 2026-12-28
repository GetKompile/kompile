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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LongContextEconomicsNativeEvalTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();
    private static final Pattern PASSKEY_PATTERN =
            Pattern.compile("The verified passkey for (VAULT_[A-Z]_\\d+) is ([0-9]{6}-[A-Z]{2})");
    private static final Pattern CALIBRATION_PATTERN =
            Pattern.compile("Primary cluster calibration token is (ALPHA-[0-9]{4})");

    @Test
    void nativeTaskGeneratorAndEconomicsModelWorkWithoutScripts() {
        LongContextTaskGenerator.EvalCase niah = LongContextTaskGenerator.buildRulerNiah(4096, 0, new Random(42L));
        assertEquals(3, niah.expectedNeedles().size());
        assertEquals(1.0, LongContextTaskGenerator.score(niah, String.join("\n", niah.expectedNeedles())).score(), 1e-6);

        LongContextTaskGenerator.EvalCase vt = LongContextTaskGenerator.buildRulerVariableTracking(4096, 0, new Random(7L));
        assertEquals(1.0, LongContextTaskGenerator.score(vt, vt.referenceAnswer()).score(), 1e-6);

        LongContextTaskGenerator.EvalCase mrcr = LongContextTaskGenerator.buildSyntheticMrcr(4096, 0, new Random(9L));
        assertEquals(1.0, LongContextTaskGenerator.score(mrcr, mrcr.referenceAnswer()).score(), 1e-6);

        LongContextTaskGenerator.EvalCase lb = LongContextTaskGenerator.buildSyntheticLongBenchChoice(4096, 0, new Random(11L));
        assertEquals(1.0, LongContextTaskGenerator.score(lb, lb.referenceAnswer()).score(), 1e-6);

        LongContextEconomicsModel.TcoConfig lowPower =
                LongContextEconomicsModel.presetOrDefault("b300-8x-kv100-lowpower", false);
        LongContextEconomicsModel.TcoConfig highColo =
                LongContextEconomicsModel.presetOrDefault("b300-8x-kv100-highcolo", false);
        assertTrue(highColo.totalHourlyCostUsd() > lowPower.totalHourlyCostUsd());
        assertTrue(highColo.kvChassisDragPerHourUsd() > lowPower.kvChassisDragPerHourUsd());

        LongContextEconomicsModel.UnitEconomicsResult pass = LongContextEconomicsModel.computeUnitEconomics(
                lowPower, 12000.0, 0L, 0L, 0L, 0L, 0.99, 1.0);
        assertTrue(pass.meetsQualityFloor());
        assertTrue(pass.grossMarginPct() > 50.0);

        List<LongContextEconomicsModel.TokenLogprob> ref = List.of(
                new LongContextEconomicsModel.TokenLogprob("A", -0.1, Map.of("A", -0.1, "B", -2.3)));
        List<LongContextEconomicsModel.TokenLogprob> drifted = List.of(
                new LongContextEconomicsModel.TokenLogprob("A", -0.7, Map.of("A", -0.7, "B", -0.7)));
        assertEquals(0.0, LongContextEconomicsModel.computeLogprobDrift(ref, ref).meanKlDivergence(), 1e-6);
        assertTrue(LongContextEconomicsModel.computeLogprobDrift(ref, drifted).meanKlDivergence() > 0.05);
    }

    @Test
    void builtinEvalServiceRunsLongContextNativelyWithZeroRunShScript(@TempDir Path tempDir) throws Exception {
        // Empty workspace with NO evals/run.sh anywhere
        Path emptyWorkspace = tempDir.resolve("empty-project");
        Path jobsDir = tempDir.resolve("jobs");
        Path runsDir = tempDir.resolve("runs");
        BuiltinEvalService service = new BuiltinEvalService(emptyWorkspace, jobsDir, null);

        ObjectNode cat = service.catalog("long-context", null);
        assertTrue(cat.path("ok").asBoolean());
        assertTrue(cat.path("evalsAvailable").asBoolean());
        assertTrue(cat.path("suites").size() >= 4);
        assertTrue(cat.path("suites").get(0).path("nativeBuiltin").asBoolean());

        // Dry run uses native kompile eval long-context command, never evals/run.sh
        BuiltinEvalService.RunRequest dryReq = new BuiltinEvalService.RunRequest(
                "long-context-economics", List.of("bf16-baseline", "int4-kv"), 1, null, 2,
                "kompile-serving", "kompile-serving", null, null, "qwen2.5-7b-local", null,
                "http://127.0.0.1:8080/v1", null, null, null, null, null, null, null,
                null, null, null, null, runsDir.toString(), "lc-dry", "bf16-baseline",
                null, null, null, null, null, true, null, null,
                List.of("--context-buckets", "4K,16K", "--tco-preset", "b300-8x-kv100-lowpower"));
        ObjectNode dryRes = service.startRun(dryReq);
        assertTrue(dryRes.path("nativeBuiltin").asBoolean());
        assertTrue(dryRes.path("commandLine").asText().startsWith("kompile eval long-context"));
        assertFalse(dryRes.path("commandLine").asText().contains("run.sh"));

        // Direct Picocli subcommand kompile eval long-context --plan-only
        int planRc = new CommandLine(new EvalCommand()).execute(
                "long-context", "--suite", "long-context-economics", "--plan-only",
                "--context-buckets", "32K,128K,256K", "--concurrency", "1,4",
                "--tco-preset", "b300-8x-kv100-lowpower", "--json");
        assertEquals(0, planRc);

        // Live end-to-end native execution against mock Kompile serving endpoints (zero evals/run.sh)
        HttpServer bf16 = startMockKompileServing("NONE", false, 0.42, false);
        HttpServer int4 = startMockKompileServing("INT4", true, 0.18, true);
        try {
            String armBases = "bf16-baseline=http://127.0.0.1:" + bf16.getAddress().getPort() + "/v1,"
                    + "int4-kv=http://127.0.0.1:" + int4.getAddress().getPort() + "/v1";
            BuiltinEvalService.RunRequest liveReq = new BuiltinEvalService.RunRequest(
                    "long-context-economics", List.of("bf16-baseline", "int4-kv"), 1, null, null,
                    "kompile-serving", "kompile-serving", null, null, "qwen2.5-7b-local", null,
                    null, null, null, null, null, null, null, null,
                    null, null, null, null, runsDir.toString(), "lc-native-smoke", "bf16-baseline",
                    null, null, null, null, null, false, true, 60,
                    List.of(
                            "--context-buckets", "1024,2048",
                            "--concurrency", "1,2",
                            "--tasks", "ruler-niah,kl-probe",
                            "--tco-preset", "workstation-1x-gpu",
                            "--arm-api-base", armBases));

            ObjectNode runRes = service.startRun(liveReq);
            assertEquals("completed", runRes.path("job").path("status").asText(),
                    "Native eval job failed: " + runRes.path("job").path("logTail").asText());

            ObjectNode reportDetail = service.getReport("lc-native-smoke");
            assertTrue(reportDetail.path("ok").asBoolean());
            assertTrue(reportDetail.has("economics"));
            JsonNode econ = reportDetail.path("economics");
            assertEquals(LongContextEconomicsRunner.ECONOMICS_SCHEMA, econ.path("schema").asText());
            assertEquals(2, econ.path("armEconomics").size());
            assertEquals("NONE", econ.path("armEconomics").get(0).path("kvCacheQuantFormat").asText());
            assertEquals("INT4", econ.path("armEconomics").get(1).path("kvCacheQuantFormat").asText());
            assertTrue(econ.path("armEconomics").get(1).path("hostSwapEnabled").asBoolean());
            assertTrue(econ.path("armEconomics").get(1).path("meanKlDivergence").asDouble() > 0.05);

            ObjectNode list = service.listReports("long-context", "lc-native-smoke", 20);
            assertEquals(1, list.path("total").asInt());
            JsonNode summary = list.path("reports").get(0);
            assertTrue(summary.path("hasEconomics").asBoolean());
            assertEquals("qwen2.5-7b-local", summary.path("targetModel").asText());
        } finally {
            bf16.stop(0);
            int4.stop(0);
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
            StringBuilder prompt = new StringBuilder();
            for (JsonNode m : req.path("messages")) {
                prompt.append(m.path("content").asText("")).append('\n');
            }
            boolean wantLogprobs = req.path("logprobs").asBoolean(false);
            StringBuilder answer = new StringBuilder();
            Matcher pm = PASSKEY_PATTERN.matcher(prompt.toString());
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
                Matcher cm = CALIBRATION_PATTERN.matcher(prompt.toString());
                String code = cm.find() ? cm.group(1) : "ALPHA-0000";
                answer.append("Token ").append(code).append(" with 50 ms TPOT and 98.0% floor.");
            }
            String lpJson = "null";
            if (wantLogprobs) {
                lpJson = simulateDrift
                        ? "{\"content\":[{\"token\":\"Token\",\"logprob\":-0.75,\"top_logprobs\":[{\"token\":\"Token\",\"logprob\":-0.75},{\"token\":\"Key\",\"logprob\":-0.65}]}]}"
                        : "{\"content\":[{\"token\":\"Token\",\"logprob\":-0.05,\"top_logprobs\":[{\"token\":\"Token\",\"logprob\":-0.05},{\"token\":\"Key\",\"logprob\":-3.10}]}]}";
            }
            String sse = "data: {\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":"
                    + OM.writeValueAsString(answer.toString().trim()) + "}}]}\n\n"
                    + "data: {\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"logprobs\":"
                    + lpJson + ",\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1024,\"completion_tokens\":24,\"total_tokens\":1048}}\n\n"
                    + "data: [DONE]\n\n";
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        return server;
    }
}
