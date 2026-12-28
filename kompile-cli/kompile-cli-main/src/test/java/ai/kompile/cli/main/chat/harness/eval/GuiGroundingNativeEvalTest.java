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

class GuiGroundingNativeEvalTest {

    @Test
    void kompileEvalGuiGroundingSubcommandRunsNativelyWithZeroShellScripts(@TempDir Path tempDir) {
        Path fixtures = tempDir.resolve("fixtures");
        Path runs = tempDir.resolve("runs");

        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "gui-grounding",
                "--arms", "oracle",
                "--limit", "28",
                "--fixture-dir", fixtures.toString(),
                "--runs-dir", runs.toString(),
                "--job", "native-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        assertTrue(out.toString().contains("hit=100.0% (28/28)"), "stdout=" + out);
        assertTrue(Files.isRegularFile(runs.resolve("native-smoke-compare.json")));
        assertTrue(Files.isRegularFile(runs.resolve("native-smoke-compare.md")));
    }

    @Test
    void builtinEvalServiceRunsGuiGroundingNativelyWithoutAnyEvalsRunSh(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("gui-grounding").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec), "gui-grounding must be a native Kompile built-in");
        assertEquals("computer-use", spec.family());

        // Empty working dir with NO evals/run.sh anywhere in it
        Path emptyWorkDir = tempDir.resolve("no-repo-workdir");
        Path jobsDir = tempDir.resolve("jobs");
        Path runsDir = tempDir.resolve("runs");
        Files.createDirectories(emptyWorkDir);

        BuiltinEvalService svc = new BuiltinEvalService(emptyWorkDir, jobsDir, null);
        BuiltinEvalService.RunRequest req = new BuiltinEvalService.RunRequest(
                "gui-grounding",
                List.of("oracle"),
                14,
                null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                runsDir.toString(),
                "native-builtin-job",
                null, null, null, null,
                true, null, false, true, 60,
                List.of("--fixture-dir", tempDir.resolve("fixtures").toString())
        );

        ObjectNode status = svc.startRun(req);
        assertTrue(status.path("ok").asBoolean(), "status=" + status);
        JsonNode job = status.path("job");
        assertEquals("completed", job.path("status").asText(), "job=" + job);
        assertEquals(0, job.path("exitCode").asInt(-1));
        assertTrue(Files.isRegularFile(runsDir.resolve("native-builtin-job-compare.json")));
        assertTrue(Files.isRegularFile(runsDir.resolve("native-builtin-job-compare.md")));

        // Verify BuiltinEvalService report discovery picks up the computer-use compare report
        ObjectNode reports = svc.listReports("computer-use", "native-builtin-job", 10);
        assertTrue(reports.path("reports").size() >= 1, "reports=" + reports);
        assertEquals("computer-use", reports.path("reports").get(0).path("family").asText());
    }

    @Test
    void shiftedPredictorReportsExactDriftThroughNativeRunner(@TempDir Path tempDir) throws Exception {
        GuiGroundingRunner.Config cfg = new GuiGroundingRunner.Config(
                "gui-grounding", null, tempDir.resolve("fixtures"), tempDir.resolve("runs"),
                "drift-check", 7, List.of("shifted"), GuiGroundingRunner.CoordMode.PIXEL,
                ai.kompile.cli.main.chat.tools.ScreenshotCodec.Profile.LOSSLESS_ANTHROPIC,
                null, null, null, null, null, null, false, 0.0, 0.0, 0.0);

        GuiGroundingRunner.GroundingPredictor shifted = (tc, enc) ->
                new GuiGroundingRunner.PredictedPoint(0, 0,
                        tc.bbox().centerX() + 350, tc.bbox().centerY() + 200, "{\"x\":0,\"y\":0}");

        GuiGroundingRunner.RunReport report = GuiGroundingRunner.run(cfg, Map.of("shifted", shifted));
        assertEquals(1, report.arms().size());
        GuiGroundingRunner.ArmSummary arm = report.arms().get(0);
        assertEquals(0.0, arm.hitRate(), 1e-6);
        assertEquals(350.0, arm.meanDriftDx(), 0.5);
        assertEquals(200.0, arm.meanDriftDy(), 0.5);
    }
}
