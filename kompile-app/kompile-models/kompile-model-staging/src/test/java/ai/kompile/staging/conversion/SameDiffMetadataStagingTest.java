/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.staging.conversion;

import ai.kompile.modelmanager.llm.LlmModelSet;
import ai.kompile.staging.execution.LlmExecutionService;
import ai.kompile.utils.LocalModelMetadata;
import ai.kompile.utils.SameDiffMetadataReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.serde.SDZSerializer;
import org.nd4j.linalg.api.buffer.DataType;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies real {@link SDZSerializer} round-trip compatibility with {@link SameDiffMetadataReader},
 * metadata extraction during conversion, and probed-over-static context precedence in
 * {@link LlmExecutionService}.
 */
class SameDiffMetadataStagingTest {

    @Test
    void realSdzSerializerMetadataIsReadableWithoutLoadingWeights(@TempDir Path dir) throws Exception {
        SameDiff sd = SameDiff.create();
        SDVariable x = sd.placeHolder("input_ids", DataType.FLOAT, -1, 4);
        SDVariable y = x.add("logits", 1.0);
        sd.setOutputs(y.name());

        Map<String, String> written = new LinkedHashMap<>();
        written.put(SameDiffMetadataReader.KEY_ARCHITECTURE, "lfm2");
        written.put(SameDiffMetadataReader.KEY_MODEL_NAME, "LFM2.5-1.2B-Instruct");
        written.put(SameDiffMetadataReader.KEY_CONTEXT_LENGTH, "32768");
        written.put("lfm2.context_length", "32768");
        written.put(SameDiffMetadataReader.KEY_HIDDEN_SIZE, "2048");
        written.put(SameDiffMetadataReader.KEY_CHAT_TEMPLATE,
                "{% if enable_thinking is defined and enable_thinking %}think{% endif %}");

        Path sdz = dir.resolve("model.sdz");
        SDZSerializer.save(sd, sdz.toFile(), true, written);

        Map<String, String> readBack = SameDiffMetadataReader.readMetadata(sdz);
        assertEquals("lfm2", readBack.get(SameDiffMetadataReader.KEY_ARCHITECTURE));
        assertEquals("32768", readBack.get(SameDiffMetadataReader.KEY_CONTEXT_LENGTH));
        assertEquals("2048", readBack.get(SameDiffMetadataReader.KEY_HIDDEN_SIZE));
        assertTrue(readBack.containsKey("nd4j.format.version"),
                "Real SDZSerializer writes internal ND4J keys alongside model metadata");

        Map<String, String> preservable = SameDiffMetadataReader.readPreservableMetadata(sdz);
        assertFalse(preservable.containsKey("nd4j.format.version"));
        assertEquals("32768", preservable.get(SameDiffMetadataReader.KEY_CONTEXT_LENGTH));

        assertEquals(Optional.of(32768), SameDiffMetadataReader.readContextLength(sdz));
        assertEquals(Optional.of("lfm2"), SameDiffMetadataReader.readArchitecture(sdz));
        assertEquals(Optional.of("LFM2.5-1.2B-Instruct"), SameDiffMetadataReader.readModelName(sdz));
        assertEquals(Optional.of(2048), SameDiffMetadataReader.readHiddenSize(sdz));

        LocalModelMetadata.ModelInfo inspected = LocalModelMetadata.inspectLocation(sdz);
        assertEquals(32768, inspected.contextLength());
        assertTrue(inspected.thinking().supported());
    }

    @Test
    void extractsSourceMetadataFromSiblingConfigJsonAndChatTemplate(@TempDir Path dir) throws Exception {
        Path weights = dir.resolve("model.safetensors");
        Files.write(weights, new byte[]{0, 0, 0, 0});
        Files.writeString(dir.resolve("config.json"), """
                {
                  "model_type": "lfm2",
                  "max_position_embeddings": 32768,
                  "hidden_size": 2048,
                  "num_hidden_layers": 16,
                  "num_attention_heads": 32,
                  "num_key_value_heads": 8,
                  "vocab_size": 65536
                }
                """);
        Files.writeString(dir.resolve("chat_template.jinja"), "{{ messages }}");

        Map<String, String> extracted = ConversionService.extractSourceModelMetadata(weights, "safetensors");
        assertEquals("safetensors", extracted.get(SameDiffMetadataReader.KEY_SOURCE_FORMAT));
        assertEquals("lfm2", extracted.get(SameDiffMetadataReader.KEY_ARCHITECTURE));
        assertEquals("32768", extracted.get(SameDiffMetadataReader.KEY_CONTEXT_LENGTH));
        assertEquals("2048", extracted.get(SameDiffMetadataReader.KEY_HIDDEN_SIZE));
        assertEquals("16", extracted.get(SameDiffMetadataReader.KEY_NUM_LAYERS));
        assertEquals("32", extracted.get(SameDiffMetadataReader.KEY_ATTENTION_HEADS));
        assertEquals("8", extracted.get(SameDiffMetadataReader.KEY_KV_HEADS));
        assertEquals("65536", extracted.get(SameDiffMetadataReader.KEY_VOCAB_SIZE));
        assertEquals("{{ messages }}", extracted.get(SameDiffMetadataReader.KEY_CHAT_TEMPLATE));
    }

    @Test
    void llmExecutionPrefersProbedArtifactMetadataOverStaticLlmModelSet() {
        LlmModelSet staleStatic = LlmModelSet.SMOLLM_135M_INSTRUCT;
        assertTrue(staleStatic.getMaxPositionEmbeddings() > 0);
        int probedContext = staleStatic.getMaxPositionEmbeddings() * 4;
        int probedHidden = staleStatic.getHiddenSize() + 512;

        int[] probedWins = LlmExecutionService.resolveModelContextAndHiddenSize(
                probedContext, probedHidden, staleStatic, 0);
        assertEquals(probedContext, probedWins[0], "Probed artifact context length must override static LlmModelSet");
        assertEquals(probedHidden, probedWins[1], "Probed artifact hidden size must override static LlmModelSet");

        int[] cappedByConfig = LlmExecutionService.resolveModelContextAndHiddenSize(
                probedContext, probedHidden, staleStatic, 1024);
        assertEquals(1024, cappedByConfig[0], "Explicit decoderConfig maxContextLength still caps probed window");

        int[] fallbackToStatic = LlmExecutionService.resolveModelContextAndHiddenSize(0, 0, staleStatic, 0);
        assertEquals(staleStatic.getMaxPositionEmbeddings(), fallbackToStatic[0]);
        assertEquals(staleStatic.getHiddenSize(), fallbackToStatic[1]);
    }
}
