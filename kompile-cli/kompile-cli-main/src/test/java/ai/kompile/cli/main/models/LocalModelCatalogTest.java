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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LocalModelCatalogTest {

    @Test
    void registerListInspectAndRemoveCatalogModelWithCompanionAssets(@TempDir Path tempDir) throws Exception {
        Path kompileHome = tempDir.resolve("kompile-home");
        Path installRoot = tempDir.resolve("install-root");
        Files.createDirectories(kompileHome);
        Files.createDirectories(installRoot);

        // Prepare a fake base model directory with companion tokenizer/config files
        Path baseDir = tempDir.resolve("base-model");
        Files.createDirectories(baseDir);
        Files.writeString(baseDir.resolve("tokenizer.json"), "{\"version\":\"1.0\"}\n");
        Files.writeString(baseDir.resolve("config.json"), "{\"max_position_embeddings\":8192}\n");

        // Prepare a trained artifact outside ~/.kompile/models
        Path artifactFile = tempDir.resolve("staging-out").resolve("my-ablit.sdz");
        Files.createDirectories(artifactFile.getParent());
        Files.writeString(artifactFile, "synthetic-sdz-payload");

        LocalModelCatalog.Entry entry = LocalModelCatalog.register(
                kompileHome,
                "qwen-abliterated",
                artifactFile,
                "Qwen/Qwen2.5-0.5B-Instruct",
                baseDir,
                "ABLITERATION",
                LocalModelCatalog.KIND_MODEL,
                Map.of("weightsModified", 12, "directionsApplied", 1),
                Map.of(),
                List.of("abliterated", "local"));

        assertEquals("qwen-abliterated", entry.id());
        assertEquals("ABLITERATION", entry.workflowType());
        assertEquals("Qwen/Qwen2.5-0.5B-Instruct", entry.baseModelId());
        assertTrue(entry.deployable());
        assertFalse(entry.isAdapterOnly());

        Path savedDir = kompileHome.resolve("models").resolve("qwen-abliterated");
        assertTrue(Files.isRegularFile(savedDir.resolve("my-ablit.sdz")));
        assertTrue(Files.isRegularFile(savedDir.resolve("tokenizer.json")));
        assertTrue(Files.isRegularFile(savedDir.resolve("config.json")));
        assertTrue(Files.isRegularFile(savedDir.resolve(LocalModelCatalog.TRAINING_MANIFEST_FILE)));
        assertTrue(Files.isRegularFile(LocalModelCatalog.catalogIndexFile(kompileHome)));

        // Register a PEFT adapter-only entry and verify adapter-only detection
        Path adapterFile = tempDir.resolve("adapter-out").resolve("adapter_model.fb");
        Files.createDirectories(adapterFile.getParent());
        Files.writeString(adapterFile, "synthetic-adapter-payload");

        LocalModelCatalog.Entry adapterEntry = LocalModelCatalog.register(
                kompileHome,
                "qwen-lora-adapter",
                adapterFile,
                "Qwen/Qwen2.5-0.5B-Instruct",
                baseDir,
                "LORA",
                LocalModelCatalog.KIND_PEFT_ADAPTER,
                Map.of("finalLoss", 0.42),
                Map.of("path", "/tmp/train.jsonl"),
                List.of("lora"));
        assertTrue(adapterEntry.isAdapterOnly());
        assertTrue(LocalModelCatalog.isAdapterOnlyDirectory(Path.of(adapterEntry.path())));
        assertFalse(LocalModelCatalog.isAdapterOnlyDirectory(savedDir));

        // Verify LocalModelManagerService.list() surfaces catalog entries with lineage
        ObjectNode listResp = LocalModelManagerService.list(kompileHome, installRoot);
        JsonNode modelsArr = listResp.path("models");
        assertTrue(modelsArr.isArray());
        JsonNode foundModel = null;
        JsonNode foundAdapter = null;
        for (JsonNode n : modelsArr) {
            if ("qwen-abliterated".equals(n.path("id").asText())) foundModel = n;
            if ("qwen-lora-adapter".equals(n.path("id").asText())) foundAdapter = n;
        }
        assertNotNull(foundModel, "Saved catalog model must appear in LocalModelManagerService.list()");
        assertEquals("local-catalog", foundModel.path("source").asText());
        assertEquals("ABLITERATION", foundModel.path("workflowType").asText());
        assertEquals("Qwen/Qwen2.5-0.5B-Instruct", foundModel.path("baseModelId").asText());
        assertTrue(foundModel.path("removable").asBoolean());

        assertNotNull(foundAdapter, "Saved PEFT adapter must appear in LocalModelManagerService.list()");
        assertEquals("PEFT_ADAPTER", foundAdapter.path("artifactKind").asText());
        assertFalse(foundAdapter.path("deployable").asBoolean());

        // Verify LocalModelManagerService.removeCachedModel() cleanly deletes user catalog entries
        ObjectNode removeResp = LocalModelManagerService.removeCachedModel(kompileHome, "qwen-abliterated");
        assertTrue(removeResp.path("ok").asBoolean());
        assertFalse(Files.exists(savedDir));
        assertTrue(LocalModelCatalog.find(kompileHome, "qwen-abliterated").isEmpty());
    }
}
