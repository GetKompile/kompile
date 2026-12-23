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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Client for discovering and running chat turns against local models hosted on paired mTLS peers.
 *
 * <p>Works on a bare {@code cli-harness} installation with zero local ND4J runtime or GPU.</p>
 */
public final class PeerModelClient {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int DISCOVERY_CONNECT_TIMEOUT_MS = 3_000;
    private static final int DISCOVERY_READ_TIMEOUT_MS = 12_000;
    private static final int CHAT_CONNECT_TIMEOUT_MS = 10_000;

    private PeerModelClient() { }

    public record PeerModelSpec(String peerName, String modelId) {
        public String qualifiedId() {
            return peerName + "/" + modelId;
        }
    }

    public record ChatProxyResponse(
            int statusCode, String body, String peerName, String modelId, String via, boolean streamedLive) {
        public ChatProxyResponse(int statusCode, String body, String peerName, String modelId, String via) {
            this(statusCode, body, peerName, modelId, via, false);
        }
    }

    public record AudioProxyResponse(
            int statusCode,
            byte[] pcmBytes,
            int sampleRateHz,
            int channels,
            String format,
            String peerName,
            String modelId,
            String via,
            String error
    ) { }

    /**
     * Resolves peer name and remote model id from either:
     * <ul>
     *   <li>{@code baseUrl = "peer://<peerName>"} + {@code model = "<modelId>"}</li>
     *   <li>{@code model = "<peerName>/<modelId>"} (supports HuggingFace repo ids like {@code gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF})</li>
     * </ul>
     */
    public static PeerModelSpec parseSpec(String baseUrl, String model) {
        String cleanModel = model == null ? "" : model.trim();
        String cleanBase = baseUrl == null ? "" : baseUrl.trim();
        if (cleanBase.startsWith("peer://")) {
            String peer = cleanBase.substring("peer://".length());
            int slash = peer.indexOf('/');
            if (slash >= 0) {
                peer = peer.substring(0, slash);
            }
            peer = peer.trim();
            if (!peer.isEmpty() && !cleanModel.isEmpty()) {
                // If model also starts with "<peer>/", strip the duplicate prefix.
                String prefix = peer + "/";
                String inner = cleanModel.startsWith(prefix) ? cleanModel.substring(prefix.length()) : cleanModel;
                if (!inner.isBlank()) {
                    return new PeerModelSpec(peer, inner);
                }
            }
        }
        int slash = cleanModel.indexOf('/');
        if (slash > 0 && slash < cleanModel.length() - 1) {
            return new PeerModelSpec(cleanModel.substring(0, slash).trim(), cleanModel.substring(slash + 1).trim());
        }
        return null;
    }

    /** Lists exposed local models on a single paired peer. */
    public static ObjectNode listPeerModels(Path home, String peerName) throws IOException {
        SyncPeerStore store = new SyncPeerStore(home);
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!isTlsPeer(peer)) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer.");
        }
        String address = peer.path("address").asText("");
        String fingerprint = peer.path("fingerprint").asText("");
        String token = PeerTls.readSecret(Path.of(peer.path("tokenFile").asText("")));
        try (PeerConnection conn = new PeerConnection(address, fingerprint, token)
                .withTimeouts(DISCOVERY_CONNECT_TIMEOUT_MS, DISCOVERY_READ_TIMEOUT_MS)) {
            JsonNode resp = conn.request(SyncProtocol.request(1, PeerModelHandler.OP_MODEL_LIST));
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException(resp.path("error").asText("Peer rejected model_list request."));
            }
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("peer", peerName);
            out.put("address", address);
            out.put("platform", resp.path("platform").asText(""));
            out.put("backendProfile", resp.path("backendProfile").asText(""));
            ArrayNode models = out.putArray("models");
            for (JsonNode m : resp.path("models")) {
                if (m.isObject()) {
                    ObjectNode copy = ((ObjectNode) m).deepCopy();
                    String rawId = copy.path("id").asText("");
                    copy.put("peer", peerName);
                    copy.put("remoteModelId", rawId);
                    copy.put("qualifiedId", peerName + "/" + rawId);
                    models.add(copy);
                }
            }
            out.put("count", models.size());
            return out;
        }
    }

    /** Probes all registered TLS peers in parallel and aggregates every exposed local model. */
    public static ObjectNode discoverAllPeerModels(Path home) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        ArrayNode peersNode = out.putArray("peers");
        ArrayNode allModels = out.putArray("models");

        record TlsPeerEntry(String name, String address) { }
        List<TlsPeerEntry> tlsPeers = new ArrayList<>();
        try {
            SyncPeerStore store = new SyncPeerStore(home);
            for (String peerName : store.listPeers()) {
                store.loadPeer(peerName).ifPresent(peer -> {
                    if (isTlsPeer(peer)) {
                        tlsPeers.add(new TlsPeerEntry(peerName, peer.path("address").asText("")));
                    }
                });
            }
        } catch (IOException e) {
            out.put("count", 0);
            out.put("error", e.getMessage());
            return out;
        }

        if (tlsPeers.isEmpty()) {
            out.put("count", 0);
            return out;
        }

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, tlsPeers.size()), r -> {
            Thread t = new Thread(r, "kompile-peer-model-discovery");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Callable<ObjectNode>> tasks = new ArrayList<>();
            for (TlsPeerEntry peer : tlsPeers) {
                tasks.add(() -> {
                    try {
                        return listPeerModels(home, peer.name());
                    } catch (Exception e) {
                        ObjectNode err = MAPPER.createObjectNode();
                        err.put("ok", false);
                        err.put("peer", peer.name());
                        err.put("address", peer.address());
                        err.put("error", e.getMessage() != null ? e.getMessage() : e.toString());
                        err.putArray("models");
                        err.put("count", 0);
                        return err;
                    }
                });
            }
            List<Future<ObjectNode>> futures = pool.invokeAll(tasks, 15, TimeUnit.SECONDS);
            for (Future<ObjectNode> f : futures) {
                if (f.isCancelled()) continue;
                try {
                    ObjectNode pRes = f.get();
                    peersNode.add(pRes);
                    if (pRes.path("ok").asBoolean(false)) {
                        for (JsonNode m : pRes.path("models")) {
                            allModels.add(m);
                        }
                    }
                } catch (Exception ignored) {
                    // Best-effort per peer.
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        out.put("count", allModels.size());
        return out;
    }

    /** Executes one Kompile {@code /api/llm/chat} turn over the pinned mTLS peer connection. */
    public static ChatProxyResponse chat(Path home,
                                         String peerName,
                                         String modelId,
                                         ObjectNode requestPayload,
                                         Duration timeout) throws IOException {
        return chatStreaming(home, peerName, modelId, requestPayload, timeout, null);
    }

    /**
     * Executes one Kompile chat turn over the pinned mTLS peer connection, streaming live token
     * deltas via {@code model_chat_stream} when {@code deltaConsumer} is non-null. Automatically
     * falls back to {@code model_chat} if the remote peer is an older listener that does not
     * recognize {@code model_chat_stream}.
     */
    public static ChatProxyResponse chatStreaming(Path home,
                                                  String peerName,
                                                  String modelId,
                                                  ObjectNode requestPayload,
                                                  Duration timeout,
                                                  java.util.function.Consumer<String> deltaConsumer) throws IOException {
        SyncPeerStore store = new SyncPeerStore(home);
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!isTlsPeer(peer)) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer.");
        }
        String address = peer.path("address").asText("");
        String fingerprint = peer.path("fingerprint").asText("");
        String token = PeerTls.readSecret(Path.of(peer.path("tokenFile").asText("")));
        int readMs = (int) Math.max(30_000L, Math.min(timeout != null ? timeout.toMillis() : 290_000L, 300_000L));
        try (PeerConnection conn = new PeerConnection(address, fingerprint, token)
                .withTimeouts(CHAT_CONNECT_TIMEOUT_MS, readMs)) {
            if (deltaConsumer != null) {
                ObjectNode streamReq = SyncProtocol.request(1, PeerModelHandler.OP_MODEL_CHAT_STREAM)
                        .put("model", modelId);
                streamReq.set("request", requestPayload);
                java.util.concurrent.atomic.AtomicBoolean sawDelta = new java.util.concurrent.atomic.AtomicBoolean(false);
                JsonNode resp = conn.requestStreaming(streamReq, frame -> {
                    if ("delta".equals(frame.path("event").asText(""))) {
                        String text = frame.path("text").asText("");
                        if (!text.isEmpty()) {
                            sawDelta.set(true);
                            deltaConsumer.accept(text);
                        }
                    }
                });
                if (resp.path("ok").asBoolean(false)) {
                    boolean streamedLive = resp.path("streamedLive").asBoolean(sawDelta.get());
                    return new ChatProxyResponse(
                            resp.path("statusCode").asInt(200),
                            resp.path("body").asText(""),
                            peerName,
                            resp.path("model").asText(modelId),
                            resp.path("via").asText("peer"),
                            streamedLive);
                }
                String errMsg = resp.path("error").asText("unknown error");
                if (!errMsg.toLowerCase(java.util.Locale.ROOT).contains("unsupported")) {
                    throw new IOException("Peer '" + peerName + "' model chat failed: " + errMsg);
                }
                // Older peer listener without model_chat_stream — fall back cleanly to model_chat.
                ObjectNode fallbackReq = SyncProtocol.request(2, PeerModelHandler.OP_MODEL_CHAT)
                        .put("model", modelId);
                fallbackReq.set("request", requestPayload);
                JsonNode fallbackResp = conn.request(fallbackReq);
                if (!fallbackResp.path("ok").asBoolean(false)) {
                    throw new IOException("Peer '" + peerName + "' model chat failed: "
                            + fallbackResp.path("error").asText("unknown error"));
                }
                return new ChatProxyResponse(
                        fallbackResp.path("statusCode").asInt(200),
                        fallbackResp.path("body").asText(""),
                        peerName,
                        fallbackResp.path("model").asText(modelId),
                        fallbackResp.path("via").asText("peer"),
                        false);
            }
            ObjectNode req = SyncProtocol.request(1, PeerModelHandler.OP_MODEL_CHAT)
                    .put("model", modelId);
            req.set("request", requestPayload);
            JsonNode resp = conn.request(req);
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException("Peer '" + peerName + "' model chat failed: "
                        + resp.path("error").asText("unknown error"));
            }
            return new ChatProxyResponse(
                    resp.path("statusCode").asInt(200),
                    resp.path("body").asText(""),
                    peerName,
                    resp.path("model").asText(modelId),
                    resp.path("via").asText("peer"),
                    false);
        }
    }

    /** Executes one Piper/Kokoro audio synthesis request over the pinned mTLS peer connection. */
    public static AudioProxyResponse synthesizeAudio(Path home,
                                                     String peerName,
                                                     String modelId,
                                                     ObjectNode requestPayload,
                                                     Duration timeout) throws IOException {
        SyncPeerStore store = new SyncPeerStore(home);
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!isTlsPeer(peer)) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer.");
        }
        String address = peer.path("address").asText("");
        String fingerprint = peer.path("fingerprint").asText("");
        String token = PeerTls.readSecret(Path.of(peer.path("tokenFile").asText("")));
        int readMs = (int) Math.max(30_000L, Math.min(timeout != null ? timeout.toMillis() : 180_000L, 300_000L));
        try (PeerConnection conn = new PeerConnection(address, fingerprint, token)
                .withTimeouts(CHAT_CONNECT_TIMEOUT_MS, readMs)) {
            ObjectNode req = SyncProtocol.request(1, PeerModelHandler.OP_MODEL_AUDIO)
                    .put("model", modelId == null ? "" : modelId);
            req.set("request", requestPayload);
            JsonNode resp = conn.request(req);
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException("Peer '" + peerName + "' model audio synthesis failed: "
                        + resp.path("error").asText("unknown error"));
            }
            String b64 = resp.path("audioBase64").asText("");
            byte[] pcm = b64.isEmpty() ? new byte[0] : Base64.getDecoder().decode(b64);
            return new AudioProxyResponse(
                    resp.path("statusCode").asInt(200),
                    pcm,
                    resp.path("sampleRateHz").asInt(24_000),
                    resp.path("channels").asInt(1),
                    resp.path("format").asText("pcm_s16le"),
                    peerName,
                    resp.path("model").asText(modelId == null ? "" : modelId),
                    resp.path("via").asText("peer"),
                    resp.path("error").asText(""));
        }
    }

    private static boolean isTlsPeer(ObjectNode peer) {
        if (peer == null || peer.path("inboundOnly").asBoolean(false)) return false;
        String transport = peer.path("transport").asText("");
        String address = peer.path("address").asText("");
        return ("tls".equalsIgnoreCase(transport) && address.startsWith("tls://")) || address.startsWith("tls://");
    }
}
