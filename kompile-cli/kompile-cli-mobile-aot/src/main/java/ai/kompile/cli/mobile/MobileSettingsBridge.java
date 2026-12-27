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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.MessageQueue;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.ScheduledLoopManager;
import ai.kompile.cli.main.chat.SessionModelLadder;
import ai.kompile.cli.main.chat.config.AutoCompactSettings;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ModelContextResolver;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.exec.ChatSessionStateStore;
import ai.kompile.cli.main.chat.exec.WebCommandResolver;
import ai.kompile.cli.main.chat.exec.WebHarnessSettings;
import ai.kompile.cli.main.chat.exec.WebHooksSettings;
import ai.kompile.cli.main.chat.exec.WebPermissionSettings;
import ai.kompile.cli.main.chat.tools.ToolContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java mobile bridge for web-harness Session Config, Failover, Safety (Permissions &amp; Hooks),
 * Enforcers/Judge, Auto-Compact, Reminders, Scheduled Loops, and Message Queue.
 *
 * <p>Delegates directly to {@code kompile-cli-main}'s authoritative stores and web adapters so
 * mobile and web share identical validation and on-disk formats.</p>
 */
final class MobileSettingsBridge {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final Path kompileHome;
    private final Path workDir;
    private final ChatSessionStateStore sessionStateStore = new ChatSessionStateStore();
    private final ModelContextResolver modelContextResolver = new ModelContextResolver();
    private final Map<String, MessageQueue> sessionQueues = new ConcurrentHashMap<>();
    private final Map<String, ScheduledLoopManager> sessionLoops = new ConcurrentHashMap<>();

    MobileSettingsBridge(Path kompileHome, Path workDir) {
        this.kompileHome = kompileHome;
        this.workDir = workDir;
    }

    ChatSessionStateStore sessionStateStore() {
        return sessionStateStore;
    }

    // ── Subagent Policy & Failover ────────────────────────────────────────────

    ObjectNode getSubagentPolicy() throws IOException {
        ObjectNode out = ok();
        out.set("subagents", WebHarnessSettings.subagents());
        return out;
    }

    ObjectNode saveSubagentPolicy(JsonNode params) throws IOException {
        ObjectNode payload = params.has("payload") && params.get("payload").isObject()
                ? (ObjectNode) params.get("payload")
                : (params.isObject() ? (ObjectNode) params : MAPPER.createObjectNode());
        WebCommandResolver.Resolution res = WebHarnessSettings.subagents("save " + MAPPER.writeValueAsString(payload));
        ObjectNode out = fromResolution(res);
        out.set("subagents", WebHarnessSettings.subagents());
        return out;
    }

    ObjectNode getFailover(JsonNode params) throws IOException {
        String target = params.path("target").asText("lead").trim().toLowerCase(Locale.ROOT);
        String sessionId = params.path("sessionId").asText("default").trim();
        ObjectNode out = ok().put("target", target);
        if ("child".equals(target) || "subagent".equals(target)) {
            ObjectNode sub = WebHarnessSettings.subagents();
            out.set("failover", sub.path("failover"));
        } else {
            SessionModelLadder ladder = SessionModelLadder.load(sessionId, workDir);
            ObjectNode data = MAPPER.createObjectNode();
            data.put("enabled", ladder.enabled());
            data.set("rungs", MAPPER.valueToTree(ladder.rungs()));
            out.set("failover", data);
        }
        return out;
    }

    ObjectNode saveFailover(JsonNode params) throws IOException {
        String target = params.path("target").asText("lead").trim().toLowerCase(Locale.ROOT);
        String sessionId = params.path("sessionId").asText("default").trim();
        boolean enabled = params.path("enabled").asBoolean(true);
        if ("child".equals(target) || "subagent".equals(target)) {
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("enabled", enabled);
            if (params.has("rungs") && params.get("rungs").isArray()) {
                payload.set("rungs", params.get("rungs").deepCopy());
            } else {
                payload.putArray("rungs");
            }
            WebCommandResolver.Resolution res = WebHarnessSettings.subagents("failover save " + MAPPER.writeValueAsString(payload));
            ObjectNode out = fromResolution(res);
            out.set("failover", getFailover(params).path("failover"));
            return out;
        }
        SessionModelLadder ladder = SessionModelLadder.load(sessionId, workDir);
        ladder.setEnabled(enabled);
        List<SessionModelLadder.ModelRung> parsedRungs = new ArrayList<>();
        JsonNode rungsNode = params.path("rungs");
        if (rungsNode.isArray()) {
            for (JsonNode r : rungsNode) {
                String provider = r.path("provider").asText("").trim();
                String model = r.path("model").asText("").trim();
                String cred = r.path("credentialName").asText("").trim();
                String label = r.path("label").asText("").trim();
                if (!model.isEmpty()) {
                    parsedRungs.add(new SessionModelLadder.ModelRung(
                            provider.isEmpty() ? null : provider,
                            model,
                            cred.isEmpty() ? null : cred,
                            label.isEmpty() ? null : label));
                }
            }
        }
        ladder.replaceRungs(parsedRungs);
        ladder.save();
        ObjectNode out = ok().put("target", target);
        out.set("failover", getFailover(params).path("failover"));
        return out;
    }

    // ── Permissions & Hooks ───────────────────────────────────────────────────

    ObjectNode getPermissions(ToolContext context) {
        return fromResolution(WebPermissionSettings.resolve("list", context, true));
    }

    ObjectNode mutatePermissions(JsonNode params, ToolContext context) {
        String args = params.path("arguments").asText("").trim();
        if (args.isEmpty() && params.has("payload") && params.get("payload").isObject()) {
            String op = params.path("op").asText("save").trim();
            args = op + " " + params.get("payload").toString();
        } else if (args.isEmpty() && params.has("mode")) {
            args = "mode " + params.path("mode").asText("supervised");
        }
        return fromResolution(WebPermissionSettings.resolve(args.isEmpty() ? "list" : args, context, true));
    }

    ObjectNode getHooks(ToolContext context) {
        return fromResolution(WebHooksSettings.resolve("list", context, true));
    }

    ObjectNode mutateHooks(JsonNode params, ToolContext context) {
        String args = params.path("arguments").asText("").trim();
        if (args.isEmpty()) {
            String action = params.path("action").asText("").trim();
            JsonNode payload = params.path("payload");
            if (!action.isEmpty() && payload.isObject()) {
                args = action + " " + payload.toString();
            } else if (!action.isEmpty()) {
                args = action;
            }
        }
        return fromResolution(WebHooksSettings.resolve(args, context, true));
    }

    // ── Enforcer & Judge ──────────────────────────────────────────────────────

    private static final String PROCESS_ENFORCER_REL = "config/process-enforcer-config.json";
    private static final String BUILD_ENFORCER_REL = "config/build-enforcer-config.json";

    ObjectNode getEnforcers() throws IOException {
        EnforcerConfig responseCfg = EnforcerConfig.load(workDir);
        ObjectNode out = ok();
        out.set("process", loadCommandEnforcerJson(kompileHome.resolve(PROCESS_ENFORCER_REL)));
        out.set("build", loadCommandEnforcerJson(kompileHome.resolve(BUILD_ENFORCER_REL)));
        ObjectNode judge = out.putObject("judge");
        judge.put("enabled", responseCfg != null && responseCfg.isEnforcementEnabled());
        judge.put("mode", responseCfg != null && responseCfg.getJudgeMode() != null ? responseCfg.getJudgeMode() : "auto");
        return out;
    }

    ObjectNode saveEnforcer(JsonNode params) throws IOException {
        String kind = params.path("kind").asText("process").trim().toLowerCase(Locale.ROOT);
        if ("judge".equals(kind)) {
            EnforcerConfig cfg = EnforcerConfig.load(workDir);
            if (cfg == null) cfg = new EnforcerConfig();
            if (params.has("mode") && params.get("mode").isTextual()) {
                cfg.setJudgeMode(params.get("mode").asText("auto"));
            }
            if (params.has("inlineRules") && params.get("inlineRules").isTextual()) {
                cfg.setInlineRules(params.get("inlineRules").asText(""));
            }
            cfg.save(workDir);
            return getEnforcers();
        }
        boolean enabled = params.path("enabled").asBoolean(true);
        ObjectNode saved = MAPPER.createObjectNode();
        saved.put("enabled", enabled);
        ArrayNode patterns = saved.putArray("bannedPatterns");
        JsonNode arr = params.path("bannedPatterns");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                if (n.isTextual() && !n.asText().isBlank()) {
                    patterns.add(n.asText());
                }
            }
        }
        Path target = "build".equals(kind)
                ? kompileHome.resolve(BUILD_ENFORCER_REL)
                : kompileHome.resolve(PROCESS_ENFORCER_REL);
        writeJsonAtomic(target, saved);
        return getEnforcers();
    }

    // ── Auto-Compact & Session State (Plan Mode / Thinking) ───────────────────

    ObjectNode getAutoCompact(ChatConfig cfg) {
        ModelContextResolver.ModelLimits limits = modelContextResolver.resolveLimits(cfg, null);
        int modelMaxContextWindow = modelContextResolver.resolveNativeMaxContextWindow(cfg, null);
        ObjectNode out = ok();
        ObjectNode ac = out.putObject("autoCompact");
        ac.put("enabled", cfg.isAutoCompactEnabled());
        ac.put("threshold", cfg.getAutoCompactThreshold());
        ac.put("reserveTokens", cfg.getCompactionReserveTokens());
        ac.put("contextWindowTokens", cfg.getContextWindowTokens());
        ac.put("maxOutputTokens", cfg.getMaxOutputTokens());
        ac.put("effectiveContextWindow", limits.contextWindow());
        ac.put("effectiveMaxOutputTokens", limits.maxOutputTokens());
        ac.put("modelMaxContextWindow", modelMaxContextWindow);
        ac.put("localMode", cfg.getLocalCompactionMode());
        return out;
    }

    ObjectNode setAutoCompact(ChatConfig cfg, JsonNode params) throws IOException {
        boolean nextEnabled = cfg.isAutoCompactEnabled();
        double nextThreshold = cfg.getAutoCompactThreshold();
        int nextReserve = cfg.getCompactionReserveTokens();
        int nextContextWindow = cfg.getContextWindowTokens();
        int nextMaxOutput = cfg.getMaxOutputTokens();
        String nextLocalMode = cfg.getLocalCompactionMode();

        try {
            if (params.has("enabled") && params.get("enabled").isBoolean()) {
                nextEnabled = params.get("enabled").asBoolean();
            }
            if (params.has("threshold") && !params.get("threshold").isNull()) {
                String raw = params.get("threshold").asText("");
                if (!raw.isBlank()) {
                    nextThreshold = AutoCompactSettings.parseThreshold(raw);
                }
            }
            if (params.has("reserveTokens") && !params.get("reserveTokens").isNull()) {
                nextReserve = AutoCompactSettings.parseTokens(params.get("reserveTokens").asText("auto"));
            }
            if (params.has("contextWindowTokens") && !params.get("contextWindowTokens").isNull()) {
                nextContextWindow = AutoCompactSettings.parseTokens(params.get("contextWindowTokens").asText("auto"));
            }
            if (params.has("maxOutputTokens") && !params.get("maxOutputTokens").isNull()) {
                nextMaxOutput = AutoCompactSettings.parseTokens(params.get("maxOutputTokens").asText("auto"));
            }
            if (params.has("localMode") && params.get("localMode").isTextual()) {
                nextLocalMode = AutoCompactSettings.parseLocalMode(params.get("localMode").asText());
            }
        } catch (IllegalArgumentException e) {
            return errorNode(e.getMessage() != null ? e.getMessage() : "Invalid auto-compact parameter.");
        }

        int modelMaxContextWindow = modelContextResolver.resolveNativeMaxContextWindow(cfg, null);
        if (nextContextWindow > 0) {
            if (nextContextWindow < 512) {
                return errorNode("Context window must be at least 512 tokens (got " + nextContextWindow + ").");
            }
            if (modelMaxContextWindow > 0 && nextContextWindow > modelMaxContextWindow) {
                return errorNode("Context window " + nextContextWindow
                        + " exceeds the active model's maximum of " + modelMaxContextWindow + " tokens.");
            }
        }

        int effectiveContextWindow = nextContextWindow > 0
                ? nextContextWindow
                : (modelMaxContextWindow > 0
                        ? modelMaxContextWindow
                        : modelContextResolver.resolveLimits(cfg, null).contextWindow());
        if (nextMaxOutput > 0) {
            if (nextMaxOutput < 64) {
                return errorNode("Max output tokens must be at least 64 (got " + nextMaxOutput + ").");
            }
            if (effectiveContextWindow > 0 && nextMaxOutput >= effectiveContextWindow) {
                return errorNode("Max output tokens (" + nextMaxOutput
                        + ") must be less than the effective context window (" + effectiveContextWindow + ").");
            }
        }

        cfg.setAutoCompactEnabled(nextEnabled);
        cfg.setAutoCompactThreshold(nextThreshold);
        cfg.setCompactionReserveTokens(nextReserve);
        cfg.setContextWindowTokens(nextContextWindow);
        cfg.setMaxOutputTokens(nextMaxOutput);
        cfg.setLocalCompactionMode(nextLocalMode);
        cfg.saveGlobal();
        return getAutoCompact(cfg);
    }

    ObjectNode getSessionState(String sessionId) {
        String sid = normalizeSessionId(sessionId);
        ChatSessionStateStore.SessionState state = sessionStateStore.load(sid, workDir);
        ObjectNode out = ok().put("sessionId", sid);
        out.put("planMode", state != null && state.planMode());
        out.put("provider", state != null && state.provider() != null ? state.provider() : "");
        out.put("model", state != null && state.model() != null ? state.model() : "");
        out.put("role", state != null && state.role() != null ? state.role() : "");
        out.put("thinking", state != null && state.thinking() != null ? state.thinking() : "");
        return out;
    }

    ObjectNode updateSessionState(JsonNode params) {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        if (params.has("planMode") && params.get("planMode").isBoolean()) {
            sessionStateStore.updatePlanMode(sid, workDir, params.get("planMode").asBoolean());
        }
        if (params.has("thinking") && params.get("thinking").isTextual()) {
            sessionStateStore.updateThinking(sid, workDir, params.get("thinking").asText(""));
        }
        if (params.has("role") && params.get("role").isTextual()) {
            sessionStateStore.updateRole(sid, workDir, params.get("role").asText(""));
        }
        if (params.has("model") && params.get("model").isTextual()) {
            sessionStateStore.updateModel(sid, workDir, params.get("model").asText(""));
        }
        return getSessionState(sid);
    }

    // ── Reminders ─────────────────────────────────────────────────────────────

    ObjectNode listReminders(JsonNode params) throws IOException {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        ReminderManager rm = new ReminderManager(MAPPER, sid, workDir);
        ObjectNode out = ok().put("sessionId", sid);
        ArrayNode sessionArr = out.putArray("sessionReminders");
        for (String item : rm.list(ReminderManager.Scope.SESSION)) {
            sessionArr.add(item);
        }
        ArrayNode projectArr = out.putArray("projectReminders");
        for (String item : rm.list(ReminderManager.Scope.PROJECT)) {
            projectArr.add(item);
        }
        return out;
    }

    ObjectNode addReminder(JsonNode params) throws IOException {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        String text = params.path("text").asText("").trim();
        if (text.isEmpty()) {
            return errorNode("Reminder text is required.");
        }
        ReminderManager.Scope scope = parseScope(params.path("scope").asText("session"));
        ReminderManager rm = new ReminderManager(MAPPER, sid, workDir);
        ReminderManager.AddResult added = rm.add(scope, text);
        ObjectNode out = listReminders(params);
        out.put("ok", added.added());
        out.put("message", added.message());
        return out;
    }

    ObjectNode removeReminder(JsonNode params) throws IOException {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        ReminderManager.Scope scope = parseScope(params.path("scope").asText("session"));
        int index = params.path("index").asInt(-1);
        ReminderManager rm = new ReminderManager(MAPPER, sid, workDir);
        if (index <= 0) {
            return errorNode("1-based reminder index is required.");
        }
        String removed = rm.remove(scope, index);
        ObjectNode out = listReminders(params);
        out.put("removed", removed != null);
        if (removed != null) {
            out.put("removedText", removed);
        }
        return out;
    }

    ObjectNode clearReminders(JsonNode params) throws IOException {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        ReminderManager.Scope scope = parseScope(params.path("scope").asText("session"));
        ReminderManager rm = new ReminderManager(MAPPER, sid, workDir);
        int cleared = rm.clear(scope);
        ObjectNode out = listReminders(params);
        out.put("cleared", cleared);
        return out;
    }

    // ── Scheduled Loops ───────────────────────────────────────────────────────

    ObjectNode listLoops(JsonNode params) {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        ScheduledLoopManager mgr = loopManager(sid);
        ObjectNode out = ok().put("sessionId", sid);
        ArrayNode arr = out.putArray("loops");
        for (ScheduledLoopManager.ScheduledLoop loop : mgr.list()) {
            ObjectNode n = arr.addObject();
            n.put("id", loop.getId());
            n.put("schedule", loop.getSchedule());
            n.put("prompt", loop.getPrompt());
            n.put("status", loop.getStatus() != null ? loop.getStatus().name() : "ACTIVE");
            n.put("isCron", loop.isCron());
            n.put("fireCount", loop.getFireCount());
            if (loop.getCreatedAt() != null) n.put("createdAt", loop.getCreatedAt().toString());
            if (loop.getLastFiredAt() != null) n.put("lastFiredAt", loop.getLastFiredAt().toString());
        }
        return out;
    }

    ObjectNode addLoop(JsonNode params) {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        String schedule = params.path("schedule").asText("").trim();
        String prompt = params.path("prompt").asText("").trim();
        if (schedule.isEmpty() || prompt.isEmpty()) {
            return errorNode("Both schedule (e.g. '5m' or '*/5 * * * *') and prompt are required.");
        }
        ScheduledLoopManager mgr = loopManager(sid);
        ScheduledLoopManager.ScheduledLoop created = mgr.create(schedule, prompt);
        ObjectNode out = listLoops(params);
        out.put("createdId", created.getId());
        return out;
    }

    ObjectNode mutateLoop(String action, JsonNode params) {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        String loopId = params.path("id").asText("").trim();
        if (loopId.isEmpty()) {
            return errorNode("Loop id is required.");
        }
        ScheduledLoopManager mgr = loopManager(sid);
        boolean changed = switch (action) {
            case "remove" -> mgr.remove(loopId);
            case "pause" -> mgr.pause(loopId);
            case "resume" -> mgr.resume(loopId);
            default -> false;
        };
        ObjectNode out = listLoops(params);
        out.put("changed", changed);
        return out;
    }

    // ── Message Queue ─────────────────────────────────────────────────────────

    ObjectNode listQueue(JsonNode params) {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        MessageQueue q = queueFor(sid);
        ObjectNode out = ok().put("sessionId", sid);
        ArrayNode arr = out.putArray("items");
        for (MessageQueue.QueuedMessage msg : q.getAll()) {
            ObjectNode n = arr.addObject();
            n.put("id", msg.getId());
            n.put("content", msg.getContent());
            n.put("status", msg.getStatus() != null ? msg.getStatus().name() : "PENDING");
            if (msg.getCreatedAt() != null) n.put("createdAt", msg.getCreatedAt().toString());
        }
        return out;
    }

    ObjectNode addQueueItem(JsonNode params) {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        String content = params.path("content").asText("").trim();
        if (content.isEmpty()) {
            return errorNode("Queued message content is required.");
        }
        MessageQueue q = queueFor(sid);
        MessageQueue.QueuedMessage added = q.enqueue(content);
        ObjectNode out = listQueue(params);
        out.put("addedId", added.getId());
        return out;
    }

    ObjectNode removeQueueItem(JsonNode params) {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        String itemId = params.path("id").asText("").trim();
        if (itemId.isEmpty()) {
            return errorNode("Queue item id is required.");
        }
        MessageQueue q = queueFor(sid);
        boolean removed = q.remove(itemId);
        ObjectNode out = listQueue(params);
        out.put("removed", removed);
        return out;
    }

    ObjectNode clearQueue(JsonNode params) {
        String sid = normalizeSessionId(params.path("sessionId").asText("default"));
        MessageQueue q = queueFor(sid);
        q.clear();
        return listQueue(params);
    }

    void close() {
        for (ScheduledLoopManager mgr : sessionLoops.values()) {
            try {
                mgr.shutdown();
            } catch (Exception ignored) {
            }
        }
        sessionLoops.clear();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private ScheduledLoopManager loopManager(String sessionId) {
        return sessionLoops.computeIfAbsent(sessionId, sid -> {
            Path file = kompileHome.resolve("conversations").resolve(sid).resolve("scheduled-loops.json");
            return new ScheduledLoopManager(prompt -> {
                queueFor(sid).enqueue(prompt);
            }, file);
        });
    }

    private MessageQueue queueFor(String sessionId) {
        return sessionQueues.computeIfAbsent(sessionId, MessageQueue::new);
    }

    private static ReminderManager.Scope parseScope(String raw) {
        if ("project".equalsIgnoreCase(raw) || "global".equalsIgnoreCase(raw) || "project-global".equalsIgnoreCase(raw)) {
            return ReminderManager.Scope.PROJECT;
        }
        return ReminderManager.Scope.SESSION;
    }

    private static ObjectNode loadCommandEnforcerJson(Path path) throws IOException {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("enabled", true);
        ArrayNode arr = node.putArray("bannedPatterns");
        if (Files.isRegularFile(path)) {
            JsonNode parsed = MAPPER.readTree(path.toFile());
            if (parsed != null && parsed.isObject()) {
                node.put("enabled", parsed.path("enabled").asBoolean(true));
                JsonNode existing = parsed.path("bannedPatterns");
                if (existing.isArray()) {
                    for (JsonNode item : existing) {
                        if (item.isTextual() && !item.asText().isBlank()) {
                            arr.add(item.asText());
                        }
                    }
                }
            }
        }
        return node;
    }

    private static void writeJsonAtomic(Path path, ObjectNode node) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), node);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static ObjectNode fromResolution(WebCommandResolver.Resolution res) {
        boolean succeeded = res != null && res.status() != WebCommandResolver.Status.INVALID;
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", succeeded);
        if (res != null) {
            out.put("status", res.status().name());
            out.put("command", res.command() != null ? res.command() : "");
            out.put("text", res.text() != null ? res.text() : "");
            if (res.data() != null) {
                out.set("data", res.data());
            }
            if (!succeeded) {
                out.put("error", res.text() != null ? res.text() : "Command rejected");
            }
        }
        return out;
    }

    private static String normalizeSessionId(String raw) {
        return (raw == null || raw.isBlank()) ? "default" : raw.trim();
    }

    private static ObjectNode ok() {
        return MAPPER.createObjectNode().put("ok", true);
    }

    private static ObjectNode errorNode(String msg) {
        return MAPPER.createObjectNode().put("ok", false).put("error", msg == null ? "Unknown error" : msg);
    }
}
