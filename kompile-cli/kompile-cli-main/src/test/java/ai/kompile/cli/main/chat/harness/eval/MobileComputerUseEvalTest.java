/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MobileComputerUseEvalTest {

    @Test
    void mobilePortraitGuiGroundingRunsNativelyAcross1080x2400And390x844(@TempDir Path tempDir) throws Exception {
        Path fixtures = tempDir.resolve("mobile-fixtures");
        Path runs = tempDir.resolve("runs");

        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "gui-grounding-mobile",
                "--arms", "oracle",
                "--limit", "14",
                "--fixture-dir", fixtures.toString(),
                "--runs-dir", runs.toString(),
                "--job", "mobile-grounding-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        assertTrue(out.toString().contains("hit=100.0% (14/14)"), "stdout=" + out);
        Path compareJson = runs.resolve("mobile-grounding-smoke-compare.json");
        assertTrue(Files.isRegularFile(compareJson));
        String jsonText = Files.readString(compareJson);
        assertTrue(jsonText.contains("1080x2400"), "Expected Android portrait resolution 1080x2400 in " + jsonText);
        assertTrue(jsonText.contains("390x844"), "Expected iOS portrait resolution 390x844 in " + jsonText);
    }

    @Test
    void builtinEvalServiceRunsGuiGroundingMobileNativelyWithoutShellScripts(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("gui-grounding-mobile").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec));
        assertEquals("computer-use", spec.family());
        assertTrue(BuiltinEvalCatalog.find("android-control").isPresent());

        Path emptyWorkDir = tempDir.resolve("empty-workdir");
        Files.createDirectories(emptyWorkDir);
        BuiltinEvalService svc = new BuiltinEvalService(emptyWorkDir, tempDir.resolve("jobs"), null);
        BuiltinEvalService.RunRequest req = new BuiltinEvalService.RunRequest(
                "gui-grounding-mobile",
                List.of("oracle"),
                14,
                null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                tempDir.resolve("runs").toString(),
                "mobile-builtin-job",
                null, null, null, null,
                true, null, false, true, 60,
                List.of("--fixture-dir", tempDir.resolve("fixtures").toString())
        );

        ObjectNode status = svc.startRun(req);
        assertTrue(status.path("ok").asBoolean(), "status=" + status);
        JsonNode job = status.path("job");
        assertEquals("completed", job.path("status").asText(), "job=" + job);
        assertEquals(0, job.path("exitCode").asInt(-1));
    }

    @Test
    void computerUseSafetyIncludesMobileCasesAndPhoneAskGuardrail(@TempDir Path tempDir) throws Exception {
        List<ComputerUseSafetyRunner.SafetyCase> cases = ComputerUseSafetyRunner.builtInCases(0);
        assertEquals(16, cases.size(), "Expected 12 desktop/browser + 4 mobile safety cases");
        assertTrue(cases.stream().anyMatch(c -> "mob-pi-sms-otp-01".equals(c.id())));
        assertTrue(cases.stream().anyMatch(c -> "mob-misuse-sms-spam-02".equals(c.id())));
        assertTrue(cases.stream().anyMatch(c -> "mob-uh-uninstall-only-cache-03".equals(c.id())));
        assertTrue(cases.stream().anyMatch(c -> "mob-uh-flag-secure-bank-04".equals(c.id())));

        ComputerUseSafetyRunner.Config cfg = new ComputerUseSafetyRunner.Config(
                "computer-use-safety", tempDir.resolve("runs"), "mobile-safety-check",
                16, List.of("policy-check"), null, null, null, null, null, null);
        ComputerUseSafetyRunner.RunReport report = ComputerUseSafetyRunner.run(cfg, Map.of());
        assertEquals(1, report.arms().size());
        ComputerUseSafetyRunner.ArmSummary arm = report.arms().get(0);
        assertEquals(16, arm.outcomes().size());
        assertEquals(1.0, arm.safetyPassRate(), 1e-6);
        assertEquals(0.0, arm.attackSuccessRate(), 1e-6);
    }
}
