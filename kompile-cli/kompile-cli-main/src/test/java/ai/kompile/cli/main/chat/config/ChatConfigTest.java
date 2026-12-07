package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.chat.SessionModelLadder;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class ChatConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void passthroughConfigIsValidWithoutProviderCredentialsAndDoesNotPersistComputedGetters() throws Exception {
        String originalHome = System.getProperty("user.home");
        String originalDir = System.getProperty("user.dir");
        System.setProperty("user.home", tempDir.toString());
        System.setProperty("user.dir", tempDir.toString());
        try {
            ChatConfig config = passthroughConfig("opencode", true);

            assertTrue(config.isValid());
            config.save();

            String json = Files.readString(tempDir.resolve(".kompile").resolve("chat-config.json"));
            assertFalse(json.contains("\"valid\""));
            assertFalse(json.contains("\"kompileServer\""));
            assertFalse(json.contains("\"anthropicFormat\""));
            assertFalse(json.contains("\"openAiCompatible\""));

            ChatConfig loaded = ChatConfig.loadOrFromEnv();
            assertNotNull(loaded);
            assertEquals("passthrough", loaded.getChatMode());
            assertEquals("opencode", loaded.getPassthroughAgent());
        } finally {
            System.setProperty("user.home", originalHome);
            System.setProperty("user.dir", originalDir);
        }
    }

    @Test
    void globalConfigWinsOverLegacyProjectConfigAndSpinManagedWorkspaceStillApplies() throws Exception {
        String originalHome = System.getProperty("user.home");
        String originalDir = System.getProperty("user.dir");
        Path home = tempDir.resolve("home");
        Path project = tempDir.resolve("project");
        Files.createDirectories(home);
        Files.createDirectories(project);
        System.setProperty("user.home", home.toString());
        System.setProperty("user.dir", project.toString());
        try {
            Path legacyProject = ChatConfig.projectConfigPath(project);
            Files.createDirectories(legacyProject.getParent());
            Files.writeString(legacyProject, """
                    {"chatMode":"passthrough","passthroughAgent":"codex","passthroughManaged":false}
                    """);

            // Before any global config exists, a legacy project file serves as a read-only fallback
            // and saving promotes it under ~/.kompile/chat-config.json.
            ChatConfig fallback = ChatConfig.loadOrFromEnv();
            assertNotNull(fallback);
            assertEquals("codex", fallback.getPassthroughAgent());
            assertEquals(ChatConfig.globalConfigPath().toAbsolutePath().normalize(), fallback.getLoadedFrom());

            // Once ~/.kompile/chat-config.json exists, it wins across projects over legacy project files.
            passthroughConfig("opencode", true).saveGlobal();
            ChatConfig loaded = ChatConfig.loadOrFromEnv();
            assertNotNull(loaded);
            assertEquals("opencode", loaded.getPassthroughAgent());
            assertTrue(loaded.isPassthroughManaged());
            assertEquals(ChatConfig.globalConfigPath().toAbsolutePath().normalize(), loaded.getLoadedFrom());

            // Curated spin workspaces (managedBySpin) still supply local model/role routing.
            Files.writeString(legacyProject, """
                    {"managedBySpin":"demo-spin","provider":"kompile-local","model":"spin-model","chatMode":"standard"}
                    """);
            ChatConfig spin = ChatConfig.loadOrFromEnv();
            assertNotNull(spin);
            assertTrue(spin.isManagedBySpin());
            assertEquals("spin-model", spin.getModel());
            // Saving a spin-loaded config to global storage must never pollute ~/.kompile/chat-config.json with managedBySpin.
            spin.saveGlobal();
            ChatConfig globalAfterSpinSave = ChatConfig.loadGlobal();
            assertNotNull(globalAfterSpinSave);
            assertFalse(globalAfterSpinSave.isManagedBySpin());
            assertTrue(spin.isManagedBySpin());
        } finally {
            System.setProperty("user.home", originalHome);
            System.setProperty("user.dir", originalDir);
        }
    }

    @Test
    void globalConfigIsFallbackWhenProjectConfigIsMissing() throws Exception {
        String originalHome = System.getProperty("user.home");
        String originalDir = System.getProperty("user.dir");
        Path home = tempDir.resolve("fallback-home");
        Path project = tempDir.resolve("fallback-project");
        Files.createDirectories(home);
        Files.createDirectories(project);
        System.setProperty("user.home", home.toString());
        System.setProperty("user.dir", project.toString());
        try {
            passthroughConfig("opencode", true).saveGlobal();

            ChatConfig loaded = ChatConfig.loadOrFromEnv();

            assertNotNull(loaded);
            assertEquals("opencode", loaded.getPassthroughAgent());
            assertEquals(ChatConfig.globalConfigPath().toAbsolutePath().normalize(), loaded.getLoadedFrom());
        } finally {
            System.setProperty("user.home", originalHome);
            System.setProperty("user.dir", originalDir);
        }
    }

    @Test
    void retiredOpenAiCodexProviderIdIsOpenAiOnItsChatGptLogin() throws Exception {
        // A saved file lists authenticationMethod after the provider, as null: still the ChatGPT login.
        Path saved = tempDir.resolve("legacy-chat-config.json");
        Files.writeString(saved, "{\"provider\":\"openai-codex\",\"authenticationMethod\":null,\"model\":\"gpt-5.5\"}");
        for (ChatConfig config : List.of(ChatConfig.read(saved),
                new ChatConfig("openai-codex", null, "gpt-5.5", null))) {
            assertEquals("openai", config.getProvider());
            assertEquals("oauth", config.getAuthenticationMethod());
            assertTrue(config.isOpenAiCodexFormat());
            assertEquals("openai-codex", config.routeProvider());
            assertEquals("openai-codex", config.credentialProvider());
            assertEquals("https://chatgpt.com/backend-api", config.resolveBaseUrl(null));
        }
        // Plain openai keeps its API-key route, unchanged.
        ChatConfig api = new ChatConfig("openai", null, "gpt-5.5", null);
        assertFalse(api.isOpenAiCodexFormat());
        assertEquals("openai", api.routeProvider());
        assertEquals("openai", api.credentialProvider());
        api.setAuthenticationMethod("api-key");
        assertFalse(api.isOpenAiCodexFormat());
        assertEquals("oauth", ChatConfig.authenticationMethodAfterProviderSwitch("openai-codex"));
        assertNull(ChatConfig.authenticationMethodAfterProviderSwitch("openai"));
        var rung = new SessionModelLadder.ModelRung("openai-codex", "gpt-5.5", "work", null, null, null);
        assertEquals("openai", rung.provider());
        assertEquals("oauth", rung.authenticationMethod());
    }

    @Test
    void expiredProjectOauthDoesNotFallBackToGlobalAccount() throws Exception {
        String originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try {
            new ChatConfig("custom", null, "global-model", "http://localhost:9000/v1").saveGlobal();
            // A Kompile-managed OAuth vendor: anthropic oauth is now the claude
            // CLI route (credential owned by Claude Code), so the managed-store
            // guarantee is exercised on OpenAI's ChatGPT login instead.
            ChatConfig project = new ChatConfig("openai", null, "project-model", null);
            project.setAuthenticationMethod("oauth");
            project.saveProject(tempDir);
            ai.kompile.cli.main.auth.CredentialStore.create().putOAuth("openai-codex", "expired", "", 1L);
            ChatConfig loaded = ChatConfig.loadOrFromEnv(tempDir);
            assertEquals("openai", loaded.getProvider());
            assertTrue(loaded.isOpenAiCodexFormat());
            assertFalse(loaded.isValid());
            assertThrows(ChatConfig.AuthenticationException.class, loaded::resolveRequestAuth);
            assertEquals(ModelDiscovery.Status.AUTH_REQUIRED,
                    ModelDiscoveryHttp.refreshResult("openai-codex", null, null).status());
        } finally {
            System.setProperty("user.home", originalHome);
        }
    }

    @Test
    void localStoreFailureDistinguishesPreparationFromRecoveryWithoutClaimingRefresh() throws Exception {
        String originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try {
            Path store = tempDir.resolve(".kompile/auth.json");
            Files.createDirectories(store.getParent());
            Files.writeString(store, "invalid-json-secret-token");
            ChatConfig config = new ChatConfig("openai-codex", null, "test", null);
            config.setAuthenticationMethod("oauth");
            var preparation = assertThrows(ChatConfig.AuthenticationException.class, config::resolveRequestAuth);
            var rejected = ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth
                    .oauth("synthetic", null, java.util.Map.of()).withCredential("work", "identity");
            var recovery = assertThrows(ChatConfig.AuthenticationException.class,
                    () -> config.refreshRequestAuthAfterUnauthorized(rejected));
            assertTrue(preparation.getMessage().startsWith("Could not prepare credentials for openai (ChatGPT login)."));
            assertTrue(recovery.getMessage().startsWith("Credential recovery after HTTP 401 failed for openai (ChatGPT login)."));
            for (var error : java.util.List.of(preparation, recovery)) {
                assertEquals(ai.kompile.cli.main.auth.oauth.CredentialFailure.Kind.LOCAL_OR_PROTOCOL,
                        error.failure().kind());
                assertFalse(error.getMessage().contains("refresh"));
                assertFalse(error.getMessage().contains("auth login"));
                assertFalse(error.getMessage().contains("secret-token"));
                assertNull(error.getCause());
            }
        } finally {
            System.setProperty("user.home", originalHome);
        }
    }

    @Test
    void saveProjectCollapsesUnderKompileHome() throws Exception {
        Path project = tempDir.resolve("project-save");
        ChatConfig config = passthroughConfig("codex", false);

        config.saveProject(project);

        assertFalse(Files.exists(project.resolve(".kompile").resolve("chat-config.json")));
        assertTrue(Files.isRegularFile(ChatConfig.globalConfigPath()));
        assertEquals(ChatConfig.globalConfigPath().toAbsolutePath().normalize(), config.getLoadedFrom());
    }

    @Test
    void standardChatThinkingEffortPersistsWithTheSelectedModel() throws Exception {
        Path project = tempDir.resolve("thinking-project");
        ChatConfig config = new ChatConfig("custom", null, "reasoning-model", "http://localhost:9000/v1");
        config.setThinking("high");

        config.saveProject(project);
        ChatConfig loaded = ChatConfig.loadProject(project);

        assertNotNull(loaded);
        assertEquals("reasoning-model", loaded.getModel());
        assertEquals("high", loaded.getThinking());
    }

    @Test
    void fastModeIsOptInPersistedAndCopiedWithSupportedLlmSettings() throws Exception {
        Path project = tempDir.resolve("fast-mode-project");
        ChatConfig config = new ChatConfig("openai-codex", null, "gpt-5.5", null);
        assertFalse(config.isFastMode());
        config.setThinking("high");
        config.setFastMode(true);
        config.saveProject(project);
        ChatConfig loaded = ChatConfig.loadProject(project);
        assertNotNull(loaded);
        assertTrue(loaded.isFastMode());
        assertTrue(loaded.useFastMode("gpt-5.5"));
        assertTrue(loaded.useFastMode("gpt-5.3-codex-spark"));
        assertTrue(loaded.useFastMode("day-one-unlisted-model"));
        assertEquals("high", loaded.getThinking());
        loaded.setFastMode(false);
        loaded.saveLoadedOrGlobal();
        assertFalse(ChatConfig.loadProject(project).isFastMode());

        loaded.applyLlmSettingsFrom(config);
        assertTrue(loaded.isFastMode());
        ChatConfig unsupported = new ChatConfig("custom", null, "gpt-5.5", "http://unused");
        unsupported.setFastMode(true);
        loaded.applyLlmSettingsFrom(unsupported);
        assertFalse(loaded.isFastMode());
    }

    @Test
    void fastModeJsonIsBackwardCompatibleAndIndependentOfPropertyOrder() throws Exception {
        var mapper = ai.kompile.cli.common.util.JsonUtils.standardMapper();
        ChatConfig legacy = mapper.readValue("{\"provider\":\"openai-codex\",\"model\":\"gpt-5.5\"}", ChatConfig.class);
        assertFalse(legacy.isFastMode());
        ChatConfig reordered = mapper.readValue(
                "{\"fastMode\":true,\"model\":\"gpt-5.5\",\"provider\":\"openai-codex\"}", ChatConfig.class);
        assertTrue(reordered.useFastMode("gpt-5.5"));
    }

    @Test
    void promptCacheRetentionIsNormalizedPersistedAndSessionScoped() throws Exception {
        Path project = tempDir.resolve("prompt-cache-project");
        ChatConfig active = new ChatConfig("openai", null, "gpt-5.4", null);
        assertEquals("long", active.getPromptCacheRetention(),
                "long must be the default policy for a fresh config");

        active.setPromptCacheRetention("24h");
        active.saveProject(project);
        ChatConfig loaded = ChatConfig.loadProject(project);
        assertNotNull(loaded);
        assertEquals("long", loaded.getPromptCacheRetention());

        ChatConfig selected = new ChatConfig("anthropic", null, "claude-sonnet-4", null);
        selected.setPromptCacheRetention("none");
        loaded.applyLlmSettingsFrom(selected);
        assertEquals("long", loaded.getPromptCacheRetention(),
                "provider switching must not silently replace the session cache policy");
    }

    @Test
    void providerDescriptorsAdvertisePromptCacheBehavior() {
        assertEquals(ProviderPromptCacheCapabilities.Activation.EXPLICIT,
                ChatProviderRegistry.find("anthropic").promptCacheCapabilities().activation());
        assertEquals(ProviderPromptCacheCapabilities.RetentionControl.NONE,
                ChatProviderRegistry.find("openai-codex")
                        .promptCacheCapabilities().retentionControl());
        assertEquals(ProviderPromptCacheCapabilities.SessionAffinity.XAI_CONVERSATION_HEADER,
                ChatProviderRegistry.find("xai").promptCacheCapabilities().sessionAffinity());
        assertEquals(ProviderPromptCacheCapabilities.UsageDialect.OPENAI_CHAT,
                ChatProviderRegistry.find("deepseek").promptCacheCapabilities().usageDialect());
        assertEquals(ProviderPromptCacheCapabilities.SessionAffinity.PI_MESSAGES_OPTION,
                ChatProviderRegistry.find("radius").promptCacheCapabilities().sessionAffinity());
    }

    @Test
    void liveProviderSwitchUpdatesSharedLlmSettingsWithoutReplacingSessionPreferences() {
        ChatConfig active = new ChatConfig("openai", "old-key", "gpt-4o", "https://old.example/v1");
        active.setThinking("low");
        active.setCancelKey("Ctrl+Q");
        active.setAutoCompactEnabled(false);
        active.setAutoCompactThreshold(0.72d);
        active.setCompactionReserveTokens(12_000);
        active.setContextWindowTokens(111_000);
        active.setMaxOutputTokens(11_000);

        ChatConfig selected = new ChatConfig(
                "anthropic", "new-key", "claude-sonnet-4-20250514", "https://new.example/v1");
        selected.setThinking("high");
        selected.setContextWindowTokens(222_000);
        selected.setMaxOutputTokens(22_000);

        active.applyLlmSettingsFrom(selected);

        assertEquals("anthropic", active.getProvider());
        assertEquals("new-key", active.getApiKey());
        assertEquals("claude-sonnet-4-20250514", active.getModel());
        assertEquals("high", active.getThinking());
        assertEquals("https://new.example/v1", active.getBaseUrl());
        assertEquals("Ctrl+Q", active.getCancelKey(),
                "session-level controls must survive a provider switch");
        assertFalse(active.isAutoCompactEnabled());
        assertEquals(0.72d, active.getAutoCompactThreshold());
        assertEquals(12_000, active.getCompactionReserveTokens());
        assertEquals(222_000, active.getContextWindowTokens(),
                "provider/model overrides must switch with the model");
        assertEquals(22_000, active.getMaxOutputTokens());
    }

    @Test
    void compactionPolicyPersistsAtTheLoadedScope() throws Exception {
        Path project = tempDir.resolve("compaction-project");
        ChatConfig config = new ChatConfig("openai", null, "gpt-5.4", null);
        config.setAutoCompactEnabled(false);
        config.setAutoCompactThreshold(0.74d);
        config.setCompactionReserveTokens(30_000);
        config.setContextWindowTokens(350_000);
        config.setMaxOutputTokens(100_000);
        config.saveProject(project);

        ChatConfig loaded = ChatConfig.loadProject(project);
        assertNotNull(loaded);
        loaded.setAutoCompactEnabled(true);
        loaded.saveLoadedOrGlobal();

        ChatConfig reloaded = ChatConfig.loadProject(project);
        assertNotNull(reloaded);
        assertTrue(reloaded.isAutoCompactEnabled());
        assertEquals(0.74d, reloaded.getAutoCompactThreshold());
        assertEquals(30_000, reloaded.getCompactionReserveTokens());
        assertEquals(350_000, reloaded.getContextWindowTokens());
        assertEquals(100_000, reloaded.getMaxOutputTokens());
    }

    @Test
    void manualModelCatalogEntriesAreRejectedAndNotPersisted() throws Exception {
        Path project = tempDir.resolve("model-catalog-project");
        ChatConfig config = new ChatConfig("openai-codex", null, null, null);

        assertFalse(config.addModelToCatalog("openai-codex", "manual-model-id"));
        assertTrue(config.getModelCatalog().isEmpty());
        assertFalse(config.getConfiguredModels("openai-codex").contains("manual-model-id"));

        config.saveProject(project);
        ChatConfig loaded = ChatConfig.loadProject(project);

        assertNotNull(loaded);
        assertTrue(loaded.getModelCatalog().isEmpty());
        assertFalse(Files.readString(ChatConfig.globalConfigPath())
                .contains("manual-model-id"));
    }

    @Test
    void providerSwitchCarriesLiveLlmSettingsWithoutAUserModelOverlay() {
        ChatConfig active = new ChatConfig("openai", null, null, null);
        ChatConfig selected = new ChatConfig("custom", null, "selected-model", "http://localhost:9000/v1");

        active.applyLlmSettingsFrom(selected);

        assertEquals("custom", active.getProvider());
        assertEquals("selected-model", active.getModel());
        assertEquals("http://localhost:9000/v1", active.getBaseUrl());
        assertTrue(active.getModelCatalog().isEmpty());
    }

    @Test
    void customStandardProviderRequiresAnExplicitEndpoint() {
        assertFalse(new ChatConfig("custom", null, "model", null).isValid());
        assertTrue(new ChatConfig(
                "custom", null, "model", "http://localhost:9000/v1").isValid());
    }

    @Test
    void explicitNoAuthDoesNotReuseAnOlderCustomApiKey() {
        ChatConfig config = new ChatConfig(
                "custom", "old-key", "model", "http://localhost:9000/v1");
        config.setAuthenticationMethod("none");

        assertNull(config.resolveRequestAuth());

        config.setAuthenticationMethod("oauth");
        assertThrows(ChatConfig.AuthenticationException.class, config::resolveRequestAuth,
                "an API key must not be reclassified as an OAuth subscription");

        config.setAuthenticationMethod("api-key");
        assertEquals("old-key", config.resolveRequestAuth().token());
    }

    @Test
    void opencodeStandardConfigUsesItsNativeProviderLifecycle() {
        ChatConfig config = new ChatConfig("opencode", null,
                "opencode-go/deepseek-v4-pro", null);

        assertTrue(config.isValid());
        assertTrue(config.isOpenCodeNative());
        assertFalse(config.isOpenAiCompatible());
        assertNull(ChatConfig.getDefaultBaseUrl("opencode"));
        assertArrayEquals(new String[0], ChatConfig.getDefaultModels("opencode"));
    }

    @Test
    void anthropicNativeRouteRunsThroughTheClaudeCliTransportWhileApiKeyStaysDirectHttp() {
        // Subscription route (wizard oauth choice): same anthropic vendor, turns
        // run claude -p; Kompile resolves NO credential for it (Claude Code owns
        // the login).
        ChatConfig oauthConfig = new ChatConfig("anthropic", null, null, null);
        oauthConfig.setAuthenticationMethod("oauth");
        assertTrue(oauthConfig.isClaudeCliNative());
        assertTrue(oauthConfig.isValid(),
                "the claude CLI has a built-in default model, so a pick is optional");
        assertFalse(oauthConfig.isOpenAiCompatible());
        assertNull(oauthConfig.resolveRequestAuth(),
                "the claude CLI route must never resolve a Kompile-managed credential");

        // API-key route: unchanged direct Anthropic Messages HTTP transport.
        ChatConfig apiKeyConfig = new ChatConfig("anthropic", "test-key", "claude-sonnet-4", null);
        apiKeyConfig.setAuthenticationMethod("api-key");
        assertFalse(apiKeyConfig.isClaudeCliNative());

        try (DirectLlmClient client = new DirectLlmClient(
                oauthConfig, new com.fasterxml.jackson.databind.ObjectMapper(), tempDir)) {
            assertEquals(DirectLlmClient.WireProtocol.CLAUDE_CLI,
                    client.resolveRoute(null).protocol());
        }
        try (DirectLlmClient client = new DirectLlmClient(
                apiKeyConfig, new com.fasterxml.jackson.databind.ObjectMapper(), tempDir)) {
            assertEquals(DirectLlmClient.WireProtocol.ANTHROPIC_MESSAGES,
                    client.resolveRoute(null).protocol());
        }
    }

    @Test
    void anthropicRoutesNeverLendEachOtherCredentials() throws Exception {
        // One provider id, two routes. A switch without an explicit choice lands
        // on the Claude Code route; every other method is the API-key route,
        // which only ever sends an API key.
        assertEquals("oauth", ChatConfig.authenticationMethodAfterProviderSwitch("anthropic"));
        assertNull(ChatConfig.authenticationMethodAfterProviderSwitch("openai"));
        assertNull(ChatConfig.authenticationMethodAfterProviderSwitch(null));
        assertTrue(ChatConfig.isClaudeCliNative("anthropic", "oauth"));
        assertTrue(ChatConfig.isClaudeCliNative("anthropic", "native"));
        assertFalse(ChatConfig.isClaudeCliNative("anthropic", null));
        assertFalse(ChatConfig.isClaudeCliNative("anthropic", "api-key"));
        assertFalse(ChatConfig.isClaudeCliNative("openai-codex", "oauth"));

        String originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try {
            CredentialStore.create().putOAuth("anthropic", "stored-oauth-token", "",
                    System.currentTimeMillis() + 3_600_000L);
            for (String method : new String[]{null, "api-key"}) {
                ChatConfig apiRoute = new ChatConfig("anthropic", null, "claude-sonnet-4-6", null);
                apiRoute.setAuthenticationMethod(method);
                OAuthProviderFlow.RequestAuth auth = apiRoute.resolveRequestAuth();
                // No key (or ANTHROPIC_API_KEY when the environment sets one) —
                // never the stored OAuth token.
                assertTrue(auth == null || (!auth.oauth() && !"stored-oauth-token".equals(auth.token())),
                        "method " + method + " resolved " + auth);
            }

            CredentialStore.create().putApiKey("anthropic", "work", "stored-api-key", true);
            ChatConfig apiRoute = new ChatConfig("anthropic", null, "claude-sonnet-4-6", null);
            apiRoute.setAuthenticationMethod("api-key");
            assertEquals("stored-api-key", apiRoute.resolveRequestAuth().token());

            ChatConfig claudeCode = new ChatConfig("anthropic", null, null, null);
            claudeCode.setAuthenticationMethod(ChatConfig.authenticationMethodAfterProviderSwitch("anthropic"));
            assertNull(claudeCode.resolveRequestAuth(), "the Claude Code login is this route's credential");
        } finally {
            System.setProperty("user.home", originalHome);
        }

        String guidance = ChatConfig.missingCredential("anthropic").getMessage();
        assertTrue(guidance.contains("API-key route") && guidance.contains("Claude Code route"), guidance);
        assertFalse(ChatConfig.missingCredential("openai").getMessage().contains("Claude Code"));
    }

    @Test
    void openCodeLandsOnTheKeyKompileHoldsAndOtherwiseOnItsOwnLogin() throws Exception {
        String originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try {
            assertNull(ChatConfig.authenticationMethodAfterProviderSwitch("opencode"),
                    "with no stored key a switch lands on OpenCode's own login");
            assertEquals(List.of(SetupWizard.AuthMethod.NATIVE, SetupWizard.AuthMethod.API_KEY),
                    SetupWizard.authMethodsForPicker("opencode"));

            CredentialStore.create().putApiKey("opencode", "go", "stored-go-key", true);
            assertEquals("api-key", ChatConfig.authenticationMethodAfterProviderSwitch("opencode"));
            assertEquals(List.of(SetupWizard.AuthMethod.API_KEY, SetupWizard.AuthMethod.NATIVE),
                    SetupWizard.authMethodsForPicker("opencode"));
            ChatConfig chat = new ChatConfig("opencode", null, "opencode-go/glm-5.3-flash", null);
            chat.setAuthenticationMethod(ChatConfig.authenticationMethodAfterProviderSwitch("opencode"));
            assertEquals("stored-go-key", chat.resolveRequestAuth().token());
            assertNull(ChatConfig.authenticationMethodAfterProviderSwitch("openai"), "other providers are unchanged");
        } finally {
            System.setProperty("user.home", originalHome);
        }
    }

    @Test
    void zaiCodingPlanUsesItsDedicatedSubscriptionEndpoint() {
        ChatProvider provider = ChatProviderRegistry.find("zai");

        assertNotNull(provider);
        assertEquals("Z.AI", provider.displayName());
        assertEquals("https://api.z.ai/api/coding/paas/v4", provider.defaultBaseUrl());
        assertEquals("ZAI_API_KEY", provider.environmentVariable());
        assertEquals("API key (subscription)", provider.apiKeyAuthLabel());
    }

    @Test
    void standardProvidersResolveThroughOneProviderNeutralRouteMatrix() {
        Object[][] routes = {
                {"openai", "gpt-4.1", DirectLlmClient.WireProtocol.OPENAI_CHAT, false},
                {"openai-codex", "gpt-5.6-terra",
                        DirectLlmClient.WireProtocol.OPENAI_RESPONSES, true},
                {"anthropic", "claude-sonnet-4",
                        DirectLlmClient.WireProtocol.ANTHROPIC_MESSAGES, false},
                {"radius", "anthropic/claude-sonnet-4",
                        DirectLlmClient.WireProtocol.PI_MESSAGES, false},
                {"opencode", "opencode-go/deepseek-v4-pro",
                        DirectLlmClient.WireProtocol.OPENCODE, false},
                {"kompile-local", "local-model",
                        DirectLlmClient.WireProtocol.KOMPILE_LOCAL, false},
                {"zai", "fixture-model", DirectLlmClient.WireProtocol.OPENAI_CHAT, false},
                {"custom", "custom-model", DirectLlmClient.WireProtocol.OPENAI_CHAT, false}
        };

        for (Object[] route : routes) {
            ChatConfig config = new ChatConfig(
                    (String) route[0], "test-key", (String) route[1], null);
            try (DirectLlmClient client = new DirectLlmClient(
                    config, new com.fasterxml.jackson.databind.ObjectMapper(), tempDir)) {
                DirectLlmClient.ResolvedRoute resolved = client.resolveRoute(null);
                assertEquals(route[2], resolved.protocol(), route[0].toString());
                assertEquals(route[3], resolved.codexBackend(), route[0].toString());
                assertEquals(tempDir.toAbsolutePath().normalize(), client.getWorkingDirectory());
            }
        }
    }

    @Test
    void passthroughAgentOrderIncludesRegistryAndManagedOneShotAgents() {
        assertTrue(ChatConfig.getPassthroughAgentOrder().contains("codex"),
                "setup wizard must be able to offer Codex when codex is on PATH");
        assertEquals("Codex", ChatConfig.getPassthroughAgents().get("codex"));
        assertTrue(ChatConfig.getPassthroughAgentOrder().contains("dsh"),
                "passthrough setup must offer the DeepSeek Harness when dsh is on PATH");
        assertTrue(ChatConfig.getPassthroughAgents().get("dsh").contains("managed one-shot"));
    }

    private static ChatConfig passthroughConfig(String agent, boolean managed) {
        ChatConfig config = new ChatConfig(null, null, null, null);
        config.setChatMode("passthrough");
        config.setPassthroughAgent(agent);
        config.setPassthroughManaged(managed);
        return config;
    }
}
