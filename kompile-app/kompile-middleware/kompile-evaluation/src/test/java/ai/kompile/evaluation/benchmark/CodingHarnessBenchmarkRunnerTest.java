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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CodingHarnessBenchmarkRunnerTest {

    @Test
    void builtInTasksCompileAndInitiallyFailBeforeAgentFix() throws Exception {
        List<CodingHarnessBenchmarkRunner.CodingTask> tasks = CodingHarnessBenchmarkRunner.builtInTasks();
        assertEquals(4, tasks.size());
        for (CodingHarnessBenchmarkRunner.CodingTask task : tasks) {
            Path ws = CodingHarnessBenchmarkRunner.materializeWorkspace(task);
            try {
                assertFalse(CodingHarnessBenchmarkRunner.verifyJavaWorkspace(ws, task),
                        "Buggy task " + task.id() + " must fail verification before agent fixes it");
            } finally {
                CodingHarnessBenchmarkRunner.deleteRecursively(ws);
            }
        }
    }

    @Test
    void parsesClaudeStreamJsonTelemetryAndComparesArms(@TempDir Path tempDir) throws Exception {
        String ndjson = """
                {"type":"assistant","message":{"content":[{"type":"tool_use","id":"t1","name":"Read"},{"type":"tool_use","id":"t2","name":"Edit"},{"type":"text","text":"Fixed."}]}}
                {"type":"result","is_error":false,"result":"All fixed.","usage":{"input_tokens":120,"output_tokens":45,"cache_read_input_tokens":800,"cache_creation_input_tokens":50}}
                """;
        JudgeLlm.RunTelemetry tel = JudgeLlm.ClaudeCodeClient.parseClaudeStreamJson(ndjson);
        assertEquals("All fixed.", tel.text());
        assertEquals(2, tel.toolCalls());
        assertEquals(120L, tel.inputTokens());
        assertEquals(45L, tel.outputTokens());
        assertEquals(800L, tel.cacheReadTokens());
        assertEquals(50L, tel.cacheWriteTokens());
        assertNull(tel.error());

        List<CodingHarnessBenchmarkRunner.CodingTask> subset =
                CodingHarnessBenchmarkRunner.builtInTasks().subList(0, 2);
        Map<String, CodingHarnessBenchmarkRunner.CodingAgentArm> arms = new LinkedHashMap<>();
        arms.put("kompile", (t, ws) -> new CodingHarnessBenchmarkRunner.AgentRunResult(
                true, 1000.0, 4, 500L, 120L, 4000L, null));
        arms.put("claude-code", (t, ws) -> new CodingHarnessBenchmarkRunner.AgentRunResult(
                t.id().equals("interval-merge"), 1500.0, 6, 700L, 150L, 3000L, null));

        BenchmarkComparisonReport.ComparisonDocument doc = CodingHarnessBenchmarkRunner.run(
                subset, arms, "kompile", tempDir, "coding-test");
        assertEquals(2, doc.arms().size());
        assertEquals(1.0, doc.arms().get(0).primaryScore(), 1e-6);
        assertEquals(0.5, doc.arms().get(1).primaryScore(), 1e-6);
        assertEquals(50.0, doc.paired().get(0).primaryDeltaPp(), 1e-6);
        assertTrue(Files.isRegularFile(tempDir.resolve("coding-test-compare.md")));
        assertTrue(Files.isRegularFile(tempDir.resolve("coding-test-compare.json")));
    }
}
