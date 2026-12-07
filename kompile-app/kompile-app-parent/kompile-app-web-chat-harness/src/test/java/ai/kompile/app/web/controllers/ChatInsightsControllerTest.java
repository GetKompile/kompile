/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.ChatHarnessClient;
import ai.kompile.app.services.agent.ChatInsightsService;
import ai.kompile.app.web.dto.AgentChatRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ChatInsightsControllerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void delegatesCostUsageAndDashboardQueriesWithValidation() {
        List<String> commands = new ArrayList<>();
        ChatHarnessClient stub = new ChatHarnessClient() {
            @Override
            public String executeChat(AgentChatRequest request, SseEmitter emitter) {
                return "run-1";
            }

            @Override
            public boolean cancel(String runId) {
                return false;
            }

            @Override
            public JsonNode capabilities(String workingDirectory, boolean refresh) {
                return MAPPER.createObjectNode();
            }

            @Override
            public Map<String, Object> contextBudget(String agentName, String workingDirectory) {
                return Map.of();
            }

            @Override
            public JsonNode readOnlyReportCommand(String rawCommand, String sessionId, String workingDirectory) {
                commands.add(rawCommand + "|" + (sessionId == null ? "" : sessionId));
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.put("command", rawCommand);
                out.put("status", "COMPLETED");
                out.put("text", "OK: " + rawCommand);
                return out;
            }
        };

        ChatInsightsController controller = new ChatInsightsController(new ChatInsightsService(stub));

        ResponseEntity<?> cost = controller.cost("7d --by model", "sess-1", "/work");
        assertEquals(200, cost.getStatusCode().value());
        assertEquals("/cost 7d --by model|sess-1", commands.get(0));

        ResponseEntity<?> usage = controller.usage("/work");
        assertEquals(200, usage.getStatusCode().value());
        assertEquals("/usage|", commands.get(1));

        ResponseEntity<?> dash = controller.dashboard("tokens", "last 7 days", null, "/work");
        assertEquals(200, dash.getStatusCode().value());
        assertEquals("/dashboard tokens last 7 days|", commands.get(2));

        // Unknown dashboard topic is rejected with HTTP 400.
        ResponseEntity<?> badTopic = controller.dashboard("rm-rf", "", null, "/work");
        assertEquals(400, badTopic.getStatusCode().value());

        // Control characters in args are rejected with HTTP 400.
        ResponseEntity<?> badArgs = controller.cost("7d\n/quit", null, "/work");
        assertEquals(400, badArgs.getStatusCode().value());

        // Timeline without an explicit session defaults to the project token timeline so real data renders.
        ResponseEntity<?> timeline = controller.dashboard("timeline", "last 7 days", null, "/work");
        assertEquals(200, timeline.getStatusCode().value());
        assertEquals("/dashboard timeline tokens last 7 days|", commands.get(3));

        // Explicit sessionId passes directly through to the CLI dashboard command.
        ResponseEntity<?> scopedTools = controller.dashboard("tools", "last 2 hours", "sess-99", "/work");
        assertEquals(200, scopedTools.getStatusCode().value());
        assertEquals("/dashboard tools last 2 hours|sess-99", commands.get(4));
    }

    @Test
    void unscopedSummaryAndInsightsTopicsReturnStructuredData() {
        ChatHarnessClient stub = new ChatHarnessClient() {
            @Override
            public String executeChat(AgentChatRequest request, SseEmitter emitter) {
                return "run-1";
            }

            @Override
            public boolean cancel(String runId) {
                return false;
            }

            @Override
            public JsonNode capabilities(String workingDirectory, boolean refresh) {
                return MAPPER.createObjectNode();
            }

            @Override
            public Map<String, Object> contextBudget(String agentName, String workingDirectory) {
                return Map.of();
            }

            @Override
            public JsonNode insightsReport(String topic, String question, String workingDirectory) {
                ObjectNode out = MAPPER.createObjectNode();
                out.put("menu", "insights");
                out.put("topic", topic);
                out.put("available", true);
                out.put("headline", "Overview, last 7 days: 2 topics");
                out.put("text", "Judge: 10 checks; 0 flagged\nTools: 25 calls; 0 errors\n");
                return out;
            }
        };

        ChatInsightsController controller = new ChatInsightsController(new ChatInsightsService(stub));
        ResponseEntity<?> res = controller.dashboard("summary", null, null, "/work");
        assertEquals(200, res.getStatusCode().value());
        JsonNode body = (JsonNode) res.getBody();
        assertNotNull(body);
        assertTrue(body.path("ok").asBoolean());
        assertEquals("summary", body.path("data").path("topic").asText());
        assertEquals("all project sessions", body.path("data").path("scope").asText());
        assertEquals(2, body.path("data").path("summaryCards").size());
        assertEquals("judge", body.path("data").path("summaryCards").get(0).path("topic").asText());
        assertEquals("tools", body.path("data").path("summaryCards").get(1).path("topic").asText());
    }
}
