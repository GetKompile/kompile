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
}
