/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.common.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AcpClientSessionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void transportReturnsJsonRpcErrorForMalformedJsonAndInvalidFrame() throws Exception {
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut);
        PipedOutputStream serverOut = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverOut);

        try (AcpJsonRpcTransport server = new AcpJsonRpcTransport(
                MAPPER, serverIn, serverOut,
                (id, method, params) -> {
                    try {
                        serverOut.flush();
                    } catch (IOException ignored) {
                    }
                },
                null, null, true, "test-server");
             BufferedReader reader = new BufferedReader(new InputStreamReader(clientIn, StandardCharsets.UTF_8));
             OutputStreamWriter writer = new OutputStreamWriter(clientOut, StandardCharsets.UTF_8)) {
            server.start();

            // Malformed JSON must never be silently dropped
            writer.write("{not valid json\n");
            writer.flush();
            JsonNode err1 = MAPPER.readTree(reader.readLine());
            assertEquals(AcpProtocol.ERR_PARSE, err1.path("error").path("code").asInt());

            // Non-object JSON frame -> Invalid Request
            writer.write("[1,2,3]\n");
            writer.flush();
            JsonNode err2 = MAPPER.readTree(reader.readLine());
            assertEquals(AcpProtocol.ERR_INVALID_REQUEST, err2.path("error").path("code").asInt());

            // Object missing method/result/error -> Invalid Request
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":7}\n");
            writer.flush();
            JsonNode err3 = MAPPER.readTree(reader.readLine());
            assertEquals(7, err3.path("id").asInt());
            assertEquals(AcpProtocol.ERR_INVALID_REQUEST, err3.path("error").path("code").asInt());
        }
    }

    @Test
    void localHandlersEnforceWorkspaceRootsAndTruncateTerminalOutputSafely(@TempDir Path tempDir) throws Exception {
        Path workspace = tempDir.resolve("ws");
        Files.createDirectories(workspace);
        Path outside = tempDir.resolve("outside.txt");
        Files.writeString(outside, "secret", StandardCharsets.UTF_8);

        try (AcpClientHandlers.LocalHandlers handlers = new AcpClientHandlers.LocalHandlers(workspace, List.of())) {
            Path target = workspace.resolve("sub/hello.txt");
            handlers.writeTextFile("s1", target, "line1\nline2\nline3\nline4");
            assertEquals("line1\nline2\nline3\nline4", handlers.readTextFile("s1", target, null, null));
            assertEquals("line2\nline3", handlers.readTextFile("s1", target, 2, 2));

            // Path outside workspace must be rejected
            assertThrows(IOException.class, () -> handlers.readTextFile("s1", outside, null, null));
            assertThrows(IOException.class, () -> handlers.writeTextFile("s1", outside, "hack"));

            // Terminal create, wait, output (with UTF-8 safe byte truncation), release
            String termId = handlers.create("s1", "bash", List.of("-lc", "printf '0123456789abcdef'"),
                    Map.of(), workspace, 8);
            AcpClientHandlers.TerminalExitStatus status = handlers.waitForExit("s1", termId);
            assertEquals(0, status.exitCode());
            AcpClientHandlers.TerminalOutput out = handlers.output("s1", termId);
            assertTrue(out.exited());
            assertTrue(out.truncated());
            assertEquals("89abcdef", out.output());

            handlers.release("s1", termId);
            assertThrows(IOException.class, () -> handlers.output("s1", termId));
        }
    }

    @Test
    void genericClientFullProtocolRoundTripIncludingFsTerminalPermissionCancelAndPool(@TempDir Path tempDir)
            throws Exception {
        Path workspace = tempDir.resolve("project");
        Files.createDirectories(workspace);
        Path inputFile = workspace.resolve("input.txt");
        Files.writeString(inputFile, "alpha\nbeta\ngamma", StandardCharsets.UTF_8);

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");

        try (AcpClientHandlers.LocalHandlers local = new AcpClientHandlers.LocalHandlers(workspace, List.of());
             AcpClientSession client = new AcpClientSession()) {
            List<AcpClientHandlers.PermissionRequest> permRequests = new CopyOnWriteArrayList<>();
            AcpClientSession.Launch launch = new AcpClientSession.Launch(
                    javaBin,
                    List.of("-cp", classpath, EchoAcpAgentMain.class.getName()),
                    workspace,
                    Map.of(),
                    List.of(AcpProtocol.McpServerConfig.stdio("demo", "echo", List.of("hi"), Map.of())),
                    AcpProtocol.ClientCapabilities.ALL,
                    new AcpProtocol.ImplementationInfo("kompile-test", "Kompile Test Client", "1.0"),
                    req -> {
                        permRequests.add(req);
                        return AcpClientHandlers.PermissionDecision.select("allow-once");
                    },
                    local,
                    local,
                    null);

            String sid = client.open(launch, null);
            assertNotNull(sid);
            assertEquals("echo-acp-agent", client.agentInfo().name());
            assertTrue(client.agentCapabilities().loadSession());
            assertTrue(client.agentCapabilities().listSessions());
            assertEquals("code", client.currentModeId());
            assertFalse(client.configOptions().isEmpty());

            // Switch mode and config option
            client.setMode("plan");
            assertEquals("plan", client.currentModeId());
            List<AcpProtocol.ConfigOption> updated = client.setConfigOption("model", "model-b");
            assertEquals("model-b", updated.stream()
                    .filter(o -> "model".equals(o.id()))
                    .findFirst().orElseThrow().currentValue());

            // Run a prompt that exercises thought, tool_call, permission, fs read/write, terminal, plan, usage, and answer
            List<AcpEvent> events = new ArrayList<>();
            List<AcpSessionUpdate> updates = new ArrayList<>();
            AcpClientSession.TurnResult turn = client.prompt(
                    "exercise-all",
                    List.of(new AcpContent.TextResource(inputFile.toUri().toString(), "text/plain", "attached")),
                    events::add,
                    updates::add,
                    () -> false,
                    0L);

            assertEquals(AcpProtocol.STOP_END_TURN, turn.stopReason());
            assertTrue(turn.text().contains("beta"));
            assertTrue(turn.text().contains("TERMINAL_OK"));
            assertTrue(Files.exists(workspace.resolve("written-by-agent.txt")));
            assertEquals("written via fs/write_text_file",
                    Files.readString(workspace.resolve("written-by-agent.txt"), StandardCharsets.UTF_8));
            assertEquals(1, permRequests.size());
            assertTrue(events.stream().anyMatch(e -> e instanceof AcpEvent.Thought));
            assertTrue(events.stream().anyMatch(e -> e instanceof AcpEvent.ToolStarted));
            assertTrue(events.stream().anyMatch(e -> e instanceof AcpEvent.ToolFinished));
            assertTrue(events.stream().anyMatch(e -> e instanceof AcpEvent.TurnUsage));
            assertTrue(updates.stream().anyMatch(u -> u instanceof AcpSessionUpdate.PlanUpdated));
            assertTrue(updates.stream().anyMatch(u -> u instanceof AcpSessionUpdate.UsageUpdated));

            // List sessions
            AcpClientSession.SessionListPage page = client.listSessions(workspace, null);
            assertEquals(1, page.sessions().size());
            assertEquals(sid, page.sessions().get(0).sessionId());

            // Cancel a slow prompt without killing the server
            AtomicBoolean cancel = new AtomicBoolean(false);
            CountDownLatch started = new CountDownLatch(1);
            Thread cancelTrigger = new Thread(() -> {
                try {
                    if (started.await(5, TimeUnit.SECONDS)) {
                        cancel.set(true);
                    }
                } catch (InterruptedException ignored) {
                }
            });
            cancelTrigger.start();

            AcpClientSession.TurnFailedException cancelledEx = assertThrows(
                    AcpClientSession.TurnFailedException.class,
                    () -> client.prompt("slow-turn", List.of(),
                            ev -> {
                                if (ev instanceof AcpEvent.Text) started.countDown();
                            },
                            null, cancel::get, 0L));
            assertEquals(AcpClientSession.TurnFailedException.Kind.CANCELLED, cancelledEx.kind());
            assertTrue(client.isRunning());

            client.closeSession();
        }
    }

    /** Tiny ACP v1 agent subprocess used to verify full bidirectional protocol round-trips. */
    public static final class EchoAcpAgentMain {
        private static final ObjectMapper OM = new ObjectMapper();
        private static volatile String activeSessionId = "sess_echo_1";
        private static volatile Path activeCwd = Path.of(".").toAbsolutePath().normalize();
        private static volatile String activeMode = "code";
        private static volatile String activeModel = "model-a";
        private static final AtomicBoolean cancelFlag = new AtomicBoolean(false);

        public static void main(String[] args) throws Exception {
            AcpJsonRpcTransport transport = new AcpJsonRpcTransport(
                    OM, System.in, System.out,
                    (id, method, params) -> handle(id, method, params),
                    (method, params) -> {
                        if (AcpProtocol.METHOD_SESSION_CANCEL.equals(method)) {
                            cancelFlag.set(true);
                        }
                    },
                    null, true, "echo-acp");
            REF = transport;
            transport.start();
            transport.awaitCompletion();
        }

        private static volatile AcpJsonRpcTransport REF;

        private static void handle(JsonNode id, String method, JsonNode params) {
            try {
                switch (method) {
                    case AcpProtocol.METHOD_INITIALIZE -> {
                        ObjectNode res = OM.createObjectNode();
                        res.put("protocolVersion", 1);
                        res.set("agentCapabilities", new AcpProtocol.AgentCapabilities(
                                true, true, true, true, true, true, false, true, true, true).toJson(OM));
                        ObjectNode info = res.putObject("agentInfo");
                        info.put("name", "echo-acp-agent");
                        info.put("title", "Echo ACP Agent");
                        info.put("version", "1.0.0");
                        res.putArray("authMethods");
                        REF.sendResult(id, res);
                    }
                    case AcpProtocol.METHOD_SESSION_NEW -> {
                        String cwdStr = params.path("cwd").asText("");
                        if (!cwdStr.isBlank()) activeCwd = Path.of(cwdStr);
                        ObjectNode res = OM.createObjectNode();
                        res.put("sessionId", activeSessionId);
                        ObjectNode modes = res.putObject("modes");
                        modes.put("currentModeId", activeMode);
                        ArrayNode avail = modes.putArray("availableModes");
                        avail.add(new AcpProtocol.SessionMode("code", "Code", "Coding").toJson(OM));
                        avail.add(new AcpProtocol.SessionMode("plan", "Plan", "Planning").toJson(OM));
                        res.set("configOptions", configOptions());
                        REF.sendResult(id, res);
                    }
                    case AcpProtocol.METHOD_SESSION_SET_MODE -> {
                        activeMode = params.path("modeId").asText("code");
                        REF.sendResult(id, OM.createObjectNode());
                    }
                    case AcpProtocol.METHOD_SESSION_SET_CONFIG_OPTION -> {
                        if ("model".equals(params.path("configId").asText())) {
                            activeModel = params.path("value").asText(activeModel);
                        }
                        ObjectNode res = OM.createObjectNode();
                        res.set("configOptions", configOptions());
                        REF.sendResult(id, res);
                    }
                    case AcpProtocol.METHOD_SESSION_LIST -> {
                        ObjectNode res = OM.createObjectNode();
                        ArrayNode arr = res.putArray("sessions");
                        arr.add(new AcpProtocol.SessionInfo(activeSessionId, activeCwd.toString(),
                                "Echo Session", "2026-12-04T00:00:00Z").toJson(OM));
                        REF.sendResult(id, res);
                    }
                    case AcpProtocol.METHOD_SESSION_CLOSE -> REF.sendResult(id, OM.createObjectNode());
                    case AcpProtocol.METHOD_SESSION_PROMPT -> handlePrompt(id, params);
                    default -> REF.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "Unknown: " + method);
                }
            } catch (Exception e) {
                try {
                    REF.sendError(id, AcpProtocol.ERR_INTERNAL, e.getMessage());
                } catch (IOException ignored) {
                }
            }
        }

        private static ArrayNode configOptions() {
            ArrayNode arr = OM.createArrayNode();
            arr.add(new AcpProtocol.ConfigOption("model", "Model", null, "model", "select", activeModel,
                    List.of(new AcpProtocol.ConfigOptionValue("model-a", "Model A", null),
                            new AcpProtocol.ConfigOptionValue("model-b", "Model B", null))).toJson(OM));
            return arr;
        }

        private static void handlePrompt(JsonNode id, JsonNode params) throws Exception {
            cancelFlag.set(false);
            String sid = params.path("sessionId").asText(activeSessionId);
            String promptText = params.path("prompt").path(0).path("text").asText("");
            if ("slow-turn".equals(promptText)) {
                sendText(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK, "working...");
                long deadline = System.currentTimeMillis() + 10_000L;
                while (!cancelFlag.get() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25);
                }
                ObjectNode res = OM.createObjectNode();
                res.put("stopReason", cancelFlag.get() ? AcpProtocol.STOP_CANCELLED : AcpProtocol.STOP_END_TURN);
                REF.sendResult(id, res);
                return;
            }

            // Thought + plan + tool call + permission + client fs + client terminal + usage + answer
            sendText(sid, AcpProtocol.UPDATE_AGENT_THOUGHT_CHUNK, "planning work");

            ObjectNode plan = OM.createObjectNode();
            plan.put("sessionUpdate", AcpProtocol.UPDATE_PLAN);
            ArrayNode entries = plan.putArray("entries");
            entries.add(new AcpProtocol.PlanEntry("Read file and run check", "high", "in_progress").toJson(OM));
            sendUpdate(sid, plan);

            ObjectNode tc = OM.createObjectNode();
            tc.put("sessionUpdate", AcpProtocol.UPDATE_TOOL_CALL);
            tc.put("toolCallId", "tc_1");
            tc.put("name", "read");
            tc.put("title", "Read input.txt");
            tc.put("kind", AcpProtocol.TOOL_KIND_READ);
            tc.put("status", AcpProtocol.TOOL_STATUS_IN_PROGRESS);
            sendUpdate(sid, tc);

            // Request permission from client
            ObjectNode permParams = OM.createObjectNode();
            permParams.put("sessionId", sid);
            permParams.putObject("toolCall").put("toolCallId", "tc_1");
            ArrayNode opts = permParams.putArray("options");
            opts.add(new AcpProtocol.PermissionOption("allow-once", "Allow once", AcpProtocol.PERM_ALLOW_ONCE).toJson(OM));
            REF.sendRequest(AcpProtocol.METHOD_SESSION_REQUEST_PERMISSION, permParams, 5_000L);

            // Call client fs/read_text_file and fs/write_text_file
            ObjectNode readParams = OM.createObjectNode();
            readParams.put("sessionId", sid);
            readParams.put("path", activeCwd.resolve("input.txt").toString());
            readParams.put("line", 2);
            readParams.put("limit", 1);
            JsonNode readRes = REF.sendRequest(AcpProtocol.METHOD_FS_READ_TEXT_FILE, readParams, 5_000L);
            String line2 = readRes.path("content").asText("");

            ObjectNode writeParams = OM.createObjectNode();
            writeParams.put("sessionId", sid);
            writeParams.put("path", activeCwd.resolve("written-by-agent.txt").toString());
            writeParams.put("content", "written via fs/write_text_file");
            REF.sendRequest(AcpProtocol.METHOD_FS_WRITE_TEXT_FILE, writeParams, 5_000L);

            // Call client terminal/*
            ObjectNode termCreate = OM.createObjectNode();
            termCreate.put("sessionId", sid);
            termCreate.put("command", "bash");
            termCreate.putArray("args").add("-lc").add("echo TERMINAL_OK");
            termCreate.put("cwd", activeCwd.toString());
            JsonNode termRes = REF.sendRequest(AcpProtocol.METHOD_TERMINAL_CREATE, termCreate, 5_000L);
            String termId = termRes.path("terminalId").asText();

            ObjectNode termRef = OM.createObjectNode();
            termRef.put("sessionId", sid);
            termRef.put("terminalId", termId);
            REF.sendRequest(AcpProtocol.METHOD_TERMINAL_WAIT_FOR_EXIT, termRef, 5_000L);
            JsonNode termOut = REF.sendRequest(AcpProtocol.METHOD_TERMINAL_OUTPUT, termRef, 5_000L);
            String termText = termOut.path("output").asText("").trim();
            REF.sendRequest(AcpProtocol.METHOD_TERMINAL_RELEASE, termRef, 5_000L);

            ObjectNode tcDone = OM.createObjectNode();
            tcDone.put("sessionUpdate", AcpProtocol.UPDATE_TOOL_CALL_UPDATE);
            tcDone.put("toolCallId", "tc_1");
            tcDone.put("status", AcpProtocol.TOOL_STATUS_COMPLETED);
            tcDone.put("rawOutput", line2);
            sendUpdate(sid, tcDone);

            ObjectNode usageUp = OM.createObjectNode();
            usageUp.put("sessionUpdate", AcpProtocol.UPDATE_USAGE);
            usageUp.put("used", 1200);
            usageUp.put("size", 200000);
            sendUpdate(sid, usageUp);

            sendText(sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK, "Read=" + line2 + " Term=" + termText);

            ObjectNode res = OM.createObjectNode();
            res.put("stopReason", AcpProtocol.STOP_END_TURN);
            ObjectNode u = res.putObject("usage");
            u.put("inputTokens", 100);
            u.put("outputTokens", 42);
            REF.sendResult(id, res);
        }

        private static void sendText(String sid, String kind, String text) throws IOException {
            ObjectNode update = OM.createObjectNode();
            update.put("sessionUpdate", kind);
            ObjectNode c = update.putObject("content");
            c.put("type", "text");
            c.put("text", text);
            sendUpdate(sid, update);
        }

        private static void sendUpdate(String sid, ObjectNode update) throws IOException {
            ObjectNode p = OM.createObjectNode();
            p.put("sessionId", sid);
            p.set("update", update);
            REF.sendNotification(AcpProtocol.METHOD_SESSION_UPDATE, p);
        }
    }
}
