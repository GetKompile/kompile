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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Server-side mTLS peer handler exposing opt-in local model discovery, chat inference,
 * Piper/Kokoro audio synthesis, remote/subscription provider proxy, and peer-hosted subagent
 * execution ({@code model_status}, {@code model_list}, {@code model_chat}, {@code model_chat_stream},
 * {@code model_subagent_run}, {@code model_audio}).
 *
 * <p>Local models require {@code --allow-models}. Remote/subscription providers and peer-hosted
 * subagent execution require {@code --allow-providers} (with optional {@code --exposed-providers}
 * allowlist). Credentials never leave this peer.</p>
 */
public final class PeerModelHandler {

    public static final String OP_MODEL_STATUS = "model_status";
    public static final String OP_MODEL_LIST = "model_list";
    public static final String OP_MODEL_CHAT = "model_chat";
    public static final String OP_MODEL_CHAT_STREAM = "model_chat_stream";
    public static final String OP_MODEL_SUBAGENT_RUN = "model_subagent_run";
    public static final String OP_MODEL_AUDIO = "model_audio";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @FunctionalInterface
    public interface ChatExecutor {
        ChatResult execute(String modelId, ObjectNode requestPayload) throws Exception;

        /**
         * Streaming execution hook invoked for {@link #OP_MODEL_CHAT_STREAM}. Implementations that
         * support token streaming emit deltas via {@code deltaConsumer} and return a {@link ChatResult}
         * with {@code streamedLive = true}. Defaults to non-streaming {@link #execute}.
         */
        default ChatResult executeStreaming(
                String modelId, ObjectNode requestPayload, Consumer<String> deltaConsumer) throws Exception {
            return execute(modelId, requestPayload);
        }
    }

    @FunctionalInterface
    public interface AudioExecutor {
        AudioResult execute(String modelId, ObjectNode requestPayload) throws Exception;
    }

    @FunctionalInterface
    public interface ProviderCatalogSupplier {
        PeerRemoteProviderSupport.DiscoveredCatalog discover(Path kompileHome, Path workDir, Set<String> exposedProviders);
    }

    @FunctionalInterface
    public interface RemoteProviderChatExecutor {
        ChatResult execute(
                String remoteProvider,
                String remoteAuthMethod,
                String remoteModelId,
                ObjectNode requestPayload,
                boolean streaming,
                Consumer<String> deltaConsumer,
                Consumer<String> thinkingConsumer) throws Exception;
    }

    @FunctionalInterface
    public interface SubagentExecutor {
        PeerRemoteProviderSupport.SubagentRunResult execute(
                JsonNode request,
                Consumer<String> deltaConsumer,
                Consumer<String> statusConsumer) throws Exception;
    }

    public record ChatResult(int statusCode, String body, String via, boolean streamedLive) {
        public ChatResult(int statusCode, String body, String via) {
            this(statusCode, body, via, false);
        }
    }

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
    private final Path workDir;
    private final boolean allowModels;
    private final boolean allowProviders;
    private final Set<String> exposedProviders;
    private final ChatExecutor chatExecutor;
    private final AudioExecutor audioExecutor;
    private final ProviderCatalogSupplier providerCatalogSupplier;
    private final RemoteProviderChatExecutor remoteProviderChatExecutor;
    private final SubagentExecutor subagentExecutor;

    public PeerModelHandler(Path kompileHome, Path installRoot, boolean allowModels) {
        this(kompileHome, installRoot, allowModels, false, Set.of(), null, null, null, null, null, null);
    }

    public PeerModelHandler(Path kompileHome, Path installRoot, boolean allowModels, ChatExecutor chatExecutor) {
        this(kompileHome, installRoot, allowModels, false, Set.of(), null, chatExecutor, null, null, null, null);
    }

    public PeerModelHandler(Path kompileHome, Path installRoot, boolean allowModels,
                            ChatExecutor chatExecutor, AudioExecutor audioExecutor) {
        this(kompileHome, installRoot, allowModels, false, Set.of(), null, chatExecutor, audioExecutor, null, null, null);
    }

    public PeerModelHandler(Path kompileHome, Path installRoot, boolean allowModels,
                            boolean allowProviders, Collection<String> exposedProviders, Path workDir,
                            ChatExecutor chatExecutor, AudioExecutor audioExecutor) {
        this(kompileHome, installRoot, allowModels, allowProviders, exposedProviders, workDir,
                chatExecutor, audioExecutor, null, null, null);
    }

    public PeerModelHandler(Path kompileHome, Path installRoot, boolean allowModels,
                            boolean allowProviders, Collection<String> exposedProviders, Path workDir,
                            ChatExecutor chatExecutor, AudioExecutor audioExecutor,
                            ProviderCatalogSupplier providerCatalogSupplier,
                            RemoteProviderChatExecutor remoteProviderChatExecutor,
                            SubagentExecutor subagentExecutor) {
        this.kompileHome = kompileHome;
        this.installRoot = installRoot;
        this.workDir = workDir;
        this.allowModels = allowModels;
        this.allowProviders = allowProviders;
        this.exposedProviders = PeerRemoteProviderSupport.normalizeExposedProviders(exposedProviders);
        this.chatExecutor = chatExecutor != null ? chatExecutor : new ChatExecutor() {
            @Override
            public ChatResult execute(String modelId, ObjectNode requestPayload) throws Exception {
                return defaultExecuteChat(modelId, requestPayload);
            }

            @Override
            public ChatResult executeStreaming(
                    String modelId, ObjectNode requestPayload, Consumer<String> deltaConsumer) throws Exception {
                return defaultExecuteChatStreaming(modelId, requestPayload, deltaConsumer);
            }
        };
        this.audioExecutor = audioExecutor != null ? audioExecutor : this::defaultExecuteAudio;
        this.providerCatalogSupplier = providerCatalogSupplier != null
                ? providerCatalogSupplier : PeerRemoteProviderSupport::discoverCatalog;
        this.remoteProviderChatExecutor = remoteProviderChatExecutor != null
                ? remoteProviderChatExecutor
                : (remoteProvider, remoteAuth, remoteModel, payload, streaming, deltaConsumer, thinkingConsumer) ->
                        PeerRemoteProviderSupport.executeRemoteProviderChat(
                                this.kompileHome, this.workDir, remoteProvider, remoteAuth, remoteModel,
                                payload, streaming, deltaConsumer, thinkingConsumer);
        this.subagentExecutor = subagentExecutor != null
                ? subagentExecutor
                : (req, deltaConsumer, statusConsumer) ->
                        PeerRemoteProviderSupport.executePeerSubagent(
                                this.kompileHome, this.workDir, req,
                                this.allowModels, this.allowProviders, this.exposedProviders,
                                deltaConsumer, statusConsumer);
    }

    public static boolean isModelOp(String op) {
        return OP_MODEL_STATUS.equals(op)
                || OP_MODEL_LIST.equals(op)
                || OP_MODEL_CHAT.equals(op)
                || OP_MODEL_CHAT_STREAM.equals(op)
                || OP_MODEL_SUBAGENT_RUN.equals(op)
                || OP_MODEL_AUDIO.equals(op);
    }

    public ObjectNode handle(JsonNode request) throws Exception {
        int id = request.path("id").asInt();
        String op = request.path("op").asText("");
        if (!allowModels && !allowProviders) {
            throw new IOException("Remote model and provider serving is disabled on this peer. "
                    + "Restart the peer listener with --allow-models (local models) and/or "
                    + "--allow-providers (remote subscription providers & subagents).");
        }
        return switch (op) {
            case OP_MODEL_STATUS -> handleStatus(id);
            case OP_MODEL_LIST -> handleList(id);
            case OP_MODEL_CHAT -> handleChat(id, request, false);
            case OP_MODEL_CHAT_STREAM -> handleChat(id, request, true);
            case OP_MODEL_SUBAGENT_RUN -> handleSubagentRun(id, request);
            case OP_MODEL_AUDIO -> {
                if (!allowModels) {
                    throw new IOException("Remote local audio serving is disabled on this peer. "
                            + "Restart the peer listener with --allow-models.");
                }
                yield handleAudio(id, request);
            }
            default -> SyncProtocol.error(id, "Unsupported model peer op: " + op);
        };
    }

    private ObjectNode handleStatus(int id) throws IOException {
        ObjectNode out = SyncProtocol.ok(id);
        if (allowModels) {
            ObjectNode status = LocalModelManagerService.status(kompileHome, installRoot);
            out.setAll(status);
        }
        out.put("allowModels", allowModels);
        out.put("allowProviders", allowProviders);
        if (!exposedProviders.isEmpty()) {
            out.set("exposedProviders", MAPPER.valueToTree(exposedProviders));
        }
        if (allowProviders) {
            PeerRemoteProviderSupport.DiscoveredCatalog catalog =
                    providerCatalogSupplier.discover(kompileHome, workDir, exposedProviders);
            out.put("providerCount", catalog.providers().size());
            out.put("providerModelCount", catalog.models().size());
            out.put("subagentCount", catalog.subagents().size());
            out.set("providers", catalog.providers());
        }
        return out;
    }

    private ObjectNode handleList(int id) throws IOException {
        RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(installRoot);
        ObjectNode out = SyncProtocol.ok(id);
        out.put("allowModels", allowModels);
        out.put("allowProviders", allowProviders);
        if (!exposedProviders.isEmpty()) {
            out.set("exposedProviders", MAPPER.valueToTree(exposedProviders));
        }
        out.put("platform", probe.platform());
        out.put("backendProfile", probe.effectiveBackend());
        ArrayNode models = out.putArray("models");
        if (allowModels) {
            ObjectNode list = LocalModelManagerService.list(kompileHome, installRoot);
            for (JsonNode m : list.path("models")) {
                if (m.isObject()) {
                    ObjectNode copy = ((ObjectNode) m).deepCopy();
                    if (!copy.has("kind")) copy.put("kind", "local");
                    if (!copy.has("remoteProvider")) copy.put("remoteProvider", "kompile-local");
                    if (!copy.has("vendor")) copy.put("vendor", "kompile-local");
                    if (!copy.has("authMethod")) copy.put("authMethod", "none");
                    if (!copy.has("local")) copy.put("local", true);
                    models.add(copy);
                }
            }
        }
        ArrayNode providersOut = out.putArray("providers");
        ArrayNode subagentsOut = out.putArray("subagents");
        if (allowProviders) {
            PeerRemoteProviderSupport.DiscoveredCatalog catalog =
                    providerCatalogSupplier.discover(kompileHome, workDir, exposedProviders);
            for (JsonNode p : catalog.providers()) {
                providersOut.add(p);
            }
            for (JsonNode m : catalog.models()) {
                models.add(m);
            }
            for (JsonNode s : catalog.subagents()) {
                subagentsOut.add(s);
                models.add(s.deepCopy());
            }
        }
        out.put("count", models.size());
        return out;
    }

    private ObjectNode handleChat(int id, JsonNode request, boolean streaming) throws Exception {
        String modelId = request.path("model").asText("").trim();
        String explicitRemoteProvider = request.path("remoteProvider").asText("").trim();
        String explicitAuthMethod = request.path("authMethod").asText("").trim();
        if (modelId.isEmpty()) {
            throw new IllegalArgumentException("model is required for model_chat.");
        }
        JsonNode payloadNode = request.path("request");
        if (!payloadNode.isObject()) {
            throw new IllegalArgumentException("request JSON object is required for model_chat.");
        }
        ObjectNode payload = (ObjectNode) payloadNode.deepCopy();

        // Determine whether this targets a remote/subscription provider or a local model.
        String resolvedRemoteProvider = explicitRemoteProvider;
        String resolvedAuthMethod = explicitAuthMethod;
        String resolvedRemoteModel = modelId;
        if (resolvedRemoteProvider.isEmpty()) {
            PeerModelClient.PeerModelSpec parsed = PeerModelClient.parseSpec("peer://self", modelId);
            if (parsed != null && parsed.kind() == PeerModelClient.Kind.PROVIDER) {
                resolvedRemoteProvider = parsed.remoteProvider();
                resolvedAuthMethod = parsed.remoteAuthMethod() == null ? "" : parsed.remoteAuthMethod();
                resolvedRemoteModel = parsed.modelId();
            }
        }

        if (!resolvedRemoteProvider.isEmpty()) {
            if (!allowProviders) {
                throw new IOException("Remote provider serving is disabled on this peer. "
                        + "Restart the peer listener with --allow-providers to expose remote subscription providers.");
            }
            if (!PeerRemoteProviderSupport.isProviderExposed(resolvedRemoteProvider, exposedProviders)) {
                throw new IOException("Provider '" + resolvedRemoteProvider
                        + "' is not exposed by this peer's --exposed-providers allowlist.");
            }
            Consumer<String> deltaEmitter = streaming ? delta -> emitFrame(id, "delta", delta) : null;
            Consumer<String> thinkingEmitter = streaming ? delta -> emitFrame(id, "thinking", delta) : null;
            ChatResult result;
            try {
                result = remoteProviderChatExecutor.execute(
                        resolvedRemoteProvider, resolvedAuthMethod, resolvedRemoteModel,
                        payload, streaming, deltaEmitter, thinkingEmitter);
            } catch (java.io.UncheckedIOException uio) {
                throw uio.getCause();
            }
            ObjectNode out = SyncProtocol.ok(id);
            out.put("model", modelId);
            out.put("remoteProvider", resolvedRemoteProvider);
            if (!resolvedAuthMethod.isEmpty()) out.put("authMethod", resolvedAuthMethod);
            out.put("statusCode", result.statusCode());
            out.put("body", result.body() == null ? "" : result.body());
            if (result.streamedLive()) {
                out.put("streamedLive", true);
            }
            if (result.via() != null && !result.via().isBlank()) {
                out.put("via", result.via());
            }
            return out;
        }

        if (!allowModels) {
            throw new IOException("Remote local-model serving is disabled on this peer. "
                    + "Restart the peer listener with --allow-models to share local models.");
        }
        URI running = LocalModelManagerService.resolveRunningEndpoint(kompileHome, modelId);
        normalizeGenerationControls(modelId, payload, running != null ? running.toString() : null);
        ChatResult result;
        if (streaming) {
            Consumer<String> deltaEmitter = delta -> emitFrame(id, "delta", delta);
            try {
                result = chatExecutor.executeStreaming(modelId, payload, deltaEmitter);
            } catch (java.io.UncheckedIOException uio) {
                throw uio.getCause();
            }
        } else {
            result = chatExecutor.execute(modelId, payload);
        }
        ObjectNode out = SyncProtocol.ok(id);
        out.put("model", modelId);
        out.put("statusCode", result.statusCode());
        out.put("body", result.body() == null ? "" : result.body());
        if (result.streamedLive()) {
            out.put("streamedLive", true);
        }
        if (result.via() != null && !result.via().isBlank()) {
            out.put("via", result.via());
        }
        return out;
    }

    private ObjectNode handleSubagentRun(int id, JsonNode request) throws Exception {
        boolean streaming = request.path("stream").asBoolean(true);
        Consumer<String> deltaEmitter = streaming ? delta -> emitFrame(id, "delta", delta) : null;
        Consumer<String> statusEmitter = streaming ? msg -> emitFrame(id, "status", msg) : null;
        PeerRemoteProviderSupport.SubagentRunResult run;
        try {
            run = subagentExecutor.execute(request, deltaEmitter, statusEmitter);
        } catch (java.io.UncheckedIOException uio) {
            throw uio.getCause();
        }
        ObjectNode out = SyncProtocol.ok(id);
        out.put("output", run.output() == null ? "" : run.output());
        out.put("remoteSessionId", run.remoteSessionId() == null ? "" : run.remoteSessionId());
        out.put("agent", run.agent() == null ? "kompile" : run.agent());
        if (run.provider() != null && !run.provider().isBlank()) out.put("provider", run.provider());
        if (run.model() != null && !run.model().isBlank()) out.put("model", run.model());
        if (run.streamedLive()) out.put("streamedLive", true);
        if (run.via() != null && !run.via().isBlank()) out.put("via", run.via());
        if (run.transcriptTurns() != null) out.set("transcriptTurns", run.transcriptTurns());
        if (run.transcriptJsonl() != null && !run.transcriptJsonl().isEmpty()) {
            out.put("transcriptJsonl", run.transcriptJsonl());
        }
        return out;
    }

    private static void emitFrame(int id, String event, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        ObjectNode frame = SyncProtocol.ok(id);
        frame.put("stream", true);
        frame.put("event", event);
        frame.put("text", text);
        try {
            PeerServer.emitIntermediateFrame(frame);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private ChatResult defaultExecuteChat(String modelId, ObjectNode requestPayload) throws Exception {
        // 1. Prefer an already-running persistent local model server for this model.
        URI running = LocalModelManagerService.resolveRunningEndpoint(kompileHome, modelId);
        if (running != null) {
            return postLlmChat(running.toString(), requestPayload, "persistent-local-serving");
        }

        // 2. Keep a warm persistent server alive across consecutive peer requests when enabled
        //    so the persistent KV prefix cache stays hot across turns.
        ChatConfig cfg = new ChatConfig("kompile-local", null, modelId, null);
        if (LocalModelManagerService.isPersistentServingEnabled()) {
            URI warm = LocalModelManagerService.ensureWarmServer(kompileHome, cfg, 180);
            if (warm != null) {
                return postLlmChat(warm.toString(), requestPayload, "persistent-local-serving");
            }
        }

        // 3. Otherwise acquire an on-demand lease from the shared LocalServingRuntimePool.
        try (LocalServingRuntimePool.Lease lease = LocalServingRuntimePool.acquire(cfg, 180)) {
            synchronized (lease.coordinationLock()) {
                return postLlmChat(lease.baseUrl().toString(), requestPayload, "local-serving-pool");
            }
        }
    }

    /**
     * Normalizes generation controls ({@code maxOutputTokens}/{@code max_tokens} → {@code maxTokens},
     * {@code temperature}, {@code top_p}/{@code topP}, {@code response_format}/{@code responseFormat},
     * and non-thinking toggles) on the peer serving payload before forwarding to
     * {@code /api/llm/chat/stream} or {@code /api/llm/chat}.
     */
    static void normalizeGenerationControls(String modelId, ObjectNode payload, String activeBaseUrl) {
        if (payload == null) {
            return;
        }
        // Normalize maxOutputTokens / max_tokens aliases onto canonical maxTokens.
        if (!payload.hasNonNull("maxTokens")) {
            JsonNode maxOut = payload.hasNonNull("maxOutputTokens")
                    ? payload.get("maxOutputTokens")
                    : payload.get("max_tokens");
            if (maxOut != null && maxOut.isNumber() && maxOut.asInt() > 0) {
                payload.put("maxTokens", maxOut.asInt());
            }
        }
        payload.remove("maxOutputTokens");
        payload.remove("max_tokens");

        // Resolve client thinking choice / non-thinking toggle against the peer's own model
        // template when the client didn't have the model locally to compute templateArguments.
        String thinking = "";
        JsonNode thinkingNode = payload.get("thinking");
        if (thinkingNode != null && !thinkingNode.isNull()) {
            if (thinkingNode.isBoolean()) {
                thinking = thinkingNode.asBoolean() ? "enabled" : "disabled";
            } else {
                thinking = thinkingNode.asText("").trim();
            }
        }
        Boolean explicitEnableThinking = null;
        JsonNode enableThinkingNode = payload.has("enable_thinking")
                ? payload.get("enable_thinking") : payload.get("enableThinking");
        if (enableThinkingNode != null && enableThinkingNode.isBoolean()) {
            explicitEnableThinking = enableThinkingNode.asBoolean();
            if (thinking.isEmpty()) {
                thinking = explicitEnableThinking ? "enabled" : "disabled";
            }
        }
        payload.remove("thinking");
        payload.remove("enable_thinking");
        payload.remove("enableThinking");

        if (!thinking.isEmpty() && payload.path("request").isObject()) {
            ObjectNode structured = (ObjectNode) payload.path("request");
            if (!structured.has("templateArguments") || structured.path("templateArguments").isEmpty()) {
                java.util.Map<String, Object> args =
                        ai.kompile.cli.main.chat.config.KompileLocalModels.templateArguments(
                                modelId, thinking, activeBaseUrl);
                if (!args.isEmpty()) {
                    structured.set("templateArguments", MAPPER.valueToTree(args));
                } else if (isOffThinking(thinking) || Boolean.FALSE.equals(explicitEnableThinking)) {
                    // Explicit non-thinking toggle requested, but model template was unavailable
                    // locally; forward standard enable_thinking=false so thinking models stay fast.
                    ObjectNode fallbackArgs = MAPPER.createObjectNode();
                    fallbackArgs.put("enable_thinking", false);
                    structured.set("templateArguments", fallbackArgs);
                } else if (Boolean.TRUE.equals(explicitEnableThinking)) {
                    ObjectNode fallbackArgs = MAPPER.createObjectNode();
                    fallbackArgs.put("enable_thinking", true);
                    structured.set("templateArguments", fallbackArgs);
                }
            }
        }
    }

    private static boolean isOffThinking(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String lower = value.trim().toLowerCase(Locale.ROOT);
        return "off".equals(lower) || "none".equals(lower)
                || "disabled".equals(lower) || "false".equals(lower);
    }

    private ChatResult defaultExecuteChatStreaming(
            String modelId, ObjectNode requestPayload, Consumer<String> deltaConsumer) throws Exception {
        // 1. Prefer an already-running persistent local model server for this model.
        URI running = LocalModelManagerService.resolveRunningEndpoint(kompileHome, modelId);
        if (running != null) {
            return postLlmChatStream(running.toString(), requestPayload, "persistent-local-serving", deltaConsumer);
        }

        // 2. Keep a warm persistent server alive across consecutive model_chat_stream requests
        //    when enabled so the persistent KV prefix cache stays hot across turns.
        ChatConfig cfg = new ChatConfig("kompile-local", null, modelId, null);
        if (LocalModelManagerService.isPersistentServingEnabled()) {
            URI warm = LocalModelManagerService.ensureWarmServer(kompileHome, cfg, 180);
            if (warm != null) {
                return postLlmChatStream(warm.toString(), requestPayload, "persistent-local-serving", deltaConsumer);
            }
        }

        // 3. Otherwise acquire an on-demand lease from the shared LocalServingRuntimePool.
        try (LocalServingRuntimePool.Lease lease = LocalServingRuntimePool.acquire(cfg, 180)) {
            synchronized (lease.coordinationLock()) {
                return postLlmChatStream(lease.baseUrl().toString(), requestPayload, "local-serving-pool", deltaConsumer);
            }
        }
    }

    private static ChatResult postLlmChatStream(
            String baseUrl, ObjectNode requestPayload, String via, Consumer<String> deltaConsumer)
            throws IOException, InterruptedException {
        String clean = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String payloadJson = MAPPER.writeValueAsString(requestPayload);
        HttpRequest req = HttpRequest.newBuilder(URI.create(clean + "/api/llm/chat/stream"))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(290))
                .POST(HttpRequest.BodyPublishers.ofString(payloadJson))
                .build();
        HttpResponse<InputStream> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        int status = resp.statusCode();
        if (status == 404 || status == 405) {
            try (InputStream ignored = resp.body()) {
                // Older local serving process without /api/llm/chat/stream — fall back cleanly.
            }
            return postLlmChat(baseUrl, requestPayload, via);
        }
        String contentType = resp.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
        if (status != 200 || !contentType.startsWith("text/event-stream")) {
            try (InputStream bodyStream = resp.body()) {
                String body = bodyStream == null
                        ? "" : new String(bodyStream.readAllBytes(), StandardCharsets.UTF_8);
                return new ChatResult(status, body, via, false);
            }
        }
        String donePayload = "";
        boolean receivedDelta = false;
        try (InputStream in = resp.body();
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String eventType = "";
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    eventType = "";
                    continue;
                }
                if (line.startsWith("event:")) {
                    eventType = line.substring("event:".length()).trim();
                } else if (line.startsWith("data:")) {
                    String data = line.substring("data:".length()).trim();
                    if ("delta".equals(eventType)) {
                        JsonNode node = MAPPER.readTree(data);
                        String delta = node.path("text").asText("");
                        if (!delta.isEmpty()) {
                            receivedDelta = true;
                            if (deltaConsumer != null) {
                                deltaConsumer.accept(delta);
                            }
                        }
                    } else if ("done".equals(eventType)) {
                        donePayload = data;
                    } else if ("error".equals(eventType)) {
                        donePayload = data;
                    }
                }
            }
        }
        return new ChatResult(200, donePayload, via, receivedDelta);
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
