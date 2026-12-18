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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SweBenchBenchmarkTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void parsesOfficialSweBenchVerifiedRowAndExtractsPatchPaths() throws Exception {
        String sampleJson = """
                {
                  "rows": [
                    {
                      "row": {
                        "repo": "sympy/sympy",
                        "instance_id": "sympy__sympy-12481",
                        "base_commit": "c807dfe7569692cad24f02a08477b70c1679a4dd",
                        "problem_statement": "Permutation([0,1],[0,1]) raises ValueError",
                        "patch": "diff --git a/sympy/combinatorics/permutations.py b/sympy/combinatorics/permutations.py\\n--- a/sympy/combinatorics/permutations.py\\n+++ b/sympy/combinatorics/permutations.py\\n",
                        "test_patch": "diff --git a/sympy/combinatorics/tests/test_permutations.py b/sympy/combinatorics/tests/test_permutations.py\\n--- a/sympy/combinatorics/tests/test_permutations.py\\n+++ b/sympy/combinatorics/tests/test_permutations.py\\n",
                        "FAIL_TO_PASS": "[\\"test_args\\"]",
                        "PASS_TO_PASS": "[\\"test_Permutation\\", \\"test_josephus\\"]",
                        "difficulty": "<15 min fix"
                      }
                    }
                  ]
                }
                """;
        List<SweBenchBenchmarkRunner.SweInstance> list =
                SweBenchBenchmarkRunner.parseInstances(MAPPER.readTree(sampleJson), "sympy/sympy");
        assertEquals(1, list.size());
        SweBenchBenchmarkRunner.SweInstance inst = list.get(0);
        assertEquals("sympy__sympy-12481", inst.instanceId());
        assertEquals(List.of("test_args"), inst.failToPass());
        assertEquals(List.of("test_Permutation", "test_josephus"), inst.passToPass());
        assertEquals(List.of("sympy/combinatorics/tests/test_permutations.py"),
                SweBenchBenchmarkRunner.extractPatchPaths(inst.testPatch()));
    }
}
