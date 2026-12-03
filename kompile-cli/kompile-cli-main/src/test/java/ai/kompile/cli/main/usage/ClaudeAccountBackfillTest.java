package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

@TemporaryUserHome
class ClaudeAccountBackfillTest {
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    @TempDir Path temp;

    @BeforeEach
    void forgetOtherTestsLogs() {
        ClaudeOrgs.clear();
    }

    private static String binding(String session, String at) throws Exception {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("transport", "claude-cli");
        payload.put("sessionId", session);
        payload.put("syncedVersion", 1);
        payload.put("updatedAt", at);
        ObjectNode line = MAPPER.createObjectNode();
        line.put("schemaVersion", 2);
        line.put("kind", "native");
        line.put("payload", MAPPER.writeValueAsString(payload));
        return MAPPER.writeValueAsString(line);
    }

    private static String owner(String org, String account) {
        return "{\"type\":\"session-owner\",\"accountUuid\":\"" + account + "\",\"organizationUuid\":\"" + org + "\"}";
    }

    private static String credentialOrg(String org) {
        return "{\"type\":\"attachment\",\"attachment\":{\"type\":\"credential_org\",\"organizationUuid\":\"" + org + "\"}}";
    }

    private static Entry entry(String at, String provider, Detail detail) {
        return entry("chat-1", at, provider, detail);
    }

    private static Entry entry(String chat, String at, String provider, Detail detail) {
        return new Entry(Instant.parse(at), chat, "/work/alpha", null, provider, "opus", 2, 8, 11_382, 47_310,
                null, 0, detail);
    }

    private static Entry recorded(String chat, String at, String account) {
        return entry(chat, at, "anthropic", new Detail(0, 0, "kompile", null, null, null, null, null, null).withAccount(account));
    }

    private static String message(String at) {
        return "{\"type\":\"user\",\"message\":{\"content\":\"hi\"},\"timestamp\":\"" + at + "\"}";
    }

    @Test
    void anOldRequestGetsTheAccountOfTheClaudeSessionItsTurnWasBoundTo() throws Exception {
        Path conversations = temp.resolve("conversations");
        Path ledger = conversations.resolve("chat-1.context").resolve("journal.jsonl");
        Files.createDirectories(ledger.getParent());
        Files.writeString(ledger, String.join("\n",
                "{\"schemaVersion\":2,\"kind\":\"append\",\"payload\":\"{}\"}",
                binding("cc-1", "2026-11-20T10:05:00Z"),
                "{\"schemaVersion\":2,\"kind\":\"native\",\"payload\":null}",
                binding("cc-2", "2026-11-20T11:05:00Z")) + "\n");
        Path claude = temp.resolve("claude");
        Path project = claude.resolve("projects").resolve("-work-alpha");
        Files.createDirectories(project);
        Files.writeString(project.resolve("cc-1.jsonl"), String.join("\n", "{\"type\":\"user\"}",
                owner("org-1", "acct-1"), credentialOrg("ORG-1"), owner("org-1", "acct-1")) + "\n");
        // One organization paired with two accounts: whose quota a request drew is unknown.
        Files.writeString(project.resolve("cc-2.jsonl"), owner("org-1", "acct-1") + "\n" + owner("org-1", "acct-2") + "\n");

        Entry inFirstTurn = entry("2026-11-20T10:00:00Z", "anthropic", null);
        Entry inAmbiguousTurn = entry("2026-11-20T10:30:00Z", "anthropic", null);
        Entry afterLastTurn = entry("2026-11-20T12:00:00Z", "anthropic", null);
        Entry otherVendor = entry("2026-11-20T10:00:00Z", "zai", null);
        Entry known = entry("2026-11-20T10:00:00Z", "anthropic",
                new Detail(0, 0, "claude-code", null, null, null, null, null, null).withAccount("claude:known"));
        ClaudeAccountBackfill backfill = new ClaudeAccountBackfill(conversations, claude);
        List<Entry> out = backfill.attribute(List.of(inFirstTurn, inAmbiguousTurn, afterLastTurn, otherVendor, known));
        assertEquals(Map.of(ClaudeAccountBackfill.Miss.ORG_UNKNOWN, 1, ClaudeAccountBackfill.Miss.NO_TURN_BOUND, 1,
                        ClaudeAccountBackfill.Miss.NO_SAVED_ROUTE, 1),
                backfill.misses(), "each request left without an account says why");

        assertEquals(UsageAccounts.claude("org-1", "acct-1"), QuotaRates.account(out.get(0)));
        assertNull(QuotaRates.account(out.get(1)), "an organization paired with two accounts attributes nothing");
        assertNull(QuotaRates.account(out.get(2)), "no turn bound after it: no Claude session is known");
        assertNull(QuotaRates.account(out.get(3)), "only Anthropic requests ran on Claude Code");
        assertEquals("claude:known", QuotaRates.account(out.get(4)), "a recorded account is never replaced");
        assertEquals(inFirstTurn.total(), out.get(0).total());
    }

    @Test
    void aTurnRunsOnTheOrganizationItsCredentialNamesAndOwnerLinesOnlyPairIt() throws Exception {
        Instant any = Instant.parse("2026-11-20T10:00:00Z");
        Function<String, String> elsewhere = org -> "org-7".equals(org) ? "claude:seven" : null;
        // Logs are cached by path and size, so each case gets its own file.
        Path log = Files.writeString(temp.resolve("cc-3a.jsonl"), owner("org-1", "acct-1") + "\n" + credentialOrg("org-9") + "\n");
        assertEquals(ClaudeAccountBackfill.Miss.ORG_UNKNOWN, ClaudeAccountBackfill.owners(log).at(any, elsewhere).miss(),
                "the owner line is stale: the turn ran on org-9, which no log pairs");
        log = Files.writeString(temp.resolve("cc-3b.jsonl"),
                owner("org-1", "acct-1") + "\n" + credentialOrg("org-9") + "\n" + owner("org-9", "acct-1") + "\n");
        assertEquals(UsageAccounts.claude("org-9", "acct-1"), ClaudeAccountBackfill.owners(log).at(any, elsewhere).account(),
                "a later owner line pairs the organization");
        log = Files.writeString(temp.resolve("cc-3c.jsonl"), owner("org-1", "acct-1") + "\n" + credentialOrg("org-7") + "\n");
        assertEquals("claude:seven", ClaudeAccountBackfill.owners(log).at(any, elsewhere).account(),
                "an organization this log never pairs is looked up in the others");
        log = Files.writeString(temp.resolve("cc-3d.jsonl"), owner("org-1", "acct-1") + "\n" + credentialOrg("ORG-1") + "\n");
        assertEquals(UsageAccounts.claude("org-1", "acct-1"), ClaudeAccountBackfill.owners(log).at(any, elsewhere).account());
        log = Files.writeString(temp.resolve("cc-3e.jsonl"), "{\"type\":\"user\"}\n");
        assertEquals(ClaudeAccountBackfill.Miss.NO_OWNER, ClaudeAccountBackfill.owners(log).at(any, elsewhere).miss());
    }

    @Test
    void aResumedSessionThatChangedLoginIsReadByTime() throws Exception {
        Path log = temp.resolve("cc-4.jsonl");
        Files.writeString(log, String.join("\n",
                message("2026-11-20T08:00:00Z"),                 // before Claude Code wrote owner lines
                owner("org-1", "acct-1"),
                message("2026-11-20T10:00:00Z"), credentialOrg("org-1"), message("2026-11-20T10:01:00Z"),
                owner("org-2", "acct-2"),                        // an owner line after a credential_org decides nothing
                message("2026-11-20T11:00:00Z"),
                "{\"type\":\"attachment\",\"attachment\":{\"type\":\"credential_org\",\"organizationUuid\":\"org-3\"},"
                        + "\"timestamp\":\"2026-11-20T12:00:00Z\"}",  // a /login switch: the owner line stays stale
                owner("org-1", "acct-1"),
                message("2026-11-20T12:01:00Z"),
                credentialOrg("org-2"),
                message("2026-11-20T13:00:00Z")) + "\n");
        ClaudeAccountBackfill.Owners owners = ClaudeAccountBackfill.owners(log);
        Function<String, String> elsewhere = org -> "org-3".equals(org) ? "claude:three" : null;
        assertEquals(ClaudeAccountBackfill.Miss.NO_OWNER, owners.at(Instant.parse("2026-11-20T08:30:00Z"), elsewhere).miss());
        assertEquals(UsageAccounts.claude("org-1", "acct-1"), owners.at(Instant.parse("2026-11-20T10:30:00Z"), elsewhere).account());
        assertEquals(UsageAccounts.claude("org-1", "acct-1"), owners.at(Instant.parse("2026-11-20T11:30:00Z"), elsewhere).account());
        assertEquals("claude:three", owners.at(Instant.parse("2026-11-20T12:30:00Z"), elsewhere).account());
        assertEquals(UsageAccounts.claude("org-2", "acct-2"), owners.at(Instant.parse("2026-11-20T13:30:00Z"), elsewhere).account(),
                "paired by this log's own owner line");
    }

    @Test
    void anOwnerlessRequestTakesTheAccountItsOwnChatRanOn() throws Exception {
        Path conversations = temp.resolve("conversations");
        Path ledger = conversations.resolve("chat-2.context").resolve("journal.jsonl");
        Files.createDirectories(ledger.getParent());
        Files.writeString(ledger, binding("cc-old", "2026-11-20T10:05:00Z") + "\n"
                + binding("cc-new", "2026-11-20T11:05:00Z") + "\n");
        Path claude = temp.resolve("claude");
        Path project = claude.resolve("projects").resolve("-work-alpha");
        Files.createDirectories(project);
        Files.writeString(project.resolve("cc-old.jsonl"), message("2026-11-20T09:59:00Z") + "\n");
        Files.writeString(project.resolve("cc-new.jsonl"), owner("org-1", "acct-1") + "\n" + message("2026-11-20T10:59:00Z") + "\n");
        String acct1 = UsageAccounts.claude("org-1", "acct-1");

        List<Entry> entries = List.of(
                entry("chat-2", "2026-11-20T10:00:00Z", "anthropic", null),  // owner-less log, one-sided
                entry("chat-2", "2026-11-20T11:00:00Z", "anthropic", null),  // exact: acct-1
                entry("chat-3", "2026-11-20T10:00:00Z", "anthropic", null),  // no ledger, nothing known in its chat
                recorded("chat-4", "2026-11-20T09:00:00Z", "claude:a"),
                entry("chat-4", "2026-11-20T10:00:00Z", "anthropic", null),  // sides disagree
                recorded("chat-4", "2026-11-20T11:00:00Z", "claude:b"),
                entry("chat-4", "2026-11-20T12:00:00Z", "anthropic", null),  // one side, but the chat named two
                recorded("chat-5", "2026-11-20T09:00:00Z", "claude:a"),
                entry("chat-5", "2026-11-20T10:00:00Z", "anthropic", null),  // both sides agree
                recorded("chat-5", "2026-11-20T11:00:00Z", "claude:a"),
                entry("chat-6", "2026-11-20T10:00:00Z", "anthropic", null),  // another chat's login is never borrowed
                entry("chat-2", "2026-11-20T10:00:00Z", "zai", null));
        ClaudeAccountBackfill backfill = new ClaudeAccountBackfill(conversations, claude);
        List<Entry> out = backfill.attribute(entries);

        assertEquals(acct1, QuotaRates.account(out.get(0)), "inferred from the chat's own later request");
        assertEquals(acct1, QuotaRates.account(out.get(1)));
        assertNull(QuotaRates.account(out.get(2)));
        assertNull(QuotaRates.account(out.get(4)), "the chat switched login somewhere between");
        assertNull(QuotaRates.account(out.get(6)), "a chat that named two logins is not extrapolated");
        assertEquals("claude:a", QuotaRates.account(out.get(8)));
        assertNull(QuotaRates.account(out.get(10)));
        assertNull(QuotaRates.account(out.get(11)), "only Anthropic requests ran on Claude Code");

        assertEquals(2, backfill.inferred());
        assertEquals(Map.of(ClaudeAccountBackfill.Miss.NO_LEDGER, 4, ClaudeAccountBackfill.Miss.NO_SAVED_ROUTE, 1),
                backfill.misses(), "the Z.AI request's chat saved no route settings to name its key");
        ClaudeAccountBackfill.Tally chat2 = backfill.tally(out.subList(0, 2));
        assertEquals(1, chat2.inferred(), "a selection is tallied by the entries it holds");
        assertEquals(Map.of(), chat2.misses());
        assertEquals(Map.of(ClaudeAccountBackfill.Miss.NO_LEDGER, 1), backfill.tally(List.of(out.get(2))).misses());
        assertEquals(0, backfill.tally(entries.subList(0, 1)).inferred(), "the input entry is not the returned one");
    }

    @Test
    void aLoglessRequestTakesTheLoginClaudeCodeItselfWasOnBetweenTwoLogins() throws Exception {
        Path claude = temp.resolve("claude");
        Files.createDirectories(claude);
        Files.writeString(claude.resolve("history.jsonl"), String.join("\n",
                "{\"display\":\"fix the build\",\"timestamp\":" + Instant.parse("2026-11-20T09:30:00Z").toEpochMilli() + "}",
                "{\"display\":\"/login\",\"pastedContents\":{},\"timestamp\":" + Instant.parse("2026-11-20T11:00:00Z").toEpochMilli() + "}",
                "{\"display\":\"/logout\",\"timestamp\":" + Instant.parse("2026-11-20T13:00:00Z").toEpochMilli() + "}") + "\n");
        Path project = claude.resolve("projects").resolve("-work-beta");
        Files.createDirectories(project);
        Files.writeString(project.resolve("a.jsonl"), owner("org-1", "acct-1") + "\n" + message("2026-11-20T10:00:00Z") + "\n");
        Files.writeString(project.resolve("b.jsonl"), owner("org-2", "acct-2") + "\n" + message("2026-11-20T11:30:00Z") + "\n");
        Files.writeString(project.resolve("c.jsonl"), owner("org-2", "acct-2") + "\n" + message("2026-11-20T13:30:00Z") + "\n");
        // A chat pinned to another login's setup token at the same time: which one ran is unknown.
        Files.writeString(project.resolve("d.jsonl"), owner("org-3", "acct-3") + "\n" + message("2026-11-20T13:40:00Z") + "\n");
        Files.writeString(project.resolve("legacy.jsonl"), message("2026-11-20T09:00:00Z") + "\n");
        Path conversations = temp.resolve("conversations");
        Path ledger = conversations.resolve("chat-7.context").resolve("journal.jsonl");
        Files.createDirectories(ledger.getParent());
        Files.writeString(ledger, binding("legacy", "2026-11-20T15:00:00Z") + "\n");

        ClaudeAccountBackfill backfill = new ClaudeAccountBackfill(conversations, claude);
        List<Entry> out = backfill.attribute(List.of(
                entry("chat-7", "2026-11-20T10:30:00Z", "anthropic", null),
                entry("chat-7", "2026-11-20T12:00:00Z", "anthropic", null),
                entry("chat-7", "2026-11-20T14:00:00Z", "anthropic", null)));

        assertEquals(UsageAccounts.claude("org-1", "acct-1"), QuotaRates.account(out.get(0)), "before the /login");
        assertEquals(UsageAccounts.claude("org-2", "acct-2"), QuotaRates.account(out.get(1)), "between /login and /logout");
        assertNull(QuotaRates.account(out.get(2)), "two organizations ran after the /logout");
        assertEquals(2, backfill.inferred());
        assertEquals(Map.of(ClaudeAccountBackfill.Miss.NO_OWNER, 1), backfill.misses());
    }

    @Test
    void aChatWithoutALedgerOrWhoseSessionLogIsGoneSaysSo() throws Exception {
        Path conversations = temp.resolve("conversations");
        ClaudeAccountBackfill backfill = new ClaudeAccountBackfill(conversations, temp.resolve("claude"));
        backfill.attribute(List.of(entry("2026-11-20T10:00:00Z", "anthropic", null)));
        assertEquals(Map.of(ClaudeAccountBackfill.Miss.NO_LEDGER, 1), backfill.misses());

        Path ledger = conversations.resolve("chat-1.context").resolve("journal.jsonl");
        Files.createDirectories(ledger.getParent());
        Files.writeString(ledger, binding("cc-gone", "2026-11-20T10:05:00Z") + "\n");
        backfill.attribute(List.of(entry("2026-11-20T10:00:00Z", "anthropic", null)));
        assertEquals(Map.of(ClaudeAccountBackfill.Miss.LOG_MISSING, 1), backfill.misses());
    }

    @Test
    void aRequestBeforeItsBoundClaudeSessionBeganRanOnKompilesClientAndTakesItsChatsPin() throws Exception {
        Path conversations = temp.resolve("conversations");
        Path ledger = conversations.resolve("chat-8.context").resolve("journal.jsonl");
        Files.createDirectories(ledger.getParent());
        // Kompile's client journals no binding: the day-earlier requests meet the next Claude Code turn's.
        Files.writeString(ledger, binding("cc-late", "2026-11-20T11:05:00Z") + "\n");
        Files.writeString(conversations.resolve("chat-8.chat-config.json"), "{\"provider\":\"anthropic\","
                + "\"authenticationMethod\":\"native\",\"authenticationScope\":\"session\","
                + "\"credentialNames\":{\"anthropic\":\"session-a\",\"zai\":\"session-z\"}}");
        Path claude = temp.resolve("claude");
        Path project = claude.resolve("projects").resolve("-work-alpha");
        Files.createDirectories(project);
        Files.writeString(project.resolve("cc-late.jsonl"), owner("org-1", "acct-1") + "\n" + message("2026-11-20T11:00:00Z") + "\n");
        CredentialStore store = new CredentialStore(temp.resolve("auth.json"));
        store.putApiKey("anthropic", "session-a", "sk-ant-test-a", false);
        store.putApiKey("zai", "session-z", "zai-test-z", false);
        ClaudeAccountBackfill backfill = new ClaudeAccountBackfill(conversations, claude,
                new ChatPinnedAccounts(conversations, () -> store, () -> null));

        List<Entry> out = backfill.attribute(List.of(
                entry("chat-8", "2026-11-19T09:00:00Z", "anthropic", null),
                entry("chat-8", "2026-11-19T09:30:00Z", "zai", null),
                entry("chat-8", "2026-11-20T11:01:00Z", "anthropic", null),
                entry("chat-8", "2026-11-20T11:02:00Z", "anthropic", null)));

        assertEquals(UsageAccounts.apiKey("anthropic", "sk-ant-test-a"), QuotaRates.account(out.get(0)),
                "before the Claude Code session existed: the Anthropic API key the chat pins");
        assertEquals(UsageAccounts.apiKey("zai", "zai-test-z"), QuotaRates.account(out.get(1)));
        assertEquals(UsageAccounts.claude("org-1", "acct-1"), QuotaRates.account(out.get(2)), "on Claude Code: its log");
        assertEquals(UsageAccounts.claude("org-1", "acct-1"), QuotaRates.account(out.get(3)));
        assertEquals(2, backfill.pinned());
        assertEquals(0, backfill.inferred(), "a pinned account is never spread onto Claude Code requests");
        assertEquals(Map.of(), backfill.misses());
        assertEquals(1, backfill.tally(out.subList(0, 1)).pinned());

        // A later step renames models one for one (an alias to the model that served it): the tally follows.
        List<Entry> renamed = out.stream().map(e -> e.withModel("claude-opus-5-5")).toList();
        backfill.carry(out, renamed);
        assertEquals(2, backfill.tally(renamed).pinned());
        assertEquals(0, backfill.tally(out).pinned(), "the replaced entries no longer count");
    }

    @Test
    void nothingToAttributeReturnsTheSameList() {
        List<Entry> entries = List.of(entry("2026-11-20T10:00:00Z", "zai", null));
        assertSame(entries, new ClaudeAccountBackfill(temp.resolve("none"), temp.resolve("claude")).attribute(entries));
    }
}
