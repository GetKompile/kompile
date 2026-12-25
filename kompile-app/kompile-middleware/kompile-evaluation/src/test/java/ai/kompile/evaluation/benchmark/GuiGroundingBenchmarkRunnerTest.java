/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class GuiGroundingBenchmarkRunnerTest {

    @Test
    void syntheticCalibrationOracleHits100PercentInPixelAndNormalized1000Modes(@TempDir Path tempDir) throws Exception {
        Path fixtureDir = tempDir.resolve("fixtures");
        Path runsDir = tempDir.resolve("runs");

        for (GuiGroundingBenchmarkRunner.CoordMode mode : GuiGroundingBenchmarkRunner.CoordMode.values()) {
            GuiGroundingBenchmarkRunner.Config cfg = new GuiGroundingBenchmarkRunner.Config(
                    "gui-grounding", null, fixtureDir, runsDir, "oracle-" + mode.name().toLowerCase(),
                    28, "oracle", mode, 1_568, 1_568, 28,
                    "openai", "oracle", "", "default", false, 0.0, 0.0, 0.0);

            GuiGroundingBenchmarkRunner.Summary summary = GuiGroundingBenchmarkRunner.run(cfg);
            assertEquals(28, summary.totalCases());
            assertEquals(1.0, summary.parseRate(), 1e-6);
            assertEquals(1.0, summary.hitRate(), 1e-6, "Oracle must achieve 100% hit rate in " + mode);
            assertTrue(summary.meanPixelError() < 2.0, "Round-trip error should be < 2px, got " + summary.meanPixelError());
            assertEquals(4, summary.hitRateByResolution().size());
            assertTrue(Files.isRegularFile(runsDir.resolve(cfg.jobName() + ".json")));
            assertTrue(Files.isRegularFile(runsDir.resolve(cfg.jobName() + ".md")));
        }
    }

    @Test
    void systematicallyShiftedPredictorDetectsDriftAndDropsHitRate(@TempDir Path tempDir) throws Exception {
        Path fixtureDir = tempDir.resolve("fixtures");
        List<GuiGroundingFixtureGenerator.GroundingCase> cases =
                GuiGroundingFixtureGenerator.generateSyntheticCalibration(fixtureDir, 7);

        GuiGroundingBenchmarkRunner.Config cfg = GuiGroundingBenchmarkRunner.Config.defaults("gui-grounding");
        GuiGroundingBenchmarkRunner.GroundingPredictor drifted = (tc, b64, sw, sh) ->
                new GuiGroundingBenchmarkRunner.PredictedPoint(0, 0,
                        tc.bbox().centerX() + 400, tc.bbox().centerY() + 250, "{\"x\":0,\"y\":0}");

        GuiGroundingBenchmarkRunner.Summary summary = GuiGroundingBenchmarkRunner.evaluateCases(cfg, cases, drifted);
        assertEquals(0.0, summary.hitRate(), 1e-6);
        assertEquals(400.0, summary.meanDriftDx(), 0.5);
        assertEquals(250.0, summary.meanDriftDy(), 0.5);
    }

    @Test
    void parsesJsonClickAndBracketCoordinateFormats() {
        Optional<double[]> json = GuiGroundingBenchmarkRunner.parseCoordinates("Result: {\"x\": 412.5, \"y\": 788}");
        assertTrue(json.isPresent());
        assertEquals(412.5, json.get()[0], 1e-6);
        assertEquals(788.0, json.get()[1], 1e-6);

        Optional<double[]> call = GuiGroundingBenchmarkRunner.parseCoordinates("Thought: click submit\nAction: click(120, 340)");
        assertTrue(call.isPresent());
        assertEquals(120.0, call.get()[0], 1e-6);
        assertEquals(340.0, call.get()[1], 1e-6);

        Optional<double[]> pair = GuiGroundingBenchmarkRunner.parseCoordinates("[512, 256]");
        assertTrue(pair.isPresent());
        assertEquals(512.0, pair.get()[0], 1e-6);
        assertEquals(256.0, pair.get()[1], 1e-6);
    }

    @Test
    void loadsNormalizedAndPixelJsonlDatasets(@TempDir Path tempDir) throws Exception {
        Path fixtureDir = tempDir.resolve("fixtures");
        List<GuiGroundingFixtureGenerator.GroundingCase> generated =
                GuiGroundingFixtureGenerator.generateSyntheticCalibration(fixtureDir, 1);
        Path img = generated.get(0).imagePath();

        Path jsonl = tempDir.resolve("screenspot-sample.jsonl");
        String lines = "{\"id\":\"ss-1\",\"image_path\":\"" + img.toAbsolutePath() + "\",\"instruction\":\"Click top-left\",\"bbox\":[0.1,0.1,0.2,0.2],\"app\":\"ide\",\"category\":\"icon\"}\n"
                + "{\"id\":\"ss-2\",\"image_path\":\"" + img.toAbsolutePath() + "\",\"instruction\":\"Click pixel box\",\"bbox\":[100,100,200,150],\"app\":\"ide\",\"category\":\"button\"}\n";
        Files.writeString(jsonl, lines, StandardCharsets.UTF_8);

        List<GuiGroundingFixtureGenerator.GroundingCase> loaded =
                GuiGroundingFixtureGenerator.loadJsonlDataset(jsonl, 10);
        assertEquals(2, loaded.size());
        assertEquals(128, loaded.get(0).bbox().x1());
        assertEquals(256, loaded.get(0).bbox().x2());
        assertEquals(100, loaded.get(1).bbox().x1());
        assertEquals(200, loaded.get(1).bbox().x2());
    }
}
