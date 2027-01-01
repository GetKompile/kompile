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

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Client for federated peer chat discovery, read-only rich transcript browsing,
 * and local carry-over resume over authenticated mTLS ({@link PeerChatHandler}).
 */
public final class PeerChatClient {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_PEER_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,119}$");
    private static final int CONNECT_TIMEOUT_MS = 3_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int FEDERATED_TIMEOUT_SECONDS = 15;

    private PeerChatClient() { }

    /**
     * Lists chats across one named peer or all paired TLS peers (in parallel with bounded timeouts).
     */
    public static ObjectNode listFederatedChats(Path kompileHome,
                                                String peerTarget,
                                                String source,
                                                String query,
                                                String projectFilter,
                                                boolean includeNative,
                                                int limit) throws IOException {
        Path home = kompileHome.toAbsolutePath().normalize();
        int safeLimit = limit <= 0 ? 50 : Math.min(limit, 200);
        String target = peerTarget == null ? "all" : peerTarget.trim();
        boolean allPeers = target.isEmpty() || "all".equalsIgnoreCase(target);

        List<String> targetPeers = new ArrayList<>();
        List<String> peerErrors = new ArrayList<>();

        if (allPeers) {
            SyncPeerStore store = new SyncPeerStore(home);
            for (String peerName : store.listPeers()) {
                store.loadPeer(peerName).ifPresent(record -> {
                    if (!record.path("inboundOnly").asBoolean(false)
                            && record.path("address").asText("").startsWith("tls://")
                            && !record.path("fingerprint").asText("").isBlank()) {
                        targetPeers.add(peerName);
                    }
                });
            }
        } else {
            if (!SAFE_PEER_NAME.matcher(target).matches()) {
                throw new IllegalArgumentException("Invalid peer name: " + target);
            }
            SyncPeerStore store = new SyncPeerStore(home);
            ObjectNode record = store.loadPeer(target).orElse(null);
            if (record == null) {
                throw new IOException("Unknown peer: " + target);
            }
            if (record.path("inboundOnly").asBoolean(false)) {
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.put("peer", target);
                out.put("available", false);
                out.put("inboundOnly", true);
                out.put("count", 0);
                out.put("total", 0);
                out.putArray("chats");
                out.putArray("peerErrors").add(target + ": inbound-only peer (not listening on a reachable address)");
                return out;
            }
            targetPeers.add(target);
        }

        List<ObjectNode> mergedChats = new ArrayList<>();
        List<String> queriedPeers = new ArrayList<>();

        if (targetPeers.size() == 1) {
            String peerName = targetPeers.get(0);
            queriedPeers.add(peerName);
            try {
                ObjectNode resp = queryPeerChats(home, peerName, source, query, projectFilter, includeNative, safeLimit);
                collectChats(peerName, resp, mergedChats);
            } catch (Exception e) {
                peerErrors.add(peerName + ": " + safeErrorMessage(e));
            }
        } else if (!targetPeers.isEmpty()) {
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(targetPeers.size(), 6), r -> {
                Thread t = new Thread(r, "kompile-peer-chats-list");
                t.setDaemon(true);
                return t;
            });
            try {
                List<PeerFuture> futures = new ArrayList<>();
                for (String peerName : targetPeers) {
                    queriedPeers.add(peerName);
                    Callable<ObjectNode> task = () -> queryPeerChats(
                            home, peerName, source, query, projectFilter, includeNative, safeLimit);
                    futures.add(new PeerFuture(peerName, pool.submit(task)));
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(FEDERATED_TIMEOUT_SECONDS);
                for (PeerFuture pf : futures) {
                    long remainingMs = Math.max(250L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                    try {
                        ObjectNode resp = pf.future().get(remainingMs, TimeUnit.MILLISECONDS);
                        collectChats(pf.peerName(), resp, mergedChats);
                    } catch (TimeoutException te) {
                        pf.future().cancel(true);
                        peerErrors.add(pf.peerName() + ": timed out after " + FEDERATED_TIMEOUT_SECONDS + "s");
                    } catch (ExecutionException ee) {
                        peerErrors.add(pf.peerName() + ": " + safeErrorMessage(ee.getCause()));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        peerErrors.add(pf.peerName() + ": interrupted");
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        mergedChats.sort(Comparator
                .comparingLong((ObjectNode n) -> n.path("lastModifiedMillis").asLong(0L)).reversed()
                .thenComparing(n -> n.path("sessionId").asText("")));

        int total = mergedChats.size();
        int cap = Math.min(total, safeLimit);

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        if (!allPeers) {
            out.put("peer", target);
            out.put("available", peerErrors.isEmpty());
        }
        ArrayNode queriedArr = out.putArray("peersQueried");
        for (String p : queriedPeers) queriedArr.add(p);
        out.put("total", total);
        out.put("count", cap);
        ArrayNode chatsArr = out.putArray("chats");
        for (int i = 0; i < cap; i++) {
            chatsArr.add(mergedChats.get(i));
        }
        if (!peerErrors.isEmpty()) {
            ArrayNode errArr = out.putArray("peerErrors");
            for (String err : peerErrors) errArr.add(err);
        }
        return out;
    }

    /**
     * Reads a paginated rich transcript from a remote peer without modifying local or remote disk state.
     */
    public static ObjectNode readPeerChat(Path kompileHome,
                                          String peerName,
                                          String sessionId,
                                          String source,
                                          int limit,
                                          Integer before) throws IOException {
        return readPeerChat(kompileHome, peerName, sessionId, source, limit, before, null);
    }

    /**
     * Reads a paginated rich transcript from a remote peer without modifying local or remote disk state.
     * When {@code sinceFingerprint} matches the remote session's live fingerprint (and {@code before} is null),
     * the remote peer short-circuits with {@code unchanged: true} without re-parsing or shipping turns.
     */
    public static ObjectNode readPeerChat(Path kompileHome,
                                          String peerName,
                                          String sessionId,
                                          String source,
                                          int limit,
                                          Integer before,
                                          String sinceFingerprint) throws IOException {
        Path home = kompileHome.toAbsolutePath().normalize();
        String safePeer = requirePeerName(peerName);
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is required.");
        }
        String effectiveSource = (source == null || source.isBlank()) ? KompileAdapter.ID : source.trim().toLowerCase(Locale.ROOT);
        int safeLimit = limit <= 0 ? 100 : Math.min(limit, 500);

        ObjectNode req = SyncProtocol.request(1, PeerChatHandler.OP_CHAT_READ)
                .put("sessionId", sessionId.trim())
                .put("source", effectiveSource)
                .put("limit", safeLimit);
        if (before != null) {
            req.put("before", before);
        }
        if (sinceFingerprint != null && !sinceFingerprint.isBlank()) {
            req.put("sinceFingerprint", sinceFingerprint.trim());
        }

        try (PeerConnection conn = openPeer(home, safePeer)) {
            JsonNode resp = conn.request(req);
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException(resp.path("error").asText("Peer chat read failed."));
            }
            ObjectNode out = resp.isObject() ? ((ObjectNode) resp).deepCopy() : MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("peer", safePeer);
            return out;
        }
    }

    /**
     * Pulls a remote peer chat over mTLS and materializes (or re-opens) a resumable local Kompile chat
     * registered in {@link ChatWorkspaceStore} under {@code targetProjectDir}.
     */
    public static ObjectNode resumePeerChat(Path kompileHome,
                                            String peerName,
                                            String sessionId,
                                            String source,
                                            Path targetProjectDir,
                                            boolean forceNew) throws IOException {
        Path home = kompileHome.toAbsolutePath().normalize();
        String safePeer = requirePeerName(peerName);
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is required.");
        }
        if (targetProjectDir == null || !Files.isDirectory(targetProjectDir)) {
            throw new IllegalArgumentException("Target project directory does not exist: " + targetProjectDir);
        }
        Path canonicalProjectDir = targetProjectDir.toRealPath();
        String effectiveSource = (source == null || source.isBlank())
                ? KompileAdapter.ID
                : source.trim().toLowerCase(Locale.ROOT);

        ObjectNode req = SyncProtocol.request(1, PeerChatHandler.OP_CHAT_EXPORT)
                .put("sessionId", sessionId.trim())
                .put("source", effectiveSource);
        JsonNode exported;
        try (PeerConnection conn = openPeer(home, safePeer)) {
            exported = conn.request(req);
            if (!exported.path("ok").asBoolean(false)) {
                throw new IOException(exported.path("error").asText("Peer chat export failed."));
            }
        }

        String remoteTitle = exported.path("title").asText(sessionId).trim();
        if (remoteTitle.isEmpty()) remoteTitle = sessionId.trim();
        if (remoteTitle.length() > 256) remoteTitle = remoteTitle.substring(0, 256);
        remoteTitle = stripControlChars(remoteTitle);
        String remoteCwd = exported.path("workingDirectory").asText("").trim();
        String remoteModel = exported.path("model").asText("").trim();
        String remoteProvider = exported.path("provider").asText("").trim();
        String sourceDisplayName = exported.path("sourceDisplayName").asText(effectiveSource);

        ChatWorkspaceStore workspaceStore = new ChatWorkspaceStore(home.resolve("chat-workspace.json"));
        ChatWorkspaceStore.Project project = workspaceStore.register(canonicalProjectDir);

        String localSessionId = forceNew
                ? UUID.randomUUID().toString()
                : deterministicResumeId(project.workingDirectory(), safePeer, effectiveSource, sessionId.trim());

        ChatHistory history = new ChatHistory(localSessionId, home);
        Path transcriptFile = history.getTranscriptFile();
        boolean alreadyExists = Files.isRegularFile(transcriptFile) && !history.readTurns().isEmpty();
        int turnsImported = 0;

        if (!alreadyExists) {
            String agentLabel = !remoteProvider.isEmpty() ? remoteProvider : "kompile";
            try {
                history.open(null, agentLabel, false, canonicalProjectDir);
                StringBuilder provenance = new StringBuilder();
                provenance.append("Resumed from peer ").append(safePeer)
                        .append(" (").append(sourceDisplayName).append(" · ").append(sessionId.trim());
                if (!remoteCwd.isEmpty()) {
                    provenance.append(" · original folder: ").append(remoteCwd);
                }
                if (!remoteModel.isEmpty()) {
                    provenance.append(" · model: ").append(remoteModel);
                }
                provenance.append(")");
                history.logSystem(provenance.toString());

                JsonNode turns = exported.path("turns");
                if (turns.isArray()) {
                    for (JsonNode turn : turns) {
                        String role = turn.path("role").asText("").trim().toLowerCase(Locale.ROOT);
                        String content = turn.path("content").asText("");
                        if ("user".equals(role)) {
                            history.logUserMessage(content);
                            turnsImported++;
                        } else if ("assistant".equals(role)) {
                            history.logAssistantMessage(content, 0, 0);
                            turnsImported++;
                        } else if ("system".equals(role) && !content.isBlank()) {
                            history.logSystem(content);
                        }
                    }
                }
            } finally {
                history.close();
            }

            if (!remoteTitle.isBlank() && Files.isRegularFile(transcriptFile)) {
                KompileTranscriptFormat.writeTitleOverride(transcriptFile, remoteTitle);
            }
        }

        ChatWorkspaceStore.Chat chat = workspaceStore.createChat(
                project.id(), remoteTitle, "standard", null, localSessionId);
        String routeLabel = "peer:" + safePeer;
        if (chat.route() == null || chat.route().isBlank()) {
            workspaceStore.recordRoute(canonicalProjectDir, chat.id(), routeLabel);
            ChatWorkspaceStore.Chat updated = workspaceStore.findChat(canonicalProjectDir, chat.id());
            if (updated != null) {
                chat = updated;
            }
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("peer", safePeer);
        out.put("remoteSessionId", sessionId.trim());
        out.put("source", effectiveSource);
        out.put("sourceDisplayName", sourceDisplayName);
        if (!remoteCwd.isEmpty()) out.put("remoteWorkingDirectory", remoteCwd);
        out.put("reused", alreadyExists);
        out.put("turnsImported", turnsImported);
        out.put("truncated", exported.path("truncated").asBoolean(false));

        ObjectNode projectNode = out.putObject("project");
        projectNode.put("id", project.id());
        projectNode.put("name", project.name());
        projectNode.put("workingDirectory", project.workingDirectory());

        ObjectNode chatNode = out.putObject("chat");
        chatNode.put("id", chat.id());
        chatNode.put("name", chat.name());
        if (chat.framework() != null) chatNode.put("framework", chat.framework());
        if (chat.model() != null) chatNode.put("model", chat.model());
        if (chat.route() != null) chatNode.put("route", chat.route());

        return out;
    }

    static String deterministicResumeId(String canonicalWorkingDir,
                                        String peerName,
                                        String source,
                                        String remoteSessionId) {
        String key = "peer-resume\0" + canonicalWorkingDir + "\0" + peerName + "\0" + source + "\0" + remoteSessionId;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static ObjectNode queryPeerChats(Path kompileHome,
                                             String peerName,
                                             String source,
                                             String query,
                                             String projectFilter,
                                             boolean includeNative,
                                             int limit) throws IOException {
        ObjectNode req = SyncProtocol.request(1, PeerChatHandler.OP_CHATS_LIST)
                .put("includeNative", includeNative)
                .put("limit", limit);
        if (source != null && !source.isBlank()) req.put("source", source.trim());
        if (query != null && !query.isBlank()) req.put("query", query.trim());
        if (projectFilter != null && !projectFilter.isBlank()) req.put("project", projectFilter.trim());

        try (PeerConnection conn = openPeer(kompileHome, peerName)) {
            JsonNode resp = conn.request(req);
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException(resp.path("error").asText("Peer chat listing failed."));
            }
            return resp.isObject() ? (ObjectNode) resp : MAPPER.createObjectNode();
        }
    }

    private static void collectChats(String peerName, ObjectNode resp, List<ObjectNode> out) {
        JsonNode chats = resp.path("chats");
        if (!chats.isArray()) return;
        for (JsonNode item : chats) {
            if (!item.isObject()) continue;
            ObjectNode copy = ((ObjectNode) item).deepCopy();
            copy.put("peer", peerName);
            out.add(copy);
        }
    }

    private static PeerConnection openPeer(Path kompileHome, String peerName) throws IOException {
        SyncPeerStore store = new SyncPeerStore(kompileHome);
        ObjectNode record = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (record.path("inboundOnly").asBoolean(false)) {
            throw new IOException("Peer '" + peerName + "' is inbound-only (not listening on a reachable address).");
        }
        String transport = record.path("transport").asText("");
        String address = record.path("address").asText("");
        if (!"tls".equalsIgnoreCase(transport) && !address.startsWith("tls://")) {
            throw new IOException("Peer '" + peerName + "' does not have a TLS address.");
        }
        String fingerprint = record.path("fingerprint").asText("");
        if (fingerprint.isBlank()) {
            throw new IOException("Peer '" + peerName + "' has no pinned certificate fingerprint.");
        }
        String tokenFile = record.path("tokenFile").asText("");
        if (tokenFile.isBlank()) {
            return new PeerConnection(address, fingerprint, "")
                    .withTimeouts(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
        }
        return PeerReconnector.openPeerWithReconnect(
                kompileHome, peerName, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, 1, true);
    }

    private static String requirePeerName(String peerName) {
        if (peerName == null || peerName.isBlank()) {
            throw new IllegalArgumentException("peer is required.");
        }
        String trimmed = peerName.trim();
        if (!SAFE_PEER_NAME.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid peer name: " + peerName);
        }
        return trimmed;
    }

    private static String stripControlChars(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isISOControl(c)) sb.append(c);
        }
        String cleaned = sb.toString().trim();
        return cleaned.isEmpty() ? "Resumed Chat" : cleaned;
    }

    private static String safeErrorMessage(Throwable t) {
        if (t == null) return "unreachable";
        String msg = t.getMessage();
        return (msg == null || msg.isBlank()) ? t.getClass().getSimpleName() : msg;
    }

    private record PeerFuture(String peerName, Future<ObjectNode> future) { }
}
