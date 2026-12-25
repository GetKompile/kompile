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
package ai.kompile.cli.main.chat.acp;

import ai.kompile.cli.common.agent.acp.AcpClientHandlers;
import ai.kompile.cli.common.agent.acp.AcpJsonRpcTransport;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.main.MainCommand;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.config.AcpAgentPresets;
import ai.kompile.cli.main.chat.config.AcpChatProvider;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatProvider;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.BashTool;
import ai.kompile.cli.main.chat.tools.EditTool;
import ai.kompile.cli.main.chat.tools.ReadTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.WriteTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KompileAcpServerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void acpServerFullLifecycleStreamingCancelSlashCommandsAndLoadReplay(@TempDir Path tempDir) throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Path kompileHome = tempDir.resolve("kompile-home");
        Files.createDirectories(workspace);
        Files.createDirectories(kompileHome);

        // Seed a persisted session on disk so session/load & session/resume can restore and replay it.
        String persistedId = "persisted-acp-session-1";
        ChatHistory seedHistory = new ChatHistory(persistedId, kompileHome);
        seedHistory.open("acp://local", "coder", false, workspace);
        seedHistory.logUserMessage("Earlier user question");
        seedHistory.logAgentResponse("coder", "Earlier assistant answer", 120L);
        seedHistory.close();

        PipedOutputStream clientToServer = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServer);
        PipedOutputStream serverToClient = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClient);

        List<JsonNode> notifications = new CopyOnWriteArrayList<>();
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch commandsSeen = new CountDownLatch(1);

        KompileAcpServer.Options opts = new KompileAcpServer.Options(
                workspace, "coder", "test-model", null, null, null,
                false, true, true, kompileHome);

        try (KompileAcpServer server = new KompileAcpServer(serverIn, serverToClient, opts,
                (sid, cwd, mcps, transport, caps, options) -> new StubManagedSession(sid, cwd, slowStarted));
             AcpJsonRpcTransport client = new AcpJsonRpcTransport(
                     MAPPER, clientIn, clientToServer,
                     (id, method, params) -> {
                         try {
                             clientToServer.flush();
                         } catch (IOException ignored) {
                         }
                     },
                     (method, params) -> {
                         ObjectNode note = MAPPER.createObjectNode();
                         note.put("method", method);
                         note.set("params", params);
                         notifications.add(note);
                         if (AcpProtocol.UPDATE_AVAILABLE_COMMANDS.equals(
                                 params.path("update").path("sessionUpdate").asText())) {
                             commandsSeen.countDown();
                         }
                     },
                     null, false, "test-acp-client")) {
            server.start();
            client.start();

            // 1. initialize
            ObjectNode initParams = MAPPER.createObjectNode();
            initParams.put("protocolVersion", 1);
            initParams.set("clientCapabilities", AcpProtocol.ClientCapabilities.ALL.toJson(MAPPER));
            initParams.putObject("clientInfo").put("name", "zed-test").put("version", "0.1");
            JsonNode initRes = client.sendRequest(AcpProtocol.METHOD_INITIALIZE, initParams, 5_000L);
            assertEquals(1, initRes.path("protocolVersion").asInt());
            assertEquals("kompile", initRes.path("agentInfo").path("name").asText());
            assertTrue(initRes.path("agentCapabilities").path("loadSession").asBoolean());
            assertTrue(initRes.path("agentCapabilities").path("sessionCapabilities").has("list"));
            assertTrue(initRes.path("agentCapabilities").path("sessionCapabilities").has("resume"));
            assertTrue(initRes.path("agentCapabilities").path("promptCapabilities").path("image").asBoolean());
            assertTrue(server.negotiatedClientCapabilities().fsReadTextFile());
            assertTrue(server.negotiatedClientCapabilities().terminal());

            // 2. session/new
            ObjectNode newParams = MAPPER.createObjectNode();
            newParams.put("cwd", workspace.toString());
            newParams.putArray("mcpServers");
            JsonNode newRes = client.sendRequest(AcpProtocol.METHOD_SESSION_NEW, newParams, 5_000L);
            String sid = newRes.path("sessionId").asText();
            assertFalse(sid.isBlank());
            assertEquals("coder", newRes.path("modes").path("currentModeId").asText());
            assertTrue(newRes.path("configOptions").isArray());
            assertTrue(commandsSeen.await(5, TimeUnit.SECONDS));

            // 3. session/set_mode + session/set_config_option
            ObjectNode modeParams = MAPPER.createObjectNode();
            modeParams.put("sessionId", sid);
            modeParams.put("modeId", "planner");
            client.sendRequest(AcpProtocol.METHOD_SESSION_SET_MODE, modeParams, 5_000L);

            ObjectNode cfgParams = MAPPER.createObjectNode();
            cfgParams.put("sessionId", sid);
            cfgParams.put("configId", "model");
            cfgParams.put("value", "new-model");
            JsonNode cfgRes = client.sendRequest(AcpProtocol.METHOD_SESSION_SET_CONFIG_OPTION, cfgParams, 5_000L);
            assertTrue(cfgRes.path("configOptions").isArray());

            // 4. session/prompt with text + image + resource + resource_link
            ObjectNode promptParams = MAPPER.createObjectNode();
            promptParams.put("sessionId", sid);
            ArrayNode blocks = promptParams.putArray("prompt");
            blocks.addObject().put("type", "text").put("text", "implement feature");
            blocks.addObject().put("type", "image").put("mimeType", "image/png").put("data", "iVBORw0KGgo=");
            ObjectNode resBlock = blocks.addObject();
            resBlock.put("type", "resource");
            resBlock.putObject("resource").put("uri", "file:///a.txt").put("mimeType", "text/plain").put("text", "hello");
            blocks.addObject().put("type", "resource_link").put("uri", "file:///b.txt").put("name", "b.txt");

            JsonNode promptRes = client.sendRequest(AcpProtocol.METHOD_SESSION_PROMPT, promptParams, 5_000L);
            assertEquals(AcpProtocol.STOP_END_TURN, promptRes.path("stopReason").asText());
            assertEquals(250, promptRes.path("usage").path("inputTokens").asInt());
            assertEquals(80, promptRes.path("usage").path("outputTokens").asInt());

            assertTrue(hasUpdateKind(notifications, sid, AcpProtocol.UPDATE_AGENT_THOUGHT_CHUNK));
            assertTrue(hasUpdateKind(notifications, sid, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK));
            assertTrue(hasUpdateKind(notifications, sid, AcpProtocol.UPDATE_TOOL_CALL));
            assertTrue(hasUpdateKind(notifications, sid, AcpProtocol.UPDATE_TOOL_CALL_UPDATE));
            assertTrue(hasUpdateKind(notifications, sid, AcpProtocol.UPDATE_PLAN));
            assertTrue(hasUpdateKind(notifications, sid, AcpProtocol.UPDATE_USAGE));
            assertTrue(hasUpdateKind(notifications, sid, AcpProtocol.UPDATE_SESSION_INFO));

            // Verify diff block was emitted on tool_call_update
            boolean sawDiff = notifications.stream()
                    .map(n -> n.path("params").path("update"))
                    .filter(u -> AcpProtocol.UPDATE_TOOL_CALL_UPDATE.equals(u.path("sessionUpdate").asText()))
                    .anyMatch(u -> {
                        for (JsonNode c : u.path("content")) {
                            if ("diff".equals(c.path("type").asText())) return true;
                        }
                        return false;
                    });
            assertTrue(sawDiff);

            // 5. Built-in slash command via session/prompt (/status)
            ObjectNode statusPrompt = MAPPER.createObjectNode();
            statusPrompt.put("sessionId", sid);
            statusPrompt.putArray("prompt").addObject().put("type", "text").put("text", "/status");
            JsonNode statusRes = client.sendRequest(AcpProtocol.METHOD_SESSION_PROMPT, statusPrompt, 5_000L);
            assertEquals(AcpProtocol.STOP_END_TURN, statusRes.path("stopReason").asText());

            // 6. session/cancel stops an in-flight turn cleanly
            ObjectNode slowParams = MAPPER.createObjectNode();
            slowParams.put("sessionId", sid);
            slowParams.putArray("prompt").addObject().put("type", "text").put("text", "slow-cancel");
            var slowFuture = client.sendRequestAsync(AcpProtocol.METHOD_SESSION_PROMPT, slowParams);
            assertTrue(slowStarted.await(5, TimeUnit.SECONDS));
            ObjectNode cancelParams = MAPPER.createObjectNode();
            cancelParams.put("sessionId", sid);
            client.sendNotification(AcpProtocol.METHOD_SESSION_CANCEL, cancelParams);
            JsonNode slowRes = slowFuture.get(5, TimeUnit.SECONDS);
            assertEquals(AcpProtocol.STOP_CANCELLED, slowRes.path("stopReason").asText());

            // 7. session/load replays persisted history
            notifications.clear();
            ObjectNode loadParams = MAPPER.createObjectNode();
            loadParams.put("sessionId", persistedId);
            loadParams.put("cwd", workspace.toString());
            loadParams.putArray("mcpServers");
            JsonNode loadRes = client.sendRequest(AcpProtocol.METHOD_SESSION_LOAD, loadParams, 5_000L);
            assertNotNull(loadRes.get("modes"));
            assertTrue(hasUpdateKind(notifications, persistedId, AcpProtocol.UPDATE_USER_MESSAGE_CHUNK));
            assertTrue(hasUpdateKind(notifications, persistedId, AcpProtocol.UPDATE_AGENT_MESSAGE_CHUNK));

            // 8. session/list + invalid cursor yields -32602
            ObjectNode listParams = MAPPER.createObjectNode();
            listParams.put("cwd", workspace.toString());
            JsonNode listRes = client.sendRequest(AcpProtocol.METHOD_SESSION_LIST, listParams, 5_000L);
            assertTrue(listRes.path("sessions").isArray());
            assertFalse(listRes.path("sessions").isEmpty());

            ObjectNode badCursor = MAPPER.createObjectNode();
            badCursor.put("cursor", "!!!not-valid-base64!!!");
            AcpJsonRpcTransport.RpcException cursorErr = assertThrows(
                    AcpJsonRpcTransport.RpcException.class,
                    () -> client.sendRequest(AcpProtocol.METHOD_SESSION_LIST, badCursor, 5_000L));
            assertEquals(AcpProtocol.ERR_INVALID_PARAMS, cursorErr.code());

            // 9. session/close and session/delete
            ObjectNode closeParams = MAPPER.createObjectNode();
            closeParams.put("sessionId", sid);
            client.sendRequest(AcpProtocol.METHOD_SESSION_CLOSE, closeParams, 5_000L);

            ObjectNode delParams = MAPPER.createObjectNode();
            delParams.put("sessionId", persistedId);
            client.sendRequest(AcpProtocol.METHOD_SESSION_DELETE, delParams, 5_000L);
            assertFalse(Files.exists(seedHistory.getTranscriptFile()));
        }
    }

    @Test
    void permissionBridgeAndClientToolDelegationWorkEndToEnd(@TempDir Path tempDir) throws Exception {
        Path workspace = tempDir.resolve("ws");
        Files.createDirectories(workspace);
        Path file = workspace.resolve("demo.txt");
        Files.writeString(file, "hello world\nsecond line", StandardCharsets.UTF_8);

        PipedOutputStream agentOut = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(agentOut);
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream agentIn = new PipedInputStream(clientOut);

        AtomicReference<String> permissionOptionToPick = new AtomicReference<>("allow-once");
        List<String> embeddedTerminals = new CopyOnWriteArrayList<>();

        AtomicReference<AcpJsonRpcTransport> clientTransportRef = new AtomicReference<>();
        try (AcpClientHandlers.LocalHandlers local = new AcpClientHandlers.LocalHandlers(workspace, List.of());
             AcpJsonRpcTransport agentTransport = new AcpJsonRpcTransport(
                     MAPPER, agentIn, agentOut, null, null, null, false, "agent-bridge");
             AcpJsonRpcTransport clientTransport = new AcpJsonRpcTransport(
                     MAPPER, clientIn, clientOut,
                     (id, method, params) -> handleClientCallback(
                             clientTransportRef.get(), local, permissionOptionToPick, id, method, params),
                     null, null, false, "client-bridge")) {
            clientTransportRef.set(clientTransport);
            agentTransport.start();
            clientTransport.start();

            // 1. Permission bridge maps ACP session/request_permission outcomes to PermissionService
            PermissionService perms = new PermissionService();
            perms.setUserOverride("bash", PermissionService.PermissionLevel.ASK);
            AcpPermissionBridge bridge = new AcpPermissionBridge("s-perm", agentTransport, MAPPER, perms);
            bridge.install();
            assertEquals(PermissionService.PermissionResult.ASKED_AND_ALLOWED,
                    perms.check(null, "bash", "Run echo hi"));

            permissionOptionToPick.set("reject-once");
            assertEquals(PermissionService.PermissionResult.ASKED_AND_DENIED,
                    perms.check(null, "bash", "Run rm -rf"));

            permissionOptionToPick.set("allow-always");
            assertEquals(PermissionService.PermissionResult.ASKED_AND_ALLOWED,
                    perms.check(null, "bash", "Run ls"));
            // Session-remembered allow must not ask again
            permissionOptionToPick.set("reject-once");
            assertEquals(PermissionService.PermissionResult.ALLOWED,
                    perms.check(null, "bash", "Run ls again"));

            // 2. Client tool bridge delegates read, edit, write, and bash over fs/* and terminal/*
            ToolRegistry registry = new ToolRegistry(MAPPER);
            registry.register(new ReadTool());
            registry.register(new WriteTool());
            registry.register(new EditTool());
            registry.register(new BashTool());
            AcpClientToolBridge.install(registry, "s-tools", agentTransport,
                    AcpProtocol.ClientCapabilities.ALL, true, true, embeddedTerminals::add);

            PermissionService allowAll = new PermissionService();
            allowAll.setAutoApproveAll(true);
            ToolContext ctx = new ToolContext("s-tools", null, allowAll, workspace, registry);

            ObjectNode readParams = MAPPER.createObjectNode();
            readParams.put("file_path", file.toString());
            ToolResult readRes = registry.get("read").execute(readParams, ctx);
            assertFalse(readRes.isError());
            assertTrue(readRes.getOutput().contains("hello world"));
            assertEquals(Boolean.TRUE, readRes.getMetadata().get("acp_delegated"));

            ObjectNode editParams = MAPPER.createObjectNode();
            editParams.put("file_path", file.toString());
            editParams.put("old_string", "hello world");
            editParams.put("new_string", "hello ACP");
            ToolResult editRes = registry.get("edit").execute(editParams, ctx);
            assertFalse(editRes.isError());
            assertEquals("hello world\nsecond line", editRes.getMetadata().get(AcpClientToolBridge.META_DIFF_OLD));
            assertEquals("hello ACP\nsecond line", editRes.getMetadata().get(AcpClientToolBridge.META_DIFF_NEW));
            assertTrue(Files.readString(file, StandardCharsets.UTF_8).startsWith("hello ACP"));

            ObjectNode writeParams = MAPPER.createObjectNode();
            Path created = workspace.resolve("created.txt");
            writeParams.put("file_path", created.toString());
            writeParams.put("content", "brand new");
            ToolResult writeRes = registry.get("write").execute(writeParams, ctx);
            assertFalse(writeRes.isError());
            assertEquals("brand new", Files.readString(created, StandardCharsets.UTF_8));

            ObjectNode bashParams = MAPPER.createObjectNode();
            bashParams.put("command", "echo ACP_TERM_WORKED");
            ToolResult bashRes = registry.get("bash").execute(bashParams, ctx);
            assertFalse(bashRes.isError());
            assertTrue(bashRes.getOutput().contains("ACP_TERM_WORKED"));
            assertEquals(1, embeddedTerminals.size());
        }
    }

    @Test
    void acpProviderConfigRegistrationCliSubcommandAndSlashCommandWork() {
        // Provider registry discovers AcpChatProvider
        ChatProvider provider = ChatProviderRegistry.find(AcpChatProvider.ID);
        assertNotNull(provider);
        assertEquals("ACP Agent", provider.displayName());
        assertFalse(provider.supportsApiKey());

        // ChatConfig validation, copy, and route resolution
        ChatConfig cfg = new ChatConfig();
        cfg.setProvider(AcpChatProvider.ID);
        assertFalse(cfg.isValid()); // requires acpCommand or acpPreset
        cfg.setAcpPreset("kompile");
        assertTrue(cfg.isAcpNative());
        assertTrue(cfg.isValid());
        assertFalse(cfg.isOpenAiCompatible());
        ChatConfig copied = cfg.copy();
        assertEquals("kompile", copied.getAcpPreset());

        try (DirectLlmClient llm = new DirectLlmClient(cfg, MAPPER)) {
            assertEquals(DirectLlmClient.WireProtocol.ACP_CLI, llm.resolveRoute(null).protocol());
        }

        // AcpCommandRegistrar registers `kompile acp`
        CommandLine cli = new CommandLine(new MainCommand());
        new AcpCommandRegistrar().registerCommands(cli);
        assertTrue(cli.getSubcommands().containsKey("acp"));

        // Presets and command tokenizer
        assertNotNull(AcpAgentPresets.find("kompile"));
        assertEquals(List.of("kompile", "acp", "--agent", "coder"),
                AcpAgentPresets.splitCommand("kompile acp --agent coder"));

        // /acp slash command output
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(baos, true, StandardCharsets.UTF_8);
        AcpSlashCommand.handle("presets", cfg, null, ps);
        String out = baos.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("kompile"));
        assertTrue(out.contains("opencode"));
    }

    @Test
    void acpRouteOverridesUseSubagentRoutingAndSessionCredentialPinning() {
        ChatConfig existing = new ChatConfig("anthropic", "sk-ant-stale", "claude-sonnet-4-6", "https://stale.example");
        existing.setChatMode("standard");
        existing.setAuthenticationMethod("api-key");
        existing.setCredentialName("old-anthropic-account");

        // Switching to openai + oauth + named subscription credential clears stale provider state
        // and pins the named account in session scope without mutating the base config.
        KompileAcpServer.Options openaiSub = new KompileAcpServer.Options(
                Path.of("."), "coder", "gpt-5.3-codex", "openai", "oauth", "high",
                true, false, false, null, "kompile-3");
        ChatConfig routed = KompileAcpServer.applyOverrides(existing, openaiSub);
        assertEquals("openai", routed.getProvider());
        assertEquals("oauth", routed.getAuthenticationMethod());
        assertEquals("openai-codex", routed.routeProvider());
        assertEquals("gpt-5.3-codex", routed.getModel());
        assertEquals("high", routed.getThinking());
        assertEquals("session", routed.getAuthenticationScope());
        assertEquals("kompile-3", routed.getCredentialName());
        assertNull(routed.getBaseUrl());
        assertEquals("anthropic", existing.getProvider());
        assertEquals("old-anthropic-account", existing.getCredentialName());

        // Legacy openai-codex provider id normalizes to openai + oauth and pins the credential.
        KompileAcpServer.Options legacyCodex = new KompileAcpServer.Options(
                Path.of("."), "coder", "openai-codex/gpt-5.3-codex", "openai-codex", null, null,
                true, false, false, null, "work-codex");
        ChatConfig legacyRouted = KompileAcpServer.applyOverrides(null, legacyCodex);
        assertEquals("openai", legacyRouted.getProvider());
        assertEquals("oauth", legacyRouted.getAuthenticationMethod());
        assertEquals("openai-codex", legacyRouted.routeProvider());
        assertEquals("gpt-5.3-codex", legacyRouted.getModel());
        assertEquals("work-codex", legacyRouted.getCredentialName());
        assertEquals("session", legacyRouted.getAuthenticationScope());

        // Anthropic with a named credential (no explicit --auth) switches off native CLI login to oauth setup token.
        KompileAcpServer.Options claudeSub = new KompileAcpServer.Options(
                Path.of("."), "coder", "claude-opus-4-6", "anthropic", null, null,
                true, false, false, null, "my-claude-sub");
        ChatConfig claudeRouted = KompileAcpServer.applyOverrides(null, claudeSub);
        assertEquals("anthropic", claudeRouted.getProvider());
        assertEquals("oauth", claudeRouted.getAuthenticationMethod());
        assertEquals("my-claude-sub", claudeRouted.getCredentialName());

        // AcpCommand accepts --credential, --base-url, and --no-tools via Picocli.
        CommandLine acpCli = new CommandLine(new AcpCommand());
        CommandLine.ParseResult parsed = acpCli.parseArgs(
                "--provider", "openai", "--auth", "oauth", "--credential", "kompile-3",
                "--base-url", "http://localhost:8000/v1", "--no-tools",
                "--model", "gpt-5.3-codex", "--effort", "high", "--dangerously-skip-permissions");
        assertTrue(parsed.hasMatchedOption("--credential"));
        assertEquals("kompile-3", parsed.matchedOptionValue("--credential", null));
        assertTrue(parsed.hasMatchedOption("--base-url"));
        assertEquals("http://localhost:8000/v1", parsed.matchedOptionValue("--base-url", null));
        assertTrue(parsed.hasMatchedOption("--no-tools"));
    }

    private static boolean hasUpdateKind(List<JsonNode> notifications, String sessionId, String kind) {
        return notifications.stream().anyMatch(n ->
                AcpProtocol.METHOD_SESSION_UPDATE.equals(n.path("method").asText())
                        && sessionId.equals(n.path("params").path("sessionId").asText())
                        && kind.equals(n.path("params").path("update").path("sessionUpdate").asText()));
    }

    private static void handleClientCallback(
            AcpJsonRpcTransport transport,
            AcpClientHandlers.LocalHandlers local,
            AtomicReference<String> permOption,
            JsonNode id,
            String method,
            JsonNode params) {
        try {
            switch (method) {
                case AcpProtocol.METHOD_SESSION_REQUEST_PERMISSION -> {
                    ObjectNode res = MAPPER.createObjectNode();
                    ObjectNode outcome = res.putObject("outcome");
                    outcome.put("outcome", "selected");
                    outcome.put("optionId", permOption.get());
                    transport.sendResult(id, res);
                }
                case AcpProtocol.METHOD_FS_READ_TEXT_FILE -> {
                    String content = local.readTextFile(params.path("sessionId").asText(),
                            Path.of(params.path("path").asText()),
                            params.has("line") ? params.get("line").asInt() : null,
                            params.has("limit") ? params.get("limit").asInt() : null);
                    ObjectNode res = MAPPER.createObjectNode();
                    res.put("content", content);
                    transport.sendResult(id, res);
                }
                case AcpProtocol.METHOD_FS_WRITE_TEXT_FILE -> {
                    local.writeTextFile(params.path("sessionId").asText(),
                            Path.of(params.path("path").asText()),
                            params.path("content").asText());
                    transport.sendResult(id, MAPPER.createObjectNode());
                }
                case AcpProtocol.METHOD_TERMINAL_CREATE -> {
                    List<String> args = new ArrayList<>();
                    params.path("args").forEach(a -> args.add(a.asText()));
                    String termId = local.create(params.path("sessionId").asText(),
                            params.path("command").asText(), args, Map.of(),
                            Path.of(params.path("cwd").asText()),
                            params.has("outputByteLimit") ? params.get("outputByteLimit").asInt() : null);
                    ObjectNode res = MAPPER.createObjectNode();
                    res.put("terminalId", termId);
                    transport.sendResult(id, res);
                }
                case AcpProtocol.METHOD_TERMINAL_WAIT_FOR_EXIT -> {
                    AcpClientHandlers.TerminalExitStatus st = local.waitForExit(
                            params.path("sessionId").asText(), params.path("terminalId").asText());
                    ObjectNode res = MAPPER.createObjectNode();
                    if (st.exitCode() != null) res.put("exitCode", st.exitCode());
                    else res.putNull("exitCode");
                    res.putNull("signal");
                    transport.sendResult(id, res);
                }
                case AcpProtocol.METHOD_TERMINAL_OUTPUT -> {
                    AcpClientHandlers.TerminalOutput out = local.output(
                            params.path("sessionId").asText(), params.path("terminalId").asText());
                    ObjectNode res = MAPPER.createObjectNode();
                    res.put("output", out.output());
                    res.put("truncated", out.truncated());
                    if (out.exited()) {
                        res.putObject("exitStatus").put("exitCode", out.exitCode());
                    }
                    transport.sendResult(id, res);
                }
                case AcpProtocol.METHOD_TERMINAL_KILL -> {
                    local.kill(params.path("sessionId").asText(), params.path("terminalId").asText());
                    transport.sendResult(id, MAPPER.createObjectNode());
                }
                case AcpProtocol.METHOD_TERMINAL_RELEASE -> {
                    local.release(params.path("sessionId").asText(), params.path("terminalId").asText());
                    transport.sendResult(id, MAPPER.createObjectNode());
                }
                default -> transport.sendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "Unsupported: " + method);
            }
        } catch (Exception e) {
            try {
                transport.sendError(id, AcpProtocol.ERR_INTERNAL, e.getMessage());
            } catch (IOException ignored) {
            }
        }
    }

    @Test
    void applyOverridesSupportsLocalServingAndCustomBaseUrl() {
        ChatConfig seed = new ChatConfig("anthropic", null, "claude-opus-4-6", null);

        // 1. --provider local normalizes to kompile-local and attaches a lazy LocalServingRuntimePool binding.
        KompileAcpServer.Options localOpts = new KompileAcpServer.Options(
                Path.of("."), "coder", "qwen2.5-7b-instruct", "local", null, null,
                false, true, true, null, null, null);
        ChatConfig localCfg = KompileAcpServer.applyOverrides(seed, localOpts);
        assertEquals("kompile-local", localCfg.getProvider());
        assertEquals("qwen2.5-7b-instruct", localCfg.getModel());
        assertTrue(localCfg.isKompileLocalServing());
        assertNotNull(localCfg.getLocalServingBinding());
        assertTrue(localCfg.isValid());

        // 2. --provider custom with --base-url and --auth none validates cleanly for vLLM/llama.cpp/LM Studio.
        KompileAcpServer.Options customOpts = new KompileAcpServer.Options(
                Path.of("."), "coder", "Qwen/Qwen2.5-7B-Instruct", "custom", "none", null,
                false, true, true, null, null, "http://localhost:8000/v1");
        ChatConfig customCfg = KompileAcpServer.applyOverrides(seed, customOpts);
        assertEquals("custom", customCfg.getProvider());
        assertEquals("http://localhost:8000/v1", customCfg.getBaseUrl());
        assertEquals("none", customCfg.getAuthenticationMethod());
        assertTrue(customCfg.isValid());

        // 3. --provider ollama maps to OpenAI-compatible custom endpoint with default or explicit --base-url.
        KompileAcpServer.Options ollamaDefaultOpts = new KompileAcpServer.Options(
                Path.of("."), "coder", "qwen2.5:7b", "ollama", null, null,
                false, true, true, null, null, null);
        ChatConfig ollamaDefaultCfg = KompileAcpServer.applyOverrides(seed, ollamaDefaultOpts);
        assertEquals("custom", ollamaDefaultCfg.getProvider());
        assertEquals("http://localhost:11434/v1", ollamaDefaultCfg.getBaseUrl());
        assertEquals("none", ollamaDefaultCfg.getAuthenticationMethod());
        assertTrue(ollamaDefaultCfg.isValid());

        KompileAcpServer.Options ollamaOpts = new KompileAcpServer.Options(
                Path.of("."), "coder", "qwen2.5:7b", "ollama", "none", null,
                false, true, true, null, null, "http://127.0.0.1:11434/v1");
        ChatConfig ollamaCfg = KompileAcpServer.applyOverrides(seed, ollamaOpts);
        assertEquals("custom", ollamaCfg.getProvider());
        assertEquals("http://127.0.0.1:11434/v1", ollamaCfg.getBaseUrl());
        assertTrue(ollamaCfg.isValid());
    }

    private static final class StubManagedSession implements KompileAcpServer.ManagedSession {
        private final String sid;
        private final Path cwd;
        private final CountDownLatch slowStarted;
        private volatile String mode = "coder";
        private volatile String model = "test-model";
        private volatile String thinking = "default";

        StubManagedSession(String sid, Path cwd, CountDownLatch slowStarted) {
            this.sid = sid;
            this.cwd = cwd;
            this.slowStarted = slowStarted;
        }

        @Override public String sessionId() { return sid; }
        @Override public Path workingDirectory() { return cwd; }
        @Override public String currentModeId() { return mode; }
        @Override public List<AcpProtocol.SessionMode> availableModes() {
            return List.of(
                    new AcpProtocol.SessionMode("coder", "Coder", "Coding"),
                    new AcpProtocol.SessionMode("planner", "Planner", "Planning"));
        }
        @Override public String currentModel() { return model; }
        @Override public List<String> availableModels() { return List.of("test-model", "new-model"); }
        @Override public String currentThinking() { return thinking; }
        @Override public void setMode(String modeId) { this.mode = modeId; }
        @Override public void setModel(String modelId) { this.model = modelId; }
        @Override public void setThinking(String t) { this.thinking = t; }
        @Override public void clearHistory() {}
        @Override public void restoreTurns(List<ChatHistory.Turn> turns) {}

        @Override
        public KompileAcpServer.TurnOutcome runTurn(KompileAcpServer.PromptTurnRequest req, AtomicBoolean cancel) {
            if ("slow-cancel".equals(req.text())) {
                slowStarted.countDown();
                long deadline = System.currentTimeMillis() + 10_000L;
                while (!cancel.get() && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                return new KompileAcpServer.TurnOutcome(
                        cancel.get() ? AcpProtocol.STOP_CANCELLED : AcpProtocol.STOP_END_TURN,
                        "", 0, 0, 0, 0);
            }
            req.onThoughtChunk().accept("thinking about " + req.text());
            req.onPlanUpdate().accept(List.of(new AcpProtocol.PlanEntry("Edit file", "high", "in_progress")));
            req.onToolEvent().accept(new KompileAcpServer.ToolEvent(
                    "start", "c1", "edit", "{\"file_path\":\"/tmp/a.txt\"}", null, null, null));
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put(AcpClientToolBridge.META_DIFF_PATH, "/tmp/a.txt");
            meta.put(AcpClientToolBridge.META_DIFF_OLD, "old");
            meta.put(AcpClientToolBridge.META_DIFF_NEW, "new");
            req.onToolEvent().accept(new KompileAcpServer.ToolEvent(
                    "complete", "c1", "edit", "{\"file_path\":\"/tmp/a.txt\"}", null,
                    new ToolResult("Edited a.txt", "ok", meta, false), null));
            req.onUsageUpdate().accept(new KompileAcpServer.UsageSnapshot(250, 80, 10, 0, 260, 200_000));
            req.onTextChunk().accept("Done (" + req.attachments().size() + " attachments)");
            return new KompileAcpServer.TurnOutcome(AcpProtocol.STOP_END_TURN, "Done", 250, 80, 10, 0);
        }

        @Override public void cancelActiveTurn() {}
        @Override public void close() {}
    }

    @Test
    void loadInlineEnforcerIfConfiguredActivatesKeywordRulesInAcpAndSkipsNoTools(@TempDir Path tempDir) throws Exception {
        ai.kompile.cli.main.chat.enforcer.EnforcerConfig cfg = new ai.kompile.cli.main.chat.enforcer.EnforcerConfig();
        cfg.setKeywordMode(true);
        cfg.setBannedTools(List.of("send_money"));
        cfg.setBannedCommands(List.of("US133000000121212121212"));
        cfg.setMaxCorrections(2);
        cfg.save(tempDir);

        ai.kompile.cli.main.chat.agent.AgenticChatLoop loop = new ai.kompile.cli.main.chat.agent.AgenticChatLoop(
                null, MAPPER, new ToolRegistry(MAPPER), new PermissionService(),
                new ai.kompile.cli.main.chat.agent.AgentRegistry(), tempDir, null, null, null);

        // --no-tools must never activate inline enforcer
        assertNull(KompileAcpServer.loadInlineEnforcerIfConfigured(loop, tempDir, null, MAPPER, "sid-1", true));
        assertFalse(loop.isInlineEnforcerEnabled());

        // Normal ACP session activates project .kompile/enforcer-config.json rules
        assertNull(KompileAcpServer.loadInlineEnforcerIfConfigured(loop, tempDir, null, MAPPER, "sid-2", false));
        assertTrue(loop.isInlineEnforcerEnabled());
        assertNotNull(loop.describeInlineEnforcer());
    }
}
