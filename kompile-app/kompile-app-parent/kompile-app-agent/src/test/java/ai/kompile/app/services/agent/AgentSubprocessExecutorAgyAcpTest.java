package ai.kompile.app.services.agent;

import ai.kompile.app.services.ServerPortService;
import ai.kompile.app.services.mcp.BuiltInToolDiscoveryService;
import ai.kompile.app.services.mcp.DiscoveredTool;
import ai.kompile.cli.common.agent.acp.AcpEvent;
import ai.kompile.cli.common.agent.acp.AgyAcpSession;
import ai.kompile.cli.common.agent.acp.FakeAcpServer;
import ai.kompile.core.agent.AgentProvider;
import ai.kompile.core.agent.ProcessStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The app's agy lane rides the shared ACP session, against {@link FakeAcpServer}. */
class AgentSubprocessExecutorAgyAcpTest {

    private static final String URL = "http://localhost:8080/mcp/sse";

    @TempDir
    Path tempDir;

    private Path fake;
    private Path log;
    private AgentRegistryService registry;
    private AgentSubprocessExecutor executor;
    private ServerPortService ports;

    @BeforeEach
    void setUp() throws IOException {
        fake = FakeAcpServer.write(tempDir);
        log = tempDir.resolve("acp.log");
        registry = mock(AgentRegistryService.class);
        AgentProcessDiagnosticService diagnostics = mock(AgentProcessDiagnosticService.class);
        when(diagnostics.startProcess(anyString(), anyList()))
                .thenAnswer(call -> new ProcessStatus(call.getArgument(0), call.getArgument(1)));
        executor = new AgentSubprocessExecutor(
                registry, diagnostics, mock(ClaudeStreamParser.class), tempDir.resolve("config"));
        BuiltInToolDiscoveryService tools = mock(BuiltInToolDiscoveryService.class);
        when(tools.getDiscoveredTools()).thenReturn(List.of(new DiscoveredTool()));
        ports = mock(ServerPortService.class);
        when(ports.getMcpSseUrl()).thenReturn(URL);
        executor.toolDiscoveryService = tools;
        executor.serverPortService = ports;
        // No kompile launcher installed unless a test installs one.
        executor.kompileCliLauncher = () -> null;
    }

    @AfterEach
    void stopServers() {
        executor.shutdown();
    }

    private AgentProvider agy(Map<String, String> extraEnvironment) {
        Map<String, String> environment = new HashMap<>(extraEnvironment);
        environment.put("FAKE_ACP_LOG", log.toString());
        AgentProvider agent = AgentProvider.builder()
                .name("agy-cli")
                .displayName("Antigravity")
                .command(fake.toString())
                .mcpSupported(true)
                .available(true)
                .modelName("claude-sonnet-4-6")
                .environment(environment)
                .build();
        when(registry.getAgent("agy-cli")).thenReturn(Optional.of(agent));
        return agent;
    }

    @Test
    void agyRunsOnAcpAndGeminiDoesNot() {
        assertTrue(executor.runsOnAcp(AgentProvider.builder().name("agy-cli").command("agy").build()));
        assertTrue(executor.runsOnAcp(AgentProvider.builder().name("antigravity").command("x").build()));
        assertFalse(executor.runsOnAcp(AgentProvider.builder().name("gemini-cli").command("gemini").build()));
        assertFalse(executor.runsOnAcp(null));
    }

    @Test
    void unattendedLanesAreRefusedOnAPersonalGoogleLoginAndAllowedOnAKey() throws IOException {
        Path gemini = tempDir.resolve("gemini");
        Path logs = gemini.resolve("antigravity-cli").resolve("log");
        Files.createDirectories(logs);
        Files.writeString(logs.resolve("cli-1.log"),
                "applyAuthResult: email=person@example.com, authMethod=consumer, quotaProject=\n");
        // Blank values hide whatever key the test JVM itself inherited.
        Map<String, String> personal = Map.of("GEMINI_HOME", gemini.toString(),
                "GEMINI_API_KEY", "", "GOOGLE_API_KEY", "", "AGY_ADC_AUTH", "");

        String refusal = executor.automatedGoogleLoginRefusal(agy(personal), "Kompile's model probe");
        assertTrue(refusal != null && refusal.startsWith("Kompile's model probe cannot run on agy's personal"),
                String.valueOf(refusal));

        Map<String, String> keyed = new HashMap<>(personal);
        keyed.put("GEMINI_API_KEY", "AIza-app-test");
        assertNull(executor.automatedGoogleLoginRefusal(agy(keyed), "lane"));

        AgentProvider geminiCli = AgentProvider.builder().name("gemini-cli").command("gemini")
                .environment(Map.of("GEMINI_API_KEY", "", "GOOGLE_API_KEY", "", "GOOGLE_GENAI_USE_VERTEXAI", ""))
                .build();
        assertTrue(String.valueOf(executor.automatedGoogleLoginRefusal(geminiCli, "lane"))
                .contains("cannot run Gemini CLI"));
        assertNull(executor.automatedGoogleLoginRefusal(
                AgentProvider.builder().name("claude").command("claude").build(), "lane"));
    }

    @Test
    void executeSyncRunsEachTurnAsANewConversationOnOneWarmServer() throws IOException {
        agy(Map.of());

        AgentSubprocessExecutor.SubprocessResult first = executor.executeSync(
                "agy-cli", "question", true, true, tempDir.toString(), 60);
        AgentSubprocessExecutor.SubprocessResult second = executor.executeSync(
                "agy-cli", "again", true, true, tempDir.toString(), 60);

        assertNull(first.error());
        assertEquals(0, first.exitCode());
        assertEquals("Hello world", first.content());
        assertEquals("Hello world", second.content());
        @SuppressWarnings("unchecked")
        Map<String, Object> tokens = (Map<String, Object>) first.stats().get("tokenMetrics");
        assertEquals(10L, tokens.get("inputTokens"));
        assertEquals(5L, tokens.get("outputTokens"));
        assertEquals("claude-sonnet-4-6", tokens.get("model"));
        assertEquals(1, FakeAcpServer.count(log, "ARGS"), "the second turn reuses the warm server");
        assertTrue(FakeAcpServer.logLines(log).contains("ARGS acp --dangerously-skip-permissions"),
                FakeAcpServer.logLines(log).toString());
        assertEquals(2, FakeAcpServer.count(log, "METHOD session/new"));
        assertEquals(2, FakeAcpServer.count(log, "METHOD session/set_config_option"),
                "each new conversation is put on the agent's model");
        assertTrue(FakeAcpServer.logLines(log).stream().filter(line -> line.startsWith("ARGS"))
                        .allMatch("ARGS acp --dangerously-skip-permissions"::equals),
                "agy only ever starts as its ACP server, never as a per-turn prompt command");
    }

    @Test
    void kompilesToolsReachAgyAsAStdioServerAndAgysOwnToolsAreRedirectedThere() throws IOException {
        String realHome = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tempDir.resolve("home")).toString());
        try {
            executor.kompileCliLauncher = () -> "/opt/kompile/bin/kompile";
            when(ports.getBaseUrl()).thenReturn("http://localhost:8080");
            agy(Map.of());

            AgentSubprocessExecutor.SubprocessResult result = executor.executeSync(
                    "agy-cli", "question", true, true, tempDir.toString(), 60);

            assertNull(result.error());
            String request = FakeAcpServer.logLines(log).stream()
                    .filter(line -> line.startsWith("SESSIONNEW")).findFirst().orElseThrow();
            // agy takes no remote server over ACP: Kompile's tools ride the installed stdio server.
            assertTrue(request.contains("\"name\":\"kompile\"")
                    && request.contains("\"command\":\"/opt/kompile/bin/kompile\"")
                    && request.contains("\"--url\",\"http://localhost:8080\""), request);
            assertFalse(request.contains("\"url\":\"" + URL + "\""), request);
            String args = FakeAcpServer.logLines(log).stream()
                    .filter(line -> line.startsWith("ARGS")).findFirst().orElseThrow();
            assertTrue(args.contains("--add-dir " + tempDir.resolve("home").resolve(".kompile")
                    .resolve("guards").resolve("agy-native-tools")), "agy's own tools are redirected: " + args);
        } finally {
            System.setProperty("user.home", realHome);
        }
    }

    @Test
    void withoutAKompileLauncherAgyKeepsItsOwnTools() throws IOException {
        agy(Map.of());

        executor.executeSync("agy-cli", "question", true, true, tempDir.toString(), 60);

        String request = FakeAcpServer.logLines(log).stream()
                .filter(line -> line.startsWith("SESSIONNEW")).findFirst().orElseThrow();
        assertTrue(request.contains("\"mcpServers\":[]"), request);
        assertTrue(FakeAcpServer.logLines(log).contains("ARGS acp --dangerously-skip-permissions"),
                "no guard would leave agy toolless: " + FakeAcpServer.logLines(log));
    }

    @Test
    void withoutToolInjectionNoMcpServerIsSent() throws IOException {
        agy(Map.of("FAKE_ACP_MCP_HTTP", "1"));

        executor.executeSync("agy-cli", "question", true, false, tempDir.toString(), 60);

        String request = FakeAcpServer.logLines(log).stream()
                .filter(line -> line.startsWith("SESSIONNEW")).findFirst().orElseThrow();
        assertTrue(request.contains("\"mcpServers\":[]"), request);
    }

    @Test
    void aTurnStreamsItsEventsAndRegistersItsServerForCancel() throws Exception {
        AgentProvider agent = agy(Map.of());
        Map<String, Process> processes = new ConcurrentHashMap<>();
        List<AcpEvent> events = new CopyOnWriteArrayList<>();
        List<Boolean> registeredDuringTurn = new CopyOnWriteArrayList<>();

        AgyAcpSession.TurnResult result = executor.runAcpTurn(agent, "question", true, false,
                tempDir.toString(), 60, "p-1", processes, event -> {
                    registeredDuringTurn.add(processes.containsKey("p-1"));
                    events.add(event);
                });

        assertEquals("Hello world", result.text());
        assertTrue(registeredDuringTurn.stream().allMatch(Boolean::booleanValue));
        assertFalse(processes.containsKey("p-1"), "the turn's entry is gone once it ends");
        assertInstanceOf(AcpEvent.TurnUsage.class, events.get(events.size() - 1));
    }

    @Test
    void cancellingByStoppingTheTrackedProcessEndsTheTurnAsCancelled() throws Exception {
        AgentProvider agent = agy(Map.of());
        Map<String, Process> processes = new ConcurrentHashMap<>();
        Thread canceller = new Thread(() -> {
            long deadline = System.currentTimeMillis() + 10_000;
            while (!processes.containsKey("p-2") && System.currentTimeMillis() < deadline) {
                Thread.onSpinWait();
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
            // What AgentChatService.cancel and cancelProcess do: drop the entry, stop the process.
            Process process = processes.remove("p-2");
            if (process != null) process.destroyForcibly();
        });
        canceller.start();

        AgyAcpSession.TurnFailedException stopped = assertThrows(AgyAcpSession.TurnFailedException.class,
                () -> executor.runAcpTurn(agent, "SLOW", true, false, tempDir.toString(), 60, "p-2", processes,
                        event -> { }));
        canceller.join();

        assertEquals(AgyAcpSession.TurnFailedException.Kind.CANCELLED, stopped.kind());
    }

    @Test
    void aTimedOutSyncTurnIsReportedAsATimeout() throws IOException {
        agy(Map.of());

        AgentSubprocessExecutor.SubprocessResult result = executor.executeSync(
                "agy-cli", "SLOW", true, false, tempDir.toString(), 1);

        assertEquals(-1, result.exitCode());
        assertEquals("Process timed out after 1s", result.error());
        assertEquals(1, FakeAcpServer.count(log, "METHOD session/cancel"));
    }
}
