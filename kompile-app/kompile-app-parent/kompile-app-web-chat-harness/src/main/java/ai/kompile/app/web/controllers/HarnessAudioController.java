/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.app.web.controllers;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.routing.CompanionModuleDetector;
import ai.kompile.cli.common.util.KompileCliLauncher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Slim real-time audio synthesis proxy for the Kompile Web Chat Harness.
 *
 * <p>Forwards browser TTS streaming requests ({@code POST /api/agents/chat/audio/stream})
 * directly to the configured Model Staging service's OpenAI-compatible real-time
 * {@code /v1/audio/speech} endpoint without pulling any ML/ND4J dependencies into the
 * slim web harness. Also reports {@code local-runtime} readiness and Piper/Kokoro model
 * options via {@code GET /api/agents/chat/audio/status}.</p>
 */
@RestController
@RequestMapping("/api/agents/chat/audio")
public class HarnessAudioController {

    private static final Logger LOG = LoggerFactory.getLogger(HarnessAudioController.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int STREAM_BUFFER_BYTES = 4096;
    private static final Duration STATUS_PROBE_TIMEOUT = Duration.ofMillis(1500);
    private static final String INSTALL_LOCAL_RUNTIME_COMMAND = "kompile install local-runtime";
    private static final String SOURCES_LOCAL_RUNTIME_ROUTE = "/sources?tab=sources&kind=local-runtime";
    private static final List<String> KOKORO_VOICES = List.of(
            "af_heart", "af_bella", "am_adam", "am_michael", "bf_emma", "bm_george");

    private static final List<AudioModelOption> PRESET_MODELS = List.of(
            new AudioModelOption("kokoro-82m-v1.0-int8", "Kokoro-82M v1.0 (INT8, recommended)",
                    "kokoro", "af_heart", 24_000, false, true),
            new AudioModelOption("kokoro-82m-v1.0-fp16", "Kokoro-82M v1.0 (FP16)",
                    "kokoro", "af_heart", 24_000, false, true),
            new AudioModelOption("kokoro-82m-v1.0-fp32", "Kokoro-82M v1.0 (FP32)",
                    "kokoro", "af_heart", 24_000, false, true),
            new AudioModelOption("piper-en-us-lessac-medium", "Piper en-US Lessac (Medium)",
                    "piper", "", 22_050, false, true),
            new AudioModelOption("piper-en-us-amy-low", "Piper en-US Amy (Low, fast)",
                    "piper", "", 16_000, false, true),
            new AudioModelOption("piper-en-us-libritts-r-medium", "Piper en-US LibriTTS-R (Multi-speaker)",
                    "piper", "", 22_050, false, true),
            new AudioModelOption("Zyphra_ZONOS3-Small", "Zyphra ZONOS3-Small (44.1 kHz TTS + ASR)",
                    "zonos3", "", 44_100, false, true)
    );

    @FunctionalInterface
    interface CliAudioRunner {
        void run(List<String> cliArgs, String stdinText, Consumer<String> lineConsumer) throws IOException;
    }

    private final String stagingBaseUrl;
    private final String bearerToken;
    private final HttpClient httpClient;
    private final BooleanSupplier localRuntimeDetector;
    private final Path modelsRegistryFile;
    private final Path peersDir;
    private final CliAudioRunner cliAudioRunner;

    @Autowired
    public HarnessAudioController(
            @Value("${kompile.staging.url:${KOMPILE_STAGING_URL:http://localhost:8090}}") String stagingBaseUrl,
            @Value("${kompile.staging.artifact-transfer-token:}") String bearerToken) {
        this(stagingBaseUrl, bearerToken, HarnessAudioController::detectLocalRuntimeInstalled,
                defaultModelsRegistryFile(), defaultPeersDir(), HarnessAudioController::executeCliAudio);
    }

    HarnessAudioController(
            String stagingBaseUrl,
            String bearerToken,
            BooleanSupplier localRuntimeDetector,
            Path modelsRegistryFile) {
        this(stagingBaseUrl, bearerToken, localRuntimeDetector, modelsRegistryFile,
                null, HarnessAudioController::executeCliAudio);
    }

    HarnessAudioController(
            String stagingBaseUrl,
            String bearerToken,
            BooleanSupplier localRuntimeDetector,
            Path modelsRegistryFile,
            Path peersDir,
            CliAudioRunner cliAudioRunner) {
        this.stagingBaseUrl = normalizeBaseUrl(stagingBaseUrl);
        this.bearerToken = bearerToken == null ? "" : bearerToken.trim();
        this.localRuntimeDetector = localRuntimeDetector != null
                ? localRuntimeDetector
                : HarnessAudioController::detectLocalRuntimeInstalled;
        this.modelsRegistryFile = modelsRegistryFile;
        this.peersDir = peersDir;
        this.cliAudioRunner = cliAudioRunner != null ? cliAudioRunner : HarnessAudioController::executeCliAudio;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        boolean localRuntimeInstalled = localRuntimeDetector.getAsBoolean();
        StagingProbeResult probe = probeStaging();
        List<AudioModelOption> models = mergeModelOptions(probe.models(), readLocalAudioModels());
        List<TranscriptionModelOption> transcriptionModels = readLocalTranscriptionModels();
        List<AudioPeerOption> peers = readConfiguredPeers();
        boolean peerAvailable = !peers.isEmpty();
        boolean ready = probe.reachable() || localRuntimeInstalled || peerAvailable;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", !stagingBaseUrl.isBlank() || localRuntimeInstalled || peerAvailable);
        out.put("stagingUrl", stagingBaseUrl);
        out.put("streamPath", "/api/agents/chat/audio/stream");
        out.put("transcriptionPath", "/api/agents/chat/audio/transcribe");
        out.put("formats", List.of("pcm", "sse"));
        out.put("executionModes", List.of("auto", "local", "peer", "staging"));
        out.put("requiresLocalRuntime", true);
        out.put("localRuntimeInstalled", localRuntimeInstalled);
        out.put("stagingReachable", probe.reachable());
        out.put("peerAvailable", peerAvailable);
        out.put("peers", peers);
        out.put("ready", ready);
        out.put("installCommand", INSTALL_LOCAL_RUNTIME_COMMAND);
        out.put("sourcesRoute", SOURCES_LOCAL_RUNTIME_ROUTE);
        out.put("setupMessage", buildSetupMessage(localRuntimeInstalled, probe.reachable(), peerAvailable));
        out.put("engines", List.of("kokoro", "piper", "zonos3"));
        out.put("sttEngines", List.of("whisper", "parakeet", "conformer", "moonshine", "zonos3"));
        out.put("kokoroVoices", KOKORO_VOICES);
        out.put("models", models);
        out.put("transcriptionModels", transcriptionModels);
        return out;
    }

    /**
     * Transcribe uploaded audio (WAV/PCM/etc.) via local {@code samediff-audio} ({@code kompile audio transcribe})
     * or Model Staging ({@code /api/audio/transcribe}). Supports Whisper ONNX, NVIDIA Parakeet TDT,
     * Conformer/Wav2Vec2/HuBERT/SenseVoice CTC, Moonshine, and Zyphra ZONOS3-Small.
     */
    @PostMapping(value = "/transcribe", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> transcribeMultipart(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "model", required = false) String model,
            @RequestParam(value = "executionMode", required = false) String executionMode,
            @RequestParam(value = "stagingUrl", required = false) String stagingUrl) throws IOException {
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "file must not be empty"));
        }
        return handleTranscribe(file.getBytes(), file.getOriginalFilename(), model, executionMode, stagingUrl);
    }

    @PostMapping(value = "/transcribe", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> transcribeJson(@RequestBody AudioTranscribeRequest request) {
        if (request == null || request.audioBase64() == null || request.audioBase64().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "audioBase64 must not be blank"));
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(request.audioBase64().trim());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "Invalid base64 audio payload"));
        }
        if (bytes.length == 0) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "Decoded audio payload is empty"));
        }
        return handleTranscribe(bytes, request.filename(), request.model(), request.executionMode(), request.stagingUrl());
    }

    private ResponseEntity<Map<String, Object>> handleTranscribe(
            byte[] audioBytes,
            String filename,
            String model,
            String rawExecutionMode,
            String stagingUrlOverride) {
        String executionMode = normalizeExecutionMode(rawExecutionMode);
        if (executionMode == null || "peer".equals(executionMode)) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false,
                    "error", "executionMode for transcription must be 'auto', 'local', or 'staging'"));
        }
        boolean localRuntimeInstalled = localRuntimeDetector.getAsBoolean();
        boolean hasExplicitStaging = stagingUrlOverride != null && !stagingUrlOverride.isBlank()
                && !stagingUrlOverride.trim().startsWith("peer://");

        boolean useStaging = "staging".equals(executionMode)
                || ("auto".equals(executionMode) && (hasExplicitStaging || (!localRuntimeInstalled && isStagingReachableQuick())));
        if (useStaging) {
            return transcribeViaStaging(audioBytes, filename, model, stagingUrlOverride);
        }
        if (!localRuntimeInstalled) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                    "ok", false,
                    "error", "Local speech transcription requires Kompile local-runtime "
                            + "(run '" + INSTALL_LOCAL_RUNTIME_COMMAND + "')."));
        }
        return transcribeViaCli(audioBytes, filename, model);
    }

    private ResponseEntity<Map<String, Object>> transcribeViaCli(
            byte[] audioBytes,
            String filename,
            String model) {
        String ext = ".wav";
        if (filename != null) {
            int dot = filename.lastIndexOf('.');
            if (dot >= 0 && dot < filename.length() - 1) {
                String candidate = filename.substring(dot).replaceAll("[^A-Za-z0-9.]", "");
                if (candidate.length() >= 2 && candidate.length() <= 8) {
                    ext = candidate;
                }
            }
        }
        Path tmpFile = null;
        try {
            tmpFile = Files.createTempFile("kompile-harness-stt-", ext);
            Files.write(tmpFile, audioBytes);

            List<String> args = new ArrayList<>();
            args.add("audio");
            args.add("transcribe");
            args.add(tmpFile.toString());
            args.add("--json");
            if (model != null && !model.isBlank()) {
                args.add("--model");
                args.add(model.trim());
            }

            List<String> outLines = new ArrayList<>();
            cliAudioRunner.run(args, "", outLines::add);

            JsonNode parsed = extractJsonObject(outLines);
            if (parsed == null || !parsed.isObject()) {
                return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of(
                        "ok", false,
                        "error", "Transcription CLI produced no valid JSON response"));
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> body = JSON.convertValue(parsed, LinkedHashMap.class);
            boolean ok = parsed.path("ok").asBoolean(false);
            return ok
                    ? ResponseEntity.ok(body)
                    : ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(body);
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of(
                    "ok", false,
                    "error", e.getMessage() != null ? e.getMessage() : "Local transcription failed"));
        } finally {
            if (tmpFile != null) {
                try {
                    Files.deleteIfExists(tmpFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private ResponseEntity<Map<String, Object>> transcribeViaStaging(
            byte[] audioBytes,
            String filename,
            String model,
            String stagingUrlOverride) {
        String effectiveBase = (stagingUrlOverride != null && !stagingUrlOverride.isBlank())
                ? normalizeBaseUrl(stagingUrlOverride)
                : stagingBaseUrl;
        if (effectiveBase.isBlank()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                    "ok", false,
                    "error", "No Kompile Model Staging URL configured for audio transcription"));
        }
        String safeName = (filename != null && !filename.isBlank())
                ? filename.replaceAll("[^A-Za-z0-9._-]", "_")
                : "audio.wav";
        String boundary = "----KompileAudioBoundary" + System.nanoTime();
        try {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            if (model != null && !model.isBlank()) {
                baos.write(("--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"model\"\r\n\r\n"
                        + model.trim() + "\r\n").getBytes(StandardCharsets.UTF_8));
            }
            baos.write(("--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"" + safeName + "\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            baos.write(audioBytes);
            baos.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(effectiveBase + "/api/audio/transcribe"))
                    .timeout(Duration.ofSeconds(180))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(baos.toByteArray()));
            if (!bearerToken.isBlank()) {
                req.header("Authorization", "Bearer " + bearerToken);
            }
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode node = JSON.readTree(resp.body());
            @SuppressWarnings("unchecked")
            Map<String, Object> body = node.isObject()
                    ? JSON.convertValue(node, LinkedHashMap.class)
                    : Map.of("ok", resp.statusCode() >= 200 && resp.statusCode() < 300, "raw", resp.body());
            return ResponseEntity.status(resp.statusCode()).body(body);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of(
                    "ok", false, "error", "Staging transcription interrupted"));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of(
                    "ok", false,
                    "error", "Could not reach Model Staging transcription endpoint at " + effectiveBase
                            + ": " + (e.getMessage() != null ? e.getMessage() : e.toString())));
        }
    }

    private static JsonNode extractJsonObject(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return null;
        }
        String joined = String.join("\n", lines).trim();
        // Fast path: whole stdout is a single JSON object
        if (joined.startsWith("{")) {
            try {
                return JSON.readTree(joined);
            } catch (Exception ignored) {
            }
        }
        // Tolerate leading/trailing ND4J/SLF4J startup or shutdown log lines around the JSON block
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            if (trimmed.startsWith("{")) {
                String tail = String.join("\n", lines.subList(i, lines.size())).trim();
                int lastClose = tail.lastIndexOf('}');
                if (lastClose > 0) {
                    try {
                        return JSON.readTree(tail.substring(0, lastClose + 1));
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return null;
    }

    /**
     * Stream real-time synthesized audio to the browser across local ({@code local-runtime}),
     * paired Kompile peer ({@code mTLS model_audio}), or Model Staging ({@code /v1/audio/speech}).
     *
     * <p>Streams chunked raw 16-bit signed LE mono PCM ({@code format="pcm"}, default) or
     * Server-Sent Events ({@code format="sse"}), flushing every chunk immediately and closing
     * the upstream connection as soon as the browser disconnects.</p>
     */
    @PostMapping("/stream")
    public void stream(@RequestBody AudioStreamRequest request, HttpServletResponse response) throws IOException {
        if (request == null || request.text() == null || request.text().isBlank()) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, "text must not be blank");
            return;
        }
        String format = (request.format() == null || request.format().isBlank())
                ? "pcm" : request.format().trim().toLowerCase(Locale.ROOT);
        if (!"pcm".equals(format) && !"sse".equals(format)) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, "format must be 'pcm' or 'sse'");
            return;
        }
        String executionMode = normalizeExecutionMode(request.executionMode());
        if (executionMode == null) {
            writeJsonError(response, HttpStatus.BAD_REQUEST,
                    "executionMode must be 'auto', 'local', 'peer', or 'staging'");
            return;
        }

        PeerTarget peerTarget = resolvePeerTarget(request);
        boolean localRuntimeInstalled = localRuntimeDetector.getAsBoolean();

        if ("peer".equals(executionMode)) {
            if (peerTarget == null || peerTarget.peer().isBlank()) {
                writeJsonError(response, HttpStatus.BAD_REQUEST,
                        "Peer voice playback requires specifying a paired peer name (or <peer>/<model> model ID).");
                return;
            }
            streamViaCli("peer", peerTarget.peer(), peerTarget.model(), request, format, response);
            return;
        }

        if ("local".equals(executionMode)) {
            if (!localRuntimeInstalled) {
                writeJsonError(response, HttpStatus.SERVICE_UNAVAILABLE,
                        "Local voice playback requires downloading and using Kompile local-runtime "
                                + "(run '" + INSTALL_LOCAL_RUNTIME_COMMAND
                                + "' or install local-runtime from Sources) plus a Piper or Kokoro model.");
                return;
            }
            streamViaCli("local", null, request.model(), request, format, response);
            return;
        }

        if ("staging".equals(executionMode)) {
            streamViaStaging(request, format, response, localRuntimeInstalled);
            return;
        }

        // Auto mode: explicit peer target -> healthy staging -> local-runtime -> actionable 503
        if (peerTarget != null && !peerTarget.peer().isBlank()) {
            streamViaCli("peer", peerTarget.peer(), peerTarget.model(), request, format, response);
            return;
        }
        boolean hasExplicitStagingOverride = request.stagingUrl() != null && !request.stagingUrl().isBlank()
                && !request.stagingUrl().trim().startsWith("peer://");
        if (hasExplicitStagingOverride || isStagingReachableQuick()) {
            streamViaStaging(request, format, response, localRuntimeInstalled);
            return;
        }
        if (localRuntimeInstalled) {
            streamViaCli("local", null, request.model(), request, format, response);
            return;
        }
        writeJsonError(response, HttpStatus.SERVICE_UNAVAILABLE,
                "Voice playback requires downloading and using Kompile local-runtime "
                        + "(run '" + INSTALL_LOCAL_RUNTIME_COMMAND
                        + "' or install local-runtime from Sources), running Model Staging "
                        + "with a Piper or Kokoro model, or selecting a paired Kompile peer.");
    }

    private void streamViaStaging(AudioStreamRequest request,
                                  String format,
                                  HttpServletResponse response,
                                  boolean localRuntimeInstalled) throws IOException {
        String effectiveBase = (request.stagingUrl() != null && !request.stagingUrl().isBlank())
                ? normalizeBaseUrl(request.stagingUrl())
                : stagingBaseUrl;
        if (effectiveBase.isBlank()) {
            writeJsonError(response, HttpStatus.SERVICE_UNAVAILABLE,
                    "No Kompile Model Staging URL configured for real-time audio");
            return;
        }

        Map<String, Object> upstreamPayload = new LinkedHashMap<>();
        upstreamPayload.put("input", request.text());
        if (request.model() != null && !request.model().isBlank()) {
            upstreamPayload.put("model", request.model());
        }
        if (request.voice() != null && !request.voice().isBlank()) {
            upstreamPayload.put("voice", request.voice());
        }
        if (request.language() != null && !request.language().isBlank()) {
            upstreamPayload.put("language", request.language());
        }
        if (request.speed() != null) {
            upstreamPayload.put("speed", request.speed());
        }
        if (request.sampleRate() != null) {
            upstreamPayload.put("sample_rate", request.sampleRate());
        }
        if (request.isPhonemes() != null) {
            upstreamPayload.put("is_phonemes", request.isPhonemes());
        }
        if ("sse".equals(format)) {
            upstreamPayload.put("stream_format", "sse");
        } else {
            upstreamPayload.put("response_format", "pcm");
            upstreamPayload.put("stream", true);
        }

        URI targetUri;
        try {
            targetUri = URI.create(effectiveBase + "/v1/audio/speech");
            String scheme = targetUri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                writeJsonError(response, HttpStatus.BAD_REQUEST, "stagingUrl must use http or https");
                return;
            }
        } catch (IllegalArgumentException invalid) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, "Invalid stagingUrl: " + effectiveBase);
            return;
        }

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(targetUri)
                .timeout(Duration.ofMinutes(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(upstreamPayload), StandardCharsets.UTF_8));
        if (!bearerToken.isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + bearerToken);
        }

        try {
            HttpResponse<InputStream> upstream = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = upstream.statusCode();
            try (InputStream in = upstream.body()) {
                if (status < 200 || status >= 300) {
                    byte[] errBody = in.readAllBytes();
                    response.setStatus(status);
                    response.setContentType(upstream.headers()
                            .firstValue("Content-Type").orElse(MediaType.APPLICATION_JSON_VALUE));
                    response.getOutputStream().write(errBody);
                    response.flushBuffer();
                    return;
                }

                response.setStatus(HttpStatus.OK.value());
                String contentType = upstream.headers().firstValue("Content-Type")
                        .orElse("sse".equals(format)
                                ? "text/event-stream; charset=UTF-8"
                                : "audio/pcm; rate=24000; channels=1; format=s16le");
                response.setContentType(contentType);
                response.setHeader("Cache-Control", "no-cache");
                response.setHeader("X-Accel-Buffering", "no");
                upstream.headers().firstValue("X-Audio-Sample-Rate")
                        .ifPresent(v -> response.setHeader("X-Audio-Sample-Rate", v));
                upstream.headers().firstValue("X-Audio-Channels")
                        .ifPresent(v -> response.setHeader("X-Audio-Channels", v));
                upstream.headers().firstValue("X-Audio-Format")
                        .ifPresent(v -> response.setHeader("X-Audio-Format", v));
                upstream.headers().firstValue("X-Model-Id")
                        .ifPresent(v -> response.setHeader("X-Model-Id", v));
                response.setHeader("X-Audio-Via", "staging");

                OutputStream out = response.getOutputStream();
                byte[] buf = new byte[STREAM_BUFFER_BYTES];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    out.flush();
                    response.flushBuffer();
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (!response.isCommitted()) {
                writeJsonError(response, HttpStatus.SERVICE_UNAVAILABLE, "Audio stream interrupted");
            }
        } catch (IOException io) {
            LOG.debug("Audio stream ended/failed against {}: {}", targetUri, io.getMessage());
            if (!response.isCommitted()) {
                boolean hasExplicitRemoteOverride = request.stagingUrl() != null && !request.stagingUrl().isBlank();
                if (!hasExplicitRemoteOverride && !localRuntimeInstalled) {
                    writeJsonError(response, HttpStatus.SERVICE_UNAVAILABLE,
                            "Voice playback requires downloading and using Kompile local-runtime "
                                    + "(run '" + INSTALL_LOCAL_RUNTIME_COMMAND
                                    + "' or install local-runtime from Sources) and running Model Staging "
                                    + "with a Piper or Kokoro model.");
                } else {
                    writeJsonError(response, HttpStatus.BAD_GATEWAY,
                            "Could not connect to Model Staging audio endpoint at " + effectiveBase
                                    + ". Ensure local-runtime and Model Staging are running with a Piper or Kokoro model.");
                }
            }
        }
    }

    private void streamViaCli(String mode,
                              String peerName,
                              String modelId,
                              AudioStreamRequest request,
                              String format,
                              HttpServletResponse response) throws IOException {
        List<String> args = new ArrayList<>();
        args.add("local-models");
        args.add("audio");
        args.add("--mode");
        args.add(mode);
        args.add("--text-stdin");
        args.add("--stream-ndjson");
        if (peerName != null && !peerName.isBlank()) {
            args.add("--peer");
            args.add(peerName.trim());
        }
        if (modelId != null && !modelId.isBlank()) {
            args.add("--model");
            args.add(modelId.trim());
        }
        if (request.voice() != null && !request.voice().isBlank()) {
            args.add("--voice");
            args.add(request.voice().trim());
        }
        if (request.language() != null && !request.language().isBlank()) {
            args.add("--language");
            args.add(request.language().trim());
        }
        if (request.speed() != null) {
            args.add("--speed");
            args.add(String.valueOf(request.speed()));
        }
        if (request.sampleRate() != null) {
            args.add("--sample-rate");
            args.add(String.valueOf(request.sampleRate()));
        }
        if (request.isPhonemes() != null) {
            args.add("--is-phonemes=" + request.isPhonemes());
        }

        AtomicBoolean headersWritten = new AtomicBoolean(false);
        AtomicInteger effectiveSampleRate = new AtomicInteger(
                request.sampleRate() != null && request.sampleRate() > 0 ? request.sampleRate() : 24_000);
        AtomicLong totalSamples = new AtomicLong(0L);
        AtomicReference<String> cliError = new AtomicReference<>("");
        AtomicReference<IOException> writeFailure = new AtomicReference<>();

        try {
            cliAudioRunner.run(args, request.text(), line -> {
                if (line == null || line.isBlank() || writeFailure.get() != null) {
                    return;
                }
                try {
                    JsonNode frame = JSON.readTree(line);
                    String type = frame.path("type").asText("");
                    if ("error".equals(type)) {
                        cliError.set(frame.path("error").asText("Audio synthesis failed"));
                        return;
                    }
                    if ("chunk".equals(type)) {
                        String b64 = frame.path("audioBase64").asText("");
                        byte[] pcm = b64.isEmpty() ? new byte[0] : Base64.getDecoder().decode(b64);
                        int sr = frame.path("sampleRateHz").asInt(effectiveSampleRate.get());
                        if (sr > 0) {
                            effectiveSampleRate.set(sr);
                        }
                        int channels = frame.path("channels").asInt(1);
                        String fmt = frame.path("format").asText("pcm_s16le");
                        String resolvedModel = frame.path("modelId").asText(modelId == null ? "" : modelId);
                        String via = frame.path("via").asText("peer".equals(mode) ? "peer:" + peerName : "local-runtime");
                        if (headersWritten.compareAndSet(false, true)) {
                            response.setStatus(HttpStatus.OK.value());
                            response.setContentType("sse".equals(format)
                                    ? "text/event-stream; charset=UTF-8"
                                    : "audio/pcm; rate=" + effectiveSampleRate.get() + "; channels=" + channels + "; format=s16le");
                            response.setHeader("Cache-Control", "no-cache");
                            response.setHeader("X-Accel-Buffering", "no");
                            response.setHeader("X-Audio-Sample-Rate", Integer.toString(effectiveSampleRate.get()));
                            response.setHeader("X-Audio-Channels", Integer.toString(channels));
                            response.setHeader("X-Audio-Format", fmt);
                            if (!resolvedModel.isBlank()) {
                                response.setHeader("X-Model-Id", resolvedModel);
                            }
                            if (!via.isBlank()) {
                                response.setHeader("X-Audio-Via", via);
                            }
                        }
                        if (pcm.length > 0) {
                            totalSamples.addAndGet(pcm.length / 2L);
                            OutputStream out = response.getOutputStream();
                            if ("sse".equals(format)) {
                                Map<String, Object> delta = new LinkedHashMap<>();
                                delta.put("type", "speech.audio.delta");
                                delta.put("audio", b64);
                                delta.put("sample_rate", effectiveSampleRate.get());
                                delta.put("chunk_index", frame.path("chunkIndex").asInt(0));
                                delta.put("total_chunks", frame.path("totalChunks").asInt(1));
                                String sse = "event:speech.audio.delta\ndata:" + JSON.writeValueAsString(delta) + "\n\n";
                                out.write(sse.getBytes(StandardCharsets.UTF_8));
                            } else {
                                out.write(pcm);
                            }
                            out.flush();
                            response.flushBuffer();
                        }
                    } else if ("done".equals(type) && "sse".equals(format) && headersWritten.get()) {
                        long samples = totalSamples.get();
                        int sr = effectiveSampleRate.get();
                        Map<String, Object> done = new LinkedHashMap<>();
                        done.put("type", "speech.audio.done");
                        done.put("sample_rate", sr);
                        done.put("total_samples", samples);
                        done.put("duration_ms", sr > 0 ? Math.round((samples * 1000.0d) / sr) : 0L);
                        String sse = "event:speech.audio.done\ndata:" + JSON.writeValueAsString(done) + "\n\n";
                        OutputStream out = response.getOutputStream();
                        out.write(sse.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        response.flushBuffer();
                    }
                } catch (IOException io) {
                    writeFailure.set(io);
                } catch (Exception ignored) {
                    // Ignore non-JSON diagnostic log lines on stdout
                }
            });
        } catch (IOException io) {
            if (cliError.get().isBlank()) {
                cliError.set(io.getMessage() == null ? "Audio synthesis failed" : io.getMessage());
            }
        }

        if (writeFailure.get() != null) {
            LOG.debug("Client disconnected during CLI audio stream: {}", writeFailure.get().getMessage());
            return;
        }
        if (!headersWritten.get()) {
            String err = cliError.get();
            if (err == null || err.isBlank()) {
                err = "No audio chunks produced by " + mode + " audio execution.";
            }
            HttpStatus status = err.toLowerCase(Locale.ROOT).contains("local-runtime")
                    || err.toLowerCase(Locale.ROOT).contains("not downloaded")
                    || err.toLowerCase(Locale.ROOT).contains("not installed")
                    ? HttpStatus.SERVICE_UNAVAILABLE
                    : HttpStatus.BAD_GATEWAY;
            writeJsonError(response, status, err);
        }
    }

    private boolean isStagingReachableQuick() {
        return probeStaging().reachable();
    }

    private PeerTarget resolvePeerTarget(AudioStreamRequest request) {
        if (request.peer() != null && !request.peer().isBlank()) {
            String p = request.peer().trim();
            String m = request.model() == null ? "" : request.model().trim();
            if (m.startsWith(p + "/")) {
                m = m.substring(p.length() + 1);
            }
            return new PeerTarget(p, m);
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
                return new PeerTarget(peer, m);
            }
        }
        String model = request.model() == null ? "" : request.model().trim();
        int slash = model.indexOf('/');
        if (slash > 0 && slash < model.length() - 1) {
            String candidatePeer = model.substring(0, slash).trim();
            String rest = model.substring(slash + 1).trim();
            for (AudioPeerOption known : readConfiguredPeers()) {
                if (candidatePeer.equals(known.name())) {
                    return new PeerTarget(candidatePeer, rest);
                }
            }
        }
        return null;
    }

    private static String normalizeExecutionMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "auto";
        }
        String m = raw.trim().toLowerCase(Locale.ROOT);
        return switch (m) {
            case "auto", "local", "peer", "staging" -> m;
            default -> null;
        };
    }

    private List<AudioPeerOption> readConfiguredPeers() {
        if (peersDir == null || !Files.isDirectory(peersDir)) {
            return List.of();
        }
        List<AudioPeerOption> peers = new ArrayList<>();
        try (Stream<Path> files = Files.list(peersDir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .forEach(file -> {
                        try {
                            JsonNode node = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
                            if (node.path("inboundOnly").asBoolean(false)) {
                                return;
                            }
                            String address = textOf(node, "address");
                            String transport = textOf(node, "transport");
                            if (!address.startsWith("tls://") && !"tls".equalsIgnoreCase(transport)) {
                                return;
                            }
                            String name = file.getFileName().toString().replaceFirst("\\.json$", "");
                            boolean allowModels = node.path("remoteAllowModels").asBoolean(true);
                            peers.add(new AudioPeerOption(name, address, allowModels));
                        } catch (Exception ignored) {
                        }
                    });
        } catch (Exception ignored) {
        }
        return List.copyOf(peers);
    }

    private static void executeCliAudio(List<String> cliArgs,
                                        String stdinText,
                                        Consumer<String> lineConsumer) throws IOException {
        List<String> command = new ArrayList<>(KompileCliLauncher.resolve());
        command.addAll(cliArgs);
        Process process = new ProcessBuilder(command).start();
        try (OutputStream stdin = process.getOutputStream()) {
            if (stdinText != null && !stdinText.isEmpty()) {
                stdin.write(stdinText.getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }
        }
        StringBuilder stderrBuf = new StringBuilder();
        Thread errThread = new Thread(() -> {
            try (BufferedReader errReader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = errReader.readLine()) != null) {
                    if (stderrBuf.length() < 8192) {
                        stderrBuf.append(l).append('\n');
                    }
                }
            } catch (IOException ignored) {
            }
        }, "harness-audio-cli-err");
        errThread.setDaemon(true);
        errThread.start();

        try (BufferedReader outReader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = outReader.readLine()) != null) {
                lineConsumer.accept(line);
            }
        }
        try {
            boolean finished = process.waitFor(210, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("Timed out waiting for local/peer audio synthesis");
            }
            errThread.join(1000);
            if (process.exitValue() != 0 && stderrBuf.length() > 0) {
                throw new IOException(stderrBuf.toString().trim());
            }
        } catch (InterruptedException ie) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Audio synthesis interrupted", ie);
        }
    }

    private StagingProbeResult probeStaging() {
        if (stagingBaseUrl.isBlank()) {
            return new StagingProbeResult(false, List.of());
        }
        try {
            URI uri = URI.create(stagingBaseUrl + "/api/staging/models");
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return new StagingProbeResult(false, List.of());
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(STATUS_PROBE_TIMEOUT)
                    .header("Accept", "application/json")
                    .GET();
            if (!bearerToken.isBlank()) {
                req.header("Authorization", "Bearer " + bearerToken);
            }
            HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = resp.statusCode();
            if (code >= 200 && code < 300) {
                return new StagingProbeResult(true, parseAudioModelsFromJson(resp.body()));
            }
            if (code == 401 || code == 403 || code == 404) {
                // Staging server answered HTTP even if /api/staging/models is protected or absent.
                return new StagingProbeResult(true, List.of());
            }
            return new StagingProbeResult(false, List.of());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new StagingProbeResult(false, List.of());
        } catch (Exception ignored) {
            return new StagingProbeResult(false, List.of());
        }
    }

    private List<AudioModelOption> readLocalAudioModels() {
        List<AudioModelOption> out = new ArrayList<>();
        Set<String> seenLower = new LinkedHashSet<>();
        if (modelsRegistryFile != null && Files.isRegularFile(modelsRegistryFile)) {
            try {
                String raw = Files.readString(modelsRegistryFile, StandardCharsets.UTF_8);
                for (AudioModelOption opt : parseAudioModelsFromJson(raw)) {
                    if (seenLower.add(opt.id().toLowerCase(Locale.ROOT))) {
                        out.add(opt);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        Path modelsRoot = modelsRegistryFile != null ? modelsRegistryFile.getParent() : null;
        if (modelsRoot != null) {
            Path synthDir = modelsRoot.resolve("audio-synthesis");
            if (Files.isDirectory(synthDir)) {
                try (Stream<Path> children = Files.list(synthDir)) {
                    children.sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .forEach(child -> {
                                String id = child.getFileName().toString();
                                if (seenLower.contains(id.toLowerCase(Locale.ROOT))) {
                                    return;
                                }
                                AudioModelOption detected = detectLocalSynthesisDir(id, child);
                                if (detected != null && seenLower.add(id.toLowerCase(Locale.ROOT))) {
                                    out.add(detected);
                                }
                            });
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    private List<TranscriptionModelOption> readLocalTranscriptionModels() {
        Map<String, TranscriptionModelOption> byId = new LinkedHashMap<>();
        Path modelsRoot = modelsRegistryFile != null ? modelsRegistryFile.getParent() : null;
        if (modelsRegistryFile != null && Files.isRegularFile(modelsRegistryFile)) {
            try {
                JsonNode root = JSON.readTree(Files.readString(modelsRegistryFile, StandardCharsets.UTF_8));
                JsonNode modelsNode = root.get("models");
                if (modelsNode != null && modelsNode.isObject()) {
                    var fields = modelsNode.fields();
                    while (fields.hasNext()) {
                        var entry = fields.next();
                        JsonNode node = entry.getValue();
                        if (node == null || !node.isObject()) continue;
                        String type = textOf(node, "type").toLowerCase(Locale.ROOT);
                        if ("audio_transcription".equals(type) || "audio-transcription".equals(type)
                                || "stt".equals(type) || "asr".equals(type)) {
                            String id = entry.getKey();
                            byId.putIfAbsent(id.toLowerCase(Locale.ROOT),
                                    new TranscriptionModelOption(id, id, inferSttEngine(id, null), true));
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (modelsRoot != null) {
            Path sttDir = modelsRoot.resolve("audio-transcription");
            if (Files.isDirectory(sttDir)) {
                try (Stream<Path> children = Files.list(sttDir)) {
                    children.sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .forEach(child -> {
                                if (hasModelFiles(child)) {
                                    String id = child.getFileName().toString();
                                    byId.putIfAbsent(id.toLowerCase(Locale.ROOT),
                                            new TranscriptionModelOption(id, id, inferSttEngine(id, child), true));
                                }
                            });
                } catch (Exception ignored) {
                }
            }
            Path synthDir = modelsRoot.resolve("audio-synthesis");
            if (Files.isDirectory(synthDir)) {
                try (Stream<Path> children = Files.list(synthDir)) {
                    children.sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .forEach(child -> {
                                if (isZonos3Dir(child)) {
                                    String id = child.getFileName().toString();
                                    byId.putIfAbsent(id.toLowerCase(Locale.ROOT),
                                            new TranscriptionModelOption(id, id + " (TTS + ASR)", "zonos3", true));
                                }
                            });
                } catch (Exception ignored) {
                }
            }
        }
        return List.copyOf(byId.values());
    }

    private static AudioModelOption detectLocalSynthesisDir(String id, Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return null;
        }
        if (isZonos3Dir(dir)) {
            return new AudioModelOption(id, id, "zonos3", "", 44_100, true, false);
        }
        if (!hasModelFiles(dir)) {
            return null;
        }
        String lower = id.toLowerCase(Locale.ROOT);
        if (lower.contains("piper") || lower.contains("vits")) {
            return new AudioModelOption(id, id, "piper", "", 22_050, true, false);
        }
        if (lower.contains("kokoro")) {
            return new AudioModelOption(id, id, "kokoro", "af_heart", 24_000, true, false);
        }
        return new AudioModelOption(id, id, "custom", "", 24_000, true, false);
    }

    private static boolean isZonos3Dir(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return false;
        }
        if (Files.isRegularFile(dir.resolve("lm_dense.safetensors"))
                || Files.isRegularFile(dir.resolve("lm_nvfp4.safetensors"))
                || Files.isRegularFile(dir.resolve("codec_decoder.safetensors"))) {
            return true;
        }
        Path nested = dir.resolve("zonos3");
        return Files.isDirectory(nested)
                && (Files.isRegularFile(nested.resolve("lm_dense.safetensors"))
                || Files.isRegularFile(nested.resolve("lm_nvfp4.safetensors"))
                || Files.isRegularFile(nested.resolve("codec_decoder.safetensors")));
    }

    private static boolean hasModelFiles(Path path) {
        if (path == null || !Files.exists(path)) {
            return false;
        }
        if (Files.isRegularFile(path)) {
            String n = path.getFileName().toString().toLowerCase(Locale.ROOT);
            return n.endsWith(".onnx") || n.endsWith(".safetensors") || n.endsWith(".bin")
                    || n.endsWith(".sd") || n.endsWith(".sdz");
        }
        try (Stream<Path> walk = Files.walk(path, 2)) {
            return walk.filter(Files::isRegularFile).anyMatch(p -> {
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return n.endsWith(".onnx") || n.endsWith(".safetensors") || n.endsWith(".sd") || n.endsWith(".sdz");
            });
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String inferSttEngine(String id, Path path) {
        if (isZonos3Dir(path)) return "zonos3";
        String lower = id == null ? "" : id.toLowerCase(Locale.ROOT);
        if (lower.contains("zonos")) return "zonos3";
        if (lower.contains("parakeet") || lower.contains("tdt")) return "parakeet";
        if (lower.contains("moonshine")) return "moonshine";
        if (lower.contains("conformer") || lower.contains("wav2vec") || lower.contains("hubert")
                || lower.contains("sensevoice")) return "ctc";
        if (lower.contains("whisper")) return "whisper";
        return "samediff-audio";
    }

    private static List<AudioModelOption> parseAudioModelsFromJson(String body) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        List<AudioModelOption> discovered = new ArrayList<>();
        try {
            JsonNode root = JSON.readTree(body);
            if (root.isArray()) {
                for (JsonNode item : root) {
                    maybeAddAudioModel(discovered, null, item);
                }
            } else if (root.isObject()) {
                JsonNode modelsNode = root.get("models");
                if (modelsNode != null && modelsNode.isObject()) {
                    var fields = modelsNode.fields();
                    while (fields.hasNext()) {
                        var entry = fields.next();
                        maybeAddAudioModel(discovered, entry.getKey(), entry.getValue());
                    }
                } else if (modelsNode != null && modelsNode.isArray()) {
                    for (JsonNode item : modelsNode) {
                        maybeAddAudioModel(discovered, null, item);
                    }
                }
            }
        } catch (Exception ignored) {
            // Non-JSON or unrecognized response shape
        }
        return discovered;
    }

    private static void maybeAddAudioModel(List<AudioModelOption> target, String fallbackId, JsonNode node) {
        if (node == null || !node.isObject()) {
            return;
        }
        String id = textOf(node, "modelId");
        if (id.isEmpty()) {
            id = textOf(node, "id");
        }
        if (id.isEmpty() && fallbackId != null) {
            id = fallbackId.trim();
        }
        if (id.isEmpty()) {
            return;
        }
        String type = textOf(node, "type").toLowerCase(Locale.ROOT);
        JsonNode audioCfg = node.get("audioSynthesis");
        String backend = audioCfg != null && audioCfg.isObject()
                ? textOf(audioCfg, "backend").toLowerCase(Locale.ROOT)
                : textOf(node, "audioBackend").toLowerCase(Locale.ROOT);
        String lowerId = id.toLowerCase(Locale.ROOT);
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
            return;
        }
        String engine = (backend.contains("zonos") || lowerId.contains("zonos"))
                ? "zonos3"
                : (backend.contains("piper") || lowerId.contains("piper"))
                ? "piper"
                : (backend.contains("kokoro") || lowerId.contains("kokoro"))
                ? "kokoro"
                : "custom";
        String defaultVoice = audioCfg != null && audioCfg.isObject() ? textOf(audioCfg, "voice") : "";
        if (defaultVoice.isEmpty() && "kokoro".equals(engine)) {
            defaultVoice = "af_heart";
        }
        int defaultSr = "zonos3".equals(engine) ? 44_100 : ("piper".equals(engine) ? 22_050 : 24_000);
        int sampleRate = audioCfg != null && audioCfg.isObject() && audioCfg.has("sample_rate_hz")
                ? audioCfg.path("sample_rate_hz").asInt(defaultSr)
                : defaultSr;
        target.add(new AudioModelOption(id, id, engine, defaultVoice, sampleRate, true, false));
    }

    private static List<AudioModelOption> mergeModelOptions(
            List<AudioModelOption> stagingModels,
            List<AudioModelOption> registryModels) {
        Map<String, AudioModelOption> merged = new LinkedHashMap<>();
        for (AudioModelOption preset : PRESET_MODELS) {
            merged.put(preset.id(), preset);
        }
        List<AudioModelOption> discovered = new ArrayList<>();
        discovered.addAll(registryModels);
        discovered.addAll(stagingModels);
        for (AudioModelOption found : discovered) {
            AudioModelOption existing = merged.get(found.id());
            if (existing != null) {
                merged.put(found.id(), new AudioModelOption(
                        existing.id(), existing.label(), existing.engine(),
                        existing.defaultVoice(), existing.sampleRateHz(), true, true));
            } else {
                merged.put(found.id(), found);
            }
        }
        return List.copyOf(merged.values());
    }

    private static String buildSetupMessage(boolean localRuntimeInstalled,
                                            boolean stagingReachable,
                                            boolean peerAvailable) {
        if (!localRuntimeInstalled && !stagingReachable && !peerAvailable) {
            return "Voice playback runs Piper/Kokoro locally and requires downloading and using local-runtime "
                    + "(run '" + INSTALL_LOCAL_RUNTIME_COMMAND + "' or install it from Sources) plus a Piper or Kokoro model "
                    + "(or pairing a Kompile peer started with --allow-models).";
        }
        if (!localRuntimeInstalled && !stagingReachable) {
            return "local-runtime is not installed on this host, so local playback is unavailable. "
                    + "Download local-runtime ('" + INSTALL_LOCAL_RUNTIME_COMMAND + "') for local Piper/Kokoro playback, "
                    + "or select Peer mode to synthesize on a paired Kompile peer.";
        }
        if (!localRuntimeInstalled) {
            return "Connected to Model Staging, but local-runtime is not installed on this host. "
                    + "Download local-runtime ('" + INSTALL_LOCAL_RUNTIME_COMMAND + "') to run Piper/Kokoro locally.";
        }
        if (!stagingReachable) {
            return "local-runtime is installed and ready for local Piper/Kokoro voice playback"
                    + (peerAvailable ? " (paired peers are also available)." : ".");
        }
        return "local-runtime and Model Staging are ready for Piper/Kokoro voice playback"
                + (peerAvailable ? " (paired peers are also available)." : ".");
    }

    private static boolean detectLocalRuntimeInstalled() {
        return CompanionModuleDetector.isLocalRuntimeInstalled(
                defaultInstallRoots(), CompanionModuleDetector.isLocalRuntimeOnClasspath());
    }

    private static List<Path> defaultInstallRoots() {
        Set<Path> roots = new LinkedHashSet<>();
        addPath(roots, System.getProperty("kompile.dist.home"));
        addPath(roots, System.getenv("KOMPILE_DIST_HOME"));
        addPath(roots, System.getProperty("kompile.install.dir"));
        addPath(roots, System.getenv("KOMPILE_INSTALL_DIR"));
        try {
            Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
            roots.add(home.resolve("dist"));
            roots.add(home);
        } catch (Exception ignored) {
        }
        return new ArrayList<>(roots);
    }

    private static Path defaultModelsRegistryFile() {
        try {
            return KompileHome.homeDirectory().toPath().toAbsolutePath().normalize()
                    .resolve("models").resolve("registry.json");
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Path defaultPeersDir() {
        try {
            return KompileHome.homeDirectory().toPath().toAbsolutePath().normalize()
                    .resolve("sync").resolve("peers");
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void addPath(Set<Path> roots, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            roots.add(Path.of(raw.trim()).toAbsolutePath().normalize());
        } catch (Exception ignored) {
        }
    }

    private static String textOf(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText("").trim() : "";
    }

    private record StagingProbeResult(boolean reachable, List<AudioModelOption> models) { }

    private record PeerTarget(String peer, String model) { }

    public record AudioPeerOption(
            String name,
            String address,
            boolean allowModels
    ) { }

    public record AudioModelOption(
            String id,
            String label,
            String engine,
            String defaultVoice,
            int sampleRateHz,
            boolean installed,
            boolean preset
    ) { }

    public record TranscriptionModelOption(
            String id,
            String label,
            String engine,
            boolean installed
    ) { }

    public record AudioTranscribeRequest(
            String audioBase64,
            String filename,
            String model,
            String executionMode,
            String stagingUrl
    ) { }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static void writeJsonError(HttpServletResponse response, HttpStatus status, String message)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getOutputStream().write(JSON.writeValueAsBytes(Map.of(
                "status", status.value(),
                "error", message == null ? status.getReasonPhrase() : message)));
        response.flushBuffer();
    }

    public record AudioStreamRequest(
            String text,
            String voice,
            String language,
            Double speed,
            Integer sampleRate,
            String format,
            String model,
            Boolean isPhonemes,
            String stagingUrl,
            String executionMode,
            String peer
    ) { }
}
