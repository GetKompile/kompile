/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile;

import ai.kompile.cli.common.kourier.KourierInboxStateStore;
import ai.kompile.cli.common.kourier.KourierModels;
import ai.kompile.cli.common.kourier.KourierModels.AgentStatus;
import ai.kompile.cli.common.kourier.KourierModels.BlockedKind;
import ai.kompile.cli.common.kourier.KourierModels.InboxItemKind;
import ai.kompile.cli.common.kourier.KourierModels.Priority;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleActionMode;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleItem;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleKind;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleStatus;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleType;
import ai.kompile.cli.common.kourier.KourierModels.TriageRecord;
import ai.kompile.cli.common.kourier.KourierModels.TriageState;
import ai.kompile.cli.common.kourier.KourierScheduleStore;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.sync.PeerKourierClient;
import ai.kompile.cli.main.sync.PeerModelClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Mobile AOT harness bridge for embedded Kourier (Android &amp; iOS).
 * Aggregates real-time agent events, shared inbox notifications, schedules/reminders,
 * and execution runs across all paired mTLS peers (Tailscale / LAN) plus local mobile
 * triage &amp; reminder state.
 */
public final class MobileKourierBridge {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final Path kompileHome;
    private final KourierScheduleStore localScheduleStore;
    private final KourierInboxStateStore localInboxStore;

    public MobileKourierBridge(Path kompileHome) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.localScheduleStore = new KourierScheduleStore(this.kompileHome);
        this.localInboxStore = new KourierInboxStateStore(this.kompileHome);
    }

    /**
     * Fetches a unified newest-first Kourier snapshot across all paired peers + local mobile state.
     */
    public ObjectNode snapshot(JsonNode params) throws IOException {
        String peerScope = params == null ? "all" : params.path("peer").asText("all").trim();
        if (peerScope.isEmpty()) peerScope = "all";
        long sinceMs = params == null ? 0L : Math.max(0L, params.path("sinceMs").asLong(0L));
        int limit = params == null ? 120 : Math.min(Math.max(1, params.path("limit").asInt(120)), 300);

        ObjectNode federated = PeerKourierClient.fetchFederatedSnapshots(kompileHome, peerScope, sinceMs, limit);
        Map<String, TriageRecord> localTriage = localInboxStore.loadTriageMap();
        long nowMs = System.currentTimeMillis();

        ArrayNode peerHealthOut = MAPPER.createArrayNode();
        List<ObjectNode> events = new ArrayList<>();
        List<ObjectNode> schedules = new ArrayList<>();
        List<ObjectNode> runs = new ArrayList<>();
        Map<String, ObjectNode> inboxById = new LinkedHashMap<>();

        int connectedPeers = 0;
        int totalPeers = 0;
        int liveCount = 0;
        int blockedCount = 0;

        JsonNode peerNodes = federated.path("peers");
        if (peerNodes.isArray()) {
            for (JsonNode peerNode : peerNodes) {
                totalPeers++;
                String peerName = peerNode.path("peer").asText("").trim();
                boolean reachable = peerNode.path("reachable").asBoolean(false);
                if (reachable) connectedPeers++;

                int peerEventCount = 0;
                int peerBlockedCount = 0;
                int peerScheduleCount = 0;
                int peerAlertCount = 0;

                // 1. Agent Events
                if (peerNode.path("events").isArray()) {
                    for (JsonNode ev : peerNode.path("events")) {
                        if (!ev.isObject()) continue;
                        ObjectNode copy = ((ObjectNode) ev).deepCopy();
                        if (copy.path("peer").asText("").isBlank() || KourierModels.LOCAL_PEER.equals(copy.path("peer").asText(""))) {
                            copy.put("peer", peerName);
                        }
                        events.add(copy);
                        peerEventCount++;

                        String status = copy.path("status").asText("").toUpperCase(Locale.ROOT);
                        if (AgentStatus.ACTIVE.name().equals(status) || "LIVE".equals(status)) {
                            liveCount++;
                        } else if (AgentStatus.BLOCKED.name().equals(status)) {
                            blockedCount++;
                            peerBlockedCount++;
                            String sessionId = copy.path("sessionId").asText("");
                            String itemId = "blocked:" + peerName + ":" + sessionId;
                            addInboxCandidate(
                                    inboxById,
                                    localTriage,
                                    nowMs,
                                    itemId,
                                    peerName,
                                    InboxItemKind.BLOCKED_AGENT.name(),
                                    Priority.URGENT.name(),
                                    nonBlank(copy.path("title").asText(""), "Blocked agent on " + peerName),
                                    nonBlank(copy.path("blockedReason").asText(""), nonBlank(copy.path("summary").asText(""), "Agent needs input or approval")),
                                    copy.path("timestampMs").asLong(nowMs),
                                    sessionId,
                                    copy.path("source").asText("kompile"),
                                    copy.path("workingDirectory").asText(""),
                                    copy.path("projectName").asText(""),
                                    copy.path("agent").asText(""),
                                    copy.path("blockedKind").asText(BlockedKind.NONE.name()),
                                    copy.path("blockedReason").asText(""),
                                    "",
                                    "",
                                    true
                            );
                        } else if (AgentStatus.CONCLUDED.name().equals(status)) {
                            String sessionId = copy.path("sessionId").asText("");
                            long ts = copy.path("timestampMs").asLong(0L);
                            // Surface recently concluded agents (within 24h) as normal notifications/inbox items.
                            if (ts > 0 && nowMs - ts <= 86_400_000L) {
                                String itemId = "concluded:" + peerName + ":" + sessionId + ":" + copy.path("lastTurnIndex").asInt(0);
                                addInboxCandidate(
                                        inboxById,
                                        localTriage,
                                        nowMs,
                                        itemId,
                                        peerName,
                                        InboxItemKind.CONCLUDED_AGENT.name(),
                                        Priority.NORMAL.name(),
                                        nonBlank(copy.path("title").asText(""), "Agent finished on " + peerName),
                                        nonBlank(copy.path("summary").asText(""), "Completed on " + peerName),
                                        ts,
                                        sessionId,
                                        copy.path("source").asText("kompile"),
                                        copy.path("workingDirectory").asText(""),
                                        copy.path("projectName").asText(""),
                                        copy.path("agent").asText(""),
                                        BlockedKind.NONE.name(),
                                        "",
                                        "",
                                        "",
                                        false
                                );
                            }
                        }
                    }
                }

                // 2. Peer Alerts (fired reminders, schedule runs, urgent notifications)
                if (peerNode.path("alerts").isArray()) {
                    for (JsonNode al : peerNode.path("alerts")) {
                        if (!al.isObject()) continue;
                        peerAlertCount++;
                        String alertId = nonBlank(al.path("id").asText(""), "alert:" + peerName + ":" + al.path("timestampMs").asLong(nowMs));
                        String kind = nonBlank(al.path("kind").asText(""), InboxItemKind.REMINDER_FIRED.name());
                        String priority = nonBlank(al.path("priority").asText(""), Priority.HIGH.name());
                        addInboxCandidate(
                                inboxById,
                                localTriage,
                                nowMs,
                                alertId,
                                peerName,
                                kind,
                                priority,
                                nonBlank(al.path("title").asText(""), "Kourier alert from " + peerName),
                                al.path("body").asText(""),
                                al.path("timestampMs").asLong(nowMs),
                                al.path("sessionId").asText(""),
                                al.path("source").asText("kompile"),
                                al.path("workingDirectory").asText(""),
                                "",
                                "",
                                BlockedKind.NONE.name(),
                                "",
                                "",
                                al.path("scheduleId").asText(""),
                                true
                        );
                    }
                }

                // 3. Peer Coordination Messages
                if (peerNode.path("coordinationMessages").isArray()) {
                    for (JsonNode msg : peerNode.path("coordinationMessages")) {
                        if (!msg.isObject()) continue;
                        if (msg.path("acknowledged").asBoolean(false)) continue;
                        String msgId = nonBlank(msg.path("id").asText(""), "msg:" + peerName + ":" + msg.path("timestamp").asText(""));
                        String fromAgent = nonBlank(msg.path("fromAgent").asText(""), msg.path("from").asText("agent"));
                        String content = nonBlank(msg.path("message").asText(""), msg.path("body").asText(""));
                        long ts = parseTimestampMs(msg.path("timestamp").asText(""), msg.path("timestampMs").asLong(nowMs));
                        addInboxCandidate(
                                inboxById,
                                localTriage,
                                nowMs,
                                "peer-msg:" + peerName + ":" + msgId,
                                peerName,
                                InboxItemKind.PEER_MESSAGE.name(),
                                Priority.HIGH.name(),
                                "Message from " + fromAgent + " (" + peerName + ")",
                                content,
                                ts,
                                msg.path("fromSessionId").asText(""),
                                "kompile",
                                "",
                                "",
                                fromAgent,
                                BlockedKind.NONE.name(),
                                "",
                                msgId,
                                "",
                                true
                        );
                    }
                }

                // 4. Schedules
                if (peerNode.path("schedules").isArray()) {
                    for (JsonNode sc : peerNode.path("schedules")) {
                        if (!sc.isObject()) continue;
                        ObjectNode copy = ((ObjectNode) sc).deepCopy();
                        copy.put("targetPeer", peerName);
                        schedules.add(copy);
                        peerScheduleCount++;
                    }
                }

                // 5. Recent Schedule Runs
                if (peerNode.path("runs").isArray()) {
                    for (JsonNode run : peerNode.path("runs")) {
                        if (!run.isObject()) continue;
                        ObjectNode copy = ((ObjectNode) run).deepCopy();
                        if (copy.path("peer").asText("").isBlank() || KourierModels.LOCAL_PEER.equals(copy.path("peer").asText(""))) {
                            copy.put("peer", peerName);
                        }
                        runs.add(copy);
                    }
                }

                ObjectNode health = MAPPER.createObjectNode();
                health.put("peer", peerName);
                health.put("reachable", reachable);
                health.put("inboundOnly", peerNode.path("inboundOnly").asBoolean(false));
                health.put("address", peerNode.path("address").asText(""));
                health.put("hostname", peerNode.path("hostname").asText(""));
                if (!peerNode.path("error").asText("").isBlank()) {
                    health.put("error", peerNode.path("error").asText(""));
                }
                health.put("eventCount", peerEventCount);
                health.put("blockedCount", peerBlockedCount);
                health.put("scheduleCount", peerScheduleCount);
                health.put("alertCount", peerAlertCount);
                peerHealthOut.add(health);
            }
        }

        // Also include local mobile schedules (useful offline or before pairing a peer)
        if ("all".equalsIgnoreCase(peerScope) || KourierModels.LOCAL_PEER.equalsIgnoreCase(peerScope)) {
            for (ScheduleItem local : localScheduleStore.listAll()) {
                JsonNode node = MAPPER.valueToTree(local);
                if (node instanceof ObjectNode obj) {
                    if (obj.path("targetPeer").asText("").isBlank()) {
                        obj.put("targetPeer", KourierModels.LOCAL_PEER);
                    }
                    schedules.add(obj);
                }
            }
            for (KourierModels.KourierAlert al : localInboxStore.listAlerts(50)) {
                addInboxCandidate(
                        inboxById,
                        localTriage,
                        nowMs,
                        al.id(),
                        nonBlank(al.peer(), KourierModels.LOCAL_PEER),
                        al.kind() != null ? al.kind().name() : InboxItemKind.REMINDER_FIRED.name(),
                        al.priority() != null ? al.priority().name() : Priority.HIGH.name(),
                        nonBlank(al.title(), "Local reminder"),
                        al.body() == null ? "" : al.body(),
                        al.timestampMs(),
                        al.sessionId() == null ? "" : al.sessionId(),
                        nonBlank(al.source(), "kompile"),
                        al.workingDirectory() == null ? "" : al.workingDirectory(),
                        "",
                        "",
                        BlockedKind.NONE.name(),
                        "",
                        "",
                        al.scheduleId() == null ? "" : al.scheduleId(),
                        true
                );
            }
        }

        // Sort newest-first everywhere
        events.sort(Comparator.comparingLong((ObjectNode e) -> e.path("timestampMs").asLong(0L)).reversed());
        runs.sort(Comparator.comparingLong((ObjectNode r) -> r.path("firedAtMs").asLong(0L)).reversed());

        List<ObjectNode> inboxItems = new ArrayList<>(inboxById.values());
        inboxItems.sort(Comparator
                .comparingInt((ObjectNode i) -> priorityRank(i.path("priority").asText("NORMAL")))
                .thenComparing(Comparator.comparingLong((ObjectNode i) -> i.path("timestampMs").asLong(0L)).reversed()));

        int unreadCount = 0;
        ArrayNode inboxOut = MAPPER.createArrayNode();
        for (ObjectNode item : inboxItems) {
            String state = item.path("triageState").asText(TriageState.UNREAD.name());
            if (TriageState.ARCHIVED.name().equals(state)) {
                continue;
            }
            if (TriageState.UNREAD.name().equals(state)) {
                unreadCount++;
            }
            inboxOut.add(item);
        }

        ArrayNode eventsOut = MAPPER.createArrayNode();
        for (int i = 0; i < Math.min(events.size(), limit); i++) {
            eventsOut.add(events.get(i));
        }
        ArrayNode schedulesOut = MAPPER.createArrayNode();
        schedules.forEach(schedulesOut::add);
        ArrayNode runsOut = MAPPER.createArrayNode();
        for (int i = 0; i < Math.min(runs.size(), 80); i++) {
            runsOut.add(runs.get(i));
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("generatedAtMs", nowMs);
        out.put("connectedPeerCount", connectedPeers);
        out.put("totalPeerCount", totalPeers);
        out.put("liveCount", liveCount);
        out.put("blockedCount", blockedCount);
        out.put("unreadCount", unreadCount);
        out.set("peers", peerHealthOut);
        out.set("events", eventsOut);
        out.set("inbox", inboxOut);
        out.set("schedules", schedulesOut);
        out.set("runs", runsOut);
        return out;
    }

    /**
     * Lists models hosted across all paired peers so mobile users can pick a peer + model for recurring tasks.
     */
    public ObjectNode models(JsonNode params) throws IOException {
        String peerName = params == null ? "all" : params.path("peer").asText("all").trim();
        ObjectNode raw = (!peerName.isEmpty() && !"all".equalsIgnoreCase(peerName))
                ? PeerModelClient.listPeerModels(kompileHome, peerName)
                : PeerModelClient.discoverAllPeerModels(kompileHome);

        ArrayNode modelsOut = MAPPER.createArrayNode();
        ArrayNode peerErrorsOut = MAPPER.createArrayNode();
        JsonNode rawModels = raw.path("models");
        if (rawModels.isArray()) {
            for (JsonNode m : rawModels) {
                if (m.isObject()) {
                    ObjectNode entry = MAPPER.createObjectNode();
                    String peer = m.path("peer").asText("").trim();
                    String remoteId = nonBlank(m.path("remoteModelId").asText(""),
                            nonBlank(m.path("id").asText(""), m.path("model").asText("")));
                    String qualifiedId = nonBlank(m.path("qualifiedId").asText(""),
                            (!peer.isBlank() && !remoteId.isBlank() && !remoteId.startsWith(peer + "/"))
                                    ? peer + "/" + remoteId
                                    : remoteId);
                    if (qualifiedId.isBlank()) continue;
                    entry.put("id", qualifiedId);
                    entry.put("name", nonBlank(m.path("name").asText(""), remoteId));
                    entry.put("peer", peer);
                    entry.put("provider", nonBlank(m.path("provider").asText(""), "kompile-peer"));
                    entry.put("model", nonBlank(remoteId, qualifiedId));
                    modelsOut.add(entry);
                }
            }
        }
        // Also inspect nested per-peer results for errors (and fallback models if top-level list was empty)
        JsonNode peersNode = raw.path("peers");
        if (peersNode.isArray()) {
            for (JsonNode p : peersNode) {
                String pName = p.path("peer").asText("").trim();
                if (!p.path("ok").asBoolean(true)) {
                    String err = p.path("error").asText("").trim();
                    if (!err.isEmpty()) {
                        peerErrorsOut.add(pName.isEmpty() ? err : pName + ": " + err);
                    }
                }
                if (modelsOut.isEmpty()) {
                    JsonNode pModels = p.path("models");
                    if (pModels.isArray()) {
                        for (JsonNode m : pModels) {
                            String id = m.isTextual() ? m.asText() : nonBlank(m.path("id").asText(""), m.path("model").asText(""));
                            if (id.isBlank()) continue;
                            ObjectNode entry = MAPPER.createObjectNode();
                            entry.put("id", pName.isBlank() ? id : pName + "/" + id);
                            entry.put("name", id);
                            entry.put("peer", pName);
                            entry.put("provider", "kompile-peer");
                            entry.put("model", id);
                            modelsOut.add(entry);
                        }
                    }
                }
            }
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.set("models", modelsOut);
        if (!peerErrorsOut.isEmpty()) {
            out.set("peerErrors", peerErrorsOut);
        }
        return out;
    }

    /**
     * Creates or updates a Kourier reminder or recurring task on a paired peer (or locally),
     * supporting cross-peer migration via {@code previousPeer}.
     */
    public ObjectNode scheduleUpsert(JsonNode params) throws IOException {
        if (params == null || !params.isObject()) {
            throw new IllegalArgumentException("Schedule payload is required.");
        }
        JsonNode scheduleNode = params.has("schedule") && params.get("schedule").isObject()
                ? params.get("schedule")
                : params;

        String targetPeer = nonBlank(
                params.path("peer").asText(""),
                nonBlank(scheduleNode.path("targetPeer").asText(""), KourierModels.LOCAL_PEER));
        String previousPeer = params.path("previousPeer").asText("").trim();
        String existingId = scheduleNode.path("id").asText("").trim();

        ScheduleItem item = buildScheduleItem(scheduleNode, targetPeer);
        ObjectNode out = MAPPER.createObjectNode();

        if (KourierModels.LOCAL_PEER.equalsIgnoreCase(targetPeer)) {
            ScheduleItem saved = localScheduleStore.upsert(item);
            out.put("ok", true);
            out.put("peer", KourierModels.LOCAL_PEER);
            out.set("schedule", MAPPER.valueToTree(saved));
        } else {
            ObjectNode remoteRes = PeerKourierClient.upsertPeerSchedule(kompileHome, targetPeer, MAPPER.valueToTree(item));
            out.put("ok", remoteRes.path("ok").asBoolean(true));
            out.put("peer", targetPeer);
            if (remoteRes.has("schedule")) {
                out.set("schedule", remoteRes.get("schedule"));
            } else {
                out.set("schedule", MAPPER.valueToTree(item));
            }
            if (remoteRes.has("error")) {
                out.put("error", remoteRes.path("error").asText(""));
            }
        }

        // Cross-peer migration: remove old schedule from previousPeer when moving peers
        if (out.path("ok").asBoolean(false)
                && !existingId.isBlank()
                && !previousPeer.isBlank()
                && !previousPeer.equalsIgnoreCase(targetPeer)) {
            try {
                if (KourierModels.LOCAL_PEER.equalsIgnoreCase(previousPeer)) {
                    localScheduleStore.delete(existingId);
                } else {
                    PeerKourierClient.actionPeerSchedule(kompileHome, previousPeer, existingId, "delete");
                }
                out.put("migratedFrom", previousPeer);
            } catch (Exception migrationErr) {
                out.put("migrationWarning", "Saved on " + targetPeer + " but could not delete copy on " + previousPeer + ": " + migrationErr.getMessage());
            }
        }
        return out;
    }

    /**
     * Executes pause / resume / run / delete on a schedule owned by a paired peer or locally.
     */
    public ObjectNode scheduleAction(JsonNode params) throws IOException {
        String targetPeer = nonBlank(params.path("peer").asText(""), KourierModels.LOCAL_PEER);
        String scheduleId = params.path("scheduleId").asText("").trim();
        String action = nonBlank(params.path("scheduleAction").asText(""), params.path("action").asText("")).toLowerCase(Locale.ROOT);
        if (scheduleId.isBlank() || action.isBlank()) {
            throw new IllegalArgumentException("scheduleId and scheduleAction are required.");
        }

        if (KourierModels.LOCAL_PEER.equalsIgnoreCase(targetPeer)) {
            ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("peer", KourierModels.LOCAL_PEER);
            switch (action) {
                case "pause" -> {
                    Optional<ScheduleItem> updated = localScheduleStore.updateStatus(scheduleId, ScheduleStatus.PAUSED);
                    if (updated.isEmpty()) throw new IllegalArgumentException("Local schedule not found: " + scheduleId);
                    out.set("schedule", MAPPER.valueToTree(updated.get()));
                }
                case "resume", "activate" -> {
                    Optional<ScheduleItem> updated = localScheduleStore.updateStatus(scheduleId, ScheduleStatus.ACTIVE);
                    if (updated.isEmpty()) throw new IllegalArgumentException("Local schedule not found: " + scheduleId);
                    out.set("schedule", MAPPER.valueToTree(updated.get()));
                }
                case "delete", "remove" -> out.put("deleted", localScheduleStore.delete(scheduleId));
                case "run", "run-now", "run_now", "trigger" -> {
                    Optional<ScheduleItem> found = localScheduleStore.findById(scheduleId);
                    if (found.isEmpty()) throw new IllegalArgumentException("Local schedule not found: " + scheduleId);
                    ScheduleItem s = found.get();
                    localInboxStore.appendAlert(new KourierModels.KourierAlert(
                            "local-run:" + s.id() + ":" + System.currentTimeMillis(),
                            InboxItemKind.REMINDER_FIRED,
                            Priority.HIGH,
                            KourierModels.LOCAL_PEER,
                            s.title(),
                            nonBlank(s.prompt(), "Local reminder triggered"),
                            System.currentTimeMillis(),
                            s.id(),
                            s.targetSessionId(),
                            "kompile",
                            ""
                    ));
                    out.put("triggered", true);
                    out.set("schedule", MAPPER.valueToTree(s));
                }
                default -> throw new IllegalArgumentException("Unsupported schedule action: " + action);
            }
            return out;
        }

        String normalizedRemoteAction = ("run".equals(action) || "trigger".equals(action)) ? "run-now" : action;
        return PeerKourierClient.actionPeerSchedule(kompileHome, targetPeer, scheduleId, normalizedRemoteAction);
    }

    /**
     * Triages an inbox/notification item (ACKED / READ / SNOOZED / ARCHIVED) locally and forwards to the owning peer.
     */
    public ObjectNode inboxAck(JsonNode params) throws IOException {
        String peerName = params.path("peer").asText("").trim();
        String itemId = params.path("itemId").asText("").trim();
        String messageId = params.path("messageId").asText("").trim();
        String stateRaw = params.path("state").asText("ACKED").trim().toUpperCase(Locale.ROOT);
        long snoozeUntilMs = Math.max(0L, params.path("snoozeUntilMs").asLong(0L));

        TriageState state;
        try {
            state = TriageState.valueOf(stateRaw);
        } catch (IllegalArgumentException e) {
            state = TriageState.ACKED;
        }
        if (!itemId.isBlank()) {
            localInboxStore.setTriage(itemId, state, snoozeUntilMs);
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("itemId", itemId);
        out.put("state", state.name());
        if (!peerName.isBlank() && !KourierModels.LOCAL_PEER.equalsIgnoreCase(peerName)) {
            try {
                ObjectNode remote = PeerKourierClient.ackPeerInbox(kompileHome, peerName, itemId, messageId, state.name(), snoozeUntilMs);
                out.put("remoteAcked", remote.path("ok").asBoolean(true));
            } catch (Exception e) {
                out.put("remoteAcked", false);
                out.put("remoteWarning", e.getMessage());
            }
        }
        return out;
    }

    /**
     * Sends a reply or unblock instruction directly to a peer session.
     */
    public ObjectNode sessionPrompt(JsonNode params) throws IOException {
        String peerName = params.path("peer").asText("").trim();
        String sessionId = params.path("sessionId").asText("").trim();
        String prompt = params.path("prompt").asText("").trim();
        String source = nonBlank(params.path("source").asText(""), "kourier");
        if (peerName.isBlank() || sessionId.isBlank() || prompt.isBlank()) {
            throw new IllegalArgumentException("peer, sessionId, and prompt are required.");
        }
        return PeerKourierClient.sendPeerSessionPrompt(kompileHome, peerName, sessionId, prompt, source);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void addInboxCandidate(
            Map<String, ObjectNode> inboxById,
            Map<String, TriageRecord> localTriage,
            long nowMs,
            String id,
            String peer,
            String kind,
            String priority,
            String title,
            String body,
            long timestampMs,
            String sessionId,
            String source,
            String workingDirectory,
            String projectName,
            String agent,
            String blockedKind,
            String blockedReason,
            String messageId,
            String scheduleId,
            boolean actionable) {
        if (id == null || id.isBlank() || inboxById.containsKey(id)) return;
        TriageRecord tr = localTriage.get(id);
        TriageState state = tr != null && tr.state() != null ? tr.state() : TriageState.UNREAD;
        long snoozeUntil = tr != null ? tr.snoozeUntilMs() : 0L;
        if (state == TriageState.SNOOZED && snoozeUntil > 0 && nowMs >= snoozeUntil) {
            state = TriageState.UNREAD;
            snoozeUntil = 0L;
        }
        ObjectNode item = MAPPER.createObjectNode();
        item.put("id", id);
        item.put("peer", peer);
        item.put("kind", kind);
        item.put("priority", priority);
        item.put("title", title);
        item.put("body", body == null ? "" : body);
        item.put("timestampMs", timestampMs > 0 ? timestampMs : nowMs);
        item.put("triageState", state.name());
        item.put("snoozeUntilMs", snoozeUntil);
        item.put("sessionId", sessionId == null ? "" : sessionId);
        item.put("source", source == null ? "kompile" : source);
        item.put("workingDirectory", workingDirectory == null ? "" : workingDirectory);
        item.put("projectName", projectName == null ? "" : projectName);
        item.put("agent", agent == null ? "" : agent);
        item.put("blockedKind", blockedKind == null ? BlockedKind.NONE.name() : blockedKind);
        item.put("blockedReason", blockedReason == null ? "" : blockedReason);
        item.put("messageId", messageId == null ? "" : messageId);
        item.put("scheduleId", scheduleId == null ? "" : scheduleId);
        item.put("actionable", actionable);
        inboxById.put(id, item);
    }

    private static ScheduleItem buildScheduleItem(JsonNode node, String targetPeer) {
        String id = node.path("id").asText("").trim();
        String title = nonBlank(node.path("title").asText(""), "Untitled reminder");
        ScheduleKind kind = parseEnum(node.path("kind").asText(""), ScheduleKind.class, ScheduleKind.REMINDER);
        ScheduleType scheduleType = parseEnum(node.path("scheduleType").asText(""), ScheduleType.class, ScheduleType.INTERVAL);
        ScheduleActionMode actionMode = parseEnum(
                node.path("actionMode").asText(""),
                ScheduleActionMode.class,
                kind == ScheduleKind.RECURRING_TASK ? ScheduleActionMode.RUN_PROMPT : ScheduleActionMode.NOTIFY_INBOX);
        ScheduleStatus status = parseEnum(node.path("status").asText(""), ScheduleStatus.class, ScheduleStatus.ACTIVE);
        return new ScheduleItem(
                id.isEmpty() ? null : id,
                title,
                kind,
                scheduleType,
                blankToNull(node.path("dueAt").asText("")),
                blankToNull(node.path("schedule").asText("")),
                nonBlank(node.path("timezone").asText(""), "UTC"),
                targetPeer,
                blankToNull(node.path("workingDirectory").asText("")),
                blankToNull(node.path("targetSessionId").asText("")),
                blankToNull(node.path("prompt").asText("")),
                actionMode,
                status,
                blankToNull(node.path("createdAt").asText("")),
                blankToNull(node.path("updatedAt").asText("")),
                blankToNull(node.path("lastFiredAt").asText("")),
                blankToNull(node.path("nextFireAt").asText("")),
                node.path("fireCount").asInt(0),
                blankToNull(node.path("lastResultSessionId").asText("")),
                blankToNull(node.path("lastOutcomeSummary").asText("")),
                "kourier",
                "global",
                blankToNull(node.path("provider").asText("")),
                blankToNull(node.path("model").asText("")),
                blankToNull(node.path("agent").asText("")),
                blankToNull(node.path("thinking").asText(""))
        );
    }

    private static <E extends Enum<E>> E parseEnum(String raw, Class<E> enumType, E fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Enum.valueOf(enumType, raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    private static int priorityRank(String priority) {
        return switch (priority == null ? "" : priority.toUpperCase(Locale.ROOT)) {
            case "URGENT" -> 0;
            case "HIGH" -> 1;
            case "NORMAL" -> 2;
            default -> 3;
        };
    }

    private static long parseTimestampMs(String iso, long fallbackMs) {
        if (iso != null && !iso.isBlank()) {
            try {
                return Instant.parse(iso.trim()).toEpochMilli();
            } catch (Exception ignored) {
                // Fall back below.
            }
        }
        return fallbackMs;
    }

    private static String nonBlank(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
