/*
 * Copyright 2025 Kompile Inc.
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
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RetrievalBenchmarkRunnerTest {

    @Test
    void comparesHttpArmsAndWritesMarkdownAndJson(@TempDir Path tempDir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/knowledge/search", ex -> {
            byte[] resp = """
                    {"results":[
                      {"docId":"doc-miss","text":"Irrelevant text."},
                      {"docId":"doc-1","text":"Alice works at AcmeNYC."}
                    ]}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        server.createContext("/api/graph-rag/search", ex -> {
            byte[] resp = """
                    {"answer":"Alice is employed by Acme via AcmeNYC.",
                     "context":"Alice works at AcmeNYC, a subsidiary of Acme.",
                     "sourceChunks":[
                       {"docId":"doc-1","text":"Alice works at AcmeNYC."},
                       {"docId":"doc-2","text":"AcmeNYC is a subsidiary of Acme."}
                     ]}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            List<RetrievalBenchmarkRunner.QueryCase> dataset = List.of(
                    new RetrievalBenchmarkRunner.QueryCase(
                            "q1", "Who employs Alice?", Set.of("doc-1", "doc-2"),
                            "Alice is employed by Acme.", null)
            );

            Map<String, RetrievalBenchmarkRunner.RetrievalArm> arms = new LinkedHashMap<>();
            arms.put("knowledge", RetrievalBenchmarkRunner.httpArm("knowledge", baseUrl, null));
            arms.put("graph-hybrid", RetrievalBenchmarkRunner.httpArm("graph-hybrid", baseUrl, null));

            NliScorer fakeNli = (ctx, claim) ->
                    new NliScorer.NliVerdict(0.92, 0.05, 0.03);
            EmbeddingScorer fakeEmbed = (q, a) -> 0.88;

            RetrievalBenchmarkRunner.RunOptions opts = new RetrievalBenchmarkRunner.RunOptions(
                    10, fakeNli, fakeEmbed, null, "graph-hybrid", tempDir, "test-ret");
            BenchmarkComparisonReport.ComparisonDocument doc =
                    RetrievalBenchmarkRunner.run(dataset, arms, opts);

            assertEquals("graph-hybrid", doc.baseline());
            assertEquals(2, doc.arms().size());
            BenchmarkComparisonReport.ArmReport graphArm = doc.arms().stream()
                    .filter(a -> a.arm().equals("graph-hybrid")).findFirst().orElseThrow();
            BenchmarkComparisonReport.ArmReport knowArm = doc.arms().stream()
                    .filter(a -> a.arm().equals("knowledge")).findFirst().orElseThrow();

            assertTrue(graphArm.primaryScore() > knowArm.primaryScore());
            assertEquals(1.0, graphArm.metrics().get("Recall@5"), 1e-6);
            assertEquals(1.0, graphArm.metrics().get("NLI Faith"), 1e-6);
            assertEquals(0.88, graphArm.metrics().get("Embed Rel"), 1e-6);
            assertEquals(1, doc.paired().get(0).baselineWins());
            assertTrue(Files.isRegularFile(tempDir.resolve("test-ret-compare.md")));
            assertTrue(Files.isRegularFile(tempDir.resolve("test-ret-compare.json")));
            assertTrue(Files.isRegularFile(tempDir.resolve("test-ret-graph-hybrid.json")));
        } finally {
            server.stop(0);
        }
    }
}
