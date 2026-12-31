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

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatHistory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Client for discovering and running chat turns, remote/subscription provider turns, and
 * peer-hosted subagents against paired mTLS peers.
 *
 * <p>Works on a bare {@code cli-harness} installation with zero local ND4J runtime, GPU, or
 * remote provider credentials.</p>
 */
public final class PeerModelClient {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int DISCOVERY_CONNECT_TIMEOUT_MS = 3_000;
    private static final int DISCOVERY_READ_TIMEOUT_MS = 12_000;
    private static final int CHAT_CONNECT_TIMEOUT_MS = 10_000;
    private static final long DISCOVERY_CACHE_TTL_MS = 15_000L;

    private record DiscoveryCacheEntry(long cachedAtMs, ObjectNode payload) { }
    private static final Map<Path, DiscoveryCacheEntry> DISCOVERY_CACHE = new ConcurrentHashMap<>();

    private PeerModelClient() { }

    public enum Kind { LOCAL, PROVIDER, SUBAGENT }

    public record PeerVendorRef(String peerName, String remoteProvider, String remoteAuthMethod, boolean subagent) {
        public String vendorId() {
            if (subagent) return "peer:" + peerName + "/subagent";
            String suffix = remoteAuthMethod != null && !remoteAuthMethod.isBlank()
                    ? remoteProvider + ":" + remoteAuthMethod : remoteProvider;
            return "peer:" + peerName + "/" + suffix;
        }
    }

    public record PeerModelSpec(
            String peerName,
            String modelId,
            Kind kind,
            String remoteProvider,
            String remoteAuthMethod,
            String subagentAgent) {
        public PeerModelSpec(String peerName, String modelId) {
            this(peerName, modelId, Kind.LOCAL, null, null, null);
        }

        public String qualifiedId() {
            if (kind == Kind.SUBAGENT) {
                String agent = subagentAgent != null && !subagentAgent.isBlank() ? subagentAgent : "kompile";
                if (modelId != null && !modelId.isBlank() && !modelId.equals(agent) && !modelId.startsWith("subagent/")) {
                    return peerName + "/subagent/" + agent + "/" + modelId;
                }
                return peerName + "/subagent/" + agent;
            }
            if (kind == Kind.PROVIDER && remoteProvider != null && !remoteProvider.isBlank()) {
                String routePrefix = remoteAuthMethod != null && !remoteAuthMethod.isBlank()
                        ? remoteProvider + ":" + remoteAuthMethod : remoteProvider;
                return peerName + "/" + routePrefix + "/" + modelId;
            }
            return peerName + "/" + modelId;
        }
    }

    public record SubagentRunProxyResponse(
            String output,
            String peerName,
            String remoteSessionId,
            String localSessionId,
            String agent,
            String provider,
            String model,
            int turnsCopied,
            boolean streamedLive,
            String via) { }

    public static void clearDiscoveryCache() {
        DISCOVERY_CACHE.clear();
    }

    /** Returns true when {@code providerId} is a peer-scoped vendor id ({@code peer:<peer>/<provider>}). */
    public static boolean isPeerScopedProvider(String providerId) {
        return parsePeerVendorId(providerId) != null;
    }

    /** Parses {@code peer:<peer>/<provider>[:<auth>]} or {@code peer:<peer>/subagent}. */
    public static PeerVendorRef parsePeerVendorId(String providerId) {
        if (providerId == null) return null;
        String clean = providerId.trim();
        if (!clean.toLowerCase(Locale.ROOT).startsWith("peer:")) {
            return null;
        }
        String rest = clean.substring("peer:".length()).trim();
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash >= rest.length() - 1) {
            return null;
        }
        String peer = rest.substring(0, slash).trim();
        String target = rest.substring(slash + 1).trim();
        if (peer.isEmpty() || target.isEmpty()) {
            return null;
        }
        if ("subagent".equalsIgnoreCase(target) || "subagents".equalsIgnoreCase(target)) {
            return new PeerVendorRef(peer, "subagent", "native", true);
        }
        String[] split = PeerRemoteProviderSupport.splitProviderAndAuth(target);
        if (split[0].isEmpty()) {
            return null;
        }
        return new PeerVendorRef(peer, split[0], split[1].isEmpty() ? null : split[1], false);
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
     * Resolves peer name, kind (local model, remote/subscription provider model, or peer subagent),
     * and remote model id from either:
     * <ul>
     *   <li>{@code baseUrl = "peer://<peerName>"} + {@code model = "<modelId>"}</li>
     *   <li>{@code model = "<peerName>/<modelId>"} (supports HuggingFace repo ids like {@code gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF})</li>
     *   <li>{@code model = "<peerName>/<provider>[:<auth>]/<modelId>"} (e.g. {@code macbook/anthropic:oauth/claude-sonnet-4-6})</li>
     *   <li>{@code model = "<peerName>/subagent/<agent>[/<model>]"} (e.g. {@code macbook/subagent/kompile})</li>
     * </ul>
     */
    public static PeerModelSpec parseSpec(String baseUrl, String model) {
        return parseProviderSpec(null, baseUrl, model, null);
    }

    /**
     * Resolves a peer model/provider/subagent spec, also accepting a peer-scoped provider id
     * ({@code peer:<peer>/<provider>[:<auth>]} or {@code peer:<peer>/subagent}) alongside {@code model}.
     */
    public static PeerModelSpec parseProviderSpec(String provider, String baseUrl, String model, String authMethod) {
        String cleanModel = model == null ? "" : model.trim();
        String cleanBase = baseUrl == null ? "" : baseUrl.trim();
        String cleanAuth = authMethod == null ? "" : authMethod.trim().toLowerCase(Locale.ROOT);
        if ("none".equals(cleanAuth) || "provider-default".equals(cleanAuth)) {
            cleanAuth = "";
        }

        PeerVendorRef vendorRef = parsePeerVendorId(provider);
        if (vendorRef != null) {
            if (vendorRef.subagent()) {
                String inner = cleanModel;
                String peerPrefix = vendorRef.peerName() + "/";
                if (inner.startsWith(peerPrefix)) inner = inner.substring(peerPrefix.length());
                if (inner.startsWith("subagent/")) inner = inner.substring("subagent/".length());
                if (inner.isEmpty()) inner = "kompile";
                int slash = inner.indexOf('/');
                if (slash > 0 && slash < inner.length() - 1) {
                    return new PeerModelSpec(vendorRef.peerName(), inner.substring(slash + 1).trim(),
                            Kind.SUBAGENT, "subagent", "native", inner.substring(0, slash).trim());
                }
                return new PeerModelSpec(vendorRef.peerName(), inner, Kind.SUBAGENT, "subagent", "native", inner);
            }
            if (cleanModel.isEmpty()) {
                return null;
            }
            // Strip optional redundant "<peer>/" or "<provider>[:<auth>]/" prefix on model.
            String inner = cleanModel;
            String peerPrefix = vendorRef.peerName() + "/";
            if (inner.startsWith(peerPrefix)) inner = inner.substring(peerPrefix.length());
            String routePrefix = vendorRef.remoteAuthMethod() != null && !vendorRef.remoteAuthMethod().isBlank()
                    ? vendorRef.remoteProvider() + ":" + vendorRef.remoteAuthMethod() + "/"
                    : vendorRef.remoteProvider() + "/";
            if (inner.startsWith(routePrefix)) {
                inner = inner.substring(routePrefix.length());
            } else if (inner.startsWith(vendorRef.remoteProvider() + "/")) {
                inner = inner.substring(vendorRef.remoteProvider().length() + 1);
            }
            if (inner.isBlank()) return null;
            String effectiveAuth = !cleanAuth.isEmpty() ? cleanAuth : vendorRef.remoteAuthMethod();
            return new PeerModelSpec(vendorRef.peerName(), inner, Kind.PROVIDER,
                    vendorRef.remoteProvider(), effectiveAuth, null);
        }

        String peer = null;
        String inner = null;
        if (cleanBase.startsWith("peer://")) {
            String p = cleanBase.substring("peer://".length());
            int slash = p.indexOf('/');
            if (slash >= 0) {
                p = p.substring(0, slash);
            }
            p = p.trim();
            if (!p.isEmpty() && !cleanModel.isEmpty()) {
                String prefix = p + "/";
                String rem = cleanModel.startsWith(prefix) ? cleanModel.substring(prefix.length()) : cleanModel;
                if (!rem.isBlank()) {
                    peer = p;
                    inner = rem.trim();
                }
            }
        }
        if (peer == null) {
            int slash = cleanModel.indexOf('/');
            if (slash > 0 && slash < cleanModel.length() - 1) {
                peer = cleanModel.substring(0, slash).trim();
                inner = cleanModel.substring(slash + 1).trim();
            }
        }
        if (peer == null || peer.isEmpty() || inner == null || inner.isEmpty()) {
            return null;
        }
        return classifyPeerRemainder(peer, inner, cleanAuth);
    }

    private static PeerModelSpec classifyPeerRemainder(String peer, String remainder, String fallbackAuth) {
        if (remainder.toLowerCase(Locale.ROOT).startsWith("subagent/")) {
            String after = remainder.substring("subagent/".length()).trim();
            if (after.isEmpty()) {
                return new PeerModelSpec(peer, "kompile", Kind.SUBAGENT, "subagent", "native", "kompile");
            }
            int slash = after.indexOf('/');
            if (slash > 0 && slash < after.length() - 1) {
                return new PeerModelSpec(peer, after.substring(slash + 1).trim(),
                        Kind.SUBAGENT, "subagent", "native", after.substring(0, slash).trim());
            }
            return new PeerModelSpec(peer, after, Kind.SUBAGENT, "subagent", "native", after);
        }
        int slash = remainder.indexOf('/');
        if (slash > 0 && slash < remainder.length() - 1) {
            String firstSeg = remainder.substring(0, slash).trim();
            String rest = remainder.substring(slash + 1).trim();
            if (PeerRemoteProviderSupport.isRemoteProviderSegment(firstSeg) && !rest.isEmpty()) {
                String[] split = PeerRemoteProviderSupport.splitProviderAndAuth(firstSeg);
                String auth = !split[1].isEmpty() ? split[1] : (fallbackAuth.isEmpty() ? null : fallbackAuth);
                return new PeerModelSpec(peer, rest, Kind.PROVIDER, split[0], auth, null);
            }
        }
        return new PeerModelSpec(peer, remainder, Kind.LOCAL, null, null, null);
    }

    /** Lists exposed local models, remote/subscription provider models, and subagents on a single paired peer. */
    public static ObjectNode listPeerModels(Path home, String peerName) throws IOException {
        SyncPeerStore store = new SyncPeerStore(home);
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!isTlsPeer(peer)) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer.");
        }
        String address = peer.path("address").asText("");
        try (PeerConnection conn = PeerReconnector.openPeerWithReconnect(
                home, peerName, DISCOVERY_CONNECT_TIMEOUT_MS, DISCOVERY_READ_TIMEOUT_MS, 1, true)) {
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
            out.put("allowModels", resp.path("allowModels").asBoolean(true));
            out.put("allowProviders", resp.path("allowProviders").asBoolean(false));
            if (resp.has("exposedProviders") && resp.path("exposedProviders").isArray()) {
                out.set("exposedProviders", resp.path("exposedProviders").deepCopy());
            }
            ArrayNode models = out.putArray("models");
            for (JsonNode m : resp.path("models")) {
                if (m.isObject()) {
                    ObjectNode copy = ((ObjectNode) m).deepCopy();
                    String rawId = copy.path("id").asText("");
                    copy.put("peer", peerName);
                    copy.put("remoteModelId", rawId);
                    copy.put("qualifiedId", peerName + "/" + rawId);
                    if (!copy.has("kind")) {
                        copy.put("kind", "local");
                    }
                    models.add(copy);
                }
            }
            ArrayNode providers = out.putArray("providers");
            for (JsonNode p : resp.path("providers")) {
                if (p.isObject()) {
                    ObjectNode copy = ((ObjectNode) p).deepCopy();
                    String routePrefix = copy.path("routePrefix").asText(copy.path("provider").asText(""));
                    copy.put("peer", peerName);
                    copy.put("peerVendorId", "peer:" + peerName + "/" + routePrefix);
                    providers.add(copy);
                }
            }
            ArrayNode subagents = out.putArray("subagents");
            for (JsonNode s : resp.path("subagents")) {
                if (s.isObject()) {
                    ObjectNode copy = ((ObjectNode) s).deepCopy();
                    String rawId = copy.path("id").asText("");
                    copy.put("peer", peerName);
                    copy.put("qualifiedId", peerName + "/" + rawId);
                    copy.put("peerVendorId", "peer:" + peerName + "/subagent");
                    subagents.add(copy);
                }
            }
            out.put("count", models.size());
            return out;
        }
    }

    /** Short-TTL cached wrapper around {@link #discoverAllPeerModels(Path)} for fast catalog/picker reads. */
    public static ObjectNode discoverAllPeerModelsCached(Path home) {
        Path norm = home.toAbsolutePath().normalize();
        long now = System.currentTimeMillis();
        DiscoveryCacheEntry entry = DISCOVERY_CACHE.get(norm);
        if (entry != null && (now - entry.cachedAtMs()) < DISCOVERY_CACHE_TTL_MS) {
            return entry.payload().deepCopy();
        }
        ObjectNode fresh = discoverAllPeerModels(norm);
        DISCOVERY_CACHE.put(norm, new DiscoveryCacheEntry(now, fresh.deepCopy()));
        return fresh;
    }

    /** Probes all registered TLS peers in parallel and aggregates every exposed local model, remote provider, and subagent. */
    public static ObjectNode discoverAllPeerModels(Path home) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        ArrayNode peersNode = out.putArray("peers");
        ArrayNode allModels = out.putArray("models");
        ArrayNode allProviders = out.putArray("providers");
        ArrayNode allSubagents = out.putArray("subagents");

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
                        err.putArray("providers");
                        err.putArray("subagents");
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
                        for (JsonNode p : pRes.path("providers")) {
                            allProviders.add(p);
                        }
                        for (JsonNode s : pRes.path("subagents")) {
                            allSubagents.add(s);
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
                                                  Consumer<String> deltaConsumer) throws IOException {
        return chatStreaming(home, peerName, modelId, null, null, requestPayload, timeout, deltaConsumer, null);
    }

    /**
     * Executes one chat turn over mTLS targeting either a peer's local model or an exposed remote
     * subscription provider ({@code remoteProvider} / {@code remoteAuthMethod}), streaming both
     * content deltas and thinking deltas live.
     */
    public static ChatProxyResponse chatStreaming(Path home,
                                                  String peerName,
                                                  String modelId,
                                                  String remoteProvider,
                                                  String remoteAuthMethod,
                                                  ObjectNode requestPayload,
                                                  Duration timeout,
                                                  Consumer<String> deltaConsumer,
                                                  Consumer<String> thinkingConsumer) throws IOException {
        SyncPeerStore store = new SyncPeerStore(home);
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!isTlsPeer(peer)) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer.");
        }
        int readMs = (int) Math.max(30_000L, Math.min(timeout != null ? timeout.toMillis() : 290_000L, 300_000L));
        try (PeerConnection conn = PeerReconnector.openPeerWithReconnect(
                home, peerName, CHAT_CONNECT_TIMEOUT_MS, readMs, 1, true)) {
            boolean wantStream = deltaConsumer != null || thinkingConsumer != null;
            if (wantStream) {
                ObjectNode streamReq = SyncProtocol.request(1, PeerModelHandler.OP_MODEL_CHAT_STREAM)
                        .put("model", modelId);
                if (remoteProvider != null && !remoteProvider.isBlank()) {
                    streamReq.put("remoteProvider", remoteProvider);
                }
                if (remoteAuthMethod != null && !remoteAuthMethod.isBlank()) {
                    streamReq.put("authMethod", remoteAuthMethod);
                }
                streamReq.set("request", requestPayload);
                java.util.concurrent.atomic.AtomicBoolean sawDelta = new java.util.concurrent.atomic.AtomicBoolean(false);
                JsonNode resp = conn.requestStreaming(streamReq, frame -> {
                    String event = frame.path("event").asText("");
                    String text = frame.path("text").asText("");
                    if (text.isEmpty()) return;
                    if ("delta".equals(event) && deltaConsumer != null) {
                        sawDelta.set(true);
                        deltaConsumer.accept(text);
                    } else if ("thinking".equals(event) && thinkingConsumer != null) {
                        sawDelta.set(true);
                        thinkingConsumer.accept(text);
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
                if (!errMsg.toLowerCase(Locale.ROOT).contains("unsupported")) {
                    throw new IOException("Peer '" + peerName + "' model chat failed: " + errMsg);
                }
                // Older peer listener without model_chat_stream — fall back cleanly to model_chat.
                ObjectNode fallbackReq = SyncProtocol.request(2, PeerModelHandler.OP_MODEL_CHAT)
                        .put("model", modelId);
                if (remoteProvider != null && !remoteProvider.isBlank()) {
                    fallbackReq.put("remoteProvider", remoteProvider);
                }
                if (remoteAuthMethod != null && !remoteAuthMethod.isBlank()) {
                    fallbackReq.put("authMethod", remoteAuthMethod);
                }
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
            if (remoteProvider != null && !remoteProvider.isBlank()) {
                req.put("remoteProvider", remoteProvider);
            }
            if (remoteAuthMethod != null && !remoteAuthMethod.isBlank()) {
                req.put("authMethod", remoteAuthMethod);
            }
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

    /**
     * Executes a full Kompile or vendor CLI subagent/chat session on {@code peerName} over mTLS,
     * streaming live output deltas back and copying the remote transcript into this peer's local
     * conversation store ({@code <home>/conversations/} + {@link ChatWorkspaceStore}).
     */
    public static SubagentRunProxyResponse runPeerSubagentStreaming(
            Path home,
            Path localWorkDir,
            String peerName,
            ObjectNode subagentRequest,
            Duration timeout,
            Consumer<String> deltaConsumer,
            Consumer<String> statusConsumer) throws IOException {
        SyncPeerStore store = new SyncPeerStore(home);
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!isTlsPeer(peer)) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer.");
        }
        int readMs = (int) Math.max(60_000L, Math.min(timeout != null ? timeout.toMillis() : 300_000L, 600_000L));
        try (PeerConnection conn = PeerReconnector.openPeerWithReconnect(
                home, peerName, CHAT_CONNECT_TIMEOUT_MS, readMs, 1, true)) {
            ObjectNode req = SyncProtocol.request(1, PeerModelHandler.OP_MODEL_SUBAGENT_RUN);
            if (subagentRequest != null) {
                subagentRequest.fields().forEachRemaining(e -> {
                    if (!"id".equals(e.getKey()) && !"op".equals(e.getKey())) {
                        req.set(e.getKey(), e.getValue().deepCopy());
                    }
                });
            }
            req.put("stream", deltaConsumer != null || statusConsumer != null);

            java.util.concurrent.atomic.AtomicBoolean sawDelta = new java.util.concurrent.atomic.AtomicBoolean(false);
            JsonNode resp = conn.requestStreaming(req, frame -> {
                String event = frame.path("event").asText("");
                String text = frame.path("text").asText("");
                if (text.isEmpty()) return;
                if ("delta".equals(event) && deltaConsumer != null) {
                    sawDelta.set(true);
                    deltaConsumer.accept(text);
                } else if ("status".equals(event) && statusConsumer != null) {
                    statusConsumer.accept(text);
                }
            });
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException("Peer '" + peerName + "' subagent execution failed: "
                        + resp.path("error").asText("unknown error"));
            }

            String output = resp.path("output").asText("");
            String remoteSessionId = resp.path("remoteSessionId").asText("");
            String agent = resp.path("agent").asText(req.path("agent").asText("kompile"));
            String provider = resp.path("provider").asText(req.path("provider").asText(""));
            String model = resp.path("model").asText(req.path("model").asText(""));
            String via = resp.path("via").asText("peer-subagent");
            boolean streamedLive = resp.path("streamedLive").asBoolean(sawDelta.get());

            CopiedTranscript copied = copyRemoteSubagentTranscript(
                    home, localWorkDir, peerName, agent, provider, model,
                    req.path("description").asText("Peer subagent (" + peerName + ")"),
                    remoteSessionId, resp.path("transcriptJsonl").asText(""), resp.path("transcriptTurns"));

            return new SubagentRunProxyResponse(
                    output,
                    peerName,
                    remoteSessionId,
                    copied.localSessionId(),
                    agent,
                    provider,
                    model,
                    copied.turnsCopied(),
                    streamedLive,
                    via);
        }
    }

    private record CopiedTranscript(String localSessionId, int turnsCopied) { }

    private static CopiedTranscript copyRemoteSubagentTranscript(
            Path home,
            Path localWorkDir,
            String peerName,
            String agent,
            String provider,
            String model,
            String title,
            String remoteSessionId,
            String transcriptJsonl,
            JsonNode transcriptTurns) {
        String localSessionId = "peer-subagent-" + UUID.randomUUID();
        int turnsCopied = 0;
        try {
            Path normHome = home.toAbsolutePath().normalize();
            Path canonicalWorkDir = localWorkDir != null
                    ? localWorkDir.toAbsolutePath().normalize()
                    : Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();

            ChatHistory history = new ChatHistory(localSessionId, normHome);
            Path transcriptFile = history.getTranscriptFile();
            if (transcriptFile.getParent() != null) {
                Files.createDirectories(transcriptFile.getParent());
            }

            if (transcriptJsonl != null && !transcriptJsonl.isBlank()) {
                Files.writeString(transcriptFile, transcriptJsonl, StandardCharsets.UTF_8);
                turnsCopied = transcriptTurns != null && transcriptTurns.isArray() ? transcriptTurns.size() : 1;
            } else if (transcriptTurns != null && transcriptTurns.isArray() && !transcriptTurns.isEmpty()) {
                String agentLabel = (provider != null && !provider.isBlank()) ? provider : agent;
                try {
                    history.open(null, agentLabel, false, canonicalWorkDir);
                    history.logSystem("Copied from peer '" + peerName + "'"
                            + (remoteSessionId != null && !remoteSessionId.isBlank()
                            ? " (remote session " + remoteSessionId + ")" : "")
                            + " [agent=" + agent
                            + (provider != null && !provider.isBlank() ? ", provider=" + provider : "")
                            + (model != null && !model.isBlank() ? ", model=" + model : "") + "]");
                    for (JsonNode turn : transcriptTurns) {
                        String role = turn.path("role").asText("").trim().toLowerCase(Locale.ROOT);
                        String content = turn.path("content").asText("");
                        if ("user".equals(role)) {
                            history.logUserMessage(content);
                            turnsCopied++;
                        } else if ("assistant".equals(role)) {
                            history.logAssistantMessage(content, 0, 0);
                            turnsCopied++;
                        } else if ("system".equals(role) && !content.isBlank()) {
                            history.logSystem(content);
                        }
                    }
                } finally {
                    history.close();
                }
            }

            if (title != null && !title.isBlank() && Files.isRegularFile(transcriptFile)) {
                KompileTranscriptFormat.writeTitleOverride(transcriptFile, title + " [" + peerName + "]");
            }

            if (localWorkDir != null && Files.isDirectory(localWorkDir)) {
                ChatWorkspaceStore workspaceStore = new ChatWorkspaceStore(normHome.resolve("chat-workspace.json"));
                ChatWorkspaceStore.Project project = workspaceStore.register(canonicalWorkDir);
                ChatWorkspaceStore.Chat chat = workspaceStore.createChat(
                        project.id(), title + " [" + peerName + "]", "standard", null, localSessionId);
                String routeLabel = "peer:" + peerName + "/subagent/" + agent;
                workspaceStore.recordRoute(canonicalWorkDir, chat.id(), routeLabel);
            }
        } catch (Exception ignored) {
            // Transcript copy is best-effort; never drop the completed subagent result.
        }
        return new CopiedTranscript(localSessionId, turnsCopied);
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
        int readMs = (int) Math.max(30_000L, Math.min(timeout != null ? timeout.toMillis() : 180_000L, 300_000L));
        try (PeerConnection conn = PeerReconnector.openPeerWithReconnect(
                home, peerName, CHAT_CONNECT_TIMEOUT_MS, readMs, 1, true)) {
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
