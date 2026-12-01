package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.DirectSubagentRunner;
import ai.kompile.cli.main.chat.agent.SubagentReportGate;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.SubagentRoutes;
import ai.kompile.cli.main.chat.testing.SubagentTestLogins;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ReadTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.cli.main.chat.workflow.WorkflowTeam;
import ai.kompile.cli.main.chat.workflow.WorkflowTeamSnapshot;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@ai.kompile.cli.main.chat.testing.TemporaryUserHome
class KompileNativeTaskRunnerTest {
    @TempDir Path workDir;
    final ObjectMapper mapper = JsonUtils.standardMapper();

    @Test
    void nativeOverridesUseConfiguredProviderWithoutMutatingStoredDefaults() {
        ChatConfig configured = new ChatConfig("openai-codex", "managed-credential", "default-model", null);
        configured.setThinking("low");
        ChatConfig selected = KompileNativeTaskRunner.configuration(configured,
                "openai-codex/gpt-6.1-sol", "xhigh");
        assertEquals("openai", selected.getProvider());
        assertTrue(selected.isOpenAiCodexFormat());
        assertEquals("gpt-6.1-sol", selected.getModel());
        assertEquals("xhigh", selected.getThinking());
        assertEquals("default-model", configured.getModel());
        assertEquals("low", configured.getThinking());
        assertTrue(KompileNativeTaskRunner.supports("general"));
        assertTrue(KompileNativeTaskRunner.supports("kompile"));
        assertFalse(KompileNativeTaskRunner.supports("codex"));
        assertThrows(IllegalStateException.class, () -> KompileNativeTaskRunner.configuration(null, null, null));
    }

    @Test
    void explicitProviderArgumentSwitchesTheRouteAndResolvesFreshCredentials() {
        // The exact reported failure: the project config pins openai-codex, the
        // request wants anthropic. The stored route's secrets must not leak over.
        ChatConfig configured = new ChatConfig("openai-codex", "managed-credential", "gpt-6.1-sol", null);
        configured.setThinking("high");
        configured.setAuthenticationMethod("oauth");

        ChatConfig selected = KompileNativeTaskRunner.configuration(
                configured, "anthropic", "claude-sonnet-4-5", "medium");
        assertEquals("anthropic", selected.getProvider());
        assertEquals("claude-sonnet-4-5", selected.getModel());
        assertEquals("medium", selected.getThinking());
        // Match interactive chat: changing to Anthropic selects the Claude Code
        // login route and never consults the old route's API credential.
        assertEquals("oauth", selected.getAuthenticationMethod());
        assertTrue(selected.isClaudeCliNative());
        assertNull(selected.resolveRequestAuth());
        assertNull(selected.getBaseUrl());
        assertNull(selected.getCredentialName());
        // The stored configuration is never mutated (request-local override).
        assertEquals("openai", configured.getProvider());
        assertTrue(configured.isOpenAiCodexFormat());
        assertEquals("oauth", configured.getAuthenticationMethod());
        assertEquals("high", configured.getThinking());
    }

    @Test
    void claudeModelOnCodexRouteInfersAnthropicWithoutExplicitProvider() {
        // Passing only a model must also escape the Codex route: the dispatch line
        // has to read provider=anthropic for the reported continuation prompts.
        ChatConfig configured = new ChatConfig("openai-codex", "managed-credential", "gpt-6.1-sol", null);
        ChatConfig selected = KompileNativeTaskRunner.configuration(
                configured, null, "claude-sonnet-4-5", "high");
        assertEquals("anthropic", selected.getProvider());
        assertEquals("claude-sonnet-4-5", selected.getModel());
        assertEquals("oauth", selected.getAuthenticationMethod());
        assertTrue(selected.isClaudeCliNative());
        assertNull(selected.resolveRequestAuth());
    }

    @Test
    void existingAnthropicAuthSelectionIsPreservedRatherThanSilentlyFallingBack() {
        for (String method : List.of("oauth", "native", "api-key")) {
            ChatConfig parent = new ChatConfig("anthropic", "explicit-api-credential", "claude-sonnet-4-5", null);
            parent.setAuthenticationMethod(method);
            ChatConfig child = KompileNativeTaskRunner.configuration(parent,
                    "anthropic", "claude-sonnet-4-5", "medium");
            assertEquals(method, child.getAuthenticationMethod());
            assertEquals(!"api-key".equals(method), child.isClaudeCliNative());
            assertEquals(method, parent.getAuthenticationMethod());
        }
    }

    @Test
    void claudeModelStaysOnRoutesThatServeIt() {
        // github-copilot genuinely serves claude-* ids (Messages protocol, as in
        // DirectLlmClient.usesGitHubAnthropicMessages) — inference must not fire.
        ChatConfig copilot = new ChatConfig("github-copilot", "managed-credential", "claude-sonnet-4-5", null);
        ChatConfig keptCopilot = KompileNativeTaskRunner.configuration(copilot, null, null, null);
        assertEquals("github-copilot", keptCopilot.getProvider());

        // anthropic is the model's own route.
        ChatConfig anthropic = new ChatConfig("anthropic", "managed-credential", "claude-sonnet-4-5", null);
        ChatConfig keptAnthropic = KompileNativeTaskRunner.configuration(anthropic, null, null, null);
        assertEquals("anthropic", keptAnthropic.getProvider());

        // Unrelated providers with a gpt model are untouched by inference.
        ChatConfig zai = new ChatConfig("zai", "managed-credential", "glm-5.3-flash", null);
        ChatConfig keptZai = KompileNativeTaskRunner.configuration(zai, null, null, null);
        assertEquals("zai", keptZai.getProvider());
        assertEquals("glm-5.3-flash", keptZai.getModel());
    }

    @Test
    void qualifiedModelIdStripsOnlyItsOwnProviderPrefix() {
        // The existing strip keeps working...
        ChatConfig configured = new ChatConfig("openai-codex", "managed-credential", "default-model", null);
        ChatConfig own = KompileNativeTaskRunner.configuration(configured, null, "openai-codex/gpt-6.1-sol", null);
        assertEquals("openai", own.getProvider());
        assertTrue(own.isOpenAiCodexFormat());
        assertEquals("gpt-6.1-sol", own.getModel());
        // ...but a foreign slash prefix is a legitimate model id on aggregators
        // (openrouter serves anthropic/claude-4) and must NOT switch routes.
        ChatConfig openrouter = new ChatConfig("openrouter", "managed-credential", null, null);
        ChatConfig foreign = KompileNativeTaskRunner.configuration(
                openrouter, null, "anthropic/claude-sonnet-4-5", null);
        assertEquals("openrouter", foreign.getProvider());
        assertEquals("anthropic/claude-sonnet-4-5", foreign.getModel());
    }

    @Test
    void modelFamilyNeverOverridesAnExplicitCustomEndpoint() {
        ChatConfig parent = new ChatConfig("custom", "endpoint-key", "local-model", "http://127.0.0.1:9000");
        ChatConfig child = KompileNativeTaskRunner.configuration(parent, "gpt-custom-model", null);
        assertEquals("custom", child.getProvider());
        assertEquals(parent.getBaseUrl(), child.getBaseUrl());
        assertEquals("gpt-custom-model", child.getModel());
    }

    @Test
    void sameProviderArgumentIsANoOpThatKeepsStoredCredentials() {
        ChatConfig configured = new ChatConfig("openai-codex", "managed-credential", "gpt-6.1-sol", null);
        configured.setBaseUrl("https://example.invalid/v1");
        configured.setThinking("low");
        // Naming the configured route must not reset credentials or thinking.
        ChatConfig selected = KompileNativeTaskRunner.configuration(
                configured, "openai-codex", "gpt-6.1-sol", null);
        assertEquals("openai", selected.getProvider());
        assertTrue(selected.isOpenAiCodexFormat());
        assertEquals("https://example.invalid/v1", selected.getBaseUrl());
        assertEquals("low", selected.getThinking());
    }

    @Test
    @Timeout(30)
    void managedAnthropicTaskUsesClaudeLoginTransportAndPublishesDispatchEvidence() throws Exception {
        var fake = new ai.kompile.cli.main.chat.config.FakeClaudeCode(workDir.resolve("fake-claude"));
        ChatConfig parent = new ChatConfig("openai-codex", "must-not-reach-anthropic-api", "configured", null);
        try (var processes = new ai.kompile.cli.main.chat.tools.BackgroundProcessManager("anthropic-task", workDir)) {
            KompileNativeTaskRunner nativeRunner = new KompileNativeTaskRunner(workDir, null, processes, null,
                    new TerminalRenderer(false)) {
                @Override ChatConfig loadConfiguration() { return parent; }
                @Override ToolRegistry createRegistry(ChatConfig child, AgentRegistry agents, PermissionService permissions) {
                    ToolRegistry tools = super.createRegistry(child, agents, permissions);
                    assertNotNull(tools.get("resolve_model"));
                    tools.setSubagentRunner(new ai.kompile.cli.main.chat.agent.DirectSubagentRunner(
                            child, mapper, tools, permissions, new TerminalRenderer(false)) {
                        @Override protected ai.kompile.cli.main.chat.config.DirectLlmClient createClient(ChatConfig route, ToolContext context) {
                            assertTrue(route.isClaudeCliNative());
                            assertNull(route.resolveRequestAuth(), "Kompile API credentials must not enter subscription transport");
                            var client = super.createClient(route, context);
                            assertEquals(ai.kompile.cli.main.chat.config.DirectLlmClient.WireProtocol.CLAUDE_CLI,
                                    client.resolveRoute(null).protocol());
                            fake.installBinary(client);
                            return client;
                        }
                    });
                    return tools;
                }
            };
            String result = nativeRunner.run(AgentConfig.builder("kompile")
                    .modelOverride("claude-sonnet-4-5").build(),
                    "Reply OK", new AtomicBoolean());
            assertTrue(result.contains("provider=anthropic"), result);
            // No named setup token: the child runs on Claude Code's own login, configured outside Kompile.
            assertTrue(result.contains("auth=native, transport=claude-code"), result);
            assertTrue(result.contains("ok"), result);
            assertFalse(fake.argv().isEmpty(), "a real fixture transport process must execute");
            assertTrue(processes.readOutput(processes.listAll().get(0).getId(), 100)
                    .contains("auth=native, transport=claude-code"));
            assertEquals("openai", parent.getProvider());
            assertTrue(parent.isOpenAiCodexFormat());
        }
    }

    @Test
    void resumableRouteSurvivesRenameAndParentChange() throws Exception {
        var metadata = ai.kompile.cli.main.chat.agent.SubagentResumeMetadata.create("subagent-route", "worker",
                "general", "parent", null, "claude-sonnet-4-5").withRoute("anthropic", "oauth");
        Path sidecar = workDir.resolve("worker.subagent.json");
        metadata.withName("renamed").withParent("new-parent").write(sidecar, mapper);
        var restored = ai.kompile.cli.main.chat.agent.SubagentResumeMetadata.read(sidecar, mapper);
        assertNotNull(restored);
        assertEquals("anthropic", restored.provider());
        assertEquals("oauth", restored.authenticationMethod());
    }

    @Test
    void cancellationBeforeLaunchDoesNotBuildAnyHarness() {
        KompileNativeTaskRunner runner = new KompileNativeTaskRunner(workDir, null, null, null,
                new TerminalRenderer(false)) {
            @Override ChatConfig loadConfiguration() { throw new AssertionError("must not load configuration"); }
        };
        assertThrows(InterruptedException.class, () -> runner.run(
                AgentConfig.builder("kompile").build(), "no work", new AtomicBoolean(true)));
    }

    @Test
    @Timeout(30)
    void mcpTaskAndParallelBatchReachNativeProviderWithNoVendorCli() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        List<String> authorization = new CopyOnWriteArrayList<>();
        CountDownLatch batchArrived = new CountDownLatch(2);
        AtomicBoolean batch = new AtomicBoolean();
        var serverThreads = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverThreads);
        server.createContext("/chat/completions", exchange -> {
            try {
                requests.add(mapper.readTree(exchange.getRequestBody()));
                authorization.add(exchange.getRequestHeaders().getFirst("Authorization"));
                if (batch.get()) {
                    batchArrived.countDown();
                    if (!batchArrived.await(10, TimeUnit.SECONDS)) {
                        exchange.sendResponseHeaders(500, -1);
                        return;
                    }
                }
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write((
                        "data: {\"choices\":[{\"delta\":{\"content\":\"native done\"},\"finish_reason\":null}]}\n\n"
                                + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            subagentLogin();
            ChatConfig config = new ChatConfig("custom", "project-auth", "configured-model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            config.setThinking("low");
            DirectSubagentRunnerStdio runner = routingRunner(config);
            StdioTaskTool task = new StdioTaskTool(new AgentRegistry(), runner, mapper, null, workDir);
            ToolResult one = task.execute(Map.of("description", "native task", "prompt", "answer once",
                    "agent", "general", "model", "native-model", "thinking", "xhigh"));
            assertFalse(one.isError(), one.getOutput());
            assertTrue(one.getOutput().contains("mode=kompile-native"), one.getOutput());
            assertTrue(one.getOutput().contains("native done"), one.getOutput());
            assertEquals("kompile-native", one.getMetadata().get("mode"));
            batch.set(true);
            StdioMultiTaskTool multi = new StdioMultiTaskTool(new AgentRegistry(), runner, mapper, workDir, null);
            ToolResult many = multi.execute(Map.of("description", "parallel native tasks", "thinking", "xhigh",
                    "model", "native-model", "subtasks", List.of(
                            Map.of("name", "first", "prompt", "answer first", "agent", "kompile"),
                            Map.of("name", "second", "prompt", "answer second", "agent", "general"))));
            assertFalse(many.isError(), many.getOutput());
            assertEquals(2, many.getMetadata().get("succeeded"));
            assertEquals(0, batchArrived.getCount(), "both native tasks must start before either returns");
            assertEquals(3, requests.size());
            for (JsonNode request : requests) {
                assertEquals("native-model", request.path("model").asText());
                assertEquals("xhigh", request.path("reasoning_effort").asText());
            }
            // Every child bills its own configured credential, never the delegating session's key.
            String own = "Bearer " + SubagentTestLogins.KEY;
            assertEquals(List.of(own, own, own), authorization);
            assertEquals("configured-model", config.getModel());
            assertEquals("low", config.getThinking());
        } finally {
            server.stop(0);
            serverThreads.shutdownNow();
        }
    }

    @Test
    void nativeFailureIsReportedWithoutAnyCliFallback() {
        DirectSubagentRunnerStdio runner = routingRunner(null);
        ToolResult one = new StdioTaskTool(new AgentRegistry(), runner, mapper, null, workDir)
                .execute(Map.of("description", "missing configuration", "prompt", "do work", "agent", "kompile"));
        assertTrue(one.isError());
        assertTrue(one.getOutput().contains("No Kompile chat configuration"), one.getOutput());
        ToolResult batch = new StdioMultiTaskTool(new AgentRegistry(), runner, mapper, workDir, null)
                .execute(Map.of("description", "missing batch configuration", "subtasks", List.of(
                        Map.of("name", "a", "prompt", "first", "agent", "general"),
                        Map.of("name", "b", "prompt", "second", "agent", "kompile"))));
        assertTrue(batch.isError(), batch.getOutput());
        assertEquals(0, batch.getMetadata().get("succeeded"));
        assertEquals(2, batch.getMetadata().get("failed"));
    }

    @Test
    @Timeout(30)
    void productionNativeRegistryExecutesToolsWithoutHeadlessStdoutRedirection() throws Exception {
        Files.writeString(workDir.resolve("fixture.txt"), "native tool evidence");
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String response = requests.size() == 1
                    ? "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"read planning\"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"read-fixture\",\"type\":\"function\",\"function\":{\"name\":\"read\",\"arguments\":\"{\\\"file_path\\\":\\\"fixture.txt\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                    : "data: {\"choices\":[{\"delta\":{\"content\":\"verified native tools\"},\"finish_reason\":\"stop\"}]}\n\n";
            exchange.getResponseBody().write((response + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        try (var processes = new ai.kompile.cli.main.chat.tools.BackgroundProcessManager("native-tools", workDir)) {
            subagentLogin();
            ChatConfig config = new ChatConfig("custom", "project-auth", "test-model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            KompileNativeTaskRunner runner = new KompileNativeTaskRunner(workDir, null, processes, null,
                    new TerminalRenderer(false)) {
                @Override ChatConfig loadConfiguration() { return config; }
                @Override ToolRegistry createRegistry(ChatConfig child, AgentRegistry agents, PermissionService permissions) {
                    ToolRegistry tools = super.createRegistry(child, agents, permissions);
                    tools.register(new ReadTool() {
                        @Override public ToolResult execute(JsonNode arguments, ToolContext context) throws ToolExecutionException {
                            assertNotNull(context.getOutputConsumer(), "Native tools need a task-local sink");
                            context.emitOutput("fixture tool progress");
                            return super.execute(arguments, context);
                        }
                    });
                    return tools;
                }
            };
            var stdout = System.out;
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            try (PrintStream rpcOut = new PrintStream(wire, true, StandardCharsets.UTF_8)) {
                System.setOut(rpcOut);
                String result = runner.run(AgentConfig.builder("kompile").build(), "Read fixture.txt and report",
                        new AtomicBoolean());
                assertSame(rpcOut, System.out, "MCP stdout must not be globally swapped by the native harness");
                assertTrue(result.contains("verified native tools"), result);
                assertFalse(result.contains("read planning"), "reasoning must not enter the task result");
                String transcript = processes.readOutput(processes.listAll().get(0).getId(), 100);
                assertTrue(transcript.contains("Thinking:\nread planning\n"), transcript);
                assertTrue(transcript.contains("fixture tool progress"), transcript);
                assertTrue(transcript.contains("verified native tools"), transcript);
                assertFalse(wire.toString(StandardCharsets.UTF_8).contains("read planning"),
                        "Reasoning must not enter RPC stdout");
                // MCP bootstrap already redirects third-party cold-start logging to stderr.
                // This fixture runs without that bootstrap: test the task-owned progress boundary.
                assertFalse(wire.toString(StandardCharsets.UTF_8).contains("fixture tool progress"),
                        "Tool progress must not enter RPC stdout");
            } finally {
                System.setOut(stdout);
            }
            // Tool turn and answer, then the exit gate's reminders: this fake never posts a report.
            assertEquals(2 + SubagentReportGate.MAX_REMINDERS, requests.size());
            assertTrue(requests.get(1).path("messages").toString().contains("native tool evidence"),
                    requests.get(1).toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void terminalProviderErrorsFailBothTaskAndBatch() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] error = "{\"error\":{\"message\":\"fixture provider rejected model\",\"type\":\"invalid_request_error\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, error.length);
            exchange.getResponseBody().write(error);
            exchange.close();
        });
        server.start();
        try {
            subagentLogin();
            ChatConfig config = new ChatConfig("custom", "project-auth", "rejected-model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            DirectSubagentRunnerStdio runner = routingRunner(config);
            ToolResult one = new StdioTaskTool(new AgentRegistry(), runner, mapper, null, workDir)
                    .execute(Map.of("description", "rejected provider", "prompt", "answer", "agent", "kompile"));
            assertTrue(one.isError(), one.getOutput());
            assertTrue(one.getOutput().contains("provider request failed"), one.getOutput());
            assertTrue(one.getOutput().contains("provider=custom"), one.getOutput());
            assertTrue(one.getOutput().contains("authentication_method"), one.getOutput());
            assertTrue(one.getOutput().contains("agent=kompile"), one.getOutput());
            // Credential failover runs before this guidance is written, so it must not deny it ran.
            assertFalse(one.getOutput().contains("No account fallback"), one.getOutput());
            ToolResult batch = new StdioMultiTaskTool(new AgentRegistry(), runner, mapper, workDir, null)
                    .execute(Map.of("description", "rejected batch", "subtasks", List.of(
                            Map.of("name", "a", "prompt", "first", "agent", "general"),
                            Map.of("name", "b", "prompt", "second", "agent", "kompile"))));
            assertTrue(batch.isError(), batch.getOutput());
            assertEquals(0, batch.getMetadata().get("succeeded"));
            assertEquals(2, batch.getMetadata().get("failed"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void exhaustedQuotaIsReportedAsTerminalRatherThanRetryable() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] error = "{\"error\":{\"message\":\"The usage limit has been reached\",\"type\":\"usage_limit_reached\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(429, error.length);
            exchange.getResponseBody().write(error);
            exchange.close();
        });
        server.start();
        try {
            subagentLogin();
            ChatConfig config = new ChatConfig("custom", "project-auth", "limited-model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            ToolResult one = new StdioTaskTool(new AgentRegistry(), routingRunner(config), mapper, null, workDir)
                    .execute(Map.of("description", "limited provider", "prompt", "answer", "agent", "kompile"));
            assertTrue(one.isError(), one.getOutput());
            assertTrue(one.getOutput().contains("quota of stored credential 'subagent-fixture' on custom is exhausted"), one.getOutput());
            assertTrue(one.getOutput().contains("login=stored credential 'subagent-fixture'"), one.getOutput());
            assertTrue(one.getOutput().contains("choose another provider"), one.getOutput());
            assertFalse(one.getOutput().contains("then retry Kompile task"), one.getOutput());
            assertTrue(one.getOutput().contains("fail over only to configured fallback routes"), one.getOutput());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void routeFailureGuidanceStatesWhatEachAnthropicMethodRunsOn() {
        ChatConfig config = new ChatConfig("anthropic", null, "sonnet", null);
        config.setAuthenticationMethod("native");
        String guidance = KompileNativeTaskRunner.failureGuidance(config, new IllegalStateException("rejected"));
        assertTrue(guidance.contains(ChatConfig.ANTHROPIC_AUTH_ROUTES), guidance);
        assertTrue(guidance.contains("then retry Kompile task"), guidance);
    }

    @Test
    @Timeout(15)
    void enabledKeywordEnforcementHasUsableNativeReviewer() throws Exception {
        EnforcerConfig policy = new EnforcerConfig();
        policy.setKeywordMode(true);
        policy.setBannedKeywords(List.of("forbidden-fixture-content"));
        policy.setMaxCorrections(0);
        policy.save(workDir);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicBoolean forbidden = new AtomicBoolean();
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String text = forbidden.get() ? "forbidden-fixture-content" : "native compliant";
            exchange.getResponseBody().write(("data: {\"choices\":[{\"delta\":{\"content\":\"" + text
                    + "\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        try {
            subagentLogin();
            ChatConfig config = new ChatConfig("custom", "project-auth", "model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            StdioTaskTool task = new StdioTaskTool(new AgentRegistry(), routingRunner(config), mapper, null, workDir);
            ToolResult compliant = task.execute(Map.of("description", "policy accepts", "prompt", "answer", "agent", "kompile"));
            assertFalse(compliant.isError(), compliant.getOutput());
            assertTrue(compliant.getOutput().contains("native compliant"), compliant.getOutput());
            forbidden.set(true);
            ToolResult violation = task.execute(Map.of("description", "policy rejects", "prompt", "answer", "agent", "general"));
            assertTrue(violation.isError(), violation.getOutput());
            assertFalse(violation.getOutput().contains("reviewer is unavailable"), violation.getOutput());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(15)
    void nativeWorkflowParticipantCannotWriteWithoutCapability() throws Exception {
        WorkflowTeam team = new WorkflowTeam("native-read-only", 1, "lead", Map.of(
                "lead", new WorkflowTeam.Participant("lead", "coder", "cli", List.of("read", "delegate"), List.of("reader")),
                "reader", new WorkflowTeam.Participant("reader", "coder", "cli", List.of("read"), List.of())),
                Map.of("review", "reader"), new WorkflowTeam.Limits(2), new WorkflowTeam.Gates(null, null));
        WorkflowSessionContext.activate(new WorkflowTeamSnapshot(team, Map.of("lead", "coder", "reader", "coder"), null));
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String response = requests.size() == 1
                    ? "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"denied-write\",\"type\":\"function\",\"function\":{\"name\":\"write\",\"arguments\":\"{\\\"file_path\\\":\\\"not-allowed.txt\\\",\\\"content\\\":\\\"should not exist\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                    : "data: {\"choices\":[{\"delta\":{\"content\":\"write was blocked\"},\"finish_reason\":\"stop\"}]}\n\n";
            exchange.getResponseBody().write((response + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        try {
            subagentLogin();
            ChatConfig config = new ChatConfig("custom", "project-auth", "test-model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            KompileNativeTaskRunner runner = new KompileNativeTaskRunner(workDir, null, null, null,
                    new TerminalRenderer(false)) {
                @Override ChatConfig loadConfiguration() { return config; }
            };
            String result = runner.run(AgentConfig.builder("kompile").workflowParticipant("reader").build(),
                    "Read-only inspection", new AtomicBoolean());
            assertTrue(result.contains("write was blocked"), result);
            assertFalse(Files.exists(workDir.resolve("not-allowed.txt")));
            // Denied write and answer, then the exit gate's reminders: this fake never posts a report.
            assertEquals(2 + SubagentReportGate.MAX_REMINDERS, requests.size());
            assertTrue(requests.get(1).path("messages").toString().contains("reader"), requests.get(1).toString());
        } finally {
            server.stop(0);
            WorkflowSessionContext.activate(null);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @Timeout(30)
    void taskTranscriptsStreamThroughMirrorBeforeCompletion(boolean parallel) throws Exception {
        int count = parallel ? 2 : 1;
        CountDownLatch thinkingSent = new CountDownLatch(count);
        CountDownLatch finish = new CountDownLatch(1);
        var sequence = new java.util.concurrent.atomic.AtomicInteger();
        var serverThreads = Executors.newCachedThreadPool();
        var worker = Executors.newSingleThreadExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverThreads);
        server.createContext("/chat/completions", exchange -> {
            int id = sequence.incrementAndGet();
            try {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write((
                        "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"thinking-" + id + " \"}}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"in progress\"}}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                thinkingSent.countDown();
                if (!finish.await(10, TimeUnit.SECONDS)) return;
                exchange.getResponseBody().write((
                        "data: {\"choices\":[{\"delta\":{\"content\":\"answer-" + id + " \"}}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":7}}\n\n"
                        + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        var coordinator = new ai.kompile.cli.main.coordination.CoordinationStateManager(workDir, "mcp-owner", mapper);
        coordinator.registerAgent("fixture", "chat-parent", "kompile", 1, 0L, null, null);
        try (var processes = new ai.kompile.cli.main.chat.tools.BackgroundProcessManager("mcp-owner", workDir);
             var chat = new ai.kompile.cli.main.chat.tools.BackgroundProcessManager("chat-parent", workDir);
             var mirror = new ai.kompile.cli.main.chat.SharedProcessMirror(chat, coordinator, "chat-parent")) {
            subagentLogin();
            ChatConfig config = new ChatConfig("custom", "project-auth", "configured-model",
                    "http://127.0.0.1:" + server.getAddress().getPort());
            var runner = routingRunner(config, processes, coordinator);
            var result = worker.submit(() -> parallel
                    ? new StdioMultiTaskTool(new AgentRegistry(), runner, mapper, workDir, null).execute(Map.of(
                            "description", "live batch", "subtasks", List.of(
                                    Map.of("name", "first", "prompt", "inspect first", "agent", "kompile"),
                                    Map.of("name", "second", "prompt", "inspect second", "agent", "general"))))
                    : new StdioTaskTool(new AgentRegistry(), runner, mapper, null, workDir).execute(Map.of(
                            "description", "live task", "prompt", "inspect files", "agent", "kompile")));
            try {
                assertTrue(thinkingSent.await(10, TimeUnit.SECONDS), "providers must start");
                // Poll the actual durable child logs, not a fake lifecycle callback or final result.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                do {
                    mirror.pollOnce();
                    if (chat.listAll().size() == count && chat.listAll().stream().allMatch(
                            row -> chat.readOutput(row.getId(), 100).contains("in progress")
                                    && "configured-model".equals(row.getMetadata().get("model"))
                                    && Long.parseLong(row.getMetadata().getOrDefault("stream_output_tokens", "0")) > 0
                                    && row.transcriptBlocks(new TerminalRenderer(true)).stream()
                                            .anyMatch(block -> block.kind().equals("thinking")
                                                    && block.classic().contains("in progress")))) break;
                    Thread.sleep(10);
                } while (System.nanoTime() < deadline);
                assertFalse(result.isDone(), "the provider is still reasoning");
                assertEquals(count, chat.listAll().size());
                for (var row : chat.listAll()) {
                    assertTrue(row.isRunning());
                    assertEquals("chat-parent", row.getMetadata().get("parentSessionId"));
                    assertEquals("configured-model", row.getMetadata().get("model"));
                    assertEquals("custom", row.getMetadata().get("vendor"));
                    assertTrue(Long.parseLong(row.getMetadata().getOrDefault("stream_output_tokens", "0")) > 0,
                            "live estimates cross the MCP boundary even while output is paused");
                    String live = chat.readOutput(row.getId(), 100);
                    assertTrue(live.contains("Thinking:"), live);
                    assertTrue(live.contains("in progress"), live);
                    var blocks = row.transcriptBlocks(new TerminalRenderer(true));
                    assertEquals(List.of("user", "thinking"), blocks.stream().map(
                            ai.kompile.cli.main.chat.render.ChatDisplayBlock::kind).toList());
                    var thinking = blocks.get(1);
                    assertTrue(thinking.running(), "a paused partial line is still streaming");
                    assertTrue(thinking.classic().contains("in progress"));
                    assertFalse(thinking.classic().contains("Thinking:"), "raw log labels are not chat formatting");
                    var lines = new java.util.ArrayList<String>();
                    var main = new ai.kompile.cli.main.chat.render.ThinkingStreamRenderer(lines::add, new TerminalRenderer(true));
                    main.accept(thinking.sections().get(0).content());
                    String preview = main.pendingLinePreview();
                    if (!preview.isEmpty()) lines.add(preview);
                    assertEquals(org.jline.utils.AttributedString.fromAnsi(String.join("\n", lines)),
                            org.jline.utils.AttributedString.fromAnsi(thinking.classic()));
                }
            } finally {
                finish.countDown();
            }
            ToolResult completed = result.get(10, TimeUnit.SECONDS);
            assertFalse(completed.isError(), completed.getOutput());
            assertFalse(completed.getOutput().contains("thinking-"), "reasoning is transcript-only");
            mirror.pollOnce();
            for (int id = 1; id <= count; id++) {
                String marker = "thinking-" + id + " in progress";
                var rows = chat.listAll().stream().filter(row -> chat.readOutput(row.getId(), 100).contains(marker)).toList();
                assertEquals(1, rows.size(), "each child retains only its own stream");
                String transcript = chat.readOutput(rows.get(0).getId(), 100);
                assertTrue(transcript.contains("Assistant:\nanswer-" + id + " done"), transcript);
                assertFalse(rows.get(0).isRunning());
                assertEquals("100", rows.get(0).getMetadata().get("input_tokens"));
                assertEquals("7", rows.get(0).getMetadata().get("output_tokens"));
                assertEquals("0", rows.get(0).getMetadata().get("stream_output_tokens"));
                var remote = rows.get(0);
                var ansiRenderer = new TerminalRenderer(true);
                var blocks = remote.transcriptBlocks(ansiRenderer);
                assertEquals(List.of("user", "thinking", "assistant"), blocks.stream().map(
                        ai.kompile.cli.main.chat.render.ChatDisplayBlock::kind).toList());
                assertTrue(blocks.stream().noneMatch(ai.kompile.cli.main.chat.render.ChatDisplayBlock::running));
                assertEquals("answer-" + id + " done", blocks.get(2).sections().get(0).content());
                var local = processes.listAll().stream().filter(row -> processes.readOutput(row.getId(), 100)
                        .contains(marker)).findFirst().orElseThrow();
                assertEquals(local.transcriptBlocks(ansiRenderer), blocks,
                        "mirrored frames must match the owned typed transcript, including styles");
                assertEquals(local.transcriptBlocks(new TerminalRenderer(false)),
                        remote.transcriptBlocks(new TerminalRenderer(false)));
                assertTrue(Files.exists(Path.of(remote.getMetadata().get("transcript_file"))));
            }
            var sidecars = chat.listAll().stream().map(row -> Path.of(row.getMetadata().get("transcript_file"))).toList();
            assertEquals(0, chat.cleanup(java.time.Duration.ZERO), "mirrors do not own the sidecars");
            assertTrue(sidecars.stream().allMatch(Files::exists));
            assertEquals(count, processes.cleanup(java.time.Duration.ZERO));
            assertTrue(sidecars.stream().noneMatch(Files::exists), "owned sidecars follow log retention");
        } finally {
            finish.countDown();
            server.stop(0);
            worker.shutdownNow();
            serverThreads.shutdownNow();
            coordinator.shutdown();
        }
    }

    @Test
    @Timeout(10)
    void killedTaskPublishesTheFinalTypedSnapshotWithoutResurrectingItsRow() throws Exception {
        var coordinator = new ai.kompile.cli.main.coordination.CoordinationStateManager(workDir, "cancel-owner", mapper);
        coordinator.registerAgent("fixture", "cancel-parent", "kompile", 1, 0L, null, null);
        try (var processes = new ai.kompile.cli.main.chat.tools.BackgroundProcessManager("cancel-owner", workDir);
             var chat = new ai.kompile.cli.main.chat.tools.BackgroundProcessManager("cancel-parent", workDir);
             var mirror = new ai.kompile.cli.main.chat.SharedProcessMirror(chat, coordinator, "cancel-parent")) {
            subagentLogin();
            var config = new ChatConfig("custom", "test", "test-model", "http://127.0.0.1:1");
            var runner = new KompileNativeTaskRunner(workDir, null, processes, coordinator, new TerminalRenderer(false)) {
                @Override ChatConfig loadConfiguration() { return config; }
                @Override AutoCloseable configureSupervision(ToolContext context, String prompt) { return () -> {}; }
                @Override ToolRegistry createRegistry(ChatConfig child, AgentRegistry agents, PermissionService permissions) {
                    var tools = new ToolRegistry(mapper);
                    tools.setSubagentRunner(new ai.kompile.cli.main.chat.agent.SubagentRunner() {
                        private LifecycleListener listener;
                        private final ai.kompile.cli.main.chat.render.SubagentTranscript transcript =
                                new ai.kompile.cli.main.chat.render.SubagentTranscript();
                        public void setLifecycleListener(LifecycleListener value) { listener = value; }
                        public ai.kompile.cli.main.chat.render.SubagentTranscript transcriptOf(String id) { return transcript; }
                        public String runSubagent(AgentConfig agent, String prompt, ToolContext context) throws Exception {
                            listener.onSubagentStart("child", "general", "cancel test");
                            transcript.text("thinking", "partial reasoning");
                            listener.onSubagentOutput("child", "partial reasoning");
                            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                            do {
                                mirror.pollOnce();
                                if (!chat.listAll().isEmpty() && !chat.listAll().get(0)
                                        .transcriptBlocks(new TerminalRenderer(true)).isEmpty()) break;
                                Thread.sleep(10);
                            } while (System.nanoTime() < deadline);
                            var live = chat.listAll().get(0).transcriptBlocks(new TerminalRenderer(true));
                            assertFalse(live.isEmpty());
                            assertTrue(live.get(0).running());
                            assertTrue(processes.kill(processes.listAll().get(0).getId()));
                            transcript.finish();
                            listener.onSubagentEnd("child");
                            throw new InterruptedException("cancelled fixture");
                        }
                    });
                    return tools;
                }
            };
            assertThrows(InterruptedException.class, () -> runner.run(AgentConfig.builder("kompile").build(),
                    "inspect", new AtomicBoolean()));
            Thread.interrupted();
            mirror.pollOnce();
            var row = chat.listAll().get(0);
            assertFalse(row.isRunning());
            assertTrue(row.transcriptBlocks(new TerminalRenderer(true)).stream()
                    .noneMatch(ai.kompile.cli.main.chat.render.ChatDisplayBlock::running));
        } finally {
            coordinator.shutdown();
        }
    }

    /** The class shares one temporary home: no test inherits another's subagent route. */
    @BeforeEach
    void noSubagentRoute() throws IOException {
        SubagentRoutes.none().save(SubagentRoutes.path());
    }

    /** The subagent's own login: a stored custom credential the default subagent route names. */
    private static void subagentLogin() throws IOException {
        SubagentTestLogins.install("custom");
    }

    private DirectSubagentRunnerStdio routingRunner(ChatConfig config) {
        return routingRunner(config, null, null);
    }

    private DirectSubagentRunnerStdio routingRunner(ChatConfig config,
            ai.kompile.cli.main.chat.tools.BackgroundProcessManager processes,
            ai.kompile.cli.main.coordination.CoordinationStateManager coordinator) {
        return new DirectSubagentRunnerStdio(workDir) {
            @Override public DirectSubagentRunnerStdio forkForSubagent() { return routingRunner(config, processes, coordinator); }
            @Override SubprocessAgentRunner createManagedRunner(String name, boolean inject) {
                throw new AssertionError("Native task must never launch external CLI " + name);
            }
            @Override KompileNativeTaskRunner createNativeRunner() {
                return new KompileNativeTaskRunner(workDir, null, processes, coordinator, new TerminalRenderer(false)) {
                    @Override ChatConfig loadConfiguration() { return config; }
                    @Override HarnessConfig loadHarnessConfig() {
                        HarnessConfig harness = new HarnessConfig();
                        harness.setJudgeGlobalEnabled(true);
                        return harness;
                    }
                    @Override ToolRegistry createRegistry(ChatConfig child, AgentRegistry agents,
                                                          PermissionService permissions) {
                        // Real native provider loop; omit unrelated tools' heavyweight initialization in this fixture.
                        ToolRegistry tools = new ToolRegistry(mapper);
                        tools.setSubagentRunner(new DirectSubagentRunner(child, mapper, tools, permissions,
                                new TerminalRenderer(false)));
                        return tools;
                    }
                };
            }
        };
    }
}
