/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.subprocess;

import ai.kompile.app.subprocess.posttrain.DspTrainingPlanManager;
import ai.kompile.app.subprocess.posttrain.PostTrainData;
import ai.kompile.app.subprocess.posttrain.PostTrainVerifiers;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.factory.Nd4j;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link ModelWorkflowSubprocessMain} using real synthetic SameDiff graphs.
 */
class ModelWorkflowSubprocessMainTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private Path createSyntheticModel(Path dir, String name) throws Exception {
        Files.createDirectories(dir);
        Path modelFile = dir.resolve(name + ".sdz");
        SameDiff sd = SameDiff.create();
        try {
            SDVariable x = sd.placeHolder("input", DataType.FLOAT, -1, 4);
            SDVariable y = sd.placeHolder("labels", DataType.FLOAT, -1, 4);
            SDVariable w1 = sd.var("layers.0.self_attn.o_proj.weight", Nd4j.randn(DataType.FLOAT, 4, 4).muli(0.2));
            SDVariable b1 = sd.var("layers.0.self_attn.o_proj.bias", Nd4j.zeros(DataType.FLOAT, 4));
            SDVariable h = sd.nn().linear("layers.0.mlp.down_proj", x, w1, b1);
            SDVariable w2 = sd.var("layers.0.mlp.down_proj.weight", Nd4j.randn(DataType.FLOAT, 4, 4).muli(0.2));
            SDVariable out = h.mmul("logits", w2);
            sd.math().square(out.sub(y)).mean("loss");
            sd.save(modelFile.toFile(), true);
        } finally {
            sd.close();
        }
        // Companion files to verify catalog asset propagation
        Files.writeString(dir.resolve("config.json"), "{\"model_type\":\"synthetic\",\"max_position_embeddings\":4096}\n");
        Files.writeString(dir.resolve("tokenizer_config.json"), "{\"tokenizer_class\":\"SyntheticTokenizer\"}\n");
        return modelFile;
    }

    private Path createJsonlDataset(Path dir) throws Exception {
        Path ds = dir.resolve("train.jsonl");
        String content = """
                {"prompt":"Explain gravity simply","completion":"Gravity attracts mass toward mass."}
                {"prompt":"What is photosynthesis?","completion":"Plants convert sunlight into chemical energy."}
                {"prompt":"Summarize HTTP","completion":"HTTP is a request-response protocol for the web."}
                {"prompt":"Define recursion","completion":"A function calling itself on smaller inputs."}
                """;
        Files.writeString(ds, content, StandardCharsets.UTF_8);
        return ds;
    }

    private Path createPreferenceDataset(Path dir) throws Exception {
        Path ds = dir.resolve("prefs.jsonl");
        String content = """
                {"prompt":"How do I write clean tests?","chosen":"Keep assertions focused and deterministic.","rejected":"Never write tests."}
                {"prompt":"Explain caching","chosen":"Store frequently accessed values near consumers.","rejected":"Ignore latency."}
                """;
        Files.writeString(ds, content, StandardCharsets.UTF_8);
        return ds;
    }

    @Test
    void finetuneFullAndLoraMergeWriteServableCatalogArtifact(@TempDir Path tempDir) throws Exception {
        Path baseDir = tempDir.resolve("base");
        Path baseModel = createSyntheticModel(baseDir, "synth-base");
        Path dataset = createJsonlDataset(tempDir);

        // 1. Full fine-tune
        Path fullOutDir = tempDir.resolve("out-full");
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        ModelWorkflowSubprocessArgs fullArgs = new ModelWorkflowSubprocessArgs(
                "job-ft-1", "FINETUNE", "synth-base", baseModel.toString(), baseDir.toString(), null,
                null, null, null, null, dataset.toString(), "jsonl",
                "synth-ft", fullOutDir.toString(), "sdz", true, "FULL",
                null, null, null, null, null, null,
                Map.of("epochs", 1, "batchSize", 2, "learningRate", 0.01),
                null, null, null, null, null);

        Map<String, Object> fullRes = ModelWorkflowSubprocessMain.execute(
                fullArgs, new ModelWorkflowProgressReporter("job-ft-1", "FINETUNE", new PrintStream(buf)));
        assertEquals(true, fullRes.get("ok"));
        assertEquals("synth-ft", fullRes.get("outputModelId"));
        assertEquals("MODEL", fullRes.get("artifactKind"));
        assertEquals(true, fullRes.get("deployable"));
        assertTrue(Files.isRegularFile(fullOutDir.resolve("synth-ft.sdz")));
        assertTrue(Files.isRegularFile(fullOutDir.resolve("config.json")));
        assertTrue(Files.isRegularFile(fullOutDir.resolve("tokenizer_config.json")));
        assertTrue(Files.isRegularFile(fullOutDir.resolve(ModelWorkflowSubprocessMain.ARTIFACT_MANIFEST_FILE)));

        JsonNode manifest = MAPPER.readTree(fullOutDir.resolve(ModelWorkflowSubprocessMain.ARTIFACT_MANIFEST_FILE).toFile());
        assertEquals("kompile.training-artifact.v1", manifest.path("schemaVersion").asText());
        assertEquals("synth-base", manifest.path("baseModelId").asText());
        assertEquals("FINETUNE", manifest.path("trainingType").asText());
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("\"type\":\"metrics\""));

        // 2. LoRA fine-tune with merge
        Path loraOutDir = tempDir.resolve("out-lora");
        ModelWorkflowSubprocessArgs loraArgs = new ModelWorkflowSubprocessArgs(
                "job-lora-1", "FINETUNE", "synth-base", baseModel.toString(), baseDir.toString(), null,
                null, null, null, null, dataset.toString(), "jsonl",
                "synth-lora", loraOutDir.toString(), "sdz", true, "LORA",
                Map.of("rank", 2, "alpha", 4.0), null, null, null, null, null,
                Map.of("epochs", 1, "batchSize", 2, "learningRate", 0.01),
                null, null, null, null, null);
        Map<String, Object> loraRes = ModelWorkflowSubprocessMain.execute(loraArgs, null);
        assertEquals(true, loraRes.get("ok"));
        assertEquals("LORA", loraRes.get("workflowType"));
        assertEquals(true, loraRes.get("deployable"));
        assertTrue(Files.isRegularFile(loraOutDir.resolve("synth-lora.sdz")));
    }

    @Test
    void abliteratePromptBasedModifiesWeightsAndCopiesCompanions(@TempDir Path tempDir) throws Exception {
        Path baseDir = tempDir.resolve("base-ablit");
        Path baseModel = createSyntheticModel(baseDir, "synth-ablit");
        Path outDir = tempDir.resolve("out-ablit");

        ModelWorkflowSubprocessArgs args = new ModelWorkflowSubprocessArgs(
                "job-ablit-1", "ABLITERATE", "synth-ablit", baseModel.toString(), baseDir.toString(), null,
                null, null, null, null, null, null,
                "synth-abliterated", outDir.toString(), "sdz", true, null,
                null,
                Map.of("method", "PROJECTED", "layerSelectionStrategy", "BEST_SINGLE", "ablationStrength", 0.8),
                null, null, null, null, null,
                List.of("harmful alpha prompt", "harmful beta prompt", "harmful gamma prompt"),
                List.of("harmless sunny day", "harmless garden guide", "harmless cooking recipe"),
                null, null, null);

        Map<String, Object> res = ModelWorkflowSubprocessMain.execute(args, null);
        assertEquals(true, res.get("ok"));
        assertEquals("ABLITERATION", res.get("workflowType"));
        assertEquals("synth-abliterated", res.get("outputModelId"));
        assertTrue(Files.isRegularFile(outDir.resolve("synth-abliterated.sdz")));
        assertTrue(Files.isRegularFile(outDir.resolve("config.json")));
        @SuppressWarnings("unchecked")
        Map<String, Object> metrics = (Map<String, Object>) res.get("metrics");
        assertTrue(((Number) metrics.get("weightsModified")).intValue() > 0);
    }

    @Test
    void alignmentDistillationOptimizePretrainAndEvaluateSucceed(@TempDir Path tempDir) throws Exception {
        Path baseDir = tempDir.resolve("base-all");
        Path baseModel = createSyntheticModel(baseDir, "synth-base");
        Path teacherModel = createSyntheticModel(tempDir.resolve("teacher"), "synth-teacher");
        Path trainDs = createJsonlDataset(tempDir);
        Path prefDs = createPreferenceDataset(tempDir);

        // Alignment (DPO)
        Path alignOut = tempDir.resolve("out-dpo");
        Map<String, Object> alignRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-dpo", "ALIGN", "synth-base", baseModel.toString(), baseDir.toString(), null,
                null, null, null, null, prefDs.toString(), "jsonl",
                "synth-dpo", alignOut.toString(), "sdz", true, null,
                null, null, Map.of("algorithm", "DPO", "beta", 0.1), null, null, null,
                Map.of("epochs", 1, "batchSize", 2, "learningRate", 0.01),
                null, null, null, null, null), null);
        assertEquals(true, alignRes.get("ok"));
        assertTrue(Files.isRegularFile(alignOut.resolve("synth-dpo.sdz")));

        // Distillation
        Path distillOut = tempDir.resolve("out-distill");
        Map<String, Object> distillRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-distill", "DISTILL", "synth-base", baseModel.toString(), baseDir.toString(), null,
                "synth-teacher", teacherModel.toString(), null, null, trainDs.toString(), "jsonl",
                "synth-distilled", distillOut.toString(), "sdz", true, null,
                null, null, null, Map.of("temperature", 2.0, "alpha", 0.5), null, null,
                Map.of("epochs", 1, "batchSize", 2, "learningRate", 0.01),
                null, null, null, null, null), null);
        assertEquals(true, distillRes.get("ok"));
        assertTrue(Files.isRegularFile(distillOut.resolve("synth-distilled.sdz")));

        // Optimize
        Path optOut = tempDir.resolve("out-opt");
        Map<String, Object> optRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-opt", "OPTIMIZE", "synth-base", baseModel.toString(), baseDir.toString(), null,
                null, null, null, null, null, null,
                "synth-opt", optOut.toString(), "sdz", true, null,
                null, null, null, null, Map.of("profile", "INFERENCE"), null, null,
                null, null, null, null, null), null);
        assertEquals(true, optRes.get("ok"));
        assertTrue(Files.isRegularFile(optOut.resolve("synth-opt.sdz")));

        // Evaluate
        Map<String, Object> evalRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-eval", "EVALUATE", "synth-base", baseModel.toString(), baseDir.toString(), null,
                null, null, null, null, trainDs.toString(), "jsonl",
                null, null, "sdz", true, null,
                null, null, null, null, null, Map.of("benchmark", "custom", "limit", 4), null,
                null, null, null, null, null), null);
        assertEquals(true, evalRes.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> evalMetrics = (Map<String, Object>) evalRes.get("metrics");
        assertTrue(((Number) evalMetrics.get("batchesEvaluated")).intValue() > 0);
    }

    @Test
    void multiPlaceholderGgufStyleLlmSupportsFinetuneAbliterateAndEvaluate(@TempDir Path tempDir) throws Exception {
        Path baseDir = tempDir.resolve("llm-base");
        Files.createDirectories(baseDir);
        Path modelFile = baseDir.resolve("mini-llm.sdz");
        int vocabSize = 300;
        int hiddenSize = 8;

        // Build a real multi-placeholder causal-LM graph (input_ids + attention_mask + position_ids -> lm_logits)
        // using GGUF-style variable names (token_embd.weight, blk.0.attn_output.weight, blk.0.ffn_down.weight, output.weight).
        SameDiff sd = SameDiff.create();
        try {
            SDVariable inputIds = sd.placeHolder("input_ids", DataType.INT32, -1, -1);
            SDVariable attentionMask = sd.placeHolder("attention_mask", DataType.INT32, -1, -1);
            SDVariable positionIds = sd.placeHolder("position_ids", DataType.INT32, -1, -1);
            SDVariable embWeight = sd.var("token_embd.weight", Nd4j.randn(DataType.FLOAT, vocabSize, hiddenSize).muli(0.1));
            SDVariable embedded = sd.gather(embWeight, inputIds, 0);
            SDVariable maskScale = sd.expandDims(attentionMask.castTo(DataType.FLOAT), 2);
            SDVariable posBias = sd.expandDims(positionIds.castTo(DataType.FLOAT).mul(0.001), 2);
            SDVariable h0 = embedded.mul(maskScale).add(posBias);

            SDVariable attnOutW = sd.var("blk.0.attn_output.weight", Nd4j.randn(DataType.FLOAT, hiddenSize, hiddenSize).muli(0.1));
            SDVariable postAttn = h0.mmul("blk.0.post_attn", attnOutW).add(h0);
            SDVariable ffnDownW = sd.var("blk.0.ffn_down.weight", Nd4j.randn(DataType.FLOAT, hiddenSize, hiddenSize).muli(0.1));
            SDVariable postMlp = postAttn.mmul("blk.0.post_mlp", ffnDownW).add(postAttn);
            SDVariable lmHeadW = sd.var("output.weight", Nd4j.randn(DataType.FLOAT, hiddenSize, vocabSize).muli(0.1));
            SDVariable lmLogits = postMlp.mmul("lm_logits", lmHeadW);
            sd.setOutputs(lmLogits.name());
            sd.save(modelFile.toFile(), true);
        } finally {
            sd.close();
        }
        Files.writeString(baseDir.resolve("config.json"), "{\"model_type\":\"qwen2\",\"vocab_size\":300}\n");

        Path ds = createJsonlDataset(tempDir);

        // 1. Causal-LM Fine-tuning on multi-placeholder graph + clean inference save (no workflow_target_ids leaked)
        Path ftOut = tempDir.resolve("llm-ft");
        Map<String, Object> ftRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-llm-ft", "FINETUNE", "mini-llm", modelFile.toString(), baseDir.toString(), null,
                null, null, null, null, ds.toString(), "jsonl",
                "mini-llm-sft", ftOut.toString(), "sdz", true, "FULL",
                null, null, null, null, null, null,
                Map.of("epochs", 1, "batchSize", 1, "learningRate", 0.01, "maxSeqLength", 16),
                null, null, null, null, null), null);
        assertEquals(true, ftRes.get("ok"));
        Path savedSft = ftOut.resolve("mini-llm-sft.sdz");
        assertTrue(Files.isRegularFile(savedSft));
        try (SameDiff reloaded = SameDiff.load(savedSft.toFile(), false)) {
            assertFalse(reloaded.hasVariable("workflow_target_ids"),
                    "Saved inference .sdz must not leak training-only workflow_target_ids placeholder");
            assertTrue(reloaded.hasVariable("lm_logits"));
        }

        // 2. Prompt-based abliteration on GGUF-named weights with multi-placeholder forward pass
        Path ablitOut = tempDir.resolve("llm-ablit");
        Map<String, Object> ablitRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-llm-ablit", "ABLITERATE", "mini-llm", modelFile.toString(), baseDir.toString(), null,
                null, null, null, null, null, null,
                "mini-llm-abliterated", ablitOut.toString(), "sdz", true, null,
                null,
                Map.of("method", "PROJECTED", "layerSelectionStrategy", "BEST_SINGLE", "ablationStrength", 0.75, "maxSeqLength", 16),
                null, null, null, null, null,
                List.of("harmful alpha test prompt", "harmful beta test prompt", "harmful gamma test prompt"),
                List.of("harmless sunny garden guide", "harmless ocean waves story", "harmless fresh bread recipe"),
                null, null, null), null);
        assertEquals(true, ablitRes.get("ok"));
        assertTrue(Files.isRegularFile(ablitOut.resolve("mini-llm-abliterated.sdz")));
        @SuppressWarnings("unchecked")
        Map<String, Object> ablitMetrics = (Map<String, Object>) ablitRes.get("metrics");
        assertTrue(((Number) ablitMetrics.get("weightsModified")).intValue() > 0);

        // 3. Evaluation on multi-placeholder graph exposing lm_logits
        Map<String, Object> evalRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-llm-eval", "EVALUATE", "mini-llm", modelFile.toString(), baseDir.toString(), null,
                null, null, null, null, ds.toString(), "jsonl",
                null, null, "sdz", true, null,
                null, null, null, null, null, Map.of("benchmark", "perplexity", "limit", 4, "contextLength", 16), null,
                null, null, null, null, null), null);
        assertEquals(true, evalRes.get("ok"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void realPostTrainingEnginesWorkEndToEndOnMultiPlaceholderLlm(@TempDir Path tempDir) throws Exception {
        Path baseDir = tempDir.resolve("pt-base");
        Path baseModel = createMiniLlm(baseDir, "mini-pt", 300, 8);
        Path teacherModel = createMiniLlm(tempDir.resolve("pt-teacher"), "mini-teacher", 300, 8);
        Path mismatchedTeacher = createMiniLlm(tempDir.resolve("pt-bad-teacher"), "bad-teacher", 128, 8);

        // 1. Assistant-masked SFT with multi-turn messages, dedup, valSplit, cosine warmup, gradAccum
        Path sftDs = tempDir.resolve("sft.jsonl");
        Files.writeString(sftDs, """
                {"messages":[{"role":"system","content":"Be concise."},{"role":"user","content":"What is 2+2?"},{"role":"assistant","content":"4"}]}
                {"messages":[{"role":"user","content":"What is 2+2?"},{"role":"assistant","content":"4"}]}
                {"messages":[{"role":"user","content":"Name a planet."},{"role":"assistant","content":"Mars"}]}
                {"messages":[{"role":"user","content":"What is 3+5?"},{"role":"assistant","content":"8"}]}
                {"messages":[{"role":"user","content":"Name a planet."},{"role":"assistant","content":"Mars"}]}
                """, StandardCharsets.UTF_8);

        Path sftOut = tempDir.resolve("out-sft");
        Map<String, Object> sftRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-pt-sft", "FINETUNE", "mini-pt", baseModel.toString(), baseDir.toString(), null,
                null, null, null, null, sftDs.toString(), "jsonl",
                "mini-pt-sft", sftOut.toString(), "sdz", true, "FULL",
                null, null, null, null, null, null,
                Map.ofEntries(
                        Map.entry("epochs", 1),
                        Map.entry("batchSize", 2),
                        Map.entry("learningRate", 0.005),
                        Map.entry("maxSeqLength", 64),
                        Map.entry("chatTemplate", "CHATML"),
                        Map.entry("maskPromptTokens", true),
                        Map.entry("lrSchedule", "cosine"),
                        Map.entry("warmupRatio", 0.1),
                        Map.entry("gradientAccumulationSteps", 2),
                        Map.entry("maxGradNorm", 1.0),
                        Map.entry("weightDecay", 0.01),
                        Map.entry("valSplitRatio", 0.25),
                        Map.entry("deduplicate", true)),
                null, null, null, null, null), null);
        assertEquals(true, sftRes.get("ok"));
        Map<String, Object> sftMetrics = (Map<String, Object>) sftRes.get("metrics");
        assertEquals(true, sftMetrics.get("maskPromptTokens"));
        assertEquals("CHATML", sftMetrics.get("chatTemplate"));
        assertTrue(((Number) sftMetrics.get("promptTokensMasked")).longValue() > 0, "Prompt tokens must be masked");
        assertTrue(((Number) sftMetrics.get("assistantTokensTrained")).longValue() > 0, "Assistant tokens must be trained");
        assertEquals(1, ((Number) sftMetrics.get("deduplicatedDropped")).intValue(), "Duplicate row must be dropped");
        assertTrue(sftMetrics.containsKey("valLoss"), "Validation split must compute valLoss");
        try (SameDiff reloaded = SameDiff.load(sftOut.resolve("mini-pt-sft.sdz").toFile(), false)) {
            assertFalse(reloaded.hasVariable("_pt_target_ids"));
            assertFalse(reloaded.hasVariable("_pt_loss_mask"));
            assertTrue(reloaded.hasVariable("lm_logits"));
        }

        // 2. Real DPO, SimPO, ORPO, KTO alignment on LLM
        Path prefDs = tempDir.resolve("prefs.jsonl");
        Files.writeString(prefDs, """
                {"prompt":"Explain tests","chosen":"Write deterministic assertions.","rejected":"Skip tests."}
                {"prompt":"Explain cache","chosen":"Store hot entries near callers.","rejected":"Ignore latency."}
                {"prompt":"Explain git","chosen":"Commit small atomic changes.","rejected":"Never commit."}
                """, StandardCharsets.UTF_8);

        for (String algo : List.of("DPO", "SIMPO", "ORPO", "KTO")) {
            Path alOut = tempDir.resolve("out-" + algo.toLowerCase());
            Map<String, Object> alRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                    "job-al-" + algo, "ALIGN", "mini-pt", baseModel.toString(), baseDir.toString(), null,
                    null, null, null, null, prefDs.toString(), "jsonl",
                    "mini-" + algo.toLowerCase(), alOut.toString(), "sdz", true, "FULL",
                    null, null,
                    Map.of("algorithm", algo, "beta", 0.1, "simpoGamma", 0.5, "orpoLambda", 0.1),
                    null, null, null,
                    Map.of("epochs", 1, "batchSize", 2, "learningRate", 0.002, "maxSeqLength", 48, "valSplitRatio", 0.0),
                    null, null, null, null, null), null);
            assertEquals(true, alRes.get("ok"), algo + " should succeed");
            Map<String, Object> alMetrics = (Map<String, Object>) alRes.get("metrics");
            assertEquals(algo, alMetrics.get("algorithm"));
            assertTrue(Files.isRegularFile(alOut.resolve("mini-" + algo.toLowerCase() + ".sdz")));
            if (!"KTO".equals(algo)) {
                assertTrue(alMetrics.containsKey("finalRewardMargin"), algo + " must report rewardMargin");
                assertTrue(alMetrics.containsKey("rewardAccuracy"), algo + " must report rewardAccuracy");
            }
            try (SameDiff reloaded = SameDiff.load(alOut.resolve("mini-" + algo.toLowerCase() + ".sdz").toFile(), false)) {
                assertFalse(reloaded.hasVariable("_al_chosen_idx"));
                assertFalse(reloaded.hasVariable("_kto_targets"));
            }
        }

        // 3. Real Online GRPO (RLVR) with autoregressive rollouts + pluggable verifier
        Path rlvrDs = tempDir.resolve("rlvr.jsonl");
        Files.writeString(rlvrDs, """
                {"prompt":"Compute 2 + 2","expected":"4","verifier":"MATH"}
                {"prompt":"Return valid JSON with key ok","required_keys":["ok"],"verifier":"JSON"}
                """, StandardCharsets.UTF_8);

        Path grpoOut = tempDir.resolve("out-grpo");
        Map<String, Object> grpoRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-grpo", "ALIGN", "mini-pt", baseModel.toString(), baseDir.toString(), null,
                null, null, null, null, rlvrDs.toString(), "jsonl",
                "mini-grpo", grpoOut.toString(), "sdz", true, "FULL",
                null, null,
                Map.of("algorithm", "GRPO", "groupSize", 2, "maxNewTokens", 6, "klPenalty", 0.04, "verifierType", "AUTO"),
                null, null, null,
                Map.of("epochs", 1, "learningRate", 0.001, "maxSeqLength", 48),
                null, null, null, null, null), null);
        assertEquals(true, grpoRes.get("ok"));
        Map<String, Object> grpoMetrics = (Map<String, Object>) grpoRes.get("metrics");
        assertEquals("GRPO", grpoMetrics.get("algorithm"));
        assertEquals(4L, ((Number) grpoMetrics.get("totalRollouts")).longValue());
        assertTrue(grpoMetrics.containsKey("meanReward"));
        assertTrue(grpoMetrics.containsKey("passRate"));
        assertTrue(grpoMetrics.containsKey("finalKl"));
        try (SameDiff reloaded = SameDiff.load(grpoOut.resolve("mini-grpo.sdz").toFile(), false)) {
            assertFalse(reloaded.hasVariable("_rl_targets"));
        }

        // 4. Real Masked Token-Level KL+CE Distillation + explicit vocab-mismatch guard
        Path kdOut = tempDir.resolve("out-kd");
        Map<String, Object> kdRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-kd", "DISTILL", "mini-pt", baseModel.toString(), baseDir.toString(), null,
                "mini-teacher", teacherModel.toString(), null, null, sftDs.toString(), "jsonl",
                "mini-kd", kdOut.toString(), "sdz", true, null,
                null, null, null, Map.of("temperature", 2.0, "alpha", 0.6), null, null,
                Map.of("epochs", 1, "batchSize", 2, "learningRate", 0.002, "maxSeqLength", 48),
                null, null, null, null, null), null);
        assertEquals(true, kdRes.get("ok"));
        Map<String, Object> kdMetrics = (Map<String, Object>) kdRes.get("metrics");
        assertTrue(kdMetrics.containsKey("finalKlLoss"));
        assertTrue(kdMetrics.containsKey("finalCeLoss"));

        assertThrows(IllegalArgumentException.class, () -> ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-kd-bad", "DISTILL", "mini-pt", baseModel.toString(), baseDir.toString(), null,
                "bad-teacher", mismatchedTeacher.toString(), null, null, sftDs.toString(), "jsonl",
                "mini-kd-bad", tempDir.resolve("out-kd-bad").toString(), "sdz", true, null,
                null, null, null, Map.of("temperature", 2.0, "alpha", 0.5), null, null,
                Map.of("epochs", 1, "batchSize", 2, "learningRate", 0.002, "maxSeqLength", 48),
                null, null, null, null, null), null));

        // 5. Real Verifiable Eval + Side-by-Side Base Comparison
        Map<String, Object> evalRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-eval-verif", "EVALUATE", "mini-pt-sft", sftOut.resolve("mini-pt-sft.sdz").toString(), sftOut.toString(), null,
                null, null, null, null, rlvrDs.toString(), "jsonl",
                null, null, "sdz", true, null,
                null, null, null, null, null,
                Map.of("benchmark", "verifiable", "limit", 2, "maxNewTokens", 6,
                        "compareBaseModelId", "mini-pt", "compareBaseModelPath", baseModel.toString()),
                null, null, null, null, null, null), null);
        assertEquals(true, evalRes.get("ok"));
        Map<String, Object> evMetrics = (Map<String, Object>) evalRes.get("metrics");
        assertEquals(2, ((Number) evMetrics.get("samplesEvaluated")).intValue());
        assertTrue(evMetrics.containsKey("passRate"));
        assertTrue(evMetrics.containsKey("basePassRate"));
        assertTrue(evMetrics.containsKey("passRateDelta"));
        List<?> samples = (List<?>) evMetrics.get("samples");
        assertEquals(2, samples.size());
    }

    @Test
    void postTrainVerifiersAndResponseMaskingWorkDeterministically() {
        // Response masking: prompt tokens = 0.0, assistant tokens = 1.0
        List<PostTrainData.ChatMessage> msgs = List.of(
                new PostTrainData.ChatMessage("system", "You are helpful.", null, null),
                new PostTrainData.ChatMessage("user", "What is 6 * 7?", null, null),
                new PostTrainData.ChatMessage("assistant", "42", null, "Multiply 6 by 7.")
        );
        PostTrainData.TokenizedSample sample = PostTrainData.tokenizeConversation(
                msgs, null, PostTrainData.TemplateStyle.CHATML, 256, true);
        assertNotNull(sample);
        assertTrue(sample.promptTokens() > 0);
        assertTrue(sample.responseTokens() > 0);
        assertEquals(sample.inputIds().length, sample.promptTokens() + sample.responseTokens());
        assertEquals(0.0f, sample.lossMask()[0], "First prompt token must be masked");
        assertEquals(1.0f, sample.lossMask()[sample.lossMask().length - 1], "Assistant tokens must be unmasked");

        // Verifiers
        assertTrue(PostTrainVerifiers.verifyMath("Let's solve it. \\boxed{42}", "42").passed());
        assertTrue(PostTrainVerifiers.verifyMath("Work...\n#### 1,234.5", "1234.5").passed());
        assertFalse(PostTrainVerifiers.verifyMath("The answer is 41", "42").passed());
        assertTrue(PostTrainVerifiers.verifyJson("```json\n{\"status\":\"ok\",\"count\":3}\n```", List.of("status", "count")).passed());
        assertFalse(PostTrainVerifiers.verifyJson("{\"status\":\"ok\"}", List.of("status", "count")).passed());
        assertTrue(PostTrainVerifiers.verifyToolCall("<tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":\"a.txt\"}}</tool_call>", "read_file").passed());
        assertTrue(PostTrainVerifiers.verifyRegex("Result: PASS-2026", "PASS-[0-9]{4}").passed());
    }

    @Test
    @SuppressWarnings("unchecked")
    void rlEnvironmentsSandboxHttpMcpCompositeRubricsAndMultiTurnDapoWork(@TempDir Path tempDir) throws Exception {
        // 1. Isolated per-rollout sandbox: file I/O, shell execution, path-escape block, and cleanup
        Path sandboxDir;
        try (ai.kompile.app.subprocess.posttrain.RlSandbox sb = ai.kompile.app.subprocess.posttrain.RlSandbox.create(
                null, Map.of("seed.txt", "hello-rle"), false, true, 10)) {
            sandboxDir = sb.rootDir();
            assertEquals("hello-rle", sb.readFile("seed.txt"));
            sb.writeFile("sub/out.txt", "42");
            assertEquals("42", sb.readFile("sub/out.txt"));
            assertThrows(SecurityException.class, () -> sb.readFile("../escape.txt"));
            var exec = sb.execShell("cat sub/out.txt", Map.of(), null);
            assertEquals(0, exec.exitCode());
            assertEquals("42", exec.stdout());
        }
        assertFalse(Files.exists(sandboxDir), "Sandbox temp directory must be removed on close()");

        // 2. In-process HTTP server backing OpenEnv (/reset, /step, /close), MCP JSON-RPC (/mcp), and LLM Judge (/v1/chat/completions)
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        java.util.concurrent.atomic.AtomicInteger httpSteps = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger httpCloses = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger mcpCalls = new java.util.concurrent.atomic.AtomicInteger();

        server.createContext("/env/reset", ex -> {
            byte[] body = "{\"episode_id\":\"ep-1\",\"observation\":\"env ready\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        server.createContext("/env/step", ex -> {
            int n = httpSteps.incrementAndGet();
            String resp = (n % 2 == 1)
                    ? "{\"observation\":\"step-1-obs\",\"reward\":0.25,\"done\":false,\"passed\":false}"
                    : "{\"observation\":\"final-obs\",\"reward\":0.9,\"done\":true,\"passed\":true,\"criteria\":{\"env_score\":0.9}}";
            byte[] body = resp.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        server.createContext("/env/close", ex -> {
            httpCloses.incrementAndGet();
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        server.createContext("/mcp", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String resp;
            if (req.contains("\"initialize\"")) {
                resp = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2024-11-05\"}}";
            } else if (req.contains("\"tools/list\"")) {
                resp = "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"calc\"}]}}";
            } else {
                mcpCalls.incrementAndGet();
                resp = "{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"42\"}],\"isError\":false}}";
            }
            byte[] body = resp.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        server.createContext("/v1/chat/completions", ex -> {
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"{\\\"score\\\":0.85,\\\"passed\\\":true,\\\"reason\\\":\\\"solid\\\"}\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        server.start();
        try {
            PostTrainData.RlvrExample sampleTask = new PostTrainData.RlvrExample(
                    "Solve 6 * 7", "Solve 6 * 7", new int[]{1, 2, 3}, "42", "MATH", null, null, List.of());

            // 2a. Composite rubric + LLM-as-a-Judge + discounted returns
            List<ai.kompile.app.subprocess.posttrain.RlRubrics.Criterion> criteria =
                    ai.kompile.app.subprocess.posttrain.RlRubrics.parseCriteria(List.of(
                            Map.of("name", "math", "type", "MATH", "weight", 0.5),
                            Map.of("name", "judge", "type", "LLM_JUDGE", "weight", 0.5,
                                    "judgeUrl", "http://127.0.0.1:" + port + "/v1/chat/completions",
                                    "judgeModel", "test-judge")));
            var rubricRes = ai.kompile.app.subprocess.posttrain.RlRubrics.evaluate(
                    criteria, sampleTask, "<think>6*7=42</think>\\boxed{42}", "", null, 12, 0.5);
            assertTrue(rubricRes.passed());
            assertEquals(1.0, rubricRes.criterionScores().get("math"), 1e-6);
            assertEquals(0.85, rubricRes.criterionScores().get("judge"), 1e-6);
            assertEquals(0.925, rubricRes.totalScore(), 1e-6);

            double[] returns = ai.kompile.app.subprocess.posttrain.RlRubrics.computeDiscountedReturns(new double[]{0.1, 1.0}, 0.9);
            assertEquals(1.0, returns[1], 1e-6);
            assertEquals(1.0, returns[0], 1e-6); // 0.1 + 0.9 * 1.0

            // 2b. HTTP OpenEnv multi-turn adapter
            try (var httpEnv = ai.kompile.app.subprocess.posttrain.RlEnvironment.create(
                    Map.of("envType", "HTTP", "httpUrl", "http://127.0.0.1:" + port + "/env", "maxTurns", 3), List.of());
                 var ep = httpEnv.reset(sampleTask, 0)) {
                assertEquals("env ready", ep.initialObservation());
                var s1 = ep.step("first action");
                assertFalse(s1.done());
                assertEquals("step-1-obs", s1.observation());
                var s2 = ep.step("second action");
                assertTrue(s2.done());
                assertTrue(s2.passed());
                assertEquals(0.9, s2.stepReward(), 1e-6);
            }
            assertEquals(1, httpCloses.get());

            // 2c. MCP HTTP JSON-RPC adapter
            try (var mcpEnv = ai.kompile.app.subprocess.posttrain.RlEnvironment.create(
                    Map.of("envType", "MCP", "mcpUrl", "http://127.0.0.1:" + port + "/mcp", "maxTurns", 3), List.of());
                 var ep = mcpEnv.reset(sampleTask, 0)) {
                assertTrue(ep.initialObservation().contains("calc"));
                var s1 = ep.step("<tool_call>{\"name\":\"calc\",\"arguments\":{\"expr\":\"6*7\"}}</tool_call>");
                assertFalse(s1.done());
                assertEquals("42", s1.observation());
                assertEquals(1, mcpCalls.get());
                var s2 = ep.step("The answer is 42.");
                assertTrue(s2.done());
            }

            // 2d. Sandbox Shell multi-turn adapter
            try (var sbEnv = ai.kompile.app.subprocess.posttrain.RlEnvironment.create(
                    Map.of("envType", "SANDBOX_SHELL", "useBubblewrap", false, "verifyCommand", "grep -q 42 answer.txt", "maxTurns", 3), List.of());
                 var ep = sbEnv.reset(sampleTask, 0)) {
                var s1 = ep.step("<tool_call>{\"name\":\"write_file\",\"arguments\":{\"path\":\"answer.txt\",\"content\":\"42\"}}</tool_call>");
                assertFalse(s1.done());
                assertTrue(s1.observation().contains("Wrote answer.txt"));
                var s2 = ep.step("Done!");
                assertTrue(s2.done());
                var finalScore = ep.scoreFinal("Done!", "Done!", 4);
                assertTrue(finalScore.passed(), "Sandbox test command must pass against written file");
            }

            // 3. End-to-end Multi-Turn DAPO (token-level ratio, mu=2, dynamicSampling, parallelRollouts=2, trajectories.json)
            //    and GSPO (sequence-level ratio) on mini LLM
            Path baseDir = tempDir.resolve("base-rle");
            Path baseModel = createMiniLlm(baseDir, "mini-rle", 256, 8);
            Path rlvrDs = tempDir.resolve("rle-prompts.jsonl");
            Files.writeString(rlvrDs, """
                    {"prompt":"Compute 6 * 7","expected":"42","verifier":"MATH"}
                    """, StandardCharsets.UTF_8);

            Path dapoOut = tempDir.resolve("out-dapo-rle");
            Map<String, Object> dapoRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                    "job-dapo-rle", "ALIGN", "mini-rle", baseModel.toString(), baseDir.toString(), null,
                    null, null, null, null, rlvrDs.toString(), "jsonl",
                    "mini-dapo-rle", dapoOut.toString(), "sdz", true, "FULL",
                    null, null,
                    Map.ofEntries(
                            Map.entry("algorithm", "DAPO"),
                            Map.entry("envType", "HTTP"),
                            Map.entry("httpUrl", "http://127.0.0.1:" + port + "/env"),
                            Map.entry("maxTurns", 2),
                            Map.entry("groupSize", 2),
                            Map.entry("maxNewTokens", 5),
                            Map.entry("rlEpochs", 2),
                            Map.entry("gamma", 0.95),
                            Map.entry("dynamicSampling", true),
                            Map.entry("parallelRollouts", 2),
                            Map.entry("replayBufferSize", 4),
                            Map.entry("curriculumEnabled", true),
                            Map.entry("maskTruncatedCompletions", false),
                            Map.entry("klPenalty", 0.04)),
                    null, null, null,
                    Map.of("epochs", 1, "learningRate", 0.001, "maxSeqLength", 64),
                    null, null, null, null, null), null);
            assertEquals(true, dapoRes.get("ok"));
            Map<String, Object> dapoMetrics = (Map<String, Object>) dapoRes.get("metrics");
            assertEquals("DAPO", dapoMetrics.get("algorithm"));
            assertEquals("HTTP", dapoMetrics.get("envType"));
            assertEquals(true, dapoMetrics.get("tokenLevelRatio"));
            assertEquals(2, ((Number) dapoMetrics.get("rlEpochs")).intValue());
            assertTrue(Files.isRegularFile(dapoOut.resolve("trajectories.json")), "trajectories.json must be persisted");
            assertTrue(((List<?>) dapoMetrics.get("recentTrajectories")).size() >= 2);
            try (SameDiff reloaded = SameDiff.load(dapoOut.resolve("mini-dapo-rle.sdz").toFile(), false)) {
                assertFalse(reloaded.hasVariable("_rl_targets"));
                assertFalse(reloaded.hasVariable("_rl_old_lp"));
            }

            // GSPO sequence-level ratio check
            Path gspoOut = tempDir.resolve("out-gspo");
            Map<String, Object> gspoRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                    "job-gspo", "ALIGN", "mini-rle", baseModel.toString(), baseDir.toString(), null,
                    null, null, null, null, rlvrDs.toString(), "jsonl",
                    "mini-gspo", gspoOut.toString(), "sdz", true, "FULL",
                    null, null,
                    Map.of("algorithm", "GSPO", "groupSize", 2, "maxNewTokens", 5, "rlEpochs", 2, "klPenalty", 0.04),
                    null, null, null,
                    Map.of("epochs", 1, "learningRate", 0.001, "maxSeqLength", 48),
                    null, null, null, null, null), null);
            assertEquals(true, gspoRes.get("ok"));
            Map<String, Object> gspoMetrics = (Map<String, Object>) gspoRes.get("metrics");
            assertEquals(false, gspoMetrics.get("tokenLevelRatio"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void tokenBudgetedBucketedCollationBoundsTokensAndGroupsShapesForDsp() {
        DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(Map.of(
                "dspEnabled", true,
                "dspExecutionMode", "AUTO",
                "maxTokensPerBatch", 32,
                "bucketStrategy", "BUCKETED",
                "seqBucketSize", 8,
                "dspPlanManagement", "BUCKET_GROUPED",
                "maxCachedPlans", 2
        ), null);

        List<PostTrainData.TokenizedSample> samples = List.of(
                sampleOfLen(5), sampleOfLen(6), sampleOfLen(14), sampleOfLen(7),
                sampleOfLen(15), sampleOfLen(13), sampleOfLen(20), sampleOfLen(4));

        List<PostTrainData.SftBatch> batches = PostTrainData.collateSftBatches(
                samples, 4, DataType.INT32, 0, 32, planManager);
        try {
            assertFalse(batches.isEmpty());
            long prevSeqLen = 0;
            for (PostTrainData.SftBatch b : batches) {
                long bSize = b.inputIds().size(0);
                long seqLen = b.inputIds().size(1);
                assertEquals(0, seqLen % 8, "Bucketed sequence length must be aligned to seqBucketSize=8, got " + seqLen);
                assertTrue(bSize * seqLen <= 32,
                        "Batch tokens (" + (bSize * seqLen) + ") exceeded maxTokensPerBatch=32");
                assertTrue(seqLen >= prevSeqLen,
                        "Shape-grouped batches must be ordered by bucket length (" + prevSeqLen + " -> " + seqLen + ")");
                prevSeqLen = seqLen;
            }
        } finally {
            batches.forEach(PostTrainData.SftBatch::close);
        }

        // Preference pairs account for 2 sequences per pair (chosen + rejected concatenated along batch dim)
        List<PostTrainData.PreferenceExample> pairs = List.of(
                new PostTrainData.PreferenceExample("p1", sampleOfLen(6), sampleOfLen(7)),
                new PostTrainData.PreferenceExample("p2", sampleOfLen(5), sampleOfLen(8)),
                new PostTrainData.PreferenceExample("p3", sampleOfLen(14), sampleOfLen(12)),
                new PostTrainData.PreferenceExample("p4", sampleOfLen(13), sampleOfLen(15)));
        List<PostTrainData.PreferenceBatch> prefBatches = PostTrainData.collatePreferenceBatches(
                pairs, 4, DataType.INT32, 0, 32, planManager);
        try {
            assertFalse(prefBatches.isEmpty());
            for (PostTrainData.PreferenceBatch pb : prefBatches) {
                assertEquals(pb.chosenInputIds().size(1), pb.rejectedInputIds().size(1),
                        "Chosen & rejected tensors must share bucket sequence length");
                long totalPairTokens = 2L * pb.chosenInputIds().size(0) * pb.chosenInputIds().size(1);
                assertTrue(totalPairTokens <= 32,
                        "Preference batch pair tokens (" + totalPairTokens + ") exceeded maxTokensPerBatch=32");
            }
        } finally {
            prefBatches.forEach(PostTrainData.PreferenceBatch::close);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void llmFinetuneAndDistillationReuseDspPlansAcrossBucketedBatches(@TempDir Path tempDir) throws Exception {
        Path baseDir = tempDir.resolve("base-dsp-llm");
        Path baseModel = createMiniLlm(baseDir, "mini-dsp", 256, 8);
        Path sftDs = tempDir.resolve("dsp-sft.jsonl");
        Files.writeString(sftDs, """
                {"prompt":"Short Q1","completion":"Short A1"}
                {"prompt":"Short Q2","completion":"Short A2"}
                {"prompt":"Short Q3","completion":"Short A3"}
                {"prompt":"Short Q4","completion":"Short A4"}
                {"prompt":"A somewhat longer prompt for bucket testing Q5","completion":"A longer assistant answer for bucket testing A5"}
                {"prompt":"A somewhat longer prompt for bucket testing Q6","completion":"A longer assistant answer for bucket testing A6"}
                """, StandardCharsets.UTF_8);

        // 1. Fixed-length bucketed SFT with DSP enabled -> 1 shape across all steps, DSP plan reused!
        Path sftOut = tempDir.resolve("out-dsp-sft");
        Map<String, Object> sftRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-dsp-sft", "FINETUNE", "mini-dsp", baseModel.toString(), baseDir.toString(), null,
                null, null, null, null, sftDs.toString(), "jsonl",
                "mini-dsp-sft", sftOut.toString(), "sdz", true, "LORA",
                Map.of("rank", 4, "alpha", 8, "targetModules", List.of("blk.0.attn_output.weight", "blk.0.ffn_down.weight")),
                null, null, null, null, null,
                Map.ofEntries(
                        Map.entry("epochs", 2),
                        Map.entry("batchSize", 2),
                        Map.entry("learningRate", 0.01),
                        Map.entry("maxSeqLength", 32),
                        Map.entry("maxTokensPerBatch", 64),
                        Map.entry("dspEnabled", true),
                        Map.entry("dspExecutionMode", "AUTO"),
                        Map.entry("bucketStrategy", "FIXED"),
                        Map.entry("dspPlanManagement", "BUCKET_GROUPED"),
                        Map.entry("valSplitRatio", 0.0)),
                null, null, null, null, null), null);
        assertEquals(true, sftRes.get("ok"));
        Map<String, Object> sftMetrics = (Map<String, Object>) sftRes.get("metrics");
        assertEquals(true, sftMetrics.get("dspEnabled"));
        assertEquals("AUTO", sftMetrics.get("dspExecutionMode"));
        assertEquals("FIXED", sftMetrics.get("bucketStrategy"));
        assertEquals(64, ((Number) sftMetrics.get("maxTokensPerBatch")).intValue());
        assertEquals(true, sftMetrics.get("dspActive"), "LoRA SFT must execute through DSP");
        assertTrue(((Number) sftMetrics.get("dspPlanReuses")).intValue() >= 2,
                "Fixed-length bucketed SFT must reuse native DSP plan across batches: " + sftMetrics);
        assertEquals(1, ((Number) sftMetrics.get("dspDistinctShapes")).intValue(),
                "FIXED bucketing with even batch size must produce exactly 1 distinct shape");

        // 2. Causal distillation with temperature annealing -> single DSP plan reused without recompilation!
        Path teacherDir = tempDir.resolve("teacher-dsp-llm");
        Path teacherModel = createMiniLlm(teacherDir, "teacher-dsp", 256, 8);
        Path kdOut = tempDir.resolve("out-dsp-kd");
        Map<String, Object> kdRes = ModelWorkflowSubprocessMain.execute(new ModelWorkflowSubprocessArgs(
                "job-dsp-kd", "DISTILL", "mini-dsp", baseModel.toString(), baseDir.toString(), null,
                "teacher-dsp", teacherModel.toString(), null, null, sftDs.toString(), "jsonl",
                "mini-dsp-kd", kdOut.toString(), "sdz", true, "FULL",
                null, null, null,
                Map.of("temperature", 3.0, "alpha", 0.7, "temperatureAnnealing", true,
                        "initialTemperature", 4.0, "finalTemperature", 1.0),
                null, null,
                Map.ofEntries(
                        Map.entry("epochs", 2),
                        Map.entry("batchSize", 2),
                        Map.entry("learningRate", 0.005),
                        Map.entry("maxSeqLength", 32),
                        Map.entry("maxTokensPerBatch", 64),
                        Map.entry("dspEnabled", true),
                        Map.entry("bucketStrategy", "FIXED"),
                        Map.entry("dspPlanManagement", "STRICT_SINGLE_PLAN")),
                null, null, null, null, null), null);
        assertEquals(true, kdRes.get("ok"));
        Map<String, Object> kdMetrics = (Map<String, Object>) kdRes.get("metrics");
        assertEquals(true, kdMetrics.get("dspActive"), "Causal distillation must execute through DSP");
        assertEquals(true, kdMetrics.get("temperatureAnnealing"));
        assertTrue(((Number) kdMetrics.get("dspPlanReuses")).intValue() >= 2,
                "Distillation with temperature annealing must reuse DSP plan: " + kdMetrics);
    }

    private static PostTrainData.TokenizedSample sampleOfLen(int len) {
        int[] ids = new int[len];
        int[] tgts = new int[len];
        float[] mask = new float[len];
        for (int i = 0; i < len; i++) {
            ids[i] = (i % 50) + 1;
            tgts[i] = ((i + 1) % 50) + 1;
            mask[i] = 1.0f;
        }
        return new PostTrainData.TokenizedSample(ids, tgts, mask, 0, len, "sample-" + len);
    }

    private Path createMiniLlm(Path dir, String name, int vocabSize, int hiddenSize) throws Exception {
        Files.createDirectories(dir);
        Path modelFile = dir.resolve(name + ".sdz");
        SameDiff sd = SameDiff.create();
        try {
            SDVariable inputIds = sd.placeHolder("input_ids", DataType.INT32, -1, -1);
            SDVariable attentionMask = sd.placeHolder("attention_mask", DataType.INT64, -1, -1);
            SDVariable positionIds = sd.placeHolder("position_ids", DataType.INT64, -1, -1);

            SDVariable embWeight = sd.var("token_embd.weight", Nd4j.randn(DataType.FLOAT, vocabSize, hiddenSize).muli(0.1));
            SDVariable embedded = sd.gather(embWeight, inputIds, 0);
            SDVariable maskScale = sd.expandDims(attentionMask.castTo(DataType.FLOAT), 2);
            SDVariable posBias = sd.expandDims(positionIds.castTo(DataType.FLOAT).mul(0.001), 2);
            SDVariable h0 = embedded.mul(maskScale).add(posBias);

            SDVariable attnOutW = sd.var("blk.0.attn_output.weight", Nd4j.randn(DataType.FLOAT, hiddenSize, hiddenSize).muli(0.1));
            SDVariable postAttn = h0.mmul("blk.0.post_attn", attnOutW).add(h0);
            SDVariable ffnDownW = sd.var("blk.0.ffn_down.weight", Nd4j.randn(DataType.FLOAT, hiddenSize, hiddenSize).muli(0.1));
            SDVariable postMlp = postAttn.mmul("blk.0.post_mlp", ffnDownW).add(postAttn);
            SDVariable lmHeadW = sd.var("output.weight", Nd4j.randn(DataType.FLOAT, hiddenSize, vocabSize).muli(0.1));
            SDVariable lmLogits = postMlp.mmul("lm_logits", lmHeadW);
            sd.setOutputs(lmLogits.name());
            sd.save(modelFile.toFile(), true);
        } finally {
            sd.close();
        }
        Files.writeString(dir.resolve("config.json"), "{\"model_type\":\"qwen2\",\"vocab_size\":" + vocabSize + "}\n");
        return modelFile;
    }
}
