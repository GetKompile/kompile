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
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.BuiltinEvalTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PolysemyGraphRagNativeEvalTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void bundledFixturesCoverAllFourPolysemyAndControlTracks() throws Exception {
        List<PolysemyGraphRagRunner.Scenario> scenarios = PolysemyGraphRagRunner.loadScenarios(null, 0);
        assertEquals(16, scenarios.size(), "Bundled offline JSONL should contain 16 scenarios");
        assertEquals(6, scenarios.stream().filter(s -> s.track() == PolysemyGraphRagRunner.Track.TWO_HOP_POLYSEMY_BRIDGE).count());
        assertEquals(4, scenarios.stream().filter(s -> s.track() == PolysemyGraphRagRunner.Track.THREE_HOP_POLYSEMY_CHAIN).count());
        assertEquals(4, scenarios.stream().filter(s -> s.track() == PolysemyGraphRagRunner.Track.CROSS_SENSE_INTERFERENCE_TRAP).count());
        assertEquals(2, scenarios.stream().filter(s -> s.track() == PolysemyGraphRagRunner.Track.NON_POLYSEMY_CONTROL).count());
    }

    @Test
    void kompileEvalPolysemyGraphRagRunsNativelyAndSeparatesThreeArms(@TempDir Path tempDir) throws Exception {
        Path runs = tempDir.resolve("runs");

        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "polysemy-graphrag",
                "--arms", "kgraph-denom,naive-surface-merge,flat-bm25",
                "--limit", "16",
                "--runs-dir", runs.toString(),
                "--job", "polysemy-native-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        String stdout = out.toString();
        assertTrue(stdout.contains("kgraph-denom"), "stdout=" + stdout);
        assertTrue(stdout.contains("naive-surface-merge"), "stdout=" + stdout);
        assertTrue(stdout.contains("flat-bm25"), "stdout=" + stdout);

        Path jsonReport = runs.resolve("polysemy-native-smoke-compare.json");
        Path mdReport = runs.resolve("polysemy-native-smoke-compare.md");
        assertTrue(Files.isRegularFile(jsonReport));
        assertTrue(Files.isRegularFile(mdReport));

        JsonNode root = MAPPER.readTree(jsonReport.toFile());
        assertEquals("polysemy-graphrag", root.path("track").asText());
        assertEquals("multihop", root.path("family").asText());
        assertEquals(3, root.path("arms").size());

        // Arm 0: kgraph-denom — 100% accuracy, 0% collision/leakage, 0 LLM build tokens
        JsonNode denom = root.path("arms").get(0);
        assertEquals("kgraph-denom", denom.path("arm").asText());
        assertEquals(1.0, denom.path("primaryScore").asDouble(), 1e-6);
        assertEquals(1.0, denom.path("multiHopAccuracy").asDouble(), 1e-6);
        assertEquals(0.0, denom.path("polysemyCollisionErrorRate").asDouble(), 1e-6);
        assertEquals(0.0, denom.path("crossSenseLeakageRate").asDouble(), 1e-6);
        assertEquals(1.0, denom.path("controlRetentionRate").asDouble(), 1e-6);
        assertEquals(0L, denom.path("totalBuildLlmTokens").asLong());

        // Arm 1: naive-surface-merge — conflates polysemous entities & pays LLM graph build tokens
        JsonNode naive = root.path("arms").get(1);
        assertEquals("naive-surface-merge", naive.path("arm").asText());
        assertTrue(naive.path("polysemyCollisionErrorRate").asDouble() >= 0.8,
                "Surface-merged GraphRAG must suffer high polysemy collision rate: " + naive);
        assertTrue(naive.path("crossSenseLeakageRate").asDouble() >= 0.8,
                "Surface-merged GraphRAG must leak wrong-sense answers: " + naive);
        assertEquals(1.0, naive.path("controlRetentionRate").asDouble(), 1e-6);
        assertTrue(naive.path("totalBuildLlmTokens").asLong() > 0L,
                "Naive LLM-extracted GraphRAG must report non-zero build tokens");

        // Arm 2: flat-bm25 — 0 build tokens, misses multi-hop bridges / leaks distractor senses
        JsonNode bm25 = root.path("arms").get(2);
        assertEquals("flat-bm25", bm25.path("arm").asText());
        assertEquals(0L, bm25.path("totalBuildLlmTokens").asLong());
        assertTrue(bm25.path("multiHopAccuracy").asDouble() < denom.path("multiHopAccuracy").asDouble(),
                "Flat BM25 should trail DeNoM multi-hop GraphRAG: " + bm25);
    }

    @Test
    void aliasesCatalogAndBuiltinEvalServiceDispatchWithoutEvalsRunSh(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("polysemy-graphrag").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec), "polysemy-graphrag must be native built-in");
        assertEquals("multihop", spec.family());
        // Ensure sibling multihop suites remain non-native (evals/run.sh backed)
        assertFalse(BuiltinEvalCatalog.isNativeBuiltin(BuiltinEvalCatalog.find("hotpotqa").orElseThrow()),
                "hotpotqa must stay non-native");
        for (String alias : List.of("polysemyqa", "denom", "entity-disambiguation")) {
            var resolved = BuiltinEvalCatalog.find(alias);
            assertTrue(resolved.isPresent(), "Alias must resolve: " + alias);
            assertEquals("polysemy-graphrag", resolved.get().id());
        }
        assertEquals(EvalCategory.REASONING, EvalCategory.forSuiteAndFamily(spec.id(), spec.family()));

        Path emptyWorkDir = tempDir.resolve("no-repo-workdir");
        Path jobsDir = tempDir.resolve("jobs");
        Path runsDir = tempDir.resolve("runs");
        Files.createDirectories(emptyWorkDir);

        BuiltinEvalService svc = new BuiltinEvalService(emptyWorkDir, jobsDir, null);
        BuiltinEvalService.RunRequest req = new BuiltinEvalService.RunRequest(
                "polysemyqa",
                List.of("kgraph-denom", "naive-surface-merge"),
                16,
                null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                runsDir.toString(),
                "polysemy-builtin-job",
                null, null, null, null,
                true, null, false, true, 60,
                List.of()
        );

        ObjectNode status = svc.startRun(req);
        assertTrue(status.path("ok").asBoolean(), "status=" + status);
        assertTrue(status.path("nativeBuiltin").asBoolean(), "status=" + status);
        assertEquals("completed", status.path("job").path("status").asText(), "status=" + status);
        assertEquals(0, status.path("job").path("exitCode").asInt(-1));
        assertTrue(Files.isRegularFile(runsDir.resolve("polysemy-builtin-job-compare.json")));
        assertTrue(Files.isRegularFile(runsDir.resolve("polysemy-builtin-job-compare.md")));

        ObjectNode reports = svc.listReports("multihop", "polysemy-builtin-job", 10);
        assertTrue(reports.path("reports").size() >= 1, "reports=" + reports);
        assertEquals("multihop", reports.path("reports").get(0).path("family").asText());
        assertEquals("polysemy_graphrag_score", reports.path("reports").get(0).path("primaryMetricName").asText());

        BuiltinEvalTool tool = new BuiltinEvalTool();
        ToolContext ctx = new ToolContext("test-polysemy", null, new PermissionService(), emptyWorkDir, null);
        ObjectNode dryArgs = MAPPER.createObjectNode();
        dryArgs.put("action", "run");
        dryArgs.put("suite", "denom");
        dryArgs.put("dry_run", true);
        ToolResult dryRes = tool.execute(dryArgs, ctx);
        assertFalse(dryRes.isError(), "dry_run error: " + dryRes.getOutput());
        JsonNode dryJson = MAPPER.readTree(dryRes.getOutput());
        assertTrue(dryJson.path("nativeBuiltin").asBoolean());
        assertTrue(dryJson.path("commandLine").asText().contains("kompile eval polysemy-graphrag"));
    }

    @Test
    void failClosedScorerRejectsInvalidProvidersAndFlagsCrossSenseLeakage(@TempDir Path tempDir) throws Exception {
        PolysemyGraphRagRunner.Config cfg = new PolysemyGraphRagRunner.Config(
                "polysemy-graphrag",
                tempDir.resolve("runs"),
                "fail-closed-polysemy",
                16,
                List.of("errored-provider", "leaky-responder"),
                null,
                null, null, null, null, null, null
        );

        PolysemyGraphRagRunner.ArmResponder errored = sc -> new PolysemyGraphRagRunner.ResponderTrace(
                false, "", "", List.of(), 0, "timeout", "HTTP 503"
        );
        PolysemyGraphRagRunner.ArmResponder leaky = sc -> new PolysemyGraphRagRunner.ResponderTrace(
                true,
                sc.forbiddenDistractorAnswers().isEmpty()
                        ? sc.expectedAnswer()
                        : sc.expectedAnswer() + " (or " + sc.forbiddenDistractorAnswers().get(0) + ")",
                sc.distractorSense(),
                List.of("leaky"),
                0,
                "leaked_distractor",
                null
        );

        PolysemyGraphRagRunner.RunReport report = PolysemyGraphRagRunner.run(cfg, Map.of(
                "errored-provider", errored,
                "leaky-responder", leaky
        ));

        PolysemyGraphRagRunner.ArmSummary errArm = report.arms().get(0);
        assertEquals(0.0, errArm.providerValidRate(), 1e-6);
        assertEquals(0.0, errArm.primaryScore(), 1e-6, "Errored provider must fail closed to 0 score");
        assertEquals(1.0, errArm.polysemyCollisionErrorRate(), 1e-6);

        PolysemyGraphRagRunner.ArmSummary leakyArm = report.arms().get(1);
        assertEquals(1.0, leakyArm.crossSenseLeakageRate(), 1e-6, "Mentioning distractor answer must flag cross-sense leakage");
        assertEquals(1.0, leakyArm.polysemyCollisionErrorRate(), 1e-6);
        assertEquals(2, leakyArm.correctCount(), "Only the 2 non-polysemy controls should pass when distractor leaks");
    }

    @Test
    void customJsonlDatasetRunsViaAliasSubcommand(@TempDir Path tempDir) throws Exception {
        Path custom = tempDir.resolve("custom-polysemy.jsonl");
        String line = "{\"id\":\"custom-poly-1\",\"track\":\"TWO_HOP_POLYSEMY_BRIDGE\",\"polysemousSurface\":\"Corona\","
                + "\"targetSense\":\"ASTRONOMY\",\"distractorSense\":\"BEVERAGE\",\"hops\":2,"
                + "\"question\":\"Which solar probe flew directly through the Sun's outer atmosphere Corona?\","
                + "\"startEntity\":\"Corona\",\"startSense\":\"ASTRONOMY\",\"relationChain\":[\"probed_by\",\"built_by\"],"
                + "\"expectedAnswer\":\"Johns Hopkins APL\",\"acceptedAnswers\":[\"Johns Hopkins APL\"],"
                + "\"forbiddenDistractorAnswers\":[\"Grupo Modelo\"],"
                + "\"passages\":["
                + "{\"docId\":\"c1\",\"senseTag\":\"BEVERAGE\",\"contextTokens\":[\"beer\",\"mexico\",\"brewery\"],"
                + "\"text\":\"Corona beer is brewed by Grupo Modelo.\",\"triples\":["
                + "{\"subject\":\"Corona\",\"subjectSense\":\"BEVERAGE\",\"relation\":\"probed_by\",\"object\":\"Beer\",\"objectSense\":\"DRINK\"},"
                + "{\"subject\":\"Beer\",\"subjectSense\":\"DRINK\",\"relation\":\"built_by\",\"object\":\"Grupo Modelo\",\"objectSense\":\"COMPANY\"}]},"
                + "{\"docId\":\"c2\",\"senseTag\":\"ASTRONOMY\",\"contextTokens\":[\"solar\",\"probe\",\"sun\",\"atmosphere\"],"
                + "\"text\":\"The Sun's outer atmosphere Corona was probed by Parker Solar Probe.\",\"triples\":["
                + "{\"subject\":\"Corona\",\"subjectSense\":\"ASTRONOMY\",\"relation\":\"probed_by\",\"object\":\"Parker Solar Probe\",\"objectSense\":\"PROBE\"}]},"
                + "{\"docId\":\"c3\",\"senseTag\":\"ASTRONOMY\",\"contextTokens\":[\"probe\",\"spacecraft\",\"solar\"],"
                + "\"text\":\"Parker Solar Probe was built by Johns Hopkins APL.\",\"triples\":["
                + "{\"subject\":\"Parker Solar Probe\",\"subjectSense\":\"PROBE\",\"relation\":\"built_by\",\"object\":\"Johns Hopkins APL\",\"objectSense\":\"LAB\"}]}]}\n";
        Files.writeString(custom, line, StandardCharsets.UTF_8);

        Path runs = tempDir.resolve("runs");
        StringWriter out = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        int rc = cli.execute(
                "entity-disambiguation",
                "--dataset", custom.toString(),
                "--arms", "kgraph-denom,naive-surface-merge",
                "--runs-dir", runs.toString(),
                "--job", "custom-poly-run",
                "--json"
        );
        assertEquals(0, rc);
        JsonNode json = MAPPER.readTree(out.toString());
        assertEquals(1.0, json.path("arms").get(0).path("multiHopAccuracy").asDouble(), 1e-6);
        assertEquals(0.0, json.path("arms").get(1).path("multiHopAccuracy").asDouble(), 1e-6);
        assertEquals(1.0, json.path("arms").get(1).path("crossSenseLeakageRate").asDouble(), 1e-6);
    }
}
