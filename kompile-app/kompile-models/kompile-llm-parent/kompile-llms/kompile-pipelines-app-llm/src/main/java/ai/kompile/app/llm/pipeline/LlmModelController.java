/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.app.llm.pipeline;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.routing.ServiceEndpointsConfigManager;
import ai.kompile.utils.LocalModelMetadata;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.deeplearning4j.llm.generation.GenerationRuntimeBudget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * On-demand LLM load/unload REST endpoints.
 *
 * <p>Resolves the SameDiff model + tokenizer for a given {@code modelId} from the
 * kompile-model-staging registry HTTP API, downloads the binary files into a local cache
 * directory, then asks {@link SameDiffLanguageModelImpl} to swap in a fresh runner.</p>
 *
 * <ul>
 *     <li>{@code POST /api/llm/load} — body: {@code { "modelId": "...", "stagingUrl": "..." (optional), "options": {...} (optional) }}</li>
 *     <li>{@code GET  /api/llm/status}</li>
 *     <li>{@code POST /api/llm/unload}</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/llm")
@CrossOrigin(origins = "*")
@ConditionalOnProperty(name = "kompile.llm.direct-serving.enabled", havingValue = "true", matchIfMissing = false)
public class LlmModelController {

    private static final Logger logger = LoggerFactory.getLogger(LlmModelController.class);

    private final SameDiffLanguageModelImpl languageModel;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final String defaultStagingUrlOverride;
    private final Path cacheDir;
    private final SubprocessLauncher subprocessLauncher;

    @Autowired
    public LlmModelController(
            SameDiffLanguageModelImpl languageModel,
            RestTemplateBuilder restTemplateBuilder,
            ObjectMapper objectMapper,
            ObjectProvider<SubprocessLauncher> subprocessLauncherProvider) {
        this(languageModel, restTemplateBuilder, objectMapper, configuredStagingUrl(),
                KompileHome.llmCacheDirectory().toPath(), subprocessLauncherProvider.getIfAvailable());
    }

    public LlmModelController(
            SameDiffLanguageModelImpl languageModel,
            RestTemplateBuilder restTemplateBuilder,
            ObjectMapper objectMapper,
            String defaultStagingUrl,
            String cacheDir) {
        this(languageModel, restTemplateBuilder, objectMapper, defaultStagingUrl, Paths.get(cacheDir), null);
    }

    private LlmModelController(
            SameDiffLanguageModelImpl languageModel,
            RestTemplateBuilder restTemplateBuilder,
            ObjectMapper objectMapper,
            String defaultStagingUrl,
            Path cacheDir,
            SubprocessLauncher subprocessLauncher) {
        this.languageModel = languageModel;
        this.restTemplate = restTemplateBuilder
                .setConnectTimeout(Duration.ofSeconds(30))
                .setReadTimeout(Duration.ofMinutes(10))
                .build();
        this.objectMapper = objectMapper;
        this.defaultStagingUrlOverride = defaultStagingUrl;
        this.cacheDir = cacheDir;
        this.subprocessLauncher = subprocessLauncher;
    }

    @PostMapping("/load")
    public ResponseEntity<Map<String, Object>> load(@RequestBody LoadRequest request) {
        if (request == null || request.getModelId() == null || request.getModelId().isBlank()) {
            return ResponseEntity.badRequest().body(error("modelId is required"));
        }
        String modelId = request.getModelId().trim();
        String stagingUrl = (request.getStagingUrl() != null && !request.getStagingUrl().isBlank())
                ? request.getStagingUrl().trim()
                : defaultStagingUrl();
        if (stagingUrl == null || stagingUrl.isBlank()) {
            return ResponseEntity.badRequest().body(error(
                    "stagingUrl is not configured in managed service endpoints and was not provided"));
        }
        String baseUrl = stagingUrl.endsWith("/") ? stagingUrl.substring(0, stagingUrl.length() - 1) : stagingUrl;

        long startMs = System.currentTimeMillis();
        try {
            // 1) Resolve registry entry to figure out filenames
            String registryUrl = baseUrl + "/api/staging/registry/model/" + modelId;
            logger.info("LLM load: GET {}", registryUrl);
            String registryJson = restTemplate.getForObject(registryUrl, String.class);
            if (registryJson == null || registryJson.isBlank()) {
                return ResponseEntity.status(404).body(error("Empty response from staging registry for modelId=" + modelId));
            }
            JsonNode entry = objectMapper.readTree(registryJson);
            String modelFileName = textOr(entry.get("model_file"), "model.sdz");
            String vocabFileName = textOr(entry.get("vocab_file"), "tokenizer.json");

            // 2) Prepare local cache directory
            Files.createDirectories(cacheDir);
            Path modelDir = cacheDir.resolve(modelId);
            Files.createDirectories(modelDir);

            // 3) List all files from the staging registry and download them.
            //    This handles sharded models (model.shard0-of-N.sdnb, etc.) and tokenizers.
            String filesUrl = baseUrl + "/api/staging/registry/model/" + modelId + "/files";
            logger.info("LLM load: listing files from {}", filesUrl);
            String filesJson = null;
            try {
                filesJson = restTemplate.getForObject(filesUrl, String.class);
            } catch (Exception e) {
                logger.info("LLM load: /files endpoint unavailable for modelId='{}' ({}); using legacy downloads",
                        modelId, e.getMessage());
            }

            List<String> downloadedFiles = new ArrayList<>();
            if (filesJson != null && !filesJson.isBlank()) {
                JsonNode filesNode = objectMapper.readTree(filesJson);
                JsonNode fileList = filesNode.get("files");
                if (fileList != null && fileList.isArray()) {
                    record PendingShard(String url, Path localFile) { }
                    List<PendingShard> pendingDownloads = new ArrayList<>();
                    for (JsonNode fileEntry : fileList) {
                        String fileName = fileEntry.get("name").asText();
                        Path localFile = modelDir.resolve(fileName);
                        long remoteSize = fileEntry.has("size") ? fileEntry.get("size").asLong() : -1;

                        long localSize = Files.exists(localFile) ? Files.size(localFile) : -1;
                        if (Files.exists(localFile)
                                && ((remoteSize == 0 && localSize == 0)
                                    || (localSize > 0 && (remoteSize < 0 || localSize == remoteSize)))) {
                            logger.info("LLM load: reusing cached file {}", localFile);
                        } else if (remoteSize == 0) {
                            // SameDiff sharded models may expose a zero-byte logical base
                            // file such as model.sdnb. The shard files hold the content; the
                            // local marker only needs to exist for path-based loading.
                            logger.info("LLM load: creating zero-byte marker {}", localFile);
                            Files.deleteIfExists(localFile);
                            Files.createFile(localFile);
                        } else {
                            String fileDownloadUrl = baseUrl + "/api/staging/registry/model/" + modelId + "/download/file/" + fileName;
                            pendingDownloads.add(new PendingShard(fileDownloadUrl, localFile));
                        }
                        downloadedFiles.add(fileName);
                    }
                    if (pendingDownloads.size() == 1) {
                        PendingShard single = pendingDownloads.get(0);
                        logger.info("LLM load: downloading {} -> {}", single.url(), single.localFile());
                        downloadTo(single.url(), single.localFile());
                    } else if (pendingDownloads.size() > 1) {
                        int threads = Math.min(3, pendingDownloads.size());
                        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                            Thread t = new Thread(r, "kompile-llm-staging-fetch");
                            t.setDaemon(true);
                            return t;
                        });
                        try {
                            List<Future<?>> futures = new ArrayList<>(pendingDownloads.size());
                            for (PendingShard shard : pendingDownloads) {
                                futures.add(pool.submit(() -> {
                                    logger.info("LLM load: downloading {} -> {}", shard.url(), shard.localFile());
                                    downloadTo(shard.url(), shard.localFile());
                                    return null;
                                }));
                            }
                            for (Future<?> f : futures) {
                                try {
                                    f.get();
                                } catch (ExecutionException ee) {
                                    Throwable cause = ee.getCause();
                                    if (cause instanceof Exception ex) throw ex;
                                    throw new RuntimeException(cause);
                                }
                            }
                        } finally {
                            pool.shutdownNow();
                        }
                    }
                }
            }

            // If the /files endpoint wasn't available (older staging server), fall back to
            // downloading model and vocab individually via the legacy endpoints.
            if (downloadedFiles.isEmpty()) {
                logger.info("LLM load: /files endpoint returned no results, falling back to legacy download");
                Path modelPath = modelDir.resolve(modelFileName);
                Path vocabPath = modelDir.resolve(vocabFileName);
                String modelDownloadUrl = baseUrl + "/api/staging/registry/model/" + modelId + "/download/model";
                String vocabDownloadUrl = baseUrl + "/api/staging/registry/model/" + modelId + "/download/vocab";
                if (!Files.exists(modelPath) || Files.size(modelPath) == 0) {
                    downloadTo(modelDownloadUrl, modelPath);
                }
                if (!Files.exists(vocabPath) || Files.size(vocabPath) == 0) {
                    try {
                        downloadTo(vocabDownloadUrl, vocabPath);
                    } catch (Exception e) {
                        logger.warn("LLM load: vocab download failed (may not be available): {}", e.getMessage());
                    }
                }
            }

            // 4) Resolve the model base file and tokenizer file paths.
            //    For sharded models, modelFileName is the logical base (e.g. "model.sdz")
            //    which SameDiff.load() uses to discover shard files in the same directory.
            Path modelPath = modelDir.resolve(modelFileName);
            Path vocabPath = modelDir.resolve(vocabFileName);

            if (!Files.exists(vocabPath)) {
                Path altVocab = modelDir.resolve("tokenizer.json");
                if (Files.exists(altVocab)) vocabPath = altVocab;
            }

            // 5) Hand off to the language model bean
            Map<String, Object> options = request.getOptions() != null ? request.getOptions() : new LinkedHashMap<>();
            String servingStatusJson = null;
            if (subprocessLauncher != null) {
                logger.info("LLM load: delegating model '{}' to serving subprocess", modelId);
                servingStatusJson = subprocessLauncher.loadModel(modelId, modelPath.toString(), options);
            } else {
                languageModel.loadModel(modelId, modelPath, vocabPath, options);
            }

            long durationMs = System.currentTimeMillis() - startMs;
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("loaded", true);
            response.put("mode", subprocessLauncher != null ? "subprocess" : "direct");
            response.put("modelId", modelId);
            response.put("modelFile", modelPath.toString());
            response.put("tokenizerFile", vocabPath.toString());
            response.put("filesDownloaded", downloadedFiles.size());
            response.put("durationMs", durationMs);
            if (servingStatusJson != null) {
                response.put("servingSubprocessStatus", readJsonMap(servingStatusJson));
            }
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            logger.error("LLM load failed for modelId='{}'", modelId, e);
            Map<String, Object> response = error("Failed to load model: " + e.getMessage());
            response.put("modelId", modelId);
            return ResponseEntity.status(500).body(response);
        }
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        Map<String, Object> response = new LinkedHashMap<>();
        if (subprocessLauncher != null) {
            response.put("mode", "subprocess");
            response.put("servingSubprocessAvailable", true);
            response.put("servingSubprocessRunning", subprocessLauncher.isRunning());
            response.put("servingPort", subprocessLauncher.getServingPort());
            if (!subprocessLauncher.isRunning()) {
                response.put("loaded", false);
                response.put("modelId", null);
                response.put("loading", false);
                response.put("loadingPhase", "STOPPED");
                response.put("stagingUrl", defaultStagingUrl());
                response.put("cacheDir", cacheDir.toString());
                return ResponseEntity.ok(response);
            }
            try {
                response.putAll(readJsonMap(subprocessLauncher.getStatus()));
            } catch (Exception e) {
                response.put("loaded", false);
                response.put("error", "Failed to query serving subprocess: " + e.getMessage());
                response.put("loadingPhase", "STATUS_UNAVAILABLE");
            }
            response.put("stagingUrl", defaultStagingUrl());
            response.put("cacheDir", cacheDir.toString());
            return ResponseEntity.ok(response);
        }
        response.put("mode", "direct");
        response.put("loaded", languageModel.isLoaded());
        response.put("modelId", languageModel.getLoadedModelId());
        response.put("loadDurationMs", languageModel.getLoadDurationMs());
        response.put("loading", languageModel.isLoading());
        response.put("loadingModelId", languageModel.getLoadingModelId());
        response.put("loadElapsedMs", languageModel.getLoadElapsedMs());
        response.put("loadingPhase", languageModel.getLoadingPhase());
        // Chat clients gate image attachments on this: true only when the loaded model is a
        // vision-language package, so text-only models reject images before the request.
        response.put("supportsImageInput", languageModel.supportsImageInput());
        int maxContextLength = languageModel.getMaxContextLength();
        if (maxContextLength > 0) {
            // Omitted when unknown, so a client falls back to its own default window.
            response.put("maxContextLength", maxContextLength);
        }
        int maxOutputTokens = languageModel.getMaxOutputTokens();
        if (maxOutputTokens > 0) {
            response.put("maxOutputTokens", maxOutputTokens);
        }
        GenerationRuntimeBudget.RuntimeEnvelope runtimeEnvelope = languageModel.getRuntimeEnvelope();
        if (runtimeEnvelope != null) {
            if (runtimeEnvelope.getDeclaredContextLength() > 0) {
                response.put("declaredContextLength", runtimeEnvelope.getDeclaredContextLength());
            }
            if (runtimeEnvelope.getMaxPrefillLength() > 0) {
                response.put("maxPrefillLength", runtimeEnvelope.getMaxPrefillLength());
            }
            if (runtimeEnvelope.getMaxKvCacheLength() > 0) {
                response.put("maxKvCacheLength", runtimeEnvelope.getMaxKvCacheLength());
            }
            if (runtimeEnvelope.getPrefillChunkSize() > 0) {
                response.put("prefillChunkSize", runtimeEnvelope.getPrefillChunkSize());
            }
            if (runtimeEnvelope.getSizingMode() != null) {
                response.put("sizingMode", runtimeEnvelope.getSizingMode().name().toLowerCase());
            }
            if (runtimeEnvelope.getSummary() != null && !runtimeEnvelope.getSummary().isBlank()) {
                response.put("runtimeSizingSummary", runtimeEnvelope.getSummary());
            }
            if (runtimeEnvelope.estimatedTotalMemoryBytes() > 0) {
                response.put("estimatedMemoryBytes", runtimeEnvelope.estimatedTotalMemoryBytes());
            }
            if (runtimeEnvelope.getEstimatedKvBytes() > 0) {
                response.put("estimatedKvBytes", runtimeEnvelope.getEstimatedKvBytes());
            }
            if (runtimeEnvelope.getEstimatedPrefillActivationBytes() > 0) {
                response.put("estimatedPrefillActivationBytes", runtimeEnvelope.getEstimatedPrefillActivationBytes());
            }
            if (runtimeEnvelope.getAvailableMemoryBytes() > 0) {
                response.put("availableMemoryBytes", runtimeEnvelope.getAvailableMemoryBytes());
            }
        }
        LocalModelMetadata.ThinkingControls thinking = languageModel.getThinkingControls();
        if (thinking != null && thinking.supported()) {
            response.put("thinkingVariants", thinking.values());
            response.put("thinkingLabels", thinking.labels());
            if (!thinking.defaultValue().isBlank()) {
                response.put("defaultThinking", thinking.defaultValue());
            }
            if (thinking.toggleArgument() != null) {
                response.put("thinkingToggleArgument", thinking.toggleArgument());
            }
            if (thinking.effortArgument() != null) {
                response.put("thinkingEffortArgument", thinking.effortArgument());
            }
        }
        response.put("inflightGenerations", languageModel.getInflightGenerationCount());
        if (languageModel.getInflightGenerationCount() > 0) {
            // Live generation in progress: refresh DSP state right now so the phase
            // and Triton compile counters describe THIS generation, not the last load.
            languageModel.pollDspPhaseNow();
        }
        String dspPlanPhase = languageModel.getDspPlanPhase();
        org.eclipse.deeplearning4j.llm.generation.GenerationPipeline.PrefillProgress prefill =
                languageModel.getActivePrefillProgress();
        if (prefill != null && prefill.getTotalChunks() > 0) {
            int totalTokens = Math.max(1, prefill.getTotalTokens());
            int processedTokens = Math.max(0, Math.min(prefill.getProcessedTokens(), totalTokens));
            int pct = Math.min(100, (int) Math.round((100.0 * processedTokens) / totalTokens));
            long prefillElapsedMs = Math.max(0L, System.currentTimeMillis() - prefill.getStartedAtMs());
            response.put("prefillActive", true);
            response.put("prefillChunkIndex", prefill.getChunkIndex());
            response.put("prefillTotalChunks", prefill.getTotalChunks());
            response.put("prefillProcessedTokens", processedTokens);
            response.put("prefillTotalTokens", prefill.getTotalTokens());
            response.put("prefillReusedTokens", prefill.getReusedPrefixTokens());
            response.put("prefillElapsedMs", prefillElapsedMs);
            String prefillSummary = String.format(
                    "Prefilling prompt (%d/%d chunks · %d%% · %,d/%,d tok)",
                    prefill.getChunkIndex(), prefill.getTotalChunks(), pct,
                    processedTokens, prefill.getTotalTokens());
            response.put("prefillSummary", prefillSummary);
            if (dspPlanPhase == null || dspPlanPhase.isBlank()
                    || dspPlanPhase.toUpperCase(java.util.Locale.ROOT).contains("REPLAY")
                    || dspPlanPhase.toUpperCase(java.util.Locale.ROOT).contains("READY")
                    || dspPlanPhase.toUpperCase(java.util.Locale.ROOT).contains("STEADY")) {
                dspPlanPhase = prefillSummary;
            }
        } else {
            response.put("prefillActive", false);
        }
        response.put("dspPlanPhase", dspPlanPhase);
        response.put("dspFrozenCount", languageModel.getDspFrozenCount());
        response.put("dspPlanReport", languageModel.getDspPlanReport());
        response.put("dspCompilationStats", languageModel.getDspCompilationStats());
        response.put("prefixCacheStats", languageModel.getPrefixCacheStats());
        Map<String, Object> admissionReceipt = languageModel.getAdmissionReceipt();
        if (admissionReceipt != null && !admissionReceipt.isEmpty()) {
            response.put("admissionReceipt", admissionReceipt);
        }
        response.put("continuousBatchStats", languageModel.getContinuousBatchStats());
        response.put("decodePipelineDepth", languageModel.getDecodePipelineDepth());
        Map<String, Object> decoding = languageModel.getDecodingDiagnostics();
        if (decoding != null && !decoding.isEmpty()) {
            response.put("decoding", decoding);
            for (String key : List.of(
                    "activeDecodeMode",
                    "activeSpeculativeDrafter",
                    "configuredSpeculativeDrafter",
                    "configuredDecodeStrategy",
                    "maxSpeculativeTokens",
                    "bundledMtpDetected",
                    "bundledMtpActive",
                    "bundledMtpDisabledReason",
                    "speculativeSupported",
                    "speculativeDisabledReason",
                    "draftModelLoaded",
                    "draftModelPath",
                    "speculativeProposedTokens",
                    "speculativeAcceptedTokens",
                    "speculativeSteps",
                    "speculativeAcceptanceRate",
                    "meanTokensPerStep")) {
                if (decoding.containsKey(key) && decoding.get(key) != null) {
                    response.put(key, decoding.get(key));
                }
            }
        }
        response.put("stagingUrl", defaultStagingUrl());
        response.put("cacheDir", cacheDir.toString());
        return ResponseEntity.ok(response);
    }

    private String defaultStagingUrl() {
        if (defaultStagingUrlOverride != null && !defaultStagingUrlOverride.isBlank()) {
            return defaultStagingUrlOverride.trim().replaceAll("/+$", "");
        }
        String configured = configuredStagingUrl();
        if (configured != null) {
            return configured;
        }
        return ServiceEndpointsConfigManager.shared().current().effectiveStagingUrl();
    }

    private static String configuredStagingUrl() {
        String configured = System.getProperty("kompile.staging.url");
        if (configured == null || configured.isBlank()) {
            return null;
        }
        return configured.trim().replaceAll("/+$", "");
    }

    @PostMapping("/unload")
    public ResponseEntity<Map<String, Object>> unload() {
        String previous = subprocessLauncher != null ? null : languageModel.getLoadedModelId();
        if (subprocessLauncher != null) {
            subprocessLauncher.stop();
        } else {
            languageModel.unloadModel();
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("unloaded", true);
        response.put("mode", subprocessLauncher != null ? "subprocess" : "direct");
        response.put("previousModelId", previous);
        return ResponseEntity.ok(response);
    }

    // ==================== helpers ====================

    private static final int STAGING_DOWNLOAD_BUFFER_BYTES = 256 * 1024;

    private void downloadTo(String url, Path destination) throws Exception {
        if (destination.getParent() != null) {
            Files.createDirectories(destination.getParent());
        }
        Path part = destination.resolveSibling(destination.getFileName() + ".part");
        boolean moved = false;
        try {
            restTemplate.execute(url, HttpMethod.GET, null, clientResponse -> {
                if (!clientResponse.getStatusCode().is2xxSuccessful()) {
                    throw new IllegalStateException("HTTP " + clientResponse.getStatusCode() + " from " + url);
                }
                byte[] buffer = new byte[STAGING_DOWNLOAD_BUFFER_BYTES];
                try (InputStream in = clientResponse.getBody();
                     OutputStream out = new BufferedOutputStream(Files.newOutputStream(part), STAGING_DOWNLOAD_BUFFER_BYTES)) {
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        out.write(buffer, 0, n);
                    }
                }
                return null;
            });
            try {
                Files.move(part, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(part, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                Files.deleteIfExists(part);
            }
        }
    }

    private static String textOr(JsonNode node, String defaultValue) {
        return (node != null && !node.isNull() && node.isTextual()) ? node.asText() : defaultValue;
    }

    private static Map<String, Object> error(String message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("loaded", false);
        map.put("error", message);
        return map;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of("raw", json);
        }
    }

    /**
     * Optional bridge implemented by app-main when the LLM should run in a separate
     * serving JVM. Keeping the type here avoids a dependency from this pipeline
     * module back to the full app-main launcher implementation.
     */
    public interface SubprocessLauncher {
        String loadModel(String modelId, String modelPath, Map<String, Object> options) throws Exception;
        String getStatus() throws Exception;
        boolean isRunning();
        int getServingPort();
        void stop();
    }

}
