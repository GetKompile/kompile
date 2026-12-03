package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.SessionModelLadder.ModelRung;
import ai.kompile.cli.main.chat.testing.SubagentTestLogins;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Subagents bill their own configured login and never borrow the parent chat's. */
@TemporaryUserHome
class SubagentRoutesTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    private static ChatConfig parentOnApiKey() {
        ChatConfig parent = new ChatConfig("openai", "parent-inline-key", "gpt-5", null);
        parent.setAuthenticationMethod("api-key");
        return parent;
    }

    @Test
    void routesRoundTripAndKeepTheOtherKeysInTheFile() throws Exception {
        Path file = tempDir.resolve("subagent-config.json");
        Files.writeString(file, "{\"maxConcurrent\": 3, \"defaultTokenBudget\": 1000}");
        SubagentRoutes.none()
                .withDefault(new ModelRung("openai", "gpt-5", "work", null, null, "oauth"))
                .withRole("Reviewer", new ModelRung("anthropic", null, null, null, null, "native"))
                .save(file);

        SubagentRoutes loaded = SubagentRoutes.load(file);
        assertEquals("work", loaded.defaultRoute().credentialName());
        assertEquals("anthropic", loaded.routeFor("reviewer").provider());
        assertEquals("openai", loaded.routeFor("explore").provider(), "an unconfigured role uses the default route");
        var root = JSON.readTree(file.toFile());
        assertEquals(3, root.get("maxConcurrent").asInt());
        assertEquals(1000, root.get("defaultTokenBudget").asLong());
        assertEquals(1000, SubagentHarnessConfig.load(file).defaultTokenBudget());
    }

    @Test
    void malformedRoutesFailInsteadOfGuessingALogin() throws Exception {
        Path file = tempDir.resolve("subagent-config.json");
        Files.writeString(file, "{\"routes\": {\"default\": {\"credentialName\": 7}}}");
        assertThrows(IOException.class, () -> SubagentRoutes.load(file));
    }

    @Test
    void aChildNeverInheritsTheParentsKeyAndIsRefusedWithoutItsOwnCredential() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> SubagentChatConfig.forSubagent(parentOnApiKey(), null, null, null, null, null, null));
        assertTrue(refused.getMessage().contains("never borrows the parent chat's login"), refused.getMessage());
        assertTrue(refused.getMessage().contains("credential=<name>"), refused.getMessage());
    }

    @Test
    void aConfiguredRouteBillsItsOwnStoredCredentialNotTheParentsKey() throws Exception {
        SubagentTestLogins.install("openai");
        ChatConfig child = SubagentChatConfig.forSubagent(parentOnApiKey(),
                SubagentRoutes.load().routeFor("general"), null, null, null, null, null);
        assertEquals(SubagentTestLogins.NAME, child.getCredentialName());
        assertEquals(SubagentTestLogins.KEY, child.resolveRequestAuth().token());
        // A dispatch credential wins over the route's.
        CredentialStore.create().putApiKey("openai", "dispatch-pick", "dispatch-key", false);
        ChatConfig picked = SubagentChatConfig.forSubagent(parentOnApiKey(),
                SubagentRoutes.load().routeFor("general"), null, null, null, null, "dispatch-pick");
        assertEquals("dispatch-key", picked.resolveRequestAuth().token());
    }

    @Test
    void aNamedCredentialThatIsNotStoredFailsClosedAtLaunch() {
        assertThrows(RuntimeException.class, () -> SubagentChatConfig.forSubagent(parentOnApiKey(), null,
                null, null, null, null, "missing-account"));
    }

    @Test
    void vendorCliLoginsAndKeylessRoutesNeedNoKompileCredential() {
        ChatConfig claude = SubagentChatConfig.forSubagent(parentOnApiKey(),
                new ModelRung("anthropic", null, null, null, null, "native"), null, null, null, null, null);
        assertTrue(claude.isClaudeCliNative());
        assertFalse(claude.usesKompileCredential());

        ChatConfig keyless = SubagentChatConfig.forSubagent(parentOnApiKey(),
                new ModelRung(null, null, null, null, null, "none"), null, null, null, null, null);
        assertEquals("openai", keyless.getProvider());
        assertNull(keyless.getCredentialName());
        assertNull(keyless.getApiKey(), "the parent's inline key never reaches the child");
    }

    @Test
    void anOpenCodeWorkerThatNamesNoLoginBillsTheKeyKompileHoldsForOpenCode() throws Exception {
        String model = "opencode-go/glm-5.3-flash";
        ChatConfig ownLogin = SubagentChatConfig.forSubagent(parentOnApiKey(), null, "opencode", model, null, null, null);
        assertFalse(ownLogin.usesKompileCredential(), "with no stored key the worker runs on OpenCode's own login");

        CredentialStore.create().putApiKey("opencode", "go", "stored-go-key", true);
        ChatConfig worker = SubagentChatConfig.forSubagent(parentOnApiKey(), null, "opencode", model, null, null, null);
        assertEquals("api-key", worker.getAuthenticationMethod());
        assertEquals("go", worker.getCredentialName());
        assertEquals("stored-go-key", worker.resolveRequestAuth().token());

        ChatConfig explicit = SubagentChatConfig.forSubagent(parentOnApiKey(), null, "opencode", model, null, "native", null);
        assertEquals("native", explicit.getAuthenticationMethod(), "an explicit native login is kept");
        assertFalse(explicit.usesKompileCredential());
    }

    @Test
    void aDispatchOntoAnotherProviderDropsTheConfiguredRoutesLogin() {
        ModelRung route = new ModelRung("openai", "gpt-5", "work", null, null, "api-key");
        ChatConfig child = SubagentChatConfig.forSubagent(parentOnApiKey(), route,
                "anthropic", null, null, "native", null);
        assertEquals("anthropic", child.getProvider());
        assertNull(child.getCredentialName());
        // anthropic's default oauth route with no named setup token is Claude Code's own login, never
        // the default stored setup token (which would be the parent's).
        ChatConfig claude = SubagentChatConfig.forSubagent(parentOnApiKey(), route, "anthropic", null, null, null, null);
        assertEquals("native", claude.getAuthenticationMethod());
        assertFalse(claude.usesKompileCredential());
        assertNull(claude.resolveClaudeCodeToken());
    }

    /** agy's own sign-in record, as agy writes it to every log ({@code user.home} is temporary here). */
    private static void agySignedIn(String authMethod) throws IOException {
        Path logs = Path.of(System.getProperty("user.home"), ".gemini", "antigravity-cli", "log");
        Files.createDirectories(logs);
        Files.writeString(logs.resolve("cli-20261127_065248.log"),
                "I1127 server_oauth.go:221] applyAuthResult: email=person@example.com, authMethod="
                        + authMethod + ", quotaProject=\n");
    }

    @Test
    void aGeminiSubagentOnAgysPersonalSignInIsRefused() throws Exception {
        agySignedIn("consumer");
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> SubagentChatConfig.forSubagent(parentOnApiKey(),
                        new ModelRung("gemini", null, null, null, null, "native"), null, null, null, null, null));
        assertTrue(refused.getMessage().startsWith("A Kompile subagent cannot run on agy's personal Google sign-in"),
                refused.getMessage());

        agySignedIn("gcp");
        ChatConfig business = SubagentChatConfig.forSubagent(parentOnApiKey(),
                new ModelRung("gemini", null, null, null, null, "native"), null, null, null, null, null);
        assertTrue(business.isAgyCliNative(), "a business sign-in may run subagents");
    }

    @Test
    void aGeminiSubagentOnAStoredApiKeyIsAllowedEvenWhenAgyIsSignedInPersonally() throws Exception {
        agySignedIn("consumer");
        CredentialStore.create().putApiKey("gemini", "studio", "AIza-subagent-test", false);
        ChatConfig keyed = SubagentChatConfig.forSubagent(parentOnApiKey(),
                new ModelRung("gemini", null, "studio", null, null, "oauth"), null, null, null, null, null);
        assertTrue(keyed.isAgyCliNative());
        assertEquals("AIza-subagent-test", keyed.resolveAgyLogin().geminiApiKey());
    }

    @Test
    void kompilesCodeAssistLoopNeedsAGoogleCloudProjectForASubagent() {
        ChatConfig codeAssist = new ChatConfig(ChatConfig.GEMINI_CODE_ASSIST, null, "gemini-3.8-flash", null);
        codeAssist.setAuthenticationMethod("oauth");
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> SubagentChatConfig.refusePersonalGoogleLogin(codeAssist));
        assertTrue(refused.getMessage().contains("GOOGLE_CLOUD_PROJECT"), refused.getMessage());
    }
}
