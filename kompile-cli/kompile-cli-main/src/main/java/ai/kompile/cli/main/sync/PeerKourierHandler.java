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

import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.kourier.KourierAgentEventIndex;
import ai.kompile.cli.common.kourier.KourierInboxStateStore;
import ai.kompile.cli.common.kourier.KourierModels.AgentEvent;
import ai.kompile.cli.common.kourier.KourierModels.KourierAlert;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleActionMode;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleItem;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleKind;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleRunRecord;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleStatus;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleType;
import ai.kompile.cli.common.kourier.KourierModels.TriageState;
import ai.kompile.cli.common.kourier.KourierScheduleRunner;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.kourier.KourierScheduleStore;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Server-side mTLS peer RPC handler for Kourier multi-peer scheduling, agent event indexing,
 * and shared inbox federation.
 */
public final class PeerKourierHandler {

    public static final String OP_SNAPSHOT = "kourier_snapshot";
    public static final String OP_SCHEDULE_UPSERT = "kourier_schedule_upsert";
    public static final String OP_SCHEDULE_ACTION = "kourier_schedule_action";
    public static final String OP_INBOX_ACK = "kourier_inbox_ack";
    public static final String OP_SESSION_PROMPT = "kourier_session_prompt";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final Path kompileHome;
    private final CoordinationStateManager coordination;
    private final boolean enabled;
    private final KourierAgentEventIndex eventIndex;
    private final KourierScheduleStore scheduleStore;
    private final KourierInboxStateStore inboxStateStore;
    private final Supplier<KourierScheduleRunner> scheduleRunnerSupplier;

    public PeerKourierHandler(Path kompileHome, CoordinationStateManager coordination, boolean enabled) {
        this(kompileHome, coordination, enabled, null);
    }

    public PeerKourierHandler(
            Path kompileHome,
            CoordinationStateManager coordination,
            boolean enabled,
            Supplier<KourierScheduleRunner> scheduleRunnerSupplier) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.coordination = coordination;
        this.enabled = enabled;
        this.eventIndex = new KourierAgentEventIndex(this.kompileHome);
        this.scheduleStore = new KourierScheduleStore(this.kompileHome);
        this.inboxStateStore = new KourierInboxStateStore(this.kompileHome);
        this.scheduleRunnerSupplier = scheduleRunnerSupplier;
    }

    public static boolean isKourierOp(String op) {
        return OP_SNAPSHOT.equals(op)
                || OP_SCHEDULE_UPSERT.equals(op)
                || OP_SCHEDULE_ACTION.equals(op)
                || OP_INBOX_ACK.equals(op)
                || OP_SESSION_PROMPT.equals(op);
    }

    public ObjectNode handle(JsonNode request) {
        int id = request.path("id").asInt();
        String op = request.path("op").asText("");
        if (!enabled) {
            return SyncProtocol.error(id, "Kourier peer operations are disabled on this listener.");
        }
        try {
            return switch (op) {
                case OP_SNAPSHOT -> handleSnapshot(id, request);
                case OP_SCHEDULE_UPSERT -> handleScheduleUpsert(id, request);
                case OP_SCHEDULE_ACTION -> handleScheduleAction(id, request);
                case OP_INBOX_ACK -> handleInboxAck(id, request);
                case OP_SESSION_PROMPT -> handleSessionPrompt(id, request);
                default -> SyncProtocol.error(id, "Unknown kourier op: " + op);
            };
        } catch (IllegalArgumentException e) {
            return SyncProtocol.error(id, e.getMessage());
        } catch (Exception e) {
            return SyncProtocol.error(id, "Kourier op '" + op + "' failed: " + e.getMessage());
        }
    }

    private ObjectNode handleSnapshot(int id, JsonNode request) {
        long sinceMs = Math.max(0L, request.path("sinceMs").asLong(0L));
        int limit = request.path("limit").asInt(120);
        String peerLabel = request.path("peerName").asText("local");

        List<AgentEvent> events = eventIndex.refreshAndList(peerLabel, sinceMs, limit);
        List<ScheduleItem> schedules = scheduleStore.listAll();
        List<ScheduleRunRecord> runs = scheduleStore.listRuns(Math.min(limit, 100));
        List<KourierAlert> alerts = inboxStateStore.listAlerts(Math.min(limit, 100));

        ObjectNode res = SyncProtocol.ok(id);
        res.put("generatedAtMs", System.currentTimeMillis());
        res.set("events", MAPPER.valueToTree(events));
        res.set("schedules", MAPPER.valueToTree(schedules));
        res.set("runs", MAPPER.valueToTree(runs));
        res.set("alerts", MAPPER.valueToTree(alerts));
        if (coordination != null) {
            try {
                res.set("coordinationMessages", MAPPER.valueToTree(coordination.readMessages(50)));
            } catch (Exception ignored) {
                res.putArray("coordinationMessages");
            }
        } else {
            res.putArray("coordinationMessages");
        }
        res.set("channelInbox", collectChannelInboxRequests());
        return res;
    }

    private ObjectNode handleScheduleUpsert(int id, JsonNode request) throws Exception {
        JsonNode itemNode = request.path("schedule");
        if (!itemNode.isObject()) {
            return SyncProtocol.error(id, "schedule object is required.");
        }
        ScheduleItem input = MAPPER.treeToValue(itemNode, ScheduleItem.class);
        // Schedules pushed from another peer run locally on this receiving peer.
        ScheduleItem normalized = input.withTargetPeer(ai.kompile.cli.common.kourier.KourierModels.LOCAL_PEER);
        ScheduleItem saved = scheduleStore.upsert(normalized);
        ObjectNode res = SyncProtocol.ok(id);
        res.set("schedule", MAPPER.valueToTree(saved));
        return res;
    }

    private ObjectNode handleScheduleAction(int id, JsonNode request) throws Exception {
        String scheduleId = request.path("scheduleId").asText("").trim();
        String action = request.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (scheduleId.isBlank() || action.isBlank()) {
            return SyncProtocol.error(id, "scheduleId and action are required.");
        }
        ObjectNode res = SyncProtocol.ok(id);
        switch (action) {
            case "pause" -> {
                Optional<ScheduleItem> updated = scheduleStore.updateStatus(scheduleId, ScheduleStatus.PAUSED);
                if (updated.isEmpty()) return SyncProtocol.error(id, "Schedule not found: " + scheduleId);
                res.set("schedule", MAPPER.valueToTree(updated.get()));
            }
            case "resume", "activate" -> {
                Optional<ScheduleItem> updated = scheduleStore.updateStatus(scheduleId, ScheduleStatus.ACTIVE);
                if (updated.isEmpty()) return SyncProtocol.error(id, "Schedule not found: " + scheduleId);
                res.set("schedule", MAPPER.valueToTree(updated.get()));
            }
            case "complete" -> {
                Optional<ScheduleItem> updated = scheduleStore.updateStatus(scheduleId, ScheduleStatus.COMPLETED);
                if (updated.isEmpty()) return SyncProtocol.error(id, "Schedule not found: " + scheduleId);
                res.set("schedule", MAPPER.valueToTree(updated.get()));
            }
            case "delete", "remove" -> res.put("deleted", scheduleStore.delete(scheduleId));
            case "run-now", "run_now" -> {
                KourierScheduleRunner shared = scheduleRunnerSupplier != null ? scheduleRunnerSupplier.get() : null;
                Optional<ScheduleItem> ran;
                if (shared != null) {
                    ran = shared.runNow(scheduleId, true);
                } else {
                    try (KourierScheduleRunner ephemeral = new KourierScheduleRunner(
                            kompileHome, scheduleStore, inboxStateStore, null, null)) {
                        ran = ephemeral.runNow(scheduleId, false);
                    }
                }
                if (ran.isEmpty()) return SyncProtocol.error(id, "Schedule not found: " + scheduleId);
                res.put("triggered", true);
                res.set("schedule", MAPPER.valueToTree(ran.get()));
            }
            default -> {
                return SyncProtocol.error(id, "Unsupported schedule action: " + action);
            }
        }
        return res;
    }

    private ObjectNode handleInboxAck(int id, JsonNode request) throws Exception {
        String itemId = request.path("itemId").asText("").trim();
        String messageId = request.path("messageId").asText("").trim();
        String stateRaw = request.path("state").asText("ACKED").trim().toUpperCase(Locale.ROOT);
        long snoozeUntilMs = request.path("snoozeUntilMs").asLong(0L);

        ObjectNode res = SyncProtocol.ok(id);
        if (!messageId.isBlank() && coordination != null) {
            res.put("coordinationAcked", coordination.acknowledgeMessage(messageId));
        }
        if (!itemId.isBlank()) {
            TriageState state;
            try {
                state = TriageState.valueOf(stateRaw);
            } catch (IllegalArgumentException e) {
                state = TriageState.ACKED;
            }
            res.set("triage", MAPPER.valueToTree(inboxStateStore.setTriage(itemId, state, snoozeUntilMs)));
        }
        return res;
    }

    private ObjectNode handleSessionPrompt(int id, JsonNode request) throws Exception {
        String sessionId = request.path("sessionId").asText("").trim();
        String prompt = request.path("prompt").asText("").trim();
        String source = request.path("source").asText("kourier").trim();
        boolean resumeIfIdle = request.path("resumeIfIdle").asBoolean(true);
        String requestedWorkDir = request.path("workingDirectory").asText("").trim();
        if (sessionId.isBlank() || prompt.isBlank()) {
            return SyncProtocol.error(id, "sessionId and prompt are required.");
        }
        if (!SessionChannelInbox.isSafeSessionId(sessionId)) {
            return SyncProtocol.error(id, "Invalid sessionId: " + sessionId);
        }
        Path convDir = kompileHome.resolve("conversations");
        if (SessionChannelInbox.isLiveListener(convDir, sessionId)) {
            Path inboxDir = SessionChannelInbox.inboxDir(convDir, sessionId);
            Files.createDirectories(inboxDir);
            String reqId = "kourier-" + java.util.UUID.randomUUID().toString().substring(0, 8);
            SessionChannelInbox.Request reqObj = new SessionChannelInbox.Request(
                    reqId, source.isBlank() ? "kourier" : source, prompt, java.time.Instant.now().toString());
            Path tmp = Files.createTempFile(inboxDir, ".req-", ".tmp");
            Path target = inboxDir.resolve("req-" + System.currentTimeMillis() + "-" + reqId + ".json");
            Files.writeString(tmp, MAPPER.writeValueAsString(reqObj), StandardCharsets.UTF_8);
            Files.move(tmp, target);
            return SyncProtocol.ok(id)
                    .put("requestId", reqId)
                    .put("delivered", true)
                    .put("deliveryMode", "live_inbox");
        }
        boolean transcriptExists = Files.isRegularFile(convDir.resolve(sessionId + ".txt"));
        KourierScheduleRunner shared = scheduleRunnerSupplier != null ? scheduleRunnerSupplier.get() : null;
        if (resumeIfIdle && shared != null && (transcriptExists || !requestedWorkDir.isBlank())) {
            String effectiveWorkDir = requestedWorkDir.isBlank() ? null : requestedWorkDir;
            String nowIso = java.time.Instant.now().toString();
            String titleSource = source.isBlank() ? "kourier" : source;
            String shortPrompt = prompt.replace('\n', ' ').trim();
            if (shortPrompt.length() > 72) shortPrompt = shortPrompt.substring(0, 69) + "...";
            ScheduleItem oneShot = new ScheduleItem(
                    null,
                    "Peer prompt (" + titleSource + "): " + shortPrompt,
                    ScheduleKind.REMINDER,
                    ScheduleType.ONCE,
                    nowIso,
                    null,
                    java.time.ZoneId.systemDefault().getId(),
                    ai.kompile.cli.common.kourier.KourierModels.LOCAL_PEER,
                    effectiveWorkDir,
                    sessionId,
                    prompt,
                    ScheduleActionMode.RUN_PROMPT,
                    ScheduleStatus.ACTIVE,
                    null, null, null, nowIso, 0, null, null, "kourier", null,
                    null, null, null, null);
            ScheduleItem saved = scheduleStore.upsert(oneShot);
            Optional<ScheduleItem> ran = shared.runNow(saved.id(), true);
            if (ran.isPresent()) {
                return SyncProtocol.ok(id)
                        .put("requestId", saved.id())
                        .put("scheduleId", saved.id())
                        .put("targetSessionId", sessionId)
                        .put("delivered", true)
                        .put("deliveryMode", "resumed_async");
            }
            return SyncProtocol.error(id, "Target session '" + sessionId + "' is already busy running a scheduled turn.");
        }
        if (!transcriptExists) {
            return SyncProtocol.error(id, "Target session '" + sessionId
                    + "' has no live interactive inbox listener and no saved transcript on this peer.");
        }
        return SyncProtocol.error(id, "Target session '" + sessionId
                + "' has no live interactive inbox listener. Enable resumeIfIdle=true, use kourier create_reminder+run_now, or use task(peer=...) to spawn a subagent.");
    }

    private ArrayNode collectChannelInboxRequests() {
        ArrayNode arr = MAPPER.createArrayNode();
        Path convDir = kompileHome.resolve("conversations");
        if (!Files.isDirectory(convDir)) {
            return arr;
        }
        try (DirectoryStream<Path> sessions = Files.newDirectoryStream(convDir)) {
            for (Path sessionDir : sessions) {
                if (!Files.isDirectory(sessionDir)) continue;
                String sessionId = sessionDir.getFileName().toString();
                if (!SessionChannelInbox.isSafeSessionId(sessionId)) continue;
                Path inboxDir = sessionDir.resolve("channel-inbox");
                if (!Files.isDirectory(inboxDir)) continue;
                boolean live = SessionChannelInbox.isLiveListener(convDir, sessionId);
                try (DirectoryStream<Path> reqs = Files.newDirectoryStream(inboxDir, "req-*.json")) {
                    for (Path reqFile : reqs) {
                        try {
                            JsonNode n = MAPPER.readTree(Files.readString(reqFile, StandardCharsets.UTF_8));
                            ObjectNode item = arr.addObject();
                            item.put("sessionId", sessionId);
                            item.put("requestId", n.path("requestId").asText(reqFile.getFileName().toString()));
                            item.put("channelSource", n.path("source").asText("channel"));
                            item.put("prompt", n.path("prompt").asText(""));
                            item.put("createdAt", n.path("createdAt").asText(""));
                            item.put("liveListener", live);
                            item.put("lastModifiedMillis", Files.getLastModifiedTime(reqFile).toMillis());
                        } catch (Exception ignored) {
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return arr;
    }
}
