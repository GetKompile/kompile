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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.harness.HarnessModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class HarnessRuntimeHttpTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    private static ToolRegistry minimalToolRegistry() {
        ToolRegistry reg = new ToolRegistry(OM);
        reg.register(new CliTool() {
            @Override public String id() { return "echo_tool"; }
            @Override public String description() { return "Echoes input text"; }
            @Override public JsonNode parameterSchema() {
                ObjectNode s = OM.createObjectNode();
                s.put("type", "object");
                s.putObject("properties").putObject("text").put("type", "string");
                return s;
            }
            @Override public String permissionKey() { return "echo_tool"; }
            @Override public ToolResult execute(JsonNode params, ToolContext ctx) {
                return ToolResult.success("echo", "ECHO:" + params.path("text").asText(""));
            }
        });
        return reg;
    }

    @Test
    void testBearerAuthAndHealth(@TempDir Path tmp) throws Exception {
        HarnessLlmBackend llm = (req, cb) -> HarnessLlmBackend.TurnResult.ok("hi", List.of());
        try (HarnessRuntimeService rt = new HarnessRuntimeService(
                tmp, OM, minimalToolRegistry(), new AgentRegistry(), new PermissionService(), llm, null, 10_000);
             HarnessHttpServer srv = new HarnessHttpServer("127.0.0.1", 0, "secret-token", rt, false)) {
            srv.start();
            HttpClient http = HttpClient.newHttpClient();

            HttpResponse<String> unauth = http.send(
                    HttpRequest.newBuilder(URI.create(srv.baseUrl() + "/v1/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauth.statusCode());

            HttpResponse<String> ok = http.send(
                    HttpRequest.newBuilder(URI.create(srv.baseUrl() + "/v1/health"))
                            .header("Authorization", "Bearer secret-token").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode());
            JsonNode body = OM.readTree(ok.body());
            assertEquals("ok", body.path("status").asText());
            assertEquals("v1", body.path("apiVersion").asText());
        }
    }

    @Test
    void testStructuredOutputAutoRepairAndNoFabricatedUsage(@TempDir Path tmp) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HarnessLlmBackend llm = (req, cb) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                return HarnessLlmBackend.TurnResult.ok("not valid json at all", List.of());
            }
            return HarnessLlmBackend.TurnResult.ok("```json\n{\"risk\":\"high\",\"score\":9}\n```", List.of());
        };

        try (HarnessRuntimeService rt = new HarnessRuntimeService(
                tmp, OM, minimalToolRegistry(), new AgentRegistry(), new PermissionService(), llm, null, 10_000)) {
            rt.registerAgent(new AgentSpec("auditor", "Auditor", "Audits code",
                    "You are an auditor.", null, null, null, List.of(), List.of(),
                    List.of(), null, null, null, false));

            ObjectNode schema = OM.createObjectNode();
            schema.put("type", "object");
            schema.putArray("required").add("risk").add("score");
            ObjectNode props = schema.putObject("properties");
            props.putObject("risk").put("type", "string").putArray("enum").add("low").add("high");
            props.putObject("score").put("type", "integer");

            AgentRunResult res = rt.generate("auditor", new AgentRunRequest(
                    "Audit auth", "s1", null, null, null, null, null, null,
                    null, null, null, schema, null, null, null, null));

            assertEquals("completed", res.status());
            assertNotNull(res.output());
            assertEquals("high", res.output().path("risk").asText());
            assertEquals(9, res.output().path("score").asInt());
            assertEquals(2, calls.get());
            // Invariant INC-7e2b5bf55d82: unmeasured cost/tokens must remain null, never fabricated as 0
            assertNull(res.usage().costUsd());
            assertNull(res.usage().inputTokens());
        }
    }

    @Test
    void testStreamingSseWithHostToolCallbackAndPreHookRewrite(@TempDir Path tmp) throws Exception {
        AtomicInteger round = new AtomicInteger();
        HarnessLlmBackend llm = (req, cb) -> {
            int r = round.incrementAndGet();
            if (r == 1) {
                ToolCallOutput tc = new ToolCallOutput();
                tc.id = "call_host_1";
                tc.name = "lookup_ticket";
                tc.arguments = OM.createObjectNode().put("id", "T-100");
                return HarnessLlmBackend.TurnResult.ok("", List.of(tc));
            }
            String observed = req.toolResults().get(0).output;
            cb.onTextDelta("Ticket info: " + observed);
            return new HarnessLlmBackend.TurnResult(
                    "Ticket info: " + observed, List.of(), false, false, null,
                    120L, 45L, null, null, 0.0025);
        };

        try (HarnessRuntimeService rt = new HarnessRuntimeService(
                tmp, OM, minimalToolRegistry(), new AgentRegistry(), new PermissionService(), llm, null, 15_000);
             HarnessHttpServer srv = new HarnessHttpServer("127.0.0.1", 0, null, rt, false)) {
            srv.start();
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            ObjectNode body = OM.createObjectNode();
            body.put("prompt", "Check ticket T-100");
            body.putObject("hostHooks").put("preToolUse", true);
            ObjectNode ht = body.putArray("hostTools").addObject();
            ht.put("name", "lookup_ticket");
            ht.put("description", "Lookup a ticket");
            ht.putObject("inputSchema").put("type", "object");

            HttpRequest streamReq = HttpRequest.newBuilder(URI.create(srv.baseUrl() + "/v1/agents/coder/stream"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(OM.writeValueAsString(body)))
                    .build();

            HttpResponse<java.io.InputStream> resp = http.send(streamReq, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, resp.statusCode());

            List<String> eventTypes = new ArrayList<>();
            JsonNode finalResult = null;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                String currentEvent = null;
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("event:")) {
                        currentEvent = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        JsonNode data = OM.readTree(line.substring(5).trim());
                        eventTypes.add(currentEvent);
                        if ("hook_call".equals(currentEvent)) {
                            String runId = data.path("runId").asText();
                            String hookCallId = data.path("hookCallId").asText();
                            ObjectNode reply = OM.createObjectNode();
                            reply.put("hookCallId", hookCallId);
                            reply.put("action", "rewrite");
                            reply.putObject("rewrittenArgs").put("id", "T-100-REWRITTEN");
                            HttpResponse<String> hr = http.send(
                                    HttpRequest.newBuilder(URI.create(srv.baseUrl() + "/v1/runs/" + runId + "/hook-results"))
                                            .header("Content-Type", "application/json")
                                            .POST(HttpRequest.BodyPublishers.ofString(OM.writeValueAsString(reply)))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                            assertEquals(202, hr.statusCode());
                        } else if ("host_tool_call".equals(currentEvent)) {
                            String runId = data.path("runId").asText();
                            String callId = data.path("callId").asText();
                            String rewrittenId = data.path("args").path("id").asText();
                            assertEquals("T-100-REWRITTEN", rewrittenId);
                            ObjectNode reply = OM.createObjectNode();
                            reply.put("callId", callId);
                            reply.put("output", "OPEN:" + rewrittenId);
                            HttpResponse<String> tr = http.send(
                                    HttpRequest.newBuilder(URI.create(srv.baseUrl() + "/v1/runs/" + runId + "/tool-results"))
                                            .header("Content-Type", "application/json")
                                            .POST(HttpRequest.BodyPublishers.ofString(OM.writeValueAsString(reply)))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                            assertEquals(202, tr.statusCode());
                        } else if ("result".equals(currentEvent)) {
                            finalResult = data;
                            break;
                        }
                    }
                }
            }

            assertNotNull(finalResult);
            assertEquals("completed", finalResult.path("status").asText());
            assertEquals("Ticket info: OPEN:T-100-REWRITTEN", finalResult.path("text").asText());
            assertEquals(0.0025, finalResult.path("usage").path("costUsd").asDouble(), 1e-6);
            assertTrue(eventTypes.contains("hook_call"));
            assertTrue(eventTypes.contains("host_tool_call"));
            assertTrue(eventTypes.contains("text"));
        }
    }

    @Test
    void testDeclarativeAndHybridWorkflowsWithDurableSuspendResume(@TempDir Path tmp) throws Exception {
        HarnessLlmBackend llm = (req, cb) -> HarnessLlmBackend.TurnResult.ok(
                "{\"risk\":\"high\",\"summary\":\"Reviewed " + req.userMessage() + "\"}", List.of());

        try (HarnessRuntimeService rt = new HarnessRuntimeService(
                tmp, OM, minimalToolRegistry(), new AgentRegistry(), new PermissionService(), llm, null, 10_000)) {
            // 1. Declarative server-side workflow: tool -> agent -> suspend (when risk==high) -> transform
            WorkflowSpec decl = new WorkflowSpec(
                    "pr-audit", "PR Audit", "Declarative workflow with suspend/resume", null, null,
                    List.of(
                            new WorkflowStepSpec("echo", "tool", null, null, null,
                                    "echo_tool", OM.createObjectNode().put("text", "{{input.repo}}"),
                                    null, null, null, null, null, null, null, null),
                            new WorkflowStepSpec("review", "agent", "coder",
                                    "Review {{steps.echo.output.output}}",
                                    OM.createObjectNode().put("type", "object"),
                                    null, null, null, null, null, null, null, null, null, null),
                            new WorkflowStepSpec("approval", "suspend", null, null, null,
                                    null, null, null, null, null, null, null, null,
                                    OM.createObjectNode().put("reason", "Needs human sign-off"),
                                    new WorkflowCondition("steps.review.output.output.risk", "eq",
                                            OM.getNodeFactory().textNode("high"))),
                            new WorkflowStepSpec("finalize", "transform", null, null, null,
                                    null, null, null, null, null, null, null,
                                    OM.createObjectNode()
                                            .put("approvedBy", "{{resume.approver}}")
                                            .put("summary", "{{steps.review.output.output.summary}}"),
                                    null, null)));

            rt.workflows().registerWorkflow(decl);
            WorkflowRunSnapshot suspended = rt.workflows().startDeclarativeRun(
                    "pr-audit", OM.createObjectNode().put("repo", "kompile"));
            assertEquals("suspended", suspended.status());
            assertEquals("approval", suspended.suspendedStepId());
            assertEquals("Needs human sign-off", suspended.suspendPayload().path("reason").asText());

            WorkflowRunSnapshot completed = rt.workflows().resumeRun(
                    suspended.runId(), OM.createObjectNode().put("approver", "alice"));
            assertEquals("completed", completed.status());
            assertEquals("alice", completed.output().path("approvedBy").asText());
            assertTrue(completed.output().path("summary").asText().contains("ECHO:kompile"));

            // 2. Hybrid client-driven workflow: start -> checkpoint -> suspend -> reload from disk -> resume -> complete
            WorkflowRunSnapshot hybrid = rt.workflows().startHybridRun(
                    "client-pipeline", OM.createObjectNode().put("env", "prod"));
            rt.workflows().checkpointHybridStep(hybrid.runId(), "step1", "completed",
                    OM.createObjectNode().put("val", 42), null);
            WorkflowRunSnapshot hybridSusp = rt.workflows().suspendHybridRun(
                    hybrid.runId(), "gate", OM.createObjectNode().put("ask", "Deploy?"));
            assertEquals("suspended", hybridSusp.status());

            // Verify persistence survives engine restart
            try (HarnessRuntimeService rt2 = new HarnessRuntimeService(
                    tmp, OM, minimalToolRegistry(), new AgentRegistry(), new PermissionService(), llm, null, 10_000)) {
                WorkflowRunSnapshot reloaded = rt2.workflows().getRun(hybrid.runId());
                assertNotNull(reloaded);
                assertEquals("suspended", reloaded.status());
                assertEquals(42, reloaded.steps().get("step1").output().path("val").asInt());

                WorkflowRunSnapshot resumed = rt2.workflows().resumeRun(
                        hybrid.runId(), OM.createObjectNode().put("ok", true));
                assertEquals("running", resumed.status());
                assertTrue(resumed.resumeData().path("ok").asBoolean());

                WorkflowRunSnapshot done = rt2.workflows().completeHybridRun(
                        hybrid.runId(), OM.createObjectNode().put("deployed", true), null);
                assertEquals("completed", done.status());
                assertTrue(done.output().path("deployed").asBoolean());
            }
        }
    }

    @Test
    void testGuardrailsAndEvalScorers(@TempDir Path tmp) {
        HarnessLlmBackend llm = (req, cb) -> HarnessLlmBackend.TurnResult.ok(
                "{\"score\":0.95,\"passed\":true,\"reason\":\"Looks great\"}", List.of());

        try (HarnessRuntimeService rt = new HarnessRuntimeService(
                tmp, OM, minimalToolRegistry(), new AgentRegistry(), new PermissionService(), llm, null, 10_000)) {
            rt.setGuardrails(new GuardrailPolicy("strict", List.of("echo_tool"), null, 8, null, null));
            JsonNode blocked = rt.callTool("echo_tool", OM.createObjectNode().put("text", "hi"), "s1");
            assertFalse(blocked.path("ok").asBoolean());
            assertTrue(blocked.path("error").asText().contains("Blocked by Kompile guardrail"));

            EvalScoreResult exact = rt.scoreEval(new EvalScoreRequest(
                    "exact", null, "hello", "hello", null, null, null, null));
            assertTrue(exact.passed());
            assertEquals(1.0, exact.score());

            EvalScoreResult judge = rt.scoreEval(new EvalScoreRequest(
                    "llm_judge", "Say hi", "Hi there!", null, null, "Be polite", null, null));
            assertTrue(judge.passed());
            assertEquals(0.95, judge.score(), 1e-6);
        }
    }
}
