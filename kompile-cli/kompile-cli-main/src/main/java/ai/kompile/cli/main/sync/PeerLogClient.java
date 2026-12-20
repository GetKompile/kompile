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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.ProcessLogBrowser;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Federated log browsing client combining local {@link ProcessLogBrowser} logs with
 * authenticated mTLS peer logs via {@link PeerLogHandler}.
 *
 * <p>Remote log IDs use the self-describing format {@code peer:<peerName>/<remoteLogId>}
 * (e.g. {@code peer:spark/subprocess:model-serving/run-123.log}), so any UI viewer, CLI
 * command, or raw HTTP log link works identically across local and paired remote hosts.</p>
 */
public final class PeerLogClient {

    public static final String PEER_LOG_PREFIX = "peer:";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_PEER_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,119}$");
    private static final int CONNECT_TIMEOUT_MS = 3_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int FEDERATED_TIMEOUT_SECONDS = 15;

    private PeerLogClient() { }

    public record PeerLogRef(String peer, String remoteLogId) { }

    public static String qualifyLogId(String peerName, String remoteLogId) {
        return PEER_LOG_PREFIX + peerName.trim() + "/" + remoteLogId.trim();
    }

    /**
     * Parses a host-qualified peer log ID of the form {@code peer:<peerName>/<remoteLogId>}.
     */
    public static Optional<PeerLogRef> parsePeerLogId(String logId) {
        if (logId == null) {
            return Optional.empty();
        }
        String trimmed = logId.trim();
        if (!trimmed.startsWith(PEER_LOG_PREFIX)) {
            return Optional.empty();
        }
        String rest = trimmed.substring(PEER_LOG_PREFIX.length());
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash + 1 >= rest.length()) {
            throw new IllegalArgumentException("Invalid peer log ID (expected peer:<peer>/<logId>): " + logId);
        }
        String peer = rest.substring(0, slash).trim();
        String remoteLogId = rest.substring(slash + 1).trim();
        if (!SAFE_PEER_NAME.matcher(peer).matches()) {
            throw new IllegalArgumentException("Invalid peer name in log ID: " + peer);
        }
        if (remoteLogId.isBlank() || remoteLogId.contains("..") || remoteLogId.contains("\\") || remoteLogId.contains("\0")) {
            throw new IllegalArgumentException("Invalid remote log ID: " + remoteLogId);
        }
        return Optional.of(new PeerLogRef(peer, remoteLogId));
    }

    /** Lists registered TLS peers eligible for remote log browsing. */
    public static List<String> listTlsPeers(Path kompileHome) {
        try {
            return PeerSearchClient.listTlsPeers(kompileHome);
        } catch (IOException ignored) {
            return List.of();
        }
    }

    /** Lists managed logs on one registered TLS peer. */
    public static ObjectNode listPeerLogs(Path kompileHome,
                                          String peerName,
                                          String scope,
                                          String query,
                                          int offset,
                                          int limit) throws IOException {
        String cleanPeer = validatePeerName(peerName);
        ObjectNode peer = loadTlsPeer(kompileHome, cleanPeer);
        String address = peer.path("address").asText("");
        String fingerprint = peer.path("fingerprint").asText("");
        String token = PeerTls.readSecret(Path.of(peer.path("tokenFile").asText("")));
        try (PeerConnection conn = new PeerConnection(address, fingerprint, token)
                .withTimeouts(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)) {
            ObjectNode req = SyncProtocol.request(1, PeerLogHandler.OP_LOGS_LIST)
                    .put("scope", scope == null || scope.isBlank() ? ProcessLogBrowser.SCOPE_ALL : scope)
                    .put("query", query == null ? "" : query)
                    .put("offset", Math.max(0, offset))
                    .put("limit", Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200)));
            JsonNode resp = conn.request(req);
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException("Peer '" + cleanPeer + "' log listing failed: "
                        + resp.path("error").asText("unknown error"));
            }
            String hostname = resp.path("hostname").asText(cleanPeer);
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("peer", cleanPeer);
            out.put("hostname", hostname);
            out.put("scope", resp.path("scope").asText(ProcessLogBrowser.SCOPE_ALL));
            out.put("query", resp.path("query").asText(""));
            out.put("totalCount", resp.path("totalCount").asInt(0));
            out.put("offset", resp.path("offset").asInt(0));
            out.put("limit", resp.path("limit").asInt(50));
            out.put("hasMore", resp.path("hasMore").asBoolean(false));
            out.set("scopes", resp.has("scopes") ? resp.get("scopes") : MAPPER.valueToTree(ProcessLogBrowser.SCOPES));
            out.set("peers", MAPPER.valueToTree(listTlsPeers(kompileHome)));
            ArrayNode qualifiedLogs = out.putArray("logs");
            for (JsonNode entry : resp.path("logs")) {
                if (!entry.isObject()) continue;
                ObjectNode copy = ((ObjectNode) entry).deepCopy();
                String remoteId = copy.path("logId").asText("");
                copy.put("peer", cleanPeer);
                copy.put("hostname", hostname);
                copy.put("remoteLogId", remoteId);
                copy.put("logId", qualifyLogId(cleanPeer, remoteId));
                qualifiedLogs.add(copy);
            }
            out.put("count", qualifiedLogs.size());
            return out;
        }
    }

    /**
     * Lists logs for {@code peerTarget}:
     * <ul>
     *   <li>{@code null}, blank, or {@code "local"} — local host only</li>
     *   <li>{@code "all"} — local host plus all registered TLS peers in parallel</li>
     *   <li>{@code "peers"} — all registered TLS peers (excluding local)</li>
     *   <li>{@code <peerName>} — that specific paired TLS peer</li>
     * </ul>
     */
    public static ObjectNode listFederatedLogs(Path kompileHome,
                                               Path workDir,
                                               String peerTarget,
                                               String scope,
                                               String query,
                                               int offset,
                                               int limit,
                                               CoordinationStateManager coordinator) throws IOException {
        String target = peerTarget == null || peerTarget.isBlank() ? "local" : peerTarget.trim();
        String lower = target.toLowerCase(Locale.ROOT);
        List<String> tlsPeers = listTlsPeers(kompileHome);
        int safeOffset = Math.max(0, offset);
        int safeLimit = limit <= 0 ? 50 : Math.min(limit, 200);

        if ("local".equals(lower)) {
            ObjectNode local = ProcessLogBrowser.listLogs(workDir, kompileHome, scope, query, safeOffset, safeLimit, coordinator);
            local.put("peer", "local");
            local.set("peers", MAPPER.valueToTree(tlsPeers));
            return local;
        }
        if (!"all".equals(lower) && !"peers".equals(lower)) {
            return listPeerLogs(kompileHome, target, scope, query, safeOffset, safeLimit);
        }

        boolean includeLocal = "all".equals(lower);
        int fetchLimit = Math.min(200, safeOffset + safeLimit);
        List<ObjectNode> combined = new ArrayList<>();
        Map<String, String> peerErrors = new LinkedHashMap<>();

        if (includeLocal) {
            ObjectNode local = ProcessLogBrowser.listLogs(workDir, kompileHome, scope, query, 0, fetchLimit, coordinator);
            for (JsonNode entry : local.path("logs")) {
                if (!entry.isObject()) continue;
                ObjectNode copy = ((ObjectNode) entry).deepCopy();
                copy.put("peer", "local");
                combined.add(copy);
            }
        }

        if (!tlsPeers.isEmpty()) {
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(tlsPeers.size(), 6), r -> {
                Thread t = new Thread(r, "kompile-peer-logs");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Callable<Map.Entry<String, Object>>> tasks = new ArrayList<>();
                for (String peerName : tlsPeers) {
                    tasks.add(() -> {
                        try {
                            return Map.entry(peerName, listPeerLogs(kompileHome, peerName, scope, query, 0, fetchLimit));
                        } catch (Exception e) {
                            return Map.entry(peerName, e.getMessage() != null ? e.getMessage() : e.toString());
                        }
                    });
                }
                List<Future<Map.Entry<String, Object>>> futures = pool.invokeAll(tasks, FEDERATED_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                for (int i = 0; i < futures.size(); i++) {
                    String peerName = tlsPeers.get(i);
                    Future<Map.Entry<String, Object>> f = futures.get(i);
                    if (f.isCancelled()) {
                        peerErrors.put(peerName, "Timed out querying peer logs");
                        continue;
                    }
                    try {
                        Map.Entry<String, Object> res = f.get();
                        if (res.getValue() instanceof ObjectNode node) {
                            for (JsonNode entry : node.path("logs")) {
                                if (entry.isObject()) {
                                    combined.add((ObjectNode) entry);
                                }
                            }
                        } else {
                            peerErrors.put(peerName, String.valueOf(res.getValue()));
                        }
                    } catch (Exception e) {
                        peerErrors.put(peerName, e.getMessage() != null ? e.getMessage() : e.toString());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                pool.shutdownNow();
            }
        }

        combined.sort(Comparator
                .comparing((ObjectNode n) -> n.path("modifiedAt").asText(""), Comparator.reverseOrder())
                .thenComparing(n -> n.path("logId").asText("")));

        int total = combined.size();
        int from = Math.min(safeOffset, total);
        int to = Math.min(from + safeLimit, total);

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("peer", lower);
        out.set("peers", MAPPER.valueToTree(tlsPeers));
        if (!peerErrors.isEmpty()) {
            ObjectNode errs = out.putObject("peerErrors");
            peerErrors.forEach(errs::put);
        }
        out.put("scope", scope == null || scope.isBlank() ? ProcessLogBrowser.SCOPE_ALL : scope);
        out.put("query", query == null ? "" : query.trim());
        out.put("totalCount", total);
        out.put("offset", safeOffset);
        out.put("limit", safeLimit);
        out.put("count", to - from);
        out.put("hasMore", to < total);
        out.set("scopes", MAPPER.valueToTree(ProcessLogBrowser.SCOPES));
        ArrayNode logsArr = out.putArray("logs");
        for (int i = from; i < to; i++) {
            logsArr.add(combined.get(i));
        }
        return out;
    }

    /** Reads, tails, searches, or greps a managed log file on a registered TLS peer. */
    public static ObjectNode readPeerLog(Path kompileHome,
                                         String peerName,
                                         String remoteLogId,
                                         String mode,
                                         long offset,
                                         int limit,
                                         int tailLines,
                                         String query,
                                         String pattern,
                                         Boolean caseInsensitive,
                                         int contextLines,
                                         int maxMatches) throws IOException {
        String cleanPeer = validatePeerName(peerName);
        if (remoteLogId == null || remoteLogId.isBlank()) {
            throw new IllegalArgumentException("logId is required.");
        }
        ObjectNode peer = loadTlsPeer(kompileHome, cleanPeer);
        String address = peer.path("address").asText("");
        String fingerprint = peer.path("fingerprint").asText("");
        String token = PeerTls.readSecret(Path.of(peer.path("tokenFile").asText("")));
        try (PeerConnection conn = new PeerConnection(address, fingerprint, token)
                .withTimeouts(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)) {
            ObjectNode req = SyncProtocol.request(1, PeerLogHandler.OP_LOG_READ)
                    .put("logId", remoteLogId.trim())
                    .put("mode", mode == null || mode.isBlank() ? ProcessLogBrowser.MODE_TAIL : mode);
            if (offset > 0) req.put("offset", offset);
            if (limit > 0) req.put("limit", limit);
            if (tailLines > 0) req.put("tail", tailLines);
            if (query != null && !query.isBlank()) req.put("query", query);
            if (pattern != null && !pattern.isBlank()) req.put("pattern", pattern);
            if (caseInsensitive != null) req.put("caseInsensitive", caseInsensitive);
            if (contextLines > 0) req.put("context", contextLines);
            if (maxMatches > 0) req.put("maxMatches", maxMatches);

            JsonNode resp = conn.request(req);
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException("Peer '" + cleanPeer + "' log read failed: "
                        + resp.path("error").asText("unknown error"));
            }
            ObjectNode out = resp.isObject() ? ((ObjectNode) resp).deepCopy() : MAPPER.createObjectNode();
            out.remove("id");
            out.put("ok", true);
            out.put("peer", cleanPeer);
            String resolvedRemoteId = out.path("logId").asText(remoteLogId.trim());
            out.put("remoteLogId", resolvedRemoteId);
            out.put("logId", qualifyLogId(cleanPeer, resolvedRemoteId));
            return out;
        }
    }

    /**
     * Streams the complete unmodified raw bytes of a managed log file on a registered TLS peer
     * directly to {@code out} using {@link PeerLogHandler#OP_LOG_CHUNK}, falling back to
     * paginated {@link PeerLogHandler#OP_LOG_READ} if talking to an older peer.
     */
    public static long streamPeerLog(Path kompileHome,
                                     String peerName,
                                     String remoteLogId,
                                     OutputStream out) throws IOException {
        return streamPeerLog(kompileHome, peerName, remoteLogId, out, PeerLogHandler.DEFAULT_CHUNK_BYTES);
    }

    static long streamPeerLog(Path kompileHome,
                              String peerName,
                              String remoteLogId,
                              OutputStream out,
                              int chunkBytes) throws IOException {
        String cleanPeer = validatePeerName(peerName);
        if (remoteLogId == null || remoteLogId.isBlank()) {
            throw new IllegalArgumentException("logId is required.");
        }
        if (out == null) {
            throw new IllegalArgumentException("out is required.");
        }
        int safeChunk = Math.max(1, Math.min(chunkBytes, PeerLogHandler.MAX_CHUNK_BYTES));
        ObjectNode peer = loadTlsPeer(kompileHome, cleanPeer);
        String address = peer.path("address").asText("");
        String fingerprint = peer.path("fingerprint").asText("");
        String token = PeerTls.readSecret(Path.of(peer.path("tokenFile").asText("")));
        try (PeerConnection conn = new PeerConnection(address, fingerprint, token)
                .withTimeouts(CONNECT_TIMEOUT_MS, Math.max(READ_TIMEOUT_MS, 30_000))) {
            long offset = 0L;
            long written = 0L;
            int reqId = 1;
            while (true) {
                ObjectNode req = SyncProtocol.request(reqId++, PeerLogHandler.OP_LOG_CHUNK)
                        .put("logId", remoteLogId.trim())
                        .put("offsetBytes", offset)
                        .put("maxBytes", safeChunk);
                JsonNode resp = conn.request(req);
                if (!resp.path("ok").asBoolean(false)) {
                    String err = resp.path("error").asText("unknown error");
                    if (offset == 0L && err.toLowerCase(Locale.ROOT).contains("unsupported log operation")) {
                        return streamPeerLogLegacyFallback(conn, cleanPeer, remoteLogId.trim(), out, reqId);
                    }
                    throw new IOException("Peer '" + cleanPeer + "' raw log read failed: " + err);
                }
                String b64 = resp.path("dataBase64").asText("");
                if (!b64.isEmpty()) {
                    byte[] bytes = Base64.getDecoder().decode(b64);
                    if (bytes.length > 0) {
                        out.write(bytes);
                        written += bytes.length;
                        offset += bytes.length;
                    }
                }
                boolean eof = resp.path("eof").asBoolean(true);
                int bytesRead = resp.path("bytesRead").asInt(0);
                if (eof || bytesRead <= 0) {
                    break;
                }
            }
            out.flush();
            return written;
        }
    }

    private static long streamPeerLogLegacyFallback(PeerConnection conn,
                                                    String cleanPeer,
                                                    String remoteLogId,
                                                    OutputStream out,
                                                    int startReqId) throws IOException {
        long lineOffset = 1L;
        long written = 0L;
        int reqId = startReqId;
        while (true) {
            ObjectNode req = SyncProtocol.request(reqId++, PeerLogHandler.OP_LOG_READ)
                    .put("logId", remoteLogId)
                    .put("mode", ProcessLogBrowser.MODE_READ)
                    .put("offset", lineOffset)
                    .put("limit", 2000);
            JsonNode resp = conn.request(req);
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException("Peer '" + cleanPeer + "' log read failed: "
                        + resp.path("error").asText("unknown error"));
            }
            String chunk = resp.path("output").asText("");
            if (!chunk.isEmpty()) {
                byte[] bytes = (written > 0 ? "\n" + chunk : chunk).getBytes(StandardCharsets.UTF_8);
                out.write(bytes);
                written += bytes.length;
            }
            boolean hasMore = resp.path("hasMore").asBoolean(false);
            long endLine = resp.path("endLine").asLong(0L);
            if (!hasMore || endLine < lineOffset) {
                break;
            }
            lineOffset = endLine + 1L;
        }
        out.flush();
        return written;
    }

    private static String validatePeerName(String peerName) {
        if (peerName == null || !SAFE_PEER_NAME.matcher(peerName.trim()).matches()) {
            throw new IllegalArgumentException("Invalid peer name: " + peerName);
        }
        return peerName.trim();
    }

    private static ObjectNode loadTlsPeer(Path home, String peerName) throws IOException {
        SyncPeerStore store = new SyncPeerStore(home);
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (peer.path("inboundOnly").asBoolean(false)) {
            throw new IOException("Peer '" + peerName + "' connected inbound without an active TLS listener.");
        }
        String transport = peer.path("transport").asText("");
        String address = peer.path("address").asText("");
        if (!"tls".equalsIgnoreCase(transport) && !address.startsWith("tls://")) {
            throw new IOException("Peer '" + peerName + "' is not a TLS peer.");
        }
        return peer;
    }
}
