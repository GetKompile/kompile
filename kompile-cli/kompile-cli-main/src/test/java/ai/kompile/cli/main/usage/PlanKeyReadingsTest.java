package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class PlanKeyReadingsTest {
    private static final Instant NOW = Instant.parse("2026-11-24T03:00:00Z");
    @TempDir Path temp;
    private ChatPinnedAccounts pins;
    private String zai;
    private String anthropic;
    private String openCodeOwn;

    @BeforeEach
    void setUp() throws Exception {
        PlanKeyReadings.forget();
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Files.writeString(conversations.resolve("chat-1.chat-config.json"), "{\"provider\":\"anthropic\","
                + "\"authenticationMethod\":\"native\",\"authenticationScope\":\"session\","
                + "\"credentialNames\":{\"zai\":\"session-z\",\"anthropic\":\"session-a\"}}");
        CredentialStore store = new CredentialStore(temp.resolve("auth.json"));
        store.putApiKey("zai", "session-z", "zai-plan-key", false);
        store.putApiKey("anthropic", "session-a", "sk-ant-key", false);
        Path openCodeAuth = Files.writeString(temp.resolve("opencode-auth.json"),
                "{\"opencode-go\":{\"type\":\"api\",\"key\":\"ocg-own\"}}");
        pins = new ChatPinnedAccounts(conversations, () -> store, () -> openCodeAuth);
        zai = pins.resolve(entry("zai", "glm-5.3", null)).account();
        anthropic = pins.resolve(entry("anthropic", "claude-opus-5-5", null)).account();
        openCodeOwn = pins.resolve(entry("opencode", "opencode-go/qwen4-max", null)).account();
    }

    private static Entry entry(String provider, String model, String account) {
        return new Entry(NOW.minusSeconds(86_400), "chat-1", "/work/alpha", null, provider, model, 2, 8, 0, 0, null, 0,
                account == null ? null : new Detail(0, 0, "kompile", null, null, null, null, null, null).withAccount(account));
    }

    private static QuotaReading window(String account) {
        return new QuotaReading(NOW, "zai", "route:z", account, "pro",
                List.of(new QuotaReading.Window("5-hour window", 12, NOW.plusSeconds(3_600))));
    }

    @Test
    void anUnreadPlanKeyIsReadOnceThroughTheCredentialItsChatPins() {
        List<ChatConfig> asked = new ArrayList<>();
        Function<ChatConfig, QuotaReading> reader = config -> {
            asked.add(config);
            return window(zai);
        };
        List<Entry> shown = List.of(entry("zai", "glm-5.3", zai), entry("zai", "glm-5.3", zai),
                entry("anthropic", "claude-opus-5-5", anthropic), entry("opencode", "opencode-go/qwen4-max", openCodeOwn));

        assertEquals(1, PlanKeyReadings.readUnread(shown, List.of(), pins, reader, NOW));
        assertEquals(1, asked.size(), "one lookup per key; an Anthropic API key has no allowance, and OpenCode's own"
                + " login is a key Kompile does not send");
        ChatConfig config = asked.get(0);
        assertEquals("zai", config.getProvider());
        assertEquals("api-key", config.getAuthenticationMethod());
        assertEquals("session-z", config.getCredentialName(), "exactly the credential the chat ran on");

        assertEquals(0, PlanKeyReadings.readUnread(shown, List.of(window(zai)), pins, reader, NOW));
        assertEquals(1, asked.size(), "a key with a reading is not asked again");
    }

    @Test
    void aReadingTheLookupJustTookIsInAReportThatEndsNow() {
        // The report fixed its end when it started; the lookup's reading lands after it.
        Instant started = Instant.now().minusSeconds(30);
        Instant end = started.plusSeconds(1);
        ClaudeAccountBackfill backfill = new ClaudeAccountBackfill(temp.resolve("conversations"), temp.resolve("claude"), pins);
        List<Entry> shown = List.of(entry("zai", "glm-5.3", zai));

        Path openJournal = temp.resolve("open-readings.jsonl");
        assertEquals(1, UsageCostCommand.readings(openJournal, started.minusSeconds(3_600), end, true, shown, backfill,
                lookup(openJournal)).size(), "a range that ends now shows the reading just taken");

        PlanKeyReadings.forget();
        Path pastJournal = temp.resolve("past-readings.jsonl");
        assertEquals(0, UsageCostCommand.readings(pastJournal, started.minusSeconds(3_600), end, false, shown, backfill,
                lookup(pastJournal)).size(), "an explicit end keeps its range");
    }

    /** A lookup that journals a reading of the Z.AI key taken now, as {@link QuotaSampler#readNow} does. */
    private Function<ChatConfig, QuotaReading> lookup(Path journal) {
        return config -> {
            QuotaReading taken = new QuotaReading(Instant.now(), "zai", "route:z", zai, "pro",
                    List.of(new QuotaReading.Window("5-hour window", 12, null)));
            try {
                QuotaReadingJournal.append(journal, taken);
            } catch (IOException failed) {
                throw new UncheckedIOException(failed);
            }
            return taken;
        };
    }

    @Test
    void aKeyThatReportedNoWindowIsNotAskedAgainUntilTheRetryPasses() {
        int[] asked = {0};
        Function<ChatConfig, QuotaReading> none = config -> {
            asked[0]++;
            return null;
        };
        List<Entry> shown = List.of(entry("zai", "glm-5.3", zai));

        assertEquals(0, PlanKeyReadings.readUnread(shown, List.of(), pins, none, NOW));
        assertEquals(0, PlanKeyReadings.readUnread(shown, List.of(), pins, none, NOW.plusSeconds(60)));
        assertEquals(1, asked[0]);
        PlanKeyReadings.readUnread(shown, List.of(), pins, none, NOW.plus(PlanKeyReadings.RETRY));
        assertEquals(2, asked[0]);
        assertTrue(UsageAccounts.isPlanKey(zai) && !UsageAccounts.isPlanKey(anthropic));
    }
}
