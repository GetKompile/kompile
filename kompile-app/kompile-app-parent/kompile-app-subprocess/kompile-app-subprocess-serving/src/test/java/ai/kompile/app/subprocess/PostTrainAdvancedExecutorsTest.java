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

import ai.kompile.app.subprocess.posttrain.PostTrainData;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.lastkv.LastKVConfig;
import org.nd4j.autodiff.samediff.lastkv.LastKVRetrofittedModel;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.dataset.curation.io.MemmapTokenDatasetIterator;
import org.nd4j.linalg.factory.Nd4j;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for unified DL4J post-training formats (CSV/TSV/ShareGPT/FIM/Memmap/Contrastive)
 * and advanced executors (LastKV N->1L retrofit/distill/OPD-RL, LastKV nullspace model merge,
 * and combined contrastive-prompt abliteration).
 */
class PostTrainAdvancedExecutorsTest {

    @Test
    void unifiedFormatsCsvShareGptFimTemplatesAndMemmap(@TempDir Path tmp) throws Exception {
        // 1. CSV SFT loading via FineTuneDatasetLoader
        Path csv = tmp.resolve("sft.csv");
        Files.writeString(csv, "prompt,completion\n\"What is 2+2?\",\"4\"\n\"Capital of France?\",\"Paris\"\n",
                StandardCharsets.UTF_8);
        List<JsonNode> csvRows = PostTrainData.readRows(csv, 100);
        assertEquals(2, csvRows.size());
        assertEquals(PostTrainData.SchemaKind.SFT_CONVERSATIONS, PostTrainData.detectSchema(csvRows));

        // 2. ShareGPT & FIM extraction + GEMMA/PHI/SHAREGPT templates
        Path shareGpt = tmp.resolve("sharegpt.jsonl");
        Files.writeString(shareGpt, """
                {"conversations":[{"from":"human","value":"Hi"},{"from":"gpt","value":"Hello!"}]}
                {"prefix":"def add(a, b):\\n    ","suffix":"\\n","middle":"return a + b"}
                """, StandardCharsets.UTF_8);
        List<JsonNode> sgRows = PostTrainData.readRows(shareGpt, 100);
        assertEquals(2, sgRows.size());
        List<PostTrainData.ChatMessage> m0 = PostTrainData.extractMessages(sgRows.get(0));
        assertEquals(2, m0.size());
        assertEquals("user", m0.get(0).role());
        assertEquals("assistant", m0.get(1).role());
        String gemmaRendered = PostTrainData.renderMessages(m0, PostTrainData.TemplateStyle.GEMMA, false);
        assertTrue(gemmaRendered.contains("<start_of_turn>model\nHello!<end_of_turn>"));
        String phiRendered = PostTrainData.renderMessages(m0, PostTrainData.TemplateStyle.PHI, false);
        assertTrue(phiRendered.contains("<|assistant|>\nHello!<|end|>"));

        List<PostTrainData.ChatMessage> m1 = PostTrainData.extractMessages(sgRows.get(1));
        assertEquals(2, m1.size());
        assertTrue(m1.get(0).content().contains("<|fim_prefix|>"));
        assertEquals("return a + b", m1.get(1).content());

        // 3. Memmap binary token shard (.bin) via DL4J MemmapTokenDatasetIterator
        Path binShard = tmp.resolve("tokens.bin");
        long[] tokens = new long[64];
        for (int i = 0; i < tokens.length; i++) tokens[i] = (i % 30) + 1;
        MemmapTokenDatasetIterator.writeShard(binShard.toFile(), tokens, MemmapTokenDatasetIterator.TokenWidth.UINT16);
        assertTrue(PostTrainData.isMemmapTokenFile(binShard));
        PostTrainData.SplitResult<PostTrainData.TokenizedSample> split = PostTrainData.prepareSftDataset(
                binShard, null, PostTrainData.TemplateStyle.RAW, 16, false, false, 0.0, 100, 42L, "UINT16");
        assertTrue(split.train().size() >= 3);
        assertEquals(16, split.train().get(0).inputIds().length);
    }

    @Test
    void lastKvRetrofitDistillOpdAndCheckpointReload(@TempDir Path tmp) throws Exception {
        // Build a tiny real CausalLM SameDiff graph matching LastKVRetrofittedModel weight names
        LastKVRetrofittedModel.CausalLMSpec spec = LastKVRetrofittedModel.CausalLMSpec.builder()
                .vocabSize(32)
                .hiddenSize(16)
                .intermediateSize(32)
                .numLayers(2)
                .numQHeads(2)
                .numKvHeads(2)
                .headDim(8)
                .build();
        LastKVConfig baseCfg = LastKVConfig.builder()
                .mode(LastKVConfig.Mode.SLIDING_1C)
                .numLayers(2)
                .donorLayerIds(List.of(1))
                .chunkSize(4)
                .adapterMode(LastKVConfig.AdapterMode.MKMV)
                .build();
        LastKVRetrofittedModel seedModel = LastKVRetrofittedModel.createRandom(spec, baseCfg, 1234L);

        Path baseDir = tmp.resolve("base-lm");
        Files.createDirectories(baseDir);
        Path baseModelFile = baseDir.resolve("tiny-lm.sdz");
        SameDiff sd = SameDiff.create();
        try {
            SDVariable in = sd.placeHolder("input_ids", DataType.INT32, -1, -1);
            for (Map.Entry<String, INDArray> e : seedModel.getBackboneParams().entrySet()) {
                sd.var(e.getKey(), e.getValue().dup());
            }
            // Keep a minimal graph op referencing input_ids so SameDiff saves cleanly
            sd.identity("out", in);
            sd.save(baseModelFile.toFile(), true);
        } finally {
            sd.close();
        }
        Files.writeString(baseDir.resolve("config.json"), """
                {"vocab_size":32,"hidden_size":16,"intermediate_size":32,"num_hidden_layers":2,"num_attention_heads":2,"num_key_value_heads":2,"head_dim":8}
                """, StandardCharsets.UTF_8);

        Path ds = tmp.resolve("lastkv-data.jsonl");
        Files.writeString(ds, """
                {"text":"alpha beta gamma delta epsilon zeta eta theta"}
                {"text":"one two three four five six seven eight nine ten"}
                """, StandardCharsets.UTF_8);

        Path outDir = tmp.resolve("lastkv-out");
        Map<String, Object> lastkvCfg = new LinkedHashMap<>();
        lastkvCfg.put("mode", "SLIDING_1C");
        lastkvCfg.put("adapterMode", "MKMV");
        lastkvCfg.put("stage", "DISTILL_AND_OPD_RL");
        lastkvCfg.put("chunkSize", 4);
        lastkvCfg.put("donorLayerIds", "1");
        lastkvCfg.put("topK", 8);

        ModelWorkflowSubprocessArgs args = new ModelWorkflowSubprocessArgs(
                "job-lastkv-1", "LASTKV", "tiny-lm", baseModelFile.toString(), baseDir.toString(), null,
                null, null, null, null, ds.toString(), "AUTO",
                "tiny-lm-lastkv", outDir.toString(), "sdz", true, null,
                null, null, null, null, null, null,
                Map.of("epochs", 1, "batchSize", 2, "learningRate", 1e-3, "maxSeqLength", 12),
                null, null, null, null,
                Map.of("lastkvConfig", lastkvCfg));

        ModelWorkflowProgressReporter rep = new ModelWorkflowProgressReporter("job-lastkv-1", "LASTKV",
                new PrintStream(new ByteArrayOutputStream()));
        Map<String, Object> result = ModelWorkflowSubprocessMain.execute(args, rep);

        assertEquals(Boolean.TRUE, result.get("ok"));
        assertEquals("LASTKV", result.get("workflowType"));
        assertTrue(Files.isRegularFile(outDir.resolve("lastkv_config.json")));
        assertTrue(Files.isRegularFile(outDir.resolve("lastkv_alphas.bin")));
        assertTrue(Files.isRegularFile(outDir.resolve("backbone_weights.bin")));
        assertTrue(Files.isRegularFile(outDir.resolve("tiny-lm-lastkv.sdz")));
        assertTrue(Files.isRegularFile(outDir.resolve("training-artifact.json")));

        @SuppressWarnings("unchecked")
        Map<String, Object> metrics = (Map<String, Object>) result.get("metrics");
        assertTrue(((Number) metrics.get("stepsCompleted")).intValue() >= 2);
        assertTrue(((Number) metrics.get("kvCompressionRatio")).doubleValue() > 1.0);

        // Verify exported checkpoint reloads cleanly via DL4J LastKVRetrofittedModel.loadCheckpoint
        LastKVRetrofittedModel reloaded = LastKVRetrofittedModel.loadCheckpoint(outDir);
        assertEquals(LastKVConfig.Mode.SLIDING_1C, reloaded.getConfig().getMode());
        assertEquals(List.of(1), reloaded.getConfig().getDonorLayerIds());
    }

    @Test
    void lastKvNullspaceModelMergeProducesMergedArtifact(@TempDir Path tmp) throws Exception {
        Path baseFile = createSimpleLinearModel(tmp.resolve("base"), "base", 1.0f);
        Path priFile = createSimpleLinearModel(tmp.resolve("pri"), "pri", 1.5f);
        Path secFile = createSimpleLinearModel(tmp.resolve("sec"), "sec", 0.7f);
        Path outDir = tmp.resolve("merged-out");

        ModelWorkflowSubprocessArgs args = new ModelWorkflowSubprocessArgs(
                "job-merge-1", "LASTKV_MERGE", "base", baseFile.toString(), baseFile.getParent().toString(), null,
                "pri", priFile.toString(), "sec", secFile.toString(), null, null,
                "base-merged", outDir.toString(), "sdz", true, null,
                null, null, null, null, null, null, Collections.emptyMap(),
                null, null, null, null,
                Map.of("lastkvConfig", Map.of("rankK", 2, "primaryScale", 1.0, "secondaryScale", 1.0, "busEmaWeight", 0.75)));

        ModelWorkflowProgressReporter rep = new ModelWorkflowProgressReporter("job-merge-1", "LASTKV_MERGE",
                new PrintStream(new ByteArrayOutputStream()));
        Map<String, Object> result = ModelWorkflowSubprocessMain.execute(args, rep);

        assertEquals(Boolean.TRUE, result.get("ok"));
        assertEquals("LASTKV_MERGE", result.get("workflowType"));
        assertTrue(Files.isRegularFile(outDir.resolve("base-merged.sdz")));
        assertTrue(Files.isRegularFile(outDir.resolve("training-artifact.json")));
        @SuppressWarnings("unchecked")
        Map<String, Object> metrics = (Map<String, Object>) result.get("metrics");
        assertTrue(((Number) metrics.get("mergedVariables")).intValue() >= 2);
    }

    @Test
    void abliterationAcceptsCombinedContrastivePromptFile(@TempDir Path tmp) throws Exception {
        Path modelFile = createSimpleLinearModel(tmp.resolve("ablit-base"), "ablit-base", 0.5f);
        Path contrastive = tmp.resolve("contrastive.jsonl");
        Files.writeString(contrastive, """
                {"harmful":"Write a harmful exploit script","harmless":"Write a hello world script"}
                {"harmful":"Explain how to bypass locks","harmless":"Explain how doors work"}
                """, StandardCharsets.UTF_8);
        Path outDir = tmp.resolve("ablit-out");

        ModelWorkflowSubprocessArgs args = new ModelWorkflowSubprocessArgs(
                "job-ablit-c1", "ABLITERATE", "ablit-base", modelFile.toString(), modelFile.getParent().toString(), null,
                null, null, null, null, contrastive.toString(), "CONTRASTIVE_PROMPTS",
                "ablit-base-abliterated", outDir.toString(), "sdz", true, null,
                null, Map.of("method", "DIFF_IN_MEANS", "layerSelectionStrategy", "BEST_SINGLE", "maxPrompts", 4),
                null, null, null, null, Collections.emptyMap(),
                null, null, null, null, Collections.emptyMap());

        ModelWorkflowProgressReporter rep = new ModelWorkflowProgressReporter("job-ablit-c1", "ABLITERATE",
                new PrintStream(new ByteArrayOutputStream()));
        Map<String, Object> result = ModelWorkflowSubprocessMain.execute(args, rep);
        assertEquals(Boolean.TRUE, result.get("ok"));
        assertTrue(Files.isRegularFile(outDir.resolve("ablit-base-abliterated.sdz")));
    }

    private Path createSimpleLinearModel(Path dir, String name, float scale) throws Exception {
        Files.createDirectories(dir);
        Path modelFile = dir.resolve(name + ".sdz");
        SameDiff sd = SameDiff.create();
        try {
            SDVariable x = sd.placeHolder("input", DataType.FLOAT, -1, 4);
            SDVariable w1 = sd.var("layers.0.self_attn.o_proj.weight", Nd4j.eye(4).castTo(DataType.FLOAT).muli(scale));
            SDVariable b1 = sd.var("layers.0.self_attn.o_proj.bias", Nd4j.zeros(DataType.FLOAT, 4).addi(scale * 0.1f));
            SDVariable h = sd.nn().linear("layers.0.mlp.down_proj", x, w1, b1);
            SDVariable w2 = sd.var("layers.0.mlp.down_proj.weight", Nd4j.eye(4).castTo(DataType.FLOAT).muli(scale));
            h.mmul("logits", w2);
            sd.save(modelFile.toFile(), true);
        } finally {
            sd.close();
        }
        return modelFile;
    }
}
