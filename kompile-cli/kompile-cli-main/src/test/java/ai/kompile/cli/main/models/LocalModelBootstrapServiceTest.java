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
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.ModelLibraryTool;
import ai.kompile.cli.main.chat.tools.SemanticMemoryEngine;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalModelBootstrapServiceTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void metadataResolverReadsDynamicLocalConfigAndIgnoresHugeTokenizerSentinel(@TempDir Path tempDir)
            throws Exception {
        Path modelDir = tempDir.resolve("custom-encoder");
        Files.createDirectories(modelDir.resolve("1_Pooling"));
        Files.write(modelDir.resolve("model.sdz"), new byte[4096]);
        Files.writeString(modelDir.resolve("config.json"), """
                {
                  "model_type": "xlm-roberta",
                  "hidden_size": 1024,
                  "num_hidden_layers": 24,
                  "max_position_embeddings": 8194
                }
                """);
        Files.writeString(modelDir.resolve("tokenizer_config.json"), """
                {
                  "model_max_length": 1000000000000000019884624838656
                }
                """);
        Files.writeString(modelDir.resolve("1_Pooling/config.json"), """
                {
                  "word_embedding_dimension": 1024,
                  "pooling_mode_cls_token": true
                }
                """);

        LocalModelMetadataResolver.ModelMetadata meta =
                LocalModelMetadataResolver.inspectLocal("BAAI/bge-m3", modelDir);

        assertEquals("sdz", meta.format());
        assertTrue(meta.runnableDirectly());
        assertEquals(1024, meta.embeddingDim());
        assertEquals(8194, meta.maxSequenceLength());
        assertEquals(24, meta.numLayers());
        assertEquals("xlm-roberta", meta.architecture());
        assertEquals("CLS", meta.poolingStrategy());
        assertTrue(meta.diskBytes() >= 4096L);
        assertTrue(meta.estimatedRamBytes() > 0L);
        assertEquals("local-config", meta.metadataSource());
    }

    @Test
    void metadataResolverInspectsRemoteHuggingFaceDynamically(@TempDir Path tempDir) throws Exception {
        HuggingFaceModelLibrary library = new HuggingFaceModelLibrary(
                tempDir.resolve("home"),
                tempDir.resolve("home"),
                (repo, rev) -> {
                    ObjectNode inspected = MAPPER.createObjectNode();
                    inspected.put("repoId", repo);
                    inspected.put("revision", "main");
                    ArrayNode files = inspected.putArray("files");
                    files.addObject().put("filename", "onnx/model.onnx").put("sizeBytes", 120_000_000L);
                    files.addObject().put("filename", "config.json").put("sizeBytes", 700L);
                    files.addObject().put("filename", "tokenizer_config.json").put("sizeBytes", 400L);
                    return inspected;
                },
                (home, repo, rev, tok) -> MAPPER.createObjectNode());

        LocalModelMetadataResolver.ModelMetadata meta = LocalModelMetadataResolver.inspectRemoteHuggingFace(
                "BAAI/bge-small-en-v1.5",
                null,
                library,
                uri -> {
                    if (uri.toString().endsWith("/config.json")) {
                        ObjectNode cfg = MAPPER.createObjectNode();
                        cfg.put("model_type", "bert");
                        cfg.put("hidden_size", 384);
                        cfg.put("num_hidden_layers", 12);
                        cfg.put("max_position_embeddings", 512);
                        return Optional.of(cfg);
                    }
                    return Optional.empty();
                });

        assertEquals("onnx", meta.format());
        assertFalse(meta.runnableDirectly());
        assertEquals(384, meta.embeddingDim());
        assertEquals(512, meta.maxSequenceLength());
        assertEquals(12, meta.numLayers());
        assertEquals("bert", meta.architecture());
        assertEquals(120_001_100L, meta.diskBytes());
        assertTrue(meta.estimatedRamBytes() >= 240_000_000L);
    }

    @Test
    void statusSelectAndBootstrapWorkWithoutProjectManifestOrStaging(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("kompile-home");
        Path workspace = tempDir.resolve("spin-workspace");
        Path sharedCache = tempDir.resolve("shared-cache");
        Files.createDirectories(workspace.resolve("config"));
        Files.createDirectories(sharedCache);

        Files.writeString(workspace.resolve("config/model-presets.json"), """
                {
                  "schemaVersion": "kompile.model-presets.v1",
                  "slots": {
                    "embeddingEnglish": {
                      "default": "BAAI/bge-base-en-v1.5",
                      "options": ["BAAI/bge-small-en-v1.5", "BAAI/bge-base-en-v1.5"],
                      "role": "embedding",
                      "runtime": "local-runtime",
                      "bootstrapByDefault": true,
                      "flexible": true
                    },
                    "visionOcr": {
                      "default": "active-multimodal-chat",
                      "options": ["active-multimodal-chat", "ds4sd/SmolDocling-256M-preview"],
                      "role": "vision-ocr",
                      "runtime": "provider",
                      "bootstrapByDefault": false,
                      "flexible": true
                    },
                    "reranker": {
                      "default": "none",
                      "options": ["cross-encoder/ms-marco-MiniLM-L-6-v2", "none"],
                      "role": "reranker",
                      "runtime": "local-runtime",
                      "bootstrapByDefault": false,
                      "flexible": false
                    }
                  }
                }
                """);

        AtomicInteger downloads = new AtomicInteger();
        AtomicInteger conversions = new AtomicInteger();

        HuggingFaceModelLibrary library = new HuggingFaceModelLibrary(
                home,
                home,
                (repo, rev) -> {
                    ObjectNode inspected = MAPPER.createObjectNode();
                    inspected.put("repoId", repo);
                    inspected.put("revision", "main");
                    ArrayNode files = inspected.putArray("files");
                    files.addObject().put("filename", "onnx/model.onnx").put("sizeBytes", 2_048L);
                    files.addObject().put("filename", "config.json").put("sizeBytes", 128L);
                    return inspected;
                },
                (h, repo, rev, tok) -> {
                    downloads.incrementAndGet();
                    Path dir = sharedCache.resolve(repo.replace("/", "_"));
                    try {
                        Files.createDirectories(dir.resolve("onnx"));
                        Files.write(dir.resolve("onnx/model.onnx"), new byte[2048]);
                        Files.writeString(dir.resolve("config.json"),
                                "{\"model_type\":\"bert\",\"hidden_size\":384,\"max_position_embeddings\":512}");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                    ObjectNode out = MAPPER.createObjectNode();
                    out.put("ok", true);
                    out.put("path", dir.toString());
                    return out;
                });

        String prevCacheProp = System.getProperty(LocalModelManagerService.CACHE_DIR_PROP);
        System.setProperty(LocalModelManagerService.CACHE_DIR_PROP, sharedCache.toString());
        try {
            // 1. Without local-runtime installed, embedding slot reports RUNTIME_MISSING truthfully.
            LocalModelBootstrapService noRuntimeSvc = new LocalModelBootstrapService(
                    home, home, library, () -> false, null, null,
                    (repo, rev) -> new LocalModelMetadataResolver.ModelMetadata(
                            repo, null, "onnx", false, 384, 512, 12, "bert", null, 2048L, 134_217_728L, "test"));
            ObjectNode initialStatus = noRuntimeSvc.status(workspace, null);
            assertEquals(1, initialStatus.path("runtimeMissingCount").asInt());
            assertEquals(1, initialStatus.path("providerDelegatedCount").asInt());
            assertEquals(1, initialStatus.path("disabledCount").asInt());

            // 2. With local-runtime installed, select custom flexible HF repo; fixed slot rejects unknown option.
            LocalModelBootstrapService svc = new LocalModelBootstrapService(
                    home, home, library, () -> true,
                    (ws, modelId, src, opts) -> {
                        conversions.incrementAndGet();
                        Path targetDir = Files.isDirectory(src) ? src : src.getParent();
                        Files.write(targetDir.resolve("converted.sdz"), new byte[1024]);
                        return Map.of("ok", true);
                    },
                    null,
                    (repo, rev) -> new LocalModelMetadataResolver.ModelMetadata(
                            repo, null, "onnx", false, 384, 512, 12, "bert", null, 2048L, 134_217_728L, "test"));

            assertThrows(IllegalArgumentException.class,
                    () -> svc.select(workspace, null, "reranker", "some-org/not-in-fixed-options"));

            ObjectNode afterSelect = svc.select(workspace, null, "embeddingEnglish", "BAAI/bge-small-en-v1.5");
            assertEquals("BAAI/bge-small-en-v1.5", afterSelect.path("selectedModel").asText());
            assertTrue(Files.isRegularFile(workspace.resolve("config/model-selections.json")));

            // 3. Dry-run plans download with real remote bytes without touching disk.
            ObjectNode dryRun = svc.bootstrap(new LocalModelBootstrapService.BootstrapRequest(
                    workspace, null, LocalModelBootstrapService.Scope.SHARED, List.of(), false, true, false, true, null));
            assertEquals(0, downloads.get());
            assertEquals(2048L, dryRun.path("plannedDownloadBytes").asLong());
            assertEquals("would_download", dryRun.path("actions").get(0).path("action").asText());

            // 4. Real bootstrap downloads into shared cache, auto-converts ONNX -> SDZ, and lands READY.
            ObjectNode applied = svc.bootstrap(new LocalModelBootstrapService.BootstrapRequest(
                    workspace, null, LocalModelBootstrapService.Scope.SHARED, List.of(), false, false, false, true, null));
            assertTrue(applied.path("ok").asBoolean());
            assertEquals(1, downloads.get());
            assertEquals(1, conversions.get());
            assertEquals("downloaded_and_converted", applied.path("actions").get(0).path("action").asText());
            assertEquals("READY", applied.path("actions").get(0).path("state").asText());
            assertEquals(384, applied.path("actions").get(0).path("metadata").path("embeddingDim").asInt());
            assertFalse(Files.exists(workspace.resolve("kompile.project.json")),
                    "Shared-scope local bootstrap must not require or create kompile.project.json");

            // 5. SemanticMemoryEngine resolves the selected slot dynamically (zero hardcoded model constant).
            SemanticMemoryEngine engine = new SemanticMemoryEngine(workspace);
            assertEquals("BAAI/bge-small-en-v1.5", engine.resolveConfiguredEmbeddingModelId());

            // 6. ModelLibraryTool exposes slots/status in any folder without a project manifest.
            ModelLibraryTool tool = new ModelLibraryTool(MAPPER, () -> library, () -> svc);
            PermissionService permissions = new PermissionService();
            permissions.setUserOverride("model_library", PermissionService.PermissionLevel.ALLOW);
            ToolContext ctx = new ToolContext(
                    "test-session",
                    AgentConfig.builder("test-agent").enabledTools(java.util.Set.of("model_library")).build(),
                    permissions,
                    workspace,
                    new ToolRegistry(MAPPER));
            ToolResult slotsResult = tool.execute(MAPPER.createObjectNode().put("action", "slots"), ctx);
            assertFalse(slotsResult.isError(), slotsResult.getOutput());
            JsonNode slotsJson = MAPPER.readTree(slotsResult.getOutput());
            assertEquals(1, slotsJson.path("readyCount").asInt());
        } finally {
            if (prevCacheProp == null) {
                System.clearProperty(LocalModelManagerService.CACHE_DIR_PROP);
            } else {
                System.setProperty(LocalModelManagerService.CACHE_DIR_PROP, prevCacheProp);
            }
        }
    }

    @Test
    void mlxSafetensorsCandidatesCarryMlxQuantBadgeWithoutBlocking(@TempDir Path tempDir) throws Exception {
        HuggingFaceModelLibrary library = new HuggingFaceModelLibrary(
                tempDir.resolve("home"),
                tempDir.resolve("home"),
                (repo, rev) -> {
                    ObjectNode inspected = MAPPER.createObjectNode();
                    inspected.put("repoId", repo);
                    inspected.put("revision", "main");
                    ArrayNode files = inspected.putArray("files");
                    files.addObject().put("filename", "model-00001-of-00007.safetensors").put("sizeBytes", 3_000_000_000L);
                    files.addObject().put("filename", "model-00002-of-00007.safetensors").put("sizeBytes", 3_000_000_000L);
                    files.addObject().put("filename", "config.json").put("sizeBytes", 4096L);
                    return inspected;
                },
                (home, repo, rev, tok) -> MAPPER.createObjectNode());

        ObjectNode unsloth = library.resolveReference("unsloth/Qwen4-35B-A3B-MLX-4bit");
        assertEquals(1, unsloth.path("candidates").size());
        assertEquals("safetensors", unsloth.path("candidates").get(0).path("format").asText());
        assertEquals("MLX-4BIT", unsloth.path("candidates").get(0).path("quantization").asText());

        ObjectNode mlxCommunity = library.resolveReference("mlx-community/Qwen4-35B-A3B-8bit");
        assertEquals(1, mlxCommunity.path("candidates").size());
        assertEquals("MLX-8BIT", mlxCommunity.path("candidates").get(0).path("quantization").asText());
    }

    @Test
    void huggingFaceLibraryFiltersAuxiliaryGgufsAndMetadataResolverDetectsSafetensorsQuants(@TempDir Path tempDir)
            throws Exception {
        HuggingFaceModelLibrary library = new HuggingFaceModelLibrary(
                tempDir.resolve("home"),
                tempDir.resolve("home"),
                (repo, rev) -> {
                    ObjectNode inspected = MAPPER.createObjectNode();
                    inspected.put("repoId", repo);
                    inspected.put("revision", "main");
                    ArrayNode files = inspected.putArray("files");
                    files.addObject().put("filename", "model-Q4_K_M.gguf").put("sizeBytes", 4_000_000_000L);
                    files.addObject().put("filename", "mmproj-BF16.gguf").put("sizeBytes", 800_000_000L);
                    files.addObject().put("filename", "imatrix.gguf").put("sizeBytes", 1_000_000L);
                    files.addObject().put("filename", "adapter-lora.gguf").put("sizeBytes", 50_000_000L);
                    files.addObject().put("filename", "control_vector.gguf").put("sizeBytes", 2_000_000L);
                    files.addObject().put("filename", "mtp-Q4_K_M.gguf").put("sizeBytes", 500_000_000L);
                    return inspected;
                },
                (home, repo, rev, tok) -> MAPPER.createObjectNode());

        ObjectNode resolved = library.resolveReference("org/SomeModel-GGUF");
        assertEquals(1, resolved.path("candidates").size(),
                "Auxiliary GGUFs (imatrix, lora, control_vector, mmproj, mtp) must not appear as primary candidates");
        assertEquals("Q4_K_M", resolved.path("candidates").get(0).path("quantization").asText());

        // SafeTensors config.json quant detection: MLX affine (supported), AWQ (flagged unsupported), BNB (flagged unsupported)
        Path mlxDir = tempDir.resolve("mlx-model");
        Files.createDirectories(mlxDir);
        Files.write(mlxDir.resolve("model.safetensors"), new byte[128]);
        Files.writeString(mlxDir.resolve("config.json"), """
                {"model_type": "qwen4_moe", "quantization": {"group_size": 64, "bits": 4, "mode": "affine"}}
                """);
        LocalModelMetadataResolver.ModelMetadata mlxMeta = LocalModelMetadataResolver.inspectLocal("unsloth/Qwen4-MLX-4bit", mlxDir);
        assertEquals("MLX-4BIT", mlxMeta.quantizationType());
        assertTrue(mlxMeta.runnableDirectly());

        Path awqDir = tempDir.resolve("awq-model");
        Files.createDirectories(awqDir);
        Files.write(awqDir.resolve("model.safetensors"), new byte[128]);
        Files.writeString(awqDir.resolve("config.json"), """
                {"model_type": "qwen2", "quantization_config": {"quant_method": "awq", "bits": 4, "group_size": 128}}
                """);
        LocalModelMetadataResolver.ModelMetadata awqMeta = LocalModelMetadataResolver.inspectLocal("org/Qwen2-AWQ", awqDir);
        assertEquals("AWQ-4BIT", awqMeta.quantizationType());
        assertFalse(awqMeta.runnableDirectly());
        assertNotNull(awqMeta.ggufSummary());
        assertTrue(awqMeta.ggufSummary().contains("AWQ"), awqMeta.ggufSummary());

        Path nvfp4Dir = tempDir.resolve("qwen35-nvfp4");
        Files.createDirectories(nvfp4Dir);
        Files.write(nvfp4Dir.resolve("model.safetensors"), new byte[128]);
        Files.writeString(nvfp4Dir.resolve("config.json"), """
                {
                  "model_type": "qwen3_5",
                  "architectures": ["Qwen3_5ForConditionalGeneration"],
                  "quantization_config": {
                    "quant_method": "compressed-tensors",
                    "format": "mixed-precision",
                    "config_groups": {
                      "group_0": {"format": "float-quantized", "weights": {"num_bits": 8, "type": "float"}},
                      "group_1": {"format": "nvfp4-pack-quantized", "weights": {"num_bits": 4, "type": "float"}}
                    }
                  }
                }
                """);
        LocalModelMetadataResolver.ModelMetadata nvfp4Meta =
                LocalModelMetadataResolver.inspectLocal("unsloth/Qwen3.8-27B-NVFP4", nvfp4Dir);
        assertEquals("NVFP4+FP8", nvfp4Meta.quantizationType());
        assertTrue(nvfp4Meta.runnableDirectly());
        assertNotNull(nvfp4Meta.ggufSummary());
        assertTrue(nvfp4Meta.ggufSummary().contains("NVFP4+FP8"), nvfp4Meta.ggufSummary());
    }

    @Test
    void metadataResolverDetectsGgufTypeAndQuantizationWithoutConfigJson(@TempDir Path tempDir) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        writeLeU32(out, 0x46554747L); // GGUF
        writeLeU32(out, 3);           // version
        writeLeU64(out, 1);           // tensor_count
        writeLeU64(out, 6);           // kv_count
        writeGgufKvString(out, "general.type", "model");
        writeGgufKvString(out, "general.architecture", "qwen3moe");
        writeGgufKvU32(out, "general.file_type", 15); // Q4_K_M
        writeGgufKvU32(out, "qwen3moe.context_length", 32_768);
        writeGgufKvU32(out, "qwen3moe.embedding_length", 2_048);
        writeGgufKvU32(out, "qwen3moe.block_count", 48);
        // 1 tensor descriptor of type Q4_K (12)
        writeGgufString(out, "blk.0.attn_q.weight");
        writeLeU32(out, 2);
        writeLeU64(out, 2048);
        writeLeU64(out, 2048);
        writeLeU32(out, 12);
        writeLeU64(out, 0);

        Path ggufFile = tempDir.resolve("qwen3-q4km.gguf");
        Files.write(ggufFile, out.toByteArray());

        LocalModelMetadataResolver.ModelMetadata meta =
                LocalModelMetadataResolver.inspectLocal("unsloth/Qwen3-GGUF", ggufFile);
        assertEquals("gguf", meta.format());
        assertTrue(meta.runnableDirectly());
        assertEquals("qwen3moe", meta.architecture());
        assertEquals("Q4_K_M", meta.quantizationType());
        assertEquals("model", meta.ggufType());
        assertEquals(2_048, meta.embeddingDim());
        assertEquals(32_768, meta.maxSequenceLength());
        assertEquals(48, meta.numLayers());
        assertEquals("local-gguf-header", meta.metadataSource());
        assertNotNull(meta.ggufSummary());
        assertTrue(meta.ggufSummary().contains("Q4_K_M"), meta.ggufSummary());
    }

    private static void writeLeU32(java.io.ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 4; i++) out.write((int) ((v >>> (8 * i)) & 0xFF));
    }

    private static void writeLeU64(java.io.ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) out.write((int) ((v >>> (8 * i)) & 0xFF));
    }

    private static void writeGgufString(java.io.ByteArrayOutputStream out, String s) throws Exception {
        byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        writeLeU64(out, b.length);
        out.write(b);
    }

    private static void writeGgufKvString(java.io.ByteArrayOutputStream out, String k, String v) throws Exception {
        writeGgufString(out, k);
        writeLeU32(out, 8);
        writeGgufString(out, v);
    }

    private static void writeGgufKvU32(java.io.ByteArrayOutputStream out, String k, long v) throws Exception {
        writeGgufString(out, k);
        writeLeU32(out, 4);
        writeLeU32(out, v);
    }

    @Test
    void semanticMemoryEngineHasNoHardcodedDefaultModelWhenUnconfigured(@TempDir Path tempDir) {
        String prevProp = System.getProperty("kompile.memory.dense.model");
        System.clearProperty("kompile.memory.dense.model");
        try {
            SemanticMemoryEngine engine = new SemanticMemoryEngine(tempDir);
            // If host has no ~/.kompile/config/model-selections.json embedding slot and no env var,
            // it must not fall back to a hardcoded bge-base-en-v1.5 constant.
            String resolved = engine.resolveConfiguredEmbeddingModelId();
            if (System.getenv("KOMPILE_MEMORY_DENSE_MODEL") == null
                    && !Files.isRegularFile(Path.of(System.getProperty("user.home"), ".kompile/config/model-selections.json"))) {
                assertNull(resolved);
            } else {
                assertNotNull(resolved);
            }
        } finally {
            if (prevProp != null) {
                System.setProperty("kompile.memory.dense.model", prevProp);
            }
        }
    }
}
