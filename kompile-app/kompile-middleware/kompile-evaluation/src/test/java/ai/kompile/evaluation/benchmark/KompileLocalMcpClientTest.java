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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KompileLocalMcpClientTest {

    @Test
    void drivesEmbeddedLocalMcpToolsForVerifyQueryAndRag(@TempDir Path tempDir) throws Exception {
        Path fakeBin = tempDir.resolve("fake-kompile-mcp.sh");
        Files.writeString(fakeBin, """
                #!/usr/bin/env bash
                while IFS= read -r line; do
                  id="$(printf '%s' "$line" | sed -n 's/.*"id":\\([0-9]*\\).*/\\1/p')"
                  method="$(printf '%s' "$line" | sed -n 's/.*"method":"\\([^"]*\\)".*/\\1/p')"
                  case "$method" in
                    initialize)
                      printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2024-11-05","capabilities":{},"serverInfo":{"name":"kompile-local","version":"test"}}}\\n' "$id"
                      ;;
                    tools/call)
                      tool="$(printf '%s' "$line" | sed -n 's/.*"name":"\\([^"]*\\)".*/\\1/p')"
                      case "$tool" in
                        ask_graph_verify)
                          printf '%s\\n' '{"jsonrpc":"2.0","id":'"$id"',"result":{"isError":false,"content":[{"type":"text","text":"{\\"verdict\\":\\"SUPPORTED\\",\\"confidence\\":0.91,\\"evidence\\":[\\"worksAt(Alice, AcmeNYC)\\"]}"}]}}'
                          ;;
                        ask_graph_query)
                          printf '%s\\n' '{"jsonrpc":"2.0","id":'"$id"',"result":{"isError":false,"content":[{"type":"text","text":"{\\"results\\":[{\\"bindings\\":{\\"person\\":\\"Alice\\"}}]}"}]}}'
                          ;;
                        rag_search)
                          printf '%s\\n' '{"jsonrpc":"2.0","id":'"$id"',"result":{"isError":false,"content":[{"type":"text","text":"{\\"results\\":[{\\"id\\":\\"doc-1\\",\\"content\\":\\"Alice works at AcmeNYC.\\"}]}"}]}}'
                          ;;
                        knowledge_search)
                          printf '%s\\n' '{"jsonrpc":"2.0","id":'"$id"',"result":{"isError":false,"content":[{"type":"text","text":"[Full result cached as ref:ref-123 — 12000 chars, 220 lines]\\nPreview: truncated"}]}}'
                          ;;
                        fetch_result)
                          if printf '%s' "$line" | grep -q '"offset":1'; then
                            printf '%s\\n' '{"jsonrpc":"2.0","id":'"$id"',"result":{"isError":false,"content":[{"type":"text","text":"fetch_result: ref-123\\nPage 1 Treasury Table\\n... (page bounded; continue with offset=2, character_offset=0)"}]}}'
                          else
                            printf '%s\\n' '{"jsonrpc":"2.0","id":'"$id"',"result":{"isError":false,"content":[{"type":"text","text":"fetch_result: ref-123\\nPage 2 Revised FY 1953 = 74,120"}]}}'
                          fi
                          ;;
                      esac
                      ;;
                  esac
                done
                """, StandardCharsets.UTF_8);
        fakeBin.toFile().setExecutable(true);

        Path projDir = tempDir.resolve("proj");
        try (KompileLocalMcpClient mcp = new KompileLocalMcpClient(fakeBin.toString(), projDir)) {
            GraphBenchmarkRunner.KbBackend kb = GraphBenchmarkRunner.embeddedLocalBackend(mcp);
            GraphBenchmarkRunner.VerifyOutput v = kb.verify("isEmployedBy(Alice, Acme)", 0.5);
            assertEquals(SymbolicGroundingMetrics.Label.SUPPORTED, v.status());
            assertEquals(0.91, v.confidence(), 1e-6);
            assertTrue(v.evidence().contains("worksAt(Alice, AcmeNYC)"));

            GraphBenchmarkRunner.QueryOutput q = kb.query(
                    List.of(new GraphBenchmarkRunner.ConjunctSpec("isEmployedBy", List.of("?person", "Acme"))), 10);
            assertEquals(1, q.bindings().size());
            assertEquals("Alice", q.bindings().get(0).get("person"));

            RetrievalBenchmarkRunner.RetrievalArm rag = RetrievalBenchmarkRunner.embeddedLocalArm("rag", mcp);
            RetrievalBenchmarkRunner.RetrievalOutput r = rag.retrieve(
                    new RetrievalBenchmarkRunner.QueryCase("q1", "Alice", java.util.Set.of("doc-1"), "", null), 5);
            assertEquals(List.of("doc-1"), r.docIds());
            assertEquals(List.of("Alice works at AcmeNYC."), r.passages());

            RetrievalBenchmarkRunner.RetrievalArm kbRag = RetrievalBenchmarkRunner.embeddedLocalArm("knowledge", mcp);
            RetrievalBenchmarkRunner.RetrievalOutput kr = kbRag.retrieve(
                    new RetrievalBenchmarkRunner.QueryCase("q2", "FY 1953", java.util.Set.of(), "", null), 6);
            assertEquals(1, kr.passages().size());
            assertTrue(kr.passages().get(0).contains("Page 1 Treasury Table"), kr.passages().get(0));
            assertTrue(kr.passages().get(0).contains("Page 2 Revised FY 1953 = 74,120"), kr.passages().get(0));
            assertFalse(kr.passages().get(0).contains("Full result cached"), kr.passages().get(0));
        }
    }

    @Test
    void ensureIsolatedProjectBoundaryPreventsWalkingIntoParentManifest(@TempDir Path tempDir) throws Exception {
        Path parentRepo = Files.createDirectories(tempDir.resolve("parent-repo"));
        Files.writeString(parentRepo.resolve("kompile.project.json"), "{\"schemaVersion\":1,\"name\":\"parent\"}");
        Path nestedEvalDir = Files.createDirectories(parentRepo.resolve("evals/nested-eval"));

        KompileLocalMcpClient.ensureIsolatedProjectBoundary(nestedEvalDir);
        assertTrue(Files.isRegularFile(nestedEvalDir.resolve("kompile.project.json")),
                "nested eval dir under a parent repo must receive its own kompile.project.json boundary");

        Path standaloneDir = Files.createDirectories(tempDir.resolve("standalone-eval"));
        KompileLocalMcpClient.ensureIsolatedProjectBoundary(standaloneDir);
        assertFalse(Files.exists(standaloneDir.resolve("kompile.project.json")),
                "standalone dir with no ancestor manifest needs no synthetic boundary");
    }
}
