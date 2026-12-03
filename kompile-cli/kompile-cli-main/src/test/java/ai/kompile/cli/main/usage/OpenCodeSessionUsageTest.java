package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class OpenCodeSessionUsageTest {
    private static final Instant FROM = Instant.parse("2026-11-20T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-11-21T00:00:00Z");

    @TempDir Path root;

    private static Entry journaled(Instant at, String model, long input, long cacheRead) {
        return new Entry(at, "chat-1", "/work/alpha", null, "opencode", model, input, 50, cacheRead, 0, null, 0,
                Detail.of(0, 0, Detail.SOURCE_KOMPILE));
    }

    private static String data(String provider, String model, long completedMs, long input, long cacheRead) {
        return "{\"role\":\"assistant\",\"providerID\":\"" + provider + "\",\"modelID\":\"" + model + "\","
                + "\"cost\":0.01,\"tokens\":{\"input\":" + input + ",\"output\":50,\"reasoning\":5,"
                + "\"cache\":{\"read\":" + cacheRead + ",\"write\":0}},\"time\":{\"created\":" + (completedMs - 9000)
                + ",\"completed\":" + completedMs + "}}";
    }

    private Path database() throws Exception {
        Path db = root.resolve("opencode.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE session (id TEXT PRIMARY KEY, title TEXT, directory TEXT)");
            statement.execute("CREATE TABLE message (id TEXT PRIMARY KEY, session_id TEXT, time_created INTEGER, data TEXT)");
            statement.execute("INSERT INTO session VALUES ('ses_k', 'kompile-chat', '/work/alpha'),"
                    + " ('ses_own', 'Fix the parser', '/work/alpha'), ('ses_other', 'Elsewhere', '/work/beta')");
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO message VALUES (?, ?, ?, ?)")) {
                long kompile = Instant.parse("2026-11-20T10:00:30Z").toEpochMilli();
                long kompileLone = Instant.parse("2026-11-20T11:00:00Z").toEpochMilli();
                long own = Instant.parse("2026-11-20T12:00:00Z").toEpochMilli();
                Object[][] rows = {
                        // Kompile asked for qwen4-max; OpenCode ran its default model.
                        {"msg_1", "ses_k", kompile - 9000, data("opencode-go", "glm-5.3-flash", kompile, 1200, 900_000)},
                        // A Kompile request the journal holds in another form: never added twice.
                        {"msg_2", "ses_k", kompileLone - 9000, data("opencode-go", "glm-5.3-flash", kompileLone, 7, 123)},
                        // The user's own OpenCode session: a request of its own.
                        {"msg_3", "ses_own", own - 9000, data("opencode-go", "glm-5.3-flash", own, 400, 80_000)},
                        {"msg_4", "ses_other", own - 9000, data("openai", "gpt-5.4-mini", own, 10, 0)},
                        {"msg_5", "ses_own", own, "{\"role\":\"user\"}"},
                };
                for (Object[] row : rows) {
                    insert.setString(1, (String) row[0]);
                    insert.setString(2, (String) row[1]);
                    insert.setLong(3, (Long) row[2]);
                    insert.setString(4, (String) row[3]);
                    insert.executeUpdate();
                }
            }
        }
        return db;
    }

    @Test
    void openCodesRecordNamesTheModelItRanAndAddsItsOwnSessionsRequests() throws Exception {
        List<OpenCodeSessionUsage.Message> messages = OpenCodeSessionUsage.read(database(), FROM, TO);
        assertEquals(4, messages.size(), "assistant messages with usage only: " + messages);

        Entry matched = journaled(Instant.parse("2026-11-20T10:00:45Z"), "opencode-go/qwen4-max", 1200, 900_000);
        Entry otherRoute = journaled(Instant.parse("2026-11-20T10:00:45Z"), "opencode-go/qwen4-max", 3000, 450_000);
        List<Entry> out = OpenCodeSessionUsage.apply(List.of(matched, otherRoute), messages, null, FROM, TO,
                model -> "opencode-go:key-own", null);

        assertEquals(4, out.size(), out.toString());
        Entry renamed = out.get(0).cacheRead() == 900_000 ? out.get(0) : out.get(1);
        assertEquals("opencode-go/glm-5.3-flash", renamed.model(), "the model OpenCode ran");
        assertEquals("opencode-go/qwen4-max", renamed.detail().requestedModel(), "the one Kompile asked for");
        Entry untouched = out.get(0).cacheRead() == 450_000 ? out.get(0) : out.get(1);
        assertEquals("opencode-go/qwen4-max", untouched.model(), "no exact match: another route, left as journaled");
        assertNull(untouched.detail().requestedModel());

        Entry own = out.stream().filter(e -> e.sessionId().equals("opencode-ses_own")).findFirst().orElseThrow();
        assertEquals("opencode", own.provider());
        assertEquals("opencode-go/glm-5.3-flash", own.model());
        assertEquals(55, own.output(), "reasoning is output");
        assertEquals("opencode-go:key-own", own.detail().account(), "charged to OpenCode's own login");
        assertEquals("opencode-db", own.detail().source());
        Entry foreign = out.stream().filter(e -> e.sessionId().equals("opencode-ses_other")).findFirst().orElseThrow();
        assertEquals("openai", foreign.provider());
        assertNull(foreign.detail().account(), "not an OpenCode login: its account is not OpenCode's to name");
        assertEquals(0, out.stream().filter(e -> e.sessionId().equals("opencode-ses_k")).count(),
                "a Kompile session's message is journaled live, never added");

        List<Entry> scoped = OpenCodeSessionUsage.apply(List.of(), messages, "/work/alpha", FROM, TO, model -> null, null);
        assertEquals(List.of("opencode-ses_own"), scoped.stream().map(Entry::sessionId).toList(), "one project only");
    }

    @Test
    void aJournalEntryOutsideTheMatchWindowIsNotOpenCodes() throws Exception {
        List<OpenCodeSessionUsage.Message> messages = OpenCodeSessionUsage.read(database(), FROM, TO);
        Entry late = journaled(Instant.parse("2026-11-20T10:03:00Z"), "opencode-go/qwen4-max", 1200, 900_000);
        List<Entry> out = OpenCodeSessionUsage.apply(List.of(late), messages, "/work/alpha", FROM, TO, model -> null, null);
        assertEquals("opencode-go/qwen4-max", out.get(0).model(), "2.5 minutes apart: not the same request");
    }
}
