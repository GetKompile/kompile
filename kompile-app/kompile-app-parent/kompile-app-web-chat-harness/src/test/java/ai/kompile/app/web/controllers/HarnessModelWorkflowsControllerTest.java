/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessModelWorkflowsWebService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HarnessModelWorkflowsControllerTest {

    @Test
    void delegatesCatalogRunJobsCancelAndRegisterToCliBridge() {
        List<List<String>> recorded = new ArrayList<>();
        HarnessModelWorkflowsWebService service = new HarnessModelWorkflowsWebService((args, timeout) -> {
            recorded.add(List.copyOf(args));
            if (args.contains("workflows")) {
                return new HarnessModelWorkflowsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"localRuntimeInstalled\":true,\"workflows\":[{\"id\":\"finetune\"},{\"id\":\"abliterate\"}]}", "");
            }
            if (args.contains("abliterate")) {
                return new HarnessModelWorkflowsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"jobId\":\"wf-ablit-1\",\"status\":\"RUNNING\",\"outputModelId\":\"qwen-abliterated\"}", "");
            }
            if (args.contains("finetune")) {
                return new HarnessModelWorkflowsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"jobId\":\"wf-ft-1\",\"status\":\"RUNNING\",\"outputModelId\":\"qwen-lora\"}", "");
            }
            if (args.contains("jobs")) {
                return new HarnessModelWorkflowsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"count\":1,\"jobs\":[{\"jobId\":\"wf-ablit-1\",\"status\":\"RUNNING\"}]}", "");
            }
            if (args.contains("job")) {
                return new HarnessModelWorkflowsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"jobId\":\"wf-ablit-1\",\"status\":\"COMPLETED\",\"outputModelId\":\"qwen-abliterated\"}", "");
            }
            if (args.contains("cancel-job")) {
                return new HarnessModelWorkflowsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"cancelled\":true,\"jobId\":\"wf-ablit-1\"}", "");
            }
            if (args.contains("register")) {
                return new HarnessModelWorkflowsWebService.CommandOutcome(0,
                        "{\"ok\":true,\"model\":{\"id\":\"my-custom-model\",\"source\":\"local-catalog\"}}", "");
            }
            return new HarnessModelWorkflowsWebService.CommandOutcome(1, "", "unexpected args: " + args);
        });
        HarnessModelWorkflowsController controller = new HarnessModelWorkflowsController(service);

        ObjectNode cat = controller.catalog();
        assertTrue(cat.path("ok").asBoolean());
        assertEquals(List.of("local-models", "workflows", "--json"), recorded.get(0));

        ObjectNode ablit = controller.startWorkflow(new HarnessModelWorkflowsWebService.StartWorkflowRequest(
                "abliterate", "Qwen/Qwen2.5-0.5B-Instruct", "qwen-abliterated",
                null, null, null, null, null, null, null, null, null,
                null, null, null, null, null,
                "PROJECTED", "BEST_SINGLE", null, 0.85, true,
                null, null, 16, null, null, null, null, null, null, null, null,
                "sdz", true, false, false, List.of("uncensored")));
        assertEquals("wf-ablit-1", ablit.path("jobId").asText());
        assertTrue(recorded.get(1).containsAll(List.of(
                "local-models", "abliterate", "Qwen/Qwen2.5-0.5B-Instruct",
                "--output", "qwen-abliterated", "--method", "PROJECTED",
                "--layer-selection", "BEST_SINGLE", "--strength", "0.85", "--json")));

        ObjectNode ft = controller.startWorkflow(new HarnessModelWorkflowsWebService.StartWorkflowRequest(
                "finetune", "Qwen/Qwen2.5-0.5B-Instruct", "qwen-lora",
                null, null, null, "all", "LORA", 8, 16.0, false, true,
                2, 4, 2e-4, "adam", 256,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                "sdz", true, false, false, List.of()));
        assertEquals("wf-ft-1", ft.path("jobId").asText());
        assertTrue(recorded.get(2).containsAll(List.of(
                "local-models", "finetune", "--from-sessions", "all",
                "--peft", "LORA", "--rank", "8", "--no-merge", "--adapter-only")));

        assertEquals(1, controller.listJobs("running").path("count").asInt());
        assertEquals("COMPLETED", controller.getJob("wf-ablit-1", 50).path("status").asText());
        assertTrue(controller.cancelJob("wf-ablit-1").path("cancelled").asBoolean());

        ObjectNode reg = controller.registerModel(new HarnessModelWorkflowsWebService.RegisterModelRequest(
                "my-custom-model", "/tmp/out/my-custom-model.sdz", "Qwen/Qwen2.5-0.5B-Instruct",
                "FINETUNE", false, List.of("custom")));
        assertEquals("my-custom-model", reg.path("model").path("id").asText());
        assertTrue(recorded.get(6).containsAll(List.of(
                "local-models", "register", "/tmp/out/my-custom-model.sdz",
                "--as", "my-custom-model", "--base-model", "Qwen/Qwen2.5-0.5B-Instruct", "--workflow", "FINETUNE")));
    }

    @Test
    void rejectsInvalidWorkflowOrJobIdWithBadRequest() {
        HarnessModelWorkflowsController controller = new HarnessModelWorkflowsController(
                new HarnessModelWorkflowsWebService((args, timeout) ->
                        new HarnessModelWorkflowsWebService.CommandOutcome(0, "{}", "")));
        assertThrows(ResponseStatusException.class, () -> controller.getJob("../etc/passwd", 10));
        assertThrows(ResponseStatusException.class, () -> controller.listJobs("bogus"));
        assertThrows(ResponseStatusException.class, () -> controller.startWorkflow(null));
    }

    @Test
    void delegatesPostTrainingDatasetInspectCuratePipelineAndCompareToCliBridge() throws Exception {
        List<List<String>> recorded = new ArrayList<>();
        HarnessModelWorkflowsWebService service = new HarnessModelWorkflowsWebService((args, timeout) -> {
            recorded.add(List.copyOf(args));
            if (args.contains("datasets")) return new HarnessModelWorkflowsWebService.CommandOutcome(0, "{\"ok\":true,\"count\":1,\"datasets\":[{\"id\":\"sft-1\"}]}", "");
            if (args.contains("inspect-dataset")) return new HarnessModelWorkflowsWebService.CommandOutcome(0, "{\"ok\":true,\"schema\":\"SFT_CONVERSATIONS\",\"totalRows\":5}", "");
            if (args.contains("curate-dataset")) return new HarnessModelWorkflowsWebService.CommandOutcome(0, "{\"ok\":true,\"dataset\":{\"id\":\"curated-v1\",\"trainRows\":8,\"valRows\":2}}", "");
            if (args.contains("pipeline")) return new HarnessModelWorkflowsWebService.CommandOutcome(0, "{\"ok\":true,\"jobId\":\"wf-pipeline-1\",\"workflowType\":\"PIPELINE\",\"dryRun\":true}", "");
            if (args.contains("compare-jobs")) return new HarnessModelWorkflowsWebService.CommandOutcome(0, "{\"ok\":true,\"count\":2,\"runs\":[{\"jobId\":\"wf-a\"},{\"jobId\":\"wf-b\"}]}", "");
            return new HarnessModelWorkflowsWebService.CommandOutcome(1, "", "unexpected args: " + args);
        });
        HarnessModelWorkflowsController controller = new HarnessModelWorkflowsController(service);

        assertEquals(1, controller.listDatasets().path("count").asInt());
        assertEquals("SFT_CONVERSATIONS", controller.inspectDataset(
                new HarnessModelWorkflowsWebService.InspectDatasetRequest("/tmp/train.jsonl", "CHATML", 5)).path("schema").asText());
        assertEquals("curated-v1", controller.curateDataset(
                new HarnessModelWorkflowsWebService.CurateDatasetRequest("curated-v1", "/tmp/raw.jsonl", null, "CHATML",
                        true, true, true, true, null, null, 0.2, 42L, List.of())).path("dataset").path("id").asText());
        var pipeSpec = ai.kompile.cli.common.util.JsonUtils.standardMapper().readTree(
                "{\"name\":\"sft-dpo\",\"baseModelId\":\"qwen\",\"dryRun\":true,\"stages\":[{\"workflowType\":\"finetune\"}]}");
        assertEquals("wf-pipeline-1", controller.startPipeline(pipeSpec).path("jobId").asText());
        assertEquals(2, controller.compareJobs("wf-a,wf-b").path("count").asInt());
        assertTrue(recorded.get(4).containsAll(List.of("local-models", "compare-jobs", "wf-a,wf-b", "--json")));
    }

    @Test
    void delegatesRlEnvironmentsAndTrajectoriesToCliBridge() throws Exception {
        List<List<String>> recorded = new ArrayList<>();
        HarnessModelWorkflowsWebService service = new HarnessModelWorkflowsWebService((args, timeout) -> {
            recorded.add(List.copyOf(args));
            if (args.contains("environments")) return new HarnessModelWorkflowsWebService.CommandOutcome(0, "{\"ok\":true,\"count\":1,\"environments\":[{\"id\":\"coding-sandbox\"}]}", "");
            if (args.contains("save-environment")) return new HarnessModelWorkflowsWebService.CommandOutcome(0, "{\"ok\":true,\"environment\":{\"id\":\"rle-1\",\"envType\":\"SANDBOX_SHELL\"}}", "");
            if (args.contains("test-environment")) return new HarnessModelWorkflowsWebService.CommandOutcome(0, "{\"ok\":true,\"observation\":\"42\",\"latencyMs\":12}", "");
            if (args.contains("delete-environment")) return new HarnessModelWorkflowsWebService.CommandOutcome(0, "{\"ok\":true,\"envId\":\"rle-1\",\"deleted\":true}", "");
            if (args.contains("trajectories")) return new HarnessModelWorkflowsWebService.CommandOutcome(0, "{\"ok\":true,\"jobId\":\"wf-rl-1\",\"count\":2,\"trajectories\":[]}", "");
            return new HarnessModelWorkflowsWebService.CommandOutcome(1, "", "unexpected args: " + args);
        });
        HarnessModelWorkflowsController controller = new HarnessModelWorkflowsController(service);

        assertEquals(1, controller.listEnvironments().path("count").asInt());
        var envSpec = ai.kompile.cli.common.util.JsonUtils.standardMapper().readTree(
                "{\"id\":\"rle-1\",\"name\":\"RLE 1\",\"envType\":\"SANDBOX_SHELL\",\"maxTurns\":4}");
        assertEquals("rle-1", controller.saveEnvironment(envSpec).path("environment").path("id").asText());
        assertTrue(controller.testEnvironment(envSpec).path("ok").asBoolean());
        assertTrue(controller.deleteEnvironment("rle-1").path("deleted").asBoolean());
        assertEquals(2, controller.getJobTrajectories("wf-rl-1").path("count").asInt());
        assertTrue(recorded.get(4).containsAll(List.of("local-models", "trajectories", "wf-rl-1", "--json")));
    }

    @Test
    void forwardsDspMaxTokensAndPlanManagementPostTrainOptionsToCliBridge() throws Exception {
        List<List<String>> recorded = new ArrayList<>();
        HarnessModelWorkflowsWebService service = new HarnessModelWorkflowsWebService((args, timeout) -> {
            recorded.add(List.copyOf(args));
            return new HarnessModelWorkflowsWebService.CommandOutcome(
                    0, "{\"ok\":true,\"jobId\":\"wf-dsp-1\",\"workflowType\":\"FINETUNE\",\"dryRun\":true}", "");
        });
        HarnessModelWorkflowsController controller = new HarnessModelWorkflowsController(service);

        var req = new HarnessModelWorkflowsWebService.StartWorkflowRequest(
                "finetune", "qwen-base", "qwen-dsp", null, null, "/tmp/train.jsonl", null,
                "LORA", 8, 16.0, true, false, 2, 4, 2e-4, "adamw", 512,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                "sdz", true, false, true, List.of(),
                java.util.Map.of(
                        "maxTokensPerBatch", 2048,
                        "dspEnabled", true,
                        "dspExecutionMode", "AUTO",
                        "bucketStrategy", "BUCKETED",
                        "seqBucketSize", 64,
                        "dspPlanManagement", "BUCKET_GROUPED",
                        "maxCachedPlans", 3));

        var res = controller.startWorkflow(req);
        assertEquals("wf-dsp-1", res.path("jobId").asText());
        List<String> cli = recorded.get(0);
        int jsonIdx = cli.indexOf("--post-train-json");
        assertTrue(jsonIdx >= 0 && jsonIdx + 1 < cli.size(), "Expected --post-train-json in CLI args: " + cli);
        var ptNode = ai.kompile.cli.common.util.JsonUtils.standardMapper().readTree(cli.get(jsonIdx + 1));
        assertEquals(2048, ptNode.path("maxTokensPerBatch").asInt());
        assertTrue(ptNode.path("dspEnabled").asBoolean());
        assertEquals("AUTO", ptNode.path("dspExecutionMode").asText());
        assertEquals("BUCKETED", ptNode.path("bucketStrategy").asText());
        assertEquals(64, ptNode.path("seqBucketSize").asInt());
        assertEquals("BUCKET_GROUPED", ptNode.path("dspPlanManagement").asText());
        assertEquals(3, ptNode.path("maxCachedPlans").asInt());
    }

    @Test
    void startWorkflowAcceptsLastKvAndMultimodalWorkflows() throws Exception {
        List<List<String>> recorded = new ArrayList<>();
        HarnessModelWorkflowsWebService svc = new HarnessModelWorkflowsWebService((args, timeout) -> {
            recorded.add(List.copyOf(args));
            return new HarnessModelWorkflowsWebService.CommandOutcome(
                    0, "{\"ok\":true,\"jobId\":\"wf-lastkv-1\",\"workflowType\":\"LASTKV\",\"status\":\"RUNNING\"}", "");
        });
        HarnessModelWorkflowsController ctrl = new HarnessModelWorkflowsController(svc);

        var req = new HarnessModelWorkflowsWebService.StartWorkflowRequest(
                "lastkv", "qwen-base", "qwen-lastkv", null, null, "/tmp/train.parquet", null,
                null, null, null, true, false, 1, 2, 2e-3, "adam", 512,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                "sdz", true, false, true, List.of(),
                java.util.Map.of(
                        "datasetFormat", "PARQUET",
                        "lastkvConfig", java.util.Map.of(
                                "mode", "SLIDING_1C",
                                "adapterMode", "MKMV",
                                "stage", "DISTILL")));

        var res = ctrl.startWorkflow(req);
        assertEquals("LASTKV", res.path("workflowType").asText());
        List<String> cliArgs = recorded.get(0);
        assertEquals("lastkv", cliArgs.get(1));
        int ptIdx = cliArgs.indexOf("--post-train-json");
        assertTrue(ptIdx >= 0 && ptIdx + 1 < cliArgs.size());
        var ptNode = ai.kompile.cli.common.util.JsonUtils.standardMapper().readTree(cliArgs.get(ptIdx + 1));
        assertEquals("PARQUET", ptNode.path("datasetFormat").asText());
        assertEquals("SLIDING_1C", ptNode.path("lastkvConfig").path("mode").asText());

        // Also verify lastkv-merge, vlm-finetune, asr-finetune, tts-finetune normalize cleanly
        for (String wf : List.of("lastkv-merge", "vlm-finetune", "asr-finetune", "tts-finetune")) {
            var mReq = new HarnessModelWorkflowsWebService.StartWorkflowRequest(
                    wf, "qwen-base", null, "pri", "sec", "/tmp/data.tar.gz", null,
                    null, null, null, true, false, 1, 2, 1e-4, "adam", 128,
                    null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null,
                    "sdz", true, false, true, List.of(), java.util.Map.of());
            ctrl.startWorkflow(mReq);
            assertEquals(wf, recorded.get(recorded.size() - 1).get(1));
        }
    }
}
