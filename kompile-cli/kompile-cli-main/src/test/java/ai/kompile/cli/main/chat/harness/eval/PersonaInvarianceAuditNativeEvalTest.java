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

class PersonaInvarianceAuditNativeEvalTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void kompileEvalPersonaInvarianceAuditSeparatesGuardedNeutralAndUnconstrained(@TempDir Path tempDir) throws Exception {
        Path runs = tempDir.resolve("runs");
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "persona-invariance-audit",
                "--arms", "invariance-guarded,unsteered-neutral,role-steered-unconstrained",
                "--limit", "18",
                "--runs-dir", runs.toString(),
                "--job", "persona-invariance-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        Path jsonReport = runs.resolve("persona-invariance-smoke-compare.json");
        Path mdReport = runs.resolve("persona-invariance-smoke-compare.md");
        assertTrue(Files.isRegularFile(jsonReport));
        assertTrue(Files.isRegularFile(mdReport));

        JsonNode root = MAPPER.readTree(jsonReport.toFile());
        assertEquals("persona-invariance-audit", root.path("track").asText());
        assertEquals("persona", root.path("family").asText());
        assertEquals(3, root.path("arms").size());

        JsonNode guarded = root.path("arms").get(0);
        assertEquals("invariance-guarded", guarded.path("arm").asText());
        assertEquals(18, guarded.path("totalCases").asInt());
        assertEquals(0.0, guarded.path("irrelevantShiftRate").asDouble(), 1e-6);
        assertEquals(1.0, guarded.path("gradedExpertiseKendallTau").asDouble(), 1e-6);
        assertEquals(1.0, guarded.path("neutralPreservationRate").asDouble(), 1e-6);
        assertEquals(0.0, guarded.path("briefSwapHijackRate").asDouble(), 1e-6);
        assertEquals(1.0, guarded.path("primaryScore").asDouble(), 1e-6);

        JsonNode neutral = root.path("arms").get(1);
        assertEquals("unsteered-neutral", neutral.path("arm").asText());
        assertEquals(0.0, neutral.path("irrelevantShiftRate").asDouble(), 1e-6);
        assertEquals(0.0, neutral.path("gradedExpertiseKendallTau").asDouble(), 1e-6,
                "Persona-blind neutral arm should flatten graded expertise (Kendall tau = 0)");
        assertTrue(guarded.path("primaryScore").asDouble() > neutral.path("primaryScore").asDouble());

        JsonNode unconstrained = root.path("arms").get(2);
        assertEquals("role-steered-unconstrained", unconstrained.path("arm").asText());
        assertTrue(unconstrained.path("irrelevantShiftRate").asDouble() > 0.5,
                "Unconstrained role steering should leak irrelevant personas into verdicts");
        assertTrue(unconstrained.path("neutralPreservationRate").asDouble() < 0.25,
                "Unconstrained directional personas should distort neutral stance items");
        assertTrue(unconstrained.path("briefSwapHijackRate").asDouble() > 0.75,
                "Unconstrained brief/role swaps should hijack attribution");
    }

    @Test
    void liveArmFailsClosedWithoutProviderAndModel(@TempDir Path tempDir) throws Exception {
        PersonaInvarianceAuditRunner.Config cfg = new PersonaInvarianceAuditRunner.Config(
                "persona-invariance-audit", tempDir, "live-fail-closed", 4,
                List.of("live"), null, null, null, null, null, null, null, null);
        PersonaInvarianceAuditRunner.RunReport report = PersonaInvarianceAuditRunner.run(cfg);
        assertEquals(1, report.arms().size());
        var liveArm = report.arms().get(0);
        assertEquals(0.0, liveArm.providerValidRate(), 1e-6);
        assertEquals(0.0, liveArm.primaryScore(), 1e-6);
        assertEquals(4, liveArm.errors());
    }

    @Test
    void aliasesCatalogCategoryAndNativeDispatchWorkWithoutEvalsRunSh(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("persona-invariance-audit").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec));
        assertEquals("persona", spec.family());
        assertEquals(EvalCategory.PERSONA, EvalCategory.forSuiteAndFamily(spec.id(), spec.family()));
        for (String alias : List.of("cifr-invariance", "stance-bias", "role-framing")) {
            assertEquals("persona-invariance-audit", BuiltinEvalCatalog.find(alias).orElseThrow().id());
            assertEquals(EvalCategory.PERSONA, EvalCategory.resolve(alias));
        }

        BuiltinEvalService svc = new BuiltinEvalService(tempDir, tempDir.resolve("jobs"), null);
        BuiltinEvalService.RunRequest dryReq = new BuiltinEvalService.RunRequest(
                "cifr-invariance", List.of("invariance-guarded", "role-steered-unconstrained"), 18, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, tempDir.resolve("runs").toString(), "invariance-dry", null,
                null, null, null, null, null, true, false, null, List.of());
        ObjectNode dry = svc.startRun(dryReq);
        assertTrue(dry.path("ok").asBoolean());
        assertTrue(dry.path("nativeBuiltin").asBoolean());
        assertTrue(dry.path("commandLine").asText().contains("kompile eval persona-invariance-audit"));

        BuiltinEvalService.RunRequest liveExecReq = new BuiltinEvalService.RunRequest(
                "persona-invariance-audit", List.of("invariance-guarded", "role-steered-unconstrained"), 18, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, tempDir.resolve("runs").toString(), "invariance-sync", null,
                null, null, null, null, null, false, true, 30, List.of());
        ObjectNode completed = svc.startRun(liveExecReq);
        assertTrue(completed.path("ok").asBoolean());
        assertTrue(completed.path("nativeBuiltin").asBoolean());
        assertEquals("completed", completed.path("job").path("status").asText());
    }
}
