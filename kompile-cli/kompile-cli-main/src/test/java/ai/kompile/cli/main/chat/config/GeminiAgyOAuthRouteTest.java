/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.agent.acp.AcpContent;
import ai.kompile.cli.common.agent.acp.FakeAcpServer;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.NativeCliAuth;
import ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Gemini vendor's OAuth route: a built-in browser OAuth flow (Google Code
 * Assist, the gemini-cli client) stores the credential like Claude Code's
 * setup tokens, while turns ride one-shot {@code agy -p} stream-json processes
 * instead of the OpenAI-compatible API.
 */
@TemporaryUserHome
class GeminiAgyOAuthRouteTest {

    @Test
    void geminiOAuthRouteResolvesToTheAgyCliWireProtocol() {
        var config = new ChatConfig("gemini", null, "gemini-3-pro", null);
        config.setAuthenticationMethod("oauth");
        assertTrue(config.isAgyCliNative(), "gemini + oauth is the agy CLI route");
        assertFalse(config.isOpenAiCompatible(),
                "the agy route never speaks the OpenAI-compatible API");
        assertTrue(config.resolveRequestAuth() == null,
                "agy sends its own requests; its credential rides its launch (resolveAgyLogin)");
        var nativeAlias = new ChatConfig("gemini", null, "gemini-3-pro", null);
        nativeAlias.setAuthenticationMethod("oauth");
        assertTrue(nativeAlias.isAgyCliNative("gemini", "native"),
                "the vendor-level check accepts the native method alias too");
        assertFalse(new ChatConfig("gemini", "key", "gemini-3-pro", null).isAgyCliNative(),
                "the API-key route stays a direct HTTP provider");
        assertTrue(new ChatConfig("gemini", "key", "gemini-3-pro", null).isOpenAiCompatible());
    }

    @Test
    void theOauthRouteHandsAgyTheStoredGeminiCredentialAndNativeKeepsAgysOwnLogin() throws Exception {
        var config = new ChatConfig("gemini", null, "gemini-3-pro", null);
        config.setAuthenticationMethod("oauth");
        assertNull(config.resolveAgyLogin(), "nothing stored: agy runs on its own login");
        assertEquals(ChatConfig.AGY_OWN_LOGIN, config.describeLogin());

        CredentialStore.create().putApiKey("gemini", "studio", "AIza-route-test", true);
        try {
            storedCredentialRidesTheOauthRouteOnly(config);
        } finally {
            // The class shares one temporary home: leave no Gemini key for the other tests.
            CredentialStore.create().deleteCredential("gemini", "studio");
        }
    }

    private static void storedCredentialRidesTheOauthRouteOnly(ChatConfig config) {
        ChatConfig.AgyLogin login = config.resolveAgyLogin();
        assertEquals("studio", login.credentialName());
        assertEquals("AIza-route-test", login.geminiApiKey());
        assertFalse(login.toString().contains("AIza"), "the login never prints its secret");
        assertEquals("studio", config.effectiveCredentialName());
        assertEquals("stored Gemini API key 'studio'", config.describeLogin());
        assertTrue(config.usesKompileCredential(), "oauth bills a credential Kompile holds, like Claude Code's");
        assertNull(config.resolveRequestAuth(), "agy sends no HTTP request of Kompile's");

        var own = new ChatConfig("gemini", null, "gemini-3-pro", null);
        own.setAuthenticationMethod("native");
        assertTrue(own.isAgyCliNative());
        assertNull(own.resolveAgyLogin(), "native is agy's own login even with a credential stored");
        assertNull(own.effectiveCredentialName());
        assertEquals(ChatConfig.AGY_OWN_LOGIN, own.describeLogin());
        assertFalse(own.usesKompileCredential());

        var gone = new ChatConfig("gemini", null, "gemini-3-pro", null);
        gone.setAuthenticationMethod("oauth");
        gone.setAuthenticationScope("session");
        gone.setCredentialName("deleted");
        assertThrows(ChatConfig.AuthenticationException.class, gone::resolveAgyLogin,
                "a selected credential that is gone fails closed, never falls back to another login");
    }

    @Test
    void agysEnvironmentCarriesExactlyTheChosenLogin() {
        Map<String, String> env = new HashMap<>(Map.of("GEMINI_API_KEY", "inherited",
                "GOOGLE_API_KEY", "inherited", "AGY_ADC_AUTH", "true", "PATH", "/bin"));
        AgyCliClient.applyLogin(env, null);
        assertEquals(Map.of("PATH", "/bin"), env, "agy's own login: no inherited credential decides it");

        AgyCliClient.applyLogin(env, new ChatConfig.AgyLogin("studio", "AIza-k"));
        assertEquals(Map.of("PATH", "/bin", "GEMINI_API_KEY", "AIza-k"), env,
                "a stored key rides as GEMINI_API_KEY and nothing else");
        assertFalse(AgyCliClient.loginIdentity(new ChatConfig.AgyLogin("studio", "AIza-k")).contains("AIza"));
        assertFalse(AgyCliClient.loginIdentity(new ChatConfig.AgyLogin("studio", "AIza-k"))
                .equals(AgyCliClient.loginIdentity(new ChatConfig.AgyLogin("studio", "AIza-rotated"))),
                "a rotated key restarts the server");
    }

    @Test
    void aStoredGoogleLoginRunsAgyOnItsOwnSignInWithoutExtraSetup() throws Exception {
        // A Google login stored in Kompile is never handed to agy (no ADC file): Google lets
        // only agy's own sign-in run a personal account, so the route uses that seamlessly.
        CredentialStore.create().putOAuth("gemini", "personal", "ya29-test", "1//refresh",
                System.currentTimeMillis() + 3_600_000L, true);
        try {
            var config = new ChatConfig("gemini", null, "gemini-3-pro", null);
            config.setAuthenticationMethod("oauth");
            assertNull(config.resolveAgyLogin(), "the active Google login leaves agy on its own sign-in");
            assertNull(config.effectiveCredentialName());
            assertEquals(ChatConfig.AGY_OWN_LOGIN, config.describeLogin());

            config.setAuthenticationScope("session");
            config.setCredentialName("personal");
            assertNull(config.resolveAgyLogin(), "a pinned Google login does the same, no error");
            assertEquals(ChatConfig.AGY_OWN_LOGIN, config.describeLogin());
        } finally {
            CredentialStore.create().deleteCredential("gemini", "personal");
        }
    }

    @Test
    void bothGeminiAgyLoginsTakeTheCliLoginCredentialPage() {
        assertTrue(SetupWizard.isCliLoginRoute("gemini", SetupWizard.AuthMethod.OAUTH));
        assertTrue(SetupWizard.isCliLoginRoute("gemini", SetupWizard.AuthMethod.NATIVE));
        assertTrue(SetupWizard.isCliLoginRoute("anthropic", SetupWizard.AuthMethod.OAUTH));
        assertFalse(SetupWizard.isCliLoginRoute("gemini", SetupWizard.AuthMethod.API_KEY));
        assertTrue(ChatConfig.GEMINI_AUTH_ROUTES.contains(ChatConfig.AGY_OWN_LOGIN));
    }

    @Test
    void switchSupportLandsNewGeminiConfigsOnTheOauthRoute() {
        assertEquals("oauth", ChatConfig.authenticationMethodAfterProviderSwitch("gemini"),
                "a provider switch to gemini lands on its OAuth route, like Anthropic");
    }

    @Test
    void setupWizardExposesTheOauthRouteForGemini() {
        assertEquals(List.of(SetupWizard.AuthMethod.OAUTH, SetupWizard.AuthMethod.OAUTH_KOMPILE,
                        SetupWizard.AuthMethod.API_KEY),
                SetupWizard.authMethodsForPicker("gemini"));

        assertEquals("gemini",
                SetupWizard.resolveProviderForAuth("gemini", SetupWizard.AuthMethod.OAUTH),
                "the config keeps the vendor on the agy route");
        assertEquals("gemini",
                SetupWizard.resolveProviderForAuth("gemini", SetupWizard.AuthMethod.NATIVE),
                "agy's own login (native) keeps the gemini vendor instead of throwing native-CLI errors");
        assertTrue(SetupWizard.isAgyCliRoute("gemini", SetupWizard.AuthMethod.OAUTH));
        assertTrue(SetupWizard.isAgyCliRoute("gemini", SetupWizard.AuthMethod.NATIVE));
        assertTrue(SetupWizard.isCliLoginRoute("gemini", SetupWizard.AuthMethod.NATIVE));
        assertFalse(SetupWizard.isAgyCliRoute("gemini", SetupWizard.AuthMethod.API_KEY));
        assertFalse(SetupWizard.isAgyCliRoute("gemini", SetupWizard.AuthMethod.OAUTH_KOMPILE),
                "Kompile's loop is Gemini's Code Assist route, not agy");
        assertFalse(SetupWizard.isCliLoginRoute("gemini", SetupWizard.AuthMethod.OAUTH_KOMPILE));
        assertTrue(SetupWizard.isCodeAssistRoute("gemini", SetupWizard.AuthMethod.OAUTH_KOMPILE));

        assertEquals(SetupWizard.authMethodsForPicker("gemini").size(),
                SetupWizard.authMethodsForPicker("gemini").stream().distinct().count());
        assertThrows(IllegalArgumentException.class, () ->
                        SetupWizard.resolveProviderForAuth("deepseek", SetupWizard.AuthMethod.OAUTH),
                "other OAuth-less vendors still refuse OAuth");
        assertNull(SetupWizard.authenticateSession(null, "deepseek", SetupWizard.AuthMethod.NATIVE),
                "unsupported native routes return null cleanly instead of crashing the REPL");
        assertNull(SetupWizard.selectSavedAuthentication(null, "deepseek", SetupWizard.AuthMethod.NATIVE, null, null),
                "unsupported saved-auth routes return null cleanly instead of crashing the REPL");
    }

    @Test
    void agySignInIsRegisteredAsNativeCliAuthentication() {
        assertTrue(NativeCliAuth.isSupported("agy"),
                "the agy registry entry must keep an authCommand so the sign-in menu lists it");
    }

    @Test
    void savedWizardConfigPassesStartupValidationOnTheAgyRoute() {
        // The exact save shape the wizard produces: agy's model listing is a
        // multi-vendor gateway (its Claude/GPT ids are selectable), and the
        // stored OAuth credential backs wizard surfaces only — the cli
        // transport owns the Google Code Assist login, so startup validation
        // must not demand an HTTP credential.
        var config = new ChatConfig("gemini", null, "claude-opus-4-6-thinking", null);
        config.setAuthenticationMethod("oauth");
        config.setCredentialName("default");
        config.setAuthenticationScope("session");
        config.setThinking("claude-opus-4-6-thinking");
        assertTrue(config.isValid(),
                "the agy route needs no HTTP credential: CLI login ownership is enough");

        var apiKeyRoute = new ChatConfig("gemini", null, "gemini-3.8-flash-high", null);
        apiKeyRoute.setAuthenticationMethod("api-key");
        assertFalse(apiKeyRoute.isValid(),
                "the direct HTTP route still requires a credential");
    }

    @Test
    void agyAccountStateSurfacesTheActiveAccount() {
        var state = new NativeCliAuth.AgyAccountState(true, "adam@konduit.ai");
        assertTrue(state.signedIn());
        assertEquals("adam@konduit.ai", state.summary());
        assertEquals("an Antigravity profile",
                new NativeCliAuth.AgyAccountState(true, null).summary());
        assertFalse(new NativeCliAuth.AgyAccountState(false, null).signedIn());
    }

    @Test
    void geminiHasARegisteredBrowserOauthFlowLikeClaudeAndCodex() {
        var registry = new ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry();
        assertTrue(registry.find("gemini").isPresent(),
                "the gemini vendor needs a built-in OAuth flow with a login URL");
        assertEquals("gemini", registry.oauthProviderForVendor("gemini").orElse(null));
        assertTrue(registry.find("gemini").orElseThrow().supportsApiKey(),
                "the gemini vendor also keeps its API-key route");
        assertEquals("gemini",
                SetupWizard.resolveProviderForAuth("gemini", SetupWizard.AuthMethod.OAUTH),
                "the OAuth route resolves through the registered flow");
    }

    @Test
    void discoveryReportsTheAgyEndpointOnMissingModelList() {
        var result = ModelDiscoveryHttp.agyCliResult(List.of());
        assertEquals(ModelDiscovery.Status.UNAVAILABLE, result.status());
        assertTrue(result.message().contains("agy"),
                "the guidance must name the agy CLI and sign-in command");
        assertFalse(result.isUsable());
    }

    @Test
    void anEmptyAgyListingNamesTheLoginAgyRanOnAndWhatAgyPrinted() {
        var failed = new LiveModelDiscovery.NativeListing(List.of(),
                "`agy models` exited 1: " + LiveModelDiscovery.outputTail("Fetching available models...\nerror: 403 PERMISSION_DENIED\n"));
        assertTrue(failed.problem().endsWith("Fetching available models... | error: 403 PERMISSION_DENIED"), failed.problem());

        var key = ModelDiscoveryHttp.agyCliResult(failed, new ChatConfig.AgyLogin("studio", "AIza-test"));
        assertTrue(key.message().contains("stored Gemini API key 'studio'"), key.message());
        assertTrue(key.message().contains("403 PERMISSION_DENIED"), "agy's own words are kept");
        assertTrue(key.message().contains("agy's own login"));
        assertFalse(key.message().contains("kompile auth login agy"),
                "agy ran on the key; its own sign-in is not the missing step");
        assertFalse(key.message().contains("AIza-test"), "never the key itself");

        var own = ModelDiscoveryHttp.agyCliResult(failed, null);
        assertTrue(own.message().contains("agy's own login") && own.message().contains("kompile auth login agy"));

        var listed = ModelDiscoveryHttp.agyCliResult(new LiveModelDiscovery.NativeListing(
                LiveModelDiscovery.parseAgyModelsOutput("Fetching available models...\ngemini-3.8-flash-high\tGemini 3.8 Flash (High)\n"),
                null), null);
        assertTrue(listed.isUsable());
        assertEquals("gemini-3.8-flash-high", listed.models().get(0).id());
    }

    @Test
    void agyRouteSendsImagesAndTextFilesAsPromptBlocks() {
        var blocks = DirectLlmClient.agyAttachments(List.of(
                new AttachmentInput("report.png", "image/png", true, "aGVsbG8=", null),
                new AttachmentInput("shot", null, true, "aGk=", null),
                new AttachmentInput("notes.md", "text/markdown", false, null, "# notes")));

        assertEquals(3, blocks.size());
        assertEquals(new AcpContent.Image("image/png", "aGVsbG8="), blocks.get(0));
        assertEquals(new AcpContent.Image("image/png", "aGk="), blocks.get(1),
                "an image without a mime type goes as PNG");
        var file = (AcpContent.TextResource) blocks.get(2);
        assertEquals(Path.of("notes.md").toAbsolutePath().toUri().toString(), file.uri());
        assertEquals("text/markdown", file.mimeType());
        assertEquals("# notes", file.text());

        assertTrue(DirectLlmClient.agyAttachments(null).isEmpty());
        assertTrue(DirectLlmClient.agyAttachments(List.of()).isEmpty());
    }

    @Test
    void agyRouteRefusesAttachmentsThatAreNeitherImageNorText() {
        var refused = assertThrows(IllegalArgumentException.class, () -> DirectLlmClient.agyAttachments(
                List.of(new AttachmentInput("deck.pdf", "application/pdf"))));
        assertTrue(refused.getMessage().contains("deck.pdf"), refused.getMessage());
    }

    @Test
    void agyPreTurnFailureStaysRetryableAndReplaySafe() throws Exception {
        var config = new ChatConfig("gemini", null, "gemini-3-pro", null);
        config.setAuthenticationMethod("oauth");
        DirectLlmClient client = new DirectLlmClient(config, new ObjectMapper());
        client.setOutputConsumer(ignored -> { });
        try {
            var result = new DirectLlmClient.StreamResult();
            invokeRecordStreamFailure(client, result,
                    new AgyCliClient.TurnNotStartedException(
                            "The 'agy' CLI is not installed or not on PATH"));

            assertTrue(result.failed, "the turn attempt must be marked failed");
            assertTrue(readRetryable(result),
                    "a pre-turn failure must be retryable: no process ran, no prompt arrived");
            assertTrue(result.isReplaySafe(),
                    "a pre-turn failure must be replayable: the provider never saw the prompt");
        } finally {
            client.close();
        }
    }

    @Test
    void directLlmClientForwardsProcessPanelToAgyClientAndSetsParentSessionEnv(
            @org.junit.jupiter.api.io.TempDir Path workDir) throws Exception {
        var config = new ChatConfig("gemini", null, "gemini-3-pro", null);
        config.setAuthenticationMethod("oauth");
        DirectLlmClient client = new DirectLlmClient(config, new ObjectMapper(), workDir);
        try {
            var panel1 = new ai.kompile.cli.main.chat.tools.BackgroundProcessManager("chat-agy-1", workDir);
            client.setClaudeTaskProcesses(panel1);
            var agyClientMethod = DirectLlmClient.class.getDeclaredMethod("agyClient");
            agyClientMethod.setAccessible(true);
            AgyCliClient agy = (AgyCliClient) agyClientMethod.invoke(client);
            assertEquals("chat-agy-1", AgyCliClient.parentSessionId(agy.processPanel()),
                    "agyClient must inherit the chat process panel set before creation");

            var panel2 = new ai.kompile.cli.main.chat.tools.BackgroundProcessManager("chat-agy-2", workDir);
            client.setClaudeTaskProcesses(panel2);
            assertEquals("chat-agy-2", AgyCliClient.parentSessionId(agy.processPanel()),
                    "setClaudeTaskProcesses must update an already-created AgyCliClient");

            Map<String, String> env = new HashMap<>(Map.of(
                    ChatConfig.PARENT_SESSION_ENV, "stale-outer-session"));
            AgyCliClient.populateLaunchEnvironment(env, null,
                    AgyCliClient.parentSessionId(agy.processPanel()), 0, Map.of(), null);
            assertEquals("chat-agy-2", env.get(ChatConfig.PARENT_SESSION_ENV),
                    "agy launch must override any inherited outer parent session with this chat's session id");
            assertEquals("chat-agy-2", env.get(ai.kompile.cli.main.chat.TranscriptLogScope.TRANSCRIPT_ID_ENV),
                    "agy launch must carry a matching transcript id when none was pre-populated");
            assertTrue(env.getOrDefault("TMPDIR", "").contains("chat-agy-2"),
                    "agy launch must scope scratch tmp to the chat session: " + env.get("TMPDIR"));

            Map<String, String> inherited = new HashMap<>(Map.of(
                    ChatConfig.PARENT_SESSION_ENV, "subagent-parent",
                    MemoryResponseMandate.TOOL_GATE_STATE_ENV, "/tmp/parent-gate.json"));
            AgyCliClient.populateLaunchEnvironment(inherited, null, null, 1,
                    Map.of("KOMPILE_SUBAGENT_RUN_ID", "run-1"), Map.of(), Path.of("/tmp/ignored-gate.json"));
            assertEquals("subagent-parent", inherited.get(ChatConfig.PARENT_SESSION_ENV),
                    "a subagent without a chat panel keeps its inherited parent session");
            assertEquals("1", inherited.get("KOMPILE_SUBAGENT_DEPTH"));
            assertEquals("run-1", inherited.get("KOMPILE_SUBAGENT_RUN_ID"));
            assertNull(inherited.get(MemoryResponseMandate.TOOL_GATE_STATE_ENV),
                    "subagents are exempt from the memory mandate and must not inherit a parent gate file");

            Path gateFile = Path.of(System.getProperty("user.home"), "agy-gate-test.json");
            Map<String, String> gated = new HashMap<>();
            AgyCliClient.populateLaunchEnvironment(gated, null, "chat-agy-2", 0, Map.of(), null, gateFile);
            assertEquals(gateFile.toString(), gated.get(MemoryResponseMandate.TOOL_GATE_STATE_ENV),
                    "top-level agy launches must pass KOMPILE_MEMORY_MANDATE_STATE to agy hooks and mcp-stdio");

            agy.setMemoryToolGate(true);
            var gateField = AgyCliClient.class.getDeclaredField("memoryGateFile");
            gateField.setAccessible(true);
            Path liveGate = (Path) gateField.get(agy);
            assertTrue(liveGate != null && MemoryResponseMandate.isToolGateClosed(liveGate),
                    "closing the gate must atomically write {\"gate\":true}");
            agy.setMemoryToolGate(false);
            assertFalse(MemoryResponseMandate.isToolGateClosed(liveGate),
                    "opening the gate must atomically write {\"gate\":false}");
            agy.close();
            assertFalse(Files.exists(liveGate), "closing AgyCliClient must remove its memory gate file");
        } finally {
            client.close();
        }
    }

    @Test
    void agyToolHostWithParentSessionRoutesEditCoordinatorMailAndWakesToGeminiChat(
            @org.junit.jupiter.api.io.TempDir Path workDir) throws Exception {
        var mapper = ai.kompile.cli.common.util.JsonUtils.standardMapper();
        long pid = ProcessHandle.current().pid();
        var chat = new ai.kompile.cli.main.coordination.CoordinationStateManager(workDir, "gemini-chat-1", mapper);
        var host = new ai.kompile.cli.main.coordination.CoordinationStateManager(workDir, "mcp-stdio-agy-1", mapper);
        var peer = new ai.kompile.cli.main.coordination.CoordinationStateManager(workDir, "peer-agent-1", mapper);
        try {
            chat.registerAgent("Standard chat session", null, "gemini", 0, pid, "gemini-chat-1", "coder");
            chat.advertiseWakeBridge(true);
            peer.registerAgent("Peer task", null, "anthropic", 0, pid, "peer-agent-1", "coder");

            // Simulate the exact environment AgyCliClient gives `agy acp` -> `kompile mcp-stdio`.
            Map<String, String> env = new HashMap<>();
            AgyCliClient.populateLaunchEnvironment(env, null, "gemini-chat-1", 0, Map.of(),
                    Map.of(ai.kompile.cli.main.chat.TranscriptLogScope.TRANSCRIPT_ID_ENV, "gemini-chat-1"));
            host.registerAgent("MCP stdio tool session",
                    env.get(ChatConfig.PARENT_SESSION_ENV), "agy", 0, pid,
                    env.get(ai.kompile.cli.main.chat.TranscriptLogScope.TRANSCRIPT_ID_ENV), null);

            assertTrue(host.servesChat(), "agy's tool host must recognize it serves the gemini chat");
            assertEquals("gemini-chat-1", host.wakeBridgeSessionId(),
                    "agy's tool host must resolve its parent chat's wake bridge");
            assertEquals("gemini-chat-1", host.mailIdentity(),
                    "outgoing mail from agy must be signed with the chat session id");
            assertEquals("gemini-chat-1", peer.resolveMailTarget("mcp-stdio-agy-1"),
                    "mail addressed to agy's tool host must route to the bridged gemini chat");

            // Peer sends a message targeting the agy tool host id: it must land in the chat mailbox
            // and nudge the chat's idle wake when AgentBroadcastManager drains it.
            var delivered = peer.sendTrackedMessageAs("peer-agent-1", "mcp-stdio-agy-1",
                    "request", "please rebase", null, false);
            assertEquals("gemini-chat-1", delivered.getTargetSessionId());
            assertTrue(host.readMessages(20).isEmpty(), "host mailbox must stay empty");

            var queue = new ai.kompile.cli.main.chat.MessageQueue("gemini-chat-1");
            var broadcast = new ai.kompile.cli.main.chat.AgentBroadcastManager(chat, "gemini-chat-1");
            var wakes = new java.util.ArrayList<String>();
            var idleWakes = new java.util.concurrent.atomic.AtomicInteger();
            try {
                broadcast.setWakeSink(wake -> {
                    wakes.add(wake);
                    return true;
                });
                broadcast.startQueueBridge(queue, ignored -> { }, idleWakes::incrementAndGet);
                broadcast.drainNow(queue);

                assertEquals(1, queue.size(), "bridged chat must queue the peer message");
                assertEquals(1, idleWakes.get(), "bridged chat must wake the idle gemini/agy session");
                assertTrue(chat.readMessages(20).isEmpty(), "queued message must be acknowledged");

                assertTrue(host.sendWake("process", "build finished"),
                        "host wake must reach the bridged gemini chat");
                broadcast.drainNow(queue);
                assertEquals(List.of("build finished"), wakes,
                        "wake.* mail from agy's host must hit the chat's wake sink");
            } finally {
                broadcast.close();
            }
        } finally {
            peer.shutdown();
            host.shutdown();
            chat.shutdown();
        }
    }

    @Test
    void directLlmClientAutoContinuesAgyOnTransient404AndRecycledModelKeyPoison(
            @TempDir Path workDir) throws Exception {
        Path fake = FakeAcpServer.write(workDir);
        Path log = workDir.resolve("acp.log");
        var config = new ChatConfig("gemini", null, "gemini-3.8-flash", null);
        config.setAuthenticationMethod("oauth");
        DirectLlmClient client = new DirectLlmClient(config, new ObjectMapper(), workDir);
        client.setOutputConsumer(ignored -> { });
        try {
            var agyClientMethod = DirectLlmClient.class.getDeclaredMethod("agyClient");
            agyClientMethod.setAccessible(true);
            AgyCliClient agy = (AgyCliClient) agyClientMethod.invoke(client);
            agy.setBinaryOverride(fake.toString());
            agy.setToolFree(true, "");
            agy.setExtraLaunchEnvironment(Map.of(
                    "FAKE_ACP_LOG", log.toString(),
                    "GEMINI_HOME", workDir.toString()));

            // Turn 1 hits transient NOT_FOUND (code 404) as a settled warning banner; DirectLlmClient
            // must auto-continue on the same S1 session (not open a blank S2) and return the real answer.
            DirectLlmClient.StreamResult first = client.streamChat("NOTFOUND404", null, null, null);
            assertFalse(first.failed, "transient 404 must auto-continue and succeed: " + first.failureMessage);
            assertEquals("Hello world", first.text);
            assertEquals("S1", first.agyNativeSession);
            assertEquals(1, FakeAcpServer.count(log, "METHOD session/new"),
                    "Turn-1 failure must resume S1 on continuation rather than opening a second session");

            // Turn 2 hits MODEL_PLACEHOLDER_M532 poison; AgyAcpSession must restart the ACP process,
            // resume S1, and auto-continue to the real answer.
            DirectLlmClient.StreamResult second = client.streamChat("MODELKEY_POISON", null, null, null);
            assertFalse(second.failed, "poisoned model key must restart ACP and succeed: " + second.failureMessage);
            assertEquals("Hello world", second.text);
            assertEquals("S1", second.agyNativeSession);
            assertEquals(2, FakeAcpServer.count(log, "METHOD initialize"),
                    "poisoned model catalog must restart the ACP process");
            assertEquals(1, FakeAcpServer.count(log, "METHOD session/resume"),
                    "restarted ACP process must resume S1");
        } finally {
            client.close();
        }
    }

    @Test
    void switchingAgysOwnGoogleAccountRestartsTheRunningAcpServerAndResumesConversation(
            @TempDir Path workDir) throws Exception {
        Path fake = FakeAcpServer.write(workDir);
        Path log = workDir.resolve("acp.log");
        Path geminiHome = workDir.resolve("gemini-home");
        Path agyLogDir = geminiHome.resolve("antigravity-cli").resolve("log");
        Files.createDirectories(agyLogDir);
        Path firstLogin = agyLogDir.resolve("acp-login-20261211_200119-101.log");
        Files.writeString(firstLogin,
                "I1211 20:01:19 server_oauth.go:314] applyAuthResult: email=first@example.test, authMethod=consumer\n");
        Files.setLastModifiedTime(firstLogin, java.nio.file.attribute.FileTime.fromMillis(1_000_000L));

        var config = new ChatConfig("gemini", null, "gemini-3.8-flash", null);
        config.setAuthenticationMethod("native");
        DirectLlmClient client = new DirectLlmClient(config, new ObjectMapper(), workDir);
        client.setOutputConsumer(ignored -> { });
        try {
            var agyClientMethod = DirectLlmClient.class.getDeclaredMethod("agyClient");
            agyClientMethod.setAccessible(true);
            AgyCliClient agy = (AgyCliClient) agyClientMethod.invoke(client);
            agy.setBinaryOverride(fake.toString());
            agy.setToolFree(true, "");
            agy.setExtraLaunchEnvironment(Map.of(
                    "FAKE_ACP_LOG", log.toString(),
                    "GEMINI_HOME", geminiHome.toString()));

            DirectLlmClient.StreamResult first = client.streamChat("hello on account A", null, null, null);
            assertFalse(first.failed, first.failureMessage);
            assertEquals("S1", first.agyNativeSession);
            assertEquals(1, FakeAcpServer.count(log, "METHOD initialize"),
                    "first turn starts one ACP server");

            // Switching agy's own login writes a newer login log with account B.
            Path secondLogin = agyLogDir.resolve("acp-login-20261212_090733-202.log");
            Files.writeString(secondLogin,
                    "I1212 09:07:45 server_oauth.go:314] applyAuthResult: email=second@example.test, authMethod=consumer\n");
            Files.setLastModifiedTime(secondLogin, java.nio.file.attribute.FileTime.fromMillis(2_000_000L));

            DirectLlmClient.StreamResult second = client.streamChat("hello on account B", null, null, null);
            assertFalse(second.failed, second.failureMessage);
            assertEquals("S1", second.agyNativeSession);
            assertEquals(2, FakeAcpServer.count(log, "METHOD initialize"),
                    "switching agy's own Google account must restart the running ACP server");
            assertEquals(1, FakeAcpServer.count(log, "METHOD session/resume"),
                    "restarted ACP server must resume S1 on the new account");

            // A follow-up turn without another account switch reuses the restarted server.
            DirectLlmClient.StreamResult third = client.streamChat("still account B", null, null, null);
            assertFalse(third.failed, third.failureMessage);
            assertEquals(2, FakeAcpServer.count(log, "METHOD initialize"),
                    "unchanged account must keep reusing the restarted ACP server");
        } finally {
            client.close();
        }
    }

    private static void invokeRecordStreamFailure(
            DirectLlmClient client, DirectLlmClient.StreamResult result,
            Exception failure) throws Exception {
        var method = DirectLlmClient.class.getDeclaredMethod(
                "recordStreamFailure", DirectLlmClient.StreamResult.class,
                Exception.class, String.class);
        method.setAccessible(true);
        method.invoke(client, result, failure, "[Error: ");
    }

    private static boolean readRetryable(DirectLlmClient.StreamResult result)
            throws Exception {
        var field = DirectLlmClient.StreamResult.class
                .getDeclaredField("retryableConnectivityFailure");
        field.setAccessible(true);
        return field.getBoolean(result);
    }
}
