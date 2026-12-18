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

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JudgeLlmTest {

    @Test
    void kompileAcpArgsNormalizeLocalProviderAndForwardBaseUrlAndAgent() {
        JudgeLlm.KompileAcpClient localClient = (JudgeLlm.KompileAcpClient) JudgeLlm.kompile(
                "kompile", "local", "Qwen2.5-7B-Instruct", null, null, null, null, "coder");
        List<String> localArgs = localClient.buildAcpArgs();
        assertTrue(localArgs.contains("--provider"));
        assertEquals("kompile-local", localArgs.get(localArgs.indexOf("--provider") + 1));
        assertEquals("coder", localArgs.get(localArgs.indexOf("--agent") + 1));
        assertEquals("Qwen2.5-7B-Instruct", localArgs.get(localArgs.indexOf("--model") + 1));
        assertTrue(localArgs.contains("--no-tools"));

        JudgeLlm.KompileAcpClient customAgent = (JudgeLlm.KompileAcpClient) JudgeLlm.kompileAgent(
                "kompile", "custom", "qwen3-4b", "none", null, "low",
                "http://localhost:8000/v1", "coder", Path.of("."));
        List<String> customArgs = customAgent.buildAcpArgs();
        assertEquals("custom", customArgs.get(customArgs.indexOf("--provider") + 1));
        assertEquals("http://localhost:8000/v1", customArgs.get(customArgs.indexOf("--base-url") + 1));
        assertEquals("none", customArgs.get(customArgs.indexOf("--auth") + 1));
        assertTrue(customArgs.contains("--dangerously-skip-permissions"));
        assertTrue(!customArgs.contains("--no-tools"));
    }

    @Test
    void defaultBaseUrlsCoverLocalAndCrossVendorRunners() {
        assertEquals("http://localhost:11434/v1", JudgeLlm.defaultOpenAiCompatibleBaseUrl("ollama"));
        assertEquals("http://localhost:8000/v1", JudgeLlm.defaultOpenAiCompatibleBaseUrl("vllm"));
        assertEquals("http://localhost:1234/v1", JudgeLlm.defaultOpenAiCompatibleBaseUrl("lmstudio"));
        assertEquals("http://localhost:8080/v1", JudgeLlm.defaultOpenAiCompatibleBaseUrl("samediff-llm"));
        assertEquals("http://localhost:8080/v1", JudgeLlm.defaultOpenAiCompatibleBaseUrl("kompile-local"));
        assertEquals("https://api.openai.com/v1", JudgeLlm.defaultOpenAiCompatibleBaseUrl("openai"));
        assertEquals("https://openrouter.ai/api/v1", JudgeLlm.defaultOpenAiCompatibleBaseUrl("openrouter"));
        assertEquals("https://api.groq.com/openai/v1", JudgeLlm.defaultOpenAiCompatibleBaseUrl("groq"));
        assertEquals("https://api.deepseek.com/v1", JudgeLlm.defaultOpenAiCompatibleBaseUrl("deepseek"));
    }

    @Test
    void openAiCompatibleRunnerWorksWithLocalServerAndStripsThinkTags() throws Exception {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = """
                    {"choices":[{"message":{"content":"<think>Let me calculate 6*7.</think>\\n42"}}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            JudgeLlm llm = BenchmarkCli.loadOptionalJudge(Map.of(
                    "--runner", "ollama",
                    "--api-base", baseUrl,
                    "--model", "qwen3:4b"));
            assertNotNull(llm);
            assertInstanceOf(JudgeLlm.OpenAiCompatibleClient.class, llm);
            String answer = llm.complete("What is 6 * 7?");
            assertEquals("42", answer);
            assertTrue(receivedBody.get().contains("\"model\":\"qwen3:4b\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void benchmarkCliResolvesRunnerAliases() throws Exception {
        JudgeLlm acp = BenchmarkCli.loadOptionalJudge(Map.of(
                "--runner", "kompile",
                "--provider", "local",
                "--model", "qwen2.5-7b-instruct"));
        assertInstanceOf(JudgeLlm.KompileAcpClient.class, acp);

        JudgeLlm vllm = BenchmarkCli.loadOptionalJudge(Map.of(
                "--runner", "vllm",
                "--model", "Qwen/Qwen2.5-7B-Instruct"));
        assertInstanceOf(JudgeLlm.OpenAiCompatibleClient.class, vllm);

        JudgeLlm claudeCode = BenchmarkCli.loadOptionalJudge(Map.of(
                "--runner", "claude-code",
                "--model", "sonnet"));
        assertInstanceOf(JudgeLlm.ClaudeCodeClient.class, claudeCode);
    }
}
