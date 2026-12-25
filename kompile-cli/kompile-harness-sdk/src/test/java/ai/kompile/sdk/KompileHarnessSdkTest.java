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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.harness.HarnessHttpServer;
import ai.kompile.cli.main.harness.HarnessLlmBackend;
import ai.kompile.cli.main.harness.HarnessRuntimeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class KompileHarnessSdkTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    private static ToolRegistry testTools() {
        ToolRegistry reg = new ToolRegistry(OM);
        reg.register(new CliTool() {
            @Override public String id() { return "reverse"; }
            @Override public String description() { return "Reverses text"; }
            @Override public JsonNode parameterSchema() {
                ObjectNode s = OM.createObjectNode();
                s.put("type", "object");
                s.putObject("properties").putObject("text").put("type", "string");
                return s;
            }
            @Override public String permissionKey() { return "reverse"; }
            @Override public ToolResult execute(JsonNode params, ToolContext ctx) {
                return ToolResult.success("rev", new StringBuilder(params.path("text").asText("")).reverse().toString());
            }
        });
        return reg;
    }

    @Test
    void testRemoteHttpAndInProcessParity(@TempDir Path tmp) throws Exception {
        AtomicInteger rounds = new AtomicInteger();
        HarnessLlmBackend llm = (req, cb) -> {
            if (req.toolResults() == null && req.userMessage() != null && req.userMessage().contains("multiply")) {
                ToolCallOutput tc = new ToolCallOutput();
                tc.id = "c1";
                tc.name = "mul";
                tc.arguments = OM.createObjectNode().put("a", 6).put("b", 7);
                return HarnessLlmBackend.TurnResult.ok("", List.of(tc));
            }
            if (req.toolResults() != null && !req.toolResults().isEmpty()) {
                return HarnessLlmBackend.TurnResult.ok("Answer=" + req.toolResults().get(0).output, List.of());
            }
            rounds.incrementAndGet();
            return HarnessLlmBackend.TurnResult.ok("Echo:" + req.userMessage(), List.of());
        };

        try (HarnessRuntimeService rt = new HarnessRuntimeService(
                tmp, OM, testTools(), new AgentRegistry(), new PermissionService(), llm, null, 10_000);
             HarnessHttpServer srv = new HarnessHttpServer("127.0.0.1", 0, "tok-123", rt, false)) {
            srv.start();

            // Verify both Remote HTTP+SSE and In-Process modes pass the exact same suite
            try (KompileHarness remote = KompileHarness.connect(srv.baseUrl(), "tok-123");
                 KompileHarness local = KompileHarness.inProcess(rt)) {
                for (KompileHarness sdk : List.of(remote, local)) {
                    assertEquals("ok", sdk.health().path("status").asText());

                    // 1. Agent with host-language callback tool + preToolHook
                    KompileHarness.AgentHandle mathAgent = sdk.agent("math-agent")
                            .instructions("You do math.")
                            .hostTool(new KompileHarness.HostTool(
                                    "mul", "Multiply two numbers",
                                    OM.createObjectNode().put("type", "object"),
                                    args -> OM.getNodeFactory().textNode(
                                            String.valueOf(args.path("a").asInt() * args.path("b").asInt()))))
                            .preToolHook(ev -> KompileHarness.HookDecision.allow())
                            .register();

                    JsonNode res = mathAgent.generate("Please multiply 6 and 7");
                    assertEquals("completed", res.path("status").asText());
                    assertEquals("Answer=42", res.path("text").asText());

                    // 2. Built-in tool direct invocation
                    JsonNode rev = sdk.callTool("reverse", OM.createObjectNode().put("text", "kompile"));
                    assertTrue(rev.path("ok").asBoolean());
                    assertEquals("elipmok", rev.path("output").asText());

                    // 3. Hybrid workflow with parallel + durable suspend/resume
                    HybridWorkflow wf = sdk.workflow("java-hybrid")
                            .parallel("gather", Map.of(
                                    "a", ctx -> OM.getNodeFactory().numberNode(10),
                                    "b", ctx -> OM.getNodeFactory().numberNode(32)))
                            .then("gate", ctx -> {
                                if (ctx.resumeData() == null) {
                                    return ctx.suspend(OM.createObjectNode().put("need", "approval"));
                                }
                                int sum = ctx.stepOutput("gather").path("a").asInt()
                                        + ctx.stepOutput("gather").path("b").asInt();
                                return OM.createObjectNode()
                                        .put("sum", sum)
                                        .put("approver", ctx.resumeData().path("by").asText());
                            });

                    JsonNode suspended = wf.run(OM.createObjectNode().put("job", "release"));
                    assertEquals("suspended", suspended.path("status").asText());
                    assertEquals("approval", suspended.path("suspendPayload").path("need").asText());

                    JsonNode resumed = wf.resume(suspended.path("runId").asText(),
                            OM.createObjectNode().put("by", "bob"));
                    assertEquals("completed", resumed.path("status").asText());
                    assertEquals(42, resumed.path("output").path("sum").asInt());
                    assertEquals("bob", resumed.path("output").path("approver").asText());

                    // 4. Declarative server-side workflow
                    ObjectNode decl = OM.createObjectNode();
                    decl.put("id", "decl-rev");
                    ObjectNode step1 = decl.putArray("steps").addObject();
                    step1.put("id", "s1").put("type", "tool").put("tool", "reverse");
                    step1.putObject("args").put("text", "{{input.word}}");
                    sdk.registerWorkflow(decl);
                    JsonNode declRun = sdk.runWorkflow("decl-rev", OM.createObjectNode().put("word", "sdk"));
                    assertEquals("completed", declRun.path("status").asText());
                    assertEquals("kds", declRun.path("output").path("output").asText());

                    // 5. Eval scoring
                    JsonNode score = sdk.scoreEval(OM.createObjectNode()
                            .put("scorer", "contains").put("output", "Answer=42").put("expected", "42"));
                    assertTrue(score.path("passed").asBoolean());
                }
            }
        }
    }
}
