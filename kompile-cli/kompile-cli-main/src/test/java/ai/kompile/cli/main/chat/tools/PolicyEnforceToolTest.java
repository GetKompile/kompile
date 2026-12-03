/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.PolicyEnforceManager;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Session-scope settings live under ~/.kompile/conversations.
@TemporaryUserHome
class PolicyEnforceToolTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final PolicyEnforceTool tool = new PolicyEnforceTool(mapper);

    @TempDir
    Path project;

    private ToolContext context(String sessionId) {
        return new ToolContext(sessionId, null, null, project, null);
    }

    private ToolResult call(String sessionId, Object... pairs) {
        ObjectNode params = mapper.createObjectNode();
        for (int i = 0; i < pairs.length; i += 2) params.set((String) pairs[i], mapper.valueToTree(pairs[i + 1]));
        return tool.execute(params, context(sessionId));
    }

    private JsonNode status(ToolResult result) throws Exception {
        assertFalse(result.isError(), result.getOutput());
        return mapper.readTree(result.getOutput()).path("status");
    }

    @Test
    void anAgentCanSetUpProjectPolicyEnforcementEndToEnd() throws Exception {
        JsonNode empty = status(call("tool-a", "action", "status"));
        assertFalse(empty.path("active").asBoolean());
        assertTrue(empty.path("note").asText().contains("nothing is audited"));

        status(call("tool-a", "action", "add", "item", "Plan before editing"));
        status(call("tool-a", "action", "add", "item", "Never run git reset"));
        status(call("tool-a", "action", "set_trigger", "every", "every 10"));
        JsonNode configured = status(call("tool-a", "action", "set_auditor", "agent_type", "explore-deep",
                "model", "claude-sonnet-4-5", "thinking", "high", "provider", "anthropic",
                "authentication_method", "oauth"));

        assertTrue(configured.path("active").asBoolean());
        assertEquals("every 10 turns", configured.path("trigger").asText());
        assertEquals(List.of("Plan before editing", "Never run git reset"),
                mapper.convertValue(configured.path("project").path("items"), List.class));
        assertEquals(Map.of("agent_type", "explore-deep", "model", "claude-sonnet-4-5", "thinking", "high",
                        "provider", "anthropic", "authentication_method", "oauth"),
                mapper.convertValue(configured.path("auditor").path("taskArguments"), Map.class));

        // The chat reads the same project files.
        PolicyEnforceManager chat = PolicyEnforceManager.builder(mapper, "another-chat", project).build();
        assertEquals("every 10 turns", chat.describeTrigger());
        assertEquals("explore-deep", chat.effectiveAuditor().agentType());
        assertEquals(2, chat.scopeConfig(ReminderManager.Scope.PROJECT).items().size());

        status(call("tool-a", "action", "remove", "number", 1));
        assertEquals(List.of("Never run git reset"), chat.scopeConfig(ReminderManager.Scope.PROJECT).items());
        status(call("tool-a", "action", "reset_auditor"));
        assertEquals(PolicyEnforceManager.Auditor.DEFAULT, chat.effectiveAuditor());
    }

    @Test
    void sessionScopeTargetsTheNamedChatAndOverridesTheProject() throws Exception {
        status(call("tool-b", "action", "set_trigger", "every", "30m"));
        JsonNode session = status(call("tool-b", "action", "set_trigger", "scope", "session",
                "session_id", "chat-42", "every", "off"));
        assertEquals("chat-42", session.path("session_id").asText());
        assertEquals("off", session.path("trigger").asText());
        assertEquals("30m", session.path("project").path("every").asText());
        assertEquals("off", session.path("session").path("every").asText());
        // The named chat reads it; another chat in the project still follows the project trigger.
        assertEquals("off", PolicyEnforceManager.builder(mapper, "chat-42", project).build().describeTrigger());
        assertEquals("every 30m", PolicyEnforceManager.builder(mapper, "chat-7", project).build().describeTrigger());
    }

    @Test
    void invalidRequestsAreErrorsAndChangeNothing() throws Exception {
        assertTrue(call("tool-c", "action", "teleport").getOutput().contains("Unknown action"));
        assertTrue(call("tool-c", "action", "add").isError());
        assertTrue(call("tool-c", "action", "remove", "number", 3).getOutput().contains("from 1 through 0"));
        assertTrue(call("tool-c", "action", "set_trigger", "every", "10s").getOutput().startsWith("Invalid trigger"));
        assertTrue(call("tool-c", "action", "set_auditor", "agent_type", "a", "role", "b").getOutput()
                .contains("either role or agent_type"));
        assertTrue(call("tool-c", "action", "set_auditor", "authentication_method", "password").isError());
        assertTrue(call("tool-c", "action", "set_auditor", "provider", "no-such-provider").getOutput()
                .contains("Unknown provider"));
        assertTrue(call("tool-c", "action", "status", "scope", "everywhere").isError());
        assertTrue(call(null, "action", "status", "scope", "session").getOutput().contains("needs session_id"));
        status(call("tool-c", "action", "add", "item", "Plan first"));
        assertTrue(call("tool-c", "action", "add", "item", "Plan first").isError(), "duplicates are refused");

        JsonNode unchanged = status(call("tool-c", "action", "status"));
        assertEquals("off", unchanged.path("trigger").asText());
        assertEquals("code-reviewer", unchanged.path("auditor").path("taskArguments").path("agent_type").asText());
    }

    @Test
    void runNeedsTheLiveChatAndUsesItWhenPresent() throws Exception {
        ToolResult offline = call("tool-d", "action", "run");
        assertTrue(offline.isError());
        assertTrue(offline.getOutput().contains("needs the live chat"), offline.getOutput());

        List<String> prompts = new ArrayList<>();
        PolicyEnforceManager live = PolicyEnforceManager.builder(mapper, "tool-d", project)
                .runner((auditor, prompt) -> { prompts.add(prompt); return "{\"compliant\": true}"; })
                .enforcer(message -> true)
                .build();
        live.start();
        try {
            assertTrue(call("tool-d", "action", "run").getOutput().contains("No policy items"));
            status(call("tool-d", "action", "add", "item", "Plan before editing"));
            JsonNode ran = mapper.readTree(call("tool-d", "action", "run").getOutput());
            assertTrue(ran.path("message").asText().startsWith("Policy audit #1 started"), ran.toString());
            assertTrue(ran.path("status").path("live").asBoolean());
            assertEquals(1, prompts.size());
            assertTrue(prompts.get(0).contains("#1 [project] Plan before editing"));
        } finally {
            live.close();
        }
    }

    @Test
    void theToolIsInTheWorkflowGroupAndDescribesItself() {
        assertTrue(tool.compactHint().length() <= 200, tool.compactHint());
        assertTrue(tool.description().contains("resolve_model"));
        assertEquals(McpToolAnnotations.WRITE, tool.mcpAnnotations());
    }
}
