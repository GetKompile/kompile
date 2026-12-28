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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Federated mTLS client for Kourier multi-peer snapshots, remote schedule management,
 * and remote inbox triage/reply.
 */
public final class PeerKourierClient {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_PEER_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,119}$");
    private static final int CONNECT_TIMEOUT_MS = 2_500;
    private static final int READ_TIMEOUT_MS = 8_000;
    private static final int FEDERATED_TIMEOUT_SECONDS = 10;

    private PeerKourierClient() { }

    public static ObjectNode fetchFederatedSnapshots(Path kompileHome, String peerTarget, long sinceMs, int limit)
            throws IOException {
        Path home = kompileHome.toAbsolutePath().normalize();
        String target = peerTarget == null ? "all" : peerTarget.trim();
        boolean allPeers = target.isEmpty() || "all".equalsIgnoreCase(target);
        int safeLimit = limit <= 0 ? 120 : Math.min(limit, 300);

        SyncPeerStore store = new SyncPeerStore(home);
        List<String> targetPeers = new ArrayList<>();
        ArrayNode peerResults = MAPPER.createArrayNode();

        if (allPeers) {
            for (String p : store.listPeers()) {
                ObjectNode rec = store.loadPeer(p).orElse(null);
                if (rec == null) continue;
                if (rec.path("inboundOnly").asBoolean(false)) {
                    peerResults.add(offlinePeerNode(p, rec, true, "Inbound-only peer"));
                } else {
                    targetPeers.add(p);
                }
            }
        } else {
            String safePeer = requirePeerName(target);
            ObjectNode rec = store.loadPeer(safePeer)
                    .orElseThrow(() -> new IOException("Unknown peer: " + safePeer));
            if (rec.path("inboundOnly").asBoolean(false)) {
                peerResults.add(offlinePeerNode(safePeer, rec, true, "Inbound-only peer"));
            } else {
                targetPeers.add(safePeer);
            }
        }

        if (targetPeers.size() == 1) {
            String peerName = targetPeers.get(0);
            ObjectNode rec = store.loadPeer(peerName).orElse(MAPPER.createObjectNode());
            peerResults.add(querySinglePeerSnapshot(home, peerName, rec, sinceMs, safeLimit));
        } else if (!targetPeers.isEmpty()) {
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(targetPeers.size(), 6), r -> {
                Thread t = new Thread(r, "kompile-peer-kourier-snapshot");
                t.setDaemon(true);
                return t;
            });
            try {
                List<PeerFuture> futures = new ArrayList<>();
                for (String peerName : targetPeers) {
                    ObjectNode rec = store.loadPeer(peerName).orElse(MAPPER.createObjectNode());
                    Callable<ObjectNode> task = () -> querySinglePeerSnapshot(home, peerName, rec, sinceMs, safeLimit);
                    futures.add(new PeerFuture(peerName, rec, pool.submit(task)));
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(FEDERATED_TIMEOUT_SECONDS);
                for (PeerFuture pf : futures) {
                    long remainingMs = Math.max(250L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                    try {
                        peerResults.add(pf.future().get(remainingMs, TimeUnit.MILLISECONDS));
                    } catch (TimeoutException te) {
                        pf.future().cancel(true);
                        peerResults.add(offlinePeerNode(pf.peerName(), pf.record(), false,
                                "Timed out after " + FEDERATED_TIMEOUT_SECONDS + "s"));
                    } catch (ExecutionException ee) {
                        peerResults.add(offlinePeerNode(pf.peerName(), pf.record(), false,
                                safeError(ee.getCause())));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        peerResults.add(offlinePeerNode(pf.peerName(), pf.record(), false, "Interrupted"));
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("generatedAtMs", System.currentTimeMillis());
        out.set("peers", peerResults);
        return out;
    }

    public static ObjectNode upsertPeerSchedule(Path kompileHome, String peerName, JsonNode scheduleNode)
            throws IOException {
        String safePeer = requirePeerName(peerName);
        ObjectNode req = SyncProtocol.request(1, PeerKourierHandler.OP_SCHEDULE_UPSERT);
        req.set("schedule", scheduleNode);
        return sendRequest(kompileHome, safePeer, req);
    }

    public static ObjectNode actionPeerSchedule(Path kompileHome, String peerName, String scheduleId, String action)
            throws IOException {
        String safePeer = requirePeerName(peerName);
        ObjectNode req = SyncProtocol.request(1, PeerKourierHandler.OP_SCHEDULE_ACTION)
                .put("scheduleId", scheduleId)
                .put("action", action);
        return sendRequest(kompileHome, safePeer, req);
    }

    public static ObjectNode ackPeerInbox(
            Path kompileHome, String peerName, String itemId, String messageId, String state, long snoozeUntilMs)
            throws IOException {
        String safePeer = requirePeerName(peerName);
        ObjectNode req = SyncProtocol.request(1, PeerKourierHandler.OP_INBOX_ACK)
                .put("itemId", itemId == null ? "" : itemId)
                .put("messageId", messageId == null ? "" : messageId)
                .put("state", state == null ? "ACKED" : state)
                .put("snoozeUntilMs", snoozeUntilMs);
        return sendRequest(kompileHome, safePeer, req);
    }

    public static ObjectNode sendPeerSessionPrompt(
            Path kompileHome, String peerName, String sessionId, String prompt, String source)
            throws IOException {
        String safePeer = requirePeerName(peerName);
        ObjectNode req = SyncProtocol.request(1, PeerKourierHandler.OP_SESSION_PROMPT)
                .put("sessionId", sessionId)
                .put("prompt", prompt)
                .put("source", source == null || source.isBlank() ? "kourier" : source);
        return sendRequest(kompileHome, safePeer, req);
    }

    private static ObjectNode querySinglePeerSnapshot(
            Path home, String peerName, ObjectNode record, long sinceMs, int limit) {
        ObjectNode req = SyncProtocol.request(1, PeerKourierHandler.OP_SNAPSHOT)
                .put("peerName", peerName)
                .put("sinceMs", sinceMs)
                .put("limit", limit);
        try (PeerConnection conn = openPeer(home, peerName)) {
            JsonNode resp = conn.request(req);
            if (!resp.path("ok").asBoolean(false)) {
                return offlinePeerNode(peerName, record, false,
                        resp.path("error").asText("Kourier snapshot failed"));
            }
            ObjectNode copy = resp.isObject() ? ((ObjectNode) resp).deepCopy() : MAPPER.createObjectNode();
            copy.put("peer", peerName);
            copy.put("reachable", true);
            copy.put("inboundOnly", false);
            copy.put("address", record.path("address").asText(""));
            copy.put("hostname", record.path("hostname").asText(peerName));
            return copy;
        } catch (Exception e) {
            return offlinePeerNode(peerName, record, false, safeError(e));
        }
    }

    private static ObjectNode sendRequest(Path kompileHome, String peerName, ObjectNode req) throws IOException {
        try (PeerConnection conn = openPeer(kompileHome.toAbsolutePath().normalize(), peerName)) {
            JsonNode resp = conn.request(req);
            ObjectNode out = resp.isObject() ? ((ObjectNode) resp).deepCopy() : MAPPER.createObjectNode();
            out.put("peer", peerName);
            return out;
        }
    }

    private static ObjectNode offlinePeerNode(String peerName, ObjectNode record, boolean inboundOnly, String error) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ok", false);
        node.put("peer", peerName);
        node.put("reachable", false);
        node.put("inboundOnly", inboundOnly);
        node.put("address", record.path("address").asText(""));
        node.put("hostname", record.path("hostname").asText(peerName));
        node.put("error", error != null ? error : "unreachable");
        node.putArray("events");
        node.putArray("schedules");
        node.putArray("runs");
        node.putArray("alerts");
        node.putArray("coordinationMessages");
        node.putArray("channelInbox");
        return node;
    }

    private static PeerConnection openPeer(Path kompileHome, String peerName) throws IOException {
        SyncPeerStore store = new SyncPeerStore(kompileHome);
        ObjectNode record = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (record.path("inboundOnly").asBoolean(false)) {
            throw new IOException("Peer '" + peerName + "' is inbound-only.");
        }
        String address = record.path("address").asText("");
        String fingerprint = record.path("fingerprint").asText("");
        if (address.isBlank() || fingerprint.isBlank()) {
            throw new IOException("Peer '" + peerName + "' is missing TLS address or fingerprint.");
        }
        String tokenFile = record.path("tokenFile").asText("");
        String token = tokenFile.isBlank() ? "" : PeerTls.readSecret(Path.of(tokenFile));
        return new PeerConnection(address, fingerprint, token)
                .withTimeouts(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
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

    private static String safeError(Throwable t) {
        if (t == null) return "unreachable";
        String msg = t.getMessage();
        return (msg == null || msg.isBlank()) ? t.getClass().getSimpleName() : msg;
    }

    private record PeerFuture(String peerName, ObjectNode record, Future<ObjectNode> future) { }
}
