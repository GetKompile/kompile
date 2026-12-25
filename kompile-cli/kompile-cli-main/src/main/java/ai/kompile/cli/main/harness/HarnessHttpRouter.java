/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.harness;

import ai.kompile.cli.main.harness.HarnessModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Pure-JDK HTTP + SSE router implementing Kompile's versioned Harness SDK API ({@code /v1/**}).
 *
 * <p>Mounted directly on {@link ai.kompile.cli.main.mcp.McpHttpServer} (and standalone via
 * {@link HarnessHttpServer}) with zero Spring Boot dependencies and full native-image support.</p>
 */
public final class HarnessHttpRouter implements HttpHandler {

    public static final String API_PREFIX = "/v1";
    private static final Set<String> TERMINAL_EVENTS = Set.of("result", "error", "cancelled");
    private static final long SSE_KEEPALIVE_MS = 15_000L;

    @FunctionalInterface
    public interface AuthCheck {
        boolean allow(HttpExchange exchange) throws IOException;
    }

    private final HarnessRuntimeService runtime;
    private final ObjectMapper mapper;
    private final AuthCheck authCheck;
    private final Runnable activityTouch;

    public HarnessHttpRouter(
            HarnessRuntimeService runtime,
            AuthCheck authCheck,
            Runnable activityTouch) {
        this.runtime = runtime;
        this.mapper = runtime.mapper();
        this.authCheck = authCheck;
        this.activityTouch = activityTouch;
    }

    @Override
    public void handle(HttpExchange exchange) {
        try {
            if (authCheck != null && !authCheck.allow(exchange)) {
                return;
            }
            if (activityTouch != null) {
                activityTouch.run();
            }
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            String rawPath = exchange.getRequestURI().getPath();
            String subPath = rawPath.startsWith(API_PREFIX) ? rawPath.substring(API_PREFIX.length()) : rawPath;
            if (subPath.endsWith("/") && subPath.length() > 1) {
                subPath = subPath.substring(0, subPath.length() - 1);
            }
            String[] parts = splitPath(subPath);

            // Health
            if (parts.length == 1 && "health".equals(parts[0]) && "GET".equals(method)) {
                ObjectNode body = mapper.createObjectNode();
                body.put("status", "ok");
                body.put("apiVersion", "v1");
                body.put("workDir", runtime.workDir().toString());
                body.put("agentCount", runtime.listAgents().size());
                body.put("toolCount", runtime.listTools().size());
                body.put("workflowCount", runtime.workflows().listWorkflows().size());
                ArrayNode caps = body.putArray("capabilities");
                caps.add("agents").add("streaming").add("host-tools").add("host-hooks")
                        .add("structured-output").add("tools").add("memory").add("graph")
                        .add("rag").add("guardrails").add("evals")
                        .add("workflows-declarative").add("workflows-hybrid");
                sendJson(exchange, 200, body);
                return;
            }

            if (parts.length == 0) {
                sendError(exchange, 404, "Not found");
                return;
            }

            switch (parts[0]) {
                case "agents" -> handleAgents(exchange, method, parts);
                case "runs" -> handleRuns(exchange, method, parts);
                case "tools" -> handleTools(exchange, method, parts);
                case "workflows" -> handleWorkflows(exchange, method, parts);
                case "memory" -> handleMemory(exchange, method, parts);
                case "graph" -> handleGraph(exchange, method, parts);
                case "rag" -> handleRag(exchange, method, parts);
                case "sessions" -> handleSessions(exchange, method, parts);
                case "guardrails" -> handleGuardrails(exchange, method, parts);
                case "evals" -> handleEvals(exchange, method, parts);
                default -> sendError(exchange, 404, "Unknown endpoint: " + rawPath);
            }
        } catch (IllegalArgumentException e) {
            safeSendError(exchange, 400, e.getMessage());
        } catch (IllegalStateException e) {
            safeSendError(exchange, 409, e.getMessage());
        } catch (Exception e) {
            safeSendError(exchange, 500, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        } finally {
            exchange.close();
        }
    }

    // ── /v1/agents ──────────────────────────────────────────────────────────

    private void handleAgents(HttpExchange exchange, String method, String[] parts) throws IOException {
        if (parts.length == 1) {
            if ("GET".equals(method)) {
                ObjectNode body = mapper.createObjectNode();
                body.set("agents", mapper.valueToTree(runtime.listAgents()));
                sendJson(exchange, 200, body);
                return;
            }
            if ("POST".equals(method)) {
                AgentSpec spec = readBody(exchange, AgentSpec.class);
                AgentSpec created = runtime.registerAgent(spec);
                sendJson(exchange, 201, created);
                return;
            }
            sendError(exchange, 405, "Method not allowed");
            return;
        }
        String agentId = decode(parts[1]);
        if (parts.length == 2) {
            if ("GET".equals(method)) {
                AgentSpec found = runtime.getAgent(agentId);
                if (found == null) {
                    sendError(exchange, 404, "Agent not found: " + agentId);
                    return;
                }
                sendJson(exchange, 200, found);
                return;
            }
            if ("DELETE".equals(method)) {
                boolean deleted = runtime.deleteAgent(agentId);
                if (!deleted) {
                    sendError(exchange, 404, "Agent not found or built-in: " + agentId);
                    return;
                }
                sendJson(exchange, 200, mapper.createObjectNode().put("deleted", true).put("id", agentId));
                return;
            }
            sendError(exchange, 405, "Method not allowed");
            return;
        }
        if (parts.length == 3 && "POST".equals(method)) {
            String action = parts[2];
            if ("generate".equals(action)) {
                AgentRunRequest req = readBody(exchange, AgentRunRequest.class);
                AgentRunResult result = runtime.generate(agentId, req);
                sendJson(exchange, "failed".equals(result.status()) ? 500 : 200, result);
                return;
            }
            if ("stream".equals(action)) {
                AgentRunRequest req = readBody(exchange, AgentRunRequest.class);
                streamAgentRun(exchange, agentId, req);
                return;
            }
        }
        sendError(exchange, 404, "Not found");
    }

    private void streamAgentRun(HttpExchange exchange, String agentId, AgentRunRequest req) throws IOException {
        record SseFrame(String event, String json, boolean terminal) {}
        BlockingQueue<SseFrame> queue = new LinkedBlockingQueue<>();

        HarnessRuntimeService.ActiveRun run = runtime.startRun(agentId, req, (eventType, node) -> {
            try {
                boolean terminal = TERMINAL_EVENTS.contains(eventType);
                queue.offer(new SseFrame(eventType, mapper.writeValueAsString(node), terminal));
            } catch (Exception ignored) {
            }
        });

        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.getResponseHeaders().set("X-Kompile-Run-Id", run.runId());
        exchange.sendResponseHeaders(200, 0);

        OutputStream out = exchange.getResponseBody();
        try {
            while (true) {
                SseFrame frame = queue.poll(SSE_KEEPALIVE_MS, TimeUnit.MILLISECONDS);
                if (frame == null) {
                    if (run.completion().isDone() && queue.isEmpty()) {
                        break;
                    }
                    out.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    continue;
                }
                String payload = "event: " + frame.event() + "\ndata: " + frame.json() + "\n\n";
                out.write(payload.getBytes(StandardCharsets.UTF_8));
                out.flush();
                if (frame.terminal()) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            run.cancel();
        } catch (IOException e) {
            run.cancel();
        }
    }

    // ── /v1/runs ────────────────────────────────────────────────────────────

    private void handleRuns(HttpExchange exchange, String method, String[] parts) throws IOException {
        if (parts.length < 2) {
            sendError(exchange, 404, "Not found");
            return;
        }
        String runId = decode(parts[1]);
        if (parts.length == 2 && "GET".equals(method)) {
            AgentRunResult snap = runtime.getRun(runId);
            if (snap == null) {
                sendError(exchange, 404, "Run not found: " + runId);
                return;
            }
            sendJson(exchange, 200, snap);
            return;
        }
        if (parts.length == 3 && "POST".equals(method)) {
            switch (parts[2]) {
                case "cancel" -> {
                    boolean ok = runtime.cancelRun(runId);
                    if (!ok) {
                        sendError(exchange, 404, "Run not found: " + runId);
                        return;
                    }
                    sendJson(exchange, 200, mapper.createObjectNode().put("cancelled", true).put("runId", runId));
                    return;
                }
                case "tool-results" -> {
                    ToolResultSubmission sub = readBody(exchange, ToolResultSubmission.class);
                    boolean accepted = runtime.submitToolResult(runId, sub);
                    if (!accepted) {
                        sendError(exchange, 404, "No pending host tool call for run=" + runId
                                + ", callId=" + (sub == null ? null : sub.callId()));
                        return;
                    }
                    sendJson(exchange, 202, mapper.createObjectNode()
                            .put("accepted", true).put("runId", runId).put("callId", sub.callId()));
                    return;
                }
                case "hook-results" -> {
                    HookResultSubmission sub = readBody(exchange, HookResultSubmission.class);
                    boolean accepted = runtime.submitHookResult(runId, sub);
                    if (!accepted) {
                        sendError(exchange, 404, "No pending host hook call for run=" + runId
                                + ", hookCallId=" + (sub == null ? null : sub.hookCallId()));
                        return;
                    }
                    sendJson(exchange, 202, mapper.createObjectNode()
                            .put("accepted", true).put("runId", runId).put("hookCallId", sub.hookCallId()));
                    return;
                }
            }
        }
        sendError(exchange, 404, "Not found");
    }

    // ── /v1/tools ───────────────────────────────────────────────────────────

    private void handleTools(HttpExchange exchange, String method, String[] parts) throws IOException {
        if (parts.length == 1 && "GET".equals(method)) {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode arr = body.putArray("tools");
            runtime.listTools().forEach(arr::add);
            sendJson(exchange, 200, body);
            return;
        }
        if (parts.length == 3 && "call".equals(parts[2]) && "POST".equals(method)) {
            String toolName = decode(parts[1]);
            JsonNode req = readJson(exchange);
            JsonNode args = req.has("args") ? req.get("args") : req;
            String sessionId = req.has("sessionId") ? req.path("sessionId").asText(null) : null;
            JsonNode res = runtime.callTool(toolName, args, sessionId);
            sendJson(exchange, 200, res);
            return;
        }
        sendError(exchange, 404, "Not found");
    }

    // ── /v1/workflows (Declarative + Hybrid) ────────────────────────────────

    private void handleWorkflows(HttpExchange exchange, String method, String[] parts) throws IOException {
        HarnessWorkflowEngine wf = runtime.workflows();
        if (parts.length == 1) {
            if ("GET".equals(method)) {
                ObjectNode body = mapper.createObjectNode();
                body.set("workflows", mapper.valueToTree(wf.listWorkflows()));
                sendJson(exchange, 200, body);
                return;
            }
            if ("POST".equals(method)) {
                WorkflowSpec spec = readBody(exchange, WorkflowSpec.class);
                WorkflowSpec saved = wf.registerWorkflow(spec);
                sendJson(exchange, 201, saved);
                return;
            }
            sendError(exchange, 405, "Method not allowed");
            return;
        }

        // /v1/workflows/runs...
        if ("runs".equals(parts[1])) {
            if (parts.length == 2 && "GET".equals(method)) {
                String wfFilter = queryParam(exchange, "workflowId");
                ObjectNode body = mapper.createObjectNode();
                body.set("runs", mapper.valueToTree(wf.listRuns(wfFilter)));
                sendJson(exchange, 200, body);
                return;
            }
            if (parts.length == 3 && "hybrid".equals(parts[2]) && "POST".equals(method)) {
                JsonNode req = readJson(exchange);
                String workflowId = req.path("workflowId").asText("");
                WorkflowRunSnapshot snap = wf.startHybridRun(workflowId, req.get("input"));
                sendJson(exchange, 201, snap);
                return;
            }
            if (parts.length == 3 && "GET".equals(method)) {
                WorkflowRunSnapshot snap = wf.getRun(decode(parts[2]));
                if (snap == null) {
                    sendError(exchange, 404, "Workflow run not found: " + decode(parts[2]));
                    return;
                }
                sendJson(exchange, 200, snap);
                return;
            }
            if (parts.length == 4 && "POST".equals(method)) {
                String runId = decode(parts[2]);
                JsonNode req = readJson(exchange);
                switch (parts[3]) {
                    case "resume" -> {
                        JsonNode resumeData = req.has("resumeData") ? req.get("resumeData") : req;
                        sendJson(exchange, 200, wf.resumeRun(runId, resumeData));
                        return;
                    }
                    case "checkpoint" -> {
                        String stepId = req.path("stepId").asText("");
                        String status = req.path("status").asText("completed");
                        String err = req.has("error") && !req.get("error").isNull() ? req.get("error").asText() : null;
                        sendJson(exchange, 200, wf.checkpointHybridStep(runId, stepId, status, req.get("output"), err));
                        return;
                    }
                    case "suspend" -> {
                        String stepId = req.path("stepId").asText("");
                        JsonNode payload = req.has("payload") ? req.get("payload") : req.get("suspendPayload");
                        sendJson(exchange, 200, wf.suspendHybridRun(runId, stepId, payload));
                        return;
                    }
                    case "complete" -> {
                        String err = req.has("error") && !req.get("error").isNull() ? req.get("error").asText() : null;
                        sendJson(exchange, 200, wf.completeHybridRun(runId, req.get("output"), err));
                        return;
                    }
                    case "cancel" -> {
                        sendJson(exchange, 200, wf.cancelRun(runId));
                        return;
                    }
                }
            }
            sendError(exchange, 404, "Not found");
            return;
        }

        // /v1/workflows/{id} and /v1/workflows/{id}/runs
        String workflowId = decode(parts[1]);
        if (parts.length == 2) {
            if ("GET".equals(method)) {
                WorkflowSpec spec = wf.getWorkflow(workflowId);
                if (spec == null) {
                    sendError(exchange, 404, "Workflow not found: " + workflowId);
                    return;
                }
                sendJson(exchange, 200, spec);
                return;
            }
            if ("DELETE".equals(method)) {
                boolean deleted = wf.deleteWorkflow(workflowId);
                if (!deleted) {
                    sendError(exchange, 404, "Workflow not found: " + workflowId);
                    return;
                }
                sendJson(exchange, 200, mapper.createObjectNode().put("deleted", true).put("id", workflowId));
                return;
            }
        }
        if (parts.length == 3 && "runs".equals(parts[2]) && "POST".equals(method)) {
            JsonNode req = readJson(exchange);
            JsonNode input = req.has("input") ? req.get("input") : req;
            WorkflowRunSnapshot snap = wf.startDeclarativeRun(workflowId, input);
            sendJson(exchange, 201, snap);
            return;
        }
        sendError(exchange, 404, "Not found");
    }

    // ── /v1/memory, /v1/graph, /v1/rag ──────────────────────────────────────

    private void handleMemory(HttpExchange exchange, String method, String[] parts) throws IOException {
        if (parts.length == 1 && "GET".equals(method)) {
            sendJson(exchange, 200, runtime.memoryList(queryParam(exchange, "scope")));
            return;
        }
        if (parts.length == 2 && "POST".equals(method)) {
            JsonNode req = readJson(exchange);
            switch (parts[1]) {
                case "recall" -> {
                    Integer topK = req.has("topK") ? req.get("topK").asInt() : null;
                    Boolean incH = req.has("includeHarnesses") ? req.get("includeHarnesses").asBoolean() : null;
                    Boolean incP = req.has("includePeers") ? req.get("includePeers").asBoolean() : null;
                    sendJson(exchange, 200, runtime.memoryRecall(req.path("query").asText(""), topK, incH, incP));
                    return;
                }
                case "save" -> {
                    List<String> tags = new ArrayList<>();
                    if (req.has("tags") && req.get("tags").isArray()) {
                        req.get("tags").forEach(t -> tags.add(t.asText()));
                    }
                    sendJson(exchange, 200, runtime.memorySave(
                            req.path("name").asText(null),
                            req.path("content").asText(""),
                            req.path("memoryType").asText("project"),
                            req.path("scope").asText("project"),
                            tags));
                    return;
                }
                case "search" -> {
                    Integer topK = req.has("topK") ? req.get("topK").asInt() : null;
                    sendJson(exchange, 200, runtime.memorySearch(req.path("query").asText(""), topK));
                    return;
                }
            }
        }
        sendError(exchange, 404, "Not found");
    }

    private void handleGraph(HttpExchange exchange, String method, String[] parts) throws IOException {
        if (parts.length == 2 && "POST".equals(method)) {
            JsonNode req = readJson(exchange);
            String fs = req.has("factSheetId") ? req.get("factSheetId").asText(null) : null;
            switch (parts[1]) {
                case "verify" -> {
                    sendJson(exchange, 200, runtime.graphVerify(req.path("atom").asText(""), fs));
                    return;
                }
                case "query" -> {
                    sendJson(exchange, 200, runtime.graphQuery(req.get("conjuncts"), fs));
                    return;
                }
                case "explain" -> {
                    sendJson(exchange, 200, runtime.graphExplain(req.path("atom").asText(""), fs));
                    return;
                }
            }
        }
        sendError(exchange, 404, "Not found");
    }

    private void handleRag(HttpExchange exchange, String method, String[] parts) throws IOException {
        if (parts.length == 2 && "search".equals(parts[1]) && "POST".equals(method)) {
            JsonNode req = readJson(exchange);
            Integer topK = req.has("topK") ? req.get("topK").asInt() : null;
            sendJson(exchange, 200, runtime.ragSearch(req.path("query").asText(""), topK));
            return;
        }
        sendError(exchange, 404, "Not found");
    }

    // ── /v1/sessions, /v1/guardrails, /v1/evals ─────────────────────────────

    private void handleSessions(HttpExchange exchange, String method, String[] parts) throws IOException {
        if (parts.length == 1 && "GET".equals(method)) {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode arr = body.putArray("sessions");
            runtime.listSessions().forEach(arr::add);
            sendJson(exchange, 200, body);
            return;
        }
        if (parts.length == 2) {
            String sid = decode(parts[1]);
            if ("GET".equals(method)) {
                sendJson(exchange, 200, runtime.getSession(sid));
                return;
            }
            if ("DELETE".equals(method)) {
                boolean deleted = runtime.deleteSession(sid);
                sendJson(exchange, 200, mapper.createObjectNode().put("deleted", deleted).put("sessionId", sid));
                return;
            }
        }
        sendError(exchange, 404, "Not found");
    }

    private void handleGuardrails(HttpExchange exchange, String method, String[] parts) throws IOException {
        if (parts.length == 1) {
            if ("GET".equals(method)) {
                sendJson(exchange, 200, runtime.getGuardrails());
                return;
            }
            if ("PUT".equals(method) || "POST".equals(method)) {
                GuardrailPolicy policy = readBody(exchange, GuardrailPolicy.class);
                sendJson(exchange, 200, runtime.setGuardrails(policy));
                return;
            }
        }
        sendError(exchange, 404, "Not found");
    }

    private void handleEvals(HttpExchange exchange, String method, String[] parts) throws IOException {
        if (parts.length == 2 && "score".equals(parts[1]) && "POST".equals(method)) {
            EvalScoreRequest req = readBody(exchange, EvalScoreRequest.class);
            sendJson(exchange, 200, runtime.scoreEval(req));
            return;
        }
        sendError(exchange, 404, "Not found");
    }

    // ── HTTP helpers ────────────────────────────────────────────────────────

    private JsonNode readJson(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if (raw.length == 0) {
            return mapper.createObjectNode();
        }
        JsonNode node = mapper.readTree(raw);
        return node == null ? mapper.createObjectNode() : node;
    }

    private <T> T readBody(HttpExchange exchange, Class<T> type) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if (raw.length == 0) {
            throw new IllegalArgumentException("Request body is required");
        }
        return mapper.readValue(raw, type);
    }

    private void sendJson(HttpExchange exchange, int code, Object payload) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void sendError(HttpExchange exchange, int code, String message) throws IOException {
        ObjectNode err = mapper.createObjectNode();
        err.put("error", message != null ? message : "Request failed");
        err.put("status", code);
        sendJson(exchange, code, err);
    }

    private void safeSendError(HttpExchange exchange, int code, String message) {
        try {
            sendError(exchange, code, message);
        } catch (IOException ignored) {
        }
    }

    private static String[] splitPath(String path) {
        if (path == null || path.isBlank() || "/".equals(path)) return new String[0];
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        if (trimmed.isEmpty()) return new String[0];
        return trimmed.split("/");
    }

    private static String decode(String segment) {
        return URLDecoder.decode(segment, StandardCharsets.UTF_8);
    }

    private static String queryParam(HttpExchange exchange, String key) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? decode(pair.substring(0, eq)) : decode(pair);
            if (key.equals(k)) {
                return eq >= 0 ? decode(pair.substring(eq + 1)) : "";
            }
        }
        return null;
    }
}
