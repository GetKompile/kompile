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
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.project.PipelineRuntimeSupervisor;
import ai.kompile.cli.main.sync.PeerModelClient;
import ai.kompile.cli.main.sync.SyncPeerStore;
import ai.kompile.pipeline.serving.definition.AudioPipelineDefinitionSupport;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import ai.kompile.pipeline.serving.protocol.AudioStreamChunk;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Unified Piper/Kokoro audio synthesis execution across all three Kompile backends:
 * <ul>
 *   <li><b>local</b> — in-process/pooled {@code kompile-pipeline-serving} via {@code local-runtime}
 *       ({@link PipelineRuntimeSupervisor} + {@link AudioPipelineDefinitionSupport}) with zero
 *       separate staging daemon required;</li>
 *   <li><b>peer</b> — pinned mTLS {@code model_audio} relay via {@link PeerModelClient} (works even
 *       on a bare {@code cli-harness} without local ML dependencies);</li>
 *   <li><b>staging</b> — HTTP streaming against {@code kompile-model-staging} {@code /v1/audio/speech}.</li>
 * </ul>
 */
public final class LocalAudioSynthesisService {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(3);
    private static final int STREAM_BUFFER_BYTES = 4096;

    private LocalAudioSynthesisService() { }

    public record AudioRequest(
            String text,
            String model,
            String voice,
            String language,
            Double speed,
            Integer sampleRate,
            Boolean isPhonemes,
            String mode,
            String peer,
            String stagingUrl
    ) { }

    public record ResolvedLocalAudioModel(
            String modelId,
            String backend,
            Path modelPath,
            Path voicesPath,
            Path configPath,
            int sampleRateHz,
            String defaultVoice,
            String source
    ) { }

    public record AudioChunkFrame(
            byte[] pcmBytes,
            int sampleRateHz,
            int channels,
            String format,
            String modelId,
            String via,
            int chunkIndex,
            int totalChunks,
            boolean finalChunk
    ) { }

    public record SynthesizedAudio(
            byte[] pcmBytes,
            int sampleRateHz,
            int channels,
            String format,
            String modelId,
            String via
    ) { }

    /**
     * Synthesize speech according to {@code request.mode()} ({@code auto}, {@code local}, {@code peer},
     * or {@code staging}), streaming PCM16LE chunks to {@code chunkConsumer}.
     */
    public static SynthesizedAudio synthesizeStreaming(
            Path kompileHome,
            Path installRoot,
            AudioRequest request,
            Duration timeout,
            Consumer<AudioChunkFrame> chunkConsumer) throws Exception {
        if (request == null || request.text() == null || request.text().isBlank()) {
            throw new IllegalArgumentException("text must not be blank");
        }
        Duration effectiveTimeout = timeout != null ? timeout : DEFAULT_TIMEOUT;
        String mode = normalizeMode(request.mode());
        String effectiveStaging = (request.stagingUrl() != null && !request.stagingUrl().isBlank())
                ? stripTrailingSlash(request.stagingUrl().trim())
                : LocalModelManagerService.stagingBaseUrl();

        // Detect peer target from explicit peer, peer:// URL, or <knownPeer>/<modelId>
        PeerModelClient.PeerModelSpec peerSpec = resolvePeerTarget(kompileHome, request);
        if ("peer".equals(mode)) {
            if (peerSpec == null || peerSpec.peerName().isBlank()) {
                throw new IllegalArgumentException(
                        "Peer execution requires --peer <peerName> (or model formatted as <peer>/<modelId>).");
            }
            return synthesizeViaPeer(kompileHome, peerSpec.peerName(), peerSpec.modelId(),
                    request, effectiveTimeout, chunkConsumer);
        }
        if ("staging".equals(mode)) {
            return synthesizeViaStaging(effectiveStaging, request, effectiveTimeout, chunkConsumer);
        }
        if ("local".equals(mode)) {
            return synthesizeLocal(kompileHome, installRoot, request, effectiveTimeout, chunkConsumer);
        }

        // Auto mode: explicit peer target -> healthy staging -> local-runtime -> actionable error
        if (peerSpec != null && !peerSpec.peerName().isBlank()) {
            return synthesizeViaPeer(kompileHome, peerSpec.peerName(), peerSpec.modelId(),
                    request, effectiveTimeout, chunkConsumer);
        }
        if (effectiveStaging != null && !effectiveStaging.isBlank()
                && !effectiveStaging.startsWith("peer://")
                && isStagingReachable(effectiveStaging)) {
            return synthesizeViaStaging(effectiveStaging, request, effectiveTimeout, chunkConsumer);
        }
        if (InstalledCliExtensions.isLocalRuntimePresent()) {
            return synthesizeLocal(kompileHome, installRoot, request, effectiveTimeout, chunkConsumer);
        }
        throw new IOException("Voice playback requires downloading and using Kompile local-runtime "
                + "(run 'kompile install local-runtime' or install local-runtime from Sources), "
                + "starting Model Staging with a Piper/Kokoro model, or selecting a paired Kompile peer (--mode peer).");
    }

    /** Convenience method for peers/callers that want the full PCM16LE buffer. */
    public static SynthesizedAudio synthesizeLocal(
            Path kompileHome,
            Path installRoot,
            AudioRequest request,
            Duration timeout,
            Consumer<AudioChunkFrame> chunkConsumer) throws Exception {
        if (!InstalledCliExtensions.isLocalRuntimePresent()) {
            throw new IOException("Local voice playback requires downloading and using Kompile local-runtime "
                    + "(run 'kompile install local-runtime' or install local-runtime from Sources).");
        }
        ResolvedLocalAudioModel resolved = resolveLocalAudioModel(kompileHome, installRoot, request.model())
                .orElseThrow(() -> new IOException(buildMissingLocalModelMessage(request.model())));
        return PipelineAudioBridge.synthesize(resolved, request, timeout != null ? timeout : DEFAULT_TIMEOUT, chunkConsumer);
    }

    /** Synthesize speech over a paired mTLS Kompile peer. */
    public static SynthesizedAudio synthesizeViaPeer(
            Path kompileHome,
            String peerName,
            String modelId,
            AudioRequest request,
            Duration timeout,
            Consumer<AudioChunkFrame> chunkConsumer) throws IOException {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("input", request.text());
        if (modelId != null && !modelId.isBlank()) {
            payload.put("model", modelId);
        }
        if (request.voice() != null && !request.voice().isBlank()) {
            payload.put("voice", request.voice().trim());
        }
        if (request.language() != null && !request.language().isBlank()) {
            payload.put("language", request.language().trim());
        }
        if (request.speed() != null) {
            payload.put("speed", request.speed());
        }
        if (request.sampleRate() != null) {
            payload.put("sample_rate", request.sampleRate());
        }
        if (request.isPhonemes() != null) {
            payload.put("is_phonemes", request.isPhonemes());
        }

        PeerModelClient.AudioProxyResponse resp = PeerModelClient.synthesizeAudio(
                kompileHome, peerName, modelId == null ? "" : modelId, payload, timeout);
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            String msg = (resp.error() != null && !resp.error().isBlank())
                    ? resp.error()
                    : "Peer '" + peerName + "' returned HTTP " + resp.statusCode() + " for audio synthesis";
            throw new IOException(msg);
        }
        byte[] pcm = resp.pcmBytes();
        int sr = resp.sampleRateHz() > 0 ? resp.sampleRateHz() : 24_000;
        int channels = resp.channels() > 0 ? resp.channels() : 1;
        String format = (resp.format() != null && !resp.format().isBlank()) ? resp.format() : "pcm_s16le";
        String resolvedModel = (resp.modelId() != null && !resp.modelId().isBlank())
                ? resp.modelId() : (modelId == null ? "" : modelId);
        String via = "peer:" + peerName + (resp.via() != null && !resp.via().isBlank() ? "(" + resp.via() + ")" : "");
        if (chunkConsumer != null && pcm.length > 0) {
            chunkConsumer.accept(new AudioChunkFrame(pcm, sr, channels, format, resolvedModel, via, 0, 1, true));
        }
        return new SynthesizedAudio(pcm, sr, channels, format, resolvedModel, via);
    }

    /** Synthesize speech against a running Model Staging HTTP server's /v1/audio/speech endpoint. */
    public static SynthesizedAudio synthesizeViaStaging(
            String stagingBaseUrl,
            AudioRequest request,
            Duration timeout,
            Consumer<AudioChunkFrame> chunkConsumer) throws IOException, InterruptedException {
        if (stagingBaseUrl == null || stagingBaseUrl.isBlank()) {
            throw new IOException("No Kompile Model Staging URL configured.");
        }
        String base = stripTrailingSlash(stagingBaseUrl.trim());
        URI uri = URI.create(base + "/v1/audio/speech");
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("stagingUrl must use http or https: " + base);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", request.text());
        body.put("response_format", "pcm");
        body.put("stream", true);
        if (request.model() != null && !request.model().isBlank()) {
            body.put("model", request.model().trim());
        }
        if (request.voice() != null && !request.voice().isBlank()) {
            body.put("voice", request.voice().trim());
        }
        if (request.language() != null && !request.language().isBlank()) {
            body.put("language", request.language().trim());
        }
        if (request.speed() != null) {
            body.put("speed", request.speed());
        }
        if (request.sampleRate() != null) {
            body.put("sample_rate", request.sampleRate());
        }
        if (request.isPhonemes() != null) {
            body.put("is_phonemes", request.isPhonemes());
        }

        HttpRequest httpReq = HttpRequest.newBuilder(uri)
                .timeout(timeout != null ? timeout : DEFAULT_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> resp = HTTP.send(httpReq, HttpResponse.BodyHandlers.ofInputStream());
        int status = resp.statusCode();
        try (InputStream in = resp.body()) {
            if (status < 200 || status >= 300) {
                String errBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                String detail = extractErrorMessage(errBody);
                throw new IOException(detail.isEmpty()
                        ? "Model Staging returned HTTP " + status + " for audio synthesis"
                        : detail);
            }
            int sampleRate = parsePositiveInt(resp.headers().firstValue("X-Audio-Sample-Rate").orElse(""), 24_000);
            int channels = parsePositiveInt(resp.headers().firstValue("X-Audio-Channels").orElse(""), 1);
            String format = resp.headers().firstValue("X-Audio-Format").orElse("pcm_s16le");
            String modelId = resp.headers().firstValue("X-Model-Id")
                    .orElse(request.model() == null ? "" : request.model().trim());

            ByteArrayOutputStream collected = new ByteArrayOutputStream();
            byte[] buf = new byte[STREAM_BUFFER_BYTES];
            int idx = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n == 0) continue;
                byte[] slice = new byte[n];
                System.arraycopy(buf, 0, slice, 0, n);
                collected.write(slice);
                if (chunkConsumer != null) {
                    chunkConsumer.accept(new AudioChunkFrame(
                            slice, sampleRate, channels, format, modelId, "staging", idx++, 0, false));
                }
            }
            return new SynthesizedAudio(collected.toByteArray(), sampleRate, channels, format, modelId, "staging");
        }
    }

    /**
     * Resolve a local Piper or Kokoro model from {@code ~/.kompile/models/registry.json},
     * {@code <installRoot>/models/registry.json}, or local model directories.
     */
    public static Optional<ResolvedLocalAudioModel> resolveLocalAudioModel(
            Path kompileHome,
            Path installRoot,
            String requestedModelId) {
        String cleanId = requestedModelId == null ? "" : requestedModelId.trim();
        List<Path> modelRoots = new ArrayList<>();
        if (kompileHome != null) {
            modelRoots.add(kompileHome.resolve("models").toAbsolutePath().normalize());
        }
        if (installRoot != null) {
            Path installModels = installRoot.resolve("models").toAbsolutePath().normalize();
            if (!modelRoots.contains(installModels)) {
                modelRoots.add(installModels);
            }
        }

        // 1. Check registry.json in each model root
        ResolvedLocalAudioModel activeFallback = null;
        ResolvedLocalAudioModel firstFallback = null;
        for (Path modelsRoot : modelRoots) {
            Path registryFile = modelsRoot.resolve("registry.json");
            if (!Files.isRegularFile(registryFile)) {
                continue;
            }
            try {
                JsonNode root = MAPPER.readTree(Files.readString(registryFile, StandardCharsets.UTF_8));
                JsonNode modelsNode = root.path("models");
                if (!modelsNode.isObject()) {
                    continue;
                }
                var fields = modelsNode.fields();
                while (fields.hasNext()) {
                    var entry = fields.next();
                    String id = entry.getKey();
                    JsonNode node = entry.getValue();
                    ResolvedLocalAudioModel candidate = parseRegistryEntry(modelsRoot, id, node);
                    if (candidate == null) {
                        continue;
                    }
                    if (!cleanId.isEmpty() && id.equalsIgnoreCase(cleanId)) {
                        return Optional.of(candidate);
                    }
                    if (firstFallback == null) {
                        firstFallback = candidate;
                    }
                    String status = node.path("status").asText("");
                    if ("ACTIVE".equalsIgnoreCase(status) && activeFallback == null) {
                        activeFallback = candidate;
                    }
                }
            } catch (Exception ignored) {
                // Resilient to malformed or unreadable registry files
            }
        }

        // 2. Direct directory scan under ~/.kompile/models/<id>, audio-synthesis/<id>, or explicit local file/dir path
        if (!cleanId.isEmpty()) {
            Path direct = Path.of(cleanId);
            if (direct.isAbsolute() && Files.exists(direct)) {
                Optional<ResolvedLocalAudioModel> fromPath = resolveFromDirectoryOrFile(cleanId, direct);
                if (fromPath.isPresent()) {
                    return fromPath;
                }
            }
            String sanitizedId = cleanId.replace('/', '_');
            for (Path modelsRoot : modelRoots) {
                List<Path> candidates = new ArrayList<>();
                candidates.add(modelsRoot.resolve("audio-synthesis").resolve(cleanId));
                if (!sanitizedId.equals(cleanId)) {
                    candidates.add(modelsRoot.resolve("audio-synthesis").resolve(sanitizedId));
                }
                candidates.add(modelsRoot.resolve(cleanId));
                if (!sanitizedId.equals(cleanId)) {
                    candidates.add(modelsRoot.resolve(sanitizedId));
                }
                candidates.add(modelsRoot.resolve("pipelines").resolve(cleanId));
                for (Path candidateDir : candidates) {
                    if (Files.exists(candidateDir)) {
                        Optional<ResolvedLocalAudioModel> fromDir = resolveFromDirectoryOrFile(cleanId, candidateDir);
                        if (fromDir.isPresent()) {
                            return fromDir;
                        }
                    }
                }
            }
            // Case-insensitive match against discovered local audio-synthesis directory models
            for (ResolvedLocalAudioModel candidate : listLocalAudioModels(kompileHome, installRoot)) {
                if (candidate.modelId().equalsIgnoreCase(cleanId)
                        || candidate.modelId().equalsIgnoreCase(sanitizedId)) {
                    return Optional.of(candidate);
                }
            }
            return Optional.empty();
        }

        if (activeFallback != null) {
            return Optional.of(activeFallback);
        }
        if (firstFallback != null) {
            return Optional.of(firstFallback);
        }
        List<ResolvedLocalAudioModel> scanned = listLocalAudioModels(kompileHome, installRoot);
        return scanned.isEmpty() ? Optional.empty() : Optional.of(scanned.get(0));
    }

    /** Discover all locally registered or downloaded audio_synthesis models (pure JSON + directory scan, zero ML deps). */
    public static List<ResolvedLocalAudioModel> listLocalAudioModels(Path kompileHome, Path installRoot) {
        Map<String, ResolvedLocalAudioModel> byId = new LinkedHashMap<>();
        List<Path> modelRoots = new ArrayList<>();
        if (kompileHome != null) {
            modelRoots.add(kompileHome.resolve("models").toAbsolutePath().normalize());
        }
        if (installRoot != null) {
            Path installModels = installRoot.resolve("models").toAbsolutePath().normalize();
            if (!modelRoots.contains(installModels)) {
                modelRoots.add(installModels);
            }
        }
        for (Path modelsRoot : modelRoots) {
            Path registryFile = modelsRoot.resolve("registry.json");
            if (Files.isRegularFile(registryFile)) {
                try {
                    JsonNode root = MAPPER.readTree(Files.readString(registryFile, StandardCharsets.UTF_8));
                    JsonNode modelsNode = root.path("models");
                    if (modelsNode.isObject()) {
                        var fields = modelsNode.fields();
                        while (fields.hasNext()) {
                            var entry = fields.next();
                            ResolvedLocalAudioModel candidate = parseRegistryEntry(modelsRoot, entry.getKey(), entry.getValue());
                            if (candidate != null) {
                                byId.putIfAbsent(candidate.modelId().toLowerCase(Locale.ROOT), candidate);
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // Keep listing resilient
                }
            }
            // Also scan ~/.kompile/models/audio-synthesis/* (Piper, Kokoro, ZONOS3-Small)
            Path synthDir = modelsRoot.resolve("audio-synthesis");
            if (Files.isDirectory(synthDir)) {
                try (Stream<Path> children = Files.list(synthDir)) {
                    children.sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .forEach(child -> {
                                String id = child.getFileName().toString();
                                resolveFromDirectoryOrFile(id, child).ifPresent(resolved ->
                                        byId.putIfAbsent(resolved.modelId().toLowerCase(Locale.ROOT), resolved));
                            });
                } catch (IOException ignored) {
                    // Keep listing resilient
                }
            }
        }
        return List.copyOf(byId.values());
    }

    static boolean isStagingReachable(String stagingUrl) {
        if (stagingUrl == null || stagingUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(stripTrailingSlash(stagingUrl) + "/api/staging/models");
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMillis(1200))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<Void> resp = HTTP.send(req, HttpResponse.BodyHandlers.discarding());
            int code = resp.statusCode();
            return (code >= 200 && code < 300) || code == 401 || code == 403 || code == 404;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static PeerModelClient.PeerModelSpec resolvePeerTarget(Path kompileHome, AudioRequest request) {
        if (request.peer() != null && !request.peer().isBlank()) {
            String p = request.peer().trim();
            String m = request.model() == null ? "" : request.model().trim();
            if (m.startsWith(p + "/")) {
                m = m.substring(p.length() + 1);
            }
            return new PeerModelClient.PeerModelSpec(p, m);
        }
        if (request.stagingUrl() != null && request.stagingUrl().trim().startsWith("peer://")) {
            String raw = request.stagingUrl().trim().substring("peer://".length());
            int slash = raw.indexOf('/');
            String peer = (slash >= 0 ? raw.substring(0, slash) : raw).trim();
            if (!peer.isEmpty()) {
                String m = request.model() == null ? "" : request.model().trim();
                if (m.startsWith(peer + "/")) {
                    m = m.substring(peer.length() + 1);
                }
                return new PeerModelClient.PeerModelSpec(peer, m);
            }
        }
        // Only treat "<prefix>/<rest>" as a peer target when <prefix> is a real registered peer
        // (avoids confusing HuggingFace repo IDs like "onnx-community/Kokoro-82M-v1.0-ONNX").
        String model = request.model() == null ? "" : request.model().trim();
        int slash = model.indexOf('/');
        if (slash > 0 && slash < model.length() - 1 && kompileHome != null) {
            String candidatePeer = model.substring(0, slash).trim();
            String rest = model.substring(slash + 1).trim();
            try {
                SyncPeerStore store = new SyncPeerStore(kompileHome);
                if (store.loadPeer(candidatePeer).isPresent()) {
                    return new PeerModelClient.PeerModelSpec(candidatePeer, rest);
                }
            } catch (Exception ignored) {
                // Ignore peer lookup errors
            }
        }
        return null;
    }

    private static ResolvedLocalAudioModel parseRegistryEntry(Path modelsRoot, String modelId, JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String type = node.path("type").asText("").trim().toLowerCase(Locale.ROOT);
        JsonNode audioCfg = node.get("audioSynthesis");
        String backend = audioCfg != null && audioCfg.isObject()
                ? audioCfg.path("backend").asText("").trim().toLowerCase(Locale.ROOT)
                : "";
        String lowerId = modelId.toLowerCase(Locale.ROOT);
        boolean isAudio = "audio_synthesis".equals(type)
                || "audio-synthesis".equals(type)
                || (audioCfg != null && audioCfg.isObject())
                || backend.contains("kokoro")
                || backend.contains("piper")
                || backend.contains("zonos")
                || lowerId.contains("kokoro")
                || lowerId.contains("piper")
                || lowerId.contains("zonos");
        if (!isAudio) {
            return null;
        }

        String relPath = node.path("path").asText("").trim();
        Path modelDir = relPath.isEmpty()
                ? modelsRoot.resolve(modelId).normalize()
                : (Path.of(relPath).isAbsolute() ? Path.of(relPath).normalize() : modelsRoot.resolve(relPath).normalize());
        Path zonosDir = resolveZonos3Dir(modelDir);
        if (zonosDir != null || backend.contains("zonos") || lowerId.contains("zonos")) {
            Path effectiveZonosDir = zonosDir != null ? zonosDir : modelDir;
            if (!Files.isDirectory(effectiveZonosDir)) {
                return null;
            }
            int sampleRate = audioCfg != null && audioCfg.has("sample_rate_hz")
                    ? audioCfg.path("sample_rate_hz").asInt(44_100)
                    : 44_100;
            String defaultVoice = audioCfg != null ? audioCfg.path("voice").asText("").trim() : "";
            return new ResolvedLocalAudioModel(
                    modelId, "zonos3_tts", effectiveZonosDir, null, null, sampleRate, defaultVoice, "registry");
        }
        String modelFileName = node.path("modelFile").asText("").trim();
        Path modelFile = modelFileName.isEmpty()
                ? findPrimaryOnnxFile(modelDir).orElse(null)
                : (Path.of(modelFileName).isAbsolute() ? Path.of(modelFileName).normalize() : modelDir.resolve(modelFileName).normalize());
        if (modelFile == null || !Files.isRegularFile(modelFile)) {
            return null;
        }

        String effectiveBackend = inferBackend(backend, modelId, modelFile);
        Path voicesPath = resolveCompanionPath(modelDir,
                audioCfg != null ? audioCfg.path("voices_file").asText("") : "",
                List.of("voices", "voices-v1.0.bin", "voices.bin"));
        Path configPath = resolveCompanionPath(modelDir,
                audioCfg != null ? audioCfg.path("config_file").asText("") : "",
                List.of(modelFile.getFileName().toString() + ".json", "config.json"));
        int defaultSr = "piper_tts".equals(effectiveBackend) ? 22_050 : 24_000;
        int sampleRate = audioCfg != null && audioCfg.has("sample_rate_hz")
                ? audioCfg.path("sample_rate_hz").asInt(defaultSr)
                : defaultSr;
        String defaultVoice = audioCfg != null ? audioCfg.path("voice").asText("").trim() : "";
        if (defaultVoice.isEmpty() && "kokoro_tts".equals(effectiveBackend)) {
            defaultVoice = "af_heart";
        }
        return new ResolvedLocalAudioModel(
                modelId, effectiveBackend, modelFile, voicesPath, configPath, sampleRate, defaultVoice, "registry");
    }

    private static Optional<ResolvedLocalAudioModel> resolveFromDirectoryOrFile(String modelId, Path path) {
        if (Files.isDirectory(path)) {
            Path zonosDir = resolveZonos3Dir(path.toAbsolutePath().normalize());
            if (zonosDir != null) {
                return Optional.of(new ResolvedLocalAudioModel(
                        modelId, "zonos3_tts", zonosDir, null, null, 44_100, "", "local-dir"));
            }
        }
        Path modelFile;
        Path dir;
        if (Files.isRegularFile(path)) {
            modelFile = path.toAbsolutePath().normalize();
            dir = modelFile.getParent();
        } else if (Files.isDirectory(path)) {
            dir = path.toAbsolutePath().normalize();
            modelFile = findPrimaryOnnxFile(dir).orElse(null);
        } else {
            return Optional.empty();
        }
        if (modelFile == null || !Files.isRegularFile(modelFile) || dir == null) {
            return Optional.empty();
        }
        String backend = inferBackend("", modelId, modelFile);
        Path voicesPath = resolveCompanionPath(dir, "", List.of("voices", "voices-v1.0.bin", "voices.bin"));
        Path configPath = resolveCompanionPath(dir, "",
                List.of(modelFile.getFileName().toString() + ".json", "config.json"));
        int sr = "piper_tts".equals(backend) ? 22_050 : 24_000;
        String defaultVoice = "kokoro_tts".equals(backend) ? "af_heart" : "";
        return Optional.of(new ResolvedLocalAudioModel(
                modelId, backend, modelFile, voicesPath, configPath, sr, defaultVoice, "local-dir"));
    }

    static Path resolveZonos3Dir(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        if (hasZonos3Files(dir)) {
            return dir;
        }
        Path nested = dir.resolve("zonos3");
        if (Files.isDirectory(nested) && hasZonos3Files(nested)) {
            return nested;
        }
        return null;
    }

    private static boolean hasZonos3Files(Path dir) {
        return Files.isRegularFile(dir.resolve("lm_dense.safetensors"))
                || Files.isRegularFile(dir.resolve("lm_nvfp4.safetensors"))
                || Files.isRegularFile(dir.resolve("codec_decoder.safetensors"));
    }

    private static Optional<Path> findPrimaryOnnxFile(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return Optional.empty();
        }
        try (Stream<Path> walk = Files.walk(dir, 2)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return name.endsWith(".onnx") || name.endsWith(".sd") || name.endsWith(".sdz");
                    })
                    .min(Comparator.comparing(p -> p.getFileName().toString().length()));
        } catch (IOException ignored) {
            return Optional.empty();
        }
    }

    private static Path resolveCompanionPath(Path dir, String explicit, List<String> candidates) {
        if (dir == null) {
            return null;
        }
        if (explicit != null && !explicit.isBlank()) {
            Path p = Path.of(explicit.trim());
            Path resolved = p.isAbsolute() ? p.normalize() : dir.resolve(p).normalize();
            if (Files.exists(resolved)) {
                return resolved;
            }
        }
        for (String name : candidates) {
            Path candidate = dir.resolve(name).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static String inferBackend(String explicitBackend, String modelId, Path modelFile) {
        String lowerExplicit = explicitBackend == null ? "" : explicitBackend.toLowerCase(Locale.ROOT);
        if (lowerExplicit.contains("piper")) {
            return "piper_tts";
        }
        if (lowerExplicit.contains("kokoro")) {
            return "kokoro_tts";
        }
        String combined = (modelId + " " + (modelFile != null ? modelFile.getFileName().toString() : ""))
                .toLowerCase(Locale.ROOT);
        if (combined.contains("piper") || combined.contains("vits")
                || (modelFile != null && Files.isRegularFile(Path.of(modelFile.toString() + ".json")))) {
            return "piper_tts";
        }
        return "kokoro_tts";
    }

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "auto";
        }
        String m = raw.trim().toLowerCase(Locale.ROOT);
        return switch (m) {
            case "auto", "local", "peer", "staging" -> m;
            default -> throw new IllegalArgumentException(
                    "executionMode must be 'auto', 'local', 'peer', or 'staging' (got: " + raw + ")");
        };
    }

    private static String buildMissingLocalModelMessage(String requestedModelId) {
        if (requestedModelId != null && !requestedModelId.isBlank()) {
            return "Local Piper/Kokoro model '" + requestedModelId + "' is not downloaded in ~/.kompile/models. "
                    + "Download it with 'kompile-model download --model-id " + requestedModelId
                    + "' (or install it from Sources -> Local Models).";
        }
        return "No local Piper or Kokoro audio model is installed in ~/.kompile/models. "
                + "Download one with 'kompile-model download --model-id kokoro-82m-v1.0-int8' "
                + "or 'kompile-model download --model-id piper-en-us-lessac-medium'.";
    }

    private static String extractErrorMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (node.path("error").isObject() && node.path("error").has("message")) {
                return node.path("error").path("message").asText("");
            }
            if (node.has("error") && node.path("error").isTextual()) {
                return node.path("error").asText("");
            }
            if (node.has("message") && node.path("message").isTextual()) {
                return node.path("message").asText("");
            }
        } catch (Exception ignored) {
            // plain text response
        }
        return raw.trim();
    }

    private static int parsePositiveInt(String raw, int fallback) {
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static String stripTrailingSlash(String url) {
        String s = url;
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /**
     * Isolated bridge referencing {@code kompile-pipeline-serving} types so the outer
     * {@link LocalAudioSynthesisService} class loads cleanly on a slim {@code cli-harness}
     * without {@code local-runtime} installed (e.g. when relaying to a paired peer).
     */
    private static final class PipelineAudioBridge {
        static SynthesizedAudio synthesize(
                ResolvedLocalAudioModel model,
                AudioRequest request,
                Duration timeout,
                Consumer<AudioChunkFrame> chunkConsumer) throws Exception {
            Map<String, Object> extraParams = new LinkedHashMap<>();
            if (request.sampleRate() != null && request.sampleRate() > 0) {
                extraParams.put("targetSampleRateHz", request.sampleRate());
            } else if (model.sampleRateHz() > 0) {
                extraParams.put("sampleRateHz", model.sampleRateHz());
            }
            String voice = (request.voice() != null && !request.voice().isBlank())
                    ? request.voice().trim() : model.defaultVoice();
            if (voice != null && !voice.isBlank()) {
                extraParams.put("voice", voice);
            }
            if (request.language() != null && !request.language().isBlank()) {
                extraParams.put("language", request.language().trim());
            }
            if (request.speed() != null) {
                extraParams.put("speed", request.speed());
            }
            if (request.isPhonemes() != null) {
                extraParams.put("isPhonemes", request.isPhonemes());
            }

            String pipelineId = "local-audio-" + model.modelId().replaceAll("[^A-Za-z0-9._-]", "_");
            UnifiedPipelineDefinition definition;
            if ("zonos3_tts".equals(model.backend())) {
                definition = AudioPipelineDefinitionSupport.zonos3Streaming(
                        pipelineId,
                        model.modelPath().toString(),
                        extraParams);
            } else if ("piper_tts".equals(model.backend())) {
                definition = AudioPipelineDefinitionSupport.piperStreaming(
                        pipelineId,
                        model.modelPath().toString(),
                        model.configPath() != null ? model.configPath().toString() : null,
                        extraParams);
            } else {
                definition = AudioPipelineDefinitionSupport.kokoroStreaming(
                        pipelineId,
                        model.modelPath().toString(),
                        model.voicesPath() != null ? model.voicesPath().toString() : null,
                        extraParams);
            }

            Map<String, Object> input = new LinkedHashMap<>();
            input.put("text", request.text());
            if (voice != null && !voice.isBlank()) {
                input.put("voice", voice);
            }
            if (request.language() != null && !request.language().isBlank()) {
                input.put("language", request.language().trim());
            }
            if (request.speed() != null) {
                input.put("speed", request.speed());
            }
            if (request.sampleRate() != null && request.sampleRate() > 0) {
                input.put("targetSampleRateHz", request.sampleRate());
            }
            if (request.isPhonemes() != null) {
                input.put("isPhonemes", request.isPhonemes());
            }

            ByteArrayOutputStream collected = new ByteArrayOutputStream();
            AtomicInteger effectiveSampleRate = new AtomicInteger(
                    request.sampleRate() != null && request.sampleRate() > 0
                            ? request.sampleRate() : model.sampleRateHz());
            AtomicInteger effectiveChannels = new AtomicInteger(1);

            try (PipelineRuntimeSupervisor.Lease lease = PipelineRuntimeSupervisor.acquire(definition, timeout)) {
                lease.streamAudio(input, timeout, (AudioStreamChunk chunk) -> {
                    byte[] pcm = chunk.pcm16Le();
                    if (pcm.length == 0) {
                        return;
                    }
                    if (chunk.sampleRateHz() > 0) {
                        effectiveSampleRate.set(chunk.sampleRateHz());
                    }
                    if (chunk.channels() > 0) {
                        effectiveChannels.set(chunk.channels());
                    }
                    try {
                        collected.write(pcm);
                    } catch (IOException ignored) {
                    }
                    if (chunkConsumer != null) {
                        chunkConsumer.accept(new AudioChunkFrame(
                                pcm,
                                effectiveSampleRate.get(),
                                effectiveChannels.get(),
                                chunk.sampleFormat(),
                                model.modelId(),
                                "local-runtime",
                                chunk.chunkIndex(),
                                chunk.totalChunks(),
                                chunk.finalChunk()));
                    }
                }, null);
            }

            return new SynthesizedAudio(
                    collected.toByteArray(),
                    effectiveSampleRate.get(),
                    effectiveChannels.get(),
                    "pcm_s16le",
                    model.modelId(),
                    "local-runtime");
        }
    }
}
