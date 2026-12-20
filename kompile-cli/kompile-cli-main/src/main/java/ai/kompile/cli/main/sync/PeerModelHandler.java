/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.models.LocalAudioSynthesisService;
import ai.kompile.cli.main.models.LocalModelManagerService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;

/**
 * Server-side mTLS peer handler exposing opt-in local model discovery, chat inference, and
 * Piper/Kokoro audio synthesis ({@code model_status}, {@code model_list}, {@code model_chat},
 * {@code model_audio}).
 *
 * <p>Disabled by default unless the peer listener is started with {@code --allow-models}.
 * Routes {@code model_chat} requests to an already-running persistent local model server,
 * a running {@code kompile-model-staging} service, or an on-demand {@link LocalServingRuntimePool}
 * lease — and {@code model_audio} to running Model Staging or local {@code local-runtime}
 * Piper/Kokoro pipeline serving — never opening an unauthenticated LAN HTTP port.</p>
 */
public final class PeerModelHandler {

    public static final String OP_MODEL_STATUS = "model_status";
    public static final String OP_MODEL_LIST = "model_list";
    public static final String OP_MODEL_CHAT = "model_chat";
    public static final String OP_MODEL_AUDIO = "model_audio";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @FunctionalInterface
    public interface ChatExecutor {
        ChatResult execute(String modelId, ObjectNode requestPayload) throws Exception;
    }

    @FunctionalInterface
    public interface AudioExecutor {
        AudioResult execute(String modelId, ObjectNode requestPayload) throws Exception;
    }

    public record ChatResult(int statusCode, String body, String via) { }

    public record AudioResult(
            int statusCode,
            byte[] pcmBytes,
            int sampleRateHz,
            int channels,
            String format,
            String modelId,
            String via,
            String errorMessage
    ) { }

    private final Path kompileHome;
    private final Path installRoot;
    private final boolean allowModels;
    private final ChatExecutor chatExecutor;
    private final AudioExecutor audioExecutor;

    public PeerModelHandler(Path kompileHome, Path installRoot, boolean allowModels) {
        this(kompileHome, installRoot, allowModels, null, null);
    }

    public PeerModelHandler(Path kompileHome, Path installRoot, boolean allowModels, ChatExecutor chatExecutor) {
        this(kompileHome, installRoot, allowModels, chatExecutor, null);
    }

    public PeerModelHandler(Path kompileHome, Path installRoot, boolean allowModels,
                            ChatExecutor chatExecutor, AudioExecutor audioExecutor) {
        this.kompileHome = kompileHome;
        this.installRoot = installRoot;
        this.allowModels = allowModels;
        this.chatExecutor = chatExecutor != null ? chatExecutor : this::defaultExecuteChat;
        this.audioExecutor = audioExecutor != null ? audioExecutor : this::defaultExecuteAudio;
    }

    public static boolean isModelOp(String op) {
        return OP_MODEL_STATUS.equals(op)
                || OP_MODEL_LIST.equals(op)
                || OP_MODEL_CHAT.equals(op)
                || OP_MODEL_AUDIO.equals(op);
    }

    public ObjectNode handle(JsonNode request) throws Exception {
        int id = request.path("id").asInt();
        String op = request.path("op").asText("");
        if (!allowModels) {
            throw new IOException("Remote local-model serving is disabled on this peer. "
                    + "Restart the peer listener with --allow-models to share local models.");
        }
        return switch (op) {
            case OP_MODEL_STATUS -> handleStatus(id);
            case OP_MODEL_LIST -> handleList(id);
            case OP_MODEL_CHAT -> handleChat(id, request);
            case OP_MODEL_AUDIO -> handleAudio(id, request);
            default -> SyncProtocol.error(id, "Unsupported model peer op: " + op);
        };
    }

    private ObjectNode handleStatus(int id) throws IOException {
        ObjectNode status = LocalModelManagerService.status(kompileHome, installRoot);
        ObjectNode out = SyncProtocol.ok(id);
        out.setAll(status);
        out.put("allowModels", true);
        return out;
    }

    private ObjectNode handleList(int id) throws IOException {
        ObjectNode list = LocalModelManagerService.list(kompileHome, installRoot);
        RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(installRoot);
        ObjectNode out = SyncProtocol.ok(id);
        out.put("allowModels", true);
        out.put("platform", probe.platform());
        out.put("backendProfile", probe.effectiveBackend());
        out.put("count", list.path("count").asInt(0));
        out.set("models", list.path("models"));
        return out;
    }

    private ObjectNode handleChat(int id, JsonNode request) throws Exception {
        String modelId = request.path("model").asText("").trim();
        if (modelId.isEmpty()) {
            throw new IllegalArgumentException("model is required for model_chat.");
        }
        JsonNode payloadNode = request.path("request");
        if (!payloadNode.isObject()) {
            throw new IllegalArgumentException("request JSON object is required for model_chat.");
        }
        ObjectNode payload = (ObjectNode) payloadNode.deepCopy();
        // Resolve client thinking choice against the peer's own model files/template when the
        // client didn't have the model locally to compute templateArguments.
        String thinking = payload.path("thinking").asText("").trim();
        payload.remove("thinking");
        if (!thinking.isEmpty() && payload.path("request").isObject()) {
            ObjectNode structured = (ObjectNode) payload.path("request");
            if (!structured.has("templateArguments") || structured.path("templateArguments").isEmpty()) {
                java.util.Map<String, Object> args =
                        ai.kompile.cli.main.chat.config.KompileLocalModels.templateArguments(modelId, thinking);
                if (!args.isEmpty()) {
                    structured.set("templateArguments", MAPPER.valueToTree(args));
                }
            }
        }
        ChatResult result = chatExecutor.execute(modelId, payload);
        ObjectNode out = SyncProtocol.ok(id);
        out.put("model", modelId);
        out.put("statusCode", result.statusCode());
        out.put("body", result.body() == null ? "" : result.body());
        if (result.via() != null && !result.via().isBlank()) {
            out.put("via", result.via());
        }
        return out;
    }

    private ChatResult defaultExecuteChat(String modelId, ObjectNode requestPayload) throws Exception {
        // 1. Prefer an already-running persistent local model server for this model.
        URI running = LocalModelManagerService.resolveRunningEndpoint(kompileHome, modelId);
        if (running != null) {
            return postLlmChat(running.toString(), requestPayload, "persistent-local-serving");
        }

        // 2. Otherwise acquire an on-demand lease from the shared LocalServingRuntimePool.
        ChatConfig cfg = new ChatConfig("kompile-local", null, modelId, null);
        try (LocalServingRuntimePool.Lease lease = LocalServingRuntimePool.acquire(cfg, 180)) {
            synchronized (lease.coordinationLock()) {
                return postLlmChat(lease.baseUrl().toString(), requestPayload, "local-serving-pool");
            }
        }
    }

    private static ChatResult postLlmChat(String baseUrl, ObjectNode requestPayload, String via)
            throws IOException, InterruptedException {
        String clean = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        HttpRequest req = HttpRequest.newBuilder(URI.create(clean + "/api/llm/chat"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(290))
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(requestPayload)))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        return new ChatResult(resp.statusCode(), resp.body(), via);
    }

    private ObjectNode handleAudio(int id, JsonNode request) throws Exception {
        String modelId = request.path("model").asText("").trim();
        JsonNode payloadNode = request.path("request");
        if (!payloadNode.isObject()) {
            throw new IllegalArgumentException("request JSON object is required for model_audio.");
        }
        ObjectNode payload = (ObjectNode) payloadNode.deepCopy();
        String inputText = payload.path("input").asText("").trim();
        if (inputText.isEmpty()) {
            inputText = payload.path("text").asText("").trim();
        }
        if (inputText.isEmpty()) {
            throw new IllegalArgumentException("input text is required for model_audio.");
        }
        AudioResult result = audioExecutor.execute(modelId, payload);
        ObjectNode out = SyncProtocol.ok(id);
        out.put("model", (result.modelId() != null && !result.modelId().isBlank()) ? result.modelId() : modelId);
        out.put("statusCode", result.statusCode());
        out.put("sampleRateHz", result.sampleRateHz() > 0 ? result.sampleRateHz() : 24_000);
        out.put("channels", result.channels() > 0 ? result.channels() : 1);
        out.put("format", (result.format() != null && !result.format().isBlank()) ? result.format() : "pcm_s16le");
        byte[] pcm = result.pcmBytes() == null ? new byte[0] : result.pcmBytes();
        out.put("audioBase64", Base64.getEncoder().encodeToString(pcm));
        if (result.via() != null && !result.via().isBlank()) {
            out.put("via", result.via());
        }
        if (result.errorMessage() != null && !result.errorMessage().isBlank()) {
            out.put("error", result.errorMessage());
        }
        return out;
    }

    private AudioResult defaultExecuteAudio(String modelId, ObjectNode payload) throws Exception {
        String text = payload.path("input").asText("").trim();
        if (text.isEmpty()) {
            text = payload.path("text").asText("").trim();
        }
        String voice = payload.path("voice").asText("").trim();
        String language = payload.path("language").asText("").trim();
        Double speed = payload.hasNonNull("speed") && payload.path("speed").isNumber()
                ? payload.path("speed").asDouble() : null;
        Integer sampleRate = payload.hasNonNull("sample_rate") && payload.path("sample_rate").isIntegralNumber()
                ? payload.path("sample_rate").asInt()
                : (payload.hasNonNull("sampleRate") && payload.path("sampleRate").isIntegralNumber()
                        ? payload.path("sampleRate").asInt() : null);
        Boolean isPhonemes = payload.hasNonNull("is_phonemes") && payload.path("is_phonemes").isBoolean()
                ? payload.path("is_phonemes").asBoolean()
                : (payload.hasNonNull("isPhonemes") && payload.path("isPhonemes").isBoolean()
                        ? payload.path("isPhonemes").asBoolean() : null);

        LocalAudioSynthesisService.AudioRequest audioReq = new LocalAudioSynthesisService.AudioRequest(
                text, modelId, voice, language, speed, sampleRate, isPhonemes,
                "auto", null, LocalModelManagerService.stagingBaseUrl());
        LocalAudioSynthesisService.SynthesizedAudio synthesized =
                LocalAudioSynthesisService.synthesizeStreaming(
                        kompileHome, installRoot, audioReq, Duration.ofMinutes(3), null);
        return new AudioResult(
                200,
                synthesized.pcmBytes(),
                synthesized.sampleRateHz(),
                synthesized.channels(),
                synthesized.format(),
                synthesized.modelId(),
                synthesized.via(),
                null);
    }
}
