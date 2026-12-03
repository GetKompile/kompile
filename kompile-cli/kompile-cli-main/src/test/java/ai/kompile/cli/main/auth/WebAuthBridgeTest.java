package ai.kompile.cli.main.auth;

import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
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

    private static JsonNode findProvider(ObjectNode status, String id) {
        for (JsonNode p : status.path("providers")) {
            if (id.equals(p.path("id").asText())) return p;
        }
        throw new AssertionError("Missing provider " + id);
    }
}
