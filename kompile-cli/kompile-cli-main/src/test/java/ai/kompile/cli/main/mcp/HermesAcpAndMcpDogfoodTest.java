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

import ai.kompile.cli.common.agent.acp.AcpClientSession;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.MainCommand;
import ai.kompile.cli.main.chat.config.AcpAgentPresets;
import ai.kompile.cli.main.chat.config.AcpCliClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real-subprocess dogfood suite exercising the documented Hermes / external-harness
 * memory-layer commands against live Kompile CLI OS processes:
 * <ol>
 *   <li>{@code kompile --help}, {@code kompile serve --help}, {@code kompile acp --help}, {@code kompile -p}</li>
 *   <li>Live {@code kompile serve --port <p> --work-dir <dir> --token-env KOMPILE_MCP_TOKEN} (Streamable HTTP + Legacy SSE)</li>
 *   <li>Live {@code kompile mcp-stdio --work-dir <dir> --schema-level=compact} recalling memory written via HTTP</li>
 *   <li>Live {@code kompile acp --working-dir <dir>} mounting the live {@code kompile serve} HTTP MCP server via ACP {@code session/new}</li>
 *   <li>Live {@code AcpCliClient} + {@code hermes} preset injecting Kompile MCP (stdio & HTTP) over real ACP stdio</li>
 * </ol>
 */
class HermesAcpAndMcpDogfoodTest {

    private static final String TOKEN = "dogfood-bearer-token-9876";

    @TempDir Path tempRoot;

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @Test
    void realSubprocessDogfoodOfServeMcpStdioAcpAndTopLevelPrompt() throws Exception {
        Path fakeHome = Files.createDirectories(tempRoot.resolve("home"));
        Path workDir = Files.createDirectories(tempRoot.resolve("project"));

        // Seed realistic third-party harness memories (Hermes, Claude, Codex, Antigravity)
        Path hermesMem = Files.createDirectories(fakeHome.resolve(".hermes/memories"));
        Files.writeString(hermesMem.resolve("MEMORY.md"), "Hermes note: deploy canary before production\n");
        Files.writeString(hermesMem.resolve("USER.md"), "User prefers short actionable checklists\n");
        Path codexMem = Files.createDirectories(fakeHome.resolve(".codex/memories"));
        Files.writeString(codexMem.resolve("memory_summary.md"), "Codex note: always run release contracts\n");
        Path agyKi = Files.createDirectories(fakeHome.resolve(".gemini/antigravity-cli/knowledge"));
        Files.writeString(agyKi.resolve("runtime.md"), "Antigravity KI: local-runtime uses -compile classifier\n");
        String claudeKey = workDir.toAbsolutePath().normalize().toString().replaceAll("[^A-Za-z0-9]", "-");
        Path claudeMem = Files.createDirectories(fakeHome.resolve(".claude/projects/" + claudeKey + "/memory"));
        Files.writeString(claudeMem.resolve("MEMORY.md"), "Claude note: never bypass enforcer hooks\n");

        // ── 1. Real CLI subprocess help & top-level -p validation ──────────
        ProcessResult serveHelp = runCli(fakeHome, workDir, Map.of(), "serve", "--help");
        assertEquals(0, serveHelp.exitCode, serveHelp.output);
        assertTrue(serveHelp.output.contains("--port"), serveHelp.output);
        assertTrue(serveHelp.output.contains("--token-env"), serveHelp.output);

        ProcessResult acpHelp = runCli(fakeHome, workDir, Map.of(), "acp", "--help");
        assertEquals(0, acpHelp.exitCode, acpHelp.output);
        assertTrue(acpHelp.output.contains("--working-dir"), acpHelp.output);

        ProcessResult promptValidation = runCli(fakeHome, workDir, Map.of(), "-p", "hello", "-q", "--json");
        assertEquals(2, promptValidation.exitCode, promptValidation.output);
        assertTrue(promptValidation.output.contains("--quiet and --json cannot be combined"), promptValidation.output);

        // ── 2. Real OS process: `kompile serve --port <port> --token-env` ──
        int port = freePort();
        Process serveProc = startCli(fakeHome, workDir, Map.of("KOMPILE_MCP_TOKEN", TOKEN),
                "serve", "--port", String.valueOf(port),
                "--host", "127.0.0.1",
                "--work-dir", workDir.toString(),
                "--profile", "full",
                "--schema-level", "compact",
                "--token-env", "KOMPILE_MCP_TOKEN");
        try {
            String baseUrl = "http://127.0.0.1:" + port;
            waitForHealth(baseUrl + "/health", serveProc);

            // Streamable HTTP session 1: initialize -> tools/list -> memory save -> DELETE
            String s1 = openStreamableSession(baseUrl + "/mcp");
            HttpResponse<String> listResp = post(baseUrl + "/mcp", s1, rpc(2, "tools/list"));
            assertEquals(200, listResp.statusCode());
            Set<String> tools = new HashSet<>();
            for (JsonNode t : mapper.readTree(listResp.body()).path("result").path("tools")) {
                tools.add(t.path("name").asText());
            }
            for (String expected : List.of("memory", "semantic_memory", "ambient_garden",
                    "transcript_search", "file_note", "incident", "fetch_result",
                    "fetch_result_batch", "integrations", "sources", "peer")) {
                assertTrue(tools.contains(expected), "Missing tool in live kompile serve: " + expected);
            }

            ObjectNode saveArgs = mapper.createObjectNode();
            saveArgs.put("action", "save");
            saveArgs.put("scope", "project");
            saveArgs.put("name", "dogfood-acp-rule");
            saveArgs.put("description", "Always dogfood real CLI processes before shipping docs");
            saveArgs.put("memoryType", "feedback");
            saveArgs.put("content", "Always dogfood real CLI processes before shipping docs.");
            JsonNode saveResp = callTool(baseUrl + "/mcp", s1, 3, "memory", saveArgs);
            assertFalse(saveResp.path("result").path("isError").asBoolean(false), "save failed: " + saveResp);
            assertTrue(Files.exists(workDir.resolve(".kompile/memory/MEMORY.md")));
            deleteStreamableSession(baseUrl + "/mcp", s1);

            // Streamable HTTP session 2: fresh session recalls the saved rule + runs other tools
            String s2 = openStreamableSession(baseUrl + "/mcp");
            ObjectNode recallArgs = mapper.createObjectNode();
            recallArgs.put("action", "recall");
            recallArgs.put("query", "dogfood real CLI processes");
            JsonNode recallResp = callTool(baseUrl + "/mcp", s2, 4, "memory", recallArgs);
            assertFalse(recallResp.path("result").path("isError").asBoolean(false));
            assertTrue(recallResp.path("result").path("content").get(0).path("text").asText()
                    .contains("dogfood"), "Fresh HTTP session must recall saved memory: " + recallResp);

            JsonNode intResp = callTool(baseUrl + "/mcp", s2, 5, "integrations",
                    mapper.createObjectNode().put("action", "status"));
            assertFalse(intResp.path("result").path("isError").asBoolean(false), "integrations failed: " + intResp);

            // Live 3rd-party harness memory discovery, read, and import over HTTP MCP
            JsonNode discResp = callTool(baseUrl + "/mcp", s2, 6, "memory",
                    mapper.createObjectNode().put("action", "discover_harnesses"));
            assertFalse(discResp.path("result").path("isError").asBoolean(false), "discover_harnesses failed: " + discResp);
            String discText = discResp.path("result").path("content").get(0).path("text").asText();
            assertTrue(discText.contains("Hermes Agent (`hermes`)"), discText);
            assertTrue(discText.contains("Claude Code (`claude-code`)"), discText);
            assertTrue(discText.contains("Codex (`codex`)"), discText);
            assertTrue(discText.contains("Antigravity (agy) (`agy`)"), discText);

            JsonNode readHermesResp = callTool(baseUrl + "/mcp", s2, 7, "memory",
                    mapper.createObjectNode()
                            .put("action", "read_harness")
                            .put("harness", "hermes")
                            .put("file", "MEMORY.md"));
            assertFalse(readHermesResp.path("result").path("isError").asBoolean(false), "read_harness failed: " + readHermesResp);
            assertTrue(readHermesResp.path("result").path("content").get(0).path("text").asText()
                    .contains("deploy canary before production"));

            JsonNode importAgyResp = callTool(baseUrl + "/mcp", s2, 8, "memory",
                    mapper.createObjectNode()
                            .put("action", "import_harness")
                            .put("harness", "antigravity")
                            .put("file", "runtime.md")
                            .put("scope", "project"));
            assertFalse(importAgyResp.path("result").path("isError").asBoolean(false), "import_harness failed: " + importAgyResp);
            deleteStreamableSession(baseUrl + "/mcp", s2);

            // Legacy SSE (2024-11-05) against the same live kompile serve process
            HttpResponse<InputStream> sse = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/sse"))
                            .header("Authorization", "Bearer " + TOKEN)
                            .header("Accept", "text/event-stream")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, sse.statusCode());
            try (BufferedReader r = new BufferedReader(new InputStreamReader(sse.body(), StandardCharsets.UTF_8))) {
                assertEquals("event: endpoint", r.readLine());
                String dataLine = r.readLine();
                r.readLine();
                assertNotNull(dataLine);
                String msgUrl = baseUrl + dataLine.substring("data: ".length()).trim();
                ObjectNode init = rpc(9, "initialize");
                init.putObject("params").put("protocolVersion", "2024-11-05");
                assertEquals(202, post(msgUrl, null, init).statusCode());
                assertEquals("event: message", r.readLine());
                JsonNode rpcResp = mapper.readTree(r.readLine().substring("data: ".length()));
                assertEquals(9, rpcResp.path("id").asInt());
                assertEquals("kompile-cli", rpcResp.path("result").path("serverInfo").path("name").asText());
            }

            // ── 3. Real OS process: `kompile mcp-stdio` recalls HTTP-saved memory ──
            Process stdioProc = startCli(fakeHome, workDir, Map.of(),
                    "mcp-stdio", "--work-dir", workDir.toString(), "--schema-level=compact");
            try (BufferedWriter toStdio = new BufferedWriter(new OutputStreamWriter(stdioProc.getOutputStream(), StandardCharsets.UTF_8));
                 BufferedReader fromStdio = new BufferedReader(new InputStreamReader(stdioProc.getInputStream(), StandardCharsets.UTF_8))) {
                ObjectNode init = rpc(1, "initialize");
                init.putObject("params").put("protocolVersion", "2025-03-26");
                writeLine(toStdio, init);
                JsonNode initReply = readResponseById(fromStdio, 1);
                assertEquals("2025-03-26", initReply.path("result").path("protocolVersion").asText());

                ObjectNode initialized = mapper.createObjectNode();
                initialized.put("jsonrpc", "2.0");
                initialized.put("method", "notifications/initialized");
                writeLine(toStdio, initialized);

                ObjectNode callReq = rpc(2, "tools/call");
                callReq.putObject("params").put("name", "memory").set("arguments", recallArgs);
                writeLine(toStdio, callReq);
                JsonNode stdioRecall = readResponseById(fromStdio, 2);
                assertFalse(stdioRecall.path("result").path("isError").asBoolean(false));
                assertTrue(stdioRecall.path("result").path("content").get(0).path("text").asText()
                        .contains("dogfood"), "Live mcp-stdio must recall memory saved via kompile serve: " + stdioRecall);
            } finally {
                destroyQuietly(stdioProc);
            }

            // ── 4. Real OS process: `kompile acp` mounting live `kompile serve` via session/new mcpServers ──
            Process acpProc = startCli(fakeHome, workDir, Map.of("OPENAI_API_KEY", "sk-dogfood-dummy"),
                    "acp", "--working-dir", workDir.toString(),
                    "--provider", "openai", "--model", "gpt-5.4",
                    "--dangerously-skip-permissions");
            try (BufferedWriter toAcp = new BufferedWriter(new OutputStreamWriter(acpProc.getOutputStream(), StandardCharsets.UTF_8));
                 BufferedReader fromAcp = new BufferedReader(new InputStreamReader(acpProc.getInputStream(), StandardCharsets.UTF_8))) {
                ObjectNode acpInit = rpc(1, "initialize");
                acpInit.putObject("params").put("protocolVersion", 1);
                writeLine(toAcp, acpInit);
                JsonNode acpInitReply = readResponseById(fromAcp, 1);
                assertEquals(1, acpInitReply.path("result").path("protocolVersion").asInt(),
                        "kompile acp initialize failed: " + acpInitReply);
                assertTrue(acpInitReply.path("result").path("agentCapabilities").path("mcpCapabilities").path("http").asBoolean(),
                        "kompile acp must advertise HTTP MCP capability");

                ObjectNode sessionNew = rpc(2, "session/new");
                ObjectNode snParams = sessionNew.putObject("params");
                snParams.put("cwd", workDir.toString());
                ArrayNode mcps = snParams.putArray("mcpServers");
                ObjectNode remoteMcp = mcps.addObject();
                remoteMcp.put("name", "kompile_remote");
                remoteMcp.put("type", "http");
                remoteMcp.put("url", baseUrl + "/mcp");
                ArrayNode hdrs = remoteMcp.putArray("headers");
                hdrs.addObject().put("name", "Authorization").put("value", "Bearer " + TOKEN);
                writeLine(toAcp, sessionNew);

                JsonNode snReply = readResponseById(fromAcp, 2);
                String acpSessionId = snReply.path("result").path("sessionId").asText("");
                assertFalse(acpSessionId.isBlank(), "kompile acp session/new must return sessionId: " + snReply);

                // Verify our live kompile serve process actually accepted the session opened by kompile acp!
                HttpResponse<String> healthDuringAcp = http.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + "/health")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertTrue(mapper.readTree(healthDuringAcp.body()).path("activeSessions").asInt() >= 1,
                        "Live kompile serve should hold an active MCP session opened by live kompile acp");

                ObjectNode listSessions = rpc(3, "session/list");
                listSessions.putObject("params").put("cwd", workDir.toString());
                writeLine(toAcp, listSessions);
                JsonNode listReply = readResponseById(fromAcp, 3);
                assertTrue(listReply.path("result").path("sessions").toString().contains(acpSessionId),
                        "session/list must include the active ACP session");

                ObjectNode closeSession = rpc(4, "session/close");
                closeSession.putObject("params").put("sessionId", acpSessionId);
                writeLine(toAcp, closeSession);
                JsonNode closeReply = readResponseById(fromAcp, 4);
                assertFalse(closeReply.has("error"), "session/close failed: " + closeReply);
            } finally {
                destroyQuietly(acpProc);
            }
        } finally {
            destroyQuietly(serveProc);
        }
    }

    @Test
    void acpCliClientHermesPresetAndAutomaticKompileMcpInjectionWorkOverRealAcpSubprocess() throws Exception {
        // 1. Built-in 'hermes' ACP preset is registered
        AcpAgentPresets.Preset hermes = AcpAgentPresets.find("hermes");
        assertNotNull(hermes, "Built-in 'hermes' ACP preset must be registered");
        assertEquals("hermes", hermes.command());
        assertEquals(List.of("acp"), hermes.args());

        // 2. Real ACP subprocess (bash script speaking ACP v1) receives Kompile MCP automatically
        Path fakeAgent = tempRoot.resolve("fake-hermes-acp.sh");
        Files.writeString(fakeAgent, """
                #!/usr/bin/env bash
                log="$FAKE_ACP_LOG"
                while IFS= read -r line; do
                  id=""; method=""
                  [[ $line =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"method\\":\\"([^\\"]+)\\" ]] && method="${BASH_REMATCH[1]}"
                  case "$method" in
                    initialize)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"protocolVersion":1,"agentInfo":{"name":"Fake Hermes ACP"},"agentCapabilities":{"mcpCapabilities":{"http":true,"sse":true}}}}' ;;
                    session/new)
                      echo "SESSIONNEW $line" >> "$log"
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"sessionId":"hermes-s1"}}' ;;
                  esac
                done
                """);
        assertTrue(fakeAgent.toFile().setExecutable(true));

        Path workDir = Files.createDirectories(tempRoot.resolve("acp-work"));

        // 2a. Default stdio Kompile MCP injection
        Path stdioLog = tempRoot.resolve("acp-stdio.log");
        System.clearProperty(AcpCliClient.ACP_MCP_URL_PROP);
        System.clearProperty(AcpCliClient.ACP_MCP_TOKEN_PROP);
        System.clearProperty(AcpCliClient.ACP_MCP_DISABLE_PROP);
        try (AcpCliClient client = new AcpCliClient(workDir)) {
            client.setCommand(fakeAgent.toString(), List.of());
            client.setEnvironment(Map.of("FAKE_ACP_LOG", stdioLog.toString()));
            client.ensureConnected();
            String logged = Files.readString(stdioLog);
            assertTrue(logged.contains("\"name\":\"kompile\""), "Expected Kompile MCP entry in session/new: " + logged);
            assertTrue(logged.contains("mcp-stdio"), "Expected default stdio mcp-stdio entry: " + logged);
            assertTrue(logged.contains(workDir.toAbsolutePath().normalize().toString()),
                    "Expected --work-dir pointing at workspace: " + logged);
        }

        // 2b. HTTP Kompile MCP injection via kompile.acp.mcpUrl + kompile.acp.mcpToken
        Path httpLog = tempRoot.resolve("acp-http.log");
        System.setProperty(AcpCliClient.ACP_MCP_URL_PROP, "http://127.0.0.1:8787/mcp");
        System.setProperty(AcpCliClient.ACP_MCP_TOKEN_PROP, TOKEN);
        try (AcpCliClient client = new AcpCliClient(workDir)) {
            client.setCommand(fakeAgent.toString(), List.of());
            client.setEnvironment(Map.of("FAKE_ACP_LOG", httpLog.toString()));
            client.ensureConnected();
            String logged = Files.readString(httpLog);
            assertTrue(logged.contains("\"type\":\"http\""), "Expected HTTP MCP transport in session/new: " + logged);
            assertTrue(logged.contains("http://127.0.0.1:8787/mcp"), "Expected HTTP MCP URL: " + logged);
            assertTrue(logged.contains("Bearer " + TOKEN), "Expected Bearer Authorization header: " + logged);
        } finally {
            System.clearProperty(AcpCliClient.ACP_MCP_URL_PROP);
            System.clearProperty(AcpCliClient.ACP_MCP_TOKEN_PROP);
        }

        // 2c. Opt-out via kompile.acp.mcpDisable=true
        Path disabledLog = tempRoot.resolve("acp-disabled.log");
        System.setProperty(AcpCliClient.ACP_MCP_DISABLE_PROP, "true");
        try (AcpCliClient client = new AcpCliClient(workDir)) {
            client.setCommand(fakeAgent.toString(), List.of());
            client.setEnvironment(Map.of("FAKE_ACP_LOG", disabledLog.toString()));
            client.ensureConnected();
            String logged = Files.readString(disabledLog);
            assertTrue(logged.contains("\"mcpServers\":[]"), "Expected empty mcpServers when disabled: " + logged);
        } finally {
            System.clearProperty(AcpCliClient.ACP_MCP_DISABLE_PROP);
        }
    }

    // ── Subprocess & wire helpers ───────────────────────────────────────────

    private Process startCli(Path fakeHome, Path workDir, Map<String, String> extraEnv, String... cliArgs)
            throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add("-Duser.home=" + fakeHome.toAbsolutePath().normalize());
        cmd.add("-Dkompile.update.check=false");

        Path shadedJar = Path.of("target/kompile-cli-main-0.1.0-SNAPSHOT-shaded.jar").toAbsolutePath().normalize();
        if (Files.isRegularFile(shadedJar)) {
            cmd.add("-jar");
            cmd.add(shadedJar.toString());
        } else {
            cmd.add("-cp");
            cmd.add(System.getProperty("java.class.path"));
            cmd.add(MainCommand.class.getName());
        }
        cmd.addAll(List.of(cliArgs));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir.toFile());
        pb.environment().put("HOME", fakeHome.toAbsolutePath().normalize().toString());
        pb.environment().putAll(extraEnv);
        return pb.start();
    }

    private record ProcessResult(int exitCode, String output) {}

    private ProcessResult runCli(Path fakeHome, Path workDir, Map<String, String> extraEnv, String... cliArgs)
            throws Exception {
        Process p = startCli(fakeHome, workDir, extraEnv, cliArgs);
        p.getOutputStream().close();
        String stdout = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "CLI subprocess timed out");
        return new ProcessResult(p.exitValue(), stdout + "\n" + stderr);
    }

    private void waitForHealth(String url, Process proc) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive()) {
                String err = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
                fail("kompile serve exited prematurely (" + proc.exitValue() + "): " + err);
            }
            try {
                HttpResponse<String> r = http.send(
                        HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(2)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200) return;
            } catch (Exception ignored) {
            }
            Thread.sleep(150);
        }
        fail("Timed out waiting for live kompile serve health at " + url);
    }

    private String openStreamableSession(String url) throws Exception {
        ObjectNode init = rpc(1, "initialize");
        init.putObject("params").put("protocolVersion", "2025-03-26");
        HttpResponse<String> resp = post(url, null, init);
        assertEquals(200, resp.statusCode(), resp.body());
        String sid = resp.headers().firstValue(McpHttpServer.SESSION_HEADER).orElseThrow();
        ObjectNode initialized = mapper.createObjectNode();
        initialized.put("jsonrpc", "2.0");
        initialized.put("method", "notifications/initialized");
        assertEquals(202, post(url, sid, initialized).statusCode());
        return sid;
    }

    private JsonNode callTool(String url, String sid, int id, String name, ObjectNode args) throws Exception {
        ObjectNode req = rpc(id, "tools/call");
        ObjectNode params = req.putObject("params");
        params.put("name", name);
        params.set("arguments", args);
        HttpResponse<String> resp = post(url, sid, req);
        assertEquals(200, resp.statusCode(), resp.body());
        return mapper.readTree(resp.body());
    }

    private void deleteStreamableSession(String url, String sid) throws Exception {
        HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(url))
                        .header("Authorization", "Bearer " + TOKEN)
                        .header(McpHttpServer.SESSION_HEADER, sid)
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, resp.statusCode());
    }

    private HttpResponse<String> post(String url, String sid, JsonNode body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (sid != null) b.header(McpHttpServer.SESSION_HEADER, sid);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private ObjectNode rpc(int id, String method) {
        ObjectNode req = mapper.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        return req;
    }

    private void writeLine(BufferedWriter out, JsonNode msg) throws IOException {
        out.write(mapper.writeValueAsString(msg));
        out.write('\n');
        out.flush();
    }

    private JsonNode readResponseById(BufferedReader in, int expectedId) throws IOException {
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) continue;
            JsonNode node = mapper.readTree(line);
            if (node.has("id") && node.get("id").asInt(-1) == expectedId) {
                return node;
            }
        }
        throw new IOException("EOF before receiving JSON-RPC response id=" + expectedId);
    }

    private static int freePort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    private static void destroyQuietly(Process p) {
        if (p == null) return;
        p.destroy();
        try {
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        }
    }
}
