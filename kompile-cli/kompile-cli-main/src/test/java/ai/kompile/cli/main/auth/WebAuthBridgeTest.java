package ai.kompile.cli.main.auth;

import ai.kompile.cli.main.auth.oauth.OAuthClientSettings;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.auth.source.ObsidianVaultRegistry;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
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
import java.util.List;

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

    private static JsonNode findProvider(ObjectNode status, String id) {
        for (JsonNode p : status.path("providers")) {
            if (id.equals(p.path("id").asText())) return p;
        }
        throw new AssertionError("Missing provider " + id);
    }
}
