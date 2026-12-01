/* Copyright 2025 Kompile Inc. Licensed under Apache-2.0. */
package ai.kompile.cli.main.project;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.modelmanager.registry.RegistryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@TemporaryUserHome
class LocalProjectModelAcquisitionTest {

    @TempDir
    Path tempDir;

    @Test
    void dryRunResolvesPinnedComponentsWithoutStagingOrProjectMutation() throws Exception {
        LocalProjectModelAcquisition.Result result = LocalProjectModelAcquisition.acquire(
                tempDir,
                "multilingual-e5-small",
                Map.of(
                        "source", "HUGGINGFACE",
                        "repository", "intfloat/multilingual-e5-small",
                        "revision", "614241f622f53c4eeff9890bdc4f31cfecc418b3"),
                true,
                true);

        assertEquals("preview", result.disposition());
        assertTrue(result.dryRun());
        assertFalse(result.downloaded());
        assertTrue(result.modelPath().endsWith("data/models/multilingual-e5-small/model.onnx"));
        assertTrue(result.tokenizerPath().endsWith("data/models/multilingual-e5-small/tokenizer.json"));
        assertFalse(Files.exists(tempDir.resolve("data/models/multilingual-e5-small")));
        assertFalse(Files.exists(tempDir.resolve("kompile.project.json")));
    }

    @Test
    void convertedManagedEncoderRequiresItsPinnedSourceBundle() throws Exception {
        Path modelDirectory = Files.createDirectories(
                tempDir.resolve("data/models/multilingual-e5-small"));
        Path converted = Files.write(modelDirectory.resolve("model.sdz"), new byte[2_048]);
        Files.writeString(modelDirectory.resolve("tokenizer.json"), "{}");

        assertThrows(java.io.IOException.class, () ->
                LocalProjectModelAcquisition.registerConverted(
                        tempDir, "multilingual-e5-small", converted));
        assertTrue(new RegistryService(tempDir.resolve("data/models"))
                .getModel("multilingual-e5-small").isEmpty());
    }

    @Test
    void localSourceImportIsDiscoverableButNotReportedRuntimeReady() throws Exception {
        Path source = Files.write(tempDir.resolve("source.onnx"), new byte[]{1, 2, 3});

        LocalProjectModelAcquisition.acquire(
                tempDir, "local-source", Map.of("localPath", source.toString()),
                false, false);

        Map<String, Object> inventory = LocalProjectModelBootstrap.inventory(tempDir).stream()
                .filter(item -> "local-source".equals(item.get("modelId")))
                .findFirst().orElseThrow();
        assertEquals("SOURCE", inventory.get("artifactStage"));
        assertEquals("CONVERSION_REQUIRED", inventory.get("runtimeStatus"));
        assertEquals(false, inventory.get("ready"));
    }

    @Test
    void localGgufDirectoryImportIsReportedAsRuntimeReady() throws Exception {
        Path bundle = Files.createDirectories(tempDir.resolve("qwen-bundle"));
        Path gguf = Files.write(bundle.resolve("model.gguf"), new byte[]{1, 2, 3});
        Path tokenizer = Files.writeString(bundle.resolve("tokenizer.json"), "{}");

        LocalProjectModelAcquisition.Result result = LocalProjectModelAcquisition.acquire(
                tempDir, "qwen-local", Map.of("localPath", bundle.toString()),
                false, false);

        assertEquals(gguf.toAbsolutePath().normalize(), result.modelPath());
        assertEquals(tokenizer.toAbsolutePath().normalize(), result.tokenizerPath());
        Map<String, Object> inventory = LocalProjectModelBootstrap.inventory(tempDir).stream()
                .filter(item -> "qwen-local".equals(item.get("modelId")))
                .findFirst().orElseThrow();
        assertEquals("RUNTIME", inventory.get("artifactStage"));
        assertEquals("NOT_PROBED", inventory.get("runtimeStatus"));
        assertEquals(true, inventory.get("ready"));
    }

    @Test
    void huggingFaceAndCatalogEncoderDryRunsResolveWithoutProjectMutation() throws Exception {
        LocalProjectModelAcquisition.Result hfPreview = LocalProjectModelAcquisition.acquire(
                tempDir, "Qwen/Qwen2.5-0.5B-Instruct-GGUF", Map.of(), false, true);
        assertEquals("preview", hfPreview.disposition());
        assertTrue(hfPreview.dryRun());
        assertFalse(hfPreview.downloaded());
        assertFalse(Files.exists(tempDir.resolve("kompile.project.json")));

        LocalProjectModelAcquisition.Result catalogPreview = LocalProjectModelAcquisition.acquire(
                tempDir, "bge-base-en-v1.5", Map.of(), false, true);
        assertEquals("preview", catalogPreview.disposition());
        assertTrue(catalogPreview.modelPath().toString().contains("bge-base-en-v1.5"));
        assertFalse(Files.exists(tempDir.resolve("kompile.project.json")));
    }

    @Test
    void bootstrapResolvesInstalledSharedModelsAndExternalRegisteredLocalArtifacts() throws Exception {
        Path sharedChatDir = Files.createDirectories(
                Path.of(System.getProperty("user.home")).resolve(".kompile/models/chat/sample-qwen"));
        Path sharedGguf = Files.writeString(sharedChatDir.resolve("sample-qwen.gguf"), "weights");
        Files.writeString(sharedChatDir.resolve("tokenizer.json"), "{}");

        // No kompile.project.json in tempDir: shared installed model must resolve normally!
        LocalProjectModelBootstrap.ResolvedProjectModel shared =
                LocalProjectModelBootstrap.ensure(tempDir, "sample-qwen", Map.of(), false);
        assertEquals("shared", shared.disposition());
        assertEquals(sharedGguf.toAbsolutePath().normalize(), shared.modelPath());
        assertFalse(Files.exists(tempDir.resolve("kompile.project.json")));

        // An unknown unregistered model must still fail with model_runtime guidance.
        IOException missing = assertThrows(IOException.class, () ->
                LocalProjectModelBootstrap.ensure(tempDir, "nonexistent-local-model", Map.of(), false));
        assertTrue(missing.getMessage().contains("model_runtime"), missing.getMessage());

        // External absolute localPath imported into project must also resolve back through inventory/ensure.
        Path externalDir = Files.createTempDirectory("external-gguf-");
        try {
            Path externalGguf = Files.writeString(externalDir.resolve("external.gguf"), "weights");
            Files.writeString(externalDir.resolve("tokenizer.json"), "{}");
            LocalProjectModelAcquisition.acquire(
                    tempDir, "ext-model", Map.of("localPath", externalDir.toString()), false, false);
            LocalProjectModelBootstrap.ResolvedProjectModel resolvedExt =
                    LocalProjectModelBootstrap.ensure(tempDir, "ext-model", Map.of(), false);
            assertEquals(externalGguf.toAbsolutePath().normalize(), resolvedExt.modelPath());
        } finally {
            Files.deleteIfExists(externalDir.resolve("external.gguf"));
            Files.deleteIfExists(externalDir.resolve("tokenizer.json"));
            Files.deleteIfExists(externalDir);
        }
    }
}
