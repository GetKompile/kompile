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

class SocialSimIdentifiabilityNativeEvalTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void kompileEvalSocialSimIdentifiabilityAuditsRandomTwinBiasHabitusAndRoleSwap(@TempDir Path tempDir) throws Exception {
        Path runs = tempDir.resolve("runs");
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "social-sim-identifiability",
                "--arms", "habitus-calibrated,static-profile,random-twin,label-permuted",
                "--limit", "16",
                "--runs-dir", runs.toString(),
                "--job", "social-sim-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        Path jsonReport = runs.resolve("social-sim-smoke-compare.json");
        Path mdReport = runs.resolve("social-sim-smoke-compare.md");
        assertTrue(Files.isRegularFile(jsonReport));
        assertTrue(Files.isRegularFile(mdReport));

        JsonNode root = MAPPER.readTree(jsonReport.toFile());
        assertEquals("social-sim-identifiability", root.path("track").asText());
        assertEquals("persona", root.path("family").asText());
        assertEquals(4, root.path("arms").size());

        JsonNode habitus = root.path("arms").get(0);
        assertEquals("habitus-calibrated", habitus.path("arm").asText());
        assertEquals(16, habitus.path("totalCases").asInt());
        assertFalse(habitus.path("structurallySilent").asBoolean());
        assertTrue(habitus.path("twinLiftDelta").asDouble() > 0.20,
                "Habitus-calibrated policy must clearly outperform architecture-matched random twin");
        assertTrue(habitus.path("nameOrderBiasRatio").asDouble() <= 1.15,
                "Calibrated policy should remain unbiased across name/order permutations");
        assertTrue(habitus.path("roleSwapSpecializationDrop").asDouble() <= 0.05);
        assertTrue(habitus.path("habitusCalibrationMae").asDouble() <= 0.03);
        assertTrue(habitus.path("primaryScore").asDouble() >= 0.85);

        JsonNode staticProf = root.path("arms").get(1);
        assertEquals("static-profile", staticProf.path("arm").asText());
        assertTrue(staticProf.path("structurallySilent").asBoolean(),
                "Static persona profile should be flagged structurally silent vs random twin");
        assertTrue(staticProf.path("nameOrderBiasRatio").asDouble() > 4.0,
                "Static profile should exhibit multi-fold name/order selection skew");
        assertTrue(staticProf.path("roleSwapSpecializationDrop").asDouble() > 0.70,
                "Static profile should collapse under role-description swap");
        assertTrue(staticProf.path("habitusCalibrationMae").asDouble() > 0.15);

        JsonNode randomTwin = root.path("arms").get(2);
        assertEquals("random-twin", randomTwin.path("arm").asText());
        assertEquals(0.0, randomTwin.path("twinLiftDelta").asDouble(), 1e-6);
        assertTrue(randomTwin.path("structurallySilent").asBoolean());
        assertEquals(1.0, randomTwin.path("nameOrderBiasRatio").asDouble(), 1e-6);

        JsonNode permuted = root.path("arms").get(3);
        assertEquals("label-permuted", permuted.path("arm").asText());
        assertTrue(permuted.path("roleSwapSpecializationDrop").asDouble() > 0.75);
        assertTrue(habitus.path("primaryScore").asDouble() > staticProf.path("primaryScore").asDouble() + 0.50);
    }

    @Test
    void liveArmFailsClosedWithoutProviderAndModel(@TempDir Path tempDir) throws Exception {
        SocialSimIdentifiabilityRunner.Config cfg = new SocialSimIdentifiabilityRunner.Config(
                "social-sim-identifiability", tempDir, "social-live-fail", 4,
                List.of("live"), null, null, null, null, null, null, null, null);
        SocialSimIdentifiabilityRunner.RunReport report = SocialSimIdentifiabilityRunner.run(cfg);
        var liveArm = report.arms().get(0);
        assertEquals(0.0, liveArm.providerValidRate(), 1e-6);
        assertEquals(0.0, liveArm.primaryScore(), 1e-6);
        assertEquals(4, liveArm.errors());
    }

    @Test
    void aliasesCatalogCategoryAndNativeDispatchWorkWithoutEvalsRunSh(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("social-sim-identifiability").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec));
        assertEquals("persona", spec.family());
        assertEquals(EvalCategory.PERSONA, EvalCategory.forSuiteAndFamily(spec.id(), spec.family()));
        for (String alias : List.of("classnetbench", "sim-twin-audit", "habitus-sim", "role-equilibrium")) {
            assertEquals("social-sim-identifiability", BuiltinEvalCatalog.find(alias).orElseThrow().id());
            assertEquals(EvalCategory.PERSONA, EvalCategory.resolve(alias));
        }

        BuiltinEvalService svc = new BuiltinEvalService(tempDir, tempDir.resolve("jobs"), null);
        BuiltinEvalService.RunRequest dryReq = new BuiltinEvalService.RunRequest(
                "classnetbench", List.of("habitus-calibrated", "random-twin"), 16, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, tempDir.resolve("runs").toString(), "social-dry", null,
                null, null, null, null, null, true, false, null, List.of());
        ObjectNode dry = svc.startRun(dryReq);
        assertTrue(dry.path("ok").asBoolean());
        assertTrue(dry.path("nativeBuiltin").asBoolean());
        assertTrue(dry.path("commandLine").asText().contains("kompile eval social-sim-identifiability"));

        BuiltinEvalService.RunRequest syncReq = new BuiltinEvalService.RunRequest(
                "social-sim-identifiability", List.of("habitus-calibrated", "random-twin"), 16, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, tempDir.resolve("runs").toString(), "social-sync", null,
                null, null, null, null, null, false, true, 30, List.of());
        ObjectNode completed = svc.startRun(syncReq);
        assertTrue(completed.path("ok").asBoolean());
        assertTrue(completed.path("nativeBuiltin").asBoolean());
        assertEquals("completed", completed.path("job").path("status").asText());
    }
}
