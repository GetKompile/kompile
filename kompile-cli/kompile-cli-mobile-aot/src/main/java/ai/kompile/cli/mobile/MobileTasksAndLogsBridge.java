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
import ai.kompile.cli.main.chat.exec.WebCommandResolver;
import ai.kompile.cli.main.chat.exec.WebDurableSubagents;
import ai.kompile.cli.main.chat.exec.WebTaskReports;
import ai.kompile.cli.main.chat.tools.ProcessLogBrowser;
import ai.kompile.cli.main.chat.tools.TodoWriteTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.List;

/**
 * Pure-Java mobile bridge for Web Harness Tasks (Todos, Progress Reports, Activity Timeline),
 * Durable Subagents (list, show, token breakdown, resume), and Mobile/Harness Logs.
 */
final class MobileTasksAndLogsBridge {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final Path kompileHome;
    private final Path workDir;
    private final CoordinationStateManager coordination;

    MobileTasksAndLogsBridge(Path kompileHome, Path workDir, CoordinationStateManager coordination) {
        this.kompileHome = kompileHome;
        this.workDir = workDir;
        this.coordination = coordination;
    }

    // ── Todos ─────────────────────────────────────────────────────────────────

    ObjectNode handleTodos(JsonNode params, ToolContext context) {
        String sessionId = normalizeSessionId(params.path("sessionId").asText("default"));
        String filter = params.path("filter").asText("").trim();
        String arguments = params.path("arguments").asText("").trim();
        String cmdName = filter.isEmpty() ? "todos" : "todos-" + filter;
        WebCommandResolver.Resolution res = WebTaskReports.todos(cmdName, arguments, sessionId, workDir, context);
        ObjectNode out = MobileSettingsBridge.fromResolution(res);
        List<TodoWriteTool.TodoItem> items = TodoWriteTool.getTodos(sessionId, workDir);
        ArrayNode arr = out.putArray("items");
        for (TodoWriteTool.TodoItem item : items) {
            ObjectNode n = arr.addObject();
            n.put("id", item.id != null ? item.id : "");
            n.put("subject", item.subject != null ? item.subject : "");
            n.put("status", item.status != null ? item.status : "pending");
            n.put("priority", item.priority != null ? item.priority : "medium");
        }
        return out;
    }

    // ── Progress Reports & Timeline ───────────────────────────────────────────

    ObjectNode handleProgressReports(JsonNode params) {
        String sessionId = normalizeSessionId(params.path("sessionId").asText("default"));
        boolean subagentsOnly = params.path("subagentsOnly").asBoolean(false);
        String args = params.path("arguments").asText("");
        WebCommandResolver.Resolution res = WebTaskReports.progressReports(args, sessionId, subagentsOnly);
        return MobileSettingsBridge.fromResolution(res);
    }

    ObjectNode handleTimeline(JsonNode params, ToolContext context) {
        String sessionId = normalizeSessionId(params.path("sessionId").asText("default"));
        String args = params.path("arguments").asText("");
        WebCommandResolver.Resolution res = WebTaskReports.timeline("/timeline", args, sessionId, workDir, context);
        return MobileSettingsBridge.fromResolution(res);
    }

    // ── Durable Subagents ─────────────────────────────────────────────────────

    ObjectNode handleSubagents(JsonNode params, ToolContext context) {
        String args = params.path("arguments").asText("").trim();
        if (args.isEmpty()) {
            String action = params.path("action").asText("saved").trim();
            String id = params.path("sessionId").asText("").trim();
            if ("show".equalsIgnoreCase(action) && !id.isEmpty()) {
                args = "show " + id;
            } else if ("resume".equalsIgnoreCase(action) && !id.isEmpty()) {
                ObjectNode payload = MAPPER.createObjectNode()
                        .put("session_id", id)
                        .put("prompt", params.path("prompt").asText("Continue."));
                args = "resume " + payload.toString();
            } else {
                args = "saved";
            }
        }
        WebCommandResolver.Resolution res = new WebDurableSubagents().resolve(args, workDir, context);
        return MobileSettingsBridge.fromResolution(res);
    }

    ObjectNode handleSubagentBreakdown(JsonNode params) {
        String sessionId = normalizeSessionId(params.path("sessionId").asText("default"));
        String args = params.path("arguments").asText("");
        WebCommandResolver.Resolution reports = WebTaskReports.progressReports(args, sessionId, true);
        ObjectNode out = MobileSettingsBridge.fromResolution(reports);
        out.put("command", "/subagent-breakdown");
        return out;
    }

    // ── Logs ──────────────────────────────────────────────────────────────────

    ObjectNode listLogs(JsonNode params) {
        String scope = params.path("scope").asText(ProcessLogBrowser.SCOPE_ALL);
        String query = params.path("query").asText("");
        int offset = Math.max(0, params.path("offset").asInt(0));
        int limit = Math.max(1, Math.min(params.path("limit").asInt(50), 200));
        ObjectNode listed = ProcessLogBrowser.listLogs(workDir, kompileHome, scope, query, offset, limit, coordination);
        listed.put("ok", true);
        return listed;
    }

    ObjectNode readLog(JsonNode params) {
        String logId = params.path("logId").asText("").trim();
        if (logId.isEmpty()) {
            return MAPPER.createObjectNode().put("ok", false).put("error", "logId is required.");
        }
        String mode = params.path("mode").asText(ProcessLogBrowser.MODE_TAIL);
        long offset = params.path("offset").asLong(0L);
        int limit = params.path("limit").asInt(200);
        int tail = params.path("tail").asInt(150);
        String query = params.hasNonNull("query") ? params.get("query").asText() : null;
        String pattern = params.hasNonNull("pattern") ? params.get("pattern").asText() : null;
        Boolean caseInsensitive = params.hasNonNull("caseInsensitive") ? params.get("caseInsensitive").asBoolean() : null;
        int context = params.path("context").asInt(0);
        int maxMatches = params.path("maxMatches").asInt(100);
        try {
            ObjectNode read = ProcessLogBrowser.readLog(
                    workDir, kompileHome, logId, mode, offset, limit, tail,
                    query, pattern, caseInsensitive, context, maxMatches, coordination, null);
            read.put("ok", true);
            return read;
        } catch (Exception e) {
            return MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage());
        }
    }

    private static String normalizeSessionId(String raw) {
        return (raw == null || raw.isBlank()) ? "default" : raw.trim();
    }
}
