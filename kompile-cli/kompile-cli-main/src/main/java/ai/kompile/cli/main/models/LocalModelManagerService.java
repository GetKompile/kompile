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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.KompileLocalServingBootstrap;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.KompileLocalModels;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ProviderPromptCacheCapabilities;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.sync.RemoteInstallProbe;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Unified local model lifecycle service: checks runtime/serving/staging readiness,
 * lists locally cached and staged models, searches &amp; downloads from HuggingFace,
 * and starts/stops persistent local {@code ServingSubprocessMain} daemons (or delegates
 * to {@code kompile-model-staging}).
 */
public final class LocalModelManagerService {

    public static final String STAGING_URL_PROP = "kompile.model.staging.url";
    public static final String CACHE_DIR_PROP = "kompile.models.cacheDir";
    public static final String MODE_LOCAL_SERVING = "local-serving";
    public static final String MODE_AUTO_SERVING = "local-serving-auto";
    public static final String START_SOURCE_MANUAL = "manual";
    public static final String START_SOURCE_CHAT = "chat";
    public static final String PERSISTENT_SERVING_PROPERTY = "kompile.local.serving.persistent";
    public static final String AUTO_IDLE_MS_PROPERTY = "kompile.local.serving.autoIdleMs";
    public static final String MAX_AUTO_SERVERS_PROPERTY = "kompile.local.serving.maxAutoServers";
    public static final String MAX_RESIDENT_SERVERS_PROPERTY = "kompile.local.serving.maxResidentServers";
    static final long DEFAULT_AUTO_IDLE_MS = 600_000L;
    private static final int DEFAULT_MAX_RESIDENT_SERVERS = 1;
    private static final String DEFAULT_STAGING_URL = "http://127.0.0.1:8090";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final Object SERVERS_JVM_LOCK = new Object();
    private static final Object STARTS_JVM_LOCK = new Object();
    private static final long ACTIVE_START_STALE_MS = 20 * 60_000L;

    @FunctionalInterface
    interface DetachedServerStarter {
        KompileLocalServingBootstrap.StartupResult start(
                ChatConfig config,
                int timeoutSeconds,
                Map<String, Object> runtimeOptions) throws KompileLocalServingBootstrap.BootstrapException;
    }

    private static final DetachedServerStarter DEFAULT_DETACHED_STARTER =
            KompileLocalServingBootstrap::ensureReady;
    private static volatile DetachedServerStarter detachedStarter = DEFAULT_DETACHED_STARTER;

    private LocalModelManagerService() { }

    public record RunningServer(
            String modelId,
            long pid,
            String host,
            int port,
            String baseUrl,
            String mode,
            String startedAt,
            String logFile,
            String modelPath,
            Boolean prefixCacheEnabled,
            String runtimeSignature) {
        public RunningServer(
                String modelId,
                long pid,
                String host,
                int port,
                String baseUrl,
                String mode,
                String startedAt,
                String logFile,
                String modelPath,
                Boolean prefixCacheEnabled) {
            this(modelId, pid, host, port, baseUrl, mode, startedAt, logFile, modelPath, prefixCacheEnabled, null);
        }

        public RunningServer(
                String modelId,
                long pid,
                String host,
                int port,
                String baseUrl,
                String mode,
                String startedAt,
                String logFile) {
            this(modelId, pid, host, port, baseUrl, mode, startedAt, logFile, "", null, null);
        }
    }

    /**
     * Shared on-disk descriptor for an in-flight local model load (whether triggered inline by
     * ad-hoc chat or explicitly from the Models UI / CLI) so every surface observes the exact same
     * startup progress and never spawns duplicate loads.
     */
    public record ActiveStart(
            String startId,
            String modelId,
            String source,
            long ownerPid,
            String phase,
            String message,
            String detail,
            long startedAtMs,
            long updatedAtMs,
            long elapsedMs,
            long bytesProcessed,
            long totalBytes,
            int fileIndex,
            int totalFiles) { }

    public static Path defaultPipelinesCacheDir() {
        String prop = System.getProperty(CACHE_DIR_PROP);
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop.trim()).toAbsolutePath().normalize();
        }
        return KompileHome.userHomeDirectory()
                .resolve(".cache").resolve("kompile").resolve("models").resolve("pipelines");
    }

    public static String stagingBaseUrl() {
        String prop = System.getProperty(STAGING_URL_PROP);
        if (prop != null && !prop.isBlank()) {
            return stripTrailingSlash(prop.trim());
        }
        String env = System.getenv("KOMPILE_MODEL_STAGING_URL");
        if (env != null && !env.isBlank()) {
            return stripTrailingSlash(env.trim());
        }
        return DEFAULT_STAGING_URL;
    }

    /** Returns local runtime, model-serving launcher, staging health, and active servers. */
    public static ObjectNode status(Path kompileHome, Path installRoot) throws IOException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        Path normInstall = SafePaths.resolveTrustedPrefix(installRoot);
        RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(normInstall);

        boolean localRuntimeJar = Files.isRegularFile(normInstall.resolve("lib/kompile-local-runtime.jar"))
                || Files.isRegularFile(normHome.resolve("lib/kompile-local-runtime.jar"));
        boolean localRuntimeLoaded = InstalledCliExtensions.isLocalRuntimePresent();
        Path servingLauncher = findServingLauncher(normInstall, normHome);
        String stagingUrl = stagingBaseUrl();
        boolean stagingHealthy = probeHttpHealthy(stagingUrl);
        List<RunningServer> activeServers = loadAndPruneServers(normHome);
        List<ActiveStart> inFlightStarts = loadAndPruneActiveStarts(normHome);
        ObjectNode listResp = list(normHome, normInstall);

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("hostPlatform", probe.platform());
        out.put("detectedBackend", probe.detectedBackend());
        out.put("effectiveBackend", probe.effectiveBackend());
        out.put("localRuntimeInstalled", localRuntimeJar || localRuntimeLoaded);
        out.put("localRuntimeLoaded", localRuntimeLoaded);
        out.put("modelServingInstalled", servingLauncher != null);
        if (servingLauncher != null) {
            out.put("servingLauncherPath", servingLauncher.toString());
        }
        out.put("stagingUrl", stagingUrl);
        out.put("stagingHealthy", stagingHealthy);
        out.put("installedCount", listResp.path("count").asInt(0));
        out.put("pipelinesCacheDir", defaultPipelinesCacheDir().toString());
        out.set("runtimeConfig", LocalModelRuntimeConfig.load(normHome).toJson());
        String configuredDiagSig = LocalModelDiagnosticsConfig.load(normHome).signature();
        out.put("configuredDiagnosticsSignature", configuredDiagSig);
        boolean anyDiagDrift = false;
        ArrayNode serversNode = out.putArray("runningServers");
        for (RunningServer srv : activeServers) {
            ObjectNode srvNode = serverToJson(srv);
            String activeDiagSig = extractDiagnosticsSignature(srv.runtimeSignature());
            boolean diagDrift = !configuredDiagSig.equals(activeDiagSig);
            if (diagDrift) {
                anyDiagDrift = true;
            }
            srvNode.put("activeDiagnosticsSignature", activeDiagSig);
            srvNode.put("diagnosticsDrift", diagDrift);
            if (srv.modelPath() != null && srv.modelPath().toLowerCase(Locale.ROOT).endsWith(".sdz")) {
                srvNode.put("sdzCached", true);
                try {
                    Path mp = Path.of(srv.modelPath());
                    srvNode.put("sdzFile", mp.getFileName().toString());
                    long sz = safeFileSize(mp);
                    if (sz > 0) {
                        srvNode.put("sdzBytes", sz);
                    }
                } catch (Exception ignored) {
                }
            }
            attachLiveRuntimeEnvelope(srvNode, srv.baseUrl());
            serversNode.add(srvNode);
        }
        out.put("hasDiagnosticsDrift", anyDiagDrift);
        ArrayNode startsNode = out.putArray("activeStarts");
        for (ActiveStart start : inFlightStarts) {
            boolean alreadyServing = activeServers.stream()
                    .anyMatch(srv -> modelMatches(srv, start.modelId()));
            if (!alreadyServing) {
                startsNode.add(activeStartToJson(start));
            }
        }
        return out;
    }

    /** Lists all locally available models (HF cache, ~/.kompile/models, dist models, staging). */
    public static ObjectNode list(Path kompileHome, Path installRoot) throws IOException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        Path normInstall = SafePaths.resolveTrustedPrefix(installRoot);
        List<RunningServer> activeServers = loadAndPruneServers(normHome);
        List<ActiveStart> inFlightStarts = loadAndPruneActiveStarts(normHome);
        Map<String, RunningServer> serverByModelLower = new LinkedHashMap<>();
        for (RunningServer s : activeServers) {
            serverByModelLower.put(s.modelId().toLowerCase(Locale.ROOT), s);
        }

        Map<String, ObjectNode> byIdLower = new LinkedHashMap<>();

        // 1. HuggingFace pipeline caches (~/.cache/kompile/models/pipelines and ~/.kompile/models/pipelines)
        Set<Path> pipelineRoots = pipelineCacheDirs(normHome);
        for (Path pipelinesDir : pipelineRoots) {
            if (!Files.isDirectory(pipelinesDir)) {
                continue;
            }
            try (Stream<Path> stream = Files.list(pipelinesDir)) {
                stream.filter(Files::isDirectory)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(dir -> {
                            if (!hasModelPayload(dir)) {
                                return;
                            }
                            String id = inferRepoIdFromDirName(dir.getFileName().toString());
                            String key = id.toLowerCase(Locale.ROOT);
                            ObjectNode entry = byIdLower.computeIfAbsent(key, k -> createModelNode(id, "huggingface-cache", dir));
                            entry.put("sizeBytes", computeDirectorySizeBounded(dir));
                            entry.put("removable", true);
                        });
            }
        }

        // 1a. DL4J flat HuggingFace cache (~/.cache/dl4j-llm-models/<org>-<repo>-<sha>-*)
        for (ai.kompile.cli.common.models.Dl4jFlatCacheSupport.FlatBundle bundle :
                ai.kompile.cli.common.models.Dl4jFlatCacheSupport.discoverFlatBundles(
                        ai.kompile.cli.common.models.Dl4jFlatCacheSupport.defaultCacheDir())) {
            String key = bundle.repoId().toLowerCase(Locale.ROOT);
            byIdLower.computeIfAbsent(key, k -> {
                ObjectNode node = createModelNode(bundle.repoId(), "dl4j-cache", bundle.cacheDir());
                node.put("sizeBytes", bundle.totalBytes());
                node.put("removable", false);
                return node;
            });
        }

        // 1b. User local model catalog (~/.kompile/models/<id> with training-artifact.json / catalog.json)
        Set<Path> catalogDirs = new LinkedHashSet<>();
        for (LocalModelCatalog.Entry entry : LocalModelCatalog.list(normHome)) {
            Path entryPath = Path.of(entry.path()).toAbsolutePath().normalize();
            catalogDirs.add(entryPath);
            String key = entry.id().toLowerCase(Locale.ROOT);
            byIdLower.put(key, LocalModelCatalog.toJsonNode(entry));
        }

        // 2. Local model directories (~/.kompile/models and <installRoot>/models), excluding
        //    the HuggingFace pipelines/ subtree and catalog dirs already indexed above.
        for (Path modelsDir : List.of(normHome.resolve("models"), normInstall.resolve("models"))) {
            if (!Files.isDirectory(modelsDir)) {
                continue;
            }
            Path normModelsDir = modelsDir.toAbsolutePath().normalize();
            Path nestedPipelines = normModelsDir.resolve("pipelines");
            try (Stream<Path> stream = Files.walk(normModelsDir, 2)) {
                stream.filter(p -> !p.equals(normModelsDir))
                        .filter(p -> !p.startsWith(nestedPipelines))
                        .filter(p -> catalogDirs.stream().noneMatch(p::startsWith))
                        .filter(p -> isModelArtifactFile(p) || (Files.isDirectory(p) && hasModelPayload(p)))
                        .sorted(Comparator.comparing(Path::toString))
                        .forEach(p -> {
                            String id = stripModelExt(p.getFileName().toString());
                            String key = id.toLowerCase(Locale.ROOT);
                            byIdLower.computeIfAbsent(key, k -> {
                                ObjectNode node = createModelNode(id, "local-dir", p);
                                node.put("sizeBytes", Files.isDirectory(p) ? computeDirectorySizeBounded(p) : safeFileSize(p));
                                node.put("removable", false);
                                return node;
                            });
                        });
            }
        }

        // 2b. Local audio_synthesis (Piper/Kokoro/ZONOS3) models from registry.json and models/audio-synthesis/*
        for (LocalAudioSynthesisService.ResolvedLocalAudioModel audioModel :
                LocalAudioSynthesisService.listLocalAudioModels(normHome, normInstall)) {
            String key = audioModel.modelId().toLowerCase(Locale.ROOT);
            ObjectNode node = byIdLower.computeIfAbsent(key, k -> {
                ObjectNode n = createModelNode(audioModel.modelId(), audioModel.source(), audioModel.modelPath());
                n.put("sizeBytes", Files.isDirectory(audioModel.modelPath())
                        ? computeDirectorySizeBounded(audioModel.modelPath())
                        : safeFileSize(audioModel.modelPath()));
                n.put("removable", false);
                return n;
            });
            node.put("type", "audio_synthesis");
            node.put("audioBackend", audioModel.backend());
            node.put("sampleRateHz", audioModel.sampleRateHz());
            if (audioModel.defaultVoice() != null && !audioModel.defaultVoice().isBlank()) {
                node.put("defaultVoice", audioModel.defaultVoice());
            }
        }

        // 2c. Local audio_transcription (Whisper, Parakeet TDT, Conformer/CTC, Moonshine, ZONOS3-Small) models
        for (AudioCommand.ResolvedLocalTranscriptionModel sttModel :
                AudioCommand.listLocalTranscriptionModels(normHome, normInstall)) {
            String key = sttModel.modelId().toLowerCase(Locale.ROOT);
            ObjectNode node = byIdLower.computeIfAbsent(key, k -> {
                ObjectNode n = createModelNode(sttModel.modelId(), sttModel.source(), sttModel.modelPath());
                n.put("sizeBytes", Files.isDirectory(sttModel.modelPath())
                        ? computeDirectorySizeBounded(sttModel.modelPath())
                        : safeFileSize(sttModel.modelPath()));
                n.put("removable", false);
                n.put("type", "audio_transcription");
                return n;
            });
            if (!node.has("type") || node.path("type").asText("").isBlank()) {
                node.put("type", "audio_transcription");
            }
            node.put("supportsTranscription", true);
            node.put("transcriptionEngine", sttModel.engine());
        }

        // 3. KompileLocalModels.discover() when local runtime is loaded on classpath
        if (InstalledCliExtensions.isLocalRuntimePresent()) {
            try {
                for (LiveModelDiscovery.Model m : KompileLocalModels.discover()) {
                    String id = m.id();
                    if (id == null || id.isBlank()) continue;
                    byIdLower.computeIfAbsent(id.toLowerCase(Locale.ROOT), k -> {
                        ObjectNode node = MAPPER.createObjectNode();
                        node.put("id", id);
                        node.put("source", "kompile-local");
                        node.put("sizeBytes", 0L);
                        node.put("removable", false);
                        return node;
                    });
                }
            } catch (RuntimeException | NoClassDefFoundError ignored) {
                // Keep filesystem discovery resilient even if optional runtime classes fail.
            }
        }

        // 4. Running kompile-model-staging models if healthy
        String stagingUrl = stagingBaseUrl();
        for (String stagedId : fetchStagingModelIds(stagingUrl)) {
            String key = stagedId.toLowerCase(Locale.ROOT);
            ObjectNode node = byIdLower.computeIfAbsent(key, k -> {
                ObjectNode n = MAPPER.createObjectNode();
                n.put("id", stagedId);
                n.put("source", "staging");
                n.put("sizeBytes", 0L);
                n.put("removable", false);
                return n;
            });
            node.put("staged", true);
            node.put("stagingUrl", stagingUrl);
        }

        // Attach active local serving status and reconciled thinking/context metadata
        ai.kompile.cli.main.chat.config.LocalRunnerMetadataProber.KompileStatusMetadata stagingStatus =
                ai.kompile.cli.main.chat.config.LocalRunnerMetadataProber.probeKompileStatus(stagingUrl).orElse(null);
        if (stagingStatus != null && stagingStatus.modelId() != null && !stagingStatus.modelId().isBlank()) {
            String stagedKey = stagingStatus.modelId().toLowerCase(Locale.ROOT);
            ObjectNode stagedNode = byIdLower.computeIfAbsent(stagedKey, k -> {
                ObjectNode n = MAPPER.createObjectNode();
                n.put("id", stagingStatus.modelId());
                n.put("source", "staging");
                n.put("sizeBytes", 0L);
                n.put("removable", false);
                return n;
            });
            stagedNode.put("staged", true);
            stagedNode.put("stagingUrl", stagingUrl);
        }
        // Include any actively running local serving daemon whose model lives outside the default scan dirs.
        for (RunningServer srv : activeServers) {
            if (srv == null || srv.modelId() == null || srv.modelId().isBlank()) continue;
            boolean alreadyListed = byIdLower.values().stream()
                    .anyMatch(existing -> modelMatches(srv, existing.path("id").asText("")));
            if (alreadyListed) {
                continue;
            }
            String key = srv.modelId().toLowerCase(Locale.ROOT);
            byIdLower.computeIfAbsent(key, k -> {
                ObjectNode n = MAPPER.createObjectNode();
                n.put("id", srv.modelId());
                n.put("source", "running-server");
                if (srv.modelPath() != null && !srv.modelPath().isBlank()) {
                    n.put("path", srv.modelPath());
                }
                n.put("sizeBytes", 0L);
                n.put("removable", false);
                return n;
            });
        }
        // Include any in-flight model start whose model isn't yet in default scan dirs.
        for (ActiveStart start : inFlightStarts) {
            if (start == null || start.modelId() == null || start.modelId().isBlank()) continue;
            boolean alreadyListed = byIdLower.values().stream()
                    .anyMatch(existing -> serverMatchesModel(start.modelId(), null, existing.path("id").asText("")));
            if (alreadyListed) {
                continue;
            }
            String key = start.modelId().toLowerCase(Locale.ROOT);
            byIdLower.computeIfAbsent(key, k -> {
                ObjectNode n = MAPPER.createObjectNode();
                n.put("id", start.modelId());
                n.put("source", "starting-server");
                n.put("sizeBytes", 0L);
                n.put("removable", false);
                return n;
            });
        }
        LocalModelRuntimeConfig runtimeConfig = LocalModelRuntimeConfig.load(normHome);
        String configuredDiagSig = LocalModelDiagnosticsConfig.load(normHome).signature();
        for (ObjectNode node : byIdLower.values()) {
            String modelId = node.path("id").asText("");
            String idLower = modelId.toLowerCase(Locale.ROOT);
            RunningServer srv = serverByModelLower.get(idLower);
            if (srv == null) {
                for (RunningServer candidate : activeServers) {
                    if (modelMatches(candidate, modelId)) {
                        srv = candidate;
                        break;
                    }
                }
            }
            if (srv != null) {
                node.put("serving", true);
                node.put("servingUrl", srv.baseUrl());
                node.put("servingPid", srv.pid());
                node.put("servingMode", srv.mode());
                String activeDiagSig = extractDiagnosticsSignature(srv.runtimeSignature());
                node.put("activeDiagnosticsSignature", activeDiagSig);
                node.put("diagnosticsDrift", !configuredDiagSig.equals(activeDiagSig));
                if (srv.logFile() != null && !srv.logFile().isBlank()) {
                    node.put("logFile", srv.logFile());
                    String logId = LocalModelDiagnosticsConfig.scopedLogId(Path.of(srv.logFile()), normHome);
                    if (!logId.isBlank()) {
                        node.put("logId", logId);
                    }
                }
                attachLiveRuntimeEnvelope(node, srv.baseUrl());
            } else {
                node.put("serving", false);
                node.put("diagnosticsDrift", false);
                ActiveStart matchingStart = inFlightStarts.stream()
                        .filter(st -> serverMatchesModel(st.modelId(), null, modelId))
                        .findFirst()
                        .orElse(null);
                if (matchingStart != null) {
                    node.put("starting", true);
                    node.put("startingPhase", matchingStart.phase());
                    node.put("startingMessage", matchingStart.message());
                    node.put("startingSource", matchingStart.source());
                    node.put("startingJobId", "shared-" + matchingStart.startId());
                } else {
                    node.put("starting", false);
                }
            }
            LocalModelRuntimeConfig.RuntimeOverrides overrides = runtimeConfig.resolveForModel(modelId);
            node.set("runtimeOverrides", overrides.toJson());
            attachSdzCacheMetadata(node);
            attachModelMetadata(node, modelId, stagingStatus);
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("count", byIdLower.size());
        out.set("runtimeConfig", runtimeConfig.toJson());
        ArrayNode arr = out.putArray("models");
        byIdLower.values().forEach(arr::add);
        return out;
    }

    /** Searches HuggingFace Hub and annotates which repositories are already cached locally. */
    public static ObjectNode searchHuggingFace(Path kompileHome,
                                               Path installRoot,
                                               String query,
                                               boolean ggufOnly,
                                               int limit) throws IOException, InterruptedException {
        Set<String> cached = new LinkedHashSet<>();
        ObjectNode localList = list(kompileHome, installRoot);
        for (JsonNode m : localList.path("models")) {
            String id = m.path("id").asText("").trim();
            if (!id.isEmpty()) {
                cached.add(id.toLowerCase(Locale.ROOT));
            }
        }
        String token = KompileLocalModels.resolveHuggingFaceToken(null, null);
        return HuggingFaceModelSearch.search(query, ggufOnly, limit, token, cached);
    }

    /**
     * Inspects a HuggingFace repository and returns its downloadable candidates
     * (quantizations, formats, exact byte sizes, shard counts, and asset lists).
     */
    public static ObjectNode inspectHuggingFaceRepo(Path kompileHome,
                                                    Path installRoot,
                                                    String reference,
                                                    String revision) throws IOException, InterruptedException {
        if (reference == null || reference.isBlank()) {
            throw new IllegalArgumentException("HuggingFace repository id is required (e.g. unsloth/Qwen3.8-Flash-Next-GGUF).");
        }
        String effectiveRef = reference.strip();
        if (revision != null && !revision.isBlank() && !effectiveRef.contains("@")) {
            effectiveRef = effectiveRef + "@" + revision.strip();
        }
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        Path normInstall = SafePaths.resolveTrustedPrefix(installRoot);
        ObjectNode out = new HuggingFaceModelLibrary(normHome, normInstall).resolveReference(effectiveRef);
        String repo = out.path("repository").asText("").trim();
        boolean cachedLocally = false;
        if (!repo.isEmpty()) {
            ObjectNode localList = list(normHome, normInstall);
            for (JsonNode m : localList.path("models")) {
                if (repo.equalsIgnoreCase(m.path("id").asText("").trim())) {
                    cachedLocally = true;
                    break;
                }
            }
        }
        out.put("ok", true);
        out.put("cachedLocally", cachedLocally);
        return out;
    }

    /** Downloads a HuggingFace repository into the shared local model cache. */
    public static ObjectNode downloadFromHuggingFace(Path kompileHome,
                                                     String repository,
                                                     String revision,
                                                     String token) throws IOException, InterruptedException {
        return downloadFromHuggingFace(kompileHome, repository, revision, token, null, null);
    }

    /** Downloads a HuggingFace repository with optional structured byte-level progress callbacks. */
    public static ObjectNode downloadFromHuggingFace(Path kompileHome,
                                                     String repository,
                                                     String revision,
                                                     String token,
                                                     Consumer<LocalModelDownloadProgress> progress) throws IOException, InterruptedException {
        return downloadFromHuggingFace(kompileHome, repository, revision, token, progress, null);
    }

    /** Downloads a HuggingFace repository (optionally selecting an explicit quantization/file) with progress callbacks. */
    public static ObjectNode downloadFromHuggingFace(Path kompileHome,
                                                     String repository,
                                                     String revision,
                                                     String token,
                                                     Consumer<LocalModelDownloadProgress> progress,
                                                     String preferredQuant) throws IOException, InterruptedException {
        String repo = repository == null ? "" : repository.trim();
        String quant = (preferredQuant == null || preferredQuant.isBlank()) ? null : preferredQuant.trim();
        if (!KompileLocalModels.isHuggingFaceRepoId(repo)) {
            throw new IOException("Invalid HuggingFace repository id '" + repository
                    + "' (expected owner/model, e.g. Qwen/Qwen2.5-0.5B-Instruct-GGUF).");
        }
        String effectiveToken = KompileLocalModels.resolveHuggingFaceToken(token, null);
        Path directory;
        boolean usedLocalRuntime = false;
        if (InstalledCliExtensions.isLocalRuntimePresent() && System.getProperty(HuggingFaceModelSearch.HF_API_BASE_PROP) == null) {
            directory = KompileLocalModels.downloadFromHuggingFace(repo, revision, effectiveToken, null, progress, quant);
            usedLocalRuntime = true;
        } else {
            directory = HuggingFaceModelSearch.downloadDirectFallback(
                    repo, revision, effectiveToken, defaultPipelinesCacheDir(), progress, quant);
        }
        long size = computeDirectorySizeBounded(directory);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("repository", repo);
        if (quant != null) {
            out.put("quantization", quant);
        }
        out.put("directory", directory.toString());
        out.put("sizeBytes", size);
        out.put("usedLocalRuntime", usedLocalRuntime);
        out.put("message", "Downloaded '" + repo + (quant != null ? "' (" + quant + ")" : "'")
                + " into " + directory + " (" + formatBytes(size) + ").");
        return out;
    }

    /** Starts a persistent local serving subprocess (or delegates to staging when {@code viaStaging=true}). */
    public static ObjectNode startServer(Path kompileHome,
                                         Path installRoot,
                                         String modelId,
                                         String host,
                                         Integer port,
                                         boolean viaStaging,
                                         int timeoutSeconds) throws Exception {
        return startServer(kompileHome, installRoot, modelId, host, port, viaStaging, timeoutSeconds,
                null, null, null);
    }

    /**
     * Starts a persistent local serving subprocess with optional explicit sizing overrides
     * ({@code null} = inherit persisted config / auto-size).
     */
    public static ObjectNode startServer(Path kompileHome,
                                         Path installRoot,
                                         String modelId,
                                         String host,
                                         Integer port,
                                         boolean viaStaging,
                                         int timeoutSeconds,
                                         Integer maxPrefillLength,
                                         Integer maxKvCacheLength,
                                         Integer prefillChunkSize) throws Exception {
        return startServer(kompileHome, installRoot, modelId, host, port, viaStaging, timeoutSeconds,
                maxPrefillLength, maxKvCacheLength, prefillChunkSize, null);
    }

    /**
     * Starts a persistent local serving subprocess with optional explicit sizing overrides
     * ({@code null} = inherit persisted config / auto-size) and optional live startup progress listener.
     */
    public static ObjectNode startServer(Path kompileHome,
                                         Path installRoot,
                                         String modelId,
                                         String host,
                                         Integer port,
                                         boolean viaStaging,
                                         int timeoutSeconds,
                                         Integer maxPrefillLength,
                                         Integer maxKvCacheLength,
                                         Integer prefillChunkSize,
                                         java.util.function.Consumer<KompileLocalServingBootstrap.StartupProgress> progress) throws Exception {
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("modelId is required.");
        }
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        String cleanModel = modelId.trim();
        long startActionMs = System.currentTimeMillis();
        emitStartProgress(progress, "resolving",
                "Preparing to start " + cleanModel + "...",
                cleanModel,
                "Checking running local model servers",
                0L);
        return withServersLock(normHome, () -> {
            List<RunningServer> servers = new ArrayList<>(loadAndPruneServers(normHome));
            for (RunningServer existing : servers) {
                if (modelMatches(existing, cleanModel) && probeServingEndpointHealthy(existing)) {
                    String originNote = MODE_AUTO_SERVING.equals(existing.mode())
                            ? " (loaded by chat)"
                            : "";
                    String readyMsg = "Model '" + existing.modelId() + "' is already serving at "
                            + existing.baseUrl() + originNote;
                    emitStartProgress(progress, "ready",
                            readyMsg,
                            existing.modelId(),
                            existing.baseUrl(),
                            System.currentTimeMillis() - startActionMs);
                    ObjectNode out = MAPPER.createObjectNode();
                    out.put("ok", true);
                    out.put("alreadyRunning", true);
                    out.set("server", serverToJson(existing));
                    out.put("message", readyMsg);
                    return out;
                }
            }

            String startId = newStartId();
            Consumer<KompileLocalServingBootstrap.StartupProgress> trackedProgress =
                    trackActiveStart(normHome, startId, cleanModel, START_SOURCE_MANUAL, startActionMs, progress);
            try {
            if (viaStaging) {
                String stagingUrl = stagingBaseUrl();
                int targetPort = (port != null && port > 0) ? port : 8091;
                emitStartProgress(trackedProgress, "starting_server",
                        "Starting " + cleanModel + " via kompile-model-staging...",
                        cleanModel,
                        "Delegating to staging service at " + stagingUrl + " (port " + targetPort + ")",
                        System.currentTimeMillis() - startActionMs);
                ObjectNode reqBody = MAPPER.createObjectNode()
                        .put("modelId", cleanModel)
                        .put("port", targetPort);
                HttpRequest req = HttpRequest.newBuilder(URI.create(stagingUrl + "/api/staging/serve"))
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(Math.max(30, timeoutSeconds)))
                        .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(reqBody)))
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("Staging service failed to start model (HTTP " + resp.statusCode() + "): " + resp.body());
                }
                String endpoint = "http://127.0.0.1:" + targetPort;
                RunningServer srv = new RunningServer(cleanModel, -1L, "127.0.0.1", targetPort,
                        endpoint, "staging", Instant.now().toString(), "", "", null);
                servers.removeIf(s -> modelMatches(s, cleanModel));
                servers.add(srv);
                saveServers(normHome, servers);
                emitStartProgress(trackedProgress, "ready",
                        "Started " + cleanModel + " via kompile-model-staging",
                        cleanModel,
                        endpoint,
                        System.currentTimeMillis() - startActionMs);
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.set("server", serverToJson(srv));
                out.put("message", "Started model '" + cleanModel + "' via kompile-model-staging at " + endpoint);
                return out;
            }

            // Enforce resident server capacity (default 1) before starting a different model so
            // manual starts never silently pile a second model onto the same GPU and OOM.
            RunningServer srv = launchDetachedAndRecord(
                    normHome,
                    servers,
                    cleanModel,
                    (host == null || host.isBlank()) ? "127.0.0.1" : host.trim(),
                    port,
                    MODE_LOCAL_SERVING,
                    true,
                    configuredManualIdleMs(normHome, cleanModel),
                    maxPrefillLength,
                    maxKvCacheLength,
                    prefillChunkSize,
                    Math.max(30, timeoutSeconds),
                    trackedProgress);

            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.set("server", serverToJson(srv));
            out.put("message", "Started local model server for '" + srv.modelId() + "' at " + srv.baseUrl()
                    + " (PID " + srv.pid() + ").");
            return out;
            } finally {
                removeActiveStart(normHome, startId);
            }
        });
    }

    /**
     * Whether cross-process persistent local serving reuse is enabled.
     *
     * <p>Enabled by default so web chat turns and repeated headless/CLI invocations reuse a
     * warm resident serving subprocess instead of reloading the model from disk on every turn.
     * Disabled when {@code -Dkompile.local.serving.persistent=false} or when unit tests install
     * a custom {@link LocalServingRuntimePool} starter seam.</p>
     */
    public static boolean isPersistentServingEnabled() {
        if (LocalServingRuntimePool.isUsingCustomTestStarter()) {
            return false;
        }
        String prop = System.getProperty(PERSISTENT_SERVING_PROPERTY);
        return prop == null || prop.isBlank() || !"false".equalsIgnoreCase(prop.trim());
    }

    /**
     * Reuses a live persistent serving subprocess for {@code config}'s model, or starts a
     * detached auto-managed one with prefix caching and idle auto-shutdown so subsequent turns
     * across separate CLI/web-harness processes hit the already-loaded model and KV prefix cache.
     */
    public static URI ensureWarmServer(Path kompileHome,
                                       ChatConfig config,
                                       int timeoutSeconds)
            throws KompileLocalServingBootstrap.BootstrapException {
        return ensureWarmServer(kompileHome, config, timeoutSeconds, null);
    }

    public static URI ensureWarmServer(
            Path kompileHome,
            ChatConfig config,
            int timeoutSeconds,
            java.util.function.Consumer<KompileLocalServingBootstrap.StartupProgress> progress)
            throws KompileLocalServingBootstrap.BootstrapException {
        Objects.requireNonNull(config, "config");
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        String requestedModel = normalizeRequestedModelId(config.getModel());
        boolean prefixCacheEnabled = config.promptCacheRetention()
                != ProviderPromptCacheCapabilities.Retention.NONE;
        String desiredSignature = desiredRuntimeSignature(normHome, requestedModel);

        // Lock-free fast path: already running, healthy, and matching current runtime sizing config.
        URI existing = resolveRunningEndpoint(normHome, requestedModel, prefixCacheEnabled);
        if (existing != null) {
            return existing;
        }

        try {
            return withServersLock(normHome, () -> {
                List<RunningServer> servers = new ArrayList<>(loadAndPruneServers(normHome));
                List<RunningServer> staleMismatched = new ArrayList<>();
                for (RunningServer srv : servers) {
                    if (modelMatches(srv, requestedModel)
                            && prefixCacheCompatible(srv, prefixCacheEnabled)
                            && probeServingEndpointHealthy(srv)) {
                        boolean compatible = MODE_LOCAL_SERVING.equals(srv.mode())
                                ? runtimeDiagnosticsAndArtifactCompatible(srv, desiredSignature)
                                : runtimeSignatureCompatible(srv, desiredSignature);
                        if (compatible) {
                            return URI.create(srv.baseUrl());
                        }
                        if (MODE_AUTO_SERVING.equals(srv.mode()) || MODE_LOCAL_SERVING.equals(srv.mode())) {
                            staleMismatched.add(srv);
                        }
                    }
                }
                if (!staleMismatched.isEmpty()) {
                    for (RunningServer victim : staleMismatched) {
                        unloadAndStopServer(victim);
                    }
                    servers.removeAll(staleMismatched);
                    saveServers(normHome, servers);
                }

                String startId = newStartId();
                long startActionMs = System.currentTimeMillis();
                Consumer<KompileLocalServingBootstrap.StartupProgress> trackedProgress =
                        trackActiveStart(normHome, startId, requestedModel, START_SOURCE_CHAT, startActionMs, progress);
                try {
                    RunningServer srv = launchDetachedAndRecord(
                            normHome,
                            servers,
                            requestedModel,
                            "127.0.0.1",
                            null,
                            MODE_AUTO_SERVING,
                            prefixCacheEnabled,
                            configuredAutoIdleMs(normHome, requestedModel),
                            null,
                            null,
                            null,
                            Math.max(30, timeoutSeconds),
                            trackedProgress);
                    return URI.create(srv.baseUrl());
                } finally {
                    removeActiveStart(normHome, startId);
                }
            });
        } catch (KompileLocalServingBootstrap.BootstrapException e) {
            throw e;
        } catch (Exception e) {
            throw new KompileLocalServingBootstrap.BootstrapException(
                    "Could not start persistent local model server for '" + requestedModel + "': "
                            + e.getMessage(), e);
        }
    }

    /** Stops a persistent local model server recorded in {@code servers.json}. */
    public static ObjectNode stopServer(Path kompileHome, String modelId) throws IOException {
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("modelId is required.");
        }
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        String cleanModel = modelId.trim();
        try {
            return withServersLock(normHome, () -> {
                List<RunningServer> servers = new ArrayList<>(loadAndPruneServers(normHome));
                RunningServer target = servers.stream()
                        .filter(s -> modelMatches(s, cleanModel))
                        .findFirst()
                        .orElse(null);
                if (target == null) {
                    ObjectNode out = MAPPER.createObjectNode();
                    out.put("ok", true);
                    out.put("stopped", false);
                    out.put("message", "No running local model server found for '" + cleanModel + "'.");
                    return out;
                }
                LocalServingRuntimePool.evictResidentRuntimes();
                unloadAndStopServer(target);
                servers.removeIf(s -> modelMatches(s, cleanModel));
                saveServers(normHome, servers);
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.put("stopped", true);
                out.put("modelId", target.modelId());
                out.put("pid", target.pid());
                out.put("message", "Stopped local model server for '" + target.modelId() + "' (PID " + target.pid() + ").");
                return out;
            });
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to stop local model server: " + e.getMessage(), e);
        }
    }

    /** Stops every running local model server recorded in {@code servers.json} and evicts in-JVM pooled runtimes. */
    public static ObjectNode stopAllServers(Path kompileHome) throws IOException {
        LocalServingRuntimePool.evictResidentRuntimes();
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        try {
            return withServersLock(normHome, () -> {
                List<RunningServer> servers = new ArrayList<>(loadAndPruneServers(normHome));
                ArrayNode stoppedModels = MAPPER.createArrayNode();
                for (RunningServer srv : servers) {
                    unloadAndStopServer(srv);
                    stoppedModels.add(srv.modelId());
                }
                if (!servers.isEmpty()) {
                    saveServers(normHome, List.of());
                }
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.put("stoppedCount", servers.size());
                out.set("stoppedModels", stoppedModels);
                out.put("message", servers.isEmpty()
                        ? "No running local model servers to unload."
                        : "Unloaded " + servers.size() + " local model server(s).");
                return out;
            });
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to unload local model servers: " + e.getMessage(), e);
        }
    }

    /**
     * Extracts the diagnostics signature segment (e.g. {@code diag=off}) from a stored
     * {@link RunningServer#runtimeSignature()}, stripping any trailing artifact stamp ({@code ,rt=...}).
     */
    public static String extractDiagnosticsSignature(String runtimeSignature) {
        if (runtimeSignature == null || runtimeSignature.isBlank()) {
            return "";
        }
        int semi = runtimeSignature.indexOf(';');
        if (semi < 0 || semi + 1 >= runtimeSignature.length()) {
            return "";
        }
        String rest = runtimeSignature.substring(semi + 1);
        int rtIdx = rest.indexOf(",rt=");
        return (rtIdx >= 0 ? rest.substring(0, rtIdx) : rest).trim();
    }

    /**
     * Restarts one running local model server (when {@code modelId} is provided) or all running
     * local model servers (when {@code modelId} is null/blank) so they pick up the current
     * diagnostics/logging and runtime configuration immediately.
     */
    public static ObjectNode restartServers(Path kompileHome,
                                            Path installRoot,
                                            String modelId,
                                            int timeoutSeconds) throws Exception {
        return restartServers(kompileHome, installRoot, modelId, timeoutSeconds, null);
    }

    /**
     * Restarts one running local model server (or all running servers when {@code modelId} is blank),
     * forwarding live startup progress events to {@code progress} when supplied.
     */
    public static ObjectNode restartServers(Path kompileHome,
                                            Path installRoot,
                                            String modelId,
                                            int timeoutSeconds,
                                            java.util.function.Consumer<KompileLocalServingBootstrap.StartupProgress> progress) throws Exception {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        Path normInstall = SafePaths.resolveTrustedPrefix(installRoot);
        String target = modelId == null ? "" : modelId.trim();
        List<RunningServer> active = loadAndPruneServers(normHome);
        List<RunningServer> toRestart = new ArrayList<>();
        for (RunningServer srv : active) {
            if (target.isEmpty() || modelMatches(srv, target)) {
                toRestart.add(srv);
            }
        }
        LocalServingRuntimePool.evictResidentRuntimes();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        ArrayNode restartedNode = out.putArray("restarted");
        if (toRestart.isEmpty()) {
            out.put("restartedCount", 0);
            out.put("message", target.isEmpty()
                    ? "No running local model servers to restart."
                    : "No running local model server found for '" + target + "'.");
            return out;
        }
        for (RunningServer srv : toRestart) {
            emitStartProgress(progress, "evicting",
                    "Stopping running server for " + srv.modelId() + "...",
                    srv.modelId(),
                    "Applying updated logging and runtime settings",
                    0L);
            stopServer(normHome, srv.modelId());
            boolean viaStaging = "staging".equalsIgnoreCase(srv.mode());
            Integer port = srv.port() > 0 ? srv.port() : null;
            ObjectNode started = startServer(
                    normHome, normInstall, srv.modelId(), srv.host(), port, viaStaging,
                    Math.max(30, timeoutSeconds), null, null, null, progress);
            restartedNode.add(started.path("server"));
        }
        out.put("restartedCount", restartedNode.size());
        out.put("message", restartedNode.size() == 1
                ? "Restarted local model server '" + toRestart.get(0).modelId() + "' with current logging & runtime settings."
                : "Restarted " + restartedNode.size() + " local model server(s) with current logging & runtime settings.");
        return out;
    }

    private static void emitStartProgress(
            java.util.function.Consumer<KompileLocalServingBootstrap.StartupProgress> progress,
            String phase,
            String message,
            String modelId,
            String detail,
            long elapsedMs) {
        if (progress == null) {
            return;
        }
        try {
            progress.accept(new KompileLocalServingBootstrap.StartupProgress(
                    phase, message, modelId, detail, Math.max(0L, elapsedMs)));
        } catch (RuntimeException ignored) {
            // Best-effort progress reporting.
        }
    }

    /** Deletes a cached HuggingFace model directory from the pipeline cache roots. */
    public static ObjectNode removeCachedModel(Path kompileHome, String modelId) throws IOException {
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("modelId is required.");
        }
        String cleanModel = modelId.trim();
        // Stop any running server for this model first
        stopServer(kompileHome, cleanModel);

        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        String singleUnderscore = cleanModel.replace('/', '_');
        String doubleUnderscore = cleanModel.replace("/", "__");
        Path matched = null;
        for (Path pipelinesRoot : pipelineCacheDirs(normHome)) {
            for (String dirName : List.of(singleUnderscore, doubleUnderscore)) {
                Path candidate = pipelinesRoot.resolve(dirName).normalize();
                if (!candidate.startsWith(pipelinesRoot) || candidate.equals(pipelinesRoot)) {
                    throw new IOException("Refusing to remove path outside model cache: " + cleanModel);
                }
                if (Files.isDirectory(candidate)) {
                    matched = candidate;
                    break;
                }
            }
            if (matched != null) {
                break;
            }
        }
        if (matched == null) {
            Optional<LocalModelCatalog.Entry> catalogEntry = LocalModelCatalog.find(normHome, cleanModel);
            if (catalogEntry.isPresent() && LocalModelCatalog.remove(normHome, cleanModel)) {
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.put("removed", cleanModel);
                out.put("source", "local-catalog");
                out.put("directory", catalogEntry.get().path());
                out.put("message", "Removed local catalog model '" + cleanModel + "' (" + catalogEntry.get().path() + ").");
                return out;
            }
            throw new IOException("Cached HuggingFace or local catalog model not found: " + cleanModel);
        }
        deleteTree(matched);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("removed", cleanModel);
        out.put("directory", matched.toString());
        out.put("message", "Removed cached model '" + cleanModel + "' (" + matched + ").");
        return out;
    }

    /** Returns the live endpoint URI if a persistent local server is already serving {@code modelId}. */
    public static URI resolveRunningEndpoint(Path kompileHome, String modelId) {
        return resolveRunningEndpoint(kompileHome, modelId, null);
    }

    /** Returns the live endpoint URI if a persistent local server matches {@code config}'s model and cache policy. */
    public static URI resolveRunningEndpoint(Path kompileHome, ChatConfig config) {
        if (kompileHome == null || config == null) {
            return null;
        }
        boolean prefixCacheEnabled = config.promptCacheRetention()
                != ProviderPromptCacheCapabilities.Retention.NONE;
        return resolveRunningEndpoint(kompileHome, config.getModel(), prefixCacheEnabled);
    }

    static URI resolveRunningEndpoint(Path kompileHome, String modelId, Boolean prefixCacheEnabled) {
        if (kompileHome == null) {
            return null;
        }
        String requested = normalizeRequestedModelId(modelId);
        try {
            Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
            List<RunningServer> servers = loadAndPruneServers(normHome);
            if (requested == null || requested.isBlank()) {
                for (RunningServer srv : servers) {
                    String desiredSignature = desiredRuntimeSignature(normHome, srv.modelId());
                    boolean compatible = MODE_LOCAL_SERVING.equals(srv.mode())
                            ? runtimeDiagnosticsAndArtifactCompatible(srv, desiredSignature)
                            : runtimeSignatureCompatible(srv, desiredSignature);
                    if (prefixCacheCompatible(srv, prefixCacheEnabled)
                            && compatible
                            && probeServingEndpointHealthy(srv)) {
                        return URI.create(srv.baseUrl());
                    }
                }
                return null;
            }
            String desiredSignature = desiredRuntimeSignature(normHome, requested);
            for (RunningServer srv : servers) {
                boolean compatible = MODE_LOCAL_SERVING.equals(srv.mode())
                        ? runtimeDiagnosticsAndArtifactCompatible(srv, desiredSignature)
                        : runtimeSignatureCompatible(srv, desiredSignature);
                if (modelMatches(srv, requested)
                        && prefixCacheCompatible(srv, prefixCacheEnabled)
                        && compatible
                        && probeServingEndpointHealthy(srv)) {
                    return URI.create(srv.baseUrl());
                }
            }
        } catch (IOException ignored) {
            return null;
        }
        return null;
    }

    /**
     * Stops all auto-managed ({@link #MODE_AUTO_SERVING}) local serving subprocesses and evicts
     * in-JVM pooled runtimes when the owning chat session or chat server shuts down.
     *
     * <p>Servers explicitly started by the user via {@code kompile local-models start}
     * ({@link #MODE_LOCAL_SERVING}) are left untouched.</p>
     */
    public static int stopAutoServers(Path kompileHome) {
        LocalServingRuntimePool.evictResidentRuntimes();
        if (kompileHome == null) {
            return 0;
        }
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        try {
            return withServersLock(normHome, () -> {
                List<RunningServer> servers = new ArrayList<>(loadAndPruneServers(normHome));
                List<RunningServer> stopped = new ArrayList<>();
                for (RunningServer srv : servers) {
                    if (MODE_AUTO_SERVING.equals(srv.mode())) {
                        unloadAndStopServer(srv);
                        stopped.add(srv);
                    }
                }
                if (!stopped.isEmpty()) {
                    servers.removeAll(stopped);
                    saveServers(normHome, servers);
                }
                return stopped.size();
            });
        } catch (Exception ignored) {
            return 0;
        }
    }

    /**
     * Recycle any running local serving subprocess affected by a runtime sizing config update
     * (either matching {@code modelId} or all running servers when {@code modelId} is null/blank)
     * and evict resident in-JVM pooled runtimes so the next turn starts cleanly with the new envelope.
     */
    public static int recycleServersForConfigChange(Path kompileHome, String modelId) {
        LocalServingRuntimePool.evictResidentRuntimes();
        if (kompileHome == null) {
            return 0;
        }
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        String target = modelId == null ? "" : modelId.trim();
        try {
            return withServersLock(normHome, () -> {
                List<RunningServer> servers = new ArrayList<>(loadAndPruneServers(normHome));
                List<RunningServer> stopped = new ArrayList<>();
                for (RunningServer srv : servers) {
                    if (target.isEmpty() || modelMatches(srv, target)) {
                        unloadAndStopServer(srv);
                        stopped.add(srv);
                    }
                }
                if (!stopped.isEmpty()) {
                    servers.removeAll(stopped);
                    saveServers(normHome, servers);
                }
                return stopped.size();
            });
        } catch (Exception ignored) {
            return 0;
        }
    }

    public static String formatStatusText(ObjectNode status) {
        StringBuilder sb = new StringBuilder();
        sb.append("Local Models Status:\n");
        sb.append("  Host:           ").append(status.path("hostPlatform").asText("unknown"))
                .append(" / ").append(status.path("effectiveBackend").asText("cpu")).append("\n");
        sb.append("  Local runtime:  ").append(status.path("localRuntimeInstalled").asBoolean() ? "installed" : "not installed").append("\n");
        sb.append("  Model serving:  ").append(status.path("modelServingInstalled").asBoolean()
                ? "ready (" + status.path("servingLauncherPath").asText("") + ")" : "missing (install local-runtime overlay or pull `runtime` from peer)").append("\n");
        sb.append("  Model staging:  ").append(status.path("stagingHealthy").asBoolean()
                ? "healthy (" + status.path("stagingUrl").asText("") + ")" : "not running (" + status.path("stagingUrl").asText("") + ")").append("\n");
        sb.append("  Cached models:  ").append(status.path("installedCount").asInt(0)).append("\n");
        JsonNode servers = status.path("runningServers");
        if (servers.isArray() && !servers.isEmpty()) {
            sb.append("  Active servers:\n");
            for (JsonNode s : servers) {
                sb.append("    - ").append(s.path("modelId").asText())
                        .append(" @ ").append(s.path("baseUrl").asText())
                        .append(" (").append(s.path("mode").asText())
                        .append(s.path("pid").asLong(-1) > 0 ? ", pid=" + s.path("pid").asLong() : "");
                int prefill = s.path("maxPrefillLength").asInt(0);
                int kv = s.path("maxKvCacheLength").asInt(0);
                int chunk = s.path("prefillChunkSize").asInt(0);
                int declared = s.path("declaredContextLength").asInt(0);
                String sizingMode = s.path("sizingMode").asText("");
                if (prefill > 0 || kv > 0) {
                    sb.append(", prefill=").append(prefill > 0 ? prefill : "auto");
                    if (kv > 0) sb.append(", kv=").append(kv);
                    if (chunk > 0) sb.append(", chunk=").append(chunk);
                    if (declared > 0) sb.append(", declared=").append(declared);
                    if (!sizingMode.isBlank()) sb.append(", sizing=").append(sizingMode);
                }
                String decodeMode = s.path("activeDecodeMode").asText("");
                if (!decodeMode.isBlank()) {
                    sb.append(", decode=").append(decodeMode);
                    int specK = s.path("maxSpeculativeTokens").asInt(0);
                    if (specK > 0 && decodeMode.startsWith("SPECULATIVE")) {
                        sb.append("(K=").append(specK);
                        if (s.path("speculativeProposedTokens").asLong(0L) > 0L) {
                            sb.append(String.format(Locale.ROOT, ", %.0f%% acc",
                                    s.path("speculativeAcceptanceRate").asDouble(0.0) * 100.0));
                        }
                        sb.append(")");
                    }
                }
                sb.append(")\n");
            }
        }
        return sb.toString();
    }

    public static String formatListText(ObjectNode list) {
        StringBuilder sb = new StringBuilder();
        JsonNode models = list.path("models");
        sb.append("Local Models (").append(list.path("count").asInt(0)).append("):\n");
        if (!models.isArray() || models.isEmpty()) {
            sb.append("  (No local models cached yet. Run `kompile local-models search qwen` or `kompile local-models download <owner/model>`.)\n");
            return sb.toString();
        }
        for (JsonNode m : models) {
            sb.append(m.path("serving").asBoolean() ? "  [RUN] " : "  [ - ] ")
                    .append(m.path("id").asText())
                    .append("  (").append(m.path("source").asText("local"));
            long sz = m.path("sizeBytes").asLong(0L);
            if (sz > 0) sb.append(", ").append(formatBytes(sz));
            if (m.path("serving").asBoolean()) sb.append(", ").append(m.path("servingUrl").asText());
            sb.append(")\n");
        }
        return sb.toString();
    }

    public static String formatSearchText(ObjectNode search) {
        StringBuilder sb = new StringBuilder();
        sb.append("HuggingFace Models");
        String q = search.path("query").asText("");
        if (!q.isBlank()) sb.append(" for '").append(q).append("'");
        sb.append(" (").append(search.path("count").asInt(0)).append("):\n");
        for (JsonNode m : search.path("models")) {
            sb.append(m.path("cachedLocally").asBoolean() ? "  [cached] " : "  [  hf  ] ")
                    .append(m.path("id").asText())
                    .append("  (downloads=").append(m.path("downloads").asLong(0L))
                    .append(", likes=").append(m.path("likes").asLong(0L))
                    .append(m.path("ggufReady").asBoolean() ? ", gguf" : "")
                    .append(m.path("gated").asBoolean() ? ", gated" : "")
                    .append(")\n");
        }
        return sb.toString();
    }

    public static String formatInspectText(ObjectNode inspect) {
        StringBuilder sb = new StringBuilder();
        String repo = inspect.path("repository").asText(inspect.path("reference").asText(""));
        String rev = inspect.path("revision").asText("main");
        sb.append("Repository: ").append(repo).append(" (rev=").append(rev);
        if (inspect.path("cachedLocally").asBoolean(false)) {
            sb.append(", cached");
        }
        if (inspect.path("gated").asBoolean(false)) {
            sb.append(", gated");
        }
        sb.append(")\n");
        String companionGguf = inspect.path("companionGgufRepo").asText("");
        if (!companionGguf.isBlank()) {
            sb.append("GGUF quants available at: ").append(companionGguf)
                    .append("  (run: kompile local-models inspect ").append(companionGguf).append(")\n");
        }
        JsonNode candidates = inspect.path("candidates");
        sb.append("Candidates (").append(candidates.isArray() ? candidates.size() : 0).append("):\n");
        if (!candidates.isArray() || candidates.isEmpty()) {
            sb.append("  (No downloadable weight files found.)\n");
            return sb.toString();
        }
        boolean multiCandidate = candidates.size() > 1;
        for (JsonNode c : candidates) {
            String quant = c.path("quantization").asText("unknown");
            String format = c.path("format").asText("");
            long size = c.path("size").asLong(0L);
            int shardCount = c.path("shardCount").asInt(1);
            boolean recommended = multiCandidate && c.path("recommended").asBoolean(false);
            String displayPath = c.path("displayPath").asText(c.path("path").asText(""));
            sb.append(recommended ? "  [*] " : "  [ ] ")
                    .append(String.format("%-14s", quant))
                    .append("  ").append(String.format("%-11s", format))
                    .append("  ").append(size > 0L ? String.format("%10s", formatBytes(size)) : "   unknown")
                    .append(shardCount > 1 ? "  (" + shardCount + " shards)" : "")
                    .append("  ").append(displayPath)
                    .append("\n");
            JsonNode shardsNode = c.path("shards");
            if (shardsNode.isArray() && shardsNode.size() > 1) {
                for (JsonNode s : shardsNode) {
                    int idx = s.path("index").asInt(0);
                    int tot = s.path("total").asInt(shardsNode.size());
                    long sSize = s.path("size").asLong(0L);
                    sb.append(String.format("        #%d/%d  %10s  %s%n",
                            idx, tot, sSize > 0L ? formatBytes(sSize) : "unknown", s.path("path").asText("")));
                }
                sb.append("        Total: ").append(shardCount).append(" shards, ")
                        .append(size > 0L ? formatBytes(size) : "unknown").append("\n");
            }
        }
        if (multiCandidate) {
            sb.append("\nDownload a specific quant with:\n  kompile local-models download ")
                    .append(repo).append(" --quant <QUANT>\n");
        } else {
            sb.append("\nDownload with:\n  kompile local-models download ").append(repo).append("\n");
        }
        return sb.toString();
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    /**
     * Returns live local model servers recorded in {@code servers.json} whose OS process is
     * currently alive. Fast local check with no network probes, suitable for UI model pickers.
     */
    public static List<RunningServer> activeRunningServers(Path kompileHome) {
        try {
            return List.copyOf(loadAndPruneServers(SafePaths.resolveTrustedPrefix(kompileHome)));
        } catch (Exception ignored) {
            return List.of();
        }
    }

    /**
     * Returns live in-flight local model loads recorded in {@code starts.json} (both inline
     * ad-hoc chat starts and manual Models UI / CLI starts) whose owning process is still alive.
     */
    public static List<ActiveStart> activeStarts(Path kompileHome) {
        try {
            return List.copyOf(loadAndPruneActiveStarts(SafePaths.resolveTrustedPrefix(kompileHome)));
        } catch (Exception ignored) {
            return List.of();
        }
    }

    static List<RunningServer> loadAndPruneServers(Path kompileHome) throws IOException {
        Path file = serversFile(kompileHome);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(file.toFile());
        } catch (IOException ignored) {
            return List.of();
        }
        List<RunningServer> alive = new ArrayList<>();
        boolean pruned = false;
        for (JsonNode n : root.path("servers")) {
            String modelId = n.path("modelId").asText("");
            long pid = n.path("pid").asLong(-1L);
            String host = n.path("host").asText("127.0.0.1");
            int port = n.path("port").asInt(0);
            String baseUrl = n.path("baseUrl").asText("");
            String mode = n.path("mode").asText(MODE_LOCAL_SERVING);
            String startedAt = n.path("startedAt").asText("");
            String logFile = n.path("logFile").asText("");
            String modelPath = n.path("modelPath").asText("");
            Boolean prefixCacheEnabled = n.hasNonNull("prefixCacheEnabled") && n.get("prefixCacheEnabled").isBoolean()
                    ? n.get("prefixCacheEnabled").asBoolean()
                    : null;
            String runtimeSignature = n.hasNonNull("runtimeSignature") ? n.get("runtimeSignature").asText("") : null;
            if (runtimeSignature != null && runtimeSignature.isBlank()) {
                runtimeSignature = null;
            }
            if (modelId.isBlank() || baseUrl.isBlank()) {
                pruned = true;
                continue;
            }
            boolean isAlive = pid > 0
                    ? ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)
                    : probeHttpHealthy(baseUrl);
            if (isAlive) {
                alive.add(new RunningServer(modelId, pid, host, port, baseUrl, mode, startedAt, logFile,
                        modelPath, prefixCacheEnabled, runtimeSignature));
            } else {
                pruned = true;
            }
        }
        if (pruned) {
            saveServers(kompileHome, alive);
        }
        return alive;
    }

    static void saveServers(Path kompileHome, List<RunningServer> servers) throws IOException {
        Path file = serversFile(kompileHome);
        Files.createDirectories(file.getParent());
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", 1);
        ArrayNode arr = root.putArray("servers");
        for (RunningServer s : servers) {
            arr.add(serverToJson(s));
        }
        Path tmp = Files.createTempFile(file.getParent(), ".servers-", ".tmp");
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), root);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Path serversFile(Path kompileHome) {
        return kompileHome.resolve("local-models").resolve("servers.json");
    }

    private static Path serversLockFile(Path kompileHome) {
        return kompileHome.resolve("local-models").resolve(".servers.lock");
    }

    private static Path startsFile(Path kompileHome) {
        return kompileHome.resolve("local-models").resolve("starts.json");
    }

    private static String newStartId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static RunningServer launchDetachedAndRecord(
            Path normHome,
            List<RunningServer> servers,
            String requestedModel,
            String host,
            Integer port,
            String mode,
            boolean prefixCacheEnabled,
            long idleMs,
            Integer maxPrefillLength,
            Integer maxKvCacheLength,
            Integer prefillChunkSize,
            int timeoutSeconds,
            Consumer<KompileLocalServingBootstrap.StartupProgress> progress) throws Exception {
        evictExcessResidentServers(normHome, servers, requestedModel, progress);

        Map<String, Object> opts = new LinkedHashMap<>();
        opts.put("host", host);
        opts.put("detached", Boolean.TRUE);
        opts.put("prefixCacheEnabled", prefixCacheEnabled);
        if (maxPrefillLength != null) {
            opts.put("maxPrefillLength", maxPrefillLength);
        }
        if (maxKvCacheLength != null) {
            opts.put("maxKvCacheLength", maxKvCacheLength);
        }
        if (prefillChunkSize != null) {
            opts.put("prefillChunkSize", prefillChunkSize);
        }
        LocalServingRuntimePool.applyStandardFixedBufferOptions(opts, requestedModel, normHome);
        if (prefixCacheEnabled
                && !Boolean.TRUE.equals(opts.get("autoSizeRuntimeEnvelope"))
                && !opts.containsKey("prefixCacheMaxBytes")) {
            opts.put("prefixCacheMaxBytes", LocalServingRuntimePool.STANDARD_CHAT_PREFIX_CACHE_MAX_BYTES);
        }
        if (idleMs > 0) {
            opts.put("idleShutdownMs", idleMs);
        }
        if (port != null && port > 0) {
            opts.put("port", port);
        }
        if (progress != null) {
            opts.put(KompileLocalServingBootstrap.PROGRESS_LISTENER_OPTION, progress);
        }

        String runtimeSig = signatureFromOptions(opts, normHome, requestedModel);
        ChatConfig launchConfig = new ChatConfig("kompile-local", null, requestedModel, null);
        KompileLocalServingBootstrap.StartupResult started =
                detachedStarter.start(launchConfig, Math.max(30, timeoutSeconds), opts);
        URI uri = started.baseUrl();
        RunningServer srv = new RunningServer(
                started.modelId(),
                started.process() != null ? started.process().pid() : -1L,
                uri.getHost(),
                uri.getPort(),
                uri.toString(),
                mode,
                Instant.now().toString(),
                started.logFile() != null ? started.logFile().toString() : "",
                started.modelPath() != null ? started.modelPath().toString() : "",
                prefixCacheEnabled,
                runtimeSig);
        servers.removeIf(s -> modelMatches(s, requestedModel) || modelMatches(s, started.modelId()));
        servers.add(srv);
        saveServers(normHome, servers);
        return srv;
    }

    private static Consumer<KompileLocalServingBootstrap.StartupProgress> trackActiveStart(
            Path normHome,
            String startId,
            String requestedModel,
            String source,
            long startedAtMs,
            Consumer<KompileLocalServingBootstrap.StartupProgress> delegate) {
        long ownerPid = ProcessHandle.current().pid();
        AtomicLong lastWriteMs = new AtomicLong(0L);
        java.util.concurrent.atomic.AtomicReference<String> lastPhase =
                new java.util.concurrent.atomic.AtomicReference<>("");
        upsertActiveStart(normHome, new ActiveStart(
                startId,
                requestedModel,
                source,
                ownerPid,
                "resolving",
                "Starting " + requestedModel + "...",
                START_SOURCE_CHAT.equals(source) ? "Requested inline by chat" : "Starting local model server",
                startedAtMs,
                startedAtMs,
                0L,
                -1L,
                -1L,
                0,
                0));
        return progress -> {
            if (progress != null) {
                long now = System.currentTimeMillis();
                String phase = (progress.phase() == null || progress.phase().isBlank())
                        ? "starting_server" : progress.phase().trim();
                boolean phaseChanged = !phase.equalsIgnoreCase(lastPhase.get());
                if (phaseChanged || (now - lastWriteMs.get()) >= 250L) {
                    lastPhase.set(phase);
                    lastWriteMs.set(now);
                    String effectiveModel = (progress.modelId() != null && !progress.modelId().isBlank())
                            ? progress.modelId().trim() : requestedModel;
                    upsertActiveStart(normHome, new ActiveStart(
                            startId,
                            effectiveModel,
                            source,
                            ownerPid,
                            phase,
                            progress.message() != null ? progress.message() : "",
                            progress.detail() != null ? progress.detail() : "",
                            startedAtMs,
                            now,
                            Math.max(0L, progress.elapsedMs()),
                            progress.bytesDownloaded(),
                            progress.totalBytes(),
                            progress.fileIndex(),
                            progress.totalFiles()));
                }
            }
            if (delegate != null) {
                try {
                    delegate.accept(progress);
                } catch (RuntimeException ignored) {
                    // Best-effort progress forwarding.
                }
            }
        };
    }

    static List<ActiveStart> loadAndPruneActiveStarts(Path kompileHome) throws IOException {
        Path file = startsFile(kompileHome);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(file.toFile());
        } catch (IOException ignored) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        List<ActiveStart> alive = new ArrayList<>();
        boolean pruned = false;
        for (JsonNode n : root.path("starts")) {
            String startId = n.path("startId").asText("");
            String modelId = n.path("modelId").asText("");
            String source = n.path("source").asText(START_SOURCE_MANUAL);
            long ownerPid = n.path("ownerPid").asLong(-1L);
            String phase = n.path("phase").asText("starting_server");
            String message = n.path("message").asText("");
            String detail = n.path("detail").asText("");
            long startedAtMs = n.path("startedAtMs").asLong(now);
            long updatedAtMs = n.path("updatedAtMs").asLong(startedAtMs);
            long elapsedMs = n.path("elapsedMs").asLong(Math.max(0L, now - startedAtMs));
            long bytesProcessed = n.path("bytesProcessed").asLong(-1L);
            long totalBytes = n.path("totalBytes").asLong(-1L);
            int fileIndex = n.path("fileIndex").asInt(0);
            int totalFiles = n.path("totalFiles").asInt(0);
            if (startId.isBlank() || modelId.isBlank()) {
                pruned = true;
                continue;
            }
            boolean ownerAlive = ownerPid > 0
                    ? ProcessHandle.of(ownerPid).map(ProcessHandle::isAlive).orElse(false)
                    : (now - updatedAtMs) < ACTIVE_START_STALE_MS;
            if (ownerAlive && (now - updatedAtMs) < ACTIVE_START_STALE_MS) {
                alive.add(new ActiveStart(startId, modelId, source, ownerPid, phase, message, detail,
                        startedAtMs, updatedAtMs, elapsedMs, bytesProcessed, totalBytes, fileIndex, totalFiles));
            } else {
                pruned = true;
            }
        }
        if (pruned) {
            saveActiveStarts(kompileHome, alive);
        }
        return alive;
    }

    static void upsertActiveStart(Path kompileHome, ActiveStart start) {
        if (kompileHome == null || start == null || start.startId() == null || start.startId().isBlank()) {
            return;
        }
        synchronized (STARTS_JVM_LOCK) {
            try {
                List<ActiveStart> starts = new ArrayList<>(loadAndPruneActiveStarts(kompileHome));
                starts.removeIf(s -> start.startId().equals(s.startId()));
                starts.add(start);
                saveActiveStarts(kompileHome, starts);
            } catch (IOException ignored) {
                // Best-effort shared start visibility.
            }
        }
    }

    static void removeActiveStart(Path kompileHome, String startId) {
        if (kompileHome == null || startId == null || startId.isBlank()) {
            return;
        }
        synchronized (STARTS_JVM_LOCK) {
            try {
                List<ActiveStart> starts = new ArrayList<>(loadAndPruneActiveStarts(kompileHome));
                if (starts.removeIf(s -> startId.equals(s.startId()))) {
                    saveActiveStarts(kompileHome, starts);
                }
            } catch (IOException ignored) {
                // Best-effort cleanup.
            }
        }
    }

    private static void saveActiveStarts(Path kompileHome, List<ActiveStart> starts) throws IOException {
        Path file = startsFile(kompileHome);
        Files.createDirectories(file.getParent());
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", 1);
        ArrayNode arr = root.putArray("starts");
        for (ActiveStart s : starts) {
            ObjectNode n = arr.addObject();
            n.put("startId", s.startId());
            n.put("modelId", s.modelId());
            n.put("source", s.source());
            n.put("ownerPid", s.ownerPid());
            n.put("phase", s.phase());
            n.put("message", s.message() != null ? s.message() : "");
            n.put("detail", s.detail() != null ? s.detail() : "");
            n.put("startedAtMs", s.startedAtMs());
            n.put("updatedAtMs", s.updatedAtMs());
            n.put("elapsedMs", s.elapsedMs());
            if (s.bytesProcessed() >= 0L) n.put("bytesProcessed", s.bytesProcessed());
            if (s.totalBytes() > 0L) n.put("totalBytes", s.totalBytes());
            if (s.fileIndex() > 0) n.put("fileIndex", s.fileIndex());
            if (s.totalFiles() > 0) n.put("totalFiles", s.totalFiles());
        }
        Path tmp = Files.createTempFile(file.getParent(), ".starts-", ".tmp");
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), root);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static ObjectNode activeStartToJson(ActiveStart s) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("ok", true);
        n.put("startId", s.startId());
        n.put("jobId", "shared-" + s.startId());
        n.put("modelId", s.modelId());
        n.put("action", "start");
        n.put("source", s.source());
        n.put("ownerPid", s.ownerPid());
        n.put("status", s.phase());
        n.put("phase", s.phase());
        n.put("active", true);
        n.put("message", s.message() != null ? s.message() : "");
        if (s.detail() != null && !s.detail().isBlank()) {
            n.put("detail", s.detail());
        }
        n.put("elapsedMs", Math.max(0L, System.currentTimeMillis() - s.startedAtMs()));
        if (s.elapsedMs() > 0L) {
            n.put("phaseElapsedMs", s.elapsedMs());
        }
        if (s.bytesProcessed() >= 0L) {
            n.put("bytesProcessed", s.bytesProcessed());
        }
        if (s.totalBytes() > 0L) {
            n.put("totalBytes", s.totalBytes());
        }
        if (s.fileIndex() > 0) {
            n.put("fileIndex", s.fileIndex());
        }
        if (s.totalFiles() > 0) {
            n.put("totalFiles", s.totalFiles());
        }
        n.put("startedAt", Instant.ofEpochMilli(s.startedAtMs()).toString());
        n.put("updatedAt", Instant.ofEpochMilli(s.updatedAtMs()).toString());
        return n;
    }

    @FunctionalInterface
    private interface LockedAction<T> {
        T run() throws Exception;
    }

    private static <T> T withServersLock(Path kompileHome, LockedAction<T> action) throws Exception {
        Path lockPath = serversLockFile(kompileHome);
        Files.createDirectories(lockPath.getParent());
        synchronized (SERVERS_JVM_LOCK) {
            try (FileChannel channel = FileChannel.open(lockPath,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                return action.run();
            }
        }
    }

    private static ObjectNode serverToJson(RunningServer s) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("modelId", s.modelId());
        n.put("pid", s.pid());
        n.put("host", s.host());
        n.put("port", s.port());
        n.put("baseUrl", s.baseUrl());
        n.put("mode", s.mode());
        n.put("startedAt", s.startedAt());
        if (s.logFile() != null && !s.logFile().isBlank()) {
            n.put("logFile", s.logFile());
        }
        if (s.modelPath() != null && !s.modelPath().isBlank()) {
            n.put("modelPath", s.modelPath());
        }
        if (s.prefixCacheEnabled() != null) {
            n.put("prefixCacheEnabled", s.prefixCacheEnabled());
        }
        if (s.runtimeSignature() != null && !s.runtimeSignature().isBlank()) {
            n.put("runtimeSignature", s.runtimeSignature());
        }
        return n;
    }

    private static void attachLiveRuntimeEnvelope(ObjectNode target, String baseUrl) {
        if (target == null || baseUrl == null || baseUrl.isBlank()) {
            return;
        }
        ai.kompile.cli.main.chat.config.LocalRunnerMetadataProber.probeKompileStatus(baseUrl)
                .ifPresent(live -> {
                    if (live.declaredContextLength() > 0) {
                        target.put("declaredContextLength", live.declaredContextLength());
                    }
                    if (live.maxContextLength() > 0) {
                        target.put("maxContextLength", live.maxContextLength());
                    }
                    if (live.maxPrefillLength() > 0) {
                        target.put("maxPrefillLength", live.maxPrefillLength());
                    }
                    if (live.maxKvCacheLength() > 0) {
                        target.put("maxKvCacheLength", live.maxKvCacheLength());
                    }
                    if (live.prefillChunkSize() > 0) {
                        target.put("prefillChunkSize", live.prefillChunkSize());
                    }
                    if (!live.sizingMode().isBlank()) {
                        target.put("sizingMode", live.sizingMode());
                    }
                    if (!live.runtimeSizingSummary().isBlank()) {
                        target.put("runtimeSizingSummary", live.runtimeSizingSummary());
                    }
                    if (live.estimatedMemoryBytes() > 0) {
                        target.put("estimatedMemoryBytes", live.estimatedMemoryBytes());
                    }
                    if (live.availableMemoryBytes() > 0) {
                        target.put("availableMemoryBytes", live.availableMemoryBytes());
                    }
                    target.put("continuousBatching", live.continuousBatching());
                    target.put("maxStreams", live.maxStreams());
                    target.put("activeStreams", live.activeStreams());
                    target.put("queuedStreams", live.queuedStreams());
                    target.put("inFlightRequests", live.inFlightRequests());
                    if (live.idleShutdownMs() >= 0) {
                        target.put("idleShutdownMs", live.idleShutdownMs());
                        if (live.idleShutdownMs() > 0 && live.idleRemainingMs() >= 0) {
                            target.put("idleRemainingMs", live.idleRemainingMs());
                        }
                    }
                    if (!live.activeDecodeMode().isBlank()) {
                        target.put("activeDecodeMode", live.activeDecodeMode());
                    }
                    if (!live.activeSpeculativeDrafter().isBlank()) {
                        target.put("activeSpeculativeDrafter", live.activeSpeculativeDrafter());
                    }
                    if (!live.configuredSpeculativeDrafter().isBlank()) {
                        target.put("configuredSpeculativeDrafter", live.configuredSpeculativeDrafter());
                    }
                    if (!live.configuredDecodeStrategy().isBlank()) {
                        target.put("configuredDecodeStrategy", live.configuredDecodeStrategy());
                    }
                    if (live.maxSpeculativeTokens() > 0) {
                        target.put("maxSpeculativeTokens", live.maxSpeculativeTokens());
                    }
                    if (live.bundledMtpDetected() != null) {
                        target.put("bundledMtpDetected", live.bundledMtpDetected());
                    }
                    if (live.bundledMtpActive() != null) {
                        target.put("bundledMtpActive", live.bundledMtpActive());
                    }
                    if (!live.bundledMtpDisabledReason().isBlank()) {
                        target.put("bundledMtpDisabledReason", live.bundledMtpDisabledReason());
                    }
                    if (live.speculativeSupported() != null) {
                        target.put("speculativeSupported", live.speculativeSupported());
                    }
                    if (!live.speculativeDisabledReason().isBlank()) {
                        target.put("speculativeDisabledReason", live.speculativeDisabledReason());
                    }
                    if (live.draftModelLoaded() != null) {
                        target.put("draftModelLoaded", live.draftModelLoaded());
                    }
                    if (!live.draftModelPath().isBlank()) {
                        target.put("draftModelPath", live.draftModelPath());
                    }
                    if (!live.mtpHeadSource().isBlank()) {
                        target.put("mtpHeadSource", live.mtpHeadSource());
                    }
                    if (!live.mtpHeadFormat().isBlank()) {
                        target.put("mtpHeadFormat", live.mtpHeadFormat());
                    }
                    if (!live.mtpHeadPath().isBlank()) {
                        target.put("mtpHeadPath", live.mtpHeadPath());
                    }
                    if (live.speculativeSteps() > 0L || live.speculativeProposedTokens() > 0L) {
                        target.put("speculativeProposedTokens", live.speculativeProposedTokens());
                        target.put("speculativeAcceptedTokens", live.speculativeAcceptedTokens());
                        target.put("speculativeSteps", live.speculativeSteps());
                        target.put("speculativeAcceptanceRate", live.speculativeAcceptanceRate());
                        target.put("meanTokensPerStep", live.meanTokensPerStep());
                    }
                });
    }

    private static String desiredRuntimeSignature(Path kompileHome, String modelId) {
        String sizing = LocalServingRuntimePool.runtimeSizingSignature(kompileHome, modelId);
        return appendArtifactStamp(sizing, runtimeArtifactStamp(kompileHome));
    }

    private static String signatureFromOptions(Map<String, Object> opts, Path kompileHome, String modelId) {
        String sizing = LocalServingRuntimePool.runtimeSizingSignature(opts, kompileHome, modelId);
        return appendArtifactStamp(sizing, runtimeArtifactStamp(kompileHome));
    }

    private static String appendArtifactStamp(String sizing, String stamp) {
        if (stamp == null || stamp.isBlank()) {
            return sizing;
        }
        return sizing + ",rt=" + stamp;
    }

    /**
     * Fingerprint of installed local-runtime / model-serving artifacts under {@code kompileHome}
     * (and {@code kompile.dist.home} when running against the user's real home). When an overlay
     * is reinstalled or upgraded on disk, this stamp changes immediately so warm auto-managed
     * serving daemons from the prior build are never reused.
     */
    static String runtimeArtifactStamp(Path kompileHome) {
        if (kompileHome == null) {
            return "";
        }
        List<Path> roots = new ArrayList<>();
        Path normHome = kompileHome.toAbsolutePath().normalize();
        roots.add(normHome);
        Path defaultHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        if (normHome.equals(defaultHome)) {
            String distProp = System.getProperty("kompile.dist.home");
            if (distProp == null || distProp.isBlank()) {
                distProp = System.getenv("KOMPILE_DIST_HOME");
            }
            if (distProp != null && !distProp.isBlank()) {
                Path distRoot = Path.of(distProp.trim()).toAbsolutePath().normalize();
                if (!distRoot.equals(normHome)) {
                    roots.add(distRoot);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Path root : roots) {
            for (String rel : List.of(
                    ".local-runtime-info.json",
                    "lib/kompile-local-runtime.jar",
                    "lib/kompile-model-serving.jar",
                    "bin/kompile-model-serving",
                    "bin/kompile-model-serving.exe")) {
                Path p = root.resolve(rel);
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                try {
                    long size = Files.size(p);
                    long mtime = Files.getLastModifiedTime(p).toMillis();
                    if (sb.length() > 0) sb.append(';');
                    sb.append(rel).append(':').append(size).append(':').append(mtime);
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
        return sb.toString();
    }

    static boolean runtimeSignatureCompatible(RunningServer srv, String desiredSignature) {
        if (desiredSignature == null || desiredSignature.isBlank()
                || srv == null || srv.runtimeSignature() == null || srv.runtimeSignature().isBlank()) {
            return true;
        }
        return Objects.equals(srv.runtimeSignature(), desiredSignature);
    }

    /**
     * For explicitly started {@link #MODE_LOCAL_SERVING} servers, allow chat reuse even when the
     * server was started with custom sizing overrides, while still recycling if logging diagnostics
     * or the installed local-runtime artifact stamp drifted.
     */
    static boolean runtimeDiagnosticsAndArtifactCompatible(RunningServer srv, String desiredSignature) {
        if (desiredSignature == null || desiredSignature.isBlank()
                || srv == null || srv.runtimeSignature() == null || srv.runtimeSignature().isBlank()) {
            return true;
        }
        String activeDiag = extractDiagnosticsSignature(srv.runtimeSignature());
        String desiredDiag = extractDiagnosticsSignature(desiredSignature);
        if (!Objects.equals(activeDiag, desiredDiag)) {
            return false;
        }
        String activeRt = extractRuntimeArtifactStamp(srv.runtimeSignature());
        String desiredRt = extractRuntimeArtifactStamp(desiredSignature);
        return Objects.equals(activeRt, desiredRt);
    }

    private static String extractRuntimeArtifactStamp(String runtimeSignature) {
        if (runtimeSignature == null || runtimeSignature.isBlank()) {
            return "";
        }
        int idx = runtimeSignature.lastIndexOf(",rt=");
        return idx >= 0 ? runtimeSignature.substring(idx + 4) : "";
    }

    private static void unloadAndStopServer(RunningServer srv) {
        if (srv == null) {
            return;
        }
        String base = srv.baseUrl();
        if (base != null && !base.isBlank()) {
            String trimmed = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
            // Best-effort cancel + graceful unload before terminating the process so active
            // generations abort cleanly, native/CUDA buffers release, and staging-mode models
            // (which have pid <= 0) actually unload from GPU VRAM instead of leaking.
            postBestEffort(trimmed + "/api/llm/cancel", Duration.ofMillis(1000));
            postBestEffort(trimmed + "/api/llm/unload", Duration.ofMillis(2000));
        }
        stopProcessHandle(srv.pid());
    }

    private static void postBestEffort(String url, Duration timeout) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .timeout(timeout)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build();
            HTTP.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignored) {
            // Best-effort — subprocess may already be exiting or unreachable.
        }
    }

    private static void stopProcessHandle(long pid) {
        if (pid <= 0) {
            return;
        }
        Optional<ProcessHandle> ph = ProcessHandle.of(pid);
        if (ph.isPresent() && ph.get().isAlive()) {
            ph.get().destroy();
            try {
                ph.get().onExit().get(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ignored) {
                if (ph.get().isAlive()) {
                    ph.get().destroyForcibly();
                    try {
                        ph.get().onExit().get(3, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception ignoredAfterForce) {
                        // Process exit wait timed out after SIGKILL.
                    }
                }
            }
        }
    }

    static String normalizeRequestedModelId(String modelId) {
        return modelId == null || modelId.isBlank()
                ? ""
                : modelId.trim();
    }

    static boolean modelMatches(RunningServer srv, String requestedModelId) {
        if (srv == null || srv.modelId() == null || requestedModelId == null || requestedModelId.isBlank()) {
            return false;
        }
        return serverMatchesModel(srv.modelId(), srv.modelPath(), requestedModelId);
    }

    static boolean serverMatchesModel(String serverModelId, String serverModelPath, String requestedModelId) {
        if (serverModelId == null || serverModelId.isBlank() || requestedModelId == null || requestedModelId.isBlank()) {
            return false;
        }
        String req = requestedModelId.trim();
        if (serverModelId.equalsIgnoreCase(req)) {
            return true;
        }
        String normSrv = normalizeModelKey(serverModelId);
        String normReq = normalizeModelKey(req);
        if (!normSrv.isEmpty() && normSrv.equals(normReq)) {
            return true;
        }
        if (serverModelPath != null && !serverModelPath.isBlank()) {
            try {
                Path reqPath = Path.of(req).toAbsolutePath().normalize();
                Path srvPath = Path.of(serverModelPath).toAbsolutePath().normalize();
                if (reqPath.equals(srvPath)) {
                    return true;
                }
            } catch (Exception ignored) {
                // Not a filesystem path.
            }
        }
        return false;
    }

    private static String normalizeModelKey(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    static boolean prefixCacheCompatible(RunningServer srv, Boolean requestedPrefixCache) {
        if (requestedPrefixCache == null || srv == null || srv.prefixCacheEnabled() == null) {
            return true;
        }
        // A running server with prefix caching enabled safely serves both prefix-cached and
        // non-prefix-cached callers without spawning a duplicate model instance on the GPU.
        if (Boolean.TRUE.equals(srv.prefixCacheEnabled())) {
            return true;
        }
        return Objects.equals(srv.prefixCacheEnabled(), requestedPrefixCache);
    }

    static long configuredAutoIdleMs() {
        return configuredAutoIdleMs(null, null);
    }

    static long configuredAutoIdleMs(Path kompileHome, String modelId) {
        if (kompileHome != null) {
            Integer configuredMinutes = LocalModelRuntimeConfig.resolveForModel(kompileHome, modelId).idleUnloadMinutes();
            if (configuredMinutes != null) {
                return configuredMinutes <= 0 ? 0L : configuredMinutes * 60_000L;
            }
        }
        String raw = System.getProperty(AUTO_IDLE_MS_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getProperty("kompile.serving.subprocess.idle-shutdown-ms");
        }
        if (raw == null || raw.isBlank()) {
            return DEFAULT_AUTO_IDLE_MS;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return Math.max(0L, parsed);
        } catch (NumberFormatException ignored) {
            return DEFAULT_AUTO_IDLE_MS;
        }
    }

    static long configuredManualIdleMs(Path kompileHome, String modelId) {
        if (kompileHome == null) {
            return 0L;
        }
        Integer configuredMinutes = LocalModelRuntimeConfig.resolveForModel(kompileHome, modelId).idleUnloadMinutes();
        if (configuredMinutes == null || configuredMinutes <= 0) {
            return 0L;
        }
        return configuredMinutes * 60_000L;
    }

    static int configuredMaxResidentServers(Path kompileHome) {
        if (kompileHome != null) {
            Integer configured = LocalModelRuntimeConfig.load(kompileHome).defaults().maxResidentServers();
            if (configured != null && configured > 0) {
                return configured;
            }
        }
        String raw = System.getProperty(MAX_RESIDENT_SERVERS_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getProperty(MAX_AUTO_SERVERS_PROPERTY);
        }
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MAX_RESIDENT_SERVERS;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return Math.max(1, parsed);
        } catch (NumberFormatException ignored) {
            return DEFAULT_MAX_RESIDENT_SERVERS;
        }
    }

    private static void evictExcessResidentServers(
            Path normHome,
            List<RunningServer> servers,
            String requestedModel,
            java.util.function.Consumer<KompileLocalServingBootstrap.StartupProgress> progress) throws IOException {
        int maxResident = configuredMaxResidentServers(normHome);
        List<RunningServer> candidates = new ArrayList<>();
        // Prefer evicting auto-managed servers before explicitly started ones when capacity > 1.
        for (RunningServer s : servers) {
            if (MODE_AUTO_SERVING.equals(s.mode()) && !modelMatches(s, requestedModel)) {
                candidates.add(s);
            }
        }
        for (RunningServer s : servers) {
            if (MODE_LOCAL_SERVING.equals(s.mode()) && !modelMatches(s, requestedModel)) {
                candidates.add(s);
            }
        }
        int totalResident = (int) servers.stream()
                .filter(s -> (MODE_AUTO_SERVING.equals(s.mode()) || MODE_LOCAL_SERVING.equals(s.mode()))
                        && !modelMatches(s, requestedModel))
                .count();
        int toEvict = Math.max(0, totalResident - Math.max(1, maxResident) + 1);
        if (toEvict <= 0) {
            return;
        }
        Set<RunningServer> evicted = new LinkedHashSet<>();
        for (int i = 0; i < toEvict && i < candidates.size(); i++) {
            RunningServer victim = candidates.get(i);
            if (progress != null) {
                try {
                    progress.accept(new KompileLocalServingBootstrap.StartupProgress(
                            "evicting",
                            "Unloading " + victim.modelId() + " to free memory...",
                            requestedModel,
                            "Switching local model to " + requestedModel,
                            0L));
                } catch (RuntimeException ignored) {
                }
            }
            unloadAndStopServer(victim);
            evicted.add(victim);
        }
        if (!evicted.isEmpty()) {
            servers.removeAll(evicted);
            saveServers(normHome, servers);
        }
    }

    static void setDetachedStarterForTests(DetachedServerStarter starter) {
        detachedStarter = starter == null ? DEFAULT_DETACHED_STARTER : starter;
    }

    static void resetForTests() {
        detachedStarter = DEFAULT_DETACHED_STARTER;
    }

    private static Path findServingLauncher(Path installRoot, Path kompileHome) {
        for (Path root : List.of(installRoot, kompileHome)) {
            if (root == null) continue;
            for (String rel : List.of(
                    "bin/kompile-model-serving",
                    "bin/kompile-model-serving.exe",
                    "lib/kompile-local-runtime.jar",
                    "lib/kompile-model-serving.jar",
                    "lib/kompile-app-subprocess-serving-exec.jar")) {
                Path p = root.resolve(rel);
                if (Files.isRegularFile(p)) {
                    return p;
                }
            }
        }
        return null;
    }

    /** List hot-loaded runtime LoRA adapters on a running local model server (or first running server). */
    public static ObjectNode listRuntimeAdapters(Path kompileHome, String modelId) throws IOException {
        RunningServer server = resolveRunningServer(kompileHome, modelId);
        ObjectNode out = MAPPER.createObjectNode();
        if (server == null) {
            out.put("ok", true);
            out.put("running", false);
            out.put("count", 0);
            out.putArray("adapters");
            out.put("message", "No running local model server found"
                    + (modelId != null && !modelId.isBlank() ? " for '" + modelId + "'" : ""));
            return out;
        }
        String url = stripTrailingSlash(server.baseUrl()) + "/api/llm/adapters";
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        try {
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = resp.body() != null && !resp.body().isBlank() ? MAPPER.readTree(resp.body()) : null;
            out.put("ok", resp.statusCode() >= 200 && resp.statusCode() < 300);
            out.put("running", true);
            out.put("modelId", server.modelId());
            out.put("baseUrl", server.baseUrl());
            if (parsed != null && parsed.has("adapters") && parsed.get("adapters").isArray()) {
                out.set("adapters", parsed.get("adapters"));
                out.put("count", parsed.get("adapters").size());
            } else {
                out.putArray("adapters");
                out.put("count", 0);
            }
            if (parsed != null && parsed.has("error")) {
                out.put("error", parsed.path("error").asText());
            }
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted querying runtime adapters on " + url, e);
        }
    }

    /** Hot-load a PEFT SafeTensors LoRA adapter directory onto a running local model server without restart. */
    public static ObjectNode loadRuntimeAdapter(
            Path kompileHome, String modelId, String adapterId, String adapterPath) throws IOException {
        if (adapterId == null || adapterId.isBlank() || adapterPath == null || adapterPath.isBlank()) {
            throw new IllegalArgumentException("adapterId and path are required");
        }
        RunningServer server = resolveRunningServer(kompileHome, modelId);
        if (server == null) {
            throw new IllegalStateException("No running local model server found"
                    + (modelId != null && !modelId.isBlank() ? " for '" + modelId + "'" : ""));
        }
        String url = stripTrailingSlash(server.baseUrl()) + "/api/llm/adapters";
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("adapterId", adapterId.trim());
        payload.put("path", adapterPath.trim());
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload)))
                .build();
        try {
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = resp.body() != null && !resp.body().isBlank() ? MAPPER.readTree(resp.body()) : null;
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String err = parsed != null && parsed.has("error")
                        ? parsed.path("error").asText() : ("HTTP " + resp.statusCode());
                throw new IOException("Failed to load adapter '" + adapterId + "': " + err);
            }
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("modelId", server.modelId());
            out.put("baseUrl", server.baseUrl());
            if (parsed != null && parsed.isObject()) {
                out.setAll((ObjectNode) parsed);
            }
            out.put("message", "Loaded runtime LoRA adapter '" + adapterId.trim() + "' on " + server.modelId());
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted loading runtime adapter on " + url, e);
        }
    }

    /** Hot-unload and close a registered runtime LoRA adapter on a running local model server. */
    public static ObjectNode unloadRuntimeAdapter(
            Path kompileHome, String modelId, String adapterId) throws IOException {
        if (adapterId == null || adapterId.isBlank()) {
            throw new IllegalArgumentException("adapterId is required");
        }
        RunningServer server = resolveRunningServer(kompileHome, modelId);
        if (server == null) {
            throw new IllegalStateException("No running local model server found"
                    + (modelId != null && !modelId.isBlank() ? " for '" + modelId + "'" : ""));
        }
        String encoded = URLEncoder.encode(adapterId.trim(), StandardCharsets.UTF_8);
        String url = stripTrailingSlash(server.baseUrl()) + "/api/llm/adapters/" + encoded;
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .DELETE()
                .build();
        try {
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = resp.body() != null && !resp.body().isBlank() ? MAPPER.readTree(resp.body()) : null;
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String err = parsed != null && parsed.has("error")
                        ? parsed.path("error").asText() : ("HTTP " + resp.statusCode());
                throw new IOException("Failed to unload adapter '" + adapterId + "': " + err);
            }
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("modelId", server.modelId());
            out.put("adapterId", adapterId.trim());
            out.put("removed", parsed != null && parsed.path("removed").asBoolean(true));
            out.put("message", "Unloaded runtime LoRA adapter '" + adapterId.trim() + "' from " + server.modelId());
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted unloading runtime adapter on " + url, e);
        }
    }

    private static RunningServer resolveRunningServer(Path kompileHome, String modelId) {
        List<RunningServer> servers = activeRunningServers(kompileHome);
        if (servers.isEmpty()) {
            return null;
        }
        if (modelId == null || modelId.isBlank()) {
            return servers.get(0);
        }
        String needle = modelId.trim();
        for (RunningServer srv : servers) {
            if (needle.equalsIgnoreCase(srv.modelId())) {
                return srv;
            }
        }
        for (RunningServer srv : servers) {
            if (srv.modelId() != null && srv.modelId().toLowerCase(Locale.ROOT).endsWith("/" + needle.toLowerCase(Locale.ROOT))) {
                return srv;
            }
        }
        return null;
    }

    static boolean probeServingEndpointHealthy(RunningServer srv) {
        if (srv == null || srv.baseUrl() == null || srv.baseUrl().isBlank()) {
            return false;
        }
        String clean = stripTrailingSlash(srv.baseUrl());
        boolean directServing = MODE_LOCAL_SERVING.equals(srv.mode()) || MODE_AUTO_SERVING.equals(srv.mode());
        if (directServing) {
            Boolean statusResult = probeLlmStatus(clean);
            if (statusResult != null) {
                return statusResult;
            }
            // Fallback for lightweight or legacy servers exposing only /health.
            return probePath2xx(clean, "/health");
        }
        return probeHttpHealthy(srv.baseUrl());
    }

    static boolean probeHttpHealthy(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return false;
        }
        String clean = stripTrailingSlash(baseUrl);
        if (probePath2xx(clean, "/health")) {
            return true;
        }
        Boolean statusResult = probeLlmStatus(clean);
        if (statusResult != null) {
            return statusResult;
        }
        return probePath2xx(clean, "/api/staging/models");
    }

    private static Boolean probeLlmStatus(String cleanBaseUrl) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(cleanBaseUrl + "/api/llm/status"))
                    .timeout(Duration.ofMillis(2500))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                String body = resp.body();
                if (body != null && !body.isBlank()) {
                    try {
                        JsonNode json = MAPPER.readTree(body);
                        if (json.has("loaded") && json.get("loaded").isBoolean()) {
                            return json.get("loaded").asBoolean();
                        }
                    } catch (Exception ignored) {
                        // Non-JSON 2xx still indicates a live endpoint.
                    }
                }
                return Boolean.TRUE;
            }
        } catch (Exception ignored) {
            // Not reachable or not a direct serving endpoint.
        }
        return null;
    }

    private static boolean probePath2xx(String cleanBaseUrl, String path) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(cleanBaseUrl + path))
                    .timeout(Duration.ofMillis(1200))
                    .GET()
                    .build();
            HttpResponse<Void> resp = HTTP.send(req, HttpResponse.BodyHandlers.discarding());
            return resp.statusCode() >= 200 && resp.statusCode() < 300;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void attachModelMetadata(
            ObjectNode node,
            String modelId,
            ai.kompile.cli.main.chat.config.LocalRunnerMetadataProber.KompileStatusMetadata stagingStatus) {
        String pathStr = node.path("path").asText("");
        ai.kompile.utils.LocalModelMetadata.ModelInfo info = !pathStr.isBlank()
                ? ai.kompile.utils.LocalModelMetadata.inspectLocation(Path.of(pathStr))
                : KompileLocalModels.inspectModel(modelId, null);
        int contextWindow = info.contextLength();
        List<String> variants = info.thinking().values();
        Map<String, String> labels = info.thinking().labels();
        String defaultThinking = info.thinking().defaultValue();
        String toggleArg = info.thinking().toggleArgument();
        String effortArg = info.thinking().effortArgument();

        if (stagingStatus != null && stagingStatus.modelId() != null
                && stagingStatus.modelId().equalsIgnoreCase(modelId)) {
            if (stagingStatus.maxContextLength() > 0) {
                contextWindow = stagingStatus.maxContextLength();
            }
            if (variants.isEmpty() && !stagingStatus.thinkingVariants().isEmpty()) {
                variants = stagingStatus.thinkingVariants();
                labels = stagingStatus.thinkingLabels();
                defaultThinking = stagingStatus.defaultThinking();
                toggleArg = stagingStatus.thinkingToggleArgument();
                effortArg = stagingStatus.thinkingEffortArgument();
            }
        }
        if (contextWindow > 0) {
            node.put("contextWindow", contextWindow);
        }
        if (info.hasBundledMtp()) {
            node.put("bundledMtpDetected", true);
            node.put("mtpPredictorLayers", info.mtpPredictorLayers());
        }
        if (!variants.isEmpty()) {
            ArrayNode varArr = node.putArray("thinkingVariants");
            variants.forEach(varArr::add);
            if (!labels.isEmpty()) {
                ObjectNode lblObj = node.putObject("thinkingLabels");
                labels.forEach(lblObj::put);
            }
            if (defaultThinking != null && !defaultThinking.isBlank()) {
                node.put("defaultThinking", defaultThinking);
            }
            if (toggleArg != null && !toggleArg.isBlank()) {
                node.put("thinkingToggleArgument", toggleArg);
            }
            if (effortArg != null && !effortArg.isBlank()) {
                node.put("thinkingEffortArgument", effortArg);
            }
        }
    }

    public static List<String> fetchStagingModelIds(String stagingUrl) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(stripTrailingSlash(stagingUrl) + "/api/staging/models"))
                    .header("Accept", "application/json")
                    .timeout(Duration.ofMillis(1500))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return List.of();
            }
            JsonNode root = MAPPER.readTree(resp.body());
            JsonNode listNode = root.isArray() ? root : root.path("models");
            if (!listNode.isArray()) {
                return List.of();
            }
            List<String> ids = new ArrayList<>();
            for (JsonNode n : listNode) {
                // StagingModelInfo serializes @JsonProperty("model_id"); accept id/modelId too.
                String id = n.isTextual()
                        ? n.asText("")
                        : n.path("model_id").asText(n.path("id").asText(n.path("modelId").asText("")));
                if (!id.isBlank()) {
                    ids.add(id.trim());
                }
            }
            return ids;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static ObjectNode createModelNode(String id, String source, Path path) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", id);
        node.put("source", source);
        node.put("path", path.toString());
        return node;
    }

    private static final Pattern SPLIT_GGUF_PATTERN =
            Pattern.compile("^(.*)-([0-9]{5})-of-([0-9]{5})\\.gguf$", Pattern.CASE_INSENSITIVE);

    private static Set<Path> pipelineCacheDirs(Path normHome) {
        Set<Path> roots = new LinkedHashSet<>();
        roots.add(defaultPipelinesCacheDir().toAbsolutePath().normalize());
        if (normHome != null) {
            roots.add(normHome.resolve("models").resolve("pipelines").toAbsolutePath().normalize());
        }
        return roots;
    }

    private static boolean isAuxiliaryGgufSidecar(String lowerName) {
        return lowerName.contains("mmproj") || lowerName.startsWith("mtp-") || lowerName.startsWith("mtp_");
    }

    private static boolean hasCompleteSplitGguf(Path ggufPath) {
        String fileName = ggufPath.getFileName().toString();
        Matcher matcher = SPLIT_GGUF_PATTERN.matcher(fileName);
        if (!matcher.matches()) {
            return true;
        }
        int total = Integer.parseInt(matcher.group(3));
        if (total <= 1) {
            return true;
        }
        Path parent = ggufPath.getParent();
        if (parent == null) {
            return false;
        }
        String prefix = matcher.group(1);
        for (int i = 1; i <= total; i++) {
            String shardName = String.format("%s-%05d-of-%05d.gguf", prefix, i, total);
            if (!Files.isRegularFile(parent.resolve(shardName))) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasCompleteSafetensorsShards(Path modelDir) {
        if (modelDir == null) {
            return false;
        }
        Path indexPath = modelDir.resolve("model.safetensors.index.json");
        if (!Files.isRegularFile(indexPath)) {
            return true;
        }
        try {
            JsonNode weightMap = MAPPER.readTree(indexPath.toFile()).path("weight_map");
            if (!weightMap.isObject()) {
                return false;
            }
            Set<String> shards = new LinkedHashSet<>();
            weightMap.forEach(node -> {
                if (node.isTextual() && !node.asText().isBlank()) {
                    shards.add(node.asText());
                }
            });
            if (shards.isEmpty()) {
                return false;
            }
            for (String shard : shards) {
                if (shard.contains("/") || shard.contains("\\") || shard.contains("..")) {
                    return false;
                }
                if (!Files.isRegularFile(modelDir.resolve(shard))) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isModelArtifactFile(Path p) {
        if (!Files.isRegularFile(p)) return false;
        String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".part")) return false;
        if (lower.endsWith(".sdz") || lower.endsWith(".fb")) return true;
        if (lower.endsWith(".gguf")) {
            return !isAuxiliaryGgufSidecar(lower) && hasCompleteSplitGguf(p);
        }
        if (lower.endsWith(".safetensors")) {
            return hasCompleteSafetensorsShards(p.getParent());
        }
        return false;
    }

    /**
     * Inspects a model's on-disk path (directory or file) to report whether a validated cached
     * SameDiff ({@code .sdz}) archive is ready for fast-path serving without re-conversion.
     */
    private static void attachSdzCacheMetadata(ObjectNode node) {
        String rawPath = node.path("path").asText("");
        if (rawPath.isBlank()) {
            return;
        }
        Path p;
        try {
            p = Path.of(rawPath);
        } catch (Exception ignored) {
            return;
        }
        if (Files.isRegularFile(p)) {
            String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".sdz")) {
                long sz = safeFileSize(p);
                if (sz > 0) {
                    node.put("staged", true);
                    node.put("sdzCached", true);
                    node.put("sdzFile", p.getFileName().toString());
                    node.put("sdzBytes", sz);
                }
            }
            return;
        }
        if (!Files.isDirectory(p)) {
            return;
        }
        List<Path> sdzFiles = new ArrayList<>();
        List<Path> sourceFiles = new ArrayList<>();
        try (Stream<Path> stream = Files.list(p)) {
            stream.filter(Files::isRegularFile).forEach(file -> {
                String fname = file.getFileName().toString();
                if (fname.startsWith(".")) {
                    return;
                }
                String lower = fname.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".sdz")) {
                    sdzFiles.add(file);
                } else if (isConvertibleSourceFile(lower)) {
                    sourceFiles.add(file);
                }
            });
        } catch (IOException ignored) {
            return;
        }
        if (sdzFiles.isEmpty()) {
            return;
        }
        sourceFiles.sort(Comparator.comparing(f -> f.getFileName().toString()));
        Path primarySource = sourceFiles.isEmpty() ? null : sourceFiles.get(0);
        sdzFiles.sort(Comparator.comparingLong((Path f) -> {
            try {
                return Files.getLastModifiedTime(f).toMillis();
            } catch (IOException e) {
                return 0L;
            }
        }).reversed());

        for (Path sdz : sdzFiles) {
            long sz = safeFileSize(sdz);
            if (sz <= 0) {
                continue;
            }
            boolean valid = KompileLocalServingBootstrap.isStagedArtifactValid(sdz, primarySource)
                    || (primarySource == null && KompileLocalServingBootstrap.isStagedArtifactValid(sdz))
                    || (primarySource == null && !Files.exists(sdz.resolveSibling(sdz.getFileName() + ".stage.json")));
            if (valid) {
                node.put("staged", true);
                node.put("sdzCached", true);
                node.put("sdzFile", sdz.getFileName().toString());
                node.put("sdzBytes", sz);
                return;
            }
        }
        Path stale = sdzFiles.get(0);
        node.put("sdzCached", false);
        node.put("sdzStale", true);
        node.put("sdzFile", stale.getFileName().toString());
        long sz = safeFileSize(stale);
        if (sz > 0) {
            node.put("sdzBytes", sz);
        }
    }

    private static boolean isConvertibleSourceFile(String lowerFileName) {
        if (lowerFileName.contains("mmproj") || lowerFileName.startsWith("mtp-")
                || lowerFileName.startsWith("mtp_") || lowerFileName.equals("model_mtp.safetensors")) {
            return false;
        }
        return lowerFileName.endsWith(".gguf") || lowerFileName.endsWith(".ggml")
                || lowerFileName.endsWith(".safetensors") || lowerFileName.endsWith(".onnx")
                || lowerFileName.endsWith(".pb") || lowerFileName.endsWith(".h5")
                || lowerFileName.endsWith(".keras");
    }

    private static boolean hasModelPayload(Path dir) {
        try (Stream<Path> s = Files.walk(dir, 2)) {
            return s.anyMatch(LocalModelManagerService::isModelArtifactFile);
        } catch (IOException e) {
            return false;
        }
    }

    private static String inferRepoIdFromDirName(String name) {
        if (name.contains("__")) {
            return name.replaceFirst("__", "/");
        }
        int idx = name.indexOf('_');
        if (idx > 0 && idx < name.length() - 1) {
            return name.substring(0, idx) + "/" + name.substring(idx + 1);
        }
        return name;
    }

    private static String stripModelExt(String fileName) {
        for (String ext : List.of(".gguf", ".sdz", ".fb", ".safetensors")) {
            if (fileName.toLowerCase(Locale.ROOT).endsWith(ext)) {
                return fileName.substring(0, fileName.length() - ext.length());
            }
        }
        return fileName;
    }

    private static long computeDirectorySizeBounded(Path dir) {
        try (Stream<Path> s = Files.walk(dir, 4)) {
            return s.filter(Files::isRegularFile)
                    .mapToLong(LocalModelManagerService::safeFileSize)
                    .sum();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long safeFileSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}
