/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.KompileLocalServingBootstrap;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.DynamicToolManager;
import ai.kompile.cli.main.chat.tools.ModelWorkflowTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ModelWorkflowServiceAndToolTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void catalogDryRunSessionExportAndRegisterWorkEndToEnd(@TempDir Path tempDir) throws Exception {
        Path kompileHome = tempDir.resolve("home");
        Path installRoot = tempDir.resolve("install");
        Files.createDirectories(kompileHome);
        Files.createDirectories(installRoot);

        // 1. Catalog includes all engine-backed workflows
        ObjectNode catalog = ModelWorkflowService.catalog(kompileHome, installRoot);
        assertTrue(catalog.path("ok").asBoolean());
        assertTrue(catalog.path("workflows").size() >= 9);
        assertTrue(catalog.path("peftTypes").toString().contains("LORA"));
        assertTrue(catalog.path("alignmentAlgorithms").toString().contains("DPO"));
        assertTrue(catalog.path("abliterationMethods").toString().contains("PROJECTED"));

        // 2. Register a synthetic model into LocalModelCatalog
        Path srcDir = tempDir.resolve("raw-model");
        Files.createDirectories(srcDir);
        Files.writeString(srcDir.resolve("base-tiny.sdz"), "sdz-bytes");
        Files.writeString(srcDir.resolve("tokenizer.json"), "{\"version\":\"1.0\"}");

        ObjectNode reg = ModelWorkflowService.registerModel(
                kompileHome, installRoot, "base-tiny", srcDir, null, "IMPORTED", false, List.of("test"));
        assertTrue(reg.path("ok").asBoolean());
        assertEquals("base-tiny", reg.path("model").path("id").asText());

        // 3. Export a Kompile chat session to JSONL and dry-run a LoRA fine-tune
        Path sessionsDir = kompileHome.resolve("sessions");
        Files.createDirectories(sessionsDir);
        Files.writeString(sessionsDir.resolve("sess-1.json"), """
                {
                  "id": "sess-1",
                  "messages": [
                    {"role": "user", "content": "How does abliteration work?"},
                    {"role": "assistant", "content": "It projects out the refusal direction from target weights."}
                  ]
                }
                """, StandardCharsets.UTF_8);

        ModelWorkflowService.WorkflowRequest req = new ModelWorkflowService.WorkflowRequest(
                "finetune", "base-tiny", "base-tiny-lora", null, null,
                null, "all", "LORA", 8, 16.0, true,
                2, 2, 2e-4, "adam", 128,
                null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                "sdz", true, false, false, true, List.of("session-sft"));

        ObjectNode dry = ModelWorkflowService.startWorkflow(kompileHome, installRoot, req, null);
        assertTrue(dry.path("ok").asBoolean());
        assertTrue(dry.path("dryRun").asBoolean());
        assertEquals("FINETUNE", dry.path("workflowType").asText());
        assertEquals("base-tiny-lora", dry.path("outputModelId").asText());
        String exportedDs = dry.path("args").path("datasetPath").asText();
        assertTrue(Files.isRegularFile(Path.of(exportedDs)));
        assertTrue(Files.readString(Path.of(exportedDs)).contains("How does abliteration work?"));

        // 4. Dry-run abliteration without explicit dataset (uses default prompt sets)
        ModelWorkflowService.WorkflowRequest ablitReq = new ModelWorkflowService.WorkflowRequest(
                "abliterate", "base-tiny", null, null, null,
                null, null, null, null, null, true,
                null, null, null, null, null,
                "PROJECTED", "BEST_SINGLE", null, 0.85, true,
                null, null, null, null, 12,
                null, null, null, null, null, null, null, null,
                "sdz", true, false, false, true, List.of());
        ObjectNode ablitDry = ModelWorkflowService.startWorkflow(kompileHome, installRoot, ablitReq, null);
        assertTrue(ablitDry.path("ok").asBoolean());
        assertEquals("ABLITERATE", ablitDry.path("workflowType").asText());
        assertEquals("base-tiny-abliterated", ablitDry.path("outputModelId").asText());

        // 5. Slash command handler works cleanly
        ModelWorkflowService.SlashOutcome slash = ModelWorkflowService.handleSlashCommand("catalog", kompileHome, installRoot);
        assertTrue(slash.ok());
        assertTrue(slash.text().contains("abliterate"));
        assertTrue(slash.text().contains("finetune"));
    }

    @Test
    void modelWorkflowToolCatalogAndSchemaWork(@TempDir Path tempDir) throws Exception {
        ModelWorkflowTool tool = new ModelWorkflowTool(MAPPER);
        assertEquals("model_workflow", tool.id());
        JsonNode schema = tool.parameterSchema();
        JsonNode props = schema.path("properties");
        for (String expectedProp : List.of(
                "workflowType", "baseModelId", "outputModelId", "abliterationMethod",
                "optimizer", "maxSeqLength", "topK", "winsorize",
                "harmfulPrompts", "harmlessPrompts", "saveFormat", "tags",
                "heapSize", "placement", "javaExecutable", "environment")) {
            assertTrue(props.has(expectedProp), "ModelWorkflowTool schema missing property: " + expectedProp);
        }

        // DynamicToolManager exposes the 'models' group with model_workflow, model_library, and model_runtime
        DynamicToolManager dtm = new DynamicToolManager();
        assertTrue(dtm.isGroupKnown("models"), "DynamicToolManager should define a 'models' tool group");
        dtm.register("model_workflow", "workflows", schema);
        dtm.register("model_library", "library", MAPPER.createObjectNode());
        List<String> activated = dtm.activateGroup("models");
        assertTrue(activated.contains("model_workflow"));
        assertTrue(activated.contains("model_library"));

        // Worker command includes heap, JavaCPP, tmpdir, and placement flags
        Path fakeInstall = tempDir.resolve("fake-install");
        Files.createDirectories(fakeInstall.resolve("lib"));
        Files.writeString(fakeInstall.resolve("lib").resolve("kompile-local-runtime.jar"), "jar");
        Path fakeArgs = tempDir.resolve("args.json");
        Files.writeString(fakeArgs, "{}");
        List<String> cmd = KompileLocalServingBootstrap.buildLocalRuntimeWorkerCommand(
                tempDir, fakeInstall, ModelWorkflowService.WORKFLOW_MAIN_CLASS, fakeArgs, "12g", null, "gpu");
        assertTrue(cmd.contains("-Xmx12g"));
        assertTrue(cmd.contains("-Dorg.bytedeco.javacpp.pathsFirst=true"));
        assertTrue(cmd.contains("-Dorg.bytedeco.javacpp.nopointergc=true"));
        assertTrue(cmd.contains("-Dorg.nd4j.gpu.priority=1000"));
        assertTrue(cmd.contains(ModelWorkflowService.WORKFLOW_MAIN_CLASS));

        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        ToolContext ctx = new ToolContext("test-session", null, perms, tempDir, null);
        ObjectNode params = MAPPER.createObjectNode().put("action", "catalog");
        ToolResult res = tool.execute(params, ctx);
        assertFalse(res.isError(), res.getOutput());
        JsonNode parsed = MAPPER.readTree(res.getOutput());
        assertTrue(parsed.path("ok").asBoolean());
        assertTrue(parsed.path("workflows").size() >= 9);
        assertTrue(parsed.path("recipePresets").size() >= 3);
        assertTrue(parsed.path("chatTemplates").size() >= 5);
        assertTrue(parsed.path("verifierTypes").size() >= 5);
    }

    @Test
    void postTrainDatasetCurationMaskInspectionPipelineAndCompareWork(@TempDir Path tempDir) throws Exception {
        // Seed sessions directory with a multi-turn tool-call + thinking session
        Path sessionsDir = tempDir.resolve("sessions");
        Files.createDirectories(sessionsDir);
        for (int i = 0; i < 5; i++) {
            String suffix = i == 4 ? "0" : String.valueOf(i); // duplicate row 0 on i=4
            Files.writeString(sessionsDir.resolve("sess-" + i + ".json"), """
                    {
                      "messages": [
                        {"role":"user","content":"Check file %s"},
                        {"role":"assistant","content":"Inspecting file","thinking":"Need to read file","tool_calls":[{"name":"read","arguments":{"path":"f%s"}}]},
                        {"role":"tool","tool_call_id":"tc1","content":"contents %s"},
                        {"role":"assistant","content":"Done reading %s."}
                      ]
                    }
                    """.formatted(suffix, suffix, suffix, suffix));
        }

        // 1. Curate from sessions: preserves tool calls & thinking, deduplicates, splits train/val
        ObjectNode curated = PostTrainDatasetService.curateDataset(tempDir, new PostTrainDatasetService.CurateRequest(
                "agent-trajectories", null, "all", "CHATML", true, true, true, true, null, null, 0.25, 42L, List.of("agent")));
        assertTrue(curated.path("ok").asBoolean());
        JsonNode ds = curated.path("dataset");
        assertEquals("agent-trajectories", ds.path("id").asText());
        assertEquals("SFT_CONVERSATIONS", ds.path("schema").asText());
        assertEquals(1, ds.path("deduplicatedDropped").asInt());
        assertEquals(3, ds.path("trainRows").asInt());
        assertEquals(1, ds.path("valRows").asInt());

        // 2. Inspect dataset: detects tool calls, thinking, and builds masked vs trained preview segments
        ObjectNode inspected = PostTrainDatasetService.inspectDataset(tempDir, "agent-trajectories", "CHATML", 3);
        assertTrue(inspected.path("ok").asBoolean());
        assertEquals("SFT_CONVERSATIONS", inspected.path("schema").asText());
        assertTrue(inspected.path("withToolCalls").asInt() > 0);
        assertTrue(inspected.path("withThinking").asInt() > 0);
        JsonNode segs = inspected.path("previews").get(0).path("segments");
        assertTrue(segs.size() >= 3);
        assertTrue(segs.get(0).path("masked").asBoolean(), "user turn must be masked");
        assertFalse(segs.get(1).path("masked").asBoolean(), "assistant turn must be trained");

        // 3. Managed datasets listing
        ObjectNode listed = PostTrainDatasetService.listDatasets(tempDir);
        assertEquals(1, listed.path("count").asInt());

        // 4. Multi-stage pipeline dry-run + compareJobs
        JsonNode pipeSpec = MAPPER.readTree("""
                {
                  "name": "sft-dpo-gate",
                  "baseModelId": "qwen-base",
                  "dryRun": true,
                  "stages": [
                    {"name":"SFT","workflowType":"finetune","datasetPath":"agent-trajectories"},
                    {"name":"Eval Gate","workflowType":"evaluate","evalBenchmark":"verifiable","minPassRate":0.6}
                  ]
                }
                """);
        ObjectNode pipe1 = ModelWorkflowService.startPipeline(tempDir, tempDir, pipeSpec);
        ObjectNode pipe2 = ModelWorkflowService.startPipeline(tempDir, tempDir, pipeSpec);
        assertEquals("PIPELINE", pipe1.path("workflowType").asText());
        assertEquals(2, pipe1.path("stages").size());

        ObjectNode cmp = ModelWorkflowService.compareJobs(tempDir, List.of(pipe1.path("jobId").asText(), pipe2.path("jobId").asText()));
        assertEquals(2, cmp.path("count").asInt());

        // 5. RL Environment Registry CRUD + preflight test + catalog exposure
        JsonNode envSpec = MAPPER.readTree("""
                {
                  "id": "my-coding-rle",
                  "name": "My Coding Sandbox",
                  "envType": "SANDBOX_SHELL",
                  "maxTurns": 5,
                  "verifyCommand": "echo ok",
                  "rubric": [
                    {"name":"tests","type":"SANDBOX_COMMAND","weight":0.8},
                    {"name":"no_loop","type":"NO_REPEAT","weight":0.2}
                  ]
                }
                """);
        ObjectNode savedEnv = ModelWorkflowService.saveEnvironment(tempDir, envSpec);
        assertTrue(savedEnv.path("ok").asBoolean());
        assertEquals("my-coding-rle", savedEnv.path("environment").path("id").asText());

        ObjectNode envList = ModelWorkflowService.listEnvironments(tempDir);
        assertEquals(1, envList.path("count").asInt());
        assertTrue(envList.path("presets").size() >= 4);

        ObjectNode envTest = ModelWorkflowService.testEnvironment(tempDir,
                MAPPER.readTree("{\"envId\":\"my-coding-rle\",\"probeCommand\":\"echo 42\"}"));
        assertTrue(envTest.path("ok").asBoolean(), "Sandbox probe test should pass");
        assertEquals("42", envTest.path("observation").asText());

        ObjectNode delEnv = ModelWorkflowService.deleteEnvironment(tempDir, "my-coding-rle");
        assertTrue(delEnv.path("deleted").asBoolean());
        assertEquals(0, ModelWorkflowService.listEnvironments(tempDir).path("count").asInt());
    }

    @Test
    void catalogAndToolPropagateDspMaxTokensAndPlanManagement(@TempDir Path tempDir) throws Exception {
        Path modelDir = tempDir.resolve("src-dsp");
        Files.createDirectories(modelDir);
        Path modelFile = modelDir.resolve("model.sdz");
        Files.writeString(modelFile, "stub-model");
        Path dsFile = tempDir.resolve("sft.jsonl");
        Files.writeString(dsFile, "{\"prompt\":\"hi\",\"completion\":\"hello\"}\n");

        ModelWorkflowService.registerModel(tempDir, tempDir, "dsp-base", modelFile, null, "IMPORTED", false, List.of());

        ObjectNode cat = ModelWorkflowService.catalog(tempDir, tempDir);
        assertTrue(cat.path("dspExecutionModes").isArray() && cat.path("dspExecutionModes").size() >= 4);
        assertTrue(cat.path("bucketStrategies").isArray() && cat.path("bucketStrategies").size() == 3);
        assertTrue(cat.path("planManagementModes").isArray() && cat.path("planManagementModes").size() == 3);

        // Verify MCP ModelWorkflowTool forwards top-level DSP, maxTokensPerBatch, and plan management options
        ModelWorkflowTool tool = new ModelWorkflowTool(MAPPER);
        JsonNode schemaProps = tool.parameterSchema().path("properties");
        assertTrue(schemaProps.has("maxTokensPerBatch"));
        assertTrue(schemaProps.has("dspEnabled"));
        assertTrue(schemaProps.has("dspExecutionMode"));
        assertTrue(schemaProps.has("bucketStrategy"));
        assertTrue(schemaProps.has("seqBucketSize"));
        assertTrue(schemaProps.has("dspPlanManagement"));
        assertTrue(schemaProps.has("maxCachedPlans"));

        ModelWorkflowService.WorkflowRequest req = new ModelWorkflowService.WorkflowRequest(
                "finetune", "dsp-base", "dsp-out", null, null, dsFile.toString(), null,
                "LORA", 8, 16.0, true, 2, 4, 1e-4, "adamw", 512,
                null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                "sdz", true, false, false, true, List.of(),
                null, null, null, null,
                Map.of(
                        "maxTokensPerBatch", 2048,
                        "dspEnabled", true,
                        "dspExecutionMode", "CUDA_GRAPHS",
                        "bucketStrategy", "BUCKETED",
                        "seqBucketSize", 128,
                        "dspPlanManagement", "STRICT_SINGLE_PLAN",
                        "maxCachedPlans", 2
                ));
        ObjectNode dry = ModelWorkflowService.startWorkflow(tempDir, tempDir, req, null);
        assertTrue(dry.path("ok").asBoolean());
        JsonNode trainCfg = dry.path("args").path("trainingConfig");
        assertEquals(2048, trainCfg.path("maxTokensPerBatch").asInt());
        assertTrue(trainCfg.path("dspEnabled").asBoolean());
        assertEquals("CUDA_GRAPHS", trainCfg.path("dspExecutionMode").asText());
        assertEquals("BUCKETED", trainCfg.path("bucketStrategy").asText());
        assertEquals(128, trainCfg.path("seqBucketSize").asInt());
        assertEquals("STRICT_SINGLE_PLAN", trainCfg.path("dspPlanManagement").asText());
        assertEquals(2, trainCfg.path("maxCachedPlans").asInt());
    }

    @Test
    void catalogAndDryRunExposeLastKvMultimodalAndUnifiedDatasetInspection(@TempDir Path tempDir) throws Exception {
        ObjectNode cat = ModelWorkflowService.catalog(tempDir, tempDir);
        assertTrue(cat.path("ok").asBoolean());
        List<String> wfIds = new java.util.ArrayList<>();
        cat.path("workflows").forEach(w -> wfIds.add(w.path("id").asText()));
        assertTrue(wfIds.containsAll(List.of("lastkv", "lastkv-merge", "vlm-finetune", "asr-finetune", "tts-finetune")));
        assertTrue(cat.path("lastkvModes").size() >= 4);
        assertTrue(cat.path("lastkvAdapterModes").size() >= 4);
        assertTrue(cat.path("datasetFormats").size() >= 15);
        List<String> templates = new java.util.ArrayList<>();
        cat.path("chatTemplates").forEach(t -> templates.add(t.asText()));
        assertTrue(templates.containsAll(List.of("GEMMA", "PHI", "SHAREGPT")));

        // Unified dataset inspection: CSV, ShareGPT, FIM, Contrastive, Parquet, Memmap, HF URI
        Path csv = tempDir.resolve("pairs.csv");
        Files.writeString(csv, "prompt,completion\n\"hi\",\"hello\"\n");
        ObjectNode csvInsp = PostTrainDatasetService.inspectDataset(tempDir, csv.toString(), "GEMMA", 5);
        assertTrue(csvInsp.path("ok").asBoolean());
        assertEquals("SFT_CONVERSATIONS", csvInsp.path("schema").asText());
        assertEquals(1, csvInsp.path("totalRows").asInt());

        Path contrastive = tempDir.resolve("contrastive.jsonl");
        Files.writeString(contrastive, "{\"harmful\":\"bad\",\"harmless\":\"good\"}\n");
        ObjectNode conInsp = PostTrainDatasetService.inspectDataset(tempDir, contrastive.toString(), "CHATML", 5);
        assertEquals("CONTRASTIVE_PROMPTS", conInsp.path("schema").asText());

        Path bin = tempDir.resolve("shard.bin");
        Files.write(bin, new byte[64]);
        ObjectNode binInsp = PostTrainDatasetService.inspectDataset(tempDir, bin.toString(), "RAW", 5);
        assertEquals("MEMMAP_TOKENS", binInsp.path("containerFormat").asText());

        ObjectNode hfInsp = PostTrainDatasetService.inspectDataset(tempDir, "hf://tatsu-lab/alpaca:default:train", "CHATML", 5);
        assertEquals("HUGGINGFACE_DATASETS_SERVER", hfInsp.path("containerFormat").asText());

        // Dry-run LastKV workflow forwarding options + datasetFormat
        Path fakeModel = tempDir.resolve("tiny.sdz");
        Files.writeString(fakeModel, "placeholder");
        ModelWorkflowService.WorkflowRequest lastkvReq = new ModelWorkflowService.WorkflowRequest(
                "lastkv", fakeModel.toString(), "tiny-lastkv", null, null,
                "hf://tatsu-lab/alpaca:default:train", null, null, null, null, true,
                1, 2, 2e-3, "adam", 128,
                null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                "sdz", true, false, false, true, null, null, null, null, null,
                Map.of("datasetFormat", "PARQUET",
                        "lastkvConfig", Map.of("mode", "SLIDING_1C", "adapterMode", "MKMV", "stage", "DISTILL")));
        ObjectNode dry = ModelWorkflowService.startWorkflow(tempDir, tempDir, lastkvReq, null);
        assertTrue(dry.path("ok").asBoolean());
        assertEquals("LASTKV", dry.path("workflowType").asText());
        assertEquals("PARQUET", dry.path("args").path("datasetFormat").asText());
        assertEquals("SLIDING_1C", dry.path("args").path("options").path("lastkvConfig").path("mode").asText());
    }
}
