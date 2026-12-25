package ai.kompile.cli.main.auth;

import ai.kompile.channel.api.ChannelChatEngine;
import ai.kompile.channel.runtime.ChannelSecretCipher;
import ai.kompile.cli.common.chat.sources.ExternalVendorPathsStore;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.oauth.OAuthClientSettings;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.auth.source.ObsidianVaultRegistry;
import ai.kompile.cli.main.chat.agent.HarnessInstaller;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.kclaw.gateway.integration.ChannelConnectionStore;
import ai.kompile.kclaw.gateway.integration.StoredChannelConnection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebAuthBridgeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private static WebAuthBridge.NativeProbes fakeProbes(boolean agySignedIn, String agyEmail, boolean claudeLoggedIn) {
        return new WebAuthBridge.NativeProbes() {
            @Override
            public NativeCliAuth.AgyAccountState agyState() {
                return new NativeCliAuth.AgyAccountState(agySignedIn, agyEmail);
            }

            @Override
            public AgyNativeLogin.Accounts agyAccounts() {
                return new AgyNativeLogin.Accounts(agyEmail, List.of());
            }

            @Override
            public LiveModelDiscovery.ClaudeCodeLogin claudeLogin() {
                return new LiveModelDiscovery.ClaudeCodeLogin(claudeLoggedIn, "claude.ai", "max", false);
            }

            @Override
            public AgyNativeLogin.Result loginAgy(OAuthProviderFlow.Interaction interaction) {
                try {
                    interaction.authorizationUrl(
                            URI.create("https://accounts.google.com/o/oauth2/v2/auth?client_id=test"),
                            "Sign in with Google");
                    String code = interaction.prompt("Paste code:");
                    if (code == null || code.isBlank()) {
                        return new AgyNativeLogin.Result(130, null, "Cancelled");
                    }
                    return new AgyNativeLogin.Result(0, "alice@example.com", "Signed in as alice@example.com (code=" + code + ")");
                } catch (Exception e) {
                    return new AgyNativeLogin.Result(1, null, e.getMessage());
                }
            }
        };
    }

    @Test
    void statusListsProvidersWithoutExposingSecrets() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        store.putApiKey("openai", "work", "sk-super-secret-value-12345", true);

        ObjectNode status = WebAuthBridge.buildStatus(
                store,
                new OAuthProviderRegistry(),
                fakeProbes(false, null, true));

        assertTrue(status.path("ok").asBoolean());
        String serialized = MAPPER.writeValueAsString(status);
        assertFalse(serialized.contains("sk-super-secret-value-12345"), "Status JSON must never leak secrets");

        JsonNode agy = findProvider(status, "agy");
        assertFalse(agy.path("connected").asBoolean());
        assertTrue(agy.path("interactiveLogin").asBoolean());

        JsonNode claude = findProvider(status, "claude-code");
        assertTrue(claude.path("connected").asBoolean());

        JsonNode openai = findProvider(status, "openai");
        assertTrue(openai.path("connected").asBoolean());
        assertEquals("work", openai.path("activeAccount").asText());
        assertEquals(1, openai.path("credentials").size());
        assertEquals("work", openai.path("credentials").get(0).path("name").asText());
        assertTrue(openai.path("credentials").get(0).path("active").asBoolean());
        assertTrue(openai.path("clientRegistration").isMissingNode(),
                "OpenAI uses Codex's built-in public OAuth client id and must not show an app registration form");
    }

    @Test
    void actionsSaveSwitchAndRemoveCredentials() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        OAuthProviderRegistry registry = new OAuthProviderRegistry();

        ObjectNode save1 = WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"api-key\",\"provider\":\"openai\",\"credentialName\":\"work\",\"apiKey\":\"sk-1\",\"activate\":true}"),
                store, registry);
        assertTrue(save1.path("ok").asBoolean());

        ObjectNode save2 = WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"api-key\",\"provider\":\"openai\",\"credentialName\":\"personal\",\"apiKey\":\"sk-2\",\"activate\":false}"),
                store, registry);
        assertTrue(save2.path("ok").asBoolean());
        assertEquals("work", store.activeCredentialName("openai"));

        ObjectNode switched = WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"switch\",\"provider\":\"openai\",\"credentialName\":\"personal\"}"),
                store, registry);
        assertTrue(switched.path("ok").asBoolean());
        assertEquals("personal", store.activeCredentialName("openai"));

        ObjectNode removed = WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"logout\",\"provider\":\"openai\",\"credentialName\":\"personal\"}"),
                store, registry);
        assertTrue(removed.path("ok").asBoolean());
        assertTrue(removed.path("removed").asBoolean());
    }

    @Test
    void interactiveAgyLoginEmitsUrlPromptAndCompletesOnReply() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        String input = "{\"provider\":\"agy\"}\n"
                + "{\"type\":\"reply\",\"promptId\":\"1\",\"value\":\"4/0test-auth-code\"}\n";
        StringWriter output = new StringWriter();

        int exit = WebAuthBridge.runInteractiveLogin(
                new BufferedReader(new StringReader(input)),
                new PrintWriter(output, true),
                store,
                new OAuthProviderRegistry(),
                fakeProbes(false, null, false));

        assertEquals(0, exit);
        List<JsonNode> frames = output.toString().lines()
                .filter(line -> !line.isBlank())
                .map(line -> {
                    try { return MAPPER.readTree(line); }
                    catch (Exception e) { throw new RuntimeException(e); }
                })
                .toList();

        assertTrue(frames.stream().anyMatch(f -> "url".equals(f.path("type").asText())
                && f.path("url").asText().contains("accounts.google.com")));
        assertTrue(frames.stream().anyMatch(f -> "prompt".equals(f.path("type").asText())
                && "1".equals(f.path("promptId").asText())));
        JsonNode done = frames.get(frames.size() - 1);
        assertEquals("done", done.path("type").asText());
        assertTrue(done.path("ok").asBoolean());
        assertEquals("alice@example.com", done.path("account").asText());
    }

    @Test
    void statusAndActionsManageExternalIntegrationsWithoutLeakingSecrets() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        OAuthClientSettings clients = new OAuthClientSettings(tempDir.resolve("oauth-clients.json"));
        ObsidianVaultRegistry vaults = new ObsidianVaultRegistry(tempDir.resolve("obsidian-vaults.json"), store);
        OAuthProviderRegistry registry = new OAuthProviderRegistry();

        ObjectNode savedClient = WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"client-set\",\"provider\":\"reddit\",\"clientId\":\"reddit-app-id-123456\",\"clientSecret\":\"reddit-secret-xyz\"}"),
                store, registry, clients, vaults);
        assertTrue(savedClient.path("ok").asBoolean());

        ObjectNode savedErp = WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"erp-save\",\"sourceType\":\"ODATA\",\"name\":\"prod-odata\",\"serviceRoot\":\"https://erp.example.com/odata/v4\",\"username\":\"svc\",\"secret\":\"erp-pass-999\"}"),
                store, registry, clients, vaults);
        assertTrue(savedErp.path("ok").asBoolean());

        ObjectNode savedVault = WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"obsidian-save\",\"name\":\"notes\",\"vaultPath\":\"" + tempDir.toString().replace("\\", "\\\\") + "\",\"restApiUrl\":\"https://127.0.0.1:27124\",\"restApiToken\":\"obs-rest-secret-777\",\"enabled\":true,\"autoWatch\":true,\"syncIntervalMinutes\":10}"),
                store, registry, clients, vaults);
        assertTrue(savedVault.path("ok").asBoolean());

        ObjectNode savedDiscord = WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"api-key\",\"provider\":\"discord\",\"credentialName\":\"bot\",\"apiKey\":\"discord-bot-secret-888\",\"activate\":true}"),
                store, registry, clients, vaults);
        assertTrue(savedDiscord.path("ok").asBoolean());

        ObjectNode status = WebAuthBridge.buildStatus(store, registry, clients, vaults, fakeProbes(false, null, false));
        assertTrue(status.path("ok").asBoolean());

        String serialized = MAPPER.writeValueAsString(status);
        assertFalse(serialized.contains("reddit-secret-xyz"), "Must never leak OAuth clientSecret");
        assertFalse(serialized.contains("erp-pass-999"), "Must never leak ERP secret");
        assertFalse(serialized.contains("obs-rest-secret-777"), "Must never leak Obsidian REST token");
        assertFalse(serialized.contains("discord-bot-secret-888"), "Must never leak Discord token");

        JsonNode reddit = findProvider(status, "reddit");
        assertEquals("integration", reddit.path("category").asText());
        assertTrue(reddit.path("clientRegistration").path("configured").asBoolean());
        assertEquals("store", reddit.path("clientRegistration").path("source").asText());
        assertTrue(reddit.path("clientRegistration").path("hasClientSecret").asBoolean());
        assertEquals("http://127.0.0.1:1456/oauth/callback", reddit.path("clientRegistration").path("redirectUri").asText());

        JsonNode slack = findProvider(status, "slack");
        assertEquals("integration", slack.path("category").asText());
        assertTrue(slack.path("supportsApiKey").asBoolean());

        JsonNode discord = findProvider(status, "discord");
        assertEquals("integration", discord.path("category").asText());
        assertTrue(discord.path("connected").asBoolean());

        assertEquals(1, status.path("erpConnections").size());
        assertEquals("prod-odata", status.path("erpConnections").get(0).path("name").asText());
        assertTrue(status.path("erpSourceTypes").size() >= 11);

        assertEquals(1, status.path("obsidianVaults").size());
        assertEquals("notes", status.path("obsidianVaults").get(0).path("name").asText());
        assertTrue(status.path("obsidianVaults").get(0).path("hasRestApiToken").asBoolean());

        assertTrue(WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"client-remove\",\"provider\":\"reddit\"}"), store, registry, clients, vaults).path("removed").asBoolean());
        assertTrue(WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"erp-remove\",\"sourceType\":\"ODATA\",\"name\":\"prod-odata\"}"), store, registry, clients, vaults).path("removed").asBoolean());
        assertTrue(WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"obsidian-remove\",\"name\":\"notes\"}"), store, registry, clients, vaults).path("removed").asBoolean());
    }

    @Test
    void githubTokenIsATokenOnlyIntegrationLikeDiscordAndNeverLeaks() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        OAuthClientSettings clients = new OAuthClientSettings(tempDir.resolve("oauth-clients.json"));
        ObsidianVaultRegistry vaults = new ObsidianVaultRegistry(tempDir.resolve("obsidian-vaults.json"), store);
        OAuthProviderRegistry registry = new OAuthProviderRegistry();

        JsonNode before = findProvider(
                WebAuthBridge.buildStatus(store, registry, clients, vaults, fakeProbes(false, null, false)), "github");
        assertEquals("integration", before.path("category").asText());
        assertEquals("api-key", before.path("kind").asText());
        assertFalse(before.path("connected").asBoolean());
        assertTrue(before.path("supportsApiKey").asBoolean());
        assertTrue(before.path("apiKeyLabel").asText().contains("github_pat_"), before.toString());

        for (String name : List.of("personal", "work")) {
            ObjectNode saved = WebAuthBridge.handleAction(MAPPER.readTree(
                    "{\"action\":\"api-key\",\"provider\":\"github\",\"credentialName\":\"" + name
                            + "\",\"apiKey\":\"ghp_secret_" + name + "\",\"activate\":true}"),
                    store, registry, clients, vaults);
            assertTrue(saved.path("ok").asBoolean(), saved.toString());
        }

        ObjectNode status = WebAuthBridge.buildStatus(store, registry, clients, vaults, fakeProbes(false, null, false));
        String serialized = MAPPER.writeValueAsString(status);
        assertFalse(serialized.contains("ghp_secret_personal"), "Must never leak a GitHub token");
        assertFalse(serialized.contains("ghp_secret_work"), "Must never leak a GitHub token");
        JsonNode github = findProvider(status, "github");
        assertTrue(github.path("connected").asBoolean());
        assertEquals("work", github.path("activeAccount").asText());
        assertEquals(2, github.path("credentials").size());

        assertTrue(WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"switch\",\"provider\":\"github\",\"credentialName\":\"personal\"}"),
                store, registry, clients, vaults).path("ok").asBoolean());
        GitHubCredentials.Token token = GitHubCredentials.resolve(store, null, name -> null).orElseThrow();
        assertEquals("ghp_secret_personal", token.value());
        assertEquals("stored:personal", token.source());

        assertTrue(WebAuthBridge.handleAction(MAPPER.readTree(
                "{\"action\":\"logout\",\"provider\":\"github\",\"credentialName\":\"work\"}"),
                store, registry, clients, vaults).path("ok").asBoolean());
        assertEquals(1, store.list("github").size());
    }

    @Test
    void interactiveLoginPromptsForMissingClientRegistrationOverWebProtocol() throws Exception {
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try {
            CredentialStore store = new CredentialStore(tempDir.resolve(".kompile/auth.json"));
            OAuthClientSettings clients = OAuthClientSettings.create();
            // Provide clientId and clientSecret replies, then cancel when OAuth asks for the auth code
            String input = "{\"provider\":\"reddit\",\"manual\":true}\n"
                    + "{\"type\":\"reply\",\"promptId\":\"1\",\"value\":\"my-reddit-client-id\"}\n"
                    + "{\"type\":\"reply\",\"promptId\":\"2\",\"value\":\"my-reddit-client-secret\"}\n"
                    + "{\"type\":\"cancel\"}\n";
            StringWriter output = new StringWriter();

            int exit = WebAuthBridge.runInteractiveLogin(
                    new BufferedReader(new StringReader(input)),
                    new PrintWriter(output, true),
                    store,
                    new OAuthProviderRegistry(),
                    clients,
                    fakeProbes(false, null, false));

            assertEquals(130, exit, "Output was:\n" + output);
            List<JsonNode> frames = output.toString().lines()
                    .filter(line -> !line.isBlank())
                    .map(line -> {
                        try { return MAPPER.readTree(line); }
                        catch (Exception e) { throw new RuntimeException(e); }
                    })
                    .toList();

            assertTrue(frames.stream().anyMatch(f -> "prompt".equals(f.path("type").asText())
                    && !f.path("secret").asBoolean()
                    && f.path("message").asText().contains("Client ID")));
            assertTrue(frames.stream().anyMatch(f -> "prompt".equals(f.path("type").asText())
                    && f.path("secret").asBoolean()
                    && f.path("message").asText().contains("Client Secret")));

            OAuthClientSettings.ClientCredentials saved = clients.read("reddit");
            assertEquals("my-reddit-client-id", saved.clientId());
            assertEquals("my-reddit-client-secret", saved.clientSecret());
        } finally {
            if (previousHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previousHome);
            }
        }
    }

    @Test
    void buildStatusIsolatesSingleProviderProbeFailureWithoutBreakingOtherProviders() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("isolated-auth.json"));
        store.putApiKey("openai", "work", "sk-isolated-test", true);

        WebAuthBridge.NativeProbes failingAgyProbes = new WebAuthBridge.NativeProbes() {
            @Override
            public NativeCliAuth.AgyAccountState agyState() {
                throw new RuntimeException("agy binary crashed");
            }

            @Override
            public AgyNativeLogin.Accounts agyAccounts() {
                throw new RuntimeException("agy keyring unreadable");
            }

            @Override
            public LiveModelDiscovery.ClaudeCodeLogin claudeLogin() {
                return new LiveModelDiscovery.ClaudeCodeLogin(true, "claude.ai", "max", false);
            }

            @Override
            public AgyNativeLogin.Result loginAgy(OAuthProviderFlow.Interaction interaction) {
                return new AgyNativeLogin.Result(1, null, "unavailable");
            }
        };

        ObjectNode status = WebAuthBridge.buildStatus(
                store,
                new OAuthProviderRegistry(),
                failingAgyProbes);

        assertTrue(status.path("ok").asBoolean(), "One failing provider probe must never fail overall auth status");
        JsonNode agy = findProvider(status, "agy");
        assertFalse(agy.path("connected").asBoolean());
        assertTrue(agy.path("statusText").asText().contains("agy binary crashed"), agy.toString());
        assertEquals("agy binary crashed", agy.path("probeError").asText());

        // All other providers must still succeed normally.
        JsonNode claude = findProvider(status, "claude-code");
        assertTrue(claude.path("connected").asBoolean());
        JsonNode openai = findProvider(status, "openai");
        assertTrue(openai.path("connected").asBoolean());
        assertEquals("work", openai.path("activeAccount").asText());
    }

    @Test
    void buildStatusReportsThirdPartyHarnessesAndFlagsUninstalledAgy() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("harnesses-auth.json"));
        WebAuthBridge.NativeProbes probesWithHarnesses = new WebAuthBridge.NativeProbes() {
            @Override
            public NativeCliAuth.AgyAccountState agyState() {
                return new NativeCliAuth.AgyAccountState(false, null);
            }

            @Override
            public AgyNativeLogin.Accounts agyAccounts() {
                return null;
            }

            @Override
            public LiveModelDiscovery.ClaudeCodeLogin claudeLogin() {
                return new LiveModelDiscovery.ClaudeCodeLogin(false, null, null, false);
            }

            @Override
            public AgyNativeLogin.Result loginAgy(OAuthProviderFlow.Interaction interaction) {
                return new AgyNativeLogin.Result(1, null, "unavailable");
            }

            @Override
            public List<HarnessInstaller.HarnessStatus> harnesses() {
                return List.of(
                        new HarnessInstaller.HarnessStatus(
                                "agy-cli", "agy-cli", "Antigravity", "agy", "Google Antigravity CLI",
                                false, false, "not-installed", null, "/home/u/.kompile/harnesses/agy-cli",
                                0L, "", "curl -fsSL https://antigravity.google/cli/install.sh | bash",
                                "curl -fsSL https://antigravity.google/cli/install.sh | bash",
                                "kompile auth login agy", true, false, false),
                        new HarnessInstaller.HarnessStatus(
                                "gemini-cli", "gemini-cli", "Gemini", "gemini", "Google Gemini CLI",
                                true, true, "kompile-managed", "/home/u/.kompile/harnesses/gemini-cli/bin/gemini",
                                "/home/u/.kompile/harnesses/gemini-cli", 8192L, "0.5.0",
                                "npm install -g @google/gemini-cli", "npm install -g @google/gemini-cli@latest",
                                "gemini", true, true, true));
            }
        };

        ObjectNode status = WebAuthBridge.buildStatus(store, new OAuthProviderRegistry(), probesWithHarnesses);
        assertTrue(status.path("ok").asBoolean());
        assertFalse(status.path("managedHarnessesRoot").asText("").isBlank());
        assertEquals(2, status.path("harnesses").size());
        assertEquals("not-installed", status.path("harnesses").get(0).path("installLocation").asText());
        assertTrue(status.path("harnesses").get(1).path("managedByKompile").asBoolean());
        assertEquals(8192L, status.path("harnesses").get(1).path("sizeBytes").asLong());

        JsonNode agy = findProvider(status, "agy");
        assertEquals("agy", agy.path("harnessCommand").asText());
        assertFalse(agy.path("harnessInstalled").asBoolean());
        assertTrue(agy.path("statusText").asText().contains("not installed"), agy.toString());

        ObjectNode badInstall = WebAuthBridge.handleAction(
                MAPPER.readTree("{\"action\":\"harness-install\",\"harness\":\"no-such-harness\"}"),
                store, new OAuthProviderRegistry());
        assertFalse(badInstall.path("ok").asBoolean());
        ObjectNode badUpdate = WebAuthBridge.handleAction(
                MAPPER.readTree("{\"action\":\"harness-update\",\"harness\":\"no-such-harness\"}"),
                store, new OAuthProviderRegistry());
        assertFalse(badUpdate.path("ok").asBoolean());

        String previousPaths = System.getProperty(ExternalVendorPathsStore.PATH_PROPERTY);
        try {
            Path pathsFile = tempDir.resolve("vendor-paths.json");
            System.setProperty(ExternalVendorPathsStore.PATH_PROPERTY, pathsFile.toString());

            ObjectNode savedPaths = WebAuthBridge.handleAction(
                    MAPPER.readTree("{\"action\":\"vendor-paths-save\",\"vendor\":\"claude\",\"dataDir\":\"/custom/.claude\",\"binaryPath\":\"/custom/bin/claude\"}"),
                    store, new OAuthProviderRegistry());
            assertTrue(savedPaths.path("ok").asBoolean(), savedPaths.toString());
            assertEquals("claude-code", savedPaths.path("vendor").asText());
            assertEquals("/custom/.claude", savedPaths.path("dataDir").asText());
            assertEquals("/custom/bin/claude", savedPaths.path("binaryPath").asText());

            ObjectNode resetPaths = WebAuthBridge.handleAction(
                    MAPPER.readTree("{\"action\":\"vendor-paths-save\",\"vendor\":\"claude-code\",\"reset\":true}"),
                    store, new OAuthProviderRegistry());
            assertTrue(resetPaths.path("ok").asBoolean(), resetPaths.toString());
            assertTrue(new ExternalVendorPathsStore(pathsFile).get("claude-code").isEmpty());
        } finally {
            if (previousPaths == null) {
                System.clearProperty(ExternalVendorPathsStore.PATH_PROPERTY);
            } else {
                System.setProperty(ExternalVendorPathsStore.PATH_PROPERTY, previousPaths);
            }
        }
    }

    @Test
    void buildStatusReportsSharedChannelCredentialsForSlackDiscordAndEmail() throws Exception {
        ChannelSecretCipher cipher = new ChannelSecretCipher(tempDir, null);
        ChannelConnectionStore channelStore = new ChannelConnectionStore(
                tempDir.resolve("kclaw").resolve("channel-connections.json"), JsonUtils.standardMapper());
        Instant now = Instant.now();
        channelStore.save(new StoredChannelConnection(
                UUID.randomUUID(), "slack", "slack", ChannelChatEngine.KOMPILE_CLI,
                "coder", null, true, Map.of(),
                Map.of("botToken", cipher.encrypt("xoxb-shared")), now, now));
        channelStore.save(new StoredChannelConnection(
                UUID.randomUUID(), "discord", "discord", ChannelChatEngine.KOMPILE_CLI,
                "coder", null, true, Map.of(),
                Map.of("botToken", cipher.encrypt("disc-shared")), now, now));
        channelStore.save(new StoredChannelConnection(
                UUID.randomUUID(), "email", "email", ChannelChatEngine.KOMPILE_CLI,
                "coder", null, true, Map.of("username", "ops@example.com"),
                Map.of("password", cipher.encrypt("mail-shared")), now, now));

        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        ObjectNode status = WebAuthBridge.buildStatus(
                store,
                new OAuthProviderRegistry(),
                new OAuthClientSettings(tempDir.resolve("config").resolve("oauth-clients.json")),
                new ObsidianVaultRegistry(tempDir.resolve("config").resolve("obsidian.json"), store),
                fakeProbes(false, null, false));

        for (String id : List.of("slack", "discord", "email")) {
            JsonNode provider = findProvider(status, id);
            assertTrue(provider.path("connected").asBoolean(), id + " should be connected via shared channel");
            assertEquals("channel:" + id, provider.path("activeAccount").asText());
            assertEquals("channel", provider.path("credentials").get(0).path("type").asText());
            assertTrue(provider.path("statusText").asText().contains("Shared from Channel"));
        }

        ObjectNode logoutShared = WebAuthBridge.handleAction(
                MAPPER.readTree("{\"action\":\"logout\",\"provider\":\"slack\",\"credentialName\":\"channel:slack\"}"),
                store, new OAuthProviderRegistry());
        assertTrue(logoutShared.path("ok").asBoolean());
        assertFalse(logoutShared.path("removed").asBoolean());
        assertTrue(logoutShared.path("message").asText().contains("Channels"));
    }

    private static JsonNode findProvider(ObjectNode status, String id) {
        for (JsonNode p : status.path("providers")) {
            if (id.equals(p.path("id").asText())) return p;
        }
        throw new AssertionError("Missing provider " + id);
    }

    @Test
    void persistentWorkerLoopServesPingStatusActionAndShutdown() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("worker-auth.json"));
        String input = "{\"id\":\"r1\",\"op\":\"ping\"}\n"
                + "{\"id\":\"r2\",\"op\":\"action\",\"request\":{\"action\":\"api-key\",\"provider\":\"openai\",\"credentialName\":\"work\",\"apiKey\":\"sk-worker-1\",\"activate\":true}}\n"
                + "{\"id\":\"r3\",\"op\":\"status\"}\n"
                + "{\"id\":\"r4\",\"op\":\"shutdown\"}\n";
        StringWriter output = new StringWriter();

        int exit = WebAuthBridge.runWorkerLoop(
                new BufferedReader(new StringReader(input)),
                new PrintWriter(output, true),
                store,
                new OAuthProviderRegistry(),
                fakeProbes(false, null, true));

        assertEquals(0, exit);
        List<JsonNode> frames = output.toString().lines()
                .filter(line -> !line.isBlank())
                .map(line -> {
                    try { return MAPPER.readTree(line); }
                    catch (Exception e) { throw new RuntimeException(e); }
                })
                .toList();

        assertEquals("ready", frames.get(0).path("type").asText());
        assertEquals("pong", frames.get(1).path("type").asText());
        assertEquals("r1", frames.get(1).path("id").asText());
        assertTrue(frames.get(2).path("ok").asBoolean());
        assertEquals("r2", frames.get(2).path("id").asText());
        assertTrue(frames.get(3).path("ok").asBoolean());
        assertEquals("r3", frames.get(3).path("id").asText());
        assertEquals("work", findProvider((ObjectNode) frames.get(3).path("response"), "openai").path("activeAccount").asText());
        assertEquals("bye", frames.get(4).path("type").asText());
    }

    @Test
    void persistentWorkerLoopHandlesCliSubcommandAndRejectsDisallowedRoots() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("worker-cli-auth.json"));
        String input = "{\"id\":\"c1\",\"op\":\"cli\",\"request\":{\"args\":[\"chat\",\"--help\"]}}\n"
                + "{\"id\":\"c2\",\"op\":\"cli\",\"request\":{\"args\":[]}}\n"
                + "{\"id\":\"c3\",\"op\":\"cli\",\"request\":{\"args\":[\"processes\",\"--help\"]}}\n"
                + "{\"id\":\"c4\",\"op\":\"shutdown\"}\n";
        StringWriter output = new StringWriter();

        int exit = WebAuthBridge.runWorkerLoop(
                new BufferedReader(new StringReader(input)),
                new PrintWriter(output, true),
                store,
                new OAuthProviderRegistry(),
                fakeProbes(false, null, true));

        assertEquals(0, exit);
        List<JsonNode> frames = output.toString().lines()
                .filter(line -> !line.isBlank())
                .map(line -> {
                    try { return MAPPER.readTree(line); }
                    catch (Exception e) { throw new RuntimeException(e); }
                })
                .toList();

        assertEquals("ready", frames.get(0).path("type").asText());
        // c1: disallowed root command is rejected
        assertEquals("c1", frames.get(1).path("id").asText());
        assertFalse(frames.get(1).path("ok").asBoolean());
        assertTrue(frames.get(1).path("response").path("error").asText().contains("not allowed"), frames.get(1).toString());
        // c2: empty args rejected
        assertEquals("c2", frames.get(2).path("id").asText());
        assertFalse(frames.get(2).path("ok").asBoolean());
        // c3: allowlisted root runs in-process without corrupting NDJSON framing
        assertEquals("c3", frames.get(3).path("id").asText());
        assertTrue(frames.get(3).path("ok").asBoolean(), frames.get(3).toString());
        assertEquals(0, frames.get(3).path("response").path("exitCode").asInt());
        assertTrue(frames.get(3).path("response").path("stdout").asText().contains("processes"), frames.get(3).toString());
        assertEquals("bye", frames.get(4).path("type").asText());
    }

    @Test
    void buildStatusSurfacesAntigravityDesktopAndDiscoveredAccountWithoutCli() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("agy-desktop-auth.json"));
        String winDesktopExe = "C:\\Users\\adam\\AppData\\Local\\Programs\\Antigravity\\Antigravity.exe";
        WebAuthBridge.NativeProbes probes = new WebAuthBridge.NativeProbes() {
            @Override
            public NativeCliAuth.AgyAccountState agyState() {
                return new NativeCliAuth.AgyAccountState(false, null);
            }

            @Override
            public AgyNativeLogin.Accounts agyAccounts() {
                return new AgyNativeLogin.Accounts("winuser@example.com", List.of());
            }

            @Override
            public LiveModelDiscovery.ClaudeCodeLogin claudeLogin() {
                return new LiveModelDiscovery.ClaudeCodeLogin(false, null, null, false);
            }

            @Override
            public AgyNativeLogin.Result loginAgy(OAuthProviderFlow.Interaction interaction) {
                return new AgyNativeLogin.Result(1, null, "unavailable");
            }

            @Override
            public List<HarnessInstaller.HarnessStatus> harnesses() {
                return List.of(
                        new HarnessInstaller.HarnessStatus(
                                "agy-cli", "agy-cli", "Antigravity", "agy", "Google Antigravity CLI",
                                false, false, "desktop-app", null, "/home/u/.kompile/harnesses/agy-cli",
                                0L, "desktop 2.38.0", "curl -fsSL https://antigravity.google/cli/install.sh | bash",
                                "curl -fsSL https://antigravity.google/cli/install.sh | bash",
                                "kompile auth login agy", true, false, false,
                                winDesktopExe));
            }
        };

        ObjectNode status = WebAuthBridge.buildStatus(store, new OAuthProviderRegistry(), probes);
        JsonNode agy = findProvider(status, "agy");
        assertTrue(agy.path("desktopInstalled").asBoolean(), agy.toString());
        assertEquals(winDesktopExe, agy.path("desktopAppPath").asText());
        assertEquals("winuser@example.com", agy.path("activeAccount").asText());
        assertEquals(1, agy.path("knownAccounts").size());
        assertEquals("winuser@example.com", agy.path("knownAccounts").get(0).asText());
        assertTrue(agy.path("statusText").asText().contains("Antigravity Desktop detected (winuser@example.com)"),
                agy.toString());
    }
}
