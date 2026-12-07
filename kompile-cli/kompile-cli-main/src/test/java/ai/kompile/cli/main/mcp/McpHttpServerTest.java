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
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStream;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** Standard MCP Streamable HTTP (2025-03-26 / 2025-06-18) and Legacy SSE (2024-11-05) server tests. */
@TemporaryUserHome
class McpHttpServerTest {

    @TempDir Path workDir;

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<FakeEngine> engines = new CopyOnWriteArrayList<>();
    private McpHttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
            server = null;
        }
    }

    @Test
    void streamableHttpLifecycleWorksEndToEnd() throws Exception {
        server = new McpHttpServer("127.0.0.1", 0, null, 0, 0, sink -> {
            FakeEngine e = new FakeEngine(sink);
            engines.add(e);
            return e;
        });
        server.start();

        // Initialize opens a session and returns Mcp-Session-Id + MCP-Protocol-Version.
        HttpResponse<String> init = post(server.mcpUrl(), null, null, "application/json", initialize(1, "2025-03-26"));
        assertEquals(200, init.statusCode());
        String sessionId = init.headers().firstValue(McpHttpServer.SESSION_HEADER).orElseThrow();
        assertEquals("2025-03-26", init.headers().firstValue(McpHttpServer.PROTOCOL_VERSION_HEADER).orElseThrow());
        assertEquals("2025-03-26", mapper.readTree(init.body()).path("result").path("protocolVersion").asText());

        // Missing/unknown session IDs are rejected with 400/404.
        assertEquals(400, post(server.mcpUrl(), null, null, "application/json", request(2, "ping")).statusCode());
        assertEquals(404, post(server.mcpUrl(), null, "bogus", "application/json", request(2, "ping")).statusCode());

        // Notification returns 202 Accepted.
        ObjectNode initialized = mapper.createObjectNode();
        initialized.put("jsonrpc", "2.0");
        initialized.put("method", "notifications/initialized");
        assertEquals(202, post(server.mcpUrl(), null, sessionId, "application/json", initialized).statusCode());

        // JSON tools/call when Accept is application/json only.
        HttpResponse<String> jsonCall = post(server.mcpUrl(), null, sessionId, "application/json", toolCall(3, "p1"));
        assertEquals(200, jsonCall.statusCode());
        assertTrue(jsonCall.headers().firstValue("Content-Type").orElse("").contains("application/json"));
        assertEquals("done", mapper.readTree(jsonCall.body()).path("result").path("content").get(0).path("text").asText());

        // SSE tools/call when Accept includes text/event-stream streams progress then result.
        HttpResponse<String> sseCall = post(server.mcpUrl(), null, sessionId,
                "application/json, text/event-stream", toolCall(4, "p2"));
        assertEquals(200, sseCall.statusCode());
        assertTrue(sseCall.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));
        List<JsonNode> events = parseSseData(sseCall.body());
        assertEquals(2, events.size(), "expected progress notification followed by final result");
        assertEquals("notifications/progress", events.get(0).path("method").asText());
        assertEquals(4, events.get(1).path("id").asInt());

        // DELETE closes session and engine.
        HttpResponse<String> del = http.send(HttpRequest.newBuilder(URI.create(server.mcpUrl()))
                        .header(McpHttpServer.SESSION_HEADER, sessionId)
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, del.statusCode());
        assertTrue(engines.get(0).closed.get());
        assertEquals(404, post(server.mcpUrl(), null, sessionId, "application/json", request(5, "ping")).statusCode());
    }

    @Test
    void legacySseEmitsEndpointAndDeliversJsonRpcResponses() throws Exception {
        server = new McpHttpServer("127.0.0.1", 0, null, 0, 0, sink -> {
            FakeEngine e = new FakeEngine(sink);
            engines.add(e);
            return e;
        });
        server.start();

        HttpResponse<InputStream> sse = http.send(HttpRequest.newBuilder(URI.create(server.sseUrl()))
                        .header("Accept", "text/event-stream")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, sse.statusCode());

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(sse.body(), StandardCharsets.UTF_8))) {
            String eventLine = reader.readLine();
            String dataLine = reader.readLine();
            reader.readLine(); // blank separator
            assertEquals("event: endpoint", eventLine);
            assertNotNull(dataLine);
            assertTrue(dataLine.startsWith("data: /message?sessionId="), dataLine);
            String messageUrl = server.baseUrl() + dataLine.substring("data: ".length()).trim();

            HttpResponse<String> postResp = post(messageUrl, null, null, "application/json", initialize(10, "2024-11-05"));
            assertEquals(202, postResp.statusCode());

            String msgEvent = reader.readLine();
            String msgData = reader.readLine();
            assertEquals("event: message", msgEvent);
            JsonNode rpc = mapper.readTree(msgData.substring("data: ".length()));
            assertEquals(10, rpc.path("id").asInt());
            assertEquals("2024-11-05", rpc.path("result").path("protocolVersion").asText());
        }
    }

    @Test
    void bearerAuthOriginGuardHealthAndMaxSessionsAreEnforced() throws Exception {
        server = new McpHttpServer("127.0.0.1", 0, "secret-token", 1, 0, sink -> {
            FakeEngine e = new FakeEngine(sink);
            engines.add(e);
            return e;
        });
        server.start();

        // Health is reachable without auth.
        HttpResponse<String> health = http.send(HttpRequest.newBuilder(URI.create(server.healthUrl())).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode());
        assertEquals("ok", mapper.readTree(health.body()).path("status").asText());

        // Missing or wrong Bearer token returns 401.
        assertEquals(401, post(server.mcpUrl(), null, null, "application/json", initialize(1, "2025-03-26")).statusCode());
        assertEquals(401, post(server.mcpUrl(), "wrong", null, "application/json", initialize(1, "2025-03-26")).statusCode());

        // Non-loopback Origin is refused with 403.
        HttpResponse<String> badOrigin = http.send(HttpRequest.newBuilder(URI.create(server.mcpUrl()))
                        .header("Authorization", "Bearer secret-token")
                        .header("Origin", "https://evil.example")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(initialize(1, "2025-03-26"))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, badOrigin.statusCode());

        // First session succeeds, second hits maxSessions=1 with 503.
        HttpResponse<String> first = post(server.mcpUrl(), "secret-token", null, "application/json", initialize(1, "2025-03-26"));
        assertEquals(200, first.statusCode());
        HttpResponse<String> second = post(server.mcpUrl(), "secret-token", null, "application/json", initialize(2, "2025-03-26"));
        assertEquals(503, second.statusCode());
    }

    @Test
    void realWorkspaceEngineServesToolsOverStreamableHttp() throws Exception {
        server = McpHttpServer.forWorkspace(
                "127.0.0.1", 0, workDir, "minimal", "compact", null, null, null, 0, 0);
        server.start();

        HttpResponse<String> init = post(server.mcpUrl(), null, null, "application/json", initialize(1, "2025-03-26"));
        assertEquals(200, init.statusCode());
        String sessionId = init.headers().firstValue(McpHttpServer.SESSION_HEADER).orElseThrow();
        JsonNode initJson = mapper.readTree(init.body());
        assertEquals("2025-03-26", initJson.path("result").path("protocolVersion").asText());
        assertEquals("kompile-cli", initJson.path("result").path("serverInfo").path("name").asText());

        ObjectNode initialized = mapper.createObjectNode();
        initialized.put("jsonrpc", "2.0");
        initialized.put("method", "notifications/initialized");
        assertEquals(202, post(server.mcpUrl(), null, sessionId, "application/json", initialized).statusCode());

        HttpResponse<String> listResp = post(server.mcpUrl(), null, sessionId, "application/json", request(2, "tools/list"));
        assertEquals(200, listResp.statusCode());
        JsonNode tools = mapper.readTree(listResp.body()).path("result").path("tools");
        assertTrue(tools.isArray() && tools.size() >= 4, "minimal profile should expose core read/search tools");

        HttpResponse<String> del = http.send(HttpRequest.newBuilder(URI.create(server.mcpUrl()))
                        .header(McpHttpServer.SESSION_HEADER, sessionId)
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, del.statusCode());
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private HttpResponse<String> post(String url, String token, String sessionId, String accept, JsonNode body)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .header("Accept", accept)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (sessionId != null) b.header(McpHttpServer.SESSION_HEADER, sessionId);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private ObjectNode initialize(int id, String version) {
        ObjectNode req = request(id, "initialize");
        req.putObject("params").put("protocolVersion", version);
        return req;
    }

    private ObjectNode toolCall(int id, String progressToken) {
        ObjectNode req = request(id, "tools/call");
        ObjectNode params = req.putObject("params");
        params.put("name", "echo");
        params.putObject("_meta").put("progressToken", progressToken);
        return req;
    }

    private ObjectNode request(int id, String method) {
        ObjectNode req = mapper.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        return req;
    }

    private List<JsonNode> parseSseData(String body) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        for (String line : body.split("\n")) {
            if (line.startsWith("data: ")) {
                out.add(mapper.readTree(line.substring("data: ".length())));
            }
        }
        return out;
    }

    private final class FakeEngine implements McpHttpSubagentHost.Engine {
        final McpStdioCommand.Outbound sink;
        final AtomicBoolean closed = new AtomicBoolean(false);

        FakeEngine(McpStdioCommand.Outbound sink) {
            this.sink = sink;
        }

        private void emit(JsonNode node) {
            try {
                sink.send(node);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        @Override
        public void dispatch(JsonNode message) {
            String method = message.path("method").asText("");
            JsonNode id = message.get("id");
            if (id == null || id.isNull()) return;
            if ("initialize".equals(method)) {
                ObjectNode resp = mapper.createObjectNode();
                resp.put("jsonrpc", "2.0");
                resp.set("id", id);
                resp.putObject("result")
                        .put("protocolVersion", message.path("params").path("protocolVersion").asText("2025-03-26"));
                emit(resp);
            } else if ("tools/call".equals(method)) {
                String token = message.path("params").path("_meta").path("progressToken").asText("");
                if (!token.isEmpty()) {
                    ObjectNode progress = mapper.createObjectNode();
                    progress.put("jsonrpc", "2.0");
                    progress.put("method", "notifications/progress");
                    progress.putObject("params").put("progressToken", token).put("progress", 1);
                    emit(progress);
                }
                ObjectNode resp = mapper.createObjectNode();
                resp.put("jsonrpc", "2.0");
                resp.set("id", id);
                resp.putObject("result").putArray("content").addObject()
                        .put("type", "text").put("text", "done");
                emit(resp);
            } else {
                ObjectNode resp = mapper.createObjectNode();
                resp.put("jsonrpc", "2.0");
                resp.set("id", id);
                resp.putObject("result");
                emit(resp);
            }
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }
}
