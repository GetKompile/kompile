/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Mastra-style Java/Kotlin SDK for scripting the Kompile Harness.
 *
 * <p>Works identically over remote HTTP+SSE ({@link #connect(String, String)}) or zero-network
 * in-process JVM execution ({@link #inProcess(ai.kompile.cli.main.harness.HarnessRuntimeService)}).</p>
 */
public final class KompileHarness implements AutoCloseable {

    @FunctionalInterface
    public interface HostToolHandler {
        JsonNode execute(JsonNode args) throws Exception;
    }

    public record HostTool(String name, String description, JsonNode inputSchema, HostToolHandler handler) {
    }

    public record HookDecision(String action, String reason, JsonNode rewrittenArgs, String rewrittenOutput) {
        public static HookDecision allow() { return new HookDecision("allow", null, null, null); }
        public static HookDecision deny(String reason) { return new HookDecision("deny", reason, null, null); }
        public static HookDecision rewriteArgs(JsonNode args) { return new HookDecision("rewrite", null, args, null); }
        public static HookDecision rewriteOutput(String out) { return new HookDecision("rewrite", null, null, out); }
    }

    @FunctionalInterface
    public interface HookHandler {
        HookDecision handle(JsonNode event) throws Exception;
    }

    private final HarnessTransport transport;

    private KompileHarness(HarnessTransport transport) {
        this.transport = transport;
    }

    /** Connect to a running {@code kompile serve --port} server over HTTP+SSE. */
    public static KompileHarness connect(String baseUrl) {
        return connect(baseUrl, null);
    }

    /** Connect with a Bearer token to a running {@code kompile serve --port --token-env} server. */
    public static KompileHarness connect(String baseUrl, String bearerToken) {
        return new KompileHarness(new HarnessTransport.HttpTransport(baseUrl, bearerToken, new ObjectMapper()));
    }

    /** Run directly in-process against a {@code HarnessRuntimeService} with zero network overhead. */
    public static KompileHarness inProcess(ai.kompile.cli.main.harness.HarnessRuntimeService runtime) {
        return new KompileHarness(new HarnessTransport.InProcessTransport(runtime));
    }

    public ObjectMapper mapper() { return transport.mapper(); }

    public JsonNode health() {
        return transport.request("GET", "/v1/health", null);
    }

    // ── Agents ──────────────────────────────────────────────────────────────

    public AgentBuilder agent(String id) {
        return new AgentBuilder(id);
    }

    public final class AgentBuilder {
        private final String id;
        private String instructions = "";
        private String provider;
        private String model;
        private String thinking;
        private final List<String> builtinTools = new ArrayList<>();
        private final List<String> deniedTools = new ArrayList<>();
        private final Map<String, HostTool> hostTools = new LinkedHashMap<>();
        private HookHandler preToolHook;
        private HookHandler postToolHook;
        private JsonNode guardrails;
        private JsonNode memory;

        AgentBuilder(String id) { this.id = id; }

        public AgentBuilder instructions(String instructions) { this.instructions = instructions; return this; }
        public AgentBuilder provider(String provider) { this.provider = provider; return this; }
        public AgentBuilder model(String model) { this.model = model; return this; }
        public AgentBuilder thinking(String thinking) { this.thinking = thinking; return this; }
        public AgentBuilder tools(String... names) { this.builtinTools.addAll(List.of(names)); return this; }
        public AgentBuilder denyTools(String... names) { this.deniedTools.addAll(List.of(names)); return this; }
        public AgentBuilder hostTool(HostTool tool) { this.hostTools.put(tool.name(), tool); return this; }
        public AgentBuilder preToolHook(HookHandler hook) { this.preToolHook = hook; return this; }
        public AgentBuilder postToolHook(HookHandler hook) { this.postToolHook = hook; return this; }
        public AgentBuilder guardrails(JsonNode policy) { this.guardrails = policy; return this; }
        public AgentBuilder memory(JsonNode memOpts) { this.memory = memOpts; return this; }

        public AgentHandle register() {
            ObjectMapper om = transport.mapper();
            ObjectNode spec = om.createObjectNode();
            spec.put("id", id);
            spec.put("name", id);
            spec.put("instructions", instructions);
            if (provider != null) spec.put("provider", provider);
            if (model != null) spec.put("model", model);
            if (thinking != null) spec.put("thinking", thinking);
            ArrayNode toolsArr = spec.putArray("tools");
            if (builtinTools.isEmpty()) toolsArr.add("*");
            else builtinTools.forEach(toolsArr::add);
            if (!deniedTools.isEmpty()) {
                ArrayNode denyArr = spec.putArray("deniedTools");
                deniedTools.forEach(denyArr::add);
            }
            if (!hostTools.isEmpty()) {
                ArrayNode htArr = spec.putArray("hostTools");
                for (HostTool ht : hostTools.values()) {
                    ObjectNode n = htArr.addObject();
                    n.put("name", ht.name());
                    n.put("description", ht.description() == null ? "" : ht.description());
                    if (ht.inputSchema() != null) n.set("inputSchema", ht.inputSchema());
                }
            }
            if (preToolHook != null || postToolHook != null) {
                ObjectNode hooks = spec.putObject("hostHooks");
                hooks.put("preToolUse", preToolHook != null);
                hooks.put("postToolUse", postToolHook != null);
            }
            if (guardrails != null) spec.set("guardrails", guardrails);
            if (memory != null) spec.set("memory", memory);

            transport.request("POST", "/v1/agents", spec);
            return new AgentHandle(id, new LinkedHashMap<>(hostTools), preToolHook, postToolHook);
        }
    }

    public final class AgentHandle {
        private final String id;
        private final Map<String, HostTool> hostTools;
        private final HookHandler preToolHook;
        private final HookHandler postToolHook;

        AgentHandle(String id, Map<String, HostTool> hostTools, HookHandler preToolHook, HookHandler postToolHook) {
            this.id = id;
            this.hostTools = hostTools;
            this.preToolHook = preToolHook;
            this.postToolHook = postToolHook;
        }

        public String id() { return id; }

        public JsonNode generate(String prompt) {
            return generate(prompt, null, null);
        }

        public JsonNode generate(String prompt, JsonNode outputSchema, String sessionId) {
            if (!hostTools.isEmpty() || preToolHook != null || postToolHook != null) {
                return stream(prompt, outputSchema, sessionId, null);
            }
            ObjectNode req = buildRunRequest(prompt, outputSchema, sessionId);
            return transport.request("POST", "/v1/agents/" + id + "/generate", req);
        }

        public JsonNode stream(String prompt, JsonNode outputSchema, String sessionId,
                               BiConsumer<String, JsonNode> eventConsumer) {
            ObjectMapper om = transport.mapper();
            ObjectNode req = buildRunRequest(prompt, outputSchema, sessionId);
            AtomicReference<JsonNode> terminal = new AtomicReference<>();

            transport.streamPost("/v1/agents/" + id + "/stream", req, (eventType, data) -> {
                if ("host_tool_call".equals(eventType)) {
                    String runId = data.path("runId").asText();
                    String callId = data.path("callId").asText();
                    String toolName = data.path("tool").asText();
                    HostTool ht = hostTools.get(toolName);
                    ObjectNode reply = om.createObjectNode();
                    reply.put("callId", callId);
                    if (ht == null) {
                        reply.put("isError", true).put("error", "No local handler registered for tool: " + toolName);
                    } else {
                        try {
                            JsonNode out = ht.handler().execute(data.path("args"));
                            if (out != null && out.isTextual()) reply.put("output", out.asText());
                            else reply.set("data", out == null ? om.createObjectNode() : out);
                        } catch (Exception e) {
                            reply.put("isError", true).put("error", e.getMessage() != null ? e.getMessage() : e.toString());
                        }
                    }
                    transport.request("POST", "/v1/runs/" + runId + "/tool-results", reply);
                } else if ("hook_call".equals(eventType)) {
                    String runId = data.path("runId").asText();
                    String hookCallId = data.path("hookCallId").asText();
                    String ev = data.path("event").asText();
                    HookHandler handler = "PostToolUse".equals(ev) ? postToolHook : preToolHook;
                    ObjectNode reply = om.createObjectNode();
                    reply.put("hookCallId", hookCallId);
                    if (handler == null) {
                        reply.put("action", "allow");
                    } else {
                        try {
                            HookDecision d = handler.handle(data);
                            reply.put("action", d != null && d.action() != null ? d.action() : "allow");
                            if (d != null && d.reason() != null) reply.put("reason", d.reason());
                            if (d != null && d.rewrittenArgs() != null) reply.set("rewrittenArgs", d.rewrittenArgs());
                            if (d != null && d.rewrittenOutput() != null) reply.put("rewrittenOutput", d.rewrittenOutput());
                        } catch (Exception e) {
                            reply.put("action", "deny").put("reason", e.getMessage());
                        }
                    }
                    transport.request("POST", "/v1/runs/" + runId + "/hook-results", reply);
                } else if ("result".equals(eventType) || "error".equals(eventType) || "cancelled".equals(eventType)) {
                    terminal.set(data);
                }
                if (eventConsumer != null) {
                    eventConsumer.accept(eventType, data);
                }
            });
            return terminal.get();
        }

        private ObjectNode buildRunRequest(String prompt, JsonNode outputSchema, String sessionId) {
            ObjectMapper om = transport.mapper();
            ObjectNode req = om.createObjectNode();
            req.put("prompt", prompt);
            if (sessionId != null) req.put("sessionId", sessionId);
            if (outputSchema != null) req.set("outputSchema", outputSchema);
            return req;
        }
    }

    // ── Workflows (Hybrid + Declarative) ────────────────────────────────────

    /** Create a Mastra-style hybrid workflow (native Java steps + durable harness checkpoints). */
    public HybridWorkflow workflow(String id) {
        return new HybridWorkflow(transport, id);
    }

    /** Register a declarative server-side workflow specification. */
    public JsonNode registerWorkflow(JsonNode workflowSpec) {
        return transport.request("POST", "/v1/workflows", workflowSpec);
    }

    /** Start a declarative server-side workflow run. */
    public JsonNode runWorkflow(String workflowId, JsonNode input) {
        ObjectNode body = transport.mapper().createObjectNode();
        body.set("input", input == null ? transport.mapper().createObjectNode() : input);
        return transport.request("POST", "/v1/workflows/" + workflowId + "/runs", body);
    }

    /** Resume a suspended declarative workflow run. */
    public JsonNode resumeWorkflow(String runId, JsonNode resumeData) {
        ObjectNode body = transport.mapper().createObjectNode();
        body.set("resumeData", resumeData == null ? transport.mapper().createObjectNode() : resumeData);
        return transport.request("POST", "/v1/workflows/runs/" + runId + "/resume", body);
    }

    // ── Tools, Memory, Graph, Guardrails, Evals ─────────────────────────────

    public JsonNode listTools() {
        return transport.request("GET", "/v1/tools", null);
    }

    public JsonNode callTool(String toolName, JsonNode args) {
        ObjectNode body = transport.mapper().createObjectNode();
        body.set("args", args == null ? transport.mapper().createObjectNode() : args);
        return transport.request("POST", "/v1/tools/" + toolName + "/call", body);
    }

    public JsonNode memoryRecall(String query, Integer topK) {
        ObjectNode body = transport.mapper().createObjectNode().put("query", query);
        if (topK != null) body.put("topK", topK);
        return transport.request("POST", "/v1/memory/recall", body);
    }

    public JsonNode memorySave(String name, String content, String memoryType) {
        ObjectNode body = transport.mapper().createObjectNode()
                .put("name", name).put("content", content)
                .put("memoryType", memoryType == null ? "project" : memoryType);
        return transport.request("POST", "/v1/memory/save", body);
    }

    public JsonNode graphVerify(String atom) {
        return transport.request("POST", "/v1/graph/verify",
                transport.mapper().createObjectNode().put("atom", atom));
    }

    public JsonNode graphQuery(JsonNode conjuncts) {
        ObjectNode body = transport.mapper().createObjectNode();
        body.set("conjuncts", conjuncts);
        return transport.request("POST", "/v1/graph/query", body);
    }

    public JsonNode graphExplain(String atom) {
        return transport.request("POST", "/v1/graph/explain",
                transport.mapper().createObjectNode().put("atom", atom));
    }

    public JsonNode ragSearch(String query, Integer topK) {
        ObjectNode body = transport.mapper().createObjectNode().put("query", query);
        if (topK != null) body.put("topK", topK);
        return transport.request("POST", "/v1/rag/search", body);
    }

    public JsonNode getGuardrails() {
        return transport.request("GET", "/v1/guardrails", null);
    }

    public JsonNode setGuardrails(JsonNode policy) {
        return transport.request("PUT", "/v1/guardrails", policy);
    }

    public JsonNode scoreEval(JsonNode evalRequest) {
        return transport.request("POST", "/v1/evals/score", evalRequest);
    }

    @Override
    public void close() {
        transport.close();
    }
}
