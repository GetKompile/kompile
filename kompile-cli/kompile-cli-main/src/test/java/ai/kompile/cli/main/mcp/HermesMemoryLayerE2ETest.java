/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.mcp;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.MainCommand;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.serve.ServeCommand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification of every tool name, HTTP MCP lifecycle step, and CLI surface
 * documented in {@code docs/getting-started/hermes-memory-layer.md}.
 */
@TemporaryUserHome
class HermesMemoryLayerE2ETest {

    private static final String TOKEN = "hermes-e2e-test-token";

    @TempDir Path workDir;

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private McpHttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
            server = null;
        }
    }

    @Test
    void hermesDocumentedHttpMcpWorkflowSavesRecallsAndExposesAllDocumentedTools() throws Exception {
        server = McpHttpServer.forWorkspace(
                "127.0.0.1", 0, workDir, "full", "compact", null, null, TOKEN, 0, 0);
        server.start();

        // 1. Documented readiness check: GET /health (unauthenticated)
        HttpResponse<String> health = http.send(
                HttpRequest.newBuilder(URI.create(server.healthUrl())).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode());
        JsonNode healthJson = mapper.readTree(health.body());
        assertEquals("ok", healthJson.path("status").asText());
        assertEquals("/mcp", healthJson.path("endpoints").path("streamableHttp").asText());
        assertEquals("/sse", healthJson.path("endpoints").path("legacySse").asText());

        // 2. Session 1: Hermes Streamable HTTP handshake with Bearer auth
        String session1 = openStreamableSession();

        // 3. Verify every Tier 1 & Tier 3 tool name listed in the Hermes config.yaml exists
        HttpResponse<String> listResp = post(server.mcpUrl(), session1, request(2, "tools/list"));
        assertEquals(200, listResp.statusCode());
        JsonNode toolsArray = mapper.readTree(listResp.body()).path("result").path("tools");
        assertTrue(toolsArray.isArray());
        Set<String> toolNames = new HashSet<>();
        for (JsonNode t : toolsArray) {
            toolNames.add(t.path("name").asText());
        }
        List<String> documentedTools = List.of(
                "memory",
                "semantic_memory",
                "ambient_garden",
                "transcript_search",
                "file_note",
                "incident",
                "fetch_result",
                "fetch_result_batch",
                "integrations",
                "sources",
                "peer"
        );
        for (String expected : documentedTools) {
            assertTrue(toolNames.contains(expected),
                    "Documented Hermes tools.include entry missing from tools/list: " + expected);
        }

        // 4. Documented Verification Prompt #1 (save standing feedback rule in session 1)
        ObjectNode saveArgs = mapper.createObjectNode();
        saveArgs.put("action", "save");
        saveArgs.put("scope", "project");
        saveArgs.put("name", "release-smoke-rule");
        saveArgs.put("description", "Always run smoke tests before tagging a release");
        saveArgs.put("memoryType", "feedback");
        saveArgs.put("content", "Always run smoke tests before tagging a release.");

        JsonNode saveResult = callTool(session1, 3, "memory", saveArgs);
        assertFalse(saveResult.path("result").path("isError").asBoolean(false),
                "memory save failed: " + saveResult);
        Path memoryIndex = workDir.resolve(".kompile/memory/MEMORY.md");
        assertTrue(Files.exists(memoryIndex), "Project MEMORY.md must be created on disk");
        assertTrue(Files.readString(memoryIndex).contains("release-smoke-rule"));

        // Close session 1 (simulating Hermes session ending)
        deleteSession(session1);

        // 5. Session 2 (fresh Hermes session): recall the standing rule from Kompile
        String session2 = openStreamableSession();
        ObjectNode recallArgs = mapper.createObjectNode();
        recallArgs.put("action", "recall");
        recallArgs.put("query", "smoke tests release");
        JsonNode recallResult = callTool(session2, 4, "memory", recallArgs);
        assertFalse(recallResult.path("result").path("isError").asBoolean(false),
                "memory recall failed: " + recallResult);
        String recallText = recallResult.path("result").path("content").get(0).path("text").asText();
        assertTrue(recallText.contains("smoke tests"),
                "Fresh session should recall saved standing rule; got: " + recallText);

        // 6. Semantic memory (TF-IDF fallback with zero native load)
        ObjectNode semArgs = mapper.createObjectNode();
        semArgs.put("action", "search");
        semArgs.put("query", "release smoke tests");
        JsonNode semResult = callTool(session2, 5, "semantic_memory", semArgs);
        assertFalse(semResult.path("result").path("isError").asBoolean(false),
                "semantic_memory search failed: " + semResult);

        // 7. Ambient memory garden & transcript_search
        ObjectNode gardenArgs = mapper.createObjectNode();
        gardenArgs.put("action", "status");
        JsonNode gardenResult = callTool(session2, 6, "ambient_garden", gardenArgs);
        assertFalse(gardenResult.path("result").path("isError").asBoolean(false),
                "ambient_garden status failed: " + gardenResult);

        ObjectNode transcriptArgs = mapper.createObjectNode();
        transcriptArgs.put("action", "recent");
        JsonNode transcriptResult = callTool(session2, 7, "transcript_search", transcriptArgs);
        assertFalse(transcriptResult.path("result").path("isError").asBoolean(false),
                "transcript_search recent failed: " + transcriptResult);

        // 8. Non-secret integrations readiness check
        ObjectNode intArgs = mapper.createObjectNode();
        intArgs.put("action", "status");
        JsonNode intResult = callTool(session2, 8, "integrations", intArgs);
        assertFalse(intResult.path("result").path("isError").asBoolean(false),
                "integrations status failed: " + intResult);

        deleteSession(session2);
    }

    @Test
    void hermesLegacySseEndpointWorksWithRealWorkspaceEngine() throws Exception {
        server = McpHttpServer.forWorkspace(
                "127.0.0.1", 0, workDir, "minimal", "compact", null, null, TOKEN, 0, 0);
        server.start();

        HttpResponse<InputStream> sse = http.send(HttpRequest.newBuilder(URI.create(server.sseUrl()))
                        .header("Authorization", "Bearer " + TOKEN)
                        .header("Accept", "text/event-stream")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, sse.statusCode());

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(sse.body(), StandardCharsets.UTF_8))) {
            assertEquals("event: endpoint", reader.readLine());
            String dataLine = reader.readLine();
            reader.readLine();
            assertNotNull(dataLine);
            assertTrue(dataLine.startsWith("data: /message?sessionId="), dataLine);
            String messageUrl = server.baseUrl() + dataLine.substring("data: ".length()).trim();

            ObjectNode init = request(1, "initialize");
            init.putObject("params").put("protocolVersion", "2024-11-05");
            assertEquals(202, post(messageUrl, null, init).statusCode());

            assertEquals("event: message", reader.readLine());
            String respLine = reader.readLine();
            JsonNode rpc = mapper.readTree(respLine.substring("data: ".length()));
            assertEquals(1, rpc.path("id").asInt());
            assertEquals("kompile-cli", rpc.path("result").path("serverInfo").path("name").asText());
        }
    }

    @Test
    void documentedCliHelpExposesServeAndTopLevelPromptShorthand() {
        String rootHelp = new CommandLine(new MainCommand()).getUsageMessage();
        assertTrue(rootHelp.contains("-p, --prompt"), "Top-level help must document -p, --prompt");
        assertTrue(rootHelp.contains("serve"), "Top-level help must expose 'serve'");

        String serveHelp = new CommandLine(new ServeCommand()).getUsageMessage();
        for (String flag : List.of("--port", "--host", "--work-dir", "--profile", "--schema-level", "--token-env", "--detach")) {
            assertTrue(serveHelp.contains(flag), "kompile serve --help must document " + flag);
        }
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private String openStreamableSession() throws Exception {
        ObjectNode init = request(1, "initialize");
        init.putObject("params").put("protocolVersion", "2025-03-26");
        HttpResponse<String> initResp = post(server.mcpUrl(), null, init);
        assertEquals(200, initResp.statusCode());
        String sessionId = initResp.headers().firstValue(McpHttpServer.SESSION_HEADER).orElseThrow();
        assertEquals("2025-03-26", initResp.headers().firstValue(McpHttpServer.PROTOCOL_VERSION_HEADER).orElseThrow());

        ObjectNode initialized = mapper.createObjectNode();
        initialized.put("jsonrpc", "2.0");
        initialized.put("method", "notifications/initialized");
        assertEquals(202, post(server.mcpUrl(), sessionId, initialized).statusCode());
        return sessionId;
    }

    private JsonNode callTool(String sessionId, int id, String name, ObjectNode args) throws Exception {
        ObjectNode req = request(id, "tools/call");
        ObjectNode params = req.putObject("params");
        params.put("name", name);
        params.set("arguments", args);
        HttpResponse<String> resp = post(server.mcpUrl(), sessionId, req);
        assertEquals(200, resp.statusCode(), "tools/call " + name + " HTTP status");
        return mapper.readTree(resp.body());
    }

    private void deleteSession(String sessionId) throws Exception {
        HttpResponse<String> del = http.send(HttpRequest.newBuilder(URI.create(server.mcpUrl()))
                        .header("Authorization", "Bearer " + TOKEN)
                        .header(McpHttpServer.SESSION_HEADER, sessionId)
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, del.statusCode());
    }

    private HttpResponse<String> post(String url, String sessionId, JsonNode body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (sessionId != null) b.header(McpHttpServer.SESSION_HEADER, sessionId);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private ObjectNode request(int id, String method) {
        ObjectNode req = mapper.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        return req;
    }
}
