package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.usage.ClaudeAccountBackfill.Miss;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@TemporaryUserHome
class ChatPinnedAccountsTest {
    @TempDir Path temp;
    private Path conversations;
    private CredentialStore store;

    @BeforeEach
    void setUp() throws IOException {
        conversations = Files.createDirectories(temp.resolve("conversations"));
        store = new CredentialStore(temp.resolve("auth.json"));
    }

    private static Entry entry(String chat, String provider, String model) {
        return new Entry(Instant.parse("2026-11-19T10:00:00Z"), chat, "/work/alpha", null, provider, model,
                2, 8, 0, 0, null, 0, null);
    }

    private void saved(String chat, String scope, String pins) throws IOException {
        Files.writeString(conversations.resolve(chat + ".chat-config.json"), "{\"provider\":\"anthropic\","
                + "\"authenticationMethod\":\"native\",\"authenticationScope\":\"" + scope + "\","
                + "\"credentialNames\":{" + pins + "}}");
    }

    private ChatPinnedAccounts pins(Path openCodeAuth) {
        return new ChatPinnedAccounts(conversations, () -> store, () -> openCodeAuth);
    }

    @Test
    void aRequestTakesTheKeyItsChatPinsForItsProviderKeyedAsLiveAttributionKeysIt() throws Exception {
        store.putApiKey("anthropic", "session-a", "sk-ant-test-a", false);
        store.putApiKey("zai", "session-z", "zai-test-z", false);
        store.putApiKey("opencode", "session-o", "oc-test-o", false);
        saved("chat-1", "session", "\"anthropic\":\"session-a\",\"zai\":\"session-z\",\"opencode\":\"session-o\"");
        ChatPinnedAccounts pins = pins(null);

        assertEquals(UsageAccounts.apiKey("anthropic", "sk-ant-test-a"),
                pins.resolve(entry("chat-1", "anthropic", "claude-opus-5-5")).account());
        assertEquals(UsageAccounts.apiKey("zai", "zai-test-z"), pins.resolve(entry("chat-1", "zai", "glm-5.3")).account());
        assertEquals(UsageAccounts.apiKey("opencode-go", "oc-test-o"),
                pins.resolve(entry("chat-1", "opencode", "opencode-go/qwen4-max")).account(),
                "an opencode-go/ model draws from the Go allowance, keyed as the live route keys it");
        assertEquals(UsageAccounts.apiKey("opencode", "oc-test-o"),
                pins.resolve(entry("chat-1", "opencode", "opencode/big-model")).account());
    }

    @Test
    void openCodeWithNoPinRanOnItsOwnLoginsKey() throws Exception {
        saved("chat-2", "session", "\"zai\":\"session-z\"");
        Path auth = Files.writeString(temp.resolve("opencode-auth.json"),
                "{\"opencode-go\":{\"type\":\"api\",\"key\":\"ocg-own\"}}");

        assertEquals(UsageAccounts.apiKey("opencode-go", "ocg-own"),
                pins(auth).resolve(entry("chat-2", "opencode", "opencode-go/qwen4-max")).account());
        assertEquals(Miss.NO_PIN, pins(null).resolve(entry("chat-2", "opencode", "opencode-go/qwen4-max")).miss(),
                "no own login either: nothing names the key");
    }

    @Test
    void whatCannotNameAnAccountSaysWhy() throws Exception {
        saved("chat-3", "session", "\"zai\":\"session-gone\"");
        store.putApiKey("zai", "session-z", "zai-test-z", false);
        saved("chat-4", "global", "\"zai\":\"session-z\"");
        ChatPinnedAccounts pins = pins(null);

        assertEquals(Miss.PIN_GONE, pins.resolve(entry("chat-3", "zai", "glm-5.3")).miss());
        assertEquals(Miss.NO_PIN, pins.resolve(entry("chat-3", "openrouter", "some/model")).miss());
        assertEquals(Miss.NO_PIN, pins.resolve(entry("chat-4", "zai", "glm-5.3")).miss(),
                "a global-scope chat ran on whichever login was active then");
        assertEquals(Miss.NO_SAVED_ROUTE, pins.resolve(entry("chat-none", "zai", "glm-5.3")).miss());
        assertNull(pins.resolve(entry("chat-none", "zai", "glm-5.3")).account());
    }
}
