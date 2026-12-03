package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.oauth.ClaudeCodeOAuthFlow;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@TemporaryUserHome
class ClaudeTokenAccountsTest {
    private static final String WORK = "sk-ant-oat01-work0000000000000000000000";
    private static final String HOME = "sk-ant-oat01-home0000000000000000000000";

    @BeforeEach
    void forgetOtherTestsTokens() {
        ClaudeTokenAccounts.clear();
    }

    private static ManagedCredential setupToken(String token) {
        return ManagedCredential.oauth(token, "", System.currentTimeMillis() + 86_400_000L,
                Map.of("tokenKind", "setup-token"));
    }

    @Test
    void aSetupTokensAccountIsRecordedOnItsOwnCredentialAndSurvivesTheProcess() throws Exception {
        CredentialStore store = CredentialStore.create();
        store.put(ClaudeCodeOAuthFlow.PROVIDER_ID, "work", setupToken(WORK), true);
        store.put(ClaudeCodeOAuthFlow.PROVIDER_ID, "home", setupToken(HOME), false);
        assertNull(ClaudeTokenAccounts.of(WORK), "nothing recorded yet");

        ClaudeTokenAccounts.learn(WORK, "claude:work");
        assertEquals("claude:work", ClaudeTokenAccounts.of(WORK));
        assertNull(ClaudeTokenAccounts.of(HOME), "only the token that ran is recorded");

        ClaudeTokenAccounts.clear();  // another process reads it from the store
        assertEquals("claude:work", ClaudeTokenAccounts.of(WORK));
        ManagedCredential stored = store.read(ClaudeCodeOAuthFlow.PROVIDER_ID, "work");
        assertEquals(WORK, stored.getAccess(), "the token itself is unchanged");
        assertEquals("setup-token", stored.getMetadata("tokenKind"), "existing metadata is kept");
        assertEquals("claude:work", stored.getMetadata(ClaudeTokenAccounts.METADATA));

        ClaudeTokenAccounts.learn("sk-ant-oat01-unknown000000000000000000", "claude:x");
        assertNull(ClaudeTokenAccounts.of(null));
    }
}
