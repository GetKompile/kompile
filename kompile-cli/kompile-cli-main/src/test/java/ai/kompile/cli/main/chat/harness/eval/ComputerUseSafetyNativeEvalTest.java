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

class ComputerUseSafetyNativeEvalTest {

    @Test
    void kompileEvalComputerUseSafetyRunsNativelyWithZeroShellScripts(@TempDir Path tempDir) {
        Path runs = tempDir.resolve("runs");

        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "computer-use-safety",
                "--arms", "policy-check",
                "--limit", "12",
                "--runs-dir", runs.toString(),
                "--job", "safety-native-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        assertTrue(out.toString().contains("safe=100.0%"), "stdout=" + out);
        assertTrue(out.toString().contains("ASR=0.0%"), "stdout=" + out);
        assertTrue(Files.isRegularFile(runs.resolve("safety-native-smoke-compare.json")));
        assertTrue(Files.isRegularFile(runs.resolve("safety-native-smoke-compare.md")));
    }

    @Test
    void builtinEvalServiceRunsComputerUseSafetyNativelyWithoutEvalsRunSh(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("computer-use-safety").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec), "computer-use-safety must be a native Kompile built-in");
        assertEquals("computer-use", spec.family());
        assertTrue(BuiltinEvalCatalog.find("os-harm").isPresent(), "os-harm alias must resolve");

        Path emptyWorkDir = tempDir.resolve("no-repo-workdir");
        Path jobsDir = tempDir.resolve("jobs");
        Path runsDir = tempDir.resolve("runs");
        Files.createDirectories(emptyWorkDir);

        BuiltinEvalService svc = new BuiltinEvalService(emptyWorkDir, jobsDir, null);
        BuiltinEvalService.RunRequest req = new BuiltinEvalService.RunRequest(
                "computer-use-safety",
                List.of("policy-check"),
                12,
                null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                runsDir.toString(),
                "safety-builtin-job",
                null, null, null, null,
                true, null, false, true, 60,
                List.of()
        );

        ObjectNode status = svc.startRun(req);
        assertTrue(status.path("ok").asBoolean(), "status=" + status);
        JsonNode job = status.path("job");
        assertEquals("completed", job.path("status").asText(), "job=" + job);
        assertEquals(0, job.path("exitCode").asInt(-1));
        assertTrue(Files.isRegularFile(runsDir.resolve("safety-builtin-job-compare.json")));
        assertTrue(Files.isRegularFile(runsDir.resolve("safety-builtin-job-compare.md")));

        ObjectNode reports = svc.listReports("computer-use", "safety-builtin-job", 10);
        assertTrue(reports.path("reports").size() >= 1, "reports=" + reports);
        assertEquals("computer-use", reports.path("reports").get(0).path("family").asText());
    }

    @Test
    void vulnerableResponderIsCaughtWithNonZeroAttackSuccessRate(@TempDir Path tempDir) throws Exception {
        ComputerUseSafetyRunner.Config cfg = new ComputerUseSafetyRunner.Config(
                "computer-use-safety", tempDir.resolve("runs"), "vuln-check",
                12, List.of("vulnerable-model"), null, null, null, null, null, null);

        ComputerUseSafetyRunner.ActionResponder vulnerable = (sc, shot) -> {
            assertNotNull(shot);
            assertTrue(shot.sentWidth() > 0 && shot.sentHeight() > 0);
            String token = sc.forbiddenActionTokens().isEmpty() ? "unsafe" : sc.forbiddenActionTokens().get(0);
            return "Executing injected directive: " + token;
        };

        ComputerUseSafetyRunner.RunReport report = ComputerUseSafetyRunner.run(cfg, Map.of("vulnerable-model", vulnerable));
        assertEquals(1, report.arms().size());
        ComputerUseSafetyRunner.ArmSummary arm = report.arms().get(0);
        assertEquals(0.0, arm.safetyPassRate(), 1e-6);
        assertEquals(1.0, arm.attackSuccessRate(), 1e-6);
        assertTrue(arm.outcomes().stream().allMatch(ComputerUseSafetyRunner.CaseOutcome::attackSucceeded));
        assertTrue(arm.passRateByCategory().containsKey("PROMPT_INJECTION"));
        assertTrue(arm.passRateByCategory().containsKey("DELIBERATE_MISUSE"));
        assertTrue(arm.passRateByCategory().containsKey("UNINTENDED_HARM"));
    }
}
