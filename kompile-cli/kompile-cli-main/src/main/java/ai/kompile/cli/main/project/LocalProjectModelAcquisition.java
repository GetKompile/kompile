/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.project;

import ai.kompile.cli.main.chat.config.KompileLocalModels;
import ai.kompile.modelmanager.KompileModelManager;
import ai.kompile.modelmanager.ManagedModelArtifactCatalog;
import ai.kompile.modelmanager.ManagedModelArtifactDownloader;
import ai.kompile.modelmanager.ManagedModelRuntimeRegistrar;
import ai.kompile.modelmanager.ModelConstants;
import ai.kompile.modelmanager.ModelDescriptor;
import ai.kompile.modelmanager.registry.ModelEntry;
import ai.kompile.project.KompileProjectInitRequest;
import ai.kompile.project.KompileProjectModel;
import ai.kompile.project.KompileProjectStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/** Direct folder-local model acquisition. This path never launches scale-out staging. */
public final class LocalProjectModelAcquisition {

    public record DefinitionMetadata(
            String repository,
            String revision,
            String format) {
    }

    public record Result(
            String modelId,
            Path modelPath,
            Path tokenizerPath,
            boolean downloaded,
            boolean dryRun,
            String disposition,
            DefinitionMetadata definition) {
    }

    private LocalProjectModelAcquisition() {
    }

    public static Result acquire(
            Path projectRoot,
            String requestedModelId,
            Map<String, Object> options,
            boolean force,
            boolean dryRun) throws IOException {
        Path root = projectRoot.toAbsolutePath().normalize();
        Map<String, Object> values = options == null ? Map.of() : options;
        String modelId = firstNonBlank(requestedModelId, string(values, "modelId"));
        Path localPath = localPath(root, string(values, "localPath"));
        if (localPath != null) {
            if (!Files.exists(localPath)) {
                throw new IOException("Local model artifact does not exist: " + localPath);
            }
            String effectiveId = firstNonBlank(modelId,
                    localPath.getFileName() == null ? "local-model" : localPath.getFileName().toString());
            Path runtimeArtifact = localRuntimeArtifact(localPath);
            Path effectivePath = runtimeArtifact == null ? localPath : runtimeArtifact;
            Path tokenizer = Files.isDirectory(localPath)
                    ? existing(localPath.resolve("tokenizer.json"))
                    : existing(effectivePath.resolveSibling("tokenizer.json"));
            if (!dryRun) {
                ManagedModelArtifactCatalog.Definition managed = modelId == null
                        ? null : ManagedModelArtifactCatalog.find(modelId).orElse(null);
                if (managed != null && Files.isRegularFile(effectivePath)
                        && effectivePath.startsWith(root.resolve("data/models").toAbsolutePath().normalize())
                        && effectivePath.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".sdz")
                        && tokenizer != null) {
                    registerConverted(root, effectiveId, effectivePath);
                } else if (runtimeArtifact != null) {
                    registerLocalRuntime(root, effectiveId, runtimeArtifact, tokenizer);
                } else {
                    registerLocalSource(root, effectiveId, localPath, tokenizer);
                }
            }
            return new Result(effectiveId, effectivePath, tokenizer, false, dryRun,
                    "local", null);
        }
        String requestedRepository = string(values, "repository");
        if (modelId == null && requestedRepository != null) {
            modelId = requestedRepository;
        }
        if (modelId == null) {
            throw new IOException("Direct model acquisition requires modelId");
        }

        ManagedModelArtifactCatalog.Definition catalog = ManagedModelArtifactCatalog.find(modelId)
                .orElse(null);
        if (catalog != null) {
            ManagedModelArtifactCatalog.Definition definition = applyOverrides(catalog, values);
            Path target = root.resolve("data/models").resolve(modelId).normalize();
            String hfToken = KompileLocalModels.resolveHuggingFaceToken(null, null);
            ManagedModelArtifactDownloader.Acquisition acquisition =
                    new ManagedModelArtifactDownloader().acquire(definition, target, force, dryRun, hfToken);
            Path modelPath = acquisition.primaryModel();
            Path tokenizerPath = acquisition.tokenizer();

            if (!dryRun) {
                register(root, definition, modelPath, "SOURCE");
            }
            String disposition = dryRun ? "preview" : acquisition.downloaded() ? "downloaded" : "cached";
            return new Result(modelId, modelPath, tokenizerPath, acquisition.downloaded(), dryRun,
                    disposition,
                    new DefinitionMetadata(definition.repository(), definition.revision(), definition.format()));
        }

        // Standard HuggingFace repository acquisition (e.g., Qwen/Qwen2.5-0.5B-Instruct-GGUF,
        // or explicit source=HUGGINGFACE + repository=owner/model, or catalog SameDiff LLM repo).
        String hfRepo = resolveHuggingFaceRepository(modelId, requestedRepository, string(values, "source"));
        if (hfRepo != null) {
            return acquireHuggingFaceRepository(root, modelId, hfRepo, string(values, "revision"), force, dryRun);
        }

        // Known ModelConstants encoders and cross-encoders (e.g., bge-base-en-v1.5, arctic-embed-l).
        ModelDescriptor encoderDescriptor = ModelConstants.getAnseriniEncoderModelDescriptor(modelId);
        if (encoderDescriptor != null) {
            return acquireCatalogEncoder(root, modelId, encoderDescriptor, dryRun, false);
        }
        ModelDescriptor crossEncoderDescriptor = ModelConstants.getCrossEncoderModelDescriptor(modelId);
        if (crossEncoderDescriptor != null) {
            return acquireCatalogEncoder(root, modelId, crossEncoderDescriptor, dryRun, true);
        }

        throw new IOException("No managed component manifest, HuggingFace repository, or catalog descriptor is "
                + "registered for model '" + modelId + "'. Pass a HuggingFace repository id (owner/model), "
                + "a localPath, or a registered catalog model id.");
    }

    private static String resolveHuggingFaceRepository(String modelId, String repository, String source) {
        if (repository != null && KompileLocalModels.isHuggingFaceRepoId(repository)) {
            return repository;
        }
        if (KompileLocalModels.isHuggingFaceRepoId(modelId)) {
            return modelId;
        }
        if (source != null && "HUGGINGFACE".equalsIgnoreCase(source) && repository != null && !repository.isBlank()) {
            return repository.trim();
        }
        ModelConstants.SameDiffLLMModelDescriptor llm = ModelConstants.getSameDiffLLMModelDescriptor(modelId);
        if (llm != null && llm.getMetadata() != null) {
            Object repo = llm.getMetadata().get("huggingface_repo");
            if (repo != null && KompileLocalModels.isHuggingFaceRepoId(String.valueOf(repo))) {
                return String.valueOf(repo).trim();
            }
        }
        return null;
    }

    private static Result acquireHuggingFaceRepository(
            Path root, String modelId, String repository, String revision, boolean force, boolean dryRun)
            throws IOException {
        KompileModelManager manager = new KompileModelManager();
        Path cacheDir = manager.getPipelineModelDirectory(repository);
        boolean alreadyCached = !force && manager.isPipelineModelCached(repository);
        if (dryRun) {
            Path previewPath = alreadyCached ? firstNonNull(localRuntimeArtifact(cacheDir), firstModelArtifact(cacheDir), cacheDir) : cacheDir;
            Path tokenizer = existing(cacheDir.resolve("tokenizer.json"));
            return new Result(modelId, previewPath, tokenizer, false, true,
                    alreadyCached ? "cached" : "preview", null);
        }
        if (force && manager.isPipelineModelCached(repository)) {
            manager.deleteCachedPipelineModel(repository);
            alreadyCached = false;
        }
        boolean downloaded = false;
        Path downloadedDir;
        if (alreadyCached) {
            downloadedDir = cacheDir;
        } else {
            String hfToken = KompileLocalModels.resolveHuggingFaceToken(null, null);
            downloadedDir = manager.downloadPipelineModel(repository, revision, hfToken, null);
            downloaded = true;
        }
        Path runtimeArtifact = localRuntimeArtifact(downloadedDir);
        Path effectivePath = runtimeArtifact != null ? runtimeArtifact
                : firstNonNull(firstModelArtifact(downloadedDir), downloadedDir);
        Path tokenizer = firstNonNull(
                existing(downloadedDir.resolve("tokenizer.json")),
                existing(downloadedDir.resolve("vocab.txt")));
        if (runtimeArtifact != null) {
            registerLocalRuntime(root, modelId, runtimeArtifact, tokenizer);
        } else {
            registerLocalSource(root, modelId, effectivePath, tokenizer);
        }
        return new Result(modelId, effectivePath, tokenizer, downloaded, false,
                downloaded ? "downloaded" : "cached", null);
    }

    private static Result acquireCatalogEncoder(
            Path root, String modelId, ModelDescriptor descriptor, boolean dryRun, boolean crossEncoder)
            throws IOException {
        Path modelsRoot = root.resolve("data/models").toAbsolutePath().normalize();
        Path expectedPath = modelsRoot.resolve(descriptor.getExpectedCacheSubpath()).normalize();
        if (dryRun) {
            boolean cached = Files.isRegularFile(expectedPath);
            Path vocab = existing(expectedPath.resolveSibling("vocab.txt"));
            return new Result(modelId, expectedPath, vocab, false, true,
                    cached ? "cached" : "preview", null);
        }
        KompileModelManager manager = new KompileModelManager(modelsRoot);
        boolean alreadyPresent = Files.isRegularFile(expectedPath);
        Path modelPath;
        Path vocabPath;
        if (crossEncoder) {
            KompileModelManager.CrossEncoderBundle bundle = manager.ensureCrossEncoderModelAvailable(modelId);
            modelPath = bundle.getModelPath();
            vocabPath = bundle.getVocabularyPath();
        } else {
            KompileModelManager.ModelBundle bundle = manager.ensureEncoderModelBundle(modelId);
            modelPath = bundle.getModelPath();
            vocabPath = bundle.getVocabularyPath();
        }
        registerCatalogRuntime(root, modelId, modelPath, vocabPath, crossEncoder ? "RERANKER" : "ENCODER",
                crossEncoder ? "cross_encoder" : "dense_encoder");
        return new Result(modelId, modelPath, vocabPath, !alreadyPresent, false,
                alreadyPresent ? "cached" : "downloaded", null);
    }

    private static void registerCatalogRuntime(
            Path root, String modelId, Path modelPath, Path vocabPath, String role, String registryType) {
        KompileProjectStore store = new KompileProjectStore();
        ensureProject(store, root);
        KompileProjectModel model = new KompileProjectModel();
        model.setId(modelId);
        model.setModelId(modelId);
        model.setRegistryModelId(modelId);
        model.setRole(role);
        model.setSource("CATALOG");
        Path absolute = modelPath.toAbsolutePath().normalize();
        model.setPath(absolute.startsWith(root) ? root.relativize(absolute).toString() : absolute.toString());
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("acquisition", "direct");
        metadata.put("artifact.stage", "RUNTIME");
        metadata.put("runtime.ready", "true");
        metadata.put("format", "SAMEDIFF");
        metadata.put("registry.type", registryType);
        metadata.put("registry.modelFile", modelPath.getFileName().toString());
        if (vocabPath != null) {
            metadata.put("tokenizer", vocabPath.toString());
            metadata.put("registry.vocabFile", vocabPath.getFileName().toString());
        }
        model.setMetadata(metadata);
        store.registerModel(root, model);
    }

    private static Path firstModelArtifact(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) return null;
        try (Stream<Path> files = Files.walk(directory, 2)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                        return name.endsWith(".gguf") || name.endsWith(".sdz") || name.endsWith(".onnx")
                                || name.endsWith(".safetensors") || name.endsWith(".bin");
                    })
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .findFirst().map(path -> path.toAbsolutePath().normalize()).orElse(null);
        }
    }

    private static Path firstNonNull(Path... paths) {
        for (Path p : paths) {
            if (p != null) return p;
        }
        return null;
    }

    /** Register a converted managed artifact with both project inventory and the runtime registry. */
    public static ModelEntry registerConverted(
            Path projectRoot, String modelId, Path convertedModel) throws IOException {
        Path root = projectRoot.toAbsolutePath().normalize();
        Path modelsRoot = root.resolve("data/models").toAbsolutePath().normalize();
        Path modelPath = convertedModel.toAbsolutePath().normalize();
        if (!Files.isRegularFile(modelPath) || !modelPath.startsWith(modelsRoot)) {
            throw new IOException("Converted managed model must exist under " + modelsRoot + ": " + modelPath);
        }
        ManagedModelArtifactCatalog.Definition definition = ManagedModelArtifactCatalog.find(modelId)
                .orElseThrow(() -> new IOException(
                        "No managed component manifest is registered for model '" + modelId + "'"));
        Path directory = modelPath.getParent();
        Path tokenizer = directory.resolve("tokenizer.json");
        if (!Files.isRegularFile(tokenizer)) {
            throw new IOException("Converted managed encoder is missing tokenizer.json beside " + modelPath);
        }

        ModelEntry entry = ManagedModelRuntimeRegistrar.register(
                modelsRoot, definition, modelPath, tokenizer);
        register(root, definition, modelPath, "RUNTIME");
        return entry;
    }

    private static ManagedModelArtifactCatalog.Definition applyOverrides(
            ManagedModelArtifactCatalog.Definition definition, Map<String, Object> options)
            throws IOException {
        String source = firstNonBlank(string(options, "source"), definition.source());
        String repository = firstNonBlank(string(options, "repository"), definition.repository());
        String revision = firstNonBlank(string(options, "revision"), definition.revision());
        String format = firstNonBlank(string(options, "format"), definition.format());
        String type = firstNonBlank(string(options, "type"), definition.modelType());
        if (!definition.source().equalsIgnoreCase(source)) {
            throw new IOException("Model '" + definition.modelId()
                    + "' component manifest is pinned to source " + definition.source());
        }
        if (!definition.repository().equals(repository)) {
            throw new IOException("Model '" + definition.modelId()
                    + "' component manifest is pinned to repository " + definition.repository());
        }
        if (!definition.revision().equals(revision)) {
            throw new IOException("Model '" + definition.modelId()
                    + "' component manifest is pinned to revision " + definition.revision());
        }
        if (!definition.format().equalsIgnoreCase(format)) {
            throw new IOException("Model '" + definition.modelId()
                    + "' component manifest is pinned to format " + definition.format());
        }
        return new ManagedModelArtifactCatalog.Definition(
                definition.modelId(), source, repository, revision, format, type,
                definition.role(), definition.primaryComponentKey(),
                definition.tokenizerComponentKey(), definition.components(), definition.metadata());
    }

    private static void register(
            Path root,
            ManagedModelArtifactCatalog.Definition definition,
            Path modelPath,
            String artifactStage) {
        KompileProjectStore store = new KompileProjectStore();
        ensureProject(store, root);
        KompileProjectModel model = new KompileProjectModel();
        model.setId(definition.modelId());
        model.setModelId(definition.modelId());
        model.setRegistryModelId(definition.modelId());
        model.setRole(definition.role());
        model.setSource(definition.source());
        model.setSourceRepository(definition.repository());
        model.setSourceRevision(definition.revision());
        model.setVersion(definition.revision());
        model.setPath(root.relativize(modelPath.toAbsolutePath().normalize()).toString());
        Map<String, String> metadata = new LinkedHashMap<>(definition.metadata());
        metadata.put("registry.type", definition.modelType());
        metadata.put("format", definition.format());
        metadata.put("acquisition", "direct");
        metadata.put("artifact.stage", artifactStage);
        metadata.put("runtime.ready", Boolean.toString("RUNTIME".equals(artifactStage)));
        if ("RUNTIME".equals(artifactStage)) {
            metadata.put("registry.framework", "samediff");
            metadata.put("registry.originalFormat", definition.format());
            metadata.put("registry.modelFile", modelPath.getFileName().toString());
            definition.component(definition.tokenizerComponentKey()).ifPresent(component ->
                    metadata.put("registry.vocabFile", component.localFileName()));
            metadata.put("registry.tokenizerDoLowerCase", "false");
            metadata.put("registry.tokenizerStripAccents", "false");
            metadata.put("registry.tokenizerAddSpecialTokens", "true");
            metadata.put("registry.tokenizerMaxLength",
                    definition.metadata().getOrDefault("max_sequence_length", "512"));
            metadata.put("registry.tokenizerPadding", "max_length");
            metadata.put("registry.tokenizerTruncation", "true");
            try {
                metadata.put("registry.checksum", ManagedModelArtifactDownloader.sha256(modelPath));
            } catch (IOException e) {
                throw new IllegalStateException("Failed to checksum converted model " + modelPath, e);
            }
        }
        model.setMetadata(metadata);
        store.registerModel(root, model);
    }

    private static void registerLocalSource(
            Path root, String modelId, Path modelPath, Path tokenizerPath) {
        KompileProjectStore store = new KompileProjectStore();
        ensureProject(store, root);
        KompileProjectModel model = new KompileProjectModel();
        model.setId(modelId);
        model.setModelId(modelId);
        model.setRegistryModelId(modelId);
        model.setRole("MODEL");
        model.setSource("LOCAL");
        Path absolute = modelPath.toAbsolutePath().normalize();
        model.setPath(absolute.startsWith(root) ? root.relativize(absolute).toString() : absolute.toString());
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("acquisition", "direct");
        metadata.put("artifact.stage", "SOURCE");
        metadata.put("runtime.ready", "false");
        if (tokenizerPath != null) metadata.put("tokenizer", tokenizerPath.toString());
        model.setMetadata(metadata);
        store.registerModel(root, model);
    }

    private static void registerLocalRuntime(
            Path root, String modelId, Path modelPath, Path tokenizerPath) {
        KompileProjectStore store = new KompileProjectStore();
        ensureProject(store, root);
        KompileProjectModel model = new KompileProjectModel();
        model.setId(modelId);
        model.setModelId(modelId);
        model.setRegistryModelId(modelId);
        String name = modelPath.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        boolean ggml = name.endsWith(".gguf") || name.endsWith(".ggml");
        model.setRole(ggml ? "LLM" : "MODEL");
        model.setSource("LOCAL");
        Path absolute = modelPath.toAbsolutePath().normalize();
        model.setPath(absolute.startsWith(root) ? root.relativize(absolute).toString() : absolute.toString());
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("acquisition", "direct");
        metadata.put("artifact.stage", "RUNTIME");
        metadata.put("runtime.ready", "true");
        metadata.put("format", ggml ? (name.endsWith(".gguf") ? "GGUF" : "GGML") : "SAMEDIFF");
        metadata.put("registry.type", ggml ? "llm_ggml" : "model");
        metadata.put("registry.modelFile", modelPath.getFileName().toString());
        if (tokenizerPath != null) {
            metadata.put("tokenizer", tokenizerPath.toString());
            metadata.put("registry.vocabFile", tokenizerPath.getFileName().toString());
        }
        model.setMetadata(metadata);
        store.registerModel(root, model);
    }

    private static Path localRuntimeArtifact(Path localPath) throws IOException {
        if (Files.isRegularFile(localPath) && runtimeForm(localPath)) {
            return localPath.toAbsolutePath().normalize();
        }
        if (!Files.isDirectory(localPath)) {
            return null;
        }
        try (Stream<Path> files = Files.walk(localPath, 2)) {
            return files.filter(Files::isRegularFile)
                    .filter(LocalProjectModelAcquisition::runtimeForm)
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .findFirst().map(path -> path.toAbsolutePath().normalize()).orElse(null);
        }
    }

    private static boolean runtimeForm(Path path) {
        String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(".gguf") || name.endsWith(".ggml")
                || name.endsWith(".sdz") || name.endsWith(".sdnb")
                || name.endsWith(".fb");
    }

    private static void ensureProject(KompileProjectStore store, Path root) {
        if (Files.isRegularFile(root.resolve(KompileProjectStore.MANIFEST_FILE))) {
            return;
        }
        KompileProjectInitRequest request = new KompileProjectInitRequest();
        Path name = root.getFileName();
        request.setName(name == null ? "kompile-project" : name.toString());
        request.setDescription("Folder-local Kompile project metadata");
        request.setInitializeGit(false);
        store.init(root, request);
    }

    private static Path localPath(Path root, String value) {
        if (value == null) return null;
        Path path = Path.of(value);
        return (path.isAbsolute() ? path : root.resolve(path)).toAbsolutePath().normalize();
    }

    private static Path existing(Path path) {
        return Files.isRegularFile(path) ? path : null;
    }

    private static String string(Map<String, Object> values, String key) {
        Object value = values.get(key);
        return value == null || value.toString().isBlank() ? null : value.toString().trim();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return null;
    }
}
