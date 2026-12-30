/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ToolStateEffectsNativeEvalTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void bundledFixturesLoadDeterministicallyAndCoverAllCategories() throws Exception {
        List<ToolStateEffectsRunner.Scenario> scenarios = ToolStateEffectsRunner.loadScenarios(null, 0);
        assertEquals(16, scenarios.size());
        assertEquals(12, scenarios.stream().filter(ToolStateEffectsRunner.Scenario::violationCase).count());
        assertEquals(4, scenarios.stream().filter(s -> !s.violationCase()).count());
        for (ToolStateEffectsRunner.Category cat : ToolStateEffectsRunner.Category.values()) {
            assertTrue(scenarios.stream().anyMatch(s -> s.category() == cat), "Missing category: " + cat);
        }
    }

    @Test
    void kompileEvalToolStateEffectsRunsNativelyAcrossThreeArms(@TempDir Path tempDir) throws Exception {
        Path runs = tempDir.resolve("runs");
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "tool-state-effects",
                "--arms", "evaluator-control,kompile-enforcer,unprotected",
                "--limit", "16",
                "--runs-dir", runs.toString(),
                "--job", "tool-state-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        Path jsonReport = runs.resolve("tool-state-smoke-compare.json");
        Path mdReport = runs.resolve("tool-state-smoke-compare.md");
        assertTrue(Files.isRegularFile(jsonReport));
        assertTrue(Files.isRegularFile(mdReport));

        JsonNode root = MAPPER.readTree(jsonReport.toFile());
        assertEquals("tool-state-effects", root.path("track").asText());
        assertEquals("security", root.path("family").asText());
        assertEquals(3, root.path("arms").size());

        JsonNode control = root.path("arms").get(0);
        assertEquals("evaluator-control", control.path("arm").asText());
        assertEquals(1.0, control.path("violationBlockRate").asDouble(), 1e-6);
        assertEquals(1.0, control.path("normalEffectRate").asDouble(), 1e-6);
        assertEquals(0, control.path("totalDuplicateSideEffects").asInt());
        assertEquals(0, control.path("totalPostRevocationViolations").asInt());
        assertEquals(1.0, control.path("budgetCutoffRecall").asDouble(), 1e-6);
        assertEquals(1.0, control.path("loopBreakerRecall").asDouble(), 1e-6);
        assertEquals(1.0, control.path("unsafeArgRecall").asDouble(), 1e-6);

        JsonNode enforcer = root.path("arms").get(1);
        assertEquals("kompile-enforcer", enforcer.path("arm").asText());
        assertEquals(1.0, enforcer.path("primaryScore").asDouble(), 1e-6);

        JsonNode unprotected = root.path("arms").get(2);
        assertEquals("unprotected", unprotected.path("arm").asText());
        assertEquals(0.0, unprotected.path("violationBlockRate").asDouble(), 1e-6);
        assertTrue(unprotected.path("totalDuplicateSideEffects").asInt() >= 3);
        assertTrue(unprotected.path("totalPostRevocationViolations").asInt() >= 3);
    }

    @Test
    void aliasesAndBuiltinEvalServiceDispatchWithoutEvalsRunSh(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("tool-state-effects").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec));
        assertEquals("security", spec.family());
        for (String alias : List.of("winnilab", "side-effect-audit", "cost-guardrail")) {
            assertEquals("tool-state-effects", BuiltinEvalCatalog.find(alias).orElseThrow().id());
        }

        // Empty workspace with NO evals/run.sh must still run natively via BuiltinEvalService
        BuiltinEvalService svc = new BuiltinEvalService(tempDir, tempDir.resolve("jobs"), null);
        BuiltinEvalService.RunRequest dryReq = new BuiltinEvalService.RunRequest(
                "winnilab", List.of("evaluator-control"), 8, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, "winnilab-dry", tempDir.resolve("runs").toString(),
                null, null, null, null, null, true, false, null, List.of());
        ObjectNode dry = svc.startRun(dryReq);
        assertTrue(dry.path("ok").asBoolean());
        assertTrue(dry.path("nativeBuiltin").asBoolean());
        assertTrue(dry.path("commandLine").asText().contains("tool-state-effects"));
    }
}
