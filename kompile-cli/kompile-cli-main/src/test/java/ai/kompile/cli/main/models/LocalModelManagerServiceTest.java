package ai.kompile.cli.main.models;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.KompileLocalServingBootstrap;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.exec.ChatSessionStateStore;
import ai.kompile.cli.main.chat.exec.HeadlessAgentRunner;
import ai.kompile.cli.main.chat.exec.HeadlessRunEvent;
import ai.kompile.cli.main.chat.exec.WebChatInput;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class LocalModelManagerServiceTest {

    private final List<HttpServer> startedServers = new ArrayList<>();

    @AfterEach
    void cleanup() {
        LocalModelManagerService.resetForTests();
        for (HttpServer server : startedServers) {
            server.stop(0);
        }
        startedServers.clear();
    }

    @Test
    void probeRecognizesStandaloneStatusAndHealthAndRejectsUnloadedModel() throws Exception {
        AtomicBoolean loaded = new AtomicBoolean(true);
        HttpServer statusOnly = startFakeServingServer("Qwen2.5-0.5B-Instruct", loaded, false);
        String statusUrl = "http://127.0.0.1:" + statusOnly.getAddress().getPort();

        assertTrue(LocalModelManagerService.probeHttpHealthy(statusUrl));
        LocalModelManagerService.RunningServer srv = new LocalModelManagerService.RunningServer(
                "Qwen2.5-0.5B-Instruct", -1L, "127.0.0.1", statusOnly.getAddress().getPort(),
                statusUrl, LocalModelManagerService.MODE_AUTO_SERVING, "2026-12-12T00:00:00Z", "");
        assertTrue(LocalModelManagerService.probeServingEndpointHealthy(srv));

        loaded.set(false);
        assertFalse(LocalModelManagerService.probeServingEndpointHealthy(srv),
                "an unloaded /api/llm/status server must not be treated as ready");

        HttpServer healthOnly = startFakeServingServer("Qwen2.5-0.5B-Instruct", new AtomicBoolean(true), true);
        String healthUrl = "http://127.0.0.1:" + healthOnly.getAddress().getPort();
        assertTrue(LocalModelManagerService.probeHttpHealthy(healthUrl));
    }

    @Test
    void ensureWarmServerReusesResidentSubprocessAcrossTurnsAndEnablesPrefixCache(@TempDir Path tempDir)
            throws Exception {
        Path home = tempDir.resolve("kompile-home");
        List<Map<String, Object>> launchOptions = new CopyOnWriteArrayList<>();
        AtomicInteger launches = new AtomicInteger();

        LocalModelManagerService.setDetachedStarterForTests((config, timeoutSeconds, opts) -> {
            launches.incrementAndGet();
            launchOptions.add(Map.copyOf(opts));
            HttpServer server;
            try {
                server = startFakeServingServer(config.getModel(), new AtomicBoolean(true), false);
            } catch (IOException e) {
                throw new KompileLocalServingBootstrap.BootstrapException(e.getMessage(), e);
            }
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            Path modelFile = tempDir.resolve(config.getModel() + ".sdz");
            return new KompileLocalServingBootstrap.StartupResult(
                    config.getModel(), modelFile, null, baseUrl,
                    new KompileLocalServingBootstrap.LauncherArtifact(tempDir.resolve("serving.jar"), false),
                    null, null, null);
        });

        ChatConfig turn1 = new ChatConfig("kompile-local", null, "Qwen2.5-0.5B-Instruct", null);
        URI first = LocalModelManagerService.ensureWarmServer(home, turn1, 60);
        assertEquals(1, launches.get());
        assertEquals(Boolean.TRUE, launchOptions.get(0).get("detached"));
        assertEquals(Boolean.TRUE, launchOptions.get(0).get("prefixCacheEnabled"));
        assertFalse(launchOptions.get(0).containsKey("prefixCacheMaxBytes"),
                "auto-sized serving must let GenerationPipeline size prefixCacheMaxBytes from real device headroom");
        assertEquals(Boolean.TRUE, launchOptions.get(0).get("autoSizeRuntimeEnvelope"));
        assertFalse(launchOptions.get(0).containsKey("maxPrefillLength"));
        assertTrue(((Number) launchOptions.get(0).get("idleShutdownMs")).longValue() > 0L);

        // Turn 2 (simulating a brand-new web harness CLI process) reuses the exact same warm server.
        ChatConfig turn2 = new ChatConfig("kompile-local", null, "qwen2.5-0.5b-instruct", null);
        URI second = LocalModelManagerService.ensureWarmServer(home, turn2, 60);
        assertEquals(first, second);
        assertEquals(1, launches.get(), "second turn must reuse the warm serving subprocess");

        // Persisting a sizing override for this model automatically restarts the warm server!
        LocalModelRuntimeConfig.updateModel(home, "Qwen2.5-0.5B-Instruct", 16384, true, 24576, true, 2048, true);
        URI resized = LocalModelManagerService.ensureWarmServer(home, turn2, 60);
        assertNotEquals(first, resized);
        assertEquals(2, launches.get(), "config override change must recycle warm server");
        assertEquals(16384, launchOptions.get(1).get("maxPrefillLength"));
        assertEquals(24576, launchOptions.get(1).get("maxKvCacheLength"));
        assertEquals(2048, launchOptions.get(1).get("prefillChunkSize"));

        // Null/blank model defaults to DEFAULT_MODEL and also resolves the warm server.
        URI defaultResolved = LocalModelManagerService.resolveRunningEndpoint(home, (String) null);
        assertEquals(resized, defaultResolved);

        // Switching to a different model launches a replacement and updates servers.json.
        ChatConfig modelB = new ChatConfig("kompile-local", null, "Qwen2.5-1.5B-Instruct", null);
        URI third = LocalModelManagerService.ensureWarmServer(home, modelB, 60);
        assertNotEquals(resized, third);
        assertEquals(3, launches.get());
        List<LocalModelManagerService.RunningServer> recorded = LocalModelManagerService.loadAndPruneServers(home);
        assertEquals(1, recorded.size(), "auto-managed capacity=1 must evict prior auto model entry");
        assertEquals("Qwen2.5-1.5B-Instruct", recorded.get(0).modelId());
    }

    @Test
    void startServerEnablesPrefixCacheAndReusesAlreadyRunningServer(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("kompile-home");
        List<Map<String, Object>> launchOptions = new CopyOnWriteArrayList<>();
        AtomicInteger launches = new AtomicInteger();

        LocalModelManagerService.setDetachedStarterForTests((config, timeoutSeconds, opts) -> {
            launches.incrementAndGet();
            launchOptions.add(Map.copyOf(opts));
            HttpServer server;
            try {
                server = startFakeServingServer(config.getModel(), new AtomicBoolean(true), false);
            } catch (IOException e) {
                throw new KompileLocalServingBootstrap.BootstrapException(e.getMessage(), e);
            }
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            return new KompileLocalServingBootstrap.StartupResult(
                    config.getModel(), tempDir.resolve("m.sdz"), null, baseUrl,
                    new KompileLocalServingBootstrap.LauncherArtifact(tempDir.resolve("serving.jar"), false),
                    null, null, null);
        });

        var first = LocalModelManagerService.startServer(
                home, tempDir, "Qwen2.5-0.5B-Instruct", "127.0.0.1", null, false, 60);
        assertTrue(first.path("ok").asBoolean());
        assertFalse(first.path("alreadyRunning").asBoolean(false));
        assertEquals(1, launches.get());
        assertEquals(Boolean.TRUE, launchOptions.get(0).get("prefixCacheEnabled"));
        assertEquals(Boolean.TRUE, launchOptions.get(0).get("autoSizeRuntimeEnvelope"));
        assertFalse(launchOptions.get(0).containsKey("maxPrefillLength"));

        var second = LocalModelManagerService.startServer(
                home, tempDir, "Qwen2.5-0.5B-Instruct", "127.0.0.1", null, false, 60);
        assertTrue(second.path("ok").asBoolean());
        assertTrue(second.path("alreadyRunning").asBoolean(false),
                "second startServer must detect live standalone server via /api/llm/status or /health");
        assertEquals(1, launches.get());
    }

    @Test
    void adHocChatStartIsVisibleInStatusAndListAndAcknowledgedByStartServer(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("kompile-home");
        java.util.concurrent.CountDownLatch insideStarter = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowFinish = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger launches = new AtomicInteger();

        LocalModelManagerService.setDetachedStarterForTests((config, timeoutSeconds, opts) -> {
            launches.incrementAndGet();
            @SuppressWarnings("unchecked")
            var progress = (java.util.function.Consumer<KompileLocalServingBootstrap.StartupProgress>)
                    opts.get(KompileLocalServingBootstrap.PROGRESS_LISTENER_OPTION);
            if (progress != null) {
                progress.accept(new KompileLocalServingBootstrap.StartupProgress(
                        "loading_model",
                        "Loading " + config.getModel() + " weights...",
                        config.getModel(),
                        "Reading cached .sdz",
                        1500L));
            }
            insideStarter.countDown();
            try {
                assertTrue(allowFinish.await(10, java.util.concurrent.TimeUnit.SECONDS));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            HttpServer server;
            try {
                server = startFakeServingServer(config.getModel(), new AtomicBoolean(true), false);
            } catch (IOException e) {
                throw new KompileLocalServingBootstrap.BootstrapException(e.getMessage(), e);
            }
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            return new KompileLocalServingBootstrap.StartupResult(
                    config.getModel(), tempDir.resolve("gemma.sdz"), null, baseUrl,
                    new KompileLocalServingBootstrap.LauncherArtifact(tempDir.resolve("serving.jar"), false),
                    null, null, null);
        });

        ChatConfig chatCfg = new ChatConfig("kompile-local", null, "ego-ai/Gemma-4-31B-Persona-Voice-GGUF", null);
        java.util.concurrent.atomic.AtomicReference<URI> chatUri = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Throwable> chatErr = new java.util.concurrent.atomic.AtomicReference<>();
        Thread chatThread = new Thread(() -> {
            try {
                chatUri.set(LocalModelManagerService.ensureWarmServer(home, chatCfg, 60));
            } catch (Throwable t) {
                chatErr.set(t);
            }
        });
        chatThread.start();
        assertTrue(insideStarter.await(5, java.util.concurrent.TimeUnit.SECONDS));

        // While ad-hoc chat is mid-load, status() and list() must immediately surface it!
        ObjectNode statusDuringLoad = LocalModelManagerService.status(home, tempDir);
        JsonNode activeStarts = statusDuringLoad.path("activeStarts");
        assertEquals(1, activeStarts.size(), "status() must expose in-flight chat start");
        assertEquals("ego-ai/Gemma-4-31B-Persona-Voice-GGUF", activeStarts.get(0).path("modelId").asText());
        assertEquals("chat", activeStarts.get(0).path("source").asText());
        assertEquals("loading_model", activeStarts.get(0).path("phase").asText());
        assertTrue(activeStarts.get(0).path("jobId").asText().startsWith("shared-"));

        ObjectNode listDuringLoad = LocalModelManagerService.list(home, tempDir);
        boolean foundStarting = false;
        for (JsonNode m : listDuringLoad.path("models")) {
            if ("ego-ai/Gemma-4-31B-Persona-Voice-GGUF".equals(m.path("id").asText())) {
                foundStarting = m.path("starting").asBoolean(false)
                        && "chat".equals(m.path("startingSource").asText());
            }
        }
        assertTrue(foundStarting, "list() must mark ad-hoc chat in-flight model as starting");

        // Let ad-hoc chat finish loading; starts.json clears and Models tab startServer acknowledges it!
        allowFinish.countDown();
        chatThread.join(10_000);
        assertNull(chatErr.get());
        assertNotNull(chatUri.get());

        assertTrue(LocalModelManagerService.activeStarts(home).isEmpty());
        ObjectNode manualStart = LocalModelManagerService.startServer(
                home, tempDir, "ego-ai/Gemma-4-31B-Persona-Voice-GGUF", "127.0.0.1", null, false, 60);
        assertTrue(manualStart.path("ok").asBoolean());
        assertTrue(manualStart.path("alreadyRunning").asBoolean(),
                "Models tab startServer must acknowledge model already loaded by ad-hoc chat");
        assertEquals(chatUri.get().toString(), manualStart.path("server").path("baseUrl").asText());
        assertTrue(manualStart.path("message").asText().contains("loaded by chat"));
        assertEquals(1, launches.get(), "must reuse the exact same server without spawning a second one");
    }

    @Test
    void ensureWarmServerReusesManuallyStartedServerWithCustomSizingOverrides(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("kompile-home");
        AtomicInteger launches = new AtomicInteger();

        LocalModelManagerService.setDetachedStarterForTests((config, timeoutSeconds, opts) -> {
            launches.incrementAndGet();
            HttpServer server;
            try {
                server = startFakeServingServer(config.getModel(), new AtomicBoolean(true), false);
            } catch (IOException e) {
                throw new KompileLocalServingBootstrap.BootstrapException(e.getMessage(), e);
            }
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            return new KompileLocalServingBootstrap.StartupResult(
                    config.getModel(), tempDir.resolve("m.sdz"), null, baseUrl,
                    new KompileLocalServingBootstrap.LauncherArtifact(tempDir.resolve("serving.jar"), false),
                    null, null, null);
        });

        // Start from Models tab with explicit sizing overrides.
        ObjectNode started = LocalModelManagerService.startServer(
                home, tempDir, "ego-ai/Gemma-4-31B-Persona-Voice-GGUF", "127.0.0.1", null, false, 60,
                14336, 16384, 512);
        assertTrue(started.path("ok").asBoolean());
        String expectedUrl = started.path("server").path("baseUrl").asText();
        assertEquals(1, launches.get());

        // Ad-hoc chat turn for the same model must reuse that server instead of killing it.
        ChatConfig chatCfg = new ChatConfig("kompile-local", null, "ego-ai/Gemma-4-31B-Persona-Voice-GGUF", null);
        URI reused = LocalModelManagerService.ensureWarmServer(home, chatCfg, 60);
        assertEquals(expectedUrl, reused.toString());
        assertEquals(1, launches.get(), "ad-hoc chat must reuse Models-tab server with custom sizing overrides");
    }

    @Test
    void headlessWebChatReusesWarmServerAcrossMultipleTurnsAndHandlesModelSwitch(@TempDir Path workDir)
            throws Exception {
        AtomicInteger launches = new AtomicInteger();
        AtomicInteger modelACalls = new AtomicInteger();
        AtomicInteger modelBCalls = new AtomicInteger();
        AtomicInteger titleRequests = new AtomicInteger();

        LocalModelManagerService.setDetachedStarterForTests((config, timeoutSeconds, opts) -> {
            launches.incrementAndGet();
            AtomicInteger counter = "Model-B".equals(config.getModel()) ? modelBCalls : modelACalls;
            HttpServer server;
            try {
                server = startFakeChatServer(config.getModel(), counter, titleRequests);
            } catch (IOException e) {
                throw new KompileLocalServingBootstrap.BootstrapException(e.getMessage(), e);
            }
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            return new KompileLocalServingBootstrap.StartupResult(
                    config.getModel(), workDir.resolve(config.getModel() + ".sdz"), null, baseUrl,
                    new KompileLocalServingBootstrap.LauncherArtifact(workDir.resolve("serving.jar"), false),
                    null, null, null);
        });

        ChatSessionStateStore stateStore = new ChatSessionStateStore(workDir.resolve("session-state"));
        stateStore.updateModel("web-sess-1", workDir, "Model-A");

        // Turn 1: cold start for Model-A.
        ChatConfig cfg1 = new ChatConfig("kompile-local", null, "Model-A", null);
        List<HeadlessRunEvent> events1 = new ArrayList<>();
        HeadlessAgentRunner.Result res1 = new HeadlessAgentRunner().run(new HeadlessAgentRunner.Options(
                "Hello 1", "web-sess-1", false, null, null,
                HeadlessAgentRunner.OutputMode.JSON, workDir, 30_000L, null, null,
                null, events1::add, cfg1, null, false, false, null, true,
                List.of(), new WebChatInput(WebChatInput.VERSION, "Hello 1", "", "web-sess-1"), stateStore));
        assertEquals(0, res1.exitCode());
        assertEquals(1, launches.get());
        assertEquals(1, modelACalls.get());

        // Turn 2 (fresh HeadlessAgentRunner + fresh ChatConfig, as a new web-harness CLI process does):
        // must reuse Model-A's warm server with ZERO extra launches.
        ChatConfig cfg2 = new ChatConfig("kompile-local", null, "Model-A", null);
        List<HeadlessRunEvent> events2 = new ArrayList<>();
        HeadlessAgentRunner.Result res2 = new HeadlessAgentRunner().run(new HeadlessAgentRunner.Options(
                "Hello 2", "web-sess-1", true, null, null,
                HeadlessAgentRunner.OutputMode.JSON, workDir, 30_000L, null, null,
                null, events2::add, cfg2, null, false, false, null, true,
                List.of(), new WebChatInput(WebChatInput.VERSION, "Hello 2", "", "web-sess-1"), stateStore));
        assertEquals(0, res2.exitCode());
        assertEquals(1, launches.get(), "Turn 2 must reuse warm server instead of reloading model");
        assertEquals(2, modelACalls.get());

        // Turn 3: user switches session model to Model-B; even if cfg3 inherited Model-A's URL,
        // HeadlessAgentRunner drops the stale URL and routes to Model-B.
        stateStore.updateModel("web-sess-1", workDir, "Model-B");
        ChatConfig cfg3 = new ChatConfig("kompile-local", null, "Model-A", cfg2.getBaseUrl());
        List<HeadlessRunEvent> events3 = new ArrayList<>();
        HeadlessAgentRunner.Result res3 = new HeadlessAgentRunner().run(new HeadlessAgentRunner.Options(
                "Hello 3", "web-sess-1", true, null, null,
                HeadlessAgentRunner.OutputMode.JSON, workDir, 30_000L, null, null,
                null, events3::add, cfg3, null, false, false, null, true,
                List.of(), new WebChatInput(WebChatInput.VERSION, "Hello 3", "", "web-sess-1"), stateStore));
        assertEquals(0, res3.exitCode());
        assertEquals(2, launches.get());
        assertEquals(1, modelBCalls.get(), "Model switch must hit Model-B, not stale Model-A server");
        assertEquals(0, titleRequests.get(),
                "kompile-local must not issue a competing ChatTitleGenerator request on the single-tenant runner");
    }

    @Test
    void directLlmClientReconnectsWhenManagedPersistentServerExits(@TempDir Path tempDir) throws Exception {
        AtomicInteger launches = new AtomicInteger();
        List<HttpServer> spawned = new ArrayList<>();

        LocalModelManagerService.setDetachedStarterForTests((config, timeoutSeconds, opts) -> {
            int n = launches.incrementAndGet();
            HttpServer server;
            try {
                server = startFakeChatServer(config.getModel() + "#" + n, new AtomicInteger(), new AtomicInteger());
            } catch (IOException e) {
                throw new KompileLocalServingBootstrap.BootstrapException(e.getMessage(), e);
            }
            spawned.add(server);
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            return new KompileLocalServingBootstrap.StartupResult(
                    config.getModel(), tempDir.resolve("m.sdz"), null, baseUrl,
                    new KompileLocalServingBootstrap.LauncherArtifact(tempDir.resolve("serving.jar"), false),
                    null, null, null);
        });

        Path home = KompileHome.homeDirectory().toPath();
        ChatConfig config = new ChatConfig("kompile-local", null, "Qwen2.5-0.5B-Instruct", null);
        URI first = LocalModelManagerService.ensureWarmServer(home, config, 60);
        config.setManagedLocalServingUrl(first.toString());

        // Simulate idle auto-shutdown of the first serving subprocess before the next request.
        spawned.get(0).stop(0);

        try (DirectLlmClient client = new DirectLlmClient(config, JsonUtils.standardMapper())) {
            DirectLlmClient.StreamResult res = client.streamChat("hi after idle", "sys", null, null);
            assertFalse(res.failed, "reconnect should succeed: " + res.failureMessage);
            assertEquals("reply-from-Qwen2.5-0.5B-Instruct#2", res.text);
        }
        assertEquals(2, launches.get());
        assertNotEquals(first.toString(), config.getBaseUrl());
        assertTrue(config.isLocalServingManagedUrl());
    }

    @Test
    void stopAutoServersStopsOnlyAutoManagedServersAndPreservesExplicit(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("kompile-home");
        LocalModelManagerService.setDetachedStarterForTests((config, timeoutSeconds, opts) -> {
            HttpServer server;
            try {
                server = startFakeServingServer(config.getModel(), new AtomicBoolean(true), false);
            } catch (IOException e) {
                throw new KompileLocalServingBootstrap.BootstrapException(e.getMessage(), e);
            }
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            return new KompileLocalServingBootstrap.StartupResult(
                    config.getModel(), tempDir.resolve(config.getModel() + ".sdz"), null, baseUrl,
                    new KompileLocalServingBootstrap.LauncherArtifact(tempDir.resolve("serving.jar"), false),
                    null, null, null);
        });

        // Explicitly allow 2 resident slots so both explicit and auto servers coexist for this test.
        LocalModelRuntimeConfig.applyPatch(home, null, new LocalModelRuntimeConfig.RuntimePatch(
                null, false, null, false, null, false, null, false, null, false,
                null, false, null, false, null, false, null, false, null, false,
                null, false, null, false, null, false, null, false, null, false,
                null, false, null, false, null, false, 2, true));

        // Start one explicit server and one auto-managed warm server for a different model.
        var explicit = LocalModelManagerService.startServer(
                home, tempDir, "explicit-model", "127.0.0.1", null, false, 60);
        assertTrue(explicit.path("ok").asBoolean());
        ChatConfig autoCfg = new ChatConfig("kompile-local", null, "auto-model", null);
        LocalModelManagerService.ensureWarmServer(home, autoCfg, 60);

        assertEquals(2, LocalModelManagerService.loadAndPruneServers(home).size());

        int stopped = LocalModelManagerService.stopAutoServers(home);
        assertEquals(1, stopped, "only the auto-managed server should be stopped");
        List<LocalModelManagerService.RunningServer> remaining = LocalModelManagerService.loadAndPruneServers(home);
        assertEquals(1, remaining.size());
        assertEquals("explicit-model", remaining.get(0).modelId());
        assertEquals(LocalModelManagerService.MODE_LOCAL_SERVING, remaining.get(0).mode());
    }

    @Test
    void runtimeArtifactUpdateRecyclesWarmAutoServer(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("kompile-home");
        Files.createDirectories(home.resolve("lib"));
        Path runtimeInfo = home.resolve(".local-runtime-info.json");
        Files.writeString(runtimeInfo, "{\"sha256\":\"v1\",\"installedAt\":\"2026-12-14T00:00:00Z\"}");

        AtomicInteger launches = new AtomicInteger();
        LocalModelManagerService.setDetachedStarterForTests((config, timeoutSeconds, opts) -> {
            launches.incrementAndGet();
            HttpServer server;
            try {
                server = startFakeServingServer(config.getModel(), new AtomicBoolean(true), false);
            } catch (IOException e) {
                throw new KompileLocalServingBootstrap.BootstrapException(e.getMessage(), e);
            }
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            return new KompileLocalServingBootstrap.StartupResult(
                    config.getModel(), tempDir.resolve("m.sdz"), null, baseUrl,
                    new KompileLocalServingBootstrap.LauncherArtifact(tempDir.resolve("serving.jar"), false),
                    null, null, null);
        });

        ChatConfig cfg = new ChatConfig("kompile-local", null, "LFM2.5-1.2B-Instruct", null);
        URI first = LocalModelManagerService.ensureWarmServer(home, cfg, 60);
        assertEquals(1, launches.get());
        assertEquals(first, LocalModelManagerService.ensureWarmServer(home, cfg, 60));
        assertEquals(1, launches.get());

        // Simulate `kompile install local-runtime` updating the runtime metadata on disk.
        Files.writeString(runtimeInfo, "{\"sha256\":\"v2-fixed-efbc5850d4\",\"installedAt\":\"2026-12-14T08:00:00Z\"}");
        URI second = LocalModelManagerService.ensureWarmServer(home, cfg, 60);
        assertEquals(2, launches.get(), "reinstalled local-runtime must recycle stale warm server");
        assertNotEquals(first, second);
    }

    @Test
    void startServerForwardsStartupProgressListenerAndFormatsNdjsonEvents(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("home-progress");
        Path install = tempDir.resolve("install-progress");
        Files.createDirectories(home);
        Files.createDirectories(install);
        HttpServer srv = startFakeServingServer("org/qwen-35b-gguf", new AtomicBoolean(true), false);
        URI baseUrl = URI.create("http://127.0.0.1:" + srv.getAddress().getPort());

        LocalModelManagerService.setDetachedStarterForTests((config, timeout, opts) -> {
            @SuppressWarnings("unchecked")
            var listener = (java.util.function.Consumer<KompileLocalServingBootstrap.StartupProgress>)
                    opts.get(KompileLocalServingBootstrap.PROGRESS_LISTENER_OPTION);
            assertNotNull(listener, "startServer must forward PROGRESS_LISTENER_OPTION");
            listener.accept(new KompileLocalServingBootstrap.StartupProgress(
                    "converting", "Converting org/qwen-35b-gguf to SameDiff (.sdz): saving archive to disk...",
                    "org/qwen-35b-gguf", "Writing staged SameDiff (.sdz) archive (14.2 GB written)",
                    12_500L, 14_200_000_000L, -1L, 0, 0));
            listener.accept(new KompileLocalServingBootstrap.StartupProgress(
                    "loading_model", "Loading org/qwen-35b-gguf from disk...",
                    "org/qwen-35b-gguf", "Loading model weights from disk: qwen.sdz (33.10 GB)", 28_000L));
            return new KompileLocalServingBootstrap.StartupResult(
                    config.getModel(), tempDir.resolve("qwen.sdz"), null, baseUrl,
                    new KompileLocalServingBootstrap.LauncherArtifact(tempDir.resolve("serving.jar"), false),
                    null, null, null);
        });

        List<KompileLocalServingBootstrap.StartupProgress> received = new ArrayList<>();
        ObjectNode out = LocalModelManagerService.startServer(
                home, install, "org/qwen-35b-gguf", "127.0.0.1", null, false, 60,
                null, null, null, received::add);
        assertTrue(out.path("ok").asBoolean());
        assertTrue(received.stream().anyMatch(p -> "resolving".equals(p.phase())));
        assertTrue(received.stream().anyMatch(p -> "converting".equals(p.phase())
                && p.bytesDownloaded() == 14_200_000_000L));
        assertTrue(received.stream().anyMatch(p -> "loading_model".equals(p.phase())
                && p.detail() != null && p.detail().contains("33.10 GB")));

        var mapper = ai.kompile.cli.common.util.JsonUtils.standardMapper();
        ObjectNode jsonEvent = LocalModelsCommand.startupProgressToJson(mapper, "fallback", received.get(1));
        assertEquals("progress", jsonEvent.path("type").asText());
        assertEquals("converting", jsonEvent.path("phase").asText());
        assertEquals(14_200_000_000L, jsonEvent.path("bytesProcessed").asLong());
        assertEquals(12_500L, jsonEvent.path("elapsedMs").asLong());
    }

    private HttpServer startFakeServingServer(String modelId, AtomicBoolean loaded, boolean healthOnly)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        if (healthOnly) {
            server.createContext("/health", exchange -> {
                byte[] body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
        } else {
            server.createContext("/api/llm/status", exchange -> {
                byte[] body = ("{\"loaded\":" + loaded.get() + ",\"modelId\":\"" + modelId + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
        }
        server.start();
        startedServers.add(server);
        return server;
    }

    private HttpServer startFakeChatServer(String modelId, AtomicInteger callCount, AtomicInteger titleRequests)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/health", exchange -> {
            byte[] body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/llm/status", exchange -> {
            byte[] body = ("{\"loaded\":true,\"modelId\":\"" + modelId + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/llm/chat", exchange -> {
            callCount.incrementAndGet();
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (requestBody.contains("Generate a concise, specific chat title")) {
                titleRequests.incrementAndGet();
            }
            byte[] body = ("{\"rawText\":\"reply-from-" + modelId + "\",\"content\":\"reply-from-" + modelId
                    + "\",\"toolCalls\":[],\"parseErrors\":[],\"finishReason\":\"completed\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        startedServers.add(server);
        return server;
    }

    @Test
    void listModelsIndexesKompilePipelinesAsRemovableAndSkipsIncompleteShards(@TempDir Path tempDir)
            throws Exception {
        Path home = Files.createDirectories(tempDir.resolve("home"));
        Path install = Files.createDirectories(tempDir.resolve("install"));
        Path pipelines = Files.createDirectories(home.resolve("models").resolve("pipelines"));

        // Incomplete sharded safetensors dir (only shard 2 of 2 present)
        Path incomplete = Files.createDirectories(pipelines.resolve("unsloth_Qwen3.8-Flash-Next"));
        Files.writeString(incomplete.resolve("model.safetensors.index.json"), """
                {"weight_map":{"a":"model-00001-of-00002.safetensors","b":"model-00002-of-00002.safetensors"}}
                """);
        Files.writeString(incomplete.resolve("model-00002-of-00002.safetensors"), "partial");

        // Incomplete split GGUF dir (missing shard 2 of 2) + mmproj/mtp sidecars
        Path incompleteGguf = Files.createDirectories(pipelines.resolve("unsloth_Partial-GGUF"));
        Files.writeString(incompleteGguf.resolve("model-00001-of-00002.gguf"), "p1");
        Files.writeString(incompleteGguf.resolve("mmproj-BF16.gguf"), "mm");
        Files.writeString(incompleteGguf.resolve("mtp-sidecar-Q8_0.gguf"), "mtp");

        // Complete split GGUF dir under ~/.kompile/models/pipelines
        Path completeGguf = Files.createDirectories(pipelines.resolve("unsloth_Qwen3.8-Flash-Next-GGUF"));
        Files.writeString(completeGguf.resolve("Qwen3.8-UD-Q4_K_XL-00001-of-00002.gguf"), "p1");
        Files.writeString(completeGguf.resolve("Qwen3.8-UD-Q4_K_XL-00002-of-00002.gguf"), "p2");
        Files.writeString(completeGguf.resolve("tokenizer.json"), "{}");

        ObjectNode listed = LocalModelManagerService.list(home, install);
        List<String> ids = new ArrayList<>();
        JsonNode completeNode = null;
        for (JsonNode m : listed.path("models")) {
            String id = m.path("id").asText();
            ids.add(id);
            if ("unsloth/Qwen3.8-Flash-Next-GGUF".equals(id)) {
                completeNode = m;
            }
        }
        assertNotNull(completeNode, "Complete model under ~/.kompile/models/pipelines must be listed: " + ids);
        assertEquals("huggingface-cache", completeNode.path("source").asText());
        assertTrue(completeNode.path("removable").asBoolean());
        assertFalse(ids.contains("unsloth/Qwen3.8-Flash-Next"), "Incomplete safetensors dir must not be listed");
        assertFalse(ids.contains("unsloth_Qwen3.8-Flash-Next"), "Pipelines dir must not leak as local-dir");
        assertFalse(ids.contains("unsloth/Partial-GGUF"), "Incomplete split GGUF dir must not be listed");

        // Removing either complete or stale incomplete model from ~/.kompile/models/pipelines works.
        ObjectNode removed = LocalModelManagerService.removeCachedModel(home, "unsloth/Qwen3.8-Flash-Next-GGUF");
        assertTrue(removed.path("ok").asBoolean());
        assertFalse(Files.exists(completeGguf));
        ObjectNode removedStale = LocalModelManagerService.removeCachedModel(home, "unsloth/Qwen3.8-Flash-Next");
        assertTrue(removedStale.path("ok").asBoolean());
        assertFalse(Files.exists(incomplete));
    }

    @Test
    void directFallbackDownloadsSubdirSplitGgufExcludesMtpAndFetchesCompanionTokenizer(@TempDir Path tempDir)
            throws Exception {
        HttpServer hub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF/tree/main")) {
                byte[] body = """
                        [
                          {"type":"directory","path":"BF16","size":0},
                          {"type":"directory","path":"UD-Q4_K_XL","size":0},
                          {"type":"file","path":"mmproj-BF16.gguf","size":6},
                          {"type":"file","path":"mtp-Qwen3.8-Flash-Next-Q8_0.gguf","size":9}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF/tree/main/UD-Q4_K_XL")) {
                byte[] body = """
                        [
                          {"type":"file","path":"UD-Q4_K_XL/Qwen3.8-UD-Q4_K_XL-00001-of-00002.gguf","size":5},
                          {"type":"file","path":"UD-Q4_K_XL/Qwen3.8-UD-Q4_K_XL-00002-of-00002.gguf","size":5}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.endsWith("-00001-of-00002.gguf") || path.endsWith("-00002-of-00002.gguf")) {
                byte[] body = "shard".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.endsWith("/mmproj-BF16.gguf")) {
                byte[] body = "mmproj".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/unsloth/Qwen3.8-Flash-Next/resolve/main/tokenizer.json")) {
                byte[] body = "{\"version\":\"1.0\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();
        startedServers.add(hub);

        String prev = System.getProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
        System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP,
                "http://127.0.0.1:" + hub.getAddress().getPort());
        try {
            Path dir = HuggingFaceModelSearch.downloadDirectFallback(
                    "unsloth/Qwen3.8-Flash-Next-GGUF", "main", null, tempDir.resolve("pipelines"));
            assertTrue(Files.isRegularFile(dir.resolve("Qwen3.8-UD-Q4_K_XL-00001-of-00002.gguf")));
            assertTrue(Files.isRegularFile(dir.resolve("Qwen3.8-UD-Q4_K_XL-00002-of-00002.gguf")));
            assertTrue(Files.isRegularFile(dir.resolve("mmproj-BF16.gguf")));
            assertTrue(Files.isRegularFile(dir.resolve("tokenizer.json")));
            assertFalse(Files.exists(dir.resolve("mtp-Qwen3.8-Flash-Next-Q8_0.gguf")));
        } finally {
            if (prev == null) {
                System.clearProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
            } else {
                System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP, prev);
            }
        }
    }

    @Test
    void inspectHuggingFaceRepoDiscoversSubdirSplitGgufQuantsWithExactSizes(@TempDir Path tempDir) throws Exception {
        AtomicBoolean sawBlobsQuery = new AtomicBoolean(false);
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getQuery();
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF")) {
                if (query != null && query.contains("blobs=true")) {
                    sawBlobsQuery.set(true);
                }
                byte[] body = """
                        {
                          "id": "unsloth/Qwen3.8-Flash-Next-GGUF",
                          "sha": "abc123",
                          "downloads": 4200,
                          "likes": 99,
                          "pipeline_tag": "text-generation",
                          "gated": false,
                          "siblings": [
                            {"rfilename": "mtp-Qwen3.8-Flash-Next-Q8_0.gguf", "size": 500},
                            {"rfilename": "mmproj-BF16.gguf", "size": 1000},
                            {"rfilename": "UD-Q4_K_XL/Qwen3.8-UD-Q4_K_XL-00001-of-00003.gguf", "size": 40000},
                            {"rfilename": "UD-Q4_K_XL/Qwen3.8-UD-Q4_K_XL-00002-of-00003.gguf", "size": 40000},
                            {"rfilename": "UD-Q4_K_XL/Qwen3.8-UD-Q4_K_XL-00003-of-00003.gguf", "size": 31300},
                            {"rfilename": "UD-Q2_K_XL/Qwen3.8-UD-Q2_K_XL-00001-of-00002.gguf", "size": 40000},
                            {"rfilename": "UD-Q2_K_XL/Qwen3.8-UD-Q2_K_XL-00002-of-00002.gguf", "size": 39600},
                            {"rfilename": "UD-IQ1_S/Qwen3.8-UD-IQ1_S-00001-of-00002.gguf", "lfs": {"size": 33000}},
                            {"rfilename": "UD-IQ1_S/Qwen3.8-UD-IQ1_S-00002-of-00002.gguf", "lfs": {"size": 33400}}
                          ]
                        }
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();
        startedServers.add(hub);

        String prev = System.getProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
        System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP,
                "http://127.0.0.1:" + hub.getAddress().getPort());
        try {
            var inspected = LocalModelManagerService.inspectHuggingFaceRepo(
                    tempDir.resolve("home"), tempDir.resolve("install"),
                    "unsloth/Qwen3.8-Flash-Next-GGUF", null);
            assertTrue(sawBlobsQuery.get(), "inspect should request ?blobs=true for exact LFS sizes");
            assertTrue(inspected.path("ok").asBoolean());
            assertEquals("unsloth/Qwen3.8-Flash-Next-GGUF", inspected.path("repository").asText());
            var candidates = inspected.path("candidates");
            assertEquals(3, candidates.size(), "expected 3 GGUF quants (excluding mtp/mmproj sidecars)");

            // Ordered by size ascending: UD-IQ1_S < UD-Q2_K_XL < UD-Q4_K_XL
            assertEquals("UD-IQ1_S", candidates.get(0).path("quantization").asText());
            assertEquals(67400L, candidates.get(0).path("size").asLong());
            assertEquals(2, candidates.get(0).path("shardCount").asInt());
            assertFalse(candidates.get(0).path("recommended").asBoolean());

            assertEquals("UD-Q2_K_XL", candidates.get(1).path("quantization").asText());
            assertEquals(80600L, candidates.get(1).path("size").asLong());
            assertEquals(2, candidates.get(1).path("shardCount").asInt());
            assertFalse(candidates.get(1).path("recommended").asBoolean());

            assertEquals("UD-Q4_K_XL", candidates.get(2).path("quantization").asText());
            assertEquals(112300L, candidates.get(2).path("size").asLong());
            assertEquals(3, candidates.get(2).path("shardCount").asInt());
            assertTrue(candidates.get(2).path("recommended").asBoolean());
        } finally {
            if (prev == null) {
                System.clearProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
            } else {
                System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP, prev);
            }
        }
    }

    @Test
    void downloadDirectFallbackHonorsExplicitPreferredQuantAndFailsClosedWhenMissing(@TempDir Path tempDir) throws Exception {
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF/tree/main")) {
                byte[] body = """
                        [
                          {"type":"directory","path":"UD-Q4_K_XL"},
                          {"type":"directory","path":"UD-Q2_K_XL"}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF/tree/main/UD-Q2_K_XL")) {
                byte[] body = """
                        [
                          {"type":"file","path":"UD-Q2_K_XL/Qwen3.8-UD-Q2_K_XL-00001-of-00002.gguf","size":5},
                          {"type":"file","path":"UD-Q2_K_XL/Qwen3.8-UD-Q2_K_XL-00002-of-00002.gguf","size":5}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF/tree/main/UD-Q4_K_XL")) {
                byte[] body = """
                        [
                          {"type":"file","path":"UD-Q4_K_XL/Qwen3.8-UD-Q4_K_XL-00001-of-00002.gguf","size":5}
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.endsWith(".gguf")) {
                byte[] body = "shard".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();
        startedServers.add(hub);

        String prev = System.getProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
        System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP,
                "http://127.0.0.1:" + hub.getAddress().getPort());
        try {
            Path dir = HuggingFaceModelSearch.downloadDirectFallback(
                    "unsloth/Qwen3.8-Flash-Next-GGUF", "main", null,
                    tempDir.resolve("pipelines"), null, "UD-Q2_K_XL");
            assertTrue(Files.isRegularFile(dir.resolve("Qwen3.8-UD-Q2_K_XL-00001-of-00002.gguf")));
            assertTrue(Files.isRegularFile(dir.resolve("Qwen3.8-UD-Q2_K_XL-00002-of-00002.gguf")));
            assertFalse(Files.exists(dir.resolve("Qwen3.8-UD-Q4_K_XL-00001-of-00002.gguf")));

            IOException missing = assertThrows(IOException.class, () ->
                    HuggingFaceModelSearch.downloadDirectFallback(
                            "unsloth/Qwen3.8-Flash-Next-GGUF", "main", null,
                            tempDir.resolve("pipelines-missing"), null, "Q6_K_DOES_NOT_EXIST"));
            assertTrue(missing.getMessage().contains("Q6_K_DOES_NOT_EXIST"));
        } finally {
            if (prev == null) {
                System.clearProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
            } else {
                System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP, prev);
            }
        }
    }

    @Test
    void inspectHuggingFaceRepoParsesSafetensorsShardsWithNumbersSizesAndCompanionGgufRepo(@TempDir Path tempDir) throws Exception {
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next")) {
                byte[] body = """
                        {
                          "id": "unsloth/Qwen3.8-Flash-Next",
                          "sha": "85e350e2",
                          "siblings": [
                            {"rfilename": "config.json", "size": 1200},
                            {"rfilename": "model-00003-of-00003.safetensors", "size": 2500000000},
                            {"rfilename": "model-00001-of-00003.safetensors", "size": 2700000000},
                            {"rfilename": "model-00002-of-00003.safetensors", "size": 2600000000}
                          ]
                        }
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (path.equals("/api/models/unsloth/Qwen3.8-Flash-Next-GGUF")) {
                byte[] body = "{\"id\":\"unsloth/Qwen3.8-Flash-Next-GGUF\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();
        startedServers.add(hub);

        String prev = System.getProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
        System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP,
                "http://127.0.0.1:" + hub.getAddress().getPort());
        try {
            var inspected = LocalModelManagerService.inspectHuggingFaceRepo(
                    tempDir.resolve("home"), tempDir.resolve("install"),
                    "unsloth/Qwen3.8-Flash-Next", null);
            assertTrue(inspected.path("ok").asBoolean());
            assertEquals("unsloth/Qwen3.8-Flash-Next-GGUF", inspected.path("companionGgufRepo").asText());

            var candidates = inspected.path("candidates");
            assertEquals(1, candidates.size());
            var st = candidates.get(0);
            assertEquals("safetensors", st.path("format").asText());
            assertEquals(3, st.path("shardCount").asInt());
            assertEquals(3, st.path("declaredShardTotal").asInt());
            assertEquals(7_800_000_000L, st.path("weightsSize").asLong());
            assertEquals(7_800_001_200L, st.path("size").asLong());
            assertEquals(
                    "model-00001-of-00003.safetensors … model-00003-of-00003.safetensors",
                    st.path("displayPath").asText());

            var shards = st.path("shards");
            assertEquals(3, shards.size());
            assertEquals(1, shards.get(0).path("index").asInt());
            assertEquals(3, shards.get(0).path("total").asInt());
            assertEquals("model-00001-of-00003.safetensors", shards.get(0).path("path").asText());
            assertEquals(2_700_000_000L, shards.get(0).path("size").asLong());

            assertEquals(2, shards.get(1).path("index").asInt());
            assertEquals("model-00002-of-00003.safetensors", shards.get(1).path("path").asText());
            assertEquals(2_600_000_000L, shards.get(1).path("size").asLong());

            assertEquals(3, shards.get(2).path("index").asInt());
            assertEquals("model-00003-of-00003.safetensors", shards.get(2).path("path").asText());
            assertEquals(2_500_000_000L, shards.get(2).path("size").asLong());
        } finally {
            if (prev == null) {
                System.clearProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
            } else {
                System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP, prev);
            }
        }
    }

    @Test
    void downloadDirectFallbackSupportsParallelRangeDownloadAndPerChunkRetry(@TempDir Path tempDir) throws Exception {
        final int payloadSize = 64 * 1024;
        byte[] expected = new byte[payloadSize];
        for (int i = 0; i < payloadSize; i++) {
            expected[i] = (byte) ((i * 29 + 5) & 0xFF);
        }
        List<String> rangeHeaders = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean failedChunkOnce = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.ExecutorService serverPool = java.util.concurrent.Executors.newFixedThreadPool(8);

        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.setExecutor(serverPool);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/api/models/org/fast-gguf/tree/main".equals(path)) {
                byte[] body = ("[{\"type\":\"file\",\"path\":\"fast-q4_k_m.gguf\",\"size\":" + payloadSize + "}]")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
                return;
            }
            if ("/org/fast-gguf/resolve/main/fast-q4_k_m.gguf".equals(path)) {
                String range = exchange.getRequestHeaders().getFirst("Range");
                rangeHeaders.add(String.valueOf(range));
                if (range != null && range.startsWith("bytes=")) {
                    String[] parts = range.substring("bytes=".length()).split("-");
                    int start = Integer.parseInt(parts[0]);
                    int end = Math.min(payloadSize - 1, Integer.parseInt(parts[1]));
                    if (start == 16384 && failedChunkOnce.compareAndSet(false, true)) {
                        exchange.sendResponseHeaders(503, -1);
                        exchange.close();
                        return;
                    }
                    int len = end - start + 1;
                    exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                    exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + payloadSize);
                    exchange.sendResponseHeaders(206, len);
                    try (var out = exchange.getResponseBody()) {
                        out.write(expected, start, len);
                    }
                    return;
                }
                exchange.sendResponseHeaders(200, payloadSize);
                try (var out = exchange.getResponseBody()) {
                    out.write(expected);
                }
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();
        startedServers.add(hub);

        String prevBase = System.getProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
        String prevConc = System.getProperty("kompile.hf.download.concurrency");
        String prevChunk = System.getProperty("kompile.hf.download.chunkBytes");
        String prevMin = System.getProperty("kompile.hf.download.parallelMinBytes");
        System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP,
                "http://127.0.0.1:" + hub.getAddress().getPort());
        System.setProperty("kompile.hf.download.concurrency", "4");
        System.setProperty("kompile.hf.download.chunkBytes", "8192");
        System.setProperty("kompile.hf.download.parallelMinBytes", "16384");
        try {
            List<LocalModelDownloadProgress> events = new CopyOnWriteArrayList<>();
            Path dir = HuggingFaceModelSearch.downloadDirectFallback(
                    "org/fast-gguf", "main", null, tempDir.resolve("pipelines"), events::add, null);
            org.junit.jupiter.api.Assertions.assertArrayEquals(expected, Files.readAllBytes(dir.resolve("fast-q4_k_m.gguf")));
            assertTrue(failedChunkOnce.get(), "Expected transient chunk 503 retry to fire");
            assertTrue(rangeHeaders.size() >= 9,
                    "Expected >= 9 range requests across chunks + retry, got: " + rangeHeaders);
            LocalModelDownloadProgress completed = events.stream()
                    .filter(e -> "completed".equals(e.phase()))
                    .findFirst().orElseThrow();
            assertEquals(payloadSize, completed.bytesDownloaded());
        } finally {
            if (prevBase == null) System.clearProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
            else System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP, prevBase);
            if (prevConc == null) System.clearProperty("kompile.hf.download.concurrency");
            else System.setProperty("kompile.hf.download.concurrency", prevConc);
            if (prevChunk == null) System.clearProperty("kompile.hf.download.chunkBytes");
            else System.setProperty("kompile.hf.download.chunkBytes", prevChunk);
            if (prevMin == null) System.clearProperty("kompile.hf.download.parallelMinBytes");
            else System.setProperty("kompile.hf.download.parallelMinBytes", prevMin);
            serverPool.shutdownNow();
        }
    }

    @Test
    void downloadDirectFallbackKeepsTotalBytesWithZeroByteSupportFileAndProgressUsesFileTotalWhenSingleFile(@TempDir Path tempDir) throws Exception {
        byte[] ggufPayload = new byte[4096];
        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/api/models/org/zero-aux-gguf/tree/main".equals(path)) {
                byte[] body = ("[{\"type\":\"file\",\"path\":\"model-q4_k_m.gguf\",\"size\":0,\"lfs\":{\"size\":" + ggufPayload.length + "}},"
                        + "{\"type\":\"file\",\"path\":\"chat_template.jinja\",\"size\":0}]")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if ("/org/zero-aux-gguf/resolve/main/model-q4_k_m.gguf".equals(path)) {
                exchange.sendResponseHeaders(200, ggufPayload.length);
                try (var out = exchange.getResponseBody()) { out.write(ggufPayload); }
                return;
            }
            if ("/org/zero-aux-gguf/resolve/main/chat_template.jinja".equals(path)) {
                exchange.sendResponseHeaders(200, 0);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        hub.start();
        startedServers.add(hub);

        String prevBase = System.getProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
        System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP,
                "http://127.0.0.1:" + hub.getAddress().getPort());
        try {
            List<LocalModelDownloadProgress> events = new CopyOnWriteArrayList<>();
            HuggingFaceModelSearch.downloadDirectFallback(
                    "org/zero-aux-gguf", "main", null, tempDir.resolve("pipelines"), events::add, null);
            LocalModelDownloadProgress ggufEv = events.stream()
                    .filter(e -> "model-q4_k_m.gguf".equals(e.fileName()))
                    .findFirst().orElseThrow();
            assertEquals(ggufPayload.length, ggufEv.totalBytes());
            assertEquals(ggufPayload.length, ggufEv.fileTotalBytes());

            // Also verify LocalModelDownloadProgress computes determinate percent for single-file events (totalFiles == 0)
            LocalModelDownloadProgress singleFile = new LocalModelDownloadProgress(
                    "downloading", "tokenizer.json", 5_000_000L, 20_000_000L,
                    5_000_000L, -1L, 0, 0, "Downloading: tokenizer.json");
            var json = singleFile.toJsonEvent(JsonUtils.standardMapper(), "org/zero-aux-gguf", 0L);
            assertEquals(20_000_000L, json.path("fileTotalBytes").asLong());
            assertEquals(25.0, json.path("percent").asDouble(), 0.1);
        } finally {
            if (prevBase == null) System.clearProperty(HuggingFaceModelSearch.HF_API_BASE_PROP);
            else System.setProperty(HuggingFaceModelSearch.HF_API_BASE_PROP, prevBase);
        }
    }

    @Test
    void startServerIsReusedByEnsureWarmServerWithCustomConfigAndEvictsOnSwitchAndStopAll(@TempDir Path tempDir)
            throws Exception {
        Path home = tempDir.resolve("kompile-home-unified");
        List<Map<String, Object>> launchOptions = new CopyOnWriteArrayList<>();
        AtomicInteger launches = new AtomicInteger();

        // Configure custom multi-stream + paged KV + idle unload (15m) + single resident slot.
        LocalModelRuntimeConfig.applyPatch(home, null, new LocalModelRuntimeConfig.RuntimePatch(
                null, false, null, false, null, false,
                4, true, null, false, null, false, null, false,
                Boolean.TRUE, true, null, false, null, false,
                null, false, null, false, null, false, null, false, null, false,
                null, false, null, false,
                15, true, 1, true));

        LocalModelManagerService.setDetachedStarterForTests((config, timeoutSeconds, opts) -> {
            launches.incrementAndGet();
            launchOptions.add(Map.copyOf(opts));
            HttpServer server;
            try {
                server = startFakeServingServer(config.getModel(), new AtomicBoolean(true), false);
            } catch (IOException e) {
                throw new KompileLocalServingBootstrap.BootstrapException(e.getMessage(), e);
            }
            URI baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            return new KompileLocalServingBootstrap.StartupResult(
                    config.getModel(), tempDir.resolve(config.getModel().replace('/', '_') + ".sdz"), null, baseUrl,
                    new KompileLocalServingBootstrap.LauncherArtifact(tempDir.resolve("serving.jar"), false),
                    null, null, null);
        });

        // 1. Start model A explicitly (as from Models page).
        var started = LocalModelManagerService.startServer(
                home, tempDir, "org/model-a", "127.0.0.1", null, false, 60);
        assertTrue(started.path("ok").asBoolean());
        assertEquals(1, launches.get());
        assertEquals(4, launchOptions.get(0).get("maxStreams"));
        assertEquals(15L * 60_000L, ((Number) launchOptions.get(0).get("idleShutdownMs")).longValue());
        String startedEndpoint = started.path("server").path("baseUrl").asText();
        assertFalse(startedEndpoint.isBlank(), "startServer must return server.baseUrl");

        // 2. Inline chat requesting the same model MUST reuse the running server (no duplicate load!).
        ChatConfig chatA = new ChatConfig("kompile-local", null, "org/model-a", null);
        URI reused = LocalModelManagerService.ensureWarmServer(home, chatA, 60);
        assertEquals(startedEndpoint, reused.toString());
        assertEquals(1, launches.get(), "inline chat must reuse manually started server even with custom config");

        // 3. Switching to model B with maxResidentServers=1 evicts model A before launching model B.
        ChatConfig chatB = new ChatConfig("kompile-local", null, "org/model-b", null);
        URI switched = LocalModelManagerService.ensureWarmServer(home, chatB, 60);
        assertNotEquals(reused, switched);
        assertEquals(2, launches.get());
        List<LocalModelManagerService.RunningServer> afterSwitch = LocalModelManagerService.loadAndPruneServers(home);
        assertEquals(1, afterSwitch.size(), "single resident slot must evict prior server to prevent OOM");
        assertEquals("org/model-b", afterSwitch.get(0).modelId());

        // 4. stopAllServers unloads all running servers cleanly.
        var stoppedAll = LocalModelManagerService.stopAllServers(home);
        assertTrue(stoppedAll.path("ok").asBoolean());
        assertEquals(1, stoppedAll.path("stoppedCount").asInt());
        assertTrue(LocalModelManagerService.loadAndPruneServers(home).isEmpty());
    }

    @Test
    void stopServerGracefullyCancelsAndUnloadsEndpointIncludingStagingModeWithoutPid(@TempDir Path tempDir)
            throws Exception {
        Path home = tempDir.resolve("kompile-home-graceful-unload");
        AtomicInteger cancelCalls = new AtomicInteger();
        AtomicInteger unloadCalls = new AtomicInteger();
        HttpServer fakeEndpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeEndpoint.createContext("/health", exchange -> {
            byte[] body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        fakeEndpoint.createContext("/api/llm/cancel", exchange -> {
            cancelCalls.incrementAndGet();
            byte[] body = "{\"cancelled\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        fakeEndpoint.createContext("/api/llm/unload", exchange -> {
            unloadCalls.incrementAndGet();
            byte[] body = "{\"unloaded\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        fakeEndpoint.start();
        startedServers.add(fakeEndpoint);

        int port = fakeEndpoint.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        // Record a staging-mode entry (pid = -1) in servers.json to verify stopServer still calls HTTP unload.
        LocalModelManagerService.saveServers(home, List.of(
                new LocalModelManagerService.RunningServer(
                        "org/staged-model", -1L, "127.0.0.1", port, baseUrl,
                        "staging", "2026-12-22T00:00:00Z", "", "", null, null)));

        var stopped = LocalModelManagerService.stopServer(home, "org/staged-model");
        assertTrue(stopped.path("ok").asBoolean());
        assertTrue(stopped.path("stopped").asBoolean());
        assertEquals(1, cancelCalls.get(), "stopServer must cancel active streams before unloading");
        assertEquals(1, unloadCalls.get(), "stopServer must POST /api/llm/unload even for staging servers with pid=-1");
        assertTrue(LocalModelManagerService.loadAndPruneServers(home).isEmpty());
    }

    @Test
    void listReportsValidatedAndStaleOnDiskSdzCaches(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("kompile-home-sdz-cache");
        Path validDir = home.resolve("models/pipelines/unsloth_Qwen3.8-27B-NVFP4");
        Files.createDirectories(validDir);
        Files.writeString(validDir.resolve("model.safetensors"), "weights-payload");
        Path validSdz = validDir.resolve("model-auto-123.sdz");
        Files.writeString(validSdz, "sdz-archive-bytes");
        Files.writeString(validDir.resolve("model-auto-123.sdz.stage.json"),
                "{\"stageFormatVersion\": \"7\", \"stagedFile\": \"model-auto-123.sdz\"}");

        Path staleDir = home.resolve("models/pipelines/org_Old-Model");
        Files.createDirectories(staleDir);
        Files.writeString(staleDir.resolve("model.gguf"), "gguf-payload");
        Files.writeString(staleDir.resolve("model-auto-old.sdz"), "old-sdz");
        Files.writeString(staleDir.resolve("model-auto-old.sdz.stage.json"),
                "{\"stageFormatVersion\": \"4\", \"stagedFile\": \"model-auto-old.sdz\"}");

        var listed = LocalModelManagerService.list(home, tempDir);
        assertTrue(listed.path("ok").asBoolean());
        var validNode = java.util.stream.StreamSupport.stream(listed.path("models").spliterator(), false)
                .filter(n -> "unsloth/Qwen3.8-27B-NVFP4".equals(n.path("id").asText()))
                .findFirst().orElseThrow();
        assertTrue(validNode.path("sdzCached").asBoolean(), "valid v6 .sdz must report sdzCached=true");
        assertTrue(validNode.path("staged").asBoolean(), "valid v6 .sdz must report staged=true");
        assertEquals("model-auto-123.sdz", validNode.path("sdzFile").asText());
        assertTrue(validNode.path("sdzBytes").asLong() > 0L);

        var staleNode = java.util.stream.StreamSupport.stream(listed.path("models").spliterator(), false)
                .filter(n -> "org/Old-Model".equals(n.path("id").asText()))
                .findFirst().orElseThrow();
        assertFalse(staleNode.path("sdzCached").asBoolean());
        assertTrue(staleNode.path("sdzStale").asBoolean(), "v4 .sdz must report sdzStale=true");
    }
}
