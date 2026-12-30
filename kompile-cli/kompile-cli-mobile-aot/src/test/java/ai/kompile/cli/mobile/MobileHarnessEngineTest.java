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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MobileHarnessEngineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private String originalUserHome;
    private MobileHarnessEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        Path fakeHome = tempDir.resolve("user-home");
        Path workDir = tempDir.resolve("workspace");
        engine = new MobileHarnessEngine(fakeHome, workDir, "");
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
        }
    }

    private JsonNode call(String method, ObjectNode params) throws Exception {
        String raw = engine.callJson(method, params == null ? "{}" : MAPPER.writeValueAsString(params));
        return MAPPER.readTree(raw);
    }

    @Test
    void statusProvidersAuthAndConfigRoundTrip() throws Exception {
        JsonNode status = call("status", null);
        assertTrue(status.path("ok").asBoolean(), status.toPrettyString());
        assertEquals(1, status.path("abiVersion").asInt());

        JsonNode providers = call("providers.list", null);
        assertTrue(providers.path("ok").asBoolean(), providers.toPrettyString());
        List<String> ids = new ArrayList<>();
        providers.path("providers").forEach(p -> ids.add(p.path("id").asText()));
        assertTrue(ids.contains("kompile-local"), "Missing kompile-local in " + ids);
        assertTrue(ids.contains("kompile-peer"), "Missing kompile-peer in " + ids);
        assertTrue(ids.contains("openai"), "Missing openai in " + ids);
        assertTrue(ids.contains("anthropic"), "Missing anthropic in " + ids);
        assertTrue(ids.contains("gemini"), "Missing gemini in " + ids);

        // Save API key, verify auth status shows connected, switch, logout
        ObjectNode saveKey = MAPPER.createObjectNode()
                .put("provider", "openai")
                .put("credentialName", "work")
                .put("apiKey", "sk-test-mobile-key-12345")
                .put("activate", true);
        JsonNode saved = call("auth.api_key", saveKey);
        assertTrue(saved.path("ok").asBoolean(), saved.toPrettyString());

        JsonNode authStatus = call("auth.status", null);
        assertTrue(authStatus.path("ok").asBoolean(), authStatus.toPrettyString());
        boolean openaiConnected = false;
        for (JsonNode p : authStatus.path("providers")) {
            if ("openai".equals(p.path("id").asText())) {
                openaiConnected = p.path("connected").asBoolean();
                assertEquals("work", p.path("activeAccount").asText());
            }
        }
        assertTrue(openaiConnected, "Expected openai to be connected after saving API key");

        // Update chat config
        ObjectNode cfgSet = MAPPER.createObjectNode()
                .put("provider", "openai")
                .put("model", "gpt-4o-mini")
                .put("credentialName", "work");
        JsonNode updated = call("config.set", cfgSet);
        assertTrue(updated.path("ok").asBoolean(), updated.toPrettyString());
        assertEquals("openai", updated.path("config").path("provider").asText());
        assertEquals("gpt-4o-mini", updated.path("config").path("model").asText());

        // Logout removes credential
        JsonNode loggedOut = call("auth.logout", MAPPER.createObjectNode()
                .put("provider", "openai")
                .put("credentialName", "work"));
        assertTrue(loggedOut.path("ok").asBoolean(), loggedOut.toPrettyString());
        assertTrue(loggedOut.path("removed").asBoolean());
    }

    @Test
    void peersSourcesBlobMemorySkillsRolesMcpAndPluginsWork() throws Exception {
        // 1. Peer init & list
        JsonNode peerInit = call("peer.execute", MAPPER.createObjectNode()
                .put("action", "init")
                .put("confirmed", true));
        assertTrue(peerInit.path("ok").asBoolean(), peerInit.toPrettyString());
        assertFalse(peerInit.path("fingerprint").asText("").isBlank());

        JsonNode peerList = call("peer.execute", MAPPER.createObjectNode().put("action", "list"));
        assertTrue(peerList.path("ok").asBoolean(), peerList.toPrettyString());
        assertTrue(peerList.path("peers").isArray());

        // 2. Sources: add local-dir source, write, list, read, search, remove
        Path externalDir = tempDir.resolve("shared-source");
        Files.createDirectories(externalDir);
        JsonNode addSrc = call("sources.execute", MAPPER.createObjectNode()
                .put("action", "add")
                .put("name", "team-notes")
                .put("type", "local-dir")
                .put("ref", externalDir.toString())
                .put("mode", "read-write")
                .put("confirmed", true));
        assertTrue(addSrc.path("ok").asBoolean(), addSrc.toPrettyString());

        JsonNode writeItem = call("sources.execute", MAPPER.createObjectNode()
                .put("action", "write")
                .put("source", "team-notes")
                .put("component", "memories")
                .put("path", "mobile_note.md")
                .put("content", "Mobile harness synced note alpha.")
                .put("confirmed", true));
        assertTrue(writeItem.path("ok").asBoolean(), writeItem.toPrettyString());

        JsonNode searchRes = call("sources.execute", MAPPER.createObjectNode()
                .put("action", "search")
                .put("query", "alpha")
                .put("json", true));
        assertTrue(searchRes.path("ok").asBoolean(), searchRes.toPrettyString());
        assertTrue(searchRes.path("output").asText("").contains("mobile_note.md"), searchRes.toPrettyString());

        // 3. Blob store add/list/remove
        Path blobRoot = tempDir.resolve("blob-root");
        Files.createDirectories(blobRoot);
        JsonNode blobAdd = call("blob.add", MAPPER.createObjectNode()
                .put("name", "local-archive")
                .put("provider", "filesystem")
                .put("localPath", blobRoot.toString()));
        assertTrue(blobAdd.path("ok").asBoolean(), blobAdd.toPrettyString());

        JsonNode blobList = call("blob.list", null);
        assertEquals(1, blobList.path("stores").size());
        assertTrue(call("blob.remove", MAPPER.createObjectNode().put("name", "local-archive"))
                .path("removed").asBoolean());

        // 4. Memory save & list
        JsonNode memSave = call("memory.execute", MAPPER.createObjectNode()
                .put("action", "save")
                .put("name", "mobile-pref")
                .put("memoryType", "user")
                .put("description", "User prefers concise mobile replies")
                .put("content", "Always keep mobile answers crisp.")
                .put("scope", "global"));
        assertTrue(memSave.path("ok").asBoolean(), memSave.toPrettyString());

        JsonNode memList = call("memory.execute", MAPPER.createObjectNode()
                .put("action", "list")
                .put("scope", "global"));
        assertTrue(memList.path("ok").asBoolean(), memList.toPrettyString());
        String memOut = memList.path("output").asText("");
        assertTrue(memOut.contains("mobile-pref") || memOut.contains("mobile_pref"), memList.toPrettyString());

        // 5. Skills save/list/delete
        JsonNode skillSave = call("skills.save", MAPPER.createObjectNode()
                .put("name", "triage-mobile")
                .put("description", "Quick mobile bug triage")
                .put("promptTemplate", "Triage this issue: {{args}}"));
        assertTrue(skillSave.path("ok").asBoolean(), skillSave.toPrettyString());
        JsonNode skills = call("skills.list", null);
        assertTrue(skills.path("ok").asBoolean());
        boolean foundSkill = false;
        for (JsonNode s : skills.path("skills")) {
            if ("triage-mobile".equals(s.path("name").asText())) foundSkill = true;
        }
        assertTrue(foundSkill);
        assertTrue(call("skills.delete", MAPPER.createObjectNode().put("name", "triage-mobile"))
                .path("deleted").asBoolean());

        // 6. Roles list & set_active
        JsonNode roles = call("roles.list", null);
        assertTrue(roles.path("ok").asBoolean());
        assertTrue(roles.path("roles").size() > 0);
        String firstRole = roles.path("roles").get(0).path("name").asText();
        JsonNode setRole = call("roles.set_active", MAPPER.createObjectNode().put("name", firstRole));
        assertTrue(setRole.path("ok").asBoolean(), setRole.toPrettyString());
        assertEquals(firstRole, setRole.path("activeRole").asText());

        // 7. Remote MCP server add/list/remove
        JsonNode mcpAdd = call("mcp.add", MAPPER.createObjectNode()
                .put("name", "docs-mcp")
                .put("transport", "http")
                .put("url", "https://mcp.example.com/v1"));
        assertTrue(mcpAdd.path("ok").asBoolean(), mcpAdd.toPrettyString());
        JsonNode mcpList = call("mcp.list", null);
        assertEquals(1, mcpList.path("servers").size());
        assertTrue(call("mcp.remove", MAPPER.createObjectNode().put("name", "docs-mcp"))
                .path("removed").asBoolean());

        // 8. Compiled-in plugins catalog
        JsonNode plugins = call("plugins.list", null);
        assertTrue(plugins.path("ok").asBoolean());
        assertTrue(plugins.path("plugins").size() > 0, "Expected compiled-in CLI extensions");
    }

    @Test
    void streamingChatSupportsHostGraphToolCallsAndPersistsSession() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer mockLlm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockLlm.createContext("/v1/chat/completions", exchange -> {
            int reqNum = requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            String sse;
            if (reqNum == 1) {
                sse = "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_graph_1\",\"type\":\"function\",\"function\":{\"name\":\"ask_graph_verify\",\"arguments\":\"{\\\"atom\\\":\\\"worksFor(Alice,Acme)\\\"}\"}}]},\"finish_reason\":null}]}\n\n"
                        + "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                        + "data: [DONE]\n\n";
            } else {
                sse = "data: {\"id\":\"2\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Verified: Alice works for Acme.\"},\"finish_reason\":null}]}\n\n"
                        + "data: {\"id\":\"2\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
            }
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockLlm.start();

        try {
            String baseUrl = "http://127.0.0.1:" + mockLlm.getAddress().getPort() + "/v1";
            call("auth.api_key", MAPPER.createObjectNode()
                    .put("provider", "openai")
                    .put("apiKey", "sk-mock-key")
                    .put("activate", true));
            call("config.set", MAPPER.createObjectNode()
                    .put("provider", "openai")
                    .put("model", "gpt-4o-mini")
                    .put("baseUrl", baseUrl));

            ObjectNode startParams = MAPPER.createObjectNode()
                    .put("sessionId", "mobile-session-1")
                    .put("message", "Does Alice work for Acme?")
                    .put("enableTools", true);
            ArrayNode hostTools = startParams.putArray("hostTools");
            ObjectNode graphTool = hostTools.addObject();
            graphTool.put("name", "ask_graph_verify");
            graphTool.put("description", "Verify a claim against the local knowledge graph");
            graphTool.putObject("inputSchema").put("type", "object").putObject("properties")
                    .putObject("atom").put("type", "string");

            JsonNode started = MAPPER.readTree(engine.startChatTurn(MAPPER.writeValueAsString(startParams)));
            assertTrue(started.path("ok").asBoolean(), started.toPrettyString());
            String turnId = started.path("turnId").asText();

            StringBuilder streamed = new StringBuilder();
            boolean sawHostToolCall = false;
            boolean sawDone = false;
            long deadline = System.currentTimeMillis() + 20_000;
            while (!sawDone && System.currentTimeMillis() < deadline) {
                JsonNode poll = MAPPER.readTree(engine.pollChatEvents(turnId, 200));
                assertTrue(poll.path("ok").asBoolean(), poll.toPrettyString());
                for (JsonNode ev : poll.path("events")) {
                    String type = ev.path("type").asText();
                    if ("text".equals(type)) {
                        streamed.append(ev.path("delta").asText());
                    } else if ("host_tool_call".equals(type)) {
                        sawHostToolCall = true;
                        assertEquals("ask_graph_verify", ev.path("tool").asText());
                        String callId = ev.path("callId").asText();
                        JsonNode ack = MAPPER.readTree(engine.submitHostToolResult(
                                turnId, callId, "{\"verdict\":\"SUPPORTED\"}", false));
                        assertTrue(ack.path("ok").asBoolean());
                    } else if ("done".equals(type)) {
                        sawDone = true;
                        assertFalse(ev.path("cancelled").asBoolean());
                    } else if ("error".equals(type)) {
                        fail("Chat turn failed: " + ev.toPrettyString());
                    }
                }
            }

            assertTrue(sawHostToolCall, "Expected host_tool_call bridge event for ask_graph_verify");
            assertTrue(sawDone, "Expected done event");
            assertTrue(streamed.toString().contains("Verified: Alice works for Acme."),
                    "Unexpected streamed text: " + streamed);

            // Verify conversation persisted in ChatHistory
            JsonNode sessions = call("sessions.list", null);
            assertTrue(sessions.path("ok").asBoolean());
            assertTrue(sessions.path("sessions").size() >= 1);

            JsonNode read = call("sessions.read", MAPPER.createObjectNode().put("sessionId", "mobile-session-1"));
            assertTrue(read.path("ok").asBoolean(), read.toPrettyString());
            assertTrue(read.path("turns").size() >= 2, read.toPrettyString());
        } finally {
            mockLlm.stop(0);
        }
    }

    @Test
    void peerModelDiscoveryConfigSwitchingSessionsCreateAndPromptFallbackWork() throws Exception {
        // 1. providers.models for kompile-peer with no peers returns actionable guidance + empty list
        JsonNode emptyPeerModels = call("providers.models", MAPPER.createObjectNode().put("provider", "kompile-peer"));
        assertTrue(emptyPeerModels.path("ok").asBoolean(), emptyPeerModels.toPrettyString());
        assertEquals("kompile-peer", emptyPeerModels.path("provider").asText());
        assertEquals(0, emptyPeerModels.path("models").size());
        assertTrue(emptyPeerModels.path("message").asText("").contains("--allow-models"), emptyPeerModels.toPrettyString());

        // 2. Switching provider clears stale baseUrl from prior provider
        call("config.set", MAPPER.createObjectNode()
                .put("provider", "openai")
                .put("model", "gpt-4o-mini")
                .put("baseUrl", "https://custom.example.com/v1"));
        JsonNode switched = call("config.set", MAPPER.createObjectNode()
                .put("provider", "kompile-peer")
                .put("model", ""));
        assertTrue(switched.path("ok").asBoolean(), switched.toPrettyString());
        assertEquals("kompile-peer", switched.path("config").path("provider").asText());
        assertEquals("", switched.path("config").path("baseUrl").asText());

        // 3. Starting a peer chat without a <peer>/<model> fails fast with actionable error
        JsonNode missingPeerModel = MAPPER.readTree(engine.startChatTurn(MAPPER.writeValueAsString(
                MAPPER.createObjectNode().put("prompt", "Hello peer"))));
        assertFalse(missingPeerModel.path("ok").asBoolean());
        assertTrue(missingPeerModel.path("error").asText("").contains("<peer>/<model>"), missingPeerModel.toPrettyString());

        // 4. Normalizing "local" -> "kompile-local"
        JsonNode localSwitch = call("config.set", MAPPER.createObjectNode().put("provider", "local"));
        assertTrue(localSwitch.path("ok").asBoolean(), localSwitch.toPrettyString());
        assertEquals("kompile-local", localSwitch.path("config").path("provider").asText());

        // 5. sessions.create creates a session with title
        JsonNode created = call("sessions.create", MAPPER.createObjectNode().put("title", "Peer Follow-Up"));
        assertTrue(created.path("ok").asBoolean(), created.toPrettyString());
        String sid = created.path("id").asText();
        assertFalse(sid.isBlank());
        assertEquals("Peer Follow-Up", created.path("title").asText());
    }
}
