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

class UserSimClarificationAuditNativeEvalTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void kompileEvalUserSimClarificationAuditSeparatesCalibratedNaiveAndModelFreeBaselines(@TempDir Path tempDir) throws Exception {
        Path runs = tempDir.resolve("runs");
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "user-sim-clarification-audit",
                "--arms", "two-stage-calibrated,naive-menu-sim,first-option-baseline,fixed-rate-baseline",
                "--limit", "18",
                "--runs-dir", runs.toString(),
                "--job", "user-sim-clarif-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        Path jsonReport = runs.resolve("user-sim-clarif-smoke-compare.json");
        Path mdReport = runs.resolve("user-sim-clarif-smoke-compare.md");
        assertTrue(Files.isRegularFile(jsonReport));
        assertTrue(Files.isRegularFile(mdReport));

        JsonNode root = MAPPER.readTree(jsonReport.toFile());
        assertEquals("user-sim-clarification-audit", root.path("track").asText());
        assertEquals("persona", root.path("family").asText());
        assertEquals(4, root.path("arms").size());

        JsonNode calibrated = root.path("arms").get(0);
        assertEquals("two-stage-calibrated", calibrated.path("arm").asText());
        assertEquals(18, calibrated.path("totalCases").asInt());
        assertTrue(calibrated.path("menuExitCalibrationGap").asDouble() <= 0.02,
                "Two-stage simulator must match human walk-away rates");
        assertTrue(Math.abs(calibrated.path("firstOptionSurplusPp").asDouble()) <= 2.0);
        assertTrue(calibrated.path("batchCoherenceRate").asDouble() >= 0.90);
        assertTrue(calibrated.path("interruptionRecallAt75").asDouble() >= 0.88);
        assertTrue(calibrated.path("crossDomainOvertransferRate").asDouble() <= 0.02);
        assertTrue(calibrated.path("primaryScore").asDouble() >= 0.92);

        JsonNode naive = root.path("arms").get(1);
        assertEquals("naive-menu-sim", naive.path("arm").asText());
        assertTrue(naive.path("menuExitCalibrationGap").asDouble() >= 0.18,
                "Naive LLM user sim should exhibit never-walk-away bias");
        assertTrue(naive.path("firstOptionSurplusPp").asDouble() >= 20.0,
                "Naive user sim should inflate first-option selection surplus");
        assertTrue(naive.path("crossDomainOvertransferRate").asDouble() >= 0.50,
                "Unconditional profiling should cause severe NormGenesis overtransfer");

        JsonNode firstOpt = root.path("arms").get(2);
        assertEquals("first-option-baseline", firstOpt.path("arm").asText());
        assertEquals(0.0, firstOpt.path("interruptionRecallAt75").asDouble(), 1e-6);

        JsonNode fixedRate = root.path("arms").get(3);
        assertEquals("fixed-rate-baseline", fixedRate.path("arm").asText());
        assertEquals(0.0, fixedRate.path("menuExitCalibrationGap").asDouble(), 1e-6);
        assertTrue(calibrated.path("primaryScore").asDouble() > fixedRate.path("primaryScore").asDouble() + 0.15);
        assertTrue(calibrated.path("primaryScore").asDouble() > naive.path("primaryScore").asDouble() + 0.45);
    }

    @Test
    void liveArmFailsClosedWithoutProviderAndModel(@TempDir Path tempDir) throws Exception {
        UserSimClarificationAuditRunner.Config cfg = new UserSimClarificationAuditRunner.Config(
                "user-sim-clarification-audit", tempDir, "user-sim-live-fail", 4,
                List.of("live"), null, null, null, null, null, null, null, null);
        UserSimClarificationAuditRunner.RunReport report = UserSimClarificationAuditRunner.run(cfg);
        var liveArm = report.arms().get(0);
        assertEquals(0.0, liveArm.providerValidRate(), 1e-6);
        assertEquals(0.0, liveArm.primaryScore(), 1e-6);
        assertEquals(4, liveArm.errors());
    }

    @Test
    void aliasesCatalogCategoryAndNativeDispatchWorkWithoutEvalsRunSh(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("user-sim-clarification-audit").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec));
        assertEquals("persona", spec.family());
        assertEquals(EvalCategory.PERSONA, EvalCategory.forSuiteAndFamily(spec.id(), spec.family()));
        for (String alias : List.of("asking-or-confirming", "menu-exit-sim", "user-sim-calibration")) {
            assertEquals("user-sim-clarification-audit", BuiltinEvalCatalog.find(alias).orElseThrow().id());
            assertEquals(EvalCategory.PERSONA, EvalCategory.resolve(alias));
        }

        BuiltinEvalService svc = new BuiltinEvalService(tempDir, tempDir.resolve("jobs"), null);
        BuiltinEvalService.RunRequest dryReq = new BuiltinEvalService.RunRequest(
                "asking-or-confirming", List.of("two-stage-calibrated", "naive-menu-sim"), 18, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, tempDir.resolve("runs").toString(), "clarif-dry", null,
                null, null, null, null, null, true, false, null, List.of());
        ObjectNode dry = svc.startRun(dryReq);
        assertTrue(dry.path("ok").asBoolean());
        assertTrue(dry.path("nativeBuiltin").asBoolean());
        assertTrue(dry.path("commandLine").asText().contains("kompile eval user-sim-clarification-audit"));

        BuiltinEvalService.RunRequest syncReq = new BuiltinEvalService.RunRequest(
                "user-sim-clarification-audit", List.of("two-stage-calibrated", "naive-menu-sim"), 18, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, tempDir.resolve("runs").toString(), "clarif-sync", null,
                null, null, null, null, null, false, true, 30, List.of());
        ObjectNode completed = svc.startRun(syncReq);
        assertTrue(completed.path("ok").asBoolean());
        assertTrue(completed.path("nativeBuiltin").asBoolean());
        assertEquals("completed", completed.path("job").path("status").asText());
    }
}
