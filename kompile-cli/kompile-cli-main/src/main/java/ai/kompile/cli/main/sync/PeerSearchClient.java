/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Federated search and read client combining local search with server-side search
 * across registered TLS {@link PeerConnection} peers — zero file transfer required.
 */
public final class PeerSearchClient {

    private static final int PEER_QUERY_TIMEOUT_SECONDS = 15;

    private PeerSearchClient() { }

    public record SearchResult(
            List<ObjectNode> localHits,
            List<ObjectNode> peerHits,
            List<String> peersQueried,
            Map<String, String> peerErrors) {

        public List<ObjectNode> allHits() {
            List<ObjectNode> all = new ArrayList<>(localHits.size() + peerHits.size());
            all.addAll(localHits);
            all.addAll(peerHits);
            all.sort(Comparator
                    .comparingDouble((ObjectNode n) -> n.path("score").asDouble(0.0)).reversed()
                    .thenComparing(n -> n.path("source").asText("")));
            return all;
        }
    }

    /** Lists all registered TLS peer names (peers with a pinned {@code tls://} address). */
    public static List<String> listTlsPeers(Path kompileHome) throws IOException {
        SyncPeerStore store = new SyncPeerStore(kompileHome);
        List<String> tlsPeers = new ArrayList<>();
        for (String name : store.listPeers()) {
            Optional<ObjectNode> peerOpt = store.loadPeer(name);
            if (peerOpt.isPresent()) {
                ObjectNode p = peerOpt.get();
                if (!p.path("inboundOnly").asBoolean(false)
                        && p.path("address").asText("").startsWith("tls://")
                        && !p.path("tokenFile").asText("").isBlank()) {
                    tlsPeers.add(name);
                }
            }
        }
        return tlsPeers;
    }

    /**
     * Executes federated search across optional local state and zero or more registered TLS peers.
     *
     * @param kompileHome local Kompile home (also where registered peers live)
     * @param workDir     optional local project working directory
     * @param peerFilter  {@code null} or {@code "all"} to query all registered TLS peers;
     *                    {@code "none"} for local-only; or a specific registered peer name
     * @param includeLocal whether to include local search results
     * @param requestParams search parameters ({@code query}, {@code components}, {@code limit},
     *                      {@code memoryType}, {@code agent}, {@code project}, {@code since},
     *                      {@code until}, {@code regex}, {@code caseSensitive})
     */
    public static SearchResult search(Path kompileHome,
                                      Path workDir,
                                      String peerFilter,
                                      boolean includeLocal,
                                      ObjectNode requestParams) throws IOException {
        Path normalizedHome = kompileHome.toAbsolutePath().normalize();
        List<ObjectNode> localHits = new ArrayList<>();
        if (includeLocal) {
            SyncPaths localMounts = SyncPaths.configured(normalizedHome, SyncScope.GLOBAL, null);
            PeerSearchHandler localHandler = new PeerSearchHandler(
                    localMounts, workDir, SyncCatalog.COMPONENTS, true);
            ObjectNode localReq = requestParams.deepCopy();
            localReq.put("id", 1).put("op", PeerSearchHandler.OP_SEARCH);
            ObjectNode localResp = localHandler.handle(localReq);
            if (localResp.path("ok").asBoolean(false)) {
                for (JsonNode h : localResp.path("hits")) {
                    if (h.isObject()) {
                        ObjectNode copy = ((ObjectNode) h).deepCopy();
                        copy.put("source", "local");
                        localHits.add(copy);
                    }
                }
            }
        }

        List<String> targetPeers = resolveTargetPeers(normalizedHome, peerFilter);
        List<ObjectNode> peerHits = new ArrayList<>();
        Map<String, String> peerErrors = new LinkedHashMap<>();
        if (!targetPeers.isEmpty()) {
            SyncPeerStore store = new SyncPeerStore(normalizedHome);
            List<String> validTargets = new ArrayList<>();
            for (String peerName : targetPeers) {
                Optional<ObjectNode> peerOpt = store.loadPeer(peerName);
                if (peerOpt.isPresent() && PeerIdentityGuard.isSelfPeer(normalizedHome, peerOpt.get())) {
                    peerErrors.put(peerName, "Skipped: points to this same Kompile home (self/duplicate peer).");
                    continue;
                }
                validTargets.add(peerName);
            }
            targetPeers = validTargets;
        }
        if (!targetPeers.isEmpty()) {
            SyncPeerStore store = new SyncPeerStore(normalizedHome);
            int threads = Math.min(targetPeers.size(), 4);
            ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "kompile-peer-search");
                t.setDaemon(true);
                return t;
            });
            try {
                Map<String, Future<List<ObjectNode>>> futures = new LinkedHashMap<>();
                for (String peerName : targetPeers) {
                    Callable<List<ObjectNode>> task = () -> querySinglePeer(store, peerName, requestParams);
                    futures.put(peerName, pool.submit(task));
                }
                for (Map.Entry<String, Future<List<ObjectNode>>> entry : futures.entrySet()) {
                    String peerName = entry.getKey();
                    try {
                        peerHits.addAll(entry.getValue().get(PEER_QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS));
                    } catch (Exception e) {
                        Throwable cause = e.getCause() != null ? e.getCause() : e;
                        peerErrors.put(peerName, cause.getMessage() != null ? cause.getMessage() : cause.toString());
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        return new SearchResult(localHits, peerHits, targetPeers, peerErrors);
    }

    /** Reads a bounded line page of an exposed file directly from a paired TLS peer without saving locally. */
    public static ObjectNode readFromPeer(Path kompileHome,
                                          String peerName,
                                          String component,
                                          String path,
                                          String scope,
                                          int offset,
                                          int limit) throws IOException {
        SyncPeerStore store = new SyncPeerStore(kompileHome.toAbsolutePath().normalize());
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!peer.hasNonNull("address")) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer (no tls:// address).");
        }
        try (PeerConnection conn = new PeerConnection(
                peer.path("address").asText(),
                peer.path("fingerprint").asText(),
                PeerTls.readSecret(Path.of(peer.path("tokenFile").asText())))) {
            ObjectNode req = SyncProtocol.request(1, PeerSearchHandler.OP_READ)
                    .put("component", component)
                    .put("path", path)
                    .put("scope", scope == null || scope.isBlank() ? "global" : scope)
                    .put("offset", Math.max(1, offset))
                    .put("limit", limit <= 0 ? 200 : limit);
            JsonNode resp = conn.request(req);
            ObjectNode result = (resp instanceof ObjectNode o) ? o.deepCopy() : SyncProtocol.ok(1);
            result.put("peer", peerName);
            return result;
        }
    }

    /** Lists exposed inventory items for one component on a paired TLS peer. */
    public static List<ObjectNode> listFromPeer(Path kompileHome,
                                                String peerName,
                                                String component) throws IOException {
        SyncPeerStore store = new SyncPeerStore(kompileHome.toAbsolutePath().normalize());
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!peer.hasNonNull("address")) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer (no tls:// address).");
        }
        try (PeerConnection conn = new PeerConnection(
                peer.path("address").asText(),
                peer.path("fingerprint").asText(),
                PeerTls.readSecret(Path.of(peer.path("tokenFile").asText())))) {
            ObjectNode req = SyncProtocol.request(1, SyncProtocol.OP_INVENTORY)
                    .put("scope", SyncScope.GLOBAL);
            req.putArray("components").add(component);
            JsonNode resp = conn.request(req);
            List<ObjectNode> items = new ArrayList<>();
            JsonNode compNode = resp.path("inventory").path(component);
            if (compNode.isArray()) {
                for (JsonNode entry : compNode) {
                    if (entry.isObject()) {
                        items.add(((ObjectNode) entry).deepCopy());
                    }
                }
            }
            return items;
        }
    }

    /** Writes one component file directly to a writable paired TLS peer via {@code apply}. */
    public static ObjectNode writeToPeer(Path kompileHome,
                                         String peerName,
                                         String component,
                                         String path,
                                         byte[] bytes) throws IOException {
        SyncPeerStore store = new SyncPeerStore(kompileHome.toAbsolutePath().normalize());
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!peer.hasNonNull("address")) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer (no tls:// address).");
        }
        String sha256 = SyncSession.sha256(bytes);
        long now = System.currentTimeMillis();
        try (PeerConnection conn = new PeerConnection(
                peer.path("address").asText(),
                peer.path("fingerprint").asText(),
                PeerTls.readSecret(Path.of(peer.path("tokenFile").asText())))) {
            ObjectNode req = SyncProtocol.request(1, SyncProtocol.OP_APPLY)
                    .put("action", "write")
                    .put("dataBase64", Base64.getEncoder().encodeToString(bytes));
            req.putObject("entry")
                    .put("component", component)
                    .put("path", path)
                    .put("size", bytes.length)
                    .put("mtimeMillis", now)
                    .put("sha256", sha256);
            JsonNode resp = conn.request(req);
            ObjectNode out = (resp instanceof ObjectNode o) ? o.deepCopy() : SyncProtocol.ok(1);
            out.put("peer", peerName).put("sha256", sha256).put("size", bytes.length);
            return out;
        }
    }

    /** Deletes one component file on a writable paired TLS peer via {@code apply}. */
    public static ObjectNode deleteFromPeer(Path kompileHome,
                                            String peerName,
                                            String component,
                                            String path) throws IOException {
        SyncPeerStore store = new SyncPeerStore(kompileHome.toAbsolutePath().normalize());
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!peer.hasNonNull("address")) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer (no tls:// address).");
        }
        try (PeerConnection conn = new PeerConnection(
                peer.path("address").asText(),
                peer.path("fingerprint").asText(),
                PeerTls.readSecret(Path.of(peer.path("tokenFile").asText())))) {
            ObjectNode req = SyncProtocol.request(1, SyncProtocol.OP_APPLY)
                    .put("action", "delete");
            req.putObject("entry")
                    .put("component", component)
                    .put("path", path)
                    .put("size", 0)
                    .put("mtimeMillis", System.currentTimeMillis())
                    .put("sha256", "");
            JsonNode resp = conn.request(req);
            return (resp instanceof ObjectNode o) ? o.deepCopy() : SyncProtocol.ok(1);
        }
    }

    /** Formats a federated search response as a JSON object for {@link PeerService}. */
    public static ObjectNode toJsonResult(String query, SearchResult result, int limit) {
        ObjectNode out = PeerService.ok().put("query", query);
        ArrayNode hitsArray = out.putArray("hits");
        List<ObjectNode> merged = result.allHits();
        if (limit > 0 && merged.size() > limit) {
            merged = merged.subList(0, limit);
        }
        merged.forEach(hitsArray::add);
        out.put("localMatches", result.localHits().size());
        out.put("peerMatches", result.peerHits().size());
        out.set("peersQueried", SyncProtocol.mapper().valueToTree(result.peersQueried()));
        if (!result.peerErrors().isEmpty()) {
            out.set("peerErrors", SyncProtocol.mapper().valueToTree(result.peerErrors()));
        }
        return out;
    }

    private static List<ObjectNode> querySinglePeer(SyncPeerStore store, String peerName, ObjectNode params) throws IOException {
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!peer.hasNonNull("address")) {
            throw new IOException("Peer is SSH-only (no tls:// address).");
        }
        try (PeerConnection conn = new PeerConnection(
                peer.path("address").asText(),
                peer.path("fingerprint").asText(),
                PeerTls.readSecret(Path.of(peer.path("tokenFile").asText())))) {
            ObjectNode req = params.deepCopy();
            req.put("id", 1).put("op", PeerSearchHandler.OP_SEARCH);
            JsonNode resp = conn.request(req);
            List<ObjectNode> hits = new ArrayList<>();
            for (JsonNode h : resp.path("hits")) {
                if (h.isObject()) {
                    ObjectNode copy = ((ObjectNode) h).deepCopy();
                    copy.put("peer", peerName);
                    copy.put("source", "peer:" + peerName);
                    hits.add(copy);
                }
            }
            return hits;
        }
    }

    private static List<String> resolveTargetPeers(Path kompileHome, String peerFilter) throws IOException {
        if ("none".equalsIgnoreCase(peerFilter)) {
            return List.of();
        }
        if (peerFilter == null || peerFilter.isBlank() || "all".equalsIgnoreCase(peerFilter)) {
            return listTlsPeers(kompileHome);
        }
        SyncPeerStore store = new SyncPeerStore(kompileHome);
        ObjectNode peer = store.loadPeer(peerFilter)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerFilter));
        if (!peer.hasNonNull("address")) {
            throw new IOException("Peer '" + peerFilter + "' is not a TLS peer (no tls:// address).");
        }
        return List.of(peerFilter);
    }
}
