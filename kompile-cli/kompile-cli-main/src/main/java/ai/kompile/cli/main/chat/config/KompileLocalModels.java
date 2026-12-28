/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.KompileLocalServingBootstrap;
import ai.kompile.cli.main.models.HuggingFaceModelSearch;
import ai.kompile.cli.main.models.LocalModelCatalog;
import ai.kompile.cli.main.models.LocalModelDownloadProgress;
import ai.kompile.cli.main.models.LocalModelManagerService;
import ai.kompile.cli.main.project.LocalProjectModelBootstrap;
import ai.kompile.modelmanager.KompileModelManager;
import ai.kompile.modelmanager.registry.ModelEntry;
import ai.kompile.modelmanager.registry.ModelMetadata;
import ai.kompile.modelmanager.registry.ModelRegistry;
import ai.kompile.project.KompileProjectStore;
import ai.kompile.utils.LocalModelMetadata;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Inventory of models the first-party {@code kompile-local} provider can serve,
 * plus direct HuggingFace GGUF/weights acquisition.
 *
 * <p>This is the option source for setup and the in-session model picker. It
 * mirrors the kompile-chat-local option surface: installed local models
 * (distribution, {@code ~/.kompile/models}, and the current project's
 * {@code data/models} registry), cached HuggingFace downloads, and a download
 * action for new HuggingFace repositories.</p>
 */
public final class KompileLocalModels {

    /** Picker action appended after the installed inventory. */
    public static final String DOWNLOAD_ACTION =
            "Download from HuggingFace (owner/model, e.g. Qwen/Qwen2.5-0.5B-Instruct-GGUF)…";
    /** Picker action appended after the download action. */
    public static final String LOCAL_PATH_ACTION =
            "Use a local model file or directory…";

    private KompileLocalModels() {
    }

    /**
     * Every model id the local provider can currently resolve, deterministic and
     * deduplicated: HuggingFace-cached repos first, then installed distribution
     * and user models, then the current project's registered chat models. Each
     * entry carries the thinking levels its own chat template declares
     * ({@link LocalModelThinking}).
     */
    public static List<LiveModelDiscovery.Model> discover() {
        return discover(new KompileModelManager());
    }

    /** Overload pinning the cache root so tests never touch the user cache. */
    static List<LiveModelDiscovery.Model> discover(KompileModelManager manager) {
        List<LiveModelDiscovery.Model> models = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        LocalRunnerMetadataProber.KompileStatusMetadata stagingStatus =
                LocalRunnerMetadataProber.probeKompileStatus(LocalModelManagerService.stagingBaseUrl()).orElse(null);
        // Surface already-running local servers FIRST so inline chat immediately sees and prefers
        // a model the user already started rather than prompting a fresh load of a different model.
        for (LocalModelManagerService.RunningServer srv
                : LocalModelManagerService.activeRunningServers(KompileHome.homeDirectory().toPath())) {
            if (srv == null || srv.modelId() == null || srv.modelId().isBlank()) {
                continue;
            }
            if (seen.add(srv.modelId().toLowerCase(Locale.ROOT))) {
                LocalRunnerMetadataProber.KompileStatusMetadata liveStatus =
                        LocalRunnerMetadataProber.probeKompileStatus(srv.baseUrl()).orElse(stagingStatus);
                models.add(reconciledLiveModel(srv.modelId(), manager, liveStatus));
            }
        }
        for (String id : cachedHuggingFaceModelIds(manager)) {
            if (seen.add(id.toLowerCase(Locale.ROOT))) {
                models.add(reconciledLiveModel(id, manager, stagingStatus));
            }
        }
        for (LocalModelCatalog.Entry entry : LocalModelCatalog.list(KompileHome.homeDirectory().toPath())) {
            if (entry.deployable() && !entry.isAdapterOnly() && seen.add(entry.id().toLowerCase(Locale.ROOT))) {
                models.add(reconciledLiveModel(entry.id(), manager, stagingStatus));
            }
        }
        for (String id : installedModelIds(manager.getBaseCachePath().resolve("pipelines"))) {
            if (seen.add(id.toLowerCase(Locale.ROOT))) {
                models.add(reconciledLiveModel(id, manager, stagingStatus));
            }
        }
        for (String id : projectModelIds()) {
            if (seen.add(id.toLowerCase(Locale.ROOT))) {
                models.add(reconciledLiveModel(id, manager, stagingStatus));
            }
        }
        for (String id : LocalModelManagerService.fetchStagingModelIds(LocalModelManagerService.stagingBaseUrl())) {
            if (seen.add(id.toLowerCase(Locale.ROOT))) {
                models.add(reconciledLiveModel(id, manager, stagingStatus));
            }
        }
        if (stagingStatus != null && stagingStatus.modelId() != null && !stagingStatus.modelId().isBlank()
                && seen.add(stagingStatus.modelId().toLowerCase(Locale.ROOT))) {
            models.add(reconciledLiveModel(stagingStatus.modelId(), manager, stagingStatus));
        }
        return models;
    }

    /**
     * Build one reconciled {@link LiveModelDiscovery.Model} for a local model id using both local
     * artifact metadata ({@link LocalModelMetadata}) and live staging/serving status when loaded.
     */
    static LiveModelDiscovery.Model reconciledLiveModel(
            String modelId,
            KompileModelManager manager,
            LocalRunnerMetadataProber.KompileStatusMetadata stagingStatus) {
        LocalModelMetadata.ModelInfo info = inspectModel(modelId, manager);
        LocalModelMetadata.ThinkingControls controls = info.thinking();
        List<String> variants = controls.values();
        Map<String, String> labels = controls.labels();
        String defaultValue = controls.defaultValue();
        String source = variants.isEmpty() ? "" : LocalModelThinking.CAPABILITY_SOURCE;
        int contextWindow = info.contextLength();
        if (contextWindow <= 0) {
            contextWindow = registryContextLength(modelId);
        }
        int maxOutput = 0;

        if (stagingStatus != null && stagingStatus.modelId() != null
                && stagingStatus.modelId().equalsIgnoreCase(modelId)) {
            if (stagingStatus.maxContextLength() > 0) {
                contextWindow = stagingStatus.maxContextLength();
            }
            if (stagingStatus.maxOutputTokens() > 0) {
                maxOutput = stagingStatus.maxOutputTokens();
            }
            if (variants.isEmpty() && !stagingStatus.thinkingVariants().isEmpty()) {
                variants = stagingStatus.thinkingVariants();
                labels = stagingStatus.thinkingLabels();
                defaultValue = stagingStatus.defaultThinking();
                source = "local:kompile-status";
            }
        }
        return new LiveModelDiscovery.Model(
                modelId, variants, labels, defaultValue, false, source, contextWindow, maxOutput);
    }

    /** Reconciled local artifact metadata (thinking controls, context length, vision support). */
    public static LocalModelMetadata.ModelInfo inspectModel(String modelId, KompileModelManager manager) {
        try {
            Path location = LocalModelThinking.modelLocation(modelId, manager == null ? new KompileModelManager() : manager);
            return location == null ? LocalModelMetadata.ModelInfo.EMPTY : LocalModelMetadata.inspectLocation(location);
        } catch (RuntimeException unavailable) {
            return LocalModelMetadata.ModelInfo.EMPTY;
        }
    }

    /**
     * Local disk context length probed from the model artifact ({@code .sdz}/{@code .sdnb}
     * FlatGraph metadata, GGUF header, or {@code config.json}) or the promoted model registry's
     * {@code metadata.max_sequence_length}, or 0 if unknown.
     */
    public static int localContextLength(String modelId) {
        if (modelId == null || modelId.isBlank()) return 0;
        int fromArtifact = inspectModel(modelId, null).contextLength();
        if (fromArtifact > 0) return fromArtifact;
        return registryContextLength(modelId);
    }

    static int registryContextLength(String modelId) {
        if (modelId == null || modelId.isBlank()) return 0;
        List<Path> candidates = new ArrayList<>(2);
        Path projectRoot = currentProjectRoot();
        if (projectRoot != null) {
            candidates.add(projectRoot.resolve("data").resolve("models").resolve("registry.json"));
        }
        try {
            candidates.add(KompileHome.homeDirectory().toPath().resolve("models").resolve("registry.json"));
        } catch (RuntimeException ignored) {
            // Unresolved home directory
        }
        for (Path registryFile : candidates) {
            int ctx = readRegistryContextLength(registryFile, modelId);
            if (ctx > 0) return ctx;
        }
        return 0;
    }

    static int readRegistryContextLength(Path registryFile, String modelId) {
        if (registryFile == null || !Files.isRegularFile(registryFile) || modelId == null || modelId.isBlank()) {
            return 0;
        }
        try {
            ModelRegistry registry = JsonUtils.standardMapper().readValue(registryFile.toFile(), ModelRegistry.class);
            if (registry == null || registry.getModels() == null) return 0;
            String needle = modelId.trim();
            ModelEntry entry = registry.getModels().get(needle);
            if (entry == null) {
                for (Map.Entry<String, ModelEntry> candidate : registry.getModels().entrySet()) {
                    if (candidate.getKey() != null && candidate.getKey().equalsIgnoreCase(needle)) {
                        entry = candidate.getValue();
                        break;
                    }
                }
            }
            if (entry == null) return 0;
            ModelMetadata meta = entry.getMetadata();
            if (meta != null && meta.getMaxSequenceLength() != null && meta.getMaxSequenceLength() > 0) {
                return meta.getMaxSequenceLength();
            }
            // If registry entry lacks max_sequence_length, try probing the registered artifact directly.
            if (entry.getPath() != null && !entry.getPath().isBlank()) {
                Path modelsDir = registryFile.getParent();
                if (modelsDir != null) {
                    Path entryDir = modelsDir.resolve(entry.getPath());
                    Path modelFile = (entry.getModelFile() != null && !entry.getModelFile().isBlank())
                            ? entryDir.resolve(entry.getModelFile())
                            : entryDir;
                    int probed = LocalModelMetadata.readContextLength(modelFile);
                    if (probed > 0) return probed;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Best-effort registry lookup
        }
        return 0;
    }

    /** Chat-template arguments for the configured local model and thinking choice. */
    public static Map<String, Object> templateArguments(String modelId, String thinking) {
        return templateArguments(modelId, thinking, null);
    }

    /**
     * Whether {@code modelId}'s local chat template declares tool-calling support.
     * Models like EXAONE-3.5-Instruct have a plain user/assistant template with no {@code tools}
     * block and cannot emit native tool calls.
     */
    public static boolean supportsToolCalling(String modelId) {
        if (modelId == null || modelId.isBlank()) return true;
        try {
            return LocalModelThinking.supportsToolCalling(modelId, new KompileModelManager());
        } catch (RuntimeException unavailable) {
            return true;
        }
    }

    /**
     * Chat-template arguments for the configured local model and thinking choice, probing an
     * active local serving endpoint before falling back to the staging server when artifacts are
     * not on standard local disk paths.
     */
    public static Map<String, Object> templateArguments(
            String modelId, String thinking, String activeBaseUrl) {
        if (thinking == null || thinking.isBlank()) return Map.of();
        LocalModelMetadata.ThinkingControls controls = inspectModel(modelId, null).thinking();
        if (controls.supported()) {
            return resolveTemplateArguments(controls, thinking);
        }
        // Fallback when the model is served on an active local serving child or staging server:
        List<String> probeUrls = new ArrayList<>(2);
        if (activeBaseUrl != null && !activeBaseUrl.isBlank()) {
            probeUrls.add(activeBaseUrl);
        }
        String stagingUrl = LocalModelManagerService.stagingBaseUrl();
        if (stagingUrl != null && !stagingUrl.isBlank() && !probeUrls.contains(stagingUrl)) {
            probeUrls.add(stagingUrl);
        }
        for (String url : probeUrls) {
            LocalRunnerMetadataProber.KompileStatusMetadata status =
                    LocalRunnerMetadataProber.probeKompileStatus(url).orElse(null);
            if (status != null && status.modelId() != null && status.modelId().equalsIgnoreCase(modelId)
                    && !status.thinkingVariants().isEmpty()) {
                String toggle = status.thinkingToggleArgument();
                String effort = status.thinkingEffortArgument();
                List<String> efforts = status.thinkingVariants().stream()
                        .filter(v -> !LocalModelMetadata.ENABLED.equalsIgnoreCase(v)
                                && !LocalModelMetadata.DISABLED.equalsIgnoreCase(v))
                        .toList();
                return resolveTemplateArguments(
                        new LocalModelMetadata.ThinkingControls(toggle, effort, efforts, status.defaultThinking()),
                        thinking);
            }
        }
        return LocalModelThinking.templateArguments(modelId, thinking);
    }

    private static Map<String, Object> resolveTemplateArguments(
            LocalModelMetadata.ThinkingControls controls, String thinking) {
        Map<String, Object> direct = controls.templateArguments(thinking);
        if (!direct.isEmpty()) {
            return direct;
        }
        String lower = thinking.trim().toLowerCase(Locale.ROOT);
        if ("off".equals(lower) || "none".equals(lower)
                || "disabled".equals(lower) || "false".equals(lower)) {
            for (String allowed : controls.values()) {
                String a = allowed.trim().toLowerCase(Locale.ROOT);
                if ("disabled".equals(a) || "off".equals(a) || "none".equals(a) || "false".equals(a)) {
                    Map<String, Object> mapped = controls.templateArguments(allowed);
                    if (!mapped.isEmpty()) {
                        return mapped;
                    }
                }
            }
        } else if ("on".equals(lower) || "enabled".equals(lower) || "true".equals(lower)) {
            Map<String, Object> mapped = controls.templateArguments(LocalModelMetadata.ENABLED);
            if (!mapped.isEmpty()) {
                return mapped;
            }
        }
        return Map.of();
    }

    /**
     * Download one HuggingFace repository into the local model cache and return
     * the model directory. Cached repositories are returned untouched.
     *
     * @param repository HuggingFace repo id such as {@code Qwen/Qwen2.5-0.5B-Instruct-GGUF}
     * @param revision   branch, tag, or commit; {@code null} uses {@code main}
     * @param token      HuggingFace token for gated repos; {@code null} reads
     *                   {@code HF_TOKEN} / {@code HUGGING_FACE_HUB_TOKEN}
     */
    public static Path downloadFromHuggingFace(
            String repository, String revision, String token, Consumer<String> progress)
            throws IOException {
        return downloadFromHuggingFace(repository, revision, token, progress, null);
    }

    public static Path downloadFromHuggingFace(
            String repository,
            String revision,
            String token,
            Consumer<String> progress,
            Consumer<LocalModelDownloadProgress> structuredProgress)
            throws IOException {
        return downloadFromHuggingFace(repository, revision, token, progress, structuredProgress, null);
    }

    public static Path downloadFromHuggingFace(
            String repository,
            String revision,
            String token,
            Consumer<String> progress,
            Consumer<LocalModelDownloadProgress> structuredProgress,
            String preferredQuant)
            throws IOException {
        String repo = repository == null ? "" : repository.trim();
        String quant = (preferredQuant == null || preferredQuant.isBlank()) ? null : preferredQuant.trim();
        if (!isHuggingFaceRepoId(repo)) {
            throw new IOException("'" + repository + "' is not a HuggingFace repository id "
                    + "(expected owner/model, e.g. Qwen/Qwen2.5-0.5B-Instruct-GGUF)");
        }
        KompileModelManager manager = new KompileModelManager();
        if (quant == null && manager.isPipelineModelCached(repo)) {
            Path cachedDir = manager.getPipelineModelDirectory(repo);
            if (progress != null) progress.accept("Cached: " + repo);
            if (structuredProgress != null) {
                structuredProgress.accept(new LocalModelDownloadProgress(
                        "completed", null, 0L, -1L, 0L, -1L, 0, 0, "Cached: " + repo));
            }
            return cachedDir;
        }
        if (progress != null) {
            progress.accept("Downloading " + repo
                    + (quant != null ? " (" + quant + ")" : "") + " from HuggingFace…");
        }
        String effectiveToken = resolveHuggingFaceToken(token, null);
        Consumer<String> textProgress = message -> {
            if (progress != null) progress.accept(message);
        };
        Path directory;
        if (quant != null) {
            try {
                Consumer<KompileModelManager.DownloadProgress> adapted = adaptDownloadProgress(structuredProgress);
                directory = manager.downloadPipelineModel(
                        repo, revision, effectiveToken, textProgress, adapted, quant);
            } catch (NoSuchMethodError | NoClassDefFoundError legacyRuntime) {
                // Installed local-runtime extension predates the 6-arg preferredQuant overload;
                // fall back cleanly to the pure-Java quant-aware downloader into the same pipelines cache.
                try {
                    Path pipelinesRoot = manager.getPipelineModelDirectory(repo).getParent();
                    directory = HuggingFaceModelSearch.downloadDirectFallback(
                            repo, revision, effectiveToken, pipelinesRoot, structuredProgress, quant);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted downloading " + repo + " (" + quant + ")", ie);
                }
            }
        } else {
            try {
                Consumer<KompileModelManager.DownloadProgress> adapted = adaptDownloadProgress(structuredProgress);
                directory = manager.downloadPipelineModel(
                        repo, revision, effectiveToken, textProgress, adapted);
            } catch (NoSuchMethodError | NoClassDefFoundError legacyRuntime) {
                // Installed local-runtime extension predates the 5-arg structured-progress overload.
                directory = manager.downloadPipelineModel(repo, revision, effectiveToken, textProgress);
            }
        }
        if (progress != null) progress.accept("Downloaded " + repo);
        return directory;
    }

    private static Consumer<KompileModelManager.DownloadProgress> adaptDownloadProgress(
            Consumer<LocalModelDownloadProgress> structuredProgress) {
        if (structuredProgress == null) {
            return null;
        }
        return p -> structuredProgress.accept(new LocalModelDownloadProgress(
                p.phase(), p.fileName(), p.fileBytesDownloaded(), p.fileTotalBytes(),
                p.bytesDownloaded(), p.totalBytes(), p.fileIndex(), p.totalFiles(), p.message()));
    }

    /**
     * Resolve a HuggingFace token from explicit input, caller environment, Kompile's
     * existing {@link CredentialStore} ({@code huggingface}), or process env vars.
     */
    public static String resolveHuggingFaceToken(String explicitToken, Map<String, String> environment) {
        String direct = firstNonBlank(
                explicitToken,
                environment == null ? null : environment.get("HF_TOKEN"),
                environment == null ? null : environment.get("HUGGING_FACE_HUB_TOKEN"));
        if (direct != null) {
            return direct;
        }
        try {
            ManagedCredential stored = CredentialStore.create().read("huggingface");
            if (stored != null) {
                String storedToken = firstNonBlank(stored.getKey(), stored.getAccess());
                if (storedToken != null) {
                    return storedToken;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Fall back cleanly to environment variables if auth store is unreadable.
        }
        return firstNonBlank(System.getenv("HF_TOKEN"), System.getenv("HUGGING_FACE_HUB_TOKEN"));
    }

    /** Whether this string is an {@code owner/model} HuggingFace repository id. */
    public static boolean isHuggingFaceRepoId(String value) {
        if (value == null) return false;
        String trimmed = value.trim();
        return trimmed.matches("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+");
    }

    /** Repo ids already present in the HuggingFace pipeline model cache. */
    static List<String> cachedHuggingFaceModelIds(KompileModelManager manager) {
        try {
            return manager.listCachedPipelineModels();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /**
     * Installed models exactly as {@link KompileLocalServingBootstrap} resolves
     * them — one id per servable model, never per component or precision file.
     * The HuggingFace cache is listed by repo id instead.
     */
    static List<String> installedModelIds(Path huggingFaceCache) {
        try {
            return KompileLocalServingBootstrap.installedModelIds(huggingFaceCache);
        } catch (RuntimeException unavailable) {
            return List.of();
        }
    }

    /** Chat-model ids registered in the current project's model registry. */
    static List<String> projectModelIds() {
        Path projectRoot = currentProjectRoot();
        if (projectRoot == null) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (java.util.Map<String, Object> model : LocalProjectModelBootstrap.inventory(projectRoot)) {
            Object role = model.get("role");
            if (role == null || !"LLM".equalsIgnoreCase(String.valueOf(role))) continue;
            if (!Boolean.TRUE.equals(model.get("artifactReady"))) continue;
            String id = firstNonBlank(
                    string(model.get("registryModelId")),
                    string(model.get("modelId")),
                    string(model.get("id")));
            if (id != null) ids.add(id);
        }
        return List.copyOf(ids);
    }

    /**
     * Resolve a selection through the current project's model registry.
     * Returns the registered runtime artifact, or {@code null} when no
     * project registry or no matching chat model exists.
     */
    static Path resolveProjectModel(String selection) {
        Path projectRoot = currentProjectRoot();
        if (projectRoot == null || selection == null || selection.isBlank()) {
            return null;
        }
        String requested = selection.trim();
        java.util.Map<String, Object> best = null;
        for (java.util.Map<String, Object> model : LocalProjectModelBootstrap.inventory(projectRoot)) {
            Object role = model.get("role");
            if (role == null || !"LLM".equalsIgnoreCase(String.valueOf(role))) continue;
            if (!Boolean.TRUE.equals(model.get("artifactReady"))) continue;
            if (!matchesProjectModel(model, requested)) continue;
            if (best == null || specificity(model) > specificity(best)) {
                best = model;
            }
        }
        if (best == null) {
            return null;
        }
        String artifact = string(best.get("resolvedArtifact"));
        return artifact == null ? null : Path.of(artifact);
    }

    private static boolean matchesProjectModel(java.util.Map<String, Object> model, String requested) {
        for (String key : List.of("id", "modelId", "registryModelId")) {
            String value = string(model.get(key));
            if (value != null && value.equalsIgnoreCase(requested)) {
                return true;
            }
        }
        return false;
    }

    /** Prefer exact registry ids over looser matches (length is a cheap proxy). */
    private static int specificity(java.util.Map<String, Object> model) {
        String id = firstNonBlank(
                string(model.get("registryModelId")),
                string(model.get("modelId")),
                string(model.get("id")));
        return id == null ? 0 : id.length();
    }

    private static Path currentProjectRoot() {
        try {
            return new KompileProjectStore().findProjectRoot(
                    Path.of(System.getProperty("user.dir", "."))).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String string(Object value) {
        String text = value == null ? null : String.valueOf(value);
        return text == null || text.isBlank() ? null : text.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return null;
    }
}
