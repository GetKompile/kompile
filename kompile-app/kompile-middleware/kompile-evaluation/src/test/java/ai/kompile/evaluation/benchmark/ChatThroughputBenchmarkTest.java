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

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 100% offline unit tests for {@link ChatThroughputBenchmarkRunner} using loopback mock SSE
 * HTTP servers ({@code 127.0.0.1:0}) and deterministic stub streaming clients. Makes zero
 * external network calls and spends zero LLM tokens.
 */
class ChatThroughputBenchmarkTest {

    private static final ObjectMapper OM = new ObjectMapper();

    @Test
    void openAiStreamingClientMeasuresTtftTtfatItlAndExactUsage() throws Exception {
        AtomicReference<JsonNode> capturedBody = new AtomicReference<>();
        AtomicReference<String> capturedAuth = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String reqStr = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedBody.set(OM.readTree(reqStr));

            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                sleepQuietly(25);
                writeSse(os, "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"thinking...\"}}]}\n\n");
                sleepQuietly(35);
                writeSse(os, "data: {\"choices\":[{\"delta\":{\"content\":\"Hello \"}}]}\n\n");
                sleepQuietly(15);
                writeSse(os, "data: {\"choices\":[{\"delta\":{\"content\":\"streaming \"}}]}\n\n");
                sleepQuietly(15);
                writeSse(os, "data: {\"choices\":[{\"delta\":{\"content\":\"world\"}}]}\n\n");
                sleepQuietly(15);
                writeSse(os, "data: {\"choices\":[{\"delta\":{\"content\":\"!\"}}]}\n\n");
                writeSse(os, "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":40,"
                        + "\"prompt_tokens_details\":{\"cached_tokens\":80},"
                        + "\"completion_tokens_details\":{\"reasoning_tokens\":10}}}\n\n");
                writeSse(os, "data: [DONE]\n\n");
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            try (ChatThroughputBenchmarkRunner.StreamingChatClient client =
                         ChatThroughputBenchmarkRunner.openAiStreamingClient("sk-test-local", "mock-model", baseUrl, 30)) {
                ChatThroughputBenchmarkRunner.StreamRequest req = new ChatThroughputBenchmarkRunner.StreamRequest(
                        "speed-1", "explain",
                        List.of(new ChatThroughputBenchmarkRunner.ChatMessage("user", "Say hello")),
                        "You are concise.", false, 64, false);
                ChatThroughputBenchmarkRunner.StreamSample s = client.stream(req);

                assertFalse(s.isError(), "Unexpected error: " + s.error());
                assertFalse(s.tokenCountsEstimated(), "Usage chunk should mark exact tokens");
                assertEquals("Bearer sk-test-local", capturedAuth.get());
                assertTrue(capturedBody.get().path("stream").asBoolean());
                assertTrue(capturedBody.get().path("stream_options").path("include_usage").asBoolean());
                assertEquals(64, capturedBody.get().path("max_tokens").asInt());

                assertEquals(120L, s.inputTokens());
                assertEquals(40L, s.outputTokens());
                assertEquals(80L, s.cacheReadTokens());
                assertEquals(10L, s.thoughtTokens());
                assertEquals("Hello streaming world!", s.text());

                assertTrue(s.ttftMs() >= 15.0, "TTFT should reflect first reasoning chunk: " + s.ttftMs());
                assertTrue(s.ttfatMs() > s.ttftMs(), "TTFAT should exceed TTFT after thinking gap: "
                        + s.ttfatMs() + " vs " + s.ttftMs());
                assertTrue(s.outputTokPerSec() > 0.0);
                assertTrue(s.prefillTokPerSec() > 0.0);
                assertTrue(s.tpotMs() > 0.0);
                assertTrue(s.itlP50Ms() > 0.0);
                assertTrue(s.itlP95Ms() >= s.itlP50Ms());
                assertTrue(s.itlP99Ms() >= s.itlP95Ms());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anthropicStreamingClientMeasuresCacheControlAndCacheSpeedup(@TempDir Path tmpDir) throws Exception {
        AtomicInteger turn = new AtomicInteger(0);
        AtomicReference<JsonNode> firstBody = new AtomicReference<>();
        AtomicReference<String> capturedApiKey = new AtomicReference<>();
        AtomicReference<String> capturedVersion = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            int n = turn.incrementAndGet();
            capturedApiKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            capturedVersion.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
            JsonNode body = OM.readTree(exchange.getRequestBody().readAllBytes());
            if (n == 1) {
                firstBody.set(body);
            }

            boolean cold = (n == 1);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                sleepQuietly(cold ? 95 : 15);
                if (cold) {
                    writeSse(os, "event: message_start\n"
                            + "data: {\"type\":\"message_start\",\"message\":{\"usage\":{"
                            + "\"input_tokens\":50,\"cache_creation_input_tokens\":1600,\"cache_read_input_tokens\":0}}}\n\n");
                } else {
                    writeSse(os, "event: message_start\n"
                            + "data: {\"type\":\"message_start\",\"message\":{\"usage\":{"
                            + "\"input_tokens\":40,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":1600}}}\n\n");
                }
                writeSse(os, "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"plan\"}}\n\n");
                sleepQuietly(15);
                writeSse(os, "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"Cached \"}}\n\n");
                sleepQuietly(10);
                writeSse(os, "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"answer.\"}}\n\n");
                writeSse(os, "event: message_delta\n"
                        + "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":48}}\n\n");
                writeSse(os, "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n");
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ChatThroughputBenchmarkRunner.Config cfg = new ChatThroughputBenchmarkRunner.Config(
                    "chat-cache", 3, 0, 64, List.of(), List.of(1), 2,
                    2000.0, 50.0, 0.0, 0.0, 0.0, false);

            Map<String, Supplier<ChatThroughputBenchmarkRunner.StreamingChatClient>> arms = new LinkedHashMap<>();
            arms.put("direct-api", () -> ChatThroughputBenchmarkRunner.anthropicStreamingClient(
                    "sk-ant-local", "claude-sonnet-4-6", baseUrl, 30));

            BenchmarkComparisonReport.ComparisonDocument doc = ChatThroughputBenchmarkRunner.run(
                    cfg, arms, "direct-api", tmpDir, "cache-mock");

            assertEquals("sk-ant-local", capturedApiKey.get());
            assertNotNull(capturedVersion.get());
            assertTrue(firstBody.get().path("stream").asBoolean());
            assertEquals("ephemeral",
                    firstBody.get().path("system").path(0).path("cache_control").path("type").asText());

            assertEquals(1, doc.arms().size());
            BenchmarkComparisonReport.ArmReport arm = doc.arms().get(0);
            assertEquals(0, arm.errors());
            assertEquals(3, arm.totalCases());
            assertTrue(arm.metrics().get("cache_read_ratio") > 0.5,
                    "Expected high cache_read_ratio: " + arm.metrics());
            assertTrue(arm.metrics().get("ttft_speedup_x") > 1.5,
                    "Expected warm TTFT speedup > 1.5x: " + arm.metrics());

            Path mdPath = tmpDir.resolve("cache-mock-compare.md");
            Path jsonPath = tmpDir.resolve("cache-mock-compare.json");
            assertTrue(Files.isRegularFile(mdPath));
            assertTrue(Files.isRegularFile(jsonPath));
            String md = Files.readString(mdPath, StandardCharsets.UTF_8);
            assertTrue(md.contains("## Per-Request Streaming Telemetry"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void allSuitesAndKompileVsDirectComparisonReports(@TempDir Path tmpDir) throws Exception {
        // 1. chat-speed: kompile-chat vs direct-api A/B comparison
        ChatThroughputBenchmarkRunner.Config speedCfg = new ChatThroughputBenchmarkRunner.Config(
                "chat-speed", 3, 1, 128, List.of(), List.of(1), 2,
                2000.0, 50.0, 0.0, 0.0, 0.0, false);

        Map<String, Supplier<ChatThroughputBenchmarkRunner.StreamingChatClient>> speedArms = new LinkedHashMap<>();
        speedArms.put("kompile-chat", () -> stubClient(45.0, 12.0, 4, 80, 0));
        speedArms.put("direct-api", () -> stubClient(20.0, 10.0, 4, 80, 0));

        BenchmarkComparisonReport.ComparisonDocument speedDoc = ChatThroughputBenchmarkRunner.run(
                speedCfg, speedArms, "direct-api", tmpDir, "speed-ab");
        assertEquals(2, speedDoc.arms().size());
        assertFalse(speedDoc.paired().isEmpty());
        for (BenchmarkComparisonReport.ArmReport arm : speedDoc.arms()) {
            assertEquals(3, arm.totalCases());
            assertEquals(0, arm.errors());
            assertTrue(arm.metrics().get("output_tok_per_s") > 0.0);
            assertTrue(arm.metrics().get("ttft_p50_ms") > 0.0);
            assertTrue(arm.metrics().get("tpot_p50_ms") > 0.0);
            assertTrue(arm.metrics().get("itl_p95_ms") > 0.0);
        }

        // 2. chat-prefill: prompt length sweep
        ChatThroughputBenchmarkRunner.Config prefillCfg = new ChatThroughputBenchmarkRunner.Config(
                "chat-prefill", 2, 0, 32, List.of(256, 1024), List.of(1), 2,
                2000.0, 50.0, 0.0, 0.0, 0.0, false);
        BenchmarkComparisonReport.ComparisonDocument prefillDoc = ChatThroughputBenchmarkRunner.run(
                prefillCfg,
                Map.of("kompile-chat", () -> stubClient(30.0, 8.0, 3, 32, 0)),
                "kompile-chat", tmpDir, "prefill-ab");
        assertEquals("prefill_tok_per_s", prefillDoc.arms().get(0).primaryMetricName());
        assertEquals(2, prefillDoc.arms().get(0).totalCases());
        assertTrue(prefillDoc.arms().get(0).primaryScore() > 0.0);

        // 3. chat-concurrency: parallel throughput + interactive SLO goodput differentiation
        ChatThroughputBenchmarkRunner.Config concCfg = new ChatThroughputBenchmarkRunner.Config(
                "chat-concurrency", 4, 0, 64, List.of(), List.of(1, 2), 2,
                100.0, 20.0, 0.0, 0.0, 0.0, false);
        Map<String, Supplier<ChatThroughputBenchmarkRunner.StreamingChatClient>> concArms = new LinkedHashMap<>();
        concArms.put("fast-arm", () -> stubClient(20.0, 5.0, 4, 60, 0));
        concArms.put("slow-arm", () -> stubClient(140.0, 35.0, 4, 20, 0));

        BenchmarkComparisonReport.ComparisonDocument concDoc = ChatThroughputBenchmarkRunner.run(
                concCfg, concArms, "fast-arm", tmpDir, "conc-ab");
        assertEquals("system_output_tok_per_s", concDoc.arms().get(0).primaryMetricName());
        double fastGoodput = concDoc.arms().get(0).metrics().get("goodput_rate");
        double slowGoodput = concDoc.arms().get(1).metrics().get("goodput_rate");
        assertEquals(1.0, fastGoodput, 0.001, "Fast arm should meet TTFT/TPOT SLO");
        assertEquals(0.0, slowGoodput, 0.001, "Slow arm should violate TTFT/TPOT SLO");
    }

    @Test
    void planOnlyMakesZeroRequestsAndMaxCostCircuitBreakerHaltsEarly(@TempDir Path tmpDir) throws Exception {
        // 1. planOnly=true makes 0 requests and prints worst-case USD budget
        AtomicInteger planCalls = new AtomicInteger(0);
        ChatThroughputBenchmarkRunner.Config planCfg = new ChatThroughputBenchmarkRunner.Config(
                "chat-speed", 5, 1, 256, List.of(), List.of(1), 3,
                2000.0, 50.0, 0.50, 3.0, 15.0, true);

        ChatThroughputBenchmarkRunner.BudgetPlan plan = ChatThroughputBenchmarkRunner.planBudget(planCfg, 2);
        assertEquals(5, plan.requestsPerArm());
        assertEquals(1, plan.warmupPerArm());
        assertEquals(2, plan.armCount());
        assertNotNull(plan.estimatedMaxCostUsd());
        assertTrue(plan.estimatedMaxCostUsd() > 0.0);
        String rendered = plan.renderText();
        assertTrue(rendered.contains("Zero Requests Sent"));
        assertTrue(rendered.contains("Estimated worst-case cost ceiling:"));

        BenchmarkComparisonReport.ComparisonDocument planDoc = ChatThroughputBenchmarkRunner.run(
                planCfg,
                Map.of("kompile-chat", () -> {
                    planCalls.incrementAndGet();
                    return stubClient(10.0, 5.0, 2, 16, 0);
                }),
                "kompile-chat", tmpDir, "plan-only");
        assertEquals(0, planCalls.get(), "planOnly=true must NEVER instantiate or invoke a client");
        assertEquals(0, planDoc.arms().get(0).totalCases());

        // 2. maxCostUsd circuit breaker halts early before completing all 5 cases
        AtomicInteger liveCalls = new AtomicInteger(0);
        // Each request emits 1000 input + 200 output tokens -> at $10/1M in + $30/1M out = $0.016/req
        // With maxCostUsd = 0.025, it should stop after 2 requests (before 5).
        ChatThroughputBenchmarkRunner.Config capCfg = new ChatThroughputBenchmarkRunner.Config(
                "chat-speed", 5, 0, 200, List.of(), List.of(1), 2,
                2000.0, 50.0, 0.025, 10.0, 30.0, false);

        BenchmarkComparisonReport.ComparisonDocument capDoc = ChatThroughputBenchmarkRunner.run(
                capCfg,
                Map.of("kompile-chat", () -> req -> {
                    liveCalls.incrementAndGet();
                    return new ChatThroughputBenchmarkRunner.StreamSample(
                            req.caseId(), req.category(), 1, 4000,
                            1000, 200, 0, 0, 0, false,
                            20.0, 20.0, 220.0, 200.0,
                            1000.0, 50000.0, 1.0, 1.0, 1.0, 1.0,
                            10, "ok", null);
                }),
                "kompile-chat", tmpDir, "cap-test");
        assertTrue(liveCalls.get() < 5, "Circuit breaker should halt before all 5 cases, ran: " + liveCalls.get());
        assertEquals(liveCalls.get(), capDoc.arms().get(0).totalCases());
        String md = Files.readString(tmpDir.resolve("cap-test-compare.md"), StandardCharsets.UTF_8);
        assertTrue(md.contains("Budget circuit breaker triggered:"));
    }

    @Test
    void benchmarkCliPlanOnlyExitsCleanlyWithoutNetworkOrCredentials() throws Exception {
        BenchmarkCli.main(new String[]{
                "chat-speed",
                "--plan-only",
                "--arms", "kompile-chat,direct-api",
                "--provider", "openrouter",
                "--model", "openai/gpt-4o-mini",
                "--max-tokens", "256",
                "--input-price-per-1m", "0.15",
                "--output-price-per-1m", "0.60"
        });
    }

    private static ChatThroughputBenchmarkRunner.StreamingChatClient stubClient(
            double ttftMs, double gapMs, int chunks, long outputTokens, long cacheReadTokens) {
        return req -> {
            long promptChars = req.systemPrompt() == null ? 0 : req.systemPrompt().length();
            for (ChatThroughputBenchmarkRunner.ChatMessage m : req.messages()) {
                if (m.content() != null) {
                    promptChars += m.content().length();
                }
            }
            long inputTokens = Math.max(16L, promptChars / 4L);
            double decodeMs = Math.max(1.0, gapMs * Math.max(1, chunks - 1));
            double totalMs = ttftMs + decodeMs;
            double outTokPerSec = outputTokens / (decodeMs / 1000.0);
            double prefillTokPerSec = inputTokens / (ttftMs / 1000.0);
            double tpotMs = decodeMs / Math.max(1L, outputTokens - 1L);
            return new ChatThroughputBenchmarkRunner.StreamSample(
                    req.caseId(), req.category(), 1, promptChars,
                    inputTokens, outputTokens, 0L, cacheReadTokens, 0L, false,
                    ttftMs, ttftMs, totalMs, decodeMs,
                    outTokPerSec, prefillTokPerSec, tpotMs, gapMs, gapMs, gapMs,
                    chunks, "stub response", null);
        };
    }

    private static void writeSse(OutputStream os, String chunk) throws IOException {
        os.write(chunk.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
