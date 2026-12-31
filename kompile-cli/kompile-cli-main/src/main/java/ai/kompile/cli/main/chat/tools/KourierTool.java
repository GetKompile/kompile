/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.kourier.KourierAgentEventIndex;
import ai.kompile.cli.common.kourier.KourierInboxStateStore;
import ai.kompile.cli.common.kourier.KourierModels;
import ai.kompile.cli.common.kourier.KourierModels.AgentEvent;
import ai.kompile.cli.common.kourier.KourierModels.ChatPickerOption;
import ai.kompile.cli.common.kourier.KourierModels.KourierAlert;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleActionMode;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleItem;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleKind;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleRunRecord;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleStatus;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleType;
import ai.kompile.cli.common.kourier.KourierScheduleRunner;
import ai.kompile.cli.common.kourier.KourierScheduleStore;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.sync.PeerKourierClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Native MCP / CLI tool allowing any agent in the cluster to create, inspect, pause, resume,
 * delete, and trigger Kourier reminders and recurring scheduled tasks locally or on any paired peer.
 *
 * <p>When {@code targetSessionId} is omitted, Kourier automatically creates and persists a dedicated
 * chat ({@code kourier-<id>}) reused across recurring wake-ups so users can open and chat directly
 * in the context of that reminder or recurring data-pull task.</p>
 */
public final class KourierTool implements CliTool {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final ConcurrentHashMap<Path, KourierScheduleRunner> SHARED_RUNNERS = new ConcurrentHashMap<>();

    private static final Set<String> ACTIONS = Set.of(
            "create_recurring_task",
            "create_reminder",
            "update_schedule",
            "list_schedules",
            "pause",
            "resume",
            "delete",
            "run_now",
            "list_runs",
            "list_events",
            "list_chats",
            "snapshot"
    );

    private final CoordinationStateManager coordination;
    private final Path kompileHomeOverride;
    private final KourierScheduleRunner runnerOverride;

    public KourierTool(CoordinationStateManager coordination) {
        this(coordination, null, null);
    }

    public KourierTool(CoordinationStateManager coordination, Path kompileHomeOverride) {
        this(coordination, kompileHomeOverride, null);
    }

    public KourierTool(
            CoordinationStateManager coordination,
            Path kompileHomeOverride,
            KourierScheduleRunner runnerOverride) {
        this.coordination = coordination;
        this.kompileHomeOverride = kompileHomeOverride;
        this.runnerOverride = runnerOverride;
    }

    @Override
    public String id() {
        return "kourier";
    }

    @Override
    public String permissionKey() {
        return "kourier";
    }

    @Override
    public String description() {
        return "Create, list, pause, resume, delete, and trigger Kourier calendar reminders, recurring agent tasks, "
                + "and real-time agent event feeds across this host and paired Kompile peers. "
                + "action=create_recurring_task|create_reminder|update_schedule|list_schedules|pause|resume|delete|run_now|list_runs|list_events|list_chats|snapshot. "
                + "Recurring tasks default to actionMode=RUN_PROMPT so when due they wake up a real headless agent chat turn "
                + "(pulling data, running tools, streaming live into Kourier's real-time feed, and appearing on the Calendar & Shared Inbox). "
                + "Omit targetSessionId to auto-create and reuse a dedicated persistent chat (kourier-<id>) for that schedule, "
                + "pass targetSessionId='current' to bind to this chat, or pass a sessionId from list_chats. "
                + "Set peer='local' (default) to manage local schedules, peer='<peerName>' to schedule on a paired peer, "
                + "or peer='all' on list_schedules/list_events/snapshot to inspect the whole cluster.";
    }

    @Override
    public String compactHint() {
        return "Kourier cluster calendar, reminders & recurring agent tasks (local or paired peers). "
                + "action=create_recurring_task|create_reminder|update_schedule|list_schedules|pause|resume|delete|run_now|list_runs|list_events|list_chats|snapshot.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
        ObjectNode props = schema.putObject("properties");

        ArrayNode actionEnum = props.putObject("action").put("type", "string").putArray("enum");
        ACTIONS.stream().sorted().forEach(actionEnum::add);

        props.putObject("peer").put("type", "string")
                .put("description", "Target host: 'local' (default), a paired peer name, or 'all' for read actions.");
        props.putObject("id").put("type", "string")
                .put("description", "Schedule ID (required for update_schedule, pause, resume, delete, run_now; optional filter for list_runs).");
        props.putObject("title").put("type", "string")
                .put("description", "Human-readable title shown in Calendar, Schedules, and Shared Inbox.");
        props.putObject("prompt").put("type", "string")
                .put("description", "Prompt/instructions executed when the task wakes up (or reminder body).");
        props.putObject("schedule").put("type", "string")
                .put("description", "5-field cron expression (e.g. '0 8 * * *' for 8:00 AM daily) or interval (e.g. '30m', '6h', '1d').");
        props.putObject("dueAt").put("type", "string")
                .put("description", "ISO-8601 timestamp for one-time reminders (e.g. '2026-12-30T09:00:00Z').");
        props.putObject("timezone").put("type", "string")
                .put("description", "IANA timezone (e.g. 'America/Los_Angeles', 'Asia/Tokyo', 'UTC'). Defaults to host timezone.");

        ArrayNode kindEnum = props.putObject("kind").put("type", "string").putArray("enum");
        kindEnum.add("REMINDER").add("RECURRING_TASK");

        ArrayNode typeEnum = props.putObject("scheduleType").put("type", "string").putArray("enum");
        typeEnum.add("ONCE").add("INTERVAL").add("CRON");

        ArrayNode modeEnum = props.putObject("actionMode").put("type", "string").putArray("enum");
        modeEnum.add("RUN_PROMPT").add("NOTIFY_INBOX");

        ArrayNode statusEnum = props.putObject("status").put("type", "string").putArray("enum");
        statusEnum.add("ACTIVE").add("PAUSED").add("COMPLETED");

        props.putObject("targetSessionId").put("type", "string")
                .put("description", "Optional chat session ID to bind to. Omit to auto-create/reuse a dedicated persistent chat; pass 'current' for this chat.");
        props.putObject("workingDirectory").put("type", "string")
                .put("description", "Working directory for the woken-up agent chat (defaults to current working directory on local host).");
        props.putObject("provider").put("type", "string")
                .put("description", "Optional model provider override (e.g. 'anthropic', 'openai', 'gemini', 'kompile-local', 'peer'). Omit or pass '' to use host default.");
        props.putObject("model").put("type", "string")
                .put("description", "Optional model override for scheduled wake-ups (e.g. 'claude-haiku-4-5', 'gemini-4-neon-high', 'gpt-5.2-codex'). Omit or pass '' to use host default.");
        props.putObject("agent").put("type", "string")
                .put("description", "Optional agent persona override (e.g. 'coder', 'researcher').");
        props.putObject("thinking").put("type", "string")
                .put("description", "Optional thinking/effort level override.");
        props.putObject("previousPeer").put("type", "string")
                .put("description", "When moving an existing schedule to a different peer via update_schedule, the old peer to remove it from.");
        props.putObject("query").put("type", "string")
                .put("description", "Optional search filter for list_chats.");
        props.putObject("limit").put("type", "integer").put("minimum", 1).put("maximum", 300);
        props.putObject("wait").put("type", "boolean")
                .put("description", "For local run_now: if true, wait synchronously for the headless turn to finish (default false).");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        if (params == null || !params.isObject()) {
            return ToolResult.error("Parameters object is required.");
        }
        String action = params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Invalid kourier action: " + action + ". Expected one of: " + ACTIONS);
        }

        context.checkPermission(permissionKey(), "Kourier " + action);

        Path home = kompileHomeOverride != null
                ? kompileHomeOverride.toAbsolutePath().normalize()
                : KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        String peer = normalizePeer(params.path("peer").asText(""));

        try {
            ObjectNode out = switch (action) {
                case "create_recurring_task" -> handleUpsert(home, peer, params, context, true, ScheduleKind.RECURRING_TASK);
                case "create_reminder" -> handleUpsert(home, peer, params, context, true, ScheduleKind.REMINDER);
                case "update_schedule" -> handleUpsert(home, peer, params, context, false, null);
                case "list_schedules" -> handleListSchedules(home, peer, params);
                case "pause", "resume", "delete", "run_now" -> handleScheduleAction(home, peer, action, params);
                case "list_runs" -> handleListRuns(home, peer, params);
                case "list_events" -> handleListEvents(home, peer, params);
                case "list_chats" -> handleListChats(home, peer, params);
                case "snapshot" -> handleSnapshot(home, peer, params);
                default -> errorNode("Unsupported action: " + action);
            };
            if (!out.path("ok").asBoolean(true)) {
                return ToolResult.error(out.toPrettyString());
            }
            return ToolResult.success("Kourier: " + action, out.toPrettyString());
        } catch (IllegalArgumentException e) {
            return ToolResult.error("Kourier " + action + " invalid argument: " + e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("Kourier " + action + " failed: " + e.getMessage());
        }
    }

    private ObjectNode handleUpsert(
            Path home,
            String peer,
            JsonNode params,
            ToolContext context,
            boolean isCreate,
            ScheduleKind defaultKind) throws IOException {
        if ("all".equalsIgnoreCase(peer)) {
            throw new IllegalArgumentException("peer cannot be 'all' when creating or updating a schedule; use 'local' or a specific peer name.");
        }
        boolean isLocal = KourierModels.LOCAL_PEER.equalsIgnoreCase(peer);
        KourierScheduleStore store = new KourierScheduleStore(home);

        String id = blankToNull(params.path("id").asText(null));
        ScheduleItem existing = null;
        if (!isCreate) {
            if (id == null) {
                throw new IllegalArgumentException("id is required for update_schedule.");
            }
            if (isLocal) {
                existing = store.findById(id)
                        .orElseThrow(() -> new IllegalArgumentException("Schedule not found: " + id));
            }
        }

        String title = blankToNull(params.path("title").asText(null));
        if (title == null && existing != null) title = existing.title();
        if (title == null) {
            throw new IllegalArgumentException("title is required.");
        }

        ScheduleKind kind = parseEnum(params.path("kind").asText(null), ScheduleKind.class,
                existing != null ? existing.kind() : (defaultKind != null ? defaultKind : ScheduleKind.RECURRING_TASK));

        String scheduleExpr = blankToNull(params.path("schedule").asText(null));
        if (scheduleExpr == null && existing != null) scheduleExpr = existing.schedule();
        String dueAt = blankToNull(params.path("dueAt").asText(null));
        if (dueAt == null && existing != null) dueAt = existing.dueAt();

        ScheduleType inferredType = inferScheduleType(params.path("scheduleType").asText(null), kind, scheduleExpr, dueAt, existing);
        if (inferredType == ScheduleType.ONCE && dueAt == null) {
            throw new IllegalArgumentException("dueAt (ISO-8601 timestamp) is required for ONCE schedules.");
        }
        if ((inferredType == ScheduleType.CRON || inferredType == ScheduleType.INTERVAL) && scheduleExpr == null) {
            throw new IllegalArgumentException("schedule (cron expression like '0 8 * * *' or interval like '30m') is required for " + inferredType + " schedules.");
        }

        String timezone = blankToNull(params.path("timezone").asText(null));
        if (timezone == null) {
            timezone = existing != null && existing.timezone() != null
                    ? existing.timezone()
                    : ZoneId.systemDefault().getId();
        }

        String prompt = blankToNull(params.path("prompt").asText(null));
        if (prompt == null && existing != null) prompt = existing.prompt();

        ScheduleActionMode defaultMode = kind == ScheduleKind.RECURRING_TASK
                ? ScheduleActionMode.RUN_PROMPT
                : ScheduleActionMode.NOTIFY_INBOX;
        ScheduleActionMode actionMode = parseEnum(params.path("actionMode").asText(null), ScheduleActionMode.class,
                existing != null && existing.actionMode() != null ? existing.actionMode() : defaultMode);

        ScheduleStatus status = parseEnum(params.path("status").asText(null), ScheduleStatus.class,
                existing != null && existing.status() != null ? existing.status() : ScheduleStatus.ACTIVE);

        String targetSessionId = blankToNull(params.path("targetSessionId").asText(null));
        if ("current".equalsIgnoreCase(targetSessionId) || "self".equalsIgnoreCase(targetSessionId)) {
            targetSessionId = context != null ? blankToNull(context.getSessionId()) : null;
        } else if (targetSessionId == null && existing != null) {
            targetSessionId = existing.targetSessionId();
        }

        String workingDir = blankToNull(params.path("workingDirectory").asText(null));
        if (workingDir == null && existing != null) {
            workingDir = existing.workingDirectory();
        }
        if (workingDir == null && isLocal && context != null && context.getWorkingDirectory() != null) {
            workingDir = context.getWorkingDirectory().toAbsolutePath().normalize().toString();
        }

        String provider = params.has("provider")
                ? blankToNull(params.path("provider").asText(null))
                : (existing != null ? existing.provider() : null);
        String model = params.has("model")
                ? blankToNull(params.path("model").asText(null))
                : (existing != null ? existing.model() : null);
        String agent = params.has("agent")
                ? blankToNull(params.path("agent").asText(null))
                : (existing != null ? existing.agent() : null);
        String thinking = params.has("thinking")
                ? blankToNull(params.path("thinking").asText(null))
                : (existing != null ? existing.thinking() : null);

        // On a remote peer, the remote peer's own runner executes schedules whose targetPeer == "local".
        ScheduleItem toSave = new ScheduleItem(
                id,
                title,
                kind,
                inferredType,
                dueAt,
                scheduleExpr,
                timezone,
                KourierModels.LOCAL_PEER,
                workingDir,
                targetSessionId,
                prompt,
                actionMode,
                status,
                existing != null ? existing.createdAt() : null,
                null,
                existing != null ? existing.lastFiredAt() : null,
                existing != null ? existing.nextFireAt() : null,
                existing != null ? existing.fireCount() : 0,
                existing != null ? existing.lastResultSessionId() : null,
                existing != null ? existing.lastOutcomeSummary() : null,
                "kourier",
                existing != null ? existing.loopScope() : null,
                provider,
                model,
                agent,
                thinking
        );

        String previousPeer = blankToNull(params.path("previousPeer").asText(null));
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("peer", peer);
        if (isLocal) {
            ScheduleItem saved = store.upsert(toSave);
            if (previousPeer != null && !KourierModels.LOCAL_PEER.equalsIgnoreCase(previousPeer) && id != null) {
                try {
                    PeerKourierClient.actionPeerSchedule(home, previousPeer, id, "delete");
                } catch (Exception ignored) {
                }
            }
            out.put("dedicatedChat", targetSessionId == null && saved.targetSessionId() != null);
            out.set("schedule", MAPPER.valueToTree(saved));
            return out;
        }

        ObjectNode remoteResp = PeerKourierClient.upsertPeerSchedule(home, peer, MAPPER.valueToTree(toSave));
        if (!remoteResp.path("ok").asBoolean(false)) {
            return errorNode(remoteResp.path("error").asText("Remote schedule upsert failed on peer " + peer));
        }
        if (previousPeer != null && !peer.equalsIgnoreCase(previousPeer) && id != null) {
            try {
                if (KourierModels.LOCAL_PEER.equalsIgnoreCase(previousPeer)) {
                    store.delete(id);
                } else {
                    PeerKourierClient.actionPeerSchedule(home, previousPeer, id, "delete");
                }
            } catch (Exception ignored) {
            }
        }
        JsonNode savedNode = remoteResp.path("schedule");
        out.put("dedicatedChat", targetSessionId == null && !savedNode.path("targetSessionId").asText("").isBlank());
        out.set("schedule", savedNode);
        return out;
    }

    private ObjectNode handleListSchedules(Path home, String peer, JsonNode params) throws IOException {
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("peer", peer);
        ArrayNode arr = out.putArray("schedules");
        if (KourierModels.LOCAL_PEER.equalsIgnoreCase(peer) || "all".equalsIgnoreCase(peer)) {
            KourierScheduleStore store = new KourierScheduleStore(home);
            for (ScheduleItem item : store.listAll()) {
                arr.add(MAPPER.valueToTree(item));
            }
        }
        if (!KourierModels.LOCAL_PEER.equalsIgnoreCase(peer)) {
            int limit = params.path("limit").asInt(120);
            ObjectNode fed = PeerKourierClient.fetchFederatedSnapshots(home, peer, 0L, limit);
            ArrayNode peerErrors = out.putArray("peerErrors");
            for (JsonNode p : fed.path("peers")) {
                String peerName = p.path("peer").asText("");
                if (!p.path("reachable").asBoolean(false)) {
                    peerErrors.addObject().put("peer", peerName).put("error", p.path("error").asText("Unreachable"));
                    continue;
                }
                for (JsonNode s : p.path("schedules")) {
                    if (s.isObject()) {
                        ObjectNode copy = ((ObjectNode) s).deepCopy();
                        copy.put("targetPeer", peerName);
                        arr.add(copy);
                    }
                }
            }
        }
        out.put("count", arr.size());
        return out;
    }

    private ObjectNode handleScheduleAction(Path home, String peer, String action, JsonNode params) throws IOException {
        if ("all".equalsIgnoreCase(peer)) {
            throw new IllegalArgumentException("peer must be 'local' or a specific peer name for " + action + ".");
        }
        String scheduleId = blankToNull(params.path("id").asText(null));
        if (scheduleId == null) {
            throw new IllegalArgumentException("id is required for " + action + ".");
        }
        String wireAction = "run_now".equals(action) ? "run-now" : action;

        if (!KourierModels.LOCAL_PEER.equalsIgnoreCase(peer)) {
            ObjectNode resp = PeerKourierClient.actionPeerSchedule(home, peer, scheduleId, wireAction);
            if (!resp.path("ok").asBoolean(false)) {
                return errorNode(resp.path("error").asText("Remote action failed on peer " + peer));
            }
            resp.put("peer", peer);
            return resp;
        }

        KourierScheduleStore store = new KourierScheduleStore(home);
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("peer", KourierModels.LOCAL_PEER);
        switch (action) {
            case "pause" -> {
                ScheduleItem updated = store.updateStatus(scheduleId, ScheduleStatus.PAUSED)
                        .orElseThrow(() -> new IllegalArgumentException("Schedule not found: " + scheduleId));
                out.set("schedule", MAPPER.valueToTree(updated));
            }
            case "resume" -> {
                ScheduleItem updated = store.updateStatus(scheduleId, ScheduleStatus.ACTIVE)
                        .orElseThrow(() -> new IllegalArgumentException("Schedule not found: " + scheduleId));
                out.set("schedule", MAPPER.valueToTree(updated));
            }
            case "delete" -> out.put("deleted", store.delete(scheduleId));
            case "run_now" -> {
                boolean wait = params.path("wait").asBoolean(false);
                KourierScheduleRunner runner = resolveRunner(home);
                Optional<ScheduleItem> ran = runner.runNow(scheduleId, !wait);
                if (ran.isEmpty()) {
                    return errorNode("Schedule not found or already running: " + scheduleId);
                }
                out.put("triggered", true);
                out.put("async", !wait);
                out.set("schedule", MAPPER.valueToTree(ran.get()));
            }
            default -> throw new IllegalArgumentException("Unsupported action: " + action);
        }
        return out;
    }

    private ObjectNode handleListRuns(Path home, String peer, JsonNode params) throws IOException {
        int limit = Math.max(1, Math.min(params.path("limit").asInt(50), 200));
        String scheduleIdFilter = blankToNull(params.path("id").asText(null));
        int fetchLimit = scheduleIdFilter != null ? Math.max(limit, 200) : limit;
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("peer", peer);
        if (scheduleIdFilter != null) {
            out.put("scheduleId", scheduleIdFilter);
        }
        ArrayNode arr = out.putArray("runs");
        if (KourierModels.LOCAL_PEER.equalsIgnoreCase(peer) || "all".equalsIgnoreCase(peer)) {
            KourierScheduleStore store = new KourierScheduleStore(home);
            for (ScheduleRunRecord rec : store.listRuns(fetchLimit)) {
                if (scheduleIdFilter != null && !scheduleIdFilter.equals(rec.scheduleId())) continue;
                arr.add(MAPPER.valueToTree(rec));
                if (arr.size() >= limit) break;
            }
        }
        if (!KourierModels.LOCAL_PEER.equalsIgnoreCase(peer) && arr.size() < limit) {
            ObjectNode fed = PeerKourierClient.fetchFederatedSnapshots(home, peer, 0L, fetchLimit);
            for (JsonNode p : fed.path("peers")) {
                if (!p.path("reachable").asBoolean(false)) continue;
                for (JsonNode r : p.path("runs")) {
                    if (scheduleIdFilter != null && !scheduleIdFilter.equals(r.path("scheduleId").asText(""))) continue;
                    arr.add(r);
                    if (arr.size() >= limit) break;
                }
                if (arr.size() >= limit) break;
            }
        }
        out.put("count", arr.size());
        return out;
    }

    private ObjectNode handleListEvents(Path home, String peer, JsonNode params) throws IOException {
        int limit = Math.max(1, Math.min(params.path("limit").asInt(60), 200));
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("peer", peer);
        List<AgentEvent> all = new ArrayList<>();
        if (KourierModels.LOCAL_PEER.equalsIgnoreCase(peer) || "all".equalsIgnoreCase(peer)) {
            KourierAgentEventIndex idx = new KourierAgentEventIndex(home);
            all.addAll(idx.refreshAndList(KourierModels.LOCAL_PEER, 0L, limit));
        }
        if (!KourierModels.LOCAL_PEER.equalsIgnoreCase(peer)) {
            ObjectNode fed = PeerKourierClient.fetchFederatedSnapshots(home, peer, 0L, limit);
            for (JsonNode p : fed.path("peers")) {
                if (!p.path("reachable").asBoolean(false)) continue;
                for (JsonNode ev : p.path("events")) {
                    try {
                        all.add(MAPPER.treeToValue(ev, AgentEvent.class));
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        all.sort(Comparator.comparingLong(AgentEvent::timestampMs).reversed());
        if (all.size() > limit) {
            all = all.subList(0, limit);
        }
        out.set("events", MAPPER.valueToTree(all));
        out.put("count", all.size());
        return out;
    }

    private ObjectNode handleListChats(Path home, String peer, JsonNode params) throws IOException {
        String query = blankToNull(params.path("query").asText(null));
        int limit = Math.max(1, Math.min(params.path("limit").asInt(60), 200));
        String qLower = query != null ? query.toLowerCase(Locale.ROOT) : null;

        List<AgentEvent> events = new ArrayList<>();
        if (KourierModels.LOCAL_PEER.equalsIgnoreCase(peer) || "all".equalsIgnoreCase(peer)) {
            KourierAgentEventIndex idx = new KourierAgentEventIndex(home);
            events.addAll(idx.refreshAndList(KourierModels.LOCAL_PEER, 0L, 200));
        }
        if (!KourierModels.LOCAL_PEER.equalsIgnoreCase(peer)) {
            ObjectNode fed = PeerKourierClient.fetchFederatedSnapshots(home, peer, 0L, 200);
            for (JsonNode p : fed.path("peers")) {
                if (!p.path("reachable").asBoolean(false)) continue;
                String peerLabel = p.path("peer").asText(peer);
                for (JsonNode evNode : p.path("events")) {
                    try {
                        JsonNode targetNode = evNode;
                        String rawPeer = evNode.path("peer").asText("");
                        if (evNode.isObject() && (rawPeer.isBlank() || KourierModels.LOCAL_PEER.equalsIgnoreCase(rawPeer))) {
                            ObjectNode copy = ((ObjectNode) evNode).deepCopy();
                            copy.put("peer", peerLabel);
                            targetNode = copy;
                        }
                        events.add(MAPPER.treeToValue(targetNode, AgentEvent.class));
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        events.sort(Comparator.comparingLong(AgentEvent::timestampMs).reversed());

        List<ChatPickerOption> chats = new ArrayList<>();
        for (AgentEvent ev : events) {
            if (ev.sessionId() == null || ev.sessionId().isBlank()) continue;
            if (qLower != null) {
                boolean match = containsLower(ev.title(), qLower)
                        || containsLower(ev.projectName(), qLower)
                        || containsLower(ev.workingDirectory(), qLower)
                        || containsLower(ev.sessionId(), qLower);
                if (!match) continue;
            }
            String effectivePeer = (ev.peer() == null || ev.peer().isBlank()) ? KourierModels.LOCAL_PEER : ev.peer();
            chats.add(new ChatPickerOption(
                    effectivePeer,
                    ev.sessionId(),
                    ev.source(),
                    ev.sourceDisplayName(),
                    ev.title(),
                    ev.workingDirectory(),
                    ev.projectName(),
                    ev.status(),
                    ev.timestampMs()
            ));
            if (chats.size() >= limit) break;
        }
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("peer", peer).put("count", chats.size());
        out.set("chats", MAPPER.valueToTree(chats));
        return out;
    }

    private ObjectNode handleSnapshot(Path home, String peer, JsonNode params) throws IOException {
        int limit = Math.max(1, Math.min(params.path("limit").asInt(80), 200));
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("peer", peer);
        if (KourierModels.LOCAL_PEER.equalsIgnoreCase(peer) || "all".equalsIgnoreCase(peer)) {
            KourierAgentEventIndex idx = new KourierAgentEventIndex(home);
            KourierScheduleStore store = new KourierScheduleStore(home);
            KourierInboxStateStore inbox = new KourierInboxStateStore(home);
            ObjectNode local = out.putObject("local");
            local.set("events", MAPPER.valueToTree(idx.refreshAndList(KourierModels.LOCAL_PEER, 0L, limit)));
            local.set("schedules", MAPPER.valueToTree(store.listAll()));
            local.set("runs", MAPPER.valueToTree(store.listRuns(Math.min(limit, 50))));
            List<KourierAlert> alerts = inbox.listAlerts(Math.min(limit, 50));
            local.set("alerts", MAPPER.valueToTree(alerts));
        }
        if (!KourierModels.LOCAL_PEER.equalsIgnoreCase(peer)) {
            ObjectNode fed = PeerKourierClient.fetchFederatedSnapshots(home, peer, 0L, limit);
            out.set("peers", fed.path("peers"));
        }
        return out;
    }

    private KourierScheduleRunner resolveRunner(Path home) {
        if (runnerOverride != null) {
            return runnerOverride;
        }
        return SHARED_RUNNERS.computeIfAbsent(home, KourierScheduleRunner::new);
    }

    private static ScheduleType inferScheduleType(
            String rawType,
            ScheduleKind kind,
            String scheduleExpr,
            String dueAt,
            ScheduleItem existing) {
        if (rawType != null && !rawType.isBlank()) {
            return ScheduleType.valueOf(rawType.trim().toUpperCase(Locale.ROOT));
        }
        if (existing != null && existing.scheduleType() != null) {
            return existing.scheduleType();
        }
        if (dueAt != null && scheduleExpr == null) {
            return ScheduleType.ONCE;
        }
        if (scheduleExpr != null) {
            return scheduleExpr.trim().contains(" ") ? ScheduleType.CRON : ScheduleType.INTERVAL;
        }
        return kind == ScheduleKind.REMINDER ? ScheduleType.ONCE : ScheduleType.CRON;
    }

    private static <E extends Enum<E>> E parseEnum(String raw, Class<E> enumClass, E fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return Enum.valueOf(enumClass, raw.trim().toUpperCase(Locale.ROOT));
    }

    private static String normalizePeer(String raw) {
        if (raw == null || raw.isBlank()) {
            return KourierModels.LOCAL_PEER;
        }
        return raw.trim();
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static boolean containsLower(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static ObjectNode errorNode(String message) {
        return MAPPER.createObjectNode().put("ok", false).put("error", message);
    }
}
