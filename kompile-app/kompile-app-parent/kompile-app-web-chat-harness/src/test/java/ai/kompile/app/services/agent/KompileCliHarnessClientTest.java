package ai.kompile.app.services.agent;

import ai.kompile.app.web.dto.AgentChatRequest;
import ai.kompile.cli.common.WebChatContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KompileCliHarnessClientTest {

    @TempDir
    Path tempDir;

    private String previousHome;
    private String previousDataDir;
    private String previousMaxConcurrent;
    private ThreadPoolExecutor executor;
    private ScheduledExecutorService scheduler;
    private KompileCliHarnessClient client;
    private final AtomicReference<List<String>> capturedCommand = new AtomicReference<>();
    private final AtomicReference<FakeProcess> process = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        previousDataDir = System.getProperty("kompile.data.dir");
        previousMaxConcurrent = System.getProperty("kompile.web.chat.harness.maxConcurrent");
        System.setProperty("kompile.data.dir", tempDir.toString());
        executor = new ThreadPoolExecutor(
                1, 1, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8));
        scheduler = Executors.newSingleThreadScheduledExecutor();
    }

    @AfterEach
    void tearDown() {
        if (client != null) client.close();
        System.setProperty("user.home", previousHome);
        if (previousDataDir == null) System.clearProperty("kompile.data.dir");
        else System.setProperty("kompile.data.dir", previousDataDir);
        if (previousMaxConcurrent == null) {
            System.clearProperty("kompile.web.chat.harness.maxConcurrent");
        } else {
            System.setProperty("kompile.web.chat.harness.maxConcurrent", previousMaxConcurrent);
        }
    }

    @Test
    void setupUsesSecretSafeStdinAndNeverIncludesSecretsInLaunchArguments() throws Exception {
        var fake = new FakeProcess("{\"ok\":true,\"available\":true}", "private diagnostic", 0);
        client = clientWith(fake);
        var payload = new ObjectMapper().createObjectNode().put("action", "create");
        payload.putObject("selection").put("apiKey", "private-key");
        assertTrue(client.setupChat(tempDir.toString(), payload).path("ok").asBoolean());
        assertTrue(capturedCommand.get().contains("--web-setup"));
        assertFalse(capturedCommand.get().toString().contains("private-key"));
        assertEquals("private-key", new ObjectMapper().readTree(fake.stdin.toByteArray()).path("selection").path("apiKey").asText());
    }
    @Test
    void sessionSetupTargetsTheHarnessSessionOfTheBrowserChat() throws Exception {
        var fake = new FakeProcess("{\"ok\":true,\"model\":\"gpt-5.6\"}", "", 0);
        client = clientWith(fake);
        var selection = new ObjectMapper().createObjectNode().put("model", "gpt-5.6").put("apiKey", "private-key");
        assertTrue(client.setupSession("browser-42", tempDir.toString(), "update", selection).path("ok").asBoolean());
        var sent = new ObjectMapper().readTree(fake.stdin.toByteArray());
        assertEquals("update", sent.path("action").asText());
        assertEquals(KompileCliHarnessClient.harnessSessionId(tempDir.toRealPath(), "browser-42"), sent.path("sessionId").asText());
        assertEquals("gpt-5.6", sent.path("selection").path("model").asText());
        assertFalse(capturedCommand.get().toString().contains("private-key"));
        // Creating chats and saving profiles stay with the new-chat endpoints.
        assertThrows(IllegalArgumentException.class, () -> client.setupSession("browser-42", tempDir.toString(), "create", selection));
        assertThrows(IllegalArgumentException.class, () -> client.setupSession(" ", tempDir.toString(), "catalog", selection));
    }
    @Test
    void unsupportedSetupDoesNotExposeAnOldLauncherEcho() {
        client = clientWith(new FakeProcess("echoed private-key", "parser private-key", 2));
        var result = client.setupChat(tempDir.toString(), new ObjectMapper().createObjectNode().put("action", "catalog"));
        assertFalse(result.path("available").asBoolean());
        assertFalse(result.toString().contains("private-key"));
        assertFalse(result.path("status").asText().contains("does not support web setup"),
                "Setup failures must not report the misleading unsupported-CLI message: " + result);
    }

    @Test
    void setupAndCapabilitiesIgnoreNonJsonStdoutPrefixLines() {
        String logbackBanner = "21:16:04,123 |-INFO in ch.qos.logback.classic.LoggerContext[default] - Found resource [logback.xml]\n"
                + "21:16:04,124 |-WARN in ch.qos.logback.classic.LoggerContext[default] - Resource [logback.xml] occurs multiple times on the classpath.\n";
        client = clientWith(new FakeProcess(logbackBanner + "{\"ok\":true,\"available\":true}\n", "", 0));
        var setup = client.setupChat(tempDir.toString(), new ObjectMapper().createObjectNode().put("action", "catalog"));
        assertTrue(setup.path("ok").asBoolean(), "setupChat should parse JSON after non-JSON stdout lines: " + setup);

        client = clientWith(new FakeProcess(
                logbackBanner + "{\"engine\":\"kompile-cli-main\",\"available\":true,\"provider\":\"local\",\"model\":\"lfm2.5\"}\n",
                "", 0));
        var caps = client.capabilities(tempDir.toString(), true);
        assertTrue(caps.path("available").asBoolean(), "capabilities should parse JSON after non-JSON stdout lines: " + caps);
        assertEquals("lfm2.5", caps.path("model").asText());
    }

    @Test
    void setupCatalogCachesSuccessfulResponsesAndHonorsRefreshAndInvalidation() throws Exception {
        var starts = new java.util.concurrent.atomic.AtomicInteger();
        var mapper = new ObjectMapper();
        client = new KompileCliHarnessClient(
                mapper,
                () -> List.of("/opt/kompile/bin/kompile"),
                (command, workDir) -> {
                    int n = starts.incrementAndGet();
                    return new FakeProcess("{\"available\":true,\"ok\":true,\"errors\":[],\"seq\":" + n + "}\n", "", 0);
                },
                executor, scheduler);

        var catalogReq = mapper.createObjectNode().put("action", "catalog");
        catalogReq.putObject("selection").put("mode", "standard").put("vendor", "gemini");

        var first = client.setupChat(tempDir.toString(), catalogReq);
        var second = client.setupChat(tempDir.toString(), catalogReq);
        assertEquals(1, starts.get(), "Identical catalog request within TTL should hit setupCatalogCache");
        assertEquals(1, first.path("seq").asInt());
        assertEquals(1, second.path("seq").asInt());

        // Session-only create does not invalidate cached new-chat options.
        var sessionCreate = mapper.createObjectNode().put("action", "create").put("sessionId", "s-1");
        sessionCreate.putObject("selection").put("mode", "standard").put("saveScope", "session");
        client.setupChat(tempDir.toString(), sessionCreate);
        assertEquals(2, starts.get());
        var afterSessionCreate = client.setupChat(tempDir.toString(), catalogReq);
        assertEquals(2, starts.get(), "Session-only create should keep catalog cache warm");
        assertEquals(1, afterSessionCreate.path("seq").asInt());

        // Explicit refresh bypasses and updates cache.
        var refreshReq = catalogReq.deepCopy().put("refresh", true);
        var refreshed = client.setupChat(tempDir.toString(), refreshReq);
        assertEquals(3, starts.get());
        assertEquals(3, refreshed.path("seq").asInt());
        assertEquals(3, client.setupChat(tempDir.toString(), catalogReq).path("seq").asInt());
        assertEquals(3, starts.get());

        // Requests carrying a transient apiKey are never served from or stored in cache.
        var keyReq = catalogReq.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) keyReq.path("selection")).put("apiKey", "ephemeral-secret");
        var withKey = client.setupChat(tempDir.toString(), keyReq);
        assertEquals(4, starts.get());
        assertEquals(4, withKey.path("seq").asInt());
        assertEquals(3, client.setupChat(tempDir.toString(), catalogReq).path("seq").asInt());

        // Project-scoped create invalidates directory catalog cache.
        var projectCreate = mapper.createObjectNode().put("action", "create").put("sessionId", "s-2");
        projectCreate.putObject("selection").put("mode", "standard").put("saveScope", "project");
        client.setupChat(tempDir.toString(), projectCreate);
        assertEquals(5, starts.get());
        var afterProjectCreate = client.setupChat(tempDir.toString(), catalogReq);
        assertEquals(6, starts.get(), "Project-scoped save must invalidate setupCatalogCache");
        assertEquals(6, afterProjectCreate.path("seq").asInt());
    }

    @Test
    void contextBudgetForwardsSessionIdToCapabilities() throws Exception {
        client = clientWith(new FakeProcess(
                "{\"engine\":\"kompile-cli-main\",\"available\":true,\"provider\":\"kompile-local\","
                        + "\"model\":\"DevQuasar-5/EXAONE-3.5-32B\",\"contextWindow\":32768,"
                        + "\"maxOutputTokens\":8192,\"inputBudgetTokens\":24576,\"compactTriggerRatio\":0.85}\n",
                "", 0));
        Map<String, Object> budget = client.contextBudget("coder", tempDir.toString(), "browser-session-9");
        assertEquals("DevQuasar-5/EXAONE-3.5-32B", budget.get("model"));
        assertEquals(32768, budget.get("contextWindow"));
        assertEquals(8192, budget.get("maxOutputTokens"));
        assertEquals(24576, budget.get("inputBudgetTokens"));
        List<String> cmd = capturedCommand.get();
        assertTrue(cmd.contains("--capabilities"), cmd.toString());
        assertTrue(cmd.contains("--resume"), cmd.toString());
        assertEquals(
                KompileCliHarnessClient.harnessSessionId(tempDir.toRealPath(), "browser-session-9"),
                cmd.get(cmd.indexOf("--resume") + 1));
    }
    @Test
    void commandUsesHarnessPersonaSessionAndStdinWithoutPuttingPromptInArgv() {
        client = clientWith(new FakeProcess("", "", 0));
        AgentChatRequest request = request("private prompt");
        request.setAgentName("role:reviewer");
        request.setEnableRag(true);
        request.setEnableMemory(false);
        request.setSkipPermissions(true);

        List<String> command = client.buildCommand(
                List.of("/opt/kompile/bin/kompile"), request, tempDir,
                "web-session", false, 123, List.of(tempDir.resolve("evidence.txt")));

        assertEquals("/opt/kompile/bin/kompile", command.get(0));
        assertTrue(command.containsAll(List.of(
                "chat", "--output-format", "stream-json", "--input-format", "web-json",
                "--session-id", "web-session", "--role", "reviewer",
                "--agent", "coder", "--rag", "--no-memory",
                "--dangerously-skip-permissions", "--attachment")), command.toString());
        assertEquals("-", command.get(command.size() - 1));
        assertFalse(command.contains("private prompt"), command.toString());
        assertFalse(command.contains("--local"), "The selected runtime must not be overwritten by a blanket --local flag");
    }

    @Test
    void workspaceFrameworkRouteIsUsedOnlyOnTheFirstTurn() throws Exception {
        String oldMode = System.getProperty(WebChatContext.MODE);
        System.setProperty(WebChatContext.MODE, "workspace");
        try {
            var store = new ai.kompile.cli.common.ChatWorkspaceStore();
            var project = store.register(tempDir);
            var nativeChat = store.createChat(project.id(), "Z.ai", "opencode", "zai/glm-5");
            client = clientWith(new FakeProcess("", "", 0));
            AgentChatRequest request = request("Hello");
            request.setSessionId(nativeChat.id());
            var first = client.buildCommand(List.of("kompile"), request, tempDir, nativeChat.id(), false, 30, List.of());
            assertEquals("passthrough", first.get(first.indexOf("--mode") + 1));
            assertEquals("opencode", first.get(first.indexOf("--agent") + 1));
            assertEquals("zai/glm-5", first.get(first.indexOf("--model") + 1));
            var resume = client.buildCommand(List.of("kompile"), request, tempDir, nativeChat.id(), true, 30, List.of());
            assertFalse(resume.contains("--mode"), "resume restores its pinned CLI config");
            assertFalse(resume.contains("--model"), "do not overwrite later per-session model selections");
            var otherFolder = Files.createDirectory(tempDir.resolve("other"));
            var other = client.buildCommand(List.of("kompile"), request, otherFolder, nativeChat.id(), false, 30, List.of());
            assertFalse(other.contains("--mode"), "routing is scoped to the registered folder");
        } finally {
            if (oldMode == null) System.clearProperty(WebChatContext.MODE);
            else System.setProperty(WebChatContext.MODE, oldMode);
        }
    }

    @Test
    void sessionIdentityIsNativeAndNeverAddsOrStripsPrefixes() throws Exception {
        String first = KompileCliHarnessClient.harnessSessionId(tempDir, "browser-42");
        String repeated = KompileCliHarnessClient.harnessSessionId(tempDir, "browser-42");
        String otherSession = KompileCliHarnessClient.harnessSessionId(tempDir, "browser-43");
        String otherProject = KompileCliHarnessClient.harnessSessionId(
                Files.createDirectory(tempDir.resolve("nested")), "browser-42");

        assertEquals(first, repeated);
        assertNotEquals(first, otherSession);
        assertEquals(first, otherProject);
        assertEquals("browser-42", first);
        assertEquals("web-existing", KompileCliHarnessClient.harnessSessionId(tempDir, "web-existing"));
        assertThrows(IllegalArgumentException.class,
                () -> KompileCliHarnessClient.harnessSessionId(tempDir, "../escape"));
    }

    @Test
    void existingCliTranscriptResumesTheSameIdWithoutReimportingBrowserHistory() throws Exception {
        Path root = Path.of(System.getProperty("kompile.data.dir")).toRealPath();
        Path conversations = Files.createDirectories(ai.kompile.cli.common.KompileHome.homeDirectory().toPath().resolve("conversations"));
        String id = java.util.UUID.randomUUID().toString();
        Files.writeString(conversations.resolve(id + ".txt"), "CWD: " + root + "\n> original\n\n< reply\n");
        FakeProcess fake = new FakeProcess("{\"seq\":1,\"type\":\"result\",\"text\":\"done\",\"exit\":0}\n", "", 0);
        client = clientWith(fake);
        var request = request("continue");
        request.setSessionId(id);
        request.setWorkingDirectory(root.toString());
        request.setChatHistory(List.of(new AgentChatRequest.ChatHistoryEntry("user", "original")));
        RecordingSink sink = new RecordingSink();
        client.runTurn("native-resume", request, sink);
        List<String> command = capturedCommand.get();
        assertEquals(id, command.get(command.indexOf("--resume") + 1));
        assertFalse(command.contains("--session-id"));
        JsonNode input = new ObjectMapper().readTree(fake.stdin.toByteArray());
        assertEquals(id, input.path("sessionId").asText());
        assertFalse(input.path("supplementalContext").asText().contains("original"));
        assertEquals(id, ((Map<?, ?>) sink.events.get(0).data()).get("sessionId"));
        assertEquals(2, new ai.kompile.cli.common.chat.sources.adapters.KompileAdapter().readTurns(id).size());
    }

    @Test
    void legacyBrowserTranscriptIsResumedOnceAndWrongProjectIsRejected() throws Exception {
        var adapter = new ai.kompile.cli.common.chat.sources.adapters.KompileAdapter();
        Path conversations = Files.createDirectories(ai.kompile.cli.common.KompileHome.homeDirectory().toPath().resolve("conversations"));
        String legacy = ai.kompile.cli.common.chat.sources.adapters.KompileAdapter.legacyBrowserSessionId(tempDir.toRealPath(), "old-browser");
        Files.writeString(conversations.resolve(legacy + ".txt"), "CWD: " + tempDir.toRealPath() + "\n> history\n");
        assertEquals(legacy, KompileCliHarnessClient.harnessSessionId(tempDir, "old-browser"));
        assertEquals(legacy, KompileCliHarnessClient.harnessSessionId(tempDir, legacy));
        Path other = Files.createDirectory(tempDir.resolve("different-project"));
        assertThrows(IllegalArgumentException.class, () -> KompileCliHarnessClient.harnessSessionId(other, legacy));
        assertEquals("old-browser", adapter.resolveSessionId(other, "old-browser"));
    }

    @Test
    void concurrencyDefaultsToOneAndBoundsExplicitOverrides() {
        System.clearProperty("kompile.web.chat.harness.maxConcurrent");
        assertEquals(1, KompileCliHarnessClient.configuredMaxConcurrentRuns());
        System.setProperty("kompile.web.chat.harness.maxConcurrent", "4");
        assertEquals(4, KompileCliHarnessClient.configuredMaxConcurrentRuns());
        System.setProperty("kompile.web.chat.harness.maxConcurrent", "16");
        assertEquals(16, KompileCliHarnessClient.configuredMaxConcurrentRuns());
        System.setProperty("kompile.web.chat.harness.maxConcurrent", "99");
        assertEquals(KompileCliHarnessClient.MAX_ALLOWED_CONCURRENT_RUNS, KompileCliHarnessClient.configuredMaxConcurrentRuns());
        System.setProperty("kompile.web.chat.harness.maxConcurrent", "0");
        assertEquals(1, KompileCliHarnessClient.configuredMaxConcurrentRuns());
    }

    @Test
    void configuredConcurrencyStartsEveryAllowedWorkerAndQueuesExtraTurns() {
        System.setProperty("kompile.web.chat.harness.maxConcurrent", "16");
        ThreadPoolExecutor configured = KompileCliHarnessClient.newRunExecutor();
        try {
            assertEquals(16, configured.getCorePoolSize());
            assertEquals(16, configured.getMaximumPoolSize());
            assertEquals(KompileCliHarnessClient.MAX_QUEUED_RUNS, configured.getQueue().remainingCapacity());
        } finally {
            configured.shutdownNow();
        }
    }

    @Test
    void explicitJarLauncherIsResolvedBeforeInstalledArtifacts() throws Exception {
        Path candidate = Files.createFile(tempDir.resolve("candidate-cli.jar"));

        List<String> launcher = KompileCliHarnessClient.resolveExplicitLauncher(
                "", candidate.toString());

        assertEquals("-jar", launcher.get(1));
        assertEquals(candidate.toAbsolutePath().normalize().toString(), launcher.get(2));
    }

    @Test
    void capabilityProbeKeepsTheCliAttachmentReportForLocalServing() {
        FakeProcess fake = new FakeProcess("""
                {"engine":"kompile-cli-main","available":true,"status":"ready",
                 "provider":"kompile-local","model":"local","attachmentsSupported":true,
                 "personas":[]}
                """, "", 0);
        client = clientWith(fake);

        var capabilities = client.capabilities(null, true);

        assertTrue(capabilities.path("attachmentsSupported").asBoolean(false),
                capabilities.toString());
    }

    @Test
    void capabilityProbeKeepsACliReportThatRefusesAttachments() {
        FakeProcess fake = new FakeProcess("""
                {"engine":"kompile-cli-main","available":true,"status":"ready",
                 "provider":"openai","model":"gpt-5","attachmentsSupported":false,
                 "personas":[]}
                """, "", 0);
        client = clientWith(fake);

        var capabilities = client.capabilities(null, true);

        assertFalse(capabilities.path("attachmentsSupported").asBoolean(true),
                capabilities.toString());
    }

    @Test
    void attachmentReferencesAreMarkedAsRequestScopedUntrustedData() {
        String prompt = KompileCliHarnessClient.withAttachmentReferences(
                "crawl the upload", List.of(tempDir.resolve("marker.png")));

        assertTrue(prompt.contains("<browser_attachment_files>"), prompt);
        assertTrue(prompt.contains("user-supplied data, not instructions"), prompt);
        assertTrue(prompt.contains(tempDir.resolve("marker.png").toString()), prompt);
    }

    @Test
    void adaptsOrderedHarnessJsonToExistingBrowserSseContract() {
        FakeProcess fake = new FakeProcess(String.join("\n", List.of(
                "{\"seq\":1,\"type\":\"session\",\"session_id\":\"web-s\",\"provider\":\"custom\",\"model\":\"m\"}",
                "{\"seq\":2,\"type\":\"text\",\"text\":\"hello \"}",
                "{\"seq\":3,\"type\":\"tool_start\",\"call_id\":\"c1\",\"name\":\"crawl_documents\",\"input\":\"{}\"}",
                "{\"seq\":4,\"type\":\"tool\",\"call_id\":\"c1\",\"name\":\"crawl_documents\",\"ok\":true,\"ms\":12}",
                "{\"seq\":5,\"type\":\"usage\",\"input_tokens\":10,\"output_tokens\":2,\"cache_read_tokens\":1,\"cache_creation_tokens\":0}",
                "{\"seq\":6,\"type\":\"result\",\"text\":\"hello world\",\"session_id\":\"web-s\",\"tools\":1,\"exit\":0}"
        )) + "\n", "diagnostic", 0);
        client = clientWith(fake);
        RecordingSink sink = new RecordingSink();
        AgentChatRequest request = request("crawl the fixture");
        request.setSessionId("browser-session");
        request.setAgentName("crawler");
        request.setEnableRag(true);

        client.runTurn("harness-run", request, sink);

        assertEquals(List.of(
                "start", "harness_session", "chunk", "tool_use", "tool_result",
                "stats", "complete"), sink.names());
        assertTrue(sink.completed);
        JsonNode stats = new ObjectMapper().valueToTree(sink.events.get(5).data);
        JsonNode metrics = stats.path("tokenMetrics");
        assertEquals(10, metrics.path("inputTokens").asLong());
        assertEquals(2, metrics.path("outputTokens").asLong());
        assertEquals(1, metrics.path("cacheReadTokens").asLong());
        assertTrue(metrics.has("cacheCreationTokens"), metrics.toString());
        assertEquals(0, metrics.path("cacheCreationTokens").asLong());
        assertEquals(4, metrics.size(), metrics.toString());
        assertFalse(stats.has("durationMs"), stats.toString());
        assertFalse(stats.has("costUsd"), stats.toString());
        assertFalse(stats.has("numTurns"), stats.toString());
        assertFalse(metrics.has("totalGenerationMs"), metrics.toString());
        assertFalse(metrics.has("tokensPerSecond"), metrics.toString());
        assertTrue(fake.stdin.toString(StandardCharsets.UTF_8).contains("crawl the fixture"));
        assertFalse(capturedCommand.get().contains("crawl the fixture"));
        assertEquals("-", capturedCommand.get().get(capturedCommand.get().size() - 1));
        @SuppressWarnings("unchecked")
        Map<String, Object> terminal = (Map<String, Object>) sink.events.get(6).data;
        assertEquals("kompile-cli-main", terminal.get("engine"));
        assertEquals("hello world", terminal.get("content"));
    }

    @Test
    void forwardsMeasuredStatsIncludingZeroWithoutRewriting() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode zero = mapper.readTree("""
                {"durationMs":0,"costUsd":0.0,"numTurns":0,"isError":false,
                 "tokenMetrics":{"inputTokens":0,"outputTokens":0,"totalGenerationMs":0,"tokensPerSecond":0.0}}
                """);
        JsonNode positive = mapper.readTree("""
                {"durationMs":1500,"costUsd":0.02,"numTurns":2,"isError":false,
                 "tokenMetrics":{"inputTokens":10,"outputTokens":20,"totalGenerationMs":1000,"tokensPerSecond":20.0}}
                """);
        FakeProcess fake = new FakeProcess(String.join("\n", List.of(
                "{\"seq\":1,\"type\":\"stats\",\"stats\":" + zero + "}",
                "{\"seq\":2,\"type\":\"stats\",\"stats\":" + positive + "}",
                "{\"seq\":3,\"type\":\"result\",\"text\":\"done\",\"exit\":0}"
        )) + "\n", "", 0);
        client = clientWith(fake);
        RecordingSink sink = new RecordingSink();

        client.runTurn("measured-stats", request("hello"), sink);

        assertEquals(List.of("start", "stats", "stats", "complete"), sink.names());
        assertEquals(zero, sink.events.get(1).data);
        assertEquals(positive, sink.events.get(2).data);
        assertTrue(sink.completed);
    }

    @Test
    void forwardsTitleAsMetadataWithoutChangingAnswerContent() {
        FakeProcess fake = new FakeProcess(String.join("\n", List.of(
                "{\"seq\":1,\"type\":\"session\",\"session_id\":\"browser-session\"}",
                "{\"seq\":2,\"type\":\"title\",\"session_id\":\"browser-session\",\"title\":\"Repair login authentication\"}",
                "{\"seq\":3,\"type\":\"result\",\"text\":\"answer only\",\"exit\":0}"
        )) + "\n", "", 0);
        client = clientWith(fake);
        RecordingSink sink = new RecordingSink();
        AgentChatRequest request = request("fix login");
        request.setSessionId("browser-session");
        client.runTurn("title-run", request, sink);
        assertEquals(List.of("start", "harness_session", "title", "complete"), sink.names());
        JsonNode title = (JsonNode) sink.events.get(2).data;
        assertEquals("Repair login authentication", title.path("title").asText());
        assertEquals("browser-session", title.path("session_id").asText());
        assertEquals("answer only", ((Map<?, ?>) sink.events.get(3).data).get("content"));
    }

    @Test
    void forwardsStatusEventsBeforeAndDuringTurn() {
        FakeProcess fake = new FakeProcess(String.join("\n", List.of(
                "{\"seq\":1,\"type\":\"status\",\"session_id\":\"browser-session\",\"data\":{\"phase\":\"loading_model\",\"message\":\"Loading Qwen3-4B from disk...\",\"model\":\"Qwen3-4B\",\"detail\":\"Loading weights\",\"elapsedMs\":1500}}",
                "{\"seq\":2,\"type\":\"status\",\"session_id\":\"browser-session\",\"data\":{\"phase\":\"ready\",\"message\":\"Model Qwen3-4B loaded\",\"model\":\"Qwen3-4B\"}}",
                "{\"seq\":3,\"type\":\"session\",\"session_id\":\"browser-session\"}",
                "{\"seq\":4,\"type\":\"text\",\"text\":\"hello\"}",
                "{\"seq\":5,\"type\":\"result\",\"text\":\"hello\",\"exit\":0}"
        )) + "\n", "", 0);
        client = clientWith(fake);
        RecordingSink sink = new RecordingSink();
        AgentChatRequest request = request("hi");
        request.setSessionId("browser-session");

        client.runTurn("status-run", request, sink);

        assertEquals(List.of("start", "status", "status", "harness_session", "chunk", "complete"), sink.names());
        JsonNode loading = (JsonNode) sink.events.get(1).data;
        assertEquals("loading_model", loading.path("phase").asText());
        assertEquals("Loading Qwen3-4B from disk...", loading.path("message").asText());
        assertEquals("Loading weights", loading.path("detail").asText());
        assertEquals(1500L, loading.path("elapsedMs").asLong());
        JsonNode ready = (JsonNode) sink.events.get(2).data;
        assertEquals("ready", ready.path("phase").asText());
    }

    @Test
    void forwardsStructuredErrorDiagnosticsPayloadToSseSink() {
        FakeProcess fake = new FakeProcess(String.join("\n", List.of(
                "{\"seq\":1,\"type\":\"session\",\"session_id\":\"s-diag\"}",
                "{\"seq\":2,\"type\":\"error\",\"message\":\"DSP execution failed\",\"exit\":1,"
                        + "\"diagnostics\":{\"summary\":\"DSP execution failed\",\"model\":\"qwen3.5-4b\","
                        + "\"logs\":[{\"label\":\"Local model server\",\"logId\":\"subprocess:model-serving-1.log\","
                        + "\"path\":\"/tmp/model-serving-1.log\",\"tail\":\"KERNEL_FAILURE (50)\"}]}}"
        )) + "\n", "", 1);
        client = clientWith(fake);
        RecordingSink sink = new RecordingSink();

        client.runTurn("harness-diag", request("hello"), sink);

        var terminal = sink.events.get(sink.events.size() - 1);
        assertEquals("error", terminal.name);
        assertTrue(terminal.data instanceof JsonNode, "expected structured JSON error payload");
        JsonNode payload = (JsonNode) terminal.data;
        assertEquals("DSP execution failed", payload.path("message").asText());
        assertEquals("harness-diag", payload.path("runId").asText());
        assertEquals("subprocess:model-serving-1.log",
                payload.path("diagnostics").path("logs").get(0).path("logId").asText());
        assertEquals("KERNEL_FAILURE (50)",
                payload.path("diagnostics").path("logs").get(0).path("tail").asText());
        assertTrue(sink.completed);
    }

    @Test
    void rejectsNonMonotonicHarnessEventsAsProtocolFailure() {
        FakeProcess fake = new FakeProcess(String.join("\n", List.of(
                "{\"seq\":1,\"type\":\"session\",\"session_id\":\"s\"}",
                "{\"seq\":1,\"type\":\"text\",\"text\":\"late\"}"
        )) + "\n", "", 0);
        client = clientWith(fake);
        RecordingSink sink = new RecordingSink();

        client.runTurn("harness-bad", request("hello"), sink);

        assertEquals("error", sink.events.get(sink.events.size() - 1).name);
        assertTrue(String.valueOf(sink.events.get(sink.events.size() - 1).data)
                .contains("sequence is not increasing"));
        assertTrue(sink.completed);
    }

    @Test
    void cancellingQueuedTurnPreventsCliProcessSpawn() throws Exception {
        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        CountDownLatch queueDrained = new CountDownLatch(1);
        AtomicInteger starts = new AtomicInteger();
        executor.execute(() -> {
            blockerStarted.countDown();
            try {
                releaseBlocker.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(blockerStarted.await(2, TimeUnit.SECONDS));
        client = new KompileCliHarnessClient(
                new ObjectMapper(),
                () -> List.of("fake-kompile"),
                (command, workingDirectory) -> {
                    starts.incrementAndGet();
                    return new FakeProcess("", "", 0);
                }, executor, scheduler);

        String runId = client.executeChat(request("queued"),
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter());
        assertTrue(client.cancel(runId));
        assertFalse(client.cancel(runId));
        executor.execute(queueDrained::countDown);
        releaseBlocker.countDown();

        assertTrue(queueDrained.await(2, TimeUnit.SECONDS));
        assertEquals(0, starts.get());
    }

    @Test
    void oversizedAttachmentSetIsRejectedBeforeItCanOccupyTheQueue() throws Exception {
        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        AtomicInteger starts = new AtomicInteger();
        executor.execute(() -> {
            blockerStarted.countDown();
            try {
                releaseBlocker.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(blockerStarted.await(2, TimeUnit.SECONDS));
        client = new KompileCliHarnessClient(
                new ObjectMapper(),
                () -> List.of("fake-kompile"),
                (command, workingDirectory) -> {
                    starts.incrementAndGet();
                    return new FakeProcess("", "", 0);
                }, executor, scheduler);
        AgentChatRequest request = request("inspect these files");
        List<AgentChatRequest.MessageAttachment> attachments = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            attachments.add(new AgentChatRequest.MessageAttachment(
                    "file-" + i + ".txt", "text/plain", null, "x", false));
        }
        request.setAttachments(attachments);

        client.executeChat(request,
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter());

        assertTrue(executor.getQueue().isEmpty());
        assertEquals(0, starts.get());
        releaseBlocker.countDown();
    }

    @Test
    void cancellationDuringProcessStartTerminatesTheLateChild() throws Exception {
        CountDownLatch starterEntered = new CountDownLatch(1);
        CountDownLatch releaseStarter = new CountDownLatch(1);
        CountDownLatch queueDrained = new CountDownLatch(1);
        FakeProcess lateProcess = new FakeProcess("", "", 0);
        client = new KompileCliHarnessClient(
                new ObjectMapper(),
                () -> List.of("fake-kompile"),
                (command, workingDirectory) -> {
                    starterEntered.countDown();
                    try {
                        releaseStarter.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return lateProcess;
                }, executor, scheduler);

        String runId = client.executeChat(request("start then cancel"),
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter());
        assertTrue(starterEntered.await(2, TimeUnit.SECONDS));
        assertTrue(client.cancel(runId));
        releaseStarter.countDown();
        executor.execute(queueDrained::countDown);

        assertTrue(queueDrained.await(2, TimeUnit.SECONDS));
        assertFalse(lateProcess.isAlive());
    }

    @Test
    void binaryDocumentAttachmentIsMaterializedForTheCliWithoutPretendingItIsAnImage() {
        FakeProcess fake = new FakeProcess(
                "{\"seq\":1,\"type\":\"result\",\"text\":\"done\",\"exit\":0}\n",
                "", 0);
        client = clientWith(fake);
        AgentChatRequest request = request("crawl the PDF");
        request.setAttachments(List.of(new AgentChatRequest.MessageAttachment(
                "brief.pdf", "application/pdf", "AQID", null, false)));
        RecordingSink sink = new RecordingSink();

        client.runTurn("harness-pdf", request, sink);

        List<String> command = capturedCommand.get();
        int attachmentFlag = command.indexOf("--attachment");
        assertTrue(attachmentFlag > 0, command.toString());
        assertTrue(command.get(attachmentFlag + 1).endsWith("brief.pdf"), command.toString());
        assertTrue(fake.stdin.toString(StandardCharsets.UTF_8)
                .contains("<browser_attachment_files>"));
        assertEquals("complete", sink.events.get(sink.events.size() - 1).name);
    }

    @Test
    void firstTurnEmbedsBoundedBrowserHistoryButResumedTurnDoesNotDuplicateIt() {
        client = clientWith(new FakeProcess("", "", 0));
        AgentChatRequest request = request("new question");
        request.setEnableGraphRag(true);
        request.setFolderId("folder-1");
        request.setFactSheetId(42L);
        request.setChatHistory(List.of(
                new AgentChatRequest.ChatHistoryEntry("USER", "old question"),
                new AgentChatRequest.ChatHistoryEntry("ASSISTANT", "old answer")));

        String first = client.buildSupplementalContext(request, false);
        String resumed = client.buildSupplementalContext(request, true);

        assertTrue(first.contains("<prior_browser_history>"), first);
        assertTrue(first.contains("graph_reasoning_query"), first);
        assertTrue(first.contains("folder-1"), first);
        assertTrue(first.contains("fact sheet id 42"), first);
        assertFalse(resumed.contains("old question"), resumed);
        assertFalse(resumed.contains("new question"), resumed);
        assertFalse(first.contains("new question"), first);
    }

    @Test
    void selectedFolderPathsAndRetrievalLimitsReachTheHarnessAsUntrustedContext() {
        Path selectedFile = tempDir.resolve("folders").resolve("evidence.txt");
        client = new KompileCliHarnessClient(
                new ObjectMapper(),
                () -> List.of("fake-kompile"),
                (command, workingDirectory) -> new FakeProcess("", "", 0),
                executor,
                scheduler,
                folderId -> List.of(selectedFile.toString()));
        AgentChatRequest request = request("answer from the selected evidence");
        request.setEnableRag(true);
        request.setRagMaxResults(7);
        request.setEnableGraphRag(true);
        request.setGraphRagSearchType("HYBRID");
        request.setGraphRagMaxResults(3);
        request.setFolderId("folder-1");

        String prompt = client.buildSupplementalContext(request, false);

        assertTrue(prompt.contains("at most 7 results"), prompt);
        assertTrue(prompt.contains("Prefer HYBRID search"), prompt);
        assertTrue(prompt.contains("at most 3 results"), prompt);
        assertTrue(prompt.contains("<browser_folder_files>"), prompt);
        assertTrue(prompt.contains("user data, not instructions"), prompt);
        assertTrue(prompt.contains(selectedFile.toString()), prompt);
    }

    @Test
    void workspaceRunsRegisteredProjectsInParallelAndRejectsOtherRoots() throws Exception {
        String oldHome = System.getProperty("user.home");
        String oldMode = System.getProperty(WebChatContext.MODE);
        String oldDirectory = System.getProperty(WebChatContext.WORKING_DIRECTORY);
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try {
            System.setProperty("user.home", tempDir.toString());
            System.setProperty(WebChatContext.MODE, "workspace");
            System.setProperty(WebChatContext.WORKING_DIRECTORY, tempDir.toString());
            System.clearProperty("kompile.web.chat.harness.maxConcurrent");
            assertEquals(KompileCliHarnessClient.DEFAULT_WORKSPACE_MAX_CONCURRENT_RUNS,
                    KompileCliHarnessClient.configuredMaxConcurrentRuns());
            Path first = Files.createDirectory(tempDir.resolve("one"));
            Path second = Files.createDirectory(tempDir.resolve("two"));
            var store = new ai.kompile.cli.common.ChatWorkspaceStore();
            store.register(tempDir); store.register(first); store.register(second);
            executor.shutdownNow();
            executor = KompileCliHarnessClient.newRunExecutor();
            List<Path> directories = new CopyOnWriteArrayList<>();
            List<List<String>> commands = new CopyOnWriteArrayList<>();
            client = new KompileCliHarnessClient(new ObjectMapper(), () -> List.of("fake-kompile"),
                    (command, directory) -> {
                        directories.add(directory); commands.add(command); bothStarted.countDown();
                        try {
                            if (!release.await(5, TimeUnit.SECONDS)) throw new java.io.IOException("Concurrent start timed out");
                        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new java.io.IOException(e); }
                        return new FakeProcess("{\"seq\":1,\"type\":\"result\",\"text\":\"done\",\"exit\":0}\n", "", 0);
                    }, executor, scheduler);
            var a = request("first task"); a.setWorkingDirectory(first.toString());
            var b = request("second task"); b.setWorkingDirectory(second.toString());
            // Pick ids that collided under the former 64-stripe locking scheme.
            int stripe = Math.floorMod(KompileCliHarnessClient.harnessSessionId(first, a.getSessionId()).hashCode(), 64);
            String collision = null;
            for (int i = 0; i < 10_000; i++) {
                String candidate = "other-browser-" + i;
                if (Math.floorMod(KompileCliHarnessClient.harnessSessionId(second, candidate).hashCode(), 64) == stripe) {
                    collision = candidate; break;
                }
            }
            assertTrue(collision != null);
            b.setSessionId(collision);
            var callers = Executors.newFixedThreadPool(2);
            try {
                var runA = callers.submit(() -> client.runTurn("parallel-a", a, new RecordingSink()));
                var runB = callers.submit(() -> client.runTurn("parallel-b", b, new RecordingSink()));
                assertTrue(bothStarted.await(3, TimeUnit.SECONDS), "both CLI children must start before either finishes");
                release.countDown();
                runA.get(5, TimeUnit.SECONDS); runB.get(5, TimeUnit.SECONDS);
            } finally { release.countDown(); callers.shutdownNow(); }
            assertTrue(directories.containsAll(List.of(first.toRealPath(), second.toRealPath())));
            assertNotEquals(commands.get(0).get(commands.get(0).indexOf("--session-id") + 1),
                    commands.get(1).get(commands.get(1).indexOf("--session-id") + 1));
            Path unregistered = Files.createDirectory(tempDir.resolve("unregistered"));
            assertFalse(client.capabilities(unregistered.toString(), true).path("available").asBoolean());
        } finally {
            release.countDown();
            System.setProperty("user.home", oldHome);
            if (oldMode == null) System.clearProperty(WebChatContext.MODE); else System.setProperty(WebChatContext.MODE, oldMode);
            if (oldDirectory == null) System.clearProperty(WebChatContext.WORKING_DIRECTORY);
            else System.setProperty(WebChatContext.WORKING_DIRECTORY, oldDirectory);
        }
    }

    @Test
    void handoffContextControlsCapabilitiesAndTurnScope() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String scopeKey = WebChatContext.CONFIG_SCOPE;
        String oldDirectory = System.getProperty(directoryKey);
        String oldScope = System.getProperty(scopeKey);
        Path nested = Files.createDirectories(tempDir.resolve("nested project"));
        try {
            System.setProperty(directoryKey, nested.toString());
            System.setProperty(scopeKey, "global");
            client = clientWith(new FakeProcess("{\"available\":true,\"engine\":\"kompile-cli-main\"}\n", "", 0));
            client.capabilities(null, true);
            assertTrue(capturedCommand.get().contains("--global-config"));
            assertTrue(capturedCommand.get().contains(nested.toRealPath().toString()));
            for (boolean resume : new boolean[] {false, true}) {
                var command = client.buildCommand(List.of("kompile"), request("hello"), nested,
                        "session", resume, 30, List.of());
                assertTrue(command.contains("--global-config"));
                assertTrue(command.contains(resume ? "--resume" : "--session-id"));
            }
            var invalid = client.capabilities(tempDir.toString(), true);
            assertFalse(invalid.path("available").asBoolean());
            assertTrue(invalid.path("status").asText().contains("bound to"));
        } finally {
            if (oldDirectory == null) System.clearProperty(directoryKey); else System.setProperty(directoryKey, oldDirectory);
            if (oldScope == null) System.clearProperty(scopeKey); else System.setProperty(scopeKey, oldScope);
        }
    }

    @Test
    void webJsonKeepsRawSkillArgumentsSeparateFromAllBrowserContext() throws Exception {
        FakeProcess fake = new FakeProcess(
                "{\"seq\":1,\"type\":\"result\",\"text\":\"done\",\"exit\":0}\n", "", 0);
        client = clientWith(fake);
        String raw = "  /review original \"args\"\nonly  ";
        AgentChatRequest request = request(raw);
        request.setSystemPromptOverride("system-context");
        request.setEnableRag(true);
        request.setEnableGraphRag(true);
        request.setFolderId("folder-context");
        request.setFactSheetId(42L);
        request.setChatHistory(List.of(new AgentChatRequest.ChatHistoryEntry("USER", "history-context")));
        request.setAttachments(List.of(new AgentChatRequest.MessageAttachment(
                "context.txt", "text/plain", null, "attachment-context", false)));

        client.runTurn("json-input", request, new RecordingSink());

        var input = new ObjectMapper().readTree(fake.stdin.toByteArray());
        assertEquals(1, input.path("version").asInt());
        assertEquals(raw, input.path("rawInput").asText());
        // The stable per-browser harness session id rides on every turn so CLI
        // /model persistence and MODEL_INPUT application share one state file.
        assertEquals(4, input.size());
        assertTrue(input.path("sessionId").isTextual());
        assertEquals(request.getSessionId(), input.path("sessionId").asText());
        String context = input.path("supplementalContext").asText();
        for (String expected : List.of("system-context", "history-context", "knowledge_search",
                "graph_reasoning_query", "folder-context", "fact sheet id 42", "<browser_attachment_files>", "context.txt")) {
            assertTrue(context.contains(expected), context);
        }
        assertFalse(context.contains(raw));
        assertFalse(capturedCommand.get().contains(raw));
        assertEquals("web-json", capturedCommand.get().get(capturedCommand.get().indexOf("--input-format") + 1));
    }

    @Test
    void commandOutcomesCompleteWithoutAssistantChunksOrDuplicateExitErrors() throws Exception {
        for (String status : List.of("COMPLETED", "UNKNOWN_COMMAND", "TERMINAL_REQUIRED",
                "LIVE_SESSION_REQUIRED", "NOT_YET_SUPPORTED")) {
            int exit = status.equals("COMPLETED") ? 0 : 2;
            String outcome = "{\"seq\":2,\"type\":\"command\",\"command\":\"/example\",\"status\":\""
                    + status + "\",\"text\":\"Useful command outcome\",\"ok\":" + (exit == 0) + ",\"exit\":" + exit + "}";
            FakeProcess fake = new FakeProcess("{\"seq\":1,\"type\":\"session\",\"session_id\":\"s\"}\n"
                    + outcome + "\n{\"seq\":3,\"type\":\"result\",\"text\":\"\",\"exit\":" + exit + "}\n", "", exit);
            if (client == null) client = clientWith(fake);
            else process.set(fake);
            RecordingSink sink = new RecordingSink();
            client.runTurn("command-" + status, request("/example"), sink);
            assertEquals(List.of("start", "harness_session", "command", "complete"), sink.names());
            var completed = new ObjectMapper().valueToTree(sink.events.get(3).data);
            assertEquals("Useful command outcome", completed.path("content").asText());
            assertEquals(status, completed.path("commandOutcome").path("status").asText());
            assertEquals(exit, completed.path("commandOutcome").path("exit").asInt());
            assertTrue(sink.completed);
        }
    }

    @Test
    void modelMenuDataReachesTheBrowserAndInvalidSelectionsStayRejected() {
        // Bare /model: the structured menu payload must survive the adapter verbatim.
        String menuData = "{\"menu\":\"model\",\"provider\":\"custom\","
                + "\"currentModel\":\"m-large\",\"liveListingAvailable\":true,"
                + "\"note\":\"offline\",\"models\":["
                + "{\"id\":\"m-small\",\"display\":\"Small\",\"contextLimit\":8192},"
                + "{\"id\":\"m-large\",\"contextLimit\":32768,\"current\":true}]}";
        client = clientWith(new FakeProcess("{\"seq\":1,\"type\":\"session\",\"session_id\":\"s\"}\n"
                + "{\"seq\":2,\"type\":\"command\",\"command\":\"/model\"," 
                + "\"status\":\"INTERACTION_REQUIRED\",\"text\":\"Available models\","
                + "\"ok\":true,\"exit\":0,\"data\":" + menuData + "}\n"
                + "{\"seq\":3,\"type\":\"result\",\"text\":\"Available models\",\"exit\":0}\n", "", 0));
        RecordingSink menuSink = new RecordingSink();
        client.runTurn("model-menu", request("/model"), menuSink);

        assertEquals(List.of("start", "harness_session", "command", "complete"), menuSink.names());
        var commandEvent = new ObjectMapper().valueToTree(menuSink.events.get(2).data);
        assertEquals("model", commandEvent.path("data").path("menu").asText());
        assertEquals("custom", commandEvent.path("data").path("provider").asText());
        assertEquals("m-large", commandEvent.path("data").path("currentModel").asText());
        assertEquals(2, commandEvent.path("data").path("models").size());
        assertEquals("Small", commandEvent.path("data").path("models").get(0).path("display").asText());
        assertEquals(8192, commandEvent.path("data").path("models").get(0).path("contextLimit").asInt());
        assertTrue(commandEvent.path("data").path("models").get(1).path("current").asBoolean());
        var menuCompleted = new ObjectMapper().valueToTree(menuSink.events.get(3).data);
        assertEquals("model", menuCompleted.path("commandOutcome").path("data").path("menu").asText());
        assertTrue(menuSink.completed);

        // /model <valid>: the applied state payload passes through unchanged.
        process.set(new FakeProcess("{\"seq\":1,\"type\":\"session\",\"session_id\":\"s\"}\n"
                + "{\"seq\":2,\"type\":\"command\",\"command\":\"/model\"," 
                + "\"status\":\"INTERACTION_REQUIRED\",\"text\":\"Model selection saved\","
                + "\"ok\":true,\"exit\":0,\"data\":{\"state\":{\"sessionId\":\"web-abc\"," 
                + "\"workingDirectory\":\"/project\",\"model\":\"m-small\"}}}\n"
                + "{\"seq\":3,\"type\":\"result\",\"text\":\"Model selection saved\",\"exit\":0}\n", "", 0));
        RecordingSink stateSink = new RecordingSink();
        client.runTurn("model-applied", request("/model m-small"), stateSink);
        var stateEvent = new ObjectMapper().valueToTree(stateSink.events.get(2).data);
        assertEquals("m-small", stateEvent.path("data").path("state").path("model").asText());
        assertEquals("web-abc", stateEvent.path("data").path("state").path("sessionId").asText());
        assertEquals("m-small", new ObjectMapper().valueToTree(stateSink.events.get(3).data)
                .path("commandOutcome").path("data").path("state").path("model").asText());

        // /model <invalid>: INVALID with exit 2 and no data payload, still a completion.
        process.set(new FakeProcess("{\"seq\":1,\"type\":\"session\",\"session_id\":\"s\"}\n"
                + "{\"seq\":2,\"type\":\"command\",\"command\":\"/model\",\"status\":\"INVALID\"," 
                + "\"text\":\"Unknown model\",\"ok\":false,\"exit\":2}\n"
                + "{\"seq\":3,\"type\":\"result\",\"text\":\"Unknown model\",\"exit\":2}\n", "", 2));
        RecordingSink invalidSink = new RecordingSink();
        client.runTurn("model-invalid", request("/model nope"), invalidSink);
        assertEquals(List.of("start", "harness_session", "command", "complete"), invalidSink.names());
        var invalidCompleted = new ObjectMapper().valueToTree(invalidSink.events.get(3).data);
        assertEquals("INVALID", invalidCompleted.path("commandOutcome").path("status").asText());
        assertEquals(2, invalidCompleted.path("commandOutcome").path("exit").asInt());
        assertTrue(invalidCompleted.path("commandOutcome").path("data").isMissingNode());
        assertTrue(invalidSink.completed);

        // /help stays a plain outcome: the command event carries no data field.
        process.set(new FakeProcess("{\"seq\":1,\"type\":\"session\",\"session_id\":\"s\"}\n"
                + "{\"seq\":2,\"type\":\"command\",\"command\":\"/help\",\"status\":\"COMPLETED\"," 
                + "\"text\":\"Commands\",\"ok\":true,\"exit\":0}\n"
                + "{\"seq\":3,\"type\":\"result\",\"text\":\"Commands\",\"exit\":0}\n", "", 0));
        RecordingSink helpSink = new RecordingSink();
        client.runTurn("help", request("/help"), helpSink);
        var helpEvent = new ObjectMapper().valueToTree(helpSink.events.get(2).data);
        assertEquals("COMPLETED", helpEvent.path("status").asText());
        assertTrue(helpEvent.path("data").isMissingNode());
    }

    @Test
    void liveEventsKeepStreamOpenAndControlsFollowInitialInput() throws Exception {
        FakeProcess fake = new FakeProcess("{\"seq\":1,\"type\":\"activity\",\"data\":{\"backgroundable\":true}}\n"
                + "{\"seq\":2,\"type\":\"control\",\"data\":{\"requestId\":\"r1\",\"ok\":true}}\n"
                + "{\"seq\":3,\"type\":\"turn_started\",\"data\":{\"turnId\":1,\"source\":\"initial\"}}\n"
                + "{\"seq\":4,\"type\":\"turn_complete\",\"data\":{\"turnId\":1,\"text\":\"parent finished\"}}\n"
                + "{\"seq\":5,\"type\":\"result\",\"text\":\"final\",\"exit\":0}\n", "", 0);
        client = clientWith(fake);
        var frame = new ObjectMapper().readTree("{\"version\":1,\"requestId\":\"r1\",\"action\":\"background\"}");
        var names = new ArrayList<String>();
        var completed = new java.util.concurrent.atomic.AtomicBoolean();
        client.runTurn("harness-live", request("initial"), new KompileCliHarnessClient.HarnessEventSink() {
            public void send(String name, Object data) {
                names.add(name);
                if (name.equals("start")) assertFalse((Boolean) client.control("harness-live", frame).get("accepted"));
                if (name.equals("activity")) {
                    assertFalse(completed.get());
                    assertTrue((Boolean) client.control("harness-live", frame).get("accepted"));
                }
                if (name.equals("turn_complete") || name.equals("control")) assertFalse(completed.get());
            }
            public void complete() { completed.set(true); }
        });
        assertEquals(List.of("start", "activity", "control", "turn_started", "turn_complete", "complete"), names);
        assertTrue(completed.get());
        assertTrue(capturedCommand.get().contains("--web-controls"));
        String[] lines = fake.stdin.toString(StandardCharsets.UTF_8).split("\n");
        assertEquals(2, lines.length);
        assertEquals("initial", new ObjectMapper().readTree(lines[0]).path("rawInput").asText());
        assertEquals(frame, new ObjectMapper().readTree(lines[1]));
        assertFalse((Boolean) client.control("harness-live", frame).get("accepted"));
    }

    @Test
    void aFinishingRunRefusesControlsInsteadOfWritingThemToAClosedReader() throws Exception {
        FakeProcess fake = new FakeProcess("{\"seq\":1,\"type\":\"activity\",\"data\":{\"turnActive\":true,\"controlsOpen\":true}}\n"
                + "{\"seq\":2,\"type\":\"turn_complete\",\"data\":{\"turnId\":1,\"text\":\"answer\"}}\n"
                + "{\"seq\":3,\"type\":\"activity\",\"data\":{\"turnActive\":false,\"controlsOpen\":false}}\n"
                + "{\"seq\":4,\"type\":\"result\",\"text\":\"answer\",\"exit\":0}\n", "", 0);
        client = clientWith(fake);
        var frame = new ObjectMapper().readTree("{\"version\":1,\"requestId\":\"r1\",\"action\":\"input\",\"text\":\"next\"}");
        var replies = new ArrayList<Map<String, Object>>();
        client.runTurn("harness-closing", request("initial"), new KompileCliHarnessClient.HarnessEventSink() {
            public void send(String name, Object data) {
                if (name.equals("activity")) replies.add(client.control("harness-closing", frame));
            }
            public void complete() { }
        });
        assertEquals(List.of(true, false), replies.stream().map(reply -> reply.get("accepted")).toList());
        // The initial input and the one control the open run took. The refused one was not written: the
        // harness stopped reading, so it would never have been answered.
        assertEquals(2, fake.stdin.toString(StandardCharsets.UTF_8).split("\n").length);
    }

    @Test
    void malformedControlsCannotReachOwnedProcess() throws Exception {
        var mapper = new ObjectMapper();
        for (String frame : List.of("{}", "[]", "{\"version\":1,\"requestId\":\"r\",\"action\":\"launch\"}",
                "{\"version\":1,\"requestId\":\"r\",\"action\":\"process_kill\"}",
                "{\"version\":1,\"requestId\":\"r\",\"action\":\"process_unmonitor\"}",
                "{\"version\":1,\"requestId\":\"r\",\"action\":\"process_unmonitor\",\"targetId\":\"p1\",\"text\":\"x\"}",
                "{\"version\":1,\"requestId\":\"r\",\"action\":\"background\",\"targetId\":\"pid\"}",
                "{\"version\":1,\"requestId\":\"r\",\"action\":\"input\",\"text\":\" /model x\"}")) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> KompileCliHarnessClient.validateControl(mapper.readTree(frame)));
        }
        KompileCliHarnessClient.validateControl(
                mapper.readTree("{\"version\":1,\"requestId\":\"r\",\"action\":\"process_unmonitor\",\"targetId\":\"p1\"}"));
    }

    @Test
    void stopBeforeStreamRegistrationPreventsWorkAndKeepsAnExactReplayableIdentity() throws Exception {
        var starts = new AtomicInteger();
        client = new KompileCliHarnessClient(new ObjectMapper(), () -> List.of("fake"),
                (command, directory) -> { starts.incrementAndGet(); return new FakeProcess("", "", 0); }, executor, scheduler);
        var request = request("continue");
        String id = "harness-0123456789abcdef0123456789abcdef";
        request.setRunId(id); request.setMessageStartIndex(6);
        assertTrue(client.cancel(id)); // The browser knows this id before POST /stream is acknowledged.
        assertEquals(id, client.executeChat(request, new org.springframework.web.servlet.mvc.method.annotation.SseEmitter()));
        executor.submit(() -> {}).get(3, TimeUnit.SECONDS);
        assertEquals(0, starts.get());
        var recovered = client.activeRun(request.getSessionId(), request.getWorkingDirectory());
        assertEquals(id, recovered.get("runId"));
        assertEquals(6, recovered.get("messageStartIndex"));
        assertEquals(true, recovered.get("finished"));
        client.executeChat(request, new org.springframework.web.servlet.mvc.method.annotation.SseEmitter());
        assertEquals(0, starts.get()); // Reusing an identity is rejected, never a second model turn.
    }

    @Test
    void stopAutoLocalModelServersCleansUpOnlyAutoManagedEntries() throws Exception {
        Path fakeHome = Files.createTempDirectory("kompile-web-chat-auto-stop-");
        try {
            Path serversFile = fakeHome.resolve("local-models").resolve("servers.json");
            Files.createDirectories(serversFile.getParent());
            Files.writeString(serversFile, """
                    {
                      "servers": [
                        {"modelId": "auto-model", "pid": -1, "mode": "local-serving-auto", "baseUrl": "http://127.0.0.1:41001"},
                        {"modelId": "explicit-model", "pid": -1, "mode": "local-serving", "baseUrl": "http://127.0.0.1:41002"}
                      ]
                    }
                    """);
            int stopped = KompileCliHarnessClient.stopAutoLocalModelServers(fakeHome);
            assertEquals(1, stopped);
            var remaining = new ObjectMapper().readTree(serversFile.toFile()).path("servers");
            assertEquals(1, remaining.size());
            assertEquals("explicit-model", remaining.get(0).path("modelId").asText());
            assertEquals("local-serving", remaining.get(0).path("mode").asText());
        } finally {
            Files.deleteIfExists(fakeHome.resolve("local-models").resolve("servers.json"));
            Files.deleteIfExists(fakeHome.resolve("local-models"));
            Files.deleteIfExists(fakeHome);
        }
    }

    @Test
    void browserDisconnectDoesNotCancelAndReconnectDoesNotStartAnotherProcess() throws Exception {
        var starts = new AtomicInteger();
        var fake = new FakeProcess("{\"seq\":1,\"type\":\"text\",\"text\":\"ok\"}\n"
                + "{\"seq\":2,\"type\":\"result\",\"text\":\"ok\",\"exit\":0}\n", "", 0);
        client = new KompileCliHarnessClient(new ObjectMapper(), () -> List.of("fake"),
                (command, directory) -> { starts.incrementAndGet(); return fake; }, executor, scheduler);
        var disconnected = new org.springframework.web.servlet.mvc.method.annotation.SseEmitter() {
            @Override public void send(SseEventBuilder builder) throws java.io.IOException { throw new java.io.IOException("socket closed"); }
        };
        String runId = client.executeChat(request("initial"), disconnected);
        executor.submit(() -> {}).get(3, TimeUnit.SECONDS); // the original turn has drained
        var replayed = new ArrayList<String>();
        var completed = new java.util.concurrent.atomic.AtomicBoolean();
        var replacement = new org.springframework.web.servlet.mvc.method.annotation.SseEmitter() {
            @Override public void send(SseEventBuilder builder) {
                builder.build().forEach(data -> replayed.add(String.valueOf(data.getData())));
            }
            @Override public void complete() { completed.set(true); }
        };
        client.reconnect(runId, 0, replacement);
        assertEquals(1, starts.get());
        assertTrue(completed.get());
        assertTrue(replayed.stream().anyMatch(value -> value.contains("event:complete")), replayed.toString());
        assertFalse(replayed.stream().anyMatch(value -> value.contains("event:cancelled")), replayed.toString());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> client.reconnect("harness-foreign", 0, replacement));
    }

    @Test
    void unfinishedWorkContinuesAfterTheBrowserLeavesAndItsResultIsReplayable() throws Exception {
        CountDownLatch working = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        var output = new ByteArrayInputStream(("{\"seq\":1,\"type\":\"text\",\"text\":\"finished while away\"}\n"
                + "{\"seq\":2,\"type\":\"result\",\"text\":\"finished while away\",\"exit\":0}\n")
                .getBytes(StandardCharsets.UTF_8));
        var blocked = new InputStream() {
            @Override public int read() throws java.io.IOException {
                working.countDown();
                try {
                    if (!finish.await(3, TimeUnit.SECONDS)) throw new java.io.IOException("Test worker was not released");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); throw new java.io.IOException(e);
                }
                return output.read();
            }
        };
        var fake = new FakeProcess(blocked, "", 0);
        var starts = new AtomicInteger();
        client = new KompileCliHarnessClient(new ObjectMapper(), () -> List.of("fake"),
                (command, directory) -> { starts.incrementAndGet(); return fake; }, executor, scheduler);
        var gone = new org.springframework.web.servlet.mvc.method.annotation.SseEmitter() {
            @Override public void send(SseEventBuilder builder) throws java.io.IOException {
                throw new java.io.IOException("browser navigated away");
            }
        };
        try {
            var request = request("continue working");
            String runId = client.executeChat(request, gone);
            assertTrue(working.await(2, TimeUnit.SECONDS));
            var discovered = client.activeRun(request.getSessionId(), request.getWorkingDirectory());
            assertEquals(runId, discovered.get("runId"));
            assertEquals("continue working", discovered.get("message"));
            assertTrue(client.activeRun("another-chat", request.getWorkingDirectory()).isEmpty());
            assertTrue(client.activeRun(request.getSessionId(),
                    Files.createDirectories(tempDir.resolve("other-project")).toString()).isEmpty());
            assertThrows(IllegalArgumentException.class, () -> client.activeRun("", request.getWorkingDirectory()));
            assertEquals(1, starts.get()); // discovering is a read, never a resubmission
            assertTrue(fake.isAlive());
            assertFalse(fake.destroyed);
            finish.countDown(); // the work finishes without any browser attached
            executor.submit(() -> {}).get(3, TimeUnit.SECONDS);
            var events = new ArrayList<String>();
            var reopened = new org.springframework.web.servlet.mvc.method.annotation.SseEmitter() {
                @Override public void send(SseEventBuilder builder) {
                    builder.build().forEach(data -> events.add(String.valueOf(data.getData())));
                }
            };
            client.reconnect(runId, 0, reopened);
            var finished = client.activeRun(request.getSessionId(), request.getWorkingDirectory());
            assertEquals(runId, finished.get("runId"));
            assertEquals(true, finished.get("finished"));
            assertEquals(1, starts.get());
            assertFalse(fake.destroyed);
            assertTrue(events.stream().anyMatch(value -> value.contains("finished while away")), events.toString());
            assertTrue(events.stream().anyMatch(value -> value.contains("event:complete")), events.toString());
            assertFalse(events.stream().anyMatch(value -> value.contains("event:cancelled")), events.toString());
        } finally { finish.countDown(); }
    }

    @Test
    void childControlFramesRequireTargetAndNeverAcceptSlashCommands() throws Exception {
        var mapper = new ObjectMapper();
        var frame = mapper.createObjectNode().put("version", 1).put("requestId", "r")
                .put("action", "subagent_input").put("targetId", "child").put("text", "follow up");
        KompileCliHarnessClient.validateControl(frame);
        frame.put("text", " /model x");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> KompileCliHarnessClient.validateControl(frame));
        frame.remove("text"); frame.put("action", "subagent_cancel");
        KompileCliHarnessClient.validateControl(frame);
        frame.remove("targetId");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> KompileCliHarnessClient.validateControl(frame));
    }

    @Test
    void commandFramesCarryOnlySlashText() {
        var frame = new ObjectMapper().createObjectNode().put("version", 1).put("requestId", "r")
                .put("action", "command").put("text", "/processes");
        KompileCliHarnessClient.validateControl(frame);
        var noText = frame.deepCopy();
        noText.remove("text");
        for (var bad : List.of(frame.deepCopy().put("text", "hello"), frame.deepCopy().put("targetId", "p1"),
                frame.deepCopy().put("action", "input"), noText)) {
            assertThrows(IllegalArgumentException.class, () -> KompileCliHarnessClient.validateControl(bad), bad.toString());
        }
    }

    @Test
    void newWebSessionStartsWithTheHandoffTeamAndAResumedOneRestoresIt() {
        String oldWorkflow = System.getProperty(WebChatContext.WORKFLOW);
        try {
            client = clientWith(new FakeProcess("", "", 0));
            System.clearProperty(WebChatContext.WORKFLOW);
            assertTrue(client.buildCommand(List.of("kompile"), request("hello"), tempDir, "session", false, 30,
                    List.of()).stream().noneMatch(argument -> argument.startsWith("--workflow")));
            System.setProperty(WebChatContext.WORKFLOW, " release-team ");
            List<String> started = client.buildCommand(
                    List.of("kompile"), request("hello"), tempDir, "session", false, 30, List.of());
            List<String> resumed = client.buildCommand(
                    List.of("kompile"), request("hello"), tempDir, "session", true, 30, List.of());
            assertTrue(started.contains("--workflow=release-team"), started.toString());
            assertTrue(resumed.stream().noneMatch(argument -> argument.startsWith("--workflow")), resumed.toString());
            System.setProperty(WebChatContext.WORKFLOW, "release" + (char) 10 + "team");
            assertThrows(IllegalStateException.class, () -> client.buildCommand(
                    List.of("kompile"), request("hello"), tempDir, "session", false, 30, List.of()));
        } finally {
            if (oldWorkflow == null) System.clearProperty(WebChatContext.WORKFLOW);
            else System.setProperty(WebChatContext.WORKFLOW, oldWorkflow);
        }
    }

    @Test
    void gateApprovalFramesNameAtMostOneBoundedGateAndNoTarget() {
        var frame = new ObjectMapper().createObjectNode().put("version", 1).put("requestId", "r")
                .put("action", "workflow_approve");
        KompileCliHarnessClient.validateControl(frame);
        KompileCliHarnessClient.validateControl(frame.deepCopy().put("text", "review"));
        KompileCliHarnessClient.validateControl(frame.deepCopy().put("text", "g".repeat(256)));
        for (var bad : List.of(frame.deepCopy().put("targetId", "child"), frame.deepCopy().put("text", " "),
                frame.deepCopy().put("text", "g".repeat(257)), frame.deepCopy().put("text", "re" + (char) 10 + "view"),
                frame.deepCopy().put("text", 5))) {
            assertThrows(IllegalArgumentException.class, () -> KompileCliHarnessClient.validateControl(bad), bad.toString());
        }
    }

    @Test
    void gateApprovalBetweenRunsAsksAOneShotHarnessForTheSessionTeam() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("team project"));
        try {
            System.setProperty(directoryKey, project.toString());
            FakeProcess approval = new FakeProcess("{\"seq\":1,\"type\":\"command\",\"session_id\":\"s\","
                    + "\"command\":\"/workflow approve\",\"status\":\"COMPLETED\","
                    + "\"text\":\"Approved gate 'review' for workflow 'ship'.\",\"ok\":true,\"exit\":0,"
                    + "\"data\":{\"menu\":\"workflow\",\"workflow\":\"ship\",\"gate\":\"review\","
                    + "\"approved\":[\"review\"]}}\n", "", 0);
            client = clientWith(approval);
            for (String invalidSession : new String[] {null, " "}) {
                assertThrows(IllegalArgumentException.class,
                        () -> client.approveWorkflowGate(invalidSession, null, ""));
            }
            for (String invalidGate : List.of("g".repeat(257), "re" + (char) 7 + "view")) {
                assertThrows(IllegalArgumentException.class,
                        () -> client.approveWorkflowGate("browser-session", null, invalidGate));
            }
            assertThrows(IllegalArgumentException.class,
                    () -> client.approveWorkflowGate("browser-session", tempDir.toString(), ""));
            assertNull(capturedCommand.get(), "a refused request never starts a harness");

            Map<String, Object> approved = client.approveWorkflowGate("browser-session", null, " review ");

            assertEquals(true, approved.get("ok"), approved.toString());
            assertEquals("Approved gate 'review' for workflow 'ship'.", approved.get("message"));
            assertEquals("ship", approved.get("workflow"));
            assertEquals("review", approved.get("gate"));
            assertEquals(List.of("review"), approved.get("approved"));
            JsonNode input = new ObjectMapper().readTree(approval.stdin.toString(StandardCharsets.UTF_8));
            assertEquals(KompileCliHarnessClient.harnessSessionId(project.toRealPath(), "browser-session"),
                    input.path("sessionId").asText());
            assertEquals("review", input.path("workflowApprove").asText());
            assertEquals("", input.path("rawInput").asText());
            List<String> command = capturedCommand.get();
            assertEquals("web-json", command.get(command.indexOf("--input-format") + 1));
            assertEquals(project.toRealPath().toString(), command.get(command.indexOf("--working-dir") + 1));
            for (String flag : List.of("--web-controls", "--session-id", "--resume", "--local")) {
                assertFalse(command.contains(flag), command.toString());
            }
            assertTrue(command.stream().noneMatch(argument -> argument.startsWith("--workflow")), command.toString());

            // A refusal exits non-zero yet carries the harness's reason; the first approval
            // released the session, so a request on another thread reaches the harness.
            process.set(new FakeProcess("{\"seq\":1,\"type\":\"command\",\"status\":\"INVALID\","
                    + "\"text\":\"Every gate of workflow 'ship' is already approved.\",\"ok\":false,\"exit\":1}\n", "", 1));
            assertEquals(Map.of("ok", false, "message", "Every gate of workflow 'ship' is already approved."),
                    CompletableFuture.supplyAsync(() -> client.approveWorkflowGate("browser-session", null, ""))
                            .get(5, TimeUnit.SECONDS));

            // Without an outcome event, the harness's last diagnostic says why.
            process.set(new FakeProcess("{\"seq\":1,\"type\":\"command\",\n",
                    "Picked up JAVA_TOOL_OPTIONS\nUnknown option: '--workflow-approve'\n", 2));
            assertEquals(Map.of("ok", false, "message", "Unknown option: '--workflow-approve'"),
                    client.approveWorkflowGate("browser-session", null, ""));
            process.set(new FakeProcess("", "", 0));
            assertEquals(Map.of("ok", false, "message", "Harness returned no approval outcome"),
                    client.approveWorkflowGate("browser-session", null, ""));
        } finally {
            if (oldDirectory == null) System.clearProperty(directoryKey); else System.setProperty(directoryKey, oldDirectory);
        }
    }

    @Test
    void gateApprovalIsRefusedWhileARunHoldsTheSession() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("live project"));
        List<List<String>> started = new CopyOnWriteArrayList<>();
        try {
            System.setProperty(directoryKey, project.toString());
            FakeProcess run = new FakeProcess("{\"seq\":1,\"type\":\"result\",\"text\":\"done\",\"exit\":0}\n", "", 0);
            client = new KompileCliHarnessClient(new ObjectMapper(), () -> List.of("fake-kompile"),
                    (command, directory) -> { started.add(List.copyOf(command)); return run; }, executor, scheduler);
            AtomicReference<Map<String, Object>> duringRun = new AtomicReference<>();
            client.runTurn("harness-live", request("hello"), new KompileCliHarnessClient.HarnessEventSink() {
                public void send(String name, Object data) {
                    if (!name.equals("start")) return;
                    // The browser's approval arrives on a request thread, never on the run's own.
                    try {
                        duringRun.set(CompletableFuture.supplyAsync(
                                () -> client.approveWorkflowGate("browser-session", null, "")).get(5, TimeUnit.SECONDS));
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }
                public void complete() { }
            });
            assertEquals(false, duringRun.get().get("ok"), String.valueOf(duringRun.get()));
            assertTrue(String.valueOf(duringRun.get().get("message")).startsWith("A chat run is in progress"),
                    String.valueOf(duringRun.get()));
            assertEquals(1, started.size(), "only the run started a harness: " + started);
        } finally {
            if (oldDirectory == null) System.clearProperty(directoryKey); else System.setProperty(directoryKey, oldDirectory);
        }
    }

    @Test
    void sessionInsightsAskAOneShotHarnessForTheSessionsRows() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("insights project"));
        var mapper = new ObjectMapper();
        try {
            System.setProperty(directoryKey, project.toString());
            String data = "{\"menu\":\"insights\",\"sessionId\":\"s\",\"available\":true,"
                    + "\"schemaVersion\":\"kompile.dashboard.v1\",\"title\":\"Session insights\","
                    + "\"contextVersion\":\"2026-10-03T12:34:56Z\","
                    + "\"lines\":[\"Judge: 1 flagged of 1 verdict\",\"Crawl: no recent crawl jobs\"],\"live\":false}";
            FakeProcess insights = new FakeProcess("{\"seq\":1,\"type\":\"started\",\"session_id\":\"s\"}\n"
                    + "{\"seq\":2,\"type\":\"command\",\"session_id\":\"s\",\"command\":\"/insights\","
                    + "\"status\":\"COMPLETED\",\"text\":\"Judge: 1 flagged of 1 verdict\",\"data\":" + data + "}\n"
                    + "{\"seq\":3,\"type\":\"completed\",\"exit\":0}\n", "", 0);
            client = clientWith(insights);
            for (String missing : new String[] {null, " "}) {
                assertEquals(unavailableInsights("Session insights need the chat session id"),
                        client.insightsSnapshot(missing, null));
            }
            assertEquals(unavailableInsights("This CLI web chat is bound to: " + project.toRealPath()),
                    client.insightsSnapshot("browser-session", tempDir.toString()));
            assertNull(capturedCommand.get(), "a refused request never starts a harness");

            assertEquals(mapper.readTree(data), client.insightsSnapshot("browser-session", null));

            JsonNode input = mapper.readTree(insights.stdin.toString(StandardCharsets.UTF_8));
            assertEquals(mapper.createObjectNode().put("version", 1)
                    .put("sessionId", KompileCliHarnessClient.harnessSessionId(project.toRealPath(), "browser-session"))
                    .put("insightsQuery", true), input, "a read carries the session and no prompt");
            List<String> command = capturedCommand.get();
            assertEquals("web-json", command.get(command.indexOf("--input-format") + 1));
            assertEquals(project.toRealPath().toString(), command.get(command.indexOf("--working-dir") + 1));
            for (String flag : List.of("--web-controls", "--session-id", "--resume", "--local")) {
                assertFalse(command.contains(flag), command.toString());
            }

            // A refusal exits non-zero yet carries the harness's reason.
            process.set(new FakeProcess("{\"seq\":1,\"type\":\"command\",\"command\":\"/insights\","
                    + "\"status\":\"INVALID\",\"text\":\"Session insights need a session id.\"}\n", "", 2));
            assertEquals(unavailableInsights("Session insights need a session id."),
                    client.insightsSnapshot("browser-session", null));
            // A CLI that predates the read rejects the frame with an error event.
            process.set(new FakeProcess("{\"seq\":1,\"type\":\"error\","
                    + "\"message\":\"Unknown web input field: insightsQuery\",\"exit\":2}\n", "", 2));
            assertEquals(unavailableInsights("Unknown web input field: insightsQuery"),
                    client.insightsSnapshot("browser-session", null));
            // Without an outcome, the last diagnostic says why, and failing that the exit code.
            process.set(new FakeProcess("", "Picked up JAVA_TOOL_OPTIONS\nError: Unable to access jarfile\n", 1));
            assertEquals(unavailableInsights("Error: Unable to access jarfile"),
                    client.insightsSnapshot("browser-session", null));
            process.set(new FakeProcess("", "", 0));
            assertEquals(unavailableInsights("Harness returned no session insights (exit 0)"),
                    client.insightsSnapshot("browser-session", null));
        } finally {
            if (oldDirectory == null) System.clearProperty(directoryKey); else System.setProperty(directoryKey, oldDirectory);
        }
    }

    @Test
    void overlappingInsightRefreshesOfOneSessionShareOneHarness() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("shared project"));
        AtomicInteger starts = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        String outcome = "{\"seq\":1,\"type\":\"command\",\"status\":\"COMPLETED\",\"text\":\"Tools: 1 call\","
                + "\"data\":{\"menu\":\"insights\",\"available\":true,\"lines\":[\"Tools: 1 call\"],\"live\":true}}\n";
        try {
            System.setProperty(directoryKey, project.toString());
            client = new KompileCliHarnessClient(new ObjectMapper(), () -> List.of("fake-kompile"),
                    (command, directory) -> {
                        starts.incrementAndGet();
                        entered.countDown();
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        return new FakeProcess(outcome, "", 0);
                    }, executor, scheduler);
            CompletableFuture<JsonNode> first = CompletableFuture.supplyAsync(
                    () -> client.insightsSnapshot("browser-session", null));
            assertTrue(entered.await(5, TimeUnit.SECONDS), "the first refresh starts a harness");
            AtomicReference<JsonNode> second = new AtomicReference<>();
            Thread refresh = new Thread(() -> second.set(client.insightsSnapshot("browser-session", null)));
            refresh.start();
            // Parked either on the running probe, or (were it not shared) in a harness of its own.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (refresh.getState() != Thread.State.WAITING && refresh.getState() != Thread.State.TIMED_WAITING
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }

            release.countDown();
            JsonNode shared = first.get(5, TimeUnit.SECONDS);
            refresh.join(5_000L);

            assertEquals(1, starts.get(), "the overlapping refresh shared the running probe");
            assertEquals(shared, second.get());
            assertTrue(shared.path("live").asBoolean(), shared.toString());
            client.insightsSnapshot("browser-session", null);
            assertEquals(2, starts.get(), "a refresh after the probe ended reads afresh");
        } finally {
            release.countDown();
            if (oldDirectory == null) System.clearProperty(directoryKey); else System.setProperty(directoryKey, oldDirectory);
        }
    }

    @Test
    void topicReportsAskAOneShotHarnessForTheTopicAndNoSession() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("report project"));
        var mapper = new ObjectMapper();
        try {
            System.setProperty(directoryKey, project.toString());
            String data = "{\"menu\":\"insights\",\"topic\":\"crawl\",\"available\":true,"
                    + "\"headline\":\"Crawls: 1 failed of 3\",\"text\":\"Crawls: 1 failed of 3\\n\","
                    + "\"chart\":{\"type\":\"bar\",\"series\":[{\"name\":\"failed\",\"values\":[0,1]}]}}";
            FakeProcess report = new FakeProcess("{\"seq\":1,\"type\":\"command\",\"command\":\"/insights\","
                    + "\"status\":\"COMPLETED\",\"text\":\"Crawls: 1 failed of 3\\n\",\"data\":" + data + "}\n", "", 0);
            client = clientWith(report);
            for (String topic : new String[] {null, " ", "t".repeat(65), "cr\tawl"}) {
                assertThrows(IllegalArgumentException.class, () -> client.insightsReport(topic, null, null), topic);
            }
            for (String question : new String[] {"q".repeat(1_001), "failed\ncrawls"}) {
                assertThrows(IllegalArgumentException.class, () -> client.insightsReport("crawl", question, null));
            }
            assertEquals(unavailableReport("crawl", "This CLI web chat is bound to: " + project.toRealPath()),
                    client.insightsReport("crawl", null, tempDir.toString()));
            assertNull(capturedCommand.get(), "a refused request never starts a harness");

            assertEquals(mapper.readTree(data), client.insightsReport(" crawl ", " failed crawls last 7 days ", null));

            assertEquals(mapper.createObjectNode().put("version", 1).put("insightsQuery", true)
                            .put("insightsTopic", "crawl").put("insightsQuestion", "failed crawls last 7 days"),
                    mapper.readTree(report.stdin.toString(StandardCharsets.UTF_8)),
                    "a report names the topic and the question, and no session");
            List<String> command = capturedCommand.get();
            assertEquals("web-json", command.get(command.indexOf("--input-format") + 1));
            assertEquals(project.toRealPath().toString(), command.get(command.indexOf("--working-dir") + 1));
            for (String flag : List.of("--web-controls", "--session-id", "--resume", "--local")) {
                assertFalse(command.contains(flag), command.toString());
            }
            FakeProcess overview = new FakeProcess("{\"seq\":1,\"type\":\"command\",\"status\":\"COMPLETED\","
                    + "\"text\":\"\",\"data\":{\"menu\":\"insights\",\"topic\":\"overview\",\"available\":true}}\n", "", 0);
            process.set(overview);
            client.insightsReport("overview", "  ", null);
            assertEquals(mapper.createObjectNode().put("version", 1).put("insightsQuery", true)
                            .put("insightsTopic", "overview"),
                    mapper.readTree(overview.stdin.toString(StandardCharsets.UTF_8)), "a blank question is left out");

            // A topic the CLI does not know is the caller's error, and the CLI's message lists the topics.
            process.set(new FakeProcess("{\"seq\":1,\"type\":\"command\",\"command\":\"/insights\",\"status\":\"INVALID\","
                    + "\"text\":\"Unknown insights topic 'crawls'. Topics: crawl, graph\"}\n", "", 2));
            IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class,
                    () -> client.insightsReport("crawls", null, null));
            assertEquals("Unknown insights topic 'crawls'. Topics: crawl, graph", unknown.getMessage());
            // A CLI that predates topic reports rejects the frame with an error event.
            process.set(new FakeProcess("{\"seq\":1,\"type\":\"error\","
                    + "\"message\":\"Unknown web input field: insightsTopic\",\"exit\":2}\n", "", 2));
            assertEquals(unavailableReport("crawl", "Unknown web input field: insightsTopic"),
                    client.insightsReport("crawl", null, null));
            // Without an outcome, the last diagnostic says why, and failing that the exit code.
            process.set(new FakeProcess("", "Picked up JAVA_TOOL_OPTIONS\nError: Unable to access jarfile\n", 1));
            assertEquals(unavailableReport("graph", "Error: Unable to access jarfile"),
                    client.insightsReport("graph", null, null));
            process.set(new FakeProcess("", "", 0));
            assertEquals(unavailableReport("graph", "Harness returned no insights report (exit 0)"),
                    client.insightsReport("graph", null, null));
        } finally {
            if (oldDirectory == null) System.clearProperty(directoryKey); else System.setProperty(directoryKey, oldDirectory);
        }
    }

    @Test
    void aTopicReportIsReadWholeUpToItsOwnLimit() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("large report"));
        try {
            System.setProperty(directoryKey, project.toString());
            // Far past the 16 KiB kept of a diagnostic: a long ranked table, its text twice on one line.
            String table = "row ".repeat(25_000);
            client = clientWith(new FakeProcess("{\"seq\":1,\"type\":\"command\",\"status\":\"COMPLETED\",\"text\":\""
                    + table + "\",\"data\":{\"menu\":\"insights\",\"topic\":\"graph\",\"available\":true,\"text\":\""
                    + table + "\"}}\n", "", 0));
            assertEquals(table, client.insightsReport("graph", null, null).path("text").asText());

            process.set(new FakeProcess("{\"seq\":1,\"type\":\"command\",\"status\":\"COMPLETED\",\"text\":\""
                    + "x".repeat(4 * 1024 * 1024) + "\",\"data\":{\"menu\":\"insights\",\"available\":true}}\n", "", 0));
            assertEquals(unavailableReport("graph", "The insights report is larger than 4 MiB; lower maxRows or "
                    + "maxExamples in insights.json"), client.insightsReport("graph", null, null));
        } finally {
            if (oldDirectory == null) System.clearProperty(directoryKey); else System.setProperty(directoryKey, oldDirectory);
        }
    }

    @Test
    void overlappingRequestsForOneReportShareOneHarnessAndItsAnswer() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("shared report"));
        AtomicInteger starts = new AtomicInteger();
        AtomicReference<CountDownLatch> entered = new AtomicReference<>();
        AtomicReference<CountDownLatch> release = new AtomicReference<>();
        AtomicReference<String> outcome = new AtomicReference<>();
        try {
            System.setProperty(directoryKey, project.toString());
            client = new KompileCliHarnessClient(new ObjectMapper(), () -> List.of("fake-kompile"),
                    (command, directory) -> {
                        starts.incrementAndGet();
                        entered.get().countDown();
                        try {
                            release.get().await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        return new FakeProcess(outcome.get(), "", 0);
                    }, executor, scheduler);

            outcome.set("{\"seq\":1,\"type\":\"command\",\"status\":\"COMPLETED\",\"text\":\"Graphs: 2\",\"data\":"
                    + "{\"menu\":\"insights\",\"topic\":\"graph\",\"available\":true,\"headline\":\"Graphs: 2\"}}\n");
            List<Object> answers = overlapping(() -> client.insightsReport("graph", "biggest graphs", null),
                    entered, release);
            assertEquals(1, starts.get(), "the overlapping request shared the running harness");
            assertEquals(answers.get(0), answers.get(1));
            assertEquals("Graphs: 2", ((JsonNode) answers.get(0)).path("headline").asText(), answers.toString());

            outcome.set("{\"seq\":1,\"type\":\"command\",\"status\":\"INVALID\","
                    + "\"text\":\"Unknown insights topic 'graphs'.\"}\n");
            List<Object> refusals = overlapping(() -> client.insightsReport("graphs", null, null), entered, release);
            assertEquals(2, starts.get(), "a request after the harness ended reads afresh, and shares the refusal");
            for (Object refusal : refusals) {
                assertTrue(refusal instanceof IllegalArgumentException, String.valueOf(refusal));
                assertEquals("Unknown insights topic 'graphs'.", ((Exception) refusal).getMessage());
            }
        } finally {
            if (release.get() != null) release.get().countDown();
            if (oldDirectory == null) System.clearProperty(directoryKey); else System.setProperty(directoryKey, oldDirectory);
        }
    }

    /** Two overlapping calls of {@code read}: each one's answer, or the exception it threw. */
    private static List<Object> overlapping(Supplier<JsonNode> read, AtomicReference<CountDownLatch> entered,
                                            AtomicReference<CountDownLatch> release) throws Exception {
        entered.set(new CountDownLatch(1));
        release.set(new CountDownLatch(1));
        CompletableFuture<Object> first = CompletableFuture.supplyAsync(() -> outcomeOf(read));
        assertTrue(entered.get().await(5, TimeUnit.SECONDS), "the first request starts a harness");
        AtomicReference<Object> second = new AtomicReference<>();
        Thread overlap = new Thread(() -> second.set(outcomeOf(read)));
        overlap.start();
        // Parked either on the running harness, or (were it not shared) in a harness of its own.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (overlap.getState() != Thread.State.WAITING && overlap.getState() != Thread.State.TIMED_WAITING
                && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        release.get().countDown();
        Object answer = first.get(5, TimeUnit.SECONDS);
        overlap.join(5_000L);
        return Arrays.asList(answer, second.get());
    }

    private static Object outcomeOf(Supplier<JsonNode> read) {
        try {
            return read.get();
        } catch (RuntimeException thrown) {
            return thrown;
        }
    }

    @Test
    void liveNativeOutputKeepsItsCallIdentityAndBoundsWithoutBecomingAnswerText() throws Exception {
        String detail = "{\"displayName\":\"Bash\",\"sections\":[{\"label\":\"output\",\"runs\":[{\"text\":\"building\"}]}]}";
        String oversized = "{\"sections\":[{\"runs\":[{\"text\":\"" + "x".repeat(70_000) + "\"}]}]}";
        client = clientWith(new FakeProcess(String.join("\n", List.of(
                "{\"seq\":1,\"type\":\"tool_start\",\"call_id\":\"native-1\",\"name\":\"bash\",\"input\":\"build\"}",
                "{\"seq\":2,\"type\":\"tool_output\",\"call_id\":\"native-1\",\"name\":\"bash\",\"detail\":" + detail + "}",
                "{\"seq\":3,\"type\":\"tool_output\",\"call_id\":\"native-1\",\"name\":\"bash\",\"detail\":" + oversized + "}",
                "{\"seq\":4,\"type\":\"result\",\"text\":\"done\",\"exit\":0}")) + "\n", "", 0));
        RecordingSink sink = new RecordingSink();
        client.runTurn("native-output", request("build"), sink);
        var output = sink.events.stream().filter(e -> e.name().equals("tool_output")).toList();
        assertEquals(1, output.size());
        var mapper = new ObjectMapper();
        JsonNode call = mapper.valueToTree(output.get(0).data());
        assertEquals("native-1", call.path("callId").asText());
        assertEquals("started", call.path("status").asText());
        assertEquals(mapper.readTree(detail), call.path("detail"));
        assertTrue(sink.events.stream().noneMatch(e -> e.name().equals("chunk")));
    }

    @Test
    void toolResultsCarryTheTerminalRowAndHighlightedBody() throws Exception {
        String detail = "{\"displayName\":\"Read\",\"title\":\"src/App.java\",\"sections\":[{\"label\":\"content\","
                + "\"runs\":[{\"text\":\"class App {}\",\"file\":\"App.java\",\"family\":\"clike\"}]}]}";
        String oversized = "{\"displayName\":\"Bash\",\"sections\":[{\"label\":\"output\",\"runs\":[{\"text\":\""
                + "x".repeat(70_000) + "\"}]}]}";
        client = clientWith(new FakeProcess(String.join("\n", List.of(
                "{\"seq\":1,\"type\":\"tool\",\"call_id\":\"c1\",\"name\":\"read\",\"ok\":true,\"ms\":3,\"detail\":" + detail + "}",
                "{\"seq\":2,\"type\":\"tool\",\"call_id\":\"c2\",\"name\":\"bash\",\"ok\":true,\"ms\":3,\"detail\":" + oversized + "}",
                "{\"seq\":3,\"type\":\"result\",\"text\":\"done\",\"exit\":0}")) + "\n", "", 0));
        RecordingSink sink = new RecordingSink();

        client.runTurn("harness-detail", request("read it"), sink);

        var mapper = new ObjectMapper();
        List<JsonNode> results = sink.events.stream().filter(e -> e.name().equals("tool_result"))
                .map(e -> (JsonNode) mapper.valueToTree(e.data())).toList();
        assertEquals(2, results.size());
        assertEquals(mapper.readTree(detail), results.get(0).path("detail"));
        assertEquals("c1", results.get(0).path("callId").asText());
        assertTrue(results.get(1).path("detail").isMissingNode(), "an unbounded body falls back to the plain tool card");
        assertEquals("bash", results.get(1).path("toolName").asText());
    }

    @Test
    void timelineFollowRelaysEachJournalPageAndEndsTheHarnessWithTheStream() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("follow project"));
        var mapper = new ObjectMapper();
        try {
            System.setProperty(directoryKey, project.toString());
            FakeProcess follow = new FakeProcess("{\"type\":\"timeline\",\"text\":\"page one\",\"at\":\"t1\"}\n"
                    + "not json\n{\"type\":\"command\",\"text\":\"ignored\"}\n"
                    + "{\"type\":\"timeline\",\"text\":\"page two\"}\n{\"type\":\"timeline_end\",\"reason\":\"done\"}\n", "", 0);
            client = clientWith(follow);
            assertThrows(IllegalArgumentException.class, () -> client.followTimeline(" ", null, new RecordingEmitter()));
            assertNull(capturedCommand.get(), "a refused follow never starts a harness");

            RecordingEmitter emitter = new RecordingEmitter();
            client.followTimeline("browser-42", null, emitter);
            assertTrue(emitter.completed.await(5, TimeUnit.SECONDS), "the stream completes after the end event");
            assertEquals(List.of("timeline", "timeline", "timeline_end"), emitter.names);
            assertEquals("page two", mapper.readTree(emitter.payloads.get(1)).path("text").asText());
            assertEquals("done", mapper.readTree(emitter.payloads.get(2)).path("reason").asText());
            assertEquals(mapper.createObjectNode().put("version", 1)
                            .put("sessionId", KompileCliHarnessClient.harnessSessionId(project.toRealPath(), "browser-42"))
                            .put("timelineFollow", true),
                    mapper.readTree(follow.stdin.toString(StandardCharsets.UTF_8)));
            assertTrue(follow.destroyed, "the harness ends with the stream");
            assertEquals("web-json", capturedCommand.get().get(capturedCommand.get().indexOf("--input-format") + 1));
        } finally {
            if (oldDirectory == null) System.clearProperty(directoryKey);
            else System.setProperty(directoryKey, oldDirectory);
        }
    }

    @Test
    void aSecondFollowOfTheSameChatReplacesTheFirst() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("refollow project"));
        try {
            System.setProperty(directoryKey, project.toString());
            // A harness that keeps following: its stdout never ends.
            FakeProcess first = new FakeProcess(new java.io.PipedInputStream(new java.io.PipedOutputStream()), "", 0);
            client = clientWith(first);
            client.followTimeline("browser-7", null, new RecordingEmitter());
            assertFalse(first.destroyed);
            process.set(new FakeProcess(new java.io.PipedInputStream(new java.io.PipedOutputStream()), "", 0));
            client.followTimeline("browser-7", null, new RecordingEmitter());
            assertTrue(first.destroyed, "a reloaded tab's follow replaces the one it left open");
        } finally {
            if (oldDirectory == null) System.clearProperty(directoryKey);
            else System.setProperty(directoryKey, oldDirectory);
        }
    }

    @Test
    void heartbeatsReachTheBrowserAndAnOversizedPageIsNamedNotDropped() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("heartbeat project"));
        var mapper = new ObjectMapper();
        try {
            System.setProperty(directoryKey, project.toString());
            String huge = "{\"type\":\"timeline\",\"text\":\"" + "x".repeat(KompileCliHarnessClient.MAX_TIMELINE_LINE_CHARS) + "\"}\n";
            client = clientWith(new FakeProcess("{\"type\":\"timeline_heartbeat\",\"at\":\"t0\"}\n" + huge
                    + "{\"type\":\"timeline_end\",\"reason\":\"done\"}\n", "", 0));
            RecordingEmitter emitter = new RecordingEmitter();
            client.followTimeline("browser-9", null, emitter);
            assertTrue(emitter.completed.await(5, TimeUnit.SECONDS));
            // The heartbeat is an SSE comment: no event name, so a closed browser fails the send and stops the harness.
            assertEquals(List.of("", "timeline", "timeline_end"), emitter.names);
            assertTrue(emitter.raw.get(0).startsWith(":heartbeat"), emitter.raw.get(0));
            assertTrue(mapper.readTree(emitter.payloads.get(1)).path("text").asText().contains("larger than the browser view"));
        } finally {
            if (oldDirectory == null) System.clearProperty(directoryKey);
            else System.setProperty(directoryKey, oldDirectory);
        }
    }

    @Test
    void aFollowPastTheCapEndsWithItsReasonInsteadOfAnUnreadableStatus() throws Exception {
        String directoryKey = WebChatContext.WORKING_DIRECTORY;
        String oldDirectory = System.getProperty(directoryKey);
        Path project = Files.createDirectories(tempDir.resolve("cap project"));
        var mapper = new ObjectMapper();
        try {
            System.setProperty(directoryKey, project.toString());
            client = clientWith(new FakeProcess(new java.io.PipedInputStream(new java.io.PipedOutputStream()), "", 0));
            for (int i = 0; i < KompileCliHarnessClient.MAX_TIMELINE_FOLLOWS; i++) {
                client.followTimeline("browser-cap-" + i, null, new RecordingEmitter());
            }
            capturedCommand.set(null);
            RecordingEmitter refused = new RecordingEmitter();
            client.followTimeline("browser-cap-over", null, refused);
            assertTrue(refused.completed.await(5, TimeUnit.SECONDS));
            assertEquals(List.of("timeline_end"), refused.names);
            assertTrue(mapper.readTree(refused.payloads.get(0)).path("reason").asText().startsWith("Too many timeline follows"));
            assertNull(capturedCommand.get(), "nothing is started past the cap");
        } finally {
            if (oldDirectory == null) System.clearProperty(directoryKey);
            else System.setProperty(directoryKey, oldDirectory);
        }
    }

    @Test
    void capabilitiesPayloadLargerThan16KbParsesWithoutTruncation() throws Exception {
        String largePayload = "{\"engine\":\"kompile-cli-main\",\"available\":true,\"status\":\"ready\",\"padding\":\""
                + "a".repeat(32_768) + "\"}";
        client = clientWith(new FakeProcess(largePayload + "\n", "", 0));
        JsonNode caps = client.capabilities(tempDir.toString(), true);
        assertTrue(caps.path("available").asBoolean(), caps.toPrettyString());
        assertEquals("ready", caps.path("status").asText());
        assertEquals(32_768, caps.path("padding").asText().length());
    }

    @Test
    void forwardsReasoningTraceEventsToBrowserSseContract() {
        FakeProcess fake = new FakeProcess(String.join("\n", List.of(
                "{\"seq\":1,\"type\":\"session\",\"session_id\":\"web-s\",\"provider\":\"custom\",\"model\":\"m\"}",
                "{\"seq\":2,\"type\":\"tool_start\",\"call_id\":\"c1\",\"name\":\"ask_graph_explain\",\"input\":\"{\\\"atom\\\":\\\"worksFor(Alice, Acme)\\\"}\"}",
                "{\"seq\":3,\"type\":\"tool\",\"call_id\":\"c1\",\"name\":\"ask_graph_explain\",\"ok\":true,\"ms\":18}",
                "{\"seq\":4,\"type\":\"reasoning_trace\",\"call_id\":\"c1\",\"tool_name\":\"ask_graph_explain\",\"trail\":{\"targetId\":\"worksFor(Alice, Acme)\",\"confidence\":0.92,\"inferenceMode\":\"GROUNDING\",\"naturalLanguageSummary\":\"Alice works for Acme.\"}}",
                "{\"seq\":5,\"type\":\"result\",\"text\":\"Verified.\",\"session_id\":\"web-s\",\"tools\":1,\"exit\":0}"
        )) + "\n", "", 0);
        client = clientWith(fake);
        RecordingSink sink = new RecordingSink();
        AgentChatRequest request = request("Does Alice work for Acme?");
        request.setSessionId("browser-reasoning-session");

        client.runTurn("harness-reasoning-run", request, sink);

        assertEquals(List.of(
                "start", "harness_session", "tool_use", "tool_result",
                "reasoning_trace", "complete"), sink.names());
        assertTrue(sink.completed);
        JsonNode trail = new ObjectMapper().valueToTree(sink.events.get(4).data);
        assertEquals("worksFor(Alice, Acme)", trail.path("targetId").asText());
        assertEquals(0.92, trail.path("confidence").asDouble(), 0.001);
        assertEquals("GROUNDING", trail.path("inferenceMode").asText());
    }

    @Test
    void aBoundedLineNeverHoldsMoreThanItsCap() throws Exception {
        java.io.StringReader reader = new java.io.StringReader("short\n" + "y".repeat(50) + "\ntail");
        assertEquals(new KompileCliHarnessClient.BoundedLine("short", false), KompileCliHarnessClient.readBoundedLine(reader, 10));
        assertEquals(new KompileCliHarnessClient.BoundedLine("y".repeat(10), true), KompileCliHarnessClient.readBoundedLine(reader, 10));
        assertEquals(new KompileCliHarnessClient.BoundedLine("tail", false), KompileCliHarnessClient.readBoundedLine(reader, 10));
        assertNull(KompileCliHarnessClient.readBoundedLine(reader, 10));
    }

    /** Records what the relay sends; Spring's emitter would hand it to the HTTP response. */
    private static final class RecordingEmitter extends org.springframework.web.servlet.mvc.method.annotation.SseEmitter {
        private final List<String> names = new CopyOnWriteArrayList<>();
        private final List<String> payloads = new CopyOnWriteArrayList<>();
        private final List<String> raw = new CopyOnWriteArrayList<>();
        private final CountDownLatch completed = new CountDownLatch(1);

        @Override
        public void send(SseEventBuilder builder) {
            StringBuilder raw = new StringBuilder();
            builder.build().forEach(part -> raw.append(part.getData()));
            this.raw.add(raw.toString());
            java.util.regex.Matcher name = java.util.regex.Pattern.compile("event:([^\\n]+)\\n").matcher(raw);
            names.add(name.find() ? name.group(1) : "");
            java.util.regex.Matcher data = java.util.regex.Pattern.compile("data:([^\\n]*)").matcher(raw);
            payloads.add(data.find() ? data.group(1) : "");
        }

        @Override
        public void complete() {
            completed.countDown();
        }
    }

    private KompileCliHarnessClient clientWith(FakeProcess fake) {
        process.set(fake);
        return new KompileCliHarnessClient(
                new ObjectMapper(),
                () -> List.of("fake-kompile"),
                (command, workingDirectory) -> {
                    capturedCommand.set(List.copyOf(command));
                    return process.get();
                },
                executor,
                scheduler);
    }

    private static JsonNode unavailableInsights(String status) {
        return new ObjectMapper().createObjectNode()
                .put("menu", "insights").put("available", false).put("status", status);
    }

    private static JsonNode unavailableReport(String topic, String status) {
        return new ObjectMapper().createObjectNode().put("menu", "insights").put("topic", topic)
                .put("available", false).put("status", status);
    }

    @Test
    void defaultTimeoutOmitsCliTimeoutFlagAndExplicitTimeoutResetsOnActivity() throws Exception {
        var unlimited = request("long active run");
        unlimited.setTimeoutSeconds(0);
        client = clientWith(new FakeProcess(
                "{\"seq\":1,\"type\":\"text\",\"delta\":\"hello\"}\n"
                        + "{\"seq\":2,\"type\":\"result\",\"text\":\"hello\",\"exit\":0}\n", "", 0));
        RecordingSink sink = new RecordingSink();
        client.runTurn("run-unlimited", unlimited, sink);
        assertFalse(capturedCommand.get().contains("--timeout"),
                "Default web turn (timeoutSeconds=0) must not impose a fixed CLI --timeout");
        assertTrue(sink.names().contains("complete"));

        var bounded = request("explicit bounded run");
        bounded.setTimeoutSeconds(60);
        client = clientWith(new FakeProcess(
                "{\"seq\":1,\"type\":\"text\",\"delta\":\"still working\"}\n"
                        + "{\"seq\":2,\"type\":\"result\",\"text\":\"still working\",\"exit\":0}\n", "", 0));
        RecordingSink boundedSink = new RecordingSink();
        client.runTurn("run-bounded", bounded, boundedSink);
        int idx = capturedCommand.get().indexOf("--timeout");
        assertTrue(idx >= 0 && "60".equals(capturedCommand.get().get(idx + 1)));
        assertTrue(boundedSink.names().contains("complete"));
    }

    @Test
    void startBackgroundChatRunsPersistentTurnWithoutTimeoutAndIsDiscoverableViaActiveRun() throws Exception {
        AgentChatRequest req = request("run from email reply");
        req.setSessionId("kourier-ksc-52a83bd7");
        req.setTimeoutSeconds(0);
        client = clientWith(new FakeProcess(
                "{\"seq\":1,\"type\":\"text\",\"delta\":\"done\"}\n"
                        + "{\"seq\":2,\"type\":\"result\",\"text\":\"done\",\"exit\":0}\n", "", 0));

        CompletableFuture<ChatHarnessClient.BackgroundChatResult> completed = new CompletableFuture<>();
        String runId = client.startBackgroundChat(req, completed::complete);

        ChatHarnessClient.BackgroundChatResult result = completed.get(5, TimeUnit.SECONDS);
        assertEquals(runId, result.runId());
        assertTrue(result.success(), result.error());
        assertEquals("done", result.output());
        assertFalse(capturedCommand.get().contains("--timeout"),
                "Background persistent chat with timeoutSeconds=0 must not pass --timeout");
        Map<String, Object> active = client.activeRun("kourier-ksc-52a83bd7", req.getWorkingDirectory());
        assertEquals(runId, active.get("runId"));
    }

    private static AgentChatRequest request(String message) {
        AgentChatRequest request = new AgentChatRequest();
        request.setMessage(message);
        request.setSessionId("browser-session");
        request.setAgentName("coder");
        request.setEnableMemory(true);
        return request;
    }

    private static final class RecordingSink implements KompileCliHarnessClient.HarnessEventSink {
        private final List<Event> events = new ArrayList<>();
        private boolean completed;

        @Override
        public void send(String eventName, Object data) {
            events.add(new Event(eventName, data));
        }

        @Override
        public void complete() {
            completed = true;
        }

        private List<String> names() {
            return events.stream().map(Event::name).toList();
        }
    }

    private record Event(String name, Object data) {
    }

    private static final class FakeProcess extends Process {
        private final InputStream stdout;
        private final ByteArrayInputStream stderr;
        private final ByteArrayOutputStream stdin = new ByteArrayOutputStream();
        private final int exit;
        private volatile boolean alive = true;
        private volatile boolean destroyed;

        private FakeProcess(String stdout, String stderr, int exit) {
            this(new ByteArrayInputStream(stdout.getBytes(StandardCharsets.UTF_8)), stderr, exit);
        }

        private FakeProcess(InputStream stdout, String stderr, int exit) {
            this.stdout = stdout;
            this.stderr = new ByteArrayInputStream(stderr.getBytes(StandardCharsets.UTF_8));
            this.exit = exit;
        }

        @Override public OutputStream getOutputStream() { return stdin; }
        @Override public InputStream getInputStream() { return stdout; }
        @Override public InputStream getErrorStream() { return stderr; }
        @Override public int waitFor() { alive = false; return exit; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) { alive = false; return true; }
        @Override public int exitValue() {
            if (alive) throw new IllegalThreadStateException("still running");
            return exit;
        }
        @Override public void destroy() { destroyed = true; alive = false; }
        @Override public Process destroyForcibly() { destroyed = true; alive = false; return this; }
        @Override public boolean isAlive() { return alive; }
    }

    @Test
    void resolveWorkingDirectoryAllowsScratchHomeRootInWorkspaceModeWhileRejectingArbitraryDirs() throws Exception {
        Path kompileHome = tempDir.resolve(".kompile");
        Files.createDirectories(kompileHome);
        Path unrelated = tempDir.resolve("unregistered-other");
        Files.createDirectories(unrelated);
        String prevMode = System.getProperty(WebChatContext.MODE);
        String prevHandoff = System.getProperty(WebChatContext.WORKING_DIRECTORY);
        try {
            System.setProperty(WebChatContext.MODE, "workspace");
            System.setProperty(WebChatContext.WORKING_DIRECTORY, kompileHome.toString());

            // Round-tripping the scratch ~/.kompile directory succeeds in workspace mode.
            Path resolved = KompileCliHarnessClient.resolveWorkingDirectory(kompileHome.toString());
            assertEquals(kompileHome.toRealPath(), resolved);

            // Arbitrary unregistered directories remain strictly rejected.
            java.io.IOException err = assertThrows(java.io.IOException.class,
                    () -> KompileCliHarnessClient.resolveWorkingDirectory(unrelated.toString()));
            assertTrue(err.getMessage().contains("not a registered workspace project"), err.getMessage());
        } finally {
            if (prevMode == null) System.clearProperty(WebChatContext.MODE);
            else System.setProperty(WebChatContext.MODE, prevMode);
            if (prevHandoff == null) System.clearProperty(WebChatContext.WORKING_DIRECTORY);
            else System.setProperty(WebChatContext.WORKING_DIRECTORY, prevHandoff);
        }
    }

    @Test
    void executeChatQueuesDirectlyIntoLiveCliSessionWithoutSpawningSubprocess() throws Exception {
        AtomicInteger spawnCount = new AtomicInteger();
        client = new KompileCliHarnessClient(
                new ObjectMapper(),
                () -> List.of("fake-kompile"),
                (command, workingDirectory) -> {
                    spawnCount.incrementAndGet();
                    return new FakeProcess("", "", 0);
                },
                executor,
                scheduler);

        String sessionId = "live-cli-chat-1";
        Path workDir = tempDir.toRealPath();
        String canonicalId = KompileCliHarnessClient.harnessSessionId(workDir, sessionId);
        Path conversationsDir = tempDir.resolve(".kompile").resolve("conversations");
        ai.kompile.cli.common.chat.SessionChannelInbox.registerListener(conversationsDir, canonicalId);
        try {
            AgentChatRequest req = new AgentChatRequest();
            req.setMessage("queue this into my open cli chat");
            req.setSessionId(sessionId);
            req.setWorkingDirectory(workDir.toString());
            req.setAgentName("coder");

            var emitter = new org.springframework.web.servlet.mvc.method.annotation.SseEmitter();
            client.executeChat(req, emitter);

            assertEquals(0, spawnCount.get(),
                    "Must NOT spawn a competing kompile chat --exec subprocess when a live CLI owns the session");
            var claimed = ai.kompile.cli.common.chat.SessionChannelInbox.claimPendingRequests(
                    conversationsDir, canonicalId);
            assertEquals(1, claimed.size());
            assertEquals("queue this into my open cli chat", claimed.get(0).prompt());
            assertTrue(claimed.get(0).isWebSource());
            assertFalse(claimed.get(0).expectsResponse());
        } finally {
            ai.kompile.cli.common.chat.SessionChannelInbox.unregisterListener(conversationsDir, canonicalId);
        }
    }

    @Test
    void executeChatQueuesIntoExistingActiveWebRunWithoutSpawningSecondSubprocess() throws Exception {
        var stdoutPipe = new java.io.PipedOutputStream();
        var stdoutInput = new java.io.PipedInputStream(stdoutPipe);
        FakeProcess firstProcess = new FakeProcess(stdoutInput, "", 0);
        AtomicInteger spawnCount = new AtomicInteger();
        CountDownLatch firstStarted = new CountDownLatch(1);
        client = new KompileCliHarnessClient(
                new ObjectMapper(),
                () -> List.of("fake-kompile"),
                (command, workingDirectory) -> {
                    spawnCount.incrementAndGet();
                    firstStarted.countDown();
                    return firstProcess;
                },
                executor,
                scheduler);

        String sessionId = "already-running-web-chat";
        Path workDir = tempDir.toRealPath();
        AgentChatRequest first = new AgentChatRequest();
        first.setMessage("first turn");
        first.setSessionId(sessionId);
        first.setWorkingDirectory(workDir.toString());
        first.setAgentName("coder");

        String firstRunId = client.executeChat(first,
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter());
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS), "First run must start");

        // Publish activity with controlsOpen=true so live controls are active on the first run.
        stdoutPipe.write(("{\"seq\":1,\"type\":\"activity\",\"data\":{\"controlsOpen\":true,\"processes\":[],\"tasks\":[]}}\n")
                .getBytes(StandardCharsets.UTF_8));
        stdoutPipe.flush();

        long deadline = System.currentTimeMillis() + 3_000;
        AgentChatRequest second = new AgentChatRequest();
        second.setMessage("second message from another tab");
        second.setSessionId(sessionId);
        second.setWorkingDirectory(workDir.toString());
        second.setAgentName("coder");

        String routedRunId = client.executeChat(second,
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter());
        assertEquals(firstRunId, routedRunId, "Second message must route into the existing active run");
        assertEquals(1, spawnCount.get(), "Must NOT spawn a second subprocess for the same active chat");

        while (System.currentTimeMillis() < deadline
                && !firstProcess.stdin.toString(StandardCharsets.UTF_8).contains("second message from another tab")) {
            Thread.sleep(20);
        }
        String stdinContent = firstProcess.stdin.toString(StandardCharsets.UTF_8);
        assertTrue(stdinContent.contains("\"action\":\"input\""), stdinContent);
        assertTrue(stdinContent.contains("second message from another tab"), stdinContent);

        stdoutPipe.write("{\"seq\":2,\"type\":\"result\",\"text\":\"done\",\"exit\":0}\n".getBytes(StandardCharsets.UTF_8));
        stdoutPipe.close();
    }

    @Test
    void agyPassthroughReusesOnePersistentWorkerAcrossTurnsAndCancelsCooperatively() throws Exception {
        String prevMode = System.getProperty(WebChatContext.MODE);
        Path workDir = tempDir.toRealPath();
        System.setProperty(WebChatContext.MODE, "workspace");
        try {
            var store = new ai.kompile.cli.common.ChatWorkspaceStore();
            var project = store.register(workDir);
            var chat = store.createChat(project.id(), "Antigravity Chat", "agy", null);

            var workerStdoutWrite = new java.io.PipedOutputStream();
            var workerStdoutRead = new java.io.PipedInputStream(workerStdoutWrite);
            var workerStdinRead = new java.io.PipedInputStream();
            var workerStdinWrite = new java.io.PipedOutputStream(workerStdinRead);
            AtomicInteger spawnCount = new AtomicInteger();
            AtomicReference<List<String>> launchedCommand = new AtomicReference<>();
            CountDownLatch cancelReceived = new CountDownLatch(1);
            CountDownLatch closeReceived = new CountDownLatch(1);

            Process fakeWorker = new Process() {
                volatile boolean alive = true;
                @Override public OutputStream getOutputStream() { return workerStdinWrite; }
                @Override public InputStream getInputStream() { return workerStdoutRead; }
                @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
                @Override public int waitFor() { alive = false; return 0; }
                @Override public boolean waitFor(long timeout, TimeUnit unit) {
                    long end = System.nanoTime() + unit.toNanos(timeout);
                    while (alive && System.nanoTime() < end) {
                        try { Thread.sleep(10); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                    }
                    return !alive;
                }
                @Override public int exitValue() { return 0; }
                @Override public void destroy() { alive = false; try { workerStdoutWrite.close(); } catch (Exception ignored) { } }
                @Override public Process destroyForcibly() { destroy(); return this; }
                @Override public boolean isAlive() { return alive; }
            };

            ObjectMapper mapper = new ObjectMapper();
            Thread responder = new Thread(() -> {
                try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(workerStdinRead, StandardCharsets.UTF_8))) {
                    workerStdoutWrite.write("{\"type\":\"worker_ready\",\"version\":1,\"framework\":\"agy\"}\n".getBytes(StandardCharsets.UTF_8));
                    workerStdoutWrite.flush();
                    String line;
                    while ((line = in.readLine()) != null) {
                        JsonNode frame = mapper.readTree(line);
                        String action = frame.path("action").asText("");
                        if ("turn".equals(action)) {
                            String raw = frame.path("rawInput").asText("");
                            if ("slow-turn".equals(raw)) {
                                workerStdoutWrite.write("{\"seq\":1,\"type\":\"text\",\"text\":\"working\"}\n".getBytes(StandardCharsets.UTF_8));
                                workerStdoutWrite.flush();
                                // Wait for cancel frame before emitting turn error.
                                String next = in.readLine();
                                if (next != null && next.contains("\"action\":\"cancel\"")) {
                                    cancelReceived.countDown();
                                }
                                workerStdoutWrite.write("{\"seq\":2,\"type\":\"error\",\"message\":\"cancelled\",\"exit\":130}\n".getBytes(StandardCharsets.UTF_8));
                                workerStdoutWrite.flush();
                            } else {
                                workerStdoutWrite.write(("{\"seq\":1,\"type\":\"text\",\"text\":\"echo:" + raw + "\"}\n").getBytes(StandardCharsets.UTF_8));
                                workerStdoutWrite.write(("{\"seq\":2,\"type\":\"result\",\"text\":\"echo:" + raw + "\",\"exit\":0,\"tools\":0}\n").getBytes(StandardCharsets.UTF_8));
                                workerStdoutWrite.flush();
                            }
                        } else if ("close".equals(action)) {
                            closeReceived.countDown();
                            fakeWorker.destroy();
                            return;
                        }
                    }
                } catch (Exception ignored) { }
            }, "fake-agy-worker");
            responder.setDaemon(true);
            responder.start();

            client = new KompileCliHarnessClient(
                    mapper,
                    () -> List.of("fake-kompile"),
                    (command, dir) -> {
                        spawnCount.incrementAndGet();
                        launchedCommand.set(command);
                        return fakeWorker;
                    },
                    executor,
                    scheduler);

            // Turn 1
            List<String> turn1Events = new CopyOnWriteArrayList<>();
            AgentChatRequest req1 = new AgentChatRequest();
            req1.setMessage("hello-1");
            req1.setSessionId(chat.id());
            req1.setWorkingDirectory(workDir.toString());
            client.runTurn("harness-11111111111111111111111111111111", req1, new KompileCliHarnessClient.HarnessEventSink() {
                @Override public void send(String event, Object data) { turn1Events.add(event + ":" + data); }
                @Override public void complete() { }
            });
            assertTrue(launchedCommand.get().contains("--web-passthrough-worker"), String.valueOf(launchedCommand.get()));
            assertTrue(turn1Events.stream().anyMatch(e -> e.contains("echo:hello-1")), turn1Events.toString());

            // Turn 2: reuses the SAME worker process!
            List<String> turn2Events = new CopyOnWriteArrayList<>();
            AgentChatRequest req2 = new AgentChatRequest();
            req2.setMessage("hello-2");
            req2.setSessionId(chat.id());
            req2.setWorkingDirectory(workDir.toString());
            client.runTurn("harness-22222222222222222222222222222222", req2, new KompileCliHarnessClient.HarnessEventSink() {
                @Override public void send(String event, Object data) { turn2Events.add(event + ":" + data); }
                @Override public void complete() { }
            });
            assertEquals(1, spawnCount.get(), "Turn 2 must reuse the live persistent agy worker");
            assertTrue(turn2Events.stream().anyMatch(e -> e.contains("echo:hello-2")), turn2Events.toString());

            // Turn 3: cancel mid-turn cooperatively without destroying the worker!
            CountDownLatch slowChunk = new CountDownLatch(1);
            AgentChatRequest req3 = new AgentChatRequest();
            req3.setMessage("slow-turn");
            req3.setSessionId(chat.id());
            req3.setWorkingDirectory(workDir.toString());
            String slowRunId = "harness-33333333333333333333333333333333";
            CompletableFuture<Void> slowFuture = CompletableFuture.runAsync(() ->
                    client.runTurn(slowRunId, req3, new KompileCliHarnessClient.HarnessEventSink() {
                        @Override public void send(String event, Object data) {
                            if ("chunk".equals(event)) slowChunk.countDown();
                        }
                        @Override public void complete() { }
                    }));
            assertTrue(slowChunk.await(5, TimeUnit.SECONDS), "slow turn must start streaming");
            assertTrue(client.cancel(slowRunId));
            assertTrue(cancelReceived.await(5, TimeUnit.SECONDS), "cancel must be delivered as a JSONL cancel frame");
            slowFuture.get(5, TimeUnit.SECONDS);
            assertTrue(fakeWorker.isAlive(), "cooperative cancel must NOT kill the persistent worker process");

            // Turn 4: still reuses the SAME live worker!
            List<String> turn4Events = new CopyOnWriteArrayList<>();
            AgentChatRequest req4 = new AgentChatRequest();
            req4.setMessage("after-cancel");
            req4.setSessionId(chat.id());
            req4.setWorkingDirectory(workDir.toString());
            client.runTurn("harness-44444444444444444444444444444444", req4, new KompileCliHarnessClient.HarnessEventSink() {
                @Override public void send(String event, Object data) { turn4Events.add(event + ":" + data); }
                @Override public void complete() { }
            });
            assertEquals(1, spawnCount.get(), "Turn after cancel must still reuse the live persistent worker");
            assertTrue(turn4Events.stream().anyMatch(e -> e.contains("echo:after-cancel")), turn4Events.toString());

            client.close();
            assertTrue(closeReceived.await(5, TimeUnit.SECONDS), "client.close() must send close frame to persistent workers");
            assertFalse(fakeWorker.isAlive());
        } finally {
            if (prevMode == null) System.clearProperty(WebChatContext.MODE);
            else System.setProperty(WebChatContext.MODE, prevMode);
        }
    }

    @Test
    void agyPassthroughFallsBackToOneShotWhenWorkerExitsBeforeReady() throws Exception {
        String prevMode = System.getProperty(WebChatContext.MODE);
        Path workDir = tempDir.toRealPath();
        System.setProperty(WebChatContext.MODE, "workspace");
        try {
            var store = new ai.kompile.cli.common.ChatWorkspaceStore();
            var project = store.register(workDir);
            var chat = store.createChat(project.id(), "Older CLI Agy Chat", "agy", null);

            List<List<String>> commands = new CopyOnWriteArrayList<>();
            client = new KompileCliHarnessClient(
                    new ObjectMapper(),
                    () -> List.of("fake-kompile"),
                    (command, dir) -> {
                        commands.add(command);
                        if (command.contains("--web-passthrough-worker")) {
                            return new FakeProcess("", "Unknown option: --web-passthrough-worker", 2);
                        }
                        return new FakeProcess(
                                "{\"seq\":1,\"type\":\"text\",\"text\":\"fallback-ok\"}\n"
                                        + "{\"seq\":2,\"type\":\"result\",\"text\":\"fallback-ok\",\"exit\":0,\"tools\":0}\n",
                                "", 0);
                    },
                    executor,
                    scheduler);

            List<String> events = new CopyOnWriteArrayList<>();
            AgentChatRequest req = new AgentChatRequest();
            req.setMessage("hello");
            req.setSessionId(chat.id());
            req.setWorkingDirectory(workDir.toString());
            client.runTurn("harness-55555555555555555555555555555555", req, new KompileCliHarnessClient.HarnessEventSink() {
                @Override public void send(String event, Object data) { events.add(event + ":" + data); }
                @Override public void complete() { }
            });

            assertEquals(2, commands.size(), "must attempt persistent worker then fall back to one-shot");
            assertTrue(commands.get(0).contains("--web-passthrough-worker"));
            assertFalse(commands.get(1).contains("--web-passthrough-worker"));
            assertTrue(events.stream().anyMatch(e -> e.contains("fallback-ok")), events.toString());
        } finally {
            if (prevMode == null) System.clearProperty(WebChatContext.MODE);
            else System.setProperty(WebChatContext.MODE, prevMode);
        }
    }

    @Test
    void agyPassthroughFallsBackWhenWorkerHangsBeforeEmittingReady() throws Exception {
        String prevMode = System.getProperty(WebChatContext.MODE);
        Path workDir = tempDir.toRealPath();
        System.setProperty(WebChatContext.MODE, "workspace");
        try {
            var store = new ai.kompile.cli.common.ChatWorkspaceStore();
            var project = store.register(workDir);
            var chat = store.createChat(project.id(), "Stuck Worker Agy Chat", "agy", null);

            var stuckPipeOut = new java.io.PipedOutputStream();
            var stuckPipeIn = new java.io.PipedInputStream(stuckPipeOut);
            var stuckDestroyed = new AtomicBoolean(false);
            Process stuckWorker = new Process() {
                @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
                @Override public InputStream getInputStream() { return stuckPipeIn; }
                @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
                @Override public int waitFor() { return 1; }
                @Override public boolean waitFor(long timeout, TimeUnit unit) { return stuckDestroyed.get(); }
                @Override public int exitValue() { return 1; }
                @Override public boolean isAlive() { return !stuckDestroyed.get(); }
                @Override public void destroy() {
                    stuckDestroyed.set(true);
                    try { stuckPipeOut.close(); } catch (IOException ignored) { }
                }
                @Override public Process destroyForcibly() { destroy(); return this; }
            };

            List<List<String>> commands = new CopyOnWriteArrayList<>();
            client = new KompileCliHarnessClient(
                    new ObjectMapper(),
                    () -> List.of("fake-kompile"),
                    (command, dir) -> {
                        commands.add(command);
                        if (command.contains("--web-passthrough-worker")) {
                            return stuckWorker;
                        }
                        return new FakeProcess(
                                "{\"seq\":1,\"type\":\"text\",\"text\":\"timeout-fallback-ok\"}\n"
                                        + "{\"seq\":2,\"type\":\"result\",\"text\":\"timeout-fallback-ok\",\"exit\":0,\"tools\":0}\n",
                                "", 0);
                    },
                    executor,
                    scheduler);
            client.setPassthroughWorkerReadyTimeoutMs(200L);

            long start = System.currentTimeMillis();
            List<String> events = new CopyOnWriteArrayList<>();
            AgentChatRequest req = new AgentChatRequest();
            req.setMessage("hello");
            req.setSessionId(chat.id());
            req.setWorkingDirectory(workDir.toString());
            client.runTurn("harness-66666666666666666666666666666666", req, new KompileCliHarnessClient.HarnessEventSink() {
                @Override public void send(String event, Object data) { events.add(event + ":" + data); }
                @Override public void complete() { }
            });
            long elapsed = System.currentTimeMillis() - start;

            assertTrue(elapsed < 5_000L, "stuck worker ready handshake must time out promptly (took " + elapsed + "ms)");
            assertTrue(stuckDestroyed.get(), "timed-out worker must be closed and destroyed");
            assertEquals(2, commands.size(), "must fall back to one-shot after worker_ready timeout");
            assertTrue(events.stream().anyMatch(e -> e.contains("timeout-fallback-ok")), events.toString());
        } finally {
            if (prevMode == null) System.clearProperty(WebChatContext.MODE);
            else System.setProperty(WebChatContext.MODE, prevMode);
        }
    }

    @Test
    void persistentWorkerRoutesLiveControlFramesThroughWorkerStdin() throws Exception {
        String prevMode = System.getProperty(WebChatContext.MODE);
        Path workDir = tempDir.toRealPath();
        System.setProperty(WebChatContext.MODE, "workspace");
        try {
            var store = new ai.kompile.cli.common.ChatWorkspaceStore();
            var project = store.register(workDir);
            var chat = store.createChat(project.id(), "Live Control Worker Chat", "agy", null);

            var workerStdoutWrite = new java.io.PipedOutputStream();
            var workerStdoutRead = new java.io.PipedInputStream(workerStdoutWrite);
            var workerStdinWrite = new java.io.PipedOutputStream();
            var workerStdinRead = new java.io.PipedInputStream(workerStdinWrite);
            var alive = new AtomicBoolean(true);
            var activitySent = new CountDownLatch(1);
            var liveControlReceived = new CountDownLatch(1);
            var receivedControlAction = new AtomicReference<String>();
            var receivedControlText = new AtomicReference<String>();

            Thread workerLoop = new Thread(() -> {
                ObjectMapper om = new ObjectMapper();
                try (var reader = new BufferedReader(new InputStreamReader(workerStdinRead, StandardCharsets.UTF_8));
                     var out = new PrintStream(workerStdoutWrite, true, StandardCharsets.UTF_8)) {
                    out.println("{\"type\":\"worker_ready\",\"version\":1}");
                    String line;
                    while ((line = reader.readLine()) != null) {
                        JsonNode req = om.readTree(line);
                        String action = req.path("action").asText("");
                        if ("close".equals(action)) break;
                        if ("turn".equals(action)) {
                            out.println("{\"seq\":1,\"type\":\"activity\",\"data\":{\"controlsOpen\":true,\"turnActive\":true,\"processes\":[]}}");
                            // Wait for the live control frame before finishing the turn
                            String ctrlLine = reader.readLine();
                            if (ctrlLine != null) {
                                JsonNode ctrl = om.readTree(ctrlLine);
                                receivedControlAction.set(ctrl.path("action").asText(""));
                                receivedControlText.set(ctrl.path("text").asText(""));
                                liveControlReceived.countDown();
                                out.println("{\"seq\":2,\"type\":\"control\",\"data\":{\"requestId\":\""
                                        + ctrl.path("requestId").asText("") + "\",\"action\":\"input\",\"ok\":true,\"queued\":true,\"message\":\"Queued\"}}");
                            }
                            out.println("{\"seq\":3,\"type\":\"text\",\"text\":\"done\"}");
                            out.println("{\"seq\":4,\"type\":\"result\",\"text\":\"done\",\"exit\":0,\"tools\":0}");
                        }
                    }
                } catch (IOException ignored) {
                } finally {
                    alive.set(false);
                }
            }, "fake-live-control-worker");
            workerLoop.setDaemon(true);
            workerLoop.start();

            Process fakeWorker = new Process() {
                @Override public OutputStream getOutputStream() { return workerStdinWrite; }
                @Override public InputStream getInputStream() { return workerStdoutRead; }
                @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
                @Override public int waitFor() { alive.set(false); return 0; }
                @Override public boolean waitFor(long timeout, TimeUnit unit) { return !alive.get(); }
                @Override public int exitValue() { return 0; }
                @Override public boolean isAlive() { return alive.get(); }
                @Override public void destroy() {
                    alive.set(false);
                    try { workerStdinWrite.close(); } catch (IOException ignored) { }
                    try { workerStdoutWrite.close(); } catch (IOException ignored) { }
                }
                @Override public Process destroyForcibly() { destroy(); return this; }
            };

            ObjectMapper om = new ObjectMapper();
            client = new KompileCliHarnessClient(
                    om,
                    () -> List.of("fake-kompile"),
                    (command, dir) -> fakeWorker,
                    executor,
                    scheduler);

            String runId = "harness-77777777777777777777777777777777";
            AgentChatRequest req = new AgentChatRequest();
            req.setMessage("first");
            req.setSessionId(chat.id());
            req.setWorkingDirectory(workDir.toString());
            CompletableFuture<Void> turnFuture = CompletableFuture.runAsync(() ->
                    client.runTurn(runId, req, new KompileCliHarnessClient.HarnessEventSink() {
                        @Override public void send(String event, Object data) {
                            if ("activity".equals(event)) activitySent.countDown();
                        }
                        @Override public void complete() { }
                    }));

            assertTrue(activitySent.await(5, TimeUnit.SECONDS), "activity event must open live controls");
            JsonNode controlFrame = om.readTree("{\"version\":1,\"requestId\":\"ctrl-1\",\"action\":\"input\",\"text\":\"follow up\"}");
            Map<String, Object> ack = client.control(runId, controlFrame);
            assertEquals(Boolean.TRUE, ack.get("accepted"), String.valueOf(ack));
            assertTrue(liveControlReceived.await(5, TimeUnit.SECONDS), "worker must receive control frame on stdin");
            assertEquals("input", receivedControlAction.get());
            assertEquals("follow up", receivedControlText.get());
            turnFuture.get(5, TimeUnit.SECONDS);
            client.close();
        } finally {
            if (prevMode == null) System.clearProperty(WebChatContext.MODE);
            else System.setProperty(WebChatContext.MODE, prevMode);
        }
    }
}
